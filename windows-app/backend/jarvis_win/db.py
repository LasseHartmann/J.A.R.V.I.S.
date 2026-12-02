"""Thread-safe SQLite store for memories, protocols, reminders, audit logs, and CRDT phone sync."""

from __future__ import annotations

import sqlite3
import threading
import time
import uuid
from pathlib import Path
from typing import Any

from .config import app_data_dir

BUILT_IN_PROTOCOLS = [
    (
        "Focus Protocol",
        "focus protocol",
        "Lower PC volume, enable Do Not Disturb on a linked phone (if connected), and enter a distraction-free workspace.",
        "Set PC volume to 25%. If a phone is linked, enable Do Not Disturb and disable gaming notification relay, then announce Focus Protocol engaged.",
    ),
    (
        "Gaming Mode",
        "gaming mode",
        "Check CPU & GPU telemetry, set audio to 70%, and (if a phone is linked) route urgent calls/messages to quiet Windows toasts.",
        "Check PC telemetry (CPU/GPU/RAM) and set PC volume to 70%. If a phone is linked, call phone_set_gaming_relay(enabled=true, enable_dnd=true) so the phone enters Do Not Disturb while urgent calls/messages appear as quiet Windows toasts.",
    ),
    (
        "Leaving Home",
        "leaving home",
        "Lock Windows PC, turn off smart-home lights if configured, and push transit or navigation if requested.",
        "Turn off smart-home/Alexa room lights if configured, check live public transit if a destination was mentioned (or start navigation on a linked phone), and lock the Windows workstation.",
    ),
    (
        "Morning Briefing",
        "morning briefing",
        "Read live weather, upcoming reminders, and system status.",
        "Give a crisp morning briefing with current weather, active reminders, and PC (plus linked phone, if connected) telemetry.",
    ),
]


def _now_ms() -> int:
    return int(time.time() * 1000)


