"""
Core J.A.R.V.I.S. desktop orchestrator:
  - Handles voice turns (Direct Gemini 4 Multimodal Audio) & text directives
  - Runs multi-step tool loop with Hard Safety Rails (voice OR 1-click confirmation)
  - Streams spoken sentences straight into Gemini 3.8 TTS + Stark Intercom DSP
  - Broadcasts live UI state & RMS energy to the Electron 3D Orb & HUD
  - Runs proactive background reminder scheduler
"""

from __future__ import annotations

import asyncio
import json
import logging
import re
import threading
import time
import uuid
from dataclasses import dataclass
from typing import Any, Awaitable, Callable

from ..audio.capture import capture_utterance_wav
from ..audio.gemini_live import (
    GeminiLiveClient,
    GeminiLiveSession,
    LiveToolCallItem,
    select_live_tools,
)
from ..audio.sound_cues import StarkCue, StarkSoundEffects
from ..audio.tts_dsp import GeminiTtsClient, SentenceChunker, SpeechStreamSession
from ..config import JarvisWinSettings, SettingsStore
from ..db import JarvisDatabase
from ..tools.base import RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from ..tools.registry import ToolRegistry
from ..tools.windows_uia import set_abort_event
from .gemini_client import GeminiClient, LlmMessage, OpenAICompatibleClient
from .local_reflex import execute_local_reflex, match_local_reflex
from .model_router import ModelRouteDecision, ModelTier, route_model_for_task
from .persona import (
    LanguageTagStreamFilter,
    build_system_prompt,
    detect_spoken_language,
    is_conversation_ending_phrase,
    strip_language_tag,
)

log = logging.getLogger("jarvis.orchestrator")

def should_escalate_to_strong_model(text: str, settings: JarvisWinSettings) -> bool:
    """
    Backward-compatible pre-flight escalation check delegating to model_router.route_model_for_task().
    Returns True when the chat turn auto-routes to DEEP (gemini-4-neon) or FRONTIER (gemini-4-carbon).
    """
    return route_model_for_task(text, settings, task_kind="chat").tier in (
        ModelTier.DEEP.value,
        ModelTier.FRONTIER.value,
    )


_LOCAL_HISTORY_MAX_MSGS = 16
_REMOTE_SESSION_TTL_SEC = 300.0
_REMOTE_SESSION_MAX_MSGS = 16
_PARKED_CONFIRM_TTL_SEC = 60.0
_REMOTE_CONTROL_TTL_SEC = 600.0

SENSITIVE_INTEGRATION_ACTIONS: dict[str, frozenset[str]] = {
    "google_gmail": frozenset({"send", "reply", "trash"}),
    "google_calendar": frozenset({"delete_event"}),
    "google_drive": frozenset({"trash_file"}),
    "google_tasks": frozenset({"delete_task"}),
    "google_keep": frozenset({"delete"}),
}


def _trim_schema_text(text: str, max_chars: int) -> str:
    clean = re.sub(r"\s+", " ", str(text or "").strip())
    if len(clean) <= max_chars:
        return clean
    first_dot = clean.find(". ")
    if 20 <= first_dot < max_chars - 1:
        return clean[: first_dot + 1]
    cut = clean[: max_chars - 1]
    last_space = cut.rfind(" ")
    if last_space > max_chars // 2:
        cut = cut[:last_space]
    return cut.rstrip(" ,;:-") + "…"


def compact_tool_spec(
    spec: ToolSpec,
    *,
    max_tool_desc: int = 180,
    max_param_desc: int = 90,
) -> ToolSpec:
    """
    Trims verbose multi-sentence tool and parameter descriptions while preserving every
    tool name, risk level, type, required flag, and enum value verbatim (~35-45% smaller REST payload).
    """
    return ToolSpec(
        name=spec.name,
        description=_trim_schema_text(spec.description, max_tool_desc),
        risk_level=spec.risk_level,
        params=[
            ToolParam(
                name=p.name,
                type=p.type,
                description=_trim_schema_text(p.description, max_param_desc),
                required=p.required,
                enum=list(p.enum) if p.enum is not None else None,
            )
            for p in spec.params
        ],
    )


def filter_active_tool_specs(
    all_specs: list[ToolSpec],
    settings: JarvisWinSettings,
    *,
    phone_linked: bool = False,
    has_recent_archived_drawing: bool = False,
    compact_descriptions: bool = True,
) -> list[ToolSpec]:
    """
    Dynamically filters tool declarations exposed to the LLM so disconnected integrations
    (unlinked phone, Google Workspace, Spotify) incur ZERO token overhead while keeping
    drawing tools armed whenever a drawing is active or recently archived (<5 min), and
    optionally compacts verbose schema descriptions to reduce REST TTFT latency.
    """
    google_connected = bool(settings.is_google_workspace_connected())
    spotify_connected = bool(settings.is_spotify_connected())
    drawing_tools = {"draw_on_screen", "modify_drawing", "add_text_box", "dismiss_visual_overlay"}
    filtered: list[ToolSpec] = []
    for sp in all_specs:
        name = sp.name
        if has_recent_archived_drawing and name in drawing_tools:
            filtered.append(compact_tool_spec(sp) if compact_descriptions else sp)
            continue
        if not phone_linked and name.startswith("phone_"):
            continue
        if not google_connected and name.startswith("google_"):
            continue
        if not spotify_connected and name.startswith("spotify_"):
            continue
        filtered.append(compact_tool_spec(sp) if compact_descriptions else sp)
    return filtered


def assess_tool_safety(
    tool_name: str,
    arguments: dict[str, Any],
    *,
    safety_mode: str = "AUTONOMOUS",
    tool: Any = None,
) -> tuple[RiskLevel, bool, str]:
    """
    Evaluates effective risk tier and confirmation requirement for a tool call,
    enforcing SENSITIVE confirmation rails for destructive/outbound Google Workspace actions.
    """
    args_dict = dict(arguments or {})
    sens_actions = SENSITIVE_INTEGRATION_ACTIONS.get(tool_name)
    act = str(args_dict.get("action") or "").strip().lower()
    if sens_actions is not None and act in sens_actions:
        if tool is not None:
            _needs, summary = tool.requires_confirmation(args_dict, safety_mode)
            summary = summary or f"execute sensitive {tool_name} action '{act}'"
        else:
            summary = f"execute sensitive {tool_name} action '{act}'"
        return RiskLevel.SENSITIVE, True, summary
    if tool is not None:
        needs_confirm, summary = tool.requires_confirmation(args_dict, safety_mode)
        eff_risk = tool.spec.risk_level
        if needs_confirm and eff_risk == RiskLevel.SAFE and (safety_mode or "AUTONOMOUS").upper() != "STRICT":
            eff_risk = RiskLevel.SENSITIVE
        return eff_risk, needs_confirm, summary
    return RiskLevel.SAFE, False, ""


def _trim_history_cleanly(messages: list[LlmMessage], max_len: int = 16) -> list[LlmMessage]:
    """
    Trims message history to at most `max_len` items while ALWAYS starting on a `role == "user"`
    message (never slicing onto a leading `assistant` or `tool` turn), keeping at least the trailing
    `user` message when present.
    """
    if not messages:
        return []
    cap = max(1, int(max_len))
    start = max(0, len(messages) - cap)
    while start < len(messages) and messages[start].role != "user":
        start += 1
    if start < len(messages):
        return list(messages[start:])
    for idx in range(len(messages) - 1, -1, -1):
        if messages[idx].role == "user":
            return [messages[idx]]
    return []

_REMOTE_EXIT_PHRASES: tuple[str, ...] = (
    "stop controlling",
    "switch back",
    "exit remote",
    "zurück zu diesem gerät",
    "zurueck zu diesem geraet",
    "fernsteuerung beenden",
)


def is_remote_session_exit_phrase(text: str) -> bool:
    """Returns True if user asks to exit Remote Control Mode and switch back to this PC."""
    low = re.sub(r"\s+", " ", (text or "").strip().lower())
    if not low:
        return False
    return any(p in low for p in _REMOTE_EXIT_PHRASES)


@dataclass
class PendingConfirmation:
    confirm_id: str
    tool_name: str
    summary: str
    arguments: dict[str, Any]
    future: asyncio.Future[bool]


