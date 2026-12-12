package com.jarvis.assistant.tools

import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.JarvisNote
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.ModelRouter
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.TaskKind
import com.jarvis.assistant.assist.NotesManager
import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.device.CameraPeekHelper
import com.jarvis.assistant.integrations.GoogleWorkspaceClient
import com.jarvis.assistant.services.JarvisAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class SnapCapturePlan(
    val captureScreen: Boolean,
    val captureCamera: Boolean,
    val useClipboard: Boolean
)

data class SnapCalendarEvent(
    val summary: String,
    val startIso: String,
    val endIso: String = "",
    val location: String = "",
    val description: String = ""
)

data class SnapSheetRow(
    val date: String = "",
    val merchant: String = "",
    val category: String = "",
    val amount: String = "",
    val currency: String = "",
    val notes: String = "",
    val customRow: List<String> = emptyList()
)

data class SnapTaskItem(
    val title: String,
    val notes: String = "",
    val dueIso: String = ""
)

data class SnapExtractionResult(
    val detectedType: String,
    val destination: String,
    val summaryTitle: String,
    val events: List<SnapCalendarEvent> = emptyList(),
    val sheetRows: List<SnapSheetRow> = emptyList(),
    val sheetHeaders: List<String> = emptyList(),
    val tasks: List<SnapTaskItem> = emptyList(),
    val documentTitle: String = "",
    val documentMarkdown: String = ""
)

/**
 * One-Shot "Snap & File" (v6.10.0):
 * Captures visual context (screen, camera, both in parallel, or clipboard), runs a single
 * structured Gemini Vision JSON extraction pass with exact local date/timezone awareness,
 * and directly files the extracted items into Google Calendar, Google Sheets (auto-creating
 * or aligning to existing headers), Google Tasks, Google Docs, or CRDT J.A.R.V.I.S. Notes.
 */
