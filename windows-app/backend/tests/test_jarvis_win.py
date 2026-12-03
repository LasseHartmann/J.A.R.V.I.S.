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
        assert qr["uri"].startswith("jarvis-pair://v1?")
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
        assert qr["uri"].startswith("jarvis-pair://v1?")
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
