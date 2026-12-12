package com.jarvis.assistant.integrations

import android.util.Log
import com.jarvis.assistant.agent.JarvisSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class SpotifyApiResult<T>(
    val success: Boolean,
    val value: T? = null,
    val httpCode: Int = 0,
    val premiumRequired: Boolean = false,
    val noActiveDevice: Boolean = false,
    val error: String = ""
)

data class SpotifyDevice(
    val id: String,
    val name: String,
    val type: String,
    val isActive: Boolean,
    val volumePercent: Int
)

/**
 * Spotify Web API PKCE Client (v6.7.0).
 *
 * Uses zero client secret (PKCE refresh tokens), single-flight Mutex refresh with automatic
 * rotated-refresh-token persistence, and explicit `PREMIUM_REQUIRED` / `NO_ACTIVE_DEVICE` detection
 * so callers can fall back seamlessly to native Spotify app / URI flows on Free accounts.
 */
class SpotifyClient(
    private val settingsProvider: () -> JarvisSettings,
    private val onRefreshTokenRotated: (newRefreshToken: String) -> Unit = {},
    private val httpClient: OkHttpClient = OAuthLoopbackManager.defaultHttpClient(),
    private val oauthManager: OAuthLoopbackManager = OAuthLoopbackManager(httpClient),
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val tokenMutex = Mutex()
    private var cachedAccessToken: String = ""
    private var tokenExpiresAtMs: Long = 0L
    private var cachedRefreshTokenKey: String = ""
    @Volatile
    private var cachedUserId: String = ""

    fun isConnected(): Boolean = settingsProvider().isSpotifyConnected()

    fun primeAccessToken(accessToken: String, expiresInSec: Long, refreshToken: String) {
        cachedAccessToken = accessToken.trim()
        tokenExpiresAtMs = clock() + (expiresInSec.coerceAtLeast(60L) * 1_000L)
        cachedRefreshTokenKey = refreshToken.trim()
    }

    fun invalidateToken() {
        cachedAccessToken = ""
        tokenExpiresAtMs = 0L
        cachedRefreshTokenKey = ""
        cachedUserId = ""
    }

    suspend fun getValidAccessToken(forceRefresh: Boolean = false): Result<String> = tokenMutex.withLock {
        val s = settingsProvider()
        if (!s.isSpotifyConnected()) {
            return Result.failure(IllegalStateException("Spotify is not connected. Connect Spotify in Jarvis Settings -> Ecosystem & integrations."))
        }
        val now = clock()
        val sameToken = cachedRefreshTokenKey == s.spotifyRefreshToken.trim()
        if (!forceRefresh && sameToken && cachedAccessToken.isNotBlank() && (tokenExpiresAtMs - now) > REFRESH_MARGIN_MS) {
            return Result.success(cachedAccessToken)
        }
        val refreshed = withContext(Dispatchers.IO) {
            oauthManager.refreshSpotifyAccessToken(
                clientId = s.spotifyClientId,
                refreshToken = s.spotifyRefreshToken
            )
        }
        if (refreshed.isFailure) {
            cachedAccessToken = ""
            tokenExpiresAtMs = 0L
            return Result.failure(
                refreshed.exceptionOrNull() ?: IllegalStateException("Failed to refresh Spotify access token.")
            )
        }
        val tok = refreshed.getOrThrow()
        cachedAccessToken = tok.accessToken
        tokenExpiresAtMs = clock() + (tok.expiresInSec * 1_000L)
        val effectiveRefresh = if (tok.refreshToken.isNotBlank() && tok.refreshToken != s.spotifyRefreshToken.trim()) {
            onRefreshTokenRotated(tok.refreshToken)
            tok.refreshToken
        } else {
            s.spotifyRefreshToken.trim()
        }
        cachedRefreshTokenKey = effectiveRefresh
        Result.success(cachedAccessToken)
    }

    private suspend fun executeJson(
        method: String,
        pathAndQuery: String,
        jsonBody: JSONObject? = null,
        retryOn401: Boolean = true
    ): SpotifyApiResult<JSONObject> {
        val tokenRes = getValidAccessToken(forceRefresh = false)
        if (tokenRes.isFailure) {
            return SpotifyApiResult(false, error = tokenRes.exceptionOrNull()?.message ?: "Spotify authentication unavailable.")
        }
        val url = if (pathAndQuery.startsWith("http")) pathAndQuery else "$API_BASE$pathAndQuery"
        val first = runHttp(method, url, tokenRes.getOrThrow(), jsonBody)
        if (first.httpCode == 401 && retryOn401) {
            val refreshed = getValidAccessToken(forceRefresh = true)
            if (refreshed.isSuccess) {
                return runHttp(method, url, refreshed.getOrThrow(), jsonBody)
            }
        }
        return first
    }

    private suspend fun runHttp(
        method: String,
        url: String,
        accessToken: String,
        jsonBody: JSONObject?
    ): SpotifyApiResult<JSONObject> = withContext(Dispatchers.IO) {
        runCatching {
            val reqBody: RequestBody? = when {
                jsonBody != null -> jsonBody.toString().toRequestBody(JSON_MEDIA_TYPE)
                method.uppercase() in setOf("POST", "PUT", "PATCH") -> "".toRequestBody(JSON_MEDIA_TYPE)
                else -> null
            }
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")
            when (method.uppercase()) {
                "GET" -> reqBuilder.get()
                "DELETE" -> if (reqBody != null) reqBuilder.delete(reqBody) else reqBuilder.delete()
                "POST" -> reqBuilder.post(reqBody ?: "".toRequestBody(JSON_MEDIA_TYPE))
                "PUT" -> reqBuilder.put(reqBody ?: "".toRequestBody(JSON_MEDIA_TYPE))
                "PATCH" -> reqBuilder.patch(reqBody ?: "".toRequestBody(JSON_MEDIA_TYPE))
                else -> reqBuilder.method(method.uppercase(), reqBody)
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val parsed = if (raw.isBlank()) JSONObject() else runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
                    SpotifyApiResult(success = true, value = parsed, httpCode = resp.code)
                } else {
                    val err = parseSpotifyError(raw, resp.code)
                    Log.w(TAG, "HTTP ${resp.code} ${method.uppercase()} ${url.substringBefore('?')} -> ${err.error}")
                    err
                }
            }
        }.getOrElse { err ->
            Log.w(TAG, "Network error ${method.uppercase()} ${url.substringBefore('?')}: ${err.message ?: "unknown"}")
            SpotifyApiResult(success = false, error = "Spotify API network error: ${err.message ?: "unknown"}")
        }
    }

    // =========================================================================
    // PROFILE & PLAYER
    // =========================================================================

    suspend fun getMe(): SpotifyApiResult<JSONObject> {
        val res = executeJson("GET", "/v1/me")
        if (res.success && res.value != null) {
            val id = res.value.optString("id", "").trim()
            if (id.isNotBlank()) cachedUserId = id
        }
        return res
    }

    suspend fun getPlaybackState(): SpotifyApiResult<JSONObject> =
        executeJson("GET", "/v1/me/player")

    suspend fun getDevices(): SpotifyApiResult<List<SpotifyDevice>> {
        val res = executeJson("GET", "/v1/me/player/devices")
        if (!res.success) {
            return SpotifyApiResult(
                success = false,
                httpCode = res.httpCode,
                premiumRequired = res.premiumRequired,
                noActiveDevice = res.noActiveDevice,
                error = res.error
            )
        }
        val arr = res.value?.optJSONArray("devices") ?: JSONArray()
        val list = buildList {
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i) ?: continue
                val id = d.optString("id", "").trim()
                if (id.isBlank()) continue
                add(
                    SpotifyDevice(
                        id = id,
                        name = d.optString("name", "Spotify Device").trim(),
                        type = d.optString("type", "Unknown").trim(),
                        isActive = d.optBoolean("is_active", false),
                        volumePercent = d.optInt("volume_percent", -1)
                    )
                )
            }
        }
        return SpotifyApiResult(true, list, res.httpCode)
    }

    suspend fun transferPlayback(deviceId: String, play: Boolean = true): SpotifyApiResult<JSONObject> {
        val body = JSONObject()
            .put("device_ids", JSONArray().put(deviceId.trim()))
            .put("play", play)
        return executeJson("PUT", "/v1/me/player", body)
    }

    suspend fun play(
        contextUri: String = "",
        uris: List<String> = emptyList(),
        deviceId: String = ""
    ): SpotifyApiResult<JSONObject> {
        val body = JSONObject().apply {
            if (contextUri.isNotBlank()) put("context_uri", contextUri.trim())
            if (uris.isNotEmpty()) put("uris", JSONArray(uris))
        }
        val query = if (deviceId.isNotBlank()) "?device_id=${enc(deviceId.trim())}" else ""
        return executeJson("PUT", "/v1/me/player/play$query", if (body.length() > 0) body else null)
    }

    suspend fun pause(deviceId: String = ""): SpotifyApiResult<JSONObject> {
        val query = if (deviceId.isNotBlank()) "?device_id=${enc(deviceId.trim())}" else ""
        return executeJson("PUT", "/v1/me/player/pause$query")
    }

    suspend fun nextTrack(deviceId: String = ""): SpotifyApiResult<JSONObject> {
        val query = if (deviceId.isNotBlank()) "?device_id=${enc(deviceId.trim())}" else ""
        return executeJson("POST", "/v1/me/player/next$query")
    }

    suspend fun previousTrack(deviceId: String = ""): SpotifyApiResult<JSONObject> {
        val query = if (deviceId.isNotBlank()) "?device_id=${enc(deviceId.trim())}" else ""
        return executeJson("POST", "/v1/me/player/previous$query")
    }

    suspend fun addToQueue(uri: String, deviceId: String = ""): SpotifyApiResult<JSONObject> {
        val q = buildString {
            append("?uri=${enc(uri.trim())}")
            if (deviceId.isNotBlank()) append("&device_id=${enc(deviceId.trim())}")
        }
        return executeJson("POST", "/v1/me/player/queue$q")
    }

    suspend fun setVolume(volumePercent: Int, deviceId: String = ""): SpotifyApiResult<JSONObject> {
        val vol = volumePercent.coerceIn(0, 100)
        val q = buildString {
            append("?volume_percent=$vol")
            if (deviceId.isNotBlank()) append("&device_id=${enc(deviceId.trim())}")
        }
        return executeJson("PUT", "/v1/me/player/volume$q")
    }

    suspend fun setShuffle(enabled: Boolean, deviceId: String = ""): SpotifyApiResult<JSONObject> {
        val q = buildString {
            append("?state=$enabled")
            if (deviceId.isNotBlank()) append("&device_id=${enc(deviceId.trim())}")
        }
        return executeJson("PUT", "/v1/me/player/shuffle$q")
    }

    suspend fun setRepeat(mode: String, deviceId: String = ""): SpotifyApiResult<JSONObject> {
        val normalized = when (mode.trim().lowercase()) {
            "track", "song", "one" -> "track"
            "context", "playlist", "album", "all", "on" -> "context"
            else -> "off"
        }
        val q = buildString {
            append("?state=$normalized")
            if (deviceId.isNotBlank()) append("&device_id=${enc(deviceId.trim())}")
        }
        return executeJson("PUT", "/v1/me/player/repeat$q")
    }

    // =========================================================================
    // SEARCH & LIBRARY
    // =========================================================================

    suspend fun search(
        query: String,
        types: String = "track,artist,album,playlist",
        limit: Int = 8
    ): SpotifyApiResult<JSONObject> {
        val cap = limit.coerceIn(1, 20)
        val path = "/v1/search?q=${enc(query.trim())}&type=${enc(types.trim())}&limit=$cap"
        return executeJson("GET", path)
    }

    suspend fun getPlaylists(limit: Int = 20): SpotifyApiResult<JSONObject> =
        executeJson("GET", "/v1/me/playlists?limit=${limit.coerceIn(1, 50)}")

    suspend fun getPlaylistTracks(playlistId: String, limit: Int = 25): SpotifyApiResult<JSONObject> {
        val cap = limit.coerceIn(1, 50)
        val encId = enc(playlistId.trim())
        val primary = executeJson("GET", "/v1/playlists/$encId/items?limit=$cap")
        if (primary.success || primary.httpCode !in setOf(404, 405)) {
            return primary
        }
        return executeJson("GET", "/v1/playlists/$encId/tracks?limit=$cap")
    }

    suspend fun createPlaylist(
        name: String,
        description: String = "",
        isPublic: Boolean = false
    ): SpotifyApiResult<JSONObject> {
        val body = JSONObject()
            .put("name", name.trim().ifBlank { "J.A.R.V.I.S. Playlist" })
            .put("description", description.trim())
            .put("public", isPublic)
        val primary = executeJson("POST", "/v1/me/playlists", body)
        if (primary.success || primary.httpCode !in setOf(404, 405)) {
            return primary
        }
        val userId = cachedUserId.ifBlank {
            val me = getMe()
            if (!me.success || me.value == null) return primary
            me.value.optString("id", "").trim()
        }
        if (userId.isBlank()) {
            return primary
        }
        return executeJson("POST", "/v1/users/${enc(userId)}/playlists", body)
    }

    suspend fun addTracksToPlaylist(playlistId: String, uris: List<String>): SpotifyApiResult<JSONObject> {
        val cleanUris = uris.mapNotNull { normalizeTrackUri(it) }.distinct()
        if (cleanUris.isEmpty()) {
            return SpotifyApiResult(false, error = "No valid Spotify track URIs provided.")
        }
        val encId = enc(playlistId.trim())
        var lastResult: SpotifyApiResult<JSONObject> = SpotifyApiResult(true, JSONObject())
        for (chunk in cleanUris.chunked(100)) {
            val body = JSONObject().put("uris", JSONArray(chunk))
            val primary = executeJson("POST", "/v1/playlists/$encId/items", body)
            val chunkRes = if (primary.success || primary.httpCode !in setOf(404, 405)) {
                primary
            } else {
                executeJson("POST", "/v1/playlists/$encId/tracks", body)
            }
            if (!chunkRes.success) return chunkRes
            lastResult = chunkRes
        }
        return lastResult
    }

    suspend fun removeTracksFromPlaylist(playlistId: String, uris: List<String>): SpotifyApiResult<JSONObject> {
        val cleanUris = uris.mapNotNull { normalizeTrackUri(it) }.distinct()
        if (cleanUris.isEmpty()) {
            return SpotifyApiResult(false, error = "No valid Spotify track URIs provided to remove.")
        }
        val encId = enc(playlistId.trim())
        var lastResult: SpotifyApiResult<JSONObject> = SpotifyApiResult(true, JSONObject())
        for (chunk in cleanUris.chunked(100)) {
            val uriObjects = JSONArray().apply {
                chunk.forEach { put(JSONObject().put("uri", it)) }
            }
            val primaryBody = JSONObject().put("items", uriObjects)
            val primary = executeJson("DELETE", "/v1/playlists/$encId/items", primaryBody)
            val chunkRes = if (primary.success || primary.httpCode !in setOf(400, 404, 405)) {
                primary
            } else {
                val legacyBody = JSONObject().put("tracks", uriObjects)
                executeJson("DELETE", "/v1/playlists/$encId/tracks", legacyBody)
            }
            if (!chunkRes.success) return chunkRes
            lastResult = chunkRes
        }
        return lastResult
    }

    suspend fun saveTracks(trackIds: List<String>): SpotifyApiResult<JSONObject> {
        val normalizedUris = trackIds.mapNotNull { normalizeTrackUri(it) }
        if (normalizedUris.isEmpty()) {
            return SpotifyApiResult(false, error = "No valid Spotify track IDs provided.")
        }
        val encodedUris = enc(normalizedUris.joinToString(","))
        val primary = executeJson("PUT", "/v1/me/library?uris=$encodedUris")
        if (primary.success || primary.httpCode !in setOf(400, 404, 405)) {
            return primary
        }
        val bareIds = normalizedUris.map { it.substringAfterLast(':') }
        val body = JSONObject().put("ids", JSONArray(bareIds))
        return executeJson("PUT", "/v1/me/tracks", body)
    }

    suspend fun getLikedSongs(limit: Int = 20): SpotifyApiResult<JSONObject> =
        executeJson("GET", "/v1/me/tracks?limit=${limit.coerceIn(1, 50)}")

    suspend fun getRecentlyPlayed(limit: Int = 15): SpotifyApiResult<JSONObject> =
        executeJson("GET", "/v1/me/player/recently-played?limit=${limit.coerceIn(1, 50)}")

    suspend fun getTopItems(
        type: String = "tracks",
        timeRange: String = "medium_term",
        limit: Int = 15
    ): SpotifyApiResult<JSONObject> {
        val cleanType = if (type.equals("artists", ignoreCase = true)) "artists" else "tracks"
        val cleanRange = when (timeRange.trim().lowercase()) {
            "short_term", "month", "recent" -> "short_term"
            "long_term", "all_time", "year" -> "long_term"
            else -> "medium_term"
        }
        return executeJson("GET", "/v1/me/top/$cleanType?time_range=$cleanRange&limit=${limit.coerceIn(1, 50)}")
    }

    /**
     * Resolves a target playback device ID: if [deviceQuery] is given, matches against Spotify Connect
     * devices; otherwise returns the currently active device (or first available device if none active).
     */
    suspend fun resolveDevice(deviceQuery: String = ""): Pair<SpotifyDevice?, List<SpotifyDevice>> {
        val devicesRes = getDevices()
        val devices = devicesRes.value.orEmpty()
        if (devices.isEmpty()) return null to emptyList()
        if (deviceQuery.isNotBlank()) {
            return matchDevice(devices, deviceQuery) to devices
        }
        val active = devices.firstOrNull { it.isActive } ?: devices.firstOrNull()
        return active to devices
    }

    /**
     * Safely verifies live read-only Spotify Web API connectivity across OAuth, Profile,
     * Playback State, Connect Devices, Playlists, and Search.
     */
    suspend fun runFullHealthCheck(): List<ServiceHealthItem> {
        if (!isConnected()) {
            return listOf(ServiceHealthItem("Spotify", false, "Not connected"))
        }
        val results = mutableListOf<ServiceHealthItem>()

        val tokRes = getValidAccessToken(forceRefresh = true)
        if (tokRes.isFailure) {
            results.add(
                ServiceHealthItem(
                    "Spotify OAuth Token",
                    false,
                    tokRes.exceptionOrNull()?.message ?: "Token refresh failed"
                )
            )
            return results
        }
        results.add(ServiceHealthItem("Spotify OAuth Token", true, "Refreshed OK"))

        val meRes = getMe()
        results.add(
            ServiceHealthItem(
                "Spotify Profile (/v1/me)",
                meRes.success,
                if (meRes.success) "OK (HTTP ${meRes.httpCode})" else meRes.error
            )
        )

        val playerRes = getPlaybackState()
        results.add(
            ServiceHealthItem(
                "Spotify Playback State (/v1/me/player)",
                playerRes.success,
                if (playerRes.success) "OK (HTTP ${playerRes.httpCode})" else playerRes.error
            )
        )

        val devicesRes = getDevices()
        results.add(
            ServiceHealthItem(
                "Spotify Connect Devices (/v1/me/player/devices)",
                devicesRes.success,
                if (devicesRes.success) "OK (${devicesRes.value?.size ?: 0} devices)" else devicesRes.error
            )
        )

        val playlistsRes = getPlaylists(limit = 1)
        results.add(
            ServiceHealthItem(
                "Spotify Playlists (/v1/me/playlists)",
                playlistsRes.success,
                if (playlistsRes.success) {
                    val cnt = playlistsRes.value?.optJSONArray("items")?.length() ?: 0
                    "OK ($cnt returned)"
                } else playlistsRes.error
            )
        )

        val searchRes = search(query = "test", types = "track", limit = 1)
        results.add(
            ServiceHealthItem(
                "Spotify Search (/v1/search)",
                searchRes.success,
                if (searchRes.success) "OK (HTTP ${searchRes.httpCode})" else searchRes.error
            )
        )

        return results
    }

    companion object {
        private const val TAG = "SpotifyClient"
        private const val REFRESH_MARGIN_MS = 60_000L
        const val API_BASE = "https://api.spotify.com"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun normalizeTrackUri(rawIdOrUri: String): String? {
            val trimmed = rawIdOrUri.trim()
            return when {
                trimmed.isBlank() -> null
                trimmed.startsWith("spotify:") -> trimmed
                else -> "spotify:track:$trimmed"
            }
        }

        fun enc(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

        fun parseSpotifyError(rawBody: String, httpCode: Int): SpotifyApiResult<JSONObject> {
            val parsed = runCatching { JSONObject(rawBody) }.getOrNull()
            val errObj = parsed?.optJSONObject("error")
            val message = errObj?.optString("message", "").orEmpty().trim()
            val reason = errObj?.optString("reason", "").orEmpty().trim()
            val combined = "$reason $message $rawBody".uppercase()
            val premiumRequired = httpCode == 403 && (reason.equals("PREMIUM_REQUIRED", ignoreCase = true) || combined.contains("PREMIUM_REQUIRED"))
            val noActiveDevice = httpCode == 404 && (reason.equals("NO_ACTIVE_DEVICE", ignoreCase = true) || combined.contains("NO_ACTIVE_DEVICE"))
            val errText = when {
                premiumRequired -> "Spotify Premium is required for direct Web API playback control."
                noActiveDevice -> "No active Spotify Connect playback device found."
                message.isNotBlank() -> "Spotify API HTTP $httpCode: $message"
                else -> "Spotify API HTTP $httpCode"
            }
            return SpotifyApiResult(
                success = false,
                httpCode = httpCode,
                premiumRequired = premiumRequired,
                noActiveDevice = noActiveDevice,
                error = errText
            )
        }

        fun isLocalDeviceQuery(
            deviceQuery: String,
            localNameHints: List<String> = emptyList(),
            platform: String = "android"
        ): Boolean {
            val q = deviceQuery.trim().lowercase()
            if (q.isBlank()) return true

            val commonLocalAliases = listOf(
                "this device", "my device", "here", "hier", "local",
                "dieses gerät", "dieses geraet", "auf diesem gerät", "auf diesem geraet"
            )
            if (commonLocalAliases.any { q == it || q.contains(it) }) return true

            val platformAliases = when (platform.lowercase()) {
                "windows", "pc", "desktop" -> listOf(
                    "this pc", "my pc", "this computer", "my computer", "desktop",
                    "dieser pc", "dieser rechner", "mein pc", "mein rechner"
                )
                else -> listOf(
                    "this phone", "my phone", "this smartphone", "my smartphone",
                    "this tablet", "my tablet", "dieses handy", "mein handy",
                    "dieses smartphone", "mein smartphone", "dieses telefon"
                )
            }
            if (platformAliases.any { q == it || q.contains(it) }) return true

            val exactSingleAliases = when (platform.lowercase()) {
                "windows", "pc", "desktop" -> setOf("pc", "computer", "windows", "laptop", "rechner")
                else -> setOf("phone", "handy", "smartphone", "mobile", "tablet")
            }
            if (q in exactSingleAliases) return true

            val genericNames = setOf("android device", "android", "device", "windows", "pc", "iphone", "ipad")
            val cleanHints = localNameHints
                .map { it.trim().lowercase() }
                .filter { it.length >= 3 && it !in genericNames }
            if (cleanHints.any { hint -> q == hint || (q.length >= 3 && (hint.contains(q) || q.contains(hint))) }) {
                return true
            }
            return false
        }

        /**
         * Selects THIS local device from Spotify Connect's `/v1/me/player/devices` list without
         * ever falling back to unrelated remote TVs, FireTVs, Cast receivers, or smart speakers.
         */
        fun findLocalDevice(
            devices: List<SpotifyDevice>,
            localNameHints: List<String> = emptyList(),
            expectedTypes: List<String> = listOf("Smartphone", "Tablet")
        ): SpotifyDevice? {
            if (devices.isEmpty()) return null
            val genericNames = setOf("android device", "android", "device", "smartphone", "tablet", "phone")
            val cleanHints = localNameHints
                .map { it.trim().lowercase() }
                .filter { it.length >= 3 && it !in genericNames }
                .distinct()
            val expectedSet = expectedTypes.map { it.lowercase() }.toSet()

            // 1. Exact case-insensitive match against this device's known names (Settings.Global.DEVICE_NAME / Build.MODEL / Jarvis name)
            for (hint in cleanHints) {
                devices.firstOrNull { it.name.trim().lowercase() == hint }?.let { return it }
            }

            // 2. Partial name match restricted to matching local device types (e.g. Smartphone / Tablet)
            for (hint in cleanHints) {
                devices.firstOrNull { d ->
                    val dName = d.name.trim().lowercase()
                    d.type.lowercase() in expectedSet &&
                        dName.length >= 3 &&
                        (dName.contains(hint) || hint.contains(dName))
                }?.let { return it }
            }

            // 3. Active device of the expected local type (preferring exact priority order in expectedTypes)
            for (t in expectedTypes) {
                devices.firstOrNull { it.isActive && it.type.equals(t, ignoreCase = true) }?.let { return it }
            }

            // 4. Any awake Connect device of the expected local type (never TV / CastVideo / Speaker / Computer on phone)
            for (t in expectedTypes) {
                devices.firstOrNull { it.type.equals(t, ignoreCase = true) }?.let { return it }
            }

            return null
        }

        fun matchDevice(devices: List<SpotifyDevice>, query: String): SpotifyDevice? {
            val q = query.trim().lowercase()
            if (q.isBlank()) return null
            devices.firstOrNull { it.name.equals(q, ignoreCase = true) }?.let { return it }
            devices.firstOrNull { it.name.lowercase().contains(q) || q.contains(it.name.lowercase()) }?.let { return it }

            val phoneAliases = listOf("this phone", "my phone", "phone", "handy", "smartphone", "mobile", "dieses gerät", "dieses smartphone", "dieses handy")
            if (phoneAliases.any { q.contains(it) }) {
                devices.firstOrNull { it.type.equals("Smartphone", ignoreCase = true) }?.let { return it }
            }
            val tabletAliases = listOf("tablet", "ipad")
            if (tabletAliases.any { q.contains(it) }) {
                devices.firstOrNull { it.type.equals("Tablet", ignoreCase = true) }?.let { return it }
            }
            val pcAliases = listOf("pc", "computer", "desktop", "windows", "laptop", "rechner", "mac")
            if (pcAliases.any { Regex("(^|\\b)${Regex.escape(it)}(\\b|$)").containsMatchIn(q) }) {
                devices.firstOrNull { it.type.equals("Computer", ignoreCase = true) }?.let { return it }
            }
            val speakerAliases = listOf("speaker", "echo", "alexa", "sonos", "lautsprecher")
            if (speakerAliases.any { q.contains(it) }) {
                devices.firstOrNull { it.type.equals("Speaker", ignoreCase = true) }?.let { return it }
            }
            val tvAliases = listOf("tv", "television", "fernseher", "firetv", "fire tv", "chromecast")
            if (tvAliases.any { q.contains(it) }) {
                devices.firstOrNull { it.type.equals("TV", ignoreCase = true) || it.type.equals("CastVideo", ignoreCase = true) }?.let { return it }
            }
            return null
        }
    }
}
