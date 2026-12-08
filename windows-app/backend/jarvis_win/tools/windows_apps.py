"""Windows 11 Start Menu App Indexer/Launcher and Multi-Monitor Win32 Window Manager (focus, restore, minimize, maximize, move, resize, half & quadrant snaps, close)."""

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
from .windows_vision import _describe_monitors, mark_app_navigation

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


# --- Win32 Window Enumeration & Multi-Monitor Control ---

_SW_RESTORE = 9
_SW_MINIMIZE = 6
_SW_MAXIMIZE = 3
_WM_CLOSE = 0x0010
_MONITOR_DEFAULTTONULL = 0
_MONITOR_DEFAULTTONEAREST = 2

WINDOW_CONTROL_ACTIONS: tuple[str, ...] = (
    "focus",
    "restore",
    "minimize",
    "maximize",
    "move_to_monitor",
    "move_resize",
    "snap_left",
    "snap_right",
    "snap_top",
    "snap_bottom",
    "snap_top_left",
    "snap_top_right",
    "snap_bottom_left",
    "snap_bottom_right",
    "center",
    "close",
)


class _MonitorInfo(ctypes.Structure):
    _fields_ = [
        ("cbSize", ctypes.wintypes.DWORD),
        ("rcMonitor", ctypes.wintypes.RECT),
        ("rcWork", ctypes.wintypes.RECT),
        ("dwFlags", ctypes.wintypes.DWORD),
    ]


def _select_described_monitor(raw_monitors: list[dict[str, Any]], monitor_selector: str | None) -> dict[str, Any]:
    phys = _describe_monitors(raw_monitors)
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
    return chosen


def _get_work_area_for_hmonitor(hmon: int) -> tuple[int, int, int, int] | None:
    if sys.platform != "win32" or not hmon:
        return None
    try:
        user32 = ctypes.windll.user32
        mi = _MonitorInfo()
        mi.cbSize = ctypes.sizeof(_MonitorInfo)
        user32.GetMonitorInfoW.argtypes = [ctypes.wintypes.HMONITOR, ctypes.POINTER(_MonitorInfo)]
        user32.GetMonitorInfoW.restype = ctypes.wintypes.BOOL
        if user32.GetMonitorInfoW(hmon, ctypes.byref(mi)):
            rc = mi.rcWork
            w = int(rc.right - rc.left)
            h = int(rc.bottom - rc.top)
            if w > 0 and h > 0:
                return (int(rc.left), int(rc.top), w, h)
    except Exception:
        pass
    return None


