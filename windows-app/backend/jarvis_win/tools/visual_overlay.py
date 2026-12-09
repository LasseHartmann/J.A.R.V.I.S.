"""
J.A.R.V.I.S. v6.0.0 — Drawing Studio Screen Marker, First-Class On-Screen Text Boxes,
Holographic Projection & Unified `modify_drawing` Backend.

Provides:
  - VisualOverlayManager: thread-safe / async-safe overlay state for ONLY two clean kinds
    ("draw" and "project"), stacking (max 8), 20-step undo/redo history, pin/unpin support,
    surgical `modify_shapes()`, live user whiteboard `add_user_stroke()`, monotonic TTL
    auto-dismiss timers (up to 300s), and /ws/ui broadcast.
  - Upgraded parse_draw_shapes(): normalizes up to 96 vector primitives (freehand, line, arrow,
    rect, circle, text, textbox, svg_path, callout, polygon, star, bracket/brace, badge_icon)
    in 0..1000 screen coords with 8 studio brushes (marker, highlighter, pen, neon, pencil,
    airbrush, calligraphy, eraser), semantic shape IDs, opacity, rotation, fill_gradient,
    shadow, arrow_head, and staggered delay_ms.
  - Calibration-Grid Vision Grounding + 2-Pass Visual Self-Verification ("Draw -> Inspect -> Refine").
  - DrawOnScreenTool (draw_on_screen), AddTextBoxTool (add_text_box),
    ProjectOnScreenTool (project_on_screen), DismissVisualOverlayTool (dismiss_visual_overlay),
    and ModifyDrawingTool (modify_drawing — unified screen + floating Image Canvas editor + promote_to_window).
"""

from __future__ import annotations

import asyncio
import copy
import inspect
import io
import json
import logging
import math
import re
import threading
import time
import uuid
from typing import Any, Awaitable, Callable

from PIL import Image

from ..agent.model_router import FAST_VISION_MODEL, route_model_for_task
from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .drawing_primitives import (
    BRUSH_DEFAULT_STROKE_WIDTHS,
    MAX_DRAW_POINTS,
    MAX_DRAW_SHAPES,
    VALID_ARROW_HEADS,
    VALID_BADGE_ICONS,
    VALID_BRACKET_SIDES,
    VALID_BRACKET_STYLES,
    VALID_BRUSHES,
    VALID_CALLOUT_STYLES,
    IncrementalShapeStreamExtractor,
    apply_shape_patches,
    build_post_edit_inspect_prompt,
    build_post_edit_refine_prompt,
    build_verification_prompt,
    coerce_optional_bool,
    ensure_semantic_shape_ids,
    format_active_drawing_context,
    normalize_fill_gradient,
    overlay_calibration_grid_jpeg,
    overlay_calibration_grid_pil,
    parse_verification_response,
    point_near_shape_norm,
    regular_polygon_points,
    serialize_shapes_compact_for_vision,
    should_verify_drawing,
    slugify_shape_id,
    star_polygon_points,
    summarize_shapes_brief,
)
from .telemetry import get_foreground_window_title
from .windows_vision import (
    _describe_monitors,
    capture_monitors_images_sync,
    capture_monitors_jpeg_sync,
    get_active_monitor_selector_sync,
    is_desktop_interactive,
    is_window_privacy_protected,
)

_ORIG_CAPTURE_MONITORS_JPEG_SYNC = capture_monitors_jpeg_sync

log = logging.getLogger("jarvis.visual")

VALID_OVERLAY_KINDS: tuple[str, ...] = ("draw", "project")
VALID_STREAMING_STATUSES: tuple[str, ...] = ("", "scanning", "drawing", "refining")
STREAM_COALESCE_INTERVAL_SEC = 0.045
DRAW_CAPTURE_MAX_WIDTH = 1024
DRAW_CAPTURE_JPEG_QUALITY = 74
AUTO_RESTORE_WINDOW_MS = 300_000
CLEAN_BG_CACHE_TTL_MS = 45_000
CLEAN_BG_CACHE_MAX_WIDTH = 768
CLEAN_BG_CACHE_JPEG_QUALITY = 65
VALID_PROJECT_MODES: tuple[str, ...] = ("fullscreen", "card")
VALID_COMPLEXITY_CHOICES: tuple[str, ...] = ("auto", "simple", "complex", "frontier")
VALID_MODIFY_ACTIONS: tuple[str, ...] = (
    "move",
    "scale",
    "rotate",
    "restyle",
    "delete",
    "add",
    "batch",
    "refine",
    "inspect",
    "restore",
    "undo",
    "redo",
    "pin",
    "unpin",
    "promote_to_window",
    "list_shapes",
)
_AUTO_RESTORE_EDIT_ACTIONS: frozenset[str] = frozenset(
    {"move", "scale", "rotate", "restyle", "delete", "add", "batch", "refine", "inspect", "pin"}
)
_RESCAN_PROMPT_RE = re.compile(
    r"\b(?:re-?scan|screen\s+changed|fresh\s+screenshot|new\s+screenshot|rescan|"
    r"neu\s+scannen|bildschirm\s+(?:ge[aä]ndert|neu)|aktualisier\w*)\b",
    re.IGNORECASE,
)
_REFINE_COMPLEX_RE = re.compile(
    r"\b(?:worksheet|arbeitsblatt|diagram|diagramm|flowchart|flussdiagramm|"
    r"schematic|circuit|schaltkreis|blueprint|anatomy|anatomie|mind\s*map|infographic)\b",
    re.IGNORECASE,
)
_REFINE_MINIMAL_TWEAK_RE = re.compile(
    r"\b(?:move|shift|nudge|slide|higher|lower|left|right|up|down|bigger|larger|smaller|shrink|"
    r"tilt|rotate|angle|turn|recolor|color|colour|delete|remove|erase|darker|brighter|thicker|thinner|"
    r"verschieb|schieb|h[oö]her|tiefer|links|rechts|oben|unten|gr[oö]ßer|groesser|kleiner|dreh|kipp|farbe|entfern|l[oö]sch)\b",
    re.IGNORECASE,
)
_REFINE_REDESIGN_RE = re.compile(
    r"\b(?:add|draw|sketch|give|put|place|create|replace\s+with|turn\s+.*into|change\s+.*to\s+a|"
    r"zeichne|f[uü]ge|hinzu|gib|setz|mach\s+.*zu\s+ein|ersetz)\b",
    re.IGNORECASE,
)
VALID_MODIFY_TARGETS: tuple[str, ...] = ("auto", "screen", "image_window")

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

MAX_STACKED_OVERLAYS = 8
MAX_OVERLAY_HISTORY = 20
MAX_CUSTOM_HTML_BYTES = 98_304  # 96 KB
MAX_DRAW_TARGETS = 6
MAX_TEXT_BOX_CHARS = 1200
DEFAULT_CARD_WIDTH = 480
DEFAULT_CARD_HEIGHT = 400
DEFAULT_DURATION_SEC = 30.0
DEFAULT_DRAW_DURATION_SEC = 60.0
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
_MULTI_MONITOR_PROMPT_RE = re.compile(
    r"\b(?:"
    r"all\s+monitors?|both\s+screens?|both\s+monitors?|other\s+screen|other\s+monitor|"
    r"left\s+screen|right\s+screen|left\s+monitor|right\s+monitor|"
    r"second\s+monitor|second\s+screen|2nd\s+monitor|2nd\s+screen|"
    r"alle\s+bildschirme|beide\s+bildschirme|"
    r"ander(?:er|en|em)\s+bildschirm|link(?:er|en|em)\s+bildschirm|"
    r"recht(?:er|en|em)\s+bildschirm|zweit(?:er|en|em)\s+bildschirm"
    r")\b",
    re.IGNORECASE,
)


def should_capture_all_monitors(raw_monitor: str, prompt: str) -> bool:
    """
    v6.3.0: Defaults to False (capture ONLY the active monitor at 1024px) unless `raw_monitor`
    explicitly requests 'all'/'both'/'0' OR `prompt` mentions multi-monitor keywords.
    """
    rm = str(raw_monitor or "").strip().lower()
    if rm in ("all", "both", "0"):
        return True
    if rm:
        return False
    return bool(prompt and _MULTI_MONITOR_PROMPT_RE.search(prompt))


def _normalize_streaming_status(raw: Any) -> str:
    val = str(raw or "").strip().lower()
    return val if val in VALID_STREAMING_STATUSES else ""


def _resolve_capture_selector_sync(raw_monitor: str, prompt: str) -> tuple[str, int]:
    """Resolves `(capture_selector, initial_monitor_index)` for fast active-monitor-first capture."""
    rm = str(raw_monitor or "").strip()
    if should_capture_all_monitors(rm, prompt):
        return "all", get_active_monitor_selector_sync()
    if rm:
        return rm, resolve_monitor_index_sync(rm)
    active_idx = get_active_monitor_selector_sync()
    return str(active_idx), active_idx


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


def _coerce_int(val: Any, default: int | None = None) -> int | None:
    f = _coerce_float(val)
    if f is None:
        return default
    return int(round(f))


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


