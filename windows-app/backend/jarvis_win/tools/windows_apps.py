"""Windows 11 Start Menu App Indexer/Launcher and Win32 Window Manager (focus, snap, minimize, maximize, close)."""

from __future__ import annotations

import asyncio
import ctypes
import ctypes.wintypes
import difflib
import os
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .windows_vision import mark_app_navigation

_BUILTIN_ALIASES: dict[str, str] = {
    "notepad": "notepad.exe",
    "calculator": "calc.exe",
    "rechner": "calc.exe",
    "paint": "mspaint.exe",
    "explorer": "explorer.exe",
    "file explorer": "explorer.exe",
    "datei explorer": "explorer.exe",
    "task manager": "taskmgr.exe",
    "terminal": "wt.exe",
    "windows terminal": "wt.exe",
    "powershell": "powershell.exe",
    "cmd": "cmd.exe",
    "settings": "ms-settings:",
    "einstellungen": "ms-settings:",
    "spotify": "spotify:",
    "vscode": "code",
    "vs code": "code",
    "visual studio code": "code",
    "chrome": "chrome",
    "edge": "msedge",
    "discord": "discord",
    "steam": "steam://open/main",
}

_app_cache: tuple[float, dict[str, str]] = (0.0, {})


def scan_installed_apps(ttl_sec: float = 120.0) -> dict[str, str]:
    """Scans Windows Start Menu shortcuts (.lnk/.url) + built-in aliases."""
    global _app_cache
    now = time.monotonic()
    if now - _app_cache[0] < ttl_sec and _app_cache[1]:
        return _app_cache[1]

    apps: dict[str, str] = dict(_BUILTIN_ALIASES)
    roots = [
        Path(os.environ.get("PROGRAMDATA", r"C:\ProgramData")) / "Microsoft" / "Windows" / "Start Menu" / "Programs",
        Path(os.environ.get("APPDATA", "")) / "Microsoft" / "Windows" / "Start Menu" / "Programs",
        Path.home() / "Desktop",
    ]
    for root in roots:
        if not root.exists():
            continue
        try:
            for item in root.rglob("*"):
                if item.suffix.lower() in (".lnk", ".url"):
                    name = item.stem.strip().lower()
                    if name and "uninstall" not in name and "readme" not in name:
                        apps.setdefault(name, str(item))
        except Exception:
            continue

    _app_cache = (now, apps)
    return apps


def launch_app_sync(query: str) -> tuple[bool, str]:
    q = query.strip().lower()
    if not q:
        return False, "Empty app name."
    apps = scan_installed_apps()

    target: str | None = apps.get(q)
    matched_name = q

    if target is None:
        # Substring match
        for name, path in apps.items():
            if q in name or name in q:
                target = path
                matched_name = name
                break

    if target is None:
        matches = difflib.get_close_matches(q, list(apps.keys()), n=1, cutoff=0.55)
        if matches:
            matched_name = matches[0]
            target = apps[matched_name]

    if target is None:
        return False, f"No installed Windows app matched '{query}'. Try pc_list_apps to inspect available apps."

    try:
        if sys.platform == "win32":
            if target.endswith((":", "/main")) or target.startswith(("ms-", "spotify:", "steam:")):
                os.startfile(target)  # type: ignore[attr-defined]
            elif Path(target).exists():
                os.startfile(target)  # type: ignore[attr-defined]
            else:
                subprocess.Popen(
                    ["cmd", "/c", "start", "", target],
                    creationflags=subprocess.CREATE_NO_WINDOW,
                )
        return True, f"Launched {matched_name} on PC."
    except Exception as exc:
        return False, f"Failed to launch '{matched_name}': {exc}"


# --- Win32 Window Enumeration & Control ---

_SW_RESTORE = 9
_SW_MINIMIZE = 6
_SW_MAXIMIZE = 3
_WM_CLOSE = 0x0010


def list_visible_windows_sync() -> list[dict[str, Any]]:
    if sys.platform != "win32":
        return []
    user32 = ctypes.windll.user32
    windows: list[dict[str, Any]] = []

    EnumWindowsProc = ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.wintypes.HWND, ctypes.wintypes.LPARAM)

    def _cb(hwnd: int, _lparam: int) -> bool:
        if not user32.IsWindowVisible(hwnd):
            return True
        length = user32.GetWindowTextLengthW(hwnd)
        if length <= 0:
            return True
        buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, buf, length + 1)
        title = buf.value.strip()
        if not title or title in ("Program Manager", "Settings", "Windows Input Experience"):
            return True
        pid = ctypes.wintypes.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        windows.append({"hwnd": int(hwnd), "title": title, "pid": int(pid.value)})
        return True

    user32.EnumWindows(EnumWindowsProc(_cb), 0)
    return windows[:40]


