"""
Comprehensive v6.9.0 (build 53) unit & integration tests for Windows:
  Feature 1 — Priority Devices in the J.A.R.V.I.S. Mesh
  Feature 2 — High-Speed AI Drawing Editor (Group Transforms, Rigid Rotation,
              5-min Auto-Restore, Cached Clean BG, Fast Vision Refine,
              Context-Gated <5 ms Reflexes, and Zero-Idle-Token Persona Context)
"""

from __future__ import annotations

import asyncio
import io
import json
import math
import time
from pathlib import Path
from typing import Any

import pytest
from fastapi.testclient import TestClient
from PIL import Image

from jarvis_win import APP_BUILD, BUILD_NUMBER, __version__
from jarvis_win.agent.local_reflex import match_local_reflex
from jarvis_win.agent.orchestrator import JarvisOrchestrator, filter_active_tool_specs
from jarvis_win.agent.persona import build_system_prompt
from jarvis_win.config import (
    GLOBAL_CONFIG_KEYS,
    SettingsStore,
    normalize_priority_devices,
)
from jarvis_win.db import JarvisDatabase
from jarvis_win.link.arbitration import WakeArbitrator
from jarvis_win.link.phone_hub import (
    PhoneLinkHub,
    decrypt_global_config,
    encrypt_global_config,
)
from jarvis_win.link.sync_engine import SyncEngine
from jarvis_win.main import create_app
from jarvis_win.tools.base import ToolContext
from jarvis_win.tools.drawing_primitives import (
    apply_shape_patches,
    compute_combined_bbox_norm,
    compute_shape_bbox_norm,
    find_matching_shape_indices,
    format_active_drawing_context,
    parse_svg_path_to_subpaths,
    rotate_shape_in_place,
    rotate_svg_path,
    serialize_shapes_compact_for_vision,
)
from jarvis_win.tools.image_canvas import ImageCanvasManager
from jarvis_win.tools.phone_relay import (
    MeshDeviceActionTool,
    MeshListDevicesTool,
    MeshSetPriorityDeviceTool,
    PhoneRingTool,
    phone_relay_tools,
)
from jarvis_win.tools.visual_overlay import (
    AUTO_RESTORE_WINDOW_MS,
    CLEAN_BG_CACHE_TTL_MS,
    VALID_MODIFY_ACTIONS,
    DrawOnScreenTool,
    ModifyDrawingTool,
    VisualOverlayManager,
    _normalize_single_shape,
    active_drawing_prompt_summary,
)


class _FakeWs:
    """Minimal fake WebSocket capturing outbound envelopes for mesh routing tests."""

    def __init__(self, device_id: str, auto_reply: str | None = None) -> None:
        self.device_id = device_id
        self.auto_reply = auto_reply
        self.sent: list[dict[str, Any]] = []
        self.closed_code: int | None = None
        self.hub: PhoneLinkHub | None = None

    async def send_text(self, raw: str) -> None:
        msg = json.loads(raw)
        self.sent.append(msg)
        if self.auto_reply is not None and msg.get("type") == "relay_tool" and self.hub is not None:
            rid = str(msg.get("request_id") or "")
            entry = self.hub._pending_relays.pop(rid, None)
            if entry is not None:
                _w, fut = entry
                if not fut.done():
                    fut.set_result((True, f"{self.auto_reply}:{msg.get('action')}", {"from": self.device_id}))

    async def close(self, code: int = 1000) -> None:
        self.closed_code = code


def _make_hub(tmp_path: Path, name: str = "Studio PC", dev_type: str = "desktop") -> tuple[PhoneLinkHub, SettingsStore, JarvisDatabase, list[dict[str, Any]]]:
    store = SettingsStore(tmp_path / f"{name.replace(' ', '_')}_settings.json")
    store.update(
        {
            "device_name": name,
            "device_type": dev_type,
            "tts_enabled": False,
            "sound_effects_enabled": False,
        }
    )
    db = JarvisDatabase(tmp_path / f"{name.replace(' ', '_')}.db")
    sync = SyncEngine(db)
    ui_events: list[dict[str, Any]] = []

    async def _emit(ev: dict[str, Any]) -> None:
        ui_events.append(ev)

    async def _noop_directive(txt: str) -> str:
        return f"local:{txt}"

    async def _noop_action(act: str, payload: dict[str, Any]) -> tuple[bool, str]:
        return True, f"local_action:{act}"

    hub = PhoneLinkHub(
        settings_store=store,
        sync_engine=sync,
        arbitrator=WakeArbitrator(window_ms=50),
        emit_ui=_emit,
        handle_remote_directive=_noop_directive,
        handle_remote_action=_noop_action,
        resolve_confirm=lambda _cid, _ok: False,
    )
    return hub, store, db, ui_events


