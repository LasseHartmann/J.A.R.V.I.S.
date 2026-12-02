"""
Laptop <-> Linked Android Smartphone power tools:
  - Status, loud Find-My-Phone locator alarm, and full cross-device directives
  - Instant Handoff (active PC browser URL -> Phone, turn-by-turn navigation -> Phone)
  - On-demand one-shot Clipboard Beam (to/from phone), Screenshot Beam, and File Beam
  - Remote Phone Camera Peek from PC
  - Gaming Mode quiet urgent-notification relay & phone Do Not Disturb coordination
"""

from __future__ import annotations

import asyncio
import base64
import mimetypes
import re
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .telemetry import get_foreground_window_title
from .windows_vision import capture_monitors_jpeg_sync, is_window_privacy_protected

_URL_RE = re.compile(r"^(?:https?://)?(?:[a-zA-Z0-9-]+\.)+[a-zA-Z]{2,}(?:/[^\s]*)?$")


def get_windows_clipboard_sync() -> str:
    if sys.platform != "win32":
        return ""
    try:
        out = subprocess.check_output(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", "Get-Clipboard -Raw"],
            stderr=subprocess.DEVNULL,
            timeout=3,
            creationflags=subprocess.CREATE_NO_WINDOW,
        ).decode("utf-8", errors="ignore")
        return out.strip()
    except Exception:
        return ""


def set_windows_clipboard_sync(text: str) -> bool:
    if sys.platform != "win32":
        return False
    try:
        proc = subprocess.Popen(
            ["clip.exe"], stdin=subprocess.PIPE, creationflags=subprocess.CREATE_NO_WINDOW
        )
        proc.communicate(text.encode("utf-16-le"), timeout=3)
        return proc.returncode == 0
    except Exception:
        return False


def get_active_browser_url_sync() -> str | None:
    """Reads the active URL from Chrome / Edge / Brave / Firefox / Opera via UI Automation address bar."""
    if sys.platform != "win32":
        return None
    import comtypes
    import uiautomation as auto

    comtypes.CoInitialize()
    try:
        win = auto.GetForegroundControl()
        if win is None:
            return None
        queue: list[tuple[Any, int]] = [(win, 0)]
        visited = 0
        while queue and visited < 350:
            ctrl, depth = queue.pop(0)
            visited += 1
            try:
                ctype = ctrl.ControlTypeName or ""
                name = (ctrl.Name or "").lower()
                if ctype == "EditControl" and any(
                    k in name for k in ("address", "url", "adresse", "search or enter", "search or ask")
                ):
                    vp = ctrl.GetValuePattern()
                    val = (vp.Value if vp else "") or ""
                    val = val.strip()
                    if val and ("." in val or val.startswith("http")):
                        if not val.startswith(("http://", "https://")):
                            val = "https://" + val
                        return val
                if depth < 10:
                    for ch in ctrl.GetChildren():
                        queue.append((ch, depth + 1))
            except Exception:
                continue
    except Exception:
        pass
    finally:
        comtypes.CoUninitialize()
    return None