class JarvisDatabase:
    def __init__(self, path: Path | None = None) -> None:
        self._path = path or (app_data_dir() / "jarvis_win.db")
        self._path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(str(self._path), check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._init_schema()

    def _init_schema(self) -> None:
        with self._lock:
            cur = self._conn.cursor()
            cur.executescript(
                """
                CREATE TABLE IF NOT EXISTS memories (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    mem_key TEXT NOT NULL UNIQUE,
                    content TEXT NOT NULL,
                    category TEXT NOT NULL DEFAULT 'general',
                    updated_at_ms INTEGER NOT NULL,
                    deleted INTEGER NOT NULL DEFAULT 0
                );

                CREATE TABLE IF NOT EXISTS protocols (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    trigger_phrase TEXT NOT NULL UNIQUE,
                    description TEXT NOT NULL,
                    command_prompt TEXT NOT NULL,
                    is_built_in INTEGER NOT NULL DEFAULT 0,
                    updated_at_ms INTEGER NOT NULL,
                    deleted INTEGER NOT NULL DEFAULT 0
                );

                CREATE TABLE IF NOT EXISTS reminders (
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
                );

                CREATE TABLE IF NOT EXISTS audit_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    timestamp_ms INTEGER NOT NULL,
                    tool_name TEXT NOT NULL,
                    arguments_json TEXT NOT NULL,
                    risk_level TEXT NOT NULL,
                    approved INTEGER NOT NULL,
                    success INTEGER NOT NULL,
                    summary TEXT NOT NULL
                );
                """
            )
            now = _now_ms()
            for name, trigger, desc, prompt in BUILT_IN_PROTOCOLS:
                cur.execute(
                    """
                    INSERT OR IGNORE INTO protocols
                    (name, trigger_phrase, description, command_prompt, is_built_in, updated_at_ms, deleted)
                    VALUES (?, ?, ?, ?, 1, ?, 0)
                    """,
                    (name, trigger, desc, prompt, now),
                )
            self._conn.commit()

    # --- Memories ---

    def list_memories(self, include_deleted: bool = False) -> list[dict[str, Any]]:
        with self._lock:
            q = "SELECT * FROM memories" + ("" if include_deleted else " WHERE deleted = 0") + " ORDER BY updated_at_ms DESC"
            return [dict(r) for r in self._conn.execute(q).fetchall()]

    def upsert_memory(self, key: str, content: str, category: str = "general", updated_at_ms: int | None = None) -> dict[str, Any]:
        norm = "_".join(key.strip().lower().split())
        ts = updated_at_ms or _now_ms()
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO memories (mem_key, content, category, updated_at_ms, deleted)
                VALUES (?, ?, ?, ?, 0)
                ON CONFLICT(mem_key) DO UPDATE SET
                    content = excluded.content,
                    category = excluded.category,
                    updated_at_ms = excluded.updated_at_ms,
                    deleted = 0
                WHERE excluded.updated_at_ms >= memories.updated_at_ms
                """,
                (norm, content.strip(), category.strip() or "general", ts),
            )
            self._conn.commit()
            row = self._conn.execute("SELECT * FROM memories WHERE mem_key = ?", (norm,)).fetchone()
            return dict(row) if row else {"mem_key": norm, "content": content, "category": category, "updated_at_ms": ts}

    def delete_memory(self, key: str, updated_at_ms: int | None = None) -> bool:
        norm = "_".join(key.strip().lower().split())
        ts = updated_at_ms or _now_ms()
        with self._lock:
            cur = self._conn.execute(
                "UPDATE memories SET deleted = 1, updated_at_ms = ? WHERE mem_key = ? AND deleted = 0",
                (ts, norm),
            )
            self._conn.commit()
            return cur.rowcount > 0

    # --- Protocols ---

    def list_protocols(self, include_deleted: bool = False) -> list[dict[str, Any]]:
        with self._lock:
            q = (
                "SELECT * FROM protocols"
                + ("" if include_deleted else " WHERE deleted = 0")
                + " ORDER BY is_built_in DESC, name ASC"
            )
            return [dict(r) for r in self._conn.execute(q).fetchall()]

    def upsert_protocol(
        self,
        name: str,
        trigger_phrase: str,
        description: str,
        command_prompt: str,
        updated_at_ms: int | None = None,
    ) -> dict[str, Any]:
        trig = trigger_phrase.strip().lower()
        ts = updated_at_ms or _now_ms()
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO protocols (name, trigger_phrase, description, command_prompt, is_built_in, updated_at_ms, deleted)
                VALUES (?, ?, ?, ?, 0, ?, 0)
                ON CONFLICT(trigger_phrase) DO UPDATE SET
                    name = excluded.name,
                    description = excluded.description,
                    command_prompt = excluded.command_prompt,
                    updated_at_ms = excluded.updated_at_ms,
                    deleted = 0
                WHERE excluded.updated_at_ms >= protocols.updated_at_ms AND protocols.is_built_in = 0
                """,
                (name.strip(), trig, description.strip(), command_prompt.strip(), ts),
            )
            self._conn.commit()
            row = self._conn.execute("SELECT * FROM protocols WHERE trigger_phrase = ?", (trig,)).fetchone()
            return dict(row) if row else {}

    def delete_protocol(self, name_or_trigger: str, updated_at_ms: int | None = None) -> bool:
        norm = name_or_trigger.strip().lower()
        ts = updated_at_ms or _now_ms()
        with self._lock:
            cur = self._conn.execute(
                """
                UPDATE protocols SET deleted = 1, updated_at_ms = ?
                WHERE (LOWER(name) = ? OR LOWER(trigger_phrase) = ?) AND is_built_in = 0 AND deleted = 0
                """,
                (ts, norm, norm),
            )
            self._conn.commit()
            return cur.rowcount > 0

    # --- Reminders ---

    def list_reminders(self, active_only: bool = True) -> list[dict[str, Any]]:
        with self._lock:
            where = "WHERE deleted = 0 AND active = 1" if active_only else "WHERE deleted = 0"
            return [
                dict(r)
                for r in self._conn.execute(f"SELECT * FROM reminders {where} ORDER BY trigger_at_ms ASC").fetchall()
            ]

    def add_reminder(
        self,
        title: str,
        message: str,
        trigger_at_ms: int,
        repeat_daily: bool = False,
        is_briefing: bool = False,
        sync_uid: str | None = None,
        updated_at_ms: int | None = None,
    ) -> dict[str, Any]:
        uid = sync_uid or f"rem_{uuid.uuid4().hex[:12]}"
        ts = updated_at_ms or _now_ms()
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO reminders
                (sync_uid, title, message, trigger_at_ms, repeat_daily, is_briefing, active, updated_at_ms, deleted)
                VALUES (?, ?, ?, ?, ?, ?, 1, ?, 0)
                ON CONFLICT(sync_uid) DO UPDATE SET
                    title = excluded.title,
                    message = excluded.message,
                    trigger_at_ms = excluded.trigger_at_ms,
                    repeat_daily = excluded.repeat_daily,
                    is_briefing = excluded.is_briefing,
                    active = excluded.active,
                    updated_at_ms = excluded.updated_at_ms,
                    deleted = 0
                WHERE excluded.updated_at_ms >= reminders.updated_at_ms
                """,
                (uid, title.strip(), message.strip(), int(trigger_at_ms), int(repeat_daily), int(is_briefing), ts),
            )
            self._conn.commit()
            row = self._conn.execute("SELECT * FROM reminders WHERE sync_uid = ?", (uid,)).fetchone()
            return dict(row) if row else {}

    def update_reminder_trigger(self, reminder_id: int, next_trigger_ms: int) -> None:
        with self._lock:
            self._conn.execute(
                "UPDATE reminders SET trigger_at_ms = ?, updated_at_ms = ? WHERE id = ?",
                (int(next_trigger_ms), _now_ms(), reminder_id),
            )
            self._conn.commit()

    def deactivate_reminder(self, reminder_id: int) -> None:
        with self._lock:
            self._conn.execute(
                "UPDATE reminders SET active = 0, updated_at_ms = ? WHERE id = ?",
                (_now_ms(), reminder_id),
            )
            self._conn.commit()

    def delete_reminder(self, reminder_id: int | None = None, sync_uid: str | None = None, title: str | None = None) -> bool:
        ts = _now_ms()
        with self._lock:
            if reminder_id is not None:
                cur = self._conn.execute(
                    "UPDATE reminders SET deleted = 1, active = 0, updated_at_ms = ? WHERE id = ? AND deleted = 0",
                    (ts, reminder_id),
                )
            elif sync_uid:
                cur = self._conn.execute(
                    "UPDATE reminders SET deleted = 1, active = 0, updated_at_ms = ? WHERE sync_uid = ? AND deleted = 0",
                    (ts, sync_uid),
                )
            elif title:
                cur = self._conn.execute(
                    "UPDATE reminders SET deleted = 1, active = 0, updated_at_ms = ? WHERE LOWER(title) LIKE ? AND deleted = 0",
                    (ts, f"%{title.strip().lower()}%"),
                )
            else:
                return False
            self._conn.commit()
            return cur.rowcount > 0

    # --- Audit Logs ---

    def log_audit(
        self,
        tool_name: str,
        arguments_json: str,
        risk_level: str,
        approved: bool,
        success: bool,
        summary: str,
    ) -> None:
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO audit_logs (timestamp_ms, tool_name, arguments_json, risk_level, approved, success, summary)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                (_now_ms(), tool_name, arguments_json[:1200], risk_level, int(approved), int(success), summary[:500]),
            )
            self._conn.commit()

    def list_audit_logs(self, limit: int = 80) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM audit_logs ORDER BY id DESC LIMIT ?", (limit,)
            ).fetchall()
            return [dict(r) for r in rows]

    def clear_audit_logs(self) -> None:
        with self._lock:
            self._conn.execute("DELETE FROM audit_logs")
            self._conn.commit()

    # --- CRDT Sync Export / Merge ---

    def export_sync_snapshot(self) -> dict[str, Any]:
        with self._lock:
            return {
                "memories": [dict(r) for r in self._conn.execute("SELECT mem_key, content, category, updated_at_ms, deleted FROM memories").fetchall()],
                "protocols": [
                    dict(r)
                    for r in self._conn.execute(
                        "SELECT name, trigger_phrase, description, command_prompt, updated_at_ms, deleted FROM protocols WHERE is_built_in = 0"
                    ).fetchall()
                ],
                "reminders": [
                    dict(r)
                    for r in self._conn.execute(
                        "SELECT sync_uid, title, message, trigger_at_ms, repeat_daily, is_briefing, active, updated_at_ms, deleted FROM reminders"
                    ).fetchall()
                ],
            }

    def merge_sync_snapshot(self, payload: dict[str, Any]) -> dict[str, int]:
        merged = {"memories": 0, "protocols": 0, "reminders": 0}
        with self._lock:
            for m in payload.get("memories", []):
                key = str(m.get("mem_key") or m.get("key") or "").strip().lower()
                if not key:
                    continue
                ts = int(m.get("updated_at_ms") or _now_ms())
                deleted = int(bool(m.get("deleted", False)))
                cur = self._conn.execute(
                    """
                    INSERT INTO memories (mem_key, content, category, updated_at_ms, deleted)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(mem_key) DO UPDATE SET
                        content = excluded.content,
                        category = excluded.category,
                        updated_at_ms = excluded.updated_at_ms,
                        deleted = excluded.deleted
                    WHERE excluded.updated_at_ms > memories.updated_at_ms
                    """,
                    (key, str(m.get("content", "")), str(m.get("category", "general")), ts, deleted),
                )
                merged["memories"] += cur.rowcount

            for p in payload.get("protocols", []):
                trig = str(p.get("trigger_phrase") or p.get("triggerPhrase") or "").strip().lower()
                if not trig:
                    continue
                ts = int(p.get("updated_at_ms") or _now_ms())
                deleted = int(bool(p.get("deleted", False)))
                cur = self._conn.execute(
                    """
                    INSERT INTO protocols (name, trigger_phrase, description, command_prompt, is_built_in, updated_at_ms, deleted)
                    VALUES (?, ?, ?, ?, 0, ?, ?)
                    ON CONFLICT(trigger_phrase) DO UPDATE SET
                        name = excluded.name,
                        description = excluded.description,
                        command_prompt = excluded.command_prompt,
                        updated_at_ms = excluded.updated_at_ms,
                        deleted = excluded.deleted
                    WHERE excluded.updated_at_ms > protocols.updated_at_ms AND protocols.is_built_in = 0
                    """,
                    (
                        str(p.get("name", trig)),
                        trig,
                        str(p.get("description", "")),
                        str(p.get("command_prompt") or p.get("commandPrompt") or ""),
                        ts,
                        deleted,
                    ),
                )
                merged["protocols"] += cur.rowcount

            for r in payload.get("reminders", []):
                uid = str(r.get("sync_uid") or f"phone_{r.get('id', uuid.uuid4().hex[:8])}")
                ts = int(r.get("updated_at_ms") or _now_ms())
                deleted = int(bool(r.get("deleted", False)))
                cur = self._conn.execute(
                    """
                    INSERT INTO reminders (sync_uid, title, message, trigger_at_ms, repeat_daily, is_briefing, active, updated_at_ms, deleted)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(sync_uid) DO UPDATE SET
                        title = excluded.title,
                        message = excluded.message,
                        trigger_at_ms = excluded.trigger_at_ms,
                        repeat_daily = excluded.repeat_daily,
                        is_briefing = excluded.is_briefing,
                        active = excluded.active,
                        updated_at_ms = excluded.updated_at_ms,
                        deleted = excluded.deleted
                    WHERE excluded.updated_at_ms > reminders.updated_at_ms
                    """,
                    (
                        uid,
                        str(r.get("title", "Jarvis Reminder")),
                        str(r.get("message", "")),
                        int(r.get("trigger_at_ms") or r.get("triggerAtMs") or 0),
                        int(bool(r.get("repeat_daily") or r.get("repeatDaily"))),
                        int(bool(r.get("is_briefing") or r.get("isBriefing"))),
                        int(bool(r.get("active", True))),
                        ts,
                        deleted,
                    ),
                )
                merged["reminders"] += cur.rowcount

            self._conn.commit()
        return merged

    def close(self) -> None:
        with self._lock:
            self._conn.close()
