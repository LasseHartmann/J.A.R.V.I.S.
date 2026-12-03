"""
Phone Link Hub:
  - mDNS advertiser (_jarvis-link._tcp.local.) via zeroconf
  - 1-Scan QR Pairing URI + AES-256-GCM encrypted bootstrap decryption
  - Persistent /ws/phone WebSocket connection (heartbeats, wake arbitration, CRDT sync, command relay)
  - Backward-compatible REST /health, /status, /action
"""

from __future__ import annotations

import asyncio
import base64
import io
import json
import logging
import secrets
import socket
import time
import urllib.parse
import uuid
from dataclasses import dataclass
from typing import Any, Awaitable, Callable

import qrcode
import qrcode.image.svg
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from fastapi import WebSocket

from .. import __version__
from ..config import SettingsStore
from .arbitration import WakeArbitrator, WakeClaim
from .sync_engine import SyncEngine

log = logging.getLogger("jarvis.link")

SERVICE_TYPE = "_jarvis-link._tcp.local."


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


@dataclass
class PairingSession:
    ephemeral_key_bytes: bytes
    ephemeral_key_b64: str
    expires_at: float
    pc_id: str


def decrypt_bootstrap_bundle(ek_bytes: bytes, iv_b64: str, ciphertext_b64: str) -> dict[str, Any]:
    """Decrypts an AES-256-GCM bootstrap bundle uploaded by Jarvis Android after QR scan."""
    iv = base64.urlsafe_b64decode(iv_b64 + "=" * (-len(iv_b64) % 4))
    ct = base64.urlsafe_b64decode(ciphertext_b64 + "=" * (-len(ciphertext_b64) % 4))
    plain = AESGCM(ek_bytes).decrypt(iv, ct, None)
    return json.loads(plain.decode("utf-8"))


