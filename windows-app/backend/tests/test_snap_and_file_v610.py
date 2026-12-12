"""
Unit tests for J.A.R.V.I.S. Windows v6.10.0 — One-Shot "Snap & File" (`snap_and_file`):
  - Capture plan resolution (screen / camera / both / clipboard / auto cues)
  - Fenced JSON extraction parsing & auto-destination classification
  - EN/DE semantic Google Sheet header alignment
  - End-to-end filing into Google Sheets (auto-create + existing German header alignment),
    Google Calendar (multi-event flyer), Google Tasks, Google Docs, and offline NotesManager fallback
  - Runtime tool registry, Gemini Live curation (`MAX_LIVE_TOOLS == 57`), and version `6.10.0` / build `56`.
"""

from __future__ import annotations

import datetime
import json
from pathlib import Path
from typing import Any

import httpx
import pytest

from jarvis_win import APP_BUILD, BUILD_NUMBER, __version__
from jarvis_win.agent.orchestrator import filter_active_tool_specs
from jarvis_win.agent.persona import build_system_prompt
from jarvis_win.audio.gemini_live import CURATED_LIVE_TOOL_NAMES, MAX_LIVE_TOOLS, select_live_tools
from jarvis_win.config import SettingsStore
from jarvis_win.db import JarvisDatabase
from jarvis_win.main import create_app
from jarvis_win.tools.base import ToolContext
from jarvis_win.tools.google_workspace import GoogleWorkspaceClient
from jarvis_win.tools.notes import NotesManager
from jarvis_win.tools.snap_and_file import (
    SnapAndFileTool,
    SnapSheetRow,
    align_row_to_existing_headers,
    parse_extraction_json,
    resolve_capture_plan,
    resolve_destination,
)


def test_snap_and_file_capture_plan_parsing_and_header_alignment() -> None:
    p_auto = resolve_capture_plan("auto", "log this receipt in Expenses")
    assert p_auto.capture_screen is True and p_auto.capture_camera is False and p_auto.use_clipboard is False

    p_cam = resolve_capture_plan("auto", "scan the receipt on my desk with webcam")
    assert p_cam.capture_screen is False and p_cam.capture_camera is True

    p_clip = resolve_capture_plan("clipboard", "")
    assert p_clip.use_clipboard is True

    fenced = (
        "Extracted:\n```json\n"
        '{"detected_type":"receipt_expense","destination":"sheets","summary_title":"REWE",'
        '"sheet_rows":[{"date":"2026-12-11","merchant":"REWE","category":"Groceries","amount":"19.40","currency":"EUR","notes":"Fruit"}]}'
        "\n```"
    )
    parsed = parse_extraction_json(fenced)
    assert parsed is not None
    assert resolve_destination("auto", parsed) == "sheets"
    assert resolve_destination("note", parsed) == "note"
    assert parsed.sheet_rows[0].merchant == "REWE"

    row = SnapSheetRow(
        date="2026-12-11",
        merchant="REWE",
        category="Groceries",
        amount="19.40",
        currency="EUR",
        notes="Fruit",
    )
    assert align_row_to_existing_headers(["Datum", "Geschäft", "Betrag", "Kategorie"], row) == [
        "2026-12-11",
        "REWE",
        "19.40",
        "Groceries",
    ]
    assert align_row_to_existing_headers(["Store", "Total", "Currency"], row) == ["REWE", "19.40", "EUR"]


