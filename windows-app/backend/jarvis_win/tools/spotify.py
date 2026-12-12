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
from dataclasses import dataclass, field
import json
import logging
import os
import re
import shutil
import socket
import subprocess
import sys
import time
import urllib.parse
import webbrowser
from pathlib import Path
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


_GENERIC_PC_NAMES = frozenset({"windows", "pc", "desktop", "computer", "jarvis", "jarvis pc", "device"})

_COMMON_LOCAL_DEVICE_ALIASES = (
    "this device",
    "my device",
    "here",
    "hier",
    "local",
    "dieses gerät",
    "dieses geraet",
    "auf diesem gerät",
    "auf diesem geraet",
)

_WINDOWS_LOCAL_PHRASES = (
    "this pc",
    "my pc",
    "this computer",
    "my computer",
    "this desktop",
    "dieser pc",
    "dieser rechner",
    "mein pc",
    "mein rechner",
)

_WINDOWS_LOCAL_EXACT = frozenset({"pc", "computer", "desktop", "windows", "laptop", "rechner"})


def default_local_pc_name_hints(settings: Any = None) -> list[str]:
    hints: list[str] = []
    seen: set[str] = set()
    for raw in (
        socket.gethostname() if hasattr(socket, "gethostname") else "",
        os.environ.get("COMPUTERNAME", ""),
        getattr(settings, "device_name", "") if settings is not None else "",
    ):
        val = str(raw or "").strip()
        low = val.lower()
        if val and low not in seen:
            seen.add(low)
            hints.append(val)
    return hints


def is_local_pc_device_hint(
    device_hint: str | None,
    local_name_hints: list[str] | None = None,
) -> bool:
    q = str(device_hint or "").strip().lower()
    if not q:
        return True
    if any(q == alias or alias in q for alias in _COMMON_LOCAL_DEVICE_ALIASES):
        return True
    if any(q == alias or alias in q for alias in _WINDOWS_LOCAL_PHRASES):
        return True
    if q in _WINDOWS_LOCAL_EXACT:
        return True
    clean_hints = [
        str(h or "").strip().lower()
        for h in (local_name_hints or [])
        if len(str(h or "").strip()) >= 3 and str(h or "").strip().lower() not in _GENERIC_PC_NAMES
    ]
    return any(q == h or (len(q) >= 3 and (h in q or q in h)) for h in clean_hints)


def find_local_computer_device(
    devices: list[dict[str, Any]],
    local_name_hints: list[str] | None = None,
) -> dict[str, Any] | None:
    """
    Selects THIS local Windows PC from Spotify Connect `/me/player/devices` without ever
    falling back to unrelated remote TVs, FireTVs, Cast receivers, smart speakers, or phones.
    """
    if not devices:
        return None
    clean_hints = [
        str(h or "").strip().lower()
        for h in (local_name_hints or [])
        if len(str(h or "").strip()) >= 3 and str(h or "").strip().lower() not in _GENERIC_PC_NAMES
    ]

    # 1. Exact case-insensitive name match against hostname / device_name
    for hint in clean_hints:
        for d in devices:
            if str(d.get("name") or "").strip().lower() == hint and str(d.get("id") or "").strip():
                return d

    # 2. Substring name match restricted to Computer devices
    for hint in clean_hints:
        for d in devices:
            if str(d.get("type") or "").strip().lower() != "computer":
                continue
            name = str(d.get("name") or "").strip().lower()
            if len(name) >= 3 and (hint in name or name in hint) and str(d.get("id") or "").strip():
                return d

    # 3. Active Computer device
    for d in devices:
        if (
            str(d.get("type") or "").strip().lower() == "computer"
            and bool(d.get("is_active"))
            and str(d.get("id") or "").strip()
        ):
            return d

    # 4. Any awake Computer device (never TV / CastVideo / Speaker / Smartphone)
    for d in devices:
        if str(d.get("type") or "").strip().lower() == "computer" and str(d.get("id") or "").strip():
            return d

    return None


def match_connect_device(devices: list[dict[str, Any]], hint: str) -> dict[str, Any] | None:
    q = str(hint or "").strip().lower()
    if not q or not devices:
        return None
    for d in devices:
        if str(d.get("id") or "").strip().lower() == q:
            return d
    for d in devices:
        if str(d.get("name") or "").strip().lower() == q:
            return d
    for d in devices:
        name = str(d.get("name") or "").strip().lower()
        if name and (q in name or name in q):
            return d

    if any(k in q for k in ("phone", "handy", "smartphone", "mobile", "iphone")):
        for d in devices:
            if str(d.get("type") or "").strip().lower() == "smartphone":
                return d
    if any(k in q for k in ("tablet", "ipad")):
        for d in devices:
            if str(d.get("type") or "").strip().lower() == "tablet":
                return d
    if any(re.search(rf"(^|\b){re.escape(k)}(\b|$)", q) for k in ("pc", "computer", "desktop", "windows", "laptop", "rechner", "mac")):
        for d in devices:
            if str(d.get("type") or "").strip().lower() == "computer":
                return d
    if any(k in q for k in ("speaker", "echo", "alexa", "sonos", "lautsprecher")):
        for d in devices:
            if str(d.get("type") or "").strip().lower() == "speaker":
                return d
    if any(k in q for k in ("tv", "television", "fernseher", "firetv", "fire tv", "chromecast")):
        for d in devices:
            if str(d.get("type") or "").strip().lower() in ("tv", "castvideo"):
                return d
    return None


def _select_best_track_item(items: list[dict[str, Any]], query: str) -> dict[str, Any] | None:
    if not items:
        return None
    q_low = str(query or "").lower()
    part_match = re.search(r"\b(?:part|pt\.?)\s*(\d+)\b", q_low)
    if part_match:
        num = re.escape(part_match.group(1))
        part_re = re.compile(rf"\b(?:part|pt\.?)\s*{num}\b", re.IGNORECASE)
        for it in items:
            if it.get("uri") and part_re.search(str(it.get("name") or "")):
                return it
    for qualifier in ("remix", "acoustic", "live", "instrumental"):
        if re.search(rf"\b{qualifier}\b", q_low):
            for it in items:
                if it.get("uri") and qualifier in str(it.get("name") or "").lower():
                    return it
    return items[0]


def _launch_local_spotify_desktop() -> bool:
    """Launches the local Spotify desktop app on Windows so it registers with Spotify Connect."""
    candidates: list[Path] = []
    appdata = os.environ.get("APPDATA", "")
    local_appdata = os.environ.get("LOCALAPPDATA", "")
    if appdata:
        candidates.append(Path(appdata) / "Spotify" / "Spotify.exe")
    if local_appdata:
        candidates.append(Path(local_appdata) / "Microsoft" / "WindowsApps" / "Spotify.exe")
    which_exe = shutil.which("spotify")
    if which_exe:
        candidates.append(Path(which_exe))

    creationflags = 0
    if sys.platform == "win32":
        creationflags = getattr(subprocess, "DETACHED_PROCESS", 0) | getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)

    for cand in candidates:
        try:
            if cand.is_file():
                subprocess.Popen(
                    [str(cand)],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    creationflags=creationflags,
                )
                return True
        except Exception as exc:
            log.debug("Failed launching Spotify candidate %s: %s", cand, exc)

    if sys.platform == "win32":
        try:
            import winreg  # type: ignore

            with winreg.OpenKey(winreg.HKEY_CLASSES_ROOT, "spotify"):
                pass
            os.startfile("spotify:")  # type: ignore[attr-defined]
            return True
        except Exception:
            return False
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


def _extract_spotify_track_id(uri_or_id: str) -> str:
    s = str(uri_or_id or "").strip()
    if s.startswith("spotify:track:"):
        return s.split(":")[-1]
    if "/track/" in s:
        return s.split("/track/", 1)[1].split("?", 1)[0].strip("/")
    return s


