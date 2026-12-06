"""Base tool contract, risk tiers, and Gemini/OpenAI JSON Schema generation."""

from __future__ import annotations

from dataclasses import dataclass, field
from enum import Enum
from typing import Any, Awaitable, Callable


class RiskLevel(str, Enum):
    SAFE = "SAFE"
    SENSITIVE = "SENSITIVE"
    CRITICAL = "CRITICAL"


@dataclass
class ToolParam:
    name: str
    type: str  # "string", "integer", "number", "boolean"
    description: str
    required: bool = False
    enum: list[str] | None = None


@dataclass
class ToolSpec:
    name: str
    description: str
    risk_level: RiskLevel = RiskLevel.SAFE
    params: list[ToolParam] = field(default_factory=list)

    def to_json_schema(self) -> dict[str, Any]:
        props: dict[str, Any] = {}
        req: list[str] = []
        for p in self.params:
            entry: dict[str, Any] = {"type": p.type, "description": p.description}
            if p.enum:
                entry["enum"] = p.enum
            props[p.name] = entry
            if p.required:
                req.append(p.name)
        schema: dict[str, Any] = {"type": "object", "properties": props}
        if req:
            schema["required"] = req
        return schema


@dataclass
class ToolResult:
    success: bool
    output: str
    data: dict[str, Any] | None = None

    @classmethod
    def ok(cls, output: str, data: dict[str, Any] | None = None) -> "ToolResult":
        return cls(success=True, output=output, data=data)

    @classmethod
    def fail(cls, output: str, data: dict[str, Any] | None = None) -> "ToolResult":
        return cls(success=False, output=output, data=data)


@dataclass
class ToolContext:
    settings_store: Any
    db: Any
    gemini_factory: Callable[[], Any]
    phone_hub: Any
    notify_ui: Callable[[dict[str, Any]], Awaitable[None]] | None = None
    orchestrator: Any = None
    is_live_voice: bool = False
    image_canvas_manager: Any = None
    web_app_manager: Any = None
    notes_manager: Any = None


class JarvisTool:
    spec: ToolSpec

    def requires_confirmation(self, args: dict[str, Any], safety_mode: str = "AUTONOMOUS") -> tuple[bool, str]:
        """
        Default confirmation policy:
          - CRITICAL always requires confirmation
          - SENSITIVE requires confirmation in AUTONOMOUS / BALANCED / STRICT
          - SAFE auto-runs in AUTONOMOUS (confirm in STRICT)
        Subclasses may override to inspect args dynamically (e.g. destructive UI clicks).
        """
        risk = self.spec.risk_level
        mode = (safety_mode or "AUTONOMOUS").upper()
        if risk == RiskLevel.CRITICAL:
            return True, self.confirmation_summary(args)
        if risk == RiskLevel.SENSITIVE:
            return True, self.confirmation_summary(args)
        if mode == "STRICT":
            return True, self.confirmation_summary(args)
        return False, ""

    def confirmation_summary(self, args: dict[str, Any]) -> str:
        return f"Execute {self.spec.name} with {args}"

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        raise NotImplementedError
