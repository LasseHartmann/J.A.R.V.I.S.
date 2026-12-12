"""
Unit tests for J.A.R.V.I.S. Windows v6.11.0 — AI Spotify Playlist Planner,
One-Shot Curated Playlist Creation, Batch Add/Remove, and REST Schema Compaction.
"""

from __future__ import annotations

import asyncio
import json
from typing import Any

from jarvis_win import APP_BUILD, BUILD_NUMBER, __version__
from jarvis_win.agent.orchestrator import compact_tool_spec, filter_active_tool_specs
from jarvis_win.agent.persona import build_system_prompt
from jarvis_win.audio.gemini_live import CURATED_LIVE_TOOL_NAMES, MAX_LIVE_TOOLS
from jarvis_win.config import JarvisWinSettings
from jarvis_win.tools.base import RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from jarvis_win.tools.spotify import (
    ResolvedPlaylistTrack,
    SpotifyClient,
    SpotifyError,
    SpotifyLibraryTool,
    deduplicate_resolved_tracks,
    parse_playlist_plan_json,
    parse_tracks_input,
    score_track_candidate,
    select_best_planned_track_candidate,
)


def _dummy_ctx(settings: JarvisWinSettings | None = None) -> ToolContext:
    class _Store:
        current = settings or JarvisWinSettings()

    return ToolContext(
        settings_store=_Store(),
        db=None,
        gemini_factory=lambda: None,
        phone_hub=None,
    )


def test_playlist_plan_parsing_scoring_and_deduplication() -> None:
    raw = """
    Here is your playlist:
    ```json
    {
      "title": "Neon Autobahn",
      "description": "Retro synthwave built for late-night highways.",
      "vibe_summary": "Steady cruise with soaring analog hooks.",
      "energy_arc": "wave",
      "tracks": [
        {"title": "Nightcall", "artist": "Kavinsky", "reason": "Iconic opener"},
        {"title": "Sunset", "artist": "The Midnight", "reason": "Warm sax groove"},
        {"title": "Nightcall (Remastered)", "artist": "Kavinsky", "reason": "Duplicate"},
        "Gunship - Tech Noir"
      ]
    }
    ```
    """
    plan = parse_playlist_plan_json(raw)
    assert plan is not None
    assert plan.title == "Neon Autobahn"
    assert plan.energy_arc == "wave"
    assert len(plan.tracks) == 3
    assert plan.tracks[0].title == "Nightcall"
    assert plan.tracks[2].artist == "Gunship"
    assert plan.tracks[2].title == "Tech Noir"

    # Candidate scoring must reject karaoke/tribute covers in favor of original track
    karaoke = {
        "uri": "spotify:track:k1",
        "name": "Nightcall (Karaoke Version)",
        "popularity": 40,
        "artists": [{"name": "Karaoke Allstars"}],
    }
    original = {
        "uri": "spotify:track:o1",
        "name": "Nightcall",
        "popularity": 83,
        "artists": [{"name": "Kavinsky"}],
    }
    picked = select_best_planned_track_candidate([karaoke, original], "Nightcall", "Kavinsky")
    assert picked is not None
    assert picked["uri"] == "spotify:track:o1"
    assert score_track_candidate(original, "Nightcall", "Kavinsky") > score_track_candidate(karaoke, "Nightcall", "Kavinsky") + 50

    deduped = deduplicate_resolved_tracks(
        [
            ResolvedPlaylistTrack("spotify:track:1", "Nightcall", "Kavinsky"),
            ResolvedPlaylistTrack("spotify:track:1", "Nightcall", "Kavinsky"),
            ResolvedPlaylistTrack("spotify:track:2", "Nightcall (2010 Remaster)", "Kavinsky"),
            ResolvedPlaylistTrack("spotify:track:3", "Sunset", "The Midnight"),
        ]
    )
    assert [t.uri for t in deduped] == ["spotify:track:1", "spotify:track:3"]

    parsed_batch = parse_tracks_input(
        tracks_json=json.dumps([{"title": "Sunset", "artist": "The Midnight"}, "Daft Punk - Voyager"]),
        track_uris="spotify:track:u99",
    )
    assert len(parsed_batch) == 3
    assert parsed_batch[1].artist == "Daft Punk"
    assert parsed_batch[2].uri == "spotify:track:u99"


