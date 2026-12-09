"""
J.A.R.V.I.S. Unified N-Device Mesh Hub (v5.0.0):
  - Dual mDNS advertisement & peer discovery (_jarvis-mesh._tcp.local. + _jarvis-link._tcp.local.)
  - LAN + Tailscale/VPN (100.64.0.0/10) multi-endpoint auto-detection
  - Universal 1-Scan QR Pairing (jarvis-mesh://v2 + legacy jarvis-pair://v1) & bidirectional AES-256-GCM bootstrap
  - Loop-free N-device WebSocket mesh routing (/ws/mesh + legacy /ws/phone + outbound peer client loops)
  - Encrypted CRDT mesh_global_config & per-device profile/settings synchronization
  - Targeted multi-hop relay routing by device_id, display_name, device_type, 'self', 'others', or 'all'
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import inspect
import io
import ipaddress
import json
import logging
import secrets
import socket
import time
import urllib.parse
import uuid
from dataclasses import dataclass
from typing import Any, Awaitable, Callable

import httpx
import psutil
import qrcode
import qrcode.image.svg
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from fastapi import WebSocket

from .. import __version__
from ..config import (
    DEVICE_TYPES,
    GLOBAL_CONFIG_KEYS,
    PER_DEVICE_SETTING_KEYS,
    SECRET_FIELDS,
    SettingsStore,
    decode_mesh_secret,
    generate_mesh_id,
    generate_mesh_secret,
    normalize_priority_devices,
    sanitize_device_name,
)
from .arbitration import WakeArbitrator, WakeClaim
from .sync_engine import SyncEngine

log = logging.getLogger("jarvis.link")

SERVICE_TYPE = "_jarvis-link._tcp.local."
MESH_SERVICE_TYPE = "_jarvis-mesh._tcp.local."
WINDOWS_CAPABILITIES: list[str] = [
    "screen_vision",
    "multi_camera",
    "mouse_keyboard_pilot",
    "powershell",
    "apps_windows",
    "clipboard",
    "tts_neural",
    "local_host",
]

_CGNAT_NET = ipaddress.IPv4Network("100.64.0.0/10")
_VPN_IFACE_HINTS = ("tailscale", "wireguard", "wg", "tun", "tap", "vpn", "zerotier")
_SEEN_MSG_TTL_SEC = 60.0
_FORWARD_RELAY_TTL_SEC = 90.0


def detect_lan_ipv4() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.connect(("8.8.8.8", 80))
            ip = s.getsockname()[0]
            if ip and not ip.startswith("127."):
                return ip
        finally:
            s.close()
    except Exception:
        pass
    try:
        ip = socket.gethostbyname(socket.gethostname())
        if ip and not ip.startswith("127."):
            return ip
    except Exception:
        pass
    return "127.0.0.1"


def detect_vpn_ipv4s() -> list[str]:
    """Detects active Tailscale / CGNAT (100.64.0.0/10) or VPN interface IPv4 addresses."""
    found: list[str] = []
    try:
        stats = psutil.net_if_stats()
        addrs = psutil.net_if_addrs()
        for iface, iface_addrs in addrs.items():
            st = stats.get(iface)
            if st is not None and not st.isup:
                continue
            low_name = iface.lower()
            is_vpn_iface = any(h in low_name for h in _VPN_IFACE_HINTS)
            for a in iface_addrs:
                if a.family != socket.AF_INET:
                    continue
                ip_str = (a.address or "").strip()
                try:
                    ip_obj = ipaddress.IPv4Address(ip_str)
                except ValueError:
                    continue
                if ip_obj.is_loopback or ip_obj.is_link_local or ip_obj.is_unspecified:
                    continue
                if ip_obj in _CGNAT_NET or is_vpn_iface:
                    if ip_str not in found:
                        found.append(ip_str)
    except Exception:
        pass
    return found


def detect_lan_ipv4s() -> list[str]:
    """Detects active non-loopback, non-VPN LAN IPv4 addresses (primary first)."""
    vpn_set = set(detect_vpn_ipv4s())
    found: list[str] = []
    primary = detect_lan_ipv4()
    if primary and primary != "127.0.0.1" and primary not in vpn_set:
        found.append(primary)
    try:
        stats = psutil.net_if_stats()
        addrs = psutil.net_if_addrs()
        for iface, iface_addrs in addrs.items():
            st = stats.get(iface)
            if st is not None and not st.isup:
                continue
            for a in iface_addrs:
                if a.family != socket.AF_INET:
                    continue
                ip_str = (a.address or "").strip()
                if ip_str in vpn_set or ip_str in found:
                    continue
                try:
                    ip_obj = ipaddress.IPv4Address(ip_str)
                except ValueError:
                    continue
                if ip_obj.is_loopback or ip_obj.is_link_local or ip_obj.is_unspecified or ip_obj in _CGNAT_NET:
                    continue
                if ip_obj.is_private:
                    found.append(ip_str)
    except Exception:
        pass
    if not found and primary:
        found.append(primary)
    return found


@dataclass
class PairingSession:
    ephemeral_key_bytes: bytes
    ephemeral_key_b64: str
    expires_at: float
    pc_id: str


def decrypt_bootstrap_bundle(ek_bytes: bytes, iv_b64: str, ciphertext_b64: str) -> dict[str, Any]:
    """Decrypts an AES-256-GCM bootstrap bundle uploaded by a joining mesh peer after QR scan."""
    iv = base64.urlsafe_b64decode(iv_b64 + "=" * (-len(iv_b64) % 4))
    ct = base64.urlsafe_b64decode(ciphertext_b64 + "=" * (-len(ciphertext_b64) % 4))
    plain = AESGCM(ek_bytes).decrypt(iv, ct, None)
    return json.loads(plain.decode("utf-8"))


def encrypt_bootstrap_bundle(ek_bytes: bytes, payload: dict[str, Any]) -> tuple[str, str]:
    """Encrypts a JSON payload using AES-256-GCM (12B random IV, tag appended, base64url no padding, zero AAD)."""
    iv = secrets.token_bytes(12)
    raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    ct = AESGCM(ek_bytes).encrypt(iv, raw, None)
    return (
        base64.urlsafe_b64encode(iv).decode("ascii").rstrip("="),
        base64.urlsafe_b64encode(ct).decode("ascii").rstrip("="),
    )


def encrypt_global_config(mesh_secret_b64: str, config_dict: dict[str, Any]) -> tuple[str, str]:
    """Encrypts mesh_global_config plaintext dictionary with the 32-byte mesh_secret (AES-256-GCM)."""
    key = decode_mesh_secret(mesh_secret_b64)
    return encrypt_bootstrap_bundle(key, config_dict)


def decrypt_global_config(mesh_secret_b64: str, iv_b64: str, ciphertext_b64: str) -> dict[str, Any]:
    """Decrypts mesh_global_config ciphertext with the 32-byte mesh_secret (AES-256-GCM)."""
    key = decode_mesh_secret(mesh_secret_b64)
    return decrypt_bootstrap_bundle(key, iv_b64, ciphertext_b64)


def parse_pairing_uri(uri: str) -> dict[str, Any]:
    """Parses both universal `jarvis-mesh://v2?...` and legacy `jarvis-pair://v1?...` pairing URIs."""
    clean = (uri or "").strip()
    parsed = urllib.parse.urlparse(clean)
    if parsed.scheme not in ("jarvis-mesh", "jarvis-pair"):
        raise ValueError("Unsupported pairing URI scheme. Expected jarvis-mesh://v2 or jarvis-pair://v1.")
    qs = urllib.parse.parse_qs(parsed.query, keep_blank_values=False)

    def _first(key: str, default: str = "") -> str:
        vals = qs.get(key)
        return vals[0].strip() if vals and vals[0] else default

    host = _first("host")
    vpn = _first("vpn")
    port_raw = _first("port", "8765")
    try:
        port = int(port_raw)
    except ValueError as exc:
        raise ValueError(f"Invalid port in pairing URI: {port_raw}") from exc
    tok = _first("tok")
    ek = _first("ek")
    if not (host or vpn):
        raise ValueError("Pairing URI is missing host/vpn address.")
    if not tok or not ek:
        raise ValueError("Pairing URI is missing authentication token or ephemeral key.")

    return {
        "scheme": parsed.scheme,
        "version": parsed.netloc or ("v2" if parsed.scheme == "jarvis-mesh" else "v1"),
        "host": host,
        "vpn": vpn,
        "port": port,
        "mdns": _first("mdns"),
        "tok": tok,
        "ek": ek,
        "mid": _first("mid"),
        "id": _first("id"),
        "name": _first("name") or _first("mdns") or host or "Mesh Host",
        "type": _first("type") or "desktop",
        "plat": _first("plat") or "unknown",
    }


def _normalize_device_type_hint(hint: str) -> str | None:
    low = hint.strip().lower()
    if low in DEVICE_TYPES:
        return low
    aliases = {
        "smartphone": "phone",
        "handy": "phone",
        "mobile": "phone",
        "cell": "phone",
        "iphone": "phone",
        "ipad": "tablet",
        "tab": "tablet",
        "notebook": "laptop",
        "macbook": "laptop",
        "workstation": "desktop",
        "tv": "tv_hub",
        "hub": "tv_hub",
    }
    return aliases.get(low)


_PLURAL_CATEGORY_MAP: dict[str, str] = {
    "all phones": "phone",
    "phones": "phone",
    "every phone": "phone",
    "all mobiles": "phone",
    "mobiles": "phone",
    "alle handys": "phone",
    "handys": "phone",
    "all smartphones": "phone",
    "smartphones": "phone",
    "all iphones": "phone",
    "iphones": "phone",
    "all tablets": "tablet",
    "tablets": "tablet",
    "every tablet": "tablet",
    "all ipads": "tablet",
    "ipads": "tablet",
    "alle tablets": "tablet",
    "all pcs": "pc",
    "pcs": "pc",
    "every pc": "pc",
    "all computers": "pc",
    "computers": "pc",
    "all desktops": "desktop",
    "desktops": "desktop",
    "alle pcs": "pc",
    "alle computer": "pc",
    "all laptops": "laptop",
    "laptops": "laptop",
    "every laptop": "laptop",
    "alle laptops": "laptop",
    "all tvs": "tv_hub",
    "tvs": "tv_hub",
    "every tv": "tv_hub",
    "all tv_hubs": "tv_hub",
    "tv_hubs": "tv_hub",
    "alle tvs": "tv_hub",
}

_SINGULAR_MODIFIER_PREFIXES: tuple[str, ...] = (
    "my ",
    "the ",
    "mein ",
    "meine ",
    "meinen ",
    "meinem ",
    "priority ",
    "primary ",
    "default ",
    "preferred ",
    "haupt ",
    "haupt-",
)

_SINGULAR_CATEGORY_TOKENS: frozenset[str] = frozenset(
    {
        "phone",
        "mobile",
        "handy",
        "smartphone",
        "cell",
        "iphone",
        "android",
        "tablet",
        "ipad",
        "tab",
        "pc",
        "computer",
        "windows",
        "desktop",
        "workstation",
        "laptop",
        "notebook",
        "macbook",
        "tv",
        "tv_hub",
        "hub",
        "other",
    }
)


def _strip_target_modifiers(low: str) -> str:
    """Strips leading English/German possessives & priority modifiers cleanly for singular category matching."""
    cur = low.strip()
    changed = True
    while changed and cur:
        changed = False
        for pref in _SINGULAR_MODIFIER_PREFIXES:
            if cur.startswith(pref):
                rest = cur[len(pref) :].strip()
                if rest:
                    cur = rest
                    changed = True
                    break
    if cur.startswith("haupt") and len(cur) > 5:
        tail = cur[5:].lstrip("-_ ")
        if tail in _SINGULAR_CATEGORY_TOKENS:
            return tail
    return cur


def compute_clipboard_sha256(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _http_to_ws_mesh_url(base_url: str) -> str:
    clean = (base_url or "").strip().rstrip("/")
    if not clean:
        return ""
    if clean.startswith(("ws://", "wss://")):
        return clean if clean.endswith("/ws/mesh") or clean.endswith("/ws/phone") else clean + "/ws/mesh"
    if clean.startswith("https://"):
        return "wss://" + clean[len("https://"):] + "/ws/mesh"
    if clean.startswith("http://"):
        return "ws://" + clean[len("http://"):] + "/ws/mesh"
    return f"ws://{clean}/ws/mesh"


class PhoneLinkHub:
    def __init__(
        self,
        settings_store: SettingsStore,
        sync_engine: SyncEngine,
        arbitrator: WakeArbitrator,
        emit_ui: Callable[[dict[str, Any]], Awaitable[None]],
        handle_remote_directive: Callable[[str], Awaitable[str]],
        handle_remote_action: Callable[[str, dict[str, Any]], Awaitable[tuple[bool, str]]],
        resolve_confirm: Callable[[str | None, bool], bool],
        handle_remote_confirm_prompt: Callable[[str, str, str], Awaitable[bool]] | None = None,
        handle_remote_cancel: Callable[[], Awaitable[None]] | None = None,
        handle_phone_notification: Callable[[str, str, str], Awaitable[None]] | None = None,
        handle_intercom: Callable[[str, str, bool], Awaitable[None]] | None = None,
        set_clipboard_fn: Callable[[str], bool] | None = None,
        local_tool_names_provider: Callable[[], list[str]] | None = None,
        list_local_tools: Callable[[str], tuple[str, list[dict[str, Any]]]] | None = None,
        handle_invoke_tool: Callable[..., Awaitable[tuple[bool, str, dict[str, Any] | None]]] | None = None,
        handle_confirm_action: Callable[[str, bool], Awaitable[tuple[bool, str, dict[str, Any] | None]]] | None = None,
    ) -> None:
        self._settings_store = settings_store
        self._sync = sync_engine
        self._arbitrator = arbitrator
        self._emit_ui = emit_ui
        self._handle_remote_directive = handle_remote_directive
        self._handle_remote_action = handle_remote_action
        self._resolve_confirm = resolve_confirm
        self._handle_remote_confirm_prompt = handle_remote_confirm_prompt
        self._handle_remote_cancel = handle_remote_cancel
        self._handle_phone_notification = handle_phone_notification
        self._handle_intercom = handle_intercom
        self._set_clipboard_fn = set_clipboard_fn
        self._local_tool_names_provider = local_tool_names_provider
        self._list_local_tools = list_local_tools
        self._handle_invoke_tool = handle_invoke_tool
        self._handle_confirm_action = handle_confirm_action
        self._orchestrator: Any = None

        self._companions: dict[Any, dict[str, Any]] = {}
        self._active_ws: Any = None
        self._pending_relays: dict[str, tuple[Any, asyncio.Future[tuple[bool, str, dict[str, Any] | None]]]] = {}
        self._pending_relay_activity: dict[str, float] = {}
        self._active_inbound_relay_ws: dict[str, Any] = {}
        self._forwarded_relays: dict[str, tuple[Any, float]] = {}
        self._seen_msg_ids: dict[str, float] = {}
        self._outbound_tasks: dict[str, asyncio.Task[Any]] = {}
        self._mdns_peer_urls: dict[str, str] = {}
        self._recent_mesh_clip_hashes: dict[str, float] = {}
        self._last_local_clip_hash: str = ""
        self._last_self_endpoints: tuple[list[str], list[str]] = ([], [])
        self._pairing: PairingSession | None = None
        self._zeroconf: Any = None
        self._zc_infos: list[Any] = []
        self._zc_browser: Any = None
        self._loop: asyncio.AbstractEventLoop | None = None
        self._pc_id = self._settings_store.current.device_id or f"pc_{uuid.getnode() & 0xFFFFFF:06x}"

        self._phone_status: dict[str, Any] = {
            "connected": False,
            "device_name": self._settings_store.current.paired_phone_name or "Companion",
            "battery_pct": None,
            "charging": None,
            "network": None,
            "upcoming_reminders": 0,
            "app_version": "",
            "last_seen_ms": 0,
            "companion_count": 0,
            "companions": [],
        }

        # Ensure self device record always exists in mesh_devices immediately on initialization
        self.publish_self_device(bump_updated_at=False)

    @property
    def self_device_id(self) -> str:
        return self._settings_store.current.device_id

    @property
    def self_mesh_id(self) -> str:
        return self._settings_store.current.mesh_id

    @property
    def _phone_ws(self) -> Any:
        return self._primary_ws()

    @property
    def is_phone_connected(self) -> bool:
        return bool(self._companions)

    @property
    def has_mesh_peers(self) -> bool:
        if self._companions:
            return True
        if self._settings_store.current.paired_phone_name.strip():
            return True
        peers = [d for d in self._sync.db.list_mesh_devices(include_revoked=False) if d["device_id"] != self.self_device_id]
        return bool(peers)

    @property
    def phone_status(self) -> dict[str, Any]:
        return dict(self._phone_status)

    def _primary_ws(self) -> Any:
        if not self._companions:
            return None
        prio = normalize_priority_devices(self._settings_store.current.priority_devices)
        prio_phone_id = prio.get("phone")
        if prio_phone_id:
            ws = self._find_socket_by_device_id(prio_phone_id)
            if ws is not None:
                return ws
        for cat in DEVICE_TYPES:
            pid = prio.get(cat)
            if pid and pid != prio_phone_id:
                ws = self._find_socket_by_device_id(pid)
                if ws is not None:
                    return ws
        if self._active_ws is not None and self._active_ws in self._companions:
            return self._active_ws
        return next(reversed(self._companions))

    # --- Loop-Free Message Deduplication & Envelope Helpers ---

    def _prune_seen_msg_ids(self, now: float) -> None:
        cutoff = now - _SEEN_MSG_TTL_SEC
        stale = [mid for mid, ts in self._seen_msg_ids.items() if ts < cutoff]
        for mid in stale:
            self._seen_msg_ids.pop(mid, None)
        f_cutoff = now - _FORWARD_RELAY_TTL_SEC
        f_stale = [rid for rid, (_ws, ts) in self._forwarded_relays.items() if ts < f_cutoff]
        for rid in f_stale:
            self._forwarded_relays.pop(rid, None)

    def _mark_and_check_seen(self, msg_id: str) -> bool:
        """Returns True if msg_id was already seen within 60s; otherwise marks seen and returns False."""
        now = time.monotonic()
        if len(self._seen_msg_ids) > 128:
            self._prune_seen_msg_ids(now)
        prev = self._seen_msg_ids.get(msg_id)
        if prev is not None and (now - prev) <= _SEEN_MSG_TTL_SEC:
            return True
        self._seen_msg_ids[msg_id] = now
        return False

    def _wrap_envelope(
        self,
        payload: dict[str, Any],
        to_device_id: str = "*",
        ttl: int = 3,
        msg_id: str | None = None,
    ) -> dict[str, Any]:
        env = dict(payload)
        mid = msg_id or str(env.get("msg_id") or f"m_{secrets.token_hex(6)}")
        env["msg_id"] = mid
        env.setdefault("mesh_id", self.self_mesh_id)
        env.setdefault("from_device_id", self.self_device_id)
        env.setdefault("to_device_id", to_device_id)
        env.setdefault("ttl", int(ttl))
        self._seen_msg_ids[mid] = time.monotonic()
        return env

    # --- Self Device & Encrypted Global Config Management ---

    def publish_self_device(self, bump_updated_at: bool = False) -> dict[str, Any]:
        """Publishes or refreshes this Windows host's record inside CRDT `mesh_devices`."""
        s = self._settings_store.current
        now_ms = int(time.time() * 1000)
        port = int(s.server_port or 8765)
        lan_urls = [f"http://{ip}:{port}" for ip in detect_lan_ipv4s()]
        vpn_urls = [f"http://{ip}:{port}" for ip in detect_vpn_ipv4s()]
        batt_pct: int | None = None
        charging: bool | None = None
        try:
            batt = psutil.sensors_battery()
            if batt is not None:
                batt_pct = int(round(batt.percent))
                charging = bool(batt.power_plugged)
        except Exception:
            pass

        existing = self._sync.db.get_mesh_device(s.device_id)
        prev_ts = int(existing.get("updated_at_ms") or 0) if existing else 0
        if bump_updated_at or prev_ts <= 0:
            updated_ts = max(now_ms, prev_ts + 1)
        else:
            updated_ts = prev_ts

        rec = {
            "device_id": s.device_id,
            "display_name": s.device_name or sanitize_device_name(socket.gethostname()),
            "device_type": s.device_type if s.device_type in DEVICE_TYPES else "desktop",
            "platform": "windows",
            "capabilities": list(WINDOWS_CAPABILITIES),
            "lan_urls": lan_urls,
            "vpn_urls": vpn_urls,
            "per_device_settings": s.per_device_settings_dict(),
            "battery_pct": batt_pct,
            "charging": charging,
            "app_version": __version__,
            "last_seen_ms": now_ms,
            "updated_at_ms": updated_ts,
            "revoked": 0,
        }
        self._last_self_endpoints = (list(lan_urls), list(vpn_urls))
        return self._sync.db.upsert_mesh_device(rec, force=True)

    async def refresh_self_endpoints_if_changed(self) -> bool:
        """Refreshes active LAN + VPN (100.64.0.0/10) endpoints and broadcasts sync_delta if changed."""
        port = int(self._settings_store.current.server_port or 8765)
        lan_urls = [f"http://{ip}:{port}" for ip in detect_lan_ipv4s()]
        vpn_urls = [f"http://{ip}:{port}" for ip in detect_vpn_ipv4s()]
        if (lan_urls, vpn_urls) == self._last_self_endpoints:
            return False
        self.publish_self_device(bump_updated_at=True)
        if self.is_phone_connected:
            await self.push_sync_snapshot()
        return True

    def find_device_with_capability(
        self,
        capability: str,
        online_only: bool = True,
        exclude_self: bool = False,
    ) -> dict[str, Any] | None:
        """Smart Capability Auto-Routing: locates an online mesh device advertising the requested capability."""
        wanted = (capability or "").strip().lower()
        if not wanted:
            return None
        devices = self.list_mesh_devices_with_status()
        candidates: list[dict[str, Any]] = []
        for dev in devices:
            if exclude_self and dev.get("is_self"):
                continue
            if online_only and not dev.get("online"):
                continue
            caps = [str(c).strip().lower() for c in (dev.get("capabilities") or [])]
            if wanted in caps:
                candidates.append(dev)
        if not candidates:
            return None
        candidates.sort(key=lambda d: (0 if d.get("online") else 1, 0 if not d.get("is_self") else 1))
        return candidates[0]

    # --- Conversation Continuity ("Follow Me") ---

    def _decrypt_conversation_tail_turns(self) -> list[dict[str, Any]]:
        row = self._sync.db.get_mesh_conversation_tail()
        if not row or not row.get("iv") or not row.get("ciphertext"):
            return []
        try:
            plain = decrypt_global_config(self._settings_store.current.mesh_secret, row["iv"], row["ciphertext"])
            turns = plain.get("turns") if isinstance(plain, dict) else None
            if isinstance(turns, list):
                return [t for t in turns if isinstance(t, dict) and t.get("role") and t.get("text")]
        except Exception as exc:
            log.debug("Could not decrypt mesh conversation tail: %s", exc)
        return []

    async def publish_conversation_turns(
        self,
        new_turns: list[dict[str, Any]],
        broadcast: bool = True,
    ) -> dict[str, Any] | None:
        """Appends turns to encrypted rolling 8-turn conversation_tail and syncs across mesh."""
        s = self._settings_store.current
        if not s.conversation_continuity_enabled:
            return None
        cleaned: list[dict[str, Any]] = []
        now_ms = int(time.time() * 1000)
        for t in new_turns:
            text = str(t.get("text") or "").strip()
            role = str(t.get("role") or "").strip().lower()
            if not text or role not in ("user", "assistant"):
                continue
            cleaned.append(
                {
                    "role": role,
                    "text": text[:450],
                    "ts_ms": int(t.get("ts_ms") or now_ms),
                    "device_name": str(t.get("device_name") or s.device_name or "Windows PC"),
                    "device_id": str(t.get("device_id") or s.device_id),
                }
            )
        if not cleaned:
            return None

        existing_turns = self._decrypt_conversation_tail_turns()
        combined = (existing_turns + cleaned)[-8:]
        existing_row = self._sync.db.get_mesh_conversation_tail()
        prev_ts = int(existing_row["updated_at_ms"]) if existing_row else 0
        ts = max(now_ms, prev_ts + 1)
        iv, ct = encrypt_global_config(s.mesh_secret, {"turns": combined})
        self._sync.db.upsert_mesh_conversation_tail(iv=iv, ciphertext=ct, updated_at_ms=ts)
        if broadcast and self.is_phone_connected:
            await self.push_sync_snapshot()
        return {"updated_at_ms": ts, "iv": iv, "ciphertext": ct, "count": len(combined)}

    def get_recent_cross_device_context(self, max_age_sec: float = 1800.0) -> list[dict[str, Any]]:
        """Returns recent decrypted conversation tail turns within `max_age_sec` (default 30 min) if continuity is enabled."""
        if not self._settings_store.current.conversation_continuity_enabled:
            return []
        turns = self._decrypt_conversation_tail_turns()
        if not turns:
            return []
        cutoff_ms = int((time.time() - max_age_sec) * 1000)
        recent = [t for t in turns if int(t.get("ts_ms") or 0) >= cutoff_ms]
        return recent[-8:]

    # --- Opt-In Live Clipboard Auto-Sync (STRICTLY OFF BY DEFAULT) ---

    def _prune_clip_hashes(self, now: float) -> None:
        cutoff = now - 120.0
        for h in [k for k, ts in self._recent_mesh_clip_hashes.items() if ts < cutoff]:
            self._recent_mesh_clip_hashes.pop(h, None)

    async def process_local_clipboard_change(self, text: str, foreground_title: str) -> bool:
        """
        Checks local clipboard change when live_clipboard_auto_sync is explicitly enabled.
        Skips password managers/banking windows (Privacy Shield) and recently synced hashes (zero loops).
        """
        if not self._settings_store.current.live_clipboard_auto_sync:
            return False
        if not self.is_phone_connected:
            return False
        clean = (text or "").strip()
        if not clean or len(clean) > 8000:
            return False

        from ..tools.windows_vision import is_window_privacy_protected

        if is_window_privacy_protected(foreground_title):
            return False

        digest = compute_clipboard_sha256(clean)
        now = time.monotonic()
        self._prune_clip_hashes(now)
        if digest == self._last_local_clip_hash or digest in self._recent_mesh_clip_hashes:
            return False

        self._last_local_clip_hash = digest
        env = self._wrap_envelope(
            {
                "type": "clipboard_push",
                "text": clean,
                "sha256": digest,
                "auto_sync": True,
                "sender_name": self._settings_store.current.device_name or "Windows PC",
            },
            to_device_id="*",
            ttl=3,
        )
        return await self._broadcast_companions(env)

    # --- Intercom / Broadcast Across Devices ---

    async def send_intercom(
        self,
        target_device: str,
        message: str,
        speak: bool = True,
        language: str = "en",
    ) -> tuple[bool, str]:
        """Sends an Intercom announcement to a specific device, 'others', 'all', or 'self'."""
        msg_clean = (message or "").strip()
        if not msg_clean:
            return False, "Missing intercom message."
        targets = self.resolve_target_devices(target_device)
        if not targets:
            return False, f"No mesh device matched '{target_device}'."

        sender_name = self._settings_store.current.device_name or socket.gethostname()
        low = (target_device or "").strip().lower()
        include_self = any(d.get("is_self") for d in targets)
        remote_targets = [d for d in targets if not d.get("is_self")]

        delivered: list[str] = []
        if include_self and self._handle_intercom is not None:
            await self._handle_intercom(sender_name, msg_clean, speak)
            delivered.append(sender_name)

        if remote_targets:
            if not self.is_phone_connected:
                if not delivered:
                    return False, "No target mesh devices are currently online."
            else:
                base_payload = {
                    "type": "intercom",
                    "message": msg_clean,
                    "sender_name": sender_name,
                    "language": language,
                    "speak": bool(speak),
                }
                if low in ("all", "everywhere", "*", "others", "other", "remote", "all_others"):
                    ok = await self._broadcast_companions(self._wrap_envelope(base_payload, to_device_id="*", ttl=3))
                    if ok:
                        delivered.extend(d["display_name"] for d in remote_targets if d.get("online"))
                else:
                    for dev in remote_targets:
                        did = dev["device_id"]
                        env = self._wrap_envelope(base_payload, to_device_id=did, ttl=3)
                        sock = self._find_socket_by_device_id(did)
                        sent = await (self._send_ws(sock, env) if sock is not None else self._broadcast_companions(env))
                        if sent:
                            delivered.append(dev["display_name"])

        if not delivered:
            return False, f"Could not reach target mesh device '{target_device}'."
        return True, f"Intercom announced on {', '.join(delivered)}."

    async def publish_local_global_config(self, broadcast: bool = True) -> dict[str, Any]:
        """Encrypts global settings with mesh_secret (AES-256-GCM), saves to DB, and broadcasts sync_delta."""
        s = self._settings_store.current
        now_ms = int(time.time() * 1000)
        existing = self._sync.db.get_mesh_global_config()
        prev_ts = max(int(s.mesh_global_config_updated_at_ms or 0), int(existing["updated_at_ms"]) if existing else 0)
        ts = max(now_ms, prev_ts + 1)
        iv, ct = encrypt_global_config(s.mesh_secret, s.global_config_dict())
        self._sync.db.upsert_mesh_global_config(iv=iv, ciphertext=ct, updated_at_ms=ts)
        self._settings_store.update({"mesh_global_config_updated_at_ms": ts})
        if broadcast and self.is_phone_connected:
            await self.push_sync_snapshot()
        return {"updated_at_ms": ts, "iv": iv, "ciphertext": ct}

    def _ensure_global_config_stored(self) -> None:
        """If no mesh_global_config exists yet in DB and local global settings are present, encrypt and save it."""
        if self._sync.db.get_mesh_global_config() is not None:
            return
        s = self._settings_store.current
        has_any_custom = bool(
            s.gemini_api_key.strip()
            or s.open_ai_api_key.strip()
            or s.home_assistant_url.strip()
            or s.alexa_voice_monkey_token.strip()
            or s.alexa_webhook_url.strip()
            or s.google_client_id.strip()
            or s.google_refresh_token.strip()
            or s.spotify_client_id.strip()
            or s.spotify_refresh_token.strip()
            or bool(s.priority_devices)
            or s.mesh_global_config_updated_at_ms > 0
        )
        if not has_any_custom:
            return
        ts = max(int(time.time() * 1000), int(s.mesh_global_config_updated_at_ms or 0) + 1)
        iv, ct = encrypt_global_config(s.mesh_secret, s.global_config_dict())
        self._sync.db.upsert_mesh_global_config(iv=iv, ciphertext=ct, updated_at_ms=ts)
        self._settings_store.update({"mesh_global_config_updated_at_ms": ts})

    async def leave_mesh_cleanly(self) -> None:
        """Cleanly disconnects from current mesh (e.g. on remote revoke or local unlink) and starts a fresh standalone mesh."""
        await self.stop_outbound_peers()
        sockets = list(self._companions.keys())
        self._companions.clear()
        self._active_ws = None
        for ws in sockets:
            try:
                await ws.close(code=1000)
            except Exception:
                pass
        for rid, (_w, fut) in list(self._pending_relays.items()):
            if not fut.done():
                fut.set_result((False, "Disconnected from mesh.", None))
            self._pending_relays.pop(rid, None)
            self._pending_relay_activity.pop(rid, None)
        self._forwarded_relays.clear()

        # Revoke/clear old peer entries locally and rotate credentials so old mesh peers cannot reconnect
        for dev in self._sync.db.list_mesh_devices(include_revoked=False):
            if dev["device_id"] != self.self_device_id:
                self._sync.db.update_mesh_device_profile(dev["device_id"], revoked=True)

        self._settings_store.update(
            {
                "paired_phone_name": "",
                "pc_bridge_token": secrets.token_urlsafe(32),
                "mesh_id": generate_mesh_id(),
                "mesh_secret": generate_mesh_secret(),
                "priority_devices": {},
            }
        )
        self.publish_self_device(bump_updated_at=True)
        self._rebuild_phone_status()
        self._phone_status["last_seen_ms"] = 0
        await self._emit_ui({"type": "phone_status", "status": self.phone_status})
        await self._emit_ui({"type": "settings", "settings": self._settings_store.current.public_dict()})
        await self._emit_ui({"type": "mesh_devices_updated", "devices": self.list_mesh_devices_with_status()})
        cur = self._settings_store.current
        await self._emit_ui(
            {
                "type": "token_usage_updated",
                "token_usage": self._sync.db.get_mesh_token_summary(cur.mesh_id, cur.cost_currency),
            }
        )

    async def unlink_phone(self) -> None:
        """Unlinks all paired companion devices and returns Windows to pure standalone mode."""
        await self.leave_mesh_cleanly()

    # --- Status & Mesh Roster ---

    def _rebuild_phone_status(self) -> None:
        if not self._companions:
            self._phone_status = {
                "connected": False,
                "device_name": self._settings_store.current.paired_phone_name or "",
                "battery_pct": None,
                "charging": None,
                "network": None,
                "upcoming_reminders": 0,
                "app_version": "",
                "last_seen_ms": self._phone_status.get("last_seen_ms", 0),
                "companion_count": 0,
                "companions": [],
            }
            return

        primary = self._primary_ws()
        p_info = self._companions.get(primary) if primary is not None else None
        if p_info is None:
            p_info = next(reversed(self._companions.values()))

        names = [str(info.get("device_name") or "Companion") for info in self._companions.values()]
        dedup_names: list[str] = []
        for n in names:
            if n not in dedup_names:
                dedup_names.append(n)
        combined_name = " + ".join(dedup_names) if dedup_names else "Companion"

        self._phone_status = {
            "connected": True,
            "device_name": combined_name,
            "battery_pct": p_info.get("battery_pct"),
            "charging": p_info.get("charging"),
            "network": p_info.get("network"),
            "upcoming_reminders": p_info.get("upcoming_reminders", 0),
            "app_version": p_info.get("app_version", ""),
            "last_seen_ms": max((int(i.get("last_seen_ms", 0)) for i in self._companions.values()), default=0),
            "companion_count": len(self._companions),
            "companions": [dict(info) for info in self._companions.values()],
        }

    def phone_status_summary(self) -> str:
        if not self._companions:
            return "Not connected."
        summaries: list[str] = []
        for info in self._companions.values():
            parts = [f"{info.get('device_name', 'Companion')} ONLINE"]
            if info.get("battery_pct") is not None:
                chg = "charging" if info.get("charging") else "on battery"
                parts.append(f"Battery {info['battery_pct']}% ({chg})")
            if info.get("network"):
                parts.append(f"Network {info['network']}")
            if info.get("upcoming_reminders"):
                parts.append(f"{info['upcoming_reminders']} active reminders")
            summaries.append(" | ".join(parts))
        return "; ".join(summaries)

    def _connected_device_map(self) -> dict[str, dict[str, Any]]:
        out: dict[str, dict[str, Any]] = {}
        for info in self._companions.values():
            did = str(info.get("device_id") or "").strip()
            if did:
                out[did] = info
        return out

    def list_mesh_devices_with_status(self) -> list[dict[str, Any]]:
        """Returns Self + all registered non-revoked mesh devices annotated with live online & priority status."""
        if self._sync.db.get_mesh_device(self.self_device_id) is None:
            self.publish_self_device(bump_updated_at=False)

        db_devices = self._sync.db.list_mesh_devices(include_revoked=False)
        live_by_id = self._connected_device_map()
        prio_map = normalize_priority_devices(self._settings_store.current.priority_devices)
        seen_ids: set[str] = set()
        result: list[dict[str, Any]] = []

        def _annotate_priority(item: dict[str, Any]) -> None:
            did_local = str(item.get("device_id") or "").strip()
            dtype_local = str(item.get("device_type") or "").strip().lower()
            prio_cat: str | None = None
            if did_local:
                if dtype_local in prio_map and prio_map[dtype_local] == did_local:
                    prio_cat = dtype_local
                else:
                    for cat_k, pid_v in prio_map.items():
                        if pid_v == did_local:
                            prio_cat = cat_k
                            break
            item["is_priority"] = prio_cat is not None
            item["priority_category"] = prio_cat

        for dev in db_devices:
            did = dev["device_id"]
            seen_ids.add(did)
            item = dict(dev)
            is_self = did == self.self_device_id
            item["is_self"] = is_self
            live = live_by_id.get(did)
            item["online"] = True if is_self else (live is not None)
            if live is not None:
                if live.get("battery_pct") is not None:
                    item["battery_pct"] = live["battery_pct"]
                if live.get("charging") is not None:
                    item["charging"] = live["charging"]
                if live.get("network"):
                    item["network"] = live["network"]
                if live.get("last_seen_ms"):
                    item["last_seen_ms"] = max(int(item.get("last_seen_ms") or 0), int(live["last_seen_ms"]))
            _annotate_priority(item)
            result.append(item)

        # Include any connected legacy companion sockets that did not provide a formal v5 device_id
        for idx, info in enumerate(self._companions.values(), start=1):
            did = str(info.get("device_id") or "").strip()
            if did and did in seen_ids:
                continue
            synth_id = did or f"legacy_peer_{idx}"
            seen_ids.add(synth_id)
            synth_item: dict[str, Any] = {
                "device_id": synth_id,
                "display_name": str(info.get("device_name") or "Companion"),
                "device_type": str(info.get("device_type") or "phone"),
                "platform": str(info.get("platform") or "android"),
                "capabilities": list(info.get("capabilities") or []),
                "lan_urls": [],
                "vpn_urls": [],
                "per_device_settings": {},
                "battery_pct": info.get("battery_pct"),
                "charging": info.get("charging"),
                "app_version": str(info.get("app_version") or ""),
                "last_seen_ms": int(info.get("last_seen_ms") or 0),
                "updated_at_ms": int(info.get("last_seen_ms") or 0),
                "revoked": 0,
                "is_self": False,
                "online": True,
            }
            _annotate_priority(synth_item)
            result.append(synth_item)

        result.sort(
            key=lambda d: (
                0 if d.get("is_self") else 1,
                0 if d.get("online") else 1,
                0 if d.get("is_priority") else 1,
                str(d.get("display_name") or "").lower(),
            )
        )
        return result

    def resolve_target_devices_with_meta(self, target: str | None) -> tuple[list[dict[str, Any]], dict[str, Any]]:
        """
        Unified O(N) priority-aware target resolver returning `(matched_devices, meta)`.
        `meta` carries `fallback_from_priority_name`, `offline_priority_name`, and `priority_category`.
        """
        devices = self.list_mesh_devices_with_status()
        self_list = [d for d in devices if d.get("is_self")]
        peers = [d for d in devices if not d.get("is_self")]
        online_peers = [d for d in peers if d.get("online")]
        prio_map = normalize_priority_devices(self._settings_store.current.priority_devices)
        self_type = str(self._settings_store.current.device_type or "desktop").strip().lower()
        meta: dict[str, Any] = {
            "fallback_from_priority_name": None,
            "offline_priority_name": None,
            "priority_category": None,
        }

        def _select_single_winner(
            candidates: list[dict[str, Any]],
            prio_categories: tuple[str, ...],
        ) -> tuple[list[dict[str, Any]], dict[str, Any]]:
            if not candidates:
                return [], meta
            offline_prio: dict[str, Any] | None = None
            offline_prio_cat: str | None = None
            for cat in prio_categories:
                pid = prio_map.get(cat)
                if not pid:
                    continue
                match = next((d for d in candidates if d["device_id"] == pid), None)
                if match is not None:
                    if match.get("online"):
                        meta["priority_category"] = cat
                        return [match], meta
                    if offline_prio is None:
                        offline_prio = match
                        offline_prio_cat = cat

            online_cands = [d for d in candidates if d.get("online")]
            if online_cands:
                prefer_non_self = self_type not in prio_categories
                online_cands.sort(
                    key=lambda d: (
                        0 if (not prefer_non_self or not d.get("is_self")) else 1,
                        -int(d.get("last_seen_ms") or 0),
                        str(d.get("device_id") or ""),
                    )
                )
                if offline_prio is not None:
                    meta["fallback_from_priority_name"] = str(
                        offline_prio.get("display_name") or offline_prio["device_id"]
                    )
                    meta["priority_category"] = offline_prio_cat or prio_categories[0]
                return [online_cands[0]], meta

            if offline_prio is not None:
                meta["offline_priority_name"] = str(offline_prio.get("display_name") or offline_prio["device_id"])
                meta["priority_category"] = offline_prio_cat or prio_categories[0]
                return [offline_prio], meta

            ordered = sorted(
                candidates,
                key=lambda d: (-int(d.get("last_seen_ms") or 0), str(d.get("device_id") or "")),
            )
            return [ordered[0]], meta

        raw = (target or "").strip()
        low = raw.lower()

        # 5A) Blank default target (legacy phone_* tools): priority phone -> other online phone -> primary ws -> online peer -> offline priority phone
        if not low:
            prio_phone_id = prio_map.get("phone")
            prio_phone_dev = next((d for d in peers if d["device_id"] == prio_phone_id), None) if prio_phone_id else None
            if prio_phone_dev is not None and prio_phone_dev.get("online"):
                meta["priority_category"] = "phone"
                return [prio_phone_dev], meta

            online_phones = [d for d in online_peers if str(d.get("device_type") or "").lower() == "phone"]
            if online_phones:
                online_phones.sort(key=lambda d: (-int(d.get("last_seen_ms") or 0), str(d.get("device_id") or "")))
                if prio_phone_dev is not None:
                    meta["fallback_from_priority_name"] = str(
                        prio_phone_dev.get("display_name") or prio_phone_dev["device_id"]
                    )
                    meta["priority_category"] = "phone"
                return [online_phones[0]], meta

            primary = self._primary_ws()
            if primary is not None:
                p_info = self._companions.get(primary, {})
                p_id = str(p_info.get("device_id") or "").strip()
                if p_id:
                    for d in peers:
                        if d["device_id"] == p_id:
                            if prio_phone_dev is not None and d["device_id"] != prio_phone_id:
                                meta["fallback_from_priority_name"] = str(
                                    prio_phone_dev.get("display_name") or prio_phone_dev["device_id"]
                                )
                                meta["priority_category"] = "phone"
                            return [d], meta
                p_name = str(p_info.get("device_name") or "").strip().lower()
                if p_name:
                    for d in online_peers:
                        if str(d.get("display_name") or "").lower() == p_name:
                            if prio_phone_dev is not None and d["device_id"] != prio_phone_id:
                                meta["fallback_from_priority_name"] = str(
                                    prio_phone_dev.get("display_name") or prio_phone_dev["device_id"]
                                )
                                meta["priority_category"] = "phone"
                            return [d], meta

            if online_peers:
                online_sorted = sorted(
                    online_peers,
                    key=lambda d: (
                        0 if d.get("is_priority") else 1,
                        -int(d.get("last_seen_ms") or 0),
                        str(d.get("device_id") or ""),
                    ),
                )
                if prio_phone_dev is not None:
                    meta["fallback_from_priority_name"] = str(
                        prio_phone_dev.get("display_name") or prio_phone_dev["device_id"]
                    )
                    meta["priority_category"] = "phone"
                return [online_sorted[0]], meta

            if prio_phone_dev is not None:
                meta["offline_priority_name"] = str(prio_phone_dev.get("display_name") or prio_phone_dev["device_id"])
                meta["priority_category"] = "phone"
                return [prio_phone_dev], meta

            return peers[:1], meta

        # 1) Special keywords
        if low in ("self", "this", "this device", "here", "local", "me"):
            return self_list, meta

        if low in ("all", "everywhere", "*"):
            return self_list + (online_peers if online_peers else peers), meta

        if low in ("others", "other", "remote", "all_others", "other devices", "peers"):
            return (online_peers if online_peers else peers), meta

        # 2) Plural category broadcast selectors ("all phones", "phones", "alle handys", "all tablets", "all pcs", ...)
        plural_cat = _PLURAL_CATEGORY_MAP.get(low)
        if plural_cat is not None:
            if plural_cat == "pc":
                matches = [
                    d
                    for d in devices
                    if str(d.get("device_type") or "").lower() in ("desktop", "laptop")
                    or str(d.get("platform") or "").lower() == "windows"
                ]
            else:
                matches = [d for d in devices if str(d.get("device_type") or "").lower() == plural_cat]
            if matches:
                online_m = [d for d in matches if d.get("online")]
                return (online_m or matches), meta
            return [], meta

        # 3) Exact device_id match
        for d in devices:
            if str(d.get("device_id") or "").lower() == low:
                return [d], meta

        # 4) Exact display_name match (case-insensitive; tie-break: online priority > online > offline priority)
        exact_name = [d for d in devices if str(d.get("display_name") or "").strip().lower() == low]
        if exact_name:
            exact_name.sort(
                key=lambda d: (
                    0 if (d.get("online") and d.get("is_priority")) else 1,
                    0 if d.get("online") else 1,
                    0 if d.get("is_priority") else 1,
                    -int(d.get("last_seen_ms") or 0),
                    str(d.get("device_id") or ""),
                )
            )
            return [exact_name[0]], meta

        # 5B) Singular category / platform selector (stripping leading possessives/modifiers)
        stripped = _strip_target_modifiers(low)
        if stripped != low:
            # Also allow exact display_name match after stripping "my "/"the " (e.g. "my Pixel 9")
            exact_stripped = [d for d in devices if str(d.get("display_name") or "").strip().lower() == stripped]
            if exact_stripped:
                exact_stripped.sort(
                    key=lambda d: (
                        0 if (d.get("online") and d.get("is_priority")) else 1,
                        0 if d.get("online") else 1,
                        0 if d.get("is_priority") else 1,
                        -int(d.get("last_seen_ms") or 0),
                        str(d.get("device_id") or ""),
                    )
                )
                return [exact_stripped[0]], meta

        if stripped in ("pc", "computer", "windows"):
            pc_matches = [
                d
                for d in devices
                if str(d.get("device_type") or "").lower() in ("desktop", "laptop")
                or str(d.get("platform") or "").lower() == "windows"
            ]
            if pc_matches:
                return _select_single_winner(pc_matches, ("desktop", "laptop"))
        elif stripped == "iphone":
            ios_phones = [
                d
                for d in devices
                if str(d.get("device_type") or "").lower() == "phone"
                and (
                    str(d.get("platform") or "").lower() == "ios"
                    or "iphone" in str(d.get("display_name") or "").lower()
                )
            ]
            cands = ios_phones or [d for d in devices if str(d.get("device_type") or "").lower() == "phone"]
            if cands:
                return _select_single_winner(cands, ("phone",))
        elif stripped == "android":
            android_devs = [d for d in devices if str(d.get("platform") or "").lower() == "android"]
            cands = android_devs or [d for d in devices if str(d.get("device_type") or "").lower() == "phone"]
            if cands:
                return _select_single_winner(cands, ("phone",))
        elif stripped == "ipad":
            ipad_devs = [
                d
                for d in devices
                if str(d.get("device_type") or "").lower() == "tablet"
                and (
                    str(d.get("platform") or "").lower() in ("ios", "ipados", "ipad")
                    or "ipad" in str(d.get("display_name") or "").lower()
                )
            ]
            cands = ipad_devs or [d for d in devices if str(d.get("device_type") or "").lower() == "tablet"]
            if cands:
                return _select_single_winner(cands, ("tablet",))
        else:
            norm_type = _normalize_device_type_hint(stripped)
            if norm_type:
                type_matches = [d for d in devices if str(d.get("device_type") or "").lower() == norm_type]
                if type_matches:
                    return _select_single_winner(type_matches, (norm_type,))

        # 6) Substring match on display_name or platform (sorted by online+priority > online > priority > shortest name)
        sub_query = stripped if stripped else low
        sub_matches = [
            d
            for d in devices
            if low in str(d.get("display_name") or "").lower()
            or low in str(d.get("platform") or "").lower()
            or (
                sub_query != low
                and (
                    sub_query in str(d.get("display_name") or "").lower()
                    or sub_query in str(d.get("platform") or "").lower()
                )
            )
        ]
        if sub_matches:
            sub_matches.sort(
                key=lambda d: (
                    0 if (d.get("online") and d.get("is_priority")) else 1,
                    0 if d.get("online") else 1,
                    0 if d.get("is_priority") else 1,
                    len(str(d.get("display_name") or "")),
                    str(d.get("device_id") or ""),
                )
            )
            online_m = [d for d in sub_matches if d.get("online")]
            return (online_m or sub_matches), meta

        return [], meta

    def resolve_target_devices(self, target: str | None) -> list[dict[str, Any]]:
        """
        Resolves a target string ('self', 'all', 'others', plural categories, device_id,
        display_name, singular category/platform, or substring) into matching mesh device records.
        """
        resolved, _meta = self.resolve_target_devices_with_meta(target)
        return resolved

    async def set_priority_device(
        self,
        device_id: str | None,
        category: str | None = None,
        enabled: bool = True,
    ) -> dict[str, Any]:
        """Sets or clears the priority device for a category, syncs encrypted mesh_global_config, and notifies UI."""
        s = self._settings_store.current
        prio = normalize_priority_devices(s.priority_devices)
        did = str(device_id or "").strip()
        raw_cat = str(category or "").strip().lower()
        norm_cat: str | None = None
        if raw_cat:
            if raw_cat in ("pc", "computer", "windows"):
                norm_cat = None
            else:
                norm_cat = _normalize_device_type_hint(raw_cat)
                if norm_cat is None:
                    raise ValueError(
                        f"Invalid priority category '{category}'. Must be one of {', '.join(DEVICE_TYPES)}."
                    )

        dev_record: dict[str, Any] | None = None
        if did:
            devices = self.list_mesh_devices_with_status()
            dev_record = next((d for d in devices if d["device_id"] == did), None)
            if dev_record is None and enabled:
                raise ValueError(f"Mesh device '{did}' not found.")

        if norm_cat is None and dev_record is not None:
            dt = str(dev_record.get("device_type") or "").strip().lower()
            norm_cat = dt if dt in DEVICE_TYPES else "other"
        elif norm_cat is None and raw_cat in ("pc", "computer", "windows"):
            norm_cat = "desktop"

        if enabled:
            if not did or dev_record is None:
                raise ValueError("device_id is required when enabling a priority device.")
            assert norm_cat is not None
            prio[norm_cat] = did
        else:
            if norm_cat:
                if not did or prio.get(norm_cat) == did:
                    prio.pop(norm_cat, None)
            elif did:
                for cat_k in [k for k, v in prio.items() if v == did]:
                    prio.pop(cat_k, None)
            else:
                prio.clear()

        self._settings_store.update({"priority_devices": prio})
        await self.publish_local_global_config(broadcast=True)
        self._rebuild_phone_status()
        devices_out = self.list_mesh_devices_with_status()
        pub_settings = self._settings_store.current.public_dict()
        await self._emit_ui({"type": "settings", "settings": pub_settings})
        await self._emit_ui({"type": "phone_status", "status": self.phone_status})
        await self._emit_ui({"type": "mesh_devices_updated", "devices": devices_out})
        return {
            "priority_devices": dict(self._settings_store.current.priority_devices),
            "category": norm_cat,
            "device_id": did or None,
            "enabled": bool(enabled),
            "devices": devices_out,
            "settings": pub_settings,
        }

    def mesh_roster_prompt_summary(self) -> tuple[str, str]:
        """Builds concise Self & Connected Mesh Devices summaries for LLM persona injection."""
        devices = self.list_mesh_devices_with_status()
        s = self._settings_store.current
        self_dev = next((d for d in devices if d.get("is_self")), None)
        self_caps = (self_dev or {}).get("capabilities") or WINDOWS_CAPABILITIES
        self_prio_tag = (
            f" [PRIORITY {str(self_dev.get('priority_category') or s.device_type).upper()}]"
            if (self_dev and self_dev.get("is_priority"))
            else ""
        )
        self_lines = [
            f"- Name: {s.device_name} [THIS DEVICE]{self_prio_tag}",
            f"- Type: {s.device_type} | Platform: windows | Device ID: {s.device_id} | Mesh ID: {s.mesh_id}",
            f"- Capabilities: {', '.join(self_caps)}",
        ]

        peers = [d for d in devices if not d.get("is_self")]
        if not peers:
            peers_block = "No other mesh devices linked yet."
        else:
            p_lines: list[str] = []
            for d in peers:
                status = "ONLINE" if d.get("online") else "OFFLINE"
                prio_tag = (
                    f" [PRIORITY {str(d.get('priority_category') or d.get('device_type') or 'DEVICE').upper()}]"
                    if d.get("is_priority")
                    else ""
                )
                batt = ""
                if d.get("battery_pct") is not None:
                    chg = " charging" if d.get("charging") else ""
                    batt = f", battery {d['battery_pct']}%{chg}"
                caps = ", ".join(d.get("capabilities") or []) or "general"
                p_lines.append(
                    f"- {d['display_name']}{prio_tag} ({d['device_type']}, {d['platform']}, {status}{batt}, id={d['device_id']}) — capabilities: {caps}"
                )
            peers_block = "\n".join(p_lines)
        return "\n".join(self_lines), peers_block

    async def update_device_profile(
        self,
        device_id: str,
        display_name: str | None = None,
        device_type: str | None = None,
        per_device_settings: dict[str, Any] | None = None,
        revoked: bool | int | None = None,
    ) -> dict[str, Any] | None:
        """Edits ANY device (self or remote peer), persists CRDT LWW update, and broadcasts sync_delta."""
        if device_type is not None and device_type.strip() and device_type.strip() not in DEVICE_TYPES:
            raise ValueError(f"Invalid device_type '{device_type}'. Must be one of {', '.join(DEVICE_TYPES)}.")
        clean_name = sanitize_device_name(display_name) if display_name is not None and display_name.strip() else None
        prev_rec = self._sync.db.get_mesh_device(device_id)
        old_type = str((prev_rec or {}).get("device_type") or "").strip().lower()

        updated = self._sync.db.update_mesh_device_profile(
            device_id=device_id,
            display_name=clean_name,
            device_type=(device_type.strip() if device_type else None),
            per_device_settings=per_device_settings,
            revoked=revoked,
        )
        if updated is None:
            return None

        # If editing self, immediately apply to local settings_store
        if device_id == self.self_device_id:
            if int(updated.get("revoked") or 0) == 1:
                await self.leave_mesh_cleanly()
                return updated
            patch: dict[str, Any] = {}
            if clean_name:
                patch["device_name"] = clean_name
            if device_type and device_type.strip() in DEVICE_TYPES:
                patch["device_type"] = device_type.strip()
            if isinstance(per_device_settings, dict):
                for k in PER_DEVICE_SETTING_KEYS:
                    if k in per_device_settings and per_device_settings[k] is not None:
                        patch[k] = per_device_settings[k]
            if patch:
                self._settings_store.update(patch)
                await self._emit_ui({"type": "settings", "settings": self._settings_store.current.public_dict()})
        else:
            # Update in-memory companion cache name/type for immediate UI reflection
            for ws, info in list(self._companions.items()):
                if info.get("device_id") == device_id:
                    if clean_name:
                        info["device_name"] = clean_name
                    if device_type:
                        info["device_type"] = device_type.strip()
                    if int(updated.get("revoked") or 0) == 1:
                        # Notify peer of revocation via sync_delta before closing
                        await self._send_ws(ws, self._wrap_envelope(self._sync.build_sync_message(), to_device_id=device_id))
                        try:
                            await ws.close(code=4401)
                        except Exception:
                            pass
            if int(updated.get("revoked") or 0) == 1:
                task = self._outbound_tasks.pop(device_id, None)
                if task and not task.done():
                    task.cancel()

        # Maintain priority_devices consistency on revoke or device_type change
        prio = normalize_priority_devices(self._settings_store.current.priority_devices)
        prio_changed = False
        if int(updated.get("revoked") or 0) == 1:
            for cat_k in [k for k, v in prio.items() if v == device_id]:
                prio.pop(cat_k, None)
                prio_changed = True
        else:
            new_type = str(updated.get("device_type") or "").strip().lower()
            if old_type and new_type and old_type != new_type and prio.get(old_type) == device_id:
                prio.pop(old_type, None)
                if new_type in DEVICE_TYPES and new_type not in prio:
                    prio[new_type] = device_id
                prio_changed = True
        if prio_changed:
            self._settings_store.update({"priority_devices": prio})
            await self.publish_local_global_config(broadcast=False)
            await self._emit_ui({"type": "settings", "settings": self._settings_store.current.public_dict()})

        self._rebuild_phone_status()
        await self._emit_ui({"type": "phone_status", "status": self.phone_status})
        await self._emit_ui({"type": "mesh_devices_updated", "devices": self.list_mesh_devices_with_status()})
        if self.is_phone_connected:
            await self.push_sync_snapshot()
        return updated

    # --- Dual mDNS Advertisement & Mesh Peer Discovery ---

    def start_mdns(self, port: int) -> None:
        try:
            self._loop = asyncio.get_running_loop()
        except RuntimeError:
            pass
        try:
            from zeroconf import ServiceBrowser, ServiceInfo, Zeroconf

            ip = detect_lan_ipv4()
            hostname = socket.gethostname()
            s = self._settings_store.current
            props = {
                b"version": __version__.encode("utf-8"),
                b"name": (s.device_name or hostname).encode("utf-8"),
                b"id": s.device_id.encode("utf-8"),
                b"mid": s.mesh_id.encode("utf-8"),
                b"type": (s.device_type or "desktop").encode("utf-8"),
                b"plat": b"windows",
            }
            zc = Zeroconf()
            registered: list[Any] = []
            for stype in (MESH_SERVICE_TYPE, SERVICE_TYPE):
                safe_name = f"Jarvis-{hostname}-{s.device_id[-4:]}.{stype}"
                info = ServiceInfo(
                    type_=stype,
                    name=safe_name,
                    addresses=[socket.inet_aton(ip)],
                    port=port,
                    properties=props,
                    server=f"{hostname}.local.",
                )
                zc.register_service(info)
                registered.append(info)
                log.info("mDNS registered %s at %s:%d", safe_name, ip, port)

            self._zeroconf = zc
            self._zc_infos = registered

            # Browse _jarvis-mesh._tcp.local. to auto-bridge peer hosts in the same mesh_id
            hub = self

            class _MeshListener:
                def add_service(self, zconf: Any, stype: str, name: str) -> None:
                    hub._on_mdns_service_discovered(zconf, stype, name)

                def update_service(self, zconf: Any, stype: str, name: str) -> None:
                    hub._on_mdns_service_discovered(zconf, stype, name)

                def remove_service(self, zconf: Any, stype: str, name: str) -> None:
                    pass

            self._zc_browser = ServiceBrowser(zc, MESH_SERVICE_TYPE, _MeshListener())
        except Exception as exc:
            log.warning("mDNS advertisement unavailable: %s", exc)

    def _on_mdns_service_discovered(self, zconf: Any, stype: str, name: str) -> None:
        try:
            info = zconf.get_service_info(stype, name, timeout=2000)
            if info is None or not info.addresses:
                return
            props = {
                (k.decode("utf-8", errors="ignore") if isinstance(k, bytes) else str(k)): (
                    v.decode("utf-8", errors="ignore") if isinstance(v, bytes) else str(v)
                )
                for k, v in (info.properties or {}).items()
                if v is not None
            }
            peer_mid = props.get("mid", "")
            peer_id = props.get("id", "")
            if not peer_id or peer_id == self.self_device_id:
                return
            if peer_mid != self.self_mesh_id:
                return
            ip = socket.inet_ntoa(info.addresses[0])
            ws_url = f"ws://{ip}:{info.port}/ws/mesh"
            self._mdns_peer_urls[peer_id] = ws_url
            # Avoid duplicate bidirectional connections between two hosts: lexicographically smaller device_id dials
            if self._find_socket_by_device_id(peer_id) is not None:
                return
            if self.self_device_id > peer_id:
                return
            tok = self._settings_store.current.pc_bridge_token
            if self._loop is not None:
                self._loop.call_soon_threadsafe(
                    self.connect_outbound_peer, ws_url, tok, peer_id, props.get("name") or peer_id
                )
        except Exception:
            pass

    def stop_mdns(self) -> None:
        if self._zc_browser is not None:
            try:
                self._zc_browser.cancel()
            except Exception:
                pass
            self._zc_browser = None
        if self._zeroconf is not None:
            try:
                for info in self._zc_infos:
                    try:
                        self._zeroconf.unregister_service(info)
                    except Exception:
                        pass
                self._zeroconf.close()
            except Exception:
                pass
            self._zeroconf = None
            self._zc_infos = []

    # --- Outbound Peer Client Connections (PC <-> PC / PC <-> Android LAN Host) ---

    def connect_outbound_peer(
        self,
        ws_url: str,
        token: str,
        peer_device_id: str | None = None,
        peer_name: str | None = None,
    ) -> asyncio.Task[Any]:
        """Connects outbound over WebSocket to another mesh host so N hosts form one connected mesh graph."""
        key = (peer_device_id or ws_url).strip()
        existing = self._outbound_tasks.get(key)
        if existing is not None and not existing.done():
            return existing
        task = asyncio.create_task(self._outbound_peer_loop(key, ws_url, token, peer_device_id, peer_name))
        self._outbound_tasks[key] = task
        return task

    async def stop_outbound_peers(self) -> None:
        tasks = list(self._outbound_tasks.values())
        self._outbound_tasks.clear()
        for t in tasks:
            if not t.done():
                t.cancel()
        if tasks:
            await asyncio.gather(*tasks, return_exceptions=True)

    def candidate_peer_ws_urls(
        self,
        peer_device_id: str | None = None,
        fallback_url: str | None = None,
    ) -> list[str]:
        """
        Seamless LAN + Tailscale Roaming endpoint ordering:
          1. mDNS-resolved LAN endpoint
          2. Stored `lan_urls` in CRDT `mesh_devices`
          3. Stored `vpn_urls` (100.64.0.0/10 Tailscale / WireGuard) in CRDT `mesh_devices`
          4. Explicit `fallback_url`
        """
        ordered: list[str] = []

        def _add(raw_url: str | None) -> None:
            ws_u = _http_to_ws_mesh_url(raw_url or "")
            if ws_u and ws_u not in ordered:
                ordered.append(ws_u)

        if peer_device_id:
            _add(self._mdns_peer_urls.get(peer_device_id))
            rec = self._sync.db.get_mesh_device(peer_device_id)
            if rec:
                for u in rec.get("lan_urls") or []:
                    _add(u)
                for u in rec.get("vpn_urls") or []:
                    _add(u)
        _add(fallback_url)
        return ordered

    def connect_known_mesh_hosts(self) -> None:
        """Dials stored non-revoked mesh peers that advertise a local_host LAN/VPN endpoint."""
        tok = self._settings_store.current.pc_bridge_token
        if not tok:
            return
        for dev in self._sync.db.list_mesh_devices(include_revoked=False):
            did = dev["device_id"]
            if did == self.self_device_id:
                continue
            if self._find_socket_by_device_id(did) is not None:
                continue
            candidates = self.candidate_peer_ws_urls(peer_device_id=did)
            if not candidates:
                continue
            if "local_host" not in (dev.get("capabilities") or []) and dev.get("platform") != "windows":
                continue
            self.connect_outbound_peer(candidates[0], tok, peer_device_id=did, peer_name=dev.get("display_name"))

    async def _outbound_peer_loop(
        self,
        task_key: str,
        ws_url: str,
        token: str,
        peer_device_id: str | None,
        peer_name: str | None,
    ) -> None:
        import websockets

        backoff = 2.0
        attempt_idx = 0
        try:
            while True:
                # Skip if already connected inbound to the same peer
                if peer_device_id and self._find_socket_by_device_id(peer_device_id) is not None:
                    await asyncio.sleep(10.0)
                    continue
                candidates = self.candidate_peer_ws_urls(peer_device_id=peer_device_id, fallback_url=ws_url)
                chosen_ws_url = candidates[attempt_idx % len(candidates)] if candidates else ws_url
                attempt_idx += 1
                sep = "&" if "?" in chosen_ws_url else "?"
                full_url = f"{chosen_ws_url}{sep}token={urllib.parse.quote(token)}"

                ws: Any = None
                hb_task: asyncio.Task[Any] | None = None
                try:
                    ws = await websockets.connect(
                        full_url,
                        additional_headers={"Authorization": f"Bearer {token}"},
                        open_timeout=8.0,
                        close_timeout=4.0,
                    )
                    backoff = 2.0
                    attempt_idx = 0
                    now_ms = int(time.time() * 1000)
                    self._companions[ws] = {
                        "device_id": peer_device_id or "",
                        "device_name": peer_name or "Mesh Host",
                        "device_type": "desktop",
                        "platform": "unknown",
                        "capabilities": [],
                        "battery_pct": None,
                        "charging": None,
                        "network": "LAN/Mesh",
                        "upcoming_reminders": 0,
                        "app_version": "",
                        "last_seen_ms": now_ms,
                        "direction": "outbound",
                        "peer_url": chosen_ws_url,
                    }
                    self._rebuild_phone_status()
                    await self._emit_ui({"type": "phone_status", "status": self.phone_status})
                    await self._emit_ui({"type": "mesh_devices_updated", "devices": self.list_mesh_devices_with_status()})

                    s = self._settings_store.current
                    local_tools = list(self._local_tool_names_provider()) if self._local_tool_names_provider else []
                    await self._send_ws(
                        ws,
                        self._wrap_envelope(
                            {
                                "type": "hello",
                                "device": s.device_type,
                                "device_id": s.device_id,
                                "device_name": s.device_name,
                                "device_type": s.device_type,
                                "platform": "windows",
                                "capabilities": list(WINDOWS_CAPABILITIES),
                                "tool_names": local_tools,
                                "hostname": socket.gethostname(),
                                "version": __version__,
                                "app_version": __version__,
                            },
                            to_device_id=peer_device_id or "*",
                        ),
                    )
                    await self._send_ws(ws, self._wrap_envelope(self._sync.build_sync_message(), to_device_id="*"))

                    async def _hb_loop() -> None:
                        while True:
                            await asyncio.sleep(25.0)
                            cur = self._settings_store.current
                            batt = psutil.sensors_battery()
                            hb: dict[str, Any] = {
                                "type": "heartbeat",
                                "device_id": cur.device_id,
                                "device_name": cur.device_name,
                                "device_type": cur.device_type,
                                "platform": "windows",
                                "app_version": __version__,
                            }
                            if batt is not None:
                                hb["battery_pct"] = int(round(batt.percent))
                                hb["charging"] = bool(batt.power_plugged)
                            await self._send_ws(ws, self._wrap_envelope(hb, to_device_id=peer_device_id or "*"))

                    hb_task = asyncio.create_task(_hb_loop())
                    async for raw in ws:
                        if not isinstance(raw, str):
                            continue
                        try:
                            msg = json.loads(raw)
                        except Exception:
                            continue
                        await self._dispatch_phone_message(ws, msg)
                except asyncio.CancelledError:
                    raise
                except Exception as exc:
                    log.debug("Outbound mesh peer %s disconnected: %s", ws_url, exc)
                finally:
                    if hb_task is not None and not hb_task.done():
                        hb_task.cancel()
                    if ws is not None:
                        self._cleanup_disconnected_socket(ws)
                        await self._emit_ui({"type": "phone_status", "status": self.phone_status})
                        await self._emit_ui(
                            {"type": "mesh_devices_updated", "devices": self.list_mesh_devices_with_status()}
                        )
                        try:
                            await ws.close()
                        except Exception:
                            pass
                await asyncio.sleep(backoff)
                backoff = min(backoff * 1.7, 30.0)
        except asyncio.CancelledError:
            pass
        finally:
            if self._outbound_tasks.get(task_key) is asyncio.current_task():
                self._outbound_tasks.pop(task_key, None)

    # --- 1-Scan Universal QR Pairing (jarvis-mesh://v2) & Join Mesh ---

    def create_pairing_qr(self) -> dict[str, Any]:
        s = self._settings_store.current
        ip = detect_lan_ipv4()
        vpn_ips = detect_vpn_ipv4s()
        vpn_ip = vpn_ips[0] if vpn_ips else ""
        hostname = socket.gethostname()
        ek_bytes = secrets.token_bytes(32)
        ek_b64 = base64.urlsafe_b64encode(ek_bytes).decode("ascii").rstrip("=")
        expires_at = time.time() + 300.0
        self._pairing = PairingSession(
            ephemeral_key_bytes=ek_bytes,
            ephemeral_key_b64=ek_b64,
            expires_at=expires_at,
            pc_id=s.device_id,
        )

        v2_params: dict[str, str] = {
            "host": ip,
            "port": str(s.server_port),
            "mdns": hostname,
            "tok": s.pc_bridge_token,
            "ek": ek_b64,
            "mid": s.mesh_id,
            "id": s.device_id,
            "name": s.device_name or hostname,
            "type": s.device_type or "desktop",
            "plat": "windows",
        }
        if vpn_ip:
            v2_params["vpn"] = vpn_ip
        uri = f"jarvis-mesh://v2?{urllib.parse.urlencode(v2_params)}"

        legacy_params = urllib.parse.urlencode(
            {
                "host": ip,
                "port": str(s.server_port),
                "mdns": hostname,
                "tok": s.pc_bridge_token,
                "ek": ek_b64,
                "id": s.device_id,
            }
        )
        legacy_uri = f"jarvis-pair://v1?{legacy_params}"

        qr = qrcode.QRCode(border=2, box_size=8)
        qr.add_data(uri)
        qr.make(fit=True)
        svg_buf = io.BytesIO()
        qr.make_image(image_factory=qrcode.image.svg.SvgPathImage).save(svg_buf)
        svg_b64 = base64.b64encode(svg_buf.getvalue()).decode("ascii")

        return {
            "uri": uri,
            "legacy_uri": legacy_uri,
            "qr_svg_data_url": f"data:image/svg+xml;base64,{svg_b64}",
            "host": ip,
            "vpn_ip": vpn_ip,
            "port": s.server_port,
            "hostname": hostname,
            "token": s.pc_bridge_token,
            "mesh_id": s.mesh_id,
            "device_id": s.device_id,
            "expires_in_sec": 300,
        }

    async def handle_bootstrap_upload(self, iv_b64: str, ciphertext_b64: str) -> dict[str, Any]:
        sess = self._pairing
        if sess is None or time.time() > sess.expires_at:
            raise ValueError("Pairing QR code expired. Re-open 'Add Device (QR)' on Windows to refresh.")
        bundle = decrypt_bootstrap_bundle(sess.ephemeral_key_bytes, iv_b64, ciphertext_b64)

        patch: dict[str, Any] = {}
        mapping = {
            "provider": "provider",
            "gemini_api_key": "gemini_api_key",
            "gemini_model": "gemini_model",
            "thinking_level": "thinking_level",
            "auto_escalate_strong_model": "auto_escalate_strong_model",
            "strong_model": "strong_model",
            "live_voice_mode_enabled": "live_voice_mode_enabled",
            "live_voice_model": "live_voice_model",
            "open_ai_api_key": "open_ai_api_key",
            "open_ai_base_url": "open_ai_base_url",
            "open_ai_model": "open_ai_model",
            "voice_profile": "voice_profile",
            "voice_profile_en": "voice_profile_en",
            "voice_profile_de": "voice_profile_de",
            "hud_color_theme": "hud_color_theme",
            "persona_style": "persona_style",
            "language_mode": "language_mode",
            "user_title": "user_title",
            "custom_system_notes": "custom_system_notes",
            "wake_word_model": "wake_word_model",
            "voiceprint_lock_enabled": "voiceprint_lock_enabled",
            "voiceprint_sensitivity": "voiceprint_sensitivity",
            "enrolled_voiceprints_json": "enrolled_voiceprints_json",
            "home_assistant_url": "home_assistant_url",
            "home_assistant_token": "home_assistant_token",
            "alexa_voice_monkey_token": "alexa_voice_monkey_token",
            "alexa_default_device": "alexa_default_device",
            "alexa_webhook_url": "alexa_webhook_url",
            "google_client_id": "google_client_id",
            "google_client_secret": "google_client_secret",
            "google_refresh_token": "google_refresh_token",
            "google_account_email": "google_account_email",
            "google_notes_drive_sync_enabled": "google_notes_drive_sync_enabled",
            "google_workspace_enterprise_keep": "google_workspace_enterprise_keep",
            "spotify_client_id": "spotify_client_id",
            "spotify_refresh_token": "spotify_refresh_token",
            "spotify_account_name": "spotify_account_name",
            "spotify_product_tier": "spotify_product_tier",
            "priority_devices": "priority_devices",
            "device_name": "paired_phone_name",
        }
        cur_before = self._settings_store.current
        host_already_configured = bool(
            cur_before.mesh_global_config_updated_at_ms > 0 or cur_before.gemini_api_key.strip()
        )
        peer_has_secrets = bool(
            str(bundle.get("gemini_api_key") or "").strip()
            or str(bundle.get("open_ai_api_key") or "").strip()
            or str(bundle.get("home_assistant_token") or "").strip()
            or str(bundle.get("alexa_voice_monkey_token") or "").strip()
            or str(bundle.get("google_refresh_token") or "").strip()
            or str(bundle.get("spotify_refresh_token") or "").strip()
        )
        imported_keys: list[str] = []
        imported_global = False
        for src, dst in mapping.items():
            val = bundle.get(src)
            if val is not None and val != "":
                # Do not let a freshly installed joining device's default preferences clobber an already-configured mesh host
                if dst in GLOBAL_CONFIG_KEYS and host_already_configured and not peer_has_secrets:
                    continue
                patch[dst] = val
                imported_keys.append(dst)
                if dst in GLOBAL_CONFIG_KEYS:
                    imported_global = True

        if patch:
            self._settings_store.update(patch)
            if patch.get("paired_phone_name"):
                self._phone_status["device_name"] = patch["paired_phone_name"]

        # Register joining peer device metadata if present
        peer_dev_id = str(bundle.get("device_id") or "").strip()
        if peer_dev_id and peer_dev_id != self.self_device_id:
            now_ms = int(time.time() * 1000)
            self._sync.db.upsert_mesh_device(
                {
                    "device_id": peer_dev_id,
                    "display_name": str(bundle.get("device_name") or peer_dev_id),
                    "device_type": str(bundle.get("device_type") or "phone"),
                    "platform": str(bundle.get("platform") or "android"),
                    "capabilities": bundle.get("capabilities") or [],
                    "lan_urls": bundle.get("lan_urls") or [],
                    "vpn_urls": bundle.get("vpn_urls") or [],
                    "per_device_settings": bundle.get("per_device_settings") or {},
                    "app_version": str(bundle.get("app_version") or ""),
                    "last_seen_ms": now_ms,
                    "updated_at_ms": int(bundle.get("updated_at_ms") or now_ms),
                    "revoked": 0,
                }
            )

        merged_counts = {"memories": 0, "protocols": 0, "reminders": 0, "devices": 0, "global_config": 0}
        if isinstance(bundle.get("sync_snapshot"), dict):
            merged_counts = await self._apply_remote_sync_payload(bundle["sync_snapshot"], emit_ui=False)

        # Ensure self device and encrypted global_config are fresh before building bidirectional pc_bootstrap
        self.publish_self_device(bump_updated_at=False)
        if imported_global:
            await self.publish_local_global_config(broadcast=False)
        else:
            self._ensure_global_config_stored()

        # Bidirectional encrypted bootstrap: send mesh_id, mesh_secret, mesh_token, global settings & full snapshot
        cur = self._settings_store.current
        pc_payload: dict[str, Any] = {
            "mesh_id": cur.mesh_id,
            "mesh_secret": cur.mesh_secret,
            "mesh_token": cur.pc_bridge_token,
            "host_device_id": cur.device_id,
            "host_device_name": cur.device_name,
            "host_device_type": cur.device_type,
            "host_platform": "windows",
            "provider": cur.provider,
            "gemini_model": cur.gemini_model,
            "thinking_level": cur.thinking_level,
            "auto_escalate_strong_model": cur.auto_escalate_strong_model,
            "strong_model": cur.strong_model,
            "live_voice_mode_enabled": cur.live_voice_mode_enabled,
            "live_voice_model": cur.live_voice_model,
            "open_ai_base_url": cur.open_ai_base_url,
            "open_ai_model": cur.open_ai_model,
            "voice_profile": cur.voice_profile,
            "voice_profile_en": cur.voice_profile_en,
            "voice_profile_de": cur.voice_profile_de,
            "hud_color_theme": cur.hud_color_theme,
            "persona_style": cur.persona_style,
            "language_mode": cur.language_mode,
            "user_title": cur.user_title,
            "custom_system_notes": cur.custom_system_notes,
            "sync_snapshot": self._sync.export_snapshot(),
        }
        if cur.gemini_api_key:
            pc_payload["gemini_api_key"] = cur.gemini_api_key
        if cur.open_ai_api_key:
            pc_payload["open_ai_api_key"] = cur.open_ai_api_key
        if cur.home_assistant_url:
            pc_payload["home_assistant_url"] = cur.home_assistant_url
        if cur.home_assistant_token:
            pc_payload["home_assistant_token"] = cur.home_assistant_token
        if cur.alexa_voice_monkey_token:
            pc_payload["alexa_voice_monkey_token"] = cur.alexa_voice_monkey_token
        if cur.alexa_default_device:
            pc_payload["alexa_default_device"] = cur.alexa_default_device
        if cur.alexa_webhook_url:
            pc_payload["alexa_webhook_url"] = cur.alexa_webhook_url
        if cur.google_client_id:
            pc_payload["google_client_id"] = cur.google_client_id
        if cur.google_client_secret:
            pc_payload["google_client_secret"] = cur.google_client_secret
        if cur.google_refresh_token:
            pc_payload["google_refresh_token"] = cur.google_refresh_token
        if cur.google_account_email:
            pc_payload["google_account_email"] = cur.google_account_email
        pc_payload["google_notes_drive_sync_enabled"] = cur.google_notes_drive_sync_enabled
        pc_payload["google_workspace_enterprise_keep"] = cur.google_workspace_enterprise_keep
        if cur.spotify_client_id:
            pc_payload["spotify_client_id"] = cur.spotify_client_id
        if cur.spotify_refresh_token:
            pc_payload["spotify_refresh_token"] = cur.spotify_refresh_token
        if cur.spotify_account_name:
            pc_payload["spotify_account_name"] = cur.spotify_account_name
        if cur.spotify_product_tier:
            pc_payload["spotify_product_tier"] = cur.spotify_product_tier
        pc_payload["priority_devices"] = normalize_priority_devices(cur.priority_devices)
        pc_iv, pc_ct = encrypt_bootstrap_bundle(sess.ephemeral_key_bytes, pc_payload)

        # Clear single-use pairing key after successful bidirectional exchange
        self._pairing = None
        # Emit bootstrap_imported FIRST for full backward compatibility with UI & existing tests
        await self._emit_ui(
            {
                "type": "bootstrap_imported",
                "imported": imported_keys,
                "merged": merged_counts,
                "settings": self._settings_store.current.public_dict(),
                "mesh_devices": self.list_mesh_devices_with_status(),
            }
        )
        await self._emit_ui({"type": "mesh_devices_updated", "devices": self.list_mesh_devices_with_status()})
        if self.is_phone_connected:
            await self.push_sync_snapshot()
        return {
            "ok": True,
            "imported_count": len(imported_keys),
            "merged": merged_counts,
            "pc_bootstrap": {"iv": pc_iv, "ciphertext": pc_ct},
        }

    async def join_mesh_from_uri(
        self,
        uri: str,
        auto_connect: bool = True,
        http_client: httpx.AsyncClient | None = None,
    ) -> dict[str, Any]:
        """
        Joins an existing J.A.R.V.I.S. mesh created on Android, iOS/iPadOS, or another Windows PC
        by parsing its `jarvis-mesh://v2` or `jarvis-pair://v1` URI, performing AES-256-GCM bootstrap,
        adopting mesh credentials + CRDT snapshot, and dialing the host over `/ws/mesh`.
        """
        parsed = parse_pairing_uri(uri)
        ek_bytes = base64.urlsafe_b64decode(parsed["ek"] + "=" * (-len(parsed["ek"]) % 4))
        if len(ek_bytes) != 32:
            raise ValueError("Invalid ephemeral encryption key length in pairing URI.")

        self.publish_self_device(bump_updated_at=False)
        cur = self._settings_store.current
        self_rec = self._sync.db.get_mesh_device(cur.device_id) or {}
        upload_payload: dict[str, Any] = {
            "device_id": cur.device_id,
            "device_name": cur.device_name,
            "device_type": cur.device_type,
            "platform": "windows",
            "capabilities": list(WINDOWS_CAPABILITIES),
            "lan_urls": self_rec.get("lan_urls") or [],
            "vpn_urls": self_rec.get("vpn_urls") or [],
            "per_device_settings": cur.per_device_settings_dict(),
            "app_version": __version__,
            "sync_snapshot": self._sync.export_snapshot(),
        }
        # Only upload our global settings if this node was actually configured (avoid overwriting host mesh with defaults)
        if (
            cur.mesh_global_config_updated_at_ms > 0
            or cur.gemini_api_key.strip()
            or cur.open_ai_api_key.strip()
            or cur.google_refresh_token.strip()
            or cur.spotify_refresh_token.strip()
        ):
            for key in GLOBAL_CONFIG_KEYS:
                val = getattr(cur, key, "")
                if val is not None and val != "":
                    upload_payload[key] = val

        iv, ct = encrypt_bootstrap_bundle(ek_bytes, upload_payload)

        candidate_hosts: list[str] = []
        if parsed["host"]:
            candidate_hosts.append(parsed["host"])
        if parsed["vpn"] and parsed["vpn"] not in candidate_hosts:
            candidate_hosts.append(parsed["vpn"])

        resp_json: dict[str, Any] | None = None
        chosen_host = candidate_hosts[0]
        last_err: Exception | None = None

        owns_client = http_client is None
        client = http_client or httpx.AsyncClient(timeout=12.0)
        try:
            for host in candidate_hosts:
                url = f"http://{host}:{parsed['port']}/pair/bootstrap"
                try:
                    resp = await client.post(
                        url,
                        headers={"Authorization": f"Bearer {parsed['tok']}"},
                        json={"iv": iv, "ciphertext": ct},
                    )
                    if resp.status_code >= 400:
                        raise RuntimeError(f"Bootstrap rejected by {host}:{parsed['port']} (HTTP {resp.status_code}: {resp.text[:160]})")
                    resp_json = resp.json()
                    chosen_host = host
                    break
                except Exception as exc:
                    last_err = exc
        finally:
            if owns_client:
                await client.aclose()

        if resp_json is None:
            raise RuntimeError(f"Could not reach mesh host: {last_err}")

        # Adopt credentials and encrypted pc_bootstrap response
        pc_boot = resp_json.get("pc_bootstrap")
        adopted: dict[str, Any] = {}
        patch: dict[str, Any] = {"pc_bridge_token": parsed["tok"]}
        if parsed["mid"]:
            patch["mesh_id"] = parsed["mid"]

        if isinstance(pc_boot, dict) and pc_boot.get("iv") and pc_boot.get("ciphertext"):
            adopted = decrypt_bootstrap_bundle(ek_bytes, pc_boot["iv"], pc_boot["ciphertext"])
            if adopted.get("mesh_id"):
                patch["mesh_id"] = str(adopted["mesh_id"])
            if adopted.get("mesh_secret"):
                patch["mesh_secret"] = str(adopted["mesh_secret"])
            if adopted.get("mesh_token"):
                patch["pc_bridge_token"] = str(adopted["mesh_token"])
            for k in GLOBAL_CONFIG_KEYS:
                if k not in adopted or adopted[k] is None:
                    continue
                val = adopted[k]
                if k == "priority_devices":
                    patch[k] = normalize_priority_devices(val)
                elif val != "":
                    patch[k] = val
            if adopted.get("host_device_name"):
                patch["paired_phone_name"] = str(adopted["host_device_name"])
        elif parsed.get("name"):
            patch["paired_phone_name"] = parsed["name"]

        self._settings_store.update(patch)

        # Register host device record in local DB if known from URI / response
        host_id = str(adopted.get("host_device_id") or parsed.get("id") or "").strip()
        if host_id and host_id != self.self_device_id:
            now_ms = int(time.time() * 1000)
            host_lan = [f"http://{parsed['host']}:{parsed['port']}"] if parsed["host"] else []
            host_vpn = [f"http://{parsed['vpn']}:{parsed['port']}"] if parsed["vpn"] else []
            self._sync.db.upsert_mesh_device(
                {
                    "device_id": host_id,
                    "display_name": str(adopted.get("host_device_name") or parsed.get("name") or host_id),
                    "device_type": str(adopted.get("host_device_type") or parsed.get("type") or "desktop"),
                    "platform": str(adopted.get("host_platform") or parsed.get("plat") or "unknown"),
                    "capabilities": ["local_host"],
                    "lan_urls": host_lan,
                    "vpn_urls": host_vpn,
                    "per_device_settings": {},
                    "last_seen_ms": now_ms,
                    "updated_at_ms": now_ms,
                    "revoked": 0,
                }
            )

        merged_counts = {
            "memories": 0,
            "protocols": 0,
            "reminders": 0,
            "devices": 0,
            "global_config": 0,
            "token_usage": 0,
        }
        if isinstance(adopted.get("sync_snapshot"), dict):
            merged_counts = await self._apply_remote_sync_payload(adopted["sync_snapshot"], emit_ui=False)

        self.publish_self_device(bump_updated_at=False)

        if auto_connect:
            ws_url = f"ws://{chosen_host}:{parsed['port']}/ws/mesh"
            self.connect_outbound_peer(
                ws_url=ws_url,
                token=self._settings_store.current.pc_bridge_token,
                peer_device_id=host_id or None,
                peer_name=str(adopted.get("host_device_name") or parsed.get("name") or chosen_host),
            )

        devices = self.list_mesh_devices_with_status()
        cur_after = self._settings_store.current
        await self._emit_ui({"type": "settings", "settings": cur_after.public_dict()})
        await self._emit_ui({"type": "mesh_devices_updated", "devices": devices})
        await self._emit_ui(
            {
                "type": "token_usage_updated",
                "token_usage": self._sync.db.get_mesh_token_summary(cur_after.mesh_id, cur_after.cost_currency),
            }
        )
        return {
            "mesh_id": self._settings_store.current.mesh_id,
            "host": chosen_host,
            "port": parsed["port"],
            "host_device_id": host_id,
            "merged": merged_counts,
            "devices": devices,
        }

    # --- Persistent /ws/mesh & Legacy /ws/phone Multi-Peer WebSocket Connections ---

    def _cleanup_disconnected_socket(self, ws: Any) -> None:
        self._companions.pop(ws, None)
        if self._active_ws is ws:
            self._active_ws = next(reversed(self._companions), None) if self._companions else None
        self._rebuild_phone_status()
        for rid, (target_ws, fut) in list(self._pending_relays.items()):
            if target_ws is ws:
                if not fut.done():
                    fut.set_result((False, "Peer device disconnected before replying.", None))
                self._pending_relays.pop(rid, None)
                self._pending_relay_activity.pop(rid, None)

    async def handle_phone_websocket(self, ws: WebSocket) -> None:
        await ws.accept()
        now_ms = int(time.time() * 1000)
        self._companions[ws] = {
            "device_id": "",
            "device_name": self._settings_store.current.paired_phone_name or "Companion",
            "device_type": "phone",
            "platform": "android",
            "capabilities": [],
            "battery_pct": None,
            "charging": None,
            "network": None,
            "upcoming_reminders": 0,
            "app_version": "",
            "last_seen_ms": now_ms,
            "direction": "inbound",
        }
        self._active_ws = ws
        self._rebuild_phone_status()
        await self._emit_ui({"type": "phone_status", "status": self.phone_status})

        # Send v5-compatible greeting + full CRDT snapshot (preserving exact 2-frame order for legacy clients)
        s = self._settings_store.current
        local_tools = list(self._local_tool_names_provider()) if self._local_tool_names_provider else []
        await self._send_ws(
            ws,
            self._wrap_envelope(
                {
                    "type": "hello",
                    "device": s.device_type or "laptop",
                    "device_id": s.device_id,
                    "device_name": s.device_name,
                    "device_type": s.device_type,
                    "platform": "windows",
                    "capabilities": list(WINDOWS_CAPABILITIES),
                    "tool_names": local_tools,
                    "hostname": socket.gethostname(),
                    "version": __version__,
                    "app_version": __version__,
                },
                to_device_id="*",
                ttl=1,
            ),
        )
        await self._send_ws(ws, self._wrap_envelope(self._sync.build_sync_message(), to_device_id="*", ttl=1))

        try:
            while True:
                raw = await ws.receive_text()
                try:
                    msg = json.loads(raw)
                except Exception:
                    continue
                await self._dispatch_phone_message(ws, msg)
        except Exception as exc:
            log.info("Mesh/Companion WebSocket disconnected: %s", exc)
        finally:
            self._cleanup_disconnected_socket(ws)
            await self._emit_ui({"type": "phone_status", "status": self.phone_status})
            await self._emit_ui({"type": "mesh_devices_updated", "devices": self.list_mesh_devices_with_status()})

    async def _send_ws(self, ws: Any, payload: dict[str, Any]) -> bool:
        if ws is None:
            return False
        raw = json.dumps(payload, ensure_ascii=False)
        try:
            if hasattr(ws, "send_text"):
                await ws.send_text(raw)
            else:
                await ws.send(raw)
            return True
        except Exception:
            return False

    async def _send_phone(self, payload: dict[str, Any]) -> bool:
        return await self._send_ws(self._primary_ws(), payload)

    async def _broadcast_companions(self, payload: dict[str, Any], exclude: Any = None) -> bool:
        if not self._companions:
            return False
        raw = json.dumps(payload, ensure_ascii=False)
        any_ok = False
        for ws in list(self._companions.keys()):
            if ws is exclude:
                continue
            try:
                if hasattr(ws, "send_text"):
                    await ws.send_text(raw)
                else:
                    await ws.send(raw)
                any_ok = True
            except Exception:
                pass
        return any_ok

    def _find_socket_by_device_id(self, device_id: str) -> Any:
        target = (device_id or "").strip().lower()
        if not target:
            return None
        for ws, info in reversed(list(self._companions.items())):
            if str(info.get("device_id") or "").strip().lower() == target:
                return ws
        return None

    async def send_wake_claim(self, claim: WakeClaim) -> None:
        did = claim.device_id.strip() or self.self_device_id
        await self._broadcast_companions(
            self._wrap_envelope(
                {
                    "type": "wake_claim",
                    "device": claim.device,
                    "device_id": did,
                    "from_device_id": did,
                    "peak_rms": claim.peak_rms,
                    "screen_unlocked": claim.screen_unlocked,
                    "user_active_last_30s": claim.user_active_last_30s,
                    "ts_ms": claim.ts_ms,
                },
                to_device_id="*",
                ttl=3,
            )
        )

    async def push_sync_snapshot(self, exclude: Any = None) -> None:
        if self.is_phone_connected:
            msg = self._wrap_envelope(self._sync.build_sync_message(), to_device_id="*", ttl=3)
            await self._broadcast_companions(msg, exclude=exclude)

    async def send_confirm_prompt(
        self,
        confirm_id: str,
        tool_name: str,
        summary: str,
        to_device_id: str = "*",
    ) -> bool:
        target = (to_device_id or "*").strip() or "*"
        env = self._wrap_envelope(
            {
                "type": "confirm_prompt",
                "confirm_id": confirm_id,
                "tool": tool_name,
                "summary": summary,
                "from_device_name": self._settings_store.current.device_name or socket.gethostname(),
            },
            to_device_id=target,
            ttl=3,
        )
        if target != "*":
            sock = self._find_socket_by_device_id(target)
            if sock is not None:
                return await self._send_ws(sock, env)
        return await self._broadcast_companions(env)

    async def send_relay_progress(
        self,
        to_device_id: str,
        request_id: str,
        step: int,
        max_steps: int,
        tool: str,
        detail: str,
    ) -> bool:
        """Streams live step-by-step progress back to the calling device during multi-step remote execution."""
        target = (to_device_id or "*").strip() or "*"
        env = self._wrap_envelope(
            {
                "type": "relay_progress",
                "request_id": request_id,
                "step": int(step),
                "max_steps": int(max_steps),
                "tool": str(tool),
                "detail": str(detail),
                "from_device_name": self._settings_store.current.device_name or socket.gethostname(),
            },
            to_device_id=target,
            ttl=3,
        )
        if target != "*":
            sock = self._find_socket_by_device_id(target)
            if sock is not None:
                return await self._send_ws(sock, env)
        inbound_ws = self._active_inbound_relay_ws.get(request_id)
        if inbound_ws is not None:
            return await self._send_ws(inbound_ws, env)
        return await self._broadcast_companions(env)

    async def send_cancel_relay(self, exclude: Any = None) -> bool:
        """Broadcasts cross-device kill-switch so any relayed task on linked mesh peers stops immediately."""
        return await self._broadcast_companions(
            self._wrap_envelope({"type": "cancel_relay", "ts_ms": int(time.time() * 1000)}, to_device_id="*", ttl=3),
            exclude=exclude,
        )

    @staticmethod
    def _parse_confirm_action_payload(payload: dict[str, Any]) -> tuple[str, bool | None]:
        cid = str(payload.get("confirm_id") or "").strip()
        approved_raw = payload.get("approved")
        val_s = str(payload.get("value") or "").strip()
        if (not cid or approved_raw is None) and val_s:
            if ":" in val_s:
                c_part, d_part = val_s.split(":", 1)
                if not cid:
                    cid = c_part.strip()
                if approved_raw is None:
                    low_d = d_part.strip().lower()
                    if low_d in ("approve", "approved", "yes", "true", "1", "ok"):
                        approved_raw = True
                    elif low_d in ("deny", "denied", "reject", "rejected", "no", "false", "0", "cancel"):
                        approved_raw = False
            elif cid and approved_raw is None:
                low_v = val_s.lower()
                if low_v in ("approve", "approved", "yes", "true", "1", "ok"):
                    approved_raw = True
                elif low_v in ("deny", "denied", "reject", "rejected", "no", "false", "0", "cancel"):
                    approved_raw = False
        return cid, (bool(approved_raw) if approved_raw is not None else None)

    async def _call_remote_directive(
        self,
        directive: str,
        origin_device_id: str = "",
        request_id: str = "",
        speak_on_target: bool = False,
        reset_session: bool = False,
        live_caller: bool = False,
        return_preview: bool = False,
    ) -> str:
        try:
            sig = inspect.signature(self._handle_remote_directive)
            params = sig.parameters
            accepts_var_kw = any(p.kind == inspect.Parameter.VAR_KEYWORD for p in params.values())
            if accepts_var_kw or len(params) > 1:
                kwargs: dict[str, Any] = {}
                candidates = {
                    "origin_device_id": origin_device_id,
                    "request_id": request_id,
                    "speak_on_target": speak_on_target,
                    "reset_session": reset_session,
                    "live_caller": live_caller,
                    "return_preview": return_preview,
                }
                for k, v in candidates.items():
                    if accepts_var_kw or k in params:
                        kwargs[k] = v
                return await self._handle_remote_directive(directive, **kwargs)
        except Exception:
            pass
        return await self._handle_remote_directive(directive)

    async def _dispatch_universal_action(
        self,
        action: str,
        payload: dict[str, Any],
        reply_to: str = "",
        request_id: str = "",
    ) -> tuple[bool, str, dict[str, Any] | None]:
        act = action.strip().lower()
        if act == "list_tools":
            if self._list_local_tools is None:
                return False, "Tool listing is unavailable on this node.", None
            flt = str(payload.get("filter") or payload.get("value") or "").strip()
            formatted, tools_list = self._list_local_tools(flt)
            return True, formatted, {"tools": tools_list}

        if act == "invoke_tool":
            if self._handle_invoke_tool is None:
                return False, "Remote tool invocation is unavailable on this node.", None
            tool_name = str(payload.get("tool_name") or payload.get("value") or "").strip()
            if not tool_name:
                return False, "Missing 'tool_name' for invoke_tool.", None
            arguments: dict[str, Any] = {}
            if isinstance(payload.get("arguments"), dict):
                arguments = dict(payload["arguments"])
            elif payload.get("arguments_json") is not None and str(payload.get("arguments_json")).strip() != "":
                raw_json = str(payload.get("arguments_json")).strip()
                try:
                    parsed = json.loads(raw_json)
                except Exception as exc:
                    return False, f"Invalid arguments_json: {exc}", None
                if not isinstance(parsed, dict):
                    return False, "arguments_json must decode to a JSON object.", None
                arguments = parsed
            return await self._handle_invoke_tool(
                tool_name=tool_name,
                arguments=arguments,
                origin_device_id=reply_to,
                live_caller=bool(payload.get("live_caller", False)),
                return_preview=bool(payload.get("return_preview", False)),
                from_mesh=bool(payload.get("_from_mesh", False)),
                sender_name=str(payload.get("_sender_name") or ""),
            )

        if act == "confirm_action":
            cid, approved = self._parse_confirm_action_payload(payload)
            if not cid or approved is None:
                return (
                    False,
                    "confirm_action requires value='<confirm_id>:approve|deny' or confirm_id + approved.",
                    None,
                )
            if self._handle_confirm_action is not None:
                ok, out, data = await self._handle_confirm_action(cid, approved)
                if ok or (data is not None) or ("not found" not in out.lower()):
                    return ok, out, data
            if self._resolve_confirm(cid, approved):
                verb = "Approved" if approved else "Denied"
                return True, f"{verb} confirmation {cid}.", {"confirm_id": cid, "approved": approved}
            return False, f"Confirmation '{cid}' not found or expired.", None

        if act == "run_directive":
            directive = str(payload.get("directive") or payload.get("value") or payload.get("text") or "").strip()
            reply = await self._call_remote_directive(
                directive,
                origin_device_id=reply_to,
                request_id=request_id,
                speak_on_target=bool(payload.get("speak_on_target", False)),
                reset_session=bool(payload.get("reset_session", False)),
                live_caller=bool(payload.get("live_caller", False)),
                return_preview=bool(payload.get("return_preview", False)),
            )
            return True, reply or "Completed on PC.", None

        ok, out = await self._handle_remote_action(act, payload)
        return ok, out, None

    async def execute_local_action(self, action: str, payload: dict[str, Any]) -> tuple[bool, str, dict[str, Any] | None]:
        """Executes an action locally on this Windows device with zero network round-trip."""
        return await self._dispatch_universal_action(action, payload, reply_to=self.self_device_id, request_id="")

    async def ping_device(self, device_id: str) -> tuple[bool, str]:
        """Pings / rings a specific mesh device (self or any remote peer)."""
        resolved = self.resolve_target_devices(device_id)
        if not resolved:
            return False, f"Mesh device '{device_id}' not found."
        target = resolved[0]
        if target.get("is_self"):
            ok, out, _ = await self.execute_local_action("ring_locator", {})
            return ok, out
        ok, out, _ = await self.relay_to_device(target["device_id"], "ring_locator", {}, timeout_sec=15.0)
        return ok, out

    async def relay_to_phone(self, action: str, payload: dict[str, Any], timeout_sec: float = 20.0) -> tuple[bool, str]:
        ok, msg, _ = await self.relay_to_phone_data(action, payload, timeout_sec=timeout_sec)
        return ok, msg

    def _pick_relay_target(self, target_hint: str | None = None) -> tuple[Any, str | None]:
        """Returns (socket_or_None, target_device_id_or_None) using unified priority resolution."""
        hint = (target_hint or "").strip()
        if hint:
            sock = self._find_socket_by_device_id(hint)
            if sock is not None:
                return sock, str(self._companions[sock].get("device_id") or hint)
            resolved, _meta = self.resolve_target_devices_with_meta(hint)
            for dev in resolved:
                if not dev.get("is_self"):
                    did = str(dev.get("device_id") or "").strip()
                    sock = self._find_socket_by_device_id(did)
                    if sock is not None:
                        return sock, did
                    if did.startswith("legacy_peer_"):
                        dname = str(dev.get("display_name") or "").strip().lower()
                        for ws, info in self._companions.items():
                            if str(info.get("device_name") or "").strip().lower() == dname:
                                return ws, str(info.get("device_id") or "") or None
                    return None, did or None
            return None, None
        resolved, _meta = self.resolve_target_devices_with_meta(None)
        for dev in resolved:
            if not dev.get("is_self"):
                did = str(dev.get("device_id") or "").strip()
                sock = self._find_socket_by_device_id(did)
                if sock is not None:
                    return sock, did
        primary = self._primary_ws()
        if primary is not None:
            return primary, str(self._companions[primary].get("device_id") or "") or None
        return None, None

    async def relay_to_device(
        self,
        target_device: str | None,
        action: str,
        payload: dict[str, Any],
        timeout_sec: float = 20.0,
        idle_timeout_sec: float | None = None,
        hard_cap_sec: float | None = None,
    ) -> tuple[bool, str, dict[str, Any] | None]:
        """
        Routes a tool action to a specific device by device_id, display_name, device_type, or 'self'.
        Executes locally if targeting Self; sends directly if connected; multi-hop forwards otherwise.
        For `run_directive`, uses a 95s idle timeout (reset on every inbound `relay_progress`) with a 180s hard cap.
        """
        resolved, resolve_meta = self.resolve_target_devices_with_meta(target_device)
        if target_device and len(resolved) == 1 and resolved[0].get("is_self"):
            ok_loc, out_loc, data_loc = await self.execute_local_action(action, payload)
            fb_name = resolve_meta.get("fallback_from_priority_name")
            if ok_loc and fb_name:
                cat = resolve_meta.get("priority_category") or "device"
                out_loc = f"{out_loc} (Note: priority {cat} '{fb_name}' is offline; routed to '{resolved[0]['display_name']}')"
            return ok_loc, out_loc, data_loc

        chosen_dev = next((d for d in resolved if not d.get("is_self")), None)
        target_ws, target_id = self._pick_relay_target(target_device)
        if target_ws is None and not (target_id and self._companions):
            off_prio = resolve_meta.get("offline_priority_name")
            if off_prio:
                cat = resolve_meta.get("priority_category") or "device"
                return False, f"Priority {cat} '{off_prio}' is currently offline.", None
            if target_device:
                return False, f"Target mesh device '{target_device}' is offline or not connected.", None
            return False, "No companion device is connected.", None

        def _append_fallback_note(res: tuple[bool, str, dict[str, Any] | None]) -> tuple[bool, str, dict[str, Any] | None]:
            fb_name = resolve_meta.get("fallback_from_priority_name")
            if fb_name and chosen_dev is not None and res[0]:
                cat = resolve_meta.get("priority_category") or "device"
                chosen_name = str(chosen_dev.get("display_name") or target_id or "peer")
                return res[0], f"{res[1]} (Note: priority {cat} '{fb_name}' is offline; routed to '{chosen_name}')", res[2]
            return res

        rid = f"rel_{uuid.uuid4().hex[:10]}"
        loop = asyncio.get_running_loop()
        fut: asyncio.Future[tuple[bool, str, dict[str, Any] | None]] = loop.create_future()
        started = time.monotonic()
        self._pending_relays[rid] = (target_ws, fut)
        self._pending_relay_activity[rid] = started

        env = self._wrap_envelope(
            {"type": "relay_tool", "request_id": rid, "action": action, "payload": payload},
            to_device_id=target_id or "*",
            ttl=3,
        )
        if target_ws is not None:
            sent = await self._send_ws(target_ws, env)
        else:
            # Multi-hop forward through connected mesh host sockets
            sent = await self._broadcast_companions(env)

        if not sent:
            self._pending_relays.pop(rid, None)
            self._pending_relay_activity.pop(rid, None)
            return False, "Failed to send command to target mesh device.", None

        if action == "run_directive":
            idle_timeout = float(idle_timeout_sec) if idle_timeout_sec is not None else 95.0
            hard_cap = float(hard_cap_sec) if hard_cap_sec is not None else max(180.0, float(timeout_sec))
        else:
            idle_timeout = float(idle_timeout_sec) if idle_timeout_sec is not None else float(timeout_sec)
            hard_cap = float(hard_cap_sec) if hard_cap_sec is not None else max(idle_timeout, float(timeout_sec))

        try:
            while True:
                if fut.done():
                    return _append_fallback_note(fut.result())
                now = time.monotonic()
                last_act = self._pending_relay_activity.get(rid, started)
                rem_idle = idle_timeout - (now - last_act)
                rem_hard = hard_cap - (now - started)
                wait_for = min(rem_idle, rem_hard)
                if wait_for <= 0.0:
                    self._pending_relays.pop(rid, None)
                    self._pending_relay_activity.pop(rid, None)
                    return (
                        False,
                        f"Timed out waiting ({int(hard_cap if rem_hard <= 0 else idle_timeout)}s) for mesh device response.",
                        None,
                    )
                slice_sec = min(wait_for, 0.25)
                done, _ = await asyncio.wait({fut}, timeout=slice_sec)
                if done:
                    return _append_fallback_note(fut.result())
        finally:
            self._pending_relay_activity.pop(rid, None)

    async def relay_to_phone_data(
        self, action: str, payload: dict[str, Any], timeout_sec: float = 20.0
    ) -> tuple[bool, str, dict[str, Any] | None]:
        target_hint = str(payload.get("target_device") or "").strip() or None
        return await self.relay_to_device(target_hint, action, payload, timeout_sec=timeout_sec)

    # --- Sync Payload Application (CRDT Devices + Encrypted Global Config) ---

    async def _apply_remote_sync_payload(self, payload: dict[str, Any], emit_ui: bool = True) -> dict[str, int]:
        if not isinstance(payload, dict):
            return {
                "memories": 0,
                "protocols": 0,
                "reminders": 0,
                "devices": 0,
                "global_config": 0,
                "token_usage": 0,
            }

        self_id = self.self_device_id
        self_before = self._sync.db.get_mesh_device(self_id)
        self_ts_before = int(self_before["updated_at_ms"]) if self_before else 0
        prev_currency = self._settings_store.current.cost_currency

        counts = self._sync.apply_remote_snapshot(payload)
        settings_changed = False

        # 1) Check if remote mesh_devices updated Self (rename, device_type, per_device_settings, or revoked)
        if counts.get("devices", 0) > 0:
            self_after = self._sync.db.get_mesh_device(self_id)
            if self_after is not None and int(self_after.get("updated_at_ms") or 0) > self_ts_before:
                if int(self_after.get("revoked") or 0) == 1:
                    log.warning("This device (%s) was revoked by mesh peer — leaving mesh cleanly.", self_id)
                    await self.leave_mesh_cleanly()
                    return counts
                patch: dict[str, Any] = {}
                if self_after.get("display_name"):
                    patch["device_name"] = sanitize_device_name(self_after["display_name"])
                if self_after.get("device_type") in DEVICE_TYPES:
                    patch["device_type"] = self_after["device_type"]
                pds = self_after.get("per_device_settings") or {}
                if isinstance(pds, dict):
                    for k in PER_DEVICE_SETTING_KEYS:
                        if k in pds and pds[k] is not None:
                            patch[k] = pds[k]
                if patch:
                    self._settings_store.update(patch)
                    settings_changed = True

            # Refresh connected peer display names from CRDT if renamed remotely
            for info in self._companions.values():
                did = str(info.get("device_id") or "").strip()
                if did:
                    rec = self._sync.db.get_mesh_device(did)
                    if rec:
                        info["device_name"] = rec["display_name"]
                        info["device_type"] = rec["device_type"]
            self._rebuild_phone_status()

        # 2) Check if newer encrypted mesh_global_config arrived -> decrypt with mesh_secret & apply!
        priority_changed = False
        if counts.get("global_config", 0) > 0:
            gc = self._sync.db.get_mesh_global_config()
            if gc and gc.get("iv") and gc.get("ciphertext"):
                try:
                    plain = decrypt_global_config(self._settings_store.current.mesh_secret, gc["iv"], gc["ciphertext"])
                    cur = self._settings_store.current
                    prev_prio = normalize_priority_devices(cur.priority_devices)
                    g_patch: dict[str, Any] = {"mesh_global_config_updated_at_ms": int(gc["updated_at_ms"])}
                    for k in GLOBAL_CONFIG_KEYS:
                        if k not in plain or plain[k] is None:
                            continue
                        val = plain[k]
                        if k == "priority_devices":
                            g_patch[k] = normalize_priority_devices(val)
                            continue
                        # Protect non-empty local secrets from accidental blank wipe
                        if k in SECRET_FIELDS and val == "" and getattr(cur, k, ""):
                            continue
                        g_patch[k] = val
                    self._settings_store.update(g_patch)
                    if "priority_devices" in g_patch and g_patch["priority_devices"] != prev_prio:
                        priority_changed = True
                        self._rebuild_phone_status()
                    settings_changed = True
                except Exception as exc:
                    log.warning("Could not decrypt incoming mesh_global_config: %s", exc)

        currency_changed = self._settings_store.current.cost_currency != prev_currency
        if emit_ui:
            if settings_changed:
                await self._emit_ui({"type": "settings", "settings": self._settings_store.current.public_dict()})
            if counts.get("devices", 0) > 0 or priority_changed:
                await self._emit_ui({"type": "phone_status", "status": self.phone_status})
                await self._emit_ui({"type": "mesh_devices_updated", "devices": self.list_mesh_devices_with_status()})
            if counts.get("reminders", 0) > 0:
                await self._emit_ui({"type": "reminders_updated"})
            if counts.get("notes", 0) > 0:
                notes_mgr = getattr(self, "_notes_manager", None)
                if notes_mgr is not None:
                    await notes_mgr.on_external_sync_merge()
                else:
                    await self._emit_ui({"type": "notes_updated", "notes": self._sync.db.list_notes()})
            if counts.get("token_usage", 0) > 0 or currency_changed:
                cur_s = self._settings_store.current
                await self._emit_ui(
                    {
                        "type": "token_usage_updated",
                        "token_usage": self._sync.db.get_mesh_token_summary(cur_s.mesh_id, cur_s.cost_currency),
                    }
                )
            if sum(counts.values()) > 0:
                await self._emit_ui({"type": "sync_updated", "merged": counts})
        return counts

    # --- Inbound Message Dispatch & Loop-Free Multi-Hop Forwarding ---

    async def _dispatch_phone_message(self, ws: Any, msg: dict[str, Any]) -> None:
        mtype = str(msg.get("type") or "")
        now_ms = int(time.time() * 1000)

        # 1) Loop-free deduplication by msg_id (60-second TTL)
        msg_id = str(msg.get("msg_id") or "").strip()
        if msg_id and self._mark_and_check_seen(msg_id):
            return

        info = self._companions.get(ws)
        if info is not None:
            info["last_seen_ms"] = now_ms
            from_id = str(msg.get("from_device_id") or "").strip()
            if from_id and not info.get("device_id"):
                info["device_id"] = from_id
        self._active_ws = ws

        to_device_id = str(msg.get("to_device_id") or "").strip()
        try:
            ttl = int(msg.get("ttl")) if msg.get("ttl") is not None else 3
        except Exception:
            ttl = 3

        # 2) Handle relay_result & relay_progress first (may match a local pending relay OR a forwarded multi-hop relay)
        if mtype == "relay_result":
            rid = str(msg.get("request_id") or "")
            entry = self._pending_relays.pop(rid, None)
            self._pending_relay_activity.pop(rid, None)
            if entry is not None:
                _target_ws, fut = entry
                if not fut.done():
                    data = msg.get("data") if isinstance(msg.get("data"), dict) else None
                    fut.set_result((bool(msg.get("success", True)), str(msg.get("output") or ""), data))
                return
            fwd = self._forwarded_relays.pop(rid, None)
            if fwd is not None:
                origin_ws, _ts = fwd
                fwd_msg = dict(msg)
                if ttl > 1:
                    fwd_msg["ttl"] = ttl - 1
                await self._send_ws(origin_ws, fwd_msg)
                return

        if mtype == "relay_progress":
            rid = str(msg.get("request_id") or "")
            if rid and rid in self._pending_relays:
                self._pending_relay_activity[rid] = time.monotonic()
            elif rid and rid in self._forwarded_relays:
                origin_ws, _ts = self._forwarded_relays[rid]
                self._forwarded_relays[rid] = (origin_ws, time.monotonic())
                fwd_msg = dict(msg)
                if ttl > 1:
                    fwd_msg["ttl"] = ttl - 1
                await self._send_ws(origin_ws, fwd_msg)
                return
            if not to_device_id or to_device_id in ("*", self.self_device_id) or (rid and rid in self._pending_relays):
                from_id = str(msg.get("from_device_id") or (info.get("device_id") if info else "") or "")
                from_name = str(msg.get("from_device_name") or "").strip()
                if not from_name and from_id:
                    rec = self._sync.db.get_mesh_device(from_id)
                    from_name = str(rec["display_name"]) if rec else ""
                if not from_name and info is not None:
                    from_name = str(info.get("device_name") or "")
                await self._emit_ui(
                    {
                        "type": "relay_progress",
                        "request_id": rid,
                        "from_device_id": from_id,
                        "from_device_name": from_name or "Mesh Device",
                        "step": int(msg.get("step") or 0),
                        "max_steps": int(msg.get("max_steps") or 0),
                        "tool": str(msg.get("tool") or ""),
                        "detail": str(msg.get("detail") or ""),
                    }
                )
                return

        # 3) Targeted multi-hop forwarding when to_device_id is another specific node
        if to_device_id and to_device_id != "*" and to_device_id != self.self_device_id:
            if mtype == "relay_tool" and msg.get("request_id"):
                self._forwarded_relays[str(msg["request_id"])] = (ws, time.monotonic())
            target_sock = self._find_socket_by_device_id(to_device_id)
            if target_sock is not None and target_sock is not ws:
                fwd_msg = dict(msg)
                fwd_msg["ttl"] = max(1, ttl - 1)
                await self._send_ws(target_sock, fwd_msg)
            elif ttl > 1 and len(self._companions) > 1:
                fwd_msg = dict(msg)
                fwd_msg["ttl"] = ttl - 1
                await self._broadcast_companions(fwd_msg, exclude=ws)
            return

        # 4) Handle locally
        if mtype in ("hello", "heartbeat"):
            if info is not None:
                peer_id = str(msg.get("device_id") or msg.get("from_device_id") or info.get("device_id") or "").strip()
                if peer_id and peer_id != self.self_device_id:
                    info["device_id"] = peer_id
                    # Cancel duplicate outbound loop if an inbound connection arrived from the same peer
                    if info.get("direction") == "inbound":
                        dup_task = self._outbound_tasks.pop(peer_id, None)
                        if dup_task is not None and not dup_task.done():
                            dup_task.cancel()
                if msg.get("device_type"):
                    info["device_type"] = str(msg["device_type"])
                if msg.get("platform"):
                    info["platform"] = str(msg["platform"])
                if isinstance(msg.get("capabilities"), list):
                    info["capabilities"] = [str(c) for c in msg["capabilities"]]
                if isinstance(msg.get("tool_names"), list):
                    info["tool_names"] = [str(t) for t in msg["tool_names"]]
                if msg.get("device_name"):
                    incoming_name = str(msg["device_name"])
                    # Prefer CRDT-stored name if already renamed in mesh_devices
                    existing_rec = self._sync.db.get_mesh_device(peer_id) if peer_id else None
                    info["device_name"] = existing_rec["display_name"] if existing_rec else incoming_name
                    if len(self._companions) == 1 and self._settings_store.current.paired_phone_name != info["device_name"]:
                        self._settings_store.update({"paired_phone_name": info["device_name"]})
                if msg.get("battery_pct") is not None:
                    info["battery_pct"] = int(msg["battery_pct"])
                if msg.get("charging") is not None:
                    info["charging"] = bool(msg["charging"])
                if msg.get("network") is not None:
                    info["network"] = str(msg["network"])
                if msg.get("upcoming_reminders") is not None:
                    info["upcoming_reminders"] = int(msg["upcoming_reminders"])
                if msg.get("app_version") or msg.get("version"):
                    info["app_version"] = str(msg.get("app_version") or msg.get("version"))

                if peer_id and peer_id != self.self_device_id:
                    self._sync.db.touch_mesh_device_telemetry(
                        device_id=peer_id,
                        display_name=info.get("device_name"),
                        device_type=info.get("device_type"),
                        platform=info.get("platform"),
                        capabilities=(info.get("capabilities") if isinstance(msg.get("capabilities"), list) else None),
                        lan_urls=(msg.get("lan_urls") if isinstance(msg.get("lan_urls"), list) else None),
                        vpn_urls=(msg.get("vpn_urls") if isinstance(msg.get("vpn_urls"), list) else None),
                        battery_pct=info.get("battery_pct"),
                        charging=info.get("charging"),
                        app_version=info.get("app_version"),
                        last_seen_ms=now_ms,
                    )

            self._rebuild_phone_status()
            await self._emit_ui({"type": "phone_status", "status": self.phone_status})
            if mtype == "hello":
                await self._emit_ui({"type": "mesh_devices_updated", "devices": self.list_mesh_devices_with_status()})
            if mtype == "heartbeat":
                await self._send_ws(ws, {"type": "heartbeat_ack", "ts_ms": now_ms})

        elif mtype == "wake_claim":
            if self._settings_store.current.jarvis_enabled:
                claim = WakeClaim(
                    device=str(msg.get("device") or "phone"),
                    peak_rms=float(msg.get("peak_rms") or 0.0),
                    screen_unlocked=bool(msg.get("screen_unlocked", False)),
                    user_active_last_30s=bool(msg.get("user_active_last_30s", False)),
                    ts_ms=int(msg.get("ts_ms") or now_ms),
                    device_id=str(msg.get("device_id") or msg.get("from_device_id") or ""),
                )
                self._arbitrator.on_peer_claim(claim)
            if len(self._companions) > 1 and ttl > 1:
                fwd = dict(msg)
                if "ttl" in fwd:
                    fwd["ttl"] = ttl - 1
                await self._broadcast_companions(fwd, exclude=ws)

        elif mtype in ("wake", "remote_command"):
            if not self._settings_store.current.jarvis_enabled:
                rid = str(msg.get("request_id") or "")
                if rid:
                    reply_to = str(msg.get("from_device_id") or "")
                    res_msg: dict[str, Any] = {
                        "type": "relay_result",
                        "request_id": rid,
                        "success": False,
                        "output": "J.A.R.V.I.S. is currently switched OFF.",
                    }
                    if reply_to:
                        res_msg = self._wrap_envelope(res_msg, to_device_id=reply_to, ttl=3)
                    await self._send_ws(ws, res_msg)
                return
            if mtype == "remote_command":
                cmd_text = str(msg.get("directive") or msg.get("command") or msg.get("text") or "").strip()
                rid = str(msg.get("request_id") or "")
                reply_to = str(msg.get("from_device_id") or "")
                if cmd_text:
                    asyncio.create_task(
                        self._execute_inbound_phone_relay(
                            ws,
                            rid,
                            "run_directive",
                            {"directive": cmd_text, "_from_mesh": True},
                            reply_to=reply_to,
                        )
                    )

        elif mtype == "intercom":
            intercom_msg = str(msg.get("message") or "").strip()
            from_id = str(msg.get("from_device_id") or "").strip()
            sender = str(msg.get("sender_name") or "").strip()
            if not sender and from_id:
                rec = self._sync.db.get_mesh_device(from_id)
                sender = str(rec["display_name"]) if rec else from_id
            sender = sender or (str(info.get("device_name")) if info else "Mesh Device")
            speak_flag = bool(msg.get("speak", True))
            if intercom_msg and self._handle_intercom is not None:
                asyncio.create_task(self._handle_intercom(sender, intercom_msg, speak_flag))
            if to_device_id == "*" and ttl > 1 and len(self._companions) > 1:
                fwd = dict(msg)
                fwd["ttl"] = ttl - 1
                await self._broadcast_companions(fwd, exclude=ws)

        elif mtype == "clipboard_push":
            if to_device_id == "*" and ttl > 1 and len(self._companions) > 1:
                fwd = dict(msg)
                fwd["ttl"] = ttl - 1
                await self._broadcast_companions(fwd, exclude=ws)
            # Strictly respect master power switch & opt-in live_clipboard_auto_sync (OFF by default!)
            if self._settings_store.current.jarvis_enabled and self._settings_store.current.live_clipboard_auto_sync:
                clip_txt = str(msg.get("text") or "")[:8000]
                if clip_txt:
                    digest = str(msg.get("sha256") or compute_clipboard_sha256(clip_txt))
                    now_m = time.monotonic()
                    self._prune_clip_hashes(now_m)
                    if digest not in self._recent_mesh_clip_hashes and digest != self._last_local_clip_hash:
                        self._recent_mesh_clip_hashes[digest] = now_m
                        self._last_local_clip_hash = digest
                        set_fn = self._set_clipboard_fn
                        if set_fn is None:
                            from ..tools.phone_relay import set_windows_clipboard_sync

                            set_fn = set_windows_clipboard_sync
                        await asyncio.to_thread(set_fn, clip_txt)
                        sender = str(msg.get("sender_name") or (info.get("device_name") if info else "") or "Mesh Device")
                        await self._emit_ui({"type": "mesh_toast", "message": f"Clipboard synced from {sender}"})

        elif mtype == "sync_delta":
            counts = await self._apply_remote_sync_payload(msg.get("payload") or {}, emit_ui=True)
            if len(self._companions) > 1 and ttl > 1:
                if msg_id and (to_device_id == "*" or sum(counts.values()) > 0):
                    # Preserve original msg_id with decremented TTL for guaranteed loop-free propagation
                    fwd = dict(msg)
                    fwd["ttl"] = ttl - 1
                    await self._broadcast_companions(fwd, exclude=ws)
                elif not msg_id and sum(counts.values()) > 0:
                    await self.push_sync_snapshot(exclude=ws)

        elif mtype == "device_update":
            dev = msg.get("device")
            if isinstance(dev, dict):
                await self._apply_remote_sync_payload({"devices": [dev]}, emit_ui=True)
            if to_device_id == "*" and ttl > 1 and len(self._companions) > 1:
                fwd = dict(msg)
                fwd["ttl"] = ttl - 1
                await self._broadcast_companions(fwd, exclude=ws)

        elif mtype == "ping_device":
            asyncio.create_task(self._handle_remote_action("ring_locator", {}))
            await self._emit_ui({"type": "device_pinged", "from_device_id": msg.get("from_device_id") or ""})
            if to_device_id == "*" and ttl > 1 and len(self._companions) > 1:
                fwd = dict(msg)
                fwd["ttl"] = ttl - 1
                await self._broadcast_companions(fwd, exclude=ws)

        elif mtype == "confirm_reply":
            cid = str(msg.get("confirm_id") or "").strip()
            approved = bool(msg.get("approved", False))
            resolved = self._resolve_confirm(cid or None, approved)
            if not resolved and cid and self._handle_confirm_action is not None:
                asyncio.create_task(self._handle_confirm_action(cid, approved))

        elif mtype == "confirm_prompt":
            cid = str(msg.get("confirm_id") or "")
            tool_name = str(msg.get("tool") or "phone_action")
            summary = str(msg.get("summary") or "confirm companion action")
            from_id = str(msg.get("from_device_id") or "")
            from_name = str(msg.get("from_device_name") or (info.get("device_name") if info else "") or "Phone")
            if self._handle_remote_confirm_prompt is not None:
                asyncio.create_task(
                    self._forward_confirm_prompt_to_laptop(
                        ws, cid, tool_name, summary, reply_to=from_id, from_device_name=from_name
                    )
                )

        elif mtype == "cancel_relay":
            log.info("Received cross-device cancel_relay from peer!")
            if self._handle_remote_cancel is not None:
                asyncio.create_task(self._handle_remote_cancel())
            if len(self._companions) > 1 and ttl > 1:
                if msg_id:
                    fwd = dict(msg)
                    fwd["ttl"] = ttl - 1
                    await self._broadcast_companions(fwd, exclude=ws)
                else:
                    await self.send_cancel_relay(exclude=ws)

        elif mtype == "phone_notification":
            if self._handle_phone_notification is not None:
                app_name = str(msg.get("app") or "Phone")
                title = str(msg.get("title") or app_name)
                text = str(msg.get("text") or "")
                asyncio.create_task(self._handle_phone_notification(app_name, title, text))

        elif mtype == "relay_tool":
            rid = str(msg.get("request_id") or "")
            action = str(msg.get("action") or "").strip().lower()
            payload = dict(msg.get("payload") or {})
            reply_to = str(msg.get("from_device_id") or "")
            sender_name = str(payload.get("sender_name") or "").strip()
            if not sender_name and reply_to:
                rec = self._sync.db.get_mesh_device(reply_to)
                sender_name = str(rec["display_name"]) if rec else ""
            if not sender_name and info is not None:
                sender_name = str(info.get("device_name") or "")
            payload["_from_mesh"] = True
            payload["_sender_name"] = sender_name or "Mesh Device"
            asyncio.create_task(self._execute_inbound_phone_relay(ws, rid, action, payload, reply_to=reply_to))

    async def _forward_confirm_prompt_to_laptop(
        self,
        ws: Any,
        confirm_id: str,
        tool_name: str,
        summary: str,
        reply_to: str = "",
        from_device_name: str = "",
    ) -> None:
        approved = False
        try:
            if self._handle_remote_confirm_prompt is not None:
                approved = await self._handle_remote_confirm_prompt(confirm_id, tool_name, summary)
        except Exception as exc:
            log.warning("Remote confirmation passthrough error: %s", exc)
        reply_payload: dict[str, Any] = {
            "type": "confirm_reply",
            "confirm_id": confirm_id,
            "approved": bool(approved),
        }
        if reply_to:
            reply_payload = self._wrap_envelope(reply_payload, to_device_id=reply_to, ttl=3)
        await self._send_ws(ws, reply_payload)

    async def _execute_inbound_phone_relay(
        self,
        ws: Any,
        request_id: str,
        action: str,
        payload: dict[str, Any],
        reply_to: str = "",
    ) -> None:
        data: dict[str, Any] | None = None
        if request_id:
            self._active_inbound_relay_ws[request_id] = ws
        try:
            ok, out, data = await self._dispatch_universal_action(
                action,
                payload,
                reply_to=reply_to,
                request_id=request_id,
            )
        except Exception as exc:
            ok, out, data = False, f"PC relay error: {exc}", None
        finally:
            if request_id:
                self._active_inbound_relay_ws.pop(request_id, None)
        res_msg: dict[str, Any] = {
            "type": "relay_result",
            "request_id": request_id,
            "success": ok,
            "output": out,
        }
        if data is not None:
            res_msg["data"] = data
        if reply_to:
            res_msg = self._wrap_envelope(res_msg, to_device_id=reply_to, ttl=3)
        await self._send_ws(ws, res_msg)


# Unified Mesh alias for Stage A v5.0.0
MeshHub = PhoneLinkHub