def _register_peer(
    hub: PhoneLinkHub,
    *,
    device_id: str,
    display_name: str,
    device_type: str = "phone",
    platform: str = "android",
    online: bool = True,
    last_seen_ms: int | None = None,
    auto_reply: str | None = None,
) -> _FakeWs | None:
    ts = int(last_seen_ms if last_seen_ms is not None else time.time() * 1000)
    hub._sync.db.upsert_mesh_device(
        {
            "device_id": device_id,
            "display_name": display_name,
            "device_type": device_type,
            "platform": platform,
            "capabilities": ["whatsapp", "phone_calls"] if device_type == "phone" else ["screen_vision"],
            "lan_urls": [],
            "vpn_urls": [],
            "per_device_settings": {},
            "battery_pct": 85,
            "charging": False,
            "app_version": "6.11.0",
            "last_seen_ms": ts,
            "updated_at_ms": ts,
            "revoked": 0,
        },
        force=True,
    )
    if online:
        ws = _FakeWs(device_id, auto_reply=auto_reply or display_name)
        ws.hub = hub
        hub._companions[ws] = {
            "device_id": device_id,
            "device_name": display_name,
            "device_type": device_type,
            "platform": platform,
            "battery_pct": 85,
            "charging": False,
            "last_seen_ms": ts,
        }
        hub._active_ws = ws
        hub._rebuild_phone_status()
        return ws
    return None


# =============================================================================
# Feature 1: Priority Devices in the J.A.R.V.I.S. Mesh
# =============================================================================


@pytest.mark.asyncio
async def test_priority_devices_config_normalization_and_crdt_roundtrip(tmp_path: Path) -> None:
    assert __version__ == "6.11.0" and APP_BUILD == 57 and BUILD_NUMBER == 57
    assert "priority_devices" in GLOBAL_CONFIG_KEYS

    # Normalization strips invalid categories and blank values, handles dict & JSON string
    assert normalize_priority_devices({"Phone": " dev_1 ", "invalid": "dev_2", "tablet": "", "desktop": "dev_pc"}) == {
        "phone": "dev_1",
        "desktop": "dev_pc",
    }
    assert normalize_priority_devices('{"laptop": "dev_lap", "bogus": "x"}') == {"laptop": "dev_lap"}
    assert normalize_priority_devices(None) == {}

    hub_a, store_a, db_a, _ = _make_hub(tmp_path, "PC Alpha", "desktop")
    hub_b, store_b, db_b, _ = _make_hub(tmp_path, "PC Beta", "laptop")
    # Put both on same mesh secret
    store_b.update({"mesh_id": store_a.current.mesh_id, "mesh_secret": store_a.current.mesh_secret})

    _register_peer(hub_a, device_id="dev_xiaomi", display_name="Xiaomi 15", device_type="phone", online=True)

    # Set priority on Hub A -> encrypts into mesh_global_config -> apply on Hub B
    await hub_a.set_priority_device("dev_xiaomi", enabled=True)
    assert store_a.current.priority_devices == {"phone": "dev_xiaomi"}
    snap_a = hub_a._sync.export_snapshot()
    counts_b = await hub_b._apply_remote_sync_payload(snap_a, emit_ui=False)
    assert counts_b["global_config"] == 1
    assert store_b.current.priority_devices == {"phone": "dev_xiaomi"}

    # Older v6.8.x peer sending mesh_global_config WITHOUT "priority_devices" key preserves local priority_devices
    old_plain = store_b.current.global_config_dict()
    old_plain.pop("priority_devices", None)
    old_plain["user_title"] = "Commander"
    iv_old, ct_old = encrypt_global_config(store_b.current.mesh_secret, old_plain)
    newer_ts = int(store_b.current.mesh_global_config_updated_at_ms or 0) + 5000
    await hub_b._apply_remote_sync_payload(
        {"global_config": {"iv": iv_old, "ciphertext": ct_old, "updated_at_ms": newer_ts}},
        emit_ui=False,
    )
    assert store_b.current.user_title == "Commander"
    assert store_b.current.priority_devices == {"phone": "dev_xiaomi"}

    # Explicit clear publishes {"priority_devices": {}} and clears peer via CRDT
    await hub_a.set_priority_device(None, category="phone", enabled=False)
    assert store_a.current.priority_devices == {}
    assert store_a.current.global_config_dict()["priority_devices"] == {}
    gc_clear = db_a.get_mesh_global_config()
    assert gc_clear is not None
    # Bump timestamp above Hub B's synthetic timestamp to simulate newer clear
    clear_ts = newer_ts + 5000
    iv_c, ct_c = encrypt_global_config(store_a.current.mesh_secret, store_a.current.global_config_dict())
    dec = decrypt_global_config(store_a.current.mesh_secret, iv_c, ct_c)
    assert "priority_devices" in dec and dec["priority_devices"] == {}
    await hub_b._apply_remote_sync_payload(
        {"global_config": {"iv": iv_c, "ciphertext": ct_c, "updated_at_ms": clear_ts}},
        emit_ui=False,
    )
    assert store_b.current.priority_devices == {}

    db_a.close()
    db_b.close()


