"""
Streaming Gemini 3.8 Neural TTS + Stateful Iron Man J.A.R.V.I.S. Intercom DSP
+ SentenceChunker + low-latency sounddevice WASAPI playback with instant barge-in.
"""

from __future__ import annotations

import asyncio
import base64
import io
import json
import logging
import math
import queue
import re
import threading
import wave
from dataclasses import dataclass
from typing import AsyncIterator, Callable

import httpx
import numpy as np

from ..agent.token_usage import emit_token_usage, extract_gemini_usage

try:
    import sounddevice as sd
except Exception:  # pragma: no cover
    sd = None  # type: ignore[assignment]

log = logging.getLogger("jarvis.tts")

GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
DEFAULT_TTS_MODELS = [
    "gemini-3.8-flash-lite-tts",
    "gemini-3.8-flash-tts",
    "gemini-3.1-flash-tts-preview",
    "gemini-2.5-flash-preview-tts",
]

VOICE_NAME_MAP = {
    "CHARON": "Charon",
    "FENRIR": "Fenrir",
    "ORUS": "Orus",
    "PUCK": "Puck",
    "ALNILAM": "Alnilam",
    "ENCELADUS": "Enceladus",
}


@dataclass
class DecodedPcm:
    samples: np.ndarray  # int16 mono
    sample_rate_hz: int = 24_000


class SentenceChunker:
    """Streams LLM text deltas into natural spoken sentences for sub-second first audio."""

    _ABBREV = re.compile(r"(?:Mr|Mrs|Ms|Dr|Prof|St|vs|etc|z\.B|bzw|ca|Nr|Uhr|J\.A\.R\.V\.I\.S)\.$", re.IGNORECASE)

    def __init__(self) -> None:
        self._buf = ""

    def push(self, delta: str) -> list[str]:
        if not delta:
            return []
        self._buf += delta
        out: list[str] = []
        while True:
            cut = self._find_split(self._buf)
            if cut < 0:
                break
            chunk = self._clean_for_speech(self._buf[:cut])
            self._buf = self._buf[cut:].lstrip()
            if chunk:
                out.append(chunk)
        return out

    def flush(self) -> str | None:
        chunk = self._clean_for_speech(self._buf)
        self._buf = ""
        return chunk if chunk else None

    def _find_split(self, text: str) -> int:
        for i, ch in enumerate(text):
            if ch in ".!?\n" and i >= 12:
                next_ok = (i + 1 == len(text)) or text[i + 1].isspace()
                if next_ok:
                    candidate = text[: i + 1].strip()
                    if not self._ABBREV.search(candidate):
                        return i + 1
            if ch in ",;:" and i >= 85 and (i + 1 < len(text) and text[i + 1].isspace()):
                return i + 1
        return -1

    @staticmethod
    def _clean_for_speech(text: str) -> str:
        t = re.sub(r"[*_`#]+", "", text)
        t = re.sub(r"\s+", " ", t).strip()
        return t


