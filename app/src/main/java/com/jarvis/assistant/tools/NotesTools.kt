package com.jarvis.assistant.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.JarvisNote
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.ModelRouteDecision
import com.jarvis.assistant.agent.ModelRouter
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.TaskKind
import com.jarvis.assistant.assist.NoteAdaptResult
import com.jarvis.assistant.assist.NotesManager
import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.device.CameraPeekHelper
import com.jarvis.assistant.services.JarvisAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Tool 1 (v6.2.0): Smart Notes Creation, One-Shot Screen/Camera/Clipboard/Conversation Capture,
 * and Semantic AI Adaptation (`take_note`).
 */
class TakeNoteTool(
    private val context: Context?,
    private val store: JarvisStore,
    private val notesManager: NotesManager,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val lastReplyProvider: () -> String = { "" },
    private val extraOverlayHider: (suspend (suspend () -> Pair<ByteArray?, String>) -> Pair<ByteArray?, String>)? = null,
    private val screenCaptureOverride: (suspend () -> Pair<ByteArray?, String>)? = null,
    private val cameraCaptureOverride: (suspend (lens: String) -> Pair<ByteArray?, String>)? = null,
    private val clipboardReaderOverride: (suspend () -> String)? = null,
    private val llmOverride: (suspend (decision: ModelRouteDecision, task: String, imagesJpeg: List<Pair<String, ByteArray>>, systemInstruction: String) -> String)? = null
) : JarvisTool {

    override val spec = ToolSpec(
        name = "take_note",
        description = "Create, append to, replace, or semantically AI-adapt persistent CRDT mesh-synced Markdown notes. Supports one-shot capture directly from 'text', 'screen' (hides overlays, screenshots & extracts/merges structured facts in one call), 'camera' (rear/front photo -> structured notes), 'clipboard', or 'last_reply' (saves your previous explanation). Use mode='adapt' to intelligently integrate new details into the right sections of an existing note without duplicating or losing unrelated checkboxes/content. Automatically opens or updates the live floating Note Studio window unless show_window=false.",
        params = listOf(
            ToolParam(
                name = "mode",
                type = "string",
                description = "How to write the note: 'auto' (default: smart create/append/adapt), 'append', 'adapt' (semantic AI merge into existing note), 'create' (force new note), or 'replace'.",
                required = false,
                enumValues = listOf("auto", "append", "adapt", "create", "replace")
            ),
            ToolParam(
                name = "source",
                type = "string",
                description = "Where to gather information from: 'text' (default), 'screen' (one-shot screenshot + Vision extraction), 'camera' (one-shot camera photo + Vision extraction), 'clipboard', or 'last_reply'.",
                required = false,
                enumValues = listOf("text", "screen", "camera", "clipboard", "last_reply")
            ),
            ToolParam(
                name = "content",
                type = "string",
                description = "Markdown/plain text to store, OR an optional focus instruction when source='screen'|'camera'|'clipboard'|'last_reply' (e.g. 'extract exam dates and formulas', 'only pricing details').",
                required = false
            ),
            ToolParam(
                name = "title",
                type = "string",
                description = "Note title to match an existing note or name a newly created note.",
                required = false
            ),
            ToolParam(
                name = "note_id",
                type = "string",
                description = "Optional explicit target note_id.",
                required = false
            ),
            ToolParam(
                name = "notebook",
                type = "string",
                description = "Optional notebook/folder name (default 'Inbox', e.g. 'Work', 'Study', 'Shopping', 'Ideas').",
                required = false
            ),
            ToolParam(
                name = "tags",
                type = "string",
                description = "Optional comma-separated or JSON array of tags (e.g. 'physics,exam,chapter3').",
                required = false
            ),
            ToolParam(
                name = "format_style",
                type = "string",
                description = "Formatting style for extracted or appended notes: 'bullets' (default), 'summary', 'checklist', 'study_notes', 'qa_flashcards', or 'table'.",
                required = false,
                enumValues = listOf("bullets", "summary", "checklist", "study_notes", "qa_flashcards", "table")
            ),
            ToolParam(
                name = "show_window",
                type = "boolean",
                description = "Whether to open/update the floating Note Studio window immediately (defaults to user setting notesAutoShowWindow).",
                required = false
            ),
            ToolParam(
                name = "camera",
                type = "string",
                description = "Camera lens when source='camera': 'back' (default) or 'front'.",
                required = false,
                enumValues = listOf("back", "front")
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val settings = settingsProvider()
        val rawMode = args.optString("mode", "auto").trim().lowercase().ifBlank { "auto" }
        val source = args.optString("source", "text").trim().lowercase().ifBlank { "text" }
        val contentArg = args.optString("content", "").trim()
        val titleArg = args.optString("title", "").trim()
        val noteIdArg = args.optString("note_id", "").trim()
        val notebookArg = args.optString("notebook", "").trim()
        val tagsArg: List<String> = when {
            args.has("tags") && !args.isNull("tags") -> NotesManager.normalizeTags(args.opt("tags"))
            else -> emptyList()
        }
        val formatStyle = args.optString("format_style", "bullets").trim().lowercase().ifBlank { "bullets" }
        val showWindow = if (args.has("show_window") && !args.isNull("show_window")) {
            args.optBoolean("show_window", settings.notesAutoShowWindow)
        } else {
            settings.notesAutoShowWindow
        }
        val cameraLens = CameraPeekHelper.normalizeLens(args.optString("camera", "back"))

        // 1. Resolve target existing note (unless mode == "create")
        val existingNote: JarvisNote? = if (rawMode == "create") {
            null
        } else {
            resolveTargetNote(
                noteIdArg = noteIdArg,
                titleArg = titleArg,
                allowFallbackToActive = rawMode in setOf("append", "adapt", "replace") || (titleArg.isBlank() && noteIdArg.isBlank())
            )
        }

        // 2. Determine effective mode
        val canUseAi = llmOverride != null || settings.geminiApiKey.isNotBlank()
        val effectiveMode = when (rawMode) {
            "create", "append", "adapt", "replace" -> {
                if (existingNote == null && rawMode != "create") "create" else rawMode
            }
            else -> {
                when {
                    existingNote == null -> "create"
                    canUseAi && (source == "screen" || source == "camera" || shouldAutoAdapt(existingNote, contentArg)) -> "adapt"
                    else -> "append"
                }
            }
        }

        // 3. Gather visual or textual input from source
        var capturedImage: Pair<String, ByteArray>? = null
        var gatheredText = contentArg
        var sourceLabel = source

        when (source) {
            "screen" -> {
                if (!canUseAi) {
                    return ToolExecutionOutput(false, "Gemini API key is required to extract notes from the live screen.")
                }
                prepareScreenForPilot()
                val captureBlock: suspend () -> Pair<ByteArray?, String> = {
                    notesManager.withTemporarilyHidden {
                        if (screenCaptureOverride != null) {
                            screenCaptureOverride.invoke()
                        } else {
                            val a11y = JarvisAccessibilityService.instance
                            if (a11y == null) {
                                null to "J.A.R.V.I.S. Accessibility Phone Pilot is offline. Enable it in Jarvis permissions to capture notes from the screen."
                            } else {
                                a11y.captureScreenJpeg(maxDimension = 1280, quality = 82)
                            }
                        }
                    }
                }
                val (jpeg, msg) = if (extraOverlayHider != null) {
                    extraOverlayHider.invoke(captureBlock)
                } else {
                    captureBlock()
                }
                if (jpeg == null || jpeg.isEmpty()) {
                    return ToolExecutionOutput(false, msg)
                }
                capturedImage = "Current phone screen screenshot" to jpeg
                val pkg = JarvisAccessibilityService.currentForegroundPackage.trim()
                sourceLabel = if (pkg.isNotBlank()) "screen:$pkg" else "screen"
            }

            "camera" -> {
                if (!canUseAi) {
                    return ToolExecutionOutput(false, "Gemini API key is required to extract notes from the camera.")
                }
                val (jpeg, msg) = if (cameraCaptureOverride != null) {
                    cameraCaptureOverride.invoke(cameraLens)
                } else if (context == null) {
                    null to "Camera context is unavailable."
                } else {
                    CameraPeekHelper.captureCameraJpeg(context, lens = cameraLens, maxDimension = 1280)
                }
                if (jpeg == null || jpeg.isEmpty()) {
                    return ToolExecutionOutput(false, msg)
                }
                capturedImage = "${if (cameraLens == "front") "Front" else "Rear"} camera photo" to jpeg
                sourceLabel = "camera:$cameraLens"
            }

            "clipboard" -> {
                val clipText = readClipboardText()
                if (clipText.isBlank()) {
                    return ToolExecutionOutput(
                        false,
                        "Clipboard is empty (or Android blocked background clipboard access). Copy text first or dictate the note content."
                    )
                }
                gatheredText = if (contentArg.isNotBlank()) {
                    "$contentArg\n\n$clipText"
                } else {
                    clipText
                }
                sourceLabel = "clipboard"
            }

            "last_reply" -> {
                val reply = lastReplyProvider().trim()
                if (reply.isBlank()) {
                    return ToolExecutionOutput(
                        false,
                        "No recent assistant reply is available yet to save into a note."
                    )
                }
                gatheredText = if (contentArg.isNotBlank()) {
                    "$contentArg\n\n$reply"
                } else {
                    reply
                }
                sourceLabel = "last_reply"
            }

            "text" -> {
                if (gatheredText.isBlank() && titleArg.isBlank()) {
                    return ToolExecutionOutput(
                        false,
                        "Provide 'content', a 'title' to create a blank note, or set source='screen'|'camera'|'clipboard'|'last_reply'."
                    )
                }
            }

            else -> {
                return ToolExecutionOutput(
                    false,
                    "Unknown note source '$source'. Use 'text', 'screen', 'camera', 'clipboard', or 'last_reply'."
                )
            }
        }

        // 4. Build updated note content (one-shot AI Vision extraction / semantic AI adaptation / deterministic Markdown)
        val existingBeforeEdit = existingNote
        var finalTitle = titleArg.ifBlank { existingBeforeEdit?.title.orEmpty() }
        var finalNotebook = notebookArg.ifBlank { existingBeforeEdit?.notebook.orEmpty() }.ifBlank { "Inbox" }
        var finalTags = mergeTagLists(existingBeforeEdit?.tags.orEmpty(), tagsArg)
        var finalContentMd: String
        var changeSummary: String
        var modelUsed = ""

        val needsAiCall = (capturedImage != null) ||
            (effectiveMode == "adapt" && existingBeforeEdit != null && canUseAi) ||
            (effectiveMode == "create" && canUseAi && source in setOf("last_reply", "clipboard") && formatStyle in setOf("summary", "study_notes", "qa_flashcards", "table"))

        if (needsAiCall) {
            val aiOutcome = runAiExtractOrAdapt(
                settings = settings,
                existingNote = if (effectiveMode == "create") null else existingBeforeEdit,
                effectiveMode = effectiveMode,
                source = source,
                instructionOrText = gatheredText,
                requestedTitle = titleArg,
                requestedNotebook = notebookArg,
                formatStyle = formatStyle,
                capturedImage = capturedImage
            )
            if (aiOutcome.error != null && capturedImage != null) {
                return ToolExecutionOutput(false, aiOutcome.error)
            }
            val adapted = aiOutcome.result
            modelUsed = aiOutcome.modelUsed
            if (adapted != null && adapted.contentMd.isNotBlank()) {
                finalTitle = titleArg.ifBlank { adapted.title ?: finalTitle }.ifBlank { inferDefaultTitle(gatheredText, source) }
                finalNotebook = notebookArg.ifBlank { adapted.notebook ?: finalNotebook }.ifBlank { "Inbox" }
                if (!adapted.tags.isNullOrEmpty()) {
                    finalTags = mergeTagLists(finalTags, adapted.tags)
                }
                finalContentMd = when {
                    effectiveMode == "append" && existingBeforeEdit != null ->
                        NotesManager.smartAppendMarkdown(existingBeforeEdit.contentMd, adapted.contentMd, formatStyle)
                    else -> adapted.contentMd
                }
                changeSummary = adapted.summary
            } else {
                // Graceful deterministic fallback when LLM returns unusable output for text/clipboard/last_reply
                finalTitle = finalTitle.ifBlank { inferDefaultTitle(gatheredText, source) }
                finalContentMd = applyDeterministicMarkdown(existingBeforeEdit, effectiveMode, gatheredText, formatStyle)
                changeSummary = defaultBannerFor(effectiveMode, source)
            }
        } else {
            finalTitle = finalTitle.ifBlank { inferDefaultTitle(gatheredText, source) }
            finalContentMd = applyDeterministicMarkdown(existingBeforeEdit, effectiveMode, gatheredText, formatStyle)
            changeSummary = defaultBannerFor(effectiveMode, source)
        }

        // 5. Push pre-edit Undo snapshot for existing notes & persist to CRDT SQLite store
        if (existingBeforeEdit != null) {
            notesManager.recordUndoSnapshot(existingBeforeEdit)
        }

        val noteToSave = if (existingBeforeEdit != null && effectiveMode != "create") {
            existingBeforeEdit.copy(
                title = finalTitle,
                notebook = finalNotebook,
                tags = finalTags,
                contentMd = finalContentMd,
                sourceContext = sourceLabel
            )
        } else {
            JarvisNote(
                noteId = noteIdArg,
                title = finalTitle,
                notebook = finalNotebook,
                tags = finalTags,
                contentMd = finalContentMd,
                sourceContext = sourceLabel
            )
        }

        val saved = store.upsertNote(noteToSave, triggerSync = true)

        // 6. Auto-open or update the live floating Note Studio window if enabled
        val winRes = notesManager.refreshWindowForNote(
            note = saved,
            statusBanner = changeSummary.take(48),
            openIfClosed = showWindow
        )

        val undoDepth = notesManager.undoDepth(saved.noteId)
        val verb = when (effectiveMode) {
            "create" -> "Created note"
            "adapt" -> "Adapted note"
            "replace" -> "Replaced note"
            else -> "Updated note"
        }
        val windowHint = if (showWindow && !notesManager.isHostAttached()) {
            " (Enable J.A.R.V.I.S. Accessibility Service or Draw over other apps to display the floating Note window.)"
        } else ""
        val spokenSummary = "$verb '${saved.title}' ($changeSummary).$windowHint"

        val data = JSONObject()
            .put("note_id", saved.noteId)
            .put("title", saved.title)
            .put("notebook", saved.notebook)
            .put("tags", JSONArray(saved.tags))
            .put("mode", effectiveMode)
            .put("source", source)
            .put("format_style", formatStyle)
            .put("summary", changeSummary)
            .put("window_shown", winRes.snapshot != null)
            .put("undo_depth", undoDepth)
            .put("char_count", saved.contentMd.length)
            .put("content_md", saved.contentMd)
        if (modelUsed.isNotBlank()) {
            data.put("model_used", modelUsed)
        }
        return ToolExecutionOutput(true, spokenSummary, data)
    }

    private data class AiNoteOutcome(
        val result: NoteAdaptResult? = null,
        val modelUsed: String = "",
        val error: String? = null
    )

    private suspend fun runAiExtractOrAdapt(
        settings: JarvisSettings,
        existingNote: JarvisNote?,
        effectiveMode: String,
        source: String,
        instructionOrText: String,
        requestedTitle: String,
        requestedNotebook: String,
        formatStyle: String,
        capturedImage: Pair<String, ByteArray>?
    ): AiNoteOutcome {
        val routeKind = if (capturedImage != null) TaskKind.DRAW else TaskKind.CHAT
        val routingPrompt = buildString {
            append(instructionOrText.take(240))
            if (existingNote != null) append(" adapt merge note")
        }.ifBlank { "extract concise structured note" }
        val decision = ModelRouter.route(
            text = routingPrompt,
            settings = settings,
            taskKind = routeKind,
            requestedComplexity = "simple"
        )
        val effectiveModel = if (capturedImage != null && decision.model.contains("flash-lite", ignoreCase = true)) {
            ModelRouter.route(routingPrompt, settings, TaskKind.DRAW, "simple")
        } else {
            decision
        }

        val isAdapt = existingNote != null && effectiveMode == "adapt"
        val systemInstruction = if (isAdapt) ADAPT_SYSTEM_PROMPT else EXTRACT_SYSTEM_PROMPT
        val taskPrompt = buildString {
            if (isAdapt && existingNote != null) {
                appendLine("OPERATION: Semantically adapt & merge new information into the existing Markdown note.")
                appendLine("EXISTING NOTE TITLE: ${existingNote.title}")
                appendLine("EXISTING NOTEBOOK: ${existingNote.notebook}")
                if (existingNote.tags.isNotEmpty()) appendLine("EXISTING TAGS: ${existingNote.tags.joinToString(", ")}")
                appendLine("EXISTING MARKDOWN CONTENT:")
                appendLine(existingNote.contentMd.ifBlank { "(empty)" })
                appendLine("---")
            } else {
                appendLine("OPERATION: Extract clean, structured Markdown notes.")
            }
            appendLine("SOURCE: $source")
            appendLine("FORMAT STYLE: $formatStyle")
            if (requestedTitle.isNotBlank()) appendLine("PREFERRED TITLE: $requestedTitle")
            if (requestedNotebook.isNotBlank()) appendLine("PREFERRED NOTEBOOK: $requestedNotebook")
            if (instructionOrText.isNotBlank()) {
                val label = if (capturedImage != null) "USER FOCUS / EXTRA CONTEXT" else "NEW INFORMATION TO INTEGRATE"
                appendLine("$label:")
                appendLine(instructionOrText)
            } else if (capturedImage != null) {
                appendLine("USER FOCUS: Extract the most useful key facts, numbers, dates, action items, or structured points from the image.")
            }
            appendLine()
            appendLine("Output ONLY strict JSON: {\"title\":\"...\",\"content_md\":\"...\",\"summary\":\"short 3-8 word change summary\",\"tags\":[\"tag1\",\"tag2\"]}")
        }

        val images = if (capturedImage != null) listOf(capturedImage) else emptyList()
        val rawResp = try {
            if (llmOverride != null) {
                llmOverride.invoke(effectiveModel, taskPrompt, images, systemInstruction)
            } else {
                GeminiLlmClient(
                    apiKey = settings.geminiApiKey,
                    model = effectiveModel.model,
                    thinkingLevel = effectiveModel.thinkingLevel
                ).deepThink(
                    task = taskPrompt,
                    imagesJpeg = images,
                    systemInstruction = systemInstruction,
                    maxOutputTokens = 4096,
                    temperature = 0.2,
                    responseMimeType = "application/json"
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            return AiNoteOutcome(
                modelUsed = effectiveModel.model,
                error = "Smart Notes AI extraction (${effectiveModel.model}) failed: ${err.message ?: "unknown error"}"
            )
        }

        val parsed = NotesManager.parseAdaptResponse(rawResp)
            ?: return AiNoteOutcome(
                modelUsed = effectiveModel.model,
                error = "Smart Notes AI (${effectiveModel.model}) returned an empty or unreadable note."
            )
        return AiNoteOutcome(result = parsed, modelUsed = effectiveModel.model)
    }

    private fun resolveTargetNote(
        noteIdArg: String,
        titleArg: String,
        allowFallbackToActive: Boolean
    ): JarvisNote? {
        if (noteIdArg.isNotBlank()) {
            store.getNote(noteIdArg)?.let { return it }
        }
        if (titleArg.isNotBlank()) {
            store.findNoteByTitle(titleArg, includeArchived = true)?.let { return it }
            // When user specified a new title explicitly, don't overwrite an unrelated active note
            return null
        }
        if (allowFallbackToActive) {
            notesManager.activeNoteId?.let { activeId ->
                store.getNote(activeId)?.let { return it }
            }
        }
        return null
    }

    private fun shouldAutoAdapt(existing: JarvisNote, newText: String): Boolean {
        val lineCount = existing.contentMd.lines().count { it.isNotBlank() }
        if (lineCount >= 3 || existing.contentMd.contains("##") || existing.contentMd.contains("- [")) {
            return true
        }
        val low = newText.lowercase()
        return low.contains("update") || low.contains("change") || low.contains("replace") ||
            low.contains("remove") || low.contains("reorganize") || low.contains("merge") ||
            low.contains("aktualisiere") || low.contains("ändere") || low.contains("aendere") ||
            low.contains("ergänze") || low.contains("ergaenze")
    }

    private fun applyDeterministicMarkdown(
        existing: JarvisNote?,
        effectiveMode: String,
        text: String,
        formatStyle: String
    ): String = when {
        effectiveMode == "replace" -> NotesManager.smartAppendMarkdown("", text, formatStyle)
        effectiveMode == "create" || existing == null -> NotesManager.smartAppendMarkdown("", text, formatStyle)
        else -> NotesManager.smartAppendMarkdown(existing.contentMd, text, formatStyle)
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

    private fun mergeTagLists(existing: List<String>, extra: List<String>): List<String> =
        NotesManager.normalizeTags(existing + extra)

    private fun inferDefaultTitle(text: String, source: String): String {
        val firstLine = text.lines()
            .map { it.trim().removePrefix("#").removePrefix("- [ ]").removePrefix("- [x]").removePrefix("-").trim() }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        if (firstLine.isNotBlank()) {
            val words = firstLine.split(Regex("\\s+")).take(6).joinToString(" ")
            return words.take(40).replaceFirstChar { it.uppercase() }
        }
        val stamp = SimpleDateFormat("MMM d HH:mm", Locale.getDefault()).format(Date())
        return when (source) {
            "screen" -> "Screen Notes · $stamp"
            "camera" -> "Camera Notes · $stamp"
            "clipboard" -> "Clipboard Note · $stamp"
            "last_reply" -> "J.A.R.V.I.S. Summary · $stamp"
            else -> "Quick Note · $stamp"
        }
    }

    private fun defaultBannerFor(mode: String, source: String): String = when (mode) {
        "create" -> when (source) {
            "screen" -> "Captured from screen"
            "camera" -> "Captured from camera"
            "clipboard" -> "Saved clipboard"
            "last_reply" -> "Saved last reply"
            else -> "Created note"
        }
        "replace" -> "Replaced note"
        "adapt" -> "Adapted note"
        else -> "Appended note"
    }

    companion object {
        private val EXTRACT_SYSTEM_PROMPT = """
            You are J.A.R.V.I.S. Smart Notes Architect (v6.2).
            Extract concise, high-signal, well-structured Markdown notes matching the user's language (English or German).
            RULES:
            - Match the requested format_style:
              * bullets: crisp categorized bullets with optional ## headings
              * summary: short executive summary + key takeaways
              * checklist: actionable '- [ ] ...' checklist items
              * study_notes: structured ## headings, key definitions (**bold**), formulas & takeaways
              * qa_flashcards: clear **Q:** / **A:** pairs
              * table: clean Markdown pipe table
            - Omit UI chrome, navigation bars, timestamps, and irrelevant clutter from screenshots.
            - Keep `summary` super crisp (3-8 words, e.g. 'Captured 4 key facts' or '3 checklist items added').
            - Output ONLY valid JSON: {"title":"...","content_md":"...","summary":"...","tags":["..."]}.
        """.trimIndent()

        private val ADAPT_SYSTEM_PROMPT = """
            You are J.A.R.V.I.S. Semantic Note Adaptation Engine (v6.2).
            You update an existing Markdown note by integrating new facts, edits, or captured screen/camera information cleanly.
            CRITICAL RULES:
            - Place new facts into the most appropriate existing ## sections (or create a crisp new section if distinct).
            - Deduplicate overlapping facts and update outdated numbers/dates in place when contradicted by newer info.
            - STRICTLY PRESERVE all unrelated sections, existing notes, and existing checkbox states ('- [x]' / '- [ ]') unless the user explicitly asks to change or remove them!
            - Match the existing note's language and formatting conventions.
            - Keep `summary` super crisp (3-8 words, e.g. 'Adapted: +3 facts in Budget').
            - Output ONLY valid JSON: {"title":"...","content_md":"...","summary":"...","tags":["..."]}.
        """.trimIndent()
    }
}

/**
 * Tool 2 (v6.2.0): Manage Persistent CRDT Smart Notes & Floating Note Studio Window (`manage_notes`).
 */
class ManageNotesTool(
    private val context: Context?,
    private val store: JarvisStore,
    private val notesManager: NotesManager
) : JarvisTool {

    override val spec = ToolSpec(
        name = "manage_notes",
        description = "Open, read, search, list, undo, redo, rename, pin/unpin, export Markdown, soft-delete, or close the floating Note Studio window for persistent CRDT mesh-synced Smart Notes.",
        params = listOf(
            ToolParam(
                name = "action",
                type = "string",
                description = "Note management action to execute.",
                required = true,
                enumValues = listOf("open", "read", "search", "list", "undo", "redo", "rename", "pin", "unpin", "export", "delete", "close_window")
            ),
            ToolParam(
                name = "note_id",
                type = "string",
                description = "Optional target note_id.",
                required = false
            ),
            ToolParam(
                name = "title",
                type = "string",
                description = "Optional note title to locate a note.",
                required = false
            ),
            ToolParam(
                name = "query",
                type = "string",
                description = "Search query for action='search' or fallback lookup.",
                required = false
            ),
            ToolParam(
                name = "notebook",
                type = "string",
                description = "Optional notebook filter for action='list' (e.g. 'Inbox', 'Study', 'Work').",
                required = false
            ),
            ToolParam(
                name = "new_title",
                type = "string",
                description = "Replacement title for action='rename'.",
                required = false
            ),
            ToolParam(
                name = "position",
                type = "string",
                description = "Optional screen anchor for action='open' ('top_right', 'top_left', 'bottom_right', 'bottom_left', 'center').",
                required = false,
                enumValues = listOf("top_right", "top_left", "top_center", "bottom_right", "bottom_left", "bottom_center", "center")
            ),
            ToolParam(
                name = "width",
                type = "number",
                description = "Optional floating window width in dp (220..560) for action='open'.",
                required = false
            ),
            ToolParam(
                name = "height",
                type = "number",
                description = "Optional floating window height in dp (220..760) for action='open'.",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val action = args.optString("action", "").trim().lowercase().replace('-', '_')
        val noteId = args.optString("note_id", "").trim()
        val title = args.optString("title", "").trim()
        val query = args.optString("query", "").trim()
        val notebook = args.optString("notebook", "").trim().takeIf { it.isNotEmpty() }
        val newTitle = args.optString("new_title", "").trim()
        val position = args.optString("position", "").trim().takeIf { it.isNotEmpty() }
        val widthDp = optVisualDouble(args, "width")?.roundToInt()
        val heightDp = optVisualDouble(args, "height")?.roundToInt()

        return when (action) {
            "open" -> {
                val target = resolveNote(noteId, title, query, fallbackLatest = true)
                    ?: return ToolExecutionOutput(false, "No matching note found to open.")
                val res = notesManager.openWindow(
                    noteId = target.noteId,
                    position = position,
                    widthDp = widthDp,
                    heightDp = heightDp
                )
                val data = noteToSummaryJson(target)
                    .put("action", "open")
                    .put("window_shown", res.snapshot != null)
                ToolExecutionOutput(res.ok, res.message, data)
            }

            "read" -> {
                val target = resolveNote(noteId, title, query, fallbackLatest = true)
                    ?: return ToolExecutionOutput(false, "No matching note found to read.")
                val tagPart = if (target.tags.isNotEmpty()) " | Tags: ${target.tags.joinToString(", ") { "#$it" }}" else ""
                val body = target.contentMd.ifBlank { "(empty note)" }
                val msg = "Note '${target.title}' [${target.notebook}$tagPart]:\n$body"
                val data = noteToSummaryJson(target)
                    .put("action", "read")
                    .put("content_md", target.contentMd)
                ToolExecutionOutput(true, msg, data)
            }

            "search" -> {
                val q = query.ifBlank { title }
                if (q.isBlank()) {
                    return ToolExecutionOutput(false, "Provide 'query' for manage_notes(action='search').")
                }
                val hits = store.searchNotes(q, includeArchived = false)
                val arr = JSONArray()
                hits.take(12).forEach { n ->
                    arr.put(noteToSummaryJson(n).put("snippet", n.contentMd.replace("\n", " ").take(140)))
                }
                val msg = if (hits.isEmpty()) {
                    "No notes matched '$q'."
                } else {
                    "Found ${hits.size} note(s) matching '$q':\n" +
                        hits.take(8).joinToString("\n") { n ->
                            val pin = if (n.pinned) "★ " else ""
                            "- $pin${n.title} [${n.notebook}] (${n.noteId}): ${n.contentMd.replace("\n", " ").take(80)}"
                        }
                }
                ToolExecutionOutput(true, msg, JSONObject().put("action", "search").put("count", hits.size).put("notes", arr))
            }

            "list" -> {
                val notes = store.listNotes(notebook = notebook, query = query.takeIf { it.isNotBlank() }, includeArchived = false)
                val arr = JSONArray()
                notes.take(25).forEach { n -> arr.put(noteToSummaryJson(n)) }
                val msg = if (notes.isEmpty()) {
                    if (notebook != null) "No notes found in notebook '$notebook'." else "You don't have any saved notes yet."
                } else {
                    "Saved notes (${notes.size}):\n" +
                        notes.take(15).joinToString("\n") { n ->
                            val pin = if (n.pinned) "★ " else ""
                            "- $pin${n.title} [${n.notebook}] (${n.noteId})"
                        }
                }
                ToolExecutionOutput(true, msg, JSONObject().put("action", "list").put("count", notes.size).put("notes", arr))
            }

            "undo" -> {
                val target = resolveNote(noteId, title, query, fallbackLatest = false)
                val res = notesManager.undo(target?.noteId)
                val data = JSONObject().put("action", "undo").put("ok", res.ok)
                res.note?.let { data.put("note_id", it.noteId).put("title", it.title) }
                ToolExecutionOutput(res.ok, res.message, data)
            }

            "redo" -> {
                val target = resolveNote(noteId, title, query, fallbackLatest = false)
                val res = notesManager.redo(target?.noteId)
                val data = JSONObject().put("action", "redo").put("ok", res.ok)
                res.note?.let { data.put("note_id", it.noteId).put("title", it.title) }
                ToolExecutionOutput(res.ok, res.message, data)
            }

            "rename" -> {
                if (newTitle.isBlank()) {
                    return ToolExecutionOutput(false, "Provide 'new_title' for manage_notes(action='rename').")
                }
                val target = resolveNote(noteId, title, query, fallbackLatest = false)
                    ?: return ToolExecutionOutput(false, "No matching note found to rename.")
                val res = notesManager.saveManualEdit(
                    noteId = target.noteId,
                    title = newTitle,
                    pushUndo = true,
                    statusBanner = "Renamed note"
                )
                val data = JSONObject()
                    .put("action", "rename")
                    .put("note_id", target.noteId)
                    .put("old_title", target.title)
                    .put("new_title", res.note?.title ?: newTitle)
                ToolExecutionOutput(res.ok, "Renamed '${target.title}' to '${res.note?.title ?: newTitle}'.", data)
            }

            "pin", "unpin" -> {
                val target = resolveNote(noteId, title, query, fallbackLatest = false)
                    ?: return ToolExecutionOutput(false, "No matching note found to $action.")
                val wantPinned = action == "pin"
                val saved = store.upsertNote(target.copy(pinned = wantPinned), triggerSync = true)
                notesManager.refreshWindowForNote(
                    saved,
                    statusBanner = if (wantPinned) "Pinned note" else "Unpinned note",
                    openIfClosed = false
                )
                val data = noteToSummaryJson(saved).put("action", action)
                ToolExecutionOutput(true, "${if (wantPinned) "Pinned" else "Unpinned"} note '${saved.title}'.", data)
            }

            "export" -> {
                val target = resolveNote(noteId, title, query, fallbackLatest = true)
                    ?: return ToolExecutionOutput(false, "No matching note found to export.")
                val exportedMd = formatExportMarkdown(target)
                var copied = false
                val ctx = context
                if (ctx != null) {
                    runCatching {
                        withContext(Dispatchers.Main) {
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText(target.title, exportedMd))
                            copied = true
                        }
                    }
                }
                val copyNote = if (copied) " and copied Markdown to clipboard" else ""
                val data = noteToSummaryJson(target)
                    .put("action", "export")
                    .put("markdown", exportedMd)
                    .put("copied_to_clipboard", copied)
                ToolExecutionOutput(true, "Exported '${target.title}' (${exportedMd.length} chars)$copyNote.", data)
            }

            "export_keep" -> {
                val target = resolveNote(noteId, title, query, fallbackLatest = true)
                    ?: return ToolExecutionOutput(false, "No matching note found to send to Google Keep.")
                val outcome = GoogleKeepShareHelper.exportNoteToKeep(context, target)
                val data = noteToSummaryJson(target)
                    .put("action", "export_keep")
                    .put("method", outcome.method)
                ToolExecutionOutput(outcome.success, outcome.message, data)
            }

            "delete" -> {
                val target = resolveNote(noteId, title, query, fallbackLatest = false)
                    ?: return ToolExecutionOutput(false, "No matching note found to delete.")
                val deleted = store.deleteNote(target.noteId, triggerSync = true)
                if (deleted && notesManager.activeNoteId == target.noteId) {
                    notesManager.closeWindow()
                }
                val data = JSONObject()
                    .put("action", "delete")
                    .put("note_id", target.noteId)
                    .put("title", target.title)
                    .put("deleted", deleted)
                ToolExecutionOutput(
                    deleted,
                    if (deleted) "Deleted note '${target.title}' (synced across mesh)." else "Could not delete '${target.title}'.",
                    data
                )
            }

            "close_window" -> {
                val closed = notesManager.closeWindow()
                val msg = if (closed) "Closed floating Note Studio window." else "No floating Note Studio window is open."
                ToolExecutionOutput(true, msg, JSONObject().put("action", "close_window").put("closed", closed))
            }

            else -> ToolExecutionOutput(
                false,
                "Unknown manage_notes action '$action'. Supported: open, read, search, list, undo, redo, rename, pin, unpin, export, delete, close_window."
            )
        }
    }

    private fun resolveNote(
        noteId: String,
        title: String,
        query: String,
        fallbackLatest: Boolean
    ): JarvisNote? {
        if (noteId.isNotBlank()) {
            store.getNote(noteId)?.let { return it }
        }
        if (title.isNotBlank()) {
            store.findNoteByTitle(title, includeArchived = true)?.let { return it }
        }
        if (query.isNotBlank()) {
            store.searchNotes(query, includeArchived = true).firstOrNull()?.let { return it }
        }
        notesManager.activeNoteId?.let { activeId ->
            store.getNote(activeId)?.let { return it }
        }
        return if (fallbackLatest) store.listNotes(includeArchived = false).firstOrNull() else null
    }

    private fun noteToSummaryJson(n: JarvisNote): JSONObject = JSONObject()
        .put("note_id", n.noteId)
        .put("title", n.title)
        .put("notebook", n.notebook)
        .put("tags", JSONArray(n.tags))
        .put("pinned", n.pinned)
        .put("archived", n.archived)
        .put("updated_at_ms", n.updatedAtMs)

    companion object {
        fun formatExportMarkdown(note: JarvisNote): String = buildString {
            appendLine("# ${note.title}")
            val metaParts = buildList {
                if (note.notebook.isNotBlank()) add("Notebook: ${note.notebook}")
                if (note.tags.isNotEmpty()) add("Tags: ${note.tags.joinToString(" ") { "#$it" }}")
            }
            if (metaParts.isNotEmpty()) {
                appendLine("> ${metaParts.joinToString(" · ")}")
                appendLine()
            }
            append(note.contentMd.trim())
        }.trim()
    }
}
