"""
Windows 11 Desktop Mouse, Keyboard, Multi-Touch & UI Automation (UIA) Screen Pilot:
  - Deep UIA tree inspection (up to depth 22 for Chrome/Edge/YouTube/Discord/Electron web DOMs)
  - Smooth Win32 virtual-desktop mouse control (SetCursorPos + SendInput VIRTUALDESK) across ALL monitors (including negative X coords)
  - Full mouse actions: hover, single/double/triple-click, press-and-hold, back/forward (X1/X2), modifier-clicks, cross-monitor & waypoint drags
  - AI Vision-Guided clicking (pc_locate_and_click) & dragging (pc_locate_and_drag) across all screens via Gemini 4 Vision
  - Native Win32 Multi-Touch Injection (InitializeTouchInjection + InjectTouchInput) & universal Ctrl+Wheel zoom/pinch, rotate, multi-finger swipes, key holds (pc_touch_gesture)
  - Bulletproof Win32 KEYEVENTF_UNICODE typing (EN + German äöüß€ + symbols + URLs)
  - Hotkeys (with hold_ms & repeat) & Scroll wheel with Privacy Shield and payment/delete safety guardrails
"""

from __future__ import annotations

import asyncio
import ctypes
import ctypes.wintypes
import json
import math
import re
import sys
import threading
import time
from typing import Any

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .telemetry import get_foreground_window_title
from .windows_vision import (
    _describe_monitors,
    capture_monitors_jpeg_sync,
    is_desktop_interactive,
    is_window_privacy_protected,
    wait_post_navigation_settle,
)

_RISKY_CLICK_KEYWORDS = (
    "buy now",
    "place order",
    "pay now",
    "confirm purchase",
    "checkout",
    "delete permanently",
    "empty recycle bin",
    "format drive",
    "jetzt kaufen",
    "zahlungspflichtig",
    "endgültig löschen",
    "überweisen",
)

_ui_lock = threading.Lock()
_last_elements: dict[int, dict[str, Any]] = {}
_abort_event: threading.Event | None = None


def set_abort_event(evt: threading.Event | None) -> None:
    global _abort_event
    _abort_event = evt


def is_abort_requested() -> bool:
    return _abort_event is not None and _abort_event.is_set()

# --- Win32 SendInput & Multi-Touch Injection ABI (exact 64-bit / 32-bit layout) ---

_ULONG_PTR = ctypes.c_uint64 if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_uint32
_INPUT_MOUSE = 0
_INPUT_KEYBOARD = 1

_MOUSEEVENTF_MOVE = 0x0001
_MOUSEEVENTF_LEFTDOWN = 0x0002
_MOUSEEVENTF_LEFTUP = 0x0004
_MOUSEEVENTF_RIGHTDOWN = 0x0008
_MOUSEEVENTF_RIGHTUP = 0x0010
_MOUSEEVENTF_MIDDLEDOWN = 0x0020
_MOUSEEVENTF_MIDDLEUP = 0x0040
_MOUSEEVENTF_XDOWN = 0x0080
_MOUSEEVENTF_XUP = 0x0100
_MOUSEEVENTF_WHEEL = 0x0800
_MOUSEEVENTF_HWHEEL = 0x01000
_MOUSEEVENTF_VIRTUALDESK = 0x4000
_MOUSEEVENTF_ABSOLUTE = 0x8000
_XBUTTON1 = 0x0001
_XBUTTON2 = 0x0002

_SM_XVIRTUALSCREEN = 76
_SM_YVIRTUALSCREEN = 77
_SM_CXVIRTUALSCREEN = 78
_SM_CYVIRTUALSCREEN = 79

_KEYEVENTF_EXTENDEDKEY = 0x0001
_KEYEVENTF_KEYUP = 0x0002
_KEYEVENTF_UNICODE = 0x0004

# Win32 Multi-Touch Injection constants
_PT_TOUCH = 0x00000002
_TOUCH_FEEDBACK_DEFAULT = 0x00000001
_TOUCH_FLAG_NONE = 0x00000000
_TOUCH_MASK_CONTACTAREA = 0x00000001
_TOUCH_MASK_ORIENTATION = 0x00000002
_TOUCH_MASK_PRESSURE = 0x00000004
_POINTER_FLAG_INRANGE = 0x00000002
_POINTER_FLAG_INCONTACT = 0x00000004
_POINTER_FLAG_DOWN = 0x00010000
_POINTER_FLAG_UPDATE = 0x00020000
_POINTER_FLAG_UP = 0x00040000

_touch_lock = threading.Lock()
_touch_initialized = False

_VK_MAP: dict[str, int] = {
    "ctrl": 0x11,
    "control": 0x11,
    "lctrl": 0xA2,
    "rctrl": 0xA3,
    "alt": 0x12,
    "lalt": 0xA4,
    "ralt": 0xA5,
    "shift": 0x10,
    "lshift": 0xA0,
    "rshift": 0xA1,
    "win": 0x5B,
    "lwin": 0x5B,
    "rwin": 0x5C,
    "cmd": 0x5B,
    "meta": 0x5B,
    "apps": 0x5D,
    "menu": 0x5D,
    "enter": 0x0D,
    "return": 0x0D,
    "tab": 0x09,
    "esc": 0x1B,
    "escape": 0x1B,
    "space": 0x20,
    "backspace": 0x08,
    "delete": 0x2E,
    "del": 0x2E,
    "insert": 0x2D,
    "up": 0x26,
    "down": 0x28,
    "left": 0x25,
    "right": 0x27,
    "home": 0x24,
    "end": 0x23,
    "pgup": 0x21,
    "pageup": 0x21,
    "pgdn": 0x22,
    "pagedown": 0x22,
    "printscreen": 0x2C,
    "prtsc": 0x2C,
    "snapshot": 0x2C,
    "capslock": 0x14,
    "numlock": 0x90,
    "scrolllock": 0x91,
    "pause": 0x13,
    "plus": 0xBB,
    "oem_plus": 0xBB,
    "=": 0xBB,
    "minus": 0xBD,
    "oem_minus": 0xBD,
    "-": 0xBD,
    "comma": 0xBC,
    "oem_comma": 0xBC,
    ",": 0xBC,
    "period": 0xBE,
    "oem_period": 0xBE,
    ".": 0xBE,
    "slash": 0xBF,
    "oem_2": 0xBF,
    "/": 0xBF,
    "backtick": 0xC0,
    "grave": 0xC0,
    "oem_3": 0xC0,
    "`": 0xC0,
    "bracketleft": 0xDB,
    "oem_4": 0xDB,
    "[": 0xDB,
    "backslash": 0xDC,
    "oem_5": 0xDC,
    "\\": 0xDC,
    "bracketright": 0xDD,
    "oem_6": 0xDD,
    "]": 0xDD,
    "quote": 0xDE,
    "oem_7": 0xDE,
    "'": 0xDE,
    "semicolon": 0xBA,
    "oem_1": 0xBA,
    ";": 0xBA,
    "browser_back": 0xA6,
    "browser_forward": 0xA7,
    "browser_refresh": 0xA8,
    "volume_mute": 0xAD,
    "volume_down": 0xAE,
    "volume_up": 0xAF,
    "media_next": 0xB0,
    "media_prev": 0xB1,
    "media_play_pause": 0xB3,
    **{f"numpad{d}": 0x60 + d for d in range(10)},
    **{f"f{n}": 0x6F + n for n in range(1, 13)},
    **{chr(c): c for c in range(ord("a"), ord("z") + 1)},
    **{str(d): 0x30 + d for d in range(10)},
}
# Lowercase letter VK codes are uppercase ASCII (0x41..0x5A)
for _ch in range(ord("a"), ord("z") + 1):
    _VK_MAP[chr(_ch)] = ord(chr(_ch).upper())

_EXTENDED_VKS = frozenset(
    {
        0x5B,
        0x5C,
        0x5D,
        0x2C,
        0x2D,
        0x2E,
        0x24,
        0x23,
        0x21,
        0x22,
        0x25,
        0x26,
        0x27,
        0x28,
        0x90,
        0xA3,
        0xA5,
        0xA6,
        0xA7,
        0xA8,
        0xAD,
        0xAE,
        0xAF,
        0xB0,
        0xB1,
        0xB3,
    }
)


class _MouseInput(ctypes.Structure):
    _fields_ = [
        ("dx", ctypes.c_long),
        ("dy", ctypes.c_long),
        ("mouseData", ctypes.wintypes.DWORD),
        ("dwFlags", ctypes.wintypes.DWORD),
        ("time", ctypes.wintypes.DWORD),
        ("dwExtraInfo", _ULONG_PTR),
    ]


class _KeybdInput(ctypes.Structure):
    _fields_ = [
        ("wVk", ctypes.wintypes.WORD),
        ("wScan", ctypes.wintypes.WORD),
        ("dwFlags", ctypes.wintypes.DWORD),
        ("time", ctypes.wintypes.DWORD),
        ("dwExtraInfo", _ULONG_PTR),
    ]


class _HardwareInput(ctypes.Structure):
    _fields_ = [
        ("uMsg", ctypes.wintypes.DWORD),
        ("wParamL", ctypes.wintypes.WORD),
        ("wParamH", ctypes.wintypes.WORD),
    ]


class _InputUnion(ctypes.Union):
    _fields_ = [("mi", _MouseInput), ("ki", _KeybdInput), ("hi", _HardwareInput)]


class _Input(ctypes.Structure):
    _fields_ = [("type", ctypes.wintypes.DWORD), ("union", _InputUnion)]


class _PointerInfo(ctypes.Structure):
    """Exact Win32 POINTER_INFO ABI layout (96 bytes on x64)."""

    _fields_ = [
        ("pointerType", ctypes.c_uint32),
        ("pointerId", ctypes.c_uint32),
        ("frameId", ctypes.c_uint32),
        ("pointerFlags", ctypes.c_uint32),
        ("sourceDevice", ctypes.wintypes.HANDLE),
        ("hwndTarget", ctypes.wintypes.HWND),
        ("ptPixelLocation", ctypes.wintypes.POINT),
        ("ptHimetricLocation", ctypes.wintypes.POINT),
        ("ptPixelLocationRaw", ctypes.wintypes.POINT),
        ("ptHimetricLocationRaw", ctypes.wintypes.POINT),
        ("dwTime", ctypes.wintypes.DWORD),
        ("historyCount", ctypes.c_uint32),
        ("InputData", ctypes.c_int32),
        ("dwKeyStates", ctypes.wintypes.DWORD),
        ("PerformanceCount", ctypes.c_uint64),
        ("ButtonChangeType", ctypes.c_int32),
    ]


class _PointerTouchInfo(ctypes.Structure):
    """Exact Win32 POINTER_TOUCH_INFO ABI layout (144 bytes on x64)."""

    _fields_ = [
        ("pointerInfo", _PointerInfo),
        ("touchFlags", ctypes.c_uint32),
        ("touchMask", ctypes.c_uint32),
        ("rcContact", ctypes.wintypes.RECT),
        ("rcContactRaw", ctypes.wintypes.RECT),
        ("orientation", ctypes.c_uint32),
        ("pressure", ctypes.c_uint32),
    ]


if ctypes.sizeof(ctypes.c_void_p) == 8:
    assert ctypes.sizeof(_PointerInfo) == 96, f"Expected POINTER_INFO=96B on x64, got {ctypes.sizeof(_PointerInfo)}"
    assert ctypes.sizeof(_PointerTouchInfo) == 144, f"Expected POINTER_TOUCH_INFO=144B on x64, got {ctypes.sizeof(_PointerTouchInfo)}"


def virtual_xy_to_sendinput_abs(
    vx: float,
    vy: float,
    v_left: int,
    v_top: int,
    v_width: int,
    v_height: int,
) -> tuple[int, int]:
    """
    Pure-math conversion from true Win32 virtual-desktop pixel coordinates (supporting negative X/Y,
    e.g. -1920..+1920 across dual monitors) into 0..65535 SendInput MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK coordinates.
    """
    denom_x = max(1, int(v_width) - 1)
    denom_y = max(1, int(v_height) - 1)
    ax = int(round(((float(vx) - float(v_left)) * 65535.0) / float(denom_x))) if int(v_width) > 1 else 0
    ay = int(round(((float(vy) - float(v_top)) * 65535.0) / float(denom_y))) if int(v_height) > 1 else 0
    return (max(0, min(65535, ax)), max(0, min(65535, ay)))