class JarvisOrchestrator:
    def __init__(
        self,
        settings_store: SettingsStore,
        db: JarvisDatabase,
        registry: ToolRegistry,
        sound_fx: StarkSoundEffects,
        tts_client: GeminiTtsClient,
        telemetry_provider: Callable[[], str],
        phone_hub: Any,
        emit_ui: Callable[[dict[str, Any]], Awaitable[None]],
        pause_wake_word: Callable[[], None],
        resume_wake_word: Callable[[], None],
        arm_cancel_monitor: Callable[[float], None] | None = None,
        disarm_cancel_monitor: Callable[[], None] | None = None,
        live_client: GeminiLiveClient | None = None,
    ) -> None:
        self._settings_store = settings_store
        self._db = db
        self._registry = registry
        self._sound_fx = sound_fx
        self._tts_client = tts_client
        self._live_client = live_client or GeminiLiveClient()
        self._telemetry_provider = telemetry_provider
        self._phone_hub = phone_hub
        self._emit_ui = emit_ui
        self._pause_wake_word = pause_wake_word
        self._resume_wake_word = resume_wake_word
        self._arm_cancel_monitor = arm_cancel_monitor or (lambda _c: None)
        self._disarm_cancel_monitor = disarm_cancel_monitor or (lambda: None)

        self._history: list[LlmMessage] = []
        self._remote_sessions: dict[str, tuple[float, list[LlmMessage]]] = {}
        self._parked_remote_confirms: dict[str, dict[str, Any]] = {}
        self._remote_target_device_id: str | None = None
        self._remote_target_name: str = ""
        self._remote_target_ts: float = 0.0
        self._last_turn_ts = 0.0
        self._state = "IDLE"
        self._caption = ""
        self._active_task: asyncio.Task | None = None
        self._capture_cancel = threading.Event()
        set_abort_event(self._capture_cancel)
        self._active_speech: SpeechStreamSession | None = None
        self._active_live_session: GeminiLiveSession | None = None
        self._pending_confirm: PendingConfirmation | None = None
        self._from_phone_relay: bool = False
        self._remote_origin_device_id: str | None = None
        self._remote_live_caller: bool = False
        self._end_conversation_requested: bool = False
        self._lock = asyncio.Lock()
        self._reminder_task: asyncio.Task | None = None
        self.visual_manager: Any = None
        self.image_canvas_manager: Any = None
        self.web_app_manager: Any = None
        self.notes_manager: Any = None
        self.last_assistant_reply: str = ""

    def _get_drawing_context_flags(self) -> tuple[bool, bool, str]:
        """Returns `(has_active_drawing, has_recent_archived_drawing, active_drawing_prompt_summary)`."""
        vm = self.visual_manager
        cm = self.image_canvas_manager
        has_active = False
        has_recent_arch = False
        if vm is not None:
            try:
                has_active = bool(vm.has_active_drawing())
                has_recent_arch = bool(vm.has_recent_archived_drawing())
            except Exception:
                pass
        if not has_active and cm is not None:
            try:
                sess = cm.get_session(None)
                if sess is not None and getattr(sess, "vector_layers", None):
                    has_active = True
            except Exception:
                pass
        summary = ""
        if has_active or has_recent_arch:
            try:
                from ..tools.visual_overlay import active_drawing_prompt_summary

                summary = active_drawing_prompt_summary(vm, cm)
            except Exception:
                summary = ""
        return has_active, has_recent_arch, summary

    def request_end_conversation(self) -> None:
        """Marks the current voice conversation to close cleanly after the spoken sign-off."""
        self._end_conversation_requested = True

    @property
    def state(self) -> str:
        return self._state

    @property
    def pending_confirmation_payload(self) -> dict[str, Any] | None:
        pc = self._pending_confirm
        if pc is None:
            return None
        return {
            "id": pc.confirm_id,
            "tool": pc.tool_name,
            "summary": pc.summary,
            "arguments": pc.arguments,
        }

    def start_background_tasks(self) -> None:
        if self._reminder_task is None or self._reminder_task.done():
            self._reminder_task = asyncio.create_task(self._reminder_loop())

    def stop_background_tasks(self) -> None:
        if self._reminder_task and not self._reminder_task.done():
            self._reminder_task.cancel()
        self.cancel_active_turn()

    def build_gemini_client(
        self,
        model_override: str | None = None,
        thinking_level_override: str | None = None,
    ) -> GeminiClient:
        s = self._settings_store.current
        model = (model_override or s.gemini_model).strip() or "gemini-4-hydrogen"
        if "argon" in model.lower():
            model = "gemini-4-neon" if model_override else "gemini-4-hydrogen"
        thinking = thinking_level_override if model_override else (thinking_level_override or s.thinking_level)
        return GeminiClient(api_key=s.gemini_api_key, model=model, thinking_level=thinking)

    def build_llm_client(
        self,
        escalate: bool = False,
        require_gemini: bool = False,
        remote_directive: bool = False,
        model_override: str | None = None,
        thinking_level_override: str | None = None,
    ) -> GeminiClient | OpenAICompatibleClient:
        s = self._settings_store.current
        if not require_gemini and (s.provider or "GEMINI").upper() == "OPENAI_COMPATIBLE":
            return OpenAICompatibleClient(
                api_key=s.open_ai_api_key,
                model=s.open_ai_model,
                base_url=s.open_ai_base_url,
            )
        if model_override:
            clean_override = model_override.strip()
            if "argon" in clean_override.lower():
                clean_override = "gemini-4-neon"
            return self.build_gemini_client(
                model_override=clean_override,
                thinking_level_override=thinking_level_override,
            )
        if escalate:
            strong = (s.strong_model or "gemini-4-neon").strip() or "gemini-4-neon"
            if "argon" in strong.lower():
                strong = "gemini-4-neon"
            return self.build_gemini_client(model_override=strong, thinking_level_override="MEDIUM")
        # Inbound cross-device directives need full Gemini 4 reasoning & multi-step UI tool-calling;
        # automatically upgrade off Flash-Lite + MINIMAL to Gemini 4 Hydrogen (LOW).
        if remote_directive and "flash-lite" in (s.gemini_model or "").lower():
            return self.build_gemini_client(model_override="gemini-4-hydrogen", thinking_level_override="LOW")
        return self.build_gemini_client()

    async def _set_state(self, state: str, caption: str = "", overlay_visible: bool | None = None) -> None:
        self._state = state
        self._caption = caption
        if state in ("LISTENING", "THINKING", "EXECUTING"):
            self._arm_cancel_monitor(0.72)
        elif state == "SPEAKING":
            self._arm_cancel_monitor(0.84)
        else:
            self._disarm_cancel_monitor()
        payload: dict[str, Any] = {
            "type": "state",
            "state": state,
            "caption": caption,
            "pendingConfirmation": self.pending_confirmation_payload,
        }
        if overlay_visible is not None:
            payload["overlayVisible"] = overlay_visible
        await self._emit_ui(payload)

    def _emit_rms_threadsafe(self, loop: asyncio.AbstractEventLoop, rms: float) -> None:
        try:
            loop.call_soon_threadsafe(asyncio.create_task, self._emit_ui({"type": "rms", "level": round(rms, 3)}))
        except Exception:
            pass

    def cancel_active_turn(self) -> None:
        self._disarm_cancel_monitor()
        self._capture_cancel.set()
        if self._active_live_session is not None:
            self._active_live_session.cancel()
        if self._active_speech is not None:
            self._active_speech.stop()
            self._active_speech = None
        if self._pending_confirm is not None and not self._pending_confirm.future.done():
            self._pending_confirm.future.set_result(False)
            self._pending_confirm = None
        if self._active_task and not self._active_task.done():
            self._active_task.cancel()
        self._resume_wake_word()

    async def instant_voice_cancel(self, phrase: str = "cancel", propagate_remote: bool = True) -> None:
        """Immediate kill-switch triggered when user says 'cancel' / 'stop' / 'abbrechen' (synced across PC & phone)."""
        if propagate_remote and self._phone_hub is not None and self._phone_hub.is_phone_connected:
            try:
                await self._phone_hub.send_cancel_relay()
            except Exception:
                pass
        if self._state == "IDLE":
            self._disarm_cancel_monitor()
            return
        log.info("Instant voice cancel (%s, propagate=%s) while in state=%s", phrase, propagate_remote, self._state)
        self.cancel_active_turn()
        self._sound_fx.play(StarkCue.ABORT)
        await self._set_state("IDLE", "", overlay_visible=False)

    def resolve_confirmation(self, confirm_id: str | None, approved: bool) -> bool:
        pc = self._pending_confirm
        if pc is None or pc.future.done():
            return False
        if confirm_id and confirm_id != pc.confirm_id:
            return False
        pc.future.set_result(bool(approved))
        return True

    # --- Remote Control Mode (Sticky Target Device Takeover) ---

    def _check_remote_session_expiry(self) -> bool:
        if not self._remote_target_device_id:
            return False
        if (time.monotonic() - self._remote_target_ts) > _REMOTE_CONTROL_TTL_SEC:
            self._remote_target_device_id = None
            self._remote_target_name = ""
            self._remote_target_ts = 0.0
            return True
        return False

    def get_remote_session_state(self) -> dict[str, Any]:
        self._check_remote_session_expiry()
        active = bool(self._remote_target_device_id)
        rem = max(0, int(_REMOTE_CONTROL_TTL_SEC - (time.monotonic() - self._remote_target_ts))) if active else 0
        return {
            "active": active,
            "target_device_id": self._remote_target_device_id or "",
            "target_device_name": self._remote_target_name if active else "",
            "expires_in_sec": rem,
        }

    async def set_remote_session_target(self, device_id: str, display_name: str) -> dict[str, Any]:
        clean_id = (device_id or "").strip()
        clean_name = (display_name or clean_id).strip()
        if not clean_id:
            return await self.clear_remote_session_target()
        self._remote_target_device_id = clean_id
        self._remote_target_name = clean_name
        self._remote_target_ts = time.monotonic()
        state = self.get_remote_session_state()
        await self._emit_ui(
            {
                "type": "remote_session",
                "active": True,
                "target_device_id": clean_id,
                "target_device_name": clean_name,
            }
        )
        return state

    async def clear_remote_session_target(self) -> dict[str, Any]:
        self._remote_target_device_id = None
        self._remote_target_name = ""
        self._remote_target_ts = 0.0
        await self._emit_ui(
            {
                "type": "remote_session",
                "active": False,
                "target_device_id": "",
                "target_device_name": "",
            }
        )
        return self.get_remote_session_state()

    # --- Parked 2-Phase Deadlock-Free Remote Confirmations & Direct Remote Tool RPC ---

    def _prune_parked_confirms(self) -> None:
        now = time.monotonic()
        expired = [cid for cid, item in self._parked_remote_confirms.items() if (now - item["created_at"]) > _PARKED_CONFIRM_TTL_SEC]
        for cid in expired:
            self._parked_remote_confirms.pop(cid, None)

    async def _park_remote_confirmation(
        self,
        tool_name: str,
        arguments: dict[str, Any],
        origin_device_id: str | None,
        summary: str,
    ) -> tuple[str, str]:
        self._prune_parked_confirms()
        cid = f"cnf_{uuid.uuid4().hex[:8]}"
        origin = (origin_device_id or "").strip()
        self._parked_remote_confirms[cid] = {
            "confirm_id": cid,
            "tool_name": tool_name,
            "arguments": dict(arguments),
            "origin_device_id": origin,
            "summary": summary,
            "created_at": time.monotonic(),
        }
        if self._phone_hub is not None and self._phone_hub.is_phone_connected:
            try:
                await self._phone_hub.send_confirm_prompt(
                    cid,
                    tool_name,
                    summary,
                    to_device_id=origin or "*",
                )
            except Exception as exc:
                log.warning("Could not send targeted confirm_prompt for parked confirmation %s: %s", cid, exc)

        s = self._settings_store.current
        self_name = s.device_name or "Windows PC"
        self_id = s.device_id
        prompt_msg = (
            f"CONFIRMATION_REQUIRED [confirm_id={cid}]: {self_name} requires authorization to {summary}. "
            f"Ask the user; if approved call mesh_device_action(target_device='{self_id}', "
            f"action='confirm_action', value='{cid}:approve') or '{cid}:deny'."
        )
        return cid, prompt_msg

    async def _attach_optional_preview(self, result: ToolResult, return_preview: bool) -> ToolResult:
        if not return_preview or not result.success:
            return result
        if isinstance(result.data, dict) and (result.data.get("preview_jpeg_b64") or result.data.get("jpeg_b64")):
            return result
        try:
            import base64
            from ..tools.telemetry import get_foreground_window_title
            from ..tools.windows_vision import capture_monitors_jpeg_sync, is_window_privacy_protected

            fg = await asyncio.to_thread(get_foreground_window_title)
            if not is_window_privacy_protected(fg):
                caps = await asyncio.to_thread(capture_monitors_jpeg_sync, "primary", 640)
                if caps:
                    data = dict(result.data or {})
                    data["preview_jpeg_b64"] = base64.b64encode(caps[0][1]).decode("ascii")
                    return ToolResult(success=result.success, output=result.output, data=data)
        except Exception:
            pass
        return result

    async def execute_remote_tool(
        self,
        tool_name: str,
        arguments: dict[str, Any],
        origin_device_id: str | None = None,
        live_caller: bool = False,
        return_preview: bool = False,
    ) -> ToolResult:
        """Executes a single registered tool via universal remote tool RPC through ToolRegistry + SafetyGuard + audit log."""
        s = self._settings_store.current
        tool = self._registry.get(tool_name)
        if tool is None:
            return ToolResult.fail(f"Unknown tool '{tool_name}'.")

        args_dict = dict(arguments or {})
        eff_risk, needs_confirm, confirm_summary = assess_tool_safety(
            tool_name, args_dict, safety_mode=s.safety_mode, tool=tool
        )
        if needs_confirm:
            if live_caller:
                cid, msg = await self._park_remote_confirmation(
                    tool_name=tool_name,
                    arguments=args_dict,
                    origin_device_id=origin_device_id,
                    summary=confirm_summary,
                )
                return ToolResult.fail(
                    msg,
                    data={
                        "confirmation_required": True,
                        "confirm_id": cid,
                        "tool_name": tool_name,
                        "summary": confirm_summary,
                    },
                )
            lang = detect_spoken_language(confirm_summary, s.language_mode)
            approved = await self._request_confirmation(
                tool_name=tool_name,
                summary=confirm_summary,
                arguments=args_dict,
                speak=False,
                language=lang,
                origin_device_id=origin_device_id,
            )
            if not approved:
                self._sound_fx.play(StarkCue.ABORT)
                self._db.log_audit(
                    tool_name,
                    json.dumps(args_dict, ensure_ascii=False),
                    eff_risk.value,
                    approved=False,
                    success=False,
                    summary="Cancelled by user.",
                )
                return ToolResult.fail("Action cancelled by the user.")

        tool_ctx = ToolContext(
            settings_store=self._settings_store,
            db=self._db,
            gemini_factory=self.build_gemini_client,
            phone_hub=self._phone_hub,
            notify_ui=self._emit_ui,
            orchestrator=self,
            is_live_voice=False,
            image_canvas_manager=self.image_canvas_manager,
            web_app_manager=self.web_app_manager,
            notes_manager=self.notes_manager,
        )
        self._sound_fx.play(StarkCue.EXECUTE)
        try:
            result = await tool.execute(args_dict, tool_ctx)
        except Exception as exc:
            log.exception("Remote tool %s failed: %s", tool_name, exc)
            result = ToolResult.fail(f"Tool '{tool_name}' error: {exc}")

        self._db.log_audit(
            tool_name,
            json.dumps(args_dict, ensure_ascii=False),
            eff_risk.value,
            approved=True,
            success=result.success,
            summary=result.output[:300],
        )
        return await self._attach_optional_preview(result, return_preview)

    async def resolve_parked_confirm(
        self,
        confirm_id: str,
        approved: bool,
    ) -> tuple[bool, str, dict[str, Any] | None]:
        """Resolves a parked 2-phase remote confirmation (via confirm_action RPC or 1-tap UI confirm_reply)."""
        self._prune_parked_confirms()
        cid = (confirm_id or "").strip()
        entry = self._parked_remote_confirms.pop(cid, None)
        if entry is None:
            return False, f"Confirmation '{cid}' not found or expired.", None

        tool_name = str(entry["tool_name"])
        arguments = dict(entry.get("arguments") or {})
        summary = str(entry.get("summary") or tool_name)
        tool = self._registry.get(tool_name)
        if tool is None:
            return False, f"Unknown tool '{tool_name}'.", None

        if not approved:
            self._sound_fx.play(StarkCue.ABORT)
            self._db.log_audit(
                tool_name,
                json.dumps(arguments, ensure_ascii=False),
                tool.spec.risk_level.value,
                approved=False,
                success=False,
                summary=f"Denied remote confirmation ({cid}).",
            )
            return (
                True,
                f"Action cancelled by user (denied: {summary}).",
                {"confirm_id": cid, "approved": False, "cancelled": True, "tool_name": tool_name},
            )

        tool_ctx = ToolContext(
            settings_store=self._settings_store,
            db=self._db,
            gemini_factory=self.build_gemini_client,
            phone_hub=self._phone_hub,
            notify_ui=self._emit_ui,
            orchestrator=self,
            is_live_voice=False,
            image_canvas_manager=self.image_canvas_manager,
            web_app_manager=self.web_app_manager,
            notes_manager=self.notes_manager,
        )
        self._sound_fx.play(StarkCue.EXECUTE)
        try:
            result = await tool.execute(arguments, tool_ctx)
        except Exception as exc:
            log.exception("Confirmed remote tool %s failed: %s", tool_name, exc)
            result = ToolResult.fail(f"Tool '{tool_name}' error: {exc}")

        self._db.log_audit(
            tool_name,
            json.dumps(arguments, ensure_ascii=False),
            tool.spec.risk_level.value,
            approved=True,
            success=result.success,
            summary=result.output[:300],
        )
        data = dict(result.data or {})
        data.setdefault("confirm_id", cid)
        data.setdefault("approved", True)
        data.setdefault("tool_name", tool_name)
        return result.success, result.output, data

    async def trigger_voice_session(self, source: str = "hotkey") -> None:
        """Wakes the 3D orb, listens with VAD, and processes a spoken request."""
        if not self._settings_store.current.jarvis_enabled:
            return
        if self._active_task and not self._active_task.done():
            # Barge-in: cancel ongoing speech/turn and start listening fresh
            self.cancel_active_turn()
            await asyncio.sleep(0.08)

        self._active_task = asyncio.create_task(self._run_voice_session(source))

    async def _speak_text_locally(self, text: str, language_hint: str = "") -> None:
        clean = (text or "").strip()
        s = self._settings_store.current
        if not clean or not s.tts_enabled:
            return
        loop = asyncio.get_running_loop()
        lang = detect_spoken_language(language_hint or clean, s.language_mode)
        sp = SpeechStreamSession(
            tts_client=self._tts_client,
            api_key=s.gemini_api_key if s.neural_jarvis_voice else "",
            voice_name=s.resolve_voice_for_language(lang),
            language=lang,
            dsp_enabled=s.intercom_dsp_enabled,
            on_rms=lambda lvl: self._emit_rms_threadsafe(loop, lvl),
        )
        self._active_speech = sp
        try:
            sp.start()
            await self._set_state("SPEAKING", clean)
            await sp.enqueue(clean)
            await sp.finish()
        finally:
            self._active_speech = None

    async def run_text_directive(
        self,
        text: str,
        speak: bool = True,
        show_overlay: bool = False,
        from_phone_relay: bool = False,
        origin_device_id: str | None = None,
        request_id: str | None = None,
        reset_session: bool = False,
        live_caller: bool = False,
        return_preview: bool = False,
    ) -> str:
        """Processes a typed directive from the HUD, phone relay, or protocol."""
        if not self._settings_store.current.jarvis_enabled:
            return "J.A.R.V.I.S. is currently switched OFF."
        clean = text.strip()
        if not clean:
            return ""

        # Handle Remote Control Mode (local directives only)
        if not from_phone_relay:
            if self._check_remote_session_expiry():
                await self._emit_ui(
                    {
                        "type": "remote_session",
                        "active": False,
                        "target_device_id": "",
                        "target_device_name": "",
                    }
                )
            if self._remote_target_device_id:
                target_id = self._remote_target_device_id
                target_name = self._remote_target_name or target_id
                if is_remote_session_exit_phrase(clean):
                    await self.clear_remote_session_target()
                    s = self._settings_store.current
                    lang = detect_spoken_language(clean, s.language_mode)
                    reply = (
                        f"Fernsteuerung von {target_name} beendet. Ich bin wieder auf diesem PC, {s.user_title}."
                        if lang == "de"
                        else f"Exited remote control of {target_name}. Back on this PC, {s.user_title}."
                    )
                    if speak:
                        await self._speak_text_locally(reply, language_hint=clean)
                        await self._set_state("IDLE", "", overlay_visible=False if show_overlay else None)
                    await self._emit_ui({"type": "transcript", "user": clean, "assistant": reply})
                    return reply

                # Proxy directly to locked remote device and speak reply locally
                self._remote_target_ts = time.monotonic()
                async with self._lock:
                    self._pause_wake_word()
                    self._capture_cancel.clear()
                    try:
                        await self._set_state(
                            "EXECUTING",
                            f"Controlling {target_name}...",
                            overlay_visible=True if show_overlay else None,
                        )
                        if self._phone_hub is None:
                            reply = f"Mesh hub unavailable while controlling {target_name}."
                        else:
                            _ok, reply, _data = await self._phone_hub.relay_to_device(
                                target_id,
                                "run_directive",
                                {"directive": clean, "live_caller": False},
                            )
                            reply = reply or f"Completed on {target_name}."
                        if speak and reply:
                            await self._speak_text_locally(reply, language_hint=clean)
                        if reply:
                            self.last_assistant_reply = reply
                        await self._emit_ui({"type": "transcript", "user": clean, "assistant": reply})
                        return reply
                    except asyncio.CancelledError:
                        return "Cancelled."
                    finally:
                        await self._set_state("IDLE", "", overlay_visible=False if show_overlay else None)
                        self._resume_wake_word()

        async with self._lock:
            self._pause_wake_word()
            self._capture_cancel.clear()
            self._from_phone_relay = from_phone_relay
            self._remote_origin_device_id = (origin_device_id or "").strip() or None
            self._remote_live_caller = bool(live_caller)
            try:
                if show_overlay:
                    await self._set_state("THINKING", clean, overlay_visible=True)
                else:
                    await self._set_state("THINKING", clean)
                reply = await self._execute_turn(
                    user_text=clean,
                    audio_wav=None,
                    speak=speak,
                    origin_device_id=self._remote_origin_device_id,
                    request_id=request_id,
                    reset_session=reset_session,
                    live_caller=live_caller,
                    return_preview=return_preview,
                )
                return reply
            except asyncio.CancelledError:
                return "Cancelled."
            finally:
                self._from_phone_relay = False
                self._remote_origin_device_id = None
                self._remote_live_caller = False
                await self._set_state("IDLE", "", overlay_visible=False if show_overlay else None)
                self._resume_wake_word()

    async def _run_voice_session(self, source: str) -> None:
        loop = asyncio.get_running_loop()
        self._pause_wake_word()
        self._capture_cancel.clear()

        async with self._lock:
            try:
                s = self._settings_store.current
                if not s.gemini_api_key.strip():
                    await self._set_state("ERROR", "Configure your Gemini API key in Jarvis Settings.", overlay_visible=True)
                    self._sound_fx.play(StarkCue.ABORT)
                    await asyncio.sleep(2.4)
                    return

                self._end_conversation_requested = False
                self._sound_fx.play(StarkCue.WAKE)
                await self._set_state("LISTENING", "Listening...", overlay_visible=True)

                # Tier 1A: Gemini 4 Live (~0.39s Bidirectional Speech-to-Speech WebSocket) with zero-repeat fallback.
                # When distinct EN & DE voices are configured in BILINGUAL_EN_DE mode, automatically use
                # Tier 1B + Neural Streaming TTS so every English & German turn speaks in its exact chosen voice.
                distinct_bilingual = s.has_distinct_bilingual_voices()
                if distinct_bilingual and s.live_voice_mode_enabled:
                    log.info(
                        "Using Neural Streaming TTS for distinct EN/DE voices (%s / %s)",
                        s.resolve_voice_for_language("en"),
                        s.resolve_voice_for_language("de"),
                    )
                use_live = (
                    (s.provider or "GEMINI").upper() == "GEMINI"
                    and bool(s.live_voice_mode_enabled)
                    and not distinct_bilingual
                    and bool(s.gemini_api_key.strip())
                )
                fallback_wav: bytes | None = None
                fallback_text: str = ""
                if use_live:
                    self._last_live_fallback_transcript = ""
                    live_handled, fallback_wav = await self._run_live_voice_loop(loop)
                    if live_handled:
                        return
                    fallback_text = getattr(self, "_last_live_fallback_transcript", "").strip()
                    self._last_live_fallback_transcript = ""

                if fallback_text:
                    wav_bytes: bytes | None = None
                elif fallback_wav is not None:
                    wav_bytes = fallback_wav
                else:
                    wav_bytes = await asyncio.to_thread(
                        capture_utterance_wav,
                        self._capture_cancel,
                        lambda lvl: self._emit_rms_threadsafe(loop, lvl),
                        12.0,
                        5.2,
                        0.72,
                        0.30,
                    )

                if (not fallback_text and not wav_bytes) or self._capture_cancel.is_set():
                    await self._set_state("IDLE", "", overlay_visible=False)
                    return

                self._end_conversation_requested = False
                await self._set_state("THINKING", "Processing...", overlay_visible=True)
                await self._execute_turn(
                    user_text=fallback_text,
                    audio_wav=None if fallback_text else wav_bytes,
                    speak=s.tts_enabled,
                    play_done_cue=not self._settings_store.current.continuous_conversation,
                )

                # Multi-turn follow-up loop when continuous_conversation is enabled
                follow_turns = 0
                while (
                    self._settings_store.current.continuous_conversation
                    and not self._capture_cancel.is_set()
                    and not self._end_conversation_requested
                    and follow_turns < 6
                ):
                    # Let laptop speaker tail decay cleanly before opening follow-up mic
                    await asyncio.sleep(0.28)
                    if self._capture_cancel.is_set():
                        break
                    await self._set_state("LISTENING", "Listening for follow-up...", overlay_visible=True)
                    follow_wav = await asyncio.to_thread(
                        capture_utterance_wav,
                        self._capture_cancel,
                        lambda lvl: self._emit_rms_threadsafe(loop, lvl),
                        12.0,
                        4.5,
                        0.72,
                        0.28,
                    )
                    if not follow_wav or self._capture_cancel.is_set():
                        break
                    follow_turns += 1
                    self._end_conversation_requested = False
                    await self._set_state("THINKING", "Processing...", overlay_visible=True)
                    await self._execute_turn(
                        user_text="",
                        audio_wav=follow_wav,
                        speak=self._settings_store.current.tts_enabled,
                        play_done_cue=not self._settings_store.current.continuous_conversation,
                    )
                    if self._end_conversation_requested:
                        log.info("Ending Tier 1B follow-up loop cleanly (end_conversation requested).")
                        break

                if self._settings_store.current.continuous_conversation and not self._capture_cancel.is_set():
                    self._sound_fx.play(StarkCue.DONE)

            except asyncio.CancelledError:
                log.info("Voice session cancelled (%s)", source)
            except Exception as exc:
                log.exception("Voice session error: %s", exc)
                self._sound_fx.play(StarkCue.ABORT)
                await self._set_state("ERROR", str(exc)[:180], overlay_visible=True)
                await asyncio.sleep(2.4)
            finally:
                await self._set_state("IDLE", "", overlay_visible=False)
                self._resume_wake_word()

    async def _execute_single_tool(
        self,
        tool_name: str,
        arguments: dict[str, Any],
        tool_ctx: ToolContext,
        speak: bool,
        language: str,
    ) -> ToolResult:
        """Executes a tool with full Hard Safety Rails (confirmation prompt + audit logging)."""
        s = self._settings_store.current
        tool = self._registry.get(tool_name)
        if tool is None:
            return ToolResult.fail(f"Unknown tool '{tool_name}'.")

        eff_risk, needs_confirm, confirm_summary = assess_tool_safety(
            tool_name, arguments, safety_mode=s.safety_mode, tool=tool
        )
        approved = True
        if needs_confirm:
            if self._from_phone_relay and self._remote_live_caller:
                cid, msg = await self._park_remote_confirmation(
                    tool_name=tool_name,
                    arguments=arguments,
                    origin_device_id=self._remote_origin_device_id,
                    summary=confirm_summary,
                )
                return ToolResult.fail(
                    msg,
                    data={
                        "confirmation_required": True,
                        "confirm_id": cid,
                        "tool_name": tool_name,
                        "summary": confirm_summary,
                    },
                )
            approved = await self._request_confirmation(
                tool_name=tool_name,
                summary=confirm_summary,
                arguments=arguments,
                speak=speak,
                language=language,
                origin_device_id=self._remote_origin_device_id,
            )
        if not approved:
            self._sound_fx.play(StarkCue.ABORT)
            self._db.log_audit(
                tool_name,
                json.dumps(arguments, ensure_ascii=False),
                eff_risk.value,
                approved=False,
                success=False,
                summary="Cancelled by user.",
            )
            return ToolResult.fail("Action cancelled by the user.")

        self._sound_fx.play(StarkCue.EXECUTE)
        await self._set_state("EXECUTING", f"{tool_name}...")
        try:
            result = await tool.execute(arguments, tool_ctx)
        except Exception as exc:
            log.exception("Tool %s failed: %s", tool_name, exc)
            result = ToolResult.fail(f"Tool '{tool_name}' error: {exc}")

        self._db.log_audit(
            tool_name,
            json.dumps(arguments, ensure_ascii=False),
            eff_risk.value,
            approved=True,
            success=result.success,
            summary=result.output[:300],
        )
        await self._set_state("THINKING", "Analyzing result...")
        return result

    async def _run_live_voice_loop(
        self,
        loop: asyncio.AbstractEventLoop,
        mic_chunks_override: list[Any] | None = None,
    ) -> tuple[bool, bytes | None]:
        """
        Runs an on-demand Gemini 4 Live WebSocket session (0 idle quota when closed).
        Returns (handled, fallback_wav):
          - (True, None): Live completed the voice session cleanly (including follow-ups or silence).
          - (False, fallback_wav): Live failed before emitting audio -> caller transparently falls back
            to Tier 1B using `fallback_wav` (if buffered) so the user never repeats themselves!
        """
        s = self._settings_store.current
        memories = self._db.list_memories()
        protocols = self._db.list_protocols()
        mesh_devices = self._phone_hub.list_mesh_devices_with_status() if self._phone_hub else []
        phone_linked = bool(
            (self._phone_hub and self._phone_hub.has_mesh_peers) or s.paired_phone_name.strip()
        )
        phone_ctx = self._phone_hub.phone_status_summary() if self._phone_hub else "Phone not linked."
        cross_device_ctx: list[dict[str, Any]] | None = None
        if s.conversation_continuity_enabled and self._phone_hub:
            cross_device_ctx = self._phone_hub.get_recent_cross_device_context(max_age_sec=1800.0)

        _has_active_draw, has_recent_arch_draw, active_draw_ctx = self._get_drawing_context_flags()
        live_prompt = build_system_prompt(
            s,
            self._telemetry_provider(),
            phone_ctx,
            memories,
            protocols,
            phone_linked=phone_linked,
            mesh_devices=mesh_devices,
            cross_device_history=cross_device_ctx,
            for_live_audio=True,
            active_drawing_context=active_draw_ctx,
        )
        remote_state = self.get_remote_session_state()
        if remote_state.get("active") and remote_state.get("target_device_id"):
            r_id = remote_state["target_device_id"]
            r_name = remote_state["target_device_name"] or r_id
            live_prompt += (
                f"\n\n## ACTIVE REMOTE CONTROL MODE (LOCKED TARGET: {r_name}, id={r_id})\n"
                f"- The user has explicitly locked J.A.R.V.I.S. onto remote device '{r_name}' (device_id='{r_id}').\n"
                f"- Route ALL user commands and questions to '{r_name}' via mesh_device_action(target_device='{r_id}', action='run_directive', value='<complete request>') "
                f"or mesh_remote_tool(target_device='{r_id}', ...) unless the user explicitly asks to stop controlling or switch back "
                f"(in which case call mesh_remote_session(action='stop'))."
            )
        all_specs = self._registry.specs()
        eligible_specs = filter_active_tool_specs(
            all_specs,
            s,
            phone_linked=phone_linked,
            has_recent_archived_drawing=has_recent_arch_draw,
        )
        live_tools = select_live_tools(eligible_specs)
        tool_ctx = ToolContext(
            settings_store=self._settings_store,
            db=self._db,
            gemini_factory=self.build_gemini_client,
            phone_hub=self._phone_hub,
            notify_ui=self._emit_ui,
            orchestrator=self,
            is_live_voice=True,
            image_canvas_manager=self.image_canvas_manager,
            web_app_manager=self.web_app_manager,
            notes_manager=self.notes_manager,
        )

        live_lang = "de" if (s.language_mode or "BILINGUAL_EN_DE").upper() == "GERMAN_ONLY" else "en"
        live_lang_code = "de-DE" if live_lang == "de" else "en-GB"
        session = await self._live_client.open_session(
            api_key=s.gemini_api_key,
            preferred_model=s.live_voice_model,
            system_prompt=live_prompt,
            voice_name=s.resolve_voice_for_language(live_lang),
            tools=live_tools,
            dsp_enabled=s.intercom_dsp_enabled,
            on_rms=lambda lvl: self._emit_rms_threadsafe(loop, lvl),
            setup_timeout_sec=3.5,
            language_code=live_lang_code,
        )
        if session is None:
            log.info("Gemini Live unavailable (%s) — falling back to Tier 1B", self._live_client.last_error)
            return False, None

        self._active_live_session = session
        last_user_txt = ""

        async def _handle_live_tool(fc: LiveToolCallItem) -> str:
            lang = detect_spoken_language(last_user_txt, s.language_mode)
            res = await self._execute_single_tool(
                tool_name=fc.name,
                arguments=fc.arguments,
                tool_ctx=tool_ctx,
                speak=s.tts_enabled,
                language=lang,
            )
            return res.output

        async def _handle_live_state(st: str, cap: str) -> None:
            await self._set_state(st, cap, overlay_visible=True)

        try:
            self._end_conversation_requested = False
            turn_res = await session.run_turn(
                on_tool_call=_handle_live_tool,
                on_state=_handle_live_state,
                on_rms=lambda lvl: self._emit_rms_threadsafe(loop, lvl),
                max_duration_sec=18.0,
                no_speech_timeout_sec=8.0,
                trailing_silence_sec=1.55,
                min_speech_sec=0.28,
                mic_chunks_override=mic_chunks_override,
            )
            if not turn_res.ok and not turn_res.emitted_audio:
                log.warning("Gemini Live dropped before speaking (%s) — falling back to Tier 1B", turn_res.error)
                self._last_live_fallback_transcript = (turn_res.user_transcript or "").strip()
                return False, turn_res.fallback_wav

            if self._capture_cancel.is_set() or turn_res.no_speech:
                return True, None

            last_user_txt = turn_res.user_transcript
            if turn_res.assistant_transcript:
                self.last_assistant_reply = turn_res.assistant_transcript
            if turn_res.assistant_transcript or turn_res.user_transcript:
                if s.conversation_continuity_enabled and self._phone_hub:
                    try:
                        await self._phone_hub.publish_conversation_turns(
                            [
                                {"role": "user", "text": turn_res.user_transcript or "[Voice request]"},
                                {"role": "assistant", "text": turn_res.assistant_transcript or "[Live audio reply]"},
                            ],
                            broadcast=True,
                        )
                    except Exception:
                        pass
                await self._emit_ui(
                    {
                        "type": "transcript",
                        "user": turn_res.user_transcript,
                        "assistant": turn_res.assistant_transcript,
                    }
                )

            should_end = self._end_conversation_requested or is_conversation_ending_phrase(turn_res.user_transcript)
            if should_end or not self._settings_store.current.continuous_conversation or mic_chunks_override is not None:
                if should_end:
                    log.info(
                        "Ending Live voice session cleanly after initial turn (tool=%s, transcript=%r)",
                        self._end_conversation_requested,
                        turn_res.user_transcript,
                    )
                if not self._capture_cancel.is_set():
                    self._sound_fx.play(StarkCue.DONE)
                return True, None

            # Multi-turn follow-up loop on the SAME live WebSocket
            follow_turns = 0
            while (
                self._settings_store.current.continuous_conversation
                and not self._capture_cancel.is_set()
                and follow_turns < 6
            ):
                await asyncio.sleep(0.25)
                if self._capture_cancel.is_set():
                    break
                self._end_conversation_requested = False
                await self._set_state("LISTENING", "Listening for follow-up...", overlay_visible=True)
                f_res = await session.run_turn(
                    on_tool_call=_handle_live_tool,
                    on_state=_handle_live_state,
                    on_rms=lambda lvl: self._emit_rms_threadsafe(loop, lvl),
                    max_duration_sec=18.0,
                    no_speech_timeout_sec=7.0,
                    trailing_silence_sec=1.55,
                    min_speech_sec=0.28,
                )
                if f_res.no_speech or self._capture_cancel.is_set():
                    break
                if not f_res.ok and not f_res.emitted_audio:
                    if f_res.user_transcript.strip() or f_res.fallback_wav:
                        await session.close()
                        self._active_live_session = None
                        await self._set_state("THINKING", "Processing...", overlay_visible=True)
                        await self._execute_turn(
                            user_text=f_res.user_transcript.strip(),
                            audio_wav=None if f_res.user_transcript.strip() else f_res.fallback_wav,
                            speak=self._settings_store.current.tts_enabled,
                            play_done_cue=False,
                        )
                    break
                follow_turns += 1
                last_user_txt = f_res.user_transcript or last_user_txt
                if f_res.assistant_transcript:
                    self.last_assistant_reply = f_res.assistant_transcript
                if f_res.assistant_transcript or f_res.user_transcript:
                    await self._emit_ui(
                        {
                            "type": "transcript",
                            "user": f_res.user_transcript,
                            "assistant": f_res.assistant_transcript,
                        }
                    )
                if self._end_conversation_requested or is_conversation_ending_phrase(f_res.user_transcript):
                    log.info(
                        "Ending Live follow-up loop cleanly (tool=%s, transcript=%r)",
                        self._end_conversation_requested,
                        f_res.user_transcript,
                    )
                    break

            if not self._capture_cancel.is_set():
                self._sound_fx.play(StarkCue.DONE)
            return True, None
        finally:
            await session.close()
            self._active_live_session = None

    async def _execute_turn(
        self,
        user_text: str,
        audio_wav: bytes | None,
        speak: bool,
        play_done_cue: bool = True,
        origin_device_id: str | None = None,
        request_id: str | None = None,
        reset_session: bool = False,
        live_caller: bool = False,
        return_preview: bool = False,
    ) -> str:
        s = self._settings_store.current
        loop = asyncio.get_running_loop()
        self._end_conversation_requested = False
        if user_text.strip() and is_conversation_ending_phrase(user_text):
            self._end_conversation_requested = True

        # Expire stale local conversational context after 3 minutes of silence (leave untouched for remote directives)
        if not self._from_phone_relay:
            now = time.monotonic()
            if now - self._last_turn_ts > 180.0:
                self._history.clear()
            self._last_turn_ts = now

        tool_ctx = ToolContext(
            settings_store=self._settings_store,
            db=self._db,
            gemini_factory=self.build_gemini_client,
            phone_hub=self._phone_hub,
            notify_ui=self._emit_ui,
            orchestrator=self,
            is_live_voice=False,
            image_canvas_manager=self.image_canvas_manager,
            web_app_manager=self.web_app_manager,
            notes_manager=self.notes_manager,
        )

        # Check custom/built-in Stark protocol shortcuts for typed directives
        effective_text = user_text
        matched_protocol = False
        if effective_text:
            lowered = effective_text.lower()
            for proto in self._db.list_protocols():
                trig = str(proto.get("trigger_phrase", "")).lower().strip()
                if trig and trig in lowered:
                    effective_text = (
                        f"Execute Stark Protocol '{proto.get('name')}': {proto.get('command_prompt')}\n"
                        f"(Original request: {user_text})"
                    )
                    matched_protocol = True
                    break

        # Tier 0: Local EN + DE Instant Reflexes (<50 ms, 100% offline, zero cloud calls).
        # Skip single-step reflexes for multi-clause/long remote mesh directives so Gemini 4 pilots every step cleanly.
        skip_reflex_remote = self._from_phone_relay and (
            "," in effective_text
            or ";" in effective_text
            or len(effective_text.strip()) > 42
        )
        has_active_draw, has_recent_arch_draw, active_draw_ctx = self._get_drawing_context_flags()
        if audio_wav is None and not matched_protocol and not skip_reflex_remote and user_text.strip():
            reflex = match_local_reflex(
                user_text,
                user_title=s.user_title,
                language_mode=s.language_mode,
                has_active_drawing=has_active_draw,
                has_recent_archived_drawing=has_recent_arch_draw,
            )
            if reflex is not None:
                self._sound_fx.play(StarkCue.EXECUTE)
                reply = await execute_local_reflex(reflex, self._registry, tool_ctx, user_title=s.user_title)
                self._db.log_audit(
                    reflex.tool_name or f"local_reflex:{reflex.intent}",
                    json.dumps(reflex.tool_args, ensure_ascii=False),
                    "SAFE",
                    approved=True,
                    success=True,
                    summary=reply[:300],
                )
                if speak and s.tts_enabled:
                    sp = SpeechStreamSession(
                        tts_client=self._tts_client,
                        api_key=s.gemini_api_key if s.neural_jarvis_voice else "",
                        voice_name=s.resolve_voice_for_language(reflex.language),
                        language=reflex.language,
                        dsp_enabled=s.intercom_dsp_enabled,
                        on_rms=lambda lvl: self._emit_rms_threadsafe(loop, lvl),
                    )
                    self._active_speech = sp
                    try:
                        sp.start()
                        await self._set_state("SPEAKING", reply)
                        await sp.enqueue(reply)
                        await sp.finish()
                    finally:
                        self._active_speech = None
                    if play_done_cue:
                        self._sound_fx.play(StarkCue.DONE)
                if reply and s.conversation_continuity_enabled and self._phone_hub:
                    try:
                        await self._phone_hub.publish_conversation_turns(
                            [
                                {"role": "user", "text": user_text},
                                {"role": "assistant", "text": reply},
                            ],
                            broadcast=True,
                        )
                    except Exception as exc:
                        log.debug("Could not publish conversation continuity tail: %s", exc)
                if reply:
                    self.last_assistant_reply = reply
                await self._emit_ui({"type": "transcript", "user": user_text, "assistant": reply})
                return reply

        use_openai = (audio_wav is None) and ((s.provider or "GEMINI").upper() == "OPENAI_COMPATIBLE")
        if use_openai:
            is_local_oai = any(h in (s.open_ai_base_url or "").lower() for h in ("127.0.0.1", "localhost"))
            if not s.open_ai_api_key.strip() and not is_local_oai:
                return "OpenAI-compatible API key is not configured. Open Jarvis Settings to add your key."
        elif not s.gemini_api_key.strip():
            return "Gemini API key is not configured. Open Jarvis Settings or scan the QR code from your phone."

        lang_mode = (s.language_mode or "BILINGUAL_EN_DE").upper()
        if audio_wav is not None:
            tag_hint = (
                "Begin your final spoken reply with '[DE] ' or '[EN] '. "
                if lang_mode == "BILINGUAL_EN_DE"
                else ""
            )
            user_msg = LlmMessage(
                role="user",
                content=(
                    "Listen carefully to the user's spoken request in this audio (English or German). "
                    "Execute any needed tools or respond directly in the EXACT same language they spoke, "
                    f"ignoring English tool names and outputs. {tag_hint}"
                    "If the audio is empty noise or unintelligible, reply briefly asking them to repeat."
                ),
                audio_wav=audio_wav,
            )
        else:
            user_msg = LlmMessage(role="user", content=effective_text)

        is_remote_directive = bool(self._from_phone_relay and audio_wav is None)
        origin_key = (origin_device_id or "").strip() or "_default_remote"
        if is_remote_directive:
            # Per-origin rolling remote session store (max 12 messages, 300s TTL, isolated from local self._history)
            now_mono = time.monotonic()
            stale_keys = [
                k for k, (ts, _msgs) in self._remote_sessions.items() if (now_mono - ts) > _REMOTE_SESSION_TTL_SEC
            ]
            for k in stale_keys:
                self._remote_sessions.pop(k, None)
            if reset_session:
                self._remote_sessions.pop(origin_key, None)
            prior_entry = self._remote_sessions.get(origin_key)
            if prior_entry is not None and (now_mono - prior_entry[0]) <= _REMOTE_SESSION_TTL_SEC:
                turn_history = list(prior_entry[1])
            else:
                turn_history = []
            turn_history.append(user_msg)
            turn_history = _trim_history_cleanly(turn_history, max_len=_REMOTE_SESSION_MAX_MSGS)
        else:
            self._history.append(user_msg)
            # Keep conversation window compact on clean user boundaries (max 16 messages)
            self._history = _trim_history_cleanly(self._history, max_len=_LOCAL_HISTORY_MAX_MSGS)
            turn_history = self._history

        route: ModelRouteDecision | None = None
        if audio_wav is None:
            route = route_model_for_task(effective_text, s, task_kind="chat")
        escalate = bool(route is not None and route.tier != ModelTier.FAST.value)
        model_override = route.model if escalate and route is not None else None
        thinking_override = route.thinking_level if escalate and route is not None else None
        if escalate and route is not None:
            log.info(
                "Auto-routing turn [%s] -> %s (%s): %s",
                route.tier,
                route.model,
                route.thinking_level,
                route.reason,
            )
        elif is_remote_directive and "flash-lite" in (s.gemini_model or "").lower():
            log.info("Upgrading remote mesh directive from %s to gemini-4-hydrogen (LOW)", s.gemini_model)
        if escalate and model_override:
            try:
                llm_client = self.build_llm_client(
                    escalate=escalate,
                    require_gemini=(audio_wav is not None),
                    remote_directive=is_remote_directive,
                    model_override=model_override,
                    thinking_level_override=thinking_override,
                )
            except TypeError:
                llm_client = self.build_llm_client(
                    escalate=escalate,
                    require_gemini=(audio_wav is not None),
                    remote_directive=is_remote_directive,
                )
        else:
            llm_client = self.build_llm_client(
                escalate=escalate,
                require_gemini=(audio_wav is not None),
                remote_directive=is_remote_directive,
            )
        memories = self._db.list_memories()
        protocols = self._db.list_protocols()
        mesh_devices = self._phone_hub.list_mesh_devices_with_status() if self._phone_hub else []
        phone_linked = bool(
            (self._phone_hub and self._phone_hub.has_mesh_peers) or s.paired_phone_name.strip()
        )
        phone_ctx = self._phone_hub.phone_status_summary() if self._phone_hub else "Phone not linked."
        cross_device_ctx: list[dict[str, Any]] | None = None
        if len(turn_history) <= 1 and s.conversation_continuity_enabled and self._phone_hub:
            cross_device_ctx = self._phone_hub.get_recent_cross_device_context(max_age_sec=1800.0)
        system_prompt = build_system_prompt(
            s,
            self._telemetry_provider(),
            phone_ctx,
            memories,
            protocols,
            phone_linked=phone_linked,
            mesh_devices=mesh_devices,
            cross_device_history=cross_device_ctx,
            active_drawing_context=active_draw_ctx,
        )
        all_specs = self._registry.specs()
        tool_specs = filter_active_tool_specs(
            all_specs,
            s,
            phone_linked=phone_linked,
            has_recent_archived_drawing=has_recent_arch_draw,
        )

        final_reply = ""
        speech_session: SpeechStreamSession | None = None
        # Lock turn_lang across tool steps so English tool outputs never flip a German turn
        if lang_mode == "GERMAN_ONLY":
            turn_lang: str | None = "de"
        elif lang_mode == "ENGLISH_ONLY":
            turn_lang = "en"
        elif audio_wav is None and user_text.strip():
            turn_lang = detect_spoken_language(user_text, lang_mode)
        else:
            turn_lang = None
        detected_lang = turn_lang or "en"

        executed_traces: list[str] = []
        max_steps = max(2, min(50, int(getattr(s, "max_agent_steps", 14) or 14)))
        parked_confirm_reply: str | None = None
        appended_assistant_reply = False
        try:
            for step in range(max_steps):
                if self._capture_cancel.is_set():
                    break
                streamed_any_sentence = False
                tag_filter = LanguageTagStreamFilter()
                chunker = SentenceChunker()

                def _on_delta(delta: str) -> None:
                    nonlocal speech_session, streamed_any_sentence, detected_lang, turn_lang
                    clean_delta = tag_filter.push(delta)
                    if tag_filter.detected_lang and lang_mode == "BILINGUAL_EN_DE":
                        turn_lang = tag_filter.detected_lang
                        detected_lang = turn_lang
                    if not speak or not clean_delta:
                        return
                    for sent in chunker.push(clean_delta):
                        if not streamed_any_sentence:
                            if turn_lang is not None:
                                detected_lang = turn_lang
                            else:
                                detected_lang = detect_spoken_language(sent, lang_mode)
                                turn_lang = detected_lang
                            speech_session = SpeechStreamSession(
                                tts_client=self._tts_client,
                                api_key=s.gemini_api_key if s.neural_jarvis_voice else "",
                                voice_name=s.resolve_voice_for_language(detected_lang),
                                language=detected_lang,
                                dsp_enabled=s.intercom_dsp_enabled,
                                on_rms=lambda lvl: self._emit_rms_threadsafe(loop, lvl),
                            )
                            self._active_speech = speech_session
                            speech_session.start()
                            streamed_any_sentence = True
                            loop.create_task(self._set_state("SPEAKING", sent))
                        if speech_session is not None:
                            speech_session.enqueue_nowait(sent)

                try:
                    resp = await llm_client.complete_streaming(system_prompt, turn_history, tool_specs, _on_delta)
                except Exception:
                    if step == 0 and not appended_assistant_reply and not is_remote_directive:
                        if self._history and self._history[-1] is user_msg:
                            self._history.pop()
                    raise

                rem_tag = tag_filter.flush()
                if tag_filter.detected_lang and lang_mode == "BILINGUAL_EN_DE":
                    turn_lang = tag_filter.detected_lang
                    detected_lang = turn_lang
                if rem_tag and speak and not resp.tool_calls:
                    for sent in chunker.push(rem_tag):
                        if not streamed_any_sentence:
                            detected_lang = turn_lang or detect_spoken_language(sent, lang_mode)
                            turn_lang = detected_lang
                            speech_session = SpeechStreamSession(
                                tts_client=self._tts_client,
                                api_key=s.gemini_api_key if s.neural_jarvis_voice else "",
                                voice_name=s.resolve_voice_for_language(detected_lang),
                                language=detected_lang,
                                dsp_enabled=s.intercom_dsp_enabled,
                                on_rms=lambda lvl: self._emit_rms_threadsafe(loop, lvl),
                            )
                            self._active_speech = speech_session
                            speech_session.start()
                            streamed_any_sentence = True
                            await self._set_state("SPEAKING", sent)
                        if speech_session is not None:
                            speech_session.enqueue_nowait(sent)

                tag_lang, clean_resp_text = strip_language_tag(resp.text)
                if tag_lang and lang_mode == "BILINGUAL_EN_DE":
                    turn_lang = tag_lang
                    detected_lang = tag_lang
                elif clean_resp_text and turn_lang is None:
                    turn_lang = detect_spoken_language(clean_resp_text, lang_mode)
                    detected_lang = turn_lang

                # Strip raw audio_wav from history once processed without English-biased language amnesia
                if user_msg.audio_wav is not None:
                    user_msg.audio_wav = None
                    user_msg.content = (
                        "[User spoke a voice command — reply strictly in the EXACT same language they spoke, "
                        "ignoring English tool outputs]"
                    )

                turn_history.append(
                    LlmMessage(
                        role="assistant",
                        content=clean_resp_text,
                        tool_calls=resp.tool_calls,
                        raw_gemini_parts=resp.raw_gemini_parts,
                    )
                )
                appended_assistant_reply = True

                if not resp.tool_calls:
                    final_reply = clean_resp_text.strip()
                    tail = chunker.flush()
                    if speak and tail:
                        if speech_session is None:
                            detected_lang = turn_lang or detect_spoken_language(final_reply or tail, lang_mode)
                            turn_lang = detected_lang
                            speech_session = SpeechStreamSession(
                                tts_client=self._tts_client,
                                api_key=s.gemini_api_key if s.neural_jarvis_voice else "",
                                voice_name=s.resolve_voice_for_language(detected_lang),
                                language=detected_lang,
                                dsp_enabled=s.intercom_dsp_enabled,
                                on_rms=lambda lvl: self._emit_rms_threadsafe(loop, lvl),
                            )
                            self._active_speech = speech_session
                            speech_session.start()
                        await self._set_state("SPEAKING", final_reply)
                        await speech_session.enqueue(tail)
                    break

                # Execute requested tools sequentially
                for tc in resp.tool_calls:
                    if self._capture_cancel.is_set():
                        break
                    if is_remote_directive and self._phone_hub is not None and request_id:
                        arg_preview = ""
                        if isinstance(tc.arguments, dict) and tc.arguments:
                            for k in ("target", "url", "app_name", "command", "query", "window_title", "tool_name", "value"):
                                if tc.arguments.get(k):
                                    arg_preview = str(tc.arguments[k])[:60]
                                    break
                        detail = f"{tc.name}: {arg_preview}" if arg_preview else f"Running {tc.name}"
                        try:
                            await self._phone_hub.send_relay_progress(
                                to_device_id=origin_device_id or "*",
                                request_id=request_id,
                                step=step + 1,
                                max_steps=max_steps,
                                tool=tc.name,
                                detail=detail,
                            )
                        except Exception:
                            pass
                    result = await self._execute_single_tool(
                        tool_name=tc.name,
                        arguments=tc.arguments,
                        tool_ctx=tool_ctx,
                        speak=speak,
                        language=turn_lang or detected_lang,
                    )
                    executed_traces.append(f"{tc.name}: {str(result.output or '')[:90]}")
                    turn_history.append(
                        LlmMessage(
                            role="tool",
                            tool_name=tc.name,
                            tool_call_id=tc.id,
                            content=result.output,
                        )
                    )
                    if live_caller and isinstance(result.data, dict) and result.data.get("confirmation_required"):
                        parked_confirm_reply = result.output
                        break

                if parked_confirm_reply is not None:
                    final_reply = parked_confirm_reply
                    break

            if not final_reply and executed_traces:
                final_reply = "Completed steps on PC: " + "; ".join(executed_traces[-3:])

            if is_remote_directive:
                self._remote_sessions[origin_key] = (
                    time.monotonic(),
                    _trim_history_cleanly(turn_history, max_len=_REMOTE_SESSION_MAX_MSGS),
                )

            if speech_session is not None:
                await speech_session.finish()
                self._active_speech = None
                if play_done_cue:
                    self._sound_fx.play(StarkCue.DONE)

            if final_reply and s.conversation_continuity_enabled and self._phone_hub:
                try:
                    await self._phone_hub.publish_conversation_turns(
                        [
                            {"role": "user", "text": user_text or "[Voice request]"},
                            {"role": "assistant", "text": final_reply},
                        ],
                        broadcast=True,
                    )
                except Exception as exc:
                    log.debug("Could not publish conversation continuity tail: %s", exc)

            if final_reply:
                self.last_assistant_reply = final_reply
            await self._emit_ui({"type": "transcript", "user": user_text, "assistant": final_reply})
            return final_reply
        finally:
            if self._active_speech is not None:
                self._active_speech.stop()
                self._active_speech = None

    async def _request_confirmation(
        self,
        tool_name: str,
        summary: str,
        arguments: dict[str, Any],
        speak: bool,
        language: str,
        origin_device_id: str | None = None,
    ) -> bool:
        loop = asyncio.get_running_loop()
        fut: asyncio.Future[bool] = loop.create_future()
        cid = f"cnf_{uuid.uuid4().hex[:8]}"
        self._pending_confirm = PendingConfirmation(
            confirm_id=cid, tool_name=tool_name, summary=summary, arguments=arguments, future=fut
        )

        self._sound_fx.play(StarkCue.AUTH_ALERT)
        await self._set_state("AWAITING_AUTH", summary, overlay_visible=True)

        # Cross-Device Remote Confirmation Passthrough: if triggered from a linked device,
        # route confirmation prompt strictly to origin_device_id so user can approve from either device!
        if (self._from_phone_relay or origin_device_id) and self._phone_hub is not None and self._phone_hub.is_phone_connected:
            try:
                await self._phone_hub.send_confirm_prompt(
                    cid,
                    tool_name,
                    summary,
                    to_device_id=(origin_device_id or "*"),
                )
            except Exception as exc:
                log.warning("Could not forward confirm_prompt to peer: %s", exc)

        # Speak confirmation prompt via Gemini Neural TTS (matching Android v2.1.0!)
        s = self._settings_store.current
        if speak and s.tts_enabled:
            prompt_text = (
                f"Bestätigung erforderlich: {summary}. Soll ich fortfahren?"
                if language == "de"
                else f"Authorization required: {summary}. Shall I proceed?"
            )
            sp = SpeechStreamSession(
                tts_client=self._tts_client,
                api_key=s.gemini_api_key if s.neural_jarvis_voice else "",
                voice_name=s.resolve_voice_for_language(language),
                language=language,
                dsp_enabled=s.intercom_dsp_enabled,
                on_rms=lambda lvl: self._emit_rms_threadsafe(loop, lvl),
            )
            self._active_speech = sp
            await sp.enqueue(prompt_text)
            await sp.finish()
            self._active_speech = None

        # Simultaneously listen for a spoken "yes / no" reply while waiting on UI button click
        voice_cancel = threading.Event()

        async def _voice_listen() -> None:
            if not s.gemini_api_key.strip():
                return
            wav = await asyncio.to_thread(
                capture_utterance_wav,
                voice_cancel,
                lambda lvl: self._emit_rms_threadsafe(loop, lvl),
                5.5,
                4.5,
                0.60,
                0.20,
            )
            if wav and not fut.done():
                verdict = await self.build_gemini_client().classify_voice_confirmation(wav)
                if not fut.done():
                    if verdict == "APPROVE":
                        fut.set_result(True)
                    elif verdict == "REJECT":
                        fut.set_result(False)

        vtask = asyncio.create_task(_voice_listen())
        try:
            return await asyncio.wait_for(fut, timeout=22.0)
        except asyncio.TimeoutError:
            return False
        finally:
            voice_cancel.set()
            if not vtask.done():
                vtask.cancel()
            self._pending_confirm = None

    async def request_remote_confirmation(self, confirm_id: str, tool_name: str, summary: str) -> bool:
        """
        Handles an inbound confirmation prompt from the linked smartphone (e.g. laptop relayed a WhatsApp/call
        directive to the phone, and the phone hit its Hard Safety Rail).
        Runs WITHOUT acquiring self._lock because the laptop turn is actively awaiting phone_run_directive.
        """
        if self._capture_cancel.is_set():
            return False
        loop = asyncio.get_running_loop()
        fut: asyncio.Future[bool] = loop.create_future()
        prev_state = self._state
        prev_caption = self._caption
        cid = confirm_id or f"rcnf_{uuid.uuid4().hex[:8]}"
        self._pending_confirm = PendingConfirmation(
            confirm_id=cid,
            tool_name=f"phone:{tool_name}",
            summary=summary,
            arguments={"device": "phone"},
            future=fut,
        )

        self._sound_fx.play(StarkCue.AUTH_ALERT)
        await self._set_state("AWAITING_AUTH", f"Phone · {summary}", overlay_visible=True)

        s = self._settings_store.current
        lang = detect_spoken_language(summary, s.language_mode)
        in_live_session = self._active_live_session is not None
        if s.tts_enabled and not in_live_session:
            prompt_text = (
                f"Bestätigung für dein Handy erforderlich: {summary}. Soll ich fortfahren?"
                if lang == "de"
                else f"Phone authorization required: {summary}. Shall I proceed?"
            )
            sp = SpeechStreamSession(
                tts_client=self._tts_client,
                api_key=s.gemini_api_key if s.neural_jarvis_voice else "",
                voice_name=s.resolve_voice_for_language(lang),
                language=lang,
                dsp_enabled=s.intercom_dsp_enabled,
                on_rms=lambda lvl: self._emit_rms_threadsafe(loop, lvl),
            )
            self._active_speech = sp
            sp.start()
            await sp.enqueue(prompt_text)
            await sp.finish()
            self._active_speech = None

        voice_cancel = threading.Event()

        async def _voice_listen() -> None:
            if in_live_session or not s.gemini_api_key.strip() or self._capture_cancel.is_set():
                return
            wav = await asyncio.to_thread(
                capture_utterance_wav,
                voice_cancel,
                lambda lvl: self._emit_rms_threadsafe(loop, lvl),
                5.5,
                4.5,
                0.60,
                0.20,
            )
            if wav and not fut.done() and not self._capture_cancel.is_set():
                verdict = await self.build_gemini_client().classify_voice_confirmation(wav)
                if not fut.done():
                    if verdict == "APPROVE":
                        fut.set_result(True)
                    elif verdict == "REJECT":
                        fut.set_result(False)

        vtask = asyncio.create_task(_voice_listen())
        try:
            return await asyncio.wait_for(fut, timeout=24.0)
        except asyncio.TimeoutError:
            return False
        finally:
            voice_cancel.set()
            if not vtask.done():
                vtask.cancel()
            self._pending_confirm = None
            if prev_state != "IDLE" and not self._capture_cancel.is_set():
                await self._set_state(prev_state, prev_caption)
            else:
                await self._set_state("IDLE", "", overlay_visible=False)

    async def _reminder_loop(self) -> None:
        """Proactive spoken reminder & Morning Briefing scheduler."""
        while True:
            try:
                await asyncio.sleep(15.0)
                if not self._settings_store.current.jarvis_enabled:
                    continue
                now_ms = int(time.time() * 1000)
                for rem in self._db.list_reminders(active_only=True):
                    if int(rem.get("dismissed_at_ms") or 0) > 0:
                        continue
                    trig = int(rem.get("trigger_at_ms") or 0)
                    if trig <= 0 or trig > now_ms:
                        continue
                    rid = int(rem["id"])
                    if rem.get("repeat_daily"):
                        self._db.update_reminder_trigger(rid, trig + 86_400_000)
                    else:
                        self._db.deactivate_reminder(rid)
                    if self._phone_hub:
                        await self._phone_hub.push_sync_snapshot()

                    title = str(rem.get("title") or "Reminder")
                    msg = str(rem.get("message") or title)
                    if rem.get("is_briefing"):
                        await self.run_text_directive(
                            f"Deliver a concise spoken briefing for '{title}': {msg}",
                            speak=True,
                            show_overlay=True,
                        )
                    else:
                        await self._speak_proactive(f"Reminder, {self._settings_store.current.user_title}: {msg}")
            except asyncio.CancelledError:
                break
            except Exception as exc:
                log.warning("Reminder scheduler error: %s", exc)

    async def speak_announcement(self, message: str, caption: str | None = None) -> None:
        """Speaks an Intercom or Mesh announcement aloud using Gemini 3.8 Neural TTS if enabled."""
        clean = (message or "").strip()
        if not clean:
            return
        s = self._settings_store.current
        loop = asyncio.get_running_loop()
        self._sound_fx.play(StarkCue.WAKE)
        await self._set_state("SPEAKING", caption or clean, overlay_visible=True)
        try:
            if s.tts_enabled and s.gemini_api_key.strip():
                lang = detect_spoken_language(clean, s.language_mode)
                sp = SpeechStreamSession(
                    tts_client=self._tts_client,
                    api_key=s.gemini_api_key if s.neural_jarvis_voice else "",
                    voice_name=s.resolve_voice_for_language(lang),
                    language=lang,
                    dsp_enabled=s.intercom_dsp_enabled,
                    on_rms=lambda lvl: self._emit_rms_threadsafe(loop, lvl),
                )
                self._active_speech = sp
                sp.start()
                await sp.enqueue(clean)
                await sp.finish()
                self._active_speech = None
        finally:
            await self._set_state("IDLE", "", overlay_visible=False)

    async def _speak_proactive(self, text: str) -> None:
        s = self._settings_store.current
        loop = asyncio.get_running_loop()
        self._sound_fx.play(StarkCue.WAKE)
        await self._set_state("SPEAKING", text, overlay_visible=True)
        try:
            if s.tts_enabled:
                lang = detect_spoken_language(text, s.language_mode)
                sp = SpeechStreamSession(
                    tts_client=self._tts_client,
                    api_key=s.gemini_api_key if s.neural_jarvis_voice else "",
                    voice_name=s.resolve_voice_for_language(lang),
                    language=lang,
                    dsp_enabled=s.intercom_dsp_enabled,
                    on_rms=lambda lvl: self._emit_rms_threadsafe(loop, lvl),
                )
                await sp.enqueue(text)
                await sp.finish()
        finally:
            await self._set_state("IDLE", "", overlay_visible=False)
