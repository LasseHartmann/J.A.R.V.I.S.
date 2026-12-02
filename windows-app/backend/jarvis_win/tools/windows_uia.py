"""
Windows 11 Desktop Mouse, Keyboard & UI Automation (UIA) Screen Pilot:
  - Deep UIA tree inspection (up to depth 22 for Chrome/Edge/YouTube/Discord/Electron web DOMs)
  - Smooth Win32 virtual-desktop mouse control across ALL monitors (including negative X coords)
  - AI Vision-Guided clicking (pc_locate_and_click) across both screens via Gemini 4 Vision
  - Bulletproof Win32 KEYEVENTF_UNICODE typing (EN + German äöüß€ + symbols + URLs)
  - Hotkeys & Scroll wheel with Privacy Shield and payment/delete safety guardrails
"""

from __future__ import annotations

import asyncio
import ctypes
import ctypes.wintypes
import json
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
    is_window_privacy_protected,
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

# --- Win32 SendInput ABI (exact 64-bit / 32-bit layout) ---

_ULONG_PTR = ctypes.c_uint64 if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_uint32
_INPUT_MOUSE = 0
_INPUT_KEYBOARD = 1

_MOUSEEVENTF_LEFTDOWN = 0x0002
_MOUSEEVENTF_LEFTUP = 0x0004
_MOUSEEVENTF_RIGHTDOWN = 0x0008
_MOUSEEVENTF_RIGHTUP = 0x0010
_MOUSEEVENTF_MIDDLEDOWN = 0x0020
_MOUSEEVENTF_MIDDLEUP = 0x0040
_MOUSEEVENTF_WHEEL = 0x0800

_KEYEVENTF_KEYUP = 0x0002
_KEYEVENTF_UNICODE = 0x0004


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


def _move_cursor_smooth(x: int, y: int, duration_sec: float = 0.12) -> None:
    if sys.platform != "win32" or is_abort_requested():
        return
    user32 = ctypes.windll.user32
    sx, sy = _get_cursor_pos()
    steps = max(1, min(14, int(duration_sec / 0.012)))
    for i in range(1, steps + 1):
        if is_abort_requested():
            return
        t = i / steps
        # Smooth cubic ease-out
        ease = 1.0 - (1.0 - t) ** 3
        cx = int(round(sx + (x - sx) * ease))
        cy = int(round(sy + (y - sy) * ease))
        user32.SetCursorPos(cx, cy)
        if i < steps:
            time.sleep(duration_sec / steps)
    if not is_abort_requested():
        user32.SetCursorPos(int(x), int(y))


def _mouse_button_flags(button: str) -> tuple[int, int]:
    b = (button or "left").strip().lower()
    if b == "right":
        return (_MOUSEEVENTF_RIGHTDOWN, _MOUSEEVENTF_RIGHTUP)
    if b == "middle":
        return (_MOUSEEVENTF_MIDDLEDOWN, _MOUSEEVENTF_MIDDLEUP)
    return (_MOUSEEVENTF_LEFTDOWN, _MOUSEEVENTF_LEFTUP)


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
) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Mouse control is only supported on Windows."
    if is_abort_requested():
        return False, "Cancelled by user."
    vx, vy, desc = resolve_target_xy_sync(x, y, monitor)
    _move_cursor_smooth(vx, vy)
    if is_abort_requested():
        return False, "Cancelled by user before click."
    down_f, up_f = _mouse_button_flags(button)
    n_clicks = max(1, min(3, int(clicks)))
    for c in range(n_clicks):
        if is_abort_requested():
            return False, "Cancelled by user."
        _send_inputs(
            [
                _Input(type=_INPUT_MOUSE, union=_InputUnion(mi=_MouseInput(dwFlags=down_f))),
                _Input(type=_INPUT_MOUSE, union=_InputUnion(mi=_MouseInput(dwFlags=up_f))),
            ]
        )
        if c < n_clicks - 1:
            time.sleep(0.06)
    kind = "Double-clicked" if n_clicks == 2 else (f"{button.capitalize()}-clicked" if button != "left" else "Clicked")
    return True, f"{kind} at ({vx}, {vy}) on {desc}."


