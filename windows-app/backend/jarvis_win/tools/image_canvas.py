"""
J.A.R.V.I.S. v5.9.0 — Floating Movable & Resizable Image Canvas Window Backend.

Provides:
  - ImageCanvasSession & ImageCanvasManager: thread-safe / async-safe multi-window image
    editing studio (up to 4 concurrent floating windows, 20-step undo/redo stacks, original
    PIL image preservation, monotonic revision counter, bounds tracking, and /ws/ui broadcast).
  - apply_image_operations(): pure Pillow + NumPy editing engine supporting 25+ operations:
      * Drawing (`draw`): freehand, line, arrow, rect, rounded_rect, circle, ellipse, text,
        textbox (glass/paper/sticky/transparent/outline), brushes (marker/highlighter/pen/neon)
      * Caption bars (`caption`: top/bottom wrapped bars)
      * Geometry: crop (0..1000 box or aspect ratio), rotate, flip, resize, border
      * Color & Tone: brightness, contrast, saturation, warmth, sharpness, auto_enhance
      * Filters: grayscale, sepia, invert, blur, pixelate, posterize, vignette, sketch, edge_detect
      * Privacy & Focus Regions (0..1000 box): blur_region, pixelate_region, redact_region, spotlight_region
  - 3 AI Tools:
      * capture_image_window (PC camera or desktop monitor/region with Privacy Shield & auto-hide)
      * edit_image_window (direct operations_json OR Vision-guided Gemini 4 JSON prompt mode)
      * control_image_window (move, resize, undo, redo, reset, save, inspect, close, close_all)
"""

from __future__ import annotations

import asyncio
import datetime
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
MAX_OPERATIONS_PER_CALL = 48
MAX_DRAW_SHAPES = 48
MAX_DRAW_POINTS = 512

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
VALID_BRUSHES: tuple[str, ...] = ("marker", "highlighter", "pen", "neon")
VALID_TEXTBOX_STYLES: tuple[str, ...] = ("glass", "paper", "sticky", "transparent", "outline")
VALID_COMPLEXITY_CHOICES: tuple[str, ...] = ("auto", "simple", "complex", "frontier")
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

BRUSH_DEFAULT_WIDTHS: dict[str, float] = {
    "highlighter": 24.0,
    "marker": 7.0,
    "neon": 5.0,
    "pen": 3.0,
}

_HEX_COLOR_RE = re.compile(r"^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")
_CODE_FENCE_RE = re.compile(r"^\s*```(?:json)?\s*|\s*```\s*$", re.IGNORECASE)
_INVALID_FILENAME_RE = re.compile(r'[<>:"/\\|?*\x00-\x1f]+')
_ASPECT_RE = re.compile(r"^\s*(\d+(?:\.\d+)?)\s*[:/xX]\s*(\d+(?:\.\d+)?)\s*$")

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
    px = max(10, min(140, int(size)))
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