def _get_virtual_screen_metrics() -> tuple[int, int, int, int]:
    if sys.platform != "win32":
        return (0, 0, 1920, 1080)
    user32 = ctypes.windll.user32
    vl = int(user32.GetSystemMetrics(_SM_XVIRTUALSCREEN))
    vt = int(user32.GetSystemMetrics(_SM_YVIRTUALSCREEN))
    vw = int(user32.GetSystemMetrics(_SM_CXVIRTUALSCREEN))
    vh = int(user32.GetSystemMetrics(_SM_CYVIRTUALSCREEN))
    if vw <= 0 or vh <= 0:
        return (0, 0, 1920, 1080)
    return (vl, vt, vw, vh)


def _sleep_abortable(seconds: float) -> None:
    rem = max(0.0, float(seconds))
    while rem > 0.0 and not is_abort_requested():
        chunk = min(0.025, rem)
        time.sleep(chunk)
        rem -= chunk


def _send_inputs(inputs: list[_Input]) -> None:
    if sys.platform != "win32" or not inputs:
        return
    arr = (_Input * len(inputs))(*inputs)
    ctypes.windll.user32.SendInput(len(inputs), ctypes.byref(arr), ctypes.sizeof(_Input))


def _get_cursor_pos() -> tuple[int, int]:
    if sys.platform != "win32":
        return (0, 0)
    pt = ctypes.wintypes.POINT()
    ctypes.windll.user32.GetCursorPos(ctypes.byref(pt))
    return (int(pt.x), int(pt.y))


def _emit_virtual_move_input(x: int, y: int, v_metrics: tuple[int, int, int, int]) -> None:
    ax, ay = virtual_xy_to_sendinput_abs(x, y, *v_metrics)
    _send_inputs(
        [
            _Input(
                type=_INPUT_MOUSE,
                union=_InputUnion(
                    mi=_MouseInput(
                        dx=ax,
                        dy=ay,
                        dwFlags=_MOUSEEVENTF_MOVE | _MOUSEEVENTF_ABSOLUTE | _MOUSEEVENTF_VIRTUALDESK,
                    )
                ),
            )
        ]
    )


def _move_cursor_smooth(x: int, y: int, duration_sec: float = 0.12, emit_move_input: bool = False) -> None:
    if sys.platform != "win32" or is_abort_requested():
        return
    user32 = ctypes.windll.user32
    sx, sy = _get_cursor_pos()
    v_metrics = _get_virtual_screen_metrics() if emit_move_input else (0, 0, 1920, 1080)
    dur = max(0.0, float(duration_sec))
    steps = max(1, min(120, int(round(dur / 0.012)))) if dur > 0 else 1
    for i in range(1, steps + 1):
        if is_abort_requested():
            return
        t = i / steps
        # Smooth cubic ease-out
        ease = 1.0 - (1.0 - t) ** 3
        cx = int(round(sx + (x - sx) * ease))
        cy = int(round(sy + (y - sy) * ease))
        if emit_move_input:
            _emit_virtual_move_input(cx, cy, v_metrics)
        user32.SetCursorPos(cx, cy)
        if i < steps and dur > 0:
            time.sleep(dur / steps)
    if not is_abort_requested():
        if emit_move_input:
            _emit_virtual_move_input(int(x), int(y), v_metrics)
        user32.SetCursorPos(int(x), int(y))


def _mouse_button_flags(button: str) -> tuple[int, int, int]:
    """Returns (down_flag, up_flag, mouse_data) for left, right, middle, x1/back, x2/forward."""
    b = (button or "left").strip().lower()
    if b == "right":
        return (_MOUSEEVENTF_RIGHTDOWN, _MOUSEEVENTF_RIGHTUP, 0)
    if b == "middle":
        return (_MOUSEEVENTF_MIDDLEDOWN, _MOUSEEVENTF_MIDDLEUP, 0)
    if b in ("x1", "back", "xbutton1"):
        return (_MOUSEEVENTF_XDOWN, _MOUSEEVENTF_XUP, _XBUTTON1)
    if b in ("x2", "forward", "xbutton2"):
        return (_MOUSEEVENTF_XDOWN, _MOUSEEVENTF_XUP, _XBUTTON2)
    return (_MOUSEEVENTF_LEFTDOWN, _MOUSEEVENTF_LEFTUP, 0)


def _parse_key_combo(keys: str) -> tuple[list[int] | None, str]:
    raw = (keys or "").strip()
    if not raw:
        return None, "No keys specified."
    compact = raw.replace(" ", "")
    if compact == "+":
        parts = ["plus"]
    else:
        # Handle trailing or repeated '+' like 'ctrl++' cleanly
        normalized = re.sub(r"\+\+", "+plus", compact)
        if normalized.startswith("+"):
            normalized = "plus" + normalized[1:]
        parts = [p.strip().lower() for p in normalized.split("+") if p.strip()]
    if not parts:
        return None, "No keys specified."
    vks: list[int] = []
    for p in parts:
        vk = _VK_MAP.get(p)
        if vk is None:
            return None, f"Unsupported key '{p}' in hotkey '{keys}'."
        vks.append(vk)
    return vks, ""


def _parse_modifiers(modifiers: str | list[str] | tuple[str, ...] | None) -> list[int]:
    if not modifiers:
        return []
    tokens: list[str] = []
    if isinstance(modifiers, str):
        for seg in re.split(r"[+,\s]+", modifiers.strip().lower()):
            if seg:
                tokens.append(seg)
    else:
        for item in modifiers:
            for seg in re.split(r"[+,\s]+", str(item or "").strip().lower()):
                if seg:
                    tokens.append(seg)
    vks: list[int] = []
    for tok in tokens:
        vk = _VK_MAP.get(tok)
        if vk is not None and vk not in vks:
            vks.append(vk)
    return vks


def _press_vks(vks: list[int]) -> None:
    if not vks:
        return
    events: list[_Input] = []
    for vk in vks:
        flags = _KEYEVENTF_EXTENDEDKEY if vk in _EXTENDED_VKS else 0
        events.append(_Input(type=_INPUT_KEYBOARD, union=_InputUnion(ki=_KeybdInput(wVk=vk, dwFlags=flags))))
    _send_inputs(events)


def _release_vks(vks: list[int]) -> None:
    if not vks:
        return
    events: list[_Input] = []
    for vk in reversed(vks):
        flags = _KEYEVENTF_KEYUP | (_KEYEVENTF_EXTENDEDKEY if vk in _EXTENDED_VKS else 0)
        events.append(_Input(type=_INPUT_KEYBOARD, union=_InputUnion(ki=_KeybdInput(wVk=vk, dwFlags=flags))))
    _send_inputs(events)


def map_normalized_to_virtual_xy(
    monitors: list[dict[str, Any]],
    monitor_selector: str | int,
    x_norm: float,
    y_norm: float,
) -> tuple[int, int, str]:
    """Maps normalized (0..1000, 0..1000) coordinates on a chosen monitor into true Win32 virtual-desktop pixels."""
    phys = _describe_monitors(monitors)
    sel = str(monitor_selector or "primary").strip().lower()
    chosen = phys[0]
    if sel == "primary":
        chosen = next((m for m in phys if m["is_primary_resolved"]), phys[0])
    elif sel == "secondary":
        chosen = next((m for m in phys if not m["is_primary_resolved"]), phys[0])
    elif sel in ("left", "right", "center"):
        chosen = next((m for m in phys if m["position_tag"] == sel), phys[0])
    elif sel.isdigit():
        idx = int(sel)
        if 1 <= idx <= len(phys):
            chosen = phys[idx - 1]

    nx = max(0.0, min(1000.0, float(x_norm))) / 1000.0
    ny = max(0.0, min(1000.0, float(y_norm))) / 1000.0
    vx = int(round(int(chosen["left"]) + int(chosen["width"]) * nx))
    vy = int(round(int(chosen["top"]) + int(chosen["height"]) * ny))
    return vx, vy, str(chosen["label"])


def resolve_target_xy_sync(x: float, y: float, monitor: str | None = None) -> tuple[int, int, str]:
    """
    If 'monitor' is specified ('left', 'right', 'primary', '1', '2'), treats (x, y) in [0..1000]
    as normalized screen coordinates on that monitor. Otherwise uses direct virtual-desktop pixels.
    """
    if monitor and str(monitor).strip():
        import mss

        mss_cls = getattr(mss, "MSS", mss.mss)
        with mss_cls() as sct:
            return map_normalized_to_virtual_xy(sct.monitors, monitor, x, y)
    return int(round(x)), int(round(y)), "virtual desktop"


def mouse_move_sync(x: float, y: float, monitor: str | None = None) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Mouse control is only supported on Windows."
    vx, vy, desc = resolve_target_xy_sync(x, y, monitor)
    _move_cursor_smooth(vx, vy)
    return True, f"Moved mouse cursor to ({vx}, {vy}) on {desc}."


def mouse_click_sync(
    x: float,
    y: float,
    button: str = "left",
    clicks: int = 1,
    monitor: str | None = None,
    hold_ms: int = 0,
    modifiers: str | list[str] | tuple[str, ...] | None = None,
) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Mouse control is only supported on Windows."
    if is_abort_requested():
        return False, "Cancelled by user."
    vx, vy, desc = resolve_target_xy_sync(x, y, monitor)
    _move_cursor_smooth(vx, vy)
    if is_abort_requested():
        return False, "Cancelled by user before click."

    n_clicks = max(0, min(3, int(clicks)))
    hold = max(0, min(5000, int(hold_ms or 0)))
    mod_vks = _parse_modifiers(modifiers)

    if n_clicks == 0 and hold == 0:
        return True, f"Hovered mouse at ({vx}, {vy}) on {desc}."

    down_f, up_f, mdata = _mouse_button_flags(button)
    pressed_mods: list[int] = []
    button_down = False
    actual_clicks = max(1, n_clicks) if hold > 0 else n_clicks

    try:
        if mod_vks:
            _press_vks(mod_vks)
            pressed_mods = list(mod_vks)
            time.sleep(0.02)

        for c in range(actual_clicks):
            if is_abort_requested():
                return False, "Cancelled by user."
            if hold > 0:
                _send_inputs(
                    [_Input(type=_INPUT_MOUSE, union=_InputUnion(mi=_MouseInput(mouseData=mdata, dwFlags=down_f)))]
                )
                button_down = True
                _sleep_abortable(hold / 1000.0)
                _send_inputs(
                    [_Input(type=_INPUT_MOUSE, union=_InputUnion(mi=_MouseInput(mouseData=mdata, dwFlags=up_f)))]
                )
                button_down = False
            else:
                _send_inputs(
                    [
                        _Input(type=_INPUT_MOUSE, union=_InputUnion(mi=_MouseInput(mouseData=mdata, dwFlags=down_f))),
                        _Input(type=_INPUT_MOUSE, union=_InputUnion(mi=_MouseInput(mouseData=mdata, dwFlags=up_f))),
                    ]
                )
            if c < actual_clicks - 1:
                time.sleep(0.06)
    finally:
        if button_down:
            _send_inputs([_Input(type=_INPUT_MOUSE, union=_InputUnion(mi=_MouseInput(mouseData=mdata, dwFlags=up_f)))])
        if pressed_mods:
            _release_vks(pressed_mods)

    if is_abort_requested():
        return False, "Cancelled by user."

    btn_low = (button or "left").strip().lower()
    mod_note = f" with modifiers ({modifiers})" if pressed_mods and modifiers else ""
    if hold > 0:
        kind = f"Held {btn_low} button for {hold}ms"
    elif n_clicks == 3:
        kind = "Triple-clicked"
    elif n_clicks == 2:
        kind = "Double-clicked"
    elif btn_low != "left":
        kind = f"{btn_low.capitalize()}-clicked"
    else:
        kind = "Clicked"
    time.sleep(0.05)
    return True, f"{kind} at ({vx}, {vy}) on {desc}{mod_note}."


