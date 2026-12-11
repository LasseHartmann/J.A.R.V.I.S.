package com.jarvis.assistant.tools

import android.Manifest
import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.provider.ContactsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.device.InstalledAppsRepository
import com.jarvis.assistant.integrations.SpotifyClient
import com.jarvis.assistant.services.JarvisAccessibilityService
import com.jarvis.assistant.services.JarvisNotificationListenerService
import com.jarvis.assistant.services.ScreenSnapshot
import com.jarvis.assistant.services.ScreenTreeSerializer
import com.jarvis.assistant.services.UiNodeSnapshot
import kotlinx.coroutines.delay
import org.json.JSONObject

class SendWhatsAppTool(
    private val context: Context,
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {
    override val spec = ToolSpec(
        name = "send_whatsapp",
        description = "Jump directly into a WhatsApp chat with a contact (by name from Contacts or phone number) with an optional pre-filled message, skipping slow app search and typing. Returns the opened WhatsApp CURRENT SCREEN so you can tap Send immediately if requested.",
        params = listOf(
            ToolParam("contact_name", "string", "Contact's name in address book (e.g. 'Thomas').", required = false),
            ToolParam("phone_number", "string", "Direct phone number if contact_name isn't used.", required = false),
            ToolParam("message", "string", "Optional message text to pre-fill in the chat.", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val contactName = args.optString("contact_name", "").trim()
        val rawNumber = args.optString("phone_number", "").trim()
        val message = args.optString("message", "").trim()

        var resolvedName = contactName
        var resolvedPhone = rawNumber

        if (resolvedPhone.isBlank() && contactName.isNotBlank()) {
            val lookup = lookupFirstContactNumber(context, contactName)
            if (lookup != null) {
                resolvedName = lookup.first
                resolvedPhone = lookup.second
            } else {
                return ToolExecutionOutput(
                    false,
                    "No phone number found for '$contactName' in Contacts (ensure Contacts permission is granted, or use open_app('WhatsApp') to search inside WhatsApp)."
                )
            }
        }

        val digits = normalizeWhatsAppPhone(resolvedPhone)
        if (digits.length < 7) {
            return ToolExecutionOutput(false, "Invalid phone number '$resolvedPhone' for WhatsApp.")
        }

        prepareScreenForPilot()

        val uriStr = buildString {
            append("https://api.whatsapp.com/send?phone=").append(digits)
            if (message.isNotBlank()) {
                append("&text=").append(Uri.encode(message))
            }
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage(WHATSAPP_PACKAGE)
        }

        val opened = InstalledAppsRepository.startActivityWithBalFallback(context, intent) ||
            InstalledAppsRepository.startActivityWithBalFallback(
                context,
                Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )

        if (!opened) {
            return ToolExecutionOutput(false, "WhatsApp is not installed or blocked from launching.")
        }

        val a11y = JarvisAccessibilityService.instance
        val screenAppendix = if (a11y != null) {
            delay(1_050L)
            val snap = a11y.captureScreenSnapshot()
            if (snap != null && snap.nodes.isNotEmpty()) {
                "\n\nCURRENT SCREEN:\n${ScreenTreeSerializer.formatForLlm(snap)}"
            } else ""
        } else ""

        val label = resolvedName.ifBlank { "+$digits" }
        val prefillNote = if (message.isNotBlank()) " with message pre-filled (tap Send button if user asked to send)" else ""
        return ToolExecutionOutput(
            true,
            "Opened WhatsApp chat with $label$prefillNote.$screenAppendix"
        )
    }

    private fun lookupFirstContactNumber(context: Context, query: String): Pair<String, String>? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        return runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$query%"),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0).orEmpty()
                    val num = c.getString(1).orEmpty()
                    if (num.isNotBlank()) name to num else null
                } else null
            }
        }.getOrNull()
    }

    companion object {
        private const val WHATSAPP_PACKAGE = "com.whatsapp"

        /**
         * Converts human phone numbers (e.g. "+49 176 123456", "0049 176...", "0176 123456")
         * into WhatsApp international digits without leading '+'.
         */
        fun normalizeWhatsAppPhone(raw: String, defaultCountryCode: String = "49"): String {
            val trimmed = raw.trim()
            val cleaned = trimmed.replace(Regex("[^0-9+]"), "")
            return when {
                cleaned.startsWith("+") -> cleaned.drop(1)
                cleaned.startsWith("00") -> cleaned.drop(2)
                cleaned.startsWith("0") && cleaned.length >= 8 -> defaultCountryCode + cleaned.drop(1)
                else -> cleaned
            }
        }
    }
}