@pytest.mark.asyncio
async def test_snap_and_file_end_to_end_workspace_and_offline_fallback(tmp_path: Path) -> None:
    store = SettingsStore(tmp_path / "snap.json")
    store.update(
        {
            "google_client_id": "gid-snap",
            "google_refresh_token": "gref-snap",
            "google_account_email": "snap@example.com",
        }
    )
    db = JarvisDatabase(tmp_path / "snap.db")
    notes_mgr = NotesManager(db=db, settings_store=store)
    ctx = ToolContext(settings_store=store, db=db, gemini_factory=lambda: None, phone_hub=None)

    calls: list[tuple[str, str, Any]] = []
    existing_sheet = False

    def _handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        body_obj = None
        if request.content:
            try:
                body_obj = json.loads(request.content.decode("utf-8"))
            except Exception:
                body_obj = request.content.decode("utf-8", errors="ignore")
        calls.append((request.method, url, body_obj))

        if url == "https://oauth2.googleapis.com/token":
            return httpx.Response(200, json={"access_token": "tok-snap", "expires_in": 3600})
        if request.method == "GET" and url.startswith("https://www.googleapis.com/drive/v3/files"):
            if existing_sheet:
                return httpx.Response(
                    200,
                    json={"files": [{"id": "sh_de_1", "name": "Ausgaben", "mimeType": "application/vnd.google-apps.spreadsheet"}]},
                )
            return httpx.Response(200, json={"files": []})
        if request.method == "POST" and url == "https://sheets.googleapis.com/v4/spreadsheets":
            return httpx.Response(200, json={"spreadsheetId": "sh_new_9", "spreadsheetUrl": "https://docs.google.com/spreadsheets/d/sh_new_9/edit"})
        if request.method == "GET" and "/values/A1" in url:
            return httpx.Response(200, json={"range": "Tabellenblatt1!A1:D1", "values": [["Datum", "Geschäft", "Betrag", "Kategorie"]]})
        if request.method == "POST" and ":append" in url:
            return httpx.Response(200, json={"updates": {"updatedRange": "A2:F2"}})
        if request.method == "POST" and "/calendars/primary/events" in url:
            return httpx.Response(200, json={"id": "ev_1", "summary": (body_obj or {}).get("summary", "")})
        if request.method == "POST" and "/tasks/v1/lists/@default/tasks" in url:
            return httpx.Response(200, json={"id": "tsk_1", "title": (body_obj or {}).get("title", "")})
        if request.method == "POST" and url == "https://docs.googleapis.com/v1/documents":
            return httpx.Response(200, json={"documentId": "doc_1", "title": (body_obj or {}).get("title", "Doc")})
        if request.method == "POST" and ":batchUpdate" in url:
            return httpx.Response(200, json={"documentId": "doc_1"})
        return httpx.Response(404, json={"error": {"message": f"Unhandled {request.method} {url}"}})

    next_payload = ""

    async def _fake_vision(_imgs: list[tuple[str, bytes]], _prompt: str, _sys: str) -> str:
        return next_payload

    async with httpx.AsyncClient(transport=httpx.MockTransport(_handler)) as mock_http:
        gclient = GoogleWorkspaceClient(store, http_client=mock_http)
        tool = SnapAndFileTool(
            gclient,
            notes_mgr,
            screen_capture_fn=lambda: [("Desktop Screen", b"\xff\xd8\xff\xd9")],
            camera_capture_fn=lambda _sel: [("PC Camera", b"\xff\xd8\xff\xd9")],
            vision_extract_fn=_fake_vision,
            today_fn=lambda: datetime.datetime(2026, 12, 11, 17, 0, tzinfo=datetime.timezone.utc),
        )

        # 1) Receipt -> auto-creates "Expenses" sheet with header row + receipt row
        next_payload = json.dumps(
            {
                "detected_type": "receipt_expense",
                "destination": "sheets",
                "summary_title": "Cafe Receipt",
                "sheet_rows": [
                    {"date": "2026-12-11", "merchant": "Cafe Central", "category": "Coffee", "amount": "4.90", "currency": "EUR", "notes": "Latte"}
                ],
            }
        )
        r_new = await tool.execute({"destination": "auto", "target_name": "Expenses"}, ctx)
        assert r_new.success is True, r_new.output
        assert r_new.data and r_new.data["provider"] == "google_sheets"
        assert r_new.data["auto_created"] is True
        append_req = [b for m, u, b in calls if m == "POST" and ":append" in u]
        assert len(append_req) == 1
        assert len(append_req[0]["values"]) == 2  # headers + row

        # 2) Existing German sheet -> aligns row directly into Datum | Geschäft | Betrag | Kategorie
        calls.clear()
        existing_sheet = True
        r_ex = await tool.execute({"destination": "sheets", "target_name": "Ausgaben"}, ctx)
        assert r_ex.success is True, r_ex.output
        append_ex = [b for m, u, b in calls if m == "POST" and ":append" in u]
        assert append_ex[0]["values"] == [["2026-12-11", "Cafe Central", "4.90", "Coffee"]]

        # 3) Multi-event flyer -> Google Calendar
        calls.clear()
        next_payload = json.dumps(
            {
                "detected_type": "calendar_event",
                "destination": "calendar",
                "summary_title": "Music Festival",
                "events": [
                    {"summary": "Jazz Night", "start_iso": "2026-12-12T20:00:00", "location": "Blue Note"},
                    {"summary": "Acoustic Set", "start_iso": "2026-12-13T16:00:00", "location": "Blue Note"},
                ],
            }
        )
        r_cal = await tool.execute({"destination": "calendar"}, ctx)
        assert r_cal.success is True and r_cal.data and r_cal.data["count"] == 2
        assert sum(1 for m, u, _ in calls if m == "POST" and "/calendars/primary/events" in u) == 2

        # 4) Checklist -> Google Tasks
        calls.clear()
        next_payload = json.dumps(
            {
                "detected_type": "tasks_list",
                "destination": "tasks",
                "summary_title": "Sprint",
                "tasks": [{"title": "Ship v6.10.0", "due_iso": "2026-12-12"}, {"title": "Verify iOS CI"}],
            }
        )
        r_tasks = await tool.execute({"destination": "tasks"}, ctx)
        assert r_tasks.success is True and r_tasks.data and r_tasks.data["count"] == 2
        assert sum(1 for m, u, _ in calls if m == "POST" and "/tasks/v1/lists/@default/tasks" in u) == 2

        # 5) Offline fallback when Google Workspace is disconnected -> saves table into NotesManager
        store.update({"google_refresh_token": ""})
        next_payload = json.dumps(
            {
                "detected_type": "receipt_expense",
                "destination": "sheets",
                "summary_title": "Bakery",
                "sheet_rows": [{"date": "2026-12-11", "merchant": "Bäckerei", "category": "Food", "amount": "6.20", "currency": "EUR"}],
            }
        )
        r_off = await tool.execute({"destination": "sheets"}, ctx)
        assert r_off.success is True and r_off.data and r_off.data["provider"] == "local_note_fallback"
        saved_notes = db.list_notes()
        assert any("Bäckerei" in n["content_md"] and "6.20" in n["content_md"] for n in saved_notes)

    db.close()


def test_snap_and_file_wiring_live_curation_and_v610_version(tmp_path: Path) -> None:
    assert __version__ == "6.11.0"
    assert APP_BUILD == 57
    assert BUILD_NUMBER == 57
    assert MAX_LIVE_TOOLS == 57
    assert len(CURATED_LIVE_TOOL_NAMES) == 57
    assert "snap_and_file" in CURATED_LIVE_TOOL_NAMES

    store = SettingsStore(tmp_path / "wire.json")
    db = JarvisDatabase(tmp_path / "wire.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    all_specs = app.state.runtime.registry.specs()
    assert any(sp.name == "snap_and_file" for sp in all_specs)

    # Available even when Google Workspace is disconnected (local Notes fallback!)
    active_dis = filter_active_tool_specs(all_specs, store.current, phone_linked=False)
    assert any(sp.name == "snap_and_file" for sp in active_dis)
    assert any(sp.name == "snap_and_file" for sp in select_live_tools(active_dis))

    prompt = build_system_prompt(store.current, "CPU 5%", "Not connected.", [], [])
    assert "snap_and_file" in prompt
    db.close()
