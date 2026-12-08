package com.jarvis.assistant.integrations

import android.util.Log
import com.jarvis.assistant.agent.JarvisNote
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.data.JarvisStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs

data class DriveNotesSyncReport(
    val success: Boolean,
    val folderId: String = "",
    val pushedCount: Int = 0,
    val pulledCount: Int = 0,
    val trashedCount: Int = 0,
    val skippedCount: Int = 0,
    val message: String = ""
)

data class DriveSyncPushAction(
    val note: JarvisNote,
    val existingFileId: String? = null
)

data class DriveSyncPlan(
    val toPush: List<DriveSyncPushAction> = emptyList(),
    val toPull: List<DriveFileEntry> = emptyList(),
    val toTrashRemote: List<DriveFileEntry> = emptyList(),
    val unchangedCount: Int = 0
)

/**
 * Bidirectional Google Drive Smart Notes Sync Engine (v6.7.0).
 *
 * Syncs local CRDT Smart Notes <-> Google Drive folder `"J.A.R.V.I.S. Notes"` as clean Markdown
 * files with YAML frontmatter (`note_id`, `title`, `notebook`, `tags`, `pinned`, `updated_at_ms`).
 * Also pulls & imports native Google Docs placed inside `"J.A.R.V.I.S. Notes"` via Drive export (`text/plain`).
 * Conflicts are resolved via CRDT Last-Write-Wins (`updatedAtMs` vs Drive `modifiedTime` / `jarvis_updated_at_ms`).
 */