def mouse_drag_sync(
    start_x: float,
    start_y: float,
    end_x: float,
    end_y: float,
    button: str = "left",
    monitor: str | None = None,
    end_monitor: str | None = None,
    duration_ms: int = 320,
    hold_before_drag_ms: int = 0,
    modifiers: str | list[str] | tuple[str, ...] | None = None,
    waypoints: list[tuple[float, float]] | list[list[float]] | None = None,
) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Mouse drag is only supported on Windows."
    if is_abort_requested():
        return False, "Cancelled by user."

    sx, sy, start_desc = resolve_target_xy_sync(start_x, start_y, monitor)
    eff_end_mon = end_monitor if (end_monitor is not None and str(end_monitor).strip()) else monitor
    ex, ey, end_desc = resolve_target_xy_sync(end_x, end_y, eff_end_mon)

    path: list[tuple[int, int]] = [(sx, sy)]
    if waypoints:
        for pt in waypoints:
            if isinstance(pt, (list, tuple)) and len(pt) >= 2:
                wx, wy, _ = resolve_target_xy_sync(float(pt[0]), float(pt[1]), monitor)
                path.append((wx, wy))
    path.append((ex, ey))

    dur_sec = max(60, min(5000, int(duration_ms or 320))) / 1000.0
    hold_sec = max(0, min(3000, int(hold_before_drag_ms or 0))) / 1000.0
    down_f, up_f, mdata = _mouse_button_flags(button)
    mod_vks = _parse_modifiers(modifiers)

    _move_cursor_smooth(sx, sy, duration_sec=0.08, emit_move_input=False)
    if is_abort_requested():
        return False, "Cancelled by user before drag."

    pressed_mods: list[int] = []
    button_down = False
    try:
        if mod_vks:
            _press_vks(mod_vks)
            pressed_mods = list(mod_vks)
            time.sleep(0.02)

        _send_inputs([_Input(type=_INPUT_MOUSE, union=_InputUnion(mi=_MouseInput(mouseData=mdata, dwFlags=down_f)))])
        button_down = True
        _sleep_abortable(max(0.04, hold_sec))

        # Distribute total drag duration across segments proportionally by Euclidean length
        seg_lengths = [
            math.hypot(path[i + 1][0] - path[i][0], path[i + 1][1] - path[i][1]) for i in range(len(path) - 1)
        ]
        total_len = sum(seg_lengths)
        for i, seg_len in enumerate(seg_lengths):
            if is_abort_requested():
                break
            frac = (seg_len / total_len) if total_len > 1e-6 else (1.0 / len(seg_lengths))
            seg_dur = max(0.025, dur_sec * frac)
            nx, ny = path[i + 1]
            _move_cursor_smooth(nx, ny, duration_sec=seg_dur, emit_move_input=True)

        if not is_abort_requested():
            _sleep_abortable(0.04)
    finally:
        if button_down:
            _send_inputs([_Input(type=_INPUT_MOUSE, union=_InputUnion(mi=_MouseInput(mouseData=mdata, dwFlags=up_f)))])
        if pressed_mods:
            _release_vks(pressed_mods)

    if is_abort_requested():
        return False, "Drag cancelled by user (mouse button and modifiers released)."

    wp_note = f" via {len(path) - 2} waypoint(s)" if len(path) > 2 else ""
    if start_desc == end_desc:
        return True, f"Dragged {button} mouse from ({sx}, {sy}) to ({ex}, {ey}){wp_note} on {start_desc}."
    return True, f"Dragged {button} mouse from ({sx}, {sy}) on {start_desc} to ({ex}, {ey}) on {end_desc}{wp_note}."


# --- Native Win32 Multi-Touch Injection & Universal Pinch/Rotate/Swipe Geometry ---


def compute_pinch_points(
    cx: int,
    cy: int,
    span_px: int,
    direction: str,
    angle_deg: float = 45.0,
    steps: int = 16,
) -> list[list[tuple[int, int]]]:
    """
    Pure-math 2-finger pinch track generator centered at (cx, cy).
    direction='out' spreads fingers apart (zoom in); direction='in' brings fingers together (zoom out).
    Returns [finger0_track, finger1_track], each a list of (x, y) tuples.
    """
    n_steps = max(2, int(steps))
    span = max(40, int(span_px))
    rad = math.radians(float(angle_deg))
    ux, uy = math.cos(rad), math.sin(rad)

    r_near = max(24.0, span * 0.20)
    r_far = r_near + max(30.0, span * 0.50)
    d = (direction or "out").strip().lower()
    if d in ("in", "zoom_out", "contract", "shrink"):
        r_start, r_end = r_far, r_near
    else:
        r_start, r_end = r_near, r_far

    f0: list[tuple[int, int]] = []
    f1: list[tuple[int, int]] = []
    for i in range(n_steps + 1):
        t = i / n_steps
        ease = t * t * (3.0 - 2.0 * t)
        r = r_start + (r_end - r_start) * ease
        f0.append((int(round(cx - ux * r)), int(round(cy - uy * r))))
        f1.append((int(round(cx + ux * r)), int(round(cy + uy * r))))
    return [f0, f1]


def compute_rotate_arc_points(
    cx: int,
    cy: int,
    radius_px: int,
    degrees: float,
    steps: int = 20,
) -> list[list[tuple[int, int]]]:
    """
    Pure-math 2-finger circular rotation arc generator centered at (cx, cy).
    Positive degrees rotate clockwise on screen (Y-down), negative degrees counter-clockwise.
    Returns [finger0_track, finger1_track].
    """
    n_steps = max(2, int(steps))
    r = max(24.0, float(radius_px))
    total_rad = math.radians(float(degrees))
    f0: list[tuple[int, int]] = []
    f1: list[tuple[int, int]] = []
    for i in range(n_steps + 1):
        t = i / n_steps
        ease = t * t * (3.0 - 2.0 * t)
        a0 = total_rad * ease
        a1 = a0 + math.pi
        f0.append((int(round(cx + r * math.cos(a0))), int(round(cy + r * math.sin(a0)))))
        f1.append((int(round(cx + r * math.cos(a1))), int(round(cy + r * math.sin(a1)))))
    return [f0, f1]


def compute_multi_finger_tracks(
    cx: int,
    cy: int,
    direction: str,
    distance_px: int,
    fingers: int = 2,
    spacing_px: int = 48,
    steps: int = 16,
) -> list[list[tuple[int, int]]]:
    """
    Pure-math N-finger parallel swipe track generator centered at (cx, cy).
    Fingers are arranged perpendicular to the swipe direction at `spacing_px` intervals.
    """
    n_fingers = max(1, min(10, int(fingers)))
    n_steps = max(2, int(steps))
    dist = max(10.0, float(distance_px))
    spacing = max(16.0, float(spacing_px))
    d = (direction or "up").strip().lower()
    if d == "up":
        dx, dy, px, py = 0.0, -1.0, 1.0, 0.0
    elif d == "down":
        dx, dy, px, py = 0.0, 1.0, 1.0, 0.0
    elif d == "left":
        dx, dy, px, py = -1.0, 0.0, 0.0, 1.0
    else:  # right
        dx, dy, px, py = 1.0, 0.0, 0.0, 1.0

    tracks: list[list[tuple[int, int]]] = []
    for k in range(n_fingers):
        perp = (k - (n_fingers - 1) / 2.0) * spacing
        track: list[tuple[int, int]] = []
        for i in range(n_steps + 1):
            t = i / n_steps
            ease = t * t * (3.0 - 2.0 * t)
            along = -dist / 2.0 + dist * ease
            fx = int(round(cx + dx * along + px * perp))
            fy = int(round(cy + dy * along + py * perp))
            track.append((fx, fy))
        tracks.append(track)
    return tracks


def _ensure_touch_injection() -> bool:
    global _touch_initialized
    if sys.platform != "win32":
        return False
    with _touch_lock:
        if _touch_initialized:
            return True
        try:
            user32 = ctypes.windll.user32
            user32.InitializeTouchInjection.argtypes = [ctypes.wintypes.UINT, ctypes.wintypes.DWORD]
            user32.InitializeTouchInjection.restype = ctypes.wintypes.BOOL
            user32.InjectTouchInput.argtypes = [ctypes.wintypes.UINT, ctypes.POINTER(_PointerTouchInfo)]
            user32.InjectTouchInput.restype = ctypes.wintypes.BOOL
            ok = bool(user32.InitializeTouchInjection(10, _TOUCH_FEEDBACK_DEFAULT))
            if ok:
                _touch_initialized = True
            return ok
        except Exception:
            return False


def _build_touch_contacts(points: list[tuple[int, int]], flags: int) -> Any:
    n = len(points)
    arr = (_PointerTouchInfo * n)()
    for idx, (px, py) in enumerate(points):
        info = arr[idx]
        info.pointerInfo.pointerType = _PT_TOUCH
        info.pointerInfo.pointerId = idx + 1
        info.pointerInfo.pointerFlags = flags
        info.pointerInfo.ptPixelLocation.x = int(px)
        info.pointerInfo.ptPixelLocation.y = int(py)
        info.touchFlags = _TOUCH_FLAG_NONE
        info.touchMask = _TOUCH_MASK_CONTACTAREA | _TOUCH_MASK_ORIENTATION | _TOUCH_MASK_PRESSURE
        info.rcContact.left = int(px) - 4
        info.rcContact.top = int(py) - 4
        info.rcContact.right = int(px) + 4
        info.rcContact.bottom = int(py) + 4
        info.orientation = 90
        info.pressure = 512
    return arr


def _inject_multi_touch_tracks_sync(
    finger_tracks: list[list[tuple[int, int]]],
    duration_ms: int = 360,
) -> tuple[bool, str]:
    """
    Injects authentic Win32 multi-touch frames:
      DOWN | INRANGE | INCONTACT -> smooth UPDATE | INRANGE | INCONTACT -> UP (strictly NO INRANGE/INCONTACT on UP).
    Always sends UP cleanup in finally so contacts never stick.
    """
    if sys.platform != "win32":
        return False, "Multi-touch injection is only supported on Windows."
    if not finger_tracks or any(len(t) < 2 for t in finger_tracks):
        return False, "Invalid touch tracks (need >= 1 finger with >= 2 frames)."
    if is_abort_requested():
        return False, "Touch gesture cancelled by user."
    if not _ensure_touch_injection():
        return False, "Win32 InitializeTouchInjection failed."

    user32 = ctypes.windll.user32
    n_fingers = len(finger_tracks)
    n_frames = min(len(t) for t in finger_tracks)
    step_sleep = max(0.008, (max(80, min(4000, int(duration_ms or 360))) / 1000.0) / max(1, n_frames - 1))

    contacts_down = False
    last_pts = [track[0] for track in finger_tracks]
    try:
        down_arr = _build_touch_contacts(
            last_pts,
            _POINTER_FLAG_DOWN | _POINTER_FLAG_INRANGE | _POINTER_FLAG_INCONTACT,
        )
        if not user32.InjectTouchInput(n_fingers, down_arr):
            return False, "Win32 InjectTouchInput failed on touch DOWN."
        contacts_down = True

        for frame_idx in range(1, n_frames):
            if is_abort_requested():
                break
            _sleep_abortable(step_sleep)
            if is_abort_requested():
                break
            pts = [track[frame_idx] for track in finger_tracks]
            last_pts = pts
            upd_arr = _build_touch_contacts(
                pts,
                _POINTER_FLAG_UPDATE | _POINTER_FLAG_INRANGE | _POINTER_FLAG_INCONTACT,
            )
            if not user32.InjectTouchInput(n_fingers, upd_arr):
                return False, f"Win32 InjectTouchInput failed on touch UPDATE frame {frame_idx}."

        if not is_abort_requested():
            _sleep_abortable(0.015)
        up_arr = _build_touch_contacts(last_pts, _POINTER_FLAG_UP)
        user32.InjectTouchInput(n_fingers, up_arr)
        contacts_down = False
    finally:
        if contacts_down:
            try:
                up_arr = _build_touch_contacts(last_pts, _POINTER_FLAG_UP)
                user32.InjectTouchInput(n_fingers, up_arr)
            except Exception:
                pass

    if is_abort_requested():
        return False, "Touch gesture cancelled by user."
    return True, f"Injected {n_fingers}-finger multi-touch gesture ({n_frames} frames)."