def test_end_to_end_plan_create_batch_add_remove_and_auto_play() -> None:
    calls: list[tuple[str, str, dict[str, Any] | None]] = []
    force_legacy_delete = False

    class _FakeSpotifyClient(SpotifyClient):
        def __init__(self) -> None:
            pass

        async def request(
            self,
            method: str,
            path: str,
            *,
            params: dict[str, Any] | None = None,
            json_body: Any = None,
            retry_on_401: bool = True,
        ) -> dict[str, Any]:
            calls.append((method, path, json_body if isinstance(json_body, dict) else params))
            if method == "GET" and path == "/me/top/tracks":
                return {"items": [{"name": "Blinding Lights", "artists": [{"name": "The Weeknd"}]}]}
            if method == "GET" and path == "/me/top/artists":
                return {"items": [{"name": "Kavinsky"}, {"name": "Daft Punk"}]}
            if method == "GET" and path == "/me/player/recently-played":
                return {"items": [{"track": {"name": "Veridis Quo", "artists": [{"name": "Daft Punk"}]}}]}
            if method == "GET" and path == "/search":
                q = str((params or {}).get("q") or "").lower()
                if "nightcall" in q:
                    return {
                        "tracks": {
                            "items": [
                                {"uri": "spotify:track:kar", "name": "Nightcall (Karaoke)", "popularity": 25, "artists": [{"name": "Party Karaoke"}]},
                                {"uri": "spotify:track:n1", "name": "Nightcall", "popularity": 85, "artists": [{"name": "Kavinsky"}]},
                            ]
                        }
                    }
                if "sunset" in q:
                    return {"tracks": {"items": [{"uri": "spotify:track:s1", "name": "Sunset", "popularity": 76, "artists": [{"name": "The Midnight"}]}]}}
                if "voyager" in q:
                    return {"tracks": {"items": [{"uri": "spotify:track:v1", "name": "Voyager", "popularity": 72, "artists": [{"name": "Daft Punk"}]}]}}
                return {"tracks": {"items": []}}
            if method == "POST" and path == "/me/playlists":
                return {
                    "id": "pl_win_1",
                    "uri": "spotify:playlist:pl_win_1",
                    "name": "Neon Autobahn",
                    "external_urls": {"spotify": "https://open.spotify.com/playlist/pl_win_1"},
                }
            if method == "POST" and path == "/playlists/pl_win_1/items":
                return {"snapshot_id": "snap_add_1"}
            if method == "GET" and path == "/me/playlists":
                return {"items": [{"id": "pl_win_1", "name": "Neon Autobahn", "items": {"total": 2}}]}
            if method == "GET" and path == "/playlists/pl_win_1/items":
                return {
                    "items": [
                        {"item": {"uri": "spotify:track:n1", "name": "Nightcall", "artists": [{"name": "Kavinsky"}]}},
                        {"item": {"uri": "spotify:track:s1", "name": "Sunset", "artists": [{"name": "The Midnight"}]}},
                    ]
                }
            if method == "DELETE" and path == "/playlists/pl_win_1/items":
                if force_legacy_delete:
                    raise SpotifyError("Not found", status_code=404)
                return {"snapshot_id": "snap_rm_1"}
            if method == "DELETE" and path == "/playlists/pl_win_1/tracks":
                return {"snapshot_id": "snap_rm_legacy"}
            raise SpotifyError(f"Unexpected call: {method} {path}", status_code=404)

    captured_prompt = ""
    auto_play_calls: list[tuple[str, str]] = []

    async def _fake_planner(prompt: str, _sys: str) -> str:
        nonlocal captured_prompt
        captured_prompt = prompt
        return json.dumps(
            {
                "title": "Neon Autobahn",
                "description": "Late night synthwave & French house.",
                "vibe_summary": "Steady cruise with soaring retro synths.",
                "energy_arc": "steady",
                "tracks": [
                    {"title": "Nightcall", "artist": "Kavinsky", "reason": "Opener"},
                    {"title": "Sunset", "artist": "The Midnight", "reason": "Chorus lift"},
                    {"title": "Missing Imaginary Song", "artist": "Nobody", "reason": "Unmatched test"},
                ],
            }
        )

    async def _fake_play(uri: str, dev: str, _ctx: ToolContext) -> ToolResult:
        auto_play_calls.append((uri, dev))
        return ToolResult.ok("Playing playlist on Desktop.")

    tool = SpotifyLibraryTool(
        _FakeSpotifyClient(),
        planner_fn=_fake_planner,
        play_playlist_fn=_fake_play,
    )
    ctx = _dummy_ctx()

    async def _run() -> None:
        nonlocal force_legacy_delete
        # 1. plan_playlist
        plan_res = await tool.execute(
            {"action": "plan_playlist", "prompt": "80s synthwave night driving", "track_count": 5},
            ctx,
        )
        assert plan_res.success, plan_res.output
        assert "Kavinsky" in captured_prompt and "Blinding Lights" in captured_prompt
        assert "READY_TO_CREATE_TRACKS_JSON" in plan_res.output
        assert plan_res.data and plan_res.data["taste_profile_used"] is True

        # 2. create_curated_playlist + auto_play
        calls.clear()
        create_res = await tool.execute(
            {
                "action": "create_curated_playlist",
                "prompt": "80s synthwave night driving",
                "auto_play": True,
                "device": "Desktop",
            },
            ctx,
        )
        assert create_res.success, create_res.output
        assert create_res.data is not None
        assert create_res.data["playlist_id"] == "pl_win_1"
        assert create_res.data["track_count"] == 2
        assert create_res.data["missed_count"] == 1
        assert create_res.data["auto_played"] is True
        assert auto_play_calls == [("spotify:playlist:pl_win_1", "Desktop")]
        add_calls = [c for c in calls if c[0] == "POST" and c[1] == "/playlists/pl_win_1/items"]
        assert len(add_calls) == 1
        assert add_calls[0][2] == {"uris": ["spotify:track:n1", "spotify:track:s1"]}

        # 3. Batch add_to_playlist
        calls.clear()
        add_res = await tool.execute(
            {
                "action": "add_to_playlist",
                "name": "Neon Autobahn",
                "tracks_json": json.dumps([{"title": "Voyager", "artist": "Daft Punk"}]),
            },
            ctx,
        )
        assert add_res.success, add_res.output
        assert add_res.data and add_res.data["added_count"] == 1

        # 4. remove_from_playlist with 404 fallback to legacy /tracks
        calls.clear()
        force_legacy_delete = True
        rm_res = await tool.execute(
            {"action": "remove_from_playlist", "name": "Neon Autobahn", "query": "Nightcall by Kavinsky"},
            ctx,
        )
        assert rm_res.success, rm_res.output
        assert rm_res.data and rm_res.data["removed_count"] == 1
        assert any(c[0] == "DELETE" and c[1] == "/playlists/pl_win_1/items" for c in calls)
        assert any(c[0] == "DELETE" and c[1] == "/playlists/pl_win_1/tracks" for c in calls)

    asyncio.run(_run())


