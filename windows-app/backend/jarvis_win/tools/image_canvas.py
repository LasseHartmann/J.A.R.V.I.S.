"""
J.A.R.V.I.S. v6.0.0 — Floating Movable & Resizable Image Canvas Studio Backend.

Provides:
  - ImageCanvasSession & ImageCanvasManager: thread-safe / async-safe multi-window image
    editing studio (up to 4 concurrent floating windows, 20-step undo/redo stacks preserving
    `(raster_base, vector_layers)` snapshots, original PIL image preservation, non-destructive
    semantic vector layers, monotonic revision counter, bounds tracking, and /ws/ui broadcast).
  - 2x Anti-Aliased Vector Supersampling renderer (`render_vector_layers_onto_image`):
      * 8 Studio Brushes: marker, highlighter, pen, neon, pencil (graphite grain),
        airbrush (soft feathered spray), calligraphy (angled chisel nib), eraser
      * Rich Primitives: freehand (12% tapered ribbons), line, arrow (single/double/hollow/dot),
        rect, rounded_rect, circle, ellipse, text, textbox (5 styles), svg_path (full Bézier),
        callout (speech/thought bubble), polygon, star, bracket/brace (curly/square), badge_icon
      * Styling: opacity, rotation, linear/radial fill_gradient, drop shadow, dashed
  - Calibration-Grid Vision Grounding + 2-Pass Visual Self-Verification ("Draw -> Inspect -> Refine")
  - Hybrid AI Generative Paint Mode (`op: "ai_paint"` / `mode: "paint"` or auto-detected)
  - 3 AI Tools: capture_image_window, edit_image_window, control_image_window
"""

from __future__ import annotations

import asyncio
import copy
import datetime
import inspect
import io
import json
import logging
import math
import os
import re
import threading
import time
import uuid
from pathlib import Path
from typing import Any, Awaitable, Callable

import numpy as np
from PIL import Image, ImageDraw, ImageEnhance, ImageFilter, ImageFont, ImageOps

from ..agent.model_router import route_model_for_task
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
    build_bracket_polyline,
    build_tapered_ribbon_polygon,
    build_verification_prompt,
    coerce_optional_bool,
    compute_shape_bbox_norm,
    ensure_semantic_shape_ids,
    normalize_fill_gradient,
    overlay_calibration_grid_jpeg,
    overlay_calibration_grid_pil,
    parse_svg_path_to_subpaths,
    parse_verification_response,
    point_near_shape_norm,
    regular_polygon_points,
    should_verify_drawing,
    star_polygon_points,
    summarize_shapes_brief,
)
from .telemetry import get_foreground_window_title
from .windows_camera import capture_camera_jpegs_sync
from .windows_vision import (
    capture_monitors_jpeg_sync,
    is_desktop_interactive,
    is_window_privacy_protected,
)

log = logging.getLogger("jarvis.image_canvas")

MAX_CANVAS_WINDOWS = 4
MAX_HISTORY_STEPS = 20
MAX_OPERATIONS_PER_CALL = 96
MAX_SUPERSAMPLE_EDGE_PX = 3200
VALID_STREAMING_STATUSES: tuple[str, ...] = ("", "scanning", "drawing", "refining")
STREAM_COALESCE_INTERVAL_SEC = 0.045
CANVAS_VISION_MAX_WIDTH = 1024
CANVAS_VISION_JPEG_QUALITY = 74

DEFAULT_WINDOW_WIDTH = 460
DEFAULT_WINDOW_HEIGHT = 360
MIN_WINDOW_WIDTH = 280
MIN_WINDOW_HEIGHT = 230
MAX_WINDOW_WIDTH = 1400
MAX_WINDOW_HEIGHT = 1000

VALID_SOURCES: tuple[str, ...] = ("camera", "screen")
VALID_POSITIONS: tuple[str, ...] = (
    "top_right",
    "top_left",
    "bottom_right",
    "bottom_left",
    "center",
)
VALID_SIZE_PRESETS: dict[str, tuple[int, int]] = {
    "small": (360, 290),
    "medium": (480, 380),
    "large": (680, 520),
}
VALID_TEXTBOX_STYLES: tuple[str, ...] = ("glass", "paper", "sticky", "transparent", "outline")
VALID_COMPLEXITY_CHOICES: tuple[str, ...] = ("auto", "simple", "complex", "frontier")
VALID_EDIT_MODES: tuple[str, ...] = ("auto", "vector", "paint")
VALID_CONTROL_ACTIONS: tuple[str, ...] = (
    "move",
    "resize",
    "undo",
    "redo",
    "reset",
    "save",
    "inspect",
    "close",
    "close_all",
)

NAMED_COLORS_RGB: dict[str, tuple[int, int, int]] = {
    "theme": (240, 180, 76),
    "amber": (240, 180, 76),
    "gold": (240, 180, 76),
    "cyan": (56, 189, 248),
    "sky": (56, 189, 248),
    "emerald": (52, 211, 153),
    "green": (34, 197, 94),
    "red": (248, 113, 113),
    "crimson": (220, 38, 38),
    "yellow": (253, 224, 71),
    "pink": (244, 114, 182),
    "magenta": (232, 121, 249),
    "purple": (168, 85, 247),
    "orange": (251, 146, 60),
    "white": (244, 244, 245),
    "black": (15, 23, 42),
    "navy": (30, 58, 138),
    "blue": (37, 99, 235),
    "gray": (148, 163, 184),
    "grey": (148, 163, 184),
    "slate": (51, 65, 85),
}

BRUSH_DEFAULT_WIDTHS: dict[str, float] = dict(BRUSH_DEFAULT_STROKE_WIDTHS)

_HEX_COLOR_RE = re.compile(r"^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")
_CODE_FENCE_RE = re.compile(r"^\s*```(?:json)?\s*|\s*```\s*$", re.IGNORECASE)
_INVALID_FILENAME_RE = re.compile(r'[<>:"/\\|?*\x00-\x1f]+')
_ASPECT_RE = re.compile(r"^\s*(\d+(?:\.\d+)?)\s*[:/xX]\s*(\d+(?:\.\d+)?)\s*$")
_AI_PAINT_PROMPT_HINT_RE = re.compile(
    r"\b(?:"
    r"photorealistic|photo[\s-]realistic|watercolor|watercolour|oil\s+painting|acrylic\s+painting|"
    r"inpaint|repaint|re-paint|outpaint|turn\s+this\s+sketch\s+into|transform\s+into\s+a?\s*(?:photo|painting|watercolor|oil|anime|3d|cinematic)|"
    r"render\s+(?:this\s+)?as\s+a?\s*(?:photo|painting|3d)|generative\s+paint|ai\s+paint|"
    r"fotorealistisch|aquarell|[oö]lgem[aä]lde|gem[aä]lde|übermale|uebermale"
    r")\b",
    re.IGNORECASE,
)

_DRAW_SHAPE_OPS: frozenset[str] = frozenset(
    {
        "freehand",
        "stroke",
        "polyline",
        "scribble",
        "line",
        "arrow",
        "rect",
        "rectangle",
        "box",
        "rounded_rect",
        "circle",
        "ellipse",
        "oval",
        "text",
        "label",
        "textbox",
        "text_box",
        "sticky",
        "sticky_note",
        "svg_path",
        "path",
        "callout",
        "speech_bubble",
        "thought_bubble",
        "polygon",
        "star",
        "bracket",
        "brace",
        "badge_icon",
        "badge",
        "stamp",
    }
)


def _clamp(val: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, float(val)))


def _coerce_float(val: Any, default: float | None = None) -> float | None:
    if val is None or val == "":
        return default
    try:
        return float(val)
    except (TypeError, ValueError):
        return default


def _coerce_int(val: Any, default: int | None = None) -> int | None:
    f = _coerce_float(val)
    if f is None:
        return default
    return int(round(f))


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


def _parse_color_rgba(raw: Any, default: tuple[int, int, int, int] = (240, 180, 76, 255)) -> tuple[int, int, int, int]:
    """Parses a named color, #RGB/#RRGGBB/#RRGGBBAA hex string, or RGB/RGBA tuple."""
    if raw is None:
        return default
    if isinstance(raw, (list, tuple)) and len(raw) >= 3:
        r = int(_clamp(_coerce_float(raw[0], default[0]) or 0, 0, 255))
        g = int(_clamp(_coerce_float(raw[1], default[1]) or 0, 0, 255))
        b = int(_clamp(_coerce_float(raw[2], default[2]) or 0, 0, 255))
        a = int(_clamp(_coerce_float(raw[3], default[3]) or 255, 0, 255)) if len(raw) >= 4 else default[3]
        return (r, g, b, a)
    s = str(raw).strip()
    if not s:
        return default
    low = s.lower()
    if low in NAMED_COLORS_RGB:
        r, g, b = NAMED_COLORS_RGB[low]
        return (r, g, b, default[3])
    if _HEX_COLOR_RE.match(s):
        hx = s[1:]
        if len(hx) == 3:
            r = int(hx[0] * 2, 16)
            g = int(hx[1] * 2, 16)
            b = int(hx[2] * 2, 16)
            return (r, g, b, default[3])
        if len(hx) == 6:
            return (int(hx[0:2], 16), int(hx[2:4], 16), int(hx[4:6], 16), default[3])
        if len(hx) == 8:
            return (int(hx[0:2], 16), int(hx[2:4], 16), int(hx[4:6], 16), int(hx[6:8], 16))
    return default


def _normalize_brush(raw: Any, fallback: str = "marker") -> str:
    clean = str(raw or "").strip().lower()
    if clean in VALID_BRUSHES:
        return clean
    fb = str(fallback or "marker").strip().lower()
    return fb if fb in VALID_BRUSHES else "marker"


def _normalize_textbox_style(raw: Any, fallback: str = "glass") -> str:
    clean = str(raw or "").strip().lower()
    if clean in VALID_TEXTBOX_STYLES:
        return clean
    if clean in ("sticky_note", "note", "yellow_note"):
        return "sticky"
    if clean in ("light", "white", "card", "worksheet"):
        return "paper"
    if clean in ("clear", "none", "bare", "plain"):
        return "transparent"
    if clean in ("border", "bordered", "frame"):
        return "outline"
    return fallback if fallback in VALID_TEXTBOX_STYLES else "glass"


def _load_font(size: int, bold: bool = False) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    px = max(10, min(220, int(size)))
    win_fonts = Path(os.environ.get("WINDIR", r"C:\Windows")) / "Fonts"
    candidates: list[str] = []
    if bold:
        candidates.extend(
            [
                str(win_fonts / "segoeuib.ttf"),
                str(win_fonts / "arialbd.ttf"),
                "segoeuib.ttf",
                "arialbd.ttf",
            ]
        )
    candidates.extend(
        [
            str(win_fonts / "segoeui.ttf"),
            str(win_fonts / "arial.ttf"),
            "segoeui.ttf",
            "arial.ttf",
            "DejaVuSans-Bold.ttf" if bold else "DejaVuSans.ttf",
        ]
    )
    for path in candidates:
        try:
            return ImageFont.truetype(path, px)
        except Exception:
            continue
    try:
        return ImageFont.load_default(size=px)
    except TypeError:
        return ImageFont.load_default()


def _parse_box_norm(raw: Any) -> list[float] | None:
    """Parses a normalized 0..1000 [x1, y1, x2, y2] box from list, tuple, JSON string, or CSV string."""
    vals_raw: list[Any] | None = None
    if isinstance(raw, (list, tuple)) and len(raw) == 4:
        vals_raw = list(raw)
    elif isinstance(raw, str) and raw.strip():
        s = raw.strip()
        try:
            parsed = json.loads(s)
            if isinstance(parsed, list) and len(parsed) == 4:
                vals_raw = parsed
        except Exception:
            parts = [p.strip() for p in s.strip("[]() ").split(",")]
            if len(parts) == 4:
                vals_raw = parts
    if vals_raw is None:
        return None
    nums = [_coerce_float(v) for v in vals_raw]
    if any(n is None for n in nums):
        return None
    x1, y1, x2, y2 = [_clamp(float(n), 0.0, 1000.0) for n in nums]  # type: ignore[arg-type]
    lx1, lx2 = min(x1, x2), max(x1, x2)
    ly1, ly2 = min(y1, y2), max(y1, y2)
    if (lx2 - lx1) < 2.0 or (ly2 - ly1) < 2.0:
        return None
    return [round(lx1, 2), round(ly1, 2), round(lx2, 2), round(ly2, 2)]


def _resolve_pixel_box(op: dict[str, Any], width: int, height: int) -> tuple[int, int, int, int] | None:
    """Resolves a pixel (left, top, right, bottom) box from 0..1000 [x1,y1,x2,y2] or x/y/width/height."""
    raw_box = op.get("box")
    if raw_box is None:
        raw_box = op.get("region_box")
    if raw_box is None:
        raw_box = op.get("region")
    if raw_box is None:
        raw_box = op.get("rect")
    norm = _parse_box_norm(raw_box)
    if norm is not None:
        x1, y1, x2, y2 = norm
    else:
        x = _coerce_float(op.get("x"))
        y = _coerce_float(op.get("y"))
        bw = _coerce_float(op.get("width") if op.get("width") is not None else op.get("w"))
        bh = _coerce_float(op.get("height") if op.get("height") is not None else op.get("h"))
        if x is None or y is None or bw is None or bh is None:
            return None
        x1 = _clamp(x, 0.0, 1000.0)
        y1 = _clamp(y, 0.0, 1000.0)
        x2 = _clamp(x1 + max(2.0, bw), 0.0, 1000.0)
        y2 = _clamp(y1 + max(2.0, bh), 0.0, 1000.0)

    px1 = int(round((x1 / 1000.0) * width))
    py1 = int(round((y1 / 1000.0) * height))
    px2 = int(round((x2 / 1000.0) * width))
    py2 = int(round((y2 / 1000.0) * height))
    px1 = max(0, min(width - 2, px1))
    py1 = max(0, min(height - 2, py1))
    px2 = max(px1 + 2, min(width, px2))
    py2 = max(py1 + 2, min(height, py2))
    return (px1, py1, px2, py2)


def _norm_pt_to_px(pt: Any, width: int, height: int) -> tuple[float, float] | None:
    if isinstance(pt, (list, tuple)) and len(pt) >= 2:
        x = _coerce_float(pt[0])
        y = _coerce_float(pt[1])
    elif isinstance(pt, dict):
        x = _coerce_float(pt.get("x"))
        y = _coerce_float(pt.get("y"))
    else:
        return None
    if x is None or y is None:
        return None
    return (_clamp(x, 0.0, 1000.0) * width / 1000.0, _clamp(y, 0.0, 1000.0) * height / 1000.0)


def _smooth_polyline(pts: list[tuple[float, float]], closed: bool = False) -> list[tuple[float, float]]:
    """Applies lightweight Chaikin corner-cutting smoothing for hand-drawn freehand strokes."""
    if len(pts) < 3:
        return pts
    cur = list(pts)
    for _ in range(2):
        nxt: list[tuple[float, float]] = []
        n = len(cur)
        if closed:
            for i in range(n):
                p0 = cur[i]
                p1 = cur[(i + 1) % n]
                nxt.append((0.75 * p0[0] + 0.25 * p1[0], 0.75 * p0[1] + 0.25 * p1[1]))
                nxt.append((0.25 * p0[0] + 0.75 * p1[0], 0.25 * p0[1] + 0.75 * p1[1]))
        else:
            nxt.append(cur[0])
            for i in range(n - 1):
                p0 = cur[i]
                p1 = cur[i + 1]
                nxt.append((0.75 * p0[0] + 0.25 * p1[0], 0.75 * p0[1] + 0.25 * p1[1]))
                nxt.append((0.25 * p0[0] + 0.75 * p1[0], 0.25 * p0[1] + 0.75 * p1[1]))
            nxt.append(cur[-1])
        cur = nxt
    return cur


def _draw_thick_polyline(
    draw: ImageDraw.ImageDraw,
    pts: list[tuple[float, float]],
    color: tuple[int, int, int, int],
    width: int,
    dashed: bool = False,
) -> None:
    if len(pts) < 2:
        return
    w = max(1, int(width))
    r = w / 2.0
    if not dashed:
        draw.line(pts, fill=color, width=w, joint="curve")
        if w >= 3:
            for px, py in pts:
                draw.ellipse((px - r, py - r, px + r, py + r), fill=color)
        return

    dash_len = max(8.0, w * 2.6)
    gap_len = max(6.0, w * 1.8)
    for i in range(len(pts) - 1):
        x1, y1 = pts[i]
        x2, y2 = pts[i + 1]
        seg_len = math.hypot(x2 - x1, y2 - y1)
        if seg_len < 1e-3:
            continue
        dx = (x2 - x1) / seg_len
        dy = (y2 - y1) / seg_len
        dist = 0.0
        while dist < seg_len:
            end_d = min(seg_len, dist + dash_len)
            sx, sy = x1 + dx * dist, y1 + dy * dist
            ex, ey = x1 + dx * end_d, y1 + dy * end_d
            draw.line([(sx, sy), (ex, ey)], fill=color, width=w)
            dist += dash_len + gap_len


def _draw_airbrush_polyline(
    layer: Image.Image,
    pts: list[tuple[float, float]],
    color: tuple[int, int, int, int],
    width: int,
) -> None:
    """Soft feathered airbrush dabbing along a polyline for shading, clouds, and soft glows."""
    if not pts:
        return
    w_img, h_img = layer.size
    spray = Image.new("RGBA", (w_img, h_img), (0, 0, 0, 0))
    sdraw = ImageDraw.Draw(spray)
    rad = max(4.0, width * 0.65)
    dab_alpha = max(18, min(95, int(color[3] * 0.34)))
    dab_col = (color[0], color[1], color[2], dab_alpha)
    step = max(2.5, rad * 0.42)

    if len(pts) == 1:
        px, py = pts[0]
        sdraw.ellipse((px - rad, py - rad, px + rad, py + rad), fill=dab_col)
    else:
        for i in range(len(pts) - 1):
            x1, y1 = pts[i]
            x2, y2 = pts[i + 1]
            seg = math.hypot(x2 - x1, y2 - y1)
            n_dabs = max(1, int(math.ceil(seg / step)))
            for k in range(n_dabs + 1):
                t = k / float(n_dabs)
                px = x1 + (x2 - x1) * t
                py = y1 + (y2 - y1) * t
                sdraw.ellipse((px - rad, py - rad, px + rad, py + rad), fill=dab_col)

    feathered = spray.filter(ImageFilter.GaussianBlur(radius=max(3.0, rad * 0.58)))
    layer.alpha_composite(feathered)


def _apply_pencil_grain(layer: Image.Image) -> Image.Image:
    """Applies deterministic graphite grain modulation to a stroke layer's alpha channel."""
    arr = np.asarray(layer, dtype=np.uint8).copy()
    alpha = arr[:, :, 3]
    if not np.any(alpha):
        return layer
    h, w = alpha.shape
    # Fast deterministic pseudo-random tooth pattern matching paper grain
    yy, xx = np.ogrid[:h, :w]
    grain = ((xx * 37 + yy * 17) ^ (xx * 13 - yy * 29)) & 255
    mask = 0.56 + 0.44 * (grain.astype(np.float32) / 255.0)
    arr[:, :, 3] = np.clip(alpha.astype(np.float32) * mask, 0, 255).astype(np.uint8)
    return Image.fromarray(arr, mode="RGBA")


def _build_gradient_fill_layer(
    size: tuple[int, int],
    mask_l: Image.Image,
    grad: dict[str, Any],
    fallback_alpha: int = 160,
) -> Image.Image:
    """Generates a linear or radial RGBA gradient clipped to `mask_l` (L-mode silhouette)."""
    w, h = size
    c1 = _parse_color_rgba(grad.get("from"), default=(240, 180, 76, fallback_alpha))
    c2 = _parse_color_rgba(grad.get("to"), default=(56, 189, 248, fallback_alpha))
    gtype = str(grad.get("type") or "linear").lower()
    angle_deg = float(grad.get("angle") or 45.0)

    bbox = mask_l.getbbox()
    if bbox is None:
        return Image.new("RGBA", (w, h), (0, 0, 0, 0))
    x1, y1, x2, y2 = bbox
    bw = max(1, x2 - x1)
    bh = max(1, y2 - y1)

    yy, xx = np.mgrid[0:bh, 0:bw].astype(np.float32)
    nx = (xx / max(1.0, bw - 1.0)) * 2.0 - 1.0
    ny = (yy / max(1.0, bh - 1.0)) * 2.0 - 1.0

    if gtype == "radial":
        t = np.clip(np.sqrt(nx * nx + ny * ny) / 1.15, 0.0, 1.0)
    else:
        rad = math.radians(angle_deg)
        proj = nx * math.cos(rad) + ny * math.sin(rad)
        t = np.clip((proj + 1.0) * 0.5, 0.0, 1.0)

    rgba_sub = np.zeros((bh, bw, 4), dtype=np.uint8)
    for ch in range(4):
        v1 = float(c1[ch])
        v2 = float(c2[ch])
        rgba_sub[:, :, ch] = np.clip(v1 * (1.0 - t) + v2 * t, 0, 255).astype(np.uint8)

    mask_sub = np.asarray(mask_l.crop(bbox), dtype=np.float32) / 255.0
    rgba_sub[:, :, 3] = np.clip(rgba_sub[:, :, 3].astype(np.float32) * mask_sub, 0, 255).astype(np.uint8)

    out = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    out.paste(Image.fromarray(rgba_sub, mode="RGBA"), (x1, y1))
    return out


