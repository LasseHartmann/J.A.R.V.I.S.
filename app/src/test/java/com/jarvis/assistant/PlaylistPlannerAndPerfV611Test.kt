package com.jarvis.assistant

import com.jarvis.assistant.agent.ChatMessage
import com.jarvis.assistant.agent.JarvisOrchestrator
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.MessageRole
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.ToolContextRouter
import com.jarvis.assistant.agent.ToolDomain
import com.jarvis.assistant.agent.ToolExecutionTrace
import com.jarvis.assistant.integrations.SpotifyClient
import com.jarvis.assistant.tools.ResolvedPlaylistTrack
import com.jarvis.assistant.tools.SpotifyLibraryTool
import com.jarvis.assistant.tools.ToolExecutionOutput
import com.jarvis.assistant.tools.ToolSpec
import com.jarvis.assistant.voice.GeminiLiveClient
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PlaylistPlannerAndPerfV611Test {

    @Test
    fun playlistPlanParsingTrackScoringAndDeduplicationWorkCleanly() {
        // 1. Fenced JSON parsing with duplicate removal
        val raw = """
            Sure, here is your playlist:
            ```json
            {
              "title": "Midnight Autobahn",
              "description": "Retro-futuristic synthwave for late night drives.",
              "vibe_summary": "Starts atmospheric, peaks mid-drive, glides home.",
              "energy_arc": "wave",
              "tracks": [
                {"title": "Nightcall", "artist": "Kavinsky", "reason": "Iconic neon opener"},
                {"title": "Sunset", "artist": "The Midnight", "reason": "Warm sax lift"},
                {"title": "Nightcall (2010 Remaster)", "artist": "Kavinsky", "reason": "Duplicate remaster"},
                "Gunship - Tech Noir"
              ]
            }
            ```
        """.trimIndent()
        val plan = SpotifyLibraryTool.parsePlaylistPlanJson(raw)
        assertNotNull(plan)
        assertEquals("Midnight Autobahn", plan!!.title)
        assertEquals("wave", plan.energyArc)
        assertEquals(3, plan.tracks.size)
        assertEquals("Nightcall", plan.tracks[0].title)
        assertEquals("Kavinsky", plan.tracks[0].artist)
        assertEquals("Tech Noir", plan.tracks[2].title)
        assertEquals("Gunship", plan.tracks[2].artist)

        // 2. Track scoring rejects karaoke/tribute knockoffs in favor of original studio track
        val karaokeItem = JSONObject(
            """{"uri":"spotify:track:karaoke1","name":"Nightcall (Karaoke Version)","popularity":45,"artists":[{"name":"Karaoke Hits"}]}"""
        )
        val originalItem = JSONObject(
            """{"uri":"spotify:track:orig1","name":"Nightcall","popularity":81,"artists":[{"name":"Kavinsky"}]}"""
        )
        val picked = SpotifyLibraryTool.selectBestPlannedTrackCandidate(
            JSONArray().put(karaokeItem).put(originalItem),
            expectedTitle = "Nightcall",
            expectedArtist = "Kavinsky"
        )
        assertNotNull(picked)
        assertEquals("spotify:track:orig1", picked!!.optString("uri"))
        assertTrue(
            SpotifyLibraryTool.scoreTrackCandidate(originalItem, "Nightcall", "Kavinsky") >
                SpotifyLibraryTool.scoreTrackCandidate(karaokeItem, "Nightcall", "Kavinsky") + 50
        )

        // 3. Deduplication removes both duplicate URI and alternate edition of same (title, artist)
        val deduped = SpotifyLibraryTool.deduplicateResolvedTracks(
            listOf(
                ResolvedPlaylistTrack("spotify:track:1", "Nightcall", "Kavinsky"),
                ResolvedPlaylistTrack("spotify:track:1", "Nightcall", "Kavinsky"),
                ResolvedPlaylistTrack("spotify:track:2", "Nightcall (Remastered)", "Kavinsky"),
                ResolvedPlaylistTrack("spotify:track:3", "Sunset", "The Midnight")
            )
        )
        assertEquals(2, deduped.size)
        assertEquals(listOf("spotify:track:1", "spotify:track:3"), deduped.map { it.uri })

        // 4. Multi-format batch tracks input parsing
        val batch = SpotifyLibraryTool.parseTracksInput(
            tracksJson = """[{"title":"Sunset","artist":"The Midnight"},"Daft Punk - Voyager"]""",
            trackUris = "spotify:track:abc123"
        )
        assertEquals(3, batch.size)
        assertEquals("Sunset", batch[0].title)
        assertEquals("Voyager", batch[1].title)
        assertEquals("Daft Punk", batch[1].artist)
        assertEquals("spotify:track:abc123", batch[2].uri)
    }

    @Test
    fun endToEndPlanCreateBatchAddRemoveAndAutoPlayWork() = runTest {
        val calls = mutableListOf<Triple<String, String, String>>()
        var forceLegacyDelete = false
        val mockHttp = buildMockHttpClient { req ->
            val path = req.url.encodedPath + (req.url.encodedQuery?.let { "?$it" } ?: "")
            val bodyStr = req.body?.let { b -> Buffer().apply { b.writeTo(this) }.readUtf8() }.orEmpty()
            calls.add(Triple(req.method, path, bodyStr))
            when {
                req.method == "GET" && req.url.encodedPath == "/v1/me/top/tracks" ->
                    200 to """{"items":[{"name":"Blinding Lights","artists":[{"name":"The Weeknd"}]}]}"""
                req.method == "GET" && req.url.encodedPath == "/v1/me/top/artists" ->
                    200 to """{"items":[{"name":"Kavinsky"},{"name":"Daft Punk"}]}"""
                req.method == "GET" && req.url.encodedPath == "/v1/me/player/recently-played" ->
                    200 to """{"items":[{"track":{"name":"Veridis Quo","artists":[{"name":"Daft Punk"}]}}]}"""
                req.method == "GET" && req.url.encodedPath == "/v1/search" -> {
                    val q = (req.url.queryParameter("q") ?: "").lowercase()
                    when {
                        q.contains("nightcall") ->
                            200 to """{"tracks":{"items":[{"uri":"spotify:track:karaoke","name":"Nightcall (Karaoke)","popularity":30,"artists":[{"name":"Party Karaoke"}]},{"uri":"spotify:track:night1","name":"Nightcall","popularity":84,"artists":[{"name":"Kavinsky"}]}]}}"""
                        q.contains("sunset") ->
                            200 to """{"tracks":{"items":[{"uri":"spotify:track:sun1","name":"Sunset","popularity":77,"artists":[{"name":"The Midnight"}]}]}}"""
                        q.contains("voyager") ->
                            200 to """{"tracks":{"items":[{"uri":"spotify:track:voy1","name":"Voyager","popularity":74,"artists":[{"name":"Daft Punk"}]}]}}"""
                        else ->
                            200 to """{"tracks":{"items":[]}}"""
                    }
                }
                req.method == "POST" && req.url.encodedPath == "/v1/me/playlists" ->
                    201 to """{"id":"pl_neon_1","uri":"spotify:playlist:pl_neon_1","name":"Neon Drive","external_urls":{"spotify":"https://open.spotify.com/playlist/pl_neon_1"}}"""
                req.method == "POST" && req.url.encodedPath == "/v1/playlists/pl_neon_1/items" ->
                    201 to """{"snapshot_id":"snap_1"}"""
                req.method == "GET" && req.url.encodedPath == "/v1/me/playlists" ->
                    200 to """{"items":[{"id":"pl_neon_1","name":"Neon Drive","items":{"total":2}}]}"""
                req.method == "GET" && req.url.encodedPath == "/v1/playlists/pl_neon_1/items" ->
                    200 to """{"items":[{"item":{"uri":"spotify:track:night1","name":"Nightcall","artists":[{"name":"Kavinsky"}]}},{"item":{"uri":"spotify:track:sun1","name":"Sunset","artists":[{"name":"The Midnight"}]}}]}"""
                req.method == "DELETE" && req.url.encodedPath == "/v1/playlists/pl_neon_1/items" ->
                    if (forceLegacyDelete) 404 to """{"error":{"message":"Not found"}}"""
                    else 200 to """{"snapshot_id":"snap_2"}"""
                req.method == "DELETE" && req.url.encodedPath == "/v1/playlists/pl_neon_1/tracks" ->
                    200 to """{"snapshot_id":"snap_legacy"}"""
                else -> 404 to """{"error":{"message":"unexpected $path"}}"""
            }
        }

        val settings = JarvisSettings(spotifyClientId = "sp_cid", spotifyRefreshToken = "sp_rtok", geminiApiKey = "k")
        val spClient = SpotifyClient(settingsProvider = { settings }, httpClient = mockHttp).apply {
            primeAccessToken("sp_tok", 3600, "sp_rtok")
        }

        var capturedPlannerPrompt = ""
        var playedUri = ""
        var playedDevice = ""
        val tool = SpotifyLibraryTool(
            clientProvider = { spClient },
            settingsProvider = { settings },
            plannerOverride = { prompt, _ ->
                capturedPlannerPrompt = prompt
                """
                {
                  "title": "Neon Drive",
                  "description": "Late night synthwave & French house.",
                  "vibe_summary": "Steady cruise with soaring retro synths.",
                  "energy_arc": "steady",
                  "tracks": [
                    {"title": "Nightcall", "artist": "Kavinsky", "reason": "Signature neon opener"},
                    {"title": "Sunset", "artist": "The Midnight", "reason": "Warm nostalgic chorus"},
                    {"title": "Nonexistent Track XYZ", "artist": "Nobody", "reason": "Test graceful skip"}
                  ]
                }
                """.trimIndent()
            },
            playPlaylistOverride = { uri, dev ->
                playedUri = uri
                playedDevice = dev
                ToolExecutionOutput(true, "Playing playlist on Living Room.")
            }
        )

        // 1. plan_playlist pulls live taste profile in parallel and emits READY_TO_CREATE_TRACKS_JSON
        val planOut = tool.execute(
            JSONObject()
                .put("action", "plan_playlist")
                .put("prompt", "80s synthwave night driving")
                .put("track_count", 5)
        )
        assertTrue(planOut.message, planOut.success)
        assertTrue(capturedPlannerPrompt.contains("Kavinsky"))
        assertTrue(capturedPlannerPrompt.contains("Blinding Lights"))
        assertTrue(planOut.message.contains("READY_TO_CREATE_TRACKS_JSON"))
        assertEquals(true, planOut.data?.optBoolean("taste_profile_used"))

        // 2. create_curated_playlist resolves tracks in parallel (avoiding karaoke), creates playlist, adds batch, and auto-plays!
        calls.clear()
        val createOut = tool.execute(
            JSONObject()
                .put("action", "create_curated_playlist")
                .put("prompt", "80s synthwave night driving")
                .put("auto_play", true)
                .put("device", "Living Room")
        )
        assertTrue(createOut.message, createOut.success)
        assertEquals("pl_neon_1", createOut.data?.optString("playlist_id"))
        assertEquals(2, createOut.data?.optInt("track_count"))
        assertEquals(1, createOut.data?.optInt("missed_count"))
        assertEquals(true, createOut.data?.optBoolean("auto_played"))
        assertEquals("spotify:playlist:pl_neon_1", playedUri)
        assertEquals("Living Room", playedDevice)
        val addCall = calls.firstOrNull { it.first == "POST" && it.second == "/v1/playlists/pl_neon_1/items" }
        assertNotNull(addCall)
        assertTrue(addCall!!.third.contains("spotify:track:night1"))
        assertTrue(addCall.third.contains("spotify:track:sun1"))
        assertFalse(addCall.third.contains("karaoke"))

        // 3. Batch add_to_playlist via tracks_json
        calls.clear()
        val batchAdd = tool.execute(
            JSONObject()
                .put("action", "add_to_playlist")
                .put("name", "Neon Drive")
                .put("tracks_json", """[{"title":"Voyager","artist":"Daft Punk"}]""")
        )
        assertTrue(batchAdd.message, batchAdd.success)
        assertEquals(1, batchAdd.data?.optInt("added_count"))

        // 4. remove_from_playlist matches playlist track directly and falls back cleanly on 404
        calls.clear()
        forceLegacyDelete = true
        val rmOut = tool.execute(
            JSONObject()
                .put("action", "remove_from_playlist")
                .put("name", "Neon Drive")
                .put("query", "Nightcall by Kavinsky")
        )
        assertTrue(rmOut.message, rmOut.success)
        assertEquals(1, rmOut.data?.optInt("removed_count"))
        assertTrue(calls.any { it.first == "DELETE" && it.second == "/v1/playlists/pl_neon_1/items" })
        assertTrue(calls.any { it.first == "DELETE" && it.second == "/v1/playlists/pl_neon_1/tracks" })
    }

    @Test
    fun performanceRegressionChecksRoutingStep2GatingLiveBudgetAndVersion611() {
        val fullCatalog = (ToolContextRouter.CORE_TOOL_NAMES + ToolContextRouter.DOMAIN_TOOLS.values.flatten())
            .distinct()
            .map { ToolSpec(it, "Tool $it") }

        // 1. "night driving playlist" must route ONLY to SPOTIFY (no false Google Workspace from "driving"!)
        val drivePlaylistRoute = ToolContextRouter.selectToolsForTurn(
            userInput = "Create a 15-track 80s night driving playlist and play it",
            allSpecs = fullCatalog,
            recentHistory = listOf(
                ChatMessage(role = MessageRole.USER, content = "Draw a red hat on the screen"),
                ChatMessage(role = MessageRole.ASSISTANT, content = "Drawn on screen, Sir.")
            )
        )
        assertTrue(ToolDomain.SPOTIFY in drivePlaylistRoute.activeDomains)
        assertFalse("Bare 'driving' must NOT trigger GOOGLE_WORKSPACE", ToolDomain.GOOGLE_WORKSPACE in drivePlaylistRoute.activeDomains)
        assertFalse("Fresh explicit Spotify turn must NOT leak DRAWING from history", ToolDomain.DRAWING in drivePlaylistRoute.activeDomains)
        assertFalse("Spotify playlist must NOT drag in 22 SCREEN_PILOT tools", ToolDomain.SCREEN_PILOT in drivePlaylistRoute.activeDomains)
        assertTrue("Playlist turn should stay <= 20 tools, got ${drivePlaylistRoute.selectedTools.size}", drivePlaylistRoute.selectedTools.size <= 20)

        // 2. Pure anaphoric follow-up ("Now create it") after a plan turn DOES inherit SPOTIFY
        val createItFollowUp = ToolContextRouter.selectToolsForTurn(
            userInput = "Now create it",
            allSpecs = fullCatalog,
            recentHistory = listOf(
                ChatMessage(role = MessageRole.USER, content = "Plan a 10-track synthwave playlist"),
                ChatMessage(role = MessageRole.ASSISTANT, content = "Planned Midnight Autobahn, Sir.")
            )
        )
        assertTrue(ToolDomain.SPOTIFY in createItFollowUp.activeDomains)

        // 3. Snap & File screen request stays lean (excludes 22 UI-clicking SCREEN_PILOT tools)
        val snapRoute = ToolContextRouter.selectToolsForTurn(
            userInput = "Snap and file what is on my screen into a note called Snap Test",
            allSpecs = fullCatalog
        )
        assertTrue(snapRoute.selectedTools.any { it.name == "snap_and_file" })
        assertFalse("Pure snap_and_file must NOT drag 22 SCREEN_PILOT tools", ToolDomain.SCREEN_PILOT in snapRoute.activeDomains)
        assertTrue("Snap & File turn should stay <= 30 tools, got ${snapRoute.selectedTools.size}", snapRoute.selectedTools.size <= 30)

        // 4. Step-2+ SCREEN_PILOT gating stays OFF for non-UI tools and ON for UI tools
        assertFalse(
            JarvisOrchestrator.shouldExpandScreenPilotForFollowUpStep(
                listOf(ToolExecutionTrace("spotify_library", "{}", true, "Created Spotify playlist 'Neon Drive'", RiskLevel.SAFE, 450))
            )
        )
        assertFalse(
            JarvisOrchestrator.shouldExpandScreenPilotForFollowUpStep(
                listOf(ToolExecutionTrace("play_music", "{}", true, "Playing White Wedding on Spotify.", RiskLevel.SAFE, 900))
            )
        )
        assertFalse(
            JarvisOrchestrator.shouldExpandScreenPilotForFollowUpStep(
                listOf(ToolExecutionTrace("snap_and_file", "{}", true, "Saved 'Snap Test' to Notes.", RiskLevel.SAFE, 1800))
            )
        )
        assertTrue(
            JarvisOrchestrator.shouldExpandScreenPilotForFollowUpStep(
                listOf(ToolExecutionTrace("open_app", "{}", true, "Opened Gallery. CURRENT SCREEN: ...", RiskLevel.SAFE, 300))
            )
        )

        // 5. +0 new Live tools & concise SpotifyLibraryTool spec
        assertEquals(54, GeminiLiveClient.MAX_LIVE_TOOLS)
        val libSpec = SpotifyLibraryTool({ SpotifyClient(settingsProvider = { JarvisSettings() }) }).spec
        assertTrue("spotify_library description should stay <= 180 chars, got ${libSpec.description.length}", libSpec.description.length <= 180)

        // 6. Persona mentions plan_playlist & create_curated_playlist in both Live and REST
        val restPrompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(spotifyClientId = "c", spotifyRefreshToken = "r"),
            telemetryContext = "Battery 90%",
            memories = emptyList(),
            spotifyConnected = true
        )
        assertTrue(restPrompt.contains("plan_playlist"))
        assertTrue(restPrompt.contains("create_curated_playlist"))
        val livePrompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(spotifyClientId = "c", spotifyRefreshToken = "r"),
            telemetryContext = "Battery 90%",
            memories = emptyList(),
            forLiveAudio = true,
            compactForLive = true,
            spotifyConnected = true
        )
        assertTrue(livePrompt.contains("plan_playlist"))
        assertTrue(livePrompt.contains("create_curated_playlist"))

        // 7. Version 6.11.0 / build 57
        val gradleSrc = File("build.gradle.kts").readText()
        assertTrue(gradleSrc.contains("\"6.11.0\""))
        assertTrue(gradleSrc.contains("?: 57"))
    }

    private fun buildMockHttpClient(handler: (okhttp3.Request) -> Pair<Int, String>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val (code, body) = handler(req)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "ERR")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()
}
