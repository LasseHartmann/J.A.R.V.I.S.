"""Thread-safe SQLite store for memories, protocols, reminders, audit logs, and CRDT mesh sync."""

from __future__ import annotations

import json
import sqlite3
import threading
import time
import uuid
from pathlib import Path
from typing import Any

from .agent.token_usage import (
    CURRENCY_META,
    convert_usd,
    format_currency_amount,
    normalize_currency,
)
from .config import app_data_dir

BUILT_IN_PROTOCOLS = [
    (
        "Focus Protocol",
        "focus protocol",
        "Lower PC volume, pause media on other mesh devices, enable Do Not Disturb on linked phones/tablets, and enter a distraction-free workspace.",
        "Set PC volume to 25%. If other mesh devices are online, pause media on others via mesh_device_action(target_device='others', action='media_pause'), enable Do Not Disturb on linked phone/tablet peers, then announce Focus Protocol engaged.",
    ),
    (
        "Study Mode",
        "study mode",
        "Create a quiet cross-device study environment: lower PC volume, pause distracting media across other devices, and silence phone notifications.",
        "Set PC volume to 20% and pause media across all other online mesh devices via mesh_device_action(target_device='others', action='media_pause'). Enable Do Not Disturb on any online phone or tablet peers, then announce Study Mode engaged.",
    ),
    (
        "Gaming Mode",
        "gaming mode",
        "Check CPU & GPU telemetry, set audio to 70%, pause media on other devices, and route urgent phone calls/messages to quiet Windows toasts.",
        "Check PC telemetry (CPU/GPU/RAM) and set PC volume to 70%. Pause media on other mesh devices if playing, and if a phone is linked, call phone_set_gaming_relay(enabled=true, enable_dnd=true) so the phone enters Do Not Disturb while urgent calls/messages appear as quiet Windows toasts.",
    ),
    (
        "Bedtime",
        "bedtime",
        "Coordinate nighttime shutdown across the entire mesh: turn off smart lights, pause media across all other devices, set mobile DND, and lock PCs.",
        "Turn off smart-home/Alexa lights if configured. Pause media on all other online mesh devices via mesh_device_action(target_device='others', action='media_pause'), enable Do Not Disturb on online phone/tablet peers, lock any Windows PCs (including this PC last), and wish the user a good night.",
    ),
    (
        "Leaving Home",
        "leaving home",
        "Turn off smart-home lights if configured, push transit or navigation to a linked phone if requested, and lock Windows PCs.",
        "Turn off smart-home/Alexa room lights if configured, check live public transit if a destination was mentioned (or start navigation on a linked phone), pause media on other devices, and lock this Windows workstation.",
    ),
    (
        "Morning Briefing",
        "morning briefing",
        "Read live weather, upcoming reminders, and system status across the mesh.",
        "Give a crisp morning briefing with current weather, active reminders, and PC (plus connected mesh devices, if online) telemetry.",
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
                    dismissed_at_ms INTEGER NOT NULL DEFAULT 0,
                    updated_at_ms INTEGER NOT NULL,
                    deleted INTEGER NOT NULL DEFAULT 0
                );

                CREATE TABLE IF NOT EXISTS mesh_devices (
                    device_id TEXT PRIMARY KEY,
                    display_name TEXT NOT NULL DEFAULT '',
                    device_type TEXT NOT NULL DEFAULT 'other',
                    platform TEXT NOT NULL DEFAULT 'unknown',
                    capabilities_json TEXT NOT NULL DEFAULT '[]',
                    lan_urls_json TEXT NOT NULL DEFAULT '[]',
                    vpn_urls_json TEXT NOT NULL DEFAULT '[]',
                    per_device_settings_json TEXT NOT NULL DEFAULT '{}',
                    battery_pct INTEGER,
                    charging INTEGER,
                    app_version TEXT NOT NULL DEFAULT '',
                    last_seen_ms INTEGER NOT NULL DEFAULT 0,
                    updated_at_ms INTEGER NOT NULL DEFAULT 0,
                    revoked INTEGER NOT NULL DEFAULT 0
                );

                CREATE TABLE IF NOT EXISTS mesh_global_config (
                    config_id TEXT PRIMARY KEY,
                    updated_at_ms INTEGER NOT NULL DEFAULT 0,
                    iv TEXT NOT NULL DEFAULT '',
                    ciphertext TEXT NOT NULL DEFAULT ''
                );

                CREATE TABLE IF NOT EXISTS mesh_conversation_tail (
                    tail_id TEXT PRIMARY KEY,
                    updated_at_ms INTEGER NOT NULL DEFAULT 0,
                    iv TEXT NOT NULL DEFAULT '',
                    ciphertext TEXT NOT NULL DEFAULT ''
                );

                CREATE TABLE IF NOT EXISTS mesh_token_usage (
                    mesh_id TEXT NOT NULL,
                    device_id TEXT NOT NULL,
                    device_name TEXT NOT NULL DEFAULT '',
                    platform TEXT NOT NULL DEFAULT 'unknown',
                    prompt_tokens INTEGER NOT NULL DEFAULT 0,
                    cached_tokens INTEGER NOT NULL DEFAULT 0,
                    output_tokens INTEGER NOT NULL DEFAULT 0,
                    thought_tokens INTEGER NOT NULL DEFAULT 0,
                    request_count INTEGER NOT NULL DEFAULT 0,
                    total_cost_usd REAL NOT NULL DEFAULT 0.0,
                    by_model_json TEXT NOT NULL DEFAULT '{}',
                    reset_epoch_ms INTEGER NOT NULL DEFAULT 0,
                    updated_at_ms INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (mesh_id, device_id)
                );

                CREATE TABLE IF NOT EXISTS notes (
                    note_id TEXT PRIMARY KEY,
                    title TEXT NOT NULL,
                    notebook TEXT NOT NULL DEFAULT 'Inbox',
                    tags_json TEXT NOT NULL DEFAULT '[]',
                    content_md TEXT NOT NULL DEFAULT '',
                    pinned INTEGER NOT NULL DEFAULT 0,
                    archived INTEGER NOT NULL DEFAULT 0,
                    deleted INTEGER NOT NULL DEFAULT 0,
                    source_context TEXT NOT NULL DEFAULT '',
                    created_at_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL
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
            # Safe migration for pre-v5.0 databases missing reminders.dismissed_at_ms
            rem_cols = {str(r["name"]) for r in cur.execute("PRAGMA table_info(reminders)").fetchall()}
            if "dismissed_at_ms" not in rem_cols:
                cur.execute("ALTER TABLE reminders ADD COLUMN dismissed_at_ms INTEGER NOT NULL DEFAULT 0")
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

    def dismiss_reminder(
        self,
        sync_uid: str | None = None,
        title: str | None = None,
        reminder_id: int | None = None,
        dismissed_at_ms: int | None = None,
    ) -> dict[str, Any] | None:
        """Marks a reminder dismissed across the entire mesh (`dismissed_at_ms > 0`, `active = 0`)."""
        with self._lock:
            row = None
            if sync_uid and sync_uid.strip():
                row = self._conn.execute(
                    "SELECT * FROM reminders WHERE sync_uid = ? AND deleted = 0",
                    (sync_uid.strip(),),
                ).fetchone()
            elif reminder_id is not None:
                row = self._conn.execute(
                    "SELECT * FROM reminders WHERE id = ? AND deleted = 0",
                    (int(reminder_id),),
                ).fetchone()
            elif title and title.strip():
                row = self._conn.execute(
                    "SELECT * FROM reminders WHERE LOWER(title) LIKE ? AND deleted = 0 ORDER BY active DESC, trigger_at_ms ASC LIMIT 1",
                    (f"%{title.strip().lower()}%",),
                ).fetchone()
            if row is None:
                return None
            prev_ts = int(row["updated_at_ms"] or 0)
            ts = int(dismissed_at_ms) if dismissed_at_ms is not None else max(_now_ms(), prev_ts + 1)
            self._conn.execute(
                """
                UPDATE reminders
                SET dismissed_at_ms = MAX(dismissed_at_ms, ?),
                    active = 0,
                    updated_at_ms = MAX(updated_at_ms, ?)
                WHERE id = ?
                """,
                (ts, ts, int(row["id"])),
            )
            self._conn.commit()
            updated = self._conn.execute("SELECT * FROM reminders WHERE id = ?", (int(row["id"]),)).fetchone()
            return dict(updated) if updated else None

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

    # --- Smart Notes (CRDT Mesh-Synced Markdown Notes, v6.2.0) ---

    @classmethod
    def _normalize_note_tags(cls, raw: Any) -> list[str]:
        items: list[str] = []
        if raw is None:
            return []
        if isinstance(raw, str):
            stripped = raw.strip()
            if not stripped:
                return []
            if stripped.startswith("["):
                items = cls._decode_json_list(stripped)
            else:
                items = [part.strip() for part in stripped.split(",")]
        elif isinstance(raw, (list, tuple, set)):
            items = [str(x).strip() for x in raw if x is not None]
        else:
            items = [str(raw).strip()]
        out: list[str] = []
        seen: set[str] = set()
        for item in items:
            clean = item.strip().lstrip("#").strip()
            if not clean:
                continue
            low = clean.lower()
            if low in seen:
                continue
            seen.add(low)
            out.append(clean[:40])
            if len(out) >= 24:
                break
        return out

    @classmethod
    def _row_to_note(cls, row: sqlite3.Row) -> dict[str, Any]:
        d = dict(row)
        tags_list = cls._normalize_note_tags(d.get("tags_json"))
        tags_json = json.dumps(tags_list, ensure_ascii=False)
        return {
            "note_id": str(d.get("note_id") or ""),
            "title": str(d.get("title") or "Untitled Note"),
            "notebook": str(d.get("notebook") or "Inbox") or "Inbox",
            "tags_json": tags_json,
            "tags": tags_list,
            "content_md": str(d.get("content_md") or ""),
            "pinned": 1 if int(d.get("pinned") or 0) else 0,
            "archived": 1 if int(d.get("archived") or 0) else 0,
            "deleted": 1 if int(d.get("deleted") or 0) else 0,
            "source_context": str(d.get("source_context") or ""),
            "created_at_ms": int(d.get("created_at_ms") or 0),
            "updated_at_ms": int(d.get("updated_at_ms") or 0),
        }

    def upsert_note(
        self,
        note_id: str | None,
        title: str,
        content_md: str,
        notebook: str = "Inbox",
        tags: Any = None,
        pinned: bool | int = False,
        archived: bool | int = False,
        source_context: str = "",
        updated_at_ms: int | None = None,
        created_at_ms: int | None = None,
    ) -> dict[str, Any]:
        nid = str(note_id or "").strip() or f"note_{uuid.uuid4().hex[:12]}"
        clean_title = str(title or "").strip()[:160] or "Untitled Note"
        clean_notebook = str(notebook or "").strip()[:80] or "Inbox"
        clean_content = str(content_md if content_md is not None else "")
        clean_tags = self._normalize_note_tags(tags)
        tags_json = json.dumps(clean_tags, ensure_ascii=False)
        pin_int = 1 if bool(pinned) else 0
        arch_int = 1 if bool(archived) else 0
        clean_src = str(source_context or "").strip()[:240]

        with self._lock:
            existing = self._conn.execute(
                "SELECT created_at_ms, updated_at_ms FROM notes WHERE note_id = ?",
                (nid,),
            ).fetchone()
            now = _now_ms()
            if updated_at_ms is not None:
                upd_ts = int(updated_at_ms)
            elif existing is not None:
                upd_ts = max(now, int(existing["updated_at_ms"] or 0) + 1)
            else:
                upd_ts = now

            if created_at_ms is not None and int(created_at_ms) > 0:
                cre_ts = int(created_at_ms)
            elif existing is not None and int(existing["created_at_ms"] or 0) > 0:
                cre_ts = int(existing["created_at_ms"])
            else:
                cre_ts = upd_ts

            self._conn.execute(
                """
                INSERT INTO notes (
                    note_id, title, notebook, tags_json, content_md,
                    pinned, archived, deleted, source_context, created_at_ms, updated_at_ms
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?)
                ON CONFLICT(note_id) DO UPDATE SET
                    title = excluded.title,
                    notebook = excluded.notebook,
                    tags_json = excluded.tags_json,
                    content_md = excluded.content_md,
                    pinned = excluded.pinned,
                    archived = excluded.archived,
                    deleted = 0,
                    source_context = excluded.source_context,
                    updated_at_ms = excluded.updated_at_ms
                WHERE excluded.updated_at_ms >= notes.updated_at_ms
                """,
                (
                    nid,
                    clean_title,
                    clean_notebook,
                    tags_json,
                    clean_content,
                    pin_int,
                    arch_int,
                    clean_src,
                    cre_ts,
                    upd_ts,
                ),
            )
            self._conn.commit()
            row = self._conn.execute("SELECT * FROM notes WHERE note_id = ?", (nid,)).fetchone()
            return self._row_to_note(row) if row else {
                "note_id": nid,
                "title": clean_title,
                "notebook": clean_notebook,
                "tags_json": tags_json,
                "tags": clean_tags,
                "content_md": clean_content,
                "pinned": pin_int,
                "archived": arch_int,
                "deleted": 0,
                "source_context": clean_src,
                "created_at_ms": cre_ts,
                "updated_at_ms": upd_ts,
            }

    def get_note(self, note_id: str, include_deleted: bool = False) -> dict[str, Any] | None:
        nid = str(note_id or "").strip()
        if not nid:
            return None
        with self._lock:
            q = "SELECT * FROM notes WHERE note_id = ?" + ("" if include_deleted else " AND deleted = 0")
            row = self._conn.execute(q, (nid,)).fetchone()
            return self._row_to_note(row) if row else None

    def find_note_by_title(self, title: str) -> dict[str, Any] | None:
        clean = str(title or "").strip().lower()
        if not clean:
            return None
        with self._lock:
            row = self._conn.execute(
                """
                SELECT * FROM notes
                WHERE deleted = 0 AND LOWER(TRIM(title)) = ?
                ORDER BY archived ASC, pinned DESC, updated_at_ms DESC
                LIMIT 1
                """,
                (clean,),
            ).fetchone()
            if row is not None:
                return self._row_to_note(row)
            row = self._conn.execute(
                """
                SELECT * FROM notes
                WHERE deleted = 0 AND LOWER(title) LIKE ?
                ORDER BY archived ASC, pinned DESC, updated_at_ms DESC
                LIMIT 1
                """,
                (f"%{clean}%",),
            ).fetchone()
            return self._row_to_note(row) if row else None

    def list_notes(
        self,
        notebook: str | None = None,
        query: str | None = None,
        include_archived: bool = False,
        limit: int = 100,
    ) -> list[dict[str, Any]]:
        lim = max(1, min(500, int(limit or 100)))
        clauses: list[str] = ["deleted = 0"]
        params: list[Any] = []
        if not include_archived:
            clauses.append("archived = 0")
        nb = str(notebook or "").strip()
        if nb and nb.lower() != "all":
            clauses.append("LOWER(notebook) = ?")
            params.append(nb.lower())
        q = str(query or "").strip().lower()
        if q:
            like = f"%{q}%"
            clauses.append(
                "(LOWER(title) LIKE ? OR LOWER(notebook) LIKE ? OR LOWER(tags_json) LIKE ? OR LOWER(content_md) LIKE ?)"
            )
            params.extend([like, like, like, like])
        params.append(lim)
        sql = f"SELECT * FROM notes WHERE {' AND '.join(clauses)} ORDER BY pinned DESC, updated_at_ms DESC LIMIT ?"
        with self._lock:
            rows = self._conn.execute(sql, tuple(params)).fetchall()
            return [self._row_to_note(r) for r in rows]

    def search_notes(self, query: str, limit: int = 25) -> list[dict[str, Any]]:
        clean = str(query or "").strip().lower()
        lim = max(1, min(200, int(limit or 25)))
        if not clean:
            return self.list_notes(include_archived=False, limit=lim)
        like = f"%{clean}%"
        with self._lock:
            rows = self._conn.execute(
                """
                SELECT * FROM notes
                WHERE deleted = 0
                  AND (LOWER(title) LIKE ? OR LOWER(notebook) LIKE ? OR LOWER(tags_json) LIKE ? OR LOWER(content_md) LIKE ?)
                ORDER BY
                    CASE WHEN LOWER(title) LIKE ? THEN 0 ELSE 1 END ASC,
                    pinned DESC,
                    updated_at_ms DESC
                LIMIT ?
                """,
                (like, like, like, like, like, lim),
            ).fetchall()
            if rows:
                return [self._row_to_note(r) for r in rows]
            tokens = [t for t in clean.split() if t]
            if len(tokens) > 1:
                tok_clauses = [
                    "(LOWER(title) LIKE ? OR LOWER(notebook) LIKE ? OR LOWER(tags_json) LIKE ? OR LOWER(content_md) LIKE ?)"
                    for _ in tokens
                ]
                tok_params: list[Any] = []
                for t in tokens:
                    tl = f"%{t}%"
                    tok_params.extend([tl, tl, tl, tl])
                tok_params.append(lim)
                rows = self._conn.execute(
                    f"""
                    SELECT * FROM notes
                    WHERE deleted = 0 AND {' AND '.join(tok_clauses)}
                    ORDER BY pinned DESC, updated_at_ms DESC
                    LIMIT ?
                    """,
                    tuple(tok_params),
                ).fetchall()
                return [self._row_to_note(r) for r in rows]
            return []

    def delete_note(self, note_id: str, updated_at_ms: int | None = None) -> bool:
        nid = str(note_id or "").strip()
        if not nid:
            return False
        with self._lock:
            existing = self._conn.execute(
                "SELECT updated_at_ms, deleted FROM notes WHERE note_id = ?",
                (nid,),
            ).fetchone()
            if existing is None or int(existing["deleted"] or 0) != 0:
                return False
            prev_ts = int(existing["updated_at_ms"] or 0)
            ts = int(updated_at_ms) if updated_at_ms is not None else max(_now_ms(), prev_ts + 1)
            cur = self._conn.execute(
                "UPDATE notes SET deleted = 1, updated_at_ms = ? WHERE note_id = ? AND deleted = 0",
                (ts, nid),
            )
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

    # --- Mesh Devices & Global Config (CRDT v5.0) ---

    @staticmethod
    def _decode_json_list(raw: Any) -> list[str]:
        if isinstance(raw, list):
            return [str(x) for x in raw if x is not None]
        if isinstance(raw, str) and raw.strip():
            try:
                parsed = json.loads(raw)
                if isinstance(parsed, list):
                    return [str(x) for x in parsed if x is not None]
            except Exception:
                pass
        return []

    @staticmethod
    def _decode_json_dict(raw: Any) -> dict[str, Any]:
        if isinstance(raw, dict):
            return dict(raw)
        if isinstance(raw, str) and raw.strip():
            try:
                parsed = json.loads(raw)
                if isinstance(parsed, dict):
                    return parsed
            except Exception:
                pass
        return {}

    @classmethod
    def _row_to_mesh_device(cls, row: sqlite3.Row) -> dict[str, Any]:
        d = dict(row)
        charging_raw = d.get("charging")
        return {
            "device_id": str(d.get("device_id") or ""),
            "display_name": str(d.get("display_name") or ""),
            "device_type": str(d.get("device_type") or "other"),
            "platform": str(d.get("platform") or "unknown"),
            "capabilities": cls._decode_json_list(d.get("capabilities_json")),
            "lan_urls": cls._decode_json_list(d.get("lan_urls_json")),
            "vpn_urls": cls._decode_json_list(d.get("vpn_urls_json")),
            "per_device_settings": cls._decode_json_dict(d.get("per_device_settings_json")),
            "battery_pct": (int(d["battery_pct"]) if d.get("battery_pct") is not None else None),
            "charging": (bool(charging_raw) if charging_raw is not None else None),
            "app_version": str(d.get("app_version") or ""),
            "last_seen_ms": int(d.get("last_seen_ms") or 0),
            "updated_at_ms": int(d.get("updated_at_ms") or 0),
            "revoked": int(d.get("revoked") or 0),
        }

    def upsert_mesh_device(self, device: dict[str, Any], force: bool = False) -> dict[str, Any]:
        did = str(device.get("device_id") or "").strip()
        if not did:
            raise ValueError("mesh_device requires non-empty device_id")
        now = _now_ms()
        updated_at_ms = int(device.get("updated_at_ms") or now)
        last_seen_ms = int(device.get("last_seen_ms") or updated_at_ms)
        caps = self._decode_json_list(device.get("capabilities", device.get("capabilities_json", [])))
        lan_urls = self._decode_json_list(device.get("lan_urls", device.get("lan_urls_json", [])))
        vpn_urls = self._decode_json_list(device.get("vpn_urls", device.get("vpn_urls_json", [])))
        per_dev = self._decode_json_dict(
            device.get("per_device_settings", device.get("per_device_settings_json", {}))
        )
        batt_raw = device.get("battery_pct")
        batt = int(batt_raw) if batt_raw is not None else None
        chg_raw = device.get("charging")
        chg = int(bool(chg_raw)) if chg_raw is not None else None
        revoked = int(bool(device.get("revoked", 0)))

        where_clause = "" if force else " WHERE excluded.updated_at_ms >= mesh_devices.updated_at_ms"
        with self._lock:
            self._conn.execute(
                f"""
                INSERT INTO mesh_devices (
                    device_id, display_name, device_type, platform,
                    capabilities_json, lan_urls_json, vpn_urls_json, per_device_settings_json,
                    battery_pct, charging, app_version, last_seen_ms, updated_at_ms, revoked
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(device_id) DO UPDATE SET
                    display_name = excluded.display_name,
                    device_type = excluded.device_type,
                    platform = excluded.platform,
                    capabilities_json = excluded.capabilities_json,
                    lan_urls_json = excluded.lan_urls_json,
                    vpn_urls_json = excluded.vpn_urls_json,
                    per_device_settings_json = excluded.per_device_settings_json,
                    battery_pct = excluded.battery_pct,
                    charging = excluded.charging,
                    app_version = excluded.app_version,
                    last_seen_ms = MAX(mesh_devices.last_seen_ms, excluded.last_seen_ms),
                    updated_at_ms = excluded.updated_at_ms,
                    revoked = excluded.revoked
                {where_clause}
                """,
                (
                    did,
                    str(device.get("display_name") or did),
                    str(device.get("device_type") or "other"),
                    str(device.get("platform") or "unknown"),
                    json.dumps(caps, ensure_ascii=False),
                    json.dumps(lan_urls, ensure_ascii=False),
                    json.dumps(vpn_urls, ensure_ascii=False),
                    json.dumps(per_dev, ensure_ascii=False),
                    batt,
                    chg,
                    str(device.get("app_version") or ""),
                    last_seen_ms,
                    updated_at_ms,
                    revoked,
                ),
            )
            self._conn.commit()
            row = self._conn.execute("SELECT * FROM mesh_devices WHERE device_id = ?", (did,)).fetchone()
            return self._row_to_mesh_device(row) if row else dict(device)

    def touch_mesh_device_telemetry(
        self,
        device_id: str,
        display_name: str | None = None,
        device_type: str | None = None,
        platform: str | None = None,
        capabilities: list[str] | None = None,
        lan_urls: list[str] | None = None,
        vpn_urls: list[str] | None = None,
        battery_pct: int | None = None,
        charging: bool | None = None,
        app_version: str | None = None,
        last_seen_ms: int | None = None,
    ) -> dict[str, Any]:
        """Updates live telemetry/presence without overriding newer CRDT profile edits."""
        did = device_id.strip()
        now = last_seen_ms or _now_ms()
        with self._lock:
            existing = self.get_mesh_device(did)
            if existing is None:
                return self.upsert_mesh_device(
                    {
                        "device_id": did,
                        "display_name": display_name or did,
                        "device_type": device_type or "phone",
                        "platform": platform or "android",
                        "capabilities": capabilities or [],
                        "lan_urls": lan_urls or [],
                        "vpn_urls": vpn_urls or [],
                        "per_device_settings": {},
                        "battery_pct": battery_pct,
                        "charging": charging,
                        "app_version": app_version or "",
                        "last_seen_ms": now,
                        "updated_at_ms": now,
                        "revoked": 0,
                    }
                )
            sets: list[str] = ["last_seen_ms = MAX(last_seen_ms, ?)"]
            params: list[Any] = [int(now)]
            if capabilities is not None:
                sets.append("capabilities_json = ?")
                params.append(json.dumps(self._decode_json_list(capabilities), ensure_ascii=False))
            if lan_urls is not None:
                sets.append("lan_urls_json = ?")
                params.append(json.dumps(self._decode_json_list(lan_urls), ensure_ascii=False))
            if vpn_urls is not None:
                sets.append("vpn_urls_json = ?")
                params.append(json.dumps(self._decode_json_list(vpn_urls), ensure_ascii=False))
            if battery_pct is not None:
                sets.append("battery_pct = ?")
                params.append(int(battery_pct))
            if charging is not None:
                sets.append("charging = ?")
                params.append(int(bool(charging)))
            if app_version:
                sets.append("app_version = ?")
                params.append(str(app_version))
            if platform and existing.get("platform") in ("", "unknown"):
                sets.append("platform = ?")
                params.append(str(platform))
            params.append(did)
            self._conn.execute(f"UPDATE mesh_devices SET {', '.join(sets)} WHERE device_id = ?", tuple(params))
            self._conn.commit()
            return self.get_mesh_device(did) or existing

    def list_mesh_devices(self, include_revoked: bool = False) -> list[dict[str, Any]]:
        with self._lock:
            q = (
                "SELECT * FROM mesh_devices"
                + ("" if include_revoked else " WHERE revoked = 0")
                + " ORDER BY updated_at_ms DESC"
            )
            return [self._row_to_mesh_device(r) for r in self._conn.execute(q).fetchall()]

    def get_mesh_device(self, device_id: str) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute("SELECT * FROM mesh_devices WHERE device_id = ?", (device_id,)).fetchone()
            return self._row_to_mesh_device(row) if row else None

    def update_mesh_device_profile(
        self,
        device_id: str,
        display_name: str | None = None,
        device_type: str | None = None,
        per_device_settings: dict[str, Any] | None = None,
        revoked: bool | int | None = None,
        updated_at_ms: int | None = None,
    ) -> dict[str, Any] | None:
        with self._lock:
            existing = self.get_mesh_device(device_id)
            if existing is None:
                return None
            new_name = str(display_name).strip() if display_name is not None and str(display_name).strip() else existing["display_name"]
            new_type = str(device_type).strip() if device_type is not None and str(device_type).strip() else existing["device_type"]
            merged_settings = dict(existing.get("per_device_settings") or {})
            if isinstance(per_device_settings, dict):
                for k, v in per_device_settings.items():
                    if v is not None:
                        merged_settings[k] = v
            new_revoked = int(bool(revoked)) if revoked is not None else int(existing.get("revoked") or 0)
            prev_ts = int(existing.get("updated_at_ms") or 0)
            ts = int(updated_at_ms) if updated_at_ms is not None else max(_now_ms(), prev_ts + 1)

            self._conn.execute(
                """
                UPDATE mesh_devices
                SET display_name = ?,
                    device_type = ?,
                    per_device_settings_json = ?,
                    revoked = ?,
                    updated_at_ms = ?
                WHERE device_id = ?
                """,
                (
                    new_name,
                    new_type,
                    json.dumps(merged_settings, ensure_ascii=False),
                    new_revoked,
                    ts,
                    device_id,
                ),
            )
            self._conn.commit()
            return self.get_mesh_device(device_id)

    def get_mesh_global_config(self, config_id: str = "global") -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT config_id, updated_at_ms, iv, ciphertext FROM mesh_global_config WHERE config_id = ?",
                (config_id,),
            ).fetchone()
            return dict(row) if row else None

    def upsert_mesh_global_config(
        self,
        iv: str,
        ciphertext: str,
        updated_at_ms: int | None = None,
        config_id: str = "global",
        strict_newer: bool = False,
    ) -> bool:
        if not iv or not ciphertext:
            return False
        ts = int(updated_at_ms or _now_ms())
        with self._lock:
            existing = self.get_mesh_global_config(config_id)
            if existing is not None:
                cur_ts = int(existing.get("updated_at_ms") or 0)
                if strict_newer and ts <= cur_ts:
                    return False
                if not strict_newer and ts < cur_ts:
                    return False
            self._conn.execute(
                """
                INSERT INTO mesh_global_config (config_id, updated_at_ms, iv, ciphertext)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(config_id) DO UPDATE SET
                    updated_at_ms = excluded.updated_at_ms,
                    iv = excluded.iv,
                    ciphertext = excluded.ciphertext
                """,
                (config_id, ts, iv, ciphertext),
            )
            self._conn.commit()
            return True

    def get_mesh_conversation_tail(self, tail_id: str = "tail") -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT tail_id, updated_at_ms, iv, ciphertext FROM mesh_conversation_tail WHERE tail_id = ?",
                (tail_id,),
            ).fetchone()
            return dict(row) if row else None

    def upsert_mesh_conversation_tail(
        self,
        iv: str,
        ciphertext: str,
        updated_at_ms: int | None = None,
        tail_id: str = "tail",
        strict_newer: bool = False,
    ) -> bool:
        if not iv or not ciphertext:
            return False
        ts = int(updated_at_ms or _now_ms())
        with self._lock:
            existing = self.get_mesh_conversation_tail(tail_id)
            if existing is not None:
                cur_ts = int(existing.get("updated_at_ms") or 0)
                if strict_newer and ts <= cur_ts:
                    return False
                if not strict_newer and ts < cur_ts:
                    return False
            self._conn.execute(
                """
                INSERT INTO mesh_conversation_tail (tail_id, updated_at_ms, iv, ciphertext)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(tail_id) DO UPDATE SET
                    updated_at_ms = excluded.updated_at_ms,
                    iv = excluded.iv,
                    ciphertext = excluded.ciphertext
                """,
                (tail_id, ts, iv, ciphertext),
            )
            self._conn.commit()
            return True

    # --- Per-Mesh CRDT Token Usage Ledger (v5.8.0) ---

    @classmethod
    def _normalize_by_model_map(cls, raw: Any) -> dict[str, dict[str, Any]]:
        decoded = cls._decode_json_dict(raw)
        out: dict[str, dict[str, Any]] = {}
        for k, v in decoded.items():
            m_name = str(k or "").strip().removeprefix("models/")
            if not m_name or not isinstance(v, dict):
                continue
            req_raw = v.get("request_count")
            if req_raw is None:
                req_raw = v.get("requests")
            out[m_name] = {
                "prompt_tokens": max(0, int(v.get("prompt_tokens") or 0)),
                "cached_tokens": max(0, int(v.get("cached_tokens") or 0)),
                "output_tokens": max(0, int(v.get("output_tokens") or 0)),
                "thought_tokens": max(0, int(v.get("thought_tokens") or 0)),
                "request_count": max(0, int(req_raw or 0)),
                "cost_usd": max(0.0, float(v.get("cost_usd") or 0.0)),
            }
        return out

    def record_token_usage(
        self,
        mesh_id: str,
        device_id: str,
        device_name: str,
        platform: str,
        model: str,
        prompt_tokens: int,
        output_tokens: int,
        thought_tokens: int = 0,
        cached_tokens: int = 0,
        cost_usd: float = 0.0,
    ) -> dict[str, Any]:
        """Increments only this device's (mesh_id, device_id) row and updates per-model totals."""
        mid = str(mesh_id or "").strip()
        did = str(device_id or "").strip()
        if not mid or not did:
            return {}
        dname = str(device_name or did).strip() or did
        plat = str(platform or "unknown").strip() or "unknown"
        clean_model = str(model or "unknown").strip().removeprefix("models/") or "unknown"

        p = max(0, int(prompt_tokens or 0))
        c = max(0, int(cached_tokens or 0))
        o = max(0, int(output_tokens or 0))
        th = max(0, int(thought_tokens or 0))
        cost = max(0.0, float(cost_usd or 0.0))

        with self._lock:
            max_reset_row = self._conn.execute(
                "SELECT COALESCE(MAX(reset_epoch_ms), 0) AS max_reset FROM mesh_token_usage WHERE mesh_id = ?",
                (mid,),
            ).fetchone()
            mesh_reset_epoch = int(max_reset_row["max_reset"] or 0) if max_reset_row else 0

            existing = self._conn.execute(
                "SELECT * FROM mesh_token_usage WHERE mesh_id = ? AND device_id = ?",
                (mid, did),
            ).fetchone()

            if existing is not None and int(existing["reset_epoch_ms"] or 0) >= mesh_reset_epoch:
                base_p = int(existing["prompt_tokens"] or 0)
                base_c = int(existing["cached_tokens"] or 0)
                base_o = int(existing["output_tokens"] or 0)
                base_th = int(existing["thought_tokens"] or 0)
                base_req = int(existing["request_count"] or 0)
                base_cost = float(existing["total_cost_usd"] or 0.0)
                by_model = self._normalize_by_model_map(existing["by_model_json"])
                reset_epoch = max(int(existing["reset_epoch_ms"] or 0), mesh_reset_epoch)
                prev_upd = int(existing["updated_at_ms"] or 0)
            else:
                base_p = base_c = base_o = base_th = base_req = 0
                base_cost = 0.0
                by_model = {}
                reset_epoch = mesh_reset_epoch
                prev_upd = int(existing["updated_at_ms"] or 0) if existing is not None else 0

            m_slot = by_model.get(
                clean_model,
                {
                    "prompt_tokens": 0,
                    "cached_tokens": 0,
                    "output_tokens": 0,
                    "thought_tokens": 0,
                    "request_count": 0,
                    "cost_usd": 0.0,
                },
            )
            m_slot["prompt_tokens"] = int(m_slot["prompt_tokens"]) + p
            m_slot["cached_tokens"] = int(m_slot["cached_tokens"]) + c
            m_slot["output_tokens"] = int(m_slot["output_tokens"]) + o
            m_slot["thought_tokens"] = int(m_slot["thought_tokens"]) + th
            m_slot["request_count"] = int(m_slot["request_count"]) + 1
            m_slot["cost_usd"] = round(float(m_slot["cost_usd"]) + cost, 10)
            by_model[clean_model] = m_slot

            new_p = base_p + p
            new_c = base_c + c
            new_o = base_o + o
            new_th = base_th + th
            new_req = base_req + 1
            new_cost = round(base_cost + cost, 10)
            updated_at = max(_now_ms(), prev_upd + 1, reset_epoch)

            self._conn.execute(
                """
                INSERT INTO mesh_token_usage (
                    mesh_id, device_id, device_name, platform,
                    prompt_tokens, cached_tokens, output_tokens, thought_tokens,
                    request_count, total_cost_usd, by_model_json,
                    reset_epoch_ms, updated_at_ms
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(mesh_id, device_id) DO UPDATE SET
                    device_name = excluded.device_name,
                    platform = excluded.platform,
                    prompt_tokens = excluded.prompt_tokens,
                    cached_tokens = excluded.cached_tokens,
                    output_tokens = excluded.output_tokens,
                    thought_tokens = excluded.thought_tokens,
                    request_count = excluded.request_count,
                    total_cost_usd = excluded.total_cost_usd,
                    by_model_json = excluded.by_model_json,
                    reset_epoch_ms = excluded.reset_epoch_ms,
                    updated_at_ms = excluded.updated_at_ms
                """,
                (
                    mid,
                    did,
                    dname,
                    plat,
                    new_p,
                    new_c,
                    new_o,
                    new_th,
                    new_req,
                    new_cost,
                    json.dumps(by_model, ensure_ascii=False),
                    reset_epoch,
                    updated_at,
                ),
            )
            self._conn.commit()
            row = self._conn.execute(
                "SELECT * FROM mesh_token_usage WHERE mesh_id = ? AND device_id = ?",
                (mid, did),
            ).fetchone()
            return dict(row) if row else {}

    def get_mesh_token_summary(self, mesh_id: str, currency: str = "EUR") -> dict[str, Any]:
        """Aggregates token usage and spend across all devices in `mesh_id` in the requested currency."""
        mid = str(mesh_id or "").strip()
        cur_code = normalize_currency(currency)
        meta = CURRENCY_META[cur_code]

        with self._lock:
            rows = (
                self._conn.execute(
                    "SELECT * FROM mesh_token_usage WHERE mesh_id = ?",
                    (mid,),
                ).fetchall()
                if mid
                else []
            )

        max_reset_epoch = max((int(r["reset_epoch_ms"] or 0) for r in rows), default=0)
        total_prompt = 0
        total_cached = 0
        total_output = 0
        total_thought = 0
        total_requests = 0
        total_cost_usd = 0.0

        devices: list[dict[str, Any]] = []
        models_acc: dict[str, dict[str, Any]] = {}

        for r in rows:
            if int(r["reset_epoch_ms"] or 0) < max_reset_epoch:
                continue
            d_prompt = max(0, int(r["prompt_tokens"] or 0))
            d_cached = max(0, int(r["cached_tokens"] or 0))
            d_output = max(0, int(r["output_tokens"] or 0))
            d_thought = max(0, int(r["thought_tokens"] or 0))
            d_req = max(0, int(r["request_count"] or 0))
            d_cost_usd = max(0.0, float(r["total_cost_usd"] or 0.0))
            d_total_tokens = d_prompt + d_output + d_thought

            total_prompt += d_prompt
            total_cached += d_cached
            total_output += d_output
            total_thought += d_thought
            total_requests += d_req
            total_cost_usd += d_cost_usd

            if d_req > 0 or d_total_tokens > 0 or d_cost_usd > 0.0:
                devices.append(
                    {
                        "device_id": str(r["device_id"]),
                        "device_name": str(r["device_name"] or r["device_id"]),
                        "platform": str(r["platform"] or "unknown"),
                        "prompt_tokens": d_prompt,
                        "cached_tokens": d_cached,
                        "output_tokens": d_output,
                        "thought_tokens": d_thought,
                        "total_tokens": d_total_tokens,
                        "request_count": d_req,
                        "total_cost_usd": round(d_cost_usd, 8),
                        "total_cost_converted": round(convert_usd(d_cost_usd, cur_code), 8),
                        "formatted_cost": format_currency_amount(d_cost_usd, cur_code),
                        "updated_at_ms": int(r["updated_at_ms"] or 0),
                    }
                )

            by_model = self._normalize_by_model_map(r["by_model_json"])
            for m_name, m_stats in by_model.items():
                slot = models_acc.setdefault(
                    m_name,
                    {
                        "prompt_tokens": 0,
                        "cached_tokens": 0,
                        "output_tokens": 0,
                        "thought_tokens": 0,
                        "request_count": 0,
                        "cost_usd": 0.0,
                    },
                )
                slot["prompt_tokens"] += int(m_stats["prompt_tokens"])
                slot["cached_tokens"] += int(m_stats["cached_tokens"])
                slot["output_tokens"] += int(m_stats["output_tokens"])
                slot["thought_tokens"] += int(m_stats["thought_tokens"])
                slot["request_count"] += int(m_stats["request_count"])
                slot["cost_usd"] += float(m_stats["cost_usd"])

        devices.sort(key=lambda d: (-d["total_cost_usd"], -d["total_tokens"], d["device_name"].lower()))

        models: list[dict[str, Any]] = []
        for m_name, m_stats in models_acc.items():
            m_prompt = int(m_stats["prompt_tokens"])
            m_cached = int(m_stats["cached_tokens"])
            m_output = int(m_stats["output_tokens"])
            m_thought = int(m_stats["thought_tokens"])
            m_req = int(m_stats["request_count"])
            m_cost_usd = float(m_stats["cost_usd"])
            m_total = m_prompt + m_output + m_thought
            if m_req <= 0 and m_total <= 0 and m_cost_usd <= 0.0:
                continue
            models.append(
                {
                    "model": m_name,
                    "prompt_tokens": m_prompt,
                    "cached_tokens": m_cached,
                    "output_tokens": m_output,
                    "thought_tokens": m_thought,
                    "total_tokens": m_total,
                    "request_count": m_req,
                    "cost_usd": round(m_cost_usd, 8),
                    "cost_converted": round(convert_usd(m_cost_usd, cur_code), 8),
                    "formatted_cost": format_currency_amount(m_cost_usd, cur_code),
                }
            )
        models.sort(key=lambda m: (-m["cost_usd"], -m["total_tokens"], m["model"]))

        total_tokens = total_prompt + total_output + total_thought
        return {
            "mesh_id": mid,
            "currency": cur_code,
            "currency_symbol": str(meta["symbol"]),
            "currency_name": str(meta["name"]),
            "exchange_rate": float(meta["rate"]),
            "total_cost_usd": round(total_cost_usd, 8),
            "total_cost_converted": round(convert_usd(total_cost_usd, cur_code), 8),
            "formatted_total": format_currency_amount(total_cost_usd, cur_code),
            "prompt_tokens": total_prompt,
            "cached_tokens": total_cached,
            "output_tokens": total_output,
            "thought_tokens": total_thought,
            "total_tokens": total_tokens,
            "request_count": total_requests,
            "reset_epoch_ms": max_reset_epoch,
            "devices": devices,
            "models": models,
        }

    def reset_mesh_token_usage(
        self,
        mesh_id: str,
        self_device_id: str,
        self_device_name: str,
        platform: str = "windows",
        currency: str = "EUR",
    ) -> dict[str, Any]:
        """Zeroes all token usage for `mesh_id` and bumps `reset_epoch_ms` so reset propagates to all mesh peers."""
        mid = str(mesh_id or "").strip()
        did = str(self_device_id or "").strip()
        dname = str(self_device_name or did or "Windows PC").strip()
        plat = str(platform or "windows").strip() or "windows"
        if not mid:
            return self.get_mesh_token_summary("", currency=currency)

        with self._lock:
            row = self._conn.execute(
                "SELECT COALESCE(MAX(reset_epoch_ms), 0) AS max_r, COALESCE(MAX(updated_at_ms), 0) AS max_u "
                "FROM mesh_token_usage WHERE mesh_id = ?",
                (mid,),
            ).fetchone()
            prev_r = int(row["max_r"] or 0) if row else 0
            prev_u = int(row["max_u"] or 0) if row else 0
            reset_ts = max(_now_ms(), prev_r + 1, prev_u + 1)

            self._conn.execute(
                """
                UPDATE mesh_token_usage
                SET prompt_tokens = 0,
                    cached_tokens = 0,
                    output_tokens = 0,
                    thought_tokens = 0,
                    request_count = 0,
                    total_cost_usd = 0.0,
                    by_model_json = '{}',
                    reset_epoch_ms = ?,
                    updated_at_ms = ?
                WHERE mesh_id = ?
                """,
                (reset_ts, reset_ts, mid),
            )
            if did:
                self._conn.execute(
                    """
                    INSERT INTO mesh_token_usage (
                        mesh_id, device_id, device_name, platform,
                        prompt_tokens, cached_tokens, output_tokens, thought_tokens,
                        request_count, total_cost_usd, by_model_json,
                        reset_epoch_ms, updated_at_ms
                    )
                    VALUES (?, ?, ?, ?, 0, 0, 0, 0, 0, 0.0, '{}', ?, ?)
                    ON CONFLICT(mesh_id, device_id) DO UPDATE SET
                        device_name = excluded.device_name,
                        platform = excluded.platform,
                        prompt_tokens = 0,
                        cached_tokens = 0,
                        output_tokens = 0,
                        thought_tokens = 0,
                        request_count = 0,
                        total_cost_usd = 0.0,
                        by_model_json = '{}',
                        reset_epoch_ms = excluded.reset_epoch_ms,
                        updated_at_ms = excluded.updated_at_ms
                    """,
                    (mid, did, dname, plat, reset_ts, reset_ts),
                )
            self._conn.commit()
        return self.get_mesh_token_summary(mid, currency=currency)

    # --- CRDT Sync Export / Merge ---

    def export_sync_snapshot(self) -> dict[str, Any]:
        with self._lock:
            gc = self.get_mesh_global_config()
            gc_payload: dict[str, Any] | None = None
            if gc and gc.get("iv") and gc.get("ciphertext"):
                gc_payload = {
                    "updated_at_ms": int(gc.get("updated_at_ms") or 0),
                    "iv": str(gc["iv"]),
                    "ciphertext": str(gc["ciphertext"]),
                }
            ct_row = self.get_mesh_conversation_tail()
            ct_payload: dict[str, Any] | None = None
            if ct_row and ct_row.get("iv") and ct_row.get("ciphertext"):
                ct_payload = {
                    "updated_at_ms": int(ct_row.get("updated_at_ms") or 0),
                    "iv": str(ct_row["iv"]),
                    "ciphertext": str(ct_row["ciphertext"]),
                }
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
                        "SELECT sync_uid, title, message, trigger_at_ms, repeat_daily, is_briefing, active, dismissed_at_ms, updated_at_ms, deleted FROM reminders"
                    ).fetchall()
                ],
                "notes": [
                    {
                        "note_id": str(r["note_id"]),
                        "title": str(r["title"]),
                        "notebook": str(r["notebook"]),
                        "tags_json": str(r["tags_json"]),
                        "content_md": str(r["content_md"]),
                        "pinned": 1 if int(r["pinned"] or 0) else 0,
                        "archived": 1 if int(r["archived"] or 0) else 0,
                        "deleted": 1 if int(r["deleted"] or 0) else 0,
                        "source_context": str(r["source_context"] or ""),
                        "created_at_ms": int(r["created_at_ms"] or 0),
                        "updated_at_ms": int(r["updated_at_ms"] or 0),
                    }
                    for r in self._conn.execute(
                        """
                        SELECT note_id, title, notebook, tags_json, content_md,
                               pinned, archived, deleted, source_context,
                               created_at_ms, updated_at_ms
                        FROM notes
                        """
                    ).fetchall()
                ],
                "devices": self.list_mesh_devices(include_revoked=True),
                "global_config": gc_payload,
                "conversation_tail": ct_payload,
                "token_usage": [
                    dict(r)
                    for r in self._conn.execute(
                        """
                        SELECT mesh_id, device_id, device_name, platform,
                               prompt_tokens, cached_tokens, output_tokens, thought_tokens,
                               request_count, total_cost_usd, by_model_json,
                               reset_epoch_ms, updated_at_ms
                        FROM mesh_token_usage
                        """
                    ).fetchall()
                ],
            }

    def merge_sync_snapshot(self, payload: dict[str, Any]) -> dict[str, int]:
        merged = {
            "memories": 0,
            "protocols": 0,
            "reminders": 0,
            "notes": 0,
            "devices": 0,
            "global_config": 0,
            "conversation_tail": 0,
            "token_usage": 0,
        }
        with self._lock:
            for m in payload.get("memories", []) or []:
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

            for p in payload.get("protocols", []) or []:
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

            for r in payload.get("reminders", []) or []:
                uid = str(r.get("sync_uid") or f"phone_{r.get('id', uuid.uuid4().hex[:8])}")
                ts = int(r.get("updated_at_ms") or _now_ms())
                deleted = int(bool(r.get("deleted", False)))
                dismissed_at = int(r.get("dismissed_at_ms") or r.get("dismissedAtMs") or 0)
                active = 0 if (dismissed_at > 0 or deleted) else int(bool(r.get("active", True)))
                cur = self._conn.execute(
                    """
                    INSERT INTO reminders (sync_uid, title, message, trigger_at_ms, repeat_daily, is_briefing, active, dismissed_at_ms, updated_at_ms, deleted)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(sync_uid) DO UPDATE SET
                        title = excluded.title,
                        message = excluded.message,
                        trigger_at_ms = excluded.trigger_at_ms,
                        repeat_daily = excluded.repeat_daily,
                        is_briefing = excluded.is_briefing,
                        active = CASE
                            WHEN MAX(reminders.dismissed_at_ms, excluded.dismissed_at_ms) > 0 OR excluded.deleted = 1 THEN 0
                            ELSE excluded.active
                        END,
                        dismissed_at_ms = MAX(reminders.dismissed_at_ms, excluded.dismissed_at_ms),
                        updated_at_ms = MAX(reminders.updated_at_ms, excluded.updated_at_ms),
                        deleted = excluded.deleted
                    WHERE excluded.updated_at_ms > reminders.updated_at_ms
                       OR excluded.dismissed_at_ms > reminders.dismissed_at_ms
                    """,
                    (
                        uid,
                        str(r.get("title", "Jarvis Reminder")),
                        str(r.get("message", "")),
                        int(r.get("trigger_at_ms") or r.get("triggerAtMs") or 0),
                        int(bool(r.get("repeat_daily") or r.get("repeatDaily"))),
                        int(bool(r.get("is_briefing") or r.get("isBriefing"))),
                        active,
                        dismissed_at,
                        ts,
                        deleted,
                    ),
                )
                merged["reminders"] += cur.rowcount

            for n in payload.get("notes", []) or []:
                if not isinstance(n, dict):
                    continue
                nid = str(n.get("note_id") or n.get("noteId") or "").strip()
                if not nid:
                    continue
                remote_ts = int(n.get("updated_at_ms") or n.get("updatedAtMs") or 0)
                if remote_ts <= 0:
                    remote_ts = _now_ms()
                created_ts = int(n.get("created_at_ms") or n.get("createdAtMs") or remote_ts)
                if created_ts <= 0:
                    created_ts = remote_ts
                raw_tags = n.get("tags_json") if n.get("tags_json") is not None else n.get("tags")
                tags_list = self._normalize_note_tags(raw_tags)
                tags_json_str = json.dumps(tags_list, ensure_ascii=False)
                title_str = str(n.get("title") or "Untitled Note").strip()[:160] or "Untitled Note"
                notebook_str = str(n.get("notebook") or "Inbox").strip()[:80] or "Inbox"
                content_str = str(
                    n.get("content_md")
                    if n.get("content_md") is not None
                    else n.get("contentMd", "")
                )
                pinned_int = 1 if bool(n.get("pinned", 0)) else 0
                archived_int = 1 if bool(n.get("archived", 0)) else 0
                deleted_int = 1 if bool(n.get("deleted", 0)) else 0
                source_ctx = str(n.get("source_context") or n.get("sourceContext") or "").strip()[:240]
                cur = self._conn.execute(
                    """
                    INSERT INTO notes (
                        note_id, title, notebook, tags_json, content_md,
                        pinned, archived, deleted, source_context, created_at_ms, updated_at_ms
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(note_id) DO UPDATE SET
                        title = excluded.title,
                        notebook = excluded.notebook,
                        tags_json = excluded.tags_json,
                        content_md = excluded.content_md,
                        pinned = excluded.pinned,
                        archived = excluded.archived,
                        deleted = excluded.deleted,
                        source_context = excluded.source_context,
                        created_at_ms = CASE
                            WHEN notes.created_at_ms > 0 AND excluded.created_at_ms > 0
                                THEN MIN(notes.created_at_ms, excluded.created_at_ms)
                            WHEN notes.created_at_ms > 0 THEN notes.created_at_ms
                            ELSE excluded.created_at_ms
                        END,
                        updated_at_ms = excluded.updated_at_ms
                    WHERE excluded.updated_at_ms > notes.updated_at_ms
                    """,
                    (
                        nid,
                        title_str,
                        notebook_str,
                        tags_json_str,
                        content_str,
                        pinned_int,
                        archived_int,
                        deleted_int,
                        source_ctx,
                        created_ts,
                        remote_ts,
                    ),
                )
                merged["notes"] += cur.rowcount

            for d in payload.get("devices", []) or []:
                if not isinstance(d, dict):
                    continue
                did = str(d.get("device_id") or "").strip()
                if not did:
                    continue
                remote_ts = int(d.get("updated_at_ms") or 0)
                existing_row = self._conn.execute(
                    "SELECT updated_at_ms, last_seen_ms FROM mesh_devices WHERE device_id = ?", (did,)
                ).fetchone()
                if existing_row is not None and remote_ts <= int(existing_row["updated_at_ms"] or 0):
                    # Remote record is stale or identical; still preserve newer last_seen_ms if any
                    remote_seen = int(d.get("last_seen_ms") or 0)
                    if remote_seen > int(existing_row["last_seen_ms"] or 0):
                        self._conn.execute(
                            "UPDATE mesh_devices SET last_seen_ms = ? WHERE device_id = ?", (remote_seen, did)
                        )
                    continue
                caps = self._decode_json_list(d.get("capabilities", d.get("capabilities_json", [])))
                lan_urls = self._decode_json_list(d.get("lan_urls", d.get("lan_urls_json", [])))
                vpn_urls = self._decode_json_list(d.get("vpn_urls", d.get("vpn_urls_json", [])))
                per_dev = self._decode_json_dict(
                    d.get("per_device_settings", d.get("per_device_settings_json", {}))
                )
                batt_raw = d.get("battery_pct")
                batt = int(batt_raw) if batt_raw is not None else None
                chg_raw = d.get("charging")
                chg = int(bool(chg_raw)) if chg_raw is not None else None
                last_seen = int(d.get("last_seen_ms") or remote_ts or _now_ms())
                revoked = int(bool(d.get("revoked", 0)))
                self._conn.execute(
                    """
                    INSERT INTO mesh_devices (
                        device_id, display_name, device_type, platform,
                        capabilities_json, lan_urls_json, vpn_urls_json, per_device_settings_json,
                        battery_pct, charging, app_version, last_seen_ms, updated_at_ms, revoked
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(device_id) DO UPDATE SET
                        display_name = excluded.display_name,
                        device_type = excluded.device_type,
                        platform = excluded.platform,
                        capabilities_json = excluded.capabilities_json,
                        lan_urls_json = excluded.lan_urls_json,
                        vpn_urls_json = excluded.vpn_urls_json,
                        per_device_settings_json = excluded.per_device_settings_json,
                        battery_pct = excluded.battery_pct,
                        charging = excluded.charging,
                        app_version = excluded.app_version,
                        last_seen_ms = MAX(mesh_devices.last_seen_ms, excluded.last_seen_ms),
                        updated_at_ms = excluded.updated_at_ms,
                        revoked = excluded.revoked
                    """,
                    (
                        did,
                        str(d.get("display_name") or did),
                        str(d.get("device_type") or "other"),
                        str(d.get("platform") or "unknown"),
                        json.dumps(caps, ensure_ascii=False),
                        json.dumps(lan_urls, ensure_ascii=False),
                        json.dumps(vpn_urls, ensure_ascii=False),
                        json.dumps(per_dev, ensure_ascii=False),
                        batt,
                        chg,
                        str(d.get("app_version") or ""),
                        last_seen,
                        remote_ts or _now_ms(),
                        revoked,
                    ),
                )
                merged["devices"] += 1

            gc = payload.get("global_config")
            if isinstance(gc, dict):
                iv = str(gc.get("iv") or "").strip()
                ct = str(gc.get("ciphertext") or "").strip()
                gc_ts = int(gc.get("updated_at_ms") or 0)
                if iv and ct and gc_ts > 0:
                    existing_gc = self._conn.execute(
                        "SELECT updated_at_ms FROM mesh_global_config WHERE config_id = 'global'"
                    ).fetchone()
                    if existing_gc is None or gc_ts > int(existing_gc["updated_at_ms"] or 0):
                        self._conn.execute(
                            """
                            INSERT INTO mesh_global_config (config_id, updated_at_ms, iv, ciphertext)
                            VALUES ('global', ?, ?, ?)
                            ON CONFLICT(config_id) DO UPDATE SET
                                updated_at_ms = excluded.updated_at_ms,
                                iv = excluded.iv,
                                ciphertext = excluded.ciphertext
                            """,
                            (gc_ts, iv, ct),
                        )
                        merged["global_config"] = 1

            ct_obj = payload.get("conversation_tail")
            if isinstance(ct_obj, dict):
                ct_iv = str(ct_obj.get("iv") or "").strip()
                ct_data = str(ct_obj.get("ciphertext") or "").strip()
                ct_ts = int(ct_obj.get("updated_at_ms") or 0)
                if ct_iv and ct_data and ct_ts > 0:
                    existing_ct = self._conn.execute(
                        "SELECT updated_at_ms FROM mesh_conversation_tail WHERE tail_id = 'tail'"
                    ).fetchone()
                    if existing_ct is None or ct_ts > int(existing_ct["updated_at_ms"] or 0):
                        self._conn.execute(
                            """
                            INSERT INTO mesh_conversation_tail (tail_id, updated_at_ms, iv, ciphertext)
                            VALUES ('tail', ?, ?, ?)
                            ON CONFLICT(tail_id) DO UPDATE SET
                                updated_at_ms = excluded.updated_at_ms,
                                iv = excluded.iv,
                                ciphertext = excluded.ciphertext
                            """,
                            (ct_ts, ct_iv, ct_data),
                        )
                        merged["conversation_tail"] = 1

            for tu in payload.get("token_usage", []) or []:
                if not isinstance(tu, dict):
                    continue
                mid = str(tu.get("mesh_id") or "").strip()
                did = str(tu.get("device_id") or "").strip()
                if not mid or not did:
                    continue
                r_name = str(tu.get("device_name") or did).strip() or did
                r_plat = str(tu.get("platform") or "unknown").strip() or "unknown"
                r_prompt = max(0, int(tu.get("prompt_tokens") or 0))
                r_cached = max(0, int(tu.get("cached_tokens") or 0))
                r_output = max(0, int(tu.get("output_tokens") or 0))
                r_thought = max(0, int(tu.get("thought_tokens") or 0))
                r_req = max(0, int(tu.get("request_count") or 0))
                r_cost = max(0.0, float(tu.get("total_cost_usd") or 0.0))
                raw_models = tu.get("by_model_json") if tu.get("by_model_json") is not None else tu.get("by_model")
                r_models = self._normalize_by_model_map(raw_models)
                r_reset = max(0, int(tu.get("reset_epoch_ms") or 0))
                r_updated = max(0, int(tu.get("updated_at_ms") or 0))

                max_r_row = self._conn.execute(
                    "SELECT COALESCE(MAX(reset_epoch_ms), 0) AS max_reset FROM mesh_token_usage WHERE mesh_id = ?",
                    (mid,),
                ).fetchone()
                local_max_reset = int(max_r_row["max_reset"] or 0) if max_r_row else 0

                if r_reset < local_max_reset:
                    # Stale pre-reset peer record: never resurrect wiped spend
                    continue

                row_changed = False
                if r_reset > local_max_reset:
                    cur_reset = self._conn.execute(
                        """
                        UPDATE mesh_token_usage
                        SET prompt_tokens = 0,
                            cached_tokens = 0,
                            output_tokens = 0,
                            thought_tokens = 0,
                            request_count = 0,
                            total_cost_usd = 0.0,
                            by_model_json = '{}',
                            reset_epoch_ms = ?,
                            updated_at_ms = MAX(updated_at_ms, ?)
                        WHERE mesh_id = ? AND reset_epoch_ms < ?
                        """,
                        (r_reset, r_reset, mid, r_reset),
                    )
                    if cur_reset.rowcount > 0:
                        row_changed = True

                existing_tu = self._conn.execute(
                    "SELECT * FROM mesh_token_usage WHERE mesh_id = ? AND device_id = ?",
                    (mid, did),
                ).fetchone()
                if existing_tu is None:
                    self._conn.execute(
                        """
                        INSERT INTO mesh_token_usage (
                            mesh_id, device_id, device_name, platform,
                            prompt_tokens, cached_tokens, output_tokens, thought_tokens,
                            request_count, total_cost_usd, by_model_json,
                            reset_epoch_ms, updated_at_ms
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        (
                            mid,
                            did,
                            r_name,
                            r_plat,
                            r_prompt,
                            r_cached,
                            r_output,
                            r_thought,
                            r_req,
                            round(r_cost, 10),
                            json.dumps(r_models, ensure_ascii=False),
                            r_reset,
                            r_updated,
                        ),
                    )
                    row_changed = True
                else:
                    ex_name = str(existing_tu["device_name"] or "")
                    ex_plat = str(existing_tu["platform"] or "unknown")
                    ex_prompt = max(0, int(existing_tu["prompt_tokens"] or 0))
                    ex_cached = max(0, int(existing_tu["cached_tokens"] or 0))
                    ex_output = max(0, int(existing_tu["output_tokens"] or 0))
                    ex_thought = max(0, int(existing_tu["thought_tokens"] or 0))
                    ex_req = max(0, int(existing_tu["request_count"] or 0))
                    ex_cost = max(0.0, float(existing_tu["total_cost_usd"] or 0.0))
                    ex_models = self._normalize_by_model_map(existing_tu["by_model_json"])
                    ex_reset = max(0, int(existing_tu["reset_epoch_ms"] or 0))
                    ex_updated = max(0, int(existing_tu["updated_at_ms"] or 0))

                    new_prompt = max(ex_prompt, r_prompt)
                    new_cached = max(ex_cached, r_cached)
                    new_output = max(ex_output, r_output)
                    new_thought = max(ex_thought, r_thought)
                    new_req = max(ex_req, r_req)
                    new_cost = round(max(ex_cost, r_cost), 10)
                    new_reset = max(ex_reset, r_reset)
                    new_updated = max(ex_updated, r_updated)
                    new_name = r_name if (r_updated >= ex_updated and r_name) else (ex_name or r_name)
                    new_plat = r_plat if (r_updated >= ex_updated and r_plat and r_plat != "unknown") else (ex_plat or r_plat)

                    merged_models: dict[str, dict[str, Any]] = {}
                    for m_key in set(ex_models.keys()) | set(r_models.keys()):
                        em = ex_models.get(m_key)
                        rm = r_models.get(m_key)
                        if em is None and rm is not None:
                            merged_models[m_key] = dict(rm)
                        elif rm is None and em is not None:
                            merged_models[m_key] = dict(em)
                        elif em is not None and rm is not None:
                            merged_models[m_key] = {
                                "prompt_tokens": max(int(em["prompt_tokens"]), int(rm["prompt_tokens"])),
                                "cached_tokens": max(int(em["cached_tokens"]), int(rm["cached_tokens"])),
                                "output_tokens": max(int(em["output_tokens"]), int(rm["output_tokens"])),
                                "thought_tokens": max(int(em["thought_tokens"]), int(rm["thought_tokens"])),
                                "request_count": max(int(em["request_count"]), int(rm["request_count"])),
                                "cost_usd": round(max(float(em["cost_usd"]), float(rm["cost_usd"])), 10),
                            }

                    if (
                        new_prompt != ex_prompt
                        or new_cached != ex_cached
                        or new_output != ex_output
                        or new_thought != ex_thought
                        or new_req != ex_req
                        or abs(new_cost - ex_cost) > 1e-12
                        or new_reset != ex_reset
                        or new_updated != ex_updated
                        or new_name != ex_name
                        or new_plat != ex_plat
                        or merged_models != ex_models
                    ):
                        self._conn.execute(
                            """
                            UPDATE mesh_token_usage
                            SET device_name = ?,
                                platform = ?,
                                prompt_tokens = ?,
                                cached_tokens = ?,
                                output_tokens = ?,
                                thought_tokens = ?,
                                request_count = ?,
                                total_cost_usd = ?,
                                by_model_json = ?,
                                reset_epoch_ms = ?,
                                updated_at_ms = ?
                            WHERE mesh_id = ? AND device_id = ?
                            """,
                            (
                                new_name,
                                new_plat,
                                new_prompt,
                                new_cached,
                                new_output,
                                new_thought,
                                new_req,
                                new_cost,
                                json.dumps(merged_models, ensure_ascii=False),
                                new_reset,
                                new_updated,
                                mid,
                                did,
                            ),
                        )
                        row_changed = True

                if row_changed:
                    merged["token_usage"] += 1

            self._conn.commit()
        return merged

    def close(self) -> None:
        with self._lock:
            self._conn.close()
