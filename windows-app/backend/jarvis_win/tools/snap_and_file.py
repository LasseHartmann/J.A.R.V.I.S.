"""
J.A.R.V.I.S. Windows v6.10.0 — One-Shot "Snap & File" (`snap_and_file`):
  - Captures desktop screen, webcam, both, or clipboard in one shot
  - Single-pass structured Gemini Vision JSON extraction with exact local date/timezone resolution
  - Directly files extracted items into Google Calendar, Google Sheets (with automatic sheet
    creation and semantic EN/DE header-column alignment), Google Tasks, Google Docs, or CRDT
    J.A.R.V.I.S. Notes (with graceful local-Note fallback whenever Google Workspace is disconnected).
"""

from __future__ import annotations

import asyncio
import datetime
import json
import logging
import time
import urllib.parse
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .google_workspace import (
    CALENDAR_BASE,
    DOCS_BASE,
    GOOGLE_DOC_MIME,
    GOOGLE_SHEET_MIME,
    SHEETS_BASE,
    TASKS_BASE,
    GoogleWorkspaceClient,
    GoogleWorkspaceError,
    _DATE_ONLY_RE,
    _build_calendar_event_times,
    _derive_snippet_title,
    _ensure_rfc3339,
)
from .notes import NotesManager
from .phone_relay import get_windows_clipboard_sync
from .windows_camera import capture_camera_jpegs_sync
from .windows_vision import capture_monitors_jpeg_sync

log = logging.getLogger("jarvis.snap_and_file")

DEFAULT_EXPENSE_HEADERS: list[str] = ["Date", "Merchant", "Category", "Amount", "Currency", "Notes"]
MAX_EVENTS_PER_SHOT = 8
MAX_SHEET_ROWS_PER_SHOT = 25
MAX_TASKS_PER_SHOT = 12

_CAMERA_CUES = (
    "camera", "webcam", "kamera", "holding", "in my hand", "on my desk", "desk",
    "whiteboard", "tafel", "printed", "paper", "physical", "in front of me", "vor mir",
)
_SCREEN_CUES = (
    "on screen", "on my screen", "this screen", "this webpage", "this page", "this website",
    "this email", "this mail", "this chat", "screenshot", "monitor",
    "auf dem bildschirm", "diese seite", "diese webseite", "diese mail",
)

EXTRACTION_SYSTEM_PROMPT = (
    "You are J.A.R.V.I.S. One-Shot Snap & File extraction engine. "
    "Inspect the provided visual/text input (if both Screen and Camera are provided, pick whichever shows "
    "the actual receipt/flyer/timetable/list and ignore blank surfaces or Jarvis UI). "
    "Return ONLY valid raw JSON matching the requested schema with exact ISO dates/times and zero commentary."
)


@dataclass
class SnapCapturePlan:
    capture_screen: bool
    capture_camera: bool
    use_clipboard: bool


@dataclass
class SnapCalendarEvent:
    summary: str
    start_iso: str
    end_iso: str = ""
    location: str = ""
    description: str = ""


@dataclass
class SnapSheetRow:
    date: str = ""
    merchant: str = ""
    category: str = ""
    amount: str = ""
    currency: str = ""
    notes: str = ""
    custom_row: list[str] = field(default_factory=list)


@dataclass
class SnapTaskItem:
    title: str
    notes: str = ""
    due_iso: str = ""


@dataclass
class SnapExtractionResult:
    detected_type: str
    destination: str
    summary_title: str
    events: list[SnapCalendarEvent] = field(default_factory=list)
    sheet_rows: list[SnapSheetRow] = field(default_factory=list)
    sheet_headers: list[str] = field(default_factory=list)
    tasks: list[SnapTaskItem] = field(default_factory=list)
    document_title: str = ""
    document_markdown: str = ""


