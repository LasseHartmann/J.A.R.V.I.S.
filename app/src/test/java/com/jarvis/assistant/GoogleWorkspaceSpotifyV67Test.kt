package com.jarvis.assistant

import com.jarvis.assistant.agent.JarvisLanguageMode
import com.jarvis.assistant.agent.JarvisMemory
import com.jarvis.assistant.agent.JarvisNote
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisProtocol
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.MeshCrypto
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.SafetyGuard
import com.jarvis.assistant.agent.SafetyMode
import com.jarvis.assistant.agent.ToolCall
import com.jarvis.assistant.agent.ToolContextRouter
import com.jarvis.assistant.agent.ToolDomain
import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.integrations.DriveFileEntry
import com.jarvis.assistant.integrations.GoogleDriveNotesSync
import com.jarvis.assistant.integrations.GoogleWorkspaceClient
import com.jarvis.assistant.integrations.OAuthLoopbackManager
import com.jarvis.assistant.integrations.SpotifyClient
import com.jarvis.assistant.integrations.SpotifyDevice
import com.jarvis.assistant.tools.GoogleKeepTool
import com.jarvis.assistant.tools.KeepExportOutcome
import com.jarvis.assistant.tools.ToolSpec
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GoogleWorkspaceSpotifyV67Test {

    // -------------------------------------------------------------------------
    // 1. PKCE Helpers, Google Auth URL (Personal vs Enterprise) & Spotify URL
    // -------------------------------------------------------------------------

    @Test
    fun pkceHelpersAndGoogleSpotifyAuthUrlsStrictlyFollowSpec() {
        val v1 = OAuthLoopbackManager.generateCodeVerifier()
        val v2 = OAuthLoopbackManager.generateCodeVerifier()
        assertNotEquals(v1, v2)
        assertTrue("PKCE verifier length must be 43..128, got ${v1.length}", v1.length in 43..128)
        assertTrue(v1.all { it.isLetterOrDigit() || it == '-' || it == '_' })

        // RFC 7636 Appendix B standard S256 test vector
        val rfcVerifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val rfcExpectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(rfcExpectedChallenge, OAuthLoopbackManager.computeS256Challenge(rfcVerifier))

        val state = OAuthLoopbackManager.generateState()
        assertTrue(state.length >= 24)
        val challenge = OAuthLoopbackManager.computeS256Challenge(v1)

        // Google Personal Free URL: MUST NOT include Enterprise Keep scope
        val googleRedirect = OAuthLoopbackManager.buildGoogleRedirectUri(51234)
        assertEquals("http://127.0.0.1:51234/oauth/google/callback", googleRedirect)
        val personalGoogleUrl = OAuthLoopbackManager.buildGoogleAuthUrl(
            clientId = "demo-google-client.apps.googleusercontent.com",
            redirectUri = googleRedirect,
            codeChallenge = challenge,
            state = state,
            includeEnterpriseKeep = false
        )
        assertTrue(personalGoogleUrl.startsWith(OAuthLoopbackManager.GOOGLE_AUTH_ENDPOINT))
        val personalParams = OAuthLoopbackManager.parseQueryParams(personalGoogleUrl.substringAfter('?'))
        assertEquals("offline", personalParams["access_type"])
        assertEquals("consent", personalParams["prompt"])
        assertEquals("S256", personalParams["code_challenge_method"])
        assertEquals(challenge, personalParams["code_challenge"])
        assertEquals(state, personalParams["state"])
        assertEquals(googleRedirect, personalParams["redirect_uri"])
        val personalScopes = personalParams["scope"].orEmpty().split(' ')
        assertTrue("openid" in personalScopes)
        assertTrue("email" in personalScopes)
        assertTrue("https://www.googleapis.com/auth/gmail.modify" in personalScopes)
        assertTrue("https://www.googleapis.com/auth/drive" in personalScopes)
        assertTrue("https://www.googleapis.com/auth/tasks" in personalScopes)
        assertFalse(
            "Personal Google OAuth MUST NOT request Enterprise Keep scope",
            OAuthLoopbackManager.GOOGLE_ENTERPRISE_KEEP_SCOPE in personalScopes
        )

        // Google Enterprise URL: DOES include Keep scope
        val enterpriseGoogleUrl = OAuthLoopbackManager.buildGoogleAuthUrl(
            clientId = "demo-google-client.apps.googleusercontent.com",
            redirectUri = googleRedirect,
            codeChallenge = challenge,
            state = state,
            includeEnterpriseKeep = true
        )
        val enterpriseScopes = OAuthLoopbackManager.parseQueryParams(enterpriseGoogleUrl.substringAfter('?'))["scope"]
            .orEmpty().split(' ')
        assertTrue(OAuthLoopbackManager.GOOGLE_ENTERPRISE_KEEP_SCOPE in enterpriseScopes)

        // Spotify PKCE Auth URL: strictly 127.0.0.1:48765 and ZERO localhost!
        val spotifyUrl = OAuthLoopbackManager.buildSpotifyAuthUrl(
            clientId = "demo_spotify_client_id_32chars",
            codeChallenge = challenge,
            state = state
        )
        assertTrue(spotifyUrl.startsWith(OAuthLoopbackManager.SPOTIFY_AUTH_ENDPOINT))
        val spotifyParams = OAuthLoopbackManager.parseQueryParams(spotifyUrl.substringAfter('?'))
        val spotifyRedirect = spotifyParams["redirect_uri"].orEmpty()
        assertEquals("http://127.0.0.1:48765/oauth/spotify/callback", spotifyRedirect)
        assertFalse("Spotify redirect URI must NEVER contain localhost", spotifyRedirect.contains("localhost", ignoreCase = true))
        assertEquals("S256", spotifyParams["code_challenge_method"])
        assertEquals(challenge, spotifyParams["code_challenge"])
        assertEquals(state, spotifyParams["state"])
        val spotifyScopes = spotifyParams["scope"].orEmpty().split(' ')
        assertTrue("user-read-playback-state" in spotifyScopes)
        assertTrue("user-modify-playback-state" in spotifyScopes)
        assertTrue("playlist-modify-private" in spotifyScopes)
        assertTrue("user-library-modify" in spotifyScopes)
        assertTrue("user-top-read" in spotifyScopes)

        // Callback HTML auto-redirects back into J.A.R.V.I.S.
        val html = OAuthLoopbackManager.buildStarkCallbackHtml("Spotify", success = true, detail = "Connected")
        assertTrue(html.contains("jarvis://oauth/done"))
        assertTrue(html.contains("Spotify Linked"))
    }

    // -------------------------------------------------------------------------
    // 2. GoogleDriveNotesSync Frontmatter Round-Trip & LWW Bidirectional Merge
    // -------------------------------------------------------------------------

    @Test
    fun googleDriveNotesSyncFrontmatterRoundTripAndLwwPlanWorkAccurately() {
        val note = JarvisNote(
            noteId = "note_drive_01",
            title = "Quarterly Review: Q4 #Goals",
            notebook = "Work",
            tags = listOf("planning", "q4-roadmap"),
            contentMd = "## Highlights\n- [x] Ship v6.7.0\n- [ ] Sync with Google Drive\n\nNotes body line.",
            pinned = true,
            createdAtMs = 1_700_000_000_000L,
            updatedAtMs = 1_700_000_123_456L
        )
        val md = GoogleDriveNotesSync.serializeNoteToMarkdown(note)
        assertTrue(md.startsWith("---\n"))
        assertTrue(md.contains("note_id: note_drive_01"))
        assertTrue(md.contains("pinned: true"))
        assertTrue(md.contains("updated_at_ms: 1700000123456"))

        val parsed = GoogleDriveNotesSync.parseMarkdownToNote(md)
        assertEquals(note.noteId, parsed.noteId)
        assertEquals(note.title, parsed.title)
        assertEquals(note.notebook, parsed.notebook)
        assertEquals(note.tags, parsed.tags)
        assertEquals(note.pinned, parsed.pinned)
        assertEquals(note.updatedAtMs, parsed.updatedAtMs)
        assertEquals(note.contentMd, parsed.contentMd)

        // Importing a plain native Google Doc with no YAML frontmatter
        val importedDoc = GoogleDriveNotesSync.parseMarkdownToNote(
            markdown = "# Research Summary\nKey finding from Drive Doc.",
            fallbackNoteId = "drv_gdoc99",
            fallbackTitle = "Fallback Title",
            fallbackUpdatedAtMs = 9_999L
        )
        assertEquals("drv_gdoc99", importedDoc.noteId)
        assertEquals("Research Summary", importedDoc.title)
        assertEquals("Inbox", importedDoc.notebook)
        assertEquals(9_999L, importedDoc.updatedAtMs)
        assertTrue(importedDoc.contentMd.contains("Key finding from Drive Doc."))

        // LWW bidirectional planner tests
        val localNewer = JarvisNote("n_push", "Local Newer", contentMd = "v2", updatedAtMs = 50_000L)
        val localOlder = JarvisNote("n_pull", "Local Older", contentMd = "v1", updatedAtMs = 10_000L)
        val localOnly = JarvisNote("n_new", "Brand New Local", contentMd = "fresh", updatedAtMs = 30_000L)
        val localSynced = JarvisNote("n_same", "Already Synced", contentMd = "same", updatedAtMs = 100_000L)
        val localDeleted = JarvisNote("n_del", "Deleted Note", deleted = true, updatedAtMs = 80_000L)

        val remoteOlderForPush = DriveFileEntry(
            id = "f_push",
            name = "Local Newer.md",
            mimeType = "text/markdown",
            modifiedTimeMs = 20_000L,
            appProperties = mapOf(
                GoogleDriveNotesSync.PROP_NOTE_ID to "n_push",
                GoogleDriveNotesSync.PROP_UPDATED_AT_MS to "20000"
            )
        )
        val remoteNewerForPull = DriveFileEntry(
            id = "f_pull",
            name = "Local Older.md",
            mimeType = "text/markdown",
            modifiedTimeMs = 90_000L,
            appProperties = mapOf(
                GoogleDriveNotesSync.PROP_NOTE_ID to "n_pull",
                GoogleDriveNotesSync.PROP_UPDATED_AT_MS to "10000"
            )
        )
        val remoteOwnUploadEcho = DriveFileEntry(
            id = "f_same",
            name = "Already Synced.md",
            mimeType = "text/markdown",
            modifiedTimeMs = 102_500L, // Drive server clock +2.5s after our push
            appProperties = mapOf(
                GoogleDriveNotesSync.PROP_NOTE_ID to "n_same",
                GoogleDriveNotesSync.PROP_UPDATED_AT_MS to "100000"
            )
        )
        val remoteStaleDeleted = DriveFileEntry(
            id = "f_del",
            name = "Deleted Note.md",
            mimeType = "text/markdown",
            modifiedTimeMs = 40_000L,
            appProperties = mapOf(
                GoogleDriveNotesSync.PROP_NOTE_ID to "n_del",
                GoogleDriveNotesSync.PROP_UPDATED_AT_MS to "40000"
            )
        )
        val remoteNativeGoogleDoc = DriveFileEntry(
            id = "gdoc_123",
            name = "Meeting Minutes",
            mimeType = GoogleWorkspaceClient.MIME_GOOGLE_DOC,
            modifiedTimeMs = 70_000L
        )

        val plan = GoogleDriveNotesSync.planBidirectionalSync(
            localNotes = listOf(localNewer, localOlder, localOnly, localSynced, localDeleted),
            remoteFiles = listOf(remoteOlderForPush, remoteNewerForPull, remoteOwnUploadEcho, remoteStaleDeleted, remoteNativeGoogleDoc)
        )

        assertEquals(setOf("n_push", "n_new"), plan.toPush.map { it.note.noteId }.toSet())
        assertEquals("f_push", plan.toPush.first { it.note.noteId == "n_push" }.existingFileId)
        assertEquals(null, plan.toPush.first { it.note.noteId == "n_new" }.existingFileId)
        assertEquals(setOf("f_pull", "gdoc_123"), plan.toPull.map { it.id }.toSet())
        assertEquals(listOf("f_del"), plan.toTrashRemote.map { it.id })
        assertEquals(1, plan.unchangedCount)
    }

    // -------------------------------------------------------------------------
    // 3. ToolContextRouter Routing for GOOGLE_WORKSPACE & SPOTIFY (EN + DE)
    // -------------------------------------------------------------------------

    @Test
    fun toolContextRouterRoutesGoogleWorkspaceAndSpotifyWhileKeepingUnrelatedQueriesLean() {
        val fullCatalog = (ToolContextRouter.CORE_TOOL_NAMES + ToolContextRouter.DOMAIN_TOOLS.values.flatten())
            .distinct()
            .map { name ->
                ToolSpec(name = name, description = "Tool $name", params = emptyList(), defaultRisk = RiskLevel.SAFE)
            }

        // Unrelated weather question stays lean & excludes Google / Spotify tools
        val weather = ToolContextRouter.selectToolsForTurn("What's the weather like today?", fullCatalog)
        assertFalse(ToolDomain.GOOGLE_WORKSPACE in weather.activeDomains)
        assertFalse(ToolDomain.SPOTIFY in weather.activeDomains)
        assertFalse(weather.selectedTools.any { it.name == "google_gmail" })
        assertFalse(weather.selectedTools.any { it.name == "spotify_control" })

        // English Gmail + Drive Notes Sync
        val gmailEn = ToolContextRouter.selectToolsForTurn("Check my unread Gmail inbox and sync notes to Google Drive", fullCatalog)
        assertTrue(ToolDomain.GOOGLE_WORKSPACE in gmailEn.activeDomains)
        assertTrue(gmailEn.selectedTools.any { it.name == "google_gmail" })
        assertTrue(gmailEn.selectedTools.any { it.name == "google_drive" })
        assertTrue(gmailEn.selectedTools.any { it.name == "google_keep" })
        assertFalse(ToolDomain.SPOTIFY in gmailEn.activeDomains)

        // German Google Calendar + Tasks + Slides
        val wsDe = ToolContextRouter.selectToolsForTurn("Prüfe meinen Google Kalender und meine Aufgabenliste", fullCatalog)
        assertTrue(ToolDomain.GOOGLE_WORKSPACE in wsDe.activeDomains)
        assertTrue(wsDe.selectedTools.any { it.name == "google_calendar" })
        assertTrue(wsDe.selectedTools.any { it.name == "google_tasks" })

        // English Spotify playlist & queue
        val spotifyEn = ToolContextRouter.selectToolsForTurn("Add this song to my Spotify queue and show my top tracks", fullCatalog)
        assertTrue(ToolDomain.SPOTIFY in spotifyEn.activeDomains)
        assertTrue(spotifyEn.selectedTools.any { it.name == "spotify_control" })
        assertTrue(spotifyEn.selectedTools.any { it.name == "spotify_library" })
        assertFalse(ToolDomain.GOOGLE_WORKSPACE in spotifyEn.activeDomains)

        // German Spotify now playing
        val spotifyDe = ToolContextRouter.selectToolsForTurn("Welcher Song läuft gerade in meiner Warteschlange?", fullCatalog)
        assertTrue(ToolDomain.SPOTIFY in spotifyDe.activeDomains)
        assertTrue(spotifyDe.selectedTools.any { it.name == "spotify_control" })
    }

    // -------------------------------------------------------------------------
    // 4. SafetyGuard Dynamic Action Risk Elevation for Google Workspace
    // -------------------------------------------------------------------------

    @Test
    fun safetyGuardElevatesMutatingGoogleWorkspaceActionsToSensitive() {
        val gmailSpec = ToolSpec("google_gmail", "Gmail", defaultRisk = RiskLevel.SAFE)
        val calSpec = ToolSpec("google_calendar", "Calendar", defaultRisk = RiskLevel.SAFE)
        val driveSpec = ToolSpec("google_drive", "Drive", defaultRisk = RiskLevel.SAFE)
        val tasksSpec = ToolSpec("google_tasks", "Tasks", defaultRisk = RiskLevel.SAFE)
        val keepSpec = ToolSpec("google_keep", "Keep", defaultRisk = RiskLevel.SAFE)

        // SAFE read / list / draft actions stay SAFE in BALANCED mode
        val readEmail = SafetyGuard.assess(
            ToolCall("1", "google_gmail", JSONObject().put("action", "read").put("message_id", "m1")),
            gmailSpec, SafetyMode.BALANCED, "com.jarvis.assistant", emptyList()
        )
        assertEquals(RiskLevel.SAFE, readEmail.riskLevel)
        assertFalse(readEmail.requiresConfirmation)

        val draftEmail = SafetyGuard.assess(
            ToolCall("2", "google_gmail", JSONObject().put("action", "draft").put("to", "user@example.com")),
            gmailSpec, SafetyMode.BALANCED, "com.jarvis.assistant", emptyList()
        )
        assertEquals(RiskLevel.SAFE, draftEmail.riskLevel)
        assertFalse(draftEmail.requiresConfirmation)

        // SENSITIVE outbound / trash / delete actions require confirmation in BALANCED mode
        val sendEmail = SafetyGuard.assess(
            ToolCall("3", "google_gmail", JSONObject().put("action", "send").put("to", "user@example.com").put("subject", "Update")),
            gmailSpec, SafetyMode.BALANCED, "com.jarvis.assistant", emptyList()
        )
        assertEquals(RiskLevel.SENSITIVE, sendEmail.riskLevel)
        assertTrue(sendEmail.requiresConfirmation)
        assertEquals("Authorize Outbound Gmail", sendEmail.title)
        assertTrue(sendEmail.detail.contains("user@example.com"))

        val replyEmail = SafetyGuard.assess(
            ToolCall("4", "google_gmail", JSONObject().put("action", "reply").put("message_id", "m1").put("body", "On it")),
            gmailSpec, SafetyMode.BALANCED, "com.jarvis.assistant", emptyList()
        )
        assertEquals(RiskLevel.SENSITIVE, replyEmail.riskLevel)
        assertTrue(replyEmail.requiresConfirmation)

        val trashEmail = SafetyGuard.assess(
            ToolCall("5", "google_gmail", JSONObject().put("action", "trash").put("message_id", "m1")),
            gmailSpec, SafetyMode.BALANCED, "com.jarvis.assistant", emptyList()
        )
        assertEquals(RiskLevel.SENSITIVE, trashEmail.riskLevel)
        assertTrue(trashEmail.requiresConfirmation)

        val deleteEvent = SafetyGuard.assess(
            ToolCall("6", "google_calendar", JSONObject().put("action", "delete_event").put("event_id", "ev_9")),
            calSpec, SafetyMode.BALANCED, "com.jarvis.assistant", emptyList()
        )
        assertEquals(RiskLevel.SENSITIVE, deleteEvent.riskLevel)
        assertTrue(deleteEvent.requiresConfirmation)
        assertEquals("Authorize Delete Calendar Event", deleteEvent.title)

        val trashFile = SafetyGuard.assess(
            ToolCall("7", "google_drive", JSONObject().put("action", "trash_file").put("file_id", "f_42")),
            driveSpec, SafetyMode.BALANCED, "com.jarvis.assistant", emptyList()
        )
        assertEquals(RiskLevel.SENSITIVE, trashFile.riskLevel)
        assertTrue(trashFile.requiresConfirmation)
        assertEquals("Authorize Trash Google Drive File", trashFile.title)

        val deleteTask = SafetyGuard.assess(
            ToolCall("8", "google_tasks", JSONObject().put("action", "delete_task").put("task_id", "t_7")),
            tasksSpec, SafetyMode.BALANCED, "com.jarvis.assistant", emptyList()
        )
        assertEquals(RiskLevel.SENSITIVE, deleteTask.riskLevel)
        assertTrue(deleteTask.requiresConfirmation)

        val deleteKeep = SafetyGuard.assess(
            ToolCall("9", "google_keep", JSONObject().put("action", "delete").put("note_id", "notes/k1")),
            keepSpec, SafetyMode.BALANCED, "com.jarvis.assistant", emptyList()
        )
        assertEquals(RiskLevel.SENSITIVE, deleteKeep.riskLevel)
        assertTrue(deleteKeep.requiresConfirmation)

        // Export note to Keep stays SAFE
        val exportKeep = SafetyGuard.assess(
            ToolCall("10", "google_keep", JSONObject().put("action", "export_note").put("note_id", "note_1")),
            keepSpec, SafetyMode.BALANCED, "com.jarvis.assistant", emptyList()
        )
        assertEquals(RiskLevel.SAFE, exportKeep.riskLevel)
        assertFalse(exportKeep.requiresConfirmation)
    }

    // -------------------------------------------------------------------------
    // 5. JarvisSettings Connection Flags & Encrypted MeshGlobalConfig Round-Trip
    // -------------------------------------------------------------------------

    @Test
    fun settingsConnectionFlagsAndEncryptedMeshGlobalConfigRoundTripExactWireKeys() {
        val defaults = JarvisSettings()
        assertFalse(defaults.isGoogleWorkspaceConnected())
        assertFalse(defaults.isSpotifyConnected())
        assertTrue(defaults.googleNotesDriveSyncEnabled)
        assertFalse(defaults.googleWorkspaceEnterpriseKeep)

        val secret = MeshCrypto.generateMeshSecret()
        val configured = defaults.copy(
            meshSecret = secret,
            googleClientId = "cid-google-desktop",
            googleClientSecret = "sec-google-desktop",
            googleRefreshToken = "1//refresh-google-token",
            googleAccountEmail = "user@example.com",
            googleNotesDriveSyncEnabled = false,
            googleWorkspaceEnterpriseKeep = true,
            spotifyClientId = "cid-spotify-pkce",
            spotifyRefreshToken = "AQ-spotify-refresh-token",
            spotifyAccountName = "Demo Listener",
            spotifyProductTier = "premium"
        )
        assertTrue(configured.isGoogleWorkspaceConnected())
        assertTrue(configured.isSpotifyConnected())
        assertTrue(MeshCrypto.hasGlobalConfigDifference(defaults.copy(meshSecret = secret), configured))

        val encrypted = MeshCrypto.encryptGlobalConfig(configured, updatedAtMs = 1_800_000_000_000L)
        assertNotNull(encrypted)
        val plain = MeshCrypto.decryptAesGcm(secret, encrypted!!.iv, encrypted.ciphertext)
        assertNotNull(plain)

        // Verify exact wire keys
        assertEquals("cid-google-desktop", plain!!.getString("google_client_id"))
        assertEquals("sec-google-desktop", plain.getString("google_client_secret"))
        assertEquals("1//refresh-google-token", plain.getString("google_refresh_token"))
        assertEquals("user@example.com", plain.getString("google_account_email"))
        assertFalse(plain.getBoolean("google_notes_drive_sync_enabled"))
        assertTrue(plain.getBoolean("google_workspace_enterprise_keep"))
        assertEquals("cid-spotify-pkce", plain.getString("spotify_client_id"))
        assertEquals("AQ-spotify-refresh-token", plain.getString("spotify_refresh_token"))
        assertEquals("Demo Listener", plain.getString("spotify_account_name"))
        assertEquals("premium", plain.getString("spotify_product_tier"))

        val applied = MeshCrypto.applyGlobalConfigPlaintext(defaults.copy(meshSecret = secret), plain, encrypted.updatedAtMs)
        assertEquals(configured.googleClientId, applied.googleClientId)
        assertEquals(configured.googleClientSecret, applied.googleClientSecret)
        assertEquals(configured.googleRefreshToken, applied.googleRefreshToken)
        assertEquals(configured.googleAccountEmail, applied.googleAccountEmail)
        assertEquals(configured.googleNotesDriveSyncEnabled, applied.googleNotesDriveSyncEnabled)
        assertEquals(configured.googleWorkspaceEnterpriseKeep, applied.googleWorkspaceEnterpriseKeep)
        assertEquals(configured.spotifyClientId, applied.spotifyClientId)
        assertEquals(configured.spotifyRefreshToken, applied.spotifyRefreshToken)
        assertEquals(configured.spotifyAccountName, applied.spotifyAccountName)
        assertEquals(configured.spotifyProductTier, applied.spotifyProductTier)
        assertTrue(applied.isGoogleWorkspaceConnected())
        assertTrue(applied.isSpotifyConnected())
    }

    // -------------------------------------------------------------------------
    // 6. JarvisPersona Doctrine Gating (Connected vs Disconnected)
    // -------------------------------------------------------------------------

    @Test
    fun jarvisPersonaInjectsGoogleWorkspaceAndSpotifyDoctrineOnlyWhenConnected() {
        val baseSettings = JarvisSettings(
            languageMode = JarvisLanguageMode.BILINGUAL_EN_DE,
            googleAccountEmail = "user@example.com",
            spotifyProductTier = "free"
        )

        val disconnectedRest = JarvisPersona.buildSystemPrompt(
            settings = baseSettings,
            telemetryContext = "Battery 90%",
            memories = emptyList(),
            googleWorkspaceConnected = false,
            spotifyConnected = false
        )
        assertFalse(disconnectedRest.contains("Google Workspace Suite"))
        assertFalse(disconnectedRest.contains("Spotify Web API (Connected"))

        val connectedRest = JarvisPersona.buildSystemPrompt(
            settings = baseSettings,
            telemetryContext = "Battery 90%",
            memories = emptyList(),
            googleWorkspaceConnected = true,
            spotifyConnected = true
        )
        assertTrue(connectedRest.contains("Google Workspace Suite (Connected (user@example.com))"))
        assertTrue(connectedRest.contains("google_drive"))
        assertTrue(connectedRest.contains("Spotify Web API (Connected (free))"))
        assertTrue(connectedRest.contains("spotify_control"))

        // Domain-pruned turn only ships matching integration doctrine
        val spotifyOnlyTurn = JarvisPersona.buildSystemPrompt(
            settings = baseSettings,
            telemetryContext = "Battery 90%",
            memories = emptyList(),
            activeDomains = setOf(ToolDomain.SPOTIFY),
            googleWorkspaceConnected = true,
            spotifyConnected = true
        )
        assertFalse(spotifyOnlyTurn.contains("Google Workspace Suite"))
        assertTrue(spotifyOnlyTurn.contains("Spotify Web API (Connected"))

        // Compact Live audio mode includes concise connected summaries and omits when disconnected
        val liveConnected = JarvisPersona.buildSystemPrompt(
            settings = baseSettings,
            telemetryContext = "Battery 90%",
            memories = emptyList(),
            forLiveAudio = true,
            compactForLive = true,
            googleWorkspaceConnected = true,
            spotifyConnected = true
        )
        assertTrue(liveConnected.contains("Google Workspace (Connected)"))
        assertTrue(liveConnected.contains("Spotify Web API (Connected)"))
    }

    // -------------------------------------------------------------------------
    // 7. GoogleKeepTool Personal Guidance vs export_note + Spotify Error Parsing
    // -------------------------------------------------------------------------

    @Test
    fun googleKeepToolPersonalGuidanceAndExportNoteAndSpotifyHelpersWork() = runTest {
        val fakeStore = object : JarvisStore {
            private val notes = mutableMapOf(
                "note_k1" to JarvisNote(
                    noteId = "note_k1",
                    title = "Packing List",
                    notebook = "Travel",
                    tags = listOf("trip"),
                    contentMd = "- [ ] Passport\n- [ ] Charger"
                )
            )
            override fun getMemoriesSnapshot(): List<JarvisMemory> = emptyList()
            override fun upsertMemory(key: String, content: String, category: String) = Unit
            override fun deleteMemoryByKey(key: String): Boolean = false
            override fun getProtocolsSnapshot(): List<JarvisProtocol> = emptyList()
            override fun logAudit(toolName: String, argumentsJson: String, riskLevel: RiskLevel, approved: Boolean, success: Boolean, summary: String) = Unit
            override fun getNote(noteId: String): JarvisNote? = notes[noteId]
            override fun findNoteByTitle(title: String, includeArchived: Boolean): JarvisNote? =
                notes.values.firstOrNull { it.title.equals(title, ignoreCase = true) }
            override fun listNotes(notebook: String?, query: String?, includeArchived: Boolean): List<JarvisNote> = notes.values.toList()
        }

        var exportedTitle = ""
        var exportedBody = ""
        val keepTool = GoogleKeepTool(
            context = null,
            store = fakeStore,
            clientProvider = { GoogleWorkspaceClient(settingsProvider = { JarvisSettings() }) },
            settingsProvider = { JarvisSettings(googleWorkspaceEnterpriseKeep = false) },
            exportOverride = { t, b ->
                exportedTitle = t
                exportedBody = b
                KeepExportOutcome(true, "keep_app", "Opened '$t' in Google Keep.")
            }
        )

        // Personal account calling list gets clear honest guidance
        val listRes = keepTool.execute(JSONObject().put("action", "list"))
        assertFalse(listRes.success)
        assertTrue(listRes.message.contains("Enterprise"))
        assertTrue(listRes.message.contains("google_drive(action=\"sync_notes\")"))
        assertTrue(listRes.message.contains("google_keep(action=\"export_note\")"))

        // export_note locates note and delegates to Keep bridge
        val exportRes = keepTool.execute(JSONObject().put("action", "export_note").put("title", "Packing List"))
        assertTrue(exportRes.success)
        assertEquals("Packing List", exportedTitle)
        assertTrue(exportedBody.contains("Passport"))

        // Spotify error parsing & device matcher
        val premErr = SpotifyClient.parseSpotifyError(
            """{"error":{"status":403,"message":"Player command failed: Premium required","reason":"PREMIUM_REQUIRED"}}""",
            403
        )
        assertFalse(premErr.success)
        assertTrue(premErr.premiumRequired)
        assertFalse(premErr.noActiveDevice)

        val noDevErr = SpotifyClient.parseSpotifyError(
            """{"error":{"status":404,"message":"Player command failed: No active device found","reason":"NO_ACTIVE_DEVICE"}}""",
            404
        )
        assertFalse(noDevErr.success)
        assertTrue(noDevErr.noActiveDevice)

        val devices = listOf(
            SpotifyDevice("d1", "Mobile Handset", "Smartphone", isActive = true, volumePercent = 70),
            SpotifyDevice("d2", "Workstation", "Computer", isActive = false, volumePercent = 50),
            SpotifyDevice("d3", "Living Room Speaker", "Speaker", isActive = false, volumePercent = 40)
        )
        assertEquals("d2", SpotifyClient.matchDevice(devices, "my pc")?.id)
        assertEquals("d3", SpotifyClient.matchDevice(devices, "living room")?.id)
        assertEquals("d1", SpotifyClient.matchDevice(devices, "this phone")?.id)

        // Google Docs & Gmail helper parsing
        val docJson = JSONObject().put(
            "body",
            JSONObject().put(
                "content",
                JSONArray().put(
                    JSONObject().put(
                        "paragraph",
                        JSONObject().put(
                            "elements",
                            JSONArray().put(
                                JSONObject().put("textRun", JSONObject().put("content", "Hello Workspace\n"))
                            )
                        )
                    )
                )
            )
        )
        assertEquals("Hello Workspace", GoogleWorkspaceClient.extractGoogleDocPlainText(docJson))
    }

    // -------------------------------------------------------------------------
    // 8. Version 6.7.0 / Build 47, Manifest Intent Filter & Wiring Checks
    // -------------------------------------------------------------------------

    @Test
    fun version670Build47ManifestAndIntegrationWiringAreIntact() {
        val gradleSrc = File("build.gradle.kts").readText()
        assertTrue(gradleSrc.contains("\"6.7.0\""))
        assertTrue(gradleSrc.contains("?: 47"))

        val manifestSrc = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifestSrc.contains("android:scheme=\"jarvis\""))
        assertTrue(manifestSrc.contains("android:host=\"oauth\""))
        assertTrue(manifestSrc.contains("com.google.android.keep"))

        val registrySrc = File("src/main/java/com/jarvis/assistant/tools/ToolRegistry.kt").readText()
        assertTrue(registrySrc.contains("GoogleGmailTool"))
        assertTrue(registrySrc.contains("GoogleDriveTool"))
        assertTrue(registrySrc.contains("GoogleKeepTool"))
        assertTrue(registrySrc.contains("SpotifyControlTool"))
        assertTrue(registrySrc.contains("SpotifyLibraryTool"))
        assertTrue(registrySrc.contains("isGoogleWorkspaceConnected()"))
        assertTrue(registrySrc.contains("isSpotifyConnected()"))

        val storeSrc = File("src/main/java/com/jarvis/assistant/data/SecureSettingsStore.kt").readText()
        assertTrue(storeSrc.contains("encryptSecret(s.googleClientSecret.trim())"))
        assertTrue(storeSrc.contains("encryptSecret(s.googleRefreshToken.trim())"))
        assertTrue(storeSrc.contains("encryptSecret(s.spotifyRefreshToken.trim())"))

        val sheetsSrc = File("src/main/java/com/jarvis/assistant/ui/screens/SettingsSheets.kt").readText()
        assertTrue(sheetsSrc.contains("Google Workspace (Free)"))
        assertTrue(sheetsSrc.contains("Spotify Web API (PKCE)"))
        assertTrue(sheetsSrc.contains("Sync Notes Now"))
        assertTrue(sheetsSrc.contains("Enterprise Google Keep API"))
        assertTrue(sheetsSrc.contains("SPOTIFY_LOOPBACK_REDIRECT_URI"))
    }
}
