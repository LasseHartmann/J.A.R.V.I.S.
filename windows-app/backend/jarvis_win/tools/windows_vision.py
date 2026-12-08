"""Multi-Monitor Desktop Screen Vision via mss (<15ms/screen) + Privacy Shield + Gemini 4 Vision."""

from __future__ import annotations

import asyncio
import ctypes
import ctypes.wintypes
import io
import sys
import threading
import time
from typing import Any

from PIL import Image, ImageDraw

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .telemetry import get_foreground_window_title

_PW_RENDERFULLCONTENT = 2
_nav_lock = threading.Lock()
_last_navigation_ts: float = 0.0


def is_desktop_interactive() -> bool:
    """Returns True if the current process has access to the active interactive Win32 input desktop."""
    if sys.platform != "win32":
        return True
    try:
        user32 = ctypes.windll.user32
        hdesk = user32.OpenInputDesktop(0, False, 0x0001)
        if not hdesk:
            return False
        user32.CloseDesktop(hdesk)
        return True
    except Exception:
        return False


def mark_app_navigation() -> None:
    """Marks that a browser URL or desktop app was just launched so subsequent captures settle cleanly."""
    global _last_navigation_ts
    with _nav_lock:
        _last_navigation_ts = time.monotonic()


def wait_post_navigation_settle(window_sec: float = 1.8, max_wait_sec: float = 1.2) -> float:
    """If an app/URL was launched <1.8s ago, waits up to 1.2s so the target window renders before screenshot."""
    with _nav_lock:
        last_ts = _last_navigation_ts
    if last_ts <= 0.0:
        return 0.0
    elapsed = time.monotonic() - last_ts
    if 0.0 <= elapsed < window_sec:
        sleep_for = min(max_wait_sec, window_sec - elapsed)
        if sleep_for > 0.0:
            time.sleep(sleep_for)
            return sleep_for
    return 0.0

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


class _BitmapInfoHeader(ctypes.Structure):
    _fields_ = [
        ("biSize", ctypes.wintypes.DWORD),
        ("biWidth", ctypes.wintypes.LONG),
        ("biHeight", ctypes.wintypes.LONG),
        ("biPlanes", ctypes.wintypes.WORD),
        ("biBitCount", ctypes.wintypes.WORD),
        ("biCompression", ctypes.wintypes.DWORD),
        ("biSizeImage", ctypes.wintypes.DWORD),
        ("biXPelsPerMeter", ctypes.wintypes.LONG),
        ("biYPelsPerMeter", ctypes.wintypes.LONG),
        ("biClrUsed", ctypes.wintypes.DWORD),
        ("biClrImportant", ctypes.wintypes.DWORD),
    ]


class _BitmapInfo(ctypes.Structure):
    _fields_ = [("bmiHeader", _BitmapInfoHeader), ("bmiColors", ctypes.wintypes.DWORD * 3)]


def _pick_print_window_hwnd(mon: dict[str, Any]) -> int:
    """Selects a visible non-minimized window on the target monitor for Layer 3 PrintWindow capture."""
    if sys.platform != "win32":
        return 0
    user32 = ctypes.windll.user32
    m_left = int(mon.get("left", 0))
    m_top = int(mon.get("top", 0))
    m_right = m_left + int(mon.get("width", 1920))
    m_bottom = m_top + int(mon.get("height", 1080))

    def _window_title(hwnd: int) -> str:
        length = user32.GetWindowTextLengthW(hwnd)
        if length <= 0:
            return ""
        buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, buf, length + 1)
        return buf.value.strip()

    fg = int(user32.GetForegroundWindow() or 0)
    if fg and user32.IsWindowVisible(fg) and not user32.IsIconic(fg):
        t_low = _window_title(fg).lower()
        if not (t_low in ("j.a.r.v.i.s.", "j.a.r.v.i.s", "jarvis") or t_low.startswith("j.a.r.v.i.s.")):
            r = ctypes.wintypes.RECT()
            if user32.GetWindowRect(fg, ctypes.byref(r)) and (r.right - r.left) > 80 and (r.bottom - r.top) > 80:
                if min(int(r.right), m_right) > max(int(r.left), m_left) and min(int(r.bottom), m_bottom) > max(int(r.top), m_top):
                    return fg

    best_hwnd = 0
    best_area = 0
    EnumWindowsProc = ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.wintypes.HWND, ctypes.wintypes.LPARAM)

    def _cb(hwnd: int, _lparam: int) -> bool:
        nonlocal best_hwnd, best_area
        if not user32.IsWindowVisible(hwnd) or user32.IsIconic(hwnd):
            return True
        title = _window_title(hwnd)
        t_low = title.lower()
        if not title or t_low in ("j.a.r.v.i.s.", "j.a.r.v.i.s", "jarvis", "program manager") or t_low.startswith("j.a.r.v.i.s."):
            return True
        r = ctypes.wintypes.RECT()
        if user32.GetWindowRect(hwnd, ctypes.byref(r)):
            w = int(r.right - r.left)
            h = int(r.bottom - r.top)
            if w > 120 and h > 100:
                ix = max(0, min(int(r.right), m_right) - max(int(r.left), m_left))
                iy = max(0, min(int(r.bottom), m_bottom) - max(int(r.top), m_top))
                area = ix * iy
                if area > best_area:
                    best_area = area
                    best_hwnd = int(hwnd)
        return True

    try:
        user32.EnumWindows(EnumWindowsProc(_cb), 0)
    except Exception:
        pass
    return best_hwnd or fg


