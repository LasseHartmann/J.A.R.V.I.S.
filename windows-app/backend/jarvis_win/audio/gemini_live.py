"""
Gemini 4 Live (~0.39s Bidirectional Speech-to-Speech WebSocket Client) for J.A.R.V.I.S. Windows:
  - Connects on demand to BidiGenerateContent WebSocket (0 idle quota when standing by)
  - Automatic model fallback cascade with cached working model
  - Streams 16 kHz PCM16 mono mic chunks while buffering RAM WAV for zero-repeat Tier 1B fallback
  - Plays 24 kHz PCM16 responses through stateful StarkVoiceDsp + sounddevice WASAPI with RMS orb sync
  - Supports instant barge-in (serverContent.interrupted), live transcriptions, and tool calling
    (including deep_think_specialist -> gemini-4-neon with full Hard Safety Rails)
"""

from __future__ import annotations

import asyncio
import base64
import json
import logging
import queue
import re
import threading
import time
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

import numpy as np

from ..agent.gemini_client import _to_gemini_schema
from ..agent.token_usage import emit_token_usage, extract_gemini_usage
from ..tools.base import ToolSpec
from .capture import BLOCK_SAMPLES, SAMPLE_RATE_HZ, pcm16_to_wav_bytes
from .tts_dsp import VOICE_NAME_MAP, DecodedPcm, StarkVoiceDsp, decode_wav_bytes

try:
    import sounddevice as sd
except Exception:  # pragma: no cover
    sd = None  # type: ignore[assignment]

log = logging.getLogger("jarvis.live")

GEMINI_LIVE_WS_URL = (
    "wss://generativelanguage.googleapis.com/ws/"
    "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
)

DEFAULT_LIVE_MODELS: tuple[str, ...] = (
    "gemini-4-live",
    "gemini-3.8-live",
    "gemini-2.5-flash-native-audio-preview-12-2025",
    "gemini-2.5-flash-native-audio-preview-09-2025",
)

# Curated core + desktop screen pilot (mouse/drag/touch/window movement) + over-screen visual overlays + universal mesh RPC + Tier 2 deep_think_specialist + Google Workspace, Snap & File & Spotify tools (<= 57 tools; Google/Spotify filtered out automatically when disconnected)
MAX_LIVE_TOOLS = 57

CURATED_LIVE_TOOL_NAMES: tuple[str, ...] = (
    "end_conversation",
    "deep_think_specialist",
    "project_on_screen",
    "draw_on_screen",
    "add_text_box",
    "modify_drawing",
    "dismiss_visual_overlay",
    "capture_image_window",
    "edit_image_window",
    "control_image_window",
    "open_web_app_window",
    "control_web_app_window",
    "take_note",
    "manage_notes",
    "pc_locate_and_click",
    "pc_locate_and_drag",
    "pc_touch_gesture",
    "pc_mouse_click",
    "pc_mouse_move",
    "pc_mouse_drag",
    "pc_type_text",
    "pc_press_hotkey",
    "pc_scroll",
    "pc_read_ui_tree",
    "pc_click_element",
    "pc_analyze_screen_vision",
    "pc_launch_app",
    "pc_open_url",
    "pc_window_control",
    "pc_media_control",
    "pc_set_volume",
    "pc_get_telemetry",
    "pc_look_with_camera",
    "pc_run_powershell",
    "live_web_answer",
    "get_weather",
    "get_public_transit",
    "smart_home_control",
    "remember_fact",
    "schedule_reminder",
    "mesh_list_devices",
    "mesh_device_action",
    "mesh_remote_tool",
    "mesh_list_remote_tools",
    "mesh_remote_session",
    "google_docs",
    "google_drive",
    "google_gmail",
    "google_calendar",
    "google_sheets",
    "google_slides",
    "google_tasks",
    "google_contacts",
    "google_keep",
    "snap_and_file",
    "spotify_control",
    "spotify_library",
)

_TAG_LINE_RE = re.compile(r"(?im)^.*(?:\[DE\]|\[EN\]|CRITICAL LANGUAGE TAG).*$\n?")


def sanitize_prompt_for_live_audio(system_prompt: str) -> str:
    """Strips any [DE]/[EN] text-tag instructions so Live Speech-to-Speech never speaks literal tags aloud."""
    cleaned = _TAG_LINE_RE.sub("", system_prompt or "")
    return cleaned.strip()


