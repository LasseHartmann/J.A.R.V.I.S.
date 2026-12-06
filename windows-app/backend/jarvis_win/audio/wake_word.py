"""
100% local CPU-only ONNX wake-word (openWakeWord) + biometric Speaker Verification
(NVIDIA NeMo SpeakerNet), bit-for-bit compatible with Jarvis Android's enrolled voiceprints.

Zero GPU VRAM used — explicitly pinned to CPUExecutionProvider so your GPU stays untouched.
"""

from __future__ import annotations

import json
import logging
import math
import threading
import time
from collections import deque
from pathlib import Path
from typing import Callable

import numpy as np
import onnxruntime as ort

from ..config import VOICEPRINT_THRESHOLDS, WAKE_WORD_MODELS, resolve_assets_root

try:
    import sounddevice as sd
except Exception:  # pragma: no cover
    sd = None  # type: ignore[assignment]

log = logging.getLogger("jarvis.wakeword")

SAMPLE_RATE_HZ = 16_000
CHUNK_SAMPLES = 1_280  # 80 ms @ 16 kHz
OVERLAP_SAMPLES = 480  # 160 * 3
MEL_BINS = 32
MEL_WINDOW_FRAMES = 76
MAX_MEL_FRAMES = 96
EMBEDDING_DIM = 96


def _cpu_session(model_path: Path, threads: int = 1) -> ort.InferenceSession:
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = threads
    opts.inter_op_num_threads = 1
    opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    return ort.InferenceSession(str(model_path), sess_options=opts, providers=["CPUExecutionProvider"])


class OpenWakeWordEngine:
    """
    3-stage openWakeWord ONNX streaming detector matching Android OpenWakeWordEngine.kt:
      1) melspectrogram.onnx  : [1, 1760] raw int16-scale float32 -> 8x32 mel frames (x/10 + 2)
      2) embedding_model.onnx : [1, 76, 32, 1] -> 96-dim embedding
      3) wakeword/*.onnx      : [1, 16, 96] -> wake probability [0..1]
    """

    def __init__(self, assets_root: Path | None = None, wake_word_asset: str = "wakeword/hey_jarvis_v0.1.onnx") -> None:
        root = assets_root or resolve_assets_root()
        self.assets_root = root
        self.wake_word_asset = wake_word_asset

        self._lock = threading.Lock()
        self._mel = _cpu_session(root / "wakeword" / "melspectrogram.onnx", threads=1)
        self._emb = _cpu_session(root / "wakeword" / "embedding_model.onnx", threads=1)
        self._wake = _cpu_session(root / wake_word_asset, threads=1)

        self._mel_in = self._mel.get_inputs()[0].name
        self._emb_in = self._emb.get_inputs()[0].name
        self._wake_in = self._wake.get_inputs()[0].name

        shape = self._wake.get_inputs()[0].shape
        dim1 = shape[1] if len(shape) > 1 and isinstance(shape[1], int) else 16
        self.required_feature_frames = dim1 if 4 <= dim1 <= 64 else 16

        self._prev_tail = np.zeros(OVERLAP_SAMPLES, dtype=np.float32)
        self._mel_frames: deque[np.ndarray] = deque(maxlen=MAX_MEL_FRAMES)
        self._feature_frames: deque[np.ndarray] = deque(maxlen=self.required_feature_frames)

    def reset(self) -> None:
        with self._lock:
            self._prev_tail.fill(0.0)
            self._mel_frames.clear()
            self._feature_frames.clear()

    def process_pcm16_chunk(self, chunk: np.ndarray) -> float:
        """Processes 1280 int16 samples (80ms @ 16kHz). Returns probability in [0, 1] or -1.0 during warmup."""
        if chunk.size != CHUNK_SAMPLES:
            return -1.0
        with self._lock:
            cur = chunk.astype(np.float32, copy=False)
            mel_in = np.concatenate([self._prev_tail, cur])[None, :]
            self._prev_tail = cur[-OVERLAP_SAMPLES:].copy()

            raw_mel = np.asarray(self._mel.run(None, {self._mel_in: mel_in})[0], dtype=np.float32).reshape(-1, MEL_BINS)
            if raw_mel.shape[0] <= 0:
                return -1.0
            calibrated = raw_mel / 10.0 + 2.0
            for row in calibrated:
                self._mel_frames.append(row)

            if len(self._mel_frames) < MEL_WINDOW_FRAMES:
                return -1.0

            mel_win = np.stack(list(self._mel_frames)[-MEL_WINDOW_FRAMES:], axis=0)[None, :, :, None]
            emb = np.asarray(self._emb.run(None, {self._emb_in: mel_win})[0], dtype=np.float32).reshape(-1)
            if emb.size < EMBEDDING_DIM:
                return -1.0
            self._feature_frames.append(emb[:EMBEDDING_DIM].copy())

            if len(self._feature_frames) < self.required_feature_frames:
                return -1.0

            feats = np.stack(list(self._feature_frames), axis=0)[None, :, :]
            score = float(np.asarray(self._wake.run(None, {self._wake_in: feats})[0], dtype=np.float32).reshape(-1)[0])
            return float(np.clip(score, 0.0, 1.0))


