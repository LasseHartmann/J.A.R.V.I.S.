package com.jarvis.assistant.integrations

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class OAuthTokenResponse(
    val accessToken: String,
    val refreshToken: String,
    val expiresInSec: Long,
    val scope: String = "",
    val tokenType: String = "Bearer"
)

data class GoogleOAuthResult(
    val success: Boolean,
    val refreshToken: String = "",
    val accessToken: String = "",
    val expiresInSec: Long = 3600L,
    val email: String = "",
    val error: String = ""
)

data class SpotifyOAuthResult(
    val success: Boolean,
    val refreshToken: String = "",
    val accessToken: String = "",
    val expiresInSec: Long = 3600L,
    val displayName: String = "",
    val productTier: String = "",
    val error: String = ""
)

data class OAuthCallbackPayload(
    val code: String = "",
    val state: String = "",
    val error: String = "",
    val errorDescription: String = ""
)

/**
 * Pure-JVM testable PKCE (RFC 7636) OAuth 2.0 + Loopback HTTP Callback Manager (v6.7.0)
 * for Free Personal Google Workspace (Desktop App Client IDs) and Spotify Web API (PKCE, zero secret).
 */
class OAuthLoopbackManager(
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    private val activeDeepLinkSlot = AtomicReference<Pair<String, AtomicReference<OAuthCallbackPayload?>>?>(null)
    private val activeDeepLinkDeferred = AtomicReference<Pair<String, CompletableDeferred<OAuthCallbackPayload>>?>(null)

    /**
     * Called by MainActivity when Android delivers a `jarvis://oauth/...` redirect intent
     * (either `jarvis://oauth/spotify?code=...` fallback or `jarvis://oauth/done`).
     */
    fun deliverDeepLinkCallback(uri: Uri?): Boolean {
        if (uri == null) return false
        if (!uri.scheme.equals("jarvis", ignoreCase = true) || !uri.host.equals("oauth", ignoreCase = true)) {
            return false
        }
        val path = uri.path.orEmpty().lowercase()
        if (path == "/done" || path.isBlank()) {
            return true
        }
        val code = uri.getQueryParameter("code").orEmpty().trim()
        val state = uri.getQueryParameter("state").orEmpty().trim()
        val error = uri.getQueryParameter("error").orEmpty().trim()
        val errDesc = uri.getQueryParameter("error_description").orEmpty().trim()
        if (code.isNotBlank() || error.isNotBlank()) {
            val payload = OAuthCallbackPayload(
                code = code,
                state = state,
                error = error,
                errorDescription = errDesc
            )
            var delivered = false
            activeDeepLinkSlot.get()?.let { (expectedState, slot) ->
                if (state.isBlank() || state == expectedState) {
                    slot.set(payload)
                    delivered = true
                }
            }
            activeDeepLinkDeferred.get()?.let { (expectedState, deferred) ->
                if (state.isBlank() || state == expectedState) {
                    deferred.complete(payload)
                    delivered = true
                }
            }
            return delivered
        }
        return false
    }

    /**
     * Runs the full Google Workspace OAuth 2.0 PKCE loopback authorization flow:
     * binds ephemeral `http://127.0.0.1:<port>/oauth/google/callback`, launches the system browser,
     * awaits the authorization code, exchanges for tokens, and fetches the user's Google account email.
     */
    suspend fun authorizeGoogleWorkspace(
        context: Context,
        clientId: String,
        clientSecret: String,
        includeEnterpriseKeep: Boolean = false,
        timeoutMs: Long = DEFAULT_AUTH_TIMEOUT_MS
    ): GoogleOAuthResult = withContext(Dispatchers.IO) {
        val cleanClientId = clientId.trim()
        val cleanSecret = clientSecret.trim()
        if (cleanClientId.isBlank()) {
            return@withContext GoogleOAuthResult(
                success = false,
                error = "Enter your Google OAuth Desktop Client ID first."
            )
        }

        val verifier = generateCodeVerifier()
        val challenge = computeS256Challenge(verifier)
        val state = generateState()

        val server = runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName(LOOPBACK_HOST), 0), 4)
            }
        }.getOrElse { err ->
            return@withContext GoogleOAuthResult(
                success = false,
                error = "Unable to open loopback callback port: ${err.message}"
            )
        }

        val port = server.localPort
        val redirectUri = buildGoogleRedirectUri(port)
        val authUrl = buildGoogleAuthUrl(
            clientId = cleanClientId,
            redirectUri = redirectUri,
            codeChallenge = challenge,
            state = state,
            includeEnterpriseKeep = includeEnterpriseKeep
        )

        val deepLinkSlot = AtomicReference<OAuthCallbackPayload?>(null)
        val deepLinkDeferred = CompletableDeferred<OAuthCallbackPayload>()
        activeDeepLinkSlot.set(state to deepLinkSlot)
        activeDeepLinkDeferred.set(state to deepLinkDeferred)

        try {
            val launched = launchBrowser(context, authUrl)
            if (!launched) {
                return@withContext GoogleOAuthResult(
                    success = false,
                    error = "Could not open a web browser for Google sign-in."
                )
            }

            val callback = awaitLoopbackCallback(
                serverSocket = server,
                expectedPath = GOOGLE_CALLBACK_PATH,
                expectedState = state,
                providerDisplayName = "Google Workspace",
                deepLinkSlot = deepLinkSlot,
                timeoutMs = timeoutMs
            ) ?: return@withContext GoogleOAuthResult(
                success = false,
                error = "Google authorization timed out. Please try again."
            )

            if (callback.error.isNotBlank()) {
                val detail = callback.errorDescription.ifBlank { callback.error }
                return@withContext GoogleOAuthResult(
                    success = false,
                    error = "Google authorization denied: $detail"
                )
            }
            if (callback.state != state) {
                return@withContext GoogleOAuthResult(
                    success = false,
                    error = "OAuth state mismatch. Please retry Google sign-in."
                )
            }
            if (callback.code.isBlank()) {
                return@withContext GoogleOAuthResult(
                    success = false,
                    error = "No authorization code returned by Google."
                )
            }

            val tokenRes = exchangeGoogleCode(
                clientId = cleanClientId,
                clientSecret = cleanSecret,
                code = callback.code,
                codeVerifier = verifier,
                redirectUri = redirectUri
            )
            if (tokenRes.isFailure) {
                return@withContext GoogleOAuthResult(
                    success = false,
                    error = tokenRes.exceptionOrNull()?.message ?: "Google token exchange failed."
                )
            }
            val tokens = tokenRes.getOrThrow()
            if (tokens.refreshToken.isBlank()) {
                return@withContext GoogleOAuthResult(
                    success = false,
                    error = "Google did not return a refresh token. Revoke prior access in your Google Account security settings and reconnect."
                )
            }

            val email = fetchGoogleUserEmail(tokens.accessToken).orEmpty()
            GoogleOAuthResult(
                success = true,
                refreshToken = tokens.refreshToken,
                accessToken = tokens.accessToken,
                expiresInSec = tokens.expiresInSec,
                email = email
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            Log.e(TAG, "Google OAuth failed", err)
            GoogleOAuthResult(success = false, error = err.message ?: "Google sign-in failed.")
        } finally {
            activeDeepLinkSlot.set(null)
            activeDeepLinkDeferred.set(null)
            runCatching { server.close() }
        }
    }

    /**
     * Runs the full Spotify PKCE OAuth 2.0 flow (ZERO client secret required!).
     * Strictly uses `http://127.0.0.1:48765/oauth/spotify/callback` (never `localhost`)
     * with automatic fallback to `jarvis://oauth/spotify` if port 48765 cannot be bound.
     */
    suspend fun authorizeSpotify(
        context: Context,
        clientId: String,
        useCustomSchemeFallback: Boolean = false,
        timeoutMs: Long = DEFAULT_AUTH_TIMEOUT_MS
    ): SpotifyOAuthResult = withContext(Dispatchers.IO) {
        val cleanClientId = clientId.trim()
        if (cleanClientId.isBlank()) {
            return@withContext SpotifyOAuthResult(
                success = false,
                error = "Enter your Spotify App Client ID first."
            )
        }

        val verifier = generateCodeVerifier()
        val challenge = computeS256Challenge(verifier)
        val state = generateState()

        var server: ServerSocket? = null
        val redirectUri = if (useCustomSchemeFallback) {
            SPOTIFY_CUSTOM_REDIRECT_URI
        } else {
            val bound = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName(LOOPBACK_HOST), SPOTIFY_LOOPBACK_PORT), 4)
                }
            }.getOrNull()
            if (bound != null) {
                server = bound
                SPOTIFY_LOOPBACK_REDIRECT_URI
            } else {
                SPOTIFY_CUSTOM_REDIRECT_URI
            }
        }

        val authUrl = buildSpotifyAuthUrl(
            clientId = cleanClientId,
            redirectUri = redirectUri,
            codeChallenge = challenge,
            state = state
        )

        val deepLinkSlot = AtomicReference<OAuthCallbackPayload?>(null)
        val deepLinkDeferred = CompletableDeferred<OAuthCallbackPayload>()
        activeDeepLinkSlot.set(state to deepLinkSlot)
        activeDeepLinkDeferred.set(state to deepLinkDeferred)

        try {
            val launched = launchBrowser(context, authUrl)
            if (!launched) {
                return@withContext SpotifyOAuthResult(
                    success = false,
                    error = "Could not open a web browser for Spotify sign-in."
                )
            }

            val callback = if (server != null) {
                awaitLoopbackCallback(
                    serverSocket = server,
                    expectedPath = SPOTIFY_CALLBACK_PATH,
                    expectedState = state,
                    providerDisplayName = "Spotify",
                    deepLinkSlot = deepLinkSlot,
                    timeoutMs = timeoutMs
                )
            } else {
                withTimeoutOrNull(timeoutMs) { deepLinkDeferred.await() }
            } ?: return@withContext SpotifyOAuthResult(
                success = false,
                error = "Spotify authorization timed out. Verify your Redirect URI is set to $redirectUri in the Spotify Developer Dashboard."
            )

            if (callback.error.isNotBlank()) {
                val detail = callback.errorDescription.ifBlank { callback.error }
                return@withContext SpotifyOAuthResult(
                    success = false,
                    error = "Spotify authorization denied: $detail"
                )
            }
            if (callback.state != state) {
                return@withContext SpotifyOAuthResult(
                    success = false,
                    error = "OAuth state mismatch. Please retry Spotify sign-in."
                )
            }
            if (callback.code.isBlank()) {
                return@withContext SpotifyOAuthResult(
                    success = false,
                    error = "No authorization code returned by Spotify."
                )
            }

            val tokenRes = exchangeSpotifyCode(
                clientId = cleanClientId,
                code = callback.code,
                codeVerifier = verifier,
                redirectUri = redirectUri
            )
            if (tokenRes.isFailure) {
                return@withContext SpotifyOAuthResult(
                    success = false,
                    error = tokenRes.exceptionOrNull()?.message ?: "Spotify token exchange failed."
                )
            }
            val tokens = tokenRes.getOrThrow()
            if (tokens.refreshToken.isBlank()) {
                return@withContext SpotifyOAuthResult(
                    success = false,
                    error = "Spotify did not return a refresh token."
                )
            }

            val profile = fetchSpotifyProfile(tokens.accessToken)
            SpotifyOAuthResult(
                success = true,
                refreshToken = tokens.refreshToken,
                accessToken = tokens.accessToken,
                expiresInSec = tokens.expiresInSec,
                displayName = profile.first,
                productTier = profile.second
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            Log.e(TAG, "Spotify OAuth failed", err)
            SpotifyOAuthResult(success = false, error = err.message ?: "Spotify sign-in failed.")
        } finally {
            activeDeepLinkSlot.set(null)
            activeDeepLinkDeferred.set(null)
            runCatching { server?.close() }
        }
    }

    fun exchangeGoogleCode(
        clientId: String,
        clientSecret: String,
        code: String,
        codeVerifier: String,
        redirectUri: String
    ): Result<OAuthTokenResponse> = runCatching {
        val formBuilder = FormBody.Builder()
            .add("client_id", clientId.trim())
            .add("code", code.trim())
            .add("code_verifier", codeVerifier)
            .add("redirect_uri", redirectUri)
            .add("grant_type", "authorization_code")
        if (clientSecret.isNotBlank()) {
            formBuilder.add("client_secret", clientSecret.trim())
        }
        val req = Request.Builder()
            .url(GOOGLE_TOKEN_ENDPOINT)
            .post(formBuilder.build())
            .header("Accept", "application/json")
            .build()
        executeTokenRequest(req, "Google")
    }

    fun refreshGoogleAccessToken(
        clientId: String,
        clientSecret: String,
        refreshToken: String
    ): Result<OAuthTokenResponse> = runCatching {
        val formBuilder = FormBody.Builder()
            .add("client_id", clientId.trim())
            .add("refresh_token", refreshToken.trim())
            .add("grant_type", "refresh_token")
        if (clientSecret.isNotBlank()) {
            formBuilder.add("client_secret", clientSecret.trim())
        }
        val req = Request.Builder()
            .url(GOOGLE_TOKEN_ENDPOINT)
            .post(formBuilder.build())
            .header("Accept", "application/json")
            .build()
        executeTokenRequest(req, "Google")
    }

    fun exchangeSpotifyCode(
        clientId: String,
        code: String,
        codeVerifier: String,
        redirectUri: String
    ): Result<OAuthTokenResponse> = runCatching {
        val form = FormBody.Builder()
            .add("client_id", clientId.trim())
            .add("grant_type", "authorization_code")
            .add("code", code.trim())
            .add("redirect_uri", redirectUri)
            .add("code_verifier", codeVerifier)
            .build()
        val req = Request.Builder()
            .url(SPOTIFY_TOKEN_ENDPOINT)
            .post(form)
            .header("Accept", "application/json")
            .build()
        executeTokenRequest(req, "Spotify")
    }

    fun refreshSpotifyAccessToken(
        clientId: String,
        refreshToken: String
    ): Result<OAuthTokenResponse> = runCatching {
        val form = FormBody.Builder()
            .add("client_id", clientId.trim())
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken.trim())
            .build()
        val req = Request.Builder()
            .url(SPOTIFY_TOKEN_ENDPOINT)
            .post(form)
            .header("Accept", "application/json")
            .build()
        executeTokenRequest(req, "Spotify")
    }

    fun fetchGoogleUserEmail(accessToken: String): String? = runCatching {
        val req = Request.Builder()
            .url(GOOGLE_USERINFO_ENDPOINT)
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val obj = JSONObject(resp.body?.string().orEmpty())
            obj.optString("email", "").trim().takeIf { it.isNotEmpty() }
        }
    }.getOrNull()

    fun fetchSpotifyProfile(accessToken: String): Pair<String, String> = runCatching {
        val req = Request.Builder()
            .url(SPOTIFY_ME_ENDPOINT)
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use "" to ""
            val obj = JSONObject(resp.body?.string().orEmpty())
            val name = obj.optString("display_name", "").trim()
                .ifBlank { obj.optString("id", "").trim() }
            val product = obj.optString("product", "").trim().lowercase()
            name to product
        }
    }.getOrDefault("" to "")

    private fun executeTokenRequest(req: Request, providerLabel: String): OAuthTokenResponse {
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(raw) }.getOrNull()
            if (!resp.isSuccessful) {
                val errCode = json?.optString("error", "").orEmpty()
                val errDesc = json?.optString("error_description", "").orEmpty()
                val detail = listOf(errCode, errDesc).filter { it.isNotBlank() }.joinToString(": ")
                    .ifBlank { "HTTP ${resp.code}" }
                throw IllegalStateException("$providerLabel token request failed ($detail)")
            }
            val obj = json ?: throw IllegalStateException("$providerLabel returned malformed JSON.")
            val accessToken = obj.optString("access_token", "").trim()
            if (accessToken.isBlank()) {
                throw IllegalStateException("$providerLabel response missing access_token.")
            }
            return OAuthTokenResponse(
                accessToken = accessToken,
                refreshToken = obj.optString("refresh_token", "").trim(),
                expiresInSec = obj.optLong("expires_in", 3600L).coerceAtLeast(60L),
                scope = obj.optString("scope", "").trim(),
                tokenType = obj.optString("token_type", "Bearer").trim().ifBlank { "Bearer" }
            )
        }
    }

    private fun awaitLoopbackCallback(
        serverSocket: ServerSocket,
        expectedPath: String,
        expectedState: String,
        providerDisplayName: String,
        deepLinkSlot: AtomicReference<OAuthCallbackPayload?>,
        timeoutMs: Long
    ): OAuthCallbackPayload? {
        val deadlineMs = System.currentTimeMillis() + timeoutMs
        serverSocket.soTimeout = 750

        while (System.currentTimeMillis() < deadlineMs) {
            deepLinkSlot.get()?.let { return it }
            val socket = try {
                serverSocket.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Throwable) {
                break
            }

            try {
                socket.soTimeout = 3_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                val requestLine = reader.readLine().orEmpty()
                // Drain remaining HTTP request headers
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }

                val target = requestLine.split(' ').getOrNull(1).orEmpty()
                val pathOnly = target.substringBefore('?')
                val queryStr = target.substringAfter('?', "")

                if (pathOnly != expectedPath) {
                    writeHttpResponse(socket, 204, "No Content", "text/plain", "")
                    continue
                }

                val params = parseQueryParams(queryStr)
                val payload = OAuthCallbackPayload(
                    code = params["code"].orEmpty(),
                    state = params["state"].orEmpty(),
                    error = params["error"].orEmpty(),
                    errorDescription = params["error_description"].orEmpty()
                )
                val ok = payload.code.isNotBlank() && payload.error.isBlank() && payload.state == expectedState
                val html = buildStarkCallbackHtml(
                    providerDisplayName = providerDisplayName,
                    success = ok,
                    detail = if (ok) {
                        "$providerDisplayName connected. Returning to J.A.R.V.I.S..."
                    } else {
                        payload.errorDescription.ifBlank { payload.error.ifBlank { "Authorization did not complete." } }
                    }
                )
                writeHttpResponse(socket, 200, "OK", "text/html; charset=utf-8", html)
                return payload
            } catch (err: Throwable) {
                Log.w(TAG, "Loopback socket read error", err)
            } finally {
                runCatching { socket.close() }
            }
        }
        return deepLinkSlot.get()
    }

    private fun writeHttpResponse(
        socket: java.net.Socket,
        statusCode: Int,
        reason: String,
        contentType: String,
        body: String
    ) {
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $statusCode $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(StandardCharsets.UTF_8))
        if (bodyBytes.isNotEmpty()) {
            out.write(bodyBytes)
        }
        out.flush()
    }

    private fun launchBrowser(context: Context, url: String): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    companion object {
        private const val TAG = "OAuthLoopbackManager"
        private const val DEFAULT_AUTH_TIMEOUT_MS = 180_000L

        const val LOOPBACK_HOST = "127.0.0.1"
        const val GOOGLE_CALLBACK_PATH = "/oauth/google/callback"
        const val SPOTIFY_CALLBACK_PATH = "/oauth/spotify/callback"
        const val SPOTIFY_LOOPBACK_PORT = 48765
        const val SPOTIFY_LOOPBACK_REDIRECT_URI = "http://127.0.0.1:$SPOTIFY_LOOPBACK_PORT$SPOTIFY_CALLBACK_PATH"
        const val SPOTIFY_CUSTOM_REDIRECT_URI = "jarvis://oauth/spotify"
        const val RETURN_TO_APP_URI = "jarvis://oauth/done"

        const val GOOGLE_AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
        const val GOOGLE_TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
        const val GOOGLE_USERINFO_ENDPOINT = "https://www.googleapis.com/oauth2/v2/userinfo"

        const val SPOTIFY_AUTH_ENDPOINT = "https://accounts.spotify.com/authorize"
        const val SPOTIFY_TOKEN_ENDPOINT = "https://accounts.spotify.com/api/token"
        const val SPOTIFY_ME_ENDPOINT = "https://api.spotify.com/v1/me"

        const val GOOGLE_ENTERPRISE_KEEP_SCOPE = "https://www.googleapis.com/auth/keep"

        val GOOGLE_BASE_SCOPES: List<String> = listOf(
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
            "https://www.googleapis.com/auth/contacts.readonly"
        )

        val SPOTIFY_SCOPES: List<String> = listOf(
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
            "user-read-private"
        )

        private val secureRandom = SecureRandom()
        private val base64UrlEncoder = Base64.getUrlEncoder().withoutPadding()

        private val sharedOAuthHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(com.jarvis.assistant.agent.GeminiLlmClient.preferIpv4Dns)
                .connectionSpecs(com.jarvis.assistant.agent.GeminiLlmClient.fastMobileConnectionSpecs)
                .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
                .connectionPool(okhttp3.ConnectionPool(8, 2, TimeUnit.MINUTES))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        fun defaultHttpClient(): OkHttpClient = sharedOAuthHttpClient

        fun generateCodeVerifier(): String {
            val bytes = ByteArray(64)
            secureRandom.nextBytes(bytes)
            return base64UrlEncoder.encodeToString(bytes)
        }

        fun computeS256Challenge(verifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(verifier.toByteArray(StandardCharsets.US_ASCII))
            return base64UrlEncoder.encodeToString(digest)
        }

        fun generateState(): String {
            val bytes = ByteArray(24)
            secureRandom.nextBytes(bytes)
            return base64UrlEncoder.encodeToString(bytes)
        }

        fun buildGoogleRedirectUri(port: Int): String = "http://$LOOPBACK_HOST:$port$GOOGLE_CALLBACK_PATH"

        fun resolveGoogleScopes(includeEnterpriseKeep: Boolean): List<String> =
            if (includeEnterpriseKeep) GOOGLE_BASE_SCOPES + GOOGLE_ENTERPRISE_KEEP_SCOPE else GOOGLE_BASE_SCOPES

        fun buildGoogleAuthUrl(
            clientId: String,
            redirectUri: String,
            codeChallenge: String,
            state: String,
            includeEnterpriseKeep: Boolean = false
        ): String {
            val scopes = resolveGoogleScopes(includeEnterpriseKeep).joinToString(" ")
            val params = linkedMapOf(
                "client_id" to clientId.trim(),
                "redirect_uri" to redirectUri,
                "response_type" to "code",
                "scope" to scopes,
                "access_type" to "offline",
                "prompt" to "consent",
                "code_challenge" to codeChallenge,
                "code_challenge_method" to "S256",
                "state" to state
            )
            return "$GOOGLE_AUTH_ENDPOINT?${encodeQueryParams(params)}"
        }

        fun buildSpotifyAuthUrl(
            clientId: String,
            redirectUri: String = SPOTIFY_LOOPBACK_REDIRECT_URI,
            codeChallenge: String,
            state: String
        ): String {
            val params = linkedMapOf(
                "client_id" to clientId.trim(),
                "response_type" to "code",
                "redirect_uri" to redirectUri,
                "scope" to SPOTIFY_SCOPES.joinToString(" "),
                "code_challenge" to codeChallenge,
                "code_challenge_method" to "S256",
                "state" to state
            )
            return "$SPOTIFY_AUTH_ENDPOINT?${encodeQueryParams(params)}"
        }

        fun encodeQueryParams(params: Map<String, String>): String =
            params.entries.joinToString("&") { (k, v) ->
                "${urlEncode(k)}=${urlEncode(v)}"
            }

        fun parseQueryParams(rawQuery: String): Map<String, String> {
            if (rawQuery.isBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (pair in rawQuery.split('&')) {
                if (pair.isBlank()) continue
                val idx = pair.indexOf('=')
                val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
                val rawVal = if (idx >= 0) pair.substring(idx + 1) else ""
                val key = runCatching { URLDecoder.decode(rawKey, StandardCharsets.UTF_8.name()) }.getOrDefault(rawKey)
                val value = runCatching { URLDecoder.decode(rawVal, StandardCharsets.UTF_8.name()) }.getOrDefault(rawVal)
                if (key.isNotBlank()) out[key] = value
            }
            return out
        }

        fun buildStarkCallbackHtml(
            providerDisplayName: String,
            success: Boolean,
            detail: String
        ): String {
            val safeProvider = escapeHtml(providerDisplayName)
            val safeDetail = escapeHtml(detail)
            val statusColor = if (success) "#34D399" else "#F87171"
            val heading = if (success) "$safeProvider Linked" else "Authorization Interrupted"
            val metaRedirect = if (success) {
                """<meta http-equiv="refresh" content="1;url=$RETURN_TO_APP_URI">"""
            } else ""
            val autoScript = if (success) {
                """<script>setTimeout(function(){ window.location.href = "$RETURN_TO_APP_URI"; }, 450);</script>"""
            } else ""
            return """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width,initial-scale=1">
                  $metaRedirect
                  <title>J.A.R.V.I.S. · $heading</title>
                  <style>
                    body { margin:0; min-height:100vh; display:flex; align-items:center; justify-content:center;
                      background:#06070A; color:#F4F4F5; font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif; padding:24px; }
                    .card { max-width:400px; width:100%; background:rgba(20,22,28,0.88); border:1px solid rgba(240,180,76,0.35);
                      border-radius:20px; padding:28px 24px; text-align:center; box-shadow:0 20px 60px rgba(0,0,0,0.65); }
                    .dot { width:12px; height:12px; border-radius:50%; background:$statusColor; display:inline-block;
                      margin-bottom:14px; box-shadow:0 0 18px $statusColor; }
                    h1 { margin:0 0 10px; font-size:20px; font-weight:600; letter-spacing:0.2px; }
                    p { margin:0 0 22px; font-size:14px; color:#A1A1AA; line-height:1.5; }
                    a.btn { display:inline-block; padding:12px 22px; border-radius:12px; background:#F0B44C; color:#0A0A0C;
                      text-decoration:none; font-weight:600; font-size:14px; }
                  </style>
                </head>
                <body>
                  <div class="card">
                    <div class="dot"></div>
                    <h1>$heading</h1>
                    <p>$safeDetail</p>
                    <a class="btn" href="$RETURN_TO_APP_URI">Return to J.A.R.V.I.S.</a>
                  </div>
                  $autoScript
                </body>
                </html>
            """.trimIndent()
        }

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

        private fun escapeHtml(raw: String): String = raw
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