def _resolve_zoom_amount(amount: str | int | float | None) -> tuple[int, int]:
    """Maps amount ('small'/'medium'/'large' or numeric) to (wheel_notches, touch_span_px)."""
    if amount is None:
        return (4, 240)
    if isinstance(amount, (int, float)):
        notches = max(1, min(20, int(round(amount))))
        return (notches, max(80, min(500, notches * 55)))
    s = str(amount).strip().lower()
    if s in ("small", "s", "tiny", "little"):
        return (2, 140)
    if s in ("large", "l", "big", "strong"):
        return (8, 380)
    if s in ("medium", "m", "normal", "default", ""):
        return (4, 240)
    try:
        notches = max(1, min(20, int(round(float(s)))))
        return (notches, max(80, min(500, notches * 55)))
    except Exception:
        return (4, 240)


def pinch_zoom_sync(
    direction: str = "out",
    amount: str | int = "medium",
    x: float | None = None,
    y: float | None = None,
    monitor: str | None = None,
    method: str = "auto",
    angle_deg: float = 45.0,
    duration_ms: int = 380,
) -> tuple[bool, str]:
    """
    Universal zoom/pinch on Windows 11:
      - direction='out' -> zoom IN (spread fingers / Ctrl+Wheel Up)
      - direction='in'  -> zoom OUT (pinch fingers together / Ctrl+Wheel Down)
      - method='auto'|'ctrl_wheel': hovers target/center, holds Ctrl, sends smooth vertical wheel notches, releases Ctrl in finally.
      - method='touch': injects native Win32 2-finger pinch (with automatic Ctrl+Wheel fallback if touch injection fails).
    """
    if sys.platform != "win32":
        return False, "Pinch/zoom is only supported on Windows."
    if is_abort_requested():
        return False, "Cancelled by user."

    d_low = (direction or "out").strip().lower()
    zoom_in = d_low not in ("in", "zoom_out", "contract", "shrink")
    canon_dir = "out" if zoom_in else "in"
    notches, span_px = _resolve_zoom_amount(amount)

    has_explicit_target = (x is not None and y is not None) or bool(monitor and str(monitor).strip())
    if x is not None and y is not None:
        vx, vy, desc = resolve_target_xy_sync(x, y, monitor)
    elif monitor and str(monitor).strip():
        vx, vy, desc = resolve_target_xy_sync(500.0, 500.0, monitor)
    else:
        vx, vy = _get_cursor_pos()
        desc = "cursor position"

    meth = (method or "auto").strip().lower()
    if meth == "touch":
        tracks = compute_pinch_points(vx, vy, span_px, canon_dir, angle_deg=angle_deg)
        t_ok, t_msg = _inject_multi_touch_tracks_sync(tracks, duration_ms=duration_ms)
        if t_ok:
            return True, f"Pinched {canon_dir} ({'zoomed in' if zoom_in else 'zoomed out'}) via native multi-touch at ({vx}, {vy}) on {desc}."
        if is_abort_requested():
            return False, t_msg
        # Automatic fallback to Ctrl+Wheel if native touch injection is unavailable

    if has_explicit_target:
        _move_cursor_smooth(vx, vy, duration_sec=0.06)
        if is_abort_requested():
            return False, "Cancelled by user."

    ctrl_vk = _VK_MAP["ctrl"]
    delta_step = 120 if zoom_in else -120
    pressed_ctrl = False
    try:
        _press_vks([ctrl_vk])
        pressed_ctrl = True
        time.sleep(0.02)
        for i in range(notches):
            if is_abort_requested():
                return False, "Cancelled by user."
            _send_inputs(
                [
                    _Input(
                        type=_INPUT_MOUSE,
                        union=_InputUnion(
                            mi=_MouseInput(
                                mouseData=ctypes.c_uint32(delta_step).value,
                                dwFlags=_MOUSEEVENTF_WHEEL,
                            )
                        ),
                    )
                ]
            )
            if i < notches - 1:
                _sleep_abortable(0.03)
    finally:
        if pressed_ctrl:
            _release_vks([ctrl_vk])

    action_txt = "Zoomed in (pinch_out)" if zoom_in else "Zoomed out (pinch_in)"
    return True, f"{action_txt} ({notches} notches via Ctrl+Wheel) at ({vx}, {vy}) on {desc}."


def _desktop_gesture_hotkey(direction: str) -> str | None:
    d = (direction or "").strip().lower()
    if d == "up":
        return "win+tab"
    if d == "down":
        return "win+d"
    if d == "left":
        return "win+ctrl+left"
    if d == "right":
        return "win+ctrl+right"
    return None


# --- Deep Windows UI Automation Tree ---


def _is_jarvis_own_window(title: str) -> bool:
    low = (title or "").strip().lower()
    return low in ("j.a.r.v.i.s.", "j.a.r.v.i.s", "jarvis") or low.startswith("j.a.r.v.i.s.")