def select_live_tools(
    all_specs: list[ToolSpec],
    max_tools: int = MAX_LIVE_TOOLS,
) -> list[ToolSpec]:
    """Curates up to `max_tools` (<=MAX_LIVE_TOOLS) priority tools for Gemini Live, preserving screen pilot & deep_think_specialist."""
    limit = max(1, min(MAX_LIVE_TOOLS, int(max_tools)))
    by_name = {sp.name: sp for sp in all_specs}
    chosen: list[ToolSpec] = []
    seen: set[str] = set()

    for name in CURATED_LIVE_TOOL_NAMES:
        sp = by_name.get(name)
        if sp is not None and name not in seen:
            chosen.append(sp)
            seen.add(name)
            if len(chosen) >= limit:
                return chosen

    for sp in all_specs:
        if sp.name not in seen and not sp.name.startswith("phone_"):
            chosen.append(sp)
            seen.add(sp.name)
            if len(chosen) >= limit:
                break
    return chosen


@dataclass
class LiveToolCallItem:
    id: str
    name: str
    arguments: dict[str, Any]


@dataclass
class LiveServerEvent:
    setup_complete: bool = False
    voice_activity_start: bool = False
    audio_chunks: list[DecodedPcm] = field(default_factory=list)
    output_text: str = ""
    input_transcription: str = ""
    output_transcription: str = ""
    interrupted: bool = False
    turn_complete: bool = False
    tool_calls: list[LiveToolCallItem] = field(default_factory=list)
    tool_call_cancellation_ids: list[str] = field(default_factory=list)
    usage_metadata: dict[str, Any] | None = None
    error: str = ""


@dataclass
class LiveTurnResult:
    ok: bool
    emitted_audio: bool = False
    fallback_wav: bytes | None = None
    user_transcript: str = ""
    assistant_transcript: str = ""
    model_used: str = ""
    error: str = ""
    no_speech: bool = False


