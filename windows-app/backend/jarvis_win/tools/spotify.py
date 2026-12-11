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
        """Adds tracks via 2026 POST /v1/playlists/{id}/items with 404/405 fallback to /tracks."""
        q_pid = urllib.parse.quote(str(playlist_id or "").strip(), safe="")
        raw_list = [uris] if isinstance(uris, str) else list(uris or [])
        norm_uris = [u for u in (_normalize_spotify_track_uri(x) for x in raw_list) if u]
        if not norm_uris:
            raise SpotifyError("No valid Spotify track URIs provided.")
        try:
            return await self.request(
                "POST",
                f"/playlists/{q_pid}/items",
                json_body={"uris": norm_uris},
            )
        except SpotifyError as exc:
            if exc.status_code not in (404, 405):
                raise
            return await self.request(
                "POST",
                f"/playlists/{q_pid}/tracks",
                json_body={"uris": norm_uris},
            )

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
            ToolParam("name", "string", "Playlist name (for create_playlist, or to resolve playlist by name for playlist_tracks / add_to_playlist)."),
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
                track_uri = _normalize_spotify_track_uri(track_uri)
                await self._client.add_tracks_to_playlist(pid, [track_uri])
                return ToolResult.ok(
                    f"Added {label} to Spotify playlist '{pname}'.",
                    data={"playlist_id": pid, "uri": track_uri},
                )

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
        SpotifyLibraryTool(client),
    ]