def mouse_drag_sync(
    start_x: float,
    start_y: float,
    end_x: float,
    end_y: float,
    button: str = "left",
    monitor: str | None = None,
) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Mouse drag is only supported on Windows."
    sx, sy, desc = resolve_target_xy_sync(start_x, start_y, monitor)
    ex, ey, _ = resolve_target_xy_sync(end_x, end_y, monitor)
    down_f, up_f = _mouse_button_flags(button)
    _move_cursor_smooth(sx, sy, duration_sec=0.08)
    _send_inputs([_Input(type=_INPUT_MOUSE, union=_InputUnion(mi=_MouseInput(dwFlags=down_f)))])
    time.sleep(0.05)
    _move_cursor_smooth(ex, ey, duration_sec=0.22)
    time.sleep(0.04)
    _send_inputs([_Input(type=_INPUT_MOUSE, union=_InputUnion(mi=_MouseInput(dwFlags=up_f)))])
    return True, f"Dragged mouse from ({sx}, {sy}) to ({ex}, {ey}) on {desc}."


# --- Deep Windows UI Automation Tree ---


def read_ui_tree_sync(max_nodes: int = 130, text_filter: str = "") -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Windows UI Automation is only available on Windows."
    import comtypes
    import uiautomation as auto

    comtypes.CoInitialize()
    try:
        win = auto.GetForegroundControl()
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


def press_hotkey_sync(keys: str) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Only supported on Windows."
    import comtypes
    import uiautomation as auto

    parts = [p.strip().lower() for p in keys.replace(" ", "").split("+") if p.strip()]
    if not parts:
        return False, "No keys specified."
    mod_map = {"ctrl": "{Ctrl}", "control": "{Ctrl}", "alt": "{Alt}", "shift": "{Shift}", "win": "{Win}"}
    special_map = {
        "enter": "{Enter}",
        "return": "{Enter}",
        "tab": "{Tab}",
        "esc": "{Esc}",
        "escape": "{Esc}",
        "space": " ",
        "backspace": "{Back}",
        "delete": "{Delete}",
        "up": "{Up}",
        "down": "{Down}",
        "left": "{Left}",
        "right": "{Right}",
        "home": "{Home}",
        "end": "{End}",
        "pgup": "{PageUp}",
        "pgdn": "{PageDown}",
        **{f"f{n}": f"{{F{n}}}" for n in range(1, 13)},
    }
    mods = [p for p in parts[:-1] if p in mod_map]
    main_key = parts[-1]
    main_token = special_map.get(main_key, main_key)
    seq = f"{''.join(mod_map[m] for m in mods)}({main_token})" if mods else main_token

    comtypes.CoInitialize()
    try:
        auto.SendKeys(seq, waitTime=0.05)
        return True, f"Pressed hotkey '{keys}'."
    except Exception as exc:
        return False, f"Hotkey failed: {exc}"
    finally:
        comtypes.CoUninitialize()


def scroll_sync(direction: str, amount: int = 5, x: float | None = None, y: float | None = None, monitor: str | None = None) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Only supported on Windows."
    if x is not None and y is not None:
        vx, vy, _ = resolve_target_xy_sync(x, y, monitor)
        _move_cursor_smooth(vx, vy, duration_sec=0.06)
    notches = max(1, min(25, int(amount)))
    delta = 120 * notches if direction.lower() == "up" else -120 * notches
    _send_inputs(
        [
            _Input(
                type=_INPUT_MOUSE,
                union=_InputUnion(mi=_MouseInput(mouseData=ctypes.c_uint32(delta).value, dwFlags=_MOUSEEVENTF_WHEEL)),
            )
        ]
    )
    return True, f"Scrolled {direction} ({notches} notches)."


# --- Tool Classes ---