def _render_shape_onto_rgba(
    canvas: Image.Image,
    shape: dict[str, Any],
    default_brush: str = "marker",
) -> bool:
    """Renders a single normalized 0..1000 vector shape onto an RGBA canvas in-place."""
    raw_type = str(shape.get("type") or shape.get("shape") or shape.get("kind") or shape.get("op") or "").strip().lower()
    if raw_type in ("stroke", "polyline", "scribble"):
        raw_type = "freehand"
    elif raw_type in ("rectangle", "box"):
        raw_type = "rect"
    elif raw_type in ("oval",):
        raw_type = "ellipse"
    elif raw_type in ("label",):
        raw_type = "text"
    elif raw_type in ("text_box", "sticky", "sticky_note"):
        if raw_type in ("sticky", "sticky_note") and "box_style" not in shape and "style" not in shape:
            shape = dict(shape, box_style="sticky")
        raw_type = "textbox"

    w, h = canvas.size
    scale = max(0.55, min(w, h) / 600.0)
    brush = _normalize_brush(shape.get("brush"), fallback=default_brush)
    base_rgba = _parse_color_rgba(
        shape.get("color") or shape.get("stroke") or shape.get("text_color") or shape.get("accent_color"),
        default=(240, 180, 76, 255),
    )
    sw_raw = _coerce_float(shape.get("stroke_width") if shape.get("stroke_width") is not None else shape.get("width_px"))
    sw_norm = _clamp(sw_raw if sw_raw is not None else BRUSH_DEFAULT_WIDTHS.get(brush, 7.0), 1.0, 64.0)
    stroke_px = max(1, int(round(sw_norm * scale)))
    dashed = _coerce_bool(shape.get("dashed"), False)
    fill_raw = shape.get("fill")
    has_fill = False
    fill_rgba: tuple[int, int, int, int] = (base_rgba[0], base_rgba[1], base_rgba[2], 95)
    if isinstance(fill_raw, bool):
        has_fill = fill_raw
    elif isinstance(fill_raw, str) and fill_raw.strip():
        low_f = fill_raw.strip().lower()
        if low_f in ("true", "1", "yes"):
            has_fill = True
        elif low_f not in ("false", "0", "no", "none", "transparent"):
            has_fill = True
            parsed_f = _parse_color_rgba(fill_raw, default=(base_rgba[0], base_rgba[1], base_rgba[2], 140))
            fill_rgba = parsed_f

    # Brush alpha & glow preparation
    if brush == "highlighter":
        stroke_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], min(base_rgba[3], 108))
    elif brush == "marker":
        stroke_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], min(base_rgba[3], 242))
    else:
        stroke_rgba = (base_rgba[0], base_rgba[1], base_rgba[2], 255)

    layer = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    draw = ImageDraw.Draw(layer)
    drew = False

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
        draw.rounded_rectangle((bx1, by1, bx2, by2), radius=max(6, int(round(8 * scale))), fill=(8, 12, 20, 215), outline=(base_rgba[0], base_rgba[1], base_rgba[2], 220), width=max(1, int(round(1.5 * scale))))
        draw.text((bx1 + pad_x, by1 + pad_y - bbox[1]), clean_lbl, font=fnt, fill=(244, 247, 251, 255))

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
                draw.polygon(render_pts, fill=fill_rgba)
            _draw_thick_polyline(draw, render_pts, stroke_rgba, stroke_px, dashed=dashed)
            if shape.get("label"):
                _draw_label_pill(pts[0][0], pts[0][1], str(shape["label"]))
            drew = True
        elif len(pts) == 1:
            px, py = pts[0]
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
                _draw_thick_polyline(draw, curve_pts, stroke_rgba, stroke_px, dashed=dashed)
                prev_pt = curve_pts[-2]
            else:
                _draw_thick_polyline(draw, [p_from, p_to], stroke_rgba, stroke_px, dashed=dashed)
                prev_pt = p_from

            if raw_type == "arrow":
                ang = math.atan2(p_to[1] - prev_pt[1], p_to[0] - prev_pt[0])
                head_len = max(12.0 * scale, stroke_px * 3.1)
                head_spread = 0.46
                p1 = (p_to[0] - head_len * math.cos(ang - head_spread), p_to[1] - head_len * math.sin(ang - head_spread))
                p2 = (p_to[0] - head_len * math.cos(ang + head_spread), p_to[1] - head_len * math.sin(ang + head_spread))
                draw.polygon([p_to, p1, p2], fill=stroke_rgba)
            if shape.get("label"):
                _draw_label_pill((p_from[0] + p_to[0]) / 2.0, (p_from[1] + p_to[1]) / 2.0, str(shape["label"]))
            drew = True

    elif raw_type in ("rect", "rounded_rect"):
        pbox = _resolve_pixel_box(shape, w, h)
        if pbox is not None:
            cr_in = _coerce_float(shape.get("corner_radius") if shape.get("corner_radius") is not None else shape.get("rx"))
            default_cr = 14.0 if raw_type == "rounded_rect" else 0.0
            rad_px = int(round(_clamp(cr_in if cr_in is not None else default_cr, 0.0, 120.0) * scale))
            if rad_px > 0:
                draw.rounded_rectangle(
                    pbox,
                    radius=rad_px,
                    fill=fill_rgba if has_fill else None,
                    outline=stroke_rgba,
                    width=stroke_px,
                )
            else:
                draw.rectangle(
                    pbox,
                    fill=fill_rgba if has_fill else None,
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
            draw.ellipse(
                pbox,
                fill=fill_rgba if has_fill else None,
                outline=stroke_rgba,
                width=stroke_px,
            )
            if shape.get("label"):
                _draw_label_pill((pbox[0] + pbox[2]) / 2.0, float(pbox[1]), str(shape["label"]))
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
                # Subtle contrast shadow for crisp readability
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

            # Palette per box_style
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
            else:  # glass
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

    if brush == "neon" and raw_type not in ("text", "textbox"):
        glow = layer.filter(ImageFilter.GaussianBlur(radius=max(2.0, stroke_px * 0.9)))
        canvas.alpha_composite(glow)
        canvas.alpha_composite(glow)
        canvas.alpha_composite(layer)
    else:
        canvas.alpha_composite(layer)
    return True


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
    r_mul = 1.0 + amt * 0.24
    g_mul = 1.0 + amt * 0.06
    b_mul = 1.0 - amt * 0.24
    arr[:, :, 0] *= r_mul
    arr[:, :, 1] *= g_mul
    arr[:, :, 2] *= b_mul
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


def apply_image_operations(
    img: Image.Image,
    operations: list[dict[str, Any]],
    default_brush: str = "marker",
) -> tuple[Image.Image, list[str]]:
    """
    Applies a list of declarative image editing & drawing operations cleanly using Pillow + NumPy.
    Returns (edited_rgb_image, applied_operation_descriptions).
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

        # --- Drawing ---
        if op_name == "draw" or op_name in _DRAW_SHAPE_OPS:
            brush_ctx = _normalize_brush(raw_op.get("brush"), fallback=default_brush)
            shapes: list[dict[str, Any]] = []
            if op_name == "draw":
                raw_shapes = raw_op.get("shapes")
                if isinstance(raw_shapes, list):
                    shapes = [s for s in raw_shapes[:MAX_DRAW_SHAPES] if isinstance(s, dict)]
                elif isinstance(raw_op.get("shape"), dict):
                    shapes = [raw_op["shape"]]
                elif raw_op.get("type") or raw_op.get("kind"):
                    shapes = [raw_op]
            else:
                sh_copy = dict(raw_op)
                sh_copy.setdefault("type", op_name)
                shapes = [sh_copy]

            if shapes:
                rgba = cur.convert("RGBA")
                drawn_count = 0
                for sh in shapes:
                    if _render_shape_onto_rgba(rgba, sh, default_brush=brush_ctx):
                        drawn_count += 1
                if drawn_count > 0:
                    cur = rgba.convert("RGB")
                    applied.append(f"draw ({drawn_count} shape{'s' if drawn_count != 1 else ''})")
            continue

        # --- Caption ---
        if op_name == "caption":
            cur, desc = _apply_caption_bar(cur, raw_op)
            if desc:
                applied.append(desc)
            continue

        # --- Geometry ---
        if op_name == "crop":
            cur, desc = _apply_crop(cur, raw_op)
            if desc:
                applied.append(desc)
            continue

        if op_name == "rotate":
            deg = _coerce_float(raw_op.get("degrees") if raw_op.get("degrees") is not None else raw_op.get("angle"), 90.0)
            if deg is not None:
                expand = _coerce_bool(raw_op.get("expand"), True)
                bg = _parse_color_rgba(raw_op.get("bg_color"), default=(0, 0, 0, 255))[:3]
                # Positive degrees rotates clockwise (natural user expectation for Rotate 90 deg)
                cur = cur.rotate(-deg, resample=Image.Resampling.BICUBIC, expand=expand, fillcolor=bg)
                applied.append(f"rotate ({deg:g}°)")
            continue

        if op_name == "flip":
            direction = str(raw_op.get("direction") or raw_op.get("axis") or "horizontal").strip().lower()
            if direction in ("vertical", "v", "y"):
                cur = ImageOps.flip(cur)
                applied.append("flip (vertical)")
            else:
                cur = ImageOps.mirror(cur)
                applied.append("flip (horizontal)")
            continue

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
                cur = cur.resize((nw, nh), Image.Resampling.LANCZOS)
                applied.append(f"resize ({nw}x{nh})")
            continue

        if op_name == "border":
            bw = int(_clamp(_coerce_float(raw_op.get("width") or raw_op.get("size"), 16.0) or 16.0, 1, 200))
            col = _parse_color_rgba(raw_op.get("color"), default=(240, 180, 76, 255))[:3]
            cur = ImageOps.expand(cur, border=bw, fill=col)
            applied.append(f"border ({bw}px)")
            continue

        # --- Color & Tone ---
        if op_name == "brightness":
            delta = _coerce_float(raw_op.get("delta"))
            raw_f = _coerce_float(raw_op.get("factor") if raw_op.get("factor") is not None else raw_op.get("amount") if raw_op.get("amount") is not None else raw_op.get("value"))
            factor = (1.0 + delta) if (raw_f is None and delta is not None) else (raw_f if raw_f is not None else 1.2)
            factor = _clamp(factor, 0.1, 3.0)
            cur = ImageEnhance.Brightness(cur).enhance(factor)
            applied.append(f"brightness ({factor:.2f})")
            continue

        if op_name == "contrast":
            delta = _coerce_float(raw_op.get("delta"))
            raw_f = _coerce_float(raw_op.get("factor") if raw_op.get("factor") is not None else raw_op.get("amount") if raw_op.get("amount") is not None else raw_op.get("value"))
            factor = (1.0 + delta) if (raw_f is None and delta is not None) else (raw_f if raw_f is not None else 1.25)
            factor = _clamp(factor, 0.1, 3.0)
            cur = ImageEnhance.Contrast(cur).enhance(factor)
            applied.append(f"contrast ({factor:.2f})")
            continue

        if op_name in ("saturation", "color"):
            delta = _coerce_float(raw_op.get("delta"))
            raw_f = _coerce_float(raw_op.get("factor") if raw_op.get("factor") is not None else raw_op.get("amount") if raw_op.get("amount") is not None else raw_op.get("value"))
            factor = (1.0 + delta) if (raw_f is None and delta is not None) else (raw_f if raw_f is not None else 1.3)
            factor = _clamp(factor, 0.0, 3.0)
            cur = ImageEnhance.Color(cur).enhance(factor)
            applied.append(f"saturation ({factor:.2f})")
            continue

        if op_name in ("warmth", "temperature"):
            raw_v = _coerce_float(raw_op.get("amount") if raw_op.get("amount") is not None else raw_op.get("value") if raw_op.get("value") is not None else raw_op.get("factor"), 0.25)
            amt = float(raw_v if raw_v is not None else 0.25)
            if amt > 1.0:
                amt = amt - 1.0
            cur = _apply_warmth(cur, amt)
            applied.append(f"warmth ({amt:+.2f})")
            continue

        if op_name in ("sharpness", "sharpen"):
            raw_f = _coerce_float(raw_op.get("factor") if raw_op.get("factor") is not None else raw_op.get("amount") if raw_op.get("amount") is not None else raw_op.get("value"), 1.8)
            factor = _clamp(raw_f if raw_f is not None else 1.8, 0.0, 4.0)
            cur = ImageEnhance.Sharpness(cur).enhance(factor)
            applied.append(f"sharpness ({factor:.2f})")
            continue

        if op_name in ("auto_enhance", "enhance"):
            cur = ImageOps.autocontrast(cur, cutoff=1)
            cur = ImageEnhance.Contrast(cur).enhance(1.08)
            cur = ImageEnhance.Color(cur).enhance(1.08)
            cur = ImageEnhance.Sharpness(cur).enhance(1.15)
            applied.append("auto_enhance")
            continue

        # --- Filters ---
        if op_name in ("grayscale", "greyscale", "bw", "black_and_white"):
            cur = ImageOps.grayscale(cur).convert("RGB")
            applied.append("grayscale")
            continue

        if op_name == "sepia":
            strength = _clamp(_coerce_float(raw_op.get("strength") or raw_op.get("intensity"), 1.0) or 1.0, 0.0, 1.0)
            cur = _apply_sepia(cur, strength)
            applied.append("sepia")
            continue

        if op_name in ("invert", "negative"):
            cur = ImageOps.invert(cur)
            applied.append("invert")
            continue

        if op_name in ("blur", "gaussian_blur"):
            radius = _clamp(_coerce_float(raw_op.get("radius") or raw_op.get("strength"), 4.0) or 4.0, 0.5, 40.0)
            cur = cur.filter(ImageFilter.GaussianBlur(radius=radius))
            applied.append(f"blur (r={radius:g})")
            continue

        if op_name in ("pixelate", "mosaic"):
            bs = int(_clamp(_coerce_float(raw_op.get("block_size") or raw_op.get("size") or raw_op.get("strength"), 12.0) or 12.0, 2, 80))
            cur = _apply_pixelate_image(cur, bs)
            applied.append(f"pixelate ({bs}px)")
            continue

        if op_name == "posterize":
            bits = int(_clamp(_coerce_float(raw_op.get("bits") or raw_op.get("levels"), 3.0) or 3.0, 1, 6))
            cur = ImageOps.posterize(cur, bits)
            applied.append(f"posterize ({bits} bits)")
            continue

        if op_name == "vignette":
            strength = _clamp(_coerce_float(raw_op.get("strength") or raw_op.get("intensity"), 0.55) or 0.55, 0.05, 1.0)
            cur = _apply_vignette(cur, strength)
            applied.append("vignette")
            continue

        if op_name in ("sketch", "pencil_sketch"):
            cur = _apply_sketch(cur)
            applied.append("sketch")
            continue

        if op_name in ("edge_detect", "edges", "find_edges"):
            cur = cur.filter(ImageFilter.FIND_EDGES)
            cur = ImageEnhance.Contrast(cur).enhance(1.35)
            applied.append("edge_detect")
            continue

        # --- Privacy & Focus Regions (0..1000 [x1, y1, x2, y2]) ---
        if op_name == "blur_region":
            pbox = _resolve_pixel_box(raw_op, cur.width, cur.height)
            if pbox is not None:
                radius = _clamp(_coerce_float(raw_op.get("radius") or raw_op.get("strength"), 18.0) or 18.0, 2.0, 60.0)
                sub = cur.crop(pbox).filter(ImageFilter.GaussianBlur(radius=radius))
                cur.paste(sub, pbox[:2])
                applied.append("blur_region")
            continue

        if op_name == "pixelate_region":
            pbox = _resolve_pixel_box(raw_op, cur.width, cur.height)
            if pbox is not None:
                bs = int(_clamp(_coerce_float(raw_op.get("block_size") or raw_op.get("size"), 16.0) or 16.0, 3, 80))
                sub = _apply_pixelate_image(cur.crop(pbox), bs)
                cur.paste(sub, pbox[:2])
                applied.append("pixelate_region")
            continue

        if op_name == "redact_region":
            pbox = _resolve_pixel_box(raw_op, cur.width, cur.height)
            if pbox is not None:
                col = _parse_color_rgba(raw_op.get("color"), default=(10, 12, 16, 255))[:3]
                draw = ImageDraw.Draw(cur)
                draw.rectangle(pbox, fill=col)
                lbl = str(raw_op.get("label") or "").strip()[:48]
                if lbl:
                    fnt = _load_font(max(11, min(32, (pbox[3] - pbox[1]) // 2)), bold=True)
                    bbox = draw.textbbox((0, 0), lbl, font=fnt)
                    tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
                    tx = (pbox[0] + pbox[2] - tw) / 2.0
                    ty = (pbox[1] + pbox[3] - th) / 2.0 - bbox[1]
                    draw.text((tx, ty), lbl, font=fnt, fill=(244, 245, 247))
                applied.append("redact_region")
            continue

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
                cur = bg_img
                applied.append("spotlight_region")
            continue

    return cur, applied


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


class ImageCanvasSession:
    """In-memory editing session for a single floating Image Canvas window."""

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
        self.current: Image.Image = rgb.copy()
        self.undo_stack: list[Image.Image] = []
        self.redo_stack: list[Image.Image] = []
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
        self._png_cache: tuple[int, bytes] | None = None

    def push_undo_snapshot(self) -> None:
        self.undo_stack.append(self.current.copy())
        if len(self.undo_stack) > MAX_HISTORY_STEPS:
            self.undo_stack.pop(0)
        self.redo_stack.clear()

    def set_image(self, new_img: Image.Image, action_label: str) -> None:
        self.current = new_img.convert("RGB")
        self.revision += 1
        self.updated_at_ms = int(time.time() * 1000)
        self.last_action = action_label[:160]
        self._png_cache = None

    def png_bytes(self) -> bytes:
        if self._png_cache is not None and self._png_cache[0] == self.revision:
            return self._png_cache[1]
        buf = io.BytesIO()
        self.current.save(buf, format="PNG", optimize=False)
        data = buf.getvalue()
        self._png_cache = (self.revision, data)
        return data

    def jpeg_bytes(self, max_width: int = 1440, quality: int = 86) -> bytes:
        img = self.current
        if img.width > max_width:
            ratio = max_width / float(img.width)
            img = img.resize((max_width, max(1, int(img.height * ratio))), Image.Resampling.LANCZOS)
        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=quality, optimize=True)
        return buf.getvalue()

    def to_meta(self) -> dict[str, Any]:
        return {
            "window_id": self.window_id,
            "title": self.title,
            "source": self.source,
            "source_detail": self.source_detail,
            "width": self.current.width,
            "height": self.current.height,
            "original_width": self.original.width,
            "original_height": self.original.height,
            "revision": self.revision,
            "can_undo": len(self.undo_stack) > 0,
            "can_redo": len(self.redo_stack) > 0,
            "undo_depth": len(self.undo_stack),
            "redo_depth": len(self.redo_stack),
            "bounds": dict(self.bounds),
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
            # Most recently updated session
            return max(self._sessions.values(), key=lambda s: s.updated_at_ms)

    def get_image_png(self, window_id: str) -> bytes | None:
        with self._lock:
            sess = self._sessions.get(window_id)
            if sess is None:
                return None
            return sess.png_bytes()

    def get_image_jpeg(self, window_id: str | None = None, max_width: int = 1440) -> tuple[str, bytes] | None:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None
            return sess.window_id, sess.jpeg_bytes(max_width=max_width)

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
                existing.push_undo_snapshot()
                existing.source = src
                existing.source_detail = source_detail
                existing.camera_selector = str(camera) if camera is not None else existing.camera_selector
                existing.monitor_selector = str(monitor) if monitor is not None else existing.monitor_selector
                existing.region_box = norm_region
                if title:
                    existing.title = title.strip()[:80]
                existing.original = img.copy()
                existing.set_image(img, f"Recaptured from {source_detail}")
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
    ) -> tuple[dict[str, Any] | None, list[str], str | None]:
        if not operations:
            return None, [], "No image operations provided."
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return None, [], "No active Image Canvas window found. Capture a camera or screen image first."
            src_img = sess.current.copy()
            wid = sess.window_id

        edited, applied = await asyncio.to_thread(apply_image_operations, src_img, operations, default_brush)
        if not applied:
            return None, [], "None of the supplied image operations were recognized or applicable."

        with self._lock:
            sess = self._sessions.get(wid)
            if sess is None:
                return None, [], "Image Canvas window was closed during edit."
            sess.push_undo_snapshot()
            label = action_label or (", ".join(applied[:4]) + ("..." if len(applied) > 4 else ""))
            sess.set_image(edited, f"Edited: {label}")
            self._active_window_id = wid
            meta = sess.to_meta()

        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return meta, applied, None

    async def apply_stroke(
        self,
        window_id: str,
        points: list[Any],
        *,
        color: str = "amber",
        stroke_width: float = 7.0,
        brush: str = "marker",
    ) -> tuple[dict[str, Any] | None, str | None]:
        if not isinstance(points, list) or len(points) < 1:
            return None, "Stroke requires at least 1 point."
        op = {
            "op": "draw",
            "type": "freehand",
            "points": points[:MAX_DRAW_POINTS],
            "color": color,
            "stroke_width": stroke_width,
            "brush": _normalize_brush(brush),
            "smooth": True,
        }
        meta, _applied, err = await self.apply_operations(
            window_id,
            [op],
            default_brush=brush,
            action_label=f"hand draw ({_normalize_brush(brush)})",
        )
        return meta, err

    async def undo(self, window_id: str | None = None) -> tuple[bool, dict[str, Any] | None, str]:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return False, None, "No active Image Canvas window found."
            if not sess.undo_stack:
                return False, sess.to_meta(), "Nothing to undo."
            sess.redo_stack.append(sess.current.copy())
            if len(sess.redo_stack) > MAX_HISTORY_STEPS:
                sess.redo_stack.pop(0)
            prev = sess.undo_stack.pop()
            sess.set_image(prev, "Undo")
            self._active_window_id = sess.window_id
            meta = sess.to_meta()
        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return True, meta, f"Undid last edit (undo stack: {meta['undo_depth']}, redo stack: {meta['redo_depth']})."

    async def redo(self, window_id: str | None = None) -> tuple[bool, dict[str, Any] | None, str]:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return False, None, "No active Image Canvas window found."
            if not sess.redo_stack:
                return False, sess.to_meta(), "Nothing to redo."
            sess.undo_stack.append(sess.current.copy())
            if len(sess.undo_stack) > MAX_HISTORY_STEPS:
                sess.undo_stack.pop(0)
            nxt = sess.redo_stack.pop()
            sess.set_image(nxt, "Redo")
            self._active_window_id = sess.window_id
            meta = sess.to_meta()
        await self._broadcast({"type": "image_canvas_updated", "canvas": meta})
        return True, meta, f"Redid edit (undo stack: {meta['undo_depth']}, redo stack: {meta['redo_depth']})."

    async def reset(self, window_id: str | None = None) -> tuple[bool, dict[str, Any] | None, str]:
        with self._lock:
            sess = self.get_session(window_id)
            if sess is None:
                return False, None, "No active Image Canvas window found."
            sess.push_undo_snapshot()
            sess.set_image(sess.original.copy(), "Reset to original")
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
            img_copy = sess.current.copy()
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
            await self._broadcast({"type": "image_canvas_closed", "window_id": cid})
        return len(closed_ids)

    def stop(self) -> None:
        with self._lock:
            self._sessions.clear()
            self._active_window_id = None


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


def _build_canvas_editor_vision_prompt(user_prompt: str, default_brush: str, img_w: int, img_h: int) -> str:
    return (
        f"Image Canvas Edit Request: {user_prompt}\n"
        f"Current canvas image resolution: {img_w}x{img_h}.\n"
        f"Default drawing brush: '{default_brush}'.\n\n"
        "Inspect the provided canvas image carefully and produce a SINGLE-LINE COMPACT JSON object "
        "with key 'operations' containing the exact pixel-aligned editing & drawing operations to fulfill the request!\n"
        "Coordinate system: ALL coordinates & boxes are normalized 0..1000 where x=0 is left, x=1000 is right, "
        "y=0 is top, y=1000 is bottom. Boxes are ALWAYS [x1, y1, x2, y2].\n\n"
        "Supported operations:\n"
        '- Draw: {"op":"draw","shapes":[...]} where each shape can be:\n'
        '    {"type":"freehand","brush":"marker|highlighter|pen|neon","points":[[x,y],...],"color":"amber","stroke_width":7,"smooth":true,"closed":false,"fill":false}\n'
        '    {"type":"arrow","brush":"marker","from":[x1,y1],"to":[x2,y2],"curve":0.2,"color":"red","stroke_width":7,"label":"Look here"}\n'
        '    {"type":"line","brush":"highlighter","from":[x1,y1],"to":[x2,y2],"color":"yellow","stroke_width":24}\n'
        '    {"type":"rect"|"rounded_rect","box":[x1,y1,x2,y2],"color":"cyan","stroke_width":6,"fill":false,"label":"Subject"}\n'
        '    {"type":"circle"|"ellipse","x":500,"y":400,"rx":120,"ry":90,"color":"emerald","stroke_width":7,"fill":false}\n'
        '    {"type":"text","x":500,"y":120,"text":"Label","size":22,"color":"white","badge":true}\n'
        '    {"type":"textbox","x":550,"y":100,"width":360,"title":"Note","text":"Line 1\\nLine 2","box_style":"glass|paper|sticky|transparent|outline","color":"amber","size":16}\n'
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
        "- Return ONLY valid minified JSON: {\"operations\":[...]} with ZERO markdown fences and ZERO extra prose.\n"
        "- Align every region box, arrow, circle, hat, mustache, label, or blur/spotlight box pixel-accurately onto the real objects/faces/text in the image!\n"
        "- Keep freehand curves smooth and concise (<= 16 points per curve, <= 24 shapes total)."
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
            "Edits or draws directly onto an open floating Image Canvas window (with 20-step Undo/Redo). "
            "Pass `operations_json` for instant deterministic edits/filters/crops/region-redaction/captions/drawings, "
            "OR pass `prompt` for Vision-guided smart edits (inspects the CURRENT canvas image with auto-routed Gemini 4 Vision "
            "and applies pixel-aligned shapes, region blur/spotlight, crops, captions, and filters automatically)."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "operations_json",
                "string",
                "JSON array of operations (draw, caption, crop, rotate, flip, resize, border, brightness, contrast, "
                "saturation, warmth, sharpness, auto_enhance, grayscale, sepia, invert, blur, pixelate, posterize, "
                "vignette, sketch, edge_detect, blur_region, pixelate_region, redact_region, spotlight_region).",
            ),
            ToolParam(
                "prompt",
                "string",
                "Natural-language Vision-guided edit or drawing instruction applied pixel-accurately to the current canvas image.",
            ),
            ToolParam(
                "brush",
                "string",
                "Default brush style for drawing operations ('marker', 'highlighter', 'pen', 'neon').",
                enum=list(VALID_BRUSHES),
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

        ops = parse_operations_payload(args.get("operations_json"))
        prompt = str(args.get("prompt") or "").strip()
        model_used = ""

        if not ops and not prompt:
            return ToolResult.fail("edit_image_window requires 'operations_json' or 'prompt'.")

        if prompt:
            if not ctx.settings_store.current.gemini_api_key.strip():
                return ToolResult.fail(
                    "Gemini API key is required for Vision-guided prompt editing (or pass operations_json directly)."
                )
            complexity = str(args.get("complexity") or "auto").strip().lower()
            if complexity not in VALID_COMPLEXITY_CHOICES:
                complexity = "auto"
            route = route_model_for_task(
                prompt,
                ctx.settings_store.current,
                task_kind="draw",
                requested_complexity=complexity,
            )
            model_used = route.model
            # Force LOW thinking for crisp, fast, zero-truncation JSON operation output
            client = _build_routed_gemini_client(ctx, route.model, "LOW")
            jpg_info = manager.get_image_jpeg(target_wid, max_width=1440)
            if jpg_info is None:
                return ToolResult.fail("Target Image Canvas window is no longer available.")
            _, jpg_bytes = jpg_info
            vision_prompt = _build_canvas_editor_vision_prompt(
                prompt,
                default_brush=brush,
                img_w=sess.current.width,
                img_h=sess.current.height,
            )
            log.info(
                "edit_image_window Vision Editor [%s] -> %s (LOW): %s",
                route.tier,
                route.model,
                prompt[:80],
            )
            raw_resp = await _invoke_vision_json(
                client,
                [(f"Canvas '{sess.title}' ({sess.current.width}x{sess.current.height})", jpg_bytes)],
                vision_prompt,
                "You are J.A.R.V.I.S. pixel-accurate Image Canvas Vision Editor. Return strictly valid minified JSON only.",
                max_output_tokens=8192,
                response_mime_type="application/json",
            )
            vision_ops = parse_operations_payload(raw_resp)
            if not vision_ops and not ops:
                return ToolResult.fail(
                    f"Vision editor ({model_used}) did not return valid image operations for '{prompt[:80]}'."
                )
            ops = [*ops, *vision_ops]

        meta, applied, err = await manager.apply_operations(
            target_wid,
            ops,
            default_brush=brush,
            action_label=prompt[:80] if prompt else "",
        )
        if err or meta is None:
            return ToolResult.fail(err or "Failed to edit canvas image.")

        model_suffix = f" via {model_used}" if model_used else ""
        return ToolResult.ok(
            f"Updated canvas '{meta['title']}' (window_id={meta['window_id']}, rev {meta['revision']}, "
            f"{meta['width']}x{meta['height']}){model_suffix}: {', '.join(applied)}.",
            data={
                "canvas": meta,
                "applied": applied,
                "model_used": model_used or None,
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