def _force_foreground_window(hwnd: int) -> None:
    """Reliably brings a window to the foreground on Windows 10/11 even from a background helper process."""
    if sys.platform != "win32":
        return
    user32 = ctypes.windll.user32
    kernel32 = ctypes.windll.kernel32
    fg_hwnd = user32.GetForegroundWindow()
    cur_tid = kernel32.GetCurrentThreadId()
    fg_tid = user32.GetWindowThreadProcessId(fg_hwnd, None) if fg_hwnd else 0
    attached = False
    try:
        if fg_tid and fg_tid != cur_tid:
            attached = bool(user32.AttachThreadInput(cur_tid, fg_tid, True))
        # Brief synthetic Alt key release satisfies Windows Foreground Lock checks cleanly
        user32.keybd_event(0x12, 0, 0x0002, 0)
        user32.BringWindowToTop(hwnd)
        user32.SetForegroundWindow(hwnd)
    except Exception:
        user32.SetForegroundWindow(hwnd)
    finally:
        if attached:
            try:
                user32.AttachThreadInput(cur_tid, fg_tid, False)
            except Exception:
                pass


def control_window_sync(title_query: str, action: str) -> tuple[bool, str]:
    if sys.platform != "win32":
        return False, "Window control only supported on Windows."
    user32 = ctypes.windll.user32
    q = title_query.strip().lower()
    windows = list_visible_windows_sync()
    match = next((w for w in windows if q in w["title"].lower()), None)
    if match is None and windows:
        titles = [w["title"].lower() for w in windows]
        close = difflib.get_close_matches(q, titles, n=1, cutoff=0.45)
        if close:
            match = next(w for w in windows if w["title"].lower() == close[0])
    if match is None:
        return False, f"No open window matched '{title_query}'."

    hwnd = match["hwnd"]
    title = match["title"]
    act = action.strip().lower()

    if act == "focus":
        user32.ShowWindow(hwnd, _SW_RESTORE)
        _force_foreground_window(hwnd)
        return True, f"Focused window '{title}'."
    if act == "minimize":
        user32.ShowWindow(hwnd, _SW_MINIMIZE)
        return True, f"Minimized '{title}'."
    if act == "maximize":
        user32.ShowWindow(hwnd, _SW_MAXIMIZE)
        _force_foreground_window(hwnd)
        return True, f"Maximized '{title}'."
    if act in ("snap_left", "snap_right"):
        user32.ShowWindow(hwnd, _SW_RESTORE)
        rect = ctypes.wintypes.RECT()
        # SPI_GETWORKAREA = 0x0030
        user32.SystemParametersInfoW(0x0030, 0, ctypes.byref(rect), 0)
        work_w = rect.right - rect.left
        work_h = rect.bottom - rect.top
        half_w = work_w // 2
        x = rect.left if act == "snap_left" else rect.left + half_w
        user32.MoveWindow(hwnd, x, rect.top, half_w, work_h, True)
        _force_foreground_window(hwnd)
        side = "left" if act == "snap_left" else "right"
        return True, f"Snapped '{title}' to the {side} half of the screen."
    if act == "close":
        user32.PostMessageW(hwnd, _WM_CLOSE, 0, 0)
        return True, f"Requested close for window '{title}'."
    return False, f"Unknown window action '{action}'."


class PcListAppsTool(JarvisTool):
    spec = ToolSpec(
        name="pc_list_apps",
        description="Lists installed Windows apps discovered from the Start Menu and common aliases (optional filter query).",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("filter", "string", "Optional keyword to filter app names.")],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        flt = str(args.get("filter") or "").strip().lower()
        apps = await asyncio.to_thread(scan_installed_apps)
        names = sorted(k for k in apps.keys() if not flt or flt in k)
        if not names:
            return ToolResult.ok(f"No installed apps matched '{flt}'.")
        return ToolResult.ok("Installed apps: " + ", ".join(names[:45]))


class PcLaunchAppTool(JarvisTool):
    spec = ToolSpec(
        name="pc_launch_app",
        description="Launches an application installed on this Windows laptop (e.g. Spotify, VS Code, Chrome, Discord, Steam, Calculator, Terminal).",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("app_name", "string", "Name of the Windows app to launch.", required=True)],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        q = str(args.get("app_name") or "").strip()
        ok, msg = await asyncio.to_thread(launch_app_sync, q)
        if ok:
            mark_app_navigation()
            await asyncio.sleep(0.55)
        return ToolResult(success=ok, output=msg)


class PcListWindowsTool(JarvisTool):
    spec = ToolSpec(
        name="pc_list_windows",
        description="Lists currently open desktop windows on this Windows laptop.",
        risk_level=RiskLevel.SAFE,
        params=[],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        wins = await asyncio.to_thread(list_visible_windows_sync)
        if not wins:
            return ToolResult.ok("No visible application windows found.")
        lines = [f"- {w['title']}" for w in wins[:25]]
        return ToolResult.ok("Open windows:\n" + "\n".join(lines), data={"windows": wins})


class PcWindowControlTool(JarvisTool):
    spec = ToolSpec(
        name="pc_window_control",
        description="Controls an open desktop window: focus, minimize, maximize, snap_left, snap_right, or close.",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("window_title", "string", "Partial title or app name of the open window.", required=True),
            ToolParam(
                "action",
                "string",
                "Action to apply to the window.",
                required=True,
                enum=["focus", "minimize", "maximize", "snap_left", "snap_right", "close"],
            ),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        title = str(args.get("window_title") or "").strip()
        action = str(args.get("action") or "").strip().lower()
        ok, msg = await asyncio.to_thread(control_window_sync, title, action)
        return ToolResult(success=ok, output=msg)


def app_window_tools() -> list[JarvisTool]:
    return [PcListAppsTool(), PcLaunchAppTool(), PcListWindowsTool(), PcWindowControlTool()]
