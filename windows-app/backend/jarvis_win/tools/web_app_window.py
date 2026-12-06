"""
J.A.R.V.I.S. v6.1.0 — Floating Movable & Resizable Interactive Web App Windows Backend.

Provides:
  - `sanitize_web_app_html()` & `wrap_sandboxed_web_app_html()`: strict offline CSP
    enforcement (`default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; ...`),
    unsafe embed/meta-refresh stripping, Stark dark-glass CSS variables, and 128 KB UTF-8 cap.
  - `WebAppSession` & `WebAppWindowManager`: thread/async-safe manager for up to 4 concurrent
    floating interactive mini-app windows with 10-step HTML undo history per window, monotonic
    revision counter, bounds tracking (`bounds_seq`), and `/ws/ui` broadcasts (`web_app_updated`,
    `web_app_closed`).
  - 2 AI Tools via `web_app_tools()`:
      * `open_web_app_window` (10 instant offline presets + custom AI-generated HTML5/CSS3/JS mini-apps + direct HTML)
      * `control_web_app_window` (`update`, `undo`, `move`, `resize`, `switch_preset`, `reload`, `list`, `close`, `close_all`)
"""

from __future__ import annotations

import copy
import json
import logging
import re
import threading
import time
import uuid
from typing import Any, Awaitable, Callable

from ..agent.model_router import route_model_for_task
from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .web_app_presets import (
    VALID_WEB_APP_PRESETS,
    WEB_APP_CSP,
    WEB_APP_PRESET_CATALOG,
    _hex_to_rgb_triplet,
    get_preset_meta,
    render_preset_html,
    resolve_preset_key,
)

log = logging.getLogger("jarvis.web_app")

MAX_WEB_APP_WINDOWS = 4
MAX_WEB_APP_HISTORY = 10
MAX_WEB_APP_HTML_BYTES = 131_072  # 128 KB UTF-8 cap

DEFAULT_WEB_APP_WIDTH = 380
DEFAULT_WEB_APP_HEIGHT = 440
MIN_WEB_APP_WIDTH = 260
MIN_WEB_APP_HEIGHT = 220
MAX_WEB_APP_WIDTH = 1280
MAX_WEB_APP_HEIGHT = 960

VALID_WEB_APP_POSITIONS: tuple[str, ...] = (
    "top_right",
    "top_left",
    "bottom_right",
    "bottom_left",
    "center",
)

VALID_WEB_APP_SIZE_PRESETS: dict[str, tuple[int, int]] = {
    "small": (320, 360),
    "medium": (400, 460),
    "large": (560, 620),
}

VALID_COMPLEXITY_CHOICES: tuple[str, ...] = ("auto", "simple", "complex", "frontier")

VALID_WEB_APP_CONTROL_ACTIONS: tuple[str, ...] = (
    "update",
    "undo",
    "move",
    "resize",
    "switch_preset",
    "reload",
    "list",
    "close",
    "close_all",
)

_CODE_FENCE_RE = re.compile(r"^\s*```(?:html|htm|json|xml|svg)?\s*|\s*```\s*$", re.IGNORECASE)
_UNSAFE_PAIRED_TAGS_RE = re.compile(
    r"<\s*(?:iframe|object|embed)\b[^>]*>.*?</\s*(?:iframe|object|embed)\s*>",
    re.IGNORECASE | re.DOTALL,
)
_UNSAFE_SINGLE_TAGS_RE = re.compile(
    r"<\s*(?:iframe|object|embed|base)\b[^>]*/?\s*>",
    re.IGNORECASE | re.DOTALL,
)
_META_REFRESH_RE = re.compile(
    r"<\s*meta\b[^>]*http-equiv\s*=\s*['\"]?\s*refresh\s*['\"]?[^>]*>",
    re.IGNORECASE | re.DOTALL,
)
_META_CSP_RE = re.compile(
    r"<\s*meta\b[^>]*http-equiv\s*=\s*['\"]?\s*content-security-policy\s*['\"]?[^>]*>",
    re.IGNORECASE | re.DOTALL,
)
_HEAD_OPEN_RE = re.compile(r"<\s*head\b[^>]*>", re.IGNORECASE)
_HTML_OPEN_RE = re.compile(r"<\s*html\b[^>]*>", re.IGNORECASE)
_FULL_DOC_RE = re.compile(r"<\s*(?:!doctype\s+html|html\b)", re.IGNORECASE)
_HTML_FRAGMENT_RE = re.compile(
    r"<\s*(?:!doctype|html|head|body|div|main|section|style|script|svg|canvas)\b",
    re.IGNORECASE,
)


def _clamp(val: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, float(val)))


def _coerce_int(val: Any, default: int | None = None) -> int | None:
    if val is None or val == "":
        return default
    try:
        return int(round(float(val)))
    except (TypeError, ValueError):
        return default


def resolve_theme_accent_hex(hud_color_theme: str | None) -> str:
    raw = str(hud_color_theme or "").strip().upper()
    if raw in ("ARC_FROST", "STARK_FROST", "ARC_CYAN"):
        return "#7DD3FC"
    if raw in ("OBSIDIAN_MONO", "STEALTH_BLUE"):
        return "#F4F4F5"
    return "#F0B44C"


def parse_config_json(raw: Any) -> dict[str, Any]:
    """Tolerantly parses optional `config_json` into a dict (returns {} on empty/invalid)."""
    if raw is None or raw == "":
        return {}
    if isinstance(raw, dict):
        return copy.deepcopy(raw)
    text = _CODE_FENCE_RE.sub("", str(raw).strip()).strip()
    if not text:
        return {}
    try:
        parsed = json.loads(text)
        if isinstance(parsed, dict):
            return parsed
    except Exception:
        s = text.find("{")
        e = text.rfind("}")
        if s != -1 and e > s:
            try:
                parsed = json.loads(text[s : e + 1])
                if isinstance(parsed, dict):
                    return parsed
            except Exception:
                pass
    return {}