class PcReadUiTreeTool(JarvisTool):
    spec = ToolSpec(
        name="pc_read_ui_tree",
        description=(
            "Inspects the active Windows application's buttons, web links, inputs, tabs, and controls via deep UI Automation "
            "(works inside Chrome/Edge/YouTube/Discord/Electron). Optional 'filter' narrows results by keyword."
        ),
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("filter", "string", "Optional keyword to filter matching UI elements (e.g. 'play', 'search').")],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        flt = str(args.get("filter") or "")
        ok, out = await asyncio.to_thread(read_ui_tree_sync, 130, flt)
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
            "Visually locates ANY button, video thumbnail, icon, tab, link, or input box across your monitor(s) "
            "using Gemini 4 Vision, smoothly moves the mouse cursor there, and clicks it! "
            "Works across BOTH Left and Right screens and inside browsers, YouTube, Discord, games, and apps."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "target",
                "string",
                "Clear description of what to click (e.g. 'the first Guardians of the Galaxy playlist video on YouTube', 'Discord mute mic icon', 'Chrome address bar').",
                required=True,
            ),
            ToolParam(
                "monitor",
                "string",
                "Which monitor to look on: 'all' (default — searches both screens), 'left', 'right', 'primary', 'secondary', or '1'/'2'.",
            ),
            ToolParam("button", "string", "Mouse button: 'left' (default), 'right', or 'middle'.", enum=["left", "right", "middle"]),
            ToolParam("clicks", "integer", "Number of clicks: 1 (default) or 2 for double-click."),
        ],
    )

    def requires_confirmation(self, args: dict[str, Any], safety_mode: str = "AUTONOMOUS") -> tuple[bool, str]:
        target = str(args.get("target") or "").lower()
        if any(kw in target for kw in _RISKY_CLICK_KEYWORDS):
            return True, f"visually click sensitive target '{target}'"
        return super().requires_confirmation(args, safety_mode)

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        target = str(args.get("target") or "").strip()
        if not target:
            return ToolResult.fail("Missing 'target' description to locate and click.")
        monitor = str(args.get("monitor") or "all").strip() or "all"
        button = str(args.get("button") or "left").strip().lower()
        clicks = int(args.get("clicks") or 1)

        active_title = await asyncio.to_thread(get_foreground_window_title)
        if is_window_privacy_protected(active_title):
            return ToolResult.fail(f"Visual clicking blocked by Privacy Shield on sensitive window '{active_title}'.")
        if not ctx.settings_store.current.gemini_api_key.strip():
            return ToolResult.fail("Gemini API key is required for visual screen clicking.")

        captures = await asyncio.to_thread(capture_monitors_jpeg_sync, monitor, 1440)
        if not captures:
            return ToolResult.fail("Could not capture desktop monitors.")

        prompt = (
            f"Locate the exact center of this UI element on the provided monitor screenshot(s): \"{target}\".\n"
            "Return ONLY a single compact JSON object with NO markdown fences:\n"
            '{"found": true, "monitor_number": 1, "x_norm": 500, "y_norm": 320, "label": "short name", "is_sensitive": false}\n'
            "Rules:\n"
            "- monitor_number is the 1-based Monitor number shown in the [Monitor N ...] label above the image where the element appears.\n"
            "- x_norm is horizontal position from 0 (left edge of that monitor) to 1000 (right edge).\n"
            "- y_norm is vertical position from 0 (top edge of that monitor) to 1000 (bottom edge).\n"
            "- Set is_sensitive=true if the target is a payment, purchase, money transfer, password, or permanent delete button.\n"
            '- If the element is not visible on any captured monitor, return {"found": false, "reason": "why"}.'
        )
        raw = await ctx.gemini_factory().analyze_images(
            images=captures,
            prompt=prompt,
            system_instruction="You are a precise desktop UI coordinate locator. Return strictly valid JSON only.",
        )

        # Parse JSON object from Gemini response
        match = re.search(r"\{.*\}", raw, re.DOTALL)
        if not match:
            return ToolResult.fail(f"Could not parse visual coordinates from Vision response: {raw[:160]}")
        try:
            loc = json.loads(match.group(0))
        except Exception:
            return ToolResult.fail(f"Invalid coordinate JSON returned: {match.group(0)[:160]}")

        if not loc.get("found"):
            return ToolResult.fail(f"Could not see '{target}' on screen ({loc.get('reason', 'not visible')}).")

        label = str(loc.get("label") or target)
        if loc.get("is_sensitive") or any(kw in label.lower() for kw in _RISKY_CLICK_KEYWORDS):
            return ToolResult.fail(
                f"Stopped before clicking '{label}' because it looks like a sensitive payment/delete/security action."
            )

        mon_num = str(loc.get("monitor_number") or (monitor if monitor != "all" else "1"))
        # If user captured a single named monitor (e.g. 'right'), honor that monitor selector directly
        sel = mon_num if monitor.lower() in ("all", "0", "both", "") else monitor
        xn = float(loc.get("x_norm", 500))
        yn = float(loc.get("y_norm", 500))

        if is_abort_requested():
            return ToolResult.fail("Cancelled by user before clicking.")
        ok, msg = await asyncio.to_thread(mouse_click_sync, xn, yn, button, clicks, sel)
        return ToolResult(success=ok, output=f"{msg} Target: '{label}'.")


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
            "Moves the mouse cursor and clicks (left, right, double, middle) at exact pixel coordinates "
            "or 0..1000 normalized coordinates on a chosen monitor ('left', 'right', 'primary', '1', '2')."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("x", "number", "Horizontal coordinate (0..1000 if monitor is set, else virtual pixels).", required=True),
            ToolParam("y", "number", "Vertical coordinate (0..1000 if monitor is set, else virtual pixels).", required=True),
            ToolParam("button", "string", "Mouse button ('left', 'right', 'middle'). Defaults to 'left'.", enum=["left", "right", "middle"]),
            ToolParam("clicks", "integer", "Click count (1 = single, 2 = double-click). Defaults to 1."),
            ToolParam("monitor", "string", "Optional monitor ('left', 'right', 'primary', '1', '2') for 0..1000 normalized coordinates."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        ok, out = await asyncio.to_thread(
            mouse_click_sync,
            float(args.get("x", 0)),
            float(args.get("y", 0)),
            str(args.get("button") or "left"),
            int(args.get("clicks") or 1),
            args.get("monitor"),
        )
        return ToolResult(success=ok, output=out)


class PcMouseDragTool(JarvisTool):
    spec = ToolSpec(
        name="pc_mouse_drag",
        description="Drags the mouse from (start_x, start_y) to (end_x, end_y) on a monitor or virtual desktop.",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("start_x", "number", "Start X coordinate.", required=True),
            ToolParam("start_y", "number", "Start Y coordinate.", required=True),
            ToolParam("end_x", "number", "End X coordinate.", required=True),
            ToolParam("end_y", "number", "End Y coordinate.", required=True),
            ToolParam("button", "string", "Mouse button ('left' or 'right').", enum=["left", "right"]),
            ToolParam("monitor", "string", "Optional monitor ('left', 'right', 'primary', '1', '2') for 0..1000 normalized coordinates."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        ok, out = await asyncio.to_thread(
            mouse_drag_sync,
            float(args.get("start_x", 0)),
            float(args.get("start_y", 0)),
            float(args.get("end_x", 0)),
            float(args.get("end_y", 0)),
            str(args.get("button") or "left"),
            args.get("monitor"),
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
        description="Sends a keyboard shortcut to Windows (e.g. 'ctrl+c', 'ctrl+v', 'ctrl+t', 'ctrl+l', 'alt+tab', 'win+d', 'space').",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("keys", "string", "Key combination like 'ctrl+s' or 'alt+tab'.", required=True)],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        keys = str(args.get("keys") or "").strip()
        ok, out = await asyncio.to_thread(press_hotkey_sync, keys)
        return ToolResult(success=ok, output=out)


class PcScrollTool(JarvisTool):
    spec = ToolSpec(
        name="pc_scroll",
        description="Scrolls up or down at the current mouse cursor (or optionally moves to a monitor coordinate first).",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("direction", "string", "Scroll direction.", required=True, enum=["up", "down"]),
            ToolParam("amount", "integer", "Number of scroll wheel notches (default 5)."),
            ToolParam("x", "number", "Optional X coordinate to hover before scrolling."),
            ToolParam("y", "number", "Optional Y coordinate to hover before scrolling."),
            ToolParam("monitor", "string", "Optional monitor ('left', 'right', 'primary', '1', '2') if x/y are normalized 0..1000."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        direction = str(args.get("direction") or "down").lower()
        amount = int(args.get("amount") or 5)
        x = float(args["x"]) if args.get("x") is not None else None
        y = float(args["y"]) if args.get("y") is not None else None
        ok, out = await asyncio.to_thread(scroll_sync, direction, amount, x, y, args.get("monitor"))
        return ToolResult(success=ok, output=out)


def uia_pilot_tools() -> list[JarvisTool]:
    return [
        PcLocateAndClickTool(),
        PcMouseMoveTool(),
        PcMouseClickTool(),
        PcMouseDragTool(),
        PcReadUiTreeTool(),
        PcClickElementTool(),
        PcTypeTextTool(),
        PcPressHotkeyTool(),
        PcScrollTool(),
    ]