def resolve_capture_plan(source: str, instruction: str = "") -> SnapCapturePlan:
    s = str(source or "auto").strip().lower()
    if s == "clipboard":
        return SnapCapturePlan(capture_screen=False, capture_camera=False, use_clipboard=True)
    if s == "screen":
        return SnapCapturePlan(capture_screen=True, capture_camera=False, use_clipboard=False)
    if s == "camera":
        return SnapCapturePlan(capture_screen=False, capture_camera=True, use_clipboard=False)
    if s == "both":
        return SnapCapturePlan(capture_screen=True, capture_camera=True, use_clipboard=False)

    lower = str(instruction or "").strip().lower()
    wants_cam = any(c in lower for c in _CAMERA_CUES)
    wants_scr = any(c in lower for c in _SCREEN_CUES)
    if wants_cam and not wants_scr:
        return SnapCapturePlan(capture_screen=False, capture_camera=True, use_clipboard=False)
    if wants_cam and wants_scr:
        return SnapCapturePlan(capture_screen=True, capture_camera=True, use_clipboard=False)
    # On Windows desktop, auto defaults cleanly to active screen capture
    return SnapCapturePlan(capture_screen=True, capture_camera=False, use_clipboard=False)


def _strip_json_fences(raw: str) -> str:
    s = str(raw or "").strip()
    if s.startswith("```"):
        for prefix in ("```json", "```JSON", "```"):
            if s.startswith(prefix):
                s = s[len(prefix):].strip()
                break
        if s.endswith("```"):
            s = s[:-3].strip()
    start = s.find("{")
    end = s.rfind("}")
    if start >= 0 and end > start:
        return s[start : end + 1]
    return s


def parse_extraction_json(raw: str) -> SnapExtractionResult | None:
    cleaned = _strip_json_fences(raw)
    if not cleaned:
        return None
    try:
        root = json.loads(cleaned)
    except Exception:
        return None
    if not isinstance(root, dict):
        return None

    detected_type = str(root.get("detected_type") or "").strip().lower()
    destination = str(root.get("destination") or "").strip().lower()
    summary_title = str(root.get("summary_title") or "").strip()

    events: list[SnapCalendarEvent] = []
    for ev in root.get("events") or []:
        if not isinstance(ev, dict):
            continue
        summary = str(ev.get("summary") or ev.get("title") or "").strip()
        start_iso = str(ev.get("start_iso") or ev.get("start") or "").strip()
        if not summary or not start_iso:
            continue
        events.append(
            SnapCalendarEvent(
                summary=summary,
                start_iso=start_iso,
                end_iso=str(ev.get("end_iso") or ev.get("end") or "").strip(),
                location=str(ev.get("location") or "").strip(),
                description=str(ev.get("description") or "").strip(),
            )
        )

    headers = [str(h).strip() for h in (root.get("sheet_headers") or []) if str(h or "").strip()]

    sheet_rows: list[SnapSheetRow] = []
    for item in root.get("sheet_rows") or []:
        if isinstance(item, dict):
            custom = [str(v).strip() for v in (item.get("custom_row") or [])]
            row = SnapSheetRow(
                date=str(item.get("date") or "").strip(),
                merchant=str(item.get("merchant") or item.get("store") or item.get("item") or "").strip(),
                category=str(item.get("category") or "").strip(),
                amount=str(item.get("amount") or item.get("total") or "").strip(),
                currency=str(item.get("currency") or "").strip(),
                notes=str(item.get("notes") or "").strip(),
                custom_row=custom,
            )
            if row.merchant or row.amount or any(row.custom_row):
                sheet_rows.append(row)
        elif isinstance(item, list):
            vals = [str(v).strip() for v in item]
            if any(vals):
                sheet_rows.append(SnapSheetRow(custom_row=vals))

    tasks: list[SnapTaskItem] = []
    for item in root.get("tasks") or []:
        if isinstance(item, dict):
            title = str(item.get("title") or item.get("task") or "").strip()
            if not title:
                continue
            tasks.append(
                SnapTaskItem(
                    title=title,
                    notes=str(item.get("notes") or "").strip(),
                    due_iso=str(item.get("due_iso") or item.get("due") or "").strip(),
                )
            )
        elif isinstance(item, str) and item.strip():
            tasks.append(SnapTaskItem(title=item.strip()))

    doc_obj = root.get("document") if isinstance(root.get("document"), dict) else {}
    doc_title = str(doc_obj.get("title") or "").strip()
    doc_md = str(doc_obj.get("markdown") or doc_obj.get("content") or root.get("markdown") or "").strip()

    if not events and not sheet_rows and not tasks and not doc_md:
        return None

    return SnapExtractionResult(
        detected_type=detected_type,
        destination=destination,
        summary_title=summary_title,
        events=events,
        sheet_rows=sheet_rows,
        sheet_headers=headers,
        tasks=tasks,
        document_title=doc_title,
        document_markdown=doc_md,
    )


