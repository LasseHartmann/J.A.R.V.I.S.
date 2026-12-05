"""
J.A.R.V.I.S. v5.4.0 — Over-System / Over-App AI Visualisations Backend.

Provides:
  - VisualOverlayManager: thread-safe / async-safe overlay state, stacking (max 8),
    monotonic TTL auto-dismiss timers, and /ws/ui broadcast integration.
  - Tolerant parse_visual_items() accepting JSON arrays, wrapped objects, or plain
    newline/bullet-separated text so fast voice/LLM turns never fail on escaping.
  - ShowVisualOverlayTool (show_visual_overlay) with 7 fast presets and optional
    Gemini 4 Vision box_2d screen auto-grounding (with Privacy Shield).
  - DismissVisualOverlayTool (dismiss_visual_overlay) to clear one or all overlays.
"""

from __future__ import annotations

import asyncio
import json
import logging
import re
import threading
import time
import uuid
from typing import Any, Awaitable, Callable

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .telemetry import get_foreground_window_title
from .windows_uia import PcLocateAndClickTool
from .windows_vision import (
    _describe_monitors,
    capture_monitors_jpeg_sync,
    is_desktop_interactive,
    is_window_privacy_protected,
)

log = logging.getLogger("jarvis.visual")

VALID_VISUAL_PRESETS: tuple[str, ...] = (
    "timeline",
    "bullet_points",
    "highlight",
    "circle",
    "callout",
    "steps",
    "stats",
)

SCREEN_ANNOTATION_PRESETS: tuple[str, ...] = (
    "highlight",
    "circle",
    "callout",
)

VALID_VISUAL_POSITIONS: tuple[str, ...] = (
    "top_right",
    "top_left",
    "top_center",
    "bottom_right",
    "bottom_left",
    "center",
)

VALID_ACCENT_COLORS: tuple[str, ...] = (
    "theme",
    "amber",
    "cyan",
    "emerald",
    "red",
    "white",
)

MAX_STACKED_OVERLAYS = 8
MAX_PARSED_ITEMS = 16

_CODE_FENCE_RE = re.compile(r"^\s*```(?:json)?\s*|\s*```\s*$", re.IGNORECASE)
_BULLET_PREFIX_RE = re.compile(r"^\s*(?:[-*•▪▸►]+|\d+[.)])\s+")
_CHECKBOX_PREFIX_RE = re.compile(r"^\s*\[(x|X|✓|✔|>| )\]\s*")
_TIMELINE_LINE_RE = re.compile(
    r"^\s*(\d{1,2}:\d{2}(?:\s*[–-]\s*\d{1,2}:\d{2})?|Q[1-4]\s*\d{2,4}|\d{4}(?:-\d{2}(?:-\d{2})?)?|Day\s+\d+|Step\s+\d+|Phase\s+\d+)\s*(?:[-–—:|]|->)\s*(.+)$",
    re.IGNORECASE,
)
_MONITOR_LABEL_RE = re.compile(r"\bMonitor\s+(\d+)\b", re.IGNORECASE)


def _clamp(val: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, float(val)))


def _coerce_bool(val: Any, default: bool = False) -> bool:
    if val is None:
        return default
    if isinstance(val, bool):
        return val
    if isinstance(val, (int, float)):
        return bool(val)
    s = str(val).strip().lower()
    if s in ("true", "1", "yes", "y", "on"):
        return True
    if s in ("false", "0", "no", "n", "off"):
        return False
    return default


def _coerce_float(val: Any) -> float | None:
    if val is None or val == "":
        return None
    try:
        return float(val)
    except (TypeError, ValueError):
        return None


