"""
J.A.R.V.I.S. Windows v6.7.0 — Full Free Google Workspace Integration:
  - Async `GoogleWorkspaceClient` with single-flight OAuth token caching & HTTP 401 auto-refresh
  - `GoogleDriveNotesSync`: pure-Python Markdown + YAML frontmatter serializer/parser and
    bidirectional CRDT LWW sync between local SQLite Smart Notes and Drive folder "J.A.R.V.I.S. Notes"
    (supporting `.md`/`.txt` files AND native Google Docs exported as `text/plain`)
  - 9 AI Tools matching Android & iOS exact names & parameter schemas:
      google_gmail, google_calendar, google_drive, google_docs, google_sheets,
      google_slides, google_tasks, google_contacts, google_keep
"""

from __future__ import annotations

import asyncio
import base64
import datetime
import email.message
import hashlib
import html
import json
import logging
import re
import subprocess
import sys
import time
import urllib.parse
import uuid
import webbrowser
from typing import Any, Awaitable, Callable

import httpx

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .oauth_loopback import GOOGLE_TOKEN_URL

log = logging.getLogger("jarvis.google_workspace")

GMAIL_BASE = "https://gmail.googleapis.com/gmail/v1/users/me"
CALENDAR_BASE = "https://www.googleapis.com/calendar/v3"
DRIVE_BASE = "https://www.googleapis.com/drive/v3"
DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"
DOCS_BASE = "https://docs.googleapis.com/v1"
SHEETS_BASE = "https://sheets.googleapis.com/v4"
SLIDES_BASE = "https://slides.googleapis.com/v1"
TASKS_BASE = "https://tasks.googleapis.com/tasks/v1"
PEOPLE_BASE = "https://people.googleapis.com/v1"
KEEP_BASE = "https://keep.googleapis.com/v1"
KEEP_WEB_URL = "https://keep.google.com/"

JARVIS_DRIVE_NOTES_FOLDER = "J.A.R.V.I.S. Notes"
GOOGLE_DOC_MIME = "application/vnd.google-apps.document"
GOOGLE_SHEET_MIME = "application/vnd.google-apps.spreadsheet"
GOOGLE_SLIDE_MIME = "application/vnd.google-apps.presentation"
GOOGLE_FOLDER_MIME = "application/vnd.google-apps.folder"

GOOGLE_WORKSPACE_TOOL_NAMES: tuple[str, ...] = (
    "google_gmail",
    "google_calendar",
    "google_drive",
    "google_docs",
    "google_sheets",
    "google_slides",
    "google_tasks",
    "google_contacts",
    "google_keep",
)

_SLUG_INVALID_RE = re.compile(r"[^a-zA-Z0-9._\- ]+")
_HEADING_RE = re.compile(r"^\s*#{1,3}\s+(.+?)\s*$")
_DATE_ONLY_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")


class GoogleWorkspaceError(RuntimeError):
    """Raised when a Google Workspace API call fails or is not connected."""

    def __init__(self, message: str, status_code: int = 0) -> None:
        super().__init__(message)
        self.status_code = status_code


# --- Helpers ---


def _copy_text_to_clipboard_sync(text: str) -> bool:
    """Best-effort Windows clipboard copy via clip.exe (safe no-op on non-Win32)."""
    if not text:
        return False
    if sys.platform != "win32":
        return False
    try:
        proc = subprocess.Popen(
            ["clip.exe"],
            stdin=subprocess.PIPE,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            creationflags=subprocess.CREATE_NO_WINDOW,
        )
        proc.communicate(text.encode("utf-16-le"), timeout=3.0)
        return proc.returncode == 0
    except Exception:
        return False


def _read_text_from_clipboard_sync() -> str:
    """Best-effort Windows clipboard read via PowerShell Get-Clipboard (safe empty on non-Win32)."""
    if sys.platform != "win32":
        return ""
    try:
        out = subprocess.check_output(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", "Get-Clipboard -Raw"],
            stderr=subprocess.DEVNULL,
            timeout=3.0,
            creationflags=subprocess.CREATE_NO_WINDOW,
        ).decode("utf-8", errors="ignore")
        return out.strip()
    except Exception:
        return ""


def _derive_snippet_title(content: str, fallback: str = "J.A.R.V.I.S. Document") -> str:
    """Derives a clean short document title from the first meaningful line of content."""
    for raw_line in str(content or "").replace("\r\n", "\n").splitlines():
        line = re.sub(r"^\s*(?:#{1,6}|[-*•]+|\d+[.)])\s*", "", raw_line).strip()
        line = re.sub(r"\s+", " ", line).strip(" .,:;-–—\"'")
        if line:
            if len(line) > 54:
                clipped = line[:54].rsplit(" ", 1)[0].strip() or line[:54].strip()
                return clipped
            return line
    return fallback


def _open_url_in_browser(url: str) -> bool:
    try:
        return bool(webbrowser.open(url, new=2))
    except Exception:
        return False


def _extract_google_api_error(resp: httpx.Response) -> str:
    try:
        data = resp.json()
        if isinstance(data, dict):
            err = data.get("error")
            if isinstance(err, dict):
                msg = str(err.get("message") or "").strip()
                reasons: list[str] = []
                for det in err.get("details") or []:
                    if isinstance(det, dict) and det.get("reason"):
                        r = str(det["reason"]).strip()
                        if r and r not in reasons:
                            reasons.append(r)
                for eitem in err.get("errors") or []:
                    if isinstance(eitem, dict) and eitem.get("reason"):
                        r = str(eitem["reason"]).strip()
                        if r and r not in reasons:
                            reasons.append(r)
                if msg:
                    if reasons and not any(r in msg for r in reasons):
                        return f"{msg} [{', '.join(reasons[:2])}]"
                    return msg
                if reasons:
                    return ", ".join(reasons[:2])
            elif isinstance(err, str) and err:
                desc = str(data.get("error_description") or "").strip()
                return f"{err}: {desc}" if desc else err
    except Exception:
        pass
    return (resp.text or f"HTTP {resp.status_code}")[:260]


def _slug_drive_filename(title: str, note_id: str) -> str:
    raw = str(title or "").strip()
    cleaned = _SLUG_INVALID_RE.sub("", raw)
    cleaned = re.sub(r"\s+", " ", cleaned).strip(" ._-")
    if not cleaned:
        cleaned = f"note-{note_id[-8:]}" if note_id else "Untitled Note"
    cleaned = cleaned[:96].strip(" ._-") or "Untitled Note"
    return f"{cleaned}.md"


def _parse_iso_to_ms(raw: str | None) -> int:
    s = str(raw or "").strip()
    if not s:
        return 0
    try:
        dt = datetime.datetime.fromisoformat(s.replace("Z", "+00:00"))
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=datetime.timezone.utc)
        return int(dt.timestamp() * 1000)
    except Exception:
        return 0


_TZ_OFFSET_RE = re.compile(r"(?:[zZ]|[+-]\d{2}:?\d{2})$")
_SHEET1_PREFIX_RE = re.compile(r"^(?:'Sheet1'|Sheet1)!(.*)$", re.IGNORECASE)


def _local_tzinfo() -> datetime.tzinfo:
    return datetime.datetime.now().astimezone().tzinfo or datetime.timezone.utc


def _ensure_rfc3339(raw: str | None, *, end_of_day: bool = False) -> str:
    """Ensures an ISO-8601 timestamp carries explicit RFC 3339 timezone info for Google Calendar API."""
    s = str(raw or "").strip()
    if not s:
        return ""
    local_tz = _local_tzinfo()
    if _DATE_ONLY_RE.match(s):
        d = datetime.date.fromisoformat(s)
        t = datetime.time(23, 59, 59) if end_of_day else datetime.time(0, 0, 0)
        return datetime.datetime.combine(d, t, tzinfo=local_tz).isoformat()
    try:
        norm = s[:-1] + "+00:00" if s.endswith(("Z", "z")) else s
        dt = datetime.datetime.fromisoformat(norm)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=local_tz)
        return dt.isoformat()
    except Exception:
        if not _TZ_OFFSET_RE.search(s):
            offset_str = datetime.datetime.now(local_tz).strftime("%z")
            if len(offset_str) == 5:
                offset_str = f"{offset_str[:3]}:{offset_str[3:]}"
            return f"{s}{offset_str or 'Z'}"
        return s


def _build_calendar_time_obj(raw: str) -> dict[str, str]:
    """Builds a Google Calendar API `start`/`end` object with automatic local timezone offset."""
    s = str(raw or "").strip()
    if _DATE_ONLY_RE.match(s):
        return {"date": s}
    obj: dict[str, str] = {"dateTime": _ensure_rfc3339(s)}
    tz = _local_tzinfo()
    tz_key = getattr(tz, "key", None)
    if isinstance(tz_key, str) and "/" in tz_key:
        obj["timeZone"] = tz_key
    return obj


def _build_calendar_event_times(
    start_iso: str, end_iso: str | None = None
) -> tuple[dict[str, str], dict[str, str]]:
    """Builds timezone-safe (start, end) objects, auto-defaulting omitted end to +1h (or +1 day for all-day)."""
    start_obj = _build_calendar_time_obj(start_iso)
    end_clean = str(end_iso or "").strip()
    if end_clean:
        end_obj = _build_calendar_time_obj(end_clean)
    elif "date" in start_obj:
        d0 = datetime.date.fromisoformat(start_obj["date"])
        end_obj = {"date": (d0 + datetime.timedelta(days=1)).isoformat()}
    else:
        dt0 = datetime.datetime.fromisoformat(start_obj["dateTime"].replace("Z", "+00:00"))
        end_obj = {"dateTime": (dt0 + datetime.timedelta(hours=1)).isoformat()}
        if "timeZone" in start_obj:
            end_obj["timeZone"] = start_obj["timeZone"]
    return start_obj, end_obj


def _normalize_tags_list(raw: Any) -> list[str]:
    if raw is None:
        return []
    if isinstance(raw, str):
        s = raw.strip()
        if not s:
            return []
        if s.startswith("["):
            try:
                arr = json.loads(s)
                if isinstance(arr, list):
                    items = [str(x).strip() for x in arr if x is not None]
                else:
                    items = [s]
            except Exception:
                items = [p.strip().strip('"').strip("'") for p in s.strip("[]").split(",")]
        else:
            items = [p.strip() for p in s.split(",")]
    elif isinstance(raw, (list, tuple, set)):
        items = [str(x).strip() for x in raw if x is not None]
    else:
        items = [str(raw).strip()]
    out: list[str] = []
    seen: set[str] = set()
    for it in items:
        clean = it.strip().lstrip("#").strip()
        if not clean:
            continue
        low = clean.lower()
        if low in seen:
            continue
        seen.add(low)
        out.append(clean[:40])
    return out


def _yaml_quote(value: str) -> str:
    escaped = (
        str(value or "")
        .replace("\\", "\\\\")
        .replace('"', '\\"')
        .replace("\r", " ")
        .replace("\n", " ")
    )
    return f'"{escaped}"'


def _yaml_unquote(raw: str) -> str:
    s = raw.strip()
    if len(s) >= 2 and s[0] == '"' and s[-1] == '"':
        inner = s[1:-1]
        return inner.replace('\\"', '"').replace("\\\\", "\\")
    if len(s) >= 2 and s[0] == "'" and s[-1] == "'":
        return s[1:-1].replace("''", "'")
    return s


# --- Pure-Python Markdown + YAML Frontmatter Notes Codec (Matches Android Byte-for-Byte) ---


def serialize_note_to_markdown(note: dict[str, Any]) -> str:
    """
    Serializes a J.A.R.V.I.S. note into Markdown with YAML frontmatter matching Android/iOS:
    fields: note_id, title, notebook, tags, pinned, updated_at_ms.
    """
    note_id = str(note.get("note_id") or "").strip() or f"note_{uuid.uuid4().hex[:12]}"
    title = str(note.get("title") or "Untitled Note").strip() or "Untitled Note"
    notebook = str(note.get("notebook") or "Inbox").strip() or "Inbox"
    tags = _normalize_tags_list(
        note.get("tags") if note.get("tags") is not None else note.get("tags_json")
    )
    pinned = bool(note.get("pinned", False))
    updated_at_ms = int(note.get("updated_at_ms") or int(time.time() * 1000))
    body = str(note.get("content_md") or "").replace("\r\n", "\n").rstrip()

    tags_yaml = "[" + ", ".join(_yaml_quote(t) for t in tags) + "]"
    lines = [
        "---",
        f"note_id: {note_id}",
        f"title: {_yaml_quote(title)}",
        f"notebook: {_yaml_quote(notebook)}",
        f"tags: {tags_yaml}",
        f"pinned: {'true' if pinned else 'false'}",
        f"updated_at_ms: {updated_at_ms}",
        "---",
        "",
    ]
    if body:
        lines.append(body)
        lines.append("")
    return "\n".join(lines)


