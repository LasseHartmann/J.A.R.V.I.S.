"""Core Windows 11 system controls: URLs, media keys, WASAPI volume, display brightness, lock, power, toast."""

from __future__ import annotations

import asyncio
import ctypes
import subprocess
import sys
import webbrowser
from typing import Any

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .windows_vision import mark_app_navigation

# Win32 Virtual-Key codes
_VK_MEDIA_NEXT = 0xB0
_VK_MEDIA_PREV = 0xB1
_VK_MEDIA_STOP = 0xB2
_VK_MEDIA_PLAY_PAUSE = 0xB3
_VK_VOLUME_MUTE = 0xAD
_VK_VOLUME_DOWN = 0xAE
_VK_VOLUME_UP = 0xAF
_KEYEVENTF_KEYUP = 0x0002


def _send_vk(vk: int) -> None:
    if sys.platform != "win32":
        return
    user32 = ctypes.windll.user32
    user32.keybd_event(vk, 0, 0, 0)
    user32.keybd_event(vk, 0, _KEYEVENTF_KEYUP, 0)


def _set_master_volume_sync(level_pct: int | None, mute: bool | None) -> str:
    if sys.platform != "win32":
        return "Volume control only supported on Windows."
    try:
        import comtypes
        from pycaw.pycaw import AudioUtilities, IAudioEndpointVolume

        comtypes.CoInitialize()
        try:
            devices = AudioUtilities.GetSpeakers()
            if hasattr(devices, "EndpointVolume"):
                volume = devices.EndpointVolume
            else:
                interface = devices.Activate(IAudioEndpointVolume._iid_, comtypes.CLSCTX_ALL, None)
                volume = ctypes.cast(interface, ctypes.POINTER(IAudioEndpointVolume))
            if mute is not None:
                volume.SetMute(1 if mute else 0, None)
            if level_pct is not None:
                clamped = max(0, min(100, int(level_pct)))
                volume.SetMasterVolumeLevelScalar(clamped / 100.0, None)
                if clamped > 0 and mute is None:
                    volume.SetMute(0, None)
            cur_pct = int(round(volume.GetMasterVolumeLevelScalar() * 100.0))
            is_muted = bool(volume.GetMute())
            return f"PC master volume is now {cur_pct}% ({'muted' if is_muted else 'unmuted'})."
        finally:
            comtypes.CoUninitialize()
    except Exception as exc:
        # Fallback to media key taps if COM audio endpoint is busy
        if mute is True:
            _send_vk(_VK_VOLUME_MUTE)
            return "Toggled PC mute."
        return f"Failed to adjust PC volume via WASAPI: {exc}"


def _set_brightness_sync(level_pct: int) -> str:
    clamped = max(5, min(100, int(level_pct)))
    try:
        import screen_brightness_control as sbc

        sbc.set_brightness(clamped)
        return f"Display brightness set to {clamped}%."
    except Exception as exc:
        return f"Display brightness control is not supported on this monitor ({exc})."


