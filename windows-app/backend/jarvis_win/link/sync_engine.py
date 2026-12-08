"""CRDT sync coordinator for memories, custom Stark protocols, and spoken reminders."""

from __future__ import annotations

from typing import Any

from ..config import GLOBAL_CONFIG_KEYS
from ..db import JarvisDatabase

__all__ = ["GLOBAL_CONFIG_KEYS", "SyncEngine"]


class SyncEngine:
    def __init__(self, db: JarvisDatabase) -> None:
        self._db = db

    @property
    def db(self) -> JarvisDatabase:
        return self._db

    def export_snapshot(self) -> dict[str, Any]:
        return self._db.export_sync_snapshot()

    def build_sync_message(self) -> dict[str, Any]:
        return {
            "type": "sync_delta",
            "payload": self.export_snapshot(),
        }

    def apply_remote_snapshot(self, payload: dict[str, Any]) -> dict[str, int]:
        return self._db.merge_sync_snapshot(payload or {})