class PhoneGetStatusTool(JarvisTool):
    spec = ToolSpec(
        name="phone_get_status",
        description="Returns live telemetry from the linked Android smartphone (connection state, battery %, charging, network, upcoming reminders).",
        risk_level=RiskLevel.SAFE,
        params=[],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("No smartphone is currently connected. Scan the QR code in Jarvis Android Settings to link.")
        return ToolResult.ok(hub.phone_status_summary(), data=hub.phone_status)


class PhoneRingTool(JarvisTool):
    spec = ToolSpec(
        name="phone_ring",
        description="Triggers a loud Stark locator chime on the linked smartphone so the user can find it even in silent mode.",
        risk_level=RiskLevel.SAFE,
        params=[],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Your phone is not currently linked over Wi-Fi/Tailscale.")
        ok, msg = await hub.relay_to_phone("ring_locator", {})
        return ToolResult(success=ok, output=msg)


class PhoneRunDirectiveTool(JarvisTool):
    spec = ToolSpec(
        name="phone_run_directive",
        description=(
            "Forwards a natural-language task or command to Jarvis on the linked smartphone "
            "(e.g. 'send a WhatsApp to Mom saying I am on my way', 'switch Spotify to Echo Show', "
            "'turn on flashlight', 'turn off the Samsung TV', 'call Dad'). Sensitive confirmations pass through to this laptop automatically!"
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "directive",
                "string",
                "The exact command or request for Jarvis on the smartphone to execute.",
                required=True,
            )
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        directive = str(args.get("directive") or "").strip()
        if not directive:
            return ToolResult.fail("Missing directive for phone.")
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Smartphone is not currently connected. Open Jarvis on your phone or scan the QR code.")
        ok, msg = await hub.relay_to_phone("run_directive", {"directive": directive}, timeout_sec=55.0)
        return ToolResult(success=ok, output=msg)


class PhoneHandoffUrlTool(JarvisTool):
    spec = ToolSpec(
        name="phone_handoff_url",
        description=(
            "Instant Handoff ('Send this page to my phone' / 'Continue on phone'): opens a URL on the linked smartphone. "
            "If 'url' is omitted, automatically grabs the active tab URL from the foreground browser on this PC."
        ),
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("url", "string", "Optional URL to open on the phone (auto-reads active PC browser tab if omitted).")],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Smartphone is not connected.")
        url = str(args.get("url") or "").strip()
        if not url:
            detected = await asyncio.to_thread(get_active_browser_url_sync)
            if not detected:
                clip = await asyncio.to_thread(get_windows_clipboard_sync)
                if clip and _URL_RE.match(clip):
                    detected = clip if clip.startswith(("http://", "https://")) else "https://" + clip
            if not detected:
                return ToolResult.fail("Could not detect an active browser URL on this PC. Focus your browser or specify the URL.")
            url = detected
        elif not url.startswith(("http://", "https://")):
            url = "https://" + url

        ok, msg = await hub.relay_to_phone("open_url", {"url": url}, timeout_sec=15.0)
        return ToolResult(success=ok, output=msg)


class PhoneStartNavigationTool(JarvisTool):
    spec = ToolSpec(
        name="phone_start_navigation",
        description=(
            "Instant Route Handoff ('Send this route to my phone'): launches Google Maps turn-by-turn navigation "
            "directly on your linked Android smartphone."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("destination", "string", "Destination address or place name (e.g. 'Central Station').", required=True),
            ToolParam("travel_mode", "string", "Travel mode.", enum=["driving", "walking", "transit", "bicycling"]),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Smartphone is not connected.")
        dest = str(args.get("destination") or "").strip()
        if not dest:
            return ToolResult.fail("Missing destination.")
        mode = str(args.get("travel_mode") or "driving").strip().lower()
        ok, msg = await hub.relay_to_phone("navigate_to", {"destination": dest, "travel_mode": mode}, timeout_sec=18.0)
        return ToolResult(success=ok, output=msg)


class PhoneBeamClipboardTool(JarvisTool):
    spec = ToolSpec(
        name="phone_beam_clipboard",
        description=(
            "One-shot on-demand clipboard beam between PC and phone: send PC clipboard (or given text) to phone, "
            "or pull your phone's clipboard text straight into Windows clipboard."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("direction", "string", "'to_phone' (PC -> Phone) or 'from_phone' (Phone -> PC).", required=True, enum=["to_phone", "from_phone"]),
            ToolParam("text", "string", "Optional explicit text to send to phone (uses Windows clipboard if omitted)."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Smartphone is not connected.")
        direction = str(args.get("direction") or "to_phone").strip().lower()
        if direction == "from_phone":
            ok, msg, data = await hub.relay_to_phone_data("get_clipboard", {}, timeout_sec=12.0)
            if not ok:
                return ToolResult.fail(msg)
            clip_text = str((data or {}).get("text") or msg)
            if not clip_text:
                return ToolResult.ok("Phone clipboard is empty.")
            await asyncio.to_thread(set_windows_clipboard_sync, clip_text)
            preview = clip_text[:100] + ("..." if len(clip_text) > 100 else "")
            return ToolResult.ok(f"Copied phone clipboard to Windows clipboard: \"{preview}\"")
        else:
            txt = str(args.get("text") or "").strip()
            if not txt:
                txt = await asyncio.to_thread(get_windows_clipboard_sync)
            if not txt:
                return ToolResult.fail("Windows clipboard is empty.")
            ok, msg = await hub.relay_to_phone("set_clipboard", {"text": txt[:8000]}, timeout_sec=12.0)
            return ToolResult(success=ok, output=msg)


class PhoneBeamScreenshotTool(JarvisTool):
    spec = ToolSpec(
        name="phone_beam_screenshot",
        description=(
            "Captures a screenshot of your Windows screen (primary, left, right, or all) and beams it directly "
            "into your linked phone's Pictures/Jarvis gallery with a tap-to-open notification."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("monitor", "string", "Which monitor to capture: 'primary' (default), 'left', 'right', or 'all'.")
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Smartphone is not connected.")
        active_title = await asyncio.to_thread(get_foreground_window_title)
        if is_window_privacy_protected(active_title):
            return ToolResult.fail(f"Screenshot beam blocked by Privacy Shield on sensitive window '{active_title}'.")

        mon = str(args.get("monitor") or "primary").strip().lower()
        caps = await asyncio.to_thread(capture_monitors_jpeg_sync, mon, 1600)
        if not caps:
            return ToolResult.fail("Could not capture desktop screen.")

        ts = time.strftime("%Y%m%d_%H%M%S")
        sent_names: list[str] = []
        for idx, (_lbl, jpg) in enumerate(caps, start=1):
            fname = f"jarvis_pc_{ts}" + (f"_m{idx}.jpg" if len(caps) > 1 else ".jpg")
            ok, msg = await hub.relay_to_phone(
                "receive_file",
                {
                    "filename": fname,
                    "mime_type": "image/jpeg",
                    "data_b64": base64.b64encode(jpg).decode("ascii"),
                    "open_after": idx == 1,
                },
                timeout_sec=25.0,
            )
            if not ok:
                return ToolResult.fail(msg)
            sent_names.append(fname)
        return ToolResult.ok(f"Beamed desktop screenshot ({', '.join(sent_names)}) to your phone's gallery.")


class PhoneBeamFileTool(JarvisTool):
    spec = ToolSpec(
        name="phone_beam_file",
        description="Beams a local file (PDF, image, document, up to 15 MB) from this PC directly to your linked phone's Downloads/Jarvis folder.",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("path", "string", "Full file path on this Windows laptop to send to the phone.", required=True)],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Smartphone is not connected.")
        raw_path = str(args.get("path") or "").strip()
        p = Path(raw_path).expanduser()
        if not p.exists() or not p.is_file():
            return ToolResult.fail(f"File not found: {raw_path}")
        size = p.stat().st_size
        if size > 15 * 1024 * 1024:
            return ToolResult.fail(f"File '{p.name}' is {size // (1024 * 1024)} MB (max 15 MB for Wi-Fi beam).")
        data = await asyncio.to_thread(p.read_bytes)
        mime, _ = mimetypes.guess_type(p.name)
        ok, msg = await hub.relay_to_phone(
            "receive_file",
            {
                "filename": p.name,
                "mime_type": mime or "application/octet-stream",
                "data_b64": base64.b64encode(data).decode("ascii"),
                "open_after": False,
            },
            timeout_sec=35.0,
        )
        return ToolResult(success=ok, output=msg)


class PhoneCameraPeekTool(JarvisTool):
    spec = ToolSpec(
        name="phone_camera_peek",
        description=(
            "Remotely captures a photo through your linked Android smartphone's rear or front camera and analyzes "
            "what it sees using Gemini 4 Vision ('Look through my phone camera')."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("question", "string", "What to look at or describe through the phone camera.", required=True),
            ToolParam("lens", "string", "Camera lens on the phone ('back' or 'front'). Defaults to 'back'.", enum=["back", "front"]),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Smartphone is not connected.")
        q = str(args.get("question") or "Describe what the phone camera sees.").strip()
        lens = str(args.get("lens") or "back").strip().lower()
        ok, msg, data = await hub.relay_to_phone_data("camera_peek", {"question": q, "lens": lens}, timeout_sec=30.0)
        if not ok:
            return ToolResult.fail(msg)
        # If phone returned raw JPEG bytes, analyze with PC Gemini Vision; otherwise return phone's visual answer directly
        jpg_b64 = (data or {}).get("jpeg_b64")
        if jpg_b64 and ctx.settings_store.current.gemini_api_key.strip():
            jpg = base64.b64decode(jpg_b64)
            ans = await ctx.gemini_factory().analyze_image(jpg, f"Captured from linked phone ({lens} camera). Question: {q}")
            return ToolResult.ok(ans)
        return ToolResult.ok(msg)


class PhoneSetGamingRelayTool(JarvisTool):
    spec = ToolSpec(
        name="phone_set_gaming_relay",
        description=(
            "Coordinates Gaming / Focus mode across PC and phone: enables or disables quiet Windows desktop toast "
            "forwarding for urgent phone messages/calls, and optionally toggles Do Not Disturb on the linked phone."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("enabled", "boolean", "True to forward urgent phone messages/calls as quiet Windows toasts; false to turn off.", required=True),
            ToolParam("enable_dnd", "boolean", "Optional: also toggle Do Not Disturb on the linked smartphone."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Smartphone is not connected.")
        enabled = bool(args.get("enabled", False))
        payload: dict[str, Any] = {"gaming_toast_relay": enabled}
        if args.get("enable_dnd") is not None:
            payload["enable_dnd"] = bool(args["enable_dnd"])
        ok, msg = await hub.relay_to_phone("set_gaming_relay", payload, timeout_sec=12.0)
        return ToolResult(success=ok, output=msg)


def phone_relay_tools() -> list[JarvisTool]:
    return [
        PhoneGetStatusTool(),
        PhoneRingTool(),
        PhoneRunDirectiveTool(),
        PhoneHandoffUrlTool(),
        PhoneStartNavigationTool(),
        PhoneBeamClipboardTool(),
        PhoneBeamScreenshotTool(),
        PhoneBeamFileTool(),
        PhoneCameraPeekTool(),
        PhoneSetGamingRelayTool(),
    ]