class StarkVoiceDsp:
    """
    Click-free stateful J.A.R.V.I.S. helmet intercom DSP matching Android StarkVoiceDsp.kt:
      1. One-pole high-pass (~130 Hz)
      2. Peaking presence EQ (2.7 kHz, +3.2 dB, Q=1.15)
      3. Multi-tap metallic helmet reflections (11ms / 22ms / 35ms @ 9% wet)
      4. Broadcast dynamic soft-knee leveling (tanh)
    """

    def __init__(self, sample_rate_hz: int = 24_000) -> None:
        self.sample_rate_hz = max(8_000, int(sample_rate_hz))
        rc = 1.0 / (2.0 * math.pi * 130.0)
        dt = 1.0 / self.sample_rate_hz
        self._hp_alpha = rc / (rc + dt)

        a = 10.0 ** (3.2 / 40.0)
        omega = 2.0 * math.pi * 2700.0 / self.sample_rate_hz
        sn, cs = math.sin(omega), math.cos(omega)
        alpha = sn / (2.0 * 1.15)
        a0 = 1.0 + alpha / a
        self._b0 = (1.0 + alpha * a) / a0
        self._b1 = (-2.0 * cs) / a0
        self._b2 = (1.0 - alpha * a) / a0
        self._a1 = (-2.0 * cs) / a0
        self._a2 = (1.0 - alpha / a) / a0

        self._d1 = max(1, int(self.sample_rate_hz * 0.011))
        self._d2 = max(2, int(self.sample_rate_hz * 0.022))
        self._d3 = max(3, int(self.sample_rate_hz * 0.035))
        self._ring = np.zeros(self._d3 + 1, dtype=np.float32)
        self._ring_idx = 0

        self._prev_in = 0.0
        self._prev_hp = 0.0
        self._x1 = 0.0
        self._x2 = 0.0
        self._y1 = 0.0
        self._y2 = 0.0
        self._env = 0.08

    def process_chunk(self, pcm16: np.ndarray) -> np.ndarray:
        if pcm16.size == 0:
            return pcm16
        samples = pcm16.astype(np.float64) / 32768.0
        n = samples.size
        out = np.empty(n, dtype=np.int16)

        hp_a = self._hp_alpha
        b0, b1, b2, a1, a2 = self._b0, self._b1, self._b2, self._a1, self._a2
        d1, d2, d3 = self._d1, self._d2, self._d3
        ring = self._ring
        rlen = ring.size
        ridx = self._ring_idx
        prev_in, prev_hp = self._prev_in, self._prev_hp
        x1, x2, y1, y2 = self._x1, self._x2, self._y1, self._y2
        env = self._env

        for i in range(n):
            s = float(samples[i])
            hp = hp_a * (prev_hp + s - prev_in)
            prev_in = s
            prev_hp = hp

            eq_out = b0 * hp + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2, x1 = x1, hp
            y2, y1 = y1, eq_out

            ring[ridx] = eq_out
            wet = (
                float(ring[(ridx - d1) % rlen]) * 0.48
                - float(ring[(ridx - d2) % rlen]) * 0.31
                + float(ring[(ridx - d3) % rlen]) * 0.21
            )
            ridx = (ridx + 1) % rlen

            mixed = eq_out * 0.91 + wet * 0.09
            lvl = abs(mixed)
            env = env * 0.985 + lvl * 0.015 if lvl > env else env * 0.9992 + lvl * 0.0008
            gain = min(1.55, max(0.65, 0.24 / max(0.09, env)))
            shaped = math.tanh(mixed * gain * 1.08)
            val = int(shaped * 31500.0)
            out[i] = max(-32768, min(32767, val))

        self._ring_idx = ridx
        self._prev_in, self._prev_hp = prev_in, prev_hp
        self._x1, self._x2, self._y1, self._y2 = x1, x2, y1, y2
        self._env = env
        return out


def decode_wav_bytes(wav_bytes: bytes) -> DecodedPcm | None:
    try:
        with wave.open(io.BytesIO(wav_bytes), "rb") as wf:
            ch = wf.getnchannels()
            sr = wf.getframerate()
            sw = wf.getsampwidth()
            frames = wf.readframes(wf.getnframes())
            if sw != 2 or not frames:
                return None
            pcm = np.frombuffer(frames, dtype="<i2")
            if ch > 1:
                pcm = pcm.reshape(-1, ch).mean(axis=1).astype(np.int16)
            return DecodedPcm(samples=pcm, sample_rate_hz=sr)
    except Exception:
        return None


