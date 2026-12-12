package com.jarvis.assistant

import com.jarvis.assistant.agent.JarvisMemory
import com.jarvis.assistant.agent.JarvisNote
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisProtocol
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.ToolContextRouter
import com.jarvis.assistant.agent.ToolDomain
import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.integrations.GoogleWorkspaceClient
import com.jarvis.assistant.tools.SnapAndFileTool
import com.jarvis.assistant.tools.SnapSheetRow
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
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime

class SnapAndFileV610Test {

    @Test
    fun capturePlanParsingDestinationAndMultilingualSheetHeaderAlignmentWork() {
        // 1. Capture plan resolution
        val autoDefault = SnapAndFileTool.resolveCapturePlan("auto", "log this receipt")
        assertTrue(autoDefault.captureScreen && autoDefault.captureCamera && !autoDefault.useClipboard)

        val autoScreenCue = SnapAndFileTool.resolveCapturePlan("auto", "save this webpage on screen to tasks")
        assertTrue(autoScreenCue.captureScreen && !autoScreenCue.captureCamera)

        val autoCameraCue = SnapAndFileTool.resolveCapturePlan("auto", "scan the whiteboard in front of me")
        assertTrue(!autoCameraCue.captureScreen && autoCameraCue.captureCamera)

        val clipPlan = SnapAndFileTool.resolveCapturePlan("clipboard", "")
        assertTrue(clipPlan.useClipboard && !clipPlan.captureScreen && !clipPlan.captureCamera)

        // 2. Fenced JSON parsing + auto destination classification
        val fenced = """
            Here is the extracted JSON:
            ```json
            {
              "detected_type": "receipt_expense",
              "destination": "sheets",
              "summary_title": "REWE Groceries",
              "sheet_rows": [
                {"date": "2026-12-11", "merchant": "REWE Market", "category": "Groceries", "amount": "24.80", "currency": "EUR", "notes": "Milk, bread"}
              ]
            }
            ```
        """.trimIndent()
        val parsed = SnapAndFileTool.parseExtractionJson(fenced)
        assertNotNull(parsed)
        assertEquals("sheets", SnapAndFileTool.resolveDestination("auto", parsed!!))
        assertEquals("note", SnapAndFileTool.resolveDestination("note", parsed))
        assertEquals(1, parsed.sheetRows.size)
        assertEquals("REWE Market", parsed.sheetRows[0].merchant)
        assertEquals("24.80", parsed.sheetRows[0].amount)

        // 3. Semantic EN & DE sheet header alignment
        val row = SnapSheetRow(
            date = "2026-12-11",
            merchant = "REWE Market",
            category = "Groceries",
            amount = "24.80",
            currency = "EUR",
            notes = "Milk, bread"
        )
        val germanAligned = SnapAndFileTool.alignRowToExistingHeaders(
            listOf("Datum", "Geschäft", "Betrag", "Kategorie"),
            row
        )
        assertEquals(listOf("2026-12-11", "REWE Market", "24.80", "Groceries"), germanAligned)

        val englishAligned = SnapAndFileTool.alignRowToExistingHeaders(
            listOf("Store", "Total", "Currency", "Date"),
            row
        )
        assertEquals(listOf("REWE Market", "24.80", "EUR", "2026-12-11"), englishAligned)
    }