def sanitize_web_app_html(raw_html: Any) -> str:
    """
    Strips markdown fences, dangerous embed/redirect tags (`<iframe>`, `<object>`, `<embed>`,
    `<base>`, `<meta http-equiv="refresh">`), and enforces the 128 KB UTF-8 ceiling.
    """
    if raw_html is None:
        return ""
    text = str(raw_html).strip()
    if not text:
        return ""
    cleaned = _CODE_FENCE_RE.sub("", text).strip()
    if not cleaned:
        return ""
    # Iteratively strip paired then unpaired unsafe tags so nested attempts cannot survive
    for _ in range(3):
        prev = cleaned
        cleaned = _UNSAFE_PAIRED_TAGS_RE.sub("", cleaned)
        cleaned = _UNSAFE_SINGLE_TAGS_RE.sub("", cleaned)
        cleaned = _META_REFRESH_RE.sub("", cleaned)
        if cleaned == prev:
            break
    cleaned = cleaned.strip()
    encoded = cleaned.encode("utf-8")
    if len(encoded) > MAX_WEB_APP_HTML_BYTES:
        cleaned = encoded[:MAX_WEB_APP_HTML_BYTES].decode("utf-8", errors="ignore").strip()
    return cleaned


def wrap_sandboxed_web_app_html(raw_html: Any, accent_hex: str = "#F0B44C") -> str:
    """
    Sanitizes HTML and guarantees strict offline Content-Security-Policy + Stark dark-glass
    CSS custom properties (`--accent`, `--accent-rgb`, `--bg`, `--surface`, `--text`, `--muted`, `--border`).
    """
    cleaned = sanitize_web_app_html(raw_html)
    if not cleaned:
        return ""

    clean_hex, rgb_str = _hex_to_rgb_triplet(accent_hex)
    csp_meta = f'<meta http-equiv="Content-Security-Policy" content="{WEB_APP_CSP}">'
    stark_vars_style = (
        "<style id=\"jarvis-stark-vars\">"
        f":root{{--accent:{clean_hex};--accent-rgb:{rgb_str};--bg:#070a10;"
        "--surface:rgba(15,20,30,0.88);--text:#f1f5f9;--muted:#94a3b8;--border:rgba(255,255,255,0.11);}"
        "html,body{background-color:var(--bg);color:var(--text);}"
        "</style>"
    )

    if _FULL_DOC_RE.search(cleaned):
        # Replace any weaker CSP meta tag with our strict offline CSP
        doc = _META_CSP_RE.sub("", cleaned)
        inject_block = csp_meta + ("\n" + stark_vars_style if "--accent:" not in doc else "")
        m_head = _HEAD_OPEN_RE.search(doc)
        if m_head:
            pos = m_head.end()
            out = doc[:pos] + "\n" + inject_block + "\n" + doc[pos:]
        else:
            m_html = _HTML_OPEN_RE.search(doc)
            if m_html:
                pos = m_html.end()
                out = doc[:pos] + f"\n<head><meta charset=\"utf-8\">{inject_block}</head>\n" + doc[pos:]
            else:
                out = f"<!DOCTYPE html>\n<html><head><meta charset=\"utf-8\">{inject_block}</head><body>{doc}</body></html>"
    else:
        out = (
            "<!DOCTYPE html>\n"
            '<html lang="en">\n'
            "<head>\n"
            '<meta charset="utf-8">\n'
            '<meta name="viewport" content="width=device-width,initial-scale=1">\n'
            f"{csp_meta}\n"
            f"{stark_vars_style}\n"
            "<style>"
            "*{box-sizing:border-box;}html,body{margin:0;padding:0;width:100%;height:100%;"
            "font-family:'Segoe UI Variable','Segoe UI',system-ui,sans-serif;overflow:auto;}"
            "</style>\n"
            "</head>\n"
            f"<body>\n{cleaned}\n</body>\n"
            "</html>"
        )

    encoded = out.encode("utf-8")
    if len(encoded) > MAX_WEB_APP_HTML_BYTES:
        out = encoded[:MAX_WEB_APP_HTML_BYTES].decode("utf-8", errors="ignore").strip()
    return out


class WebAppSession:
    """In-memory session state for one movable, resizable floating interactive web app window."""

    def __init__(
        self,
        window_id: str,
        html: str,
        *,
        title: str = "J.A.R.V.I.S. Mini-App",
        kind: str = "custom",
        preset_id: str | None = None,
        config: dict[str, Any] | None = None,
        accent_hex: str = "#F0B44C",
        bounds: dict[str, Any] | None = None,
        model_used: str = "",
        last_action: str = "Opened mini-app",
    ) -> None:
        now_ms = int(time.time() * 1000)
        self.window_id = window_id
        self.title = (title or "J.A.R.V.I.S. Mini-App").strip()[:80]
        self.kind = "preset" if kind == "preset" else "custom"
        self.preset_id = preset_id
        self.config: dict[str, Any] = copy.deepcopy(config) if isinstance(config, dict) else {}
        self.accent_hex = accent_hex
        self.html = html
        self.revision: int = 1
        self.undo_stack: list[dict[str, Any]] = []
        self.bounds: dict[str, Any] = dict(
            bounds
            or {
                "x": None,
                "y": None,
                "width": DEFAULT_WEB_APP_WIDTH,
                "height": DEFAULT_WEB_APP_HEIGHT,
                "position": "top_right",
                "pinned": True,
                "bounds_seq": 1,
            }
        )
        self.bounds.setdefault("bounds_seq", 1)
        self.model_used = model_used
        self.created_at_ms = now_ms
        self.updated_at_ms = now_ms
        self.last_action = last_action[:160]

    def push_undo_snapshot(self) -> None:
        self.undo_stack.append(
            {
                "html": self.html,
                "title": self.title,
                "kind": self.kind,
                "preset_id": self.preset_id,
                "config": copy.deepcopy(self.config),
                "accent_hex": self.accent_hex,
                "model_used": self.model_used,
            }
        )
        if len(self.undo_stack) > MAX_WEB_APP_HISTORY:
            self.undo_stack.pop(0)

    def to_meta(self) -> dict[str, Any]:
        return {
            "window_id": self.window_id,
            "title": self.title,
            "kind": self.kind,
            "preset_id": self.preset_id,
            "revision": self.revision,
            "can_undo": len(self.undo_stack) > 0,
            "undo_depth": len(self.undo_stack),
            "bounds": dict(self.bounds),
            "model_used": self.model_used,
            "last_action": self.last_action,
            "created_at_ms": self.created_at_ms,
            "updated_at_ms": self.updated_at_ms,
        }


