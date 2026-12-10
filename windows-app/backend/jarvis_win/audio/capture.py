"""
16 kHz mono PCM-16 voice command recorder with adaptive RMS VAD end-of-speech
and RIFF WAV encoder for Direct Gemini 4 Multimodal Audio (0 MB GPU VRAM).
"""

from __future__ import annotations

import io
import logging
import threading
import time
import wave
from typing import Callable

import numpy as np

try:
    import sounddevice as sd
except Exception:  # pragma: no cover
    sd = None  # type: ignore[assignment]

log = logging.getLogger("jarvis.capture")

SAMPLE_RATE_HZ = 16_000
BLOCK_SAMPLES = 640  # 40 ms frames


def pcm16_to_wav_bytes(pcm16: np.ndarray, sample_rate: int = SAMPLE_RATE_HZ) -> bytes:
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sample_rate)
        wf.writeframes(np.asarray(pcm16, dtype=np.int16).tobytes())
    return buf.getvalue()


def capture_utterance_wav(
    cancel_event: threading.Event | None = None,
    on_rms: Callable[[float], None] | None = None,
    max_duration_sec: float = 18.0,
    no_speech_timeout_sec: float = 8.0,
    trailing_silence_sec: float = 1.65,
    min_speech_sec: float = 0.32,
) -> bytes | None:
    """
    Records a spoken command from the default Windows microphone with adaptive
    noise-floor VAD end-of-speech detection. Returns RIFF WAV bytes or None if
    cancelled / no speech heard.
    """
    if sd is None:
        return None

    chunks: list[np.ndarray] = []
    pre_roll: list[np.ndarray] = []
    max_pre_roll = 8  # ~320 ms before speech onset

    speech_started = False
    speech_start_t = 0.0
    last_voice_t = 0.0
    start_t = time.monotonic()

    noise_floor = 260.0
    calib_samples: list[float] = []

    try:
        with sd.InputStream(
            samplerate=SAMPLE_RATE_HZ, channels=1, dtype="int16", blocksize=BLOCK_SAMPLES
        ) as stream:
            while True:
                if cancel_event is not None and cancel_event.is_set():
                    return None
                now = time.monotonic()
                elapsed = now - start_t
                if elapsed >= max_duration_sec:
                    break

                data, _ = stream.read(BLOCK_SAMPLES)
                pcm = data[:, 0].copy()
                rms = float(np.sqrt(np.mean(pcm.astype(np.float64) ** 2)))

                if on_rms is not None:
                    on_rms(min(1.0, rms / 5500.0))

                # Fast initial ambient floor calibration (~240ms), capped so residual echo cannot deafen VAD
                if not speech_started and len(calib_samples) < 6:
                    calib_samples.append(rms)
                    noise_floor = min(850.0, max(180.0, float(np.median(calib_samples)) * 1.15))

                speech_thresh = max(340.0, min(1900.0, noise_floor * 2.25))
                cont_thresh = max(250.0, min(1400.0, noise_floor * 1.70))

                if not speech_started:
                    pre_roll.append(pcm)
                    if len(pre_roll) > max_pre_roll:
                        pre_roll.pop(0)
                    if rms >= speech_thresh:
                        speech_started = True
                        speech_start_t = now
                        last_voice_t = now
                        chunks.extend(pre_roll)
                        pre_roll.clear()
                    else:
                        # Gently adapt ambient noise floor while waiting
                        noise_floor = noise_floor * 0.94 + rms * 0.06
                        if elapsed >= no_speech_timeout_sec:
                            return None
                else:
                    chunks.append(pcm)
                    if rms >= cont_thresh:
                        last_voice_t = now
                    elif (now - speech_start_t) >= min_speech_sec and (now - last_voice_t) >= trailing_silence_sec:
                        break
    except Exception as exc:
        log.warning("Audio capture failed: %s", exc)
        return None
    finally:
        if on_rms is not None:
            on_rms(0.0)

    if not speech_started or not chunks:
        return None
    full_pcm = np.concatenate(chunks)
    if full_pcm.size < int(SAMPLE_RATE_HZ * 0.25):
        return None
    return pcm16_to_wav_bytes(full_pcm, SAMPLE_RATE_HZ)
