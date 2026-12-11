"""
v6.8.0 Universal Windows Desktop Movements, Mouse, Keyboard, Multi-Touch & Multi-Monitor Window Pilot Tests.
All Win32 input / cursor / touch / window APIs are strictly mocked — zero real OS mouse/touch/window movement occurs.
"""

from __future__ import annotations

import ctypes
import json
import math
import threading
from pathlib import Path
from types import SimpleNamespace
from typing import Any

import pytest

from jarvis_win import __version__
from jarvis_win.agent.persona import build_system_prompt
from jarvis_win.audio.gemini_live import CURATED_LIVE_TOOL_NAMES, MAX_LIVE_TOOLS, select_live_tools
from jarvis_win.config import SettingsStore
from jarvis_win.db import JarvisDatabase
from jarvis_win.main import create_app
from jarvis_win.tools import windows_apps as wa
from jarvis_win.tools import windows_uia as uia
from jarvis_win.tools.base import ToolContext


@pytest.fixture(autouse=True)
def _reset_uia_abort_event() -> Any:
    """Ensure prior FastAPI orchestrator teardown in earlier test modules never leaks a set abort event."""
    uia.set_abort_event(None)
    yield
    uia.set_abort_event(None)


def _make_ctx(tmp_path: Path, vision_reply: str = "") -> ToolContext:
    store = SettingsStore(tmp_path / "settings.json")
    store.update({"gemini_api_key": "test-key-v680", "gemini_model": "gemini-4-hydrogen"})
    db = JarvisDatabase(tmp_path / "test.db")
    calls: list[dict[str, Any]] = []

    class _FakeGemini:
        async def analyze_images(self, images, prompt, system_instruction=""):
            calls.append({"images": images, "prompt": prompt, "sys": system_instruction})
            return vision_reply

    ctx = ToolContext(
        settings_store=store,
        db=db,
        gemini_factory=lambda *a, **kw: _FakeGemini(),
        phone_hub=None,
    )
    ctx._vision_calls = calls  # type: ignore[attr-defined]
    return ctx


def test_v680_version_and_package_json() -> None:
    assert __version__ == "6.10.0"
    pkg_path = Path(__file__).resolve().parents[2] / "ui" / "package.json"
    pkg = json.loads(pkg_path.read_text(encoding="utf-8"))
    assert pkg["version"] == "6.10.0"