class WebAppWindowManager:
    """Thread-safe & async-safe manager for up to 4 concurrent floating interactive web app windows."""

    def __init__(self, emit_ui: Callable[[dict[str, Any]], Awaitable[None]] | None = None) -> None:
        self._emit_ui = emit_ui
        self._lock = threading.RLock()
        self._sessions: dict[str, WebAppSession] = {}
        self._active_window_id: str | None = None

    async def _broadcast(self, payload: dict[str, Any]) -> None:
        if self._emit_ui is None:
            return
        try:
            await self._emit_ui(payload)
        except Exception as exc:
            log.debug("Web app UI broadcast skipped: %s", exc)

    def list_sessions(self) -> list[dict[str, Any]]:
        with self._lock:
            return [s.to_meta() for s in self._sessions.values()]

    def preset_catalog(self) -> list[dict[str, Any]]:
        return copy.deepcopy(WEB_APP_PRESET_CATALOG)

    def get_session(self, window_id: str | None = None) -> WebAppSession | None:
        with self._lock:
            wid = str(window_id or "").strip()
            if wid:
                return self._sessions.get(wid)
            if self._active_window_id and self._active_window_id in self._sessions:
                return self._sessions[self._active_window_id]
            if not self._sessions:
                return None
            return max(self._sessions.values(), key=lambda s: s.updated_at_ms)

    def get_html(self, window_id: str) -> str | None:
        with self._lock:
            sess = self._sessions.get(str(window_id or "").strip())
            if sess is None:
                return None
            return sess.html

    async def open_preset(
        self,
        preset_key: str,
        *,
        config: dict[str, Any] | None = None,
        title: str | None = None,
        position: str | None = None,
        width: int | None = None,
        height: int | None = None,
        window_id: str | None = None,
        accent_hex: str = "#F0B44C",
    ) -> tuple[dict[str, Any] | None, str | None]:
        resolved = resolve_preset_key(preset_key)
        if resolved is None:
            return None, f"Unknown web app preset '{preset_key}'. Valid presets: {', '.join(VALID_WEB_APP_PRESETS)}."
        pmeta = get_preset_meta(resolved) or {}
        cfg = config if isinstance(config, dict) else {}
        html = render_preset_html(resolved, config=cfg, accent_hex=accent_hex)
        app_title = (title or str(pmeta.get("title") or resolved)).strip()[:80]
        def_w = int(pmeta.get("default_width") or DEFAULT_WEB_APP_WIDTH)
        def_h = int(pmeta.get("default_height") or DEFAULT_WEB_APP_HEIGHT)
        return await self._open_or_replace(
            html=html,
            title=app_title,
            kind="preset",
            preset_id=resolved,
            config=cfg,
            accent_hex=accent_hex,
            position=position,
            width=width if width is not None else def_w,
            height=height if height is not None else def_h,
            window_id=window_id,
            model_used="",
            last_action=f"Opened preset '{resolved}'",
            explicit_resize=(width is not None or height is not None),
        )

    async def open_html(
        self,
        raw_html: str,
        *,
        title: str | None = None,
        position: str | None = None,
        width: int | None = None,
        height: int | None = None,
        window_id: str | None = None,
        accent_hex: str = "#F0B44C",
        model_used: str = "",
        last_action: str = "Opened custom mini-app",
    ) -> tuple[dict[str, Any] | None, str | None]:
        safe_html = wrap_sandboxed_web_app_html(raw_html, accent_hex=accent_hex)
        if not safe_html:
            return None, "Provided HTML content was empty after sanitization."
        return await self._open_or_replace(
            html=safe_html,
            title=(title or "Custom Mini-App").strip()[:80],
            kind="custom",
            preset_id=None,
            config={},
            accent_hex=accent_hex,
            position=position,
            width=width if width is not None else DEFAULT_WEB_APP_WIDTH,
            height=height if height is not None else DEFAULT_WEB_APP_HEIGHT,
            window_id=window_id,
            model_used=model_used,
            last_action=last_action,
            explicit_resize=(width is not None or height is not None),
        )

    async def _open_or_replace(
        self,
        *,
        html: str,
        title: str,
        kind: str,
        preset_id: str | None,
        config: dict[str, Any],
        accent_hex: str,
        position: str | None,
        width: int,
        height: int,
        window_id: str | None,
        model_used: str,
        last_action: str,
        explicit_resize: bool,
    ) -> tuple[dict[str, Any] | None, str | None]:
        pos = str(position or "top_right").strip().lower()
        if pos not in VALID_WEB_APP_POSITIONS:
            pos = "top_right"
        win_w = int(_clamp(width, MIN_WEB_APP_WIDTH, MAX_WEB_APP_WIDTH))
        win_h = int(_clamp(height, MIN_WEB_APP_HEIGHT, MAX_WEB_APP_HEIGHT))

        evicted_ids: list[str] = []
        with self._lock:
            target_id = str(window_id or "").strip()
            existing = self._sessions.get(target_id) if target_id else None
            if existing is not None:
                existing.push_undo_snapshot()
                existing.html = html
                existing.title = title
                existing.kind = kind
                existing.preset_id = preset_id
                existing.config = copy.deepcopy(config)
                existing.accent_hex = accent_hex
                existing.model_used = model_used
                existing.revision += 1
                existing.updated_at_ms = int(time.time() * 1000)
                existing.last_action = last_action[:160]
                if position is not None or explicit_resize:
                    if position is not None:
                        existing.bounds["position"] = pos
                        existing.bounds["x"] = None
                        existing.bounds["y"] = None
                    if explicit_resize:
                        existing.bounds["width"] = win_w
                        existing.bounds["height"] = win_h
                    existing.bounds["bounds_seq"] = int(existing.bounds.get("bounds_seq", 1)) + 1
                self._active_window_id = existing.window_id
                meta = existing.to_meta()
            else:
                while len(self._sessions) >= MAX_WEB_APP_WINDOWS:
                    oldest = min(self._sessions.values(), key=lambda s: s.updated_at_ms)
                    del self._sessions[oldest.window_id]
                    evicted_ids.append(oldest.window_id)
                wid = target_id or f"webapp_{uuid.uuid4().hex[:8]}"
                sess = WebAppSession(
                    window_id=wid,
                    html=html,
                    title=title,
                    kind=kind,
                    preset_id=preset_id,
                    config=config,
                    accent_hex=accent_hex,
                    bounds={
                        "x": None,
                        "y": None,
                        "width": win_w,
                        "height": win_h,
                        "position": pos,
                        "pinned": True,
                        "bounds_seq": 1,
                    },
                    model_used=model_used,
                    last_action=last_action,
                )
                self._sessions[wid] = sess
                self._active_window_id = wid
                meta = sess.to_meta()

        for eid in evicted_ids:
            await self._broadcast({"type": "web_app_closed", "window_id": eid})
        await self._broadcast({"type": "web_app_updated", "app": meta})
        return meta, None

    async def update_html(
        self,
        window_id: str | None,
        raw_html: str,
        *,
        title: str | None = None,
        accent_hex: str | None = None,
        model_used: str = "",
        last_action: str = "Updated mini-app",
    ) -> tuple[dict[str, Any] | None, str | None]:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None, "No open floating Web App window found."
            eff_accent = accent_hex or sess.accent_hex
        safe_html = wrap_sandboxed_web_app_html(raw_html, accent_hex=eff_accent)
        if not safe_html:
            return None, "Updated HTML content was empty after sanitization."

        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None, "Web App window was closed during update."
            sess.push_undo_snapshot()
            sess.html = safe_html
            sess.kind = "custom"
            sess.preset_id = None
            if title and title.strip():
                sess.title = title.strip()[:80]
            sess.accent_hex = eff_accent
            if model_used:
                sess.model_used = model_used
            sess.revision += 1
            sess.updated_at_ms = int(time.time() * 1000)
            sess.last_action = last_action[:160]
            self._active_window_id = sess.window_id
            meta = sess.to_meta()

        await self._broadcast({"type": "web_app_updated", "app": meta})
        return meta, None

    async def switch_preset(
        self,
        window_id: str | None,
        preset_key: str,
        *,
        config: dict[str, Any] | None = None,
        title: str | None = None,
        accent_hex: str | None = None,
    ) -> tuple[dict[str, Any] | None, str | None]:
        resolved = resolve_preset_key(preset_key)
        if resolved is None:
            return None, f"Unknown web app preset '{preset_key}'. Valid presets: {', '.join(VALID_WEB_APP_PRESETS)}."
        pmeta = get_preset_meta(resolved) or {}
        cfg = config if isinstance(config, dict) else {}

        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None, "No open floating Web App window found."
            eff_accent = accent_hex or sess.accent_hex
            html = render_preset_html(resolved, config=cfg, accent_hex=eff_accent)
            sess.push_undo_snapshot()
            sess.html = html
            sess.kind = "preset"
            sess.preset_id = resolved
            sess.config = copy.deepcopy(cfg)
            sess.title = (title or str(pmeta.get("title") or resolved)).strip()[:80]
            sess.accent_hex = eff_accent
            sess.model_used = ""
            sess.revision += 1
            sess.updated_at_ms = int(time.time() * 1000)
            sess.last_action = f"Switched to preset '{resolved}'"
            self._active_window_id = sess.window_id
            meta = sess.to_meta()

        await self._broadcast({"type": "web_app_updated", "app": meta})
        return meta, None

    async def undo(self, window_id: str | None = None) -> tuple[bool, dict[str, Any] | None, str]:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return False, None, "No open floating Web App window found."
            if not sess.undo_stack:
                return False, sess.to_meta(), "Nothing to undo in this Web App window."
            prev = sess.undo_stack.pop()
            sess.html = str(prev["html"])
            sess.title = str(prev.get("title") or sess.title)
            sess.kind = str(prev.get("kind") or "custom")
            sess.preset_id = prev.get("preset_id")
            sess.config = copy.deepcopy(prev.get("config") or {})
            sess.accent_hex = str(prev.get("accent_hex") or sess.accent_hex)
            sess.model_used = str(prev.get("model_used") or "")
            sess.revision += 1
            sess.updated_at_ms = int(time.time() * 1000)
            sess.last_action = "Undo"
            self._active_window_id = sess.window_id
            meta = sess.to_meta()

        await self._broadcast({"type": "web_app_updated", "app": meta})
        return True, meta, f"Undid last change in '{meta['title']}' (undo stack: {meta['undo_depth']})."

    async def reload(self, window_id: str | None = None) -> tuple[dict[str, Any] | None, str | None]:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None, "No open floating Web App window found."
            if sess.kind == "preset" and sess.preset_id:
                sess.html = render_preset_html(sess.preset_id, config=sess.config, accent_hex=sess.accent_hex)
            sess.revision += 1
            sess.updated_at_ms = int(time.time() * 1000)
            sess.last_action = "Reloaded app"
            self._active_window_id = sess.window_id
            meta = sess.to_meta()

        await self._broadcast({"type": "web_app_updated", "app": meta})
        return meta, None

    async def update_bounds(
        self,
        window_id: str | None = None,
        *,
        x: int | None = None,
        y: int | None = None,
        width: int | None = None,
        height: int | None = None,
        position: str | None = None,
        size: str | None = None,
        pinned: bool | None = None,
        broadcast: bool = True,
    ) -> tuple[dict[str, Any] | None, str | None]:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None, "No open floating Web App window found."
            if size is not None:
                preset_sz = VALID_WEB_APP_SIZE_PRESETS.get(str(size).strip().lower())
                if preset_sz is not None:
                    sess.bounds["width"], sess.bounds["height"] = preset_sz
            if width is not None:
                sess.bounds["width"] = int(_clamp(width, MIN_WEB_APP_WIDTH, MAX_WEB_APP_WIDTH))
            if height is not None:
                sess.bounds["height"] = int(_clamp(height, MIN_WEB_APP_HEIGHT, MAX_WEB_APP_HEIGHT))
            if position is not None:
                pos = str(position).strip().lower()
                if pos in VALID_WEB_APP_POSITIONS:
                    sess.bounds["position"] = pos
                    if x is None and y is None:
                        sess.bounds["x"] = None
                        sess.bounds["y"] = None
            if x is not None:
                sess.bounds["x"] = int(x)
            if y is not None:
                sess.bounds["y"] = int(y)
            if pinned is not None:
                sess.bounds["pinned"] = bool(pinned)
            if broadcast:
                sess.bounds["bounds_seq"] = int(sess.bounds.get("bounds_seq", 1)) + 1
                sess.updated_at_ms = int(time.time() * 1000)
                sess.last_action = "Updated window position/size"
            self._active_window_id = sess.window_id
            meta = sess.to_meta()

        if broadcast:
            await self._broadcast({"type": "web_app_updated", "app": meta})
        return meta, None

    async def close(self, window_id: str | None = None) -> int:
        closed_ids: list[str] = []
        with self._lock:
            wid = str(window_id or "").strip()
            if wid:
                if wid in self._sessions:
                    del self._sessions[wid]
                    closed_ids.append(wid)
                    if self._active_window_id == wid:
                        self._active_window_id = next(iter(self._sessions.keys()), None)
            else:
                closed_ids = list(self._sessions.keys())
                self._sessions.clear()
                self._active_window_id = None

        for cid in closed_ids:
            await self._broadcast({"type": "web_app_closed", "window_id": cid})
        return len(closed_ids)

    def stop(self) -> None:
        with self._lock:
            self._sessions.clear()
            self._active_window_id = None


