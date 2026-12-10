"""
Windows Multi-Camera Vision access (ALL integrated, USB, and virtual cameras).
Uses OpenCV with Windows Media Foundation (CAP_MSMF) + OPENCV_VIDEOIO_MSMF_ENABLE_HW_TRANSFORMS=0
for fast (<0.5s) multi-camera capture, 0 MB GPU VRAM, and immediate webcam LED release.
"""

from __future__ import annotations

import asyncio
import io
import json
import os
import subprocess
import sys
import time
from typing import Any

# Prevents the 15-20s Windows MSMF hardware-transform open stall seen on many USB webcams
os.environ.setdefault("OPENCV_VIDEOIO_MSMF_ENABLE_HW_TRANSFORMS", "0")
os.environ.setdefault("OPENCV_LOG_LEVEL", "ERROR")

from PIL import Image

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec

_camera_cache: tuple[float, list[dict[str, Any]]] = (0.0, [])


def _query_pnp_camera_names() -> list[str]:
    """Queries Windows PnP for human-readable camera device names (integrated, USB, virtual)."""
    if sys.platform != "win32":
        return []
    try:
        ps = (
            "$devs = Get-PnpDevice -Class Camera -Status OK -ErrorAction SilentlyContinue | "
            "Select-Object -ExpandProperty FriendlyName; "
            "if ($devs) { @($devs) | ConvertTo-Json -Compress }"
        )
        out = subprocess.check_output(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", ps],
            stderr=subprocess.DEVNULL,
            timeout=4,
            creationflags=subprocess.CREATE_NO_WINDOW,
        ).decode("utf-8", errors="ignore").strip()
        if not out:
            return []
        parsed = json.loads(out)
        if isinstance(parsed, str):
            return [parsed]
        if isinstance(parsed, list):
            return [str(x) for x in parsed if x]
    except Exception:
        pass
    return []


def _open_capture(idx: int) -> Any:
    import cv2

    if sys.platform == "win32":
        cap = cv2.VideoCapture(idx, cv2.CAP_MSMF)
        if cap is not None and cap.isOpened():
            return cap
        if cap is not None:
            cap.release()
    return cv2.VideoCapture(idx, cv2.CAP_ANY)


def list_cameras_sync(max_probe: int = 8, force_refresh: bool = False) -> list[dict[str, Any]]:
    """Probes all accessible Windows cameras (integrated, USB, virtual) and caches for 90s."""
    global _camera_cache
    now = time.monotonic()
    if not force_refresh and (now - _camera_cache[0]) < 90.0 and _camera_cache[1]:
        return list(_camera_cache[1])

    friendly_names = _query_pnp_camera_names()
    found: list[dict[str, Any]] = []
    consecutive_misses = 0

    for idx in range(max_probe):
        cap = None
        try:
            cap = _open_capture(idx)
            if cap is not None and cap.isOpened():
                ok, frame = cap.read()
                if ok and frame is not None and frame.size > 0:
                    h, w = frame.shape[:2]
                    name = friendly_names[len(found)] if len(found) < len(friendly_names) else f"Camera {idx}"
                    found.append({"index": idx, "name": name, "width": int(w), "height": int(h)})
                    consecutive_misses = 0
                    continue
            consecutive_misses += 1
            if consecutive_misses >= 2 and idx >= 2:
                break
        except Exception:
            consecutive_misses += 1
        finally:
            if cap is not None:
                try:
                    cap.release()
                except Exception:
                    pass

    _camera_cache = (now, found)
    return list(found)


def capture_camera_jpegs_sync(
    camera_selector: str | int | None = "0",
    max_width: int = 1280,
) -> list[tuple[str, bytes]]:
    """
    Captures one or ALL available Windows cameras as crisp auto-exposed JPEGs.
    Supports camera_selector='0', '1', '2', 'all', or a friendly name substring (e.g. 'usb', 'webcam').
    """
    import cv2

    sel = "0" if camera_selector is None else str(camera_selector).strip().lower()
    chosen: list[dict[str, Any]]

    if sel.isdigit() and not _camera_cache[1]:
        # Fast direct open for numeric index without probing all other cameras first
        idx = int(sel)
        names = _query_pnp_camera_names()
        label_name = names[idx] if idx < len(names) else f"Camera {idx}"
        chosen = [{"index": idx, "name": label_name}]
    else:
        cams = list_cameras_sync()
        if not cams:
            return []
        if sel in ("all", "both", "every"):
            chosen = cams
        elif sel.isdigit():
            idx = int(sel)
            match = [c for c in cams if c["index"] == idx]
            chosen = match if match else ([cams[idx]] if 0 <= idx < len(cams) else cams[:1])
        else:
            matched = [c for c in cams if sel in c["name"].lower()]
            chosen = matched if matched else cams[:1]

    results: list[tuple[str, bytes]] = []
    for c in chosen:
        cap = None
        try:
            cap = _open_capture(int(c["index"]))
            if cap is None or not cap.isOpened():
                continue
            cap.set(cv2.CAP_PROP_FRAME_WIDTH, 1280)
            cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 720)
            frame = None
            for _ in range(5):
                ok, f = cap.read()
                if ok and f is not None and f.size > 0:
                    frame = f
                time.sleep(0.04)
            if frame is None:
                continue
            rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
            img = Image.fromarray(rgb)
            if img.width > max_width:
                ratio = max_width / float(img.width)
                img = img.resize((max_width, max(1, int(img.height * ratio))), Image.Resampling.LANCZOS)
            buf = io.BytesIO()
            img.save(buf, format="JPEG", quality=82, optimize=True)
            label = f"Camera {c['index']} ({c['name']}, {img.width}x{img.height})"
            results.append((label, buf.getvalue()))
        except Exception:
            continue
        finally:
            if cap is not None:
                try:
                    cap.release()
                except Exception:
                    pass
    return results


