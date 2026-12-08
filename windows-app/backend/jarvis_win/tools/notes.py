"""
J.A.R.V.I.S. v6.2.0 — Smart Notes Optimization Backend.

Provides:
  - `NotesManager`: thread/async-safe Smart Notes coordinator with active working-note
    continuity, 20-step per-note Undo/Redo stack (`(title, content_md, notebook, tags)`),
    interactive Markdown checkbox toggling, optional local `.md` / Obsidian vault mirror
    with YAML frontmatter (strictly opt-in; empty by default), one-shot Screen & Camera
    Vision note capture (with Privacy Shield & floating-window auto-hide), semantic AI
    note adaptation (`adapt_note_content`), zero-LLM `smart_append`, `/ws/ui` broadcasts
    (`notes_updated`, `notes_window_visibility`), and CRDT mesh sync pushes.
  - 2 AI Tools via `notes_tools()`:
      * `take_note` (`mode`: auto/append/adapt/create/replace; `source`: text/screen/camera/clipboard/last_reply)
      * `manage_notes` (`action`: open/read/search/list/undo/redo/rename/pin/unpin/export/delete/close_window)
"""

from __future__ import annotations

import asyncio
import datetime
import json
import logging
import os
import re
import threading
import time
from pathlib import Path
from typing import Any, Awaitable, Callable

from ..agent.model_router import ModelRouteDecision, route_model_for_task
from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .phone_relay import get_windows_clipboard_sync
from .telemetry import get_foreground_window_title
from .windows_camera import capture_camera_jpegs_sync
from .windows_vision import (
    capture_monitors_jpeg_sync,
    is_desktop_interactive,
    is_window_privacy_protected,
)

log = logging.getLogger("jarvis.notes")

MAX_NOTE_UNDO_STEPS = 20

DEFAULT_NOTES_WIDTH = 420
DEFAULT_NOTES_HEIGHT = 500
MIN_NOTES_WIDTH = 280
MIN_NOTES_HEIGHT = 240
MAX_NOTES_WIDTH = 1280
MAX_NOTES_HEIGHT = 960

VALID_NOTE_MODES: tuple[str, ...] = ("auto", "append", "adapt", "create", "replace")
VALID_NOTE_SOURCES: tuple[str, ...] = ("text", "screen", "camera", "clipboard", "last_reply")
VALID_NOTE_FORMATS: tuple[str, ...] = (
    "bullets",
    "summary",
    "checklist",
    "study_notes",
    "qa_flashcards",
    "table",
)
VALID_MANAGE_ACTIONS: tuple[str, ...] = (
    "open",
    "read",
    "search",
    "list",
    "undo",
    "redo",
    "rename",
    "pin",
    "unpin",
    "export",
    "delete",
    "close_window",
)
VALID_NOTES_POSITIONS: tuple[str, ...] = (
    "top_right",
    "top_left",
    "bottom_right",
    "bottom_left",
    "center",
)

_CHECKBOX_LINE_RE = re.compile(r"^(\s*(?:[-*+]\s+|\d+\.\s+)?)\[([ xX])\](.*)$")
_CODE_FENCE_RE = re.compile(r"^\s*```(?:json|markdown|md)?\s*|\s*```\s*$", re.IGNORECASE)
_SLUG_INVALID_RE = re.compile(r"[^a-zA-Z0-9äöüÄÖÜß._\- ]+")
_HEADING_RE = re.compile(r"^\s*#{1,3}\s+(.+?)\s*$")
_FRONTMATTER_ID_RE = re.compile(r"^id:\s*(.+?)\s*$", re.MULTILINE)
_ADAPT_HINT_RE = re.compile(
    r"\b(?:adapt|merge|integrate|update|revise|incorporate|reorganize|deduplicate|consolidate|"
    r"anpassen|passe\s+an|integrier\w*|aktualisier\w*|zusammenf[uü]hr\w*|einpfleg\w*|erg[aä]nz\w*)\b",
    re.IGNORECASE,
)


def _clamp_int(val: Any, lo: int, hi: int, default: int) -> int:
    try:
        n = int(round(float(val)))
    except (TypeError, ValueError):
        return default
    return max(lo, min(hi, n))


def _coerce_optional_bool(raw: Any, default: bool) -> bool:
    if raw is None or raw == "":
        return default
    if isinstance(raw, bool):
        return raw
    if isinstance(raw, (int, float)):
        return bool(raw)
    s = str(raw).strip().lower()
    if s in ("true", "1", "yes", "y", "on"):
        return True
    if s in ("false", "0", "no", "n", "off"):
        return False
    return default


def _parse_tags_input(raw: Any) -> list[str]:
    if raw is None:
        return []
    if isinstance(raw, str):
        s = raw.strip()
        if not s:
            return []
        if s.startswith("["):
            try:
                parsed = json.loads(s)
                if isinstance(parsed, list):
                    raw_items = [str(x).strip() for x in parsed if x is not None]
                else:
                    raw_items = [s]
            except Exception:
                raw_items = [part.strip() for part in s.split(",")]
        else:
            raw_items = [part.strip() for part in s.split(",")]
    elif isinstance(raw, (list, tuple, set)):
        raw_items = [str(x).strip() for x in raw if x is not None]
    else:
        raw_items = [str(raw).strip()]
    out: list[str] = []
    seen: set[str] = set()
    for item in raw_items:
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


def slugify_note_filename(title: str, fallback_id: str = "") -> str:
    """Builds a safe, readable, filesystem-friendly `.md` filename from a note title."""
    raw = str(title or "").strip()
    cleaned = _SLUG_INVALID_RE.sub("", raw)
    cleaned = re.sub(r"\s+", "-", cleaned).strip(".- ")
    if not cleaned:
        cleaned = f"note-{fallback_id[-8:]}" if fallback_id else "untitled-note"
    cleaned = cleaned[:96].rstrip(".- ")
    if not cleaned:
        cleaned = "untitled-note"
    return f"{cleaned}.md"


def _yaml_escape(val: str) -> str:
    s = str(val or "").replace("\\", "\\\\").replace('"', '\\"').replace("\r", " ").replace("\n", " ")
    return f'"{s}"'


def format_note_markdown_with_frontmatter(note: dict[str, Any]) -> str:
    """Formats a note with standard YAML frontmatter compatible with Obsidian and local `.md` editors."""
    nid = str(note.get("note_id") or "")
    title = str(note.get("title") or "Untitled Note")
    notebook = str(note.get("notebook") or "Inbox")
    tags = _parse_tags_input(note.get("tags") if note.get("tags") is not None else note.get("tags_json"))
    upd_ms = int(note.get("updated_at_ms") or int(time.time() * 1000))
    upd_iso = datetime.datetime.fromtimestamp(upd_ms / 1000.0, tz=datetime.timezone.utc).strftime(
        "%Y-%m-%dT%H:%M:%SZ"
    )
    tags_yaml = "[" + ", ".join(_yaml_escape(t) for t in tags) + "]"
    body = str(note.get("content_md") or "").rstrip()
    frontmatter = (
        "---\n"
        f"id: {nid}\n"
        f"title: {_yaml_escape(title)}\n"
        f"notebook: {_yaml_escape(notebook)}\n"
        f"tags: {tags_yaml}\n"
        f"updated: {upd_iso}\n"
        "---\n\n"
    )
    return frontmatter + (body + "\n" if body else "")


def _read_frontmatter_note_id(path: Path) -> str | None:
    try:
        head = path.read_text(encoding="utf-8", errors="ignore")[:600]
        if not head.startswith("---"):
            return None
        end = head.find("\n---", 3)
        if end == -1:
            return None
        block = head[3:end]
        m = _FRONTMATTER_ID_RE.search(block)
        if m:
            return m.group(1).strip().strip('"').strip("'")
    except Exception:
        pass
    return None


def _notes_export_dir() -> Path:
    override = os.environ.get("JARVIS_NOTES_EXPORT_DIR", "").strip()
    if override:
        return Path(override)
    return Path.home() / "Documents" / "Jarvis Notes"


def _derive_title_from_content(content: str, fallback: str = "Quick Note") -> str:
    for line in str(content or "").splitlines():
        s = line.strip()
        if not s:
            continue
        m = _HEADING_RE.match(s)
        if m:
            cand = m.group(1).strip()
        else:
            cand = re.sub(r"^(?:[-*+]\s+(?:\[[ xX]\]\s+)?|\d+\.\s+)", "", s).strip()
            cand = re.sub(r"[*_`#]+", "", cand).strip()
        if cand:
            words = cand.split()
            short = " ".join(words[:7])
            if len(short) > 64:
                short = short[:61].rstrip() + "..."
            return short
    return fallback


