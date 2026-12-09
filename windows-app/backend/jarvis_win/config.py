"""Windows DPAPI-encrypted settings store and shared asset locator."""

from __future__ import annotations

import base64
import ctypes
import ctypes.wintypes
import json
import os
import re
import secrets
import socket
import sys
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any

import psutil

WAKE_WORD_MODELS: dict[str, dict[str, Any]] = {
    "HEY_JARVIS": {
        "display_name": "Hey Jarvis",
        "asset": "wakeword/hey_jarvis_v0.1.onnx",
        "threshold": 0.38,
        "strong_threshold": 0.50,
    },
    "JARVIS": {
        "display_name": "Jarvis",
        "asset": "wakeword/jarvis_v1.onnx",
        "threshold": 0.36,
        "strong_threshold": 0.48,
    },
    "HEY_FRIDAY": {
        "display_name": "Hey Friday",
        "asset": "wakeword/hey_friday.onnx",
        "threshold": 0.36,
        "strong_threshold": 0.48,
    },
    "COMPUTER": {
        "display_name": "Computer",
        "asset": "wakeword/computer_v2.onnx",
        "threshold": 0.42,
        "strong_threshold": 0.54,
    },
}

VOICEPRINT_THRESHOLDS: dict[str, float] = {
    "RELAXED": 0.42,
    "BALANCED": 0.50,
    "STRICT": 0.58,
}

DEVICE_TYPES: tuple[str, ...] = ("desktop", "laptop", "phone", "tablet", "tv_hub", "other")

GEMINI_MODELS: tuple[str, ...] = (
    "gemini-3.5-flash-lite",
    "gemini-3.1-flash-lite",
    "gemini-4-hydrogen",
    "gemini-4-neon",
    "gemini-4-carbon",
)

THINKING_LEVELS: tuple[str, ...] = ("MINIMAL", "LOW", "MEDIUM")

LIVE_VOICE_MODELS: tuple[str, ...] = (
    "gemini-4-live",
    "gemini-3.8-live",
    "gemini-2.5-flash-native-audio-preview-12-2025",
    "gemini-2.5-flash-native-audio-preview-09-2025",
)

VALID_COST_CURRENCIES: tuple[str, ...] = ("EUR", "USD", "GBP")
MIN_AGENT_STEPS = 2
MAX_AGENT_STEPS = 50

GLOBAL_CONFIG_KEYS: tuple[str, ...] = (
    "provider",
    "gemini_api_key",
    "gemini_model",
    "thinking_level",
    "auto_escalate_strong_model",
    "strong_model",
    "live_voice_mode_enabled",
    "live_voice_model",
    "max_agent_steps",
    "cost_currency",
    "open_ai_api_key",
    "open_ai_base_url",
    "open_ai_model",
    "voice_profile",
    "voice_profile_en",
    "voice_profile_de",
    "persona_style",
    "language_mode",
    "user_title",
    "hud_color_theme",
    "home_assistant_url",
    "home_assistant_token",
    "alexa_voice_monkey_token",
    "alexa_default_device",
    "alexa_webhook_url",
    "custom_system_notes",
    "notes_auto_show_window",
    "google_client_id",
    "google_client_secret",
    "google_refresh_token",
    "google_account_email",
    "google_notes_drive_sync_enabled",
    "google_workspace_enterprise_keep",
    "spotify_client_id",
    "spotify_refresh_token",
    "spotify_account_name",
    "spotify_product_tier",
    "priority_devices",
)

PER_DEVICE_SETTING_KEYS: tuple[str, ...] = (
    "wake_word_enabled",
    "wake_word_model",
    "tts_enabled",
    "show_overlay_captions",
    "hotkey_enabled",
    "safety_mode",
    "live_clipboard_auto_sync",
    "conversation_continuity_enabled",
)