def _normalize_spotify_track_uri(uri_or_id: str) -> str:
    s = str(uri_or_id or "").strip()
    if not s:
        return ""
    if s.startswith("spotify:"):
        return s
    tid = _extract_spotify_track_id(s)
    return f"spotify:track:{tid}" if tid else ""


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
        """Resolves a Spotify Connect device ID, name, or type alias."""
        hint = str(device_hint or "").strip()
        if not hint:
            return None, ""
        data = await self.request("GET", "/me/player/devices")
        devices = data.get("devices") or []
        matched = match_connect_device(devices, hint)
        if matched is not None:
            return str(matched.get("id") or ""), str(matched.get("name") or hint)
        return hint, hint

    async def search_first_item(
        self, query: str, search_type: str = "track"
    ) -> dict[str, Any] | None:
        st = (search_type or "track").strip().lower()
        if st not in ("track", "album", "artist", "playlist"):
            st = "track"
        data = await self.request("GET", "/search", params={"q": query, "type": st, "limit": 5})
        bucket = data.get(f"{st}s") or {}
        items = [it for it in (bucket.get("items") or []) if isinstance(it, dict)]
        if not items:
            return None
        first = (_select_best_track_item(items, query) if st == "track" else items[0]) or items[0]
        uri = str(first.get("uri") or "")
        ext_url = str((first.get("external_urls") or {}).get("spotify") or "") or spotify_uri_to_web_url(uri)
        title = str(first.get("name") or query)
        if st == "track":
            artists = ", ".join(str(a.get("name") or "") for a in (first.get("artists") or []) if a.get("name"))
            if artists:
                title = f"{title} by {artists}"
        return {"uri": uri, "url": ext_url, "title": title, "type": st, "raw": first}

    async def create_playlist(
        self,
        name: str,
        *,
        description: str = "Created by J.A.R.V.I.S.",
        public: bool = False,
    ) -> dict[str, Any]:
        """Creates a playlist using 2026 POST /v1/me/playlists with automatic 404/405 fallback to /v1/users/{id}/playlists."""
        body = {
            "name": str(name).strip(),
            "description": str(description or "Created by J.A.R.V.I.S."),
            "public": bool(public),
        }
        try:
            return await self.request("POST", "/me/playlists", json_body=body)
        except SpotifyError as exc:
            if exc.status_code not in (404, 405):
                raise
            me = await self.request("GET", "/me")
            uid = str(me.get("id") or "").strip()
            if not uid:
                raise SpotifyError("Could not determine Spotify user ID.")
            return await self.request(
                "POST",
                f"/users/{urllib.parse.quote(uid, safe='')}/playlists",
                json_body=body,
            )

    async def get_playlist_tracks(
        self, playlist_id: str, *, limit: int = 10
    ) -> list[dict[str, Any]]:
        """Reads playlist tracks via 2026 GET /v1/playlists/{id}/items (parsing item|track) with 404/405 fallback to /tracks."""
        q_pid = urllib.parse.quote(str(playlist_id or "").strip(), safe="")
        try:
            data = await self.request("GET", f"/playlists/{q_pid}/items", params={"limit": limit})
        except SpotifyError as exc:
            if exc.status_code not in (404, 405):
                raise
            data = await self.request("GET", f"/playlists/{q_pid}/tracks", params={"limit": limit})
        rows = data.get("items") or []
        tracks: list[dict[str, Any]] = []
        for row in rows:
            if not isinstance(row, dict):
                continue
            item = row.get("item") or row.get("track")
            if isinstance(item, dict):
                tracks.append(item)
        return tracks

    async def add_tracks_to_playlist(
        self, playlist_id: str, uris: list[str] | str
    ) -> dict[str, Any]:
        """Adds tracks via 2026 POST /v1/playlists/{id}/items (chunked by 100) with 404/405 fallback to /tracks."""
        q_pid = urllib.parse.quote(str(playlist_id or "").strip(), safe="")
        raw_list = [uris] if isinstance(uris, str) else list(uris or [])
        seen: set[str] = set()
        norm_uris: list[str] = []
        for x in raw_list:
            u = _normalize_spotify_track_uri(x)
            if u and u not in seen:
                seen.add(u)
                norm_uris.append(u)
        if not norm_uris:
            raise SpotifyError("No valid Spotify track URIs provided.")
        last: dict[str, Any] = {}
        for i in range(0, len(norm_uris), 100):
            chunk = norm_uris[i : i + 100]
            try:
                last = await self.request(
                    "POST",
                    f"/playlists/{q_pid}/items",
                    json_body={"uris": chunk},
                )
            except SpotifyError as exc:
                if exc.status_code not in (404, 405):
                    raise
                last = await self.request(
                    "POST",
                    f"/playlists/{q_pid}/tracks",
                    json_body={"uris": chunk},
                )
        return last

    async def remove_tracks_from_playlist(
        self, playlist_id: str, uris: list[str] | str
    ) -> dict[str, Any]:
        """Removes tracks via 2026 DELETE /v1/playlists/{id}/items (chunked by 100) with 400/404/405 fallback to /tracks."""
        q_pid = urllib.parse.quote(str(playlist_id or "").strip(), safe="")
        raw_list = [uris] if isinstance(uris, str) else list(uris or [])
        seen: set[str] = set()
        norm_uris: list[str] = []
        for x in raw_list:
            u = _normalize_spotify_track_uri(x)
            if u and u not in seen:
                seen.add(u)
                norm_uris.append(u)
        if not norm_uris:
            raise SpotifyError("No valid Spotify track URIs provided to remove.")
        last: dict[str, Any] = {}
        for i in range(0, len(norm_uris), 100):
            chunk = norm_uris[i : i + 100]
            uri_objs = [{"uri": u} for u in chunk]
            try:
                last = await self.request(
                    "DELETE",
                    f"/playlists/{q_pid}/items",
                    json_body={"items": uri_objs},
                )
            except SpotifyError as exc:
                if exc.status_code not in (400, 404, 405):
                    raise
                last = await self.request(
                    "DELETE",
                    f"/playlists/{q_pid}/tracks",
                    json_body={"tracks": uri_objs},
                )
        return last

    async def save_tracks(self, track_ids_or_uris: list[str] | str) -> dict[str, Any]:
        """Saves tracks via 2026 PUT /v1/me/library?uris=spotify:track:... with 400/404/405 fallback to PUT /v1/me/tracks."""
        raw_list = [track_ids_or_uris] if isinstance(track_ids_or_uris, str) else list(track_ids_or_uris or [])
        norm_uris: list[str] = []
        bare_ids: list[str] = []
        for raw in raw_list:
            uri = _normalize_spotify_track_uri(raw)
            tid = _extract_spotify_track_id(raw)
            if uri:
                norm_uris.append(uri)
            if tid:
                bare_ids.append(tid)
        if not norm_uris:
            raise SpotifyError("No valid Spotify track IDs or URIs provided.")
        try:
            return await self.request(
                "PUT",
                "/me/library",
                params={"uris": ",".join(norm_uris)},
            )
        except SpotifyError as exc:
            if exc.status_code not in (400, 404, 405):
                raise
            return await self.request(
                "PUT",
                "/me/tracks",
                params={"ids": ",".join(bare_ids)},
            )

    async def run_full_health_check(self) -> dict[str, Any]:
        """Runs live non-destructive checks for OAuth Token, Profile, Playback State, Connect Devices, Playlists & Search."""
        if not self.is_connected():
            return {
                "connected": False,
                "ok": False,
                "summary": "Spotify is not connected.",
                "checks": [
                    {
                        "service": "spotify",
                        "key": "spotify_oauth",
                        "name": "Spotify OAuth Token",
                        "ok": False,
                        "status": "skipped",
                        "detail": "Not connected.",
                    }
                ],
            }

        checks: list[dict[str, Any]] = []
        try:
            await self.get_access_token(force_refresh=True)
            checks.append(
                {
                    "service": "spotify",
                    "key": "spotify_oauth",
                    "name": "Spotify OAuth Token",
                    "ok": True,
                    "status": "ok",
                    "detail": "Access token valid",
                }
            )
        except Exception as exc:
            checks.append(
                {
                    "service": "spotify",
                    "key": "spotify_oauth",
                    "name": "Spotify OAuth Token",
                    "ok": False,
                    "status": "error",
                    "detail": str(exc),
                }
            )
            return {
                "connected": True,
                "ok": False,
                "summary": "Spotify: 0/1 checks passed (OAuth token refresh failed).",
                "checks": checks,
            }

        async def _check_profile() -> dict[str, Any]:
            try:
                me = await self.request("GET", "/me")
                name = str(me.get("display_name") or me.get("id") or "Spotify Account").strip()
                tier = str(me.get("product") or "").strip()
                detail = f"Signed in as {name}" + (f" ({tier})" if tier else "")
                return {"service": "spotify", "key": "spotify_profile", "name": "Spotify Profile", "ok": True, "status": "ok", "detail": detail}
            except Exception as exc:
                return {"service": "spotify", "key": "spotify_profile", "name": "Spotify Profile", "ok": False, "status": "error", "detail": str(exc)}

        async def _check_playback() -> dict[str, Any]:
            try:
                pb = await self.request("GET", "/me/player")
                item = pb.get("item") if isinstance(pb, dict) else None
                if isinstance(item, dict) and item.get("name"):
                    state = "Playing" if pb.get("is_playing") else "Paused"
                    detail = f"{state}: {item.get('name')}"
                else:
                    detail = "Playback state reachable (idle)"
                return {"service": "spotify", "key": "spotify_playback", "name": "Spotify Playback State", "ok": True, "status": "ok", "detail": detail}
            except Exception as exc:
                return {"service": "spotify", "key": "spotify_playback", "name": "Spotify Playback State", "ok": False, "status": "error", "detail": str(exc)}

        async def _check_devices() -> dict[str, Any]:
            try:
                res = await self.request("GET", "/me/player/devices")
                devs = res.get("devices") or []
                return {
                    "service": "spotify",
                    "key": "spotify_devices",
                    "name": "Spotify Connect Devices",
                    "ok": True,
                    "status": "ok",
                    "detail": f"{len(devs)} Connect device(s) detected",
                }
            except Exception as exc:
                return {"service": "spotify", "key": "spotify_devices", "name": "Spotify Connect Devices", "ok": False, "status": "error", "detail": str(exc)}

        async def _check_playlists() -> dict[str, Any]:
            try:
                res = await self.request("GET", "/me/playlists", params={"limit": 5})
                items = res.get("items") or []
                return {
                    "service": "spotify",
                    "key": "spotify_playlists",
                    "name": "Spotify Playlists",
                    "ok": True,
                    "status": "ok",
                    "detail": f"Playlists reachable ({len(items)} sampled)",
                }
            except Exception as exc:
                return {"service": "spotify", "key": "spotify_playlists", "name": "Spotify Playlists", "ok": False, "status": "error", "detail": str(exc)}

        async def _check_search() -> dict[str, Any]:
            try:
                res = await self.request("GET", "/search", params={"q": "Daft Punk", "type": "track", "limit": 1})
                cnt = len(((res.get("tracks") or {}).get("items") or []))
                return {
                    "service": "spotify",
                    "key": "spotify_search",
                    "name": "Spotify Search",
                    "ok": True,
                    "status": "ok",
                    "detail": f"Catalog search reachable ({cnt} result sampled)",
                }
            except Exception as exc:
                return {"service": "spotify", "key": "spotify_search", "name": "Spotify Search", "ok": False, "status": "error", "detail": str(exc)}

        prof_c, pb_c, dev_c, pl_c, search_c = await asyncio.gather(
            _check_profile(),
            _check_playback(),
            _check_devices(),
            _check_playlists(),
            _check_search(),
        )
        checks.extend([prof_c, pb_c, dev_c, pl_c, search_c])
        passed = sum(1 for c in checks if c["ok"])
        return {
            "connected": True,
            "ok": passed == len(checks),
            "summary": f"Spotify: {passed}/{len(checks)} checks passed",
            "checks": checks,
        }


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
        launch_app_fn: Callable[[], bool] | None = None,
        sleep_fn: Callable[[float], Awaitable[None]] | None = None,
        local_name_hints_fn: Callable[[], list[str]] | None = None,
    ) -> None:
        self._client = client
        self._open_url = open_url_fn or _open_spotify_fallback_url
        self._launch_app = launch_app_fn or _launch_local_spotify_desktop
        self._sleep = sleep_fn or asyncio.sleep
        self._local_name_hints_fn = local_name_hints_fn

    def _get_local_hints(self, ctx: ToolContext) -> list[str]:
        if self._local_name_hints_fn is not None:
            return list(self._local_name_hints_fn())
        settings = getattr(ctx.settings_store, "current", None) if ctx.settings_store is not None else None
        return default_local_pc_name_hints(settings)

    async def _wake_local_pc_device(
        self,
        local_hints: list[str],
        *,
        max_polls: int = 10,
    ) -> tuple[dict[str, Any] | None, bool]:
        launched = await asyncio.to_thread(self._launch_app)
        if not launched:
            return None, False
        for attempt in range(max_polls):
            await self._sleep(0.8 if attempt == 0 else 0.45)
            try:
                polled = await self._client.request("GET", "/me/player/devices")
                found = find_local_computer_device(polled.get("devices") or [], local_hints)
                if found is not None:
                    return found, True
            except SpotifyError:
                continue
        return None, True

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
                raw_device_hint = str(args.get("device_id") or "").strip()
                resolved_item: dict[str, Any] | None = None
                if not uri and query:
                    resolved_item = await self._client.search_first_item(query, search_type)
                    if resolved_item is None:
                        return ToolResult.fail(f"No Spotify {search_type} found matching '{query}'.")
                    uri = resolved_item["uri"]

                body: dict[str, Any] | None = None
                if uri:
                    if ":track:" in uri or ":episode:" in uri:
                        body = {"uris": [uri]}
                    else:
                        body = {"context_uri": uri}

                fallback_url = (
                    resolved_item["url"]
                    if resolved_item
                    else (spotify_uri_to_web_url(uri) if uri else SPOTIFY_WEB_URL)
                )
                label = resolved_item["title"] if resolved_item else (uri or "current playback")
                local_hints = self._get_local_hints(ctx)
                wants_local = is_local_pc_device_hint(raw_device_hint, local_hints)

                # Inspect Connect devices when available so local playback prefers THIS PC (waking
                # Spotify Desktop if closed) instead of failing or hijacking an idle TV/FireTV/speaker.
                devices_available = False
                devices: list[dict[str, Any]] = []
                try:
                    dev_data = await self._client.request("GET", "/me/player/devices")
                    devices = [d for d in (dev_data.get("devices") or []) if isinstance(d, dict)]
                    devices_available = True
                except SpotifyError:
                    devices_available = False

                dev_id: str | None = None
                dev_name: str = ""
                woke_local_app = False

                if devices_available:
                    if not wants_local:
                        matched = match_connect_device(devices, raw_device_hint)
                        if matched is not None:
                            dev_id = str(matched.get("id") or "")
                            dev_name = str(matched.get("name") or raw_device_hint)
                        else:
                            avail = ", ".join(str(d.get("name") or "") for d in devices if d.get("name")) or "none"
                            return ToolResult.fail(
                                f"No Spotify Connect device matched '{raw_device_hint}'. Available: {avail}."
                            )
                    else:
                        local_dev = find_local_computer_device(devices, local_hints)
                        if local_dev is not None:
                            dev_id = str(local_dev.get("id") or "")
                            dev_name = str(local_dev.get("name") or "")
                        elif not uri and not query and not raw_device_hint:
                            active_dev = next((d for d in devices if d.get("is_active") and d.get("id")), None)
                            if active_dev is not None:
                                dev_id = str(active_dev.get("id") or "")
                                dev_name = str(active_dev.get("name") or "")
                        if not dev_id:
                            woke_dev, woke_local_app = await self._wake_local_pc_device(local_hints)
                            if woke_dev is not None:
                                dev_id = str(woke_dev.get("id") or "")
                                dev_name = str(woke_dev.get("name") or "")
                            else:
                                # Never hijack an idle remote FireTV/TV/speaker: open Spotify directly on this PC.
                                opened = await asyncio.to_thread(self._open_url, fallback_url)
                                if opened:
                                    return ToolResult.ok(
                                        f"Opened {label} in Spotify on this PC (Spotify Connect did not detect this PC as active yet).",
                                        data={
                                            "local_fallback": True,
                                            "woke_local_app": woke_local_app,
                                            "url": fallback_url,
                                            "uri": uri,
                                            "opened": True,
                                        },
                                    )
                                return ToolResult.fail(
                                    "Could not wake a local Spotify Connect device on this PC. Open Spotify on your PC and try again."
                                )
                elif raw_device_hint and not wants_local:
                    dev_id, dev_name = raw_device_hint, raw_device_hint

                async def _attempt_play(target_id: str | None) -> None:
                    p = {"device_id": target_id} if target_id else None
                    await self._client.request("PUT", "/me/player/play", params=p, json_body=body)

                try:
                    try:
                        await _attempt_play(dev_id)
                    except SpotifyError as first_exc:
                        if isinstance(first_exc, SpotifyPremiumRequiredError):
                            raise
                        if wants_local and first_exc.status_code in (404, 502, 503):
                            if not woke_local_app:
                                woke_dev, woke_local_app = await self._wake_local_pc_device(local_hints)
                                if woke_dev is not None:
                                    dev_id = str(woke_dev.get("id") or "")
                                    dev_name = str(woke_dev.get("name") or "")
                            if dev_id:
                                await self._sleep(0.45)
                                try:
                                    await self._client.request(
                                        "PUT",
                                        "/me/player",
                                        json_body={"device_ids": [dev_id], "play": False},
                                    )
                                except SpotifyError:
                                    pass
                                await self._sleep(0.25)
                                await _attempt_play(dev_id)
                            else:
                                raise
                        else:
                            raise

                    where = f" on {dev_name}" if dev_name else ""
                    return ToolResult.ok(
                        f"Playing {label} on Spotify{where}.",
                        data={"uri": uri, "device_id": dev_id, "device": dev_name, "woke_local_app": woke_local_app},
                    )
                except SpotifyPremiumRequiredError:
                    opened = await asyncio.to_thread(self._open_url, fallback_url)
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
                local_hints = self._get_local_hints(ctx)
                dev_id: str | None = None
                dev_name: str = ""
                if is_local_pc_device_hint(dev_hint, local_hints):
                    try:
                        dev_data = await self._client.request("GET", "/me/player/devices")
                        local_dev = find_local_computer_device(dev_data.get("devices") or [], local_hints)
                    except SpotifyError:
                        local_dev = None
                    if local_dev is None:
                        local_dev, _ = await self._wake_local_pc_device(local_hints)
                    if local_dev is not None:
                        dev_id = str(local_dev.get("id") or "")
                        dev_name = str(local_dev.get("name") or dev_hint)
                else:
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