@pytest.mark.asyncio
async def test_v683_dual_source_screen_and_camera_vision(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    from jarvis_win.tools import windows_camera, windows_vision
    from jarvis_win.tools.windows_camera import PcLookWithCameraTool

    seen_labels: list[str] = []

    class _FakeDualGemini:
        async def analyze_images(self, images, prompt, system_instruction=None):
            seen_labels.extend(lbl for lbl, _ in images)
            return "That is a British Shorthair cat on Monitor 1, Sir."

    store = SettingsStore(tmp_path / "dual_vis.json")
    store.update({"gemini_api_key": "test-key"})
    ctx = ToolContext(
        settings_store=store,
        db=JarvisDatabase(tmp_path / "dual_vis.db"),
        gemini_factory=lambda *a, **kw: _FakeDualGemini(),
        phone_hub=None,
    )
    monkeypatch.setattr(windows_camera, "capture_camera_jpegs_sync", lambda *a, **kw: [("Camera 0", b"\xff\xd8cam")])
    monkeypatch.setattr(windows_vision, "get_foreground_window_title", lambda: "Chrome - Cat Photo")
    monkeypatch.setattr(windows_vision, "capture_monitors_jpeg_sync", lambda *a, **kw: [("Monitor 1", b"\xff\xd8scr")])

    tool = PcLookWithCameraTool()
    res = await tool.execute({"question": "What breed is this cat?"}, ctx)
    assert res.success
    assert "British Shorthair" in res.output
    assert seen_labels == ["Monitor 1", "Camera 0"]
    assert res.data["monitors_captured"] == ["Monitor 1"]
    assert res.data["cameras_captured"] == ["Camera 0"]

    # Explicit include_screen=False stays camera-only
    seen_labels.clear()
    res_cam_only = await tool.execute({"question": "What is on my desk?", "include_screen": False}, ctx)
    assert res_cam_only.success
    assert seen_labels == ["Camera 0"]


def test_v682_zero_hop_draw_reflex() -> None:
    from jarvis_win.agent.local_reflex import match_local_reflex

    hit = match_local_reflex("Give the car a top hat")
    assert hit is not None
    assert hit.tool_name == "draw_on_screen"
    assert hit.tool_args["prompt"] == "Give the car a top hat"
    assert hit.tool_args["inspect_screen"] is True

    chop = match_local_reflex("Give the car a chop hat")
    assert chop is not None and chop.tool_args["prompt"] == "Give the car a top hat"

    multi = match_local_reflex("Draw him a mustache, a top hat, and a monocle")
    assert multi is not None and multi.tool_name == "draw_on_screen"

    de_hit = match_local_reflex("Gib dem Auto einen Zylinder")
    assert de_hit is not None and de_hit.tool_name == "draw_on_screen" and de_hit.language == "de"

    assert match_local_reflex("Draw a conclusion from this") is None
    assert match_local_reflex("Put this into Google Docs") is None
    assert match_local_reflex("Draw a hat on my phone") is None


def test_v681_live_empty_turn_guard_and_fast_draw_hydrogen_routing() -> None:
    from jarvis_win.agent.model_router import route_model_for_task
    from jarvis_win.audio.gemini_live import is_live_turn_handled
    from jarvis_win.config import JarvisWinSettings

    assert not is_live_turn_handled(emitted_audio=False, executed_any_tool=False, assistant_transcript="")
    assert not is_live_turn_handled(emitted_audio=False, executed_any_tool=False, assistant_transcript="   ")
    assert is_live_turn_handled(emitted_audio=True, executed_any_tool=False, assistant_transcript="")
    assert is_live_turn_handled(emitted_audio=False, executed_any_tool=True, assistant_transcript="")
    assert is_live_turn_handled(emitted_audio=False, executed_any_tool=False, assistant_transcript="Done, Sir.")

    for primary in ("gemini-4-neon", "gemini-4-carbon"):
        s = JarvisWinSettings(gemini_model=primary, strong_model="gemini-4-neon")
        dec = route_model_for_task("Sketch a top hat, mustache, and monocle", s, task_kind="draw")
        assert dec.tier == "fast"
        assert dec.model == "gemini-4-hydrogen"
        assert dec.thinking_level == "LOW"


def test_v680_virtual_xy_to_sendinput_abs_dual_monitor_negative_x() -> None:
    # Dual 1920x1080 monitors: left monitor at -1920..0, right primary at 0..1920
    assert uia.virtual_xy_to_sendinput_abs(-1920, 0, -1920, 0, 3840, 1080) == (0, 0)
    assert uia.virtual_xy_to_sendinput_abs(1919, 1079, -1920, 0, 3840, 1080) == (65535, 65535)

    # Boundary x=0 (left edge of right monitor) should map very close to mid-range (~32768..32780)
    mid_x, mid_y = uia.virtual_xy_to_sendinput_abs(0, 540, -1920, 0, 3840, 1080)
    assert 32700 <= mid_x <= 32850
    assert 32700 <= mid_y <= 32850

    # Negative-X center on left monitor (-960, 540) -> ~quarter of 65535
    q_x, q_y = uia.virtual_xy_to_sendinput_abs(-960, 540, -1920, 0, 3840, 1080)
    assert 16300 <= q_x <= 16500
    assert 32700 <= q_y <= 32850

    # Out-of-bounds clamping & degenerate 1px guard
    assert uia.virtual_xy_to_sendinput_abs(-5000, -500, -1920, 0, 3840, 1080) == (0, 0)
    assert uia.virtual_xy_to_sendinput_abs(9000, 9000, -1920, 0, 3840, 1080) == (65535, 65535)
    assert uia.virtual_xy_to_sendinput_abs(100, 100, 0, 0, 1, 1) == (0, 0)


def test_v680_win32_pointer_touch_abi_sizes_and_contact_flags() -> None:
    if ctypes.sizeof(ctypes.c_void_p) == 8:
        assert ctypes.sizeof(uia._PointerInfo) == 96
        assert ctypes.sizeof(uia._PointerTouchInfo) == 144

    down_flags = uia._POINTER_FLAG_DOWN | uia._POINTER_FLAG_INRANGE | uia._POINTER_FLAG_INCONTACT
    arr_down = uia._build_touch_contacts([(400, 300), (600, 500)], down_flags)
    assert len(arr_down) == 2
    assert arr_down[0].pointerInfo.pointerType == uia._PT_TOUCH
    assert arr_down[0].pointerInfo.pointerId == 1
    assert arr_down[1].pointerInfo.pointerId == 2
    assert arr_down[0].pointerInfo.ptPixelLocation.x == 400
    assert arr_down[0].pointerInfo.ptPixelLocation.y == 300
    assert 0 <= arr_down[0].pressure <= 1024

    arr_up = uia._build_touch_contacts([(400, 300), (600, 500)], uia._POINTER_FLAG_UP)
    for idx in range(2):
        flags = arr_up[idx].pointerInfo.pointerFlags
        assert flags == uia._POINTER_FLAG_UP
        assert (flags & uia._POINTER_FLAG_INRANGE) == 0
        assert (flags & uia._POINTER_FLAG_INCONTACT) == 0


def test_v680_expanded_vk_map_and_extended_vks() -> None:
    expected_vks = {
        "plus": 0xBB,
        "oem_plus": 0xBB,
        "=": 0xBB,
        "minus": 0xBD,
        "oem_minus": 0xBD,
        "-": 0xBD,
        "comma": 0xBC,
        "period": 0xBE,
        "slash": 0xBF,
        "backtick": 0xC0,
        "bracketleft": 0xDB,
        "backslash": 0xDC,
        "bracketright": 0xDD,
        "quote": 0xDE,
        "semicolon": 0xBA,
        "printscreen": 0x2C,
        "capslock": 0x14,
        "numlock": 0x90,
        "scrolllock": 0x91,
        "pause": 0x13,
        "apps": 0x5D,
        "menu": 0x5D,
        "rwin": 0x5C,
        "lshift": 0xA0,
        "rshift": 0xA1,
        "lctrl": 0xA2,
        "rctrl": 0xA3,
        "lalt": 0xA4,
        "ralt": 0xA5,
        "browser_back": 0xA6,
        "browser_forward": 0xA7,
        "browser_refresh": 0xA8,
        "volume_mute": 0xAD,
        "volume_down": 0xAE,
        "volume_up": 0xAF,
        "media_next": 0xB0,
        "media_prev": 0xB1,
        "media_play_pause": 0xB3,
        **{f"numpad{d}": 0x60 + d for d in range(10)},
    }
    for name, code in expected_vks.items():
        assert uia._VK_MAP.get(name) == code, f"VK mismatch for {name}"

    for ext_vk in (0x5C, 0x5D, 0xA3, 0xA5, 0x2C, 0x90, 0xA6, 0xA7, 0xAD, 0xB3):
        assert ext_vk in uia._EXTENDED_VKS

    # Combo parser handles ctrl++, ctrl+plus, ctrl+-, and numpad keys cleanly
    vks, err = uia._parse_key_combo("ctrl++")
    assert err == "" and vks == [0x11, 0xBB]
    vks2, err2 = uia._parse_key_combo("ctrl+shift+numpad9")
    assert err2 == "" and vks2 == [0x11, 0x10, 0x69]


def test_v680_multi_touch_geometry_helpers() -> None:
    # 1) Pinch out (spread apart -> zoom in)
    out_tracks = uia.compute_pinch_points(500, 400, 240, "out", angle_deg=45.0, steps=12)
    assert len(out_tracks) == 2 and len(out_tracks[0]) == 13 and len(out_tracks[1]) == 13
    d_start = math.hypot(out_tracks[1][0][0] - out_tracks[0][0][0], out_tracks[1][0][1] - out_tracks[0][0][1])
    d_end = math.hypot(out_tracks[1][-1][0] - out_tracks[0][-1][0], out_tracks[1][-1][1] - out_tracks[0][-1][1])
    assert d_end > d_start + 100.0
    # Midpoint stays centered at (500, 400)
    for p0, p1 in zip(out_tracks[0], out_tracks[1]):
        assert abs((p0[0] + p1[0]) / 2.0 - 500.0) <= 1.0
        assert abs((p0[1] + p1[1]) / 2.0 - 400.0) <= 1.0

    # 2) Pinch in (contract -> zoom out)
    in_tracks = uia.compute_pinch_points(500, 400, 240, "in", angle_deg=0.0, steps=12)
    di_start = math.hypot(in_tracks[1][0][0] - in_tracks[0][0][0], in_tracks[1][0][1] - in_tracks[0][0][1])
    di_end = math.hypot(in_tracks[1][-1][0] - in_tracks[0][-1][0], in_tracks[1][-1][1] - in_tracks[0][-1][1])
    assert di_end < di_start - 100.0

    # 3) Rotate arc: constant radius & exact 90-degree sweep
    rot_tracks = uia.compute_rotate_arc_points(600, 500, 120, 90.0, steps=20)
    assert len(rot_tracks) == 2 and len(rot_tracks[0]) == 21
    for p0, p1 in zip(rot_tracks[0], rot_tracks[1]):
        r0 = math.hypot(p0[0] - 600, p0[1] - 500)
        r1 = math.hypot(p1[0] - 600, p1[1] - 500)
        assert abs(r0 - 120.0) <= 2.0
        assert abs(r1 - 120.0) <= 2.0
        assert abs((p0[0] + p1[0]) / 2.0 - 600.0) <= 1.0
    assert rot_tracks[0][0] == (720, 500)
    assert rot_tracks[0][-1] == (600, 620)

    # 4) Multi-finger swipe (3 fingers up & 4 fingers right)
    up3 = uia.compute_multi_finger_tracks(800, 500, "up", 200, fingers=3, spacing_px=48, steps=10)
    assert len(up3) == 3 and all(len(t) == 11 for t in up3)
    # Fingers spaced horizontally by 48px, moving up by 200px
    assert up3[1][0][0] - up3[0][0][0] == 48
    assert up3[2][0][0] - up3[1][0][0] == 48
    assert up3[0][0][1] - up3[0][-1][1] == 200

    right4 = uia.compute_multi_finger_tracks(800, 500, "right", 300, fingers=4, spacing_px=40, steps=10)
    assert len(right4) == 4
    assert right4[1][0][1] - right4[0][0][1] == 40
    assert right4[0][-1][0] - right4[0][0][0] == 300


@pytest.mark.asyncio
async def test_v680_enhanced_click_hover_hold_xbuttons_modifiers(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    sent_batches: list[list[Any]] = []
    moved_calls: list[tuple[int, int, bool]] = []

    monkeypatch.setattr(uia.sys, "platform", "win32")
    monkeypatch.setattr(uia, "_send_inputs", lambda batch: sent_batches.append(list(batch)))
    monkeypatch.setattr(
        uia,
        "_move_cursor_smooth",
        lambda x, y, duration_sec=0.12, emit_move_input=False: moved_calls.append((int(x), int(y), bool(emit_move_input))),
    )
    monkeypatch.setattr(uia, "resolve_target_xy_sync", lambda x, y, monitor=None: (int(x), int(y), monitor or "virtual desktop"))
    monkeypatch.setattr(uia, "_sleep_abortable", lambda sec: None)
    monkeypatch.setattr(uia.time, "sleep", lambda sec: None)

    assert uia._mouse_button_flags("x1") == (uia._MOUSEEVENTF_XDOWN, uia._MOUSEEVENTF_XUP, uia._XBUTTON1)
    assert uia._mouse_button_flags("back") == (uia._MOUSEEVENTF_XDOWN, uia._MOUSEEVENTF_XUP, uia._XBUTTON1)
    assert uia._mouse_button_flags("x2") == (uia._MOUSEEVENTF_XDOWN, uia._MOUSEEVENTF_XUP, uia._XBUTTON2)
    assert uia._mouse_button_flags("forward") == (uia._MOUSEEVENTF_XDOWN, uia._MOUSEEVENTF_XUP, uia._XBUTTON2)

    # 1) Hover only (clicks=0) via PcMouseClickTool -> must NOT emit click input!
    click_tool = uia.PcMouseClickTool()
    schema = click_tool.spec.to_json_schema()
    assert set(schema["properties"]["button"]["enum"]) == {"left", "right", "middle", "x1", "x2"}
    assert "hold_ms" in schema["properties"] and "modifiers" in schema["properties"]

    ctx = _make_ctx(tmp_path)
    res_hover = await click_tool.execute({"x": 450, "y": 320, "clicks": 0}, ctx)
    assert res_hover.success and "Hovered" in res_hover.output
    assert len(sent_batches) == 0
    assert moved_calls[-1] == (450, 320, False)

    # 2) X1 back button click with Ctrl+Shift modifiers -> press Ctrl, Shift -> XDOWN/XUP -> release Shift, Ctrl
    sent_batches.clear()
    res_x1 = await click_tool.execute({"x": 100, "y": 200, "button": "x1", "clicks": 1, "modifiers": "ctrl+shift"}, ctx)
    assert res_x1.success
    assert len(sent_batches) == 3
    # Batch 0: press ctrl (0x11), shift (0x10)
    assert [ev.union.ki.wVk for ev in sent_batches[0]] == [0x11, 0x10]
    assert all((ev.union.ki.dwFlags & uia._KEYEVENTF_KEYUP) == 0 for ev in sent_batches[0])
    # Batch 1: XDOWN + XUP with XBUTTON1
    assert sent_batches[1][0].union.mi.dwFlags == uia._MOUSEEVENTF_XDOWN
    assert sent_batches[1][0].union.mi.mouseData == uia._XBUTTON1
    assert sent_batches[1][1].union.mi.dwFlags == uia._MOUSEEVENTF_XUP
    assert sent_batches[1][1].union.mi.mouseData == uia._XBUTTON1
    # Batch 2: release in reverse order (shift 0x10 then ctrl 0x11)
    assert [ev.union.ki.wVk for ev in sent_batches[2]] == [0x10, 0x11]
    assert all((ev.union.ki.dwFlags & uia._KEYEVENTF_KEYUP) != 0 for ev in sent_batches[2])

    # 3) Triple click
    sent_batches.clear()
    ok3, msg3 = uia.mouse_click_sync(300, 300, button="left", clicks=3)
    assert ok3 and "Triple-clicked" in msg3 and len(sent_batches) == 3

    # 4) Hold click (hold_ms=500) sends separate DOWN and UP batches
    sent_batches.clear()
    ok_h, msg_h = uia.mouse_click_sync(300, 300, button="right", clicks=1, hold_ms=500)
    assert ok_h and "Held right button for 500ms" in msg_h
    assert len(sent_batches) == 2
    assert sent_batches[0][0].union.mi.dwFlags == uia._MOUSEEVENTF_RIGHTDOWN
    assert sent_batches[1][0].union.mi.dwFlags == uia._MOUSEEVENTF_RIGHTUP

    # 5) PcLocateAndClickTool schema includes new params
    loc_click = uia.PcLocateAndClickTool()
    lc_props = loc_click.spec.to_json_schema()["properties"]
    assert set(lc_props["button"]["enum"]) == {"left", "right", "middle", "x1", "x2"}
    assert "hold_ms" in lc_props and "modifiers" in lc_props
    ctx.db.close()


@pytest.mark.asyncio
async def test_v680_mouse_drag_cross_monitor_waypoints_and_locate_and_drag(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    sent_batches: list[list[Any]] = []
    moved_calls: list[tuple[int, int, bool]] = []

    monkeypatch.setattr(uia.sys, "platform", "win32")
    monkeypatch.setattr(uia, "_send_inputs", lambda batch: sent_batches.append(list(batch)))
    monkeypatch.setattr(
        uia,
        "_move_cursor_smooth",
        lambda x, y, duration_sec=0.12, emit_move_input=False: moved_calls.append((int(x), int(y), bool(emit_move_input))),
    )
    monkeypatch.setattr(uia, "_sleep_abortable", lambda sec: None)
    monkeypatch.setattr(uia.time, "sleep", lambda sec: None)

    def _fake_resolve(x: float, y: float, monitor: str | None = None) -> tuple[int, int, str]:
        if str(monitor) in ("1", "left"):
            return (int(-1920 + 1920 * x / 1000.0), int(1080 * y / 1000.0), "Monitor 1 (Left)")
        if str(monitor) in ("2", "right"):
            return (int(1920 * x / 1000.0), int(1080 * y / 1000.0), "Monitor 2 (Right)")
        return (int(x), int(y), "virtual desktop")

    monkeypatch.setattr(uia, "resolve_target_xy_sync", _fake_resolve)

    # 1) Cross-monitor drag with waypoints, middle button, and Alt modifier via PcMouseDragTool
    drag_tool = uia.PcMouseDragTool()
    d_props = drag_tool.spec.to_json_schema()["properties"]
    for req_param in ("end_monitor", "duration_ms", "hold_before_drag_ms", "modifiers", "waypoints_json"):
        assert req_param in d_props
    assert set(d_props["button"]["enum"]) == {"left", "right", "middle"}

    ctx = _make_ctx(tmp_path)
    res = await drag_tool.execute(
        {
            "start_x": 500,
            "start_y": 500,
            "end_x": 500,
            "end_y": 500,
            "monitor": "1",
            "end_monitor": "2",
            "button": "middle",
            "modifiers": "alt",
            "hold_before_drag_ms": 120,
            "duration_ms": 400,
            "waypoints_json": "[[750, 300]]",
        },
        ctx,
    )
    assert res.success
    assert "Monitor 1" in res.output and "Monitor 2" in res.output and "1 waypoint" in res.output
    # Initial move uses emit_move_input=False; drag moves use emit_move_input=True!
    assert moved_calls[0] == (-960, 540, False)
    assert moved_calls[1][2] is True
    assert moved_calls[-1] == (960, 540, True)
    # Modifier pressed -> button DOWN -> button UP -> modifier released
    assert sent_batches[0][0].union.ki.wVk == 0x12
    assert sent_batches[1][0].union.mi.dwFlags == uia._MOUSEEVENTF_MIDDLEDOWN
    assert sent_batches[-2][0].union.mi.dwFlags == uia._MOUSEEVENTF_MIDDLEUP
    assert sent_batches[-1][0].union.ki.wVk == 0x12
    assert (sent_batches[-1][0].union.ki.dwFlags & uia._KEYEVENTF_KEYUP) != 0

    # 2) Finally cleanup guarantee when abort triggers mid-drag
    sent_batches.clear()
    abort_evt = threading.Event()
    uia.set_abort_event(abort_evt)
    orig_move = uia._move_cursor_smooth

    def _aborting_move(x, y, duration_sec=0.12, emit_move_input=False):
        if emit_move_input:
            abort_evt.set()
        orig_move(x, y, duration_sec, emit_move_input)

    monkeypatch.setattr(uia, "_move_cursor_smooth", _aborting_move)
    abort_evt.clear()
    try:
        ok_ab, msg_ab = uia.mouse_drag_sync(100, 100, 500, 500, button="left", modifiers="ctrl")
        assert ok_ab is False and "cancelled" in msg_ab.lower()
        # Verify BOTH LEFTUP and Ctrl KEYUP were still emitted in finally!
        up_flags = [ev.union.mi.dwFlags for b in sent_batches for ev in b if ev.type == uia._INPUT_MOUSE]
        assert uia._MOUSEEVENTF_LEFTDOWN in up_flags and uia._MOUSEEVENTF_LEFTUP in up_flags
        key_ups = [ev.union.ki.wVk for b in sent_batches for ev in b if ev.type == uia._INPUT_KEYBOARD and (ev.union.ki.dwFlags & uia._KEYEVENTF_KEYUP)]
        assert 0x11 in key_ups
    finally:
        uia.set_abort_event(None)
    monkeypatch.setattr(uia, "_move_cursor_smooth", orig_move)

    # 3) PcLocateAndDragTool: ONE Vision call for cross-monitor drag + risky keyword confirmation + Privacy Shield
    loc_drag = uia.PcLocateAndDragTool()
    need_conf, _ = loc_drag.requires_confirmation({"from_target": "old.zip", "to_target": "empty recycle bin"})
    assert need_conf is True

    monkeypatch.setattr(uia, "wait_post_navigation_settle", lambda: 0.0)
    monkeypatch.setattr(uia, "capture_monitors_jpeg_sync", lambda mon="all", max_w=1600: [("Monitor 1", b"jpg1"), ("Monitor 2", b"jpg2")])

    # Privacy Shield blocks sensitive foreground window
    monkeypatch.setattr(uia, "get_foreground_window_title", lambda: "1Password Vault")
    res_priv = await loc_drag.execute({"from_target": "item", "to_target": "folder"}, ctx)
    assert not res_priv.success and "Privacy Shield" in res_priv.output

    # Normal cross-monitor Vision drag in ONE Vision call
    monkeypatch.setattr(uia, "get_foreground_window_title", lambda: "File Explorer")
    vision_json = json.dumps(
        {
            "found": True,
            "from": {"monitor_number": 1, "box_2d": [200, 100, 260, 200], "label": "report.pdf"},
            "to": {"monitor_number": 2, "box_2d": [400, 600, 480, 700], "label": "Downloads"},
            "is_sensitive": False,
        }
    )
    ctx_v = _make_ctx(tmp_path / "v1", vision_reply=vision_json)
    moved_calls.clear()
    res_v = await loc_drag.execute({"from_target": "report.pdf", "to_target": "Downloads folder"}, ctx_v)
    assert res_v.success
    assert len(ctx_v._vision_calls) == 1  # ONE single Gemini Vision call!
    assert "report.pdf" in res_v.output and "Downloads" in res_v.output
    assert moved_calls[0][0] < 0 and moved_calls[-1][0] > 0  # dragged from left negative-X monitor to right monitor!

    # Relative directional drag (no to_target)
    rel_json = json.dumps({"found": True, "from": {"monitor_number": 2, "box_2d": [480, 200, 520, 240], "label": "brightness slider"}})
    ctx_rel = _make_ctx(tmp_path / "v2", vision_reply=rel_json)
    moved_calls.clear()
    res_rel = await loc_drag.execute({"from_target": "brightness slider", "direction": "right", "distance": "medium"}, ctx_rel)
    assert res_rel.success and "brightness slider" in res_rel.output
    assert moved_calls[-1][0] > moved_calls[0][0]

    ctx.db.close()
    ctx_v.db.close()
    ctx_rel.db.close()


@pytest.mark.asyncio
async def test_v680_touch_gesture_pinch_zoom_key_hold_and_fallbacks(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    sent_batches: list[list[Any]] = []
    touch_calls: list[tuple[int, int]] = []
    hotkeys_called: list[tuple[str, int, int]] = []

    monkeypatch.setattr(uia.sys, "platform", "win32")
    monkeypatch.setattr(uia, "_send_inputs", lambda batch: sent_batches.append(list(batch)))
    monkeypatch.setattr(uia, "_move_cursor_smooth", lambda x, y, duration_sec=0.12, emit_move_input=False: None)
    monkeypatch.setattr(uia, "_get_cursor_pos", lambda: (500, 400))
    monkeypatch.setattr(uia, "resolve_target_xy_sync", lambda x, y, monitor=None: (int(x), int(y), monitor or "virtual desktop"))
    monkeypatch.setattr(uia, "_sleep_abortable", lambda sec: None)
    monkeypatch.setattr(uia.time, "sleep", lambda sec: None)

    # 1) pinch_zoom_sync auto -> Ctrl+Wheel up for 'out', down for 'in', Ctrl released in finally
    ok_z, msg_z = uia.pinch_zoom_sync(direction="out", amount="small", x=400, y=300, method="auto")
    assert ok_z and "Zoomed in" in msg_z
    # First batch Ctrl down, 2 wheel batches (+120), last batch Ctrl up
    assert sent_batches[0][0].union.ki.wVk == 0x11
    wheel_deltas = [
        ctypes.c_int32(b[0].union.mi.mouseData).value
        for b in sent_batches
        if b[0].type == uia._INPUT_MOUSE and b[0].union.mi.dwFlags == uia._MOUSEEVENTF_WHEEL
    ]
    assert wheel_deltas == [120, 120]
    assert sent_batches[-1][0].union.ki.wVk == 0x11
    assert (sent_batches[-1][0].union.ki.dwFlags & uia._KEYEVENTF_KEYUP) != 0

    # 2) pinch_zoom_sync method='touch' falls back automatically to Ctrl+Wheel if touch injection fails
    sent_batches.clear()
    monkeypatch.setattr(uia, "_inject_multi_touch_tracks_sync", lambda tracks, duration_ms=360: (False, "no touch"))
    ok_fb, msg_fb = uia.pinch_zoom_sync(direction="in", amount=3, method="touch")
    assert ok_fb and "Ctrl+Wheel" in msg_fb
    wheel_deltas_in = [
        ctypes.c_int32(b[0].union.mi.mouseData).value
        for b in sent_batches
        if b[0].type == uia._INPUT_MOUSE and b[0].union.mi.dwFlags == uia._MOUSEEVENTF_WHEEL
    ]
    assert wheel_deltas_in == [-120, -120, -120]

    # 3) PcPressHotkeyTool with hold_ms & repeat
    hk_tool = uia.PcPressHotkeyTool()
    hk_props = hk_tool.spec.to_json_schema()["properties"]
    assert "hold_ms" in hk_props and "repeat" in hk_props
    sent_batches.clear()
    ctx = _make_ctx(tmp_path)
    res_hk = await hk_tool.execute({"keys": "w", "hold_ms": 400, "repeat": 2}, ctx)
    assert res_hk.success and "400ms" in res_hk.output and "2x" in res_hk.output
    # 2 repetitions -> 4 batches (down, up, down, up)
    assert len(sent_batches) == 4
    assert sent_batches[0][0].union.ki.wVk == ord("W")
    assert (sent_batches[1][0].union.ki.dwFlags & uia._KEYEVENTF_KEYUP) != 0

    # 4) PcTouchGestureTool schema & all gesture paths
    g_tool = uia.PcTouchGestureTool()
    g_enum = set(g_tool.spec.to_json_schema()["properties"]["gesture"]["enum"])
    assert g_enum == {
        "pinch_out",
        "pinch_in",
        "rotate",
        "two_finger_swipe",
        "three_finger_swipe",
        "four_finger_swipe",
        "hover",
        "mouse_hold",
        "key_hold",
        "path_drag",
    }

    # Test 3-finger & 4-finger desktop shortcut fallback when touch fails under method='auto'
    orig_press = uia.press_hotkey_sync

    def _spy_hotkey(k: str, hold_ms: int = 0, repeat: int = 1):
        hotkeys_called.append((k, hold_ms, repeat))
        return True, f"Pressed hotkey '{k}'."

    monkeypatch.setattr(uia, "press_hotkey_sync", _spy_hotkey)
    for d, expected_hk in (("up", "win+tab"), ("down", "win+d"), ("left", "win+ctrl+left"), ("right", "win+ctrl+right")):
        res_sw = await g_tool.execute({"gesture": "three_finger_swipe", "direction": d, "method": "auto"}, ctx)
        assert res_sw.success and expected_hk in res_sw.output
    assert [k for k, _, _ in hotkeys_called] == ["win+tab", "win+d", "win+ctrl+left", "win+ctrl+right"]

    # Explicit method='shortcut' for four_finger_swipe
    res_4f = await g_tool.execute({"gesture": "four_finger_swipe", "direction": "right", "method": "shortcut"}, ctx)
    assert res_4f.success and "win+ctrl+right" in res_4f.output

    # Test native multi-touch path succeeding for rotate & two_finger_swipe
    def _ok_touch(tracks, duration_ms=360):
        touch_calls.append((len(tracks), len(tracks[0])))
        return True, f"Injected {len(tracks)}-finger gesture."

    monkeypatch.setattr(uia, "_inject_multi_touch_tracks_sync", _ok_touch)
    res_rot = await g_tool.execute({"gesture": "rotate", "degrees": -90, "x": 600, "y": 500}, ctx)
    assert res_rot.success and "-90" in res_rot.output
    assert touch_calls[-1][0] == 2

    res_2f = await g_tool.execute({"gesture": "two_finger_swipe", "direction": "down"}, ctx)
    assert res_2f.success and "2-finger swipe down" in res_2f.output

    # Test hover, mouse_hold, key_hold, path_drag via PcTouchGestureTool
    monkeypatch.setattr(uia, "press_hotkey_sync", orig_press)
    res_h = await g_tool.execute({"gesture": "hover", "x": 200, "y": 250}, ctx)
    assert res_h.success and "Hovered" in res_h.output

    res_mh = await g_tool.execute({"gesture": "mouse_hold", "x": 300, "y": 300, "duration_ms": 700, "button": "left"}, ctx)
    assert res_mh.success and "700ms" in res_mh.output

    res_kh = await g_tool.execute({"gesture": "key_hold", "keys": "space", "duration_ms": 600}, ctx)
    assert res_kh.success and "600ms" in res_kh.output

    res_pd = await g_tool.execute({"gesture": "path_drag", "waypoints_json": "[[100,100],[250,180],[400,120]]"}, ctx)
    assert res_pd.success and "1 waypoint" in res_pd.output

    ctx.db.close()


@pytest.mark.asyncio
async def test_v680_window_control_multi_monitor_snaps_and_move_resize(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    # 1) Pure-math verification on negative-X left monitor (-1920, 0, 1920, 1040)
    work = (-1920, 0, 1920, 1040)
    assert wa.compute_window_rect_for_action("snap_left", work) == (-1920, 0, 960, 1040)
    assert wa.compute_window_rect_for_action("snap_right", work) == (-960, 0, 960, 1040)
    assert wa.compute_window_rect_for_action("snap_top", work) == (-1920, 0, 1920, 520)
    assert wa.compute_window_rect_for_action("snap_bottom", work) == (-1920, 520, 1920, 520)
    assert wa.compute_window_rect_for_action("snap_top_left", work) == (-1920, 0, 960, 520)
    assert wa.compute_window_rect_for_action("snap_top_right", work) == (-960, 0, 960, 520)
    assert wa.compute_window_rect_for_action("snap_bottom_left", work) == (-1920, 520, 960, 520)
    assert wa.compute_window_rect_for_action("snap_bottom_right", work) == (-960, 520, 960, 520)

    # Center preserves window size centered inside negative-X work area
    assert wa.compute_window_rect_for_action("center", work, current_rect=(100, 100, 1000, 600)) == (-1460, 220, 1000, 600)

    # move_resize in normalized 0..1000 mode on negative-X monitor
    assert wa.compute_window_rect_for_action(
        "move_resize", work, x=250, y=100, width=500, height=500, normalized=True
    ) == (-1440, 104, 960, 520)

    # move_resize in direct pixel mode
    assert wa.compute_window_rect_for_action(
        "move_resize", work, x=-1800, y=50, width=800, height=600, normalized=False
    ) == (-1800, 50, 800, 600)

    # 2) Mocked Win32 execution through PcWindowControlTool (zero real OS window moves)
    tool = wa.PcWindowControlTool()
    schema = tool.spec.to_json_schema()
    actions = set(schema["properties"]["action"]["enum"])
    assert actions == set(wa.WINDOW_CONTROL_ACTIONS)
    for req_act in (
        "restore",
        "move_to_monitor",
        "move_resize",
        "snap_top_left",
        "snap_top_right",
        "snap_bottom_left",
        "snap_bottom_right",
        "snap_top",
        "snap_bottom",
        "center",
    ):
        assert req_act in actions
    for opt_param in ("monitor", "x", "y", "width", "height"):
        assert opt_param in schema["properties"]

    moved_ops: list[tuple[int, int, int, int, int]] = []
    shown_ops: list[tuple[int, int]] = []

    class _FakeUser32:
        def ShowWindow(self, hwnd, cmd):
            shown_ops.append((int(hwnd), int(cmd)))
            return 1

        def MoveWindow(self, hwnd, x, y, w, h, repaint):
            moved_ops.append((int(hwnd), int(x), int(y), int(w), int(h)))
            return 1

        def IsZoomed(self, hwnd):
            return 0

        def GetWindowRect(self, hwnd, rect_ptr):
            return 0

        def PostMessageW(self, hwnd, msg, wp, lp):
            return 1

    monkeypatch.setattr(wa.sys, "platform", "win32")
    monkeypatch.setattr(wa, "list_visible_windows_sync", lambda: [{"hwnd": 4242, "title": "Google Chrome", "pid": 999}])
    monkeypatch.setattr(wa, "_force_foreground_window", lambda hwnd: None)
    monkeypatch.setattr(
        wa,
        "_resolve_monitor_work_area_sync",
        lambda monitor=None, hwnd=None: (-1920, 0, 1920, 1040, "Monitor 1 (Left, Secondary, 1920x1080)"),
    )
    monkeypatch.setattr(wa.ctypes, "windll", SimpleNamespace(user32=_FakeUser32()))

    ctx = _make_ctx(tmp_path)
    res_q = await tool.execute({"window_title": "Chrome", "action": "snap_bottom_right", "monitor": "left"}, ctx)
    assert res_q.success and "Monitor 1" in res_q.output
    assert moved_ops[-1] == (4242, -960, 520, 960, 520)

    res_mv = await tool.execute({"window_title": "Chrome", "action": "move_to_monitor", "monitor": "left"}, ctx)
    assert res_mv.success and "Moved 'Google Chrome' to Monitor 1" in res_mv.output

    res_rst = await tool.execute({"window_title": "Chrome", "action": "restore"}, ctx)
    assert res_rst.success and "Restored" in res_rst.output
    assert shown_ops[-1] == (4242, wa._SW_RESTORE)
    ctx.db.close()


def test_v680_gemini_live_curation_tool_registration_and_persona(tmp_path: Path) -> None:
    assert MAX_LIVE_TOOLS == 57
    assert len(CURATED_LIVE_TOOL_NAMES) == 57

    expected_movement_tools = (
        "pc_locate_and_click",
        "pc_locate_and_drag",
        "pc_mouse_drag",
        "pc_touch_gesture",
        "pc_mouse_click",
        "pc_mouse_move",
        "pc_press_hotkey",
        "pc_scroll",
        "pc_window_control",
    )
    for tname in expected_movement_tools:
        assert tname in CURATED_LIVE_TOOL_NAMES, f"{tname} missing from CURATED_LIVE_TOOL_NAMES"

    uia_names = {t.spec.name for t in uia.uia_pilot_tools()}
    assert "pc_locate_and_drag" in uia_names
    assert "pc_touch_gesture" in uia_names

    store = SettingsStore(tmp_path / "live_v68.json")
    db = JarvisDatabase(tmp_path / "live_v68.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    all_specs = app.state.runtime.registry.specs()
    live_names = [sp.name for sp in select_live_tools(all_specs)]
    assert len(live_names) <= MAX_LIVE_TOOLS
    for tname in expected_movement_tools:
        assert tname in live_names, f"{tname} dropped by select_live_tools"

    prompt = build_system_prompt(store.current, "CPU 5%", "Not connected.", [], [])
    for snippet in (
        "pc_locate_and_click",
        "pc_locate_and_drag",
        "pc_mouse_drag",
        "pc_touch_gesture",
        "pinch_out",
        "pinch_in",
        "move_to_monitor",
        "snap_top_left",
        "hold_ms",
    ):
        assert snippet in prompt, f"Persona missing movement guidance for '{snippet}'"
    db.close()