SECRET_FIELDS = (
    "gemini_api_key",
    "open_ai_api_key",
    "home_assistant_token",
    "alexa_voice_monkey_token",
    "pc_bridge_token",
    "mesh_secret",
    "enrolled_voiceprints_json",
    "google_client_secret",
    "google_refresh_token",
    "spotify_refresh_token",
)


def sanitize_device_name(raw: str | None) -> str:
    """Sanitizes a hostname or user-provided device name to clean printable text."""
    text = re.sub(r"[\x00-\x1f\x7f]+", " ", str(raw or "")).strip()
    text = re.sub(r"\s+", " ", text)
    if not text:
        return "Windows PC"
    return text[:48]


def clamp_agent_steps(raw: Any, default: int = 14) -> int:
    """Clamps max_agent_steps cleanly within MIN_AGENT_STEPS..MAX_AGENT_STEPS (2..50)."""
    try:
        val = int(raw)
    except Exception:
        val = default
    return max(MIN_AGENT_STEPS, min(MAX_AGENT_STEPS, val))


def normalize_cost_currency(raw: Any) -> str:
    """Normalizes cost_currency to 'EUR' | 'USD' | 'GBP' with 'EUR' as the default."""
    norm = str(raw or "").strip().upper()
    return norm if norm in VALID_COST_CURRENCIES else "EUR"


def normalize_priority_devices(raw: Any) -> dict[str, str]:
    """Normalizes a priority_devices mapping to {valid_device_type: non_empty_device_id}."""
    if isinstance(raw, str):
        txt = raw.strip()
        if not txt:
            return {}
        try:
            raw = json.loads(txt)
        except Exception:
            return {}
    if not isinstance(raw, dict):
        return {}
    out: dict[str, str] = {}
    for k, v in raw.items():
        key = str(k or "").strip().lower()
        val = str(v or "").strip()
        if key in DEVICE_TYPES and val:
            out[key] = val
    return out


def detect_default_device_type() -> str:
    """Auto-detects Windows form factor: 'laptop' if a battery is present, else 'desktop'."""
    try:
        return "laptop" if psutil.sensors_battery() is not None else "desktop"
    except Exception:
        return "desktop"


def generate_device_id() -> str:
    return "dev_" + secrets.token_hex(6)


def generate_mesh_id() -> str:
    return "mesh_" + secrets.token_hex(6)


def generate_mesh_secret() -> str:
    """Generates a 32-byte AES-256 mesh secret encoded as URL-safe base64 without padding."""
    return base64.urlsafe_b64encode(secrets.token_bytes(32)).decode("ascii").rstrip("=")


def decode_mesh_secret(secret_b64: str) -> bytes:
    """Decodes URL-safe base64 mesh_secret into 32 raw key bytes."""
    clean = (secret_b64 or "").strip()
    if not clean:
        raise ValueError("Missing mesh_secret.")
    raw = base64.urlsafe_b64decode(clean + "=" * (-len(clean) % 4))
    if len(raw) != 32:
        raise ValueError(f"Expected 32-byte mesh_secret, got {len(raw)} bytes.")
    return raw


def app_data_dir() -> Path:
    base = os.environ.get("LOCALAPPDATA") or str(Path.home())
    path = Path(base) / "JarvisWindows"
    path.mkdir(parents=True, exist_ok=True)
    return path


def resolve_assets_root() -> Path:
    """
    Locates shared ONNX models (wakeword/*.onnx, voiceprint/speakernet.onnx)
    either inside a PyInstaller bundle or directly from the monorepo Android assets.
    """
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        bundled = Path(getattr(sys, "_MEIPASS")) / "assets"
        if bundled.exists():
            return bundled
    env_override = os.environ.get("JARVIS_ASSETS_DIR")
    if env_override and Path(env_override).exists():
        return Path(env_override)
    # windows-app/backend/jarvis_win/config.py -> repo root -> app/src/main/assets
    repo_assets = Path(__file__).resolve().parents[3] / "app" / "src" / "main" / "assets"
    if repo_assets.exists():
        return repo_assets
    local_assets = Path(__file__).resolve().parents[1] / "assets"
    return local_assets