# =============================================================================
# AI PLAYLIST PLANNER & PARALLEL TRACK RESOLVER HELPERS (v6.11.0)
# =============================================================================

DEFAULT_PLAYLIST_TRACK_COUNT = 15
MIN_PLAYLIST_TRACK_COUNT = 5
MAX_PLAYLIST_TRACK_COUNT = 40
MAX_PARALLEL_SEARCH_CONCURRENCY = 5

_UNWANTED_COVER_MARKERS: tuple[str, ...] = (
    "karaoke", "tribute", "instrumental", "lullaby", "ringtone", "8-bit",
    "8 bit", "chipmunk", "sped up", "slowed", "reverb", "cover version",
    "originally performed by", "made famous by", "piano version", "music box",
)

PLAYLIST_PLANNER_SYSTEM_PROMPT = (
    "You are J.A.R.V.I.S., an expert music curator and DJ designing cohesive, real Spotify playlists. "
    "Recommend ONLY real, widely available songs on Spotify with exact official track titles and primary artist names. "
    "Never invent fake tracks, never repeat songs, respect pacing/energy arc, and return ONLY valid raw JSON with zero markdown."
)


@dataclass
class PlannedPlaylistTrack:
    title: str
    artist: str = ""
    reason: str = ""
    uri: str = ""


