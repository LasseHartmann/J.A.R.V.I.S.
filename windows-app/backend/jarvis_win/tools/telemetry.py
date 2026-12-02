"""Live Windows 11 laptop telemetry (i5-11400H CPU, RAM, RTX 3050 GPU, battery, active window, idle state)."""

from __future__ import annotations

import asyncio
import ctypes
import ctypes.wintypes
import subprocess
import sys
import time
from typing import Any

import psutil

from .base import JarvisTool, RiskLevel, ToolContext, ToolResult, ToolSpec


class _LastInputInfo(ctypes.Structure):
    _fields_ = [("cbSize", ctypes.wintypes.UINT), ("dwTime", ctypes.wintypes.DWORD)]


def get_idle_seconds() -> float:
    """Returns seconds since last keyboard/mouse input on Windows."""
    if sys.platform != "win32":
        return 0.0
    try:
        lii = _LastInputInfo()
        lii.cbSize = ctypes.sizeof(_LastInputInfo)
        if ctypes.windll.user32.GetLastInputInfo(ctypes.byref(lii)):
            tick = ctypes.windll.kernel32.GetTickCount()
            elapsed_ms = (tick - lii.dwTime) & 0xFFFFFFFF
            return elapsed_ms / 1000.0
    except Exception:
        pass
    return 999.0


def is_screen_unlocked() -> bool:
    """Returns True if the interactive desktop is unlocked (not LockApp / screensaver)."""
    if sys.platform != "win32":
        return True
    try:
        user32 = ctypes.windll.user32
        hwnd = user32.GetForegroundWindow()
        if not hwnd:
            return False
        title = get_foreground_window_title().lower()
        if "lock screen" in title or "windows default lock screen" in title:
            return False
        hdesk = user32.OpenInputDesktop(0, False, 0x0001)
        if not hdesk:
            return False
        user32.CloseDesktop(hdesk)
        return True
    except Exception:
        return True


def get_foreground_window_title() -> str:
    if sys.platform != "win32":
        return ""
    try:
        user32 = ctypes.windll.user32
        hwnd = user32.GetForegroundWindow()
        if not hwnd:
            return ""
        length = user32.GetWindowTextLengthW(hwnd)
        if length <= 0:
            return ""
        buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, buf, length + 1)
        return buf.value.strip()
    except Exception:
        return ""


_gpu_cache: tuple[float, dict[str, Any] | None] = (0.0, None)


def query_nvidia_gpu(ttl_sec: float = 4.0) -> dict[str, Any] | None:
    """Queries NVIDIA GPU (e.g. RTX 3050 Laptop GPU) via nvidia-smi with short cache."""
    global _gpu_cache
    now = time.monotonic()
    if now - _gpu_cache[0] < ttl_sec:
        return _gpu_cache[1]
    try:
        startupinfo = None
        creationflags = 0
        if sys.platform == "win32":
            creationflags = subprocess.CREATE_NO_WINDOW
        out = subprocess.check_output(
            [
                "nvidia-smi",
                "--query-gpu=name,temperature.gpu,utilization.gpu,memory.used,memory.total",
                "--format=csv,noheader,nounits",
            ],
            stderr=subprocess.DEVNULL,
            timeout=2.5,
            creationflags=creationflags,
            startupinfo=startupinfo,
        ).decode("utf-8", errors="ignore").strip()
        if not out:
            _gpu_cache = (now, None)
            return None
        first = out.splitlines()[0]
        parts = [p.strip() for p in first.split(",")]
        if len(parts) >= 5:
            info = {
                "name": parts[0],
                "temp_c": int(float(parts[1])),
                "load_pct": int(float(parts[2])),
                "vram_used_mb": int(float(parts[3])),
                "vram_total_mb": int(float(parts[4])),
            }
            _gpu_cache = (now, info)
            return info
    except Exception:
        pass
    _gpu_cache = (now, None)
    return None


def collect_telemetry() -> dict[str, Any]:
    cpu_pct = round(psutil.cpu_percent(interval=None), 1)
    vm = psutil.virtual_memory()
    disk = psutil.disk_usage("C:\\" if sys.platform == "win32" else "/")
    batt = psutil.sensors_battery()
    gpu = query_nvidia_gpu()
    active_win = get_foreground_window_title()

    return {
        "cpu_pct": cpu_pct,
        "cpu_cores": psutil.cpu_count(logical=True) or 0,
        "ram_used_gb": round(vm.used / (1024**3), 1),
        "ram_total_gb": round(vm.total / (1024**3), 1),
        "ram_pct": round(vm.percent, 1),
        "disk_free_gb": round(disk.free / (1024**3), 1),
        "disk_pct": round(disk.percent, 1),
        "battery_pct": int(round(batt.percent)) if batt is not None else None,
        "battery_charging": bool(batt.power_plugged) if batt is not None else None,
        "gpu": gpu,
        "active_window": active_win,
        "idle_seconds": round(get_idle_seconds(), 1),
        "unlocked": is_screen_unlocked(),
    }


def telemetry_summary_line() -> str:
    t = collect_telemetry()
    parts = [
        f"CPU {t['cpu_pct']}%",
        f"RAM {t['ram_used_gb']}/{t['ram_total_gb']} GB ({t['ram_pct']}%)",
    ]
    if t.get("gpu"):
        g = t["gpu"]
        parts.append(
            f"{g['name']} {g['temp_c']}°C load {g['load_pct']}% VRAM {g['vram_used_mb']}/{g['vram_total_mb']} MB"
        )
    if t.get("battery_pct") is not None:
        plug = "charging" if t["battery_charging"] else "battery"
        parts.append(f"Battery {t['battery_pct']}% ({plug})")
    if t.get("active_window"):
        parts.append(f"Active window: {t['active_window'][:60]}")
    return " | ".join(parts)


class PcGetTelemetryTool(JarvisTool):
    spec = ToolSpec(
        name="pc_get_telemetry",
        description=(
            "Returns live Windows 11 laptop telemetry: CPU load, RAM usage, NVIDIA GPU temperature/load/VRAM, "
            "battery percentage & charging state, C: drive free space, and current foreground window."
        ),
        risk_level=RiskLevel.SAFE,
        params=[],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        t = await asyncio.to_thread(collect_telemetry)
        return ToolResult.ok(telemetry_summary_line(), data=t)