def _capture_print_window_fallback(mon: dict[str, Any]) -> Image.Image:
    """Layer 3 Win32 PrintWindow(hwnd, mem_dc, PW_RENDERFULLCONTENT=2) fallback when mss & ImageGrab both fail."""
    if sys.platform != "win32":
        raise RuntimeError("PrintWindow fallback is only available on Windows.")
    user32 = ctypes.windll.user32
    gdi32 = ctypes.windll.gdi32
    hwnd = _pick_print_window_hwnd(mon)
    if not hwnd:
        raise RuntimeError("No capturable Win32 window found for PrintWindow fallback.")

    rect = ctypes.wintypes.RECT()
    if not user32.GetWindowRect(hwnd, ctypes.byref(rect)):
        raise RuntimeError("GetWindowRect failed for PrintWindow fallback.")
    w = int(rect.right - rect.left)
    h = int(rect.bottom - rect.top)
    if w <= 0 or h <= 0:
        raise RuntimeError("Window has zero dimensions for PrintWindow fallback.")

    screen_dc = user32.GetWindowDC(hwnd)
    if not screen_dc:
        screen_dc = user32.GetDC(0)
    if not screen_dc:
        raise RuntimeError("Could not acquire Win32 device context.")

    mem_dc = None
    bmp = None
    old_obj = None
    try:
        mem_dc = gdi32.CreateCompatibleDC(screen_dc)
        if not mem_dc:
            raise RuntimeError("CreateCompatibleDC failed.")
        bmp = gdi32.CreateCompatibleBitmap(screen_dc, w, h)
        if not bmp:
            raise RuntimeError("CreateCompatibleBitmap failed.")
        old_obj = gdi32.SelectObject(mem_dc, bmp)

        ok = user32.PrintWindow(hwnd, mem_dc, _PW_RENDERFULLCONTENT)
        if not ok:
            ok = user32.PrintWindow(hwnd, mem_dc, 0)
        if not ok:
            raise RuntimeError("Win32 PrintWindow returned 0.")

        bmi = _BitmapInfo()
        bmi.bmiHeader.biSize = ctypes.sizeof(_BitmapInfoHeader)
        bmi.bmiHeader.biWidth = w
        bmi.bmiHeader.biHeight = -h  # top-down DIB
        bmi.bmiHeader.biPlanes = 1
        bmi.bmiHeader.biBitCount = 32
        bmi.bmiHeader.biCompression = 0  # BI_RGB

        buf = ctypes.create_string_buffer(w * h * 4)
        lines = gdi32.GetDIBits(mem_dc, bmp, 0, h, buf, ctypes.byref(bmi), 0)
        if not lines:
            raise RuntimeError("GetDIBits failed during PrintWindow fallback.")
        return Image.frombuffer("RGB", (w, h), buf.raw, "raw", "BGRX", 0, 1).copy()
    finally:
        if old_obj and mem_dc:
            try:
                gdi32.SelectObject(mem_dc, old_obj)
            except Exception:
                pass
        if bmp:
            try:
                gdi32.DeleteObject(bmp)
            except Exception:
                pass
        if mem_dc:
            try:
                gdi32.DeleteDC(mem_dc)
            except Exception:
                pass
        try:
            user32.ReleaseDC(hwnd, screen_dc)
        except Exception:
            try:
                user32.ReleaseDC(0, screen_dc)
            except Exception:
                pass