@pytest.mark.asyncio
async def test_priority_target_resolution_singular_vs_plural_and_primary_ws(tmp_path: Path) -> None:
    hub, store, db, _ = _make_hub(tmp_path, "Studio PC", "desktop")
    now_ms = int(time.time() * 1000)

    ws_xiaomi = _register_peer(
        hub,
        device_id="dev_xiaomi",
        display_name="Xiaomi 15",
        device_type="phone",
        platform="android",
        online=True,
        last_seen_ms=now_ms - 5000,  # older heartbeat than Pixel 9
    )
    ws_pixel = _register_peer(
        hub,
        device_id="dev_pixel",
        display_name="Pixel 9",
        device_type="phone",
        platform="android",
        online=True,
        last_seen_ms=now_ms,  # newer heartbeat + most recent _active_ws!
    )
    _register_peer(
        hub,
        device_id="dev_laptop",
        display_name="Travel Laptop",
        device_type="laptop",
        platform="windows",
        online=True,
        last_seen_ms=now_ms + 1000,
    )
    _register_peer(
        hub,
        device_id="dev_ipad",
        display_name="iPad Pro",
        device_type="tablet",
        platform="ipados",
        online=True,
        last_seen_ms=now_ms,
    )
    hub._active_ws = ws_pixel
    assert hub._active_ws is ws_pixel

    # Promote Xiaomi 15 as Priority Phone and Studio PC (self) as Priority Desktop
    await hub.set_priority_device("dev_xiaomi", enabled=True)
    await hub.set_priority_device(hub.self_device_id, enabled=True)

    # _primary_ws() MUST choose priority phone socket even though ws_pixel connected later
    assert hub._primary_ws() is ws_xiaomi

    # Singular selectors MUST return single winner Xiaomi 15 (fixing multi-phone fan-out bug!)
    for sel in ("", None, "phone", "my phone", "the phone", "mein handy", "priority phone", "haupthandy", "mobile", "android"):
        resolved, meta = hub.resolve_target_devices_with_meta(sel)
        assert len(resolved) == 1, f"Expected 1 device for {sel!r}, got {len(resolved)}"
        assert resolved[0]["device_id"] == "dev_xiaomi", f"Expected Xiaomi 15 for {sel!r}"
        assert meta["fallback_from_priority_name"] is None

    # Plural category broadcast selectors MUST return ALL online phones!
    for plural in ("all phones", "phones", "every phone", "all mobiles", "alle handys", "handys"):
        res_plural = hub.resolve_target_devices(plural)
        assert {d["device_id"] for d in res_plural} == {"dev_xiaomi", "dev_pixel"}, f"Failed plural {plural!r}"

    # Plural PCs returns both desktop + laptop
    res_pcs = hub.resolve_target_devices("all pcs")
    assert {d["device_id"] for d in res_pcs} == {hub.self_device_id, "dev_laptop"}

    # Singular "my pc" / "computer" resolves Priority Desktop first, falling back to Priority Laptop
    res_pc = hub.resolve_target_devices("my pc")
    assert len(res_pc) == 1 and res_pc[0]["device_id"] == hub.self_device_id

    # Clear desktop priority, promote laptop -> "my pc" resolves Priority Laptop!
    await hub.set_priority_device(None, category="desktop", enabled=False)
    await hub.set_priority_device("dev_laptop", enabled=True)
    res_pc2 = hub.resolve_target_devices("computer")
    assert len(res_pc2) == 1 and res_pc2[0]["device_id"] == "dev_laptop"

    # Explicit display_name & exact device_id ALWAYS override priority
    res_explicit = hub.resolve_target_devices("Pixel 9")
    assert len(res_explicit) == 1 and res_explicit[0]["device_id"] == "dev_pixel"
    res_id = hub.resolve_target_devices("dev_pixel")
    assert len(res_id) == 1 and res_id[0]["device_id"] == "dev_pixel"

    # Singular tablet / ipad
    res_ipad = hub.resolve_target_devices("my ipad")
    assert len(res_ipad) == 1 and res_ipad[0]["device_id"] == "dev_ipad"

    db.close()


@pytest.mark.asyncio
async def test_priority_offline_fallback_notice_and_offline_error(tmp_path: Path) -> None:
    hub, store, db, _ = _make_hub(tmp_path, "Studio PC", "desktop")
    now_ms = int(time.time() * 1000)

    # Xiaomi 15 is Priority Phone but OFFLINE; Pixel 9 is ONLINE
    _register_peer(
        hub,
        device_id="dev_xiaomi",
        display_name="Xiaomi 15",
        device_type="phone",
        online=False,
        last_seen_ms=now_ms - 60_000,
    )
    ws_pixel = _register_peer(
        hub,
        device_id="dev_pixel",
        display_name="Pixel 9",
        device_type="phone",
        online=True,
        last_seen_ms=now_ms,
        auto_reply="Pixel 9 OK",
    )
    await hub.set_priority_device("dev_xiaomi", enabled=True)

    # 1) Resolver returns Pixel 9 with fallback metadata
    resolved, meta = hub.resolve_target_devices_with_meta("my phone")
    assert len(resolved) == 1 and resolved[0]["device_id"] == "dev_pixel"
    assert meta["fallback_from_priority_name"] == "Xiaomi 15"
    assert meta["offline_priority_name"] is None

    # 2) MeshDeviceActionTool and PhoneRingTool surface transparent fallback notice!
    ctx = ToolContext(settings_store=store, db=db, gemini_factory=lambda: None, phone_hub=hub)
    act_tool = MeshDeviceActionTool()
    res_act = await act_tool.execute({"target_device": "phone", "action": "ring_locator"}, ctx)
    assert res_act.success is True
    assert "Xiaomi 15" in res_act.output and "Pixel 9" in res_act.output
    assert "offline" in res_act.output.lower()

    ring_tool = PhoneRingTool()
    res_ring = await ring_tool.execute({}, ctx)
    assert res_ring.success is True
    assert "Xiaomi 15" in res_ring.output and "Pixel 9" in res_ring.output

    # 3) Disconnect Pixel 9 too -> ZERO phones online -> offline_priority_name reported cleanly!
    hub._companions.pop(ws_pixel, None)
    hub._active_ws = None
    hub._rebuild_phone_status()
    res_off, meta_off = hub.resolve_target_devices_with_meta("phone")
    assert len(res_off) == 1 and res_off[0]["device_id"] == "dev_xiaomi"
    assert meta_off["offline_priority_name"] == "Xiaomi 15"

    ok_rel, msg_rel, _ = await hub.relay_to_device("phone", "ring_locator", {})
    assert ok_rel is False
    assert "Xiaomi 15" in msg_rel and "offline" in msg_rel.lower()

    db.close()