def _parse_structured_note_json(raw_text: str, fallback_title: str = "Captured Note") -> dict[str, Any]:
    """Tolerantly parses Gemini JSON `{title, markdown, change_summary, tags}` with clean Markdown fallback."""
    txt = str(raw_text or "").strip()
    if not txt:
        return {"title": fallback_title, "markdown": "", "change_summary": "", "tags": []}

    cleaned = _CODE_FENCE_RE.sub("", txt).strip()
    parsed: dict[str, Any] | None = None
    for cand in (cleaned, txt):
        try:
            obj = json.loads(cand)
            if isinstance(obj, dict):
                parsed = obj
                break
        except Exception:
            s = cand.find("{")
            e = cand.rfind("}")
            if s != -1 and e > s:
                try:
                    obj = json.loads(cand[s : e + 1])
                    if isinstance(obj, dict):
                        parsed = obj
                        break
                except Exception:
                    pass

    if parsed is not None:
        md = str(
            parsed.get("markdown")
            if parsed.get("markdown") is not None
            else parsed.get("content_md")
            if parsed.get("content_md") is not None
            else parsed.get("content", "")
        ).strip()
        title = str(parsed.get("title") or "").strip()
        if not title:
            title = _derive_title_from_content(md, fallback=fallback_title)
        summary = str(
            parsed.get("change_summary")
            or parsed.get("diff_summary")
            or parsed.get("summary")
            or ""
        ).strip()
        tags = _parse_tags_input(parsed.get("tags"))
        return {"title": title[:140], "markdown": md, "change_summary": summary[:220], "tags": tags}

    # Plain Markdown fallback
    md = cleaned or txt
    title = _derive_title_from_content(md, fallback=fallback_title)
    return {"title": title[:140], "markdown": md, "change_summary": "Updated note content", "tags": []}


def _format_style_guidance(format_style: str) -> str:
    style = (format_style or "bullets").strip().lower()
    mapping = {
        "bullets": "concise scannable Markdown bullet points grouped under short ## headings when appropriate",
        "summary": "a crisp executive summary followed by key takeaway bullets",
        "checklist": "an actionable Markdown checklist using `- [ ] ` items",
        "study_notes": "structured study notes with `##` topic headings, **key concepts**, formulas/facts, and concise takeaways",
        "qa_flashcards": "concise Q&A study flashcards formatted as `**Q:** ...` and `**A:** ...` pairs",
        "table": "a clean Markdown table summarizing the key items, values, and attributes",
    }
    return mapping.get(style, mapping["bullets"])


def smart_append_markdown(existing_md: str, addition: str, format_style: str = "bullets") -> str:
    """Zero-LLM instant bullet/checklist/Markdown append preserving clean spacing."""
    base = str(existing_md or "").rstrip()
    raw_add = str(addition or "").strip()
    if not raw_add:
        return base

    style = (format_style or "bullets").strip().lower()
    lines = raw_add.splitlines()
    formatted_lines: list[str] = []

    if style == "checklist":
        for ln in lines:
            s = ln.strip()
            if not s:
                continue
            if _CHECKBOX_LINE_RE.match(ln):
                formatted_lines.append(ln.rstrip())
            elif re.match(r"^(?:#{1,6}\s+|>\s+|\|)", s):
                formatted_lines.append(ln.rstrip())
            else:
                stripped = re.sub(r"^(?:[-*+]\s+|\d+\.\s+)", "", s)
                formatted_lines.append(f"- [ ] {stripped}")
        formatted_add = "\n".join(formatted_lines)
    elif style == "bullets":
        has_md_structure = any(
            re.match(r"^\s*(?:[-*+]\s+|\d+\.\s+|#{1,6}\s+|```|\||>\s+)", ln) for ln in lines
        )
        if has_md_structure:
            formatted_add = raw_add
        else:
            for ln in lines:
                s = ln.strip()
                if not s:
                    continue
                formatted_lines.append(f"- {s}")
            formatted_add = "\n".join(formatted_lines)
    else:
        formatted_add = raw_add

    if not base:
        return formatted_add

    base_last = base.splitlines()[-1].strip() if base.splitlines() else ""
    add_first = formatted_add.splitlines()[0].strip() if formatted_add.splitlines() else ""
    both_list = bool(
        re.match(r"^(?:[-*+]\s+|\d+\.\s+)", base_last)
        and re.match(r"^(?:[-*+]\s+|\d+\.\s+)", add_first)
    )
    sep = "\n" if both_list else "\n\n"
    return f"{base}{sep}{formatted_add}"


def _build_notes_gemini_client(
    ctx: ToolContext | None,
    settings: Any,
    *,
    complex_task: bool,
    instruction: str,
) -> tuple[Any, ModelRouteDecision]:
    """Routes fast capture -> gemini-4-hydrogen and complex adapt/synthesis -> gemini-4-neon via ModelRouter."""
    decision = route_model_for_task(
        instruction or "",
        settings,
        task_kind="deep_think" if complex_task else "draw",
        requested_complexity="complex" if complex_task else "simple",
    )
    if ctx is not None and ctx.gemini_factory is not None:
        try:
            client = ctx.gemini_factory(
                model_override=decision.model,
                thinking_level_override=decision.thinking_level,
            )
            return client, decision
        except TypeError:
            return ctx.gemini_factory(), decision
    from ..agent.gemini_client import GeminiClient

    return (
        GeminiClient(
            api_key=getattr(settings, "gemini_api_key", ""),
            model=decision.model,
            thinking_level=decision.thinking_level,
        ),
        decision,
    )