@dataclass
class PlaylistPlan:
    title: str
    description: str = ""
    vibe_summary: str = ""
    energy_arc: str = ""
    tracks: list[PlannedPlaylistTrack] = field(default_factory=list)


@dataclass
class ResolvedPlaylistTrack:
    uri: str
    name: str
    artists: str
    requested_title: str = ""
    requested_artist: str = ""
    reason: str = ""


def _normalize_match_text(s: str) -> str:
    low = str(s or "").lower()
    low = re.sub(r"\([^)]*(remaster|feat|ft\.|deluxe|radio edit|version|mono|stereo)[^)]*\)", " ", low)
    low = re.sub(r"[^\w\s]+", " ", low)
    return re.sub(r"\s+", " ", low).strip()


def _strip_json_fences(raw: str) -> str:
    s = str(raw or "").strip()
    if s.startswith("```"):
        nl = s.find("\n")
        if nl >= 0:
            s = s[nl + 1 :]
        end = s.rfind("```")
        if end >= 0:
            s = s[:end]
        s = s.strip()
    if not s.startswith(("{", "[")):
        fo, lo = s.find("{"), s.rfind("}")
        fa, la = s.find("["), s.rfind("]")
        if fo >= 0 and lo > fo and (fa < 0 or fo < fa):
            s = s[fo : lo + 1]
        elif fa >= 0 and la > fa:
            s = s[fa : la + 1]
    return s.strip()


def _parse_track_line(raw: str) -> PlannedPlaylistTrack | None:
    clean = re.sub(r"^\d+[.)]\s*", "", str(raw or "").strip().lstrip("-•").strip()).strip()
    if not clean:
        return None
    if clean.startswith("spotify:track:"):
        return PlannedPlaylistTrack(title="", artist="", uri=clean)
    dash = re.split(r"\s+[—–-]\s+", clean, maxsplit=1)
    if len(dash) == 2:
        return PlannedPlaylistTrack(title=dash[1].strip(), artist=dash[0].strip())
    m_by = re.search(r"\s+by\s+", clean, flags=re.IGNORECASE)
    if m_by:
        t = clean[: m_by.start()].strip()
        a = clean[m_by.end() :].strip()
        if t:
            return PlannedPlaylistTrack(title=t, artist=a)
    return PlannedPlaylistTrack(title=clean, artist="")


def build_taste_context_summary(
    top_tracks: dict[str, Any] | None,
    top_artists: dict[str, Any] | None,
    recently_played: dict[str, Any] | None,
) -> str:
    artists: list[str] = []
    for a in ((top_artists or {}).get("items") or [])[:10]:
        if isinstance(a, dict) and str(a.get("name") or "").strip():
            artists.append(str(a["name"]).strip())
    tracks: list[str] = []
    for t in ((top_tracks or {}).get("items") or [])[:12]:
        if isinstance(t, dict) and str(t.get("name") or "").strip():
            arts = ", ".join(str(x.get("name") or "") for x in (t.get("artists") or []) if isinstance(x, dict) and x.get("name"))
            tracks.append(f"{t['name']} — {arts}" if arts else str(t["name"]))
    recent: list[str] = []
    for row in ((recently_played or {}).get("items") or [])[:8]:
        t = row.get("track") if isinstance(row, dict) else None
        if isinstance(t, dict) and str(t.get("name") or "").strip():
            arts = ", ".join(str(x.get("name") or "") for x in (t.get("artists") or []) if isinstance(x, dict) and x.get("name"))
            recent.append(f"{t['name']} — {arts}" if arts else str(t["name"]))
    lines: list[str] = []
    if artists:
        lines.append("User's favorite Spotify artists: " + ", ".join(dict.fromkeys(artists)))
    if tracks:
        lines.append("User's top Spotify tracks: " + "; ".join(dict.fromkeys(tracks)))
    if recent:
        lines.append("Recently played: " + "; ".join(dict.fromkeys(recent)))
    return "\n".join(lines).strip()