def _normalize_fill_value(raw: Any) -> bool | str:
    if raw is None:
        return False
    if isinstance(raw, bool):
        return raw
    if isinstance(raw, (int, float)):
        return bool(raw)
    s = str(raw).strip()
    low = s.lower()
    if not low or low in ("false", "0", "no", "off", "none", "transparent"):
        return False
    if low in ("true", "1", "yes", "on"):
        return True
    if low in VALID_ACCENT_COLORS or _HEX_COLOR_RE.match(s):
        return s
    return False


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
    inferred_bubble_style: str | None = None
    inferred_bracket_style: str | None = None

    if raw_type == "path":
        raw_type = "svg_path" if raw.get("d") and not raw.get("points") else "freehand"
    elif raw_type in ("polyline", "stroke", "scribble", "marker"):
        if raw_type == "marker":
            inferred_brush = "marker"
        raw_type = "freehand"
    elif raw_type in ("pen", "highlighter", "pencil", "airbrush", "calligraphy", "eraser"):
        inferred_brush = raw_type
        raw_type = "freehand"
    elif raw_type in ("box", "rectangle", "rounded_rect"):
        raw_type = "rect"
    elif raw_type in ("ellipse", "oval"):
        raw_type = "circle"
    elif raw_type == "label":
        raw_type = "text"
    elif raw_type in ("textbox", "text_box", "note", "callout_box", "sticky_note", "sticky"):
        if raw_type in ("sticky", "sticky_note"):
            inferred_box_style = "sticky"
        raw_type = "textbox"
    elif raw_type in ("speech_bubble", "thought_bubble"):
        inferred_bubble_style = "thought" if raw_type == "thought_bubble" else "speech"
        raw_type = "callout"
    elif raw_type == "brace":
        inferred_bracket_style = "curly"
        raw_type = "bracket"
    elif raw_type in ("badge", "stamp"):
        raw_type = "badge_icon"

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

    fill = _normalize_fill_value(raw.get("fill"))
    dashed = _coerce_bool(raw.get("dashed"), False)
    label = str(raw.get("label") or "").strip()[:120]
    explicit_id = str(raw.get("id") or "").strip()[:64]
    explicit_group = str(raw.get("group") or "").strip()[:48]

    opacity_in = _coerce_float(raw.get("opacity"))
    opacity_val = round(_clamp(opacity_in, 0.05, 1.0), 3) if opacity_in is not None else None
    rotation_in = _coerce_float(raw.get("rotation"))
    rotation_val = round(rotation_in % 360.0, 2) if rotation_in is not None else None
    fill_gradient = normalize_fill_gradient(raw.get("fill_gradient"))
    shadow_val = _coerce_bool(raw.get("shadow"), False) if raw.get("shadow") is not None else None

    target = str(raw.get("target") or "").strip()[:160]
    from_target = str(raw.get("from_target") or "").strip()[:160]
    to_target = str(raw.get("to_target") or "").strip()[:160]

    def _finalize(shape: dict[str, Any]) -> dict[str, Any]:
        if explicit_id:
            shape["id"] = explicit_id
        if explicit_group:
            shape["group"] = slugify_shape_id(explicit_group, explicit_group)
        shape["brush"] = brush
        shape["delay_ms"] = delay_ms
        if opacity_val is not None:
            shape["opacity"] = opacity_val
        if rotation_val is not None:
            shape["rotation"] = rotation_val
        if fill_gradient is not None:
            shape["fill_gradient"] = fill_gradient
        if shadow_val is not None:
            shape["shadow"] = shadow_val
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
            ah = str(raw.get("arrow_head") or "single").strip().lower()
            out["arrow_head"] = ah if ah in VALID_ARROW_HEADS else "single"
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

    if raw_type in ("polygon", "star"):
        raw_pts = raw.get("points")
        pts: list[list[float]] = []
        if isinstance(raw_pts, list):
            for p in raw_pts[:MAX_DRAW_POINTS]:
                parsed = _parse_point(p)
                if parsed is not None:
                    pts.append(parsed)
        x_in = _coerce_float(raw.get("x") if raw.get("x") is not None else raw.get("cx"))
        y_in = _coerce_float(raw.get("y") if raw.get("y") is not None else raw.get("cy"))
        rad_in = _coerce_float(raw.get("radius") if raw.get("radius") is not None else raw.get("r"))
        inner_in = _coerce_float(raw.get("inner_radius"))
        sides = _coerce_int(raw.get("sides"), 5 if raw_type == "star" else 6) or (5 if raw_type == "star" else 6)
        sides = max(3, min(32, sides))

        if len(pts) < 3 and x_in is not None and y_in is not None:
            cx = round(_clamp(x_in, 0.0, 1000.0), 2)
            cy = round(_clamp(y_in, 0.0, 1000.0), 2)
            rad = round(_clamp(rad_in if rad_in is not None else 65.0, 6.0, 480.0), 2)
            if raw_type == "star":
                pts = star_polygon_points(cx, cy, rad, inner_in, sides=sides)
            else:
                pts = regular_polygon_points(cx, cy, rad, sides=sides)
            out_poly: dict[str, Any] = {
                "type": raw_type,
                "x": cx,
                "y": cy,
                "radius": rad,
                "sides": sides,
                "points": pts,
                "color": color,
                "stroke_width": stroke_width,
                "fill": fill,
                "dashed": dashed,
                "label": label,
            }
            if raw_type == "star" and inner_in is not None:
                out_poly["inner_radius"] = round(_clamp(inner_in, 3.0, rad * 0.95), 2)
            return _finalize(out_poly)

        if len(pts) >= 3:
            cx = round(sum(p[0] for p in pts) / len(pts), 2)
            cy = round(sum(p[1] for p in pts) / len(pts), 2)
            return _finalize(
                {
                    "type": raw_type,
                    "x": cx,
                    "y": cy,
                    "sides": len(pts) // 2 if raw_type == "star" else len(pts),
                    "points": pts,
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
                    "type": raw_type,
                    "sides": sides,
                    "color": color,
                    "stroke_width": stroke_width,
                    "fill": fill,
                    "dashed": dashed,
                    "label": label,
                }
            )
        return None

    if raw_type == "callout":
        text_val = _clean_multiline_text(
            raw.get("text") if raw.get("text") not in (None, "") else raw.get("label"),
            600,
        )
        if not text_val and not target:
            return None
        bstyle = str(raw.get("bubble_style") or inferred_bubble_style or "speech").strip().lower()
        if bstyle not in VALID_CALLOUT_STYLES:
            bstyle = "speech"
        size_in = _coerce_float(raw.get("size") if raw.get("size") is not None else raw.get("font_size"))
        size_val = round(_clamp(size_in if size_in is not None else 15.0, 10.0, 48.0), 1)
        tail_pt = _parse_point(raw.get("tail"))
        x_in = _coerce_float(raw.get("x"))
        y_in = _coerce_float(raw.get("y"))
        w_in = _coerce_float(raw.get("width") if raw.get("width") is not None else raw.get("w"))
        h_in = _coerce_float(raw.get("height") if raw.get("height") is not None else raw.get("h"))

        out_co: dict[str, Any] = {
            "type": "callout",
            "text": text_val or target[:120],
            "bubble_style": bstyle,
            "size": size_val,
            "color": color,
            "stroke_width": stroke_width,
            "fill": fill,
            "label": label,
        }
        if tail_pt is not None:
            out_co["tail"] = tail_pt
        if x_in is not None and y_in is not None:
            out_co["x"] = round(_clamp(x_in, 0.0, 960.0), 2)
            out_co["y"] = round(_clamp(y_in, 0.0, 960.0), 2)
            out_co["width"] = round(_clamp(w_in if w_in is not None else 240.0, 70.0, 920.0), 2)
            out_co["height"] = round(_clamp(h_in if h_in is not None else 96.0, 44.0, 820.0), 2)
            return _finalize(out_co)
        if target:
            out_co["width"] = round(_clamp(w_in if w_in is not None else 240.0, 70.0, 920.0), 2)
            out_co["height"] = round(_clamp(h_in if h_in is not None else 96.0, 44.0, 820.0), 2)
            return _finalize(out_co)
        return None

    if raw_type == "bracket":
        pt_from = _parse_point(raw.get("from") if raw.get("from") is not None else raw.get("start"))
        pt_to = _parse_point(raw.get("to") if raw.get("to") is not None else raw.get("end"))
        if pt_from is None and not (from_target or target):
            return None
        if pt_to is None and not (to_target or target):
            return None
        bstyle = str(raw.get("style") or inferred_bracket_style or "curly").strip().lower()
        if bstyle not in VALID_BRACKET_STYLES:
            bstyle = "curly"
        bside = str(raw.get("side") or "left").strip().lower()
        if bside not in VALID_BRACKET_SIDES:
            bside = "left"
        out_br: dict[str, Any] = {
            "type": "bracket",
            "style": bstyle,
            "side": bside,
            "color": color,
            "stroke_width": stroke_width,
            "dashed": dashed,
            "label": label,
        }
        if pt_from is not None:
            out_br["from"] = pt_from
        if pt_to is not None:
            out_br["to"] = pt_to
        return _finalize(out_br)

    if raw_type == "badge_icon":
        icon_val = str(raw.get("icon") or "check").strip().lower()
        if icon_val not in VALID_BADGE_ICONS:
            icon_val = "check"
        size_in = _coerce_float(raw.get("size"))
        size_val = round(_clamp(size_in if size_in is not None else 28.0, 12.0, 96.0), 1)
        x_in = _coerce_float(raw.get("x") if raw.get("x") is not None else raw.get("cx"))
        y_in = _coerce_float(raw.get("y") if raw.get("y") is not None else raw.get("cy"))
        out_bi: dict[str, Any] = {
            "type": "badge_icon",
            "icon": icon_val,
            "size": size_val,
            "color": color,
            "label": label,
        }
        if x_in is not None and y_in is not None:
            out_bi["x"] = round(_clamp(x_in, 0.0, 1000.0), 2)
            out_bi["y"] = round(_clamp(y_in, 0.0, 1000.0), 2)
            return _finalize(out_bi)
        if target:
            return _finalize(out_bi)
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
    Tolerantly parses `shapes_json` into up to 96 normalized 0..1000 screen drawing primitives.
    Accepts JSON arrays, `{"shapes": [...]}` wrappers, single shape dicts, Python lists, or markdown-fenced JSON.
    Attaches deterministic semantic `id`, `brush`, brush-aware default `stroke_width`, and staggered `delay_ms`.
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
    return ensure_semantic_shape_ids(normalized)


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
    markdown-fenced JSON, or truncated JSON array) into up to 96 normalized `"textbox"` shapes.
    Preserves internal `\\n` newlines up to 1200 chars and attaches semantic IDs.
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
    return ensure_semantic_shape_ids(normalized)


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
        self._bg_refine_tasks: dict[str, asyncio.Task[Any]] = {}
        self._undo_stack: list[list[dict[str, Any]]] = []
        self._redo_stack: list[list[dict[str, Any]]] = []
        self._last_archived_draw_overlay: dict[str, Any] | None = None
        self._last_archived_at_ms: int = 0
        self._last_archived_draw_at_ms: int = 0
        self._cached_clean_bg_jpeg: bytes | None = None
        self._cached_clean_bg_at_ms: int = 0
        self._cached_clean_bg_fg_title: str = ""
        self._cached_clean_bg_monitor_index: int = 0

    @property
    def has_archived_drawing(self) -> bool:
        with self._lock:
            return self._last_archived_draw_overlay is not None

    @property
    def last_archived_at_ms(self) -> int:
        with self._lock:
            return self._last_archived_at_ms

    def has_active_drawing(self) -> bool:
        with self._lock:
            self._prune_expired_locked()
            return any(ov.get("kind") == "draw" and bool(ov.get("shapes")) for ov in self._overlays)

    def has_recent_archived_drawing(self, window_ms: int = AUTO_RESTORE_WINDOW_MS) -> bool:
        with self._lock:
            self._prune_expired_locked()
            if self._last_archived_draw_overlay is None:
                return False
            arch_ts = int(self._last_archived_draw_at_ms or self._last_archived_at_ms or 0)
            if arch_ts <= 0:
                return False
            return (int(time.time() * 1000) - arch_ts) <= int(window_ms)

    async def ensure_active_or_auto_restore(
        self,
        overlay_id: str | None = None,
        *,
        window_ms: int = AUTO_RESTORE_WINDOW_MS,
    ) -> tuple[dict[str, Any] | None, bool]:
        """Returns `(active_draw_overlay, was_auto_restored)`, silently restoring `<5m` archived drawings."""
        ov = self.get_latest_draw_overlay(overlay_id)
        if ov is not None:
            return ov, False
        if not self.has_recent_archived_drawing(window_ms=window_ms):
            return None, False
        with self._lock:
            arch = self._last_archived_draw_overlay
            if overlay_id and arch is not None and str(arch.get("id") or "") != str(overlay_id).strip():
                return None, False
        restored = await self.restore_last_drawing()
        if restored is not None:
            return restored, True
        return None, False

    def set_cached_clean_bg(
        self,
        image_or_jpeg: bytes | Image.Image,
        *,
        fg_window_title: str = "",
        monitor_index: int = 0,
        captured_at_ms: int | None = None,
    ) -> None:
        """Caches one lightweight 768px @ 65% clean background JPEG for fast zero-flicker refine."""
        jpg_bytes: bytes | None = None
        try:
            if isinstance(image_or_jpeg, Image.Image):
                img = image_or_jpeg.convert("RGB")
            else:
                img = Image.open(io.BytesIO(image_or_jpeg)).convert("RGB")
            if img.width > CLEAN_BG_CACHE_MAX_WIDTH:
                ratio = CLEAN_BG_CACHE_MAX_WIDTH / float(img.width)
                img = img.resize(
                    (CLEAN_BG_CACHE_MAX_WIDTH, max(1, int(round(img.height * ratio)))),
                    Image.Resampling.LANCZOS,
                )
            jpg_bytes = _encode_pil_jpeg_sync(img, quality=CLEAN_BG_CACHE_JPEG_QUALITY)
        except Exception:
            if isinstance(image_or_jpeg, (bytes, bytearray)):
                jpg_bytes = bytes(image_or_jpeg)
        if not jpg_bytes:
            return
        ts = int(captured_at_ms if captured_at_ms is not None else time.time() * 1000)
        with self._lock:
            self._cached_clean_bg_jpeg = jpg_bytes
            self._cached_clean_bg_at_ms = ts
            self._cached_clean_bg_fg_title = str(fg_window_title or "").strip()
            self._cached_clean_bg_monitor_index = max(0, int(monitor_index or 0))

    def get_cached_clean_bg(
        self,
        *,
        fg_window_title: str = "",
        monitor_index: int = 0,
        ttl_ms: int = CLEAN_BG_CACHE_TTL_MS,
    ) -> bytes | None:
        """Returns cached clean background JPEG if fresh (<= ttl_ms) and foreground window/monitor match."""
        now_ms = int(time.time() * 1000)
        with self._lock:
            if self._cached_clean_bg_jpeg is None:
                return None
            if (now_ms - self._cached_clean_bg_at_ms) > int(ttl_ms):
                self._clear_cached_clean_bg_locked()
                return None
            if (
                monitor_index >= 1
                and self._cached_clean_bg_monitor_index >= 1
                and int(monitor_index) != self._cached_clean_bg_monitor_index
            ):
                return None
            cur_fg = str(fg_window_title or "").strip().lower()
            cached_fg = self._cached_clean_bg_fg_title.strip().lower()
            if cur_fg and cached_fg and cur_fg != cached_fg:
                return None
            return self._cached_clean_bg_jpeg

    def _clear_cached_clean_bg_locked(self) -> None:
        self._cached_clean_bg_jpeg = None
        self._cached_clean_bg_at_ms = 0
        self._cached_clean_bg_fg_title = ""
        self._cached_clean_bg_monitor_index = 0

    def clear_cached_clean_bg(self) -> None:
        with self._lock:
            self._clear_cached_clean_bg_locked()

    def active_drawing_prompt_summary(self, canvas_manager: Any = None) -> str:
        """
        Builds a compact `## Active Drawing Surface` block ONLY when a drawing is active
        or archived within `AUTO_RESTORE_WINDOW_MS` (5 min). Returns "" when idle (0 idle tokens).
        """
        ov = self.get_latest_draw_overlay(None)
        if ov is not None and (ov.get("shapes") or []):
            return format_active_drawing_context(
                str(ov.get("id") or "draw"),
                str(ov.get("title") or ""),
                list(ov.get("shapes") or []),
                pinned=bool(ov.get("pinned")),
                archived_seconds_ago=None,
                surface="screen",
            )
        if canvas_manager is not None:
            try:
                sess = canvas_manager.get_session(None)
            except Exception:
                sess = None
            if sess is not None and getattr(sess, "vector_layers", None):
                bounds = getattr(sess, "bounds", {}) or {}
                return format_active_drawing_context(
                    str(sess.window_id),
                    str(getattr(sess, "title", "") or ""),
                    list(sess.vector_layers),
                    pinned=bool(bounds.get("pinned")),
                    archived_seconds_ago=None,
                    surface="image_window",
                )
        with self._lock:
            self._prune_expired_locked()
            arch = self._last_archived_draw_overlay
            arch_ts = int(self._last_archived_draw_at_ms or self._last_archived_at_ms or 0)
            if arch is not None and arch_ts > 0 and (arch.get("shapes") or []):
                age_ms = int(time.time() * 1000) - arch_ts
                if age_ms <= AUTO_RESTORE_WINDOW_MS:
                    return format_active_drawing_context(
                        str(arch.get("id") or "draw"),
                        str(arch.get("title") or ""),
                        list(arch.get("shapes") or []),
                        pinned=False,
                        archived_seconds_ago=max(0, int(age_ms // 1000)),
                        surface="screen",
                    )
        return ""

    def _archive_draw_overlays_locked(self, overlays: list[dict[str, Any]]) -> None:
        for ov in reversed(overlays):
            if ov.get("kind") == "draw" and (ov.get("shapes") or []):
                self._last_archived_draw_overlay = copy.deepcopy(ov)
                now_ms = int(time.time() * 1000)
                self._last_archived_at_ms = now_ms
                self._last_archived_draw_at_ms = now_ms
                return

    @property
    def can_undo(self) -> bool:
        with self._lock:
            return len(self._undo_stack) > 0

    @property
    def can_redo(self) -> bool:
        with self._lock:
            return len(self._redo_stack) > 0

    def _push_history_locked(self) -> None:
        self._undo_stack.append(copy.deepcopy(self._overlays))
        if len(self._undo_stack) > MAX_OVERLAY_HISTORY:
            self._undo_stack.pop(0)
        self._redo_stack.clear()

    def _cancel_timer_locked(self, overlay_id: str) -> None:
        task = self._timers.pop(overlay_id, None)
        if task is not None and not task.done():
            try:
                task.cancel()
            except Exception:
                pass

    def _cancel_bg_refine_locked(self, overlay_id: str | None = None) -> None:
        if overlay_id is not None:
            task = self._bg_refine_tasks.pop(overlay_id, None)
            if task is not None and not task.done():
                try:
                    task.cancel()
                except Exception:
                    pass
            return
        for oid in list(self._bg_refine_tasks.keys()):
            task = self._bg_refine_tasks.pop(oid, None)
            if task is not None and not task.done():
                try:
                    task.cancel()
                except Exception:
                    pass

    def register_bg_refine_task(self, overlay_id: str, task: asyncio.Task[Any]) -> None:
        """Registers a non-blocking background Pass-2 refine task, cancelling any prior task for `overlay_id`."""
        with self._lock:
            self._cancel_bg_refine_locked(overlay_id)
            self._bg_refine_tasks[overlay_id] = task

        def _cleanup(done_task: asyncio.Task[Any]) -> None:
            with self._lock:
                if self._bg_refine_tasks.get(overlay_id) is done_task:
                    self._bg_refine_tasks.pop(overlay_id, None)
            try:
                if not done_task.cancelled():
                    exc = done_task.exception()
                    if exc is not None:
                        log.debug("Background overlay refine task error for %s: %s", overlay_id, exc)
            except Exception:
                pass

        task.add_done_callback(_cleanup)

    async def wait_for_bg_refine(self, overlay_id: str | None = None, timeout: float = 5.0) -> None:
        """Awaits any active background Pass-2 refine task(s) cleanly (used in tests and graceful drains)."""
        with self._lock:
            if overlay_id is not None:
                t = self._bg_refine_tasks.get(overlay_id)
                tasks = [t] if t is not None else []
            else:
                tasks = list(self._bg_refine_tasks.values())
        if not tasks:
            return
        done, _ = await asyncio.wait(tasks, timeout=timeout)
        for t in done:
            try:
                if not t.cancelled():
                    t.exception()
            except Exception:
                pass

    def _arm_timer_locked(self, overlay_id: str, dur_sec: float) -> None:
        self._cancel_timer_locked(overlay_id)
        if dur_sec > 0.0:
            self._expires_mono[overlay_id] = time.monotonic() + dur_sec
            try:
                loop = asyncio.get_running_loop()
                self._timers[overlay_id] = loop.create_task(self._expiry_worker(overlay_id, dur_sec))
            except RuntimeError:
                pass
        else:
            self._expires_mono.pop(overlay_id, None)

    def _prune_expired_locked(self) -> bool:
        now_mono = time.monotonic()
        kept: list[dict[str, Any]] = []
        expired_items: list[dict[str, Any]] = []
        removed_any = False
        for ov in self._overlays:
            oid = ov["id"]
            exp = self._expires_mono.get(oid)
            if exp is not None and now_mono >= exp:
                self._expires_mono.pop(oid, None)
                self._cancel_timer_locked(oid)
                self._cancel_bg_refine_locked(oid)
                expired_items.append(ov)
                removed_any = True
            else:
                kept.append(ov)
        if expired_items:
            self._archive_draw_overlays_locked(expired_items)
        if removed_any:
            self._overlays = kept
            if not any(ov.get("kind") == "draw" for ov in self._overlays):
                self._clear_cached_clean_bg_locked()
        return removed_any

    def _snapshot_locked(self) -> list[dict[str, Any]]:
        self._prune_expired_locked()
        can_u = len(self._undo_stack) > 0
        can_r = len(self._redo_stack) > 0
        out: list[dict[str, Any]] = []
        for ov in self._overlays:
            c = copy.deepcopy(ov)
            c["can_undo"] = can_u
            c["can_redo"] = can_r
            out.append(c)
        return out

    def active_items(self) -> list[dict[str, Any]]:
        """Prunes expired items and returns a copy of all currently active overlays."""
        with self._lock:
            return self._snapshot_locked()

    def get_latest_draw_overlay(self, overlay_id: str | None = None) -> dict[str, Any] | None:
        with self._lock:
            self._prune_expired_locked()
            oid = str(overlay_id or "").strip()
            if oid:
                for ov in self._overlays:
                    if ov["id"] == oid and ov.get("kind") == "draw":
                        return copy.deepcopy(ov)
                return None
            for ov in reversed(self._overlays):
                if ov.get("kind") == "draw":
                    return copy.deepcopy(ov)
            return None

    async def _broadcast(self, items: list[dict[str, Any]]) -> None:
        if self._emit_ui is None:
            return
        with self._lock:
            can_u = len(self._undo_stack) > 0
            can_r = len(self._redo_stack) > 0
        try:
            await self._emit_ui(
                {
                    "type": "visual_overlay",
                    "items": items,
                    "can_undo": can_u,
                    "can_redo": can_r,
                }
            )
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
            self._cancel_bg_refine_locked(overlay_id)
            before = len(self._overlays)
            expired_target = [ov for ov in self._overlays if ov["id"] == overlay_id]
            if expired_target:
                self._archive_draw_overlays_locked(expired_target)
            self._overlays = [ov for ov in self._overlays if ov["id"] != overlay_id]
            self._expires_mono.pop(overlay_id, None)
            if not any(ov.get("kind") == "draw" for ov in self._overlays):
                self._clear_cached_clean_bg_locked()
            pruned_others = self._prune_expired_locked()
            removed = (len(self._overlays) != before) or pruned_others
            snapshot = self._snapshot_locked()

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

        pinned_flag = _coerce_bool(spec.get("pinned"), False)
        raw_dur = spec.get("duration_sec")
        if pinned_flag:
            dur_sec = 0.0
        elif raw_dur is not None:
            dur_sec = _clamp(float(raw_dur), 0.0, MAX_OVERLAY_DURATION_SEC)
        else:
            dur_sec = DEFAULT_DRAW_DURATION_SEC if raw_kind == "draw" else DEFAULT_DURATION_SEC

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
            "pinned": dur_sec == 0.0,
            "streaming_status": _normalize_streaming_status(spec.get("streaming_status")),
            "created_at_ms": now_ms,
            "expires_at_ms": expires_at_ms,
            "duration_sec": round(dur_sec, 3),
        }
        return entry, expires_mono

    async def start_streaming_overlay(
        self,
        spec: dict[str, Any],
        *,
        replace: bool = False,
    ) -> dict[str, Any]:
        """
        v6.3.0: Immediately shows a lightweight streaming placeholder overlay (`streaming_status='scanning'`,
        `shapes=[]`) at t=0 on the target monitor so the user gets instant visual feedback while Vision streams.
        """
        stream_spec = dict(spec)
        stream_spec.setdefault("kind", "draw")
        stream_spec["shapes"] = []
        stream_spec["streaming_status"] = _normalize_streaming_status(spec.get("streaming_status") or "scanning") or "scanning"
        # Defer TTL countdown until stream completes so slow generations never expire mid-stream
        stream_spec["duration_sec"] = 0.0
        entry, _ = self._normalize_spec(stream_spec)
        entry["pinned"] = _coerce_bool(spec.get("pinned"), False)
        oid = entry["id"]

        with self._lock:
            self._prune_expired_locked()
            self._push_history_locked()
            if replace:
                self._archive_draw_overlays_locked(self._overlays)
                for old_id in list(self._timers.keys()):
                    self._cancel_timer_locked(old_id)
                self._cancel_bg_refine_locked(None)
                self._overlays.clear()
                self._expires_mono.clear()
            else:
                self._overlays = [ov for ov in self._overlays if ov["id"] != oid]
                self._cancel_timer_locked(oid)
                self._cancel_bg_refine_locked(oid)
                self._expires_mono.pop(oid, None)

            self._overlays.append(entry)
            while len(self._overlays) > self._max_overlays:
                dropped = self._overlays.pop(0)
                self._archive_draw_overlays_locked([dropped])
                self._expires_mono.pop(dropped["id"], None)
                self._cancel_timer_locked(dropped["id"])
                self._cancel_bg_refine_locked(dropped["id"])

            snapshot = self._snapshot_locked()
            ret = next((s for s in snapshot if s["id"] == oid), copy.deepcopy(entry))

        await self._broadcast(snapshot)
        return ret

    async def append_streamed_shapes(
        self,
        overlay_id: str,
        new_shapes: list[dict[str, Any]],
        *,
        title: str | None = None,
        monitor_index: int | None = None,
        streaming_status: str = "drawing",
        model_used: str | None = None,
    ) -> dict[str, Any] | None:
        """Appends live-streamed shapes in place onto an active streaming overlay without duplicating undo entries."""
        oid = str(overlay_id or "").strip()
        if not oid:
            return None

        with self._lock:
            target = next((ov for ov in self._overlays if ov["id"] == oid and ov.get("kind") == "draw"), None)
            if target is None:
                return None

            existing_shapes = list(target.get("shapes") or [])
            existing_ids = {str(s.get("id") or "") for s in existing_shapes if s.get("id")}
            if new_shapes:
                assigned = ensure_semantic_shape_ids(new_shapes, existing_ids=existing_ids)
                for sh in assigned:
                    if len(existing_shapes) >= MAX_DRAW_SHAPES:
                        break
                    existing_shapes.append(sh)
                target["shapes"] = existing_shapes
            if title is not None and str(title).strip():
                target["title"] = str(title).strip()
            if monitor_index is not None and int(monitor_index) >= 1:
                target["monitor_index"] = int(monitor_index)
            if model_used is not None and str(model_used).strip():
                target["model_used"] = str(model_used).strip()
            target["streaming_status"] = _normalize_streaming_status(streaming_status)
            snapshot = self._snapshot_locked()
            ret = next((s for s in snapshot if s["id"] == oid), copy.deepcopy(target))

        await self._broadcast(snapshot)
        return ret

    async def finish_streaming_overlay(
        self,
        overlay_id: str,
        *,
        final_shapes: list[dict[str, Any]] | None = None,
        title: str | None = None,
        monitor_index: int | None = None,
        model_used: str | None = None,
        streaming_status: str = "",
        duration_sec: float | None = None,
        pinned: bool | None = None,
    ) -> dict[str, Any] | None:
        """Finalizes a streaming overlay (or applies background Pass-2 refinement patches in place) and arms TTL."""
        oid = str(overlay_id or "").strip()
        if not oid:
            return None

        with self._lock:
            target = next((ov for ov in self._overlays if ov["id"] == oid and ov.get("kind") == "draw"), None)
            if target is None:
                return None

            if final_shapes is not None:
                target["shapes"] = ensure_semantic_shape_ids(final_shapes)[:MAX_DRAW_SHAPES]
            if title is not None and str(title).strip():
                target["title"] = str(title).strip()
            if monitor_index is not None and int(monitor_index) >= 1:
                target["monitor_index"] = int(monitor_index)
            if model_used is not None and str(model_used).strip():
                target["model_used"] = str(model_used).strip()
            target["streaming_status"] = _normalize_streaming_status(streaming_status)

            if duration_sec is not None or pinned is not None:
                now_ms = int(time.time() * 1000)
                is_pinned = bool(pinned) if pinned is not None else (float(duration_sec or 0.0) == 0.0)
                dur = 0.0 if is_pinned else _clamp(float(duration_sec if duration_sec is not None else DEFAULT_DRAW_DURATION_SEC), 0.0, MAX_OVERLAY_DURATION_SEC)
                target["pinned"] = (dur == 0.0)
                target["duration_sec"] = round(dur, 3)
                target["expires_at_ms"] = int(now_ms + round(dur * 1000)) if dur > 0.0 else None
                self._arm_timer_locked(oid, dur)

            snapshot = self._snapshot_locked()
            ret = next((s for s in snapshot if s["id"] == oid), copy.deepcopy(target))

        await self._broadcast(snapshot)
        return ret

    async def cancel_streaming_overlay(self, overlay_id: str) -> None:
        """Removes an empty failed streaming placeholder cleanly without polluting archived drawings."""
        oid = str(overlay_id or "").strip()
        if not oid:
            return
        with self._lock:
            self._cancel_timer_locked(oid)
            self._cancel_bg_refine_locked(oid)
            self._expires_mono.pop(oid, None)
            before = len(self._overlays)
            self._overlays = [ov for ov in self._overlays if ov["id"] != oid]
            if len(self._overlays) == before:
                return
            snapshot = self._snapshot_locked()
        await self._broadcast(snapshot)

    async def show(self, spec: dict[str, Any], replace: bool = True) -> dict[str, Any]:
        """Stores/updates an overlay, pushes undo snapshot, arms its async TTL timer, and broadcasts."""
        entry, expires_mono = self._normalize_spec(spec)
        oid = entry["id"]
        dur_sec = float(entry["duration_sec"])

        with self._lock:
            self._prune_expired_locked()
            self._push_history_locked()
            if replace:
                self._archive_draw_overlays_locked(self._overlays)
                for old_id in list(self._timers.keys()):
                    self._cancel_timer_locked(old_id)
                self._cancel_bg_refine_locked(None)
                self._overlays.clear()
                self._expires_mono.clear()
            else:
                replaced_same = [ov for ov in self._overlays if ov["id"] == oid]
                if replaced_same:
                    self._archive_draw_overlays_locked(replaced_same)
                self._overlays = [ov for ov in self._overlays if ov["id"] != oid]
                self._cancel_timer_locked(oid)
                self._cancel_bg_refine_locked(oid)
                self._expires_mono.pop(oid, None)

            self._overlays.append(entry)
            if expires_mono is not None:
                self._expires_mono[oid] = expires_mono

            while len(self._overlays) > self._max_overlays:
                dropped = self._overlays.pop(0)
                self._archive_draw_overlays_locked([dropped])
                self._expires_mono.pop(dropped["id"], None)
                self._cancel_timer_locked(dropped["id"])
                self._cancel_bg_refine_locked(dropped["id"])

            if dur_sec > 0.0:
                self._arm_timer_locked(oid, dur_sec)

            snapshot = self._snapshot_locked()
            ret = next((s for s in snapshot if s["id"] == oid), dict(entry))

        await self._broadcast(snapshot)
        return ret

    async def set_pinned(
        self,
        overlay_id: str | None = None,
        pinned: bool | None = None,
    ) -> tuple[dict[str, Any] | None, list[dict[str, Any]], str | None]:
        """Pins (duration_sec=0) or unpins (duration_sec=60s) an active overlay (toggles if pinned is None)."""
        with self._lock:
            self._prune_expired_locked()
            target: dict[str, Any] | None = None
            oid = str(overlay_id or "").strip()
            if oid:
                target = next((ov for ov in self._overlays if ov["id"] == oid), None)
            elif self._overlays:
                target = next((ov for ov in reversed(self._overlays) if ov.get("kind") == "draw"), self._overlays[-1])
            if target is None:
                return None, self._snapshot_locked(), "No active overlay found to pin/unpin."

            self._push_history_locked()
            next_pin = (not bool(target.get("pinned", target.get("duration_sec") == 0.0))) if pinned is None else bool(pinned)
            now_ms = int(time.time() * 1000)
            target["pinned"] = next_pin
            if next_pin:
                target["duration_sec"] = 0.0
                target["expires_at_ms"] = None
                self._arm_timer_locked(target["id"], 0.0)
            else:
                dur = DEFAULT_DRAW_DURATION_SEC if target.get("kind") == "draw" else DEFAULT_DURATION_SEC
                target["duration_sec"] = round(dur, 3)
                target["expires_at_ms"] = int(now_ms + round(dur * 1000))
                self._arm_timer_locked(target["id"], dur)

            tid = target["id"]
            snapshot = self._snapshot_locked()
            updated_entry = next((s for s in snapshot if s["id"] == tid), copy.deepcopy(target))

        await self._broadcast(snapshot)
        return updated_entry, snapshot, None

    async def modify_shapes(
        self,
        overlay_id: str | None,
        patches: list[dict[str, Any]],
        *,
        default_brush: str = "marker",
    ) -> tuple[dict[str, Any] | None, list[str], str | None]:
        """Applies surgical patches (`move`, `restyle`, `delete`, `add`, `replace_all`) to an active draw overlay."""
        with self._lock:
            self._prune_expired_locked()
            target: dict[str, Any] | None = None
            oid = str(overlay_id or "").strip()
            if oid:
                target = next((ov for ov in self._overlays if ov["id"] == oid and ov.get("kind") == "draw"), None)
            else:
                target = next((ov for ov in reversed(self._overlays) if ov.get("kind") == "draw"), None)
            if target is None:
                return None, [], "No active screen drawing overlay found."

            cur_shapes = copy.deepcopy(target.get("shapes") or [])
            updated_shapes, applied = apply_shape_patches(
                cur_shapes,
                patches,
                normalize_fn=lambda item, idx: _normalize_single_shape(
                    item,
                    default_brush=default_brush,
                    stagger_index=idx,
                ),
                default_brush=default_brush,
            )
            if not applied:
                return None, [], "No matching shapes were modified on the screen overlay."

            self._push_history_locked()
            target["shapes"] = updated_shapes
            tid = target["id"]
            if not target.get("pinned") and float(target.get("duration_sec") or 0.0) > 0.0:
                refreshed_dur = max(float(target.get("duration_sec") or DEFAULT_DRAW_DURATION_SEC), DEFAULT_DRAW_DURATION_SEC)
                now_ms = int(time.time() * 1000)
                target["duration_sec"] = round(refreshed_dur, 3)
                target["expires_at_ms"] = int(now_ms + round(refreshed_dur * 1000))
                self._arm_timer_locked(tid, refreshed_dur)
            snapshot = self._snapshot_locked()
            updated_entry = next((s for s in snapshot if s["id"] == tid), copy.deepcopy(target))

        await self._broadcast(snapshot)
        return updated_entry, applied, None

    async def add_user_stroke(
        self,
        points: list[Any],
        *,
        color: str = "amber",
        stroke_width: float = 7.0,
        brush: str = "marker",
        opacity: float = 1.0,
        monitor_index: int = 0,
        overlay_id: str | None = None,
    ) -> tuple[dict[str, Any] | None, str | None]:
        """Commits an interactive user whiteboard stroke onto the live screen drawing overlay."""
        if not isinstance(points, list) or len(points) < 2:
            return None, "Screen stroke requires at least 2 points."
        norm_brush = _normalize_brush(brush, fallback="marker")

        with self._lock:
            self._prune_expired_locked()
            if norm_brush == "eraser":
                probe_pts = [p for p in (_parse_point(pt) for pt in points) if p is not None]
                erase_r = max(18.0, float(stroke_width) * 1.4)
                changed = False
                self._push_history_locked()
                for ov in self._overlays:
                    if ov.get("kind") != "draw":
                        continue
                    before = ov.get("shapes") or []
                    kept = [
                        sh
                        for sh in before
                        if not any(point_near_shape_norm(sh, px, py, radius=erase_r) for px, py in probe_pts)
                    ]
                    if len(kept) != len(before):
                        ov["shapes"] = kept
                        changed = True
                if not changed:
                    self._undo_stack.pop()
                    return None, "Eraser did not touch any active screen shapes."
                snapshot = self._snapshot_locked()
                ret_entry = next((s for s in reversed(snapshot) if s.get("kind") == "draw"), None)
            else:
                norm_shape = _normalize_single_shape(
                    {
                        "type": "freehand",
                        "points": points[:MAX_DRAW_POINTS],
                        "color": color,
                        "stroke_width": stroke_width,
                        "brush": norm_brush,
                        "opacity": opacity,
                        "smooth": True,
                        "delay_ms": 0,
                    },
                    default_brush=norm_brush,
                    stagger_index=0,
                )
                if norm_shape is None:
                    return None, "Invalid stroke points."

                self._push_history_locked()
                oid = str(overlay_id or "").strip()
                target = (
                    next((ov for ov in self._overlays if ov["id"] == oid and ov.get("kind") == "draw"), None)
                    if oid
                    else next((ov for ov in reversed(self._overlays) if ov.get("kind") == "draw"), None)
                )
                if target is None:
                    entry, _ = self._normalize_spec(
                        {
                            "kind": "draw",
                            "brush": norm_brush,
                            "title": "Screen Whiteboard",
                            "shapes": [norm_shape],
                            "monitor_index": monitor_index,
                            "accent_color": color,
                            "pinned": True,
                        }
                    )
                    self._overlays.append(entry)
                    tid = entry["id"]
                else:
                    existing_shapes = list(target.get("shapes") or [])
                    existing_ids = {str(s.get("id") or "") for s in existing_shapes}
                    assigned = ensure_semantic_shape_ids([norm_shape], existing_ids=existing_ids)[0]
                    existing_shapes.append(assigned)
                    target["shapes"] = existing_shapes[:MAX_DRAW_SHAPES]
                    tid = target["id"]
                snapshot = self._snapshot_locked()
                ret_entry = next((s for s in snapshot if s["id"] == tid), None)

        await self._broadcast(snapshot)
        return ret_entry, None

    async def undo(self) -> tuple[bool, list[dict[str, Any]], str]:
        with self._lock:
            if not self._undo_stack:
                return False, self._snapshot_locked(), "Nothing to undo on screen overlays."
            self._redo_stack.append(copy.deepcopy(self._overlays))
            if len(self._redo_stack) > MAX_OVERLAY_HISTORY:
                self._redo_stack.pop(0)
            for oid in list(self._timers.keys()):
                self._cancel_timer_locked(oid)
            self._cancel_bg_refine_locked(None)
            self._expires_mono.clear()
            self._overlays = self._undo_stack.pop()
            for ov in self._overlays:
                dur = float(ov.get("duration_sec") or 0.0)
                if dur > 0.0 and not ov.get("pinned"):
                    self._arm_timer_locked(ov["id"], dur)
            snapshot = self._snapshot_locked()
        await self._broadcast(snapshot)
        return True, snapshot, f"Undid last screen drawing step ({len(snapshot)} active overlay(s))."

    async def redo(self) -> tuple[bool, list[dict[str, Any]], str]:
        with self._lock:
            if not self._redo_stack:
                return False, self._snapshot_locked(), "Nothing to redo on screen overlays."
            self._undo_stack.append(copy.deepcopy(self._overlays))
            if len(self._undo_stack) > MAX_OVERLAY_HISTORY:
                self._undo_stack.pop(0)
            for oid in list(self._timers.keys()):
                self._cancel_timer_locked(oid)
            self._cancel_bg_refine_locked(None)
            self._expires_mono.clear()
            self._overlays = self._redo_stack.pop()
            for ov in self._overlays:
                dur = float(ov.get("duration_sec") or 0.0)
                if dur > 0.0 and not ov.get("pinned"):
                    self._arm_timer_locked(ov["id"], dur)
            snapshot = self._snapshot_locked()
        await self._broadcast(snapshot)
        return True, snapshot, f"Redid screen drawing step ({len(snapshot)} active overlay(s))."

    async def dismiss(self, overlay_id: str | None = None) -> tuple[int, list[dict[str, Any]]]:
        """Removes one overlay by ID or clears all active overlays, archives drawings, cancels timers, and broadcasts."""
        target_id = (overlay_id or "").strip() or None
        with self._lock:
            self._prune_expired_locked()
            had_items = bool(self._overlays)
            if target_id:
                before = len(self._overlays)
                removed_items = [ov for ov in self._overlays if ov["id"] == target_id]
                if removed_items:
                    self._archive_draw_overlays_locked(removed_items)
                    self._push_history_locked()
                self._overlays = [ov for ov in self._overlays if ov["id"] != target_id]
                self._expires_mono.pop(target_id, None)
                self._cancel_timer_locked(target_id)
                self._cancel_bg_refine_locked(target_id)
                removed = before - len(self._overlays)
            else:
                removed = len(self._overlays)
                if had_items:
                    self._archive_draw_overlays_locked(self._overlays)
                    self._push_history_locked()
                for oid in list(self._timers.keys()):
                    self._cancel_timer_locked(oid)
                self._cancel_bg_refine_locked(None)
                self._overlays.clear()
                self._expires_mono.clear()
            if not any(ov.get("kind") == "draw" for ov in self._overlays):
                self._clear_cached_clean_bg_locked()
            snapshot = self._snapshot_locked()

        await self._broadcast(snapshot)
        return removed, snapshot

    async def restore_last_drawing(
        self,
        *,
        pinned: bool = False,
        duration_sec: float = DEFAULT_DRAW_DURATION_SEC,
    ) -> dict[str, Any] | None:
        """Restores the most recently dismissed, replaced, or expired 'draw' overlay active & editable."""
        with self._lock:
            self._prune_expired_locked()
            if self._last_archived_draw_overlay is None:
                return None
            restored = copy.deepcopy(self._last_archived_draw_overlay)
            now_ms = int(time.time() * 1000)
            dur = 0.0 if pinned else _clamp(float(duration_sec), 0.0, MAX_OVERLAY_DURATION_SEC)
            restored["pinned"] = (dur == 0.0)
            restored["duration_sec"] = round(dur, 3)
            restored["created_at_ms"] = now_ms
            restored["expires_at_ms"] = int(now_ms + round(dur * 1000)) if dur > 0.0 else None

            oid = str(restored.get("id") or f"vis_{uuid.uuid4().hex[:8]}")
            restored["id"] = oid
            self._push_history_locked()
            self._overlays = [ov for ov in self._overlays if ov["id"] != oid]
            self._cancel_timer_locked(oid)
            self._expires_mono.pop(oid, None)
            self._overlays.append(restored)
            while len(self._overlays) > self._max_overlays:
                dropped = self._overlays.pop(0)
                self._expires_mono.pop(dropped["id"], None)
                self._cancel_timer_locked(dropped["id"])
            self._arm_timer_locked(oid, dur)
            snapshot = self._snapshot_locked()
            ret = next((s for s in snapshot if s["id"] == oid), copy.deepcopy(restored))

        await self._broadcast(snapshot)
        return ret

    def stop(self) -> None:
        """Cancels all active TTL timers and background Pass-2 refine tasks during graceful shutdown."""
        with self._lock:
            for oid in list(self._timers.keys()):
                self._cancel_timer_locked(oid)
            self._cancel_bg_refine_locked(None)
            self._overlays.clear()
            self._expires_mono.clear()
            self._undo_stack.clear()
            self._redo_stack.clear()
            self._last_archived_draw_overlay = None
            self._last_archived_at_ms = 0
            self._last_archived_draw_at_ms = 0
            self._clear_cached_clean_bg_locked()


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


async def _invoke_vision_artist_stream(
    client: Any,
    images: list[tuple[str, bytes]],
    prompt: str,
    system_instruction: str,
    max_output_tokens: int = 8192,
    response_mime_type: str | None = "application/json",
    on_text_delta: Callable[[str], Awaitable[None] | None] | None = None,
) -> str:
    """
    v6.3.0: Invokes `analyze_images_stream` for incremental SSE streaming, gracefully falling back
    to non-streaming `analyze_images` when a test mock client does not implement `analyze_images_stream`.
    """
    stream_fn = getattr(client, "analyze_images_stream", None)
    if callable(stream_fn):
        try:
            return await stream_fn(
                images=images,
                prompt=prompt,
                system_instruction=system_instruction,
                max_output_tokens=max_output_tokens,
                response_mime_type=response_mime_type,
                on_text_delta=on_text_delta,
            )
        except TypeError:
            return await stream_fn(
                images,
                prompt,
                system_instruction=system_instruction,
                max_output_tokens=max_output_tokens,
                response_mime_type=response_mime_type,
                on_text_delta=on_text_delta,
            )

    raw_resp = await _invoke_vision_artist(
        client,
        images,
        prompt,
        system_instruction,
        max_output_tokens=max_output_tokens,
        response_mime_type=response_mime_type,
    )
    if raw_resp and on_text_delta is not None:
        res = on_text_delta(raw_resp)
        if inspect.isawaitable(res):
            await res
    return raw_resp


def _shape_has_renderable_coords(shape: dict[str, Any]) -> bool:
    st = shape.get("type")
    if st == "freehand":
        pts = shape.get("points")
        return isinstance(pts, list) and len(pts) >= 2
    if st in ("line", "arrow", "bracket"):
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
    if st in ("polygon", "star"):
        pts = shape.get("points")
        return isinstance(pts, list) and len(pts) >= 3
    if st == "callout":
        return shape.get("x") is not None and shape.get("y") is not None and bool(shape.get("text"))
    if st == "badge_icon":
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


def _apply_grid_to_captures_sync(captures: list[tuple[str, bytes]]) -> list[tuple[str, bytes]]:
    return [(lbl, overlay_calibration_grid_jpeg(jpg, quality=DRAW_CAPTURE_JPEG_QUALITY)) for lbl, jpg in captures]


def _encode_pil_jpeg_sync(img: Image.Image, *, quality: int = DRAW_CAPTURE_JPEG_QUALITY) -> bytes:
    buf = io.BytesIO()
    img.convert("RGB").save(buf, format="JPEG", quality=quality, optimize=False)
    return buf.getvalue()


def _capture_monitors_single_pass_sync(
    capture_selector: str,
    *,
    max_width: int = DRAW_CAPTURE_MAX_WIDTH,
    quality: int = DRAW_CAPTURE_JPEG_QUALITY,
    apply_grid: bool = True,
) -> tuple[list[tuple[str, bytes]], list[tuple[str, Image.Image | bytes]]]:
    """
    v6.3.0 Single-Pass Capture & Grid Pipeline:
    Captures in-memory `PIL.Image` monitor frames via `capture_monitors_images_sync`, composites the
    calibration grid directly onto a RAM copy via `overlay_calibration_grid_pil`, and JPEG-encodes ONCE
    while preserving the un-gridded `PIL.Image` in RAM for Pass-2 verification (eliminating the double
    JPEG encode/decode round-trip). Preserves full compatibility with tests that monkeypatch
    `capture_monitors_jpeg_sync`.
    """
    if capture_monitors_jpeg_sync is not _ORIG_CAPTURE_MONITORS_JPEG_SYNC:
        try:
            jpg_caps = capture_monitors_jpeg_sync(capture_selector, max_width)
        except TypeError:
            jpg_caps = capture_monitors_jpeg_sync(capture_selector)
        gridded_out: list[tuple[str, bytes]] = []
        raw_out: list[tuple[str, Image.Image | bytes]] = []
        for lbl, jpg in jpg_caps:
            try:
                pil_img = Image.open(io.BytesIO(jpg)).convert("RGB")
                raw_out.append((lbl, pil_img))
                if apply_grid:
                    gridded_out.append((lbl, _encode_pil_jpeg_sync(overlay_calibration_grid_pil(pil_img), quality=quality)))
                else:
                    gridded_out.append((lbl, jpg))
            except Exception:
                raw_out.append((lbl, jpg))
                gridded_out.append((lbl, overlay_calibration_grid_jpeg(jpg, quality=quality) if apply_grid else jpg))
        return gridded_out, raw_out

    pil_caps = capture_monitors_images_sync(capture_selector, max_width=max_width)
    gridded_out = []
    raw_out = []
    for lbl, pil_img in pil_caps:
        rgb_img = pil_img.convert("RGB")
        raw_out.append((lbl, rgb_img))
        if apply_grid:
            gridded_pil = overlay_calibration_grid_pil(rgb_img)
            gridded_out.append((lbl, _encode_pil_jpeg_sync(gridded_pil, quality=quality)))
        else:
            gridded_out.append((lbl, _encode_pil_jpeg_sync(rgb_img, quality=quality)))
    return gridded_out, raw_out


async def _capture_protected_screen_images(
    capture_selector: str,
    purpose: str,
    *,
    max_width: int = DRAW_CAPTURE_MAX_WIDTH,
    quality: int = DRAW_CAPTURE_JPEG_QUALITY,
    apply_grid: bool = True,
    skip_privacy_check: bool = False,
) -> tuple[list[tuple[str, bytes]], list[tuple[str, Image.Image | bytes]], str | None]:
    """Captures monitor screenshots with Jarvis Privacy Shield protection and single-pass PIL grid."""
    if not skip_privacy_check:
        active_title = await asyncio.to_thread(get_foreground_window_title)
        if is_window_privacy_protected(active_title):
            return (
                [],
                [],
                f"{purpose} blocked by Jarvis Privacy Shield on sensitive window '{active_title}'.",
            )

    gridded, raw_caps = await asyncio.to_thread(
        _capture_monitors_single_pass_sync,
        capture_selector or "all",
        max_width=max_width,
        quality=quality,
        apply_grid=apply_grid,
    )
    if not gridded:
        if not await asyncio.to_thread(is_desktop_interactive):
            return (
                [],
                [],
                "Cannot capture display because the Windows desktop is locked or J.A.R.V.I.S. "
                "is running in a non-interactive session.",
            )
        return [], [], f"Could not capture desktop monitors for {purpose.lower()}."
    return gridded, raw_caps, None


async def _capture_protected_screens(
    raw_monitor: str,
    purpose: str,
    *,
    max_width: int = 1600,
) -> tuple[list[tuple[str, bytes]], str | None]:
    """Captures monitor screenshots with Jarvis Privacy Shield protection."""
    active_title = await asyncio.to_thread(get_foreground_window_title)
    if is_window_privacy_protected(active_title):
        return (
            [],
            f"{purpose} blocked by Jarvis Privacy Shield on sensitive window '{active_title}'.",
        )

    captures = await asyncio.to_thread(capture_monitors_jpeg_sync, raw_monitor or "all", max_width)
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
    in ONE single multi-target Calibration-Grid Gemini Vision call with Privacy Shield protection.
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

    gridded_captures = await asyncio.to_thread(_apply_grid_to_captures_sync, captures)

    route = route_model_for_task(
        prompt_hint or f"mark {', '.join(unique_targets)}",
        ctx.settings_store.current,
        task_kind="draw",
        requested_complexity=complexity,
    )
    targets_json_str = json.dumps(unique_targets, ensure_ascii=False)
    vision_prompt = (
        f"Locate ALL of the following UI elements or visual targets on the provided monitor screenshot(s): {targets_json_str}.\n"
        "A translucent 10x10 0..1000 coordinate calibration grid (ticks 100..900 on top & left borders) is overlaid on the image "
        "for exact measurement ONLY — read exact coordinates off the grid and ignore any J.A.R.V.I.S. overlay/HUD window unless explicitly requested.\n"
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
        gridded_captures,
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
            elif st in ("polygon", "star"):
                rad = round(max(22.0, max(bw, bh) * 0.55), 2)
                sides = int(sh.get("sides") or (5 if st == "star" else 6))
                sh["x"] = cx
                sh["y"] = cy
                sh["radius"] = rad
                sh["points"] = (
                    star_polygon_points(cx, cy, rad, sides=sides)
                    if st == "star"
                    else regular_polygon_points(cx, cy, rad, sides=sides)
                )
            elif st == "callout":
                w_co = float(sh.get("width") or 240.0)
                h_co = float(sh.get("height") or 96.0)
                sh["x"] = round(_clamp(cx - w_co / 2.0, 16.0, 984.0 - w_co), 2)
                sh["y"] = round(_clamp(ymin - h_co - 28.0 if ymin > h_co + 40.0 else ymax + 28.0, 16.0, 984.0 - h_co), 2)
                sh.setdefault("tail", [cx, cy])
            elif st == "bracket":
                if "from" not in sh:
                    sh["from"] = [xmin, ymin]
                if "to" not in sh:
                    sh["to"] = [xmin, ymax]
            elif st == "badge_icon":
                sh["x"] = cx
                sh["y"] = cy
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
    return ensure_semantic_shape_ids(grounded_shapes), monitor_index, any_grounded, route.model, None


def _build_marker_artist_prompt(user_prompt: str, default_brush: str, has_screenshots: bool) -> str:
    scene_guidance = (
        "Inspect the provided live monitor screenshot(s) carefully and align EVERY stroke pixel-accurately "
        "onto the real objects, regions, photo features, or UI elements visible on screen!\n"
        "- A translucent 10x10 0..1000 calibration grid (ticks 100..900 on top & left borders) is temporarily "
        "overlaid on the screenshot for exact coordinate measurement ONLY — read coordinates directly off the grid and NEVER redraw the grid itself!\n"
        "- Identify which 1-based [Monitor N ...] holds the target scene and emit monitor_number and title FIRST before shapes.\n"
        "- Ignore any J.A.R.V.I.S. overlay/HUD window unless explicitly asked.\n"
        if has_screenshots
        else "Compose a clear, well-proportioned visual sketch in the 0..1000 full-screen canvas.\n"
    )
    return (
        f"Screen Marker Drawing Request: {user_prompt}\n\n"
        f"{scene_guidance}"
        f"Preferred default brush: '{default_brush}'.\n"
        "Return a SINGLE-LINE COMPACT MINIFIED JSON object (no indentation, no newlines, no markdown fences), "
        "1 to 48 shapes, up to 32 points per smooth freehand curve, with \"monitor_number\" and \"title\" FIRST before \"shapes\":\n"
        '{"monitor_number":1,"title":"Short label","shapes":['
        '{"id":"hat_brim","type":"freehand","brush":"marker","points":[[420,200],[500,150],[580,200]],"color":"cyan","stroke_width":7},'
        '{"id":"step_arrow","type":"arrow","from":[240,760],"to":[280,260],"curve":0.25,"color":"amber","label":"Step"},'
        '{"type":"line","brush":"highlighter","from":[180,780],"to":[620,780],"color":"yellow","stroke_width":26},'
        '{"type":"circle","x":500,"y":400,"rx":90,"ry":60,"color":"red"},'
        '{"type":"rect","brush":"pen","x":120,"y":200,"width":240,"height":90,"color":"emerald"},'
        '{"type":"polygon","x":300,"y":300,"radius":55,"sides":6,"color":"cyan","fill":true},'
        '{"type":"star","x":700,"y":250,"radius":48,"inner_radius":20,"sides":5,"color":"amber","fill":true},'
        '{"type":"callout","x":560,"y":120,"width":240,"height":92,"tail":[480,260],"text":"Key detail!","color":"cyan"},'
        '{"type":"bracket","from":[140,220],"to":[140,480],"style":"curly","side":"left","color":"amber","label":"Section"},'
        '{"type":"badge_icon","icon":"check","x":420,"y":300,"size":28,"color":"emerald"},'
        '{"type":"text","x":500,"y":120,"text":"Concise Label","size":18,"color":"white"},'
        '{"type":"textbox","x":560,"y":180,"width":280,"title":"Summary","text":"Line 1\\nLine 2","box_style":"paper","size":16,"color":"navy"},'
        '{"type":"svg_path","brush":"calligraphy","d":"M 200 700 Q 350 500 500 650","color":"cyan"}'
        "]}\n"
        "Rules:\n"
        "- Return ONE SINGLE-LINE minified JSON object ONLY (zero pretty-printing, zero extra prose, zero markdown fences).\n"
        "- ALWAYS emit \"monitor_number\" and \"title\" FIRST before \"shapes\":[...] so streaming locks onto the right monitor before shape #1.\n"
        "- Use INTEGER 0..1000 coordinates ONLY (never decimals like 412.67; x: left->right, y: top->bottom).\n"
        "- OMIT default fields to keep output ultra-compact: never output smooth:true, opacity:1.0, rotation:0, shadow:false, closed:false, fill:false, dashed:false, arrow_head:'single', or delay_ms (computed client-side).\n"
        "- Use 1 to 48 shapes total and up to 32 points per smooth freehand curve; give shapes descriptive semantic `id`s and a shared `group` tag on multi-part objects (e.g. `\"group\":\"top_hat\"` on crown, band, and brim).\n"
        "- Available brushes: 'marker', 'highlighter', 'pen', 'neon', 'pencil', 'airbrush', 'calligraphy'.\n"
        "- Optional non-default styling: opacity (0.05..0.95), rotation (deg), fill_gradient ([c1,c2]), shadow:true, arrow_head ('double'|'hollow'|'dot').\n"
        "- Allowed named colors: theme, amber, cyan, emerald, red, yellow, pink, white, black, navy, blue (or #RRGGBB hex).\n"
        "- For multi-line answers/notes use \"type\":\"textbox\" (box_style: 'paper'|'transparent' with 'navy'|'black' on white worksheets, 'glass' on dark screens, 'sticky' for sticky notes, 'outline' for frames); for short single-line labels use \"type\":\"text\"."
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
        "- A translucent 10x10 0..1000 calibration grid (ticks 100..900 on top & left borders) is temporarily overlaid "
        "for exact coordinate measurement ONLY — read exact x/y/width coordinates off the grid!\n"
        "- Identify which 1-based [Monitor N ...] holds the target content and emit monitor_number and title FIRST before boxes.\n"
        "- Ignore any J.A.R.V.I.S. overlay/HUD window unless explicitly requested.\n"
        if has_screenshots
        else "Place clear, well-proportioned, non-overlapping text boxes in the 0..1000 full-screen canvas.\n"
    )
    return (
        f"On-Screen Text Box Placement Request: {user_prompt}\n\n"
        f"{scene_guidance}"
        f"Defaults — style: '{default_style}', align: '{default_align}', font_size: {default_font_size}, color: '{default_color}'.\n"
        "Return a SINGLE-LINE COMPACT MINIFIED JSON object (no indentation, no outer newlines, no markdown fences), "
        "1 to 48 text boxes, with \"monitor_number\" and \"title\" FIRST before \"boxes\":\n"
        '{"monitor_number":1,"title":"Short label","boxes":['
        '{"id":"q1_answer","title":"Optional Header","text":"Line 1\\nLine 2","x":120,"y":200,"width":280,"box_style":"paper","size":16,"color":"navy"}'
        "]}\n"
        "Rules:\n"
        "- Return ONE SINGLE-LINE minified JSON object ONLY (zero pretty-printing, zero extra prose, zero markdown fences).\n"
        "- ALWAYS emit \"monitor_number\" and \"title\" FIRST before \"boxes\":[...].\n"
        "- Use INTEGER 0..1000 coordinates ONLY (never decimals; x: left->right, y: top->bottom, width: 60..940, optional height: 24..880).\n"
        "- Omit height when vertical auto-sizing is best so wrapped multi-line text never clips; omit default fields.\n"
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


async def _verify_and_refine_screen_shapes(
    captures: list[tuple[str, Any]],
    monitor_index: int,
    shapes: list[dict[str, Any]],
    user_prompt: str,
    default_brush: str,
    ctx: ToolContext,
) -> tuple[list[dict[str, Any]], bool]:
    """
    Phase 1 / v6.3.0 Pass-2 Visual Self-Verification for `draw_on_screen`:
    Composites Pass-1 shapes onto the in-memory captured monitor PIL image (using fast 1x render +
    single-pass `overlay_calibration_grid_pil` light ticks), calls Gemini Vision
    (`gemini-4-hydrogen`, `LOW`, JSON) to critique alignment/overlaps/clipping/legibility,
    and returns patched shapes for smooth in-place overlay refinement.
    """
    if not captures or not shapes:
        return shapes, False

    base_src = captures[0][1]
    if monitor_index >= 1:
        for lbl, cap_item in captures:
            if _extract_monitor_index_from_label(lbl) == monitor_index:
                base_src = cap_item
                break

    def _compose_preview() -> bytes | None:
        try:
            if isinstance(base_src, Image.Image):
                base_img = base_src.convert("RGB")
            else:
                base_img = Image.open(io.BytesIO(base_src)).convert("RGB")
        except Exception:
            return None
        from .image_canvas import render_vector_layers_onto_image

        comp, _ = render_vector_layers_onto_image(
            base_img,
            shapes,
            default_brush=default_brush,
            quality="fast",
        )
        if comp.width > DRAW_CAPTURE_MAX_WIDTH:
            ratio = DRAW_CAPTURE_MAX_WIDTH / float(comp.width)
            comp = comp.resize((DRAW_CAPTURE_MAX_WIDTH, max(1, int(comp.height * ratio))), Image.Resampling.LANCZOS)
        ticked = overlay_calibration_grid_pil(comp, light_ticks_only=True)
        return _encode_pil_jpeg_sync(ticked, quality=DRAW_CAPTURE_JPEG_QUALITY)

    preview_jpg = await asyncio.to_thread(_compose_preview)
    if not preview_jpg:
        return shapes, False

    verify_prompt = build_verification_prompt(user_prompt, shapes, surface_label="screen overlay")
    critic_client = _build_routed_gemini_client(ctx, "gemini-4-hydrogen", "LOW")
    try:
        raw_critique = await _invoke_vision_artist(
            critic_client,
            [("Pass-1 Rendered Screen Preview", preview_jpg)],
            verify_prompt,
            "You are J.A.R.V.I.S. Visual Verification Critic. Return strictly valid single-line JSON only.",
            max_output_tokens=4096,
            response_mime_type="application/json",
        )
    except Exception as exc:
        log.debug("Screen Pass-2 verification skipped due to error: %s", exc)
        return shapes, False

    critique = parse_verification_response(raw_critique)
    if not isinstance(critique, dict):
        return shapes, False
    if critique.get("ok") is True:
        return shapes, True

    patches = critique.get("patches")
    if not isinstance(patches, list) or not patches:
        return shapes, True

    refined, _applied = apply_shape_patches(
        shapes,
        patches,
        normalize_fn=lambda item, idx: _normalize_single_shape(
            item,
            default_brush=default_brush,
            stagger_index=idx,
        ),
        default_brush=default_brush,
    )
    valid_refined = [sh for sh in refined if _shape_has_renderable_coords(sh)]
    return (valid_refined if valid_refined else shapes), True


async def promote_screen_drawing_to_window(
    visual_manager: VisualOverlayManager,
    canvas_manager: Any,
    *,
    overlay_id: str | None = None,
) -> tuple[dict[str, Any] | None, str | None]:
    """
    Phase 2/5 `promote_to_window`: captures the active monitor screenshot, loads active
    screen `draw` overlay shapes as live editable `vector_layers` inside `ImageCanvasManager`,
    opens the movable/resizable floating Image Canvas window, and dismisses the static screen overlay(s).
    """
    active = visual_manager.active_items()
    oid = str(overlay_id or "").strip()
    if oid:
        targets = [ov for ov in active if ov["id"] == oid and ov.get("kind") == "draw"]
    else:
        targets = [ov for ov in active if ov.get("kind") == "draw"]

    if not targets:
        return None, "No active screen drawing overlay found to promote to a floating window."

    all_shapes: list[dict[str, Any]] = []
    mon_idx = 0
    title = ""
    for ov in targets:
        all_shapes.extend(copy.deepcopy(ov.get("shapes") or []))
        if not mon_idx and int(ov.get("monitor_index") or 0) >= 1:
            mon_idx = int(ov["monitor_index"])
        if not title and ov.get("title"):
            title = str(ov["title"]).strip()

    mon_sel = str(mon_idx) if mon_idx >= 1 else "primary"
    captures, cap_err = await _capture_protected_screens(mon_sel, "Promote screen drawing to floating canvas")
    if cap_err or not captures:
        return None, cap_err or "Could not capture screen to promote drawing."

    source_detail, raw_jpeg = captures[0]
    try:
        img = await asyncio.to_thread(lambda: Image.open(io.BytesIO(raw_jpeg)).convert("RGB"))
    except Exception as exc:
        return None, f"Could not decode captured screen image: {exc}"

    meta = await canvas_manager.create_from_image(
        img,
        vector_layers=all_shapes,
        source="screen",
        source_detail=source_detail,
        title=title or "Screen Drawing",
    )
    for ov in targets:
        await visual_manager.dismiss(ov["id"])
    return meta, None


class DrawOnScreenTool(JarvisTool):
    spec = ToolSpec(
        name="draw_on_screen",
        description=(
            "Draw/sketch directly over the Windows desktop and apps: pass `prompt` (with `inspect_screen=true`, default) "
            "for Calibration-Grid Vision drawing, or `shapes_json` for instant 0ms vectors (up to 96 shapes, 8 studio brushes, "
            "and optional 2-pass visual self-verification). "
            "Auto-routes between Gemini 4 Hydrogen, Neon, and Carbon. "
            "Supports freehand, arrow, line, rect, circle, polygon, star, callout, "
            "bracket/brace, badge_icon, text, textbox, svg_path with brushes ('marker', 'highlighter', 'pen', 'neon', 'pencil', "
            "'airbrush', 'calligraphy', 'eraser'), semantic IDs, opacity, rotation, fill_gradient, shadow, and arrow_head. "
            "Defaults to duration_sec=60 and replace=false so consecutive strokes layer naturally."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "prompt",
                "string",
                "Natural-language description of what to draw, mark, highlight, or sketch on screen (runs Calibration-Grid Vision Marker Artist when shapes_json is omitted).",
            ),
            ToolParam(
                "shapes_json",
                "string",
                (
                    "Optional direct JSON array of vector marker strokes (up to 96) in 0..1000 coordinates: "
                    "freehand, arrow, line, rect, circle, polygon, star, callout, bracket, badge_icon, text, textbox, svg_path — "
                    "each supporting semantic id, brush, color, stroke_width, opacity, rotation, fill, fill_gradient, shadow, arrow_head, delay_ms, "
                    "and optional target/from_target/to_target."
                ),
            ),
            ToolParam(
                "brush",
                "string",
                "Default brush style: 'marker', 'highlighter', 'pen', 'neon', 'pencil', 'airbrush', 'calligraphy', or 'eraser'.",
                enum=list(VALID_BRUSHES),
            ),
            ToolParam(
                "inspect_screen",
                "boolean",
                "Defaults to true when `prompt` is used without `shapes_json` (or when shapes include Vision targets). Captures live monitor(s) with Privacy Shield.",
            ),
            ToolParam(
                "verify",
                "boolean",
                "Optional 2-pass visual self-verification toggle ('Draw -> Inspect -> Refine'; auto-enabled on complex sketches/portraits/diagrams or >=5 shapes; set false to skip).",
            ),
            ToolParam(
                "complexity",
                "string",
                "Model tier hint: 'auto' (default — Hydrogen for quick marks, Neon for complex sketches, Carbon for frontier), 'simple', 'complex', or 'frontier'.",
                enum=list(VALID_COMPLEXITY_CHOICES),
            ),
            ToolParam("title", "string", "Optional short label shown on the compact corner marker bar."),
            ToolParam("monitor", "string", "Optional monitor selector: 'primary', 'left', 'right', '1', '2', or 'all'."),
            ToolParam(
                "accent_color",
                "string",
                "Default accent color for strokes using 'theme' ('theme', 'amber', 'cyan', 'emerald', 'red', 'yellow', 'pink', 'white', 'black', 'navy', 'blue', or #RRGGBB).",
            ),
            ToolParam(
                "duration_sec",
                "number",
                "Auto-dismiss timeout in seconds (default 60; 0 stays pinned until dismissed; max 300).",
            ),
            ToolParam(
                "pinned",
                "boolean",
                "If true, pins the drawing indefinitely (duration_sec=0) until dismissed.",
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
        pinned = _coerce_bool(args.get("pinned"), default=False)
        verify_param = coerce_optional_bool(args.get("verify"))
        dur_in = _coerce_float(args.get("duration_sec"))
        if pinned:
            duration_sec = 0.0
        elif dur_in is not None:
            duration_sec = _clamp(dur_in, 0.0, MAX_OVERLAY_DURATION_SEC)
        else:
            duration_sec = DEFAULT_DRAW_DURATION_SEC

        grounded_via_vision = False
        model_used = ""
        monitor_index = 0
        verified = False
        refining_in_background = False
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

            final_shapes = ensure_semantic_shape_ids(final_shapes)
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
                    "pinned": pinned or (duration_sec == 0.0),
                },
                replace=replace,
            )
        else:
            if not ctx.settings_store.current.gemini_api_key.strip():
                return ToolResult.fail(
                    "Gemini API key is required for prompt-driven draw_on_screen (or pass explicit shapes_json)."
                )

            inspect_screen = _coerce_bool(args.get("inspect_screen"), default=True)
            active_title = ""
            if inspect_screen:
                active_title = await asyncio.to_thread(get_foreground_window_title)
                if is_window_privacy_protected(active_title):
                    return ToolResult.fail(
                        f"Screen marker inspection blocked by Jarvis Privacy Shield on sensitive window '{active_title}'."
                    )

            capture_selector, initial_mon_idx = await asyncio.to_thread(
                _resolve_capture_selector_sync, raw_monitor, prompt
            )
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

            # t=0: Immediately display lightweight streaming placeholder ("Scanning...") on active monitor
            placeholder = await manager.start_streaming_overlay(
                {
                    "kind": "draw",
                    "brush": brush,
                    "title": title,
                    "model_used": model_used,
                    "monitor_index": initial_mon_idx,
                    "accent_color": accent_color,
                    "pinned": pinned or (duration_sec == 0.0),
                    "streaming_status": "scanning",
                },
                replace=replace,
            )
            placeholder_id = str(placeholder["id"])

            gridded_captures: list[tuple[str, bytes]] = []
            raw_captures: list[tuple[str, Image.Image | bytes]] = []
            if inspect_screen:
                gridded_captures, raw_captures, cap_err = await _capture_protected_screen_images(
                    capture_selector,
                    "Screen marker inspection",
                    max_width=DRAW_CAPTURE_MAX_WIDTH,
                    quality=DRAW_CAPTURE_JPEG_QUALITY,
                    apply_grid=True,
                    skip_privacy_check=True,
                )
                if cap_err:
                    await manager.cancel_streaming_overlay(placeholder_id)
                    return ToolResult.fail(cap_err)
                grounded_via_vision = True

            single_cap_mon = 0
            if len(gridded_captures) == 1:
                single_cap_mon = _extract_monitor_index_from_label(gridded_captures[0][0])

            artist_prompt = _build_marker_artist_prompt(prompt, brush, has_screenshots=bool(gridded_captures))
            client = _build_routed_gemini_client(ctx, route.model, artist_thinking)

            extractor = IncrementalShapeStreamExtractor(array_keys=("shapes",))
            streamed_shapes: list[dict[str, Any]] = []
            pending_batch: list[dict[str, Any]] = []
            used_ids: set[str] = set()
            resolved_title = title
            stream_mon_idx = single_cap_mon or initial_mon_idx
            last_flush_mono = 0.0
            flushed_first = False
            dismissed_mid_stream = False

            async def _flush_stream_batch(*, force: bool = False) -> None:
                nonlocal pending_batch, last_flush_mono, flushed_first, dismissed_mid_stream
                if dismissed_mid_stream or not pending_batch:
                    return
                now_mono = time.monotonic()
                if not force and flushed_first and (now_mono - last_flush_mono) < STREAM_COALESCE_INTERVAL_SEC:
                    return
                batch = pending_batch
                pending_batch = []
                updated = await manager.append_streamed_shapes(
                    placeholder_id,
                    batch,
                    title=resolved_title or None,
                    monitor_index=stream_mon_idx if stream_mon_idx >= 1 else None,
                    streaming_status="drawing",
                    model_used=model_used,
                )
                if updated is None:
                    dismissed_mid_stream = True
                else:
                    last_flush_mono = now_mono
                    flushed_first = True

            async def _on_stream_delta(delta: str) -> None:
                nonlocal resolved_title, stream_mon_idx
                new_raw_items = extractor.feed(delta)
                if not resolved_title and extractor.title:
                    resolved_title = extractor.title
                if single_cap_mon >= 1:
                    stream_mon_idx = single_cap_mon
                elif extractor.monitor_number is not None and extractor.monitor_number >= 1:
                    stream_mon_idx = extractor.monitor_number

                if new_raw_items:
                    for raw_sh in new_raw_items:
                        if len(streamed_shapes) >= MAX_DRAW_SHAPES:
                            break
                        norm = _normalize_single_shape(
                            raw_sh,
                            default_brush=brush,
                            stagger_index=0,
                        )
                        if norm is not None and _shape_has_renderable_coords(norm):
                            norm["delay_ms"] = 0
                            assigned = ensure_semantic_shape_ids([norm], existing_ids=used_ids)[0]
                            used_ids.add(assigned["id"])
                            streamed_shapes.append(assigned)
                            pending_batch.append(assigned)
                    await _flush_stream_batch(force=not flushed_first)

            try:
                raw_resp = await _invoke_vision_artist_stream(
                    client,
                    gridded_captures,
                    artist_prompt,
                    "You are J.A.R.V.I.S. Spatial Screen Marker Artist. Return strictly valid single-line minified JSON only.",
                    max_output_tokens=8192,
                    response_mime_type="application/json",
                    on_text_delta=_on_stream_delta,
                )
            except Exception:
                await manager.cancel_streaming_overlay(placeholder_id)
                raise

            await _flush_stream_batch(force=True)

            parsed_mon: Any = extractor.monitor_number
            if not resolved_title and extractor.title:
                resolved_title = extractor.title

            if streamed_shapes:
                final_shapes = streamed_shapes
            else:
                parsed = _parse_json_object(raw_resp)
                if parsed is not None and isinstance(parsed.get("shapes"), list):
                    candidate_shapes = parse_draw_shapes(parsed.get("shapes"), default_brush=brush)
                    if not resolved_title and parsed.get("title"):
                        resolved_title = str(parsed.get("title")).strip()
                    if parsed_mon is None:
                        parsed_mon = parsed.get("monitor_number")
                else:
                    candidate_shapes = parse_draw_shapes(raw_resp, default_brush=brush)
                    if candidate_shapes and isinstance(raw_resp, str) and parsed_mon is None:
                        m_mon = re.search(r'"monitor_number"\s*:\s*(\d+)', raw_resp)
                        if m_mon:
                            parsed_mon = int(m_mon.group(1))
                final_shapes = [sh for sh in candidate_shapes if _shape_has_renderable_coords(sh)]
                for sh in final_shapes:
                    sh["delay_ms"] = 0

            if not final_shapes:
                await manager.cancel_streaming_overlay(placeholder_id)
                return ToolResult.fail(
                    f"Screen Marker Artist ({model_used}) did not produce valid strokes for '{prompt[:80]}'."
                )

            if gridded_captures:
                monitor_index = await asyncio.to_thread(
                    _resolve_captured_monitor_index,
                    parsed_mon,
                    gridded_captures,
                    raw_monitor,
                )
            else:
                monitor_index = await asyncio.to_thread(resolve_monitor_index_sync, raw_monitor)

            final_shapes = ensure_semantic_shape_ids(final_shapes)
            needs_verify = (
                bool(raw_captures)
                and not dismissed_mid_stream
                and should_verify_drawing(
                    prompt=prompt,
                    complexity=complexity,
                    verify_param=verify_param,
                    route_tier=route.tier,
                    shape_count=len(final_shapes),
                )
            )

            entry = await manager.finish_streaming_overlay(
                placeholder_id,
                final_shapes=final_shapes,
                title=resolved_title,
                monitor_index=monitor_index,
                model_used=model_used,
                streaming_status="refining" if needs_verify else "",
                duration_sec=duration_sec,
                pinned=pinned or (duration_sec == 0.0),
            )
            if entry is None:
                # Overlay was dismissed mid-stream by the user; respect dismissal cleanly
                return ToolResult.ok(
                    f"Screen drawing stream completed ({len(final_shapes)} stroke(s)) after overlay was dismissed.",
                    data={
                        "overlay": None,
                        "shape_count": len(final_shapes),
                        "brush": brush,
                        "model_used": model_used,
                        "grounded_via_vision": grounded_via_vision,
                        "verified": False,
                        "refining_in_background": False,
                        "dismissed_mid_stream": True,
                        "active_count": len(manager.active_items()),
                    },
                )

            if raw_captures:
                chosen_raw = raw_captures[0][1]
                if monitor_index >= 1:
                    for lbl_raw, img_raw in raw_captures:
                        if _extract_monitor_index_from_label(lbl_raw) == monitor_index:
                            chosen_raw = img_raw
                            break
                await asyncio.to_thread(
                    manager.set_cached_clean_bg,
                    chosen_raw,
                    fg_window_title=active_title,
                    monitor_index=monitor_index,
                )

            if needs_verify:
                refining_in_background = True
                base_shapes_for_verify = copy.deepcopy(entry["shapes"])

                async def _bg_refine_worker() -> None:
                    try:
                        refined_shapes, did_verify = await _verify_and_refine_screen_shapes(
                            captures=raw_captures,
                            monitor_index=monitor_index,
                            shapes=base_shapes_for_verify,
                            user_prompt=prompt,
                            default_brush=brush,
                            ctx=ctx,
                        )
                        if did_verify and refined_shapes:
                            for sh in refined_shapes:
                                sh["delay_ms"] = 0
                            await manager.finish_streaming_overlay(
                                placeholder_id,
                                final_shapes=ensure_semantic_shape_ids(refined_shapes),
                                streaming_status="",
                            )
                        else:
                            await manager.finish_streaming_overlay(
                                placeholder_id,
                                streaming_status="",
                            )
                    except asyncio.CancelledError:
                        return
                    except Exception as exc:
                        log.debug("Background screen Pass-2 refine skipped: %s", exc)
                        await manager.finish_streaming_overlay(
                            placeholder_id,
                            streaming_status="",
                        )

                manager.register_bg_refine_task(placeholder_id, asyncio.create_task(_bg_refine_worker()))

        n_shapes = len(entry["shapes"])
        mon_tag = f" on Monitor {monitor_index}" if monitor_index >= 1 else ""
        meta_parts = [f"id={entry['id']}"]
        if model_used:
            meta_parts.append(f"model={model_used}")
        if verified:
            meta_parts.append("verified=true")
        elif refining_in_background:
            meta_parts.append("refining=background")
        meta_str = ", ".join(meta_parts)
        shape_list = summarize_shapes_brief(entry["shapes"])
        shapes_note = f" Shapes: {shape_list}." if shape_list else ""
        return ToolResult.ok(
            f"Drew {n_shapes} {brush} stroke{'s' if n_shapes != 1 else ''} on screen{mon_tag} ({meta_str}).{shapes_note}",
            data={
                "overlay": entry,
                "shape_count": n_shapes,
                "brush": brush,
                "model_used": model_used,
                "grounded_via_vision": grounded_via_vision,
                "verified": verified,
                "refining_in_background": refining_in_background,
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
            "(Calibration-Grid Vision + Privacy Shield) and places 1+ pixel-aligned text boxes automatically.\n"
            "Styles: 'glass', 'paper', 'sticky', 'transparent', 'outline'. Defaults to replace=false."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("text", "string", "Text content for a single text box (supports \\n multi-line paragraphs/bullets, up to 1200 chars)."),
            ToolParam(
                "boxes_json",
                "string",
                'Optional JSON array of multiple text boxes in ONE call: [{"text":"...","title":"...","x":...,"y":...,"width":...,"height":...,"target":"...","style":"paper|glass|sticky|transparent|outline","align":"left|center|right","font_size":16,"color":"..."}].',
            ),
            ToolParam("prompt", "string", "Vision Auto-Placement mode: inspects the live screen (Privacy Shielded + Calibration Grid) and places 1+ crisp wrapped text boxes."),
            ToolParam("title", "string", "Optional short header inside a single text box (or marker bar label)."),
            ToolParam("target", "string", "Visual target description on screen grounded automatically via Gemini Vision."),
            ToolParam("x", "number", "Left position in normalized 0..1000 screen coordinates."),
            ToolParam("y", "number", "Top position in normalized 0..1000 screen coordinates."),
            ToolParam("width", "number", "Box width in normalized 0..1000 screen coordinates (default 240, clamped 60..940)."),
            ToolParam("height", "number", "Optional minimum height in normalized 0..1000 screen coordinates (omit to auto-size vertically; clamped 24..880)."),
            ToolParam("style", "string", "Visual box style: 'glass', 'paper', 'sticky', 'transparent', or 'outline'.", enum=list(VALID_TEXT_BOX_STYLES)),
            ToolParam("align", "string", "Text alignment inside the box: 'left', 'center', or 'right'.", enum=list(VALID_TEXT_ALIGNS)),
            ToolParam("font_size", "number", "Font size in px (10..48, default 16)."),
            ToolParam("accent_color", "string", "Accent or ink color ('theme', 'amber', 'cyan', 'emerald', 'red', 'yellow', 'pink', 'white', 'black', 'navy', 'blue', or #RRGGBB hex)."),
            ToolParam("editable", "boolean", "If true (default), hovering reveals Copy & dismiss buttons and clicking edits text in place."),
            ToolParam("inspect_screen", "boolean", "Defaults to true when `prompt` or `target` is used. Captures live monitor(s) with Privacy Shield."),
            ToolParam("complexity", "string", "Model tier hint for Vision Auto-Placement: 'auto', 'simple', 'complex', or 'frontier'.", enum=list(VALID_COMPLEXITY_CHOICES)),
            ToolParam("monitor", "string", "Optional monitor selector: 'primary', 'left', 'right', '1', '2', or 'all'."),
            ToolParam("duration_sec", "number", "Auto-dismiss timeout in seconds (default 60; 0 stays until dismissed; max 300)."),
            ToolParam("replace", "boolean", "If false (default), layers text boxes alongside existing overlays; set true to replace all existing overlays."),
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
                final_shapes = ensure_semantic_shape_ids([norm_single])

        else:
            if not ctx.settings_store.current.gemini_api_key.strip():
                return ToolResult.fail(
                    "Gemini API key is required for Vision auto-placement in add_text_box (or pass explicit x/y with text or boxes_json)."
                )

            inspect_screen = _coerce_bool(args.get("inspect_screen"), default=True)
            effective_prompt = prompt
            if single_text:
                effective_prompt = f"{prompt}\nExact text to place inside the text box:\n{single_text}"

            gridded_captures: list[tuple[str, bytes]] = []
            if inspect_screen:
                tb_cap_sel, _ = await asyncio.to_thread(
                    _resolve_capture_selector_sync, raw_monitor, effective_prompt
                )
                gridded_captures, _tb_raw, cap_err = await _capture_protected_screen_images(
                    tb_cap_sel,
                    "On-screen text box placement",
                    max_width=DRAW_CAPTURE_MAX_WIDTH,
                    quality=DRAW_CAPTURE_JPEG_QUALITY,
                    apply_grid=True,
                )
                if cap_err:
                    return ToolResult.fail(cap_err)
                grounded_via_vision = True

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
                has_screenshots=bool(gridded_captures),
            )
            client = _build_routed_gemini_client(ctx, route.model, artist_thinking)
            raw_resp = await _invoke_vision_artist(
                client,
                gridded_captures,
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

            if gridded_captures:
                monitor_index = await asyncio.to_thread(
                    _resolve_captured_monitor_index,
                    parsed_mon,
                    gridded_captures,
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
                "shapes": ensure_semantic_shape_ids(final_shapes),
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
        shape_list = summarize_shapes_brief(entry["shapes"])
        shapes_note = f" Shapes: {shape_list}." if shape_list else ""
        return ToolResult.ok(
            f"Placed {n_boxes} text box{'es' if n_boxes != 1 else ''} on screen{mon_tag} ({meta_str}).{shapes_note}",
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
            ToolParam("prompt", "string", "Natural-language visual or scene projection goal (runs auto-routed Gemini Vision/Code Artist when html/svg are omitted)."),
            ToolParam("html", "string", "Direct self-made HTML/CSS/SVG/Canvas/JS markup (<= 96 KB, skips extra LLM generation call)."),
            ToolParam("svg", "string", "Shorthand standalone <svg>...</svg> markup (auto-wrapped cleanly when html is empty)."),
            ToolParam("mode", "string", "Projection surface: 'fullscreen' or 'card'.", enum=list(VALID_PROJECT_MODES)),
            ToolParam("inspect_screen", "boolean", "Defaults to true when mode='fullscreen' (or auto-detected scene projection) and `prompt` is provided."),
            ToolParam("complexity", "string", "Model tier hint: 'auto', 'simple', 'complex', or 'frontier'.", enum=list(VALID_COMPLEXITY_CHOICES)),
            ToolParam("title", "string", "Optional short title for the projection card or corner bar."),
            ToolParam("subtitle", "string", "Optional secondary caption for card mode."),
            ToolParam("monitor", "string", "Optional monitor selector: 'primary', 'left', 'right', '1', '2', or 'all'."),
            ToolParam("position", "string", "Anchor position for mode='card' (default 'top_right').", enum=list(VALID_VISUAL_POSITIONS)),
            ToolParam("card_width", "integer", "Preferred width in CSS px for mode='card' (default 480, clamped 260..960)."),
            ToolParam("card_height", "integer", "Preferred content height in CSS px for mode='card' (default 400, clamped 140..760)."),
            ToolParam("accent_color", "string", "Accent color ('theme', 'amber', 'cyan', 'emerald', 'red', 'yellow', 'pink', 'white', 'black', 'navy', 'blue', or #RRGGBB)."),
            ToolParam("duration_sec", "number", "Auto-dismiss timeout in seconds (default 30; 0 stays until dismissed; max 300)."),
            ToolParam("replace", "boolean", "If true (default), replaces existing overlays; set false to layer multiple projections/drawings."),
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


def _parse_patches_payload(raw_patches: Any) -> list[dict[str, Any]]:
    """Tolerantly parses a list of shape patches from JSON string, wrapper dict, or Python list."""
    if raw_patches is None:
        return []
    if isinstance(raw_patches, list):
        return [p for p in raw_patches if isinstance(p, dict)]
    if isinstance(raw_patches, dict):
        inner = raw_patches.get("patches")
        if isinstance(inner, list):
            return [p for p in inner if isinstance(p, dict)]
        if raw_patches.get("action") or raw_patches.get("op"):
            return [raw_patches]
        return []

    text = _CODE_FENCE_RE.sub("", str(raw_patches).strip()).strip()
    if not text:
        return []
    parsed: Any = None
    try:
        parsed = json.loads(text)
    except Exception:
        s_arr, e_arr = text.find("["), text.rfind("]")
        s_obj, e_obj = text.find("{"), text.rfind("}")
        for cand in (
            text[s_obj : e_obj + 1] if (s_obj != -1 and e_obj > s_obj) else "",
            text[s_arr : e_arr + 1] if (s_arr != -1 and e_arr > s_arr) else "",
        ):
            if not cand:
                continue
            try:
                parsed = json.loads(cand)
                break
            except Exception:
                parsed = None
    if parsed is not None:
        return _parse_patches_payload(parsed)
    return []


def _encode_composite_with_ticks_jpeg(
    img: Image.Image,
    *,
    max_width: int = CLEAN_BG_CACHE_MAX_WIDTH,
    quality: int = CLEAN_BG_CACHE_JPEG_QUALITY,
) -> bytes:
    comp = img.convert("RGB")
    if comp.width > max_width:
        ratio = max_width / float(comp.width)
        comp = comp.resize((max_width, max(1, int(comp.height * ratio))), Image.Resampling.LANCZOS)
    ticked = overlay_calibration_grid_pil(comp, light_ticks_only=True)
    return _encode_pil_jpeg_sync(ticked, quality=quality)


def active_drawing_prompt_summary(
    visual_manager: VisualOverlayManager | None,
    canvas_manager: Any | None = None,
) -> str:
    """Module-level helper returning the active/recent-archived drawing prompt summary, or "" when idle."""
    if visual_manager is not None:
        return visual_manager.active_drawing_prompt_summary(canvas_manager=canvas_manager)
    if canvas_manager is not None:
        try:
            sess = canvas_manager.get_session(None)
        except Exception:
            sess = None
        if sess is not None and getattr(sess, "vector_layers", None):
            bounds = getattr(sess, "bounds", {}) or {}
            return format_active_drawing_context(
                str(sess.window_id),
                str(getattr(sess, "title", "") or ""),
                list(sess.vector_layers),
                pinned=bool(bounds.get("pinned")),
                archived_seconds_ago=None,
                surface="image_window",
            )
    return ""


class ModifyDrawingTool(JarvisTool):
    """v6.9 Unified High-Speed Post-Drawing Studio Editor for BOTH live screen drawings and floating Image Canvas windows."""

    spec = ToolSpec(
        name="modify_drawing",
        description=(
            "Surgically edits, scales, rigidly rotates, batches, restores, or Vision-refines existing vector drawings on EITHER the live screen overlay "
            "OR an open floating Image Canvas window without redrawing from scratch: "
            "move/scale/rotate/restyle a specific `shape_id`, semantic `group`, `shape_ids` list, OR the entire drawing (`shape_id='all'`), delete or add shapes, "
            "apply multi-shape `batch` patches atomically, run fast Vision-guided post-drawing `refine` (composites the finished drawing "
            "onto the cached or live background + edge ticks and applies Gemini Vision's surgical multi-shape patch list in ONE undoable step), "
            "`inspect` the finished drawing visually to check alignment/errors, `restore` (or auto-restore <5m archived drawings on edit), "
            "undo/redo, pin/unpin, list_shapes, or promote_to_window."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Post-drawing edit action to execute.",
                required=True,
                enum=list(VALID_MODIFY_ACTIONS),
            ),
            ToolParam(
                "target",
                "string",
                "Target surface: 'auto' (default — picks active image canvas if open/recent or active screen drawing), 'screen', or 'image_window'.",
                enum=list(VALID_MODIFY_TARGETS),
            ),
            ToolParam(
                "shape_id",
                "string",
                "Semantic shape ID, shared prefix (e.g. 'hat' matches hat_crown/hat_band/hat_brim), comma-separated IDs, OR 'all' to edit the entire drawing as a group.",
            ),
            ToolParam(
                "shape_ids",
                "string",
                "Optional JSON array or comma-separated list of shape IDs to transform together rigidly as a group.",
            ),
            ToolParam(
                "group",
                "string",
                "Optional semantic group tag (e.g. 'top_hat', 'mustache') to move/scale/rotate/restyle/delete all shapes in that group together.",
            ),
            ToolParam(
                "angle_deg",
                "number",
                "Relative rotation delta in degrees for action='rotate' (+ clockwise, - counter-clockwise) around the shape/group centroid.",
            ),
            ToolParam(
                "prompt",
                "string",
                "Natural-language post-drawing edit instruction for action='refine' (Vision inspects the current finished drawing and applies surgical patches).",
            ),
            ToolParam(
                "question",
                "string",
                "Visual question about the finished drawing for action='inspect' (e.g. check alignment, describe what's drawn, spot overlaps/errors).",
            ),
            ToolParam(
                "scale_factor",
                "number",
                "Uniform scale factor around shape/group center for action='scale' (e.g. 1.25 to enlarge 25%, 0.8 to shrink 20%; clamped 0.1..5.0).",
            ),
            ToolParam(
                "patches_json",
                "string",
                'JSON array of surgical patch objects applied atomically in ONE undoable step for action=\'batch\': [{"op":"move|scale|rotate|restyle|delete|add|replace_all", ...}].',
            ),
            ToolParam("dx", "number", "Relative horizontal delta in 0..1000 coordinates for action='move'."),
            ToolParam("dy", "number", "Relative vertical delta in 0..1000 coordinates for action='move'."),
            ToolParam("x", "number", "Absolute target X coordinate (0..1000) for action='move'."),
            ToolParam("y", "number", "Absolute target Y coordinate (0..1000) for action='move'."),
            ToolParam("color", "string", "New color name or #RRGGBB hex for action='restyle'."),
            ToolParam("brush", "string", "New brush style for action='restyle'.", enum=list(VALID_BRUSHES)),
            ToolParam("stroke_width", "number", "New stroke width (1..64) for action='restyle'."),
            ToolParam("opacity", "number", "New opacity (0.05..1.0) for action='restyle'."),
            ToolParam("rotation", "number", "Absolute rotation angle in degrees for action='rotate' or action='restyle'."),
            ToolParam("fill", "string", "Fill toggle ('true'/'false') or fill color for action='restyle'."),
            ToolParam("text", "string", "Updated text/label content for action='restyle'."),
            ToolParam("shapes_json", "string", "JSON array/object of new shape(s) to add when action='add'."),
            ToolParam("window_id", "string", "Optional floating Image Canvas window_id."),
            ToolParam("overlay_id", "string", "Optional live screen visual overlay_id."),
        ],
    )

    def __init__(
        self,
        visual_manager: VisualOverlayManager | None = None,
        canvas_manager: Any | None = None,
    ) -> None:
        self._visual_manager = visual_manager
        self._canvas_manager = canvas_manager

    def _resolve_managers(self, ctx: ToolContext) -> tuple[VisualOverlayManager | None, Any | None]:
        vm = self._visual_manager or getattr(ctx.orchestrator, "visual_manager", None)
        cm = self._canvas_manager or ctx.image_canvas_manager or getattr(ctx.orchestrator, "image_canvas_manager", None)
        return vm, cm

    def _choose_target(
        self,
        raw_target: str,
        action: str,
        shape_id: str,
        window_id: str | None,
        overlay_id: str | None,
        vm: VisualOverlayManager | None,
        cm: Any | None,
    ) -> str:
        t = str(raw_target or "auto").strip().lower()
        if t in ("screen", "image_window"):
            return t
        if action == "promote_to_window":
            return "screen"
        if window_id:
            return "image_window"
        if overlay_id:
            return "screen"

        if action == "restore":
            has_screen_arch = bool(vm is not None and vm.has_archived_drawing)
            has_canvas_arch = bool(cm is not None and getattr(cm, "has_closed_snapshot", False))
            if has_canvas_arch and not has_screen_arch:
                return "image_window"
            if has_screen_arch and not has_canvas_arch:
                return "screen"
            if has_screen_arch and has_canvas_arch:
                c_ts = int(getattr(cm, "last_closed_at_ms", 0) or 0)
                s_ts = int(getattr(vm, "last_archived_at_ms", 0) or 0)
                return "image_window" if c_ts > s_ts else "screen"
            return "screen"

        sess = cm.get_session(None) if cm is not None else None
        ov = vm.get_latest_draw_overlay(None) if vm is not None else None
        if sess is not None and ov is None:
            return "image_window"
        if ov is not None and sess is None:
            return "screen"
        if sess is not None and ov is not None:
            if shape_id and shape_id.lower() not in ("all", "*", "_all"):
                sid_l = shape_id.lower()
                in_canvas = any(str(s.get("id") or "").lower() == sid_l for s in sess.vector_layers)
                in_screen = any(str(s.get("id") or "").lower() == sid_l for s in (ov.get("shapes") or []))
                if in_canvas and not in_screen:
                    return "image_window"
                if in_screen and not in_canvas:
                    return "screen"
            if int(sess.updated_at_ms or 0) >= int(ov.get("created_at_ms") or 0):
                return "image_window"
            return "screen"
        return "screen"

    async def _build_screen_composite_jpeg(
        self,
        ov: dict[str, Any],
        purpose: str,
        *,
        vm: VisualOverlayManager | None = None,
        prompt: str = "",
    ) -> tuple[bytes | None, str | None]:
        mon_idx = int(ov.get("monitor_index") or 0)
        mon_sel = str(mon_idx) if mon_idx >= 1 else "primary"
        force_rescan = bool(prompt and _RESCAN_PROMPT_RE.search(prompt))
        base_jpg: bytes | None = None

        if vm is not None and not force_rescan:
            fg_title = await asyncio.to_thread(get_foreground_window_title)
            if is_window_privacy_protected(fg_title):
                return None, f"{purpose} blocked by Jarvis Privacy Shield on sensitive window '{fg_title}'."
            base_jpg = vm.get_cached_clean_bg(
                fg_window_title=fg_title,
                monitor_index=mon_idx,
                ttl_ms=CLEAN_BG_CACHE_TTL_MS,
            )

        if base_jpg is None:
            fg_title = await asyncio.to_thread(get_foreground_window_title)
            captures, cap_err = await _capture_protected_screens(
                mon_sel,
                purpose,
                max_width=CLEAN_BG_CACHE_MAX_WIDTH,
            )
            if cap_err or not captures:
                return None, cap_err or "Could not capture screen for post-drawing inspection."

            base_jpg = captures[0][1]
            if mon_idx >= 1:
                for lbl, jpg in captures:
                    if _extract_monitor_index_from_label(lbl) == mon_idx:
                        base_jpg = jpg
                        break
            if vm is not None and base_jpg:
                await asyncio.to_thread(
                    vm.set_cached_clean_bg,
                    base_jpg,
                    fg_window_title=fg_title,
                    monitor_index=mon_idx,
                )

        shapes = list(ov.get("shapes") or [])
        default_brush = str(ov.get("brush") or "marker")

        def _compose() -> bytes | None:
            try:
                base_img = Image.open(io.BytesIO(base_jpg)).convert("RGB")
            except Exception:
                return None
            from .image_canvas import render_vector_layers_onto_image

            comp, _ = render_vector_layers_onto_image(base_img, shapes, default_brush=default_brush)
            return _encode_composite_with_ticks_jpeg(
                comp,
                max_width=CLEAN_BG_CACHE_MAX_WIDTH,
                quality=CLEAN_BG_CACHE_JPEG_QUALITY,
            )

        jpg_out = await asyncio.to_thread(_compose)
        if not jpg_out:
            return None, "Could not composite active drawing onto captured screen image."
        return jpg_out, None

    async def _run_vision_refine(
        self,
        *,
        target: str,
        prompt: str,
        shapes: list[dict[str, Any]],
        composite_jpg: bytes,
        surface_label: str,
        ctx: ToolContext,
        apply_fn: Callable[[list[dict[str, Any]]], Awaitable[tuple[dict[str, Any] | None, list[str], str | None]]],
        vm: VisualOverlayManager | None = None,
        overlay_id: str | None = None,
        complexity: str = "auto",
    ) -> ToolResult:
        if not ctx.settings_store.current.gemini_api_key.strip():
            return ToolResult.fail("Gemini API key is required for Vision-guided modify_drawing(action='refine').")

        comp_norm = str(complexity or "auto").strip().lower()
        is_complex_refine = comp_norm in ("complex", "frontier") or bool(_REFINE_COMPLEX_RE.search(prompt or ""))
        if is_complex_refine:
            route = route_model_for_task(
                prompt,
                ctx.settings_store.current,
                task_kind="draw",
                requested_complexity="frontier" if comp_norm == "frontier" else "complex",
            )
            refine_model = route.model
            refine_thinking = "LOW"
        else:
            refine_model = FAST_VISION_MODEL
            is_simple_tweak = bool(_REFINE_MINIMAL_TWEAK_RE.search(prompt or "")) and not bool(
                _REFINE_REDESIGN_RE.search(prompt or "")
            )
            refine_thinking = "MINIMAL" if is_simple_tweak else "LOW"

        client = _build_routed_gemini_client(ctx, refine_model, refine_thinking)
        vision_prompt = build_post_edit_refine_prompt(prompt, shapes, surface_label=surface_label)

        if target == "screen" and vm is not None and overlay_id:
            await vm.finish_streaming_overlay(overlay_id, streaming_status="refining")
        try:
            raw_resp = await _invoke_vision_artist(
                client,
                [(f"Current {surface_label.title()} Composite", composite_jpg)],
                vision_prompt,
                "You are J.A.R.V.I.S. Post-Drawing Vision Refinement Editor. Return strictly valid single-line JSON only.",
                max_output_tokens=2048,
                response_mime_type="application/json",
            )
        except Exception as exc:
            return ToolResult.fail(f"Vision refinement failed ({refine_model}): {exc}")
        finally:
            if target == "screen" and vm is not None and overlay_id:
                await vm.finish_streaming_overlay(overlay_id, streaming_status="")

        parsed = _parse_json_object(raw_resp)
        vision_note = ""
        if parsed is not None:
            vision_note = str(parsed.get("summary") or parsed.get("issues") or "").strip()
            patches = _parse_patches_payload(parsed)
        else:
            patches = _parse_patches_payload(raw_resp)

        if not patches:
            return ToolResult.fail(
                f"Vision refinement ({refine_model}) returned no applicable shape patches for '{prompt[:80]}'."
            )

        updated_obj, applied, err = await apply_fn(patches)
        if err or updated_obj is None:
            return ToolResult.fail(err or "Could not apply Vision refinement patches.")

        updated_shapes = (
            updated_obj.get("vector_layers")
            if target == "image_window"
            else updated_obj.get("shapes")
        ) or []
        brief = summarize_shapes_brief(updated_shapes, limit=24)
        note_part = f" ({vision_note})" if vision_note else ""
        key_name = "canvas" if target == "image_window" else "overlay"
        return ToolResult.ok(
            f"Refined {surface_label} via {refine_model}: {', '.join(applied)}{note_part}. Shapes: {brief}.",
            data={
                "target": target,
                key_name: updated_obj,
                "applied": applied,
                "model_used": refine_model,
                "thinking_level": refine_thinking,
                "summary": vision_note or None,
                "shape_ids": [str(s.get("id") or "") for s in updated_shapes],
            },
        )

    async def _run_vision_inspect(
        self,
        *,
        target: str,
        question: str,
        shapes: list[dict[str, Any]],
        composite_jpg: bytes,
        surface_label: str,
        ctx: ToolContext,
    ) -> ToolResult:
        if not ctx.settings_store.current.gemini_api_key.strip():
            return ToolResult.fail("Gemini API key is required for modify_drawing(action='inspect').")

        route = route_model_for_task(
            question,
            ctx.settings_store.current,
            task_kind="draw",
        )
        client = _build_routed_gemini_client(ctx, route.model, "LOW")
        inspect_prompt = build_post_edit_inspect_prompt(question, shapes, surface_label=surface_label)
        try:
            answer = await _invoke_vision_artist(
                client,
                [(f"Finished {surface_label.title()} Composite", composite_jpg)],
                inspect_prompt,
                "You are J.A.R.V.I.S. Drawing Visual Inspector. Give a concise, accurate critique referencing shape IDs.",
                max_output_tokens=2048,
            )
        except Exception as exc:
            return ToolResult.fail(f"Drawing inspection failed ({route.model}): {exc}")

        brief = summarize_shapes_brief(shapes, limit=24)
        return ToolResult.ok(
            f"Visual Inspection ({surface_label}, {route.model}): {answer.strip()}\nShapes: {brief}.",
            data={
                "target": target,
                "analysis": answer.strip(),
                "model_used": route.model,
                "shape_ids": [str(s.get("id") or "") for s in shapes],
            },
        )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        action = str(args.get("action") or "").strip().lower()
        if action not in VALID_MODIFY_ACTIONS:
            return ToolResult.fail(
                f"Unknown modify_drawing action '{action}'. Expected one of: {', '.join(VALID_MODIFY_ACTIONS)}."
            )

        vm, cm = self._resolve_managers(ctx)
        window_id = str(args.get("window_id") or "").strip() or None
        overlay_id = str(args.get("overlay_id") or "").strip() or None
        shape_id = str(args.get("shape_id") or "").strip()

        target = self._choose_target(
            str(args.get("target") or "auto"),
            action,
            shape_id,
            window_id,
            overlay_id,
            vm,
            cm,
        )

        # --- Promote Screen Drawing -> Floating Image Canvas Window ---
        if action == "promote_to_window":
            if vm is None or cm is None:
                return ToolResult.fail("Both visual overlay and image canvas managers are required to promote a drawing.")
            meta, err = await promote_screen_drawing_to_window(vm, cm, overlay_id=overlay_id)
            if err or meta is None:
                return ToolResult.fail(err or "Could not promote screen drawing to floating window.")
            shapes_note = summarize_shapes_brief(meta.get("vector_layers") or [])
            return ToolResult.ok(
                f"Promoted screen drawing into floating Image Canvas '{meta['title']}' "
                f"(window_id={meta['window_id']}, {meta.get('vector_count', 0)} live vector shape(s): {shapes_note}).",
                data={"canvas": meta, "target": "image_window", "promoted": True},
            )

        # --- Restore Recently Dismissed/Expired/Closed Drawing ---
        if action == "restore":
            if target == "image_window":
                if cm is None:
                    return ToolResult.fail("Image Canvas manager is not initialized.")
                meta = await cm.restore_last_closed()
                if meta is None:
                    return ToolResult.fail("No recently closed floating Image Canvas available to restore.")
                brief = summarize_shapes_brief(meta.get("vector_layers") or [])
                return ToolResult.ok(
                    f"Restored floating Image Canvas '{meta['title']}' (window_id={meta['window_id']}, "
                    f"{meta.get('vector_count', 0)} vector shape(s): {brief}).",
                    data={"target": "image_window", "canvas": meta, "restored": True},
                )
            if vm is None:
                return ToolResult.fail("Visual overlay manager is not initialized.")
            restored_ov = await vm.restore_last_drawing()
            if restored_ov is None:
                return ToolResult.fail("No recently dismissed or expired screen drawing available to restore.")
            brief = summarize_shapes_brief(restored_ov.get("shapes") or [])
            return ToolResult.ok(
                f"Restored screen drawing '{restored_ov['id']}' ({len(restored_ov.get('shapes') or [])} shape(s): {brief}).",
                data={"target": "screen", "overlay": restored_ov, "restored": True},
            )

        # --- Image Canvas Target ---
        if target == "image_window":
            if cm is None:
                return ToolResult.fail("Image Canvas manager is not initialized.")
            sess = cm.get_session(window_id)
            if sess is None:
                return ToolResult.fail("No open floating Image Canvas window found.")
            wid = sess.window_id

            if action == "list_shapes":
                layers = sess.vector_layers
                if not layers:
                    return ToolResult.ok(
                        f"Image Canvas '{sess.title}' ({wid}) currently has 0 editable vector layers.",
                        data={"target": "image_window", "window_id": wid, "shapes": []},
                    )
                brief = summarize_shapes_brief(layers, limit=48)
                return ToolResult.ok(
                    f"Image Canvas '{sess.title}' ({wid}) has {len(layers)} editable vector shape(s): {brief}.",
                    data={"target": "image_window", "window_id": wid, "shapes": copy.deepcopy(layers)},
                )

            if action == "undo":
                ok, meta, msg = await cm.undo(wid)
                return ToolResult.ok(msg, data={"target": "image_window", "canvas": meta, "undid": ok}) if meta else ToolResult.fail(msg)

            if action == "redo":
                ok, meta, msg = await cm.redo(wid)
                return ToolResult.ok(msg, data={"target": "image_window", "canvas": meta, "redid": ok}) if meta else ToolResult.fail(msg)

            if action in ("pin", "unpin"):
                meta, err = await cm.update_bounds(wid, pinned=(action == "pin"), broadcast=True)
                if err or meta is None:
                    return ToolResult.fail(err or "Could not update canvas pin state.")
                return ToolResult.ok(
                    f"{'Pinned' if action == 'pin' else 'Unpinned'} floating Image Canvas '{meta['title']}' ({wid}).",
                    data={"target": "image_window", "canvas": meta},
                )

            if action == "batch":
                patches = _parse_patches_payload(args.get("patches_json") if args.get("patches_json") is not None else args.get("patches"))
                if not patches:
                    return ToolResult.fail("action='batch' requires 'patches_json' containing a non-empty JSON array of shape patches.")
                meta, applied, err = await cm.modify_shapes(wid, patches)
                if err or meta is None:
                    return ToolResult.fail(err or "Could not apply batch patches to canvas drawing.")
                brief = summarize_shapes_brief(meta.get("vector_layers") or [])
                return ToolResult.ok(
                    f"Applied batch edits to canvas '{meta['title']}' ({wid}): {', '.join(applied)}. Shapes: {brief}.",
                    data={"target": "image_window", "canvas": meta, "applied": applied},
                )

            if action == "refine":
                prompt_val = str(args.get("prompt") or "").strip()
                if not prompt_val:
                    return ToolResult.fail("action='refine' requires a non-empty 'prompt' describing the post-drawing edit.")
                comp_jpg = await asyncio.to_thread(_encode_composite_with_ticks_jpeg, sess.rendered_image())
                return await self._run_vision_refine(
                    target="image_window",
                    prompt=prompt_val,
                    shapes=copy.deepcopy(sess.vector_layers),
                    composite_jpg=comp_jpg,
                    surface_label=f"image canvas '{sess.title}'",
                    ctx=ctx,
                    apply_fn=lambda patches: cm.modify_shapes(wid, patches),
                )

            if action == "inspect":
                q_val = str(args.get("question") or args.get("prompt") or "").strip() or (
                    "Inspect this finished canvas drawing: describe what is drawn, check alignment with the image, and spot any issues."
                )
                comp_jpg = await asyncio.to_thread(_encode_composite_with_ticks_jpeg, sess.rendered_image())
                return await self._run_vision_inspect(
                    target="image_window",
                    question=q_val,
                    shapes=copy.deepcopy(sess.vector_layers),
                    composite_jpg=comp_jpg,
                    surface_label=f"image canvas '{sess.title}'",
                    ctx=ctx,
                )

            patch = self._build_patch_from_args(action, args)
            if patch is None:
                return ToolResult.fail(f"Action '{action}' requires valid parameters (e.g. shape_id, scale_factor, or shapes_json).")
            meta, applied, err = await cm.modify_shapes(wid, [patch])
            if err or meta is None:
                return ToolResult.fail(err or "Could not modify canvas drawing.")
            brief = summarize_shapes_brief(meta.get("vector_layers") or [])
            return ToolResult.ok(
                f"Modified canvas '{meta['title']}' ({wid}): {', '.join(applied)}. Shapes: {brief}.",
                data={"target": "image_window", "canvas": meta, "applied": applied},
            )

        # --- Screen Overlay Target ---
        if vm is None:
            return ToolResult.fail("Visual overlay manager is not initialized.")

        # Silently auto-restore a <5m archived screen drawing on edit actions!
        auto_restored = False
        if action in _AUTO_RESTORE_EDIT_ACTIONS:
            ov_active, auto_restored = await vm.ensure_active_or_auto_restore(overlay_id)
            if auto_restored and ov_active is not None and not overlay_id:
                overlay_id = str(ov_active.get("id") or "") or None

        if action == "list_shapes":
            ov = vm.get_latest_draw_overlay(overlay_id)
            if ov is None:
                return ToolResult.ok(
                    "No active screen drawing overlay found.",
                    data={"target": "screen", "shapes": []},
                )
            shapes = ov.get("shapes") or []
            brief = summarize_shapes_brief(shapes, limit=48)
            return ToolResult.ok(
                f"Screen overlay '{ov['id']}' has {len(shapes)} shape(s): {brief}.",
                data={"target": "screen", "overlay_id": ov["id"], "shapes": copy.deepcopy(shapes)},
            )

        if action == "undo":
            ok, items, msg = await vm.undo()
            return ToolResult.ok(msg, data={"target": "screen", "undid": ok, "active_count": len(items)})

        if action == "redo":
            ok, items, msg = await vm.redo()
            return ToolResult.ok(msg, data={"target": "screen", "redid": ok, "active_count": len(items)})

        if action in ("pin", "unpin"):
            entry, items, err = await vm.set_pinned(overlay_id, pinned=(action == "pin"))
            if err or entry is None:
                return ToolResult.fail(err or "Could not update screen overlay pin state.")
            return ToolResult.ok(
                f"{'Pinned' if action == 'pin' else 'Unpinned'} screen overlay '{entry['id']}' (duration_sec={entry['duration_sec']}).",
                data={"target": "screen", "overlay": entry, "active_count": len(items), "auto_restored": auto_restored},
            )

        if action == "batch":
            patches = _parse_patches_payload(args.get("patches_json") if args.get("patches_json") is not None else args.get("patches"))
            if not patches:
                return ToolResult.fail("action='batch' requires 'patches_json' containing a non-empty JSON array of shape patches.")
            entry, applied, err = await vm.modify_shapes(overlay_id, patches)
            if err or entry is None:
                return ToolResult.fail(err or "Could not apply batch patches to screen drawing.")
            brief = summarize_shapes_brief(entry.get("shapes") or [])
            return ToolResult.ok(
                f"Applied batch edits to screen overlay '{entry['id']}': {', '.join(applied)}. Shapes: {brief}.",
                data={"target": "screen", "overlay": entry, "applied": applied, "auto_restored": auto_restored},
            )

        if action == "refine":
            prompt_val = str(args.get("prompt") or "").strip()
            if not prompt_val:
                return ToolResult.fail("action='refine' requires a non-empty 'prompt' describing the post-drawing edit.")
            ov = vm.get_latest_draw_overlay(overlay_id)
            if ov is None:
                return ToolResult.fail(
                    "No active screen drawing overlay found to refine (call modify_drawing(action='restore') if it recently closed)."
                )
            comp_jpg, comp_err = await self._build_screen_composite_jpeg(
                ov,
                "Post-drawing visual refinement",
                vm=vm,
                prompt=prompt_val,
            )
            if comp_err or not comp_jpg:
                return ToolResult.fail(comp_err or "Could not capture screen composite for refinement.")
            ov_id = ov["id"]
            res_ref = await self._run_vision_refine(
                target="screen",
                prompt=prompt_val,
                shapes=copy.deepcopy(ov.get("shapes") or []),
                composite_jpg=comp_jpg,
                surface_label="screen overlay",
                ctx=ctx,
                apply_fn=lambda patches: vm.modify_shapes(ov_id, patches),
                vm=vm,
                overlay_id=ov_id,
                complexity=str(args.get("complexity") or "auto"),
            )
            if res_ref.data is not None and auto_restored:
                res_ref.data["auto_restored"] = True
            return res_ref

        if action == "inspect":
            q_val = str(args.get("question") or args.get("prompt") or "").strip() or (
                "Inspect this finished screen drawing: describe what is drawn, check alignment with the screen, and spot any issues."
            )
            ov = vm.get_latest_draw_overlay(overlay_id)
            if ov is None:
                return ToolResult.fail(
                    "No active screen drawing overlay found to inspect (call modify_drawing(action='restore') if it recently closed)."
                )
            comp_jpg, comp_err = await self._build_screen_composite_jpeg(
                ov,
                "Post-drawing visual inspection",
                vm=vm,
                prompt=q_val,
            )
            if comp_err or not comp_jpg:
                return ToolResult.fail(comp_err or "Could not capture screen composite for inspection.")
            return await self._run_vision_inspect(
                target="screen",
                question=q_val,
                shapes=copy.deepcopy(ov.get("shapes") or []),
                composite_jpg=comp_jpg,
                surface_label="screen overlay",
                ctx=ctx,
            )

        patch = self._build_patch_from_args(action, args)
        if patch is None:
            return ToolResult.fail(f"Action '{action}' requires valid parameters (e.g. shape_id, group, shape_ids, scale_factor, angle_deg, or shapes_json).")
        entry, applied, err = await vm.modify_shapes(overlay_id, [patch])
        if err or entry is None:
            return ToolResult.fail(err or "Could not modify screen drawing.")
        brief = summarize_shapes_brief(entry.get("shapes") or [])
        return ToolResult.ok(
            f"Modified screen overlay '{entry['id']}': {', '.join(applied)}. Shapes: {brief}.",
            data={"target": "screen", "overlay": entry, "applied": applied, "auto_restored": auto_restored},
        )

    @staticmethod
    def _build_patch_from_args(action: str, args: dict[str, Any]) -> dict[str, Any] | None:
        shape_id = str(args.get("shape_id") or "").strip()
        shape_ids = args.get("shape_ids")
        group = str(args.get("group") or "").strip()
        has_selector = bool(shape_id or group or (shape_ids is not None and str(shape_ids).strip()))

        def _attach_selectors(patch: dict[str, Any], *, default_all: bool = False) -> dict[str, Any]:
            if shape_id:
                patch["shape_id"] = shape_id
            elif default_all and not group and not (shape_ids is not None and str(shape_ids).strip()):
                patch["shape_id"] = "all"
            if shape_ids is not None and str(shape_ids).strip():
                patch["shape_ids"] = shape_ids
            if group:
                patch["group"] = group
            return patch

        if action == "delete":
            if not has_selector:
                return None
            return _attach_selectors({"action": "delete"})
        if action == "move":
            if not has_selector:
                return None
            return _attach_selectors(
                {
                    "action": "move",
                    "dx": _coerce_float(args.get("dx")),
                    "dy": _coerce_float(args.get("dy")),
                    "x": _coerce_float(args.get("x")),
                    "y": _coerce_float(args.get("y")),
                }
            )
        if action == "scale":
            sf = _coerce_float(
                args.get("scale_factor")
                if args.get("scale_factor") is not None
                else args.get("factor")
                if args.get("factor") is not None
                else args.get("scale")
            )
            if sf is None or sf <= 0.0:
                return None
            return _attach_selectors({"action": "scale", "scale_factor": sf}, default_all=True)
        if action == "rotate":
            ang = _coerce_float(
                args.get("angle_deg")
                if args.get("angle_deg") is not None
                else args.get("degrees")
                if args.get("degrees") is not None
                else args.get("angle")
            )
            abs_rot = _coerce_float(args.get("rotation"))
            if ang is None and abs_rot is None:
                return None
            patch_r: dict[str, Any] = {"action": "rotate"}
            if ang is not None:
                patch_r["angle_deg"] = ang
            if abs_rot is not None:
                patch_r["rotation"] = abs_rot
            return _attach_selectors(patch_r, default_all=True)
        if action == "restyle":
            if not has_selector:
                return None
            patch: dict[str, Any] = _attach_selectors({"action": "restyle"})
            for k in ("color", "brush", "stroke_width", "opacity", "rotation", "text", "label", "title", "arrow_head"):
                if args.get(k) is not None:
                    patch[k] = args[k]
            if args.get("fill") is not None:
                patch["fill"] = _normalize_fill_value(args["fill"])
            return patch
        if action == "add":
            raw_shapes = args.get("shapes_json") if args.get("shapes_json") is not None else args.get("shapes")
            parsed = parse_draw_shapes(raw_shapes, default_brush=str(args.get("brush") or "marker"))
            if not parsed:
                return None
            return {"action": "add", "shapes": parsed}
        return None


def visual_overlay_tools(manager: VisualOverlayManager) -> list[JarvisTool]:
    return [
        DrawOnScreenTool(manager),
        AddTextBoxTool(manager),
        ProjectOnScreenTool(manager),
        DismissVisualOverlayTool(manager),
    ]