class NotesManager:
    """Thread/async-safe Smart Notes coordinator, mirror manager, capture engine, and undo/redo store."""

    def __init__(
        self,
        db: Any,
        settings_store: Any,
        emit_ui: Callable[[dict[str, Any]], Awaitable[None]] | None = None,
        push_mesh_sync: Callable[[], Awaitable[None]] | None = None,
        push_drive_sync: Callable[[dict[str, Any]], Awaitable[Any]] | None = None,
        has_image_canvases: Callable[[], bool] | None = None,
    ) -> None:
        self._db = db
        self._settings_store = settings_store
        self._emit_ui = emit_ui
        self._push_mesh_sync = push_mesh_sync
        self._push_drive_sync = push_drive_sync
        self._has_image_canvases = has_image_canvases
        self._lock = threading.RLock()

        self.active_note_id: str | None = None
        self.window_open: bool = False
        self.window_bounds: dict[str, Any] = {
            "x": None,
            "y": None,
            "width": DEFAULT_NOTES_WIDTH,
            "height": DEFAULT_NOTES_HEIGHT,
            "position": "top_right",
            "pinned": True,
            "bounds_seq": 1,
        }
        self.last_highlight_note_id: str | None = None
        self.last_change_summary: str = ""

        # Per-note 20-step Undo/Redo stacks storing (title, content_md, notebook, tags_list)
        self._undo_stacks: dict[str, list[tuple[str, str, str, list[str]]]] = {}
        self._redo_stacks: dict[str, list[tuple[str, str, str, list[str]]]] = {}
        self._mirrored_files: dict[str, Path] = {}

    def set_drive_sync_hook(
        self, hook: Callable[[dict[str, Any]], Awaitable[Any]] | None
    ) -> None:
        self._push_drive_sync = hook

    def _schedule_drive_push(self, note: dict[str, Any]) -> None:
        hook = self._push_drive_sync
        if hook is None:
            return
        cur = getattr(self._settings_store, "current", None)
        if cur is None:
            return
        if not (
            callable(getattr(cur, "is_google_workspace_connected", None))
            and cur.is_google_workspace_connected()
            and bool(getattr(cur, "google_notes_drive_sync_enabled", True))
        ):
            return
        try:
            loop = asyncio.get_running_loop()
            note_copy = dict(note)

            async def _run() -> None:
                try:
                    await hook(note_copy)
                except Exception as exc:
                    log.debug("Background Drive note push failed: %s", exc)

            loop.create_task(_run())
        except RuntimeError:
            pass

    @staticmethod
    def smart_append(existing_md: str, addition: str, format_style: str = "bullets") -> str:
        return smart_append_markdown(existing_md, addition, format_style)

    # --- Undo / Redo Stack Helpers ---

    def _push_undo_snapshot(self, note: dict[str, Any]) -> None:
        nid = str(note.get("note_id") or "")
        if not nid:
            return
        snap = (
            str(note.get("title") or "Untitled Note"),
            str(note.get("content_md") or ""),
            str(note.get("notebook") or "Inbox"),
            list(_parse_tags_input(note.get("tags") if note.get("tags") is not None else note.get("tags_json"))),
        )
        with self._lock:
            stack = self._undo_stacks.setdefault(nid, [])
            stack.append(snap)
            if len(stack) > MAX_NOTE_UNDO_STEPS:
                del stack[:-MAX_NOTE_UNDO_STEPS]
            self._redo_stacks[nid] = []

    def can_undo(self, note_id: str | None = None) -> bool:
        nid = note_id or self.active_note_id
        if not nid:
            return False
        with self._lock:
            return bool(self._undo_stacks.get(nid))

    def can_redo(self, note_id: str | None = None) -> bool:
        nid = note_id or self.active_note_id
        if not nid:
            return False
        with self._lock:
            return bool(self._redo_stacks.get(nid))

    def undo_depth(self, note_id: str | None = None) -> int:
        nid = note_id or self.active_note_id
        if not nid:
            return 0
        with self._lock:
            return len(self._undo_stacks.get(nid, []))

    def redo_depth(self, note_id: str | None = None) -> int:
        nid = note_id or self.active_note_id
        if not nid:
            return 0
        with self._lock:
            return len(self._redo_stacks.get(nid, []))

    def _enrich_note(self, note: dict[str, Any] | None) -> dict[str, Any] | None:
        if note is None:
            return None
        nid = str(note.get("note_id") or "")
        out = dict(note)
        out["can_undo"] = self.can_undo(nid)
        out["can_redo"] = self.can_redo(nid)
        out["undo_depth"] = self.undo_depth(nid)
        out["redo_depth"] = self.redo_depth(nid)
        return out

    # --- Local `.md` / Obsidian Vault Mirroring ---

    def _resolve_mirror_dir(self) -> Path | None:
        raw = str(getattr(self._settings_store.current, "notes_mirror_dir", "") or "").strip()
        if not raw:
            return None
        try:
            p = Path(raw).expanduser()
            if p.exists() and p.is_dir():
                return p
        except Exception:
            pass
        return None

    def _find_existing_mirror_file_for_id(self, mirror_dir: Path, note_id: str) -> Path | None:
        tracked = self._mirrored_files.get(note_id)
        if tracked is not None and tracked.parent == mirror_dir and tracked.exists():
            return tracked
        try:
            for cand in mirror_dir.glob("*.md"):
                if _read_frontmatter_note_id(cand) == note_id:
                    return cand
        except Exception:
            pass
        return None

    def sync_note_to_mirror_dir(self, note: dict[str, Any]) -> Path | None:
        """
        Mirrors a note as a slugified `<title>.md` with YAML frontmatter when `notes_mirror_dir`
        is configured and points to an existing directory. Removes the mirrored file cleanly on
        tombstone delete. Writes zero files when `notes_mirror_dir` is empty.
        """
        mirror_dir = self._resolve_mirror_dir()
        if mirror_dir is None:
            return None
        nid = str(note.get("note_id") or "").strip()
        if not nid:
            return None

        with self._lock:
            existing_file = self._find_existing_mirror_file_for_id(mirror_dir, nid)
            if int(note.get("deleted") or 0) != 0:
                if existing_file is not None:
                    try:
                        existing_file.unlink(missing_ok=True)
                    except Exception as exc:
                        log.warning("Could not delete mirrored note file %s: %s", existing_file, exc)
                self._mirrored_files.pop(nid, None)
                return None

            base_name = slugify_note_filename(str(note.get("title") or "Untitled Note"), fallback_id=nid)
            dest = mirror_dir / base_name
            if dest.exists() and (existing_file is None or dest.resolve() != existing_file.resolve()):
                owner_id = _read_frontmatter_note_id(dest)
                if owner_id and owner_id != nid:
                    stem = dest.stem
                    dest = mirror_dir / f"{stem}-{nid[-6:]}.md"

            if existing_file is not None and existing_file.resolve() != dest.resolve():
                try:
                    existing_file.unlink(missing_ok=True)
                except Exception:
                    pass

            try:
                content = format_note_markdown_with_frontmatter(note)
                dest.write_text(content, encoding="utf-8")
                self._mirrored_files[nid] = dest
                return dest
            except Exception as exc:
                log.warning("Could not write mirrored note %s: %s", dest, exc)
                return None

    def sync_all_to_mirror_dir(self) -> int:
        """Syncs all notes (including tombstone deletions) into the configured mirror folder."""
        mirror_dir = self._resolve_mirror_dir()
        if mirror_dir is None:
            return 0
        count = 0
        try:
            snap = self._db.export_sync_snapshot()
            for n in snap.get("notes", []) or []:
                res = self.sync_note_to_mirror_dir(n)
                if res is not None:
                    count += 1
        except Exception as exc:
            log.warning("Failed full mirror sync: %s", exc)
        return count

    def export_note_to_file(self, note: dict[str, Any], export_path: str | None = None) -> Path:
        nid = str(note.get("note_id") or "")
        fname = slugify_note_filename(str(note.get("title") or "Untitled Note"), fallback_id=nid)
        raw_dest = str(export_path or "").strip()
        if raw_dest:
            p = Path(raw_dest).expanduser()
            if p.exists() and p.is_dir():
                dest = p / fname
            elif raw_dest.endswith(("/", "\\")) or not p.suffix:
                p.mkdir(parents=True, exist_ok=True)
                dest = p / fname
            else:
                p.parent.mkdir(parents=True, exist_ok=True)
                dest = p if p.suffix.lower() == ".md" else p.with_suffix(".md")
        else:
            out_dir = _notes_export_dir()
            out_dir.mkdir(parents=True, exist_ok=True)
            dest = out_dir / fname
        dest.write_text(format_note_markdown_with_frontmatter(note), encoding="utf-8")
        return dest

    # --- UI State & Broadcasting ---

    def get_active_note(self) -> dict[str, Any] | None:
        with self._lock:
            nid = self.active_note_id
        if nid:
            note = self._db.get_note(nid)
            if note is not None:
                return self._enrich_note(note)
        notes = self._db.list_notes(include_archived=False, limit=1)
        if notes:
            with self._lock:
                self.active_note_id = notes[0]["note_id"]
            return self._enrich_note(notes[0])
        with self._lock:
            self.active_note_id = None
        return None

    def get_state_payload(
        self,
        *,
        notebook: str | None = None,
        query: str | None = None,
        include_archived: bool = False,
        change_summary: str | None = None,
        highlight: bool = False,
    ) -> dict[str, Any]:
        notes = self._db.list_notes(
            notebook=notebook,
            query=query,
            include_archived=include_archived,
            limit=100,
        )
        active = self.get_active_note()
        active_id = active["note_id"] if active else None
        with self._lock:
            summary = self.last_change_summary if change_summary is None else change_summary
            return {
                "notes": notes,
                "active_note": active,
                "active_note_id": active_id,
                "window_open": bool(self.window_open),
                "bounds": dict(self.window_bounds),
                "change_summary": summary,
                "highlight": bool(highlight),
                "last_highlight_note_id": self.last_highlight_note_id,
                "can_undo": self.can_undo(active_id),
                "can_redo": self.can_redo(active_id),
                "undo_depth": self.undo_depth(active_id),
                "redo_depth": self.redo_depth(active_id),
            }

    async def _broadcast_notes_updated(
        self,
        *,
        change_summary: str = "",
        highlight: bool = False,
        push_sync: bool = False,
    ) -> None:
        if push_sync and self._push_mesh_sync is not None:
            try:
                await self._push_mesh_sync()
            except Exception as exc:
                log.debug("Notes mesh sync push failed: %s", exc)
        if self._emit_ui is None:
            return
        payload = self.get_state_payload(change_summary=change_summary, highlight=highlight)
        payload["type"] = "notes_updated"
        try:
            await self._emit_ui(payload)
        except Exception as exc:
            log.debug("Notes UI broadcast failed: %s", exc)

    async def on_external_sync_merge(self) -> None:
        """Mirrors newly synced notes from mesh peers and pushes live UI refresh."""
        await asyncio.to_thread(self.sync_all_to_mirror_dir)
        await self._broadcast_notes_updated(
            change_summary="Synced notes from mesh",
            highlight=False,
            push_sync=False,
        )

    # --- Core Note Mutations ---

    async def create_note(
        self,
        title: str,
        content_md: str = "",
        *,
        notebook: str = "Inbox",
        tags: Any = None,
        pinned: bool = False,
        source_context: str = "",
        open_window: bool = False,
        change_summary: str = "",
        highlight: bool = False,
    ) -> dict[str, Any]:
        note = self._db.upsert_note(
            note_id=None,
            title=title or _derive_title_from_content(content_md, "Untitled Note"),
            content_md=content_md,
            notebook=notebook or "Inbox",
            tags=_parse_tags_input(tags),
            pinned=pinned,
            archived=False,
            source_context=source_context,
        )
        with self._lock:
            self.active_note_id = note["note_id"]
            if open_window:
                self.window_open = True
                self.window_bounds["bounds_seq"] = int(self.window_bounds.get("bounds_seq") or 0) + 1
            summary = change_summary or f"Created '{note['title']}'"
            self.last_change_summary = summary
            if highlight:
                self.last_highlight_note_id = note["note_id"]
        self.sync_note_to_mirror_dir(note)
        self._schedule_drive_push(note)
        await self._broadcast_notes_updated(change_summary=summary, highlight=highlight, push_sync=True)
        return self._enrich_note(note) or note

    async def update_note(
        self,
        note_id: str,
        *,
        title: str | None = None,
        content_md: str | None = None,
        notebook: str | None = None,
        tags: Any = None,
        pinned: bool | None = None,
        archived: bool | None = None,
        source_context: str | None = None,
        push_undo: bool = True,
        open_window: bool | None = None,
        change_summary: str = "",
        highlight: bool = False,
    ) -> dict[str, Any] | None:
        existing = self._db.get_note(note_id)
        if existing is None:
            return None
        if push_undo and (
            (title is not None and title != existing["title"])
            or (content_md is not None and content_md != existing["content_md"])
            or (notebook is not None and notebook != existing["notebook"])
            or (tags is not None and _parse_tags_input(tags) != existing.get("tags", []))
        ):
            self._push_undo_snapshot(existing)

        updated = self._db.upsert_note(
            note_id=note_id,
            title=existing["title"] if title is None else (title.strip() or existing["title"]),
            content_md=existing["content_md"] if content_md is None else content_md,
            notebook=existing["notebook"] if notebook is None else (notebook.strip() or "Inbox"),
            tags=existing.get("tags", []) if tags is None else _parse_tags_input(tags),
            pinned=bool(existing["pinned"]) if pinned is None else bool(pinned),
            archived=bool(existing["archived"]) if archived is None else bool(archived),
            source_context=existing["source_context"] if source_context is None else source_context,
        )
        with self._lock:
            self.active_note_id = updated["note_id"]
            if open_window is True:
                self.window_open = True
                self.window_bounds["bounds_seq"] = int(self.window_bounds.get("bounds_seq") or 0) + 1
            elif open_window is False:
                self.window_open = False
            summary = change_summary or f"Updated '{updated['title']}'"
            self.last_change_summary = summary
            if highlight:
                self.last_highlight_note_id = updated["note_id"]
        self.sync_note_to_mirror_dir(updated)
        self._schedule_drive_push(updated)
        await self._broadcast_notes_updated(change_summary=summary, highlight=highlight, push_sync=True)
        return self._enrich_note(updated) or updated

    async def delete_note(self, note_id: str) -> tuple[bool, str]:
        existing = self._db.get_note(note_id)
        if existing is None:
            return False, f"Note '{note_id}' not found."
        deleted_ok = self._db.delete_note(note_id)
        if not deleted_ok:
            return False, f"Could not delete note '{note_id}'."
        tombstone = dict(existing)
        tombstone["deleted"] = 1
        self.sync_note_to_mirror_dir(tombstone)
        self._schedule_drive_push(tombstone)
        with self._lock:
            self._undo_stacks.pop(note_id, None)
            self._redo_stacks.pop(note_id, None)
            if self.active_note_id == note_id:
                rem = self._db.list_notes(include_archived=False, limit=1)
                self.active_note_id = rem[0]["note_id"] if rem else None
            self.last_change_summary = f"Deleted '{existing['title']}'"
        await self._broadcast_notes_updated(
            change_summary=f"Deleted '{existing['title']}'",
            highlight=False,
            push_sync=True,
        )
        return True, f"Deleted note '{existing['title']}'."

    async def toggle_checkbox(self, note_id: str, line_index: int) -> dict[str, Any] | None:
        """Toggles a Markdown checkbox (`- [ ]` <-> `- [x]`) at `line_index`, pushes undo, saves, mirrors & syncs."""
        existing = self._db.get_note(note_id)
        if existing is None:
            return None
        lines = str(existing.get("content_md") or "").splitlines()
        idx = int(line_index)
        if idx < 0 or idx >= len(lines):
            return None
        m = _CHECKBOX_LINE_RE.match(lines[idx])
        if not m:
            return None
        prefix, mark, suffix = m.group(1), m.group(2), m.group(3)
        now_checked = mark.strip() == ""
        new_mark = "x" if now_checked else " "
        lines[idx] = f"{prefix}[{new_mark}]{suffix}"
        new_md = "\n".join(lines)

        self._push_undo_snapshot(existing)
        updated = self._db.upsert_note(
            note_id=note_id,
            title=existing["title"],
            content_md=new_md,
            notebook=existing["notebook"],
            tags=existing.get("tags", []),
            pinned=bool(existing["pinned"]),
            archived=bool(existing["archived"]),
            source_context=existing["source_context"],
        )
        label_preview = suffix.strip()[:48]
        summary = (
            f"Checked '{label_preview}'" if now_checked and label_preview else
            f"Unchecked '{label_preview}'" if (not now_checked) and label_preview else
            ("Checked item" if now_checked else "Unchecked item")
        )
        with self._lock:
            self.active_note_id = note_id
            self.last_change_summary = summary
        self.sync_note_to_mirror_dir(updated)
        self._schedule_drive_push(updated)
        await self._broadcast_notes_updated(change_summary=summary, highlight=False, push_sync=True)
        return self._enrich_note(updated) or updated

    async def undo(self, note_id: str | None = None) -> tuple[bool, dict[str, Any] | None, str]:
        nid = str(note_id or self.active_note_id or "").strip()
        if not nid:
            return False, None, "No active note to undo."
        current = self._db.get_note(nid)
        if current is None:
            return False, None, f"Note '{nid}' not found."
        with self._lock:
            stack = self._undo_stacks.get(nid)
            if not stack:
                return False, self._enrich_note(current), f"Nothing to undo for '{current['title']}'."
            prev_title, prev_md, prev_nb, prev_tags = stack.pop()
            redo_stack = self._redo_stacks.setdefault(nid, [])
            redo_stack.append(
                (
                    str(current["title"]),
                    str(current["content_md"]),
                    str(current["notebook"]),
                    list(current.get("tags", [])),
                )
            )
            if len(redo_stack) > MAX_NOTE_UNDO_STEPS:
                del redo_stack[:-MAX_NOTE_UNDO_STEPS]

        restored = self._db.upsert_note(
            note_id=nid,
            title=prev_title,
            content_md=prev_md,
            notebook=prev_nb,
            tags=prev_tags,
            pinned=bool(current["pinned"]),
            archived=bool(current["archived"]),
            source_context=current["source_context"],
        )
        summary = f"Undid last change to '{restored['title']}'"
        with self._lock:
            self.active_note_id = nid
            self.last_change_summary = summary
        self.sync_note_to_mirror_dir(restored)
        self._schedule_drive_push(restored)
        await self._broadcast_notes_updated(change_summary=summary, highlight=True, push_sync=True)
        return True, self._enrich_note(restored), summary + "."

    async def redo(self, note_id: str | None = None) -> tuple[bool, dict[str, Any] | None, str]:
        nid = str(note_id or self.active_note_id or "").strip()
        if not nid:
            return False, None, "No active note to redo."
        current = self._db.get_note(nid)
        if current is None:
            return False, None, f"Note '{nid}' not found."
        with self._lock:
            rstack = self._redo_stacks.get(nid)
            if not rstack:
                return False, self._enrich_note(current), f"Nothing to redo for '{current['title']}'."
            next_title, next_md, next_nb, next_tags = rstack.pop()
            ustack = self._undo_stacks.setdefault(nid, [])
            ustack.append(
                (
                    str(current["title"]),
                    str(current["content_md"]),
                    str(current["notebook"]),
                    list(current.get("tags", [])),
                )
            )
            if len(ustack) > MAX_NOTE_UNDO_STEPS:
                del ustack[:-MAX_NOTE_UNDO_STEPS]

        restored = self._db.upsert_note(
            note_id=nid,
            title=next_title,
            content_md=next_md,
            notebook=next_nb,
            tags=next_tags,
            pinned=bool(current["pinned"]),
            archived=bool(current["archived"]),
            source_context=current["source_context"],
        )
        summary = f"Redid change to '{restored['title']}'"
        with self._lock:
            self.active_note_id = nid
            self.last_change_summary = summary
        self.sync_note_to_mirror_dir(restored)
        self._schedule_drive_push(restored)
        await self._broadcast_notes_updated(change_summary=summary, highlight=True, push_sync=True)
        return True, self._enrich_note(restored), summary + "."

    # --- Floating Window State & Bounds ---

    async def open_window(
        self,
        note_id: str | None = None,
        *,
        position: str | None = None,
        width: int | None = None,
        height: int | None = None,
    ) -> dict[str, Any] | None:
        target: dict[str, Any] | None = None
        if note_id:
            target = self._db.get_note(note_id)
        if target is None:
            target = self.get_active_note()
        with self._lock:
            if target is not None:
                self.active_note_id = target["note_id"]
            self.window_open = True
            bounds_changed = False
            if position and str(position).strip().lower() in VALID_NOTES_POSITIONS:
                self.window_bounds["position"] = str(position).strip().lower()
                self.window_bounds["x"] = None
                self.window_bounds["y"] = None
                bounds_changed = True
            if width is not None:
                self.window_bounds["width"] = _clamp_int(width, MIN_NOTES_WIDTH, MAX_NOTES_WIDTH, DEFAULT_NOTES_WIDTH)
                bounds_changed = True
            if height is not None:
                self.window_bounds["height"] = _clamp_int(
                    height, MIN_NOTES_HEIGHT, MAX_NOTES_HEIGHT, DEFAULT_NOTES_HEIGHT
                )
                bounds_changed = True
            if bounds_changed:
                self.window_bounds["bounds_seq"] = int(self.window_bounds.get("bounds_seq") or 0) + 1
        await self._broadcast_notes_updated(
            change_summary=f"Opened '{target['title']}'" if target else "Opened Notes Studio",
            highlight=False,
            push_sync=False,
        )
        return self._enrich_note(target)

    async def close_window(self) -> None:
        with self._lock:
            self.window_open = False
        await self._broadcast_notes_updated(change_summary="", highlight=False, push_sync=False)

    async def update_window_bounds(
        self,
        *,
        x: int | None = None,
        y: int | None = None,
        width: int | None = None,
        height: int | None = None,
        position: str | None = None,
        pinned: bool | None = None,
        broadcast: bool = False,
    ) -> dict[str, Any]:
        with self._lock:
            if x is not None:
                self.window_bounds["x"] = int(x)
            if y is not None:
                self.window_bounds["y"] = int(y)
            if width is not None:
                self.window_bounds["width"] = _clamp_int(width, MIN_NOTES_WIDTH, MAX_NOTES_WIDTH, DEFAULT_NOTES_WIDTH)
            if height is not None:
                self.window_bounds["height"] = _clamp_int(
                    height, MIN_NOTES_HEIGHT, MAX_NOTES_HEIGHT, DEFAULT_NOTES_HEIGHT
                )
            if position and str(position).strip().lower() in VALID_NOTES_POSITIONS:
                self.window_bounds["position"] = str(position).strip().lower()
                if x is None and y is None:
                    self.window_bounds["x"] = None
                    self.window_bounds["y"] = None
            if pinned is not None:
                self.window_bounds["pinned"] = bool(pinned)
            if broadcast:
                self.window_bounds["bounds_seq"] = int(self.window_bounds.get("bounds_seq") or 0) + 1
            snap = dict(self.window_bounds)
        if broadcast:
            await self._broadcast_notes_updated(change_summary="", highlight=False, push_sync=False)
        return snap

    # --- Vision Screen / Camera Capture & Semantic Adaptation ---

    async def capture_from_screen(
        self,
        monitor: str | int | None = "all",
        instruction: str = "",
        format_style: str = "bullets",
        existing_note: dict[str, Any] | None = None,
        mode: str = "auto",
        ctx: ToolContext | None = None,
    ) -> dict[str, Any]:
        """
        Temporarily hides floating windows (Note Studio + Image Canvas), captures desktop screen(s)
        with Privacy Shield, and extracts or semantically adapts concise Markdown via Gemini Vision.
        """
        active_title = await asyncio.to_thread(get_foreground_window_title)
        if is_window_privacy_protected(active_title):
            return {
                "ok": False,
                "error": (
                    f"Screen note capture blocked by Jarvis Privacy Shield because active window "
                    f"('{active_title}') appears to be a password manager, private browser, or banking session."
                ),
            }

        settings = self._settings_store.current
        if not str(getattr(settings, "gemini_api_key", "") or "").strip():
            return {"ok": False, "error": "Gemini API key is required for Screen Note Capture."}

        mon_sel = "all" if (monitor is None or str(monitor).strip() == "") else monitor
        hid_notes = False
        hid_canvases = False
        if self._emit_ui is not None:
            if self.window_open:
                hid_notes = True
                try:
                    await self._emit_ui({"type": "notes_window_visibility", "hidden": True})
                except Exception:
                    pass
            has_ic = bool(self._has_image_canvases()) if self._has_image_canvases is not None else False
            if has_ic:
                hid_canvases = True
                try:
                    await self._emit_ui({"type": "image_canvas_visibility", "hidden": True})
                except Exception:
                    pass
            if hid_notes or hid_canvases:
                await asyncio.sleep(0.12)

        try:
            captures = await asyncio.to_thread(capture_monitors_jpeg_sync, mon_sel, 1440)
        finally:
            if self._emit_ui is not None:
                if hid_notes:
                    try:
                        await self._emit_ui({"type": "notes_window_visibility", "hidden": False})
                    except Exception:
                        pass
                if hid_canvases:
                    try:
                        await self._emit_ui({"type": "image_canvas_visibility", "hidden": False})
                    except Exception:
                        pass

        if not captures:
            if not await asyncio.to_thread(is_desktop_interactive):
                return {
                    "ok": False,
                    "error": "Cannot capture screen because the Windows desktop is locked or non-interactive.",
                }
            return {"ok": False, "error": "Could not capture desktop screen."}

        labels = ", ".join(lbl for lbl, _ in captures)
        is_adapt = (mode == "adapt" and existing_note is not None)
        complex_task = is_adapt or format_style in ("study_notes", "qa_flashcards", "table")
        gemini, decision = _build_notes_gemini_client(
            ctx, settings, complex_task=complex_task, instruction=instruction
        )

        style_guide = _format_style_guidance(format_style)
        if is_adapt and existing_note is not None:
            prompt = (
                f"Captured screens: {labels}. Active foreground window: '{active_title}'.\n"
                f"Existing note title: {existing_note.get('title', 'Untitled Note')}\n"
                f"Existing note Markdown:\n```markdown\n{existing_note.get('content_md', '')}\n```\n\n"
                f"User instruction: {instruction or 'Adapt and merge the key facts from this screen into the existing note.'}\n"
                f"Target format style: {style_guide}.\n\n"
                "Rules:\n"
                "1. Semantically merge the important facts from the screenshot(s) into matching sections of the existing note.\n"
                "2. Deduplicate repeated points and update outdated values/numbers cleanly.\n"
                "3. Strictly preserve unrelated existing facts, sections, and `- [x]` / `- [ ]` checkbox states.\n"
                "4. Match the language of the screen content / user instruction (English or German).\n"
                "5. Return ONLY a strict JSON object with keys: "
                '`"title"`, `"markdown"`, `"change_summary"` (crisp <= 90 chars), `"tags"` (array of 1-5 short tags).'
            )
        else:
            prompt = (
                f"Captured screens: {labels}. Active foreground window: '{active_title}'.\n"
                f"User instruction: {instruction or 'Extract the most important facts, key details, and takeaways visible on screen.'}\n"
                f"Target format style: {style_guide}.\n\n"
                "Rules:\n"
                "1. Extract ONLY the genuinely important, actionable, or notable facts — omit UI chrome/noise.\n"
                "2. Produce crisp, scannable Markdown.\n"
                "3. Match the language of the screen content / user instruction (English or German).\n"
                "4. Return ONLY a strict JSON object with keys: "
                '`"title"` (concise 2-6 words), `"markdown"`, `"change_summary"` (crisp <= 90 chars, e.g. "Added 4 key points from screen"), `"tags"` (array of 1-5 short tags).'
            )

        sys_instr = (
            "You are J.A.R.V.I.S. Smart Notes Vision extractor. Produce accurate, concise, well-structured Markdown "
            "notes strictly grounded in the captured screenshot(s). Respond with valid JSON only."
        )
        try:
            raw = await gemini.analyze_images(
                images=captures,
                prompt=prompt,
                system_instruction=sys_instr,
                max_output_tokens=4096,
            )
        except Exception as exc:
            return {"ok": False, "error": f"Screen note extraction failed: {exc}"}

        parsed = _parse_structured_note_json(
            raw,
            fallback_title=(
                existing_note["title"]
                if existing_note
                else (active_title[:56] if active_title else "Screen Notes")
            ),
        )
        if not parsed["markdown"].strip():
            return {"ok": False, "error": "No extractable notes found on screen."}
        return {
            "ok": True,
            "title": parsed["title"],
            "markdown": parsed["markdown"],
            "content_md": parsed["markdown"],
            "change_summary": parsed["change_summary"] or "Captured key points from screen",
            "tags": parsed["tags"],
            "source_context": f"screen:{labels}"[:240],
            "model_used": decision.model,
        }

    async def capture_from_camera(
        self,
        camera: str | int | None = "0",
        instruction: str = "",
        format_style: str = "bullets",
        existing_note: dict[str, Any] | None = None,
        mode: str = "auto",
        ctx: ToolContext | None = None,
    ) -> dict[str, Any]:
        """Captures camera frame(s) via OpenCV and extracts/adapts structured Markdown via Gemini Vision."""
        settings = self._settings_store.current
        if not str(getattr(settings, "gemini_api_key", "") or "").strip():
            return {"ok": False, "error": "Gemini API key is required for Camera Note Capture."}

        cam_sel = "0" if (camera is None or str(camera).strip() == "") else camera
        captures = await asyncio.to_thread(capture_camera_jpegs_sync, cam_sel, 1280)
        if not captures:
            return {
                "ok": False,
                "error": "No accessible Windows camera could capture a frame.",
            }

        labels = ", ".join(lbl for lbl, _ in captures)
        is_adapt = (mode == "adapt" and existing_note is not None)
        complex_task = is_adapt or format_style in ("study_notes", "qa_flashcards", "table")
        gemini, decision = _build_notes_gemini_client(
            ctx, settings, complex_task=complex_task, instruction=instruction
        )

        style_guide = _format_style_guidance(format_style)
        if is_adapt and existing_note is not None:
            prompt = (
                f"Captured camera view(s): {labels}.\n"
                f"Existing note title: {existing_note.get('title', 'Untitled Note')}\n"
                f"Existing note Markdown:\n```markdown\n{existing_note.get('content_md', '')}\n```\n\n"
                f"User instruction: {instruction or 'Adapt and merge the key text/facts from this camera image into the existing note.'}\n"
                f"Target format style: {style_guide}.\n\n"
                "Rules:\n"
                "1. Semantically merge whiteboard/book/document/object facts into matching sections of the existing note.\n"
                "2. Deduplicate and update outdated values while strictly preserving unrelated facts and checkboxes.\n"
                "3. Return ONLY a strict JSON object with keys: "
                '`"title"`, `"markdown"`, `"change_summary"` (crisp <= 90 chars), `"tags"` (array of 1-5 short tags).'
            )
        else:
            prompt = (
                f"Captured camera view(s): {labels}.\n"
                f"User instruction: {instruction or 'Extract the key notes, whiteboard content, text, or important details visible in the camera view.'}\n"
                f"Target format style: {style_guide}.\n\n"
                "Rules:\n"
                "1. Transcribe and structure the key facts/text cleanly in Markdown.\n"
                "2. Match the language of the visible content / user instruction (English or German).\n"
                "3. Return ONLY a strict JSON object with keys: "
                '`"title"` (concise 2-6 words), `"markdown"`, `"change_summary"` (crisp <= 90 chars), `"tags"` (array of 1-5 short tags).'
            )

        sys_instr = (
            "You are J.A.R.V.I.S. Camera Notes Vision extractor. Extract crisp, structured Markdown notes "
            "from whiteboards, books, handwritten pages, or scenes. Respond with valid JSON only."
        )
        try:
            raw = await gemini.analyze_images(
                images=captures,
                prompt=prompt,
                system_instruction=sys_instr,
                max_output_tokens=4096,
            )
        except Exception as exc:
            return {"ok": False, "error": f"Camera note extraction failed: {exc}"}

        parsed = _parse_structured_note_json(
            raw,
            fallback_title=(existing_note["title"] if existing_note else "Camera Notes"),
        )
        if not parsed["markdown"].strip():
            return {"ok": False, "error": "No extractable notes found in camera capture."}
        return {
            "ok": True,
            "title": parsed["title"],
            "markdown": parsed["markdown"],
            "content_md": parsed["markdown"],
            "change_summary": parsed["change_summary"] or "Captured key points from camera",
            "tags": parsed["tags"],
            "source_context": f"camera:{labels}"[:240],
            "model_used": decision.model,
        }

    async def adapt_note_content(
        self,
        existing_note: dict[str, Any],
        new_content: str,
        instruction: str = "",
        format_style: str = "bullets",
        ctx: ToolContext | None = None,
    ) -> tuple[str, str]:
        """
        Semantic AI merger: merges `new_content` into `existing_note["content_md"]` according to
        `instruction`, deduplicating, updating superseded values, and preserving unrelated facts
        and `[x]`/`[ ]` checkboxes. Returns `(updated_md, diff_summary)`.
        """
        existing_md = str(existing_note.get("content_md") or "")
        addition = str(new_content or "").strip()
        settings = self._settings_store.current
        if not str(getattr(settings, "gemini_api_key", "") or "").strip():
            merged = self.smart_append(existing_md, addition, format_style)
            return merged, "Appended update to note (no API key for semantic merge)"

        gemini, _decision = _build_notes_gemini_client(
            ctx,
            settings,
            complex_task=True,
            instruction=f"{instruction}\n{addition}",
        )
        style_guide = _format_style_guidance(format_style)
        prompt = (
            f"Note Title: {existing_note.get('title', 'Untitled Note')}\n"
            f"Notebook: {existing_note.get('notebook', 'Inbox')}\n\n"
            f"EXISTING NOTE MARKDOWN:\n```markdown\n{existing_md}\n```\n\n"
            f"NEW INFORMATION / CONTENT TO INTEGRATE:\n```text\n{addition}\n```\n\n"
            f"USER INSTRUCTION: {instruction or 'Adapt and merge the new information cleanly into the existing note.'}\n"
            f"FORMAT STYLE: {style_guide}.\n\n"
            "STRICT RULES:\n"
            "1. Merge new information into the matching existing sections/headings (or create a clean new section if needed).\n"
            "2. Deduplicate repeated points.\n"
            "3. Update outdated values/numbers/dates when explicitly superseded by the new information.\n"
            "4. PRESERVE all unrelated existing facts, sections, and exact `- [x]` / `- [ ]` checkbox states.\n"
            "5. Keep the note concise, readable Markdown in the note's language.\n"
            '6. Return ONLY a JSON object: `{"markdown": "<full updated markdown>", "change_summary": "<crisp <=90 char summary>"}`.'
        )
        sys_instr = (
            "You are J.A.R.V.I.S. Smart Notes Semantic Merger. Merge new facts cleanly into existing Markdown notes "
            "without losing unrelated facts or checkbox states. Respond with valid JSON only."
        )
        try:
            raw = await gemini.deep_think(
                task=prompt,
                system_instruction=sys_instr,
                max_output_tokens=4096,
            )
            parsed = _parse_structured_note_json(raw, fallback_title=str(existing_note.get("title") or "Note"))
            updated_md = parsed["markdown"].strip()
            if updated_md:
                summary = parsed["change_summary"] or "Adapted note with new details"
                return updated_md, summary
        except Exception as exc:
            log.warning("Semantic note adaptation failed (%s) — falling back to smart_append", exc)

        fallback_md = self.smart_append(existing_md, addition, format_style)
        return fallback_md, "Appended details to note"

    # --- High-Level Capture + Apply Helper (used by take_note and REST /capture-*) ---

    async def capture_and_apply(
        self,
        *,
        source: str,
        note_id: str | None = None,
        title: str | None = None,
        instruction: str = "",
        format_style: str = "bullets",
        mode: str = "auto",
        notebook: str | None = None,
        tags: Any = None,
        monitor: str | int | None = "all",
        camera: str | int | None = "0",
        show_window: bool | None = None,
        ctx: ToolContext | None = None,
    ) -> tuple[bool, dict[str, Any] | None, str]:
        """Captures from screen or camera and creates/appends/adapts/replaces a note atomically."""
        clean_mode = (mode or "auto").strip().lower()
        if clean_mode not in VALID_NOTE_MODES:
            clean_mode = "auto"
        clean_style = (format_style or "bullets").strip().lower()
        if clean_style not in VALID_NOTE_FORMATS:
            clean_style = "bullets"

        existing: dict[str, Any] | None = None
        if clean_mode != "create":
            if note_id and note_id not in ("new", "create"):
                existing = self._db.get_note(note_id)
            elif title:
                existing = self._db.find_note_by_title(title)
            elif self.active_note_id:
                existing = self._db.get_note(self.active_note_id)

        effective_mode = clean_mode
        if clean_mode == "auto":
            if existing is None:
                effective_mode = "create"
            elif instruction and _ADAPT_HINT_RE.search(instruction):
                effective_mode = "adapt"
            else:
                effective_mode = "append"

        if source == "screen":
            cap = await self.capture_from_screen(
                monitor=monitor,
                instruction=instruction,
                format_style=clean_style,
                existing_note=existing if effective_mode == "adapt" else None,
                mode=effective_mode,
                ctx=ctx,
            )
        else:
            cap = await self.capture_from_camera(
                camera=camera,
                instruction=instruction,
                format_style=clean_style,
                existing_note=existing if effective_mode == "adapt" else None,
                mode=effective_mode,
                ctx=ctx,
            )

        if not cap.get("ok"):
            return False, None, str(cap.get("error") or f"Failed to capture note from {source}.")

        extracted_md = str(cap.get("markdown") or "").strip()
        cap_title = str(cap.get("title") or "").strip()
        cap_summary = str(cap.get("change_summary") or f"Captured key points from {source}").strip()
        cap_tags = _parse_tags_input(cap.get("tags"))
        user_tags = _parse_tags_input(tags)
        source_ctx = str(cap.get("source_context") or source)

        auto_show = bool(getattr(self._settings_store.current, "notes_auto_show_window", True))
        should_open = auto_show if show_window is None else bool(show_window)

        if existing is not None and effective_mode != "create":
            merged_tags = _parse_tags_input(list(existing.get("tags", [])) + cap_tags + user_tags)
            if effective_mode == "adapt":
                final_md = extracted_md
            elif effective_mode == "replace":
                final_md = extracted_md
            else:
                final_md = self.smart_append(existing["content_md"], extracted_md, clean_style)

            updated = await self.update_note(
                existing["note_id"],
                title=(title.strip() if title and title.strip() else None),
                content_md=final_md,
                notebook=(notebook.strip() if notebook and notebook.strip() else None),
                tags=merged_tags,
                source_context=source_ctx,
                push_undo=True,
                open_window=True if should_open else None,
                change_summary=cap_summary,
                highlight=True,
            )
            if updated is None:
                return False, None, "Could not update target note."
            return True, updated, f"Updated '{updated['title']}': {cap_summary}."

        final_title = (title or "").strip() or cap_title or (
            "Screen Notes" if source == "screen" else "Camera Notes"
        )
        merged_tags = _parse_tags_input(cap_tags + user_tags)
        created = await self.create_note(
            title=final_title,
            content_md=extracted_md,
            notebook=(notebook or "").strip() or "Inbox",
            tags=merged_tags,
            source_context=source_ctx,
            open_window=should_open,
            change_summary=cap_summary,
            highlight=True,
        )
        return True, created, f"Created '{created['title']}': {cap_summary}."


