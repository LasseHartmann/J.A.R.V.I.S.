"""Universal live Windows 10/11 PC telemetry (CPU, RAM, NVIDIA/AMD/Intel GPU, battery/AC, active window, idle state)."""

from __future__ import annotations

import asyncio
import ctypes
import ctypes.wintypes
import json
import os
import platform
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
_wmi_gpu_cache: tuple[float, dict[str, Any] | None] = (0.0, None)
_has_nvidia_smi: bool | None = None


def _query_wmi_gpu(ttl_sec: float = 120.0) -> dict[str, Any] | None:
    """Universal Windows GPU detector (AMD Radeon, Intel Arc/Iris/UHD, Qualcomm, NVIDIA fallback)."""
    global _wmi_gpu_cache
    if sys.platform != "win32":
        return None
    now = time.monotonic()
    if now - _wmi_gpu_cache[0] < ttl_sec and _wmi_gpu_cache[0] > 0.0:
        return _wmi_gpu_cache[1]
    try:
        ps = (
            "$g = Get-CimInstance Win32_VideoController -ErrorAction SilentlyContinue | "
            "Where-Object { $_.Name -and $_.Name -notmatch 'Microsoft Basic|Remote Desktop|Citrix|Virtual' } | "
            "Select-Object Name, AdapterRAM; "
            "if ($g) { @($g) | ConvertTo-Json -Compress }"
        )
        out = subprocess.check_output(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", ps],
            stderr=subprocess.DEVNULL,
            timeout=4.0,
            creationflags=subprocess.CREATE_NO_WINDOW,
        ).decode("utf-8", errors="ignore").strip()
        if out:
            parsed = json.loads(out)
            items = [parsed] if isinstance(parsed, dict) else (parsed if isinstance(parsed, list) else [])
            if items:
                # Prefer discrete GPU (NVIDIA / AMD / Radeon / Arc) when multiple adapters exist
                def _score(item: dict[str, Any]) -> tuple[int, int]:
                    n = str(item.get("Name") or "").lower()
                    discrete = 1 if any(k in n for k in ("nvidia", "geforce", "rtx", "gtx", "radeon", "rx ", "arc")) else 0
                    ram = int(item.get("AdapterRAM") or 0)
                    return (discrete, ram)

                best = max(items, key=_score)
                name = str(best.get("Name") or "GPU").strip()
                ram_bytes = int(best.get("AdapterRAM") or 0)
                vram_total_mb = int(ram_bytes // (1024 * 1024)) if ram_bytes > 0 else None
                info: dict[str, Any] = {
                    "name": name,
                    "temp_c": None,
                    "load_pct": None,
                    "vram_used_mb": None,
                    "vram_total_mb": vram_total_mb,
                }
                _wmi_gpu_cache = (now, info)
                return info
    except Exception:
        pass
    _wmi_gpu_cache = (now, None)
    return None


def query_gpu_info(ttl_sec: float = 4.0) -> dict[str, Any] | None:
    """Queries live GPU telemetry (NVIDIA via nvidia-smi, or AMD/Intel/other via Windows CIM)."""
    global _gpu_cache, _has_nvidia_smi
    now = time.monotonic()
    if now - _gpu_cache[0] < ttl_sec and _gpu_cache[0] > 0.0:
        return _gpu_cache[1]

    if _has_nvidia_smi is not False:
        try:
            creationflags = subprocess.CREATE_NO_WINDOW if sys.platform == "win32" else 0
            out = subprocess.check_output(
                [
                    "nvidia-smi",
                    "--query-gpu=name,temperature.gpu,utilization.gpu,memory.used,memory.total",
                    "--format=csv,noheader,nounits",
                ],
                stderr=subprocess.DEVNULL,
                timeout=2.5,
                creationflags=creationflags,
            ).decode("utf-8", errors="ignore").strip()
            if out:
                first = out.splitlines()[0]
                parts = [p.strip() for p in first.split(",")]
                if len(parts) >= 5:
                    _has_nvidia_smi = True
                    info = {
                        "name": parts[0],
                        "temp_c": int(float(parts[1])),
                        "load_pct": int(float(parts[2])),
                        "vram_used_mb": int(float(parts[3])),
                        "vram_total_mb": int(float(parts[4])),
                    }
                    _gpu_cache = (now, info)
                    return info
        except FileNotFoundError:
            _has_nvidia_smi = False
        except Exception:
            pass

    wmi_info = _query_wmi_gpu()
    _gpu_cache = (now, wmi_info)
    return wmi_info


# Backward-compatible alias
query_nvidia_gpu = query_gpu_info


def collect_telemetry() -> dict[str, Any]:
    cpu_pct = round(psutil.cpu_percent(interval=None), 1)
    vm = psutil.virtual_memory()
    sys_drive = (os.environ.get("SystemDrive") or "C:") + "\\" if sys.platform == "win32" else "/"
    disk = psutil.disk_usage(sys_drive)
    batt = psutil.sensors_battery()
    gpu = query_gpu_info()
    active_win = get_foreground_window_title()
    form_factor = "laptop" if batt is not None else "desktop"

    from . import windows_vision

    desktop_interactive = windows_vision.is_desktop_interactive()

    return {
        "os": f"{platform.system()} {platform.release()}",
        "form_factor": form_factor,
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
        "desktop_interactive": desktop_interactive,
    }


def telemetry_summary_line() -> str:
    t = collect_telemetry()
    parts = [
        f"CPU {t['cpu_pct']}%",
        f"RAM {t['ram_used_gb']}/{t['ram_total_gb']} GB ({t['ram_pct']}%)",
    ]
    if t.get("gpu"):
        g = t["gpu"]
        if g.get("temp_c") is not None and g.get("load_pct") is not None:
            vram = f" VRAM {g['vram_used_mb']}/{g['vram_total_mb']} MB" if g.get("vram_total_mb") else ""
            parts.append(f"{g['name']} {g['temp_c']}°C load {g['load_pct']}%{vram}")
        else:
            vram = f" ({g['vram_total_mb']} MB VRAM)" if g.get("vram_total_mb") else ""
            parts.append(f"GPU {g['name']}{vram}")
    if t.get("battery_pct") is not None:
        plug = "charging" if t["battery_charging"] else "battery"
        parts.append(f"Battery {t['battery_pct']}% ({plug})")
    else:
        parts.append("Power: AC (Desktop)")
    if t.get("active_window"):
        parts.append(f"Active window: {t['active_window'][:60]}")
    return " | ".join(parts)


class PcGetTelemetryTool(JarvisTool):
    spec = ToolSpec(
        name="pc_get_telemetry",
        description=(
            "Returns live Windows PC telemetry: CPU load, RAM usage, GPU details (NVIDIA/AMD/Intel), "
            "battery percentage & charging state (or AC desktop power), system drive free space, and active window."
        ),
        risk_level=RiskLevel.SAFE,
        params=[],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        t = await asyncio.to_thread(collect_telemetry)
        return ToolResult.ok(telemetry_summary_line(), data=t)