class GeminiTtsClient:
    """Async SSE client for Gemini 3.8 Native Audio TTS (24 kHz PCM-16)."""

    def __init__(self) -> None:
        self._cached_model: str | None = None

    @property
    def cached_model(self) -> str | None:
        return self._cached_model

    @staticmethod
    def supports_tts_language_code(model: str) -> bool:
        """Gemini 3.x / 4.x TTS models accept speechConfig.languageCode (en-GB / de-DE); omit on 2.5 fallbacks."""
        low = (model or "").strip().lower().removeprefix("models/")
        return low.startswith(("gemini-3", "gemini-4"))

    @staticmethod
    def build_payload(model: str, text: str, voice_name: str = "Charon", language: str = "en") -> dict:
        clean_model = (model or "").strip().lower().removeprefix("models/")
        is_gen38 = clean_model.startswith(("gemini-3.8", "gemini-4"))
        is_de = (language or "").strip().lower().startswith("de")
        if is_gen38:
            style = (
                "kultiviertes, klares Standard-Hochdeutsch eines vornehmen KI-Butlers im Kinostil; "
                "ruhige souveräne Betonung ohne amerikanischen Akzent, flüssiges natürliches Tempo, "
                "saubere Aussprache moderner englischer Lehnwörter wie YouTube, Spotify, WhatsApp und iPad "
                "sowie natürlicher deutscher Zahlen und Uhrzeiten"
                if is_de
                else "refined London British English Received Pronunciation male AI butler, crisp non-rhotic diction, calm, articulate, composed cinematic pacing, strictly UK British accent"
            )
            part = {"text": text, "speechMetadata": {"style": style}}
        else:
            prefix = (
                "Kultivierter, ruhiger deutscher KI-Butler (J.A.R.V.I.S.) in klarem Standard-Hochdeutsch ohne amerikanischen Akzent, "
                "mit natürlicher Aussprache englischer Namen (YouTube, Spotify, WhatsApp, iPad) sowie deutscher Zahlen und Uhrzeiten. Lies nur:\n"
                if is_de
                else "Refined London British English (Received Pronunciation) male AI butler (J.A.R.V.I.S.), calm, crisp, strictly UK British accent. Read only:\n"
            )
            part = {"text": prefix + text}

        speech_config: dict = {
            "voiceConfig": {
                "prebuiltVoiceConfig": {
                    "voiceName": VOICE_NAME_MAP.get(voice_name.upper(), voice_name or "Charon")
                }
            }
        }
        if GeminiTtsClient.supports_tts_language_code(clean_model):
            speech_config["languageCode"] = "de-DE" if is_de else "en-GB"

        return {
            "contents": [{"role": "user", "parts": [part]}],
            "generationConfig": {
                "responseModalities": ["AUDIO"],
                "speechConfig": speech_config,
            },
        }

    @staticmethod
    def extract_audio_chunks(body_str: str, carry_byte: bytes = b"") -> tuple[list[DecodedPcm], bytes]:
        try:
            root = json.loads(body_str)
        except Exception:
            return [], carry_byte
        cands = root.get("candidates") or []
        if not cands:
            return [], carry_byte
        parts = (cands[0].get("content") or {}).get("parts") or []
        out: list[DecodedPcm] = []
        carry = carry_byte
        for part in parts:
            inline = part.get("inlineData") or {}
            b64 = inline.get("data") or ""
            mime = inline.get("mimeType") or ""
            if not b64:
                continue
            raw = base64.b64decode(b64)
            if not raw:
                continue
            if "wav" in mime.lower() and raw[:4] == b"RIFF":
                dec = decode_wav_bytes(raw)
                if dec is not None:
                    out.append(dec)
                carry = b""
                continue
            m = re.search(r"rate=(\d+)", mime)
            rate = int(m.group(1)) if m else 24_000
            combined = carry + raw
            even = len(combined) & ~1
            carry = combined[even:]
            if even >= 2:
                pcm = np.frombuffer(combined[:even], dtype="<i2").copy()
                out.append(DecodedPcm(samples=pcm, sample_rate_hz=rate))
        return out, carry

    async def stream_speech(
        self, api_key: str, text: str, voice_name: str = "Charon", language: str = "en"
    ) -> AsyncIterator[DecodedPcm]:
        clean_key = api_key.strip()
        clean_text = text.strip()
        if not clean_key or not clean_text:
            return

        models: list[str] = []
        if self._cached_model:
            models.append(self._cached_model)
        for m in DEFAULT_TTS_MODELS:
            if m not in models:
                models.append(m)

        async with httpx.AsyncClient(timeout=httpx.Timeout(28.0, connect=10.0)) as client:
            for model in models:
                payload = self.build_payload(model, clean_text, voice_name, language)
                url = f"{GEMINI_BASE_URL}/models/{model}:streamGenerateContent?alt=sse&key={clean_key}"
                carry = b""
                emitted = False
                last_usage_payload: dict | None = None
                try:
                    async with client.stream(
                        "POST", url, json=payload, headers={"Accept": "text/event-stream"}
                    ) as resp:
                        if resp.status_code >= 400:
                            log.warning("Gemini TTS HTTP %d on %s", resp.status_code, model)
                            continue
                        async for line in resp.aiter_lines():
                            if not line.startswith("data:"):
                                continue
                            data_str = line[5:].strip()
                            if not data_str or data_str == "[DONE]":
                                continue
                            try:
                                parsed_chunk = json.loads(data_str)
                                if isinstance(parsed_chunk, dict) and isinstance(
                                    parsed_chunk.get("usageMetadata"), dict
                                ):
                                    last_usage_payload = parsed_chunk
                            except Exception:
                                pass
                            chunks, carry = self.extract_audio_chunks(data_str, carry)
                            for pcm in chunks:
                                if pcm.samples.size > 0:
                                    emitted = True
                                    self._cached_model = model
                                    yield pcm
                    if emitted:
                        return
                except asyncio.CancelledError:
                    raise
                except Exception as exc:
                    log.warning("Gemini TTS stream failed on %s: %s", model, exc)
                finally:
                    if last_usage_payload is not None:
                        u = extract_gemini_usage(last_usage_payload)
                        if u is not None:
                            emit_token_usage(
                                model,
                                prompt_tokens=u[0],
                                output_tokens=u[2],
                                thought_tokens=u[3],
                                cached_tokens=u[1],
                            )


