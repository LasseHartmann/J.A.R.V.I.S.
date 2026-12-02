"""Multi-Monitor Desktop Screen Vision via mss (<15ms/screen) + Privacy Shield + Gemini 4 Vision."""

from __future__ import annotations

import asyncio
import ctypes
import ctypes.wintypes
import io
import sys
from typing import Any

from PIL import Image, ImageDraw

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .telemetry import get_foreground_window_title

_SENSITIVE_WINDOW_KEYWORDS = (
    "1password",
    "bitwarden",
    "keepass",
    "lastpass",
    "dashlane",
    "nordpass",
    "proton pass",
    "password",
    "passwort",
    "private browsing",
    "inprivate",
    "incognito",
    "online banking",
    "sparkasse",
    "deutsche bank",
    "commerzbank",
    "dkb",
    "ing-diba",
    "n26",
    "paypal",
    "revolut",
    "credential",
    "recovery phrase",
    "seed phrase",
)


def is_window_privacy_protected(window_title: str) -> bool:
    low = (window_title or "").lower()
    return any(kw in low for kw in _SENSITIVE_WINDOW_KEYWORDS)


def _get_sensitive_window_rects() -> list[tuple[int, int, int, int]]:
    """Returns virtual-screen bounding rectangles (left, top, right, bottom) of visible non-minimized sensitive windows."""
    if sys.platform != "win32":
        return []
    user32 = ctypes.windll.user32
    rects: list[tuple[int, int, int, int]] = []
    EnumWindowsProc = ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.wintypes.HWND, ctypes.wintypes.LPARAM)

    def _cb(hwnd: int, _lparam: int) -> bool:
        if not user32.IsWindowVisible(hwnd) or user32.IsIconic(hwnd):
            return True
        length = user32.GetWindowTextLengthW(hwnd)
        if length <= 0:
            return True
        buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, buf, length + 1)
        title = buf.value.strip()
        if title and is_window_privacy_protected(title):
            r = ctypes.wintypes.RECT()
            if user32.GetWindowRect(hwnd, ctypes.byref(r)):
                if r.right > r.left and r.bottom > r.top:
                    rects.append((int(r.left), int(r.top), int(r.right), int(r.bottom)))
        return True

    try:
        user32.EnumWindows(EnumWindowsProc(_cb), 0)
    except Exception:
        pass
    return rects


def _describe_monitors(raw_monitors: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """
    Sorts physical monitors left-to-right (then top-to-bottom) and attaches human-friendly
    spatial labels (Left / Center / Right / Primary) so Gemini knows exactly which screen is which.
    """
    phys = [dict(m) for m in raw_monitors[1:]] if len(raw_monitors) > 1 else [dict(raw_monitors[0])]
    phys.sort(key=lambda m: (int(m.get("left", 0)), int(m.get("top", 0))))

    count = len(phys)
    for idx, m in enumerate(phys):
        is_primary = bool(m.get("is_primary")) or (int(m.get("left", 0)) == 0 and int(m.get("top", 0)) == 0)
        pos_tag = ""
        if count == 2:
            pos_tag = "Left" if idx == 0 else "Right"
        elif count == 3:
            pos_tag = ("Left", "Center", "Right")[idx]
        elif count > 3:
            pos_tag = f"Position {idx + 1}"

        tags = [t for t in (pos_tag, "Primary" if is_primary else "Secondary") if t]
        tag_str = ", ".join(tags)
        m["spatial_index"] = idx + 1
        m["is_primary_resolved"] = is_primary
        m["position_tag"] = pos_tag.lower()
        m["label"] = f"Monitor {idx + 1} ({tag_str}, {m['width']}x{m['height']})"
    return phys


def _grab_and_encode(
    sct: Any,
    mon: dict[str, Any],
    sensitive_rects: list[tuple[int, int, int, int]],
    max_width: int = 1440,
) -> bytes:
    m_left = int(mon.get("left", 0))
    m_top = int(mon.get("top", 0))
    m_width = int(mon.get("width", 1920))
    m_height = int(mon.get("height", 1080))
    grab_rect = {"left": m_left, "top": m_top, "width": m_width, "height": m_height}

    try:
        shot = sct.grab(grab_rect)
        img = Image.frombytes("RGB", shot.size, shot.bgra, "raw", "BGRX")
    except Exception:
        from PIL import ImageGrab

        img = ImageGrab.grab(
            bbox=(m_left, m_top, m_left + m_width, m_top + m_height),
            all_screens=True,
        ).convert("RGB")

    # Black-box redact any visible sensitive window overlapping this monitor
    m_right = m_left + m_width
    m_bottom = m_top + m_height
    if sensitive_rects:
        draw = ImageDraw.Draw(img)
        for rl, rt, rr, rb in sensitive_rects:
            il = max(rl, m_left)
            it = max(rt, m_top)
            ir = min(rr, m_right)
            ib = min(rb, m_bottom)
            if ir > il and ib > it:
                # Account for any DPI scaling difference between virtual rect & grabbed pixels
                sx = img.width / max(1, m_right - m_left)
                sy = img.height / max(1, m_bottom - m_top)
                draw.rectangle(
                    (int((il - m_left) * sx), int((it - m_top) * sy), int((ir - m_left) * sx), int((ib - m_top) * sy)),
                    fill=(0, 0, 0),
                )

    if img.width > max_width:
        ratio = max_width / float(img.width)
        img = img.resize((max_width, max(1, int(img.height * ratio))), Image.Resampling.LANCZOS)

    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=80, optimize=True)
    return buf.getvalue()