def build_playlist_planner_prompt(
    brief: str,
    *,
    requested_name: str = "",
    track_count: int = DEFAULT_PLAYLIST_TRACK_COUNT,
    energy_arc: str = "",
    taste_summary: str = "",
) -> str:
    lines = [f"Design a cohesive Spotify playlist for this request: {brief}"]
    if requested_name:
        lines.append(f"Requested playlist title: {requested_name}")
    lines.append(f"Target track count: {track_count} songs.")
    if energy_arc:
        lines.append(f"Energy / pacing arc: {energy_arc}.")
    if taste_summary:
        lines.extend(
            [
                "",
                "USER SPOTIFY TASTE PROFILE (blend subtly where it fits the brief; always prioritize the user's explicit genre/era/mood request):",
                taste_summary,
            ]
        )
    lines.extend(
        [
            "",
            "Return ONLY a single raw JSON object with this exact shape:",
            json.dumps(
                {
                    "title": "Short evocative playlist title",
                    "description": "Crisp 1-sentence Spotify description (max 160 chars)",
                    "vibe_summary": "Concise pacing/mood arc note (1 sentence)",
                    "energy_arc": "steady|build_up|cooldown|wave",
                    "tracks": [{"title": "Exact Song Title", "artist": "Primary Artist", "reason": "3-8 word fit note"}],
                },
                indent=2,
            ),
            "Rules:",
            f"- Return exactly {track_count} distinct real tracks widely available on Spotify.",
            "- Limit any single artist to at most 2 tracks unless the user requested a single-artist playlist.",
            "- Sequence the tracks thoughtfully from opener to closer.",
        ]
    )
    return "\n".join(lines).strip()


def parse_playlist_plan_json(raw: str, fallback_name: str = "") -> PlaylistPlan | None:
    cleaned = _strip_json_fences(raw)
    if not cleaned:
        return None
    try:
        obj = json.loads(cleaned)
    except Exception:
        return None
    if not isinstance(obj, dict):
        return None
    title = str(obj.get("title") or obj.get("name") or fallback_name or "J.A.R.V.I.S. Curated Mix").strip()
    description = str(obj.get("description") or "").strip()[:280]
    vibe_summary = str(obj.get("vibe_summary") or "").strip()
    energy_arc = str(obj.get("energy_arc") or "").strip()
    raw_tracks = obj.get("tracks") or obj.get("songs") or []
    if not isinstance(raw_tracks, list):
        return None
    seen: set[str] = set()
    tracks: list[PlannedPlaylistTrack] = []
    for entry in raw_tracks:
        parsed: PlannedPlaylistTrack | None = None
        if isinstance(entry, dict):
            t = str(entry.get("title") or entry.get("name") or "").strip()
            a = str(entry.get("artist") or entry.get("artists") or "").strip()
            r = str(entry.get("reason") or "").strip()
            u = str(entry.get("uri") or "").strip()
            if t or u:
                parsed = PlannedPlaylistTrack(title=t, artist=a, reason=r, uri=u)
        elif isinstance(entry, str):
            parsed = _parse_track_line(entry)
        if parsed is None:
            continue
        key = f"{_normalize_match_text(parsed.title)}|{_normalize_match_text(parsed.artist)}"
        if key != "|" and key not in seen:
            seen.add(key)
            tracks.append(parsed)
    if not tracks:
        return None
    return PlaylistPlan(
        title=title,
        description=description,
        vibe_summary=vibe_summary,
        energy_arc=energy_arc,
        tracks=tracks,
    )


def parse_tracks_input(
    tracks_json: str = "",
    track_uris: str = "",
    single_uri: str = "",
    single_query: str = "",
) -> list[PlannedPlaylistTrack]:
    out: list[PlannedPlaylistTrack] = []
    cleaned = _strip_json_fences(tracks_json)
    if cleaned:
        parsed_json: Any = None
        try:
            parsed_json = json.loads(cleaned)
        except Exception:
            parsed_json = None
        if isinstance(parsed_json, dict):
            parsed_json = parsed_json.get("tracks") or parsed_json.get("songs") or parsed_json.get("uris")
        if isinstance(parsed_json, list):
            for entry in parsed_json:
                if isinstance(entry, dict):
                    t = str(entry.get("title") or entry.get("name") or "").strip()
                    a = str(entry.get("artist") or entry.get("artists") or "").strip()
                    r = str(entry.get("reason") or "").strip()
                    u = str(entry.get("uri") or "").strip()
                    if t or u:
                        out.append(PlannedPlaylistTrack(title=t, artist=a, reason=r, uri=u))
                elif isinstance(entry, str):
                    p = _parse_track_line(entry)
                    if p:
                        out.append(p)
        else:
            for line in re.split(r"[\n;]+", cleaned):
                p = _parse_track_line(line)
                if p:
                    out.append(p)
    if track_uris and str(track_uris).strip():
        for tok in re.split(r"[,;\n\s]+", str(track_uris).strip()):
            c = tok.strip()
            if c:
                out.append(PlannedPlaylistTrack(title="", artist="", uri=_normalize_spotify_track_uri(c)))
    if not out:
        su = str(single_uri or "").strip()
        if su:
            out.append(PlannedPlaylistTrack(title="", artist="", uri=_normalize_spotify_track_uri(su)))
        elif str(single_query or "").strip():
            p = _parse_track_line(str(single_query))
            if p:
                out.append(p)
    return out


def score_track_candidate(item: dict[str, Any], expected_title: str, expected_artist: str) -> int:
    item_name = str(item.get("name") or "").strip()
    artist_list = [str(a.get("name") or "").strip() for a in (item.get("artists") or []) if isinstance(a, dict) and a.get("name")]
    norm_name = _normalize_match_text(item_name)
    norm_artists = _normalize_match_text(", ".join(artist_list))
    norm_exp_title = _normalize_match_text(expected_title)
    norm_exp_artist = _normalize_match_text(expected_artist)

    score = 0
    if norm_exp_title:
        if norm_name == norm_exp_title:
            score += 55
        elif norm_name.startswith(norm_exp_title) or norm_exp_title.startswith(norm_name):
            score += 35
        elif norm_exp_title in norm_name or norm_name in norm_exp_title:
            score += 24
        else:
            exp_w = {w for w in norm_exp_title.split() if len(w) >= 2}
            item_w = {w for w in norm_name.split() if len(w) >= 2}
            if exp_w:
                score += int((len(exp_w & item_w) * 24) / len(exp_w))

    if norm_exp_artist:
        norm_artist_names = [_normalize_match_text(a) for a in artist_list if a]
        if any(a == norm_exp_artist for a in norm_artist_names):
            score += 50
        elif any(norm_exp_artist in a or a in norm_exp_artist for a in norm_artist_names) or norm_exp_artist in norm_artists:
            score += 35
        else:
            exp_w = {w for w in norm_exp_artist.split() if len(w) >= 2}
            item_w = {w for w in norm_artists.split() if len(w) >= 2}
            overlap = len(exp_w & item_w)
            score += int((overlap * 22) / len(exp_w)) if overlap and exp_w else -20

    combined_exp = f"{norm_exp_title} {norm_exp_artist}"
    combined_item = f"{norm_name} {norm_artists}"
    for marker in _UNWANTED_COVER_MARKERS:
        if marker in combined_item and marker not in combined_exp:
            score -= 45
            break

    pop = max(0, min(100, int(item.get("popularity") or 0)))
    score += pop // 10
    return score


def select_best_planned_track_candidate(
    items: list[dict[str, Any]], expected_title: str, expected_artist: str
) -> dict[str, Any] | None:
    best: dict[str, Any] | None = None
    best_score = -10_000
    for item in items:
        if not isinstance(item, dict) or not str(item.get("uri") or "").strip():
            continue
        sc = score_track_candidate(item, expected_title, expected_artist)
        if sc > best_score:
            best_score = sc
            best = item
    return best


def deduplicate_resolved_tracks(tracks: list[ResolvedPlaylistTrack]) -> list[ResolvedPlaylistTrack]:
    seen_uris: set[str] = set()
    seen_keys: set[str] = set()
    out: list[ResolvedPlaylistTrack] = []
    for t in tracks:
        if not t.uri or t.uri in seen_uris:
            continue
        seen_uris.add(t.uri)
        primary_artist = t.artists.split(",")[0].strip() if t.artists else ""
        key = f"{_normalize_match_text(t.name)}|{_normalize_match_text(primary_artist)}"
        if key != "|" and key in seen_keys:
            continue
        seen_keys.add(key)
        out.append(t)
    return out