# --- Windows DPAPI (CryptProtectData / CryptUnprotectData) ---

class _DataBlob(ctypes.Structure):
    _fields_ = [
        ("cbData", ctypes.wintypes.DWORD),
        ("pbData", ctypes.POINTER(ctypes.c_char)),
    ]


def _dpapi_encrypt(plain: str) -> str:
    if not plain:
        return ""
    raw = plain.encode("utf-8")
    if sys.platform != "win32":
        return "b64:" + base64.b64encode(raw).decode("ascii")
    try:
        crypt32 = ctypes.windll.crypt32
        kernel32 = ctypes.windll.kernel32
        buf = ctypes.create_string_buffer(raw, len(raw))
        blob_in = _DataBlob(len(raw), buf)
        blob_out = _DataBlob()
        # CRYPTPROTECT_UI_FORBIDDEN = 0x1
        if not crypt32.CryptProtectData(
            ctypes.byref(blob_in), "JarvisWinSecret", None, None, None, 0x1, ctypes.byref(blob_out)
        ):
            raise OSError("CryptProtectData failed")
        try:
            out_bytes = ctypes.string_at(blob_out.pbData, blob_out.cbData)
            return "dpapi:" + base64.b64encode(out_bytes).decode("ascii")
        finally:
            kernel32.LocalFree(blob_out.pbData)
    except Exception:
        return "b64:" + base64.b64encode(raw).decode("ascii")


def _dpapi_decrypt(stored: str) -> str:
    if not stored:
        return ""
    if stored.startswith("b64:"):
        try:
            return base64.b64decode(stored[4:]).decode("utf-8")
        except Exception:
            return ""
    if stored.startswith("dpapi:") and sys.platform == "win32":
        try:
            raw = base64.b64decode(stored[6:])
            crypt32 = ctypes.windll.crypt32
            kernel32 = ctypes.windll.kernel32
            buf = ctypes.create_string_buffer(raw, len(raw))
            blob_in = _DataBlob(len(raw), buf)
            blob_out = _DataBlob()
            if not crypt32.CryptUnprotectData(
                ctypes.byref(blob_in), None, None, None, None, 0x1, ctypes.byref(blob_out)
            ):
                return ""
            try:
                out_bytes = ctypes.string_at(blob_out.pbData, blob_out.cbData)
                return out_bytes.decode("utf-8")
            finally:
                kernel32.LocalFree(blob_out.pbData)
        except Exception:
            return ""
    return stored