def _show_windows_toast_sync(title: str, message: str) -> str:
    if sys.platform != "win32":
        return f"Notification: {title} - {message}"
    safe_t = title.replace("'", "''")[:80]
    safe_m = message.replace("'", "''")[:240]
    ps = (
        "Add-Type -AssemblyName System.Windows.Forms; "
        "$n = New-Object System.Windows.Forms.NotifyIcon; "
        "$n.Icon = [System.Drawing.SystemIcons]::Information; "
        "$n.Visible = $true; "
        f"$n.ShowBalloonTip(4000, '{safe_t}', '{safe_m}', [System.Windows.Forms.ToolTipIcon]::Info); "
        "Start-Sleep -Seconds 4; $n.Dispose()"
    )
    subprocess.Popen(
        ["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps],
        creationflags=subprocess.CREATE_NO_WINDOW,
    )
    return f"Notification shown on PC: {title}"


class PcOpenUrlTool(JarvisTool):
    spec = ToolSpec(
        name="pc_open_url",
        description="Opens a web URL in the default browser on this Windows PC (e.g. youtube.com, github.com).",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("url", "string", "The URL or domain to open (https:// added automatically if missing).", required=True)
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        raw = str(args.get("url") or "").strip()
        if not raw:
            return ToolResult.fail("Missing URL.")
        if not raw.startswith(("http://", "https://")):
            raw = "https://" + raw
        await asyncio.to_thread(webbrowser.open, raw)
        mark_app_navigation()
        return ToolResult.ok(f"Opened {raw} in your default browser.")


class PcMediaControlTool(JarvisTool):
    spec = ToolSpec(
        name="pc_media_control",
        description="Controls media playback on this Windows laptop (play_pause, next, previous, stop, volume_up, volume_down, mute).",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "command",
                "string",
                "Media command to send.",
                required=True,
                enum=["play_pause", "next", "previous", "stop", "volume_up", "volume_down", "mute"],
            )
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        cmd = str(args.get("command") or "").strip().lower()
        mapping = {
            "play_pause": _VK_MEDIA_PLAY_PAUSE,
            "play": _VK_MEDIA_PLAY_PAUSE,
            "pause": _VK_MEDIA_PLAY_PAUSE,
            "next": _VK_MEDIA_NEXT,
            "previous": _VK_MEDIA_PREV,
            "prev": _VK_MEDIA_PREV,
            "stop": _VK_MEDIA_STOP,
            "mute": _VK_VOLUME_MUTE,
            "volume_up": _VK_VOLUME_UP,
            "volume_down": _VK_VOLUME_DOWN,
        }
        vk = mapping.get(cmd)
        if vk is None:
            return ToolResult.fail(f"Unsupported media command '{cmd}'.")
        repeats = 3 if cmd in ("volume_up", "volume_down") else 1
        for _ in range(repeats):
            await asyncio.to_thread(_send_vk, vk)
        return ToolResult.ok(f"Sent media command '{cmd}' on PC.")


class PcSetVolumeTool(JarvisTool):
    spec = ToolSpec(
        name="pc_set_volume",
        description="Sets the exact Windows master speaker volume (0-100%) and/or mute state via WASAPI.",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("level", "integer", "Target volume percentage from 0 to 100."),
            ToolParam("mute", "boolean", "Set true to mute or false to unmute."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        level = args.get("level")
        mute = args.get("mute")
        if level is None and mute is None:
            return ToolResult.fail("Provide 'level' (0-100) and/or 'mute' (true/false).")
        msg = await asyncio.to_thread(
            _set_master_volume_sync,
            int(level) if level is not None else None,
            bool(mute) if mute is not None else None,
        )
        return ToolResult.ok(msg)


class PcSetBrightnessTool(JarvisTool):
    spec = ToolSpec(
        name="pc_set_brightness",
        description="Sets the display brightness percentage (5 to 100) on supported internal or DDC/CI monitors.",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("level", "integer", "Target display brightness from 5 to 100.", required=True)],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        level = args.get("level")
        if level is None:
            return ToolResult.fail("Missing 'level' parameter.")
        msg = await asyncio.to_thread(_set_brightness_sync, int(level))
        return ToolResult.ok(msg)


class PcNotifyTool(JarvisTool):
    spec = ToolSpec(
        name="pc_notify",
        description="Displays a native Windows desktop notification banner.",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("title", "string", "Notification title.", required=True),
            ToolParam("message", "string", "Notification body text.", required=True),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        title = str(args.get("title") or "J.A.R.V.I.S.").strip()
        message = str(args.get("message") or "").strip()
        msg = await asyncio.to_thread(_show_windows_toast_sync, title, message)
        return ToolResult.ok(msg)


class PcLockTool(JarvisTool):
    spec = ToolSpec(
        name="pc_lock",
        description="Locks the Windows workstation immediately.",
        risk_level=RiskLevel.SAFE,
        params=[],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        if sys.platform == "win32":
            ctypes.windll.user32.LockWorkStation()
        return ToolResult.ok("Workstation locked.")


class PcPowerActionTool(JarvisTool):
    spec = ToolSpec(
        name="pc_power_action",
        description="Puts the PC to sleep, restarts, or shuts down Windows. ALWAYS requires explicit user confirmation.",
        risk_level=RiskLevel.SENSITIVE,
        params=[
            ToolParam("action", "string", "Power action to perform.", required=True, enum=["sleep", "restart", "shutdown"])
        ],
    )

    def confirmation_summary(self, args: dict[str, Any]) -> str:
        act = str(args.get("action") or "sleep").lower()
        return f"put your PC to {act}" if act == "sleep" else f"{act} your Windows PC"

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        act = str(args.get("action") or "").strip().lower()
        if sys.platform != "win32":
            return ToolResult.fail("Power actions only supported on Windows.")
        if act == "sleep":
            ctypes.windll.powrprof.SetSuspendState(0, 1, 0)
            return ToolResult.ok("Putting Windows PC to sleep.")
        if act == "restart":
            subprocess.Popen(["shutdown", "/r", "/t", "5"], creationflags=subprocess.CREATE_NO_WINDOW)
            return ToolResult.ok("Restarting Windows in 5 seconds.")
        if act == "shutdown":
            subprocess.Popen(["shutdown", "/s", "/t", "5"], creationflags=subprocess.CREATE_NO_WINDOW)
            return ToolResult.ok("Shutting down Windows in 5 seconds.")
        return ToolResult.fail(f"Unknown power action '{act}'.")


class EndConversationTool(JarvisTool):
    spec = ToolSpec(
        name="end_conversation",
        description=(
            "Ends the current active voice conversation cleanly after your brief spoken sign-off so J.A.R.V.I.S. "
            "does not reopen the follow-up microphone. ALWAYS call this when the user indicates they are done, "
            "satisfied, thanking you to wrap up, or saying goodbye (e.g. 'that's it', 'that's all', "
            "'thank you Jarvis', 'thanks, I'm good', 'danke', 'das war's', 'fertig', 'alles klar, danke', 'tschüss'). "
            "After calling this tool, deliver a brief polite sign-off and the session will close automatically."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "farewell_reason",
                "string",
                "Optional short reason for ending the conversation (e.g. 'user_done', 'gratitude', 'goodbye').",
                required=False,
            )
        ],
    )

    def requires_confirmation(self, args: dict[str, Any], safety_mode: str = "AUTONOMOUS") -> tuple[bool, str]:
        return False, ""

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        if ctx.orchestrator is not None and hasattr(ctx.orchestrator, "request_end_conversation"):
            ctx.orchestrator.request_end_conversation()
        return ToolResult.ok("Conversation marked to end cleanly after your brief sign-off.")


def core_windows_tools() -> list[JarvisTool]:
    return [
        EndConversationTool(),
        PcOpenUrlTool(),
        PcMediaControlTool(),
        PcSetVolumeTool(),
        PcSetBrightnessTool(),
        PcNotifyTool(),
        PcLockTool(),
        PcPowerActionTool(),
    ]
