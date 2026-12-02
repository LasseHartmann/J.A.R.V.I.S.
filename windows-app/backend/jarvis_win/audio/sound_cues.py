"""Synthesized Stark acoustic UI cues played via sounddevice without blocking."""

from __future__ import annotations

import threading
from enum import Enum
from typing import Callable

import numpy as np

try:
    import sounddevice as sd
except Exception:  # pragma: no cover
    sd = None  # type: ignore[assignment]

SAMPLE_RATE = 24_000


class StarkCue(str, Enum):
    WAKE = "WAKE"
    EXECUTE = "EXECUTE"
    AUTH_ALERT = "AUTH_ALERT"
    DONE = "DONE"
    ABORT = "ABORT"
    LOCATOR = "LOCATOR"


def _synth_chirp(start_hz: float, end_hz: float, duration_ms: int, gain: float) -> np.ndarray:
    count = max(1, (SAMPLE_RATE * duration_ms) // 1000)
    t = np.linspace(0.0, 1.0, count, endpoint=False, dtype=np.float64)
    freq = start_hz + (end_hz - start_hz) * t
    phase = np.cumsum(2.0 * np.pi * freq / SAMPLE_RATE)
    env = np.sin(np.pi * t) * np.exp(-1.2 * t)
    sig = (np.sin(phase) + 0.35 * np.sin(phase * 2.0)) * env * gain
    return np.clip(sig, -1.0, 1.0).astype(np.float32)


def _synth_dual_tone(hz1: float, hz2: float, duration_ms: int, gain: float) -> np.ndarray:
    count = max(1, (SAMPLE_RATE * duration_ms) // 1000)
    t = np.linspace(0.0, 1.0, count, endpoint=False, dtype=np.float64)
    sec = np.arange(count, dtype=np.float64) / SAMPLE_RATE
    env = np.sin(np.pi * t)
    sig = (0.65 * np.sin(2.0 * np.pi * hz1 * sec) + 0.35 * np.sin(2.0 * np.pi * hz2 * sec)) * env * gain
    return np.clip(sig, -1.0, 1.0).astype(np.float32)


def _silence(duration_ms: int) -> np.ndarray:
    return np.zeros(max(1, (SAMPLE_RATE * duration_ms) // 1000), dtype=np.float32)


def build_cue_waveform(cue: StarkCue) -> np.ndarray:
    if cue == StarkCue.WAKE:
        return _synth_chirp(520.0, 1040.0, 110, 0.22)
    if cue == StarkCue.EXECUTE:
        return _synth_dual_tone(780.0, 1170.0, 75, 0.16)
    if cue == StarkCue.AUTH_ALERT:
        return np.concatenate(
            [
                _synth_dual_tone(660.0, 880.0, 90, 0.24),
                _silence(45),
                _synth_dual_tone(660.0, 880.0, 110, 0.24),
            ]
        )
    if cue == StarkCue.DONE:
        return _synth_chirp(680.0, 980.0, 95, 0.14)
    if cue == StarkCue.ABORT:
        return _synth_chirp(620.0, 260.0, 140, 0.22)
    # LOCATOR: unmistakable 3-pulse sonar ping
    ping = _synth_dual_tone(880.0, 1320.0, 160, 0.38)
    return np.concatenate([ping, _silence(80), ping, _silence(80), ping])


class StarkSoundEffects:
    def __init__(self, enabled_provider: Callable[[], bool]) -> None:
        self._enabled_provider = enabled_provider
        self._cache: dict[StarkCue, np.ndarray] = {c: build_cue_waveform(c) for c in StarkCue}

    def play(self, cue: StarkCue, blocking: bool = False) -> None:
        if not self._enabled_provider() or sd is None:
            return
        wave = self._cache[cue]

        def _worker() -> None:
            try:
                with sd.OutputStream(samplerate=SAMPLE_RATE, channels=1, dtype="float32") as stream:
                    stream.write(wave.reshape(-1, 1))
            except Exception:
                pass

        if blocking:
            _worker()
        else:
            threading.Thread(target=_worker, daemon=True, name=f"stark-cue-{cue.value}").start()
