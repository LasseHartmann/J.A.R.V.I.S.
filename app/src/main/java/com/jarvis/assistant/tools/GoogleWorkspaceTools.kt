package com.jarvis.assistant.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.JarvisNote
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.ModelRouter
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.TaskKind
import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.device.InstalledAppsRepository
import com.jarvis.assistant.integrations.GoogleDriveNotesSync
import com.jarvis.assistant.integrations.GoogleWorkspaceClient
import com.jarvis.assistant.services.JarvisAccessibilityService
import com.jarvis.assistant.services.ScreenTreeSerializer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class KeepExportOutcome(
    val success: Boolean,
    val method: String, // "keep_app" | "web_clipboard" | "unavailable"
    val message: String
)

/**
 * Free Personal Google Keep Bridge: shares a J.A.R.V.I.S. note directly into the installed
 * Google Keep Android app (`com.google.android.keep`) via `ACTION_SEND`, with automatic fallback
 * to copying the note to clipboard and opening `https://keep.google.com`.
 */
object GoogleKeepShareHelper {
    const val KEEP_PACKAGE = "com.google.android.keep"
    const val KEEP_WEB_URL = "https://keep.google.com"

    suspend fun exportNoteToKeep(
        context: Context?,
        note: JarvisNote
    ): KeepExportOutcome {
        val body = buildString {
            if (note.notebook.isNotBlank() && !note.notebook.equals("Inbox", ignoreCase = true)) {
                appendLine("[${note.notebook}]")
            }
            if (note.tags.isNotEmpty()) {
                appendLine(note.tags.joinToString(" ") { "#$it" })
            }
            if (isNotEmpty()) appendLine()
            append(note.contentMd.trim())
        }.trim()
        return exportTextToKeep(context, title = note.title, body = body)
    }

    suspend fun exportTextToKeep(
        context: Context?,
        title: String,
        body: String
    ): KeepExportOutcome {
        val cleanTitle = title.trim().ifBlank { "J.A.R.V.I.S. Note" }
        val cleanBody = body.trim()
        if (context == null) {
            return KeepExportOutcome(
                success = false,
                method = "unavailable",
                message = "Android context is unavailable to launch Google Keep."
            )
        }
        val keepInstalled = runCatching {
            context.packageManager.getPackageInfo(KEEP_PACKAGE, 0)
            true
        }.getOrDefault(false)

        if (keepInstalled) {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                setPackage(KEEP_PACKAGE)
                putExtra(Intent.EXTRA_SUBJECT, cleanTitle)
                putExtra(Intent.EXTRA_TITLE, cleanTitle)
                putExtra(Intent.EXTRA_TEXT, cleanBody.ifBlank { cleanTitle })
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val launched = InstalledAppsRepository.startActivityWithBalFallback(context, sendIntent)
            if (launched) {
                return KeepExportOutcome(
                    success = true,
                    method = "keep_app",
                    message = "Opened '$cleanTitle' in Google Keep."
                )
            }
        }

        // Fallback: copy formatted note to clipboard and open keep.google.com
        val clipPayload = if (cleanBody.isNotBlank()) "$cleanTitle\n\n$cleanBody" else cleanTitle
        runCatching {
            withContext(Dispatchers.Main) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText(cleanTitle, clipPayload))
            }
        }
        val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse(KEEP_WEB_URL)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val openedWeb = InstalledAppsRepository.startActivityWithBalFallback(context, webIntent)
        return if (openedWeb) {
            KeepExportOutcome(
                success = true,
                method = "web_clipboard",
                message = "Google Keep app is not installed — copied '$cleanTitle' to clipboard and opened keep.google.com."
            )
        } else {
            KeepExportOutcome(
                success = true,
                method = "web_clipboard",
                message = "Copied '$cleanTitle' to clipboard for Google Keep ($KEEP_WEB_URL)."
            )
        }
    }
}

// =============================================================================
// 1. GOOGLE GMAIL
// =============================================================================