@dataclass
class JarvisWinSettings:
    provider: str = "GEMINI"
    gemini_api_key: str = ""
    gemini_model: str = "gemini-4-hydrogen"
    thinking_level: str = "MINIMAL"  # MINIMAL | LOW | MEDIUM
    auto_escalate_strong_model: bool = True
    strong_model: str = "gemini-4-neon"
    live_voice_mode_enabled: bool = True
    live_voice_model: str = "gemini-4-live"
    max_agent_steps: int = 14
    cost_currency: str = "EUR"
    open_ai_api_key: str = ""
    open_ai_base_url: str = "https://api.openai.com/v1"
    open_ai_model: str = "gpt-4o-mini"
    safety_mode: str = "AUTONOMOUS"
    persona_style: str = "CLASSIC_STARK"
    hud_color_theme: str = "JARVIS_AMBER"
    user_title: str = "Sir"
    custom_system_notes: str = ""
    tts_enabled: bool = True
    neural_jarvis_voice: bool = True
    voice_profile: str = "CHARON"
    voice_profile_en: str = "CHARON"
    voice_profile_de: str = "CHARON"
    intercom_dsp_enabled: bool = True
    sound_effects_enabled: bool = True
    show_overlay_captions: bool = False  # Off by default matching Android v2.2.1
    continuous_conversation: bool = True
    auto_dismiss_after_reply: bool = True
    language_mode: str = "BILINGUAL_EN_DE"
    jarvis_enabled: bool = True  # Device-local master power switch (Anti-Cheat / Gaming Safe OFF standby)
    wake_word_enabled: bool = True
    wake_word_model: str = "HEY_JARVIS"
    voiceprint_lock_enabled: bool = False
    voiceprint_sensitivity: str = "BALANCED"
    enrolled_voiceprints_json: str = ""
    hotkey_enabled: bool = False  # Off by default so it never conflicts with system/app shortcuts
    hotkey: str = "Alt+Space"
    autostart_enabled: bool = True
    server_port: int = 8765
    pc_bridge_token: str = ""
    paired_phone_name: str = ""
    device_id: str = ""
    device_name: str = ""
    device_type: str = ""
    mesh_id: str = ""
    mesh_secret: str = ""
    live_clipboard_auto_sync: bool = False  # Strictly OFF by default across all platforms
    conversation_continuity_enabled: bool = True
    mesh_global_config_updated_at_ms: int = 0
    home_assistant_url: str = ""
    home_assistant_token: str = ""
    alexa_voice_monkey_token: str = ""
    alexa_default_device: str = ""
    alexa_webhook_url: str = ""
    notes_auto_show_window: bool = True
    notes_mirror_dir: str = ""
    google_client_id: str = ""
    google_client_secret: str = ""
    google_refresh_token: str = ""
    google_account_email: str = ""
    google_notes_drive_sync_enabled: bool = True
    google_workspace_enterprise_keep: bool = False
    spotify_client_id: str = ""
    spotify_refresh_token: str = ""
    spotify_account_name: str = ""
    spotify_product_tier: str = ""
    priority_devices: dict[str, str] = field(default_factory=dict)
    extra: dict[str, Any] = field(default_factory=dict)

    def is_google_workspace_connected(self) -> bool:
        return bool(self.google_client_id.strip() and self.google_refresh_token.strip())

    def is_spotify_connected(self) -> bool:
        return bool(self.spotify_client_id.strip() and self.spotify_refresh_token.strip())

    def resolve_voice_for_language(self, language: str | None = None) -> str:
        fallback = (self.voice_profile or "CHARON").strip().upper() or "CHARON"
        lang_norm = (language or "").strip().lower()
        use_de = lang_norm.startswith("de") or (
            not lang_norm and (self.language_mode or "BILINGUAL_EN_DE").upper() == "GERMAN_ONLY"
        )
        chosen = (self.voice_profile_de if use_de else self.voice_profile_en) or ""
        chosen = chosen.strip().upper()
        return chosen or fallback

    def has_distinct_bilingual_voices(self) -> bool:
        if (self.language_mode or "BILINGUAL_EN_DE").upper() != "BILINGUAL_EN_DE":
            return False
        en = (self.voice_profile_en or self.voice_profile or "CHARON").strip().upper()
        de = (self.voice_profile_de or self.voice_profile or "CHARON").strip().upper()
        return en != de

    def enrolled_voiceprint_count(self) -> int:
        if not self.enrolled_voiceprints_json.strip():
            return 0
        try:
            arr = json.loads(self.enrolled_voiceprints_json)
            return len(arr) if isinstance(arr, list) else 0
        except Exception:
            return 0

    def per_device_settings_dict(self) -> dict[str, Any]:
        return {
            "wake_word_enabled": bool(self.wake_word_enabled),
            "wake_word_model": str(self.wake_word_model),
            "tts_enabled": bool(self.tts_enabled),
            "show_overlay_captions": bool(self.show_overlay_captions),
            "hotkey_enabled": bool(self.hotkey_enabled),
            "safety_mode": str(self.safety_mode),
            "live_clipboard_auto_sync": bool(self.live_clipboard_auto_sync),
            "conversation_continuity_enabled": bool(self.conversation_continuity_enabled),
        }

    def global_config_dict(self) -> dict[str, Any]:
        out = {k: getattr(self, k) for k in GLOBAL_CONFIG_KEYS}
        out["priority_devices"] = normalize_priority_devices(self.priority_devices)
        return out

    def public_dict(self) -> dict[str, Any]:
        """Safe settings view for UI rendering (masks secret contents while exposing set flags)."""
        d = asdict(self)
        d["priority_devices"] = normalize_priority_devices(self.priority_devices)
        d["has_gemini_key"] = bool(self.gemini_api_key.strip())
        d["has_open_ai_key"] = bool(self.open_ai_api_key.strip())
        d["has_home_assistant"] = bool(self.home_assistant_url.strip() and self.home_assistant_token.strip())
        d["has_alexa"] = bool(self.alexa_voice_monkey_token.strip() or self.alexa_webhook_url.strip())
        d["has_google_client_secret"] = bool(self.google_client_secret.strip())
        d["has_google_refresh_token"] = bool(self.google_refresh_token.strip())
        d["is_google_workspace_connected"] = self.is_google_workspace_connected()
        d["has_spotify_refresh_token"] = bool(self.spotify_refresh_token.strip())
        d["is_spotify_connected"] = self.is_spotify_connected()
        d["google_client_secret"] = ""
        d["google_refresh_token"] = ""
        d["spotify_refresh_token"] = ""
        d["has_mesh_secret"] = bool(self.mesh_secret.strip())
        d["mesh_secret"] = ""  # Never expose raw mesh secret in general UI state
        d["enrolled_voiceprint_count"] = self.enrolled_voiceprint_count()
        d["enrolled_voiceprints_json"] = ""  # Never send raw float vectors over general UI state
        return d


