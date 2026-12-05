"""
J.A.R.V.I.S. v5.5.0 — Over-System / Over-App AI Visualisations & Direct Screen Drawing Backend.

Provides:
  - VisualOverlayManager: thread-safe / async-safe overlay state, stacking (max 8),
    monotonic TTL auto-dismiss timers, and /ws/ui broadcast integration.
  - Tolerant parse_visual_items() accepting JSON arrays, wrapped objects, or plain
    newline/bullet-separated text so fast voice/LLM turns never fail on escaping.
  - Tolerant parse_draw_shapes() normalizing up to 48 vector drawing primitives
    (freehand, line, arrow, rect, circle, text, svg_path) to 0..1000 screen coords.
  - ShowVisualOverlayTool (show_visual_overlay) supporting self-made custom HTML/CSS/SVG/Canvas
    visualisations (preset='custom'), direct screen drawing (preset='draw'), and 7 fast
    presets with optional Gemini 4 Vision box_2d screen auto-grounding (with Privacy Shield).
  - DrawOnScreenTool (draw_on_screen) for freehand sketching, curved arrows, highlights,
    boxes, circles, labels, and SVG paths directly over the desktop, including one-shot
    multi-target Gemini Vision grounding (target / from_target / to_target).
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
    "custom",
    "draw",
    "timeline",
    "bullet_points",
    "highlight",
    "circle",
    "callout",
    "steps",
    "stats",
)

SCREEN_ANNOTATION_PRESETS: tuple[str, ...] = (
    "draw",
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
MAX_CUSTOM_HTML_BYTES = 65_536
MAX_DRAW_SHAPES = 48
MAX_DRAW_POINTS = 256
MAX_DRAW_TARGETS = 6
DEFAULT_CUSTOM_CARD_WIDTH = 440
DEFAULT_CUSTOM_CARD_HEIGHT = 380

_CODE_FENCE_RE = re.compile(r"^\s*```(?:json|html|svg|xml)?\s*|\s*```\s*$", re.IGNORECASE)
_HEX_COLOR_RE = re.compile(r"^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")
_UNSAFE_CUSTOM_TAGS_RE = re.compile(
    r"<\s*(?:iframe|object|embed|base)\b[^>]*>.*?</\s*(?:iframe|object|embed)\s*>|"
    r"<\s*(?:iframe|object|embed|base)\b[^>]*/?\s*>|"
    r"<\s*meta\b[^>]*http-equiv\s*=\s*['\"]?refresh['\"]?[^>]*>",
    re.IGNORECASE | re.DOTALL,
)
_SVG_PATH_SAFE_RE = re.compile(r"[^MmLlHhVvCcSsQqTtAaZz0-9.,eE+\-\s]")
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


def _sanitize_custom_html(raw_html: Any) -> str:
    """Strips markdown fences & unsafe embed tags, and enforces <= 64 KB UTF-8 cap."""
    if raw_html is None:
        return ""
    text = str(raw_html).strip()
    if not text:
        return ""
    cleaned = _CODE_FENCE_RE.sub("", text).strip()
    if not cleaned:
        return ""
    cleaned = _UNSAFE_CUSTOM_TAGS_RE.sub("", cleaned).strip()
    encoded = cleaned.encode("utf-8")
    if len(encoded) > MAX_CUSTOM_HTML_BYTES:
        cleaned = encoded[:MAX_CUSTOM_HTML_BYTES].decode("utf-8", errors="ignore").strip()
    return cleaned


def _prepare_custom_html(html: Any, svg: Any) -> str:
    """Builds custom HTML body markup, cleanly wrapping standalone `svg` shorthand when `html` is empty."""
    html_clean = _sanitize_custom_html(html)
    if html_clean:
        return html_clean
    svg_clean = _sanitize_custom_html(svg)
    if not svg_clean:
        return ""
    wrapped = (
        '<div class="jarvis-svg-wrap" '
        'style="display:flex;align-items:center;justify-content:center;width:100%;height:100%;">'
        f"{svg_clean}</div>"
    )
    return _sanitize_custom_html(wrapped)


def _normalize_shape_color(raw: Any, fallback: str = "theme") -> str:
    if raw is None:
        return fallback
    val = str(raw).strip()
    if not val:
        return fallback
    low = val.lower()
    if low in VALID_ACCENT_COLORS:
        return low
    if _HEX_COLOR_RE.match(val):
        return val
    return fallback


def _parse_point(pt: Any) -> list[float] | None:
    if isinstance(pt, (list, tuple)) and len(pt) >= 2:
        px = _coerce_float(pt[0])
        py = _coerce_float(pt[1])
        if px is not None and py is not None:
            return [round(_clamp(px, 0.0, 1000.0), 2), round(_clamp(py, 0.0, 1000.0), 2)]
    elif isinstance(pt, dict):
        px = _coerce_float(pt.get("x"))
        py = _coerce_float(pt.get("y"))
        if px is not None and py is not None:
            return [round(_clamp(px, 0.0, 1000.0), 2), round(_clamp(py, 0.0, 1000.0), 2)]
    return None


def _parse_box_2d(raw: Any) -> list[float] | None:
    if isinstance(raw, (list, tuple)) and len(raw) == 4:
        vals = [_coerce_float(v) for v in raw]
        if all(v is not None for v in vals):
            b0, b1, b2, b3 = [_clamp(float(v), 0.0, 1000.0) for v in vals]  # type: ignore[arg-type]
            return [
                round(min(b0, b2), 2),
                round(min(b1, b3), 2),
                round(max(b0, b2), 2),
                round(max(b1, b3), 2),
            ]
    return None


def _normalize_single_shape(raw: Any) -> dict[str, Any] | None:
    if not isinstance(raw, dict):
        return None
    raw_type = str(raw.get("type") or raw.get("kind") or raw.get("shape") or "").strip().lower()
    if not raw_type:
        return None

    if raw_type == "path":
        raw_type = "svg_path" if raw.get("d") and not raw.get("points") else "freehand"
    elif raw_type in ("polyline", "stroke", "pen", "scribble"):
        raw_type = "freehand"
    elif raw_type in ("box", "rectangle"):
        raw_type = "rect"
    elif raw_type == "ellipse":
        raw_type = "circle"
    elif raw_type == "label":
        raw_type = "text"

    color = _normalize_shape_color(raw.get("color") or raw.get("stroke") or raw.get("accent_color"), "theme")
    sw_in = _coerce_float(raw.get("stroke_width") if raw.get("stroke_width") is not None else raw.get("width_px"))
    default_sw = 4.0 if raw_type == "freehand" else 3.0
    stroke_width = round(_clamp(sw_in if sw_in is not None else default_sw, 1.0, 18.0), 2)
    fill = _coerce_bool(raw.get("fill"), False)
    dashed = _coerce_bool(raw.get("dashed"), False)
    label = str(raw.get("label") or "").strip()[:120]

    target = str(raw.get("target") or "").strip()[:160]
    from_target = str(raw.get("from_target") or "").strip()[:160]
    to_target = str(raw.get("to_target") or "").strip()[:160]

    def _attach_anchors(shape: dict[str, Any]) -> dict[str, Any]:
        if target:
            shape["target"] = target
        if from_target:
            shape["from_target"] = from_target
        if to_target:
            shape["to_target"] = to_target
        return shape

    if raw_type == "freehand":
        raw_pts = raw.get("points")
        pts: list[list[float]] = []
        if isinstance(raw_pts, list):
            for p in raw_pts[:MAX_DRAW_POINTS]:
                parsed = _parse_point(p)
                if parsed is not None:
                    pts.append(parsed)
        if len(pts) < 2 and not target:
            return None
        return _attach_anchors(
            {
                "type": "freehand",
                "points": pts,
                "color": color,
                "stroke_width": stroke_width,
                "smooth": _coerce_bool(raw.get("smooth"), True),
                "closed": _coerce_bool(raw.get("closed"), False),
                "fill": fill,
                "dashed": dashed,
                "label": label,
            }
        )

    if raw_type in ("line", "arrow"):
        pt_from = _parse_point(raw.get("from") if raw.get("from") is not None else raw.get("start"))
        if pt_from is None:
            x1 = _coerce_float(raw.get("x1"))
            y1 = _coerce_float(raw.get("y1"))
            if x1 is not None and y1 is not None:
                pt_from = [round(_clamp(x1, 0.0, 1000.0), 2), round(_clamp(y1, 0.0, 1000.0), 2)]

        pt_to = _parse_point(raw.get("to") if raw.get("to") is not None else raw.get("end"))
        if pt_to is None:
            x2 = _coerce_float(raw.get("x2"))
            y2 = _coerce_float(raw.get("y2"))
            if x2 is not None and y2 is not None:
                pt_to = [round(_clamp(x2, 0.0, 1000.0), 2), round(_clamp(y2, 0.0, 1000.0), 2)]

        if pt_from is None and not (from_target or target):
            return None
        if pt_to is None and not (to_target or target):
            return None

        out: dict[str, Any] = {
            "type": raw_type,
            "color": color,
            "stroke_width": stroke_width,
            "dashed": dashed,
            "label": label,
        }
        if pt_from is not None:
            out["from"] = pt_from
        if pt_to is not None:
            out["to"] = pt_to
        if raw_type == "arrow":
            curve_in = _coerce_float(raw.get("curve"))
            out["curve"] = round(_clamp(curve_in if curve_in is not None else 0.0, -1.0, 1.0), 3)
        return _attach_anchors(out)

    if raw_type == "rect":
        box = _parse_box_2d(raw.get("box_2d"))
        cr_in = _coerce_float(raw.get("corner_radius") if raw.get("corner_radius") is not None else raw.get("rx"))
        corner_radius = round(_clamp(cr_in if cr_in is not None else 12.0, 0.0, 100.0), 2)
        if box is not None:
            ymin, xmin, ymax, xmax = box
            x_r, y_r = xmin, ymin
            w_r = round(max(4.0, xmax - xmin), 2)
            h_r = round(max(4.0, ymax - ymin), 2)
            return _attach_anchors(
                {
                    "type": "rect",
                    "x": x_r,
                    "y": y_r,
                    "width": w_r,
                    "height": h_r,
                    "box_2d": box,
                    "corner_radius": corner_radius,
                    "color": color,
                    "stroke_width": stroke_width,
                    "fill": fill,
                    "dashed": dashed,
                    "label": label,
                }
            )
        x_in = _coerce_float(raw.get("x"))
        y_in = _coerce_float(raw.get("y"))
        w_in = _coerce_float(raw.get("width") if raw.get("width") is not None else raw.get("w"))
        h_in = _coerce_float(raw.get("height") if raw.get("height") is not None else raw.get("h"))
        if x_in is not None and y_in is not None:
            x_r = round(_clamp(x_in, 0.0, 1000.0), 2)
            y_r = round(_clamp(y_in, 0.0, 1000.0), 2)
            w_r = round(_clamp(w_in if w_in is not None else 160.0, 4.0, 1000.0), 2)
            h_r = round(_clamp(h_in if h_in is not None else 90.0, 4.0, 1000.0), 2)
            derived_box = [
                y_r,
                x_r,
                round(_clamp(y_r + h_r, 0.0, 1000.0), 2),
                round(_clamp(x_r + w_r, 0.0, 1000.0), 2),
            ]
            return _attach_anchors(
                {
                    "type": "rect",
                    "x": x_r,
                    "y": y_r,
                    "width": w_r,
                    "height": h_r,
                    "box_2d": derived_box,
                    "corner_radius": corner_radius,
                    "color": color,
                    "stroke_width": stroke_width,
                    "fill": fill,
                    "dashed": dashed,
                    "label": label,
                }
            )
        if target:
            return _attach_anchors(
                {
                    "type": "rect",
                    "corner_radius": corner_radius,
                    "color": color,
                    "stroke_width": stroke_width,
                    "fill": fill,
                    "dashed": dashed,
                    "label": label,
                }
            )
        return None

    if raw_type == "circle":
        box = _parse_box_2d(raw.get("box_2d"))
        if box is not None:
            ymin, xmin, ymax, xmax = box
            cx = round((xmin + xmax) / 2.0, 2)
            cy = round((ymin + ymax) / 2.0, 2)
            rx_val = round(max(4.0, (xmax - xmin) / 2.0), 2)
            ry_val = round(max(4.0, (ymax - ymin) / 2.0), 2)
            rad_val = round(max(rx_val, ry_val), 2)
            return _attach_anchors(
                {
                    "type": "circle",
                    "x": cx,
                    "y": cy,
                    "radius": rad_val,
                    "rx": rx_val,
                    "ry": ry_val,
                    "box_2d": box,
                    "color": color,
                    "stroke_width": stroke_width,
                    "fill": fill,
                    "dashed": dashed,
                    "label": label,
                }
            )
        x_in = _coerce_float(raw.get("x") if raw.get("x") is not None else raw.get("cx"))
        y_in = _coerce_float(raw.get("y") if raw.get("y") is not None else raw.get("cy"))
        rad_in = _coerce_float(raw.get("radius") if raw.get("radius") is not None else raw.get("r"))
        rx_in = _coerce_float(raw.get("rx"))
        ry_in = _coerce_float(raw.get("ry"))
        if x_in is not None and y_in is not None:
            cx = round(_clamp(x_in, 0.0, 1000.0), 2)
            cy = round(_clamp(y_in, 0.0, 1000.0), 2)
            if rx_in is not None or ry_in is not None:
                rx_val = round(_clamp(rx_in if rx_in is not None else (ry_in or rad_in or 45.0), 4.0, 500.0), 2)
                ry_val = round(_clamp(ry_in if ry_in is not None else (rx_in or rad_in or 45.0), 4.0, 500.0), 2)
                rad_val = round(_clamp(rad_in if rad_in is not None else (rx_val + ry_val) / 2.0, 4.0, 500.0), 2)
            else:
                rad_val = round(_clamp(rad_in if rad_in is not None else 45.0, 4.0, 500.0), 2)
                rx_val = rad_val
                ry_val = rad_val
            return _attach_anchors(
                {
                    "type": "circle",
                    "x": cx,
                    "y": cy,
                    "radius": rad_val,
                    "rx": rx_val,
                    "ry": ry_val,
                    "color": color,
                    "stroke_width": stroke_width,
                    "fill": fill,
                    "dashed": dashed,
                    "label": label,
                }
            )
        if target:
            return _attach_anchors(
                {
                    "type": "circle",
                    "color": color,
                    "stroke_width": stroke_width,
                    "fill": fill,
                    "dashed": dashed,
                    "label": label,
                }
            )
        return None

    if raw_type == "text":
        text_val = str(raw.get("text") or raw.get("label") or "").strip()[:240]
        if not text_val:
            if target:
                text_val = target[:120]
            else:
                return None
        size_in = _coerce_float(raw.get("size") if raw.get("size") is not None else raw.get("font_size"))
        size_val = round(_clamp(size_in if size_in is not None else 18.0, 10.0, 64.0), 1)
        badge_val = _coerce_bool(raw.get("badge"), True)
        x_in = _coerce_float(raw.get("x"))
        y_in = _coerce_float(raw.get("y"))
        if x_in is not None and y_in is not None:
            return _attach_anchors(
                {
                    "type": "text",
                    "x": round(_clamp(x_in, 0.0, 1000.0), 2),
                    "y": round(_clamp(y_in, 0.0, 1000.0), 2),
                    "text": text_val,
                    "size": size_val,
                    "badge": badge_val,
                    "color": color,
                }
            )
        if target:
            return _attach_anchors(
                {
                    "type": "text",
                    "text": text_val,
                    "size": size_val,
                    "badge": badge_val,
                    "color": color,
                }
            )
        return None

    if raw_type == "svg_path":
        d_raw = str(raw.get("d") or "").strip()
        d_clean = _SVG_PATH_SAFE_RE.sub("", d_raw).strip()[:4096]
        if not d_clean:
            return None
        return _attach_anchors(
            {
                "type": "svg_path",
                "d": d_clean,
                "color": color,
                "stroke_width": stroke_width,
                "fill": fill,
                "dashed": dashed,
                "label": label,
            }
        )

    return None


def parse_draw_shapes(shapes_json: Any) -> list[dict[str, Any]]:
    """
    Tolerantly parses `shapes_json` into up to 48 normalized 0..1000 screen drawing primitives.
    Accepts JSON arrays, `{"shapes": [...]}` wrappers, single shape dicts, Python lists, or markdown-fenced JSON.
    """
    if shapes_json is None:
        return []

    raw_list: list[Any] | None = None
    if isinstance(shapes_json, list):
        raw_list = shapes_json
    elif isinstance(shapes_json, dict):
        inner = shapes_json.get("shapes")
        raw_list = inner if isinstance(inner, list) else [shapes_json]
    else:
        text = str(shapes_json).strip()
        if not text:
            return []
        cleaned = _CODE_FENCE_RE.sub("", text).strip()
        parsed: Any = None
        try:
            parsed = json.loads(cleaned)
        except Exception:
            # Attempt substring extraction for fenced or slightly noisy LLM output
            start_arr = cleaned.find("[")
            end_arr = cleaned.rfind("]")
            start_obj = cleaned.find("{")
            end_obj = cleaned.rfind("}")
            candidates: list[str] = []
            if start_arr != -1 and end_arr > start_arr:
                candidates.append(cleaned[start_arr : end_arr + 1])
            if start_obj != -1 and end_obj > start_obj:
                candidates.append(cleaned[start_obj : end_obj + 1])
            for cand in candidates:
                try:
                    parsed = json.loads(cand)
                    break
                except Exception:
                    parsed = None
        if isinstance(parsed, list):
            raw_list = parsed
        elif isinstance(parsed, dict):
            inner = parsed.get("shapes")
            raw_list = inner if isinstance(inner, list) else [parsed]
        else:
            return []

    normalized: list[dict[str, Any]] = []
    for raw_shape in (raw_list or [])[:MAX_DRAW_SHAPES]:
        norm = _normalize_single_shape(raw_shape)
        if norm is not None:
            normalized.append(norm)
    return normalized


def _parse_json_object(raw_resp: Any) -> dict[str, Any] | None:
    if isinstance(raw_resp, dict):
        return raw_resp
    text = str(raw_resp or "").strip()
    if not text:
        return None
    cleaned = _CODE_FENCE_RE.sub("", text).strip()
    try:
        parsed = json.loads(cleaned)
        if isinstance(parsed, dict):
            return parsed
    except Exception:
        pass
    start = cleaned.find("{")
    end = cleaned.rfind("}")
    if start != -1 and end > start:
        try:
            parsed = json.loads(cleaned[start : end + 1])
            if isinstance(parsed, dict):
                return parsed
        except Exception:
            pass
    return None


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

        if preset == "draw":
            default_dur = 25.0
        elif preset == "custom":
            default_dur = 25.0
        elif preset in SCREEN_ANNOTATION_PRESETS:
            default_dur = 10.0
        else:
            default_dur = 18.0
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

        html_out = _prepare_custom_html(spec.get("html"), spec.get("svg")) if preset == "custom" else ""

        shapes_raw = spec.get("shapes")
        if preset == "draw":
            shapes_out = parse_draw_shapes(shapes_raw) if shapes_raw is not None else []
        else:
            shapes_out = []

        cw_in = _coerce_float(spec.get("card_width"))
        ch_in = _coerce_float(spec.get("card_height"))
        if preset == "custom":
            card_width: int | None = int(round(_clamp(cw_in if cw_in is not None else DEFAULT_CUSTOM_CARD_WIDTH, 260.0, 920.0)))
            card_height: int | None = int(round(_clamp(ch_in if ch_in is not None else DEFAULT_CUSTOM_CARD_HEIGHT, 140.0, 720.0)))
            interactive_out = _coerce_bool(spec.get("interactive"), default=True)
        else:
            card_width = int(round(_clamp(cw_in, 260.0, 920.0))) if cw_in is not None else None
            card_height = int(round(_clamp(ch_in, 140.0, 720.0))) if ch_in is not None else None
            interactive_out = _coerce_bool(spec.get("interactive"), default=False)

        entry: dict[str, Any] = {
            "id": oid,
            "preset": preset,
            "title": str(spec.get("title") or "").strip(),
            "subtitle": str(spec.get("subtitle") or "").strip(),
            "items": items,
            "html": html_out,
            "shapes": shapes_out,
            "card_width": card_width,
            "card_height": card_height,
            "interactive": interactive_out,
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


def _shape_has_renderable_coords(shape: dict[str, Any]) -> bool:
    st = shape.get("type")
    if st == "freehand":
        pts = shape.get("points")
        return isinstance(pts, list) and len(pts) >= 2
    if st in ("line", "arrow"):
        return isinstance(shape.get("from"), list) and isinstance(shape.get("to"), list)
    if st == "rect":
        return shape.get("x") is not None and shape.get("y") is not None and shape.get("width") is not None and shape.get("height") is not None
    if st == "circle":
        return shape.get("x") is not None and shape.get("y") is not None
    if st == "text":
        return shape.get("x") is not None and shape.get("y") is not None and bool(shape.get("text"))
    if st == "svg_path":
        return bool(shape.get("d"))
    return False


def _freehand_loop_for_box(box: list[float]) -> list[list[float]]:
    """Generates a smooth organic hand-drawn oval loop around a normalized 0..1000 box_2d."""
    import math

    ymin, xmin, ymax, xmax = box
    cx = (xmin + xmax) / 2.0
    cy = (ymin + ymax) / 2.0
    rx = max(14.0, (xmax - xmin) * 0.58)
    ry = max(12.0, (ymax - ymin) * 0.64)
    pts: list[list[float]] = []
    steps = 16
    for i in range(steps + 1):
        ang = (2.0 * math.pi * i) / steps
        px = _clamp(cx + rx * math.cos(ang), 0.0, 1000.0)
        py = _clamp(cy + ry * math.sin(ang), 0.0, 1000.0)
        pts.append([round(px, 2), round(py, 2)])
    return pts


async def _ground_draw_shapes_with_vision(
    shapes: list[dict[str, Any]],
    top_target: str,
    raw_monitor: str,
    ctx: ToolContext,
) -> tuple[list[dict[str, Any]], int, bool, str | None]:
    """
    Grounds any `target`, `from_target`, or `to_target` visual anchors across `shapes` (plus optional `top_target`)
    in ONE single multi-target Gemini Vision call with Privacy Shield protection.
    Returns (grounded_shapes, monitor_index, grounded_via_vision, error_message_or_none).
    """
    unique_targets: list[str] = []
    seen_lower: set[str] = set()

    def _add_target(desc: str | None) -> None:
        clean = str(desc or "").strip()
        if not clean:
            return
        key = clean.lower()
        if key not in seen_lower and len(unique_targets) < MAX_DRAW_TARGETS:
            seen_lower.add(key)
            unique_targets.append(clean)

    for sh in shapes:
        _add_target(sh.get("target"))
        _add_target(sh.get("from_target"))
        _add_target(sh.get("to_target"))
    _add_target(top_target)

    if not unique_targets:
        mon_idx = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)
        valid = [sh for sh in shapes if _shape_has_renderable_coords(sh)]
        return valid, mon_idx, False, None

    # Privacy Shield check before capturing monitors
    active_title = await asyncio.to_thread(get_foreground_window_title)
    if is_window_privacy_protected(active_title):
        return (
            [],
            0,
            False,
            f"Visual screen drawing target grounding blocked by Privacy Shield on sensitive window '{active_title}'.",
        )

    if not ctx.settings_store.current.gemini_api_key.strip():
        return (
            [],
            0,
            False,
            "Gemini API key is required to visually ground drawing targets (or pass explicit 0..1000 coordinates).",
        )

    captures = await asyncio.to_thread(capture_monitors_jpeg_sync, raw_monitor or "all", 1600)
    if not captures:
        if not await asyncio.to_thread(is_desktop_interactive):
            return (
                [],
                0,
                False,
                "Cannot capture display because the Windows desktop is locked or J.A.R.V.I.S. "
                "is running in a non-interactive session.",
            )
        return [], 0, False, "Could not capture desktop monitors for drawing target grounding."

    targets_json_str = json.dumps(unique_targets, ensure_ascii=False)
    prompt = (
        f"Locate ALL of the following UI elements or visual targets on the provided monitor screenshot(s): {targets_json_str}.\n"
        "Ignore any J.A.R.V.I.S. overlay/HUD window unless explicitly requested.\n"
        "Return ONLY a single compact JSON object with NO markdown fences matching this exact schema:\n"
        '{"monitor_number": 1, "targets": {"<exact target string>": {"found": true, "box_2d": [ymin, xmin, ymax, xmax]}}}\n'
        "Rules:\n"
        "- monitor_number is the 1-based Monitor number shown in the [Monitor N ...] label above the image where the targets appear.\n"
        "- Every key inside 'targets' MUST match one of the requested target strings verbatim.\n"
        "- box_2d is [ymin, xmin, ymax, xmax] normalized from 0 to 1000 on THAT monitor image (tight bounding box around each target).\n"
        '- If a target is not visible, set {"found": false} for that key.'
    )
    vision_client = _build_vision_client(ctx)
    raw_resp = await vision_client.analyze_images(
        images=captures,
        prompt=prompt,
        system_instruction="You are a pixel-accurate multi-target desktop UI locator. Return strictly valid JSON only.",
    )
    parsed = _parse_json_object(raw_resp)
    if parsed is None:
        return (
            [],
            0,
            False,
            f"Could not parse multi-target coordinates from Vision response: {str(raw_resp)[:160]}",
        )

    raw_targets = parsed.get("targets")
    if not isinstance(raw_targets, dict):
        # Tolerate single-target flat fallback response if only 1 target was requested
        if len(unique_targets) == 1 and parsed.get("found") and parsed.get("box_2d"):
            raw_targets = {unique_targets[0]: parsed}
        else:
            raw_targets = {}

    # Build exact + case-insensitive lookup maps of target -> normalized box_2d
    boxes_exact: dict[str, list[float]] = {}
    boxes_lower: dict[str, list[float]] = {}
    for k, v in raw_targets.items():
        if not isinstance(v, dict) or not v.get("found"):
            continue
        box = _parse_box_2d(v.get("box_2d"))
        if box is None:
            continue
        ymin, xmin, ymax, xmax = box
        if (xmax - xmin) < 16.0:
            mid_x = (xmin + xmax) / 2.0
            xmin, xmax = _clamp(mid_x - 8.0, 0.0, 1000.0), _clamp(mid_x + 8.0, 0.0, 1000.0)
        if (ymax - ymin) < 14.0:
            mid_y = (ymin + ymax) / 2.0
            ymin, ymax = _clamp(mid_y - 7.0, 0.0, 1000.0), _clamp(mid_y + 7.0, 0.0, 1000.0)
        clean_box = [round(ymin, 2), round(xmin, 2), round(ymax, 2), round(xmax, 2)]
        k_str = str(k).strip()
        boxes_exact[k_str] = clean_box
        boxes_lower[k_str.lower()] = clean_box

    def _lookup_box(desc: str | None) -> list[float] | None:
        clean = str(desc or "").strip()
        if not clean:
            return None
        return boxes_exact.get(clean) or boxes_lower.get(clean.lower())

    def _box_center(box: list[float]) -> list[float]:
        ymin, xmin, ymax, xmax = box
        return [round((xmin + xmax) / 2.0, 2), round((ymin + ymax) / 2.0, 2)]

    # Resolve 1-based spatial monitor index
    mon_from_loc = 0
    try:
        mon_from_loc = int(parsed.get("monitor_number") or 0)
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

    top_box = _lookup_box(top_target) if top_target else None
    grounded_shapes: list[dict[str, Any]] = []
    any_grounded = False

    for orig in shapes:
        sh = dict(orig)
        st = sh.get("type")

        from_t = sh.get("from_target")
        to_t = sh.get("to_target")
        t_desc = sh.get("target")

        if from_t:
            fb = _lookup_box(from_t)
            if fb is not None:
                sh["from"] = _box_center(fb)
                any_grounded = True
        if to_t:
            tb = _lookup_box(to_t)
            if tb is not None:
                sh["to"] = _box_center(tb)
                any_grounded = True

        t_box = _lookup_box(t_desc) if t_desc else None
        if t_box is None and top_box is not None and not _shape_has_renderable_coords(sh):
            t_box = top_box

        if t_box is not None:
            ymin, xmin, ymax, xmax = t_box
            cx = round((xmin + xmax) / 2.0, 2)
            cy = round((ymin + ymax) / 2.0, 2)
            bw = round(max(16.0, xmax - xmin), 2)
            bh = round(max(14.0, ymax - ymin), 2)
            any_grounded = True

            if st == "rect":
                sh["x"] = xmin
                sh["y"] = ymin
                sh["width"] = bw
                sh["height"] = bh
                sh["box_2d"] = t_box
            elif st == "circle":
                rx_v = round(bw / 2.0, 2)
                ry_v = round(bh / 2.0, 2)
                sh["x"] = cx
                sh["y"] = cy
                sh["rx"] = rx_v
                sh["ry"] = ry_v
                sh["radius"] = round(max(rx_v, ry_v), 2)
                sh["box_2d"] = t_box
            elif st == "text":
                sh["x"] = cx
                sh["y"] = round(_clamp(ymin - 18.0 if ymin > 50.0 else ymax + 22.0, 12.0, 988.0), 2)
                sh["box_2d"] = t_box
            elif st in ("line", "arrow"):
                if "to" not in sh:
                    sh["to"] = [cx, cy]
                if "from" not in sh:
                    off_x = -120.0 if cx > 620.0 else 120.0
                    off_y = 80.0 if cy < 220.0 else -80.0
                    sh["from"] = [
                        round(_clamp(cx + off_x, 20.0, 980.0), 2),
                        round(_clamp(cy + off_y, 20.0, 980.0), 2),
                    ]
            elif st == "freehand" and not sh.get("points"):
                sh["points"] = _freehand_loop_for_box(t_box)
                sh["closed"] = True

        if _shape_has_renderable_coords(sh):
            grounded_shapes.append(sh)

    if not grounded_shapes:
        return (
            [],
            monitor_index,
            any_grounded,
            f"Could not visually locate requested drawing target(s): {', '.join(unique_targets)}.",
        )
    return grounded_shapes, monitor_index, any_grounded, None


async def _execute_draw_overlay(
    manager: VisualOverlayManager,
    args: dict[str, Any],
    ctx: ToolContext,
    *,
    default_replace: bool = False,
) -> ToolResult:
    """Shared execution pipeline for DrawOnScreenTool and ShowVisualOverlayTool(preset='draw')."""
    shapes = parse_draw_shapes(args.get("shapes_json") if args.get("shapes_json") is not None else args.get("shapes"))
    if not shapes:
        return ToolResult.fail(
            "draw_on_screen requires 'shapes_json' containing at least one valid drawing primitive "
            "(freehand, arrow, line, rect, circle, text, or svg_path)."
        )

    title = str(args.get("title") or "").strip()
    subtitle = str(args.get("subtitle") or "").strip()
    top_target = str(args.get("target") or "").strip()
    raw_monitor = str(args.get("monitor") or "").strip()
    accent_color = str(args.get("accent_color") or "theme").strip().lower()
    if accent_color not in VALID_ACCENT_COLORS:
        accent_color = "theme"
    replace = _coerce_bool(args.get("replace"), default=default_replace)

    dur_in = _coerce_float(args.get("duration_sec"))
    duration_sec = _clamp(dur_in, 0.0, 180.0) if dur_in is not None else 25.0

    grounded_shapes, monitor_index, grounded_via_vision, err = await _ground_draw_shapes_with_vision(
        shapes=shapes,
        top_target=top_target,
        raw_monitor=raw_monitor,
        ctx=ctx,
    )
    if err:
        return ToolResult.fail(err)

    entry = await manager.show(
        {
            "preset": "draw",
            "title": title,
            "subtitle": subtitle,
            "shapes": grounded_shapes,
            "monitor_index": monitor_index,
            "accent_color": accent_color,
            "duration_sec": duration_sec,
        },
        replace=replace,
    )

    n_shapes = len(entry["shapes"])
    desc_label = entry["title"] or "Screen Drawing"
    mon_tag = f" on Monitor {monitor_index}" if monitor_index >= 1 else ""
    src_tag = " via Vision grounding" if grounded_via_vision else ""
    dur_note = f" Auto-dismisses in {int(round(duration_sec))}s." if duration_sec > 0 else " Pinned until dismissed."

    return ToolResult.ok(
        f"Drew '{desc_label}' ({n_shapes} shape{'s' if n_shapes != 1 else ''}){mon_tag}{src_tag} [id={entry['id']}].{dur_note}",
        data={
            "overlay": entry,
            "shape_count": n_shapes,
            "active_count": len(manager.active_items()),
            "grounded_via_vision": grounded_via_vision,
        },
    )


class ShowVisualOverlayTool(JarvisTool):
    spec = ToolSpec(
        name="show_visual_overlay",
        description=(
            "Projects a click-through Iron-Man holographic visualisation directly over the Windows desktop and active apps. "
            "PREFERRED for bespoke visuals: use preset='custom' with self-made 'html' (HTML/CSS/SVG/Canvas/JS) or 'svg' "
            "shorthand to craft tailored diagrams, charts, graphs, flowcharts, math plots, mind maps, comparison matrices, "
            "tables, gauges, schematics, or interactive mini-widgets (sliders/tabs/calculators) inside a sleek glass HUD card. "
            "For direct over-screen drawing (freehand strokes, arrows, boxes, circles, labels), use draw_on_screen or preset='draw' "
            "with 'shapes_json'. Built-in fast shortcuts: HUD cards ('timeline', 'bullet_points', 'steps', 'stats') and "
            "over-app screen annotations ('highlight', 'circle', 'callout' with 'target' Vision grounding or 0..1000 x/y coords). "
            "Set replace=false to layer multiple visualisations together."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "preset",
                "string",
                "Visualisation preset: 'custom' (preferred for self-made HTML/SVG visuals), 'draw', 'timeline', 'bullet_points', 'steps', 'stats', 'highlight', 'circle', or 'callout'.",
                required=True,
                enum=list(VALID_VISUAL_PRESETS),
            ),
            ToolParam("title", "string", "Optional heading or annotation label."),
            ToolParam("subtitle", "string", "Optional secondary line, summary, or callout explanation."),
            ToolParam(
                "html",
                "string",
                "Self-made HTML/CSS/SVG/Canvas/JS body markup for preset='custom' (<= 64 KB, sandboxed with Stark dark-glass CSS variables --accent, --text, --muted, --border).",
            ),
            ToolParam(
                "svg",
                "string",
                "Shorthand standalone self-made <svg>...</svg> markup for preset='custom' (auto-wrapped cleanly if 'html' is empty).",
            ),
            ToolParam(
                "shapes_json",
                "string",
                "JSON array of vector drawing primitives (freehand, arrow, line, rect, circle, text, svg_path) in 0..1000 coords for preset='draw'.",
            ),
            ToolParam(
                "card_width",
                "integer",
                "Preferred width in CSS px for preset='custom' cards (default 440, clamped 260..920).",
            ),
            ToolParam(
                "card_height",
                "integer",
                "Preferred content height in CSS px for preset='custom' cards (default 380, clamped 140..720).",
            ),
            ToolParam(
                "interactive",
                "boolean",
                "If true (default for preset='custom'), hovering inside the card lets the user scroll or interact with buttons/sliders while outside stays 100% click-through.",
            ),
            ToolParam(
                "items_json",
                "string",
                "Items for timeline/bullet_points/steps/stats: JSON array string OR plain newline-separated lines.",
            ),
            ToolParam(
                "target",
                "string",
                "Natural-language UI element on screen to visually locate & annotate with highlight, circle, callout, or draw.",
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
                "Auto-dismiss timeout in seconds (default 25 for custom/draw, 18 for HUD cards, 10 for screen annotations; 0 stays until dismissed; max 180).",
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

        if preset == "draw":
            return await _execute_draw_overlay(manager, args, ctx, default_replace=True)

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

        if preset == "custom":
            default_dur = 25.0
        elif preset in SCREEN_ANNOTATION_PRESETS:
            default_dur = 10.0
        else:
            default_dur = 18.0
        dur_in = _coerce_float(args.get("duration_sec"))
        duration_sec = _clamp(dur_in, 0.0, 180.0) if dur_in is not None else default_dur

        items = parse_visual_items(preset, args.get("items_json"))
        custom_html = ""
        card_width: int | None = None
        card_height: int | None = None
        interactive_flag = False

        box_2d: list[float] | None = None
        x_val = _coerce_float(args.get("x"))
        y_val = _coerce_float(args.get("y"))
        w_val = _coerce_float(args.get("width"))
        h_val = _coerce_float(args.get("height"))
        monitor_index = 0
        grounded_via_vision = False

        if preset == "custom":
            custom_html = _prepare_custom_html(args.get("html"), args.get("svg"))
            if not custom_html:
                return ToolResult.fail(
                    "Preset 'custom' requires self-made 'html' or 'svg' markup."
                )
            cw_in = _coerce_float(args.get("card_width"))
            ch_in = _coerce_float(args.get("card_height"))
            card_width = int(round(_clamp(cw_in if cw_in is not None else DEFAULT_CUSTOM_CARD_WIDTH, 260.0, 920.0)))
            card_height = int(round(_clamp(ch_in if ch_in is not None else DEFAULT_CUSTOM_CARD_HEIGHT, 140.0, 720.0)))
            interactive_flag = _coerce_bool(args.get("interactive"), default=True)
            monitor_index = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)
        elif preset in SCREEN_ANNOTATION_PRESETS:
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
                "html": custom_html,
                "card_width": card_width,
                "card_height": card_height,
                "interactive": interactive_flag,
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
        if preset == "custom":
            extra = f" ({entry['card_width']}x{entry['card_height']}px custom HUD)"
        elif preset in SCREEN_ANNOTATION_PRESETS and entry["box_2d"] is not None:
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


class DrawOnScreenTool(JarvisTool):
    spec = ToolSpec(
        name="draw_on_screen",
        description=(
            "Draws directly over the Windows desktop and active applications on a 100% click-through animated laser vector canvas. "
            "Supports freehand strokes, curved/straight arrows, lines, rounded boxes, circles/ellipses, floating text/badges, and raw SVG paths "
            "in normalized 0..1000 screen coordinates. Any shape may also include 'target', 'from_target', or 'to_target' natural-language "
            "descriptions to auto-ground exact screen coordinates in ONE Gemini Vision call (with Privacy Shield). "
            "Defaults to replace=false so consecutive strokes and annotations layer naturally until cleared."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "shapes_json",
                "string",
                (
                    "JSON array of vector shapes (up to 48) in 0..1000 screen coordinates: "
                    '{"type":"freehand","points":[[x,y],...],"smooth":true}, '
                    '{"type":"arrow","from":[x1,y1],"to":[x2,y2],"curve":0.2,"from_target?":"...","to_target?":"..."}, '
                    '{"type":"line","from":[x1,y1],"to":[x2,y2]}, '
                    '{"type":"rect","x":...,"y":...,"width":...,"height":...,"box_2d?":[...],"target?":"..."}, '
                    '{"type":"circle","x":...,"y":...,"radius":...,"rx?":...,"ry?":...,"target?":"..."}, '
                    '{"type":"text","x":...,"y":...,"text":"...","size":18,"badge":true,"target?":"..."}, '
                    '{"type":"svg_path","d":"M ... Q ... L ..."}.'
                ),
                required=True,
            ),
            ToolParam("title", "string", "Optional short label shown on the tiny corner 'Clear ×' pill."),
            ToolParam(
                "target",
                "string",
                "Optional top-level screen UI element description to visually anchor shapes that omit explicit coordinates.",
            ),
            ToolParam(
                "monitor",
                "string",
                "Optional monitor selector: 'primary', 'left', 'right', '1', '2', or 'all'.",
            ),
            ToolParam(
                "accent_color",
                "string",
                "Default accent color for shapes using 'theme' ('theme', 'amber', 'cyan', 'emerald', 'red', 'white').",
                enum=list(VALID_ACCENT_COLORS),
            ),
            ToolParam(
                "duration_sec",
                "number",
                "Auto-dismiss timeout in seconds (default 25; 0 stays until dismissed; max 180).",
            ),
            ToolParam(
                "replace",
                "boolean",
                "If false (default), layers new strokes onto existing drawings/overlays; set true to replace all existing overlays.",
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
        return await _execute_draw_overlay(manager, args, ctx, default_replace=False)


class DismissVisualOverlayTool(JarvisTool):
    spec = ToolSpec(
        name="dismiss_visual_overlay",
        description=(
            "Dismisses active over-screen J.A.R.V.I.S. visual overlays and drawings immediately. "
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
    return [ShowVisualOverlayTool(manager), DrawOnScreenTool(manager), DismissVisualOverlayTool(manager)]