    @Test
    fun endToEndSnapAndFileFilesReceiptsCalendarTasksDocsAndOfflineNotes() = runTest {
        val savedNotes = mutableListOf<JarvisNote>()
        val fakeStore = object : JarvisStore {
            override fun getMemoriesSnapshot(): List<JarvisMemory> = emptyList()
            override fun upsertMemory(key: String, content: String, category: String) = Unit
            override fun deleteMemoryByKey(key: String): Boolean = false
            override fun getProtocolsSnapshot(): List<JarvisProtocol> = emptyList()
            override fun logAudit(toolName: String, argumentsJson: String, riskLevel: RiskLevel, approved: Boolean, success: Boolean, summary: String) = Unit
            override fun upsertNote(note: JarvisNote, triggerSync: Boolean): JarvisNote {
                val withId = if (note.noteId.isBlank()) note.copy(noteId = "note_${savedNotes.size + 1}") else note
                savedNotes.removeAll { it.noteId == withId.noteId }
                savedNotes.add(withId)
                return withId
            }
            override fun findNoteByTitle(title: String, includeArchived: Boolean): JarvisNote? =
                savedNotes.firstOrNull { it.title.equals(title, ignoreCase = true) }
        }

        val calls = mutableListOf<Triple<String, String, String>>()
        var existingSheetMode = false
        val mockHttp = buildMockHttpClient { req ->
            val path = req.url.encodedPath + (req.url.encodedQuery?.let { "?$it" } ?: "")
            val bodyStr = req.body?.let { b -> Buffer().apply { b.writeTo(this) }.readUtf8() }.orEmpty()
            calls.add(Triple(req.method, path, bodyStr))
            when {
                req.method == "GET" && req.url.encodedPath == "/drive/v3/files" -> {
                    if (existingSheetMode) {
                        200 to """{"files":[{"id":"sh_de","name":"Ausgaben","mimeType":"application/vnd.google-apps.spreadsheet"}]}"""
                    } else {
                        200 to """{"files":[]}"""
                    }
                }
                req.method == "POST" && req.url.encodedPath == "/v4/spreadsheets" ->
                    200 to """{"spreadsheetId":"sh_new_1","spreadsheetUrl":"https://docs.google.com/spreadsheets/d/sh_new_1/edit"}"""
                req.method == "GET" && req.url.encodedPath.contains("/values/A1") ->
                    200 to """{"range":"Tabellenblatt1!A1:D1","values":[["Datum","Geschäft","Betrag","Kategorie"]]}"""
                req.method == "POST" && req.url.encodedPath.contains(":append") ->
                    200 to """{"updates":{"updatedRange":"A2:F2"}}"""
                req.method == "POST" && req.url.encodedPath.contains("/calendars/primary/events") ->
                    200 to """{"id":"ev_snap_1","summary":"Jazz Night"}"""
                req.method == "POST" && req.url.encodedPath.contains("/tasks/v1/lists/") && req.url.encodedPath.endsWith("/tasks") ->
                    200 to """{"id":"tsk_snap_1","title":"Submit report"}"""
                req.method == "POST" && req.url.encodedPath == "/v1/documents" ->
                    200 to """{"documentId":"doc_snap_1","title":"Whiteboard Summary"}"""
                req.method == "POST" && req.url.encodedPath.endsWith(":batchUpdate") ->
                    200 to """{"documentId":"doc_snap_1"}"""
                else -> 404 to """{"error":{"message":"unexpected $path"}}"""
            }
        }

        val connectedSettings = JarvisSettings(googleClientId = "cid", googleRefreshToken = "rtok", geminiApiKey = "k")
        val wsClient = GoogleWorkspaceClient(settingsProvider = { connectedSettings }, httpClient = mockHttp).apply {
            primeAccessToken("tok", 3600, "rtok")
        }

        var nextVisionPayload = ""
        val tool = SnapAndFileTool(
            context = null,
            store = fakeStore,
            googleWorkspaceClientProvider = { wsClient },
            settingsProvider = { connectedSettings },
            screenCaptureOverride = { byteArrayOf(1, 2, 3) to "ok" },
            cameraCaptureOverride = { byteArrayOf(4, 5, 6) to "ok" },
            visionExtractOverride = { _, _, _ -> nextVisionPayload },
            todayProvider = { ZonedDateTime.of(2026, 12, 11, 17, 0, 0, 0, ZoneId.of("Europe/Berlin")) }
        )

        // 1. Receipt -> auto-creates "Expenses" sheet, writes header row + expense row
        nextVisionPayload = """
            {"detected_type":"receipt_expense","destination":"sheets","summary_title":"Coffee Shop",
             "sheet_rows":[{"date":"2026-12-11","merchant":"Cafe Central","category":"Coffee","amount":"4.90","currency":"EUR","notes":"Flat white"}]}
        """.trimIndent()
        val rSheetNew = tool.execute(JSONObject().put("destination", "auto").put("target_name", "Expenses"))
        assertTrue(rSheetNew.message, rSheetNew.success)
        assertEquals("google_sheets", rSheetNew.data?.optString("provider"))
        assertEquals(true, rSheetNew.data?.optBoolean("auto_created"))
        assertTrue(calls.any { it.first == "POST" && it.second == "/v4/spreadsheets" })
        assertEquals(2, calls.count { it.first == "POST" && it.second.contains(":append") }) // header + data row

        // 2. Receipt into existing German "Ausgaben" sheet -> aligns to Datum|Geschäft|Betrag|Kategorie with NO duplicate header!
        calls.clear()
        existingSheetMode = true
        val rSheetExisting = tool.execute(JSONObject().put("destination", "sheets").put("target_name", "Ausgaben"))
        assertTrue(rSheetExisting.message, rSheetExisting.success)
        val appendCall = calls.firstOrNull { it.first == "POST" && it.second.contains(":append") }
        assertNotNull(appendCall)
        assertTrue("Expected aligned German column order, got ${appendCall!!.third}", appendCall.third.contains("\"2026-12-11\",\"Cafe Central\",\"4.90\",\"Coffee\""))

        // 3. Multi-event flyer -> Google Calendar
        calls.clear()
        nextVisionPayload = """
            {"detected_type":"calendar_event","destination":"calendar","summary_title":"Weekend Festival",
             "events":[
               {"summary":"Opening Night","start_iso":"2026-12-12T19:00:00","location":"Town Hall"},
               {"summary":"Sunday Matinee","start_iso":"2026-12-13T14:00:00","location":"Town Hall"}
             ]}
        """.trimIndent()
        val rCal = tool.execute(JSONObject().put("destination", "calendar"))
        assertTrue(rCal.message, rCal.success)
        assertEquals(2, rCal.data?.optInt("count"))
        assertEquals(2, calls.count { it.first == "POST" && it.second.contains("/calendars/primary/events") })

        // 4. Bullet checklist -> Google Tasks
        calls.clear()
        nextVisionPayload = """
            {"detected_type":"tasks_list","destination":"tasks","summary_title":"Homework",
             "tasks":[{"title":"Read chapter 5","due_iso":"2026-12-14"},{"title":"Finish lab graphs"}]}
        """.trimIndent()
        val rTasks = tool.execute(JSONObject().put("destination", "tasks"))
        assertTrue(rTasks.message, rTasks.success)
        assertEquals(2, rTasks.data?.optInt("count"))
        assertEquals(2, calls.count { it.first == "POST" && it.second.contains("/tasks/v1/lists/") && it.second.endsWith("/tasks") })

        // 5. Offline (Google Workspace disconnected) -> gracefully saves Markdown table to local CRDT Note
        val offlineSettings = JarvisSettings(geminiApiKey = "k")
        val offlineTool = SnapAndFileTool(
            context = null,
            store = fakeStore,
            googleWorkspaceClientProvider = { null },
            settingsProvider = { offlineSettings },
            screenCaptureOverride = { byteArrayOf(1, 2, 3) to "ok" },
            visionExtractOverride = { _, _, _ ->
                """{"detected_type":"receipt_expense","destination":"sheets","summary_title":"Bakery",
                    "sheet_rows":[{"date":"2026-12-11","merchant":"Bäckerei","category":"Food","amount":"6.20","currency":"EUR"}]}"""
            }
        )
        val rOffline = offlineTool.execute(JSONObject().put("destination", "sheets").put("source", "screen"))
        assertTrue(rOffline.message, rOffline.success)
        assertEquals("local_note_fallback", rOffline.data?.optString("provider"))
        assertTrue(savedNotes.any { it.contentMd.contains("Bäckerei") && it.contentMd.contains("6.20") })
    }