def _resolve_monitor_work_area_sync(
    monitor: str | None = None,
    hwnd: int | None = None,
) -> tuple[int, int, int, int, str]:
    """
    Resolves the exact target monitor's work area (left, top, width, height, label).
    Uses mss + _describe_monitors for explicit monitor selectors (including negative-X monitors),
    or MonitorFromWindow for the window's current monitor when 'monitor' is omitted.
    """
    mon_sel = str(monitor or "").strip()
    if mon_sel:
        try:
            import mss

            mss_cls = getattr(mss, "MSS", mss.mss)
            with mss_cls() as sct:
                chosen = _select_described_monitor(sct.monitors, mon_sel)
            ml = int(chosen["left"])
            mt = int(chosen["top"])
            mw = int(chosen["width"])
            mh = int(chosen["height"])
            label = str(chosen["label"])
            # Refine to taskbar-adjusted rcWork when this monitor exists on the live Win32 desktop
            if sys.platform == "win32":
                try:
                    user32 = ctypes.windll.user32
                    user32.MonitorFromPoint.argtypes = [ctypes.wintypes.POINT, ctypes.wintypes.DWORD]
                    user32.MonitorFromPoint.restype = ctypes.wintypes.HMONITOR
                    cx, cy = ml + mw // 2, mt + mh // 2
                    hmon = user32.MonitorFromPoint(ctypes.wintypes.POINT(cx, cy), _MONITOR_DEFAULTTONULL)
                    if hmon:
                        mi = _MonitorInfo()
                        mi.cbSize = ctypes.sizeof(_MonitorInfo)
                        user32.GetMonitorInfoW.argtypes = [ctypes.wintypes.HMONITOR, ctypes.POINTER(_MonitorInfo)]
                        user32.GetMonitorInfoW.restype = ctypes.wintypes.BOOL
                        if user32.GetMonitorInfoW(hmon, ctypes.byref(mi)):
                            rm = mi.rcMonitor
                            if int(rm.left) == ml and int(rm.top) == mt and int(rm.right - rm.left) == mw and int(rm.bottom - rm.top) == mh:
                                rw = mi.rcWork
                                return (int(rw.left), int(rw.top), int(rw.right - rw.left), int(rw.bottom - rw.top), label)
                except Exception:
                    pass
            return (ml, mt, mw, mh, label)
        except Exception:
            pass

    if sys.platform == "win32":
        user32 = ctypes.windll.user32
        if hwnd:
            try:
                user32.MonitorFromWindow.argtypes = [ctypes.wintypes.HWND, ctypes.wintypes.DWORD]
                user32.MonitorFromWindow.restype = ctypes.wintypes.HMONITOR
                hmon = user32.MonitorFromWindow(hwnd, _MONITOR_DEFAULTTONEAREST)
                wa = _get_work_area_for_hmonitor(hmon)
                if wa is not None:
                    return (wa[0], wa[1], wa[2], wa[3], "current monitor")
            except Exception:
                pass
        rect = ctypes.wintypes.RECT()
        if user32.SystemParametersInfoW(0x0030, 0, ctypes.byref(rect), 0):
            return (int(rect.left), int(rect.top), int(rect.right - rect.left), int(rect.bottom - rect.top), "primary monitor")
    return (0, 0, 1920, 1040, "primary monitor")