@pytest.mark.asyncio
async def test_priority_revoke_retype_cleanup_tools_and_http_api(tmp_path: Path) -> None:
    store = SettingsStore(tmp_path / "api_settings.json")
    store.update({"device_name": "Workstation", "device_type": "desktop", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "api.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    with TestClient(app) as client:
        rt = app.state.runtime
        hub: PhoneLinkHub = rt.phone_hub

        # Tool is registered alongside mesh_rename_device
        assert rt.registry.get("mesh_set_priority_device") is not None
        assert any(t.spec.name == "mesh_set_priority_device" for t in phone_relay_tools())

        _register_peer(hub, device_id="dev_p1", display_name="Xiaomi 15", device_type="phone", online=True)
        _register_peer(hub, device_id="dev_misc", display_name="Mystery Slab", device_type="other", online=True)

        # HTTP POST /ui/mesh/priority sets Xiaomi 15 as Priority Phone
        r_set = client.post("/ui/mesh/priority", json={"device_id": "dev_p1", "category": "phone", "enabled": True})
        assert r_set.status_code == 200
        body = r_set.json()
        assert body["ok"] is True
        assert body["priority_devices"] == {"phone": "dev_p1"}
        p1_item = next(d for d in body["devices"] if d["device_id"] == "dev_p1")
        assert p1_item["is_priority"] is True and p1_item["priority_category"] == "phone"

        # Invalid category -> HTTP 400
        r_bad = client.post("/ui/mesh/priority", json={"device_id": "dev_p1", "category": "spaceship", "enabled": True})
        assert r_bad.status_code == 400

        # MeshListDevicesTool, mesh_roster_prompt_summary, and persona tag [PRIORITY PHONE]
        ctx = ToolContext(settings_store=store, db=db, gemini_factory=lambda: None, phone_hub=hub)
        list_res = await MeshListDevicesTool().execute({}, ctx)
        assert "[PRIORITY PHONE]" in list_res.output

        _self_blk, peers_blk = hub.mesh_roster_prompt_summary()
        assert "[PRIORITY PHONE]" in peers_blk

        prompt = build_system_prompt(
            store.current,
            "CPU 10%",
            "Xiaomi 15 ONLINE",
            [],
            [],
            phone_linked=True,
            mesh_devices=hub.list_mesh_devices_with_status(),
        )
        assert "[PRIORITY PHONE]" in prompt
        assert "mesh_set_priority_device" in prompt

        # Voice tool: status, set, clear
        prio_tool = MeshSetPriorityDeviceTool()
        r_st = await prio_tool.execute({"action": "status"}, ctx)
        assert r_st.success is True and "Xiaomi 15" in r_st.output

        r_set2 = await prio_tool.execute({"action": "set", "target_device": "Mystery Slab"}, ctx)
        assert r_set2.success is True
        assert store.current.priority_devices.get("other") == "dev_misc"

        # Retype Mystery Slab from 'other' -> 'tablet' migrates priority slot cleanly!
        await hub.update_device_profile("dev_misc", device_type="tablet")
        assert "other" not in store.current.priority_devices
        assert store.current.priority_devices.get("tablet") == "dev_misc"

        # Revoking Xiaomi 15 automatically removes its priority slot!
        await hub.update_device_profile("dev_p1", revoked=True)
        assert "phone" not in store.current.priority_devices
        assert store.current.priority_devices == {"tablet": "dev_misc"}

        # Clear via HTTP endpoint
        r_clr = client.post("/ui/mesh/priority", json={"device_id": "dev_misc", "enabled": False})
        assert r_clr.status_code == 200
        assert r_clr.json()["priority_devices"] == {}

    db.close()


# =============================================================================
# Feature 2: High-Speed AI Drawing Editor (Windows)
# =============================================================================


def test_drawing_group_matching_transforms_rigid_rotation_and_compact_vision_json() -> None:
    assert "rotate" in VALID_MODIFY_ACTIONS

    shapes = [
        {"id": "hat_crown", "group": "top_hat", "type": "rect", "x": 450.0, "y": 200.0, "width": 100.0, "height": 80.0, "color": "black", "opacity": 1.0, "rotation": 0.0, "fill": False, "dashed": False, "shadow": False, "brush": "marker"},
        {"id": "hat_band", "group": "top_hat", "type": "rect", "x": 450.0, "y": 265.0, "width": 100.0, "height": 15.0, "color": "red", "brush": "marker"},
        {"id": "hat_brim", "group": "top_hat", "type": "rect", "x": 420.0, "y": 280.0, "width": 160.0, "height": 20.0, "color": "black", "brush": "marker"},
        {"id": "monocle_ring", "group": "monocle", "type": "circle", "x": 540.0, "y": 420.0, "rx": 30.0, "ry": 30.0, "radius": 30.0, "color": "amber"},
        {"id": "mustache_curve", "group": "mustache", "type": "svg_path", "d": "M 450 500 L 550 500", "color": "black"},
        {"id": "pointer_1", "type": "arrow", "from": [300.0, 500.0], "to": [400.0, 500.0], "color": "cyan"},
    ]

    # 1) Multi-target index resolution
    assert find_matching_shape_indices(shapes, shape_id="all") == [0, 1, 2, 3, 4, 5]
    assert find_matching_shape_indices(shapes, group="top_hat") == [0, 1, 2]
    assert find_matching_shape_indices(shapes, shape_id="hat") == [0, 1, 2]  # semantic prefix!
    assert find_matching_shape_indices(shapes, shape_id="hat_band") == [1]  # exact ID stays single
    assert find_matching_shape_indices(shapes, shape_ids=["hat_crown", "monocle_ring"]) == [0, 3]
    assert find_matching_shape_indices(shapes, shape_id="hat_crown, hat_brim") == [0, 2]

    norm = lambda item, idx: _normalize_single_shape(item, stagger_index=idx)

    # 2) Group move moves all 3 hat shapes together, leaving monocle untouched
    moved, ap_m = apply_shape_patches(shapes, [{"op": "move", "shape_id": "hat", "dx": 50, "dy": -30}], normalize_fn=norm)
    assert ap_m
    assert moved[0]["x"] == 500.0 and moved[1]["x"] == 500.0 and moved[2]["x"] == 470.0
    assert moved[0]["y"] == 170.0 and moved[2]["y"] == 250.0
    assert moved[3]["x"] == 540.0 and moved[3]["y"] == 420.0  # monocle untouched!

    # 3) Group scale scales crown/band/brim around shared combined bbox centroid preserving vertical stack
    bb_before = compute_combined_bbox_norm(shapes[:3])
    assert bb_before is not None
    scaled, ap_s = apply_shape_patches(shapes, [{"op": "scale", "group": "top_hat", "scale_factor": 1.5}], normalize_fn=norm)
    assert ap_s
    assert scaled[0]["width"] == 150.0 and scaled[2]["width"] == 240.0
    # Crown bottom still touches brim top cleanly after shared-centroid scaling
    assert math.isclose(scaled[0]["y"] + scaled[0]["height"], scaled[2]["y"], abs_tol=1.0)
    assert scaled[3]["rx"] == 30.0  # monocle untouched

    # 4) Rigid group rotation (90 deg clockwise around shared centroid)
    rotated, ap_r = apply_shape_patches(shapes, [{"op": "rotate", "group": "top_hat", "angle_deg": 90}], normalize_fn=norm)
    assert ap_r and "rotate" in ap_r[0]
    assert all(math.isclose(rotated[i]["rotation"], 90.0, abs_tol=0.1) for i in range(3))
    # Original hat centroid is (500, 250). Crown center was (500, 240) -> 10 above centroid -> rotated 90 CW => (510, 250)!
    crown_cx = rotated[0]["x"] + rotated[0]["width"] / 2.0
    crown_cy = rotated[0]["y"] + rotated[0]["height"] / 2.0
    assert math.isclose(crown_cx, 510.0, abs_tol=0.5)
    assert math.isclose(crown_cy, 250.0, abs_tol=0.5)
    # Brim center was (500, 290) -> 40 below centroid -> rotated 90 CW => (460, 250)!
    brim_cx = rotated[2]["x"] + rotated[2]["width"] / 2.0
    brim_cy = rotated[2]["y"] + rotated[2]["height"] / 2.0
    assert math.isclose(brim_cx, 460.0, abs_tol=0.5)
    assert math.isclose(brim_cy, 250.0, abs_tol=0.5)

    # 5) Rigid SVG path rotation (M 450 500 L 550 500 rotated 90 deg around (500, 500) -> M 500 450 L 500 550)
    rot_d = rotate_svg_path("M 450 500 H 550", 90.0, 500.0, 500.0)
    subpaths = parse_svg_path_to_subpaths(rot_d, 1000.0, 1000.0)
    assert subpaths and len(subpaths[0][0]) == 2
    p0, p1 = subpaths[0][0]
    assert math.isclose(p0[0], 500.0, abs_tol=0.5) and math.isclose(p0[1], 450.0, abs_tol=0.5)
    assert math.isclose(p1[0], 500.0, abs_tol=0.5) and math.isclose(p1[1], 550.0, abs_tol=0.5)

    # Rigid arrow rotation (from=[300,500], to=[400,500] rotated 90 CW around midpoint [350,500] -> [350,450] to [350,550])
    rot_arrow = rotate_shape_in_place(dict(shapes[5]), 90.0)
    assert math.isclose(rot_arrow["from"][0], 350.0, abs_tol=0.5) and math.isclose(rot_arrow["from"][1], 450.0, abs_tol=0.5)
    assert math.isclose(rot_arrow["to"][0], 350.0, abs_tol=0.5) and math.isclose(rot_arrow["to"][1], 550.0, abs_tol=0.5)
    assert rot_arrow.get("rotation") is None  # no double-rotation on vertex/endpoint shapes!

    # 6) Group delete removes all 3 hat shapes at once
    deleted, ap_d = apply_shape_patches(shapes, [{"op": "delete", "group": "top_hat"}], normalize_fn=norm)
    assert ap_d and len(deleted) == 3
    assert all(s.get("group") != "top_hat" for s in deleted)

    # 7) Compact Vision serializer strips redundant defaults and keeps integer 0..1000 coords
    compact_str = serialize_shapes_compact_for_vision(shapes)
    parsed_compact = json.loads(compact_str)
    first = parsed_compact[0]
    assert first["group"] == "top_hat"
    assert isinstance(first["x"], int) and first["x"] == 450
    for stripped_default in ("opacity", "rotation", "fill", "dashed", "shadow", "brush"):
        assert stripped_default not in first

    # 8) Active drawing prompt formatter
    assert format_active_drawing_context("ov_1", "Empty", []) == ""
    ctx_txt = format_active_drawing_context("ov_1", "Top hat", shapes[:4], pinned=False)
    assert "## Active Drawing Surface" in ctx_txt
    assert "top_hat:[" in ctx_txt and "hat_crown(" in ctx_txt and "monocle:[" in ctx_txt


@pytest.mark.asyncio
async def test_visual_overlay_auto_restore_cached_bg_reuse_and_fast_refine(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    from jarvis_win.tools import visual_overlay as vo_mod

    store = SettingsStore(tmp_path / "draw_edit_settings.json")
    store.update({"gemini_api_key": "fake-key", "tts_enabled": False, "sound_effects_enabled": False})
    db = JarvisDatabase(tmp_path / "draw_edit.db")
    vm = VisualOverlayManager()
    cm = ImageCanvasManager()

    buf = io.BytesIO()
    Image.new("RGB", (1280, 720), (18, 28, 44)).save(buf, format="JPEG", quality=85)
    fake_jpg = buf.getvalue()

    fg_title = {"value": "Photos - Car.jpg"}
    capture_calls = {"count": 0}

    def _fake_capture(monitor: str = "all", max_width: int = 1600):
        capture_calls["count"] += 1
        return [("Monitor 1 (Primary, 1280x720)", fake_jpg)]

    monkeypatch.setattr(vo_mod, "get_foreground_window_title", lambda: fg_title["value"])
    monkeypatch.setattr(vo_mod, "capture_monitors_jpeg_sync", _fake_capture)

    vision_calls: list[dict[str, Any]] = []

    class _FakeVisionClient:
        def __init__(self, model: str = "gemini-4-hydrogen", thinking: str = "LOW") -> None:
            self.model = model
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
                    "model": self.model,
                    "thinking": self.thinking,
                    "max_output_tokens": max_output_tokens,
                    "prompt": prompt,
                }
            )
            if "Screen Marker Drawing Request" in prompt:
                return json.dumps(
                    {
                        "monitor_number": 1,
                        "title": "Top hat on car",
                        "shapes": [
                            {"id": "hat_crown", "group": "top_hat", "type": "rect", "x": 450, "y": 200, "width": 100, "height": 80, "color": "black"},
                            {"id": "hat_brim", "group": "top_hat", "type": "rect", "x": 420, "y": 280, "width": 160, "height": 20, "color": "black"},
                        ],
                    }
                )
            return json.dumps(
                {
                    "summary": "Tilted top hat slightly right",
                    "patches": [{"op": "rotate", "group": "top_hat", "angle_deg": 12}],
                }
            )

    def _gemini_factory(model_override: str | None = None, thinking_level_override: str | None = None):
        return _FakeVisionClient(
            model=model_override or "gemini-4-hydrogen",
            thinking=thinking_level_override or "LOW",
        )

    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=_gemini_factory,
        phone_hub=None,
        image_canvas_manager=cm,
    )

    # 1) Initial draw_on_screen captures once and caches lightweight 768px @ 65% clean background
    draw_tool = DrawOnScreenTool(vm)
    r_draw = await draw_tool.execute({"prompt": "Give the car a top hat", "verify": False}, ctx)
    assert r_draw.success is True
    assert capture_calls["count"] == 1
    cached = vm.get_cached_clean_bg(fg_window_title="Photos - Car.jpg", monitor_index=1)
    assert cached is not None
    cached_img = Image.open(io.BytesIO(cached))
    assert cached_img.width <= 768

    # 2) Fast refine within 45s on same foreground window REUSES cached clean BG (0 new screen captures!)
    mod_tool = ModifyDrawingTool(vm, cm)
    r_ref1 = await mod_tool.execute({"action": "refine", "prompt": "tilt the hat slightly right"}, ctx)
    assert r_ref1.success is True
    assert capture_calls["count"] == 1  # zero fresh capture!
    assert vision_calls[-1]["model"] == "gemini-4-hydrogen"
    assert vision_calls[-1]["thinking"] == "MINIMAL"
    assert vision_calls[-1]["max_output_tokens"] == 2048
    assert math.isclose(r_ref1.data["overlay"]["shapes"][0]["rotation"], 12.0, abs_tol=0.1)

    # 3) Additive/redesign refine uses Hydrogen LOW (2048 tokens); foreground window change triggers fresh capture!
    fg_title["value"] = "Browser - Another Photo"
    r_ref2 = await mod_tool.execute({"action": "refine", "prompt": "add a monocle and feather"}, ctx)
    assert r_ref2.success is True
    assert capture_calls["count"] == 2  # fresh capture because foreground window changed!
    assert vision_calls[-1]["model"] == "gemini-4-hydrogen"
    assert vision_calls[-1]["thinking"] == "LOW"

    # 4) Explicit "re-scan" forces fresh capture even with same foreground window
    r_ref3 = await mod_tool.execute({"action": "refine", "prompt": "re-scan and shift left"}, ctx)
    assert r_ref3.success is True
    assert capture_calls["count"] == 3

    # 5) Complex worksheet refine escalates to Neon LOW
    r_ref_cx = await mod_tool.execute({"action": "refine", "prompt": "fix the worksheet diagram alignment"}, ctx)
    assert r_ref_cx.success is True
    assert "neon" in vision_calls[-1]["model"].lower()

    # 6) Dismiss clears cached clean BG & archives drawing -> <5m edit SILENTLY AUTO-RESTORES & refreshes TTL!
    await vm.dismiss()
    assert vm.get_latest_draw_overlay() is None
    assert vm.get_cached_clean_bg() is None
    assert vm.has_recent_archived_drawing() is True

    r_auto = await mod_tool.execute({"action": "scale", "group": "top_hat", "scale_factor": 1.25}, ctx)
    assert r_auto.success is True
    assert r_auto.data["auto_restored"] is True
    restored_ov = vm.get_latest_draw_overlay()
    assert restored_ov is not None and math.isclose(restored_ov["shapes"][0]["width"], 125.0, abs_tol=0.05)
    assert restored_ov["duration_sec"] >= 60.0

    # 7) Expired archive (>5 min old) does NOT auto-restore
    await vm.dismiss()
    vm._last_archived_at_ms = int(time.time() * 1000) - (AUTO_RESTORE_WINDOW_MS + 10_000)
    vm._last_archived_draw_at_ms = vm._last_archived_at_ms
    assert vm.has_recent_archived_drawing() is False
    r_old = await mod_tool.execute({"action": "scale", "shape_id": "all", "scale_factor": 1.2}, ctx)
    assert r_old.success is False

    # 8) Cache expiry (>45s) returns None and clears cache
    vm.set_cached_clean_bg(fake_jpg, fg_window_title="Test", monitor_index=1, captured_at_ms=int(time.time() * 1000) - (CLEAN_BG_CACHE_TTL_MS + 5000))
    assert vm.get_cached_clean_bg(fg_window_title="Test", monitor_index=1) is None

    vm.stop()
    cm.stop()
    db.close()