class SpotifyLibraryTool(JarvisTool):
    spec = ToolSpec(
        name="spotify_library",
        description=(
            "Search Spotify, plan & create AI-curated playlists from a brief + taste profile, "
            "batch add/remove tracks, like songs, and browse playlists/liked/recent/top music."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "action",
                "string",
                "Spotify library or playlist-planner action.",
                required=True,
                enum=[
                    "plan_playlist",
                    "create_curated_playlist",
                    "search",
                    "playlists",
                    "playlist_tracks",
                    "create_playlist",
                    "add_to_playlist",
                    "remove_from_playlist",
                    "like_current",
                    "save_track",
                    "liked_songs",
                    "recently_played",
                    "top_tracks",
                    "top_artists",
                ],
            ),
            ToolParam("prompt", "string", "Playlist brief: mood, genres, eras, activity, or seed artists (for plan_playlist / create_curated_playlist)."),
            ToolParam("query", "string", "Search query, playlist brief fallback, or track lookup."),
            ToolParam("search_type", "string", "Comma-separated types for search: track, artist, album, playlist (default track)."),
            ToolParam("playlist_id", "string", "Playlist ID or name for playlist_tracks / add_to_playlist / remove_from_playlist."),
            ToolParam("name", "string", "Playlist title for plan/create, or natural title lookup for playlist_tracks/add/remove."),
            ToolParam("description", "string", "Optional playlist description."),
            ToolParam("tracks_json", "string", "Optional JSON array of tracks ({title, artist} or 'Artist - Track' or Spotify URIs) for batch create/add/remove."),
            ToolParam("track_uris", "string", "Optional comma-separated Spotify track URIs for batch add/remove."),
            ToolParam("track_uri", "string", "Single track URI or ID for save_track / add_to_playlist / remove_from_playlist."),
            ToolParam("track_count", "integer", "Target song count for plan_playlist / create_curated_playlist (5-40, default 15)."),
            ToolParam("use_taste_profile", "boolean", "Personalize planned playlists with Spotify top tracks/artists & recent plays (default true)."),
            ToolParam("energy_arc", "string", "Optional pacing arc for planned playlists.", enum=["steady", "build_up", "cooldown", "wave"]),
            ToolParam("auto_play", "boolean", "Immediately start playing the created playlist (default false)."),
            ToolParam("public", "boolean", "Whether a newly created playlist is public (default false)."),
            ToolParam("device", "string", "Optional Spotify Connect device name when auto_play=true."),
            ToolParam("time_range", "string", "Time range for top_tracks/top_artists: short_term, medium_term, long_term."),
            ToolParam("limit", "integer", "Max items to return (default 10, max 50)."),
        ],
    )

    def __init__(
        self,
        client: SpotifyClient,
        *,
        open_url_fn: Callable[[str], bool] | None = None,
        planner_fn: Callable[[str, str], Awaitable[str]] | None = None,
        play_playlist_fn: Callable[[str, str, ToolContext], Awaitable[ToolResult]] | None = None,
    ) -> None:
        self._client = client
        self._open_url = open_url_fn
        self._planner_fn = planner_fn
        self._play_playlist_fn = play_playlist_fn

    async def _fetch_taste_context(self) -> str:
        async def _safe_get(path: str, params: dict[str, Any]) -> dict[str, Any] | None:
            try:
                return await self._client.request("GET", path, params=params)
            except Exception:
                return None

        top_tracks, top_artists, recent = await asyncio.gather(
            _safe_get("/me/top/tracks", {"time_range": "medium_term", "limit": 15}),
            _safe_get("/me/top/artists", {"time_range": "medium_term", "limit": 12}),
            _safe_get("/me/player/recently-played", {"limit": 12}),
        )
        return build_taste_context_summary(top_tracks, top_artists, recent)

    async def _generate_plan(
        self,
        ctx: ToolContext,
        *,
        brief: str,
        requested_name: str,
        track_count: int,
        use_taste_profile: bool,
        energy_arc: str,
    ) -> tuple[PlaylistPlan | None, bool, str]:
        taste_block = await self._fetch_taste_context() if use_taste_profile else ""
        taste_used = bool(taste_block)
        prompt = build_playlist_planner_prompt(
            brief,
            requested_name=requested_name,
            track_count=track_count,
            energy_arc=energy_arc,
            taste_summary=taste_block,
        )
        try:
            if self._planner_fn is not None:
                raw_json = await self._planner_fn(prompt, PLAYLIST_PLANNER_SYSTEM_PROMPT)
            else:
                gemini = ctx.gemini_factory()
                if gemini is None:
                    return None, taste_used, "Gemini API key is required to plan AI playlists."
                raw_json = await gemini.analyze_images(
                    [],
                    prompt,
                    system_instruction=PLAYLIST_PLANNER_SYSTEM_PROMPT,
                    max_output_tokens=2048,
                    response_mime_type="application/json",
                )
        except Exception as exc:
            return None, taste_used, f"Playlist planning failed: {exc}"

        plan = parse_playlist_plan_json(raw_json, fallback_name=requested_name or brief[:48])
        if plan is None or not plan.tracks:
            return None, taste_used, "Playlist planner returned an unreadable response."
        plan.tracks = plan.tracks[:track_count]
        return plan, taste_used, ""

    async def _resolve_single_track(self, cand: PlannedPlaylistTrack) -> ResolvedPlaylistTrack | None:
        title = cand.title.strip()
        artist = cand.artist.strip()
        if not title and not artist:
            return None
        primary_q = " ".join(x for x in (title, artist) if x)
        best: dict[str, Any] | None = None
        try:
            data = await self._client.request("GET", "/search", params={"q": primary_q, "type": "track", "limit": 5})
            items = [it for it in ((data.get("tracks") or {}).get("items") or []) if isinstance(it, dict)]
            best = select_best_planned_track_candidate(items, title, artist)
        except Exception:
            best = None
        if best is None and title and artist:
            try:
                data = await self._client.request("GET", "/search", params={"q": title, "type": "track", "limit": 5})
                items = [it for it in ((data.get("tracks") or {}).get("items") or []) if isinstance(it, dict)]
                best = select_best_planned_track_candidate(items, title, artist)
            except Exception:
                best = None
        if best is None:
            return None
        uri = str(best.get("uri") or "").strip()
        if not uri:
            return None
        artists_str = ", ".join(
            str(a.get("name") or "") for a in (best.get("artists") or []) if isinstance(a, dict) and a.get("name")
        )
        return ResolvedPlaylistTrack(
            uri=uri,
            name=str(best.get("name") or title).strip(),
            artists=artists_str or artist or "Unknown Artist",
            requested_title=title,
            requested_artist=artist,
            reason=cand.reason,
        )

    async def _resolve_tracks_parallel(
        self, candidates: list[PlannedPlaylistTrack], concurrency: int = MAX_PARALLEL_SEARCH_CONCURRENCY
    ) -> tuple[list[ResolvedPlaylistTrack], list[PlannedPlaylistTrack]]:
        sem = asyncio.Semaphore(max(1, min(8, concurrency)))

        async def _worker(idx: int, cand: PlannedPlaylistTrack) -> tuple[int, ResolvedPlaylistTrack | None]:
            if cand.uri and cand.uri.strip():
                return idx, ResolvedPlaylistTrack(
                    uri=_normalize_spotify_track_uri(cand.uri),
                    name=cand.title,
                    artists=cand.artist,
                    requested_title=cand.title,
                    requested_artist=cand.artist,
                    reason=cand.reason,
                )
            async with sem:
                return idx, await self._resolve_single_track(cand)

        results = await asyncio.gather(*(_worker(i, c) for i, c in enumerate(candidates)))
        results.sort(key=lambda pair: pair[0])
        resolved: list[ResolvedPlaylistTrack] = []
        missed: list[PlannedPlaylistTrack] = []
        for idx, res in results:
            if res is not None:
                resolved.append(res)
            else:
                missed.append(candidates[idx])
        return deduplicate_resolved_tracks(resolved), missed

    async def _execute_plan_playlist(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        t0 = time.monotonic()
        brief = str(args.get("prompt") or args.get("query") or args.get("name") or "").strip()
        if not brief:
            return ToolResult.fail("Provide a 'prompt' (mood, genre, activity, or seed artists) to plan a playlist.")
        req_name = str(args.get("name") or "").strip()
        count = max(MIN_PLAYLIST_TRACK_COUNT, min(MAX_PLAYLIST_TRACK_COUNT, int(args.get("track_count") or DEFAULT_PLAYLIST_TRACK_COUNT)))
        use_taste = bool(args.get("use_taste_profile", True))
        energy_arc = str(args.get("energy_arc") or "").strip().lower()

        plan, taste_used, err = await self._generate_plan(
            ctx,
            brief=brief,
            requested_name=req_name,
            track_count=count,
            use_taste_profile=use_taste,
            energy_arc=energy_arc,
        )
        if plan is None or not plan.tracks:
            return ToolResult.fail(err or f"Could not plan a playlist for '{brief}'.")

        elapsed_ms = int((time.monotonic() - t0) * 1000)
        compact_tracks = [{"title": t.title, "artist": t.artist} for t in plan.tracks]
        compact_tracks_json = json.dumps(compact_tracks, ensure_ascii=False)
        lines = [f"Planned Spotify playlist: '{plan.title}' ({len(plan.tracks)} tracks)"]
        if plan.description:
            lines.append(f"Description: {plan.description}")
        if plan.vibe_summary:
            lines.append(f"Vibe / Arc: {plan.vibe_summary}")
        if taste_used:
            lines.append("Personalized with your Spotify listening profile.")
        lines.append("")
        for idx, t in enumerate(plan.tracks, start=1):
            artist_part = f" — {t.artist}" if t.artist else ""
            reason_part = f" ({t.reason})" if t.reason else ""
            lines.append(f"{idx}. {t.title}{artist_part}{reason_part}")
        lines.append("")
        lines.append(f"READY_TO_CREATE_TRACKS_JSON: {compact_tracks_json}")
        lines.append("Ask the user for tweaks, or call spotify_library(action='create_curated_playlist', name=..., description=..., tracks_json=...) to create it on Spotify.")

        return ToolResult.ok(
            "\n".join(lines),
            data={
                "title": plan.title,
                "description": plan.description,
                "vibe_summary": plan.vibe_summary,
                "energy_arc": plan.energy_arc,
                "taste_profile_used": taste_used,
                "track_count": len(plan.tracks),
                "tracks": [{"title": t.title, "artist": t.artist, "reason": t.reason} for t in plan.tracks],
                "tracks_json": compact_tracks_json,
                "elapsed_ms": elapsed_ms,
            },
        )

    async def _execute_create_curated_playlist(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        t0 = time.monotonic()
        explicit = parse_tracks_input(
            tracks_json=str(args.get("tracks_json") or ""),
            track_uris=str(args.get("track_uris") or ""),
            single_uri=str(args.get("track_uri") or ""),
        )
        brief = str(args.get("prompt") or args.get("query") or "").strip()
        req_name = str(args.get("name") or "").strip()
        req_desc = str(args.get("description") or "").strip()
        count = max(MIN_PLAYLIST_TRACK_COUNT, min(MAX_PLAYLIST_TRACK_COUNT, int(args.get("track_count") or DEFAULT_PLAYLIST_TRACK_COUNT)))
        use_taste = bool(args.get("use_taste_profile", True))
        energy_arc = str(args.get("energy_arc") or "").strip().lower()
        is_public = bool(args.get("public", args.get("is_public", False)))
        auto_play = bool(args.get("auto_play", False))
        device_hint = str(args.get("device") or "").strip()

        plan_ms = 0
        taste_used = False
        if explicit:
            candidates = explicit[:MAX_PLAYLIST_TRACK_COUNT]
            final_title = req_name or (brief[:60] if brief else "J.A.R.V.I.S. Curated Mix")
            final_desc = req_desc or (f"Curated by J.A.R.V.I.S. — {brief}"[:280] if brief else "Curated by J.A.R.V.I.S.")
        else:
            plan_brief = brief or req_name
            if not plan_brief:
                return ToolResult.fail("Provide either 'prompt' (mood/theme brief) or 'tracks_json' to create a curated playlist.")
            tp = time.monotonic()
            plan, taste_used, err = await self._generate_plan(
                ctx,
                brief=plan_brief,
                requested_name=req_name,
                track_count=count,
                use_taste_profile=use_taste,
                energy_arc=energy_arc,
            )
            plan_ms = int((time.monotonic() - tp) * 1000)
            if plan is None or not plan.tracks:
                return ToolResult.fail(err or f"Could not design tracks for '{plan_brief}'.")
            candidates = plan.tracks
            final_title = req_name or plan.title or "J.A.R.V.I.S. Curated Mix"
            final_desc = req_desc or plan.description or "Curated by J.A.R.V.I.S."

        tr = time.monotonic()
        resolved, missed = await self._resolve_tracks_parallel(candidates)
        resolve_ms = int((time.monotonic() - tr) * 1000)
        if not resolved:
            return ToolResult.fail(f"Could not resolve any planned tracks on Spotify for '{final_title}'.")

        tc = time.monotonic()
        created = await self._client.create_playlist(final_title, description=final_desc, public=is_public)
        pid = str(created.get("id") or "").strip()
        puri = str(created.get("uri") or "").strip() or (f"spotify:playlist:{pid}" if pid else "")
        purl = str((created.get("external_urls") or {}).get("spotify") or "") or (spotify_uri_to_web_url(puri) if puri else "")
        await self._client.add_tracks_to_playlist(pid, [t.uri for t in resolved])
        create_ms = int((time.monotonic() - tc) * 1000)

        auto_played = False
        auto_play_note = ""
        if auto_play and puri:
            if self._play_playlist_fn is not None:
                play_res = await self._play_playlist_fn(puri, device_hint, ctx)
            else:
                ctrl = SpotifyControlTool(self._client, open_url_fn=self._open_url)
                play_args: dict[str, Any] = {"action": "play", "uri": puri}
                if device_hint:
                    play_args["device"] = device_hint
                play_res = await ctrl.execute(play_args, ctx)
            auto_played = bool(play_res.success)
            auto_play_note = play_res.output if play_res.success else f"Playback note: {play_res.output}"

        total_ms = int((time.monotonic() - t0) * 1000)
        lines = [f"Created Spotify playlist '{final_title}' with {len(resolved)} tracks (id={pid}, uri={puri})."]
        if purl:
            lines.append(f"URL: {purl}")
        if missed:
            lines.append(f"Skipped {len(missed)} unmatched suggestion(s).")
        for idx, t in enumerate(resolved[:8], start=1):
            lines.append(f"{idx}. {t.name} — {t.artists}")
        if len(resolved) > 8:
            lines.append(f"...and {len(resolved) - 8} more track(s).")
        if auto_play_note:
            lines.append(auto_play_note)

        return ToolResult.ok(
            "\n".join(lines),
            data={
                "playlist_id": pid,
                "playlist_uri": puri,
                "playlist_url": purl,
                "title": final_title,
                "description": final_desc,
                "track_count": len(resolved),
                "requested_count": len(candidates),
                "missed_count": len(missed),
                "taste_profile_used": taste_used,
                "auto_played": auto_played,
                "tracks": [{"uri": t.uri, "name": t.name, "artists": t.artists} for t in resolved],
                "plan_ms": plan_ms,
                "resolve_ms": resolve_ms,
                "create_ms": create_ms,
                "total_ms": total_ms,
            },
        )

    async def _resolve_playlist_id(self, hint: str) -> tuple[str, str]:
        clean = str(hint or "").strip()
        if not clean:
            return "", ""
        if clean.startswith("spotify:playlist:"):
            pid = clean.split(":")[-1]
            return pid, pid
        # Check user's playlists by ID, exact name match, then case-insensitive substring match
        data = await self._client.request("GET", "/me/playlists", params={"limit": 50})
        items = [pl for pl in (data.get("items") or []) if isinstance(pl, dict)]
        for pl in items:
            if str(pl.get("id") or "") == clean:
                return clean, str(pl.get("name") or clean)
        low = clean.lower()
        for pl in items:
            pname = str(pl.get("name") or "")
            if low == pname.lower():
                return str(pl.get("id") or ""), pname
        for pl in items:
            pname = str(pl.get("name") or "")
            if low in pname.lower():
                return str(pl.get("id") or ""), pname
        return clean, clean

    @staticmethod
    def _extract_track_id(uri_or_id: str) -> str:
        return _extract_spotify_track_id(uri_or_id)

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        act = str(args.get("action") or "").strip().lower()
        lim = max(1, min(50, int(args.get("limit") or 10)))
        try:
            if act == "plan_playlist":
                return await self._execute_plan_playlist(args, ctx)

            if act == "create_curated_playlist":
                return await self._execute_create_curated_playlist(args, ctx)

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
                    cnt = (pl.get("items") or pl.get("tracks") or {}).get("total", 0)
                    lines.append(f"- {pl.get('name')} ({cnt} tracks) [id={pl.get('id')}, uri={pl.get('uri')}]")
                return ToolResult.ok("\n".join(lines))

            if act == "playlist_tracks":
                pid_hint = str(args.get("playlist_id") or args.get("name") or "").strip()
                if not pid_hint:
                    return ToolResult.fail("Missing playlist_id or playlist name for playlist_tracks.")
                pid, pname = await self._resolve_playlist_id(pid_hint)
                tracks = await self._client.get_playlist_tracks(pid, limit=lim)
                if not tracks:
                    return ToolResult.ok(f"Playlist '{pname}' has no tracks.")
                lines = [f"Tracks in '{pname}' ({len(tracks)}):"] + [f"- {_format_track_line(t)}" for t in tracks]
                return ToolResult.ok("\n".join(lines), data={"playlist_id": pid, "count": len(tracks)})

            if act == "create_playlist":
                name = str(args.get("name") or "").strip()
                if not name:
                    return ToolResult.fail("Missing playlist name for create_playlist.")
                created = await self._client.create_playlist(
                    name,
                    description=str(args.get("description") or "Created by J.A.R.V.I.S."),
                    public=bool(args.get("public", False)),
                )
                return ToolResult.ok(
                    f"Created Spotify playlist '{created.get('name', name)}' (id={created.get('id')}, uri={created.get('uri')}).",
                    data={"playlist_id": created.get("id"), "uri": created.get("uri")},
                )

            if act == "add_to_playlist":
                pid_hint = str(args.get("playlist_id") or args.get("name") or "").strip()
                if not pid_hint:
                    return ToolResult.fail("Missing playlist_id or playlist name for add_to_playlist.")
                pid, pname = await self._resolve_playlist_id(pid_hint)
                candidates = parse_tracks_input(
                    tracks_json=str(args.get("tracks_json") or ""),
                    track_uris=str(args.get("track_uris") or ""),
                    single_uri=str(args.get("track_uri") or ""),
                    single_query=str(args.get("query") or ""),
                )
                if not candidates:
                    cur = await self._client.request("GET", "/me/player/currently-playing")
                    item = cur.get("item") if isinstance(cur, dict) else None
                    if isinstance(item, dict) and item.get("uri"):
                        candidates = [PlannedPlaylistTrack(title=str(item.get("name") or ""), artist="", uri=str(item["uri"]))]
                if not candidates:
                    return ToolResult.fail("Provide track_uri, track_uris, tracks_json, or query (or have a track playing) to add to a playlist.")
                resolved, missed = await self._resolve_tracks_parallel(candidates)
                if not resolved:
                    return ToolResult.fail("No Spotify tracks matched your request to add.")
                uris = [t.uri for t in resolved]
                await self._client.add_tracks_to_playlist(pid, uris)
                if len(resolved) == 1:
                    t0_item = resolved[0]
                    label = f"'{t0_item.name}' by {t0_item.artists}" if t0_item.name else t0_item.uri
                    msg = f"Added {label} to Spotify playlist '{pname}'."
                else:
                    missed_note = f" ({len(missed)} unmatched)" if missed else ""
                    msg = f"Added {len(resolved)} tracks to Spotify playlist '{pname}'{missed_note}."
                return ToolResult.ok(
                    msg,
                    data={"playlist_id": pid, "uri": uris[0], "uris": uris, "added_count": len(resolved)},
                )

            if act == "remove_from_playlist":
                pid_hint = str(args.get("playlist_id") or args.get("name") or "").strip()
                if not pid_hint:
                    return ToolResult.fail("Missing playlist_id or playlist name for remove_from_playlist.")
                pid, pname = await self._resolve_playlist_id(pid_hint)
                candidates = parse_tracks_input(
                    tracks_json=str(args.get("tracks_json") or ""),
                    track_uris=str(args.get("track_uris") or ""),
                    single_uri=str(args.get("track_uri") or ""),
                    single_query=str(args.get("query") or ""),
                )
                if not candidates:
                    return ToolResult.fail("Provide track_uri, track_uris, tracks_json, or query to remove from playlist.")
                try:
                    existing_tracks = await self._client.get_playlist_tracks(pid, limit=50)
                except Exception:
                    existing_tracks = []
                uris_to_remove: list[str] = []
                seen_rm: set[str] = set()
                unresolved: list[PlannedPlaylistTrack] = []
                for cand in candidates:
                    if cand.uri and cand.uri.strip():
                        u = _normalize_spotify_track_uri(cand.uri)
                        if u and u not in seen_rm:
                            seen_rm.add(u)
                            uris_to_remove.append(u)
                        continue
                    best_existing = select_best_planned_track_candidate(existing_tracks, cand.title, cand.artist)
                    if best_existing and score_track_candidate(best_existing, cand.title, cand.artist) > 25:
                        u = str(best_existing.get("uri") or "").strip()
                        if u and u not in seen_rm:
                            seen_rm.add(u)
                            uris_to_remove.append(u)
                    else:
                        unresolved.append(cand)
                if unresolved:
                    resolved_u, _ = await self._resolve_tracks_parallel(unresolved)
                    for r in resolved_u:
                        if r.uri not in seen_rm:
                            seen_rm.add(r.uri)
                            uris_to_remove.append(r.uri)
                if not uris_to_remove:
                    return ToolResult.fail(f"Could not match requested track(s) in playlist '{pname}'.")
                await self._client.remove_tracks_from_playlist(pid, uris_to_remove)
                cnt = len(uris_to_remove)
                msg = f"Removed 1 track from Spotify playlist '{pname}'." if cnt == 1 else f"Removed {cnt} tracks from Spotify playlist '{pname}'."
                return ToolResult.ok(msg, data={"playlist_id": pid, "removed_count": cnt, "uris": uris_to_remove})

            if act == "like_current":
                cur = await self._client.request("GET", "/me/player/currently-playing")
                item = cur.get("item") if isinstance(cur, dict) else None
                if not isinstance(item, dict) or not (item.get("uri") or item.get("id")):
                    return ToolResult.fail("Nothing is currently playing on Spotify to like.")
                ref = str(item.get("uri") or item.get("id"))
                await self._client.save_tracks([ref])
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
                if not _extract_spotify_track_id(raw_ref):
                    return ToolResult.fail("Provide track_uri or query for save_track.")
                await self._client.save_tracks([raw_ref])
                return ToolResult.ok(f"Saved {label} to your Spotify Liked Songs.")

            if act == "liked_songs":
                data = await self._client.request("GET", "/me/tracks", params={"limit": lim})
                tracks = [
                    (it.get("track") or it.get("item"))
                    for it in (data.get("items") or [])
                    if isinstance(it, dict) and isinstance(it.get("track") or it.get("item"), dict)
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
        SpotifyLibraryTool(client, open_url_fn=open_url_fn),
    ]
