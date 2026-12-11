package com.jarvis.assistant

import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisMemory
import com.jarvis.assistant.agent.JarvisNote
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisProtocol
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.MeshCrdtMerge
import com.jarvis.assistant.agent.MeshCrypto
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.assist.AmbientPillStateResolver
import com.jarvis.assistant.assist.ImageCanvasManager
import com.jarvis.assistant.assist.NoteMarkdownBlock
import com.jarvis.assistant.assist.NotesManager
import com.jarvis.assistant.data.JarvisDatabaseHelper
import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.tools.ManageNotesTool
import com.jarvis.assistant.tools.TakeNoteTool
import com.jarvis.assistant.tools.ToolSpec
import com.jarvis.assistant.voice.GeminiLiveClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class SmartNotesV62Test {

    // -------------------------------------------------------------------------
    // 1. Pure-JVM Markdown & Adaptation Parsing Helpers
    // -------------------------------------------------------------------------

    @Test
    fun smartAppendCheckboxToggleAdaptParseTagsAndPreviewBlocksWorkCleanly() {
        // smartAppendMarkdown: bullets, checklist, deduplication, blank handling
        val b1 = NotesManager.smartAppendMarkdown("", "First fact\nSecond fact", "bullets")
        assertEquals("- First fact\n- Second fact", b1)

        val b2 = NotesManager.smartAppendMarkdown(b1, "Second fact\nThird fact", "bullets")
        assertEquals("- First fact\n- Second fact\n- Third fact", b2)

        val c1 = NotesManager.smartAppendMarkdown("", "Buy milk\n- Call Alex\n- [x] Done task", "checklist")
        assertEquals("- [ ] Buy milk\n- [ ] Call Alex\n- [x] Done task", c1)

        // toggleMarkdownCheckbox: flips exact 0-based line while preserving indentation & other lines
        val mdDoc = "# Plan\n- [ ] Item A\n  - [x] Sub item B\n- Bullet C"
        val toggled1 = NotesManager.toggleMarkdownCheckbox(mdDoc, 1)
        assertEquals("# Plan\n- [x] Item A\n  - [x] Sub item B\n- Bullet C", toggled1)
        val toggled2 = NotesManager.toggleMarkdownCheckbox(toggled1, 2)
        assertEquals("# Plan\n- [x] Item A\n  - [ ] Sub item B\n- Bullet C", toggled2)
        // Non-checkbox & out-of-bounds are safe no-ops
        assertEquals(toggled2, NotesManager.toggleMarkdownCheckbox(toggled2, 3))
        assertEquals(toggled2, NotesManager.toggleMarkdownCheckbox(toggled2, 99))
        assertEquals(toggled2, NotesManager.toggleMarkdownCheckbox(toggled2, -1))

        // parseAdaptResponse: strict JSON, fenced JSON, prose-wrapped JSON, plain Markdown fallback
        val parsedDirect = NotesManager.parseAdaptResponse(
            """{"title":"Physics Exam","content_md":"## Dates\n- May 12","summary":"Adapted: +1 exam date","tags":["Physics","#Exam"]}"""
        )
        assertNotNull(parsedDirect)
        assertEquals("Physics Exam", parsedDirect!!.title)
        assertEquals("## Dates\n- May 12", parsedDirect.contentMd)
        assertEquals("Adapted: +1 exam date", parsedDirect.summary)
        assertEquals(listOf("physics", "exam"), parsedDirect.tags)

        val parsedFenced = NotesManager.parseAdaptResponse(
            "Here is the merged note:\n```json\n{\"content_md\":\"- Merged fact\",\"summary\":\"+1 fact\"}\n```"
        )
        assertNotNull(parsedFenced)
        assertEquals("- Merged fact", parsedFenced!!.contentMd)
        assertEquals("+1 fact", parsedFenced.summary)

        val parsedFallback = NotesManager.parseAdaptResponse("# Sprint Goals\n- Ship v6.2")
        assertNotNull(parsedFallback)
        assertEquals("Sprint Goals", parsedFallback!!.title)
        assertTrue(parsedFallback.contentMd.contains("Ship v6.2"))

        assertNull(NotesManager.parseAdaptResponse("   "))

        // normalizeTags
        assertEquals(
            listOf("study-notes", "physics", "q3"),
            NotesManager.normalizeTags("#Study Notes, physics, #PHYSICS, q3")
        )
        assertEquals(
            listOf("work", "urgent"),
            NotesManager.normalizeTags(JSONArray().put("Work").put("#Urgent").put("work"))
        )

        // extractMarkdownPreviewBlocks preserves exact 0-based lineIndex on checkboxes
        val richMd = """
            # Weekly Plan
            > Focus deeply
            - [ ] Write tests
            - [x] Verify build
            - Plain bullet
            1. Step one
            | Key | Value |
            | --- | --- |
            | Version | 6.2.0 |
            ---
            ```kotlin
            val ok = true
            ```
            Final paragraph
        """.trimIndent()
        val blocks = NotesManager.extractMarkdownPreviewBlocks(richMd)
        assertTrue(blocks.any { it is NoteMarkdownBlock.Heading && it.level == 1 && it.text == "Weekly Plan" })
        assertTrue(blocks.any { it is NoteMarkdownBlock.Quote && it.text == "Focus deeply" })
        val unchecked = blocks.filterIsInstance<NoteMarkdownBlock.Checkbox>().first { !it.checked }
        val checked = blocks.filterIsInstance<NoteMarkdownBlock.Checkbox>().first { it.checked }
        assertEquals("Write tests", unchecked.text)
        assertEquals(2, unchecked.lineIndex)
        assertEquals("Verify build", checked.text)
        assertEquals(3, checked.lineIndex)
        assertTrue(blocks.any { it is NoteMarkdownBlock.Bullet && it.text == "Plain bullet" })
        assertTrue(blocks.any { it is NoteMarkdownBlock.Numbered && it.number == "1." })
        assertTrue(blocks.any { it is NoteMarkdownBlock.TableRow && it.isHeader && it.cells == listOf("Key", "Value") })
        assertTrue(blocks.any { it is NoteMarkdownBlock.TableRow && !it.isHeader && it.cells == listOf("Version", "6.2.0") })
        assertTrue(blocks.any { it is NoteMarkdownBlock.Divider })
        assertTrue(blocks.any { it is NoteMarkdownBlock.CodeLine && it.text.contains("val ok = true") })
        assertTrue(blocks.any { it is NoteMarkdownBlock.Paragraph && it.text == "Final paragraph" })
    }

    // -------------------------------------------------------------------------
    // 2. CRDT Wire Keys, Tolerant Parsing, LWW Merge & Global Config Sync
    // -------------------------------------------------------------------------

    @Test
    fun crdtNoteWireSchemaLwwMergeTombstonesAndGlobalConfigSyncVerified() {
        val localNote = JarvisNote(
            noteId = "note_abc123",
            title = "Grocery List",
            notebook = "Home",
            tags = listOf("shopping", "weekly"),
            contentMd = "- [ ] Apples\n- [ ] Bread",
            pinned = true,
            archived = false,
            deleted = false,
            sourceContext = "text",
            createdAtMs = 1_000L,
            updatedAtMs = 2_000L
        )
        val wire = localNote.toWireJson()
        val requiredKeys = listOf(
            "note_id", "title", "notebook", "tags_json", "content_md",
            "pinned", "archived", "deleted", "source_context", "created_at_ms", "updated_at_ms"
        )
        for (k in requiredKeys) {
            assertTrue("Wire JSON missing key '$k'", wire.has(k))
        }
        assertEquals("note_abc123", wire.getString("note_id"))
        assertEquals(1, wire.getInt("pinned"))
        assertEquals(0, wire.getInt("archived"))
        assertEquals(0, wire.getInt("deleted"))
        assertEquals("""["shopping","weekly"]""", wire.getString("tags_json"))

        // Tolerant parsing: JSONArray `tags` + Boolean flags (e.g. from Windows/iOS peers)
        val peerPayload = JSONArray()
            .put(
                // Stale remote edit (1_500 < 2_000) MUST NOT overwrite localNote
                JSONObject()
                    .put("note_id", "note_abc123")
                    .put("title", "Old Title")
                    .put("content_md", "Old content")
                    .put("updated_at_ms", 1_500L)
            )
            .put(
                // Newer remote note with Boolean flags and `tags` array
                JSONObject()
                    .put("note_id", "note_remote9")
                    .put("title", "Lecture 4")
                    .put("notebook", "Study")
                    .put("tags", JSONArray().put("#Algorithms").put("CS"))
                    .put("content_md", "## Dijkstra\n- O((V+E) log V)")
                    .put("pinned", true)
                    .put("archived", false)
                    .put("deleted", false)
                    .put("source_context", "screen")
                    .put("created_at_ms", 3_000L)
                    .put("updated_at_ms", 4_000L)
            )
        val merge1 = MeshCrdtMerge.mergeNotes(mapOf(localNote.noteId to localNote), peerPayload)
        assertEquals(setOf("note_remote9"), merge1.changedIds)
        assertEquals("Grocery List", merge1.merged["note_abc123"]!!.title)
        val adopted = merge1.merged["note_remote9"]!!
        assertEquals("Lecture 4", adopted.title)
        assertEquals("Study", adopted.notebook)
        assertEquals(listOf("algorithms", "cs"), adopted.tags)
        assertTrue(adopted.pinned)
        assertFalse(adopted.deleted)

        // Newer remote soft-delete tombstone (5_000 > 2_000) wins LWW and marks deleted=true
        val tombstonePayload = JSONArray().put(
            JSONObject()
                .put("note_id", "note_abc123")
                .put("title", "Grocery List")
                .put("deleted", 1)
                .put("updated_at_ms", 5_000L)
        )
        val merge2 = MeshCrdtMerge.mergeNotes(merge1.merged, tombstonePayload)
        assertTrue("note_abc123" in merge2.changedIds)
        assertTrue(merge2.merged["note_abc123"]!!.deleted)
        assertEquals(1_000L, merge2.merged["note_abc123"]!!.createdAtMs)

        // Global config sync carries `notes_auto_show_window` (default true)
        val defaults = JarvisSettings()
        assertTrue(defaults.notesAutoShowWindow)
        val secret = MeshCrypto.generateMeshSecret()
        val toggled = defaults.copy(notesAutoShowWindow = false, meshSecret = secret)
        assertTrue(MeshCrypto.hasGlobalConfigDifference(defaults, toggled))
        val enc = MeshCrypto.encryptGlobalConfig(toggled, updatedAtMs = 1_790_000_000_000L)!!
        val dec = MeshCrypto.decryptAesGcm(secret, enc.iv, enc.ciphertext)!!
        assertFalse(dec.getBoolean("notes_auto_show_window"))
        val applied = MeshCrypto.applyGlobalConfigPlaintext(defaults.copy(meshSecret = secret), dec, enc.updatedAtMs)
        assertFalse(applied.notesAutoShowWindow)
    }

    // -------------------------------------------------------------------------
    // 3. NotesManager 20-Step Undo/Redo Stack, Bounds & Checkbox Persistence
    // -------------------------------------------------------------------------

    @Test
    fun notesManagerTwentyStepUndoRedoCheckboxAndBoundsWork() = runTest {
        val store = FakeNotesStore()
        val manager = newJvmNotesManager(store)

        val initial = store.upsertNote(
            JarvisNote(
                noteId = "note_hist",
                title = "Lab Notes",
                notebook = "Study",
                tags = listOf("lab"),
                contentMd = "- [ ] Calibrate sensor\n- Baseline 0"
            )
        )
        val opened = manager.openWindow(noteId = initial.noteId)
        assertTrue(opened.ok)
        assertEquals("note_hist", manager.activeNoteId)
        assertEquals(0, opened.snapshot!!.undoDepth)

        // Push 25 edits -> undo stack caps strictly at 20!
        for (i in 1..25) {
            val res = manager.saveManualEdit(
                noteId = initial.noteId,
                contentMd = "- [ ] Calibrate sensor\n- Baseline $i"
            )
            assertTrue(res.ok)
        }
        assertEquals(NotesManager.MAX_HISTORY_DEPTH, manager.undoDepth(initial.noteId))
        assertEquals(20, manager.undoDepth(initial.noteId))
        assertEquals(0, manager.redoDepth(initial.noteId))
        assertTrue(store.getNote(initial.noteId)!!.contentMd.contains("Baseline 25"))

        // Undo -> Baseline 24, Redo -> Baseline 25
        val u1 = manager.undo(initial.noteId)
        assertTrue(u1.ok)
        assertTrue(store.getNote(initial.noteId)!!.contentMd.contains("Baseline 24"))
        assertEquals(19, manager.undoDepth(initial.noteId))
        assertEquals(1, manager.redoDepth(initial.noteId))

        val r1 = manager.redo(initial.noteId)
        assertTrue(r1.ok)
        assertTrue(store.getNote(initial.noteId)!!.contentMd.contains("Baseline 25"))
        assertEquals(20, manager.undoDepth(initial.noteId))
        assertEquals(0, manager.redoDepth(initial.noteId))

        // Checkbox toggle persists immediately to store & pushes undo snapshot
        val cb = manager.toggleCheckbox(initial.noteId, 0)
        assertTrue(cb.ok)
        assertTrue(store.getNote(initial.noteId)!!.contentMd.startsWith("- [x] Calibrate sensor"))

        // Edit mode auto-enables keyboard focus; preview releases it
        assertTrue(manager.setEditMode(true).snapshot!!.keyboardFocusable)
        assertFalse(manager.setEditMode(false).snapshot!!.keyboardFocusable)

        // Bounds clamping: min 220dp x 220dp, max (screenW-16dp) x (screenH*0.82)
        val tiny = manager.resizeWindow(widthDp = 40, heightDp = 40)
        assertEquals(220 * 3, tiny.snapshot!!.widthPx)
        assertEquals(220 * 3, tiny.snapshot!!.heightPx)
        val huge = manager.resizeWindow(widthDp = 9999, heightDp = 9999)
        assertEquals(1080 - 16 * 3, huge.snapshot!!.widthPx)
        assertEquals((2400 * 0.82f).toInt(), huge.snapshot!!.heightPx)

        // Minimize disables keyboard focus cleanly; close clears snapshot
        assertTrue(manager.setMinimized(true).snapshot!!.minimized)
        assertFalse(manager.currentSnapshot()!!.keyboardFocusable)
        assertTrue(manager.closeWindow())
        assertNull(manager.currentSnapshot())
    }

    // -------------------------------------------------------------------------
    // 4. TakeNoteTool & ManageNotesTool Specs + End-to-End Execution
    // -------------------------------------------------------------------------

    @Test
    fun takeNoteAndManageNotesToolsCoverAllSourcesModesAndActions() = runTest {
        val store = FakeNotesStore()
        val manager = newJvmNotesManager(store)
        val settings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.HYDROGEN.apiId,
            notesAutoShowWindow = true
        )

        var screenCalls = 0
        var cameraLensSeen = ""
        var aiImagesSeen = 0
        var lastReply = "Newton's second law states F = m * a."

        val takeNoteTool = TakeNoteTool(
            context = null,
            store = store,
            notesManager = manager,
            settingsProvider = { settings },
            lastReplyProvider = { lastReply },
            screenCaptureOverride = {
                screenCalls++
                byteArrayOf(1, 2, 3, 4) to "Captured screen"
            },
            cameraCaptureOverride = { lens ->
                cameraLensSeen = lens
                byteArrayOf(5, 6, 7, 8) to "Captured camera"
            },
            clipboardReaderOverride = { "Flight LH400 departs 14:35 Gate B22" },
            llmOverride = { _, task, images, _ ->
                aiImagesSeen += images.size
                when {
                    task.contains("OPERATION: Semantically adapt") ->
                        """{"title":"Physics Study","content_md":"## Formulas\n- F = m * a\n- E = mc^2\n## Tasks\n- [x] Read ch 1\n- [ ] Solve problem set","summary":"Adapted: +2 facts","tags":["physics","exam"]}"""
                    task.contains("SOURCE: camera") ->
                        """{"title":"Whiteboard Capture","content_md":"## Whiteboard\n- V = I * R","summary":"Captured from camera","tags":["electronics"]}"""
                    else ->
                        """{"title":"Screen Extract","content_md":"## Key Takeaways\n- Release v6.2 ships Smart Notes","summary":"Captured 1 key takeaway","tags":["release"]}"""
                }
            }
        )
        val manageTool = ManageNotesTool(
            context = null,
            store = store,
            notesManager = manager
        )

        // Verify ToolSpecs & RiskLevel.SAFE
        assertEquals("take_note", takeNoteTool.spec.name)
        assertEquals(RiskLevel.SAFE, takeNoteTool.spec.defaultRisk)
        assertEquals(
            listOf("auto", "append", "adapt", "create", "replace"),
            takeNoteTool.spec.params.first { it.name == "mode" }.enumValues
        )
        assertEquals(
            listOf("text", "screen", "camera", "clipboard", "last_reply"),
            takeNoteTool.spec.params.first { it.name == "source" }.enumValues
        )
        assertEquals("manage_notes", manageTool.spec.name)
        assertEquals(RiskLevel.SAFE, manageTool.spec.defaultRisk)
        assertEquals(
            listOf("open", "read", "search", "list", "undo", "redo", "rename", "pin", "unpin", "export", "delete", "close_window"),
            manageTool.spec.params.first { it.name == "action" }.enumValues
        )

        // 1. Create note from text (checklist style) + auto-shows floating Note Studio window
        val created = takeNoteTool.execute(
            JSONObject()
                .put("mode", "create")
                .put("title", "Physics Study")
                .put("notebook", "Study")
                .put("tags", "physics")
                .put("format_style", "checklist")
                .put("content", "Read ch 1\nReview kinematics")
        )
        assertTrue(created.success)
        val physicsId = created.data!!.getString("note_id")
        assertTrue(created.data!!.getBoolean("window_shown"))
        assertEquals(physicsId, manager.currentSnapshot()!!.noteId)
        assertTrue(store.getNote(physicsId)!!.contentMd.contains("- [ ] Read ch 1"))

        // 2. One-shot screen capture + semantic AI adaptation into existing Physics Study note
        val screenAdapt = takeNoteTool.execute(
            JSONObject()
                .put("mode", "adapt")
                .put("source", "screen")
                .put("title", "Physics Study")
                .put("content", "Extract equations and tasks")
        )
        assertTrue(screenAdapt.success)
        assertEquals(1, screenCalls)
        assertEquals(1, aiImagesSeen)
        assertTrue(store.getNote(physicsId)!!.contentMd.contains("E = mc^2"))
        assertEquals(1, manager.undoDepth(physicsId))

        // 3. One-shot camera capture -> new note
        val camCreate = takeNoteTool.execute(
            JSONObject()
                .put("mode", "create")
                .put("source", "camera")
                .put("camera", "front")
                .put("show_window", false)
        )
        assertTrue(camCreate.success)
        assertEquals("front", cameraLensSeen)
        assertEquals("Whiteboard Capture", camCreate.data!!.getString("title"))

        // 4. Clipboard source -> new note
        val clipCreate = takeNoteTool.execute(
            JSONObject()
                .put("mode", "create")
                .put("source", "clipboard")
                .put("title", "Flight Info")
                .put("notebook", "Travel")
        )
        assertTrue(clipCreate.success)
        assertTrue(store.findNoteByTitle("Flight Info")!!.contentMd.contains("Gate B22"))

        // 5. last_reply source -> new note
        val replyCreate = takeNoteTool.execute(
            JSONObject()
                .put("mode", "create")
                .put("source", "last_reply")
                .put("title", "Newton Summary")
        )
        assertTrue(replyCreate.success)
        assertTrue(store.findNoteByTitle("Newton Summary")!!.contentMd.contains("F = m * a"))

        // 6. manage_notes: list, search, read, pin, unpin, rename, undo, redo, export, open, close_window, delete
        val listRes = manageTool.execute(JSONObject().put("action", "list"))
        assertTrue(listRes.success)
        assertEquals(4, listRes.data!!.getInt("count"))

        val searchRes = manageTool.execute(JSONObject().put("action", "search").put("query", "Gate B22"))
        assertTrue(searchRes.success)
        assertEquals(1, searchRes.data!!.getInt("count"))

        val readRes = manageTool.execute(JSONObject().put("action", "read").put("note_id", physicsId))
        assertTrue(readRes.success)
        assertTrue(readRes.message.contains("E = mc^2"))

        val pinRes = manageTool.execute(JSONObject().put("action", "pin").put("note_id", physicsId))
        assertTrue(pinRes.success)
        assertTrue(store.getNote(physicsId)!!.pinned)

        val unpinRes = manageTool.execute(JSONObject().put("action", "unpin").put("note_id", physicsId))
        assertTrue(unpinRes.success)
        assertFalse(store.getNote(physicsId)!!.pinned)

        val renameRes = manageTool.execute(
            JSONObject().put("action", "rename").put("note_id", physicsId).put("new_title", "Physics Finals")
        )
        assertTrue(renameRes.success)
        assertEquals("Physics Finals", store.getNote(physicsId)!!.title)

        // Undo rename -> back to Physics Study; Redo -> Physics Finals
        assertTrue(manageTool.execute(JSONObject().put("action", "undo").put("note_id", physicsId)).success)
        assertEquals("Physics Study", store.getNote(physicsId)!!.title)
        assertTrue(manageTool.execute(JSONObject().put("action", "redo").put("note_id", physicsId)).success)
        assertEquals("Physics Finals", store.getNote(physicsId)!!.title)

        val exportRes = manageTool.execute(JSONObject().put("action", "export").put("note_id", physicsId))
        assertTrue(exportRes.success)
        assertTrue(exportRes.data!!.getString("markdown").startsWith("# Physics Finals"))

        val openRes = manageTool.execute(
            JSONObject().put("action", "open").put("note_id", physicsId).put("position", "bottom_left").put("width", 300).put("height", 360)
        )
        assertTrue(openRes.success)
        assertEquals(physicsId, manager.currentSnapshot()!!.noteId)

        val closeRes = manageTool.execute(JSONObject().put("action", "close_window"))
        assertTrue(closeRes.success)
        assertNull(manager.currentSnapshot())

        val delRes = manageTool.execute(JSONObject().put("action", "delete").put("note_id", physicsId))
        assertTrue(delRes.success)
        assertNull(store.getNote(physicsId))
    }

    // -------------------------------------------------------------------------
    // 5. Integration: Live 40-Tool Cap, Ambient Pill, Persona, Wiring & v6.2.0/41
    // -------------------------------------------------------------------------

    @Test
    fun v62LiveCurationAmbientPillPersonaWiringDbVersion5AndBuild41Verified() {
        // 1. Live tool curation stays exact 40 with both new Smart Notes tools included
        assertEquals(GeminiLiveClient.MAX_LIVE_TOOLS, GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY.size)
        assertTrue("take_note" in GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY)
        assertTrue("manage_notes" in GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY)

        val specs = listOf(
            ToolSpec("take_note", "Take note"),
            ToolSpec("manage_notes", "Manage notes"),
            ToolSpec("open_web_app_window", "Open web app"),
            ToolSpec("control_web_app_window", "Control web app")
        ) + (1..55).map { ToolSpec("filler_$it", "Filler $it") }
        val selected = GeminiLiveClient.selectLiveTools(specs).map { it.name }
        assertEquals(GeminiLiveClient.MAX_LIVE_TOOLS, selected.size)
        assertTrue("take_note" in selected)
        assertTrue("manage_notes" in selected)

        // 2. Ambient pill labels
        assertEquals("Taking note", AmbientPillStateResolver.humanizeActionLabel("Live • take_note"))
        assertEquals("Managing notes", AmbientPillStateResolver.humanizeActionLabel("Step 1 • manage_notes"))

        // 3. Persona doctrine #18 includes EN/DE triggers & distinguishes Smart Notes from remember_fact
        val persona = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery 96%",
            memories = emptyList()
        )
        for (token in listOf(
            "18.", "take_note", "manage_notes", "remember_fact",
            "take notes from my screen", "mach eine Notiz", "mach Notizen von meinem Bildschirm",
            "mode='adapt'", "source='screen'", "last_reply"
        )) {
            assertTrue("Persona doctrine missing '$token'", persona.contains(token))
        }

        // 4. DB v5, TABLE_NOTES, wiring in Application/AccessibilityService/ToolRegistry/SettingsSheets & v6.2.0 / 41
        assertEquals(5, JarvisDatabaseHelper.DB_VERSION)
        assertEquals("notes", JarvisDatabaseHelper.TABLE_NOTES)

        val appSrc = File("src/main/java/com/jarvis/assistant/JarvisApplication.kt").readText()
        val a11ySrc = File("src/main/java/com/jarvis/assistant/services/JarvisAccessibilityService.kt").readText()
        val regSrc = File("src/main/java/com/jarvis/assistant/tools/ToolRegistry.kt").readText()
        val sheetsSrc = File("src/main/java/com/jarvis/assistant/ui/screens/SettingsSheets.kt").readText()
        val gradleSrc = File("build.gradle.kts").readText()

        assertTrue(appSrc.contains("val notesManager = NotesManager("))
        assertTrue(appSrc.contains("lastAssistantReplyProvider"))
        assertTrue(a11ySrc.contains("notesManager?.attachWindowHost("))
        assertTrue(a11ySrc.contains("notesManager?.detachWindowHost("))
        assertTrue(regSrc.contains("TakeNoteTool("))
        assertTrue(regSrc.contains("ManageNotesTool("))
        assertTrue(sheetsSrc.contains("private fun NotesSheetContent("))
        assertTrue(sheetsSrc.contains("Pop Out Floating Window"))
        assertTrue(gradleSrc.contains("\"6.10.0\""))
        assertTrue(gradleSrc.contains("?: 56"))
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun newJvmNotesManager(store: JarvisStore): NotesManager = NotesManager(
        store = store,
        uiDispatcher = Dispatchers.Unconfined,
        workerDispatcher = Dispatchers.Unconfined,
        screenMetricsProvider = {
            ImageCanvasManager.ScreenMetricsSnapshot(1080, 2400, 3f, 96, 72)
        }
    )

    private class FakeNotesStore : JarvisStore {
        private val notesMap = LinkedHashMap<String, JarvisNote>()
        private val _notesFlow = MutableStateFlow<List<JarvisNote>>(emptyList())
        override val notesFlow: StateFlow<List<JarvisNote>> = _notesFlow.asStateFlow()

        private fun refreshFlow() {
            _notesFlow.value = notesMap.values
                .filter { !it.deleted }
                .sortedWith(compareByDescending<JarvisNote> { it.pinned }.thenByDescending { it.updatedAtMs })
        }

        override fun upsertNote(note: JarvisNote, triggerSync: Boolean): JarvisNote {
            val id = note.noteId.trim().ifBlank { "note_${UUID.randomUUID().toString().replace("-", "").take(10)}" }
            val existing = notesMap[id]
            val now = maxOf(System.currentTimeMillis(), (existing?.updatedAtMs ?: 0L) + 1L)
            val saved = note.copy(
                noteId = id,
                title = note.title.trim().ifBlank { "Untitled Note" },
                notebook = note.notebook.trim().ifBlank { "Inbox" },
                tags = JarvisNote.normalizeTagsList(note.tags),
                createdAtMs = existing?.createdAtMs ?: now,
                updatedAtMs = now
            )
            notesMap[id] = saved
            refreshFlow()
            return saved
        }

        override fun getNote(noteId: String): JarvisNote? = notesMap[noteId.trim()]?.takeIf { !it.deleted }

        override fun findNoteByTitle(title: String, includeArchived: Boolean): JarvisNote? {
            val q = title.trim()
            val list = notesMap.values.filter { !it.deleted && (includeArchived || !it.archived) }
            return list.firstOrNull { it.title.equals(q, ignoreCase = true) }
                ?: list.firstOrNull { it.title.contains(q, ignoreCase = true) }
        }

        override fun listNotes(notebook: String?, query: String?, includeArchived: Boolean): List<JarvisNote> {
            val nb = notebook?.trim()?.takeIf { it.isNotEmpty() }
            val q = query?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            return notesMap.values
                .filter { n ->
                    !n.deleted &&
                        (includeArchived || !n.archived) &&
                        (nb == null || n.notebook.equals(nb, ignoreCase = true)) &&
                        (q == null || n.title.lowercase().contains(q) || n.contentMd.lowercase().contains(q) || n.tags.any { it.contains(q) })
                }
                .sortedWith(compareByDescending<JarvisNote> { it.pinned }.thenByDescending { it.updatedAtMs })
        }

        override fun searchNotes(query: String, includeArchived: Boolean): List<JarvisNote> =
            listNotes(notebook = null, query = query, includeArchived = includeArchived)

        override fun deleteNote(noteId: String, triggerSync: Boolean): Boolean {
            val existing = notesMap[noteId.trim()] ?: return false
            if (existing.deleted) return false
            notesMap[existing.noteId] = existing.copy(deleted = true, updatedAtMs = existing.updatedAtMs + 1L)
            refreshFlow()
            return true
        }

        override fun getMemoriesSnapshot(): List<JarvisMemory> = emptyList()
        override fun upsertMemory(key: String, content: String, category: String) = Unit
        override fun deleteMemoryByKey(key: String): Boolean = false
        override fun getProtocolsSnapshot(): List<JarvisProtocol> = emptyList()
        override fun logAudit(toolName: String, argumentsJson: String, riskLevel: RiskLevel, approved: Boolean, success: Boolean, summary: String) = Unit
    }
}