def _normalize_single_item(preset: str, raw: Any) -> dict[str, Any] | None:
    """Normalizes a single parsed item (dict or string) into a clean preset-tailored dict."""
    if raw is None:
        return None

    if isinstance(raw, dict):
        if preset == "timeline":
            time_str = str(
                raw.get("time")
                or raw.get("timestamp")
                or raw.get("when")
                or raw.get("date")
                or raw.get("label")
                or ""
            ).strip()
            title_str = str(
                raw.get("title")
                or raw.get("name")
                or raw.get("event")
                or raw.get("text")
                or raw.get("value")
                or ""
            ).strip()
            detail_str = str(
                raw.get("detail")
                or raw.get("description")
                or raw.get("subtitle")
                or raw.get("note")
                or ""
            ).strip()
            raw_status = str(raw.get("status") or raw.get("state") or "").strip().lower()
            if raw_status in ("done", "complete", "completed", "finished"):
                status = "done"
            elif raw_status in ("active", "current", "now", "in_progress", "running"):
                status = "active"
            elif raw_status in ("pending", "upcoming", "todo", "next"):
                status = "pending"
            elif _coerce_bool(raw.get("done"), False):
                status = "done"
            elif _coerce_bool(raw.get("active"), False):
                status = "active"
            else:
                status = "pending"
            if not time_str and not title_str and not detail_str:
                return None
            return {
                "time": time_str,
                "title": title_str or detail_str or time_str,
                "detail": detail_str if title_str else "",
                "status": status,
            }

        if preset == "stats":
            label_str = str(
                raw.get("label")
                or raw.get("name")
                or raw.get("title")
                or raw.get("metric")
                or raw.get("key")
                or ""
            ).strip()
            value_val = raw.get("value")
            if value_val is None:
                value_val = raw.get("val", raw.get("stat", raw.get("amount", "")))
            value_str = str(value_val if value_val is not None else "").strip()
            note_str = str(
                raw.get("note")
                or raw.get("delta")
                or raw.get("detail")
                or raw.get("subtitle")
                or raw.get("unit")
                or ""
            ).strip()
            if not label_str and not value_str:
                return None
            return {
                "label": label_str or "Metric",
                "value": value_str or "—",
                "note": note_str,
            }

        if preset == "steps":
            title_str = str(
                raw.get("title")
                or raw.get("step")
                or raw.get("text")
                or raw.get("name")
                or raw.get("label")
                or ""
            ).strip()
            detail_str = str(
                raw.get("detail")
                or raw.get("description")
                or raw.get("subtitle")
                or raw.get("note")
                or ""
            ).strip()
            raw_status = str(raw.get("status") or "").strip().lower()
            done = _coerce_bool(raw.get("done"), False) or raw_status in ("done", "complete", "completed")
            active = _coerce_bool(raw.get("active"), False) or raw_status in ("active", "current", "in_progress")
            if not title_str and not detail_str:
                return None
            return {
                "title": title_str or detail_str,
                "detail": detail_str if title_str else "",
                "done": done,
                "active": active and not done,
            }

        # bullet_points & generic fallback
        title_str = str(
            raw.get("title")
            or raw.get("text")
            or raw.get("point")
            or raw.get("label")
            or raw.get("name")
            or ""
        ).strip()
        detail_str = str(
            raw.get("detail")
            or raw.get("description")
            or raw.get("subtitle")
            or raw.get("note")
            or raw.get("value")
            or ""
        ).strip()
        if not title_str and not detail_str:
            return None
        return {
            "title": title_str or detail_str,
            "detail": detail_str if title_str else "",
        }

    # Plain string / scalar line
    line = str(raw).strip()
    if not line:
        return None

    done_flag = False
    active_flag = False
    cb_match = _CHECKBOX_PREFIX_RE.match(line)
    if cb_match:
        mark = cb_match.group(1)
        done_flag = mark in ("x", "X", "✓", "✔")
        active_flag = mark == ">"
        line = line[cb_match.end() :].strip()

    line = _BULLET_PREFIX_RE.sub("", line).strip()
    if not line:
        return None

    if preset == "timeline":
        tm = _TIMELINE_LINE_RE.match(line)
        if tm:
            t_part = tm.group(1).strip()
            rest = tm.group(2).strip()
            title_part, detail_part = _split_title_detail(rest)
            return {
                "time": t_part,
                "title": title_part,
                "detail": detail_part,
                "status": "done" if done_flag else ("active" if active_flag else "pending"),
            }
        parts = [p.strip() for p in re.split(r"\s*[|—–]\s*|\s+-\s+", line, maxsplit=2) if p.strip()]
        if len(parts) >= 2:
            return {
                "time": parts[0],
                "title": parts[1],
                "detail": parts[2] if len(parts) > 2 else "",
                "status": "done" if done_flag else ("active" if active_flag else "pending"),
            }
        return {
            "time": "",
            "title": line,
            "detail": "",
            "status": "done" if done_flag else ("active" if active_flag else "pending"),
        }

    if preset == "stats":
        # Match "CPU: 12% (Nominal)" or "CPU | 12% | Nominal" or "CPU - 12%"
        if "|" in line:
            parts = [p.strip() for p in line.split("|")]
            return {
                "label": parts[0] or "Metric",
                "value": parts[1] if len(parts) > 1 else "—",
                "note": parts[2] if len(parts) > 2 else "",
            }
        m_stat = re.match(r"^([^:–—-]+?)\s*[:–—-]\s*(.+)$", line)
        if m_stat:
            lbl = m_stat.group(1).strip()
            val_raw = m_stat.group(2).strip()
            note = ""
            m_paren = re.match(r"^(.+?)\s*\(([^()]+)\)\s*$", val_raw)
            if m_paren:
                val_raw = m_paren.group(1).strip()
                note = m_paren.group(2).strip()
            return {"label": lbl, "value": val_raw, "note": note}
        return {"label": line, "value": "—", "note": ""}

    if preset == "steps":
        title_part, detail_part = _split_title_detail(line)
        return {
            "title": title_part,
            "detail": detail_part,
            "done": done_flag,
            "active": active_flag and not done_flag,
        }

    # bullet_points & others
    title_part, detail_part = _split_title_detail(line)
    return {"title": title_part, "detail": detail_part}