def _resolve_web_app_manager(explicit: WebAppWindowManager | None, ctx: ToolContext) -> WebAppWindowManager | None:
    if explicit is not None:
        return explicit
    if getattr(ctx, "web_app_manager", None) is not None:
        return ctx.web_app_manager
    return getattr(ctx.orchestrator, "web_app_manager", None)


def _build_routed_gemini_client(ctx: ToolContext, model: str, thinking_level: str) -> Any:
    try:
        return ctx.gemini_factory(model, thinking_level)  # type: ignore[call-arg]
    except TypeError:
        try:
            return ctx.gemini_factory(model_override=model, thinking_level_override=thinking_level)  # type: ignore[call-arg]
        except TypeError:
            return ctx.gemini_factory()


async def _invoke_app_generator(
    client: Any,
    prompt: str,
    system_instruction: str,
    max_output_tokens: int = 12288,
) -> str:
    try:
        return await client.analyze_images(
            images=[],
            prompt=prompt,
            system_instruction=system_instruction,
            max_output_tokens=max_output_tokens,
            response_mime_type="application/json",
        )
    except TypeError:
        try:
            return await client.analyze_images(
                images=[],
                prompt=prompt,
                system_instruction=system_instruction,
                max_output_tokens=max_output_tokens,
            )
        except TypeError:
            return await client.analyze_images(
                images=[],
                prompt=prompt,
                system_instruction=system_instruction,
            )


