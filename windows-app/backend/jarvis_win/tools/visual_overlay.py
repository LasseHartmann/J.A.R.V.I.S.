"""
J.A.R.V.I.S. v5.7.0 — Preset-Free Screen Marker, First-Class On-Screen Text Boxes & Holographic Projection Backend.

Provides:
  - VisualOverlayManager: thread-safe / async-safe overlay state for ONLY two clean kinds
    ("draw" and "project"), stacking (max 8), monotonic TTL auto-dismiss timers (up to 300s), and /ws/ui broadcast.
  - Upgraded parse_draw_shapes(): normalizes up to 48 vector primitives (freehand, line, arrow, rect,
    circle, text, textbox, svg_path) in 0..1000 screen coords with brush styles (marker, highlighter, pen, neon),
    brush-aware default stroke widths, dark & bright named colors (including black, navy, blue, yellow, pink),
    multi-line wrapped text boxes with 5 visual styles (glass, paper, sticky, transparent, outline), and staggered delay_ms.
  - DrawOnScreenTool (draw_on_screen): real screen marker / highlighter / pen / neon canvas supporting
    both Vision-guided scene sketching via `prompt` + `inspect_screen=true` (auto-routed across
    gemini-4-hydrogen / gemini-4-neon / gemini-4-carbon with Privacy Shield) AND direct `shapes_json`.
  - AddTextBoxTool (add_text_box): dedicated first-class on-screen text box placement supporting direct single
    `text`, multi-box `boxes_json`, Vision `target` grounding, and Vision Auto-Placement `prompt` mode.
  - ProjectOnScreenTool (project_on_screen): preset-free animated holographic projection supporting
    100% transparent click-through full-screen scene projections (`mode="fullscreen"`) aligned over
    live photos/apps AND floating translucent Stark glass interactive cards (`mode="card"`).
  - DismissVisualOverlayTool (dismiss_visual_overlay): clears one or all active overlays cleanly.
"""

from __future__ import annotations

import asyncio
import json
import logging
import math
import re
import threading
import time
import uuid
from typing import Any, Awaitable, Callable

from ..agent.model_router import route_model_for_task
from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .telemetry import get_foreground_window_title
from .windows_vision import (
    _describe_monitors,
    capture_monitors_jpeg_sync,
    is_desktop_interactive,
    is_window_privacy_protected,
)

log = logging.getLogger("jarvis.visual")

VALID_OVERLAY_KINDS: tuple[str, ...] = ("draw", "project")
VALID_BRUSHES: tuple[str, ...] = ("marker", "highlighter", "pen", "neon")
VALID_PROJECT_MODES: tuple[str, ...] = ("fullscreen", "card")
VALID_COMPLEXITY_CHOICES: tuple[str, ...] = ("auto", "simple", "complex", "frontier")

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
    "yellow",
    "pink",
    "white",
    "black",
    "navy",
    "blue",
)

VALID_TEXT_BOX_STYLES: tuple[str, ...] = (
    "glass",
    "paper",
    "sticky",
    "transparent",
    "outline",
)

VALID_TEXT_ALIGNS: tuple[str, ...] = (
    "left",
    "center",
    "right",
)

BRUSH_DEFAULT_STROKE_WIDTHS: dict[str, float] = {
    "highlighter": 26.0,
    "marker": 7.0,
    "neon": 5.0,
    "pen": 3.0,
}

MAX_STACKED_OVERLAYS = 8
MAX_CUSTOM_HTML_BYTES = 98_304  # 96 KB
MAX_DRAW_SHAPES = 48
MAX_DRAW_POINTS = 256
MAX_DRAW_TARGETS = 6
MAX_TEXT_BOX_CHARS = 1200
DEFAULT_CARD_WIDTH = 480
DEFAULT_CARD_HEIGHT = 400
DEFAULT_DURATION_SEC = 30.0
DEFAULT_TEXT_BOX_DURATION_SEC = 60.0
MAX_OVERLAY_DURATION_SEC = 300.0
DEFAULT_STAGGER_MS = 110

_CODE_FENCE_RE = re.compile(r"^\s*```(?:json|html|svg|xml)?\s*|\s*```\s*$", re.IGNORECASE)
_HEX_COLOR_RE = re.compile(r"^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")
_UNSAFE_CUSTOM_TAGS_RE = re.compile(
    r"<\s*(?:iframe|object|embed|base)\b[^>]*>.*?</\s*(?:iframe|object|embed)\s*>|"
    r"<\s*(?:iframe|object|embed|base)\b[^>]*/?\s*>|"
    r"<\s*meta\b[^>]*http-equiv\s*=\s*['\"]?refresh['\"]?[^>]*>",
    re.IGNORECASE | re.DOTALL,
)
_SVG_PATH_SAFE_RE = re.compile(r"[^MmLlHhVvCcSsQqTtAaZz0-9.,eE+\-\s]")
_MONITOR_LABEL_RE = re.compile(r"\bMonitor\s+(\d+)\b", re.IGNORECASE)
_HTML_FRAGMENT_RE = re.compile(r"<\s*(?:svg|div|section|main|article|canvas|style|html|!doctype)\b", re.IGNORECASE)
_SCENE_PROJECTION_HINT_RE = re.compile(
    r"\b(?:"
    r"onto\s+(?:the\s+)?(?:photo|image|picture|screen|window|app|desktop|video|map|sea|clouds|diagram)|"
    r"on\s+top\s+of|over\s+the\s+(?:photo|image|picture|screen|window|app)|"
    r"on\s+(?:the\s+)?screen|in\s+the\s+(?:photo|image|picture)|"
    r"project\s+onto|projiziere\s+auf|auf\s+das\s+(?:bild|foto)|auf\s+dem\s+bildschirm|"
    r"im\s+(?:bild|foto)|[uü]ber\s+(?:das|dem)\s+(?:bild|foto|bildschirm)|"
    r"aligned\s+(?:to|with|over)|water\s+cycle|wasserkreislauf|scene\s+projection"
    r")\b",
    re.IGNORECASE,
)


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


def _normalize_brush(raw: Any, fallback: str = "marker") -> str:
    clean = str(raw or "").strip().lower()
    if clean in VALID_BRUSHES:
        return clean
    fb = str(fallback or "marker").strip().lower()
    return fb if fb in VALID_BRUSHES else "marker"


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


def _normalize_text_box_style(raw: Any, fallback: str = "glass") -> str:
    clean = str(raw or "").strip().lower()
    if clean in VALID_TEXT_BOX_STYLES:
        return clean
    if clean in ("sticky_note", "note", "yellow_note"):
        return "sticky"
    if clean in ("worksheet", "card", "light", "white"):
        return "paper"
    if clean in ("bare", "none", "clear", "plain"):
        return "transparent"
    if clean in ("dark", "hud", "stark"):
        return "glass"
    if clean in ("border", "bordered", "frame"):
        return "outline"
    fb = str(fallback or "glass").strip().lower()
    return fb if fb in VALID_TEXT_BOX_STYLES else "glass"


def _normalize_text_align(raw: Any, fallback: str = "left") -> str:
    clean = str(raw or "").strip().lower()
    if clean in VALID_TEXT_ALIGNS:
        return clean
    fb = str(fallback or "left").strip().lower()
    return fb if fb in VALID_TEXT_ALIGNS else "left"


def _clean_multiline_text(raw: Any, max_chars: int = MAX_TEXT_BOX_CHARS) -> str:
    if raw is None:
        return ""
    text = str(raw).replace("\r\n", "\n").replace("\r", "\n").strip()
    return text[:max_chars]


def _sanitize_custom_html(raw_html: Any) -> str:
    """Strips markdown fences & unsafe embed tags, and enforces <= 96 KB UTF-8 cap."""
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


def _prepare_projection_html(html: Any, svg: Any, *, fullscreen: bool = False) -> str:
    """Builds sanitized HTML markup, cleanly wrapping standalone `svg` shorthand when `html` is empty."""
    html_clean = _sanitize_custom_html(html)
    if html_clean:
        return html_clean
    svg_clean = _sanitize_custom_html(svg)
    if not svg_clean:
        return ""
    if fullscreen:
        wrapped = (
            '<div class="jarvis-fullscreen-svg-wrap" '
            'style="position:fixed;inset:0;width:100vw;height:100vh;background:transparent;pointer-events:none;">'
            f"{svg_clean}</div>"
        )
    else:
        wrapped = (
            '<div class="jarvis-svg-wrap" '
            'style="display:flex;align-items:center;justify-content:center;width:100%;height:100%;">'
            f"{svg_clean}</div>"
        )
    return _sanitize_custom_html(wrapped)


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