def compute_window_rect_for_action(
    action: str,
    work_area: tuple[int, int, int, int],
    current_rect: tuple[int, int, int, int] | None = None,
    x: float | None = None,
    y: float | None = None,
    width: float | None = None,
    height: float | None = None,
    normalized: bool = False,
) -> tuple[int, int, int, int]:
    """
    Pure-math window placement calculator returning (left, top, width, height) in virtual-desktop pixels
    for half snaps, quadrant snaps, center, move_to_monitor, and move_resize.
    """
    wl, wt, ww, wh = (int(work_area[0]), int(work_area[1]), max(320, int(work_area[2])), max(240, int(work_area[3])))
    half_w = ww // 2
    rem_w = ww - half_w
    half_h = wh // 2
    rem_h = wh - half_h
    act = (action or "").strip().lower()

    if act == "snap_left":
        return (wl, wt, half_w, wh)
    if act == "snap_right":
        return (wl + half_w, wt, rem_w, wh)
    if act == "snap_top":
        return (wl, wt, ww, half_h)
    if act == "snap_bottom":
        return (wl, wt + half_h, ww, rem_h)
    if act == "snap_top_left":
        return (wl, wt, half_w, half_h)
    if act == "snap_top_right":
        return (wl + half_w, wt, rem_w, half_h)
    if act == "snap_bottom_left":
        return (wl, wt + half_h, half_w, rem_h)
    if act == "snap_bottom_right":
        return (wl + half_w, wt + half_h, rem_w, rem_h)

    cur_l, cur_t, cur_w, cur_h = current_rect if current_rect else (wl + int(ww * 0.14), wt + int(wh * 0.12), int(ww * 0.72), int(wh * 0.76))
    cur_w = max(240, int(cur_w))
    cur_h = max(180, int(cur_h))

    if act == "center":
        if width is not None:
            nw = max(160, int(round(ww * max(50.0, min(1000.0, float(width))) / 1000.0)) if normalized else int(round(float(width))))
        else:
            nw = min(cur_w, max(320, ww - 40))
        if height is not None:
            nh = max(120, int(round(wh * max(50.0, min(1000.0, float(height))) / 1000.0)) if normalized else int(round(float(height))))
        else:
            nh = min(cur_h, max(240, wh - 40))
        return (wl + max(0, (ww - nw) // 2), wt + max(0, (wh - nh) // 2), nw, nh)

    if act == "move_to_monitor":
        if width is not None:
            nw = max(160, int(round(ww * max(50.0, min(1000.0, float(width))) / 1000.0)) if normalized else int(round(float(width))))
        else:
            nw = min(cur_w, ww)
        if height is not None:
            nh = max(120, int(round(wh * max(50.0, min(1000.0, float(height))) / 1000.0)) if normalized else int(round(float(height))))
        else:
            nh = min(cur_h, wh)
        if x is not None:
            nx = wl + int(round(ww * max(0.0, min(1000.0, float(x))) / 1000.0)) if normalized else int(round(float(x)))
        else:
            nx = wl + max(0, (ww - nw) // 2)
        if y is not None:
            ny = wt + int(round(wh * max(0.0, min(1000.0, float(y))) / 1000.0)) if normalized else int(round(float(y)))
        else:
            ny = wt + max(0, (wh - nh) // 2)
        return (nx, ny, nw, nh)

    # move_resize
    if normalized:
        nx = wl + int(round(ww * max(0.0, min(1000.0, float(x))) / 1000.0)) if x is not None else cur_l
        ny = wt + int(round(wh * max(0.0, min(1000.0, float(y))) / 1000.0)) if y is not None else cur_t
        nw = max(160, int(round(ww * max(50.0, min(1000.0, float(width))) / 1000.0))) if width is not None else cur_w
        nh = max(120, int(round(wh * max(50.0, min(1000.0, float(height))) / 1000.0))) if height is not None else cur_h
    else:
        nx = int(round(float(x))) if x is not None else cur_l
        ny = int(round(float(y))) if y is not None else cur_t
        nw = max(160, int(round(float(width)))) if width is not None else cur_w
        nh = max(120, int(round(float(height)))) if height is not None else cur_h
    return (nx, ny, nw, nh)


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


def control_window_sync(
    title_query: str,
    action: str,
    monitor: str | None = None,
    x: float | None = None,
    y: float | None = None,
    width: float | None = None,
    height: float | None = None,
) -> tuple[bool, str]:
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
    mon_str = str(monitor or "").strip() or None

    def _current_rect() -> tuple[int, int, int, int] | None:
        r = ctypes.wintypes.RECT()
        if user32.GetWindowRect(hwnd, ctypes.byref(r)):
            w0 = int(r.right - r.left)
            h0 = int(r.bottom - r.top)
            if w0 > 0 and h0 > 0:
                return (int(r.left), int(r.top), w0, h0)
        return None

    if act == "focus":
        user32.ShowWindow(hwnd, _SW_RESTORE)
        _force_foreground_window(hwnd)
        return True, f"Focused window '{title}'."
    if act == "restore":
        user32.ShowWindow(hwnd, _SW_RESTORE)
        _force_foreground_window(hwnd)
        return True, f"Restored window '{title}'."
    if act == "minimize":
        user32.ShowWindow(hwnd, _SW_MINIMIZE)
        return True, f"Minimized '{title}'."
    if act == "maximize":
        if mon_str:
            wl, wt, ww, wh, desc = _resolve_monitor_work_area_sync(mon_str, hwnd)
            user32.ShowWindow(hwnd, _SW_RESTORE)
            user32.MoveWindow(hwnd, wl + 40, wt + 40, max(400, ww - 80), max(300, wh - 80), True)
            user32.ShowWindow(hwnd, _SW_MAXIMIZE)
            _force_foreground_window(hwnd)
            return True, f"Maximized '{title}' on {desc}."
        user32.ShowWindow(hwnd, _SW_MAXIMIZE)
        _force_foreground_window(hwnd)
        return True, f"Maximized '{title}'."
    if act == "close":
        user32.PostMessageW(hwnd, _WM_CLOSE, 0, 0)
        return True, f"Requested close for window '{title}'."

    if act in (
        "move_to_monitor",
        "move_resize",
        "snap_left",
        "snap_right",
        "snap_top",
        "snap_bottom",
        "snap_top_left",
        "snap_top_right",
        "snap_bottom_left",
        "snap_bottom_right",
        "center",
    ):
        if act == "move_to_monitor" and not mon_str:
            mon_str = "secondary"
        was_maximized = bool(user32.IsZoomed(hwnd)) if act == "move_to_monitor" else False
        user32.ShowWindow(hwnd, _SW_RESTORE)
        wl, wt, ww, wh, desc = _resolve_monitor_work_area_sync(mon_str, hwnd)
        cur = _current_rect()
        nx, ny, nw, nh = compute_window_rect_for_action(
            act,
            (wl, wt, ww, wh),
            current_rect=cur,
            x=x,
            y=y,
            width=width,
            height=height,
            normalized=bool(mon_str),
        )
        user32.MoveWindow(hwnd, nx, ny, nw, nh, True)
        if act == "move_to_monitor" and was_maximized and x is None and y is None and width is None and height is None:
            user32.ShowWindow(hwnd, _SW_MAXIMIZE)
        _force_foreground_window(hwnd)
        if act == "move_to_monitor":
            return True, f"Moved '{title}' to {desc} ({nx}, {ny}, {nw}x{nh})."
        if act == "move_resize":
            return True, f"Moved/resized '{title}' to ({nx}, {ny}, {nw}x{nh}) on {desc}."
        if act == "center":
            return True, f"Centered '{title}' on {desc} ({nx}, {ny}, {nw}x{nh})."
        return True, f"Snapped '{title}' ({act}) on {desc} ({nx}, {ny}, {nw}x{nh})."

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
        description=(
            "Controls and moves an open desktop window across ANY monitor: focus, restore, minimize, maximize, "
            "move_to_monitor, move_resize, center, half snaps (snap_left, snap_right, snap_top, snap_bottom), "
            "quadrant snaps (snap_top_left, snap_top_right, snap_bottom_left, snap_bottom_right), or close."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("window_title", "string", "Partial title or app name of the open window.", required=True),
            ToolParam(
                "action",
                "string",
                "Action to apply to the window.",
                required=True,
                enum=list(WINDOW_CONTROL_ACTIONS),
            ),
            ToolParam(
                "monitor",
                "string",
                "Optional target monitor ('left', 'right', 'primary', 'secondary', '1', '2'). When set, x/y/width/height use 0..1000 normalized coordinates on that monitor.",
            ),
            ToolParam("x", "number", "Optional window left coordinate (0..1000 on monitor if monitor is set, else virtual pixels)."),
            ToolParam("y", "number", "Optional window top coordinate (0..1000 on monitor if monitor is set, else virtual pixels)."),
            ToolParam("width", "number", "Optional window width (0..1000 on monitor if monitor is set, else pixels)."),
            ToolParam("height", "number", "Optional window height (0..1000 on monitor if monitor is set, else pixels)."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        title = str(args.get("window_title") or "").strip()
        action = str(args.get("action") or "").strip().lower()
        monitor = str(args.get("monitor") or "").strip() or None
        x = float(args["x"]) if args.get("x") is not None else None
        y = float(args["y"]) if args.get("y") is not None else None
        width = float(args["width"]) if args.get("width") is not None else None
        height = float(args["height"]) if args.get("height") is not None else None
        ok, msg = await asyncio.to_thread(control_window_sync, title, action, monitor, x, y, width, height)
        return ToolResult(success=ok, output=msg)


def app_window_tools() -> list[JarvisTool]:
    return [PcListAppsTool(), PcLaunchAppTool(), PcListWindowsTool(), PcWindowControlTool()]