# --- AI Tools ---


class TakeNoteTool(JarvisTool):
    spec = ToolSpec(
        name="take_note",
        description=(
            "Creates, appends to, semantically adapts, or replaces a persistent CRDT mesh-synced Markdown note "
            "and optionally opens/updates the live floating Note Studio window. Supports one-shot capture from "
            "text, desktop screen(s) (`source='screen'`), webcam/camera (`source='camera'`), Windows clipboard "
            "(`source='clipboard'`), or J.A.R.V.I.S.'s previous reply (`source='last_reply'`). Continues the "
            "active working note naturally unless a different title or mode='create' is specified."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "mode",
                "string",
                "How to write the note: 'auto' (continues active/matched note or creates new), 'append' (fast bullet/checklist append), "
                "'adapt' (semantic AI merge into matching sections preserving existing facts & checkboxes), 'create' (always new note), or 'replace'.",
                enum=list(VALID_NOTE_MODES),
            ),
            ToolParam(
                "source",
                "string",
                "Where note content comes from: 'text' (default), 'screen' (one-shot screen fact capture), "
                "'camera' (one-shot camera/whiteboard capture), 'clipboard', or 'last_reply'.",
                enum=list(VALID_NOTE_SOURCES),
            ),
            ToolParam(
                "content",
                "string",
                "The note text to record (for source='text'), OR the extraction/adaptation instruction when source is 'screen', 'camera', 'clipboard', or 'last_reply'.",
            ),
            ToolParam("title", "string", "Optional note title (matches an existing note or names a new note)."),
            ToolParam("note_id", "string", "Optional exact note_id to target."),
            ToolParam("notebook", "string", "Optional notebook/folder name (default 'Inbox', e.g. 'Study', 'Work', 'Ideas')."),
            ToolParam("tags", "string", "Optional comma-separated or JSON array of tags (e.g. 'physics,exam')."),
            ToolParam(
                "format_style",
                "string",
                "Markdown formatting style: 'bullets' (default), 'summary', 'checklist', 'study_notes', 'qa_flashcards', or 'table'.",
                enum=list(VALID_NOTE_FORMATS),
            ),
            ToolParam(
                "show_window",
                "boolean",
                "Whether to open/focus the floating Note Studio window (defaults to settings.notes_auto_show_window).",
            ),
            ToolParam(
                "monitor",
                "string",
                "Monitor selector for source='screen': 'all' (default), 'primary', 'left', 'right', or '1'/'2'.",
            ),
            ToolParam(
                "camera",
                "string",
                "Camera selector for source='camera': '0' (default), '1', camera name substring, or 'all'.",
            ),
        ],
    )

    def __init__(self, manager: NotesManager) -> None:
        self._manager = manager

    @staticmethod
    def _extract_last_assistant_reply(ctx: ToolContext) -> str:
        orch = ctx.orchestrator
        if orch is None:
            return ""
        direct = str(getattr(orch, "last_assistant_reply", "") or "").strip()
        if direct:
            return direct
        history = getattr(orch, "_history", None) or []
        for msg in reversed(history):
            if getattr(msg, "role", "") == "assistant":
                txt = str(getattr(msg, "content", "") or "").strip()
                if txt:
                    return txt
        return ""

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        mgr = ctx.notes_manager or self._manager
        raw_mode = str(args.get("mode") or "auto").strip().lower()
        mode = raw_mode if raw_mode in VALID_NOTE_MODES else "auto"
        raw_source = str(args.get("source") or "text").strip().lower()
        source = raw_source if raw_source in VALID_NOTE_SOURCES else "text"
        content = str(args.get("content") or "").strip()
        title = str(args.get("title") or "").strip() or None
        note_id = str(args.get("note_id") or "").strip() or None
        notebook = str(args.get("notebook") or "").strip() or None
        tags = args.get("tags")
        raw_style = str(args.get("format_style") or "bullets").strip().lower()
        format_style = raw_style if raw_style in VALID_NOTE_FORMATS else "bullets"

        auto_show = bool(getattr(ctx.settings_store.current, "notes_auto_show_window", True))
        show_window = _coerce_optional_bool(args.get("show_window"), auto_show)

        # One-shot Screen or Camera Vision capture
        if source in ("screen", "camera"):
            ok, note, msg = await mgr.capture_and_apply(
                source=source,
                note_id=note_id,
                title=title,
                instruction=content,
                format_style=format_style,
                mode=mode,
                notebook=notebook,
                tags=tags,
                monitor=args.get("monitor"),
                camera=args.get("camera"),
                show_window=show_window,
                ctx=ctx,
            )
            if not ok or note is None:
                return ToolResult.fail(msg)
            return ToolResult.ok(msg, data={"note": note, "window_open": mgr.window_open})

        # Resolve text payload for clipboard / last_reply / text
        instruction = ""
        source_ctx = source
        if source == "clipboard":
            clip_text = await asyncio.to_thread(get_windows_clipboard_sync)
            clip_clean = str(clip_text or "").strip()
            if not clip_clean:
                return ToolResult.fail("Windows clipboard is empty — nothing to save to notes.")
            instruction = content
            body_text = clip_clean[:12000]
            source_ctx = "clipboard"
        elif source == "last_reply":
            last_rep = self._extract_last_assistant_reply(ctx)
            if not last_rep:
                return ToolResult.fail("No recent J.A.R.V.I.S. reply is available to save to notes.")
            instruction = content
            body_text = last_rep[:12000]
            source_ctx = "last_reply"
        else:
            body_text = content
            if not body_text and not title:
                return ToolResult.fail("Please provide note content or specify source='screen'/'camera'/'clipboard'/'last_reply'.")

        # Resolve target existing note
        existing: dict[str, Any] | None = None
        if mode != "create":
            if note_id:
                existing = ctx.db.get_note(note_id)
            elif title:
                existing = ctx.db.find_note_by_title(title)
            elif mgr.active_note_id:
                existing = ctx.db.get_note(mgr.active_note_id)

        effective_mode = mode
        if mode == "auto":
            effective_mode = "create" if existing is None else "append"

        user_tags = _parse_tags_input(tags)

        if existing is not None and effective_mode != "create":
            merged_tags = _parse_tags_input(list(existing.get("tags", [])) + user_tags)
            if effective_mode == "adapt":
                updated_md, diff_summary = await mgr.adapt_note_content(
                    existing,
                    body_text,
                    instruction=instruction or content,
                    format_style=format_style,
                    ctx=ctx,
                )
                change_summary = diff_summary
            elif effective_mode == "replace":
                updated_md = mgr.smart_append("", body_text, format_style)
                change_summary = f"Replaced content from {source}" if source != "text" else "Replaced note content"
            else:
                updated_md = mgr.smart_append(existing["content_md"], body_text, format_style)
                added_lines = max(1, len([ln for ln in body_text.splitlines() if ln.strip()]))
                src_tag = f" from {source.replace('_', ' ')}" if source != "text" else ""
                change_summary = (
                    f"Added {added_lines} item{'s' if added_lines != 1 else ''}{src_tag}"
                )

            updated = await mgr.update_note(
                existing["note_id"],
                title=(title if title else None),
                content_md=updated_md,
                notebook=notebook,
                tags=merged_tags,
                source_context=source_ctx,
                push_undo=True,
                open_window=True if show_window else None,
                change_summary=change_summary,
                highlight=True,
            )
            if updated is None:
                return ToolResult.fail("Could not update target note.")
            return ToolResult.ok(
                f"Updated '{updated['title']}': {change_summary}.",
                data={"note": updated, "window_open": mgr.window_open},
            )

        # Create a brand new note
        formatted_md = mgr.smart_append("", body_text, format_style) if body_text else ""
        final_title = title or _derive_title_from_content(
            formatted_md or body_text,
            fallback=("Clipboard Note" if source == "clipboard" else "Assistant Note" if source == "last_reply" else "Quick Note"),
        )
        src_suffix = f" from {source.replace('_', ' ')}" if source != "text" else ""
        change_summary = f"Created note{src_suffix}"
        created = await mgr.create_note(
            title=final_title,
            content_md=formatted_md,
            notebook=notebook or "Inbox",
            tags=user_tags,
            source_context=source_ctx,
            open_window=show_window,
            change_summary=change_summary,
            highlight=True,
        )
        return ToolResult.ok(
            f"Created note '{created['title']}'{src_suffix}.",
            data={"note": created, "window_open": mgr.window_open},
        )


