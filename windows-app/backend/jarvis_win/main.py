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
import socket
import time
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

import uvicorn
from fastapi import FastAPI, Header, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel

from . import __version__
from .agent.orchestrator import JarvisOrchestrator
from .audio.cancel_monitor import VoiceCancelMonitor
from .audio.sound_cues import StarkCue, StarkSoundEffects
from .audio.tts_dsp import GeminiTtsClient
from .audio.wake_word import SpeakerVoiceprintEngine, WakeWordService, record_enrollment_clip
from .config import SettingsStore
from .db import JarvisDatabase
from .link.arbitration import WakeArbitrator, WakeClaim
from .link.phone_hub import PhoneLinkHub, detect_lan_ipv4
from .link.sync_engine import SyncEngine
from .tools.ecosystem import ecosystem_tools
from .tools.phone_relay import (
    get_active_browser_url_sync,
    get_windows_clipboard_sync,
    phone_relay_tools,
)
from .tools.registry import ToolRegistry
from .tools.telemetry import (
    PcGetTelemetryTool,
    collect_telemetry,
    get_idle_seconds,
    is_screen_unlocked,
    telemetry_summary_line,
)
from .tools.windows_apps import app_window_tools
from .tools.windows_camera import camera_tools
from .tools.windows_core import _show_windows_toast_sync, core_windows_tools
from .tools.windows_files_ps import file_and_powershell_tools
from .tools.windows_uia import uia_pilot_tools
from .tools.windows_vision import PcAnalyzeScreenVisionTool

logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(name)s: %(message)s")
log = logging.getLogger("jarvis.main")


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


class ConfirmRequest(BaseModel):
    confirm_id: str | None = None
    approved: bool


class ProtocolCreateRequest(BaseModel):
    name: str
    trigger_phrase: str
    command_prompt: str
    description: str = ""


