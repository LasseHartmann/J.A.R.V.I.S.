"""Desktop Screen Vision via mss (<15ms capture) + Privacy Shield + Gemini 4 Vision."""

from __future__ import annotations

import asyncio
import io
from typing import Any

from PIL import Image

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .telemetry import get_foreground_window_title

_SENSITIVE_WINDOW_KEYWORDS = (
    "1password",
    "bitwarden",
    "keepass",
    "lastpass",
    "dashlane",
    "nordpass",
    "proton pass",
    "password",
    "passwort",
    "private browsing",
    "inprivate",
    "incognito",
    "online banking",
    "sparkasse",
    "deutsche bank",
    "commerzbank",
    "dkb",
    "ing-diba",
    "n26",
    "paypal",
    "revolut",
    "credential",
    "recovery phrase",
    "seed phrase",
)


def is_window_privacy_protected(window_title: str) -> bool:
    low = (window_title or "").lower()
    return any(kw in low for kw in _SENSITIVE_WINDOW_KEYWORDS)


def capture_screen_jpeg_sync(monitor_index: int = 1, max_width: int = 1280) -> bytes:
    import mss

    with mss.mss() as sct:
        idx = monitor_index if 0 <= monitor_index < len(sct.monitors) else 1
        shot = sct.grab(sct.monitors[idx])
        img = Image.frombytes("RGB", shot.size, shot.bgra, "raw", "BGRX")
        if img.width > max_width:
            ratio = max_width / float(img.width)
            img = img.resize((max_width, max(1, int(img.height * ratio))), Image.Resampling.LANCZOS)
        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=78, optimize=True)
        return buf.getvalue()


class PcAnalyzeScreenVisionTool(JarvisTool):
    spec = ToolSpec(
        name="pc_analyze_screen_vision",
        description=(
            "Captures the current Windows desktop screen and analyzes it with Gemini 4 Vision. "
            "Use whenever the user asks what is on their screen, asks to explain code/errors/charts, "
            "read text/images, or translate visible desktop content. Automatically respects privacy shield."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "question",
                "string",
                "What to inspect or answer about the current desktop screen.",
                required=True,
            ),
            ToolParam(
                "monitor",
                "integer",
                "Monitor index (1 = primary monitor, 0 = all monitors combined). Defaults to 1.",
            ),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        question = str(args.get("question") or "Describe what is currently visible on the screen.").strip()
        monitor = int(args.get("monitor") or 1)

        active_title = await asyncio.to_thread(get_foreground_window_title)
        if is_window_privacy_protected(active_title):
            return ToolResult.fail(
                f"Screen Vision blocked by Jarvis Privacy Shield because the active window ('{active_title}') "
                "appears to be a password manager, private browser, or banking session."
            )

        if not ctx.settings_store.current.gemini_api_key.strip():
            return ToolResult.fail("Gemini API key is required for Desktop Screen Vision.")

        jpeg = await asyncio.to_thread(capture_screen_jpeg_sync, monitor)
        gemini = ctx.gemini_factory()
        analysis = await gemini.analyze_image(
            jpeg_bytes=jpeg,
            prompt=f"Active window title: '{active_title}'. User question: {question}",
        )
        return ToolResult.ok(analysis)
