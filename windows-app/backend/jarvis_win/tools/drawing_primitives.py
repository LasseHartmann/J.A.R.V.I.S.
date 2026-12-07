"""
J.A.R.V.I.S. v6.1.0 — Shared Drawing Studio Primitives, Calibration Grid,
2-Pass Visual Verification, Post-Drawing Vision Refinement, Semantic Shape IDs,
Group Scale/Move/Restyle Patches, Tapered Ribbons & Full SVG Path Parser.

Imported by both `tools/visual_overlay.py` (live screen overlays) and
`tools/image_canvas.py` (floating movable/resizable Image Canvas windows).
"""

from __future__ import annotations

import copy
import io
import json
import math
import os
import re
from pathlib import Path
from typing import Any, Callable

from PIL import Image, ImageDraw, ImageFont

# --- Shared Drawing Studio Constants (Phases 1-3) ---

MAX_DRAW_SHAPES = 96
MAX_DRAW_POINTS = 512

VALID_BRUSHES: tuple[str, ...] = (
    "marker",
    "highlighter",
    "pen",
    "neon",
    "pencil",
    "airbrush",
    "calligraphy",
    "eraser",
)

BRUSH_DEFAULT_STROKE_WIDTHS: dict[str, float] = {
    "highlighter": 26.0,
    "marker": 7.0,
    "neon": 5.0,
    "pen": 3.0,
    "pencil": 3.5,
    "airbrush": 24.0,
    "calligraphy": 9.0,
    "eraser": 18.0,
}

VALID_ARROW_HEADS: tuple[str, ...] = ("single", "double", "hollow", "dot")
VALID_CALLOUT_STYLES: tuple[str, ...] = ("speech", "thought")
VALID_BRACKET_STYLES: tuple[str, ...] = ("curly", "square")
VALID_BRACKET_SIDES: tuple[str, ...] = ("left", "right", "top", "bottom")
VALID_BADGE_ICONS: tuple[str, ...] = (
    "check",
    "cross",
    "warning",
    "star",
    "pin",
    "1",
    "2",
    "3",
    "4",
    "5",
    "6",
    "7",
    "8",
    "9",
)

_SLUG_RE = re.compile(r"[^a-z0-9]+")
_VERIFY_PROMPT_HINT_RE = re.compile(
    r"\b(?:"
    r"sketch|hat|hut|worksheet|arbeitsblatt|diagram|diagramm|illustration|portrait|portr[aä]t|"
    r"precise|exact|genau|exakt|mustache|bart|glasses|brille|crown|krone|beard|sunglasses|"
    r"flowchart|schematic|circuit|map|karte|architecture|anatomy|cartoon|character|draw\s+a\s+"
    r")\b",
    re.IGNORECASE,
)
_SVG_TOKEN_RE = re.compile(r"[MmLlHhVvCcSsQqTtAaZz]|[-+]?(?:\d*\.\d+|\d+\.?)(?:[eE][-+]?\d+)?")
_CODE_FENCE_RE = re.compile(r"^\s*```(?:json)?\s*|\s*```\s*$", re.IGNORECASE)
_HEX_COLOR_RE = re.compile(r"^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")


def _clamp(val: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, float(val)))


def _coerce_float(val: Any, default: float | None = None) -> float | None:
    if val is None or val == "":
        return default
    try:
        return float(val)
    except (TypeError, ValueError):
        return default


def _load_grid_font(px: int) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    size = max(9, min(28, int(px)))
    win_fonts = Path(os.environ.get("WINDIR", r"C:\Windows")) / "Fonts"
    for cand in (
        str(win_fonts / "consolab.ttf"),
        str(win_fonts / "segoeuib.ttf"),
        str(win_fonts / "arialbd.ttf"),
        "DejaVuSans-Bold.ttf",
        "arial.ttf",
    ):
        try:
            return ImageFont.truetype(cand, size)
        except Exception:
            continue
    try:
        return ImageFont.load_default(size=size)
    except TypeError:
        return ImageFont.load_default()


# --- Phase 1: Calibration-Grid Vision Grounding ---