class ManageNotesTool(JarvisTool):
    spec = ToolSpec(
        name="manage_notes",
        description=(
            "Manages persistent CRDT mesh-synced Markdown notes and the floating Note Studio window: "
            "open, read, search, list, undo, redo, rename, pin, unpin, export to `.md`, delete (tombstone), "
            "or close_window."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Action to perform on notes or the floating Notes window.",
                required=True,
                enum=list(VALID_MANAGE_ACTIONS),
            ),
            ToolParam("note_id", "string", "Optional exact note_id."),
            ToolParam("title", "string", "Optional note title (exact or partial match)."),
            ToolParam("query", "string", "Search query for action='search' or filter for 'list'."),
            ToolParam("notebook", "string", "Notebook filter for action='list'."),
            ToolParam("new_title", "string", "New title for action='rename'."),
            ToolParam("export_path", "string", "Optional destination file or directory path for action='export'."),
            ToolParam(
                "position",
                "string",
                "Floating window placement for action='open': 'top_right', 'top_left', 'bottom_right', 'bottom_left', or 'center'.",
                enum=list(VALID_NOTES_POSITIONS),
            ),
            ToolParam("width", "integer", "Optional floating window width in pixels (280..1280)."),
            ToolParam("height", "integer", "Optional floating window height in pixels (240..960)."),
        ],
    )

    def __init__(self, manager: NotesManager) -> None:
        self._manager = manager

    def _resolve_note(
        self,
        args: dict[str, Any],
        ctx: ToolContext,
        mgr: NotesManager,
    ) -> dict[str, Any] | None:
        nid = str(args.get("note_id") or "").strip()
        if nid:
            return ctx.db.get_note(nid)
        title = str(args.get("title") or "").strip()
        if title:
            return ctx.db.find_note_by_title(title)
        if mgr.active_note_id:
            act = ctx.db.get_note(mgr.active_note_id)
            if act is not None:
                return act
        notes = ctx.db.list_notes(include_archived=False, limit=1)
        return notes[0] if notes else None

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        mgr = ctx.notes_manager or self._manager
        action = str(args.get("action") or "").strip().lower()
        if action not in VALID_MANAGE_ACTIONS:
            return ToolResult.fail(f"Unknown manage_notes action '{action}'.")

        if action == "close_window":
            await mgr.close_window()
            return ToolResult.ok("Closed the floating Notes window.", data={"window_open": False})

        if action == "list":
            notebook = str(args.get("notebook") or "").strip() or None
            query = str(args.get("query") or "").strip() or None
            notes = ctx.db.list_notes(notebook=notebook, query=query, include_archived=False, limit=50)
            if not notes:
                return ToolResult.ok("No notes saved yet.", data={"notes": []})
            lines = [
                f"- {'[Pinned] ' if n.get('pinned') else ''}{n['title']} ({n['notebook']}) [id={n['note_id']}]"
                for n in notes[:20]
            ]
            return ToolResult.ok(
                f"Found {len(notes)} note{'s' if len(notes) != 1 else ''}:\n" + "\n".join(lines),
                data={"notes": notes},
            )

        if action == "search":
            q = str(args.get("query") or args.get("title") or "").strip()
            if not q:
                return ToolResult.fail("Please provide a search query.")
            matches = ctx.db.search_notes(q, limit=25)
            if not matches:
                return ToolResult.ok(f"No notes matched '{q}'.", data={"notes": []})
            lines = []
            for n in matches[:10]:
                snippet = re.sub(r"\s+", " ", str(n.get("content_md") or "")).strip()[:120]
                lines.append(f"- {n['title']} ({n['notebook']}, id={n['note_id']}): {snippet}")
            return ToolResult.ok(
                f"Found {len(matches)} matching note{'s' if len(matches) != 1 else ''}:\n" + "\n".join(lines),
                data={"notes": matches},
            )

        target = self._resolve_note(args, ctx, mgr)
        if target is None:
            if action == "open":
                await mgr.open_window(
                    position=args.get("position"),
                    width=args.get("width"),
                    height=args.get("height"),
                )
                return ToolResult.ok("Opened the floating Notes window.", data={"window_open": True})
            return ToolResult.fail("No matching note found.")

        nid = target["note_id"]

        if action == "open":
            opened = await mgr.open_window(
                nid,
                position=args.get("position"),
                width=args.get("width"),
                height=args.get("height"),
            )
            return ToolResult.ok(
                f"Opened note '{target['title']}' in the floating Notes window.",
                data={"note": opened, "window_open": True},
            )

        if action == "read":
            tags_str = ", ".join(target.get("tags") or [])
            header = f"Note '{target['title']}' (Notebook: {target['notebook']}" + (
                f", Tags: {tags_str}" if tags_str else ""
            ) + ")"
            body = target.get("content_md") or "(empty note)"
            return ToolResult.ok(f"{header}\n\n{body}", data={"note": target})

        if action == "undo":
            ok, note, msg = await mgr.undo(nid)
            return ToolResult(success=ok, output=msg, data={"note": note})

        if action == "redo":
            ok, note, msg = await mgr.redo(nid)
            return ToolResult(success=ok, output=msg, data={"note": note})

        if action == "rename":
            new_title = str(args.get("new_title") or "").strip()
            if not new_title:
                return ToolResult.fail("Please provide new_title to rename the note.")
            old_title = target["title"]
            updated = await mgr.update_note(
                nid,
                title=new_title,
                push_undo=True,
                change_summary=f"Renamed to '{new_title}'",
                highlight=True,
            )
            return ToolResult.ok(
                f"Renamed note '{old_title}' to '{new_title}'.",
                data={"note": updated},
            )

        if action in ("pin", "unpin"):
            pin_val = action == "pin"
            updated = await mgr.update_note(
                nid,
                pinned=pin_val,
                push_undo=False,
                change_summary=("Pinned note" if pin_val else "Unpinned note"),
                highlight=False,
            )
            return ToolResult.ok(
                f"{'Pinned' if pin_val else 'Unpinned'} note '{target['title']}'.",
                data={"note": updated},
            )

        if action == "export":
            export_path = str(args.get("export_path") or "").strip() or None
            try:
                saved = await asyncio.to_thread(mgr.export_note_to_file, target, export_path)
            except Exception as exc:
                return ToolResult.fail(f"Could not export note: {exc}")
            return ToolResult.ok(
                f"Exported '{target['title']}' to {saved}.",
                data={"path": str(saved), "note": target},
            )

        if action == "delete":
            ok, msg = await mgr.delete_note(nid)
            return ToolResult(success=ok, output=msg, data={"deleted_note_id": nid if ok else None})

        return ToolResult.fail(f"Unhandled manage_notes action '{action}'.")


def notes_tools(manager: NotesManager) -> list[JarvisTool]:
    return [TakeNoteTool(manager), ManageNotesTool(manager)]