def parse_markdown_to_note(
    markdown_text: str,
    *,
    fallback_note_id: str = "",
    fallback_title: str = "Untitled Note",
    fallback_notebook: str = "Inbox",
    fallback_updated_at_ms: int = 0,
) -> dict[str, Any]:
    """
    Parses a Markdown document (with optional YAML frontmatter) into a normalized J.A.R.V.I.S. note dict.
    Handles J.A.R.V.I.S. frontmatter (`note_id`, `title`, `notebook`, `tags`, `pinned`, `updated_at_ms`),
    Obsidian frontmatter (`id`), and plain `.md`/`.txt`/Google Docs exports with zero frontmatter.
    """
    text = str(markdown_text or "").replace("\r\n", "\n").lstrip("\ufeff")
    meta: dict[str, Any] = {}
    body = text

    if text.startswith("---\n") or text == "---":
        rest = text[4:] if text.startswith("---\n") else ""
        lines = rest.split("\n")
        end_idx = -1
        for i, ln in enumerate(lines):
            if ln.strip() == "---":
                end_idx = i
                break
        if end_idx != -1:
            fm_lines = lines[:end_idx]
            body = "\n".join(lines[end_idx + 1 :]).lstrip("\n")
            current_list_key: str | None = None
            for fl in fm_lines:
                stripped = fl.strip()
                if not stripped or stripped.startswith("#"):
                    continue
                if current_list_key and stripped.startswith("- "):
                    meta.setdefault(current_list_key, []).append(_yaml_unquote(stripped[2:]))
                    continue
                current_list_key = None
                if ":" not in fl:
                    continue
                k, raw_v = fl.split(":", 1)
                key = k.strip().lower()
                val = raw_v.strip()
                if key == "tags":
                    if not val:
                        meta["tags"] = []
                        current_list_key = "tags"
                    else:
                        meta["tags"] = _normalize_tags_list(val)
                else:
                    meta[key] = _yaml_unquote(val)

    note_id = str(meta.get("note_id") or meta.get("id") or fallback_note_id or "").strip()
    title = str(meta.get("title") or "").strip()
    if not title:
        for ln in body.splitlines():
            m = _HEADING_RE.match(ln)
            if m:
                title = m.group(1).strip()
                break
    if not title:
        clean_fb = re.sub(r"\.(?:md|txt)$", "", str(fallback_title or "").strip(), flags=re.IGNORECASE)
        title = clean_fb or "Untitled Note"

    notebook = str(meta.get("notebook") or fallback_notebook or "Inbox").strip() or "Inbox"
    tags = _normalize_tags_list(meta.get("tags"))

    pinned_raw = str(meta.get("pinned") or "").strip().lower()
    pinned = pinned_raw in ("true", "1", "yes", "on")

    upd_ms = 0
    if "updated_at_ms" in meta:
        try:
            upd_ms = int(float(str(meta["updated_at_ms"]).strip()))
        except Exception:
            upd_ms = 0
    elif "updated" in meta:
        upd_ms = _parse_iso_to_ms(str(meta["updated"]))
    if upd_ms <= 0:
        upd_ms = int(fallback_updated_at_ms or 0)

    return {
        "note_id": note_id,
        "title": title[:160],
        "notebook": notebook[:80],
        "tags": tags,
        "pinned": 1 if pinned else 0,
        "content_md": body.rstrip("\n"),
        "updated_at_ms": upd_ms,
    }


def _note_content_hash(note: dict[str, Any]) -> str:
    canonical = json.dumps(
        {
            "title": str(note.get("title") or ""),
            "notebook": str(note.get("notebook") or "Inbox"),
            "tags": _normalize_tags_list(
                note.get("tags") if note.get("tags") is not None else note.get("tags_json")
            ),
            "pinned": bool(note.get("pinned", False)),
            "content_md": str(note.get("content_md") or "").replace("\r\n", "\n").rstrip(),
        },
        sort_keys=True,
        ensure_ascii=False,
    )
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()[:16]


# --- Async Google Workspace Client ---