class GoogleDriveNotesSync(
    private val googleClient: GoogleWorkspaceClient,
    private val store: JarvisStore,
    private val settingsProvider: () -> JarvisSettings
) {
    private val syncMutex = Mutex()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedFolderId: String = ""

    fun pushNoteAsync(note: JarvisNote) {
        val s = settingsProvider()
        if (!s.isGoogleWorkspaceConnected() || !s.googleNotesDriveSyncEnabled) return
        bgScope.launch {
            runCatching { pushSingleNote(note) }
                .onFailure { err -> Log.w(TAG, "Async Drive note push failed for ${note.noteId}: ${err.message}") }
        }
    }

    suspend fun pushSingleNote(note: JarvisNote): DriveNotesSyncReport = syncMutex.withLock {
        val s = settingsProvider()
        if (!s.isGoogleWorkspaceConnected()) {
            return DriveNotesSyncReport(false, message = "Google Workspace is not connected.")
        }
        val folderRes = ensureNotesFolderId()
        if (!folderRes.success || folderRes.value.isNullOrBlank()) {
            return DriveNotesSyncReport(false, message = folderRes.error.ifBlank { "Unable to access '$NOTES_FOLDER_NAME' folder in Google Drive." })
        }
        val folderId = folderRes.value
        val existingFilesRes = googleClient.driveListFiles(folderId = folderId, maxResults = 100)
        if (!existingFilesRes.success) {
            return DriveNotesSyncReport(false, folderId = folderId, message = existingFilesRes.error)
        }
        val remoteMatch = existingFilesRes.value.orEmpty().firstOrNull { f ->
            !f.trashed && resolveRemoteNoteId(f) == note.noteId
        }
        if (note.deleted) {
            if (remoteMatch != null) {
                val trashRes = googleClient.driveTrashFile(remoteMatch.id)
                return if (trashRes.success) {
                    DriveNotesSyncReport(true, folderId = folderId, trashedCount = 1, message = "Moved deleted note '${note.title}' to Google Drive Trash.")
                } else {
                    DriveNotesSyncReport(false, folderId = folderId, message = trashRes.error)
                }
            }
            return DriveNotesSyncReport(true, folderId = folderId, skippedCount = 1, message = "Note already absent from Google Drive.")
        }

        val markdown = serializeNoteToMarkdown(note)
        val fileName = buildDriveFileName(note)
        val appProps = mapOf(
            PROP_NOTE_ID to note.noteId,
            PROP_UPDATED_AT_MS to note.updatedAtMs.toString()
        )
        val uploadRes = if (remoteMatch != null && !isNativeGoogleDoc(remoteMatch.mimeType)) {
            googleClient.driveUpdateFile(
                fileId = remoteMatch.id,
                content = markdown,
                mimeType = MIME_MARKDOWN,
                newName = fileName,
                appProperties = appProps
            )
        } else {
            googleClient.driveCreateFile(
                name = fileName,
                content = markdown,
                mimeType = MIME_MARKDOWN,
                parentId = folderId,
                appProperties = appProps
            )
        }
        return if (uploadRes.success) {
            DriveNotesSyncReport(true, folderId = folderId, pushedCount = 1, message = "Synced '${note.title}' to Google Drive ($NOTES_FOLDER_NAME).")
        } else {
            DriveNotesSyncReport(false, folderId = folderId, message = uploadRes.error)
        }
    }

    suspend fun syncBidirectional(): DriveNotesSyncReport = syncMutex.withLock {
        val s = settingsProvider()
        if (!s.isGoogleWorkspaceConnected()) {
            return DriveNotesSyncReport(false, message = "Google Workspace is not connected. Connect Google in Jarvis Settings first.")
        }
        val folderRes = ensureNotesFolderId()
        if (!folderRes.success || folderRes.value.isNullOrBlank()) {
            return DriveNotesSyncReport(false, message = folderRes.error.ifBlank { "Unable to access '$NOTES_FOLDER_NAME' folder on Google Drive." })
        }
        val folderId = folderRes.value

        val remoteListRes = googleClient.driveListFiles(folderId = folderId, maxResults = 100)
        if (!remoteListRes.success) {
            return DriveNotesSyncReport(false, folderId = folderId, message = remoteListRes.error)
        }
        val remoteFiles = remoteListRes.value.orEmpty().filter { isSyncableDriveFile(it) }
        val localNotes = store.listAllNotesIncludingDeleted()

        val plan = planBidirectionalSync(localNotes = localNotes, remoteFiles = remoteFiles)

        var pushed = 0
        var pulled = 0
        var trashed = 0
        var errors = 0

        // 1. Push newer local notes up to Drive
        for (action in plan.toPush) {
            val note = action.note
            val markdown = serializeNoteToMarkdown(note)
            val fileName = buildDriveFileName(note)
            val props = mapOf(
                PROP_NOTE_ID to note.noteId,
                PROP_UPDATED_AT_MS to note.updatedAtMs.toString()
            )
            val res = if (!action.existingFileId.isNullOrBlank()) {
                googleClient.driveUpdateFile(
                    fileId = action.existingFileId,
                    content = markdown,
                    mimeType = MIME_MARKDOWN,
                    newName = fileName,
                    appProperties = props
                )
            } else {
                googleClient.driveCreateFile(
                    name = fileName,
                    content = markdown,
                    mimeType = MIME_MARKDOWN,
                    parentId = folderId,
                    appProperties = props
                )
            }
            if (res.success) pushed++ else errors++
        }

        // 2. Trash remote files whose local tombstone is newer
        for (file in plan.toTrashRemote) {
            val res = googleClient.driveTrashFile(file.id)
            if (res.success) trashed++ else errors++
        }

        // 3. Pull newer remote files (.md/.txt OR native Google Docs exported as text/plain)
        for (file in plan.toPull) {
            val textRes = googleClient.driveReadFileText(file.id, file.mimeType)
            if (!textRes.success) {
                errors++
                continue
            }
            val rawText = textRes.value.orEmpty()
            val fallbackId = resolveRemoteNoteId(file)
            val fallbackTitle = stripFileExtension(file.name).ifBlank { "Untitled Note" }
            val fallbackUpdated = resolveRemoteEffectiveUpdatedAtMs(file).takeIf { it > 0L } ?: System.currentTimeMillis()
            val parsed = parseMarkdownToNote(
                markdown = rawText,
                fallbackNoteId = fallbackId,
                fallbackTitle = fallbackTitle,
                fallbackUpdatedAtMs = fallbackUpdated
            ).copy(
                updatedAtMs = maxOf(fallbackUpdated, parseMarkdownUpdatedAtMs(rawText)),
                sourceContext = if (isNativeGoogleDoc(file.mimeType)) "google_docs" else "google_drive"
            )
            store.upsertNoteFromExternalSync(parsed)
            pulled++
        }

        val summary = buildString {
            append("Google Drive Notes Sync ($NOTES_FOLDER_NAME): ")
            append("$pushed pushed, $pulled pulled")
            if (trashed > 0) append(", $trashed trashed")
            if (plan.unchangedCount > 0) append(", ${plan.unchangedCount} up to date")
            if (errors > 0) append(" ($errors warning(s))")
            append(".")
        }
        DriveNotesSyncReport(
            success = errors == 0 || (pushed + pulled + trashed) > 0,
            folderId = folderId,
            pushedCount = pushed,
            pulledCount = pulled,
            trashedCount = trashed,
            skippedCount = plan.unchangedCount,
            message = summary
        )
    }

    private suspend fun ensureNotesFolderId(): GoogleApiResult<String> {
        if (cachedFolderId.isNotBlank()) {
            val check = googleClient.driveGetFileMetadata(cachedFolderId)
            if (check.success && check.value != null && !check.value.trashed) {
                return GoogleApiResult(true, cachedFolderId)
            }
            cachedFolderId = ""
        }
        val query = "mimeType = '${GoogleWorkspaceClient.MIME_GOOGLE_FOLDER}' and name = '${GoogleWorkspaceClient.escapeDriveQuery(NOTES_FOLDER_NAME)}'"
        val existing = googleClient.driveListFiles(query = query, maxResults = 5)
        if (!existing.success) return GoogleApiResult(false, httpCode = existing.httpCode, error = existing.error)
        val found = existing.value.orEmpty().firstOrNull { !it.trashed }
        if (found != null) {
            cachedFolderId = found.id
            return GoogleApiResult(true, found.id)
        }
        val created = googleClient.driveCreateFolder(NOTES_FOLDER_NAME)
        if (!created.success || created.value == null) {
            return GoogleApiResult(false, httpCode = created.httpCode, error = created.error)
        }
        cachedFolderId = created.value.id
        return GoogleApiResult(true, created.value.id)
    }

    companion object {
        private const val TAG = "GoogleDriveNotesSync"
        const val NOTES_FOLDER_NAME = "J.A.R.V.I.S. Notes"
        const val PROP_NOTE_ID = "jarvis_note_id"
        const val PROP_UPDATED_AT_MS = "jarvis_updated_at_ms"
        private const val MIME_MARKDOWN = "text/markdown"
        private const val UPLOAD_CLOCK_SKEW_GRACE_MS = 15_000L

        fun isNativeGoogleDoc(mimeType: String): Boolean =
            mimeType.equals(GoogleWorkspaceClient.MIME_GOOGLE_DOC, ignoreCase = true)

        fun isSyncableDriveFile(file: DriveFileEntry): Boolean {
            if (file.trashed) return false
            val mime = file.mimeType.lowercase()
            if (mime == GoogleWorkspaceClient.MIME_GOOGLE_FOLDER) return false
            if (mime == GoogleWorkspaceClient.MIME_GOOGLE_DOC) return true
            if (mime.startsWith("text/")) return true
            val nameLow = file.name.lowercase()
            return nameLow.endsWith(".md") || nameLow.endsWith(".markdown") || nameLow.endsWith(".txt")
        }

        fun resolveRemoteNoteId(file: DriveFileEntry): String {
            val propId = file.appProperties[PROP_NOTE_ID]?.trim().orEmpty()
            if (propId.isNotBlank()) return propId
            return "drv_${file.id.take(20)}"
        }

        fun resolveRemoteEffectiveUpdatedAtMs(file: DriveFileEntry): Long {
            val propTs = file.appProperties[PROP_UPDATED_AT_MS]?.trim()?.toLongOrNull() ?: 0L
            return maxOf(file.modifiedTimeMs, propTs)
        }

        /**
         * Pure-JVM CRDT Last-Write-Wins bidirectional sync planner.
         * Compares local notes against remote Drive files in `"J.A.R.V.I.S. Notes"`.
         */
        fun planBidirectionalSync(
            localNotes: List<JarvisNote>,
            remoteFiles: List<DriveFileEntry>
        ): DriveSyncPlan {
            val localById = localNotes.associateBy { it.noteId }
            val remoteByNoteId = LinkedHashMap<String, DriveFileEntry>()
            for (file in remoteFiles) {
                if (!isSyncableDriveFile(file)) continue
                val nid = resolveRemoteNoteId(file)
                val prev = remoteByNoteId[nid]
                if (prev == null || resolveRemoteEffectiveUpdatedAtMs(file) > resolveRemoteEffectiveUpdatedAtMs(prev)) {
                    remoteByNoteId[nid] = file
                }
            }

            val allIds = LinkedHashSet<String>().apply {
                addAll(localById.keys)
                addAll(remoteByNoteId.keys)
            }

            val toPush = mutableListOf<DriveSyncPushAction>()
            val toPull = mutableListOf<DriveFileEntry>()
            val toTrashRemote = mutableListOf<DriveFileEntry>()
            var unchanged = 0

            for (noteId in allIds) {
                val local = localById[noteId]
                val remote = remoteByNoteId[noteId]

                when {
                    local == null && remote != null -> {
                        toPull.add(remote)
                    }

                    local != null && remote == null -> {
                        if (!local.deleted) {
                            toPush.add(DriveSyncPushAction(note = local, existingFileId = null))
                        } else {
                            unchanged++
                        }
                    }

                    local != null && remote != null -> {
                        val propTs = remote.appProperties[PROP_UPDATED_AT_MS]?.trim()?.toLongOrNull() ?: 0L
                        val remoteEffectiveMs = maxOf(remote.modifiedTimeMs, propTs)
                        val isEchoOfOwnUpload = propTs > 0L &&
                            propTs == local.updatedAtMs &&
                            (remote.modifiedTimeMs == 0L || abs(remote.modifiedTimeMs - local.updatedAtMs) <= UPLOAD_CLOCK_SKEW_GRACE_MS)

                        when {
                            isEchoOfOwnUpload || local.updatedAtMs == remoteEffectiveMs -> {
                                unchanged++
                            }
                            local.updatedAtMs > remoteEffectiveMs -> {
                                if (local.deleted) {
                                    toTrashRemote.add(remote)
                                } else {
                                    val targetFileId = if (isNativeGoogleDoc(remote.mimeType)) null else remote.id
                                    toPush.add(DriveSyncPushAction(note = local, existingFileId = targetFileId))
                                }
                            }
                            else -> {
                                // Remote is strictly newer than local
                                toPull.add(remote)
                            }
                        }
                    }
                }
            }

            return DriveSyncPlan(
                toPush = toPush,
                toPull = toPull,
                toTrashRemote = toTrashRemote,
                unchangedCount = unchanged
            )
        }

        /**
         * Pure-JVM serializer: renders a `JarvisNote` as YAML frontmatter + Markdown body.
         */
        fun serializeNoteToMarkdown(note: JarvisNote): String = buildString {
            appendLine("---")
            appendLine("note_id: ${yamlScalar(note.noteId)}")
            appendLine("title: ${yamlScalar(note.title)}")
            appendLine("notebook: ${yamlScalar(note.notebook.ifBlank { "Inbox" })}")
            val tagsRendered = note.tags.joinToString(", ") { yamlScalar(it) }
            appendLine("tags: [$tagsRendered]")
            appendLine("pinned: ${note.pinned}")
            appendLine("updated_at_ms: ${note.updatedAtMs}")
            appendLine("---")
            appendLine()
            append(note.contentMd)
        }

        /**
         * Pure-JVM parser: reads optional YAML frontmatter (`note_id`, `title`, `notebook`, `tags`, `pinned`, `updated_at_ms`)
         * and Markdown body into a `JarvisNote`. Gracefully imports plain Markdown / Google Docs with no frontmatter.
         */
        fun parseMarkdownToNote(
            markdown: String,
            fallbackNoteId: String = "",
            fallbackTitle: String = "Untitled Note",
            fallbackUpdatedAtMs: Long = System.currentTimeMillis()
        ): JarvisNote {
            val normalized = markdown.replace("\r\n", "\n").replace("\r", "\n")
            val meta = LinkedHashMap<String, String>()
            var body = normalized

            if (normalized.startsWith("---\n")) {
                val endIdx = normalized.indexOf("\n---", startIndex = 4)
                if (endIdx > 0) {
                    val headerBlock = normalized.substring(4, endIdx)
                    for (line in headerBlock.lines()) {
                        val colon = line.indexOf(':')
                        if (colon <= 0) continue
                        val key = line.substring(0, colon).trim().lowercase()
                        val value = line.substring(colon + 1).trim()
                        if (key.isNotBlank()) meta[key] = value
                    }
                    val afterFence = endIdx + 4
                    body = normalized.substring(afterFence).removePrefix("\n").removePrefix("\n")
                }
            }

            val noteId = unquoteYaml(meta["note_id"].orEmpty()).ifBlank {
                fallbackNoteId.trim().ifBlank { "note_${java.util.UUID.randomUUID().toString().replace("-", "").take(12)}" }
            }
            val title = unquoteYaml(meta["title"].orEmpty()).ifBlank {
                extractHeadingTitle(body) ?: fallbackTitle.trim().ifBlank { "Untitled Note" }
            }
            val notebook = unquoteYaml(meta["notebook"].orEmpty()).ifBlank { "Inbox" }
            val tags = parseYamlTags(meta["tags"].orEmpty())
            val pinned = meta["pinned"]?.trim()?.lowercase() in setOf("true", "1", "yes")
            val updatedAtMs = meta["updated_at_ms"]?.trim()?.toLongOrNull()?.takeIf { it > 0L } ?: fallbackUpdatedAtMs

            return JarvisNote(
                noteId = noteId,
                title = title,
                notebook = notebook,
                tags = tags,
                contentMd = body.trimEnd(),
                pinned = pinned,
                archived = false,
                deleted = false,
                sourceContext = "google_drive",
                createdAtMs = updatedAtMs,
                updatedAtMs = updatedAtMs
            )
        }

        private fun parseMarkdownUpdatedAtMs(markdown: String): Long {
            val normalized = markdown.replace("\r\n", "\n")
            if (!normalized.startsWith("---\n")) return 0L
            val endIdx = normalized.indexOf("\n---", startIndex = 4)
            if (endIdx <= 0) return 0L
            val header = normalized.substring(4, endIdx)
            val line = header.lines().firstOrNull { it.trimStart().startsWith("updated_at_ms:", ignoreCase = true) }
                ?: return 0L
            return line.substringAfter(':').trim().toLongOrNull() ?: 0L
        }

        fun buildDriveFileName(note: JarvisNote): String {
            val clean = note.title.trim()
                .replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(72)
            val base = clean.ifBlank { note.noteId.ifBlank { "note" } }
            return if (base.endsWith(".md", ignoreCase = true)) base else "$base.md"
        }

        private fun stripFileExtension(fileName: String): String =
            fileName.trim()
                .removeSuffix(".markdown")
                .removeSuffix(".MARKDOWN")
                .removeSuffix(".md")
                .removeSuffix(".MD")
                .removeSuffix(".txt")
                .removeSuffix(".TXT")
                .trim()

        private fun extractHeadingTitle(body: String): String? {
            val firstHeading = body.lines()
                .map { it.trim() }
                .firstOrNull { it.startsWith("# ") && it.length > 2 }
            return firstHeading?.removePrefix("# ")?.trim()?.takeIf { it.isNotBlank() }
        }

        private fun yamlScalar(raw: String): String {
            val clean = raw.replace("\r", " ").replace("\n", " ").trim()
            val needsQuotes = clean.isEmpty() ||
                clean.any { it in listOf(':', '#', '[', ']', ',', '"', '\'', '{', '}', '&', '*', '!', '|', '>', '%', '@') } ||
                clean.startsWith("-") || clean.startsWith(" ")
            return if (needsQuotes) {
                "\"" + clean.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            } else {
                clean
            }
        }

        private fun unquoteYaml(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.length >= 2 && ((trimmed.startsWith("\"") && trimmed.endsWith("\"")) ||
                    (trimmed.startsWith("'") && trimmed.endsWith("'")))
            ) {
                return trimmed.substring(1, trimmed.length - 1)
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\")
                    .trim()
            }
            return trimmed
        }

        private fun parseYamlTags(raw: String): List<String> {
            val clean = raw.trim().removePrefix("[").removeSuffix("]").trim()
            if (clean.isBlank()) return emptyList()
            val pieces = clean.split(',').map { unquoteYaml(it) }
            return JarvisNote.normalizeTagsList(pieces)
        }
    }
}