def read_ui_tree_sync(max_nodes: int = 130, text_filter: str = "", window_title: str = "") -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Windows UI Automation is only available on Windows."
    import comtypes
    import uiautomation as auto

    comtypes.CoInitialize()
    try:
        win = None
        w_filter = window_title.strip().lower()
        if w_filter:
            root = auto.GetRootControl()
            for top in root.GetChildren():
                nm = (top.Name or "").strip()
                if nm and w_filter in nm.lower() and not _is_jarvis_own_window(nm):
                    win = top
                    break
        if win is None:
            fg = auto.GetForegroundControl()
            fg_name = (fg.Name or "").strip() if fg is not None else ""
            if fg is not None and not _is_jarvis_own_window(fg_name):
                win = fg
            else:
                # Skip J.A.R.V.I.S.'s own HUD window and pick the topmost real desktop app window
                root = auto.GetRootControl()
                for top in root.GetChildren():
                    nm = (top.Name or "").strip()
                    if not nm or _is_jarvis_own_window(nm) or nm in ("Program Manager", "Taskbar", "Windows Input Experience"):
                        continue
                    try:
                        r = top.BoundingRectangle
                        if r is not None and r.width() > 120 and r.height() > 100:
                            win = top
                            break
                    except Exception:
                        continue
                if win is None:
                    win = fg
        if win is None:
            return False, "No active foreground window found."
        win_title = (win.Name or "").strip()
        if is_window_privacy_protected(win_title):
            return False, f"UI tree inspection blocked by Privacy Shield on sensitive window '{win_title}'."

        flt = text_filter.strip().lower()
        lines = [f"FOREGROUND WINDOW: {win_title}"]
        elements: dict[int, dict[str, Any]] = {}
        idx = 1

        # Deep BFS (depth 22, up to 2500 nodes) so Chromium/Edge/YouTube/Discord/Electron web DOMs are visible!
        queue: list[tuple[Any, int]] = [(win, 0)]
        visited = 0
        seen_coords: set[tuple[int, int, str]] = set()
        while queue and len(elements) < max_nodes and visited < 2500:
            ctrl, depth = queue.pop(0)
            visited += 1
            try:
                ctype = ctrl.ControlTypeName or ""
                name = (ctrl.Name or "").strip()
                is_pwd = bool(getattr(ctrl, "IsPassword", False))
                rect = ctrl.BoundingRectangle
                has_rect = rect is not None and rect.width() > 3 and rect.height() > 3

                interesting = ctype in (
                    "ButtonControl",
                    "EditControl",
                    "HyperlinkControl",
                    "ListItemControl",
                    "MenuItemControl",
                    "TabItemControl",
                    "CheckBoxControl",
                    "RadioButtonControl",
                    "ComboBoxControl",
                    "TextControl",
                    "ImageControl",
                    "SliderControl",
                )
                if interesting and has_rect and (name or ctype == "EditControl"):
                    label = "[PASSWORD FIELD REDACTED]" if is_pwd else (name[:100] or ctype)
                    if flt and flt not in label.lower() and flt not in ctype.lower():
                        pass
                    else:
                        cx = int((rect.left + rect.right) // 2)
                        cy = int((rect.top + rect.bottom) // 2)
                        dedup_key = (cx // 6, cy // 6, label[:28])
                        if dedup_key not in seen_coords:
                            seen_coords.add(dedup_key)
                            short_type = ctype.replace("Control", "")
                            elements[idx] = {
                                "name": label,
                                "type": short_type,
                                "cx": cx,
                                "cy": cy,
                                "is_password": is_pwd,
                            }
                            lines.append(f"[{idx}] {short_type}: \"{label}\" @({cx},{cy})")
                            idx += 1

                if depth < 22:
                    for child in ctrl.GetChildren():
                        queue.append((child, depth + 1))
            except Exception:
                continue

        with _ui_lock:
            _last_elements.clear()
            _last_elements.update(elements)

        if len(elements) == 0:
            lines.append("(No matching UIA nodes found — try pc_locate_and_click for visual clicking.)")
        return True, "\n".join(lines)
    except Exception as exc:
        return False, f"UI tree read error: {exc}"
    finally:
        comtypes.CoUninitialize()


def click_element_sync(index: int | None, text: str | None, double_click: bool = False) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Windows UI Pilot only runs on Windows."

    target: dict[str, Any] | None = None
    with _ui_lock:
        if index is not None and index in _last_elements:
            target = dict(_last_elements[index])
        elif text:
            q = text.strip().lower()
            for item in _last_elements.values():
                if q in item["name"].lower():
                    target = dict(item)
                    break

    if target is None:
        return False, "Element not found in latest UI tree. Call pc_read_ui_tree first or use pc_locate_and_click."
    if target.get("is_password"):
        return False, "Blocked interaction with password field for security."

    cx, cy = int(target["cx"]), int(target["cy"])
    ok, _ = mouse_click_sync(cx, cy, button="left", clicks=2 if double_click else 1)
    if not ok:
        return False, "Click failed."
    return True, f"Clicked [{target['type']}] \"{target['name']}\" at ({cx}, {cy})."


def type_text_sync(text: str, press_enter: bool = False, clear_first: bool = False) -> tuple[bool, str]:
    """Types full Unicode text (EN + German äöüß€ + URLs + symbols) via Win32 SendInput KEYEVENTF_UNICODE."""
    if sys.platform != "win32":
        return False, "Only supported on Windows."

    if clear_first:
        press_hotkey_sync("ctrl+a")
        time.sleep(0.04)
        _send_inputs(
            [
                _Input(type=_INPUT_KEYBOARD, union=_InputUnion(ki=_KeybdInput(wVk=0x08))),
                _Input(type=_INPUT_KEYBOARD, union=_InputUnion(ki=_KeybdInput(wVk=0x08, dwFlags=_KEYEVENTF_KEYUP))),
            ]
        )
        time.sleep(0.03)

    events: list[_Input] = []
    utf16 = text.encode("utf-16-le")
    for i in range(0, len(utf16), 2):
        code_unit = int.from_bytes(utf16[i : i + 2], "little")
        if code_unit == 0x000A:  # newline -> Enter
            events.append(_Input(type=_INPUT_KEYBOARD, union=_InputUnion(ki=_KeybdInput(wVk=0x0D))))
            events.append(_Input(type=_INPUT_KEYBOARD, union=_InputUnion(ki=_KeybdInput(wVk=0x0D, dwFlags=_KEYEVENTF_KEYUP))))
        else:
            events.append(_Input(type=_INPUT_KEYBOARD, union=_InputUnion(ki=_KeybdInput(wScan=code_unit, dwFlags=_KEYEVENTF_UNICODE))))
            events.append(
                _Input(
                    type=_INPUT_KEYBOARD,
                    union=_InputUnion(ki=_KeybdInput(wScan=code_unit, dwFlags=_KEYEVENTF_UNICODE | _KEYEVENTF_KEYUP)),
                )
            )
    if press_enter:
        events.append(_Input(type=_INPUT_KEYBOARD, union=_InputUnion(ki=_KeybdInput(wVk=0x0D))))
        events.append(_Input(type=_INPUT_KEYBOARD, union=_InputUnion(ki=_KeybdInput(wVk=0x0D, dwFlags=_KEYEVENTF_KEYUP))))

    _send_inputs(events)
    return True, f"Typed {len(text)} characters" + (" and pressed Enter." if press_enter else ".")


def key_hold_sync(keys: str, hold_ms: int = 500, repeat: int = 1) -> tuple[bool, str]:
    """Holds a key or key combination down for `hold_ms` milliseconds (optionally repeated) and always releases cleanly."""
    if sys.platform != "win32":
        return False, "Only supported on Windows."
    if is_abort_requested():
        return False, "Cancelled by user."

    vks, err = _parse_key_combo(keys)
    if vks is None:
        return False, err

    hold = max(0, min(10000, int(hold_ms or 0)))
    reps = max(1, min(20, int(repeat or 1)))
    for idx in range(reps):
        if is_abort_requested():
            return False, "Cancelled by user."
        pressed = False
        try:
            _press_vks(vks)
            pressed = True
            if hold > 0:
                _sleep_abortable(hold / 1000.0)
        finally:
            if pressed:
                _release_vks(vks)
        if idx < reps - 1 and not is_abort_requested():
            _sleep_abortable(0.05)

    if is_abort_requested():
        return False, f"Cancelled key hold '{keys}' (all keys released)."
    if hold > 0 and reps > 1:
        return True, f"Held '{keys}' for {hold}ms ({reps}x)."
    if hold > 0:
        return True, f"Held '{keys}' for {hold}ms."
    if reps > 1:
        return True, f"Pressed hotkey '{keys}' ({reps}x)."
    return True, f"Pressed hotkey '{keys}'."


def press_hotkey_sync(keys: str, hold_ms: int = 0, repeat: int = 1) -> tuple[bool, str]:
    """Sends keyboard shortcuts directly via Win32 SendInput VK codes (layout-independent on EN/DE QWERTZ, zero COM)."""
    if sys.platform != "win32":
        return False, "Only supported on Windows."

    hold = max(0, min(10000, int(hold_ms or 0)))
    reps = max(1, min(20, int(repeat or 1)))
    if hold > 0 or reps > 1:
        return key_hold_sync(keys, hold_ms=hold, repeat=reps)

    vks, err = _parse_key_combo(keys)
    if vks is None:
        return False, err

    events: list[_Input] = []
    for vk in vks:
        flags = _KEYEVENTF_EXTENDEDKEY if vk in _EXTENDED_VKS else 0
        events.append(_Input(type=_INPUT_KEYBOARD, union=_InputUnion(ki=_KeybdInput(wVk=vk, dwFlags=flags))))
    for vk in reversed(vks):
        flags = _KEYEVENTF_KEYUP | (_KEYEVENTF_EXTENDEDKEY if vk in _EXTENDED_VKS else 0)
        events.append(_Input(type=_INPUT_KEYBOARD, union=_InputUnion(ki=_KeybdInput(wVk=vk, dwFlags=flags))))

    _send_inputs(events)
    time.sleep(0.04)
    return True, f"Pressed hotkey '{keys}'."


def scroll_sync(direction: str, amount: int = 5, x: float | None = None, y: float | None = None, monitor: str | None = None) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Only supported on Windows."
    if x is not None and y is not None:
        vx, vy, _ = resolve_target_xy_sync(x, y, monitor)
        _move_cursor_smooth(vx, vy, duration_sec=0.06)
    elif monitor and str(monitor).strip():
        vx, vy, _ = resolve_target_xy_sync(500.0, 500.0, monitor)
        _move_cursor_smooth(vx, vy, duration_sec=0.06)
    notches = max(1, min(25, int(amount)))
    d = direction.strip().lower()
    if d in ("left", "right"):
        delta = -120 * notches if d == "left" else 120 * notches
        flag = _MOUSEEVENTF_HWHEEL
    else:
        delta = 120 * notches if d == "up" else -120 * notches
        flag = _MOUSEEVENTF_WHEEL
    _send_inputs(
        [
            _Input(
                type=_INPUT_MOUSE,
                union=_InputUnion(mi=_MouseInput(mouseData=ctypes.c_uint32(delta).value, dwFlags=flag)),
            )
        ]
    )
    return True, f"Scrolled {d} ({notches} notches)."


# --- Tool Classes ---


class PcReadUiTreeTool(JarvisTool):
    spec = ToolSpec(
        name="pc_read_ui_tree",
        description=(
            "Inspects the active Windows application's buttons, web links, inputs, tabs, and controls via deep UI Automation "
            "(automatically skips J.A.R.V.I.S.'s own HUD window; works inside Chrome/Edge/YouTube/Discord/Electron). "
            "Optional 'filter' narrows elements and 'window_title' targets a specific app window."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("filter", "string", "Optional keyword to filter matching UI elements (e.g. 'play', 'search')."),
            ToolParam("window_title", "string", "Optional window title substring to inspect instead of the active window (e.g. 'Chrome', 'Spotify')."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        flt = str(args.get("filter") or "")
        win_t = str(args.get("window_title") or "")
        ok, out = await asyncio.to_thread(read_ui_tree_sync, 130, flt, win_t)
        return ToolResult(success=ok, output=out)


class PcClickElementTool(JarvisTool):
    spec = ToolSpec(
        name="pc_click_element",
        description="Clicks an element returned by pc_read_ui_tree by its numeric index or matching label text.",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("index", "integer", "Element index from pc_read_ui_tree."),
            ToolParam("text", "string", "Label substring to click if index is omitted."),
            ToolParam("double_click", "boolean", "Set true for double-click."),
        ],
    )

    def requires_confirmation(self, args: dict[str, Any], safety_mode: str = "AUTONOMOUS") -> tuple[bool, str]:
        label = str(args.get("text") or "").lower()
        idx = args.get("index")
        if idx is not None:
            with _ui_lock:
                el = _last_elements.get(int(idx))
                if el:
                    label = str(el.get("name") or "").lower()
        if any(kw in label for kw in _RISKY_CLICK_KEYWORDS):
            return True, f"click sensitive button '{label}'"
        return super().requires_confirmation(args, safety_mode)

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        idx = int(args["index"]) if args.get("index") is not None else None
        text = str(args.get("text") or "").strip() or None
        dbl = bool(args.get("double_click", False))
        ok, out = await asyncio.to_thread(click_element_sync, idx, text, dbl)
        return ToolResult(success=ok, output=out)


class PcLocateAndClickTool(JarvisTool):
    spec = ToolSpec(
        name="pc_locate_and_click",
        description=(
            "Visually locates ANY button, search bar, video thumbnail, icon, tab, link, or input box across your monitor(s) "
            "using Gemini 4 Vision bounding-box grounding, smoothly moves the mouse cursor there, and hovers (clicks=0), "
            "clicks/double-clicks/triple-clicks (clicks=1..3), holds (hold_ms), modifier-clicks (ctrl/shift/alt), or clicks back/forward (x1/x2), "
            "and can optionally type text and press Enter in one atomic step! Works across ALL screens and inside browsers, YouTube, Discord, games, and apps."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "target",
                "string",
                "Clear description of what to click or hover (e.g. 'the Google search bar', 'the first video thumbnail on YouTube', 'Chrome address bar', 'Discord mute icon').",
                required=True,
            ),
            ToolParam(
                "monitor",
                "string",
                "Which monitor to look on: 'all' (default — searches every screen), 'left', 'right', 'primary', 'secondary', or '1'/'2'.",
            ),
            ToolParam(
                "button",
                "string",
                "Mouse button: 'left' (default), 'right', 'middle', 'x1' (back), or 'x2' (forward).",
                enum=["left", "right", "middle", "x1", "x2"],
            ),
            ToolParam("clicks", "integer", "Number of clicks: 0 (hover only), 1 (default), 2 (double-click), or 3 (triple-click)."),
            ToolParam("hold_ms", "integer", "Optional milliseconds to hold the mouse button down (0..5000, default 0)."),
            ToolParam("modifiers", "string", "Optional modifier keys held during the click (e.g. 'ctrl', 'shift', 'alt', 'ctrl+shift')."),
            ToolParam("type_text", "string", "Optional text to type immediately after clicking (great for search bars & inputs)."),
            ToolParam("press_enter", "boolean", "If true and type_text is provided, presses Enter right after typing."),
            ToolParam("clear_first", "boolean", "If true and type_text is provided, clears existing input text (Ctrl+A, Backspace) before typing."),
        ],
    )

    def requires_confirmation(self, args: dict[str, Any], safety_mode: str = "AUTONOMOUS") -> tuple[bool, str]:
        target = str(args.get("target") or "").lower()
        if any(kw in target for kw in _RISKY_CLICK_KEYWORDS):
            return True, f"visually click sensitive target '{target}'"
        return super().requires_confirmation(args, safety_mode)

    @staticmethod
    def parse_visual_location(raw: str) -> dict[str, Any] | None:
        match = re.search(r"\{.*\}", raw or "", re.DOTALL)
        if not match:
            return None
        try:
            loc = json.loads(match.group(0))
            if not isinstance(loc, dict):
                return None
        except Exception:
            return None
        # Prefer Gemini's native [ymin, xmin, ymax, xmax] (0..1000) bounding box for razor-sharp center precision
        box = loc.get("box_2d")
        if isinstance(box, list) and len(box) == 4:
            try:
                ymin, xmin, ymax, xmax = [float(v) for v in box]
                loc["x_norm"] = max(0.0, min(1000.0, (xmin + xmax) / 2.0))
                loc["y_norm"] = max(0.0, min(1000.0, (ymin + ymax) / 2.0))
            except Exception:
                pass
        return loc

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        target = str(args.get("target") or "").strip()
        if not target:
            return ToolResult.fail("Missing 'target' description to locate and click.")
        monitor = str(args.get("monitor") or "all").strip() or "all"
        button = str(args.get("button") or "left").strip().lower()
        clicks = int(args["clicks"]) if args.get("clicks") is not None else 1
        hold_ms = int(args["hold_ms"]) if args.get("hold_ms") is not None else 0
        modifiers = str(args.get("modifiers") or "").strip() or None
        text_to_type = str(args.get("type_text") or "")
        press_enter = bool(args.get("press_enter", False))
        clear_first = bool(args.get("clear_first", False))

        active_title = await asyncio.to_thread(get_foreground_window_title)
        if is_window_privacy_protected(active_title):
            return ToolResult.fail(f"Visual clicking blocked by Privacy Shield on sensitive window '{active_title}'.")

        await asyncio.to_thread(wait_post_navigation_settle)

        captures: list[tuple[str, bytes]] = []
        try:
            captures = await asyncio.to_thread(capture_monitors_jpeg_sync, monitor, 1600)
        except Exception:
            captures = []
        if not captures:
            await asyncio.sleep(0.6)
            try:
                captures = await asyncio.to_thread(capture_monitors_jpeg_sync, monitor, 1600)
            except Exception:
                captures = []

        if not captures:
            interactive = await asyncio.to_thread(is_desktop_interactive)
            if not interactive:
                return ToolResult.fail(
                    "Cannot capture display because the Windows desktop is locked or J.A.R.V.I.S. "
                    "was started in a non-interactive session. Unlock your PC or relaunch J.A.R.V.I.S. from the Start Menu."
                )
            # Automatic UI Automation fallback when display pixels cannot be grabbed
            await asyncio.to_thread(read_ui_tree_sync, 130, target, "")
            clk_ok, clk_msg = await asyncio.to_thread(click_element_sync, None, target, clicks >= 2)
            if not clk_ok:
                await asyncio.to_thread(read_ui_tree_sync, 130, "", "")
                clk_ok, clk_msg = await asyncio.to_thread(click_element_sync, None, target, clicks >= 2)
            if clk_ok:
                typed_note = ""
                if text_to_type and not is_abort_requested():
                    await asyncio.sleep(0.18)
                    t_ok, t_msg = await asyncio.to_thread(type_text_sync, text_to_type, press_enter, clear_first)
                    typed_note = f" {t_msg}" if t_ok else f" (Typing failed: {t_msg})"
                new_fg = await asyncio.to_thread(get_foreground_window_title)
                fg_note = f" Active window: '{new_fg}'." if new_fg else ""
                return ToolResult.ok(
                    f"{clk_msg} (via UI Automation fallback).{typed_note}{fg_note}",
                    data={"fallback": "uia"},
                )
            return ToolResult.fail(
                f"Could not capture desktop monitors and UI Automation fallback could not locate '{target}': {clk_msg}"
            )

        if not ctx.settings_store.current.gemini_api_key.strip():
            return ToolResult.fail("Gemini API key is required for visual screen clicking.")

        prompt = (
            f"Locate the exact UI element on the provided monitor screenshot(s): \"{target}\".\n"
            "Ignore any J.A.R.V.I.S. overlay/HUD window unless the user explicitly asks to click J.A.R.V.I.S.\n"
            "Return ONLY a single compact JSON object with NO markdown fences:\n"
            '{"found": true, "monitor_number": 1, "box_2d": [300, 420, 345, 580], "x_norm": 500, "y_norm": 322, "label": "short name", "is_sensitive": false}\n'
            "Rules:\n"
            "- monitor_number is the 1-based Monitor number shown in the [Monitor N ...] label above the image where the element appears.\n"
            "- box_2d is [ymin, xmin, ymax, xmax] normalized from 0 to 1000 on THAT monitor image (tight bounding box around the clickable element).\n"
            "- x_norm / y_norm are the exact center (0..1000) of box_2d.\n"
            "- Set is_sensitive=true if the target is a payment, purchase, money transfer, password, or permanent delete button.\n"
            '- If the element is not visible on any captured monitor, return {"found": false, "reason": "why"}.'
        )
        # Use a high-precision Gemini 4 vision model for coordinate grounding instead of Flash-Lite MINIMAL
        cur_model = (ctx.settings_store.current.gemini_model or "").lower()
        vision_client = (
            ctx.gemini_factory("gemini-4-hydrogen", "LOW")
            if "flash-lite" in cur_model
            else ctx.gemini_factory()
        )
        raw = await vision_client.analyze_images(
            images=captures,
            prompt=prompt,
            system_instruction="You are a pixel-accurate desktop UI bounding-box locator. Return strictly valid JSON only.",
        )

        loc = self.parse_visual_location(raw)
        if loc is None:
            return ToolResult.fail(f"Could not parse visual coordinates from Vision response: {raw[:160]}")

        if not loc.get("found"):
            return ToolResult.fail(f"Could not see '{target}' on screen ({loc.get('reason', 'not visible')}).")

        label = str(loc.get("label") or target)
        if loc.get("is_sensitive") or any(kw in label.lower() for kw in _RISKY_CLICK_KEYWORDS):
            return ToolResult.fail(
                f"Stopped before clicking '{label}' because it looks like a sensitive payment/delete/security action."
            )

        mon_num = str(loc.get("monitor_number") or (monitor if monitor != "all" else "1"))
        sel = mon_num if monitor.lower() in ("all", "0", "both", "") else monitor
        xn = float(loc.get("x_norm", 500))
        yn = float(loc.get("y_norm", 500))

        if is_abort_requested():
            return ToolResult.fail("Cancelled by user before clicking.")
        ok, msg = await asyncio.to_thread(mouse_click_sync, xn, yn, button, clicks, sel, hold_ms, modifiers)
        if not ok:
            return ToolResult(success=False, output=msg)

        typed_note = ""
        if text_to_type and not is_abort_requested():
            await asyncio.sleep(0.18)
            t_ok, t_msg = await asyncio.to_thread(type_text_sync, text_to_type, press_enter, clear_first)
            typed_note = f" {t_msg}" if t_ok else f" (Typing failed: {t_msg})"

        new_fg = await asyncio.to_thread(get_foreground_window_title)
        fg_note = f" Active window: '{new_fg}'." if new_fg else ""
        return ToolResult(success=True, output=f"{msg} Target: '{label}'.{typed_note}{fg_note}")


def _resolve_relative_drag_distance(distance: str | float | int | None) -> float:
    if distance is None:
        return 260.0
    if isinstance(distance, (int, float)):
        return max(10.0, min(1000.0, float(distance)))
    s = str(distance).strip().lower()
    if s in ("small", "s", "short"):
        return 120.0
    if s in ("large", "l", "long", "far"):
        return 450.0
    if s in ("medium", "m", "normal", "default", ""):
        return 260.0
    try:
        return max(10.0, min(1000.0, float(s)))
    except Exception:
        return 260.0


class PcLocateAndDragTool(JarvisTool):
    spec = ToolSpec(
        name="pc_locate_and_drag",
        description=(
            "Visually locates a drag start element (and optional drop destination — even across different monitors!) "
            "in ONE Gemini 4 Vision call, then smoothly drags with real Win32 virtual-desktop SendInput pointer events. "
            "Supports sliders, browser tabs, files/folders, window title bars, canvas objects, Kanban cards, and relative directional drags."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "from_target",
                "string",
                "Clear description of the element to start dragging (e.g. 'the brightness slider thumb', 'Chrome tab', 'report.pdf icon').",
                required=True,
            ),
            ToolParam(
                "to_target",
                "string",
                "Optional destination description to drop onto (e.g. 'the Downloads folder', 'right side of monitor 2'). Omit to use relative direction+distance.",
            ),
            ToolParam(
                "direction",
                "string",
                "Optional relative drag direction when to_target is omitted.",
                enum=["up", "down", "left", "right"],
            ),
            ToolParam(
                "distance",
                "string",
                "Relative drag distance when to_target is omitted: 'small', 'medium' (default), 'large', or numeric 0..1000.",
            ),
            ToolParam(
                "monitor",
                "string",
                "Which monitor(s) to search: 'all' (default — searches every screen), 'left', 'right', 'primary', 'secondary', '1', '2'.",
            ),
            ToolParam("button", "string", "Mouse button: 'left' (default), 'right', or 'middle'.", enum=["left", "right", "middle"]),
            ToolParam("hold_before_drag_ms", "integer", "Optional milliseconds to hold mouse-down before moving (0..3000, default 0)."),
            ToolParam("duration_ms", "integer", "Drag duration in milliseconds (60..5000, default 360)."),
            ToolParam("modifiers", "string", "Optional modifier keys held during drag (e.g. 'ctrl', 'shift', 'alt')."),
        ],
    )

    def requires_confirmation(self, args: dict[str, Any], safety_mode: str = "AUTONOMOUS") -> tuple[bool, str]:
        ft = str(args.get("from_target") or "").lower()
        tt = str(args.get("to_target") or "").lower()
        combined = f"{ft} {tt}".strip()
        if any(kw in combined for kw in _RISKY_CLICK_KEYWORDS):
            return True, f"visually drag sensitive target '{combined}'"
        return super().requires_confirmation(args, safety_mode)

    @staticmethod
    def _apply_box_center(entry: dict[str, Any]) -> None:
        box = entry.get("box_2d")
        if isinstance(box, list) and len(box) == 4:
            try:
                ymin, xmin, ymax, xmax = [float(v) for v in box]
                entry["x_norm"] = max(0.0, min(1000.0, (xmin + xmax) / 2.0))
                entry["y_norm"] = max(0.0, min(1000.0, (ymin + ymax) / 2.0))
            except Exception:
                pass

    @classmethod
    def parse_visual_drag(cls, raw: str) -> dict[str, Any] | None:
        match = re.search(r"\{.*\}", raw or "", re.DOTALL)
        if not match:
            return None
        try:
            data = json.loads(match.group(0))
            if not isinstance(data, dict):
                return None
        except Exception:
            return None
        if isinstance(data.get("from"), dict):
            cls._apply_box_center(data["from"])
        if isinstance(data.get("to"), dict):
            cls._apply_box_center(data["to"])
        if "box_2d" in data and "from" not in data:
            cls._apply_box_center(data)
        return data

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        from_target = str(args.get("from_target") or "").strip()
        if not from_target:
            return ToolResult.fail("Missing 'from_target' description to locate and drag.")
        to_target = str(args.get("to_target") or "").strip()
        direction = str(args.get("direction") or "").strip().lower()
        distance = args.get("distance", "medium")
        if not to_target and not direction:
            return ToolResult.fail("Provide either 'to_target' or a relative 'direction' ('up'/'down'/'left'/'right') for pc_locate_and_drag.")

        monitor = str(args.get("monitor") or "all").strip() or "all"
        button = str(args.get("button") or "left").strip().lower()
        hold_before_drag_ms = int(args["hold_before_drag_ms"]) if args.get("hold_before_drag_ms") is not None else 0
        duration_ms = int(args["duration_ms"]) if args.get("duration_ms") is not None else 360
        modifiers = str(args.get("modifiers") or "").strip() or None

        active_title = await asyncio.to_thread(get_foreground_window_title)
        if is_window_privacy_protected(active_title):
            return ToolResult.fail(f"Visual drag blocked by Privacy Shield on sensitive window '{active_title}'.")

        if is_abort_requested():
            return ToolResult.fail("Cancelled by user.")

        await asyncio.to_thread(wait_post_navigation_settle)

        captures: list[tuple[str, bytes]] = []
        try:
            captures = await asyncio.to_thread(capture_monitors_jpeg_sync, monitor, 1600)
        except Exception:
            captures = []
        if not captures:
            await asyncio.sleep(0.5)
            try:
                captures = await asyncio.to_thread(capture_monitors_jpeg_sync, monitor, 1600)
            except Exception:
                captures = []

        if not captures:
            interactive = await asyncio.to_thread(is_desktop_interactive)
            if not interactive:
                return ToolResult.fail(
                    "Cannot capture display because the Windows desktop is locked or J.A.R.V.I.S. "
                    "was started in a non-interactive session."
                )
            return ToolResult.fail(f"Could not capture desktop monitors to locate '{from_target}'.")

        if not ctx.settings_store.current.gemini_api_key.strip():
            return ToolResult.fail("Gemini API key is required for visual drag-and-drop.")

        if to_target:
            prompt = (
                f"Locate BOTH drag endpoints on the provided monitor screenshot(s):\n"
                f"1. DRAG START (from): \"{from_target}\"\n"
                f"2. DROP DESTINATION (to): \"{to_target}\"\n"
                "Ignore any J.A.R.V.I.S. overlay/HUD window unless explicitly targeted.\n"
                "Return ONLY a single compact JSON object with NO markdown fences:\n"
                '{"found": true, "from": {"monitor_number": 1, "box_2d": [300, 420, 345, 580], "x_norm": 500, "y_norm": 322, "label": "start item"}, '
                '"to": {"monitor_number": 2, "box_2d": [200, 300, 260, 420], "x_norm": 360, "y_norm": 230, "label": "drop target"}, "is_sensitive": false}\n'
                "Rules:\n"
                "- monitor_number is the 1-based Monitor number shown in the [Monitor N ...] label above the image (from and to may be on different monitors!).\n"
                "- box_2d is [ymin, xmin, ymax, xmax] normalized 0..1000 on THAT monitor image; x_norm/y_norm are its center.\n"
                "- Set is_sensitive=true if either endpoint is a payment, purchase, money transfer, password, or permanent delete/format action.\n"
                '- If either endpoint is not visible, return {"found": false, "reason": "why"}.'
            )
        else:
            prompt = (
                f"Locate the exact UI element to start dragging on the provided monitor screenshot(s): \"{from_target}\".\n"
                "Ignore any J.A.R.V.I.S. overlay/HUD window unless explicitly targeted.\n"
                "Return ONLY a single compact JSON object with NO markdown fences:\n"
                '{"found": true, "from": {"monitor_number": 1, "box_2d": [300, 420, 345, 580], "x_norm": 500, "y_norm": 322, "label": "start item"}, "is_sensitive": false}\n'
                "Rules:\n"
                "- monitor_number is the 1-based Monitor number shown in the [Monitor N ...] label above the image.\n"
                "- box_2d is [ymin, xmin, ymax, xmax] normalized 0..1000 on THAT monitor image; x_norm/y_norm are its center.\n"
                "- Set is_sensitive=true if the element is a payment, purchase, money transfer, password, or permanent delete action.\n"
                '- If not visible, return {"found": false, "reason": "why"}.'
            )

        cur_model = (ctx.settings_store.current.gemini_model or "").lower()
        vision_client = (
            ctx.gemini_factory("gemini-4-hydrogen", "LOW")
            if "flash-lite" in cur_model
            else ctx.gemini_factory()
        )
        raw = await vision_client.analyze_images(
            images=captures,
            prompt=prompt,
            system_instruction="You are a pixel-accurate desktop UI drag-and-drop bounding-box locator. Return strictly valid JSON only.",
        )

        parsed = self.parse_visual_drag(raw)
        if parsed is None:
            return ToolResult.fail(f"Could not parse visual drag coordinates from Vision response: {raw[:160]}")
        if not parsed.get("found"):
            return ToolResult.fail(f"Could not locate drag target(s) on screen ({parsed.get('reason', 'not visible')}).")

        src = parsed.get("from") if isinstance(parsed.get("from"), dict) else parsed
        src_label = str(src.get("label") or from_target)

        if to_target:
            dst = parsed.get("to")
            if not isinstance(dst, dict):
                return ToolResult.fail(f"Vision located '{src_label}' but did not return drop destination '{to_target}'.")
            dst_label = str(dst.get("label") or to_target)
        else:
            dst = None
            dst_label = f"{direction} ({distance})"

        if parsed.get("is_sensitive") or any(
            kw in f"{src_label} {dst_label}".lower() for kw in _RISKY_CLICK_KEYWORDS
        ):
            return ToolResult.fail(
                f"Stopped before dragging '{src_label}' -> '{dst_label}' because it looks like a sensitive payment/delete/security action."
            )

        def _resolve_sel(mon_val: Any) -> str:
            if monitor.lower() not in ("all", "0", "both", ""):
                return monitor
            return str(mon_val or "1")

        from_sel = _resolve_sel(src.get("monitor_number"))
        fx = float(src.get("x_norm", 500))
        fy = float(src.get("y_norm", 500))

        if dst is not None:
            to_sel = _resolve_sel(dst.get("monitor_number") or src.get("monitor_number"))
            tx = float(dst.get("x_norm", 500))
            ty = float(dst.get("y_norm", 500))
        else:
            to_sel = from_sel
            delta = _resolve_relative_drag_distance(distance)
            dx_n = delta if direction == "right" else (-delta if direction == "left" else 0.0)
            dy_n = delta if direction == "down" else (-delta if direction == "up" else 0.0)
            tx = max(0.0, min(1000.0, fx + dx_n))
            ty = max(0.0, min(1000.0, fy + dy_n))

        if is_abort_requested():
            return ToolResult.fail("Cancelled by user before dragging.")

        ok, msg = await asyncio.to_thread(
            mouse_drag_sync,
            fx,
            fy,
            tx,
            ty,
            button,
            from_sel,
            to_sel,
            duration_ms,
            hold_before_drag_ms,
            modifiers,
            None,
        )
        if not ok:
            return ToolResult(success=False, output=msg)
        return ToolResult(success=True, output=f"{msg} From: '{src_label}' -> '{dst_label}'.")


class PcMouseMoveTool(JarvisTool):
    spec = ToolSpec(
        name="pc_mouse_move",
        description=(
            "Smoothly moves the mouse cursor to coordinates on your screen. "
            "Pass 'monitor' ('left', 'right', 'primary', '1', '2') to use easy 0..1000 normalized coordinates on that monitor, "
            "or omit 'monitor' to pass exact virtual-desktop pixel coordinates."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("x", "number", "Horizontal coordinate (0..1000 if monitor is set, else virtual pixels).", required=True),
            ToolParam("y", "number", "Vertical coordinate (0..1000 if monitor is set, else virtual pixels).", required=True),
            ToolParam("monitor", "string", "Optional monitor ('left', 'right', 'primary', '1', '2') for 0..1000 normalized coordinates."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        ok, out = await asyncio.to_thread(
            mouse_move_sync, float(args.get("x", 0)), float(args.get("y", 0)), args.get("monitor")
        )
        return ToolResult(success=ok, output=out)


class PcMouseClickTool(JarvisTool):
    spec = ToolSpec(
        name="pc_mouse_click",
        description=(
            "Moves the mouse cursor and hovers (clicks=0), clicks/double/triple-clicks (left, right, middle, x1 back, x2 forward), "
            "holds (hold_ms), or modifier-clicks (ctrl/shift/alt) at exact pixel coordinates or 0..1000 normalized coordinates on a chosen monitor."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("x", "number", "Horizontal coordinate (0..1000 if monitor is set, else virtual pixels).", required=True),
            ToolParam("y", "number", "Vertical coordinate (0..1000 if monitor is set, else virtual pixels).", required=True),
            ToolParam(
                "button",
                "string",
                "Mouse button ('left', 'right', 'middle', 'x1' back, 'x2' forward). Defaults to 'left'.",
                enum=["left", "right", "middle", "x1", "x2"],
            ),
            ToolParam("clicks", "integer", "Click count (0 = hover only, 1 = single, 2 = double, 3 = triple). Defaults to 1."),
            ToolParam("monitor", "string", "Optional monitor ('left', 'right', 'primary', 'secondary', '1', '2') for 0..1000 normalized coordinates."),
            ToolParam("hold_ms", "integer", "Optional milliseconds to hold the mouse button down (0..5000, default 0)."),
            ToolParam("modifiers", "string", "Optional modifier keys held during the click (e.g. 'ctrl', 'shift', 'alt', 'ctrl+shift')."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        clicks = int(args["clicks"]) if args.get("clicks") is not None else 1
        hold_ms = int(args["hold_ms"]) if args.get("hold_ms") is not None else 0
        modifiers = str(args.get("modifiers") or "").strip() or None
        ok, out = await asyncio.to_thread(
            mouse_click_sync,
            float(args.get("x", 0)),
            float(args.get("y", 0)),
            str(args.get("button") or "left"),
            clicks,
            args.get("monitor"),
            hold_ms,
            modifiers,
        )
        return ToolResult(success=ok, output=out)


class PcMouseDragTool(JarvisTool):
    spec = ToolSpec(
        name="pc_mouse_drag",
        description=(
            "Drags the mouse from (start_x, start_y) to (end_x, end_y) with genuine Win32 virtual-desktop pointer events. "
            "Supports cross-monitor drags via end_monitor, left/right/middle buttons, modifiers (Ctrl/Shift/Alt), hold_before_drag_ms, and polyline waypoints_json."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("start_x", "number", "Start X coordinate.", required=True),
            ToolParam("start_y", "number", "Start Y coordinate.", required=True),
            ToolParam("end_x", "number", "End X coordinate.", required=True),
            ToolParam("end_y", "number", "End Y coordinate.", required=True),
            ToolParam("button", "string", "Mouse button ('left', 'right', or 'middle').", enum=["left", "right", "middle"]),
            ToolParam("monitor", "string", "Optional start monitor ('left', 'right', 'primary', 'secondary', '1', '2') for 0..1000 normalized coordinates."),
            ToolParam("end_monitor", "string", "Optional destination monitor for cross-monitor drag (defaults to 'monitor')."),
            ToolParam("duration_ms", "integer", "Drag duration in milliseconds (60..5000, default 320)."),
            ToolParam("hold_before_drag_ms", "integer", "Optional milliseconds to hold mouse button down before moving (0..3000)."),
            ToolParam("modifiers", "string", "Optional modifier keys held during drag (e.g. 'ctrl', 'shift', 'alt')."),
            ToolParam("waypoints_json", "string", "Optional JSON array of intermediate [[x, y], ...] coordinates for curved/lasso drags."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        waypoints: list[tuple[float, float]] | None = None
        raw_wp = str(args.get("waypoints_json") or "").strip()
        if raw_wp:
            try:
                parsed_wp = json.loads(raw_wp)
                if isinstance(parsed_wp, list):
                    waypoints = [
                        (float(p[0]), float(p[1]))
                        for p in parsed_wp
                        if isinstance(p, (list, tuple)) and len(p) >= 2
                    ]
            except Exception as exc:
                return ToolResult.fail(f"Invalid waypoints_json: {exc}")

        duration_ms = int(args["duration_ms"]) if args.get("duration_ms") is not None else 320
        hold_before_drag_ms = int(args["hold_before_drag_ms"]) if args.get("hold_before_drag_ms") is not None else 0
        modifiers = str(args.get("modifiers") or "").strip() or None
        ok, out = await asyncio.to_thread(
            mouse_drag_sync,
            float(args.get("start_x", 0)),
            float(args.get("start_y", 0)),
            float(args.get("end_x", 0)),
            float(args.get("end_y", 0)),
            str(args.get("button") or "left"),
            args.get("monitor"),
            args.get("end_monitor"),
            duration_ms,
            hold_before_drag_ms,
            modifiers,
            waypoints,
        )
        return ToolResult(success=ok, output=out)


class PcTypeTextTool(JarvisTool):
    spec = ToolSpec(
        name="pc_type_text",
        description="Types Unicode text (English, German äöüß, URLs, symbols) into the currently focused desktop input field.",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("text", "string", "Text to type.", required=True),
            ToolParam("press_enter", "boolean", "Whether to press Enter after typing."),
            ToolParam("clear_first", "boolean", "Set true to select-all and clear existing text before typing."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        text = str(args.get("text") or "")
        enter = bool(args.get("press_enter", False))
        clear = bool(args.get("clear_first", False))
        ok, out = await asyncio.to_thread(type_text_sync, text, enter, clear)
        return ToolResult(success=ok, output=out)


class PcPressHotkeyTool(JarvisTool):
    spec = ToolSpec(
        name="pc_press_hotkey",
        description=(
            "Sends a keyboard shortcut, media/browser/numpad/symbol key, or sustained key hold to Windows "
            "(e.g. 'ctrl+c', 'ctrl+plus', 'ctrl+minus', 'alt+tab', 'win+d', 'space', 'media_play_pause')."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("keys", "string", "Key combination like 'ctrl+s', 'alt+tab', 'ctrl+plus', or 'w'.", required=True),
            ToolParam("hold_ms", "integer", "Optional milliseconds to hold the key(s) down (0..10000, default 0)."),
            ToolParam("repeat", "integer", "Optional number of repetitions (1..20, default 1)."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        keys = str(args.get("keys") or "").strip()
        hold_ms = int(args["hold_ms"]) if args.get("hold_ms") is not None else 0
        repeat = int(args["repeat"]) if args.get("repeat") is not None else 1
        ok, out = await asyncio.to_thread(press_hotkey_sync, keys, hold_ms, repeat)
        return ToolResult(success=ok, output=out)


class PcScrollTool(JarvisTool):
    spec = ToolSpec(
        name="pc_scroll",
        description="Scrolls up, down, left, or right at the current mouse cursor (or hovers a monitor/coordinate first).",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("direction", "string", "Scroll direction.", required=True, enum=["up", "down", "left", "right"]),
            ToolParam("amount", "integer", "Number of scroll wheel notches (default 5)."),
            ToolParam("x", "number", "Optional X coordinate to hover before scrolling."),
            ToolParam("y", "number", "Optional Y coordinate to hover before scrolling."),
            ToolParam("monitor", "string", "Optional monitor ('left', 'right', 'primary', '1', '2') to hover & scroll on."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        direction = str(args.get("direction") or "down").lower()
        amount = int(args.get("amount") or 5)
        x = float(args["x"]) if args.get("x") is not None else None
        y = float(args["y"]) if args.get("y") is not None else None
        ok, out = await asyncio.to_thread(scroll_sync, direction, amount, x, y, args.get("monitor"))
        return ToolResult(success=ok, output=out)


class PcTouchGestureTool(JarvisTool):
    spec = ToolSpec(
        name="pc_touch_gesture",
        description=(
            "Executes universal Windows 11 multi-touch & advanced input gestures: pinch_out (zoom in), pinch_in (zoom out), "
            "2-finger rotate, two/three/four-finger swipes (native Win32 InjectTouchInput + automatic Windows 11 desktop gesture shortcuts), "
            "hover, mouse_hold, key_hold, and multi-point path_drag. Optional 'target' uses Vision to locate where to center the gesture."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "gesture",
                "string",
                "Gesture to perform.",
                required=True,
                enum=[
                    "pinch_out",
                    "pinch_in",
                    "rotate",
                    "two_finger_swipe",
                    "three_finger_swipe",
                    "four_finger_swipe",
                    "hover",
                    "mouse_hold",
                    "key_hold",
                    "path_drag",
                ],
            ),
            ToolParam("target", "string", "Optional visual UI target description to hover/center the gesture on via Gemini Vision."),
            ToolParam("x", "number", "Optional X coordinate (0..1000 if monitor is set, else virtual pixels)."),
            ToolParam("y", "number", "Optional Y coordinate (0..1000 if monitor is set, else virtual pixels)."),
            ToolParam("monitor", "string", "Optional monitor ('all', 'left', 'right', 'primary', 'secondary', '1', '2')."),
            ToolParam("direction", "string", "Direction for swipes/pinch.", enum=["up", "down", "left", "right", "in", "out"]),
            ToolParam("amount", "string", "Zoom/swipe magnitude: 'small', 'medium' (default), 'large', or integer notches/pixels."),
            ToolParam("method", "string", "Execution backend: 'auto' (default), 'ctrl_wheel', 'touch', or 'shortcut'.", enum=["auto", "ctrl_wheel", "touch", "shortcut"]),
            ToolParam("degrees", "number", "Rotation angle in degrees for 'rotate' (positive clockwise, negative counter-clockwise; default 45)."),
            ToolParam("duration_ms", "integer", "Duration in milliseconds for gestures, holds, or path_drag."),
            ToolParam("button", "string", "Mouse button for mouse_hold / path_drag ('left', 'right', 'middle').", enum=["left", "right", "middle"]),
            ToolParam("keys", "string", "Key or hotkey combination for 'key_hold' (e.g. 'space', 'w', 'ctrl+shift')."),
            ToolParam("repeat", "integer", "Number of repetitions for 'key_hold' (1..20, default 1)."),
            ToolParam("modifiers", "string", "Optional modifier keys for mouse_hold / path_drag (e.g. 'ctrl', 'shift', 'alt')."),
            ToolParam("waypoints_json", "string", "JSON array [[x, y], ...] of >= 2 points for 'path_drag'."),
        ],
    )

    def requires_confirmation(self, args: dict[str, Any], safety_mode: str = "AUTONOMOUS") -> tuple[bool, str]:
        target = str(args.get("target") or "").lower()
        if any(kw in target for kw in _RISKY_CLICK_KEYWORDS):
            return True, f"perform gesture on sensitive target '{target}'"
        return super().requires_confirmation(args, safety_mode)

    @staticmethod
    async def _locate_target_point(
        target: str,
        monitor: str,
        ctx: ToolContext,
    ) -> tuple[bool, float, float, str, str]:
        active_title = await asyncio.to_thread(get_foreground_window_title)
        if is_window_privacy_protected(active_title):
            return False, 0.0, 0.0, "", f"Visual target lookup blocked by Privacy Shield on sensitive window '{active_title}'."

        await asyncio.to_thread(wait_post_navigation_settle)
        captures: list[tuple[str, bytes]] = []
        try:
            captures = await asyncio.to_thread(capture_monitors_jpeg_sync, monitor, 1600)
        except Exception:
            captures = []
        if not captures:
            return False, 0.0, 0.0, "", f"Could not capture monitors to locate '{target}'."
        if not ctx.settings_store.current.gemini_api_key.strip():
            return False, 0.0, 0.0, "", "Gemini API key is required for visual target grounding."

        prompt = (
            f"Locate the exact UI element on the provided monitor screenshot(s): \"{target}\".\n"
            "Return ONLY a single compact JSON object with NO markdown fences:\n"
            '{"found": true, "monitor_number": 1, "box_2d": [300, 420, 345, 580], "x_norm": 500, "y_norm": 322, "label": "short name", "is_sensitive": false}\n'
            '- If not visible, return {"found": false, "reason": "why"}.'
        )
        cur_model = (ctx.settings_store.current.gemini_model or "").lower()
        vision_client = (
            ctx.gemini_factory("gemini-4-hydrogen", "LOW")
            if "flash-lite" in cur_model
            else ctx.gemini_factory()
        )
        raw = await vision_client.analyze_images(
            images=captures,
            prompt=prompt,
            system_instruction="You are a pixel-accurate desktop UI bounding-box locator. Return strictly valid JSON only.",
        )
        loc = PcLocateAndClickTool.parse_visual_location(raw)
        if loc is None or not loc.get("found"):
            reason = (loc or {}).get("reason", "not visible")
            return False, 0.0, 0.0, "", f"Could not locate '{target}' on screen ({reason})."
        label = str(loc.get("label") or target)
        if loc.get("is_sensitive") or any(kw in label.lower() for kw in _RISKY_CLICK_KEYWORDS):
            return False, 0.0, 0.0, "", f"Stopped before interacting with sensitive target '{label}'."
        mon_num = str(loc.get("monitor_number") or (monitor if monitor != "all" else "1"))
        sel = mon_num if monitor.lower() in ("all", "0", "both", "") else monitor
        return True, float(loc.get("x_norm", 500)), float(loc.get("y_norm", 500)), sel, label

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        gesture = str(args.get("gesture") or "").strip().lower()
        if not gesture:
            return ToolResult.fail("Missing 'gesture' parameter.")

        if is_abort_requested():
            return ToolResult.fail("Cancelled by user.")

        target = str(args.get("target") or "").strip()
        monitor_raw = str(args.get("monitor") or "").strip()
        gx = float(args["x"]) if args.get("x") is not None else None
        gy = float(args["y"]) if args.get("y") is not None else None
        gmon: str | None = monitor_raw if monitor_raw and monitor_raw.lower() not in ("all", "0", "both") else None
        direction = str(args.get("direction") or "").strip().lower()
        amount = args.get("amount") if args.get("amount") is not None else args.get("scale", "medium")
        method = str(args.get("method") or "auto").strip().lower()
        duration_ms = int(args["duration_ms"]) if args.get("duration_ms") is not None else None
        button = str(args.get("button") or "left").strip().lower()
        modifiers = str(args.get("modifiers") or "").strip() or None

        target_label = ""
        if target and gesture not in ("key_hold", "path_drag"):
            ok_loc, lx, ly, lsel, lbl_or_err = await self._locate_target_point(target, monitor_raw or "all", ctx)
            if not ok_loc:
                return ToolResult.fail(lbl_or_err)
            gx, gy, gmon = lx, ly, lsel
            target_label = lbl_or_err

        # 1. key_hold
        if gesture == "key_hold":
            keys = str(args.get("keys") or "").strip()
            if not keys:
                return ToolResult.fail("Missing 'keys' parameter for key_hold gesture.")
            hold_ms = duration_ms if duration_ms is not None else 500
            repeat = int(args["repeat"]) if args.get("repeat") is not None else 1
            ok, msg = await asyncio.to_thread(key_hold_sync, keys, hold_ms, repeat)
            return ToolResult(success=ok, output=msg)

        # 2. hover
        if gesture == "hover":
            if gx is None or gy is None:
                if gmon:
                    gx, gy = 500.0, 500.0
                else:
                    return ToolResult.fail("Provide 'target', ('x', 'y'), or 'monitor' for hover gesture.")
            ok, msg = await asyncio.to_thread(mouse_click_sync, gx, gy, "left", 0, gmon, 0, None)
            suffix = f" Target: '{target_label}'." if target_label else ""
            return ToolResult(success=ok, output=f"{msg}{suffix}")

        # 3. mouse_hold
        if gesture == "mouse_hold":
            if gx is None or gy is None:
                if gmon:
                    gx, gy = 500.0, 500.0
                else:
                    cx, cy = await asyncio.to_thread(_get_cursor_pos)
                    gx, gy = float(cx), float(cy)
            hold_ms = duration_ms if duration_ms is not None else 600
            ok, msg = await asyncio.to_thread(mouse_click_sync, gx, gy, button, 1, gmon, hold_ms, modifiers)
            suffix = f" Target: '{target_label}'." if target_label else ""
            return ToolResult(success=ok, output=f"{msg}{suffix}")

        # 4. path_drag
        if gesture == "path_drag":
            raw_wp = str(args.get("waypoints_json") or args.get("path_points_json") or "").strip()
            if not raw_wp:
                return ToolResult.fail("Missing 'waypoints_json' array of [[x, y], ...] points for path_drag.")
            try:
                pts_raw = json.loads(raw_wp)
                pts = [
                    (float(p[0]), float(p[1]))
                    for p in (pts_raw if isinstance(pts_raw, list) else [])
                    if isinstance(p, (list, tuple)) and len(p) >= 2
                ]
            except Exception as exc:
                return ToolResult.fail(f"Invalid waypoints_json: {exc}")
            if len(pts) < 2:
                return ToolResult.fail("path_drag requires at least 2 [x, y] points in waypoints_json.")
            dur = duration_ms if duration_ms is not None else 500
            ok, msg = await asyncio.to_thread(
                mouse_drag_sync,
                pts[0][0],
                pts[0][1],
                pts[-1][0],
                pts[-1][1],
                button,
                gmon,
                gmon,
                dur,
                0,
                modifiers,
                pts[1:-1] if len(pts) > 2 else None,
            )
            return ToolResult(success=ok, output=msg)

        # 5. pinch_out / pinch_in
        if gesture in ("pinch_out", "pinch_in"):
            p_dir = "out" if gesture == "pinch_out" else "in"
            dur = duration_ms if duration_ms is not None else 380
            ok, msg = await asyncio.to_thread(
                pinch_zoom_sync, p_dir, amount, gx, gy, gmon, method, 45.0, dur
            )
            suffix = f" Target: '{target_label}'." if target_label else ""
            return ToolResult(success=ok, output=f"{msg}{suffix}")

        # Helper to resolve virtual center pixel (cx, cy) for multi-touch gestures
        async def _resolve_center() -> tuple[int, int, str]:
            if gx is not None and gy is not None:
                return await asyncio.to_thread(resolve_target_xy_sync, gx, gy, gmon)
            if gmon:
                return await asyncio.to_thread(resolve_target_xy_sync, 500.0, 500.0, gmon)
            cx0, cy0 = await asyncio.to_thread(_get_cursor_pos)
            return cx0, cy0, "cursor position"

        # 6. rotate (2-finger circular arc)
        if gesture == "rotate":
            deg = float(args["degrees"]) if args.get("degrees") is not None else 45.0
            dur = duration_ms if duration_ms is not None else 420
            cx, cy, desc = await _resolve_center()
            tracks = compute_rotate_arc_points(cx, cy, radius_px=120, degrees=deg)
            ok, msg = await asyncio.to_thread(_inject_multi_touch_tracks_sync, tracks, dur)
            if ok:
                return ToolResult.ok(f"Rotated {deg:.0f}° via 2-finger touch arc at ({cx}, {cy}) on {desc}.")
            return ToolResult.fail(msg)

        # 7. two_finger_swipe / three_finger_swipe / four_finger_swipe
        if gesture in ("two_finger_swipe", "three_finger_swipe", "four_finger_swipe"):
            d = direction if direction in ("up", "down", "left", "right") else "up"
            fingers = 2 if gesture == "two_finger_swipe" else (3 if gesture == "three_finger_swipe" else 4)
            notches, span_px = _resolve_zoom_amount(amount)
            dur = duration_ms if duration_ms is not None else 320

            # Windows 11 desktop shortcut mapping for 3/4-finger swipes
            if fingers >= 3 and method == "shortcut":
                hk = _desktop_gesture_hotkey(d)
                if not hk:
                    return ToolResult.fail(f"No desktop shortcut mapped for direction '{d}'.")
                ok, msg = await asyncio.to_thread(press_hotkey_sync, hk)
                return ToolResult(success=ok, output=f"{gesture} ({d}) via Windows shortcut '{hk}': {msg}")

            cx, cy, desc = await _resolve_center()
            tracks = compute_multi_finger_tracks(cx, cy, d, distance_px=max(140, span_px), fingers=fingers)
            ok, msg = await asyncio.to_thread(_inject_multi_touch_tracks_sync, tracks, dur)
            if ok:
                return ToolResult.ok(f"Performed {fingers}-finger swipe {d} at ({cx}, {cy}) on {desc}.")

            if is_abort_requested():
                return ToolResult.fail(msg)

            # Clean automatic fallbacks when method=='auto'
            if method == "auto":
                if fingers == 2:
                    s_ok, s_msg = await asyncio.to_thread(scroll_sync, d, max(3, notches), gx, gy, gmon)
                    return ToolResult(success=s_ok, output=f"Two-finger swipe {d} (scroll fallback): {s_msg}")
                hk = _desktop_gesture_hotkey(d)
                if hk:
                    hk_ok, hk_msg = await asyncio.to_thread(press_hotkey_sync, hk)
                    return ToolResult(
                        success=hk_ok,
                        output=f"{gesture} ({d}) via Windows 11 desktop shortcut '{hk}': {hk_msg}",
                    )
            return ToolResult.fail(msg)

        return ToolResult.fail(f"Unsupported gesture '{gesture}'.")


def uia_pilot_tools() -> list[JarvisTool]:
    return [
        PcLocateAndClickTool(),
        PcLocateAndDragTool(),
        PcTouchGestureTool(),
        PcMouseMoveTool(),
        PcMouseClickTool(),
        PcMouseDragTool(),
        PcReadUiTreeTool(),
        PcClickElementTool(),
        PcTypeTextTool(),
        PcPressHotkeyTool(),
        PcScrollTool(),
    ]