def _wrap_text_lines(
    draw: ImageDraw.ImageDraw,
    text: str,
    font: ImageFont.FreeTypeFont | ImageFont.ImageFont,
    max_width_px: int,
) -> list[str]:
    """Word-wraps multiline text safely to fit inside `max_width_px`."""
    limit = max(36, int(max_width_px))
    lines: list[str] = []
    for para in str(text or "").replace("\r\n", "\n").replace("\r", "\n").split("\n"):
        if not para.strip():
            lines.append("")
            continue
        words = para.split(" ")
        cur = ""
        for word in words:
            cand = f"{cur} {word}".strip() if cur else word
            try:
                tw = draw.textlength(cand, font=font)
            except Exception:
                tw = len(cand) * 8
            if tw <= limit or not cur:
                cur = cand
            else:
                lines.append(cur)
                cur = word
        if cur:
            lines.append(cur)
    return lines or [""]


def normalize_canvas_shape(
    raw: Any,
    *,
    default_brush: str = "marker",
    stagger_index: int = 0,
) -> dict[str, Any] | None:
    """Normalizes a vector shape dict for Image Canvas non-destructive storage and rendering."""
    if not isinstance(raw, dict):
        return None
    sh = copy.deepcopy(raw)
    raw_type = str(sh.get("type") or sh.get("shape") or sh.get("kind") or sh.get("op") or "").strip().lower()
    if raw_type == "path":
        raw_type = "svg_path" if sh.get("d") and not sh.get("points") else "freehand"
    elif raw_type in ("stroke", "polyline", "scribble"):
        raw_type = "freehand"
    elif raw_type in ("rectangle", "box"):
        raw_type = "rect"
    elif raw_type == "oval":
        raw_type = "ellipse"
    elif raw_type == "label":
        raw_type = "text"
    elif raw_type in ("text_box", "sticky", "sticky_note"):
        if raw_type in ("sticky", "sticky_note") and "box_style" not in sh and "style" not in sh:
            sh["box_style"] = "sticky"
        raw_type = "textbox"
    elif raw_type in ("speech_bubble", "thought_bubble"):
        sh.setdefault("bubble_style", "thought" if raw_type == "thought_bubble" else "speech")
        raw_type = "callout"
    elif raw_type == "brace":
        raw_type = "bracket"
        sh.setdefault("style", "curly")
    elif raw_type in ("badge", "stamp"):
        raw_type = "badge_icon"

    if not raw_type or raw_type == "draw":
        return None

    sh["type"] = raw_type
    sh.pop("op", None)
    raw_grp = str(sh.get("group") or "").strip()
    if raw_grp:
        sh["group"] = raw_grp[:48]
    elif "group" in sh:
        sh.pop("group", None)
    brush = _normalize_brush(sh.get("brush"), fallback=default_brush)
    sh["brush"] = brush

    if sh.get("opacity") is not None:
        op_v = _coerce_float(sh.get("opacity"), 1.0)
        sh["opacity"] = round(_clamp(op_v if op_v is not None else 1.0, 0.05, 1.0), 3)
    if sh.get("rotation") is not None:
        rot_v = _coerce_float(sh.get("rotation"), 0.0)
        sh["rotation"] = round((rot_v if rot_v is not None else 0.0) % 360.0, 2)
    if sh.get("fill_gradient") is not None:
        grad = normalize_fill_gradient(sh.get("fill_gradient"))
        if grad is not None:
            sh["fill_gradient"] = grad
        else:
            sh.pop("fill_gradient", None)
    if sh.get("shadow") is not None:
        sh["shadow"] = _coerce_bool(sh.get("shadow"), False)
    if raw_type == "arrow":
        ah = str(sh.get("arrow_head") or "single").strip().lower()
        sh["arrow_head"] = ah if ah in VALID_ARROW_HEADS else "single"
    if raw_type == "callout":
        bs = str(sh.get("bubble_style") or "speech").strip().lower()
        sh["bubble_style"] = bs if bs in VALID_CALLOUT_STYLES else "speech"
    if raw_type == "bracket":
        bst = str(sh.get("style") or "curly").strip().lower()
        sh["style"] = bst if bst in VALID_BRACKET_STYLES else "curly"
        bsd = str(sh.get("side") or "left").strip().lower()
        sh["side"] = bsd if bsd in VALID_BRACKET_SIDES else "left"
    if raw_type == "badge_icon":
        ic = str(sh.get("icon") or "check").strip().lower()
        sh["icon"] = ic if ic in VALID_BADGE_ICONS else "check"

    # Auto-generate polygon/star points when defined via center/radius/sides
    if raw_type in ("polygon", "star") and not (isinstance(sh.get("points"), list) and len(sh["points"]) >= 3):
        cx = _coerce_float(sh.get("x") if sh.get("x") is not None else sh.get("cx"), 500.0) or 500.0
        cy = _coerce_float(sh.get("y") if sh.get("y") is not None else sh.get("cy"), 500.0) or 500.0
        rad = _clamp(_coerce_float(sh.get("radius") if sh.get("radius") is not None else sh.get("r"), 75.0) or 75.0, 6.0, 480.0)
        sides = _coerce_int(sh.get("sides"), 5 if raw_type == "star" else 6) or (5 if raw_type == "star" else 6)
        if raw_type == "star":
            inner_r = _coerce_float(sh.get("inner_radius"))
            sh["points"] = star_polygon_points(cx, cy, rad, inner_r, sides=sides)
        else:
            sh["points"] = regular_polygon_points(cx, cy, rad, sides=sides)
        sh["x"] = round(_clamp(cx, 0.0, 1000.0), 2)
        sh["y"] = round(_clamp(cy, 0.0, 1000.0), 2)
        sh["radius"] = round(rad, 2)
        sh["sides"] = sides

    return sh