def resolve_destination(requested_destination: str, extracted: SnapExtractionResult) -> str:
    req = str(requested_destination or "").strip().lower()
    valid = {"calendar", "sheets", "tasks", "docs", "note"}
    if req in valid:
        return req
    if extracted.destination in valid:
        return extracted.destination
    mapping = {
        "calendar_event": "calendar",
        "event": "calendar",
        "timetable": "calendar",
        "schedule": "calendar",
        "receipt_expense": "sheets",
        "receipt": "sheets",
        "expense": "sheets",
        "invoice": "sheets",
        "table": "sheets",
        "tasks_list": "tasks",
        "tasks": "tasks",
        "checklist": "tasks",
        "todo": "tasks",
        "document": "docs",
        "doc": "docs",
    }
    if extracted.detected_type in mapping:
        return mapping[extracted.detected_type]
    if extracted.events:
        return "calendar"
    if extracted.sheet_rows:
        return "sheets"
    if extracted.tasks:
        return "tasks"
    return "note"


def align_row_to_existing_headers(existing_headers: list[str], row: SnapSheetRow) -> list[str]:
    has_named = any((row.date, row.merchant, row.category, row.amount, row.currency, row.notes))
    if not has_named:
        return list(row.custom_row)
    if not existing_headers:
        return list(row.custom_row) if row.custom_row else [
            row.date, row.merchant, row.category, row.amount, row.currency, row.notes
        ]

    matched_any = False
    mapped: list[str] = []
    for raw_h in existing_headers:
        h = str(raw_h or "").strip().lower()
        if any(k in h for k in ("date", "datum", "tag")):
            matched_any = True
            mapped.append(row.date)
        elif any(k in h for k in ("merchant", "store", "vendor", "shop", "laden", "geschäft", "geschaeft", "item", "artikel", "description", "beschreibung", "name")):
            matched_any = True
            mapped.append(row.merchant)
        elif any(k in h for k in ("category", "kategorie", "type", "typ")):
            matched_any = True
            mapped.append(row.category)
        elif any(k in h for k in ("amount", "total", "price", "cost", "betrag", "summe", "preis", "kosten")):
            matched_any = True
            mapped.append(row.amount)
        elif any(k in h for k in ("currency", "währung", "waehrung")):
            matched_any = True
            mapped.append(row.currency)
        elif any(k in h for k in ("note", "notiz", "detail", "comment", "kommentar")):
            matched_any = True
            mapped.append(row.notes)
        else:
            mapped.append("")

    if matched_any:
        return mapped
    return list(row.custom_row) if row.custom_row else [
        row.date, row.merchant, row.category, row.amount, row.currency, row.notes
    ]