class GoogleWorkspaceClient:
    """
    Async Google Workspace REST client with single-flight in-memory access token caching,
    automatic refresh (<60s remaining or HTTP 401), and DPAPI settings integration.
    """

    def __init__(
        self,
        settings_store: Any,
        *,
        http_client: httpx.AsyncClient | None = None,
        on_token_rotated: Callable[[], Awaitable[None]] | None = None,
    ) -> None:
        self._settings_store = settings_store
        self._external_http = http_client
        self._on_token_rotated = on_token_rotated
        self._lock = asyncio.Lock()
        self._cached_access_token: str = ""
        self._cached_for_refresh: str = ""
        self._expires_at_mono: float = 0.0

    def is_connected(self) -> bool:
        return bool(self._settings_store.current.is_google_workspace_connected())

    def clear_token_cache(self) -> None:
        self._cached_access_token = ""
        self._cached_for_refresh = ""
        self._expires_at_mono = 0.0

    async def get_access_token(self, force_refresh: bool = False) -> str:
        s = self._settings_store.current
        if not s.is_google_workspace_connected():
            raise GoogleWorkspaceError(
                "Google Workspace is not connected. Connect your Google account in J.A.R.V.I.S. Settings -> Ecosystem."
            )

        refresh_tok = s.google_refresh_token.strip()
        client_id = s.google_client_id.strip()
        client_secret = s.google_client_secret.strip()

        async with self._lock:
            now = time.monotonic()
            if (
                not force_refresh
                and self._cached_access_token
                and self._cached_for_refresh == refresh_tok
                and (self._expires_at_mono - now) > 60.0
            ):
                return self._cached_access_token

            form: dict[str, str] = {
                "grant_type": "refresh_token",
                "client_id": client_id,
                "refresh_token": refresh_tok,
            }
            if client_secret:
                form["client_secret"] = client_secret

            owns = self._external_http is None
            client = self._external_http or httpx.AsyncClient(timeout=15.0)
            try:
                resp = await client.post(GOOGLE_TOKEN_URL, data=form)
            finally:
                if owns:
                    await client.aclose()

            if resp.status_code >= 400:
                detail = _extract_google_api_error(resp)
                raise GoogleWorkspaceError(
                    f"Google OAuth token refresh failed ({resp.status_code}): {detail}. "
                    "Reconnect Google Workspace in Settings -> Ecosystem.",
                    status_code=resp.status_code,
                )

            data = resp.json() or {}
            access_token = str(data.get("access_token") or "").strip()
            expires_in = int(data.get("expires_in") or 3600)
            rotated_refresh = str(data.get("refresh_token") or "").strip()
            if not access_token:
                raise GoogleWorkspaceError("Google token refresh returned no access_token.")

            if rotated_refresh and rotated_refresh != refresh_tok:
                self._settings_store.update({"google_refresh_token": rotated_refresh})
                refresh_tok = rotated_refresh
                if self._on_token_rotated is not None:
                    try:
                        await self._on_token_rotated()
                    except Exception:
                        pass

            self._cached_access_token = access_token
            self._cached_for_refresh = refresh_tok
            self._expires_at_mono = time.monotonic() + max(120, expires_in)
            return access_token

    async def request(
        self,
        method: str,
        url: str,
        *,
        params: dict[str, Any] | None = None,
        json_body: Any = None,
        content: bytes | str | None = None,
        headers: dict[str, str] | None = None,
        expect_json: bool = True,
        timeout: float = 20.0,
    ) -> Any:
        token = await self.get_access_token(force_refresh=False)
        owns = self._external_http is None
        client = self._external_http or httpx.AsyncClient(timeout=timeout)
        try:
            for attempt in range(2):
                req_headers = {"Authorization": f"Bearer {token}"}
                if headers:
                    req_headers.update(headers)
                resp = await client.request(
                    method,
                    url,
                    params=params,
                    json=json_body,
                    content=content,
                    headers=req_headers,
                )
                if resp.status_code == 401 and attempt == 0:
                    token = await self.get_access_token(force_refresh=True)
                    continue
                if resp.status_code == 204:
                    return {} if expect_json else ""
                if resp.status_code >= 400:
                    detail = _extract_google_api_error(resp)
                    hint = ""
                    if resp.status_code == 403 and (
                        "disabled" in detail.lower() or "service_disabled" in detail.lower()
                    ):
                        hint = " Enable this API in your free Google Cloud Console project."
                    raise GoogleWorkspaceError(
                        f"Google API error (HTTP {resp.status_code}): {detail}{hint}",
                        status_code=resp.status_code,
                    )
                if not expect_json:
                    return resp.text
                if not resp.content:
                    return {}
                return resp.json()
            raise GoogleWorkspaceError("Google API request failed after token refresh.", status_code=401)
        finally:
            if owns:
                await client.aclose()

    async def drive_find_first_by_name_and_mime(
        self, name_query: str, mime_type: str | None = None
    ) -> dict[str, Any] | None:
        """Finds the best-matching non-trashed Google Drive file by name and optional MIME type."""
        q_name = str(name_query or "").strip()
        if not q_name:
            return None
        esc = q_name.replace("\\", "\\\\").replace("'", "\\'")
        clauses = ["trashed=false"]
        if mime_type:
            clauses.append(f"mimeType='{mime_type}'")
        clauses.append(f"name contains '{esc}'")
        data = await self.request(
            "GET",
            f"{DRIVE_BASE}/files",
            params={
                "q": " and ".join(clauses),
                "fields": "files(id,name,mimeType,modifiedTime)",
                "orderBy": "modifiedTime desc",
                "pageSize": 10,
            },
        )
        files = [f for f in (data.get("files") or []) if isinstance(f, dict) and f.get("id")]
        if not files:
            return None
        low = q_name.lower()
        for f in files:
            if str(f.get("name") or "").strip().lower() == low:
                return f
        return files[0]

    async def docs_create_document(self, title: str, initial_text: str = "") -> dict[str, Any]:
        """Creates a Google Doc and verifies batchUpdate when inserting initial text."""
        clean_title = str(title or "").strip() or "Untitled Document"
        created = await self.request(
            "POST", f"{DOCS_BASE}/documents", json_body={"title": clean_title}
        )
        did = str(created.get("documentId") or "").strip()
        if not did:
            raise GoogleWorkspaceError("Google Docs create did not return a documentId.")
        if initial_text:
            batch_res = await self.request(
                "POST",
                f"{DOCS_BASE}/documents/{did}:batchUpdate",
                json_body={
                    "requests": [
                        {"insertText": {"location": {"index": 1}, "text": initial_text}}
                    ]
                },
            )
            if isinstance(batch_res, dict) and batch_res.get("error"):
                err_obj = batch_res["error"]
                err_msg = (
                    err_obj.get("message") if isinstance(err_obj, dict) else str(err_obj)
                ) or "Unknown batchUpdate error"
                raise GoogleWorkspaceError(
                    f"Created Google Doc '{clean_title}' (id={did}), but inserting text failed: {err_msg}"
                )
        return {
            "documentId": did,
            "title": str(created.get("title") or clean_title),
            "url": f"https://docs.google.com/document/d/{did}/edit",
        }

    async def sheets_read_range(self, spreadsheet_id: str, range_a1: str = "") -> dict[str, Any]:
        """Reads a Google Sheets range with locale-agnostic default 'A1:Z50' and Sheet1! fallback."""
        clean_range = str(range_a1 or "").strip() or "A1:Z50"
        rng_enc = urllib.parse.quote(clean_range, safe="!:")
        try:
            return await self.request(
                "GET", f"{SHEETS_BASE}/spreadsheets/{spreadsheet_id}/values/{rng_enc}"
            )
        except GoogleWorkspaceError as exc:
            m = _SHEET1_PREFIX_RE.match(clean_range)
            if exc.status_code == 400 and m and "parse range" in str(exc).lower():
                fallback_range = (m.group(1) or "A1:Z50").strip() or "A1:Z50"
                fb_enc = urllib.parse.quote(fallback_range, safe="!:")
                return await self.request(
                    "GET", f"{SHEETS_BASE}/spreadsheets/{spreadsheet_id}/values/{fb_enc}"
                )
            raise

    async def sheets_append_row(
        self, spreadsheet_id: str, rows: list[list[Any]], range_a1: str = ""
    ) -> dict[str, Any]:
        """Appends rows using locale-agnostic default range 'A1' (works on German 'Tabellenblatt1', etc.)."""
        clean_range = str(range_a1 or "").strip() or "A1"
        rng_enc = urllib.parse.quote(clean_range, safe="!:")
        try:
            return await self.request(
                "POST",
                f"{SHEETS_BASE}/spreadsheets/{spreadsheet_id}/values/{rng_enc}:append",
                params={"valueInputOption": "USER_ENTERED", "insertDataOption": "INSERT_ROWS"},
                json_body={"values": rows},
            )
        except GoogleWorkspaceError as exc:
            m = _SHEET1_PREFIX_RE.match(clean_range)
            if exc.status_code == 400 and m and "parse range" in str(exc).lower():
                fallback_range = (m.group(1) or "A1").strip() or "A1"
                fb_enc = urllib.parse.quote(fallback_range, safe="!:")
                return await self.request(
                    "POST",
                    f"{SHEETS_BASE}/spreadsheets/{spreadsheet_id}/values/{fb_enc}:append",
                    params={"valueInputOption": "USER_ENTERED", "insertDataOption": "INSERT_ROWS"},
                    json_body={"values": rows},
                )
            raise

    async def sheets_update_range(
        self, spreadsheet_id: str, rows: list[list[Any]], range_a1: str = ""
    ) -> dict[str, Any]:
        """Updates cells using locale-agnostic default range 'A1' (works on non-English Google Sheets)."""
        clean_range = str(range_a1 or "").strip() or "A1"
        rng_enc = urllib.parse.quote(clean_range, safe="!:")
        try:
            return await self.request(
                "PUT",
                f"{SHEETS_BASE}/spreadsheets/{spreadsheet_id}/values/{rng_enc}",
                params={"valueInputOption": "USER_ENTERED"},
                json_body={"values": rows},
            )
        except GoogleWorkspaceError as exc:
            m = _SHEET1_PREFIX_RE.match(clean_range)
            if exc.status_code == 400 and m and "parse range" in str(exc).lower():
                fallback_range = (m.group(1) or "A1").strip() or "A1"
                fb_enc = urllib.parse.quote(fallback_range, safe="!:")
                return await self.request(
                    "PUT",
                    f"{SHEETS_BASE}/spreadsheets/{spreadsheet_id}/values/{fb_enc}",
                    params={"valueInputOption": "USER_ENTERED"},
                    json_body={"values": rows},
                )
            raise

    async def _probe_workspace_api(
        self,
        *,
        key: str,
        name: str,
        mime_type: str,
        sample_files: list[dict[str, Any]],
        build_url: Callable[[str], str],
        params: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Non-destructively probes Docs/Sheets/Slides by reading 1 existing file or checking 404 vs 403 SERVICE_DISABLED."""
        target_id = ""
        target_name = ""
        for f in sample_files:
            if str(f.get("mimeType") or "") == mime_type and f.get("id"):
                target_id = str(f["id"])
                target_name = str(f.get("name") or target_id)
                break
        if not target_id:
            try:
                found = await self.request(
                    "GET",
                    f"{DRIVE_BASE}/files",
                    params={
                        "q": f"mimeType='{mime_type}' and trashed=false",
                        "fields": "files(id,name)",
                        "pageSize": 1,
                    },
                )
                items = found.get("files") or []
                if items and items[0].get("id"):
                    target_id = str(items[0]["id"])
                    target_name = str(items[0].get("name") or target_id)
            except Exception:
                pass

        is_probe = not bool(target_id)
        probe_id = target_id or "jarvis_health_probe_nonexistent_id"
        try:
            await self.request("GET", build_url(probe_id), params=params)
            detail = f"API enabled (read '{target_name}')" if target_name else "API enabled"
            return {"service": "google", "key": key, "name": name, "ok": True, "status": "ok", "detail": detail}
        except GoogleWorkspaceError as exc:
            msg = str(exc)
            low = msg.lower()
            if is_probe and exc.status_code == 404:
                return {
                    "service": "google",
                    "key": key,
                    "name": name,
                    "ok": True,
                    "status": "ok",
                    "detail": "API enabled (verified via 404 probe)",
                }
            if exc.status_code == 403 and ("service_disabled" in low or "disabled" in low or "not been used" in low):
                return {
                    "service": "google",
                    "key": key,
                    "name": name,
                    "ok": False,
                    "status": "error",
                    "detail": f"API disabled in Google Cloud Console: {msg}",
                }
            return {"service": "google", "key": key, "name": name, "ok": False, "status": "error", "detail": msg}
        except Exception as exc:
            return {"service": "google", "key": key, "name": name, "ok": False, "status": "error", "detail": str(exc)}

    async def run_full_health_check(self) -> dict[str, Any]:
        """Runs live non-destructive checks for OAuth Token, Gmail, Calendar, Drive, Docs, Sheets, Slides, Tasks & Contacts."""
        if not self.is_connected():
            return {
                "connected": False,
                "ok": False,
                "summary": "Google Workspace is not connected.",
                "checks": [
                    {
                        "service": "google",
                        "key": "google_oauth",
                        "name": "Google OAuth Token",
                        "ok": False,
                        "status": "skipped",
                        "detail": "Not connected.",
                    }
                ],
            }

        checks: list[dict[str, Any]] = []
        try:
            await self.get_access_token(force_refresh=True)
            email_hint = str(getattr(self._settings_store.current, "google_account_email", "") or "").strip()
            checks.append(
                {
                    "service": "google",
                    "key": "google_oauth",
                    "name": "Google OAuth Token",
                    "ok": True,
                    "status": "ok",
                    "detail": f"Access token valid ({email_hint})" if email_hint else "Access token valid",
                }
            )
        except Exception as exc:
            checks.append(
                {
                    "service": "google",
                    "key": "google_oauth",
                    "name": "Google OAuth Token",
                    "ok": False,
                    "status": "error",
                    "detail": str(exc),
                }
            )
            return {
                "connected": True,
                "ok": False,
                "summary": "Google Workspace: 0/1 checks passed (OAuth token refresh failed).",
                "checks": checks,
            }

        sample_files: list[dict[str, Any]] = []
        try:
            drv = await self.request(
                "GET",
                f"{DRIVE_BASE}/files",
                params={"q": "trashed=false", "fields": "files(id,name,mimeType)", "pageSize": 10},
            )
            sample_files = [f for f in (drv.get("files") or []) if isinstance(f, dict)]
            drive_check = {
                "service": "google",
                "key": "google_drive",
                "name": "Google Drive",
                "ok": True,
                "status": "ok",
                "detail": f"Drive API reachable ({len(sample_files)} sample file(s))",
            }
        except Exception as exc:
            drive_check = {
                "service": "google",
                "key": "google_drive",
                "name": "Google Drive",
                "ok": False,
                "status": "error",
                "detail": str(exc),
            }

        async def _check_gmail() -> dict[str, Any]:
            try:
                prof = await self.request("GET", f"{GMAIL_BASE}/profile")
                addr = str(prof.get("emailAddress") or "").strip()
                total = prof.get("messagesTotal")
                detail = f"Gmail reachable ({addr}" + (f", {total} messages" if total is not None else "") + ")" if addr else "Gmail API reachable"
                return {"service": "google", "key": "google_gmail", "name": "Google Gmail", "ok": True, "status": "ok", "detail": detail}
            except Exception as exc:
                return {"service": "google", "key": "google_gmail", "name": "Google Gmail", "ok": False, "status": "error", "detail": str(exc)}

        async def _check_calendar() -> dict[str, Any]:
            try:
                cal = await self.request("GET", f"{CALENDAR_BASE}/users/me/calendarList", params={"maxResults": 1})
                cnt = len(cal.get("items") or [])
                return {"service": "google", "key": "google_calendar", "name": "Google Calendar", "ok": True, "status": "ok", "detail": f"Calendar API reachable ({cnt} calendar sampled)"}
            except Exception as exc:
                return {"service": "google", "key": "google_calendar", "name": "Google Calendar", "ok": False, "status": "error", "detail": str(exc)}

        async def _check_tasks() -> dict[str, Any]:
            try:
                tl = await self.request("GET", f"{TASKS_BASE}/users/@me/lists", params={"maxResults": 1})
                cnt = len(tl.get("items") or [])
                return {"service": "google", "key": "google_tasks", "name": "Google Tasks", "ok": True, "status": "ok", "detail": f"Tasks API reachable ({cnt} list sampled)"}
            except Exception as exc:
                return {"service": "google", "key": "google_tasks", "name": "Google Tasks", "ok": False, "status": "error", "detail": str(exc)}

        async def _check_contacts() -> dict[str, Any]:
            try:
                res = await self.request(
                    "GET", f"{PEOPLE_BASE}/people/me/connections", params={"personFields": "names", "pageSize": 1}
                )
                cnt = len(res.get("connections") or [])
                return {"service": "google", "key": "google_contacts", "name": "Google Contacts", "ok": True, "status": "ok", "detail": f"People API reachable ({cnt} contact sampled)"}
            except Exception as exc:
                return {"service": "google", "key": "google_contacts", "name": "Google Contacts", "ok": False, "status": "error", "detail": str(exc)}

        gmail_c, cal_c, docs_c, sheets_c, slides_c, tasks_c, contacts_c = await asyncio.gather(
            _check_gmail(),
            _check_calendar(),
            self._probe_workspace_api(
                key="google_docs",
                name="Google Docs",
                mime_type=GOOGLE_DOC_MIME,
                sample_files=sample_files,
                build_url=lambda fid: f"{DOCS_BASE}/documents/{fid}",
            ),
            self._probe_workspace_api(
                key="google_sheets",
                name="Google Sheets",
                mime_type=GOOGLE_SHEET_MIME,
                sample_files=sample_files,
                build_url=lambda sid: f"{SHEETS_BASE}/spreadsheets/{sid}",
                params={"fields": "properties.title"},
            ),
            self._probe_workspace_api(
                key="google_slides",
                name="Google Slides",
                mime_type=GOOGLE_SLIDE_MIME,
                sample_files=sample_files,
                build_url=lambda pid: f"{SLIDES_BASE}/presentations/{pid}",
                params={"fields": "title"},
            ),
            _check_tasks(),
            _check_contacts(),
        )

        checks.extend([gmail_c, cal_c, drive_check, docs_c, sheets_c, slides_c, tasks_c, contacts_c])
        passed = sum(1 for c in checks if c["ok"])
        return {
            "connected": True,
            "ok": passed == len(checks),
            "summary": f"Google Workspace: {passed}/{len(checks)} checks passed",
            "checks": checks,
        }


# --- Bidirectional Google Drive Notes Sync ---


class GoogleDriveNotesSync:
    """
    Bidirectional CRDT LWW sync between local J.A.R.V.I.S. SQLite Smart Notes and
    Google Drive folder "J.A.R.V.I.S. Notes".
    Supports `.md`/`.txt` files and native Google Docs exported as `text/plain`.
    """

    def __init__(
        self,
        client: GoogleWorkspaceClient,
        db: Any,
        settings_store: Any,
        *,
        notes_manager: Any = None,
        folder_name: str = JARVIS_DRIVE_NOTES_FOLDER,
    ) -> None:
        self._client = client
        self._db = db
        self._settings_store = settings_store
        self._notes_manager = notes_manager
        self._folder_name = folder_name
        self._folder_id: str | None = None
        self._lock = asyncio.Lock()

    def clear_cache(self) -> None:
        self._folder_id = None

    async def _ensure_notes_folder(self) -> str:
        if self._folder_id:
            return self._folder_id
        escaped_name = self._folder_name.replace("'", "\\'")
        q = (
            f"mimeType='{GOOGLE_FOLDER_MIME}' and name='{escaped_name}' "
            "and trashed=false"
        )
        data = await self._client.request(
            "GET",
            f"{DRIVE_BASE}/files",
            params={"q": q, "fields": "files(id,name)", "pageSize": 5},
        )
        files = data.get("files") or []
        if files:
            self._folder_id = str(files[0]["id"])
            return self._folder_id
        created = await self._client.request(
            "POST",
            f"{DRIVE_BASE}/files",
            params={"fields": "id,name"},
            json_body={"name": self._folder_name, "mimeType": GOOGLE_FOLDER_MIME},
        )
        self._folder_id = str(created["id"])
        return self._folder_id

    @staticmethod
    def _build_multipart_payload(
        metadata: dict[str, Any], content_text: str, mime_type: str = "text/markdown"
    ) -> tuple[bytes, str]:
        boundary = f"jarvis_boundary_{uuid.uuid4().hex[:16]}"
        meta_json = json.dumps(metadata, ensure_ascii=False)
        parts = [
            f"--{boundary}\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n{meta_json}\r\n",
            f"--{boundary}\r\nContent-Type: {mime_type}; charset=UTF-8\r\n\r\n{content_text}\r\n",
            f"--{boundary}--\r\n",
        ]
        body = "".join(parts).encode("utf-8")
        return body, f"multipart/related; boundary={boundary}"

    async def _list_folder_files(self, folder_id: str) -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        page_token: str | None = None
        for _ in range(10):
            params: dict[str, Any] = {
                "q": f"'{folder_id}' in parents and trashed=false",
                "fields": "nextPageToken,files(id,name,mimeType,modifiedTime,appProperties)",
                "pageSize": 100,
            }
            if page_token:
                params["pageToken"] = page_token
            resp = await self._client.request("GET", f"{DRIVE_BASE}/files", params=params)
            out.extend(resp.get("files") or [])
            page_token = resp.get("nextPageToken")
            if not page_token:
                break
        return out

    async def _download_remote_file_text(self, file_item: dict[str, Any]) -> str | None:
        fid = str(file_item.get("id") or "")
        mime = str(file_item.get("mimeType") or "").lower()
        name = str(file_item.get("name") or "").lower()
        if not fid or mime == GOOGLE_FOLDER_MIME:
            return None
        if mime == GOOGLE_DOC_MIME:
            text = await self._client.request(
                "GET",
                f"{DRIVE_BASE}/files/{fid}/export",
                params={"mimeType": "text/plain"},
                expect_json=False,
            )
            return str(text or "")
        if (
            mime.startswith("text/")
            or mime in ("application/markdown", "application/x-markdown", "application/octet-stream")
            or name.endswith((".md", ".markdown", ".txt"))
        ):
            text = await self._client.request(
                "GET",
                f"{DRIVE_BASE}/files/{fid}",
                params={"alt": "media"},
                expect_json=False,
            )
            return str(text or "")
        return None

    async def _create_drive_note_file(self, folder_id: str, note: dict[str, Any]) -> dict[str, Any]:
        nid = str(note["note_id"])
        md = serialize_note_to_markdown(note)
        fname = _slug_drive_filename(str(note.get("title") or "Untitled Note"), nid)
        meta = {
            "name": fname,
            "parents": [folder_id],
            "mimeType": "text/markdown",
            "appProperties": {
                "jarvis_note_id": nid,
                "jarvis_updated_at_ms": str(int(note.get("updated_at_ms") or 0)),
                "jarvis_content_sha": _note_content_hash(note),
            },
        }
        body, ctype = self._build_multipart_payload(meta, md, "text/markdown")
        return await self._client.request(
            "POST",
            f"{DRIVE_UPLOAD_BASE}/files",
            params={"uploadType": "multipart", "fields": "id,name,modifiedTime,appProperties"},
            content=body,
            headers={"Content-Type": ctype},
        )

    async def _update_drive_note_file(
        self, file_id: str, note: dict[str, Any], *, is_google_doc: bool = False
    ) -> dict[str, Any]:
        nid = str(note["note_id"])
        md = serialize_note_to_markdown(note)
        fname = _slug_drive_filename(str(note.get("title") or "Untitled Note"), nid)
        meta: dict[str, Any] = {
            "appProperties": {
                "jarvis_note_id": nid,
                "jarvis_updated_at_ms": str(int(note.get("updated_at_ms") or 0)),
                "jarvis_content_sha": _note_content_hash(note),
            }
        }
        if not is_google_doc:
            meta["name"] = fname
        body, ctype = self._build_multipart_payload(
            meta,
            md,
            "text/plain" if is_google_doc else "text/markdown",
        )
        return await self._client.request(
            "PATCH",
            f"{DRIVE_UPLOAD_BASE}/files/{file_id}",
            params={"uploadType": "multipart", "fields": "id,name,modifiedTime,appProperties"},
            content=body,
            headers={"Content-Type": ctype},
        )

    async def _trash_drive_file(self, file_id: str) -> None:
        await self._client.request(
            "PATCH",
            f"{DRIVE_BASE}/files/{file_id}",
            json_body={"trashed": True},
        )

    async def push_note(self, note: dict[str, Any]) -> bool:
        """Async single-note push (or Drive trash on tombstone delete) hooked into NotesManager."""
        s = self._settings_store.current
        if not s.is_google_workspace_connected() or not s.google_notes_drive_sync_enabled:
            return False
        nid = str(note.get("note_id") or "").strip()
        if not nid:
            return False
        async with self._lock:
            try:
                folder_id = await self._ensure_notes_folder()
                escaped_nid = nid.replace("'", "\\'")
                found = await self._client.request(
                    "GET",
                    f"{DRIVE_BASE}/files",
                    params={
                        "q": (
                            f"'{folder_id}' in parents and trashed=false "
                            f"and appProperties has {{ key='jarvis_note_id' and value='{escaped_nid}' }}"
                        ),
                        "fields": "files(id,name,mimeType,appProperties)",
                        "pageSize": 5,
                    },
                )
                existing_files = found.get("files") or []
                is_deleted = int(note.get("deleted") or 0) != 0
                if is_deleted:
                    for f in existing_files:
                        await self._trash_drive_file(str(f["id"]))
                    return True
                if existing_files:
                    target = existing_files[0]
                    await self._update_drive_note_file(
                        str(target["id"]),
                        note,
                        is_google_doc=(str(target.get("mimeType") or "") == GOOGLE_DOC_MIME),
                    )
                else:
                    await self._create_drive_note_file(folder_id, note)
                return True
            except Exception as exc:
                log.debug("Google Drive single-note push failed for %s: %s", nid, exc)
                return False

    async def sync_all(self) -> dict[str, Any]:
        """Performs full bidirectional CRDT LWW sync with Drive folder 'J.A.R.V.I.S. Notes'."""
        if not self._client.is_connected():
            raise GoogleWorkspaceError(
                "Google Workspace is not connected. Connect Google Workspace in Settings -> Ecosystem first."
            )
        async with self._lock:
            folder_id = await self._ensure_notes_folder()
            remote_files = await self._list_folder_files(folder_id)

            snap = self._db.export_sync_snapshot()
            local_by_id: dict[str, dict[str, Any]] = {}
            for row in snap.get("notes", []) or []:
                nid = str(row.get("note_id") or "").strip()
                if nid:
                    local_by_id[nid] = row

            pushed = 0
            pulled = 0
            trashed = 0
            unchanged = 0
            matched_local_ids: set[str] = set()

            for rf in remote_files:
                fid = str(rf.get("id") or "")
                mime = str(rf.get("mimeType") or "")
                if not fid or mime == GOOGLE_FOLDER_MIME:
                    continue
                text = await self._download_remote_file_text(rf)
                if text is None:
                    continue

                app_props = rf.get("appProperties") if isinstance(rf.get("appProperties"), dict) else {}
                prop_nid = str(app_props.get("jarvis_note_id") or "").strip()
                drive_mod_ms = _parse_iso_to_ms(rf.get("modifiedTime"))
                parsed = parse_markdown_to_note(
                    text,
                    fallback_note_id=prop_nid or f"gdrive_{fid}",
                    fallback_title=str(rf.get("name") or "Google Drive Note"),
                    fallback_updated_at_ms=drive_mod_ms,
                )
                nid = parsed["note_id"] or prop_nid or f"gdrive_{fid}"
                parsed["note_id"] = nid
                matched_local_ids.add(nid)

                prop_sha = str(app_props.get("jarvis_content_sha") or "").strip()
                remote_sha = _note_content_hash(parsed)
                prop_upd_ms = 0
                try:
                    prop_upd_ms = int(app_props.get("jarvis_updated_at_ms") or 0)
                except Exception:
                    prop_upd_ms = 0

                # Detect external Drive/Docs edits via content hash change vs last uploaded metadata
                if prop_sha and remote_sha != prop_sha:
                    remote_ts = max(drive_mod_ms, int(parsed.get("updated_at_ms") or 0), prop_upd_ms + 1)
                else:
                    remote_ts = int(parsed.get("updated_at_ms") or 0) or prop_upd_ms or drive_mod_ms
                if remote_ts <= 0:
                    remote_ts = int(time.time() * 1000)

                local = local_by_id.get(nid)
                if local is None:
                    self._db.upsert_note(
                        note_id=nid,
                        title=parsed["title"],
                        content_md=parsed["content_md"],
                        notebook=parsed["notebook"],
                        tags=parsed["tags"],
                        pinned=bool(parsed["pinned"]),
                        source_context=f"google_drive:{fid}",
                        updated_at_ms=remote_ts,
                    )
                    pulled += 1
                    # Stamp appProperties on newly imported files so future syncs match cleanly
                    if prop_nid != nid:
                        try:
                            await self._client.request(
                                "PATCH",
                                f"{DRIVE_BASE}/files/{fid}",
                                json_body={
                                    "appProperties": {
                                        "jarvis_note_id": nid,
                                        "jarvis_updated_at_ms": str(remote_ts),
                                        "jarvis_content_sha": remote_sha,
                                    }
                                },
                            )
                        except Exception:
                            pass
                    continue

                local_ts = int(local.get("updated_at_ms") or 0)
                local_deleted = int(local.get("deleted") or 0) != 0
                local_sha = _note_content_hash(local)

                if local_deleted:
                    if local_ts >= remote_ts:
                        await self._trash_drive_file(fid)
                        trashed += 1
                    else:
                        # Remote note was edited after local tombstone -> resurrect via CRDT LWW
                        self._db.upsert_note(
                            note_id=nid,
                            title=parsed["title"],
                            content_md=parsed["content_md"],
                            notebook=parsed["notebook"],
                            tags=parsed["tags"],
                            pinned=bool(parsed["pinned"]),
                            source_context=f"google_drive:{fid}",
                            updated_at_ms=remote_ts,
                        )
                        pulled += 1
                    continue

                if local_sha == remote_sha:
                    unchanged += 1
                elif remote_ts > local_ts:
                    self._db.upsert_note(
                        note_id=nid,
                        title=parsed["title"],
                        content_md=parsed["content_md"],
                        notebook=parsed["notebook"],
                        tags=parsed["tags"],
                        pinned=bool(parsed["pinned"]),
                        source_context=f"google_drive:{fid}",
                        updated_at_ms=remote_ts,
                    )
                    pulled += 1
                else:
                    await self._update_drive_note_file(
                        fid,
                        local,
                        is_google_doc=(mime == GOOGLE_DOC_MIME),
                    )
                    pushed += 1

            # Upload local active notes not yet present on Drive
            for nid, local in local_by_id.items():
                if nid in matched_local_ids:
                    continue
                if int(local.get("deleted") or 0) != 0:
                    continue
                await self._create_drive_note_file(folder_id, local)
                pushed += 1

            if pulled > 0 and self._notes_manager is not None:
                try:
                    await self._notes_manager.on_external_sync_merge()
                except Exception as exc:
                    log.debug("Post-Drive-sync UI refresh failed: %s", exc)

            msg = (
                f"Synced '{self._folder_name}' on Google Drive: "
                f"{pushed} pushed, {pulled} pulled, {trashed} trashed, {unchanged} unchanged."
            )
            return {
                "ok": True,
                "folder_name": self._folder_name,
                "folder_id": folder_id,
                "pushed": pushed,
                "pulled": pulled,
                "trashed": trashed,
                "unchanged": unchanged,
                "message": msg,
            }


# --- Gmail Body Extraction & MIME Builders ---


def _decode_b64url_utf8(data: str) -> str:
    clean = str(data or "").strip()
    if not clean:
        return ""
    try:
        raw = base64.urlsafe_b64decode(clean + "=" * (-len(clean) % 4))
        return raw.decode("utf-8", errors="replace")
    except Exception:
        return ""


def _extract_gmail_body(payload: dict[str, Any]) -> str:
    if not isinstance(payload, dict):
        return ""
    mime = str(payload.get("mimeType") or "").lower()
    body_data = (payload.get("body") or {}).get("data")
    if mime == "text/plain" and body_data:
        return _decode_b64url_utf8(body_data).strip()

    parts = payload.get("parts") or []
    plain_candidates: list[str] = []
    html_candidates: list[str] = []
    for part in parts:
        pmime = str(part.get("mimeType") or "").lower()
        pdata = (part.get("body") or {}).get("data")
        if pmime == "text/plain" and pdata:
            plain_candidates.append(_decode_b64url_utf8(pdata).strip())
        elif pmime == "text/html" and pdata:
            html_candidates.append(_decode_b64url_utf8(pdata).strip())
        elif part.get("parts"):
            nested = _extract_gmail_body(part)
            if nested:
                plain_candidates.append(nested)

    if plain_candidates:
        return "\n".join(c for c in plain_candidates if c).strip()
    if html_candidates:
        raw_html = "\n".join(html_candidates)
        no_script = re.sub(r"(?is)<(script|style).*?>.*?</\1>", " ", raw_html)
        stripped = html.unescape(re.sub(r"<[^>]+>", " ", no_script))
        return re.sub(r"\s+", " ", stripped).strip()
    if body_data:
        raw = _decode_b64url_utf8(body_data)
        if mime == "text/html":
            stripped = html.unescape(re.sub(r"<[^>]+>", " ", raw))
            return re.sub(r"\s+", " ", stripped).strip()
        return raw.strip()
    return ""


def _build_raw_mime_b64(
    *,
    to: str,
    subject: str,
    body: str,
    cc: str = "",
    in_reply_to: str = "",
    references: str = "",
) -> str:
    msg = email.message.EmailMessage()
    if to:
        msg["To"] = to
    if cc:
        msg["Cc"] = cc
    if subject:
        msg["Subject"] = subject
    if in_reply_to:
        msg["In-Reply-To"] = in_reply_to
    if references:
        msg["References"] = references
    msg.set_content(body or "")
    return base64.urlsafe_b64encode(msg.as_bytes()).decode("ascii").rstrip("=")


def _header_map(headers_list: list[dict[str, Any]] | None) -> dict[str, str]:
    out: dict[str, str] = {}
    for h in headers_list or []:
        name = str(h.get("name") or "").strip().lower()
        val = str(h.get("value") or "").strip()
        if name and val:
            out[name] = val
    return out


# --- 9 Google Workspace Tools ---


class GoogleGmailTool(JarvisTool):
    SENSITIVE_ACTIONS: frozenset[str] = frozenset({"send", "reply", "trash"})

    spec = ToolSpec(
        name="google_gmail",
        description=(
            "Access and manage the user's Gmail inbox: list, search, read, draft, send, reply, "
            "mark_read, archive, or trash messages. Sending, replying, and trashing require user confirmation."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Gmail action to perform.",
                required=True,
                enum=["list", "search", "read", "draft", "send", "reply", "mark_read", "archive", "trash"],
            ),
            ToolParam("query", "string", "Gmail search query (e.g. 'is:unread', 'from:alice', 'invoice')."),
            ToolParam("message_id", "string", "Gmail message ID for read, reply, mark_read, archive, or trash."),
            ToolParam("to", "string", "Recipient email address(es) for send or draft."),
            ToolParam("cc", "string", "Optional CC recipient email address(es)."),
            ToolParam("subject", "string", "Email subject for send, draft, or reply."),
            ToolParam("body", "string", "Plain-text email body for send, draft, or reply."),
            ToolParam("max_results", "integer", "Max emails to return for list/search (default 10, max 25)."),
        ],
    )

    def __init__(self, client: GoogleWorkspaceClient) -> None:
        self._client = client

    def requires_confirmation(self, args: dict[str, Any], safety_mode: str = "AUTONOMOUS") -> tuple[bool, str]:
        act = str(args.get("action") or "").strip().lower()
        if act in self.SENSITIVE_ACTIONS:
            if act == "send":
                to = str(args.get("to") or "recipient").strip()
                subj = str(args.get("subject") or "(no subject)").strip()
                return True, f"send email via Gmail to {to} with subject '{subj}'"
            if act == "reply":
                mid = str(args.get("message_id") or "").strip()
                q = str(args.get("query") or "").strip()
                target = mid or (f"matching '{q}'" if q else "(unspecified)")
                return True, f"send a Gmail reply to message {target}"
            if act == "trash":
                mid = str(args.get("message_id") or "").strip()
                q = str(args.get("query") or "").strip()
                target = mid or (f"matching '{q}'" if q else "(unspecified)")
                return True, f"move Gmail message {target} to Trash"
        return super().requires_confirmation(args, safety_mode)

    async def _resolve_message_id(self, args: dict[str, Any], act: str) -> tuple[str, str | None]:
        mid = str(args.get("message_id") or "").strip()
        if mid:
            return mid, None
        q = str(args.get("query") or "").strip()
        if not q and act != "reply":
            subj = str(args.get("subject") or "").strip()
            if subj:
                q = f"subject:{subj}"
        if not q:
            return "", f"Missing message_id (or query) for gmail {act}."
        found = await self._client.request(
            "GET", f"{GMAIL_BASE}/messages", params={"q": q, "maxResults": 1}
        )
        msgs = found.get("messages") or []
        if not msgs or not msgs[0].get("id"):
            return "", f"No Gmail message found matching query '{q}'."
        return str(msgs[0]["id"]), None

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        act = str(args.get("action") or "").strip().lower()
        try:
            if act in ("list", "search"):
                q = str(args.get("query") or "").strip()
                max_res = max(1, min(25, int(args.get("max_results") or 10)))
                params: dict[str, Any] = {"maxResults": max_res}
                if q:
                    params["q"] = q
                data = await self._client.request("GET", f"{GMAIL_BASE}/messages", params=params)
                msgs = data.get("messages") or []
                if not msgs:
                    return ToolResult.ok(f"No Gmail messages found{f' for query {q!r}' if q else ''}.")

                async def _fetch_meta(mid: str) -> dict[str, Any]:
                    return await self._client.request(
                        "GET",
                        f"{GMAIL_BASE}/messages/{mid}",
                        params={"format": "metadata", "metadataHeaders": ["From", "Subject", "Date"]},
                    )

                details = await asyncio.gather(*[_fetch_meta(str(m["id"])) for m in msgs[:max_res]])
                lines = [f"Gmail messages ({len(details)}):"]
                for d in details:
                    hdrs = _header_map((d.get("payload") or {}).get("headers"))
                    labels = d.get("labelIds") or []
                    unread_tag = " [UNREAD]" if "UNREAD" in labels else ""
                    frm = hdrs.get("from", "Unknown sender")
                    subj = hdrs.get("subject", "(No subject)")
                    dt = hdrs.get("date", "")
                    snippet = html.unescape(str(d.get("snippet") or ""))[:100]
                    lines.append(f"- [{d.get('id')}] {frm} — {subj} ({dt}){unread_tag}\n  {snippet}")
                return ToolResult.ok("\n".join(lines), data={"count": len(details)})

            if act == "read":
                mid, err = await self._resolve_message_id(args, act)
                if err or not mid:
                    return ToolResult.fail(err or "Missing message_id for gmail read.")
                d = await self._client.request("GET", f"{GMAIL_BASE}/messages/{mid}", params={"format": "full"})
                payload = d.get("payload") or {}
                hdrs = _header_map(payload.get("headers"))
                body = _extract_gmail_body(payload) or html.unescape(str(d.get("snippet") or ""))
                out = (
                    f"Message ID: {d.get('id')}\n"
                    f"From: {hdrs.get('from', '')}\n"
                    f"To: {hdrs.get('to', '')}\n"
                    f"Date: {hdrs.get('date', '')}\n"
                    f"Subject: {hdrs.get('subject', '(No subject)')}\n\n"
                    f"{body[:3500]}"
                )
                return ToolResult.ok(out, data={"message_id": d.get("id"), "thread_id": d.get("threadId")})

            if act == "draft":
                to = str(args.get("to") or "").strip()
                subj = str(args.get("subject") or "").strip()
                body = str(args.get("body") or "").strip()
                cc = str(args.get("cc") or "").strip()
                raw = _build_raw_mime_b64(to=to, subject=subj, body=body, cc=cc)
                res = await self._client.request(
                    "POST",
                    f"{GMAIL_BASE}/drafts",
                    json_body={"message": {"raw": raw}},
                )
                return ToolResult.ok(
                    f"Created Gmail draft (id={res.get('id')}) to {to or '(no recipient)'} — '{subj or '(no subject)'}'.",
                    data={"draft_id": res.get("id")},
                )

            if act == "send":
                to = str(args.get("to") or "").strip()
                if not to:
                    return ToolResult.fail("Missing recipient 'to' for gmail send.")
                subj = str(args.get("subject") or "").strip()
                body = str(args.get("body") or "").strip()
                cc = str(args.get("cc") or "").strip()
                raw = _build_raw_mime_b64(to=to, subject=subj, body=body, cc=cc)
                res = await self._client.request(
                    "POST",
                    f"{GMAIL_BASE}/messages/send",
                    json_body={"raw": raw},
                )
                return ToolResult.ok(
                    f"Email sent to {to} (subject: '{subj or '(no subject)'}', id={res.get('id')}).",
                    data={"message_id": res.get("id")},
                )

            if act == "reply":
                mid, err = await self._resolve_message_id(args, act)
                body = str(args.get("body") or "").strip()
                if err or not mid:
                    return ToolResult.fail(err or "Missing message_id for gmail reply.")
                if not body:
                    return ToolResult.fail("Missing reply body text.")
                orig = await self._client.request(
                    "GET",
                    f"{GMAIL_BASE}/messages/{mid}",
                    params={"format": "metadata", "metadataHeaders": ["From", "Reply-To", "Subject", "Message-ID", "References"]},
                )
                hdrs = _header_map((orig.get("payload") or {}).get("headers"))
                to = str(args.get("to") or hdrs.get("reply-to") or hdrs.get("from") or "").strip()
                orig_subj = hdrs.get("subject") or ""
                subj = str(args.get("subject") or "").strip() or (
                    orig_subj if orig_subj.lower().startswith("re:") else f"Re: {orig_subj}".strip()
                )
                orig_msg_id = hdrs.get("message-id", "")
                refs = f"{hdrs.get('references', '')} {orig_msg_id}".strip()
                raw = _build_raw_mime_b64(
                    to=to,
                    subject=subj,
                    body=body,
                    cc=str(args.get("cc") or "").strip(),
                    in_reply_to=orig_msg_id,
                    references=refs,
                )
                payload: dict[str, Any] = {"raw": raw}
                if orig.get("threadId"):
                    payload["threadId"] = orig["threadId"]
                res = await self._client.request("POST", f"{GMAIL_BASE}/messages/send", json_body=payload)
                return ToolResult.ok(
                    f"Sent reply to {to} ('{subj}', id={res.get('id')}).",
                    data={"message_id": res.get("id"), "thread_id": res.get("threadId")},
                )

            if act == "mark_read":
                mid, err = await self._resolve_message_id(args, act)
                if err or not mid:
                    return ToolResult.fail(err or "Missing message_id for mark_read.")
                await self._client.request(
                    "POST",
                    f"{GMAIL_BASE}/messages/{mid}/modify",
                    json_body={"removeLabelIds": ["UNREAD"]},
                )
                return ToolResult.ok(f"Marked Gmail message {mid} as read.", data={"message_id": mid})

            if act == "archive":
                mid, err = await self._resolve_message_id(args, act)
                if err or not mid:
                    return ToolResult.fail(err or "Missing message_id for archive.")
                await self._client.request(
                    "POST",
                    f"{GMAIL_BASE}/messages/{mid}/modify",
                    json_body={"removeLabelIds": ["INBOX"]},
                )
                return ToolResult.ok(f"Archived Gmail message {mid}.", data={"message_id": mid})

            if act == "trash":
                mid, err = await self._resolve_message_id(args, act)
                if err or not mid:
                    return ToolResult.fail(err or "Missing message_id for trash.")
                await self._client.request("POST", f"{GMAIL_BASE}/messages/{mid}/trash")
                return ToolResult.ok(f"Moved Gmail message {mid} to Trash.", data={"message_id": mid})

            return ToolResult.fail(f"Unsupported google_gmail action '{act}'.")
        except GoogleWorkspaceError as exc:
            return ToolResult.fail(str(exc))
        except Exception as exc:
            return ToolResult.fail(f"Gmail error: {exc}")


class GoogleCalendarTool(JarvisTool):
    SENSITIVE_ACTIONS: frozenset[str] = frozenset({"delete_event"})

    spec = ToolSpec(
        name="google_calendar",
        description=(
            "View, search, create, update, or delete Google Calendar events and list calendars. "
            "Deleting events requires user confirmation."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Calendar action to perform.",
                required=True,
                enum=["list_calendars", "list_events", "search", "create_event", "update_event", "delete_event"],
            ),
            ToolParam("calendar_id", "string", "Calendar ID (default 'primary')."),
            ToolParam("event_id", "string", "Event ID for update_event or delete_event."),
            ToolParam("query", "string", "Search text for search."),
            ToolParam("time_min", "string", "Start ISO-8601 datetime filter for list_events."),
            ToolParam("time_max", "string", "End ISO-8601 datetime filter for list_events."),
            ToolParam("summary", "string", "Event title/summary for create_event or update_event."),
            ToolParam("start", "string", "Start time in ISO-8601 (or YYYY-MM-DD for all-day)."),
            ToolParam("end", "string", "End time in ISO-8601 (defaults to +1h if omitted)."),
            ToolParam("description", "string", "Optional event description."),
            ToolParam("location", "string", "Optional event location."),
            ToolParam("attendees", "string", "Optional comma-separated attendee emails."),
            ToolParam("max_results", "integer", "Maximum events to return (default 15, max 50)."),
        ],
    )

    def __init__(self, client: GoogleWorkspaceClient) -> None:
        self._client = client

    def requires_confirmation(self, args: dict[str, Any], safety_mode: str = "AUTONOMOUS") -> tuple[bool, str]:
        act = str(args.get("action") or "").strip().lower()
        if act in self.SENSITIVE_ACTIONS:
            eid = str(args.get("event_id") or "").strip()
            hint = str(args.get("query") or args.get("summary") or "").strip()
            target = eid or (f"'{hint}'" if hint else "(unspecified)")
            return True, f"delete Google Calendar event {target}"
        return super().requires_confirmation(args, safety_mode)

    async def _resolve_event_id(self, cal_id: str, args: dict[str, Any], act: str) -> tuple[str, str | None]:
        eid = str(args.get("event_id") or "").strip()
        if eid:
            return eid, None
        lookup = str(args.get("query") or args.get("summary") or "").strip()
        if not lookup:
            return "", f"Missing event_id (or query/summary) for {act}."
        data = await self._client.request(
            "GET",
            f"{CALENDAR_BASE}/calendars/{cal_id}/events",
            params={"q": lookup, "singleEvents": "true", "orderBy": "startTime", "maxResults": 10},
        )
        items = [ev for ev in (data.get("items") or []) if isinstance(ev, dict) and ev.get("id")]
        if not items:
            return "", f"No Google Calendar event found matching '{lookup}'."
        low = lookup.lower()
        for ev in items:
            if str(ev.get("summary") or "").strip().lower() == low:
                return str(ev["id"]), None
        return str(items[0]["id"]), None

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        act = str(args.get("action") or "").strip().lower()
        cal_id = urllib.parse.quote(str(args.get("calendar_id") or "primary").strip() or "primary", safe="")
        try:
            if act == "list_calendars":
                data = await self._client.request("GET", f"{CALENDAR_BASE}/users/me/calendarList")
                items = data.get("items") or []
                if not items:
                    return ToolResult.ok("No Google Calendars found.")
                lines = [f"Google Calendars ({len(items)}):"]
                for c in items:
                    pri = " [PRIMARY]" if c.get("primary") else ""
                    lines.append(f"- {c.get('summary', '(unnamed)')}{pri} (id={c.get('id')})")
                return ToolResult.ok("\n".join(lines))

            if act in ("list_events", "search"):
                max_res = max(1, min(50, int(args.get("max_results") or 15)))
                params: dict[str, Any] = {
                    "singleEvents": "true",
                    "orderBy": "startTime",
                    "maxResults": max_res,
                }
                if act == "search":
                    q = str(args.get("query") or "").strip()
                    if not q:
                        return ToolResult.fail("Missing search query for google_calendar search.")
                    params["q"] = q
                    if args.get("time_min"):
                        params["timeMin"] = _ensure_rfc3339(str(args["time_min"]), end_of_day=False)
                    if args.get("time_max"):
                        params["timeMax"] = _ensure_rfc3339(str(args["time_max"]), end_of_day=True)
                else:
                    now_utc = datetime.datetime.now(datetime.timezone.utc)
                    tmin = _ensure_rfc3339(str(args.get("time_min") or ""), end_of_day=False) or now_utc.isoformat()
                    tmax = _ensure_rfc3339(str(args.get("time_max") or ""), end_of_day=True) or (
                        now_utc + datetime.timedelta(days=7)
                    ).isoformat()
                    params["timeMin"] = tmin
                    params["timeMax"] = tmax

                data = await self._client.request(
                    "GET", f"{CALENDAR_BASE}/calendars/{cal_id}/events", params=params
                )
                items = data.get("items") or []
                if not items:
                    return ToolResult.ok("No matching Google Calendar events found.")
                lines = [f"Google Calendar events ({len(items)}):"]
                for ev in items:
                    st = (ev.get("start") or {}).get("dateTime") or (ev.get("start") or {}).get("date") or "?"
                    en = (ev.get("end") or {}).get("dateTime") or (ev.get("end") or {}).get("date") or ""
                    loc = f" @ {ev['location']}" if ev.get("location") else ""
                    lines.append(
                        f"- [{ev.get('id')}] {ev.get('summary', '(Untitled)')} ({st} -> {en}){loc}"
                    )
                return ToolResult.ok("\n".join(lines), data={"count": len(items)})

            if act == "create_event":
                summary = str(args.get("summary") or "").strip()
                start_raw = str(args.get("start") or "").strip()
                end_raw = str(args.get("end") or "").strip()
                if not summary or not start_raw:
                    return ToolResult.fail("create_event requires both 'summary' and 'start'.")
                start_obj, end_obj = _build_calendar_event_times(start_raw, end_raw or None)

                body: dict[str, Any] = {
                    "summary": summary,
                    "start": start_obj,
                    "end": end_obj,
                }
                if args.get("description"):
                    body["description"] = str(args["description"])
                if args.get("location"):
                    body["location"] = str(args["location"])
                if args.get("attendees"):
                    emails = [e.strip() for e in str(args["attendees"]).split(",") if e.strip()]
                    if emails:
                        body["attendees"] = [{"email": em} for em in emails]

                created = await self._client.request(
                    "POST", f"{CALENDAR_BASE}/calendars/{cal_id}/events", json_body=body
                )
                return ToolResult.ok(
                    f"Created event '{created.get('summary', summary)}' (id={created.get('id')}) starting {start_raw}.",
                    data={"event_id": created.get("id"), "html_link": created.get("htmlLink")},
                )

            if act == "update_event":
                eid, err = await self._resolve_event_id(cal_id, args, act)
                if err or not eid:
                    return ToolResult.fail(err or "Missing event_id for update_event.")
                patch: dict[str, Any] = {}
                if args.get("summary") is not None:
                    patch["summary"] = str(args["summary"])
                if args.get("description") is not None:
                    patch["description"] = str(args["description"])
                if args.get("location") is not None:
                    patch["location"] = str(args["location"])
                if args.get("start"):
                    start_obj, end_obj = _build_calendar_event_times(
                        str(args["start"]), str(args.get("end") or "") or None
                    )
                    patch["start"] = start_obj
                    patch["end"] = end_obj
                elif args.get("end"):
                    patch["end"] = _build_calendar_time_obj(str(args["end"]))
                if not patch:
                    return ToolResult.fail("Provide at least one field to update on the event.")
                updated = await self._client.request(
                    "PATCH",
                    f"{CALENDAR_BASE}/calendars/{cal_id}/events/{urllib.parse.quote(eid, safe='')}",
                    json_body=patch,
                )
                return ToolResult.ok(
                    f"Updated calendar event '{updated.get('summary', eid)}' (id={eid}).",
                    data={"event_id": eid},
                )

            if act == "delete_event":
                eid, err = await self._resolve_event_id(cal_id, args, act)
                if err or not eid:
                    return ToolResult.fail(err or "Missing event_id for delete_event.")
                await self._client.request(
                    "DELETE",
                    f"{CALENDAR_BASE}/calendars/{cal_id}/events/{urllib.parse.quote(eid, safe='')}",
                )
                return ToolResult.ok(f"Deleted Google Calendar event {eid}.", data={"event_id": eid})

            return ToolResult.fail(f"Unsupported google_calendar action '{act}'.")
        except GoogleWorkspaceError as exc:
            return ToolResult.fail(str(exc))
        except Exception as exc:
            return ToolResult.fail(f"Google Calendar error: {exc}")


class GoogleDriveTool(JarvisTool):
    SENSITIVE_ACTIONS: frozenset[str] = frozenset({"trash_file"})

    spec = ToolSpec(
        name="google_drive",
        description=(
            "Browse, search, read, create, update, or trash files/folders in Google Drive, "
            "or run bidirectional sync of J.A.R.V.I.S. Smart Notes with the Drive folder 'J.A.R.V.I.S. Notes' "
            "(action='sync_notes'). Trashing files requires user confirmation."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Google Drive action to perform.",
                required=True,
                enum=[
                    "list",
                    "search",
                    "read_file",
                    "create_folder",
                    "create_file",
                    "update_file",
                    "trash_file",
                    "sync_notes",
                ],
            ),
            ToolParam("query", "string", "Search text or Drive query string for list/search."),
            ToolParam("file_id", "string", "Google Drive file ID for read_file, update_file, or trash_file."),
            ToolParam("name", "string", "File or folder name for create_folder, create_file, or update_file."),
            ToolParam("content", "string", "Text/Markdown file content for create_file or update_file."),
            ToolParam("parent_id", "string", "Optional parent folder ID."),
            ToolParam("mime_type", "string", "Optional MIME type for create_file (default text/plain)."),
            ToolParam("max_results", "integer", "Maximum files to return (default 15, max 50)."),
        ],
    )

    def __init__(self, client: GoogleWorkspaceClient, notes_sync: GoogleDriveNotesSync) -> None:
        self._client = client
        self._notes_sync = notes_sync

    def requires_confirmation(self, args: dict[str, Any], safety_mode: str = "AUTONOMOUS") -> tuple[bool, str]:
        act = str(args.get("action") or "").strip().lower()
        if act in self.SENSITIVE_ACTIONS:
            fid = str(args.get("file_id") or "").strip()
            return True, f"move Google Drive file {fid or '(unspecified)'} to Trash"
        return super().requires_confirmation(args, safety_mode)

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        act = str(args.get("action") or "").strip().lower()
        try:
            if act == "sync_notes":
                res = await self._notes_sync.sync_all()
                return ToolResult.ok(res["message"], data=res)

            if act in ("list", "search"):
                max_res = max(1, min(50, int(args.get("max_results") or 15)))
                q_raw = str(args.get("query") or "").strip()
                parent_id = str(args.get("parent_id") or "").strip()
                clauses = ["trashed=false"]
                if parent_id:
                    clauses.append(f"'{parent_id}' in parents")
                if q_raw:
                    if any(op in q_raw for op in ("=", " contains ", " in parents")):
                        clauses.append(f"({q_raw})")
                    else:
                        esc = q_raw.replace("'", "\\'")
                        clauses.append(f"(name contains '{esc}' or fullText contains '{esc}')")
                data = await self._client.request(
                    "GET",
                    f"{DRIVE_BASE}/files",
                    params={
                        "q": " and ".join(clauses),
                        "fields": "files(id,name,mimeType,modifiedTime,size)",
                        "orderBy": "modifiedTime desc",
                        "pageSize": max_res,
                    },
                )
                files = data.get("files") or []
                if not files:
                    return ToolResult.ok("No matching Google Drive files found.")
                lines = [f"Google Drive files ({len(files)}):"]
                for f in files:
                    lines.append(
                        f"- [{f.get('id')}] {f.get('name')} ({f.get('mimeType')}, modified {f.get('modifiedTime', '')})"
                    )
                return ToolResult.ok("\n".join(lines), data={"count": len(files)})

            if act == "read_file":
                fid = str(args.get("file_id") or "").strip()
                if not fid:
                    return ToolResult.fail("Missing file_id for read_file.")
                meta = await self._client.request(
                    "GET",
                    f"{DRIVE_BASE}/files/{fid}",
                    params={"fields": "id,name,mimeType"},
                )
                mime = str(meta.get("mimeType") or "")
                name = str(meta.get("name") or fid)
                if mime == GOOGLE_DOC_MIME:
                    txt = await self._client.request(
                        "GET", f"{DRIVE_BASE}/files/{fid}/export", params={"mimeType": "text/plain"}, expect_json=False
                    )
                elif mime == GOOGLE_SHEET_MIME:
                    txt = await self._client.request(
                        "GET", f"{DRIVE_BASE}/files/{fid}/export", params={"mimeType": "text/csv"}, expect_json=False
                    )
                elif mime == GOOGLE_SLIDE_MIME:
                    txt = await self._client.request(
                        "GET", f"{DRIVE_BASE}/files/{fid}/export", params={"mimeType": "text/plain"}, expect_json=False
                    )
                else:
                    txt = await self._client.request(
                        "GET", f"{DRIVE_BASE}/files/{fid}", params={"alt": "media"}, expect_json=False
                    )
                return ToolResult.ok(f"File '{name}' ({mime}):\n\n{str(txt or '')[:4000]}")

            if act == "create_folder":
                name = str(args.get("name") or "").strip()
                if not name:
                    return ToolResult.fail("Missing folder name for create_folder.")
                body: dict[str, Any] = {"name": name, "mimeType": GOOGLE_FOLDER_MIME}
                if args.get("parent_id"):
                    body["parents"] = [str(args["parent_id"]).strip()]
                created = await self._client.request(
                    "POST", f"{DRIVE_BASE}/files", params={"fields": "id,name"}, json_body=body
                )
                return ToolResult.ok(
                    f"Created Google Drive folder '{created.get('name')}' (id={created.get('id')}).",
                    data={"file_id": created.get("id")},
                )

            if act == "create_file":
                name = str(args.get("name") or "").strip()
                content = str(args.get("content") or "")
                if not name:
                    return ToolResult.fail("Missing file name for create_file.")
                mime = str(args.get("mime_type") or "").strip() or (
                    "text/markdown" if name.lower().endswith(".md") else "text/plain"
                )
                meta: dict[str, Any] = {"name": name, "mimeType": mime}
                if args.get("parent_id"):
                    meta["parents"] = [str(args["parent_id"]).strip()]
                payload, ctype = GoogleDriveNotesSync._build_multipart_payload(meta, content, mime)
                created = await self._client.request(
                    "POST",
                    f"{DRIVE_UPLOAD_BASE}/files",
                    params={"uploadType": "multipart", "fields": "id,name,mimeType"},
                    content=payload,
                    headers={"Content-Type": ctype},
                )
                return ToolResult.ok(
                    f"Created Google Drive file '{created.get('name')}' (id={created.get('id')}).",
                    data={"file_id": created.get("id")},
                )

            if act == "update_file":
                fid = str(args.get("file_id") or "").strip()
                if not fid:
                    return ToolResult.fail("Missing file_id for update_file.")
                meta: dict[str, Any] = {}
                if args.get("name"):
                    meta["name"] = str(args["name"]).strip()
                content = args.get("content")
                if content is not None:
                    mime = str(args.get("mime_type") or "text/plain").strip() or "text/plain"
                    payload, ctype = GoogleDriveNotesSync._build_multipart_payload(meta, str(content), mime)
                    updated = await self._client.request(
                        "PATCH",
                        f"{DRIVE_UPLOAD_BASE}/files/{fid}",
                        params={"uploadType": "multipart", "fields": "id,name"},
                        content=payload,
                        headers={"Content-Type": ctype},
                    )
                else:
                    updated = await self._client.request(
                        "PATCH",
                        f"{DRIVE_BASE}/files/{fid}",
                        params={"fields": "id,name"},
                        json_body=meta,
                    )
                return ToolResult.ok(
                    f"Updated Google Drive file '{updated.get('name', fid)}' (id={fid}).",
                    data={"file_id": fid},
                )

            if act == "trash_file":
                fid = str(args.get("file_id") or "").strip()
                if not fid:
                    return ToolResult.fail("Missing file_id for trash_file.")
                await self._client.request(
                    "PATCH", f"{DRIVE_BASE}/files/{fid}", json_body={"trashed": True}
                )
                return ToolResult.ok(f"Moved Google Drive file {fid} to Trash.")

            return ToolResult.fail(f"Unsupported google_drive action '{act}'.")
        except GoogleWorkspaceError as exc:
            return ToolResult.fail(str(exc))
        except Exception as exc:
            return ToolResult.fail(f"Google Drive error: {exc}")


class GoogleDocsTool(JarvisTool):
    spec = ToolSpec(
        name="google_docs",
        description=(
            "List, read, create, or append text directly to Google Docs via API (supports automatic title lookup, "
            "auto-creation on append when no matching doc exists, and optional source='clipboard')."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Google Docs action.",
                required=True,
                enum=["list", "read", "create", "append"],
            ),
            ToolParam("document_id", "string", "Google Doc ID for read or append (optional if title is given)."),
            ToolParam("title", "string", "Document title (for create, or to auto-resolve/auto-create for read/append)."),
            ToolParam("content", "string", "Text content for create or append (alias for text)."),
            ToolParam("text", "string", "Text content for create (optional) or append."),
            ToolParam(
                "source",
                "string",
                "Content source for create/append: 'text' (default) or 'clipboard' to read the Windows clipboard.",
                enum=["text", "clipboard"],
            ),
            ToolParam("query", "string", "Optional title filter for list or lookup for read."),
            ToolParam("max_results", "integer", "Max documents to return for list (default 15, max 50)."),
        ],
    )

    def __init__(
        self,
        client: GoogleWorkspaceClient,
        *,
        read_clipboard_fn: Callable[[], str] | None = None,
    ) -> None:
        self._client = client
        self._read_clipboard = read_clipboard_fn or _read_text_from_clipboard_sync

    @staticmethod
    def _extract_doc_text(doc: dict[str, Any]) -> tuple[str, int]:
        body = (doc.get("body") or {}).get("content") or []
        chunks: list[str] = []
        end_index = 1
        for el in body:
            if isinstance(el.get("endIndex"), int):
                end_index = max(end_index, int(el["endIndex"]))
            para = el.get("paragraph")
            if para:
                for pe in para.get("elements") or []:
                    tr = pe.get("textRun")
                    if tr and tr.get("content"):
                        chunks.append(str(tr["content"]))
            tbl = el.get("table")
            if tbl:
                for row in tbl.get("tableRows") or []:
                    row_cells: list[str] = []
                    for cell in row.get("tableCells") or []:
                        cell_txt: list[str] = []
                        for cel in cell.get("content") or []:
                            cp = cel.get("paragraph")
                            if cp:
                                for pe in cp.get("elements") or []:
                                    tr = pe.get("textRun")
                                    if tr and tr.get("content"):
                                        cell_txt.append(str(tr["content"]).strip())
                        row_cells.append(" ".join(t for t in cell_txt if t))
                    chunks.append(" | ".join(row_cells) + "\n")
        return "".join(chunks).strip(), end_index

    async def _resolve_content(self, args: dict[str, Any]) -> tuple[str, str | None]:
        raw_text = str(
            args.get("content") if args.get("content") is not None else (args.get("text") or "")
        )
        src = str(args.get("source") or "text").strip().lower() or "text"
        if src == "clipboard":
            clip = str(await asyncio.to_thread(self._read_clipboard) or "").strip()
            if not clip and not raw_text.strip():
                return "", "Windows clipboard is empty — copy text first or pass content/text directly."
            if clip and raw_text.strip():
                return f"{raw_text.rstrip()}\n\n{clip}", None
            return clip or raw_text, None
        return raw_text, None

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        act = str(args.get("action") or "").strip().lower()
        try:
            if act == "list":
                max_res = max(1, min(50, int(args.get("max_results") or 15)))
                q_filter = str(args.get("query") or args.get("title") or "").strip()
                clauses = [f"mimeType='{GOOGLE_DOC_MIME}'", "trashed=false"]
                if q_filter:
                    esc = q_filter.replace("\\", "\\\\").replace("'", "\\'")
                    clauses.append(f"name contains '{esc}'")
                data = await self._client.request(
                    "GET",
                    f"{DRIVE_BASE}/files",
                    params={
                        "q": " and ".join(clauses),
                        "fields": "files(id,name,modifiedTime)",
                        "orderBy": "modifiedTime desc",
                        "pageSize": max_res,
                    },
                )
                files = data.get("files") or []
                if not files:
                    return ToolResult.ok(
                        f"No Google Docs found{f' matching {q_filter!r}' if q_filter else ''}."
                    )
                lines = [f"Google Docs ({len(files)}):"]
                for f in files:
                    lines.append(f"- [{f.get('id')}] {f.get('name')} (modified {f.get('modifiedTime', '')})")
                return ToolResult.ok("\n".join(lines), data={"count": len(files), "documents": files})

            if act == "read":
                did = str(args.get("document_id") or "").strip()
                title_hint = str(args.get("title") or args.get("query") or "").strip()
                if not did or " " in did:
                    lookup = title_hint or did
                    if not lookup:
                        return ToolResult.fail("Provide document_id or title for google_docs read.")
                    found = await self._client.drive_find_first_by_name_and_mime(lookup, GOOGLE_DOC_MIME)
                    if not found:
                        return ToolResult.fail(f"No Google Doc found matching '{lookup}'.")
                    did = str(found["id"])
                doc = await self._client.request("GET", f"{DOCS_BASE}/documents/{did}")
                text, _ = self._extract_doc_text(doc)
                return ToolResult.ok(
                    f"Google Doc '{doc.get('title', did)}':\n\n{text[:4000] or '(Empty document)'}",
                    data={"document_id": did, "title": doc.get("title")},
                )

            if act == "create":
                initial_text, clip_err = await self._resolve_content(args)
                if clip_err:
                    return ToolResult.fail(clip_err)
                title = (
                    str(args.get("title") or "").strip()
                    or (_derive_snippet_title(initial_text) if initial_text.strip() else "Untitled Document")
                )
                created = await self._client.docs_create_document(title, initial_text)
                did = created["documentId"]
                return ToolResult.ok(
                    f"Created Google Doc '{created['title']}' (id={did}).",
                    data={"document_id": did, "title": created["title"], "url": created["url"]},
                )

            if act == "append":
                text, clip_err = await self._resolve_content(args)
                if clip_err:
                    return ToolResult.fail(clip_err)
                if not text:
                    return ToolResult.fail("google_docs append requires content/text (or source='clipboard').")

                did = str(args.get("document_id") or "").strip()
                title_hint = str(args.get("title") or "").strip()
                if did and " " in did:
                    title_hint = title_hint or did
                    did = ""

                if not did:
                    if title_hint:
                        found = await self._client.drive_find_first_by_name_and_mime(
                            title_hint, GOOGLE_DOC_MIME
                        )
                        if found and found.get("id"):
                            did = str(found["id"])
                    if not did:
                        auto_title = title_hint or _derive_snippet_title(text)
                        created = await self._client.docs_create_document(auto_title, text)
                        new_id = created["documentId"]
                        return ToolResult.ok(
                            f"Created Google Doc '{created['title']}' (id={new_id}) and inserted content.",
                            data={
                                "document_id": new_id,
                                "title": created["title"],
                                "url": created["url"],
                                "auto_created": True,
                            },
                        )

                doc = await self._client.request("GET", f"{DOCS_BASE}/documents/{did}")
                existing_text, end_index = self._extract_doc_text(doc)
                insert_at = max(1, end_index - 1)
                prefix = "\n" if existing_text and not text.startswith("\n") else ""
                batch_res = await self._client.request(
                    "POST",
                    f"{DOCS_BASE}/documents/{did}:batchUpdate",
                    json_body={
                        "requests": [
                            {"insertText": {"location": {"index": insert_at}, "text": prefix + text}}
                        ]
                    },
                )
                if isinstance(batch_res, dict) and batch_res.get("error"):
                    return ToolResult.fail(f"Google Docs append failed: {batch_res['error']}")
                return ToolResult.ok(
                    f"Appended text to Google Doc '{doc.get('title', did)}' (id={did}).",
                    data={"document_id": did, "title": doc.get("title")},
                )

            return ToolResult.fail(f"Unsupported google_docs action '{act}'.")
        except GoogleWorkspaceError as exc:
            return ToolResult.fail(str(exc))
        except Exception as exc:
            return ToolResult.fail(f"Google Docs error: {exc}")


class GoogleSheetsTool(JarvisTool):
    spec = ToolSpec(
        name="google_sheets",
        description="Read ranges, append rows, update ranges, or create Google Sheets spreadsheets (supports title auto-resolution and locale-agnostic ranges).",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Google Sheets action.",
                required=True,
                enum=["read", "append_row", "update_range", "create"],
            ),
            ToolParam("spreadsheet_id", "string", "Spreadsheet ID for read, append_row, or update_range (optional if title is given)."),
            ToolParam("range", "string", "Optional A1 notation range (defaults to locale-agnostic 'A1' for writes or 'A1:Z50' for read)."),
            ToolParam(
                "values_json",
                "string",
                "JSON array of values (e.g. '[\"Item\", 42]' for append_row or '[[\"A\",\"B\"],[1,2]]' for update_range).",
            ),
            ToolParam("title", "string", "Spreadsheet title (for create, or to auto-resolve spreadsheet_id for read/append_row/update_range)."),
        ],
    )

    def __init__(self, client: GoogleWorkspaceClient) -> None:
        self._client = client

    @staticmethod
    def _parse_values_rows(raw: Any, single_row: bool = False) -> list[list[Any]]:
        if isinstance(raw, list):
            parsed = raw
        else:
            s = str(raw or "").strip()
            if not s:
                return []
            try:
                parsed = json.loads(s)
            except Exception:
                parsed = [p.strip() for p in s.split(",")]
        if not isinstance(parsed, list):
            return [[parsed]]
        if not parsed:
            return []
        if single_row and not isinstance(parsed[0], list):
            return [parsed]
        if all(isinstance(r, list) for r in parsed):
            return parsed
        return [parsed]

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        act = str(args.get("action") or "").strip().lower()
        try:
            if act == "create":
                title = str(args.get("title") or "").strip() or "Untitled Spreadsheet"
                res = await self._client.request(
                    "POST",
                    f"{SHEETS_BASE}/spreadsheets",
                    json_body={"properties": {"title": title}},
                )
                sid = str(res.get("spreadsheetId") or "")
                return ToolResult.ok(
                    f"Created Google Sheet '{title}' (id={sid}).",
                    data={"spreadsheet_id": sid, "url": res.get("spreadsheetUrl")},
                )

            sid = str(args.get("spreadsheet_id") or "").strip()
            title_hint = str(args.get("title") or "").strip()
            if not sid or " " in sid:
                lookup = title_hint or sid
                if not lookup:
                    return ToolResult.fail(f"Missing spreadsheet_id (or title) for google_sheets {act}.")
                found = await self._client.drive_find_first_by_name_and_mime(lookup, GOOGLE_SHEET_MIME)
                if not found or not found.get("id"):
                    return ToolResult.fail(f"No Google Sheet found matching '{lookup}'.")
                sid = str(found["id"])

            raw_range = str(args.get("range") or "").strip()

            if act == "read":
                data = await self._client.sheets_read_range(sid, raw_range)
                rows = data.get("values") or []
                disp_rng = data.get("range") or raw_range or "A1:Z50"
                if not rows:
                    return ToolResult.ok(f"Range '{disp_rng}' is empty.", data={"spreadsheet_id": sid})
                lines = [f"Sheet range {disp_rng} ({len(rows)} rows):"]
                for r in rows[:40]:
                    lines.append(" | ".join(str(cell) for cell in r))
                return ToolResult.ok("\n".join(lines), data={"spreadsheet_id": sid, "rows": len(rows)})

            if act == "append_row":
                rows = self._parse_values_rows(args.get("values_json"), single_row=True)
                if not rows:
                    return ToolResult.fail("Missing values_json for append_row.")
                res = await self._client.sheets_append_row(sid, rows, raw_range)
                upd = (res.get("updates") or {}).get("updatedRange", raw_range or "A1")
                return ToolResult.ok(
                    f"Appended {len(rows)} row(s) to spreadsheet {sid} ({upd}).",
                    data={"spreadsheet_id": sid, "updated_range": upd},
                )

            if act == "update_range":
                rows = self._parse_values_rows(args.get("values_json"), single_row=False)
                if not rows:
                    return ToolResult.fail("Missing values_json for update_range.")
                res = await self._client.sheets_update_range(sid, rows, raw_range)
                return ToolResult.ok(
                    f"Updated {res.get('updatedCells', 0)} cell(s) in {res.get('updatedRange', raw_range or 'A1')}.",
                    data={"spreadsheet_id": sid, "updated_range": res.get("updatedRange", raw_range or "A1")},
                )

            return ToolResult.fail(f"Unsupported google_sheets action '{act}'.")
        except GoogleWorkspaceError as exc:
            return ToolResult.fail(str(exc))
        except Exception as exc:
            return ToolResult.fail(f"Google Sheets error: {exc}")


class GoogleSlidesTool(JarvisTool):
    spec = ToolSpec(
        name="google_slides",
        description="Read, create, or add slides to Google Slides presentations (supports presentation_title/title auto-resolution).",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("action", "string", "Google Slides action.", required=True, enum=["read", "create", "add_slide"]),
            ToolParam("presentation_id", "string", "Presentation ID for read or add_slide (optional if presentation_title/title is given)."),
            ToolParam("presentation_title", "string", "Optional presentation title to auto-resolve presentation_id for read or add_slide."),
            ToolParam("title", "string", "Presentation title (create / read lookup) or slide title (add_slide)."),
            ToolParam("body", "string", "Body text for the new slide (add_slide)."),
        ],
    )

    def __init__(self, client: GoogleWorkspaceClient) -> None:
        self._client = client

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        act = str(args.get("action") or "").strip().lower()
        try:
            if act == "create":
                title = str(args.get("title") or args.get("presentation_title") or "").strip() or "Untitled Presentation"
                res = await self._client.request(
                    "POST", f"{SLIDES_BASE}/presentations", json_body={"title": title}
                )
                pid = str(res.get("presentationId") or "")
                return ToolResult.ok(
                    f"Created Google Slides presentation '{title}' (id={pid}).",
                    data={"presentation_id": pid, "url": f"https://docs.google.com/presentation/d/{pid}/edit"},
                )

            pid = str(args.get("presentation_id") or "").strip()
            pres_title_hint = str(args.get("presentation_title") or "").strip()
            if not pid or " " in pid:
                lookup = pres_title_hint or (pid if " " in pid else "") or str(args.get("title") or "").strip()
                if not lookup:
                    return ToolResult.fail(
                        f"Missing presentation_id (or presentation_title/title) for google_slides {act}."
                    )
                found = await self._client.drive_find_first_by_name_and_mime(lookup, GOOGLE_SLIDE_MIME)
                if not found or not found.get("id"):
                    return ToolResult.fail(f"No Google Slides presentation found matching '{lookup}'.")
                pid = str(found["id"])

            if act == "read":
                pres = await self._client.request("GET", f"{SLIDES_BASE}/presentations/{pid}")
                slides = pres.get("slides") or []
                lines = [f"Presentation '{pres.get('title', pid)}' ({len(slides)} slides):"]
                for idx, sl in enumerate(slides[:30], start=1):
                    texts: list[str] = []
                    for el in sl.get("pageElements") or []:
                        shape = el.get("shape") or {}
                        te_list = (shape.get("text") or {}).get("textElements") or []
                        for te in te_list:
                            tr = te.get("textRun")
                            if tr and tr.get("content"):
                                s = str(tr["content"]).strip()
                                if s:
                                    texts.append(s)
                    lines.append(f"- Slide {idx}: {' | '.join(texts) or '(No text)'}")
                return ToolResult.ok("\n".join(lines)[:4000], data={"presentation_id": pid})

            if act == "add_slide":
                slide_title = str(args.get("title") or "").strip()
                slide_body = str(args.get("body") or "").strip()
                uid = uuid.uuid4().hex[:10]
                slide_obj_id = f"jarvis_slide_{uid}"
                title_obj_id = f"jarvis_title_{uid}"
                body_obj_id = f"jarvis_body_{uid}"
                requests: list[dict[str, Any]] = [
                    {
                        "createSlide": {
                            "objectId": slide_obj_id,
                            "slideLayoutReference": {"predefinedLayout": "TITLE_AND_BODY"},
                            "placeholderIdMappings": [
                                {"layoutPlaceholder": {"type": "TITLE", "index": 0}, "objectId": title_obj_id},
                                {"layoutPlaceholder": {"type": "BODY", "index": 0}, "objectId": body_obj_id},
                            ],
                        }
                    }
                ]
                if slide_title:
                    requests.append(
                        {"insertText": {"objectId": title_obj_id, "insertionIndex": 0, "text": slide_title}}
                    )
                if slide_body:
                    requests.append(
                        {"insertText": {"objectId": body_obj_id, "insertionIndex": 0, "text": slide_body}}
                    )
                await self._client.request(
                    "POST",
                    f"{SLIDES_BASE}/presentations/{pid}:batchUpdate",
                    json_body={"requests": requests},
                )
                return ToolResult.ok(
                    f"Added slide '{slide_title or 'Untitled Slide'}' to presentation {pid}.",
                    data={"presentation_id": pid, "slide_id": slide_obj_id},
                )

            return ToolResult.fail(f"Unsupported google_slides action '{act}'.")
        except GoogleWorkspaceError as exc:
            return ToolResult.fail(str(exc))
        except Exception as exc:
            return ToolResult.fail(f"Google Slides error: {exc}")


class GoogleTasksTool(JarvisTool):
    SENSITIVE_ACTIONS: frozenset[str] = frozenset({"delete_task"})

    spec = ToolSpec(
        name="google_tasks",
        description=(
            "List task lists, list tasks, create, complete, or delete Google Tasks "
            "(supports title auto-resolution for complete_task/delete_task). Deleting a task requires user confirmation."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Google Tasks action.",
                required=True,
                enum=["list_lists", "list_tasks", "create_task", "complete_task", "delete_task"],
            ),
            ToolParam("tasklist_id", "string", "Task list ID (default '@default')."),
            ToolParam("task_id", "string", "Task ID for complete_task or delete_task (optional if title is given)."),
            ToolParam("title", "string", "Task title (for create_task, or to auto-resolve task_id for complete_task/delete_task)."),
            ToolParam("notes", "string", "Optional task notes for create_task."),
            ToolParam("due", "string", "Optional due date (YYYY-MM-DD or RFC 3339)."),
            ToolParam("show_completed", "boolean", "Include completed tasks in list_tasks (default false)."),
        ],
    )

    def __init__(self, client: GoogleWorkspaceClient) -> None:
        self._client = client

    def requires_confirmation(self, args: dict[str, Any], safety_mode: str = "AUTONOMOUS") -> tuple[bool, str]:
        act = str(args.get("action") or "").strip().lower()
        if act in self.SENSITIVE_ACTIONS:
            tid = str(args.get("task_id") or "").strip()
            title = str(args.get("title") or "").strip()
            target = tid or (f"'{title}'" if title else "(unspecified)")
            return True, f"delete Google Task {target}"
        return super().requires_confirmation(args, safety_mode)

    async def _resolve_task_id(self, tl_id: str, args: dict[str, Any], act: str) -> tuple[str, str | None]:
        tid = str(args.get("task_id") or "").strip()
        if tid:
            return tid, None
        title_hint = str(args.get("title") or "").strip()
        if not title_hint:
            return "", f"Missing task_id (or title) for {act}."
        data = await self._client.request(
            "GET",
            f"{TASKS_BASE}/lists/{tl_id}/tasks",
            params={
                "showCompleted": "true" if act == "delete_task" else "false",
                "showHidden": "false",
                "maxResults": 50,
            },
        )
        items = [t for t in (data.get("items") or []) if isinstance(t, dict) and t.get("id")]
        low = title_hint.lower()
        for t in items:
            if str(t.get("title") or "").strip().lower() == low:
                return str(t["id"]), None
        for t in items:
            if low in str(t.get("title") or "").strip().lower():
                return str(t["id"]), None
        return "", f"No Google Task found matching title '{title_hint}'."

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        act = str(args.get("action") or "").strip().lower()
        tl_id = urllib.parse.quote(str(args.get("tasklist_id") or "@default").strip() or "@default", safe="@")
        try:
            if act == "list_lists":
                data = await self._client.request("GET", f"{TASKS_BASE}/users/@me/lists")
                items = data.get("items") or []
                if not items:
                    return ToolResult.ok("No Google Task lists found.")
                lines = [f"Google Task lists ({len(items)}):"]
                for tl in items:
                    lines.append(f"- [{tl.get('id')}] {tl.get('title')}")
                return ToolResult.ok("\n".join(lines))

            if act == "list_tasks":
                show_done = bool(args.get("show_completed", False))
                data = await self._client.request(
                    "GET",
                    f"{TASKS_BASE}/lists/{tl_id}/tasks",
                    params={
                        "showCompleted": "true" if show_done else "false",
                        "showHidden": "false",
                        "maxResults": 30,
                    },
                )
                items = data.get("items") or []
                if not items:
                    return ToolResult.ok("No tasks found in this Google Task list.")
                lines = [f"Google Tasks ({len(items)}):"]
                for t in items:
                    mark = "[x]" if t.get("status") == "completed" else "[ ]"
                    due = f" (due {t['due'][:10]})" if t.get("due") else ""
                    lines.append(f"- {mark} [{t.get('id')}] {t.get('title', '(Untitled)')}{due}")
                return ToolResult.ok("\n".join(lines))

            if act == "create_task":
                title = str(args.get("title") or "").strip()
                if not title:
                    return ToolResult.fail("Missing task title for create_task.")
                body: dict[str, Any] = {"title": title}
                if args.get("notes"):
                    body["notes"] = str(args["notes"])
                due_raw = str(args.get("due") or "").strip()
                if due_raw:
                    body["due"] = f"{due_raw}T00:00:00.000Z" if _DATE_ONLY_RE.match(due_raw) else _ensure_rfc3339(due_raw)
                created = await self._client.request(
                    "POST", f"{TASKS_BASE}/lists/{tl_id}/tasks", json_body=body
                )
                return ToolResult.ok(
                    f"Created Google Task '{created.get('title', title)}' (id={created.get('id')}).",
                    data={"task_id": created.get("id")},
                )

            if act == "complete_task":
                tid, err = await self._resolve_task_id(tl_id, args, act)
                if err or not tid:
                    return ToolResult.fail(err or "Missing task_id for complete_task.")
                updated = await self._client.request(
                    "PATCH",
                    f"{TASKS_BASE}/lists/{tl_id}/tasks/{urllib.parse.quote(tid, safe='')}",
                    json_body={"status": "completed"},
                )
                return ToolResult.ok(
                    f"Completed Google Task '{updated.get('title', tid)}' (id={tid}).",
                    data={"task_id": tid},
                )

            if act == "delete_task":
                tid, err = await self._resolve_task_id(tl_id, args, act)
                if err or not tid:
                    return ToolResult.fail(err or "Missing task_id for delete_task.")
                await self._client.request(
                    "DELETE",
                    f"{TASKS_BASE}/lists/{tl_id}/tasks/{urllib.parse.quote(tid, safe='')}",
                )
                return ToolResult.ok(f"Deleted Google Task {tid}.", data={"task_id": tid})

            return ToolResult.fail(f"Unsupported google_tasks action '{act}'.")
        except GoogleWorkspaceError as exc:
            return ToolResult.fail(str(exc))
        except Exception as exc:
            return ToolResult.fail(f"Google Tasks error: {exc}")


class GoogleContactsTool(JarvisTool):
    spec = ToolSpec(
        name="google_contacts",
        description="Search or list Google Contacts (read-only) to look up email addresses and phone numbers.",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("action", "string", "Contacts action.", required=True, enum=["search", "list"]),
            ToolParam("query", "string", "Name, email, or phone query for search."),
            ToolParam("max_results", "integer", "Maximum contacts to return (default 15, max 50)."),
        ],
    )

    def __init__(self, client: GoogleWorkspaceClient) -> None:
        self._client = client

    @staticmethod
    def _format_person(person: dict[str, Any]) -> str:
        names = person.get("names") or []
        emails = [str(e.get("value") or "") for e in (person.get("emailAddresses") or []) if e.get("value")]
        phones = [str(p.get("value") or "") for p in (person.get("phoneNumbers") or []) if p.get("value")]
        name = str(names[0].get("displayName") or "Unnamed Contact") if names else "Unnamed Contact"
        parts = [name]
        if emails:
            parts.append(f"email: {', '.join(emails[:2])}")
        if phones:
            parts.append(f"phone: {', '.join(phones[:2])}")
        return "- " + " | ".join(parts)

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        act = str(args.get("action") or "").strip().lower()
        max_res = max(1, min(50, int(args.get("max_results") or 15)))
        fields = "names,emailAddresses,phoneNumbers,organizations"
        try:
            if act == "search":
                q = str(args.get("query") or "").strip()
                if not q:
                    return ToolResult.fail("Missing search query for google_contacts search.")
                data = await self._client.request(
                    "GET",
                    f"{PEOPLE_BASE}/people:searchContacts",
                    params={"query": q, "readMask": fields, "pageSize": max_res},
                )
                results = [r.get("person") for r in (data.get("results") or []) if isinstance(r.get("person"), dict)]
                if not results:
                    # Fallback filter over connections when People search cache is cold
                    conns = await self._client.request(
                        "GET",
                        f"{PEOPLE_BASE}/people/me/connections",
                        params={"personFields": fields, "pageSize": 100},
                    )
                    ql = q.lower()
                    for p in conns.get("connections") or []:
                        line = self._format_person(p)
                        if ql in line.lower():
                            results.append(p)
                            if len(results) >= max_res:
                                break
                if not results:
                    return ToolResult.ok(f"No Google Contacts matched '{q}'.")
                lines = [f"Google Contacts matching '{q}' ({len(results)}):"] + [
                    self._format_person(p) for p in results[:max_res]
                ]
                return ToolResult.ok("\n".join(lines))

            if act == "list":
                data = await self._client.request(
                    "GET",
                    f"{PEOPLE_BASE}/people/me/connections",
                    params={"personFields": fields, "pageSize": max_res},
                )
                conns = data.get("connections") or []
                if not conns:
                    return ToolResult.ok("No Google Contacts found.")
                lines = [f"Google Contacts ({len(conns)}):"] + [
                    self._format_person(p) for p in conns[:max_res]
                ]
                return ToolResult.ok("\n".join(lines))

            return ToolResult.fail(f"Unsupported google_contacts action '{act}'.")
        except GoogleWorkspaceError as exc:
            return ToolResult.fail(str(exc))
        except Exception as exc:
            return ToolResult.fail(f"Google Contacts error: {exc}")


class GoogleKeepTool(JarvisTool):
    SENSITIVE_ACTIONS: frozenset[str] = frozenset({"delete"})

    spec = ToolSpec(
        name="google_keep",
        description=(
            "Bridge J.A.R.V.I.S. notes to Google Keep: use action='export_note' on personal Gmail accounts "
            "to format & copy a J.A.R.V.I.S. note to clipboard and open keep.google.com for 1-second paste. "
            "Actions list/get/create/delete call the official Google Keep REST API when Enterprise Keep is enabled."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Google Keep action.",
                required=True,
                enum=["export_note", "list", "get", "create", "delete"],
            ),
            ToolParam("note_id", "string", "J.A.R.V.I.S. note ID (export_note) or Google Keep note ID (get/delete)."),
            ToolParam("title", "string", "Note title (lookup for export_note, or title for create)."),
            ToolParam("content", "string", "Note body text (create, or fallback body for export_note)."),
            ToolParam("max_results", "integer", "Max notes to list (Enterprise Keep API, default 20)."),
        ],
    )

    def __init__(
        self,
        client: GoogleWorkspaceClient,
        *,
        copy_clipboard_fn: Callable[[str], bool] | None = None,
        open_url_fn: Callable[[str], bool] | None = None,
    ) -> None:
        self._client = client
        self._copy_clipboard = copy_clipboard_fn or _copy_text_to_clipboard_sync
        self._open_url = open_url_fn or _open_url_in_browser

    def requires_confirmation(self, args: dict[str, Any], safety_mode: str = "AUTONOMOUS") -> tuple[bool, str]:
        act = str(args.get("action") or "").strip().lower()
        if act in self.SENSITIVE_ACTIONS:
            nid = str(args.get("note_id") or "").strip()
            return True, f"delete Google Keep note {nid or '(unspecified)'}"
        return super().requires_confirmation(args, safety_mode)

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        act = str(args.get("action") or "").strip().lower()
        if act == "export_note":
            note_obj: dict[str, Any] | None = None
            nid = str(args.get("note_id") or "").strip()
            title_arg = str(args.get("title") or "").strip()
            content_arg = str(args.get("content") or "").strip()

            if ctx.db is not None:
                if nid:
                    note_obj = ctx.db.get_note(nid)
                elif title_arg:
                    note_obj = ctx.db.find_note_by_title(title_arg)
            if note_obj is None and ctx.notes_manager is not None and not (title_arg or content_arg):
                note_obj = ctx.notes_manager.get_active_note()

            if note_obj is not None:
                title = str(note_obj.get("title") or "J.A.R.V.I.S. Note")
                body = str(note_obj.get("content_md") or "").strip()
                formatted = f"{title}\n\n{body}".strip()
            else:
                title = title_arg or "J.A.R.V.I.S. Note"
                formatted = f"{title}\n\n{content_arg}".strip() if content_arg else title

            copied = await asyncio.to_thread(self._copy_clipboard, formatted)
            opened = await asyncio.to_thread(self._open_url, KEEP_WEB_URL)
            clip_msg = "copied it to your clipboard" if copied else "prepared the formatted text"
            open_msg = "opened Google Keep (https://keep.google.com/)" if opened else "open https://keep.google.com/"
            return ToolResult.ok(
                f"Prepared '{title}' for Google Keep — {clip_msg} and {open_msg}. Press Ctrl+V to paste!",
                data={"title": title, "formatted_text": formatted, "copied": copied, "opened": opened, "url": KEEP_WEB_URL},
            )

        s = ctx.settings_store.current
        if not bool(getattr(s, "google_workspace_enterprise_keep", False)):
            return ToolResult.fail(
                "Google restricts the official Google Keep REST API (keep.googleapis.com) to paid Google Workspace Enterprise domains, "
                "so personal Gmail accounts cannot call it directly. Instead: "
                "(1) J.A.R.V.I.S. automatically syncs your Smart Notes bidirectionally with Google Drive folder 'J.A.R.V.I.S. Notes' "
                "(run google_drive(action='sync_notes') anytime), or "
                "(2) use google_keep(action='export_note') to copy any note and open keep.google.com for 1-second paste. "
                "If you use a Workspace Enterprise account, enable Enterprise Keep API in Settings -> Ecosystem."
            )

        try:
            if act == "list":
                max_res = max(1, min(50, int(args.get("max_results") or 20)))
                data = await self._client.request(
                    "GET", f"{KEEP_BASE}/notes", params={"pageSize": max_res}
                )
                notes = data.get("notes") or []
                if not notes:
                    return ToolResult.ok("No Google Keep notes found.")
                lines = [f"Google Keep notes ({len(notes)}):"]
                for n in notes:
                    name = str(n.get("name") or "")
                    title = str(n.get("title") or "(Untitled)")
                    txt = (((n.get("body") or {}).get("text") or {}).get("text") or "").strip()[:120]
                    lines.append(f"- [{name}] {title}: {txt}")
                return ToolResult.ok("\n".join(lines))

            if act == "get":
                nid = str(args.get("note_id") or "").strip()
                if not nid:
                    return ToolResult.fail("Missing note_id for google_keep get.")
                res_name = nid if nid.startswith("notes/") else f"notes/{nid}"
                n = await self._client.request("GET", f"{KEEP_BASE}/{res_name}")
                txt = (((n.get("body") or {}).get("text") or {}).get("text") or "").strip()
                return ToolResult.ok(f"Keep Note '{n.get('title', res_name)}':\n\n{txt}")

            if act == "create":
                title = str(args.get("title") or "").strip()
                content = str(args.get("content") or "").strip()
                if not title and not content:
                    return ToolResult.fail("Provide title or content for google_keep create.")
                created = await self._client.request(
                    "POST",
                    f"{KEEP_BASE}/notes",
                    json_body={"title": title, "body": {"text": {"text": content}}},
                )
                return ToolResult.ok(
                    f"Created Google Keep note '{created.get('title', title)}' ({created.get('name')}).",
                    data={"note_name": created.get("name")},
                )

            if act == "delete":
                nid = str(args.get("note_id") or "").strip()
                if not nid:
                    return ToolResult.fail("Missing note_id for google_keep delete.")
                res_name = nid if nid.startswith("notes/") else f"notes/{nid}"
                await self._client.request("DELETE", f"{KEEP_BASE}/{res_name}")
                return ToolResult.ok(f"Deleted Google Keep note {res_name}.")

            return ToolResult.fail(f"Unsupported google_keep action '{act}'.")
        except GoogleWorkspaceError as exc:
            return ToolResult.fail(str(exc))
        except Exception as exc:
            return ToolResult.fail(f"Google Keep error: {exc}")


def google_workspace_tools(
    client: GoogleWorkspaceClient,
    drive_notes_sync: GoogleDriveNotesSync,
    *,
    copy_clipboard_fn: Callable[[str], bool] | None = None,
    read_clipboard_fn: Callable[[], str] | None = None,
    open_url_fn: Callable[[str], bool] | None = None,
) -> list[JarvisTool]:
    """Returns all 9 Google Workspace tools ready to register in ToolRegistry."""
    return [
        GoogleGmailTool(client),
        GoogleCalendarTool(client),
        GoogleDriveTool(client, drive_notes_sync),
        GoogleDocsTool(client, read_clipboard_fn=read_clipboard_fn),
        GoogleSheetsTool(client),
        GoogleSlidesTool(client),
        GoogleTasksTool(client),
        GoogleContactsTool(client),
        GoogleKeepTool(client, copy_clipboard_fn=copy_clipboard_fn, open_url_fn=open_url_fn),
    ]