def _extract_generated_web_app(raw_resp: Any) -> tuple[str, str, int | None, int | None]:
    """Extracts `(html, title, width, height)` from Gemini JSON or raw HTML fallback."""
    if isinstance(raw_resp, dict):
        html = str(raw_resp.get("html") or "").strip()
        title = str(raw_resp.get("title") or "").strip()
        return html, title, _coerce_int(raw_resp.get("width")), _coerce_int(raw_resp.get("height"))

    text = _CODE_FENCE_RE.sub("", str(raw_resp or "").strip()).strip()
    if not text:
        return "", "", None, None

    parsed: dict[str, Any] | None = None
    try:
        obj = json.loads(text)
        if isinstance(obj, dict):
            parsed = obj
    except Exception:
        s = text.find("{")
        e = text.rfind("}")
        if s != -1 and e > s:
            try:
                obj = json.loads(text[s : e + 1])
                if isinstance(obj, dict):
                    parsed = obj
            except Exception:
                pass

    if parsed is not None and parsed.get("html"):
        return (
            str(parsed.get("html") or "").strip(),
            str(parsed.get("title") or "").strip(),
            _coerce_int(parsed.get("width")),
            _coerce_int(parsed.get("height")),
        )

    if _HTML_FRAGMENT_RE.search(text):
        return text, "", None, None
    return "", "", None, None


def _build_custom_app_prompt(user_prompt: str, accent_hex: str) -> str:
    return (
        f"Build a polished, responsive, 100% self-contained offline interactive HTML5/CSS3/JS mini-app for:\n{user_prompt}\n\n"
        "Return ONLY one valid JSON object with NO markdown fences:\n"
        '{"title":"Short App Title","width":420,"height":480,"html":"<!DOCTYPE html>..."}\n\n'
        "STRICT DESIGN & SECURITY RULES:\n"
        "1. 100% offline & self-contained: ZERO external URLs, CDNs, fonts, images, fetch(), or iframes/object/embed tags. "
        "All CSS and JS MUST be inline inside `html`.\n"
        f"2. Style with sleek Stark dark-glass aesthetic using CSS variables: `var(--accent)` (default {accent_hex}), "
        "`var(--accent-rgb)`, `var(--bg)` (#070a10), `var(--surface)`, `var(--text)`, `var(--muted)`, `var(--border)`.\n"
        "3. Must look crisp and work cleanly at small floating sizes (300x260 up to 800x700) with smooth controls, "
        "clear visual feedback, keyboard support where helpful, and zero JavaScript errors."
    )