def test_windows_rest_schema_compaction_persona_and_version_611() -> None:
    verbose_specs = [
        ToolSpec(
            name=f"verbose_tool_{i}",
            description=(
                "Performs a comprehensive desktop operation across multiple monitors. "
                "This long secondary sentence explains edge cases, optional behavior, and verbose hints that bloat REST prompt bytes."
            ),
            risk_level=RiskLevel.SAFE,
            params=[
                ToolParam(
                    "mode",
                    "string",
                    "Detailed multi-sentence explanation of every single mode option including fallback behaviors and examples.",
                    required=True,
                    enum=["auto", "fast", "deep"],
                )
            ],
        )
        for i in range(15)
    ]
    settings = JarvisWinSettings(spotify_client_id="cid", spotify_refresh_token="rtok")
    raw_specs = filter_active_tool_specs(verbose_specs, settings, compact_descriptions=False)
    compacted_specs = filter_active_tool_specs(verbose_specs, settings, compact_descriptions=True)

    raw_bytes = len(json.dumps([{"name": s.name, "desc": s.description, "schema": s.to_json_schema()} for s in raw_specs]))
    compact_bytes = len(json.dumps([{"name": s.name, "desc": s.description, "schema": s.to_json_schema()} for s in compacted_specs]))
    assert compact_bytes < raw_bytes * 0.72, f"Expected >=28% payload reduction, got {compact_bytes}/{raw_bytes}"

    # Enums, types, required flags preserved verbatim
    one = compact_tool_spec(verbose_specs[0])
    assert one.name == "verbose_tool_0"
    assert one.params[0].enum == ["auto", "fast", "deep"]
    assert one.params[0].required is True
    assert one.params[0].type == "string"

    # +0 new Live tools
    assert MAX_LIVE_TOOLS == 57
    assert "spotify_library" in CURATED_LIVE_TOOL_NAMES

    # Persona references plan_playlist & create_curated_playlist
    prompt = build_system_prompt(settings, "CPU 10%", "No phone", [], [])
    assert "plan_playlist" in prompt
    assert "create_curated_playlist" in prompt

    # Version 6.11.0 / build 57
    assert __version__ == "6.11.0"
    assert APP_BUILD == 57
    assert BUILD_NUMBER == 57