def _split_title_detail(text: str) -> tuple[str, str]:
    """Splits 'Heading: extra detail' or 'Heading — extra detail' cleanly while preserving plain sentences."""
    for sep in (" — ", " – ", " | "):
        if sep in text:
            head, tail = text.split(sep, 1)
            if head.strip() and tail.strip():
                return head.strip(), tail.strip()
    if ": " in text:
        head, tail = text.split(": ", 1)
        if 1 <= len(head.strip()) <= 44 and tail.strip() and not head.strip().lower().startswith(("http", "https")):
            return head.strip(), tail.strip()
    return text.strip(), ""


def parse_visual_items(preset: str, items_json: Any) -> list[dict[str, Any]]:
    """
    Tolerantly parses `items_json` into a normalized list of item dicts.
    Accepts:
      - JSON array string (objects or plain strings)
      - JSON object string containing an 'items' list (or a single item object)
      - Python list / dict
      - Plain newline-separated or bullet-prefixed text lines (e.g. '- Point 1\\n- Point 2'
        or '09:00 - Standup\\n11:00 - Review')
    """
    if items_json is None:
        return []
    norm_preset = (preset or "bullet_points").strip().lower()

    raw_list: list[Any] | None = None
    if isinstance(items_json, list):
        raw_list = items_json
    elif isinstance(items_json, dict):
        inner = items_json.get("items")
        raw_list = inner if isinstance(inner, list) else [items_json]
    else:
        text = str(items_json).strip()
        if not text:
            return []
        cleaned = _CODE_FENCE_RE.sub("", text).strip()
        parsed_json: Any = None
        if cleaned.startswith(("[", "{")):
            try:
                parsed_json = json.loads(cleaned)
            except Exception:
                parsed_json = None
        if isinstance(parsed_json, list):
            raw_list = parsed_json
        elif isinstance(parsed_json, dict):
            inner = parsed_json.get("items")
            raw_list = inner if isinstance(inner, list) else [parsed_json]
        else:
            # Split plain newline-separated / bulleted lines
            lines = [ln.strip() for ln in cleaned.replace("\r\n", "\n").split("\n") if ln.strip()]
            raw_list = lines

    normalized: list[dict[str, Any]] = []
    for entry in (raw_list or [])[:MAX_PARSED_ITEMS]:
        item = _normalize_single_item(norm_preset, entry)
        if item is not None:
            normalized.append(item)
    return normalized


def resolve_monitor_index_sync(monitor: str | int | None) -> int:
    """
    Maps a monitor selector ('primary', 'left', 'right', 'secondary', '1', '2', 'all', '')
    into a 1-based spatial monitor index matching _describe_monitors(), or 0 for cursor/primary.
    """
    if monitor is None:
        return 0
    sel = str(monitor).strip().lower()
    if sel in ("", "all", "0", "both", "cursor", "auto"):
        return 0
    if sel.isdigit():
        idx = int(sel)
        return idx if idx >= 1 else 0

    try:
        import mss

        mss_cls = getattr(mss, "MSS", mss.mss)
        with mss_cls() as sct:
            phys = _describe_monitors(sct.monitors)
            if not phys:
                return 0
            if sel == "primary":
                prim = next((m for m in phys if m["is_primary_resolved"]), phys[0])
                return int(prim["spatial_index"])
            if sel == "secondary":
                sec = next((m for m in phys if not m["is_primary_resolved"]), phys[0])
                return int(sec["spatial_index"])
            if sel in ("left", "right", "center"):
                matched = next((m for m in phys if m["position_tag"] == sel), None)
                if matched is not None:
                    return int(matched["spatial_index"])
    except Exception:
        pass
    return 0


def _extract_monitor_index_from_label(label: str) -> int:
    m = _MONITOR_LABEL_RE.search(label or "")
    if m:
        try:
            idx = int(m.group(1))
            if idx >= 1:
                return idx
        except ValueError:
            pass
    return 0