    @Test
    fun routingLiveCurationPersonaAndVersion610AreWiredCleanly() {
        // ToolSpec description must survive compactToolSpec(180) intact
        val spec = SnapAndFileTool(
            context = null,
            store = object : JarvisStore {
                override fun getMemoriesSnapshot(): List<JarvisMemory> = emptyList()
                override fun upsertMemory(key: String, content: String, category: String) = Unit
                override fun deleteMemoryByKey(key: String): Boolean = false
                override fun getProtocolsSnapshot(): List<JarvisProtocol> = emptyList()
                override fun logAudit(toolName: String, argumentsJson: String, riskLevel: RiskLevel, approved: Boolean, success: Boolean, summary: String) = Unit
            }
        ).spec
        assertTrue("Description must stay <= 176 chars, got ${spec.description.length}", spec.description.length <= 176)

        // ToolContextRouter routes natural EN & DE Snap & File prompts to snap_and_file
        val fullCatalog = (ToolContextRouter.CORE_TOOL_NAMES + ToolContextRouter.DOMAIN_TOOLS.values.flatten())
            .distinct()
            .map { ToolSpec(it, "Tool $it") }
        for (utterance in listOf(
            "Log this receipt in my Expenses sheet",
            "Add this flyer to my Google Calendar",
            "Save these bullet points as Google Tasks",
            "Diesen Kassenbon in meine Ausgaben eintragen"
        )) {
            val routed = ToolContextRouter.selectToolsForTurn(utterance, fullCatalog)
            assertTrue("Expected snap_and_file for '$utterance'", routed.selectedTools.any { it.name == "snap_and_file" })
        }

        // Gemini Live curated tool list includes snap_and_file
        assertEquals(54, GeminiLiveClient.MAX_LIVE_TOOLS)
        assertTrue("snap_and_file" in GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY)

        // Persona references snap_and_file in both Live and REST modes
        val restPrompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery 90%",
            memories = emptyList(),
            googleWorkspaceConnected = true
        )
        assertTrue(restPrompt.contains("snap_and_file"))
        val livePrompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery 90%",
            memories = emptyList(),
            forLiveAudio = true,
            compactForLive = true,
            googleWorkspaceConnected = true
        )
        assertTrue(livePrompt.contains("snap_and_file"))

        // Version 6.10.0 / build 56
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