class SnapAndFileTool(
    private val context: Context?,
    private val store: JarvisStore,
    private val notesManager: NotesManager? = null,
    private val googleWorkspaceClientProvider: () -> GoogleWorkspaceClient? = { null },
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val screenCaptureOverride: (suspend () -> Pair<ByteArray?, String>)? = null,
    private val cameraCaptureOverride: (suspend (lens: String) -> Pair<ByteArray?, String>)? = null,
    private val clipboardReaderOverride: (suspend () -> String)? = null,
    private val visionExtractOverride: (suspend (images: List<Pair<String, ByteArray>>, prompt: String, systemInstruction: String) -> String)? = null,
    private val todayProvider: () -> ZonedDateTime = { ZonedDateTime.now() }
) : JarvisTool {

    override val spec = ToolSpec(
        name = "snap_and_file",
        description = "One-shot capture from screen/camera/clipboard -> structured Vision extraction -> directly file into Google Calendar, Sheets, Tasks, Docs, or J.A.R.V.I.S. Notes.",
        params = listOf(
            ToolParam(
                "destination",
                "string",
                "Target destination: 'auto' (classify receipt->sheets, flyer/event->calendar, checklist->tasks, notes->note), 'calendar', 'sheets', 'tasks', 'docs', or 'note'.",
                required = false,
                enumValues = listOf("auto", "calendar", "sheets", "tasks", "docs", "note")
            ),
            ToolParam(
                "source",
                "string",
                "Capture source: 'auto' (parallel screen + rear camera, or screen-only on screen cues), 'screen', 'camera', 'both', or 'clipboard'.",
                required = false,
                enumValues = listOf("auto", "screen", "camera", "both", "clipboard")
            ),
            ToolParam(
                "target_name",
                "string",
                "Optional target Google Sheet title (e.g. 'Expenses'), Google Doc title, Calendar ID, or Note title/notebook. Auto-creates Sheet/Doc if missing.",
                required = false
            ),
            ToolParam(
                "instruction",
                "string",
                "Optional user focus instruction (e.g. 'log only the total in EUR', 'add Friday event only', 'extract homework tasks').",
                required = false
            ),
            ToolParam(
                "camera",
                "string",
                "Camera lens when capturing from camera: 'back' (default) or 'front'.",
                required = false,
                enumValues = listOf("back", "front")
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val requestedDest = args.optString("destination", "auto").trim().lowercase().ifBlank { "auto" }
        val requestedSource = args.optString("source", "auto").trim().lowercase().ifBlank { "auto" }
        val targetName = args.optString("target_name", "").trim()
        val instruction = args.optString("instruction", "").trim()
        val cameraLens = args.optString("camera", "back").trim().lowercase().let { if (it == "front") "front" else "back" }

        val settings = settingsProvider()
        if (visionExtractOverride == null && settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(false, "Gemini API key is required for Snap & File visual extraction.")
        }

        val plan = resolveCapturePlan(requestedSource, instruction)
        val t0 = System.currentTimeMillis()
        val images = mutableListOf<Pair<String, ByteArray>>()
        val capturedSources = mutableListOf<String>()
        var clipboardText = ""
        var captureErrors = mutableListOf<String>()

        if (plan.useClipboard) {
            clipboardText = readClipboardText()
            if (clipboardText.isBlank()) {
                return ToolExecutionOutput(false, "Clipboard is empty. Copy text first or use source='screen'/'camera'.")
            }
            capturedSources.add("clipboard")
        } else {
            val (screenRes, camRes) = coroutineScope {
                val screenJob = if (plan.captureScreen) {
                    async {
                        if (screenCaptureOverride != null) {
                            screenCaptureOverride.invoke()
                        } else {
                            val a11y = JarvisAccessibilityService.instance
                            if (a11y == null) {
                                null to "Accessibility screen capture offline"
                            } else {
                                prepareScreenForPilot()
                                a11y.captureScreenJpeg(maxDimension = 1080, quality = 76)
                            }
                        }
                    }
                } else null
                val camJob = if (plan.captureCamera) {
                    async {
                        if (cameraCaptureOverride != null) {
                            cameraCaptureOverride.invoke(cameraLens)
                        } else if (context != null) {
                            CameraPeekHelper.captureCameraJpeg(context, lens = cameraLens, maxDimension = 1080)
                        } else {
                            null to "Camera unavailable"
                        }
                    }
                } else null
                screenJob?.await() to camJob?.await()
            }

            val sBytes = screenRes?.first
            if (sBytes != null && sBytes.isNotEmpty()) {
                images.add("Phone Screen" to sBytes)
                capturedSources.add("screen")
            } else if (screenRes?.second?.isNotBlank() == true) {
                captureErrors.add(screenRes.second)
            }

            val cBytes = camRes?.first
            if (cBytes != null && cBytes.isNotEmpty()) {
                val camLabel = if (cameraLens == "front") "Front Camera" else "Rear Camera"
                images.add(camLabel to cBytes)
                capturedSources.add("camera")
            } else if (camRes?.second?.isNotBlank() == true) {
                captureErrors.add(camRes.second)
            }

            if (images.isEmpty()) {
                val detail = captureErrors.joinToString(" | ").ifBlank { "No screen or camera image could be captured." }
                return ToolExecutionOutput(false, "Snap & File could not capture any visual input ($detail).")
            }
        }
        val captureMs = System.currentTimeMillis() - t0

        val now = todayProvider()
        val prompt = buildExtractionPrompt(
            now = now,
            requestedDestination = requestedDest,
            targetName = targetName,
            instruction = instruction,
            capturedSources = capturedSources,
            clipboardText = clipboardText
        )

        val rawJson = try {
            if (visionExtractOverride != null) {
                visionExtractOverride.invoke(images, prompt, EXTRACTION_SYSTEM_PROMPT)
            } else {
                val decision = ModelRouter.route(
                    text = instruction.ifBlank { "snap and file structured extraction" },
                    settings = settings,
                    taskKind = TaskKind.DRAW,
                    requestedComplexity = "simple"
                )
                GeminiLlmClient(
                    apiKey = settings.geminiApiKey,
                    model = decision.model,
                    thinkingLevel = decision.thinkingLevel
                ).deepThink(
                    task = prompt,
                    imagesJpeg = images,
                    systemInstruction = EXTRACTION_SYSTEM_PROMPT,
                    maxOutputTokens = 2048,
                    temperature = 0.1,
                    responseMimeType = "application/json"
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return ToolExecutionOutput(false, "Snap & File extraction failed: ${t.message ?: t.javaClass.simpleName}")
        }

        val extracted = parseExtractionJson(rawJson)
            ?: return ToolExecutionOutput(false, "Snap & File could not extract structured items from what was captured.")

        val finalDest = resolveDestination(requestedDest, extracted)
        val wsClient = googleWorkspaceClientProvider()
        val googleConnected = wsClient != null && settings.isGoogleWorkspaceConnected()

        val result = when (finalDest) {
            "calendar" -> fileToCalendar(wsClient, googleConnected, extracted, targetName, capturedSources)
            "sheets" -> fileToSheets(wsClient, googleConnected, extracted, targetName, capturedSources)
            "tasks" -> fileToTasks(wsClient, googleConnected, extracted, capturedSources)
            "docs" -> fileToDocs(wsClient, googleConnected, extracted, targetName, capturedSources)
            else -> fileToNote(extracted, targetName, capturedSources)
        }

        val totalMs = System.currentTimeMillis() - t0
        runCatching {
            Log.i(TAG, "snap_and_file dest=$finalDest sources=$capturedSources ok=${result.success} captureMs=$captureMs totalMs=$totalMs")
        }
        val enrichedData = (result.data ?: JSONObject())
            .put("destination", finalDest)
            .put("detected_type", extracted.detectedType)
            .put("sources_scanned", JSONArray(capturedSources))
            .put("capture_ms", captureMs)
            .put("total_ms", totalMs)

        return result.copy(data = enrichedData)
    }

    // -------------------------------------------------------------------------
    // Filing Executors
    // -------------------------------------------------------------------------

    private suspend fun fileToCalendar(
        wsClient: GoogleWorkspaceClient?,
        googleConnected: Boolean,
        extracted: SnapExtractionResult,
        targetName: String,
        sources: List<String>
    ): ToolExecutionOutput {
        val events = extracted.events.take(MAX_EVENTS_PER_SHOT)
        if (events.isEmpty()) {
            return ToolExecutionOutput(false, "No calendar event with a recognizable date/time was found in the capture.")
        }

        if (googleConnected && wsClient != null) {
            val calendarId = targetName.takeIf { it.contains("@") || it.equals("primary", ignoreCase = true) } ?: "primary"
            val createdIds = JSONArray()
            val createdLabels = mutableListOf<String>()
            val failures = mutableListOf<String>()
            for (ev in events) {
                val res = wsClient.calendarCreateEvent(
                    calendarId = calendarId,
                    summary = ev.summary,
                    startIso = ev.startIso,
                    endIso = ev.endIso,
                    description = ev.description,
                    location = ev.location
                )
                if (res.success && res.value != null) {
                    createdIds.put(res.value.optString("id", ""))
                    val locSuffix = ev.location.takeIf { it.isNotBlank() }?.let { " at $it" }.orEmpty()
                    createdLabels.add("'${ev.summary}' (${ev.startIso}$locSuffix)")
                } else {
                    failures.add("${ev.summary}: ${res.error}")
                }
            }
            if (createdLabels.isNotEmpty()) {
                val msg = if (createdLabels.size == 1) {
                    "Added ${createdLabels.first()} to Google Calendar."
                } else {
                    "Added ${createdLabels.size} events to Google Calendar: ${createdLabels.joinToString("; ")}."
                }
                return ToolExecutionOutput(
                    true,
                    msg,
                    JSONObject()
                        .put("provider", "google_calendar")
                        .put("count", createdLabels.size)
                        .put("event_ids", createdIds)
                )
            }
            return ToolExecutionOutput(false, "Failed to add event(s) to Google Calendar: ${failures.joinToString("; ")}")
        }

        // Offline / unlinked Google fallback -> persist as structured J.A.R.V.I.S. Note
        val md = buildString {
            events.forEach { ev ->
                appendLine("- **${ev.summary}** — ${ev.startIso}${ev.endIso.takeIf { it.isNotBlank() }?.let { " to $it" }.orEmpty()}")
                if (ev.location.isNotBlank()) appendLine("  - Location: ${ev.location}")
                if (ev.description.isNotBlank()) appendLine("  - Notes: ${ev.description}")
            }
        }.trim()
        val saved = saveLocalNote(
            title = targetName.ifBlank { extracted.summaryTitle.ifBlank { events.first().summary } },
            contentMd = md,
            notebook = "Schedule",
            tags = listOf("snap-and-file", "calendar"),
            sources = sources
        )
        return ToolExecutionOutput(
            true,
            "Google Calendar isn't connected yet, so I saved ${events.size} extracted event(s) into J.A.R.V.I.S. Note '${saved.title}'. Connect Google Workspace in Settings to file directly into Google Calendar.",
            JSONObject().put("provider", "local_note_fallback").put("note_id", saved.noteId).put("count", events.size)
        )
    }

    private suspend fun fileToSheets(
        wsClient: GoogleWorkspaceClient?,
        googleConnected: Boolean,
        extracted: SnapExtractionResult,
        targetName: String,
        sources: List<String>
    ): ToolExecutionOutput {
        val rows = extracted.sheetRows.take(MAX_SHEET_ROWS_PER_SHOT)
        if (rows.isEmpty()) {
            return ToolExecutionOutput(false, "No receipt, expense, or tabular rows could be extracted from the capture.")
        }

        val sheetTitle = targetName.ifBlank {
            if (extracted.detectedType == "receipt_expense") "Expenses" else extracted.summaryTitle.ifBlank { "Expenses" }
        }
        val defaultHeaders = extracted.sheetHeaders.takeIf { it.isNotEmpty() } ?: DEFAULT_EXPENSE_HEADERS

        if (googleConnected && wsClient != null) {
            var sheetId = ""
            var resolvedTitle = sheetTitle
            var autoCreated = false
            var existingHeaders: List<String> = emptyList()

            val lookupRes = wsClient.driveFindFirstByNameAndMime(sheetTitle, GoogleWorkspaceClient.MIME_GOOGLE_SHEET)
            if (!lookupRes.success) {
                return ToolExecutionOutput(false, lookupRes.error)
            }
            val found = lookupRes.value
            if (found != null) {
                sheetId = found.id
                resolvedTitle = found.name
                val headerRead = wsClient.sheetsReadRange(sheetId, "A1:Z1")
                val vals = headerRead.value?.optJSONArray("values")?.optJSONArray(0)
                if (vals != null && vals.length() > 0) {
                    existingHeaders = (0 until vals.length()).map { vals.optString(it, "").trim() }
                }
            } else {
                val created = wsClient.sheetsCreateSpreadsheet(sheetTitle)
                if (!created.success || created.value == null) {
                    return ToolExecutionOutput(false, created.error)
                }
                sheetId = created.value.optString("spreadsheetId", "")
                autoCreated = true
            }

            if (sheetId.isBlank()) {
                return ToolExecutionOutput(false, "Could not resolve or create Google Sheet '$sheetTitle'.")
            }

            // Write headers first if sheet is newly created or has an empty first row
            val activeHeaders = if (existingHeaders.any { it.isNotBlank() }) {
                existingHeaders
            } else {
                wsClient.sheetsAppendRow(sheetId, GoogleSheetsTool.DEFAULT_WRITE_RANGE, defaultHeaders)
                defaultHeaders
            }

            var appendedCount = 0
            val previewItems = mutableListOf<String>()
            for (row in rows) {
                val aligned = alignRowToExistingHeaders(activeHeaders, row)
                val appendRes = wsClient.sheetsAppendRow(sheetId, GoogleSheetsTool.DEFAULT_WRITE_RANGE, aligned)
                if (!appendRes.success) {
                    if (appendedCount == 0) {
                        return ToolExecutionOutput(false, "Failed to append row to Google Sheet '$resolvedTitle': ${appendRes.error}")
                    }
                    break
                }
                appendedCount++
                val preview = listOf(row.merchant, row.amount, row.currency)
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                    .ifBlank { aligned.filter { it.isNotBlank() }.take(3).joinToString(" · ") }
                if (preview.isNotBlank()) previewItems.add(preview)
            }

            val createdNote = if (autoCreated) " (created new sheet)" else ""
            val detail = previewItems.take(3).joinToString(", ")
            val msg = if (appendedCount == 1 && detail.isNotBlank()) {
                "Logged $detail into Google Sheet '$resolvedTitle'$createdNote."
            } else {
                "Logged $appendedCount row(s) into Google Sheet '$resolvedTitle'$createdNote${if (detail.isNotBlank()) ": $detail" else ""}."
            }
            return ToolExecutionOutput(
                true,
                msg,
                JSONObject()
                    .put("provider", "google_sheets")
                    .put("spreadsheet_id", sheetId)
                    .put("title", resolvedTitle)
                    .put("rows_logged", appendedCount)
                    .put("auto_created", autoCreated)
                    .put("url", "https://docs.google.com/spreadsheets/d/$sheetId/edit")
            )
        }

        // Offline / unlinked Google fallback -> formatted Markdown table in J.A.R.V.I.S. Notes
        val md = buildString {
            appendLine("| ${defaultHeaders.joinToString(" | ")} |")
            appendLine("| ${defaultHeaders.joinToString(" | ") { "---" }} |")
            rows.forEach { row ->
                val aligned = alignRowToExistingHeaders(defaultHeaders, row)
                appendLine("| ${aligned.joinToString(" | ") { it.replace("|", "/") }} |")
            }
        }.trim()
        val saved = saveLocalNote(
            title = sheetTitle,
            contentMd = md,
            notebook = "Finance",
            tags = listOf("snap-and-file", "expenses"),
            sources = sources
        )
        return ToolExecutionOutput(
            true,
            "Google Sheets isn't connected yet, so I logged ${rows.size} row(s) as a table in J.A.R.V.I.S. Note '${saved.title}'. Connect Google Workspace in Settings to file directly into Google Sheets.",
            JSONObject().put("provider", "local_note_fallback").put("note_id", saved.noteId).put("rows_logged", rows.size)
        )
    }

    private suspend fun fileToTasks(
        wsClient: GoogleWorkspaceClient?,
        googleConnected: Boolean,
        extracted: SnapExtractionResult,
        sources: List<String>
    ): ToolExecutionOutput {
        val tasks = extracted.tasks.take(MAX_TASKS_PER_SHOT)
        if (tasks.isEmpty()) {
            return ToolExecutionOutput(false, "No actionable tasks or checklist items were found in the capture.")
        }

        if (googleConnected && wsClient != null) {
            val createdIds = JSONArray()
            val titles = mutableListOf<String>()
            var lastError = ""
            for (t in tasks) {
                val res = wsClient.tasksCreateTask(
                    taskListId = "@default",
                    title = t.title,
                    notes = t.notes,
                    dueIso = t.dueIso
                )
                if (res.success && res.value != null) {
                    createdIds.put(res.value.optString("id", ""))
                    titles.add(t.title)
                } else {
                    lastError = res.error
                }
            }
            if (titles.isNotEmpty()) {
                val msg = if (titles.size == 1) {
                    "Added '${titles.first()}' to Google Tasks."
                } else {
                    "Added ${titles.size} tasks to Google Tasks: ${titles.take(4).joinToString(", ")}${if (titles.size > 4) ", ..." else ""}."
                }
                return ToolExecutionOutput(
                    true,
                    msg,
                    JSONObject()
                        .put("provider", "google_tasks")
                        .put("count", titles.size)
                        .put("task_ids", createdIds)
                )
            }
            return ToolExecutionOutput(false, "Failed to add Google Tasks: $lastError")
        }

        val md = tasks.joinToString("\n") { t ->
            val due = t.dueIso.takeIf { it.isNotBlank() }?.let { " (due $it)" }.orEmpty()
            val note = t.notes.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
            "- [ ] ${t.title}$due$note"
        }
        val saved = saveLocalNote(
            title = extracted.summaryTitle.ifBlank { "Snapped Tasks" },
            contentMd = md,
            notebook = "Tasks",
            tags = listOf("snap-and-file", "tasks"),
            sources = sources
        )
        return ToolExecutionOutput(
            true,
            "Google Tasks isn't connected yet, so I saved ${tasks.size} task(s) as a checklist in J.A.R.V.I.S. Note '${saved.title}'.",
            JSONObject().put("provider", "local_note_fallback").put("note_id", saved.noteId).put("count", tasks.size)
        )
    }

    private suspend fun fileToDocs(
        wsClient: GoogleWorkspaceClient?,
        googleConnected: Boolean,
        extracted: SnapExtractionResult,
        targetName: String,
        sources: List<String>
    ): ToolExecutionOutput {
        val body = extracted.documentMarkdown.ifBlank { synthesizeFallbackMarkdown(extracted) }.trim()
        if (body.isBlank()) {
            return ToolExecutionOutput(false, "No readable text could be extracted for Google Docs.")
        }
        val docTitle = targetName.ifBlank { extracted.documentTitle.ifBlank { extracted.summaryTitle.ifBlank { GoogleDocsTool.inferDocTitleFromContent(body) } } }

        if (googleConnected && wsClient != null) {
            if (targetName.isNotBlank()) {
                val found = wsClient.driveFindFirstByNameAndMime(targetName, GoogleWorkspaceClient.MIME_GOOGLE_DOC)
                if (!found.success) return ToolExecutionOutput(false, found.error)
                val existing = found.value
                if (existing != null) {
                    val appRes = wsClient.docsAppendText(existing.id, body)
                    if (!appRes.success) return ToolExecutionOutput(false, appRes.error)
                    return ToolExecutionOutput(
                        true,
                        "Appended captured content to Google Doc '${existing.name}'.",
                        JSONObject()
                            .put("provider", "google_docs")
                            .put("document_id", existing.id)
                            .put("title", existing.name)
                            .put("url", "https://docs.google.com/document/d/${existing.id}/edit")
                    )
                }
            }
            val createRes = wsClient.docsCreateDocument(title = docTitle, initialContent = body)
            if (!createRes.success || createRes.value == null) return ToolExecutionOutput(false, createRes.error)
            val createdId = createRes.value.optString("document_id", "")
            val actualTitle = createRes.value.optString("title", docTitle).ifBlank { docTitle }
            return ToolExecutionOutput(
                true,
                "Created Google Doc '$actualTitle' with the captured content.",
                createRes.value.put("provider", "google_docs").put("auto_created", true).put("document_id", createdId)
            )
        }

        val saved = saveLocalNote(
            title = docTitle,
            contentMd = body,
            notebook = "Inbox",
            tags = listOf("snap-and-file", "document"),
            sources = sources
        )
        return ToolExecutionOutput(
            true,
            "Google Docs isn't connected yet, so I saved the captured content into J.A.R.V.I.S. Note '${saved.title}'.",
            JSONObject().put("provider", "local_note_fallback").put("note_id", saved.noteId)
        )
    }

    private fun fileToNote(
        extracted: SnapExtractionResult,
        targetName: String,
        sources: List<String>
    ): ToolExecutionOutput {
        val body = extracted.documentMarkdown.ifBlank { synthesizeFallbackMarkdown(extracted) }.trim()
        if (body.isBlank()) {
            return ToolExecutionOutput(false, "No readable content could be extracted to save as a note.")
        }
        val noteTitle = targetName.ifBlank { extracted.documentTitle.ifBlank { extracted.summaryTitle.ifBlank { "Snapped Note" } } }
        val saved = saveLocalNote(
            title = noteTitle,
            contentMd = body,
            notebook = "Inbox",
            tags = listOf("snap-and-file", extracted.detectedType.ifBlank { "capture" }),
            sources = sources
        )
        return ToolExecutionOutput(
            true,
            "Saved '${saved.title}' to J.A.R.V.I.S. Notes.",
            JSONObject()
                .put("provider", "jarvis_notes")
                .put("note_id", saved.noteId)
                .put("title", saved.title)
        )
    }

    private fun saveLocalNote(
        title: String,
        contentMd: String,
        notebook: String,
        tags: List<String>,
        sources: List<String>
    ): JarvisNote {
        val existing = store.findNoteByTitle(title)
        val noteToSave = if (existing != null) {
            existing.copy(
                contentMd = "${existing.contentMd.trimEnd()}\n\n$contentMd".trim(),
                sourceContext = "snap_and_file:${sources.joinToString("+")}"
            )
        } else {
            JarvisNote(
                noteId = "",
                title = title,
                notebook = notebook,
                tags = tags.distinct(),
                contentMd = contentMd,
                sourceContext = "snap_and_file:${sources.joinToString("+")}"
            )
        }
        val saved = store.upsertNote(noteToSave, triggerSync = true)
        notesManager?.refreshWindowForNote(
            note = saved,
            statusBanner = "Snap & File saved",
            openIfClosed = settingsProvider().notesAutoShowWindow
        )
        return saved
    }

    private suspend fun readClipboardText(): String {
        if (clipboardReaderOverride != null) {
            return clipboardReaderOverride.invoke().trim()
        }
        val ctx = context ?: return ""
        return withContext(Dispatchers.Main) {
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clip = cm?.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(ctx)?.toString()?.trim().orEmpty()
                } else ""
            }.getOrDefault("")
        }
    }

    companion object {
        private const val TAG = "SnapAndFileTool"
        private const val MAX_EVENTS_PER_SHOT = 8
        private const val MAX_SHEET_ROWS_PER_SHOT = 25
        private const val MAX_TASKS_PER_SHOT = 12

        val DEFAULT_EXPENSE_HEADERS: List<String> = listOf(
            "Date", "Merchant", "Category", "Amount", "Currency", "Notes"
        )

        private val CAMERA_ONLY_CUES = listOf(
            "camera", "kamera", "holding", "in my hand", "on my desk", "desk", "whiteboard",
            "tafel", "printed", "paper", "physical", "in front of me", "vor mir", "photo of"
        )

        private val SCREEN_ONLY_CUES = listOf(
            "on screen", "on my screen", "this screen", "this webpage", "this page", "this website",
            "this email", "this mail", "this chat", "this message", "screenshot",
            "auf dem bildschirm", "diese seite", "diese webseite", "diese mail", "diese nachricht"
        )

        private const val EXTRACTION_SYSTEM_PROMPT =
            "You are J.A.R.V.I.S. One-Shot Snap & File extraction engine. " +
                "Inspect the provided visual/text input (if both Phone Screen and Camera are provided, pick whichever shows the actual document/receipt/flyer/list and ignore blank surfaces or Jarvis UI). " +
                "Return ONLY valid raw JSON matching the requested schema with exact ISO dates/times and zero markdown commentary."

        fun resolveCapturePlan(source: String, instruction: String = ""): SnapCapturePlan {
            val s = source.trim().lowercase()
            return when (s) {
                "clipboard" -> SnapCapturePlan(captureScreen = false, captureCamera = false, useClipboard = true)
                "screen" -> SnapCapturePlan(captureScreen = true, captureCamera = false, useClipboard = false)
                "camera" -> SnapCapturePlan(captureScreen = false, captureCamera = true, useClipboard = false)
                "both" -> SnapCapturePlan(captureScreen = true, captureCamera = true, useClipboard = false)
                else -> {
                    val lower = instruction.trim().lowercase()
                    val wantsCameraOnly = CAMERA_ONLY_CUES.any { lower.contains(it) }
                    val wantsScreenOnly = SCREEN_ONLY_CUES.any { lower.contains(it) }
                    when {
                        wantsCameraOnly && !wantsScreenOnly ->
                            SnapCapturePlan(captureScreen = false, captureCamera = true, useClipboard = false)
                        wantsScreenOnly && !wantsCameraOnly ->
                            SnapCapturePlan(captureScreen = true, captureCamera = false, useClipboard = false)
                        else ->
                            SnapCapturePlan(captureScreen = true, captureCamera = true, useClipboard = false)
                    }
                }
            }
        }

        fun buildExtractionPrompt(
            now: ZonedDateTime,
            requestedDestination: String,
            targetName: String,
            instruction: String,
            capturedSources: List<String>,
            clipboardText: String = ""
        ): String {
            val dateStr = now.format(DateTimeFormatter.ISO_LOCAL_DATE)
            val dayOfWeek = now.dayOfWeek.name.lowercase(Locale.ROOT).replaceFirstChar { it.uppercase() }
            val tzId = runCatching { now.zone.id }.getOrDefault(ZoneId.systemDefault().id)
            return buildString {
                appendLine("Current local date: $dayOfWeek, $dateStr (timezone: $tzId).")
                appendLine("Captured sources: ${capturedSources.joinToString(", ")}.")
                appendLine("Requested destination: $requestedDestination (if 'auto', choose best of: calendar, sheets, tasks, docs, note).")
                if (targetName.isNotBlank()) appendLine("Target name/sheet/doc: $targetName")
                if (instruction.isNotBlank()) appendLine("User focus instruction: $instruction")
                if (clipboardText.isNotBlank()) {
                    appendLine()
                    appendLine("CLIPBOARD TEXT:")
                    appendLine(clipboardText.take(6_000))
                }
                appendLine()
                appendLine("Extract ALL relevant structured data and return ONLY a single JSON object with this exact shape:")
                appendLine(
                    """
                    {
                      "detected_type": "calendar_event|receipt_expense|tasks_list|document|note",
                      "destination": "calendar|sheets|tasks|docs|note",
                      "summary_title": "Concise title",
                      "events": [
                        {"summary": "...", "start_iso": "YYYY-MM-DD or YYYY-MM-DDTHH:MM:SS", "end_iso": "optional", "location": "optional", "description": "optional"}
                      ],
                      "sheet_headers": ["Date", "Merchant", "Category", "Amount", "Currency", "Notes"],
                      "sheet_rows": [
                        {"date": "YYYY-MM-DD", "merchant": "...", "category": "...", "amount": "12.50", "currency": "EUR", "notes": "...", "custom_row": ["..."]}
                      ],
                      "tasks": [
                        {"title": "...", "notes": "optional", "due_iso": "optional YYYY-MM-DD"}
                      ],
                      "document": {
                        "title": "Concise document/note title",
                        "markdown": "Clean structured Markdown content"
                      }
                    }
                    """.trimIndent()
                )
                appendLine("Rules:")
                appendLine("- Resolve relative dates ('tomorrow', 'Friday', 'next Monday') against $dayOfWeek, $dateStr.")
                appendLine("- For receipts/invoices, extract one summary row with exact total amount (decimal dot, e.g. '24.80') unless the user asked for itemized rows; default date to $dateStr if unreadable.")
                appendLine("- For timetables/schedules/flyers with multiple sessions, include each event in 'events'.")
                appendLine("- For bullet points/action items/homework, include each item in 'tasks'.")
                appendLine("- Always populate the array/object matching the chosen destination.")
            }
        }

        fun parseExtractionJson(raw: String): SnapExtractionResult? {
            val cleaned = stripJsonFences(raw)
            if (cleaned.isBlank()) return null
            val root = runCatching { JSONObject(cleaned) }.getOrNull() ?: return null

            val detectedType = root.optString("detected_type", "").trim().lowercase()
            val destination = root.optString("destination", "").trim().lowercase()
            val summaryTitle = root.optString("summary_title", "").trim()

            val events = mutableListOf<SnapCalendarEvent>()
            val evArr = root.optJSONArray("events")
            if (evArr != null) {
                for (i in 0 until evArr.length()) {
                    val o = evArr.optJSONObject(i) ?: continue
                    val summary = o.optString("summary", "").trim().ifBlank { o.optString("title", "").trim() }
                    val startIso = o.optString("start_iso", "").trim().ifBlank { o.optString("start", "").trim() }
                    if (summary.isBlank() || startIso.isBlank()) continue
                    events.add(
                        SnapCalendarEvent(
                            summary = summary,
                            startIso = startIso,
                            endIso = o.optString("end_iso", "").trim().ifBlank { o.optString("end", "").trim() },
                            location = o.optString("location", "").trim(),
                            description = o.optString("description", "").trim()
                        )
                    )
                }
            }

            val headers = mutableListOf<String>()
            val hArr = root.optJSONArray("sheet_headers")
            if (hArr != null) {
                for (i in 0 until hArr.length()) {
                    hArr.optString(i, "").trim().takeIf { it.isNotBlank() }?.let { headers.add(it) }
                }
            }

            val sheetRows = mutableListOf<SnapSheetRow>()
            val rArr = root.optJSONArray("sheet_rows")
            if (rArr != null) {
                for (i in 0 until rArr.length()) {
                    val item = rArr.opt(i)
                    when (item) {
                        is JSONObject -> {
                            val custom = mutableListOf<String>()
                            val cArr = item.optJSONArray("custom_row")
                            if (cArr != null) {
                                for (j in 0 until cArr.length()) custom.add(cArr.optString(j, "").trim())
                            }
                            val row = SnapSheetRow(
                                date = item.optString("date", "").trim(),
                                merchant = item.optString("merchant", "").trim()
                                    .ifBlank { item.optString("store", "").trim() }
                                    .ifBlank { item.optString("item", "").trim() },
                                category = item.optString("category", "").trim(),
                                amount = item.optString("amount", "").trim()
                                    .ifBlank { item.optString("total", "").trim() },
                                currency = item.optString("currency", "").trim(),
                                notes = item.optString("notes", "").trim(),
                                customRow = custom
                            )
                            if (row.merchant.isNotBlank() || row.amount.isNotBlank() || row.customRow.any { it.isNotBlank() }) {
                                sheetRows.add(row)
                            }
                        }
                        is JSONArray -> {
                            val vals = (0 until item.length()).map { item.optString(it, "").trim() }
                            if (vals.any { it.isNotBlank() }) {
                                sheetRows.add(SnapSheetRow(customRow = vals))
                            }
                        }
                    }
                }
            }

            val tasks = mutableListOf<SnapTaskItem>()
            val tArr = root.optJSONArray("tasks")
            if (tArr != null) {
                for (i in 0 until tArr.length()) {
                    val item = tArr.opt(i)
                    when (item) {
                        is JSONObject -> {
                            val title = item.optString("title", "").trim().ifBlank { item.optString("task", "").trim() }
                            if (title.isBlank()) continue
                            tasks.add(
                                SnapTaskItem(
                                    title = title,
                                    notes = item.optString("notes", "").trim(),
                                    dueIso = item.optString("due_iso", "").trim().ifBlank { item.optString("due", "").trim() }
                                )
                            )
                        }
                        is String -> {
                            val s = item.trim()
                            if (s.isNotBlank()) tasks.add(SnapTaskItem(title = s))
                        }
                    }
                }
            }

            val docObj = root.optJSONObject("document")
            val docTitle = docObj?.optString("title", "").orEmpty().trim()
            val docMd = docObj?.optString("markdown", "").orEmpty().trim()
                .ifBlank { docObj?.optString("content", "").orEmpty().trim() }
                .ifBlank { root.optString("markdown", "").trim() }

            if (events.isEmpty() && sheetRows.isEmpty() && tasks.isEmpty() && docMd.isBlank()) {
                return null
            }

            return SnapExtractionResult(
                detectedType = detectedType,
                destination = destination,
                summaryTitle = summaryTitle,
                events = events,
                sheetRows = sheetRows,
                sheetHeaders = headers,
                tasks = tasks,
                documentTitle = docTitle,
                documentMarkdown = docMd
            )
        }

        fun resolveDestination(requestedDestination: String, extracted: SnapExtractionResult): String {
            val req = requestedDestination.trim().lowercase()
            val valid = setOf("calendar", "sheets", "tasks", "docs", "note")
            if (req in valid) return req
            if (extracted.destination in valid) return extracted.destination
            return when (extracted.detectedType) {
                "calendar_event", "event", "timetable", "schedule" -> "calendar"
                "receipt_expense", "receipt", "expense", "invoice", "table" -> "sheets"
                "tasks_list", "tasks", "checklist", "todo" -> "tasks"
                "document", "doc" -> "docs"
                else -> when {
                    extracted.events.isNotEmpty() -> "calendar"
                    extracted.sheetRows.isNotEmpty() -> "sheets"
                    extracted.tasks.isNotEmpty() -> "tasks"
                    else -> "note"
                }
            }
        }

        /**
         * Maps a structured [SnapSheetRow] into the exact column order of an existing Google Sheet's
         * header row (supporting English & German headers like Date/Datum, Store/Laden, Total/Betrag).
         */
        fun alignRowToExistingHeaders(existingHeaders: List<String>, row: SnapSheetRow): List<String> {
            val hasNamedFields = row.date.isNotBlank() || row.merchant.isNotBlank() ||
                row.category.isNotBlank() || row.amount.isNotBlank() || row.currency.isNotBlank() || row.notes.isNotBlank()

            if (!hasNamedFields) {
                return row.customRow
            }
            if (existingHeaders.isEmpty()) {
                return row.customRow.takeIf { it.isNotEmpty() }
                    ?: listOf(row.date, row.merchant, row.category, row.amount, row.currency, row.notes)
            }

            var matchedAnySemantic = false
            val mapped = existingHeaders.map { rawH ->
                val h = rawH.trim().lowercase(Locale.ROOT)
                when {
                    h.contains("date") || h.contains("datum") || h.contains("tag") -> {
                        matchedAnySemantic = true; row.date
                    }
                    h.contains("merchant") || h.contains("store") || h.contains("vendor") ||
                        h.contains("shop") || h.contains("laden") || h.contains("geschäft") ||
                        h.contains("geschaeft") || h.contains("item") || h.contains("artikel") ||
                        h.contains("description") || h.contains("beschreibung") || h.contains("name") -> {
                        matchedAnySemantic = true; row.merchant
                    }
                    h.contains("category") || h.contains("kategorie") || h.contains("type") || h.contains("typ") -> {
                        matchedAnySemantic = true; row.category
                    }
                    h.contains("amount") || h.contains("total") || h.contains("price") || h.contains("cost") ||
                        h.contains("betrag") || h.contains("summe") || h.contains("preis") || h.contains("kosten") -> {
                        matchedAnySemantic = true; row.amount
                    }
                    h.contains("currency") || h.contains("währung") || h.contains("waehrung") -> {
                        matchedAnySemantic = true; row.currency
                    }
                    h.contains("note") || h.contains("notiz") || h.contains("detail") || h.contains("comment") || h.contains("kommentar") -> {
                        matchedAnySemantic = true; row.notes
                    }
                    else -> ""
                }
            }
            return if (matchedAnySemantic) {
                mapped
            } else {
                row.customRow.takeIf { it.isNotEmpty() }
                    ?: listOf(row.date, row.merchant, row.category, row.amount, row.currency, row.notes)
            }
        }

        private fun synthesizeFallbackMarkdown(extracted: SnapExtractionResult): String = buildString {
            if (extracted.events.isNotEmpty()) {
                extracted.events.forEach { ev ->
                    appendLine("- **${ev.summary}** (${ev.startIso}${ev.location.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()})")
                }
            }
            if (extracted.sheetRows.isNotEmpty()) {
                extracted.sheetRows.forEach { r ->
                    val line = listOf(r.date, r.merchant, r.category, r.amount, r.currency, r.notes)
                        .filter { it.isNotBlank() }
                        .joinToString(" | ")
                        .ifBlank { r.customRow.joinToString(" | ") }
                    if (line.isNotBlank()) appendLine("- $line")
                }
            }
            if (extracted.tasks.isNotEmpty()) {
                extracted.tasks.forEach { t -> appendLine("- [ ] ${t.title}") }
            }
        }.trim()

        internal fun stripJsonFences(raw: String): String {
            var s = raw.trim()
            if (s.startsWith("```")) {
                s = s.removePrefix("```json").removePrefix("```JSON").removePrefix("```").trim()
                if (s.endsWith("```")) s = s.removeSuffix("```").trim()
            }
            val start = s.indexOf('{')
            val end = s.lastIndexOf('}')
            return if (start >= 0 && end > start) s.substring(start, end + 1) else s
        }
    }
}