class JarvisRuntime:
    def __init__(self, settings_store: SettingsStore | None = None, db: JarvisDatabase | None = None) -> None:
        self.settings_store = settings_store or SettingsStore()
        self.db = db or JarvisDatabase()
        self.ui_clients: set[WebSocket] = set()
        self.loop: asyncio.AbstractEventLoop | None = None

        self.sound_fx = StarkSoundEffects(lambda: self.settings_store.current.sound_effects_enabled)
        self.tts_client = GeminiTtsClient()
        self.arbitrator = WakeArbitrator(window_ms=65)
        self.sync_engine = SyncEngine(self.db)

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
        )

        self._telemetry_task: asyncio.Task | None = None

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
        claim = WakeClaim(
            device="laptop",
            peak_rms=peak_rms,
            screen_unlocked=is_screen_unlocked(),
            user_active_last_30s=(get_idle_seconds() <= 30.0),
            ts_ms=int(time.time() * 1000),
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

    async def _handle_remote_directive(self, directive: str) -> str:
        if not directive:
            return "Empty directive."
        return await self.orchestrator.run_text_directive(
            directive, speak=False, show_overlay=True, from_phone_relay=True
        )

    async def _handle_remote_confirm_prompt(self, confirm_id: str, tool_name: str, summary: str) -> bool:
        return await self.orchestrator.request_remote_confirmation(confirm_id, tool_name, summary)

    async def _handle_remote_cancel(self) -> None:
        await self.orchestrator.instant_voice_cancel("phone_cancel", propagate_remote=False)

    async def _handle_phone_notification(self, app_name: str, title: str, text: str) -> None:
        body = f"{title}: {text}" if text and text != title else title
        await asyncio.to_thread(_show_windows_toast_sync, f"{app_name} · Phone", body)
        await self.broadcast_ui({"type": "phone_notification", "app": app_name, "title": title, "text": text})

    async def execute_quick_action(self, action: str, payload: dict[str, Any]) -> tuple[bool, str]:
        """Handles backward-compatible pc-bridge /action and direct phone relay tool shortcuts."""
        from .tools.base import ToolContext

        ctx = ToolContext(
            settings_store=self.settings_store,
            db=self.db,
            gemini_factory=self.orchestrator.build_gemini_client,
            phone_hub=self.phone_hub,
            notify_ui=self.broadcast_ui,
        )
        act = action.strip().lower()

        if act == "status":
            t = await asyncio.to_thread(collect_telemetry)
            return True, telemetry_summary_line()
        if act == "open_url":
            res = await self.registry.get("pc_open_url").execute(
                {"url": payload.get("url") or payload.get("value") or payload.get("text")}, ctx
            )  # type: ignore
            return res.success, res.output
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
        if act in ("media", "media_play_pause", "media_next", "media_prev"):
            cmd_map = {
                "media_play_pause": "play_pause",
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
            res = await self.registry.get("pc_list_cameras").execute({}, ctx)  # type: ignore
            return res.success, res.output
        if act == "look_with_camera":
            res = await self.registry.get("pc_look_with_camera").execute(
                {
                    "question": payload.get("question") or payload.get("value") or payload.get("text") or "Describe what the PC camera sees.",
                    "camera": payload.get("camera") or "all",
                },
                ctx,
            )  # type: ignore
            return res.success, res.output
        if act == "cancel_pc":
            await self.orchestrator.instant_voice_cancel("phone_cancel", propagate_remote=False)
            return True, "Cancelled active PC task."
        if act == "receive_file":
            raw_b64 = str(payload.get("data_b64") or "")
            fname = Path(str(payload.get("filename") or f"phone_file_{int(time.time())}.bin")).name
            if not raw_b64:
                return False, "Missing file data."
            try:
                raw_bytes = base64.b64decode(raw_b64)
            except Exception:
                return False, "Invalid base64 file data."
            if len(raw_bytes) > 15 * 1024 * 1024:
                return False, "File exceeds 15 MB Wi-Fi beam limit."
            dest_dir = Path.home() / "Downloads" / "Jarvis"
            dest_dir.mkdir(parents=True, exist_ok=True)
            dest = dest_dir / fname
            await asyncio.to_thread(dest.write_bytes, raw_bytes)
            await asyncio.to_thread(_show_windows_toast_sync, "J.A.R.V.I.S. File Beam", f"Saved {fname} to Downloads/Jarvis")
            return True, f"Saved {fname} to {dest}."
        if act == "run_directive":
            reply = await self._handle_remote_directive(
                str(payload.get("directive") or payload.get("value") or payload.get("text") or "")
            )
            return True, reply
        return False, f"Unknown PC action '{act}'."

    async def start(self, enable_hardware: bool = True) -> None:
        self.loop = asyncio.get_running_loop()
        self.orchestrator.start_background_tasks()
        if enable_hardware:
            self.cancel_monitor.start()
            self.wake_service.start()
            self.phone_hub.start_mdns(self.settings_store.current.server_port)
            self._telemetry_task = asyncio.create_task(self._telemetry_broadcast_loop())

    async def stop(self) -> None:
        if self._telemetry_task and not self._telemetry_task.done():
            self._telemetry_task.cancel()
        self.orchestrator.stop_background_tasks()
        self.cancel_monitor.stop()
        self.wake_service.stop()
        self.phone_hub.stop_mdns()
        self.db.close()

    async def _telemetry_broadcast_loop(self) -> None:
        while True:
            try:
                await asyncio.sleep(5.0)
                if self.ui_clients:
                    t = await asyncio.to_thread(collect_telemetry)
                    await self.broadcast_ui(
                        {
                            "type": "telemetry",
                            "telemetry": t,
                            "wake_word_running": self.wake_service.is_running,
                        }
                    )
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

    # --- Public / Phone-facing Endpoints ---

    @app.get("/health")
    async def health() -> dict[str, Any]:
        return {
            "status": "online",
            "app": "jarvis-windows",
            "version": __version__,
            "hostname": socket.gethostname(),
            "lan_ip": detect_lan_ipv4(),
            "port": runtime.settings_store.current.server_port,
            "phone_connected": runtime.phone_hub.is_phone_connected,
            "tools": len(runtime.registry.names()),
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
        token = ws.query_params.get("token") or ""
        if not token:
            auth = ws.headers.get("authorization") or ""
            if auth.startswith("Bearer "):
                token = auth[7:].strip()
        if not token or not hmac.compare_digest(token, runtime.settings_store.current.pc_bridge_token):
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
        runtime.ui_clients.add(ws)
        # Push initial snapshot
        await ws.send_text(
            json.dumps(
                {
                    "type": "init",
                    "state": runtime.orchestrator.state,
                    "pendingConfirmation": runtime.orchestrator.pending_confirmation_payload,
                    "settings": runtime.settings_store.current.public_dict(),
                    "phone": runtime.phone_hub.phone_status,
                    "telemetry": await asyncio.to_thread(collect_telemetry),
                    "wake_word_running": runtime.wake_service.is_running,
                },
                ensure_ascii=False,
            )
        )
        try:
            while True:
                raw = await ws.receive_text()
                msg = json.loads(raw)
                t = msg.get("type")
                if t == "wake":
                    await runtime.orchestrator.trigger_voice_session(source=str(msg.get("source") or "ui"))
                elif t == "cancel":
                    await runtime.orchestrator.instant_voice_cancel("ui_cancel", propagate_remote=True)
                elif t == "confirm":
                    runtime.orchestrator.resolve_confirmation(msg.get("confirm_id"), bool(msg.get("approved")))
                elif t == "directive":
                    text = str(msg.get("text") or "").strip()
                    if text:
                        asyncio.create_task(
                            runtime.orchestrator.run_text_directive(
                                text, speak=bool(msg.get("speak", True)), show_overlay=bool(msg.get("show_overlay", False))
                            )
                        )
        except WebSocketDisconnect:
            pass
        finally:
            runtime.ui_clients.discard(ws)

    @app.get("/ui/bootstrap")
    async def ui_bootstrap(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        return {
            "version": __version__,
            "hostname": socket.gethostname(),
            "lan_ip": detect_lan_ipv4(),
            "state": runtime.orchestrator.state,
            "settings": runtime.settings_store.current.public_dict(),
            "telemetry": await asyncio.to_thread(collect_telemetry),
            "phone": runtime.phone_hub.phone_status,
            "wake_word_running": runtime.wake_service.is_running,
            "wake_word_error": runtime.wake_service.last_error,
            "memories": runtime.db.list_memories(),
            "protocols": runtime.db.list_protocols(),
            "reminders": runtime.db.list_reminders(active_only=False),
            "audit_logs": runtime.db.list_audit_logs(50),
            "tools_count": len(runtime.registry.names()),
        }

    @app.patch("/ui/settings")
    async def ui_update_settings(request: Request) -> dict[str, Any]:
        _require_localhost(request)
        patch = await request.json()
        if not isinstance(patch, dict):
            raise HTTPException(status_code=400, detail="Expected JSON object.")
        # Never overwrite secrets with empty mask unless explicitly cleared via dedicated key
        updated = runtime.settings_store.update(patch)
        pub = updated.public_dict()
        await runtime.broadcast_ui({"type": "settings", "settings": pub})
        return {"ok": True, "settings": pub}

    @app.post("/ui/wake")
    async def ui_wake(request: Request) -> dict[str, Any]:
        _require_localhost(request)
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
        return {"ok": ok}

    @app.post("/ui/directive")
    async def ui_directive(body: DirectiveRequest, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        reply = await runtime.orchestrator.run_text_directive(
            body.text, speak=body.speak, show_overlay=body.show_overlay
        )
        return {"ok": True, "reply": reply}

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

    @app.delete("/ui/reminders/{rid}")
    async def ui_del_reminder(rid: int, request: Request) -> dict[str, Any]:
        _require_localhost(request)
        ok = runtime.db.delete_reminder(reminder_id=rid)
        if ok:
            await runtime.phone_hub.push_sync_snapshot()
        return {"ok": ok}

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
