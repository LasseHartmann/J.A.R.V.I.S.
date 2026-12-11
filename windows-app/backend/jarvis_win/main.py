"""
J.A.R.V.I.S. for Windows — FastAPI Core Sidecar Entrypoint.

Wires together:
  - DPAPI encrypted settings & SQLite memory/protocol/reminder DB
  - CPU-only openWakeWord + SpeakerNet ONNX background listener
  - Gemini 4 multimodal audio/vision orchestrator + Gemini 3.8 TTS + Stark Intercom DSP
  - 28 native Windows 11, Ecosystem, and Phone Relay tools
  - Phone WebSocket Hub (/ws/phone), mDNS (_jarvis-link._tcp.local.), QR bootstrap, and backward-compat /action
  - Localhost-only Electron UI WebSocket (/ws/ui) and REST controls
"""

from __future__ import annotations

import asyncio
import base64
import hmac
import json
import logging
import os
import re
import socket
import time
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

import httpx
import uvicorn
from fastapi import FastAPI, Header, HTTPException, Request, Response, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel

from . import (
    APP_ACRONYM,
    APP_BUILD,
    APP_NAME,
    LATEST_RELEASE_API_URL,
    RELEASES_URL,
    REPO_URL,
    __version__,
)
from .agent.orchestrator import JarvisOrchestrator
from .agent.token_usage import register_token_usage_sink, unregister_token_usage_sink
from .audio.cancel_monitor import VoiceCancelMonitor
from .audio.gemini_live import GeminiLiveClient
from .audio.sound_cues import StarkCue, StarkSoundEffects
from .audio.tts_dsp import VOICE_NAME_MAP, GeminiTtsClient
from .audio.wake_word import SpeakerVoiceprintEngine, WakeWordService, record_enrollment_clip
from .config import GLOBAL_CONFIG_KEYS, PER_DEVICE_SETTING_KEYS, SettingsStore
from .db import JarvisDatabase
from .link.arbitration import WakeArbitrator, WakeClaim
from .link.phone_hub import PhoneLinkHub, detect_lan_ipv4
from .link.sync_engine import SyncEngine
from .tools.ecosystem import ecosystem_tools
from .tools.google_workspace import (
    KEEP_WEB_URL,
    GoogleDriveNotesSync,
    GoogleWorkspaceClient,
    GoogleWorkspaceError,
    _copy_text_to_clipboard_sync,
    _open_url_in_browser,
    google_workspace_tools,
)
from .tools.image_canvas import ImageCanvasManager, image_canvas_tools, parse_operations_payload
from .tools.notes import NotesManager, notes_tools
from .tools.snap_and_file import SnapAndFileTool
from .tools.oauth_loopback import OAuthFlowManager
from .tools.phone_relay import (
    get_active_browser_url_sync,
    get_windows_clipboard_sync,
    phone_relay_tools,
)
from .tools.registry import ToolRegistry
from .tools.spotify import SpotifyClient, spotify_tools
from .tools.telemetry import (
    PcGetTelemetryTool,
    collect_telemetry,
    get_foreground_window_title,
    get_idle_seconds,
    is_screen_unlocked,
    telemetry_summary_line,
)
from .tools.visual_overlay import (
    ModifyDrawingTool,
    VisualOverlayManager,
    promote_screen_drawing_to_window,
    visual_overlay_tools,
)
from .tools.web_app_window import (
    WebAppWindowManager,
    resolve_theme_accent_hex,
    web_app_tools,
)
from .tools.windows_apps import app_window_tools
from .tools.windows_camera import camera_tools
from .tools.windows_core import _show_windows_toast_sync, core_windows_tools
from .tools.windows_files_ps import file_and_powershell_tools
from .tools.windows_uia import uia_pilot_tools
from .tools.windows_vision import PcAnalyzeScreenVisionTool
from .tools import windows_vision as _windows_vision

logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(name)s: %(message)s")
log = logging.getLogger("jarvis.main")

_INVALID_FILENAME_CHARS_RE = re.compile(r'[<>:"/\\|?*\x00-\x1f]+')


def parse_semver_tuple(version_str: str) -> tuple[int, ...]:
    """Parses a version string like 'v5.1.0' or '5.1.0-beta.1' into a comparable integer tuple."""
    clean = str(version_str or "").strip().lstrip("vV")
    core = clean.split("-", 1)[0].split("+", 1)[0]
    nums: list[int] = []
    for part in core.split("."):
        m = re.match(r"^(\d+)", part.strip())
        nums.append(int(m.group(1)) if m else 0)
    while len(nums) < 3:
        nums.append(0)
    return tuple(nums)


def is_newer_version(latest: str, current: str) -> bool:
    """Returns True iff semver `latest` is strictly greater than `current`."""
    return parse_semver_tuple(latest) > parse_semver_tuple(current)


def sanitize_stark_drop_filename(raw_name: str | None) -> str:
    """Sanitizes an inbound Stark Drop filename safely for Windows filesystems."""
    base = Path(str(raw_name or "").replace("\\", "/")).name
    clean = _INVALID_FILENAME_CHARS_RE.sub("_", base).strip().strip(".")
    if not clean or clean in (".", ".."):
        return f"mesh_file_{int(time.time())}.bin"
    return clean[:140]


def _jarvis_downloads_dir() -> Path:
    override = os.environ.get("JARVIS_DOWNLOADS_DIR", "").strip()
    if override:
        return Path(override)
    return Path.home() / "Downloads" / "Jarvis"


class ActionRequest(BaseModel):
    action: str
    url: str | None = None
    text: str | None = None
    value: str | None = None
    command: str | None = None
    level: int | None = None
    steps: int | None = None
    mute: bool | None = None
    title: str | None = None
    message: str | None = None
    app_name: str | None = None
    window_title: str | None = None
    window_action: str | None = None
    question: str | None = None
    directive: str | None = None
    camera: str | None = None
    monitor: str | None = None
    filename: str | None = None
    data_b64: str | None = None


class BootstrapRequest(BaseModel):
    iv: str
    ciphertext: str


class DirectiveRequest(BaseModel):
    text: str
    speak: bool = True
    show_overlay: bool = False


class CommandRequest(BaseModel):
    text: str = ""
    command: str | None = None
    speak: bool = True
    show_overlay: bool = False


class PowerRequest(BaseModel):
    enabled: bool


class HudVisibleRequest(BaseModel):
    visible: bool


class ConfirmRequest(BaseModel):
    confirm_id: str | None = None
    approved: bool


class ProtocolCreateRequest(BaseModel):
    name: str
    trigger_phrase: str
    command_prompt: str
    description: str = ""


class MeshDeviceUpdateRequest(BaseModel):
    device_id: str
    display_name: str | None = None
    device_type: str | None = None
    per_device_settings: dict[str, Any] | None = None
    revoked: bool | None = None


class MeshDevicePingRequest(BaseModel):
    device_id: str


class MeshPriorityRequest(BaseModel):
    device_id: str | None = None
    category: str | None = None
    enabled: bool = True


class MeshJoinRequest(BaseModel):
    uri: str


class RemoteSessionRequest(BaseModel):
    target_device: str = ""


class VisualDismissRequest(BaseModel):
    overlay_id: str | None = None


class ImageCanvasStrokeRequest(BaseModel):
    points: list[Any]
    color: str = "amber"
    stroke_width: float = 7.0
    brush: str = "marker"
    opacity: float = 1.0


class ImageCanvasModifyShapeRequest(BaseModel):
    action: str = "move"  # "move" | "scale" | "restyle" | "delete" | "erase"
    shape_id: str | None = None
    dx: float | None = None
    dy: float | None = None
    x: float | None = None
    y: float | None = None
    scale_factor: float | None = None
    radius: float | None = None
    color: str | None = None
    brush: str | None = None
    stroke_width: float | None = None
    opacity: float | None = None
    rotation: float | None = None
    fill: Any = None
    text: str | None = None


class VisualOverlayPinRequest(BaseModel):
    pinned: bool | None = None


class VisualOverlayStrokeRequest(BaseModel):
    points: list[Any]
    color: str = "amber"
    stroke_width: float = 7.0
    brush: str = "marker"
    opacity: float = 1.0
    monitor_index: int = 0
    overlay_id: str | None = None


class VisualOverlayPromoteRequest(BaseModel):
    overlay_id: str | None = None


class ImageCanvasRetakeRequest(BaseModel):
    source: str | None = None
    camera: str | None = None
    monitor: str | None = None


class ImageCanvasSaveRequest(BaseModel):
    filename: str | None = None


class ImageCanvasBoundsRequest(BaseModel):
    x: int | None = None
    y: int | None = None
    width: int | None = None
    height: int | None = None
    position: str | None = None
    size: str | None = None
    pinned: bool | None = None
    broadcast: bool = False


class WebAppPresetRequest(BaseModel):
    preset: str
    config: dict[str, Any] | None = None
    title: str | None = None


class WebAppBoundsRequest(BaseModel):
    x: int | None = None
    y: int | None = None
    width: int | None = None
    height: int | None = None
    position: str | None = None
    size: str | None = None
    pinned: bool | None = None
    broadcast: bool = False


class NoteCreateRequest(BaseModel):
    title: str = "Untitled Note"
    content_md: str = ""
    notebook: str = "Inbox"
    tags: Any = None
    pinned: bool = False
    open_window: bool = False


class NoteUpdateRequest(BaseModel):
    title: str | None = None
    content_md: str | None = None
    notebook: str | None = None
    tags: Any = None
    pinned: bool | None = None
    archived: bool | None = None


class NoteToggleCheckboxRequest(BaseModel):
    line_index: int


class NoteExportRequest(BaseModel):
    export_path: str | None = None


class NoteOpenWindowRequest(BaseModel):
    position: str | None = None
    width: int | None = None
    height: int | None = None


class NoteCaptureScreenRequest(BaseModel):
    instruction: str = ""
    format_style: str = "bullets"
    mode: str = "auto"
    monitor: str | None = None


class NoteCaptureCameraRequest(BaseModel):
    instruction: str = ""
    format_style: str = "bullets"
    mode: str = "auto"
    camera: str | None = None


class NotesWindowBoundsRequest(BaseModel):
    x: int | None = None
    y: int | None = None
    width: int | None = None
    height: int | None = None
    position: str | None = None
    pinned: bool | None = None
    broadcast: bool = False


class GoogleConnectRequest(BaseModel):
    client_id: str | None = None
    client_secret: str | None = None
    include_enterprise_keep: bool | None = None
    await_completion: bool = False


class SpotifyConnectRequest(BaseModel):
    client_id: str | None = None
    await_completion: bool = False


