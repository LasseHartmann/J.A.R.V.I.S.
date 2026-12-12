"""Comprehensive unit & integration tests for J.A.R.V.I.S. for Windows backend."""

from __future__ import annotations

import asyncio
import json
import math
import secrets
from pathlib import Path

import numpy as np
import pytest
from fastapi.testclient import TestClient

from jarvis_win.agent.persona import detect_spoken_language
from jarvis_win.audio.cancel_monitor import is_cancel_phrase
from jarvis_win.audio.sound_cues import StarkCue, build_cue_waveform
from jarvis_win.audio.tts_dsp import DecodedPcm, GeminiTtsClient, SentenceChunker, SpeechStreamSession, StarkVoiceDsp
from jarvis_win.audio.wake_word import OpenWakeWordEngine, SpeakerVoiceprintEngine
from jarvis_win.config import SettingsStore, resolve_assets_root
from jarvis_win.db import JarvisDatabase
from jarvis_win.link.arbitration import WakeArbitrator, WakeClaim, resolve_winner
from jarvis_win.link.phone_hub import decrypt_bootstrap_bundle, encrypt_bootstrap_bundle
from jarvis_win.main import create_app
from jarvis_win.tools.telemetry import collect_telemetry
from jarvis_win.tools.windows_files_ps import PcRunPowerShellTool
from jarvis_win.tools.windows_uia import _Input, map_normalized_to_virtual_xy
from jarvis_win.tools.windows_vision import _describe_monitors, is_window_privacy_protected


def test_dpapi_settings_roundtrip(tmp_path: Path) -> None:
    cfg_path = tmp_path / "settings.json"
    s1 = SettingsStore(cfg_path)
    assert s1.current.hotkey_enabled is False
    s1.update(
        {
            "gemini_api_key": "test-secret-key-12345",
            "hud_color_theme": "STARK_FROST",
            "show_overlay_captions": False,
            "hotkey_enabled": True,
        }
    )

    # Verify secret is NOT stored in plaintext on disk
    raw_file = cfg_path.read_text(encoding="utf-8")
    assert "test-secret-key-12345" not in raw_file

    # Verify reload decrypts accurately
    s2 = SettingsStore(cfg_path)
    assert s2.current.gemini_api_key == "test-secret-key-12345"
    assert s2.current.hud_color_theme == "STARK_FROST"
    assert s2.current.show_overlay_captions is False
    assert s2.current.hotkey_enabled is True
    assert s2.current.public_dict()["has_gemini_key"] is True


def test_crdt_db_sync_merge(tmp_path: Path) -> None:
    db_pc = JarvisDatabase(tmp_path / "pc.db")
    db_phone = JarvisDatabase(tmp_path / "phone.db")

    db_pc.upsert_memory("coffee", "Espresso", "preference", updated_at_ms=1000)
    db_phone.upsert_memory("coffee", "Double Espresso", "preference", updated_at_ms=2000)
    db_phone.upsert_protocol("Night", "night mode", "Dim lights", "Lower brightness to 15%", updated_at_ms=1500)
    db_phone.add_reminder("Train", "Leave for Hbf", trigger_at_ms=9999999999000, sync_uid="rem_hbf", updated_at_ms=1500)

    merged = db_pc.merge_sync_snapshot(db_phone.export_sync_snapshot())
    assert merged["memories"] >= 1
    assert merged["protocols"] >= 1
    assert merged["reminders"] >= 1

    mems = {m["mem_key"]: m["content"] for m in db_pc.list_memories()}
    assert mems["coffee"] == "Double Espresso"

    # Older update must NOT overwrite newer record
    db_pc.merge_sync_snapshot({"memories": [{"mem_key": "coffee", "content": "Stale", "updated_at_ms": 500, "deleted": 0}]})
    mems2 = {m["mem_key"]: m["content"] for m in db_pc.list_memories()}
    assert mems2["coffee"] == "Double Espresso"

    db_pc.close()
    db_phone.close()


def test_shared_onnx_wakeword_and_speakernet_cpu() -> None:
    assets = resolve_assets_root()
    assert (assets / "wakeword" / "hey_jarvis_v0.1.onnx").exists()
    assert (assets / "voiceprint" / "speakernet.onnx").exists()

    # Feed 2.5s of silence -> wake score must stay near 0
    oww = OpenWakeWordEngine(assets_root=assets, wake_word_asset="wakeword/hey_jarvis_v0.1.onnx")
    silence = np.zeros(1280, dtype=np.int16)
    scores = [oww.process_pcm16_chunk(silence) for _ in range(32)]
    valid = [s for s in scores if s >= 0.0]
    assert len(valid) > 0
    assert max(valid) < 0.2

    # SpeakerNet embedding extraction on synthetic voiced harmonic signal
    vp = SpeakerVoiceprintEngine(assets_root=assets)
    t = np.arange(16000 * 2, dtype=np.float64) / 16000.0
    voice_a = (0.35 * np.sin(2 * math.pi * 135 * t) + 0.25 * np.sin(2 * math.pi * 270 * t) + 0.15 * np.sin(2 * math.pi * 540 * t))
    pcm_a = np.clip(voice_a * 30000, -32768, 32767).astype(np.int16)
    emb_a = vp.extract_embedding(pcm_a)
    assert emb_a is not None
    assert emb_a.ndim == 1 and emb_a.size >= 128
    assert abs(float(np.linalg.norm(emb_a)) - 1.0) < 1e-3

    # Identical voice matches ~1.0
    score_same = vp.match_score(emb_a, [emb_a])
    assert score_same > 0.99


def test_stark_dsp_chunker_and_tts_payload() -> None:
    dsp = StarkVoiceDsp(24_000)
    t = np.arange(2400, dtype=np.float64) / 24000.0
    tone = (np.sin(2 * math.pi * 440 * t) * 16000).astype(np.int16)
    out = dsp.process_chunk(tone)
    assert out.shape == tone.shape
    assert out.dtype == np.int16
    assert int(np.max(np.abs(out))) > 1000

    chunker = SentenceChunker()
    s1 = chunker.push("Good evening, Sir. All systems are ")
    s2 = chunker.push("nominal and standing by.")
    tail = chunker.flush()
    combined = s1 + s2 + ([tail] if tail else [])
    assert len(combined) == 2

    payload = GeminiTtsClient.build_payload("gemini-3.8-flash-lite-tts", "System online.", "Charon", "en")
    part = payload["contents"][0]["parts"][0]
    assert part["text"] == "System online."
    assert "speechMetadata" in part

    assert detect_spoken_language("Stelle die Lautstärke bitte auf 40 Prozent.") == "de"
    assert detect_spoken_language("Set laptop brightness to 70 percent.") == "en"

    for cue in StarkCue:
        wf = build_cue_waveform(cue)
        assert wf.size > 100


def test_wake_arbitration_rules() -> None:
    # Rule 1: unlocked beats locked
    c_pc = WakeClaim("laptop", peak_rms=0.10, screen_unlocked=True, user_active_last_30s=False, ts_ms=100)
    c_ph = WakeClaim("phone", peak_rms=0.45, screen_unlocked=False, user_active_last_30s=False, ts_ms=100)
    assert resolve_winner(c_pc, c_ph) == "laptop"

    # Rule 2: louder closer mic wins when both unlocked
    c_pc2 = WakeClaim("laptop", peak_rms=0.15, screen_unlocked=True, user_active_last_30s=True, ts_ms=100)
    c_ph2 = WakeClaim("phone", peak_rms=0.32, screen_unlocked=True, user_active_last_30s=True, ts_ms=100)
    assert resolve_winner(c_pc2, c_ph2) == "phone"

    # Rule 3: active keyboard/mouse breaks tie
    c_pc3 = WakeClaim("laptop", peak_rms=0.20, screen_unlocked=True, user_active_last_30s=True, ts_ms=100)
    c_ph3 = WakeClaim("phone", peak_rms=0.205, screen_unlocked=True, user_active_last_30s=False, ts_ms=100)
    assert resolve_winner(c_pc3, c_ph3) == "laptop"


@pytest.mark.asyncio
async def test_arbitrator_async_fast_path() -> None:
    arb = WakeArbitrator(window_ms=40)
    local = WakeClaim("laptop", 0.25, True, True, 100)

    async def _noop(_c: WakeClaim) -> None:
        pass

    wake, reason = await arb.arbitrate_local_wake(local, is_peer_connected=False, send_claim_to_peer=_noop)
    assert wake is True and reason == "peer_offline"


def test_qr_bootstrap_encryption_and_api(tmp_path: Path) -> None:
    store = SettingsStore(tmp_path / "settings.json")
    db = JarvisDatabase(tmp_path / "jarvis.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    with TestClient(app) as client:
        r = client.get("/health")
        assert r.status_code == 200
        assert r.json()["status"] == "online"
        assert r.json()["tools"] >= 25

        # Request QR pairing session from localhost UI endpoint
        qr = client.get("/ui/pairing-qr").json()
        assert qr["uri"].startswith("jarvis-mesh://v2?")
        assert qr["legacy_uri"].startswith("jarvis-pair://v1?")
        assert qr["qr_svg_data_url"].startswith("data:image/svg+xml;base64,")

        # Encrypt mock phone bootstrap bundle using ephemeral key from active session
        ek = app.state.runtime.phone_hub._pairing.ephemeral_key_bytes
        iv, ct = encrypt_bootstrap_bundle(
            ek,
            {
                "gemini_api_key": "fake-key-from-phone",
                "hud_color_theme": "STARK_FROST",
                "device_name": "Android Phone",
                "sync_snapshot": {
                    "memories": [{"mem_key": "home_station", "content": "Central Station", "updated_at_ms": 999999, "deleted": 0}]
                },
            },
        )
        # Verify /ws/ui receives live bootstrap_imported event during /pair/bootstrap
        tok = store.current.pc_bridge_token
        with client.websocket_connect("/ws/ui") as ui_ws:
            init_msg = json.loads(ui_ws.receive_text())
            assert init_msg["type"] == "init"
            boot = client.post(
                "/pair/bootstrap",
                headers={"Authorization": f"Bearer {tok}"},
                json={"iv": iv, "ciphertext": ct},
            )
            assert boot.status_code == 200
            ev = json.loads(ui_ws.receive_text())
            assert ev["type"] == "bootstrap_imported"
        assert store.current.gemini_api_key == "fake-key-from-phone"
        assert store.current.hud_color_theme == "STARK_FROST"
        assert any(m["mem_key"] == "home_station" for m in db.list_memories())

        # Verify WebSocket /ws/phone auth + heartbeat
        with client.websocket_connect(f"/ws/phone?token={tok}") as ws:
            hello = json.loads(ws.receive_text())
            assert hello["type"] == "hello"
            sync_msg = json.loads(ws.receive_text())
            assert sync_msg["type"] == "sync_delta"

            ws.send_text(
                json.dumps(
                    {
                        "type": "heartbeat",
                        "device_name": "Android Phone",
                        "battery_pct": 84,
                        "charging": True,
                        "network": "Wi-Fi",
                        "upcoming_reminders": 2,
                    }
                )
            )
            ack = json.loads(ws.receive_text())
            assert ack["type"] == "heartbeat_ack"
            assert app.state.runtime.phone_hub.phone_status["battery_pct"] == 84

        # Verify backward-compatible /action endpoint auth rejection & success
        bad = client.post("/action", json={"action": "telemetry"})
        assert bad.status_code == 401
        ok_act = client.post("/action", headers={"Authorization": f"Bearer {tok}"}, json={"action": "telemetry"})
        assert ok_act.status_code == 200
        assert ok_act.json()["ok"] is True


def test_security_rails_and_telemetry() -> None:
    assert is_window_privacy_protected("Bitwarden - Vault") is True
    assert is_window_privacy_protected("Sparkasse Online Banking - Chrome") is True
    assert is_window_privacy_protected("Visual Studio Code - main.py") is False

    ps_tool = PcRunPowerShellTool()
    needs_confirm, summary = ps_tool.requires_confirmation({"command": "Get-Process"}, "AUTONOMOUS")
    assert needs_confirm is True
    assert "Get-Process" in summary

    tel = collect_telemetry()
    assert tel["ram_total_gb"] > 0
    assert "cpu_pct" in tel

    # Verify spatial multi-monitor sorting & labeling (Left Secondary + Right Primary, including negative X coords)
    fake_monitors = [
        {"left": -1920, "top": 0, "width": 3840, "height": 1080},
        {"left": 0, "top": 0, "width": 1920, "height": 1080, "is_primary": True},
        {"left": -1920, "top": 0, "width": 1920, "height": 1080, "is_primary": False},
    ]
    described = _describe_monitors(fake_monitors)
    assert len(described) == 2
    assert described[0]["position_tag"] == "left"
    assert described[0]["is_primary_resolved"] is False
    assert "Monitor 1 (Left, Secondary, 1920x1080)" == described[0]["label"]
    assert described[1]["position_tag"] == "right"
    assert described[1]["is_primary_resolved"] is True
    assert "Monitor 2 (Right, Primary, 1920x1080)" == described[1]["label"]

    # Verify multi-monitor mouse coordinate mapping (negative X left display + right primary)
    lx, ly, llbl = map_normalized_to_virtual_xy(fake_monitors, "left", 500, 500)
    assert (lx, ly) == (-960, 540) and "Left" in llbl
    rx, ry, rlbl = map_normalized_to_virtual_xy(fake_monitors, "right", 250, 750)
    assert (rx, ry) == (480, 810) and "Right" in rlbl

    # Verify Win64 SendInput struct size (40 bytes on x64)
    import ctypes

    if ctypes.sizeof(ctypes.c_void_p) == 8:
        assert ctypes.sizeof(_Input) == 40


@pytest.mark.asyncio
async def test_speech_stream_session_never_drops_end_sentinel() -> None:
    """Regression test: >60 streamed PCM chunks must NEVER fill _pcm_q and drop the end sentinel."""

    class _FakeTts:
        async def stream_speech(self, _key: str, _text: str, _voice: str, _lang: str):
            for _ in range(65):
                yield DecodedPcm(samples=np.zeros(160, dtype=np.int16), sample_rate_hz=24_000)

    sess = SpeechStreamSession(
        tts_client=_FakeTts(),  # type: ignore[arg-type]
        api_key="fake-key",
        dsp_enabled=False,
    )
    # Replace playback worker with fast consumer that simulates slight audio latency
    import threading
    import time

    consumed = 0

    def _fast_consumer() -> None:
        nonlocal consumed
        while True:
            item = sess._pcm_q.get()
            if item is None:
                break
            consumed += 1
            time.sleep(0.002)

    sess._started = True
    sess._play_thread = threading.Thread(target=_fast_consumer, daemon=True)
    sess._play_thread.start()
    sess._synth_task = asyncio.create_task(sess._synth_worker())

    sess.enqueue_nowait("Testing long streaming reply.")
    await asyncio.wait_for(sess.finish(), timeout=3.0)
    assert consumed == 65


def test_instant_voice_cancel_phrase_and_mouse_abort() -> None:
    assert is_cancel_phrase("cancel") is True
    assert is_cancel_phrase("Cancel.") is True
    assert is_cancel_phrase("Hey Jarvis, stop!") is True
    assert is_cancel_phrase("Jarvis abbrechen") is True
    assert is_cancel_phrase("stopp") is True
    # Must NOT kill normal commands that merely mention the word cancel
    assert is_cancel_phrase("cancel my 7am alarm") is False
    assert is_cancel_phrase("can you stop the music on spotify") is False

    import threading
    from jarvis_win.tools.windows_uia import mouse_click_sync, set_abort_event

    evt = threading.Event()
    evt.set()
    set_abort_event(evt)
    try:
        ok, msg = mouse_click_sync(500, 500)
        assert ok is False and "Cancelled" in msg
    finally:
        set_abort_event(None)


def test_cross_device_link_and_camera_tools(tmp_path: Path) -> None:
    """Tests new v3.3.0 multi-camera tools, cross-device confirm passthrough, cancel_relay, and Gaming toast relay."""
    store = SettingsStore(tmp_path / "settings.json")
    store.update({"tts_enabled": False})
    db = JarvisDatabase(tmp_path / "jarvis.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    with TestClient(app) as client:
        names = set(app.state.runtime.registry.names())
        expected = {
            "pc_list_cameras",
            "pc_look_with_camera",
            "phone_handoff_url",
            "phone_start_navigation",
            "phone_beam_clipboard",
            "phone_beam_screenshot",
            "phone_beam_file",
            "phone_camera_peek",
            "phone_set_gaming_relay",
        }
        assert expected.issubset(names)
        assert len(names) >= 50

        tok = store.current.pc_bridge_token
        with client.websocket_connect("/ws/ui") as ui_ws, client.websocket_connect(f"/ws/phone?token={tok}") as ph_ws:
            assert json.loads(ui_ws.receive_text())["type"] == "init"
            assert json.loads(ph_ws.receive_text())["type"] == "hello"
            assert json.loads(ph_ws.receive_text())["type"] == "sync_delta"

            # 1) Phone -> PC cancel_relay cleanly handled without ping-pong
            ph_ws.send_text(json.dumps({"type": "cancel_relay", "ts_ms": 12345}))

            # 2) PC /ui/cancel -> broadcasts cancel_relay to phone
            res = client.post("/ui/cancel")
            assert res.status_code == 200
            cancel_msg = json.loads(ph_ws.receive_text())
            assert cancel_msg["type"] == "cancel_relay"

            # 3) Gaming Mode phone_notification -> reaches Electron UI
            ph_ws.send_text(
                json.dumps(
                    {
                        "type": "phone_notification",
                        "app": "WhatsApp",
                        "title": "Mom",
                        "text": "Dinner at 7",
                    }
                )
            )
            found_notif = False
            for _ in range(6):
                ev = json.loads(ui_ws.receive_text())
                if ev.get("type") == "phone_notification":
                    assert ev["app"] == "WhatsApp" and ev["title"] == "Mom"
                    found_notif = True
                    break
            assert found_notif is True

            # 4) Bidirectional Remote Confirmation Passthrough (phone -> laptop -> approve -> confirm_reply to phone)
            ph_ws.send_text(
                json.dumps(
                    {
                        "type": "confirm_prompt",
                        "confirm_id": "ph_cnf_99",
                        "tool": "send_whatsapp",
                        "summary": "Send WhatsApp to Mom",
                    }
                )
            )
            # Wait for AWAITING_AUTH UI broadcast then approve via /ui/confirm
            saw_auth = False
            for _ in range(8):
                ev = json.loads(ui_ws.receive_text())
                if ev.get("type") == "state" and ev.get("state") == "AWAITING_AUTH":
                    saw_auth = True
                    break
            assert saw_auth is True

            conf = client.post("/ui/confirm", json={"confirm_id": "ph_cnf_99", "approved": True})
            assert conf.status_code == 200 and conf.json()["ok"] is True

            reply = json.loads(ph_ws.receive_text())
            assert reply["type"] == "confirm_reply"
            assert reply["confirm_id"] == "ph_cnf_99"
            assert reply["approved"] is True

            # 5) Phone -> PC relay_tool cancel_pc
            ph_ws.send_text(json.dumps({"type": "relay_tool", "request_id": "r1", "action": "cancel_pc", "payload": {}}))
            rr = json.loads(ph_ws.receive_text())
            assert rr["type"] == "relay_result" and rr["request_id"] == "r1" and rr["success"] is True

        # 6) Unlink returns cleanly to standalone mode & rotates bridge token
        old_tok = store.current.pc_bridge_token
        un = client.post("/ui/phone/unlink")
        assert un.status_code == 200 and un.json()["ok"] is True
        assert store.current.paired_phone_name == ""
        assert store.current.pc_bridge_token != old_tok

    # Verify standalone persona prompt omits linked-phone directives cleanly
    from jarvis_win.agent.persona import build_system_prompt

    prompt_standalone = build_system_prompt(store.current, "CPU 12%", "Not connected.", [], [], phone_linked=False)
    assert "Standalone Windows PC" in prompt_standalone
    assert "phone_camera_peek" not in prompt_standalone
    prompt_linked = build_system_prompt(store.current, "CPU 12%", "Phone ONLINE", [], [], phone_linked=True)
    assert "phone_camera_peek" in prompt_linked


def test_multi_companion_simultaneous_and_bidirectional_bootstrap(tmp_path: Path) -> None:
    """Verifies Android + iPad can link simultaneously to Windows & fresh companion receives encrypted pc_bootstrap."""
    store = SettingsStore(tmp_path / "settings.json")
    store.update(
        {
            "gemini_api_key": "pc-existing-gemini-key",
            "hud_color_theme": "STARK_FROST",
            "tts_enabled": False,
        }
    )
    db = JarvisDatabase(tmp_path / "jarvis.db")
    db.upsert_memory("workspace", "Dual display desk", "fact", updated_at_ms=5000)
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    with TestClient(app) as client:
        tok = store.current.pc_bridge_token

        # 1) Fresh tablet scans Windows QR without its own Gemini key -> receives encrypted pc_bootstrap
        qr = client.get("/ui/pairing-qr").json()
        assert qr["uri"].startswith("jarvis-mesh://v2?")
        assert qr["legacy_uri"].startswith("jarvis-pair://v1?")
        ek = app.state.runtime.phone_hub._pairing.ephemeral_key_bytes
        iv, ct = encrypt_bootstrap_bundle(ek, {"device_name": "Apple Tablet", "sync_snapshot": {"memories": []}})
        boot = client.post(
            "/pair/bootstrap",
            headers={"Authorization": f"Bearer {tok}"},
            json={"iv": iv, "ciphertext": ct},
        )
        assert boot.status_code == 200
        body = boot.json()
        assert "pc_bootstrap" in body
        pc_plain = decrypt_bootstrap_bundle(ek, body["pc_bootstrap"]["iv"], body["pc_bootstrap"]["ciphertext"])
        assert pc_plain["gemini_api_key"] == "pc-existing-gemini-key"
        assert pc_plain["hud_color_theme"] == "STARK_FROST"
        assert any(m["mem_key"] == "workspace" for m in pc_plain["sync_snapshot"]["memories"])
        # Existing Windows key must NOT have been wiped
        assert store.current.gemini_api_key == "pc-existing-gemini-key"

        # 2) Android Phone AND Apple Tablet connect simultaneously without disconnecting each other
        with client.websocket_connect(f"/ws/phone?token={tok}") as android_ws, client.websocket_connect(
            f"/ws/phone?token={tok}"
        ) as ipad_ws:
            assert json.loads(android_ws.receive_text())["type"] == "hello"
            assert json.loads(android_ws.receive_text())["type"] == "sync_delta"
            assert json.loads(ipad_ws.receive_text())["type"] == "hello"
            assert json.loads(ipad_ws.receive_text())["type"] == "sync_delta"

            android_ws.send_text(json.dumps({"type": "heartbeat", "device_name": "Android Phone", "battery_pct": 81}))
            assert json.loads(android_ws.receive_text())["type"] == "heartbeat_ack"
            ipad_ws.send_text(json.dumps({"type": "heartbeat", "device_name": "Apple Tablet", "battery_pct": 94}))
            assert json.loads(ipad_ws.receive_text())["type"] == "heartbeat_ack"

            hub = app.state.runtime.phone_hub
            assert hub.phone_status["companion_count"] == 2
            summary = hub.phone_status_summary()
            assert "Android Phone ONLINE" in summary
            assert "Apple Tablet ONLINE" in summary

            # 3) CRDT sync from Android propagates through PC to iPad automatically
            android_ws.send_text(
                json.dumps(
                    {
                        "type": "sync_delta",
                        "payload": {
                            "memories": [
                                {"mem_key": "flight", "content": "Gate B12", "updated_at_ms": 9999999, "deleted": 0}
                            ]
                        },
                    }
                )
            )
            propagated = json.loads(ipad_ws.receive_text())
            assert propagated["type"] == "sync_delta"
            assert any(m["mem_key"] == "flight" for m in propagated["payload"]["memories"])

            # 4) Cancel from iPad relays to Android immediately
            ipad_ws.send_text(json.dumps({"type": "cancel_relay", "ts_ms": 55555}))
            relayed_cancel = json.loads(android_ws.receive_text())
            assert relayed_cancel["type"] == "cancel_relay"

            # 5) Inbound relay_tool from Android replies directly to Android
            android_ws.send_text(json.dumps({"type": "relay_tool", "request_id": "req_a1", "action": "cancel_pc", "payload": {}}))
            res_a = json.loads(android_ws.receive_text())
            assert res_a["type"] == "relay_result" and res_a["request_id"] == "req_a1" and res_a["success"] is True


def test_mesh_identity_persistence_and_defaults(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Verifies persistent mesh identity, DPAPI-encrypted mesh_secret, auto device_type, and safe defaults."""
    import psutil
    from jarvis_win.config import decode_mesh_secret, detect_default_device_type

    # Verify laptop vs desktop auto-detection from battery sensor
    class _FakeBattery:
        percent = 88
        power_plugged = True

    monkeypatch.setattr(psutil, "sensors_battery", lambda: _FakeBattery())
    assert detect_default_device_type() == "laptop"

    monkeypatch.setattr(psutil, "sensors_battery", lambda: None)
    assert detect_default_device_type() == "desktop"

    cfg_path = tmp_path / "mesh_settings.json"
    s1 = SettingsStore(cfg_path)
    cur = s1.current
    assert cur.device_id.startswith("dev_") and len(cur.device_id) == 16
    assert cur.mesh_id.startswith("mesh_") and len(cur.mesh_id) == 17
    assert cur.device_type == "desktop"
    assert len(decode_mesh_secret(cur.mesh_secret)) == 32
    assert cur.hotkey_enabled is False
    assert cur.show_overlay_captions is False
    assert cur.live_clipboard_auto_sync is False
    assert cur.conversation_continuity_enabled is True

    # Verify mesh_secret is encrypted on disk and never leaked in public_dict()
    raw_disk = cfg_path.read_text(encoding="utf-8")
    assert cur.mesh_secret not in raw_disk
    pub = cur.public_dict()
    assert pub["device_id"] == cur.device_id
    assert pub["device_name"] == cur.device_name
    assert pub["device_type"] == "desktop"
    assert pub["mesh_id"] == cur.mesh_id
    assert pub["live_clipboard_auto_sync"] is False
    assert pub["conversation_continuity_enabled"] is True
    assert pub["has_mesh_secret"] is True
    assert pub["mesh_secret"] == ""

    # Verify identity persists identically across restarts
    s2 = SettingsStore(cfg_path)
    assert s2.current.device_id == cur.device_id
    assert s2.current.mesh_id == cur.mesh_id
    assert s2.current.mesh_secret == cur.mesh_secret
    assert s2.current.device_type == cur.device_type

    # Verify safe reminders.dismissed_at_ms migration on a pre-v5 SQLite DB
    import sqlite3

    legacy_db_path = tmp_path / "legacy_v4.db"
    conn = sqlite3.connect(str(legacy_db_path))
    conn.execute(
        """
        CREATE TABLE reminders (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            sync_uid TEXT NOT NULL UNIQUE,
            title TEXT NOT NULL,
            message TEXT NOT NULL,
            trigger_at_ms INTEGER NOT NULL,
            repeat_daily INTEGER NOT NULL DEFAULT 0,
            is_briefing INTEGER NOT NULL DEFAULT 0,
            active INTEGER NOT NULL DEFAULT 1,
            updated_at_ms INTEGER NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0
        )
        """
    )
    conn.commit()
    conn.close()
    migrated_db = JarvisDatabase(legacy_db_path)
    cols = {r["name"] for r in migrated_db._conn.execute("PRAGMA table_info(reminders)").fetchall()}
    assert "dismissed_at_ms" in cols
    migrated_db.close()


def test_mesh_crdt_device_rename_and_per_device_settings_sync(tmp_path: Path) -> None:
    """Verifies CRDT mesh_devices rename, remote per_device_settings propagation to self, LWW, and revocation."""
    store = SettingsStore(tmp_path / "settings.json")
    store.update({"tts_enabled": True, "wake_word_enabled": True, "live_clipboard_auto_sync": False})
    db = JarvisDatabase(tmp_path / "jarvis.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    with TestClient(app) as client:
        tok = store.current.pc_bridge_token
        self_id = store.current.device_id

        with client.websocket_connect("/ws/ui") as ui_ws, client.websocket_connect(f"/ws/mesh?token={tok}") as peer_ws:
            init_ev = json.loads(ui_ws.receive_text())
            assert init_ev["type"] == "init"
            assert any(d["device_id"] == self_id and d["is_self"] for d in init_ev["mesh_devices"])

            assert json.loads(peer_ws.receive_text())["type"] == "hello"
            init_sync = json.loads(peer_ws.receive_text())
            assert init_sync["type"] == "sync_delta"
            assert any(d["device_id"] == self_id for d in init_sync["payload"]["devices"])

            # Peer introduces itself over /ws/mesh
            peer_ws.send_text(
                json.dumps(
                    {
                        "type": "hello",
                        "msg_id": "m_peer_hello_1",
                        "device_id": "dev_phone111111",
                        "device_name": "Pocket Phone",
                        "device_type": "phone",
                        "platform": "android",
                        "capabilities": ["whatsapp", "camera_peek", "clipboard"],
                        "battery_pct": 77,
                        "charging": False,
                    }
                )
            )

            # Query /ui/mesh/devices
            roster = client.get("/ui/mesh/devices").json()
            assert roster["ok"] is True
            ids = {d["device_id"]: d for d in roster["devices"]}
            assert self_id in ids and "dev_phone111111" in ids
            assert ids["dev_phone111111"]["online"] is True

            # Edit remote peer's name & per_device_settings from Windows HUD -> sync_delta pushed to peer
            upd = client.post(
                "/ui/mesh/device/update",
                json={
                    "device_id": "dev_phone111111",
                    "display_name": "Field Phone",
                    "device_type": "phone",
                    "per_device_settings": {"wake_word_enabled": False, "live_clipboard_auto_sync": False},
                },
            )
            assert upd.status_code == 200 and upd.json()["ok"] is True
            delta_to_peer = json.loads(peer_ws.receive_text())
            assert delta_to_peer["type"] == "sync_delta"
            peer_rec = next(d for d in delta_to_peer["payload"]["devices"] if d["device_id"] == "dev_phone111111")
            assert peer_rec["display_name"] == "Field Phone"
            assert peer_rec["per_device_settings"]["wake_word_enabled"] is False

            # Remote peer sends a newer CRDT record editing THIS Windows device's name, type & per_device_settings
            future_ts = int(db.get_mesh_device(self_id)["updated_at_ms"]) + 10_000
            peer_ws.send_text(
                json.dumps(
                    {
                        "type": "sync_delta",
                        "msg_id": "m_remote_edit_self",
                        "from_device_id": "dev_phone111111",
                        "to_device_id": "*",
                        "ttl": 3,
                        "payload": {
                            "devices": [
                                {
                                    "device_id": self_id,
                                    "display_name": "Workstation Prime",
                                    "device_type": "desktop",
                                    "platform": "windows",
                                    "capabilities": ["screen_vision", "local_host"],
                                    "lan_urls": [],
                                    "vpn_urls": [],
                                    "per_device_settings": {
                                        "wake_word_enabled": False,
                                        "wake_word_model": "JARVIS",
                                        "tts_enabled": False,
                                        "show_overlay_captions": True,
                                        "hotkey_enabled": True,
                                        "safety_mode": "STRICT",
                                        "live_clipboard_auto_sync": True,
                                        "conversation_continuity_enabled": False,
                                    },
                                    "updated_at_ms": future_ts,
                                    "revoked": 0,
                                }
                            ]
                        },
                    }
                )
            )
            # Drain UI events until settings update arrives
            saw_settings_update = False
            for _ in range(10):
                ev = json.loads(ui_ws.receive_text())
                if ev.get("type") == "settings" and ev["settings"].get("device_name") == "Workstation Prime":
                    saw_settings_update = True
                    break
            assert saw_settings_update is True
            assert store.current.device_name == "Workstation Prime"
            assert store.current.device_type == "desktop"
            assert store.current.wake_word_enabled is False
            assert store.current.wake_word_model == "JARVIS"
            assert store.current.tts_enabled is False
            assert store.current.show_overlay_captions is True
            assert store.current.hotkey_enabled is True
            assert store.current.safety_mode == "STRICT"
            assert store.current.live_clipboard_auto_sync is True
            assert store.current.conversation_continuity_enabled is False

            # Stale remote update MUST NOT overwrite newer local settings (LWW)
            peer_ws.send_text(
                json.dumps(
                    {
                        "type": "sync_delta",
                        "msg_id": "m_stale_edit_self",
                        "from_device_id": "dev_phone111111",
                        "to_device_id": "*",
                        "ttl": 3,
                        "payload": {
                            "devices": [
                                {
                                    "device_id": self_id,
                                    "display_name": "Stale Name",
                                    "device_type": "laptop",
                                    "platform": "windows",
                                    "per_device_settings": {"tts_enabled": True},
                                    "updated_at_ms": future_ts - 5000,
                                    "revoked": 0,
                                }
                            ]
                        },
                    }
                )
            )
            # Ping heartbeat to flush message loop
            peer_ws.send_text(json.dumps({"type": "heartbeat", "device_id": "dev_phone111111"}))
            assert json.loads(peer_ws.receive_text())["type"] == "heartbeat_ack"
            assert store.current.device_name == "Workstation Prime"
            assert store.current.tts_enabled is False

            # Remote revocation of self cleanly leaves mesh & rotates mesh_id + mesh_secret + token
            old_mesh_id = store.current.mesh_id
            old_secret = store.current.mesh_secret
            peer_ws.send_text(
                json.dumps(
                    {
                        "type": "sync_delta",
                        "msg_id": "m_revoke_self",
                        "from_device_id": "dev_phone111111",
                        "to_device_id": "*",
                        "ttl": 3,
                        "payload": {
                            "devices": [
                                {
                                    "device_id": self_id,
                                    "display_name": "Workstation Prime",
                                    "device_type": "desktop",
                                    "platform": "windows",
                                    "updated_at_ms": future_ts + 5000,
                                    "revoked": 1,
                                }
                            ]
                        },
                    }
                )
            )
            # Wait briefly for leave_mesh_cleanly to complete
            saw_rotated = False
            for _ in range(10):
                ev = json.loads(ui_ws.receive_text())
                if ev.get("type") == "settings" and ev["settings"].get("mesh_id") != old_mesh_id:
                    saw_rotated = True
                    break
            assert saw_rotated is True
            assert store.current.mesh_id != old_mesh_id
            assert store.current.mesh_secret != old_secret


@pytest.mark.asyncio
async def test_mesh_encrypted_global_config_e2e_sync_and_join_uri(tmp_path: Path) -> None:
    """Verifies jarvis-mesh://v2 + v1 URI parsing, join_mesh_from_uri bootstrap, and AES-256-GCM global_config sync."""
    import httpx
    from jarvis_win.link.phone_hub import parse_pairing_uri

    # 1) Parse both v2 and legacy v1 URIs
    v1_parsed = parse_pairing_uri("jarvis-pair://v1?host=192.0.2.10&port=8765&tok=abc123&ek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
    assert v1_parsed["scheme"] == "jarvis-pair" and v1_parsed["host"] == "192.0.2.10" and v1_parsed["port"] == 8765

    # 2) Node A configures global settings and generates jarvis-mesh://v2 QR
    store_a = SettingsStore(tmp_path / "node_a_settings.json")
    db_a = JarvisDatabase(tmp_path / "node_a.db")
    app_a = create_app(settings_store=store_a, db=db_a, enable_hardware=False)

    store_b = SettingsStore(tmp_path / "node_b_settings.json")
    db_b = JarvisDatabase(tmp_path / "node_b.db")
    app_b = create_app(settings_store=store_b, db=db_b, enable_hardware=False)

    await app_a.state.runtime.start(enable_hardware=False)
    await app_b.state.runtime.start(enable_hardware=False)
    try:
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app_a), base_url="http://127.0.0.1:8765") as client_a:
            # Update Node A global config via PATCH /ui/settings
            res_patch = await client_a.patch(
                "/ui/settings",
                json={
                    "gemini_api_key": "mesh-e2e-gemini-key",
                    "hud_color_theme": "STARK_FROST",
                    "home_assistant_url": "http://homeassistant.local:8123",
                    "user_title": "Director",
                },
            )
            assert res_patch.status_code == 200
            gc_row = db_a.get_mesh_global_config()
            assert gc_row is not None and gc_row["iv"] and gc_row["ciphertext"]
            assert "mesh-e2e-gemini-key" not in gc_row["ciphertext"]

            qr = (await client_a.get("/ui/pairing-qr")).json()
            assert qr["uri"].startswith("jarvis-mesh://v2?")
            v2_parsed = parse_pairing_uri(qr["uri"])
            assert v2_parsed["mid"] == store_a.current.mesh_id
            assert v2_parsed["id"] == store_a.current.device_id
            assert v2_parsed["plat"] == "windows"

            # Rewrite URI host to 127.0.0.1 so ASGI transport routes it to Node A cleanly
            join_uri = qr["uri"].replace(f"host={qr['host']}", "host=127.0.0.1")
            joined = await app_b.state.runtime.phone_hub.join_mesh_from_uri(
                join_uri, auto_connect=False, http_client=client_a
            )
            assert joined["mesh_id"] == store_a.current.mesh_id
            assert store_b.current.mesh_id == store_a.current.mesh_id
            assert store_b.current.mesh_secret == store_a.current.mesh_secret
            assert store_b.current.pc_bridge_token == store_a.current.pc_bridge_token
            assert store_b.current.gemini_api_key == "mesh-e2e-gemini-key"
            assert store_b.current.hud_color_theme == "STARK_FROST"
            assert store_b.current.home_assistant_url == "http://homeassistant.local:8123"
            assert store_b.current.user_title == "Director"
            assert db_b.get_mesh_device(store_a.current.device_id) is not None

            # Now Node A updates global config again -> encrypted sync_delta propagates to Node B
            res_patch2 = await client_a.patch(
                "/ui/settings",
                json={"hud_color_theme": "JARVIS_AMBER", "user_title": "Commander"},
            )
            assert res_patch2.status_code == 200
            snap_a = db_a.export_sync_snapshot()
            assert snap_a["global_config"] is not None
            assert "Commander" not in snap_a["global_config"]["ciphertext"]

            counts = await app_b.state.runtime.phone_hub._apply_remote_sync_payload(snap_a, emit_ui=False)
            assert counts["global_config"] == 1
            assert store_b.current.hud_color_theme == "JARVIS_AMBER"
            assert store_b.current.user_title == "Commander"
    finally:
        await app_a.state.runtime.stop()
        await app_b.state.runtime.stop()


def test_mesh_three_devices_loop_free_routing_and_unified_tools(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Tests 3 simultaneous devices (PC + Phone + Tablet), msg_id dedup, multi-hop forwarding, unified mesh tools & persona."""
    import jarvis_win.main as main_mod
    from jarvis_win.agent.persona import build_system_prompt
    from jarvis_win.link.phone_hub import MeshHub, PhoneLinkHub
    from jarvis_win.tools.base import ToolContext

    assert MeshHub is PhoneLinkHub
    monkeypatch.setattr(main_mod, "_show_windows_toast_sync", lambda title, msg: f"Toast: {title} - {msg}")

    store = SettingsStore(tmp_path / "settings.json")
    store.update(
        {
            "device_name": "Desk Tower",
            "device_type": "desktop",
            "tts_enabled": False,
            "sound_effects_enabled": False,
        }
    )
    db = JarvisDatabase(tmp_path / "jarvis.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    with TestClient(app) as client:
        runtime = app.state.runtime
        hub = runtime.phone_hub
        tok = store.current.pc_bridge_token

        # Unified mesh tools are registered
        tool_names = set(runtime.registry.names())
        assert {"mesh_list_devices", "mesh_device_action", "mesh_rename_device"}.issubset(tool_names)

        with client.websocket_connect(f"/ws/mesh?token={tok}") as phone_ws, client.websocket_connect(
            f"/ws/mesh?token={tok}"
        ) as tablet_ws:
            # Consume initial hello + sync_delta for both peers
            assert json.loads(phone_ws.receive_text())["type"] == "hello"
            assert json.loads(phone_ws.receive_text())["type"] == "sync_delta"
            assert json.loads(tablet_ws.receive_text())["type"] == "hello"
            assert json.loads(tablet_ws.receive_text())["type"] == "sync_delta"

            phone_ws.send_text(
                json.dumps(
                    {
                        "type": "hello",
                        "msg_id": "m_ph_hello",
                        "device_id": "dev_phone000001",
                        "device_name": "Pocket Phone",
                        "device_type": "phone",
                        "platform": "android",
                        "capabilities": ["whatsapp", "sms", "camera_peek"],
                        "battery_pct": 82,
                        "charging": False,
                    }
                )
            )
            tablet_ws.send_text(
                json.dumps(
                    {
                        "type": "hello",
                        "msg_id": "m_tb_hello",
                        "device_id": "dev_tablet00001",
                        "device_name": "Desk Tablet",
                        "device_type": "tablet",
                        "platform": "ipados",
                        "capabilities": ["apple_calendar", "camera_peek"],
                        "battery_pct": 95,
                        "charging": True,
                    }
                )
            )
            # Sync via heartbeat acks so both hellos are processed
            phone_ws.send_text(json.dumps({"type": "heartbeat", "device_id": "dev_phone000001"}))
            assert json.loads(phone_ws.receive_text())["type"] == "heartbeat_ack"
            tablet_ws.send_text(json.dumps({"type": "heartbeat", "device_id": "dev_tablet00001"}))
            assert json.loads(tablet_ws.receive_text())["type"] == "heartbeat_ack"

            # 1) Loop-free msg_id deduplication: sending same msg_id twice forwards only ONCE
            dup_msg = {
                "type": "cancel_relay",
                "msg_id": "m_dedup_cancel_99",
                "from_device_id": "dev_tablet00001",
                "to_device_id": "*",
                "ttl": 3,
                "ts_ms": 111111,
            }
            tablet_ws.send_text(json.dumps(dup_msg))
            tablet_ws.send_text(json.dumps(dup_msg))  # Duplicate -> must be dropped!
            forwarded = json.loads(phone_ws.receive_text())
            assert forwarded["type"] == "cancel_relay"
            assert forwarded["msg_id"] == "m_dedup_cancel_99"
            assert forwarded["ttl"] == 2
            # Verify no second cancel_relay was queued on phone_ws by sending a heartbeat and immediately getting ack
            phone_ws.send_text(json.dumps({"type": "heartbeat", "device_id": "dev_phone000001"}))
            assert json.loads(phone_ws.receive_text())["type"] == "heartbeat_ack"

            # 2) Multi-hop targeted forwarding: Tablet -> Windows Hub -> Phone -> relay_result back to Tablet
            tablet_ws.send_text(
                json.dumps(
                    {
                        "type": "relay_tool",
                        "msg_id": "m_hop_req_1",
                        "from_device_id": "dev_tablet00001",
                        "to_device_id": "dev_phone000001",
                        "ttl": 3,
                        "request_id": "hop_1",
                        "action": "ring_locator",
                        "payload": {},
                    }
                )
            )
            hopped = json.loads(phone_ws.receive_text())
            assert hopped["type"] == "relay_tool"
            assert hopped["request_id"] == "hop_1"
            assert hopped["to_device_id"] == "dev_phone000001"
            assert hopped["ttl"] == 2

            phone_ws.send_text(
                json.dumps(
                    {
                        "type": "relay_result",
                        "msg_id": "m_hop_res_1",
                        "from_device_id": "dev_phone000001",
                        "to_device_id": "dev_tablet00001",
                        "ttl": 3,
                        "request_id": "hop_1",
                        "success": True,
                        "output": "Phone locator rang!",
                    }
                )
            )
            hop_reply = json.loads(tablet_ws.receive_text())
            assert hop_reply["type"] == "relay_result"
            assert hop_reply["request_id"] == "hop_1"
            assert hop_reply["success"] is True
            assert "Phone locator rang!" in hop_reply["output"]

            # 3) Unified tools: mesh_list_devices, mesh_device_action (self local + targeted peer), mesh_rename_device
            ctx = ToolContext(
                settings_store=store,
                db=db,
                gemini_factory=runtime.orchestrator.build_gemini_client,
                phone_hub=hub,
                notify_ui=runtime.broadcast_ui,
            )
            list_res = asyncio.run(runtime.registry.get("mesh_list_devices").execute({}, ctx))  # type: ignore[union-attr]
            assert list_res.success is True
            assert "Desk Tower [THIS DEVICE]" in list_res.output
            assert "Pocket Phone" in list_res.output
            assert "Desk Tablet" in list_res.output
            assert len(list_res.data["devices"]) == 3  # type: ignore[index]

            # Self-targeted mesh_device_action executes locally without touching WebSockets!
            self_res = asyncio.run(
                runtime.registry.get("mesh_device_action").execute({"target_device": "self", "action": "telemetry"}, ctx)  # type: ignore[union-attr]
            )
            assert self_res.success is True and "CPU" in self_res.output

            # Local ping endpoint on Self works directly
            ping_self = client.post("/ui/mesh/device/ping", json={"device_id": store.current.device_id})
            assert ping_self.status_code == 200 and ping_self.json()["ok"] is True

            # mesh_rename_device renames Tablet and syncs delta to both peers
            ren_res = asyncio.run(
                runtime.registry.get("mesh_rename_device").execute(  # type: ignore[union-attr]
                    {"target_device": "Desk Tablet", "new_name": "Studio Pad", "new_type": "tablet"}, ctx
                )
            )
            assert ren_res.success is True and "Studio Pad" in ren_res.output
            sync_ph = json.loads(phone_ws.receive_text())
            sync_tb = json.loads(tablet_ws.receive_text())
            assert sync_ph["type"] == "sync_delta" and sync_tb["type"] == "sync_delta"
            assert any(d["display_name"] == "Studio Pad" for d in sync_tb["payload"]["devices"])

            # Targeted mesh_device_action to Studio Pad relays ONLY to tablet_ws (not phone_ws!)
            import threading

            def _reply_from_tablet() -> None:
                req = json.loads(tablet_ws.receive_text())
                assert req["type"] == "relay_tool" and req["action"] == "ring_locator"
                assert req["to_device_id"] == "dev_tablet00001"
                tablet_ws.send_text(
                    json.dumps(
                        {
                            "type": "relay_result",
                            "msg_id": "m_tb_ring_ok",
                            "from_device_id": "dev_tablet00001",
                            "to_device_id": store.current.device_id,
                            "request_id": req["request_id"],
                            "success": True,
                            "output": "Studio Pad chimed!",
                        }
                    )
                )

            t_responder = threading.Thread(target=_reply_from_tablet, daemon=True)
            t_responder.start()
            ping_tab = client.post("/ui/mesh/device/ping", json={"device_id": "dev_tablet00001"})
            t_responder.join(timeout=5.0)
            assert ping_tab.status_code == 200
            assert ping_tab.json()["ok"] is True
            assert "Studio Pad chimed!" in ping_tab.json()["message"]

            # Verify phone_ws did NOT receive the tablet-only ring_locator
            phone_ws.send_text(json.dumps({"type": "heartbeat", "device_id": "dev_phone000001"}))
            assert json.loads(phone_ws.receive_text())["type"] == "heartbeat_ack"

            # 4) Verify Self-Awareness Persona injects Current Device (Self) + Connected Mesh Devices
            roster_now = hub.list_mesh_devices_with_status()
            prompt = build_system_prompt(
                store.current,
                "CPU 10%",
                hub.phone_status_summary(),
                [],
                [],
                phone_linked=True,
                mesh_devices=roster_now,
            )
            assert "## Current Device (Self)" in prompt
            assert "Desk Tower [THIS DEVICE]" in prompt
            assert "Device Type: desktop" in prompt
            assert f"Device ID: {store.current.device_id}" in prompt
            assert "## Connected Mesh Devices" in prompt
            assert "Pocket Phone" in prompt
            assert "Studio Pad" in prompt


@pytest.mark.asyncio
async def test_nway_four_device_wake_arbitration() -> None:
    """Tests N-way (<65ms) deterministic wake arbitration across 4 simultaneous mesh devices."""
    from jarvis_win.link.arbitration import WakeArbitrator, WakeClaim, resolve_winner_many

    # 1) Unlocked beats locked regardless of louder mic on locked device
    claims_1 = [
        WakeClaim("phone", peak_rms=0.85, screen_unlocked=False, user_active_last_30s=False, ts_ms=100, device_id="dev_0001"),
        WakeClaim("tablet", peak_rms=0.70, screen_unlocked=False, user_active_last_30s=False, ts_ms=100, device_id="dev_0002"),
        WakeClaim("desktop", peak_rms=0.22, screen_unlocked=True, user_active_last_30s=False, ts_ms=100, device_id="dev_0003"),
        WakeClaim("laptop", peak_rms=0.35, screen_unlocked=True, user_active_last_30s=False, ts_ms=100, device_id="dev_0004"),
    ]
    assert resolve_winner_many(claims_1) == "dev_0004"
    assert resolve_winner_many(list(reversed(claims_1))) == "dev_0004"

    # 2) Close RMS tie (<= 0.015) broken by user_active_last_30s
    claims_2 = [
        WakeClaim("desktop", peak_rms=0.40, screen_unlocked=True, user_active_last_30s=False, ts_ms=200, device_id="dev_a"),
        WakeClaim("laptop", peak_rms=0.39, screen_unlocked=True, user_active_last_30s=True, ts_ms=200, device_id="dev_b"),
        WakeClaim("phone", peak_rms=0.395, screen_unlocked=True, user_active_last_30s=False, ts_ms=200, device_id="dev_c"),
        WakeClaim("tablet", peak_rms=0.20, screen_unlocked=True, user_active_last_30s=True, ts_ms=200, device_id="dev_d"),
    ]
    assert resolve_winner_many(claims_2) == "dev_b"

    # 3) Exact tie across all 4 devices -> deterministic lexicographic device_id winner regardless of order
    claims_3 = [
        WakeClaim("phone", peak_rms=0.30, screen_unlocked=True, user_active_last_30s=True, ts_ms=300, device_id="dev_zzzz"),
        WakeClaim("tablet", peak_rms=0.30, screen_unlocked=True, user_active_last_30s=True, ts_ms=300, device_id="dev_aaaa"),
        WakeClaim("desktop", peak_rms=0.30, screen_unlocked=True, user_active_last_30s=True, ts_ms=300, device_id="dev_mmmm"),
        WakeClaim("laptop", peak_rms=0.30, screen_unlocked=True, user_active_last_30s=True, ts_ms=300, device_id="dev_bbbb"),
    ]
    assert resolve_winner_many(claims_3) == "dev_aaaa"
    assert resolve_winner_many(list(reversed(claims_3))) == "dev_aaaa"

    # 4) Async WakeArbitrator collects 3 simultaneous peer claims within the 65ms window
    arb = WakeArbitrator(window_ms=50)
    local = WakeClaim("desktop", peak_rms=0.25, screen_unlocked=True, user_active_last_30s=False, ts_ms=500, device_id="dev_pc1")

    async def _send_and_simulate_peers(_c: WakeClaim) -> None:
        arb.on_peer_claim(WakeClaim("phone", 0.18, True, False, 501, device_id="dev_ph1"))
        arb.on_peer_claim(WakeClaim("tablet", 0.42, True, True, 502, device_id="dev_tb1"))
        arb.on_peer_claim(WakeClaim("laptop", 0.24, False, False, 503, device_id="dev_lp1"))

    should_wake, reason = await arb.arbitrate_local_wake(local, is_peer_connected=True, send_claim_to_peer=_send_and_simulate_peers)
    assert should_wake is False
    assert "dev_tb1" in reason and "_of_4" in reason


def test_intercom_announce_and_inbound_handling(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Tests mesh_intercom_announce (targeted & broadcast) and inbound intercom chime/toast/speech handling."""
    import jarvis_win.main as main_mod
    from jarvis_win.tools.base import ToolContext

    toasts: list[tuple[str, str]] = []
    monkeypatch.setattr(main_mod, "_show_windows_toast_sync", lambda t, m: toasts.append((t, m)) or "ok")

    store = SettingsStore(tmp_path / "settings.json")
    store.update({"device_name": "Studio Desktop", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "jarvis.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    spoken: list[str] = []

    with TestClient(app) as client:
        runtime = app.state.runtime
        hub = runtime.phone_hub
        tok = store.current.pc_bridge_token

        async def _fake_speak(msg: str, caption: str | None = None) -> None:
            spoken.append(msg)

        monkeypatch.setattr(runtime.orchestrator, "speak_announcement", _fake_speak)

        with client.websocket_connect("/ws/ui") as ui_ws, client.websocket_connect(
            f"/ws/mesh?token={tok}"
        ) as ph_ws, client.websocket_connect(f"/ws/mesh?token={tok}") as tb_ws:
            assert json.loads(ui_ws.receive_text())["type"] == "init"
            for peer_ws, did, name, dtype, plat in (
                (ph_ws, "dev_ph_ic1", "Pocket Phone", "phone", "android"),
                (tb_ws, "dev_tb_ic2", "Desk Tablet", "tablet", "ipados"),
            ):
                assert json.loads(peer_ws.receive_text())["type"] == "hello"
                assert json.loads(peer_ws.receive_text())["type"] == "sync_delta"
                peer_ws.send_text(
                    json.dumps(
                        {
                            "type": "hello",
                            "device_id": did,
                            "device_name": name,
                            "device_type": dtype,
                            "platform": plat,
                        }
                    )
                )
                peer_ws.send_text(json.dumps({"type": "heartbeat", "device_id": did}))
                assert json.loads(peer_ws.receive_text())["type"] == "heartbeat_ack"

            ctx = ToolContext(
                settings_store=store,
                db=db,
                gemini_factory=runtime.orchestrator.build_gemini_client,
                phone_hub=hub,
                notify_ui=runtime.broadcast_ui,
            )
            ic_tool = runtime.registry.get("mesh_intercom_announce")
            assert ic_tool is not None

            # 1) Broadcast to 'others' -> reaches BOTH phone and tablet
            res_all = asyncio.run_coroutine_threadsafe(
                ic_tool.execute({"target_device": "others", "message": "Dinner is ready"}, ctx), runtime.loop  # type: ignore[arg-type]
            ).result(timeout=5.0)
            assert res_all.success is True
            m_ph = json.loads(ph_ws.receive_text())
            m_tb = json.loads(tb_ws.receive_text())
            assert m_ph["type"] == "intercom" and m_ph["message"] == "Dinner is ready" and m_ph["sender_name"] == "Studio Desktop"
            assert m_tb["type"] == "intercom" and m_tb["message"] == "Dinner is ready"

            # 2) Targeted to 'Desk Tablet' -> ONLY tablet receives it
            res_one = asyncio.run_coroutine_threadsafe(
                ic_tool.execute({"target_device": "Desk Tablet", "message": "Check your notes"}, ctx), runtime.loop  # type: ignore[arg-type]
            ).result(timeout=5.0)
            assert res_one.success is True
            m_tb2 = json.loads(tb_ws.receive_text())
            assert m_tb2["type"] == "intercom" and m_tb2["message"] == "Check your notes"
            ph_ws.send_text(json.dumps({"type": "heartbeat", "device_id": "dev_ph_ic1"}))
            assert json.loads(ph_ws.receive_text())["type"] == "heartbeat_ack"

            # 3) Inbound intercom from Pocket Phone -> Windows emits UI toast + speaks announcement
            ph_ws.send_text(
                json.dumps(
                    {
                        "type": "intercom",
                        "msg_id": "m_ic_in_1",
                        "from_device_id": "dev_ph_ic1",
                        "to_device_id": store.current.device_id,
                        "sender_name": "Pocket Phone",
                        "message": "Meeting starts in 5 minutes",
                        "speak": True,
                    }
                )
            )
            saw_intercom = False
            for _ in range(12):
                ev = json.loads(ui_ws.receive_text())
                if ev.get("type") == "intercom":
                    assert ev["sender_name"] == "Pocket Phone"
                    assert "Meeting starts in 5 minutes" in ev["toast"]
                    saw_intercom = True
                    break
            assert saw_intercom is True
            assert "Meeting starts in 5 minutes" in spoken
            assert any("Pocket Phone" in t and "Meeting starts in 5 minutes" in m for t, m in toasts)

            # 4) Inbound relay_tool(action="intercom") also works cleanly
            tb_ws.send_text(
                json.dumps(
                    {
                        "type": "relay_tool",
                        "request_id": "ic_rel_1",
                        "from_device_id": "dev_tb_ic2",
                        "action": "intercom",
                        "payload": {"message": "Coffee ready", "speak": True},
                    }
                )
            )
            rr = json.loads(tb_ws.receive_text())
            assert rr["type"] == "relay_result" and rr["request_id"] == "ic_rel_1" and rr["success"] is True
            assert "Coffee ready" in spoken


def test_reminders_dismiss_everywhere_and_builtin_protocols(tmp_path: Path) -> None:
    """Tests built-in Study Mode + Bedtime protocols and Dismiss-Everywhere CRDT reminder sync."""
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.ecosystem import DismissReminderTool

    db_a = JarvisDatabase(tmp_path / "rem_a.db")
    db_b = JarvisDatabase(tmp_path / "rem_b.db")

    # Verify all 6 multi-device built-in protocols exist
    proto_triggers = {p["trigger_phrase"] for p in db_a.list_protocols()}
    assert {"focus protocol", "study mode", "gaming mode", "bedtime", "leaving home", "morning briefing"}.issubset(
        proto_triggers
    )

    # Create active reminder on A and sync to B
    rem = db_a.add_reminder(
        title="Take Medication",
        message="Take evening vitamins",
        trigger_at_ms=9_999_999_999_000,
        sync_uid="rem_vitamins_1",
        updated_at_ms=10_000,
    )
    assert rem["active"] == 1 and rem["dismissed_at_ms"] == 0
    db_b.merge_sync_snapshot(db_a.export_sync_snapshot())
    assert len(db_b.list_reminders(active_only=True)) == 1

    # Dismiss on A via DismissReminderTool -> stamps dismissed_at_ms & active=0
    store_a = SettingsStore(tmp_path / "s_a.json")
    ctx = ToolContext(settings_store=store_a, db=db_a, gemini_factory=lambda: None, phone_hub=None)
    res = asyncio.run(DismissReminderTool().execute({"sync_uid": "rem_vitamins_1"}, ctx))
    assert res.success is True
    assert db_a.list_reminders(active_only=True) == []
    all_a = db_a.list_reminders(active_only=False)
    assert all_a[0]["dismissed_at_ms"] > 0 and all_a[0]["active"] == 0

    # Sync snapshot to B -> B silences & deactivates reminder immediately
    merged = db_b.merge_sync_snapshot(db_a.export_sync_snapshot())
    assert merged["reminders"] >= 1
    assert db_b.list_reminders(active_only=True) == []
    all_b = db_b.list_reminders(active_only=False)
    assert all_b[0]["dismissed_at_ms"] == all_a[0]["dismissed_at_ms"]
    assert all_b[0]["active"] == 0

    db_a.close()
    db_b.close()


@pytest.mark.asyncio
async def test_encrypted_conversation_continuity_tail_roundtrip(tmp_path: Path) -> None:
    """Tests AES-256-GCM encrypted rolling 8-turn conversation_tail sync & persona prompt injection."""
    from jarvis_win.agent.persona import build_system_prompt

    store_a = SettingsStore(tmp_path / "cont_a.json")
    store_a.update({"device_name": "Desk PC", "conversation_continuity_enabled": True})
    db_a = JarvisDatabase(tmp_path / "cont_a.db")
    app_a = create_app(settings_store=store_a, db=db_a, enable_hardware=False)

    store_b = SettingsStore(tmp_path / "cont_b.json")
    store_b.update(
        {
            "device_name": "Travel Laptop",
            "mesh_id": store_a.current.mesh_id,
            "mesh_secret": store_a.current.mesh_secret,
            "conversation_continuity_enabled": True,
        }
    )
    db_b = JarvisDatabase(tmp_path / "cont_b.db")
    app_b = create_app(settings_store=store_b, db=db_b, enable_hardware=False)

    await app_a.state.runtime.start(enable_hardware=False)
    await app_b.state.runtime.start(enable_hardware=False)
    try:
        # Publish 10 turns on Node A -> rolling tail retains only the latest 8 turns, encrypted under mesh_secret
        turns = [{"role": "user" if i % 2 == 0 else "assistant", "text": f"Turn number {i} about Q3 roadmap"} for i in range(10)]
        pub = await app_a.state.runtime.phone_hub.publish_conversation_turns(turns, broadcast=False)
        assert pub is not None and pub["count"] == 8
        assert "Q3 roadmap" not in pub["ciphertext"]

        snap_a = db_a.export_sync_snapshot()
        assert snap_a["conversation_tail"] is not None
        assert "Q3 roadmap" not in snap_a["conversation_tail"]["ciphertext"]

        counts = await app_b.state.runtime.phone_hub._apply_remote_sync_payload(snap_a, emit_ui=False)
        assert counts["conversation_tail"] == 1

        ctx_turns = app_b.state.runtime.phone_hub.get_recent_cross_device_context(max_age_sec=1800.0)
        assert len(ctx_turns) == 8
        assert ctx_turns[0]["text"] == "Turn number 2 about Q3 roadmap"
        assert ctx_turns[-1]["text"] == "Turn number 9 about Q3 roadmap"
        assert ctx_turns[-1]["device_name"] == "Desk PC"

        prompt = build_system_prompt(
            store_b.current,
            "CPU 5%",
            "Online",
            [],
            [],
            phone_linked=True,
            cross_device_history=ctx_turns,
        )
        assert "## Recent Cross-Device Conversation Context" in prompt
        assert "[Desk PC] Assistant: Turn number 9 about Q3 roadmap" in prompt

        # Disabling conversation_continuity_enabled returns empty context
        store_b.update({"conversation_continuity_enabled": False})
        assert app_b.state.runtime.phone_hub.get_recent_cross_device_context() == []
    finally:
        await app_a.state.runtime.stop()
        await app_b.state.runtime.stop()


def test_live_clipboard_auto_sync_privacy_and_loop_guard(tmp_path: Path) -> None:
    """Verifies live_clipboard_auto_sync is OFF by default, respects Privacy Shield, and prevents echo loops."""
    from jarvis_win.link.phone_hub import compute_clipboard_sha256

    store = SettingsStore(tmp_path / "clip_settings.json")
    assert store.current.live_clipboard_auto_sync is False
    db = JarvisDatabase(tmp_path / "clip.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    written_clips: list[str] = []
    app.state.runtime.phone_hub._set_clipboard_fn = lambda txt: (written_clips.append(txt) or True)

    with TestClient(app) as client:
        runtime = app.state.runtime
        hub = runtime.phone_hub
        tok = store.current.pc_bridge_token

        with client.websocket_connect(f"/ws/mesh?token={tok}") as ph_ws:
            assert json.loads(ph_ws.receive_text())["type"] == "hello"
            assert json.loads(ph_ws.receive_text())["type"] == "sync_delta"
            ph_ws.send_text(json.dumps({"type": "hello", "device_id": "dev_clip_ph", "device_name": "Phone"}))
            ph_ws.send_text(json.dumps({"type": "heartbeat", "device_id": "dev_clip_ph"}))
            assert json.loads(ph_ws.receive_text())["type"] == "heartbeat_ack"

            # 1) OFF by default -> local changes NOT pushed and inbound clipboard_push IGNORED
            pushed_off = asyncio.run_coroutine_threadsafe(
                hub.process_local_clipboard_change("should not send", "Notepad"), runtime.loop  # type: ignore[arg-type]
            ).result(timeout=5.0)
            assert pushed_off is False

            ph_ws.send_text(
                json.dumps(
                    {
                        "type": "clipboard_push",
                        "msg_id": "m_clip_ignored_1",
                        "from_device_id": "dev_clip_ph",
                        "to_device_id": "*",
                        "text": "from phone while off",
                        "sha256": compute_clipboard_sha256("from phone while off"),
                        "auto_sync": True,
                    }
                )
            )
            ph_ws.send_text(json.dumps({"type": "heartbeat", "device_id": "dev_clip_ph"}))
            assert json.loads(ph_ws.receive_text())["type"] == "heartbeat_ack"
            assert written_clips == []

            # 2) Opt-in ON -> Privacy Shield still blocks password managers & banking apps
            store.update({"live_clipboard_auto_sync": True})
            blocked_pw = asyncio.run_coroutine_threadsafe(
                hub.process_local_clipboard_change("s3cr3t-pass", "Bitwarden - Vault"), runtime.loop  # type: ignore[arg-type]
            ).result(timeout=5.0)
            blocked_bank = asyncio.run_coroutine_threadsafe(
                hub.process_local_clipboard_change("IBAN-1234", "Sparkasse Online Banking - Edge"), runtime.loop  # type: ignore[arg-type]
            ).result(timeout=5.0)
            assert blocked_pw is False and blocked_bank is False

            # 3) Normal window -> broadcasts clipboard_push with sha256; duplicate suppressed
            sent_ok = asyncio.run_coroutine_threadsafe(
                hub.process_local_clipboard_change("hello mesh clip", "Visual Studio Code"), runtime.loop  # type: ignore[arg-type]
            ).result(timeout=5.0)
            assert sent_ok is True
            clip_frame = json.loads(ph_ws.receive_text())
            assert clip_frame["type"] == "clipboard_push"
            assert clip_frame["text"] == "hello mesh clip"
            assert clip_frame["sha256"] == compute_clipboard_sha256("hello mesh clip")
            assert clip_frame["auto_sync"] is True

            dup_send = asyncio.run_coroutine_threadsafe(
                hub.process_local_clipboard_change("hello mesh clip", "Visual Studio Code"), runtime.loop  # type: ignore[arg-type]
            ).result(timeout=5.0)
            assert dup_send is False

            # 4) Inbound clipboard_push applies ONCE and arms anti-loop cache so watcher never bounces it back
            ph_ws.send_text(
                json.dumps(
                    {
                        "type": "clipboard_push",
                        "msg_id": "m_clip_in_2",
                        "from_device_id": "dev_clip_ph",
                        "to_device_id": "*",
                        "text": "synced from phone",
                        "sha256": compute_clipboard_sha256("synced from phone"),
                        "auto_sync": True,
                    }
                )
            )
            ph_ws.send_text(json.dumps({"type": "heartbeat", "device_id": "dev_clip_ph"}))
            assert json.loads(ph_ws.receive_text())["type"] == "heartbeat_ack"
            assert written_clips == ["synced from phone"]

            echo_attempt = asyncio.run_coroutine_threadsafe(
                hub.process_local_clipboard_change("synced from phone", "Notepad"), runtime.loop  # type: ignore[arg-type]
            ).result(timeout=5.0)
            assert echo_attempt is False


def test_stark_drop_handoff_media_vision_alert_and_roaming(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Tests inbound 25MB Stark Drop receiver, mesh_handoff_media, vision privacy toast, capability routing, and LAN+VPN roaming."""
    import base64
    import threading
    import jarvis_win.main as main_mod
    from jarvis_win.tools.base import ToolContext

    toasts: list[tuple[str, str]] = []
    monkeypatch.setattr(main_mod, "_show_windows_toast_sync", lambda t, m: toasts.append((t, m)) or "ok")
    drop_dir = tmp_path / "jarvis_drops"
    monkeypatch.setenv("JARVIS_DOWNLOADS_DIR", str(drop_dir))

    store = SettingsStore(tmp_path / "stage_c_settings.json")
    store.update({"device_name": "Main Desktop", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "stage_c.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    with TestClient(app) as client:
        runtime = app.state.runtime
        hub = runtime.phone_hub
        tok = store.current.pc_bridge_token

        # Mock pc_media_control so media_pause doesn't send real OS media key events during test
        paused_calls: list[str] = []

        class _FakeMediaTool:
            spec = runtime.registry.get("pc_media_control").spec  # type: ignore[union-attr]

            async def execute(self, args: dict, _ctx: ToolContext):
                from jarvis_win.tools.base import ToolResult

                paused_calls.append(str(args.get("command")))
                return ToolResult.ok("Paused local media.")

        runtime.registry.register(_FakeMediaTool())  # type: ignore[arg-type]

        # 1) LAN + Tailscale VPN endpoint priority ordering (mDNS LAN -> stored LAN -> stored VPN 100.64.x.x)
        db.upsert_mesh_device(
            {
                "device_id": "dev_remote_pc",
                "display_name": "Remote PC",
                "device_type": "desktop",
                "platform": "windows",
                "capabilities": ["local_host", "screen_vision"],
                "lan_urls": ["http://192.0.2.20:8765"],
                "vpn_urls": ["http://100.64.0.42:8765"],
                "updated_at_ms": 50_000,
            }
        )
        hub._mdns_peer_urls["dev_remote_pc"] = "ws://192.0.2.25:8765/ws/mesh"
        ordered_urls = hub.candidate_peer_ws_urls("dev_remote_pc")
        assert ordered_urls == [
            "ws://192.0.2.25:8765/ws/mesh",
            "ws://192.0.2.20:8765/ws/mesh",
            "ws://100.64.0.42:8765/ws/mesh",
        ]

        with client.websocket_connect("/ws/ui") as ui_ws, client.websocket_connect(
            f"/ws/mesh?token={tok}"
        ) as ph_ws, client.websocket_connect(f"/ws/mesh?token={tok}") as tb_ws:
            assert json.loads(ui_ws.receive_text())["type"] == "init"
            for p_ws, did, name, dtype, plat, caps in (
                (ph_ws, "dev_ph_sc", "Pocket Phone", "phone", "android", ["whatsapp", "ir_blaster", "camera_peek"]),
                (tb_ws, "dev_tb_sc", "Desk Tablet", "tablet", "ipados", ["apple_calendar", "apple_shortcuts"]),
            ):
                assert json.loads(p_ws.receive_text())["type"] == "hello"
                assert json.loads(p_ws.receive_text())["type"] == "sync_delta"
                p_ws.send_text(
                    json.dumps(
                        {
                            "type": "hello",
                            "device_id": did,
                            "device_name": name,
                            "device_type": dtype,
                            "platform": plat,
                            "capabilities": caps,
                        }
                    )
                )
                p_ws.send_text(json.dumps({"type": "heartbeat", "device_id": did}))
                assert json.loads(p_ws.receive_text())["type"] == "heartbeat_ack"

            # 2) Smart Capability Auto-Routing lookup
            wa_dev = hub.find_device_with_capability("whatsapp")
            assert wa_dev is not None and wa_dev["device_id"] == "dev_ph_sc"
            cal_dev = hub.find_device_with_capability("apple_calendar")
            assert cal_dev is not None and cal_dev["device_id"] == "dev_tb_sc"

            # 3) Inbound Stark Drop receive_file sanitizes filename & saves cleanly in Downloads/Jarvis
            raw_payload = b"Stark Drop test payload bytes 12345"
            ph_ws.send_text(
                json.dumps(
                    {
                        "type": "relay_tool",
                        "request_id": "drop_1",
                        "from_device_id": "dev_ph_sc",
                        "action": "receive_file",
                        "payload": {
                            "filename": "../../bad:file?.txt",
                            "data_b64": base64.b64encode(raw_payload).decode("ascii"),
                        },
                    }
                )
            )
            drop_res = json.loads(ph_ws.receive_text())
            assert drop_res["type"] == "relay_result" and drop_res["request_id"] == "drop_1" and drop_res["success"] is True
            saved_files = list(drop_dir.glob("*.txt"))
            assert len(saved_files) == 1
            assert saved_files[0].read_bytes() == raw_payload
            assert ".." not in saved_files[0].name and ":" not in saved_files[0].name
            assert any("Received" in m and "Pocket Phone" in m for _t, m in toasts)

            # 4) Inbound remote camera/vision inspection triggers clear non-silent privacy toast
            ph_ws.send_text(
                json.dumps(
                    {
                        "type": "relay_tool",
                        "request_id": "vis_1",
                        "from_device_id": "dev_ph_sc",
                        "action": "list_cameras",
                        "payload": {},
                    }
                )
            )
            vis_res = json.loads(ph_ws.receive_text())
            assert vis_res["type"] == "relay_result" and vis_res["request_id"] == "vis_1"
            assert any("Camera/Screen inspected via Mesh by Pocket Phone" in m for _t, m in toasts)

            # 5) mesh_handoff_media pauses local playback and relays open_url to Desk Tablet
            ctx = ToolContext(
                settings_store=store,
                db=db,
                gemini_factory=runtime.orchestrator.build_gemini_client,
                phone_hub=hub,
                notify_ui=runtime.broadcast_ui,
            )
            handoff_tool = runtime.registry.get("mesh_handoff_media")
            assert handoff_tool is not None

            def _tablet_open_url_responder() -> None:
                req = json.loads(tb_ws.receive_text())
                assert req["type"] == "relay_tool" and req["action"] == "open_url"
                assert req["payload"]["url"] == "https://example.com/watch?v=42"
                tb_ws.send_text(
                    json.dumps(
                        {
                            "type": "relay_result",
                            "from_device_id": "dev_tb_sc",
                            "to_device_id": store.current.device_id,
                            "request_id": req["request_id"],
                            "success": True,
                            "output": "Opened URL on Desk Tablet.",
                        }
                    )
                )

            t_resp = threading.Thread(target=_tablet_open_url_responder, daemon=True)
            t_resp.start()
            h_res = asyncio.run_coroutine_threadsafe(
                handoff_tool.execute(
                    {"target_device": "Desk Tablet", "url": "https://example.com/watch?v=42", "pause_local": True}, ctx
                ),
                runtime.loop,  # type: ignore[arg-type]
            ).result(timeout=5.0)
            t_resp.join(timeout=5.0)
            assert h_res.success is True
            assert "pause" in paused_calls
            assert "Opened URL on Desk Tablet" in h_res.output


def test_bilingual_german_detector_and_streaming_tag_stripper() -> None:
    """Tests upgraded differential EN-vs-DE scorer, short Stark German replies, [DE]/[EN] streaming stripper, and German TTS style."""
    from jarvis_win.agent.persona import LanguageTagStreamFilter, strip_language_tag

    # Short 1-2 word German replies must ALL detect as 'de'
    for phrase in (
        "Erledigt, Sir.",
        "Verstanden.",
        "Alles klar.",
        "Musik pausiert.",
        "Guten Abend, Sir.",
        "Jawohl, sofort.",
        "Bildschirm gesperrt.",
        "Verbindung aktiviert.",
        "Stelle die Lautstärke bitte auf 40 Prozent.",
    ):
        assert detect_spoken_language(phrase) == "de", f"Expected 'de' for {phrase!r}"

    # English replies & commands must detect as 'en'
    for phrase in (
        "Done, Sir.",
        "Understood, Sir.",
        "Music paused.",
        "Good evening, Sir.",
        "Set laptop brightness to 70 percent.",
        "The kitchen light is turned off.",
    ):
        assert detect_spoken_language(phrase) == "en", f"Expected 'en' for {phrase!r}"

    # Explicit tags take highest precedence
    assert detect_spoken_language("[DE] OK, Sir.") == "de"
    assert detect_spoken_language("[EN] Alles.") == "en"
    assert strip_language_tag("[DE] Erledigt, Sir.") == ("de", "Erledigt, Sir.")
    assert strip_language_tag("  [en]  Done, Sir.") == ("en", "Done, Sir.")
    assert strip_language_tag("No tag here.") == (None, "No tag here.")

    # Streaming chunk-by-chunk tag stripper (tag split across tokens)
    flt_de = LanguageTagStreamFilter()
    chunks_de = [flt_de.push("["), flt_de.push("D"), flt_de.push("E"), flt_de.push("]"), flt_de.push(" Erledigt, "), flt_de.push("Sir.")]
    chunks_de.append(flt_de.flush())
    assert flt_de.detected_lang == "de"
    assert "".join(chunks_de) == "Erledigt, Sir."

    flt_en = LanguageTagStreamFilter()
    chunks_en = [flt_en.push("[EN] "), flt_en.push("All systems nominal.")]
    chunks_en.append(flt_en.flush())
    assert flt_en.detected_lang == "en"
    assert "".join(chunks_en) == "All systems nominal."

    flt_plain = LanguageTagStreamFilter()
    assert flt_plain.push("Good evening, Sir.") == "Good evening, Sir."
    assert flt_plain.detected_lang is None

    # Upgraded German Gemini 3.8 TTS styling mentions Hochdeutsch & modern loanwords
    de_tts = GeminiTtsClient.build_payload("gemini-3.8-flash-lite-tts", "Musik pausiert.", "Charon", "de")
    style_de = de_tts["contents"][0]["parts"][0]["speechMetadata"]["style"]
    assert "Hochdeutsch" in style_de
    for loanword in ("YouTube", "Spotify", "WhatsApp", "iPad"):
        assert loanword in style_de


def test_tier0_local_reflexes_en_and_de(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Tests <50ms Tier 0 EN + DE local reflexes offline without any API key or cloud call."""
    import psutil
    from jarvis_win.agent.local_reflex import match_local_reflex

    class _FakeBattery:
        percent = 73
        power_plugged = False

    monkeypatch.setattr(psutil, "sensors_battery", lambda: _FakeBattery())

    # English reflexes
    assert match_local_reflex("volume up").intent == "volume_up"  # type: ignore[union-attr]
    assert match_local_reflex("volume down").intent == "volume_down"  # type: ignore[union-attr]
    assert match_local_reflex("mute").intent == "volume_mute"  # type: ignore[union-attr]
    m_vol_en = match_local_reflex("set volume to 45%")
    assert m_vol_en is not None and m_vol_en.language == "en" and m_vol_en.tool_args == {"level": 45}
    assert match_local_reflex("pause music").tool_args == {"command": "pause"}  # type: ignore[union-attr]
    assert match_local_reflex("play music").tool_args == {"command": "play"}  # type: ignore[union-attr]
    assert match_local_reflex("next track").tool_args == {"command": "next"}  # type: ignore[union-attr]
    assert match_local_reflex("previous music").tool_args == {"command": "previous"}  # type: ignore[union-attr]
    assert match_local_reflex("lock pc").tool_name == "pc_lock"  # type: ignore[union-attr]
    m_time_en = match_local_reflex("what time is it?")
    assert m_time_en is not None and m_time_en.language == "en" and m_time_en.reply.startswith("It is ")
    m_batt_en = match_local_reflex("battery")
    assert m_batt_en is not None and m_batt_en.language == "en" and "73 percent" in m_batt_en.reply

    # German reflexes
    m_de_up = match_local_reflex("Hey Jarvis, lauter bitte")
    assert m_de_up is not None and m_de_up.language == "de" and m_de_up.intent == "volume_up"
    assert match_local_reflex("leiser").language == "de"  # type: ignore[union-attr]
    assert match_local_reflex("stumm").tool_args == {"mute": True}  # type: ignore[union-attr]
    m_vol_de = match_local_reflex("Lautstärke 40 Prozent")
    assert m_vol_de is not None and m_vol_de.language == "de" and m_vol_de.tool_args == {"level": 40}
    assert match_local_reflex("Musik pausieren").language == "de"  # type: ignore[union-attr]
    assert match_local_reflex("weiter").tool_args == {"command": "next"}  # type: ignore[union-attr]
    assert match_local_reflex("vorheriges").tool_args == {"command": "previous"}  # type: ignore[union-attr]
    assert match_local_reflex("Bildschirm sperren").tool_name == "pc_lock"  # type: ignore[union-attr]
    m_time_de = match_local_reflex("Wie spät ist es?")
    assert m_time_de is not None and m_time_de.language == "de" and "Uhr" in m_time_de.reply
    m_batt_de = match_local_reflex("Akkustand")
    assert m_batt_de is not None and m_batt_de.language == "de" and "73 Prozent" in m_batt_de.reply

    # Compound / cross-device prompts must NOT be swallowed by Tier 0 reflexes
    assert match_local_reflex("pause music and open chrome") is None
    assert match_local_reflex("lauter auf meinem handy") is None

    # End-to-end offline execution via orchestrator with empty API key (no cloud call!)
    store = SettingsStore(tmp_path / "reflex_settings.json")
    store.update({"gemini_api_key": "", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "reflex.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    with TestClient(app) as client:
        res_de = client.post("/ui/directive", json={"text": "Wie spät ist es?", "speak": False})
        assert res_de.status_code == 200
        assert "Uhr" in res_de.json()["reply"]

        res_en = client.post("/ui/directive", json={"text": "battery", "speak": False})
        assert res_en.status_code == 200
        assert "73 percent" in res_en.json()["reply"]


@pytest.mark.asyncio
async def test_thinking_level_minimal_deep_think_specialist_and_escalation(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Tests thinkingLevel=MINIMAL + thoughtSignature, deep_think_specialist registration/Privacy Shield, and Tier 2 routing."""
    from jarvis_win.agent.gemini_client import GeminiClient, LlmMessage, LlmResponse, ToolCall
    from jarvis_win.agent.orchestrator import should_escalate_to_strong_model
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.ecosystem import DeepThinkSpecialistTool

    # 1) thinkingLevel defaults & clamping: MINIMAL for Flash-Lite only; Gemini 4 clamps MINIMAL -> LOW (MEDIUM for Neon)
    c_lite = GeminiClient("fake-key", model="gemini-3.5-flash-lite")
    assert c_lite.thinking_level == "MINIMAL"
    body_lite = c_lite.build_request_body(
        "sys",
        [
            LlmMessage(role="user", content="Hi"),
            LlmMessage(
                role="assistant",
                content="",
                tool_calls=[ToolCall(id="t1", name="pc_get_telemetry", arguments={}, thought_signature="sig_abc")],
            ),
        ],
        [],
    )
    assert body_lite["generationConfig"]["thinkingConfig"] == {"thinkingLevel": "MINIMAL"}
    assert body_lite["contents"][1]["parts"][0]["thoughtSignature"] == "sig_abc"

    c_hydro = GeminiClient("fake-key", model="gemini-4-hydrogen")
    assert c_hydro.thinking_level == "LOW"
    c_hydro_clamped = GeminiClient("fake-key", model="gemini-4-hydrogen", thinking_level="MINIMAL")
    assert c_hydro_clamped.thinking_level == "LOW"
    body_hydro = c_hydro_clamped.build_request_body("sys", [LlmMessage(role="user", content="Hi")], [])
    assert body_hydro["generationConfig"]["thinkingConfig"] == {"thinkingLevel": "LOW"}

    c_neon = GeminiClient("fake-key", model="gemini-4-neon")
    assert c_neon.thinking_level == "MEDIUM"
    c_neon_clamped = GeminiClient("fake-key", model="gemini-4-neon", thinking_level="MINIMAL")
    assert c_neon_clamped.thinking_level == "LOW"
    body_neon = c_neon.build_request_body("sys", [LlmMessage(role="user", content="Analyze")], [])
    assert body_neon["generationConfig"]["thinkingConfig"] == {"thinkingLevel": "MEDIUM"}

    # 2) Pre-flight complexity escalation router
    store = SettingsStore(tmp_path / "esc_settings.json")
    assert store.current.thinking_level == "MINIMAL"
    assert store.current.auto_escalate_strong_model is True
    assert store.current.strong_model == "gemini-4-neon"
    assert should_escalate_to_strong_model("Open Spotify", store.current) is False
    assert should_escalate_to_strong_model("Debug this Python asyncio deadlock stack trace step by step", store.current) is True
    assert should_escalate_to_strong_model("Erstelle einen mehrstufigen Plan für die Architektur", store.current) is True
    assert should_escalate_to_strong_model("a" * 240, store.current) is True
    store.update({"auto_escalate_strong_model": False})
    assert should_escalate_to_strong_model("Debug this stack trace", store.current) is False
    store.update({"auto_escalate_strong_model": True, "gemini_api_key": "fake-key", "tts_enabled": False, "sound_effects_enabled": False})

    # 3) deep_think_specialist registered in runtime + uses gemini-4-neon MEDIUM + honors Privacy Shield
    db = JarvisDatabase(tmp_path / "esc.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    await app.state.runtime.start(enable_hardware=False)
    try:
        tool = app.state.runtime.registry.get("deep_think_specialist")
        assert isinstance(tool, DeepThinkSpecialistTool)
        ctx = ToolContext(
            settings_store=store,
            db=db,
            gemini_factory=app.state.runtime.orchestrator.build_gemini_client,
            phone_hub=app.state.runtime.phone_hub,
        )
        strong_c = tool.build_strong_client(ctx)
        assert strong_c.model == "gemini-4-neon"
        assert strong_c.thinking_level == "MEDIUM"

        # Privacy Shield must block screen capture on a password manager window
        import jarvis_win.tools.ecosystem as eco_mod

        monkeypatch.setattr(eco_mod, "get_foreground_window_title", lambda: "Bitwarden - Vault")
        blocked = await tool.execute({"task": "Inspect error", "include_screen": True}, ctx)
        assert blocked.success is False and "Privacy Shield" in blocked.output

        # 4) Verify audio-strip language amnesia fix & [DE] tag stripping inside orchestrator turn
        seen_audio_replacements: list[str] = []
        turn_calls = 0

        class _FakeToolThenGermanClient:
            async def complete_streaming(self, _sys, msgs, _tools, on_delta=None):
                nonlocal turn_calls
                turn_calls += 1
                if turn_calls == 1:
                    return LlmResponse(
                        text="",
                        tool_calls=[ToolCall(id="tc_1", name="pc_get_telemetry", arguments={})],
                    )
                seen_audio_replacements.append(msgs[0].content)
                if on_delta:
                    on_delta("[D")
                    on_delta("E] ")
                    on_delta("Erledigt, Sir.")
                return LlmResponse(text="[DE] Erledigt, Sir.")

        monkeypatch.setattr(app.state.runtime.orchestrator, "build_llm_client", lambda **_kw: _FakeToolThenGermanClient())
        reply = await app.state.runtime.orchestrator._execute_turn(
            user_text="", audio_wav=b"RIFFxxxxWAVEfmt ", speak=False
        )
        assert reply == "Erledigt, Sir."
        assert "[DE]" not in reply
        assert len(seen_audio_replacements) == 1
        assert "EXACT same language they spoke, ignoring English tool outputs" in seen_audio_replacements[0]
    finally:
        await app.state.runtime.stop()


def test_about_endpoint_update_semver_and_global_config_sync(tmp_path: Path) -> None:
    """Tests GET /ui/about (Option D acronym + repo URL + diagnostics), semver helper, and v5.2.0 defaults."""
    from jarvis_win import __version__
    from jarvis_win.main import is_newer_version

    assert __version__ == "6.11.0"
    assert is_newer_version("6.12.0", "6.11.0") is True
    assert is_newer_version("7.0.0", "6.11.0") is True
    assert is_newer_version("6.11.0", "6.11.0") is False
    assert is_newer_version("6.8.3", "6.11.0") is False

    store = SettingsStore(tmp_path / "about_settings.json")
    assert store.current.hotkey_enabled is False
    assert store.current.show_overlay_captions is False
    assert store.current.live_clipboard_auto_sync is False
    assert store.current.thinking_level == "MINIMAL"
    assert store.current.auto_escalate_strong_model is True
    assert store.current.strong_model == "gemini-4-neon"
    assert store.current.live_voice_mode_enabled is True
    assert store.current.live_voice_model == "gemini-4-live"

    # Encrypted mesh_global_config includes thinking/escalation & Live Voice keys
    gcfg = store.current.global_config_dict()
    assert gcfg["thinking_level"] == "MINIMAL"
    assert gcfg["auto_escalate_strong_model"] is True
    assert gcfg["strong_model"] == "gemini-4-neon"
    assert gcfg["live_voice_mode_enabled"] is True
    assert gcfg["live_voice_model"] == "gemini-4-live"

    db = JarvisDatabase(tmp_path / "about.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    with TestClient(app) as client:
        r = client.get("/ui/about")
        assert r.status_code == 200
        body = r.json()
        assert body["name"] == "J.A.R.V.I.S."
        assert body["acronym"] == "Just A Really Versatile Intelligent System"
        assert body["version"] == "6.11.0"
        assert body["build"] == 57
        assert body["repo_url"] == "https://github.com/LasseHartmann/J.A.R.V.I.S."
        assert body["releases_url"] == "https://github.com/LasseHartmann/J.A.R.V.I.S./releases"
        assert body["platform"] == "windows"
        assert body["thinking_level"] == "MINIMAL"
        assert body["auto_escalate_strong_model"] is True
        assert body["strong_model"] == "gemini-4-neon"
        assert body["live_voice_mode_enabled"] is True
        assert body["live_voice_model"] == "gemini-4-live"
        assert body["tools_count"] >= 54
        assert body["mesh_devices_count"] >= 1
        assert body["voice_engine"]
        assert isinstance(body["desktop_interactive"], bool)


def test_gemini_live_protocol_builders_parser_and_dsp(tmp_path: Path) -> None:
    """Verifies BidiGenerateContent setup schema, <=22 curated tools, no [DE]/[EN] leakage, chunk/tool builders, and server parser."""
    import base64
    from jarvis_win.agent.persona import build_system_prompt
    from jarvis_win.audio.gemini_live import GeminiLiveClient, select_live_tools

    store = SettingsStore(tmp_path / "live_proto_settings.json")
    db = JarvisDatabase(tmp_path / "live_proto.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    all_specs = app.state.runtime.registry.specs()

    # 1) for_live_audio=True omits [DE]/[EN] prefix instructions cleanly
    live_sys_prompt = build_system_prompt(store.current, "CPU 10%", "Not connected.", [], [], for_live_audio=True)
    assert "[DE]" not in live_sys_prompt and "[EN]" not in live_sys_prompt

    # Even if a standard prompt containing [DE]/[EN] is passed, build_setup_payload sanitizes it defensively
    rest_sys_prompt = build_system_prompt(store.current, "CPU 10%", "Not connected.", [], [], for_live_audio=False)
    assert "[DE]" in rest_sys_prompt
    setup_msg = GeminiLiveClient.build_setup_payload(
        model="gemini-4-live",
        system_prompt=rest_sys_prompt,
        voice_name="CHARON",
        tools=all_specs,
    )
    assert "setup" in setup_msg
    setup = setup_msg["setup"]
    assert setup["model"] == "models/gemini-4-live"
    assert setup["generationConfig"]["responseModalities"] == ["AUDIO"]
    assert setup["generationConfig"]["speechConfig"]["voiceConfig"]["prebuiltVoiceConfig"]["voiceName"] == "Charon"
    sys_txt = setup["systemInstruction"]["parts"][0]["text"]
    assert "[DE]" not in sys_txt and "[EN]" not in sys_txt

    from jarvis_win.audio.gemini_live import MAX_LIVE_TOOLS
    from jarvis_win.tools.windows_uia import PcLocateAndClickTool

    decls = setup["tools"][0]["functionDeclarations"]
    decl_names = [d["name"] for d in decls]
    assert len(decls) <= MAX_LIVE_TOOLS
    assert "deep_think_specialist" in decl_names
    for pilot_tool in ("pc_locate_and_click", "pc_type_text", "pc_press_hotkey", "pc_scroll", "pc_read_ui_tree", "pc_click_element"):
        assert pilot_tool in decl_names, f"{pilot_tool} must be curated for Gemini Live screen control"
    assert len(select_live_tools(all_specs)) <= MAX_LIVE_TOOLS

    # Verify box_2d [ymin, xmin, ymax, xmax] bounding-box grounding parser
    parsed_box = PcLocateAndClickTool.parse_visual_location(
        '{"found": true, "monitor_number": 2, "box_2d": [200, 400, 300, 600], "label": "Search bar", "is_sensitive": false}'
    )
    assert parsed_box is not None and parsed_box["x_norm"] == 500.0 and parsed_box["y_norm"] == 250.0

    # 2) Realtime audio chunk builder (uses Gemini 4 Live `realtimeInput.audio` schema)
    pcm_in = (np.sin(np.linspace(0, 6.28, 640)) * 12000).astype(np.int16).tobytes()
    chunk_msg = GeminiLiveClient.build_realtime_audio_chunk(pcm_in, 16_000)
    audio_blob = chunk_msg["realtimeInput"]["audio"]
    assert audio_blob["mimeType"] == "audio/pcm;rate=16000"
    assert base64.b64decode(audio_blob["data"]) == pcm_in

    # 3) Tool response builder preserves exact id and name
    tr_msg = GeminiLiveClient.build_tool_response(
        [{"id": "call_42", "name": "deep_think_specialist", "response": {"result": "Analysis complete."}}]
    )
    fr = tr_msg["toolResponse"]["functionResponses"][0]
    assert fr["id"] == "call_42"
    assert fr["name"] == "deep_think_specialist"
    assert fr["response"] == {"result": "Analysis complete."}

    # 4) Server message parser: setupComplete, inlineData PCM + StarkVoiceDsp, toolCall, interrupted, turnComplete
    assert GeminiLiveClient.parse_server_message({"setupComplete": {}}).setup_complete is True

    out_pcm = (np.sin(np.linspace(0, 12.56, 2400)) * 15000).astype(np.int16)
    ev_audio = GeminiLiveClient.parse_server_message(
        json.dumps(
            {
                "serverContent": {
                    "inputTranscription": {"text": "Wie spät ist es?"},
                    "outputTranscription": {"text": "Es ist 17 Uhr, Sir."},
                    "modelTurn": {
                        "parts": [
                            {
                                "inlineData": {
                                    "mimeType": "audio/pcm;rate=24000",
                                    "data": base64.b64encode(out_pcm.tobytes()).decode("ascii"),
                                }
                            }
                        ]
                    },
                }
            }
        )
    )
    assert ev_audio.input_transcription == "Wie spät ist es?"
    assert ev_audio.output_transcription == "Es ist 17 Uhr, Sir."
    assert len(ev_audio.audio_chunks) == 1
    assert ev_audio.audio_chunks[0].sample_rate_hz == 24_000
    dsp = StarkVoiceDsp(24_000)
    processed = dsp.process_chunk(ev_audio.audio_chunks[0].samples)
    assert processed.shape == out_pcm.shape and processed.dtype == np.int16

    ev_tool = GeminiLiveClient.parse_server_message(
        {
            "toolCall": {
                "functionCalls": [
                    {"id": "fc_9", "name": "deep_think_specialist", "args": {"task": "Inspect deadlock"}}
                ]
            }
        }
    )
    assert len(ev_tool.tool_calls) == 1
    assert ev_tool.tool_calls[0].id == "fc_9"
    assert ev_tool.tool_calls[0].name == "deep_think_specialist"
    assert ev_tool.tool_calls[0].arguments == {"task": "Inspect deadlock"}

    assert GeminiLiveClient.parse_server_message({"serverContent": {"interrupted": True}}).interrupted is True
    assert GeminiLiveClient.parse_server_message({"serverContent": {"turnComplete": True}}).turn_complete is True
    db.close()


@pytest.mark.asyncio
async def test_gemini_live_cascade_tool_loop_fallback_and_mesh_sync(tmp_path: Path) -> None:
    """Tests Live model cascade caching, toolCall->toolResponse loop, zero-repeat Tier 1B fallback, and mesh_global_config sync."""
    import base64
    from jarvis_win.audio.gemini_live import GeminiLiveClient

    # 1) Model cascade: gemini-4-live fails setup -> cascades to gemini-3.8-live -> caches working model & executes toolCall
    attempted_models: list[str] = []
    sent_frames_working: list[dict] = []

    class _FakeWs:
        def __init__(self, fail_setup: bool = False, drop_before_audio: bool = False) -> None:
            self.fail_setup = fail_setup
            self.drop_before_audio = drop_before_audio
            self.recv_q: asyncio.Queue[str] = asyncio.Queue()
            self.closed = False

        async def send(self, raw: str) -> None:
            msg = json.loads(raw)
            if "setup" in msg:
                m = msg["setup"]["model"]
                attempted_models.append(m)
                if self.fail_setup:
                    await self.recv_q.put(json.dumps({"error": {"message": f"{m} not found"}}))
                else:
                    await self.recv_q.put(json.dumps({"setupComplete": {}}))
                return
            sent_frames_working.append(msg)
            if "realtimeInput" in msg and msg["realtimeInput"].get("audioStreamEnd"):
                if self.drop_before_audio:
                    await self.recv_q.put(json.dumps({"error": {"message": "live stream closed unexpectedly"}}))
                else:
                    await self.recv_q.put(
                        json.dumps(
                            {
                                "toolCall": {
                                    "functionCalls": [{"id": "fc_tel_1", "name": "pc_get_telemetry", "args": {}}]
                                }
                            }
                        )
                    )
                    # Mirror real Gemini 4 Live in-flight turnComplete sent right after toolCall
                    await self.recv_q.put(json.dumps({"serverContent": {"turnComplete": True}}))
            elif "toolResponse" in msg:
                pcm_bytes = np.zeros(1200, dtype=np.int16).tobytes()
                await self.recv_q.put(
                    json.dumps(
                        {
                            "serverContent": {
                                "outputTranscription": {"text": "All systems nominal, Sir."},
                                "modelTurn": {
                                    "parts": [
                                        {
                                            "inlineData": {
                                                "mimeType": "audio/pcm;rate=24000",
                                                "data": base64.b64encode(pcm_bytes).decode("ascii"),
                                            }
                                        }
                                    ]
                                },
                            }
                        }
                    )
                )
                await self.recv_q.put(json.dumps({"serverContent": {"turnComplete": True}}))

        async def recv(self) -> str:
            return await self.recv_q.get()

        async def close(self) -> None:
            self.closed = True

    conn_count = 0

    async def _cascade_connector(_url: str, **_kw):
        nonlocal conn_count
        conn_count += 1
        return _FakeWs(fail_setup=(conn_count == 1))

    store = SettingsStore(tmp_path / "live_run_settings.json")
    store.update(
        {
            "gemini_api_key": "fake-live-key",
            "tts_enabled": True,
            "sound_effects_enabled": False,
            "continuous_conversation": False,
        }
    )
    db = JarvisDatabase(tmp_path / "live_run.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    app.state.runtime.live_client._ws_connector = _cascade_connector

    await app.state.runtime.start(enable_hardware=False)
    try:
        # Synthetic 0.3s 16 kHz mic chunks
        fake_mic = [np.full(640, 1200, dtype=np.int16) for _ in range(8)]
        handled, fallback_wav = await app.state.runtime.orchestrator._run_live_voice_loop(
            asyncio.get_running_loop(), mic_chunks_override=fake_mic
        )
        assert handled is True
        assert fallback_wav is None
        assert attempted_models == ["models/gemini-4-live", "models/gemini-3.8-live"]
        assert app.state.runtime.live_client.cached_model == "gemini-3.8-live"
        # Verify toolResponse was sent back with matching id & name
        tool_resps = [f for f in sent_frames_working if "toolResponse" in f]
        assert len(tool_resps) == 1
        fr = tool_resps[0]["toolResponse"]["functionResponses"][0]
        assert fr["id"] == "fc_tel_1" and fr["name"] == "pc_get_telemetry"
        assert "CPU" in fr["response"]["result"]

        # 2) Zero-repeat fallback: Live drops before emitting audio -> returns (False, fallback_wav) with RIFF WAV!
        async def _dropping_connector(_url: str, **_kw):
            return _FakeWs(fail_setup=False, drop_before_audio=True)

        app.state.runtime.live_client._ws_connector = _dropping_connector
        handled2, fallback_wav2 = await app.state.runtime.orchestrator._run_live_voice_loop(
            asyncio.get_running_loop(), mic_chunks_override=fake_mic
        )
        assert handled2 is False
        assert fallback_wav2 is not None and fallback_wav2[:4] == b"RIFF"

        # 3) All Live models unavailable -> cleanly returns (False, None) so Tier 1B takes over
        async def _dead_connector(_url: str, **_kw):
            raise RuntimeError("503 unavailable")

        dead_client = GeminiLiveClient(ws_connector=_dead_connector)
        sess_none = await dead_client.open_session("fake-key", "gemini-4-live", "sys", setup_timeout_sec=1.0)
        assert sess_none is None and "503" in dead_client.last_error

        # 4) Encrypted mesh_global_config syncs live_voice_mode_enabled & live_voice_model cleanly
        store_peer = SettingsStore(tmp_path / "live_peer_settings.json")
        store_peer.update(
            {
                "mesh_id": store.current.mesh_id,
                "mesh_secret": store.current.mesh_secret,
                "live_voice_mode_enabled": True,
                "live_voice_model": "gemini-4-live",
            }
        )
        db_peer = JarvisDatabase(tmp_path / "live_peer.db")
        app_peer = create_app(settings_store=store_peer, db=db_peer, enable_hardware=False)
        await app_peer.state.runtime.start(enable_hardware=False)
        try:
            store.update({"live_voice_mode_enabled": False, "live_voice_model": "gemini-3.8-live"})
            await app.state.runtime.phone_hub.publish_local_global_config(broadcast=False)
            snap = db.export_sync_snapshot()
            assert "gemini-3.8-live" not in snap["global_config"]["ciphertext"]
            counts = await app_peer.state.runtime.phone_hub._apply_remote_sync_payload(snap, emit_ui=False)
            assert counts["global_config"] == 1
            assert store_peer.current.live_voice_mode_enabled is False
            assert store_peer.current.live_voice_model == "gemini-3.8-live"
        finally:
            await app_peer.state.runtime.stop()
    finally:
        await app.state.runtime.stop()


@pytest.mark.asyncio
async def test_cross_device_remote_directive_model_upgrade_value_fallback_and_overlay_hidden(tmp_path: Path) -> None:
    """Verifies v5.2.4 fixes: Flash-Lite -> Hydrogen LOW upgrade for remote directives, payload['value'] fallback, isolated history, show_overlay=False, and Cross-Device Multi-Step Rule."""
    from jarvis_win.agent.gemini_client import LlmMessage, LlmResponse
    from jarvis_win.agent.persona import build_system_prompt

    store = SettingsStore(tmp_path / "remote_dir_settings.json")
    store.update(
        {
            "gemini_api_key": "fake-key",
            "gemini_model": "gemini-3.5-flash-lite",
            "thinking_level": "MINIMAL",
            "sound_effects_enabled": False,
        }
    )
    db = JarvisDatabase(tmp_path / "remote_dir.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    rt = app.state.runtime
    orch = rt.orchestrator

    # 1) Remote directive upgrades Flash-Lite + MINIMAL -> gemini-4-hydrogen + LOW; escalate still picks Neon MEDIUM
    local_client = orch.build_llm_client(escalate=False, remote_directive=False)
    assert local_client.model == "gemini-3.5-flash-lite"
    remote_client = orch.build_llm_client(escalate=False, remote_directive=True)
    assert remote_client.model == "gemini-4-hydrogen"
    assert remote_client.thinking_level == "LOW"
    strong_client = orch.build_llm_client(escalate=True, remote_directive=True)
    assert strong_client.model == "gemini-4-neon"
    assert strong_client.thinking_level == "MEDIUM"

    # 2) Persona includes Cross-Device Multi-Step Delegation Rule when peers exist
    prompt = build_system_prompt(store.current, "CPU 12%", "Android Online", [], [], phone_linked=True)
    assert "Cross-Device Multi-Step Rule" in prompt
    assert "action='run_directive'" in prompt

    # 3) Inbound phone_hub relay_tool accepts payload['value'], runs with show_overlay=False, and does NOT pollute local history
    orch._history.append(LlmMessage(role="user", content="Prior local PC chat"))
    ui_events: list[dict] = []

    async def _cap_ui(ev: dict) -> None:
        ui_events.append(ev)

    orch._emit_ui = _cap_ui

    captured_msgs: list[list[LlmMessage]] = []

    class _StubClient:
        model = "gemini-4-hydrogen"
        thinking_level = "LOW"

        async def complete_streaming(self, _sys, messages, _tools, _on_delta):
            captured_msgs.append(list(messages))
            return LlmResponse(text="[EN] Done opening browser and searching on PC, Sir.", tool_calls=[])

    orch.build_llm_client = lambda escalate=False, require_gemini=False, remote_directive=False: _StubClient()  # type: ignore[assignment]

    sent_ws_msgs: list[dict] = []

    class _FakeWs:
        async def send_text(self, raw: str) -> None:
            sent_ws_msgs.append(json.loads(raw))

    await rt.phone_hub._execute_inbound_phone_relay(
        _FakeWs(),
        request_id="rel_val_1",
        action="run_directive",
        payload={"value": "Open Chrome, search weather in Berlin, and click the first link"},
        reply_to="dev_phone_1",
    )

    assert len(sent_ws_msgs) == 1
    assert sent_ws_msgs[0]["success"] is True
    assert "Done opening browser" in sent_ws_msgs[0]["output"]
    # Isolated turn history: remote directive saw only its own user prompt, not prior local PC chat
    assert len(captured_msgs) == 1 and len(captured_msgs[0]) == 1
    assert "Open Chrome" in captured_msgs[0][0].content
    assert len(orch._history) == 1 and orch._history[0].content == "Prior local PC chat"
    # Overlay was never popped over the desktop while executing the remote directive
    assert all(ev.get("overlayVisible") is not True for ev in ui_events)
    db.close()


def test_v530_universal_remote_tool_rpc_hello_and_curated_live_tools(tmp_path: Path) -> None:
    """Tests v5.3.0 hello tool_names, list_tools, invoke_tool, mesh_remote_tool, mesh_list_remote_tools, Live curation & persona."""
    import threading
    from jarvis_win.agent.persona import build_system_prompt
    from jarvis_win.audio.gemini_live import CURATED_LIVE_TOOL_NAMES, MAX_LIVE_TOOLS, select_live_tools
    from jarvis_win.tools.base import ToolContext

    assert MAX_LIVE_TOOLS == 57
    for tname in ("mesh_remote_tool", "mesh_list_remote_tools", "mesh_remote_session"):
        assert tname in CURATED_LIVE_TOOL_NAMES

    store = SettingsStore(tmp_path / "v53_rpc_settings.json")
    store.update({"device_name": "Studio PC", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v53_rpc.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    with TestClient(app) as client:
        rt = app.state.runtime
        tok = store.current.pc_bridge_token
        live_selected = [sp.name for sp in select_live_tools(rt.registry.specs())]
        assert len(live_selected) <= MAX_LIVE_TOOLS
        for tname in ("mesh_remote_tool", "mesh_list_remote_tools", "mesh_remote_session"):
            assert tname in live_selected

        prompt = build_system_prompt(store.current, "CPU 8%", "Phone Online", [], [], phone_linked=True)
        assert "mesh_remote_tool" in prompt
        assert "mesh_list_remote_tools" in prompt
        assert "mesh_remote_session" in prompt
        assert "CONFIRMATION_REQUIRED" in prompt

        with client.websocket_connect(f"/ws/mesh?token={tok}") as peer_ws:
            hello = json.loads(peer_ws.receive_text())
            assert hello["type"] == "hello"
            assert isinstance(hello.get("tool_names"), list)
            assert "pc_get_telemetry" in hello["tool_names"]
            assert "mesh_remote_tool" in hello["tool_names"]
            assert json.loads(peer_ws.receive_text())["type"] == "sync_delta"

            peer_ws.send_text(
                json.dumps(
                    {
                        "type": "hello",
                        "device_id": "dev_peer_rpc1",
                        "device_name": "Field Phone",
                        "device_type": "phone",
                        "platform": "android",
                        "capabilities": ["whatsapp", "flashlight"],
                        "tool_names": ["set_flashlight", "send_whatsapp"],
                    }
                )
            )
            peer_ws.send_text(json.dumps({"type": "heartbeat", "device_id": "dev_peer_rpc1"}))
            assert json.loads(peer_ws.receive_text())["type"] == "heartbeat_ack"

            # 1) Inbound list_tools with substring filter returns formatted text + structured schema list
            peer_ws.send_text(
                json.dumps(
                    {
                        "type": "relay_tool",
                        "request_id": "rpc_list_1",
                        "from_device_id": "dev_peer_rpc1",
                        "action": "list_tools",
                        "payload": {"filter": "telemetry"},
                    }
                )
            )
            res_list = json.loads(peer_ws.receive_text())
            assert res_list["type"] == "relay_result"
            assert res_list["request_id"] == "rpc_list_1"
            assert res_list["success"] is True
            assert "pc_get_telemetry" in res_list["output"]
            tools_arr = res_list["data"]["tools"]
            assert any(t["name"] == "pc_get_telemetry" and t["risk"] == "SAFE" for t in tools_arr)
            assert all("params" in t and "description" in t for t in tools_arr)

            # 2) Inbound invoke_tool executes directly through ToolRegistry + audit log
            peer_ws.send_text(
                json.dumps(
                    {
                        "type": "relay_tool",
                        "request_id": "rpc_inv_1",
                        "from_device_id": "dev_peer_rpc1",
                        "action": "invoke_tool",
                        "payload": {"tool_name": "pc_get_telemetry", "arguments_json": "{}"},
                    }
                )
            )
            res_inv = json.loads(peer_ws.receive_text())
            assert res_inv["success"] is True
            assert "CPU" in res_inv["output"]
            assert any(log["tool_name"] == "pc_get_telemetry" and log["success"] == 1 for log in db.list_audit_logs(10))

            # 3) Local mesh_list_remote_tools + mesh_remote_tool targeting 'self' (zero network hop)
            ctx_live = ToolContext(
                settings_store=store,
                db=db,
                gemini_factory=rt.orchestrator.build_gemini_client,
                phone_hub=rt.phone_hub,
                notify_ui=rt.broadcast_ui,
                orchestrator=rt.orchestrator,
                is_live_voice=True,
            )
            self_list = asyncio.run_coroutine_threadsafe(
                rt.registry.get("mesh_list_remote_tools").execute({"target_device": "self", "filter": "mesh_remote"}, ctx_live),  # type: ignore[union-attr]
                rt.loop,  # type: ignore[arg-type]
            ).result(timeout=5.0)
            assert self_list.success is True
            assert any(t["name"] == "mesh_remote_tool" for t in self_list.data["tools"])  # type: ignore[index]

            self_inv = asyncio.run_coroutine_threadsafe(
                rt.registry.get("mesh_remote_tool").execute(  # type: ignore[union-attr]
                    {"target_device": "self", "tool_name": "pc_get_telemetry", "arguments_json": "{}"}, ctx_live
                ),
                rt.loop,  # type: ignore[arg-type]
            ).result(timeout=5.0)
            assert self_inv.success is True and "CPU" in self_inv.output

            # 4) Outbound mesh_remote_tool from Live voice relays invoke_tool with live_caller=True to peer
            captured_peer_req: list[dict] = []

            def _peer_responder() -> None:
                req = json.loads(peer_ws.receive_text())
                captured_peer_req.append(req)
                peer_ws.send_text(
                    json.dumps(
                        {
                            "type": "relay_result",
                            "request_id": req["request_id"],
                            "from_device_id": "dev_peer_rpc1",
                            "to_device_id": store.current.device_id,
                            "success": True,
                            "output": "Flashlight turned ON.",
                            "data": {"enabled": True},
                        }
                    )
                )

            t = threading.Thread(target=_peer_responder, daemon=True)
            t.start()
            remote_res = asyncio.run_coroutine_threadsafe(
                rt.registry.get("mesh_remote_tool").execute(  # type: ignore[union-attr]
                    {
                        "target_device": "Field Phone",
                        "tool_name": "set_flashlight",
                        "arguments_json": '{"enabled": true}',
                    },
                    ctx_live,
                ),
                rt.loop,  # type: ignore[arg-type]
            ).result(timeout=5.0)
            t.join(timeout=5.0)
            assert remote_res.success is True
            assert "Flashlight turned ON" in remote_res.output
            assert captured_peer_req[0]["action"] == "invoke_tool"
            assert captured_peer_req[0]["payload"]["tool_name"] == "set_flashlight"
            assert captured_peer_req[0]["payload"]["arguments"] == {"enabled": True}
            assert captured_peer_req[0]["payload"]["live_caller"] is True


@pytest.mark.asyncio
async def test_v530_stateful_per_origin_sessions_and_relay_progress(tmp_path: Path) -> None:
    """Tests per-origin rolling remote session history, reset_session=True, local history isolation, and relay_progress emission."""
    from jarvis_win.agent.gemini_client import LlmMessage, LlmResponse, ToolCall

    store = SettingsStore(tmp_path / "v53_sess_settings.json")
    store.update({"gemini_api_key": "fake-key", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v53_sess.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    rt = app.state.runtime
    orch = rt.orchestrator
    orch._history.append(LlmMessage(role="user", content="Unrelated local desktop turn"))

    seen_histories: list[list[str]] = []
    call_idx = 0

    class _MultiStepStub:
        async def complete_streaming(self, _sys, messages, _tools, _on_delta):
            nonlocal call_idx
            call_idx += 1
            seen_histories.append([f"{m.role}:{m.content}" for m in messages])
            if call_idx == 1:
                # Turn 1 from Phone A invokes a tool so relay_progress emits!
                return LlmResponse(
                    text="",
                    tool_calls=[ToolCall(id="tc_p1", name="pc_get_telemetry", arguments={})],
                )
            return LlmResponse(text=f"[EN] Reply #{call_idx}", tool_calls=[])

    orch.build_llm_client = lambda **_kw: _MultiStepStub()  # type: ignore[assignment]

    ws_frames: list[dict] = []

    class _FakeWs:
        async def send_text(self, raw: str) -> None:
            ws_frames.append(json.loads(raw))

    # Turn 1 from dev_phone_a -> calls pc_get_telemetry -> emits relay_progress BEFORE relay_result!
    await rt.phone_hub._execute_inbound_phone_relay(
        _FakeWs(),
        request_id="req_prog_1",
        action="run_directive",
        payload={"directive": "Check system CPU load"},
        reply_to="dev_phone_a",
    )
    prog_frames = [f for f in ws_frames if f.get("type") == "relay_progress"]
    res_frames = [f for f in ws_frames if f.get("type") == "relay_result"]
    assert len(prog_frames) == 1
    assert prog_frames[0]["request_id"] == "req_prog_1"
    assert prog_frames[0]["step"] == 1 and prog_frames[0]["max_steps"] == 14
    assert prog_frames[0]["tool"] == "pc_get_telemetry"
    assert len(res_frames) == 1 and res_frames[0]["success"] is True

    # Turn 2 from SAME origin (dev_phone_a) inherits rolling session context from Turn 1
    ws_frames.clear()
    await rt.phone_hub._execute_inbound_phone_relay(
        _FakeWs(),
        request_id="req_prog_2",
        action="run_directive",
        payload={"directive": "And how much RAM was that?"},
        reply_to="dev_phone_a",
    )
    turn2_hist = seen_histories[-1]
    assert any("Check system CPU load" in entry for entry in turn2_hist)
    assert any("And how much RAM was that?" in entry for entry in turn2_hist)
    assert all("Unrelated local desktop turn" not in entry for entry in turn2_hist)

    # Turn from DIFFERENT origin (dev_tablet_b) is completely isolated from dev_phone_a
    await rt.phone_hub._execute_inbound_phone_relay(
        _FakeWs(),
        request_id="req_tab_1",
        action="run_directive",
        payload={"directive": "Fresh tablet goal"},
        reply_to="dev_tablet_b",
    )
    tab_hist = seen_histories[-1]
    assert len(tab_hist) == 1 and "Fresh tablet goal" in tab_hist[0]

    # Turn 3 from dev_phone_a with reset_session=True clears its history cleanly
    await rt.phone_hub._execute_inbound_phone_relay(
        _FakeWs(),
        request_id="req_prog_3",
        action="run_directive",
        payload={"directive": "Start over cleanly", "reset_session": True},
        reply_to="dev_phone_a",
    )
    reset_hist = seen_histories[-1]
    assert len(reset_hist) == 1 and "Start over cleanly" in reset_hist[0]

    # Local _history remained completely untouched throughout
    assert len(orch._history) == 1 and orch._history[0].content == "Unrelated local desktop turn"
    db.close()


def test_v530_parked_2phase_confirmations_and_targeted_routing(tmp_path: Path) -> None:
    """Tests deadlock-free 2-phase CONFIRMATION_REQUIRED, targeted confirm_prompt, confirm_action approve/deny, and confirm_reply."""
    from jarvis_win.tools.base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec

    executed_args: list[dict] = []

    class _MockSensitiveTool(JarvisTool):
        spec = ToolSpec(
            name="mock_sensitive_op",
            description="Sensitive test operation.",
            risk_level=RiskLevel.SENSITIVE,
            params=[ToolParam("target", "string", "Target name", required=True)],
        )

        def confirmation_summary(self, args: dict) -> str:
            return f"run sensitive op on {args.get('target', 'unknown')}"

        async def execute(self, args: dict, ctx: ToolContext) -> ToolResult:
            executed_args.append(dict(args))
            return ToolResult.ok(f"Sensitive op succeeded on {args.get('target')}.")

    store = SettingsStore(tmp_path / "v53_cnf_settings.json")
    store.update({"device_name": "Workstation X", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v53_cnf.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    app.state.runtime.registry.register(_MockSensitiveTool())

    with TestClient(app) as client:
        tok = store.current.pc_bridge_token
        with client.websocket_connect(f"/ws/mesh?token={tok}") as ph_ws, client.websocket_connect(
            f"/ws/mesh?token={tok}"
        ) as tb_ws:
            for ws, did, name, dtype in (
                (ph_ws, "dev_ph_cnf", "Caller Phone", "phone"),
                (tb_ws, "dev_tb_cnf", "Bystander Tablet", "tablet"),
            ):
                assert json.loads(ws.receive_text())["type"] == "hello"
                assert json.loads(ws.receive_text())["type"] == "sync_delta"
                ws.send_text(json.dumps({"type": "hello", "device_id": did, "device_name": name, "device_type": dtype}))
                ws.send_text(json.dumps({"type": "heartbeat", "device_id": did}))
                assert json.loads(ws.receive_text())["type"] == "heartbeat_ack"

            # 1) Live caller invokes sensitive tool -> returns CONFIRMATION_REQUIRED + targeted confirm_prompt ONLY to ph_ws
            ph_ws.send_text(
                json.dumps(
                    {
                        "type": "relay_tool",
                        "request_id": "cnf_inv_1",
                        "from_device_id": "dev_ph_cnf",
                        "action": "invoke_tool",
                        "payload": {
                            "tool_name": "mock_sensitive_op",
                            "arguments": {"target": "reactor"},
                            "live_caller": True,
                        },
                    }
                )
            )
            f1 = json.loads(ph_ws.receive_text())
            f2 = json.loads(ph_ws.receive_text())
            by_type = {f1["type"]: f1, f2["type"]: f2}
            assert "confirm_prompt" in by_type and "relay_result" in by_type
            cp = by_type["confirm_prompt"]
            rr = by_type["relay_result"]
            assert cp["to_device_id"] == "dev_ph_cnf"
            assert cp["from_device_name"] == "Workstation X"
            cid1 = cp["confirm_id"]
            assert f"CONFIRMATION_REQUIRED [confirm_id={cid1}]" in rr["output"]
            assert f"value='{cid1}:approve'" in rr["output"]
            assert executed_args == []

            # Bystander tablet did NOT receive the targeted confirm_prompt
            tb_ws.send_text(json.dumps({"type": "heartbeat", "device_id": "dev_tb_cnf"}))
            assert json.loads(tb_ws.receive_text())["type"] == "heartbeat_ack"

            # 2) Approve via confirm_action(value="<cid>:approve") -> executes tool and returns output!
            ph_ws.send_text(
                json.dumps(
                    {
                        "type": "relay_tool",
                        "request_id": "cnf_act_1",
                        "from_device_id": "dev_ph_cnf",
                        "action": "confirm_action",
                        "payload": {"value": f"{cid1}:approve"},
                    }
                )
            )
            app_res = json.loads(ph_ws.receive_text())
            assert app_res["type"] == "relay_result" and app_res["request_id"] == "cnf_act_1"
            assert app_res["success"] is True
            assert "Sensitive op succeeded on reactor" in app_res["output"]
            assert executed_args == [{"target": "reactor"}]

            # 3) Park a second confirmation and DENY via confirm_action(value="<cid>:deny")
            ph_ws.send_text(
                json.dumps(
                    {
                        "type": "relay_tool",
                        "request_id": "cnf_inv_2",
                        "from_device_id": "dev_ph_cnf",
                        "action": "invoke_tool",
                        "payload": {
                            "tool_name": "mock_sensitive_op",
                            "arguments": {"target": "vault"},
                            "live_caller": True,
                        },
                    }
                )
            )
            g1 = json.loads(ph_ws.receive_text())
            g2 = json.loads(ph_ws.receive_text())
            cid2 = (g1 if g1["type"] == "confirm_prompt" else g2)["confirm_id"]

            ph_ws.send_text(
                json.dumps(
                    {
                        "type": "relay_tool",
                        "request_id": "cnf_act_2",
                        "from_device_id": "dev_ph_cnf",
                        "action": "confirm_action",
                        "payload": {"value": f"{cid2}:deny"},
                    }
                )
            )
            deny_res = json.loads(ph_ws.receive_text())
            assert deny_res["request_id"] == "cnf_act_2" and deny_res["success"] is True
            assert "cancelled" in deny_res["output"].lower() or "denied" in deny_res["output"].lower()
            assert executed_args == [{"target": "reactor"}]  # vault was NOT executed!

            # 4) Park a third confirmation and approve via 1-tap UI confirm_reply frame!
            ph_ws.send_text(
                json.dumps(
                    {
                        "type": "relay_tool",
                        "request_id": "cnf_inv_3",
                        "from_device_id": "dev_ph_cnf",
                        "action": "invoke_tool",
                        "payload": {
                            "tool_name": "mock_sensitive_op",
                            "arguments": {"target": "shield"},
                            "live_caller": True,
                        },
                    }
                )
            )
            h1 = json.loads(ph_ws.receive_text())
            h2 = json.loads(ph_ws.receive_text())
            cid3 = (h1 if h1["type"] == "confirm_prompt" else h2)["confirm_id"]
            ph_ws.send_text(json.dumps({"type": "confirm_reply", "confirm_id": cid3, "approved": True}))
            ph_ws.send_text(json.dumps({"type": "heartbeat", "device_id": "dev_ph_cnf"}))
            assert json.loads(ph_ws.receive_text())["type"] == "heartbeat_ack"
            # Wait briefly for async task completion
            import time as _t

            deadline = _t.monotonic() + 2.0
            while len(executed_args) < 2 and _t.monotonic() < deadline:
                _t.sleep(0.05)
            assert executed_args[-1] == {"target": "shield"}


def test_v530_remote_control_mode_rest_tool_quick_exit_and_relay_progress_ui(tmp_path: Path) -> None:
    """Tests Remote Control Mode (mesh_remote_session, /ui/remote-session, /ui/bootstrap, proxying, quick-exit, and relay_progress UI)."""
    import threading
    from jarvis_win.tools.base import ToolContext

    store = SettingsStore(tmp_path / "v53_rcm_settings.json")
    store.update({"device_name": "Command PC", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v53_rcm.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    with TestClient(app) as client:
        rt = app.state.runtime
        tok = store.current.pc_bridge_token

        # Bootstrap & GET /ui/remote-session start inactive
        boot = client.get("/ui/bootstrap").json()
        assert boot["remote_session"]["active"] is False
        assert client.get("/ui/remote-session").json()["active"] is False

        with client.websocket_connect("/ws/ui") as ui_ws, client.websocket_connect(f"/ws/mesh?token={tok}") as ph_ws:
            init_ev = json.loads(ui_ws.receive_text())
            assert init_ev["type"] == "init" and init_ev["remote_session"]["active"] is False
            assert json.loads(ph_ws.receive_text())["type"] == "hello"
            assert json.loads(ph_ws.receive_text())["type"] == "sync_delta"

            ph_ws.send_text(
                json.dumps(
                    {
                        "type": "hello",
                        "device_id": "dev_rcm_phone",
                        "device_name": "Pocket Phone",
                        "device_type": "phone",
                        "platform": "android",
                    }
                )
            )
            ph_ws.send_text(json.dumps({"type": "heartbeat", "device_id": "dev_rcm_phone"}))
            assert json.loads(ph_ws.receive_text())["type"] == "heartbeat_ack"

            # 1) Start Remote Control Mode via POST /ui/remote-session
            set_res = client.post("/ui/remote-session", json={"target_device": "Pocket Phone"})
            assert set_res.status_code == 200
            body = set_res.json()
            assert body["active"] is True
            assert body["target_device_id"] == "dev_rcm_phone"
            assert body["target_device_name"] == "Pocket Phone"

            saw_rs_ev = False
            for _ in range(10):
                ev = json.loads(ui_ws.receive_text())
                if ev.get("type") == "remote_session" and ev.get("active") is True:
                    saw_rs_ev = True
                    break
            assert saw_rs_ev is True

            # 2) Local directive proxies directly to Pocket Phone AND peer streams relay_progress back to UI!
            def _phone_exec() -> None:
                req = json.loads(ph_ws.receive_text())
                assert req["type"] == "relay_tool" and req["action"] == "run_directive"
                assert req["payload"]["directive"] == "Open calendar"
                ph_ws.send_text(
                    json.dumps(
                        {
                            "type": "relay_progress",
                            "request_id": req["request_id"],
                            "from_device_id": "dev_rcm_phone",
                            "from_device_name": "Pocket Phone",
                            "to_device_id": store.current.device_id,
                            "step": 1,
                            "max_steps": 6,
                            "tool": "open_app",
                            "detail": "Opening Calendar",
                        }
                    )
                )
                ph_ws.send_text(
                    json.dumps(
                        {
                            "type": "relay_result",
                            "request_id": req["request_id"],
                            "from_device_id": "dev_rcm_phone",
                            "to_device_id": store.current.device_id,
                            "success": True,
                            "output": "Calendar opened on Pocket Phone.",
                        }
                    )
                )

            t = threading.Thread(target=_phone_exec, daemon=True)
            t.start()
            dir_res = client.post("/ui/directive", json={"text": "Open calendar", "speak": False})
            t.join(timeout=5.0)
            assert dir_res.status_code == 200
            assert "Calendar opened on Pocket Phone" in dir_res.json()["reply"]

            saw_progress = False
            for _ in range(12):
                ev = json.loads(ui_ws.receive_text())
                if ev.get("type") == "relay_progress":
                    assert ev["from_device_name"] == "Pocket Phone"
                    assert ev["step"] == 1 and ev["max_steps"] == 6 and ev["tool"] == "open_app"
                    saw_progress = True
                    break
            assert saw_progress is True

            # 3) Voice/text quick-exit phrase exits Remote Control Mode locally without touching phone!
            exit_res = client.post("/ui/directive", json={"text": "switch back", "speak": False})
            assert exit_res.status_code == 200
            assert "Back on this PC" in exit_res.json()["reply"]
            assert client.get("/ui/remote-session").json()["active"] is False

            # 4) mesh_remote_session tool start / status / German quick-exit ('fernsteuerung beenden')
            ctx = ToolContext(
                settings_store=store,
                db=db,
                gemini_factory=rt.orchestrator.build_gemini_client,
                phone_hub=rt.phone_hub,
                notify_ui=rt.broadcast_ui,
                orchestrator=rt.orchestrator,
            )
            sess_tool = rt.registry.get("mesh_remote_session")
            assert sess_tool is not None
            r_start = asyncio.run_coroutine_threadsafe(
                sess_tool.execute({"action": "start", "target_device": "dev_rcm_phone"}, ctx),
                rt.loop,  # type: ignore[arg-type]
            ).result(timeout=5.0)
            assert r_start.success is True and r_start.data["active"] is True  # type: ignore[index]

            r_stat = asyncio.run_coroutine_threadsafe(
                sess_tool.execute({"action": "status"}, ctx),
                rt.loop,  # type: ignore[arg-type]
            ).result(timeout=5.0)
            assert r_stat.success is True and "Pocket Phone" in r_stat.output

            exit_de = client.post("/ui/directive", json={"text": "Fernsteuerung beenden", "speak": False})
            assert exit_de.status_code == 200 and "Fernsteuerung" in exit_de.json()["reply"]
            assert client.get("/ui/remote-session").json()["active"] is False


@pytest.mark.asyncio
async def test_v530_screen_capture_uia_fallback_and_desktop_interactive(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Tests PcLocateAndClickTool automatic UIA fallback, locked/non-interactive message, and desktop_interactive in /health & /ui/about."""
    import jarvis_win.tools.windows_uia as uia_mod
    import jarvis_win.tools.windows_vision as vis_mod
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.windows_uia import PcLocateAndClickTool

    store = SettingsStore(tmp_path / "v53_vis_settings.json")
    store.update({"gemini_api_key": "fake-key", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v53_vis.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    # 1) /health, /ui/about, and collect_telemetry report desktop_interactive accurately
    with TestClient(app) as client:
        monkeypatch.setattr(vis_mod, "is_desktop_interactive", lambda: False)
        assert collect_telemetry()["desktop_interactive"] is False
        assert client.get("/health").json()["desktop_interactive"] is False
        assert client.get("/ui/about").json()["desktop_interactive"] is False

        monkeypatch.setattr(vis_mod, "is_desktop_interactive", lambda: True)
        assert collect_telemetry()["desktop_interactive"] is True
        assert client.get("/health").json()["desktop_interactive"] is True
        assert client.get("/ui/about").json()["desktop_interactive"] is True

    # 2) Post-navigation settle wait triggers briefly after mark_app_navigation()
    vis_mod.mark_app_navigation()
    slept = vis_mod.wait_post_navigation_settle(window_sec=0.08, max_wait_sec=0.05)
    assert slept > 0.0

    # 3) PcLocateAndClickTool: capture fails + non-interactive desktop -> clear actionable message
    async def _fast_sleep(_sec: float) -> None:
        return None

    monkeypatch.setattr(uia_mod.asyncio, "sleep", _fast_sleep)
    monkeypatch.setattr(uia_mod, "wait_post_navigation_settle", lambda: 0.0)
    monkeypatch.setattr(uia_mod, "get_foreground_window_title", lambda: "Chrome")
    monkeypatch.setattr(uia_mod, "capture_monitors_jpeg_sync", lambda _m, _w=1600: [])
    monkeypatch.setattr(uia_mod, "is_desktop_interactive", lambda: False)

    db2 = JarvisDatabase(tmp_path / "v53_vis_2.db")
    app2 = create_app(settings_store=store, db=db2, enable_hardware=False)
    ctx = ToolContext(
        settings_store=store,
        db=db2,
        gemini_factory=app2.state.runtime.orchestrator.build_gemini_client,
        phone_hub=app2.state.runtime.phone_hub,
    )
    tool = PcLocateAndClickTool()
    locked_res = await tool.execute({"target": "Search"}, ctx)
    assert locked_res.success is False
    assert "non-interactive session" in locked_res.output
    assert "Start Menu" in locked_res.output

    # 4) PcLocateAndClickTool: capture fails + interactive desktop -> automatic UIA fallback clicks target!
    monkeypatch.setattr(uia_mod, "is_desktop_interactive", lambda: True)
    uia_reads: list[str] = []
    uia_clicks: list[str] = []

    def _fake_read_ui(_max: int = 130, flt: str = "", _win: str = "") -> tuple[bool, str]:
        uia_reads.append(flt)
        return True, '[1] Button: "Play" @(400,300)'

    def _fake_click_el(_idx, text, _dbl: bool = False) -> tuple[bool, str]:
        uia_clicks.append(str(text))
        return True, f'Clicked [Button] "{text}" at (400, 300).'

    monkeypatch.setattr(uia_mod, "read_ui_tree_sync", _fake_read_ui)
    monkeypatch.setattr(uia_mod, "click_element_sync", _fake_click_el)

    fb_res = await tool.execute({"target": "Play"}, ctx)
    assert fb_res.success is True
    assert "UI Automation fallback" in fb_res.output
    assert fb_res.data == {"fallback": "uia"}
    assert uia_reads == ["Play"] and uia_clicks == ["Play"]
    db2.close()


@pytest.mark.asyncio
async def test_v530_relay_progress_resets_idle_timeout_and_live_directive_parks_confirm(tmp_path: Path) -> None:
    """Tests that inbound relay_progress resets idle timeout on long multi-step directives and live_caller run_directive parks sensitive tools."""
    from jarvis_win.agent.gemini_client import LlmResponse, ToolCall

    store = SettingsStore(tmp_path / "v53_prog_to_settings.json")
    store.update({"gemini_api_key": "fake-key", "device_name": "Alpha PC", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v53_prog_to.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    rt = app.state.runtime
    hub = rt.phone_hub

    # 1) Inbound relay_progress keeps a pending run_directive alive past idle_timeout_sec!
    sent_to_peer: list[dict] = []

    class _FakePeerWs:
        async def send_text(self, raw: str) -> None:
            sent_to_peer.append(json.loads(raw))

    fake_ws = _FakePeerWs()
    hub._companions[fake_ws] = {
        "device_id": "dev_slow_peer",
        "device_name": "Slow Peer",
        "device_type": "phone",
        "platform": "android",
        "capabilities": [],
        "last_seen_ms": 0,
    }

    async def _simulate_progress_then_done() -> None:
        while not sent_to_peer:
            await asyncio.sleep(0.02)
        rid = sent_to_peer[0]["request_id"]
        for step in (1, 2, 3):
            await asyncio.sleep(0.18)
            await hub._dispatch_phone_message(
                fake_ws,
                {
                    "type": "relay_progress",
                    "request_id": rid,
                    "from_device_id": "dev_slow_peer",
                    "from_device_name": "Slow Peer",
                    "to_device_id": store.current.device_id,
                    "step": step,
                    "max_steps": 3,
                    "tool": f"step_tool_{step}",
                    "detail": f"Working step {step}",
                },
            )
        await asyncio.sleep(0.10)
        await hub._dispatch_phone_message(
            fake_ws,
            {
                "type": "relay_result",
                "request_id": rid,
                "from_device_id": "dev_slow_peer",
                "to_device_id": store.current.device_id,
                "success": True,
                "output": "Finished after 3 progress heartbeats!",
            },
        )

    sim_task = asyncio.create_task(_simulate_progress_then_done())
    ok, out, _data = await hub.relay_to_device(
        "dev_slow_peer",
        "run_directive",
        {"directive": "Long multi-step flow"},
        idle_timeout_sec=0.38,
        hard_cap_sec=3.0,
    )
    await sim_task
    assert ok is True
    assert "Finished after 3 progress heartbeats" in out

    # 2) run_directive with live_caller=True hitting sensitive pc_run_powershell parks cleanly without blocking
    class _SensitiveDirectiveStub:
        async def complete_streaming(self, _sys, _msgs, _tools, _on_delta):
            return LlmResponse(
                text="",
                tool_calls=[ToolCall(id="tc_ps_1", name="pc_run_powershell", arguments={"command": "Get-Date"})],
            )

    rt.orchestrator.build_llm_client = lambda **_kw: _SensitiveDirectiveStub()  # type: ignore[assignment]
    reply = await rt._handle_remote_directive(
        "Run Get-Date in PowerShell",
        origin_device_id="dev_slow_peer",
        request_id="req_live_ps",
        live_caller=True,
    )
    assert "CONFIRMATION_REQUIRED [confirm_id=" in reply
    assert "action='confirm_action'" in reply
    db.close()


def test_v531_bilingual_closing_phrase_classifier() -> None:
    """Tests pure EN + DE closing-phrase classifier: positive wrap-ups & negative multi-clause follow-ups."""
    from jarvis_win.agent.persona import is_conversation_ending_phrase

    # Positive EN standalone closing / gratitude / dismissal phrases
    for phrase in (
        "that's it",
        "thats it",
        "That is it!",
        "that's all",
        "thats all",
        "that is all",
        "thank you",
        "Thanks!",
        "thank you very much",
        "thanks a lot",
        "many thanks",
        "I'm good",
        "im good",
        "all good",
        "all set",
        "All set, Jarvis.",
        "I'm done",
        "im done",
        "we're done",
        "nothing else",
        "no thanks",
        "no thank you",
        "never mind",
        "nevermind",
        "you can stop",
        "dismiss",
        "standby",
        "go to standby",
        "goodbye",
        "bye",
        "bye bye",
        "see you",
        "good night",
        "goodnight",
        "cheers",
        "Hey Jarvis, thank you!",
        "Okay, that's all, Jarvis",
        "Alright, thanks, I'm good",
        "No, that's all",
    ):
        assert is_conversation_ending_phrase(phrase) is True, f"Expected True for EN closing {phrase!r}"

    # Positive DE standalone closing / gratitude / dismissal phrases
    for phrase in (
        "danke",
        "Danke sehr!",
        "vielen dank",
        "dankeschön",
        "dankeschoen",
        "das war's",
        "das wars",
        "das ist alles",
        "das reicht",
        "reicht",
        "reicht schon",
        "fertig",
        "ich bin fertig",
        "alles klar",
        "alles gut",
        "passt",
        "passt schon",
        "nichts weiter",
        "sonst nichts",
        "nein danke",
        "schon gut",
        "egal",
        "vergiss es",
        "tschüss",
        "tschuess",
        "tschau",
        "ciao",
        "auf wiedersehen",
        "bis dann",
        "bis später",
        "bis spaeter",
        "gute nacht",
        "Alles klar, danke",
        "Alles klar, danke Jarvis!",
        "Ok, das war's, danke!",
        "Hey Jarvis, tschüss",
    ):
        assert is_conversation_ending_phrase(phrase) is True, f"Expected True for DE closing {phrase!r}"

    # Negative cases: empty, questions, >7 words, bare wrappers, and multi-clause follow-up requests
    for phrase in (
        "",
        "   ",
        "Is that all?",
        "Alles klar?",
        "Fertig?",
        "okay",
        "ok",
        "alright",
        "jarvis",
        "hey jarvis",
        "Thanks Jarvis, also open Spotify",
        "Danke, öffne noch Chrome",
        "Thank you and play some music",
        "Danke und mach das Licht aus",
        "Okay, now set a timer for 5 minutes",
        "Thanks, please open VS Code",
        "Thanks, search YouTube for jazz",
        "Danke, stelle einen Wecker",
        "Danke, sende eine Nachricht",
        "Thanks, send an email",
        "Thanks, turn off the desk lamp",
        "Danke, schalte die Musik ein",
        "Alles klar, spiele Spotify",
        "Danke, suche nach dem Wetter",
        "Thanks, tell me the weather in Berlin",
        "thank you so very much for all of your help today jarvis",
    ):
        assert is_conversation_ending_phrase(phrase) is False, f"Expected False for non-closing {phrase!r}"


@pytest.mark.asyncio
async def test_v531_end_conversation_tool_live_and_rest_graceful_exit(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Tests end_conversation tool registration, Gemini Live curation, and clean follow-up loop exit in Live & Tier 1B."""
    from jarvis_win.agent.gemini_client import LlmResponse, ToolCall
    from jarvis_win.agent.persona import build_system_prompt
    from jarvis_win.audio.gemini_live import CURATED_LIVE_TOOL_NAMES, LiveToolCallItem, LiveTurnResult, select_live_tools
    from jarvis_win.tools.base import RiskLevel, ToolContext
    import jarvis_win.agent.orchestrator as orch_mod

    store = SettingsStore(tmp_path / "v531_end_settings.json")
    store.update(
        {
            "gemini_api_key": "fake-key",
            "tts_enabled": False,
            "sound_effects_enabled": False,
            "continuous_conversation": True,
        }
    )
    db = JarvisDatabase(tmp_path / "v531_end.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    rt = app.state.runtime
    orch = rt.orchestrator

    # 1) Tool registration, SAFE + zero-confirm in STRICT, curated in Gemini Live, and persona rule
    end_tool = rt.registry.get("end_conversation")
    assert end_tool is not None
    assert end_tool.spec.risk_level == RiskLevel.SAFE
    assert end_tool.requires_confirmation({}, "STRICT") == (False, "")
    assert "end_conversation" in CURATED_LIVE_TOOL_NAMES
    curated_names = [sp.name for sp in select_live_tools(rt.registry.specs())]
    assert "end_conversation" in curated_names

    sys_prompt = build_system_prompt(store.current, "CPU 5%", "Not connected.", [], [], for_live_audio=True)
    assert "end_conversation" in sys_prompt
    assert "[DE]" not in sys_prompt and "[EN]" not in sys_prompt

    # Direct execute marks orchestrator
    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=orch.build_gemini_client,
        phone_hub=rt.phone_hub,
        orchestrator=orch,
    )
    orch._end_conversation_requested = False
    res = await end_tool.execute({"farewell_reason": "user_done"}, ctx)
    assert res.success is True
    assert orch._end_conversation_requested is True

    # 2) Live follow-up loop exits cleanly when end_conversation tool is invoked on follow-up turn (never opens Turn 3!)
    cues_played: list[StarkCue] = []
    monkeypatch.setattr(rt.sound_fx, "play", lambda cue: cues_played.append(cue))

    live_turns_called = 0

    class _FakeLiveSessionToolExit:
        model = "gemini-4-live"

        def cancel(self) -> None:
            pass

        async def close(self) -> None:
            pass

        async def run_turn(self, on_tool_call, **_kw) -> LiveTurnResult:
            nonlocal live_turns_called
            live_turns_called += 1
            if live_turns_called == 1:
                return LiveTurnResult(
                    ok=True,
                    emitted_audio=True,
                    user_transcript="What is my CPU usage?",
                    assistant_transcript="CPU load is 12 percent, Sir.",
                    model_used="gemini-4-live",
                )
            # Follow-up turn invokes end_conversation tool!
            out = await on_tool_call(LiveToolCallItem(id="fc_end_1", name="end_conversation", arguments={"farewell_reason": "gratitude"}))
            assert "marked to end cleanly" in out
            return LiveTurnResult(
                ok=True,
                emitted_audio=True,
                user_transcript="Thank you, Jarvis.",
                assistant_transcript="Very good, Sir.",
                model_used="gemini-4-live",
            )

    async def _open_tool_exit(**_kw):
        return _FakeLiveSessionToolExit()

    monkeypatch.setattr(orch._live_client, "open_session", _open_tool_exit)
    await rt.start(enable_hardware=False)
    try:
        handled, fb = await orch._run_live_voice_loop(asyncio.get_running_loop())
        assert handled is True and fb is None
        assert live_turns_called == 2  # Initial + 1 follow-up; did NOT open a 3rd follow-up mic!
        assert StarkCue.DONE in cues_played

        # 3) Live initial turn exits immediately on bilingual closing phrase transcript without opening follow-up mic!
        cues_played.clear()
        init_turns_called = 0

        class _FakeLiveSessionPhraseExit:
            model = "gemini-4-live"

            def cancel(self) -> None:
                pass

            async def close(self) -> None:
                pass

            async def run_turn(self, **_kw) -> LiveTurnResult:
                nonlocal init_turns_called
                init_turns_called += 1
                return LiveTurnResult(
                    ok=True,
                    emitted_audio=True,
                    user_transcript="Alles klar, danke Jarvis!",
                    assistant_transcript="Sehr gerne, Sir.",
                    model_used="gemini-4-live",
                )

        async def _open_phrase_exit(**_kw):
            return _FakeLiveSessionPhraseExit()

        monkeypatch.setattr(orch._live_client, "open_session", _open_phrase_exit)
        handled2, fb2 = await orch._run_live_voice_loop(asyncio.get_running_loop())
        assert handled2 is True and fb2 is None
        assert init_turns_called == 1
        assert StarkCue.DONE in cues_played

        # 4) Tier 1B REST voice loop exits cleanly without reopening follow-up mic when end_conversation tool runs
        store.update({"live_voice_mode_enabled": False})
        cues_played.clear()
        capture_calls = 0

        def _fake_capture(*_a, **_kw) -> bytes:
            nonlocal capture_calls
            capture_calls += 1
            return b"RIFFxxxxWAVEfmt "

        monkeypatch.setattr(orch_mod, "capture_utterance_wav", _fake_capture)

        step_n = 0

        class _RestEndClient:
            async def complete_streaming(self, _sys, _msgs, _tools, _on_delta=None):
                nonlocal step_n
                step_n += 1
                if step_n == 1:
                    return LlmResponse(
                        text="",
                        tool_calls=[ToolCall(id="tc_end", name="end_conversation", arguments={"farewell_reason": "done"})],
                    )
                return LlmResponse(text="[EN] Standing by, Sir.", tool_calls=[])

        monkeypatch.setattr(orch, "build_llm_client", lambda **_kw: _RestEndClient())
        await orch._run_voice_session("test")
        assert capture_calls == 1  # Never reopened follow-up capture!
        assert StarkCue.DONE in cues_played

        # 5) _execute_turn marks _end_conversation_requested on text closing phrase
        class _SimpleReplyClient:
            async def complete_streaming(self, _sys, _msgs, _tools, _on_delta=None):
                return LlmResponse(text="[EN] Anytime, Sir.", tool_calls=[])

        monkeypatch.setattr(orch, "build_llm_client", lambda **_kw: _SimpleReplyClient())
        await orch._execute_turn(user_text="Thanks, I'm good!", audio_wav=None, speak=False)
        assert orch._end_conversation_requested is True
    finally:
        await rt.stop()


@pytest.mark.asyncio
async def test_v531_independent_bilingual_voices_routing_and_mesh_sync(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Tests voice_profile_en/de defaults, legacy migration, resolvers, Smart Live vs Tier 1B routing, /ui/about, and mesh sync."""
    from jarvis_win.agent.gemini_client import LlmResponse
    from jarvis_win.audio.gemini_live import LiveTurnResult
    import jarvis_win.agent.orchestrator as orch_mod

    # 1) Legacy settings.json migration (only voice_profile present -> populates voice_profile_en & voice_profile_de)
    legacy_path = tmp_path / "legacy_voice_settings.json"
    legacy_path.write_text(
        json.dumps({"voice_profile": "FENRIR", "language_mode": "BILINGUAL_EN_DE"}),
        encoding="utf-8",
    )
    store_legacy = SettingsStore(legacy_path)
    assert store_legacy.current.voice_profile == "FENRIR"
    assert store_legacy.current.voice_profile_en == "FENRIR"
    assert store_legacy.current.voice_profile_de == "FENRIR"
    assert store_legacy.current.has_distinct_bilingual_voices() is False

    # Updating legacy voice_profile alone updates both EN & DE
    store_legacy.update({"voice_profile": "ORUS"})
    assert store_legacy.current.voice_profile_en == "ORUS"
    assert store_legacy.current.voice_profile_de == "ORUS"

    # Setting independent EN & DE voices
    store_legacy.update({"voice_profile_en": "CHARON", "voice_profile_de": "FENRIR"})
    assert store_legacy.current.voice_profile == "CHARON"
    assert store_legacy.current.resolve_voice_for_language("en") == "CHARON"
    assert store_legacy.current.resolve_voice_for_language("de") == "FENRIR"
    assert store_legacy.current.resolve_voice_for_language("de-DE") == "FENRIR"
    assert store_legacy.current.has_distinct_bilingual_voices() is True

    # Single-language modes never trigger distinct bilingual voice bypass
    store_legacy.update({"language_mode": "GERMAN_ONLY"})
    assert store_legacy.current.has_distinct_bilingual_voices() is False
    assert store_legacy.current.resolve_voice_for_language(None) == "FENRIR"
    store_legacy.update({"language_mode": "ENGLISH_ONLY"})
    assert store_legacy.current.has_distinct_bilingual_voices() is False
    assert store_legacy.current.resolve_voice_for_language(None) == "CHARON"
    store_legacy.update({"language_mode": "BILINGUAL_EN_DE"})

    # 2) /ui/about reports distinct EN/DE Neural voice engine clearly
    store = SettingsStore(tmp_path / "v531_voice_settings.json")
    store.update(
        {
            "gemini_api_key": "fake-key",
            "live_voice_mode_enabled": True,
            "voice_profile_en": "CHARON",
            "voice_profile_de": "FENRIR",
            "language_mode": "BILINGUAL_EN_DE",
            "tts_enabled": True,
            "sound_effects_enabled": False,
            "continuous_conversation": False,
        }
    )
    db = JarvisDatabase(tmp_path / "v531_voice.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    with TestClient(app) as client:
        about_distinct = client.get("/ui/about").json()
        assert "EN: Charon / DE: Fenrir" in about_distinct["voice_engine"]
        assert "Gemini 3.8 Neural" in about_distinct["voice_engine"]

        # When EN & DE match, /ui/about shows Gemini Live again
        client.patch("/ui/settings", json={"voice_profile_de": "CHARON"})
        about_live = client.get("/ui/about").json()
        assert "Gemini Live" in about_live["voice_engine"]

        # QR bootstrap round-trip includes voice_profile_en & voice_profile_de
        client.patch("/ui/settings", json={"voice_profile_en": "ORUS", "voice_profile_de": "ENCELADUS"})
        client.get("/ui/pairing-qr")
        ek = app.state.runtime.phone_hub._pairing.ephemeral_key_bytes
        iv, ct = encrypt_bootstrap_bundle(ek, {"device_name": "Peer Phone", "sync_snapshot": {"memories": []}})
        boot = client.post(
            "/pair/bootstrap",
            headers={"Authorization": f"Bearer {store.current.pc_bridge_token}"},
            json={"iv": iv, "ciphertext": ct},
        ).json()
        pc_plain = decrypt_bootstrap_bundle(ek, boot["pc_bootstrap"]["iv"], boot["pc_bootstrap"]["ciphertext"])
        assert pc_plain["voice_profile_en"] == "ORUS"
        assert pc_plain["voice_profile_de"] == "ENCELADUS"

    # 3) Smart Gemini 4 Live vs Tier 1B routing + language-specific TTS voices
    store2 = SettingsStore(tmp_path / "v531_route_settings.json")
    store2.update(
        {
            "gemini_api_key": "fake-key",
            "live_voice_mode_enabled": True,
            "voice_profile_en": "CHARON",
            "voice_profile_de": "FENRIR",
            "language_mode": "BILINGUAL_EN_DE",
            "tts_enabled": True,
            "sound_effects_enabled": False,
            "continuous_conversation": False,
        }
    )
    db2 = JarvisDatabase(tmp_path / "v531_route.db")
    app2 = create_app(settings_store=store2, db=db2, enable_hardware=False)
    rt2 = app2.state.runtime
    orch2 = rt2.orchestrator

    live_opened_voices: list[str] = []

    class _FakeLiveStub:
        model = "gemini-4-live"

        def cancel(self) -> None:
            pass

        async def close(self) -> None:
            pass

        async def run_turn(self, **_kw) -> LiveTurnResult:
            return LiveTurnResult(ok=True, emitted_audio=True, user_transcript="Hi", assistant_transcript="Hello", model_used="gemini-4-live")

    async def _fake_open_session(**kw):
        live_opened_voices.append(str(kw.get("voice_name") or ""))
        return _FakeLiveStub()

    monkeypatch.setattr(orch2._live_client, "open_session", _fake_open_session)
    monkeypatch.setattr(orch_mod, "capture_utterance_wav", lambda *_a, **_kw: b"RIFFxxxxWAVEfmt ")

    tts_calls: list[tuple[str, str]] = []

    class _RecordingSpeechSession:
        def __init__(self, voice_name: str = "Charon", language: str = "en", **_kw) -> None:
            tts_calls.append((voice_name, language))

        def start(self) -> None:
            pass

        def enqueue_nowait(self, _s: str) -> None:
            pass

        async def enqueue(self, _s: str) -> None:
            pass

        async def finish(self) -> None:
            pass

        def stop(self) -> None:
            pass

    monkeypatch.setattr(orch_mod, "SpeechStreamSession", _RecordingSpeechSession)

    replies_seq = iter(["[DE] Alles erledigt, Sir.", "[EN] All systems nominal, Sir."])

    class _BilingualStubClient:
        async def complete_streaming(self, _sys, _msgs, _tools, on_delta=None):
            txt = next(replies_seq)
            if on_delta:
                on_delta(txt)
            return LlmResponse(text=txt, tool_calls=[])

    monkeypatch.setattr(orch2, "build_llm_client", lambda **_kw: _BilingualStubClient())

    await rt2.start(enable_hardware=False)
    try:
        # Distinct EN/DE voices -> skips Gemini Live and speaks DE with FENRIR, EN with CHARON!
        await orch2._run_voice_session("test_de")
        await orch2._run_voice_session("test_en")
        assert live_opened_voices == []
        assert ("FENRIR", "de") in tts_calls
        assert ("CHARON", "en") in tts_calls

        # Switch to GERMAN_ONLY -> uses Gemini Live with German voice (FENRIR)!
        store2.update({"language_mode": "GERMAN_ONLY"})
        await orch2._run_voice_session("test_live_de")
        assert live_opened_voices == ["FENRIR"]

        # 4) Encrypted mesh_global_config sync round-trip preserves voice_profile_en & voice_profile_de
        store_peer = SettingsStore(tmp_path / "v531_peer_settings.json")
        store_peer.update({"mesh_id": store2.current.mesh_id, "mesh_secret": store2.current.mesh_secret})
        db_peer = JarvisDatabase(tmp_path / "v531_peer.db")
        app_peer = create_app(settings_store=store_peer, db=db_peer, enable_hardware=False)
        await app_peer.state.runtime.start(enable_hardware=False)
        try:
            store2.update(
                {
                    "language_mode": "BILINGUAL_EN_DE",
                    "voice_profile_en": "ALNILAM",
                    "voice_profile_de": "ENCELADUS",
                }
            )
            await rt2.phone_hub.publish_local_global_config(broadcast=False)
            snap = db2.export_sync_snapshot()
            assert "ALNILAM" not in snap["global_config"]["ciphertext"]
            assert "ENCELADUS" not in snap["global_config"]["ciphertext"]
            counts = await app_peer.state.runtime.phone_hub._apply_remote_sync_payload(snap, emit_ui=False)
            assert counts["global_config"] == 1
            assert store_peer.current.voice_profile_en == "ALNILAM"
            assert store_peer.current.voice_profile_de == "ENCELADUS"
            assert store_peer.current.has_distinct_bilingual_voices() is True
        finally:
            await app_peer.state.runtime.stop()
    finally:
        await rt2.stop()


def test_v532_british_rp_and_hochdeutsch_language_code_locks(tmp_path: Path) -> None:
    """Verifies speechConfig.languageCode (en-GB / de-DE) locking on Gemini 3/4 Live & TTS while omitting on 2.5 fallbacks."""
    from jarvis_win.agent.persona import build_system_prompt
    from jarvis_win.audio.gemini_live import GeminiLiveClient
    from jarvis_win.audio.tts_dsp import GeminiTtsClient

    # 1) Gemini Live: gemini-4-live and gemini-3.8-live include languageCode; gemini-2.5-* omits it (avoids WS 1007)
    live_en = GeminiLiveClient.build_setup_payload(
        model="gemini-4-live", system_prompt="Hi", voice_name="ALNILAM", language_code="en-GB"
    )["setup"]["generationConfig"]["speechConfig"]
    assert live_en["languageCode"] == "en-GB"
    assert live_en["voiceConfig"]["prebuiltVoiceConfig"]["voiceName"] == "Alnilam"

    live_de = GeminiLiveClient.build_setup_payload(
        model="gemini-3.8-live", system_prompt="Hallo", voice_name="PUCK", language_code="de-DE"
    )["setup"]["generationConfig"]["speechConfig"]
    assert live_de["languageCode"] == "de-DE"
    assert live_de["voiceConfig"]["prebuiltVoiceConfig"]["voiceName"] == "Puck"

    live_25 = GeminiLiveClient.build_setup_payload(
        model="gemini-2.5-flash-native-audio-preview-12-2025",
        system_prompt="Hi",
        voice_name="CHARON",
        language_code="en-GB",
    )["setup"]["generationConfig"]["speechConfig"]
    assert "languageCode" not in live_25
    assert live_25["voiceConfig"]["prebuiltVoiceConfig"]["voiceName"] == "Charon"

    # 2) Gemini TTS: gemini-3.8 / 3.1 / 4 include languageCode (en-GB / de-DE) + RP/Hochdeutsch style; 2.5 omits languageCode
    tts_en = GeminiTtsClient.build_payload("gemini-3.8-flash-lite-tts", "All systems nominal, Sir.", "Charon", "en")
    assert tts_en["generationConfig"]["speechConfig"]["languageCode"] == "en-GB"
    en_style = tts_en["contents"][0]["parts"][0]["speechMetadata"]["style"]
    assert "British" in en_style and "Received Pronunciation" in en_style

    tts_de = GeminiTtsClient.build_payload("gemini-3.8-flash-tts", "Alle Systeme online, Sir.", "Puck", "de")
    assert tts_de["generationConfig"]["speechConfig"]["languageCode"] == "de-DE"
    de_style = tts_de["contents"][0]["parts"][0]["speechMetadata"]["style"]
    assert "Hochdeutsch" in de_style

    tts_31 = GeminiTtsClient.build_payload("gemini-3.1-flash-tts-preview", "Right away, Sir.", "Alnilam", "en")
    assert tts_31["generationConfig"]["speechConfig"]["languageCode"] == "en-GB"

    tts_25 = GeminiTtsClient.build_payload("gemini-2.5-flash-preview-tts", "Right away, Sir.", "Charon", "en")
    assert "languageCode" not in tts_25["generationConfig"]["speechConfig"]

    # 3) Persona prompt includes explicit British RP & anti-American/Texas guard across English & Bilingual modes
    store = SettingsStore(tmp_path / "v532_accent_settings.json")
    store.update({"language_mode": "ENGLISH_ONLY"})
    en_prompt = build_system_prompt(store.current, "CPU 10%", "Not connected.", [], [], for_live_audio=True)
    assert "Received Pronunciation" in en_prompt and "British" in en_prompt

    store.update({"language_mode": "BILINGUAL_EN_DE"})
    bi_prompt = build_system_prompt(store.current, "CPU 10%", "Not connected.", [], [], for_live_audio=True)
    assert "Received Pronunciation" in bi_prompt and "Hochdeutsch" in bi_prompt


@pytest.mark.asyncio
async def test_v540_visual_overlay_lifecycle_ttl_rest_and_ws(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Verifies VisualOverlayManager stacking, dismiss, TTL expiry, REST /ui/visuals & /ws/ui broadcast,
    and Gemini Live tool curation for preset-free visual overlays."""
    from jarvis_win.agent.persona import build_system_prompt
    from jarvis_win.audio.gemini_live import CURATED_LIVE_TOOL_NAMES, MAX_LIVE_TOOLS, select_live_tools
    from jarvis_win.tools import visual_overlay as vo_mod
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.visual_overlay import (
        VALID_BRUSHES,
        VALID_OVERLAY_KINDS,
        VisualOverlayManager,
        visual_overlay_tools,
    )

    assert VALID_OVERLAY_KINDS == ("draw", "project")
    assert VALID_BRUSHES == ("marker", "highlighter", "pen", "neon", "pencil", "airbrush", "calligraphy", "eraser")

    events: list[dict] = []

    async def _capture_emit(payload: dict) -> None:
        events.append(payload)

    manager = VisualOverlayManager(emit_ui=_capture_emit)
    draw_tool, _textbox_tool, project_tool, dismiss_tool = visual_overlay_tools(manager)

    store = SettingsStore(tmp_path / "v540_vis_settings.json")
    store.update({"gemini_api_key": "fake-vision-key", "gemini_model": "gemini-3.8-flash-lite"})
    db = JarvisDatabase(tmp_path / "v540_vis.db")
    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=lambda m=None, t=None: None,
        phone_hub=None,
        notify_ui=_capture_emit,
    )
    monkeypatch.setattr(vo_mod, "resolve_monitor_index_sync", lambda m: 2 if str(m) == "2" else 0)

    try:
        # Stack multiple cards & drawings, dismiss by ID, then clear all
        r1 = await project_tool.execute(
            {
                "title": "System Metrics",
                "html": "<div>CPU 12%</div>",
                "mode": "card",
                "monitor": "2",
                "duration_sec": 0,
            },
            ctx,
        )
        assert r1.success is True and r1.data is not None
        assert r1.data["overlay"]["kind"] == "project"
        assert r1.data["overlay"]["mode"] == "card"
        assert r1.data["overlay"]["monitor_index"] == 2

        r2 = await draw_tool.execute(
            {
                "title": "Quick Note",
                "shapes_json": json.dumps([{"type": "circle", "x": 400, "y": 300, "radius": 50}]),
                "duration_sec": 0,
            },
            ctx,
        )
        assert r2.success is True
        assert len(manager.active_items()) == 2

        first_id = manager.active_items()[0]["id"]
        d1 = await dismiss_tool.execute({"overlay_id": first_id}, ctx)
        assert d1.success is True and d1.data == {"removed": 1, "remaining": 1}
        assert all(it["id"] != first_id for it in manager.active_items())

        d_all = await dismiss_tool.execute({}, ctx)
        assert d_all.success is True and d_all.data == {"removed": 1, "remaining": 0}
        assert manager.active_items() == []

        # Auto-dismiss TTL expiry automatically prunes & broadcasts empty list
        events.clear()
        res_ttl = await project_tool.execute(
            {
                "title": "Ephemeral",
                "html": "<p>Auto fades quickly</p>",
                "mode": "card",
                "duration_sec": 0.08,
            },
            ctx,
        )
        assert res_ttl.success is True
        assert len(manager.active_items()) == 1
        assert events[-1]["type"] == "visual_overlay" and len(events[-1]["items"]) == 1

        await asyncio.sleep(0.18)
        assert manager.active_items() == []
        assert events[-1]["type"] == "visual_overlay" and events[-1]["items"] == []
    finally:
        manager.stop()
        db.close()

    # FastAPI integration: /ui/visuals, /ui/visuals/dismiss, /ws/ui init + visual_overlay + dismiss_visual
    store_api = SettingsStore(tmp_path / "v540_api_settings.json")
    store_api.update({"tts_enabled": False, "sound_effects_enabled": False})
    db_api = JarvisDatabase(tmp_path / "v540_api.db")
    app = create_app(settings_store=store_api, db=db_api, enable_hardware=False)

    assert MAX_LIVE_TOOLS == 57
    assert "project_on_screen" in CURATED_LIVE_TOOL_NAMES
    assert "draw_on_screen" in CURATED_LIVE_TOOL_NAMES
    assert "dismiss_visual_overlay" in CURATED_LIVE_TOOL_NAMES
    assert "show_visual_overlay" not in CURATED_LIVE_TOOL_NAMES

    with TestClient(app) as client:
        rt = app.state.runtime
        live_selected = [sp.name for sp in select_live_tools(rt.registry.specs())]
        assert len(live_selected) <= MAX_LIVE_TOOLS
        assert "project_on_screen" in live_selected
        assert "draw_on_screen" in live_selected
        assert "dismiss_visual_overlay" in live_selected
        assert "show_visual_overlay" not in live_selected

        prompt = build_system_prompt(store_api.current, "CPU 10%", "Not connected.", [], [])
        assert "project_on_screen" in prompt
        assert "draw_on_screen" in prompt
        assert "dismiss_visual_overlay" in prompt

        assert store_api.current.hotkey_enabled is False
        assert store_api.current.show_overlay_captions is False
        assert store_api.current.live_clipboard_auto_sync is False

        r0 = client.get("/ui/visuals")
        assert r0.status_code == 200 and r0.json()["items"] == []

        with client.websocket_connect("/ws/ui") as ui_ws:
            init_msg = json.loads(ui_ws.receive_text())
            assert init_msg["type"] == "init"
            assert init_msg["visual_overlays"] == []

            assert rt.registry.get("project_on_screen") is not None
            assert rt.registry.get("show_visual_overlay") is None
            fut = asyncio.run_coroutine_threadsafe(
                rt.visual_manager.show(
                    {
                        "kind": "project",
                        "mode": "card",
                        "title": "System Metrics",
                        "html": "<div>CPU 14%</div>",
                        "duration_sec": 0,
                    },
                    replace=True,
                ),
                rt.loop,
            )
            created = fut.result(timeout=3.0)
            ov_id = created["id"]

            ev_show = json.loads(ui_ws.receive_text())
            assert ev_show["type"] == "visual_overlay"
            assert len(ev_show["items"]) == 1
            assert ev_show["items"][0]["id"] == ov_id

            r1 = client.get("/ui/visuals")
            assert r1.status_code == 200 and len(r1.json()["items"]) == 1

            with client.websocket_connect("/ws/ui") as ui_ws2:
                init2 = json.loads(ui_ws2.receive_text())
                assert init2["type"] == "init"
                assert len(init2["visual_overlays"]) == 1
                assert init2["visual_overlays"][0]["id"] == ov_id

            ui_ws.send_text(json.dumps({"type": "dismiss_visual", "overlay_id": ov_id}))
            ev_dismiss = json.loads(ui_ws.receive_text())
            assert ev_dismiss["type"] == "visual_overlay"
            assert ev_dismiss["items"] == []

            fut2 = asyncio.run_coroutine_threadsafe(
                rt.visual_manager.show(
                    {
                        "kind": "project",
                        "mode": "fullscreen",
                        "title": "Water Cycle",
                        "html": "<svg viewBox='0 0 1000 1000'></svg>",
                        "duration_sec": 0,
                    },
                    replace=True,
                ),
                rt.loop,
            )
            ov2_id = fut2.result(timeout=3.0)["id"]
            ev_show2 = json.loads(ui_ws.receive_text())
            assert ev_show2["type"] == "visual_overlay" and len(ev_show2["items"]) == 1

            r_dis = client.post("/ui/visuals/dismiss", json={"overlay_id": ov2_id})
            assert r_dis.status_code == 200
            assert r_dis.json()["removed"] == 1 and r_dis.json()["items"] == []
            ev_dis2 = json.loads(ui_ws.receive_text())
            assert ev_dis2["type"] == "visual_overlay" and ev_dis2["items"] == []


@pytest.mark.asyncio
async def test_v550_custom_self_made_visuals_and_draw_on_screen(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Verifies direct HTML/SVG custom cards, all 7 draw_on_screen vector primitives,
    coordinate clamping, layering vs replace, one-shot multi-target Vision grounding, and Privacy Shield."""
    from jarvis_win.tools import visual_overlay as vo_mod
    from jarvis_win.tools.base import RiskLevel, ToolContext
    from jarvis_win.tools.visual_overlay import (
        MAX_CUSTOM_HTML_BYTES,
        DrawOnScreenTool,
        ProjectOnScreenTool,
        VisualOverlayManager,
        parse_draw_shapes,
        visual_overlay_tools,
    )

    events: list[dict] = []

    async def _capture_emit(payload: dict) -> None:
        events.append(payload)

    manager = VisualOverlayManager(emit_ui=_capture_emit)
    tools = visual_overlay_tools(manager)
    assert len(tools) == 4
    draw_tool, _textbox_tool, project_tool, dismiss_tool = tools
    assert isinstance(draw_tool, DrawOnScreenTool)
    assert isinstance(project_tool, ProjectOnScreenTool)
    assert draw_tool.spec.name == "draw_on_screen"
    assert draw_tool.spec.risk_level == RiskLevel.SAFE
    assert project_tool.spec.name == "project_on_screen"
    assert project_tool.spec.risk_level == RiskLevel.SAFE

    store = SettingsStore(tmp_path / "v550_vis_settings.json")
    store.update({"gemini_api_key": "fake-vision-key", "gemini_model": "gemini-3.8-flash-lite"})
    db = JarvisDatabase(tmp_path / "v550_vis.db")

    vision_calls: list[tuple[str | None, str | None, str]] = []

    class _FakeMultiTargetVision:
        def __init__(self, model_name: str | None = None, thinking: str | None = None) -> None:
            self.model_name = model_name
            self.thinking = thinking

        async def analyze_images(self, images, prompt, system_instruction=""):
            vision_calls.append((self.model_name, self.thinking, prompt))
            return json.dumps(
                {
                    "monitor_number": 2,
                    "targets": {
                        "Run button": {"found": True, "box_2d": [100, 200, 160, 280]},
                        "Terminal panel": {"found": True, "box_2d": [700, 600, 900, 920]},
                        "Search input": {"found": True, "box_2d": [40, 300, 80, 520]},
                    },
                }
            )

    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=lambda m=None, t=None: _FakeMultiTargetVision(m, t),
        phone_hub=None,
        notify_ui=_capture_emit,
    )

    monkeypatch.setattr(vo_mod, "get_foreground_window_title", lambda: "Visual Studio Code")
    monkeypatch.setattr(
        vo_mod,
        "capture_monitors_jpeg_sync",
        lambda monitor="all", max_width=1600: [
            ("Monitor 1 (Left, Primary, 1920x1080)", b"\xff\xd8fake1"),
            ("Monitor 2 (Right, Secondary, 2560x1440)", b"\xff\xd8fake2"),
        ],
    )
    monkeypatch.setattr(vo_mod, "resolve_monitor_index_sync", lambda m: 2 if str(m) == "2" else 0)

    try:
        # 1) project_on_screen(mode="card", html=..., card_width=..., card_height=...)
        res_html = await project_tool.execute(
            {
                "mode": "card",
                "title": "Architecture Comparison",
                "subtitle": "Interactive benchmark",
                "html": '<div class="chart"><canvas id="c"></canvas><button onclick="1">Toggle</button></div>',
                "card_width": 640,
                "card_height": 420,
                "accent_color": "cyan",
                "duration_sec": 0,
            },
            ctx,
        )
        assert res_html.success is True and res_html.data is not None
        ov_html = res_html.data["overlay"]
        assert ov_html["kind"] == "project" and ov_html["mode"] == "card"
        assert '<canvas id="c">' in ov_html["html"]
        assert ov_html["card_width"] == 640
        assert ov_html["card_height"] == 420
        assert ov_html["interactive"] is True

        # Clamping bounds (260..960, 140..760) & 96 KB size cap + unsafe iframe stripping
        huge_html = "<div>" + ("A" * (MAX_CUSTOM_HTML_BYTES + 2000)) + "</div><iframe src='http://evil'></iframe>"
        res_clamped = await project_tool.execute(
            {
                "mode": "card",
                "title": "Clamped",
                "html": huge_html,
                "card_width": 9999,
                "card_height": 50,
                "duration_sec": 0,
            },
            ctx,
        )
        assert res_clamped.success is True and res_clamped.data is not None
        ov_clamp = res_clamped.data["overlay"]
        assert ov_clamp["card_width"] == 960
        assert ov_clamp["card_height"] == 140
        assert len(ov_clamp["html"].encode("utf-8")) <= MAX_CUSTOM_HTML_BYTES
        assert "<iframe" not in ov_clamp["html"].lower()

        # 2) project_on_screen(svg=...) shorthand wraps cleanly into html
        res_svg = await project_tool.execute(
            {
                "title": "Sin Wave Plot",
                "svg": '<svg viewBox="0 0 200 100"><path d="M 0 50 Q 50 0 100 50 T 200 50" stroke="var(--accent)" fill="none"/></svg>',
                "duration_sec": 0,
            },
            ctx,
        )
        assert res_svg.success is True and res_svg.data is not None
        ov_svg = res_svg.data["overlay"]
        assert ov_svg["kind"] == "project" and ov_svg["mode"] == "card"
        assert "jarvis-svg-wrap" in ov_svg["html"]
        assert "<svg viewBox=" in ov_svg["html"]
        assert ov_svg["card_width"] == 480
        assert ov_svg["card_height"] == 400
        assert ov_svg["interactive"] is True

        # 3) draw_on_screen with all 7 vector primitives + coordinate clamping + fenced wrapper parsing
        all_7_shapes = {
            "shapes": [
                {
                    "type": "freehand",
                    "points": [[-50, 100], [200, 120], [450, 1050]],
                    "color": "#38BDF8",
                    "stroke_width": 5,
                    "smooth": True,
                    "closed": False,
                    "label": "Sketch",
                },
                {
                    "type": "line",
                    "from": [100, 200],
                    "to": [900, 200],
                    "color": "amber",
                    "dashed": True,
                    "label": "Baseline",
                },
                {
                    "type": "arrow",
                    "from": [120, 300],
                    "to": [680, 420],
                    "curve": 0.35,
                    "color": "emerald",
                    "label": "Flow",
                },
                {
                    "type": "rect",
                    "x": 150,
                    "y": 500,
                    "width": 240,
                    "height": 120,
                    "corner_radius": 14,
                    "color": "cyan",
                    "fill": True,
                    "label": "Region",
                },
                {
                    "type": "circle",
                    "x": 750,
                    "y": 600,
                    "radius": 65,
                    "color": "red",
                    "label": "Focus",
                },
                {
                    "type": "text",
                    "x": 500,
                    "y": 80,
                    "text": "Architecture Overview",
                    "size": 22,
                    "badge": True,
                    "color": "white",
                },
                {
                    "type": "svg_path",
                    "d": "M 300 780 Q 450 700 600 780",
                    "color": "theme",
                    "stroke_width": 3,
                    "label": "Arc",
                },
            ]
        }
        fenced_payload = "```json\n" + json.dumps(all_7_shapes) + "\n```"
        parsed_preview = parse_draw_shapes(fenced_payload)
        assert [s["type"] for s in parsed_preview] == [
            "freehand",
            "line",
            "arrow",
            "rect",
            "circle",
            "text",
            "svg_path",
        ]
        assert parsed_preview[0]["points"][0] == [0.0, 100.0]
        assert parsed_preview[0]["points"][2] == [450.0, 1000.0]
        assert [s["delay_ms"] for s in parsed_preview] == [0, 110, 220, 330, 440, 550, 660]

        res_d1 = await draw_tool.execute(
            {
                "shapes_json": fenced_payload,
                "title": "System Sketch",
                "accent_color": "amber",
                "duration_sec": 0,
                "replace": True,
            },
            ctx,
        )
        assert res_d1.success is True and res_d1.data is not None
        assert res_d1.data["shape_count"] == 7
        assert res_d1.data["grounded_via_vision"] is False
        assert len(vision_calls) == 0
        assert len(manager.active_items()) == 1
        assert manager.active_items()[0]["kind"] == "draw"

        # Layer a second stroke with default replace=False
        res_d2 = await draw_tool.execute(
            {
                "shapes_json": json.dumps([{"type": "circle", "x": 500, "y": 500, "radius": 40, "color": "cyan"}]),
                "title": "Layer 2",
                "duration_sec": 0,
            },
            ctx,
        )
        assert res_d2.success is True
        assert len(manager.active_items()) == 2

        # 4) Vision multi-target grounding: ONE Vision call grounds from_target -> to_target arrow + target rect!
        grounded_shapes_json = json.dumps(
            [
                {
                    "type": "arrow",
                    "from_target": "Run button",
                    "to_target": "Terminal panel",
                    "curve": 0.2,
                    "color": "emerald",
                    "label": "Output flow",
                },
                {
                    "type": "rect",
                    "target": "Search input",
                    "color": "cyan",
                    "label": "Query box",
                },
            ]
        )
        res_vis_draw = await draw_tool.execute(
            {
                "shapes_json": grounded_shapes_json,
                "title": "Grounded Flow",
                "replace": True,
                "duration_sec": 0,
            },
            ctx,
        )
        assert res_vis_draw.success is True and res_vis_draw.data is not None
        assert res_vis_draw.data["grounded_via_vision"] is True
        assert len(vision_calls) == 1
        assert vision_calls[0][0] == "gemini-4-hydrogen" and vision_calls[0][1] == "LOW"
        ov_gd = res_vis_draw.data["overlay"]
        assert ov_gd["monitor_index"] == 2
        arrow_sh, rect_sh = ov_gd["shapes"]
        assert arrow_sh["from"] == [240.0, 130.0]
        assert arrow_sh["to"] == [760.0, 800.0]
        assert rect_sh["x"] == 300.0 and rect_sh["y"] == 40.0
        assert rect_sh["width"] == 220.0 and rect_sh["height"] == 40.0
        assert rect_sh["box_2d"] == [40.0, 300.0, 80.0, 520.0]

        # Privacy Shield blocks Vision target grounding on password managers
        monkeypatch.setattr(vo_mod, "get_foreground_window_title", lambda: "Bitwarden Password Manager")
        res_priv = await draw_tool.execute({"shapes_json": grounded_shapes_json}, ctx)
        assert res_priv.success is False
        assert "Privacy Shield" in res_priv.output
        assert len(vision_calls) == 1

        await dismiss_tool.execute({}, ctx)
        assert manager.active_items() == []
    finally:
        manager.stop()
        db.close()


@pytest.mark.asyncio
async def test_v560_marker_scene_projection_and_auto_model_router(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Comprehensive v5.6.0 test verifying:
    1) Zero presets remain (show_visual_overlay removed; draw_on_screen, project_on_screen, dismiss_visual_overlay curated).
    2) Automatic multi-tier model router across FAST (gemini-4-hydrogen), DEEP (gemini-4-neon),
       and FRONTIER (gemini-4-carbon), and NEVER selecting deprecated gemini-4-argon.
    3) draw_on_screen brushes (marker/highlighter/pen/neon), yellow/pink colors, staggered delay_ms,
       and Vision-guided prompt auto-routing (Hydrogen for quick marks, Neon for complex sketches, Carbon for frontier).
    4) project_on_screen mode='fullscreen' scene-aware projection (mocked sea & clouds screenshot -> animated
       water-cycle SVG/HTML broadcast over /ws/ui) AND mode='card' bespoke custom visual.
    5) deep_think_specialist auto-switching between gemini-4-neon and gemini-4-carbon."""
    from jarvis_win.agent.gemini_client import LlmResponse
    from jarvis_win.agent.model_router import ModelTier, route_model_for_task
    from jarvis_win.agent.persona import build_system_prompt
    from jarvis_win.audio.gemini_live import CURATED_LIVE_TOOL_NAMES, MAX_LIVE_TOOLS, select_live_tools
    from jarvis_win.tools import ecosystem as eco_mod
    from jarvis_win.tools import visual_overlay as vo_mod
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.ecosystem import DeepThinkSpecialistTool
    from jarvis_win.tools.visual_overlay import (
        VALID_BRUSHES,
        VALID_OVERLAY_KINDS,
        VisualOverlayManager,
        parse_draw_shapes,
        visual_overlay_tools,
    )

    # 1) Zero presets remain
    assert not hasattr(vo_mod, "ShowVisualOverlayTool")
    assert not hasattr(vo_mod, "VALID_VISUAL_PRESETS")
    assert VALID_OVERLAY_KINDS == ("draw", "project")
    assert VALID_BRUSHES == ("marker", "highlighter", "pen", "neon", "pencil", "airbrush", "calligraphy", "eraser")

    # 2) Multi-tier model router verification (FAST / DEEP / FRONTIER & NEVER gemini-4-argon!)
    store = SettingsStore(tmp_path / "v560_settings.json")
    store.update(
        {
            "gemini_api_key": "fake-v560-key",
            "gemini_model": "gemini-4-hydrogen",
            "thinking_level": "MINIMAL",
            "auto_escalate_strong_model": True,
            "strong_model": "gemini-4-neon",
            "tts_enabled": False,
            "sound_effects_enabled": False,
        }
    )

    # Chat tier checks
    r_fast = route_model_for_task("Open Spotify", store.current, task_kind="chat")
    assert r_fast.tier == ModelTier.FAST == "fast"
    assert r_fast.model == "gemini-4-hydrogen"
    assert r_fast.thinking_level == "LOW"

    r_deep_en = route_model_for_task("Explain how TCP congestion control works", store.current, task_kind="chat")
    assert r_deep_en.tier == "deep" and r_deep_en.model == "gemini-4-neon" and r_deep_en.thinking_level == "MEDIUM"

    r_deep_de = route_model_for_task("Erkläre mir den Wasserkreislauf visuell", store.current, task_kind="chat")
    assert r_deep_de.tier == "deep" and r_deep_de.model == "gemini-4-neon" and r_deep_de.thinking_level == "MEDIUM"

    r_deep_long = route_model_for_task("x" * 205, store.current, task_kind="chat")
    assert r_deep_long.tier == "deep" and r_deep_long.model == "gemini-4-neon"

    r_frontier_proof = route_model_for_task(
        "Prove the spectral theorem for compact self-adjoint operators",
        store.current,
        task_kind="chat",
    )
    assert r_frontier_proof.tier == ModelTier.FRONTIER == "frontier"
    assert r_frontier_proof.model == "gemini-4-carbon"
    assert r_frontier_proof.thinking_level == "MEDIUM"

    r_frontier_de = route_model_for_task(
        "Beweise den Satz von Pythagoras und nutze carbon",
        store.current,
        task_kind="chat",
    )
    assert r_frontier_de.tier == "frontier" and r_frontier_de.model == "gemini-4-carbon"

    # auto_escalate_strong_model=False respected for chat(auto)
    store.update({"auto_escalate_strong_model": False})
    r_disabled = route_model_for_task("Prove the Navier-Stokes uniqueness theorem", store.current, task_kind="chat")
    assert r_disabled.tier == "fast" and r_disabled.model == "gemini-4-hydrogen"
    store.update({"auto_escalate_strong_model": True})

    # NEVER auto-route to deprecated gemini-4-argon (even if present in legacy settings!)
    store.update({"gemini_model": "gemini-4-argon", "strong_model": "gemini-4-argon"})
    for kind in ("chat", "draw", "project", "deep_think"):
        for prompt_txt in ("Hi", "Circle the button", "Explain the water cycle", "Prove Fermat's little theorem"):
            dec = route_model_for_task(prompt_txt, store.current, task_kind=kind)
            assert "argon" not in dec.model.lower(), f"Routed to deprecated argon for {kind}/{prompt_txt}"
    # Flash-lite upgrades to gemini-4-hydrogen LOW for Vision draw/project FAST tier
    store.update({"gemini_model": "gemini-3.5-flash-lite", "strong_model": "gemini-4-neon"})
    r_draw_quick = route_model_for_task("Circle the save button", store.current, task_kind="draw")
    assert r_draw_quick.tier == "fast" and r_draw_quick.model == "gemini-4-hydrogen" and r_draw_quick.thinking_level == "LOW"

    r_draw_complex = route_model_for_task(
        "Sketch the water cycle with rising evaporation arrows from the sea, swirls in the clouds, rain over land, and runoff",
        store.current,
        task_kind="draw",
    )
    assert r_draw_complex.tier == "deep" and r_draw_complex.model == "gemini-4-neon" and r_draw_complex.thinking_level == "MEDIUM"

    r_proj_default = route_model_for_task("Create a clean interactive OAuth2 flowchart", store.current, task_kind="project")
    assert r_proj_default.tier == "deep" and r_proj_default.model == "gemini-4-neon" and r_proj_default.thinking_level == "MEDIUM"

    r_proj_simple = route_model_for_task("Simple label", store.current, task_kind="project", requested_complexity="simple")
    assert r_proj_simple.tier == "fast" and r_proj_simple.model == "gemini-4-hydrogen" and r_proj_simple.thinking_level == "LOW"

    r_proj_frontier = route_model_for_task(
        "Project quantum Schrödinger eigenfunction wave interference patterns",
        store.current,
        task_kind="project",
    )
    assert r_proj_frontier.tier == "frontier" and r_proj_frontier.model == "gemini-4-carbon" and r_proj_frontier.thinking_level == "MEDIUM"

    # 3) Brush styles, defaults, colors (yellow/pink), and staggered delay_ms
    brush_shapes = parse_draw_shapes(
        [
            {"type": "line", "brush": "highlighter", "from": [100, 200], "to": [600, 200], "color": "yellow"},
            {"type": "freehand", "brush": "marker", "points": [[100, 300], [300, 320]], "color": "pink"},
            {"type": "arrow", "brush": "pen", "from": [120, 400], "to": [480, 400], "delay_ms": 500},
            {"type": "circle", "brush": "neon", "x": 500, "y": 500, "radius": 60, "color": "cyan"},
        ]
    )
    assert [s["brush"] for s in brush_shapes] == ["highlighter", "marker", "pen", "neon"]
    assert [s["stroke_width"] for s in brush_shapes] == [26.0, 7.0, 3.0, 5.0]
    assert brush_shapes[0]["color"] == "yellow" and brush_shapes[1]["color"] == "pink"
    assert [s["delay_ms"] for s in brush_shapes] == [0, 110, 500, 330]

    # 4) End-to-end Vision-guided draw_on_screen & project_on_screen (sea & clouds water cycle)
    events: list[dict] = []

    async def _capture_emit(payload: dict) -> None:
        events.append(payload)

    manager = VisualOverlayManager(emit_ui=_capture_emit)
    draw_tool, _textbox_tool, project_tool, dismiss_tool = visual_overlay_tools(manager)
    db = JarvisDatabase(tmp_path / "v560.db")

    artist_calls: list[tuple[str | None, str | None, int, str]] = []

    class _FakeArtistVisionClient:
        def __init__(self, model_name: str | None = None, thinking: str | None = None) -> None:
            self.model_name = model_name
            self.thinking = thinking

        async def analyze_images(self, images, prompt, system_instruction="", max_output_tokens=900):
            artist_calls.append((self.model_name, self.thinking, len(images), prompt))
            if "Screen Marker Drawing Request" in prompt:
                return json.dumps(
                    {
                        "monitor_number": 1,
                        "title": "Water Cycle Sketch" if "water cycle" in prompt.lower() else "Quick Mark",
                        "shapes": [
                            {
                                "type": "arrow",
                                "brush": "marker",
                                "from": [240, 760],
                                "to": [280, 260],
                                "curve": 0.18,
                                "color": "cyan",
                                "label": "Evaporation",
                            },
                            {
                                "type": "line",
                                "brush": "highlighter",
                                "from": [180, 780],
                                "to": [620, 780],
                                "color": "yellow",
                            },
                        ],
                    }
                )
            if "Full-Screen Transparent Holographic Projection" in prompt:
                return json.dumps(
                    {
                        "monitor_number": 1,
                        "title": "Water Cycle Projection",
                        "html": (
                            "<style>@keyframes rise{from{stroke-dashoffset:40}to{stroke-dashoffset:0}}"
                            ".evap{stroke-dasharray:10 6;animation:rise 1.8s linear infinite}</style>"
                            '<svg viewBox="0 0 1000 1000" preserveAspectRatio="none" '
                            'style="position:fixed;inset:0;width:100vw;height:100vh;background:transparent;">'
                            '<path class="evap" d="M 260 760 Q 250 520 310 260" stroke="#38BDF8" stroke-width="5" fill="none"/>'
                            "</svg>"
                        ),
                    }
                )
            return json.dumps(
                {
                    "title": "OAuth2 Flowchart",
                    "html": '<div class="oauth-card"><h3>OAuth2 PKCE</h3><svg viewBox="0 0 300 120"><rect width="80" height="40"/></svg></div>',
                }
            )

    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=lambda m=None, t=None: _FakeArtistVisionClient(m, t),
        phone_hub=None,
        notify_ui=_capture_emit,
    )
    monkeypatch.setattr(vo_mod, "get_foreground_window_title", lambda: "Photos - ocean_clouds.jpg")
    monkeypatch.setattr(
        vo_mod,
        "capture_monitors_jpeg_sync",
        lambda monitor="all", max_width=1600: [("Monitor 1 (Primary, 1920x1080)", b"\xff\xd8sea_and_clouds_jpeg")],
    )
    monkeypatch.setattr(vo_mod, "resolve_monitor_index_sync", lambda m: 1)

    try:
        # 4a) Quick mark via draw_on_screen(prompt=...) -> routes to gemini-4-hydrogen (LOW)
        res_quick = await draw_tool.execute(
            {"prompt": "Circle the sun icon", "brush": "marker", "duration_sec": 0},
            ctx,
        )
        assert res_quick.success is True and res_quick.data is not None
        assert res_quick.data["model_used"] == "gemini-4-hydrogen"
        assert res_quick.data["grounded_via_vision"] is True
        assert artist_calls[-1][0] == "gemini-4-hydrogen" and artist_calls[-1][1] == "LOW" and artist_calls[-1][2] == 1

        # 4b) Complex sketch via draw_on_screen(prompt=...) -> routes to gemini-4-neon (LOW thinking for fast crisp JSON)
        res_sketch = await draw_tool.execute(
            {
                "prompt": "Sketch the water cycle with rising evaporation arrows from the sea, swirls in the clouds, rain over land, and runoff",
                "brush": "marker",
                "duration_sec": 0,
                "replace": True,
            },
            ctx,
        )
        assert res_sketch.success is True and res_sketch.data is not None
        assert res_sketch.data["model_used"] == "gemini-4-neon"
        assert "gemini-4-neon" in res_sketch.output
        assert artist_calls[-1][0] == "gemini-4-neon" and artist_calls[-1][1] == "LOW"

        # 4c) Scene-aware fullscreen projection onto sea & clouds photo -> auto-detects mode='fullscreen' + inspect_screen=True + gemini-4-neon!
        events.clear()
        res_scene = await project_tool.execute(
            {
                "prompt": "Project the water cycle onto the photo of the sea and clouds on screen: animated rising evaporation arrows, condensation swirls, precipitation, and runoff",
                "accent_color": "cyan",
                "duration_sec": 0,
            },
            ctx,
        )
        assert res_scene.success is True and res_scene.data is not None
        ov_scene = res_scene.data["overlay"]
        assert ov_scene["kind"] == "project"
        assert ov_scene["mode"] == "fullscreen"
        assert ov_scene["interactive"] is False
        assert ov_scene["model_used"] == "gemini-4-neon"
        assert ov_scene["monitor_index"] == 1
        assert "<svg viewBox=" in ov_scene["html"] and "background:transparent" in ov_scene["html"]
        assert artist_calls[-1][0] == "gemini-4-neon" and artist_calls[-1][1] == "MEDIUM" and artist_calls[-1][2] == 1
        assert events[-1]["type"] == "visual_overlay" and events[-1]["items"][0]["mode"] == "fullscreen"

        # 4d) Bespoke floating card via project_on_screen(prompt=..., mode='card') -> zero screen capture, gemini-4-neon
        res_card = await project_tool.execute(
            {
                "prompt": "Create a bespoke interactive flowchart explaining OAuth2",
                "mode": "card",
                "duration_sec": 0,
            },
            ctx,
        )
        assert res_card.success is True and res_card.data is not None
        ov_card = res_card.data["overlay"]
        assert ov_card["kind"] == "project" and ov_card["mode"] == "card"
        assert ov_card["interactive"] is True
        assert ov_card["model_used"] == "gemini-4-neon"
        assert "OAuth2 PKCE" in ov_card["html"]
        assert artist_calls[-1][2] == 0  # inspect_screen=False for card mode

        # 4e) Privacy Shield blocks fullscreen scene projection on password managers
        monkeypatch.setattr(vo_mod, "get_foreground_window_title", lambda: "1Password - Vault")
        res_priv_proj = await project_tool.execute(
            {"prompt": "Project annotations onto the screen", "mode": "fullscreen"},
            ctx,
        )
        assert res_priv_proj.success is False and "Privacy Shield" in res_priv_proj.output

        await dismiss_tool.execute({}, ctx)
        assert manager.active_items() == []
    finally:
        manager.stop()

    # 5) deep_think_specialist auto-switches between gemini-4-neon and gemini-4-carbon
    dt_tool = DeepThinkSpecialistTool()
    dt_invoked_models: list[tuple[str, str]] = []

    class _FakeDeepThinkClient:
        def __init__(self, model: str, thinking_level: str) -> None:
            self.model = model
            self.thinking_level = thinking_level

        async def deep_think(self, task: str, images=None):
            dt_invoked_models.append((self.model, self.thinking_level))
            return f"Solved with {self.model}"

    def _fake_build_strong(ctx_arg, task="", complexity="auto"):
        dec = route_model_for_task(task, ctx_arg.settings_store.current, task_kind="deep_think", requested_complexity=complexity)
        return _FakeDeepThinkClient(dec.model, dec.thinking_level)

    monkeypatch.setattr(dt_tool, "build_strong_client", _fake_build_strong)

    dt_neon = await dt_tool.execute({"task": "Refactor this FastAPI WebSocket hub cleanly"}, ctx)
    assert dt_neon.success is True and dt_neon.data is not None
    assert dt_neon.data["model"] == "gemini-4-neon" and dt_neon.data["thinking_level"] == "MEDIUM"
    assert dt_neon.data["model_tag"] == "[Model: gemini-4-neon]"

    dt_carbon_auto = await dt_tool.execute(
        {"task": "Derive the Navier-Stokes momentum equation and prove energy conservation"},
        ctx,
    )
    assert dt_carbon_auto.success is True and dt_carbon_auto.data is not None
    assert dt_carbon_auto.data["model"] == "gemini-4-carbon" and dt_carbon_auto.data["thinking_level"] == "MEDIUM"
    assert dt_carbon_auto.data["tier"] == "frontier"
    assert dt_carbon_auto.data["model_tag"] == "[Model: gemini-4-carbon]"

    dt_carbon_explicit = await dt_tool.execute(
        {"task": "Review my small helper", "complexity": "frontier"},
        ctx,
    )
    assert dt_carbon_explicit.success is True and dt_carbon_explicit.data is not None
    assert dt_carbon_explicit.data["model"] == "gemini-4-carbon"
    assert dt_invoked_models == [
        ("gemini-4-neon", "MEDIUM"),
        ("gemini-4-carbon", "MEDIUM"),
        ("gemini-4-carbon", "MEDIUM"),
    ]

    # 6) Runtime wiring: Live curation, Persona, Orchestrator multi-tier turn routing
    store.update({"gemini_model": "gemini-4-hydrogen"})
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    with TestClient(app):
        rt = app.state.runtime
        assert rt.registry.get("show_visual_overlay") is None
        assert rt.registry.get("draw_on_screen") is not None
        assert rt.registry.get("project_on_screen") is not None
        assert rt.registry.get("dismiss_visual_overlay") is not None

        live_names = [sp.name for sp in select_live_tools(rt.registry.specs())]
        assert len(live_names) <= MAX_LIVE_TOOLS
        assert "project_on_screen" in live_names
        assert "draw_on_screen" in live_names
        assert "dismiss_visual_overlay" in live_names
        assert "show_visual_overlay" not in live_names

        prompt_txt = build_system_prompt(store.current, "CPU 10%", "Not connected.", [], [])
        assert "project_on_screen" in prompt_txt
        assert "draw_on_screen" in prompt_txt
        assert "gemini-4-carbon" in prompt_txt.lower() or "gemini 4 carbon" in prompt_txt.lower()
        assert "show_visual_overlay" not in prompt_txt

        # Verify orchestrator _execute_turn routes frontier prompts to gemini-4-carbon!
        seen_overrides: list[tuple[str | None, str | None]] = []

        class _FakeReplyClient:
            async def complete_streaming(self, _sys, _msgs, _tools, on_delta=None):
                return LlmResponse(text="Proof complete, Sir.")

        def _capture_build_llm(**kw):
            seen_overrides.append((kw.get("model_override"), kw.get("thinking_level_override")))
            return _FakeReplyClient()

        monkeypatch.setattr(rt.orchestrator, "build_llm_client", _capture_build_llm)
        ans_turn = await rt.orchestrator._execute_turn(
            user_text="Prove Euler's identity using Taylor series derivation",
            audio_wav=None,
            speak=False,
        )
        assert ans_turn == "Proof complete, Sir."
        assert seen_overrides[-1] == ("gemini-4-carbon", "MEDIUM")


@pytest.mark.asyncio
async def test_v561_history_sanitization_token_budgets_truncation_recovery_and_specialist(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Comprehensive v5.6.1 field-hardening tests covering:
    1) _sanitize_gemini_contents() & _trim_history_cleanly() preventing HTTP 400 turn-order errors
       (leading model/functionCall, orphaned functionResponse, unanswered functionCall, consecutive users)
       + step-0 exception cleanup in orchestrator.
    2) _effective_max_output_tokens() raising Gemini 4 thinking-inclusive budgets + MAX_TOKENS 1-shot retries
       in complete_streaming(), analyze_images(), and deep_think() (and raising RuntimeError if deep_think stays empty).
    3) parse_draw_shapes() recovering complete shapes from truncated JSON arrays + expanded _COMPLEX_DRAW_RE routing.
    4) DrawOnScreenTool passing response_mime_type='application/json' & max_output_tokens=8192 (and LOW thinking on neon),
       ProjectOnScreenTool passing max_output_tokens=12288 & response_mime_type='application/json',
       and DeepThinkSpecialistTool returning ok=False on empty specialist output."""
    import httpx
    from jarvis_win.agent.gemini_client import (
        GeminiClient,
        LlmMessage,
        ToolCall,
        _effective_max_output_tokens,
        _sanitize_gemini_contents,
    )
    from jarvis_win.agent.model_router import route_model_for_task
    from jarvis_win.agent.orchestrator import _trim_history_cleanly
    from jarvis_win.agent.persona import build_system_prompt
    from jarvis_win.tools import visual_overlay as vo_mod
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.ecosystem import DeepThinkSpecialistTool
    from jarvis_win.tools.visual_overlay import (
        VisualOverlayManager,
        parse_draw_shapes,
        visual_overlay_tools,
    )

    # --- 1) _sanitize_gemini_contents() & _trim_history_cleanly() ---
    poisoned_contents = [
        {"role": "model", "parts": [{"functionCall": {"name": "stale_tool", "args": {}}}]},
        {"role": "user", "parts": [{"functionResponse": {"name": "stale_tool", "response": {"result": "old"}}}]},
        {"role": "model", "parts": [{"text": "Stale answer"}]},
        {"role": "user", "parts": [{"text": "First real question"}]},
        {"role": "model", "parts": [{"thought": True, "text": "thinking..."}, {"functionCall": {"name": "abandoned", "args": {}}}]},
        {"role": "user", "parts": [{"text": "Follow-up after interrupted tool"}]},
        {"role": "model", "parts": [{"text": "Plain reply"}]},
        {"role": "user", "parts": [{"functionResponse": {"name": "orphan", "response": {"result": "bad"}}}]},
        {"role": "user", "parts": [{"text": "Final user prompt"}]},
    ]
    sanitized = _sanitize_gemini_contents(poisoned_contents)
    assert sanitized[0]["role"] == "user"
    assert "functionResponse" not in sanitized[0]["parts"][0]
    # Unanswered thought+functionCall model turn was dropped, so two consecutive plain user turns merged cleanly
    assert [p.get("text") for p in sanitized[0]["parts"]] == [
        "First real question",
        "Follow-up after interrupted tool",
    ]
    assert sanitized[1] == {"role": "model", "parts": [{"text": "Plain reply"}]}
    # Orphaned functionResponse after plain model reply was dropped; Final user prompt preserved
    assert sanitized[2] == {"role": "user", "parts": [{"text": "Final user prompt"}]}
    assert len(sanitized) == 3

    # Valid functionCall -> functionResponse pair is preserved untouched
    valid_loop = [
        {"role": "user", "parts": [{"text": "Check status"}]},
        {"role": "model", "parts": [{"functionCall": {"name": "pc_get_telemetry", "args": {}}}]},
        {"role": "user", "parts": [{"functionResponse": {"name": "pc_get_telemetry", "response": {"result": "OK"}}}]},
        {"role": "model", "parts": [{"text": "All nominal."}]},
    ]
    assert _sanitize_gemini_contents(valid_loop) == valid_loop

    # Unanswered model turn that ALSO had non-thought text strips only the functionCall
    mixed_dangling = [
        {"role": "user", "parts": [{"text": "Do X"}]},
        {"role": "model", "parts": [{"text": "Working on it"}, {"functionCall": {"name": "x", "args": {}}}]},
        {"role": "user", "parts": [{"text": "Never mind"}]},
    ]
    sanitized_mixed = _sanitize_gemini_contents(mixed_dangling)
    assert sanitized_mixed == [
        {"role": "user", "parts": [{"text": "Do X"}]},
        {"role": "model", "parts": [{"text": "Working on it"}]},
        {"role": "user", "parts": [{"text": "Never mind"}]},
    ]

    # _trim_history_cleanly never slices onto assistant/tool and strips leading non-user even when len <= max_len
    short_dirty = [
        LlmMessage(role="assistant", content="orphan"),
        LlmMessage(role="tool", tool_name="t", content="res"),
        LlmMessage(role="user", content="hello"),
    ]
    trimmed_short = _trim_history_cleanly(short_dirty, max_len=16)
    assert [m.role for m in trimmed_short] == ["user"] and trimmed_short[0].content == "hello"

    long_msgs = [
        LlmMessage(role="user", content="u0"),
        LlmMessage(role="assistant", content="", tool_calls=[ToolCall(id="1", name="a", arguments={})]),
        LlmMessage(role="tool", tool_name="a", content="r1"),
        LlmMessage(role="assistant", content="a1"),
        LlmMessage(role="user", content="u1"),
        LlmMessage(role="assistant", content="", tool_calls=[ToolCall(id="2", name="b", arguments={})]),
        LlmMessage(role="tool", tool_name="b", content="r2"),
        LlmMessage(role="assistant", content="a2"),
        LlmMessage(role="user", content="u2"),
    ]
    trimmed_long = _trim_history_cleanly(long_msgs, max_len=6)
    assert trimmed_long[0].role == "user" and trimmed_long[0].content == "u1"
    assert trimmed_long[-1].content == "u2"

    # Orchestrator step-0 failure removes dangling user_msg from self._history
    store = SettingsStore(tmp_path / "v561_settings.json")
    store.update({"gemini_api_key": "fake-v561-key", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v561.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    with TestClient(app):
        orch = app.state.runtime.orchestrator
        orch._history.clear()

        class _BoomClient:
            async def complete_streaming(self, _sys, _msgs, _tools, on_delta=None):
                raise RuntimeError("Simulated HTTP 400")

        monkeypatch.setattr(orch, "build_llm_client", lambda **_kw: _BoomClient())
        with pytest.raises(RuntimeError, match="Simulated HTTP 400"):
            await orch._execute_turn(user_text="Explain photosynthesis in detail", audio_wav=None, speak=False)
        assert orch._history == []

    # --- 2) _effective_max_output_tokens() & MAX_TOKENS 1-shot retries ---
    assert _effective_max_output_tokens("gemini-4-neon", "MEDIUM", 2048) == 8192
    assert _effective_max_output_tokens("gemini-4-neon", "LOW", 2048) == 8192
    assert _effective_max_output_tokens("gemini-4-carbon", "MEDIUM", 2048) == 8192
    assert _effective_max_output_tokens("gemini-4-carbon", "MEDIUM", 8192) == 12288
    assert _effective_max_output_tokens("gemini-4-hydrogen", "LOW", 2048) == 4096
    assert _effective_max_output_tokens("gemini-3.8-flash-lite", "MINIMAL", 900) == 2048
    assert _effective_max_output_tokens("gemini-3.8-flash-lite", "MINIMAL", 3000) == 3000

    c_neon = GeminiClient("fake-key", model="gemini-4-neon")
    neon_body = c_neon.build_request_body("sys", [LlmMessage(role="user", content="Hi")], [])
    assert neon_body["generationConfig"]["maxOutputTokens"] >= 8192

    # Mock httpx.AsyncClient for analyze_images() MAX_TOKENS retry + responseMimeType & deep_think() retry/RuntimeError
    posted_payloads: list[dict] = []
    mock_responses: list[dict] = []

    class _FakeResp:
        def __init__(self, payload: dict, status_code: int = 200) -> None:
            self._payload = payload
            self.status_code = status_code
            self.text = json.dumps(payload)

        def json(self) -> dict:
            return self._payload

    class _FakeAsyncClient:
        def __init__(self, *args, **kwargs) -> None:
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        async def post(self, url: str, json: dict | None = None, **kwargs):
            posted_payloads.append(copy.deepcopy(json or {}))
            return _FakeResp(mock_responses.pop(0))

        def stream(self, method: str, url: str, json: dict | None = None, **kwargs):
            posted_payloads.append(copy.deepcopy(json or {}))
            sse_lines = mock_responses.pop(0)["sse"]

            class _StreamCtx:
                status_code = 200

                async def __aenter__(self_inner):
                    return self_inner

                async def __aexit__(self_inner, *args):
                    return False

                async def aiter_lines(self_inner):
                    for ln in sse_lines:
                        yield ln

            return _StreamCtx()

    import copy

    monkeypatch.setattr(httpx, "AsyncClient", _FakeAsyncClient)

    # 2a) analyze_images retries once on empty MAX_TOKENS with thinkingLevel=LOW & maxOutputTokens >= 12288
    posted_payloads.clear()
    mock_responses[:] = [
        {"candidates": [{"finishReason": "MAX_TOKENS", "content": {"parts": [{"thought": True, "text": "hmm"}]}}]},
        {"candidates": [{"finishReason": "STOP", "content": {"parts": [{"text": '{"shapes":[]}'}]}}]},
    ]
    vis_out = await c_neon.analyze_images(
        [("Monitor 1", b"\xff\xd8jpg")],
        "Draw shapes",
        max_output_tokens=8192,
        response_mime_type="application/json",
    )
    assert vis_out == '{"shapes":[]}'
    assert len(posted_payloads) == 2
    assert posted_payloads[0]["generationConfig"]["responseMimeType"] == "application/json"
    assert posted_payloads[0]["generationConfig"]["maxOutputTokens"] == 8192
    assert posted_payloads[1]["generationConfig"]["thinkingConfig"] == {"thinkingLevel": "LOW"}
    assert posted_payloads[1]["generationConfig"]["maxOutputTokens"] >= 12288

    # 2b) deep_think bumps carbon to 12288, retries once with LOW & 16384 on empty output, and raises RuntimeError if still empty
    c_carbon = GeminiClient("fake-key", model="gemini-4-carbon")
    posted_payloads.clear()
    mock_responses[:] = [
        {"candidates": [{"finishReason": "MAX_TOKENS", "content": {"parts": [{"thought": True, "text": "thinking"}]}}]},
        {"candidates": [{"finishReason": "STOP", "content": {"parts": [{"text": "Solved answer: 42"}]}}]},
    ]
    dt_out = await c_carbon.deep_think("Solve worksheet")
    assert dt_out == "Solved answer: 42"
    assert posted_payloads[0]["generationConfig"]["maxOutputTokens"] == 12288
    assert posted_payloads[1]["generationConfig"]["thinkingConfig"] == {"thinkingLevel": "LOW"}
    assert posted_payloads[1]["generationConfig"]["maxOutputTokens"] == 16384

    posted_payloads.clear()
    mock_responses[:] = [
        {"candidates": [{"finishReason": "MAX_TOKENS", "content": {"parts": [{"thought": True, "text": "t1"}]}}]},
        {"candidates": [{"finishReason": "MAX_TOKENS", "content": {"parts": [{"thought": True, "text": "t2"}]}}]},
    ]
    with pytest.raises(RuntimeError, match="token budget exhausted"):
        await c_carbon.deep_think("Exhaust budget")

    # 2c) complete_streaming retries once on empty MAX_TOKENS with LOW & 12288
    posted_payloads.clear()
    mock_responses[:] = [
        {
            "sse": [
                'data: {"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"thought":true,"text":"..."}]}}]}'
            ]
        },
        {
            "sse": [
                'data: {"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"Recovered reply, Sir."}]}}]}'
            ]
        },
    ]
    stream_resp = await c_neon.complete_streaming("sys", [LlmMessage(role="user", content="Think")], [])
    assert stream_resp.text == "Recovered reply, Sir."
    assert len(posted_payloads) == 2
    assert posted_payloads[1]["generationConfig"]["thinkingConfig"] == {"thinkingLevel": "LOW"}
    assert posted_payloads[1]["generationConfig"]["maxOutputTokens"] == 12288

    # --- 3) Truncated JSON recovery in parse_draw_shapes() & expanded _COMPLEX_DRAW_RE ---
    truncated_payload = (
        '{"monitor_number":2,"title":"Worksheet","shapes":['
        '{"type":"text","x":320,"y":240,"text":"f(x) = {1, 2}","badge":false,"color":"#1D4ED8"},'
        '{"type":"circle","x":500,"y":400,"radius":55,"color":"red"},'
        '{"type":"freehand","points":[[100,200],[150,220],[200,'
    )
    recovered = parse_draw_shapes(truncated_payload, default_brush="pen")
    assert len(recovered) == 2
    assert recovered[0]["type"] == "text"
    assert recovered[0]["text"] == "f(x) = {1, 2}"
    assert recovered[0]["badge"] is False
    assert recovered[0]["color"] == "#1D4ED8"
    assert recovered[1]["type"] == "circle" and recovered[1]["x"] == 500.0

    # v6.3.0: quick sketches/hats/people fast-path on gemini-4-hydrogen; worksheets/diagrams route to gemini-4-neon
    assert route_model_for_task("Draw a hat on the person", store.current, task_kind="draw").model == "gemini-4-hydrogen"
    assert route_model_for_task("Fülle das Arbeitsblatt aus", store.current, task_kind="draw").model == "gemini-4-neon"
    assert route_model_for_task("Write answers on the worksheet", store.current, task_kind="draw").model == "gemini-4-neon"
    assert route_model_for_task("Circle the save button", store.current, task_kind="draw").model == "gemini-4-hydrogen"
    assert route_model_for_task("Underline the title", store.current, task_kind="draw").model == "gemini-4-hydrogen"

    # --- 4) DrawOnScreenTool / ProjectOnScreenTool JSON MIME + token budgets & DeepThinkSpecialistTool empty guard ---
    manager = VisualOverlayManager()
    draw_tool, _textbox_tool, project_tool, _ = visual_overlay_tools(manager)
    captured_calls: list[dict] = []

    class _RecordingArtistClient:
        def __init__(self, model_name: str | None = None, thinking: str | None = None) -> None:
            self.model_name = model_name
            self.thinking = thinking

        async def analyze_images(
            self,
            images,
            prompt,
            system_instruction="",
            max_output_tokens=2048,
            response_mime_type=None,
        ):
            captured_calls.append(
                {
                    "model": self.model_name,
                    "thinking": self.thinking,
                    "max_output_tokens": max_output_tokens,
                    "response_mime_type": response_mime_type,
                    "prompt": prompt,
                }
            )
            if "Screen Marker Drawing Request" in prompt:
                return '{"monitor_number":1,"title":"Hat","shapes":[{"type":"freehand","points":[[420,200],[500,150],[580,200]],"color":"red"}]}'
            return '{"monitor_number":1,"title":"Card","html":"<div>Projected</div>"}'

    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=lambda m=None, t=None: _RecordingArtistClient(m, t),
        phone_hub=None,
    )
    monkeypatch.setattr(vo_mod, "get_foreground_window_title", lambda: "Worksheet.pdf")
    monkeypatch.setattr(
        vo_mod,
        "capture_monitors_jpeg_sync",
        lambda monitor="all", max_width=1600: [("Monitor 1 (Primary, 1920x1080)", b"\xff\xd8ws")],
    )
    monkeypatch.setattr(vo_mod, "resolve_monitor_index_sync", lambda m: 1)

    try:
        r_draw = await draw_tool.execute(
            {"prompt": "Draw a detailed flowchart of the worksheet steps", "brush": "marker", "duration_sec": 0},
            ctx,
        )
        assert r_draw.success is True
        assert captured_calls[-1]["model"] == "gemini-4-neon"
        assert captured_calls[-1]["thinking"] == "LOW"
        assert captured_calls[-1]["max_output_tokens"] == 8192
        assert captured_calls[-1]["response_mime_type"] == "application/json"
        assert "SINGLE-LINE COMPACT MINIFIED JSON" in captured_calls[-1]["prompt"]

        r_proj = await project_tool.execute({"prompt": "Build an interactive circuit diagram", "mode": "card", "duration_sec": 0}, ctx)
        assert r_proj.success is True
        assert captured_calls[-1]["max_output_tokens"] == 12288
        assert captured_calls[-1]["response_mime_type"] == "application/json"
    finally:
        manager.stop()

    # DeepThinkSpecialistTool returns ok=False (success=False) when specialist returns empty or raises RuntimeError
    dt_tool = DeepThinkSpecialistTool()
    assert "READ-ONLY" in dt_tool.spec.description
    assert "draw_on_screen" in dt_tool.spec.description

    class _EmptyDtClient:
        model = "gemini-4-neon"
        thinking_level = "MEDIUM"

        async def deep_think(self, task: str, images=None):
            return ""

    monkeypatch.setattr(dt_tool, "build_strong_client", lambda *_a, **_kw: _EmptyDtClient())
    dt_empty = await dt_tool.execute({"task": "Solve worksheet"}, ctx)
    assert dt_empty.success is False

    class _RaisingDtClient:
        model = "gemini-4-carbon"
        thinking_level = "MEDIUM"

        async def deep_think(self, task: str, images=None):
            raise RuntimeError("Gemini Deep Think returned an empty response (token budget exhausted).")

    monkeypatch.setattr(dt_tool, "build_strong_client", lambda *_a, **_kw: _RaisingDtClient())
    dt_err = await dt_tool.execute({"task": "Prove theorem"}, ctx)
    assert dt_err.success is False and "token budget exhausted" in dt_err.output

    # Persona Operating Doctrine includes Action Integrity & Worksheets/Forms rules
    sys_prompt = build_system_prompt(store.current, "CPU 10%", "Not connected.", [], [])
    assert "Action Integrity" in sys_prompt
    assert "Worksheets, Homework & Forms on Screen" in sys_prompt
    db.close()


@pytest.mark.asyncio
async def test_v570_first_class_on_screen_text_boxes(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Comprehensive v5.7.0 test verifying:
    1) parse_draw_shapes() parses 'textbox' & aliases ('sticky', 'sticky_note') preserving multi-line \\n,
       box_style, align, title, editable, width/height/box_2d, corner_radius, and navy/black/blue ink colors.
    2) AddTextBoxTool in all 3 modes: direct single `text`, multi-box `boxes_json` (with Vision target grounding
       & Privacy Shield), and Vision Auto-Placement `prompt` mode (gemini-4-neon LOW unless frontier,
       response_mime_type='application/json', max_output_tokens=8192, truncated-JSON recovery).
    3) add_text_box registered in visual_overlay_tools, runtime registry, CURATED_LIVE_TOOL_NAMES &
       select_live_tools() (<= 40 tools), Persona rule #11, and ModelRouter EN/DE triggers."""
    from jarvis_win.agent.model_router import route_model_for_task
    from jarvis_win.agent.persona import build_system_prompt
    from jarvis_win.audio.gemini_live import CURATED_LIVE_TOOL_NAMES, MAX_LIVE_TOOLS, select_live_tools
    from jarvis_win.tools import visual_overlay as vo_mod
    from jarvis_win.tools.base import RiskLevel, ToolContext
    from jarvis_win.tools.visual_overlay import (
        VALID_ACCENT_COLORS,
        VALID_TEXT_ALIGNS,
        VALID_TEXT_BOX_STYLES,
        AddTextBoxTool,
        VisualOverlayManager,
        parse_draw_shapes,
        visual_overlay_tools,
    )

    # 1) Constants & parse_draw_shapes() for 'textbox' and 'sticky' alias
    assert "black" in VALID_ACCENT_COLORS
    assert "navy" in VALID_ACCENT_COLORS
    assert "blue" in VALID_ACCENT_COLORS
    assert VALID_TEXT_BOX_STYLES == ("glass", "paper", "sticky", "transparent", "outline")
    assert VALID_TEXT_ALIGNS == ("left", "center", "right")

    parsed_boxes = parse_draw_shapes(
        [
            {
                "type": "textbox",
                "title": "Question 1",
                "text": "Line 1: x = 4\nLine 2: y = 9\n\nCheck: 4 + 9 = 13",
                "x": 140,
                "y": 220,
                "width": 310,
                "box_style": "paper",
                "align": "left",
                "font_size": 18,
                "color": "navy",
                "corner_radius": 12,
                "editable": True,
            },
            {
                "type": "sticky",
                "content": "Review step 2\nbefore submitting",
                "box_2d": [100, 620, 260, 910],
                "align": "center",
                "text_size": 15,
                "color": "black",
                "editable": False,
            },
        ]
    )
    assert len(parsed_boxes) == 2
    tb1, tb2 = parsed_boxes
    assert tb1["type"] == "textbox"
    assert tb1["title"] == "Question 1"
    assert tb1["text"] == "Line 1: x = 4\nLine 2: y = 9\n\nCheck: 4 + 9 = 13"
    assert tb1["x"] == 140.0 and tb1["y"] == 220.0 and tb1["width"] == 310.0
    assert "height" not in tb1  # omitted so UI auto-sizes vertically
    assert tb1["box_style"] == "paper"
    assert tb1["align"] == "left"
    assert tb1["size"] == 18.0
    assert tb1["color"] == "navy"
    assert tb1["corner_radius"] == 12.0
    assert tb1["editable"] is True

    assert tb2["type"] == "textbox"
    assert tb2["box_style"] == "sticky"  # inferred from 'sticky' alias
    assert tb2["text"] == "Review step 2\nbefore submitting"
    assert tb2["x"] == 620.0 and tb2["y"] == 100.0
    assert tb2["width"] == 290.0 and tb2["height"] == 160.0
    assert tb2["box_2d"] == [100.0, 620.0, 260.0, 910.0]
    assert tb2["align"] == "center"
    assert tb2["size"] == 15.0
    assert tb2["color"] == "black"
    assert tb2["editable"] is False

    # 2) AddTextBoxTool registered & all 3 execution modes
    events: list[dict] = []

    async def _capture_emit(payload: dict) -> None:
        events.append(payload)

    manager = VisualOverlayManager(emit_ui=_capture_emit)
    tools = visual_overlay_tools(manager)
    assert len(tools) == 4
    draw_tool, tb_tool, project_tool, dismiss_tool = tools
    assert isinstance(tb_tool, AddTextBoxTool)
    assert tb_tool.spec.name == "add_text_box"
    assert tb_tool.spec.risk_level == RiskLevel.SAFE

    store = SettingsStore(tmp_path / "v570_tb_settings.json")
    store.update(
        {
            "gemini_api_key": "fake-v570-key",
            "gemini_model": "gemini-4-hydrogen",
            "strong_model": "gemini-4-neon",
            "tts_enabled": False,
            "sound_effects_enabled": False,
        }
    )
    db = JarvisDatabase(tmp_path / "v570_tb.db")

    vision_calls: list[dict] = []
    vision_mode = {"next_resp": "auto"}

    class _FakeTextBoxVisionClient:
        def __init__(self, model_name: str | None = None, thinking: str | None = None) -> None:
            self.model_name = model_name
            self.thinking = thinking

        async def analyze_images(
            self,
            images,
            prompt,
            system_instruction="",
            max_output_tokens=2048,
            response_mime_type=None,
        ):
            vision_calls.append(
                {
                    "model": self.model_name,
                    "thinking": self.thinking,
                    "image_count": len(images),
                    "max_output_tokens": max_output_tokens,
                    "response_mime_type": response_mime_type,
                    "prompt": prompt,
                }
            )
            if "Locate ALL of the following UI elements" in prompt:
                return json.dumps(
                    {
                        "monitor_number": 2,
                        "targets": {
                            "answer blank for question 1": {"found": True, "box_2d": [240, 180, 264, 260]},
                        },
                    }
                )
            if vision_mode["next_resp"] == "truncated":
                return (
                    '{"monitor_number":1,"title":"Worksheet Answers","boxes":['
                    '{"title":"Q1","text":"Photosynthesis\\n6CO2 + 6H2O -> C6H12O6 + 6O2","x":160,"y":240,"width":340,"box_style":"paper","color":"navy"},'
                    '{"title":"Q2","text":"Mitosis produces 2 identical cells","x":160,"y":420,"width":340,"box_style":"paper","color":"black"},'
                    '{"title":"Q3","text":"Truncated start'
                )
            return json.dumps(
                {
                    "monitor_number": 1,
                    "title": "Diagram Notes",
                    "boxes": [
                        {
                            "title": "Evaporation",
                            "text": "Solar heat turns liquid water into vapor.\nRises into cooler air.",
                            "x": 180,
                            "y": 540,
                            "width": 260,
                            "box_style": "glass",
                            "align": "left",
                            "size": 15,
                            "color": "cyan",
                        }
                    ],
                }
            )

    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=lambda m=None, t=None: _FakeTextBoxVisionClient(m, t),
        phone_hub=None,
        notify_ui=_capture_emit,
    )
    monkeypatch.setattr(vo_mod, "get_foreground_window_title", lambda: "Biology_Worksheet.pdf")
    monkeypatch.setattr(
        vo_mod,
        "capture_monitors_jpeg_sync",
        lambda monitor="all", max_width=1600: [
            ("Monitor 1 (Primary, 1920x1080)", b"\xff\xd8mon1"),
            ("Monitor 2 (Right, 2560x1440)", b"\xff\xd8mon2"),
        ],
    )
    monkeypatch.setattr(vo_mod, "resolve_monitor_index_sync", lambda m: 2 if str(m) == "2" else 1)

    try:
        # Mode 2a: Direct single `text` with newlines, style='paper', color='navy', duration_sec=240 (<= 300)
        res_single = await tb_tool.execute(
            {
                "title": "Summary",
                "text": "Step 1: Measure mass\nStep 2: Compute density",
                "x": 120,
                "y": 180,
                "width": 300,
                "style": "paper",
                "align": "left",
                "font_size": 17,
                "accent_color": "navy",
                "duration_sec": 240,
            },
            ctx,
        )
        assert res_single.success is True and res_single.data is not None
        ov1 = res_single.data["overlay"]
        assert ov1["kind"] == "draw"
        assert ov1["duration_sec"] == 240.0
        assert len(ov1["shapes"]) == 1
        sh1 = ov1["shapes"][0]
        assert sh1["type"] == "textbox"
        assert sh1["text"] == "Step 1: Measure mass\nStep 2: Compute density"
        assert sh1["box_style"] == "paper"
        assert sh1["color"] == "navy"
        assert sh1["editable"] is True
        assert res_single.data["grounded_via_vision"] is False
        assert len(vision_calls) == 0

        # Mode 2b: Multi-box `boxes_json` mixing explicit coords + Vision target grounding (layers with replace=False)
        res_batch = await tb_tool.execute(
            {
                "boxes_json": json.dumps(
                    [
                        {
                            "text": "x = 7",
                            "target": "answer blank for question 1",
                            "style": "transparent",
                            "color": "blue",
                        },
                        {
                            "title": "Reminder",
                            "text": "Show all units\nRound to 2 decimals",
                            "x": 680,
                            "y": 140,
                            "width": 240,
                            "style": "sticky",
                            "color": "black",
                        },
                    ]
                ),
                "duration_sec": 0,
            },
            ctx,
        )
        assert res_batch.success is True and res_batch.data is not None
        assert res_batch.data["box_count"] == 2
        assert res_batch.data["grounded_via_vision"] is True
        assert len(manager.active_items()) == 2  # layered cleanly (replace=False default)
        ov_batch = res_batch.data["overlay"]
        assert ov_batch["monitor_index"] == 2
        grounded_tb, explicit_tb = ov_batch["shapes"]
        # Target box [240, 180, 264, 260] -> width min 120, height min 32
        assert grounded_tb["x"] == 180.0 and grounded_tb["y"] == 240.0
        assert grounded_tb["width"] == 120.0 and grounded_tb["height"] == 32.0
        assert grounded_tb["box_2d"] == [240.0, 180.0, 264.0, 260.0]
        assert grounded_tb["box_style"] == "transparent" and grounded_tb["color"] == "blue"
        assert explicit_tb["box_style"] == "sticky" and explicit_tb["text"] == "Show all units\nRound to 2 decimals"

        # Mode 2c: Vision Auto-Placement `prompt` mode -> gemini-4-neon LOW, JSON MIME, 8192 tokens, truncated recovery
        vision_mode["next_resp"] = "truncated"
        res_prompt = await tb_tool.execute(
            {
                "prompt": "Fill out this biology worksheet with paper text boxes in navy ink",
                "style": "paper",
                "accent_color": "navy",
                "duration_sec": 0,
                "replace": True,
            },
            ctx,
        )
        assert res_prompt.success is True and res_prompt.data is not None
        assert res_prompt.data["box_count"] == 2  # recovered 2 complete boxes before truncation
        assert res_prompt.data["model_used"] == "gemini-4-neon"
        assert vision_calls[-1]["model"] == "gemini-4-neon"
        assert vision_calls[-1]["thinking"] == "LOW"
        assert vision_calls[-1]["response_mime_type"] == "application/json"
        assert vision_calls[-1]["max_output_tokens"] == 8192
        assert vision_calls[-1]["image_count"] == 2
        ov_prompt = res_prompt.data["overlay"]
        assert ov_prompt["shapes"][0]["text"] == "Photosynthesis\n6CO2 + 6H2O -> C6H12O6 + 6O2"
        assert ov_prompt["shapes"][1]["color"] == "black"

        # Frontier complexity uses gemini-4-carbon with MEDIUM thinking
        vision_mode["next_resp"] = "auto"
        res_frontier = await tb_tool.execute(
            {
                "prompt": "Add labeled explanations over the diagram",
                "complexity": "frontier",
                "duration_sec": 0,
            },
            ctx,
        )
        assert res_frontier.success is True
        assert vision_calls[-1]["model"] == "gemini-4-carbon"
        assert vision_calls[-1]["thinking"] == "MEDIUM"

        # Privacy Shield blocks Vision auto-placement on sensitive windows
        monkeypatch.setattr(vo_mod, "get_foreground_window_title", lambda: "KeePassXC - Passwords")
        res_priv = await tb_tool.execute({"prompt": "Put a sticky note on screen"}, ctx)
        assert res_priv.success is False and "Privacy Shield" in res_priv.output

        await dismiss_tool.execute({}, ctx)
        assert manager.active_items() == []
    finally:
        manager.stop()

    # 3) Live curation (<= 40), runtime registration, Persona & ModelRouter
    assert "add_text_box" in CURATED_LIVE_TOOL_NAMES
    assert len(CURATED_LIVE_TOOL_NAMES) <= MAX_LIVE_TOOLS

    assert route_model_for_task("Add a text box with notes", store.current, task_kind="draw").model == "gemini-4-neon"
    assert route_model_for_task("Erstelle ein Textfeld mit einer Notiz", store.current, task_kind="draw").model == "gemini-4-neon"
    assert route_model_for_task("Put a sticky note next to the paragraph", store.current, task_kind="draw").model == "gemini-4-neon"

    app = create_app(settings_store=store, db=db, enable_hardware=False)
    with TestClient(app):
        rt = app.state.runtime
        assert rt.registry.get("add_text_box") is not None
        live_names = [sp.name for sp in select_live_tools(rt.registry.specs())]
        assert len(live_names) <= MAX_LIVE_TOOLS
        assert "add_text_box" in live_names
        assert "draw_on_screen" in live_names
        assert "project_on_screen" in live_names
        assert "dismiss_visual_overlay" in live_names

        prompt_txt = build_system_prompt(store.current, "CPU 10%", "Not connected.", [], [])
        assert "add_text_box" in prompt_txt
    db.close()


def test_v580_max_agent_steps_and_cost_currency_settings_and_global_sync(tmp_path: Path) -> None:
    """Tests max_agent_steps clamping (2..50), cost_currency EUR default + USD/GBP switching, and GLOBAL_CONFIG_KEYS."""
    from jarvis_win.config import (
        GLOBAL_CONFIG_KEYS,
        MAX_AGENT_STEPS,
        MIN_AGENT_STEPS,
        VALID_COST_CURRENCIES,
    )

    assert MIN_AGENT_STEPS == 2
    assert MAX_AGENT_STEPS == 50
    assert VALID_COST_CURRENCIES == ("EUR", "USD", "GBP")
    assert "max_agent_steps" in GLOBAL_CONFIG_KEYS
    assert "cost_currency" in GLOBAL_CONFIG_KEYS

    cfg_path = tmp_path / "v580_settings.json"
    store = SettingsStore(cfg_path)
    assert store.current.max_agent_steps == 14
    assert store.current.cost_currency == "EUR"

    # Setting up to 50 succeeds; out-of-range values clamp cleanly to 2..50
    store.update({"max_agent_steps": 50, "cost_currency": "usd"})
    assert store.current.max_agent_steps == 50
    assert store.current.cost_currency == "USD"

    store.update({"max_agent_steps": 120, "cost_currency": "gbp"})
    assert store.current.max_agent_steps == 50
    assert store.current.cost_currency == "GBP"

    store.update({"max_agent_steps": 0, "cost_currency": "JPY"})
    assert store.current.max_agent_steps == 2
    assert store.current.cost_currency == "EUR"  # Invalid currency falls back to EUR

    # Both keys are exported in global_config_dict() for encrypted mesh sync
    store.update({"max_agent_steps": 38, "cost_currency": "GBP"})
    gcfg = store.current.global_config_dict()
    assert gcfg["max_agent_steps"] == 38
    assert gcfg["cost_currency"] == "GBP"

    # Clamping & normalization also enforced in _load() on tampered disk settings.json
    raw = json.loads(cfg_path.read_text(encoding="utf-8"))
    raw["max_agent_steps"] = 999
    raw["cost_currency"] = "chf"
    cfg_path.write_text(json.dumps(raw), encoding="utf-8")
    reloaded = SettingsStore(cfg_path)
    assert reloaded.current.max_agent_steps == 50
    assert reloaded.current.cost_currency == "EUR"

    raw["max_agent_steps"] = -5
    cfg_path.write_text(json.dumps(raw), encoding="utf-8")
    reloaded_low = SettingsStore(cfg_path)
    assert reloaded_low.current.max_agent_steps == 2


def test_v580_token_pricing_currency_formatting_and_thinking_non_double_count() -> None:
    """Tests token_usage.py pricing across all model families, local $0, EUR/USD/GBP formatting, and non-double-counted thinking tokens."""
    from jarvis_win.agent.token_usage import (
        CURRENCY_META,
        calculate_cost_usd,
        convert_usd,
        extract_gemini_usage,
        extract_openai_usage,
        format_currency_amount,
        is_local_openai_endpoint,
        normalize_currency,
        resolve_model_pricing_usd,
    )

    assert CURRENCY_META["EUR"]["rate"] == pytest.approx(0.92)
    assert CURRENCY_META["USD"]["rate"] == pytest.approx(1.00)
    assert CURRENCY_META["GBP"]["rate"] == pytest.approx(0.79)
    assert normalize_currency(None) == "EUR"
    assert normalize_currency("invalid") == "EUR"
    assert normalize_currency("usd") == "USD"
    assert normalize_currency("gbp") == "GBP"

    # Pricing table across all required families
    assert resolve_model_pricing_usd("gemini-4-carbon") == (4.00, 20.00, 0.40)
    assert resolve_model_pricing_usd("gemini-4-neon") == (3.00, 15.00, 0.30)
    assert resolve_model_pricing_usd("gemini-4-hydrogen") == (1.50, 7.50, 0.15)
    assert resolve_model_pricing_usd("gemini-4-live") == (1.50, 7.50, 0.15)
    assert resolve_model_pricing_usd("gemini-3.8-live") == (0.75, 3.75, 0.075)
    assert resolve_model_pricing_usd("gemini-2.5-flash-native-audio-preview-12-2025") == (0.75, 3.75, 0.075)
    assert resolve_model_pricing_usd("gemini-3.8-flash-lite-tts") == (0.50, 10.00, 0.05)
    assert resolve_model_pricing_usd("gemini-3.5-flash-lite") == (0.30, 2.50, 0.03)
    assert resolve_model_pricing_usd("gemini-2.5-flash") == (0.75, 3.75, 0.075)
    assert resolve_model_pricing_usd("gemini-2.5-pro") == (2.00, 12.00, 0.20)
    assert resolve_model_pricing_usd("gpt-4o-mini") == (0.15, 0.60, 0.075)
    assert resolve_model_pricing_usd("gpt-4o") == (2.50, 10.00, 1.25)
    assert resolve_model_pricing_usd("custom-unknown-model") == (1.00, 5.00, 0.10)

    # Local Ollama / localhost endpoint always $0.00
    assert resolve_model_pricing_usd("llama3.2", is_local_endpoint=True) == (0.0, 0.0, 0.0)
    assert calculate_cost_usd("gemini-4-carbon", 1_000_000, 500_000, is_local_endpoint=True) == 0.0
    assert is_local_openai_endpoint("http://127.0.0.1:11434/v1") is True
    assert is_local_openai_endpoint("http://localhost:1234/v1") is True
    assert is_local_openai_endpoint("https://api.openai.com/v1") is False

    # Cost calculation with cached input tokens
    # gemini-4-hydrogen: 600k uncached * 1.50 + 400k cached * 0.15 + (200k out + 100k thought) * 7.50 = 0.90 + 0.06 + 2.25 = $3.21
    cost_h = calculate_cost_usd(
        "gemini-4-hydrogen",
        prompt_tokens=1_000_000,
        output_tokens=200_000,
        thought_tokens=100_000,
        cached_tokens=400_000,
    )
    assert cost_h == pytest.approx(3.21)

    # Currency conversion & dynamic decimal formatting (<0.01 -> 4 dec, <1.00 -> 3 dec, >=1.00 -> 2 dec)
    assert convert_usd(10.0, "EUR") == pytest.approx(9.20)
    assert convert_usd(10.0, "USD") == pytest.approx(10.00)
    assert convert_usd(10.0, "GBP") == pytest.approx(7.90)
    assert format_currency_amount(0.0, "EUR") == "€0.0000"
    assert format_currency_amount(0.005, "USD") == "$0.0050"
    assert format_currency_amount(0.005, "EUR") == "€0.0046"
    assert format_currency_amount(0.20, "EUR") == "€0.184"
    assert format_currency_amount(0.20, "GBP") == "£0.158"
    assert format_currency_amount(2.50, "USD") == "$2.50"
    assert format_currency_amount(2.50, "EUR") == "€2.30"
    assert format_currency_amount(2.50, "GBP") == "£1.98"

    # Thinking token non-double-counting:
    # Case 1: candidatesTokenCount (500) ALREADY includes thoughtsTokenCount (200) -> prompt+cand == total (1500)
    u_incl = extract_gemini_usage(
        {
            "usageMetadata": {
                "promptTokenCount": 1000,
                "cachedContentTokenCount": 250,
                "candidatesTokenCount": 500,
                "thoughtsTokenCount": 200,
                "totalTokenCount": 1500,
            }
        }
    )
    assert u_incl == (1000, 250, 300, 200)
    assert (u_incl[2] + u_incl[3]) == 500

    # Case 2: candidatesTokenCount (300) EXCLUDES thoughtsTokenCount (200) -> prompt+cand (1300) < total (1500)
    u_excl = extract_gemini_usage(
        {
            "usageMetadata": {
                "promptTokenCount": 1000,
                "candidatesTokenCount": 300,
                "thoughtsTokenCount": 200,
                "totalTokenCount": 1500,
            }
        }
    )
    assert u_excl == (1000, 0, 300, 200)
    assert (u_excl[2] + u_excl[3]) == 500

    # OpenAI usage extraction including cached & reasoning tokens
    u_oai = extract_openai_usage(
        {
            "usage": {
                "prompt_tokens": 800,
                "completion_tokens": 400,
                "prompt_tokens_details": {"cached_tokens": 300},
                "completion_tokens_details": {"reasoning_tokens": 150},
            }
        }
    )
    assert u_oai == (800, 300, 250, 150)


def test_v580_crdt_mesh_token_usage_sync_isolation_and_reset_propagation(tmp_path: Path) -> None:
    """Tests mesh_token_usage CRDT recording, idempotent multi-device sync without double counting, mesh isolation, and reset_epoch_ms propagation."""
    db_pc = JarvisDatabase(tmp_path / "pc_tok.db")
    db_phone = JarvisDatabase(tmp_path / "phone_tok.db")

    # Record usage on PC and Phone inside mesh_alpha
    db_pc.record_token_usage(
        mesh_id="mesh_alpha",
        device_id="dev_pc",
        device_name="Workstation",
        platform="windows",
        model="gemini-4-hydrogen",
        prompt_tokens=2000,
        output_tokens=600,
        thought_tokens=200,
        cached_tokens=400,
        cost_usd=0.010,
    )
    db_pc.record_token_usage(
        mesh_id="mesh_alpha",
        device_id="dev_pc",
        device_name="Workstation",
        platform="windows",
        model="gemini-3.8-flash-lite-tts",
        prompt_tokens=500,
        output_tokens=100,
        cost_usd=0.002,
    )
    db_phone.record_token_usage(
        mesh_id="mesh_alpha",
        device_id="dev_phone",
        device_name="Pocket Phone",
        platform="android",
        model="gemini-4-live",
        prompt_tokens=1500,
        output_tokens=400,
        cost_usd=0.006,
    )
    # Record unrelated usage in a DIFFERENT mesh_id -> must stay completely isolated!
    db_pc.record_token_usage(
        mesh_id="mesh_beta",
        device_id="dev_pc",
        device_name="Workstation",
        platform="windows",
        model="gemini-4-carbon",
        prompt_tokens=9000,
        output_tokens=3000,
        cost_usd=0.990,
    )

    # Bidirectional CRDT merge (repeated 3x to prove idempotency & zero double counting!)
    for _ in range(3):
        db_pc.merge_sync_snapshot(db_phone.export_sync_snapshot())
        db_phone.merge_sync_snapshot(db_pc.export_sync_snapshot())

    # Second identical merge must report 0 changes
    noop = db_pc.merge_sync_snapshot(db_phone.export_sync_snapshot())
    assert noop["token_usage"] == 0

    sum_pc_eur = db_pc.get_mesh_token_summary("mesh_alpha", currency="EUR")
    sum_ph_eur = db_phone.get_mesh_token_summary("mesh_alpha", currency="EUR")
    assert sum_pc_eur["total_cost_usd"] == pytest.approx(0.018)
    assert sum_ph_eur["total_cost_usd"] == pytest.approx(0.018)
    assert sum_pc_eur["currency"] == "EUR"
    assert sum_pc_eur["currency_symbol"] == "€"
    assert sum_pc_eur["formatted_total"] == "€0.017"  # 0.018 * 0.92 = 0.01656 -> €0.017
    assert sum_pc_eur["prompt_tokens"] == 4000
    assert sum_pc_eur["output_tokens"] == 1100
    assert sum_pc_eur["thought_tokens"] == 200
    assert sum_pc_eur["total_tokens"] == 5300
    assert sum_pc_eur["request_count"] == 3
    assert [d["device_id"] for d in sum_pc_eur["devices"]] == ["dev_pc", "dev_phone"]
    assert [m["model"] for m in sum_pc_eur["models"]] == [
        "gemini-4-hydrogen",
        "gemini-4-live",
        "gemini-3.8-flash-lite-tts",
    ]

    # Switching currency view formats identically from stored USD
    sum_usd = db_pc.get_mesh_token_summary("mesh_alpha", currency="USD")
    sum_gbp = db_pc.get_mesh_token_summary("mesh_alpha", currency="GBP")
    assert sum_usd["formatted_total"] == "$0.018"
    assert sum_gbp["formatted_total"] == "£0.014"

    # mesh_beta stayed 100% isolated from mesh_alpha
    sum_beta = db_pc.get_mesh_token_summary("mesh_beta", currency="USD")
    assert sum_beta["total_cost_usd"] == pytest.approx(0.990)
    assert sum_beta["request_count"] == 1

    # Capture stale pre-reset phone snapshot before resetting on PC
    stale_phone_snap = db_phone.export_sync_snapshot()

    # Reset mesh_alpha on PC -> propagates to phone via reset_epoch_ms without affecting mesh_beta!
    reset_summary = db_pc.reset_mesh_token_usage("mesh_alpha", "dev_pc", "Workstation", "windows", currency="EUR")
    assert reset_summary["total_cost_usd"] == 0.0
    assert reset_summary["total_tokens"] == 0
    assert reset_summary["request_count"] == 0
    assert reset_summary["reset_epoch_ms"] > 0

    # Sync reset to phone -> phone zeroes its mesh_alpha rows!
    merged_reset = db_phone.merge_sync_snapshot(db_pc.export_sync_snapshot())
    assert merged_reset["token_usage"] >= 1
    phone_after_reset = db_phone.get_mesh_token_summary("mesh_alpha", currency="EUR")
    assert phone_after_reset["total_cost_usd"] == 0.0
    assert phone_after_reset["total_tokens"] == 0
    assert phone_after_reset["reset_epoch_ms"] == reset_summary["reset_epoch_ms"]

    # Stale pre-reset snapshot arriving later MUST be ignored (never resurrect wiped spend!)
    stale_merge = db_pc.merge_sync_snapshot(stale_phone_snap)
    assert stale_merge["token_usage"] == 0
    assert db_pc.get_mesh_token_summary("mesh_alpha")["total_cost_usd"] == 0.0

    # New post-reset usage on phone inherits new reset_epoch_ms and syncs cleanly to PC!
    db_phone.record_token_usage(
        mesh_id="mesh_alpha",
        device_id="dev_phone",
        device_name="Pocket Phone",
        platform="android",
        model="gemini-4-hydrogen",
        prompt_tokens=1000,
        output_tokens=200,
        cost_usd=0.003,
    )
    db_pc.merge_sync_snapshot(db_phone.export_sync_snapshot())
    after_new = db_pc.get_mesh_token_summary("mesh_alpha", currency="USD")
    assert after_new["total_cost_usd"] == pytest.approx(0.003)
    assert after_new["request_count"] == 1

    # mesh_beta is still completely untouched by mesh_alpha's reset!
    assert db_pc.get_mesh_token_summary("mesh_beta", currency="USD")["total_cost_usd"] == pytest.approx(0.990)

    db_pc.close()
    db_phone.close()


@pytest.mark.asyncio
async def test_v580_orchestrator_dynamic_max_steps_live_usage_and_rest_ws_endpoints(tmp_path: Path) -> None:
    """Tests dynamic max_agent_steps up to 50 in orchestrator, Live usageMetadata parsing, /about + /ui/bootstrap + POST /token-usage/reset + WS events."""
    from jarvis_win.agent.gemini_client import LlmResponse, ToolCall
    from jarvis_win.agent.token_usage import emit_token_usage
    from jarvis_win.audio.gemini_live import GeminiLiveClient, GeminiLiveSession

    # 1) Orchestrator honors max_agent_steps > 14 (e.g. 20 steps) cleanly
    store = SettingsStore(tmp_path / "v580_rt_settings.json")
    store.update(
        {
            "gemini_api_key": "fake-key",
            "max_agent_steps": 20,
            "cost_currency": "EUR",
            "tts_enabled": False,
            "sound_effects_enabled": False,
        }
    )
    db = JarvisDatabase(tmp_path / "v580_rt.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    call_count = 0

    class _TwentyStepClient:
        async def complete_streaming(self, _sys, _msgs, _tools, _on_delta=None):
            nonlocal call_count
            call_count += 1
            if call_count < 18:
                return LlmResponse(
                    text="",
                    tool_calls=[ToolCall(id=f"tc_{call_count}", name="pc_get_telemetry", arguments={})],
                )
            return LlmResponse(text="Completed 18 autonomous steps cleanly.")

    app.state.runtime.orchestrator.build_llm_client = lambda **_kw: _TwentyStepClient()  # type: ignore[assignment]
    reply = await app.state.runtime.orchestrator.run_text_directive(
        "Perform a deep 18-step hardware audit sequence", speak=False
    )
    assert "18 autonomous steps" in reply
    assert call_count == 18

    # 2) Live usageMetadata parsing & delta emission without double counting
    ev = GeminiLiveClient.parse_server_message(
        json.dumps(
            {
                "serverContent": {"turnComplete": True},
                "usageMetadata": {
                    "promptTokenCount": 1200,
                    "responseTokenCount": 400,
                    "thoughtsTokenCount": 100,
                    "totalTokenCount": 1600,
                },
            }
        )
    )
    assert ev.turn_complete is True
    assert ev.usage_metadata is not None
    assert ev.usage_metadata["promptTokenCount"] == 1200

    # 3) REST endpoints (/ui/about, /about, /ui/bootstrap, PATCH /ui/settings currency switch, POST /token-usage/reset) + /ws/ui live updates
    with TestClient(app) as client:
        with client.websocket_connect("/ws/ui") as ui_ws:
            init_ev = json.loads(ui_ws.receive_text())
            assert init_ev["type"] == "init"
            assert init_ev["token_usage"]["currency"] == "EUR"
            assert init_ev["token_usage"]["total_cost_usd"] == 0.0

            # Emit token usage via global sink -> persisted in DB + broadcast to /ws/ui!
            emit_token_usage(
                "gemini-4-neon",
                prompt_tokens=100_000,
                output_tokens=20_000,
                thought_tokens=10_000,
                cached_tokens=0,
            )
            ws_ev = json.loads(ui_ws.receive_text())
            assert ws_ev["type"] == "token_usage_updated"
            # neon: 0.1M * 3.00 + 0.03M * 15.00 = 0.30 + 0.45 = $0.75 USD -> €0.690
            assert ws_ev["token_usage"]["total_cost_usd"] == pytest.approx(0.75)
            assert ws_ev["token_usage"]["formatted_total"] == "€0.690"

            about_ui = client.get("/ui/about").json()
            about_alias = client.get("/about").json()
            boot = client.get("/ui/bootstrap").json()
            for payload in (about_ui, about_alias, boot):
                assert payload["token_usage"]["total_cost_usd"] == pytest.approx(0.75)
                assert payload["token_usage"]["formatted_total"] == "€0.690"
            assert about_ui["max_agent_steps"] == 20
            assert about_ui["cost_currency"] == "EUR"

            # Switch currency to USD via PATCH /ui/settings
            patch_res = client.patch("/ui/settings", json={"cost_currency": "USD"}).json()
            assert patch_res["ok"] is True
            assert patch_res["settings"]["cost_currency"] == "USD"
            assert patch_res["token_usage"]["formatted_total"] == "$0.750"

            # Switch currency to GBP and verify /about reflects £
            client.patch("/ui/settings", json={"cost_currency": "GBP"})
            about_gbp = client.get("/about").json()
            assert about_gbp["token_usage"]["currency"] == "GBP"
            assert about_gbp["token_usage"]["formatted_total"] == "£0.593"  # 0.75 * 0.79 = 0.5925 -> £0.593

            # Reset via POST /token-usage/reset -> zeroes spend & broadcasts token_usage_updated
            reset_res = client.post("/token-usage/reset").json()
            assert reset_res["ok"] is True
            assert reset_res["token_usage"]["total_cost_usd"] == 0.0
            assert reset_res["token_usage"]["total_tokens"] == 0
            assert reset_res["token_usage"]["formatted_total"] == "£0.0000"
            assert client.get("/about").json()["token_usage"]["request_count"] == 0


def test_v590_image_canvas_all_operations() -> None:
    """Verifies all 25+ Pillow/NumPy image canvas operations (geometry, color/tone, filters, regions, caption, draw)."""
    from PIL import Image, ImageDraw
    from jarvis_win.tools.image_canvas import apply_image_operations

    def _sample_img(w: int = 400, h: int = 300) -> Image.Image:
        img = Image.new("RGB", (w, h), (30, 50, 90))
        d = ImageDraw.Draw(img)
        d.rectangle((0, 0, w // 2, h // 2), fill=(220, 60, 40))
        d.rectangle((w // 2, 0, w, h // 2), fill=(40, 190, 90))
        d.rectangle((0, h // 2, w // 2, h), fill=(50, 90, 220))
        d.rectangle((w // 2, h // 2, w, h), fill=(230, 200, 60))
        return img

    base = _sample_img()
    base_arr = np.asarray(base)

    # 1) Geometry: box crop, aspect crops, rotate, flip, resize (scale + dims), border
    cropped, app_c = apply_image_operations(base, [{"op": "crop", "box": [100, 100, 900, 900]}])
    assert cropped.size == (320, 240) and app_c

    for aspect, expected_ratio in (("1:1", 1.0), ("16:9", 16 / 9), ("4:3", 4 / 3), ("9:16", 9 / 16)):
        ac, a_desc = apply_image_operations(base, [{"op": "crop", "aspect": aspect}])
        assert a_desc and abs((ac.width / ac.height) - expected_ratio) < 0.03

    rot90, r_desc = apply_image_operations(base, [{"op": "rotate", "degrees": 90}])
    assert rot90.size == (300, 400) and r_desc
    rot45, _ = apply_image_operations(base, [{"op": "rotate", "degrees": 45}])
    assert rot45.width > base.width and rot45.height > base.height

    fh, _ = apply_image_operations(base, [{"op": "flip", "direction": "horizontal"}])
    assert fh.getpixel((10, 10)) == base.getpixel((base.width - 11, 10))
    fv, _ = apply_image_operations(base, [{"op": "flip", "direction": "vertical"}])
    assert fv.getpixel((10, 10)) == base.getpixel((10, base.height - 11))

    rs_dims, _ = apply_image_operations(base, [{"op": "resize", "width": 200, "height": 150}])
    assert rs_dims.size == (200, 150)
    rs_scale, _ = apply_image_operations(base, [{"op": "resize", "scale": 0.5}])
    assert rs_scale.size == (200, 150)

    bordered, _ = apply_image_operations(base, [{"op": "border", "width": 12, "color": "amber"}])
    assert bordered.size == (424, 324)
    assert bordered.getpixel((2, 2)) == (240, 180, 76)

    # 2) Color & Tone: brightness, contrast, saturation, warmth, sharpness, auto_enhance
    for op in (
        {"op": "brightness", "factor": 1.35},
        {"op": "contrast", "factor": 1.4},
        {"op": "saturation", "factor": 0.3},
        {"op": "warmth", "amount": 0.45},
        {"op": "warmth", "amount": -0.45},
        {"op": "sharpness", "factor": 2.2},
        {"op": "auto_enhance"},
    ):
        out, desc = apply_image_operations(base, [op])
        assert out.size == base.size and len(desc) == 1
        assert not np.array_equal(np.asarray(out), base_arr)

    # 3) Filters: grayscale, sepia, invert, blur, pixelate, posterize, vignette, sketch, edge_detect
    gray, _ = apply_image_operations(base, [{"op": "grayscale"}])
    gp = gray.getpixel((20, 20))
    assert gp[0] == gp[1] == gp[2]

    inv, _ = apply_image_operations(base, [{"op": "invert"}])
    assert inv.getpixel((20, 20)) == tuple(255 - c for c in base.getpixel((20, 20)))

    for fop in (
        {"op": "sepia", "strength": 1.0},
        {"op": "blur", "radius": 6},
        {"op": "pixelate", "block_size": 20},
        {"op": "posterize", "bits": 2},
        {"op": "vignette", "strength": 0.75},
        {"op": "sketch"},
        {"op": "edge_detect"},
    ):
        out, desc = apply_image_operations(base, [fop])
        assert out.size == base.size and len(desc) == 1
        assert not np.array_equal(np.asarray(out), base_arr)

    # 4) Privacy & Focus Regions (0..1000 [x1,y1,x2,y2])
    blur_reg, d_br = apply_image_operations(base, [{"op": "blur_region", "box": [400, 400, 600, 600], "radius": 16}])
    assert d_br == ["blur_region"] and not np.array_equal(np.asarray(blur_reg), base_arr)
    assert blur_reg.getpixel((10, 10)) == base.getpixel((10, 10))

    pix_reg, d_pr = apply_image_operations(base, [{"op": "pixelate_region", "box": [400, 400, 600, 600], "block_size": 16}])
    assert d_pr == ["pixelate_region"] and pix_reg.getpixel((10, 10)) == base.getpixel((10, 10))

    red_reg, d_rr = apply_image_operations(
        base, [{"op": "redact_region", "box": [100, 100, 350, 300], "color": "black", "label": "SECRET"}]
    )
    assert d_rr == ["redact_region"] and red_reg.getpixel((45, 35)) == (15, 23, 42)

    spot_reg, d_sr = apply_image_operations(
        base, [{"op": "spotlight_region", "box": [100, 100, 400, 400], "dim": 0.7, "color": "cyan"}]
    )
    assert d_sr == ["spotlight_region"]
    # Inside spotlight stayed bright; outside darkened
    assert sum(spot_reg.getpixel((100, 75))) > sum(spot_reg.getpixel((380, 280)))

    # 5) Caption bars (overlay + extend)
    cap_ov, d_co = apply_image_operations(base, [{"op": "caption", "text": "Bottom Stark Caption", "position": "bottom"}])
    assert cap_ov.size == base.size and d_co == ["caption (bottom)"]
    cap_ex, d_ce = apply_image_operations(
        base, [{"op": "caption", "text": "Top Extended Header", "position": "top", "mode": "extend"}]
    )
    assert cap_ex.height > base.height and d_ce == ["caption (top)"]

    # 6) Drawing: freehand (4 brushes), line, arrow, rect, rounded_rect, circle, ellipse, text, textbox (5 styles)
    draw_shapes = [
        {"type": "freehand", "brush": "marker", "points": [[100, 100], [220, 140], [310, 200]], "color": "amber", "stroke_width": 8},
        {"type": "freehand", "brush": "highlighter", "points": [[100, 300], [450, 300]], "color": "yellow", "stroke_width": 24},
        {"type": "freehand", "brush": "pen", "points": [[500, 120], [600, 180], [680, 140]], "color": "black", "stroke_width": 3},
        {"type": "freehand", "brush": "neon", "points": [[600, 400], [800, 450], [900, 380]], "color": "cyan", "stroke_width": 6},
        {"type": "line", "from": [50, 50], "to": [250, 50], "color": "white", "dashed": True},
        {"type": "arrow", "from": [120, 750], "to": [450, 550], "curve": 0.25, "color": "red", "label": "Target"},
        {"type": "rect", "box": [500, 500, 700, 680], "color": "emerald", "fill": True},
        {"type": "rounded_rect", "box": [720, 500, 940, 680], "color": "pink", "corner_radius": 18},
        {"type": "circle", "x": 200, "y": 550, "radius": 80, "color": "blue"},
        {"type": "ellipse", "x": 380, "y": 200, "rx": 90, "ry": 45, "color": "purple"},
        {"type": "text", "x": 500, "y": 80, "text": "Annotated", "size": 20, "color": "white", "badge": True},
    ]
    for idx, style_name in enumerate(("glass", "paper", "sticky", "transparent", "outline")):
        draw_shapes.append(
            {
                "type": "textbox",
                "x": 40 + idx * 180,
                "y": 720,
                "width": 170,
                "title": style_name,
                "text": f"Style {style_name}\nLine 2",
                "box_style": style_name,
                "color": "navy" if style_name == "paper" else "amber",
            }
        )
    drawn, d_dr = apply_image_operations(base, [{"op": "draw", "shapes": draw_shapes}])
    assert drawn.size == base.size and d_dr == [f"draw ({len(draw_shapes)} shapes)"]
    assert not np.array_equal(np.asarray(drawn), base_arr)


@pytest.mark.asyncio
async def test_v590_image_canvas_manager_tools_vision_and_rest(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Tests ImageCanvasManager, 20-step Undo/Redo/Reset, Privacy Shield + auto-hide, 4-window cap,
    Vision-guided edit_image_window, control_image_window, Persona, and all /image-canvas REST endpoints."""
    import io
    from PIL import Image
    from jarvis_win import APP_BUILD, BUILD_NUMBER, __version__
    from jarvis_win.agent.persona import build_system_prompt
    from jarvis_win.tools import image_canvas as ic_mod
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.image_canvas import (
        MAX_CANVAS_WINDOWS,
        MAX_HISTORY_STEPS,
        ImageCanvasManager,
        image_canvas_tools,
    )

    assert __version__ == "6.11.0" and APP_BUILD == 57 and BUILD_NUMBER == 57

    def _make_jpeg(rgb: tuple[int, int, int], size: tuple[int, int] = (320, 240)) -> bytes:
        buf = io.BytesIO()
        Image.new("RGB", size, rgb).save(buf, format="JPEG", quality=92)
        return buf.getvalue()

    cam_jpg = _make_jpeg((180, 70, 50), (320, 240))
    scr_jpg = _make_jpeg((40, 120, 200), (640, 360))
    monkeypatch.setattr(ic_mod, "capture_camera_jpegs_sync", lambda sel="0", max_width=1600: [("Camera 0 (USB Cam, 320x240)", cam_jpg)])
    monkeypatch.setattr(ic_mod, "capture_monitors_jpeg_sync", lambda mon="primary", max_width=1920: [("Monitor 1 (Primary, 640x360)", scr_jpg)])
    monkeypatch.setattr(ic_mod, "get_foreground_window_title", lambda: "Visual Studio Code")

    events: list[dict] = []

    async def _emit(payload: dict) -> None:
        events.append(payload)

    mgr = ImageCanvasManager(emit_ui=_emit)
    tools = image_canvas_tools(mgr)
    assert [t.spec.name for t in tools] == [
        "capture_image_window",
        "edit_image_window",
        "control_image_window",
    ]
    cap_tool, edit_tool, ctrl_tool = tools

    store = SettingsStore(tmp_path / "v590_ic_settings.json")
    store.update({"gemini_api_key": "fake-v590-key", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v590_ic.db")

    vision_calls: list[dict] = []

    class _FakeCanvasVisionClient:
        def __init__(self, model=None, thinking=None) -> None:
            self.model = model
            self.thinking = thinking

        async def analyze_images(
            self, images, prompt, system_instruction="", max_output_tokens=2048, response_mime_type=None
        ):
            vision_calls.append(
                {
                    "model": self.model,
                    "thinking": self.thinking,
                    "max_output_tokens": max_output_tokens,
                    "response_mime_type": response_mime_type,
                    "prompt": prompt,
                }
            )
            if "Image Canvas Edit Request:" in prompt:
                return json.dumps(
                    {
                        "operations": [
                            {"op": "draw", "shapes": [{"type": "arrow", "from": [100, 100], "to": [500, 500], "color": "amber"}]},
                            {"op": "caption", "text": "Vision Edited", "position": "bottom"},
                        ]
                    }
                )
            return "A vibrant test canvas with an amber arrow and caption."

    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=lambda m=None, t=None: _FakeCanvasVisionClient(m, t),
        phone_hub=None,
        notify_ui=_emit,
        image_canvas_manager=mgr,
    )

    # 1) Capture camera + analyze_prompt
    r_cam = await cap_tool.execute(
        {"source": "camera", "camera": "0", "title": "Desk Cam", "position": "top_left", "analyze_prompt": "What do you see?"},
        ctx,
    )
    assert r_cam.success and r_cam.data is not None
    wid1 = r_cam.data["window_id"]
    assert r_cam.data["canvas"]["width"] == 320 and r_cam.data["canvas"]["height"] == 240
    assert r_cam.data["analysis"] is not None

    # 2) Screen capture automatically broadcasts image_canvas_visibility hidden=True then False when windows exist + supports region_box
    events.clear()
    r_scr = await cap_tool.execute(
        {"source": "screen", "monitor": "primary", "region_box": "[0, 0, 500, 500]", "title": "Region Shot"},
        ctx,
    )
    assert r_scr.success and r_scr.data is not None
    wid2 = r_scr.data["window_id"]
    assert r_scr.data["canvas"]["width"] == 320 and r_scr.data["canvas"]["height"] == 180
    vis_events = [e for e in events if e.get("type") == "image_canvas_visibility"]
    assert [e["hidden"] for e in vis_events] == [True, False]

    # 3) Privacy Shield blocks sensitive window capture
    monkeypatch.setattr(ic_mod, "get_foreground_window_title", lambda: "1Password - Vault")
    r_priv = await cap_tool.execute({"source": "screen"}, ctx)
    assert r_priv.success is False and "Privacy Shield" in r_priv.output
    monkeypatch.setattr(ic_mod, "get_foreground_window_title", lambda: "Visual Studio Code")

    # 4) Vision-guided edit_image_window (LOW thinking, application/json, 8192 max_output_tokens)
    vision_calls.clear()
    r_vedit = await edit_tool.execute(
        {"prompt": "Draw an arrow to the center and add a caption", "window_id": wid1, "brush": "marker"},
        ctx,
    )
    assert r_vedit.success and r_vedit.data is not None
    assert vision_calls[0]["thinking"] == "LOW"
    assert vision_calls[0]["response_mime_type"] == "application/json"
    assert vision_calls[0]["max_output_tokens"] == 8192
    assert r_vedit.data["canvas"]["can_undo"] is True

    # 5) 20-step Undo/Redo cap + Reset to Original
    orig_bytes = mgr.get_session(wid1).original.tobytes()
    for _ in range(23):
        res_step = await edit_tool.execute({"operations_json": json.dumps([{"op": "invert"}]), "window_id": wid1}, ctx)
        assert res_step.success
    assert mgr.get_session(wid1).to_meta()["undo_depth"] == MAX_HISTORY_STEPS

    r_undo = await ctrl_tool.execute({"action": "undo", "window_id": wid1}, ctx)
    assert r_undo.success and r_undo.data["canvas"]["can_redo"] is True
    r_redo = await ctrl_tool.execute({"action": "redo", "window_id": wid1}, ctx)
    assert r_redo.success and r_redo.data["canvas"]["undo_depth"] == MAX_HISTORY_STEPS
    r_reset = await ctrl_tool.execute({"action": "reset", "window_id": wid1}, ctx)
    assert r_reset.success and mgr.get_session(wid1).current.tobytes() == orig_bytes

    # 6) Move, Resize, Save PNG/JPEG to temp dir, Inspect
    r_move = await ctrl_tool.execute({"action": "move", "window_id": wid1, "position": "bottom_left"}, ctx)
    assert r_move.success and r_move.data["canvas"]["bounds"]["position"] == "bottom_left"
    r_size = await ctrl_tool.execute({"action": "resize", "window_id": wid1, "size": "large"}, ctx)
    assert r_size.success and r_size.data["canvas"]["bounds"]["width"] == 680 and r_size.data["canvas"]["bounds"]["height"] == 520

    save_target = tmp_path / "saved_canvas.png"
    r_save = await ctrl_tool.execute({"action": "save", "window_id": wid1, "filename": str(save_target)}, ctx)
    assert r_save.success and save_target.is_file() and save_target.read_bytes().startswith(b"\x89PNG")

    r_insp = await ctrl_tool.execute({"action": "inspect", "window_id": wid1, "question": "Describe edits"}, ctx)
    assert r_insp.success and "arrow" in r_insp.output.lower()

    # 7) Max 4 concurrent windows eviction
    for i in range(4):
        await cap_tool.execute({"source": "camera", "title": f"Extra {i}"}, ctx)
    assert len(mgr.list_sessions()) == MAX_CANVAS_WINDOWS
    r_close_all = await ctrl_tool.execute({"action": "close_all"}, ctx)
    assert r_close_all.success and len(mgr.list_sessions()) == 0

    # 8) FastAPI REST & WS integration + Persona + Tool Registration
    persona_txt = build_system_prompt(store.current, "CPU 12%", "Not connected.", [], [])
    assert "capture_image_window" in persona_txt and "edit_image_window" in persona_txt and "control_image_window" in persona_txt

    app = create_app(settings_store=store, db=db, enable_hardware=False)
    from jarvis_win.audio.gemini_live import CURATED_LIVE_TOOL_NAMES, MAX_LIVE_TOOLS, select_live_tools
    live_names = [sp.name for sp in select_live_tools(app.state.runtime.registry.specs())]
    assert len(CURATED_LIVE_TOOL_NAMES) <= MAX_LIVE_TOOLS
    assert len(live_names) <= MAX_LIVE_TOOLS
    for tname in ("capture_image_window", "edit_image_window", "control_image_window"):
        assert app.state.runtime.registry.get(tname) is not None
        assert tname in CURATED_LIVE_TOOL_NAMES
        assert tname in live_names

    monkeypatch.setenv("JARVIS_PICTURES_DIR", str(tmp_path / "jarvis_pics"))
    with TestClient(app) as client:
        # Capture directly via runtime manager to test all REST endpoints
        meta_rest, err_rest = await app.state.runtime.image_canvas_manager.capture(source="camera", title="REST Canvas")
        assert err_rest is None and meta_rest is not None
        rwid = meta_rest["window_id"]

        boot = client.get("/ui/bootstrap").json()
        assert len(boot["image_canvases"]) == 1 and boot["image_canvases"][0]["window_id"] == rwid

        lst = client.get("/image-canvas").json()
        assert lst["ok"] is True and len(lst["canvases"]) == 1

        png_resp = client.get(f"/image-canvas/{rwid}/image.png")
        assert png_resp.status_code == 200
        assert png_resp.headers["content-type"] == "image/png"
        assert "no-store" in png_resp.headers.get("cache-control", "")
        assert png_resp.content.startswith(b"\x89PNG")

        ed_resp = client.post(f"/image-canvas/{rwid}/edit", json={"operations": [{"op": "grayscale"}, {"op": "rotate", "degrees": 90}]}).json()
        assert ed_resp["ok"] is True and ed_resp["canvas"]["width"] == 240 and ed_resp["canvas"]["height"] == 320

        st_resp = client.post(
            f"/image-canvas/{rwid}/stroke",
            json={"points": [[100, 100], [400, 400], [700, 200]], "color": "#F0B44C", "stroke_width": 8, "brush": "marker"},
        ).json()
        assert st_resp["ok"] is True and st_resp["canvas"]["can_undo"] is True

        assert client.post(f"/image-canvas/{rwid}/undo").json()["ok"] is True
        assert client.post(f"/image-canvas/{rwid}/redo").json()["ok"] is True
        assert client.post(f"/image-canvas/{rwid}/reset").json()["ok"] is True

        rt_resp = client.post(f"/image-canvas/{rwid}/retake", json={"source": "screen"}).json()
        assert rt_resp["ok"] is True and rt_resp["canvas"]["source"] == "screen"

        sv_resp = client.post(f"/image-canvas/{rwid}/save", json={"filename": "rest_saved.png"}).json()
        assert sv_resp["ok"] is True and Path(sv_resp["path"]).is_file()

        bd_resp = client.post(f"/image-canvas/{rwid}/bounds", json={"x": 120, "y": 80, "width": 500, "height": 400, "pinned": False}).json()
        assert bd_resp["ok"] is True and bd_resp["canvas"]["bounds"]["pinned"] is False and bd_resp["canvas"]["bounds"]["width"] == 500

        cl_resp = client.post(f"/image-canvas/{rwid}/close").json()
        assert cl_resp["ok"] is True and cl_resp["closed"] == 1
        assert client.get(f"/image-canvas/{rwid}/image.png").status_code == 404
    db.close()











# ==============================================================================
# J.A.R.V.I.S. v6.0.0 (Build 39) — 5-Phase Drawing Studio Upgrade Tests
# ==============================================================================


@pytest.mark.asyncio
async def test_v600_phase1_calibration_grid_2pass_verify_supersampling_and_svg_path(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Phase 1: Calibration-Grid JPEG helper, 2-pass visual self-verification (critique & patch),
    MAX_DRAW_SHAPES=96, 2x AA supersampled vector rendering, and full Bézier svg_path."""
    import io
    from PIL import Image
    from jarvis_win.tools import drawing_primitives as dp
    from jarvis_win.tools import image_canvas as ic_mod
    from jarvis_win.tools import visual_overlay as vo_mod
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.image_canvas import (
        EditImageWindowTool,
        ImageCanvasManager,
        render_vector_layers_onto_image,
    )
    from jarvis_win.tools.visual_overlay import (
        MAX_DRAW_SHAPES,
        DrawOnScreenTool,
        VisualOverlayManager,
        _build_marker_artist_prompt,
    )

    assert MAX_DRAW_SHAPES == 96
    assert dp.MAX_DRAW_SHAPES == 96

    # 1) Calibration grid JPEG helper
    base_img = Image.new("RGB", (640, 480), (24, 34, 52))
    buf = io.BytesIO()
    base_img.save(buf, format="JPEG", quality=92)
    orig_jpg = buf.getvalue()

    gridded_jpg = dp.overlay_calibration_grid_jpeg(orig_jpg)
    assert gridded_jpg != orig_jpg
    g_img = Image.open(io.BytesIO(gridded_jpg))
    assert g_img.size == (640, 480)
    # Confirm grid & top-edge ticks modified pixels without crashing
    assert g_img.tobytes() != Image.open(io.BytesIO(orig_jpg)).tobytes()
    # Non-image mock bytes pass through untouched
    assert dp.overlay_calibration_grid_jpeg(b"not-a-jpeg") == b"not-a-jpeg"

    # 2) should_verify_drawing trigger logic
    assert dp.should_verify_drawing("Circle button", "simple", True, "fast", 1) is True
    assert dp.should_verify_drawing("Draw a portrait hat", "frontier", False, "deep", 12) is False
    assert dp.should_verify_drawing("Quick mark", "complex", None, "fast", 1) is True
    assert dp.should_verify_drawing("Quick mark", "auto", None, "deep", 1) is True
    assert dp.should_verify_drawing("Quick mark", "auto", None, "fast", 5) is True
    assert dp.should_verify_drawing("Draw a top hat on the portrait", "auto", None, "fast", 1) is True
    assert dp.should_verify_drawing("Circle the button", "auto", None, "fast", 1) is False

    # 3) Marker artist prompt limits & grid instructions
    prompt_str = _build_marker_artist_prompt("Draw a crown", "marker", has_screenshots=True)
    assert "1 to 48 shapes" in prompt_str
    assert "up to 32 points" in prompt_str
    assert "calibration grid" in prompt_str.lower()

    # 4) 2x AA vector supersampling + full Bézier svg_path (M/m, L/l, H/h, V/v, Q/q, T/t, C/c, S/s, Z/z)
    full_bezier_d = (
        "M 100 100 L 220 120 l 40 30 H 360 h 40 V 240 v 30 "
        "Q 450 180 520 260 T 640 240 "
        "C 680 140 760 140 800 240 S 880 340 900 280 "
        "c -20 60 -80 80 -140 60 s -90 -20 -120 40 q -60 40 -120 0 t -100 -20 Z"
    )
    subpaths = dp.parse_svg_path_to_subpaths(full_bezier_d, 640.0, 480.0)
    assert len(subpaths) == 1 and subpaths[0][1] is True and len(subpaths[0][0]) > 40

    rendered, drawn_n = render_vector_layers_onto_image(
        base_img,
        [
            {
                "id": "bezier_ribbon",
                "type": "svg_path",
                "d": full_bezier_d,
                "brush": "marker",
                "color": "cyan",
                "stroke_width": 6,
                "fill": True,
            }
        ],
    )
    assert drawn_n == 1
    assert rendered.size == base_img.size
    assert rendered.tobytes() != base_img.tobytes()

    # 5) 2-Pass visual self-verification on BOTH draw_on_screen AND edit_image_window
    store = SettingsStore(tmp_path / "v600_p1_settings.json")
    store.update({"gemini_api_key": "fake-v600-key", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v600_p1.db")

    calls: list[dict] = []

    class _VerifyVisionClient:
        def __init__(self, model=None, thinking=None) -> None:
            self.model = model
            self.thinking = thinking

        async def analyze_images(self, images, prompt, system_instruction="", max_output_tokens=4096, response_mime_type=None):
            calls.append(
                {
                    "model": self.model,
                    "thinking": self.thinking,
                    "max_output_tokens": max_output_tokens,
                    "response_mime_type": response_mime_type,
                    "prompt": prompt,
                }
            )
            if "Visual Self-Verification Pass (Pass 2)" in prompt:
                return json.dumps(
                    {
                        "ok": False,
                        "issues": "Hat sits 40 units too low",
                        "patches": [
                            {"action": "move", "shape_id": "top_hat_brim", "dx": 15, "dy": -40},
                            {"action": "restyle", "shape_id": "top_hat_brim", "color": "amber"},
                        ],
                    }
                )
            if "Image Canvas Edit Request:" in prompt:
                return json.dumps(
                    {
                        "operations": [
                            {
                                "op": "draw",
                                "shapes": [
                                    {
                                        "id": "top_hat_brim",
                                        "type": "rect",
                                        "x": 400,
                                        "y": 300,
                                        "width": 200,
                                        "height": 40,
                                        "color": "red",
                                    }
                                ],
                            }
                        ]
                    }
                )
            return json.dumps(
                {
                    "monitor_number": 1,
                    "title": "Portrait Hat",
                    "shapes": [
                        {
                            "id": "top_hat_brim",
                            "type": "rect",
                            "x": 400,
                            "y": 300,
                            "width": 200,
                            "height": 40,
                            "color": "red",
                        }
                    ],
                }
            )

    vm = VisualOverlayManager()
    cm = ImageCanvasManager()
    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=lambda m=None, t=None: _VerifyVisionClient(m, t),
        phone_hub=None,
        image_canvas_manager=cm,
    )
    monkeypatch.setattr(vo_mod, "get_foreground_window_title", lambda: "Photos")
    monkeypatch.setattr(
        vo_mod,
        "capture_monitors_jpeg_sync",
        lambda monitor="all", max_width=1600: [("Monitor 1 (Primary, 640x480)", orig_jpg)],
    )
    monkeypatch.setattr(vo_mod, "resolve_monitor_index_sync", lambda m: 1)

    draw_tool = DrawOnScreenTool(vm)
    r_screen = await draw_tool.execute({"prompt": "Draw a top hat on the portrait", "duration_sec": 0}, ctx)
    assert r_screen.success and r_screen.data is not None
    assert r_screen.data["refining_in_background"] is True
    assert r_screen.data["overlay"]["streaming_status"] == "refining"
    # Wait for non-blocking background Pass 2 critic to complete & patch in place
    await vm.wait_for_bg_refine()
    # Pass 2 critic ran on gemini-4-hydrogen LOW with JSON MIME & 4096 max_output_tokens
    assert len(calls) == 2
    assert calls[1]["model"] == "gemini-4-hydrogen"
    assert calls[1]["thinking"] == "LOW"
    assert calls[1]["response_mime_type"] == "application/json"
    assert calls[1]["max_output_tokens"] == 4096
    # Verify patch was applied cleanly in place and streaming_status cleared
    refined_ov = vm.get_latest_draw_overlay(r_screen.data["overlay"]["id"])
    assert refined_ov is not None and refined_ov["streaming_status"] == ""
    hat_shape = refined_ov["shapes"][0]
    assert hat_shape["id"] == "top_hat_brim"
    assert hat_shape["x"] == 415.0 and hat_shape["y"] == 260.0 and hat_shape["color"] == "amber"
    assert "top_hat_brim" in r_screen.output

    # Same non-blocking 2-pass verification in edit_image_window
    calls.clear()
    meta_c = await cm.create_from_image(base_img, title="Verify Canvas")
    edit_tool = EditImageWindowTool(cm)
    r_canvas = await edit_tool.execute(
        {"prompt": "Draw a top hat on the portrait", "window_id": meta_c["window_id"]},
        ctx,
    )
    assert r_canvas.success and r_canvas.data is not None
    assert r_canvas.data["refining_in_background"] is True
    assert r_canvas.data["canvas"]["streaming_status"] == "refining"
    await cm.wait_for_bg_refine()
    assert len(calls) == 2
    sess_after = cm.get_session(meta_c["window_id"])
    assert sess_after is not None and sess_after.streaming_status == ""
    v_layers = sess_after.vector_layers
    assert len(v_layers) == 1
    assert v_layers[0]["id"] == "top_hat_brim"
    assert v_layers[0]["x"] == 415.0 and v_layers[0]["y"] == 260.0 and v_layers[0]["color"] == "amber"

    vm.stop()
    cm.stop()
    db.close()


@pytest.mark.asyncio
async def test_v600_phase2_non_destructive_layers_semantic_ids_and_modify_drawing(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Phase 2: Deterministic semantic IDs, non-destructive (raster_base + vector_layers) undo/redo,
    VisualOverlayManager undo/redo/pin/60s default, ModifyDrawingTool (all actions + promote_to_window),
    and CURATED_LIVE_TOOL_NAMES <= MAX_LIVE_TOOLS."""
    import io
    from PIL import Image
    from jarvis_win.audio.gemini_live import CURATED_LIVE_TOOL_NAMES, MAX_LIVE_TOOLS, select_live_tools
    from jarvis_win.tools import visual_overlay as vo_mod
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.image_canvas import ImageCanvasManager
    from jarvis_win.tools.visual_overlay import (
        DEFAULT_DRAW_DURATION_SEC,
        DrawOnScreenTool,
        ModifyDrawingTool,
        VisualOverlayManager,
        parse_draw_shapes,
    )

    assert DEFAULT_DRAW_DURATION_SEC == 60.0
    assert "modify_drawing" in CURATED_LIVE_TOOL_NAMES
    assert len(CURATED_LIVE_TOOL_NAMES) <= MAX_LIVE_TOOLS

    # 1) Deterministic unique semantic IDs
    parsed = parse_draw_shapes(
        [
            {"type": "rect", "x": 100, "y": 100, "width": 120, "height": 60, "label": "Top Hat Brim"},
            {"type": "arrow", "from": [100, 200], "to": [300, 200]},
            {"type": "arrow", "from": [120, 240], "to": [320, 240]},
            {"type": "textbox", "x": 500, "y": 100, "title": "Summary", "text": "Key points"},
        ]
    )
    assert [s["id"] for s in parsed] == ["top_hat_brim", "arrow_1", "arrow_2", "note_summary"]

    # 2) Non-destructive ImageCanvasSession: vector_layers + raster auto-flatten + undo/redo preservation
    cm = ImageCanvasManager()
    base_img = Image.new("RGB", (400, 300), (20, 30, 45))
    meta = await cm.create_from_image(base_img, title="Layered Studio")
    wid = meta["window_id"]

    m1, applied1, err1 = await cm.apply_operations(
        wid,
        [{"op": "draw", "shapes": [{"id": "focus_ring", "type": "circle", "x": 200, "y": 200, "radius": 60, "color": "cyan"}]}],
    )
    assert err1 is None and m1 is not None and m1["vector_count"] == 1
    assert m1["vector_layers"][0]["id"] == "focus_ring"
    # raster_base remains clean original, while current has rendered vector layer!
    sess = cm.get_session(wid)
    assert sess is not None
    assert sess.raster_base.tobytes() == sess.original.tobytes()
    assert sess.current.tobytes() != sess.original.tobytes()

    # Raster op auto-flattens vector_layers into raster_base
    m2, _, err2 = await cm.apply_operations(wid, [{"op": "rotate", "degrees": 90}])
    assert err2 is None and m2 is not None and m2["vector_count"] == 0 and m2["width"] == 300 and m2["height"] == 400

    # Undo restores BOTH prior raster_base AND live vector_layers!
    ok_u, m_u, _ = await cm.undo(wid)
    assert ok_u and m_u is not None and m_u["vector_count"] == 1 and m_u["width"] == 400
    assert m_u["vector_layers"][0]["id"] == "focus_ring"

    # Redo returns to flattened rotated state
    ok_r, m_r, _ = await cm.redo(wid)
    assert ok_r and m_r is not None and m_r["vector_count"] == 0 and m_r["width"] == 300
    await cm.undo(wid)  # back to vector layer state

    # 3) Screen VisualOverlayManager default 60s, pin/unpin, undo/redo & ModifyDrawingTool
    vm = VisualOverlayManager()
    draw_tool = DrawOnScreenTool(vm)
    mod_tool = ModifyDrawingTool(vm, cm)

    store = SettingsStore(tmp_path / "v600_p2_settings.json")
    db = JarvisDatabase(tmp_path / "v600_p2.db")
    ctx = ToolContext(settings_store=store, db=db, gemini_factory=lambda *a, **kw: None, phone_hub=None, image_canvas_manager=cm)

    r_draw = await draw_tool.execute(
        {
            "shapes_json": json.dumps(
                [
                    {"id": "hero_box", "type": "rect", "x": 200, "y": 200, "width": 160, "height": 90, "color": "cyan"},
                    {"id": "step_arrow", "type": "arrow", "from": [100, 100], "to": [200, 200], "color": "amber"},
                ]
            ),
        },
        ctx,
    )
    assert r_draw.success and r_draw.data is not None
    ov = r_draw.data["overlay"]
    assert ov["duration_sec"] == 60.0 and ov["pinned"] is False

    # Pin -> duration_sec becomes 0.0; Unpin -> duration_sec returns to 60.0
    r_pin = await mod_tool.execute({"action": "pin", "target": "screen"}, ctx)
    assert r_pin.success and r_pin.data["overlay"]["duration_sec"] == 0.0 and r_pin.data["overlay"]["pinned"] is True
    r_unpin = await mod_tool.execute({"action": "unpin", "target": "screen"}, ctx)
    assert r_unpin.success and r_unpin.data["overlay"]["duration_sec"] == 60.0 and r_unpin.data["overlay"]["pinned"] is False

    # List shapes, move, restyle, delete, add, undo, redo on screen
    r_list = await mod_tool.execute({"action": "list_shapes", "target": "screen"}, ctx)
    assert r_list.success and "hero_box" in r_list.output and "step_arrow" in r_list.output

    r_mv = await mod_tool.execute({"action": "move", "target": "screen", "shape_id": "hero_box", "dx": 50, "dy": -30}, ctx)
    assert r_mv.success and r_mv.data["overlay"]["shapes"][0]["x"] == 250.0 and r_mv.data["overlay"]["shapes"][0]["y"] == 170.0

    r_re = await mod_tool.execute(
        {"action": "restyle", "target": "screen", "shape_id": "hero_box", "color": "emerald", "opacity": 0.7, "rotation": 15},
        ctx,
    )
    assert r_re.success
    hb = r_re.data["overlay"]["shapes"][0]
    assert hb["color"] == "emerald" and hb["opacity"] == 0.7 and hb["rotation"] == 15.0

    r_del = await mod_tool.execute({"action": "delete", "target": "screen", "shape_id": "step_arrow"}, ctx)
    assert r_del.success and len(r_del.data["overlay"]["shapes"]) == 1

    r_add = await mod_tool.execute(
        {"action": "add", "target": "screen", "shapes_json": json.dumps([{"type": "star", "x": 600, "y": 400, "radius": 50}])},
        ctx,
    )
    assert r_add.success and len(r_add.data["overlay"]["shapes"]) == 2

    r_u = await mod_tool.execute({"action": "undo", "target": "screen"}, ctx)
    assert r_u.success and len(vm.get_latest_draw_overlay()["shapes"]) == 1
    r_rd = await mod_tool.execute({"action": "redo", "target": "screen"}, ctx)
    assert r_rd.success and len(vm.get_latest_draw_overlay()["shapes"]) == 2

    # Move & restyle on image_window target via ModifyDrawingTool
    r_cmv = await mod_tool.execute(
        {"action": "move", "target": "image_window", "window_id": wid, "shape_id": "focus_ring", "dx": 40, "dy": 25},
        ctx,
    )
    assert r_cmv.success and r_cmv.data["canvas"]["vector_layers"][0]["x"] == 240.0

    # promote_to_window: captures screen + migrates shapes as live vector_layers + dismisses screen overlay!
    buf = io.BytesIO()
    Image.new("RGB", (640, 360), (45, 70, 95)).save(buf, format="JPEG", quality=90)
    scr_jpg = buf.getvalue()
    monkeypatch.setattr(vo_mod, "get_foreground_window_title", lambda: "Code")
    monkeypatch.setattr(
        vo_mod,
        "capture_monitors_jpeg_sync",
        lambda monitor="all", max_width=1600: [("Monitor 1 (Primary, 640x360)", scr_jpg)],
    )
    r_prom = await mod_tool.execute({"action": "promote_to_window"}, ctx)
    assert r_prom.success and r_prom.data is not None and r_prom.data["promoted"] is True
    prom_canvas = r_prom.data["canvas"]
    assert prom_canvas["vector_count"] == 2
    assert vm.get_latest_draw_overlay() is None  # static screen overlay cleanly dismissed!

    # Verify runtime registration & select_live_tools
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    live_names = [sp.name for sp in select_live_tools(app.state.runtime.registry.specs())]
    assert app.state.runtime.registry.get("modify_drawing") is not None
    assert "modify_drawing" in live_names
    assert len(live_names) <= MAX_LIVE_TOOLS

    vm.stop()
    cm.stop()
    db.close()


@pytest.mark.asyncio
async def test_v600_phase3_brushes_primitives_and_styling() -> None:
    """Phase 3: All 8 studio brushes (incl. pencil, airbrush, calligraphy, eraser),
    all new primitives (callout, polygon, star, bracket/brace, badge_icon),
    styling (opacity, rotation, fill_gradient, shadow, arrow_head), and tapered ribbons."""
    from PIL import Image
    from jarvis_win.tools.drawing_primitives import VALID_BRUSHES, build_tapered_ribbon_polygon
    from jarvis_win.tools.image_canvas import ImageCanvasManager, apply_image_operations
    from jarvis_win.tools.visual_overlay import parse_draw_shapes

    assert VALID_BRUSHES == ("marker", "highlighter", "pen", "neon", "pencil", "airbrush", "calligraphy", "eraser")

    # Tapered freehand ribbon polygon has smooth tapering at ends + angled calligraphy width modulation
    pts = [(100.0 + i * 25.0, 200.0 + (i % 3) * 15.0) for i in range(12)]
    rib_marker = build_tapered_ribbon_polygon(pts, 12.0, taper_fraction=0.12)
    rib_callig = build_tapered_ribbon_polygon(pts, 12.0, taper_fraction=0.12, calligraphy_angle_deg=38.0)
    assert len(rib_marker) == len(pts) * 2
    assert len(rib_callig) == len(pts) * 2

    all_phase3_shapes = [
        {
            "id": "pencil_stroke",
            "type": "freehand",
            "brush": "pencil",
            "points": [[60, 80], [160, 110], [260, 90], [340, 120]],
            "color": "white",
            "stroke_width": 5,
            "opacity": 0.85,
        },
        {
            "id": "airbrush_cloud",
            "type": "freehand",
            "brush": "airbrush",
            "points": [[120, 220], [220, 200], [320, 220]],
            "color": "cyan",
            "stroke_width": 24,
            "opacity": 0.65,
        },
        {
            "id": "callig_swash",
            "type": "freehand",
            "brush": "calligraphy",
            "points": [[80, 320], [180, 280], [280, 340], [380, 290]],
            "color": "amber",
            "stroke_width": 11,
            "shadow": True,
        },
        {
            "id": "speech_callout",
            "type": "callout",
            "x": 450,
            "y": 60,
            "width": 260,
            "height": 110,
            "tail": [380, 210],
            "text": "Speech bubble!",
            "bubble_style": "speech",
            "color": "cyan",
            "shadow": True,
        },
        {
            "id": "thought_callout",
            "type": "callout",
            "x": 660,
            "y": 210,
            "width": 240,
            "height": 100,
            "tail": [580, 360],
            "text": "Thinking...",
            "bubble_style": "thought",
            "color": "pink",
        },
        {
            "id": "hex_poly",
            "type": "polygon",
            "x": 200,
            "y": 540,
            "radius": 70,
            "sides": 6,
            "color": "emerald",
            "fill_gradient": ["#34D399", "#38BDF8"],
            "rotation": 25,
        },
        {
            "id": "gold_star",
            "type": "star",
            "x": 420,
            "y": 540,
            "radius": 72,
            "inner_radius": 30,
            "sides": 5,
            "color": "amber",
            "fill_gradient": {"from": "amber", "to": "red", "type": "radial", "angle": 0},
            "shadow": True,
        },
        {
            "id": "curly_brace",
            "type": "bracket",
            "from": [560, 440],
            "to": [560, 660],
            "style": "curly",
            "side": "left",
            "color": "amber",
            "label": "Group A",
        },
        {
            "id": "square_bracket",
            "type": "bracket",
            "from": [640, 440],
            "to": [640, 660],
            "style": "square",
            "side": "right",
            "color": "cyan",
        },
        {"id": "stamp_ok", "type": "badge_icon", "icon": "check", "x": 140, "y": 760, "size": 30, "color": "emerald"},
        {"id": "stamp_x", "type": "badge_icon", "icon": "cross", "x": 240, "y": 760, "size": 30, "color": "red"},
        {"id": "stamp_warn", "type": "badge_icon", "icon": "warning", "x": 340, "y": 760, "size": 30, "color": "yellow"},
        {"id": "stamp_star", "type": "badge_icon", "icon": "star", "x": 440, "y": 760, "size": 30, "color": "amber"},
        {"id": "stamp_pin", "type": "badge_icon", "icon": "pin", "x": 540, "y": 760, "size": 30, "color": "pink"},
        {"id": "stamp_num", "type": "badge_icon", "icon": "3", "x": 640, "y": 760, "size": 30, "color": "cyan"},
        {"id": "dbl_arrow", "type": "arrow", "from": [120, 880], "to": [360, 880], "arrow_head": "double", "color": "amber"},
        {"id": "hollow_arrow", "type": "arrow", "from": [420, 880], "to": [620, 880], "arrow_head": "hollow", "color": "cyan"},
        {"id": "dot_arrow", "type": "arrow", "from": [680, 880], "to": [880, 880], "arrow_head": "dot", "color": "emerald"},
    ]

    # Verify visual_overlay normalization preserves every primitive & styling field
    norm_screen = parse_draw_shapes(all_phase3_shapes)
    assert len(norm_screen) == len(all_phase3_shapes)
    by_id = {s["id"]: s for s in norm_screen}
    assert by_id["pencil_stroke"]["brush"] == "pencil" and by_id["pencil_stroke"]["opacity"] == 0.85
    assert by_id["airbrush_cloud"]["brush"] == "airbrush"
    assert by_id["callig_swash"]["brush"] == "calligraphy" and by_id["callig_swash"]["shadow"] is True
    assert by_id["speech_callout"]["bubble_style"] == "speech" and by_id["thought_callout"]["bubble_style"] == "thought"
    assert by_id["hex_poly"]["rotation"] == 25.0 and by_id["hex_poly"]["fill_gradient"]["type"] == "linear"
    assert by_id["gold_star"]["fill_gradient"]["type"] == "radial"
    assert by_id["curly_brace"]["style"] == "curly" and by_id["square_bracket"]["style"] == "square"
    assert by_id["stamp_num"]["icon"] == "3"
    assert by_id["dbl_arrow"]["arrow_head"] == "double"
    assert by_id["hollow_arrow"]["arrow_head"] == "hollow"
    assert by_id["dot_arrow"]["arrow_head"] == "dot"

    # Verify image_canvas renders all shapes cleanly onto an image
    base = Image.new("RGB", (600, 600), (14, 18, 28))
    edited, applied = apply_image_operations(base, [{"op": "draw", "shapes": all_phase3_shapes}])
    assert applied == [f"draw ({len(all_phase3_shapes)} shapes)"]
    assert edited.tobytes() != base.tobytes()

    # Verify eraser brush removes intersecting vector shapes on ImageCanvasManager
    cm = ImageCanvasManager()
    meta = await cm.create_from_image(base, title="Eraser Test")
    wid = meta["window_id"]
    await cm.add_shape(wid, {"id": "erase_me", "type": "circle", "x": 500, "y": 500, "radius": 60, "color": "red"})
    assert cm.get_session(wid).to_meta()["vector_count"] == 1
    meta_er, err_er = await cm.apply_stroke(wid, [[490, 490], [510, 510]], brush="eraser", stroke_width=24)
    assert err_er is None and meta_er is not None and meta_er["vector_count"] == 0
    cm.stop()


@pytest.mark.asyncio
async def test_v600_phase4_ai_paint_and_token_pricing(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Phase 4: Gemini native multimodal edit_image_with_ai (model cascade, cache, usageMetadata),
    token_usage image model pricing (0.50, 30.00, 0.05), and edit_image_window ai_paint + undo/redo."""
    import base64
    import io
    from PIL import Image
    import httpx
    from jarvis_win.agent import gemini_client as gc_mod
    from jarvis_win.agent.gemini_client import GeminiClient
    from jarvis_win.agent.token_usage import (
        register_token_usage_sink,
        resolve_model_pricing_usd,
        unregister_token_usage_sink,
    )
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.image_canvas import EditImageWindowTool, ImageCanvasManager

    # 1) Token pricing for image generation models
    for m in ("gemini-3.1-flash-image-preview", "gemini-2.5-flash-image", "gemini-2.0-flash-preview-image-generation"):
        assert resolve_model_pricing_usd(m) == (0.50, 30.00, 0.05)

    # 2) Mock GeminiClient.edit_image_with_ai (first model 404 -> cascades to second & caches)
    painted_img = Image.new("RGB", (320, 240), (220, 120, 40))
    p_buf = io.BytesIO()
    painted_img.save(p_buf, format="PNG")
    painted_png = p_buf.getvalue()
    painted_b64 = base64.b64encode(painted_png).decode("ascii")

    posted_urls: list[str] = []
    posted_bodies: list[dict] = []

    class _FakeResp:
        def __init__(self, status_code: int, payload: dict) -> None:
            self.status_code = status_code
            self._payload = payload
            self.text = json.dumps(payload)

        def json(self) -> dict:
            return self._payload

    class _FakeAsyncClient:
        def __init__(self, *a, **kw) -> None:
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *a):
            return False

        async def post(self, url: str, json: dict | None = None):
            posted_urls.append(url)
            posted_bodies.append(json or {})
            if "gemini-3.1-flash-image-preview" in url:
                return _FakeResp(404, {"error": {"message": "Model not found"}})
            return _FakeResp(
                200,
                {
                    "candidates": [
                        {
                            "content": {
                                "parts": [
                                    {"text": "Painted in vibrant watercolor."},
                                    {"inlineData": {"mimeType": "image/png", "data": painted_b64}},
                                ]
                            }
                        }
                    ],
                    "usageMetadata": {
                        "promptTokenCount": 500,
                        "candidatesTokenCount": 1200,
                        "totalTokenCount": 1700,
                    },
                },
            )

    monkeypatch.setattr(gc_mod, "_CACHED_AI_IMAGE_MODEL", None)
    monkeypatch.setattr(httpx, "AsyncClient", _FakeAsyncClient)

    usage_events: list[dict] = []
    prev_sink = register_token_usage_sink(lambda ev: usage_events.append(ev))
    try:
        client = GeminiClient(api_key="fake-paint-key")
        orig_img = Image.new("RGB", (320, 240), (30, 50, 90))
        o_buf = io.BytesIO()
        orig_img.save(o_buf, format="JPEG", quality=90)
        orig_jpg = o_buf.getvalue()

        img_out, note, model_used = await client.edit_image_with_ai(
            orig_jpg, "Repaint as a warm sunset watercolor", aspect_ratio="4:3"
        )
        assert img_out == painted_png
        assert "watercolor" in note.lower()
        assert model_used == "gemini-2.5-flash-image"
        assert gc_mod._CACHED_AI_IMAGE_MODEL == "gemini-2.5-flash-image"
        assert posted_bodies[-1]["generationConfig"]["responseModalities"] == ["TEXT", "IMAGE"]
        assert posted_bodies[-1]["generationConfig"]["imageConfig"]["aspectRatio"] == "4:3"
        assert len(usage_events) == 1
        assert usage_events[0]["model"] == "gemini-2.5-flash-image"
        assert usage_events[0]["cost_usd"] > 0.0

        # 3) edit_image_window mode='auto' painterly prompt + op='ai_paint' + Undo/Redo back to vector layer
        cm = ImageCanvasManager()
        meta = await cm.create_from_image(
            orig_img,
            vector_layers=[{"id": "sketch_line", "type": "line", "from": [50, 50], "to": [250, 250], "color": "amber"}],
            title="AI Paint Canvas",
        )
        wid = meta["window_id"]
        store = SettingsStore(tmp_path / "v600_p4_settings.json")
        store.update({"gemini_api_key": "fake-paint-key"})
        db = JarvisDatabase(tmp_path / "v600_p4.db")
        ctx = ToolContext(
            settings_store=store,
            db=db,
            gemini_factory=lambda *a, **kw: GeminiClient(api_key="fake-paint-key"),
            phone_hub=None,
            image_canvas_manager=cm,
        )
        edit_tool = EditImageWindowTool(cm)

        # Auto-detected painterly prompt
        r_paint = await edit_tool.execute(
            {"prompt": "Turn this sketch into a photorealistic oil painting", "window_id": wid},
            ctx,
        )
        assert r_paint.success and r_paint.data is not None and r_paint.data["ai_paint"] is True
        assert r_paint.data["canvas"]["vector_count"] == 0
        assert r_paint.data["canvas"]["can_undo"] is True

        # Undo restores previous vector layer!
        ok_u, meta_u, _ = await cm.undo(wid)
        assert ok_u and meta_u is not None and meta_u["vector_count"] == 1
        assert meta_u["vector_layers"][0]["id"] == "sketch_line"

        # Explicit operations_json `op: "ai_paint"` also works
        r_op_paint = await edit_tool.execute(
            {"operations_json": json.dumps([{"op": "ai_paint", "prompt": "Add dramatic neon lighting"}]), "window_id": wid},
            ctx,
        )
        assert r_op_paint.success and "ai_paint" in (r_op_paint.data or {}).get("applied", [])

        cm.stop()
        db.close()
    finally:
        unregister_token_usage_sink(usage_events.append)  # type: ignore[arg-type]
        register_token_usage_sink(prev_sink)


@pytest.mark.asyncio
async def test_v600_phase5_rest_endpoints_persona_and_version(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Phase 5: All new REST endpoints (/image-canvas/{id}/shape, /modify-shape, /original.png;
    /visual-overlay/{id}/pin, /undo, /redo, /stroke, /promote-to-window), persona guidance,
    and v6.0.0 build 39."""
    import io
    from PIL import Image
    from jarvis_win import APP_BUILD, BUILD_NUMBER, __version__
    from jarvis_win.agent.persona import build_system_prompt
    from jarvis_win.tools import image_canvas as ic_mod
    from jarvis_win.tools import visual_overlay as vo_mod

    assert __version__ == "6.11.0" and APP_BUILD == 57 and BUILD_NUMBER == 57

    store = SettingsStore(tmp_path / "v600_p5_settings.json")
    store.update({"tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v600_p5.db")

    persona = build_system_prompt(store.current, "CPU 10%", "Not connected.", [], [])
    assert "modify_drawing" in persona
    assert "ai_paint" in persona
    assert "self-verification" in persona.lower()
    assert "co-drawing" in persona.lower()

    buf = io.BytesIO()
    Image.new("RGB", (480, 320), (35, 65, 110)).save(buf, format="JPEG", quality=90)
    fake_jpg = buf.getvalue()
    monkeypatch.setattr(ic_mod, "capture_camera_jpegs_sync", lambda sel="0", max_width=1600: [("Camera 0", fake_jpg)])
    monkeypatch.setattr(vo_mod, "get_foreground_window_title", lambda: "Desktop")
    monkeypatch.setattr(
        vo_mod,
        "capture_monitors_jpeg_sync",
        lambda monitor="all", max_width=1600: [("Monitor 1 (Primary, 480x320)", fake_jpg)],
    )

    app = create_app(settings_store=store, db=db, enable_hardware=False)
    with TestClient(app) as client:
        # 1) Image Canvas new REST endpoints
        meta, err = await app.state.runtime.image_canvas_manager.capture(source="camera", title="Studio REST")
        assert err is None and meta is not None
        wid = meta["window_id"]

        orig_resp = client.get(f"/image-canvas/{wid}/original.png")
        assert orig_resp.status_code == 200
        assert orig_resp.headers["content-type"] == "image/png"
        assert orig_resp.content.startswith(b"\x89PNG")

        sh_resp = client.post(
            f"/image-canvas/{wid}/shape",
            json={
                "shape": {
                    "id": "user_callout",
                    "type": "callout",
                    "x": 120,
                    "y": 100,
                    "width": 220,
                    "height": 90,
                    "tail": [320, 240],
                    "text": "Hello Studio",
                    "color": "cyan",
                }
            },
        )
        assert sh_resp.status_code == 200 and sh_resp.json()["canvas"]["vector_count"] == 1

        mv_resp = client.post(
            f"/image-canvas/{wid}/modify-shape",
            json={"action": "move", "shape_id": "user_callout", "dx": 30, "dy": 20},
        )
        assert mv_resp.status_code == 200
        assert mv_resp.json()["canvas"]["vector_layers"][0]["x"] == 150.0

        er_resp = client.post(
            f"/image-canvas/{wid}/modify-shape",
            json={"action": "erase", "x": 200, "y": 160, "radius": 40},
        )
        assert er_resp.status_code == 200 and er_resp.json()["canvas"]["vector_count"] == 0

        # 2) Visual Overlay new REST endpoints (stroke, pin, undo, redo, promote-to-window)
        st_resp = client.post(
            "/visual-overlay/stroke",
            json={"points": [[100, 100], [220, 180], [340, 140]], "color": "#F0B44C", "brush": "calligraphy"},
        )
        assert st_resp.status_code == 200 and st_resp.json()["ok"] is True
        oid = st_resp.json()["overlay"]["id"]

        pin_resp = client.post(f"/visual-overlay/{oid}/pin", json={"pinned": False})
        assert pin_resp.status_code == 200 and pin_resp.json()["overlay"]["pinned"] is False
        pin_resp2 = client.post(f"/visual-overlay/{oid}/pin", json={"pinned": True})
        assert pin_resp2.status_code == 200 and pin_resp2.json()["overlay"]["duration_sec"] == 0.0

        undo_resp = client.post("/visual-overlay/undo")
        assert undo_resp.status_code == 200 and undo_resp.json()["ok"] is True
        redo_resp = client.post("/visual-overlay/redo")
        assert redo_resp.status_code == 200 and redo_resp.json()["ok"] is True

        prom_resp = client.post("/visual-overlay/promote-to-window", json={})
        assert prom_resp.status_code == 200 and prom_resp.json()["ok"] is True
        assert prom_resp.json()["canvas"]["vector_count"] >= 1
        assert client.get("/ui/visuals").json()["items"] == []
    db.close()


@pytest.mark.asyncio
async def test_v610_modify_drawing_scale_all_batch_refine_inspect_and_restore(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """v6.1.0 Part 1: scale (single & 'all'), move/restyle 'all', atomic batch + undo,
    Vision-guided refine & inspect on screen & image canvas, and restore after dismiss/expiry/close."""
    import io
    import json
    from PIL import Image
    from jarvis_win.tools import image_canvas as ic_mod
    from jarvis_win.tools import visual_overlay as vo_mod
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.drawing_primitives import apply_shape_patches, compute_shape_bbox_norm
    from jarvis_win.tools.image_canvas import ImageCanvasManager
    from jarvis_win.tools.visual_overlay import (
        VALID_MODIFY_ACTIONS,
        ModifyDrawingTool,
        VisualOverlayManager,
        _normalize_single_shape,
    )

    for act in ("refine", "inspect", "scale", "batch", "restore"):
        assert act in VALID_MODIFY_ACTIONS

    # 1) Unit test apply_shape_patches: single scale, group scale ('all'), group move ('all'), group restyle ('all')
    base_shapes = [
        {"id": "box_a", "type": "rect", "x": 200.0, "y": 200.0, "width": 100.0, "height": 100.0, "color": "amber"},
        {"id": "dot_b", "type": "circle", "x": 500.0, "y": 250.0, "rx": 50.0, "ry": 50.0, "radius": 50.0, "color": "cyan"},
        {"id": "path_c", "type": "svg_path", "d": "M 200 400 L 400 400", "color": "emerald"},
    ]
    scaled_single, ap1 = apply_shape_patches(
        base_shapes,
        [{"op": "scale", "shape_id": "box_a", "scale_factor": 1.5}],
        normalize_fn=lambda item, idx: _normalize_single_shape(item, stagger_index=idx),
    )
    assert ap1 and "scale" in ap1[0]
    assert scaled_single[0]["width"] == 150.0 and scaled_single[0]["height"] == 150.0
    assert scaled_single[0]["x"] == 175.0 and scaled_single[0]["y"] == 175.0  # centered at (250,250)

    scaled_all, ap2 = apply_shape_patches(
        base_shapes,
        [{"op": "scale", "shape_id": "all", "scale_factor": 1.25}],
        normalize_fn=lambda item, idx: _normalize_single_shape(item, stagger_index=idx),
    )
    assert any("all 3 shapes" in s for s in ap2)
    assert scaled_all[0]["width"] == 125.0
    assert scaled_all[1]["rx"] == 62.5
    assert scaled_all[2]["d"] != base_shapes[2]["d"]
    for sh in scaled_all:
        bb = compute_shape_bbox_norm(sh)
        assert bb is not None and 0.0 <= bb[0] <= bb[2] <= 1000.0 and 0.0 <= bb[1] <= bb[3] <= 1000.0

    moved_restyle_all, ap3 = apply_shape_patches(
        base_shapes,
        [
            {"op": "move", "shape_id": "all", "dx": 40, "dy": -20},
            {"op": "restyle", "shape_id": "all", "color": "pink", "opacity": 0.8},
        ],
        normalize_fn=lambda item, idx: _normalize_single_shape(item, stagger_index=idx),
    )
    assert len(ap3) == 2
    assert moved_restyle_all[0]["x"] == 240.0 and moved_restyle_all[0]["y"] == 180.0
    assert moved_restyle_all[1]["x"] == 540.0 and moved_restyle_all[1]["y"] == 230.0
    assert all(s["color"] == "pink" and s["opacity"] == 0.8 for s in moved_restyle_all)

    # 2) Full ModifyDrawingTool test (screen + image_window): scale, batch, refine, inspect, restore
    store = SettingsStore(tmp_path / "v610_draw_settings.json")
    store.update({"gemini_api_key": "fake-key", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v610_draw.db")
    vm = VisualOverlayManager()
    cm = ImageCanvasManager()

    buf = io.BytesIO()
    Image.new("RGB", (640, 400), (24, 34, 52)).save(buf, format="JPEG", quality=90)
    fake_jpg = buf.getvalue()
    monkeypatch.setattr(vo_mod, "get_foreground_window_title", lambda: "Desktop")
    monkeypatch.setattr(
        vo_mod,
        "capture_monitors_jpeg_sync",
        lambda monitor="all", max_width=1600: [("Monitor 1 (Primary, 640x400)", fake_jpg)],
    )
    monkeypatch.setattr(ic_mod, "capture_camera_jpegs_sync", lambda sel="0", max_width=1600: [("Camera 0", fake_jpg)])

    vision_calls: list[dict[str, Any]] = []

    class _FakeVisionClient:
        async def analyze_images(
            self,
            images,
            prompt,
            system_instruction="",
            max_output_tokens=2048,
            response_mime_type=None,
        ):
            vision_calls.append(
                {
                    "n_images": len(images),
                    "prompt": prompt,
                    "max_output_tokens": max_output_tokens,
                    "response_mime_type": response_mime_type,
                }
            )
            if response_mime_type == "application/json":
                return json.dumps(
                    {
                        "summary": "Shifted and enlarged drawing cleanly",
                        "patches": [
                            {"op": "move", "shape_id": "all", "dx": 25, "dy": -10},
                            {"op": "restyle", "shape_id": "all", "color": "emerald"},
                        ],
                    }
                )
            return "Alignment looks clean: box_a is centered and well contrasted."

    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=lambda *a, **kw: _FakeVisionClient(),
        phone_hub=None,
        image_canvas_manager=cm,
    )
    tool = ModifyDrawingTool(vm, cm)

    # Show screen draw overlay
    ov = await vm.show(
        {
            "kind": "draw",
            "title": "Test Sketch",
            "shapes": [
                {"id": "hat_brim", "type": "rect", "x": 300, "y": 200, "width": 140, "height": 40, "color": "amber"},
                {"id": "hat_top", "type": "rect", "x": 330, "y": 120, "width": 80, "height": 80, "color": "amber"},
            ],
            "duration_sec": 60.0,
        },
        replace=True,
    )
    assert len(ov["shapes"]) == 2

    # Scale whole screen drawing
    r_sc = await tool.execute({"action": "scale", "target": "screen", "shape_id": "all", "scale_factor": 1.2}, ctx)
    assert r_sc.success is True
    assert r_sc.data["overlay"]["shapes"][0]["width"] == 168.0

    # Atomic batch on screen drawing + single undo reverts whole batch
    r_batch = await tool.execute(
        {
            "action": "batch",
            "target": "screen",
            "patches_json": json.dumps(
                [
                    {"op": "restyle", "shape_id": "all", "color": "cyan"},
                    {"op": "add", "shape": {"id": "star_badge", "type": "badge_icon", "icon": "star", "x": 460, "y": 140}},
                ]
            ),
        },
        ctx,
    )
    assert r_batch.success is True
    assert len(r_batch.data["overlay"]["shapes"]) == 3
    assert r_batch.data["overlay"]["shapes"][0]["color"] == "cyan"

    r_undo = await tool.execute({"action": "undo", "target": "screen"}, ctx)
    assert r_undo.success is True
    cur_ov = vm.get_latest_draw_overlay()
    assert cur_ov is not None and len(cur_ov["shapes"]) == 2 and cur_ov["shapes"][0]["color"] == "amber"

    # Vision-guided refine on screen drawing
    r_ref = await tool.execute(
        {"action": "refine", "target": "screen", "prompt": "Shift slightly right and make emerald"},
        ctx,
    )
    assert r_ref.success is True
    assert r_ref.data["overlay"]["shapes"][0]["color"] == "emerald"
    assert vision_calls[-1]["n_images"] == 1
    assert vision_calls[-1]["response_mime_type"] == "application/json"
    assert vision_calls[-1]["max_output_tokens"] == 2048

    # Vision-guided inspect on screen drawing
    r_insp = await tool.execute(
        {"action": "inspect", "target": "screen", "question": "Is the hat aligned?"},
        ctx,
    )
    assert r_insp.success is True
    assert "Alignment looks clean" in r_insp.output

    # Dismiss screen drawing -> archive -> restore!
    await vm.dismiss()
    assert vm.get_latest_draw_overlay() is None
    assert vm.has_archived_drawing is True
    r_rest = await tool.execute({"action": "restore", "target": "screen"}, ctx)
    assert r_rest.success is True
    restored_ov = vm.get_latest_draw_overlay()
    assert restored_ov is not None and len(restored_ov["shapes"]) == 2

    # Verify expiry also archives screen drawing
    await vm.show(
        {
            "kind": "draw",
            "title": "Short TTL",
            "shapes": [{"id": "exp_circle", "type": "circle", "x": 400, "y": 400, "radius": 40, "color": "red"}],
            "duration_sec": 0.02,
        },
        replace=True,
    )
    await asyncio.sleep(0.06)
    assert vm.get_latest_draw_overlay() is None
    restored_exp = await vm.restore_last_drawing()
    assert restored_exp is not None and restored_exp["shapes"][0]["id"] == "exp_circle"

    # 3) Floating Image Canvas: rendered_image, batch, refine, inspect, close -> restore intact!
    meta_c, err_c = await cm.capture(source="camera", title="Portrait Studio")
    assert err_c is None and meta_c is not None
    cwid = meta_c["window_id"]
    await cm.add_shape(
        cwid,
        {"id": "crown_1", "type": "polygon", "x": 300, "y": 180, "radius": 50, "sides": 5, "color": "amber"},
    )
    sess = cm.get_session(cwid)
    assert sess is not None and sess.rendered_image().size == (640, 400)

    r_cref = await tool.execute(
        {"action": "refine", "target": "image_window", "window_id": cwid, "prompt": "Move right and make green"},
        ctx,
    )
    assert r_cref.success is True
    assert r_cref.data["canvas"]["vector_layers"][0]["color"] == "emerald"

    r_cinsp = await tool.execute(
        {"action": "inspect", "target": "image_window", "window_id": cwid, "question": "Check the crown"},
        ctx,
    )
    assert r_cinsp.success is True and "Alignment looks clean" in r_cinsp.output

    # Close canvas and restore with vector_layers & raster_base intact!
    closed_n = await cm.close(cwid)
    assert closed_n == 1 and cm.get_session(cwid) is None and cm.has_closed_snapshot is True
    r_crest = await tool.execute({"action": "restore", "target": "image_window"}, ctx)
    assert r_crest.success is True
    assert r_crest.data["canvas"]["vector_count"] == 1
    assert r_crest.data["canvas"]["vector_layers"][0]["id"] == "crown_1"
    assert r_crest.data["canvas"]["width"] == 640 and r_crest.data["canvas"]["height"] == 400

    vm.stop()
    cm.stop()
    db.close()


@pytest.mark.asyncio
async def test_v610_web_app_presets_sanitization_tools_and_rest(tmp_path: Path) -> None:
    """v6.1.0 Part 2: 10 offline presets + config injection, CSP sanitization,
    open_web_app_window & control_web_app_window, REST endpoints, Live cap <= 40, and persona."""
    import json
    from jarvis_win import APP_BUILD, BUILD_NUMBER, __version__
    from jarvis_win.agent.persona import build_system_prompt
    from jarvis_win.audio.gemini_live import CURATED_LIVE_TOOL_NAMES, MAX_LIVE_TOOLS, select_live_tools
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.web_app_presets import (
        VALID_WEB_APP_PRESETS,
        WEB_APP_CSP,
        WEB_APP_PRESET_CATALOG,
        render_preset_html,
        resolve_preset_key,
    )
    from jarvis_win.tools.web_app_window import (
        ControlWebAppWindowTool,
        OpenWebAppWindowTool,
        WebAppWindowManager,
        sanitize_web_app_html,
        wrap_sandboxed_web_app_html,
    )

    assert __version__ == "6.11.0" and APP_BUILD == 57 and BUILD_NUMBER == 57

    # 1) All 10 built-in presets + aliases + config injection + CSP
    assert len(WEB_APP_PRESET_CATALOG) == 10
    assert set(VALID_WEB_APP_PRESETS) == {
        "dice",
        "stopwatch",
        "timer",
        "pomodoro",
        "calculator",
        "counter",
        "coin_flip",
        "unit_converter",
        "metronome",
        "notepad",
    }
    assert resolve_preset_key("d20") == "dice"
    assert resolve_preset_key("Stoppuhr") == "stopwatch"
    assert resolve_preset_key("spin_wheel") == "coin_flip"
    assert resolve_preset_key("todo") == "notepad"

    for pid in VALID_WEB_APP_PRESETS:
        html = render_preset_html(pid, config={"test_flag": True}, accent_hex="#7DD3FC")
        assert "<!DOCTYPE html>" in html
        assert WEB_APP_CSP in html
        assert "--accent:#7DD3FC" in html
        assert 'window.__JARVIS_CONFIG__={"test_flag":true}' in html

    # 2) HTML sanitization blocks unsafe tags & enforces strict offline CSP
    dirty = (
        '```html\n<meta http-equiv="refresh" content="0;url=https://evil.test">'
        '<base href="https://evil.test/"><iframe src="https://evil.test">bad</iframe>'
        '<object data="x"></object><embed src="y"><div>Safe App</div>\n```'
    )
    cleaned = sanitize_web_app_html(dirty)
    assert "<iframe" not in cleaned.lower()
    assert "<object" not in cleaned.lower()
    assert "<embed" not in cleaned.lower()
    assert "<base" not in cleaned.lower()
    assert "refresh" not in cleaned.lower()
    assert "<div>Safe App</div>" in cleaned

    wrapped = wrap_sandboxed_web_app_html(dirty, accent_hex="#F0B44C")
    assert WEB_APP_CSP in wrapped
    assert "<div>Safe App</div>" in wrapped
    assert "--accent:#F0B44C" in wrapped

    # 3) Tools: open_web_app_window & control_web_app_window
    store = SettingsStore(tmp_path / "v610_wa_settings.json")
    store.update({"gemini_api_key": "fake-key", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v610_wa.db")
    events: list[dict[str, Any]] = []

    async def _emit(ev: dict[str, Any]) -> None:
        events.append(ev)

    wm = WebAppWindowManager(emit_ui=_emit)
    open_tool = OpenWebAppWindowTool(wm)
    ctrl_tool = ControlWebAppWindowTool(wm)

    ai_prompts: list[str] = []

    class _FakeAppGenClient:
        async def analyze_images(
            self,
            images,
            prompt,
            system_instruction="",
            max_output_tokens=2048,
            response_mime_type=None,
        ):
            ai_prompts.append(prompt)
            assert max_output_tokens >= 8192
            if "Modify the following" in prompt:
                return json.dumps({"title": "Chess Clock v2", "html": "<div><h1>Chess Clock v2</h1></div>"})
            return json.dumps({"title": "Chess Clock", "width": 410, "height": 340, "html": "<div><h1>Chess Clock</h1></div>"})

    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=lambda *a, **kw: _FakeAppGenClient(),
        phone_hub=None,
        web_app_manager=wm,
    )

    # Open preset with config_json
    r_pre = await open_tool.execute(
        {"preset": "dice", "config_json": '{"sides":20,"count":2,"auto_roll":true}', "position": "bottom_right"},
        ctx,
    )
    assert r_pre.success is True
    wid1 = r_pre.data["window_id"]
    assert r_pre.data["app"]["preset_id"] == "dice"
    assert '"sides":20' in (wm.get_html(wid1) or "")

    # Open custom AI mini-app via prompt
    r_ai = await open_tool.execute({"prompt": "Create a chess clock for two players"}, ctx)
    assert r_ai.success is True
    wid2 = r_ai.data["window_id"]
    assert r_ai.data["app"]["title"] == "Chess Clock"
    assert "Chess Clock</h1>" in (wm.get_html(wid2) or "")

    # Open direct HTML mini-app
    r_html = await open_tool.execute({"html": "<section>Direct Mini App</section>", "title": "Direct"}, ctx)
    assert r_html.success is True
    wid3 = r_html.data["window_id"]
    assert "Direct Mini App" in (wm.get_html(wid3) or "")

    # Control actions: update (AI), undo, move, resize, switch_preset, reload, list, close, close_all
    r_upd = await ctrl_tool.execute({"action": "update", "window_id": wid2, "prompt": "Add increment timer"}, ctx)
    assert r_upd.success is True and r_upd.data["app"]["title"] == "Chess Clock v2"
    assert r_upd.data["app"]["can_undo"] is True

    r_un = await ctrl_tool.execute({"action": "undo", "window_id": wid2}, ctx)
    assert r_un.success is True and r_un.data["app"]["title"] == "Chess Clock"

    r_mv = await ctrl_tool.execute({"action": "move", "window_id": wid1, "position": "top_left"}, ctx)
    assert r_mv.success is True and r_mv.data["app"]["bounds"]["position"] == "top_left"

    r_sz = await ctrl_tool.execute({"action": "resize", "window_id": wid1, "size": "large"}, ctx)
    assert r_sz.success is True and r_sz.data["app"]["bounds"]["width"] == 560

    r_sw = await ctrl_tool.execute(
        {"action": "switch_preset", "window_id": wid1, "preset": "timer", "config_json": '{"minutes":3}'},
        ctx,
    )
    assert r_sw.success is True and r_sw.data["app"]["preset_id"] == "timer"

    rev_before = r_sw.data["app"]["revision"]
    r_rl = await ctrl_tool.execute({"action": "reload", "window_id": wid1}, ctx)
    assert r_rl.success is True and r_rl.data["app"]["revision"] == rev_before + 1

    r_ls = await ctrl_tool.execute({"action": "list"}, ctx)
    assert r_ls.success is True and len(r_ls.data["apps"]) == 3

    r_cl = await ctrl_tool.execute({"action": "close", "window_id": wid3}, ctx)
    assert r_cl.success is True and r_cl.data["closed"] == 1

    r_ca = await ctrl_tool.execute({"action": "close_all"}, ctx)
    assert r_ca.success is True and r_ca.data["closed"] == 2
    assert wm.list_sessions() == []

    # 4) FastAPI REST endpoints + Live curation <= 40 + Persona doctrine
    assert "open_web_app_window" in CURATED_LIVE_TOOL_NAMES
    assert "control_web_app_window" in CURATED_LIVE_TOOL_NAMES
    assert len(CURATED_LIVE_TOOL_NAMES) <= MAX_LIVE_TOOLS

    persona = build_system_prompt(store.current, "CPU 12%", "Not connected.", [], [])
    for kw in (
        "open_web_app_window",
        "control_web_app_window",
        "dice",
        "stopwatch",
        "pomodoro",
        "metronome",
        "refine",
        "restore",
        "shape_id='all'",
    ):
        assert kw in persona, f"Missing '{kw}' in system prompt"

    app = create_app(settings_store=store, db=db, enable_hardware=False)
    with TestClient(app) as client:
        rt = app.state.runtime
        assert rt.registry.get("open_web_app_window") is not None
        assert rt.registry.get("control_web_app_window") is not None
        live_names = [sp.name for sp in select_live_tools(rt.registry.specs())]
        assert len(live_names) <= MAX_LIVE_TOOLS
        assert "open_web_app_window" in live_names
        assert "control_web_app_window" in live_names

        meta_r, err_r = await rt.web_app_manager.open_preset("pomodoro", config={"focus_min": 30})
        assert err_r is None and meta_r is not None
        rwid = meta_r["window_id"]

        boot = client.get("/ui/bootstrap").json()
        assert isinstance(boot.get("web_apps"), list) and len(boot["web_apps"]) == 1

        list_resp = client.get("/web-app")
        assert list_resp.status_code == 200
        lbody = list_resp.json()
        assert len(lbody["apps"]) == 1 and len(lbody["presets"]) == 10

        html_resp = client.get(f"/web-app/{rwid}/html")
        assert html_resp.status_code == 200
        assert "text/html" in html_resp.headers["content-type"]
        assert html_resp.headers.get("cache-control") == "no-store"
        assert WEB_APP_CSP in html_resp.text

        pre_resp = client.post(f"/web-app/{rwid}/preset", json={"preset": "calculator"})
        assert pre_resp.status_code == 200
        assert pre_resp.json()["app"]["preset_id"] == "calculator"
        assert pre_resp.json()["app"]["can_undo"] is True

        undo_resp = client.post(f"/web-app/{rwid}/undo")
        assert undo_resp.status_code == 200
        assert undo_resp.json()["app"]["preset_id"] == "pomodoro"

        rel_resp = client.post(f"/web-app/{rwid}/reload")
        assert rel_resp.status_code == 200

        bnd_resp = client.post(
            f"/web-app/{rwid}/bounds",
            json={"x": 120, "y": 90, "width": 440, "height": 500, "pinned": False, "broadcast": True},
        )
        assert bnd_resp.status_code == 200
        assert bnd_resp.json()["app"]["bounds"]["width"] == 440
        assert bnd_resp.json()["app"]["bounds"]["pinned"] is False

        cls_resp = client.post(f"/web-app/{rwid}/close")
        assert cls_resp.status_code == 200 and cls_resp.json()["closed"] == 1
        assert client.get(f"/web-app/{rwid}/html").status_code == 404

    wm.stop()
    db.close()


@pytest.mark.asyncio
async def test_v620_smart_notes_db_crdt_mirror_and_undo(tmp_path: Path) -> None:
    """v6.2.0 Part 1: SQLite notes CRUD, CRDT export/merge LWW + tombstones, settings split,
    20-step undo/redo, active working note continuity, checkbox toggle, and local .md YAML mirror."""
    from jarvis_win import APP_BUILD, BUILD_NUMBER, __version__
    from jarvis_win.config import GLOBAL_CONFIG_KEYS
    from jarvis_win.tools.notes import MAX_NOTE_UNDO_STEPS, NotesManager

    assert __version__ == "6.11.0" and APP_BUILD == 57 and BUILD_NUMBER == 57
    assert MAX_NOTE_UNDO_STEPS == 20
    assert "notes_auto_show_window" in GLOBAL_CONFIG_KEYS
    assert "notes_mirror_dir" not in GLOBAL_CONFIG_KEYS

    store = SettingsStore(tmp_path / "v620_notes_settings.json")
    assert store.current.notes_auto_show_window is True
    assert store.current.notes_mirror_dir == ""

    db_a = JarvisDatabase(tmp_path / "v620_a.db")
    db_b = JarvisDatabase(tmp_path / "v620_b.db")

    # 1) SQLite notes CRUD + exact/substring title lookup + ordering + search
    n1 = db_a.upsert_note(
        note_id="note_phys",
        title="Physics Lecture",
        content_md="## Kinematics\n- [ ] Review Newton's laws\n- F = m * a",
        notebook="Study",
        tags=["physics", "exam"],
        pinned=False,
        updated_at_ms=1_000_000,
        created_at_ms=900_000,
    )
    n2 = db_a.upsert_note(
        note_id="note_pin",
        title="Daily Focus",
        content_md="- Ship v6.2.0 Smart Notes",
        notebook="Work",
        tags="work,priority",
        pinned=True,
        updated_at_ms=950_000,
        created_at_ms=950_000,
    )
    assert n1["note_id"] == "note_phys" and n1["tags"] == ["physics", "exam"]
    assert n2["pinned"] == 1 and n2["tags"] == ["work", "priority"]

    listed = db_a.list_notes()
    assert [n["note_id"] for n in listed] == ["note_pin", "note_phys"]  # pinned DESC first
    assert db_a.find_note_by_title("physics lecture")["note_id"] == "note_phys"
    assert db_a.find_note_by_title("Physics")["note_id"] == "note_phys"
    assert [n["note_id"] for n in db_a.search_notes("Newton")] == ["note_phys"]
    assert [n["note_id"] for n in db_a.search_notes("Study")] == ["note_phys"]

    # 2) CRDT export_sync_snapshot exact wire keys + merge_sync_snapshot LWW & tombstones
    snap_a = db_a.export_sync_snapshot()
    assert "notes" in snap_a and len(snap_a["notes"]) == 2
    expected_keys = {
        "note_id",
        "title",
        "notebook",
        "tags_json",
        "content_md",
        "pinned",
        "archived",
        "deleted",
        "source_context",
        "created_at_ms",
        "updated_at_ms",
    }
    for row in snap_a["notes"]:
        assert set(row.keys()) == expected_keys
        assert row["pinned"] in (0, 1) and row["archived"] in (0, 1) and row["deleted"] in (0, 1)

    res_merge = db_b.merge_sync_snapshot(snap_a)
    assert res_merge["notes"] == 2
    assert db_b.get_note("note_phys")["title"] == "Physics Lecture"

    # Stale update rejected; newer update with `tags` list wins
    stale = db_b.merge_sync_snapshot(
        {
            "notes": [
                {
                    "note_id": "note_phys",
                    "title": "Stale Title",
                    "content_md": "old",
                    "tags": ["stale"],
                    "updated_at_ms": 999_999,
                }
            ]
        }
    )
    assert stale["notes"] == 0
    assert db_b.get_note("note_phys")["title"] == "Physics Lecture"

    newer = db_b.merge_sync_snapshot(
        {
            "notes": [
                {
                    "note_id": "note_phys",
                    "title": "Physics Lecture Updated",
                    "content_md": "Updated body",
                    "notebook": "University",
                    "tags": ["physics", "updated"],
                    "pinned": 1,
                    "updated_at_ms": 2_000_000,
                }
            ]
        }
    )
    assert newer["notes"] == 1
    got_b = db_b.get_note("note_phys")
    assert got_b["title"] == "Physics Lecture Updated"
    assert got_b["tags"] == ["physics", "updated"]
    assert got_b["pinned"] == 1

    # Soft-delete tombstone syncs cleanly
    assert db_b.delete_note("note_pin", updated_at_ms=3_000_000) is True
    assert db_b.get_note("note_pin") is None
    res_tomb = db_a.merge_sync_snapshot(db_b.export_sync_snapshot())
    assert res_tomb["notes"] >= 1
    assert db_a.get_note("note_pin") is None

    # 3) NotesManager: zero unsolicited files when mirror_dir is empty; mirroring + rename + tombstone delete
    ui_events: list[dict] = []
    sync_calls: list[int] = []

    async def _emit(ev: dict) -> None:
        ui_events.append(ev)

    async def _push_sync() -> None:
        sync_calls.append(1)

    mgr = NotesManager(db=db_a, settings_store=store, emit_ui=_emit, push_mesh_sync=_push_sync)
    mirror_dir = tmp_path / "obsidian_vault"
    mirror_dir.mkdir()

    # Empty mirror_dir -> zero files written
    c0 = await mgr.create_note("Scratchpad", "- [ ] Buy milk\n- [ ] Charge battery", notebook="Inbox", tags=["todo"])
    assert list(mirror_dir.glob("*.md")) == []
    assert mgr.active_note_id == c0["note_id"]

    # Configure local mirror dir -> YAML frontmatter .md written
    store.update({"notes_mirror_dir": str(mirror_dir)})
    toggled = await mgr.toggle_checkbox(c0["note_id"], 0)
    assert toggled is not None
    assert toggled["content_md"].splitlines()[0] == "- [x] Buy milk"
    assert mgr.can_undo(c0["note_id"]) is True
    assert any(ev.get("type") == "notes_updated" for ev in ui_events)
    assert len(sync_calls) >= 2

    md_files = list(mirror_dir.glob("*.md"))
    assert len(md_files) == 1
    md_txt = md_files[0].read_text(encoding="utf-8")
    assert md_txt.startswith("---\n")
    assert f"id: {c0['note_id']}" in md_txt
    assert 'title: "Scratchpad"' in md_txt
    assert 'notebook: "Inbox"' in md_txt
    assert "- [x] Buy milk" in md_txt

    # Rename removes old file and writes new slug
    await mgr.update_note(c0["note_id"], title="Grocery Checklist", push_undo=True)
    md_files_renamed = [p.name for p in mirror_dir.glob("*.md")]
    assert md_files_renamed == ["Grocery-Checklist.md"]

    # 4) 20-step Undo/Redo cap & full round-trip
    for idx in range(25):
        await mgr.update_note(c0["note_id"], content_md=f"Step {idx}", push_undo=True)
    assert mgr.undo_depth(c0["note_id"]) == 20
    ok_u, u_note, _ = await mgr.undo(c0["note_id"])
    assert ok_u is True and u_note is not None and u_note["content_md"] == "Step 23"
    assert mgr.can_redo(c0["note_id"]) is True
    ok_r, r_note, _ = await mgr.redo(c0["note_id"])
    assert ok_r is True and r_note is not None and r_note["content_md"] == "Step 24"

    # Delete removes mirrored file cleanly
    ok_del, _ = await mgr.delete_note(c0["note_id"])
    assert ok_del is True
    assert list(mirror_dir.glob("*.md")) == []

    db_a.close()
    db_b.close()


@pytest.mark.asyncio
async def test_v620_smart_notes_tools_capture_adapt_rest_and_live(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """v6.2.0 Part 2: take_note (create/append/adapt/replace, screen+PrivacyShield, camera,
    clipboard, last_reply), manage_notes (all actions), FastAPI REST routes, Live cap <= 40, Persona."""
    import io
    import json
    from PIL import Image
    from jarvis_win import APP_BUILD, BUILD_NUMBER, __version__
    from jarvis_win.agent.persona import build_system_prompt
    from jarvis_win.audio.gemini_live import CURATED_LIVE_TOOL_NAMES, MAX_LIVE_TOOLS, select_live_tools
    from jarvis_win.tools import notes as notes_mod
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.notes import NotesManager, notes_tools

    assert __version__ == "6.11.0" and APP_BUILD == 57 and BUILD_NUMBER == 57

    store = SettingsStore(tmp_path / "v620_tools_settings.json")
    store.update({"gemini_api_key": "test-key-v620", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v620_tools.db")

    ui_events: list[dict] = []

    async def _emit(ev: dict) -> None:
        ui_events.append(ev)

    mgr = NotesManager(db=db, settings_store=store, emit_ui=_emit)
    t_list = notes_tools(mgr)
    by_name = {t.spec.name: t for t in t_list}
    take_tool = by_name["take_note"]
    manage_tool = by_name["manage_notes"]

    def _make_jpg() -> bytes:
        buf = io.BytesIO()
        Image.new("RGB", (160, 90), (20, 30, 40)).save(buf, format="JPEG")
        return buf.getvalue()

    class FakeGemini:
        def __init__(self) -> None:
            self.vision_calls: list[dict] = []
            self.think_calls: list[dict] = []

        async def analyze_images(self, images, prompt, system_instruction="", max_output_tokens=2048, **kw):
            self.vision_calls.append({"images": images, "prompt": prompt, "max_output_tokens": max_output_tokens})
            if "Camera" in str(images[0][0]):
                return json.dumps(
                    {
                        "title": "Whiteboard Architecture",
                        "markdown": "## System Diagram\n- API Gateway -> Worker Queue\n- Redis cache TTL 60s",
                        "change_summary": "Captured 2 whiteboard points from camera",
                        "tags": ["architecture", "whiteboard"],
                    }
                )
            return json.dumps(
                {
                    "title": "Quantum Slides",
                    "markdown": "## Key Facts\n- Wave-particle duality\n- Heisenberg uncertainty principle",
                    "change_summary": "Added 2 key points from screen",
                    "tags": ["physics", "quantum"],
                }
            )

        async def deep_think(self, task, images=None, system_instruction="", max_output_tokens=4096):
            self.think_calls.append({"task": task, "max_output_tokens": max_output_tokens})
            return json.dumps(
                {
                    "markdown": "## Checklist\n- [x] Done task\n- [ ] Pending task\n\n## Key Facts\n- Wave-particle duality\n- Energy quantized: E = h * f",
                    "change_summary": "Merged Planck formula while preserving checklist",
                }
            )

    fake_gem = FakeGemini()

    class FakeOrch:
        last_assistant_reply = "The boiling point of water at 1 atm is 100 degrees Celsius."
        _history: list = []

    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=lambda **kw: fake_gem,
        phone_hub=None,
        notify_ui=_emit,
        orchestrator=FakeOrch(),
        notes_manager=mgr,
    )

    # 1) take_note: create -> append (active working note) -> adapt -> replace
    r_create = await take_tool.execute(
        {
            "mode": "create",
            "source": "text",
            "title": "Physics Notes",
            "notebook": "Study",
            "tags": "physics,exam",
            "format_style": "checklist",
            "content": "Done task\nPending task",
        },
        ctx,
    )
    assert r_create.success is True and r_create.data["window_open"] is True
    nid = r_create.data["note"]["note_id"]
    assert "- [ ] Done task" in r_create.data["note"]["content_md"]
    await mgr.toggle_checkbox(nid, 0)  # Mark Done task [x]

    r_append = await take_tool.execute(
        {
            "mode": "append",
            "source": "text",
            "content": "Wave-particle duality",
            "format_style": "bullets",
        },
        ctx,
    )
    assert r_append.success is True
    assert r_append.data["note"]["note_id"] == nid  # active working note continuity!
    assert "- Wave-particle duality" in r_append.data["note"]["content_md"]

    r_adapt = await take_tool.execute(
        {
            "mode": "adapt",
            "source": "text",
            "content": "Add Planck energy equation E = h * f",
            "format_style": "study_notes",
        },
        ctx,
    )
    assert r_adapt.success is True and len(fake_gem.think_calls) == 1
    assert fake_gem.think_calls[0]["max_output_tokens"] == 4096
    assert "- [x] Done task" in r_adapt.data["note"]["content_md"]
    assert "E = h * f" in r_adapt.data["note"]["content_md"]

    r_replace = await take_tool.execute(
        {"mode": "replace", "source": "text", "note_id": nid, "content": "Fresh summary line"},
        ctx,
    )
    assert r_replace.success is True and "Fresh summary line" in r_replace.data["note"]["content_md"]
    assert "Done task" not in r_replace.data["note"]["content_md"]

    # 2) source='screen' (Privacy Shield + window visibility toggle + Vision capture)
    monkeypatch.setattr(notes_mod, "get_foreground_window_title", lambda: "1Password Vault")
    r_shield = await take_tool.execute({"source": "screen", "mode": "create"}, ctx)
    assert r_shield.success is False and "Privacy Shield" in r_shield.output

    monkeypatch.setattr(notes_mod, "get_foreground_window_title", lambda: "Physics Lecture PDF")
    monkeypatch.setattr(
        notes_mod, "capture_monitors_jpeg_sync", lambda mon="all", mw=1440: [("Monitor 1 (Primary)", _make_jpg())]
    )
    ui_events.clear()
    r_screen = await take_tool.execute(
        {"source": "screen", "mode": "create", "content": "Extract key physics facts"},
        ctx,
    )
    assert r_screen.success is True
    assert r_screen.data["note"]["title"] == "Quantum Slides"
    assert "Heisenberg" in r_screen.data["note"]["content_md"]
    vis_events = [e for e in ui_events if e.get("type") == "notes_window_visibility"]
    assert [e["hidden"] for e in vis_events] == [True, False]

    # 3) source='camera'
    monkeypatch.setattr(
        notes_mod, "capture_camera_jpegs_sync", lambda cam="0", mw=1280: [("Camera 0 (Webcam)", _make_jpg())]
    )
    r_cam = await take_tool.execute({"source": "camera", "mode": "create"}, ctx)
    assert r_cam.success is True and r_cam.data["note"]["title"] == "Whiteboard Architecture"

    # 4) source='clipboard' & source='last_reply'
    monkeypatch.setattr(notes_mod, "get_windows_clipboard_sync", lambda: "Clipboard snippet: 42 km/h")
    r_clip = await take_tool.execute({"source": "clipboard", "mode": "create", "title": "Clip Note"}, ctx)
    assert r_clip.success is True and "42 km/h" in r_clip.data["note"]["content_md"]

    r_reply = await take_tool.execute({"source": "last_reply", "mode": "create", "title": "Water Fact"}, ctx)
    assert r_reply.success is True and "100 degrees Celsius" in r_reply.data["note"]["content_md"]

    # 5) manage_notes (search, read, list, undo, redo, rename, pin, unpin, export, delete, open, close_window)
    r_list = await manage_tool.execute({"action": "list"}, ctx)
    assert r_list.success is True and len(r_list.data["notes"]) >= 5

    r_search = await manage_tool.execute({"action": "search", "query": "Heisenberg"}, ctx)
    assert r_search.success is True and any(n["title"] == "Quantum Slides" for n in r_search.data["notes"])

    r_read = await manage_tool.execute({"action": "read", "title": "Quantum Slides"}, ctx)
    assert r_read.success is True and "Wave-particle duality" in r_read.output

    r_ren = await manage_tool.execute({"action": "rename", "title": "Water Fact", "new_title": "Boiling Point"}, ctx)
    assert r_ren.success is True and r_ren.data["note"]["title"] == "Boiling Point"

    r_undo = await manage_tool.execute({"action": "undo", "note_id": r_ren.data["note"]["note_id"]}, ctx)
    assert r_undo.success is True and r_undo.data["note"]["title"] == "Water Fact"

    r_redo = await manage_tool.execute({"action": "redo", "note_id": r_ren.data["note"]["note_id"]}, ctx)
    assert r_redo.success is True and r_redo.data["note"]["title"] == "Boiling Point"

    r_pin = await manage_tool.execute({"action": "pin", "title": "Boiling Point"}, ctx)
    assert r_pin.success is True and r_pin.data["note"]["pinned"] == 1
    r_unpin = await manage_tool.execute({"action": "unpin", "title": "Boiling Point"}, ctx)
    assert r_unpin.success is True and r_unpin.data["note"]["pinned"] == 0

    export_file = tmp_path / "exported_notes" / "boiling.md"
    r_exp = await manage_tool.execute(
        {"action": "export", "title": "Boiling Point", "export_path": str(export_file)}, ctx
    )
    assert r_exp.success is True and export_file.exists()
    assert "100 degrees Celsius" in export_file.read_text(encoding="utf-8")

    r_open = await manage_tool.execute(
        {"action": "open", "title": "Boiling Point", "position": "bottom_right", "width": 460, "height": 520}, ctx
    )
    assert r_open.success is True and mgr.window_open is True and mgr.window_bounds["width"] == 460

    r_cls = await manage_tool.execute({"action": "close_window"}, ctx)
    assert r_cls.success is True and mgr.window_open is False

    r_del = await manage_tool.execute({"action": "delete", "title": "Boiling Point"}, ctx)
    assert r_del.success is True and db.find_note_by_title("Boiling Point") is None

    # 6) Live tool cap <= 40 + Persona Doctrine #14 EN/DE + FastAPI REST endpoints
    assert "take_note" in CURATED_LIVE_TOOL_NAMES
    assert "manage_notes" in CURATED_LIVE_TOOL_NAMES
    assert len(CURATED_LIVE_TOOL_NAMES) <= MAX_LIVE_TOOLS

    persona = build_system_prompt(store.current, "CPU 12%", "Not connected.", [], [])
    for kw in (
        "take_note",
        "manage_notes",
        "Note down the most important facts from my screen",
        "Notiere dir die wichtigsten Fakten von meinem Bildschirm",
        "Add this to my notes",
        "Adapt the notes to include this",
        "remember_fact",
    ):
        assert kw in persona, f"Missing '{kw}' in system prompt"

    monkeypatch.setenv("JARVIS_NOTES_EXPORT_DIR", str(tmp_path / "rest_exports"))
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    with TestClient(app) as client:
        rt = app.state.runtime
        assert rt.registry.get("take_note") is not None
        assert rt.registry.get("manage_notes") is not None
        live_names = [sp.name for sp in select_live_tools(rt.registry.specs())]
        assert len(live_names) <= MAX_LIVE_TOOLS
        assert "take_note" in live_names and "manage_notes" in live_names

        boot = client.get("/ui/bootstrap").json()
        assert "notes" in boot and "notes_state" in boot

        cr = client.post(
            "/notes",
            json={
                "title": "REST Checklist",
                "content_md": "- [ ] Item A\n- [ ] Item B",
                "notebook": "Work",
                "tags": ["rest", "test"],
                "open_window": True,
            },
        )
        assert cr.status_code == 200 and cr.json()["ok"] is True
        rnid = cr.json()["note"]["note_id"]

        ls = client.get("/notes").json()
        assert ls["ok"] is True and any(n["note_id"] == rnid for n in ls["notes"])
        assert ls["window_open"] is True

        up = client.put(f"/notes/{rnid}", json={"title": "REST Checklist v2", "pinned": True})
        assert up.status_code == 200 and up.json()["note"]["title"] == "REST Checklist v2"

        tg = client.post(f"/notes/{rnid}/toggle-checkbox", json={"line_index": 0})
        assert tg.status_code == 200 and "- [x] Item A" in tg.json()["note"]["content_md"]
        assert tg.json()["state"]["can_undo"] is True

        un = client.post(f"/notes/{rnid}/undo")
        assert un.status_code == 200 and "- [ ] Item A" in un.json()["note"]["content_md"]

        re_resp = client.post(f"/notes/{rnid}/redo")
        assert re_resp.status_code == 200 and "- [x] Item A" in re_resp.json()["note"]["content_md"]

        ex = client.post(f"/notes/{rnid}/export", json={})
        assert ex.status_code == 200 and Path(ex.json()["path"]).exists()

        ow = client.post(f"/notes/{rnid}/open-window", json={"position": "center", "width": 500, "height": 540})
        assert ow.status_code == 200 and ow.json()["state"]["bounds"]["width"] == 500

        bn = client.post("/notes-window/bounds", json={"x": 80, "y": 60, "width": 440, "height": 480, "pinned": False})
        assert bn.status_code == 200 and bn.json()["bounds"]["pinned"] is False

        cl = client.post("/notes-window/close")
        assert cl.status_code == 200 and cl.json()["window_open"] is False

        dl = client.delete(f"/notes/{rnid}")
        assert dl.status_code == 200 and dl.json()["ok"] is True

    db.close()


@pytest.mark.asyncio
async def test_v621_master_power_zero_idle_polling_and_electron_anti_cheat_safety(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """v6.2.1: Device-local Master Power Switch, full overlay/window teardown on OFF, guarded wake/command
    entrypoints, zero idle Win32 telemetry polling when HUD hidden or OFF, and Electron anti-cheat static checks."""
    import io
    import re
    from PIL import Image
    from jarvis_win import APP_BUILD, BUILD_NUMBER, __version__
    from jarvis_win.config import GLOBAL_CONFIG_KEYS
    from jarvis_win import main as main_mod

    assert __version__ == "6.11.0" and APP_BUILD == 57 and BUILD_NUMBER == 57
    assert "jarvis_enabled" not in GLOBAL_CONFIG_KEYS

    pkg_path = Path(__file__).resolve().parents[2] / "ui" / "package.json"
    pkg_json = json.loads(pkg_path.read_text(encoding="utf-8"))
    assert pkg_json["version"] == "6.11.0"

    cfg_path = tmp_path / "v621_power_settings.json"
    store = SettingsStore(cfg_path)
    assert store.current.jarvis_enabled is True
    store.update({"tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v621_power.db")

    # Monkeypatch collect_telemetry to count exact Win32 telemetry invocations
    telemetry_calls = 0
    fake_telemetry = {
        "cpu_pct": 11.0,
        "cpu_cores": 8,
        "ram_used_gb": 8.0,
        "ram_total_gb": 32.0,
        "ram_pct": 25.0,
        "disk_free_gb": 200.0,
        "disk_pct": 40.0,
        "battery_pct": None,
        "battery_charging": None,
        "gpu": None,
        "active_window": "Test Window",
        "desktop_interactive": True,
    }

    def _counting_telemetry() -> dict:
        nonlocal telemetry_calls
        telemetry_calls += 1
        return dict(fake_telemetry)

    monkeypatch.setattr(main_mod, "collect_telemetry", _counting_telemetry)

    app = create_app(settings_store=store, db=db, enable_hardware=False)
    with TestClient(app) as client:
        rt = app.state.runtime
        assert rt.hud_visible is False
        assert rt._hardware_enabled is False

        # 1) Verify /health, /ui/bootstrap, and /ws/ui init expose jarvis_enabled=True
        h0 = client.get("/health").json()
        assert h0["jarvis_enabled"] is True
        b0 = client.get("/ui/bootstrap").json()
        assert b0["jarvis_enabled"] is True
        assert b0["settings"]["jarvis_enabled"] is True

        # 2) Seed active visual overlay, floating image canvas, floating web app, and floating notes window
        await rt.visual_manager.show(
            {
                "kind": "draw",
                "title": "Test Drawing",
                "shapes": [{"type": "circle", "x": 500, "y": 500, "radius": 80}],
                "pinned": True,
            }
        )
        assert len(rt.visual_manager.active_items()) == 1

        await rt.image_canvas_manager.create_from_image(
            Image.new("RGB", (64, 64), (30, 40, 50)),
            title="Test Canvas",
            source="screen",
            source_detail="Primary",
        )
        assert len(rt.image_canvas_manager.list_sessions()) == 1

        await rt.web_app_manager.open_preset("timer", config={"minutes": 5})
        assert len(rt.web_app_manager.list_sessions()) == 1

        await rt.notes_manager.create_note(
            title="Gaming Checklist", content_md="- Test", open_window=True
        )
        assert rt.notes_manager.window_open is True

        # Track whether wake/orchestrator ever gets called while OFF
        voice_calls: list[str] = []
        directive_calls: list[str] = []

        async def _fake_trigger_voice(source: str = "hotkey") -> None:
            voice_calls.append(source)

        async def _fake_run_directive(text: str, **kw) -> str:
            directive_calls.append(text)
            return f"ran:{text}"

        monkeypatch.setattr(rt.orchestrator, "trigger_voice_session", _fake_trigger_voice)
        monkeypatch.setattr(rt.orchestrator, "run_text_directive", _fake_run_directive)

        with client.websocket_connect("/ws/ui") as ui_ws:
            init_frame = json.loads(ui_ws.receive_text())
            assert init_frame["type"] == "init"
            assert init_frame["jarvis_enabled"] is True

            # Reset telemetry count after initial init/bootstrap calls
            telemetry_calls = 0

            # 3) Zero Idle Win32 Polling: HUD hidden (default False) -> _maybe_broadcast_telemetry skips!
            assert rt.hud_visible is False
            ran_hidden = await rt._maybe_broadcast_telemetry()
            assert ran_hidden is False
            assert telemetry_calls == 0

            # POST /ui/hud-visible {"visible": true} -> sets hud_visible=True & pushes 1 fresh snapshot!
            hv_on = client.post("/ui/hud-visible", json={"visible": True})
            assert hv_on.status_code == 200
            assert hv_on.json()["visible"] is True
            assert hv_on.json()["telemetry_pushed"] is True
            assert rt.hud_visible is True
            assert telemetry_calls == 1
            tel_ev = json.loads(ui_ws.receive_text())
            assert tel_ev["type"] == "telemetry"

            # Visible & enabled -> loop tick polls telemetry normally
            ran_vis = await rt._maybe_broadcast_telemetry()
            assert ran_vis is True
            assert telemetry_calls == 2
            tel_ev2 = json.loads(ui_ws.receive_text())
            assert tel_ev2["type"] == "telemetry"

            # Hide HUD to tray -> zero Win32 telemetry polling!
            hv_off = client.post("/ui/hud-visible", json={"visible": False})
            assert hv_off.status_code == 200 and hv_off.json()["visible"] is False
            assert rt.hud_visible is False
            ran_after_hide = await rt._maybe_broadcast_telemetry()
            assert ran_after_hide is False
            assert telemetry_calls == 2

            # Verify _telemetry_broadcast_loop itself makes ZERO collect_telemetry calls when hidden
            sleep_ticks = 0

            async def _fast_sleep(_sec: float) -> None:
                nonlocal sleep_ticks
                sleep_ticks += 1
                if sleep_ticks > 2:
                    raise asyncio.CancelledError()

            monkeypatch.setattr(asyncio, "sleep", _fast_sleep)
            await rt._telemetry_broadcast_loop()
            assert telemetry_calls == 2

            # 4) Master Power OFF via POST /ui/power {"enabled": false}
            p_off = client.post("/ui/power", json={"enabled": False})
            assert p_off.status_code == 200
            p_off_body = p_off.json()
            assert p_off_body["ok"] is True
            assert p_off_body["enabled"] is False
            assert p_off_body["wake_word_running"] is False

            # Persisted on disk & device-local
            assert store.current.jarvis_enabled is False
            reloaded = SettingsStore(cfg_path)
            assert reloaded.current.jarvis_enabled is False

            # All visual overlays, floating canvases, web apps, and notes window closed!
            assert rt.visual_manager.active_items() == []
            assert rt.image_canvas_manager.list_sessions() == []
            assert rt.web_app_manager.list_sessions() == []
            assert rt.notes_manager.window_open is False

            # Drain WS events until power_state {enabled: False} arrives
            saw_power_off = False
            for _ in range(12):
                ev = json.loads(ui_ws.receive_text())
                if ev.get("type") == "power_state" and ev.get("enabled") is False:
                    assert ev.get("wake_word_running") is False
                    saw_power_off = True
                    break
            assert saw_power_off is True

            # Even if HUD becomes visible while OFF, ZERO Win32 telemetry polling executes!
            hv_while_off = client.post("/ui/hud-visible", json={"visible": True})
            assert hv_while_off.status_code == 200
            assert hv_while_off.json()["telemetry_pushed"] is False
            assert await rt._maybe_broadcast_telemetry() is False
            assert telemetry_calls == 2

            # /health and /ui/bootstrap report jarvis_enabled=False without running Win32 telemetry
            assert client.get("/health").json()["jarvis_enabled"] is False
            boot_off = client.get("/ui/bootstrap").json()
            assert boot_off["jarvis_enabled"] is False
            assert boot_off["telemetry"] is None
            assert telemetry_calls == 2

            # All wake/command/remote entrypoints cleanly blocked while OFF
            r_wake = client.post("/ui/wake")
            assert r_wake.status_code == 200
            assert r_wake.json()["ok"] is False
            assert "switched OFF" in r_wake.json()["message"]

            r_cmd = client.post("/ui/command", json={"text": "open chrome"})
            assert r_cmd.status_code == 200
            assert r_cmd.json()["ok"] is False
            assert "switched OFF" in r_cmd.json()["reply"]

            r_dir = client.post("/ui/directive", json={"text": "open notepad"})
            assert r_dir.status_code == 200
            assert r_dir.json()["ok"] is False
            assert "switched OFF" in r_dir.json()["reply"]

            await rt._handle_wake_with_arbitration(0.95, 0.25)
            remote_reply = await rt._handle_remote_directive("open browser")
            assert "switched OFF" in remote_reply
            assert voice_calls == []
            assert directive_calls == []

            # 5) Re-enable cleanly on POST /ui/power {"enabled": true}
            p_on = client.post("/ui/power", json={"enabled": True})
            assert p_on.status_code == 200
            assert p_on.json()["ok"] is True
            assert p_on.json()["enabled"] is True
            assert store.current.jarvis_enabled is True
            assert SettingsStore(cfg_path).current.jarvis_enabled is True

            saw_power_on = False
            for _ in range(8):
                ev = json.loads(ui_ws.receive_text())
                if ev.get("type") == "power_state" and ev.get("enabled") is True:
                    saw_power_on = True
                    break
            assert saw_power_on is True

            # Wake & command work again once switched back ON
            r_wake_on = client.post("/ui/wake")
            assert r_wake_on.status_code == 200 and r_wake_on.json()["ok"] is True
            assert voice_calls == ["hotkey"]

            r_cmd_on = client.post("/ui/command", json={"text": "hello"})
            assert r_cmd_on.status_code == 200 and r_cmd_on.json()["ok"] is True
            assert r_cmd_on.json()["reply"] == "ran:hello"

    # 6) Static Anti-Cheat & Process-Tree Teardown assertions on ui/electron/main.ts
    electron_main_path = Path(__file__).resolve().parents[2] / "ui" / "electron" / "main.ts"
    electron_src = electron_main_path.read_text(encoding="utf-8")

    when_ready_match = re.search(
        r"app\.whenReady\(\)\.then\(async \(\) => \{(.*?)\n\}\);", electron_src, re.DOTALL
    )
    assert when_ready_match is not None, "Could not locate app.whenReady() block in electron/main.ts"
    when_ready_body = when_ready_match.group(1)
    assert "createOverlayWindow(" not in when_ready_body, "overlayWindow must NOT be pre-created at startup!"
    assert "createVisualOverlayWindow(" not in when_ready_body, "visualOverlayWindow must NOT be pre-created at startup!"

    assert '"screen-saver"' not in electron_src, "Must not use screen-saver alwaysOnTop level!"
    assert "visibleOnFullScreen" not in electron_src, "Must not set visibleOnFullScreen: true!"
    assert "function destroyOverlayWindow(" in electron_src
    assert "function destroyVisualOverlayWindow(" in electron_src
    assert "win.destroy()" in electron_src
    assert 'ipcMain.handle("desktop:setPowerEnabled"' in electron_src
    assert "/ui/hud-visible" in electron_src
    assert "/ui/power" in electron_src
    assert "spawnSync" in electron_src
    assert '"taskkill"' in electron_src and '"/T"' in electron_src and '"/F"' in electron_src

    db.close()


# ==============================================================================
# J.A.R.V.I.S. v6.3.0 (Build 43) — Ultra-Fast Streaming Drawing Engine Tests
# ==============================================================================


def test_v630_incremental_shape_stream_extractor_and_pil_grid() -> None:
    """v6.3.0: Verifies IncrementalShapeStreamExtractor across arbitrary & 1-char chunk splits,
    escaped quotes, nested points/gradient objects, early monitor_number/title extraction,
    markdown fences, top-level JSON array, max_items cap, truncated streams, and single-pass PIL grid."""
    from PIL import Image
    from jarvis_win import APP_BUILD, BUILD_NUMBER, __version__
    from jarvis_win.tools.drawing_primitives import (
        IncrementalShapeStreamExtractor,
        overlay_calibration_grid_pil,
    )

    assert __version__ == "6.11.0" and APP_BUILD == 57 and BUILD_NUMBER == 57

    # 1) Early monitor_number & title extraction BEFORE first shape arrives + escaped quotes + nested points/dict
    ext = IncrementalShapeStreamExtractor()
    c1 = '```json\n{"monitor_number": 2, "title": "Bob\'s \\"Cool\\" Hat", "shapes": ['
    assert ext.feed(c1) == []
    assert ext.monitor_number == 2
    assert ext.title == 'Bob\'s "Cool" Hat'

    # Split a complex shape with escaped quotes, braces in strings, nested points & fill_gradient across tiny chunks
    sh1_json = (
        '{"id":"hat_brim","type":"freehand","points":[[420,200],[500,150],[580,200]],'
        '"fill_gradient":{"from":"#F0B44C","to":"#38BDF8"},"label":"Say \\"hi {there}\\" \\\\ ok"}'
    )
    sh2_json = ',{"id":"star_1","type":"star","x":500,"y":120,"radius":36,"sides":5}'
    partial_sh3 = ',{"id":"trunc","type":"freehand","points":[[10,20],[30,'

    got: list[dict] = []
    # Feed 1 character at a time!
    for ch in sh1_json[:-1]:
        assert ext.feed(ch) == []
    # Exact closing brace emits sh1 immediately!
    emitted_1 = ext.feed(sh1_json[-1])
    assert len(emitted_1) == 1
    assert emitted_1[0]["id"] == "hat_brim"
    assert emitted_1[0]["points"] == [[420, 200], [500, 150], [580, 200]]
    assert emitted_1[0]["fill_gradient"]["from"] == "#F0B44C"
    assert emitted_1[0]["label"] == 'Say "hi {there}" \\ ok'
    got.extend(emitted_1)

    # Feed sh2 + truncated sh3 in irregular chunks
    for piece in (sh2_json[:18], sh2_json[18:], partial_sh3[:15], partial_sh3[15:]):
        got.extend(ext.feed(piece))
    assert len(got) == 2
    assert got[1]["id"] == "star_1" and got[1]["x"] == 500
    assert ext.items_count == 2

    # 2) Top-level JSON array [...] support + max_items cap
    ext_arr = IncrementalShapeStreamExtractor(max_items=2)
    arr_items = ext_arr.feed('[{"type":"circle","x":100,"y":100},{"type":"circle","x":200,"y":200},{"type":"circle","x":300,"y":300}]')
    assert len(arr_items) == 2
    assert arr_items[0]["x"] == 100 and arr_items[1]["x"] == 200

    # 3) Operations key support (for Image Canvas streaming)
    ext_ops = IncrementalShapeStreamExtractor(array_keys=("operations", "ops", "shapes"))
    op_items = ext_ops.feed('{"operations":[{"op":"freehand","points":[[10,10],[50,50]]},{"op":"arrow","from":[10,10],"to":[90,90]}]}')
    assert len(op_items) == 2
    assert op_items[0]["op"] == "freehand" and op_items[1]["op"] == "arrow"

    # 4) Single-pass overlay_calibration_grid_pil does not mutate caller's image
    orig = Image.new("RGB", (640, 360), (20, 30, 48))
    orig_bytes_before = orig.tobytes()
    gridded = overlay_calibration_grid_pil(orig)
    light_gridded = overlay_calibration_grid_pil(orig, light_ticks_only=True)
    assert orig.tobytes() == orig_bytes_before  # zero mutation!
    assert gridded.size == (640, 360) and gridded.mode == "RGB"
    assert gridded.tobytes() != orig_bytes_before
    assert light_gridded.tobytes() != orig_bytes_before
    assert light_gridded.tobytes() != gridded.tobytes()


@pytest.mark.asyncio
async def test_v630_analyze_images_stream_sse_and_single_token_usage(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """v6.3.0: Verifies GeminiClient.analyze_images_stream SSE parsing, thought filtering,
    incremental async on_text_delta delivery, thinkingConfig/responseMimeType forwarding,
    and single emit_token_usage call at stream completion (zero double-counting)."""
    import copy
    import httpx
    from jarvis_win.agent import gemini_client as gc_mod
    from jarvis_win.agent.gemini_client import GeminiClient

    captured_reqs: list[tuple[str, dict]] = []
    usage_events: list[dict] = []

    def _record_usage(model: str, **kw) -> None:
        usage_events.append({"model": model, **kw})

    monkeypatch.setattr(gc_mod, "emit_token_usage", _record_usage)

    sse_lines = [
        'data: {"candidates":[{"content":{"parts":[{"thought":true,"text":"planning coords..."}]}}],"usageMetadata":{"promptTokenCount":500,"candidatesTokenCount":12,"thoughtsTokenCount":40}}',
        'data: {"candidates":[{"content":{"parts":[{"text":"{\\"monitor_number\\":1,\\"title\\":\\"Quick\\","}]}}],"usageMetadata":{"promptTokenCount":500,"candidatesTokenCount":30,"thoughtsTokenCount":40}}',
        'data: {"candidates":[{"content":{"parts":[{"text":"\\"shapes\\":[{\\"type\\":\\"circle\\",\\"x\\":500,\\"y\\":500,\\"r\\":40}]}"}]}}],"usageMetadata":{"promptTokenCount":500,"candidatesTokenCount":65,"thoughtsTokenCount":40,"cachedContentTokenCount":100}}',
        "data: [DONE]",
    ]

    class _FakeStreamClient:
        def __init__(self, *args, **kwargs) -> None:
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        def stream(self, method: str, url: str, json: dict | None = None, **kwargs):
            captured_reqs.append((url, copy.deepcopy(json or {})))

            class _Ctx:
                status_code = 200

                async def __aenter__(self_inner):
                    return self_inner

                async def __aexit__(self_inner, *args):
                    return False

                async def aiter_lines(self_inner):
                    for ln in sse_lines:
                        yield ln

            return _Ctx()

    monkeypatch.setattr(httpx, "AsyncClient", _FakeStreamClient)

    deltas: list[str] = []

    async def _on_delta(chunk: str) -> None:
        deltas.append(chunk)

    client = GeminiClient("fake-stream-key", model="gemini-4-hydrogen", thinking_level="LOW")
    full = await client.analyze_images_stream(
        images=[("Monitor 1", b"\xff\xd8test")],
        prompt="Draw a circle",
        system_instruction="Return compact JSON.",
        max_output_tokens=8192,
        response_mime_type="application/json",
        on_text_delta=_on_delta,
    )

    assert len(captured_reqs) == 1
    req_url, req_body = captured_reqs[0]
    assert ":streamGenerateContent?alt=sse&key=fake-stream-key" in req_url
    assert req_body["generationConfig"]["responseMimeType"] == "application/json"
    assert req_body["generationConfig"]["thinkingConfig"] == {"thinkingLevel": "LOW"}
    assert len(deltas) == 2  # thought chunk excluded!
    assert "planning coords" not in full
    assert json.loads(full)["monitor_number"] == 1
    assert json.loads(full)["shapes"][0]["type"] == "circle"

    # Usage emitted EXACTLY ONCE with final chunk totals (zero double-counting!)
    assert len(usage_events) == 1
    assert usage_events[0]["model"] == "gemini-4-hydrogen"
    assert usage_events[0]["prompt_tokens"] == 500
    assert usage_events[0]["output_tokens"] == 65
    assert usage_events[0]["thought_tokens"] == 40
    assert usage_events[0]["cached_tokens"] == 100


@pytest.mark.asyncio
async def test_v630_streaming_draw_on_screen_bg_pass2_and_dismiss_cancel(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """v6.3.0: Verifies streaming draw_on_screen emits instant t=0 'scanning' -> incremental
    'drawing' shapes (delay_ms=0) -> non-blocking background Pass-2 'refining' -> in-place
    patch update & clean cancellation on dismiss()."""
    from PIL import Image
    from jarvis_win.tools import visual_overlay as vo_mod
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.visual_overlay import DrawOnScreenTool, VisualOverlayManager

    store = SettingsStore(tmp_path / "v630_draw_settings.json")
    store.update({"gemini_api_key": "fake-v630-key", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "v630_draw.db")

    broadcasts: list[dict] = []

    async def _capture_ui(payload: dict) -> None:
        broadcasts.append(payload)

    vm = VisualOverlayManager(emit_ui=_capture_ui)
    draw_tool = DrawOnScreenTool(vm)

    pass2_started = asyncio.Event()
    pass2_release = asyncio.Event()
    pass2_calls: list[dict] = []

    class _StreamingVisionClient:
        def __init__(self, model=None, thinking=None) -> None:
            self.model = model
            self.thinking = thinking

        async def analyze_images_stream(
            self,
            images,
            prompt,
            *,
            system_instruction="",
            max_output_tokens=8192,
            response_mime_type=None,
            on_text_delta=None,
        ) -> str:
            chunks = [
                '{"monitor_number":1,"title":"Stream Hat","shapes":[',
                '{"id":"hat_brim","type":"rect","x":400,"y":300,"width":200,"height":30,"color":"red"},',
                '{"id":"hat_crown","type":"rect","x":440,"y":200,"width":120,"height":100,"color":"cyan"}',
                "]}",
            ]
            for idx, ch in enumerate(chunks):
                if idx == 2:
                    await asyncio.sleep(0.055)  # Exceed 45ms coalescing interval to confirm live incremental flush
                if on_text_delta is not None:
                    res = on_text_delta(ch)
                    if asyncio.iscoroutine(res):
                        await res
            return "".join(chunks)

        async def analyze_images(
            self, images, prompt, system_instruction="", max_output_tokens=4096, response_mime_type=None
        ) -> str:
            pass2_calls.append({"model": self.model, "thinking": self.thinking})
            pass2_started.set()
            await pass2_release.wait()
            return json.dumps(
                {
                    "ok": False,
                    "issues": "Shift brim up slightly",
                    "patches": [{"op": "move", "shape_id": "hat_brim", "dx": 10, "dy": -20}],
                }
            )

    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=lambda m=None, t=None: _StreamingVisionClient(m, t),
        phone_hub=None,
        notify_ui=_capture_ui,
    )

    pil_screen = Image.new("RGB", (1024, 576), (18, 28, 44))
    captured_selectors: list[tuple[str | int | None, int]] = []

    def _fake_capture_images(monitor="all", max_width=1024):
        captured_selectors.append((monitor, max_width))
        return [("Monitor 1 (Primary, 1024x576)", pil_screen)]

    monkeypatch.setattr(vo_mod, "get_foreground_window_title", lambda: "Photos")
    monkeypatch.setattr(vo_mod, "get_active_monitor_selector_sync", lambda: 1)
    monkeypatch.setattr(vo_mod, "capture_monitors_images_sync", _fake_capture_images)
    monkeypatch.setattr(vo_mod, "resolve_monitor_index_sync", lambda m: 1)

    try:
        # 1) Execute streaming draw_on_screen (prompt triggers auto Pass 2 because of "hat" + "portrait")
        res = await draw_tool.execute(
            {"prompt": "Draw a top hat on the portrait", "duration_sec": 0},
            ctx,
        )
        assert res.success and res.data is not None
        assert res.data["model_used"] == "gemini-4-hydrogen"  # Fast-path Pass 1!
        assert res.data["refining_in_background"] is True
        assert captured_selectors == [("1", 1024)]  # Active monitor ONLY at 1024px!

        # Verify streamed lifecycle progression in UI broadcasts: scanning -> drawing (1 shape) -> drawing (2 shapes) -> refining
        statuses_and_counts = [
            (ev["items"][0]["streaming_status"], len(ev["items"][0]["shapes"]))
            for ev in broadcasts
            if ev.get("type") == "visual_overlay" and ev.get("items")
        ]
        assert statuses_and_counts[0] == ("scanning", 0)
        assert ("drawing", 1) in statuses_and_counts
        assert ("drawing", 2) in statuses_and_counts
        assert statuses_and_counts[-1] == ("refining", 2)
        # Live-streamed strokes use delay_ms=0
        assert all(sh["delay_ms"] == 0 for sh in res.data["overlay"]["shapes"])

        # Release background Pass 2 and await clean in-place patch
        pass2_release.set()
        await vm.wait_for_bg_refine()
        assert len(pass2_calls) == 1
        assert pass2_calls[0]["model"] == "gemini-4-hydrogen"

        final_ov = vm.get_latest_draw_overlay(res.data["overlay"]["id"])
        assert final_ov is not None
        assert final_ov["streaming_status"] == ""
        brim = next(s for s in final_ov["shapes"] if s["id"] == "hat_brim")
        assert brim["x"] == 410.0 and brim["y"] == 280.0

        # 2) Clean cancellation of in-flight background Pass-2 task on dismiss()
        pass2_started.clear()
        pass2_release.clear()
        res2 = await draw_tool.execute(
            {"prompt": "Draw a top hat on the portrait", "duration_sec": 0, "replace": True},
            ctx,
        )
        assert res2.success and res2.data["refining_in_background"] is True
        await asyncio.wait_for(pass2_started.wait(), timeout=2.0)
        oid2 = res2.data["overlay"]["id"]
        assert oid2 in vm._bg_refine_tasks
        bg_task = vm._bg_refine_tasks[oid2]

        await vm.dismiss(oid2)
        await asyncio.sleep(0.02)
        assert bg_task.cancelled() or bg_task.done()
        assert oid2 not in vm._bg_refine_tasks
        assert vm.active_items() == []
    finally:
        vm.stop()
        db.close()


@pytest.mark.asyncio
async def test_v630_active_monitor_capture_fast_routing_and_streaming_image_canvas(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """v6.3.0: Verifies should_capture_all_monitors EN/DE rules, fast-path vs complex model routing,
    compact integer prompt instructions, 1x fast vs 2x AA Image Canvas vector rendering, streaming
    edit_image_window + background Pass 2 + clean close() cancellation, and preserved v6.2.1 anti-cheat checks."""
    from PIL import Image
    from jarvis_win.agent.model_router import route_model_for_task
    from jarvis_win.tools import image_canvas as ic_mod
    from jarvis_win.tools.base import ToolContext
    from jarvis_win.tools.image_canvas import (
        EditImageWindowTool,
        ImageCanvasManager,
        render_vector_layers_onto_image,
    )
    from jarvis_win.tools.visual_overlay import (
        _build_marker_artist_prompt,
        should_capture_all_monitors,
    )

    # 1) should_capture_all_monitors active-monitor default vs explicit & EN/DE multi-monitor keywords
    assert should_capture_all_monitors("", "Circle the save button") is False
    assert should_capture_all_monitors("1", "Highlight the other screen") is False
    assert should_capture_all_monitors("all", "Circle the save button") is True
    assert should_capture_all_monitors("both", "Draw an arrow") is True
    assert should_capture_all_monitors("", "Mark the icon on all monitors") is True
    assert should_capture_all_monitors("", "Circle errors on both screens") is True
    assert should_capture_all_monitors("", "Arrow on the other screen") is True
    assert should_capture_all_monitors("", "Highlight the left screen") is True
    assert should_capture_all_monitors("", "Highlight the right screen") is True
    assert should_capture_all_monitors("", "Point to the second monitor") is True
    assert should_capture_all_monitors("", "Zeige es auf alle Bildschirme") is True
    assert should_capture_all_monitors("", "Markiere auf dem anderen Bildschirm") is True
    assert should_capture_all_monitors("", "Kreise es auf dem linken Bildschirm ein") is True
    assert should_capture_all_monitors("", "Pfeil auf dem rechten Bildschirm") is True

    # 2) Fast-path gemini-4-hydrogen vs complex gemini-4-neon routing + compact integer prompt rules
    store = SettingsStore(tmp_path / "v630_router_settings.json")
    store.update({"gemini_api_key": "fake-v630-key", "tts_enabled": False, "sound_effects_enabled": False})
    for fast_prompt in (
        "Draw a red hat",
        "Circle the icon",
        "Point an arrow at the person",
        "Underline the object",
        "Make a simple sketch of a star",
    ):
        dec = route_model_for_task(fast_prompt, store.current, task_kind="draw")
        assert dec.model == "gemini-4-hydrogen" and dec.thinking_level == "LOW", f"Expected fast for: {fast_prompt}"

    for deep_prompt in (
        "Draw the water cycle diagram",
        "Sketch a login flowchart",
        "Draw heart anatomy labels",
        "Draw an electrical circuit",
        "Draw a house blueprint",
        "Create a mind map",
        "Draw an infographic",
        "Fill in the math worksheet",
    ):
        dec = route_model_for_task(deep_prompt, store.current, task_kind="draw")
        assert dec.model == "gemini-4-neon", f"Expected deep neon for: {deep_prompt}"

    marker_prompt = _build_marker_artist_prompt("Draw a hat", "marker", has_screenshots=True)
    assert "INTEGER 0..1000" in marker_prompt
    assert "monitor_number" in marker_prompt and "FIRST" in marker_prompt
    assert "OMIT default fields" in marker_prompt

    # 3) Fast 1x vs High 2x AA rendering in image_canvas.py
    base_img = Image.new("RGB", (400, 300), (15, 22, 34))
    test_shapes = [
        {"id": "diag_arrow", "type": "arrow", "from": [60, 60], "to": [340, 240], "color": "amber", "stroke_width": 6},
        {"id": "ring_1", "type": "circle", "x": 500, "y": 500, "radius": 140, "color": "cyan", "stroke_width": 5},
    ]
    fast_img, fast_n = render_vector_layers_onto_image(base_img, test_shapes, quality="fast")
    high_img, high_n = render_vector_layers_onto_image(base_img, test_shapes, quality="high")
    assert fast_n == 2 and high_n == 2
    assert fast_img.size == base_img.size and high_img.size == base_img.size
    assert fast_img.tobytes() != base_img.tobytes()
    assert high_img.tobytes() != base_img.tobytes()
    # 2x supersampled LANCZOS produces anti-aliased intermediate pixels distinct from 1x direct render
    assert fast_img.tobytes() != high_img.tobytes()

    # 4) Streaming edit_image_window + fast manual stroke + high-quality Save PNG + background Pass 2
    canvas_events: list[dict] = []

    async def _emit_canvas(payload: dict) -> None:
        canvas_events.append(payload)

    cm = ImageCanvasManager(emit_ui=_emit_canvas)
    db = JarvisDatabase(tmp_path / "v630_canvas.db")
    meta0 = await cm.create_from_image(base_img, title="Studio Stream Test")
    wid = meta0["window_id"]

    # Manual stroke uses fast 1x quality; Save PNG upgrades cleanly to 2x high quality
    m_stroke, err_st = await cm.apply_stroke(wid, [[100, 100], [300, 220], [500, 180]], color="#38BDF8")
    assert err_st is None and m_stroke is not None
    sess = cm.get_session(wid)
    assert sess is not None and sess.render_quality == "fast"
    assert sess.rendered_image(quality="fast").tobytes() != sess.rendered_image(quality="high").tobytes()
    saved_path, _, save_err = await cm.save_image(wid, filename=str(tmp_path / "hq_save.png"))
    assert save_err is None and saved_path is not None and saved_path.is_file()

    # Now test streaming edit_image_window with SSE deltas + non-blocking Pass 2
    canvas_events.clear()
    await cm.reset(wid)
    canvas_events.clear()

    canvas_p2_started = asyncio.Event()
    canvas_p2_release = asyncio.Event()

    class _StreamingCanvasVisionClient:
        def __init__(self, model=None, thinking=None) -> None:
            self.model = model
            self.thinking = thinking

        async def analyze_images_stream(
            self,
            images,
            prompt,
            *,
            system_instruction="",
            max_output_tokens=8192,
            response_mime_type=None,
            on_text_delta=None,
        ) -> str:
            chunks = [
                '{"operations":[',
                '{"id":"crown_base","type":"rect","x":350,"y":250,"width":200,"height":40,"color":"amber"},',
                '{"id":"crown_tip","type":"star","x":450,"y":200,"radius":35,"sides":5,"color":"cyan"}',
                "]}",
            ]
            for idx, ch in enumerate(chunks):
                if idx == 2:
                    await asyncio.sleep(0.055)
                if on_text_delta is not None:
                    r = on_text_delta(ch)
                    if asyncio.iscoroutine(r):
                        await r
            return "".join(chunks)

        async def analyze_images(
            self, images, prompt, system_instruction="", max_output_tokens=4096, response_mime_type=None
        ) -> str:
            canvas_p2_started.set()
            await canvas_p2_release.wait()
            return json.dumps(
                {
                    "ok": False,
                    "issues": "Adjust crown height",
                    "patches": [{"op": "move", "shape_id": "crown_base", "dx": 0, "dy": -15}],
                }
            )

    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=lambda m=None, t=None: _StreamingCanvasVisionClient(m, t),
        phone_hub=None,
        image_canvas_manager=cm,
    )
    edit_tool = EditImageWindowTool(cm)

    try:
        r_ed = await edit_tool.execute(
            {"prompt": "Draw a crown on the portrait", "window_id": wid},
            ctx,
        )
        assert r_ed.success and r_ed.data is not None
        assert r_ed.data["refining_in_background"] is True
        assert r_ed.data["canvas"]["streaming_status"] == "refining"
        # After Pass 1 finalize, session upgraded to 2x AA high quality
        assert cm.get_session(wid).render_quality == "high"

        stream_statuses = [
            ev["canvas"].get("streaming_status")
            for ev in canvas_events
            if ev.get("type") == "image_canvas_updated" and ev.get("canvas")
        ]
        assert "scanning" in stream_statuses
        assert "drawing" in stream_statuses
        assert stream_statuses[-1] == "refining"

        canvas_p2_release.set()
        await cm.wait_for_bg_refine(wid)
        sess_done = cm.get_session(wid)
        assert sess_done is not None and sess_done.streaming_status == ""
        cb = next(s for s in sess_done.vector_layers if s["id"] == "crown_base")
        assert cb["y"] == 235.0

        # Confirm close() cleanly cancels any active background canvas refine task
        canvas_p2_started.clear()
        canvas_p2_release.clear()
        r_ed2 = await edit_tool.execute({"prompt": "Draw a crown on the portrait", "window_id": wid}, ctx)
        assert r_ed2.success and r_ed2.data["refining_in_background"] is True
        await asyncio.wait_for(canvas_p2_started.wait(), timeout=2.0)
        bg_c_task = cm._bg_refine_tasks[wid]
        await cm.close(wid)
        await asyncio.sleep(0.02)
        assert bg_c_task.cancelled() or bg_c_task.done()
        assert wid not in cm._bg_refine_tasks
    finally:
        cm.stop()
        db.close()

    # 5) Verify preserved v6.2.1 Anti-Cheat Safe Idle guarantees + v6.3.0 smooth mid-stream reuse in electron/main.ts
    electron_src = (Path(__file__).resolve().parents[2] / "ui" / "electron" / "main.ts").read_text(encoding="utf-8")
    assert "visualOverlayReady" in electron_src
    assert "destroyVisualOverlayWindow()" in electron_src
    assert "win.destroy()" in electron_src
    assert '"taskkill"' in electron_src and '"/T"' in electron_src and '"/F"' in electron_src