def overlay_calibration_grid_pil(
    img: Image.Image,
    *,
    light_ticks_only: bool = False,
) -> Image.Image:
    """
    Renders a clean, translucent 10x10 `0..1000` coordinate calibration grid
    (faint dual-contrast hairline lines at 100..900 + crisp edge coordinate ticks
    `100..900` on top & left borders) directly onto an in-memory `PIL.Image` copy
    BEFORE encoding JPEG once (eliminating the double JPEG encode/decode round-trip).
    Never mutates the caller's `img`.
    """
    src = img.convert("RGBA")
    w, h = src.size
    if w < 32 or h < 32:
        return src.convert("RGB")

    overlay = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    draw = ImageDraw.Draw(overlay)

    font_px = max(10, min(16, int(round(min(w, h) / 56.0))))
    font = _load_grid_font(font_px)
    tick_len = max(6, int(round(min(w, h) * 0.014)))

    # Translucent dual-contrast hairlines (visible on both dark and light screenshots)
    if not light_ticks_only:
        dark_line = (10, 14, 22, 46)
        light_line = (240, 248, 255, 62)
        for coord in range(100, 1000, 100):
            gx = int(round((coord / 1000.0) * w))
            gy = int(round((coord / 1000.0) * h))
            draw.line([(gx + 1, 0), (gx + 1, h)], fill=dark_line, width=1)
            draw.line([(gx, 0), (gx, h)], fill=light_line, width=1)
            draw.line([(0, gy + 1), (w, gy + 1)], fill=dark_line, width=1)
            draw.line([(0, gy), (w, gy)], fill=light_line, width=1)

    # Crisp edge coordinate ticks & tiny high-contrast pills along top (X) and left (Y) borders
    pill_bg = (8, 12, 20, 178 if not light_ticks_only else 148)
    pill_fg = (248, 250, 252, 232 if not light_ticks_only else 205)
    tick_col = (240, 180, 76, 195 if not light_ticks_only else 155)

    for coord in range(100, 1000, 100):
        lbl = str(coord)
        bbox = draw.textbbox((0, 0), lbl, font=font)
        tw = bbox[2] - bbox[0]
        th = bbox[3] - bbox[1]

        # Top edge X-axis tick + label
        gx = int(round((coord / 1000.0) * w))
        draw.line([(gx, 0), (gx, tick_len)], fill=tick_col, width=2)
        tx1 = max(2, min(w - tw - 6, gx - tw // 2 - 2))
        ty1 = 2
        draw.rounded_rectangle((tx1, ty1, tx1 + tw + 4, ty1 + th + 3), radius=3, fill=pill_bg)
        draw.text((tx1 + 2, ty1 + 1 - bbox[1]), lbl, font=font, fill=pill_fg)

        # Left edge Y-axis tick + label
        gy = int(round((coord / 1000.0) * h))
        draw.line([(0, gy), (tick_len, gy)], fill=tick_col, width=2)
        lx1 = 2
        ly1 = max(th + 8, min(h - th - 5, gy - th // 2 - 1))
        draw.rounded_rectangle((lx1, ly1, lx1 + tw + 4, ly1 + th + 3), radius=3, fill=pill_bg)
        draw.text((lx1 + 2, ly1 + 1 - bbox[1]), lbl, font=font, fill=pill_fg)

    return Image.alpha_composite(src, overlay).convert("RGB")


def overlay_calibration_grid_jpeg(
    image_bytes: bytes,
    *,
    light_ticks_only: bool = False,
    quality: int = 88,
) -> bytes:
    """
    Renders a clean, translucent 10x10 `0..1000` coordinate calibration grid
    (faint dual-contrast hairline lines at 100..900 + crisp edge coordinate ticks
    `100..900` on top & left borders) onto a TEMPORARY Vision copy ONLY.
    Never mutates the user-visible image; gracefully returns `image_bytes` unchanged
    if `image_bytes` cannot be decoded as an image.
    """
    if not image_bytes:
        return image_bytes
    try:
        src = Image.open(io.BytesIO(image_bytes))
        w, h = src.size
    except Exception:
        return image_bytes

    if w < 32 or h < 32:
        return image_bytes

    composited = overlay_calibration_grid_pil(src, light_ticks_only=light_ticks_only)
    buf = io.BytesIO()
    composited.save(buf, format="JPEG", quality=quality, optimize=True)
    return buf.getvalue()


class IncrementalShapeStreamExtractor:
    """
    v6.3.0 Pure incremental JSON stream extractor for streaming Vision artist responses.
    Tracks JSON strings, escape sequences, and brace/bracket depth across arbitrary chunk splits:
      - Extracts header fields (`monitor_number: int | None`, `title: str`) early as soon as
        they arrive before the target array.
      - Immediately parses and returns each complete top-level `{...}` dict inside the target
        array (`shapes`, `operations`, `ops`, `boxes`) or top-level `[...]` the exact millisecond
        its closing `}` arrives.
      - Tolerant of markdown fences (```json ... ```), nested objects/points arrays, and
        truncated streams; enforces a safe item cap (`max_items = 96`).
    """

    def __init__(
        self,
        array_keys: tuple[str, ...] = ("shapes", "operations", "ops", "boxes"),
        *,
        max_items: int = MAX_DRAW_SHAPES,
    ) -> None:
        self._array_keys: frozenset[str] = frozenset(str(k) for k in array_keys)
        self._max_items: int = max(1, int(max_items))
        self.monitor_number: int | None = None
        self.title: str = ""
        self.items_count: int = 0

        self._mode: str = "seek_root"  # "seek_root" | "root_obj" | "in_array" | "done"
        self._from_root_obj: bool = False
        self._array_done: bool = False

        # Root-object header state
        self._root_brace_depth: int = 0
        self._root_bracket_depth: int = 0
        self._last_key: str | None = None
        self._awaiting_value: bool = False
        self._scalar_buf: list[str] = []
        self._str_recording: bool = False
        self._str_buf: list[str] = []

        # Shared string / array-item state
        self._in_str: bool = False
        self._escape: bool = False
        self._obj_depth: int = 0
        self._inner_bracket_depth: int = 0
        self._obj_chars: list[str] = []

    def _flush_root_scalar(self) -> None:
        if self._awaiting_value and self._last_key == "monitor_number" and self.monitor_number is None:
            raw_num = "".join(self._scalar_buf).strip()
            if raw_num:
                try:
                    val = int(float(raw_num))
                    if val >= 1:
                        self.monitor_number = val
                except (TypeError, ValueError):
                    pass
        self._scalar_buf = []

    def feed(self, chunk: str) -> list[dict[str, Any]]:
        """Feeds the next streamed text chunk and returns any newly completed item dicts."""
        if not chunk or self._mode == "done":
            return []

        emitted: list[dict[str, Any]] = []
        for ch in chunk:
            if self._mode == "done":
                break

            if self._mode == "seek_root":
                if ch == "{":
                    self._mode = "root_obj"
                    self._from_root_obj = True
                    self._root_brace_depth = 1
                    self._root_bracket_depth = 0
                    self._in_str = False
                    self._escape = False
                    self._last_key = None
                    self._awaiting_value = False
                    self._scalar_buf = []
                    self._str_recording = False
                    self._str_buf = []
                elif ch == "[":
                    self._mode = "in_array"
                    self._from_root_obj = False
                    self._in_str = False
                    self._escape = False
                    self._obj_depth = 0
                    self._inner_bracket_depth = 0
                    self._obj_chars = []
                continue

            if self._mode == "root_obj":
                if self._in_str:
                    if self._str_recording and len(self._str_buf) < 4096:
                        self._str_buf.append(ch)
                    if self._escape:
                        self._escape = False
                    elif ch == "\\":
                        self._escape = True
                    elif ch == '"':
                        self._in_str = False
                        if self._str_recording:
                            self._str_recording = False
                            raw_tok = "".join(self._str_buf)
                            self._str_buf = []
                            try:
                                decoded = json.loads(raw_tok)
                            except Exception:
                                decoded = None
                            if isinstance(decoded, str):
                                if not self._awaiting_value:
                                    self._last_key = decoded
                                else:
                                    if self._last_key == "title" and not self.title:
                                        self.title = decoded.strip()
                                    elif self._last_key == "monitor_number" and self.monitor_number is None:
                                        try:
                                            mv = int(decoded.strip())
                                            if mv >= 1:
                                                self.monitor_number = mv
                                        except (TypeError, ValueError):
                                            pass
                                    self._last_key = None
                                    self._awaiting_value = False
                                    self._scalar_buf = []
                    continue

                if ch == '"':
                    self._in_str = True
                    self._escape = False
                    if self._root_brace_depth == 1 and self._root_bracket_depth == 0:
                        self._str_recording = True
                        self._str_buf = ['"']
                    else:
                        self._str_recording = False
                        self._str_buf = []
                elif self._root_brace_depth == 1 and self._root_bracket_depth == 0:
                    if ch == ":" and self._last_key is not None and not self._awaiting_value:
                        self._awaiting_value = True
                        self._scalar_buf = []
                    elif ch == "[":
                        if (
                            self._awaiting_value
                            and not self._array_done
                            and self._last_key in self._array_keys
                        ):
                            self._mode = "in_array"
                            self._obj_depth = 0
                            self._inner_bracket_depth = 0
                            self._obj_chars = []
                            self._in_str = False
                            self._escape = False
                            self._last_key = None
                            self._awaiting_value = False
                            self._scalar_buf = []
                        else:
                            self._root_bracket_depth += 1
                    elif ch == "{":
                        self._root_brace_depth += 1
                    elif ch in (",", "}"):
                        self._flush_root_scalar()
                        self._last_key = None
                        self._awaiting_value = False
                        if ch == "}":
                            self._root_brace_depth = 0
                            self._mode = "done"
                    elif self._awaiting_value:
                        if ch.isspace():
                            if self._scalar_buf:
                                self._flush_root_scalar()
                        elif len(self._scalar_buf) < 64:
                            self._scalar_buf.append(ch)
                else:
                    if ch == "{":
                        self._root_brace_depth += 1
                    elif ch == "}":
                        self._root_brace_depth -= 1
                        if self._root_brace_depth == 1 and self._root_bracket_depth == 0:
                            self._last_key = None
                            self._awaiting_value = False
                            self._scalar_buf = []
                        elif self._root_brace_depth <= 0:
                            self._mode = "done"
                    elif ch == "[":
                        self._root_bracket_depth += 1
                    elif ch == "]":
                        if self._root_bracket_depth > 0:
                            self._root_bracket_depth -= 1
                        if self._root_brace_depth == 1 and self._root_bracket_depth == 0:
                            self._last_key = None
                            self._awaiting_value = False
                            self._scalar_buf = []
                continue

            if self._mode == "in_array":
                if self._obj_depth > 0:
                    if self.items_count < self._max_items and len(self._obj_chars) < 65536:
                        self._obj_chars.append(ch)
                    if self._in_str:
                        if self._escape:
                            self._escape = False
                        elif ch == "\\":
                            self._escape = True
                        elif ch == '"':
                            self._in_str = False
                    else:
                        if ch == '"':
                            self._in_str = True
                            self._escape = False
                        elif ch == "{":
                            self._obj_depth += 1
                        elif ch == "}":
                            self._obj_depth -= 1
                            if self._obj_depth == 0:
                                frag = "".join(self._obj_chars)
                                self._obj_chars = []
                                if self.items_count < self._max_items and frag:
                                    try:
                                        parsed = json.loads(frag)
                                    except Exception:
                                        parsed = None
                                    if isinstance(parsed, dict):
                                        self.items_count += 1
                                        emitted.append(parsed)
                else:
                    if self._in_str:
                        if self._escape:
                            self._escape = False
                        elif ch == "\\":
                            self._escape = True
                        elif ch == '"':
                            self._in_str = False
                    else:
                        if ch == '"':
                            self._in_str = True
                            self._escape = False
                        elif ch == "[":
                            self._inner_bracket_depth += 1
                        elif ch == "]":
                            if self._inner_bracket_depth > 0:
                                self._inner_bracket_depth -= 1
                            else:
                                self._array_done = True
                                self._mode = "root_obj" if self._from_root_obj else "done"
                                self._last_key = None
                                self._awaiting_value = False
                                self._scalar_buf = []
                        elif ch == "{" and self._inner_bracket_depth == 0:
                            self._obj_depth = 1
                            self._obj_chars = ["{"] if self.items_count < self._max_items else []

        return emitted


# --- Phase 1: 2-Pass Visual Self-Verification ("Draw -> Inspect -> Refine") ---


def coerce_optional_bool(val: Any) -> bool | None:
    if val is None or val == "":
        return None
    if isinstance(val, bool):
        return val
    if isinstance(val, (int, float)):
        return bool(val)
    s = str(val).strip().lower()
    if s in ("true", "1", "yes", "y", "on"):
        return True
    if s in ("false", "0", "no", "n", "off"):
        return False
    return None


def should_verify_drawing(
    prompt: str,
    complexity: str,
    verify_param: Any,
    route_tier: str,
    shape_count: int,
) -> bool:
    """
    Determines whether Pass 2 visual self-verification should run:
    - Enabled if `verify_param` is explicitly True.
    - Disabled if `verify_param` is explicitly False.
    - Auto-enabled when `complexity` is 'complex'|'frontier', OR `route_tier != 'fast'`,
      OR `shape_count >= 5`, OR `prompt` hints sketch/hat/worksheet/diagram/illustration/portrait/precise/exact.
    """
    explicit = coerce_optional_bool(verify_param)
    if explicit is True:
        return True
    if explicit is False:
        return False

    comp = str(complexity or "auto").strip().lower()
    tier = str(route_tier or "fast").strip().lower()
    if comp in ("complex", "frontier"):
        return True
    if tier and tier != "fast":
        return True
    if int(shape_count or 0) >= 5:
        return True
    if prompt and _VERIFY_PROMPT_HINT_RE.search(prompt):
        return True
    return False


def compact_shapes_for_vision(shapes: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Builds a compact JSON-serializable summary of current shapes for Vision critique/refinement."""
    compact_shapes: list[dict[str, Any]] = []
    for sh in shapes[:MAX_DRAW_SHAPES]:
        brief: dict[str, Any] = {"id": sh.get("id", ""), "type": sh.get("type", "")}
        for k in (
            "brush",
            "color",
            "x",
            "y",
            "width",
            "height",
            "rx",
            "ry",
            "radius",
            "from",
            "to",
            "tail",
            "text",
            "label",
            "title",
            "points",
            "d",
            "stroke_width",
            "opacity",
            "rotation",
            "fill",
            "icon",
        ):
            if k in sh and sh[k] not in (None, "", []):
                val = sh[k]
                if k == "points" and isinstance(val, list) and len(val) > 8:
                    brief[k] = [val[0], val[len(val) // 2], val[-1]]
                elif k == "d" and isinstance(val, str) and len(val) > 120:
                    brief[k] = val[:120] + "..."
                else:
                    brief[k] = val
        compact_shapes.append(brief)
    return compact_shapes


def build_verification_prompt(
    user_prompt: str,
    shapes: list[dict[str, Any]],
    *,
    surface_label: str = "screen",
) -> str:
    """Builds the Pass 2 visual critique & surgical patch prompt for Gemini Vision."""
    compact_shapes = compact_shapes_for_vision(shapes)
    shapes_json = json.dumps(compact_shapes, ensure_ascii=False, separators=(",", ":"))
    return (
        f"Visual Self-Verification Pass (Pass 2) for {surface_label} drawing.\n"
        f"Original User Request: {user_prompt}\n"
        f"Pass-1 Rendered Shapes (0..1000 coords): {shapes_json}\n\n"
        "The attached image shows the Pass-1 shapes composited directly onto the live target image "
        "(with faint 100..900 edge coordinate ticks for measurement ONLY — never redraw those ticks).\n"
        "Critically inspect the rendered drawing for:\n"
        "1. Alignment: Does each stroke, hat, arrow, circle, callout, or text box sit EXACTLY on the intended object/face/blank?\n"
        "2. Overlaps & Clipping: Do any text boxes, labels, or shapes collide unreadably or clip off the 0..1000 edges?\n"
        "3. Legibility & Proportions: Are colors high-contrast against the background, and are proportions clean and natural?\n\n"
        "Return ONLY ONE single-line minified JSON object (NO markdown fences):\n"
        '- If the drawing already looks accurate, well-aligned, and legible: {"ok":true}\n'
        '- If adjustments are needed: {"ok":false,"issues":"brief note","patches":[...]}\n'
        "Supported patch objects inside 'patches' (shape_id may be a specific shape id OR \"all\"):\n"
        '  {"op":"move","shape_id":"<id or all>","dx":20,"dy":-15}  (or absolute "x":...,"y":...)\n'
        '  {"op":"scale","shape_id":"<id or all>","scale_factor":1.25}\n'
        '  {"op":"restyle","shape_id":"<id or all>","color":"cyan","stroke_width":7,"opacity":0.9,"text":"...","brush":"marker"}\n'
        '  {"op":"delete","shape_id":"<id>"}\n'
        '  {"op":"add","shape":{...}}\n'
        '  {"op":"replace_all","shapes":[...]}\n'
        "Prefer small targeted 'move'/'scale'/'restyle'/'delete'/'add' patches over 'replace_all'. Keep response compact."
    )


def build_post_edit_refine_prompt(
    user_prompt: str,
    shapes: list[dict[str, Any]],
    *,
    surface_label: str = "screen overlay",
) -> str:
    """Builds the Vision-guided post-drawing refinement prompt for `modify_drawing(action='refine')`."""
    compact_shapes = compact_shapes_for_vision(shapes)
    shapes_json = json.dumps(compact_shapes, ensure_ascii=False, separators=(",", ":"))
    return (
        f"Vision-Guided Post-Drawing Edit Request for {surface_label}.\n"
        f"User Edit Instruction: {user_prompt}\n"
        f"Current Shapes (0..1000 coords): {shapes_json}\n\n"
        "The attached image shows the CURRENT finished drawing composited onto the live background "
        "(with faint 100..900 edge coordinate ticks for exact measurement ONLY — never redraw those ticks).\n"
        "Plan the exact surgical multi-shape patch list to fulfill the user's edit instruction cleanly while preserving "
        "everything else in the drawing.\n\n"
        "Return ONLY ONE single-line minified JSON object (NO markdown fences):\n"
        '{"summary":"brief note of changes","patches":[...]}\n'
        "Supported patch operations inside 'patches' (use shape_id=\"all\" to shift/scale/recolor the entire drawing as a group):\n"
        '  {"op":"move","shape_id":"<id or all>","dx":20,"dy":-15}  (or absolute "x":...,"y":...)\n'
        '  {"op":"scale","shape_id":"<id or all>","scale_factor":1.25}\n'
        '  {"op":"restyle","shape_id":"<id or all>","color":"cyan","stroke_width":7,"opacity":0.9,"rotation":15,"fill":true,"text":"...","brush":"marker"}\n'
        '  {"op":"delete","shape_id":"<id>"}\n'
        '  {"op":"add","shape":{...}}\n'
        '  {"op":"replace_all","shapes":[...]}\n'
        "Prefer minimal, accurate surgical patches ('move', 'scale', 'restyle', 'delete', 'add') over 'replace_all'."
    )


def build_post_edit_inspect_prompt(
    question: str,
    shapes: list[dict[str, Any]],
    *,
    surface_label: str = "screen overlay",
) -> str:
    """Builds the Vision inspection prompt for `modify_drawing(action='inspect')`."""
    compact_shapes = compact_shapes_for_vision(shapes)
    shapes_json = json.dumps(compact_shapes, ensure_ascii=False, separators=(",", ":"))
    return (
        f"Post-Drawing Visual Inspection ({surface_label}).\n"
        f"Question: {question}\n"
        f"Current Vector Shapes (0..1000 coords): {shapes_json}\n\n"
        "The attached image shows the finished drawing composited onto the live background "
        "(with faint 100..900 edge coordinate ticks for measurement ONLY).\n"
        "Answer the question concisely and specifically, referencing shape IDs and exact coordinate adjustments "
        "if any alignment, overlap, proportion, or contrast issue is visible."
    )


def parse_verification_response(raw_resp: Any) -> dict[str, Any] | None:
    """Parses the Pass-2 JSON critique object safely."""
    if isinstance(raw_resp, dict):
        return raw_resp
    text = _CODE_FENCE_RE.sub("", str(raw_resp or "")).strip()
    if not text:
        return None
    try:
        parsed = json.loads(text)
        if isinstance(parsed, dict):
            return parsed
    except Exception:
        pass
    s = text.find("{")
    e = text.rfind("}")
    if s != -1 and e > s:
        try:
            parsed = json.loads(text[s : e + 1])
            if isinstance(parsed, dict):
                return parsed
        except Exception:
            pass
    return None


# --- Phase 2: Semantic Shape IDs & Surgical Patch Helpers ---


def slugify_shape_id(raw: Any, fallback: str = "shape") -> str:
    txt = str(raw or "").strip().lower()
    if not txt:
        return fallback
    slug = _SLUG_RE.sub("_", txt).strip("_")
    if not slug:
        return fallback
    return slug[:40]


def _derive_base_shape_slug(shape: dict[str, Any]) -> tuple[str, bool]:
    """
    Returns (base_slug, prefer_numeric_suffix_for_first).
    Explicit IDs or semantic labels/titles/texts keep clean names (`top_hat_brim`, `note_summary`);
    generic unlabeled types prefer numbered names (`arrow_1`, `circle_1`).
    """
    explicit_id = str(shape.get("id") or "").strip()
    if explicit_id:
        return slugify_shape_id(explicit_id, "shape"), False

    label = str(shape.get("label") or "").strip()
    if label:
        return slugify_shape_id(label, "shape"), False

    title = str(shape.get("title") or "").strip()
    if title:
        prefix = "note_" if shape.get("type") == "textbox" else ""
        return slugify_shape_id(f"{prefix}{title}", "shape"), False

    text = str(shape.get("text") or "").strip()
    if text:
        words = " ".join(text.split()[:3])
        prefix = "note_" if shape.get("type") == "textbox" else (
            "callout_" if shape.get("type") == "callout" else "text_"
        )
        return slugify_shape_id(f"{prefix}{words}", "text"), False

    icon = str(shape.get("icon") or "").strip()
    if icon and shape.get("type") == "badge_icon":
        return slugify_shape_id(f"badge_{icon}", "badge"), False

    st = slugify_shape_id(shape.get("type") or "shape", "shape")
    return st, True


def ensure_semantic_shape_ids(
    shapes: list[dict[str, Any]],
    *,
    existing_ids: set[str] | None = None,
) -> list[dict[str, Any]]:
    """Assigns deterministic, unique semantic `id` strings to every shape in `shapes`."""
    used: set[str] = set(existing_ids or ())
    out: list[dict[str, Any]] = []
    for raw in shapes:
        if not isinstance(raw, dict):
            continue
        sh = dict(raw)
        base, prefer_num = _derive_base_shape_slug(sh)
        if not prefer_num and base not in used:
            cid = base
        else:
            idx = 1 if prefer_num else 2
            while f"{base}_{idx}" in used:
                idx += 1
            cid = f"{base}_{idx}"
        used.add(cid)
        sh["id"] = cid
        out.append(sh)
    return out


def summarize_shapes_brief(shapes: list[dict[str, Any]], limit: int = 12) -> str:
    """Produces a concise `id (type)` list for tool return strings so the AI can edit shapes by ID."""
    if not shapes:
        return ""
    parts: list[str] = []
    for sh in shapes[:limit]:
        sid = str(sh.get("id") or "").strip()
        stype = str(sh.get("type") or "shape").strip()
        desc = f"{sid} ({stype})" if sid else stype
        parts.append(desc)
    suffix = f" +{len(shapes) - limit} more" if len(shapes) > limit else ""
    return ", ".join(parts) + suffix


def normalize_fill_gradient(raw: Any) -> dict[str, Any] | None:
    """
    Normalizes `fill_gradient` from either:
      - `[c1, c2]`
      - `{"from": c1, "to": c2, "type": "linear"|"radial", "angle": 45}`
    """
    if raw is None:
        return None
    if isinstance(raw, (list, tuple)) and len(raw) >= 2:
        c1 = str(raw[0] or "").strip()
        c2 = str(raw[1] or "").strip()
        if c1 and c2:
            return {"from": c1, "to": c2, "type": "linear", "angle": 45.0}
        return None
    if isinstance(raw, dict):
        c1 = str(raw.get("from") or raw.get("start") or raw.get("color1") or "").strip()
        c2 = str(raw.get("to") or raw.get("end") or raw.get("color2") or "").strip()
        if not c1 or not c2:
            colors = raw.get("colors")
            if isinstance(colors, (list, tuple)) and len(colors) >= 2:
                c1 = str(colors[0] or "").strip()
                c2 = str(colors[1] or "").strip()
        if not c1 or not c2:
            return None
        gtype = str(raw.get("type") or "linear").strip().lower()
        if gtype not in ("linear", "radial"):
            gtype = "linear"
        angle = _coerce_float(raw.get("angle"), 45.0)
        return {
            "from": c1,
            "to": c2,
            "type": gtype,
            "angle": round((angle if angle is not None else 45.0) % 360.0, 1),
        }
    return None


def regular_polygon_points(
    cx: float,
    cy: float,
    radius: float,
    sides: int = 6,
    rotation_deg: float = 0.0,
) -> list[list[float]]:
    n = max(3, min(32, int(sides)))
    rot = math.radians(rotation_deg - 90.0)
    pts: list[list[float]] = []
    for i in range(n):
        ang = rot + (2.0 * math.pi * i) / n
        px = _clamp(cx + radius * math.cos(ang), 0.0, 1000.0)
        py = _clamp(cy + radius * math.sin(ang), 0.0, 1000.0)
        pts.append([round(px, 2), round(py, 2)])
    return pts


def star_polygon_points(
    cx: float,
    cy: float,
    outer_radius: float,
    inner_radius: float | None = None,
    sides: int = 5,
    rotation_deg: float = 0.0,
) -> list[list[float]]:
    n = max(3, min(24, int(sides)))
    inner = inner_radius if (inner_radius is not None and inner_radius > 0) else (outer_radius * 0.44)
    rot = math.radians(rotation_deg - 90.0)
    pts: list[list[float]] = []
    for i in range(n * 2):
        r = outer_radius if (i % 2 == 0) else inner
        ang = rot + (math.pi * i) / n
        px = _clamp(cx + r * math.cos(ang), 0.0, 1000.0)
        py = _clamp(cy + r * math.sin(ang), 0.0, 1000.0)
        pts.append([round(px, 2), round(py, 2)])
    return pts


def translate_svg_path_d(d: str, dx: float, dy: float) -> str:
    """Translates an SVG path `d` string in 0..1000 coordinates by (dx, dy)."""
    tokens = _SVG_TOKEN_RE.findall(str(d or ""))
    if not tokens:
        return str(d or "")
    out: list[str] = []
    idx = 0
    cmd = ""
    first_move_done = False

    def _is_cmd(tok: str) -> bool:
        return len(tok) == 1 and tok.isalpha()

    def _num(tok: str) -> float:
        return float(tok)

    def _fmt(v: float) -> str:
        return f"{round(_clamp(v, -200.0, 1200.0), 2):g}"

    while idx < len(tokens):
        if _is_cmd(tokens[idx]):
            cmd = tokens[idx]
            out.append(cmd)
            idx += 1
            if cmd in ("Z", "z"):
                continue

        if not cmd:
            idx += 1
            continue

        if cmd in ("M", "L", "T"):
            if idx + 1 < len(tokens) and not _is_cmd(tokens[idx]) and not _is_cmd(tokens[idx + 1]):
                out.append(_fmt(_num(tokens[idx]) + dx))
                out.append(_fmt(_num(tokens[idx + 1]) + dy))
                idx += 2
                first_move_done = True
            else:
                idx += 1
        elif cmd == "m" and not first_move_done:
            if idx + 1 < len(tokens) and not _is_cmd(tokens[idx]) and not _is_cmd(tokens[idx + 1]):
                out.append(_fmt(_num(tokens[idx]) + dx))
                out.append(_fmt(_num(tokens[idx + 1]) + dy))
                idx += 2
                first_move_done = True
            else:
                idx += 1
        elif cmd == "H":
            out.append(_fmt(_num(tokens[idx]) + dx))
            idx += 1
        elif cmd == "V":
            out.append(_fmt(_num(tokens[idx]) + dy))
            idx += 1
        elif cmd in ("Q", "S"):
            if idx + 3 < len(tokens):
                for pair in range(2):
                    out.append(_fmt(_num(tokens[idx + pair * 2]) + dx))
                    out.append(_fmt(_num(tokens[idx + pair * 2 + 1]) + dy))
                idx += 4
            else:
                idx += 1
        elif cmd == "C":
            if idx + 5 < len(tokens):
                for pair in range(3):
                    out.append(_fmt(_num(tokens[idx + pair * 2]) + dx))
                    out.append(_fmt(_num(tokens[idx + pair * 2 + 1]) + dy))
                idx += 6
            else:
                idx += 1
        elif cmd == "A":
            if idx + 6 < len(tokens):
                out.extend(tokens[idx : idx + 5])
                out.append(_fmt(_num(tokens[idx + 5]) + dx))
                out.append(_fmt(_num(tokens[idx + 6]) + dy))
                idx += 7
            else:
                idx += 1
        else:
            # Relative commands (l, h, v, q, t, c, s, a, subsequent m) remain delta-invariant
            out.append(tokens[idx])
            idx += 1
    return " ".join(out)


def scale_svg_path_d(d: str, scale_factor: float, pivot_x: float, pivot_y: float) -> str:
    """Scales an SVG path `d` string in 0..1000 coordinates around `(pivot_x, pivot_y)` by `scale_factor`."""
    tokens = _SVG_TOKEN_RE.findall(str(d or ""))
    if not tokens:
        return str(d or "")
    f = _clamp(scale_factor, 0.1, 5.0)
    out: list[str] = []
    idx = 0
    cmd = ""
    first_move_done = False

    def _is_cmd(tok: str) -> bool:
        return len(tok) == 1 and tok.isalpha()

    def _num(tok: str) -> float:
        return float(tok)

    def _sx(v: float) -> str:
        return f"{round(_clamp(pivot_x + (v - pivot_x) * f, 0.0, 1000.0), 2):g}"

    def _sy(v: float) -> str:
        return f"{round(_clamp(pivot_y + (v - pivot_y) * f, 0.0, 1000.0), 2):g}"

    def _sd(v: float) -> str:
        return f"{round(_clamp(v * f, -1000.0, 1000.0), 2):g}"

    while idx < len(tokens):
        if _is_cmd(tokens[idx]):
            cmd = tokens[idx]
            out.append(cmd)
            idx += 1
            if cmd in ("Z", "z"):
                continue

        if not cmd:
            idx += 1
            continue

        if cmd in ("M", "L", "T"):
            if idx + 1 < len(tokens) and not _is_cmd(tokens[idx]) and not _is_cmd(tokens[idx + 1]):
                out.append(_sx(_num(tokens[idx])))
                out.append(_sy(_num(tokens[idx + 1])))
                idx += 2
                first_move_done = True
            else:
                idx += 1
        elif cmd == "m" and not first_move_done:
            if idx + 1 < len(tokens) and not _is_cmd(tokens[idx]) and not _is_cmd(tokens[idx + 1]):
                out.append(_sx(_num(tokens[idx])))
                out.append(_sy(_num(tokens[idx + 1])))
                idx += 2
                first_move_done = True
            else:
                idx += 1
        elif cmd in ("m", "l", "t"):
            if idx + 1 < len(tokens) and not _is_cmd(tokens[idx]) and not _is_cmd(tokens[idx + 1]):
                out.append(_sd(_num(tokens[idx])))
                out.append(_sd(_num(tokens[idx + 1])))
                idx += 2
            else:
                idx += 1
        elif cmd == "H":
            out.append(_sx(_num(tokens[idx])))
            idx += 1
        elif cmd == "V":
            out.append(_sy(_num(tokens[idx])))
            idx += 1
        elif cmd in ("h", "v"):
            out.append(_sd(_num(tokens[idx])))
            idx += 1
        elif cmd in ("Q", "S"):
            if idx + 3 < len(tokens):
                for pair in range(2):
                    out.append(_sx(_num(tokens[idx + pair * 2])))
                    out.append(_sy(_num(tokens[idx + pair * 2 + 1])))
                idx += 4
            else:
                idx += 1
        elif cmd in ("q", "s"):
            if idx + 3 < len(tokens):
                for k in range(4):
                    out.append(_sd(_num(tokens[idx + k])))
                idx += 4
            else:
                idx += 1
        elif cmd == "C":
            if idx + 5 < len(tokens):
                for pair in range(3):
                    out.append(_sx(_num(tokens[idx + pair * 2])))
                    out.append(_sy(_num(tokens[idx + pair * 2 + 1])))
                idx += 6
            else:
                idx += 1
        elif cmd == "c":
            if idx + 5 < len(tokens):
                for k in range(6):
                    out.append(_sd(_num(tokens[idx + k])))
                idx += 6
            else:
                idx += 1
        elif cmd == "A":
            if idx + 6 < len(tokens):
                out.append(f"{round(abs(_num(tokens[idx])) * f, 2):g}")
                out.append(f"{round(abs(_num(tokens[idx + 1])) * f, 2):g}")
                out.extend(tokens[idx + 2 : idx + 5])
                out.append(_sx(_num(tokens[idx + 5])))
                out.append(_sy(_num(tokens[idx + 6])))
                idx += 7
            else:
                idx += 1
        elif cmd == "a":
            if idx + 6 < len(tokens):
                out.append(f"{round(abs(_num(tokens[idx])) * f, 2):g}")
                out.append(f"{round(abs(_num(tokens[idx + 1])) * f, 2):g}")
                out.extend(tokens[idx + 2 : idx + 5])
                out.append(_sd(_num(tokens[idx + 5])))
                out.append(_sd(_num(tokens[idx + 6])))
                idx += 7
            else:
                idx += 1
        else:
            out.append(tokens[idx])
            idx += 1
    return " ".join(out)


def compute_combined_bbox_norm(shapes: list[dict[str, Any]]) -> tuple[float, float, float, float] | None:
    """Computes the combined normalized 0..1000 bounding box across a list of shapes."""
    x1s: list[float] = []
    y1s: list[float] = []
    x2s: list[float] = []
    y2s: list[float] = []
    for sh in shapes:
        bb = compute_shape_bbox_norm(sh)
        if bb is not None:
            x1s.append(bb[0])
            y1s.append(bb[1])
            x2s.append(bb[2])
            y2s.append(bb[3])
    if not x1s:
        return None
    return (min(x1s), min(y1s), max(x2s), max(y2s))


def compute_shape_bbox_norm(shape: dict[str, Any]) -> tuple[float, float, float, float] | None:
    """Computes normalized 0..1000 (x1, y1, x2, y2) bounding box for any shape."""
    st = str(shape.get("type") or "").strip().lower()
    xs: list[float] = []
    ys: list[float] = []

    if st in ("freehand", "polygon", "star") and isinstance(shape.get("points"), list) and shape["points"]:
        for pt in shape["points"]:
            if isinstance(pt, (list, tuple)) and len(pt) >= 2:
                px, py = _coerce_float(pt[0]), _coerce_float(pt[1])
                if px is not None and py is not None:
                    xs.append(px)
                    ys.append(py)
        if xs and ys:
            return (min(xs), min(ys), max(xs), max(ys))

    if st in ("line", "arrow", "bracket", "brace"):
        for k in ("from", "to"):
            pt = shape.get(k)
            if isinstance(pt, (list, tuple)) and len(pt) >= 2:
                px, py = _coerce_float(pt[0]), _coerce_float(pt[1])
                if px is not None and py is not None:
                    xs.append(px)
                    ys.append(py)
        if xs and ys:
            return (min(xs), min(ys), max(xs), max(ys))

    if st in ("rect", "rounded_rect", "textbox", "callout"):
        if isinstance(shape.get("box"), (list, tuple)) and len(shape["box"]) == 4:
            vals = [_coerce_float(v) for v in shape["box"]]
            if all(v is not None for v in vals):
                x1, y1, x2, y2 = [float(v) for v in vals]  # type: ignore[arg-type]
                return (min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2))
        x = _coerce_float(shape.get("x"))
        y = _coerce_float(shape.get("y"))
        w = _coerce_float(shape.get("width") if shape.get("width") is not None else shape.get("w"), 220.0)
        h = _coerce_float(shape.get("height") if shape.get("height") is not None else shape.get("h"), 90.0)
        if x is not None and y is not None and w is not None and h is not None:
            return (x, y, min(1000.0, x + w), min(1000.0, y + h))

    if st in ("circle", "ellipse", "polygon", "star"):
        cx = _coerce_float(shape.get("x") if shape.get("x") is not None else shape.get("cx"))
        cy = _coerce_float(shape.get("y") if shape.get("y") is not None else shape.get("cy"))
        rx = _coerce_float(shape.get("rx"), _coerce_float(shape.get("radius"), 45.0))
        ry = _coerce_float(shape.get("ry"), _coerce_float(shape.get("radius"), rx if rx is not None else 45.0))
        if cx is not None and cy is not None and rx is not None and ry is not None:
            return (max(0.0, cx - rx), max(0.0, cy - ry), min(1000.0, cx + rx), min(1000.0, cy + ry))

    if st in ("text", "badge_icon"):
        x = _coerce_float(shape.get("x"))
        y = _coerce_float(shape.get("y"))
        sz = _coerce_float(shape.get("size"), 28.0) or 28.0
        if x is not None and y is not None:
            half = max(18.0, sz * 1.1) if st == "badge_icon" else max(40.0, len(str(shape.get("text") or "")) * 5.0)
            half_y = max(18.0, sz * 1.1) if st == "badge_icon" else max(18.0, sz * 0.9)
            return (max(0.0, x - half), max(0.0, y - half_y), min(1000.0, x + half), min(1000.0, y + half_y))

    if st == "svg_path" and shape.get("d"):
        subpaths = parse_svg_path_to_subpaths(str(shape["d"]), 1000.0, 1000.0)
        for pts, _closed in subpaths:
            for px, py in pts:
                xs.append(px)
                ys.append(py)
        if xs and ys:
            return (min(xs), min(ys), max(xs), max(ys))

    return None


def translate_shape_in_place(shape: dict[str, Any], dx: float, dy: float) -> dict[str, Any]:
    """Translates all coordinate fields of a shape by (dx, dy) in 0..1000 space."""
    if abs(dx) < 1e-6 and abs(dy) < 1e-6:
        return shape

    if shape.get("x") is not None:
        xv = _coerce_float(shape.get("x"))
        if xv is not None:
            shape["x"] = round(_clamp(xv + dx, 0.0, 1000.0), 2)
    if shape.get("y") is not None:
        yv = _coerce_float(shape.get("y"))
        if yv is not None:
            shape["y"] = round(_clamp(yv + dy, 0.0, 1000.0), 2)
    if shape.get("cx") is not None:
        cxv = _coerce_float(shape.get("cx"))
        if cxv is not None:
            shape["cx"] = round(_clamp(cxv + dx, 0.0, 1000.0), 2)
    if shape.get("cy") is not None:
        cyv = _coerce_float(shape.get("cy"))
        if cyv is not None:
            shape["cy"] = round(_clamp(cyv + dy, 0.0, 1000.0), 2)

    for pt_key in ("from", "to", "tail"):
        pt = shape.get(pt_key)
        if isinstance(pt, (list, tuple)) and len(pt) >= 2:
            px, py = _coerce_float(pt[0]), _coerce_float(pt[1])
            if px is not None and py is not None:
                shape[pt_key] = [round(_clamp(px + dx, 0.0, 1000.0), 2), round(_clamp(py + dy, 0.0, 1000.0), 2)]

    if isinstance(shape.get("points"), list):
        new_pts: list[list[float]] = []
        for pt in shape["points"]:
            if isinstance(pt, (list, tuple)) and len(pt) >= 2:
                px, py = _coerce_float(pt[0]), _coerce_float(pt[1])
                if px is not None and py is not None:
                    new_pts.append([round(_clamp(px + dx, 0.0, 1000.0), 2), round(_clamp(py + dy, 0.0, 1000.0), 2)])
        shape["points"] = new_pts

    if isinstance(shape.get("box_2d"), (list, tuple)) and len(shape["box_2d"]) == 4:
        vals = [_coerce_float(v) for v in shape["box_2d"]]
        if all(v is not None for v in vals):
            ymin, xmin, ymax, xmax = [float(v) for v in vals]  # type: ignore[arg-type]
            shape["box_2d"] = [
                round(_clamp(ymin + dy, 0.0, 1000.0), 2),
                round(_clamp(xmin + dx, 0.0, 1000.0), 2),
                round(_clamp(ymax + dy, 0.0, 1000.0), 2),
                round(_clamp(xmax + dx, 0.0, 1000.0), 2),
            ]

    if isinstance(shape.get("box"), (list, tuple)) and len(shape["box"]) == 4:
        vals = [_coerce_float(v) for v in shape["box"]]
        if all(v is not None for v in vals):
            x1, y1, x2, y2 = [float(v) for v in vals]  # type: ignore[arg-type]
            shape["box"] = [
                round(_clamp(x1 + dx, 0.0, 1000.0), 2),
                round(_clamp(y1 + dy, 0.0, 1000.0), 2),
                round(_clamp(x2 + dx, 0.0, 1000.0), 2),
                round(_clamp(y2 + dy, 0.0, 1000.0), 2),
            ]

    if shape.get("type") == "svg_path" and shape.get("d"):
        shape["d"] = translate_svg_path_d(str(shape["d"]), dx, dy)

    return shape


def move_shape_to_position(
    shape: dict[str, Any],
    *,
    dx: float | None = None,
    dy: float | None = None,
    x: float | None = None,
    y: float | None = None,
) -> dict[str, Any]:
    """Moves a shape either by relative (dx, dy) or to an absolute (x, y) anchor."""
    if x is not None or y is not None:
        bbox = compute_shape_bbox_norm(shape)
        if bbox is not None:
            st = str(shape.get("type") or "").lower()
            if st in ("rect", "rounded_rect", "textbox", "callout"):
                cur_x, cur_y = bbox[0], bbox[1]
            else:
                cur_x = (bbox[0] + bbox[2]) / 2.0
                cur_y = (bbox[1] + bbox[3]) / 2.0
            calc_dx = (x - cur_x) if x is not None else (dx or 0.0)
            calc_dy = (y - cur_y) if y is not None else (dy or 0.0)
            return translate_shape_in_place(shape, calc_dx, calc_dy)
        if x is not None:
            shape["x"] = round(_clamp(x, 0.0, 1000.0), 2)
        if y is not None:
            shape["y"] = round(_clamp(y, 0.0, 1000.0), 2)
        return shape

    return translate_shape_in_place(shape, dx or 0.0, dy or 0.0)


def scale_shape_in_place(
    shape: dict[str, Any],
    scale_factor: float,
    *,
    pivot_x: float | None = None,
    pivot_y: float | None = None,
) -> dict[str, Any]:
    """
    Uniformly scales a shape around `(pivot_x, pivot_y)` (defaulting to its own bounding-box center)
    in normalized 0..1000 space, cleanly clamping all coordinates to 0..1000.
    """
    f = _clamp(scale_factor, 0.1, 5.0)
    if abs(f - 1.0) < 1e-4:
        return shape

    if pivot_x is None or pivot_y is None:
        bbox = compute_shape_bbox_norm(shape)
        if bbox is not None:
            px_default = (bbox[0] + bbox[2]) / 2.0
            py_default = (bbox[1] + bbox[3]) / 2.0
        else:
            px_default = _coerce_float(shape.get("x") if shape.get("x") is not None else shape.get("cx"), 500.0) or 500.0
            py_default = _coerce_float(shape.get("y") if shape.get("y") is not None else shape.get("cy"), 500.0) or 500.0
        px = px_default if pivot_x is None else float(pivot_x)
        py = py_default if pivot_y is None else float(pivot_y)
    else:
        px = float(pivot_x)
        py = float(pivot_y)

    def _sx(v: float) -> float:
        return round(_clamp(px + (v - px) * f, 0.0, 1000.0), 2)

    def _sy(v: float) -> float:
        return round(_clamp(py + (v - py) * f, 0.0, 1000.0), 2)

    st = str(shape.get("type") or "").strip().lower()

    if st in ("rect", "rounded_rect", "textbox", "callout"):
        if shape.get("x") is not None and shape.get("y") is not None:
            xv = _coerce_float(shape.get("x"))
            yv = _coerce_float(shape.get("y"))
            w_key = "width" if shape.get("width") is not None else ("w" if shape.get("w") is not None else None)
            h_key = "height" if shape.get("height") is not None else ("h" if shape.get("h") is not None else None)
            wv = _coerce_float(shape.get(w_key)) if w_key else None
            hv = _coerce_float(shape.get(h_key)) if h_key else None
            if xv is not None and yv is not None:
                nx1 = _sx(xv)
                ny1 = _sy(yv)
                shape["x"] = nx1
                shape["y"] = ny1
                if wv is not None:
                    nx2 = _sx(xv + wv)
                    min_w = 60.0 if st == "textbox" else 4.0
                    shape[w_key or "width"] = round(_clamp(max(min_w, nx2 - nx1), min_w, 1000.0), 2)
                if hv is not None:
                    ny2 = _sy(yv + hv)
                    min_h = 24.0 if st == "textbox" else 4.0
                    shape[h_key or "height"] = round(_clamp(max(min_h, ny2 - ny1), min_h, 1000.0), 2)
        if isinstance(shape.get("box"), (list, tuple)) and len(shape["box"]) == 4:
            vals = [_coerce_float(v) for v in shape["box"]]
            if all(v is not None for v in vals):
                x1, y1, x2, y2 = [float(v) for v in vals]  # type: ignore[arg-type]
                sx1, sx2 = _sx(x1), _sx(x2)
                sy1, sy2 = _sy(y1), _sy(y2)
                shape["box"] = [min(sx1, sx2), min(sy1, sy2), max(sx1, sx2), max(sy1, sy2)]
        if isinstance(shape.get("box_2d"), (list, tuple)) and len(shape["box_2d"]) == 4:
            vals = [_coerce_float(v) for v in shape["box_2d"]]
            if all(v is not None for v in vals):
                ymin, xmin, ymax, xmax = [float(v) for v in vals]  # type: ignore[arg-type]
                sy1, sy2 = _sy(ymin), _sy(ymax)
                sx1, sx2 = _sx(xmin), _sx(xmax)
                shape["box_2d"] = [min(sy1, sy2), min(sx1, sx2), max(sy1, sy2), max(sx1, sx2)]
        if isinstance(shape.get("tail"), (list, tuple)) and len(shape["tail"]) >= 2:
            tx, ty = _coerce_float(shape["tail"][0]), _coerce_float(shape["tail"][1])
            if tx is not None and ty is not None:
                shape["tail"] = [_sx(tx), _sy(ty)]
        if shape.get("size") is not None:
            sz = _coerce_float(shape.get("size"))
            if sz is not None:
                shape["size"] = round(_clamp(sz * f, 10.0, 64.0), 1)
        return shape

    if st in ("circle", "ellipse"):
        for k, fn in (("x", _sx), ("cx", _sx), ("y", _sy), ("cy", _sy)):
            if shape.get(k) is not None:
                v = _coerce_float(shape.get(k))
                if v is not None:
                    shape[k] = fn(v)
        for rk in ("radius", "r", "rx", "ry"):
            if shape.get(rk) is not None:
                rv = _coerce_float(shape.get(rk))
                if rv is not None:
                    shape[rk] = round(_clamp(rv * f, 4.0, 500.0), 2)
        if isinstance(shape.get("box_2d"), (list, tuple)) and len(shape["box_2d"]) == 4:
            cx = _coerce_float(shape.get("x") if shape.get("x") is not None else shape.get("cx"))
            cy = _coerce_float(shape.get("y") if shape.get("y") is not None else shape.get("cy"))
            rx = _coerce_float(shape.get("rx"), _coerce_float(shape.get("radius"), 45.0))
            ry = _coerce_float(shape.get("ry"), _coerce_float(shape.get("radius"), rx if rx is not None else 45.0))
            if cx is not None and cy is not None and rx is not None and ry is not None:
                shape["box_2d"] = [
                    round(_clamp(cy - ry, 0.0, 1000.0), 2),
                    round(_clamp(cx - rx, 0.0, 1000.0), 2),
                    round(_clamp(cy + ry, 0.0, 1000.0), 2),
                    round(_clamp(cx + rx, 0.0, 1000.0), 2),
                ]
        return shape

    # General coordinate scaling for freehand, polygon, star, line, arrow, bracket, text, badge_icon, svg_path
    for k, fn in (("x", _sx), ("cx", _sx), ("y", _sy), ("cy", _sy)):
        if shape.get(k) is not None:
            v = _coerce_float(shape.get(k))
            if v is not None:
                shape[k] = fn(v)

    for rk in ("radius", "r", "inner_radius"):
        if shape.get(rk) is not None:
            rv = _coerce_float(shape.get(rk))
            if rv is not None:
                shape[rk] = round(_clamp(rv * f, 3.0, 500.0), 2)

    for pt_key in ("from", "to", "tail"):
        pt = shape.get(pt_key)
        if isinstance(pt, (list, tuple)) and len(pt) >= 2:
            ptx, pty = _coerce_float(pt[0]), _coerce_float(pt[1])
            if ptx is not None and pty is not None:
                shape[pt_key] = [_sx(ptx), _sy(pty)]

    if isinstance(shape.get("points"), list):
        new_pts: list[list[float]] = []
        for pt in shape["points"]:
            if isinstance(pt, (list, tuple)) and len(pt) >= 2:
                ptx, pty = _coerce_float(pt[0]), _coerce_float(pt[1])
                if ptx is not None and pty is not None:
                    new_pts.append([_sx(ptx), _sy(pty)])
        shape["points"] = new_pts

    if isinstance(shape.get("box_2d"), (list, tuple)) and len(shape["box_2d"]) == 4:
        vals = [_coerce_float(v) for v in shape["box_2d"]]
        if all(v is not None for v in vals):
            ymin, xmin, ymax, xmax = [float(v) for v in vals]  # type: ignore[arg-type]
            sy1, sy2 = _sy(ymin), _sy(ymax)
            sx1, sx2 = _sx(xmin), _sx(xmax)
            shape["box_2d"] = [min(sy1, sy2), min(sx1, sx2), max(sy1, sy2), max(sx1, sx2)]

    if st in ("text", "badge_icon") and shape.get("size") is not None:
        sz = _coerce_float(shape.get("size"))
        if sz is not None:
            shape["size"] = round(_clamp(sz * f, 10.0, 96.0), 1)

    if st == "svg_path" and shape.get("d"):
        shape["d"] = scale_svg_path_d(str(shape["d"]), f, px, py)

    return shape


def _point_to_segment_dist(px: float, py: float, x1: float, y1: float, x2: float, y2: float) -> float:
    vx, vy = x2 - x1, y2 - y1
    seg2 = vx * vx + vy * vy
    if seg2 < 1e-6:
        return math.hypot(px - x1, py - y1)
    t = max(0.0, min(1.0, ((px - x1) * vx + (py - y1) * vy) / seg2))
    proj_x = x1 + t * vx
    proj_y = y1 + t * vy
    return math.hypot(px - proj_x, py - proj_y)


def point_near_shape_norm(shape: dict[str, Any], px: float, py: float, radius: float = 28.0) -> bool:
    """Returns True if normalized point (px, py) hits or comes within `radius` of `shape`."""
    st = str(shape.get("type") or "").strip().lower()
    tol = max(10.0, float(radius))

    if st in ("freehand", "polygon", "star") and isinstance(shape.get("points"), list) and shape["points"]:
        pts = [
            (float(p[0]), float(p[1]))
            for p in shape["points"]
            if isinstance(p, (list, tuple)) and len(p) >= 2
        ]
        if len(pts) == 1:
            return math.hypot(px - pts[0][0], py - pts[0][1]) <= tol
        for i in range(len(pts) - 1):
            if _point_to_segment_dist(px, py, pts[i][0], pts[i][1], pts[i + 1][0], pts[i + 1][1]) <= tol:
                return True
        if (st in ("polygon", "star") or shape.get("closed")) and len(pts) >= 3:
            if _point_to_segment_dist(px, py, pts[-1][0], pts[-1][1], pts[0][0], pts[0][1]) <= tol:
                return True

    if st in ("line", "arrow", "bracket", "brace") and shape.get("from") and shape.get("to"):
        p1, p2 = shape["from"], shape["to"]
        return _point_to_segment_dist(px, py, float(p1[0]), float(p1[1]), float(p2[0]), float(p2[1])) <= tol

    bbox = compute_shape_bbox_norm(shape)
    if bbox is None:
        return False
    x1, y1, x2, y2 = bbox
    return (x1 - tol) <= px <= (x2 + tol) and (y1 - tol) <= py <= (y2 + tol)


def _match_shape_index(shapes: list[dict[str, Any]], shape_id: str) -> int | None:
    target = str(shape_id or "").strip().lower()
    if not target:
        return None
    for idx, sh in enumerate(shapes):
        sid = str(sh.get("id") or "").strip().lower()
        if sid == target:
            return idx
    # Fallback: partial / label match
    for idx, sh in enumerate(shapes):
        sid = str(sh.get("id") or "").strip().lower()
        lbl = str(sh.get("label") or sh.get("title") or "").strip().lower()
        if target in sid or (lbl and target in lbl):
            return idx
    return None


def _apply_restyle_to_shape(sh: dict[str, Any], raw_patch: dict[str, Any]) -> bool:
    changed = False
    if raw_patch.get("color") is not None:
        sh["color"] = str(raw_patch["color"]).strip()
        changed = True
    if raw_patch.get("brush") is not None:
        b = str(raw_patch["brush"]).strip().lower()
        if b in VALID_BRUSHES:
            sh["brush"] = b
            changed = True
    if raw_patch.get("stroke_width") is not None:
        sw = _coerce_float(raw_patch.get("stroke_width"))
        if sw is not None:
            sh["stroke_width"] = round(_clamp(sw, 1.0, 64.0), 2)
            changed = True
    if raw_patch.get("opacity") is not None:
        op = _coerce_float(raw_patch.get("opacity"))
        if op is not None:
            sh["opacity"] = round(_clamp(op, 0.05, 1.0), 3)
            changed = True
    if raw_patch.get("rotation") is not None:
        rot = _coerce_float(raw_patch.get("rotation"))
        if rot is not None:
            sh["rotation"] = round(rot % 360.0, 2)
            changed = True
    if "fill" in raw_patch and raw_patch["fill"] is not None:
        sh["fill"] = raw_patch["fill"]
        changed = True
    if "fill_gradient" in raw_patch:
        grad = normalize_fill_gradient(raw_patch.get("fill_gradient"))
        if grad is not None:
            sh["fill_gradient"] = grad
            changed = True
        elif raw_patch.get("fill_gradient") is None:
            sh.pop("fill_gradient", None)
            changed = True
    if "shadow" in raw_patch and raw_patch["shadow"] is not None:
        sh["shadow"] = bool(raw_patch["shadow"])
        changed = True
    if raw_patch.get("arrow_head") is not None:
        ah = str(raw_patch["arrow_head"]).strip().lower()
        if ah in VALID_ARROW_HEADS:
            sh["arrow_head"] = ah
            changed = True
    if "dashed" in raw_patch and raw_patch["dashed"] is not None:
        sh["dashed"] = bool(raw_patch["dashed"])
        changed = True
    if raw_patch.get("text") is not None:
        sh["text"] = str(raw_patch["text"]).strip()[:1200]
        changed = True
    if raw_patch.get("label") is not None:
        sh["label"] = str(raw_patch["label"]).strip()[:120]
        changed = True
    if raw_patch.get("title") is not None:
        sh["title"] = str(raw_patch["title"]).strip()[:90]
        changed = True
    if raw_patch.get("size") is not None:
        sz = _coerce_float(raw_patch.get("size"))
        if sz is not None:
            sh["size"] = round(_clamp(sz, 10.0, 96.0), 1)
            changed = True
    return changed


def apply_shape_patches(
    shapes: list[dict[str, Any]],
    patches: list[dict[str, Any]],
    *,
    normalize_fn: Callable[[Any, int], dict[str, Any] | None],
    default_brush: str = "marker",
) -> tuple[list[dict[str, Any]], list[str]]:
    """
    Applies a list of surgical shape patches (`move`, `scale`, `restyle`, `delete`, `add`, `replace_all`)
    to a copy of `shapes` and returns (updated_shapes, applied_summaries).
    `move`, `scale`, `restyle`, and `delete` all support `shape_id="all"` (or `"*"`) for group operations!
    """
    current = [copy.deepcopy(s) for s in shapes]
    current = ensure_semantic_shape_ids(current)
    applied: list[str] = []

    for raw_patch in patches or []:
        if not isinstance(raw_patch, dict):
            continue
        act = str(raw_patch.get("action") or raw_patch.get("op") or "").strip().lower()
        if act == "replace_all":
            new_raw = raw_patch.get("shapes")
            if isinstance(new_raw, list) and new_raw:
                rebuilt: list[dict[str, Any]] = []
                for item in new_raw[:MAX_DRAW_SHAPES]:
                    norm = normalize_fn(item, len(rebuilt))
                    if norm is not None:
                        rebuilt.append(norm)
                if rebuilt:
                    current = ensure_semantic_shape_ids(rebuilt)
                    applied.append(f"replace_all ({len(current)} shapes)")
            continue

        if act == "add":
            to_add_raw = raw_patch.get("shapes") if isinstance(raw_patch.get("shapes"), list) else [raw_patch.get("shape") or raw_patch]
            existing = {str(s.get("id") or "") for s in current}
            added_ids: list[str] = []
            for item in to_add_raw:
                if len(current) >= MAX_DRAW_SHAPES:
                    break
                norm = normalize_fn(item, len(current))
                if norm is not None:
                    assigned = ensure_semantic_shape_ids([norm], existing_ids=existing)[0]
                    existing.add(assigned["id"])
                    current.append(assigned)
                    added_ids.append(assigned["id"])
            if added_ids:
                applied.append(f"add ({', '.join(added_ids)})")
            continue

        sid = str(raw_patch.get("shape_id") or raw_patch.get("id") or "").strip()
        is_all = sid.lower() in ("all", "*", "_all")

        if is_all:
            if not current:
                continue
            if act == "delete":
                n_del = len(current)
                current.clear()
                applied.append(f"delete (all {n_del} shapes)")
                continue
            if act == "move":
                dx_in = _coerce_float(raw_patch.get("dx"))
                dy_in = _coerce_float(raw_patch.get("dy"))
                x_in = _coerce_float(raw_patch.get("x"))
                y_in = _coerce_float(raw_patch.get("y"))
                if x_in is not None or y_in is not None:
                    comb = compute_combined_bbox_norm(current)
                    cx = ((comb[0] + comb[2]) / 2.0) if comb is not None else 500.0
                    cy = ((comb[1] + comb[3]) / 2.0) if comb is not None else 500.0
                    calc_dx = (x_in - cx) if x_in is not None else (dx_in or 0.0)
                    calc_dy = (y_in - cy) if y_in is not None else (dy_in or 0.0)
                else:
                    calc_dx = dx_in or 0.0
                    calc_dy = dy_in or 0.0
                for sh in current:
                    translate_shape_in_place(sh, calc_dx, calc_dy)
                applied.append(f"move (all {len(current)} shapes)")
                continue
            if act == "scale":
                sf = _coerce_float(
                    raw_patch.get("scale_factor")
                    if raw_patch.get("scale_factor") is not None
                    else raw_patch.get("factor")
                    if raw_patch.get("factor") is not None
                    else raw_patch.get("scale")
                )
                if sf is None or sf <= 0.0:
                    continue
                sf = _clamp(sf, 0.1, 5.0)
                comb = compute_combined_bbox_norm(current)
                cx = ((comb[0] + comb[2]) / 2.0) if comb is not None else 500.0
                cy = ((comb[1] + comb[3]) / 2.0) if comb is not None else 500.0
                for sh in current:
                    scale_shape_in_place(sh, sf, pivot_x=cx, pivot_y=cy)
                applied.append(f"scale (all {len(current)} shapes x{sf:g})")
                continue
            if act == "restyle":
                any_changed = False
                for sh in current:
                    if _apply_restyle_to_shape(sh, raw_patch):
                        any_changed = True
                if any_changed:
                    applied.append(f"restyle (all {len(current)} shapes)")
                continue
            continue

        if not sid:
            continue
        idx = _match_shape_index(current, sid)
        if idx is None:
            continue

        if act == "delete":
            removed = current.pop(idx)
            applied.append(f"delete ({removed.get('id', sid)})")
            continue

        if act == "move":
            sh = current[idx]
            move_shape_to_position(
                sh,
                dx=_coerce_float(raw_patch.get("dx")),
                dy=_coerce_float(raw_patch.get("dy")),
                x=_coerce_float(raw_patch.get("x")),
                y=_coerce_float(raw_patch.get("y")),
            )
            applied.append(f"move ({sh.get('id', sid)})")
            continue

        if act == "scale":
            sf = _coerce_float(
                raw_patch.get("scale_factor")
                if raw_patch.get("scale_factor") is not None
                else raw_patch.get("factor")
                if raw_patch.get("factor") is not None
                else raw_patch.get("scale")
            )
            if sf is None or sf <= 0.0:
                continue
            sf = _clamp(sf, 0.1, 5.0)
            sh = current[idx]
            scale_shape_in_place(sh, sf)
            applied.append(f"scale ({sh.get('id', sid)} x{sf:g})")
            continue

        if act == "restyle":
            sh = current[idx]
            if _apply_restyle_to_shape(sh, raw_patch):
                applied.append(f"restyle ({sh.get('id', sid)})")
            continue

    return current, applied


# --- Phase 1 & 3: Full SVG Path Parser (M/m, L/l, H/h, V/v, Q/q, T/t, C/c, S/s, A/a, Z/z) ---


def _sample_quad_bezier(
    p0: tuple[float, float],
    p1: tuple[float, float],
    p2: tuple[float, float],
    steps: int = 20,
) -> list[tuple[float, float]]:
    pts: list[tuple[float, float]] = []
    for i in range(1, steps + 1):
        t = i / steps
        mt = 1.0 - t
        x = mt * mt * p0[0] + 2.0 * mt * t * p1[0] + t * t * p2[0]
        y = mt * mt * p0[1] + 2.0 * mt * t * p1[1] + t * t * p2[1]
        pts.append((x, y))
    return pts


def _sample_cubic_bezier(
    p0: tuple[float, float],
    p1: tuple[float, float],
    p2: tuple[float, float],
    p3: tuple[float, float],
    steps: int = 24,
) -> list[tuple[float, float]]:
    pts: list[tuple[float, float]] = []
    for i in range(1, steps + 1):
        t = i / steps
        mt = 1.0 - t
        mt2 = mt * mt
        t2 = t * t
        x = mt2 * mt * p0[0] + 3.0 * mt2 * t * p1[0] + 3.0 * mt * t2 * p2[0] + t2 * t * p3[0]
        y = mt2 * mt * p0[1] + 3.0 * mt2 * t * p1[1] + 3.0 * mt * t2 * p2[1] + t2 * t * p3[1]
        pts.append((x, y))
    return pts


def _sample_svg_arc(
    p0: tuple[float, float],
    rx: float,
    ry: float,
    x_rot_deg: float,
    large_arc: bool,
    sweep: bool,
    p1: tuple[float, float],
    steps: int = 20,
) -> list[tuple[float, float]]:
    """SVG elliptical arc endpoint-to-center parameterization."""
    x1, y1 = p0
    x2, y2 = p1
    if math.hypot(x2 - x1, y2 - y1) < 1e-6 or rx == 0 or ry == 0:
        return [p1]
    rx = abs(rx)
    ry = abs(ry)
    phi = math.radians(x_rot_deg)
    cos_p, sin_p = math.cos(phi), math.sin(phi)
    dx2 = (x1 - x2) / 2.0
    dy2 = (y1 - y2) / 2.0
    x1p = cos_p * dx2 + sin_p * dy2
    y1p = -sin_p * dx2 + cos_p * dy2

    lam = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
    if lam > 1.0:
        s = math.sqrt(lam)
        rx *= s
        ry *= s

    num = max(0.0, rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p)
    den = max(1e-9, rx * rx * y1p * y1p + ry * ry * x1p * x1p)
    coef = math.sqrt(num / den) * (-1.0 if large_arc == sweep else 1.0)
    cxp = coef * (rx * y1p / ry)
    cyp = coef * (-ry * x1p / rx)

    cx = cos_p * cxp - sin_p * cyp + (x1 + x2) / 2.0
    cy = sin_p * cxp + cos_p * cyp + (y1 + y2) / 2.0

    def _vec_ang(ux: float, uy: float, vx: float, vy: float) -> float:
        dot = ux * vx + uy * vy
        mag = max(1e-9, math.hypot(ux, uy) * math.hypot(vx, vy))
        ang = math.acos(max(-1.0, min(1.0, dot / mag)))
        return -ang if (ux * vy - uy * vx) < 0 else ang

    vx1, vy1 = (x1p - cxp) / rx, (y1p - cyp) / ry
    vx2, vy2 = (-x1p - cxp) / rx, (-y1p - cyp) / ry
    theta1 = _vec_ang(1.0, 0.0, vx1, vy1)
    dtheta = _vec_ang(vx1, vy1, vx2, vy2)
    if not sweep and dtheta > 0:
        dtheta -= 2.0 * math.pi
    elif sweep and dtheta < 0:
        dtheta += 2.0 * math.pi

    pts: list[tuple[float, float]] = []
    for i in range(1, steps + 1):
        ang = theta1 + dtheta * (i / steps)
        ca, sa = math.cos(ang), math.sin(ang)
        x = cx + cos_p * rx * ca - sin_p * ry * sa
        y = cy + sin_p * rx * ca + cos_p * ry * sa
        pts.append((x, y))
    return pts


def parse_svg_path_to_subpaths(
    d: str,
    width: float,
    height: float,
) -> list[tuple[list[tuple[float, float]], bool]]:
    """
    Parses an SVG path `d` string in normalized 0..1000 coordinates into a list of
    `(pixel_points, is_closed)` subpaths scaled to `(width, height)`.
    Supports M/m, L/l, H/h, V/v, Q/q, T/t, C/c, S/s, A/a, Z/z.
    """
    tokens = _SVG_TOKEN_RE.findall(str(d or ""))
    if not tokens:
        return []

    sx = width / 1000.0
    sy = height / 1000.0

    def _to_px(pt: tuple[float, float]) -> tuple[float, float]:
        return (pt[0] * sx, pt[1] * sy)

    subpaths: list[tuple[list[tuple[float, float]], bool]] = []
    cur_pts: list[tuple[float, float]] = []
    cur: tuple[float, float] = (0.0, 0.0)
    start: tuple[float, float] = (0.0, 0.0)
    last_cubic_ctrl: tuple[float, float] | None = None
    last_quad_ctrl: tuple[float, float] | None = None
    last_cmd = ""

    idx = 0
    cmd = ""

    def _is_cmd(tok: str) -> bool:
        return len(tok) == 1 and tok.isalpha()

    def _has_nums(count: int) -> bool:
        if idx + count > len(tokens):
            return False
        for k in range(count):
            if _is_cmd(tokens[idx + k]):
                return False
        return True

    def _read_nums(count: int) -> list[float]:
        nonlocal idx
        vals = [float(tokens[idx + k]) for k in range(count)]
        idx += count
        return vals

    def _flush(closed: bool = False) -> None:
        nonlocal cur_pts
        if cur_pts:
            subpaths.append(([_to_px(p) for p in cur_pts], closed))
            cur_pts = []

    while idx < len(tokens):
        if _is_cmd(tokens[idx]):
            cmd = tokens[idx]
            idx += 1
            if cmd in ("Z", "z"):
                if cur_pts:
                    if cur != start:
                        cur_pts.append(start)
                    cur = start
                    _flush(closed=True)
                last_cubic_ctrl = None
                last_quad_ctrl = None
                last_cmd = cmd
                continue
        elif not cmd:
            idx += 1
            continue

        if cmd in ("M", "m"):
            if not _has_nums(2):
                idx += 1
                continue
            x, y = _read_nums(2)
            _flush(closed=False)
            if cmd == "m" and (last_cmd != ""):
                cur = (cur[0] + x, cur[1] + y)
            else:
                cur = (x, y)
            start = cur
            cur_pts = [cur]
            last_cubic_ctrl = None
            last_quad_ctrl = None
            last_cmd = cmd
            # Subsequent pairs after M/m are treated as implicit L/l
            cmd = "L" if cmd == "M" else "l"
            continue

        if cmd in ("L", "l"):
            if not _has_nums(2):
                idx += 1
                continue
            x, y = _read_nums(2)
            nxt = (cur[0] + x, cur[1] + y) if cmd == "l" else (x, y)
            if not cur_pts:
                cur_pts = [cur]
            cur_pts.append(nxt)
            cur = nxt
            last_cubic_ctrl = None
            last_quad_ctrl = None
            last_cmd = cmd
            continue

        if cmd in ("H", "h"):
            if not _has_nums(1):
                idx += 1
                continue
            (x,) = _read_nums(1)
            nxt = (cur[0] + x, cur[1]) if cmd == "h" else (x, cur[1])
            if not cur_pts:
                cur_pts = [cur]
            cur_pts.append(nxt)
            cur = nxt
            last_cubic_ctrl = None
            last_quad_ctrl = None
            last_cmd = cmd
            continue

        if cmd in ("V", "v"):
            if not _has_nums(1):
                idx += 1
                continue
            (y,) = _read_nums(1)
            nxt = (cur[0], cur[1] + y) if cmd == "v" else (cur[0], y)
            if not cur_pts:
                cur_pts = [cur]
            cur_pts.append(nxt)
            cur = nxt
            last_cubic_ctrl = None
            last_quad_ctrl = None
            last_cmd = cmd
            continue

        if cmd in ("Q", "q"):
            if not _has_nums(4):
                idx += 1
                continue
            cx, cy, x, y = _read_nums(4)
            if cmd == "q":
                ctrl = (cur[0] + cx, cur[1] + cy)
                nxt = (cur[0] + x, cur[1] + y)
            else:
                ctrl = (cx, cy)
                nxt = (x, y)
            if not cur_pts:
                cur_pts = [cur]
            cur_pts.extend(_sample_quad_bezier(cur, ctrl, nxt))
            cur = nxt
            last_quad_ctrl = ctrl
            last_cubic_ctrl = None
            last_cmd = cmd
            continue

        if cmd in ("T", "t"):
            if not _has_nums(2):
                idx += 1
                continue
            x, y = _read_nums(2)
            if last_cmd in ("Q", "q", "T", "t") and last_quad_ctrl is not None:
                ctrl = (2.0 * cur[0] - last_quad_ctrl[0], 2.0 * cur[1] - last_quad_ctrl[1])
            else:
                ctrl = cur
            nxt = (cur[0] + x, cur[1] + y) if cmd == "t" else (x, y)
            if not cur_pts:
                cur_pts = [cur]
            cur_pts.extend(_sample_quad_bezier(cur, ctrl, nxt))
            cur = nxt
            last_quad_ctrl = ctrl
            last_cubic_ctrl = None
            last_cmd = cmd
            continue

        if cmd in ("C", "c"):
            if not _has_nums(6):
                idx += 1
                continue
            c1x, c1y, c2x, c2y, x, y = _read_nums(6)
            if cmd == "c":
                c1 = (cur[0] + c1x, cur[1] + c1y)
                c2 = (cur[0] + c2x, cur[1] + c2y)
                nxt = (cur[0] + x, cur[1] + y)
            else:
                c1 = (c1x, c1y)
                c2 = (c2x, c2y)
                nxt = (x, y)
            if not cur_pts:
                cur_pts = [cur]
            cur_pts.extend(_sample_cubic_bezier(cur, c1, c2, nxt))
            cur = nxt
            last_cubic_ctrl = c2
            last_quad_ctrl = None
            last_cmd = cmd
            continue

        if cmd in ("S", "s"):
            if not _has_nums(4):
                idx += 1
                continue
            c2x, c2y, x, y = _read_nums(4)
            if last_cmd in ("C", "c", "S", "s") and last_cubic_ctrl is not None:
                c1 = (2.0 * cur[0] - last_cubic_ctrl[0], 2.0 * cur[1] - last_cubic_ctrl[1])
            else:
                c1 = cur
            if cmd == "s":
                c2 = (cur[0] + c2x, cur[1] + c2y)
                nxt = (cur[0] + x, cur[1] + y)
            else:
                c2 = (c2x, c2y)
                nxt = (x, y)
            if not cur_pts:
                cur_pts = [cur]
            cur_pts.extend(_sample_cubic_bezier(cur, c1, c2, nxt))
            cur = nxt
            last_cubic_ctrl = c2
            last_quad_ctrl = None
            last_cmd = cmd
            continue

        if cmd in ("A", "a"):
            if not _has_nums(7):
                idx += 1
                continue
            rx, ry, rot, large_flag, sweep_flag, x, y = _read_nums(7)
            nxt = (cur[0] + x, cur[1] + y) if cmd == "a" else (x, y)
            if not cur_pts:
                cur_pts = [cur]
            cur_pts.extend(_sample_svg_arc(cur, rx, ry, rot, bool(int(round(large_flag))), bool(int(round(sweep_flag))), nxt))
            cur = nxt
            last_cubic_ctrl = None
            last_quad_ctrl = None
            last_cmd = cmd
            continue

        idx += 1

    _flush(closed=False)
    return subpaths


# --- Phase 3: Tapered Freehand Ribbons & Calligraphy Variable Width ---


def build_tapered_ribbon_polygon(
    pts: list[tuple[float, float]],
    base_width: float,
    *,
    taper_fraction: float = 0.12,
    calligraphy_angle_deg: float | None = None,
) -> list[tuple[float, float]]:
    """
    Converts a polyline into a closed tapered ribbon polygon whose width smoothly
    tapers over the first and last `taper_fraction` (default 12%) of arc length.
    When `calligraphy_angle_deg` is set, modulates stroke width by the angle between
    stroke tangent and the chisel nib for authentic angled calligraphy strokes.
    """
    if len(pts) < 2:
        return []

    # Deduplicate near-identical consecutive points
    clean: list[tuple[float, float]] = [pts[0]]
    for p in pts[1:]:
        if math.hypot(p[0] - clean[-1][0], p[1] - clean[-1][1]) >= 0.5:
            clean.append(p)
    if len(clean) < 2:
        return []

    cum_len: list[float] = [0.0]
    for i in range(1, len(clean)):
        cum_len.append(cum_len[-1] + math.hypot(clean[i][0] - clean[i - 1][0], clean[i][1] - clean[i - 1][1]))
    total_len = cum_len[-1]
    if total_len < 1e-3:
        return []

    half_base = max(0.75, base_width / 2.0)
    nib_rad = math.radians(calligraphy_angle_deg) if calligraphy_angle_deg is not None else None

    left_side: list[tuple[float, float]] = []
    right_side: list[tuple[float, float]] = []

    n = len(clean)
    for i, (px, py) in enumerate(clean):
        if i == 0:
            tx, ty = clean[1][0] - px, clean[1][1] - py
        elif i == n - 1:
            tx, ty = px - clean[n - 2][0], py - clean[n - 2][1]
        else:
            tx, ty = clean[i + 1][0] - clean[i - 1][0], clean[i + 1][1] - clean[i - 1][1]
        mag = math.hypot(tx, ty)
        if mag < 1e-6:
            nx, ny = 0.0, 1.0
        else:
            tx /= mag
            ty /= mag
            nx, ny = -ty, tx

        u = cum_len[i] / total_len
        taper = 1.0
        if taper_fraction > 0.0:
            if u < taper_fraction:
                s = u / taper_fraction
                taper = 0.24 + 0.76 * (s * s * (3.0 - 2.0 * s))
            elif u > (1.0 - taper_fraction):
                s = (1.0 - u) / taper_fraction
                taper = 0.24 + 0.76 * (s * s * (3.0 - 2.0 * s))

        nib_mul = 1.0
        if nib_rad is not None:
            # Thick when moving perpendicular to nib angle, thin when moving along nib angle
            stroke_ang = math.atan2(ty, tx)
            nib_mul = 0.28 + 1.02 * abs(math.sin(stroke_ang - nib_rad))

        r = max(0.5, half_base * taper * nib_mul)
        left_side.append((px + nx * r, py + ny * r))
        right_side.append((px - nx * r, py - ny * r))

    return left_side + list(reversed(right_side))


def build_bracket_polyline(
    p_from: tuple[float, float],
    p_to: tuple[float, float],
    *,
    style: str = "curly",
    side: str = "left",
    depth: float = 18.0,
) -> tuple[list[tuple[float, float]], tuple[float, float]]:
    """
    Generates polyline points for a curly brace or square bracket spanning `p_from..p_to`
    and returns `(points, tip_anchor_for_label)`.
    """
    x1, y1 = p_from
    x2, y2 = p_to
    dx, dy = x2 - x1, y2 - y1
    seg = math.hypot(dx, dy)
    if seg < 1e-3:
        return [p_from, p_to], p_from

    ux, uy = dx / seg, dy / seg
    # Determine outward normal according to `side`
    nx1, ny1 = -uy, ux
    nx2, ny2 = uy, -ux
    s = str(side or "left").strip().lower()
    if s == "left":
        nx, ny = (nx1, ny1) if nx1 <= nx2 else (nx2, ny2)
    elif s == "right":
        nx, ny = (nx1, ny1) if nx1 >= nx2 else (nx2, ny2)
    elif s == "top":
        nx, ny = (nx1, ny1) if ny1 <= ny2 else (nx2, ny2)
    else:  # bottom
        nx, ny = (nx1, ny1) if ny1 >= ny2 else (nx2, ny2)

    d = max(6.0, min(seg * 0.35, float(depth)))
    mx, my = (x1 + x2) / 2.0, (y1 + y2) / 2.0
    tip = (mx + nx * d, my + ny * d)

    if str(style or "curly").strip().lower() == "square":
        pts = [
            (x1, y1),
            (x1 + nx * d * 0.72, y1 + ny * d * 0.72),
            (x2 + nx * d * 0.72, y2 + ny * d * 0.72),
            (x2, y2),
        ]
        return pts, (mx + nx * d * 0.95, my + ny * d * 0.95)

    # Smooth curly brace constructed from 4 cubic/quadratic segments
    half_d = d * 0.52
    c_start = (x1 + nx * half_d, y1 + ny * half_d)
    mid_a = (x1 + ux * (seg * 0.44) + nx * half_d, y1 + uy * (seg * 0.44) + ny * half_d)
    mid_b = (x1 + ux * (seg * 0.56) + nx * half_d, y1 + uy * (seg * 0.56) + ny * half_d)
    c_end = (x2 + nx * half_d, y2 + ny * half_d)

    pts: list[tuple[float, float]] = [(x1, y1)]
    pts.extend(_sample_quad_bezier((x1, y1), c_start, (x1 + ux * (seg * 0.14) + nx * half_d, y1 + uy * (seg * 0.14) + ny * half_d), steps=8))
    pts.append(mid_a)
    pts.extend(_sample_quad_bezier(mid_a, (mx + nx * half_d, my + ny * half_d), tip, steps=8))
    pts.extend(_sample_quad_bezier(tip, (mx + nx * half_d, my + ny * half_d), mid_b, steps=8))
    pts.append((x1 + ux * (seg * 0.86) + nx * half_d, y1 + uy * (seg * 0.86) + ny * half_d))
    pts.extend(_sample_quad_bezier((x1 + ux * (seg * 0.86) + nx * half_d, y1 + uy * (seg * 0.86) + ny * half_d), c_end, (x2, y2), steps=8))
    return pts, (mx + nx * (d * 1.25), my + ny * (d * 1.25))