# --- NVIDIA NeMo SpeakerNet Voiceprint Engine (cross-compatible with Android!) ---

_FFT_SIZE = 512
_PREEMPH = 0.97
_LOG_ZERO_GUARD = 5.9604645e-8  # Exact 2^-24 NeMo / Android floor


def _hz_to_mel_slaney(hz: float) -> float:
    f_sp = 200.0 / 3.0
    min_log_hz = 1000.0
    min_log_mel = min_log_hz / f_sp
    log_step = math.log(6.4) / 27.0
    if hz >= min_log_hz:
        return min_log_mel + math.log(hz / min_log_hz) / log_step
    return hz / f_sp


def _mel_to_hz_slaney(mel: float) -> float:
    f_sp = 200.0 / 3.0
    min_log_hz = 1000.0
    min_log_mel = min_log_hz / f_sp
    log_step = math.log(6.4) / 27.0
    if mel >= min_log_mel:
        return min_log_hz * math.exp(log_step * (mel - min_log_mel))
    return f_sp * mel


def build_slaney_mel_filterbank(
    sample_rate: int = 16_000, n_fft: int = 512, n_mels: int = 64, f_min: float = 0.0, f_max: float | None = None
) -> np.ndarray:
    f_max = f_max if f_max is not None else sample_rate / 2.0
    n_freqs = n_fft // 2 + 1
    mel_min = _hz_to_mel_slaney(f_min)
    mel_max = _hz_to_mel_slaney(f_max)
    mel_pts = np.linspace(mel_min, mel_max, n_mels + 2)
    hz_pts = np.array([_mel_to_hz_slaney(float(m)) for m in mel_pts], dtype=np.float64)
    fft_freqs = np.arange(n_freqs, dtype=np.float64) * sample_rate / n_fft

    fb = np.zeros((n_mels, n_freqs), dtype=np.float32)
    for m in range(n_mels):
        f_left, f_center, f_right = hz_pts[m], hz_pts[m + 1], hz_pts[m + 2]
        enorm = 2.0 / max(1e-12, f_right - f_left)
        up = (fft_freqs - f_left) / max(1e-12, f_center - f_left)
        down = (f_right - fft_freqs) / max(1e-12, f_right - f_center)
        tri = np.maximum(0.0, np.minimum(up, down))
        fb[m] = (tri * enorm).astype(np.float32)
    return fb


