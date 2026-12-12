package com.jarvis.assistant.tools

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.ModelRouter
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.TaskKind
import com.jarvis.assistant.device.InstalledAppsRepository
import com.jarvis.assistant.integrations.SpotifyApiResult
import com.jarvis.assistant.integrations.SpotifyClient
import com.jarvis.assistant.integrations.SpotifyDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

// =============================================================================
// 1. SPOTIFY PLAYBACK & CONNECT CONTROL (`spotify_control`)
// =============================================================================

internal data class SpotifyWakePlayResult(
    val success: Boolean,
    val device: SpotifyDevice? = null,
    val wokeLocalApp: Boolean = false,
    val premiumRequired: Boolean = false,
    val noActiveDevice: Boolean = false,
    val remoteDeviceNotFound: Boolean = false,
    val availableDevices: List<SpotifyDevice> = emptyList(),
    val error: String = ""
)

class SpotifyControlTool(
    private val context: Context?,
    private val clientProvider: () -> SpotifyClient,
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val launchLocalSpotifyApp: () -> Boolean = { defaultLaunchLocalSpotifyApp(context) },
    private val isSpotifyAppInstalled: () -> Boolean = { defaultIsSpotifyAppInstalled(context) },
    private val localNameHintsProvider: () -> List<String> = { defaultLocalNameHints(context, settingsProvider()) },
    private val expectedDeviceTypesProvider: () -> List<String> = { defaultExpectedDeviceTypes(context) },
    private val delayFn: suspend (Long) -> Unit = { delay(it) }
) : JarvisTool {

    override val spec = ToolSpec(
        name = "spotify_control",
        description = "Control Spotify playback and Spotify Connect devices directly via the Spotify Web API: check now playing, play/search tracks/playlists/albums, pause, skip, queue, adjust volume, shuffle, repeat, list Connect devices, or transfer playback.",
        params = listOf(
            ToolParam(
                "action",
                "string",
                "Playback or Connect action.",
                required = true,
                enumValues = listOf("now_playing", "play", "pause", "next", "previous", "queue", "volume", "shuffle", "repeat", "devices", "transfer")
            ),
            ToolParam("query", "string", "Optional song, artist, album, or playlist query for play or queue.", required = false),
            ToolParam("uri", "string", "Optional exact Spotify URI (spotify:track:..., spotify:playlist:..., spotify:album:...).", required = false),
            ToolParam("device", "string", "Optional Spotify Connect device name or ID for transfer or targeted playback.", required = false),
            ToolParam("volume_percent", "integer", "Volume percentage (0-100) for action='volume'.", required = false),
            ToolParam("enabled", "boolean", "Boolean toggle for action='shuffle'.", required = false),
            ToolParam("repeat_mode", "string", "Repeat mode for action='repeat': 'track', 'context', or 'off'.", required = false, enumValues = listOf("track", "context", "off"))
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = clientProvider()
        val action = args.optString("action", "").trim().lowercase()
        val query = args.optString("query", "").trim()
        val uriArg = args.optString("uri", "").trim()
        val deviceArg = args.optString("device", "").trim()

        return when (action) {
            "now_playing" -> {
                val res = client.getPlaybackState()
                if (!res.success) return ToolExecutionOutput(false, res.error)
                val obj = res.value ?: JSONObject()
                val item = obj.optJSONObject("item")
                if (item == null) {
                    return ToolExecutionOutput(true, "Nothing is currently playing on Spotify.", JSONObject().put("playing", false))
                }
                val name = item.optString("name", "Unknown")
                val artists = formatArtists(item.optJSONArray("artists"))
                val album = item.optJSONObject("album")?.optString("name").orEmpty()
                val isPlaying = obj.optBoolean("is_playing", false)
                val deviceName = obj.optJSONObject("device")?.optString("name").orEmpty()
                val statusWord = if (isPlaying) "Playing" else "Paused"
                val devSuffix = if (deviceName.isNotBlank()) " on $deviceName" else ""
                val msg = "$statusWord '$name' by $artists$devSuffix."
                ToolExecutionOutput(
                    true,
                    msg,
                    JSONObject()
                        .put("is_playing", isPlaying)
                        .put("track", name)
                        .put("track_id", item.optString("id"))
                        .put("uri", item.optString("uri"))
                        .put("artists", artists)
                        .put("album", album)
                        .put("device", deviceName)
                )
            }

            "devices" -> {
                val res = client.getDevices()
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val devices = res.value
                if (devices.isEmpty()) {
                    return ToolExecutionOutput(true, "No active Spotify Connect devices are currently visible. Open Spotify on any device to wake it.", JSONObject().put("devices", JSONArray()))
                }
                val arr = JSONArray()
                val text = buildString {
                    appendLine("Spotify Connect devices (${devices.size}):")
                    devices.forEach { d ->
                        val active = if (d.isActive) " [ACTIVE]" else ""
                        appendLine("- ${d.name} (${d.type})$active")
                        arr.put(
                            JSONObject()
                                .put("id", d.id)
                                .put("name", d.name)
                                .put("type", d.type)
                                .put("is_active", d.isActive)
                                .put("volume_percent", d.volumePercent)
                        )
                    }
                }.trim()
                ToolExecutionOutput(true, text, JSONObject().put("devices", arr))
            }

            "transfer" -> {
                if (deviceArg.isBlank()) return ToolExecutionOutput(false, "Provide target 'device' name for transfer.")
                val localHints = localNameHintsProvider()
                val expectedTypes = expectedDeviceTypesProvider()
                val matched = if (SpotifyClient.isLocalDeviceQuery(deviceArg, localHints, platform = "android")) {
                    ensureLocalDeviceAwake(
                        client = client,
                        localNameHints = localHints,
                        expectedTypes = expectedTypes,
                        isSpotifyAppInstalled = isSpotifyAppInstalled,
                        prepareScreenForPilot = prepareScreenForPilot,
                        launchLocalSpotifyApp = launchLocalSpotifyApp,
                        delayFn = delayFn
                    ).first
                } else {
                    client.resolveDevice(deviceArg).first
                }
                if (matched == null) {
                    val all = runCatching { client.getDevices().value.orEmpty() }.getOrDefault(emptyList())
                    val avail = all.joinToString(", ") { it.name }.ifBlank { "none" }
                    return ToolExecutionOutput(false, "No Spotify Connect device matched '$deviceArg'. Available: $avail.")
                }
                val res = client.transferPlayback(matched.id, play = true)
                if (!res.success) return handlePlaybackFailure(res.premiumRequired, res.error, fallbackUri = null)
                ToolExecutionOutput(
                    true,
                    "Transferred Spotify playback to '${matched.name}'.",
                    JSONObject().put("device_id", matched.id).put("device_name", matched.name)
                )
            }

            "play" -> {
                var targetUri = uriArg
                var resolvedLabel = query.ifBlank { uriArg }
                if (targetUri.isBlank() && query.isNotBlank()) {
                    val found = findBestSpotifyUri(client, query)
                    if (found != null) {
                        targetUri = found.first
                        resolvedLabel = found.second
                    } else {
                        return ToolExecutionOutput(false, "Could not find '$query' on Spotify.")
                    }
                }
                val wakeRes = playWithLocalAppWake(
                    client = client,
                    targetUri = targetUri,
                    deviceQuery = deviceArg,
                    localNameHints = localNameHintsProvider(),
                    expectedTypes = expectedDeviceTypesProvider(),
                    isSpotifyAppInstalled = isSpotifyAppInstalled,
                    prepareScreenForPilot = prepareScreenForPilot,
                    launchLocalSpotifyApp = launchLocalSpotifyApp,
                    delayFn = delayFn
                )
                if (!wakeRes.success) {
                    if (wakeRes.remoteDeviceNotFound) {
                        val avail = wakeRes.availableDevices.joinToString(", ") { it.name }.ifBlank { "none" }
                        return ToolExecutionOutput(
                            false,
                            "No Spotify Connect device matched '$deviceArg'. Available: $avail."
                        )
                    }
                    val fallbackUri = targetUri.ifBlank {
                        if (query.isNotBlank()) "spotify:search:${SpotifyClient.enc(query)}" else null
                    }
                    return handlePlaybackFailure(
                        premiumRequired = wakeRes.premiumRequired || wakeRes.noActiveDevice,
                        apiError = wakeRes.error.ifBlank { "Unable to start Spotify playback." },
                        fallbackUri = fallbackUri
                    )
                }
                val devSuffix = wakeRes.device?.name?.let { " on $it" }.orEmpty()
                val msg = if (resolvedLabel.isNotBlank()) "Playing $resolvedLabel on Spotify$devSuffix." else "Resumed Spotify playback$devSuffix."
                ToolExecutionOutput(
                    true,
                    msg,
                    JSONObject()
                        .put("uri", targetUri)
                        .put("label", resolvedLabel)
                        .put("device", wakeRes.device?.name.orEmpty())
                        .put("woke_local_app", wakeRes.wokeLocalApp)
                )
            }

            "pause" -> {
                val (dev, _) = if (deviceArg.isNotBlank()) client.resolveDevice(deviceArg) else (null to emptyList())
                val res = client.pause(dev?.id.orEmpty())
                if (!res.success) return handlePlaybackFailure(res.premiumRequired, res.error, null)
                ToolExecutionOutput(true, "Paused Spotify playback.")
            }

            "next" -> {
                val (dev, _) = if (deviceArg.isNotBlank()) client.resolveDevice(deviceArg) else (null to emptyList())
                val res = client.nextTrack(dev?.id.orEmpty())
                if (!res.success) return handlePlaybackFailure(res.premiumRequired, res.error, null)
                ToolExecutionOutput(true, "Skipped to next track on Spotify.")
            }

            "previous" -> {
                val (dev, _) = if (deviceArg.isNotBlank()) client.resolveDevice(deviceArg) else (null to emptyList())
                val res = client.previousTrack(dev?.id.orEmpty())
                if (!res.success) return handlePlaybackFailure(res.premiumRequired, res.error, null)
                ToolExecutionOutput(true, "Returned to previous track on Spotify.")
            }

            "queue" -> {
                var targetUri = uriArg
                var label = query.ifBlank { uriArg }
                if (targetUri.isBlank() && query.isNotBlank()) {
                    val searchRes = client.search(query, types = "track", limit = 1)
                    val firstTrack = searchRes.value?.optJSONObject("tracks")?.optJSONArray("items")?.optJSONObject(0)
                    if (firstTrack != null) {
                        targetUri = firstTrack.optString("uri")
                        label = "'${firstTrack.optString("name")}' by ${formatArtists(firstTrack.optJSONArray("artists"))}"
                    }
                }
                if (targetUri.isBlank()) return ToolExecutionOutput(false, "Provide a track 'query' or 'uri' to add to the Spotify queue.")
                val (dev, _) = if (deviceArg.isNotBlank()) client.resolveDevice(deviceArg) else (null to emptyList())
                val res = client.addToQueue(targetUri, dev?.id.orEmpty())
                if (!res.success) return handlePlaybackFailure(res.premiumRequired, res.error, null)
                ToolExecutionOutput(true, "Added $label to your Spotify queue.", JSONObject().put("uri", targetUri))
            }

            "volume" -> {
                if (!args.has("volume_percent")) return ToolExecutionOutput(false, "Provide 'volume_percent' (0-100).")
                val pct = args.optInt("volume_percent", 50).coerceIn(0, 100)
                val (dev, _) = if (deviceArg.isNotBlank()) client.resolveDevice(deviceArg) else (null to emptyList())
                val res = client.setVolume(pct, dev?.id.orEmpty())
                if (!res.success) return handlePlaybackFailure(res.premiumRequired, res.error, null)
                ToolExecutionOutput(true, "Set Spotify volume to $pct%.", JSONObject().put("volume_percent", pct))
            }

            "shuffle" -> {
                val enabled = args.optBoolean("enabled", true)
                val (dev, _) = if (deviceArg.isNotBlank()) client.resolveDevice(deviceArg) else (null to emptyList())
                val res = client.setShuffle(enabled, dev?.id.orEmpty())
                if (!res.success) return handlePlaybackFailure(res.premiumRequired, res.error, null)
                ToolExecutionOutput(true, "Turned Spotify shuffle ${if (enabled) "on" else "off"}.")
            }

            "repeat" -> {
                val mode = args.optString("repeat_mode", "off").trim().lowercase()
                val (dev, _) = if (deviceArg.isNotBlank()) client.resolveDevice(deviceArg) else (null to emptyList())
                val res = client.setRepeat(mode, dev?.id.orEmpty())
                if (!res.success) return handlePlaybackFailure(res.premiumRequired, res.error, null)
                ToolExecutionOutput(true, "Set Spotify repeat mode to '$mode'.")
            }

            else -> ToolExecutionOutput(false, "Unknown spotify_control action '$action'.")
        }
    }

    private fun handlePlaybackFailure(
        premiumRequired: Boolean,
        apiError: String,
        fallbackUri: String?
    ): ToolExecutionOutput {
        if (premiumRequired && !fallbackUri.isNullOrBlank() && context != null) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUri)).apply {
                setPackage("com.spotify.music")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val opened = InstalledAppsRepository.startActivityWithBalFallback(context, intent)
            if (opened) {
                return ToolExecutionOutput(
                    true,
                    "Opened directly in the Spotify app (Web API playback requires Premium or an active Connect device).",
                    JSONObject().put("fallback_native_uri", fallbackUri).put("premium_required", true)
                )
            }
        }
        return ToolExecutionOutput(false, apiError, JSONObject().put("premium_required", premiumRequired))
    }

    companion object {
        private const val TAG = "SpotifyControlTool"
        internal const val PKG_SPOTIFY = "com.spotify.music"
        private const val WAKE_INITIAL_DELAY_MS = 800L
        private const val WAKE_POLL_INTERVAL_MS = 450L
        private const val WAKE_MAX_POLLS = 12
        private const val POST_WAKE_RETRY_DELAY_MS = 450L

        internal fun defaultIsSpotifyAppInstalled(context: Context?): Boolean {
            if (context == null) return false
            return runCatching {
                context.packageManager.getPackageInfo(PKG_SPOTIFY, 0)
                true
            }.getOrDefault(false)
        }

        internal fun defaultLaunchLocalSpotifyApp(context: Context?): Boolean {
            if (context == null) return false
            return runCatching {
                val launch = context.packageManager.getLaunchIntentForPackage(PKG_SPOTIFY)
                    ?: Intent(Intent.ACTION_VIEW, Uri.parse("spotify:")).setPackage(PKG_SPOTIFY)
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                InstalledAppsRepository.startActivityWithBalFallback(context, launch)
            }.getOrDefault(false)
        }

        internal fun defaultLocalNameHints(context: Context?, settings: JarvisSettings): List<String> {
            val hints = LinkedHashSet<String>()
            if (context != null) {
                runCatching {
                    Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
                }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }?.let { hints.add(it) }
            }
            runCatching { Build.MODEL }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }?.let { hints.add(it) }
            runCatching { Build.DEVICE }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }?.let { hints.add(it) }
            settings.effectiveDeviceName().trim()
                .takeIf { it.isNotBlank() && !it.equals("Android Device", ignoreCase = true) }
                ?.let { hints.add(it) }
            return hints.toList()
        }

        internal fun defaultExpectedDeviceTypes(context: Context?): List<String> {
            val isTablet = runCatching {
                (context?.resources?.configuration?.smallestScreenWidthDp ?: 0) >= 600
            }.getOrDefault(false)
            return if (isTablet) listOf("Tablet", "Smartphone") else listOf("Smartphone", "Tablet")
        }

        private suspend fun sendPlayUri(
            client: SpotifyClient,
            targetUri: String,
            deviceId: String
        ): SpotifyApiResult<JSONObject> = when {
            targetUri.startsWith("spotify:track:") || targetUri.startsWith("spotify:episode:") ->
                client.play(uris = listOf(targetUri), deviceId = deviceId)
            targetUri.isNotBlank() ->
                client.play(contextUri = targetUri, deviceId = deviceId)
            else ->
                client.play(deviceId = deviceId)
        }

        /**
         * Ensures THIS local Android device is visible in Spotify Connect, launching the Spotify
         * app and polling `/v1/me/player/devices` if it is currently closed/asleep.
         */
        internal suspend fun ensureLocalDeviceAwake(
            client: SpotifyClient,
            localNameHints: List<String>,
            expectedTypes: List<String> = listOf("Smartphone", "Tablet"),
            isSpotifyAppInstalled: () -> Boolean,
            prepareScreenForPilot: suspend () -> Unit,
            launchLocalSpotifyApp: () -> Boolean,
            delayFn: suspend (Long) -> Unit = { delay(it) },
            forceWake: Boolean = false
        ): Pair<SpotifyDevice?, Boolean> {
            if (!forceWake) {
                val existing = runCatching { client.getDevices().value.orEmpty() }.getOrDefault(emptyList())
                SpotifyClient.findLocalDevice(existing, localNameHints, expectedTypes)?.let { return it to false }
            }
            if (!isSpotifyAppInstalled()) return null to false

            runCatching { prepareScreenForPilot() }
            val launched = runCatching { launchLocalSpotifyApp() }.getOrDefault(false)
            if (!launched) return null to false

            for (attempt in 0 until WAKE_MAX_POLLS) {
                delayFn(if (attempt == 0) WAKE_INITIAL_DELAY_MS else WAKE_POLL_INTERVAL_MS)
                val polled = runCatching { client.getDevices().value.orEmpty() }.getOrDefault(emptyList())
                val found = SpotifyClient.findLocalDevice(polled, localNameHints, expectedTypes)
                if (found != null) {
                    return found to true
                }
            }
            return null to true
        }

        /**
         * Local-first Spotify Connect playback helper shared by `play_music` and `spotify_control`:
         * - Explicit remote device (e.g. "FireTV", "PC", "Echo Show"): targets that remote device directly.
         * - Local device (blank or "this phone" / local device name): NEVER silently hijacks an idle
         *   remote TV/FireTV/Speaker! Uses this phone if already awake in Connect, or launches the local
         *   Spotify app, waits briefly for Connect registration, and starts playback on this phone.
         */
        internal suspend fun playWithLocalAppWake(
            client: SpotifyClient,
            targetUri: String,
            deviceQuery: String = "",
            localNameHints: List<String> = emptyList(),
            expectedTypes: List<String> = listOf("Smartphone", "Tablet"),
            isSpotifyAppInstalled: () -> Boolean = { false },
            prepareScreenForPilot: suspend () -> Unit = {},
            launchLocalSpotifyApp: () -> Boolean = { false },
            delayFn: suspend (Long) -> Unit = { delay(it) }
        ): SpotifyWakePlayResult {
            val isLocalRequest = SpotifyClient.isLocalDeviceQuery(deviceQuery, localNameHints, platform = "android")
            val devicesRes = runCatching { client.getDevices() }.getOrNull()
            val devices = devicesRes?.value.orEmpty()

            // 1. Explicit remote device request (e.g. "FireTV", "PC", "Echo Show")
            if (!isLocalRequest) {
                val matched = SpotifyClient.matchDevice(devices, deviceQuery)
                if (matched == null) {
                    return SpotifyWakePlayResult(
                        success = false,
                        remoteDeviceNotFound = true,
                        availableDevices = devices,
                        error = "No Spotify Connect device matched '$deviceQuery'."
                    )
                }
                val res = sendPlayUri(client, targetUri, matched.id)
                return SpotifyWakePlayResult(
                    success = res.success,
                    device = matched,
                    premiumRequired = res.premiumRequired,
                    noActiveDevice = res.noActiveDevice,
                    availableDevices = devices,
                    error = res.error
                )
            }

            // 2. Local device already awake in Spotify Connect -> instant zero-switch playback
            val existingLocal = SpotifyClient.findLocalDevice(devices, localNameHints, expectedTypes)
            if (existingLocal != null) {
                val res = sendPlayUri(client, targetUri, existingLocal.id)
                if (res.success || res.premiumRequired) {
                    return SpotifyWakePlayResult(
                        success = res.success,
                        device = existingLocal,
                        wokeLocalApp = false,
                        premiumRequired = res.premiumRequired,
                        noActiveDevice = res.noActiveDevice,
                        availableDevices = devices,
                        error = res.error
                    )
                }
                // Stale background Connect session (404 / 502 / 503): fall through to wake local app!
                if (!res.noActiveDevice && res.httpCode !in setOf(404, 502, 503)) {
                    return SpotifyWakePlayResult(
                        success = false,
                        device = existingLocal,
                        wokeLocalApp = false,
                        availableDevices = devices,
                        error = res.error
                    )
                }
            }

            // 3. Plain resume ("resume Spotify" with no query/uri and no explicit device):
            //    if another device is currently active, resume it directly instead of stealing playback.
            if (targetUri.isBlank() && deviceQuery.isBlank() && existingLocal == null) {
                val activeRemote = devices.firstOrNull { it.isActive }
                if (activeRemote != null) {
                    val res = sendPlayUri(client, "", activeRemote.id)
                    if (res.success || res.premiumRequired) {
                        return SpotifyWakePlayResult(
                            success = res.success,
                            device = activeRemote,
                            wokeLocalApp = false,
                            premiumRequired = res.premiumRequired,
                            noActiveDevice = res.noActiveDevice,
                            availableDevices = devices,
                            error = res.error
                        )
                    }
                }
            }

            // 4. Local Spotify app is closed/asleep (or Connect socket went stale): launch Spotify,
            //    poll until THIS phone registers in Connect, then send PUT /v1/me/player/play?device_id=<phone>.
            val (wokeDev, didLaunch) = ensureLocalDeviceAwake(
                client = client,
                localNameHints = localNameHints,
                expectedTypes = expectedTypes,
                isSpotifyAppInstalled = isSpotifyAppInstalled,
                prepareScreenForPilot = prepareScreenForPilot,
                launchLocalSpotifyApp = launchLocalSpotifyApp,
                delayFn = delayFn,
                forceWake = true
            )
            if (wokeDev != null) {
                var playRes = sendPlayUri(client, targetUri, wokeDev.id)
                if (!playRes.success && !playRes.premiumRequired &&
                    (playRes.noActiveDevice || playRes.httpCode in setOf(404, 502, 503))
                ) {
                    delayFn(POST_WAKE_RETRY_DELAY_MS)
                    runCatching { client.transferPlayback(wokeDev.id, play = false) }
                    delayFn(250L)
                    playRes = sendPlayUri(client, targetUri, wokeDev.id)
                }
                runCatching {
                    Log.i(TAG, "Spotify local-wake play on '${wokeDev.name}' (${wokeDev.type}): success=${playRes.success} http=${playRes.httpCode}")
                }
                return SpotifyWakePlayResult(
                    success = playRes.success,
                    device = wokeDev,
                    wokeLocalApp = didLaunch,
                    premiumRequired = playRes.premiumRequired,
                    noActiveDevice = playRes.noActiveDevice,
                    availableDevices = devices,
                    error = playRes.error
                )
            }

            // Local device did not register (or Spotify app isn't installed): NEVER hijack an idle FireTV/TV!
            return SpotifyWakePlayResult(
                success = false,
                wokeLocalApp = didLaunch,
                noActiveDevice = true,
                availableDevices = devices,
                error = if (didLaunch) {
                    "Opened Spotify on this device, but Spotify Connect did not register it in time."
                } else {
                    "No active local Spotify Connect device found on this device."
                }
            )
        }

        internal fun selectBestTrackItem(items: JSONArray?, query: String): JSONObject? {
            if (items == null || items.length() == 0) return null
            val firstValid = (0 until items.length()).firstNotNullOfOrNull { idx ->
                items.optJSONObject(idx)?.takeIf { it.optString("uri").trim().isNotBlank() }
            } ?: return null

            val qLow = query.lowercase()
            val partMatch = Regex("\\b(?:part|pt\\.?)\\s*(\\d+)\\b").find(qLow)
            if (partMatch != null) {
                val num = partMatch.groupValues[1]
                val partRegex = Regex("\\b(?:part|pt\\.?)\\s*${Regex.escape(num)}\\b", RegexOption.IGNORE_CASE)
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val uri = item.optString("uri").trim()
                    val name = item.optString("name").trim()
                    if (uri.isNotBlank() && partRegex.containsMatchIn(name)) {
                        return item
                    }
                }
            }
            for (qualifier in listOf("remix", "acoustic", "live", "instrumental")) {
                if (Regex("\\b$qualifier\\b").containsMatchIn(qLow)) {
                    for (i in 0 until items.length()) {
                        val item = items.optJSONObject(i) ?: continue
                        val uri = item.optString("uri").trim()
                        val name = item.optString("name").trim().lowercase()
                        if (uri.isNotBlank() && name.contains(qualifier)) {
                            return item
                        }
                    }
                }
            }
            return firstValid
        }

        internal suspend fun findBestSpotifyUri(client: SpotifyClient, query: String): Pair<String, String>? {
            val qLow = query.lowercase()
            val wantsPlaylist = qLow.contains("playlist") || qLow.contains("mix")
            val wantsAlbum = qLow.contains("album")
            val wantsArtist = qLow.contains("artist") || qLow.contains("künstler")
            val cleanQuery = query
                .replace(Regex("\\b(playlist|album|artist|song|track|on spotify|auf spotify)\\b", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifBlank { query }

            val types = when {
                wantsPlaylist -> "playlist,track"
                wantsAlbum -> "album,track"
                wantsArtist -> "artist,track"
                else -> "track,playlist,album,artist"
            }
            val searchRes = client.search(cleanQuery, types = types, limit = 5)
            val root = searchRes.value ?: return null

            fun pickTrack(): Pair<String, String>? {
                val t = selectBestTrackItem(root.optJSONObject("tracks")?.optJSONArray("items"), cleanQuery) ?: return null
                val uri = t.optString("uri").trim()
                if (uri.isBlank()) return null
                return uri to "'${t.optString("name")}' by ${formatArtists(t.optJSONArray("artists"))}"
            }

            fun pickPlaylist(): Pair<String, String>? {
                val arr = root.optJSONObject("playlists")?.optJSONArray("items") ?: return null
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    val uri = p.optString("uri").trim()
                    if (uri.isNotBlank()) return uri to "playlist '${p.optString("name")}'"
                }
                return null
            }

            fun pickAlbum(): Pair<String, String>? {
                val a = root.optJSONObject("albums")?.optJSONArray("items")?.optJSONObject(0) ?: return null
                val uri = a.optString("uri").trim()
                if (uri.isBlank()) return null
                return uri to "album '${a.optString("name")}'"
            }

            fun pickArtist(): Pair<String, String>? {
                val a = root.optJSONObject("artists")?.optJSONArray("items")?.optJSONObject(0) ?: return null
                val uri = a.optString("uri").trim()
                if (uri.isBlank()) return null
                return uri to "artist '${a.optString("name")}'"
            }

            return when {
                wantsPlaylist -> pickPlaylist() ?: pickTrack()
                wantsAlbum -> pickAlbum() ?: pickTrack()
                wantsArtist -> pickArtist() ?: pickTrack()
                else -> pickTrack() ?: pickPlaylist() ?: pickAlbum() ?: pickArtist()
            }
        }

        internal fun formatArtists(arr: JSONArray?): String {
            if (arr == null || arr.length() == 0) return "Unknown Artist"
            return (0 until arr.length())
                .mapNotNull { arr.optJSONObject(it)?.optString("name")?.trim()?.takeIf { n -> n.isNotBlank() } }
                .joinToString(", ")
                .ifBlank { "Unknown Artist" }
        }
    }
}