class VisualOverlayManager:
    """Thread-safe & async-safe store for active over-screen holographic visualisations."""

    def __init__(
        self,
        emit_ui: Callable[[dict[str, Any]], Awaitable[None]] | None = None,
        max_overlays: int = MAX_STACKED_OVERLAYS,
    ) -> None:
        self._emit_ui = emit_ui
        self._max_overlays = max(1, int(max_overlays))
        self._lock = threading.RLock()
        self._overlays: list[dict[str, Any]] = []
        self._expires_mono: dict[str, float] = {}
        self._timers: dict[str, asyncio.Task[None]] = {}

    def _cancel_timer_locked(self, overlay_id: str) -> None:
        task = self._timers.pop(overlay_id, None)
        if task is not None and not task.done():
            try:
                task.cancel()
            except Exception:
                pass

    def _prune_expired_locked(self) -> bool:
        now_mono = time.monotonic()
        kept: list[dict[str, Any]] = []
        removed_any = False
        for ov in self._overlays:
            oid = ov["id"]
            exp = self._expires_mono.get(oid)
            if exp is not None and now_mono >= exp:
                self._expires_mono.pop(oid, None)
                self._cancel_timer_locked(oid)
                removed_any = True
            else:
                kept.append(ov)
        if removed_any:
            self._overlays = kept
        return removed_any

    def _snapshot_locked(self) -> list[dict[str, Any]]:
        self._prune_expired_locked()
        return [dict(ov) for ov in self._overlays]

    def active_items(self) -> list[dict[str, Any]]:
        """Prunes expired items and returns a copy of all currently active overlays."""
        with self._lock:
            return self._snapshot_locked()

    async def _broadcast(self, items: list[dict[str, Any]]) -> None:
        if self._emit_ui is None:
            return
        try:
            await self._emit_ui({"type": "visual_overlay", "items": items})
        except Exception as exc:
            log.warning("Visual overlay UI broadcast failed: %s", exc)

    async def _expiry_worker(self, overlay_id: str, delay_sec: float) -> None:
        try:
            await asyncio.sleep(delay_sec)
        except asyncio.CancelledError:
            return

        removed = False
        snapshot: list[dict[str, Any]] = []
        with self._lock:
            self._timers.pop(overlay_id, None)
            before = len(self._overlays)
            self._overlays = [ov for ov in self._overlays if ov["id"] != overlay_id]
            self._expires_mono.pop(overlay_id, None)
            pruned_others = self._prune_expired_locked()
            removed = (len(self._overlays) != before) or pruned_others
            snapshot = [dict(ov) for ov in self._overlays]

        if removed:
            await self._broadcast(snapshot)

    def _normalize_spec(self, spec: dict[str, Any]) -> tuple[dict[str, Any], float | None]:
        preset = str(spec.get("preset") or "bullet_points").strip().lower()
        if preset not in VALID_VISUAL_PRESETS:
            preset = "bullet_points"

        oid = str(spec.get("id") or f"vis_{uuid.uuid4().hex[:8]}").strip()
        now_ms = int(time.time() * 1000)

        default_dur = 10.0 if preset in SCREEN_ANNOTATION_PRESETS else 18.0
        raw_dur = spec.get("duration_sec")
        if raw_dur is None:
            dur_sec = default_dur
        else:
            dur_sec = _clamp(float(raw_dur), 0.0, 180.0)

        expires_at_ms = int(now_ms + round(dur_sec * 1000)) if dur_sec > 0.0 else None
        expires_mono = (time.monotonic() + dur_sec) if dur_sec > 0.0 else None

        pos = str(spec.get("position") or "top_right").strip().lower()
        if pos not in VALID_VISUAL_POSITIONS:
            pos = "top_right"

        accent = str(spec.get("accent_color") or "theme").strip().lower()
        if accent not in VALID_ACCENT_COLORS:
            accent = "theme"

        raw_box = spec.get("box_2d")
        box_2d: list[float] | None = None
        if isinstance(raw_box, (list, tuple)) and len(raw_box) == 4:
            ymin, xmin, ymax, xmax = [_clamp(float(v), 0.0, 1000.0) for v in raw_box]
            box_2d = [
                round(min(ymin, ymax), 2),
                round(min(xmin, xmax), 2),
                round(max(ymin, ymax), 2),
                round(max(xmin, xmax), 2),
            ]

        x_val = _coerce_float(spec.get("x"))
        y_val = _coerce_float(spec.get("y"))
        w_val = _coerce_float(spec.get("width"))
        h_val = _coerce_float(spec.get("height"))

        if box_2d is not None:
            ymin, xmin, ymax, xmax = box_2d
            if x_val is None:
                x_val = (xmin + xmax) / 2.0
            if y_val is None:
                y_val = (ymin + ymax) / 2.0
            if w_val is None:
                w_val = xmax - xmin
            if h_val is None:
                h_val = ymax - ymin

        x_out = round(_clamp(x_val, 0.0, 1000.0), 2) if x_val is not None else None
        y_out = round(_clamp(y_val, 0.0, 1000.0), 2) if y_val is not None else None
        w_out = round(_clamp(w_val, 0.0, 1000.0), 2) if w_val is not None else None
        h_out = round(_clamp(h_val, 0.0, 1000.0), 2) if h_val is not None else None

        try:
            mon_idx = max(0, int(spec.get("monitor_index") or 0))
        except (TypeError, ValueError):
            mon_idx = 0

        items_raw = spec.get("items")
        items = items_raw if isinstance(items_raw, list) else parse_visual_items(preset, items_raw)

        entry: dict[str, Any] = {
            "id": oid,
            "preset": preset,
            "title": str(spec.get("title") or "").strip(),
            "subtitle": str(spec.get("subtitle") or "").strip(),
            "items": items,
            "box_2d": box_2d,
            "x": x_out,
            "y": y_out,
            "width": w_out,
            "height": h_out,
            "monitor_index": mon_idx,
            "position": pos,
            "accent_color": accent,
            "created_at_ms": now_ms,
            "expires_at_ms": expires_at_ms,
            "duration_sec": round(dur_sec, 3),
        }
        return entry, expires_mono

    async def show(self, spec: dict[str, Any], replace: bool = True) -> dict[str, Any]:
        """Stores/updates an overlay, arms its async TTL timer, and broadcasts to /ws/ui."""
        entry, expires_mono = self._normalize_spec(spec)
        oid = entry["id"]
        dur_sec = float(entry["duration_sec"])

        with self._lock:
            if replace:
                for old_id in list(self._timers.keys()):
                    self._cancel_timer_locked(old_id)
                self._overlays.clear()
                self._expires_mono.clear()
            else:
                self._prune_expired_locked()
                # Replace same ID if reused
                self._overlays = [ov for ov in self._overlays if ov["id"] != oid]
                self._cancel_timer_locked(oid)
                self._expires_mono.pop(oid, None)

            self._overlays.append(entry)
            if expires_mono is not None:
                self._expires_mono[oid] = expires_mono

            while len(self._overlays) > self._max_overlays:
                dropped = self._overlays.pop(0)
                self._expires_mono.pop(dropped["id"], None)
                self._cancel_timer_locked(dropped["id"])

            if dur_sec > 0.0:
                try:
                    loop = asyncio.get_running_loop()
                    self._timers[oid] = loop.create_task(self._expiry_worker(oid, dur_sec))
                except RuntimeError:
                    pass

            snapshot = [dict(ov) for ov in self._overlays]

        await self._broadcast(snapshot)
        return dict(entry)

    async def dismiss(self, overlay_id: str | None = None) -> tuple[int, list[dict[str, Any]]]:
        """Removes one overlay by ID or clears all active overlays, cancels timers, and broadcasts."""
        target_id = (overlay_id or "").strip() or None
        with self._lock:
            self._prune_expired_locked()
            if target_id:
                before = len(self._overlays)
                self._overlays = [ov for ov in self._overlays if ov["id"] != target_id]
                self._expires_mono.pop(target_id, None)
                self._cancel_timer_locked(target_id)
                removed = before - len(self._overlays)
            else:
                removed = len(self._overlays)
                for oid in list(self._timers.keys()):
                    self._cancel_timer_locked(oid)
                self._overlays.clear()
                self._expires_mono.clear()
            snapshot = [dict(ov) for ov in self._overlays]

        await self._broadcast(snapshot)
        return removed, snapshot

    def stop(self) -> None:
        """Cancels all active TTL timers during graceful shutdown."""
        with self._lock:
            for oid in list(self._timers.keys()):
                self._cancel_timer_locked(oid)
            self._overlays.clear()
            self._expires_mono.clear()