class JarvisRuntime:
    def __init__(self, settings_store: SettingsStore | None = None, db: JarvisDatabase | None = None) -> None:
        self.settings_store = settings_store or SettingsStore()
        self.db = db or JarvisDatabase()
        self.ui_clients: set[WebSocket] = set()
        self.loop: asyncio.AbstractEventLoop | None = None
        self.hud_visible: bool = False
        self._hardware_enabled: bool = False

        self.sound_fx = StarkSoundEffects(lambda: self.settings_store.current.sound_effects_enabled)
        self.tts_client = GeminiTtsClient()
        self.live_client = GeminiLiveClient()
        self.arbitrator = WakeArbitrator(window_ms=65)
        self.sync_engine = SyncEngine(self.db)
        self.visual_manager = VisualOverlayManager(emit_ui=self.broadcast_ui)
        self.image_canvas_manager = ImageCanvasManager(emit_ui=self.broadcast_ui)
        self.web_app_manager = WebAppWindowManager(emit_ui=self.broadcast_ui)
        self.notes_manager = NotesManager(
            db=self.db,
            settings_store=self.settings_store,
            emit_ui=self.broadcast_ui,
            push_mesh_sync=self._push_notes_sync,
            has_image_canvases=lambda: bool(self.image_canvas_manager.list_sessions()),
        )
        self.google_client = GoogleWorkspaceClient(
            self.settings_store,
            on_token_rotated=self._on_integration_secret_rotated,
        )
        self.drive_notes_sync = GoogleDriveNotesSync(
            self.google_client,
            self.db,
            self.settings_store,
            notes_manager=self.notes_manager,
        )
        self.notes_manager.set_drive_sync_hook(self.drive_notes_sync.push_note)
        self.spotify_client = SpotifyClient(
            self.settings_store,
            on_token_rotated=self._on_integration_secret_rotated,
        )

        self.registry = ToolRegistry()
        self.registry.register_many(core_windows_tools())
        self.registry.register_many(app_window_tools())
        self.registry.register(PcGetTelemetryTool())
        self.registry.register(PcAnalyzeScreenVisionTool())
        self.registry.register_many(camera_tools())
        self.registry.register_many(uia_pilot_tools())
        self.registry.register_many(file_and_powershell_tools())
        self.registry.register_many(ecosystem_tools())
        self.registry.register_many(phone_relay_tools())
        self.registry.register_many(visual_overlay_tools(self.visual_manager))
        self.registry.register_many(image_canvas_tools(self.image_canvas_manager))
        self.registry.register(ModifyDrawingTool(self.visual_manager, self.image_canvas_manager))
        self.registry.register_many(web_app_tools(self.web_app_manager))
        self.registry.register_many(notes_tools(self.notes_manager))
        self.registry.register_many(google_workspace_tools(self.google_client, self.drive_notes_sync))
        self.registry.register(SnapAndFileTool(self.google_client, self.notes_manager))
        self.registry.register_many(spotify_tools(self.spotify_client))

        self.phone_hub = PhoneLinkHub(
            settings_store=self.settings_store,
            sync_engine=self.sync_engine,
            arbitrator=self.arbitrator,
            emit_ui=self.broadcast_ui,
            handle_remote_directive=self._handle_remote_directive,
            handle_remote_action=self.execute_quick_action,
            resolve_confirm=lambda cid, ok: self.orchestrator.resolve_confirmation(cid, ok),
            handle_remote_confirm_prompt=self._handle_remote_confirm_prompt,
            handle_remote_cancel=self._handle_remote_cancel,
            handle_phone_notification=self._handle_phone_notification,
            handle_intercom=self._handle_intercom,
            local_tool_names_provider=self.registry.names,
            list_local_tools=self.list_local_tools_payload,
            handle_invoke_tool=self._handle_invoke_remote_tool,
            handle_confirm_action=self._handle_confirm_action,
        )

        self.wake_service = WakeWordService(
            get_settings=lambda: self.settings_store.current,
            on_wake=self._on_wake_detected_from_thread,
            on_rejected_voiceprint=self._on_voiceprint_rejected_from_thread,
        )

        self.cancel_monitor = VoiceCancelMonitor(on_cancel=self._on_voice_cancel_from_thread)

        self.orchestrator = JarvisOrchestrator(
            settings_store=self.settings_store,
            db=self.db,
            registry=self.registry,
            sound_fx=self.sound_fx,
            tts_client=self.tts_client,
            telemetry_provider=telemetry_summary_line,
            phone_hub=self.phone_hub,
            emit_ui=self.broadcast_ui,
            pause_wake_word=self.wake_service.pause,
            resume_wake_word=self.wake_service.resume,
            arm_cancel_monitor=self.cancel_monitor.arm,
            disarm_cancel_monitor=self.cancel_monitor.disarm,
            live_client=self.live_client,
        )
        self.phone_hub._orchestrator = self.orchestrator
        self.phone_hub._notes_manager = self.notes_manager
        self.orchestrator.visual_manager = self.visual_manager
        self.orchestrator.image_canvas_manager = self.image_canvas_manager
        self.orchestrator.web_app_manager = self.web_app_manager
        self.orchestrator.notes_manager = self.notes_manager
        self.oauth_manager = OAuthFlowManager(
            self.settings_store,
            phone_hub=self.phone_hub,
            emit_ui=self.broadcast_ui,
            on_google_connected=self._on_google_workspace_connected,
            on_spotify_connected=self._on_spotify_connected,
        )

        self._telemetry_task: asyncio.Task | None = None
        self._clipboard_task: asyncio.Task | None = None
        self._token_sync_task: asyncio.Task | None = None
        self._last_token_sync_mono: float = -100.0
        register_token_usage_sink(self._on_token_usage_event)

    def _on_token_usage_event(self, event: dict[str, Any]) -> None:
        """Global token usage sink: persists per-mesh device spend, notifies UI, and schedules throttled mesh sync."""
        try:
            s = self.settings_store.current
            self.db.record_token_usage(
                mesh_id=s.mesh_id,
                device_id=s.device_id,
                device_name=s.device_name or socket.gethostname(),
                platform="windows",
                model=str(event.get("model") or "unknown"),
                prompt_tokens=int(event.get("prompt_tokens") or 0),
                output_tokens=int(event.get("output_tokens") or 0),
                thought_tokens=int(event.get("thought_tokens") or 0),
                cached_tokens=int(event.get("cached_tokens") or 0),
                cost_usd=float(event.get("cost_usd") or 0.0),
            )
            summary = self.db.get_mesh_token_summary(s.mesh_id, s.cost_currency)
        except Exception:
            return
        if self.loop is not None and not self.loop.is_closed():
            try:
                self.loop.call_soon_threadsafe(self._schedule_token_usage_broadcast, summary)
            except Exception:
                pass

    def _schedule_token_usage_broadcast(self, summary: dict[str, Any]) -> None:
        if self.loop is None or self.loop.is_closed():
            return
        asyncio.create_task(self.broadcast_ui({"type": "token_usage_updated", "token_usage": summary}))
        self._schedule_throttled_token_sync()

    def _schedule_throttled_token_sync(self) -> None:
        if not self.phone_hub.is_phone_connected:
            return
        now = time.monotonic()
        elapsed = now - self._last_token_sync_mono
        if elapsed >= 15.0:
            self._last_token_sync_mono = now
            asyncio.create_task(self._push_token_sync_now())
        elif self._token_sync_task is None or self._token_sync_task.done():
            delay = max(0.5, 15.0 - elapsed)
            self._token_sync_task = asyncio.create_task(self._delayed_token_sync(delay))

    async def _push_token_sync_now(self) -> None:
        try:
            await self.phone_hub.push_sync_snapshot()
        except Exception:
            pass

    async def _push_notes_sync(self) -> None:
        if getattr(self, "phone_hub", None) is None:
            return
        try:
            await self.phone_hub.push_sync_snapshot()
        except Exception:
            pass

    async def _on_integration_secret_rotated(self) -> None:
        if getattr(self, "phone_hub", None) is None:
            return
        try:
            await self.phone_hub.publish_local_global_config(broadcast=True)
        except Exception:
            pass

    async def _on_google_workspace_connected(self) -> None:
        self.google_client.clear_token_cache()
        self.drive_notes_sync.clear_cache()
        if self.settings_store.current.google_notes_drive_sync_enabled:
            async def _initial_sync() -> None:
                try:
                    await self.drive_notes_sync.sync_all()
                except Exception as exc:
                    log.debug("Initial Google Drive notes sync skipped/failed: %s", exc)

            asyncio.create_task(_initial_sync())

    async def _on_spotify_connected(self) -> None:
        self.spotify_client.clear_token_cache()

    async def _delayed_token_sync(self, delay: float) -> None:
        try:
            await asyncio.sleep(delay)
            self._last_token_sync_mono = time.monotonic()
            if self.phone_hub.is_phone_connected:
                await self.phone_hub.push_sync_snapshot()
        except asyncio.CancelledError:
            pass
        except Exception:
            pass

    async def broadcast_ui(self, payload: dict[str, Any]) -> None:
        if not self.ui_clients:
            return
        data = json.dumps(payload, ensure_ascii=False)
        dead: list[WebSocket] = []
        for ws in list(self.ui_clients):
            try:
                await ws.send_text(data)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.ui_clients.discard(ws)

    def _on_wake_detected_from_thread(self, score: float, peak_rms: float) -> None:
        if self.loop is None:
            return
        self.loop.call_soon_threadsafe(asyncio.create_task, self._handle_wake_with_arbitration(score, peak_rms))

    def _on_voiceprint_rejected_from_thread(self, sim: float) -> None:
        if self.loop is None:
            return
        self.loop.call_soon_threadsafe(
            asyncio.create_task,
            self.broadcast_ui({"type": "voiceprint_rejected", "similarity": round(sim, 3)}),
        )

    def _on_voice_cancel_from_thread(self, phrase: str) -> None:
        if self.loop is None:
            return
        self.loop.call_soon_threadsafe(
            asyncio.create_task,
            self.orchestrator.instant_voice_cancel(phrase),
        )

    async def _handle_wake_with_arbitration(self, score: float, peak_rms: float) -> None:
        cur = self.settings_store.current
        if not cur.jarvis_enabled:
            return
        claim = WakeClaim(
            device=cur.device_type or "laptop",
            peak_rms=peak_rms,
            screen_unlocked=is_screen_unlocked(),
            user_active_last_30s=(get_idle_seconds() <= 30.0),
            ts_ms=int(time.time() * 1000),
            device_id=cur.device_id,
        )
        should_wake, reason = await self.arbitrator.arbitrate_local_wake(
            local_claim=claim,
            is_peer_connected=self.phone_hub.is_phone_connected,
            send_claim_to_peer=self.phone_hub.send_wake_claim,
        )
        log.info("Wake triggered (score=%.2f rms=%.3f) -> wake=%s (%s)", score, peak_rms, should_wake, reason)
        if should_wake:
            await self.orchestrator.trigger_voice_session(source="wake_word")
        else:
            # Yielded cleanly to linked phone
            self.wake_service.resume()

    def list_local_tools_payload(self, filter_text: str = "") -> tuple[str, list[dict[str, Any]]]:
        """Returns all registered Windows tool specs (optionally filtered by substring) as text + structured payload."""
        flt = (filter_text or "").strip().lower()
        tools_list: list[dict[str, Any]] = []
        lines: list[str] = []
        for sp in self.registry.specs():
            if flt and flt not in sp.name.lower() and flt not in sp.description.lower():
                continue
            params_payload = [
                {"name": p.name, "type": p.type, "required": bool(p.required)}
                for p in sp.params
            ]
            tools_list.append(
                {
                    "name": sp.name,
                    "description": sp.description,
                    "risk": sp.risk_level.value,
                    "params": params_payload,
                }
            )
            p_str = ", ".join(f"{p['name']}{'*' if p['required'] else ''}" for p in params_payload)
            lines.append(f"- {sp.name} ({sp.risk_level.value}): {sp.description[:110]}" + (f" [params: {p_str}]" if p_str else ""))
        dev_name = self.settings_store.current.device_name or "Windows PC"
        if not tools_list:
            msg = f"No tools on {dev_name} matched filter '{filter_text}'." if flt else f"No tools registered on {dev_name}."
            return msg, []
        header = f"{dev_name} registered tools ({len(tools_list)}):"
        return header + "\n" + "\n".join(lines), tools_list

    async def _handle_invoke_remote_tool(
        self,
        tool_name: str,
        arguments: dict[str, Any],
        origin_device_id: str = "",
        live_caller: bool = False,
        return_preview: bool = False,
        from_mesh: bool = False,
        sender_name: str = "",
    ) -> tuple[bool, str, dict[str, Any] | None]:
        if not self.settings_store.current.jarvis_enabled:
            return False, "J.A.R.V.I.S. is currently switched OFF.", None
        if from_mesh and tool_name in ("pc_analyze_screen_vision", "pc_list_cameras", "pc_look_with_camera"):
            sender = sender_name or "Mesh Device"
            banner = f"Camera/Screen inspected via Mesh by {sender}"
            await asyncio.to_thread(_show_windows_toast_sync, "J.A.R.V.I.S. Privacy Alert", banner)
            await self.broadcast_ui({"type": "mesh_toast", "level": "warn", "message": banner})
        res = await self.orchestrator.execute_remote_tool(
            tool_name=tool_name,
            arguments=arguments,
            origin_device_id=origin_device_id or None,
            live_caller=live_caller,
            return_preview=return_preview,
        )
        return res.success, res.output, res.data

    async def _handle_confirm_action(
        self, confirm_id: str, approved: bool
    ) -> tuple[bool, str, dict[str, Any] | None]:
        return await self.orchestrator.resolve_parked_confirm(confirm_id, approved)

    async def _handle_remote_directive(
        self,
        directive: str,
        origin_device_id: str = "",
        request_id: str = "",
        speak_on_target: bool = False,
        reset_session: bool = False,
        live_caller: bool = False,
        return_preview: bool = False,
    ) -> str:
        if not self.settings_store.current.jarvis_enabled:
            return "J.A.R.V.I.S. is currently switched OFF."
        if not directive:
            return "Empty directive."
        # Keep the J.A.R.V.I.S. HUD overlay hidden during remote mesh directives so it never
        # covers browsers or desktop windows while the PC visual pilot clicks and types on screen.
        return await self.orchestrator.run_text_directive(
            directive,
            speak=bool(speak_on_target),
            show_overlay=False,
            from_phone_relay=True,
            origin_device_id=origin_device_id or None,
            request_id=request_id or None,
            reset_session=bool(reset_session),
            live_caller=bool(live_caller),
            return_preview=bool(return_preview),
        )

    async def _handle_remote_confirm_prompt(self, confirm_id: str, tool_name: str, summary: str) -> bool:
        return await self.orchestrator.request_remote_confirmation(confirm_id, tool_name, summary)

    async def _handle_remote_cancel(self) -> None:
        await self.orchestrator.instant_voice_cancel("phone_cancel", propagate_remote=False)

    async def _handle_phone_notification(self, app_name: str, title: str, text: str) -> None:
        body = f"{title}: {text}" if text and text != title else title
        await asyncio.to_thread(_show_windows_toast_sync, f"{app_name} · Phone", body)
        await self.broadcast_ui({"type": "phone_notification", "app": app_name, "title": title, "text": text})

    async def _handle_intercom(self, sender_name: str, message: str, speak: bool = True) -> None:
        if not self.settings_store.current.jarvis_enabled:
            return
        clean = (message or "").strip()
        if not clean:
            return
        sender = (sender_name or "Mesh Device").strip()
        toast_text = f"Intercom from {sender}: {clean}"
        self.sound_fx.play(StarkCue.WAKE)
        await asyncio.to_thread(_show_windows_toast_sync, f"Intercom · {sender}", clean)
        await self.broadcast_ui(
            {
                "type": "intercom",
                "sender_name": sender,
                "message": clean,
                "toast": toast_text,
            }
        )
        if speak:
            await self.orchestrator.speak_announcement(clean, caption=toast_text)

    async def execute_quick_action(self, action: str, payload: dict[str, Any]) -> tuple[bool, str]:
        """Handles backward-compatible pc-bridge /action and direct phone relay tool shortcuts."""
        if not self.settings_store.current.jarvis_enabled:
            return False, "J.A.R.V.I.S. is currently switched OFF."
        from .tools.base import ToolContext

        ctx = ToolContext(
            settings_store=self.settings_store,
            db=self.db,
            gemini_factory=self.orchestrator.build_gemini_client,
            phone_hub=self.phone_hub,
            notify_ui=self.broadcast_ui,
            orchestrator=self.orchestrator,
            image_canvas_manager=self.image_canvas_manager,
            web_app_manager=self.web_app_manager,
            notes_manager=self.notes_manager,
        )
        act = action.strip().lower()

        if act == "status":
            t = await asyncio.to_thread(collect_telemetry)
            return True, telemetry_summary_line()
        if act in ("open_url", "media_handoff"):
            res = await self.registry.get("pc_open_url").execute(
                {"url": payload.get("url") or payload.get("value") or payload.get("text")}, ctx
            )  # type: ignore
            return res.success, res.output
        if act == "intercom":
            msg_text = str(payload.get("message") or payload.get("value") or payload.get("text") or "").strip()
            if not msg_text:
                return False, "Missing intercom message."
            sender = str(payload.get("sender_name") or payload.get("_sender_name") or "Mesh Device")
            await self._handle_intercom(sender, msg_text, speak=bool(payload.get("speak", True)))
            return True, f"Intercom announced on {self.settings_store.current.device_name}."
        if act in ("clipboard", "set_clipboard"):
            txt = str(payload.get("value") or payload.get("text") or "")
            if not txt:
                return False, "Missing clipboard text."
            import subprocess
            import sys

            if sys.platform == "win32":
                proc = subprocess.Popen(
                    ["clip.exe"], stdin=subprocess.PIPE, creationflags=subprocess.CREATE_NO_WINDOW
                )
                proc.communicate(txt.encode("utf-16-le"))
            return True, f"Copied {len(txt)} characters to Windows clipboard."
        if act in ("media", "media_play_pause", "media_pause", "media_next", "media_prev"):
            cmd_map = {
                "media_play_pause": "play_pause",
                "media_pause": "pause",
                "media_next": "next",
                "media_prev": "previous",
            }
            cmd = cmd_map.get(act) or payload.get("command") or "play_pause"
            res = await self.registry.get("pc_media_control").execute({"command": cmd}, ctx)  # type: ignore
            return res.success, res.output
        if act in ("volume_mute", "volume_up", "volume_down"):
            cmd = "mute" if act == "volume_mute" else act
            res = await self.registry.get("pc_media_control").execute({"command": cmd}, ctx)  # type: ignore
            return res.success, res.output
        if act == "volume":
            res = await self.registry.get("pc_set_volume").execute(
                {"level": payload.get("level"), "mute": payload.get("mute")}, ctx
            )  # type: ignore
            return res.success, res.output
        if act == "brightness":
            lvl = payload.get("level") if payload.get("level") is not None else payload.get("value")
            res = await self.registry.get("pc_set_brightness").execute({"level": int(lvl or 60)}, ctx)  # type: ignore
            return res.success, res.output
        if act == "notify":
            res = await self.registry.get("pc_notify").execute(
                {
                    "title": payload.get("title") or "J.A.R.V.I.S.",
                    "message": payload.get("message") or payload.get("value") or payload.get("text") or "",
                },
                ctx,
            )  # type: ignore
            return res.success, res.output
        if act in ("lock", "lock_pc"):
            res = await self.registry.get("pc_lock").execute({}, ctx)  # type: ignore
            return res.success, res.output
        if act == "launch_app":
            res = await self.registry.get("pc_launch_app").execute(
                {"app_name": payload.get("app_name") or payload.get("value") or payload.get("text")}, ctx
            )  # type: ignore
            return res.success, res.output
        if act == "window_control":
            res = await self.registry.get("pc_window_control").execute(
                {
                    "window_title": payload.get("window_title") or payload.get("title") or payload.get("value") or "",
                    "action": payload.get("window_action") or payload.get("command") or "focus",
                },
                ctx,
            )  # type: ignore
            return res.success, res.output
        if act == "telemetry":
            res = await self.registry.get("pc_get_telemetry").execute({}, ctx)  # type: ignore
            return res.success, res.output
        if act == "analyze_screen":
            if payload.get("_from_mesh"):
                sender = str(payload.get("_sender_name") or "Mesh Device")
                banner = f"Camera/Screen inspected via Mesh by {sender}"
                await asyncio.to_thread(_show_windows_toast_sync, "J.A.R.V.I.S. Privacy Alert", banner)
                await self.broadcast_ui({"type": "mesh_toast", "level": "warn", "message": banner})
            res = await self.registry.get("pc_analyze_screen_vision").execute(
                {
                    "question": payload.get("question") or payload.get("value") or payload.get("text") or "What is on the screens?",
                    "monitor": payload.get("monitor") or "all",
                },
                ctx,
            )  # type: ignore
            return res.success, res.output
        if act == "get_clipboard":
            clip = await asyncio.to_thread(get_windows_clipboard_sync)
            if not clip:
                return True, "(Windows clipboard is empty)"
            return True, clip[:8000]
        if act == "get_active_url":
            url = await asyncio.to_thread(get_active_browser_url_sync)
            if not url:
                return False, "No active browser URL detected on PC."
            return True, url
        if act == "list_cameras":
            if payload.get("_from_mesh"):
                sender = str(payload.get("_sender_name") or "Mesh Device")
                banner = f"Camera/Screen inspected via Mesh by {sender}"
                await asyncio.to_thread(_show_windows_toast_sync, "J.A.R.V.I.S. Privacy Alert", banner)
                await self.broadcast_ui({"type": "mesh_toast", "level": "warn", "message": banner})
            res = await self.registry.get("pc_list_cameras").execute({}, ctx)  # type: ignore
            return res.success, res.output
        if act in ("look_with_camera", "camera_peek"):
            if payload.get("_from_mesh"):
                sender = str(payload.get("_sender_name") or "Mesh Device")
                banner = f"Camera/Screen inspected via Mesh by {sender}"
                await asyncio.to_thread(_show_windows_toast_sync, "J.A.R.V.I.S. Privacy Alert", banner)
                await self.broadcast_ui({"type": "mesh_toast", "level": "warn", "message": banner})
            res = await self.registry.get("pc_look_with_camera").execute(
                {
                    "question": payload.get("question") or payload.get("value") or payload.get("text") or "Describe what the PC camera sees.",
                    "camera": payload.get("camera") or payload.get("lens") or "all",
                },
                ctx,
            )  # type: ignore
            return res.success, res.output
        if act in ("ring_locator", "ping_device"):
            dev_name = self.settings_store.current.device_name or socket.gethostname()
            self.sound_fx.play(StarkCue.LOCATOR)
            await asyncio.to_thread(
                _show_windows_toast_sync,
                "J.A.R.V.I.S. Device Locator",
                f"Ping received on {dev_name}.",
            )
            return True, f"Locator chime played on {dev_name}."
        if act == "cancel_pc":
            await self.orchestrator.instant_voice_cancel("phone_cancel", propagate_remote=False)
            return True, "Cancelled active PC task."
        if act == "receive_file":
            raw_b64 = str(payload.get("data_b64") or "")
            fname = sanitize_stark_drop_filename(payload.get("filename"))
            sender = str(payload.get("sender_name") or payload.get("_sender_name") or "Mesh Device")
            if not raw_b64:
                return False, "Missing file data."
            try:
                raw_bytes = base64.b64decode(raw_b64)
            except Exception:
                return False, "Invalid base64 file data."
            if len(raw_bytes) > 25 * 1024 * 1024:
                return False, "File exceeds 25 MB Stark Drop limit."
            dest_dir = _jarvis_downloads_dir()
            dest_dir.mkdir(parents=True, exist_ok=True)
            dest = dest_dir / fname
            if dest.exists():
                stem, suffix = dest.stem, dest.suffix
                for idx in range(1, 1000):
                    cand = dest_dir / f"{stem}_{idx}{suffix}"
                    if not cand.exists():
                        dest = cand
                        break
            await asyncio.to_thread(dest.write_bytes, raw_bytes)
            toast_body = f"Received {dest.name} from {sender}"
            await asyncio.to_thread(_show_windows_toast_sync, "J.A.R.V.I.S. Stark Drop", toast_body)
            await self.broadcast_ui({"type": "mesh_toast", "message": toast_body})
            return True, f"Received {dest.name} from {sender} -> saved to {dest}."
        if act == "run_directive":
            reply = await self._handle_remote_directive(
                str(payload.get("directive") or payload.get("value") or payload.get("text") or "")
            )
            return True, reply
        return False, f"Unknown PC action '{act}'."

    async def set_power_enabled(self, enabled: bool) -> dict[str, Any]:
        """Toggles device-local Master Power (ON <-> OFF / Anti-Cheat Safe Standby)."""
        next_enabled = bool(enabled)
        updated = self.settings_store.update({"jarvis_enabled": next_enabled})

        if not next_enabled:
            self.orchestrator.cancel_active_turn()
            if self.orchestrator.state != "IDLE":
                await self.orchestrator._set_state("IDLE", "", overlay_visible=False)
            await asyncio.to_thread(self.wake_service.stop)
            await asyncio.to_thread(self.cancel_monitor.stop)
            await self.visual_manager.dismiss(None)
            await self.image_canvas_manager.close(None)
            await self.web_app_manager.close(None)
            await self.notes_manager.close_window()
            await self.broadcast_ui(
                {
                    "type": "power_state",
                    "enabled": False,
                    "wake_word_running": False,
                }
            )
            await self.broadcast_ui({"type": "settings", "settings": updated.public_dict()})
            return {"ok": True, "enabled": False, "wake_word_running": False}

        if self._hardware_enabled:
            self.cancel_monitor.start()
            if updated.wake_word_enabled:
                self.wake_service.resume()
                self.wake_service.start()

        wake_running = self.wake_service.is_running
        await self.broadcast_ui(
            {
                "type": "power_state",
                "enabled": True,
                "wake_word_running": wake_running,
            }
        )
        await self.broadcast_ui({"type": "settings", "settings": updated.public_dict()})
        return {"ok": True, "enabled": True, "wake_word_running": wake_running}

    async def start(self, enable_hardware: bool = True) -> None:
        self.loop = asyncio.get_running_loop()
        self._hardware_enabled = bool(enable_hardware)
        register_token_usage_sink(self._on_token_usage_event)
        self.phone_hub.publish_self_device(bump_updated_at=False)
        self.orchestrator.start_background_tasks()
        if enable_hardware:
            if self.settings_store.current.jarvis_enabled:
                self.cancel_monitor.start()
                if self.settings_store.current.wake_word_enabled:
                    self.wake_service.start()
            self.phone_hub.start_mdns(self.settings_store.current.server_port)
            self.phone_hub.connect_known_mesh_hosts()
            self._telemetry_task = asyncio.create_task(self._telemetry_broadcast_loop())
            self._clipboard_task = asyncio.create_task(self._clipboard_watcher_loop())

    async def stop(self) -> None:
        unregister_token_usage_sink(self._on_token_usage_event)
        if self._telemetry_task and not self._telemetry_task.done():
            self._telemetry_task.cancel()
        if self._clipboard_task and not self._clipboard_task.done():
            self._clipboard_task.cancel()
        if self._token_sync_task and not self._token_sync_task.done():
            self._token_sync_task.cancel()
        self.visual_manager.stop()
        self.image_canvas_manager.stop()
        self.web_app_manager.stop()
        self.oauth_manager.stop_all()
        self.orchestrator.stop_background_tasks()
        self.cancel_monitor.stop()
        self.wake_service.stop()
        await self.phone_hub.stop_outbound_peers()
        self.phone_hub.stop_mdns()
        self.db.close()

    async def _maybe_broadcast_telemetry(self) -> bool:
        """Polls & broadcasts telemetry ONLY when J.A.R.V.I.S. is ON, HUD is visible, and UI clients are connected."""
        if (
            not self.settings_store.current.jarvis_enabled
            or not self.hud_visible
            or not self.ui_clients
        ):
            return False
        t = await asyncio.to_thread(collect_telemetry)
        await self.broadcast_ui(
            {
                "type": "telemetry",
                "telemetry": t,
                "wake_word_running": self.wake_service.is_running,
            }
        )
        return True

    async def _telemetry_broadcast_loop(self) -> None:
        tick = 0
        while True:
            try:
                await asyncio.sleep(5.0)
                tick += 1
                if not self.settings_store.current.jarvis_enabled:
                    continue
                if tick % 12 == 0:
                    await self.phone_hub.refresh_self_endpoints_if_changed()
                await self._maybe_broadcast_telemetry()
            except asyncio.CancelledError:
                break
            except Exception:
                pass

    async def _clipboard_watcher_loop(self) -> None:
        """Opt-in live clipboard auto-sync watcher (STRICTLY OFF by default, Privacy Shielded & loop-guarded)."""
        while True:
            try:
                await asyncio.sleep(1.2)
                if not self.settings_store.current.jarvis_enabled:
                    continue
                if not self.settings_store.current.live_clipboard_auto_sync:
                    continue
                if not self.phone_hub.is_phone_connected:
                    continue
                title = await asyncio.to_thread(get_foreground_window_title)
                clip = await asyncio.to_thread(get_windows_clipboard_sync)
                if clip:
                    await self.phone_hub.process_local_clipboard_change(clip, title)
            except asyncio.CancelledError:
                break
            except Exception:
                pass