@pytest.mark.asyncio
async def test_context_gated_drawing_reflexes_and_zero_idle_token_persona(tmp_path: Path) -> None:
    # 1) When idle (default): ZERO false positives on short edit/additive utterances!
    idle_phrases = [
        "make it bigger",
        "bigger",
        "smaller",
        "mach es größer",
        "move it left",
        "a bit higher",
        "verschieb es nach links",
        "tilt it right",
        "dreh es nach rechts",
        "make it red",
        "mach es blau",
        "undo",
        "redo",
        "pin it",
        "unpin it",
        "keep it on screen",
        "now add a monocle",
        "fix the hat",
        "change the hat to a crown",
        "remove the mustache",
    ]
    for phrase in idle_phrases:
        assert match_local_reflex(phrase) is None, f"Idle false positive for {phrase!r}"

    # 2) When active or <5m archived: instant <5 ms EN + DE edit reflexes work!
    m_big = match_local_reflex("make it bigger", has_active_drawing=True)
    assert m_big is not None and m_big.tool_name == "modify_drawing"
    assert m_big.tool_args == {"action": "scale", "shape_id": "all", "scale_factor": 1.25}

    m_small_de = match_local_reflex("mach es ein bisschen kleiner", has_recent_archived_drawing=True)
    assert m_small_de is not None and m_small_de.language == "de"
    assert m_small_de.tool_args == {"action": "scale", "shape_id": "all", "scale_factor": 0.87}

    m_up = match_local_reflex("a bit higher", has_active_drawing=True)
    assert m_up is not None and m_up.tool_args == {"action": "move", "shape_id": "all", "dx": 0.0, "dy": -35.0}

    m_left_de = match_local_reflex("verschieb es nach links", has_active_drawing=True)
    assert m_left_de is not None and m_left_de.language == "de"
    assert m_left_de.tool_args == {"action": "move", "shape_id": "all", "dx": -70.0, "dy": 0.0}

    m_rot = match_local_reflex("tilt it slightly right", has_active_drawing=True)
    assert m_rot is not None and m_rot.tool_args == {"action": "rotate", "shape_id": "all", "angle_deg": 8.0}

    m_rot_de = match_local_reflex("dreh es um 20 grad nach links", has_active_drawing=True)
    assert m_rot_de is not None and m_rot_de.language == "de"
    assert m_rot_de.tool_args == {"action": "rotate", "shape_id": "all", "angle_deg": -20.0}

    m_col = match_local_reflex("make it cyan", has_active_drawing=True)
    assert m_col is not None and m_col.tool_args == {"action": "restyle", "shape_id": "all", "color": "cyan"}

    m_col_de = match_local_reflex("mach es rot", has_active_drawing=True)
    assert m_col_de is not None and m_col_de.language == "de"
    assert m_col_de.tool_args == {"action": "restyle", "shape_id": "all", "color": "red"}

    assert match_local_reflex("undo", has_active_drawing=True).tool_args == {"action": "undo"}  # type: ignore[union-attr]
    assert match_local_reflex("redo", has_active_drawing=True).tool_args == {"action": "redo"}  # type: ignore[union-attr]
    assert match_local_reflex("pin it", has_active_drawing=True).tool_args == {"action": "pin"}  # type: ignore[union-attr]
    assert match_local_reflex("keep it on screen", has_active_drawing=True).tool_args == {"action": "pin"}  # type: ignore[union-attr]
    assert match_local_reflex("unpin it", has_active_drawing=True).tool_args == {"action": "unpin"}  # type: ignore[union-attr]

    # 3) Strict non-drawing noun guardrails even while drawing is active!
    guarded = [
        "make the window bigger",
        "make the font bigger",
        "move the window left",
        "make the light red",
        "remove the note",
        "fix the browser",
        "right",  # bare confirmation word must never hijack!
    ]
    for g in guarded:
        hit = match_local_reflex(g, has_active_drawing=True)
        assert hit is None or hit.tool_name != "modify_drawing", f"Non-drawing phrase {g!r} misrouted to {hit}"

    # 4) Additive & targeted edit phrases route to modify_drawing(action='refine') preserving existing shapes!
    for phrase in (
        "now add a monocle",
        "also give it a mustache",
        "fix the hat",
        "change the hat to a crown",
        "remove the mustache",
        "füge noch ein monokel hinzu",
        "gib ihm auch einen schnurrbart",
    ):
        hit = match_local_reflex(phrase, has_active_drawing=True)
        assert hit is not None, f"Expected refine reflex for {phrase!r}"
        assert hit.tool_name == "modify_drawing", f"Expected modify_drawing (not draw_on_screen) for {phrase!r}"
        assert hit.tool_args["action"] == "refine"

    # 5) Zero-idle-token Persona Context & Orchestrator drawing continuity
    store = SettingsStore(tmp_path / "persona_draw.json")
    vm = VisualOverlayManager()
    assert active_drawing_prompt_summary(vm) == ""

    prompt_idle = build_system_prompt(store.current, "CPU 5%", "Not connected.", [], [], active_drawing_context=active_drawing_prompt_summary(vm))
    assert "## Active Drawing Surface" not in prompt_idle

    await vm.show(
        {
            "kind": "draw",
            "title": "Top hat on car",
            "shapes": [
                {"id": "hat_crown", "group": "top_hat", "type": "rect", "x": 450, "y": 200, "width": 100, "height": 80, "color": "black"},
            ],
            "duration_sec": 60.0,
        },
        replace=True,
    )
    active_summary = active_drawing_prompt_summary(vm)
    assert "## Active Drawing Surface" in active_summary and "top_hat:[" in active_summary
    prompt_active = build_system_prompt(store.current, "CPU 5%", "Not connected.", [], [], active_drawing_context=active_summary)
    assert "## Active Drawing Surface" in prompt_active

    # Recently archived (<5m) still provides archived summary and keeps drawing tools armed
    await vm.dismiss()
    arch_summary = active_drawing_prompt_summary(vm)
    assert "## Active Drawing Surface" in arch_summary and "archived" in arch_summary

    db = JarvisDatabase(tmp_path / "orch_draw.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    specs = filter_active_tool_specs(app.state.runtime.registry.specs(), store.current, phone_linked=False, has_recent_archived_drawing=True)
    assert "modify_drawing" in {s.name for s in specs}

    vm.stop()
    db.close()