// =============================================================================
// 2. SPOTIFY LIBRARY, AI PLAYLIST PLANNER & DISCOVERY (`spotify_library`)
// =============================================================================

data class PlannedPlaylistTrack(
    val title: String,
    val artist: String = "",
    val reason: String = "",
    val uri: String = ""
)

data class PlaylistPlan(
    val title: String,
    val description: String = "",
    val vibeSummary: String = "",
    val energyArc: String = "",
    val tracks: List<PlannedPlaylistTrack> = emptyList()
)

data class ResolvedPlaylistTrack(
    val uri: String,
    val name: String,
    val artists: String,
    val requestedTitle: String = "",
    val requestedArtist: String = "",
    val reason: String = ""
)

class SpotifyLibraryTool(
    private val clientProvider: () -> SpotifyClient,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val context: Context? = null,
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val plannerOverride: (suspend (prompt: String, systemInstruction: String) -> String)? = null,
    private val playPlaylistOverride: (suspend (playlistUri: String, deviceQuery: String) -> ToolExecutionOutput)? = null
) : JarvisTool {
    constructor(clientProvider: () -> SpotifyClient) : this(
        clientProvider = clientProvider,
        settingsProvider = { JarvisSettings() },
        context = null
    )

    override val spec = ToolSpec(
        name = "spotify_library",
        description = "Search Spotify, plan/create AI-curated playlists from a brief + taste profile, batch add/remove tracks, like songs, and browse playlists/top/recent music.",
        params = listOf(
            ToolParam(
                "action",
                "string",
                "Spotify library or playlist-planner action.",
                required = true,
                enumValues = listOf(
                    "plan_playlist", "create_curated_playlist", "search", "playlists",
                    "playlist_tracks", "create_playlist", "add_to_playlist", "remove_from_playlist",
                    "like_current", "save_track", "liked_songs", "recently_played",
                    "top_tracks", "top_artists"
                )
            ),
            ToolParam("prompt", "string", "Playlist brief: mood, genres, eras, activity, or seed artists (for plan_playlist / create_curated_playlist).", required = false),
            ToolParam("query", "string", "Search query, playlist brief fallback, or track query.", required = false),
            ToolParam("type", "string", "Search type(s) comma-separated: track, artist, album, playlist.", required = false),
            ToolParam("playlist_id", "string", "Optional Playlist ID (omit to look up by 'name').", required = false),
            ToolParam("name", "string", "Playlist title for create/plan, or natural title lookup for playlist_tracks/add/remove.", required = false),
            ToolParam("description", "string", "Optional playlist description.", required = false),
            ToolParam("tracks_json", "string", "Optional JSON array of tracks ({\"title\",\"artist\"} or \"Artist - Track\" or Spotify URIs) for batch create/add/remove.", required = false),
            ToolParam("track_uris", "string", "Optional comma-separated Spotify track URIs for batch add/remove.", required = false),
            ToolParam("track_id", "string", "Spotify track ID for save_track.", required = false),
            ToolParam("track_uri", "string", "Single Spotify track URI for add/remove.", required = false),
            ToolParam("track_count", "integer", "Target song count for plan_playlist / create_curated_playlist (5-40, default 15).", required = false),
            ToolParam("use_taste_profile", "boolean", "Personalize planned playlists with user's Spotify top tracks/artists & recent plays (default true).", required = false),
            ToolParam("energy_arc", "string", "Optional pacing arc for planned playlists.", required = false, enumValues = listOf("steady", "build_up", "cooldown", "wave")),
            ToolParam("auto_play", "boolean", "Immediately start playing the playlist after create_curated_playlist (default false).", required = false),
            ToolParam("is_public", "boolean", "Make newly created playlist public (default false).", required = false),
            ToolParam("device", "string", "Optional Spotify Connect device name when auto_play=true.", required = false),
            ToolParam("time_range", "string", "Time range for top_tracks/top_artists.", required = false, enumValues = listOf("short_term", "medium_term", "long_term")),
            ToolParam("limit", "integer", "Max items to return (default 12).", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = clientProvider()
        val action = args.optString("action", "").trim().lowercase(Locale.ROOT)
        val limit = args.optInt("limit", 12).coerceIn(1, 50)

        return when (action) {
            "plan_playlist" -> executePlanPlaylist(client, args)

            "create_curated_playlist" -> executeCreateCuratedPlaylist(client, args)

            "search" -> {
                val query = args.optString("query", "").trim()
                if (query.isBlank()) return ToolExecutionOutput(false, "Provide 'query' to search Spotify.")
                val types = args.optString("type", "track,artist,playlist").trim().ifBlank { "track,artist,playlist" }
                val res = client.search(query, types = types, limit = minOf(limit, 10))
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val root = res.value
                val summary = buildString {
                    appendLine("Spotify search for '$query':")
                    root.optJSONObject("tracks")?.optJSONArray("items")?.let { tracks ->
                        for (i in 0 until minOf(tracks.length(), 5)) {
                            val t = tracks.optJSONObject(i) ?: continue
                            appendLine("- [Track] ${t.optString("name")} — ${SpotifyControlTool.formatArtists(t.optJSONArray("artists"))} (uri=${t.optString("uri")}, id=${t.optString("id")})")
                        }
                    }
                    root.optJSONObject("playlists")?.optJSONArray("items")?.let { playlists ->
                        for (i in 0 until minOf(playlists.length(), 4)) {
                            val p = playlists.optJSONObject(i) ?: continue
                            appendLine("- [Playlist] ${p.optString("name")} (uri=${p.optString("uri")}, id=${p.optString("id")})")
                        }
                    }
                    root.optJSONObject("artists")?.optJSONArray("items")?.let { artists ->
                        for (i in 0 until minOf(artists.length(), 3)) {
                            val a = artists.optJSONObject(i) ?: continue
                            appendLine("- [Artist] ${a.optString("name")} (uri=${a.optString("uri")})")
                        }
                    }
                }.trim()
                ToolExecutionOutput(true, summary, root)
            }

            "playlists" -> {
                val res = client.getPlaylists(limit)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val items = res.value.optJSONArray("items") ?: JSONArray()
                val summary = buildString {
                    appendLine("Your Spotify playlists (${items.length()}):")
                    for (i in 0 until items.length()) {
                        val p = items.optJSONObject(i) ?: continue
                        val count = extractPlaylistTotalCount(p)
                        appendLine("- ${p.optString("name")} ($count tracks) | id=${p.optString("id")} | uri=${p.optString("uri")}")
                    }
                }.trim()
                ToolExecutionOutput(true, summary, res.value)
            }

            "playlist_tracks" -> {
                val rawPid = args.optString("playlist_id", "").trim()
                val nameLookup = args.optString("name", "").trim().ifBlank { args.optString("query", "").trim() }
                val (pid, resolvedName, resolveErr) = resolvePlaylistId(client, rawPid, nameLookup)
                if (pid.isNullOrBlank()) {
                    return ToolExecutionOutput(false, resolveErr ?: "Provide 'playlist_id' or playlist 'name' to inspect playlist tracks.")
                }
                val res = client.getPlaylistTracks(pid, limit)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val items = res.value.optJSONArray("items") ?: JSONArray()
                val header = if (resolvedName.isNotBlank()) "Tracks in '$resolvedName' (${items.length()}):" else "Playlist tracks (${items.length()}):"
                val summary = buildString {
                    appendLine(header)
                    for (i in 0 until items.length()) {
                        val t = extractPlaylistTrackObject(items.optJSONObject(i)) ?: continue
                        appendLine("- ${t.optString("name")} — ${SpotifyControlTool.formatArtists(t.optJSONArray("artists"))} (uri=${t.optString("uri")})")
                    }
                }.trim()
                ToolExecutionOutput(true, summary, res.value)
            }

            "create_playlist" -> {
                val name = args.optString("name", "").trim()
                if (name.isBlank()) return ToolExecutionOutput(false, "Provide playlist 'name'.")
                val isPublic = args.optBoolean("is_public", args.optBoolean("public", false))
                val res = client.createPlaylist(
                    name = name,
                    description = args.optString("description", ""),
                    isPublic = isPublic
                )
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(
                    true,
                    "Created Spotify playlist '$name' (id=${res.value.optString("id")}).",
                    res.value
                )
            }

            "add_to_playlist" -> {
                val rawPid = args.optString("playlist_id", "").trim()
                val nameLookup = args.optString("name", "").trim()
                val (pid, resolvedName, resolveErr) = resolvePlaylistId(client, rawPid, nameLookup)
                if (pid.isNullOrBlank()) {
                    return ToolExecutionOutput(false, resolveErr ?: "Provide 'playlist_id' or playlist 'name'.")
                }
                val candidates = parseTracksInput(
                    tracksJson = args.optString("tracks_json", ""),
                    trackUris = args.optString("track_uris", ""),
                    singleUri = args.optString("track_uri", ""),
                    singleQuery = args.optString("query", "")
                )
                if (candidates.isEmpty()) {
                    return ToolExecutionOutput(false, "Provide 'track_uri', 'track_uris', 'tracks_json', or a track 'query' to add to the playlist.")
                }
                val (resolved, missed) = resolveTracksParallel(client, candidates)
                if (resolved.isEmpty()) {
                    return ToolExecutionOutput(false, "Could not match any of the requested track(s) on Spotify.")
                }
                val res = client.addTracksToPlaylist(pid, resolved.map { it.uri })
                if (!res.success) return ToolExecutionOutput(false, res.error)
                val targetLabel = resolvedName.ifBlank { pid }
                val summary = if (resolved.size == 1) {
                    val t = resolved.first()
                    val label = if (t.name.isNotBlank()) "'${t.name}'${t.artists.takeIf { it.isNotBlank() }?.let { " by $it" }.orEmpty()}" else t.uri
                    "Added $label to playlist '$targetLabel'."
                } else {
                    val missedNote = if (missed.isNotEmpty()) " (${missed.size} unmatched)" else ""
                    "Added ${resolved.size} tracks to playlist '$targetLabel'$missedNote."
                }
                val data = (res.value ?: JSONObject())
                    .put("playlist_id", pid)
                    .put("added_count", resolved.size)
                    .put("uris", JSONArray(resolved.map { it.uri }))
                ToolExecutionOutput(true, summary, data)
            }

            "remove_from_playlist" -> {
                val rawPid = args.optString("playlist_id", "").trim()
                val nameLookup = args.optString("name", "").trim()
                val (pid, resolvedName, resolveErr) = resolvePlaylistId(client, rawPid, nameLookup)
                if (pid.isNullOrBlank()) {
                    return ToolExecutionOutput(false, resolveErr ?: "Provide 'playlist_id' or playlist 'name'.")
                }
                val candidates = parseTracksInput(
                    tracksJson = args.optString("tracks_json", ""),
                    trackUris = args.optString("track_uris", ""),
                    singleUri = args.optString("track_uri", ""),
                    singleQuery = args.optString("query", "")
                )
                if (candidates.isEmpty()) {
                    return ToolExecutionOutput(false, "Provide 'track_uri', 'track_uris', 'tracks_json', or a track 'query' to remove.")
                }
                // Match against current playlist tracks first (exact album-edition URI match!), then fallback to catalog search
                val playlistTrackItems = runCatching {
                    client.getPlaylistTracks(pid, limit = 50).value?.optJSONArray("items")
                }.getOrNull()
                val urisToRemove = LinkedHashSet<String>()
                val unresolved = mutableListOf<PlannedPlaylistTrack>()
                for (cand in candidates) {
                    val directUri = SpotifyClient.normalizeTrackUri(cand.uri)
                    if (directUri != null) {
                        urisToRemove.add(directUri)
                        continue
                    }
                    val matchedInPl = matchTrackInPlaylistItems(playlistTrackItems, cand.title, cand.artist)
                    if (matchedInPl != null) {
                        urisToRemove.add(matchedInPl)
                    } else {
                        unresolved.add(cand)
                    }
                }
                if (unresolved.isNotEmpty()) {
                    val (resolved, _) = resolveTracksParallel(client, unresolved)
                    resolved.forEach { urisToRemove.add(it.uri) }
                }
                if (urisToRemove.isEmpty()) {
                    return ToolExecutionOutput(false, "Could not find matching track(s) in playlist '${resolvedName.ifBlank { pid }}'.")
                }
                val res = client.removeTracksFromPlaylist(pid, urisToRemove.toList())
                if (!res.success) return ToolExecutionOutput(false, res.error)
                val targetLabel = resolvedName.ifBlank { pid }
                val count = urisToRemove.size
                val msg = if (count == 1) {
                    "Removed 1 track from playlist '$targetLabel'."
                } else {
                    "Removed $count tracks from playlist '$targetLabel'."
                }
                ToolExecutionOutput(
                    true,
                    msg,
                    (res.value ?: JSONObject())
                        .put("playlist_id", pid)
                        .put("removed_count", count)
                        .put("uris", JSONArray(urisToRemove.toList()))
                )
            }

            "like_current" -> {
                val stateRes = client.getPlaybackState()
                if (!stateRes.success) return ToolExecutionOutput(false, stateRes.error)
                val item = stateRes.value?.optJSONObject("item")
                    ?: return ToolExecutionOutput(false, "Nothing is currently playing on Spotify to like.")
                val trackId = item.optString("id", "").trim()
                val title = item.optString("name", "current track")
                if (trackId.isBlank()) return ToolExecutionOutput(false, "Current Spotify item does not have a savable track ID.")
                val saveRes = client.saveTracks(listOf(trackId))
                if (!saveRes.success) return ToolExecutionOutput(false, saveRes.error)
                ToolExecutionOutput(true, "Saved '$title' to your Spotify Liked Songs.", JSONObject().put("track_id", trackId).put("title", title))
            }

            "save_track" -> {
                var tid = args.optString("track_id", "").trim()
                var label = tid
                if (tid.isBlank()) {
                    val q = args.optString("query", "").trim()
                    if (q.isNotBlank()) {
                        val sRes = client.search(q, types = "track", limit = 1)
                        val t = sRes.value?.optJSONObject("tracks")?.optJSONArray("items")?.optJSONObject(0)
                        if (t != null) {
                            tid = t.optString("id")
                            label = "'${t.optString("name")}'"
                        }
                    }
                }
                if (tid.isBlank()) return ToolExecutionOutput(false, "Provide 'track_id' or 'query' to save a track.")
                val res = client.saveTracks(listOf(tid))
                if (!res.success) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Saved $label to your Spotify Liked Songs.", JSONObject().put("track_id", tid))
            }

            "liked_songs" -> {
                val res = client.getLikedSongs(limit)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val items = res.value.optJSONArray("items") ?: JSONArray()
                val summary = buildString {
                    appendLine("Recent Liked Songs (${items.length()}):")
                    for (i in 0 until items.length()) {
                        val t = items.optJSONObject(i)?.optJSONObject("track") ?: continue
                        appendLine("- ${t.optString("name")} — ${SpotifyControlTool.formatArtists(t.optJSONArray("artists"))}")
                    }
                }.trim()
                ToolExecutionOutput(true, summary, res.value)
            }

            "recently_played" -> {
                val res = client.getRecentlyPlayed(limit)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val items = res.value.optJSONArray("items") ?: JSONArray()
                val summary = buildString {
                    appendLine("Recently played on Spotify (${items.length()}):")
                    for (i in 0 until items.length()) {
                        val t = items.optJSONObject(i)?.optJSONObject("track") ?: continue
                        appendLine("- ${t.optString("name")} — ${SpotifyControlTool.formatArtists(t.optJSONArray("artists"))}")
                    }
                }.trim()
                ToolExecutionOutput(true, summary, res.value)
            }

            "top_tracks" -> {
                val range = args.optString("time_range", "medium_term")
                val res = client.getTopItems("tracks", range, limit)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val items = res.value.optJSONArray("items") ?: JSONArray()
                val summary = buildString {
                    appendLine("Your top Spotify tracks (${items.length()}):")
                    for (i in 0 until items.length()) {
                        val t = items.optJSONObject(i) ?: continue
                        appendLine("${i + 1}. ${t.optString("name")} — ${SpotifyControlTool.formatArtists(t.optJSONArray("artists"))}")
                    }
                }.trim()
                ToolExecutionOutput(true, summary, res.value)
            }

            "top_artists" -> {
                val range = args.optString("time_range", "medium_term")
                val res = client.getTopItems("artists", range, limit)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val items = res.value.optJSONArray("items") ?: JSONArray()
                val summary = buildString {
                    appendLine("Your top Spotify artists (${items.length()}):")
                    for (i in 0 until items.length()) {
                        val a = items.optJSONObject(i) ?: continue
                        appendLine("${i + 1}. ${a.optString("name")}")
                    }
                }.trim()
                ToolExecutionOutput(true, summary, res.value)
            }

            else -> ToolExecutionOutput(false, "Unknown spotify_library action '$action'.")
        }
    }

    private suspend fun resolvePlaylistId(
        client: SpotifyClient,
        explicitId: String,
        nameLookup: String
    ): Triple<String?, String, String?> {
        if (explicitId.isNotBlank()) return Triple(explicitId, nameLookup, null)
        if (nameLookup.isBlank()) return Triple(null, "", null)
        val plRes = client.getPlaylists(50)
        if (!plRes.success || plRes.value == null) {
            return Triple(null, "", plRes.error.ifBlank { "Failed to list playlists." })
        }
        val items = plRes.value.optJSONArray("items") ?: JSONArray()
        var partial: Pair<String, String>? = null
        for (i in 0 until items.length()) {
            val p = items.optJSONObject(i) ?: continue
            val id = p.optString("id", "").trim()
            val pName = p.optString("name", "").trim()
            if (id.isBlank()) continue
            if (pName.equals(nameLookup, ignoreCase = true)) {
                return Triple(id, pName, null)
            }
            if (partial == null && (pName.contains(nameLookup, ignoreCase = true) || nameLookup.contains(pName, ignoreCase = true))) {
                partial = id to pName
            }
        }
        return if (partial != null) {
            Triple(partial.first, partial.second, null)
        } else {
            Triple(null, "", "No Spotify playlist matched '$nameLookup'.")
        }
    }

    // =========================================================================
    // AI PLAYLIST PLANNER & ONE-SHOT CURATED CREATION ENGINE (v6.11.0)
    // =========================================================================

    private suspend fun executePlanPlaylist(client: SpotifyClient, args: JSONObject): ToolExecutionOutput {
        val t0 = System.currentTimeMillis()
        val brief = args.optString("prompt", "").trim()
            .ifBlank { args.optString("query", "").trim() }
            .ifBlank { args.optString("name", "").trim() }
        if (brief.isBlank()) {
            return ToolExecutionOutput(false, "Provide a 'prompt' (mood, genre, activity, or seed artists) to plan a playlist.")
        }
        val requestedName = args.optString("name", "").trim()
        val trackCount = args.optInt("track_count", DEFAULT_PLAYLIST_TRACK_COUNT).coerceIn(MIN_PLAYLIST_TRACK_COUNT, MAX_PLAYLIST_TRACK_COUNT)
        val useTasteProfile = args.optBoolean("use_taste_profile", true)
        val energyArc = args.optString("energy_arc", "").trim().lowercase(Locale.ROOT)

        val (plan, tasteUsed, err) = generatePlaylistPlan(
            client = client,
            brief = brief,
            requestedName = requestedName,
            trackCount = trackCount,
            useTasteProfile = useTasteProfile,
            energyArc = energyArc
        )
        if (plan == null || plan.tracks.isEmpty()) {
            return ToolExecutionOutput(false, err ?: "Could not generate a playlist plan for '$brief'.")
        }
        val elapsedMs = System.currentTimeMillis() - t0
        runCatching {
            Log.i(TAG_LIBRARY, "plan_playlist title='${plan.title}' tracks=${plan.tracks.size} taste=$tasteUsed elapsedMs=$elapsedMs")
        }

        val tracksArr = JSONArray().apply {
            plan.tracks.forEach { t ->
                put(
                    JSONObject()
                        .put("title", t.title)
                        .put("artist", t.artist)
                        .apply { if (t.reason.isNotBlank()) put("reason", t.reason) }
                )
            }
        }
        val compactTracksJson = JSONArray().apply {
            plan.tracks.forEach { t ->
                put(JSONObject().put("title", t.title).put("artist", t.artist))
            }
        }.toString()

        val summary = buildString {
            appendLine("Planned Spotify playlist: '${plan.title}' (${plan.tracks.size} tracks)")
            if (plan.description.isNotBlank()) appendLine("Description: ${plan.description}")
            if (plan.vibeSummary.isNotBlank()) appendLine("Vibe / Arc: ${plan.vibeSummary}")
            if (tasteUsed) appendLine("Personalized with your Spotify listening profile.")
            appendLine()
            plan.tracks.forEachIndexed { idx, t ->
                val artistPart = t.artist.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
                val reasonPart = t.reason.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                appendLine("${idx + 1}. ${t.title}$artistPart$reasonPart")
            }
            appendLine()
            appendLine("READY_TO_CREATE_TRACKS_JSON: $compactTracksJson")
            append("Ask the user if they want any tweaks, or call spotify_library(action='create_curated_playlist', name='${plan.title.replace("'", "")}', description=..., tracks_json=...) to create it on Spotify.")
        }.trim()

        val data = JSONObject()
            .put("title", plan.title)
            .put("description", plan.description)
            .put("vibe_summary", plan.vibeSummary)
            .put("energy_arc", plan.energyArc)
            .put("taste_profile_used", tasteUsed)
            .put("track_count", plan.tracks.size)
            .put("tracks", tracksArr)
            .put("tracks_json", compactTracksJson)
            .put("elapsed_ms", elapsedMs)

        return ToolExecutionOutput(true, summary, data)
    }

    private suspend fun executeCreateCuratedPlaylist(client: SpotifyClient, args: JSONObject): ToolExecutionOutput {
        val t0 = System.currentTimeMillis()
        val explicitTracks = parseTracksInput(
            tracksJson = args.optString("tracks_json", ""),
            trackUris = args.optString("track_uris", ""),
            singleUri = args.optString("track_uri", ""),
            singleQuery = ""
        )
        val brief = args.optString("prompt", "").trim()
            .ifBlank { args.optString("query", "").trim() }
        val requestedName = args.optString("name", "").trim()
        val requestedDesc = args.optString("description", "").trim()
        val trackCount = args.optInt("track_count", DEFAULT_PLAYLIST_TRACK_COUNT).coerceIn(MIN_PLAYLIST_TRACK_COUNT, MAX_PLAYLIST_TRACK_COUNT)
        val useTasteProfile = args.optBoolean("use_taste_profile", true)
        val energyArc = args.optString("energy_arc", "").trim().lowercase(Locale.ROOT)
        val isPublic = args.optBoolean("is_public", args.optBoolean("public", false))
        val autoPlay = args.optBoolean("auto_play", false)
        val deviceArg = args.optString("device", "").trim()

        var planMs = 0L
        var tasteUsed = false
        val finalTitle: String
        val finalDescription: String
        val candidates: List<PlannedPlaylistTrack>

        if (explicitTracks.isNotEmpty()) {
            candidates = explicitTracks.take(MAX_PLAYLIST_TRACK_COUNT)
            finalTitle = requestedName.ifBlank { brief.take(60).ifBlank { "J.A.R.V.I.S. Curated Mix" } }
            finalDescription = requestedDesc.ifBlank {
                if (brief.isNotBlank()) "Curated by J.A.R.V.I.S. — $brief".take(280) else "Curated by J.A.R.V.I.S."
            }
        } else {
            val planBrief = brief.ifBlank { requestedName }
            if (planBrief.isBlank()) {
                return ToolExecutionOutput(false, "Provide either 'prompt' (mood/theme brief) or 'tracks_json' to create a curated playlist.")
            }
            val tPlan = System.currentTimeMillis()
            val (plan, usedTaste, planErr) = generatePlaylistPlan(
                client = client,
                brief = planBrief,
                requestedName = requestedName,
                trackCount = trackCount,
                useTasteProfile = useTasteProfile,
                energyArc = energyArc
            )
            planMs = System.currentTimeMillis() - tPlan
            tasteUsed = usedTaste
            if (plan == null || plan.tracks.isEmpty()) {
                return ToolExecutionOutput(false, planErr ?: "Could not design tracks for '$planBrief'.")
            }
            candidates = plan.tracks
            finalTitle = requestedName.ifBlank { plan.title.ifBlank { "J.A.R.V.I.S. Curated Mix" } }
            finalDescription = requestedDesc.ifBlank { plan.description.ifBlank { "Curated by J.A.R.V.I.S." } }
        }

        val tResolve = System.currentTimeMillis()
        val (resolved, missed) = resolveTracksParallel(client, candidates)
        val resolveMs = System.currentTimeMillis() - tResolve
        if (resolved.isEmpty()) {
            return ToolExecutionOutput(false, "Could not resolve any planned tracks on Spotify for '$finalTitle'.")
        }

        val tCreate = System.currentTimeMillis()
        val createRes = client.createPlaylist(
            name = finalTitle,
            description = finalDescription,
            isPublic = isPublic
        )
        if (!createRes.success || createRes.value == null) {
            return ToolExecutionOutput(false, createRes.error.ifBlank { "Failed to create Spotify playlist '$finalTitle'." })
        }
        val playlistId = createRes.value.optString("id", "").trim()
        val playlistUri = createRes.value.optString("uri", "").trim()
            .ifBlank { if (playlistId.isNotBlank()) "spotify:playlist:$playlistId" else "" }
        val playlistUrl = createRes.value.optJSONObject("external_urls")?.optString("spotify", "").orEmpty()

        val addRes = client.addTracksToPlaylist(playlistId, resolved.map { it.uri })
        val createMs = System.currentTimeMillis() - tCreate
        if (!addRes.success) {
            return ToolExecutionOutput(
                false,
                "Created playlist '$finalTitle' (id=$playlistId), but adding tracks failed: ${addRes.error}"
            )
        }

        var autoPlayNote = ""
        var autoPlayed = false
        if (autoPlay && playlistUri.isNotBlank()) {
            val playRes = if (playPlaylistOverride != null) {
                playPlaylistOverride.invoke(playlistUri, deviceArg)
            } else {
                SpotifyControlTool(
                    context = context,
                    clientProvider = clientProvider,
                    prepareScreenForPilot = prepareScreenForPilot,
                    settingsProvider = settingsProvider
                ).execute(
                    JSONObject()
                        .put("action", "play")
                        .put("uri", playlistUri)
                        .apply { if (deviceArg.isNotBlank()) put("device", deviceArg) }
                )
            }
            autoPlayed = playRes.success
            autoPlayNote = if (playRes.success) " ${playRes.message}" else " Playback note: ${playRes.message}"
        }

        val totalMs = System.currentTimeMillis() - t0
        runCatching {
            Log.i(
                TAG_LIBRARY,
                "create_curated_playlist title='$finalTitle' resolved=${resolved.size}/${candidates.size} " +
                    "planMs=$planMs resolveMs=$resolveMs createMs=$createMs totalMs=$totalMs autoPlay=$autoPlayed"
            )
        }

        val trackListPreview = resolved.take(8).mapIndexed { i, t ->
            "${i + 1}. ${t.name} — ${t.artists}"
        }.joinToString("\n")
        val moreCount = (resolved.size - 8).coerceAtLeast(0)
        val summary = buildString {
            appendLine("Created Spotify playlist '$finalTitle' with ${resolved.size} tracks (id=$playlistId, uri=$playlistUri).")
            if (playlistUrl.isNotBlank()) appendLine("URL: $playlistUrl")
            if (missed.isNotEmpty()) appendLine("Skipped ${missed.size} unmatched suggestion(s).")
            if (trackListPreview.isNotBlank()) {
                appendLine(trackListPreview)
                if (moreCount > 0) appendLine("...and $moreCount more track(s).")
            }
            if (autoPlayNote.isNotBlank()) append(autoPlayNote.trim())
        }.trim()

        val resolvedJson = JSONArray().apply {
            resolved.forEach { t ->
                put(
                    JSONObject()
                        .put("uri", t.uri)
                        .put("name", t.name)
                        .put("artists", t.artists)
                )
            }
        }
        val data = JSONObject()
            .put("playlist_id", playlistId)
            .put("playlist_uri", playlistUri)
            .put("playlist_url", playlistUrl)
            .put("title", finalTitle)
            .put("description", finalDescription)
            .put("track_count", resolved.size)
            .put("requested_count", candidates.size)
            .put("missed_count", missed.size)
            .put("taste_profile_used", tasteUsed)
            .put("auto_played", autoPlayed)
            .put("tracks", resolvedJson)
            .put("plan_ms", planMs)
            .put("resolve_ms", resolveMs)
            .put("create_ms", createMs)
            .put("total_ms", totalMs)

        return ToolExecutionOutput(true, summary, data)
    }

    private suspend fun fetchTasteContext(client: SpotifyClient): String = coroutineScope {
        val topTracksJob = async { runCatching { client.getTopItems("tracks", "medium_term", 15).value }.getOrNull() }
        val topArtistsJob = async { runCatching { client.getTopItems("artists", "medium_term", 12).value }.getOrNull() }
        val recentJob = async { runCatching { client.getRecentlyPlayed(12).value }.getOrNull() }
        buildTasteContextSummary(
            topTracks = topTracksJob.await(),
            topArtists = topArtistsJob.await(),
            recentlyPlayed = recentJob.await()
        )
    }

    private suspend fun generatePlaylistPlan(
        client: SpotifyClient,
        brief: String,
        requestedName: String,
        trackCount: Int,
        useTasteProfile: Boolean,
        energyArc: String
    ): Triple<PlaylistPlan?, Boolean, String?> {
        val tasteBlock = if (useTasteProfile) fetchTasteContext(client) else ""
        val tasteUsed = tasteBlock.isNotBlank()
        val prompt = buildPlaylistPlannerPrompt(
            brief = brief,
            requestedName = requestedName,
            trackCount = trackCount,
            energyArc = energyArc,
            tasteSummary = tasteBlock
        )
        val rawJson = try {
            if (plannerOverride != null) {
                plannerOverride.invoke(prompt, PLAYLIST_PLANNER_SYSTEM_PROMPT)
            } else {
                val settings = settingsProvider()
                if (settings.geminiApiKey.isBlank()) {
                    return Triple(null, tasteUsed, "Gemini API key is required to plan AI playlists.")
                }
                val decision = ModelRouter.route(
                    text = "plan spotify playlist",
                    settings = settings,
                    taskKind = TaskKind.CHAT,
                    requestedComplexity = "simple"
                )
                GeminiLlmClient(
                    apiKey = settings.geminiApiKey,
                    model = decision.model,
                    thinkingLevel = decision.thinkingLevel
                ).deepThink(
                    task = prompt,
                    imagesJpeg = emptyList(),
                    systemInstruction = PLAYLIST_PLANNER_SYSTEM_PROMPT,
                    maxOutputTokens = 2048,
                    temperature = 0.65,
                    responseMimeType = "application/json"
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return Triple(null, tasteUsed, "Playlist planning failed: ${t.message ?: t.javaClass.simpleName}")
        }

        val parsed = parsePlaylistPlanJson(rawJson, fallbackName = requestedName.ifBlank { brief.take(48) })
            ?: return Triple(null, tasteUsed, "Playlist planner returned an unreadable response.")
        val capped = parsed.copy(tracks = parsed.tracks.take(trackCount))
        return Triple(capped, tasteUsed, null)
    }

    private suspend fun resolveTracksParallel(
        client: SpotifyClient,
        candidates: List<PlannedPlaylistTrack>,
        concurrency: Int = MAX_PARALLEL_SEARCH_CONCURRENCY
    ): Pair<List<ResolvedPlaylistTrack>, List<PlannedPlaylistTrack>> = coroutineScope {
        val sem = Semaphore(concurrency.coerceIn(1, 8))
        val indexedResults = candidates.mapIndexed { idx, cand ->
            async {
                val directUri = SpotifyClient.normalizeTrackUri(cand.uri)
                if (directUri != null) {
                    return@async idx to ResolvedPlaylistTrack(
                        uri = directUri,
                        name = cand.title,
                        artists = cand.artist,
                        requestedTitle = cand.title,
                        requestedArtist = cand.artist,
                        reason = cand.reason
                    )
                }
                sem.withPermit {
                    val found = resolveSingleTrack(client, cand)
                    idx to found
                }
            }
        }.awaitAll().sortedBy { it.first }

        val resolved = mutableListOf<ResolvedPlaylistTrack>()
        val missed = mutableListOf<PlannedPlaylistTrack>()
        indexedResults.forEach { (idx, res) ->
            if (res != null) resolved.add(res) else missed.add(candidates[idx])
        }
        deduplicateResolvedTracks(resolved) to missed
    }

    private suspend fun resolveSingleTrack(
        client: SpotifyClient,
        cand: PlannedPlaylistTrack
    ): ResolvedPlaylistTrack? {
        val cleanTitle = cand.title.trim()
        val cleanArtist = cand.artist.trim()
        if (cleanTitle.isBlank() && cleanArtist.isBlank()) return null

        val primaryQuery = listOf(cleanTitle, cleanArtist).filter { it.isNotBlank() }.joinToString(" ")
        val firstRes = runCatching { client.search(primaryQuery, types = "track", limit = 5) }.getOrNull()
        var best = selectBestPlannedTrackCandidate(
            items = firstRes?.value?.optJSONObject("tracks")?.optJSONArray("items"),
            expectedTitle = cleanTitle,
            expectedArtist = cleanArtist
        )

        // Fallback search with title only when artist phrasing / collaboration differs
        if (best == null && cleanTitle.isNotBlank() && cleanArtist.isNotBlank()) {
            val fallbackRes = runCatching { client.search(cleanTitle, types = "track", limit = 5) }.getOrNull()
            best = selectBestPlannedTrackCandidate(
                items = fallbackRes?.value?.optJSONObject("tracks")?.optJSONArray("items"),
                expectedTitle = cleanTitle,
                expectedArtist = cleanArtist
            )
        }

        val item = best ?: return null
        val uri = item.optString("uri", "").trim()
        if (uri.isBlank()) return null
        return ResolvedPlaylistTrack(
            uri = uri,
            name = item.optString("name", cleanTitle).trim(),
            artists = SpotifyControlTool.formatArtists(item.optJSONArray("artists")),
            requestedTitle = cleanTitle,
            requestedArtist = cleanArtist,
            reason = cand.reason
        )
    }

    companion object {
        private const val TAG_LIBRARY = "SpotifyLibraryTool"
        const val DEFAULT_PLAYLIST_TRACK_COUNT = 15
        const val MIN_PLAYLIST_TRACK_COUNT = 5
        const val MAX_PLAYLIST_TRACK_COUNT = 40
        const val MAX_PARALLEL_SEARCH_CONCURRENCY = 5

        private val UNWANTED_COVER_MARKERS = listOf(
            "karaoke", "tribute", "instrumental", "lullaby", "ringtone", "8-bit",
            "8 bit", "chipmunk", "sped up", "slowed", "reverb", "cover version",
            "originally performed by", "made famous by", "piano version", "music box"
        )

        private const val PLAYLIST_PLANNER_SYSTEM_PROMPT =
            "You are J.A.R.V.I.S., an expert music curator and DJ designing cohesive, real Spotify playlists. " +
                "Recommend ONLY real, widely available songs on Spotify with exact official track titles and primary artist names. " +
                "Never invent fake tracks, never repeat songs, respect pacing/energy arc, and return ONLY valid raw JSON with zero markdown."

        /**
         * Supports both 2026 Spotify Web API `/items` (`row.item`) and legacy `/tracks` (`row.track`).
         */
        fun extractPlaylistTrackObject(row: JSONObject?): JSONObject? {
            if (row == null) return null
            return row.optJSONObject("item") ?: row.optJSONObject("track")
        }

        /**
         * Supports both 2026 Spotify playlist objects (`items.total`) and legacy (`tracks.total`).
         */
        fun extractPlaylistTotalCount(playlist: JSONObject): Int {
            val itemsTotal = playlist.optJSONObject("items")?.optInt("total", -1) ?: -1
            if (itemsTotal >= 0) return itemsTotal
            return playlist.optJSONObject("tracks")?.optInt("total", 0) ?: 0
        }

        fun buildTasteContextSummary(
            topTracks: JSONObject?,
            topArtists: JSONObject?,
            recentlyPlayed: JSONObject?
        ): String {
            val artists = mutableListOf<String>()
            topArtists?.optJSONArray("items")?.let { arr ->
                for (i in 0 until minOf(arr.length(), 10)) {
                    val name = arr.optJSONObject(i)?.optString("name", "").orEmpty().trim()
                    if (name.isNotBlank()) artists.add(name)
                }
            }
            val tracks = mutableListOf<String>()
            topTracks?.optJSONArray("items")?.let { arr ->
                for (i in 0 until minOf(arr.length(), 12)) {
                    val t = arr.optJSONObject(i) ?: continue
                    val title = t.optString("name", "").trim()
                    val artist = SpotifyControlTool.formatArtists(t.optJSONArray("artists"))
                    if (title.isNotBlank()) tracks.add("$title — $artist")
                }
            }
            val recent = mutableListOf<String>()
            recentlyPlayed?.optJSONArray("items")?.let { arr ->
                for (i in 0 until minOf(arr.length(), 8)) {
                    val t = arr.optJSONObject(i)?.optJSONObject("track") ?: continue
                    val title = t.optString("name", "").trim()
                    val artist = SpotifyControlTool.formatArtists(t.optJSONArray("artists"))
                    if (title.isNotBlank()) recent.add("$title — $artist")
                }
            }
            if (artists.isEmpty() && tracks.isEmpty() && recent.isEmpty()) return ""
            return buildString {
                if (artists.isNotEmpty()) appendLine("User's favorite Spotify artists: ${artists.distinct().joinToString(", ")}")
                if (tracks.isNotEmpty()) appendLine("User's top Spotify tracks: ${tracks.distinct().joinToString("; ")}")
                if (recent.isNotEmpty()) appendLine("Recently played: ${recent.distinct().joinToString("; ")}")
            }.trim()
        }

        fun buildPlaylistPlannerPrompt(
            brief: String,
            requestedName: String = "",
            trackCount: Int = DEFAULT_PLAYLIST_TRACK_COUNT,
            energyArc: String = "",
            tasteSummary: String = ""
        ): String = buildString {
            appendLine("Design a cohesive Spotify playlist for this request: $brief")
            if (requestedName.isNotBlank()) appendLine("Requested playlist title: $requestedName")
            appendLine("Target track count: $trackCount songs.")
            if (energyArc.isNotBlank()) appendLine("Energy / pacing arc: $energyArc.")
            if (tasteSummary.isNotBlank()) {
                appendLine()
                appendLine("USER SPOTIFY TASTE PROFILE (blend subtly where it fits the brief; always prioritize the user's explicit genre/era/mood request):")
                appendLine(tasteSummary)
            }
            appendLine()
            appendLine("Return ONLY a single raw JSON object with this exact shape:")
            appendLine(
                """
                {
                  "title": "Short evocative playlist title",
                  "description": "Crisp 1-sentence Spotify description (max 160 chars)",
                  "vibe_summary": "Concise pacing/mood arc note (1 sentence)",
                  "energy_arc": "steady|build_up|cooldown|wave",
                  "tracks": [
                    {"title": "Exact Song Title", "artist": "Primary Artist", "reason": "3-8 word fit note"}
                  ]
                }
                """.trimIndent()
            )
            appendLine("Rules:")
            appendLine("- Return exactly $trackCount distinct real tracks widely available on Spotify.")
            appendLine("- Limit any single artist to at most 2 tracks unless the user requested a single-artist playlist.")
            appendLine("- Sequence the tracks thoughtfully from opener to closer.")
        }.trim()

        fun parsePlaylistPlanJson(raw: String, fallbackName: String = ""): PlaylistPlan? {
            val cleaned = stripJsonFences(raw)
            if (cleaned.isBlank()) return null
            val obj = runCatching { JSONObject(cleaned) }.getOrNull() ?: return null
            val title = obj.optString("title", "").trim()
                .ifBlank { obj.optString("name", "").trim() }
                .ifBlank { fallbackName.trim().ifBlank { "J.A.R.V.I.S. Curated Mix" } }
            val description = obj.optString("description", "").trim().take(280)
            val vibeSummary = obj.optString("vibe_summary", "").trim()
            val energyArc = obj.optString("energy_arc", "").trim()
            val arr = obj.optJSONArray("tracks") ?: obj.optJSONArray("songs") ?: JSONArray()
            val seen = HashSet<String>()
            val tracks = mutableListOf<PlannedPlaylistTrack>()
            for (i in 0 until arr.length()) {
                val entry = arr.opt(i) ?: continue
                val parsed = when (entry) {
                    is JSONObject -> {
                        val t = entry.optString("title", "").trim().ifBlank { entry.optString("name", "").trim() }
                        val a = entry.optString("artist", "").trim().ifBlank { entry.optString("artists", "").trim() }
                        val r = entry.optString("reason", "").trim()
                        val u = entry.optString("uri", "").trim()
                        if (t.isBlank() && u.isBlank()) null else PlannedPlaylistTrack(t, a, r, u)
                    }
                    is String -> parseTrackLine(entry)
                    else -> null
                } ?: continue
                val key = "${normalizeMatchText(parsed.title)}|${normalizeMatchText(parsed.artist)}"
                if (key != "|" && seen.add(key)) {
                    tracks.add(parsed)
                }
            }
            if (tracks.isEmpty()) return null
            return PlaylistPlan(
                title = title,
                description = description,
                vibeSummary = vibeSummary,
                energyArc = energyArc,
                tracks = tracks
            )
        }

        fun parseTracksInput(
            tracksJson: String,
            trackUris: String = "",
            singleUri: String = "",
            singleQuery: String = ""
        ): List<PlannedPlaylistTrack> {
            val out = mutableListOf<PlannedPlaylistTrack>()
            val rawJson = stripJsonFences(tracksJson)
            if (rawJson.isNotBlank()) {
                val arr = runCatching {
                    if (rawJson.startsWith("{")) {
                        val o = JSONObject(rawJson)
                        o.optJSONArray("tracks") ?: o.optJSONArray("songs") ?: o.optJSONArray("uris")
                    } else {
                        JSONArray(rawJson)
                    }
                }.getOrNull()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        when (val item = arr.opt(i)) {
                            is JSONObject -> {
                                val t = item.optString("title", "").trim().ifBlank { item.optString("name", "").trim() }
                                val a = item.optString("artist", "").trim().ifBlank { item.optString("artists", "").trim() }
                                val r = item.optString("reason", "").trim()
                                val u = item.optString("uri", "").trim()
                                if (t.isNotBlank() || u.isNotBlank()) {
                                    out.add(PlannedPlaylistTrack(t, a, r, u))
                                }
                            }
                            is String -> parseTrackLine(item)?.let { out.add(it) }
                        }
                    }
                } else {
                    rawJson.split('\n', ';').forEach { line ->
                        parseTrackLine(line)?.let { out.add(it) }
                    }
                }
            }
            if (trackUris.isNotBlank()) {
                trackUris.split(',', '\n', ';', ' ').forEach { token ->
                    val clean = token.trim()
                    if (clean.isNotBlank()) {
                        val normUri = if (clean.startsWith("spotify:track:")) clean else "spotify:track:$clean"
                        out.add(PlannedPlaylistTrack(title = "", artist = "", uri = normUri))
                    }
                }
            }
            if (out.isEmpty()) {
                val su = singleUri.trim()
                if (su.isNotBlank()) {
                    out.add(PlannedPlaylistTrack(title = "", artist = "", uri = su))
                } else if (singleQuery.isNotBlank()) {
                    parseTrackLine(singleQuery)?.let { out.add(it) }
                }
            }
            return out
        }

        fun scoreTrackCandidate(
            item: JSONObject,
            expectedTitle: String,
            expectedArtist: String
        ): Int {
            val itemName = item.optString("name", "").trim()
            val itemArtists = SpotifyControlTool.formatArtists(item.optJSONArray("artists"))
            val normItemName = normalizeMatchText(itemName)
            val normItemArtists = normalizeMatchText(itemArtists)
            val normExpTitle = normalizeMatchText(expectedTitle)
            val normExpArtist = normalizeMatchText(expectedArtist)

            var score = 0
            if (normExpTitle.isNotBlank()) {
                score += when {
                    normItemName == normExpTitle -> 55
                    normItemName.startsWith(normExpTitle) || normExpTitle.startsWith(normItemName) -> 35
                    normItemName.contains(normExpTitle) || normExpTitle.contains(normItemName) -> 24
                    else -> {
                        val expWords = normExpTitle.split(' ').filter { it.length >= 2 }.toSet()
                        val itemWords = normItemName.split(' ').filter { it.length >= 2 }.toSet()
                        val overlap = expWords.intersect(itemWords).size
                        if (expWords.isNotEmpty()) (overlap * 24) / expWords.size else 0
                    }
                }
            }

            if (normExpArtist.isNotBlank()) {
                val artistNames = mutableListOf<String>()
                item.optJSONArray("artists")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val n = normalizeMatchText(arr.optJSONObject(i)?.optString("name", "").orEmpty())
                        if (n.isNotBlank()) artistNames.add(n)
                    }
                }
                score += when {
                    artistNames.any { it == normExpArtist } -> 50
                    artistNames.any { it.contains(normExpArtist) || normExpArtist.contains(it) } ||
                        normItemArtists.contains(normExpArtist) -> 35
                    else -> {
                        val expWords = normExpArtist.split(' ').filter { it.length >= 2 }.toSet()
                        val itemWords = normItemArtists.split(' ').filter { it.length >= 2 }.toSet()
                        val overlap = expWords.intersect(itemWords).size
                        if (overlap > 0 && expWords.isNotEmpty()) (overlap * 22) / expWords.size else -20
                    }
                }
            }

            // Penalize karaoke / tribute / cover / sped-up knockoffs unless explicitly requested
            val combinedExp = "$normExpTitle $normExpArtist"
            val combinedItem = "$normItemName $normItemArtists"
            for (marker in UNWANTED_COVER_MARKERS) {
                if (combinedItem.contains(marker) && !combinedExp.contains(marker)) {
                    score -= 45
                    break
                }
            }

            // Popularity tie-breaker (+0..10) favors canonical studio releases
            val popularity = item.optInt("popularity", 0).coerceIn(0, 100)
            score += popularity / 10
            return score
        }

        fun selectBestPlannedTrackCandidate(
            items: JSONArray?,
            expectedTitle: String,
            expectedArtist: String
        ): JSONObject? {
            if (items == null || items.length() == 0) return null
            var best: JSONObject? = null
            var bestScore = Int.MIN_VALUE
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (item.optString("uri", "").isBlank()) continue
                val s = scoreTrackCandidate(item, expectedTitle, expectedArtist)
                if (s > bestScore) {
                    bestScore = s
                    best = item
                }
            }
            return best
        }

        fun deduplicateResolvedTracks(tracks: List<ResolvedPlaylistTrack>): List<ResolvedPlaylistTrack> {
            val seenUris = HashSet<String>()
            val seenNameArtist = HashSet<String>()
            val out = mutableListOf<ResolvedPlaylistTrack>()
            for (t in tracks) {
                if (t.uri.isBlank() || !seenUris.add(t.uri)) continue
                val key = "${normalizeMatchText(t.name)}|${normalizeMatchText(t.artists.substringBefore(','))}"
                if (key != "|" && !seenNameArtist.add(key)) continue
                out.add(t)
            }
            return out
        }

        internal fun matchTrackInPlaylistItems(
            items: JSONArray?,
            expectedTitle: String,
            expectedArtist: String
        ): String? {
            if (items == null || items.length() == 0) return null
            var bestUri: String? = null
            var bestScore = 25 // minimum confidence to match inside playlist
            for (i in 0 until items.length()) {
                val trackObj = extractPlaylistTrackObject(items.optJSONObject(i)) ?: continue
                val uri = trackObj.optString("uri", "").trim()
                if (uri.isBlank()) continue
                val s = scoreTrackCandidate(trackObj, expectedTitle, expectedArtist)
                if (s > bestScore) {
                    bestScore = s
                    bestUri = uri
                }
            }
            return bestUri
        }

        private fun parseTrackLine(raw: String): PlannedPlaylistTrack? {
            val clean = raw.trim().removePrefix("-").removePrefix("•").trim()
                .replace(Regex("^\\d+[.)]\\s*"), "")
            if (clean.isBlank()) return null
            if (clean.startsWith("spotify:track:")) {
                return PlannedPlaylistTrack(title = "", artist = "", uri = clean)
            }
            val dashParts = clean.split(Regex("\\s+[—–-]\\s+"), limit = 2)
            if (dashParts.size == 2) {
                return PlannedPlaylistTrack(title = dashParts[1].trim(), artist = dashParts[0].trim())
            }
            val byIdx = clean.indexOf(" by ", ignoreCase = true)
            if (byIdx > 0) {
                val t = clean.substring(0, byIdx).trim()
                val a = clean.substring(byIdx + 4).trim()
                if (t.isNotBlank()) return PlannedPlaylistTrack(title = t, artist = a)
            }
            return PlannedPlaylistTrack(title = clean, artist = "")
        }

        private fun stripJsonFences(raw: String): String {
            var s = raw.trim()
            if (s.startsWith("```")) {
                val nl = s.indexOf('\n')
                if (nl >= 0) s = s.substring(nl + 1)
                val end = s.lastIndexOf("```")
                if (end >= 0) s = s.substring(0, end)
                s = s.trim()
            }
            if (!s.startsWith("{") && !s.startsWith("[")) {
                val firstObj = s.indexOf('{')
                val lastObj = s.lastIndexOf('}')
                val firstArr = s.indexOf('[')
                val lastArr = s.lastIndexOf(']')
                s = when {
                    firstObj >= 0 && lastObj > firstObj && (firstArr < 0 || firstObj < firstArr) ->
                        s.substring(firstObj, lastObj + 1)
                    firstArr >= 0 && lastArr > firstArr ->
                        s.substring(firstArr, lastArr + 1)
                    else -> s
                }
            }
            return s.trim()
        }

        private fun normalizeMatchText(s: String): String = s.lowercase(Locale.ROOT)
            .replace(Regex("\\([^)]*(remaster|feat|ft\\.|deluxe|radio edit|version|mono|stereo)[^)]*\\)"), " ")
            .replace(Regex("[^\\p{L}\\p{N}\\s]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