def create_app(
    settings_store: SettingsStore | None = None,
    db: JarvisDatabase | None = None,
    enable_hardware: bool = True,
) -> FastAPI:
    runtime = JarvisRuntime(settings_store=settings_store, db=db)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        await runtime.start(enable_hardware=enable_hardware)
        try:
            yield
        finally:
            await runtime.stop()

    app = FastAPI(title="J.A.R.V.I.S. for Windows Core", version=__version__, lifespan=lifespan)
    app.state.runtime = runtime

    app.add_middleware(
        CORSMiddleware,
        allow_origins=["http://127.0.0.1:5173", "http://localhost:5173", "app://.", "file://"],
        allow_credentials=True,
        allow_methods=["*"],
        allow_headers=["*"],
    )

    def _require_bearer(authorization: str | None) -> None:
        expected = runtime.settings_store.current.pc_bridge_token
        if not authorization or not authorization.startswith("Bearer "):
            raise HTTPException(status_code=401, detail="Missing Bearer token.")
        supplied = authorization[7:].strip()
        if not hmac.compare_digest(supplied, expected):
            raise HTTPException(status_code=403, detail="Invalid Bearer token.")

    def _require_localhost(request: Request) -> None:
        host = request.client.host if request.client else ""
        if host not in ("127.0.0.1", "::1", "localhost", "testclient"):
            raise HTTPException(status_code=403, detail="Local UI endpoint restricted to localhost.")

    def _check_ws_token(ws: WebSocket) -> bool:
        token = ws.query_params.get("token") or ""
        if not token:
            auth = ws.headers.get("authorization") or ""
            if auth.startswith("Bearer "):
                token = auth[7:].strip()
        if not token:
            return False
        cur = runtime.settings_store.current
        if cur.pc_bridge_token and hmac.compare_digest(token, cur.pc_bridge_token):
            return True
        if cur.mesh_secret and hmac.compare_digest(token, cur.mesh_secret):
            return True
        return False

    # --- Public / Phone-facing Endpoints ---

    @app.get("/health")
    async def health() -> dict[str, Any]:
        cur = runtime.settings_store.current
        return {
            "status": "online",
            "app": "jarvis-windows",
            "version": __version__,
            "hostname": socket.gethostname(),
            "device_id": cur.device_id,
            "device_name": cur.device_name,
            "device_type": cur.device_type,
            "mesh_id": cur.mesh_id,
            "lan_ip": detect_lan_ipv4(),
            "port": cur.server_port,
            "phone_connected": runtime.phone_hub.is_phone_connected,
            "mesh_devices_count": len(runtime.phone_hub.list_mesh_devices_with_status()),
            "tools": len(runtime.registry.names()),
            "jarvis_enabled": bool(cur.jarvis_enabled),
            "desktop_interactive": (
                await asyncio.to_thread(_windows_vision.is_desktop_interactive)
                if cur.jarvis_enabled
                else False
            ),
        }

    @app.get("/status")
    async def status(authorization: str | None = Header(default=None)) -> dict[str, Any]:
        _require_bearer(authorization)
        return {
            "status": "online",
            "version": __version__,
            "hostname": socket.gethostname(),
            "telemetry": await asyncio.to_thread(collect_telemetry),
            "phone": runtime.phone_hub.phone_status,
        }

    @app.post("/action")
    async def rest_action(body: ActionRequest, authorization: str | None = Header(default=None)) -> dict[str, Any]:
        _require_bearer(authorization)
        ok, msg = await runtime.execute_quick_action(body.action, body.model_dump(exclude_none=True))
        return {"ok": ok, "message": msg}

    @app.post("/pair/bootstrap")
    async def pair_bootstrap(body: BootstrapRequest, authorization: str | None = Header(default=None)) -> dict[str, Any]:
        _require_bearer(authorization)
        try:
            return await runtime.phone_hub.handle_bootstrap_upload(body.iv, body.ciphertext)
        except Exception as exc:
            raise HTTPException(status_code=400, detail=str(exc))

    @app.websocket("/ws/phone")
    async def ws_phone(ws: WebSocket) -> None:
        if not _check_ws_token(ws):
            await ws.close(code=4403)
            return
        await runtime.phone_hub.handle_phone_websocket(ws)

    @app.websocket("/ws/mesh")
    async def ws_mesh(ws: WebSocket) -> None:
        if not _check_ws_token(ws):
            await ws.close(code=4403)
            return
        await runtime.phone_hub.handle_phone_websocket(ws)

    # --- Localhost-Only Electron UI Endpoints ---

    @app.websocket("/ws/ui")
    async def ws_ui(ws: WebSocket) -> None:
        host = ws.client.host if ws.client else ""
        if host not in ("127.0.0.1", "::1", "localhost", "testclient"):
            await ws.close(code=4403)
            return
        await ws.accept()
        cur_init = runtime.settings_store.current
        # Push initial snapshot BEFORE registering in broadcast set so 'init' is ALWAYS the first frame
        await ws.send_text(
            json.dumps(
                {
                    "type": "init",
                    "state": runtime.orchestrator.state,
                    "jarvis_enabled": bool(cur_init.jarvis_enabled),
                    "pendingConfirmation": runtime.orchestrator.pending_confirmation_payload,
                    "settings": cur_init.public_dict(),
                    "phone": runtime.phone_hub.phone_status,
                    "mesh_devices": runtime.phone_hub.list_mesh_devices_with_status(),
                    "remote_session": runtime.orchestrator.get_remote_session_state(),
                    "telemetry": (
                        await asyncio.to_thread(collect_telemetry)
                        if cur_init.jarvis_enabled
                        else None
                    ),
                    "wake_word_running": runtime.wake_service.is_running,
                    "visual_overlays": runtime.visual_manager.active_items(),
                    "visual_can_undo": runtime.visual_manager.can_undo,
                    "visual_can_redo": runtime.visual_manager.can_redo,
                    "image_canvases": runtime.image_canvas_manager.list_sessions(),
                    "web_apps": runtime.web_app_manager.list_sessions(),
                    "web_app_presets": runtime.web_app_manager.preset_catalog(),
                    "notes": runtime.db.list_notes(),
                    "notes_state": runtime.notes_manager.get_state_payload(),
                    "integrations_status": runtime.oauth_manager.get_status(),
                    "token_usage": runtime.db.get_mesh_token_summary(cur_init.mesh_id, cur_init.cost_currency),
                },
                ensure_ascii=False,
            )
        )
        runtime.ui_clients.add(ws)
        try:
            while True:
                raw = await ws.receive_text()
                msg = json.loads(raw)
                t = msg.get("type")
                if t == "wake":
                    if runtime.settings_store.current.jarvis_enabled:
                        await runtime.orchestrator.trigger_voice_session(source=str(msg.get("source") or "ui"))
                elif t == "cancel":
                    await runtime.orchestrator.instant_voice_cancel("ui_cancel", propagate_remote=True)
                elif t == "confirm":
                    cid = msg.get("confirm_id")
                    approved = bool(msg.get("approved"))
                    if not runtime.orchestrator.resolve_confirmation(cid, approved) and cid:
                        asyncio.create_task(runtime.orchestrator.resolve_parked_confirm(str(cid), approved))
                elif t in ("directive", "command"):
                    if not runtime.settings_store.current.jarvis_enabled:
                        continue
                    text = str(msg.get("text") or msg.get("command") or "").strip()
                    if text:
                        asyncio.create_task(
                            runtime.orchestrator.run_text_directive(
                                text, speak=bool(msg.get("speak", True)), show_overlay=bool(msg.get("show_overlay", False))
                            )
                        )
                elif t == "dismiss_visual":
                    oid = msg.get("overlay_id")
                    await runtime.visual_manager.dismiss(str(oid).strip() if oid else None)
        except WebSocketDisconnect:
            pass
        finally:
            runtime.ui_clients.discard(ws)

    @app.get("/ui/bootstrap")
    async def ui_bootstrap(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        cur = runtime.settings_store.current
        return {
            "version": __version__,
            "hostname": socket.gethostname(),
            "lan_ip": detect_lan_ipv4(),
            "state": runtime.orchestrator.state,
            "jarvis_enabled": bool(cur.jarvis_enabled),
            "settings": cur.public_dict(),
            "telemetry": (
                await asyncio.to_thread(collect_telemetry)
                if cur.jarvis_enabled
                else None
            ),
            "phone": runtime.phone_hub.phone_status,
            "mesh_devices": runtime.phone_hub.list_mesh_devices_with_status(),
            "remote_session": runtime.orchestrator.get_remote_session_state(),
            "wake_word_running": runtime.wake_service.is_running,
            "wake_word_error": runtime.wake_service.last_error,
            "memories": runtime.db.list_memories(),
            "protocols": runtime.db.list_protocols(),
            "reminders": runtime.db.list_reminders(active_only=False),
            "audit_logs": runtime.db.list_audit_logs(50),
            "tools_count": len(runtime.registry.names()),
            "visual_overlays": runtime.visual_manager.active_items(),
            "image_canvases": runtime.image_canvas_manager.list_sessions(),
            "web_apps": runtime.web_app_manager.list_sessions(),
            "web_app_presets": runtime.web_app_manager.preset_catalog(),
            "notes": runtime.db.list_notes(),
            "notes_state": runtime.notes_manager.get_state_payload(),
            "integrations_status": runtime.oauth_manager.get_status(),
            "token_usage": runtime.db.get_mesh_token_summary(cur.mesh_id, cur.cost_currency),
        }

    async def _build_about_payload() -> dict[str, Any]:
        cur = runtime.settings_store.current
        mesh_devices = runtime.phone_hub.list_mesh_devices_with_status()
        online_count = sum(1 for d in mesh_devices if d.get("online"))
        is_oai = (cur.provider or "GEMINI").upper() == "OPENAI_COMPATIBLE"
        active_model = cur.open_ai_model if is_oai else cur.gemini_model

        en_voice = cur.resolve_voice_for_language("en")
        de_voice = cur.resolve_voice_for_language("de")
        en_label = VOICE_NAME_MAP.get(en_voice, en_voice)
        de_label = VOICE_NAME_MAP.get(de_voice, de_voice)
        dsp_suffix = " + Stark DSP" if cur.intercom_dsp_enabled else ""

        if not cur.tts_enabled:
            voice_engine = "TTS Muted"
        elif cur.has_distinct_bilingual_voices() and cur.neural_jarvis_voice and cur.gemini_api_key.strip():
            voice_engine = f"Gemini 3.8 Neural (EN: {en_label} / DE: {de_label}){dsp_suffix}"
        elif (
            (cur.provider or "GEMINI").upper() == "GEMINI"
            and cur.live_voice_mode_enabled
            and not cur.has_distinct_bilingual_voices()
            and cur.gemini_api_key.strip()
        ):
            live_model = runtime.live_client.cached_model or cur.live_voice_model or "gemini-4-live"
            single_label = de_label if (cur.language_mode or "").upper() == "GERMAN_ONLY" else en_label
            voice_engine = f"Gemini Live ({live_model}, {single_label}) + Gemini 3.8 TTS{dsp_suffix}"
        elif cur.neural_jarvis_voice and cur.gemini_api_key.strip():
            tts_model = runtime.tts_client.cached_model or "gemini-3.8-flash-lite-tts"
            voice_engine = f"Gemini Neural ({tts_model}){dsp_suffix}"
        else:
            voice_engine = "Offline Windows SAPI"

        return {
            "name": APP_NAME,
            "acronym": APP_ACRONYM,
            "version": __version__,
            "build": APP_BUILD,
            "repo_url": REPO_URL,
            "releases_url": RELEASES_URL,
            "device_name": cur.device_name,
            "device_type": cur.device_type,
            "platform": "windows",
            "mesh_id": cur.mesh_id,
            "mesh_devices_count": len(mesh_devices),
            "mesh_online_count": online_count,
            "provider": cur.provider,
            "active_model": active_model,
            "thinking_level": cur.thinking_level,
            "auto_escalate_strong_model": bool(cur.auto_escalate_strong_model),
            "strong_model": cur.strong_model,
            "live_voice_mode_enabled": bool(cur.live_voice_mode_enabled),
            "live_voice_model": runtime.live_client.cached_model or cur.live_voice_model,
            "max_agent_steps": cur.max_agent_steps,
            "cost_currency": cur.cost_currency,
            "voice_engine": voice_engine,
            "tools_count": len(runtime.registry.names()),
            "desktop_interactive": await asyncio.to_thread(_windows_vision.is_desktop_interactive),
            "token_usage": runtime.db.get_mesh_token_summary(cur.mesh_id, cur.cost_currency),
        }

    @app.get("/ui/about")
    async def ui_about(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        return await _build_about_payload()

    @app.get("/about")
    async def about(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        return await _build_about_payload()

    async def _reset_mesh_tokens() -> dict[str, Any]:
        cur = runtime.settings_store.current
        summary = runtime.db.reset_mesh_token_usage(
            mesh_id=cur.mesh_id,
            self_device_id=cur.device_id,
            self_device_name=cur.device_name or socket.gethostname(),
            platform="windows",
            currency=cur.cost_currency,
        )
        await runtime.broadcast_ui({"type": "token_usage_updated", "token_usage": summary})
        await runtime.phone_hub.push_sync_snapshot()
        return {"ok": True, "token_usage": summary}

    @app.post("/token-usage/reset")
    async def token_usage_reset(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        return await _reset_mesh_tokens()

    @app.post("/ui/token-usage/reset")
    async def ui_token_usage_reset(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        return await _reset_mesh_tokens()

    @app.get("/ui/check-update")
    async def ui_check_update(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        try:
            async with httpx.AsyncClient(timeout=httpx.Timeout(8.0, connect=4.0)) as client:
                resp = await client.get(
                    LATEST_RELEASE_API_URL,
                    headers={
                        "Accept": "application/vnd.github+json",
                        "User-Agent": f"JARVIS-Windows/{__version__}",
                    },
                )
            if resp.status_code == 404:
                return {
                    "ok": True,
                    "current_version": __version__,
                    "latest_version": __version__,
                    "tag_name": f"v{__version__}",
                    "update_available": False,
                    "release_url": RELEASES_URL,
                    "release_name": "",
                    "published_at": "",
                    "notes": "No public GitHub release found yet.",
                }
            if resp.status_code >= 400:
                return {
                    "ok": False,
                    "current_version": __version__,
                    "update_available": False,
                    "release_url": RELEASES_URL,
                    "error": f"GitHub API returned HTTP {resp.status_code}.",
                }
            data = resp.json() or {}
            tag = str(data.get("tag_name") or "").strip()
            latest_ver = tag.lstrip("vV") or __version__
            newer = is_newer_version(latest_ver, __version__)
            return {
                "ok": True,
                "current_version": __version__,
                "latest_version": latest_ver,
                "tag_name": tag or f"v{latest_ver}",
                "update_available": newer,
                "release_url": str(data.get("html_url") or RELEASES_URL),
                "release_name": str(data.get("name") or tag),
                "published_at": str(data.get("published_at") or ""),
                "notes": str(data.get("body") or "")[:600],
            }
        except Exception as exc:
            return {
                "ok": False,
                "current_version": __version__,
                "update_available": False,
                "release_url": RELEASES_URL,
                "error": f"Could not check GitHub releases: {exc}",
            }

    @app.patch("/ui/settings")
    async def ui_update_settings(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        patch = await request.json()
        if not isinstance(patch, dict):
            raise HTTPException(status_code=400, detail="Expected JSON object.")
        # Never overwrite secrets with empty mask unless explicitly cleared via dedicated key
        power_patch_present = "jarvis_enabled" in patch and patch["jarvis_enabled"] is not None
        power_target = bool(patch.pop("jarvis_enabled")) if power_patch_present else None
        updated = runtime.settings_store.update(patch) if patch else runtime.settings_store.current
        if power_patch_present and power_target is not None:
            await runtime.set_power_enabled(power_target)
            updated = runtime.settings_store.current
        elif "wake_word_enabled" in patch and runtime._hardware_enabled and updated.jarvis_enabled:
            if updated.wake_word_enabled:
                runtime.wake_service.resume()
                runtime.wake_service.start()
            else:
                await asyncio.to_thread(runtime.wake_service.stop)
        identity_or_local_keys = set(PER_DEVICE_SETTING_KEYS) | {"device_name", "device_type"}
        global_changed = any(k in GLOBAL_CONFIG_KEYS for k in patch.keys())
        local_dev_changed = any(k in identity_or_local_keys for k in patch.keys())

        if local_dev_changed:
            runtime.phone_hub.publish_self_device(bump_updated_at=True)
            await runtime.broadcast_ui(
                {"type": "mesh_devices_updated", "devices": runtime.phone_hub.list_mesh_devices_with_status()}
            )
            if not global_changed:
                await runtime.phone_hub.push_sync_snapshot()
        if global_changed:
            await runtime.phone_hub.publish_local_global_config(broadcast=True)
        if "notes_mirror_dir" in patch and updated.notes_mirror_dir:
            await asyncio.to_thread(runtime.notes_manager.sync_all_to_mirror_dir)
        google_keys_touched = any(k.startswith("google_") for k in patch.keys())
        spotify_keys_touched = any(k.startswith("spotify_") for k in patch.keys())
        if google_keys_touched:
            runtime.google_client.clear_token_cache()
            runtime.drive_notes_sync.clear_cache()
        if spotify_keys_touched:
            runtime.spotify_client.clear_token_cache()

        pub = updated.public_dict()
        await runtime.broadcast_ui({"type": "settings", "settings": pub})
        if google_keys_touched or spotify_keys_touched:
            await runtime.broadcast_ui({"type": "integrations_status", **runtime.oauth_manager.get_status()})
        resp_body: dict[str, Any] = {"ok": True, "settings": pub}
        if "cost_currency" in patch:
            summary = runtime.db.get_mesh_token_summary(updated.mesh_id, updated.cost_currency)
            await runtime.broadcast_ui({"type": "token_usage_updated", "token_usage": summary})
            resp_body["token_usage"] = summary
        return resp_body

    @app.post("/ui/power")
    async def ui_power(body: PowerRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        return await runtime.set_power_enabled(bool(body.enabled))

    @app.post("/ui/hud-visible")
    async def ui_hud_visible(body: HudVisibleRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        was_visible = runtime.hud_visible
        runtime.hud_visible = bool(body.visible)
        telemetry_pushed = False
        if runtime.hud_visible and not was_visible and runtime.settings_store.current.jarvis_enabled:
            if runtime.ui_clients:
                t = await asyncio.to_thread(collect_telemetry)
                await runtime.broadcast_ui(
                    {
                        "type": "telemetry",
                        "telemetry": t,
                        "wake_word_running": runtime.wake_service.is_running,
                    }
                )
                telemetry_pushed = True
        return {
            "ok": True,
            "visible": runtime.hud_visible,
            "telemetry_pushed": telemetry_pushed,
        }

    @app.post("/ui/wake")
    async def ui_wake(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        if not runtime.settings_store.current.jarvis_enabled:
            return {
                "ok": False,
                "enabled": False,
                "message": "J.A.R.V.I.S. is currently switched OFF.",
            }
        await runtime.orchestrator.trigger_voice_session(source="hotkey")
        return {"ok": True}

    @app.post("/ui/cancel")
    async def ui_cancel(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        await runtime.orchestrator.instant_voice_cancel("ui_cancel", propagate_remote=True)
        return {"ok": True}

    @app.post("/ui/confirm")
    async def ui_confirm(body: ConfirmRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok = runtime.orchestrator.resolve_confirmation(body.confirm_id, body.approved)
        if not ok and body.confirm_id:
            p_ok, p_msg, _p_data = await runtime.orchestrator.resolve_parked_confirm(body.confirm_id, body.approved)
            return {"ok": p_ok, "message": p_msg}
        return {"ok": ok}

    @app.get("/ui/visuals")
    async def ui_get_visuals(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        return {
            "ok": True,
            "items": runtime.visual_manager.active_items(),
            "can_undo": runtime.visual_manager.can_undo,
            "can_redo": runtime.visual_manager.can_redo,
        }

    @app.post("/ui/visuals/dismiss")
    async def ui_dismiss_visuals(
        request: Request, body: VisualDismissRequest | None = None
    ) -> dict[str, Any]:
        _require_localhost(request)
        oid = body.overlay_id if body else None
        removed, remaining = await runtime.visual_manager.dismiss(oid)
        return {"ok": True, "removed": removed, "items": remaining}

    @app.post("/visual-overlay/{overlay_id}/pin")
    async def visual_overlay_pin(
        overlay_id: str,
        request: Request,
        body: VisualOverlayPinRequest | None = None,
    ) -> dict[str, Any]:
        _require_localhost(request)
        entry, items, err = await runtime.visual_manager.set_pinned(
            overlay_id,
            pinned=body.pinned if body is not None else None,
        )
        if err or entry is None:
            raise HTTPException(status_code=404, detail=err or "Overlay not found.")
        return {"ok": True, "overlay": entry, "items": items}

    @app.post("/visual-overlay/undo")
    async def visual_overlay_undo(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok, items, msg = await runtime.visual_manager.undo()
        return {
            "ok": ok,
            "items": items,
            "message": msg,
            "can_undo": runtime.visual_manager.can_undo,
            "can_redo": runtime.visual_manager.can_redo,
        }

    @app.post("/visual-overlay/redo")
    async def visual_overlay_redo(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok, items, msg = await runtime.visual_manager.redo()
        return {
            "ok": ok,
            "items": items,
            "message": msg,
            "can_undo": runtime.visual_manager.can_undo,
            "can_redo": runtime.visual_manager.can_redo,
        }

    @app.post("/visual-overlay/stroke")
    async def visual_overlay_stroke(
        body: VisualOverlayStrokeRequest, request: Request
    ) -> dict[str, Any]:
        _require_localhost(request)
        entry, err = await runtime.visual_manager.add_user_stroke(
            body.points,
            color=body.color,
            stroke_width=body.stroke_width,
            brush=body.brush,
            opacity=body.opacity,
            monitor_index=body.monitor_index,
            overlay_id=body.overlay_id,
        )
        if err:
            raise HTTPException(status_code=400, detail=err)
        return {"ok": True, "overlay": entry, "items": runtime.visual_manager.active_items()}

    @app.post("/visual-overlay/promote-to-window")
    async def visual_overlay_promote(
        request: Request, body: VisualOverlayPromoteRequest | None = None
    ) -> dict[str, Any]:
        _require_localhost(request)
        meta, err = await promote_screen_drawing_to_window(
            runtime.visual_manager,
            runtime.image_canvas_manager,
            overlay_id=body.overlay_id if body else None,
        )
        if err or meta is None:
            status_code = 404 if "No active screen drawing" in (err or "") else 400
            raise HTTPException(status_code=status_code, detail=err or "Could not promote screen drawing.")
        return {"ok": True, "canvas": meta}

    # --- Floating Movable & Resizable Image Canvas Endpoints (v6.0.0) ---

    @app.get("/image-canvas")
    async def image_canvas_list(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        return {"ok": True, "canvases": runtime.image_canvas_manager.list_sessions()}

    @app.get("/image-canvas/{window_id}/image.png")
    async def image_canvas_png(window_id: str, request: Request) -> Response:
        _require_localhost(request)
        png = runtime.image_canvas_manager.get_image_png(window_id)
        if png is None:
            raise HTTPException(status_code=404, detail=f"Image canvas '{window_id}' not found.")
        return Response(
            content=png,
            media_type="image/png",
            headers={"Cache-Control": "no-store"},
        )

    @app.get("/image-canvas/{window_id}/original.png")
    async def image_canvas_original_png(window_id: str, request: Request) -> Response:
        _require_localhost(request)
        png = runtime.image_canvas_manager.get_original_png(window_id)
        if png is None:
            raise HTTPException(status_code=404, detail=f"Image canvas '{window_id}' not found.")
        return Response(
            content=png,
            media_type="image/png",
            headers={"Cache-Control": "no-store"},
        )

    @app.post("/image-canvas/{window_id}/edit")
    async def image_canvas_edit(window_id: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        try:
            body = await request.json()
        except Exception:
            raise HTTPException(status_code=400, detail="Expected JSON operations payload.")
        default_brush = "marker"
        if isinstance(body, dict) and body.get("brush"):
            default_brush = str(body.get("brush"))
        ops = parse_operations_payload(body)
        if not ops:
            raise HTTPException(status_code=400, detail="No valid image operations provided.")
        meta, applied, err = await runtime.image_canvas_manager.apply_operations(
            window_id, ops, default_brush=default_brush
        )
        if err or meta is None:
            status = 404 if runtime.image_canvas_manager.get_session(window_id) is None else 400
            raise HTTPException(status_code=status, detail=err or "Edit failed.")
        return {"ok": True, "canvas": meta, "applied": applied}

    @app.post("/image-canvas/{window_id}/stroke")
    async def image_canvas_stroke(
        window_id: str, body: ImageCanvasStrokeRequest, request: Request
    ) -> dict[str, Any]:
        _require_localhost(request)
        meta, err = await runtime.image_canvas_manager.apply_stroke(
            window_id,
            body.points,
            color=body.color,
            stroke_width=body.stroke_width,
            brush=body.brush,
            opacity=body.opacity,
        )
        if err or meta is None:
            status = 404 if runtime.image_canvas_manager.get_session(window_id) is None else 400
            raise HTTPException(status_code=status, detail=err or "Stroke failed.")
        return {"ok": True, "canvas": meta}

    @app.post("/image-canvas/{window_id}/shape")
    async def image_canvas_add_shape(window_id: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        try:
            body = await request.json()
        except Exception:
            raise HTTPException(status_code=400, detail="Expected JSON shape payload.")
        if not isinstance(body, dict):
            raise HTTPException(status_code=400, detail="Expected JSON object.")
        shape_obj = body.get("shape") if isinstance(body.get("shape"), dict) else body
        default_brush = str(shape_obj.get("brush") or body.get("brush") or "marker")
        meta, err = await runtime.image_canvas_manager.add_shape(
            window_id, shape_obj, default_brush=default_brush
        )
        if err or meta is None:
            status = 404 if runtime.image_canvas_manager.get_session(window_id) is None else 400
            raise HTTPException(status_code=status, detail=err or "Could not add shape.")
        return {"ok": True, "canvas": meta}

    @app.post("/image-canvas/{window_id}/modify-shape")
    async def image_canvas_modify_shape(
        window_id: str, body: ImageCanvasModifyShapeRequest, request: Request
    ) -> dict[str, Any]:
        _require_localhost(request)
        act = str(body.action or "").strip().lower()
        if act == "erase":
            if body.x is None or body.y is None:
                raise HTTPException(status_code=400, detail="Erase action requires x and y coordinates.")
            meta, applied, err = await runtime.image_canvas_manager.erase_at_point(
                window_id,
                body.x,
                body.y,
                radius=body.radius if body.radius is not None else 28.0,
            )
        else:
            patch = body.model_dump(exclude_none=True)
            meta, applied, err = await runtime.image_canvas_manager.modify_shapes(window_id, [patch])
        if err or meta is None:
            status = 404 if runtime.image_canvas_manager.get_session(window_id) is None else 400
            raise HTTPException(status_code=status, detail=err or "Could not modify shape.")
        return {"ok": True, "canvas": meta, "applied": applied}

    @app.post("/image-canvas/{window_id}/undo")
    async def image_canvas_undo(window_id: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok, meta, msg = await runtime.image_canvas_manager.undo(window_id)
        if meta is None:
            raise HTTPException(status_code=404, detail=msg)
        return {"ok": ok, "canvas": meta, "message": msg}

    @app.post("/image-canvas/{window_id}/redo")
    async def image_canvas_redo(window_id: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok, meta, msg = await runtime.image_canvas_manager.redo(window_id)
        if meta is None:
            raise HTTPException(status_code=404, detail=msg)
        return {"ok": ok, "canvas": meta, "message": msg}

    @app.post("/image-canvas/{window_id}/reset")
    async def image_canvas_reset(window_id: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok, meta, msg = await runtime.image_canvas_manager.reset(window_id)
        if meta is None:
            raise HTTPException(status_code=404, detail=msg)
        return {"ok": ok, "canvas": meta, "message": msg}

    @app.post("/image-canvas/{window_id}/retake")
    async def image_canvas_retake(
        window_id: str, request: Request, body: ImageCanvasRetakeRequest | None = None
    ) -> dict[str, Any]:
        _require_localhost(request)
        meta, err = await runtime.image_canvas_manager.retake(
            window_id,
            source=body.source if body else None,
            camera=body.camera if body else None,
            monitor=body.monitor if body else None,
        )
        if err or meta is None:
            status = 404 if runtime.image_canvas_manager.get_session(window_id) is None else 400
            raise HTTPException(status_code=status, detail=err or "Retake failed.")
        return {"ok": True, "canvas": meta}

    @app.post("/image-canvas/{window_id}/save")
    async def image_canvas_save(
        window_id: str, request: Request, body: ImageCanvasSaveRequest | None = None
    ) -> dict[str, Any]:
        _require_localhost(request)
        saved_path, meta, err = await runtime.image_canvas_manager.save_image(
            window_id, filename=body.filename if body else None
        )
        if err or saved_path is None:
            status = 404 if runtime.image_canvas_manager.get_session(window_id) is None else 400
            raise HTTPException(status_code=status, detail=err or "Save failed.")
        return {"ok": True, "path": str(saved_path), "canvas": meta}

    @app.post("/image-canvas/{window_id}/bounds")
    async def image_canvas_bounds(
        window_id: str, body: ImageCanvasBoundsRequest, request: Request
    ) -> dict[str, Any]:
        _require_localhost(request)
        meta, err = await runtime.image_canvas_manager.update_bounds(
            window_id,
            x=body.x,
            y=body.y,
            width=body.width,
            height=body.height,
            position=body.position,
            size=body.size,
            pinned=body.pinned,
            broadcast=body.broadcast,
        )
        if err or meta is None:
            raise HTTPException(status_code=404, detail=err or "Image canvas not found.")
        return {"ok": True, "canvas": meta}

    @app.post("/image-canvas/{window_id}/close")
    async def image_canvas_close(window_id: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        closed = await runtime.image_canvas_manager.close(window_id)
        return {"ok": True, "closed": closed}

    # --- Floating Movable & Resizable Interactive Web App Endpoints (v6.1.0) ---

    @app.get("/web-app")
    async def web_app_list(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        return {
            "ok": True,
            "apps": runtime.web_app_manager.list_sessions(),
            "presets": runtime.web_app_manager.preset_catalog(),
        }

    @app.get("/web-app/{window_id}/html")
    async def web_app_html(window_id: str, request: Request) -> Response:
        _require_localhost(request)
        html = runtime.web_app_manager.get_html(window_id)
        if html is None:
            raise HTTPException(status_code=404, detail=f"Web app '{window_id}' not found.")
        return Response(
            content=html,
            media_type="text/html; charset=utf-8",
            headers={"Cache-Control": "no-store"},
        )

    @app.post("/web-app/{window_id}/preset")
    async def web_app_switch_preset(
        window_id: str, body: WebAppPresetRequest, request: Request
    ) -> dict[str, Any]:
        _require_localhost(request)
        accent_hex = resolve_theme_accent_hex(runtime.settings_store.current.hud_color_theme)
        meta, err = await runtime.web_app_manager.switch_preset(
            window_id,
            body.preset,
            config=body.config,
            title=body.title,
            accent_hex=accent_hex,
        )
        if err or meta is None:
            status_code = 404 if runtime.web_app_manager.get_session(window_id) is None else 400
            raise HTTPException(status_code=status_code, detail=err or "Could not switch preset.")
        return {"ok": True, "app": meta}

    @app.post("/web-app/{window_id}/reload")
    async def web_app_reload(window_id: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        meta, err = await runtime.web_app_manager.reload(window_id)
        if err or meta is None:
            raise HTTPException(status_code=404, detail=err or "Web app not found.")
        return {"ok": True, "app": meta}

    @app.post("/web-app/{window_id}/undo")
    async def web_app_undo(window_id: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok, meta, msg = await runtime.web_app_manager.undo(window_id)
        if meta is None:
            raise HTTPException(status_code=404, detail=msg)
        return {"ok": ok, "app": meta, "message": msg}

    @app.post("/web-app/{window_id}/bounds")
    async def web_app_bounds(
        window_id: str, body: WebAppBoundsRequest, request: Request
    ) -> dict[str, Any]:
        _require_localhost(request)
        meta, err = await runtime.web_app_manager.update_bounds(
            window_id,
            x=body.x,
            y=body.y,
            width=body.width,
            height=body.height,
            position=body.position,
            size=body.size,
            pinned=body.pinned,
            broadcast=body.broadcast,
        )
        if err or meta is None:
            raise HTTPException(status_code=404, detail=err or "Web app not found.")
        return {"ok": True, "app": meta}

    @app.post("/web-app/{window_id}/close")
    async def web_app_close(window_id: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        closed = await runtime.web_app_manager.close(window_id)
        return {"ok": True, "closed": closed}

    # --- Smart Notes Studio Endpoints (v6.2.0) ---

    def _build_notes_tool_ctx() -> Any:
        from .tools.base import ToolContext

        return ToolContext(
            settings_store=runtime.settings_store,
            db=runtime.db,
            gemini_factory=runtime.orchestrator.build_gemini_client,
            phone_hub=runtime.phone_hub,
            notify_ui=runtime.broadcast_ui,
            orchestrator=runtime.orchestrator,
            image_canvas_manager=runtime.image_canvas_manager,
            web_app_manager=runtime.web_app_manager,
            notes_manager=runtime.notes_manager,
        )

    @app.get("/notes")
    async def notes_list(
        request: Request,
        notebook: str | None = None,
        query: str | None = None,
        include_archived: bool = False,
    ) -> dict[str, Any]:
        _require_localhost(request)
        payload = runtime.notes_manager.get_state_payload(
            notebook=notebook,
            query=query,
            include_archived=include_archived,
        )
        return {"ok": True, **payload}

    @app.post("/notes")
    async def notes_create(body: NoteCreateRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        note = await runtime.notes_manager.create_note(
            title=body.title,
            content_md=body.content_md,
            notebook=body.notebook,
            tags=body.tags,
            pinned=body.pinned,
            open_window=body.open_window,
            highlight=False,
        )
        return {"ok": True, "note": note, "state": runtime.notes_manager.get_state_payload()}

    @app.put("/notes/{note_id}")
    async def notes_update(note_id: str, body: NoteUpdateRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        updated = await runtime.notes_manager.update_note(
            note_id,
            title=body.title,
            content_md=body.content_md,
            notebook=body.notebook,
            tags=body.tags,
            pinned=body.pinned,
            archived=body.archived,
            push_undo=True,
            highlight=False,
        )
        if updated is None:
            raise HTTPException(status_code=404, detail=f"Note '{note_id}' not found.")
        return {"ok": True, "note": updated, "state": runtime.notes_manager.get_state_payload()}

    @app.post("/notes/{note_id}/toggle-checkbox")
    async def notes_toggle_checkbox(
        note_id: str, body: NoteToggleCheckboxRequest, request: Request
    ) -> dict[str, Any]:
        _require_localhost(request)
        if runtime.db.get_note(note_id) is None:
            raise HTTPException(status_code=404, detail=f"Note '{note_id}' not found.")
        updated = await runtime.notes_manager.toggle_checkbox(note_id, body.line_index)
        if updated is None:
            raise HTTPException(status_code=400, detail=f"Line {body.line_index} is not a Markdown checkbox.")
        return {"ok": True, "note": updated, "state": runtime.notes_manager.get_state_payload()}

    @app.post("/notes/{note_id}/undo")
    async def notes_undo(note_id: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok, note, msg = await runtime.notes_manager.undo(note_id)
        if note is None:
            raise HTTPException(status_code=404, detail=msg)
        return {"ok": ok, "note": note, "message": msg, "state": runtime.notes_manager.get_state_payload()}

    @app.post("/notes/{note_id}/redo")
    async def notes_redo(note_id: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok, note, msg = await runtime.notes_manager.redo(note_id)
        if note is None:
            raise HTTPException(status_code=404, detail=msg)
        return {"ok": ok, "note": note, "message": msg, "state": runtime.notes_manager.get_state_payload()}

    @app.post("/notes/{note_id}/export")
    async def notes_export(
        note_id: str, request: Request, body: NoteExportRequest | None = None
    ) -> dict[str, Any]:
        _require_localhost(request)
        note = runtime.db.get_note(note_id)
        if note is None:
            raise HTTPException(status_code=404, detail=f"Note '{note_id}' not found.")
        try:
            saved = await asyncio.to_thread(
                runtime.notes_manager.export_note_to_file,
                note,
                body.export_path if body else None,
            )
        except Exception as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        return {"ok": True, "path": str(saved), "note": note}

    @app.post("/notes/{note_id}/export-keep")
    async def notes_export_keep(note_id: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        note = runtime.db.get_note(note_id)
        if note is None:
            raise HTTPException(status_code=404, detail=f"Note '{note_id}' not found.")
        title = str(note.get("title") or "J.A.R.V.I.S. Note")
        body = str(note.get("content_md") or "").strip()
        formatted = f"{title}\n\n{body}".strip()
        copied = await asyncio.to_thread(_copy_text_to_clipboard_sync, formatted)
        opened = await asyncio.to_thread(_open_url_in_browser, KEEP_WEB_URL)
        return {
            "ok": True,
            "title": title,
            "formatted_text": formatted,
            "copied": copied,
            "opened": opened,
            "url": KEEP_WEB_URL,
            "message": f"Copied '{title}' & opened Google Keep (press Ctrl+V to paste).",
        }

    @app.post("/notes/{note_id}/open-window")
    async def notes_open_window(
        note_id: str, request: Request, body: NoteOpenWindowRequest | None = None
    ) -> dict[str, Any]:
        _require_localhost(request)
        target_id = None if note_id in ("active", "default") else note_id
        if target_id is not None and runtime.db.get_note(target_id) is None:
            raise HTTPException(status_code=404, detail=f"Note '{note_id}' not found.")
        opened = await runtime.notes_manager.open_window(
            target_id,
            position=body.position if body else None,
            width=body.width if body else None,
            height=body.height if body else None,
        )
        return {"ok": True, "note": opened, "state": runtime.notes_manager.get_state_payload()}

    @app.post("/notes/{note_id}/capture-screen")
    async def notes_capture_screen(
        note_id: str, request: Request, body: NoteCaptureScreenRequest | None = None
    ) -> dict[str, Any]:
        _require_localhost(request)
        target_id = None if note_id in ("new", "active") else note_id
        if target_id is not None and runtime.db.get_note(target_id) is None:
            raise HTTPException(status_code=404, detail=f"Note '{note_id}' not found.")
        mode = "create" if note_id == "new" else (body.mode if body else "auto")
        ok, note, msg = await runtime.notes_manager.capture_and_apply(
            source="screen",
            note_id=target_id,
            instruction=body.instruction if body else "",
            format_style=body.format_style if body else "bullets",
            mode=mode,
            monitor=body.monitor if body else "all",
            show_window=True,
            ctx=_build_notes_tool_ctx(),
        )
        if not ok or note is None:
            raise HTTPException(status_code=400, detail=msg)
        return {"ok": True, "note": note, "message": msg, "state": runtime.notes_manager.get_state_payload()}

    @app.post("/notes/{note_id}/capture-camera")
    async def notes_capture_camera(
        note_id: str, request: Request, body: NoteCaptureCameraRequest | None = None
    ) -> dict[str, Any]:
        _require_localhost(request)
        target_id = None if note_id in ("new", "active") else note_id
        if target_id is not None and runtime.db.get_note(target_id) is None:
            raise HTTPException(status_code=404, detail=f"Note '{note_id}' not found.")
        mode = "create" if note_id == "new" else (body.mode if body else "auto")
        ok, note, msg = await runtime.notes_manager.capture_and_apply(
            source="camera",
            note_id=target_id,
            instruction=body.instruction if body else "",
            format_style=body.format_style if body else "bullets",
            mode=mode,
            camera=body.camera if body else "0",
            show_window=True,
            ctx=_build_notes_tool_ctx(),
        )
        if not ok or note is None:
            raise HTTPException(status_code=400, detail=msg)
        return {"ok": True, "note": note, "message": msg, "state": runtime.notes_manager.get_state_payload()}

    @app.delete("/notes/{note_id}")
    async def notes_delete(note_id: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok, msg = await runtime.notes_manager.delete_note(note_id)
        if not ok:
            raise HTTPException(status_code=404, detail=msg)
        return {"ok": True, "message": msg, "state": runtime.notes_manager.get_state_payload()}

    @app.post("/notes-window/bounds")
    async def notes_window_bounds(body: NotesWindowBoundsRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        bounds = await runtime.notes_manager.update_window_bounds(
            x=body.x,
            y=body.y,
            width=body.width,
            height=body.height,
            position=body.position,
            pinned=body.pinned,
            broadcast=body.broadcast,
        )
        return {"ok": True, "bounds": bounds}

    @app.post("/notes-window/close")
    async def notes_window_close(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        await runtime.notes_manager.close_window()
        return {"ok": True, "window_open": False}

    @app.post("/ui/directive")
    async def ui_directive(body: DirectiveRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        if not runtime.settings_store.current.jarvis_enabled:
            msg = "J.A.R.V.I.S. is currently switched OFF."
            return {"ok": False, "enabled": False, "reply": msg, "message": msg}
        reply = await runtime.orchestrator.run_text_directive(
            body.text, speak=body.speak, show_overlay=body.show_overlay
        )
        return {"ok": True, "reply": reply}

    @app.post("/ui/command")
    async def ui_command(body: CommandRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        if not runtime.settings_store.current.jarvis_enabled:
            msg = "J.A.R.V.I.S. is currently switched OFF."
            return {"ok": False, "enabled": False, "reply": msg, "message": msg}
        cmd_text = (body.text or body.command or "").strip()
        if not cmd_text:
            return {"ok": False, "reply": "", "message": "Empty command."}
        reply = await runtime.orchestrator.run_text_directive(
            cmd_text, speak=body.speak, show_overlay=body.show_overlay
        )
        return {"ok": True, "reply": reply}

    @app.get("/ui/remote-session")
    async def ui_get_remote_session(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        return {"ok": True, **runtime.orchestrator.get_remote_session_state()}

    @app.post("/ui/remote-session")
    async def ui_set_remote_session(body: RemoteSessionRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        raw = (body.target_device or "").strip()
        if not raw or raw.lower() in ("self", "this", "this pc", "local", "none", "off", "stop"):
            st = await runtime.orchestrator.clear_remote_session_target()
            return {"ok": True, **st}
        targets = runtime.phone_hub.resolve_target_devices(raw)
        if not targets:
            raise HTTPException(status_code=404, detail=f"No mesh device matched '{raw}'.")
        dev = targets[0]
        if dev.get("is_self"):
            st = await runtime.orchestrator.clear_remote_session_target()
            return {"ok": True, **st}
        st = await runtime.orchestrator.set_remote_session_target(dev["device_id"], dev["display_name"])
        return {"ok": True, **st}

    @app.get("/ui/pairing-qr")
    async def ui_pairing_qr(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        return runtime.phone_hub.create_pairing_qr()

    @app.post("/ui/phone/ring")
    async def ui_phone_ring(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok, msg = await runtime.phone_hub.relay_to_phone("ring_locator", {})
        return {"ok": ok, "message": msg}

    @app.post("/ui/phone/unlink")
    async def ui_phone_unlink(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        await runtime.phone_hub.unlink_phone()
        return {"ok": True}

    # --- Unified N-Device Mesh UI Endpoints (v5.0.0) ---

    @app.get("/ui/mesh/devices")
    async def ui_mesh_devices(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        cur = runtime.settings_store.current
        return {
            "ok": True,
            "mesh_id": cur.mesh_id,
            "self_device_id": cur.device_id,
            "priority_devices": dict(cur.priority_devices),
            "devices": runtime.phone_hub.list_mesh_devices_with_status(),
        }

    @app.post("/ui/mesh/priority")
    async def ui_mesh_priority(body: MeshPriorityRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        try:
            res = await runtime.phone_hub.set_priority_device(
                device_id=body.device_id,
                category=body.category,
                enabled=body.enabled,
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        return {
            "ok": True,
            "devices": res["devices"],
            "priority_devices": res["priority_devices"],
            "settings": res["settings"],
        }

    @app.post("/ui/mesh/device/update")
    async def ui_mesh_device_update(body: MeshDeviceUpdateRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        try:
            updated = await runtime.phone_hub.update_device_profile(
                device_id=body.device_id,
                display_name=body.display_name,
                device_type=body.device_type,
                per_device_settings=body.per_device_settings,
                revoked=body.revoked,
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        if updated is None:
            raise HTTPException(status_code=404, detail=f"Mesh device '{body.device_id}' not found.")
        return {
            "ok": True,
            "device": updated,
            "devices": runtime.phone_hub.list_mesh_devices_with_status(),
            "settings": runtime.settings_store.current.public_dict(),
        }

    @app.post("/ui/mesh/device/ping")
    async def ui_mesh_device_ping(body: MeshDevicePingRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok, msg = await runtime.phone_hub.ping_device(body.device_id)
        return {"ok": ok, "message": msg}

    @app.post("/ui/mesh/join")
    async def ui_mesh_join(body: MeshJoinRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        try:
            res = await runtime.phone_hub.join_mesh_from_uri(body.uri)
            return {"ok": True, **res, "settings": runtime.settings_store.current.public_dict()}
        except Exception as exc:
            raise HTTPException(status_code=400, detail=str(exc))

    @app.post("/ui/voiceprint/enroll")
    async def ui_vp_enroll(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        runtime.wake_service.pause()
        try:
            clip = await asyncio.to_thread(record_enrollment_clip, 2.4)
            if clip is None:
                return {"ok": False, "message": "Microphone recording failed or was silent."}
            vp = runtime.wake_service.get_voiceprint_engine()
            emb = await asyncio.to_thread(vp.extract_embedding, clip)
            if emb is None:
                return {"ok": False, "message": "Voice too quiet — please speak clearly and try again."}
            existing = SpeakerVoiceprintEngine.parse_voiceprints(
                runtime.settings_store.current.enrolled_voiceprints_json
            )
            existing.append(emb)
            serialized = SpeakerVoiceprintEngine.serialize_voiceprints(existing[-5:])
            updated = runtime.settings_store.update({"enrolled_voiceprints_json": serialized})
            pub = updated.public_dict()
            await runtime.broadcast_ui({"type": "settings", "settings": pub})
            return {"ok": True, "count": updated.enrolled_voiceprint_count(), "settings": pub}
        finally:
            runtime.wake_service.resume()

    @app.post("/ui/voiceprint/test")
    async def ui_vp_test(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        enrolled = SpeakerVoiceprintEngine.parse_voiceprints(
            runtime.settings_store.current.enrolled_voiceprints_json
        )
        if not enrolled:
            return {"ok": False, "message": "No voiceprints enrolled yet."}
        runtime.wake_service.pause()
        try:
            clip = await asyncio.to_thread(record_enrollment_clip, 2.2)
            if clip is None:
                return {"ok": False, "message": "No speech captured."}
            vp = runtime.wake_service.get_voiceprint_engine()
            score = await asyncio.to_thread(vp.verify, clip, enrolled)
            from .config import VOICEPRINT_THRESHOLDS

            thresh = VOICEPRINT_THRESHOLDS.get(runtime.settings_store.current.voiceprint_sensitivity, 0.50)
            return {"ok": True, "score": round(score, 3), "threshold": thresh, "matched": score >= thresh}
        finally:
            runtime.wake_service.resume()

    @app.delete("/ui/voiceprint")
    async def ui_vp_clear(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        updated = runtime.settings_store.update(
            {"enrolled_voiceprints_json": "", "voiceprint_lock_enabled": False}
        )
        pub = updated.public_dict()
        await runtime.broadcast_ui({"type": "settings", "settings": pub})
        return {"ok": True, "settings": pub}

    @app.delete("/ui/memories/{key}")
    async def ui_del_memory(key: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok = runtime.db.delete_memory(key)
        if ok:
            await runtime.phone_hub.push_sync_snapshot()
        return {"ok": ok}

    @app.post("/ui/protocols")
    async def ui_create_protocol(body: ProtocolCreateRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        rec = runtime.db.upsert_protocol(body.name, body.trigger_phrase, body.description or body.command_prompt[:80], body.command_prompt)
        await runtime.phone_hub.push_sync_snapshot()
        return {"ok": True, "protocol": rec}

    @app.delete("/ui/protocols/{trigger}")
    async def ui_del_protocol(trigger: str, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok = runtime.db.delete_protocol(trigger)
        if ok:
            await runtime.phone_hub.push_sync_snapshot()
        return {"ok": ok}

    @app.post("/ui/reminders/{rid}/dismiss")
    async def ui_dismiss_reminder(rid: int, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        rec = runtime.db.dismiss_reminder(reminder_id=rid)
        if rec is not None:
            await runtime.phone_hub.push_sync_snapshot()
            await runtime.broadcast_ui({"type": "reminders_updated", "dismissed_sync_uid": rec.get("sync_uid")})
        return {"ok": rec is not None, "reminder": rec}

    @app.delete("/ui/reminders/{rid}")
    async def ui_del_reminder(rid: int, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok = runtime.db.delete_reminder(reminder_id=rid)
        if ok:
            await runtime.phone_hub.push_sync_snapshot()
        return {"ok": ok}

    # --- Google Workspace & Spotify Integrations Endpoints (v6.7.0) ---

    @app.get("/api/integrations/status")
    async def integrations_status(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        return {"ok": True, **runtime.oauth_manager.get_status()}

    @app.post("/api/integrations/test")
    async def integrations_test(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        g_res, sp_res = await asyncio.gather(
            runtime.google_client.run_full_health_check(),
            runtime.spotify_client.run_full_health_check(),
        )
        checks: list[dict[str, Any]] = []
        checks.extend(g_res.get("checks") or [])
        checks.extend(sp_res.get("checks") or [])

        connected_any = bool(g_res.get("connected") or sp_res.get("connected"))
        active_checks = [c for c in checks if c.get("status") != "skipped"]
        passed = sum(1 for c in active_checks if c.get("ok"))
        total = len(active_checks)
        if not connected_any:
            ok = False
            summary = "Neither Google Workspace nor Spotify is connected yet."
        else:
            ok = total > 0 and passed == total
            parts: list[str] = []
            if g_res.get("connected"):
                parts.append(str(g_res.get("summary") or "Google checked"))
            if sp_res.get("connected"):
                parts.append(str(sp_res.get("summary") or "Spotify checked"))
            summary = f"{passed}/{total} live checks passed (" + " · ".join(parts) + ")."

        return {
            "ok": ok,
            "summary": summary,
            "checks": checks,
            "google": g_res,
            "spotify": sp_res,
        }

    @app.post("/api/integrations/google/connect")
    async def integrations_google_connect(
        request: Request, body: GoogleConnectRequest | None = None
    ) -> dict[str, Any]:
        _require_localhost(request)
        res = await runtime.oauth_manager.start_google_connect(
            client_id=body.client_id if body else None,
            client_secret=body.client_secret if body else None,
            include_enterprise_keep=body.include_enterprise_keep if body else None,
            await_completion=bool(body.await_completion) if body else False,
        )
        return {
            **res,
            "settings": runtime.settings_store.current.public_dict(),
            **runtime.oauth_manager.get_status(),
        }

    @app.post("/api/integrations/google/disconnect")
    async def integrations_google_disconnect(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        runtime.oauth_manager.cancel_flow("google")
        runtime.google_client.clear_token_cache()
        runtime.drive_notes_sync.clear_cache()
        updated = runtime.settings_store.update(
            {
                "google_refresh_token": "",
                "google_account_email": "",
            }
        )
        await runtime.phone_hub.publish_local_global_config(broadcast=True)
        pub = updated.public_dict()
        status_payload = runtime.oauth_manager.get_status()
        await runtime.broadcast_ui({"type": "settings", "settings": pub})
        await runtime.broadcast_ui({"type": "integrations_status", **status_payload})
        return {
            "ok": True,
            "message": "Disconnected Google Workspace.",
            "settings": pub,
            **status_payload,
        }

    @app.post("/api/integrations/google/sync-notes")
    async def integrations_google_sync_notes(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        try:
            res = await runtime.drive_notes_sync.sync_all()
            return res
        except GoogleWorkspaceError as exc:
            return {"ok": False, "message": str(exc)}
        except Exception as exc:
            return {"ok": False, "message": f"Google Drive notes sync failed: {exc}"}

    @app.post("/api/integrations/spotify/connect")
    async def integrations_spotify_connect(
        request: Request, body: SpotifyConnectRequest | None = None
    ) -> dict[str, Any]:
        _require_localhost(request)
        res = await runtime.oauth_manager.start_spotify_connect(
            client_id=body.client_id if body else None,
            await_completion=bool(body.await_completion) if body else False,
        )
        return {
            **res,
            "settings": runtime.settings_store.current.public_dict(),
            **runtime.oauth_manager.get_status(),
        }

    @app.post("/api/integrations/spotify/disconnect")
    async def integrations_spotify_disconnect(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        runtime.oauth_manager.cancel_flow("spotify")
        runtime.spotify_client.clear_token_cache()
        updated = runtime.settings_store.update(
            {
                "spotify_refresh_token": "",
                "spotify_account_name": "",
                "spotify_product_tier": "",
            }
        )
        await runtime.phone_hub.publish_local_global_config(broadcast=True)
        pub = updated.public_dict()
        status_payload = runtime.oauth_manager.get_status()
        await runtime.broadcast_ui({"type": "settings", "settings": pub})
        await runtime.broadcast_ui({"type": "integrations_status", **status_payload})
        return {
            "ok": True,
            "message": "Disconnected Spotify.",
            "settings": pub,
            **status_payload,
        }

    @app.delete("/ui/audit")
    async def ui_clear_audit(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        runtime.db.clear_audit_logs()
        return {"ok": True}

    return app


def run_server() -> None:
    if os.name == "nt":
        try:
            import ctypes

            ctypes.windll.user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4))
        except Exception:
            pass
    store = SettingsStore()
    port = int(os.environ.get("JARVIS_PORT", store.current.server_port))
    host = os.environ.get("JARVIS_HOST", "0.0.0.0")
    app = create_app(settings_store=store)
    uvicorn.run(app, host=host, port=port, log_level="info", log_config=None)


if __name__ == "__main__":
    run_server()