def _normalize_single_shape(
    raw: Any,
    *,
    default_brush: str = "marker",
    stagger_index: int = 0,
) -> dict[str, Any] | None:
    if not isinstance(raw, dict):
        return None
    raw_type = str(raw.get("type") or raw.get("kind") or raw.get("shape") or "").strip().lower()
    if not raw_type:
        return None

    inferred_brush: str | None = None
    inferred_box_style: str | None = None
    if raw_type == "path":
        raw_type = "svg_path" if raw.get("d") and not raw.get("points") else "freehand"
    elif raw_type in ("polyline", "stroke", "scribble", "marker"):
        if raw_type == "marker":
            inferred_brush = "marker"
        raw_type = "freehand"
    elif raw_type in ("pen", "highlighter"):
        inferred_brush = raw_type
        raw_type = "freehand"
    elif raw_type in ("box", "rectangle"):
        raw_type = "rect"
    elif raw_type == "ellipse":
        raw_type = "circle"
    elif raw_type == "label":
        raw_type = "text"
    elif raw_type in ("textbox", "text_box", "note", "callout_box", "sticky_note", "sticky"):
        if raw_type in ("sticky", "sticky_note"):
            inferred_box_style = "sticky"
        raw_type = "textbox"

    brush = _normalize_brush(raw.get("brush") or inferred_brush, fallback=default_brush)
    color = _normalize_shape_color(
        raw.get("color") or raw.get("text_color") or raw.get("stroke") or raw.get("accent_color"),
        "theme",
    )

    sw_in = _coerce_float(raw.get("stroke_width") if raw.get("stroke_width") is not None else raw.get("width_px"))
    default_sw = BRUSH_DEFAULT_STROKE_WIDTHS.get(brush, 7.0)
    stroke_width = round(_clamp(sw_in if sw_in is not None else default_sw, 1.0, 48.0), 2)

    delay_in = _coerce_float(raw.get("delay_ms"))
    delay_ms = int(round(_clamp(delay_in if delay_in is not None else (stagger_index * DEFAULT_STAGGER_MS), 0.0, 10_000.0)))

    fill = _coerce_bool(raw.get("fill"), False)
    dashed = _coerce_bool(raw.get("dashed"), False)
    label = str(raw.get("label") or "").strip()[:120]

    target = str(raw.get("target") or "").strip()[:160]
    from_target = str(raw.get("from_target") or "").strip()[:160]
    to_target = str(raw.get("to_target") or "").strip()[:160]

    def _finalize(shape: dict[str, Any]) -> dict[str, Any]:
        shape["brush"] = brush
        shape["delay_ms"] = delay_ms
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
        return _finalize(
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
        return _finalize(out)

    if raw_type == "rect":
        box = _parse_box_2d(raw.get("box_2d"))
        cr_in = _coerce_float(raw.get("corner_radius") if raw.get("corner_radius") is not None else raw.get("rx"))
        corner_radius = round(_clamp(cr_in if cr_in is not None else 12.0, 0.0, 100.0), 2)
        if box is not None:
            ymin, xmin, ymax, xmax = box
            x_r, y_r = xmin, ymin
            w_r = round(max(4.0, xmax - xmin), 2)
            h_r = round(max(4.0, ymax - ymin), 2)
            return _finalize(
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
            return _finalize(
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
            return _finalize(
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
            return _finalize(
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
            return _finalize(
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
            return _finalize(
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
            return _finalize(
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
            return _finalize(
                {
                    "type": "text",
                    "text": text_val,
                    "size": size_val,
                    "badge": badge_val,
                    "color": color,
                }
            )
        return None

    if raw_type == "textbox":
        raw_tb_text = (
            raw.get("text")
            if raw.get("text") not in (None, "")
            else raw.get("content")
            if raw.get("content") not in (None, "")
            else raw.get("label")
        )
        text_val = _clean_multiline_text(raw_tb_text, MAX_TEXT_BOX_CHARS)
        if not text_val:
            if target:
                text_val = _clean_multiline_text(target, MAX_TEXT_BOX_CHARS)
            else:
                return None

        title_val = str(raw.get("title") or "").strip()[:90]
        box_style = _normalize_text_box_style(
            raw.get("box_style") if raw.get("box_style") is not None else raw.get("style"),
            fallback=inferred_box_style or "glass",
        )
        align_val = _normalize_text_align(raw.get("align"), fallback="left")
        size_raw = (
            raw.get("size")
            if raw.get("size") is not None
            else raw.get("font_size")
            if raw.get("font_size") is not None
            else raw.get("text_size")
        )
        size_in = _coerce_float(size_raw)
        size_val = round(_clamp(size_in if size_in is not None else 16.0, 10.0, 48.0), 1)
        editable_val = _coerce_bool(raw.get("editable"), default=True)
        cr_in = _coerce_float(raw.get("corner_radius") if raw.get("corner_radius") is not None else raw.get("rx"))
        corner_radius = round(_clamp(cr_in if cr_in is not None else 10.0, 0.0, 32.0), 2)

        w_in = _coerce_float(raw.get("width") if raw.get("width") is not None else raw.get("w"))
        h_in = _coerce_float(raw.get("height") if raw.get("height") is not None else raw.get("h"))

        base_tb: dict[str, Any] = {
            "type": "textbox",
            "text": text_val,
            "box_style": box_style,
            "align": align_val,
            "size": size_val,
            "editable": editable_val,
            "color": color,
            "corner_radius": corner_radius,
        }
        if title_val:
            base_tb["title"] = title_val

        box = _parse_box_2d(raw.get("box_2d"))
        if box is not None:
            ymin, xmin, ymax, xmax = box
            w_tb = round(_clamp(w_in if w_in is not None else max(60.0, xmax - xmin), 60.0, 940.0), 2)
            h_tb = round(_clamp(h_in if h_in is not None else max(24.0, ymax - ymin), 24.0, 880.0), 2)
            base_tb["x"] = round(xmin, 2)
            base_tb["y"] = round(ymin, 2)
            base_tb["width"] = w_tb
            base_tb["height"] = h_tb
            base_tb["box_2d"] = box
            return _finalize(base_tb)

        x_in = _coerce_float(raw.get("x"))
        y_in = _coerce_float(raw.get("y"))
        if x_in is not None and y_in is not None:
            base_tb["x"] = round(_clamp(x_in, 0.0, 1000.0), 2)
            base_tb["y"] = round(_clamp(y_in, 0.0, 1000.0), 2)
            base_tb["width"] = round(_clamp(w_in if w_in is not None else 240.0, 60.0, 940.0), 2)
            if h_in is not None:
                base_tb["height"] = round(_clamp(h_in, 24.0, 880.0), 2)
            return _finalize(base_tb)

        if target:
            if w_in is not None:
                base_tb["width"] = round(_clamp(w_in, 60.0, 940.0), 2)
            if h_in is not None:
                base_tb["height"] = round(_clamp(h_in, 24.0, 880.0), 2)
            return _finalize(base_tb)
        return None

    if raw_type == "svg_path":
        d_raw = str(raw.get("d") or "").strip()
        d_clean = _SVG_PATH_SAFE_RE.sub("", d_raw).strip()[:4096]
        if not d_clean:
            return None
        return _finalize(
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


def _extract_partial_shapes_from_truncated_json(raw: str) -> list[dict[str, Any]]:
    """
    Recovers every complete top-level `{...}` shape dict from a truncated JSON `"shapes":[...]`
    or `[...]` payload while respecting JSON string literals and escapes.
    """
    text = _CODE_FENCE_RE.sub("", str(raw or "")).strip()
    if not text:
        return []

    m_shapes = re.search(r'"(?:shapes|boxes)"\s*:\s*\[', text)
    if m_shapes:
        scan_start = m_shapes.end()
    else:
        arr_idx = text.find("[")
        scan_start = (arr_idx + 1) if arr_idx != -1 else 0

    recovered: list[dict[str, Any]] = []
    in_str = False
    escape = False
    depth = 0
    obj_start = -1

    for i in range(scan_start, len(text)):
        ch = text[i]
        if in_str:
            if escape:
                escape = False
            elif ch == "\\":
                escape = True
            elif ch == '"':
                in_str = False
            continue

        if ch == '"':
            in_str = True
        elif ch == "{":
            if depth == 0:
                obj_start = i
            depth += 1
        elif ch == "}":
            if depth > 0:
                depth -= 1
                if depth == 0 and obj_start != -1:
                    frag = text[obj_start : i + 1]
                    try:
                        obj = json.loads(frag)
                        if isinstance(obj, dict):
                            recovered.append(obj)
                    except Exception:
                        pass
                    obj_start = -1
        elif ch == "]" and depth == 0:
            break

    return recovered


def parse_draw_shapes(shapes_json: Any, default_brush: str = "marker") -> list[dict[str, Any]]:
    """
    Tolerantly parses `shapes_json` into up to 48 normalized 0..1000 screen drawing primitives.
    Accepts JSON arrays, `{"shapes": [...]}` wrappers, single shape dicts, Python lists, or markdown-fenced JSON.
    Attaches `brush`, brush-aware default `stroke_width`, and staggered `delay_ms` to every shape.
    """
    if shapes_json is None:
        return []

    norm_default_brush = _normalize_brush(default_brush, fallback="marker")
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
            raw_list = _extract_partial_shapes_from_truncated_json(cleaned)
            if not raw_list:
                return []

    normalized: list[dict[str, Any]] = []
    for raw_shape in (raw_list or [])[:MAX_DRAW_SHAPES]:
        norm = _normalize_single_shape(
            raw_shape,
            default_brush=norm_default_brush,
            stagger_index=len(normalized),
        )
        if norm is not None:
            normalized.append(norm)
    return normalized


def parse_text_boxes(
    boxes_json: Any,
    *,
    default_style: str = "glass",
    default_align: str = "left",
    default_font_size: float = 16.0,
    default_color: str = "theme",
    default_editable: bool = True,
) -> list[dict[str, Any]]:
    """
    Tolerantly parses `boxes_json` (JSON array, `{"boxes":[...]}`, `{"shapes":[...]}`, single dict,
    markdown-fenced JSON, or truncated JSON array) into up to 48 normalized `"textbox"` shapes.
    Preserves internal `\\n` newlines up to 1200 chars and applies default style/align/font_size/color/editable.
    """
    if boxes_json is None:
        return []

    norm_style = _normalize_text_box_style(default_style, fallback="glass")
    norm_align = _normalize_text_align(default_align, fallback="left")
    norm_font_size = round(_clamp(default_font_size, 10.0, 48.0), 1)
    norm_color = _normalize_shape_color(default_color, "theme")

    raw_list: list[Any] | None = None
    if isinstance(boxes_json, list):
        raw_list = boxes_json
    elif isinstance(boxes_json, dict):
        inner = boxes_json.get("boxes") if isinstance(boxes_json.get("boxes"), list) else boxes_json.get("shapes")
        raw_list = inner if isinstance(inner, list) else [boxes_json]
    else:
        text = str(boxes_json).strip()
        if not text:
            return []
        cleaned = _CODE_FENCE_RE.sub("", text).strip()
        parsed: Any = None
        try:
            parsed = json.loads(cleaned)
        except Exception:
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
            inner = parsed.get("boxes") if isinstance(parsed.get("boxes"), list) else parsed.get("shapes")
            raw_list = inner if isinstance(inner, list) else [parsed]
        else:
            raw_list = _extract_partial_shapes_from_truncated_json(cleaned)
            if not raw_list:
                return []

    normalized: list[dict[str, Any]] = []
    for raw_item in (raw_list or [])[:MAX_DRAW_SHAPES]:
        if not isinstance(raw_item, dict):
            continue
        enriched = dict(raw_item)
        raw_t = str(enriched.get("type") or enriched.get("kind") or enriched.get("shape") or "").strip().lower()
        if raw_t not in ("textbox", "text_box", "note", "callout_box", "sticky_note", "sticky"):
            enriched["type"] = "textbox"
        if enriched.get("box_style") is None and enriched.get("style") is None and raw_t not in ("sticky", "sticky_note"):
            enriched["box_style"] = norm_style
        if enriched.get("align") is None:
            enriched["align"] = norm_align
        if enriched.get("size") is None and enriched.get("font_size") is None and enriched.get("text_size") is None:
            enriched["size"] = norm_font_size
        if (
            enriched.get("color") is None
            and enriched.get("text_color") is None
            and enriched.get("stroke") is None
            and enriched.get("accent_color") is None
        ):
            enriched["color"] = norm_color
        if enriched.get("editable") is None:
            enriched["editable"] = default_editable

        norm = _normalize_single_shape(
            enriched,
            default_brush="pen",
            stagger_index=len(normalized),
        )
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


def _resolve_captured_monitor_index(
    parsed_monitor: Any,
    captures: list[tuple[str, bytes]],
    raw_monitor: str,
) -> int:
    mon_from_loc = 0
    try:
        mon_from_loc = int(parsed_monitor or 0)
    except (TypeError, ValueError):
        mon_from_loc = 0

    captured_indices = [
        idx for idx in (_extract_monitor_index_from_label(lbl) for lbl, _ in captures) if idx >= 1
    ]
    if len(captured_indices) == 1:
        return captured_indices[0]
    if mon_from_loc >= 1:
        return mon_from_loc
    if captured_indices:
        return captured_indices[0]
    return resolve_monitor_index_sync(raw_monitor)


class VisualOverlayManager:
    """Thread-safe & async-safe store for active preset-free screen drawings & holographic projections."""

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
        raw_kind = str(spec.get("kind") or "").strip().lower()
        if raw_kind not in VALID_OVERLAY_KINDS:
            if spec.get("shapes"):
                raw_kind = "draw"
            else:
                raw_kind = "project"

        oid = str(spec.get("id") or f"vis_{uuid.uuid4().hex[:8]}").strip()
        now_ms = int(time.time() * 1000)

        raw_dur = spec.get("duration_sec")
        dur_sec = _clamp(float(raw_dur), 0.0, MAX_OVERLAY_DURATION_SEC) if raw_dur is not None else DEFAULT_DURATION_SEC
        expires_at_ms = int(now_ms + round(dur_sec * 1000)) if dur_sec > 0.0 else None
        expires_mono = (time.monotonic() + dur_sec) if dur_sec > 0.0 else None

        pos = str(spec.get("position") or "top_right").strip().lower()
        if pos not in VALID_VISUAL_POSITIONS:
            pos = "top_right"

        accent = _normalize_shape_color(spec.get("accent_color"), "theme")

        try:
            mon_idx = max(0, int(spec.get("monitor_index") or 0))
        except (TypeError, ValueError):
            mon_idx = 0

        mode: str | None = None
        html_out = ""
        shapes_out: list[dict[str, Any]] = []
        card_width: int | None = None
        card_height: int | None = None
        interactive_out = False

        if raw_kind == "project":
            raw_mode = str(spec.get("mode") or "card").strip().lower()
            mode = raw_mode if raw_mode in VALID_PROJECT_MODES else "card"
            html_out = _prepare_projection_html(
                spec.get("html"),
                spec.get("svg"),
                fullscreen=(mode == "fullscreen"),
            )
            if mode == "card":
                cw_in = _coerce_float(spec.get("card_width"))
                ch_in = _coerce_float(spec.get("card_height"))
                card_width = int(round(_clamp(cw_in if cw_in is not None else DEFAULT_CARD_WIDTH, 260.0, 960.0)))
                card_height = int(round(_clamp(ch_in if ch_in is not None else DEFAULT_CARD_HEIGHT, 140.0, 760.0)))
                interactive_out = _coerce_bool(spec.get("interactive"), default=True)
            else:
                interactive_out = False
        else:
            default_brush = _normalize_brush(spec.get("brush"), fallback="marker")
            shapes_raw = spec.get("shapes")
            shapes_out = parse_draw_shapes(shapes_raw, default_brush=default_brush) if shapes_raw is not None else []
            interactive_out = False

        entry: dict[str, Any] = {
            "id": oid,
            "kind": raw_kind,
            "mode": mode,
            "title": str(spec.get("title") or "").strip(),
            "subtitle": str(spec.get("subtitle") or "").strip(),
            "html": html_out,
            "shapes": shapes_out,
            "model_used": str(spec.get("model_used") or "").strip(),
            "card_width": card_width,
            "card_height": card_height,
            "interactive": interactive_out,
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


def _build_routed_gemini_client(ctx: ToolContext, model: str, thinking_level: str) -> Any:
    """Instantiates an auto-routed Gemini client with safe fallbacks for test factories."""
    try:
        return ctx.gemini_factory(model, thinking_level)  # type: ignore[call-arg]
    except TypeError:
        try:
            return ctx.gemini_factory(model_override=model, thinking_level_override=thinking_level)  # type: ignore[call-arg]
        except TypeError:
            return ctx.gemini_factory()


async def _invoke_vision_artist(
    client: Any,
    images: list[tuple[str, bytes]],
    prompt: str,
    system_instruction: str,
    max_output_tokens: int = 4096,
    response_mime_type: str | None = None,
) -> str:
    """Invokes analyze_images with generous token limit & optional JSON MIME mode while staying compatible with 3/4-arg test mocks."""
    if response_mime_type is not None:
        try:
            return await client.analyze_images(
                images=images,
                prompt=prompt,
                system_instruction=system_instruction,
                max_output_tokens=max_output_tokens,
                response_mime_type=response_mime_type,
            )
        except TypeError:
            pass
    try:
        return await client.analyze_images(
            images=images,
            prompt=prompt,
            system_instruction=system_instruction,
            max_output_tokens=max_output_tokens,
        )
    except TypeError:
        return await client.analyze_images(
            images=images,
            prompt=prompt,
            system_instruction=system_instruction,
        )


def _shape_has_renderable_coords(shape: dict[str, Any]) -> bool:
    st = shape.get("type")
    if st == "freehand":
        pts = shape.get("points")
        return isinstance(pts, list) and len(pts) >= 2
    if st in ("line", "arrow"):
        return isinstance(shape.get("from"), list) and isinstance(shape.get("to"), list)
    if st == "rect":
        return (
            shape.get("x") is not None
            and shape.get("y") is not None
            and shape.get("width") is not None
            and shape.get("height") is not None
        )
    if st == "circle":
        return shape.get("x") is not None and shape.get("y") is not None
    if st == "text":
        return shape.get("x") is not None and shape.get("y") is not None and bool(shape.get("text"))
    if st == "textbox":
        return shape.get("x") is not None and shape.get("y") is not None and bool(shape.get("text"))
    if st == "svg_path":
        return bool(shape.get("d"))
    return False


def _freehand_loop_for_box(box: list[float]) -> list[list[float]]:
    """Generates a smooth organic hand-drawn oval loop around a normalized 0..1000 box_2d."""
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


async def _capture_protected_screens(raw_monitor: str, purpose: str) -> tuple[list[tuple[str, bytes]], str | None]:
    """Captures monitor screenshots with Jarvis Privacy Shield protection."""
    active_title = await asyncio.to_thread(get_foreground_window_title)
    if is_window_privacy_protected(active_title):
        return (
            [],
            f"{purpose} blocked by Jarvis Privacy Shield on sensitive window '{active_title}'.",
        )

    captures = await asyncio.to_thread(capture_monitors_jpeg_sync, raw_monitor or "all", 1600)
    if not captures:
        if not await asyncio.to_thread(is_desktop_interactive):
            return (
                [],
                "Cannot capture display because the Windows desktop is locked or J.A.R.V.I.S. "
                "is running in a non-interactive session.",
            )
        return [], f"Could not capture desktop monitors for {purpose.lower()}."
    return captures, None


async def _ground_draw_shapes_with_vision(
    shapes: list[dict[str, Any]],
    raw_monitor: str,
    complexity: str,
    prompt_hint: str,
    ctx: ToolContext,
) -> tuple[list[dict[str, Any]], int, bool, str, str | None]:
    """
    Grounds any `target`, `from_target`, or `to_target` visual anchors across `shapes`
    in ONE single multi-target Gemini Vision call with Privacy Shield protection.
    Returns (grounded_shapes, monitor_index, grounded_via_vision, model_used, error_message_or_none).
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

    if not unique_targets:
        mon_idx = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)
        valid = [sh for sh in shapes if _shape_has_renderable_coords(sh)]
        return valid, mon_idx, False, "", None

    if not ctx.settings_store.current.gemini_api_key.strip():
        return (
            [],
            0,
            False,
            "",
            "Gemini API key is required to visually ground drawing targets (or pass explicit 0..1000 coordinates).",
        )

    captures, cap_err = await _capture_protected_screens(raw_monitor, "Visual screen drawing target grounding")
    if cap_err:
        return [], 0, False, "", cap_err

    route = route_model_for_task(
        prompt_hint or f"mark {', '.join(unique_targets)}",
        ctx.settings_store.current,
        task_kind="draw",
        requested_complexity=complexity,
    )
    targets_json_str = json.dumps(unique_targets, ensure_ascii=False)
    vision_prompt = (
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
    vision_client = _build_routed_gemini_client(ctx, route.model, route.thinking_level)
    raw_resp = await _invoke_vision_artist(
        vision_client,
        captures,
        vision_prompt,
        "You are a pixel-accurate multi-target desktop UI locator. Return strictly valid JSON only.",
        max_output_tokens=2048,
        response_mime_type="application/json",
    )
    parsed = _parse_json_object(raw_resp)
    if parsed is None:
        return (
            [],
            0,
            False,
            route.model,
            f"Could not parse multi-target coordinates from Vision response: {str(raw_resp)[:160]}",
        )

    raw_targets = parsed.get("targets")
    if not isinstance(raw_targets, dict):
        if len(unique_targets) == 1 and parsed.get("found") and parsed.get("box_2d"):
            raw_targets = {unique_targets[0]: parsed}
        else:
            raw_targets = {}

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

    monitor_index = await asyncio.to_thread(
        _resolve_captured_monitor_index,
        parsed.get("monitor_number"),
        captures,
        raw_monitor,
    )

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
            elif st == "textbox":
                sh["x"] = xmin
                sh["y"] = ymin
                if sh.get("width") is None:
                    sh["width"] = round(_clamp(max(120.0, xmax - xmin), 60.0, 940.0), 2)
                if sh.get("height") is None:
                    sh["height"] = round(_clamp(max(32.0, ymax - ymin), 24.0, 880.0), 2)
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
            route.model,
            f"Could not visually locate requested drawing target(s): {', '.join(unique_targets)}.",
        )
    return grounded_shapes, monitor_index, any_grounded, route.model, None


def _build_marker_artist_prompt(user_prompt: str, default_brush: str, has_screenshots: bool) -> str:
    scene_guidance = (
        "Inspect the provided live monitor screenshot(s) carefully and align EVERY stroke pixel-accurately "
        "onto the real objects, regions, photo features, or UI elements visible on screen!\n"
        "- Identify which 1-based [Monitor N ...] holds the target scene and set monitor_number accordingly.\n"
        "- Ignore any J.A.R.V.I.S. overlay/HUD window unless explicitly asked.\n"
        if has_screenshots
        else "Compose a clear, well-proportioned visual sketch in the 0..1000 full-screen canvas.\n"
    )
    return (
        f"Screen Marker Drawing Request: {user_prompt}\n\n"
        f"{scene_guidance}"
        f"Preferred default brush: '{default_brush}'.\n"
        "Return a SINGLE-LINE COMPACT MINIFIED JSON object (no indentation, no newlines, no markdown fences), "
        "1 to 24 shapes, at most 14 points per smooth freehand curve, matching this schema:\n"
        '{"monitor_number":1,"title":"Short label","shapes":['
        '{"type":"freehand","brush":"marker","points":[[x,y],...],"color":"cyan","stroke_width":7,"smooth":true,"delay_ms":0},'
        '{"type":"arrow","brush":"marker","from":[x1,y1],"to":[x2,y2],"curve":0.25,"color":"amber","label":"Step","delay_ms":140},'
        '{"type":"line","brush":"highlighter","from":[x1,y1],"to":[x2,y2],"color":"yellow","stroke_width":26,"delay_ms":260},'
        '{"type":"circle","brush":"marker","x":500,"y":400,"rx":90,"ry":60,"color":"red","delay_ms":380},'
        '{"type":"rect","brush":"pen","x":120,"y":200,"width":240,"height":90,"color":"emerald","delay_ms":500},'
        '{"type":"text","x":500,"y":120,"text":"Concise Label","size":18,"badge":true,"color":"white","delay_ms":620},'
        '{"type":"textbox","x":560,"y":180,"width":280,"title":"Summary","text":"Line 1\\nLine 2","box_style":"paper","align":"left","size":16,"color":"navy","delay_ms":680},'
        '{"type":"svg_path","brush":"neon","d":"M 200 700 Q 350 500 500 650","color":"cyan","delay_ms":740}'
        "]}\n"
        "Rules:\n"
        "- Return ONE SINGLE-LINE minified JSON object ONLY (zero pretty-printing, zero extra prose, zero markdown fences).\n"
        "- Use 1 to 24 shapes total and at most 14 points per smooth freehand curve.\n"
        "- All coordinates MUST be normalized 0..1000 (x: left->right, y: top->bottom).\n"
        "- Choose natural brushes: 'marker' (bold hand-drawn strokes/arrows), 'highlighter' (wide translucent wash over text/lines, great with 'yellow'/'pink'/'cyan'), 'pen' (crisp fine ink), 'neon' (Stark laser glow).\n"
        "- Allowed named colors: theme, amber, cyan, emerald, red, yellow, pink, white, black, navy, blue (or #RRGGBB hex).\n"
        "- Use ascending delay_ms (e.g. +110ms per stroke) so strokes draw sequentially like a real hand.\n"
        "- For multi-line answers, notes, captions, or wrapped explanations use \"type\":\"textbox\" (box_style: 'paper' or 'transparent' with 'navy'/'black' ink on white worksheets/PDFs, 'glass' on dark screens, 'sticky' for sticky notes, 'outline' for crisp frames); for short single-line labels use \"type\":\"text\" (badge:false with dark/navy ink on white worksheets, badge:true over busy/dark photos)."
    )


def _build_textbox_artist_prompt(
    user_prompt: str,
    *,
    default_style: str,
    default_align: str,
    default_font_size: float,
    default_color: str,
    has_screenshots: bool,
) -> str:
    scene_guidance = (
        "Inspect the provided live monitor screenshot(s) carefully and align EVERY text box pixel-accurately "
        "onto the exact answer blanks, worksheet regions, margins, diagram sections, or paragraphs visible on screen!\n"
        "- Identify which 1-based [Monitor N ...] holds the target content and set monitor_number accordingly.\n"
        "- Ignore any J.A.R.V.I.S. overlay/HUD window unless explicitly requested.\n"
        if has_screenshots
        else "Place clear, well-proportioned, non-overlapping text boxes in the 0..1000 full-screen canvas.\n"
    )
    return (
        f"On-Screen Text Box Placement Request: {user_prompt}\n\n"
        f"{scene_guidance}"
        f"Defaults — style: '{default_style}', align: '{default_align}', font_size: {default_font_size}, color: '{default_color}'.\n"
        "Return a SINGLE-LINE COMPACT MINIFIED JSON object (no indentation, no outer newlines, no markdown fences), "
        "1 to 24 text boxes, matching this exact schema:\n"
        '{"monitor_number":1,"title":"Short label","boxes":['
        '{"title":"Optional Header","text":"Line 1\\nLine 2","x":120,"y":200,"width":280,"box_style":"paper","align":"left","size":16,"color":"navy"}'
        "]}\n"
        "Rules:\n"
        "- Return ONE SINGLE-LINE minified JSON object ONLY (zero pretty-printing, zero extra prose, zero markdown fences).\n"
        "- All coordinates MUST be normalized 0..1000 (x: left->right, y: top->bottom, width: 60..940, optional height: 24..880).\n"
        "- Omit height when vertical auto-sizing is best so wrapped multi-line text never clips.\n"
        "- Use literal \\n inside JSON string values for multi-line paragraphs, numbered steps, or bullet lists.\n"
        "- Choose the cleanest box_style for the visible surface:\n"
        "  * 'paper' (crisp white paper card) or 'transparent' (pure wrapped ink) with 'navy' or 'black' ink on white worksheets, PDFs, or light documents;\n"
        "  * 'glass' (sleek dark translucent Stark glass) with 'theme', 'cyan', 'amber', 'emerald', or 'white' on dark apps, IDEs, or photos;\n"
        "  * 'sticky' (warm golden sticky note) for margin notes, reminders, or annotations;\n"
        "  * 'outline' (crisp colored border) for clean diagram callouts.\n"
        "- Allowed named colors: theme, amber, cyan, emerald, red, yellow, pink, white, black, navy, blue (or #RRGGBB hex).\n"
        "- Never overlap text boxes with each other or obscure the question prompt itself."
    )


def _build_projection_artist_prompt(
    user_prompt: str,
    mode: str,
    has_screenshots: bool,
    accent_color: str,
) -> str:
    if mode == "fullscreen":
        scene_rules = (
            "Inspect the provided live monitor screenshot(s) closely to find the EXACT normalized 0..1000 positions "
            "of the real objects/regions on screen (e.g. ocean/sea, clouds, land, code editor lines, chart areas, buttons) "
            "and align every animated vector, arrow, particle, highlight, and label directly onto those real objects!\n"
            "- Set monitor_number to the 1-based [Monitor N ...] containing the target scene.\n"
            if has_screenshots
            else "- Compose a full-viewport 0..1000 transparent holographic overlay.\n"
        )
        return (
            f"Full-Screen Transparent Holographic Projection Request: {user_prompt}\n\n"
            f"{scene_rules}"
            "Return ONLY a single strictly valid JSON object with NO markdown fences:\n"
            '{"monitor_number": 1, "title": "Short title", "html": "<style>...</style><svg viewBox=\\"0 0 1000 1000\\" preserveAspectRatio=\\"none\\" style=\\"position:fixed;inset:0;width:100vw;height:100vh;background:transparent;\\">...</svg>"}\n'
            "CRITICAL VISUAL RULES for fullscreen projection:\n"
            "1. html, body MUST stay 100% transparent (`background: transparent !important; width: 100vw; height: 100vh; overflow: hidden;`). NEVER draw an opaque or dimmed full-screen backdrop covering the live photo/desktop!\n"
            "2. Use a full-viewport transparent SVG (`viewBox='0 0 1000 1000' preserveAspectRatio='none'`) and/or positioned HTML elements aligned directly to the objects in the screenshot.\n"
            "3. Animate flows and processes smoothly using pure CSS `@keyframes` (e.g. animated dashed flow paths, rising particles, gently pulsing glows, falling droplets).\n"
            "4. Put crisp dark translucent pill backdrops (`rgba(8, 12, 20, 0.82)` with thin accent border and bright `#F8FAFC` text) behind every label so text pops clearly over bright skies, clouds, or light themes.\n"
            f"5. Preferred accent color: {accent_color}. No external URLs, scripts, fonts, or iframes — 100% self-contained inline CSS/SVG/JS."
        )

    return (
        f"Bespoke Floating Stark HUD Visual Card Request: {user_prompt}\n\n"
        "Return ONLY a single strictly valid JSON object with NO markdown fences:\n"
        '{"monitor_number": 1, "title": "Short title", "html": "<style>...</style><div>...</div>"}\n'
        "CRITICAL VISUAL RULES for card mode:\n"
        "1. Craft clean, self-contained dark-transparent HTML/CSS/SVG/Canvas/JS markup using CSS variables: "
        "`var(--accent)`, `var(--accent-soft)`, `var(--text)`, `var(--muted)`, `var(--border)`, `var(--surface)`.\n"
        "2. Build rich custom visuals tailored to the request: diagrams, interactive widgets (sliders/tabs/calculators), "
        "charts, comparison tables, flowcharts, math plots, or schematics.\n"
        f"3. Preferred accent color: {accent_color}. Keep layout responsive inside the card with zero external URLs or CDN links."
    )


def _extract_projection_payload(raw_resp: str, *, fullscreen: bool) -> tuple[str, str, Any]:
    """Extracts (html, title, monitor_number) from Vision/Code artist response with raw HTML/SVG fallback."""
    parsed = _parse_json_object(raw_resp)
    if parsed is not None:
        html_part = _prepare_projection_html(parsed.get("html"), parsed.get("svg"), fullscreen=fullscreen)
        if html_part:
            return html_part, str(parsed.get("title") or "").strip(), parsed.get("monitor_number")

    cleaned = _CODE_FENCE_RE.sub("", str(raw_resp or "")).strip()
    if cleaned and _HTML_FRAGMENT_RE.search(cleaned):
        if cleaned.lower().startswith("<svg"):
            return _prepare_projection_html(None, cleaned, fullscreen=fullscreen), "", None
        return _prepare_projection_html(cleaned, None, fullscreen=fullscreen), "", None
    return "", "", None


class DrawOnScreenTool(JarvisTool):
    spec = ToolSpec(
        name="draw_on_screen",
        description=(
            "Real click-through screen marker, highlighter, pen, and neon drawing canvas over the Windows desktop and apps. "
            "Pass `prompt` (with `inspect_screen=true`, the default) to let J.A.R.V.I.S. inspect the live screen/photo and draw "
            "pixel-aligned strokes directly onto real objects or UI — automatically switching between Gemini 4 Hydrogen (quick marks), "
            "Gemini 4 Neon (complex sketches/diagrams), and Gemini 4 Carbon (frontier visual math/reasoning). "
            "Or pass `shapes_json` directly for instant vector strokes (freehand, arrow, line, rect, circle, text, svg_path) "
            "with brush styles ('marker', 'highlighter', 'pen', 'neon') and optional Vision-grounded target/from_target/to_target. "
            "Defaults to replace=false so consecutive marker strokes layer naturally."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "prompt",
                "string",
                "Natural-language description of what to draw, mark, highlight, or sketch on screen (runs Vision Scene Marker Artist when shapes_json is omitted).",
            ),
            ToolParam(
                "shapes_json",
                "string",
                (
                    "Optional direct JSON array of vector marker strokes (up to 48) in 0..1000 coordinates: "
                    'freehand, arrow, line, rect, circle, text, textbox, svg_path — each supporting brush, color, stroke_width, delay_ms, '
                    "and optional target/from_target/to_target."
                ),
            ),
            ToolParam(
                "brush",
                "string",
                "Default brush style: 'marker' (bold smooth marker), 'highlighter' (wide translucent wash), 'pen' (fine crisp ink), or 'neon' (Stark laser glow).",
                enum=list(VALID_BRUSHES),
            ),
            ToolParam(
                "inspect_screen",
                "boolean",
                "Defaults to true when `prompt` is used without `shapes_json` (or when shapes include Vision targets). Captures live monitor(s) with Privacy Shield.",
            ),
            ToolParam(
                "complexity",
                "string",
                "Model tier hint: 'auto' (default — Hydrogen for quick marks, Neon for complex sketches, Carbon for frontier), 'simple', 'complex', or 'frontier'.",
                enum=list(VALID_COMPLEXITY_CHOICES),
            ),
            ToolParam("title", "string", "Optional short label shown on the compact corner 'Clear ×' pill."),
            ToolParam("monitor", "string", "Optional monitor selector: 'primary', 'left', 'right', '1', '2', or 'all'."),
            ToolParam(
                "accent_color",
                "string",
                "Default accent color for strokes using 'theme' ('theme', 'amber', 'cyan', 'emerald', 'red', 'yellow', 'pink', 'white', 'black', 'navy', 'blue', or #RRGGBB).",
            ),
            ToolParam(
                "duration_sec",
                "number",
                "Auto-dismiss timeout in seconds (default 30; 0 stays until dismissed; max 300).",
            ),
            ToolParam(
                "replace",
                "boolean",
                "If false (default), layers new marker strokes onto existing drawings/projections; set true to replace all existing overlays.",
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

        brush = _normalize_brush(args.get("brush"), fallback="marker")
        complexity = str(args.get("complexity") or "auto").strip().lower()
        if complexity not in VALID_COMPLEXITY_CHOICES:
            complexity = "auto"

        prompt = str(args.get("prompt") or "").strip()
        raw_shapes_arg = args.get("shapes_json") if args.get("shapes_json") is not None else args.get("shapes")
        direct_shapes = parse_draw_shapes(raw_shapes_arg, default_brush=brush) if raw_shapes_arg is not None else []

        if not direct_shapes and not prompt:
            return ToolResult.fail(
                "draw_on_screen requires either 'prompt' (for Vision-guided screen sketching) or 'shapes_json' "
                "containing at least one valid drawing stroke."
            )

        title = str(args.get("title") or "").strip()
        raw_monitor = str(args.get("monitor") or "").strip()
        accent_color = _normalize_shape_color(args.get("accent_color"), "theme")
        replace = _coerce_bool(args.get("replace"), default=False)
        dur_in = _coerce_float(args.get("duration_sec"))
        duration_sec = _clamp(dur_in, 0.0, MAX_OVERLAY_DURATION_SEC) if dur_in is not None else DEFAULT_DURATION_SEC

        grounded_via_vision = False
        model_used = ""
        monitor_index = 0
        final_shapes: list[dict[str, Any]] = []

        if direct_shapes:
            has_targets = any(
                bool(sh.get("target") or sh.get("from_target") or sh.get("to_target"))
                for sh in direct_shapes
            )
            inspect_flag = _coerce_bool(args.get("inspect_screen"), default=has_targets)
            if has_targets and inspect_flag:
                grounded_shapes, monitor_index, grounded_via_vision, model_used, err = (
                    await _ground_draw_shapes_with_vision(
                        shapes=direct_shapes,
                        raw_monitor=raw_monitor,
                        complexity=complexity,
                        prompt_hint=prompt or title,
                        ctx=ctx,
                    )
                )
                if err:
                    return ToolResult.fail(err)
                final_shapes = grounded_shapes
            else:
                monitor_index = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)
                final_shapes = [sh for sh in direct_shapes if _shape_has_renderable_coords(sh)]
                if not final_shapes:
                    return ToolResult.fail(
                        "Provided shapes had no renderable coordinates (enable inspect_screen=true for target grounding)."
                    )
        else:
            # Vision / Creative Scene Marker Artist path driven by `prompt`
            if not ctx.settings_store.current.gemini_api_key.strip():
                return ToolResult.fail(
                    "Gemini API key is required for prompt-driven draw_on_screen (or pass explicit shapes_json)."
                )

            inspect_screen = _coerce_bool(args.get("inspect_screen"), default=True)
            captures: list[tuple[str, bytes]] = []
            if inspect_screen:
                captures, cap_err = await _capture_protected_screens(raw_monitor, "Screen marker inspection")
                if cap_err:
                    return ToolResult.fail(cap_err)
                grounded_via_vision = True

            route = route_model_for_task(
                prompt,
                ctx.settings_store.current,
                task_kind="draw",
                requested_complexity=complexity,
            )
            model_used = route.model
            artist_thinking = route.thinking_level
            low_model = route.model.lower()
            if "neon" in low_model or ("carbon" in low_model and complexity != "frontier"):
                artist_thinking = "LOW"
            log.info(
                "draw_on_screen Vision Marker Artist [%s] -> %s (%s): %s",
                route.tier,
                route.model,
                artist_thinking,
                route.reason,
            )

            artist_prompt = _build_marker_artist_prompt(prompt, brush, has_screenshots=bool(captures))
            client = _build_routed_gemini_client(ctx, route.model, artist_thinking)
            raw_resp = await _invoke_vision_artist(
                client,
                captures,
                artist_prompt,
                "You are J.A.R.V.I.S. Spatial Screen Marker Artist. Return strictly valid single-line minified JSON only.",
                max_output_tokens=8192,
                response_mime_type="application/json",
            )

            parsed = _parse_json_object(raw_resp)
            if parsed is not None and isinstance(parsed.get("shapes"), list):
                candidate_shapes = parse_draw_shapes(parsed.get("shapes"), default_brush=brush)
                if not title and parsed.get("title"):
                    title = str(parsed.get("title")).strip()
                parsed_mon = parsed.get("monitor_number")
            else:
                candidate_shapes = parse_draw_shapes(raw_resp, default_brush=brush)
                parsed_mon = None
                if candidate_shapes and isinstance(raw_resp, str):
                    m_mon = re.search(r'"monitor_number"\s*:\s*(\d+)', raw_resp)
                    if m_mon:
                        parsed_mon = int(m_mon.group(1))

            final_shapes = [sh for sh in candidate_shapes if _shape_has_renderable_coords(sh)]
            if not final_shapes:
                return ToolResult.fail(
                    f"Screen Marker Artist ({model_used}) did not produce valid strokes for '{prompt[:80]}'."
                )

            if captures:
                monitor_index = await asyncio.to_thread(
                    _resolve_captured_monitor_index,
                    parsed_mon,
                    captures,
                    raw_monitor,
                )
            else:
                monitor_index = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)

        entry = await manager.show(
            {
                "kind": "draw",
                "brush": brush,
                "title": title,
                "shapes": final_shapes,
                "model_used": model_used,
                "monitor_index": monitor_index,
                "accent_color": accent_color,
                "duration_sec": duration_sec,
            },
            replace=replace,
        )

        n_shapes = len(entry["shapes"])
        mon_tag = f" on Monitor {monitor_index}" if monitor_index >= 1 else ""
        meta_parts = [f"id={entry['id']}"]
        if model_used:
            meta_parts.append(f"model={model_used}")
        meta_str = ", ".join(meta_parts)
        return ToolResult.ok(
            f"Drew {n_shapes} {brush} stroke{'s' if n_shapes != 1 else ''} on screen{mon_tag} ({meta_str}).",
            data={
                "overlay": entry,
                "shape_count": n_shapes,
                "brush": brush,
                "model_used": model_used,
                "grounded_via_vision": grounded_via_vision,
                "active_count": len(manager.active_items()),
            },
        )


class AddTextBoxTool(JarvisTool):
    spec = ToolSpec(
        name="add_text_box",
        description=(
            "Places crisp, multi-line wrapped on-screen text boxes directly over any Windows app, PDF, worksheet, "
            "code editor, or photo — with optional hover Copy/Edit/Dismiss controls while keeping the rest of the screen click-through. "
            "Three effortless modes:\n"
            "1) Single text box: pass `text` (supports `\\n` newlines, up to 1200 chars) + optional `title`, `x`/`y`/`width`/`height` (0..1000) OR Vision `target`.\n"
            "2) Multi-box batch: pass `boxes_json` to place multiple text boxes in ONE call.\n"
            "3) Vision Auto-Placement: pass `prompt` (with `inspect_screen=true`, the default) so J.A.R.V.I.S. inspects the live screen "
            "(Privacy Shielded) and places 1+ pixel-aligned text boxes automatically (ideal for filling out worksheets/PDFs, sticky notes next to paragraphs, or diagram explanations).\n"
            "Styles: 'glass' (dark Stark HUD, default), 'paper' (crisp white paper + dark ink for white worksheets/PDFs), "
            "'sticky' (warm yellow note), 'transparent' (pure wrapped ink on screen), 'outline' (crisp colored frame). "
            "Defaults to replace=false so text boxes layer cleanly alongside drawings and projections."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "text",
                "string",
                "Text content for a single text box (supports \\n multi-line paragraphs/bullets, up to 1200 chars).",
            ),
            ToolParam(
                "boxes_json",
                "string",
                (
                    "Optional JSON array of multiple text boxes in ONE call: "
                    '[{"text":"...","title":"...","x":...,"y":...,"width":...,"height":...,"target":"...","style":"paper|glass|sticky|transparent|outline","align":"left|center|right","font_size":16,"color":"..."}].'
                ),
            ),
            ToolParam(
                "prompt",
                "string",
                "Vision Auto-Placement mode: inspects the live screen (Privacy Shielded) and places 1+ crisp wrapped text boxes at exact normalized coordinates.",
            ),
            ToolParam("title", "string", "Optional short header inside a single text box (or Clear pill label)."),
            ToolParam(
                "target",
                "string",
                "Visual target description on screen (e.g. 'answer blank for question 1', 'top right margin') grounded automatically via Gemini Vision.",
            ),
            ToolParam("x", "number", "Left position in normalized 0..1000 screen coordinates."),
            ToolParam("y", "number", "Top position in normalized 0..1000 screen coordinates."),
            ToolParam("width", "number", "Box width in normalized 0..1000 screen coordinates (default 240, clamped 60..940)."),
            ToolParam(
                "height",
                "number",
                "Optional minimum height in normalized 0..1000 screen coordinates (omit to auto-size vertically; clamped 24..880).",
            ),
            ToolParam(
                "style",
                "string",
                "Visual box style: 'glass' (default), 'paper' (white worksheets/PDFs), 'sticky' (warm note), 'transparent' (pure ink), or 'outline'.",
                enum=list(VALID_TEXT_BOX_STYLES),
            ),
            ToolParam(
                "align",
                "string",
                "Text alignment inside the box: 'left' (default), 'center', or 'right'.",
                enum=list(VALID_TEXT_ALIGNS),
            ),
            ToolParam("font_size", "number", "Font size in px (10..48, default 16)."),
            ToolParam(
                "accent_color",
                "string",
                "Accent or ink color ('theme', 'amber', 'cyan', 'emerald', 'red', 'yellow', 'pink', 'white', 'black', 'navy', 'blue', or #RRGGBB hex).",
            ),
            ToolParam(
                "editable",
                "boolean",
                "If true (default), hovering reveals Copy & dismiss buttons and clicking edits text in place while keeping the rest of the screen click-through.",
            ),
            ToolParam(
                "inspect_screen",
                "boolean",
                "Defaults to true when `prompt` or `target` is used. Captures live monitor(s) with Privacy Shield.",
            ),
            ToolParam(
                "complexity",
                "string",
                "Model tier hint for Vision Auto-Placement: 'auto' (default — Gemini 4 Neon LOW), 'simple', 'complex', or 'frontier' (Gemini 4 Carbon MEDIUM).",
                enum=list(VALID_COMPLEXITY_CHOICES),
            ),
            ToolParam("monitor", "string", "Optional monitor selector: 'primary', 'left', 'right', '1', '2', or 'all'."),
            ToolParam(
                "duration_sec",
                "number",
                "Auto-dismiss timeout in seconds (default 60; 0 stays until dismissed; max 300).",
            ),
            ToolParam(
                "replace",
                "boolean",
                "If false (default), layers text boxes alongside existing overlays; set true to replace all existing overlays.",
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

        default_style = _normalize_text_box_style(
            args.get("style") if args.get("style") is not None else args.get("box_style"),
            fallback="glass",
        )
        default_align = _normalize_text_align(args.get("align"), fallback="left")
        fs_raw = (
            args.get("font_size")
            if args.get("font_size") is not None
            else args.get("size")
            if args.get("size") is not None
            else args.get("text_size")
        )
        fs_in = _coerce_float(fs_raw)
        default_font_size = round(_clamp(fs_in if fs_in is not None else 16.0, 10.0, 48.0), 1)
        default_color = _normalize_shape_color(args.get("accent_color") or args.get("color"), "theme")
        default_editable = _coerce_bool(args.get("editable"), default=True)

        complexity = str(args.get("complexity") or "auto").strip().lower()
        if complexity not in VALID_COMPLEXITY_CHOICES:
            complexity = "auto"

        title = str(args.get("title") or "").strip()[:90]
        raw_monitor = str(args.get("monitor") or "").strip()
        replace = _coerce_bool(args.get("replace"), default=False)
        dur_in = _coerce_float(args.get("duration_sec"))
        duration_sec = _clamp(dur_in, 0.0, MAX_OVERLAY_DURATION_SEC) if dur_in is not None else DEFAULT_TEXT_BOX_DURATION_SEC

        raw_boxes_arg = args.get("boxes_json") if args.get("boxes_json") is not None else args.get("boxes")
        direct_boxes = (
            parse_text_boxes(
                raw_boxes_arg,
                default_style=default_style,
                default_align=default_align,
                default_font_size=default_font_size,
                default_color=default_color,
                default_editable=default_editable,
            )
            if raw_boxes_arg is not None
            else []
        )

        single_text = _clean_multiline_text(args.get("text"), MAX_TEXT_BOX_CHARS)
        prompt = str(args.get("prompt") or "").strip()
        target = str(args.get("target") or "").strip()[:160]
        x_in = _coerce_float(args.get("x"))
        y_in = _coerce_float(args.get("y"))
        w_in = _coerce_float(args.get("width"))
        h_in = _coerce_float(args.get("height"))

        if not direct_boxes and not single_text and not prompt:
            return ToolResult.fail(
                "add_text_box requires 'text' (for a single text box), 'boxes_json' (for multiple text boxes), "
                "or 'prompt' (for Vision auto-placement on screen)."
            )

        grounded_via_vision = False
        model_used = ""
        monitor_index = 0
        final_shapes: list[dict[str, Any]] = []

        # Mode 1: Multi-box batch via `boxes_json`
        if direct_boxes:
            has_targets = any(bool(sh.get("target")) for sh in direct_boxes)
            inspect_flag = _coerce_bool(args.get("inspect_screen"), default=has_targets)
            if has_targets and inspect_flag:
                grounded_shapes, monitor_index, grounded_via_vision, model_used, err = (
                    await _ground_draw_shapes_with_vision(
                        shapes=direct_boxes,
                        raw_monitor=raw_monitor,
                        complexity=complexity,
                        prompt_hint=prompt or title or "text box placement",
                        ctx=ctx,
                    )
                )
                if err:
                    return ToolResult.fail(err)
                final_shapes = grounded_shapes
            else:
                monitor_index = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)
                final_shapes = [sh for sh in direct_boxes if _shape_has_renderable_coords(sh)]
                if not final_shapes:
                    return ToolResult.fail(
                        "Provided boxes_json items had no renderable coordinates (provide x/y, box_2d, or target with inspect_screen=true)."
                    )

        # Mode 2: Single direct text box via `text` (unless user passed `prompt` without coords/target)
        elif single_text and not (prompt and x_in is None and y_in is None and not target):
            raw_single: dict[str, Any] = {
                "type": "textbox",
                "text": single_text,
                "box_style": default_style,
                "align": default_align,
                "size": default_font_size,
                "color": default_color,
                "editable": default_editable,
            }
            if title:
                raw_single["title"] = title
            if target:
                raw_single["target"] = target
            if x_in is not None or y_in is not None:
                raw_single["x"] = x_in if x_in is not None else 640.0
                raw_single["y"] = y_in if y_in is not None else 140.0
            elif not target:
                raw_single["x"] = 640.0
                raw_single["y"] = 140.0
            if w_in is not None:
                raw_single["width"] = w_in
            if h_in is not None:
                raw_single["height"] = h_in

            norm_single = _normalize_single_shape(raw_single, default_brush="pen", stagger_index=0)
            if norm_single is None:
                return ToolResult.fail("Could not build valid text box from provided parameters.")

            inspect_flag = _coerce_bool(args.get("inspect_screen"), default=bool(target))
            if target and inspect_flag and (x_in is None or y_in is None):
                grounded_shapes, monitor_index, grounded_via_vision, model_used, err = (
                    await _ground_draw_shapes_with_vision(
                        shapes=[norm_single],
                        raw_monitor=raw_monitor,
                        complexity=complexity,
                        prompt_hint=prompt or title or f"text box on {target}",
                        ctx=ctx,
                    )
                )
                if err:
                    return ToolResult.fail(err)
                final_shapes = grounded_shapes
            else:
                monitor_index = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)
                if not _shape_has_renderable_coords(norm_single):
                    return ToolResult.fail(
                        "Single text box requires x/y coordinates or target with inspect_screen=true."
                    )
                final_shapes = [norm_single]

        # Mode 3: Vision Auto-Placement via `prompt`
        else:
            if not ctx.settings_store.current.gemini_api_key.strip():
                return ToolResult.fail(
                    "Gemini API key is required for Vision auto-placement in add_text_box (or pass explicit x/y with text or boxes_json)."
                )

            inspect_screen = _coerce_bool(args.get("inspect_screen"), default=True)
            captures: list[tuple[str, bytes]] = []
            if inspect_screen:
                captures, cap_err = await _capture_protected_screens(raw_monitor, "On-screen text box placement")
                if cap_err:
                    return ToolResult.fail(cap_err)
                grounded_via_vision = True

            effective_prompt = prompt
            if single_text:
                effective_prompt = f"{prompt}\nExact text to place inside the text box:\n{single_text}"

            route = route_model_for_task(
                f"text box: {effective_prompt}",
                ctx.settings_store.current,
                task_kind="draw",
                requested_complexity=complexity,
            )
            model_used = route.model
            artist_thinking = route.thinking_level
            low_model = route.model.lower()
            if "neon" in low_model or ("carbon" in low_model and complexity != "frontier" and route.tier != "frontier"):
                artist_thinking = "LOW"
            log.info(
                "add_text_box Vision Auto-Placement [%s] -> %s (%s): %s",
                route.tier,
                route.model,
                artist_thinking,
                route.reason,
            )

            artist_prompt = _build_textbox_artist_prompt(
                effective_prompt,
                default_style=default_style,
                default_align=default_align,
                default_font_size=default_font_size,
                default_color=default_color,
                has_screenshots=bool(captures),
            )
            client = _build_routed_gemini_client(ctx, route.model, artist_thinking)
            raw_resp = await _invoke_vision_artist(
                client,
                captures,
                artist_prompt,
                "You are J.A.R.V.I.S. Spatial On-Screen Text Box Designer. Return strictly valid single-line minified JSON only.",
                max_output_tokens=8192,
                response_mime_type="application/json",
            )

            parsed = _parse_json_object(raw_resp)
            parsed_mon: Any = None
            if parsed is not None and (isinstance(parsed.get("boxes"), list) or isinstance(parsed.get("shapes"), list)):
                candidate_boxes = parse_text_boxes(
                    parsed,
                    default_style=default_style,
                    default_align=default_align,
                    default_font_size=default_font_size,
                    default_color=default_color,
                    default_editable=default_editable,
                )
                if not title and parsed.get("title"):
                    title = str(parsed.get("title")).strip()[:90]
                parsed_mon = parsed.get("monitor_number")
            else:
                candidate_boxes = parse_text_boxes(
                    raw_resp,
                    default_style=default_style,
                    default_align=default_align,
                    default_font_size=default_font_size,
                    default_color=default_color,
                    default_editable=default_editable,
                )
                if candidate_boxes and isinstance(raw_resp, str):
                    m_mon = re.search(r'"monitor_number"\s*:\s*(\d+)', raw_resp)
                    if m_mon:
                        parsed_mon = int(m_mon.group(1))

            final_shapes = [sh for sh in candidate_boxes if _shape_has_renderable_coords(sh)]
            if not final_shapes:
                return ToolResult.fail(
                    f"Text Box Vision Auto-Placement ({model_used}) did not produce valid text boxes for '{prompt[:80]}'."
                )

            if captures:
                monitor_index = await asyncio.to_thread(
                    _resolve_captured_monitor_index,
                    parsed_mon,
                    captures,
                    raw_monitor,
                )
            else:
                monitor_index = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)

        overlay_title = title
        if not overlay_title and len(final_shapes) == 1:
            overlay_title = str(final_shapes[0].get("title") or "").strip()
        if not overlay_title:
            overlay_title = "Text Box" if len(final_shapes) == 1 else f"Text Boxes ({len(final_shapes)})"

        entry = await manager.show(
            {
                "kind": "draw",
                "brush": "pen",
                "title": overlay_title,
                "shapes": final_shapes,
                "model_used": model_used,
                "monitor_index": monitor_index,
                "accent_color": default_color,
                "duration_sec": duration_sec,
            },
            replace=replace,
        )

        n_boxes = len(entry["shapes"])
        mon_tag = f" on Monitor {monitor_index}" if monitor_index >= 1 else ""
        meta_parts = [f"id={entry['id']}"]
        if model_used:
            meta_parts.append(f"model={model_used}")
        meta_str = ", ".join(meta_parts)
        return ToolResult.ok(
            f"Placed {n_boxes} text box{'es' if n_boxes != 1 else ''} on screen{mon_tag} ({meta_str}).",
            data={
                "overlay": entry,
                "box_count": n_boxes,
                "style": default_style,
                "model_used": model_used,
                "grounded_via_vision": grounded_via_vision,
                "active_count": len(manager.active_items()),
            },
        )


class ProjectOnScreenTool(JarvisTool):
    spec = ToolSpec(
        name="project_on_screen",
        description=(
            "Preset-free holographic projection over the Windows screen. Two clean modes:\n"
            "- mode='fullscreen': 100% transparent, click-through full-viewport animated SVG/HTML projection aligned "
            "directly onto live screen photos, diagrams, or apps (e.g. projecting the water cycle onto a sea & clouds photo). "
            "Auto-selected whenever inspect_screen=true or the prompt mentions projecting onto an image/screen/photo.\n"
            "- mode='card': sleek floating translucent Stark glass HUD frame (hover-interactive inside, click-through outside) "
            "for bespoke self-made diagrams, interactive widgets, charts, tables, flowcharts, and math plots.\n"
            "Automatically routes prompt generation to Gemini 4 Neon (MEDIUM) by default or Gemini 4 Carbon (MEDIUM) for frontier complexity; "
            "or pass direct `html` / `svg` for zero extra LLM latency."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "prompt",
                "string",
                "Natural-language visual or scene projection goal (runs auto-routed Gemini Vision/Code Artist when html/svg are omitted).",
            ),
            ToolParam(
                "html",
                "string",
                "Direct self-made HTML/CSS/SVG/Canvas/JS markup (<= 96 KB, skips extra LLM generation call).",
            ),
            ToolParam(
                "svg",
                "string",
                "Shorthand standalone <svg>...</svg> markup (auto-wrapped cleanly when html is empty).",
            ),
            ToolParam(
                "mode",
                "string",
                "Projection surface: 'fullscreen' (100% transparent click-through overlay aligned to live screen) or 'card' (floating Stark glass frame).",
                enum=list(VALID_PROJECT_MODES),
            ),
            ToolParam(
                "inspect_screen",
                "boolean",
                "Defaults to true when mode='fullscreen' (or auto-detected scene projection) and `prompt` is provided. Captures live monitor(s) with Privacy Shield.",
            ),
            ToolParam(
                "complexity",
                "string",
                "Model tier hint: 'auto' (default — Gemini 4 Neon MEDIUM, upgrading to Gemini 4 Carbon MEDIUM for frontier), 'simple', 'complex', or 'frontier'.",
                enum=list(VALID_COMPLEXITY_CHOICES),
            ),
            ToolParam("title", "string", "Optional short title for the projection card or corner clear pill."),
            ToolParam("subtitle", "string", "Optional secondary caption for card mode."),
            ToolParam("monitor", "string", "Optional monitor selector: 'primary', 'left', 'right', '1', '2', or 'all'."),
            ToolParam(
                "position",
                "string",
                "Anchor position for mode='card' (default 'top_right').",
                enum=list(VALID_VISUAL_POSITIONS),
            ),
            ToolParam(
                "card_width",
                "integer",
                "Preferred width in CSS px for mode='card' (default 480, clamped 260..960).",
            ),
            ToolParam(
                "card_height",
                "integer",
                "Preferred content height in CSS px for mode='card' (default 400, clamped 140..760).",
            ),
            ToolParam(
                "accent_color",
                "string",
                "Accent color ('theme', 'amber', 'cyan', 'emerald', 'red', 'yellow', 'pink', 'white', 'black', 'navy', 'blue', or #RRGGBB).",
            ),
            ToolParam(
                "duration_sec",
                "number",
                "Auto-dismiss timeout in seconds (default 30; 0 stays until dismissed; max 300).",
            ),
            ToolParam(
                "replace",
                "boolean",
                "If true (default), replaces existing overlays; set false to layer multiple projections/drawings.",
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

        prompt = str(args.get("prompt") or "").strip()
        raw_html = args.get("html")
        raw_svg = args.get("svg")
        has_direct_markup = bool(_sanitize_custom_html(raw_html) or _sanitize_custom_html(raw_svg))

        if not has_direct_markup and not prompt:
            return ToolResult.fail(
                "project_on_screen requires 'prompt' (for scene-aware or bespoke visual generation) or direct 'html'/'svg' markup."
            )

        explicit_mode = str(args.get("mode") or "").strip().lower()
        explicit_inspect = args.get("inspect_screen")
        scene_hint = bool(prompt and _SCENE_PROJECTION_HINT_RE.search(prompt))

        if explicit_mode in VALID_PROJECT_MODES:
            mode = explicit_mode
        elif (explicit_inspect is not None and _coerce_bool(explicit_inspect, False)) or scene_hint:
            mode = "fullscreen"
        else:
            mode = "card"

        if explicit_inspect is not None:
            inspect_screen = _coerce_bool(explicit_inspect, False)
        else:
            inspect_screen = bool(prompt and not has_direct_markup and mode == "fullscreen")

        complexity = str(args.get("complexity") or "auto").strip().lower()
        if complexity not in VALID_COMPLEXITY_CHOICES:
            complexity = "auto"

        title = str(args.get("title") or "").strip()
        subtitle = str(args.get("subtitle") or "").strip()
        raw_monitor = str(args.get("monitor") or "").strip()
        position = str(args.get("position") or "top_right").strip().lower()
        if position not in VALID_VISUAL_POSITIONS:
            position = "top_right"
        accent_color = _normalize_shape_color(args.get("accent_color"), "theme")
        replace = _coerce_bool(args.get("replace"), default=True)

        dur_in = _coerce_float(args.get("duration_sec"))
        duration_sec = _clamp(dur_in, 0.0, MAX_OVERLAY_DURATION_SEC) if dur_in is not None else DEFAULT_DURATION_SEC

        cw_in = _coerce_float(args.get("card_width"))
        ch_in = _coerce_float(args.get("card_height"))
        card_width: int | None = None
        card_height: int | None = None
        if mode == "card":
            card_width = int(round(_clamp(cw_in if cw_in is not None else DEFAULT_CARD_WIDTH, 260.0, 960.0)))
            card_height = int(round(_clamp(ch_in if ch_in is not None else DEFAULT_CARD_HEIGHT, 140.0, 760.0)))

        model_used = ""
        grounded_via_vision = False
        monitor_index = 0
        final_html = ""

        if has_direct_markup:
            final_html = _prepare_projection_html(raw_html, raw_svg, fullscreen=(mode == "fullscreen"))
            monitor_index = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)
        else:
            if not ctx.settings_store.current.gemini_api_key.strip():
                return ToolResult.fail(
                    "Gemini API key is required for prompt-driven project_on_screen (or pass direct html/svg)."
                )

            captures: list[tuple[str, bytes]] = []
            if inspect_screen:
                captures, cap_err = await _capture_protected_screens(raw_monitor, "Scene-aware holographic projection")
                if cap_err:
                    return ToolResult.fail(cap_err)
                grounded_via_vision = True

            route = route_model_for_task(
                prompt,
                ctx.settings_store.current,
                task_kind="project",
                requested_complexity=complexity,
            )
            model_used = route.model
            log.info(
                "project_on_screen Holographic Artist [%s, mode=%s] -> %s (%s): %s",
                route.tier,
                mode,
                route.model,
                route.thinking_level,
                route.reason,
            )

            artist_prompt = _build_projection_artist_prompt(
                prompt,
                mode=mode,
                has_screenshots=bool(captures),
                accent_color=accent_color,
            )
            client = _build_routed_gemini_client(ctx, route.model, route.thinking_level)
            raw_resp = await _invoke_vision_artist(
                client,
                captures,
                artist_prompt,
                "You are J.A.R.V.I.S. Holographic Visual & Scene Projection Artist. Return strictly valid JSON with transparent SVG/HTML.",
                max_output_tokens=12288,
                response_mime_type="application/json",
            )

            extracted_html, extracted_title, parsed_mon = _extract_projection_payload(
                raw_resp,
                fullscreen=(mode == "fullscreen"),
            )
            if not extracted_html:
                return ToolResult.fail(
                    f"Holographic Artist ({model_used}) did not produce valid SVG/HTML for '{prompt[:80]}'."
                )
            final_html = extracted_html
            if not title and extracted_title:
                title = extracted_title

            if captures:
                monitor_index = await asyncio.to_thread(
                    _resolve_captured_monitor_index,
                    parsed_mon,
                    captures,
                    raw_monitor,
                )
            else:
                monitor_index = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)

        entry = await manager.show(
            {
                "kind": "project",
                "mode": mode,
                "title": title,
                "subtitle": subtitle,
                "html": final_html,
                "model_used": model_used,
                "card_width": card_width,
                "card_height": card_height,
                "interactive": (mode == "card"),
                "monitor_index": monitor_index,
                "position": position,
                "accent_color": accent_color,
                "duration_sec": duration_sec,
            },
            replace=replace,
        )

        desc_label = entry["title"] or ("Scene Projection" if mode == "fullscreen" else "Visual Card")
        mon_tag = f" on Monitor {monitor_index}" if monitor_index >= 1 else ""
        meta_parts = [f"id={entry['id']}", f"mode={mode}"]
        if model_used:
            meta_parts.append(f"model={model_used}")
        meta_str = ", ".join(meta_parts)

        return ToolResult.ok(
            f"Projected '{desc_label}'{mon_tag} ({meta_str}).",
            data={
                "overlay": entry,
                "mode": mode,
                "model_used": model_used,
                "grounded_via_vision": grounded_via_vision,
                "active_count": len(manager.active_items()),
            },
        )


class DismissVisualOverlayTool(JarvisTool):
    spec = ToolSpec(
        name="dismiss_visual_overlay",
        description=(
            "Erases active screen marker drawings and clears holographic projections immediately. "
            "Pass 'overlay_id' to clear one specific overlay, or omit it to erase everything on screen."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "overlay_id",
                "string",
                "Optional overlay ID to dismiss; omit or leave empty to clear all active drawings and projections.",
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
    return [
        DrawOnScreenTool(manager),
        AddTextBoxTool(manager),
        ProjectOnScreenTool(manager),
        DismissVisualOverlayTool(manager),
    ]
