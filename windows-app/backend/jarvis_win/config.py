"""Windows DPAPI-encrypted settings store and shared asset locator."""

from __future__ import annotations

import base64
import ctypes
import ctypes.wintypes
import json
import os
import secrets
import sys
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any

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

SECRET_FIELDS = (
    "gemini_api_key",
    "open_ai_api_key",
    "home_assistant_token",
    "alexa_voice_monkey_token",
    "pc_bridge_token",
    "enrolled_voiceprints_json",
)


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
    intercom_dsp_enabled: bool = True
    sound_effects_enabled: bool = True
    show_overlay_captions: bool = False  # Off by default matching Android v2.2.1
    continuous_conversation: bool = True
    auto_dismiss_after_reply: bool = True
    language_mode: str = "BILINGUAL_EN_DE"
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
    home_assistant_url: str = ""
    home_assistant_token: str = ""
    alexa_voice_monkey_token: str = ""
    alexa_default_device: str = ""
    alexa_webhook_url: str = ""
    extra: dict[str, Any] = field(default_factory=dict)

    def enrolled_voiceprint_count(self) -> int:
        if not self.enrolled_voiceprints_json.strip():
            return 0
        try:
            arr = json.loads(self.enrolled_voiceprints_json)
            return len(arr) if isinstance(arr, list) else 0
        except Exception:
            return 0

    def public_dict(self) -> dict[str, Any]:
        """Safe settings view for UI rendering (masks secret contents while exposing set flags)."""
        d = asdict(self)
        d["has_gemini_key"] = bool(self.gemini_api_key.strip())
        d["has_home_assistant"] = bool(self.home_assistant_url.strip() and self.home_assistant_token.strip())
        d["has_alexa"] = bool(self.alexa_voice_monkey_token.strip() or self.alexa_webhook_url.strip())
        d["enrolled_voiceprint_count"] = self.enrolled_voiceprint_count()
        d["enrolled_voiceprints_json"] = ""  # Never send raw float vectors over general UI state
        return d


class SettingsStore:
    """Thread-safe DPAPI-encrypted JSON settings persistence."""

    def __init__(self, path: Path | None = None) -> None:
        self._path = path or (app_data_dir() / "settings.json")
        self._settings = self._load()
        if not self._settings.pc_bridge_token:
            # Import existing legacy pc-bridge token if present so existing phone pairing keeps working!
            legacy_tok = Path.home() / ".jarvis_pc_bridge_token"
            if legacy_tok.exists():
                tok = legacy_tok.read_text(encoding="utf-8").strip()
                if len(tok) >= 24:
                    self._settings.pc_bridge_token = tok
            if not self._settings.pc_bridge_token:
                self._settings.pc_bridge_token = secrets.token_urlsafe(32)
            self._save()

    @property
    def current(self) -> JarvisWinSettings:
        return self._settings

    def update(self, patch: dict[str, Any]) -> JarvisWinSettings:
        valid_fields = {f.name for f in JarvisWinSettings.__dataclass_fields__.values()}
        for k, v in patch.items():
            if k in valid_fields and v is not None:
                setattr(self._settings, k, v)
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
