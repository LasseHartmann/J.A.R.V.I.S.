"""
J.A.R.V.I.S. Windows v6.7.0 — Spotify Web API Integration (PKCE, Zero Client Secret):
  - Async `SpotifyClient` with single-flight token refresh, automatic refresh-token rotation persistence,
    and clean `403 PREMIUM_REQUIRED` detection with automatic `open.spotify.com` / `spotify:` URI fallback
  - 2 AI Tools matching Android & iOS exact names & parameter schemas:
      * `spotify_control` (now_playing|play|pause|next|previous|queue|volume|shuffle|repeat|devices|transfer)
      * `spotify_library` (search|playlists|playlist_tracks|create_playlist|add_to_playlist|like_current|save_track|liked_songs|recently_played|top_tracks|top_artists)
"""

from __future__ import annotations

import asyncio
import logging
import time
import urllib.parse
import webbrowser
from typing import Any, Awaitable, Callable

import httpx

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .oauth_loopback import SPOTIFY_TOKEN_URL

log = logging.getLogger("jarvis.spotify")

SPOTIFY_API_BASE = "https://api.spotify.com/v1"
SPOTIFY_WEB_URL = "https://open.spotify.com/"

SPOTIFY_TOOL_NAMES: tuple[str, ...] = (
    "spotify_control",
    "spotify_library",
)


class SpotifyError(RuntimeError):
    """Base error raised by Spotify Web API requests."""

    def __init__(self, message: str, status_code: int = 0, reason: str = "") -> None:
        super().__init__(message)
        self.status_code = status_code
        self.reason = reason


class SpotifyPremiumRequiredError(SpotifyError):
    """Raised when Spotify returns HTTP 403 PREMIUM_REQUIRED for playback-control endpoints on Free tier."""


def spotify_uri_to_web_url(uri: str) -> str:
    """Converts a `spotify:<type>:<id>` URI into `https://open.spotify.com/<type>/<id>`."""
    clean = str(uri or "").strip()
    if clean.startswith(("http://", "https://")):
        return clean
    if clean.startswith("spotify:"):
        parts = clean.split(":")
        if len(parts) >= 3 and parts[1] and parts[2]:
            return f"https://open.spotify.com/{parts[1]}/{parts[2]}"
    return SPOTIFY_WEB_URL


def _open_spotify_fallback_url(url: str) -> bool:
    try:
        return bool(webbrowser.open(url, new=2))
    except Exception:
        return False


def _extract_spotify_error(resp: httpx.Response) -> tuple[str, str]:
    """Returns (message, reason) parsed from a Spotify error JSON response."""
    try:
        data = resp.json()
        if isinstance(data, dict):
            err = data.get("error")
            if isinstance(err, dict):
                msg = str(err.get("message") or "").strip()
                reason = str(err.get("reason") or "").strip()
                return msg or f"HTTP {resp.status_code}", reason
            if isinstance(err, str):
                desc = str(data.get("error_description") or "").strip()
                return (f"{err}: {desc}" if desc else err), ""
    except Exception:
        pass
    return (resp.text or f"HTTP {resp.status_code}")[:240], ""


def _parse_bool_state(raw: Any) -> bool | None:
    if isinstance(raw, bool):
        return raw
    s = str(raw or "").strip().lower()
    if s in ("on", "true", "1", "yes", "enable", "enabled"):
        return True
    if s in ("off", "false", "0", "no", "disable", "disabled"):
        return False
    return None


def _format_duration_ms(ms: int | None) -> str:
    if not ms or ms <= 0:
        return "0:00"
    sec = int(ms) // 1000
    return f"{sec // 60}:{sec % 60:02d}"


def _format_track_line(track: dict[str, Any]) -> str:
    name = str(track.get("name") or "Unknown Track")
    artists = ", ".join(str(a.get("name") or "") for a in (track.get("artists") or []) if a.get("name"))
    album = str((track.get("album") or {}).get("name") or "")
    uri = str(track.get("uri") or "")
    dur = _format_duration_ms(track.get("duration_ms"))
    parts = [f"{name} — {artists or 'Unknown Artist'}"]
    if album:
        parts.append(f"[{album}]")
    parts.append(f"({dur})")
    if uri:
        parts.append(f"uri={uri}")
    return " ".join(parts)