def get_active_monitor_selector_sync() -> int:
    """
    v6.3.0: Returns the 1-based spatial monitor index matching `_describe_monitors()` that
    contains the active foreground window center (or cursor point fallback), defaulting to `1`.
    """
    try:
        import mss

        mss_cls = getattr(mss, "MSS", mss.mss)
        with mss_cls() as sct:
            phys = _describe_monitors(sct.monitors)
    except Exception:
        return 1

    if len(phys) <= 1:
        return int(phys[0]["spatial_index"]) if phys else 1

    def _find_containing_monitor(px: int, py: int) -> int | None:
        for m in phys:
            ml = int(m.get("left", 0))
            mt = int(m.get("top", 0))
            mr = ml + int(m.get("width", 0))
            mb = mt + int(m.get("height", 0))
            if ml <= px < mr and mt <= py < mb:
                return int(m["spatial_index"])
        return None

    if sys.platform == "win32":
        try:
            user32 = ctypes.windll.user32
            fg = int(user32.GetForegroundWindow() or 0)
            if fg and user32.IsWindowVisible(fg) and not user32.IsIconic(fg):
                r = ctypes.wintypes.RECT()
                if user32.GetWindowRect(fg, ctypes.byref(r)) and r.right > r.left and r.bottom > r.top:
                    cx = int((r.left + r.right) // 2)
                    cy = int((r.top + r.bottom) // 2)
                    found = _find_containing_monitor(cx, cy)
                    if found is not None:
                        return found
        except Exception:
            pass
        try:
            user32 = ctypes.windll.user32
            pt = ctypes.wintypes.POINT()
            if user32.GetCursorPos(ctypes.byref(pt)):
                found = _find_containing_monitor(int(pt.x), int(pt.y))
                if found is not None:
                    return found
        except Exception:
            pass

    prim = next((m for m in phys if m.get("is_primary_resolved")), phys[0])
    return int(prim.get("spatial_index", 1))


def _grab_monitor_image(
    sct: Any,
    mon: dict[str, Any],
    sensitive_rects: list[tuple[int, int, int, int]],
    max_width: int = 1024,
) -> Image.Image:
    """Grabs a single physical monitor as an in-memory RGB PIL.Image with Privacy Shield redaction."""
    m_left = int(mon.get("left", 0))
    m_top = int(mon.get("top", 0))
    m_width = int(mon.get("width", 1920))
    m_height = int(mon.get("height", 1080))
    grab_rect = {"left": m_left, "top": m_top, "width": m_width, "height": m_height}

    img: Image.Image | None = None
    if sct is not None:
        try:
            shot = sct.grab(grab_rect)
            img = Image.frombytes("RGB", shot.size, shot.bgra, "raw", "BGRX")
        except Exception:
            img = None
    if img is None:
        try:
            from PIL import ImageGrab

            img = ImageGrab.grab(
                bbox=(m_left, m_top, m_left + m_width, m_top + m_height),
                all_screens=True,
            ).convert("RGB")
        except Exception:
            img = None
    if img is None:
        img = _capture_print_window_fallback(mon)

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

    return img


def _grab_and_encode(
    sct: Any,
    mon: dict[str, Any],
    sensitive_rects: list[tuple[int, int, int, int]],
    max_width: int = 1440,
    quality: int = 80,
) -> bytes:
    img = _grab_monitor_image(sct, mon, sensitive_rects, max_width=max_width)
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=quality, optimize=True)
    return buf.getvalue()


def capture_monitors_images_sync(
    monitor: str | int | None = "all",
    max_width: int = 1024,
) -> list[tuple[str, Image.Image]]:
    """
    v6.3.0: Captures one or ALL connected physical monitors as labeled in-memory `PIL.Image` objects
    (using the exact `mss` -> `PIL.ImageGrab` -> Win32 `PrintWindow` + Privacy Shield redaction pipeline)
    so callers can composite a calibration grid in RAM and JPEG-encode ONCE while keeping the
    un-gridded `PIL.Image` ready for Pass-2 verification.
    """
    import mss

    mss_cls = getattr(mss, "MSS", mss.mss)
    sensitive_rects = _get_sensitive_window_rects()
    sel = "all" if monitor is None else str(monitor).strip().lower()

    try:
        with mss_cls() as sct:
            phys = _describe_monitors(sct.monitors)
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

            results: list[tuple[str, Image.Image]] = []
            for m in chosen:
                try:
                    results.append((m["label"], _grab_monitor_image(sct, m, sensitive_rects, max_width=max_width)))
                except Exception:
                    continue
            return results
    except Exception:
        # Fallback if mss initialization itself fails (try ImageGrab -> PrintWindow directly)
        fallback_mon = {
            "left": 0,
            "top": 0,
            "width": 1920,
            "height": 1080,
            "label": "Monitor 1 (Primary, Fallback)",
            "is_primary_resolved": True,
            "position_tag": "",
        }
        try:
            return [(fallback_mon["label"], _grab_monitor_image(None, fallback_mon, sensitive_rects, max_width=max_width))]
        except Exception:
            return []


def capture_monitors_jpeg_sync(
    monitor: str | int | None = "all",
    max_width: int = 1440,
    quality: int = 80,
) -> list[tuple[str, bytes]]:
    """
    Captures one or ALL connected physical monitors as crisp labeled JPEGs.
    Uses 3-layer fallback: mss -> PIL.ImageGrab -> Win32 PrintWindow(PW_RENDERFULLCONTENT).
    Supports monitor='all' (default), 0, 'primary', 'left', 'right', or 1-based spatial index.
    """
    imgs = capture_monitors_images_sync(monitor=monitor, max_width=max_width)
    out: list[tuple[str, bytes]] = []
    for lbl, img in imgs:
        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=quality, optimize=True)
        out.append((lbl, buf.getvalue()))
    return out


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
            ToolParam(
                "include_camera",
                "boolean",
                "Optional. Set true to ALSO snap connected Windows webcam(s) in parallel alongside the screen(s) so both are checked in one pass (default false).",
            ),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        question = str(args.get("question") or "Describe what is currently visible across all screens.").strip()
        raw_mon = args.get("monitor")
        monitor = "all" if raw_mon is None or str(raw_mon).strip() == "" else raw_mon
        raw_cam = args.get("include_camera", False)
        include_camera = raw_cam if isinstance(raw_cam, bool) else str(raw_cam).strip().lower() in ("true", "1", "yes")

        active_title = await asyncio.to_thread(get_foreground_window_title)
        if is_window_privacy_protected(active_title):
            return ToolResult.fail(
                f"Screen Vision blocked by Jarvis Privacy Shield because the active window ('{active_title}') "
                "appears to be a password manager, private browser, or banking session."
            )

        if not ctx.settings_store.current.gemini_api_key.strip():
            return ToolResult.fail("Gemini API key is required for Desktop Screen Vision.")

        async def _capture_cams_safe() -> list[tuple[str, bytes]]:
            if not include_camera:
                return []
            try:
                from .windows_camera import capture_camera_jpegs_sync

                return await asyncio.to_thread(capture_camera_jpegs_sync, "all")
            except Exception:
                return []

        captures, cam_captures = await asyncio.gather(
            asyncio.to_thread(capture_monitors_jpeg_sync, monitor),
            _capture_cams_safe(),
        )
        all_captures = list(captures) + list(cam_captures)
        if not all_captures:
            if not await asyncio.to_thread(is_desktop_interactive):
                return ToolResult.fail(
                    "Cannot capture display because the Windows desktop is locked or J.A.R.V.I.S. "
                    "was started in a non-interactive session. Unlock your PC or relaunch J.A.R.V.I.S. from the Start Menu."
                )
            return ToolResult.fail("Could not capture desktop screen.")
        labels = ", ".join(lbl for lbl, _ in all_captures)
        gemini = ctx.gemini_factory()
        analysis = await gemini.analyze_images(
            images=all_captures,
            prompt=(
                f"Captured views: {labels}. Active foreground window title: '{active_title}'. "
                f"User question: {question}"
            ),
        )
        return ToolResult.ok(
            analysis,
            data={
                "monitors_captured": [lbl for lbl, _ in captures],
                "cameras_captured": [lbl for lbl, _ in cam_captures],
            },
        )