class PlayMusicTool(
    private val context: Context,
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val spotifyClientProvider: () -> SpotifyClient? = { null },
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() }
) : JarvisTool {
    override val spec = ToolSpec(
        name = "play_music",
        description = "Directly search and start playing a song, artist, album, playlist, podcast, or video in Spotify, YouTube Music, or YouTube without manual UI clicking.",
        params = listOf(
            ToolParam("query", "string", "Song, artist, playlist, or video title (e.g. 'Daft Punk Get Lucky', 'lofi beats').", required = true),
            ToolParam(
                "app",
                "string",
                "Target media app: spotify (default for music), youtube_music, youtube, or auto.",
                required = false,
                enumValues = listOf("spotify", "youtube_music", "youtube", "auto")
            ),
            ToolParam(
                "device",
                "string",
                "Optional Spotify Connect playback device to switch to (e.g. 'This phone', 'PC', 'Echo Show', 'FireTV').",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val query = args.optString("query", "").trim()
        if (query.isBlank()) return ToolExecutionOutput(false, "Media search query is empty.")
        val appChoice = args.optString("app", "auto").trim().lowercase()
        val targetDevice = args.optString("device", "").trim()

        // Fast-path: when Spotify Web API is connected and Spotify is requested (or auto default),
        // play directly via Web API — waking the local Spotify app first when playing locally and
        // the phone isn't registered in Connect yet (never hijacking an idle remote FireTV/TV/speaker).
        val spotifyClient = spotifyClientProvider()
        val useSpotifyApi = spotifyClient != null && spotifyClient.isConnected() &&
            (appChoice == "spotify" || (appChoice == "auto" && (hasPkg(PKG_SPOTIFY) || targetDevice.isNotBlank())))
        var alreadyPreparedScreen = false
        if (useSpotifyApi) {
            val found = runCatching { SpotifyControlTool.findBestSpotifyUri(spotifyClient, query) }.getOrNull()
            if (found != null) {
                val (uri, label) = found
                val wakeRes = runCatching {
                    SpotifyControlTool.playWithLocalAppWake(
                        client = spotifyClient,
                        targetUri = uri,
                        deviceQuery = targetDevice,
                        localNameHints = SpotifyControlTool.defaultLocalNameHints(context, settingsProvider()),
                        expectedTypes = SpotifyControlTool.defaultExpectedDeviceTypes(context),
                        isSpotifyAppInstalled = { hasPkg(PKG_SPOTIFY) },
                        prepareScreenForPilot = {
                            alreadyPreparedScreen = true
                            prepareScreenForPilot()
                        },
                        launchLocalSpotifyApp = { SpotifyControlTool.defaultLaunchLocalSpotifyApp(context) }
                    )
                }.getOrNull()
                if (wakeRes != null && wakeRes.success) {
                    val devSuffix = wakeRes.device?.name?.let { " on $it" }.orEmpty()
                    return ToolExecutionOutput(
                        true,
                        "Playing $label on Spotify$devSuffix.",
                        JSONObject()
                            .put("source", "spotify_web_api")
                            .put("uri", uri)
                            .put("label", label)
                            .put("device", wakeRes.device?.name.orEmpty())
                            .put("woke_local_app", wakeRes.wokeLocalApp)
                    )
                }
                // If PREMIUM_REQUIRED or local device didn't register in time, fall through cleanly to native intent + Accessibility
            }
        }

        if (!alreadyPreparedScreen) {
            prepareScreenForPilot()
        }

        val targetPkg = when (appChoice) {
            "spotify" -> PKG_SPOTIFY
            "youtube_music", "ytmusic" -> PKG_YT_MUSIC
            "youtube", "yt" -> PKG_YOUTUBE
            else -> when {
                hasPkg(PKG_SPOTIFY) -> PKG_SPOTIFY
                hasPkg(PKG_YT_MUSIC) -> PKG_YT_MUSIC
                hasPkg(PKG_YOUTUBE) -> PKG_YOUTUBE
                else -> null
            }
        }

        // Snapshot current per-app MediaSession track BEFORE launching so Jarvis chimes/TTS can NEVER cause false positives!
        val beforeSession = queryActiveMediaSession(context, targetPkg)

        val mediaIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            putExtra(SearchManager.QUERY, query)
            putExtra(MediaStore.EXTRA_MEDIA_TITLE, query)
            if (targetPkg != null && hasPkg(targetPkg)) {
                setPackage(targetPkg)
            }
        }

        val ok = InstalledAppsRepository.startActivityWithBalFallback(context, mediaIntent) || run {
            val fallbackUri = when (targetPkg) {
                PKG_SPOTIFY -> Uri.parse("spotify:search:${Uri.encode(query)}")
                else -> Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
            }
            val fallback = Intent(Intent.ACTION_VIEW, fallbackUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (targetPkg != null && hasPkg(targetPkg)) setPackage(targetPkg)
            }
            InstalledAppsRepository.startActivityWithBalFallback(context, fallback)
        }

        val appLabel = when (targetPkg) {
            PKG_SPOTIFY -> "Spotify"
            PKG_YT_MUSIC -> "YouTube Music"
            PKG_YOUTUBE -> "YouTube"
            else -> "media player"
        }
        if (!ok) {
            return ToolExecutionOutput(false, "Unable to start playback for '$query' in $appLabel.")
        }

        // Spotify & YouTube land on search results without auto-playing; use Accessibility pilot to tap the result!
        val a11y = JarvisAccessibilityService.instance
        if (a11y != null && (targetPkg == PKG_SPOTIFY || targetPkg == PKG_YOUTUBE || targetPkg == PKG_YT_MUSIC)) {
            var snap: ScreenSnapshot? = null
            // Poll up to ~3.2s until the fresh search results render (using proper break, never fooled by Jarvis TTS audio!)
            for (attempt in 0 until 11) {
                delay(if (attempt == 0) 850L else 240L)

                // Only accept auto-play if target app's own MediaSession genuinely started a matching/new track
                val liveSession = queryActiveMediaSession(context, targetPkg)
                if (didNewPlaybackStart(beforeSession, liveSession, query)) {
                    val trackName = liveSession?.title?.ifBlank { query } ?: query
                    return ToolExecutionOutput(true, "Playing '$trackName' in $appLabel.")
                }

                val current = a11y.captureScreenSnapshot()
                if (current != null && current.packageName == targetPkg) {
                    snap = current
                    if (targetPkg == PKG_SPOTIFY) {
                        val readyRow = findBestSpotifyResultRow(current.nodes, query)
                        if (readyRow != null && isSearchScreenFreshForQuery(current.nodes, query, attempt)) {
                            break
                        }
                    }
                }
            }

            if (targetPkg == PKG_SPOTIFY && snap != null) {
                val bestRow = findBestSpotifyResultRow(snap.nodes, query)
                if (bestRow != null) {
                    val (rowNode, titleLabel) = bestRow
                    val (tapped, _) = a11y.tapElement(rowNode.index, null)
                    if (tapped) {
                        delay(950L)
                        var liveSession = queryActiveMediaSession(context, PKG_SPOTIFY)
                        // If tapping opened an Artist/Playlist/Album page instead of playing immediately, tap Play!
                        if (liveSession?.isPlaying != true) {
                            val postSnap = a11y.captureScreenSnapshot()
                            if (postSnap != null && postSnap.packageName == PKG_SPOTIFY) {
                                val playBtn = findPlayButtonNode(postSnap.nodes)
                                if (playBtn != null) {
                                    a11y.tapElement(playBtn.index, null)
                                    delay(800L)
                                    liveSession = queryActiveMediaSession(context, PKG_SPOTIFY)
                                }
                            }
                        }
                        if (liveSession?.isPlaying == true) {
                            val playedName = liveSession.title.ifBlank { titleLabel.ifBlank { query } }
                            if (targetDevice.isNotBlank()) {
                                val switchRes = SwitchSpotifyDeviceTool(context, prepareScreenForPilot)
                                    .switchDeviceInternal(targetDevice, skipLaunchIfAlreadyInSpotify = true)
                                return ToolExecutionOutput(
                                    true,
                                    "Playing '$playedName' in Spotify. ${switchRes.message}"
                                )
                            }
                            return ToolExecutionOutput(true, "Playing '$playedName' in Spotify.")
                        }
                        val latest = a11y.captureScreenSnapshot()
                        val screenStr = latest?.let { "\n\nCURRENT SCREEN:\n${ScreenTreeSerializer.formatForLlm(it)}" }.orEmpty()
                        return ToolExecutionOutput(
                            true,
                            "Tapped '${titleLabel.ifBlank { query }}' in Spotify, but playback wasn't confirmed yet — tap Play or the track from CURRENT SCREEN.$screenStr"
                        )
                    }
                }
            }

            // Playback did not start yet (e.g. YouTube video list or Spotify still loading): return CURRENT SCREEN!
            val latest = a11y.captureScreenSnapshot()
            val screenStr = latest?.let { "\n\nCURRENT SCREEN:\n${ScreenTreeSerializer.formatForLlm(it)}" }.orEmpty()
            return ToolExecutionOutput(
                true,
                "Opened search for '$query' in $appLabel. Playback has not started yet — tap the best matching result from CURRENT SCREEN.$screenStr"
            )
        }

        return ToolExecutionOutput(true, "Opened '$query' in $appLabel.")
    }

    private data class MediaSessionState(
        val isPlaying: Boolean,
        val title: String,
        val positionMs: Long
    )

    private fun queryActiveMediaSession(context: Context, targetPkg: String?): MediaSessionState? {
        if (targetPkg.isNullOrBlank()) return null
        return runCatching {
            val mgr = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return null
            val listener = ComponentName(context, JarvisNotificationListenerService::class.java)
            val controllers = mgr.getActiveSessions(listener)
            val match = controllers.firstOrNull { it.packageName == targetPkg } ?: return null
            val state = match.playbackState
            val isPlaying = state?.state == PlaybackState.STATE_PLAYING ||
                state?.state == PlaybackState.STATE_BUFFERING
            val title = match.metadata?.description?.title?.toString().orEmpty().trim()
            MediaSessionState(isPlaying = isPlaying, title = title, positionMs = state?.position ?: 0L)
        }.getOrNull()
    }

    private fun didNewPlaybackStart(
        before: MediaSessionState?,
        now: MediaSessionState?,
        query: String
    ): Boolean {
        if (now == null || !now.isPlaying) return false
        if (before == null || !before.isPlaying) {
            // Transitioned from paused/stopped -> playing; verify title changed or matches query
            val titleChanged = now.title.isNotBlank() && !now.title.equals(before?.title, ignoreCase = true)
            val titleMatches = now.title.isNotBlank() && queryMatchesTitle(query, now.title)
            return titleChanged || titleMatches
        }
        // Was already playing before -> only true if track title actually switched to something new
        return now.title.isNotBlank() && !now.title.equals(before.title, ignoreCase = true)
    }

    private fun queryMatchesTitle(query: String, title: String): Boolean {
        val tLower = title.lowercase()
        val tokens = query.lowercase().split(Regex("\\s+")).filter { it.length >= 3 }
        return tokens.any { tLower.contains(it) }
    }

    /**
     * Avoids tapping stale search results from a previous query while Spotify is updating the list.
     */
    private fun isSearchScreenFreshForQuery(nodes: List<UiNodeSnapshot>, query: String, attempt: Int): Boolean {
        if (attempt >= 4) return true
        val editNode = nodes.firstOrNull { it.editable && it.text.isNotBlank() } ?: return true
        val editText = editNode.text.trim().lowercase()
        val qLower = query.trim().lowercase()
        if (editText == qLower || editText.contains(qLower) || qLower.contains(editText)) return true
        val qTokens = qLower.split(Regex("\\s+")).filter { it.length >= 3 }
        return qTokens.isNotEmpty() && qTokens.any { editText.contains(it) }
    }

    private fun hasPkg(pkg: String): Boolean = runCatching {
        context.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    companion object {
        private const val PKG_SPOTIFY = "com.spotify.music"
        private const val PKG_YT_MUSIC = "com.google.android.apps.youtube.music"
        private const val PKG_YOUTUBE = "com.google.android.youtube"

        /**
         * Inspects a Spotify search-results UiNodeSnapshot list and picks the best clickable
         * result row (preferring playlist/album/artist if explicitly requested, otherwise top song/result).
         */
        internal fun findBestSpotifyResultRow(
            nodes: List<UiNodeSnapshot>,
            query: String
        ): Pair<UiNodeSnapshot, String>? {
            data class RowCandidate(
                val row: UiNodeSnapshot,
                val title: String,
                val subtitle: String
            )

            val candidates = ArrayList<RowCandidate>()
            for (i in nodes.indices) {
                val n = nodes[i]
                val vid = n.viewId.substringAfterLast('/')
                if (!n.clickable) continue
                if (vid != "row_root" && !vid.contains("search_result", ignoreCase = true)) continue

                // Collect child title & subtitle nodes right after row_root
                var title = ""
                var subtitle = ""
                var j = i + 1
                while (j < nodes.size && j <= i + 6) {
                    val next = nodes[j]
                    val nextVid = next.viewId.substringAfterLast('/')
                    if (next.clickable && nextVid == "row_root") break
                    if (nextVid == "title" && title.isBlank()) title = next.text
                    else if (nextVid == "subtitle" && subtitle.isBlank()) subtitle = next.text
                    j++
                }
                candidates.add(RowCandidate(n, title, subtitle))
            }
            if (candidates.isEmpty()) return null

            val qLower = query.lowercase()
            val wantsPlaylist = qLower.contains("playlist") || qLower.contains("mix")
            val wantsAlbum = qLower.contains("album")
            val wantsArtist = qLower.contains("artist") || qLower.contains("künstler")

            val preferred = when {
                wantsPlaylist -> candidates.firstOrNull { it.subtitle.contains("playlist", ignoreCase = true) }
                wantsAlbum -> candidates.firstOrNull { it.subtitle.contains("album", ignoreCase = true) }
                wantsArtist -> candidates.firstOrNull {
                    it.subtitle.contains("artist", ignoreCase = true) || it.subtitle.contains("künstler", ignoreCase = true)
                }
                else -> candidates.firstOrNull {
                    it.subtitle.startsWith("Song", ignoreCase = true) ||
                        it.subtitle.startsWith("Titel", ignoreCase = true) ||
                        it.subtitle.startsWith("Track", ignoreCase = true)
                }
            } ?: candidates.first()

            return preferred.row to preferred.title
        }

        internal fun findPlayButtonNode(nodes: List<UiNodeSnapshot>): UiNodeSnapshot? {
            return nodes.firstOrNull { n ->
                if (!n.clickable) return@firstOrNull false
                val vid = n.viewId.substringAfterLast('/').lowercase()
                val label = n.primaryLabel.trim().lowercase()
                vid.contains("button_play") ||
                    vid == "play_button" ||
                    vid.contains("play_and_pause") ||
                    label == "play" ||
                    label == "abspielen" ||
                    label.startsWith("play ") ||
                    label.startsWith("abspielen")
            }
        }
    }
}

/**
 * Switches Spotify Connect playback output device automatically from either Spotify's Home/mini-player
 * bar or the Full Now Playing screen (or lists all available Spotify Connect devices).
 */
class SwitchSpotifyDeviceTool(
    private val context: Context,
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val spotifyClientProvider: () -> SpotifyClient? = { null },
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() }
) : JarvisTool {

    override val spec = ToolSpec(
        name = "switch_spotify_device",
        description = "Switch Spotify Connect playback to another speaker, TV, Echo, PC, or back to this phone — or list all available Spotify Connect devices. Automatically taps Spotify's device/Connect button from either the Home mini-player bar or the Now Playing screen and selects the requested device.",
        params = listOf(
            ToolParam(
                name = "device_name",
                type = "string",
                description = "Target Spotify Connect device name or type (e.g. 'This phone', 'PC', 'Echo Show', 'FireTV', 'speaker'). Omit or pass 'list' to list available devices.",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val requested = args.optString("device_name", "").trim()
        return switchDeviceInternal(requested, skipLaunchIfAlreadyInSpotify = false)
    }

    internal suspend fun switchDeviceInternal(
        requestedDevice: String,
        skipLaunchIfAlreadyInSpotify: Boolean
    ): ToolExecutionOutput {
        // Fast-path: use Spotify Web API Connect devices when connected; fall back transparently on Free tier / empty list.
        val spotifyClient = spotifyClientProvider()
        if (spotifyClient != null && spotifyClient.isConnected()) {
            val devicesRes = runCatching { spotifyClient.getDevices() }.getOrNull()
            val apiDevices = devicesRes?.value.orEmpty()
            val localHints = SpotifyControlTool.defaultLocalNameHints(context, settingsProvider())
            val expectedTypes = SpotifyControlTool.defaultExpectedDeviceTypes(context)
            val wantsLocal = requestedDevice.isNotBlank() &&
                SpotifyClient.isLocalDeviceQuery(requestedDevice, localHints, platform = "android")
            if (devicesRes?.success == true && (apiDevices.isNotEmpty() || wantsLocal)) {
                val deviceNames = apiDevices.joinToString(", ") { it.name }
                if (requestedDevice.isBlank() || requestedDevice.equals("list", ignoreCase = true)) {
                    return ToolExecutionOutput(
                        true,
                        "Available Spotify Connect devices: $deviceNames.",
                        JSONObject().put("source", "spotify_web_api").put("available_devices", deviceNames)
                    )
                }
                val matched = if (wantsLocal) {
                    SpotifyClient.findLocalDevice(apiDevices, localHints, expectedTypes)
                        ?: runCatching {
                            SpotifyControlTool.ensureLocalDeviceAwake(
                                client = spotifyClient,
                                localNameHints = localHints,
                                expectedTypes = expectedTypes,
                                isSpotifyAppInstalled = { SpotifyControlTool.defaultIsSpotifyAppInstalled(context) },
                                prepareScreenForPilot = prepareScreenForPilot,
                                launchLocalSpotifyApp = { SpotifyControlTool.defaultLaunchLocalSpotifyApp(context) }
                            ).first
                        }.getOrNull()
                } else {
                    SpotifyClient.matchDevice(apiDevices, requestedDevice)
                }
                if (matched != null) {
                    val xfer = spotifyClient.transferPlayback(matched.id, play = true)
                    if (xfer.success) {
                        return ToolExecutionOutput(
                            true,
                            "Switched Spotify playback to '${matched.name}'.",
                            JSONObject()
                                .put("source", "spotify_web_api")
                                .put("device", matched.name)
                                .put("device_id", matched.id)
                                .put("available_devices", deviceNames)
                        )
                    }
                    // On PREMIUM_REQUIRED or API error, fall through to native Accessibility Connect sheet
                }
            }
        }

        val a11y = JarvisAccessibilityService.instance
            ?: return ToolExecutionOutput(
                false,
                "Accessibility Phone Pilot is offline. Enable it in Jarvis Phone Permissions to switch Spotify devices."
            )

        prepareScreenForPilot()

        // 1. Ensure Spotify is open in the foreground
        var snap = a11y.captureScreenSnapshot()
        if (!skipLaunchIfAlreadyInSpotify || snap?.packageName != PKG_SPOTIFY) {
            if (snap?.packageName != PKG_SPOTIFY) {
                val launch = context.packageManager.getLaunchIntentForPackage(PKG_SPOTIFY)
                    ?: return ToolExecutionOutput(false, "Spotify is not installed on this device.")
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                InstalledAppsRepository.startActivityWithBalFallback(context, launch)
                for (i in 0 until 8) {
                    delay(350L)
                    val cur = a11y.captureScreenSnapshot()
                    if (cur != null && cur.packageName == PKG_SPOTIFY) {
                        snap = cur
                        break
                    }
                }
            }
        }
        snap = a11y.captureScreenSnapshot()
        if (snap == null || snap.packageName != PKG_SPOTIFY) {
            return ToolExecutionOutput(false, "Could not bring Spotify to the foreground.")
        }

        // 2. Open the Spotify Connect device sheet if not already visible
        if (!isConnectSheetOpen(snap.nodes)) {
            var opened = tryOpenConnectSheet(a11y, snap)
            if (!opened) {
                // If on a Search / overlay page without the mini-player bar, go back to Home tab first
                val homeTab = snap.nodes.firstOrNull { n ->
                    n.contentDescription.startsWith("Home", ignoreCase = true) ||
                        n.contentDescription.startsWith("Start", ignoreCase = true)
                }
                if (homeTab != null) {
                    a11y.tapElement(homeTab.index, null)
                    delay(750L)
                    snap = a11y.captureScreenSnapshot()
                    if (snap != null && snap.packageName == PKG_SPOTIFY) {
                        opened = tryOpenConnectSheet(a11y, snap)
                    }
                }
            }
            if (!opened) {
                val latest = a11y.captureScreenSnapshot()
                val tree = latest?.let { "\n\nCURRENT SCREEN:\n${ScreenTreeSerializer.formatForLlm(it)}" }.orEmpty()
                return ToolExecutionOutput(
                    false,
                    "Could not open Spotify's Connect device picker automatically. Tap the Connect icon from CURRENT SCREEN.$tree"
                )
            }
        }

        // 3. Give Spotify Connect ~800ms to populate available devices on LAN / other networks
        delay(800L)
        var pickerSnap = a11y.captureScreenSnapshot()
        var devices = pickerSnap?.let { extractConnectDevices(it.nodes) }.orEmpty()
        if (devices.size <= 1) {
            delay(900L)
            pickerSnap = a11y.captureScreenSnapshot()
            devices = pickerSnap?.let { extractConnectDevices(it.nodes) }.orEmpty()
        }

        if (devices.isEmpty()) {
            val tree = pickerSnap?.let { "\n\nCURRENT SCREEN:\n${ScreenTreeSerializer.formatForLlm(it)}" }.orEmpty()
            return ToolExecutionOutput(
                false,
                "Spotify Connect opened, but no selectable devices were detected.$tree"
            )
        }

        val deviceNames = devices.joinToString(", ") { it.name }
        if (requestedDevice.isBlank() || requestedDevice.equals("list", ignoreCase = true)) {
            return ToolExecutionOutput(true, "Available Spotify Connect devices: $deviceNames.")
        }

        val target = matchConnectDevice(devices, requestedDevice)
        if (target == null) {
            val tree = pickerSnap?.let { "\n\nCURRENT SCREEN:\n${ScreenTreeSerializer.formatForLlm(it)}" }.orEmpty()
            return ToolExecutionOutput(
                false,
                "No Spotify Connect device matched '$requestedDevice'. Available devices: $deviceNames.$tree"
            )
        }

        val (tapped, _) = a11y.tapElement(target.rowNode.index, null)
        if (!tapped) {
            return ToolExecutionOutput(false, "Found Spotify device '${target.name}' but could not tap it.")
        }

        delay(700L)
        return ToolExecutionOutput(
            true,
            "Switched Spotify playback to '${target.name}'.",
            JSONObject()
                .put("device", target.name)
                .put("available_devices", deviceNames)
        )
    }

    private suspend fun tryOpenConnectSheet(
        a11y: JarvisAccessibilityService,
        snap: ScreenSnapshot
    ): Boolean {
        val btn = findConnectButtonNode(snap.nodes, snap.screenWidth, snap.screenHeight)
        if (btn != null) {
            a11y.tapElement(btn.index, null)
        } else if (isFullNowPlayingScreen(snap.nodes)) {
            // Bottom-left Connect icon on Spotify Full Now Playing screen
            a11y.tapNormalizedCoordinates(0.11f, 0.90f, false)
        } else {
            // Mini-player Connect icon on Spotify Home / Library bottom bar (left of '+' and Play/Pause)
            a11y.tapNormalizedCoordinates(0.695f, 0.883f, false)
        }

        for (attempt in 0 until 8) {
            delay(260L)
            val cur = a11y.captureScreenSnapshot() ?: continue
            if (cur.packageName == PKG_SPOTIFY && isConnectSheetOpen(cur.nodes)) {
                return true
            }
        }
        return false
    }

    data class SpotifyConnectDevice(
        val name: String,
        val rowNode: UiNodeSnapshot,
        val isActive: Boolean = false
    )

    companion object {
        private const val PKG_SPOTIFY = "com.spotify.music"

        internal fun isConnectSheetOpen(nodes: List<UiNodeSnapshot>): Boolean {
            val hasConnectHeader = nodes.any {
                it.text.equals("Connect", ignoreCase = true) ||
                    it.text.equals("Verbinden", ignoreCase = true) ||
                    it.text.equals("Connect to a device", ignoreCase = true) ||
                    it.text.equals("Mit einem Gerät verbinden", ignoreCase = true)
            }
            val hasSheetMarkers = nodes.any {
                it.viewId.substringAfterLast('/') == "bottom_sheet_grapple" ||
                    it.text.equals("This phone", ignoreCase = true) ||
                    it.text.equals("Dieses Smartphone", ignoreCase = true) ||
                    it.text.contains("other networks", ignoreCase = true) ||
                    it.text.contains("anderen Netzwerken", ignoreCase = true) ||
                    it.text.contains("Start a Jam", ignoreCase = true)
            }
            return hasConnectHeader && hasSheetMarkers
        }

        internal fun isFullNowPlayingScreen(nodes: List<UiNodeSnapshot>): Boolean {
            val hasMiniTabs = nodes.any {
                it.contentDescription.contains("Tab 1 of", ignoreCase = true) ||
                    it.contentDescription.contains("Tab 2 of", ignoreCase = true)
            }
            if (hasMiniTabs) return false
            return nodes.any { n ->
                val d = n.primaryLabel.lowercase()
                d.contains("playing from") || d.contains("wird abgespielt aus") ||
                    d == "shuffle" || d == "repeat" || d == "queue" ||
                    n.viewId.contains("now_playing_bar", ignoreCase = true).not() &&
                    (n.viewId.contains("seekbar", ignoreCase = true) || n.viewId.contains("duration", ignoreCase = true))
            }
        }

        internal fun findConnectButtonNode(
            nodes: List<UiNodeSnapshot>,
            screenW: Int,
            screenH: Int
        ): UiNodeSnapshot? {
            // 1. Direct View ID match (works on Spotify Home mini-player AND Full Now Playing!)
            val byId = nodes.firstOrNull { n ->
                val vid = n.viewId.substringAfterLast('/').lowercase()
                vid == "connect_destination_button" ||
                    vid == "connect_button" ||
                    vid.contains("connect_entry") ||
                    vid.contains("device_picker_button") ||
                    vid.contains("connect_icon")
            }
            if (byId != null) return byId

            // 2. Accessibility contentDescription / text match (EN + DE)
            val byDesc = nodes.firstOrNull { n ->
                val d = n.contentDescription.lowercase()
                val t = n.text.lowercase()
                d.contains("connect to a device") ||
                    d.contains("available devices") ||
                    d.contains("devices available") ||
                    d.contains("mit einem gerät verbinden") ||
                    d.contains("verfügbare geräte") ||
                    d.contains("gerät auswählen") ||
                    (n.clickable && (d.contains("connect") || t == "lossless"))
            }
            if (byDesc != null) return byDesc

            // 3. Full Now Playing bottom-left Connect button next to Lossless / active device name
            if (screenW > 0 && screenH > 0) {
                val bottomLeft = nodes.firstOrNull { n ->
                    n.clickable &&
                        n.centerX < (screenW * 0.42f) &&
                        n.centerY in (screenH * 0.82f).toInt()..(screenH * 0.95f).toInt() &&
                        !n.primaryLabel.contains("home", ignoreCase = true) &&
                        !n.primaryLabel.contains("songdna", ignoreCase = true)
                }
                if (bottomLeft != null && isFullNowPlayingScreen(nodes)) return bottomLeft
            }
            return null
        }

        /**
         * Parses all clickable device rows from Spotify's Connect bottom sheet.
         * Matches the live Spotify Connect UI structure:
         *   #4  [VIEW,CLICK] -> #5 [TXT] "This phone"
         *   #12 [VIEW,CLICK] -> #13 [TXT] "MY-PC"
         *   #15 [VIEW,CLICK] -> #16 [TXT] "Amazon FireTV Cube Gen 2"
         *   #18 [VIEW,CLICK] -> #19 [TXT] "Living Room Echo Show"
         */
        internal fun extractConnectDevices(nodes: List<UiNodeSnapshot>): List<SpotifyConnectDevice> {
            val ignoredLabels = setOf(
                "connect", "verbinden", "close", "schließen",
                "start a jam", "jam starten",
                "find bluetooth devices", "bluetooth-geräte suchen",
                "on other networks", "in anderen netzwerken",
                "select a device", "gerät auswählen",
                "listening on", "wiedergabe auf",
                "auto-invite people nearby to a jam",
                "no devices found on this network"
            )
            val out = ArrayList<SpotifyConnectDevice>()
            val seen = HashSet<String>()

            for (i in nodes.indices) {
                val n = nodes[i]
                if (!n.clickable) continue
                if (n.viewId.substringAfterLast('/') == "bottom_sheet_grapple") continue
                if (n.contentDescription.startsWith("Open context menu", ignoreCase = true)) continue
                if (n.contentDescription.startsWith("Kontextmenü", ignoreCase = true)) continue
                if (n.checked != null) continue // skip switch toggles like Auto-invite Jam

                // Ignore full-screen backdrop scrim or bottom footer bar
                if (n.bottom - n.top > 900) continue

                var label = n.text.trim()
                if (label.isBlank()) {
                    // Find the first text child right after this clickable row within the same vertical band
                    var j = i + 1
                    while (j < nodes.size && j <= i + 4) {
                        val child = nodes[j]
                        if (child.clickable && child.centerX < 950) break
                        val txt = child.text.trim()
                        if (txt.isNotBlank() &&
                            !txt.equals("Lossless", ignoreCase = true) &&
                            child.top >= n.top - 40 && child.bottom <= n.bottom + 40
                        ) {
                            label = txt
                            break
                        }
                        j++
                    }
                }

                val low = label.lowercase()
                if (label.isBlank() || low in ignoredLabels) continue
                if (low.startsWith("auto-invite") || low.startsWith("no devices found") || low.startsWith("playing ")) continue
                if (seen.add(low)) {
                    val active = i + 2 < nodes.size &&
                        nodes.subList(i, minOf(nodes.size, i + 5)).any {
                            it.contentDescription.startsWith("Playing ", ignoreCase = true) ||
                                it.contentDescription.startsWith("Paused", ignoreCase = true)
                        }
                    out.add(SpotifyConnectDevice(name = label, rowNode = n, isActive = active))
                }
            }
            return out
        }

        internal fun matchConnectDevice(
            devices: List<SpotifyConnectDevice>,
            query: String
        ): SpotifyConnectDevice? {
            val q = query.trim().lowercase()
            if (q.isBlank()) return null

            // 1. Exact or direct substring match
            devices.firstOrNull { it.name.equals(q, ignoreCase = true) }?.let { return it }
            devices.firstOrNull { it.name.lowercase().contains(q) || q.contains(it.name.lowercase()) }?.let { return it }

            // 2. Smart semantic aliases (phone/this device, PC, Echo/Alexa, FireTV/TV)
            val thisBrand = android.os.Build.MANUFACTURER.orEmpty().trim().lowercase()
            val thisModel = android.os.Build.MODEL.orEmpty().trim().lowercase()
            val phoneAliases = buildList {
                addAll(listOf("this phone", "this device", "phone", "handy", "smartphone", "mobile", "here", "hier", "dieses gerät"))
                if (thisBrand.isNotBlank()) add(thisBrand)
                if (thisModel.isNotBlank()) add(thisModel)
            }
            if (phoneAliases.any { q.contains(it) }) {
                devices.firstOrNull {
                    val l = it.name.lowercase()
                    l.contains("this phone") || l.contains("dieses smartphone") || l.contains("dieses gerät") ||
                        l.contains("phone") ||
                        (thisBrand.isNotBlank() && l.contains(thisBrand)) ||
                        (thisModel.isNotBlank() && l.contains(thisModel))
                }?.let { return it }
            }

            val pcAliases = listOf("pc", "computer", "desktop", "windows", "rechner", "laptop", "mac")
            if (pcAliases.any { Regex("(^|\\b)${Regex.escape(it)}(\\b|$)").containsMatchIn(q) }) {
                devices.firstOrNull {
                    val l = it.name.lowercase()
                    l.contains("pc") || l.contains("desktop") || l.contains("gaming") || l.contains("windows") || l.contains("laptop") || l.contains("mac")
                }?.let { return it }
            }

            val tvAliases = listOf("tv", "firetv", "fire tv", "cube", "fernseher", "chromecast")
            if (tvAliases.any { q.contains(it) }) {
                devices.firstOrNull {
                    val l = it.name.lowercase()
                    l.contains("tv") || l.contains("fire") || l.contains("cube") || l.contains("chromecast")
                }?.let { return it }
            }

            val echoAliases = listOf("echo", "alexa", "show", "dot", "speaker", "lautsprecher", "sonos")
            if (echoAliases.any { q.contains(it) }) {
                devices.firstOrNull {
                    val l = it.name.lowercase()
                    l.contains("echo") || l.contains("alexa") || l.contains("show") || l.contains("dot") || l.contains("sonos") || l.contains("speaker")
                }?.let { return it }
            }

            // 3. Token overlap fallback
            val qTokens = q.split(Regex("\\s+")).filter { it.length >= 2 }
            return devices.maxByOrNull { dev ->
                val dLow = dev.name.lowercase()
                qTokens.count { dLow.contains(it) }
            }?.takeIf { dev ->
                val dLow = dev.name.lowercase()
                qTokens.any { dLow.contains(it) }
            }
        }
    }
}
