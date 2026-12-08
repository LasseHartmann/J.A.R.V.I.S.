"""
Pure-Python PKCE OAuth 2.0 loopback server for J.A.R.V.I.S. Windows v6.7.0.

Supports:
  - Google Workspace Desktop OAuth 2.0 + PKCE (S256) on ephemeral `http://127.0.0.1:<port>/oauth/google/callback`
  - Spotify Web API PKCE (S256, zero client secret) on fixed `http://127.0.0.1:48765/oauth/spotify/callback`
    strictly complying with Spotify's 2025/2026 `127.0.0.1` loopback policy (never `localhost`).
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import html
import logging
import secrets
import threading
import time
import urllib.parse
import webbrowser
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Awaitable, Callable

import httpx

log = logging.getLogger("jarvis.oauth")

# --- Google Workspace OAuth Constants ---

GOOGLE_AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token"
GOOGLE_USERINFO_URL = "https://www.googleapis.com/oauth2/v2/userinfo"
GOOGLE_CALLBACK_PATH = "/oauth/google/callback"

GOOGLE_PERSONAL_SCOPES: tuple[str, ...] = (
    "openid",
    "email",
    "https://www.googleapis.com/auth/gmail.modify",
    "https://www.googleapis.com/auth/gmail.compose",
    "https://www.googleapis.com/auth/calendar",
    "https://www.googleapis.com/auth/drive",
    "https://www.googleapis.com/auth/documents",
    "https://www.googleapis.com/auth/spreadsheets",
    "https://www.googleapis.com/auth/presentations",
    "https://www.googleapis.com/auth/tasks",
    "https://www.googleapis.com/auth/contacts.readonly",
)

GOOGLE_KEEP_ENTERPRISE_SCOPE = "https://www.googleapis.com/auth/keep"

# --- Spotify Web API PKCE OAuth Constants ---

SPOTIFY_AUTH_URL = "https://accounts.spotify.com/authorize"
SPOTIFY_TOKEN_URL = "https://accounts.spotify.com/api/token"
SPOTIFY_ME_URL = "https://api.spotify.com/v1/me"
SPOTIFY_LOOPBACK_PORT = 48765
SPOTIFY_CALLBACK_PATH = "/oauth/spotify/callback"
SPOTIFY_REDIRECT_URI = f"http://127.0.0.1:{SPOTIFY_LOOPBACK_PORT}{SPOTIFY_CALLBACK_PATH}"

SPOTIFY_SCOPES: tuple[str, ...] = (
    "user-read-playback-state",
    "user-modify-playback-state",
    "user-read-currently-playing",
    "user-read-recently-played",
    "playlist-read-private",
    "playlist-read-collaborative",
    "playlist-modify-public",
    "playlist-modify-private",
    "user-library-read",
    "user-library-modify",
    "user-top-read",
    "user-read-private",
)

_PKCE_ALLOWED_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"


# --- Pure-Python PKCE & State Helpers (RFC 7636) ---


def generate_code_verifier(length: int = 64) -> str:
    """Generates a cryptographically random RFC 7636 PKCE code_verifier (43..128 chars)."""
    n = max(43, min(128, int(length)))
    return "".join(secrets.choice(_PKCE_ALLOWED_CHARS) for _ in range(n))


def compute_s256_challenge(code_verifier: str) -> str:
    """Computes RFC 7636 S256 code_challenge = BASE64URL-ENCODE(SHA256(ASCII(code_verifier))) without '='."""
    digest = hashlib.sha256(code_verifier.encode("ascii")).digest()
    return base64.urlsafe_b64encode(digest).decode("ascii").rstrip("=")


def generate_state() -> str:
    """Generates a cryptographically random OAuth CSRF state parameter."""
    return secrets.token_urlsafe(24)


# --- Authorization URL Builders ---


def build_google_scopes(include_enterprise_keep: bool = False) -> list[str]:
    """Returns Google OAuth scopes; appends Keep scope ONLY when include_enterprise_keep=True."""
    scopes = list(GOOGLE_PERSONAL_SCOPES)
    if include_enterprise_keep:
        scopes.append(GOOGLE_KEEP_ENTERPRISE_SCOPE)
    return scopes


def build_google_auth_url(
    client_id: str,
    redirect_uri: str,
    code_challenge: str,
    state: str,
    *,
    include_enterprise_keep: bool = False,
) -> str:
    """Builds the Google Workspace OAuth 2.0 PKCE authorization URL."""
    params = {
        "client_id": client_id.strip(),
        "redirect_uri": redirect_uri.strip(),
        "response_type": "code",
        "scope": " ".join(build_google_scopes(include_enterprise_keep=include_enterprise_keep)),
        "access_type": "offline",
        "prompt": "consent",
        "code_challenge": code_challenge,
        "code_challenge_method": "S256",
        "state": state,
    }
    return f"{GOOGLE_AUTH_URL}?{urllib.parse.urlencode(params)}"


def build_spotify_auth_url(
    client_id: str,
    code_challenge: str,
    state: str,
    *,
    redirect_uri: str = SPOTIFY_REDIRECT_URI,
) -> str:
    """Builds the Spotify PKCE authorization URL (strictly using 127.0.0.1 loopback URI)."""
    params = {
        "client_id": client_id.strip(),
        "response_type": "code",
        "redirect_uri": redirect_uri.strip(),
        "scope": " ".join(SPOTIFY_SCOPES),
        "code_challenge": code_challenge,
        "code_challenge_method": "S256",
        "state": state,
        "show_dialog": "true",
    }
    return f"{SPOTIFY_AUTH_URL}?{urllib.parse.urlencode(params)}"


# --- Stark Dark-Glass Callback HTML ---


def render_oauth_result_html(service_name: str, success: bool, detail: str = "") -> str:
    """Renders a sleek Stark dark-glass HTML completion page served from 127.0.0.1."""
    safe_service = html.escape(service_name or "Integration")
    safe_detail = html.escape(detail or "")
    accent = "#f0b44c" if success else "#f87171"
    status_pill = "LINK ESTABLISHED" if success else "AUTHORIZATION FAILED"
    headline = (
        "Connected! You may close this tab and return to J.A.R.V.I.S."
        if success
        else f"Could not connect {safe_service}."
    )
    subline = (
        f"{safe_service} authorization received. Credentials are encrypted via Windows DPAPI and synced across your mesh."
        if success
        else (safe_detail or "Please close this tab and try again from J.A.R.V.I.S. Settings.")
    )
    return f"""<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>J.A.R.V.I.S. · {safe_service}</title>
  <style>
    * {{ box-sizing: border-box; margin: 0; padding: 0; }}
    body {{
      min-height: 100vh;
      display: flex;
      align-items: center;
      justify-content: center;
      background: radial-gradient(circle at 50% 25%, rgba(240, 180, 76, 0.14), transparent 55%), #070b12;
      color: #eef3fb;
      font-family: "Segoe UI", system-ui, -apple-system, sans-serif;
      padding: 24px;
    }}
    .card {{
      max-width: 480px;
      width: 100%;
      background: rgba(13, 19, 31, 0.88);
      border: 1px solid rgba(240, 180, 76, 0.34);
      border-radius: 18px;
      padding: 32px 28px;
      box-shadow: 0 24px 64px rgba(0, 0, 0, 0.55), inset 0 1px 0 rgba(255, 255, 255, 0.06);
      text-align: center;
    }}
    .ring {{
      width: 58px;
      height: 58px;
      border-radius: 50%;
      margin: 0 auto 18px;
      display: flex;
      align-items: center;
      justify-content: center;
      border: 2px solid {accent};
      background: rgba(240, 180, 76, 0.08);
      color: {accent};
      font-size: 24px;
      font-weight: 700;
      box-shadow: 0 0 22px rgba(240, 180, 76, 0.22);
    }}
    .pill {{
      display: inline-block;
      font-size: 11px;
      letter-spacing: 0.14em;
      text-transform: uppercase;
      color: {accent};
      border: 1px solid rgba(240, 180, 76, 0.35);
      background: rgba(240, 180, 76, 0.09);
      border-radius: 999px;
      padding: 4px 12px;
      margin-bottom: 14px;
    }}
    h1 {{
      font-size: 19px;
      line-height: 1.4;
      font-weight: 600;
      margin-bottom: 10px;
      color: #f8fafc;
    }}
    p {{
      font-size: 13.5px;
      line-height: 1.55;
      color: #9fb0c7;
    }}
  </style>