def build_extraction_prompt(
    now: datetime.datetime,
    requested_destination: str,
    target_name: str,
    instruction: str,
    captured_sources: list[str],
    clipboard_text: str = "",
) -> str:
    date_str = now.strftime("%Y-%m-%d")
    day_name = now.strftime("%A")
    tz_label = str(now.tzinfo or "local")
    lines = [
        f"Current local date: {day_name}, {date_str} (timezone: {tz_label}).",
        f"Captured sources: {', '.join(captured_sources)}.",
        f"Requested destination: {requested_destination} (if 'auto', choose best of: calendar, sheets, tasks, docs, note).",
    ]
    if target_name:
        lines.append(f"Target name/sheet/doc: {target_name}")
    if instruction:
        lines.append(f"User focus instruction: {instruction}")
    if clipboard_text:
        lines.extend(["", "CLIPBOARD TEXT:", clipboard_text[:6000]])
    lines.extend(
        [
            "",
            "Extract ALL relevant structured data and return ONLY a single JSON object with this exact shape:",
            json.dumps(
                {
                    "detected_type": "calendar_event|receipt_expense|tasks_list|document|note",
                    "destination": "calendar|sheets|tasks|docs|note",
                    "summary_title": "Concise title",
                    "events": [
                        {
                            "summary": "...",
                            "start_iso": "YYYY-MM-DD or YYYY-MM-DDTHH:MM:SS",
                            "end_iso": "optional",
                            "location": "optional",
                            "description": "optional",
                        }
                    ],
                    "sheet_headers": DEFAULT_EXPENSE_HEADERS,
                    "sheet_rows": [
                        {
                            "date": "YYYY-MM-DD",
                            "merchant": "...",
                            "category": "...",
                            "amount": "12.50",
                            "currency": "EUR",
                            "notes": "...",
                            "custom_row": ["..."],
                        }
                    ],
                    "tasks": [{"title": "...", "notes": "optional", "due_iso": "optional YYYY-MM-DD"}],
                    "document": {"title": "Concise title", "markdown": "Clean structured Markdown content"},
                },
                indent=2,
            ),
            "Rules:",
            f"- Resolve relative dates ('tomorrow', 'Friday', 'next Monday') against {day_name}, {date_str}.",
            f"- For receipts/invoices, extract one summary row with exact total amount (decimal dot) unless itemized rows were requested; default date to {date_str} if unreadable.",
            "- For timetables/schedules/flyers with multiple sessions, include each event in 'events'.",
            "- For bullet points/action items/homework, include each item in 'tasks'.",
            "- Always populate the array/object matching the chosen destination.",
        ]
    )
    return "\n".join(lines)


def _synthesize_fallback_markdown(extracted: SnapExtractionResult) -> str:
    lines: list[str] = []
    for ev in extracted.events:
        loc = f" · {ev.location}" if ev.location else ""
        lines.append(f"- **{ev.summary}** ({ev.start_iso}{loc})")
    for row in extracted.sheet_rows:
        parts = [p for p in (row.date, row.merchant, row.category, row.amount, row.currency, row.notes) if p]
        if not parts:
            parts = [p for p in row.custom_row if p]
        if parts:
            lines.append("- " + " | ".join(parts))
    for t in extracted.tasks:
        lines.append(f"- [ ] {t.title}")
    return "\n".join(lines).strip()


