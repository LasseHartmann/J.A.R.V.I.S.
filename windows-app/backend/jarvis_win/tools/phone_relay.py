"""Laptop -> Linked Android Smartphone relay tools (status, loud locator ring, remote directives)."""

from __future__ import annotations

from typing import Any

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec


class PhoneGetStatusTool(JarvisTool):
    spec = ToolSpec(
        name="phone_get_status",
        description="Returns live telemetry from the linked Android smartphone (connection state, battery %, charging, network, upcoming reminders).",
        risk_level=RiskLevel.SAFE,
        params=[],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("No smartphone is currently connected. Scan the QR code in Jarvis Android Settings to link.")
        return ToolResult.ok(hub.phone_status_summary(), data=hub.phone_status)


class PhoneRingTool(JarvisTool):
    spec = ToolSpec(
        name="phone_ring",
        description="Triggers a loud Stark locator chime on the linked smartphone so the user can find it even in silent mode.",
        risk_level=RiskLevel.SAFE,
        params=[],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Your phone is not currently linked over Wi-Fi/Tailscale.")
        ok, msg = await hub.relay_to_phone("ring_locator", {})
        return ToolResult(success=ok, output=msg)


class PhoneRunDirectiveTool(JarvisTool):
    spec = ToolSpec(
        name="phone_run_directive",
        description=(
            "Forwards a natural-language task or command to Jarvis on the linked smartphone "
            "(e.g. 'send a WhatsApp to Mom saying I am on my way', 'switch Spotify to Echo Show', "
            "'turn on flashlight', 'navigate to Hauptbahnhof', 'call Dad')."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "directive",
                "string",
                "The exact command or request for Jarvis on the smartphone to execute.",
                required=True,
            )
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        directive = str(args.get("directive") or "").strip()
        if not directive:
            return ToolResult.fail("Missing directive for phone.")
        hub = ctx.phone_hub
        if hub is None or not hub.is_phone_connected:
            return ToolResult.fail("Smartphone is not currently connected. Open Jarvis on your phone or scan the QR code.")
        ok, msg = await hub.relay_to_phone("run_directive", {"directive": directive}, timeout_sec=35.0)
        return ToolResult(success=ok, output=msg)


def phone_relay_tools() -> list[JarvisTool]:
    return [PhoneGetStatusTool(), PhoneRingTool(), PhoneRunDirectiveTool()]