def encrypt_bootstrap_bundle(ek_bytes: bytes, payload: dict[str, Any]) -> tuple[str, str]:
    """Helper used by tests (and matches Android's AES/GCM/NoPadding encryption)."""
    iv = secrets.token_bytes(12)
    raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    ct = AESGCM(ek_bytes).encrypt(iv, raw, None)
    return (
        base64.urlsafe_b64encode(iv).decode("ascii").rstrip("="),
        base64.urlsafe_b64encode(ct).decode("ascii").rstrip("="),
    )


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

        self._companions: dict[WebSocket, dict[str, Any]] = {}
        self._active_ws: WebSocket | None = None
        self._pending_relays: dict[str, tuple[WebSocket, asyncio.Future[tuple[bool, str, dict[str, Any] | None]]]] = {}
        self._pairing: PairingSession | None = None
        self._zeroconf: Any = None
        self._zc_info: Any = None
        self._pc_id = f"pc_{uuid.getnode() & 0xFFFFFF:06x}"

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

    @property
    def _phone_ws(self) -> WebSocket | None:
        return self._primary_ws()

    @property
    def is_phone_connected(self) -> bool:
        return bool(self._companions)

    @property
    def phone_status(self) -> dict[str, Any]:
        return dict(self._phone_status)

    def _primary_ws(self) -> WebSocket | None:
        if self._active_ws is not None and self._active_ws in self._companions:
            return self._active_ws
        if self._companions:
            return next(reversed(self._companions))
        return None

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

    async def unlink_phone(self) -> None:
        """Unlinks all paired companion devices and returns Windows to pure standalone mode."""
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
                fut.set_result((False, "Companion unlinked.", None))
            self._pending_relays.pop(rid, None)
        self._settings_store.update({"paired_phone_name": "", "pc_bridge_token": secrets.token_urlsafe(24)})
        self._rebuild_phone_status()
        self._phone_status["last_seen_ms"] = 0
        await self._emit_ui({"type": "phone_status", "status": self.phone_status})
        await self._emit_ui({"type": "settings", "settings": self._settings_store.current.public_dict()})

    # --- mDNS Advertisement ---

    def start_mdns(self, port: int) -> None:
        try:
            from zeroconf import ServiceInfo, Zeroconf

            ip = detect_lan_ipv4()
            hostname = socket.gethostname()
            safe_name = f"Jarvis-{hostname}.{SERVICE_TYPE}"
            info = ServiceInfo(
                type_=SERVICE_TYPE,
                name=safe_name,
                addresses=[socket.inet_aton(ip)],
                port=port,
                properties={
                    b"version": __version__.encode("utf-8"),
                    b"name": hostname.encode("utf-8"),
                    b"id": self._pc_id.encode("utf-8"),
                },
                server=f"{hostname}.local.",
            )
            zc = Zeroconf()
            zc.register_service(info)
            self._zeroconf = zc
            self._zc_info = info
            log.info("mDNS registered %s at %s:%d", safe_name, ip, port)
        except Exception as exc:
            log.warning("mDNS advertisement unavailable: %s", exc)

    def stop_mdns(self) -> None:
        if self._zeroconf is not None:
            try:
                if self._zc_info is not None:
                    self._zeroconf.unregister_service(self._zc_info)
                self._zeroconf.close()
            except Exception:
                pass
            self._zeroconf = None
            self._zc_info = None

    # --- 1-Scan QR Pairing & Bootstrap ---

    def create_pairing_qr(self) -> dict[str, Any]:
        s = self._settings_store.current
        ip = detect_lan_ipv4()
        hostname = socket.gethostname()
        ek_bytes = secrets.token_bytes(32)
        ek_b64 = base64.urlsafe_b64encode(ek_bytes).decode("ascii").rstrip("=")
        expires_at = time.time() + 300.0
        self._pairing = PairingSession(
            ephemeral_key_bytes=ek_bytes,
            ephemeral_key_b64=ek_b64,
            expires_at=expires_at,
            pc_id=self._pc_id,
        )
        params = urllib.parse.urlencode(
            {
                "host": ip,
                "port": str(s.server_port),
                "mdns": hostname,
                "tok": s.pc_bridge_token,
                "ek": ek_b64,
                "id": self._pc_id,
            }
        )
        uri = f"jarvis-pair://v1?{params}"

        qr = qrcode.QRCode(border=2, box_size=8)
        qr.add_data(uri)
        qr.make(fit=True)
        svg_buf = io.BytesIO()
        qr.make_image(image_factory=qrcode.image.svg.SvgPathImage).save(svg_buf)
        svg_b64 = base64.b64encode(svg_buf.getvalue()).decode("ascii")

        return {
            "uri": uri,
            "qr_svg_data_url": f"data:image/svg+xml;base64,{svg_b64}",
            "host": ip,
            "port": s.server_port,
            "hostname": hostname,
            "token": s.pc_bridge_token,
            "expires_in_sec": 300,
        }

    async def handle_bootstrap_upload(self, iv_b64: str, ciphertext_b64: str) -> dict[str, Any]:
        sess = self._pairing
        if sess is None or time.time() > sess.expires_at:
            raise ValueError("Pairing QR code expired. Re-open 'Link Phone (QR)' on Windows to refresh.")
        bundle = decrypt_bootstrap_bundle(sess.ephemeral_key_bytes, iv_b64, ciphertext_b64)

        patch: dict[str, Any] = {}
        mapping = {
            "gemini_api_key": "gemini_api_key",
            "gemini_model": "gemini_model",
            "voice_profile": "voice_profile",
            "hud_color_theme": "hud_color_theme",
            "persona_style": "persona_style",
            "language_mode": "language_mode",
            "user_title": "user_title",
            "wake_word_model": "wake_word_model",
            "voiceprint_lock_enabled": "voiceprint_lock_enabled",
            "voiceprint_sensitivity": "voiceprint_sensitivity",
            "enrolled_voiceprints_json": "enrolled_voiceprints_json",
            "home_assistant_url": "home_assistant_url",
            "home_assistant_token": "home_assistant_token",
            "alexa_voice_monkey_token": "alexa_voice_monkey_token",
            "alexa_default_device": "alexa_default_device",
            "alexa_webhook_url": "alexa_webhook_url",
            "device_name": "paired_phone_name",
        }
        imported_keys: list[str] = []
        for src, dst in mapping.items():
            val = bundle.get(src)
            if val is not None and val != "":
                patch[dst] = val
                imported_keys.append(dst)

        if patch:
            self._settings_store.update(patch)
            if patch.get("paired_phone_name"):
                self._phone_status["device_name"] = patch["paired_phone_name"]

        merged_counts = {"memories": 0, "protocols": 0, "reminders": 0}
        if isinstance(bundle.get("sync_snapshot"), dict):
            merged_counts = self._sync.apply_remote_snapshot(bundle["sync_snapshot"])

        # Bidirectional encrypted bootstrap: also encrypt Windows's current credentials & CRDT snapshot
        # using the exact same single-use QR ephemeral key so newly paired devices (e.g. fresh iPad/iPhone)
        # automatically receive the user's Gemini key, theme, voice, Home Assistant/Alexa tokens & memories!
        cur = self._settings_store.current
        pc_payload: dict[str, Any] = {
            "gemini_model": cur.gemini_model,
            "voice_profile": cur.voice_profile,
            "hud_color_theme": cur.hud_color_theme,
            "persona_style": cur.persona_style,
            "language_mode": cur.language_mode,
            "user_title": cur.user_title,
            "sync_snapshot": self._sync.export_snapshot(),
        }
        if cur.gemini_api_key:
            pc_payload["gemini_api_key"] = cur.gemini_api_key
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
        pc_iv, pc_ct = encrypt_bootstrap_bundle(sess.ephemeral_key_bytes, pc_payload)

        # Clear single-use pairing key after successful bidirectional exchange
        self._pairing = None
        await self._emit_ui(
            {
                "type": "bootstrap_imported",
                "imported": imported_keys,
                "merged": merged_counts,
                "settings": self._settings_store.current.public_dict(),
            }
        )
        return {
            "ok": True,
            "imported_count": len(imported_keys),
            "merged": merged_counts,
            "pc_bootstrap": {"iv": pc_iv, "ciphertext": pc_ct},
        }

    # --- Persistent /ws/phone Multi-Companion Connection (Android + iOS/iPadOS simultaneously) ---

    async def handle_phone_websocket(self, ws: WebSocket) -> None:
        await ws.accept()
        now_ms = int(time.time() * 1000)
        self._companions[ws] = {
            "device_name": self._settings_store.current.paired_phone_name or "Companion",
            "battery_pct": None,
            "charging": None,
            "network": None,
            "upcoming_reminders": 0,
            "app_version": "",
            "last_seen_ms": now_ms,
        }
        self._active_ws = ws
        self._rebuild_phone_status()
        await self._emit_ui({"type": "phone_status", "status": self.phone_status})

        # Send greeting + full CRDT snapshot to newly connected companion
        await self._send_ws(
            ws,
            {"type": "hello", "device": "laptop", "hostname": socket.gethostname(), "version": __version__},
        )
        await self._send_ws(ws, self._sync.build_sync_message())

        try:
            while True:
                raw = await ws.receive_text()
                try:
                    msg = json.loads(raw)
                except Exception:
                    continue
                await self._dispatch_phone_message(ws, msg)
        except Exception as exc:
            log.info("Companion WebSocket disconnected: %s", exc)
        finally:
            self._companions.pop(ws, None)
            if self._active_ws is ws:
                self._active_ws = next(reversed(self._companions), None) if self._companions else None
            self._rebuild_phone_status()
            await self._emit_ui({"type": "phone_status", "status": self.phone_status})
            for rid, (target_ws, fut) in list(self._pending_relays.items()):
                if target_ws is ws:
                    if not fut.done():
                        fut.set_result((False, "Companion disconnected before replying.", None))
                    self._pending_relays.pop(rid, None)

    async def _send_ws(self, ws: WebSocket | None, payload: dict[str, Any]) -> bool:
        if ws is None:
            return False
        try:
            await ws.send_text(json.dumps(payload, ensure_ascii=False))
            return True
        except Exception:
            return False

    async def _send_phone(self, payload: dict[str, Any]) -> bool:
        return await self._send_ws(self._primary_ws(), payload)

    async def _broadcast_companions(self, payload: dict[str, Any], exclude: WebSocket | None = None) -> bool:
        if not self._companions:
            return False
        raw = json.dumps(payload, ensure_ascii=False)
        any_ok = False
        for ws in list(self._companions.keys()):
            if ws is exclude:
                continue
            try:
                await ws.send_text(raw)
                any_ok = True
            except Exception:
                pass
        return any_ok

    async def send_wake_claim(self, claim: WakeClaim) -> None:
        await self._broadcast_companions(
            {
                "type": "wake_claim",
                "device": claim.device,
                "peak_rms": claim.peak_rms,
                "screen_unlocked": claim.screen_unlocked,
                "user_active_last_30s": claim.user_active_last_30s,
                "ts_ms": claim.ts_ms,
            }
        )

    async def push_sync_snapshot(self, exclude: WebSocket | None = None) -> None:
        if self.is_phone_connected:
            await self._broadcast_companions(self._sync.build_sync_message(), exclude=exclude)

    async def send_confirm_prompt(self, confirm_id: str, tool_name: str, summary: str) -> bool:
        return await self._broadcast_companions(
            {"type": "confirm_prompt", "confirm_id": confirm_id, "tool": tool_name, "summary": summary}
        )

    async def send_cancel_relay(self, exclude: WebSocket | None = None) -> bool:
        """Broadcasts cross-device kill-switch so any relayed task on linked companions stops immediately."""
        return await self._broadcast_companions(
            {"type": "cancel_relay", "ts_ms": int(time.time() * 1000)},
            exclude=exclude,
        )

    async def relay_to_phone(self, action: str, payload: dict[str, Any], timeout_sec: float = 20.0) -> tuple[bool, str]:
        ok, msg, _ = await self.relay_to_phone_data(action, payload, timeout_sec=timeout_sec)
        return ok, msg

    def _pick_relay_target(self, target_hint: str | None = None) -> WebSocket | None:
        hint = (target_hint or "").strip().lower()
        if hint:
            for ws, info in reversed(list(self._companions.items())):
                if hint in str(info.get("device_name") or "").lower():
                    return ws
        return self._primary_ws()

    async def relay_to_phone_data(
        self, action: str, payload: dict[str, Any], timeout_sec: float = 20.0
    ) -> tuple[bool, str, dict[str, Any] | None]:
        target_ws = self._pick_relay_target(str(payload.get("target_device") or ""))
        if target_ws is None:
            return False, "No companion device is connected.", None
        rid = f"rel_{uuid.uuid4().hex[:10]}"
        loop = asyncio.get_running_loop()
        fut: asyncio.Future[tuple[bool, str, dict[str, Any] | None]] = loop.create_future()
        self._pending_relays[rid] = (target_ws, fut)
        sent = await self._send_ws(
            target_ws,
            {"type": "relay_tool", "request_id": rid, "action": action, "payload": payload},
        )
        if not sent:
            self._pending_relays.pop(rid, None)
            return False, "Failed to send command to companion device.", None
        try:
            return await asyncio.wait_for(fut, timeout=timeout_sec)
        except asyncio.TimeoutError:
            self._pending_relays.pop(rid, None)
            return False, "Timed out waiting for companion device response.", None

    async def _dispatch_phone_message(self, ws: WebSocket, msg: dict[str, Any]) -> None:
        mtype = str(msg.get("type") or "")
        info = self._companions.get(ws)
        now_ms = int(time.time() * 1000)
        if info is not None:
            info["last_seen_ms"] = now_ms
        self._active_ws = ws

        if mtype in ("hello", "heartbeat"):
            if info is not None:
                if msg.get("device_name"):
                    info["device_name"] = str(msg["device_name"])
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
                if msg.get("app_version"):
                    info["app_version"] = str(msg["app_version"])
            self._rebuild_phone_status()
            await self._emit_ui({"type": "phone_status", "status": self.phone_status})
            if mtype == "heartbeat":
                await self._send_ws(ws, {"type": "heartbeat_ack", "ts_ms": now_ms})

        elif mtype == "wake_claim":
            claim = WakeClaim(
                device=str(msg.get("device") or "phone"),
                peak_rms=float(msg.get("peak_rms") or 0.0),
                screen_unlocked=bool(msg.get("screen_unlocked", False)),
                user_active_last_30s=bool(msg.get("user_active_last_30s", False)),
                ts_ms=int(msg.get("ts_ms") or now_ms),
            )
            self._arbitrator.on_peer_claim(claim)
            # Rebroadcast wake_claim to any other connected companions (e.g. Android <-> iPad via PC)
            if len(self._companions) > 1:
                await self._broadcast_companions(msg, exclude=ws)

        elif mtype == "sync_delta":
            counts = self._sync.apply_remote_snapshot(msg.get("payload") or {})
            if sum(counts.values()) > 0:
                await self._emit_ui({"type": "sync_updated", "merged": counts})
                # Propagate merged CRDT updates to all other connected companions (e.g. Android -> PC -> iPad)
                if len(self._companions) > 1:
                    await self.push_sync_snapshot(exclude=ws)

        elif mtype == "relay_result":
            rid = str(msg.get("request_id") or "")
            entry = self._pending_relays.pop(rid, None)
            if entry is not None:
                _target_ws, fut = entry
                if not fut.done():
                    data = msg.get("data") if isinstance(msg.get("data"), dict) else None
                    fut.set_result((bool(msg.get("success", True)), str(msg.get("output") or ""), data))

        elif mtype == "confirm_reply":
            self._resolve_confirm(msg.get("confirm_id"), bool(msg.get("approved", False)))

        elif mtype == "confirm_prompt":
            cid = str(msg.get("confirm_id") or "")
            tool_name = str(msg.get("tool") or "phone_action")
            summary = str(msg.get("summary") or "confirm companion action")
            if self._handle_remote_confirm_prompt is not None:
                asyncio.create_task(self._forward_confirm_prompt_to_laptop(ws, cid, tool_name, summary))

        elif mtype == "cancel_relay":
            log.info("Received cross-device cancel_relay from companion!")
            if self._handle_remote_cancel is not None:
                asyncio.create_task(self._handle_remote_cancel())
            if len(self._companions) > 1:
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
            asyncio.create_task(self._execute_inbound_phone_relay(ws, rid, action, payload))

    async def _forward_confirm_prompt_to_laptop(self, ws: WebSocket, confirm_id: str, tool_name: str, summary: str) -> None:
        approved = False
        try:
            if self._handle_remote_confirm_prompt is not None:
                approved = await self._handle_remote_confirm_prompt(confirm_id, tool_name, summary)
        except Exception as exc:
            log.warning("Remote confirmation passthrough error: %s", exc)
        await self._send_ws(ws, {"type": "confirm_reply", "confirm_id": confirm_id, "approved": bool(approved)})

    async def _execute_inbound_phone_relay(self, ws: WebSocket, request_id: str, action: str, payload: dict[str, Any]) -> None:
        try:
            if action == "run_directive":
                directive = str(payload.get("directive") or payload.get("text") or "").strip()
                reply = await self._handle_remote_directive(directive)
                ok, out = True, reply or "Completed on PC."
            else:
                ok, out = await self._handle_remote_action(action, payload)
        except Exception as exc:
            ok, out = False, f"PC relay error: {exc}"
        await self._send_ws(ws, {"type": "relay_result", "request_id": request_id, "success": ok, "output": out})