def _build_vision_client(ctx: ToolContext) -> Any:
    """Matches PcLocateAndClickTool's high-precision Vision client selection with safe fallback for 0-arg factories."""
    cur_model = (ctx.settings_store.current.gemini_model or "").lower()
    if "flash-lite" in cur_model:
        try:
            return ctx.gemini_factory("gemini-4-hydrogen", "LOW")  # type: ignore[call-arg]
        except TypeError:
            return ctx.gemini_factory()
    return ctx.gemini_factory()


class ShowVisualOverlayTool(JarvisTool):
    spec = ToolSpec(
        name="show_visual_overlay",
        description=(
            "Projects a click-through Iron-Man holographic visualisation directly over the Windows desktop and active apps. "
            "Fast built-in presets: HUD cards ('timeline', 'bullet_points', 'steps', 'stats') and over-app screen annotations "
            "('highlight', 'circle', 'callout'). For screen annotations, pass 'target' (auto-grounded via Gemini Vision box_2d "
            "with Privacy Shield) OR direct 0..1000 normalized 'x'/'y' coordinates for instant 0ms projection. "
            "Set replace=false to layer multiple annotations and HUD cards together."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "preset",
                "string",
                "Visualisation preset: 'timeline', 'bullet_points', 'steps', 'stats', 'highlight', 'circle', or 'callout'.",
                required=True,
                enum=list(VALID_VISUAL_PRESETS),
            ),
            ToolParam("title", "string", "Optional heading or annotation label."),
            ToolParam("subtitle", "string", "Optional secondary line, summary, or callout explanation."),
            ToolParam(
                "items_json",
                "string",
                "Items for timeline/bullet_points/steps/stats: JSON array string OR plain newline-separated lines.",
            ),
            ToolParam(
                "target",
                "string",
                "Natural-language UI element on screen to visually locate & annotate with highlight, circle, or callout.",
            ),
            ToolParam("x", "number", "Optional 0..1000 normalized center X coordinate on target monitor."),
            ToolParam("y", "number", "Optional 0..1000 normalized center Y coordinate on target monitor."),
            ToolParam(
                "width",
                "number",
                "Optional 0..1000 normalized width (defaults to 160 for highlight/circle when x/y are given directly).",
            ),
            ToolParam(
                "height",
                "number",
                "Optional 0..1000 normalized height (defaults to 90 for highlight/circle when x/y are given directly).",
            ),
            ToolParam(
                "monitor",
                "string",
                "Optional monitor selector: 'primary', 'left', 'right', '1', '2', or 'all'.",
            ),
            ToolParam(
                "position",
                "string",
                "HUD card anchor position on screen (default 'top_right').",
                enum=list(VALID_VISUAL_POSITIONS),
            ),
            ToolParam(
                "accent_color",
                "string",
                "Accent color ('theme' follows active HUD finish, or 'amber', 'cyan', 'emerald', 'red', 'white').",
                enum=list(VALID_ACCENT_COLORS),
            ),
            ToolParam(
                "duration_sec",
                "number",
                "Auto-dismiss timeout in seconds (default 18 for HUD cards, 10 for screen annotations; 0 stays until dismissed; max 180).",
            ),
            ToolParam(
                "replace",
                "boolean",
                "If true (default), replaces existing visual overlays; set false to stack/layer multiple overlays.",
            ),
        ],
    )

    def __init__(self, manager: VisualOverlayManager | None = None) -> None:
        self._manager = manager

    def _resolve_manager(self, ctx: ToolContext) -> VisualOverlayManager | None:
        if self._manager is not None:
            return self._manager
        return getattr(ctx.orchestrator, "visual_manager", None)

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        manager = self._resolve_manager(ctx)
        if manager is None:
            return ToolResult.fail("Visual overlay manager is not initialized.")

        preset = str(args.get("preset") or "").strip().lower()
        if preset not in VALID_VISUAL_PRESETS:
            return ToolResult.fail(
                f"Unsupported visual preset '{preset}'. Choose one of: {', '.join(VALID_VISUAL_PRESETS)}."
            )

        title = str(args.get("title") or "").strip()
        subtitle = str(args.get("subtitle") or "").strip()
        target = str(args.get("target") or "").strip()
        raw_monitor = str(args.get("monitor") or "").strip()
        position = str(args.get("position") or "top_right").strip().lower()
        if position not in VALID_VISUAL_POSITIONS:
            position = "top_right"
        accent_color = str(args.get("accent_color") or "theme").strip().lower()
        if accent_color not in VALID_ACCENT_COLORS:
            accent_color = "theme"
        replace = _coerce_bool(args.get("replace"), default=True)

        default_dur = 10.0 if preset in SCREEN_ANNOTATION_PRESETS else 18.0
        dur_in = _coerce_float(args.get("duration_sec"))
        duration_sec = _clamp(dur_in, 0.0, 180.0) if dur_in is not None else default_dur

        items = parse_visual_items(preset, args.get("items_json"))

        box_2d: list[float] | None = None
        x_val = _coerce_float(args.get("x"))
        y_val = _coerce_float(args.get("y"))
        w_val = _coerce_float(args.get("width"))
        h_val = _coerce_float(args.get("height"))
        monitor_index = 0
        grounded_via_vision = False

        if preset in SCREEN_ANNOTATION_PRESETS:
            if x_val is not None and y_val is not None:
                # Direct coordinate path: zero Vision latency!
                cx = _clamp(x_val, 0.0, 1000.0)
                cy = _clamp(y_val, 0.0, 1000.0)
                default_w = 160.0 if preset in ("highlight", "circle") else 80.0
                default_h = 90.0 if preset in ("highlight", "circle") else 50.0
                bw = _clamp(w_val if w_val is not None else default_w, 16.0, 1000.0)
                bh = _clamp(h_val if h_val is not None else default_h, 16.0, 1000.0)
                ymin = _clamp(cy - bh / 2.0, 0.0, 1000.0)
                ymax = _clamp(cy + bh / 2.0, 0.0, 1000.0)
                xmin = _clamp(cx - bw / 2.0, 0.0, 1000.0)
                xmax = _clamp(cx + bw / 2.0, 0.0, 1000.0)
                box_2d = [ymin, xmin, ymax, xmax]
                x_val, y_val, w_val, h_val = cx, cy, xmax - xmin, ymax - ymin
                monitor_index = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)
                if not title and target:
                    title = target
            elif target:
                # Gemini 4 Vision auto-grounding with Privacy Shield
                active_title = await asyncio.to_thread(get_foreground_window_title)
                if is_window_privacy_protected(active_title):
                    return ToolResult.fail(
                        f"Visual screen annotation blocked by Privacy Shield on sensitive window '{active_title}'."
                    )
                if not ctx.settings_store.current.gemini_api_key.strip():
                    return ToolResult.fail(
                        "Gemini API key is required to visually locate screen targets (or pass explicit x/y coordinates)."
                    )

                captures = await asyncio.to_thread(capture_monitors_jpeg_sync, raw_monitor or "all", 1600)
                if not captures:
                    if not await asyncio.to_thread(is_desktop_interactive):
                        return ToolResult.fail(
                            "Cannot capture display because the Windows desktop is locked or J.A.R.V.I.S. "
                            "is running in a non-interactive session."
                        )
                    return ToolResult.fail("Could not capture desktop monitors for visual annotation.")

                prompt = (
                    f'Locate the exact UI element or region on the provided monitor screenshot(s) to visually {preset}: "{target}".\n'
                    "Ignore any J.A.R.V.I.S. overlay/HUD window unless the user explicitly asks to annotate J.A.R.V.I.S.\n"
                    "Return ONLY a single compact JSON object with NO markdown fences:\n"
                    '{"found": true, "monitor_number": 1, "box_2d": [300, 420, 345, 580], "x_norm": 500, "y_norm": 322, "label": "short name"}\n'
                    "Rules:\n"
                    "- monitor_number is the 1-based Monitor number shown in the [Monitor N ...] label above the image where the element appears.\n"
                    "- box_2d is [ymin, xmin, ymax, xmax] normalized from 0 to 1000 on THAT monitor image (tight bounding box around the target).\n"
                    "- x_norm / y_norm are the exact center (0..1000) of box_2d.\n"
                    '- If the target is not visible on any captured monitor, return {"found": false, "reason": "why"}.'
                )
                vision_client = _build_vision_client(ctx)
                raw_resp = await vision_client.analyze_images(
                    images=captures,
                    prompt=prompt,
                    system_instruction="You are a pixel-accurate desktop UI bounding-box locator. Return strictly valid JSON only.",
                )
                loc = PcLocateAndClickTool.parse_visual_location(raw_resp)
                if loc is None:
                    return ToolResult.fail(
                        f"Could not parse visual coordinates from Vision response: {str(raw_resp)[:160]}"
                    )
                if not loc.get("found"):
                    return ToolResult.fail(
                        f"Could not visually locate '{target}' on screen ({loc.get('reason', 'not visible')})."
                    )

                raw_box = loc.get("box_2d")
                if isinstance(raw_box, list) and len(raw_box) == 4:
                    b0, b1, b2, b3 = [_clamp(float(v), 0.0, 1000.0) for v in raw_box]
                    ymin, ymax = min(b0, b2), max(b0, b2)
                    xmin, xmax = min(b1, b3), max(b1, b3)
                    # Guarantee a visible minimum footprint
                    if (xmax - xmin) < 20.0:
                        mid_x = (xmin + xmax) / 2.0
                        xmin, xmax = _clamp(mid_x - 10.0, 0.0, 1000.0), _clamp(mid_x + 10.0, 0.0, 1000.0)
                    if (ymax - ymin) < 16.0:
                        mid_y = (ymin + ymax) / 2.0
                        ymin, ymax = _clamp(mid_y - 8.0, 0.0, 1000.0), _clamp(mid_y + 8.0, 0.0, 1000.0)
                    box_2d = [ymin, xmin, ymax, xmax]
                    x_val = (xmin + xmax) / 2.0
                    y_val = (ymin + ymax) / 2.0
                    w_val = xmax - xmin
                    h_val = ymax - ymin
                else:
                    cx = _clamp(float(loc.get("x_norm", 500.0)), 0.0, 1000.0)
                    cy = _clamp(float(loc.get("y_norm", 500.0)), 0.0, 1000.0)
                    bw = _clamp(w_val if w_val is not None else 160.0, 16.0, 1000.0)
                    bh = _clamp(h_val if h_val is not None else 90.0, 16.0, 1000.0)
                    ymin, ymax = _clamp(cy - bh / 2.0, 0.0, 1000.0), _clamp(cy + bh / 2.0, 0.0, 1000.0)
                    xmin, xmax = _clamp(cx - bw / 2.0, 0.0, 1000.0), _clamp(cx + bw / 2.0, 0.0, 1000.0)
                    box_2d = [ymin, xmin, ymax, xmax]
                    x_val, y_val, w_val, h_val = cx, cy, xmax - xmin, ymax - ymin

                # Resolve exact 1-based spatial monitor index
                mon_from_loc = 0
                try:
                    mon_from_loc = int(loc.get("monitor_number") or 0)
                except (TypeError, ValueError):
                    mon_from_loc = 0

                captured_indices = [
                    idx for idx in (_extract_monitor_index_from_label(lbl) for lbl, _ in captures) if idx >= 1
                ]
                if len(captured_indices) == 1:
                    monitor_index = captured_indices[0]
                elif mon_from_loc >= 1:
                    monitor_index = mon_from_loc
                elif captured_indices:
                    monitor_index = captured_indices[0]
                else:
                    monitor_index = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)

                if not title:
                    title = str(loc.get("label") or target).strip()
                grounded_via_vision = True
            else:
                return ToolResult.fail(
                    f"Preset '{preset}' requires either 'target' (for Vision auto-grounding) or both 'x' and 'y' (0..1000)."
                )
        else:
            # HUD Card presets: timeline, bullet_points, steps, stats
            if not title and not subtitle and not items:
                return ToolResult.fail(
                    f"Preset '{preset}' requires a 'title', 'subtitle', or 'items_json' content."
                )
            monitor_index = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)

        entry = await manager.show(
            {
                "preset": preset,
                "title": title,
                "subtitle": subtitle,
                "items": items,
                "box_2d": box_2d,
                "x": x_val,
                "y": y_val,
                "width": w_val,
                "height": h_val,
                "monitor_index": monitor_index,
                "position": position,
                "accent_color": accent_color,
                "duration_sec": duration_sec,
            },
            replace=replace,
        )

        desc_label = entry["title"] or preset
        extra = ""
        if preset in SCREEN_ANNOTATION_PRESETS and entry["box_2d"] is not None:
            mon_tag = f" on Monitor {monitor_index}" if monitor_index >= 1 else ""
            src_tag = " via Vision grounding" if grounded_via_vision else ""
            extra = f"{mon_tag}{src_tag}"
        elif items:
            extra = f" ({len(items)} item{'s' if len(items) != 1 else ''})"
        dur_note = f" Auto-dismisses in {int(round(duration_sec))}s." if duration_sec > 0 else " Pinned until dismissed."

        return ToolResult.ok(
            f"Projected {preset} visual overlay '{desc_label}'{extra} [id={entry['id']}].{dur_note}",
            data={
                "overlay": entry,
                "active_count": len(manager.active_items()),
                "grounded_via_vision": grounded_via_vision,
            },
        )


