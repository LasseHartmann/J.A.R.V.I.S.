"""
Comprehensive unit tests for J.A.R.V.I.S. Windows v6.7.0:
  - Full Free Google Workspace Integration (9 tools + Bidirectional Google Drive Notes Sync + Keep Bridge)
  - Spotify Web API Integration (PKCE zero-secret OAuth + 2 tools + Free-tier fallback)
  - DPAPI secrets, encrypted Mesh GLOBAL_CONFIG_KEYS, PKCE loopback server, dynamic tool filtering,
    persona gating, SENSITIVE safety rails, FastAPI endpoints, and version 6.7.0.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import urllib.parse
from pathlib import Path
from typing import Any

import httpx
import pytest
from fastapi.testclient import TestClient

from jarvis_win import APP_BUILD, BUILD_NUMBER, __version__
from jarvis_win.agent.orchestrator import (
    SENSITIVE_INTEGRATION_ACTIONS,
    assess_tool_safety,
    filter_active_tool_specs,
)
from jarvis_win.agent.persona import build_system_prompt
from jarvis_win.config import (
    GLOBAL_CONFIG_KEYS,
    SECRET_FIELDS,
    JarvisWinSettings,
    SettingsStore,
)
from jarvis_win.db import JarvisDatabase
from jarvis_win.main import create_app
from jarvis_win.tools.base import RiskLevel, ToolContext
from jarvis_win.tools.google_workspace import (
    GOOGLE_DOC_MIME,
    GOOGLE_FOLDER_MIME,
    GOOGLE_WORKSPACE_TOOL_NAMES,
    JARVIS_DRIVE_NOTES_FOLDER,
    KEEP_WEB_URL,
    GoogleDriveNotesSync,
    GoogleKeepTool,
    GoogleWorkspaceClient,
    google_workspace_tools,
    parse_markdown_to_note,
    serialize_note_to_markdown,
)
from jarvis_win.tools.oauth_loopback import (
    GOOGLE_CALLBACK_PATH,
    GOOGLE_KEEP_ENTERPRISE_SCOPE,
    GOOGLE_PERSONAL_SCOPES,
    SPOTIFY_LOOPBACK_PORT,
    SPOTIFY_REDIRECT_URI,
    SPOTIFY_SCOPES,
    LoopbackCallbackServer,
    OAuthFlowManager,
    build_google_auth_url,
    build_google_scopes,
    build_spotify_auth_url,
    compute_s256_challenge,
    exchange_google_code,
    exchange_spotify_code,
    generate_code_verifier,
    generate_state,
)
from jarvis_win.tools.spotify import (
    SPOTIFY_TOOL_NAMES,
    SpotifyClient,
    SpotifyControlTool,
    SpotifyLibraryTool,
    find_local_computer_device,
    is_local_pc_device_hint,
    spotify_tools,
    spotify_uri_to_web_url,
)


EXPECTED_V67_GLOBAL_KEYS = (
    "google_client_id",
    "google_client_secret",
    "google_refresh_token",
    "google_account_email",
    "google_notes_drive_sync_enabled",
    "google_workspace_enterprise_keep",
    "spotify_client_id",
    "spotify_refresh_token",
    "spotify_account_name",
    "spotify_product_tier",
)


def test_version_671_and_package_json() -> None:
    assert __version__ == "6.11.0"
    assert APP_BUILD == 57
    assert BUILD_NUMBER == 57

    pkg_path = Path(__file__).resolve().parents[2] / "ui" / "package.json"
    pkg = json.loads(pkg_path.read_text(encoding="utf-8"))
    assert pkg["version"] == "6.11.0"


def test_settings_dpapi_secrets_and_global_config_keys(tmp_path: Path) -> None:
    for key in EXPECTED_V67_GLOBAL_KEYS:
        assert key in GLOBAL_CONFIG_KEYS, f"Missing {key} in GLOBAL_CONFIG_KEYS"

    for secret_key in ("google_client_secret", "google_refresh_token", "spotify_refresh_token"):
        assert secret_key in SECRET_FIELDS, f"Missing {secret_key} in SECRET_FIELDS"

    cfg_path = tmp_path / "v67_settings.json"
    store = SettingsStore(cfg_path)
    assert store.current.google_notes_drive_sync_enabled is True
    assert store.current.google_workspace_enterprise_keep is False
    assert store.current.is_google_workspace_connected() is False
    assert store.current.is_spotify_connected() is False

    store.update(
        {
            "google_client_id": "gid-123.apps.googleusercontent.com",
            "google_client_secret": "gsec-top-secret-xyz",
            "google_refresh_token": "1//refresh-google-token-abc",
            "google_account_email": "pilot@example.com",
            "google_notes_drive_sync_enabled": True,
            "google_workspace_enterprise_keep": False,
            "spotify_client_id": "spcid-9876543210",
            "spotify_refresh_token": "AQ-refresh-spotify-token-xyz",
            "spotify_account_name": "StarPilot",
            "spotify_product_tier": "premium",
        }
    )

    assert store.current.is_google_workspace_connected() is True
    assert store.current.is_spotify_connected() is True

    # Raw JSON on disk must encrypt SECRET_FIELDS (never plaintext!)
    disk_raw = cfg_path.read_text(encoding="utf-8")
    assert "gsec-top-secret-xyz" not in disk_raw
    assert "1//refresh-google-token-abc" not in disk_raw
    assert "AQ-refresh-spotify-token-xyz" not in disk_raw

    # Reload from disk decrypts all DPAPI secrets intact
    reloaded = SettingsStore(cfg_path)
    assert reloaded.current.google_client_secret == "gsec-top-secret-xyz"
    assert reloaded.current.google_refresh_token == "1//refresh-google-token-abc"
    assert reloaded.current.spotify_refresh_token == "AQ-refresh-spotify-token-xyz"
    assert reloaded.current.is_google_workspace_connected() is True
    assert reloaded.current.is_spotify_connected() is True

    # public_dict() must mask secrets while exposing status booleans
    pub = reloaded.current.public_dict()
    assert pub["google_client_secret"] == ""
    assert pub["google_refresh_token"] == ""
    assert pub["spotify_refresh_token"] == ""
    assert pub["has_google_client_secret"] is True
    assert pub["has_google_refresh_token"] is True
    assert pub["is_google_workspace_connected"] is True
    assert pub["has_spotify_refresh_token"] is True
    assert pub["is_spotify_connected"] is True

    # global_config_dict() exports all 10 keys for AES-256-GCM mesh sync
    gcfg = reloaded.current.global_config_dict()
    for key in EXPECTED_V67_GLOBAL_KEYS:
        assert key in gcfg
    assert gcfg["google_account_email"] == "pilot@example.com"
    assert gcfg["spotify_product_tier"] == "premium"


@pytest.mark.asyncio
async def test_encrypted_mesh_global_config_syncs_google_and_spotify(tmp_path: Path) -> None:
    store_a = SettingsStore(tmp_path / "mesh_a.json")
    db_a = JarvisDatabase(tmp_path / "mesh_a.db")
    app_a = create_app(settings_store=store_a, db=db_a, enable_hardware=False)

    store_b = SettingsStore(tmp_path / "mesh_b.json")
    store_b.update({"mesh_id": store_a.current.mesh_id, "mesh_secret": store_a.current.mesh_secret})
    db_b = JarvisDatabase(tmp_path / "mesh_b.db")
    app_b = create_app(settings_store=store_b, db=db_b, enable_hardware=False)

    store_a.update(
        {
            "google_client_id": "mesh-gid.apps.googleusercontent.com",
            "google_refresh_token": "1//mesh-google-refresh",
            "google_account_email": "mesh@example.com",
            "spotify_client_id": "mesh-sp-cid",
            "spotify_refresh_token": "AQ-mesh-spotify-refresh",
            "spotify_account_name": "MeshUser",
            "spotify_product_tier": "free",
        }
    )

    await app_a.state.runtime.phone_hub.publish_local_global_config(broadcast=False)
    snap = db_a.export_sync_snapshot()
    assert snap["global_config"] is not None
    assert "mesh-google-refresh" not in snap["global_config"]["ciphertext"]
    assert "mesh-spotify-refresh" not in snap["global_config"]["ciphertext"]

    counts = await app_b.state.runtime.phone_hub._apply_remote_sync_payload(snap, emit_ui=False)
    assert counts["global_config"] == 1
    assert store_b.current.is_google_workspace_connected() is True
    assert store_b.current.google_account_email == "mesh@example.com"
    assert store_b.current.google_refresh_token == "1//mesh-google-refresh"
    assert store_b.current.is_spotify_connected() is True
    assert store_b.current.spotify_refresh_token == "AQ-mesh-spotify-refresh"
    assert store_b.current.spotify_account_name == "MeshUser"
    assert store_b.current.spotify_product_tier == "free"

    db_a.close()
    db_b.close()


def test_pkce_and_google_spotify_auth_urls() -> None:
    verifier = generate_code_verifier()
    assert 43 <= len(verifier) <= 128
    challenge = compute_s256_challenge(verifier)
    expected = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest()).decode("ascii").rstrip("=")
    assert challenge == expected
    assert "=" not in challenge

    state = generate_state()
    assert len(state) >= 16

    # Personal Google OAuth URL omits Keep scope and includes offline + consent + S256
    personal_scopes = build_google_scopes(include_enterprise_keep=False)
    assert GOOGLE_KEEP_ENTERPRISE_SCOPE not in personal_scopes
    for sc in GOOGLE_PERSONAL_SCOPES:
        assert sc in personal_scopes

    g_url = build_google_auth_url(
        client_id="gid-test",
        redirect_uri="http://127.0.0.1:54321/oauth/google/callback",
        code_challenge=challenge,
        state=state,
        include_enterprise_keep=False,
    )
    g_qs = urllib.parse.parse_qs(urllib.parse.urlparse(g_url).query)
    assert g_qs["access_type"] == ["offline"]
    assert g_qs["prompt"] == ["consent"]
    assert g_qs["code_challenge"] == [challenge]
    assert g_qs["code_challenge_method"] == ["S256"]
    assert g_qs["state"] == [state]
    assert GOOGLE_KEEP_ENTERPRISE_SCOPE not in g_qs["scope"][0].split()

    # Enterprise Keep enabled -> includes Keep scope
    g_ent_url = build_google_auth_url(
        client_id="gid-test",
        redirect_uri="http://127.0.0.1:54321/oauth/google/callback",
        code_challenge=challenge,
        state=state,
        include_enterprise_keep=True,
    )
    g_ent_qs = urllib.parse.parse_qs(urllib.parse.urlparse(g_ent_url).query)
    assert GOOGLE_KEEP_ENTERPRISE_SCOPE in g_ent_qs["scope"][0].split()

    # Spotify OAuth URL strictly uses 127.0.0.1:48765 and NEVER localhost
    assert SPOTIFY_LOOPBACK_PORT == 48765
    assert SPOTIFY_REDIRECT_URI == "http://127.0.0.1:48765/oauth/spotify/callback"
    assert "localhost" not in SPOTIFY_REDIRECT_URI

    sp_url = build_spotify_auth_url(
        client_id="sp-cid-test",
        code_challenge=challenge,
        state=state,
    )
    assert "localhost" not in sp_url
    sp_qs = urllib.parse.parse_qs(urllib.parse.urlparse(sp_url).query)
    assert sp_qs["redirect_uri"] == ["http://127.0.0.1:48765/oauth/spotify/callback"]
    assert sp_qs["code_challenge"] == [challenge]
    assert sp_qs["code_challenge_method"] == ["S256"]
    assert sp_qs["state"] == [state]
    for sc in SPOTIFY_SCOPES:
        assert sc in sp_qs["scope"][0].split()


@pytest.mark.asyncio
async def test_loopback_server_csrf_and_token_exchanges() -> None:
    expected_state = generate_state()
    srv = LoopbackCallbackServer(
        port=0,
        callback_path=GOOGLE_CALLBACK_PATH,
        expected_state=expected_state,
        service_name="Google Workspace",
    )
    try:
        assert srv.redirect_uri.startswith("http://127.0.0.1:")
        assert srv.redirect_uri.endswith(GOOGLE_CALLBACK_PATH)
        assert "localhost" not in srv.redirect_uri

        async with httpx.AsyncClient(timeout=5.0) as client:
            r404 = await client.get(f"http://127.0.0.1:{srv.port}/favicon.ico")
            assert r404.status_code == 404

            r_ok = await client.get(
                f"{srv.redirect_uri}?code=auth_code_777&state={urllib.parse.quote(expected_state)}"
            )
            assert r_ok.status_code == 200
            assert "Connected! You may close this tab and return to J.A.R.V.I.S." in r_ok.text

        cb = await srv.wait_for_callback(timeout_sec=3.0)
        assert cb.ok is True
        assert cb.code == "auth_code_777"
    finally:
        srv.close()

    # Verify CSRF state mismatch rejection
    srv2 = LoopbackCallbackServer(
        port=0,
        callback_path=GOOGLE_CALLBACK_PATH,
        expected_state="expected-xyz",
        service_name="Google Workspace",
    )
    try:
        async with httpx.AsyncClient(timeout=5.0) as client:
            r_bad = await client.get(f"{srv2.redirect_uri}?code=abc&state=wrong-state")
            assert r_bad.status_code == 400
        cb2 = await srv2.wait_for_callback(timeout_sec=3.0)
        assert cb2.ok is False
        assert cb2.error == "state_mismatch"
    finally:
        srv2.close()

    # Mocked Google & Spotify code exchanges
    def _mock_handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        if url == "https://oauth2.googleapis.com/token":
            body = urllib.parse.parse_qs(request.content.decode("utf-8"))
            assert body["code"] == ["g-code"]
            assert body["code_verifier"] == ["g-verif"]
            return httpx.Response(
                200,
                json={"access_token": "g-acc", "refresh_token": "g-ref", "expires_in": 3600},
            )
        if url == "https://www.googleapis.com/oauth2/v2/userinfo":
            return httpx.Response(200, json={"email": "workspace@example.com"})
        if url == "https://accounts.spotify.com/api/token":
            body = urllib.parse.parse_qs(request.content.decode("utf-8"))
            assert "client_secret" not in body
            assert body["code_verifier"] == ["sp-verif"]
            return httpx.Response(
                200,
                json={"access_token": "sp-acc", "refresh_token": "sp-ref", "expires_in": 3600},
            )
        if url == "https://api.spotify.com/v1/me":
            return httpx.Response(200, json={"display_name": "DJ Stark", "id": "dj1", "product": "premium"})
        return httpx.Response(404)

    async with httpx.AsyncClient(transport=httpx.MockTransport(_mock_handler)) as mock_http:
        g_tok = await exchange_google_code(
            code="g-code",
            code_verifier="g-verif",
            redirect_uri="http://127.0.0.1:12345/oauth/google/callback",
            client_id="gid",
            http_client=mock_http,
        )
        assert g_tok["refresh_token"] == "g-ref"
        assert g_tok["email"] == "workspace@example.com"

        sp_tok = await exchange_spotify_code(
            code="sp-code",
            code_verifier="sp-verif",
            redirect_uri=SPOTIFY_REDIRECT_URI,
            client_id="spid",
            http_client=mock_http,
        )
        assert sp_tok["refresh_token"] == "sp-ref"
        assert sp_tok["account_name"] == "DJ Stark"
        assert sp_tok["product_tier"] == "premium"


def test_drive_notes_markdown_frontmatter_roundtrip() -> None:
    original = {
        "note_id": "note_roundtrip01",
        "title": 'Physics "Quantum" Notes',
        "notebook": "Study",
        "tags": ["quantum", "exam", "physics"],
        "pinned": 1,
        "updated_at_ms": 1765000123456,
        "content_md": "## Wave-Particle Duality\n\n- [ ] Review double-slit\n- [x] Derive de Broglie wavelength",
    }
    md = serialize_note_to_markdown(original)
    assert "note_id: note_roundtrip01" in md
    assert "pinned: true" in md
    assert "updated_at_ms: 1765000123456" in md

    parsed = parse_markdown_to_note(md)
    assert parsed["note_id"] == original["note_id"]
    assert parsed["title"] == original["title"]
    assert parsed["notebook"] == original["notebook"]
    assert parsed["tags"] == original["tags"]
    assert parsed["pinned"] == 1
    assert parsed["updated_at_ms"] == original["updated_at_ms"]
    assert parsed["content_md"] == original["content_md"]

    # Plain native Google Doc export (zero frontmatter)
    plain_parsed = parse_markdown_to_note(
        "# Meeting Minutes\n\nShip v6.7.0 today.",
        fallback_note_id="gdrive_doc42",
        fallback_title="Meeting Minutes",
        fallback_updated_at_ms=1765000999000,
    )
    assert plain_parsed["note_id"] == "gdrive_doc42"
    assert plain_parsed["title"] == "Meeting Minutes"
    assert plain_parsed["pinned"] == 0
    assert "Ship v6.7.0 today." in plain_parsed["content_md"]


@pytest.mark.asyncio
async def test_google_client_401_retry_and_drive_bidirectional_notes_sync(tmp_path: Path) -> None:
    store = SettingsStore(tmp_path / "gdrive_sync.json")
    store.update(
        {
            "google_client_id": "gid",
            "google_refresh_token": "gref",
            "google_account_email": "sync@example.com",
            "google_notes_drive_sync_enabled": True,
        }
    )
    db = JarvisDatabase(tmp_path / "gdrive_sync.db")

    # Local note to push + local older note that remote should overwrite + local deleted note to trash
    db.upsert_note(
        note_id="note_local_new",
        title="Local Only Note",
        content_md="- Created on Windows",
        notebook="Work",
        tags=["local"],
        updated_at_ms=2_000_000,
    )
    db.upsert_note(
        note_id="note_conflict",
        title="Old Local Title",
        content_md="Stale local text",
        updated_at_ms=1_000_000,
    )
    db.upsert_note(
        note_id="note_to_delete",
        title="Deleted Note",
        content_md="Gone",
        updated_at_ms=1_500_000,
    )
    db.delete_note("note_to_delete", updated_at_ms=3_000_000)

    token_calls = 0
    first_drive_list_401_done = False
    uploaded_files: list[str] = []
    trashed_ids: list[str] = []

    remote_conflict_md = serialize_note_to_markdown(
        {
            "note_id": "note_conflict",
            "title": "Newer Drive Title",
            "notebook": "Inbox",
            "tags": ["drive"],
            "pinned": True,
            "updated_at_ms": 2_500_000,
            "content_md": "Updated from Google Drive!",
        }
    )

    def _drive_transport(request: httpx.Request) -> httpx.Response:
        nonlocal token_calls, first_drive_list_401_done
        url = str(request.url)
        if url == "https://oauth2.googleapis.com/token":
            token_calls += 1
            return httpx.Response(200, json={"access_token": f"tok_{token_calls}", "expires_in": 3600})

        # Simulate expired token 401 once to prove automatic refresh + retry
        if not first_drive_list_401_done and "/drive/v3/files" in url:
            first_drive_list_401_done = True
            return httpx.Response(401, json={"error": {"message": "Invalid Credentials"}})

        if request.method == "GET" and url.startswith("https://www.googleapis.com/drive/v3/files?"):
            qs = urllib.parse.parse_qs(urllib.parse.urlparse(url).query)
            q = (qs.get("q") or [""])[0]
            if GOOGLE_FOLDER_MIME in q:
                return httpx.Response(200, json={"files": [{"id": "fld_notes", "name": JARVIS_DRIVE_NOTES_FOLDER}]})
            if "'fld_notes' in parents" in q:
                return httpx.Response(
                    200,
                    json={
                        "files": [
                            {
                                "id": "rf_conflict",
                                "name": "Newer Drive Title.md",
                                "mimeType": "text/markdown",
                                "modifiedTime": "2026-01-01T12:00:00Z",
                                "appProperties": {"jarvis_note_id": "note_conflict"},
                            },
                            {
                                "id": "rf_gdoc",
                                "name": "Brainstorm Doc",
                                "mimeType": GOOGLE_DOC_MIME,
                                "modifiedTime": "2026-01-02T12:00:00Z",
                                "appProperties": {},
                            },
                            {
                                "id": "rf_deleted",
                                "name": "Deleted Note.md",
                                "mimeType": "text/markdown",
                                "modifiedTime": "2025-01-01T00:00:00Z",
                                "appProperties": {"jarvis_note_id": "note_to_delete"},
                            },
                        ]
                    },
                )
        if request.method == "GET" and "/drive/v3/files/rf_conflict" in url:
            return httpx.Response(200, text=remote_conflict_md)
        if request.method == "GET" and "/drive/v3/files/rf_gdoc/export" in url:
            return httpx.Response(200, text="Ideas from native Google Doc!")
        if request.method == "GET" and "/drive/v3/files/rf_deleted" in url:
            return httpx.Response(
                200,
                text=serialize_note_to_markdown(
                    {"note_id": "note_to_delete", "title": "Deleted Note", "updated_at_ms": 1_500_000, "content_md": "Gone"}
                ),
            )
        if request.method == "PATCH" and "/drive/v3/files/rf_deleted" in url:
            body = json.loads(request.content.decode("utf-8"))
            if body.get("trashed"):
                trashed_ids.append("rf_deleted")
            return httpx.Response(200, json={"id": "rf_deleted"})
        if request.method == "PATCH" and "/drive/v3/files/rf_gdoc" in url:
            return httpx.Response(200, json={"id": "rf_gdoc"})
        if request.method == "POST" and "upload/drive/v3/files" in url:
            uploaded_files.append(request.content.decode("utf-8", errors="replace"))
            return httpx.Response(200, json={"id": "rf_uploaded_1", "name": "Local Only Note.md"})
        return httpx.Response(404, json={"error": {"message": f"Unhandled {request.method} {url}"}})

    async with httpx.AsyncClient(transport=httpx.MockTransport(_drive_transport)) as mock_http:
        gclient = GoogleWorkspaceClient(store, http_client=mock_http)
        syncer = GoogleDriveNotesSync(gclient, db, store)
        result = await syncer.sync_all()

    assert token_calls == 2  # initial fetch + 401 refresh retry
    assert result["ok"] is True
    assert result["pushed"] == 1
    assert result["pulled"] == 2  # rf_conflict (newer) + rf_gdoc (native Google Doc)
    assert result["trashed"] == 1  # rf_deleted trashed via tombstone
    assert trashed_ids == ["rf_deleted"]
    assert any("note_local_new" in u for u in uploaded_files)

    updated_conflict = db.get_note("note_conflict")
    assert updated_conflict is not None
    assert updated_conflict["title"] == "Newer Drive Title"
    assert updated_conflict["content_md"] == "Updated from Google Drive!"

    imported_gdoc = db.get_note("gdrive_rf_gdoc")
    assert imported_gdoc is not None
    assert imported_gdoc["title"] == "Brainstorm Doc"
    assert "Ideas from native Google Doc!" in imported_gdoc["content_md"]
    db.close()


def test_tool_specs_dynamic_filtering_persona_and_safety(tmp_path: Path) -> None:
    store = SettingsStore(tmp_path / "filter_settings.json")
    db = JarvisDatabase(tmp_path / "filter.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    rt = app.state.runtime

    reg_names = set(rt.registry.names())
    for name in GOOGLE_WORKSPACE_TOOL_NAMES:
        assert name in reg_names, f"Missing registered tool {name}"
    for name in SPOTIFY_TOOL_NAMES:
        assert name in reg_names, f"Missing registered tool {name}"
    assert len(GOOGLE_WORKSPACE_TOOL_NAMES) == 9
    assert len(SPOTIFY_TOOL_NAMES) == 2

    all_specs = rt.registry.specs()

    # 1) Disconnected: ZERO google_* or spotify_* tools exposed, ZERO persona overhead!
    disconn_specs = [sp.name for sp in filter_active_tool_specs(all_specs, store.current, phone_linked=False)]
    assert not any(n.startswith("google_") for n in disconn_specs)
    assert not any(n.startswith("spotify_") for n in disconn_specs)
    prompt_off = build_system_prompt(store.current, "CPU 5%", "Not connected.", [], [])
    assert "google_gmail" not in prompt_off
    assert "spotify_control" not in prompt_off

    # 2) Connected Google only
    store.update({"google_client_id": "gid", "google_refresh_token": "gref", "google_account_email": "a@example.com"})
    g_only = [sp.name for sp in filter_active_tool_specs(all_specs, store.current, phone_linked=False)]
    assert all(n in g_only for n in GOOGLE_WORKSPACE_TOOL_NAMES)
    assert not any(n.startswith("spotify_") for n in g_only)
    prompt_g = build_system_prompt(store.current, "CPU 5%", "Not connected.", [], [])
    assert "google_gmail" in prompt_g
    assert "spotify_control" not in prompt_g

    # 3) Connected Google + Spotify
    store.update({"spotify_client_id": "spid", "spotify_refresh_token": "spref", "spotify_account_name": "Listener"})
    both = [sp.name for sp in filter_active_tool_specs(all_specs, store.current, phone_linked=False)]
    assert all(n in both for n in GOOGLE_WORKSPACE_TOOL_NAMES)
    assert all(n in both for n in SPOTIFY_TOOL_NAMES)
    prompt_both = build_system_prompt(store.current, "CPU 5%", "Not connected.", [], [])
    assert "google_gmail" in prompt_both
    assert "spotify_control" in prompt_both

    # 4) SENSITIVE safety rails across all 7 sensitive integration actions vs SAFE read actions
    sensitive_cases = [
        ("google_gmail", {"action": "send", "to": "a@example.com", "subject": "Hi"}),
        ("google_gmail", {"action": "reply", "message_id": "m1", "body": "OK"}),
        ("google_gmail", {"action": "trash", "message_id": "m1"}),
        ("google_calendar", {"action": "delete_event", "event_id": "e1"}),
        ("google_drive", {"action": "trash_file", "file_id": "f1"}),
        ("google_tasks", {"action": "delete_task", "task_id": "t1"}),
        ("google_keep", {"action": "delete", "note_id": "k1"}),
    ]
    for tname, targs in sensitive_cases:
        tool = rt.registry.get(tname)
        assert tool is not None
        risk, needs_confirm, summary = assess_tool_safety(tname, targs, safety_mode="AUTONOMOUS", tool=tool)
        assert risk == RiskLevel.SENSITIVE, f"{tname} {targs} must be SENSITIVE"
        assert needs_confirm is True
        assert summary
        t_confirm, _ = tool.requires_confirmation(targs, "AUTONOMOUS")
        assert t_confirm is True

    safe_cases = [
        ("google_gmail", {"action": "list"}),
        ("google_gmail", {"action": "draft", "to": "a@example.com", "subject": "Draft"}),
        ("google_calendar", {"action": "list_events"}),
        ("google_drive", {"action": "sync_notes"}),
        ("google_tasks", {"action": "list_tasks"}),
        ("google_keep", {"action": "export_note"}),
        ("spotify_control", {"action": "play", "query": "Daft Punk"}),
        ("spotify_library", {"action": "search", "query": "Daft Punk"}),
    ]
    for tname, targs in safe_cases:
        tool = rt.registry.get(tname)
        assert tool is not None
        risk, needs_confirm, _ = assess_tool_safety(tname, targs, safety_mode="AUTONOMOUS", tool=tool)
        assert risk == RiskLevel.SAFE
        assert needs_confirm is False

    db.close()


@pytest.mark.asyncio
async def test_google_keep_personal_bridge_and_enterprise_mode(tmp_path: Path) -> None:
    store = SettingsStore(tmp_path / "keep.json")
    store.update(
        {
            "google_client_id": "gid",
            "google_refresh_token": "gref",
            "google_workspace_enterprise_keep": False,
        }
    )
    db = JarvisDatabase(tmp_path / "keep.db")
    note = db.upsert_note(None, "Shopping List", "- Milk\n- Coffee beans")

    copied_texts: list[str] = []
    opened_urls: list[str] = []

    def _keep_transport(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        if url == "https://oauth2.googleapis.com/token":
            return httpx.Response(200, json={"access_token": "keep-tok", "expires_in": 3600})
        if url.startswith("https://keep.googleapis.com/v1/notes"):
            return httpx.Response(
                200,
                json={"notes": [{"name": "notes/k1", "title": "Enterprise Note", "body": {"text": {"text": "Hello"}}}]},
            )
        return httpx.Response(404)

    async with httpx.AsyncClient(transport=httpx.MockTransport(_keep_transport)) as mock_http:
        gclient = GoogleWorkspaceClient(store, http_client=mock_http)
        tool = GoogleKeepTool(
            gclient,
            copy_clipboard_fn=lambda txt: (copied_texts.append(txt) or True),
            open_url_fn=lambda url: (opened_urls.append(url) or True),
        )
        ctx = ToolContext(settings_store=store, db=db, gemini_factory=lambda: None, phone_hub=None)

        # 1) export_note works on personal Gmail
        res_exp = await tool.execute({"action": "export_note", "note_id": note["note_id"]}, ctx)
        assert res_exp.success is True
        assert copied_texts and "Shopping List" in copied_texts[0] and "Coffee beans" in copied_texts[0]
        assert opened_urls == [KEEP_WEB_URL]

        # 2) Personal account calling list returns clear helpful guidance pointing to Drive Notes Sync & export_note
        res_personal = await tool.execute({"action": "list"}, ctx)
        assert res_personal.success is False
        assert "Google Drive" in res_personal.output
        assert "export_note" in res_personal.output

        # 3) Enterprise Keep toggled ON -> calls official keep.googleapis.com/v1/notes
        store.update({"google_workspace_enterprise_keep": True})
        res_ent = await tool.execute({"action": "list"}, ctx)
        assert res_ent.success is True
        assert "Enterprise Note" in res_ent.output

    db.close()


@pytest.mark.asyncio
async def test_spotify_token_rotation_premium_fallback_and_library(tmp_path: Path) -> None:
    store = SettingsStore(tmp_path / "sp.json")
    store.update(
        {
            "spotify_client_id": "sp-cid-1",
            "spotify_refresh_token": "sp-ref-old",
            "spotify_account_name": "FreeUser",
            "spotify_product_tier": "free",
        }
    )
    rotated_called = False

    async def _on_rot() -> None:
        nonlocal rotated_called
        rotated_called = True

    opened_urls: list[str] = []

    def _sp_transport(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        if url == "https://accounts.spotify.com/api/token":
            body = urllib.parse.parse_qs(request.content.decode("utf-8"))
            assert "client_secret" not in body
            return httpx.Response(
                200,
                json={"access_token": "sp-acc-1", "refresh_token": "sp-ref-rotated", "expires_in": 3600},
            )
        if url.startswith("https://api.spotify.com/v1/search"):
            return httpx.Response(
                200,
                json={
                    "tracks": {
                        "items": [
                            {
                                "id": "trk123",
                                "name": "Instant Crush",
                                "uri": "spotify:track:trk123",
                                "duration_ms": 337000,
                                "artists": [{"name": "Daft Punk"}],
                                "album": {"name": "Random Access Memories"},
                                "external_urls": {"spotify": "https://open.spotify.com/track/trk123"},
                            }
                        ]
                    }
                },
            )
        if url.startswith("https://api.spotify.com/v1/me/player/play"):
            return httpx.Response(
                403,
                json={"error": {"status": 403, "message": "Player command failed: Premium required", "reason": "PREMIUM_REQUIRED"}},
            )
        if url.startswith("https://api.spotify.com/v1/me/playlists"):
            return httpx.Response(
                200,
                json={"items": [{"id": "pl1", "name": "Focus Mix", "uri": "spotify:playlist:pl1", "tracks": {"total": 24}}]},
            )
        return httpx.Response(404)

    async with httpx.AsyncClient(transport=httpx.MockTransport(_sp_transport)) as mock_http:
        sp_client = SpotifyClient(store, http_client=mock_http, on_token_rotated=_on_rot)
        ctrl = SpotifyControlTool(sp_client, open_url_fn=lambda u: (opened_urls.append(u) or True))
        lib = SpotifyLibraryTool(sp_client)
        ctx = ToolContext(settings_store=store, db=None, gemini_factory=lambda: None, phone_hub=None)

        # Free tier play hits 403 PREMIUM_REQUIRED -> automatically opens open.spotify.com URL!
        res_play = await ctrl.execute({"action": "play", "query": "Instant Crush"}, ctx)
        assert res_play.success is True
        assert res_play.data and res_play.data.get("premium_fallback") is True
        assert opened_urls == ["https://open.spotify.com/track/trk123"]
        assert store.current.spotify_refresh_token == "sp-ref-rotated"
        assert rotated_called is True

        # Library playlists works cleanly using cached access token
        res_pl = await lib.execute({"action": "playlists"}, ctx)
        assert res_pl.success is True
        assert "Focus Mix" in res_pl.output

    assert spotify_uri_to_web_url("spotify:album:abc99") == "https://open.spotify.com/album/abc99"


def test_integrations_fastapi_endpoints(tmp_path: Path) -> None:
    store = SettingsStore(tmp_path / "api_int.json")
    db = JarvisDatabase(tmp_path / "api_int.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)

    with TestClient(app) as client:
        # 1) Initial status
        r_status = client.get("/api/integrations/status")
        assert r_status.status_code == 200
        body = r_status.json()
        assert body["ok"] is True
        assert body["google"]["connected"] is False
        assert body["spotify"]["connected"] is False
        assert body["spotify"]["redirect_uri"] == "http://127.0.0.1:48765/oauth/spotify/callback"

        # 2) Connect without client_id returns friendly ok=False message
        r_gc = client.post("/api/integrations/google/connect", json={})
        assert r_gc.status_code == 200
        assert r_gc.json()["ok"] is False

        r_sc = client.post("/api/integrations/spotify/connect", json={})
        assert r_sc.status_code == 200
        assert r_sc.json()["ok"] is False

        # 3) Disconnect endpoints clear refresh tokens & emails/names cleanly
        store.update(
            {
                "google_client_id": "gid-1",
                "google_refresh_token": "gref-1",
                "google_account_email": "me@example.com",
                "spotify_client_id": "spid-1",
                "spotify_refresh_token": "spref-1",
                "spotify_account_name": "Me",
                "spotify_product_tier": "premium",
            }
        )
        r_st2 = client.get("/api/integrations/status").json()
        assert r_st2["google"]["connected"] is True
        assert r_st2["google"]["email"] == "me@example.com"
        assert r_st2["spotify"]["connected"] is True
        assert r_st2["spotify"]["product_tier"] == "premium"

        r_gd = client.post("/api/integrations/google/disconnect")
        assert r_gd.status_code == 200
        assert r_gd.json()["google"]["connected"] is False
        assert store.current.google_refresh_token == ""

        r_sd = client.post("/api/integrations/spotify/disconnect")
        assert r_sd.status_code == 200
        assert r_sd.json()["spotify"]["connected"] is False
        assert store.current.spotify_refresh_token == ""

        # 4) Sync-notes while disconnected returns clean error payload
        r_sync = client.post("/api/integrations/google/sync-notes")
        assert r_sync.status_code == 200
        assert r_sync.json()["ok"] is False

        # 5) POST /api/integrations/test while disconnected returns clean skipped checks
        r_test = client.post("/api/integrations/test")
        assert r_test.status_code == 200
        tb = r_test.json()
        assert tb["ok"] is False
        assert "summary" in tb and isinstance(tb["checks"], list) and len(tb["checks"]) == 2
        assert all(c["status"] == "skipped" for c in tb["checks"])


def test_v671_gemini_live_curated_tools_include_all_11_integrations(tmp_path: Path) -> None:
    from jarvis_win.audio.gemini_live import CURATED_LIVE_TOOL_NAMES, MAX_LIVE_TOOLS, select_live_tools

    assert MAX_LIVE_TOOLS == 57
    expected_11 = (
        "google_docs",
        "google_drive",
        "google_gmail",
        "google_calendar",
        "google_sheets",
        "google_slides",
        "google_tasks",
        "google_contacts",
        "google_keep",
        "spotify_control",
        "spotify_library",
    )
    for tname in expected_11:
        assert tname in CURATED_LIVE_TOOL_NAMES, f"{tname} missing from CURATED_LIVE_TOOL_NAMES"
    assert len(CURATED_LIVE_TOOL_NAMES) == 57

    store = SettingsStore(tmp_path / "live11.json")
    db = JarvisDatabase(tmp_path / "live11.db")
    app = create_app(settings_store=store, db=db, enable_hardware=False)
    all_specs = app.state.runtime.registry.specs()

    # Disconnected: filter_active_tool_specs excludes Google/Spotify so Live sends 0 of them
    dis_live = [sp.name for sp in select_live_tools(filter_active_tool_specs(all_specs, store.current, phone_linked=False))]
    assert not any(n in dis_live for n in expected_11)

    # Connected: ALL 11 Google Workspace & Spotify tools MUST be exposed to Gemini Live!
    store.update(
        {
            "google_client_id": "gid",
            "google_refresh_token": "gref",
            "google_account_email": "live@example.com",
            "spotify_client_id": "spid",
            "spotify_refresh_token": "spref",
        }
    )
    conn_live = [sp.name for sp in select_live_tools(filter_active_tool_specs(all_specs, store.current, phone_linked=False))]
    assert len(conn_live) <= MAX_LIVE_TOOLS
    for tname in expected_11:
        assert tname in conn_live, f"{tname} was dropped from Gemini Live tools when connected!"

    # Persona guidance instructs direct google_docs API usage without hunting for app on screen
    prompt = build_system_prompt(store.current, "CPU 5%", "Not connected.", [], [])
    assert "google_docs(action='create'|'append'" in prompt
    assert "NEVER hunt for" in prompt
    db.close()


@pytest.mark.asyncio
async def test_v671_google_docs_sheets_calendar_gmail_slides_tasks_upgrades(tmp_path: Path) -> None:
    import re
    from jarvis_win.tools.google_workspace import (
        GoogleCalendarTool,
        GoogleDocsTool,
        GoogleGmailTool,
        GoogleSheetsTool,
        GoogleSlidesTool,
        GoogleTasksTool,
        _build_calendar_event_times,
        _build_calendar_time_obj,
    )

    store = SettingsStore(tmp_path / "g_v671.json")
    store.update(
        {
            "google_client_id": "gid",
            "google_refresh_token": "gref",
            "google_account_email": "tester@example.com",
        }
    )
    ctx = ToolContext(settings_store=store, db=None, gemini_factory=lambda: None, phone_hub=None)

    # 1) Timezone-safe Calendar builder + auto-default end (+1h / +1 day)
    t_naive = _build_calendar_time_obj("2026-06-15T14:30:00")
    assert "dateTime" in t_naive
    assert re.search(r"(?:Z|[+-]\d{2}:\d{2})$", t_naive["dateTime"]), f"Missing TZ offset: {t_naive}"

    st_dt, en_dt = _build_calendar_event_times("2026-06-15T14:30:00", None)
    assert st_dt["dateTime"].startswith("2026-06-15T14:30:00")
    assert en_dt["dateTime"].startswith("2026-06-15T15:30:00")

    st_day, en_day = _build_calendar_event_times("2026-06-15", None)
    assert st_day == {"date": "2026-06-15"}
    assert en_day == {"date": "2026-06-16"}

    calls: list[tuple[str, str, Any]] = []
    fail_next_doc_batch = False

    def _ws_handler(request: httpx.Request) -> httpx.Response:
        nonlocal fail_next_doc_batch
        url = str(request.url)
        body_obj = None
        if request.content:
            try:
                body_obj = json.loads(request.content.decode("utf-8"))
            except Exception:
                body_obj = request.content.decode("utf-8", errors="ignore")
        calls.append((request.method, url, body_obj))

        if url == "https://oauth2.googleapis.com/token":
            return httpx.Response(200, json={"access_token": "tok-v671", "expires_in": 3600})

        # Drive search / list
        if request.method == "GET" and url.startswith("https://www.googleapis.com/drive/v3/files"):
            q = (urllib.parse.parse_qs(urllib.parse.urlparse(url).query).get("q") or [""])[0]
            if "application/vnd.google-apps.document" in q:
                if "Missing Doc" in q:
                    return httpx.Response(200, json={"files": []})
                return httpx.Response(
                    200,
                    json={
                        "files": [
                            {"id": "doc_1", "name": "Project Notes", "mimeType": GOOGLE_DOC_MIME, "modifiedTime": "2026-06-01T10:00:00Z"}
                        ]
                    },
                )
            if "application/vnd.google-apps.spreadsheet" in q:
                return httpx.Response(
                    200,
                    json={"files": [{"id": "sh_de_1", "name": "Budget DE", "mimeType": "application/vnd.google-apps.spreadsheet"}]},
                )
            if "application/vnd.google-apps.presentation" in q:
                return httpx.Response(
                    200,
                    json={"files": [{"id": "sl_1", "name": "Pitch Deck", "mimeType": "application/vnd.google-apps.presentation"}]},
                )

        # Docs API
        if request.method == "POST" and url == "https://docs.googleapis.com/v1/documents":
            return httpx.Response(200, json={"documentId": "doc_new_1", "title": (body_obj or {}).get("title", "Untitled")})
        if request.method == "POST" and ":batchUpdate" in url and "docs.googleapis.com" in url:
            if fail_next_doc_batch:
                fail_next_doc_batch = False
                return httpx.Response(400, json={"error": {"message": "Invalid insertText index"}})
            return httpx.Response(200, json={"documentId": "doc_1", "replies": [{}]})
        if request.method == "GET" and url.startswith("https://docs.googleapis.com/v1/documents/doc_1"):
            return httpx.Response(
                200,
                json={
                    "documentId": "doc_1",
                    "title": "Project Notes",
                    "body": {"content": [{"endIndex": 15, "paragraph": {"elements": [{"textRun": {"content": "Existing text\n"}}]}}]},
                },
            )

        # Sheets API (German Tabellenblatt1 -> Sheet1! fails 400, locale-agnostic A1 succeeds!)
        if "sheets.googleapis.com/v4/spreadsheets/sh_de_1/values/" in url:
            if "Sheet1!" in url:
                return httpx.Response(400, json={"error": {"message": "Unable to parse range: Sheet1!A1"}})
            if request.method == "GET":
                return httpx.Response(200, json={"range": "Tabellenblatt1!A1:B2", "values": [["Item", "Cost"], ["Coffee", "5"]]})
            if request.method == "POST" and ":append" in url:
                return httpx.Response(200, json={"updates": {"updatedRange": "Tabellenblatt1!A3:B3"}})
            if request.method == "PUT":
                return httpx.Response(200, json={"updatedCells": 2, "updatedRange": "Tabellenblatt1!A1:B1"})

        # Slides API
        if request.method == "GET" and url.startswith("https://slides.googleapis.com/v1/presentations/sl_1"):
            return httpx.Response(200, json={"presentationId": "sl_1", "title": "Pitch Deck", "slides": []})
        if request.method == "POST" and "slides.googleapis.com/v1/presentations/sl_1:batchUpdate" in url:
            return httpx.Response(200, json={"presentationId": "sl_1", "replies": []})

        # Gmail API
        if request.method == "GET" and url.startswith("https://gmail.googleapis.com/gmail/v1/users/me/messages?"):
            return httpx.Response(200, json={"messages": [{"id": "gm_42"}]})
        if request.method == "GET" and "/messages/gm_42" in url:
            return httpx.Response(
                200,
                json={
                    "id": "gm_42",
                    "threadId": "th_42",
                    "snippet": "Invoice attached",
                    "payload": {
                        "headers": [
                            {"name": "From", "value": "billing@example.com"},
                            {"name": "Subject", "value": "Invoice #42"},
                        ]
                    },
                },
            )
        if request.method == "POST" and "/messages/gm_42/modify" in url:
            return httpx.Response(200, json={"id": "gm_42"})
        if request.method == "POST" and "/messages/gm_42/trash" in url:
            return httpx.Response(200, json={"id": "gm_42"})
        if request.method == "POST" and "/messages/send" in url:
            return httpx.Response(200, json={"id": "gm_reply_1", "threadId": "th_42"})

        # Calendar API
        if request.method == "GET" and "/calendars/primary/events" in url:
            return httpx.Response(200, json={"items": [{"id": "ev_99", "summary": "Design Review"}]})
        if request.method == "POST" and "/calendars/primary/events" in url:
            return httpx.Response(200, json={"id": "ev_new_1", "summary": (body_obj or {}).get("summary")})
        if request.method == "PATCH" and "/calendars/primary/events/ev_99" in url:
            return httpx.Response(200, json={"id": "ev_99", "summary": (body_obj or {}).get("summary", "Design Review")})
        if request.method == "DELETE" and "/calendars/primary/events/ev_99" in url:
            return httpx.Response(204)

        # Tasks API
        if request.method == "GET" and "/tasks/v1/lists/@default/tasks" in url:
            return httpx.Response(200, json={"items": [{"id": "tsk_7", "title": "Buy Milk", "status": "needsAction"}]})
        if request.method == "PATCH" and "/tasks/v1/lists/@default/tasks/tsk_7" in url:
            return httpx.Response(200, json={"id": "tsk_7", "title": "Buy Milk", "status": "completed"})
        if request.method == "DELETE" and "/tasks/v1/lists/@default/tasks/tsk_7" in url:
            return httpx.Response(204)

        return httpx.Response(404, json={"error": {"message": f"Unhandled {request.method} {url}"}})

    async with httpx.AsyncClient(transport=httpx.MockTransport(_ws_handler)) as mock_http:
        gclient = GoogleWorkspaceClient(store, http_client=mock_http)
        docs = GoogleDocsTool(gclient, read_clipboard_fn=lambda: "Clipboard snippet line\nMore details")
        sheets = GoogleSheetsTool(gclient)
        slides = GoogleSlidesTool(gclient)
        gmail = GoogleGmailTool(gclient)
        cal = GoogleCalendarTool(gclient)
        tasks = GoogleTasksTool(gclient)

        # Docs: list, read by title, create checks batchUpdate error, append by title, auto-create on append, clipboard source
        r_list = await docs.execute({"action": "list"}, ctx)
        assert r_list.success is True and "Project Notes" in r_list.output

        r_read = await docs.execute({"action": "read", "title": "Project Notes"}, ctx)
        assert r_read.success is True and "Existing text" in r_read.output

        fail_next_doc_batch = True
        r_create_fail = await docs.execute({"action": "create", "title": "Bad Batch", "content": "Hello"}, ctx)
        assert r_create_fail.success is False and "Invalid insertText" in r_create_fail.output

        r_app_existing = await docs.execute({"action": "append", "title": "Project Notes", "content": "New bullet"}, ctx)
        assert r_app_existing.success is True and "Appended" in r_app_existing.output

        r_app_autocreate = await docs.execute({"action": "append", "title": "Missing Doc", "content": "Brand new text"}, ctx)
        assert r_app_autocreate.success is True and r_app_autocreate.data and r_app_autocreate.data.get("auto_created") is True

        r_app_clip = await docs.execute({"action": "append", "source": "clipboard"}, ctx)
        assert r_app_clip.success is True and r_app_clip.data and r_app_clip.data.get("title") == "Clipboard snippet line"

        # Sheets: title auto-resolution + locale-agnostic A1 default range + Sheet1! 400 fallback
        r_sh_read = await sheets.execute({"action": "read", "title": "Budget DE"}, ctx)
        assert r_sh_read.success is True and "Coffee" in r_sh_read.output

        r_sh_app = await sheets.execute({"action": "append_row", "title": "Budget DE", "values_json": '["Tea", 3]'}, ctx)
        assert r_sh_app.success is True
        assert any("/values/A1:append" in u for m, u, _ in calls if m == "POST")

        r_sh_upd = await sheets.execute({"action": "update_range", "title": "Budget DE", "values_json": '[["A","B"]]'}, ctx)
        assert r_sh_upd.success is True
        assert any(u.endswith("/values/A1?valueInputOption=USER_ENTERED") for m, u, _ in calls if m == "PUT")

        r_sh_de_fb = await sheets.execute(
            {"action": "append_row", "spreadsheet_id": "sh_de_1", "range": "Sheet1!A1", "values_json": '["Cake", 4]'},
            ctx,
        )
        assert r_sh_de_fb.success is True

        # Slides: presentation_title auto-resolution on read & add_slide
        r_sl_read = await slides.execute({"action": "read", "presentation_title": "Pitch Deck"}, ctx)
        assert r_sl_read.success is True and "Pitch Deck" in r_sl_read.output
        r_sl_add = await slides.execute(
            {"action": "add_slide", "presentation_title": "Pitch Deck", "title": "Q4 Plan", "body": "Ship v6.7.1"}, ctx
        )
        assert r_sl_add.success is True and r_sl_add.data and r_sl_add.data.get("presentation_id") == "sl_1"

        # Gmail: auto-resolve message_id from query on read, reply, mark_read, archive, trash
        for act_args in (
            {"action": "read", "query": "invoice"},
            {"action": "reply", "query": "invoice", "body": "Paid!"},
            {"action": "mark_read", "query": "invoice"},
            {"action": "archive", "query": "invoice"},
            {"action": "trash", "query": "invoice"},
        ):
            r_gm = await gmail.execute(act_args, ctx)
            assert r_gm.success is True, f"Gmail {act_args} failed: {r_gm.output}"

        # Calendar: create_event with naive time & no end, plus update_event/delete_event by query/summary
        r_cal_cr = await cal.execute({"action": "create_event", "summary": "Sync", "start": "2026-06-20T09:00:00"}, ctx)
        assert r_cal_cr.success is True
        r_cal_up = await cal.execute({"action": "update_event", "query": "Design Review", "location": "Room 2"}, ctx)
        assert r_cal_up.success is True and r_cal_up.data and r_cal_up.data.get("event_id") == "ev_99"
        r_cal_del = await cal.execute({"action": "delete_event", "summary": "Design Review"}, ctx)
        assert r_cal_del.success is True and r_cal_del.data and r_cal_del.data.get("event_id") == "ev_99"

        # Tasks: complete_task & delete_task by title
        r_tk_done = await tasks.execute({"action": "complete_task", "title": "Buy Milk"}, ctx)
        assert r_tk_done.success is True and r_tk_done.data and r_tk_done.data.get("task_id") == "tsk_7"
        r_tk_del = await tasks.execute({"action": "delete_task", "title": "Buy Milk"}, ctx)
        assert r_tk_del.success is True and r_tk_del.data and r_tk_del.data.get("task_id") == "tsk_7"


@pytest.mark.asyncio
async def test_v671_spotify_2026_endpoints_fallbacks_and_name_resolution(tmp_path: Path) -> None:
    store = SettingsStore(tmp_path / "sp_2026.json")
    store.update(
        {
            "spotify_client_id": "sp-cid-2026",
            "spotify_refresh_token": "sp-ref-2026",
            "spotify_account_name": "DevModeUser",
            "spotify_product_tier": "",
        }
    )
    ctx = ToolContext(settings_store=store, db=None, gemini_factory=lambda: None, phone_hub=None)

    seen_calls: list[tuple[str, str]] = []
    use_legacy_fallback = False

    def _sp2026_handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        seen_calls.append((request.method, url))
        if url == "https://accounts.spotify.com/api/token":
            return httpx.Response(200, json={"access_token": "sp-tok-2026", "expires_in": 3600})
        if request.method == "GET" and url == "https://api.spotify.com/v1/me":
            return httpx.Response(200, json={"id": "user42", "display_name": "DevModeUser"})
        if request.method == "GET" and url.startswith("https://api.spotify.com/v1/me/playlists"):
            return httpx.Response(
                200,
                json={
                    "items": [
                        {
                            "id": "pl_2026",
                            "name": "Coding Flow",
                            "uri": "spotify:playlist:pl_2026",
                            "items": {"total": 17},
                        }
                    ]
                },
            )
        # create_playlist: POST /v1/me/playlists primary vs POST /v1/users/{id}/playlists fallback
        if request.method == "POST" and url == "https://api.spotify.com/v1/me/playlists":
            if use_legacy_fallback:
                return httpx.Response(404, json={"error": {"status": 404, "message": "Not Found"}})
            return httpx.Response(201, json={"id": "pl_created_new", "name": "Late Night", "uri": "spotify:playlist:pl_created_new"})
        if request.method == "POST" and url == "https://api.spotify.com/v1/users/user42/playlists":
            return httpx.Response(201, json={"id": "pl_created_legacy", "name": "Late Night Legacy", "uri": "spotify:playlist:pl_created_legacy"})

        # get_playlist_tracks: GET /playlists/{id}/items primary vs /tracks fallback
        if request.method == "GET" and "/playlists/pl_2026/items" in url:
            if use_legacy_fallback:
                return httpx.Response(404, json={"error": {"status": 404, "message": "Not Found"}})
            return httpx.Response(
                200,
                json={
                    "items": [
                        {
                            "item": {
                                "id": "t1",
                                "name": "Veridis Quo",
                                "uri": "spotify:track:t1",
                                "duration_ms": 344000,
                                "artists": [{"name": "Daft Punk"}],
                            }
                        }
                    ]
                },
            )
        if request.method == "GET" and "/playlists/pl_2026/tracks" in url:
            return httpx.Response(
                200,
                json={
                    "items": [
                        {
                            "track": {
                                "id": "t2",
                                "name": "Voyager",
                                "uri": "spotify:track:t2",
                                "duration_ms": 227000,
                                "artists": [{"name": "Daft Punk"}],
                            }
                        }
                    ]
                },
            )

        # add_tracks_to_playlist: POST /playlists/{id}/items primary vs /tracks fallback
        if request.method == "POST" and "/playlists/pl_2026/items" in url:
            if use_legacy_fallback:
                return httpx.Response(405, json={"error": {"status": 405, "message": "Method Not Allowed"}})
            return httpx.Response(201, json={"snapshot_id": "snap_2026"})
        if request.method == "POST" and "/playlists/pl_2026/tracks" in url:
            return httpx.Response(201, json={"snapshot_id": "snap_legacy"})

        # save_tracks: PUT /me/library?uris=spotify:track:... primary vs PUT /me/tracks fallback
        if request.method == "PUT" and url.startswith("https://api.spotify.com/v1/me/library"):
            qs = urllib.parse.parse_qs(urllib.parse.urlparse(url).query)
            assert qs["uris"] == ["spotify:track:trk77"]
            if use_legacy_fallback:
                return httpx.Response(404, json={"error": {"status": 404, "message": "Not Found"}})
            return httpx.Response(200)
        if request.method == "PUT" and url.startswith("https://api.spotify.com/v1/me/tracks"):
            qs = urllib.parse.parse_qs(urllib.parse.urlparse(url).query)
            assert qs["ids"] == ["trk77"]
            return httpx.Response(200)

        return httpx.Response(404, json={"error": {"status": 404, "message": f"Unhandled {request.method} {url}"}})

    async with httpx.AsyncClient(transport=httpx.MockTransport(_sp2026_handler)) as mock_http:
        sp = SpotifyClient(store, http_client=mock_http)
        lib = SpotifyLibraryTool(sp)

        # 1) 2026 Dev Mode primary endpoints + `items.total` + `name` playlist resolution
        r_pls = await lib.execute({"action": "playlists"}, ctx)
        assert r_pls.success is True and "(17 tracks)" in r_pls.output

        r_cr = await lib.execute({"action": "create_playlist", "name": "Late Night"}, ctx)
        assert r_cr.success is True and r_cr.data and r_cr.data.get("playlist_id") == "pl_created_new"

        r_pt = await lib.execute({"action": "playlist_tracks", "name": "Coding Flow"}, ctx)
        assert r_pt.success is True and "Veridis Quo" in r_pt.output

        r_add = await lib.execute({"action": "add_to_playlist", "name": "Coding Flow", "track_uri": "trk77"}, ctx)
        assert r_add.success is True and "Coding Flow" in r_add.output

        r_save = await lib.execute({"action": "save_track", "track_uri": "trk77"}, ctx)
        assert r_save.success is True

        # 2) Automatic fallback on 404/405 to legacy endpoints
        use_legacy_fallback = True
        r_cr2 = await lib.execute({"action": "create_playlist", "name": "Late Night Legacy"}, ctx)
        assert r_cr2.success is True and r_cr2.data and r_cr2.data.get("playlist_id") == "pl_created_legacy"

        r_pt2 = await lib.execute({"action": "playlist_tracks", "name": "Coding Flow"}, ctx)
        assert r_pt2.success is True and "Voyager" in r_pt2.output

        r_add2 = await lib.execute({"action": "add_to_playlist", "name": "Coding Flow", "track_uri": "trk77"}, ctx)
        assert r_add2.success is True

        r_save2 = await lib.execute({"action": "save_track", "track_uri": "trk77"}, ctx)
        assert r_save2.success is True


@pytest.mark.asyncio
async def test_v671_health_checks_and_integrations_test_endpoint(tmp_path: Path) -> None:
    store = SettingsStore(tmp_path / "hc.json")
    store.update(
        {
            "google_client_id": "gid",
            "google_refresh_token": "gref",
            "google_account_email": "hc@example.com",
            "spotify_client_id": "spid",
            "spotify_refresh_token": "spref",
            "spotify_account_name": "HCUser",
        }
    )

    def _hc_handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        if url == "https://oauth2.googleapis.com/token":
            return httpx.Response(200, json={"access_token": "g-acc-hc", "expires_in": 3600})
        if url == "https://gmail.googleapis.com/gmail/v1/users/me/profile":
            return httpx.Response(200, json={"emailAddress": "hc@example.com", "messagesTotal": 12})
        if url.startswith("https://www.googleapis.com/calendar/v3/users/me/calendarList"):
            return httpx.Response(200, json={"items": [{"id": "primary"}]})
        if url.startswith("https://www.googleapis.com/drive/v3/files"):
            q = (urllib.parse.parse_qs(urllib.parse.urlparse(url).query).get("q") or [""])[0]
            if "document" in q:
                return httpx.Response(200, json={"files": [{"id": "doc_hc_1", "name": "Welcome Doc"}]})
            return httpx.Response(200, json={"files": []})
        if url.startswith("https://docs.googleapis.com/v1/documents/doc_hc_1"):
            return httpx.Response(200, json={"documentId": "doc_hc_1", "title": "Welcome Doc"})
        # Sheets returns 404 on dummy probe -> proves Sheets API is enabled!
        if url.startswith("https://sheets.googleapis.com/v4/spreadsheets/jarvis_health_probe"):
            return httpx.Response(404, json={"error": {"message": "Requested entity was not found."}})
        # Slides returns 403 SERVICE_DISABLED -> proves disabled API detection!
        if url.startswith("https://slides.googleapis.com/v1/presentations/jarvis_health_probe"):
            return httpx.Response(
                403,
                json={
                    "error": {
                        "message": "Google Slides API has not been used in project before or it is disabled.",
                        "details": [{"reason": "SERVICE_DISABLED"}],
                    }
                },
            )
        if url.startswith("https://tasks.googleapis.com/tasks/v1/users/@me/lists"):
            return httpx.Response(200, json={"items": [{"id": "@default"}]})
        if url.startswith("https://people.googleapis.com/v1/people/me/connections"):
            return httpx.Response(200, json={"connections": []})

        # Spotify endpoints
        if url == "https://accounts.spotify.com/api/token":
            return httpx.Response(200, json={"access_token": "sp-acc-hc", "expires_in": 3600})
        if url == "https://api.spotify.com/v1/me":
            return httpx.Response(200, json={"id": "u1", "display_name": "HCUser"})
        if url == "https://api.spotify.com/v1/me/player":
            return httpx.Response(204)
        if url == "https://api.spotify.com/v1/me/player/devices":
            return httpx.Response(200, json={"devices": [{"id": "d1", "name": "Desktop"}]})
        if url.startswith("https://api.spotify.com/v1/me/playlists"):
            return httpx.Response(200, json={"items": []})
        if url.startswith("https://api.spotify.com/v1/search"):
            return httpx.Response(200, json={"tracks": {"items": [{"name": "One More Time"}]}})

        return httpx.Response(404, json={"error": {"message": f"Unhandled {url}"}})

    async with httpx.AsyncClient(transport=httpx.MockTransport(_hc_handler)) as mock_http:
        gclient = GoogleWorkspaceClient(store, http_client=mock_http)
        sclient = SpotifyClient(store, http_client=mock_http)

        g_rep = await gclient.run_full_health_check()
        assert g_rep["connected"] is True
        g_by_key = {c["key"]: c for c in g_rep["checks"]}
        assert g_by_key["google_oauth"]["ok"] is True
        assert g_by_key["google_gmail"]["ok"] is True
        assert g_by_key["google_calendar"]["ok"] is True
        assert g_by_key["google_drive"]["ok"] is True
        assert g_by_key["google_docs"]["ok"] is True
        assert g_by_key["google_sheets"]["ok"] is True  # 404 probe == API enabled!
        assert g_by_key["google_slides"]["ok"] is False  # 403 SERVICE_DISABLED caught!
        assert g_by_key["google_tasks"]["ok"] is True
        assert g_by_key["google_contacts"]["ok"] is True
        # Ensure tokens never leak into health check output
        raw_g = json.dumps(g_rep)
        assert "g-acc-hc" not in raw_g and "gref" not in raw_g

        sp_rep = await sclient.run_full_health_check()
        assert sp_rep["connected"] is True and sp_rep["ok"] is True
        assert len(sp_rep["checks"]) == 6
        raw_sp = json.dumps(sp_rep)
        assert "sp-acc-hc" not in raw_sp and "spref" not in raw_sp

        # Test POST /api/integrations/test FastAPI endpoint wired to mocked clients
        db = JarvisDatabase(tmp_path / "hc.db")
        app = create_app(settings_store=store, db=db, enable_hardware=False)
        app.state.runtime.google_client = gclient
        app.state.runtime.spotify_client = sclient

        with TestClient(app) as client:
            r = client.post("/api/integrations/test")
            assert r.status_code == 200
            body = r.json()
            assert body["ok"] is False  # because Slides returned 403 SERVICE_DISABLED
            assert "14/15 live checks passed" in body["summary"]
            assert len(body["checks"]) == 15
        db.close()


@pytest.mark.asyncio
async def test_v692_spotify_local_pc_wake_never_hijacks_idle_firetv_and_honors_explicit_remote(tmp_path: Path) -> None:
    only_firetv = [
        {"id": "firetv_1", "name": "Amazon FireTV Cube Gen 2", "type": "CastVideo", "is_active": False},
        {"id": "echo_1", "name": "Kitchen Echo", "type": "Speaker", "is_active": False},
    ]
    assert find_local_computer_device(only_firetv, ["STUDIO-PC"]) is None
    assert is_local_pc_device_hint("", ["STUDIO-PC"]) is True
    assert is_local_pc_device_hint("this pc", ["STUDIO-PC"]) is True
    assert is_local_pc_device_hint("STUDIO-PC", ["STUDIO-PC"]) is True
    assert is_local_pc_device_hint("FireTV", ["STUDIO-PC"]) is False
    assert is_local_pc_device_hint("my phone", ["STUDIO-PC"]) is False

    store = SettingsStore(tmp_path / "sp_v692.json")
    store.update(
        {
            "spotify_client_id": "sp-cid-wake",
            "spotify_refresh_token": "sp-ref-wake",
            "spotify_account_name": "PremiumUser",
            "spotify_product_tier": "premium",
        }
    )
    ctx = ToolContext(settings_store=store, db=None, gemini_factory=lambda: None, phone_hub=None)

    launched = False
    launch_count = 0
    poll_count = 0
    play_urls: list[str] = []

    def _wake_handler(request: httpx.Request) -> httpx.Response:
        nonlocal poll_count
        url = str(request.url)
        if url == "https://accounts.spotify.com/api/token":
            return httpx.Response(200, json={"access_token": "sp-tok-wake", "expires_in": 3600})
        if request.method == "GET" and url.startswith("https://api.spotify.com/v1/search"):
            return httpx.Response(
                200,
                json={
                    "tracks": {
                        "items": [
                            {
                                "id": "ww_plain",
                                "name": "White Wedding",
                                "uri": "spotify:track:ww_plain",
                                "artists": [{"name": "Billy Idol"}],
                                "external_urls": {"spotify": "https://open.spotify.com/track/ww_plain"},
                            },
                            {
                                "id": "ww_pt1",
                                "name": "White Wedding - Pt. 1",
                                "uri": "spotify:track:ww_pt1",
                                "artists": [{"name": "Billy Idol"}],
                                "external_urls": {"spotify": "https://open.spotify.com/track/ww_pt1"},
                            },
                        ]
                    }
                },
            )
        if request.method == "GET" and url == "https://api.spotify.com/v1/me/player/devices":
            poll_count += 1
            devs = list(only_firetv)
            if launched and poll_count >= 3:
                devs.append({"id": "pc_1", "name": "STUDIO-PC", "type": "Computer", "is_active": False})
            return httpx.Response(200, json={"devices": devs})
        if request.method == "PUT" and url.startswith("https://api.spotify.com/v1/me/player/play"):
            play_urls.append(url)
            return httpx.Response(204)
        return httpx.Response(404)

    def _fake_launch() -> bool:
        nonlocal launched, launch_count
        launch_count += 1
        launched = True
        return True

    async def _no_sleep(_sec: float) -> None:
        return None

    async with httpx.AsyncClient(transport=httpx.MockTransport(_wake_handler)) as mock_http:
        sp = SpotifyClient(store, http_client=mock_http)
        ctrl = SpotifyControlTool(
            sp,
            open_url_fn=lambda _u: True,
            launch_app_fn=_fake_launch,
            sleep_fn=_no_sleep,
            local_name_hints_fn=lambda: ["STUDIO-PC"],
        )

        # 1. Local play wakes closed PC Spotify app, picks "White Wedding - Pt. 1", plays on pc_1 (NEVER firetv_1!)
        r_local = await ctrl.execute({"action": "play", "query": "White Wedding part 1"}, ctx)
        assert r_local.success is True
        assert launch_count == 1
        assert "White Wedding - Pt. 1" in r_local.output
        assert "STUDIO-PC" in r_local.output
        assert r_local.data and r_local.data.get("device_id") == "pc_1"
        assert r_local.data.get("woke_local_app") is True
        assert play_urls == ["https://api.spotify.com/v1/me/player/play?device_id=pc_1"]

        # 2. Explicit remote target ("FireTV") plays directly on firetv_1 without re-launching local PC Spotify
        play_urls.clear()
        r_remote = await ctrl.execute({"action": "play", "query": "White Wedding part 1", "device_id": "FireTV"}, ctx)
        assert r_remote.success is True
        assert launch_count == 1
        assert "Amazon FireTV Cube Gen 2" in r_remote.output
        assert play_urls == ["https://api.spotify.com/v1/me/player/play?device_id=firetv_1"]