# --- Async Spotify Web API Client ---


class SpotifyClient:
    """
    Async Spotify Web API client with PKCE single-flight token refresh (zero client secret),
    automatic refresh-token rotation persistence, and `403 PREMIUM_REQUIRED` detection.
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
        return bool(self._settings_store.current.is_spotify_connected())

    def clear_token_cache(self) -> None:
        self._cached_access_token = ""
        self._cached_for_refresh = ""
        self._expires_at_mono = 0.0

    async def get_access_token(self, force_refresh: bool = False) -> str:
        s = self._settings_store.current
        if not s.is_spotify_connected():
            raise SpotifyError(
                "Spotify is not connected. Connect your Spotify account in J.A.R.V.I.S. Settings -> Ecosystem."
            )

        refresh_tok = s.spotify_refresh_token.strip()
        client_id = s.spotify_client_id.strip()

        async with self._lock:
            now = time.monotonic()
            if (
                not force_refresh
                and self._cached_access_token
                and self._cached_for_refresh == refresh_tok
                and (self._expires_at_mono - now) > 60.0
            ):
                return self._cached_access_token

            form = {
                "grant_type": "refresh_token",
                "refresh_token": refresh_tok,
                "client_id": client_id,
            }
            owns = self._external_http is None
            client = self._external_http or httpx.AsyncClient(timeout=15.0)
            try:
                resp = await client.post(SPOTIFY_TOKEN_URL, data=form)
            finally:
                if owns:
                    await client.aclose()

            if resp.status_code >= 400:
                msg, reason = _extract_spotify_error(resp)
                raise SpotifyError(
                    f"Spotify token refresh failed ({resp.status_code}): {msg}. "
                    "Reconnect Spotify in Settings -> Ecosystem.",
                    status_code=resp.status_code,
                    reason=reason,
                )

            data = resp.json() or {}
            access_token = str(data.get("access_token") or "").strip()
            expires_in = int(data.get("expires_in") or 3600)
            rotated_refresh = str(data.get("refresh_token") or "").strip()
            if not access_token:
                raise SpotifyError("Spotify token refresh returned no access_token.")

            if rotated_refresh and rotated_refresh != refresh_tok:
                self._settings_store.update({"spotify_refresh_token": rotated_refresh})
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
        path: str,
        *,
        params: dict[str, Any] | None = None,
        json_body: Any = None,
        timeout: float = 15.0,
    ) -> Any:
        url = path if path.startswith(("http://", "https://")) else f"{SPOTIFY_API_BASE}/{path.lstrip('/')}"
        token = await self.get_access_token(force_refresh=False)
        owns = self._external_http is None
        client = self._external_http or httpx.AsyncClient(timeout=timeout)
        try:
            for attempt in range(2):
                resp = await client.request(
                    method,
                    url,
                    params=params,
                    json=json_body,
                    headers={"Authorization": f"Bearer {token}"},
                )
                if resp.status_code == 401 and attempt == 0:
                    token = await self.get_access_token(force_refresh=True)
                    continue
                if resp.status_code == 204 or not resp.content:
                    if resp.status_code < 400:
                        return {}
                if resp.status_code >= 400:
                    msg, reason = _extract_spotify_error(resp)
                    if resp.status_code == 403 and (
                        reason.upper() == "PREMIUM_REQUIRED" or "premium" in msg.lower()
                    ):
                        raise SpotifyPremiumRequiredError(
                            msg or "Spotify Premium required for Web API playback control.",
                            status_code=403,
                            reason="PREMIUM_REQUIRED",
                        )
                    if resp.status_code == 404 and (
                        reason.upper() == "NO_ACTIVE_DEVICE" or "no active device" in msg.lower()
                    ):
                        raise SpotifyError(
                            "No active Spotify Connect device found. Open Spotify on your PC, phone, or speaker and try again.",
                            status_code=404,
                            reason="NO_ACTIVE_DEVICE",
                        )
                    raise SpotifyError(
                        f"Spotify API error (HTTP {resp.status_code}): {msg}",
                        status_code=resp.status_code,
                        reason=reason,
                    )
                try:
                    return resp.json()
                except Exception:
                    return {}
            raise SpotifyError("Spotify API request failed after token refresh.", status_code=401)
        finally:
            if owns:
                await client.aclose()

    async def resolve_device_id(self, device_hint: str | None) -> tuple[str | None, str]:
        """Resolves a Spotify Connect device ID or case-insensitive device name."""
        hint = str(device_hint or "").strip()
        if not hint:
            return None, ""
        data = await self.request("GET", "/me/player/devices")
        devices = data.get("devices") or []
        for d in devices:
            if str(d.get("id") or "") == hint:
                return hint, str(d.get("name") or hint)
        low = hint.lower()
        for d in devices:
            name = str(d.get("name") or "")
            if low == name.lower() or low in name.lower():
                return str(d.get("id") or ""), name
        return hint, hint

    async def search_first_item(
        self, query: str, search_type: str = "track"
    ) -> dict[str, Any] | None:
        st = (search_type or "track").strip().lower()
        if st not in ("track", "album", "artist", "playlist"):
            st = "track"
        data = await self.request("GET", "/search", params={"q": query, "type": st, "limit": 3})
        bucket = data.get(f"{st}s") or {}
        items = [it for it in (bucket.get("items") or []) if isinstance(it, dict)]
        if not items:
            return None
        first = items[0]
        uri = str(first.get("uri") or "")
        ext_url = str((first.get("external_urls") or {}).get("spotify") or "") or spotify_uri_to_web_url(uri)
        title = str(first.get("name") or query)
        if st == "track":
            artists = ", ".join(str(a.get("name") or "") for a in (first.get("artists") or []) if a.get("name"))
            if artists:
                title = f"{title} by {artists}"
        return {"uri": uri, "url": ext_url, "title": title, "type": st, "raw": first}


# --- 2 Spotify Tools ---


class SpotifyControlTool(JarvisTool):
    spec = ToolSpec(
        name="spotify_control",
        description=(
            "Control Spotify playback and Spotify Connect devices: now_playing, play (by query, URI, or resume), "
            "pause, next, previous, queue, volume, shuffle, repeat, list devices, or transfer playback between devices. "
            "Automatically falls back to opening open.spotify.com on Spotify Free accounts."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Playback or Spotify Connect action.",
                required=True,
                enum=[
                    "now_playing",
                    "play",
                    "pause",
                    "next",
                    "previous",
                    "queue",
                    "volume",
                    "shuffle",
                    "repeat",
                    "devices",
                    "transfer",
                ],
            ),
            ToolParam("query", "string", "Song, artist, album, or playlist name to search and play/queue."),
            ToolParam("uri", "string", "Optional direct Spotify URI (spotify:track:..., spotify:playlist:..., etc.)."),
            ToolParam("search_type", "string", "Search type when using query: track (default), album, artist, playlist."),
            ToolParam("device_id", "string", "Optional target Spotify Connect device ID or device name."),
            ToolParam("volume_percent", "integer", "Target volume (0..100) for action='volume'."),
            ToolParam("state", "string", "State for shuffle ('on'/'off') or repeat ('track'/'context'/'off')."),
        ],
    )

    def __init__(
        self,
        client: SpotifyClient,
        *,
        open_url_fn: Callable[[str], bool] | None = None,
    ) -> None:
        self._client = client
        self._open_url = open_url_fn or _open_spotify_fallback_url

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        act = str(args.get("action") or "").strip().lower()
        try:
            if act == "now_playing":
                data = await self._client.request("GET", "/me/player")
                if not data or not data.get("item"):
                    cur = await self._client.request("GET", "/me/player/currently-playing")
                    if not cur or not cur.get("item"):
                        return ToolResult.ok("Nothing is currently playing on Spotify.")
                    data = cur
                item = data["item"]
                status = "Playing" if data.get("is_playing") else "Paused"
                prog = _format_duration_ms(data.get("progress_ms"))
                dur = _format_duration_ms(item.get("duration_ms"))
                dev = (data.get("device") or {}).get("name") or ""
                dev_str = f" on {dev}" if dev else ""
                return ToolResult.ok(
                    f"{status}{dev_str}: {_format_track_line(item)} [{prog}/{dur}]",
                    data={"is_playing": bool(data.get("is_playing")), "uri": item.get("uri"), "device": dev},
                )

            if act == "devices":
                data = await self._client.request("GET", "/me/player/devices")
                devices = data.get("devices") or []
                if not devices:
                    return ToolResult.ok(
                        "No active Spotify Connect devices found. Open Spotify on your PC, phone, or speaker first."
                    )
                lines = [f"Spotify Connect devices ({len(devices)}):"]
                for d in devices:
                    active_tag = " [ACTIVE]" if d.get("is_active") else ""
                    vol = d.get("volume_percent")
                    vol_tag = f", vol {vol}%" if vol is not None else ""
                    lines.append(
                        f"- {d.get('name')} ({d.get('type', 'Device')}{vol_tag}){active_tag} [id={d.get('id')}]"
                    )
                return ToolResult.ok("\n".join(lines), data={"devices": devices})

            if act == "play":
                query = str(args.get("query") or "").strip()
                uri = str(args.get("uri") or "").strip()
                search_type = str(args.get("search_type") or "track").strip().lower() or "track"
                resolved_item: dict[str, Any] | None = None
                if not uri and query:
                    resolved_item = await self._client.search_first_item(query, search_type)
                    if resolved_item is None:
                        return ToolResult.fail(f"No Spotify {search_type} found matching '{query}'.")
                    uri = resolved_item["uri"]

                dev_id, dev_name = await self._client.resolve_device_id(args.get("device_id"))
                params = {"device_id": dev_id} if dev_id else None
                body: dict[str, Any] | None = None
                if uri:
                    if ":track:" in uri or ":episode:" in uri:
                        body = {"uris": [uri]}
                    else:
                        body = {"context_uri": uri}

                try:
                    await self._client.request("PUT", "/me/player/play", params=params, json_body=body)
                    label = resolved_item["title"] if resolved_item else (uri or "current playback")
                    where = f" on {dev_name}" if dev_name else ""
                    return ToolResult.ok(
                        f"Playing {label} on Spotify{where}.",
                        data={"uri": uri, "device_id": dev_id},
                    )
                except SpotifyPremiumRequiredError:
                    fallback_url = (
                        resolved_item["url"]
                        if resolved_item
                        else (spotify_uri_to_web_url(uri) if uri else SPOTIFY_WEB_URL)
                    )
                    opened = await asyncio.to_thread(self._open_url, fallback_url)
                    label = resolved_item["title"] if resolved_item else (uri or "Spotify")
                    return ToolResult.ok(
                        f"Spotify Web API playback control requires Premium — opened {label} directly at {fallback_url} for your Free account.",
                        data={"premium_fallback": True, "url": fallback_url, "uri": uri, "opened": opened},
                    )

            if act == "pause":
                dev_id, dev_name = await self._client.resolve_device_id(args.get("device_id"))
                params = {"device_id": dev_id} if dev_id else None
                try:
                    await self._client.request("PUT", "/me/player/pause", params=params)
                    return ToolResult.ok(f"Paused Spotify playback{f' on {dev_name}' if dev_name else ''}.")
                except SpotifyPremiumRequiredError:
                    return ToolResult.fail(
                        "Spotify Web API pause requires Spotify Premium. On this PC you can use pc_media_control(command='pause') instead."
                    )

            if act == "next":
                dev_id, dev_name = await self._client.resolve_device_id(args.get("device_id"))
                params = {"device_id": dev_id} if dev_id else None
                try:
                    await self._client.request("POST", "/me/player/next", params=params)
                    return ToolResult.ok(f"Skipped to next Spotify track{f' on {dev_name}' if dev_name else ''}.")
                except SpotifyPremiumRequiredError:
                    return ToolResult.fail(
                        "Spotify Web API skip requires Spotify Premium. On this PC you can use pc_media_control(command='next') instead."
                    )

            if act == "previous":
                dev_id, dev_name = await self._client.resolve_device_id(args.get("device_id"))
                params = {"device_id": dev_id} if dev_id else None
                try:
                    await self._client.request("POST", "/me/player/previous", params=params)
                    return ToolResult.ok(f"Returned to previous Spotify track{f' on {dev_name}' if dev_name else ''}.")
                except SpotifyPremiumRequiredError:
                    return ToolResult.fail(
                        "Spotify Web API previous track requires Spotify Premium. On this PC you can use pc_media_control(command='previous') instead."
                    )

            if act == "queue":
                query = str(args.get("query") or "").strip()
                uri = str(args.get("uri") or "").strip()
                resolved_item: dict[str, Any] | None = None
                if not uri and query:
                    resolved_item = await self._client.search_first_item(query, "track")
                    if resolved_item is None:
                        return ToolResult.fail(f"No Spotify track found matching '{query}'.")
                    uri = resolved_item["uri"]
                if not uri:
                    return ToolResult.fail("Provide a track query or Spotify URI to queue.")
                dev_id, _ = await self._client.resolve_device_id(args.get("device_id"))
                params: dict[str, Any] = {"uri": uri}
                if dev_id:
                    params["device_id"] = dev_id
                try:
                    await self._client.request("POST", "/me/player/queue", params=params)
                    label = resolved_item["title"] if resolved_item else uri
                    return ToolResult.ok(f"Added {label} to your Spotify queue.", data={"uri": uri})
                except SpotifyPremiumRequiredError:
                    fallback_url = resolved_item["url"] if resolved_item else spotify_uri_to_web_url(uri)
                    await asyncio.to_thread(self._open_url, fallback_url)
                    return ToolResult.ok(
                        f"Adding to queue via Web API requires Spotify Premium — opened {fallback_url} directly instead.",
                        data={"premium_fallback": True, "url": fallback_url, "uri": uri},
                    )

            if act == "volume":
                if args.get("volume_percent") is None:
                    return ToolResult.fail("Provide volume_percent (0..100) for spotify_control volume.")
                vol = max(0, min(100, int(args["volume_percent"])))
                dev_id, dev_name = await self._client.resolve_device_id(args.get("device_id"))
                params = {"volume_percent": vol}
                if dev_id:
                    params["device_id"] = dev_id
                try:
                    await self._client.request("PUT", "/me/player/volume", params=params)
                    return ToolResult.ok(f"Set Spotify volume to {vol}%{f' on {dev_name}' if dev_name else ''}.")
                except SpotifyPremiumRequiredError:
                    return ToolResult.fail(
                        "Spotify Web API volume control requires Spotify Premium. Use pc_set_volume to adjust Windows volume instead."
                    )

            if act == "shuffle":
                b = _parse_bool_state(args.get("state"))
                if b is None:
                    return ToolResult.fail("Provide state='on' or state='off' for shuffle.")
                dev_id, _ = await self._client.resolve_device_id(args.get("device_id"))
                params: dict[str, Any] = {"state": "true" if b else "false"}
                if dev_id:
                    params["device_id"] = dev_id
                try:
                    await self._client.request("PUT", "/me/player/shuffle", params=params)
                    return ToolResult.ok(f"Turned Spotify shuffle {'ON' if b else 'OFF'}.")
                except SpotifyPremiumRequiredError:
                    return ToolResult.fail("Controlling Spotify shuffle via Web API requires Spotify Premium.")

            if act == "repeat":
                st = str(args.get("state") or "").strip().lower()
                if st not in ("track", "context", "off"):
                    return ToolResult.fail("Provide state='track', 'context', or 'off' for repeat.")
                dev_id, _ = await self._client.resolve_device_id(args.get("device_id"))
                params = {"state": st}
                if dev_id:
                    params["device_id"] = dev_id
                try:
                    await self._client.request("PUT", "/me/player/repeat", params=params)
                    return ToolResult.ok(f"Set Spotify repeat mode to '{st}'.")
                except SpotifyPremiumRequiredError:
                    return ToolResult.fail("Controlling Spotify repeat mode via Web API requires Spotify Premium.")

            if act == "transfer":
                dev_hint = str(args.get("device_id") or "").strip()
                if not dev_hint:
                    return ToolResult.fail("Provide device_id or device name for transfer.")
                dev_id, dev_name = await self._client.resolve_device_id(dev_hint)
                if not dev_id:
                    return ToolResult.fail(f"Could not find Spotify Connect device '{dev_hint}'.")
                try:
                    await self._client.request(
                        "PUT",
                        "/me/player",
                        json_body={"device_ids": [dev_id], "play": True},
                    )
                    return ToolResult.ok(f"Transferred Spotify playback to {dev_name}.")
                except SpotifyPremiumRequiredError:
                    return ToolResult.fail("Transferring Spotify Connect playback via Web API requires Spotify Premium.")

            return ToolResult.fail(f"Unsupported spotify_control action '{act}'.")
        except SpotifyError as exc:
            return ToolResult.fail(str(exc))
        except Exception as exc:
            return ToolResult.fail(f"Spotify playback error: {exc}")


class SpotifyLibraryTool(JarvisTool):
    spec = ToolSpec(
        name="spotify_library",
        description=(
            "Search Spotify catalog and manage playlists & library (works on both Free and Premium accounts): "
            "search, playlists, playlist_tracks, create_playlist, add_to_playlist, like_current, save_track, "
            "liked_songs, recently_played, top_tracks, or top_artists."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Spotify library/search action.",
                required=True,
                enum=[
                    "search",
                    "playlists",
                    "playlist_tracks",
                    "create_playlist",
                    "add_to_playlist",
                    "like_current",
                    "save_track",
                    "liked_songs",
                    "recently_played",
                    "top_tracks",
                    "top_artists",
                ],
            ),
            ToolParam("query", "string", "Search query (or track lookup for save_track/add_to_playlist)."),
            ToolParam("search_type", "string", "Comma-separated types for search: track, artist, album, playlist (default track)."),
            ToolParam("playlist_id", "string", "Playlist ID or playlist name for playlist_tracks / add_to_playlist."),
            ToolParam("name", "string", "New playlist name for create_playlist."),
            ToolParam("description", "string", "Optional playlist description for create_playlist."),
            ToolParam("public", "boolean", "Whether a newly created playlist is public (default false)."),
            ToolParam("track_uri", "string", "Track URI or track ID for save_track / add_to_playlist."),
            ToolParam("time_range", "string", "Time range for top_tracks/top_artists: short_term, medium_term, long_term."),
            ToolParam("limit", "integer", "Max items to return (default 10, max 50)."),
        ],
    )

    def __init__(self, client: SpotifyClient) -> None:
        self._client = client

    async def _resolve_playlist_id(self, hint: str) -> tuple[str, str]:
        clean = str(hint or "").strip()
        if not clean:
            return "", ""
        if clean.startswith("spotify:playlist:"):
            pid = clean.split(":")[-1]
            return pid, pid
        # If it looks like a 22-char base62 Spotify ID with no spaces, check playlists first then fallback
        data = await self._client.request("GET", "/me/playlists", params={"limit": 50})
        items = data.get("items") or []
        for pl in items:
            if str(pl.get("id") or "") == clean:
                return clean, str(pl.get("name") or clean)
        low = clean.lower()
        for pl in items:
            pname = str(pl.get("name") or "")
            if low == pname.lower() or low in pname.lower():
                return str(pl.get("id") or ""), pname
        return clean, clean

    @staticmethod
    def _extract_track_id(uri_or_id: str) -> str:
        s = str(uri_or_id or "").strip()
        if s.startswith("spotify:track:"):
            return s.split(":")[-1]
        if "/track/" in s:
            return s.split("/track/", 1)[1].split("?", 1)[0].strip("/")
        return s

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        act = str(args.get("action") or "").strip().lower()
        lim = max(1, min(50, int(args.get("limit") or 10)))
        try:
            if act == "search":
                q = str(args.get("query") or "").strip()
                if not q:
                    return ToolResult.fail("Missing search query for spotify_library search.")
                st = str(args.get("search_type") or "track").strip().lower() or "track"
                data = await self._client.request("GET", "/search", params={"q": q, "type": st, "limit": lim})
                lines: list[str] = []
                for t in ((data.get("tracks") or {}).get("items") or [])[:lim]:
                    if isinstance(t, dict):
                        lines.append(f"- [Track] {_format_track_line(t)}")
                for a in ((data.get("artists") or {}).get("items") or [])[:lim]:
                    if isinstance(a, dict):
                        genres = ", ".join((a.get("genres") or [])[:3])
                        lines.append(f"- [Artist] {a.get('name')} ({genres or 'artist'}) uri={a.get('uri')}")
                for al in ((data.get("albums") or {}).get("items") or [])[:lim]:
                    if isinstance(al, dict):
                        arts = ", ".join(str(x.get("name") or "") for x in (al.get("artists") or []))
                        lines.append(f"- [Album] {al.get('name')} — {arts} uri={al.get('uri')}")
                for pl in ((data.get("playlists") or {}).get("items") or [])[:lim]:
                    if isinstance(pl, dict):
                        owner = (pl.get("owner") or {}).get("display_name") or ""
                        lines.append(f"- [Playlist] {pl.get('name')} (by {owner}) id={pl.get('id')} uri={pl.get('uri')}")
                if not lines:
                    return ToolResult.ok(f"No Spotify results found for '{q}'.")
                return ToolResult.ok(f"Spotify search results for '{q}':\n" + "\n".join(lines))

            if act == "playlists":
                data = await self._client.request("GET", "/me/playlists", params={"limit": lim})
                items = [p for p in (data.get("items") or []) if isinstance(p, dict)]
                if not items:
                    return ToolResult.ok("No Spotify playlists found.")
                lines = [f"Your Spotify playlists ({len(items)}):"]
                for pl in items:
                    cnt = (pl.get("tracks") or {}).get("total", 0)
                    lines.append(f"- {pl.get('name')} ({cnt} tracks) [id={pl.get('id')}, uri={pl.get('uri')}]")
                return ToolResult.ok("\n".join(lines))

            if act == "playlist_tracks":
                pid_hint = str(args.get("playlist_id") or "").strip()
                if not pid_hint:
                    return ToolResult.fail("Missing playlist_id or playlist name for playlist_tracks.")
                pid, pname = await self._resolve_playlist_id(pid_hint)
                data = await self._client.request(
                    "GET", f"/playlists/{urllib.parse.quote(pid, safe='')}/tracks", params={"limit": lim}
                )
                items = data.get("items") or []
                tracks = [it.get("track") for it in items if isinstance(it, dict) and isinstance(it.get("track"), dict)]
                if not tracks:
                    return ToolResult.ok(f"Playlist '{pname}' has no tracks.")
                lines = [f"Tracks in '{pname}' ({len(tracks)}):"] + [f"- {_format_track_line(t)}" for t in tracks]
                return ToolResult.ok("\n".join(lines))

            if act == "create_playlist":
                name = str(args.get("name") or "").strip()
                if not name:
                    return ToolResult.fail("Missing playlist name for create_playlist.")
                me = await self._client.request("GET", "/me")
                uid = str(me.get("id") or "").strip()
                if not uid:
                    return ToolResult.fail("Could not determine Spotify user ID.")
                created = await self._client.request(
                    "POST",
                    f"/users/{urllib.parse.quote(uid, safe='')}/playlists",
                    json_body={
                        "name": name,
                        "description": str(args.get("description") or "Created by J.A.R.V.I.S."),
                        "public": bool(args.get("public", False)),
                    },
                )
                return ToolResult.ok(
                    f"Created Spotify playlist '{created.get('name', name)}' (id={created.get('id')}, uri={created.get('uri')}).",
                    data={"playlist_id": created.get("id"), "uri": created.get("uri")},
                )

            if act == "add_to_playlist":
                pid_hint = str(args.get("playlist_id") or "").strip()
                if not pid_hint:
                    return ToolResult.fail("Missing playlist_id or playlist name for add_to_playlist.")
                pid, pname = await self._resolve_playlist_id(pid_hint)
                track_uri = str(args.get("track_uri") or "").strip()
                query = str(args.get("query") or "").strip()
                label = track_uri
                if not track_uri and query:
                    found = await self._client.search_first_item(query, "track")
                    if found is None:
                        return ToolResult.fail(f"No Spotify track found matching '{query}'.")
                    track_uri = found["uri"]
                    label = found["title"]
                if not track_uri:
                    cur = await self._client.request("GET", "/me/player/currently-playing")
                    item = cur.get("item") if isinstance(cur, dict) else None
                    if isinstance(item, dict) and item.get("uri"):
                        track_uri = str(item["uri"])
                        label = str(item.get("name") or track_uri)
                if not track_uri:
                    return ToolResult.fail("Provide track_uri or query (or have a track playing) to add to a playlist.")
                if not track_uri.startswith("spotify:"):
                    track_uri = f"spotify:track:{self._extract_track_id(track_uri)}"
                await self._client.request(
                    "POST",
                    f"/playlists/{urllib.parse.quote(pid, safe='')}/tracks",
                    json_body={"uris": [track_uri]},
                )
                return ToolResult.ok(f"Added {label} to Spotify playlist '{pname}'.")

            if act == "like_current":
                cur = await self._client.request("GET", "/me/player/currently-playing")
                item = cur.get("item") if isinstance(cur, dict) else None
                if not isinstance(item, dict) or not item.get("id"):
                    return ToolResult.fail("Nothing is currently playing on Spotify to like.")
                tid = str(item["id"])
                await self._client.request("PUT", "/me/tracks", params={"ids": tid})
                return ToolResult.ok(f"Saved '{_format_track_line(item)}' to your Spotify Liked Songs.")

            if act == "save_track":
                raw_ref = str(args.get("track_uri") or "").strip()
                query = str(args.get("query") or "").strip()
                label = raw_ref
                if not raw_ref and query:
                    found = await self._client.search_first_item(query, "track")
                    if found is None:
                        return ToolResult.fail(f"No Spotify track found matching '{query}'.")
                    raw_ref = found["uri"]
                    label = found["title"]
                tid = self._extract_track_id(raw_ref)
                if not tid:
                    return ToolResult.fail("Provide track_uri or query for save_track.")
                await self._client.request("PUT", "/me/tracks", params={"ids": tid})
                return ToolResult.ok(f"Saved {label} to your Spotify Liked Songs.")

            if act == "liked_songs":
                data = await self._client.request("GET", "/me/tracks", params={"limit": lim})
                tracks = [
                    it.get("track") for it in (data.get("items") or []) if isinstance(it, dict) and isinstance(it.get("track"), dict)
                ]
                if not tracks:
                    return ToolResult.ok("No Liked Songs found in your Spotify library.")
                lines = [f"Your Spotify Liked Songs ({len(tracks)}):"] + [f"- {_format_track_line(t)}" for t in tracks]
                return ToolResult.ok("\n".join(lines))

            if act == "recently_played":
                data = await self._client.request("GET", "/me/player/recently-played", params={"limit": lim})
                items = data.get("items") or []
                tracks = [it.get("track") for it in items if isinstance(it, dict) and isinstance(it.get("track"), dict)]
                if not tracks:
                    return ToolResult.ok("No recently played Spotify tracks found.")
                lines = [f"Recently played on Spotify ({len(tracks)}):"] + [f"- {_format_track_line(t)}" for t in tracks]
                return ToolResult.ok("\n".join(lines))

            if act == "top_tracks":
                tr = str(args.get("time_range") or "medium_term").strip().lower()
                if tr not in ("short_term", "medium_term", "long_term"):
                    tr = "medium_term"
                data = await self._client.request("GET", "/me/top/tracks", params={"time_range": tr, "limit": lim})
                tracks = [t for t in (data.get("items") or []) if isinstance(t, dict)]
                if not tracks:
                    return ToolResult.ok("No top tracks available yet on Spotify.")
                lines = [f"Your top Spotify tracks ({tr}, {len(tracks)}):"] + [
                    f"- {_format_track_line(t)}" for t in tracks
                ]
                return ToolResult.ok("\n".join(lines))

            if act == "top_artists":
                tr = str(args.get("time_range") or "medium_term").strip().lower()
                if tr not in ("short_term", "medium_term", "long_term"):
                    tr = "medium_term"
                data = await self._client.request("GET", "/me/top/artists", params={"time_range": tr, "limit": lim})
                artists = [a for a in (data.get("items") or []) if isinstance(a, dict)]
                if not artists:
                    return ToolResult.ok("No top artists available yet on Spotify.")
                lines = [f"Your top Spotify artists ({tr}, {len(artists)}):"]
                for a in artists:
                    genres = ", ".join((a.get("genres") or [])[:3])
                    lines.append(f"- {a.get('name')}{f' ({genres})' if genres else ''} uri={a.get('uri')}")
                return ToolResult.ok("\n".join(lines))

            return ToolResult.fail(f"Unsupported spotify_library action '{act}'.")
        except SpotifyError as exc:
            return ToolResult.fail(str(exc))
        except Exception as exc:
            return ToolResult.fail(f"Spotify library error: {exc}")


def spotify_tools(
    client: SpotifyClient,
    *,
    open_url_fn: Callable[[str], bool] | None = None,
) -> list[JarvisTool]:
    """Returns both Spotify tools ready to register in ToolRegistry."""
    return [
        SpotifyControlTool(client, open_url_fn=open_url_fn),
        SpotifyLibraryTool(client),
    ]