def _render_shape_onto_rgba(
    canvas: Image.Image,
    shape: dict[str, Any],
    default_brush: str = "marker",
    *,
    render_scale: float = 1.0,
) -> bool:
    """Renders a single normalized 0..1000 vector shape onto an RGBA canvas (may be 2x supersampled)."""
    raw_type = str(shape.get("type") or shape.get("shape") or shape.get("kind") or shape.get("op") or "").strip().lower()
    if raw_type == "path":
        raw_type = "svg_path" if shape.get("d") and not shape.get("points") else "freehand"
    elif raw_type in ("stroke", "polyline", "scribble"):
        raw_type = "freehand"
    elif raw_type in ("rectangle", "box"):
        raw_type = "rect"
    elif raw_type == "oval":
        raw_type = "ellipse"
    elif raw_type == "label":
        raw_type = "text"
    elif raw_type in ("text_box", "sticky", "sticky_note"):
        if raw_type in ("sticky", "sticky_note") and "box_style" not in shape and "style" not in shape:
            shape = dict(shape, box_style="sticky")
        raw_type = "textbox"
    elif raw_type in ("speech_bubble", "thought_bubble"):
        shape = dict(shape, bubble_style="thought" if raw_type == "thought_bubble" else "speech")
        raw_type = "callout"
    elif raw_type == "brace":
        shape = dict(shape, style=shape.get("style") or "curly")
        raw_type = "bracket"
    elif raw_type in ("badge", "stamp"):
        raw_type = "badge_icon"

    w, h = canvas.size
    eff_w = w / max(1.0, render_scale)
    eff_h = h / max(1.0, render_scale)
    scale = max(0.55, min(eff_w, eff_h) / 600.0) * max(1.0, render_scale)
    brush = _normalize_brush(shape.get("brush"), fallback=default_brush)
    if brush == "eraser":
        return False

    base_rgba = _parse_color_rgba(
        shape.get("color") or shape.get("stroke") or shape.get("text_color") or shape.get("accent_color"),
        default=(240, 180, 76, 255),
    )
    sw_raw = _coerce_float(shape.get("stroke_width") if shape.get("stroke_width") is not None else shape.get("width_px"))
    sw_norm = _clamp(sw_raw if sw_raw is not None else BRUSH_DEFAULT_WIDTHS.get(brush, 7.0), 1.0, 64.0)
    stroke_px = max(1, int(round(sw_norm * scale)))
    dashed = _coerce_bool(shape.get("dashed"), False)
    opacity_val = _clamp(_coerce_float(shape.get("opacity"), 1.0) or 1.0, 0.05, 1.0)
    rotation_deg = _coerce_float(shape.get("rotation"), 0.0) or 0.0
    use_shadow = _coerce_bool(shape.get("shadow"), False)
    fill_gradient = normalize_fill_gradient(shape.get("fill_gradient"))

    fill_raw = shape.get("fill")
    has_fill = fill_gradient is not None
    fill_rgba: tuple[int, int, int, int] = (base_rgba[0], base_rgba[1], base_rgba[2], 105)
    if isinstance(fill_raw, bool):
        has_fill = has_fill or fill_raw
    elif isinstance(fill_raw, str) and fill_raw.strip():
        low_f = fill_raw.strip().lower()
        if low_f in ("true", "1", "yes"):
            has_fill = True
        elif low_f not in ("false", "0", "no", "none", "transparent"):
            has_fill = True
            fill_rgba = _parse_color_rgba(fill_raw, default=(base_rgba[0], base_rgba[1], base_rgba[2], 150))

    if brush == "highlighter":
        stroke_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], min(base_rgba[3], 108))
    elif brush == "marker":
        stroke_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], min(base_rgba[3], 242))
    elif brush == "pencil":
        stroke_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], min(base_rgba[3], 228))
    elif brush == "airbrush":
        stroke_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], min(base_rgba[3], 210))
    else:
        stroke_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], 255)

    layer = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    draw = ImageDraw.Draw(layer)
    drew = False

    def _fill_silhouette_with_gradient(mask_draw_fn: Callable[[ImageDraw.ImageDraw], None], fallback_a: int = 165) -> None:
        if fill_gradient is None:
            return
        mask_img = Image.new("L", (w, h), 0)
        md = ImageDraw.Draw(mask_img)
        mask_draw_fn(md)
        grad_layer = _build_gradient_fill_layer((w, h), mask_img, fill_gradient, fallback_alpha=fallback_a)
        layer.alpha_composite(grad_layer)

    def _draw_label_pill(cx: float, cy: float, label_text: str) -> None:
        clean_lbl = str(label_text or "").strip()[:120]
        if not clean_lbl:
            return
        fnt = _load_font(int(round(14 * scale)), bold=True)
        bbox = draw.textbbox((0, 0), clean_lbl, font=fnt)
        tw = bbox[2] - bbox[0]
        th = bbox[3] - bbox[1]
        pad_x = max(6, int(round(8 * scale)))
        pad_y = max(4, int(round(4 * scale)))
        bx1 = int(_clamp(cx - tw / 2 - pad_x, 4, max(4, w - tw - pad_x * 2 - 4)))
        by1 = int(_clamp(cy - th - pad_y * 2 - 4, 4, max(4, h - th - pad_y * 2 - 4)))
        bx2 = bx1 + tw + pad_x * 2
        by2 = by1 + th + pad_y * 2
        draw.rounded_rectangle(
            (bx1, by1, bx2, by2),
            radius=max(6, int(round(8 * scale))),
            fill=(8, 12, 20, 215),
            outline=(base_rgba[0], base_rgba[1], base_rgba[2], 220),
            width=max(1, int(round(1.5 * scale))),
        )
        draw.text((bx1 + pad_x, by1 + pad_y - bbox[1]), clean_lbl, font=fnt, fill=(244, 247, 251, 255))

    def _draw_arrowhead_at(tip: tuple[float, float], prev: tuple[float, float], head_style: str) -> None:
        ang = math.atan2(tip[1] - prev[1], tip[0] - prev[0])
        if head_style == "dot":
            r_dot = max(4.5 * scale, stroke_px * 1.45)
            draw.ellipse((tip[0] - r_dot, tip[1] - r_dot, tip[0] + r_dot, tip[1] + r_dot), fill=stroke_rgba)
            return
        head_len = max(12.0 * scale, stroke_px * 3.1)
        head_spread = 0.46
        p1 = (tip[0] - head_len * math.cos(ang - head_spread), tip[1] - head_len * math.sin(ang - head_spread))
        p2 = (tip[0] - head_len * math.cos(ang + head_spread), tip[1] - head_len * math.sin(ang + head_spread))
        if head_style == "hollow":
            draw.polygon([tip, p1, p2], fill=(8, 12, 20, 220), outline=stroke_rgba, width=max(2, int(round(stroke_px * 0.7))))
        else:
            draw.polygon([tip, p1, p2], fill=stroke_rgba)

    if raw_type == "freehand":
        raw_pts = shape.get("points")
        pts: list[tuple[float, float]] = []
        if isinstance(raw_pts, list):
            for p in raw_pts[:MAX_DRAW_POINTS]:
                conv = _norm_pt_to_px(p, w, h)
                if conv is not None:
                    pts.append(conv)
        if len(pts) >= 2:
            closed = _coerce_bool(shape.get("closed"), False)
            smooth = _coerce_bool(shape.get("smooth"), True)
            render_pts = _smooth_polyline(pts, closed=closed) if (smooth and len(pts) >= 3) else list(pts)
            if closed and render_pts[0] != render_pts[-1]:
                render_pts.append(render_pts[0])
            if has_fill and len(render_pts) >= 3:
                if fill_gradient is not None:
                    _fill_silhouette_with_gradient(lambda md: md.polygon(render_pts, fill=255))
                else:
                    draw.polygon(render_pts, fill=fill_rgba)
            if brush == "airbrush":
                _draw_airbrush_polyline(layer, render_pts, stroke_rgba, stroke_px)
            elif (
                not closed
                and not dashed
                and brush in ("marker", "pen", "pencil", "calligraphy")
                and len(render_pts) >= 3
            ):
                nib_angle = 38.0 if brush == "calligraphy" else None
                ribbon = build_tapered_ribbon_polygon(
                    render_pts,
                    float(stroke_px),
                    taper_fraction=0.12,
                    calligraphy_angle_deg=nib_angle,
                )
                if len(ribbon) >= 3:
                    draw.polygon(ribbon, fill=stroke_rgba)
                else:
                    _draw_thick_polyline(draw, render_pts, stroke_rgba, stroke_px, dashed=dashed)
            else:
                _draw_thick_polyline(draw, render_pts, stroke_rgba, stroke_px, dashed=dashed)
            if shape.get("label"):
                _draw_label_pill(pts[0][0], pts[0][1], str(shape["label"]))
            drew = True
        elif len(pts) == 1:
            px, py = pts[0]
            if brush == "airbrush":
                _draw_airbrush_polyline(layer, pts, stroke_rgba, stroke_px)
            else:
                rad = max(2.0, stroke_px / 2.0)
                draw.ellipse((px - rad, py - rad, px + rad, py + rad), fill=stroke_rgba)
            drew = True

    elif raw_type in ("line", "arrow"):
        p_from = _norm_pt_to_px(shape.get("from") if shape.get("from") is not None else shape.get("start"), w, h)
        if p_from is None:
            x1, y1 = _coerce_float(shape.get("x1")), _coerce_float(shape.get("y1"))
            if x1 is not None and y1 is not None:
                p_from = _norm_pt_to_px([x1, y1], w, h)
        p_to = _norm_pt_to_px(shape.get("to") if shape.get("to") is not None else shape.get("end"), w, h)
        if p_to is None:
            x2, y2 = _coerce_float(shape.get("x2")), _coerce_float(shape.get("y2"))
            if x2 is not None and y2 is not None:
                p_to = _norm_pt_to_px([x2, y2], w, h)
        if p_from is not None and p_to is not None:
            curve = _clamp(_coerce_float(shape.get("curve"), 0.0) or 0.0, -1.0, 1.0)
            if raw_type == "arrow" and abs(curve) > 0.01:
                mx = (p_from[0] + p_to[0]) / 2.0
                my = (p_from[1] + p_to[1]) / 2.0
                dx = p_to[0] - p_from[0]
                dy = p_to[1] - p_from[1]
                cx = mx - dy * curve * 0.45
                cy = my + dx * curve * 0.45
                curve_pts: list[tuple[float, float]] = []
                steps = 24
                for i in range(steps + 1):
                    t = i / steps
                    mt = 1.0 - t
                    qx = mt * mt * p_from[0] + 2 * mt * t * cx + t * t * p_to[0]
                    qy = mt * mt * p_from[1] + 2 * mt * t * cy + t * t * p_to[1]
                    curve_pts.append((qx, qy))
                if brush == "airbrush":
                    _draw_airbrush_polyline(layer, curve_pts, stroke_rgba, stroke_px)
                else:
                    _draw_thick_polyline(draw, curve_pts, stroke_rgba, stroke_px, dashed=dashed)
                prev_end = curve_pts[-2]
                next_start = curve_pts[1]
            else:
                if brush == "airbrush":
                    _draw_airbrush_polyline(layer, [p_from, p_to], stroke_rgba, stroke_px)
                else:
                    _draw_thick_polyline(draw, [p_from, p_to], stroke_rgba, stroke_px, dashed=dashed)
                prev_end = p_from
                next_start = p_to

            if raw_type == "arrow":
                head_style = str(shape.get("arrow_head") or "single").strip().lower()
                if head_style not in VALID_ARROW_HEADS:
                    head_style = "single"
                _draw_arrowhead_at(p_to, prev_end, head_style)
                if head_style == "double":
                    _draw_arrowhead_at(p_from, next_start, "single")
            if shape.get("label"):
                _draw_label_pill((p_from[0] + p_to[0]) / 2.0, (p_from[1] + p_to[1]) / 2.0, str(shape["label"]))
            drew = True

    elif raw_type in ("rect", "rounded_rect"):
        pbox = _resolve_pixel_box(shape, w, h)
        if pbox is not None:
            cr_in = _coerce_float(shape.get("corner_radius") if shape.get("corner_radius") is not None else shape.get("rx"))
            default_cr = 14.0 if raw_type == "rounded_rect" else 0.0
            rad_px = int(round(_clamp(cr_in if cr_in is not None else default_cr, 0.0, 120.0) * scale))
            if has_fill and fill_gradient is not None:
                if rad_px > 0:
                    _fill_silhouette_with_gradient(lambda md: md.rounded_rectangle(pbox, radius=rad_px, fill=255))
                else:
                    _fill_silhouette_with_gradient(lambda md: md.rectangle(pbox, fill=255))
            if rad_px > 0:
                draw.rounded_rectangle(
                    pbox,
                    radius=rad_px,
                    fill=(fill_rgba if (has_fill and fill_gradient is None) else None),
                    outline=stroke_rgba,
                    width=stroke_px,
                )
            else:
                draw.rectangle(
                    pbox,
                    fill=(fill_rgba if (has_fill and fill_gradient is None) else None),
                    outline=stroke_rgba,
                    width=stroke_px,
                )
            if shape.get("label"):
                _draw_label_pill((pbox[0] + pbox[2]) / 2.0, float(pbox[1]), str(shape["label"]))
            drew = True

    elif raw_type in ("circle", "ellipse"):
        pbox = _resolve_pixel_box(shape, w, h) if (shape.get("box") or shape.get("region_box") or shape.get("rect")) else None
        if pbox is None:
            cx_n = _coerce_float(shape.get("x") if shape.get("x") is not None else shape.get("cx"))
            cy_n = _coerce_float(shape.get("y") if shape.get("y") is not None else shape.get("cy"))
            if cx_n is not None and cy_n is not None:
                rad_n = _coerce_float(shape.get("radius") if shape.get("radius") is not None else shape.get("r"))
                rx_n = _coerce_float(shape.get("rx"), rad_n if rad_n is not None else 55.0) or 55.0
                ry_n = _coerce_float(shape.get("ry"), rad_n if rad_n is not None else rx_n) or rx_n
                cx_px = _clamp(cx_n, 0.0, 1000.0) * w / 1000.0
                cy_px = _clamp(cy_n, 0.0, 1000.0) * h / 1000.0
                if raw_type == "circle" and shape.get("rx") is None and shape.get("ry") is None:
                    r_px = _clamp(rx_n, 4.0, 500.0) * min(w, h) / 1000.0
                    rx_px = ry_px = r_px
                else:
                    rx_px = _clamp(rx_n, 4.0, 500.0) * w / 1000.0
                    ry_px = _clamp(ry_n, 4.0, 500.0) * h / 1000.0
                pbox = (
                    int(round(cx_px - rx_px)),
                    int(round(cy_px - ry_px)),
                    int(round(cx_px + rx_px)),
                    int(round(cy_px + ry_px)),
                )
        if pbox is not None and pbox[2] > pbox[0] and pbox[3] > pbox[1]:
            if has_fill and fill_gradient is not None:
                _fill_silhouette_with_gradient(lambda md: md.ellipse(pbox, fill=255))
            draw.ellipse(
                pbox,
                fill=(fill_rgba if (has_fill and fill_gradient is None) else None),
                outline=stroke_rgba,
                width=stroke_px,
            )
            if shape.get("label"):
                _draw_label_pill((pbox[0] + pbox[2]) / 2.0, float(pbox[1]), str(shape["label"]))
            drew = True

    elif raw_type in ("polygon", "star"):
        raw_pts = shape.get("points")
        pts_norm: list[list[float]] = []
        if isinstance(raw_pts, list) and len(raw_pts) >= 3:
            pts_norm = raw_pts
        else:
            cx_n = _coerce_float(shape.get("x") if shape.get("x") is not None else shape.get("cx"), 500.0) or 500.0
            cy_n = _coerce_float(shape.get("y") if shape.get("y") is not None else shape.get("cy"), 500.0) or 500.0
            rad_n = _clamp(_coerce_float(shape.get("radius") if shape.get("radius") is not None else shape.get("r"), 75.0) or 75.0, 6.0, 480.0)
            sides = _coerce_int(shape.get("sides"), 5 if raw_type == "star" else 6) or (5 if raw_type == "star" else 6)
            if raw_type == "star":
                pts_norm = star_polygon_points(cx_n, cy_n, rad_n, _coerce_float(shape.get("inner_radius")), sides=sides)
            else:
                pts_norm = regular_polygon_points(cx_n, cy_n, rad_n, sides=sides)
        pts_px = [p for p in (_norm_pt_to_px(pt, w, h) for pt in pts_norm) if p is not None]
        if len(pts_px) >= 3:
            if has_fill:
                if fill_gradient is not None:
                    _fill_silhouette_with_gradient(lambda md: md.polygon(pts_px, fill=255))
                else:
                    draw.polygon(pts_px, fill=fill_rgba)
            closed_loop = [*pts_px, pts_px[0]]
            if brush == "airbrush":
                _draw_airbrush_polyline(layer, closed_loop, stroke_rgba, stroke_px)
            else:
                _draw_thick_polyline(draw, closed_loop, stroke_rgba, stroke_px, dashed=dashed)
            if shape.get("label"):
                cx_lbl = sum(p[0] for p in pts_px) / len(pts_px)
                min_y = min(p[1] for p in pts_px)
                _draw_label_pill(cx_lbl, min_y, str(shape["label"]))
            drew = True

    elif raw_type == "svg_path":
        d_str = str(shape.get("d") or "").strip()
        subpaths = parse_svg_path_to_subpaths(d_str, float(w), float(h))
        if subpaths:
            for sp_pts, is_closed in subpaths:
                if len(sp_pts) < 2:
                    continue
                if has_fill and len(sp_pts) >= 3:
                    if fill_gradient is not None:
                        _fill_silhouette_with_gradient(lambda md, _pts=sp_pts: md.polygon(_pts, fill=255))
                    else:
                        draw.polygon(sp_pts, fill=fill_rgba)
                if brush == "airbrush":
                    _draw_airbrush_polyline(layer, sp_pts, stroke_rgba, stroke_px)
                elif (
                    not is_closed
                    and not dashed
                    and brush in ("marker", "pen", "pencil", "calligraphy")
                    and len(sp_pts) >= 4
                ):
                    nib_angle = 38.0 if brush == "calligraphy" else None
                    ribbon = build_tapered_ribbon_polygon(sp_pts, float(stroke_px), taper_fraction=0.12, calligraphy_angle_deg=nib_angle)
                    if len(ribbon) >= 3:
                        draw.polygon(ribbon, fill=stroke_rgba)
                    else:
                        _draw_thick_polyline(draw, sp_pts, stroke_rgba, stroke_px, dashed=dashed)
                else:
                    _draw_thick_polyline(draw, sp_pts, stroke_rgba, stroke_px, dashed=dashed)
            if shape.get("label") and subpaths[0][0]:
                anchor = subpaths[0][0][0]
                _draw_label_pill(anchor[0], anchor[1], str(shape["label"]))
            drew = True

    elif raw_type == "callout":
        x_n = _clamp(_coerce_float(shape.get("x"), 140.0) or 140.0, 0.0, 960.0)
        y_n = _clamp(_coerce_float(shape.get("y"), 100.0) or 100.0, 0.0, 960.0)
        w_n = _clamp(_coerce_float(shape.get("width") if shape.get("width") is not None else shape.get("w"), 260.0) or 260.0, 70.0, 920.0)
        h_n = _clamp(_coerce_float(shape.get("height") if shape.get("height") is not None else shape.get("h"), 110.0) or 110.0, 44.0, 820.0)
        bx1 = int(round(x_n * w / 1000.0))
        by1 = int(round(y_n * h / 1000.0))
        bx2 = min(w - 4, bx1 + max(40, int(round(w_n * w / 1000.0))))
        by2 = min(h - 4, by1 + max(28, int(round(h_n * h / 1000.0))))
        bstyle = str(shape.get("bubble_style") or "speech").strip().lower()
        tail_px = _norm_pt_to_px(shape.get("tail"), w, h)
        if tail_px is None:
            tail_px = (bx1 + (bx2 - bx1) * 0.28, min(float(h - 6), by2 + max(20.0, (by2 - by1) * 0.42)))

        bubble_fill = (
            fill_rgba
            if (isinstance(fill_raw, str) and fill_raw.strip() and fill_raw.strip().lower() not in ("true", "false", "none"))
            else (10, 15, 26, 232)
        )
        rad_px = max(12, int(round((22 if bstyle == "thought" else 14) * scale)))
        border_w = max(2, int(round(max(2.5, sw_norm * 0.5) * scale)))

        if bstyle == "thought":
            if fill_gradient is not None:
                _fill_silhouette_with_gradient(lambda md: md.rounded_rectangle((bx1, by1, bx2, by2), radius=rad_px, fill=255), fallback_a=228)
            draw.rounded_rectangle(
                (bx1, by1, bx2, by2),
                radius=rad_px,
                fill=(None if fill_gradient is not None else bubble_fill),
                outline=stroke_rgba,
                width=border_w,
            )
            # 3 trailing thought bubbles toward tail_px
            cx_b = (bx1 + bx2) / 2.0
            cy_b = (by1 + by2) / 2.0
            start_x = _clamp(tail_px[0], float(bx1 + rad_px), float(bx2 - rad_px))
            start_y = float(by2) if tail_px[1] >= cy_b else float(by1)
            for idx_dot, (frac, r_dot) in enumerate(((0.28, 8.5 * scale), (0.60, 5.8 * scale), (0.88, 3.6 * scale))):
                dx_t = start_x + (tail_px[0] - start_x) * frac
                dy_t = start_y + (tail_px[1] - start_y) * frac
                draw.ellipse(
                    (dx_t - r_dot, dy_t - r_dot, dx_t + r_dot, dy_t + r_dot),
                    fill=bubble_fill,
                    outline=stroke_rgba,
                    width=max(1, border_w - 1),
                )
        else:
            cx_b = (bx1 + bx2) / 2.0
            cy_b = (by1 + by2) / 2.0
            base_x = _clamp(tail_px[0], float(bx1 + rad_px + 8), float(bx2 - rad_px - 8))
            base_y = float(by2 - 2) if tail_px[1] >= cy_b else float(by1 + 2)
            spread = max(10.0 * scale, min((bx2 - bx1) * 0.16, 22.0 * scale))
            tail_tri = [(base_x - spread, base_y), (base_x + spread, base_y), tail_px]
            if fill_gradient is not None:
                def _mask_speech(md: ImageDraw.ImageDraw) -> None:
                    md.rounded_rectangle((bx1, by1, bx2, by2), radius=rad_px, fill=255)
                    md.polygon(tail_tri, fill=255)
                _fill_silhouette_with_gradient(_mask_speech, fallback_a=232)
            else:
                draw.polygon(tail_tri, fill=bubble_fill)
                draw.rounded_rectangle((bx1, by1, bx2, by2), radius=rad_px, fill=bubble_fill)
            draw.rounded_rectangle((bx1, by1, bx2, by2), radius=rad_px, outline=stroke_rgba, width=border_w)
            draw.line([tail_tri[0], tail_px, tail_tri[1]], fill=stroke_rgba, width=border_w)
            # Clean seam between bubble and tail interior
            if fill_gradient is None:
                draw.line([tail_tri[0], tail_tri[1]], fill=bubble_fill, width=max(2, border_w + 2))

        txt = str(shape.get("text") or shape.get("label") or "").strip()[:600]
        if txt:
            size_n = _clamp(_coerce_float(shape.get("size") or shape.get("font_size"), 15.0) or 15.0, 10.0, 48.0)
            fnt = _load_font(int(round(size_n * scale)), bold=False)
            pad_x = max(10, int(round(12 * scale)))
            pad_y = max(8, int(round(9 * scale)))
            wrapped = _wrap_text_lines(draw, txt, fnt, max(32, (bx2 - bx1) - pad_x * 2))
            line_h = int(round(size_n * scale * 1.32))
            total_h = len(wrapped) * line_h
            cur_y = by1 + max(pad_y, ((by2 - by1) - total_h) // 2)
            lum = 0.299 * bubble_fill[0] + 0.587 * bubble_fill[1] + 0.114 * bubble_fill[2]
            ink = (15, 23, 42, 255) if (lum > 160 and fill_gradient is None) else (244, 247, 251, 255)
            for ln in wrapped:
                if cur_y + line_h > by2 - 2:
                    break
                if ln:
                    tw = draw.textlength(ln, font=fnt)
                    tx = bx1 + max(pad_x, ((bx2 - bx1) - tw) / 2.0)
                    draw.text((tx, cur_y), ln, font=fnt, fill=ink)
                cur_y += line_h
        drew = True

    elif raw_type == "bracket":
        p_from = _norm_pt_to_px(shape.get("from") if shape.get("from") is not None else shape.get("start"), w, h)
        p_to = _norm_pt_to_px(shape.get("to") if shape.get("to") is not None else shape.get("end"), w, h)
        if p_from is not None and p_to is not None:
            bstyle = str(shape.get("style") or "curly").strip().lower()
            bside = str(shape.get("side") or "left").strip().lower()
            depth_px = max(12.0 * scale, stroke_px * 3.2)
            bpts, tip_anchor = build_bracket_polyline(p_from, p_to, style=bstyle, side=bside, depth=depth_px)
            _draw_thick_polyline(draw, bpts, stroke_rgba, stroke_px, dashed=dashed)
            if shape.get("label"):
                _draw_label_pill(tip_anchor[0], tip_anchor[1], str(shape["label"]))
            drew = True

    elif raw_type == "badge_icon":
        x_n = _coerce_float(shape.get("x"), 500.0)
        y_n = _coerce_float(shape.get("y"), 500.0)
        if x_n is not None and y_n is not None:
            icon_key = str(shape.get("icon") or "check").strip().lower()
            if icon_key not in VALID_BADGE_ICONS:
                icon_key = "check"
            sz_n = _clamp(_coerce_float(shape.get("size"), 28.0) or 28.0, 12.0, 96.0)
            rad = max(10.0, (sz_n * 0.65) * scale)
            cx_px = _clamp(x_n, 0.0, 1000.0) * w / 1000.0
            cy_px = _clamp(y_n, 0.0, 1000.0) * h / 1000.0
            pbox = (cx_px - rad, cy_px - rad, cx_px + rad, cy_px + rad)

            bg_col = (base_rgba[0], base_rgba[1], base_rgba[2], 235)
            ring_w = max(2, int(round(2.2 * scale)))
            if fill_gradient is not None:
                _fill_silhouette_with_gradient(lambda md: md.ellipse(pbox, fill=255), fallback_a=240)
                draw.ellipse(pbox, outline=(255, 255, 255, 220), width=ring_w)
            else:
                draw.ellipse(pbox, fill=bg_col, outline=(255, 255, 255, 220), width=ring_w)

            lum = 0.299 * base_rgba[0] + 0.587 * base_rgba[1] + 0.114 * base_rgba[2]
            fg_col = (12, 16, 24, 255) if lum > 165 else (255, 255, 255, 255)
            icon_w = max(2, int(round(rad * 0.22)))

            if icon_key == "check":
                chk = [
                    (cx_px - rad * 0.44, cy_px + rad * 0.02),
                    (cx_px - rad * 0.10, cy_px + rad * 0.36),
                    (cx_px + rad * 0.46, cy_px - rad * 0.32),
                ]
                _draw_thick_polyline(draw, chk, fg_col, icon_w)
            elif icon_key == "cross":
                d_r = rad * 0.38
                _draw_thick_polyline(draw, [(cx_px - d_r, cy_px - d_r), (cx_px + d_r, cy_px + d_r)], fg_col, icon_w)
                _draw_thick_polyline(draw, [(cx_px + d_r, cy_px - d_r), (cx_px - d_r, cy_px + d_r)], fg_col, icon_w)
            elif icon_key == "warning":
                tri = [
                    (cx_px, cy_px - rad * 0.50),
                    (cx_px + rad * 0.48, cy_px + rad * 0.38),
                    (cx_px - rad * 0.48, cy_px + rad * 0.38),
                ]
                draw.polygon(tri, outline=fg_col, width=max(2, int(round(icon_w * 0.75))))
                _draw_thick_polyline(draw, [(cx_px, cy_px - rad * 0.20), (cx_px, cy_px + rad * 0.10)], fg_col, max(2, int(round(icon_w * 0.8))))
                dr = max(1.5, rad * 0.09)
                draw.ellipse((cx_px - dr, cy_px + rad * 0.22 - dr, cx_px + dr, cy_px + rad * 0.22 + dr), fill=fg_col)
            elif icon_key == "star":
                s_pts_n = star_polygon_points(0.0, 0.0, rad * 0.56, rad * 0.25, sides=5)
                s_pts = [(cx_px + p[0], cy_px + p[1]) for p in s_pts_n]
                # Recompute directly around center so clamping in star_polygon_points doesn't clip negative coords
                s_pts = []
                rot = math.radians(-90.0)
                for i in range(10):
                    r_v = rad * 0.56 if i % 2 == 0 else rad * 0.25
                    a_v = rot + (math.pi * i) / 5.0
                    s_pts.append((cx_px + r_v * math.cos(a_v), cy_px + r_v * math.sin(a_v)))
                draw.polygon(s_pts, fill=fg_col)
            elif icon_key == "pin":
                pr = rad * 0.28
                draw.ellipse((cx_px - pr, cy_px - rad * 0.42, cx_px + pr, cy_px - rad * 0.42 + pr * 2), fill=fg_col)
                _draw_thick_polyline(draw, [(cx_px, cy_px - rad * 0.02), (cx_px, cy_px + rad * 0.48)], fg_col, max(2, int(round(icon_w * 0.8))))
            else:
                # Digits "1".."9"
                fnt = _load_font(int(round(rad * 1.18)), bold=True)
                bbox = draw.textbbox((0, 0), icon_key, font=fnt)
                tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
                draw.text((cx_px - tw / 2.0 - bbox[0], cy_px - th / 2.0 - bbox[1]), icon_key, font=fnt, fill=fg_col)

            if shape.get("label"):
                _draw_label_pill(cx_px, cy_px - rad, str(shape["label"]))
            drew = True

    elif raw_type == "text":
        txt = str(shape.get("text") or shape.get("label") or "").strip()[:300]
        x_n = _coerce_float(shape.get("x"), 500.0)
        y_n = _coerce_float(shape.get("y"), 120.0)
        if txt and x_n is not None and y_n is not None:
            size_n = _clamp(_coerce_float(shape.get("size") or shape.get("font_size"), 20.0) or 20.0, 10.0, 96.0)
            fnt = _load_font(int(round(size_n * scale)), bold=True)
            badge = _coerce_bool(shape.get("badge"), True)
            px = _clamp(x_n, 0.0, 1000.0) * w / 1000.0
            py = _clamp(y_n, 0.0, 1000.0) * h / 1000.0
            bbox = draw.textbbox((0, 0), txt, font=fnt)
            tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
            align = str(shape.get("align") or "center").strip().lower()
            tx = px - tw / 2.0 if align == "center" else (px - tw if align == "right" else px)
            ty = py - th / 2.0
            tx = _clamp(tx, 8.0, max(8.0, w - tw - 8.0))
            ty = _clamp(ty, 8.0, max(8.0, h - th - 8.0))
            if badge:
                pad_x = max(8, int(round(10 * scale)))
                pad_y = max(4, int(round(6 * scale)))
                draw.rounded_rectangle(
                    (tx - pad_x, ty - pad_y, tx + tw + pad_x, ty + th + pad_y),
                    radius=max(6, int(round(9 * scale))),
                    fill=(8, 12, 20, 215),
                    outline=(base_rgba[0], base_rgba[1], base_rgba[2], 210),
                    width=max(1, int(round(1.5 * scale))),
                )
            else:
                draw.text((tx + 1, ty + 1 - bbox[1]), txt, font=fnt, fill=(0, 0, 0, 175))
            text_fill = (base_rgba[0], base_rgba[1], base_rgba[2], 255)
            draw.text((tx, ty - bbox[1]), txt, font=fnt, fill=text_fill)
            drew = True

    elif raw_type == "textbox":
        txt = str(shape.get("text") or shape.get("content") or shape.get("label") or "").strip()[:1200]
        if txt:
            box_style = _normalize_textbox_style(
                shape.get("box_style") if shape.get("box_style") is not None else shape.get("style"),
                fallback="glass",
            )
            title = str(shape.get("title") or "").strip()[:90]
            align = str(shape.get("align") or "left").strip().lower()
            if align not in ("left", "center", "right"):
                align = "left"
            size_n = _clamp(_coerce_float(shape.get("size") or shape.get("font_size"), 16.0) or 16.0, 10.0, 56.0)
            body_font = _load_font(int(round(size_n * scale)), bold=False)
            title_font = _load_font(int(round(max(11.0, size_n * 0.82) * scale)), bold=True)

            x_n = _clamp(_coerce_float(shape.get("x"), 60.0) or 60.0, 0.0, 960.0)
            y_n = _clamp(_coerce_float(shape.get("y"), 60.0) or 60.0, 0.0, 960.0)
            w_n = _clamp(_coerce_float(shape.get("width") or shape.get("w"), 320.0) or 320.0, 80.0, 960.0)
            h_n = _coerce_float(shape.get("height") or shape.get("h"))

            pad_x = max(10, int(round(12 * scale)))
            pad_y = max(8, int(round(10 * scale)))
            box_w = max(80, min(w - 16, int(round(w_n * w / 1000.0))))
            inner_w = max(40, box_w - pad_x * 2)
            wrapped = _wrap_text_lines(draw, txt, body_font, inner_w)

            line_h = int(round(size_n * scale * 1.38))
            title_h = int(round(size_n * scale * 1.15)) if title else 0
            content_h = pad_y * 2 + title_h + max(1, len(wrapped)) * line_h
            box_h = content_h
            if h_n is not None:
                box_h = max(content_h, int(round(_clamp(h_n, 24.0, 940.0) * h / 1000.0)))

            bx1 = int(_clamp(x_n * w / 1000.0, 8.0, max(8.0, w - box_w - 8.0)))
            by1 = int(_clamp(y_n * h / 1000.0, 8.0, max(8.0, h - box_h - 8.0)))
            bx2 = min(w - 4, bx1 + box_w)
            by2 = min(h - 4, by1 + box_h)
            cr_px = int(round(_clamp(_coerce_float(shape.get("corner_radius"), 10.0) or 10.0, 0.0, 32.0) * scale))

            explicit_color = shape.get("color") is not None or shape.get("text_color") is not None
            if box_style == "paper":
                bg_rgba = (255, 255, 255, 242)
                border_rgba = (15, 23, 42, 65)
                ink_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], 255) if explicit_color else (15, 23, 42, 255)
                title_rgba = (30, 58, 138, 255)
            elif box_style == "sticky":
                bg_rgba = (254, 243, 199, 242)
                border_rgba = (217, 119, 6, 150)
                ink_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], 255) if explicit_color else (31, 41, 55, 255)
                title_rgba = (146, 64, 14, 255)
            elif box_style == "transparent":
                bg_rgba = (0, 0, 0, 0)
                border_rgba = (0, 0, 0, 0)
                ink_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], 255) if explicit_color else (244, 247, 251, 255)
                title_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], 255)
            elif box_style == "outline":
                bg_rgba = (8, 12, 20, 125)
                border_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], 235)
                ink_rgba = (248, 250, 252, 255)
                title_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], 255)
            else:
                bg_rgba = (8, 12, 20, 224)
                border_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], 160)
                ink_rgba = (244, 247, 251, 255)
                title_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], 255)

            if bg_rgba[3] > 0 or border_rgba[3] > 0:
                draw.rounded_rectangle(
                    (bx1, by1, bx2, by2),
                    radius=cr_px,
                    fill=bg_rgba if bg_rgba[3] > 0 else None,
                    outline=border_rgba if border_rgba[3] > 0 else None,
                    width=max(1, int(round(1.5 * scale))),
                )

            cur_y = by1 + pad_y
            if title:
                t_up = title.upper()
                tw = draw.textlength(t_up, font=title_font)
                tx = bx1 + pad_x
                if align == "center":
                    tx = bx1 + (box_w - tw) / 2.0
                elif align == "right":
                    tx = bx2 - pad_x - tw
                draw.text((tx, cur_y), t_up, font=title_font, fill=title_rgba)
                cur_y += title_h

            for ln in wrapped:
                if ln:
                    tw = draw.textlength(ln, font=body_font)
                    tx = bx1 + pad_x
                    if align == "center":
                        tx = bx1 + (box_w - tw) / 2.0
                    elif align == "right":
                        tx = bx2 - pad_x - tw
                    if box_style == "transparent":
                        draw.text((tx + 1, cur_y + 1), ln, font=body_font, fill=(0, 0, 0, 175))
                    draw.text((tx, cur_y), ln, font=body_font, fill=ink_rgba)
                cur_y += line_h
            drew = True

    if not drew:
        return False

    # Post-processing: Pencil graphite grain, Rotation, Opacity, Drop Shadow, Neon glow
    if brush == "pencil" and raw_type not in ("text", "textbox"):
        layer = _apply_pencil_grain(layer)

    if abs(rotation_deg % 360.0) > 0.05:
        lbbox = layer.getbbox()
        if lbbox is not None:
            rcx = (lbbox[0] + lbbox[2]) / 2.0
            rcy = (lbbox[1] + lbbox[3]) / 2.0
            layer = layer.rotate(-rotation_deg, resample=Image.Resampling.BICUBIC, center=(rcx, rcy))

    if opacity_val < 0.999:
        r_ch, g_ch, b_ch, a_ch = layer.split()
        a_ch = a_ch.point(lambda v: int(round(v * opacity_val)))
        layer = Image.merge("RGBA", (r_ch, g_ch, b_ch, a_ch))

    if use_shadow:
        sh_off = max(2, int(round(4.0 * scale)))
        a_sh = layer.split()[3]
        shadow_layer = Image.new("RGBA", (w, h), (0, 0, 0, 0))
        sh_fill = Image.new("RGBA", (w, h), (0, 0, 0, 145))
        shadow_layer.paste(sh_fill, (sh_off, sh_off), mask=a_sh)
        shadow_layer = shadow_layer.filter(ImageFilter.GaussianBlur(radius=max(2.0, 3.2 * scale)))
        canvas.alpha_composite(shadow_layer)

    if brush == "neon" and raw_type not in ("text", "textbox"):
        glow = layer.filter(ImageFilter.GaussianBlur(radius=max(2.0, stroke_px * 0.9)))
        canvas.alpha_composite(glow)
        canvas.alpha_composite(glow)
        canvas.alpha_composite(layer)
    else:
        canvas.alpha_composite(layer)
    return True