def capture_monitors_jpeg_sync(
    monitor: str | int | None = "all",
    max_width: int = 1440,
) -> list[tuple[str, bytes]]:
    """
    Captures one or ALL connected physical monitors as crisp labeled JPEGs.
    Supports monitor='all' (default), 0, 'primary', 'left', 'right', or 1-based spatial index.
    """
    import mss

    mss_cls = getattr(mss, "MSS", mss.mss)
    sensitive_rects = _get_sensitive_window_rects()

    with mss_cls() as sct:
        phys = _describe_monitors(sct.monitors)
        sel = "all" if monitor is None else str(monitor).strip().lower()

        chosen: list[dict[str, Any]]
        if sel in ("", "all", "0", "both"):
            chosen = phys
        elif sel == "primary":
            prim = [m for m in phys if m["is_primary_resolved"]]
            chosen = prim[:1] if prim else phys[:1]
        elif sel in ("left", "right", "center"):
            matched = [m for m in phys if m["position_tag"] == sel]
            chosen = matched if matched else phys
        elif sel == "secondary":
            sec = [m for m in phys if not m["is_primary_resolved"]]
            chosen = sec if sec else phys
        elif sel.isdigit():
            idx = int(sel)
            if 1 <= idx <= len(phys):
                chosen = [phys[idx - 1]]
            else:
                chosen = phys
        else:
            chosen = phys

        return [(m["label"], _grab_and_encode(sct, m, sensitive_rects, max_width=max_width)) for m in chosen]


def capture_screen_jpeg_sync(monitor_index: int = 1, max_width: int = 1440) -> bytes:
    """Backward-compatible single-screen capture helper."""
    caps = capture_monitors_jpeg_sync(monitor=monitor_index, max_width=max_width)
    return caps[0][1]


class PcAnalyzeScreenVisionTool(JarvisTool):
    spec = ToolSpec(
        name="pc_analyze_screen_vision",
        description=(
            "Captures ALL connected Windows desktop monitors (at full readable resolution per screen) and analyzes them "
            "with Gemini 4 Vision. By default inspects BOTH/ALL screens simultaneously so you can answer about anything "
            "visible across a multi-monitor setup, or focus on 'left', 'right', 'primary', 'secondary', or a monitor number. "
            "Automatically shields password managers and banking windows."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "question",
                "string",
                "What to inspect or answer about what is currently visible on the user's screen(s).",
                required=True,
            ),
            ToolParam(
                "monitor",
                "string",
                "Which monitor to inspect: 'all' (default — captures every connected screen separately in high detail), "
                "'left', 'right', 'primary', 'secondary', or '1'/'2'.",
            ),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        question = str(args.get("question") or "Describe what is currently visible across all screens.").strip()
        raw_mon = args.get("monitor")
        monitor = "all" if raw_mon is None or str(raw_mon).strip() == "" else raw_mon

        active_title = await asyncio.to_thread(get_foreground_window_title)
        if is_window_privacy_protected(active_title):
            return ToolResult.fail(
                f"Screen Vision blocked by Jarvis Privacy Shield because the active window ('{active_title}') "
                "appears to be a password manager, private browser, or banking session."
            )

        if not ctx.settings_store.current.gemini_api_key.strip():
            return ToolResult.fail("Gemini API key is required for Desktop Screen Vision.")

        captures = await asyncio.to_thread(capture_monitors_jpeg_sync, monitor)
        labels = ", ".join(lbl for lbl, _ in captures)
        gemini = ctx.gemini_factory()
        analysis = await gemini.analyze_images(
            images=captures,
            prompt=(
                f"Captured screens: {labels}. Active foreground window title: '{active_title}'. "
                f"User question: {question}"
            ),
        )
        return ToolResult.ok(analysis, data={"monitors_captured": [lbl for lbl, _ in captures]})
