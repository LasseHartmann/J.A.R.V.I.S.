"""
Unified N-Device Mesh Tools + Backward-Compatible Smartphone Relay Tools:
  - mesh_list_devices: inspect Self ([THIS DEVICE]) + all registered mesh peers
  - mesh_device_action: route any action/directive to any device by id, name, type, 'self', 'others', or 'all'
  - mesh_rename_device: edit display_name and/or device_type of ANY device across the mesh via CRDT
  - Backward-compatible phone_* aliases (each also accepting optional target_device)
"""

from __future__ import annotations

import asyncio
import base64
import json
import mimetypes
import re
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

from ..agent.persona import detect_spoken_language
from ..config import DEVICE_TYPES, normalize_priority_devices
from ..link.phone_hub import _normalize_device_type_hint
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


# --- Unified N-Device Mesh Tools (v5.0.0) ---


def _format_priority_fallback_note(meta: dict[str, Any], chosen_label: str) -> str:
    fb_name = meta.get("fallback_from_priority_name")
    if not fb_name:
        return ""
    cat = str(meta.get("priority_category") or "device")
    return f" (Note: priority {cat} '{fb_name}' is offline; routed to '{chosen_label}')"


class MeshListDevicesTool(JarvisTool):
    spec = ToolSpec(
        name="mesh_list_devices",
        description=(
            "Lists this device ([THIS DEVICE]) and all devices registered in the J.A.R.V.I.S. mesh, "
            "including display name, priority status ([PRIORITY <TYPE>]), device_type, platform, live online/offline status, battery, and capabilities."
        ),
        risk_level=RiskLevel.SAFE,
        params=[],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None:
            return ToolResult.fail("Mesh hub is unavailable.")
        devices = hub.list_mesh_devices_with_status()
        lines: list[str] = []
        for dev in devices:
            tag = " [THIS DEVICE]" if dev.get("is_self") else ""
            prio_tag = (
                f" [PRIORITY {str(dev.get('priority_category') or dev.get('device_type') or 'DEVICE').upper()}]"
                if dev.get("is_priority")
                else ""
            )
            status = "ONLINE" if dev.get("online") else "OFFLINE"
            batt = ""
            if dev.get("battery_pct") is not None:
                chg = " charging" if dev.get("charging") else ""
                batt = f" | Battery {dev['battery_pct']}%{chg}"
            caps = ", ".join(dev.get("capabilities") or []) or "general"
            lines.append(
                f"{dev['display_name']}{tag}{prio_tag} ({dev['device_type']}, {dev['platform']}, {status}{batt}, id={dev['device_id']}) — capabilities: {caps}"
            )
        return ToolResult.ok("\n".join(lines) if lines else "No devices registered.", data={"devices": devices})


class MeshDeviceActionTool(JarvisTool):
    spec = ToolSpec(
        name="mesh_device_action",
        description=(
            "Executes an action or directive on any device in the J.A.R.V.I.S. mesh. "
            "Resolves target_device by device_id, display_name (case-insensitive substring), device_type "
            "('desktop', 'laptop', 'phone', 'tablet', 'tv_hub', 'other'), 'self', 'others', or 'all'. "
            "If target resolves to Self, runs locally without any network round-trip. "
            "IMPORTANT: For ANY multi-step, screen-control, clicking, typing, searching, messaging, or complicated task "
            "on another device, ALWAYS delegate the ENTIRE complete goal in ONE single call using action='run_directive' "
            "with all instructions in 'value' so the target device's own Gemini 4 visual pilot executes every step autonomously."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "target_device",
                "string",
                "Target device: device_id, display_name, device_type ('desktop'/'laptop'/'phone'/'tablet'/'tv_hub'), 'self', 'others', or 'all'.",
                required=True,
            ),
            ToolParam(
                "action",
                "string",
                "Action to execute (e.g. 'run_directive', 'confirm_action', 'list_tools', 'invoke_tool', 'intercom', 'ring_locator', 'open_url', 'media_handoff', 'media_pause', 'navigate_to', 'set_clipboard', 'get_clipboard', 'get_active_url', 'camera_peek', 'analyze_screen', 'list_cameras', 'telemetry', 'status', 'volume', 'brightness', 'media_play_pause', 'media_next', 'media_prev', 'lock', 'notify', 'launch_app', 'beam_screenshot', 'beam_file', 'set_gaming_relay', 'cancel_pc').",
                required=True,
            ),
            ToolParam(
                "value",
                "string",
                "Primary value: URL, COMPLETE multi-step natural-language directive for run_directive (include every step/detail in one call), vision question, or clipboard text.",
            ),
            ToolParam("camera", "string", "Camera name/index for PC camera tools."),
            ToolParam("title", "string", "Notification or window title."),
            ToolParam("command", "string", "Sub-command (e.g. media command or window action)."),
            ToolParam("lens", "string", "Mobile camera lens ('back' or 'front').", enum=["back", "front"]),
            ToolParam("destination", "string", "Navigation destination address or place name."),
            ToolParam("travel_mode", "string", "Navigation travel mode.", enum=["driving", "walking", "transit", "bicycling"]),
            ToolParam("monitor", "string", "Monitor target ('primary', 'left', 'right', 'all')."),
            ToolParam("path", "string", "Local file path for beam_file or file actions."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None:
            return ToolResult.fail("Mesh hub is unavailable.")
        target_str = str(args.get("target_device") or "").strip()
        action = str(args.get("action") or "").strip().lower()
        if not target_str or not action:
            return ToolResult.fail("Both target_device and action are required.")

        if action == "intercom":
            msg_text = str(args.get("value") or args.get("title") or "").strip()
            if not msg_text:
                return ToolResult.fail("Intercom action requires 'value' with the announcement message.")
            lang = detect_spoken_language(msg_text, ctx.settings_store.current.language_mode)
            ok, out = await hub.send_intercom(target_str, msg_text, speak=True, language=lang)
            return ToolResult(success=ok, output=out)

        if action == "media_handoff":
            handoff_tool = MeshHandoffMediaTool()
            return await handoff_tool.execute(
                {"target_device": target_str, "url": args.get("value") or "", "pause_local": True}, ctx
            )

        targets, resolve_meta = hub.resolve_target_devices_with_meta(target_str)
        if not targets:
            return ToolResult.fail(f"No mesh device matched '{target_str}'. Use mesh_list_devices to view available devices.")

        payload: dict[str, Any] = {}
        for k in ("value", "camera", "title", "command", "lens", "destination", "travel_mode", "monitor", "path"):
            if args.get(k) is not None and str(args.get(k)).strip() != "":
                payload[k] = args[k]

        if action == "run_directive":
            if payload.get("value") and not payload.get("directive"):
                payload["directive"] = payload["value"]
            payload["live_caller"] = bool(ctx.is_live_voice)
        if action == "open_url":
            url = str(payload.get("value") or "").strip()
            if not url:
                detected = await asyncio.to_thread(get_active_browser_url_sync)
                if not detected:
                    clip = await asyncio.to_thread(get_windows_clipboard_sync)
                    if clip and _URL_RE.match(clip):
                        detected = clip if clip.startswith(("http://", "https://")) else "https://" + clip
                if detected:
                    url = detected
            elif not url.startswith(("http://", "https://")):
                url = "https://" + url
            if url:
                payload["url"] = url
        if action == "navigate_to":
            if not payload.get("destination") and payload.get("value"):
                payload["destination"] = payload["value"]
            payload.setdefault("travel_mode", "driving")
        if action in ("set_clipboard", "clipboard") and payload.get("value"):
            payload["text"] = str(payload["value"])[:8000]
        if action in ("camera_peek", "analyze_screen"):
            payload.setdefault("question", str(payload.get("value") or "Describe what you see."))
            if action == "camera_peek":
                payload.setdefault("lens", "back")

        timeout_sec = 110.0 if action == "run_directive" else (35.0 if action in ("camera_peek", "beam_file", "beam_screenshot", "analyze_screen") else 22.0)
        results: list[str] = []
        any_ok = False
        last_data: dict[str, Any] | None = None

        for dev in targets:
            label = str(dev.get("display_name") or dev.get("device_id"))
            if dev.get("is_self"):
                ok, out, data = await hub.execute_local_action(action, payload)
            else:
                if action == "beam_screenshot":
                    tool = PhoneBeamScreenshotTool()
                    res = await tool.execute(
                        {"monitor": payload.get("monitor") or "primary", "target_device": dev["device_id"]}, ctx
                    )
                    ok, out, data = res.success, res.output, res.data
                elif action == "beam_file":
                    tool = PhoneBeamFileTool()
                    res = await tool.execute(
                        {"path": payload.get("path") or payload.get("value") or "", "target_device": dev["device_id"]}, ctx
                    )
                    ok, out, data = res.success, res.output, res.data
                else:
                    ok, out, data = await hub.relay_to_device(dev["device_id"], action, payload, timeout_sec=timeout_sec)
                    if ok and action == "camera_peek" and isinstance(data, dict) and data.get("jpeg_b64"):
                        if ctx.settings_store.current.gemini_api_key.strip():
                            jpg = base64.b64decode(data["jpeg_b64"])
                            lens = str(payload.get("lens") or "back")
                            q = str(payload.get("question") or "Describe what the camera sees.")
                            out = await ctx.gemini_factory().analyze_image(
                                jpg, f"Captured from {label} ({lens} camera). Question: {q}"
                            )
            if ok:
                any_ok = True
            if data is not None:
                last_data = data
            results.append(f"[{label}] {out}" if len(targets) > 1 else out)

        out_text = "\n".join(results)
        if any_ok and targets:
            chosen_lbl = str(targets[0].get("display_name") or targets[0].get("device_id"))
            note = _format_priority_fallback_note(resolve_meta, chosen_lbl)
            if note and note not in out_text:
                out_text += note
        elif not any_ok and resolve_meta.get("offline_priority_name"):
            cat = str(resolve_meta.get("priority_category") or "device")
            off_name = str(resolve_meta["offline_priority_name"])
            if off_name.lower() not in out_text.lower():
                out_text = f"Priority {cat} '{off_name}' is currently offline. {out_text}".strip()
        return ToolResult(success=any_ok, output=out_text, data=last_data)


class MeshRenameDeviceTool(JarvisTool):
    spec = ToolSpec(
        name="mesh_rename_device",
        description=(
            "Renames and/or updates the device_type of ANY device in the J.A.R.V.I.S. mesh (including 'self') "
            "and synchronizes the change across all mesh devices via CRDT."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "target_device",
                "string",
                "Target device: 'self', device_id, current display_name, or device_type.",
                required=True,
            ),
            ToolParam("new_name", "string", "Optional new custom display name for the device."),
            ToolParam(
                "new_type",
                "string",
                "Optional new device_type.",
                enum=list(DEVICE_TYPES),
            ),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None:
            return ToolResult.fail("Mesh hub is unavailable.")
        target_str = str(args.get("target_device") or "").strip()
        new_name = str(args.get("new_name") or "").strip() or None
        new_type = str(args.get("new_type") or "").strip() or None
        if not target_str:
            return ToolResult.fail("target_device is required.")
        if not new_name and not new_type:
            return ToolResult.fail("Provide at least new_name or new_type.")

        targets = hub.resolve_target_devices(target_str)
        if not targets:
            return ToolResult.fail(f"No mesh device matched '{target_str}'.")
        dev = targets[0]
        try:
            updated = await hub.update_device_profile(
                device_id=dev["device_id"],
                display_name=new_name,
                device_type=new_type,
            )
        except ValueError as exc:
            return ToolResult.fail(str(exc))
        if updated is None:
            return ToolResult.fail(f"Device '{dev['device_id']}' could not be updated in mesh registry.")
        return ToolResult.ok(
            f"Updated device '{updated['display_name']}' (type={updated['device_type']}, id={updated['device_id']}) and synced across mesh.",
            data={"device": updated},
        )


class MeshSetPriorityDeviceTool(JarvisTool):
    spec = ToolSpec(
        name="mesh_set_priority_device",
        description=(
            "Sets, clears, or checks the Priority Device per category (phone, desktop, laptop, tablet, tv_hub, other) "
            "across the entire J.A.R.V.I.S. mesh via encrypted global config sync, so category commands like "
            "'ring my phone' or 'open Chrome on my PC' always target the chosen primary device deterministically."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Action: 'set' (promote a device to priority), 'clear' (remove priority for a device/category), or 'status' (show current priority devices).",
                required=True,
                enum=["set", "clear", "status"],
            ),
            ToolParam(
                "target_device",
                "string",
                "Target device name, device_id, 'self', or category (required for action='set'; optional for action='clear').",
            ),
            ToolParam(
                "category",
                "string",
                "Optional device category override (defaults to the matched device's device_type).",
                enum=list(DEVICE_TYPES),
            ),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None:
            return ToolResult.fail("Mesh hub is unavailable.")
        act = str(args.get("action") or "status").strip().lower()
        target_str = str(args.get("target_device") or "").strip()
        raw_cat = str(args.get("category") or "").strip().lower() or None

        if act == "status":
            prio = normalize_priority_devices(ctx.settings_store.current.priority_devices)
            if not prio:
                return ToolResult.ok(
                    "No priority mesh devices are configured yet.",
                    data={"priority_devices": {}},
                )
            by_id = {d["device_id"]: d for d in hub.list_mesh_devices_with_status()}
            lines: list[str] = []
            for cat, did in prio.items():
                dev = by_id.get(did)
                if dev:
                    st = "ONLINE" if dev.get("online") else "OFFLINE"
                    lines.append(f"- Priority {cat}: {dev['display_name']} ({st}, id={did})")
                else:
                    lines.append(f"- Priority {cat}: {did}")
            return ToolResult.ok("\n".join(lines), data={"priority_devices": prio})

        if act == "set":
            if not target_str:
                return ToolResult.fail("target_device is required when action='set'.")
            targets = hub.resolve_target_devices(target_str)
            if not targets:
                return ToolResult.fail(
                    f"No mesh device matched '{target_str}'. Use mesh_list_devices to inspect registered devices."
                )
            dev = targets[0]
            try:
                res = await hub.set_priority_device(dev["device_id"], category=raw_cat, enabled=True)
            except ValueError as exc:
                return ToolResult.fail(str(exc))
            cat_label = str(res.get("category") or dev.get("device_type") or "device")
            return ToolResult.ok(
                f"Set '{dev['display_name']}' as Priority {cat_label} and synced across the mesh.",
                data=res,
            )

        if act == "clear":
            try:
                if raw_cat:
                    res = await hub.set_priority_device(None, category=raw_cat, enabled=False)
                    return ToolResult.ok(f"Cleared Priority {raw_cat} across the mesh.", data=res)
                if target_str:
                    low_t = target_str.lower()
                    if low_t in ("pc", "computer", "windows"):
                        await hub.set_priority_device(None, category="desktop", enabled=False)
                        res = await hub.set_priority_device(None, category="laptop", enabled=False)
                        return ToolResult.ok("Cleared Priority PC (desktop/laptop) across the mesh.", data=res)
                    norm_cat = _normalize_device_type_hint(low_t)
                    if norm_cat:
                        res = await hub.set_priority_device(None, category=norm_cat, enabled=False)
                        return ToolResult.ok(f"Cleared Priority {norm_cat} across the mesh.", data=res)
                    targets = hub.resolve_target_devices(target_str)
                    if not targets:
                        return ToolResult.fail(f"No mesh device matched '{target_str}'.")
                    dev = targets[0]
                    res = await hub.set_priority_device(dev["device_id"], category=None, enabled=False)
                    return ToolResult.ok(
                        f"Cleared priority status for '{dev['display_name']}' across the mesh.",
                        data=res,
                    )
                res = await hub.set_priority_device(None, category=None, enabled=False)
                return ToolResult.ok("Cleared all priority mesh devices across the mesh.", data=res)
            except ValueError as exc:
                return ToolResult.fail(str(exc))

        return ToolResult.fail(f"Unsupported mesh_set_priority_device action '{act}'. Use 'set', 'clear', or 'status'.")


class MeshIntercomAnnounceTool(JarvisTool):
    spec = ToolSpec(
        name="mesh_intercom_announce",
        description=(
            "Broadcasts a spoken Intercom announcement (with chime + toast + Gemini Neural TTS) "
            "to a specific mesh device by name/type/id, to 'others', or to 'all' devices."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "target_device",
                "string",
                "Target device name, device_type ('desktop'/'laptop'/'phone'/'tablet'/'tv_hub'), device_id, 'others', or 'all'.",
                required=True,
            ),
            ToolParam("message", "string", "The announcement message to speak and display on target device(s).", required=True),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None:
            return ToolResult.fail("Mesh hub is unavailable.")
        target = str(args.get("target_device") or "").strip()
        msg = str(args.get("message") or "").strip()
        if not target or not msg:
            return ToolResult.fail("Both target_device and message are required.")
        lang = detect_spoken_language(msg, ctx.settings_store.current.language_mode)
        ok, out = await hub.send_intercom(target, msg, speak=True, language=lang)
        return ToolResult(success=ok, output=out)


class MeshHandoffMediaTool(JarvisTool):
    spec = ToolSpec(
        name="mesh_handoff_media",
        description=(
            "Cross-Device Media & Tab Handoff ('Move this video/page to my Tablet'): grabs the active PC browser URL "
            "(or clipboard URL if omitted), pauses local playback (unless pause_local=false), and opens the URL on target_device."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "target_device",
                "string",
                "Target device name, device_type ('desktop'/'laptop'/'phone'/'tablet'/'tv_hub'), device_id, 'others', or 'all'.",
                required=True,
            ),
            ToolParam("url", "string", "Optional URL to hand off (auto-reads active browser tab or clipboard URL if omitted)."),
            ToolParam("pause_local", "boolean", "Pause local media playback before handing off (defaults to true)."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None:
            return ToolResult.fail("Mesh hub is unavailable.")
        target_str = str(args.get("target_device") or "").strip()
        if not target_str:
            return ToolResult.fail("target_device is required.")

        url = str(args.get("url") or "").strip()
        if not url:
            detected = await asyncio.to_thread(get_active_browser_url_sync)
            if not detected:
                clip = await asyncio.to_thread(get_windows_clipboard_sync)
                if clip and _URL_RE.match(clip):
                    detected = clip if clip.startswith(("http://", "https://")) else "https://" + clip
            if not detected:
                return ToolResult.fail("Could not detect an active browser or clipboard URL to hand off. Please specify 'url'.")
            url = detected
        elif not url.startswith(("http://", "https://")):
            url = "https://" + url

        targets, resolve_meta = hub.resolve_target_devices_with_meta(target_str)
        if not targets:
            return ToolResult.fail(f"No mesh device matched '{target_str}'.")

        pause_local = True if args.get("pause_local") is None else bool(args.get("pause_local"))
        if pause_local:
            await hub.execute_local_action("media_pause", {})

        results: list[str] = []
        any_ok = False
        for dev in targets:
            label = str(dev.get("display_name") or dev.get("device_id"))
            if dev.get("is_self"):
                ok, out, _ = await hub.execute_local_action("open_url", {"url": url})
            else:
                ok, out, _ = await hub.relay_to_device(dev["device_id"], "open_url", {"url": url}, timeout_sec=15.0)
            if ok:
                any_ok = True
            results.append(f"[{label}] {out}" if len(targets) > 1 else out)

        prefix = "Paused local playback and handed off " if pause_local else "Handed off "
        if any_ok:
            note = _format_priority_fallback_note(
                resolve_meta, str(targets[0].get("display_name") or targets[0].get("device_id"))
            )
            return ToolResult.ok(f"{prefix}{url}: " + " | ".join(results) + note)
        return ToolResult.fail(" | ".join(results))


class MeshRemoteTool(JarvisTool):
    spec = ToolSpec(
        name="mesh_remote_tool",
        description=(
            "Invokes ANY registered tool directly by exact tool_name and JSON arguments on any J.A.R.V.I.S. mesh device "
            "(by device_id, display_name, device_type, or 'self') through the target's full ToolRegistry, SafetyGuard, and audit log. "
            "Use this for exact single-tool remote execution; runs locally with zero network hop when targeting Self."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "target_device",
                "string",
                "Target device: device_id, display_name, device_type ('desktop'/'laptop'/'phone'/'tablet'/'tv_hub'), or 'self'.",
                required=True,
            ),
            ToolParam(
                "tool_name",
                "string",
                "Exact name of the tool registered on the target device (e.g. 'pc_set_volume', 'set_flashlight', 'get_calendar_events').",
                required=True,
            ),
            ToolParam(
                "arguments_json",
                "string",
                "Optional JSON object string of arguments to pass to the remote tool (e.g. '{\"level\": 40}').",
            ),
            ToolParam(
                "return_preview",
                "boolean",
                "Optional: request a compact visual preview frame back from the target device when supported.",
            ),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None:
            return ToolResult.fail("Mesh hub is unavailable.")
        target_str = str(args.get("target_device") or "").strip()
        tool_name = str(args.get("tool_name") or "").strip()
        if not target_str or not tool_name:
            return ToolResult.fail("Both target_device and tool_name are required.")

        parsed_args: dict[str, Any] = {}
        if isinstance(args.get("arguments"), dict):
            parsed_args = dict(args["arguments"])
        elif args.get("arguments_json") is not None and str(args.get("arguments_json")).strip() != "":
            raw_json = str(args.get("arguments_json")).strip()
            try:
                decoded = json.loads(raw_json)
            except Exception as exc:
                return ToolResult.fail(f"Invalid arguments_json: {exc}")
            if not isinstance(decoded, dict):
                return ToolResult.fail("arguments_json must be a JSON object.")
            parsed_args = decoded

        targets, resolve_meta = hub.resolve_target_devices_with_meta(target_str)
        if not targets:
            return ToolResult.fail(f"No mesh device matched '{target_str}'. Use mesh_list_devices to view available devices.")

        dev = targets[0]
        payload: dict[str, Any] = {
            "tool_name": tool_name,
            "arguments": parsed_args,
            "live_caller": bool(ctx.is_live_voice),
            "return_preview": bool(args.get("return_preview", False)),
        }
        if dev.get("is_self"):
            ok, out, data = await hub.execute_local_action("invoke_tool", payload)
        else:
            ok, out, data = await hub.relay_to_device(dev["device_id"], "invoke_tool", payload, timeout_sec=35.0)
        if ok:
            note = _format_priority_fallback_note(resolve_meta, str(dev.get("display_name") or dev["device_id"]))
            if note and note not in out:
                out += note
        return ToolResult(success=ok, output=out, data=data)


class MeshListRemoteToolsTool(JarvisTool):
    spec = ToolSpec(
        name="mesh_list_remote_tools",
        description=(
            "Discovers all registered tools on a target J.A.R.V.I.S. mesh device (including descriptions, risk levels, "
            "and required parameters), optionally filtered by substring, so you can call them directly with mesh_remote_tool."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "target_device",
                "string",
                "Target device: device_id, display_name, device_type ('desktop'/'laptop'/'phone'/'tablet'/'tv_hub'), or 'self'.",
                required=True,
            ),
            ToolParam("filter", "string", "Optional substring to filter tool names or descriptions."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None:
            return ToolResult.fail("Mesh hub is unavailable.")
        target_str = str(args.get("target_device") or "").strip()
        if not target_str:
            return ToolResult.fail("target_device is required.")
        flt = str(args.get("filter") or "").strip()

        targets = hub.resolve_target_devices(target_str)
        if not targets:
            return ToolResult.fail(f"No mesh device matched '{target_str}'.")
        dev = targets[0]
        payload: dict[str, Any] = {"filter": flt} if flt else {}
        if dev.get("is_self"):
            ok, out, data = await hub.execute_local_action("list_tools", payload)
        else:
            ok, out, data = await hub.relay_to_device(dev["device_id"], "list_tools", payload, timeout_sec=15.0)
        return ToolResult(success=ok, output=out, data=data)


class MeshRemoteSessionTool(JarvisTool):
    spec = ToolSpec(
        name="mesh_remote_session",
        description=(
            "Activates, deactivates, or inspects Remote Control Mode on this PC — continuously routing subsequent "
            "directives to a chosen mesh device (e.g. 'Control my phone' or 'Control my iPad') until stopped or 10 min idle."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Remote Control Mode action: 'start', 'stop', or 'status'.",
                required=True,
                enum=["start", "stop", "status"],
            ),
            ToolParam(
                "target_device",
                "string",
                "Target mesh device name, device_type, or device_id (required when action='start').",
            ),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        orch = ctx.orchestrator or getattr(ctx.phone_hub, "_orchestrator", None)
        if orch is None:
            return ToolResult.fail("Remote Control Mode controller is unavailable.")
        act = str(args.get("action") or "status").strip().lower()

        if act == "status":
            st = orch.get_remote_session_state()
            if st.get("active"):
                return ToolResult.ok(
                    f"Remote Control Mode is ACTIVE: controlling {st['target_device_name']} ({st['target_device_id']}). "
                    "Say 'stop controlling' or 'switch back' to return to this PC.",
                    data=st,
                )
            return ToolResult.ok("Remote Control Mode is inactive (controlling This PC).", data=st)

        if act == "stop":
            st = await orch.clear_remote_session_target()
            return ToolResult.ok("Remote Control Mode stopped. Switched back to this PC.", data=st)

        if act == "start":
            target_str = str(args.get("target_device") or "").strip()
            if not target_str:
                return ToolResult.fail("target_device is required when action='start'.")
            hub = ctx.phone_hub
            if hub is None:
                return ToolResult.fail("Mesh hub is unavailable.")
            targets = hub.resolve_target_devices(target_str)
            if not targets:
                return ToolResult.fail(f"No mesh device matched '{target_str}'. Use mesh_list_devices to check available peers.")
            dev = targets[0]
            if dev.get("is_self"):
                st = await orch.clear_remote_session_target()
                return ToolResult.ok("Target is this PC; Remote Control Mode cleared so commands run locally.", data=st)
            st = await orch.set_remote_session_target(dev["device_id"], dev["display_name"])
            return ToolResult.ok(
                f"Remote Control Mode active: now controlling {dev['display_name']}. "
                "Say 'stop controlling' or 'switch back' anytime to return to this PC.",
                data=st,
            )

        return ToolResult.fail(f"Unsupported mesh_remote_session action '{act}'. Use 'start', 'stop', or 'status'.")


# --- Backward-Compatible Smartphone Relay Aliases (upgraded with optional target_device) ---


class PhoneGetStatusTool(JarvisTool):
    spec = ToolSpec(
        name="phone_get_status",
        description="Returns live telemetry from a linked smartphone or companion mesh device (connection state, battery %, charging, network, upcoming reminders).",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("target_device", "string", "Optional target mesh device name, type, or device_id.")],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("No smartphone is currently connected. Scan the QR code in Jarvis Settings to link.")
        target = str(args.get("target_device") or "").strip()
        if target:
            matches, resolve_meta = hub.resolve_target_devices_with_meta(target)
            if matches:
                d = matches[0]
                status = "ONLINE" if d.get("online") else "OFFLINE"
                batt = f" | Battery {d['battery_pct']}%" if d.get("battery_pct") is not None else ""
                note = _format_priority_fallback_note(resolve_meta, str(d.get("display_name") or d["device_id"]))
                return ToolResult.ok(f"{d['display_name']} ({d['device_type']}, {d['platform']}) {status}{batt}{note}", data=d)
        return ToolResult.ok(hub.phone_status_summary(), data=hub.phone_status)


class PhoneRingTool(JarvisTool):
    spec = ToolSpec(
        name="phone_ring",
        description="Triggers a loud Stark locator chime on a linked smartphone or companion device so the user can find it even in silent mode.",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("target_device", "string", "Optional target mesh device name, type, or device_id.")],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Your phone is not currently linked over Wi-Fi/Tailscale.")
        target = str(args.get("target_device") or "").strip() or None
        ok, msg, _ = await hub.relay_to_device(target, "ring_locator", {})
        return ToolResult(success=ok, output=msg)


class PhoneRunDirectiveTool(JarvisTool):
    spec = ToolSpec(
        name="phone_run_directive",
        description=(
            "Forwards a natural-language task or command to Jarvis on a linked smartphone or companion mesh device "
            "(e.g. 'send a WhatsApp to Mom saying I am on my way', 'switch Spotify to Echo Show', "
            "'turn on flashlight', 'turn off the TV', 'call Dad'). Sensitive confirmations pass through to this PC automatically!"
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "directive",
                "string",
                "The exact command or request for Jarvis on the remote device to execute.",
                required=True,
            ),
            ToolParam("target_device", "string", "Optional target mesh device name, type, or device_id."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        directive = str(args.get("directive") or "").strip()
        if not directive:
            return ToolResult.fail("Missing directive for phone.")
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Smartphone is not currently connected. Open Jarvis on your phone or scan the QR code.")
        target = str(args.get("target_device") or "").strip() or None
        ok, msg, _ = await hub.relay_to_device(
            target,
            "run_directive",
            {"directive": directive, "live_caller": bool(ctx.is_live_voice)},
            timeout_sec=110.0,
        )
        return ToolResult(success=ok, output=msg)


class PhoneHandoffUrlTool(JarvisTool):
    spec = ToolSpec(
        name="phone_handoff_url",
        description=(
            "Instant Handoff ('Send this page to my phone' / 'Continue on tablet'): opens a URL on a linked mesh device. "
            "If 'url' is omitted, automatically grabs the active tab URL from the foreground browser on this PC."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("url", "string", "Optional URL to open on the device (auto-reads active PC browser tab if omitted)."),
            ToolParam("target_device", "string", "Optional target mesh device name, type, or device_id."),
        ],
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

        target = str(args.get("target_device") or "").strip() or None
        ok, msg, _ = await hub.relay_to_device(target, "open_url", {"url": url}, timeout_sec=15.0)
        return ToolResult(success=ok, output=msg)


class PhoneStartNavigationTool(JarvisTool):
    spec = ToolSpec(
        name="phone_start_navigation",
        description=(
            "Instant Route Handoff ('Send this route to my phone'): launches turn-by-turn navigation "
            "directly on your linked smartphone or tablet."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("destination", "string", "Destination address or place name (e.g. 'Central Station').", required=True),
            ToolParam("travel_mode", "string", "Travel mode.", enum=["driving", "walking", "transit", "bicycling"]),
            ToolParam("target_device", "string", "Optional target mesh device name, type, or device_id."),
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
        target = str(args.get("target_device") or "").strip() or None
        ok, msg, _ = await hub.relay_to_device(
            target, "navigate_to", {"destination": dest, "travel_mode": mode}, timeout_sec=18.0
        )
        return ToolResult(success=ok, output=msg)


class PhoneBeamClipboardTool(JarvisTool):
    spec = ToolSpec(
        name="phone_beam_clipboard",
        description=(
            "One-shot on-demand clipboard beam between PC and a linked mesh device: send PC clipboard (or given text) to device, "
            "or pull the device's clipboard text straight into Windows clipboard."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("direction", "string", "'to_phone' (PC -> Device) or 'from_phone' (Device -> PC).", required=True, enum=["to_phone", "from_phone"]),
            ToolParam("text", "string", "Optional explicit text to send (uses Windows clipboard if omitted)."),
            ToolParam("target_device", "string", "Optional target mesh device name, type, or device_id."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Smartphone is not connected.")
        direction = str(args.get("direction") or "to_phone").strip().lower()
        target = str(args.get("target_device") or "").strip() or None
        if direction == "from_phone":
            ok, msg, data = await hub.relay_to_device(target, "get_clipboard", {}, timeout_sec=12.0)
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
            ok, msg, _ = await hub.relay_to_device(target, "set_clipboard", {"text": txt[:8000]}, timeout_sec=12.0)
            return ToolResult(success=ok, output=msg)


class PhoneBeamScreenshotTool(JarvisTool):
    spec = ToolSpec(
        name="phone_beam_screenshot",
        description=(
            "Captures a screenshot of your Windows screen (primary, left, right, or all) and beams it directly "
            "into a linked mesh device's gallery with a tap-to-open notification."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("monitor", "string", "Which monitor to capture: 'primary' (default), 'left', 'right', or 'all'."),
            ToolParam("target_device", "string", "Optional target mesh device name, type, or device_id."),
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
        target = str(args.get("target_device") or "").strip() or None
        targets_fb, resolve_meta = hub.resolve_target_devices_with_meta(target)
        caps = await asyncio.to_thread(capture_monitors_jpeg_sync, mon, 1600)
        if not caps:
            return ToolResult.fail("Could not capture desktop screen.")

        ts = time.strftime("%Y%m%d_%H%M%S")
        sent_names: list[str] = []
        for idx, (_lbl, jpg) in enumerate(caps, start=1):
            fname = f"jarvis_pc_{ts}" + (f"_m{idx}.jpg" if len(caps) > 1 else ".jpg")
            ok, msg, _ = await hub.relay_to_device(
                target,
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
        chosen_lbl = str(targets_fb[0].get("display_name") or targets_fb[0].get("device_id")) if targets_fb else "linked device"
        note = _format_priority_fallback_note(resolve_meta, chosen_lbl)
        return ToolResult.ok(f"Beamed desktop screenshot ({', '.join(sent_names)}) to your linked device.{note}")


class PhoneBeamFileTool(JarvisTool):
    spec = ToolSpec(
        name="phone_beam_file",
        description="Beams a local file (PDF, image, document, up to 25 MB) from this PC directly to a linked mesh device's Downloads/Jarvis folder.",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("path", "string", "Full file path on this Windows PC to send.", required=True),
            ToolParam("target_device", "string", "Optional target mesh device name, type, or device_id."),
        ],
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
        if size > 25 * 1024 * 1024:
            return ToolResult.fail(f"File '{p.name}' is {size // (1024 * 1024)} MB (max 25 MB for Stark Drop).")
        data = await asyncio.to_thread(p.read_bytes)
        mime, _ = mimetypes.guess_type(p.name)
        target = str(args.get("target_device") or "").strip() or None
        ok, msg, _ = await hub.relay_to_device(
            target,
            "receive_file",
            {
                "filename": p.name,
                "mime_type": mime or "application/octet-stream",
                "data_b64": base64.b64encode(data).decode("ascii"),
                "sender_name": ctx.settings_store.current.device_name or "Windows PC",
                "open_after": False,
            },
            timeout_sec=35.0,
        )
        return ToolResult(success=ok, output=msg)


class PhoneCameraPeekTool(JarvisTool):
    spec = ToolSpec(
        name="phone_camera_peek",
        description=(
            "Remotely captures a photo through a linked smartphone or tablet camera and analyzes "
            "what it sees using Gemini 4 Vision ('Look through my phone camera')."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("question", "string", "What to look at or describe through the camera.", required=True),
            ToolParam("lens", "string", "Camera lens ('back' or 'front'). Defaults to 'back'.", enum=["back", "front"]),
            ToolParam("target_device", "string", "Optional target mesh device name, type, or device_id."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Smartphone is not connected.")
        q = str(args.get("question") or "Describe what the phone camera sees.").strip()
        lens = str(args.get("lens") or "back").strip().lower()
        target = str(args.get("target_device") or "").strip() or None
        targets_fb, resolve_meta = hub.resolve_target_devices_with_meta(target)
        ok, msg, data = await hub.relay_to_device(target, "camera_peek", {"question": q, "lens": lens}, timeout_sec=30.0)
        if not ok:
            return ToolResult.fail(msg)
        jpg_b64 = (data or {}).get("jpeg_b64")
        if jpg_b64 and ctx.settings_store.current.gemini_api_key.strip():
            jpg = base64.b64decode(jpg_b64)
            ans = await ctx.gemini_factory().analyze_image(jpg, f"Captured from linked device ({lens} camera). Question: {q}")
            chosen_lbl = str(targets_fb[0].get("display_name") or targets_fb[0].get("device_id")) if targets_fb else "linked device"
            note = _format_priority_fallback_note(resolve_meta, chosen_lbl)
            return ToolResult.ok(ans + note)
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
            ToolParam("target_device", "string", "Optional target mesh device name, type, or device_id."),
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
        target = str(args.get("target_device") or "").strip() or None
        ok, msg, _ = await hub.relay_to_device(target, "set_gaming_relay", payload, timeout_sec=12.0)
        return ToolResult(success=ok, output=msg)


def phone_relay_tools() -> list[JarvisTool]:
    return [
        MeshListDevicesTool(),
        MeshDeviceActionTool(),
        MeshRemoteTool(),
        MeshListRemoteToolsTool(),
        MeshRemoteSessionTool(),
        MeshRenameDeviceTool(),
        MeshSetPriorityDeviceTool(),
        MeshIntercomAnnounceTool(),
        MeshHandoffMediaTool(),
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
