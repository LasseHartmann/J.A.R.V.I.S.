"""Tool registry holding all registered Windows, Ecosystem, and Phone Relay tools."""

from __future__ import annotations

from typing import Iterable

from .base import JarvisTool, ToolSpec


class ToolRegistry:
    def __init__(self, tools: Iterable[JarvisTool] = ()) -> None:
        self._tools: dict[str, JarvisTool] = {}
        for t in tools:
            self.register(t)

    def register(self, tool: JarvisTool) -> None:
        self._tools[tool.spec.name] = tool

    def register_many(self, tools: Iterable[JarvisTool]) -> None:
        for t in tools:
            self.register(t)

    def get(self, name: str) -> JarvisTool | None:
        return self._tools.get(name)

    def specs(self) -> list[ToolSpec]:
        return [t.spec for t in self._tools.values()]

    def names(self) -> list[str]:
        return list(self._tools.keys())