def _apply_raster_eraser_stroke(
    cur_rgb: Image.Image,
    original_rgb: Image.Image | None,
    shape: dict[str, Any],
) -> Image.Image:
    """Restores original pixels along an eraser stroke mask when no vector layers matched."""
    if original_rgb is None:
        return cur_rgb
    w, h = cur_rgb.size
    orig_fit = original_rgb if original_rgb.size == (w, h) else original_rgb.resize((w, h), Image.Resampling.LANCZOS)
    mask = Image.new("L", (w, h), 0)
    md = ImageDraw.Draw(mask)
    scale = max(0.55, min(w, h) / 600.0)
    sw_norm = _clamp(_coerce_float(shape.get("stroke_width"), 18.0) or 18.0, 4.0, 80.0)
    rad = max(4, int(round(sw_norm * scale)))

    raw_pts = shape.get("points")
    pts_px: list[tuple[float, float]] = []
    if isinstance(raw_pts, list):
        for p in raw_pts[:MAX_DRAW_POINTS]:
            conv = _norm_pt_to_px(p, w, h)
            if conv is not None:
                pts_px.append(conv)
    elif shape.get("x") is not None and shape.get("y") is not None:
        conv = _norm_pt_to_px([shape["x"], shape["y"]], w, h)
        if conv is not None:
            pts_px.append(conv)

    if not pts_px:
        return cur_rgb
    if len(pts_px) == 1:
        px, py = pts_px[0]
        md.ellipse((px - rad, py - rad, px + rad, py + rad), fill=255)
    else:
        md.line(pts_px, fill=255, width=rad * 2, joint="curve")
        for px, py in pts_px:
            md.ellipse((px - rad, py - rad, px + rad, py + rad), fill=255)
    mask = mask.filter(ImageFilter.GaussianBlur(radius=1.5))
    return Image.composite(orig_fit.convert("RGB"), cur_rgb.convert("RGB"), mask)


def render_vector_layers_onto_image(
    base_rgb: Image.Image,
    shapes: list[dict[str, Any]],
    *,
    default_brush: str = "marker",
    quality: str = "high",
) -> tuple[Image.Image, int]:
    """
    Phase 1 / v6.3.0 Vector Layer Renderer:
      - `quality="high"` (default): renders vector draw layers onto a 2x supersampled RGBA buffer
        (clamped to max 3200px edge) and downsamples via LANCZOS for razor-sharp anti-aliased strokes.
      - `quality="fast"`: renders directly at 1x native resolution (~15ms) for live streaming strokes,
        interactive manual strokes, and fast Pass-2 previews.
    Returns `(composited_rgb_image, drawn_shape_count)`.
    """
    if not shapes:
        return base_rgb.convert("RGB"), 0
    w, h = base_rgb.size
    q = str(quality or "high").strip().lower()
    if q == "fast":
        ss = 1.0
    else:
        max_edge = max(1, w, h)
        ss = 2.0 if (max_edge * 2 <= MAX_SUPERSAMPLE_EDGE_PX) else max(1.0, MAX_SUPERSAMPLE_EDGE_PX / float(max_edge))
    ss_w = max(1, int(round(w * ss)))
    ss_h = max(1, int(round(h * ss)))

    vec_buf = Image.new("RGBA", (ss_w, ss_h), (0, 0, 0, 0))
    drawn_count = 0
    for sh in shapes[:MAX_DRAW_SHAPES]:
        if not isinstance(sh, dict):
            continue
        if _render_shape_onto_rgba(vec_buf, sh, default_brush=default_brush, render_scale=ss):
            drawn_count += 1

    if drawn_count == 0:
        return base_rgb.convert("RGB"), 0

    if (ss_w, ss_h) != (w, h):
        vec_layer = vec_buf.resize((w, h), Image.Resampling.LANCZOS)
    else:
        vec_layer = vec_buf

    out = base_rgb.convert("RGBA")
    out.alpha_composite(vec_layer)
    return out.convert("RGB"), drawn_count


def _apply_caption_bar(img: Image.Image, op: dict[str, Any]) -> tuple[Image.Image, str | None]:
    text = str(op.get("text") or op.get("caption") or "").strip()[:360]
    if not text:
        return img, None
    pos = str(op.get("position") or "bottom").strip().lower()
    if pos not in ("top", "bottom"):
        pos = "bottom"
    mode = str(op.get("mode") or "overlay").strip().lower()
    bg_rgba = _parse_color_rgba(op.get("bg_color") or op.get("background"), default=(7, 9, 13, 224))
    fg_rgba = _parse_color_rgba(op.get("color") or op.get("text_color"), default=(244, 245, 247, 255))

    w, h = img.size
    default_font_px = max(14, min(42, int(round(w / 28.0))))
    font_px = int(_clamp(_coerce_float(op.get("font_size") or op.get("size"), default_font_px) or default_font_px, 12, 72))
    font = _load_font(font_px, bold=True)

    probe = ImageDraw.Draw(Image.new("RGBA", (w, 10), (0, 0, 0, 0)))
    pad_x = max(14, int(round(w * 0.03)))
    pad_y = max(10, int(round(font_px * 0.52)))
    lines = _wrap_text_lines(probe, text, font, w - pad_x * 2)
    line_h = int(round(font_px * 1.32))
    bar_h = min(h // 2 if mode != "extend" else h, pad_y * 2 + max(1, len(lines)) * line_h)

    if mode == "extend":
        out = Image.new("RGBA", (w, h + bar_h), (bg_rgba[0], bg_rgba[1], bg_rgba[2], 255))
        if pos == "top":
            out.paste(img.convert("RGBA"), (0, bar_h))
            y0 = 0
        else:
            out.paste(img.convert("RGBA"), (0, 0))
            y0 = h
    else:
        out = img.convert("RGBA")
        overlay = Image.new("RGBA", (w, h), (0, 0, 0, 0))
        odraw = ImageDraw.Draw(overlay)
        y0 = 0 if pos == "top" else max(0, h - bar_h)
        odraw.rectangle((0, y0, w, y0 + bar_h), fill=bg_rgba)
        out.alpha_composite(overlay)

    draw = ImageDraw.Draw(out)
    cur_y = y0 + pad_y
    for ln in lines:
        if ln:
            tw = draw.textlength(ln, font=font)
            tx = max(pad_x, (w - tw) / 2.0)
            draw.text((tx, cur_y), ln, font=font, fill=fg_rgba)
        cur_y += line_h
    return out.convert("RGB"), f"caption ({pos})"


def _apply_crop(img: Image.Image, op: dict[str, Any]) -> tuple[Image.Image, str | None]:
    w, h = img.size
    aspect_raw = str(op.get("aspect") or op.get("aspect_ratio") or "").strip()
    if aspect_raw:
        m = _ASPECT_RE.match(aspect_raw)
        if m:
            aw, ah = float(m.group(1)), float(m.group(2))
            if aw > 0 and ah > 0:
                target_ratio = aw / ah
                cur_ratio = w / float(max(1, h))
                if cur_ratio > target_ratio:
                    new_w = max(8, int(round(h * target_ratio)))
                    new_h = h
                else:
                    new_w = w
                    new_h = max(8, int(round(w / target_ratio)))
                anchor = str(op.get("anchor") or "center").strip().lower()
                left = (w - new_w) // 2
                top = (h - new_h) // 2
                if anchor == "left":
                    left = 0
                elif anchor == "right":
                    left = w - new_w
                elif anchor == "top":
                    top = 0
                elif anchor == "bottom":
                    top = h - new_h
                return img.crop((left, top, left + new_w, top + new_h)), f"crop ({aspect_raw})"

    pbox = _resolve_pixel_box(op, w, h)
    if pbox is None:
        return img, None
    x1, y1, x2, y2 = pbox
    if (x2 - x1) < 8 or (y2 - y1) < 8:
        return img, None
    return img.crop((x1, y1, x2, y2)), f"crop ({x2 - x1}x{y2 - y1})"


def _apply_warmth(img: Image.Image, amount: float) -> Image.Image:
    amt = _clamp(amount, -1.0, 1.0)
    arr = np.asarray(img.convert("RGB"), dtype=np.float32)
    arr[:, :, 0] *= 1.0 + amt * 0.24
    arr[:, :, 1] *= 1.0 + amt * 0.06
    arr[:, :, 2] *= 1.0 - amt * 0.24
    return Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8), mode="RGB")


def _apply_sepia(img: Image.Image, strength: float = 1.0) -> Image.Image:
    s = _clamp(strength, 0.0, 1.0)
    arr = np.asarray(img.convert("RGB"), dtype=np.float32)
    mat = np.array(
        [
            [0.393, 0.769, 0.189],
            [0.349, 0.686, 0.168],
            [0.272, 0.534, 0.131],
        ],
        dtype=np.float32,
    )
    sep = np.tensordot(arr, mat.T, axes=1)
    blended = arr * (1.0 - s) + sep * s
    return Image.fromarray(np.clip(blended, 0, 255).astype(np.uint8), mode="RGB")


def _apply_vignette(img: Image.Image, strength: float = 0.55) -> Image.Image:
    s = _clamp(strength, 0.05, 1.0)
    arr = np.asarray(img.convert("RGB"), dtype=np.float32)
    h, w = arr.shape[:2]
    yy, xx = np.ogrid[:h, :w]
    nx = (xx - (w - 1) / 2.0) / max(1.0, w / 2.0)
    ny = (yy - (h - 1) / 2.0) / max(1.0, h / 2.0)
    dist2 = nx * nx + ny * ny
    mask = np.clip(1.0 - s * np.clip((dist2 - 0.18) / 1.35, 0.0, 1.0), 0.12, 1.0)
    arr *= mask[:, :, None]
    return Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8), mode="RGB")


def _apply_sketch(img: Image.Image) -> Image.Image:
    gray = ImageOps.grayscale(img)
    inv = ImageOps.invert(gray)
    blurred = inv.filter(ImageFilter.GaussianBlur(radius=max(3.0, min(img.width, img.height) / 90.0)))
    g_arr = np.asarray(gray, dtype=np.float32)
    b_arr = np.asarray(blurred, dtype=np.float32)
    denom = np.maximum(1.0, 255.0 - b_arr)
    dodge = np.clip((g_arr * 255.0) / denom, 0.0, 255.0).astype(np.uint8)
    return Image.fromarray(dodge, mode="L").convert("RGB")