class SpeakerVoiceprintEngine:
    """
    100% local CPU NVIDIA NeMo SpeakerNet speaker embedding engine.
    Uses exact same Slaney mel filterbank + 2^-24 log guard + per-feature norm as Android
    SpeakerVoiceprintEngine.kt so voiceprints enrolled on Android verify seamlessly on Windows.
    """

    def __init__(self, assets_root: Path | None = None) -> None:
        root = assets_root or resolve_assets_root()
        model_path = root / "voiceprint" / "speakernet.onnx"
        self._lock = threading.Lock()
        self._session = _cpu_session(model_path, threads=2)
        self._inputs = [i.name for i in self._session.get_inputs()]
        outputs = [o.name for o in self._session.get_outputs()]
        self._emb_out = next((o for o in outputs if "emb" in o.lower()), outputs[1] if len(outputs) > 1 else outputs[0])

        meta = self._session.get_modelmeta().custom_metadata_map or {}
        self.feat_dim = int(np.clip(int(meta.get("feat_dim", 64)), 32, 128))
        self.sample_rate = int(meta.get("sample_rate", 16_000))
        win_ms = float(meta.get("window_size_ms", 25.0))
        hop_ms = float(meta.get("window_stride_ms", 10.0))
        self.win_length = int(np.clip(int(self.sample_rate * win_ms / 1000.0), 160, _FFT_SIZE))
        self.hop_length = int(np.clip(int(self.sample_rate * hop_ms / 1000.0), 80, self.win_length))

        self._mel_filters = build_slaney_mel_filterbank(
            sample_rate=self.sample_rate, n_fft=_FFT_SIZE, n_mels=self.feat_dim
        )
        i_idx = np.arange(self.win_length, dtype=np.float64)
        self._hann = (0.5 - 0.5 * np.cos(2.0 * np.pi * i_idx / (self.win_length - 1))).astype(np.float32)

    @staticmethod
    def l2_normalize(v: np.ndarray) -> np.ndarray:
        norm = float(np.linalg.norm(v.astype(np.float64)))
        if norm <= 1e-12:
            return v.astype(np.float32).copy()
        return (v / norm).astype(np.float32)

    @staticmethod
    def cosine_similarity(a: np.ndarray, b: np.ndarray) -> float:
        if a.size == 0 or a.size != b.size:
            return 0.0
        denom = float(np.linalg.norm(a.astype(np.float64)) * np.linalg.norm(b.astype(np.float64)))
        if denom <= 1e-12:
            return 0.0
        return float(np.clip(np.dot(a.astype(np.float64), b.astype(np.float64)) / denom, -1.0, 1.0))

    @classmethod
    def match_score(cls, candidate: np.ndarray, enrolled: list[np.ndarray]) -> float:
        if candidate.size == 0 or not enrolled:
            return 0.0
        dim = candidate.size
        valid = [e for e in enrolled if e.size == dim]
        if not valid:
            return 0.0
        centroid = cls.l2_normalize(np.sum(np.stack(valid, axis=0), axis=0))
        c_sim = cls.cosine_similarity(candidate, centroid)
        max_sim = max(cls.cosine_similarity(candidate, e) for e in valid)
        return float(np.clip(0.70 * c_sim + 0.30 * max_sim, -1.0, 1.0))

    @classmethod
    def parse_voiceprints(cls, raw_json: str) -> list[np.ndarray]:
        if not raw_json or not raw_json.strip():
            return []
        try:
            arr = json.loads(raw_json)
            if not isinstance(arr, list):
                return []
            out: list[np.ndarray] = []
            for item in arr:
                if isinstance(item, list) and len(item) >= 32:
                    vec = np.array(item, dtype=np.float32)
                    out.append(cls.l2_normalize(vec))
            return out
        except Exception:
            return []

    @staticmethod
    def serialize_voiceprints(embeddings: list[np.ndarray]) -> str:
        return json.dumps([[round(float(x), 6) for x in e.tolist()] for e in embeddings])

    @staticmethod
    def trim_silence(pcm16: np.ndarray) -> np.ndarray:
        frame_len = 320  # 20 ms
        n_frames = pcm16.size // frame_len
        if n_frames < 4:
            return pcm16
        frames = pcm16[: n_frames * frame_len].reshape(n_frames, frame_len).astype(np.float64)
        rms = np.sqrt(np.mean(frames * frames, axis=1))
        peak = float(np.max(rms))
        if peak < 180.0:
            return np.empty(0, dtype=np.int16)
        thresh = max(160.0, peak * 0.14)
        active = np.flatnonzero(rms >= thresh)
        if active.size < 2:
            return np.empty(0, dtype=np.int16)
        first_active = int(active[0])
        last_active = int(active[-1])
        pad = 8  # 160ms context
        start = max(0, (first_active - pad) * frame_len)
        end = min(pcm16.size, (last_active + 1 + pad) * frame_len)
        return pcm16[start:end]

    def compute_normalized_mel_features(self, pcm16: np.ndarray) -> tuple[np.ndarray, int, int]:
        n_samples = pcm16.size
        num_frames = ((n_samples - self.win_length) // self.hop_length) + 1
        if num_frames <= 0:
            return np.empty((1, self.feat_dim, 0), dtype=np.float32), 0, 0

        samples = pcm16.astype(np.float32) / 32768.0
        # Build framed array [num_frames, win_length]
        idx = np.arange(self.win_length)[None, :] + np.arange(num_frames)[:, None] * self.hop_length
        framed = samples[idx]

        # Exact per-frame pre-emphasis matching Kotlin implementation
        pre = np.empty_like(framed)
        pre[:, 0] = framed[:, 0] * (1.0 - _PREEMPH)
        pre[:, 1:] = framed[:, 1:] - _PREEMPH * framed[:, :-1]
        windowed = pre * self._hann[None, :]

        spec = np.fft.rfft(windowed, n=_FFT_SIZE, axis=1)
        power = (spec.real * spec.real + spec.imag * spec.imag).astype(np.float64)
        mel = power @ self._mel_filters.astype(np.float64).T  # [num_frames, feat_dim]
        log_mel = np.log(mel + _LOG_ZERO_GUARD)

        mean = np.mean(log_mel, axis=0, keepdims=True)
        std = np.sqrt(np.mean((log_mel - mean) ** 2, axis=0, keepdims=True)) + 1e-5
        normed = ((log_mel - mean) / std).astype(np.float32).T  # [feat_dim, num_frames]

        padded_frames = num_frames if num_frames % 16 == 0 else num_frames + (16 - num_frames % 16)
        out = np.zeros((1, self.feat_dim, padded_frames), dtype=np.float32)
        out[0, :, :num_frames] = normed
        return out, num_frames, padded_frames

    def extract_embedding(self, pcm16: np.ndarray) -> np.ndarray | None:
        if pcm16.size < self.win_length * 4:
            return None
        trimmed = self.trim_silence(pcm16)
        if trimmed.size < self.win_length * 4:
            return None
        feats, num_frames, _ = self.compute_normalized_mel_features(trimmed)
        if num_frames < 8:
            return None

        with self._lock:
            feed: dict[str, np.ndarray] = {self._inputs[0]: feats}
            if len(self._inputs) >= 2:
                feed[self._inputs[1]] = np.array([num_frames], dtype=np.int64)
            raw = np.asarray(self._session.run([self._emb_out], feed)[0], dtype=np.float32).reshape(-1)
            if raw.size == 0:
                return None
            return self.l2_normalize(raw)

    def verify(self, pcm16: np.ndarray, enrolled: list[np.ndarray]) -> float:
        if not enrolled:
            return 0.0
        cand = self.extract_embedding(pcm16)
        if cand is None:
            return 0.0
        return self.match_score(cand, enrolled)


def record_enrollment_clip(duration_sec: float = 2.4, on_rms: Callable[[float], None] | None = None) -> np.ndarray | None:
    """Records a 16 kHz mono PCM-16 clip from default microphone for voiceprint enrollment/test."""
    if sd is None:
        return None
    total = int(SAMPLE_RATE_HZ * duration_sec)
    chunks: list[np.ndarray] = []
    collected = 0
    try:
        with sd.InputStream(samplerate=SAMPLE_RATE_HZ, channels=1, dtype="int16", blocksize=640) as stream:
            while collected < total:
                to_read = min(640, total - collected)
                data, _ = stream.read(to_read)
                pcm = data[:, 0].copy()
                chunks.append(pcm)
                collected += pcm.size
                if on_rms is not None:
                    rms = float(np.sqrt(np.mean(pcm.astype(np.float64) ** 2)))
                    on_rms(min(1.0, rms / 6000.0))
    except Exception as exc:
        log.warning("Enrollment recording failed: %s", exc)
        return None
    finally:
        if on_rms is not None:
            on_rms(0.0)
    if collected < SAMPLE_RATE_HZ // 2:
        return None
    return np.concatenate(chunks)


class WakeWordService:
    """
    Continuous background 16 kHz wake-word detector with 2.2s ring buffer,
    optional SpeakerNet voiceprint lock, and pause/resume for active speech capture.
    """

    def __init__(
        self,
        get_settings: Callable[[], object],
        on_wake: Callable[[float, float], None],
        on_rejected_voiceprint: Callable[[float], None] | None = None,
    ) -> None:
        self._get_settings = get_settings
        self._on_wake = on_wake
        self._on_rejected_voiceprint = on_rejected_voiceprint

        self._stop_event = threading.Event()
        self._paused = threading.Event()
        self._thread: threading.Thread | None = None
        self._active_model_key: str = ""
        self._oww: OpenWakeWordEngine | None = None
        self._vp: SpeakerVoiceprintEngine | None = None
        self._ring = np.zeros(int(SAMPLE_RATE_HZ * 2.2), dtype=np.int16)
        self._ring_pos = 0
        self._ring_filled = False
        self._last_trigger_ts = 0.0
        self._consecutive_hits = 0
        self._running = False
        self._last_error = ""

    @property
    def is_running(self) -> bool:
        return self._running and not self._paused.is_set()

    @property
    def last_error(self) -> str:
        return self._last_error

    def get_voiceprint_engine(self) -> SpeakerVoiceprintEngine:
        if self._vp is None:
            self._vp = SpeakerVoiceprintEngine()
        return self._vp

    def start(self) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._stop_event.clear()
        self._thread = threading.Thread(target=self._run_loop, daemon=True, name="jarvis-wakeword")
        self._thread.start()

    def stop(self) -> None:
        self._stop_event.set()
        if self._thread and self._thread.is_alive():
            self._thread.join(timeout=2.0)
        self._running = False

    def pause(self) -> None:
        self._paused.set()

    def resume(self) -> None:
        if self._oww is not None:
            self._oww.reset()
        self._consecutive_hits = 0
        self._paused.clear()

    def _ensure_model(self, model_key: str) -> tuple[OpenWakeWordEngine, float, float]:
        spec = WAKE_WORD_MODELS.get(model_key, WAKE_WORD_MODELS["HEY_JARVIS"])
        if self._oww is None or self._active_model_key != model_key:
            self._oww = OpenWakeWordEngine(wake_word_asset=spec["asset"])
            self._active_model_key = model_key
            log.info("Wake word ONNX loaded: %s (%s)", model_key, spec["asset"])
        return self._oww, float(spec["threshold"]), float(spec["strong_threshold"])

    def _push_ring(self, pcm: np.ndarray) -> None:
        n = pcm.size
        cap = self._ring.size
        end = self._ring_pos + n
        if end <= cap:
            self._ring[self._ring_pos : end] = pcm
            self._ring_pos = end % cap
            if end == cap:
                self._ring_filled = True
        else:
            first = cap - self._ring_pos
            self._ring[self._ring_pos :] = pcm[:first]
            self._ring[: n - first] = pcm[first:]
            self._ring_pos = n - first
            self._ring_filled = True

    def _snapshot_ring(self) -> np.ndarray:
        if not self._ring_filled:
            return self._ring[: self._ring_pos].copy()
        return np.concatenate([self._ring[self._ring_pos :], self._ring[: self._ring_pos]])

    def _run_loop(self) -> None:
        if sd is None:
            self._last_error = "sounddevice unavailable"
            return
        while not self._stop_event.is_set():
            settings = self._get_settings()
            if (
                not getattr(settings, "jarvis_enabled", True)
                or not getattr(settings, "wake_word_enabled", True)
                or self._paused.is_set()
            ):
                self._running = False
                time.sleep(0.15)
                continue

            try:
                model_key = getattr(settings, "wake_word_model", "HEY_JARVIS")
                oww, threshold, strong_threshold = self._ensure_model(model_key)
                self._last_error = ""

                with sd.InputStream(
                    samplerate=SAMPLE_RATE_HZ, channels=1, dtype="int16", blocksize=CHUNK_SAMPLES
                ) as stream:
                    self._running = True
                    while not self._stop_event.is_set():
                        settings = self._get_settings()
                        if (
                            not getattr(settings, "jarvis_enabled", True)
                            or not getattr(settings, "wake_word_enabled", True)
                            or self._paused.is_set()
                        ):
                            break
                        wanted_model = getattr(settings, "wake_word_model", "HEY_JARVIS")
                        if wanted_model != self._active_model_key:
                            oww, threshold, strong_threshold = self._ensure_model(wanted_model)

                        data, _ = stream.read(CHUNK_SAMPLES)
                        pcm = data[:, 0]
                        self._push_ring(pcm)
                        score = oww.process_pcm16_chunk(pcm)
                        if score < 0.0:
                            continue

                        if score >= strong_threshold:
                            self._consecutive_hits = 2
                        elif score >= threshold:
                            self._consecutive_hits += 1
                        else:
                            self._consecutive_hits = 0

                        now = time.monotonic()
                        if self._consecutive_hits >= 2 and (now - self._last_trigger_ts) > 2.2:
                            self._consecutive_hits = 0
                            clip = self._snapshot_ring()
                            peak_rms = float(np.sqrt(np.mean(clip[-SAMPLE_RATE_HZ:].astype(np.float64) ** 2))) / 32768.0

                            # Optional SpeakerNet Voiceprint Lock check
                            if getattr(settings, "voiceprint_lock_enabled", False):
                                enrolled = SpeakerVoiceprintEngine.parse_voiceprints(
                                    getattr(settings, "enrolled_voiceprints_json", "")
                                )
                                if enrolled:
                                    vp = self.get_voiceprint_engine()
                                    sim = vp.verify(clip, enrolled)
                                    sens = getattr(settings, "voiceprint_sensitivity", "BALANCED")
                                    min_sim = VOICEPRINT_THRESHOLDS.get(sens, 0.50)
                                    if sim < min_sim:
                                        log.info("Voiceprint rejected wake (sim=%.3f < %.2f)", sim, min_sim)
                                        self._last_trigger_ts = now - 1.2
                                        if self._on_rejected_voiceprint:
                                            self._on_rejected_voiceprint(sim)
                                        continue
                                    log.info("Voiceprint verified (sim=%.3f >= %.2f)", sim, min_sim)

                            self._last_trigger_ts = now
                            oww.reset()
                            self._paused.set()  # Pause immediately until capture/turn finishes
                            self._on_wake(score, peak_rms)
                            break
            except Exception as exc:
                self._running = False
                self._last_error = str(exc)
                log.warning("WakeWord stream error: %s", exc)
                time.sleep(1.5)
        self._running = False