class LivePcmPlayer:
    """
    Low-latency threaded WASAPI PCM16 output player with stateful StarkVoiceDsp(24000),
    live RMS reporting for the 3D orb, and instant barge-in interrupt().
    """

    def __init__(
        self,
        dsp_enabled: bool = True,
        on_rms: Callable[[float], None] | None = None,
        sample_rate_hz: int = 24_000,
    ) -> None:
        self._dsp_enabled = dsp_enabled
        self._on_rms = on_rms
        self._default_rate = max(8_000, int(sample_rate_hz))
        self._pcm_q: queue.Queue[tuple[int, DecodedPcm | None]] = queue.Queue(maxsize=96)
        self._stop_evt = threading.Event()
        self._drain_done = threading.Event()
        self._drain_done.set()
        self._gen_lock = threading.Lock()
        self._generation = 0
        self._thread: threading.Thread | None = None
        self._started = False

    def start(self) -> None:
        if self._started:
            return
        self._started = True
        self._thread = threading.Thread(target=self._worker, daemon=True, name="jarvis-live-play")
        self._thread.start()

    def enqueue(self, pcm: DecodedPcm) -> None:
        if self._stop_evt.is_set() or pcm.samples.size == 0:
            return
        if not self._started:
            self.start()
        with self._gen_lock:
            gen = self._generation
        self._drain_done.clear()
        try:
            self._pcm_q.put((gen, pcm), timeout=2.0)
        except queue.Full:
            pass

    def interrupt(self) -> None:
        """Instant barge-in: drops all queued audio immediately while keeping the output stream warm."""
        with self._gen_lock:
            self._generation += 1
        try:
            while True:
                self._pcm_q.get_nowait()
        except queue.Empty:
            pass
        self._drain_done.set()
        if self._on_rms is not None:
            self._on_rms(0.0)

    async def wait_drained(self, timeout_sec: float = 20.0) -> None:
        if not self._started:
            return
        await asyncio.to_thread(self._drain_done.wait, timeout_sec)

    def stop(self) -> None:
        self._stop_evt.set()
        self.interrupt()
        try:
            self._pcm_q.put_nowait((self._generation, None))
        except queue.Full:
            pass
        if self._thread is not None and self._thread.is_alive():
            self._thread.join(timeout=2.0)

    def _worker(self) -> None:
        stream = None
        current_rate = 0
        dsp: StarkVoiceDsp | None = None
        try:
            while not self._stop_evt.is_set():
                try:
                    gen, item = self._pcm_q.get(timeout=0.08)
                except queue.Empty:
                    if self._pcm_q.empty():
                        self._drain_done.set()
                    continue
                if item is None:
                    break
                with self._gen_lock:
                    if gen != self._generation:
                        continue
                if sd is None:
                    if self._pcm_q.empty():
                        self._drain_done.set()
                    continue
                if stream is None or item.sample_rate_hz != current_rate:
                    if stream is not None:
                        stream.stop()
                        stream.close()
                    current_rate = item.sample_rate_hz
                    dsp = StarkVoiceDsp(current_rate) if self._dsp_enabled else None
                    stream = sd.OutputStream(samplerate=current_rate, channels=1, dtype="int16")
                    stream.start()

                pcm = dsp.process_chunk(item.samples) if dsp is not None else item.samples
                step = max(256, current_rate // 25)  # ~40 ms slices for smooth RMS & instant barge-in
                for i in range(0, pcm.size, step):
                    if self._stop_evt.is_set():
                        break
                    with self._gen_lock:
                        if gen != self._generation:
                            break
                    part = pcm[i : i + step]
                    if self._on_rms is not None:
                        rms = float(np.sqrt(np.mean(part.astype(np.float64) ** 2)))
                        self._on_rms(min(1.0, rms / 9000.0))
                    stream.write(part.reshape(-1, 1))
                if self._pcm_q.empty():
                    self._drain_done.set()
                    if self._on_rms is not None:
                        self._on_rms(0.0)
        except Exception as exc:
            log.warning("Gemini Live audio playback error: %s", exc)
        finally:
            self._drain_done.set()
            if stream is not None:
                try:
                    stream.stop()
                    stream.close()
                except Exception:
                    pass
            if self._on_rms is not None:
                self._on_rms(0.0)


class GeminiLiveSession:
    """Active bidirectional Gemini Live WebSocket session supporting multi-turn speech & tool loops."""

    def __init__(
        self,
        ws: Any,
        model: str,
        dsp_enabled: bool = True,
        on_rms: Callable[[float], None] | None = None,
    ) -> None:
        self._ws = ws
        self.model = model
        self._player = LivePcmPlayer(dsp_enabled=dsp_enabled, on_rms=on_rms, sample_rate_hz=24_000)
        self._cancel_evt = threading.Event()
        self._closed = False
        self._send_lock = asyncio.Lock()
        self._reported_prompt_tokens = 0
        self._reported_cached_tokens = 0
        self._reported_output_tokens = 0
        self._reported_thought_tokens = 0

    def cancel(self) -> None:
        self._cancel_evt.set()
        self._player.stop()

    async def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        self._cancel_evt.set()
        self._player.stop()
        try:
            await self._ws.close()
        except Exception:
            pass

    async def _send_json(self, payload: dict[str, Any]) -> None:
        async with self._send_lock:
            await self._ws.send(json.dumps(payload, ensure_ascii=False))

    async def run_turn(
        self,
        on_tool_call: Callable[[LiveToolCallItem], Awaitable[str]],
        on_state: Callable[[str, str], Awaitable[None]] | None = None,
        on_rms: Callable[[float], None] | None = None,
        max_duration_sec: float = 18.0,
        no_speech_timeout_sec: float = 8.0,
        trailing_silence_sec: float = 1.55,
        min_speech_sec: float = 0.28,
        mic_chunks_override: list[np.ndarray] | None = None,
    ) -> LiveTurnResult:
        """
        Streams one spoken turn (16 kHz PCM16 -> Live WebSocket -> 24 kHz StarkVoiceDsp playback + tools).
        Simultaneously buffers spoken PCM16 in RAM so if Live fails before emitting audio,
        `fallback_wav` can be passed straight to Tier 1B with zero repetition.
        """
        self._cancel_evt.clear()
        loop = asyncio.get_running_loop()
        emitted_audio = False
        executed_any_tool = False
        ws_failed = False
        ws_error = ""
        turn_done_evt = asyncio.Event()
        stream_ended_evt = asyncio.Event()
        stop_mic_evt = threading.Event()
        user_parts: list[str] = []
        assistant_parts: list[str] = []
        turn_prompt_delta = 0
        turn_cached_delta = 0
        turn_output_delta = 0
        turn_thought_delta = 0

        buffered_chunks: list[np.ndarray] = []
        speech_started = False
        mic_frame_q: asyncio.Queue[bytes | None] = asyncio.Queue(maxsize=160)

        def _capture_worker() -> None:
            nonlocal speech_started
            if mic_chunks_override is not None:
                speech_started = bool(mic_chunks_override)
                for arr in mic_chunks_override:
                    if self._cancel_evt.is_set() or stop_mic_evt.is_set():
                        break
                    pcm = np.asarray(arr, dtype=np.int16)
                    buffered_chunks.append(pcm)
                    try:
                        loop.call_soon_threadsafe(mic_frame_q.put_nowait, pcm.tobytes())
                    except Exception:
                        pass
                try:
                    loop.call_soon_threadsafe(mic_frame_q.put_nowait, None)
                except Exception:
                    pass
                return

            if sd is None:
                try:
                    loop.call_soon_threadsafe(mic_frame_q.put_nowait, None)
                except Exception:
                    pass
                return

            pre_roll: list[np.ndarray] = []
            max_pre_roll = 8
            speech_start_t = 0.0
            last_voice_t = 0.0
            start_t = time.monotonic()
            noise_floor = 220.0
            calib_samples: list[float] = []

            try:
                with sd.InputStream(
                    samplerate=SAMPLE_RATE_HZ, channels=1, dtype="int16", blocksize=BLOCK_SAMPLES
                ) as stream:
                    while not self._cancel_evt.is_set() and not stop_mic_evt.is_set():
                        now = time.monotonic()
                        elapsed = now - start_t
                        if elapsed >= max_duration_sec:
                            break
                        data, _ = stream.read(BLOCK_SAMPLES)
                        pcm = data[:, 0].copy()
                        rms = float(np.sqrt(np.mean(pcm.astype(np.float64) ** 2)))
                        if on_rms is not None and not emitted_audio:
                            on_rms(min(1.0, rms / 5500.0))

                        # Stream every 16 kHz PCM16 frame immediately so Gemini Live's neural VAD hears
                        # even soft voices at 0ms while local VAD buffers fallback WAV & accelerates turn-end.
                        if not ws_failed:
                            try:
                                loop.call_soon_threadsafe(mic_frame_q.put_nowait, pcm.tobytes())
                            except Exception:
                                pass

                        if not speech_started and len(calib_samples) < 5:
                            calib_samples.append(rms)
                            noise_floor = min(750.0, max(140.0, float(np.median(calib_samples)) * 1.15))

                        speech_thresh = max(260.0, min(1700.0, noise_floor * 2.10))
                        cont_thresh = max(190.0, min(1300.0, noise_floor * 1.60))

                        if not speech_started:
                            pre_roll.append(pcm)
                            if len(pre_roll) > max_pre_roll:
                                pre_roll.pop(0)
                            if rms >= speech_thresh:
                                speech_started = True
                                speech_start_t = now
                                last_voice_t = now
                                buffered_chunks.extend(pre_roll)
                                pre_roll.clear()
                            else:
                                noise_floor = noise_floor * 0.94 + rms * 0.06
                                if elapsed >= no_speech_timeout_sec:
                                    break
                        else:
                            buffered_chunks.append(pcm)
                            if rms >= cont_thresh:
                                last_voice_t = now
                            elif (now - speech_start_t) >= min_speech_sec and (
                                now - last_voice_t
                            ) >= trailing_silence_sec:
                                break
            except Exception as exc:
                log.warning("Gemini Live mic capture error: %s", exc)
            finally:
                if on_rms is not None and not emitted_audio:
                    on_rms(0.0)
                try:
                    loop.call_soon_threadsafe(mic_frame_q.put_nowait, None)
                except Exception:
                    pass

        async def _sender_loop() -> None:
            nonlocal ws_failed, ws_error
            sent_any = False
            try:
                while not self._cancel_evt.is_set():
                    chunk = await mic_frame_q.get()
                    if chunk is None:
                        break
                    if ws_failed or stop_mic_evt.is_set():
                        continue
                    await self._send_json(GeminiLiveClient.build_realtime_audio_chunk(chunk, SAMPLE_RATE_HZ))
                    sent_any = True
                if sent_any and speech_started and not ws_failed and not self._cancel_evt.is_set():
                    await self._send_json(GeminiLiveClient.build_audio_stream_end())
                    stream_ended_evt.set()
                    if not emitted_audio and on_state is not None:
                        await on_state("THINKING", "Processing...")
                elif not sent_any or (not speech_started and not emitted_audio):
                    turn_done_evt.set()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                ws_failed = True
                ws_error = str(exc)

        async def _receiver_loop() -> None:
            nonlocal emitted_audio, speech_started, ws_failed, ws_error, executed_any_tool
            nonlocal turn_prompt_delta, turn_cached_delta, turn_output_delta, turn_thought_delta
            pending_post_tool_audio = False
            try:
                while not self._cancel_evt.is_set() and not turn_done_evt.is_set():
                    wait_sec = 8.0 if (stream_ended_evt.is_set() and not emitted_audio and not pending_post_tool_audio) else 18.0
                    try:
                        raw = await asyncio.wait_for(self._ws.recv(), timeout=wait_sec)
                    except asyncio.TimeoutError:
                        if not speech_started:
                            turn_done_evt.set()
                            break
                        if not emitted_audio:
                            ws_failed = True
                            ws_error = "Gemini Live response timeout."
                        turn_done_evt.set()
                        break

                    ev = GeminiLiveClient.parse_server_message(raw)
                    if ev.usage_metadata is not None:
                        u = extract_gemini_usage({"usageMetadata": ev.usage_metadata})
                        if u is not None:
                            p_tok, c_tok, o_tok, th_tok = u
                            if (
                                p_tok >= self._reported_prompt_tokens
                                and c_tok >= self._reported_cached_tokens
                                and o_tok >= self._reported_output_tokens
                                and th_tok >= self._reported_thought_tokens
                            ):
                                turn_prompt_delta += p_tok - self._reported_prompt_tokens
                                turn_cached_delta += c_tok - self._reported_cached_tokens
                                turn_output_delta += o_tok - self._reported_output_tokens
                                turn_thought_delta += th_tok - self._reported_thought_tokens
                            else:
                                turn_prompt_delta += p_tok
                                turn_cached_delta += c_tok
                                turn_output_delta += o_tok
                                turn_thought_delta += th_tok
                            self._reported_prompt_tokens = p_tok
                            self._reported_cached_tokens = c_tok
                            self._reported_output_tokens = o_tok
                            self._reported_thought_tokens = th_tok

                    if ev.error:
                        ws_failed = True
                        ws_error = ev.error
                        turn_done_evt.set()
                        break

                    if ev.voice_activity_start:
                        speech_started = True

                    if ev.input_transcription:
                        speech_started = True
                        user_parts.append(ev.input_transcription)

                    if ev.interrupted:
                        self._player.interrupt()

                    if ev.tool_calls:
                        stop_mic_evt.set()
                        executed_any_tool = True
                        pending_post_tool_audio = True
                        responses: list[dict[str, Any]] = []
                        for fc in ev.tool_calls:
                            if self._cancel_evt.is_set():
                                break
                            output = await on_tool_call(fc)
                            responses.append({"id": fc.id, "name": fc.name, "response": {"result": output}})
                        if responses and not self._cancel_evt.is_set():
                            await self._send_json(GeminiLiveClient.build_tool_response(responses))
                        continue

                    if ev.output_transcription:
                        assistant_parts.append(ev.output_transcription)
                        if on_state is not None:
                            await on_state("SPEAKING", "".join(assistant_parts).strip())
                    elif ev.output_text:
                        assistant_parts.append(ev.output_text)

                    if ev.audio_chunks:
                        stop_mic_evt.set()
                        pending_post_tool_audio = False
                        if not emitted_audio:
                            emitted_audio = True
                            self._player.start()
                            if on_state is not None:
                                caption = "".join(assistant_parts).strip() or "Speaking..."
                                await on_state("SPEAKING", caption)
                        for pcm in ev.audio_chunks:
                            self._player.enqueue(pcm)

                    if ev.turn_complete:
                        # Gemini 4 Live emits an in-flight turnComplete right after toolCall before
                        # generating the post-tool spoken response; skip that stale frame once.
                        if pending_post_tool_audio:
                            pending_post_tool_audio = False
                            continue
                        turn_done_evt.set()
                        break
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                ws_failed = True
                ws_error = str(exc)
                turn_done_evt.set()

        cap_task = asyncio.create_task(asyncio.to_thread(_capture_worker))
        send_task = asyncio.create_task(_sender_loop())
        recv_task = asyncio.create_task(_receiver_loop())

        try:
            # Wait until receiver finishes the turn OR cancel triggers
            await turn_done_evt.wait()
            # If Live failed before speaking, wait for mic capture to finish recording the complete utterance for Tier 1B!
            if ws_failed and not emitted_audio and not self._cancel_evt.is_set():
                await cap_task
            else:
                stop_mic_evt.set()
                await cap_task

            if not send_task.done():
                send_task.cancel()
                try:
                    await send_task
                except asyncio.CancelledError:
                    pass
            if not recv_task.done():
                recv_task.cancel()
                try:
                    await recv_task
                except asyncio.CancelledError:
                    pass

            if emitted_audio and not self._cancel_evt.is_set():
                await self._player.wait_drained(timeout_sec=20.0)
        finally:
            stop_mic_evt.set()
            for t in (send_task, recv_task):
                if not t.done():
                    t.cancel()
            await asyncio.gather(cap_task, send_task, recv_task, return_exceptions=True)
            if (turn_prompt_delta + turn_cached_delta + turn_output_delta + turn_thought_delta) > 0:
                emit_token_usage(
                    self.model,
                    prompt_tokens=turn_prompt_delta,
                    output_tokens=turn_output_delta,
                    thought_tokens=turn_thought_delta,
                    cached_tokens=turn_cached_delta,
                )

        fallback_wav: bytes | None = None
        if not emitted_audio and buffered_chunks:
            full_pcm = np.concatenate(buffered_chunks)
            if full_pcm.size >= int(SAMPLE_RATE_HZ * 0.20):
                fallback_wav = pcm16_to_wav_bytes(full_pcm, SAMPLE_RATE_HZ)

        user_txt = "".join(user_parts).strip()
        asst_txt = "".join(assistant_parts).strip()

        if self._cancel_evt.is_set():
            return LiveTurnResult(ok=True, emitted_audio=emitted_audio, model_used=self.model)
        if not speech_started and not emitted_audio and not user_txt:
            return LiveTurnResult(ok=True, no_speech=True, model_used=self.model)
        if not is_live_turn_handled(
            emitted_audio=emitted_audio,
            executed_any_tool=executed_any_tool,
            assistant_transcript=asst_txt,
        ):
            reason = ws_error or "Gemini Live ended turn without audio or tool call."
            log.warning(
                "Gemini Live turn produced no audio/tool/text (%s, user_transcript=%dch) — triggering Tier 1B fallback",
                reason,
                len(user_txt),
            )
            return LiveTurnResult(
                ok=False,
                emitted_audio=False,
                fallback_wav=fallback_wav,
                user_transcript=user_txt,
                assistant_transcript=asst_txt,
                model_used=self.model,
                error=reason,
            )
        return LiveTurnResult(
            ok=True,
            emitted_audio=emitted_audio,
            fallback_wav=fallback_wav,
            user_transcript=user_txt,
            assistant_transcript=asst_txt,
            model_used=self.model,
        )


def is_live_turn_handled(
    *,
    emitted_audio: bool,
    executed_any_tool: bool,
    assistant_transcript: str,
) -> bool:
    """
    Returns True only when Gemini Live produced meaningful assistant output
    (spoken audio, a tool execution, or a non-empty assistant transcript).
    Prevents silent empty turnComplete frames from dropping user commands.
    """
    return bool(emitted_audio or executed_any_tool or (assistant_transcript or "").strip())


class GeminiLiveClient:
    """
    Factory & model-cascade manager for Gemini 4 Live BidiGenerateContent WebSockets.
    Caches the first working model to avoid redundant handshakes across turns.
    """

    def __init__(self, ws_connector: Callable[..., Awaitable[Any]] | None = None) -> None:
        self._ws_connector = ws_connector
        self._cached_model: str | None = None
        self._cached_for_pref: str | None = None
        self.last_error: str = ""

    @property
    def cached_model(self) -> str | None:
        return self._cached_model

    def candidate_models(self, preferred_model: str | None = None) -> list[str]:
        pref = (preferred_model or "gemini-4-live").strip().removeprefix("models/") or "gemini-4-live"
        ordered: list[str] = []
        if self._cached_model and self._cached_for_pref == pref:
            ordered.append(self._cached_model)
        if pref not in ordered:
            ordered.append(pref)
        for m in DEFAULT_LIVE_MODELS:
            if m not in ordered:
                ordered.append(m)
        return ordered

    @staticmethod
    def build_endpoint_url(api_key: str) -> str:
        return f"{GEMINI_LIVE_WS_URL}?key={api_key.strip()}"

    @staticmethod
    def supports_live_language_code(model: str) -> bool:
        """
        Gemini 3.8 / 4 Live models accept speechConfig.languageCode (en-GB / de-DE), locking authentic
        British RP instead of the default American/Southern accent while keeping bilingual German fluent.
        Gemini 2.5 native-audio previews reject languageCode with WS 1007, so omit it on 2.5 fallbacks.
        """
        low = (model or "").strip().lower().removeprefix("models/")
        return low.startswith(("gemini-3.8", "gemini-4"))

    @staticmethod
    def build_setup_payload(
        model: str,
        system_prompt: str,
        voice_name: str = "Charon",
        tools: list[ToolSpec] | None = None,
        language_code: str = "en-GB",
    ) -> dict[str, Any]:
        clean_model = (model or "gemini-4-live").strip().removeprefix("models/") or "gemini-4-live"
        resolved_voice = VOICE_NAME_MAP.get((voice_name or "CHARON").upper(), voice_name or "Charon")
        clean_prompt = sanitize_prompt_for_live_audio(system_prompt)
        clean_lang = (language_code or "").strip()

        speech_cfg: dict[str, Any] = {
            "voiceConfig": {
                "prebuiltVoiceConfig": {
                    "voiceName": resolved_voice,
                }
            }
        }
        if clean_lang and GeminiLiveClient.supports_live_language_code(clean_model):
            speech_cfg["languageCode"] = clean_lang

        setup: dict[str, Any] = {
            "model": f"models/{clean_model}",
            "generationConfig": {
                "responseModalities": ["AUDIO"],
                "speechConfig": speech_cfg,
            },
            "systemInstruction": {
                "parts": [{"text": clean_prompt}],
            },
            "inputAudioTranscription": {},
            "outputAudioTranscription": {},
        }
        if tools:
            curated = select_live_tools(tools, max_tools=MAX_LIVE_TOOLS)
            setup["tools"] = [
                {
                    "functionDeclarations": [
                        {
                            "name": t.name,
                            "description": t.description,
                            "parameters": _to_gemini_schema(t.to_json_schema()),
                        }
                        for t in curated
                    ]
                }
            ]
        return {"setup": setup}

    @staticmethod
    def build_realtime_audio_chunk(pcm16_bytes: bytes, sample_rate_hz: int = SAMPLE_RATE_HZ) -> dict[str, Any]:
        return {
            "realtimeInput": {
                "audio": {
                    "mimeType": f"audio/pcm;rate={int(sample_rate_hz)}",
                    "data": base64.b64encode(pcm16_bytes).decode("ascii"),
                }
            }
        }

    @staticmethod
    def build_audio_stream_end() -> dict[str, Any]:
        return {"realtimeInput": {"audioStreamEnd": True}}

    @staticmethod
    def build_tool_response(function_responses: list[dict[str, Any]]) -> dict[str, Any]:
        normalized: list[dict[str, Any]] = []
        for fr in function_responses:
            resp_val = fr.get("response")
            if not isinstance(resp_val, dict):
                resp_val = {"result": str(resp_val or "")}
            entry: dict[str, Any] = {
                "name": str(fr.get("name") or ""),
                "response": resp_val,
            }
            if fr.get("id") is not None:
                entry["id"] = str(fr["id"])
            normalized.append(entry)
        return {"toolResponse": {"functionResponses": normalized}}

    @staticmethod
    def parse_server_message(raw: str | bytes | dict[str, Any]) -> LiveServerEvent:
        ev = LiveServerEvent()
        if isinstance(raw, bytes):
            raw = raw.decode("utf-8", errors="ignore")
        if isinstance(raw, str):
            try:
                data = json.loads(raw)
            except Exception:
                return ev
        elif isinstance(raw, dict):
            data = raw
        else:
            return ev

        if "error" in data and data["error"]:
            err_obj = data["error"]
            ev.error = str(err_obj.get("message") if isinstance(err_obj, dict) else err_obj)
            return ev

        if "setupComplete" in data:
            ev.setup_complete = True

        va = data.get("voiceActivity")
        if isinstance(va, dict) and str(va.get("type") or "").upper() == "ACTIVITY_START":
            ev.voice_activity_start = True

        sc = data.get("serverContent")
        if isinstance(sc, dict):
            if sc.get("interrupted"):
                ev.interrupted = True
            if sc.get("turnComplete"):
                ev.turn_complete = True
            in_tr = sc.get("inputTranscription")
            if isinstance(in_tr, dict) and in_tr.get("text"):
                ev.input_transcription = str(in_tr["text"])
            out_tr = sc.get("outputTranscription")
            if isinstance(out_tr, dict) and out_tr.get("text"):
                ev.output_transcription = str(out_tr["text"])

            model_turn = sc.get("modelTurn")
            if isinstance(model_turn, dict):
                text_bits: list[str] = []
                for part in model_turn.get("parts") or []:
                    if not isinstance(part, dict):
                        continue
                    inline = part.get("inlineData")
                    if isinstance(inline, dict) and inline.get("data"):
                        mime = str(inline.get("mimeType") or "audio/pcm;rate=24000")
                        try:
                            raw_bytes = base64.b64decode(str(inline["data"]))
                        except Exception:
                            raw_bytes = b""
                        if raw_bytes:
                            if "wav" in mime.lower() or raw_bytes[:4] == b"RIFF":
                                dec = decode_wav_bytes(raw_bytes)
                                if dec is not None:
                                    ev.audio_chunks.append(dec)
                            else:
                                m = re.search(r"rate=(\d+)", mime)
                                rate = int(m.group(1)) if m else 24_000
                                even = len(raw_bytes) & ~1
                                if even >= 2:
                                    pcm = np.frombuffer(raw_bytes[:even], dtype="<i2").copy()
                                    ev.audio_chunks.append(DecodedPcm(samples=pcm, sample_rate_hz=rate))
                    txt = part.get("text")
                    if txt and not part.get("thought"):
                        text_bits.append(str(txt))
                if text_bits:
                    ev.output_text = "".join(text_bits)

        tc = data.get("toolCall")
        if isinstance(tc, dict):
            for fc in tc.get("functionCalls") or []:
                if isinstance(fc, dict) and fc.get("name"):
                    ev.tool_calls.append(
                        LiveToolCallItem(
                            id=str(fc.get("id") or ""),
                            name=str(fc["name"]),
                            arguments=dict(fc.get("args") or {}),
                        )
                    )

        cancel = data.get("toolCallCancellation")
        if isinstance(cancel, dict) and isinstance(cancel.get("ids"), list):
            ev.tool_call_cancellation_ids = [str(x) for x in cancel["ids"]]

        um = data.get("usageMetadata")
        if isinstance(um, dict):
            ev.usage_metadata = um

        return ev

    async def _connect_ws(self, url: str, timeout_sec: float) -> Any:
        if self._ws_connector is not None:
            return await self._ws_connector(url, open_timeout=timeout_sec)
        import websockets

        return await websockets.connect(
            url,
            open_timeout=timeout_sec,
            close_timeout=3.0,
            max_size=16 * 1024 * 1024,
        )

    async def open_session(
        self,
        api_key: str,
        preferred_model: str,
        system_prompt: str,
        voice_name: str = "Charon",
        tools: list[ToolSpec] | None = None,
        dsp_enabled: bool = True,
        on_rms: Callable[[float], None] | None = None,
        setup_timeout_sec: float = 3.5,
        language_code: str = "en-GB",
    ) -> GeminiLiveSession | None:
        """
        Attempts to connect and complete BidiGenerateContent `setup` across the model cascade.
        Returns an active GeminiLiveSession on the first working model, or None if all fail.
        """
        clean_key = (api_key or "").strip()
        if not clean_key:
            self.last_error = "Missing Gemini API key."
            return None

        pref = (preferred_model or "gemini-4-live").strip().removeprefix("models/") or "gemini-4-live"
        url = self.build_endpoint_url(clean_key)
        self.last_error = ""

        for model in self.candidate_models(pref):
            ws = None
            try:
                ws = await asyncio.wait_for(self._connect_ws(url, setup_timeout_sec), timeout=setup_timeout_sec)
                setup_payload = self.build_setup_payload(
                    model=model,
                    system_prompt=system_prompt,
                    voice_name=voice_name,
                    tools=tools,
                    language_code=language_code,
                )
                await ws.send(json.dumps(setup_payload, ensure_ascii=False))
                raw_reply = await asyncio.wait_for(ws.recv(), timeout=setup_timeout_sec)
                ev = self.parse_server_message(raw_reply)
                if ev.setup_complete and not ev.error:
                    self._cached_model = model
                    self._cached_for_pref = pref
                    log.info("Gemini Live connected cleanly on model=%s", model)
                    return GeminiLiveSession(ws=ws, model=model, dsp_enabled=dsp_enabled, on_rms=on_rms)
                self.last_error = ev.error or f"Model {model} did not return setupComplete."
                log.warning("Gemini Live setup rejected on %s: %s", model, self.last_error)
            except asyncio.CancelledError:
                if ws is not None:
                    try:
                        await ws.close()
                    except Exception:
                        pass
                raise
            except Exception as exc:
                self.last_error = f"{model}: {exc}"
                log.warning("Gemini Live handshake failed on %s: %s", model, exc)

            if ws is not None:
                try:
                    await ws.close()
                except Exception:
                    pass

        return None