class GoogleGmailTool(
    private val clientProvider: () -> GoogleWorkspaceClient
) : JarvisTool {
    override val spec = ToolSpec(
        name = "google_gmail",
        description = "Read, search, draft, send, reply to, mark read, archive, or trash Gmail emails.",
        params = listOf(
            ToolParam(
                "action",
                "string",
                "Gmail action to perform.",
                required = true,
                enumValues = listOf("list", "search", "read", "draft", "send", "reply", "mark_read", "archive", "trash")
            ),
            ToolParam("query", "string", "Gmail search query (e.g. 'is:unread', 'from:alex', 'invoice').", required = false),
            ToolParam("message_id", "string", "Message ID for read, reply, mark_read, archive, or trash.", required = false),
            ToolParam("to", "string", "Recipient email address(es) for draft or send.", required = false),
            ToolParam("cc", "string", "Optional CC email address(es).", required = false),
            ToolParam("bcc", "string", "Optional BCC email address(es).", required = false),
            ToolParam("subject", "string", "Email subject for draft or send.", required = false),
            ToolParam("body", "string", "Plain-text email body for draft, send, or reply.", required = false),
            ToolParam("max_results", "integer", "Max emails to return for list/search (1-20, default 8).", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = clientProvider()
        val action = args.optString("action", "").trim().lowercase()
        val query = args.optString("query", "").trim()
        val messageId = args.optString("message_id", "").trim()
        val maxResults = args.optInt("max_results", 8).coerceIn(1, 20)

        return when (action) {
            "list", "search" -> {
                val effectiveQuery = if (action == "list" && query.isBlank()) "in:inbox" else query
                val res = client.gmailListMessages(query = effectiveQuery, maxResults = maxResults)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val items = res.value
                if (items.length() == 0) {
                    return ToolExecutionOutput(true, "No Gmail messages matched '$effectiveQuery'.", JSONObject().put("messages", items))
                }
                val summary = buildString {
                    appendLine("Gmail messages (${items.length()}):")
                    for (i in 0 until items.length()) {
                        val m = items.optJSONObject(i) ?: continue
                        val badge = if (m.optBoolean("unread")) "[UNREAD] " else ""
                        appendLine("- ${badge}${m.optString("subject")} | From: ${m.optString("from")} | id=${m.optString("id")}")
                    }
                }.trim()
                ToolExecutionOutput(true, summary, JSONObject().put("count", items.length()).put("messages", items))
            }

            "read" -> {
                val resolvedId = resolveMessageId(client, messageId, query, args.optString("subject", ""))
                    ?: return ToolExecutionOutput(
                        false,
                        if (query.isNotBlank()) "No Gmail message matched '$query'." else "Provide 'message_id' or 'query' to read an email."
                    )
                val res = client.gmailReadMessage(resolvedId)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val m = res.value
                val text = buildString {
                    appendLine("Subject: ${m.optString("subject")}")
                    appendLine("From: ${m.optString("from")}")
                    if (m.optString("to").isNotBlank()) appendLine("To: ${m.optString("to")}")
                    if (m.optString("date").isNotBlank()) appendLine("Date: ${m.optString("date")}")
                    appendLine()
                    append(m.optString("body").ifBlank { m.optString("snippet") })
                }.trim()
                ToolExecutionOutput(true, text, m)
            }

            "draft" -> {
                val to = args.optString("to", "").trim()
                val subject = args.optString("subject", "").trim()
                val body = args.optString("body", "").trim()
                if (to.isBlank() && subject.isBlank() && body.isBlank()) {
                    return ToolExecutionOutput(false, "Provide at least 'to', 'subject', or 'body' to create a Gmail draft.")
                }
                val res = client.gmailCreateDraft(
                    to = to,
                    subject = subject,
                    body = body,
                    cc = args.optString("cc", ""),
                    bcc = args.optString("bcc", "")
                )
                if (!res.success) return ToolExecutionOutput(false, res.error)
                val draftId = res.value?.optString("id").orEmpty()
                ToolExecutionOutput(true, "Saved Gmail draft '$subject' for $to.", JSONObject().put("draft_id", draftId))
            }

            "send" -> {
                val to = args.optString("to", "").trim()
                val subject = args.optString("subject", "").trim()
                val body = args.optString("body", "").trim()
                if (to.isBlank()) return ToolExecutionOutput(false, "Provide recipient 'to' address to send an email.")
                if (body.isBlank() && subject.isBlank()) return ToolExecutionOutput(false, "Provide 'subject' or 'body' to send an email.")
                val res = client.gmailSendMessage(
                    to = to,
                    subject = subject.ifBlank { "(No Subject)" },
                    body = body,
                    cc = args.optString("cc", ""),
                    bcc = args.optString("bcc", "")
                )
                if (!res.success) return ToolExecutionOutput(false, res.error)
                val sentId = res.value?.optString("id").orEmpty()
                ToolExecutionOutput(true, "Sent email '$subject' to $to.", JSONObject().put("message_id", sentId))
            }

            "reply" -> {
                val body = args.optString("body", "").trim()
                if (body.isBlank()) return ToolExecutionOutput(false, "Provide reply 'body' text.")
                val resolvedId = resolveMessageId(client, messageId, query, args.optString("subject", ""))
                    ?: return ToolExecutionOutput(
                        false,
                        if (query.isNotBlank()) "No Gmail message matched '$query'." else "Provide 'message_id' or 'query' to reply to."
                    )
                val res = client.gmailReplyMessage(messageId = resolvedId, body = body)
                if (!res.success) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Sent Gmail reply.", res.value)
            }

            "mark_read" -> {
                val resolvedId = resolveMessageId(client, messageId, query, args.optString("subject", ""))
                    ?: return ToolExecutionOutput(
                        false,
                        if (query.isNotBlank()) "No Gmail message matched '$query'." else "Provide 'message_id' or 'query' to mark as read."
                    )
                val res = client.gmailModifyLabels(resolvedId, removeLabels = listOf("UNREAD"))
                if (!res.success) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Marked Gmail message as read.", res.value)
            }

            "archive" -> {
                val resolvedId = resolveMessageId(client, messageId, query, args.optString("subject", ""))
                    ?: return ToolExecutionOutput(
                        false,
                        if (query.isNotBlank()) "No Gmail message matched '$query'." else "Provide 'message_id' or 'query' to archive."
                    )
                val res = client.gmailModifyLabels(resolvedId, removeLabels = listOf("INBOX"))
                if (!res.success) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Archived Gmail message.", res.value)
            }

            "trash" -> {
                val resolvedId = resolveMessageId(client, messageId, query, args.optString("subject", ""))
                    ?: return ToolExecutionOutput(
                        false,
                        if (query.isNotBlank()) "No Gmail message matched '$query'." else "Provide 'message_id' or 'query' to move to Trash."
                    )
                val res = client.gmailTrashMessage(resolvedId)
                if (!res.success) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Moved Gmail message to Trash.", res.value)
            }

            else -> ToolExecutionOutput(false, "Unknown google_gmail action '$action'.")
        }
    }

    private suspend fun resolveMessageId(
        client: GoogleWorkspaceClient,
        explicitId: String,
        query: String,
        subjectFallback: String
    ): String? {
        if (explicitId.isNotBlank()) return explicitId
        val lookup = query.trim().ifBlank { subjectFallback.trim() }
        if (lookup.isBlank()) return null
        val searchRes = client.gmailListMessages(query = lookup, maxResults = 1)
        val first = searchRes.value?.optJSONObject(0) ?: return null
        return first.optString("id", "").trim().takeIf { it.isNotBlank() }
    }
}

// =============================================================================
// 2. GOOGLE CALENDAR
// =============================================================================

class GoogleCalendarTool(
    private val clientProvider: () -> GoogleWorkspaceClient
) : JarvisTool {
    override val spec = ToolSpec(
        name = "google_calendar",
        description = "List calendars, view or search Google Calendar events, and create, update, or delete events.",
        params = listOf(
            ToolParam(
                "action",
                "string",
                "Calendar action to perform.",
                required = true,
                enumValues = listOf("list_calendars", "list_events", "search", "create_event", "update_event", "delete_event")
            ),
            ToolParam("calendar_id", "string", "Calendar ID (default 'primary').", required = false),
            ToolParam("event_id", "string", "Event ID for update_event or delete_event.", required = false),
            ToolParam("summary", "string", "Event title for create_event or update_event.", required = false),
            ToolParam("start_iso", "string", "Start time ISO-8601 (e.g. '2026-05-10T14:00:00+02:00' or '2026-05-10').", required = false),
            ToolParam("end_iso", "string", "End time ISO-8601 (e.g. '2026-05-10T15:00:00+02:00' or '2026-05-11').", required = false),
            ToolParam("time_min", "string", "Optional range start ISO-8601 for list_events.", required = false),
            ToolParam("time_max", "string", "Optional range end ISO-8601 for list_events.", required = false),
            ToolParam("query", "string", "Search query for action='search'.", required = false),
            ToolParam("description", "string", "Optional event description.", required = false),
            ToolParam("location", "string", "Optional event location.", required = false),
            ToolParam("attendees", "string", "Optional comma-separated attendee email addresses.", required = false),
            ToolParam("max_results", "integer", "Max events to return (default 15).", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = clientProvider()
        val action = args.optString("action", "").trim().lowercase()
        val calendarId = args.optString("calendar_id", "primary").trim().ifBlank { "primary" }

        return when (action) {
            "list_calendars" -> {
                val res = client.calendarListCalendars()
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val items = res.value
                val lines = buildString {
                    appendLine("Google Calendars (${items.length()}):")
                    for (i in 0 until items.length()) {
                        val c = items.optJSONObject(i) ?: continue
                        val primaryTag = if (c.optBoolean("primary")) " [Primary]" else ""
                        appendLine("- ${c.optString("summary")}$primaryTag (id=${c.optString("id")})")
                    }
                }.trim()
                ToolExecutionOutput(true, lines, JSONObject().put("calendars", items))
            }

            "list_events", "search" -> {
                val timeMin = args.optString("time_min", "").trim().ifBlank {
                    if (action == "list_events") java.time.Instant.now().toString() else ""
                }
                val timeMax = args.optString("time_max", "").trim()
                val query = args.optString("query", "").trim()
                val maxResults = args.optInt("max_results", 15).coerceIn(1, 50)
                val res = client.calendarListEvents(
                    calendarId = calendarId,
                    timeMinIso = timeMin,
                    timeMaxIso = timeMax,
                    query = query,
                    maxResults = maxResults
                )
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val events = res.value
                if (events.length() == 0) {
                    return ToolExecutionOutput(true, "No matching Google Calendar events found.", JSONObject().put("events", events))
                }
                val lines = buildString {
                    appendLine("Google Calendar events (${events.length()}):")
                    for (i in 0 until events.length()) {
                        val e = events.optJSONObject(i) ?: continue
                        val loc = e.optString("location").takeIf { it.isNotBlank() }?.let { " @ $it" }.orEmpty()
                        appendLine("- ${e.optString("summary")} | ${e.optString("start")} -> ${e.optString("end")}$loc (id=${e.optString("id")})")
                    }
                }.trim()
                ToolExecutionOutput(true, lines, JSONObject().put("count", events.length()).put("events", events))
            }

            "create_event" -> {
                val summary = args.optString("summary", "").trim()
                val startIso = args.optString("start_iso", "").trim()
                val endIso = args.optString("end_iso", "").trim()
                if (summary.isBlank() || startIso.isBlank()) {
                    return ToolExecutionOutput(false, "Provide 'summary' and 'start_iso' to create an event (end_iso defaults to +1 hour).")
                }
                val attendees = args.optString("attendees", "")
                    .split(',', ';')
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                val res = client.calendarCreateEvent(
                    calendarId = calendarId,
                    summary = summary,
                    startIso = startIso,
                    endIso = endIso,
                    description = args.optString("description", ""),
                    location = args.optString("location", ""),
                    attendees = attendees
                )
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(
                    true,
                    "Created Google Calendar event '$summary' ($startIso).",
                    JSONObject()
                        .put("event_id", res.value.optString("id"))
                        .put("summary", summary)
                        .put("html_link", res.value.optString("htmlLink"))
                )
            }

            "update_event" -> {
                val rawEventId = args.optString("event_id", "").trim()
                val lookup = args.optString("query", "").trim().ifBlank { args.optString("summary", "").trim() }
                val eventId = resolveCalendarEventId(client, calendarId, rawEventId, lookup)
                    ?: return ToolExecutionOutput(
                        false,
                        if (lookup.isNotBlank()) "No Google Calendar event matched '$lookup'." else "Provide 'event_id' or 'query'/'summary' to update an event."
                    )
                val res = client.calendarUpdateEvent(
                    calendarId = calendarId,
                    eventId = eventId,
                    summary = args.optString("summary", ""),
                    startIso = args.optString("start_iso", ""),
                    endIso = args.optString("end_iso", ""),
                    description = args.optString("description", ""),
                    location = args.optString("location", "")
                )
                if (!res.success) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Updated Google Calendar event '$eventId'.", res.value)
            }

            "delete_event" -> {
                val rawEventId = args.optString("event_id", "").trim()
                val lookup = args.optString("query", "").trim().ifBlank { args.optString("summary", "").trim() }
                val eventId = resolveCalendarEventId(client, calendarId, rawEventId, lookup)
                    ?: return ToolExecutionOutput(
                        false,
                        if (lookup.isNotBlank()) "No Google Calendar event matched '$lookup'." else "Provide 'event_id' or 'query'/'summary' to delete an event."
                    )
                val res = client.calendarDeleteEvent(calendarId = calendarId, eventId = eventId)
                if (!res.success) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Deleted Google Calendar event '$eventId'.")
            }

            else -> ToolExecutionOutput(false, "Unknown google_calendar action '$action'.")
        }
    }

    private suspend fun resolveCalendarEventId(
        client: GoogleWorkspaceClient,
        calendarId: String,
        explicitId: String,
        lookup: String
    ): String? {
        if (explicitId.isNotBlank()) return explicitId
        if (lookup.isBlank()) return null
        val res = client.calendarListEvents(calendarId = calendarId, query = lookup, maxResults = 5)
        val events = res.value ?: return null
        var fallbackId: String? = null
        for (i in 0 until events.length()) {
            val e = events.optJSONObject(i) ?: continue
            val id = e.optString("id", "").trim()
            if (id.isBlank()) continue
            if (fallbackId == null) fallbackId = id
            if (e.optString("summary", "").equals(lookup, ignoreCase = true)) {
                return id
            }
        }
        return fallbackId
    }
}

// =============================================================================
// 3. GOOGLE DRIVE (+ BIDIRECTIONAL NOTES SYNC)
// =============================================================================

class GoogleDriveTool(
    private val clientProvider: () -> GoogleWorkspaceClient,
    private val notesSyncProvider: () -> GoogleDriveNotesSync? = { null }
) : JarvisTool {
    override val spec = ToolSpec(
        name = "google_drive",
        description = "List, search, read, create, update, or trash files/folders on Google Drive, or run bidirectional Smart Notes sync with the 'J.A.R.V.I.S. Notes' Drive folder.",
        params = listOf(
            ToolParam(
                "action",
                "string",
                "Google Drive action to execute.",
                required = true,
                enumValues = listOf("list", "search", "read_file", "create_folder", "create_file", "update_file", "trash_file", "sync_notes")
            ),
            ToolParam("query", "string", "File name keyword or Drive query for action='search'.", required = false),
            ToolParam("file_id", "string", "Drive file ID for read_file, update_file, or trash_file.", required = false),
            ToolParam("folder_id", "string", "Optional parent folder ID for list, create_folder, or create_file.", required = false),
            ToolParam("name", "string", "File or folder name for create_folder, create_file, or update_file.", required = false),
            ToolParam("content", "string", "Text/Markdown content for create_file or update_file.", required = false),
            ToolParam("mime_type", "string", "Optional MIME type (default 'text/plain' or 'text/markdown').", required = false),
            ToolParam("max_results", "integer", "Max files to return (default 20).", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = clientProvider()
        val action = args.optString("action", "").trim().lowercase()

        return when (action) {
            "sync_notes" -> {
                val syncer = notesSyncProvider()
                    ?: return ToolExecutionOutput(false, "Google Drive Notes Sync service is unavailable.")
                val report = syncer.syncBidirectional()
                ToolExecutionOutput(
                    report.success,
                    report.message,
                    JSONObject()
                        .put("folder_id", report.folderId)
                        .put("pushed", report.pushedCount)
                        .put("pulled", report.pulledCount)
                        .put("trashed", report.trashedCount)
                        .put("unchanged", report.skippedCount)
                )
            }

            "list", "search" -> {
                val qRaw = args.optString("query", "").trim()
                val folderId = args.optString("folder_id", "").trim()
                val maxResults = args.optInt("max_results", 20).coerceIn(1, 50)
                val driveQuery = if (action == "search" && qRaw.isNotBlank()) {
                    if (qRaw.contains("=") || qRaw.contains(" contains ")) qRaw
                    else "name contains '${GoogleWorkspaceClient.escapeDriveQuery(qRaw)}' or fullText contains '${GoogleWorkspaceClient.escapeDriveQuery(qRaw)}'"
                } else ""
                val res = client.driveListFiles(query = driveQuery, folderId = folderId, maxResults = maxResults)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val files = res.value
                val arr = JSONArray()
                files.forEach { f ->
                    arr.put(
                        JSONObject()
                            .put("id", f.id)
                            .put("name", f.name)
                            .put("mime_type", f.mimeType)
                            .put("modified_time", f.modifiedTimeIso)
                            .put("web_view_link", f.webViewLink)
                    )
                }
                if (files.isEmpty()) {
                    return ToolExecutionOutput(true, "No matching files found in Google Drive.", JSONObject().put("files", arr))
                }
                val summary = buildString {
                    appendLine("Google Drive files (${files.size}):")
                    files.forEach { f ->
                        appendLine("- ${f.name} (${f.mimeType.substringAfterLast('.')}) | id=${f.id}")
                    }
                }.trim()
                ToolExecutionOutput(true, summary, JSONObject().put("count", files.size).put("files", arr))
            }

            "read_file" -> {
                val fileId = args.optString("file_id", "").trim()
                if (fileId.isBlank()) return ToolExecutionOutput(false, "Provide 'file_id' to read a Drive file.")
                val res = client.driveReadFileText(fileId, args.optString("mime_type", ""))
                if (!res.success) return ToolExecutionOutput(false, res.error)
                val text = res.value.orEmpty().take(10_000)
                ToolExecutionOutput(true, text.ifBlank { "(Empty file)" }, JSONObject().put("file_id", fileId).put("content", text))
            }

            "create_folder" -> {
                val name = args.optString("name", "").trim()
                if (name.isBlank()) return ToolExecutionOutput(false, "Provide folder 'name'.")
                val res = client.driveCreateFolder(name = name, parentId = args.optString("folder_id", ""))
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val f = res.value
                ToolExecutionOutput(
                    true,
                    "Created Google Drive folder '${f.name}' (id=${f.id}).",
                    JSONObject().put("id", f.id).put("name", f.name).put("web_view_link", f.webViewLink)
                )
            }

            "create_file" -> {
                val name = args.optString("name", "").trim()
                if (name.isBlank()) return ToolExecutionOutput(false, "Provide file 'name'.")
                val content = args.optString("content", "")
                val mime = args.optString("mime_type", "").trim().ifBlank {
                    if (name.endsWith(".md", ignoreCase = true)) "text/markdown" else "text/plain"
                }
                val res = client.driveCreateFile(
                    name = name,
                    content = content,
                    mimeType = mime,
                    parentId = args.optString("folder_id", "")
                )
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val f = res.value
                ToolExecutionOutput(
                    true,
                    "Created Google Drive file '${f.name}' (id=${f.id}).",
                    JSONObject().put("id", f.id).put("name", f.name).put("web_view_link", f.webViewLink)
                )
            }

            "update_file" -> {
                val fileId = args.optString("file_id", "").trim()
                if (fileId.isBlank()) return ToolExecutionOutput(false, "Provide 'file_id' to update.")
                val content = args.optString("content", "")
                val mime = args.optString("mime_type", "text/plain").trim().ifBlank { "text/plain" }
                val res = client.driveUpdateFile(
                    fileId = fileId,
                    content = content,
                    mimeType = mime,
                    newName = args.optString("name", "")
                )
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val f = res.value
                ToolExecutionOutput(true, "Updated Google Drive file '${f.name}'.", JSONObject().put("id", f.id).put("name", f.name))
            }

            "trash_file" -> {
                val fileId = args.optString("file_id", "").trim()
                if (fileId.isBlank()) return ToolExecutionOutput(false, "Provide 'file_id' to move to Trash.")
                val res = client.driveTrashFile(fileId)
                if (!res.success) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Moved Google Drive file '$fileId' to Trash.")
            }

            else -> ToolExecutionOutput(false, "Unknown google_drive action '$action'.")
        }
    }
}

// =============================================================================
// 4. GOOGLE DOCS
// =============================================================================

class GoogleDocsTool(
    private val clientProvider: () -> GoogleWorkspaceClient,
    private val context: Context? = null,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val screenCaptureOverride: (suspend () -> Pair<ByteArray?, String>)? = null,
    private val screenTextFallbackOverride: (suspend () -> String)? = null,
    private val clipboardReaderOverride: (suspend () -> String)? = null,
    private val llmVisionOverride: (suspend (task: String, jpeg: ByteArray) -> String)? = null
) : JarvisTool {
    override val spec = ToolSpec(
        name = "google_docs",
        description = "List, read, create, or append text to Google Docs documents directly via API. Supports natural 'title' lookup (auto-creates on append if not found) and one-shot source='screen' or 'clipboard' capture.",
        params = listOf(
            ToolParam("action", "string", "Docs action to perform.", required = true, enumValues = listOf("list", "read", "create", "append")),
            ToolParam("document_id", "string", "Optional Google Doc ID for read or append (omit to look up or auto-create by title).", required = false),
            ToolParam("title", "string", "Google Doc title for create, or natural title lookup for read/append.", required = false),
            ToolParam("content", "string", "Text content for create or append (or optional focus instruction when source='screen').", required = false),
            ToolParam("source", "string", "Where to gather content from: 'text' (default), 'screen' (captures screen & extracts text in 1 call), or 'clipboard'.", required = false, enumValues = listOf("text", "screen", "clipboard")),
            ToolParam("max_results", "integer", "Max documents to list for action='list' (default 15).", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = clientProvider()
        val action = args.optString("action", "").trim().lowercase()
        val docId = args.optString("document_id", "").trim()
        val titleArg = args.optString("title", "").trim()
        val contentArg = args.optString("content", "").trim()
        val source = args.optString("source", "text").trim().lowercase().ifBlank { "text" }

        return when (action) {
            "list" -> {
                val maxResults = args.optInt("max_results", 15).coerceIn(1, 50)
                val res = client.driveListFiles(
                    query = "mimeType = '${GoogleWorkspaceClient.MIME_GOOGLE_DOC}'",
                    maxResults = maxResults
                )
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val docs = res.value
                val arr = JSONArray()
                docs.forEach { d ->
                    arr.put(
                        JSONObject()
                            .put("document_id", d.id)
                            .put("title", d.name)
                            .put("modified_time", d.modifiedTimeIso)
                            .put("url", d.webViewLink.ifBlank { "https://docs.google.com/document/d/${d.id}/edit" })
                    )
                }
                if (docs.isEmpty()) {
                    return ToolExecutionOutput(true, "No Google Docs found in your Drive yet.", JSONObject().put("documents", arr))
                }
                val summary = buildString {
                    appendLine("Google Docs (${docs.size}):")
                    docs.forEach { d -> appendLine("- ${d.name} (id=${d.id})") }
                }.trim()
                ToolExecutionOutput(true, summary, JSONObject().put("count", docs.size).put("documents", arr))
            }

            "read" -> {
                var targetId = docId
                if (targetId.isBlank() && titleArg.isNotBlank()) {
                    val found = client.driveFindFirstByNameAndMime(titleArg, GoogleWorkspaceClient.MIME_GOOGLE_DOC)
                    if (!found.success) return ToolExecutionOutput(false, found.error)
                    targetId = found.value?.id.orEmpty()
                    if (targetId.isBlank()) {
                        return ToolExecutionOutput(false, "No Google Doc found matching '$titleArg'.")
                    }
                }
                if (targetId.isBlank()) {
                    return ToolExecutionOutput(false, "Provide 'document_id' or 'title' to read a Google Doc.")
                }
                val res = client.docsReadDocument(targetId)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val title = res.value.optString("title", "Untitled")
                val text = res.value.optString("text", "")
                ToolExecutionOutput(true, "Google Doc '$title':\n${text.ifBlank { "(empty)" }}", res.value)
            }

            "create" -> {
                val resolvedContent = resolveContentFromSource(source, contentArg)
                if (resolvedContent.isFailure) {
                    return ToolExecutionOutput(false, resolvedContent.exceptionOrNull()?.message ?: "Failed to gather content.")
                }
                val finalContent = resolvedContent.getOrDefault("")
                val title = titleArg.ifBlank { inferDocTitleFromContent(finalContent) }
                val res = client.docsCreateDocument(title = title, initialContent = finalContent)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val createdTitle = res.value.optString("title", title)
                ToolExecutionOutput(
                    true,
                    "Created Google Doc '$createdTitle' (id=${res.value.optString("document_id")}).",
                    res.value
                )
            }

            "append" -> {
                val resolvedContent = resolveContentFromSource(source, contentArg)
                if (resolvedContent.isFailure) {
                    return ToolExecutionOutput(false, resolvedContent.exceptionOrNull()?.message ?: "Failed to gather content.")
                }
                val finalContent = resolvedContent.getOrDefault("").trim()
                if (finalContent.isBlank()) {
                    return ToolExecutionOutput(false, "Provide 'content' (or set source='screen'|'clipboard') to add to a Google Doc.")
                }

                // 1. Explicit document_id
                if (docId.isNotBlank()) {
                    val res = client.docsAppendText(docId, finalContent)
                    if (!res.success) return ToolExecutionOutput(false, res.error)
                    val title = res.value?.optString("title").orEmpty().ifBlank { docId }
                    return ToolExecutionOutput(
                        true,
                        "Appended text to Google Doc '$title'.",
                        res.value ?: JSONObject().put("document_id", docId)
                    )
                }

                // 2. Title lookup -> append if found, else auto-create new doc with that title
                if (titleArg.isNotBlank()) {
                    val found = client.driveFindFirstByNameAndMime(titleArg, GoogleWorkspaceClient.MIME_GOOGLE_DOC)
                    if (!found.success) return ToolExecutionOutput(false, found.error)
                    val existing = found.value
                    return if (existing != null) {
                        val res = client.docsAppendText(existing.id, finalContent)
                        if (!res.success) return ToolExecutionOutput(false, res.error)
                        ToolExecutionOutput(
                            true,
                            "Appended text to Google Doc '${existing.name}'.",
                            res.value ?: JSONObject()
                                .put("document_id", existing.id)
                                .put("title", existing.name)
                                .put("url", "https://docs.google.com/document/d/${existing.id}/edit")
                        )
                    } else {
                        val createRes = client.docsCreateDocument(title = titleArg, initialContent = finalContent)
                        if (!createRes.success || createRes.value == null) return ToolExecutionOutput(false, createRes.error)
                        ToolExecutionOutput(
                            true,
                            "Created Google Doc '$titleArg' and added your text.",
                            createRes.value.put("auto_created", true)
                        )
                    }
                }

                // 3. Neither document_id nor title -> auto-create cleanly titled doc from content snippet
                val autoTitle = inferDocTitleFromContent(finalContent)
                val createRes = client.docsCreateDocument(title = autoTitle, initialContent = finalContent)
                if (!createRes.success || createRes.value == null) return ToolExecutionOutput(false, createRes.error)
                ToolExecutionOutput(
                    true,
                    "Created Google Doc '$autoTitle' and added your text.",
                    createRes.value.put("auto_created", true)
                )
            }

            else -> ToolExecutionOutput(false, "Unknown google_docs action '$action'.")
        }
    }

    private suspend fun resolveContentFromSource(source: String, contentArg: String): Result<String> {
        return when (source) {
            "text", "" -> Result.success(contentArg)

            "clipboard" -> {
                val clipText = readClipboardText()
                if (clipText.isBlank()) {
                    Result.failure(IllegalStateException("Clipboard is empty (or Android blocked background clipboard access). Copy text first or pass content directly."))
                } else {
                    val combined = if (contentArg.isNotBlank()) "$contentArg\n\n$clipText" else clipText
                    Result.success(combined)
                }
            }

            "screen" -> extractScreenContentForDocs(focusHint = contentArg)

            else -> Result.failure(IllegalStateException("Unknown source '$source'. Use 'text', 'screen', or 'clipboard'."))
        }
    }

    private suspend fun extractScreenContentForDocs(focusHint: String): Result<String> {
        prepareScreenForPilot()
        val settings = settingsProvider()
        val (jpeg, captureMsg) = if (screenCaptureOverride != null) {
            screenCaptureOverride.invoke()
        } else {
            val a11y = JarvisAccessibilityService.instance
            if (a11y == null) {
                null to "Accessibility service offline"
            } else {
                a11y.captureScreenJpeg(maxDimension = 1280, quality = 82)
            }
        }

        if (jpeg != null && jpeg.isNotEmpty() && (llmVisionOverride != null || settings.geminiApiKey.isNotBlank())) {
            val task = buildString {
                appendLine("Extract the highlighted, selected, or main visible text/content from this Android screen so it can be inserted directly into a Google Doc.")
                if (focusHint.isNotBlank()) {
                    appendLine("User focus instruction: $focusHint")
                }
                appendLine("Return ONLY the clean extracted text (preserving paragraphs, headings, or bullet lists). Do NOT add conversational intro or outro.")
            }
            val extracted = try {
                if (llmVisionOverride != null) {
                    llmVisionOverride.invoke(task, jpeg).trim()
                } else {
                    val decision = ModelRouter.route(
                        text = focusHint.ifBlank { "extract screen text for google docs" },
                        settings = settings,
                        taskKind = TaskKind.DRAW,
                        requestedComplexity = "simple"
                    )
                    GeminiLlmClient(
                        apiKey = settings.geminiApiKey,
                        model = decision.model,
                        thinkingLevel = decision.thinkingLevel
                    ).deepThink(
                        task = task,
                        imagesJpeg = listOf("Current Android screen" to jpeg),
                        systemInstruction = "You extract clean plain text from screenshots for insertion into Google Docs. Output ONLY the extracted text with zero commentary.",
                        maxOutputTokens = 4096,
                        temperature = 0.15
                    ).trim()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                ""
            }
            if (extracted.isNotBlank()) {
                return Result.success(extracted)
            }
        }

        // Fallback to Accessibility screen text tree when screenshot or Vision is unavailable
        val fallbackText = if (screenTextFallbackOverride != null) {
            screenTextFallbackOverride.invoke().trim()
        } else {
            val snap = JarvisAccessibilityService.instance?.captureScreenSnapshotAsync()
            if (snap != null && !snap.isSensitiveApp) {
                val visibleLines = snap.nodes
                    .filter { !it.isPassword }
                    .mapNotNull { node -> node.text.trim().ifBlank { node.contentDescription.trim() }.takeIf { it.isNotBlank() } }
                    .distinct()
                if (visibleLines.isNotEmpty()) {
                    visibleLines.joinToString("\n").take(6_000)
                } else {
                    ScreenTreeSerializer.formatForLlm(snap, maxNodes = 40)
                }
            } else ""
        }
        return if (fallbackText.isNotBlank()) {
            Result.success(fallbackText)
        } else {
            Result.failure(
                IllegalStateException(
                    "Could not capture screen text ($captureMsg). Ensure J.A.R.V.I.S. Accessibility Service is enabled or pass 'content' directly."
                )
            )
        }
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
        fun inferDocTitleFromContent(content: String): String {
            val firstLine = content.lines()
                .map { it.trim().removePrefix("#").removePrefix("- [ ]").removePrefix("- [x]").removePrefix("-").removePrefix("*").trim() }
                .firstOrNull { it.isNotBlank() }
                .orEmpty()
            if (firstLine.isBlank()) return "J.A.R.V.I.S. Document"
            val snippet = firstLine.split(Regex("\\s+")).take(5).joinToString(" ").take(42).trimEnd('.', ',', ';', ':')
            return if (snippet.isNotBlank()) "J.A.R.V.I.S. — $snippet" else "J.A.R.V.I.S. Document"
        }
    }
}

// =============================================================================
// 5. GOOGLE SHEETS
// =============================================================================

class GoogleSheetsTool(
    private val clientProvider: () -> GoogleWorkspaceClient
) : JarvisTool {
    override val spec = ToolSpec(
        name = "google_sheets",
        description = "Read ranges, append rows, update cells, or create Google Sheets spreadsheets. Supports natural 'title' lookup without requiring spreadsheet_id.",
        params = listOf(
            ToolParam("action", "string", "Sheets action to perform.", required = true, enumValues = listOf("read", "append_row", "update_range", "create")),
            ToolParam("spreadsheet_id", "string", "Optional Google Spreadsheet ID (omit to look up by 'title').", required = false),
            ToolParam("range", "string", "Locale-safe A1 range (defaults to 'A1' for writes and 'A1:Z50' for reads; optionally prefix tab name like 'Budget!A1:D20').", required = false),
            ToolParam("values_json", "string", "JSON array of cell values for append_row ([\"a\",\"b\"]) or 2D array for update_range ([[\"a\",\"b\"]]).", required = false),
            ToolParam("title", "string", "Spreadsheet title for create OR natural lookup by name.", required = false),
            ToolParam("sheet_title", "string", "Optional first tab title for action='create'.", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = clientProvider()
        val action = args.optString("action", "").trim().lowercase()
        val rawSheetId = args.optString("spreadsheet_id", "").trim()
        val titleArg = args.optString("title", "").trim()
        val rawRange = args.optString("range", "").trim()

        suspend fun resolveSpreadsheetId(): Pair<String?, String?> {
            if (rawSheetId.isNotBlank()) return rawSheetId to null
            if (titleArg.isBlank()) return null to "Provide 'spreadsheet_id' or 'title'."
            val found = client.driveFindFirstByNameAndMime(titleArg, GoogleWorkspaceClient.MIME_GOOGLE_SHEET)
            if (!found.success) return null to found.error
            val match = found.value ?: return null to "No Google Sheet found matching '$titleArg'."
            return match.id to null
        }

        return when (action) {
            "read" -> {
                val (sheetId, err) = resolveSpreadsheetId()
                if (sheetId.isNullOrBlank()) return ToolExecutionOutput(false, err ?: "Provide 'spreadsheet_id' or 'title' to read a sheet.")
                val readRange = rawRange.ifBlank { DEFAULT_READ_RANGE }
                val res = client.sheetsReadRange(sheetId, readRange)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val rows = res.value.optJSONArray("values") ?: JSONArray()
                if (rows.length() == 0) {
                    return ToolExecutionOutput(true, "Range '$readRange' is empty.", res.value)
                }
                val rendered = buildString {
                    appendLine("Sheet range ${res.value.optString("range", readRange)} (${rows.length()} rows):")
                    for (r in 0 until minOf(rows.length(), 40)) {
                        val row = rows.optJSONArray(r) ?: continue
                        val cols = (0 until row.length()).map { c -> row.optString(c, "") }
                        appendLine(cols.joinToString(" | "))
                    }
                }.trim()
                ToolExecutionOutput(true, rendered, res.value)
            }

            "append_row" -> {
                val (sheetId, err) = resolveSpreadsheetId()
                if (sheetId.isNullOrBlank()) return ToolExecutionOutput(false, err ?: "Provide 'spreadsheet_id' or 'title' to append a row.")
                val vals = parseRowValues(args.optString("values_json", ""))
                if (vals.isEmpty()) return ToolExecutionOutput(false, "Provide 'values_json' (JSON array or comma-separated values) to append.")
                val writeRange = rawRange.ifBlank { DEFAULT_WRITE_RANGE }
                val res = client.sheetsAppendRow(sheetId, writeRange, vals)
                if (!res.success) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Appended row (${vals.size} cells) to Google Sheet.", res.value)
            }

            "update_range" -> {
                val (sheetId, err) = resolveSpreadsheetId()
                if (sheetId.isNullOrBlank()) return ToolExecutionOutput(false, err ?: "Provide 'spreadsheet_id' or 'title' to update a range.")
                val matrix = parseMatrixValues(args.optString("values_json", ""))
                if (matrix.isEmpty()) return ToolExecutionOutput(false, "Provide 'values_json' as a 2D JSON array (e.g. [[\"A\",\"B\"]]).")
                val writeRange = rawRange.ifBlank { DEFAULT_WRITE_RANGE }
                val res = client.sheetsUpdateRange(sheetId, writeRange, matrix)
                if (!res.success) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Updated range '$writeRange' (${matrix.size} row(s)).", res.value)
            }

            "create" -> {
                val title = titleArg.ifBlank { "Untitled Spreadsheet" }
                val res = client.sheetsCreateSpreadsheet(title, args.optString("sheet_title", ""))
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val createdId = res.value.optString("spreadsheetId")
                val url = res.value.optString("spreadsheetUrl")
                ToolExecutionOutput(
                    true,
                    "Created Google Sheet '$title' (id=$createdId).",
                    JSONObject().put("spreadsheet_id", createdId).put("url", url).put("title", title)
                )
            }

            else -> ToolExecutionOutput(false, "Unknown google_sheets action '$action'.")
        }
    }

    companion object {
        const val DEFAULT_WRITE_RANGE = "A1"
        const val DEFAULT_READ_RANGE = "A1:Z50"
    }

    private fun parseRowValues(raw: String): List<String> {
        val clean = raw.trim()
        if (clean.isBlank()) return emptyList()
        if (clean.startsWith("[")) {
            val arr = runCatching { JSONArray(clean) }.getOrNull()
            if (arr != null) {
                return (0 until arr.length()).map { arr.optString(it, "") }
            }
        }
        return clean.split(',').map { it.trim() }
    }

    private fun parseMatrixValues(raw: String): List<List<String>> {
        val clean = raw.trim()
        if (clean.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(clean) }.getOrNull() ?: return listOf(parseRowValues(clean))
        if (arr.length() == 0) return emptyList()
        val first = arr.opt(0)
        return if (first is JSONArray) {
            (0 until arr.length()).mapNotNull { i ->
                val sub = arr.optJSONArray(i) ?: return@mapNotNull null
                (0 until sub.length()).map { j -> sub.optString(j, "") }
            }
        } else {
            listOf((0 until arr.length()).map { arr.optString(it, "") })
        }
    }
}

// =============================================================================
// 6. GOOGLE SLIDES
// =============================================================================

class GoogleSlidesTool(
    private val clientProvider: () -> GoogleWorkspaceClient
) : JarvisTool {
    override val spec = ToolSpec(
        name = "google_slides",
        description = "Read, create, or add slides to Google Slides presentations. Supports natural 'presentation_title'/'title' lookup without requiring presentation_id.",
        params = listOf(
            ToolParam("action", "string", "Slides action to perform.", required = true, enumValues = listOf("read", "create", "add_slide")),
            ToolParam("presentation_id", "string", "Optional Google Slides presentation ID for read or add_slide.", required = false),
            ToolParam("presentation_title", "string", "Optional presentation title to look up by name for read or add_slide.", required = false),
            ToolParam("title", "string", "Presentation title (create/read lookup) or slide title (add_slide).", required = false),
            ToolParam("body", "string", "Slide body text for action='add_slide'.", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = clientProvider()
        val action = args.optString("action", "").trim().lowercase()
        val rawPresId = args.optString("presentation_id", "").trim()
        val presTitleArg = args.optString("presentation_title", "").trim()
        val titleArg = args.optString("title", "").trim()
        val bodyArg = args.optString("body", "").trim()

        suspend fun resolvePresentationId(): Pair<String?, String?> {
            if (rawPresId.isNotBlank()) return rawPresId to null
            val lookup = presTitleArg.ifBlank { titleArg }
            if (lookup.isBlank()) return null to "Provide 'presentation_id' or 'presentation_title'/'title'."
            val found = client.driveFindFirstByNameAndMime(lookup, GoogleWorkspaceClient.MIME_GOOGLE_SLIDES)
            if (!found.success) return null to found.error
            val match = found.value ?: return null to "No Google Slides presentation found matching '$lookup'."
            return match.id to null
        }

        return when (action) {
            "read" -> {
                val (presId, err) = resolvePresentationId()
                if (presId.isNullOrBlank()) return ToolExecutionOutput(false, err ?: "Provide 'presentation_id' or 'title' to read a presentation.")
                val res = client.slidesReadPresentation(presId)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val obj = res.value
                val slides = obj.optJSONArray("slides") ?: JSONArray()
                val summary = buildString {
                    appendLine("Presentation '${obj.optString("title")}' (${slides.length()} slides):")
                    for (i in 0 until slides.length()) {
                        val s = slides.optJSONObject(i) ?: continue
                        appendLine("Slide ${s.optInt("slide_number")}: ${s.optString("text").replace("\n", " / ").take(240)}")
                    }
                }.trim()
                ToolExecutionOutput(true, summary, obj)
            }

            "create" -> {
                val title = titleArg.ifBlank { presTitleArg }.ifBlank { "Untitled Presentation" }
                val res = client.slidesCreatePresentation(title)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val id = res.value.optString("presentationId")
                ToolExecutionOutput(
                    true,
                    "Created Google Slides presentation '$title' (id=$id).",
                    JSONObject()
                        .put("presentation_id", id)
                        .put("title", title)
                        .put("url", if (id.isNotBlank()) "https://docs.google.com/presentation/d/$id/edit" else "")
                )
            }

            "add_slide" -> {
                val (presId, err) = resolvePresentationId()
                if (presId.isNullOrBlank()) return ToolExecutionOutput(false, err ?: "Provide 'presentation_id' or 'presentation_title' to add a slide.")
                val slideTitle = if (rawPresId.isNotBlank() || presTitleArg.isNotBlank()) {
                    titleArg
                } else {
                    if (bodyArg.isBlank()) titleArg else ""
                }
                val res = client.slidesAddSlide(
                    presentationId = presId,
                    title = slideTitle,
                    body = bodyArg
                )
                if (!res.success) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Added new slide to presentation '$presId'.", res.value)
            }

            else -> ToolExecutionOutput(false, "Unknown google_slides action '$action'.")
        }
    }
}

// =============================================================================
// 7. GOOGLE TASKS
// =============================================================================

class GoogleTasksTool(
    private val clientProvider: () -> GoogleWorkspaceClient
) : JarvisTool {
    override val spec = ToolSpec(
        name = "google_tasks",
        description = "List task lists, list tasks, create tasks, mark tasks complete, or delete tasks in Google Tasks.",
        params = listOf(
            ToolParam(
                "action",
                "string",
                "Google Tasks action to execute.",
                required = true,
                enumValues = listOf("list_lists", "list_tasks", "create_task", "complete_task", "delete_task")
            ),
            ToolParam("task_list_id", "string", "Task list ID (default '@default').", required = false),
            ToolParam("task_id", "string", "Task ID for complete_task or delete_task.", required = false),
            ToolParam("title", "string", "Task title for create_task.", required = false),
            ToolParam("notes", "string", "Optional task notes/details.", required = false),
            ToolParam("due_iso", "string", "Optional due date ISO-8601 (e.g. '2026-05-15' or RFC3339).", required = false),
            ToolParam("show_completed", "boolean", "Include completed tasks when listing (default false).", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = clientProvider()
        val action = args.optString("action", "").trim().lowercase()
        val listId = args.optString("task_list_id", "@default").trim().ifBlank { "@default" }

        return when (action) {
            "list_lists" -> {
                val res = client.tasksListLists()
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val items = res.value
                val text = buildString {
                    appendLine("Google Task Lists (${items.length()}):")
                    for (i in 0 until items.length()) {
                        val l = items.optJSONObject(i) ?: continue
                        appendLine("- ${l.optString("title")} (id=${l.optString("id")})")
                    }
                }.trim()
                ToolExecutionOutput(true, text, JSONObject().put("lists", items))
            }

            "list_tasks" -> {
                val showCompleted = args.optBoolean("show_completed", false)
                val res = client.tasksListTasks(taskListId = listId, showCompleted = showCompleted)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val items = res.value
                if (items.length() == 0) {
                    return ToolExecutionOutput(true, "No Google Tasks found in this list.", JSONObject().put("tasks", items))
                }
                val text = buildString {
                    appendLine("Google Tasks (${items.length()}):")
                    for (i in 0 until items.length()) {
                        val t = items.optJSONObject(i) ?: continue
                        val done = t.optString("status") == "completed"
                        val mark = if (done) "[x]" else "[ ]"
                        val due = t.optString("due").takeIf { it.isNotBlank() }?.let { " (due ${it.take(10)})" }.orEmpty()
                        appendLine("- $mark ${t.optString("title")}$due | id=${t.optString("id")}")
                    }
                }.trim()
                ToolExecutionOutput(true, text, JSONObject().put("count", items.length()).put("tasks", items))
            }

            "create_task" -> {
                val title = args.optString("title", "").trim()
                if (title.isBlank()) return ToolExecutionOutput(false, "Provide task 'title'.")
                val res = client.tasksCreateTask(
                    taskListId = listId,
                    title = title,
                    notes = args.optString("notes", ""),
                    dueIso = args.optString("due_iso", "")
                )
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Added Google Task '$title'.", res.value)
            }

            "complete_task" -> {
                val rawTaskId = args.optString("task_id", "").trim()
                val titleLookup = args.optString("title", "").trim()
                val (taskId, matchedTitle) = resolveTaskId(client, listId, rawTaskId, titleLookup, includeCompleted = false)
                if (taskId.isNullOrBlank()) {
                    return ToolExecutionOutput(
                        false,
                        if (titleLookup.isNotBlank()) "No open Google Task matched '$titleLookup'." else "Provide 'task_id' or 'title' to mark complete."
                    )
                }
                val res = client.tasksCompleteTask(taskListId = listId, taskId = taskId)
                if (!res.success) return ToolExecutionOutput(false, res.error)
                val label = matchedTitle.ifBlank { taskId }
                ToolExecutionOutput(true, "Completed Google Task '$label'.", res.value)
            }

            "delete_task" -> {
                val rawTaskId = args.optString("task_id", "").trim()
                val titleLookup = args.optString("title", "").trim()
                val (taskId, matchedTitle) = resolveTaskId(client, listId, rawTaskId, titleLookup, includeCompleted = true)
                if (taskId.isNullOrBlank()) {
                    return ToolExecutionOutput(
                        false,
                        if (titleLookup.isNotBlank()) "No Google Task matched '$titleLookup'." else "Provide 'task_id' or 'title' to delete."
                    )
                }
                val res = client.tasksDeleteTask(taskListId = listId, taskId = taskId)
                if (!res.success) return ToolExecutionOutput(false, res.error)
                val label = matchedTitle.ifBlank { taskId }
                ToolExecutionOutput(true, "Deleted Google Task '$label'.")
            }

            else -> ToolExecutionOutput(false, "Unknown google_tasks action '$action'.")
        }
    }

    private suspend fun resolveTaskId(
        client: GoogleWorkspaceClient,
        taskListId: String,
        explicitId: String,
        titleLookup: String,
        includeCompleted: Boolean
    ): Pair<String?, String> {
        if (explicitId.isNotBlank()) return explicitId to titleLookup
        if (titleLookup.isBlank()) return null to ""
        val listRes = client.tasksListTasks(taskListId = taskListId, showCompleted = includeCompleted, maxResults = 50)
        val items = listRes.value ?: return null to ""
        var partialMatch: Pair<String, String>? = null
        for (i in 0 until items.length()) {
            val t = items.optJSONObject(i) ?: continue
            val id = t.optString("id", "").trim()
            val tTitle = t.optString("title", "").trim()
            if (id.isBlank()) continue
            if (tTitle.equals(titleLookup, ignoreCase = true)) {
                return id to tTitle
            }
            if (partialMatch == null && tTitle.contains(titleLookup, ignoreCase = true)) {
                partialMatch = id to tTitle
            }
        }
        return partialMatch?.let { it.first to it.second } ?: (null to "")
    }
}

// =============================================================================
// 8. GOOGLE CONTACTS (PEOPLE API)
// =============================================================================

class GoogleContactsTool(
    private val clientProvider: () -> GoogleWorkspaceClient
) : JarvisTool {
    override val spec = ToolSpec(
        name = "google_contacts",
        description = "Search or list Google Contacts (names, emails, phone numbers, organizations).",
        params = listOf(
            ToolParam("action", "string", "Contacts action: 'search' or 'list'.", required = true, enumValues = listOf("search", "list")),
            ToolParam("query", "string", "Name, email, or phone query for action='search'.", required = false),
            ToolParam("max_results", "integer", "Max contacts to return (default 15).", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = clientProvider()
        val action = args.optString("action", "").trim().lowercase()
        val limit = args.optInt("max_results", 15).coerceIn(1, 50)

        val res = when (action) {
            "search" -> {
                val q = args.optString("query", "").trim()
                if (q.isBlank()) return ToolExecutionOutput(false, "Provide 'query' to search Google Contacts.")
                client.contactsSearch(q, limit)
            }
            "list" -> client.contactsList(limit)
            else -> return ToolExecutionOutput(false, "Unknown google_contacts action '$action'.")
        }
        if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
        val contacts = res.value
        if (contacts.length() == 0) {
            return ToolExecutionOutput(true, "No matching Google Contacts found.", JSONObject().put("contacts", contacts))
        }
        val text = buildString {
            appendLine("Google Contacts (${contacts.length()}):")
            for (i in 0 until contacts.length()) {
                val c = contacts.optJSONObject(i) ?: continue
                val emails = c.optJSONArray("emails")
                val phones = c.optJSONArray("phones")
                val parts = buildList {
                    if (emails != null && emails.length() > 0) add(emails.optString(0))
                    if (phones != null && phones.length() > 0) add(phones.optString(0))
                    val org = c.optString("organization").trim()
                    if (org.isNotBlank()) add(org)
                }
                val suffix = if (parts.isNotEmpty()) " — ${parts.joinToString(" · ")}" else ""
                appendLine("- ${c.optString("name")}$suffix")
            }
        }.trim()
        return ToolExecutionOutput(true, text, JSONObject().put("count", contacts.length()).put("contacts", contacts))
    }
}

// =============================================================================
// 9. GOOGLE KEEP (PERSONAL APP BRIDGE + OPTIONAL ENTERPRISE REST API)
// =============================================================================

class GoogleKeepTool(
    private val context: Context?,
    private val store: JarvisStore,
    private val clientProvider: () -> GoogleWorkspaceClient,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val exportOverride: (suspend (title: String, body: String) -> KeepExportOutcome)? = null
) : JarvisTool {
    override val spec = ToolSpec(
        name = "google_keep",
        description = "Export any J.A.R.V.I.S. note directly into the Google Keep Android app (action='export_note', free on all accounts), or call Enterprise Google Keep API (list, get, create, delete) when Enterprise Workspace Keep is enabled.",
        params = listOf(
            ToolParam(
                "action",
                "string",
                "Keep action: 'export_note' (works on personal Gmail via Keep app) or Enterprise API 'list'|'get'|'create'|'delete'.",
                required = true,
                enumValues = listOf("export_note", "list", "get", "create", "delete")
            ),
            ToolParam("note_id", "string", "J.A.R.V.I.S. note_id for export_note, or Keep note resource name for get/delete.", required = false),
            ToolParam("title", "string", "Note title to locate or send to Google Keep.", required = false),
            ToolParam("content", "string", "Optional direct note body text for export_note or create.", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val action = args.optString("action", "").trim().lowercase()
        val noteId = args.optString("note_id", "").trim()
        val titleArg = args.optString("title", "").trim()
        val contentArg = args.optString("content", "").trim()

        if (action == "export_note") {
            val localNote: JarvisNote? = when {
                noteId.isNotBlank() -> store.getNote(noteId)
                titleArg.isNotBlank() -> store.findNoteByTitle(titleArg, includeArchived = true)
                contentArg.isBlank() -> store.listNotes(includeArchived = false).firstOrNull()
                else -> null
            }
            val finalTitle = localNote?.title ?: titleArg.ifBlank { "J.A.R.V.I.S. Note" }
            val finalBody = localNote?.contentMd ?: contentArg
            if (localNote == null && finalBody.isBlank()) {
                return ToolExecutionOutput(false, "No matching note found to export to Google Keep. Specify 'note_id', 'title', or 'content'.")
            }
            val outcome = if (exportOverride != null) {
                exportOverride.invoke(finalTitle, finalBody)
            } else if (localNote != null) {
                GoogleKeepShareHelper.exportNoteToKeep(context, localNote)
            } else {
                GoogleKeepShareHelper.exportTextToKeep(context, finalTitle, finalBody)
            }
            return ToolExecutionOutput(
                outcome.success,
                outcome.message,
                JSONObject()
                    .put("action", "export_note")
                    .put("method", outcome.method)
                    .put("title", finalTitle)
                    .put("note_id", localNote?.noteId.orEmpty())
            )
        }

        // Enterprise Keep REST API actions
        if (action !in setOf("list", "get", "create", "delete")) {
            return ToolExecutionOutput(false, "Unknown google_keep action '$action'.")
        }
        val settings = settingsProvider()
        if (!settings.googleWorkspaceEnterpriseKeep) {
            return ToolExecutionOutput(
                false,
                PERSONAL_KEEP_GUIDANCE,
                JSONObject()
                    .put("enterprise_required", true)
                    .put("suggested_tools", JSONArray().put("google_drive(action=\"sync_notes\")").put("google_keep(action=\"export_note\")"))
            )
        }

        val client = clientProvider()
        return when (action) {
            "list" -> {
                val res = client.keepListNotes()
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val notes = res.value
                val text = buildString {
                    appendLine("Google Keep Enterprise notes (${notes.length()}):")
                    for (i in 0 until notes.length()) {
                        val n = notes.optJSONObject(i) ?: continue
                        appendLine("- ${n.optString("title").ifBlank { "(Untitled)" }} (${n.optString("name")})")
                    }
                }.trim()
                ToolExecutionOutput(true, text, JSONObject().put("notes", notes))
            }

            "get" -> {
                if (noteId.isBlank()) return ToolExecutionOutput(false, "Provide Keep 'note_id' (e.g. 'notes/...').")
                val res = client.keepGetNote(noteId)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                val n = res.value
                val body = n.optJSONObject("body")?.optJSONObject("text")?.optString("text").orEmpty()
                ToolExecutionOutput(true, "${n.optString("title")}:\n$body", n)
            }

            "create" -> {
                if (titleArg.isBlank() && contentArg.isBlank()) {
                    return ToolExecutionOutput(false, "Provide 'title' or 'content' to create a Keep note.")
                }
                val res = client.keepCreateNote(titleArg, contentArg)
                if (!res.success || res.value == null) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Created Google Keep note '${titleArg.ifBlank { "Untitled" }}'.", res.value)
            }

            "delete" -> {
                if (noteId.isBlank()) return ToolExecutionOutput(false, "Provide Keep 'note_id' to delete.")
                val res = client.keepDeleteNote(noteId)
                if (!res.success) return ToolExecutionOutput(false, res.error)
                ToolExecutionOutput(true, "Deleted Google Keep note '$noteId'.")
            }

            else -> ToolExecutionOutput(false, "Unknown google_keep action '$action'.")
        }
    }

    companion object {
        const val PERSONAL_KEEP_GUIDANCE =
            "Google restricts the official Google Keep REST API to paid Google Workspace Enterprise domains (not personal @gmail.com accounts). " +
                "For personal accounts, use google_drive(action=\"sync_notes\") to automatically sync all J.A.R.V.I.S. Smart Notes bidirectionally with Google Drive ('J.A.R.V.I.S. Notes'), " +
                "or use google_keep(action=\"export_note\") to send any note straight into the Google Keep app on this device."
    }
}