class DismissVisualOverlayTool(JarvisTool):
    spec = ToolSpec(
        name="dismiss_visual_overlay",
        description=(
            "Dismisses active over-screen J.A.R.V.I.S. visual overlays immediately. "
            "Pass 'overlay_id' to clear one specific overlay, or leave empty to clear all active visualisations."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "overlay_id",
                "string",
                "Optional overlay ID to dismiss; omit or leave empty to clear all active visual overlays.",
            ),
        ],
    )

    def __init__(self, manager: VisualOverlayManager | None = None) -> None:
        self._manager = manager

    def _resolve_manager(self, ctx: ToolContext) -> VisualOverlayManager | None:
        if self._manager is not None:
            return self._manager
        return getattr(ctx.orchestrator, "visual_manager", None)

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        manager = self._resolve_manager(ctx)
        if manager is None:
            return ToolResult.fail("Visual overlay manager is not initialized.")

        oid = str(args.get("overlay_id") or "").strip() or None
        removed, remaining = await manager.dismiss(oid)
        if oid:
            if removed:
                return ToolResult.ok(
                    f"Dismissed visual overlay '{oid}' ({len(remaining)} remaining).",
                    data={"removed": removed, "remaining": len(remaining)},
                )
            return ToolResult.ok(
                f"No active visual overlay matched '{oid}' ({len(remaining)} remaining).",
                data={"removed": 0, "remaining": len(remaining)},
            )
        if removed:
            return ToolResult.ok(
                f"Cleared {removed} active visual overlay{'s' if removed != 1 else ''}.",
                data={"removed": removed, "remaining": 0},
            )
        return ToolResult.ok(
            "No active visual overlays to dismiss.",
            data={"removed": 0, "remaining": 0},
        )


def visual_overlay_tools(manager: VisualOverlayManager) -> list[JarvisTool]:
    return [ShowVisualOverlayTool(manager), DismissVisualOverlayTool(manager)]
