"""Windows UI Automation (UIA) Screen Pilot: read UI tree (with password masking), click, type, hotkeys, scroll."""

from __future__ import annotations

import asyncio
import sys
import threading
from typing import Any

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .windows_vision import is_window_privacy_protected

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


def read_ui_tree_sync(max_nodes: int = 85) -> tuple[bool, str]:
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

        lines = [f"FOREGROUND WINDOW: {win_title}"]
        elements: dict[int, dict[str, Any]] = {}
        idx = 1

        # Breadth-first scan up to depth 8 for snappy <250ms turnaround
        queue: list[tuple[Any, int]] = [(win, 0)]
        visited = 0
        while queue and len(elements) < max_nodes and visited < 500:
            ctrl, depth = queue.pop(0)
            visited += 1
            try:
                ctype = ctrl.ControlTypeName or ""
                name = (ctrl.Name or "").strip()
                is_pwd = bool(getattr(ctrl, "IsPassword", False))
                rect = ctrl.BoundingRectangle
                has_rect = rect is not None and rect.width() > 2 and rect.height() > 2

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
                )
                if interesting and has_rect and (name or ctype == "EditControl"):
                    cx = int((rect.left + rect.right) // 2)
                    cy = int((rect.top + rect.bottom) // 2)
                    label = "[PASSWORD FIELD REDACTED]" if is_pwd else (name[:90] or ctype)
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

                if depth < 8:
                    for child in ctrl.GetChildren():
                        queue.append((child, depth + 1))
            except Exception:
                continue

        with _ui_lock:
            _last_elements.clear()
            _last_elements.update(elements)

        return True, "\n".join(lines)
    except Exception as exc:
        return False, f"UI tree read error: {exc}"
    finally:
        comtypes.CoUninitialize()


def click_element_sync(index: int | None, text: str | None, double_click: bool = False) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Windows UI Pilot only runs on Windows."
    import comtypes
    import uiautomation as auto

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
        return False, "Element not found in latest UI tree. Call pc_read_ui_tree first."
    if target.get("is_password"):
        return False, "Blocked interaction with password field for security."

    comtypes.CoInitialize()
    try:
        cx, cy = int(target["cx"]), int(target["cy"])
        if double_click:
            auto.DoubleClick(cx, cy)
        else:
            auto.Click(cx, cy)
        return True, f"Clicked [{target['type']}] \"{target['name']}\" at ({cx}, {cy})."
    except Exception as exc:
        return False, f"Click failed: {exc}"
    finally:
        comtypes.CoUninitialize()


def type_text_sync(text: str, press_enter: bool = False) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Only supported on Windows."
    import comtypes
    import uiautomation as auto

    comtypes.CoInitialize()
    try:
        auto.SendKeys(text, interval=0.01, waitTime=0.05)
        if press_enter:
            auto.SendKeys("{Enter}", waitTime=0.05)
        return True, f"Typed {len(text)} characters" + (" and pressed Enter." if press_enter else ".")
    except Exception as exc:
        return False, f"Typing failed: {exc}"
    finally:
        comtypes.CoUninitialize()


def press_hotkey_sync(keys: str) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Only supported on Windows."
    import comtypes
    import uiautomation as auto

    # Map human combo like "ctrl+c", "alt+tab", "ctrl+shift+t" -> uiautomation SendKeys syntax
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
    seq = ""
    mods = [p for p in parts[:-1] if p in mod_map]
    main_key = parts[-1]
    main_token = special_map.get(main_key, main_key)
    for m in mods:
        seq += mod_map[m]
    if mods:
        seq = f"{''.join(mod_map[m] for m in mods)}({main_token})"
    else:
        seq = main_token

    comtypes.CoInitialize()
    try:
        auto.SendKeys(seq, waitTime=0.05)
        return True, f"Pressed hotkey '{keys}'."
    except Exception as exc:
        return False, f"Hotkey failed: {exc}"
    finally:
        comtypes.CoUninitialize()


def scroll_sync(direction: str, amount: int = 5) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Only supported on Windows."
    import comtypes
    import uiautomation as auto

    comtypes.CoInitialize()
    try:
        clicks = max(1, min(20, int(amount)))
        if direction.lower() == "up":
            auto.WheelUp(wheelTimes=clicks, waitTime=0.05)
        else:
            auto.WheelDown(wheelTimes=clicks, waitTime=0.05)
        return True, f"Scrolled {direction} ({clicks} notches)."
    except Exception as exc:
        return False, f"Scroll failed: {exc}"
    finally:
        comtypes.CoUninitialize()


class PcReadUiTreeTool(JarvisTool):
    spec = ToolSpec(
        name="pc_read_ui_tree",
        description="Inspects the active Windows application's clickable buttons, inputs, tabs, and text elements via UI Automation.",
        risk_level=RiskLevel.SAFE,
        params=[],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        ok, out = await asyncio.to_thread(read_ui_tree_sync)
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


class PcTypeTextTool(JarvisTool):
    spec = ToolSpec(
        name="pc_type_text",
        description="Types text into the currently focused desktop input field.",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("text", "string", "Text to type.", required=True),
            ToolParam("press_enter", "boolean", "Whether to press Enter after typing."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        text = str(args.get("text") or "")
        enter = bool(args.get("press_enter", False))
        ok, out = await asyncio.to_thread(type_text_sync, text, enter)
        return ToolResult(success=ok, output=out)


class PcPressHotkeyTool(JarvisTool):
    spec = ToolSpec(
        name="pc_press_hotkey",
        description="Sends a keyboard shortcut to Windows (e.g. 'ctrl+c', 'ctrl+v', 'ctrl+t', 'alt+f4', 'win+d').",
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
        description="Scrolls the active desktop window up or down.",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("direction", "string", "Scroll direction.", required=True, enum=["up", "down"]),
            ToolParam("amount", "integer", "Number of scroll wheel notches (default 5)."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        direction = str(args.get("direction") or "down").lower()
        amount = int(args.get("amount") or 5)
        ok, out = await asyncio.to_thread(scroll_sync, direction, amount)
        return ToolResult(success=ok, output=out)


def uia_pilot_tools() -> list[JarvisTool]:
    return [PcReadUiTreeTool(), PcClickElementTool(), PcTypeTextTool(), PcPressHotkeyTool(), PcScrollTool()]
