package com.jarvis.assistant.tools

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.device.InstalledAppsRepository
import com.jarvis.assistant.integrations.SpotifyClient
import org.json.JSONArray
import org.json.JSONObject

// =============================================================================
// 1. SPOTIFY PLAYBACK & CONNECT CONTROL (`spotify_control`)
// =============================================================================

class SpotifyControlTool(
    private val context: Context?,
    private val clientProvider: () -> SpotifyClient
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
                val (matched, all) = client.resolveDevice(deviceArg)
                if (matched == null) {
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
                val (targetDevice, _) = if (deviceArg.isNotBlank()) client.resolveDevice(deviceArg) else (null to emptyList())
                val deviceId = targetDevice?.id.orEmpty()
                val res = when {
                    targetUri.startsWith("spotify:track:") || targetUri.startsWith("spotify:episode:") ->
                        client.play(uris = listOf(targetUri), deviceId = deviceId)
                    targetUri.isNotBlank() ->
                        client.play(contextUri = targetUri, deviceId = deviceId)
                    else ->
                        client.play(deviceId = deviceId)
                }
                if (!res.success) {
                    return handlePlaybackFailure(
                        premiumRequired = res.premiumRequired || res.noActiveDevice,
                        apiError = res.error,
                        fallbackUri = targetUri.ifBlank { if (query.isNotBlank()) "spotify:search:${Uri.encode(query)}" else null }
                    )
                }
                val devSuffix = targetDevice?.name?.let { " on $it" }.orEmpty()
                val msg = if (resolvedLabel.isNotBlank()) "Playing $resolvedLabel on Spotify$devSuffix." else "Resumed Spotify playback$devSuffix."
                ToolExecutionOutput(true, msg, JSONObject().put("uri", targetUri).put("label", resolvedLabel).put("device", targetDevice?.name.orEmpty()))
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
            val searchRes = client.search(cleanQuery, types = types, limit = 3)
            val root = searchRes.value ?: return null

            fun pickTrack(): Pair<String, String>? {
                val t = root.optJSONObject("tracks")?.optJSONArray("items")?.optJSONObject(0) ?: return null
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
// 2. SPOTIFY LIBRARY, PLAYLISTS & DISCOVERY (`spotify_library`)
// =============================================================================

class SpotifyLibraryTool(
    private val clientProvider: () -> SpotifyClient
) : JarvisTool {

    override val spec = ToolSpec(
        name = "spotify_library",
        description = "Search Spotify catalog, browse playlists and playlist tracks, create playlists, add tracks to playlists, save/like songs, view liked songs, recently played, or top tracks/artists (works on both Spotify Free and Premium!).",
        params = listOf(
            ToolParam(
                "action",
                "string",
                "Spotify library action.",
                required = true,
                enumValues = listOf(
                    "search", "playlists", "playlist_tracks", "create_playlist",
                    "add_to_playlist", "like_current", "save_track", "liked_songs",
                    "recently_played", "top_tracks", "top_artists"
                )
            ),
            ToolParam("query", "string", "Search query (for search or resolving track/playlist).", required = false),
            ToolParam("type", "string", "Search type(s) comma-separated: track, artist, album, playlist.", required = false),
            ToolParam("playlist_id", "string", "Optional Playlist ID for playlist_tracks or add_to_playlist (omit to look up by 'name').", required = false),
            ToolParam("name", "string", "Playlist name for create_playlist, or natural title lookup for playlist_tracks / add_to_playlist.", required = false),
            ToolParam("description", "string", "Optional playlist description.", required = false),
            ToolParam("track_id", "string", "Spotify track ID for save_track.", required = false),
            ToolParam("track_uri", "string", "Spotify track URI for add_to_playlist.", required = false),
            ToolParam("time_range", "string", "Time range for top_tracks/top_artists: short_term, medium_term, long_term.", required = false, enumValues = listOf("short_term", "medium_term", "long_term")),
            ToolParam("limit", "integer", "Max items to return (default 12).", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = clientProvider()
        val action = args.optString("action", "").trim().lowercase()
        val limit = args.optInt("limit", 12).coerceIn(1, 50)

        return when (action) {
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
                val res = client.createPlaylist(
                    name = name,
                    description = args.optString("description", "")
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
                var uri = args.optString("track_uri", "").trim()
                if (uri.isBlank()) {
                    val q = args.optString("query", "").trim()
                    if (q.isNotBlank()) {
                        val sRes = client.search(q, types = "track", limit = 1)
                        uri = sRes.value?.optJSONObject("tracks")?.optJSONArray("items")?.optJSONObject(0)?.optString("uri").orEmpty()
                    }
                }
                if (uri.isBlank()) return ToolExecutionOutput(false, "Provide 'track_uri' or a track 'query' to add to the playlist.")
                val res = client.addTracksToPlaylist(pid, listOf(uri))
                if (!res.success) return ToolExecutionOutput(false, res.error)
                val targetLabel = resolvedName.ifBlank { pid }
                ToolExecutionOutput(true, "Added track to playlist '$targetLabel'.", res.value)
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

    companion object {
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
    }
}