def _build_update_app_prompt(current_html: str, user_change: str, accent_hex: str) -> str:
    trimmed_html = current_html[:65_000]
    return (
        f"Modify the following interactive offline HTML5/CSS3/JS mini-app according to the user's request.\n"
        f"Requested Change: {user_change}\n\n"
        f"Current App HTML:\n{trimmed_html}\n\n"
        "Return ONLY one valid JSON object with NO markdown fences:\n"
        '{"title":"Updated App Title","html":"<!DOCTYPE html>..."}\n\n'
        "Rules:\n"
        "- Preserve working features while cleanly implementing the requested change.\n"
        f"- Keep 100% offline self-contained inline CSS/JS (NO external URLs, CDNs, iframes, object, or embed tags) "
        f"and Stark dark-glass styling with `var(--accent)` ({accent_hex})."
    )


class OpenWebAppWindowTool(JarvisTool):
    spec = ToolSpec(
        name="open_web_app_window",
        description=(
            "Opens a movable, resizable, always-on-top floating interactive Web App mini-window on the Windows desktop. "
            "Two ultra-fast modes:\n"
            "1) Instant Built-In Presets (0ms offline, zero LLM latency) — pass `preset` as one of: "
            "'dice' (Polyhedral D4..D100 + Adv/Dis + Nat20/Nat1), 'stopwatch' (drift-free laps), "
            "'timer' (SVG ring + Stark chime), 'pomodoro' (Focus/Breaks + dots), 'calculator' (Sci + Std + history), "
            "'counter' (multi-tally scoreboard), 'coin_flip' (3D Coin Flip + Spin Wheel), "
            "'unit_converter' (Length/Weight/Temp/Speed/Volume/Data/Currency), 'metronome' (BPM + Tap Tempo + audio clicks), "
            "'notepad' (Checklist + Scratchpad Notes) — plus optional `config_json`!\n"
            "2) Custom AI Mini-App — pass `prompt` (e.g. 'chess clock', 'color picker', 'kanban board', 'guitar tuner', "
            "'tip splitter', 'reaction time test', 'habit tracker', 'regex tester') to generate a bespoke offline interactive "
            "HTML5/CSS3/JS mini-app, OR pass direct `html`."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "preset",
                "string",
                "Optional built-in instant preset ID (also accepts aliases like 'd20', 'countdown', 'calc', 'wheel', 'todo', 'bpm').",
                enum=list(VALID_WEB_APP_PRESETS),
            ),
            ToolParam(
                "prompt",
                "string",
                "Natural-language description of a custom interactive mini-app to generate via Gemini when no preset fits.",
            ),
            ToolParam(
                "html",
                "string",
                "Optional direct self-contained offline HTML/CSS/JS markup (<= 128 KB).",
            ),
            ToolParam(
                "config_json",
                "string",
                'Optional JSON object pre-configuring a built-in preset (e.g. \'{"sides":20,"count":2,"auto_roll":true}\' or \'{"minutes":5,"auto_start":true}\').',
            ),
            ToolParam("title", "string", "Optional title shown in the floating mini-app window header."),
            ToolParam(
                "position",
                "string",
                "Initial floating window screen anchor (default 'top_right').",
                enum=list(VALID_WEB_APP_POSITIONS),
            ),
            ToolParam("width", "integer", "Optional initial window width in px (260..1280, default 380)."),
            ToolParam("height", "integer", "Optional initial window height in px (220..960, default 440)."),
            ToolParam("window_id", "string", "Optional existing Web App window_id to replace in place."),
            ToolParam(
                "complexity",
                "string",
                "Optional model routing hint for custom AI mini-app generation ('auto', 'simple', 'complex', 'frontier').",
                enum=list(VALID_COMPLEXITY_CHOICES),
            ),
        ],
    )

    def __init__(self, manager: WebAppWindowManager | None = None) -> None:
        self._manager = manager

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        manager = _resolve_web_app_manager(self._manager, ctx)
        if manager is None:
            return ToolResult.fail("Web App window manager is not initialized.")

        accent_hex = resolve_theme_accent_hex(getattr(ctx.settings_store.current, "hud_color_theme", None))
        raw_preset = str(args.get("preset") or "").strip()
        raw_html = args.get("html")
        prompt = str(args.get("prompt") or "").strip()
        config = parse_config_json(args.get("config_json") if args.get("config_json") is not None else args.get("config"))
        title = str(args.get("title") or "").strip() or None
        position = str(args.get("position") or "").strip() or None
        width = _coerce_int(args.get("width"))
        height = _coerce_int(args.get("height"))
        window_id = str(args.get("window_id") or "").strip() or None
        complexity = str(args.get("complexity") or "auto").strip().lower()
        if complexity not in VALID_COMPLEXITY_CHOICES:
            complexity = "auto"

        # 1) Built-in instant preset
        if raw_preset:
            resolved = resolve_preset_key(raw_preset)
            if resolved is not None:
                meta, err = await manager.open_preset(
                    resolved,
                    config=config,
                    title=title,
                    position=position,
                    width=width,
                    height=height,
                    window_id=window_id,
                    accent_hex=accent_hex,
                )
                if err or meta is None:
                    return ToolResult.fail(err or "Failed to open preset web app.")
                return ToolResult.ok(
                    f"Opened floating '{meta['title']}' preset mini-app (window_id={meta['window_id']}, preset={resolved}).",
                    data={"app": meta, "window_id": meta["window_id"], "preset": resolved},
                )
            if not prompt and not raw_html:
                return ToolResult.fail(
                    f"Unknown preset '{raw_preset}'. Available presets: {', '.join(VALID_WEB_APP_PRESETS)} — "
                    "or pass 'prompt' to generate a custom interactive mini-app."
                )

        # 2) Direct HTML
        if raw_html is not None and sanitize_web_app_html(raw_html):
            meta, err = await manager.open_html(
                str(raw_html),
                title=title or "Interactive Mini-App",
                position=position,
                width=width,
                height=height,
                window_id=window_id,
                accent_hex=accent_hex,
                last_action="Opened direct HTML mini-app",
            )
            if err or meta is None:
                return ToolResult.fail(err or "Failed to open HTML mini-app.")
            return ToolResult.ok(
                f"Opened floating '{meta['title']}' mini-app (window_id={meta['window_id']}).",
                data={"app": meta, "window_id": meta["window_id"]},
            )

        # 3) Custom AI-generated mini-app via Gemini
        if not prompt:
            return ToolResult.fail(
                f"open_web_app_window requires 'preset' ({', '.join(VALID_WEB_APP_PRESETS)}), 'prompt', or 'html'."
            )

        if not ctx.settings_store.current.gemini_api_key.strip():
            return ToolResult.fail(
                "Gemini API key is required to generate custom mini-apps from 'prompt' (built-in presets work 100% offline)."
            )

        route = route_model_for_task(
            prompt,
            ctx.settings_store.current,
            task_kind="project",
            requested_complexity=complexity,
        )
        client = _build_routed_gemini_client(ctx, route.model, route.thinking_level)
        gen_prompt = _build_custom_app_prompt(prompt, accent_hex)
        log.info("open_web_app_window AI Generator [%s] -> %s (%s): %s", route.tier, route.model, route.thinking_level, prompt[:80])
        try:
            raw_resp = await _invoke_app_generator(
                client,
                gen_prompt,
                "You are J.A.R.V.I.S. Interactive Web Mini-App Engineer. Return strictly valid JSON containing self-contained offline HTML5/CSS3/JS.",
                max_output_tokens=12288,
            )
        except Exception as exc:
            return ToolResult.fail(f"Custom mini-app generation failed ({route.model}): {exc}")

        gen_html, gen_title, gen_w, gen_h = _extract_generated_web_app(raw_resp)
        if not gen_html:
            return ToolResult.fail(f"AI Mini-App Generator ({route.model}) did not return valid HTML for '{prompt[:80]}'.")

        meta, err = await manager.open_html(
            gen_html,
            title=title or gen_title or prompt[:48],
            position=position,
            width=width if width is not None else gen_w,
            height=height if height is not None else gen_h,
            window_id=window_id,
            accent_hex=accent_hex,
            model_used=route.model,
            last_action=f"Generated custom mini-app via {route.model}",
        )
        if err or meta is None:
            return ToolResult.fail(err or "Failed to open generated mini-app.")
        return ToolResult.ok(
            f"Generated and opened floating '{meta['title']}' mini-app (window_id={meta['window_id']}, model={route.model}).",
            data={"app": meta, "window_id": meta["window_id"], "model_used": route.model},
        )