class PcListCamerasTool(JarvisTool):
    spec = ToolSpec(
        name="pc_list_cameras",
        description="Lists all available cameras connected to this Windows PC (integrated webcam, USB webcams, virtual cameras).",
        risk_level=RiskLevel.SAFE,
        params=[],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        cams = await asyncio.to_thread(list_cameras_sync, 8, True)
        if not cams:
            return ToolResult.ok("No available cameras detected on this PC.")
        lines = [f"- Camera {c['index']}: {c['name']} ({c['width']}x{c['height']})" for c in cams]
        return ToolResult.ok("Available Windows cameras:\n" + "\n".join(lines), data={"cameras": cams})


class PcLookWithCameraTool(JarvisTool):
    spec = ToolSpec(
        name="pc_look_with_camera",
        description=(
            "Captures a photo from connected Windows camera(s) AND ALSO scans the desktop screen(s) in parallel "
            "(include_screen=true default) with Gemini 4 Vision — ONLY for visual identification questions where the subject "
            "may be in front of the webcam OR on screen ('what breed is this cat?', 'what car is this?', 'what am I holding?'). "
            "NEVER call pc_look_with_camera to search apps, browse Photos/Gallery, find files to open, or click UI elements — "
            "use pc_locate_and_click, pc_search_files, or screen-only pc_analyze_screen_vision instead. "
            "Set include_screen=false for camera-only; pass camera='all' to inspect all connected PC cameras at once."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("question", "string", "What to look at, identify, read, or describe from the camera and/or screen.", required=True),
            ToolParam(
                "camera",
                "string",
                "Camera index ('0', '1', '2'), camera name substring (e.g. 'usb', 'webcam'), or 'all' to view every camera simultaneously. Defaults to 'all'.",
            ),
            ToolParam(
                "include_screen",
                "boolean",
                "When true (default), ALSO captures connected Windows monitor(s) (with Privacy Shield) in parallel so subjects shown on screen are identified just as seamlessly as objects in front of the webcam. Set false for camera-only.",
            ),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        question = str(args.get("question") or "Describe what is visible on the screen or through the camera.").strip()
        cam_sel = args.get("camera")
        raw_inc = args.get("include_screen", True)
        include_screen = raw_inc if isinstance(raw_inc, bool) else str(raw_inc).strip().lower() not in ("false", "0", "no")
        if not ctx.settings_store.current.gemini_api_key.strip():
            return ToolResult.fail("Gemini API key is required for Camera Vision.")

        async def _capture_screen_safe() -> list[tuple[str, bytes]]:
            if not include_screen:
                return []
            try:
                from .windows_vision import (
                    capture_monitors_jpeg_sync,
                    get_foreground_window_title,
                    is_window_privacy_protected,
                )

                active_title = await asyncio.to_thread(get_foreground_window_title)
                if is_window_privacy_protected(active_title):
                    return []
                return await asyncio.to_thread(capture_monitors_jpeg_sync, "all")
            except Exception:
                return []

        cam_captures, screen_captures = await asyncio.gather(
            asyncio.to_thread(capture_camera_jpegs_sync, cam_sel if cam_sel is not None else "all"),
            _capture_screen_safe(),
        )
        all_captures: list[tuple[str, bytes]] = list(screen_captures) + list(cam_captures)
        if not all_captures:
            return ToolResult.fail(
                "No accessible Windows camera or desktop screen could capture a frame. Ensure no other app exclusively locks the camera and permissions are allowed."
            )
        labels = ", ".join(lbl for lbl, _ in all_captures)
        is_dual = bool(screen_captures and cam_captures)
        sys_inst = (
            "You are J.A.R.V.I.S. Dual-Source Visual Core. You have BOTH the user's Windows desktop screen(s) AND their webcam view(s). "
            "Inspect ALL images and determine which view actually shows what the user is asking about (e.g. a photo/video on screen vs. a real-world object in front of the webcam — ignore irrelevant blank walls or UI). "
            "Answer concisely and accurately in plain text."
            if is_dual
            else "You are J.A.R.V.I.S. visual analysis module. Describe what is shown concisely and accurately."
        )
        analysis = await ctx.gemini_factory().analyze_images(
            images=all_captures,
            prompt=f"Captured from: {labels}. User question: {question}",
            system_instruction=sys_inst,
        )
        return ToolResult.ok(
            analysis,
            data={
                "cameras_captured": [lbl for lbl, _ in cam_captures],
                "monitors_captured": [lbl for lbl, _ in screen_captures],
            },
        )


def camera_tools() -> list[JarvisTool]:
    return [PcListCamerasTool(), PcLookWithCameraTool()]