class SpeechStreamSession:
    """
    Pipelined async-synthesis -> threaded-WASAPI playback session with
    click-free StarkVoiceDsp, RMS level reporting for the 3D orb, and instant stop().
    """

    def __init__(
        self,
        tts_client: GeminiTtsClient,
        api_key: str,
        voice_name: str = "Charon",
        language: str = "en",
        dsp_enabled: bool = True,
        on_rms: Callable[[float], None] | None = None,
    ) -> None:
        self._tts = tts_client
        self._api_key = api_key
        self._voice_name = voice_name
        self._language = language
        self._dsp_enabled = dsp_enabled
        self._on_rms = on_rms

        self._sentence_q: asyncio.Queue[str | None] = asyncio.Queue()
        self._pcm_q: queue.Queue[DecodedPcm | None] = queue.Queue(maxsize=48)
        self._cancel = threading.Event()
        self._synth_task: asyncio.Task | None = None
        self._play_thread: threading.Thread | None = None
        self._started = False

    def start(self) -> None:
        if self._started:
            return
        self._started = True
        self._play_thread = threading.Thread(target=self._playback_worker, daemon=True, name="jarvis-tts-play")
        self._play_thread.start()
        self._synth_task = asyncio.create_task(self._synth_worker())

    def enqueue_nowait(self, sentence: str) -> None:
        if not self._started:
            self.start()
        clean = sentence.strip()
        if clean and not self._cancel.is_set():
            self._sentence_q.put_nowait(clean)

    async def enqueue(self, sentence: str) -> None:
        self.enqueue_nowait(sentence)

    async def finish(self) -> None:
        if not self._started:
            return
        await self._sentence_q.put(None)
        if self._synth_task:
            try:
                await self._synth_task
            except asyncio.CancelledError:
                pass
        if self._play_thread:
            await asyncio.to_thread(self._play_thread.join, 25.0)

    def stop(self) -> None:
        self._cancel.set()
        if self._synth_task and not self._synth_task.done():
            self._synth_task.cancel()
        try:
            while not self._pcm_q.empty():
                self._pcm_q.get_nowait()
        except queue.Empty:
            pass
        try:
            self._pcm_q.put_nowait(None)
        except queue.Full:
            pass

    async def _synth_worker(self) -> None:
        try:
            while not self._cancel.is_set():
                sentence = await self._sentence_q.get()
                if sentence is None:
                    break
                got_audio = False
                if self._api_key.strip():
                    async for pcm in self._tts.stream_speech(
                        self._api_key, sentence, self._voice_name, self._language
                    ):
                        if self._cancel.is_set():
                            return
                        got_audio = True
                        await asyncio.to_thread(self._pcm_q.put, pcm)
                if not got_audio and not self._cancel.is_set():
                    await asyncio.to_thread(self._speak_windows_sapi_fallback, sentence, self._language)
        except asyncio.CancelledError:
            pass
        finally:
            # Always deliver end-of-stream sentinel (blocking put avoids dropping None when queue is full!)
            if self._cancel.is_set():
                try:
                    self._pcm_q.put_nowait(None)
                except queue.Full:
                    pass
            else:
                await asyncio.to_thread(self._pcm_q.put, None)

    def _playback_worker(self) -> None:
        stream = None
        current_rate = 0
        dsp: StarkVoiceDsp | None = None
        try:
            while not self._cancel.is_set():
                item = self._pcm_q.get()
                if item is None:
                    break
                if sd is None:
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
                # Write in ~40ms slices for instant barge-in + smooth orb RMS animation
                step = max(256, current_rate // 25)
                for i in range(0, pcm.size, step):
                    if self._cancel.is_set():
                        break
                    part = pcm[i : i + step]
                    if self._on_rms is not None:
                        rms = float(np.sqrt(np.mean(part.astype(np.float64) ** 2)))
                        self._on_rms(min(1.0, rms / 9000.0))
                    stream.write(part.reshape(-1, 1))
        except Exception as exc:
            log.warning("TTS playback error: %s", exc)
        finally:
            if stream is not None:
                try:
                    stream.stop()
                    stream.close()
                except Exception:
                    pass
            if self._on_rms is not None:
                self._on_rms(0.0)

    @staticmethod
    def _speak_windows_sapi_fallback(text: str, language: str = "en") -> None:
        """Zero-dependency Windows SAPI fallback when Gemini API key is unset or offline."""
        try:
            import comtypes.client  # type: ignore

            comtypes.CoInitialize()
            try:
                voice = comtypes.client.CreateObject("SAPI.SpVoice")
                try:
                    want = "407" if language == "de" else "809"  # German (de-DE) / British English (en-GB)
                    tokens = voice.GetVoices()
                    for idx in range(tokens.Count):
                        tok = tokens.Item(idx)
                        if want in str(tok.GetAttribute("Language") or "").lower():
                            voice.Voice = tok
                            break
                except Exception:
                    pass
                voice.Speak(text)
            finally:
                comtypes.CoUninitialize()
        except Exception:
            pass