def _apply_pixelate_image(img: Image.Image, block_size: int) -> Image.Image:
    bs = max(2, min(80, int(block_size)))
    w, h = img.size
    sw = max(1, w // bs)
    sh = max(1, h // bs)
    small = img.resize((sw, sh), Image.Resampling.BILINEAR)
    return small.resize((w, h), Image.Resampling.NEAREST)


def _extract_draw_shapes_from_op(raw_op: dict[str, Any], default_brush: str) -> tuple[list[dict[str, Any]], str]:
    """Extracts normalized shape dicts from a draw operation dict."""
    op_name = str(
        raw_op.get("op")
        or raw_op.get("operation")
        or raw_op.get("action")
        or raw_op.get("type")
        or ""
    ).strip().lower()
    brush_ctx = _normalize_brush(raw_op.get("brush"), fallback=default_brush)
    raw_shapes: list[dict[str, Any]] = []
    if op_name == "draw":
        inner = raw_op.get("shapes")
        if isinstance(inner, list):
            raw_shapes = [s for s in inner[:MAX_DRAW_SHAPES] if isinstance(s, dict)]
        elif isinstance(raw_op.get("shape"), dict):
            raw_shapes = [raw_op["shape"]]
        elif raw_op.get("type") or raw_op.get("kind"):
            raw_shapes = [raw_op]
    else:
        sh_copy = dict(raw_op)
        sh_copy.setdefault("type", op_name)
        raw_shapes = [sh_copy]

    normalized: list[dict[str, Any]] = []
    for idx, sh in enumerate(raw_shapes[:MAX_DRAW_SHAPES]):
        nsh = normalize_canvas_shape(sh, default_brush=brush_ctx, stagger_index=idx)
        if nsh is not None:
            normalized.append(nsh)
    return normalized, brush_ctx


def _apply_single_raster_op(cur: Image.Image, op_name: str, raw_op: dict[str, Any]) -> tuple[Image.Image, str | None]:
    """Applies one non-draw raster/geometry/filter operation to an RGB image."""
    if op_name == "caption":
        return _apply_caption_bar(cur, raw_op)

    if op_name == "crop":
        return _apply_crop(cur, raw_op)

    if op_name == "rotate":
        deg = _coerce_float(raw_op.get("degrees") if raw_op.get("degrees") is not None else raw_op.get("angle"), 90.0)
        if deg is not None:
            expand = _coerce_bool(raw_op.get("expand"), True)
            bg = _parse_color_rgba(raw_op.get("bg_color"), default=(0, 0, 0, 255))[:3]
            return cur.rotate(-deg, resample=Image.Resampling.BICUBIC, expand=expand, fillcolor=bg), f"rotate ({deg:g}°)"
        return cur, None

    if op_name == "flip":
        direction = str(raw_op.get("direction") or raw_op.get("axis") or "horizontal").strip().lower()
        if direction in ("vertical", "v", "y"):
            return ImageOps.flip(cur), "flip (vertical)"
        return ImageOps.mirror(cur), "flip (horizontal)"

    if op_name == "resize":
        scale_in = _coerce_float(raw_op.get("scale"))
        w_in = _coerce_int(raw_op.get("width"))
        h_in = _coerce_int(raw_op.get("height"))
        nw, nh = cur.size
        if scale_in is not None and w_in is None and h_in is None:
            sc = _clamp(scale_in, 0.1, 4.0)
            nw = max(32, min(4096, int(round(cur.width * sc))))
            nh = max(32, min(4096, int(round(cur.height * sc))))
        elif w_in is not None and h_in is not None:
            nw = max(32, min(4096, w_in))
            nh = max(32, min(4096, h_in))
        elif w_in is not None:
            nw = max(32, min(4096, w_in))
            nh = max(32, min(4096, int(round(cur.height * (nw / max(1, cur.width))))))
        elif h_in is not None:
            nh = max(32, min(4096, h_in))
            nw = max(32, min(4096, int(round(cur.width * (nh / max(1, cur.height))))))
        if (nw, nh) != cur.size:
            return cur.resize((nw, nh), Image.Resampling.LANCZOS), f"resize ({nw}x{nh})"
        return cur, None

    if op_name == "border":
        bw = int(_clamp(_coerce_float(raw_op.get("width") or raw_op.get("size"), 16.0) or 16.0, 1, 200))
        col = _parse_color_rgba(raw_op.get("color"), default=(240, 180, 76, 255))[:3]
        return ImageOps.expand(cur, border=bw, fill=col), f"border ({bw}px)"

    if op_name == "brightness":
        delta = _coerce_float(raw_op.get("delta"))
        raw_f = _coerce_float(raw_op.get("factor") if raw_op.get("factor") is not None else raw_op.get("amount") if raw_op.get("amount") is not None else raw_op.get("value"))
        factor = (1.0 + delta) if (raw_f is None and delta is not None) else (raw_f if raw_f is not None else 1.2)
        factor = _clamp(factor, 0.1, 3.0)
        return ImageEnhance.Brightness(cur).enhance(factor), f"brightness ({factor:.2f})"

    if op_name == "contrast":
        delta = _coerce_float(raw_op.get("delta"))
        raw_f = _coerce_float(raw_op.get("factor") if raw_op.get("factor") is not None else raw_op.get("amount") if raw_op.get("amount") is not None else raw_op.get("value"))
        factor = (1.0 + delta) if (raw_f is None and delta is not None) else (raw_f if raw_f is not None else 1.25)
        factor = _clamp(factor, 0.1, 3.0)
        return ImageEnhance.Contrast(cur).enhance(factor), f"contrast ({factor:.2f})"

    if op_name in ("saturation", "color"):
        delta = _coerce_float(raw_op.get("delta"))
        raw_f = _coerce_float(raw_op.get("factor") if raw_op.get("factor") is not None else raw_op.get("amount") if raw_op.get("amount") is not None else raw_op.get("value"))
        factor = (1.0 + delta) if (raw_f is None and delta is not None) else (raw_f if raw_f is not None else 1.3)
        factor = _clamp(factor, 0.0, 3.0)
        return ImageEnhance.Color(cur).enhance(factor), f"saturation ({factor:.2f})"

    if op_name in ("warmth", "temperature"):
        raw_v = _coerce_float(raw_op.get("amount") if raw_op.get("amount") is not None else raw_op.get("value") if raw_op.get("value") is not None else raw_op.get("factor"), 0.25)
        amt = float(raw_v if raw_v is not None else 0.25)
        if amt > 1.0:
            amt = amt - 1.0
        return _apply_warmth(cur, amt), f"warmth ({amt:+.2f})"

    if op_name in ("sharpness", "sharpen"):
        raw_f = _coerce_float(raw_op.get("factor") if raw_op.get("factor") is not None else raw_op.get("amount") if raw_op.get("amount") is not None else raw_op.get("value"), 1.8)
        factor = _clamp(raw_f if raw_f is not None else 1.8, 0.0, 4.0)
        return ImageEnhance.Sharpness(cur).enhance(factor), f"sharpness ({factor:.2f})"

    if op_name in ("auto_enhance", "enhance"):
        out = ImageOps.autocontrast(cur, cutoff=1)
        out = ImageEnhance.Contrast(out).enhance(1.08)
        out = ImageEnhance.Color(out).enhance(1.08)
        out = ImageEnhance.Sharpness(out).enhance(1.15)
        return out, "auto_enhance"

    if op_name in ("grayscale", "greyscale", "bw", "black_and_white"):
        return ImageOps.grayscale(cur).convert("RGB"), "grayscale"

    if op_name == "sepia":
        strength = _clamp(_coerce_float(raw_op.get("strength") or raw_op.get("intensity"), 1.0) or 1.0, 0.0, 1.0)
        return _apply_sepia(cur, strength), "sepia"

    if op_name in ("invert", "negative"):
        return ImageOps.invert(cur), "invert"

    if op_name in ("blur", "gaussian_blur"):
        radius = _clamp(_coerce_float(raw_op.get("radius") or raw_op.get("strength"), 4.0) or 4.0, 0.5, 40.0)
        return cur.filter(ImageFilter.GaussianBlur(radius=radius)), f"blur (r={radius:g})"

    if op_name in ("pixelate", "mosaic"):
        bs = int(_clamp(_coerce_float(raw_op.get("block_size") or raw_op.get("size") or raw_op.get("strength"), 12.0) or 12.0, 2, 80))
        return _apply_pixelate_image(cur, bs), f"pixelate ({bs}px)"

    if op_name == "posterize":
        bits = int(_clamp(_coerce_float(raw_op.get("bits") or raw_op.get("levels"), 3.0) or 3.0, 1, 6))
        return ImageOps.posterize(cur, bits), f"posterize ({bits} bits)"

    if op_name == "vignette":
        strength = _clamp(_coerce_float(raw_op.get("strength") or raw_op.get("intensity"), 0.55) or 0.55, 0.05, 1.0)
        return _apply_vignette(cur, strength), "vignette"

    if op_name in ("sketch", "pencil_sketch"):
        return _apply_sketch(cur), "sketch"

    if op_name in ("edge_detect", "edges", "find_edges"):
        out = cur.filter(ImageFilter.FIND_EDGES)
        out = ImageEnhance.Contrast(out).enhance(1.35)
        return out, "edge_detect"

    if op_name == "blur_region":
        pbox = _resolve_pixel_box(raw_op, cur.width, cur.height)
        if pbox is not None:
            radius = _clamp(_coerce_float(raw_op.get("radius") or raw_op.get("strength"), 18.0) or 18.0, 2.0, 60.0)
            out = cur.copy()
            sub = out.crop(pbox).filter(ImageFilter.GaussianBlur(radius=radius))
            out.paste(sub, pbox[:2])
            return out, "blur_region"
        return cur, None

    if op_name == "pixelate_region":
        pbox = _resolve_pixel_box(raw_op, cur.width, cur.height)
        if pbox is not None:
            bs = int(_clamp(_coerce_float(raw_op.get("block_size") or raw_op.get("size"), 16.0) or 16.0, 3, 80))
            out = cur.copy()
            sub = _apply_pixelate_image(out.crop(pbox), bs)
            out.paste(sub, pbox[:2])
            return out, "pixelate_region"
        return cur, None

    if op_name == "redact_region":
        pbox = _resolve_pixel_box(raw_op, cur.width, cur.height)
        if pbox is not None:
            out = cur.copy()
            col = _parse_color_rgba(raw_op.get("color"), default=(10, 12, 16, 255))[:3]
            draw = ImageDraw.Draw(out)
            draw.rectangle(pbox, fill=col)
            lbl = str(raw_op.get("label") or "").strip()[:48]
            if lbl:
                fnt = _load_font(max(11, min(32, (pbox[3] - pbox[1]) // 2)), bold=True)
                bbox = draw.textbbox((0, 0), lbl, font=fnt)
                tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
                tx = (pbox[0] + pbox[2] - tw) / 2.0
                ty = (pbox[1] + pbox[3] - th) / 2.0 - bbox[1]
                draw.text((tx, ty), lbl, font=fnt, fill=(244, 245, 247))
            return out, "redact_region"
        return cur, None

    if op_name == "spotlight_region":
        pbox = _resolve_pixel_box(raw_op, cur.width, cur.height)
        if pbox is not None:
            dim = _clamp(_coerce_float(raw_op.get("dim") or raw_op.get("opacity"), 0.62) or 0.62, 0.1, 0.95)
            outside_blur = _clamp(_coerce_float(raw_op.get("blur_outside"), 2.0) or 0.0, 0.0, 20.0)
            bg_img = cur.filter(ImageFilter.GaussianBlur(radius=outside_blur)) if outside_blur > 0.2 else cur.copy()
            bg_img = ImageEnhance.Brightness(bg_img).enhance(1.0 - dim)
            spot = cur.crop(pbox)
            bg_img.paste(spot, pbox[:2])
            border_w = int(_clamp(_coerce_float(raw_op.get("border_width"), 3.0) or 3.0, 0, 20))
            if border_w > 0:
                bcol = _parse_color_rgba(raw_op.get("border_color") or raw_op.get("color"), default=(240, 180, 76, 255))[:3]
                ImageDraw.Draw(bg_img).rectangle(pbox, outline=bcol, width=border_w)
            return bg_img, "spotlight_region"
        return cur, None

    return cur, None


def apply_image_operations(
    img: Image.Image,
    operations: list[dict[str, Any]],
    default_brush: str = "marker",
    *,
    original_img: Image.Image | None = None,
) -> tuple[Image.Image, list[str]]:
    """
    Applies a list of declarative image editing & 2x-AA drawing operations cleanly using Pillow + NumPy.
    Returns `(edited_rgb_image, applied_operation_descriptions)`.
    """
    cur = img.convert("RGB")
    applied: list[str] = []

    for raw_op in (operations or [])[:MAX_OPERATIONS_PER_CALL]:
        if not isinstance(raw_op, dict):
            continue
        op_name = str(
            raw_op.get("op")
            or raw_op.get("operation")
            or raw_op.get("action")
            or raw_op.get("type")
            or ""
        ).strip().lower()
        if not op_name:
            continue

        if op_name == "draw" or op_name in _DRAW_SHAPE_OPS:
            shapes, brush_ctx = _extract_draw_shapes_from_op(raw_op, default_brush)
            if shapes:
                eraser_shapes = [s for s in shapes if s.get("brush") == "eraser"]
                normal_shapes = [s for s in shapes if s.get("brush") != "eraser"]
                drawn_count = 0
                if normal_shapes:
                    cur, drawn_count = render_vector_layers_onto_image(cur, normal_shapes, default_brush=brush_ctx)
                for esh in eraser_shapes:
                    cur = _apply_raster_eraser_stroke(cur, original_img, esh)
                    drawn_count += 1
                if drawn_count > 0:
                    applied.append(f"draw ({drawn_count} shape{'s' if drawn_count != 1 else ''})")
            continue

        cur, desc = _apply_single_raster_op(cur, op_name, raw_op)
        if desc:
            applied.append(desc)

    return cur, applied


def _apply_layered_operations_sync(
    raster_base: Image.Image,
    vector_layers: list[dict[str, Any]],
    original_img: Image.Image,
    operations: list[dict[str, Any]],
    default_brush: str = "marker",
) -> tuple[Image.Image, list[dict[str, Any]], list[str]]:
    """
    Phase 2 Non-Destructive Layer Engine:
      - `draw` ops append normalized shapes with semantic IDs into `vector_layers`.
      - `eraser` brush strokes remove intersecting vector shapes first; if none intersect,
        they flatten & restore original raster pixels along the eraser stroke.
      - Raster/geometry/filter ops automatically flatten `vector_layers` into `raster_base`,
        clear `vector_layers`, and apply the raster op cleanly.
    """
    cur_raster = raster_base.convert("RGB")
    cur_vectors = [copy.deepcopy(v) for v in vector_layers]
    applied: list[str] = []

    for raw_op in (operations or [])[:MAX_OPERATIONS_PER_CALL]:
        if not isinstance(raw_op, dict):
            continue
        op_name = str(
            raw_op.get("op")
            or raw_op.get("operation")
            or raw_op.get("action")
            or raw_op.get("type")
            or ""
        ).strip().lower()
        if not op_name:
            continue

        if op_name == "draw" or op_name in _DRAW_SHAPE_OPS:
            shapes, _brush_ctx = _extract_draw_shapes_from_op(raw_op, default_brush)
            if not shapes:
                continue
            added_count = 0
            erased_count = 0
            existing_ids = {str(s.get("id") or "") for s in cur_vectors}

            for sh in shapes:
                if sh.get("brush") == "eraser":
                    probe_pts: list[tuple[float, float]] = []
                    if isinstance(sh.get("points"), list):
                        for p in sh["points"]:
                            if isinstance(p, (list, tuple)) and len(p) >= 2:
                                px, py = _coerce_float(p[0]), _coerce_float(p[1])
                                if px is not None and py is not None:
                                    probe_pts.append((px, py))
                    elif sh.get("x") is not None and sh.get("y") is not None:
                        px, py = _coerce_float(sh.get("x")), _coerce_float(sh.get("y"))
                        if px is not None and py is not None:
                            probe_pts.append((px, py))

                    erase_r = max(18.0, (_coerce_float(sh.get("stroke_width"), 18.0) or 18.0) * 1.4)
                    kept_vecs: list[dict[str, Any]] = []
                    hit_any = False
                    for existing_sh in cur_vectors:
                        if any(point_near_shape_norm(existing_sh, px, py, radius=erase_r) for px, py in probe_pts):
                            hit_any = True
                            erased_count += 1
                        else:
                            kept_vecs.append(existing_sh)
                    if hit_any:
                        cur_vectors = kept_vecs
                    else:
                        if cur_vectors:
                            cur_raster, _ = render_vector_layers_onto_image(cur_raster, cur_vectors)
                            cur_vectors = []
                        cur_raster = _apply_raster_eraser_stroke(cur_raster, original_img, sh)
                        erased_count += 1
                else:
                    if len(cur_vectors) >= MAX_DRAW_SHAPES:
                        continue
                    assigned = ensure_semantic_shape_ids([sh], existing_ids=existing_ids)[0]
                    existing_ids.add(assigned["id"])
                    cur_vectors.append(assigned)
                    added_count += 1

            if added_count > 0:
                applied.append(f"draw ({added_count} shape{'s' if added_count != 1 else ''})")
            if erased_count > 0:
                applied.append(f"erase ({erased_count})")
            continue

        # Raster / geometry / filter op -> flatten existing vectors first so transforms align
        if cur_vectors:
            cur_raster, _ = render_vector_layers_onto_image(cur_raster, cur_vectors)
            cur_vectors = []
        cur_raster, desc = _apply_single_raster_op(cur_raster, op_name, raw_op)
        if desc:
            applied.append(desc)

    return cur_raster, cur_vectors, applied


def _extract_partial_dicts_from_truncated_json(raw: str) -> list[dict[str, Any]]:
    """Recovers complete top-level `{...}` operation dicts from truncated JSON payloads."""
    text = _CODE_FENCE_RE.sub("", str(raw or "")).strip()
    if not text:
        return []
    m_ops = re.search(r'"(?:operations|ops|edits|shapes)"\s*:\s*\[', text)
    if m_ops:
        scan_start = m_ops.end()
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


def parse_operations_payload(raw_ops: Any) -> list[dict[str, Any]]:
    """Tolerantly parses operations_json (array, wrapper dict, single dict, or truncated JSON)."""
    if raw_ops is None:
        return []
    if isinstance(raw_ops, list):
        return [o for o in raw_ops[:MAX_OPERATIONS_PER_CALL] if isinstance(o, dict)]
    if isinstance(raw_ops, dict):
        for key in ("operations", "ops", "edits"):
            inner = raw_ops.get(key)
            if isinstance(inner, list):
                return [o for o in inner[:MAX_OPERATIONS_PER_CALL] if isinstance(o, dict)]
        if isinstance(raw_ops.get("shapes"), list):
            return [{"op": "draw", "shapes": raw_ops["shapes"]}]
        return [raw_ops]

    text = _CODE_FENCE_RE.sub("", str(raw_ops).strip()).strip()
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
        return parse_operations_payload(parsed)
    return _extract_partial_dicts_from_truncated_json(text)[:MAX_OPERATIONS_PER_CALL]


def _default_pictures_dir() -> Path:
    override = os.environ.get("JARVIS_PICTURES_DIR", "").strip()
    if override:
        return Path(override)
    return Path.home() / "Pictures" / "J.A.R.V.I.S"


def _sanitize_image_filename(raw_name: str | None) -> tuple[Path | None, str]:
    """
    Returns (explicit_parent_dir_or_none, safe_filename).
    Supports both simple filenames ('edit.png') and explicit paths ('C:/.../out.jpg').
    """
    ts_default = f"jarvis_canvas_{datetime.datetime.now().strftime('%Y%m%d_%H%M%S')}.png"
    raw = str(raw_name or "").strip()
    if not raw:
        return None, ts_default
    p = Path(raw)
    explicit_dir: Path | None = p.parent if (p.is_absolute() or len(p.parts) > 1) else None
    base = p.name
    clean = _INVALID_FILENAME_RE.sub("_", base).strip().strip(".")
    if not clean or clean in (".", ".."):
        clean = ts_default
    if not clean.lower().endswith((".png", ".jpg", ".jpeg")):
        clean = f"{clean}.png"
    return explicit_dir, clean[:140]


def _normalize_streaming_status(raw: Any) -> str:
    val = str(raw or "").strip().lower()
    return val if val in VALID_STREAMING_STATUSES else ""


def _encode_pil_jpeg_sync(img: Image.Image, *, quality: int = CANVAS_VISION_JPEG_QUALITY) -> bytes:
    buf = io.BytesIO()
    img.convert("RGB").save(buf, format="JPEG", quality=quality, optimize=False)
    return buf.getvalue()


class ImageCanvasSession:
    """In-memory non-destructive editing session (`raster_base` + `vector_layers`) for one floating window."""

    def __init__(
        self,
        window_id: str,
        image: Image.Image,
        *,
        source: str,
        source_detail: str,
        title: str = "",
        camera_selector: str | None = None,
        monitor_selector: str | None = None,
        region_box: list[float] | None = None,
        bounds: dict[str, Any] | None = None,
        vector_layers: list[dict[str, Any]] | None = None,
    ) -> None:
        rgb = image.convert("RGB")
        now_ms = int(time.time() * 1000)
        self.window_id = window_id
        self.title = (title or ("Camera Capture" if source == "camera" else "Screen Capture")).strip()[:80]
        self.source = source
        self.source_detail = source_detail
        self.camera_selector = camera_selector
        self.monitor_selector = monitor_selector
        self.region_box = list(region_box) if region_box else None
        self.original: Image.Image = rgb.copy()
        self.raster_base: Image.Image = rgb.copy()
        self.vector_layers: list[dict[str, Any]] = ensure_semantic_shape_ids(
            [copy.deepcopy(v) for v in (vector_layers or []) if isinstance(v, dict)]
        )
        self.undo_stack: list[tuple[Image.Image, list[dict[str, Any]]]] = []
        self.redo_stack: list[tuple[Image.Image, list[dict[str, Any]]]] = []
        self.revision: int = 1
        self.bounds: dict[str, Any] = dict(
            bounds
            or {
                "x": None,
                "y": None,
                "width": DEFAULT_WINDOW_WIDTH,
                "height": DEFAULT_WINDOW_HEIGHT,
                "position": "top_right",
                "pinned": True,
                "bounds_seq": 1,
            }
        )
        self.bounds.setdefault("bounds_seq", 1)
        self.created_at_ms = now_ms
        self.updated_at_ms = now_ms
        self.last_action = f"Captured from {source_detail}"
        self.last_saved_path: str | None = None
        self.streaming_status: str = ""
        self.render_quality: str = "high"
        self._composed_cache: tuple[int, str, Image.Image] | None = None
        self._png_cache: tuple[int, str, bytes] | None = None
        self._original_png_cache: bytes | None = None

    def _compose_for_quality(self, quality: str) -> Image.Image:
        q = "fast" if str(quality or "high").strip().lower() == "fast" else "high"
        if not self.vector_layers:
            return self.raster_base
        if (
            self._composed_cache is not None
            and self._composed_cache[0] == self.revision
            and self._composed_cache[1] == q
        ):
            return self._composed_cache[2]
        comp, _ = render_vector_layers_onto_image(self.raster_base, self.vector_layers, quality=q)
        self._composed_cache = (self.revision, q, comp)
        return comp

    @property
    def current(self) -> Image.Image:
        """Returns the composed RGB image (`raster_base` + live `vector_layers`), cached by `(revision, quality)`."""
        return self._compose_for_quality(self.render_quality)

    def rendered_image(self, quality: str = "high") -> Image.Image:
        """Returns a fresh RGB copy of the current composed image at `quality` ('fast'=1x or 'high'=2x AA)."""
        return self._compose_for_quality(quality).copy()

    def push_undo_snapshot(self) -> None:
        self.undo_stack.append((self.raster_base.copy(), copy.deepcopy(self.vector_layers)))
        if len(self.undo_stack) > MAX_HISTORY_STEPS:
            self.undo_stack.pop(0)
        self.redo_stack.clear()

    def set_state(
        self,
        new_raster: Image.Image,
        new_vectors: list[dict[str, Any]],
        action_label: str,
        *,
        quality: str = "high",
        streaming_status: str | None = None,
    ) -> None:
        self.raster_base = new_raster.convert("RGB")
        self.vector_layers = ensure_semantic_shape_ids([copy.deepcopy(v) for v in new_vectors if isinstance(v, dict)])
        self.render_quality = "fast" if str(quality or "high").strip().lower() == "fast" else "high"
        if streaming_status is not None:
            self.streaming_status = _normalize_streaming_status(streaming_status)
        self.revision += 1
        self.updated_at_ms = int(time.time() * 1000)
        self.last_action = action_label[:160]
        self._composed_cache = None
        self._png_cache = None

    def set_image(self, new_img: Image.Image, action_label: str) -> None:
        """Backward-compatible helper that replaces raster_base and clears flattened vector_layers."""
        self.set_state(new_img, [], action_label)

    def png_bytes(self, quality: str | None = None) -> bytes:
        q = "fast" if str(quality or self.render_quality).strip().lower() == "fast" else "high"
        if self._png_cache is not None and self._png_cache[0] == self.revision and self._png_cache[1] == q:
            return self._png_cache[2]
        buf = io.BytesIO()
        self._compose_for_quality(q).save(buf, format="PNG", optimize=False)
        data = buf.getvalue()
        self._png_cache = (self.revision, q, data)
        return data

    def original_png_bytes(self) -> bytes:
        if self._original_png_cache is not None:
            return self._original_png_cache
        buf = io.BytesIO()
        self.original.save(buf, format="PNG", optimize=False)
        self._original_png_cache = buf.getvalue()
        return self._original_png_cache

    def jpeg_bytes(self, max_width: int = 1440, quality: int = 86) -> bytes:
        img = self.current
        if img.width > max_width:
            ratio = max_width / float(img.width)
            img = img.resize((max_width, max(1, int(img.height * ratio))), Image.Resampling.LANCZOS)
        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=quality, optimize=True)
        return buf.getvalue()

    def _serialize_vector_layers_meta(self) -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        for sh in self.vector_layers:
            item = copy.deepcopy(sh)
            bbox = compute_shape_bbox_norm(sh)
            if bbox is not None:
                item["bbox"] = [round(bbox[0], 2), round(bbox[1], 2), round(bbox[2], 2), round(bbox[3], 2)]
            out.append(item)
        return out

    def to_meta(self) -> dict[str, Any]:
        return {
            "window_id": self.window_id,
            "title": self.title,
            "source": self.source,
            "source_detail": self.source_detail,
            "width": self.raster_base.width,
            "height": self.raster_base.height,
            "original_width": self.original.width,
            "original_height": self.original.height,
            "revision": self.revision,
            "can_undo": len(self.undo_stack) > 0,
            "can_redo": len(self.redo_stack) > 0,
            "undo_depth": len(self.undo_stack),
            "redo_depth": len(self.redo_stack),
            "vector_layers": self._serialize_vector_layers_meta(),
            "vector_count": len(self.vector_layers),
            "bounds": dict(self.bounds),
            "streaming_status": self.streaming_status,
            "last_action": self.last_action,
            "last_saved_path": self.last_saved_path,
            "created_at_ms": self.created_at_ms,
            "updated_at_ms": self.updated_at_ms,
        }


class ImageCanvasManager:
    """Thread-safe / async-safe manager for up to 4 concurrent floating Image Canvas windows."""

    def __init__(self, emit_ui: Callable[[dict[str, Any]], Awaitable[None]] | None = None) -> None:
        self._emit_ui = emit_ui
        self._lock = threading.RLock()
        self._sessions: dict[str, ImageCanvasSession] = {}
        self._active_window_id: str | None = None
        self._last_closed_snapshot: dict[str, Any] | None = None
        self._bg_refine_tasks: dict[str, asyncio.Task[Any]] = {}

    def _cancel_bg_refine_locked(self, window_id: str | None = None) -> None:
        if window_id is not None:
            task = self._bg_refine_tasks.pop(window_id, None)
            if task is not None and not task.done():
                try:
                    task.cancel()
                except Exception:
                    pass
            return
        for wid in list(self._bg_refine_tasks.keys()):
            task = self._bg_refine_tasks.pop(wid, None)
            if task is not None and not task.done():
                try:
                    task.cancel()
                except Exception:
                    pass

    def register_bg_refine_task(self, window_id: str, task: asyncio.Task[Any]) -> None:
        """Registers a non-blocking background Pass-2 refine task for a canvas window."""
        with self._lock:
            self._cancel_bg_refine_locked(window_id)
            self._bg_refine_tasks[window_id] = task

        def _cleanup(done_task: asyncio.Task[Any]) -> None:
            with self._lock:
                if self._bg_refine_tasks.get(window_id) is done_task:
                    self._bg_refine_tasks.pop(window_id, None)
            try:
                if not done_task.cancelled():
                    exc = done_task.exception()
                    if exc is not None:
                        log.debug("Background canvas refine task error for %s: %s", window_id, exc)
            except Exception:
                pass

        task.add_done_callback(_cleanup)

    async def wait_for_bg_refine(self, window_id: str | None = None, timeout: float = 5.0) -> None:
        """Awaits any active background Pass-2 refine task(s) cleanly."""
        with self._lock:
            if window_id is not None:
                t = self._bg_refine_tasks.get(window_id)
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

    async def set_streaming_status(self, window_id: str | None, status: str) -> dict[str, Any] | None:
        """Updates `streaming_status` ('scanning'|'drawing'|'refining'|'') on a canvas and broadcasts."""
        norm = _normalize_streaming_status(status)
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None
            sess.streaming_status = norm
            sess.updated_at_ms = int(time.time() * 1000)
            meta = sess.to_meta()
        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return meta

    async def append_streamed_shapes(
        self,
        window_id: str,
        shapes: list[dict[str, Any]],
        *,
        default_brush: str = "marker",
        streaming_status: str = "drawing",
        push_undo_snapshot: tuple[Image.Image, list[dict[str, Any]]] | None = None,
    ) -> dict[str, Any] | None:
        """Appends live-streamed shapes using fast 1x rendering without duplicating undo entries."""
        if not shapes:
            return None
        with self._lock:
            sess = self._sessions.get(window_id)
            if sess is None:
                return None
            if push_undo_snapshot is not None:
                sess.undo_stack.append((push_undo_snapshot[0].copy(), copy.deepcopy(push_undo_snapshot[1])))
                if len(sess.undo_stack) > MAX_HISTORY_STEPS:
                    sess.undo_stack.pop(0)
                sess.redo_stack.clear()

            existing_ids = {str(s.get("id") or "") for s in sess.vector_layers if s.get("id")}
            added = 0
            for raw_sh in shapes:
                if len(sess.vector_layers) >= MAX_DRAW_SHAPES:
                    break
                nsh = normalize_canvas_shape(raw_sh, default_brush=default_brush, stagger_index=len(sess.vector_layers))
                if nsh is None or nsh.get("brush") == "eraser":
                    continue
                assigned = ensure_semantic_shape_ids([nsh], existing_ids=existing_ids)[0]
                existing_ids.add(assigned["id"])
                sess.vector_layers.append(assigned)
                added += 1
            if added == 0:
                return None
            sess.render_quality = "fast"
            sess.streaming_status = _normalize_streaming_status(streaming_status)
            sess.revision += 1
            sess.updated_at_ms = int(time.time() * 1000)
            sess.last_action = f"Streaming {len(sess.vector_layers)} shape(s)..."
            sess._composed_cache = None
            sess._png_cache = None
            self._active_window_id = window_id
            meta = sess.to_meta()

        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return meta

    async def finalize_streaming_edit(
        self,
        window_id: str,
        *,
        new_raster: Image.Image | None = None,
        new_vectors: list[dict[str, Any]] | None = None,
        action_label: str | None = None,
        streaming_status: str = "",
        quality: str = "high",
        push_undo_snapshot: tuple[Image.Image, list[dict[str, Any]]] | None = None,
    ) -> dict[str, Any] | None:
        """Upgrades a streamed canvas edit to 2x AA high quality (or applies Pass-2 refinement) in place."""
        with self._lock:
            sess = self._sessions.get(window_id)
            if sess is None:
                return None
            if push_undo_snapshot is not None:
                sess.undo_stack.append((push_undo_snapshot[0].copy(), copy.deepcopy(push_undo_snapshot[1])))
                if len(sess.undo_stack) > MAX_HISTORY_STEPS:
                    sess.undo_stack.pop(0)
                sess.redo_stack.clear()

            target_raster = new_raster if new_raster is not None else sess.raster_base
            target_vectors = new_vectors if new_vectors is not None else sess.vector_layers
            label = action_label if action_label is not None else sess.last_action
            sess.set_state(
                target_raster,
                target_vectors,
                label,
                quality=quality,
                streaming_status=streaming_status,
            )
            self._active_window_id = window_id
            meta = sess.to_meta()

        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return meta

    @property
    def has_closed_snapshot(self) -> bool:
        with self._lock:
            return self._last_closed_snapshot is not None

    @property
    def last_closed_at_ms(self) -> int:
        with self._lock:
            if self._last_closed_snapshot is None:
                return 0
            return int(self._last_closed_snapshot.get("closed_at_ms") or 0)

    def _archive_session_locked(self, sess: ImageCanvasSession) -> None:
        self._last_closed_snapshot = {
            "window_id": sess.window_id,
            "title": sess.title,
            "source": sess.source,
            "source_detail": sess.source_detail,
            "camera_selector": sess.camera_selector,
            "monitor_selector": sess.monitor_selector,
            "region_box": list(sess.region_box) if sess.region_box else None,
            "original": sess.original.copy(),
            "raster_base": sess.raster_base.copy(),
            "vector_layers": copy.deepcopy(sess.vector_layers),
            "bounds": dict(sess.bounds),
            "last_saved_path": sess.last_saved_path,
            "closed_at_ms": int(time.time() * 1000),
        }

    async def _broadcast(self, payload: dict[str, Any]) -> None:
        if self._emit_ui is None:
            return
        try:
            await self._emit_ui(payload)
        except Exception as exc:
            log.debug("Image canvas UI broadcast skipped: %s", exc)

    def list_sessions(self) -> list[dict[str, Any]]:
        with self._lock:
            return [s.to_meta() for s in self._sessions.values()]

    def get_session(self, window_id: str | None = None) -> ImageCanvasSession | None:
        with self._lock:
            wid = str(window_id or "").strip()
            if wid:
                return self._sessions.get(wid)
            if self._active_window_id and self._active_window_id in self._sessions:
                return self._sessions[self._active_window_id]
            if not self._sessions:
                return None
            return max(self._sessions.values(), key=lambda s: s.updated_at_ms)

    def get_image_png(self, window_id: str) -> bytes | None:
        with self._lock:
            sess = self._sessions.get(window_id)
            if sess is None:
                return None
            return sess.png_bytes()

    def get_original_png(self, window_id: str) -> bytes | None:
        with self._lock:
            sess = self._sessions.get(window_id)
            if sess is None:
                return None
            return sess.original_png_bytes()

    def get_image_jpeg(self, window_id: str | None = None, max_width: int = 1440) -> tuple[str, bytes] | None:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None
            return sess.window_id, sess.jpeg_bytes(max_width=max_width)

    async def create_from_image(
        self,
        image: Image.Image,
        *,
        vector_layers: list[dict[str, Any]] | None = None,
        source: str = "screen",
        source_detail: str = "Promoted Screen Drawing",
        title: str = "Screen Drawing",
        position: str | None = "top_right",
        width: int | None = 560,
        height: int | None = 420,
    ) -> dict[str, Any]:
        """Creates a new floating Image Canvas window from an existing PIL image + live vector layers."""
        pos = str(position or "top_right").strip().lower()
        if pos not in VALID_POSITIONS:
            pos = "top_right"
        win_w = int(_clamp(width if width is not None else 560, MIN_WINDOW_WIDTH, MAX_WINDOW_WIDTH))
        win_h = int(_clamp(height if height is not None else 420, MIN_WINDOW_HEIGHT, MAX_WINDOW_HEIGHT))

        norm_vectors: list[dict[str, Any]] = []
        for idx, sh in enumerate(vector_layers or []):
            nsh = normalize_canvas_shape(sh, default_brush=str(sh.get("brush") or "marker"), stagger_index=idx)
            if nsh is not None:
                norm_vectors.append(nsh)

        evicted_ids: list[str] = []
        with self._lock:
            while len(self._sessions) >= MAX_CANVAS_WINDOWS:
                oldest = min(self._sessions.values(), key=lambda s: s.updated_at_ms)
                self._archive_session_locked(oldest)
                del self._sessions[oldest.window_id]
                evicted_ids.append(oldest.window_id)
            wid = f"canvas_{uuid.uuid4().hex[:8]}"
            sess = ImageCanvasSession(
                window_id=wid,
                image=image,
                source=source if source in VALID_SOURCES else "screen",
                source_detail=source_detail,
                title=title or "Screen Drawing",
                vector_layers=norm_vectors,
                bounds={
                    "x": None,
                    "y": None,
                    "width": win_w,
                    "height": win_h,
                    "position": pos,
                    "pinned": True,
                    "bounds_seq": 1,
                },
            )
            sess.last_action = f"Promoted {len(sess.vector_layers)} vector shape(s) to studio window"
            self._sessions[wid] = sess
            self._active_window_id = wid
            meta = sess.to_meta()

        for eid in evicted_ids:
            await self._broadcast({"type": "image_canvas_closed", "window_id": eid})
        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return meta

    async def capture(
        self,
        *,
        source: str,
        camera: str | None = None,
        monitor: str | None = None,
        region_box: Any = None,
        title: str | None = None,
        position: str | None = None,
        width: int | None = None,
        height: int | None = None,
        window_id: str | None = None,
    ) -> tuple[dict[str, Any] | None, str | None]:
        src = str(source or "").strip().lower()
        if src not in VALID_SOURCES:
            return None, f"Invalid source '{source}'. Use 'camera' or 'screen'."

        norm_region = _parse_box_norm(region_box) if region_box is not None else None
        img: Image.Image | None = None
        source_detail = ""

        if src == "camera":
            cam_sel = camera if (camera is not None and str(camera).strip()) else "0"
            captures = await asyncio.to_thread(capture_camera_jpegs_sync, cam_sel, 1600)
            if not captures:
                return (
                    None,
                    "No accessible Windows camera could capture a frame. Ensure no other app exclusively locks it and Camera privacy access is allowed.",
                )
            source_detail, raw_jpeg = captures[0]
            img = Image.open(io.BytesIO(raw_jpeg)).convert("RGB")
        else:
            active_title = await asyncio.to_thread(get_foreground_window_title)
            if is_window_privacy_protected(active_title):
                return (
                    None,
                    f"Screen capture blocked by Jarvis Privacy Shield because active window ('{active_title}') appears sensitive.",
                )
            mon_sel = monitor if (monitor is not None and str(monitor).strip()) else "primary"
            had_windows = bool(self._sessions)
            if had_windows:
                await self._broadcast({"type": "image_canvas_visibility", "hidden": True})
                await asyncio.sleep(0.12)
            try:
                captures = await asyncio.to_thread(capture_monitors_jpeg_sync, mon_sel, 1920)
            finally:
                if had_windows:
                    await self._broadcast({"type": "image_canvas_visibility", "hidden": False})
            if not captures:
                if not await asyncio.to_thread(is_desktop_interactive):
                    return (
                        None,
                        "Cannot capture display because the Windows desktop is locked or non-interactive.",
                    )
                return None, "Could not capture desktop screen."
            source_detail, raw_jpeg = captures[0]
            img = Image.open(io.BytesIO(raw_jpeg)).convert("RGB")

        if norm_region is not None:
            pbox = _resolve_pixel_box({"box": norm_region}, img.width, img.height)
            if pbox is not None and (pbox[2] - pbox[0]) >= 8 and (pbox[3] - pbox[1]) >= 8:
                img = img.crop(pbox)

        pos = str(position or "top_right").strip().lower()
        if pos not in VALID_POSITIONS:
            pos = "top_right"

        win_w = int(_clamp(width if width is not None else DEFAULT_WINDOW_WIDTH, MIN_WINDOW_WIDTH, MAX_WINDOW_WIDTH))
        win_h = int(_clamp(height if height is not None else DEFAULT_WINDOW_HEIGHT, MIN_WINDOW_HEIGHT, MAX_WINDOW_HEIGHT))

        evicted_ids: list[str] = []
        with self._lock:
            target_id = str(window_id or "").strip()
            existing = self._sessions.get(target_id) if target_id else None
            if existing is not None:
                self._cancel_bg_refine_locked(existing.window_id)
                existing.push_undo_snapshot()
                existing.source = src
                existing.source_detail = source_detail
                existing.camera_selector = str(camera) if camera is not None else existing.camera_selector
                existing.monitor_selector = str(monitor) if monitor is not None else existing.monitor_selector
                existing.region_box = norm_region
                if title:
                    existing.title = title.strip()[:80]
                existing.original = img.copy()
                existing._original_png_cache = None
                existing.set_state(img, [], f"Recaptured from {source_detail}", quality="high", streaming_status="")
                if position is not None or width is not None or height is not None:
                    if position is not None:
                        existing.bounds["position"] = pos
                        existing.bounds["x"] = None
                        existing.bounds["y"] = None
                    if width is not None:
                        existing.bounds["width"] = win_w
                    if height is not None:
                        existing.bounds["height"] = win_h
                    existing.bounds["bounds_seq"] = int(existing.bounds.get("bounds_seq", 1)) + 1
                self._active_window_id = existing.window_id
                meta = existing.to_meta()
            else:
                while len(self._sessions) >= MAX_CANVAS_WINDOWS:
                    oldest = min(self._sessions.values(), key=lambda s: s.updated_at_ms)
                    self._archive_session_locked(oldest)
                    del self._sessions[oldest.window_id]
                    evicted_ids.append(oldest.window_id)
                wid = target_id or f"canvas_{uuid.uuid4().hex[:8]}"
                sess = ImageCanvasSession(
                    window_id=wid,
                    image=img,
                    source=src,
                    source_detail=source_detail,
                    title=title or ("Camera Capture" if src == "camera" else "Screen Capture"),
                    camera_selector=str(camera) if camera is not None else None,
                    monitor_selector=str(monitor) if monitor is not None else None,
                    region_box=norm_region,
                    bounds={
                        "x": None,
                        "y": None,
                        "width": win_w,
                        "height": win_h,
                        "position": pos,
                        "pinned": True,
                        "bounds_seq": 1,
                    },
                )
                self._sessions[wid] = sess
                self._active_window_id = wid
                meta = sess.to_meta()

        for eid in evicted_ids:
            await self._broadcast({"type": "image_canvas_closed", "window_id": eid})
        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return meta, None

    async def apply_operations(
        self,
        window_id: str | None,
        operations: list[dict[str, Any]],
        *,
        default_brush: str = "marker",
        action_label: str = "",
        render_quality: str = "high",
    ) -> tuple[dict[str, Any] | None, list[str], str | None]:
        if not operations:
            return None, [], "No image operations provided."
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None, [], "No active Image Canvas window found. Capture a camera or screen image first."
            self._cancel_bg_refine_locked(sess.window_id)
            src_raster = sess.raster_base.copy()
            src_vectors = copy.deepcopy(sess.vector_layers)
            orig_img = sess.original.copy()
            wid = sess.window_id

        new_raster, new_vectors, applied = await asyncio.to_thread(
            _apply_layered_operations_sync,
            src_raster,
            src_vectors,
            orig_img,
            operations,
            default_brush,
        )
        if not applied:
            return None, [], "None of the supplied image operations were recognized or applicable."

        with self._lock:
            sess = self._sessions.get(wid)
            if sess is None:
                return None, [], "Image Canvas window was closed during edit."
            sess.push_undo_snapshot()
            label = action_label or (", ".join(applied[:4]) + ("..." if len(applied) > 4 else ""))
            sess.set_state(new_raster, new_vectors, f"Edited: {label}", quality=render_quality, streaming_status="")
            self._active_window_id = wid
            meta = sess.to_meta()

        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return meta, applied, None

    async def apply_painted_image(
        self,
        window_id: str | None,
        painted_bytes: bytes,
        *,
        action_label: str = "AI Paint",
    ) -> tuple[dict[str, Any] | None, str | None]:
        """Replaces raster_base with an AI-painted image, clears flattened vector_layers, pushes undo snapshot."""
        try:
            painted_img = await asyncio.to_thread(lambda: Image.open(io.BytesIO(painted_bytes)).convert("RGB"))
        except Exception as exc:
            return None, f"Could not decode AI-painted image: {exc}"

        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None, "No active Image Canvas window found."
            sess.push_undo_snapshot()
            sess.set_state(painted_img, [], action_label[:160])
            self._active_window_id = sess.window_id
            meta = sess.to_meta()

        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return meta, None

    async def apply_stroke(
        self,
        window_id: str,
        points: list[Any],
        *,
        color: str = "amber",
        stroke_width: float = 7.0,
        brush: str = "marker",
        opacity: float = 1.0,
    ) -> tuple[dict[str, Any] | None, str | None]:
        if not isinstance(points, list) or len(points) < 1:
            return None, "Stroke requires at least 1 point."
        norm_brush = _normalize_brush(brush)
        op = {
            "op": "draw",
            "type": "freehand",
            "points": points[:MAX_DRAW_POINTS],
            "color": color,
            "stroke_width": stroke_width,
            "brush": norm_brush,
            "opacity": _clamp(opacity, 0.05, 1.0),
            "smooth": True,
        }
        meta, _applied, err = await self.apply_operations(
            window_id,
            [op],
            default_brush=norm_brush,
            action_label=f"hand draw ({norm_brush})",
            render_quality="fast",
        )
        return meta, err

    async def add_shape(
        self,
        window_id: str,
        shape: dict[str, Any],
        *,
        default_brush: str = "marker",
    ) -> tuple[dict[str, Any] | None, str | None]:
        if not isinstance(shape, dict):
            return None, "Expected a shape object."
        meta, _applied, err = await self.apply_operations(
            window_id,
            [{"op": "draw", "shapes": [shape]}],
            default_brush=default_brush,
            action_label=f"added {shape.get('type', 'shape')}",
            render_quality="fast",
        )
        return meta, err

    async def modify_shapes(
        self,
        window_id: str | None,
        patches: list[dict[str, Any]],
        *,
        default_brush: str = "marker",
    ) -> tuple[dict[str, Any] | None, list[str], str | None]:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None, [], "No active Image Canvas window found."
            wid = sess.window_id
            cur_vectors = copy.deepcopy(sess.vector_layers)

        updated, applied = apply_shape_patches(
            cur_vectors,
            patches,
            normalize_fn=lambda item, idx: normalize_canvas_shape(item, default_brush=default_brush, stagger_index=idx),
            default_brush=default_brush,
        )
        if not applied:
            return None, [], "No matching shapes were modified."

        with self._lock:
            sess = self._sessions.get(wid)
            if sess is None:
                return None, [], "Image Canvas window was closed during edit."
            sess.push_undo_snapshot()
            sess.set_state(sess.raster_base, updated, f"Modified: {', '.join(applied[:3])}")
            self._active_window_id = wid
            meta = sess.to_meta()

        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return meta, applied, None

    async def erase_at_point(
        self,
        window_id: str | None,
        x: float,
        y: float,
        *,
        radius: float = 28.0,
    ) -> tuple[dict[str, Any] | None, list[str], str | None]:
        """Removes vector shapes intersecting normalized (x, y), or restores original raster pixels there."""
        op = {
            "op": "draw",
            "type": "freehand",
            "brush": "eraser",
            "points": [[_clamp(x, 0.0, 1000.0), _clamp(y, 0.0, 1000.0)]],
            "stroke_width": max(10.0, radius),
        }
        return await self.apply_operations(window_id, [op], default_brush="eraser", action_label="erase")

    async def undo(self, window_id: str | None = None) -> tuple[bool, dict[str, Any] | None, str]:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return False, None, "No active Image Canvas window found."
            self._cancel_bg_refine_locked(sess.window_id)
            if not sess.undo_stack:
                return False, sess.to_meta(), "Nothing to undo."
            sess.redo_stack.append((sess.raster_base.copy(), copy.deepcopy(sess.vector_layers)))
            if len(sess.redo_stack) > MAX_HISTORY_STEPS:
                sess.redo_stack.pop(0)
            prev_raster, prev_vectors = sess.undo_stack.pop()
            sess.set_state(prev_raster, prev_vectors, "Undo", quality="high", streaming_status="")
            self._active_window_id = sess.window_id
            meta = sess.to_meta()
        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return True, meta, f"Undid last edit (undo stack: {meta['undo_depth']}, redo stack: {meta['redo_depth']})."

    async def redo(self, window_id: str | None = None) -> tuple[bool, dict[str, Any] | None, str]:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return False, None, "No active Image Canvas window found."
            self._cancel_bg_refine_locked(sess.window_id)
            if not sess.redo_stack:
                return False, sess.to_meta(), "Nothing to redo."
            sess.undo_stack.append((sess.raster_base.copy(), copy.deepcopy(sess.vector_layers)))
            if len(sess.undo_stack) > MAX_HISTORY_STEPS:
                sess.undo_stack.pop(0)
            nxt_raster, nxt_vectors = sess.redo_stack.pop()
            sess.set_state(nxt_raster, nxt_vectors, "Redo", quality="high", streaming_status="")
            self._active_window_id = sess.window_id
            meta = sess.to_meta()
        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return True, meta, f"Redid edit (undo stack: {meta['undo_depth']}, redo stack: {meta['redo_depth']})."

    async def reset(self, window_id: str | None = None) -> tuple[bool, dict[str, Any] | None, str]:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return False, None, "No active Image Canvas window found."
            self._cancel_bg_refine_locked(sess.window_id)
            sess.push_undo_snapshot()
            sess.set_state(sess.original.copy(), [], "Reset to original", quality="high", streaming_status="")
            self._active_window_id = sess.window_id
            meta = sess.to_meta()
        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return True, meta, "Reset canvas image back to original capture."

    async def retake(
        self,
        window_id: str,
        *,
        source: str | None = None,
        camera: str | None = None,
        monitor: str | None = None,
    ) -> tuple[dict[str, Any] | None, str | None]:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None, "No active Image Canvas window found."
            src = str(source or sess.source).strip().lower()
            cam = camera if camera is not None else sess.camera_selector
            mon = monitor if monitor is not None else sess.monitor_selector
            reg = sess.region_box if source is None else None
            wid = sess.window_id
        return await self.capture(
            source=src,
            camera=cam,
            monitor=mon,
            region_box=reg,
            window_id=wid,
        )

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
                return None, "No active Image Canvas window found."
            if size is not None:
                preset = VALID_SIZE_PRESETS.get(str(size).strip().lower())
                if preset is not None:
                    sess.bounds["width"], sess.bounds["height"] = preset
            if width is not None:
                sess.bounds["width"] = int(_clamp(width, MIN_WINDOW_WIDTH, MAX_WINDOW_WIDTH))
            if height is not None:
                sess.bounds["height"] = int(_clamp(height, MIN_WINDOW_HEIGHT, MAX_WINDOW_HEIGHT))
            if position is not None:
                pos = str(position).strip().lower()
                if pos in VALID_POSITIONS:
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
            await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return meta, None

    async def save_image(
        self,
        window_id: str | None = None,
        *,
        filename: str | None = None,
        directory: Path | None = None,
    ) -> tuple[Path | None, dict[str, Any] | None, str | None]:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None, None, "No active Image Canvas window found."
            # Always upgrade to 2x AA high quality for Save PNG/JPEG
            img_copy = sess.rendered_image(quality="high")
            wid = sess.window_id

        explicit_dir, safe_name = _sanitize_image_filename(filename)
        target_dir = directory or explicit_dir or _default_pictures_dir()
        target_dir.mkdir(parents=True, exist_ok=True)
        dest = target_dir / safe_name
        if dest.exists() and not filename:
            stem, suf = dest.stem, dest.suffix
            for idx in range(1, 1000):
                cand = target_dir / f"{stem}_{idx}{suf}"
                if not cand.exists():
                    dest = cand
                    break

        def _write_sync() -> None:
            if dest.suffix.lower() in (".jpg", ".jpeg"):
                img_copy.convert("RGB").save(dest, format="JPEG", quality=92, optimize=True)
            else:
                img_copy.save(dest, format="PNG", optimize=True)

        await asyncio.to_thread(_write_sync)
        with self._lock:
            sess = self._sessions.get(wid)
            if sess is None:
                return dest, None, None
            sess.last_saved_path = str(dest)
            sess.last_action = f"Saved {dest.name}"
            sess.updated_at_ms = int(time.time() * 1000)
            meta = sess.to_meta()

        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return dest, meta, None

    async def close(self, window_id: str | None = None) -> int:
        closed_ids: list[str] = []
        with self._lock:
            wid = str(window_id or "").strip()
            if wid:
                self._cancel_bg_refine_locked(wid)
                sess = self._sessions.get(wid)
                if sess is not None:
                    self._archive_session_locked(sess)
                    del self._sessions[wid]
                    closed_ids.append(wid)
                    if self._active_window_id == wid:
                        self._active_window_id = next(iter(self._sessions.keys()), None)
            else:
                self._cancel_bg_refine_locked(None)
                if self._sessions:
                    latest = (
                        self._sessions.get(self._active_window_id)
                        if self._active_window_id and self._active_window_id in self._sessions
                        else max(self._sessions.values(), key=lambda s: s.updated_at_ms)
                    )
                    if latest is not None:
                        self._archive_session_locked(latest)
                closed_ids = list(self._sessions.keys())
                self._sessions.clear()
                self._active_window_id = None

        for cid in closed_ids:
            await self._broadcast({"type": "image_canvas_closed", "window_id": cid})
        return len(closed_ids)

    async def restore_last_closed(self) -> dict[str, Any] | None:
        """Re-opens the most recently closed Image Canvas with its raster_base and vector_layers intact."""
        evicted_ids: list[str] = []
        with self._lock:
            snap = self._last_closed_snapshot
            if snap is None:
                return None
            while len(self._sessions) >= MAX_CANVAS_WINDOWS:
                oldest = min(self._sessions.values(), key=lambda s: s.updated_at_ms)
                del self._sessions[oldest.window_id]
                evicted_ids.append(oldest.window_id)

            orig_wid = str(snap.get("window_id") or "").strip()
            wid = orig_wid if (orig_wid and orig_wid not in self._sessions) else f"canvas_{uuid.uuid4().hex[:8]}"
            restored_bounds = dict(snap.get("bounds") or {})
            restored_bounds["bounds_seq"] = int(restored_bounds.get("bounds_seq", 1)) + 1
            sess = ImageCanvasSession(
                window_id=wid,
                image=snap["raster_base"].copy(),
                source=str(snap.get("source") or "screen"),
                source_detail=str(snap.get("source_detail") or "Restored Canvas"),
                title=str(snap.get("title") or "Restored Canvas"),
                camera_selector=snap.get("camera_selector"),
                monitor_selector=snap.get("monitor_selector"),
                region_box=snap.get("region_box"),
                bounds=restored_bounds,
                vector_layers=copy.deepcopy(snap.get("vector_layers") or []),
            )
            sess.original = snap["original"].copy()
            sess.last_saved_path = snap.get("last_saved_path")
            sess.last_action = f"Restored closed canvas ({len(sess.vector_layers)} vector shape(s))"
            self._sessions[wid] = sess
            self._active_window_id = wid
            meta = sess.to_meta()

        for eid in evicted_ids:
            await self._broadcast({"type": "image_canvas_closed", "window_id": eid})
        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return meta

    def stop(self) -> None:
        with self._lock:
            self._cancel_bg_refine_locked(None)
            self._sessions.clear()
            self._active_window_id = None
            self._last_closed_snapshot = None


def _build_routed_gemini_client(ctx: ToolContext, model: str, thinking_level: str) -> Any:
    try:
        return ctx.gemini_factory(model, thinking_level)  # type: ignore[call-arg]
    except TypeError:
        try:
            return ctx.gemini_factory(model_override=model, thinking_level_override=thinking_level)  # type: ignore[call-arg]
        except TypeError:
            return ctx.gemini_factory()


async def _invoke_vision_json(
    client: Any,
    images: list[tuple[str, bytes]],
    prompt: str,
    system_instruction: str,
    max_output_tokens: int = 8192,
    response_mime_type: str | None = "application/json",
) -> str:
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


async def _invoke_vision_json_stream(
    client: Any,
    images: list[tuple[str, bytes]],
    prompt: str,
    system_instruction: str,
    max_output_tokens: int = 8192,
    response_mime_type: str | None = "application/json",
    on_text_delta: Callable[[str], Awaitable[None] | None] | None = None,
) -> str:
    """
    v6.3.0: Invokes `analyze_images_stream` for incremental SSE streaming on Image Canvas edits,
    gracefully falling back to `_invoke_vision_json` for non-streaming mock clients.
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

    raw_resp = await _invoke_vision_json(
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


def _build_canvas_editor_vision_prompt(user_prompt: str, default_brush: str, img_w: int, img_h: int) -> str:
    return (
        f"Image Canvas Edit Request: {user_prompt}\n"
        f"Current canvas image resolution: {img_w}x{img_h}.\n"
        f"Default drawing brush: '{default_brush}'.\n\n"
        "A translucent 10x10 0..1000 calibration grid (ticks 100..900 along top & left borders) is temporarily "
        "overlaid on this image for exact coordinate measurement ONLY — read exact coordinates off the grid and NEVER redraw the grid itself!\n"
        "Inspect the provided canvas image carefully and produce a SINGLE-LINE COMPACT MINIFIED JSON object "
        "with key 'operations' containing the exact pixel-aligned editing & drawing operations to fulfill the request!\n"
        "Coordinate system: ALL coordinates & boxes MUST be INTEGER 0..1000 values ONLY (never decimals like 412.67) "
        "where x=0 is left, x=1000 is right, y=0 is top, y=1000 is bottom. Boxes are ALWAYS [x1, y1, x2, y2].\n\n"
        "Supported operations (emit individual flat shape objects inside 'operations' so each stroke streams live, or group via {\"op\":\"draw\",\"shapes\":[...]}):\n"
        '- Shapes (optional semantic "id", non-default "opacity", "rotation", "fill_gradient", "shadow":true, "brush"):\n'
        '    {"id":"hat_brim","type":"freehand","brush":"marker","points":[[420,200],[500,150],[580,200]],"color":"amber","stroke_width":7}\n'
        '    {"id":"main_arrow","type":"arrow","from":[120,240],"to":[480,360],"curve":0.2,"color":"red","stroke_width":7,"label":"Look here"}\n'
        '    {"type":"line","brush":"highlighter","from":[180,320],"to":[620,320],"color":"yellow","stroke_width":26}\n'
        '    {"type":"rect"|"rounded_rect","box":[200,200,500,400],"color":"cyan","stroke_width":6,"label":"Subject"}\n'
        '    {"type":"circle"|"ellipse","x":500,"y":400,"rx":120,"ry":90,"color":"emerald","stroke_width":7}\n'
        '    {"type":"polygon"|"star","x":500,"y":400,"radius":70,"inner_radius":30,"sides":5,"color":"amber","fill":true}\n'
        '    {"type":"callout","x":120,"y":80,"width":260,"height":100,"tail":[420,280],"text":"Nice!","color":"cyan"}\n'
        '    {"type":"bracket","from":[100,200],"to":[100,500],"style":"curly","side":"left","color":"amber","label":"Group"}\n'
        '    {"type":"badge_icon","icon":"check","x":300,"y":200,"size":28,"color":"emerald"}\n'
        '    {"type":"svg_path","brush":"calligraphy","d":"M 200 400 C 300 200 500 200 600 400","color":"amber","stroke_width":8}\n'
        '    {"type":"text","x":500,"y":120,"text":"Label","size":22,"color":"white"}\n'
        '    {"type":"textbox","x":550,"y":100,"width":360,"title":"Note","text":"Line 1\\nLine 2","box_style":"glass","color":"amber","size":16}\n'
        '- AI Generative Paint: {"op":"ai_paint","prompt":"photorealistic / painterly transformation..."}\n'
        '- Caption bar: {"op":"caption","text":"Bottom caption","position":"bottom|top"}\n'
        '- Geometry: {"op":"crop","box":[x1,y1,x2,y2]} or {"op":"crop","aspect":"1:1|16:9|4:3|9:16"}, '
        '{"op":"rotate","degrees":90}, {"op":"flip","direction":"horizontal|vertical"}, '
        '{"op":"resize","scale":0.8}, {"op":"border","width":18,"color":"amber"}\n'
        '- Color & Tone: {"op":"brightness","factor":1.2}, {"op":"contrast","factor":1.25}, '
        '{"op":"saturation","factor":1.3}, {"op":"warmth","amount":0.3}, {"op":"sharpness","factor":1.8}, {"op":"auto_enhance"}\n'
        '- Filters: {"op":"grayscale"}, {"op":"sepia","strength":0.9}, {"op":"invert"}, '
        '{"op":"blur","radius":5}, {"op":"pixelate","block_size":14}, {"op":"posterize","bits":3}, '
        '{"op":"vignette","strength":0.6}, {"op":"sketch"}, {"op":"edge_detect"}\n'
        '- Privacy & Focus Regions: {"op":"blur_region","box":[x1,y1,x2,y2],"radius":20}, '
        '{"op":"pixelate_region","box":[x1,y1,x2,y2],"block_size":16}, '
        '{"op":"redact_region","box":[x1,y1,x2,y2],"color":"black","label":"REDACTED"}, '
        '{"op":"spotlight_region","box":[x1,y1,x2,y2],"dim":0.65,"color":"amber"}\n\n'
        "Rules:\n"
        "- Return ONLY valid single-line minified JSON: {\"operations\":[...]} with ZERO markdown fences and ZERO extra prose.\n"
        "- Use INTEGER 0..1000 coordinates ONLY (never decimals) and OMIT default fields (smooth:true, opacity:1.0, rotation:0, shadow:false, closed:false, fill:false, dashed:false, arrow_head:'single').\n"
        "- Align every region box, arrow, circle, hat, mustache, label, callout, or blur/spotlight box pixel-accurately onto the real objects/faces/text using the calibration grid!\n"
        "- Use 1 to 48 shapes and up to 32 points per smooth freehand curve; give shapes descriptive semantic IDs."
    )


def _resolve_canvas_manager(explicit: ImageCanvasManager | None, ctx: ToolContext) -> ImageCanvasManager | None:
    if explicit is not None:
        return explicit
    if ctx.image_canvas_manager is not None:
        return ctx.image_canvas_manager
    return getattr(ctx.orchestrator, "image_canvas_manager", None)


class CaptureImageWindowTool(JarvisTool):
    spec = ToolSpec(
        name="capture_image_window",
        description=(
            "Captures an image from ANY Windows PC camera (integrated webcam, USB webcams, virtual cameras) OR "
            "from ANY desktop monitor / screen region (with Privacy Shield & automatic canvas hide) and displays it "
            "inside a small, movable, resizable floating Stark Image Canvas window ready for live drawing & editing."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "source",
                "string",
                "Capture source: 'camera' (PC webcam / USB camera) or 'screen' (desktop monitor / region).",
                required=True,
                enum=list(VALID_SOURCES),
            ),
            ToolParam(
                "camera",
                "string",
                "Optional camera index ('0', '1', ...) or name substring (e.g. 'usb', 'webcam') when source='camera'.",
            ),
            ToolParam(
                "monitor",
                "string",
                "Optional monitor selector ('primary', 'left', 'right', 'secondary', '1', '2') when source='screen'.",
            ),
            ToolParam(
                "region_box",
                "string",
                "Optional crop region '[x1, y1, x2, y2]' in 0..1000 normalized screen/frame coordinates.",
            ),
            ToolParam("title", "string", "Optional title shown in the floating canvas window header."),
            ToolParam(
                "position",
                "string",
                "Initial floating window screen anchor (default 'top_right').",
                enum=list(VALID_POSITIONS),
            ),
            ToolParam("width", "integer", "Optional initial window width in px (280..1400, default 460)."),
            ToolParam("height", "integer", "Optional initial window height in px (230..1000, default 360)."),
            ToolParam("window_id", "string", "Optional existing canvas window ID to recapture/update in place."),
            ToolParam(
                "analyze_prompt",
                "string",
                "Optional visual question to immediately analyze the newly captured image via Gemini Vision.",
            ),
        ],
    )

    def __init__(self, manager: ImageCanvasManager | None = None) -> None:
        self._manager = manager

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        manager = _resolve_canvas_manager(self._manager, ctx)
        if manager is None:
            return ToolResult.fail("Image Canvas manager is not initialized.")

        source = str(args.get("source") or "").strip().lower()
        if source not in VALID_SOURCES:
            return ToolResult.fail("capture_image_window requires source='camera' or source='screen'.")

        meta, err = await manager.capture(
            source=source,
            camera=args.get("camera"),
            monitor=args.get("monitor"),
            region_box=args.get("region_box"),
            title=args.get("title"),
            position=args.get("position"),
            width=_coerce_int(args.get("width")),
            height=_coerce_int(args.get("height")),
            window_id=args.get("window_id"),
        )
        if err or meta is None:
            return ToolResult.fail(err or "Failed to capture image.")

        analysis_text = ""
        analyze_prompt = str(args.get("analyze_prompt") or "").strip()
        if analyze_prompt:
            if ctx.settings_store.current.gemini_api_key.strip():
                jpg_info = manager.get_image_jpeg(meta["window_id"])
                if jpg_info is not None:
                    _, jpg = jpg_info
                    try:
                        analysis_text = await ctx.gemini_factory().analyze_images(
                            images=[(f"Image Canvas ({meta['title']})", jpg)],
                            prompt=analyze_prompt,
                            system_instruction="You are J.A.R.V.I.S. image canvas vision module. Answer concisely and accurately.",
                        )
                    except Exception as exc:
                        analysis_text = f"(Vision analysis failed: {exc})"
            else:
                analysis_text = "(Gemini API key not configured for visual analysis.)"

        summary = (
            f"Captured {meta['source_detail']} ({meta['width']}x{meta['height']}) into floating canvas "
            f"window '{meta['title']}' (window_id={meta['window_id']})."
        )
        if analysis_text:
            summary += f"\nVisual Analysis: {analysis_text}"
        return ToolResult.ok(
            summary,
            data={"canvas": meta, "window_id": meta["window_id"], "analysis": analysis_text or None},
        )


class EditImageWindowTool(JarvisTool):
    spec = ToolSpec(
        name="edit_image_window",
        description=(
            "Edits, draws vector layers, or runs AI generative paint directly onto an open floating Image Canvas window "
            "(2x anti-aliased non-destructive vector layers + 20-step Undo/Redo). "
            "Pass `operations_json` for instant deterministic edits/filters/crops/region-redaction/captions/drawings/ai_paint, "
            "OR pass `prompt` for Calibration-Grid Vision-guided edits with optional 2-pass visual self-verification (`verify`) "
            "or generative photorealistic/painterly editing (`mode='paint'` or auto-detected)."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "operations_json",
                "string",
                "JSON array of operations (draw, ai_paint, caption, crop, rotate, flip, resize, border, brightness, contrast, "
                "saturation, warmth, sharpness, auto_enhance, grayscale, sepia, invert, blur, pixelate, posterize, "
                "vignette, sketch, edge_detect, blur_region, pixelate_region, redact_region, spotlight_region).",
            ),
            ToolParam(
                "prompt",
                "string",
                "Natural-language Vision-guided edit, vector drawing, or AI generative paint instruction.",
            ),
            ToolParam(
                "brush",
                "string",
                "Default brush style for drawing operations ('marker', 'highlighter', 'pen', 'neon', 'pencil', 'airbrush', 'calligraphy', 'eraser').",
                enum=list(VALID_BRUSHES),
            ),
            ToolParam(
                "mode",
                "string",
                "Editing mode: 'auto' (default — auto-selects AI Paint for photorealistic/painterly prompts, else crisp vector/filter ops), 'vector', or 'paint' (Gemini native multimodal image editing).",
                enum=list(VALID_EDIT_MODES),
            ),
            ToolParam(
                "verify",
                "boolean",
                "Optional 2-pass visual self-verification toggle (auto-enabled on complex sketches/portraits/diagrams or >=5 shapes; set false to skip).",
            ),
            ToolParam(
                "complexity",
                "string",
                "Model routing hint for Vision-guided prompt mode ('auto', 'simple', 'complex', 'frontier').",
                enum=list(VALID_COMPLEXITY_CHOICES),
            ),
            ToolParam(
                "window_id",
                "string",
                "Target floating canvas window_id (optional; defaults to active canvas window).",
            ),
        ],
    )

    def __init__(self, manager: ImageCanvasManager | None = None) -> None:
        self._manager = manager

    async def _run_ai_paint(
        self,
        manager: ImageCanvasManager,
        target_wid: str,
        paint_prompt: str,
        ctx: ToolContext,
        aspect_ratio: str | None = None,
    ) -> tuple[dict[str, Any] | None, str, str, str | None]:
        """Executes Phase 4 Gemini native image editing (`edit_image_with_ai`) and updates the canvas session."""
        if not ctx.settings_store.current.gemini_api_key.strip():
            return None, "", "", "Gemini API key is required for AI generative paint mode."
        jpg_info = manager.get_image_jpeg(target_wid, max_width=1440)
        if jpg_info is None:
            return None, "", "", "Target Image Canvas window is no longer available."
        _, jpg_bytes = jpg_info
        client = ctx.gemini_factory()
        if not hasattr(client, "edit_image_with_ai"):
            return None, "", "", "Active LLM client does not support native AI image editing."
        painted_bytes, note_or_err, model_used = await client.edit_image_with_ai(
            jpg_bytes,
            paint_prompt,
            mime_type="image/jpeg",
            aspect_ratio=aspect_ratio,
        )
        if not painted_bytes:
            return None, "", model_used, f"AI Paint failed: {note_or_err}"
        meta, err = await manager.apply_painted_image(
            target_wid,
            painted_bytes,
            action_label=f"AI Paint: {paint_prompt[:64]}",
        )
        if err or meta is None:
            return None, "", model_used, err or "Could not apply AI-painted image."
        return meta, note_or_err, model_used, None

    async def _verify_and_refine_draw_ops(
        self,
        base_img: Image.Image,
        ops: list[dict[str, Any]],
        user_prompt: str,
        default_brush: str,
        ctx: ToolContext,
    ) -> tuple[list[dict[str, Any]], bool]:
        """
        Pass 2 Visual Self-Verification for Image Canvas drawings:
        Composites Pass-1 draw shapes onto an off-screen copy of `base_img` (with light edge ticks),
        asks Gemini Vision (`gemini-4-hydrogen`, `LOW`, JSON) to critique alignment/overlaps/clipping/legibility,
        and applies returned surgical patches before displaying.
        """
        draw_shapes: list[dict[str, Any]] = []
        non_draw_ops: list[dict[str, Any]] = []
        for op in ops:
            op_name = str(op.get("op") or op.get("operation") or op.get("action") or op.get("type") or "").strip().lower()
            if op_name == "draw" or op_name in _DRAW_SHAPE_OPS:
                extracted, _ = _extract_draw_shapes_from_op(op, default_brush)
                draw_shapes.extend(extracted)
            else:
                non_draw_ops.append(op)

        if not draw_shapes:
            return ops, False

        draw_shapes = ensure_semantic_shape_ids(draw_shapes)

        def _render_preview_jpeg() -> bytes:
            comp, _ = render_vector_layers_onto_image(
                base_img,
                draw_shapes,
                default_brush=default_brush,
                quality="fast",
            )
            if comp.width > CANVAS_VISION_MAX_WIDTH:
                ratio = CANVAS_VISION_MAX_WIDTH / float(comp.width)
                comp = comp.resize((CANVAS_VISION_MAX_WIDTH, max(1, int(comp.height * ratio))), Image.Resampling.LANCZOS)
            ticked = overlay_calibration_grid_pil(comp, light_ticks_only=True)
            return _encode_pil_jpeg_sync(ticked, quality=CANVAS_VISION_JPEG_QUALITY)

        preview_jpg = await asyncio.to_thread(_render_preview_jpeg)
        verify_prompt = build_verification_prompt(user_prompt, draw_shapes, surface_label="image canvas")
        critic_client = _build_routed_gemini_client(ctx, "gemini-4-hydrogen", "LOW")
        try:
            raw_critique = await _invoke_vision_json(
                critic_client,
                [("Pass-1 Rendered Canvas Preview", preview_jpg)],
                verify_prompt,
                "You are J.A.R.V.I.S. Visual Verification Critic. Return strictly valid single-line JSON only.",
                max_output_tokens=4096,
                response_mime_type="application/json",
            )
        except Exception as exc:
            log.debug("Image canvas Pass-2 verification skipped due to error: %s", exc)
            return ops, False

        critique = parse_verification_response(raw_critique)
        if not isinstance(critique, dict):
            return ops, False
        if critique.get("ok") is True:
            return [{"op": "draw", "shapes": draw_shapes}, *non_draw_ops], True

        patches = critique.get("patches")
        if not isinstance(patches, list) or not patches:
            return [{"op": "draw", "shapes": draw_shapes}, *non_draw_ops], True

        refined, _applied = apply_shape_patches(
            draw_shapes,
            patches,
            normalize_fn=lambda item, idx: normalize_canvas_shape(item, default_brush=default_brush, stagger_index=idx),
            default_brush=default_brush,
        )
        return [{"op": "draw", "shapes": refined}, *non_draw_ops], True

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        manager = _resolve_canvas_manager(self._manager, ctx)
        if manager is None:
            return ToolResult.fail("Image Canvas manager is not initialized.")

        wid = str(args.get("window_id") or "").strip() or None
        sess = manager.get_session(wid)
        if sess is None:
            return ToolResult.fail(
                "No open Image Canvas window found. Call capture_image_window(source='camera' or 'screen') first."
            )
        target_wid = sess.window_id
        brush = _normalize_brush(args.get("brush"), fallback="marker")
        mode = str(args.get("mode") or "auto").strip().lower()
        if mode not in VALID_EDIT_MODES:
            mode = "auto"
        verify_param = coerce_optional_bool(args.get("verify"))

        ops = parse_operations_payload(args.get("operations_json"))
        prompt = str(args.get("prompt") or "").strip()
        model_used = ""
        verified = False

        if not ops and not prompt:
            return ToolResult.fail("edit_image_window requires 'operations_json' or 'prompt'.")

        # Phase 4: Direct or auto-detected AI Generative Paint mode via prompt
        auto_paint = mode == "paint" or (
            mode == "auto" and bool(prompt) and not ops and bool(_AI_PAINT_PROMPT_HINT_RE.search(prompt))
        )
        if auto_paint and prompt:
            meta, note, paint_model, err = await self._run_ai_paint(manager, target_wid, prompt, ctx)
            if err or meta is None:
                return ToolResult.fail(err or "AI Paint failed.")
            note_suffix = f" Note: {note[:140]}" if note else ""
            return ToolResult.ok(
                f"AI-painted canvas '{meta['title']}' (window_id={meta['window_id']}, rev {meta['revision']}, "
                f"{meta['width']}x{meta['height']}) via {paint_model}.{note_suffix}",
                data={
                    "canvas": meta,
                    "applied": ["ai_paint"],
                    "model_used": paint_model,
                    "ai_paint": True,
                    "note": note or None,
                },
            )

        route_tier = "fast"
        complexity = str(args.get("complexity") or "auto").strip().lower()
        if complexity not in VALID_COMPLEXITY_CHOICES:
            complexity = "auto"

        refining_in_background = False
        base_snapshot: tuple[Image.Image, list[dict[str, Any]]] | None = None
        streamed_any_shapes = False
        undo_pushed_during_stream = False
        streamed_ops_raw: list[dict[str, Any]] = []

        if prompt:
            if not ctx.settings_store.current.gemini_api_key.strip():
                return ToolResult.fail(
                    "Gemini API key is required for Vision-guided prompt editing (or pass operations_json directly)."
                )
            route = route_model_for_task(
                prompt,
                ctx.settings_store.current,
                task_kind="draw",
                requested_complexity=complexity,
            )
            model_used = route.model
            route_tier = route.tier
            client = _build_routed_gemini_client(ctx, route.model, "LOW")

            # Snapshot pre-edit state and immediately broadcast "scanning" status pill at t=0
            base_snapshot = (sess.raster_base.copy(), copy.deepcopy(sess.vector_layers))
            await manager.set_streaming_status(target_wid, "scanning")

            def _build_gridded_canvas_jpeg() -> tuple[bytes, int, int]:
                rendered = sess.rendered_image(quality="high")
                iw, ih = rendered.size
                vis_img = rendered
                if vis_img.width > CANVAS_VISION_MAX_WIDTH:
                    ratio = CANVAS_VISION_MAX_WIDTH / float(vis_img.width)
                    vis_img = vis_img.resize(
                        (CANVAS_VISION_MAX_WIDTH, max(1, int(vis_img.height * ratio))),
                        Image.Resampling.LANCZOS,
                    )
                gridded_pil = overlay_calibration_grid_pil(vis_img)
                return _encode_pil_jpeg_sync(gridded_pil, quality=CANVAS_VISION_JPEG_QUALITY), iw, ih

            gridded_jpg, img_w, img_h = await asyncio.to_thread(_build_gridded_canvas_jpeg)
            vision_prompt = _build_canvas_editor_vision_prompt(
                prompt,
                default_brush=brush,
                img_w=img_w,
                img_h=img_h,
            )
            log.info(
                "edit_image_window Vision Editor [%s] -> %s (LOW): %s",
                route.tier,
                route.model,
                prompt[:80],
            )

            extractor = IncrementalShapeStreamExtractor(array_keys=("operations", "ops", "edits", "shapes"))
            pending_stream_shapes: list[dict[str, Any]] = []
            last_flush_mono = 0.0
            flushed_first = False
            saw_non_draw_op_in_stream = False

            async def _flush_canvas_shapes(*, force: bool = False) -> None:
                nonlocal pending_stream_shapes, last_flush_mono, flushed_first, streamed_any_shapes, undo_pushed_during_stream
                if not pending_stream_shapes:
                    return
                now_mono = time.monotonic()
                if not force and flushed_first and (now_mono - last_flush_mono) < STREAM_COALESCE_INTERVAL_SEC:
                    return
                batch = pending_stream_shapes
                pending_stream_shapes = []
                snap_arg = base_snapshot if not undo_pushed_during_stream else None
                res_meta = await manager.append_streamed_shapes(
                    target_wid,
                    batch,
                    default_brush=brush,
                    streaming_status="drawing",
                    push_undo_snapshot=snap_arg,
                )
                if res_meta is not None:
                    if snap_arg is not None:
                        undo_pushed_during_stream = True
                    streamed_any_shapes = True
                    last_flush_mono = now_mono
                    flushed_first = True

            async def _on_canvas_delta(delta: str) -> None:
                nonlocal saw_non_draw_op_in_stream
                new_items = extractor.feed(delta)
                if not new_items:
                    return
                for item in new_items:
                    if len(streamed_ops_raw) >= MAX_OPERATIONS_PER_CALL:
                        break
                    streamed_ops_raw.append(item)
                    if saw_non_draw_op_in_stream:
                        continue
                    oname = str(
                        item.get("op")
                        or item.get("operation")
                        or item.get("action")
                        or item.get("type")
                        or ""
                    ).strip().lower()
                    if oname == "draw" or oname in _DRAW_SHAPE_OPS:
                        extracted, _ = _extract_draw_shapes_from_op(item, brush)
                        non_eraser = [s for s in extracted if s.get("brush") != "eraser"]
                        if len(non_eraser) == len(extracted) and non_eraser:
                            pending_stream_shapes.extend(non_eraser)
                        else:
                            saw_non_draw_op_in_stream = True
                    else:
                        saw_non_draw_op_in_stream = True
                if pending_stream_shapes and not saw_non_draw_op_in_stream:
                    await _flush_canvas_shapes(force=not flushed_first)

            try:
                raw_resp = await _invoke_vision_json_stream(
                    client,
                    [(f"Canvas '{sess.title}' ({img_w}x{img_h})", gridded_jpg)],
                    vision_prompt,
                    "You are J.A.R.V.I.S. pixel-accurate Image Canvas Vision Editor. Return strictly valid minified JSON only.",
                    max_output_tokens=8192,
                    response_mime_type="application/json",
                    on_text_delta=_on_canvas_delta,
                )
            except Exception:
                await manager.set_streaming_status(target_wid, "")
                raise

            if not saw_non_draw_op_in_stream:
                await _flush_canvas_shapes(force=True)

            vision_ops = streamed_ops_raw if streamed_ops_raw else parse_operations_payload(raw_resp)
            if not vision_ops and not ops:
                await manager.set_streaming_status(target_wid, "")
                return ToolResult.fail(
                    f"Vision editor ({model_used}) did not return valid image operations for '{prompt[:80]}'."
                )
            ops = [*ops, *vision_ops]

        # Phase 4: Execute any inline `{"op": "ai_paint", ...}` ops in sequence with standard ops
        has_ai_paint_op = any(
            str(o.get("op") or o.get("operation") or o.get("action") or "").strip().lower() == "ai_paint"
            for o in ops
            if isinstance(o, dict)
        )

        draw_shape_count = 0
        for o in ops:
            oname = str(o.get("op") or o.get("operation") or o.get("action") or o.get("type") or "").strip().lower()
            if oname == "draw":
                draw_shape_count += len(o.get("shapes") or [o]) if isinstance(o.get("shapes"), list) else 1
            elif oname in _DRAW_SHAPE_OPS:
                draw_shape_count += 1

        needs_verify = (
            not has_ai_paint_op
            and draw_shape_count > 0
            and bool(ctx.settings_store.current.gemini_api_key.strip())
            and should_verify_drawing(
                prompt=prompt,
                complexity=complexity,
                verify_param=verify_param,
                route_tier=route_tier,
                shape_count=draw_shape_count,
            )
        )

        if has_ai_paint_op:
            if streamed_any_shapes and base_snapshot is not None:
                # Restore base snapshot cleanly before running sequential ai_paint batch
                await manager.finalize_streaming_edit(
                    target_wid,
                    new_raster=base_snapshot[0],
                    new_vectors=base_snapshot[1],
                    streaming_status="",
                    quality="high",
                )
            applied_all: list[str] = []
            last_meta: dict[str, Any] | None = None
            batch: list[dict[str, Any]] = []
            for o in ops:
                oname = str(o.get("op") or o.get("operation") or o.get("action") or "").strip().lower()
                if oname == "ai_paint":
                    if batch:
                        m_b, ap_b, err_b = await manager.apply_operations(target_wid, batch, default_brush=brush)
                        if err_b or m_b is None:
                            return ToolResult.fail(err_b or "Edit failed before ai_paint.")
                        last_meta = m_b
                        applied_all.extend(ap_b)
                        batch = []
                    p_txt = str(o.get("prompt") or prompt or "").strip()
                    p_ar = str(o.get("aspect_ratio") or "").strip() or None
                    m_p, _note, p_model, err_p = await self._run_ai_paint(manager, target_wid, p_txt, ctx, aspect_ratio=p_ar)
                    if err_p or m_p is None:
                        return ToolResult.fail(err_p or "AI Paint failed.")
                    last_meta = m_p
                    model_used = p_model or model_used
                    applied_all.append("ai_paint")
                else:
                    batch.append(o)
            if batch:
                m_b, ap_b, err_b = await manager.apply_operations(target_wid, batch, default_brush=brush)
                if err_b or m_b is None:
                    return ToolResult.fail(err_b or "Edit failed after ai_paint.")
                last_meta = m_b
                applied_all.extend(ap_b)
            if last_meta is None:
                return ToolResult.fail("No operations were applied.")
            meta = last_meta
            applied = applied_all
        elif base_snapshot is not None:
            # Reconcile complete Pass-1 op list cleanly from base_snapshot into 2x AA high quality in ONE undo step
            cur_sess = manager.get_session(target_wid)
            if cur_sess is None:
                return ToolResult.fail("Image Canvas window was closed during edit.")
            new_raster, new_vectors, applied = await asyncio.to_thread(
                _apply_layered_operations_sync,
                base_snapshot[0],
                base_snapshot[1],
                cur_sess.original.copy(),
                ops,
                brush,
            )
            if not applied:
                await manager.set_streaming_status(target_wid, "")
                return ToolResult.fail("None of the supplied image operations were recognized or applicable.")
            action_lbl = f"Edited: {prompt[:80]}" if prompt else f"Edited: {', '.join(applied[:4])}"
            snap_arg = base_snapshot if not undo_pushed_during_stream else None
            meta = await manager.finalize_streaming_edit(
                target_wid,
                new_raster=new_raster,
                new_vectors=new_vectors,
                action_label=action_lbl,
                streaming_status="refining" if needs_verify else "",
                quality="high",
                push_undo_snapshot=snap_arg,
            )
            if meta is None:
                return ToolResult.fail("Image Canvas window was closed during edit.")
        else:
            meta, applied, err = await manager.apply_operations(
                target_wid,
                ops,
                default_brush=brush,
                action_label=prompt[:80] if prompt else "",
                render_quality="high",
            )
            if err or meta is None:
                return ToolResult.fail(err or "Failed to edit canvas image.")
            if needs_verify:
                meta = await manager.set_streaming_status(target_wid, "refining") or meta

        # v6.3.0: Non-blocking background Pass-2 visual self-verification for Image Canvas
        if needs_verify:
            cur_sess = manager.get_session(target_wid)
            if cur_sess is not None and cur_sess.vector_layers:
                refining_in_background = True
                verify_base_raster = cur_sess.raster_base.copy()
                verify_vectors = copy.deepcopy(cur_sess.vector_layers)
                verify_prompt_txt = prompt or "Align canvas vector drawing cleanly"

                async def _bg_canvas_refine_worker() -> None:
                    try:
                        refined_ops, did_verify = await self._verify_and_refine_draw_ops(
                            verify_base_raster,
                            [{"op": "draw", "shapes": verify_vectors}],
                            verify_prompt_txt,
                            brush,
                            ctx,
                        )
                        if did_verify and refined_ops:
                            patched_vectors: list[dict[str, Any]] = []
                            for rop in refined_ops:
                                ex, _ = _extract_draw_shapes_from_op(rop, brush)
                                patched_vectors.extend(ex)
                            await manager.finalize_streaming_edit(
                                target_wid,
                                new_vectors=patched_vectors if patched_vectors else None,
                                streaming_status="",
                                quality="high",
                            )
                        else:
                            await manager.set_streaming_status(target_wid, "")
                    except asyncio.CancelledError:
                        return
                    except Exception as exc:
                        log.debug("Background canvas Pass-2 refine skipped: %s", exc)
                        await manager.set_streaming_status(target_wid, "")

                manager.register_bg_refine_task(target_wid, asyncio.create_task(_bg_canvas_refine_worker()))
            else:
                await manager.set_streaming_status(target_wid, "")

        model_suffix = f" via {model_used}" if model_used else ""
        verify_suffix = " [verified]" if verified else (" [refining]" if refining_in_background else "")
        shape_summary = summarize_shapes_brief(meta.get("vector_layers") or [])
        shapes_note = f" Shapes: {shape_summary}." if shape_summary else ""
        return ToolResult.ok(
            f"Updated canvas '{meta['title']}' (window_id={meta['window_id']}, rev {meta['revision']}, "
            f"{meta['width']}x{meta['height']}){model_suffix}{verify_suffix}: {', '.join(applied)}.{shapes_note}",
            data={
                "canvas": meta,
                "applied": applied,
                "model_used": model_used or None,
                "verified": verified,
                "refining_in_background": refining_in_background,
                "vector_count": meta.get("vector_count", 0),
            },
        )


class ControlImageWindowTool(JarvisTool):
    spec = ToolSpec(
        name="control_image_window",
        description=(
            "Controls an open floating Image Canvas window: move (position or x/y), resize (small/medium/large or width/height), "
            "undo, redo, reset to original, save PNG/JPEG to ~/Pictures/J.A.R.V.I.S (or custom path), inspect the current edited "
            "image via Gemini Vision, close one window, or close_all."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Control action to execute on the floating Image Canvas window.",
                required=True,
                enum=list(VALID_CONTROL_ACTIONS),
            ),
            ToolParam("window_id", "string", "Target canvas window_id (optional; defaults to active canvas)."),
            ToolParam(
                "position",
                "string",
                "Screen anchor for action='move'.",
                enum=list(VALID_POSITIONS),
            ),
            ToolParam(
                "size",
                "string",
                "Size preset for action='resize': 'small' (360x290), 'medium' (480x380), or 'large' (680x520).",
                enum=list(VALID_SIZE_PRESETS.keys()),
            ),
            ToolParam("x", "integer", "Explicit screen X coordinate in px for action='move'."),
            ToolParam("y", "integer", "Explicit screen Y coordinate in px for action='move'."),
            ToolParam("width", "integer", "Explicit window width in px (280..1400) for action='resize'."),
            ToolParam("height", "integer", "Explicit window height in px (230..1000) for action='resize'."),
            ToolParam(
                "filename",
                "string",
                "Optional filename or full path for action='save' (defaults to ~/Pictures/J.A.R.V.I.S/jarvis_canvas_<ts>.png).",
            ),
            ToolParam("question", "string", "Question for action='inspect' when analyzing the current canvas image."),
        ],
    )

    def __init__(self, manager: ImageCanvasManager | None = None) -> None:
        self._manager = manager

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        manager = _resolve_canvas_manager(self._manager, ctx)
        if manager is None:
            return ToolResult.fail("Image Canvas manager is not initialized.")

        action = str(args.get("action") or "").strip().lower()
        if action not in VALID_CONTROL_ACTIONS:
            return ToolResult.fail(
                f"Unknown action '{action}'. Expected one of: {', '.join(VALID_CONTROL_ACTIONS)}."
            )
        wid = str(args.get("window_id") or "").strip() or None

        if action == "close_all":
            n = await manager.close(None)
            return ToolResult.ok(
                f"Closed {n} floating image canvas window{'s' if n != 1 else ''}." if n else "No open image canvas windows to close.",
                data={"closed": n},
            )

        if action == "close":
            sess = manager.get_session(wid)
            if sess is None:
                return ToolResult.ok("No open image canvas window to close.", data={"closed": 0})
            target_id = sess.window_id
            n = await manager.close(target_id)
            return ToolResult.ok(f"Closed image canvas window '{target_id}'.", data={"closed": n, "window_id": target_id})

        if action == "undo":
            ok, meta, msg = await manager.undo(wid)
            return ToolResult.ok(msg, data={"canvas": meta, "undid": ok}) if meta else ToolResult.fail(msg)

        if action == "redo":
            ok, meta, msg = await manager.redo(wid)
            return ToolResult.ok(msg, data={"canvas": meta, "redid": ok}) if meta else ToolResult.fail(msg)

        if action == "reset":
            ok, meta, msg = await manager.reset(wid)
            return ToolResult.ok(msg, data={"canvas": meta, "reset": ok}) if ok else ToolResult.fail(msg)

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
                return ToolResult.fail(err or f"Could not {action} image canvas window.")
            b = meta["bounds"]
            pos_desc = f"({b['x']}, {b['y']})" if (b.get("x") is not None and b.get("y") is not None) else str(b.get("position") or "top_right")
            return ToolResult.ok(
                f"Updated image canvas '{meta['title']}' ({meta['window_id']}): {b['width']}x{b['height']} at {pos_desc}.",
                data={"canvas": meta},
            )

        if action == "save":
            saved_path, meta, err = await manager.save_image(wid, filename=args.get("filename"))
            if err or saved_path is None:
                return ToolResult.fail(err or "Could not save image canvas.")
            return ToolResult.ok(
                f"Saved image canvas to {saved_path}.",
                data={"path": str(saved_path), "canvas": meta},
            )

        if action == "inspect":
            if not ctx.settings_store.current.gemini_api_key.strip():
                return ToolResult.fail("Gemini API key is required to inspect the Image Canvas.")
            sess = manager.get_session(wid)
            if sess is None:
                return ToolResult.fail("No open Image Canvas window found to inspect.")
            jpg_info = manager.get_image_jpeg(sess.window_id)
            if jpg_info is None:
                return ToolResult.fail("Could not encode canvas image for inspection.")
            _, jpg_bytes = jpg_info
            question = str(args.get("question") or "Describe the current image in this canvas, including any edits or markings.").strip()
            answer = await ctx.gemini_factory().analyze_images(
                images=[(f"Image Canvas '{sess.title}' (rev {sess.revision}, {sess.current.width}x{sess.current.height})", jpg_bytes)],
                prompt=question,
                system_instruction="You are J.A.R.V.I.S. image canvas vision module. Describe accurately and concisely.",
            )
            return ToolResult.ok(answer, data={"window_id": sess.window_id, "revision": sess.revision})

        return ToolResult.fail(f"Unhandled action '{action}'.")


def image_canvas_tools(manager: ImageCanvasManager | None = None) -> list[JarvisTool]:
    return [
        CaptureImageWindowTool(manager),
        EditImageWindowTool(manager),
        ControlImageWindowTool(manager),
    ]