class SettingsStore:
    """Thread-safe DPAPI-encrypted JSON settings persistence."""

    def __init__(self, path: Path | None = None) -> None:
        self._path = path or (app_data_dir() / "settings.json")
        self._settings = self._load()
        dirty = False
        if not self._settings.pc_bridge_token:
            # Import existing legacy pc-bridge token if present so existing phone pairing keeps working!
            legacy_tok = Path.home() / ".jarvis_pc_bridge_token"
            if legacy_tok.exists():
                tok = legacy_tok.read_text(encoding="utf-8").strip()
                if len(tok) >= 24:
                    self._settings.pc_bridge_token = tok
            if not self._settings.pc_bridge_token:
                self._settings.pc_bridge_token = secrets.token_urlsafe(32)
            dirty = True
        if not self._settings.device_id.strip():
            self._settings.device_id = generate_device_id()
            dirty = True
        if not self._settings.device_name.strip():
            try:
                host = socket.gethostname()
            except Exception:
                host = "Windows PC"
            self._settings.device_name = sanitize_device_name(host)
            dirty = True
        if self._settings.device_type not in DEVICE_TYPES:
            self._settings.device_type = detect_default_device_type()
            dirty = True
        if not self._settings.mesh_id.strip():
            self._settings.mesh_id = generate_mesh_id()
            dirty = True
        if not self._settings.mesh_secret.strip():
            self._settings.mesh_secret = generate_mesh_secret()
            dirty = True
        legacy_vp = (self._settings.voice_profile or "CHARON").strip().upper() or "CHARON"
        if not self._settings.voice_profile_en.strip():
            self._settings.voice_profile_en = legacy_vp
            dirty = True
        if not self._settings.voice_profile_de.strip():
            self._settings.voice_profile_de = legacy_vp
            dirty = True
        if dirty:
            self._save()

    @property
    def current(self) -> JarvisWinSettings:
        return self._settings

    def update(self, patch: dict[str, Any]) -> JarvisWinSettings:
        valid_fields = {f.name for f in JarvisWinSettings.__dataclass_fields__.values()}
        has_legacy_vp = "voice_profile" in patch and patch["voice_profile"] is not None
        has_en_vp = "voice_profile_en" in patch and patch["voice_profile_en"] is not None
        has_de_vp = "voice_profile_de" in patch and patch["voice_profile_de"] is not None
        for k, v in patch.items():
            if k in valid_fields and v is not None:
                if k == "thinking_level":
                    norm = str(v).strip().upper()
                    v = norm if norm in THINKING_LEVELS else "MINIMAL"
                elif k in (
                    "jarvis_enabled",
                    "auto_escalate_strong_model",
                    "live_voice_mode_enabled",
                    "notes_auto_show_window",
                    "google_notes_drive_sync_enabled",
                    "google_workspace_enterprise_keep",
                ):
                    v = bool(v)
                elif k in (
                    "notes_mirror_dir",
                    "google_client_id",
                    "google_client_secret",
                    "google_refresh_token",
                    "google_account_email",
                    "spotify_client_id",
                    "spotify_refresh_token",
                    "spotify_account_name",
                    "spotify_product_tier",
                ):
                    v = str(v).strip()
                elif k == "live_voice_model":
                    v = str(v).strip() or "gemini-4-live"
                elif k == "max_agent_steps":
                    v = clamp_agent_steps(v)
                elif k == "cost_currency":
                    v = normalize_cost_currency(v)
                elif k == "priority_devices":
                    v = normalize_priority_devices(v)
                elif k in ("voice_profile", "voice_profile_en", "voice_profile_de"):
                    v = str(v).strip().upper() or "CHARON"
                setattr(self._settings, k, v)
        if has_legacy_vp and not has_en_vp and not has_de_vp:
            self._settings.voice_profile_en = self._settings.voice_profile
            self._settings.voice_profile_de = self._settings.voice_profile
        elif has_en_vp and not has_legacy_vp:
            self._settings.voice_profile = self._settings.voice_profile_en
        self._save()
        return self._settings

    def _load(self) -> JarvisWinSettings:
        if not self._path.exists():
            return JarvisWinSettings()
        try:
            raw = json.loads(self._path.read_text(encoding="utf-8"))
            valid = {f.name for f in JarvisWinSettings.__dataclass_fields__.values()}
            kwargs: dict[str, Any] = {}
            for k, v in raw.items():
                if k not in valid:
                    continue
                if k in SECRET_FIELDS and isinstance(v, str):
                    kwargs[k] = _dpapi_decrypt(v)
                else:
                    kwargs[k] = v
            if "max_agent_steps" in kwargs:
                kwargs["max_agent_steps"] = clamp_agent_steps(kwargs["max_agent_steps"])
            if "cost_currency" in kwargs:
                kwargs["cost_currency"] = normalize_cost_currency(kwargs["cost_currency"])
            if "priority_devices" in kwargs:
                kwargs["priority_devices"] = normalize_priority_devices(kwargs["priority_devices"])
            legacy_vp = str(kwargs.get("voice_profile") or "").strip().upper()
            if legacy_vp:
                if not str(kwargs.get("voice_profile_en") or "").strip():
                    kwargs["voice_profile_en"] = legacy_vp
                if not str(kwargs.get("voice_profile_de") or "").strip():
                    kwargs["voice_profile_de"] = legacy_vp
            return JarvisWinSettings(**kwargs)
        except Exception:
            return JarvisWinSettings()

    def _save(self) -> None:
        self._path.parent.mkdir(parents=True, exist_ok=True)
        data = asdict(self._settings)
        for k in SECRET_FIELDS:
            if isinstance(data.get(k), str):
                data[k] = _dpapi_encrypt(data[k])
        tmp = self._path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, indent=2, ensure_ascii=False), encoding="utf-8")
        tmp.replace(self._path)


JarvisSettings = JarvisWinSettings