</head>
<body>
  <div class="card">
    <div class="ring">{"&#10003;" if success else "!"}</div>
    <div class="pill">{status_pill}</div>
    <h1>{headline}</h1>
    <p>{subline}</p>
  </div>
</body>
</html>"""


# --- Ephemeral / Fixed 127.0.0.1 ThreadingHTTPServer ---


@dataclass
class OAuthCallbackResult:
    ok: bool
    code: str = ""
    state: str = ""
    error: str = ""
    error_description: str = ""


class _ReusableLoopbackServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True


class LoopbackCallbackServer:
    """
    Temporary HTTP callback server bound strictly to `127.0.0.1`.
    Uses port 0 (OS ephemeral) for Google Workspace or port 48765 for Spotify.
    """

    def __init__(
        self,
        *,
        port: int,
        callback_path: str,
        expected_state: str,
        service_name: str,
    ) -> None:
        self._callback_path = callback_path
        self._expected_state = expected_state
        self._service_name = service_name
        self._event = threading.Event()
        self._result: OAuthCallbackResult | None = None
        self._lock = threading.Lock()
        self._closed = False

        outer = self

        class _Handler(BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def do_GET(self) -> None:  # noqa: N802
                parsed = urllib.parse.urlparse(self.path)
                if parsed.path != outer._callback_path:
                    self.send_response(404)
                    self.send_header("Content-Type", "text/plain; charset=utf-8")
                    self.end_headers()
                    self.wfile.write(b"Not Found")
                    return

                qs = urllib.parse.parse_qs(parsed.query, keep_blank_values=False)
                code = (qs.get("code") or [""])[0].strip()
                recv_state = (qs.get("state") or [""])[0].strip()
                err = (qs.get("error") or [""])[0].strip()
                err_desc = (qs.get("error_description") or [""])[0].strip()

                if err:
                    res = OAuthCallbackResult(
                        ok=False,
                        state=recv_state,
                        error=err,
                        error_description=err_desc or err,
                    )
                    html_body = render_oauth_result_html(
                        outer._service_name, False, err_desc or err
                    )
                    status_code = 400
                elif not code:
                    res = OAuthCallbackResult(
                        ok=False,
                        state=recv_state,
                        error="missing_code",
                        error_description="Authorization code missing in callback.",
                    )
                    html_body = render_oauth_result_html(
                        outer._service_name, False, res.error_description
                    )
                    status_code = 400
                elif not recv_state or not hmac.compare_digest(recv_state, outer._expected_state):
                    res = OAuthCallbackResult(
                        ok=False,
                        state=recv_state,
                        error="state_mismatch",
                        error_description="OAuth state mismatch (CSRF protection triggered).",
                    )
                    html_body = render_oauth_result_html(
                        outer._service_name, False, res.error_description
                    )
                    status_code = 400
                else:
                    res = OAuthCallbackResult(ok=True, code=code, state=recv_state)
                    html_body = render_oauth_result_html(outer._service_name, True)
                    status_code = 200

                encoded = html_body.encode("utf-8")
                self.send_response(status_code)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(encoded)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(encoded)

                with outer._lock:
                    if outer._result is None:
                        outer._result = res
                        outer._event.set()

        # Strictly bind 127.0.0.1 — never 0.0.0.0 and never 'localhost'
        self._server = _ReusableLoopbackServer(("127.0.0.1", int(port)), _Handler)
        self.port: int = int(self._server.server_address[1])
        self.redirect_uri: str = f"http://127.0.0.1:{self.port}{self._callback_path}"
        self._thread = threading.Thread(
            target=self._server.serve_forever,
            kwargs={"poll_interval": 0.15},
            daemon=True,
            name=f"jarvis-oauth-{self.port}",
        )
        self._thread.start()

    async def wait_for_callback(self, timeout_sec: float = 180.0) -> OAuthCallbackResult:
        """Waits asynchronously for the browser OAuth redirect callback or timeout."""
        signaled = await asyncio.to_thread(self._event.wait, timeout_sec)
        with self._lock:
            if signaled and self._result is not None:
                return self._result
        return OAuthCallbackResult(
            ok=False,
            error="timeout",
            error_description="Timed out waiting for browser authorization.",
        )

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        self._event.set()
        try:
            self._server.shutdown()
        except Exception:
            pass
        try:
            self._server.server_close()
        except Exception:
            pass
        if self._thread.is_alive():
            self._thread.join(timeout=1.5)


# --- Token Exchange Helpers ---


async def exchange_google_code(
    *,
    code: str,
    code_verifier: str,
    redirect_uri: str,
    client_id: str,
    client_secret: str = "",
    http_client: httpx.AsyncClient | None = None,
) -> dict[str, Any]:
    """Exchanges Google OAuth code + PKCE verifier for tokens and fetches account email."""
    form: dict[str, str] = {
        "grant_type": "authorization_code",
        "code": code,
        "redirect_uri": redirect_uri,
        "client_id": client_id.strip(),
        "code_verifier": code_verifier,
    }
    if client_secret.strip():
        form["client_secret"] = client_secret.strip()

    owns = http_client is None
    client = http_client or httpx.AsyncClient(timeout=15.0)
    try:
        tok_resp = await client.post(GOOGLE_TOKEN_URL, data=form)
        if tok_resp.status_code >= 400:
            detail = _extract_oauth_error(tok_resp)
            raise RuntimeError(f"Google token exchange failed (HTTP {tok_resp.status_code}): {detail}")
        tok_data = tok_resp.json() or {}
        access_token = str(tok_data.get("access_token") or "").strip()
        refresh_token = str(tok_data.get("refresh_token") or "").strip()
        expires_in = int(tok_data.get("expires_in") or 3600)
        if not access_token:
            raise RuntimeError("Google token response did not include an access_token.")

        email = ""
        try:
            info_resp = await client.get(
                GOOGLE_USERINFO_URL,
                headers={"Authorization": f"Bearer {access_token}"},
            )
            if info_resp.status_code == 200:
                email = str((info_resp.json() or {}).get("email") or "").strip()
        except Exception as exc:
            log.debug("Could not fetch Google userinfo email: %s", exc)

        return {
            "access_token": access_token,
            "refresh_token": refresh_token,
            "expires_in": expires_in,
            "email": email,
        }
    finally:
        if owns:
            await client.aclose()


async def exchange_spotify_code(
    *,
    code: str,
    code_verifier: str,
    redirect_uri: str,
    client_id: str,
    http_client: httpx.AsyncClient | None = None,
) -> dict[str, Any]:
    """Exchanges Spotify PKCE authorization code (ZERO client secret) and fetches /v1/me profile."""
    form: dict[str, str] = {
        "grant_type": "authorization_code",
        "code": code,
        "redirect_uri": redirect_uri,
        "client_id": client_id.strip(),
        "code_verifier": code_verifier,
    }
    owns = http_client is None
    client = http_client or httpx.AsyncClient(timeout=15.0)
    try:
        tok_resp = await client.post(SPOTIFY_TOKEN_URL, data=form)
        if tok_resp.status_code >= 400:
            detail = _extract_oauth_error(tok_resp)
            raise RuntimeError(f"Spotify token exchange failed (HTTP {tok_resp.status_code}): {detail}")
        tok_data = tok_resp.json() or {}
        access_token = str(tok_data.get("access_token") or "").strip()
        refresh_token = str(tok_data.get("refresh_token") or "").strip()
        expires_in = int(tok_data.get("expires_in") or 3600)
        if not access_token:
            raise RuntimeError("Spotify token response did not include an access_token.")

        account_name = ""
        product_tier = ""
        try:
            me_resp = await client.get(
                SPOTIFY_ME_URL,
                headers={"Authorization": f"Bearer {access_token}"},
            )
            if me_resp.status_code == 200:
                me = me_resp.json() or {}
                account_name = str(me.get("display_name") or me.get("id") or "").strip()
                product_tier = str(me.get("product") or "").strip().lower()
        except Exception as exc:
            log.debug("Could not fetch Spotify /v1/me profile: %s", exc)

        return {
            "access_token": access_token,
            "refresh_token": refresh_token,
            "expires_in": expires_in,
            "account_name": account_name,
            "product_tier": product_tier,
        }
    finally:
        if owns:
            await client.aclose()


def _extract_oauth_error(resp: httpx.Response) -> str:
    try:
        data = resp.json()
        if isinstance(data, dict):
            err = data.get("error_description") or data.get("error")
            if isinstance(err, dict):
                return str(err.get("message") or err)
            if err:
                return str(err)
    except Exception:
        pass
    return (resp.text or "")[:240]


# --- Managed Async OAuth Flow Coordinator ---


class OAuthFlowManager:
    """
    Coordinates browser PKCE OAuth flows for Google Workspace and Spotify,
    persisting DPAPI-encrypted refresh tokens and triggering encrypted mesh sync.
    """

    def __init__(
        self,
        settings_store: Any,
        *,
        phone_hub: Any = None,
        emit_ui: Callable[[dict[str, Any]], Awaitable[None]] | None = None,
        open_browser: Callable[[str], Any] | None = None,
        on_google_connected: Callable[[], Awaitable[None]] | None = None,
        on_spotify_connected: Callable[[], Awaitable[None]] | None = None,
        http_client: httpx.AsyncClient | None = None,
    ) -> None:
        self._settings_store = settings_store
        self._phone_hub = phone_hub
        self._emit_ui = emit_ui
        self._open_browser = open_browser or (lambda url: webbrowser.open(url, new=2))
        self._on_google_connected = on_google_connected
        self._on_spotify_connected = on_spotify_connected
        self._http_client = http_client

        self._servers: dict[str, LoopbackCallbackServer] = {}
        self._tasks: dict[str, asyncio.Task[Any]] = {}
        self._state: dict[str, dict[str, Any]] = {
            "google": {"in_progress": False, "status": "idle", "last_message": "", "updated_at_ms": 0},
            "spotify": {"in_progress": False, "status": "idle", "last_message": "", "updated_at_ms": 0},
        }

    def get_status(self) -> dict[str, Any]:
        s = self._settings_store.current
        g = dict(self._state["google"])
        sp = dict(self._state["spotify"])
        g_connected = s.is_google_workspace_connected()
        sp_connected = s.is_spotify_connected()
        return {
            "google": {
                "connected": g_connected,
                "email": s.google_account_email,
                "has_client_id": bool(s.google_client_id.strip()),
                "has_client_secret": bool(s.google_client_secret.strip()),
                "notes_drive_sync_enabled": bool(s.google_notes_drive_sync_enabled),
                "enterprise_keep_enabled": bool(s.google_workspace_enterprise_keep),
                "in_progress": bool(g["in_progress"]),
                "status": "waiting" if g["in_progress"] else ("connected" if g_connected else g["status"]),
                "last_message": str(g["last_message"] or ""),
                "updated_at_ms": int(g["updated_at_ms"] or 0),
            },
            "spotify": {
                "connected": sp_connected,
                "account_name": s.spotify_account_name,
                "product_tier": s.spotify_product_tier,
                "has_client_id": bool(s.spotify_client_id.strip()),
                "redirect_uri": SPOTIFY_REDIRECT_URI,
                "in_progress": bool(sp["in_progress"]),
                "status": "waiting" if sp["in_progress"] else ("connected" if sp_connected else sp["status"]),
                "last_message": str(sp["last_message"] or ""),
                "updated_at_ms": int(sp["updated_at_ms"] or 0),
            },
        }

    async def _broadcast_status(self, include_settings: bool = False) -> None:
        if self._emit_ui is None:
            return
        try:
            if include_settings:
                await self._emit_ui({"type": "settings", "settings": self._settings_store.current.public_dict()})
            await self._emit_ui({"type": "integrations_status", **self.get_status()})
        except Exception as exc:
            log.debug("Failed broadcasting integration status: %s", exc)

    def cancel_flow(self, provider: str) -> None:
        srv = self._servers.pop(provider, None)
        if srv is not None:
            srv.close()
        task = self._tasks.pop(provider, None)
        if task is not None and not task.done():
            task.cancel()
        if provider in self._state:
            self._state[provider]["in_progress"] = False

    def stop_all(self) -> None:
        for prov in ("google", "spotify"):
            self.cancel_flow(prov)

    async def start_google_connect(
        self,
        *,
        client_id: str | None = None,
        client_secret: str | None = None,
        include_enterprise_keep: bool | None = None,
        timeout_sec: float = 180.0,
        await_completion: bool = False,
    ) -> dict[str, Any]:
        patch: dict[str, Any] = {}
        if client_id is not None and client_id.strip():
            patch["google_client_id"] = client_id.strip()
        if client_secret is not None and client_secret.strip():
            patch["google_client_secret"] = client_secret.strip()
        if include_enterprise_keep is not None:
            patch["google_workspace_enterprise_keep"] = bool(include_enterprise_keep)
        if patch:
            self._settings_store.update(patch)

        s = self._settings_store.current
        cid = s.google_client_id.strip()
        csec = s.google_client_secret.strip()
        ent_keep = bool(s.google_workspace_enterprise_keep)
        if not cid:
            msg = "Enter your Google OAuth Desktop Client ID before connecting."
            self._state["google"] = {
                "in_progress": False,
                "status": "error",
                "last_message": msg,
                "updated_at_ms": int(time.time() * 1000),
            }
            return {"ok": False, "status": "error", "message": msg}

        self.cancel_flow("google")
        verifier = generate_code_verifier()
        challenge = compute_s256_challenge(verifier)
        state = generate_state()

        try:
            server = LoopbackCallbackServer(
                port=0,
                callback_path=GOOGLE_CALLBACK_PATH,
                expected_state=state,
                service_name="Google Workspace",
            )
        except OSError as exc:
            msg = f"Could not start Google OAuth loopback server on 127.0.0.1: {exc}"
            self._state["google"] = {
                "in_progress": False,
                "status": "error",
                "last_message": msg,
                "updated_at_ms": int(time.time() * 1000),
            }
            return {"ok": False, "status": "error", "message": msg}

        auth_url = build_google_auth_url(
            client_id=cid,
            redirect_uri=server.redirect_uri,
            code_challenge=challenge,
            state=state,
            include_enterprise_keep=ent_keep,
        )
        self._servers["google"] = server
        self._state["google"] = {
            "in_progress": True,
            "status": "waiting",
            "last_message": "Opened browser for Google sign-in — waiting for approval...",
            "updated_at_ms": int(time.time() * 1000),
        }
        await self._broadcast_status(include_settings=bool(patch))

        try:
            self._open_browser(auth_url)
        except Exception as exc:
            log.warning("Could not launch browser for Google OAuth: %s", exc)

        async def _finish() -> dict[str, Any]:
            try:
                cb = await server.wait_for_callback(timeout_sec=timeout_sec)
                if not cb.ok:
                    msg = cb.error_description or cb.error or "Google authorization cancelled."
                    self._state["google"] = {
                        "in_progress": False,
                        "status": "error",
                        "last_message": msg,
                        "updated_at_ms": int(time.time() * 1000),
                    }
                    await self._broadcast_status()
                    return {"ok": False, "status": "error", "message": msg}

                tok = await exchange_google_code(
                    code=cb.code,
                    code_verifier=verifier,
                    redirect_uri=server.redirect_uri,
                    client_id=cid,
                    client_secret=csec,
                    http_client=self._http_client,
                )
                refresh_tok = tok.get("refresh_token") or self._settings_store.current.google_refresh_token
                if not refresh_tok:
                    msg = (
                        "Google did not return a refresh token. Remove J.A.R.V.I.S. at "
                        "myaccount.google.com/permissions and reconnect."
                    )
                    self._state["google"] = {
                        "in_progress": False,
                        "status": "error",
                        "last_message": msg,
                        "updated_at_ms": int(time.time() * 1000),
                    }
                    await self._broadcast_status()
                    return {"ok": False, "status": "error", "message": msg}

                email = str(tok.get("email") or "").strip()
                self._settings_store.update(
                    {
                        "google_client_id": cid,
                        "google_refresh_token": refresh_tok,
                        "google_account_email": email,
                    }
                )
                if self._phone_hub is not None:
                    try:
                        await self._phone_hub.publish_local_global_config(broadcast=True)
                    except Exception as exc:
                        log.warning("Mesh global config sync after Google connect failed: %s", exc)

                msg = f"Connected Google Workspace ({email or 'authorized'}) & synced across mesh."
                self._state["google"] = {
                    "in_progress": False,
                    "status": "connected",
                    "last_message": msg,
                    "updated_at_ms": int(time.time() * 1000),
                }
                await self._broadcast_status(include_settings=True)
                if self._on_google_connected is not None:
                    try:
                        await self._on_google_connected()
                    except Exception as exc:
                        log.debug("Post-Google-connect hook failed: %s", exc)
                return {"ok": True, "status": "connected", "email": email, "message": msg}
            except asyncio.CancelledError:
                return {"ok": False, "status": "cancelled", "message": "Google OAuth cancelled."}
            except Exception as exc:
                msg = str(exc)
                self._state["google"] = {
                    "in_progress": False,
                    "status": "error",
                    "last_message": msg,
                    "updated_at_ms": int(time.time() * 1000),
                }
                await self._broadcast_status()
                return {"ok": False, "status": "error", "message": msg}
            finally:
                if self._servers.get("google") is server:
                    self._servers.pop("google", None)
                server.close()

        task = asyncio.create_task(_finish())
        self._tasks["google"] = task
        if await_completion:
            return await task
        return {
            "ok": True,
            "status": "waiting",
            "auth_url": auth_url,
            "redirect_uri": server.redirect_uri,
            "message": self._state["google"]["last_message"],
        }

    async def start_spotify_connect(
        self,
        *,
        client_id: str | None = None,
        timeout_sec: float = 180.0,
        await_completion: bool = False,
        port_override: int | None = None,
    ) -> dict[str, Any]:
        patch: dict[str, Any] = {}
        if client_id is not None and client_id.strip():
            patch["spotify_client_id"] = client_id.strip()
        if patch:
            self._settings_store.update(patch)

        s = self._settings_store.current
        cid = s.spotify_client_id.strip()
        if not cid:
            msg = "Enter your Spotify App Client ID before connecting."
            self._state["spotify"] = {
                "in_progress": False,
                "status": "error",
                "last_message": msg,
                "updated_at_ms": int(time.time() * 1000),
            }
            return {"ok": False, "status": "error", "message": msg}

        self.cancel_flow("spotify")
        verifier = generate_code_verifier()
        challenge = compute_s256_challenge(verifier)
        state = generate_state()
        bind_port = SPOTIFY_LOOPBACK_PORT if port_override is None else int(port_override)

        try:
            server = LoopbackCallbackServer(
                port=bind_port,
                callback_path=SPOTIFY_CALLBACK_PATH,
                expected_state=state,
                service_name="Spotify",
            )
        except OSError as exc:
            msg = (
                f"Could not bind Spotify OAuth callback on 127.0.0.1:{bind_port} "
                f"(port in use?): {exc}"
            )
            self._state["spotify"] = {
                "in_progress": False,
                "status": "error",
                "last_message": msg,
                "updated_at_ms": int(time.time() * 1000),
            }
            return {"ok": False, "status": "error", "message": msg}

        auth_url = build_spotify_auth_url(
            client_id=cid,
            code_challenge=challenge,
            state=state,
            redirect_uri=server.redirect_uri,
        )
        self._servers["spotify"] = server
        self._state["spotify"] = {
            "in_progress": True,
            "status": "waiting",
            "last_message": "Opened browser for Spotify sign-in — waiting for approval...",
            "updated_at_ms": int(time.time() * 1000),
        }
        await self._broadcast_status(include_settings=bool(patch))

        try:
            self._open_browser(auth_url)
        except Exception as exc:
            log.warning("Could not launch browser for Spotify OAuth: %s", exc)

        async def _finish() -> dict[str, Any]:
            try:
                cb = await server.wait_for_callback(timeout_sec=timeout_sec)
                if not cb.ok:
                    msg = cb.error_description or cb.error or "Spotify authorization cancelled."
                    self._state["spotify"] = {
                        "in_progress": False,
                        "status": "error",
                        "last_message": msg,
                        "updated_at_ms": int(time.time() * 1000),
                    }
                    await self._broadcast_status()
                    return {"ok": False, "status": "error", "message": msg}

                tok = await exchange_spotify_code(
                    code=cb.code,
                    code_verifier=verifier,
                    redirect_uri=server.redirect_uri,
                    client_id=cid,
                    http_client=self._http_client,
                )
                refresh_tok = tok.get("refresh_token") or self._settings_store.current.spotify_refresh_token
                if not refresh_tok:
                    msg = "Spotify did not return a refresh token. Please try connecting again."
                    self._state["spotify"] = {
                        "in_progress": False,
                        "status": "error",
                        "last_message": msg,
                        "updated_at_ms": int(time.time() * 1000),
                    }
                    await self._broadcast_status()
                    return {"ok": False, "status": "error", "message": msg}

                acc_name = str(tok.get("account_name") or "").strip()
                tier = str(tok.get("product_tier") or "").strip().lower()
                self._settings_store.update(
                    {
                        "spotify_client_id": cid,
                        "spotify_refresh_token": refresh_tok,
                        "spotify_account_name": acc_name,
                        "spotify_product_tier": tier,
                    }
                )
                if self._phone_hub is not None:
                    try:
                        await self._phone_hub.publish_local_global_config(broadcast=True)
                    except Exception as exc:
                        log.warning("Mesh global config sync after Spotify connect failed: %s", exc)

                tier_tag = f" ({tier.capitalize()})" if tier else ""
                msg = f"Connected Spotify as {acc_name or 'user'}{tier_tag} & synced across mesh."
                self._state["spotify"] = {
                    "in_progress": False,
                    "status": "connected",
                    "last_message": msg,
                    "updated_at_ms": int(time.time() * 1000),
                }
                await self._broadcast_status(include_settings=True)
                if self._on_spotify_connected is not None:
                    try:
                        await self._on_spotify_connected()
                    except Exception as exc:
                        log.debug("Post-Spotify-connect hook failed: %s", exc)
                return {
                    "ok": True,
                    "status": "connected",
                    "account_name": acc_name,
                    "product_tier": tier,
                    "message": msg,
                }
            except asyncio.CancelledError:
                return {"ok": False, "status": "cancelled", "message": "Spotify OAuth cancelled."}
            except Exception as exc:
                msg = str(exc)
                self._state["spotify"] = {
                    "in_progress": False,
                    "status": "error",
                    "last_message": msg,
                    "updated_at_ms": int(time.time() * 1000),
                }
                await self._broadcast_status()
                return {"ok": False, "status": "error", "message": msg}
            finally:
                if self._servers.get("spotify") is server:
                    self._servers.pop("spotify", None)
                server.close()

        task = asyncio.create_task(_finish())
        self._tasks["spotify"] = task
        if await_completion:
            return await task
        return {
            "ok": True,
            "status": "waiting",
            "auth_url": auth_url,
            "redirect_uri": server.redirect_uri,
            "message": self._state["spotify"]["last_message"],
        }