class ControlWebAppWindowTool(JarvisTool):
    spec = ToolSpec(
        name="control_web_app_window",
        description=(
            "Controls or iteratively modifies open floating interactive Web App windows: "
            "'update' (modify an active mini-app's UI/features via Gemini `prompt` or direct `html`, pushing previous HTML onto the 10-step undo stack), "
            "'undo' (revert the last edit/preset switch), 'move' (reposition to corner/center or x/y), "
            "'resize' (size='small'|'medium'|'large' or width/height), 'switch_preset' (swap to any of the 10 built-in presets), "
            "'reload', 'list', 'close', or 'close_all'."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Window control or edit action.",
                required=True,
                enum=list(VALID_WEB_APP_CONTROL_ACTIONS),
            ),
            ToolParam("window_id", "string", "Optional target Web App window_id (defaults to most recently active window)."),
            ToolParam("prompt", "string", "Natural-language change instruction for action='update'."),
            ToolParam("html", "string", "Optional direct replacement HTML for action='update'."),
            ToolParam(
                "preset",
                "string",
                "Built-in preset ID (or alias) for action='switch_preset'.",
                enum=list(VALID_WEB_APP_PRESETS),
            ),
            ToolParam("config_json", "string", "Optional JSON config object for action='switch_preset'."),
            ToolParam(
                "position",
                "string",
                "Screen anchor for action='move'.",
                enum=list(VALID_WEB_APP_POSITIONS),
            ),
            ToolParam(
                "size",
                "string",
                "Size preset for action='resize': 'small', 'medium', or 'large'.",
                enum=list(VALID_WEB_APP_SIZE_PRESETS.keys()),
            ),
            ToolParam("x", "integer", "Exact screen X coordinate in px for action='move'."),
            ToolParam("y", "integer", "Exact screen Y coordinate in px for action='move'."),
            ToolParam("width", "integer", "Exact window width in px (260..1280) for action='resize'."),
            ToolParam("height", "integer", "Exact window height in px (220..960) for action='resize'."),
        ],
    )

    def __init__(self, manager: WebAppWindowManager | None = None) -> None:
        self._manager = manager

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        manager = _resolve_web_app_manager(self._manager, ctx)
        if manager is None:
            return ToolResult.fail("Web App window manager is not initialized.")

        action = str(args.get("action") or "").strip().lower()
        if action not in VALID_WEB_APP_CONTROL_ACTIONS:
            return ToolResult.fail(
                f"Unknown control_web_app_window action '{action}'. Expected one of: {', '.join(VALID_WEB_APP_CONTROL_ACTIONS)}."
            )

        wid = str(args.get("window_id") or "").strip() or None
        accent_hex = resolve_theme_accent_hex(getattr(ctx.settings_store.current, "hud_color_theme", None))

        if action == "list":
            sessions = manager.list_sessions()
            if not sessions:
                return ToolResult.ok("No floating Web App windows are currently open.", data={"apps": []})
            desc = ", ".join(
                f"{s['title']} ({s['window_id']}, {s['preset_id'] or 'custom'}, rev {s['revision']})"
                for s in sessions
            )
            return ToolResult.ok(
                f"{len(sessions)} open floating Web App window(s): {desc}.",
                data={"apps": sessions},
            )

        if action == "close_all":
            closed = await manager.close(None)
            return ToolResult.ok(
                f"Closed {closed} floating Web App window{'s' if closed != 1 else ''}.",
                data={"closed": closed},
            )

        if action == "close":
            sess = manager.get_session(wid)
            if sess is None:
                return ToolResult.ok("No open floating Web App window to close.", data={"closed": 0})
            target_id = sess.window_id
            closed = await manager.close(target_id)
            return ToolResult.ok(
                f"Closed floating Web App window '{sess.title}' ({target_id}).",
                data={"closed": closed, "window_id": target_id},
            )

        if action == "undo":
            ok, meta, msg = await manager.undo(wid)
            return ToolResult.ok(msg, data={"app": meta, "undid": ok}) if meta else ToolResult.fail(msg)

        if action == "reload":
            meta, err = await manager.reload(wid)
            if err or meta is None:
                return ToolResult.fail(err or "Could not reload Web App window.")
            return ToolResult.ok(
                f"Reloaded floating Web App '{meta['title']}' ({meta['window_id']}, rev {meta['revision']}).",
                data={"app": meta},
            )

        if action in ("move", "resize"):
            meta, err = await manager.update_bounds(
                wid,
                x=_coerce_int(args.get("x")),
                y=_coerce_int(args.get("y")),
                width=_coerce_int(args.get("width")),
                height=_coerce_int(args.get("height")),
                position=args.get("position"),
                size=args.get("size"),
                broadcast=True,
            )
            if err or meta is None:
                return ToolResult.fail(err or "Could not move/resize Web App window.")
            b = meta["bounds"]
            return ToolResult.ok(
                f"Updated floating Web App '{meta['title']}' ({meta['window_id']}) -> "
                f"{b['width']}x{b['height']} at {b.get('position', 'custom')}.",
                data={"app": meta},
            )

        if action == "switch_preset":
            raw_preset = str(args.get("preset") or "").strip()
            if not raw_preset:
                return ToolResult.fail(
                    f"action='switch_preset' requires 'preset' ({', '.join(VALID_WEB_APP_PRESETS)})."
                )
            cfg = parse_config_json(args.get("config_json") if args.get("config_json") is not None else args.get("config"))
            meta, err = await manager.switch_preset(wid, raw_preset, config=cfg, accent_hex=accent_hex)
            if err or meta is None:
                return ToolResult.fail(err or "Could not switch preset.")
            return ToolResult.ok(
                f"Switched floating Web App ({meta['window_id']}) to '{meta['title']}' (preset={meta['preset_id']}, rev {meta['revision']}).",
                data={"app": meta},
            )

        # action == "update"
        sess = manager.get_session(wid)
        if sess is None:
            return ToolResult.fail("No open floating Web App window found to update.")
        target_wid = sess.window_id

        raw_html = args.get("html")
        if raw_html is not None and sanitize_web_app_html(raw_html):
            meta, err = await manager.update_html(
                target_wid,
                str(raw_html),
                accent_hex=accent_hex,
                last_action="Updated HTML directly",
            )
            if err or meta is None:
                return ToolResult.fail(err or "Could not update Web App HTML.")
            return ToolResult.ok(
                f"Updated floating Web App '{meta['title']}' ({target_wid}, rev {meta['revision']}).",
                data={"app": meta},
            )

        prompt = str(args.get("prompt") or "").strip()
        if not prompt:
            return ToolResult.fail("action='update' requires 'prompt' (requested change) or direct 'html'.")
        if not ctx.settings_store.current.gemini_api_key.strip():
            return ToolResult.fail("Gemini API key is required for prompt-driven Web App updates.")

        route = route_model_for_task(prompt, ctx.settings_store.current, task_kind="project")
        client = _build_routed_gemini_client(ctx, route.model, route.thinking_level)
        upd_prompt = _build_update_app_prompt(sess.html, prompt, accent_hex)
        log.info("control_web_app_window AI Update [%s] -> %s: %s", route.tier, route.model, prompt[:80])
        try:
            raw_resp = await _invoke_app_generator(
                client,
                upd_prompt,
                "You are J.A.R.V.I.S. Interactive Web Mini-App Engineer. Return strictly valid JSON with updated self-contained offline HTML5/CSS3/JS.",
                max_output_tokens=12288,
            )
        except Exception as exc:
            return ToolResult.fail(f"Web App update failed ({route.model}): {exc}")

        gen_html, gen_title, _gw, _gh = _extract_generated_web_app(raw_resp)
        if not gen_html:
            return ToolResult.fail(f"AI Mini-App Updater ({route.model}) did not return valid HTML.")

        meta, err = await manager.update_html(
            target_wid,
            gen_html,
            title=gen_title or None,
            accent_hex=accent_hex,
            model_used=route.model,
            last_action=f"AI Update: {prompt[:64]}",
        )
        if err or meta is None:
            return ToolResult.fail(err or "Could not apply Web App update.")
        return ToolResult.ok(
            f"Updated floating Web App '{meta['title']}' ({target_wid}, rev {meta['revision']}, undo_depth={meta['undo_depth']}) via {route.model}.",
            data={"app": meta, "model_used": route.model},
        )


def web_app_tools(manager: WebAppWindowManager) -> list[JarvisTool]:
    return [
        OpenWebAppWindowTool(manager),
        ControlWebAppWindowTool(manager),
    ]
