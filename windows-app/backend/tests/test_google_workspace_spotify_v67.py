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


def test_version_670_and_package_json() -> None:
    assert __version__ == "6.7.0"
    assert APP_BUILD == 47
    assert BUILD_NUMBER == 47

    pkg_path = Path(__file__).resolve().parents[2] / "ui" / "package.json"
    pkg = json.loads(pkg_path.read_text(encoding="utf-8"))
    assert pkg["version"] == "6.7.0"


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
