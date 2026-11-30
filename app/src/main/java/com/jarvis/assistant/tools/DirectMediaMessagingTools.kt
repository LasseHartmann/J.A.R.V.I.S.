package com.jarvis.assistant.tools

import android.Manifest
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.services.JarvisAccessibilityService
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

        val opened = runCatching {
            context.startActivity(intent)
            true
        }.getOrElse {
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
        }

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
    private val prepareScreenForPilot: suspend () -> Unit = {}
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
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val query = args.optString("query", "").trim()
        if (query.isBlank()) return ToolExecutionOutput(false, "Media search query is empty.")
        val appChoice = args.optString("app", "auto").trim().lowercase()

        prepareScreenForPilot()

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

        // Direct Android Media Play-From-Search intent (supported natively by Spotify, YT Music & YouTube)
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val wasPlayingBefore = audioManager?.isMusicActive == true

        val mediaIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            putExtra(SearchManager.QUERY, query)
            putExtra(MediaStore.EXTRA_MEDIA_TITLE, query)
            if (targetPkg != null && hasPkg(targetPkg)) {
                setPackage(targetPkg)
            }
        }

        val ok = runCatching {
            context.startActivity(mediaIntent)
            true
        }.getOrElse {
            // Fallback for YouTube video search or Spotify search URI
            runCatching {
                val fallbackUri = when (targetPkg) {
                    PKG_SPOTIFY -> Uri.parse("spotify:search:${Uri.encode(query)}")
                    else -> Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
                }
                val fallback = Intent(Intent.ACTION_VIEW, fallbackUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (targetPkg != null && hasPkg(targetPkg)) setPackage(targetPkg)
                }
                context.startActivity(fallback)
                true
            }.getOrDefault(false)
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

        // Spotify & YouTube often land on search results without auto-playing; use Accessibility pilot to tap the top result!
        val a11y = JarvisAccessibilityService.instance
        if (a11y != null && (targetPkg == PKG_SPOTIFY || targetPkg == PKG_YOUTUBE || targetPkg == PKG_YT_MUSIC)) {
            var snap: ScreenSnapshot? = null
            // Wait up to ~2.5s for search results to populate (or playback to auto-start)
            repeat(9) { attempt ->
                delay(if (attempt == 0) 750L else 250L)
                if (!wasPlayingBefore && audioManager?.isMusicActive == true) {
                    return ToolExecutionOutput(true, "Started playing '$query' in $appLabel.")
                }
                val current = a11y.captureScreenSnapshot()
                if (current != null && (targetPkg == null || current.packageName == targetPkg)) {
                    snap = current
                    if (targetPkg == PKG_SPOTIFY && findBestSpotifyResultRow(current.nodes, query) != null) {
                        return@repeat
                    }
                }
            }

            if (targetPkg == PKG_SPOTIFY && snap != null) {
                val bestRow = findBestSpotifyResultRow(snap!!.nodes, query)
                if (bestRow != null) {
                    val (rowNode, titleLabel) = bestRow
                    val (tapped, _) = a11y.tapElement(rowNode.index, null)
                    if (tapped) {
                        delay(850L)
                        // If tapping opened a playlist/artist/album page, auto-tap its Play button!
                        val postSnap = a11y.captureScreenSnapshot()
                        if (audioManager?.isMusicActive != true && postSnap != null && postSnap.packageName == PKG_SPOTIFY) {
                            val playBtn = findPlayButtonNode(postSnap.nodes)
                            if (playBtn != null) {
                                a11y.tapElement(playBtn.index, null)
                                delay(650L)
                            }
                        }
                        if (audioManager?.isMusicActive == true) {
                            val playedName = titleLabel.ifBlank { query }
                            return ToolExecutionOutput(true, "Playing '$playedName' in Spotify.")
                        }
                        val latest = a11y.captureScreenSnapshot()
                        val screenStr = latest?.let { "\n\nCURRENT SCREEN:\n${ScreenTreeSerializer.formatForLlm(it)}" }.orEmpty()
                        return ToolExecutionOutput(
                            true,
                            "Opened '${titleLabel.ifBlank { query }}' in Spotify, but playback wasn't confirmed yet — tap Play or the desired track from CURRENT SCREEN.$screenStr"
                        )
                    }
                }
            }

            // Playback did not auto-start (e.g. YouTube video list or Spotify slow load): return CURRENT SCREEN so Gemini can tap it!
            val latest = a11y.captureScreenSnapshot()
            val screenStr = latest?.let { "\n\nCURRENT SCREEN:\n${ScreenTreeSerializer.formatForLlm(it)}" }.orEmpty()
            return ToolExecutionOutput(
                true,
                "Opened search for '$query' in $appLabel. Playback has not started yet — tap the best matching result from CURRENT SCREEN.$screenStr"
            )
        }

        return ToolExecutionOutput(true, "Opened '$query' in $appLabel.")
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