class SnapAndFileTool(JarvisTool):
    spec = ToolSpec(
        name="snap_and_file",
        description=(
            "One-shot capture from screen, webcam, or clipboard -> structured Vision extraction -> "
            "directly file into Google Calendar, Sheets, Tasks, Docs, or J.A.R.V.I.S. Notes."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "destination",
                "string",
                "Target destination: 'auto' (classify receipt->sheets, flyer/event->calendar, checklist->tasks, notes->note), 'calendar', 'sheets', 'tasks', 'docs', or 'note'.",
                enum=["auto", "calendar", "sheets", "tasks", "docs", "note"],
            ),
            ToolParam(
                "source",
                "string",
                "Capture source: 'auto' (screen on PC, or webcam on camera cues), 'screen', 'camera', 'both', or 'clipboard'.",
                enum=["auto", "screen", "camera", "both", "clipboard"],
            ),
            ToolParam(
                "target_name",
                "string",
                "Optional target Google Sheet title (e.g. 'Expenses'), Google Doc title, Calendar ID, or Note title. Auto-creates Sheet/Doc if missing.",
            ),
            ToolParam(
                "instruction",
                "string",
                "Optional user focus instruction (e.g. 'log only the total in EUR', 'add Friday event only').",
            ),
            ToolParam(
                "camera",
                "string",
                "Optional camera index ('0', '1', ...) or name substring when capturing from webcam.",
            ),
        ],
    )

    def __init__(
        self,
        google_client: GoogleWorkspaceClient | None = None,
        notes_manager: NotesManager | None = None,
        *,
        screen_capture_fn: Callable[[], list[tuple[str, bytes]]] | None = None,
        camera_capture_fn: Callable[[str], list[tuple[str, bytes]]] | None = None,
        clipboard_fn: Callable[[], str] | None = None,
        vision_extract_fn: Callable[[list[tuple[str, bytes]], str, str], Awaitable[str]] | None = None,
        today_fn: Callable[[], datetime.datetime] | None = None,
    ) -> None:
        self._google = google_client
        self._notes = notes_manager
        self._screen_capture = screen_capture_fn
        self._camera_capture = camera_capture_fn
        self._clipboard = clipboard_fn or get_windows_clipboard_sync
        self._vision_extract = vision_extract_fn
        self._today = today_fn or (lambda: datetime.datetime.now().astimezone())

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        requested_dest = str(args.get("destination") or "auto").strip().lower() or "auto"
        requested_source = str(args.get("source") or "auto").strip().lower() or "auto"
        target_name = str(args.get("target_name") or "").strip()
        instruction = str(args.get("instruction") or "").strip()
        camera_sel = str(args.get("camera") or "0").strip() or "0"

        plan = resolve_capture_plan(requested_source, instruction)
        t0 = time.monotonic()
        images: list[tuple[str, bytes]] = []
        captured_sources: list[str] = []
        clipboard_text = ""

        if plan.use_clipboard:
            clipboard_text = (await asyncio.to_thread(self._clipboard) or "").strip()
            if not clipboard_text:
                return ToolResult.fail("Clipboard is empty. Copy text first or use source='screen'/'camera'.")
            captured_sources.append("clipboard")
        else:
            if plan.capture_screen:
                try:
                    scr_caps = (
                        await asyncio.to_thread(self._screen_capture)
                        if self._screen_capture is not None
                        else await asyncio.to_thread(capture_monitors_jpeg_sync, "active", 1440)
                    )
                    for lbl, b in scr_caps or []:
                        if b:
                            images.append((lbl or "Desktop Screen", b))
                    if scr_caps:
                        captured_sources.append("screen")
                except Exception as exc:
                    log.debug("Snap & File screen capture failed: %s", exc)
            if plan.capture_camera:
                try:
                    cam_caps = (
                        await asyncio.to_thread(self._camera_capture, camera_sel)
                        if self._camera_capture is not None
                        else await asyncio.to_thread(capture_camera_jpegs_sync, camera_sel, 1280)
                    )
                    for lbl, b in cam_caps or []:
                        if b:
                            images.append((lbl or "PC Camera", b))
                    if cam_caps:
                        captured_sources.append("camera")
                except Exception as exc:
                    log.debug("Snap & File camera capture failed: %s", exc)

            if not images:
                return ToolResult.fail("Snap & File could not capture any screen or camera image.")

        capture_ms = int((time.monotonic() - t0) * 1000)
        now = self._today()
        prompt = build_extraction_prompt(
            now=now,
            requested_destination=requested_dest,
            target_name=target_name,
            instruction=instruction,
            captured_sources=captured_sources,
            clipboard_text=clipboard_text,
        )

        try:
            if self._vision_extract is not None:
                raw_json = await self._vision_extract(images, prompt, EXTRACTION_SYSTEM_PROMPT)
            else:
                gemini = ctx.gemini_factory()
                if gemini is None:
                    return ToolResult.fail("Gemini API key is required for Snap & File visual extraction.")
                raw_json = await gemini.analyze_images(
                    images,
                    prompt,
                    system_instruction=EXTRACTION_SYSTEM_PROMPT,
                    max_output_tokens=2048,
                    response_mime_type="application/json",
                )
        except Exception as exc:
            return ToolResult.fail(f"Snap & File extraction failed: {exc}")

        extracted = parse_extraction_json(raw_json)
        if extracted is None:
            return ToolResult.fail("Snap & File could not extract structured items from what was captured.")

        final_dest = resolve_destination(requested_dest, extracted)
        google_connected = bool(self._google is not None and self._google.is_connected())

        try:
            if final_dest == "calendar":
                res = await self._file_calendar(extracted, target_name, google_connected, captured_sources)
            elif final_dest == "sheets":
                res = await self._file_sheets(extracted, target_name, google_connected, captured_sources)
            elif final_dest == "tasks":
                res = await self._file_tasks(extracted, google_connected, captured_sources)
            elif final_dest == "docs":
                res = await self._file_docs(extracted, target_name, google_connected, captured_sources)
            else:
                res = await self._file_note(extracted, target_name, captured_sources)
        except GoogleWorkspaceError as exc:
            return ToolResult.fail(str(exc))
        except Exception as exc:
            return ToolResult.fail(f"Snap & File filing error: {exc}")

        total_ms = int((time.monotonic() - t0) * 1000)
        meta = dict(res.data or {})
        meta.update(
            {
                "destination": final_dest,
                "detected_type": extracted.detected_type,
                "sources_scanned": captured_sources,
                "capture_ms": capture_ms,
                "total_ms": total_ms,
            }
        )
        return ToolResult(success=res.success, output=res.output, data=meta)

    async def _save_local_note(
        self, title: str, content_md: str, notebook: str, tags: list[str], sources: list[str]
    ) -> dict[str, Any] | None:
        if self._notes is None:
            return None
        return await self._notes.create_note(
            title=title,
            content_md=content_md,
            notebook=notebook,
            tags=tags,
            source_context=f"snap_and_file:{'+'.join(sources)}",
            open_window=False,
            change_summary="Snap & File saved",
        )

    async def _file_calendar(
        self,
        extracted: SnapExtractionResult,
        target_name: str,
        google_connected: bool,
        sources: list[str],
    ) -> ToolResult:
        events = extracted.events[:MAX_EVENTS_PER_SHOT]
        if not events:
            return ToolResult.fail("No calendar event with a recognizable date/time was found in the capture.")

        if google_connected and self._google is not None:
            cal_id = urllib.parse.quote(
                target_name if ("@" in target_name or target_name.lower() == "primary") else "primary",
                safe="@",
            )
            created_ids: list[str] = []
            labels: list[str] = []
            for ev in events:
                start_obj, end_obj = _build_calendar_event_times(ev.start_iso, ev.end_iso or None)
                body: dict[str, Any] = {"summary": ev.summary, "start": start_obj, "end": end_obj}
                if ev.description:
                    body["description"] = ev.description
                if ev.location:
                    body["location"] = ev.location
                created = await self._google.request("POST", f"{CALENDAR_BASE}/calendars/{cal_id}/events", json_body=body)
                created_ids.append(str(created.get("id") or ""))
                loc_str = f" at {ev.location}" if ev.location else ""
                labels.append(f"'{ev.summary}' ({ev.start_iso}{loc_str})")

            msg = (
                f"Added {labels[0]} to Google Calendar."
                if len(labels) == 1
                else f"Added {len(labels)} events to Google Calendar: {'; '.join(labels)}."
            )
            return ToolResult.ok(msg, data={"provider": "google_calendar", "count": len(labels), "event_ids": created_ids})

        md = "\n".join(
            f"- **{ev.summary}** — {ev.start_iso}"
            + (f" to {ev.end_iso}" if ev.end_iso else "")
            + (f" ({ev.location})" if ev.location else "")
            for ev in events
        )
        note = await self._save_local_note(
            target_name or extracted.summary_title or events[0].summary,
            md,
            "Schedule",
            ["snap-and-file", "calendar"],
            sources,
        )
        return ToolResult.ok(
            f"Google Calendar isn't connected yet, so I saved {len(events)} extracted event(s) into J.A.R.V.I.S. Notes.",
            data={"provider": "local_note_fallback", "note_id": (note or {}).get("note_id", ""), "count": len(events)},
        )

    async def _file_sheets(
        self,
        extracted: SnapExtractionResult,
        target_name: str,
        google_connected: bool,
        sources: list[str],
    ) -> ToolResult:
        rows = extracted.sheet_rows[:MAX_SHEET_ROWS_PER_SHOT]
        if not rows:
            return ToolResult.fail("No receipt, expense, or tabular rows could be extracted from the capture.")

        sheet_title = target_name or (
            "Expenses" if extracted.detected_type == "receipt_expense" else (extracted.summary_title or "Expenses")
        )
        default_headers = extracted.sheet_headers or DEFAULT_EXPENSE_HEADERS

        if google_connected and self._google is not None:
            found = await self._google.drive_find_first_by_name_and_mime(sheet_title, GOOGLE_SHEET_MIME)
            auto_created = False
            existing_headers: list[str] = []
            if found and found.get("id"):
                sid = str(found["id"])
                resolved_title = str(found.get("name") or sheet_title)
                try:
                    hdr_data = await self._google.sheets_read_range(sid, "A1:Z1")
                    vals = hdr_data.get("values") or []
                    if vals and isinstance(vals[0], list):
                        existing_headers = [str(c).strip() for c in vals[0]]
                except GoogleWorkspaceError:
                    existing_headers = []
            else:
                created = await self._google.request(
                    "POST", f"{SHEETS_BASE}/spreadsheets", json_body={"properties": {"title": sheet_title}}
                )
                sid = str(created.get("spreadsheetId") or "")
                resolved_title = sheet_title
                auto_created = True

            if not sid:
                return ToolResult.fail(f"Could not resolve or create Google Sheet '{sheet_title}'.")

            if any(existing_headers):
                active_headers = existing_headers
                rows_to_append: list[list[Any]] = []
            else:
                active_headers = default_headers
                rows_to_append = [list(default_headers)]

            previews: list[str] = []
            for row in rows:
                aligned = align_row_to_existing_headers(active_headers, row)
                rows_to_append.append(aligned)
                p = " ".join(x for x in (row.merchant, row.amount, row.currency) if x).strip()
                if p:
                    previews.append(p)

            await self._google.sheets_append_row(sid, rows_to_append, "A1")
            created_note = " (created new sheet)" if auto_created else ""
            detail = ", ".join(previews[:3])
            msg = (
                f"Logged {detail} into Google Sheet '{resolved_title}'{created_note}."
                if len(rows) == 1 and detail
                else f"Logged {len(rows)} row(s) into Google Sheet '{resolved_title}'{created_note}" + (f": {detail}." if detail else ".")
            )
            return ToolResult.ok(
                msg,
                data={
                    "provider": "google_sheets",
                    "spreadsheet_id": sid,
                    "title": resolved_title,
                    "rows_logged": len(rows),
                    "auto_created": auto_created,
                    "url": f"https://docs.google.com/spreadsheets/d/{sid}/edit",
                },
            )

        md_lines = [
            "| " + " | ".join(default_headers) + " |",
            "| " + " | ".join("---" for _ in default_headers) + " |",
        ]
        for row in rows:
            aligned = align_row_to_existing_headers(default_headers, row)
            md_lines.append("| " + " | ".join(c.replace("|", "/") for c in aligned) + " |")
        note = await self._save_local_note(
            sheet_title, "\n".join(md_lines), "Finance", ["snap-and-file", "expenses"], sources
        )
        return ToolResult.ok(
            f"Google Sheets isn't connected yet, so I logged {len(rows)} row(s) as a table in J.A.R.V.I.S. Notes.",
            data={"provider": "local_note_fallback", "note_id": (note or {}).get("note_id", ""), "rows_logged": len(rows)},
        )

    async def _file_tasks(
        self,
        extracted: SnapExtractionResult,
        google_connected: bool,
        sources: list[str],
    ) -> ToolResult:
        tasks = extracted.tasks[:MAX_TASKS_PER_SHOT]
        if not tasks:
            return ToolResult.fail("No actionable tasks or checklist items were found in the capture.")

        if google_connected and self._google is not None:
            task_ids: list[str] = []
            titles: list[str] = []
            for t in tasks:
                body: dict[str, Any] = {"title": t.title}
                if t.notes:
                    body["notes"] = t.notes
                if t.due_iso:
                    body["due"] = f"{t.due_iso}T00:00:00.000Z" if _DATE_ONLY_RE.match(t.due_iso) else _ensure_rfc3339(t.due_iso)
                created = await self._google.request("POST", f"{TASKS_BASE}/lists/@default/tasks", json_body=body)
                task_ids.append(str(created.get("id") or ""))
                titles.append(t.title)

            msg = (
                f"Added '{titles[0]}' to Google Tasks."
                if len(titles) == 1
                else f"Added {len(titles)} tasks to Google Tasks: {', '.join(titles[:4])}{'...' if len(titles) > 4 else ''}."
            )
            return ToolResult.ok(msg, data={"provider": "google_tasks", "count": len(titles), "task_ids": task_ids})

        md = "\n".join(
            f"- [ ] {t.title}" + (f" (due {t.due_iso})" if t.due_iso else "") + (f" — {t.notes}" if t.notes else "")
            for t in tasks
        )
        note = await self._save_local_note(
            extracted.summary_title or "Snapped Tasks", md, "Tasks", ["snap-and-file", "tasks"], sources
        )
        return ToolResult.ok(
            f"Google Tasks isn't connected yet, so I saved {len(tasks)} task(s) as a checklist in J.A.R.V.I.S. Notes.",
            data={"provider": "local_note_fallback", "note_id": (note or {}).get("note_id", ""), "count": len(tasks)},
        )

    async def _file_docs(
        self,
        extracted: SnapExtractionResult,
        target_name: str,
        google_connected: bool,
        sources: list[str],
    ) -> ToolResult:
        body = extracted.document_markdown or _synthesize_fallback_markdown(extracted)
        if not body:
            return ToolResult.fail("No readable text could be extracted for Google Docs.")
        doc_title = target_name or extracted.document_title or extracted.summary_title or _derive_snippet_title(body)

        if google_connected and self._google is not None:
            if target_name:
                found = await self._google.drive_find_first_by_name_and_mime(target_name, GOOGLE_DOC_MIME)
                if found and found.get("id"):
                    did = str(found["id"])
                    doc = await self._google.request("GET", f"{DOCS_BASE}/documents/{did}")
                    content_blocks = ((doc.get("body") or {}).get("content") or [])
                    end_idx = int(content_blocks[-1].get("endIndex", 1)) if content_blocks else 1
                    insert_at = max(1, end_idx - 1)
                    prefix = "\n" if insert_at > 1 else ""
                    await self._google.request(
                        "POST",
                        f"{DOCS_BASE}/documents/{did}:batchUpdate",
                        json_body={"requests": [{"insertText": {"location": {"index": insert_at}, "text": prefix + body}}]},
                    )
                    return ToolResult.ok(
                        f"Appended captured content to Google Doc '{found.get('name', doc_title)}'.",
                        data={"provider": "google_docs", "document_id": did, "title": found.get("name", doc_title)},
                    )
            created = await self._google.docs_create_document(doc_title, body)
            return ToolResult.ok(
                f"Created Google Doc '{created['title']}' with the captured content.",
                data={
                    "provider": "google_docs",
                    "document_id": created["documentId"],
                    "title": created["title"],
                    "url": created["url"],
                    "auto_created": True,
                },
            )

        note = await self._save_local_note(doc_title, body, "Inbox", ["snap-and-file", "document"], sources)
        return ToolResult.ok(
            f"Google Docs isn't connected yet, so I saved the captured content into J.A.R.V.I.S. Notes.",
            data={"provider": "local_note_fallback", "note_id": (note or {}).get("note_id", "")},
        )

    async def _file_note(
        self,
        extracted: SnapExtractionResult,
        target_name: str,
        sources: list[str],
    ) -> ToolResult:
        body = extracted.document_markdown or _synthesize_fallback_markdown(extracted)
        if not body:
            return ToolResult.fail("No readable content could be extracted to save as a note.")
        title = target_name or extracted.document_title or extracted.summary_title or "Snapped Note"
        note = await self._save_local_note(
            title, body, "Inbox", ["snap-and-file", extracted.detected_type or "capture"], sources
        )
        return ToolResult.ok(
            f"Saved '{title}' to J.A.R.V.I.S. Notes.",
            data={"provider": "jarvis_notes", "note_id": (note or {}).get("note_id", ""), "title": title},
        )
