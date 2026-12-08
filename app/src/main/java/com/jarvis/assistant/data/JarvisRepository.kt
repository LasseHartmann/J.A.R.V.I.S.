package com.jarvis.assistant.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.jarvis.assistant.agent.AuditLogEntry
import com.jarvis.assistant.agent.ChatMessage
import com.jarvis.assistant.agent.DeviceTokenUsageRow
import com.jarvis.assistant.agent.JarvisMemory
import com.jarvis.assistant.agent.JarvisNote
import com.jarvis.assistant.agent.JarvisProtocol
import com.jarvis.assistant.agent.JarvisReminder
import com.jarvis.assistant.agent.MeshCrdtMerge
import com.jarvis.assistant.agent.MeshDeviceRecord
import com.jarvis.assistant.agent.MeshDeviceType
import com.jarvis.assistant.agent.MeshGlobalConfigRecord
import com.jarvis.assistant.agent.MeshTokenUsageCrdt
import com.jarvis.assistant.agent.MeshTokenUsageSummary
import com.jarvis.assistant.agent.MessageRole
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.ToolExecutionTrace
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

interface JarvisStore {
    fun getMemoriesSnapshot(): List<JarvisMemory>
    fun upsertMemory(key: String, content: String, category: String = "general")
    fun deleteMemoryByKey(key: String): Boolean
    fun getProtocolsSnapshot(): List<JarvisProtocol>
    fun addCustomProtocol(name: String, triggerPhrase: String, description: String, commandPrompt: String) = Unit
    fun deleteProtocolByName(nameOrTrigger: String): Boolean = false
    fun getRemindersSnapshot(): List<JarvisReminder> = emptyList()
    fun addReminder(
        title: String,
        message: String,
        triggerAtMs: Long,
        repeatDaily: Boolean = false,
        isBriefing: Boolean = false
    ): Long = -1L
    fun updateReminderTrigger(id: Long, nextTriggerMs: Long) = Unit
    fun deactivateReminder(id: Long) = Unit
    fun dismissReminder(syncUidOrTitle: String): List<JarvisReminder> = emptyList()
    fun deleteReminder(id: Long): Boolean = false
    fun logAudit(
        toolName: String,
        argumentsJson: String,
        riskLevel: RiskLevel,
        approved: Boolean,
        success: Boolean,
        summary: String
    )
    fun upsertMeshDevice(device: MeshDeviceRecord, triggerSync: Boolean = true): Boolean = false
    fun listMeshDevices(includeRevoked: Boolean = false): List<MeshDeviceRecord> = emptyList()
    fun updateMeshDeviceProfile(
        deviceId: String,
        displayName: String? = null,
        deviceType: String? = null,
        perDeviceSettingsJson: String? = null,
        revoked: Boolean? = null,
        triggerSync: Boolean = true
    ): MeshDeviceRecord? = null
    fun getMeshGlobalConfig(): MeshGlobalConfigRecord? = null
    fun upsertMeshGlobalConfig(config: MeshGlobalConfigRecord, triggerSync: Boolean = true): Boolean = false
    fun getConversationTailConfig(): MeshGlobalConfigRecord? = null
    fun upsertConversationTailConfig(config: MeshGlobalConfigRecord, triggerSync: Boolean = true): Boolean = false

    // Persistent CRDT Smart Notes (v6.2.0)
    val notesFlow: StateFlow<List<JarvisNote>>
        get() = MutableStateFlow(emptyList())
    fun upsertNote(note: JarvisNote, triggerSync: Boolean = true): JarvisNote = note
    fun getNote(noteId: String): JarvisNote? = null
    fun findNoteByTitle(title: String, includeArchived: Boolean = true): JarvisNote? = null
    fun listNotes(
        notebook: String? = null,
        query: String? = null,
        includeArchived: Boolean = false
    ): List<JarvisNote> = emptyList()
    fun searchNotes(query: String, includeArchived: Boolean = false): List<JarvisNote> = emptyList()
    fun deleteNote(noteId: String, triggerSync: Boolean = true): Boolean = false
    fun listAllNotesIncludingDeleted(): List<JarvisNote> = listNotes(includeArchived = true)
    fun upsertNoteFromExternalSync(note: JarvisNote): JarvisNote = upsertNote(note, triggerSync = true)
}

class JarvisRepository(private val dbHelper: JarvisDatabaseHelper) : JarvisStore {

    private val lock = Any()
    @Volatile
    var onSyncMutation: (() -> Unit)? = null

    @Volatile
    var onSelfDeviceRemotelyUpdated: ((MeshDeviceRecord) -> Unit)? = null

    @Volatile
    var onGlobalConfigRemotelyUpdated: ((MeshGlobalConfigRecord) -> Unit)? = null

    @Volatile
    var onConversationTailRemotelyUpdated: ((MeshGlobalConfigRecord) -> Unit)? = null

    @Volatile
    var onRemindersDismissedRemotely: ((List<Long>) -> Unit)? = null

    @Volatile
    var onNotesRemotelyUpdated: ((List<JarvisNote>) -> Unit)? = null

    @Volatile
    var onNoteLocalMutation: ((JarvisNote) -> Unit)? = null

    private val _messages = MutableStateFlow(loadRecentMessages())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _memories = MutableStateFlow(loadAllMemories())
    val memories: StateFlow<List<JarvisMemory>> = _memories.asStateFlow()

    private val _auditLogs = MutableStateFlow(loadRecentAuditLogs())
    val auditLogs: StateFlow<List<AuditLogEntry>> = _auditLogs.asStateFlow()

    private val _protocols = MutableStateFlow(loadAllProtocols())
    val protocols: StateFlow<List<JarvisProtocol>> = _protocols.asStateFlow()

    private val _reminders = MutableStateFlow(loadActiveReminders())
    val reminders: StateFlow<List<JarvisReminder>> = _reminders.asStateFlow()

    private val _meshDevices = MutableStateFlow(loadAllMeshDevices())
    val meshDevices: StateFlow<List<MeshDeviceRecord>> = _meshDevices.asStateFlow()

    private val _notes = MutableStateFlow(loadVisibleNotes())
    override val notesFlow: StateFlow<List<JarvisNote>> = _notes.asStateFlow()

    @Volatile
    private var activeMeshId: String = ""

    private val _meshTokenUsage = MutableStateFlow(MeshTokenUsageSummary())
    val meshTokenUsageFlow: StateFlow<MeshTokenUsageSummary> = _meshTokenUsage.asStateFlow()

    fun setActiveMeshId(meshId: String) {
        val clean = meshId.trim()
        activeMeshId = clean
        reloadMeshTokenUsage(clean)
    }

    fun reloadMeshTokenUsage(meshId: String = activeMeshId): MeshTokenUsageSummary = synchronized(lock) {
        val clean = meshId.trim().ifBlank { activeMeshId.trim() }
        val summary = if (clean.isBlank()) {
            MeshTokenUsageSummary()
        } else {
            MeshTokenUsageCrdt.summarizeMesh(clean, loadTokenUsageRowsForMeshLocked(clean))
        }
        _meshTokenUsage.value = summary
        summary
    }

    fun recordLocalTokenUsage(
        meshId: String,
        deviceId: String,
        deviceName: String,
        platform: String = "android",
        model: String,
        promptTokens: Long,
        outputTokens: Long,
        thoughtTokens: Long = 0L,
        cachedTokens: Long = 0L,
        costUsd: Double
    ): DeviceTokenUsageRow? = synchronized(lock) {
        val cleanMesh = meshId.trim()
        val cleanDev = deviceId.trim()
        if (cleanMesh.isBlank() || cleanDev.isBlank()) return null
        val existingForMesh = loadTokenUsageRowsForMeshLocked(cleanMesh)
        val updatedRow = MeshTokenUsageCrdt.recordLocalUsage(
            existingForMesh = existingForMesh,
            meshId = cleanMesh,
            deviceId = cleanDev,
            deviceName = deviceName,
            platform = platform,
            model = model,
            promptTokens = promptTokens,
            outputTokens = outputTokens,
            thoughtTokens = thoughtTokens,
            cachedTokens = cachedTokens,
            costUsd = costUsd
        )
        writeTokenUsageRowLocked(updatedRow)
        if (activeMeshId.isBlank() || activeMeshId == cleanMesh) {
            activeMeshId = cleanMesh
            _meshTokenUsage.value = MeshTokenUsageCrdt.summarizeMesh(
                cleanMesh,
                loadTokenUsageRowsForMeshLocked(cleanMesh)
            )
        }
        updatedRow
    }

    fun getMeshTokenUsageSummary(meshId: String): MeshTokenUsageSummary = synchronized(lock) {
        val clean = meshId.trim()
        if (clean.isBlank()) return MeshTokenUsageSummary()
        MeshTokenUsageCrdt.summarizeMesh(clean, loadTokenUsageRowsForMeshLocked(clean))
    }

    fun resetMeshTokenUsage(
        meshId: String,
        selfDeviceId: String,
        selfDeviceName: String,
        platform: String = "android"
    ): MeshTokenUsageSummary = synchronized(lock) {
        val cleanMesh = meshId.trim()
        if (cleanMesh.isBlank()) return MeshTokenUsageSummary()
        val existingForMesh = loadTokenUsageRowsForMeshLocked(cleanMesh)
        val resetRows = MeshTokenUsageCrdt.resetMesh(
            existingForMesh = existingForMesh,
            meshId = cleanMesh,
            selfDeviceId = selfDeviceId,
            selfDeviceName = selfDeviceName,
            platform = platform
        )
        resetRows.forEach { writeTokenUsageRowLocked(it) }
        val summary = MeshTokenUsageCrdt.summarizeMesh(cleanMesh, loadTokenUsageRowsForMeshLocked(cleanMesh))
        if (activeMeshId.isBlank() || activeMeshId == cleanMesh) {
            activeMeshId = cleanMesh
            _meshTokenUsage.value = summary
        }
        summary
    }

    fun addMessage(message: ChatMessage): Long = synchronized(lock) {
        val db = dbHelper.writableDatabase
        val values = ContentValues().apply {
            put("role", message.role.name)
            put("content", message.content)
            put("timestamp_ms", message.timestampMs)
            put("traces_json", serializeTraces(message.traces))
        }
        val id = db.insert(JarvisDatabaseHelper.TABLE_MESSAGES, null, values)
        _messages.value = loadRecentMessages()
        id
    }

    fun clearConversation() = synchronized(lock) {
        dbHelper.writableDatabase.delete(JarvisDatabaseHelper.TABLE_MESSAGES, null, null)
        _messages.value = emptyList()
    }

    override fun getMemoriesSnapshot(): List<JarvisMemory> = _memories.value

    override fun upsertMemory(key: String, content: String, category: String): Unit = synchronized(lock) {
        val normalizedKey = key.trim().lowercase().replace(Regex("\\s+"), "_")
        if (normalizedKey.isBlank()) return
        val db = dbHelper.writableDatabase
        val values = ContentValues().apply {
            put("mem_key", normalizedKey)
            put("content", content.trim())
            put("category", category.trim().ifBlank { "general" })
            put("updated_at_ms", System.currentTimeMillis())
        }
        db.insertWithOnConflict(
            JarvisDatabaseHelper.TABLE_MEMORIES,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
        _memories.value = loadAllMemories()
        onSyncMutation?.invoke()
        Unit
    }

    override fun deleteMemoryByKey(key: String): Boolean = synchronized(lock) {
        val normalized = key.trim().lowercase().replace(Regex("\\s+"), "_")
        val rows = dbHelper.writableDatabase.delete(
            JarvisDatabaseHelper.TABLE_MEMORIES,
            "mem_key = ?",
            arrayOf(normalized)
        )
        _memories.value = loadAllMemories()
        if (rows > 0) onSyncMutation?.invoke()
        rows > 0
    }

    fun deleteMemoryById(id: Long): Unit = synchronized(lock) {
        dbHelper.writableDatabase.delete(
            JarvisDatabaseHelper.TABLE_MEMORIES,
            "id = ?",
            arrayOf(id.toString())
        )
        _memories.value = loadAllMemories()
        onSyncMutation?.invoke()
        Unit
    }

    override fun getProtocolsSnapshot(): List<JarvisProtocol> = _protocols.value

    override fun addCustomProtocol(name: String, triggerPhrase: String, description: String, commandPrompt: String): Unit = synchronized(lock) {
        val values = ContentValues().apply {
            put("name", name.trim())
            put("trigger_phrase", triggerPhrase.trim().lowercase())
            put("description", description.trim())
            put("command_prompt", commandPrompt.trim())
            put("is_built_in", 0)
        }
        dbHelper.writableDatabase.insertWithOnConflict(
            JarvisDatabaseHelper.TABLE_PROTOCOLS,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
        _protocols.value = loadAllProtocols()
        onSyncMutation?.invoke()
        Unit
    }

    override fun deleteProtocolByName(nameOrTrigger: String): Boolean = synchronized(lock) {
        val norm = nameOrTrigger.trim().lowercase()
        val rows = dbHelper.writableDatabase.delete(
            JarvisDatabaseHelper.TABLE_PROTOCOLS,
            "(LOWER(name) = ? OR LOWER(trigger_phrase) = ?) AND is_built_in = 0",
            arrayOf(norm, norm)
        )
        _protocols.value = loadAllProtocols()
        if (rows > 0) onSyncMutation?.invoke()
        rows > 0
    }

    fun deleteProtocol(id: Long): Unit = synchronized(lock) {
        dbHelper.writableDatabase.delete(
            JarvisDatabaseHelper.TABLE_PROTOCOLS,
            "id = ? AND is_built_in = 0",
            arrayOf(id.toString())
        )
        _protocols.value = loadAllProtocols()
        onSyncMutation?.invoke()
        Unit
    }

    override fun getRemindersSnapshot(): List<JarvisReminder> = _reminders.value

    override fun addReminder(
        title: String,
        message: String,
        triggerAtMs: Long,
        repeatDaily: Boolean,
        isBriefing: Boolean
    ): Long = synchronized(lock) {
        val values = ContentValues().apply {
            put("title", title.trim())
            put("message", message.trim())
            put("trigger_at_ms", triggerAtMs)
            put("repeat_daily", if (repeatDaily) 1 else 0)
            put("is_briefing", if (isBriefing) 1 else 0)
            put("active", 1)
        }
        val id = dbHelper.writableDatabase.insert(JarvisDatabaseHelper.TABLE_REMINDERS, null, values)
        _reminders.value = loadActiveReminders()
        onSyncMutation?.invoke()
        id
    }

    override fun updateReminderTrigger(id: Long, nextTriggerMs: Long) = synchronized(lock) {
        val values = ContentValues().apply { put("trigger_at_ms", nextTriggerMs) }
        dbHelper.writableDatabase.update(
            JarvisDatabaseHelper.TABLE_REMINDERS,
            values,
            "id = ?",
            arrayOf(id.toString())
        )
        _reminders.value = loadActiveReminders()
    }

    override fun deactivateReminder(id: Long) = synchronized(lock) {
        val values = ContentValues().apply {
            put("active", 0)
            put("dismissed_at_ms", System.currentTimeMillis())
        }
        dbHelper.writableDatabase.update(
            JarvisDatabaseHelper.TABLE_REMINDERS,
            values,
            "id = ?",
            arrayOf(id.toString())
        )
        _reminders.value = loadActiveReminders()
        onSyncMutation?.invoke()
        Unit
    }

    /**
     * Dismisses matching active reminder(s) by sync_uid (`phone_<id>`), numeric ID, or title/message keyword,
     * stamping `dismissed_at_ms = now` and `active = 0`, then triggers CRDT `sync_delta` across all mesh devices.
     */
    override fun dismissReminder(syncUidOrTitle: String): List<JarvisReminder> {
        val q = syncUidOrTitle.trim()
        if (q.isBlank()) return emptyList()
        val now = System.currentTimeMillis()
        val dismissed = synchronized(lock) {
            val active = loadActiveReminders()
            val numericId = q.removePrefix("phone_").toLongOrNull()
            val matched = when {
                numericId != null -> active.filter { it.id == numericId }
                else -> active.filter {
                    it.title.equals(q, ignoreCase = true) ||
                        it.title.contains(q, ignoreCase = true) ||
                        it.message.contains(q, ignoreCase = true)
                }
            }
            if (matched.isEmpty()) return emptyList()
            val db = dbHelper.writableDatabase
            matched.forEach { rem ->
                val values = ContentValues().apply {
                    put("active", 0)
                    put("dismissed_at_ms", now)
                }
                db.update(
                    JarvisDatabaseHelper.TABLE_REMINDERS,
                    values,
                    "id = ?",
                    arrayOf(rem.id.toString())
                )
            }
            _reminders.value = loadActiveReminders()
            matched.map { it.copy(active = false, dismissedAtMs = now) }
        }
        if (dismissed.isNotEmpty()) {
            onSyncMutation?.invoke()
        }
        return dismissed
    }

    override fun deleteReminder(id: Long): Boolean = synchronized(lock) {
        val rows = dbHelper.writableDatabase.delete(
            JarvisDatabaseHelper.TABLE_REMINDERS,
            "id = ?",
            arrayOf(id.toString())
        )
        _reminders.value = loadActiveReminders()
        rows > 0
    }

    override fun logAudit(
        toolName: String,
        argumentsJson: String,
        riskLevel: RiskLevel,
        approved: Boolean,
        success: Boolean,
        summary: String
    ) = synchronized(lock) {
        val values = ContentValues().apply {
            put("timestamp_ms", System.currentTimeMillis())
            put("tool_name", toolName)
            put("arguments_json", argumentsJson.take(1200))
            put("risk_level", riskLevel.name)
            put("approved", if (approved) 1 else 0)
            put("success", if (success) 1 else 0)
            put("summary", summary.take(500))
        }
        dbHelper.writableDatabase.insert(JarvisDatabaseHelper.TABLE_AUDIT, null, values)
        _auditLogs.value = loadRecentAuditLogs()
    }

    fun clearAuditLogs() = synchronized(lock) {
        dbHelper.writableDatabase.delete(JarvisDatabaseHelper.TABLE_AUDIT, null, null)
        _auditLogs.value = emptyList()
    }

    override fun upsertMeshDevice(device: MeshDeviceRecord, triggerSync: Boolean): Boolean {
        val id = device.deviceId.trim()
        if (id.isBlank()) return false
        var changed = false
        synchronized(lock) {
            val existing = loadMeshDeviceByIdLocked(id)
            if (existing != null && existing.updatedAtMs > device.updatedAtMs) {
                return false
            }
            writeMeshDeviceLocked(device.copy(deviceId = id))
            _meshDevices.value = loadAllMeshDevices()
            changed = true
        }
        if (changed && triggerSync) {
            onSyncMutation?.invoke()
        }
        return changed
    }

    fun updateMeshDeviceTelemetry(
        deviceId: String,
        batteryPct: Int,
        charging: Boolean,
        lastSeenMs: Long,
        lanUrls: List<String>? = null,
        vpnUrls: List<String>? = null,
        capabilities: List<String>? = null,
        appVersion: String? = null
    ) = synchronized(lock) {
        val existing = loadMeshDeviceByIdLocked(deviceId) ?: return
        val updated = existing.copy(
            batteryPct = if (batteryPct >= 0) batteryPct else existing.batteryPct,
            charging = charging,
            lastSeenMs = maxOf(lastSeenMs, existing.lastSeenMs),
            lanUrls = lanUrls?.takeIf { it.isNotEmpty() } ?: existing.lanUrls,
            vpnUrls = vpnUrls?.takeIf { it.isNotEmpty() } ?: existing.vpnUrls,
            capabilities = capabilities?.takeIf { it.isNotEmpty() } ?: existing.capabilities,
            appVersion = appVersion?.takeIf { it.isNotBlank() } ?: existing.appVersion
        )
        writeMeshDeviceLocked(updated)
        _meshDevices.value = loadAllMeshDevices()
    }

    override fun listMeshDevices(includeRevoked: Boolean): List<MeshDeviceRecord> = synchronized(lock) {
        val all = _meshDevices.value
        if (includeRevoked) all else all.filter { !it.revoked }
    }

    fun getMeshDevice(deviceId: String): MeshDeviceRecord? = synchronized(lock) {
        loadMeshDeviceByIdLocked(deviceId)
    }

    override fun updateMeshDeviceProfile(
        deviceId: String,
        displayName: String?,
        deviceType: String?,
        perDeviceSettingsJson: String?,
        revoked: Boolean?,
        triggerSync: Boolean
    ): MeshDeviceRecord? {
        val updated = synchronized(lock) {
            val existing = loadMeshDeviceByIdLocked(deviceId) ?: return null
            val nextTs = maxOf(System.currentTimeMillis(), existing.updatedAtMs + 1L)
            val nextRecord = existing.copy(
                displayName = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: existing.displayName,
                deviceType = deviceType?.let { MeshDeviceType.normalizeWire(it) } ?: existing.deviceType,
                perDeviceSettingsJson = perDeviceSettingsJson?.takeIf { it.isNotBlank() } ?: existing.perDeviceSettingsJson,
                revoked = revoked ?: existing.revoked,
                updatedAtMs = nextTs
            )
            writeMeshDeviceLocked(nextRecord)
            _meshDevices.value = loadAllMeshDevices()
            nextRecord
        }
        if (triggerSync) {
            onSyncMutation?.invoke()
        }
        return updated
    }

    fun deleteRemoteMeshDevices(keepSelfDeviceId: String) = synchronized(lock) {
        dbHelper.writableDatabase.delete(
            JarvisDatabaseHelper.TABLE_MESH_DEVICES,
            "device_id != ?",
            arrayOf(keepSelfDeviceId)
        )
        dbHelper.writableDatabase.delete(JarvisDatabaseHelper.TABLE_MESH_GLOBAL_CONFIG, null, null)
        _meshDevices.value = loadAllMeshDevices()
    }

    override fun getMeshGlobalConfig(): MeshGlobalConfigRecord? = synchronized(lock) {
        loadMeshGlobalConfigLocked(MeshGlobalConfigRecord.DEFAULT_CONFIG_ID)
    }

    override fun upsertMeshGlobalConfig(config: MeshGlobalConfigRecord, triggerSync: Boolean): Boolean {
        if (!config.isValid()) return false
        var changed = false
        synchronized(lock) {
            val cid = MeshGlobalConfigRecord.DEFAULT_CONFIG_ID
            val existing = loadMeshGlobalConfigLocked(cid)
            if (existing != null && existing.updatedAtMs > config.updatedAtMs) {
                return false
            }
            writeMeshGlobalConfigLocked(config.copy(configId = cid))
            changed = true
        }
        if (changed && triggerSync) {
            onSyncMutation?.invoke()
        }
        return changed
    }

    override fun getConversationTailConfig(): MeshGlobalConfigRecord? = synchronized(lock) {
        loadMeshGlobalConfigLocked(MeshGlobalConfigRecord.CONVERSATION_TAIL_CONFIG_ID)
    }

    override fun upsertConversationTailConfig(config: MeshGlobalConfigRecord, triggerSync: Boolean): Boolean {
        if (!config.isValid()) return false
        var changed = false
        synchronized(lock) {
            val cid = MeshGlobalConfigRecord.CONVERSATION_TAIL_CONFIG_ID
            val existing = loadMeshGlobalConfigLocked(cid)
            if (existing != null && existing.updatedAtMs > config.updatedAtMs) {
                return false
            }
            writeMeshGlobalConfigLocked(config.copy(configId = cid))
            changed = true
        }
        if (changed && triggerSync) {
            onSyncMutation?.invoke()
        }
        return changed
    }

    // -------------------------------------------------------------------------
    // Persistent CRDT Smart Notes (v6.2.0)
    // -------------------------------------------------------------------------

    override fun upsertNote(note: JarvisNote, triggerSync: Boolean): JarvisNote {
        val now = System.currentTimeMillis()
        val saved = synchronized(lock) {
            val cleanId = note.noteId.trim().ifBlank { "note_${java.util.UUID.randomUUID().toString().replace("-", "").take(12)}" }
            val existing = loadNoteByIdLocked(cleanId, includeDeleted = true)
            val createdMs = when {
                existing != null && existing.createdAtMs > 0L -> minOf(existing.createdAtMs, note.createdAtMs.takeIf { it > 0L } ?: existing.createdAtMs)
                note.createdAtMs > 0L -> note.createdAtMs
                else -> now
            }
            val updatedMs = maxOf(
                note.updatedAtMs.takeIf { it > 0L } ?: now,
                now,
                (existing?.updatedAtMs ?: 0L) + 1L
            )
            val normalized = note.copy(
                noteId = cleanId,
                title = note.title.trim().ifBlank { "Untitled Note" },
                notebook = note.notebook.trim().ifBlank { "Inbox" },
                tags = JarvisNote.normalizeTagsList(note.tags),
                sourceContext = note.sourceContext.trim(),
                createdAtMs = createdMs,
                updatedAtMs = updatedMs
            )
            writeNoteLocked(normalized)
            _notes.value = loadVisibleNotes()
            normalized
        }
        if (triggerSync) {
            onSyncMutation?.invoke()
            onNoteLocalMutation?.invoke(saved)
        }
        return saved
    }

    override fun listAllNotesIncludingDeleted(): List<JarvisNote> = synchronized(lock) {
        loadAllNotesIncludingDeletedLocked()
    }

    override fun upsertNoteFromExternalSync(note: JarvisNote): JarvisNote {
        val now = System.currentTimeMillis()
        val saved = synchronized(lock) {
            val cleanId = note.noteId.trim().ifBlank { "note_${java.util.UUID.randomUUID().toString().replace("-", "").take(12)}" }
            val existing = loadNoteByIdLocked(cleanId, includeDeleted = true)
            val updatedMs = note.updatedAtMs.takeIf { it > 0L } ?: now
            val createdMs = when {
                existing != null && existing.createdAtMs > 0L -> minOf(existing.createdAtMs, note.createdAtMs.takeIf { it > 0L } ?: updatedMs)
                note.createdAtMs > 0L -> note.createdAtMs
                else -> updatedMs
            }
            val normalized = note.copy(
                noteId = cleanId,
                title = note.title.trim().ifBlank { "Untitled Note" },
                notebook = note.notebook.trim().ifBlank { "Inbox" },
                tags = JarvisNote.normalizeTagsList(note.tags),
                sourceContext = note.sourceContext.trim().ifBlank { "google_drive" },
                createdAtMs = createdMs,
                updatedAtMs = updatedMs
            )
            writeNoteLocked(normalized)
            _notes.value = loadVisibleNotes()
            normalized
        }
        onSyncMutation?.invoke()
        onNotesRemotelyUpdated?.invoke(listOf(saved))
        return saved
    }

    override fun getNote(noteId: String): JarvisNote? = synchronized(lock) {
        val cleanId = noteId.trim()
        if (cleanId.isBlank()) return null
        loadNoteByIdLocked(cleanId, includeDeleted = false)
    }

    override fun findNoteByTitle(title: String, includeArchived: Boolean): JarvisNote? = synchronized(lock) {
        val q = title.trim()
        if (q.isBlank()) return null
        val candidates = _notes.value.filter { !it.deleted && (includeArchived || !it.archived) }
        candidates.firstOrNull { it.title.equals(q, ignoreCase = true) }
            ?: candidates.firstOrNull { it.title.startsWith(q, ignoreCase = true) }
            ?: candidates.firstOrNull { it.title.contains(q, ignoreCase = true) }
            ?: candidates.firstOrNull { q.contains(it.title, ignoreCase = true) && it.title.length >= 3 }
    }

    override fun listNotes(
        notebook: String?,
        query: String?,
        includeArchived: Boolean
    ): List<JarvisNote> = synchronized(lock) {
        val nb = notebook?.trim()?.takeIf { it.isNotEmpty() }
        val q = query?.trim()?.takeIf { it.isNotEmpty() }
        val base = _notes.value.filter { note ->
            !note.deleted &&
                (includeArchived || !note.archived) &&
                (nb == null || note.notebook.equals(nb, ignoreCase = true))
        }
        if (q == null) {
            base.sortedWith(compareByDescending<JarvisNote> { it.pinned }.thenByDescending { it.updatedAtMs })
        } else {
            rankNotesByQuery(base, q)
        }
    }

    override fun searchNotes(query: String, includeArchived: Boolean): List<JarvisNote> = synchronized(lock) {
        val q = query.trim()
        val base = _notes.value.filter { !it.deleted && (includeArchived || !it.archived) }
        if (q.isBlank()) {
            return base.sortedWith(compareByDescending<JarvisNote> { it.pinned }.thenByDescending { it.updatedAtMs })
        }
        rankNotesByQuery(base, q)
    }

    override fun deleteNote(noteId: String, triggerSync: Boolean): Boolean {
        val cleanId = noteId.trim()
        if (cleanId.isBlank()) return false
        val tombstone: JarvisNote? = synchronized(lock) {
            val existing = loadNoteByIdLocked(cleanId, includeDeleted = true) ?: return false
            if (existing.deleted) return false
            val now = maxOf(System.currentTimeMillis(), existing.updatedAtMs + 1L)
            val deletedNote = existing.copy(
                deleted = true,
                pinned = false,
                updatedAtMs = now
            )
            writeNoteLocked(deletedNote)
            _notes.value = loadVisibleNotes()
            deletedNote
        }
        if (tombstone != null && triggerSync) {
            onSyncMutation?.invoke()
            onNoteLocalMutation?.invoke(tombstone)
        }
        return tombstone != null
    }

    private fun rankNotesByQuery(notes: List<JarvisNote>, query: String): List<JarvisNote> {
        val qLower = query.lowercase()
        val tokens = qLower.split(Regex("\\s+")).filter { it.length >= 2 }.ifEmpty { listOf(qLower) }
        return notes.mapNotNull { note ->
            val tLower = note.title.lowercase()
            val nbLower = note.notebook.lowercase()
            val tagsLower = note.tags.joinToString(" ").lowercase()
            val bodyLower = note.contentMd.lowercase()
            var score = 0
            if (tLower == qLower) score += 100
            else if (tLower.contains(qLower)) score += 60
            if (nbLower == qLower) score += 35
            if (tagsLower.contains(qLower)) score += 40
            if (bodyLower.contains(qLower)) score += 25
            for (tok in tokens) {
                if (tLower.contains(tok)) score += 20
                if (tagsLower.contains(tok)) score += 15
                if (nbLower.contains(tok)) score += 10
                if (bodyLower.contains(tok)) score += 8
            }
            if (score > 0) note to score else null
        }
            .sortedWith(
                compareByDescending<Pair<JarvisNote, Int>> { it.second }
                    .thenByDescending { it.first.pinned }
                    .thenByDescending { it.first.updatedAtMs }
            )
            .map { it.first }
    }

    /** Exports memories, custom protocols, reminders (active + recent dismissals), mesh devices, token usage ledger, notes (active + soft-delete tombstones), global_config, and conversation_tail for N-device CRDT sync. */
    fun exportSyncSnapshot(meshId: String? = null): JSONObject = synchronized(lock) {
        val now = System.currentTimeMillis()
        val memArr = JSONArray()
        loadAllMemories().forEach { m ->
            memArr.put(
                JSONObject()
                    .put("mem_key", m.key)
                    .put("content", m.content)
                    .put("category", m.category)
                    .put("updated_at_ms", m.updatedAtMs)
                    .put("deleted", 0)
            )
        }
        val protoArr = JSONArray()
        loadAllProtocols().filter { !it.isBuiltIn }.forEach { p ->
            protoArr.put(
                JSONObject()
                    .put("name", p.name)
                    .put("trigger_phrase", p.triggerPhrase)
                    .put("description", p.description)
                    .put("command_prompt", p.commandPrompt)
                    .put("updated_at_ms", now)
                    .put("deleted", 0)
            )
        }
        val remArr = JSONArray()
        val dismissRetentionCutoff = now - 7L * 24L * 60L * 60L * 1000L
        loadAllReminders().filter { it.active || it.dismissedAtMs >= dismissRetentionCutoff }.forEach { r ->
            remArr.put(
                JSONObject()
                    .put("sync_uid", "phone_${r.id}")
                    .put("title", r.title)
                    .put("message", r.message)
                    .put("trigger_at_ms", r.triggerAtMs)
                    .put("repeat_daily", if (r.repeatDaily) 1 else 0)
                    .put("is_briefing", if (r.isBriefing) 1 else 0)
                    .put("active", if (r.active) 1 else 0)
                    .put("dismissed_at_ms", r.dismissedAtMs)
                    .put("updated_at_ms", if (r.dismissedAtMs > 0L) r.dismissedAtMs else now)
                    .put("deleted", 0)
            )
        }
        val devicesArr = JSONArray()
        loadAllMeshDevices().forEach { d ->
            devicesArr.put(d.toWireJson())
        }
        val scopedMeshId = meshId?.trim()?.takeIf { it.isNotEmpty() } ?: activeMeshId.trim()
        val tokenUsageRows = if (scopedMeshId.isNotEmpty()) {
            loadTokenUsageRowsForMeshLocked(scopedMeshId)
        } else {
            loadAllTokenUsageRowsLocked()
        }
        val tokenUsageArr = MeshTokenUsageCrdt.exportToJsonArray(tokenUsageRows)
        val notesArr = JSONArray()
        val noteTombstoneCutoff = now - 30L * 24L * 60L * 60L * 1000L
        loadAllNotesIncludingDeletedLocked()
            .filter { !it.deleted || it.updatedAtMs >= noteTombstoneCutoff }
            .forEach { n -> notesArr.put(n.toWireJson()) }
        val obj = JSONObject()
            .put("memories", memArr)
            .put("protocols", protoArr)
            .put("reminders", remArr)
            .put("devices", devicesArr)
            .put("token_usage", tokenUsageArr)
            .put("notes", notesArr)
        loadMeshGlobalConfigLocked(MeshGlobalConfigRecord.DEFAULT_CONFIG_ID)?.takeIf { it.isValid() }?.let { gc ->
            obj.put("global_config", gc.toWireJson())
        }
        loadMeshGlobalConfigLocked(MeshGlobalConfigRecord.CONVERSATION_TAIL_CONFIG_ID)?.takeIf { it.isValid() }?.let { tail ->
            obj.put("conversation_tail", tail.toWireJson())
        }
        obj
    }

    /** Merges incoming CRDT snapshot (memories, protocols, reminders, devices, token_usage, global_config, conversation_tail) without firing sync echo. */
    fun mergeSyncSnapshot(payload: JSONObject, selfDeviceId: String = "", activeMeshId: String? = null): Int {
        var changes = 0
        var updatedSelf: MeshDeviceRecord? = null
        var updatedGlobal: MeshGlobalConfigRecord? = null
        var updatedConversationTail: MeshGlobalConfigRecord? = null
        val remotelyDismissedReminderIds = mutableListOf<Long>()
        val remotelyUpdatedNotes = mutableListOf<JarvisNote>()

        synchronized(lock) {
            val db = dbHelper.writableDatabase

            val mems = payload.optJSONArray("memories")
            if (mems != null) {
                val existingByKey = loadAllMemories().associateBy { it.key }
                for (i in 0 until mems.length()) {
                    val m = mems.optJSONObject(i) ?: continue
                    val key = m.optString("mem_key").ifBlank { m.optString("key") }.trim().lowercase()
                    if (key.isBlank()) continue
                    val remoteTs = m.optLong("updated_at_ms", System.currentTimeMillis())
                    val deleted = m.optInt("deleted", 0) != 0 || m.optBoolean("deleted", false)
                    val existing = existingByKey[key]
                    if (deleted) {
                        if (existing != null && remoteTs > existing.updatedAtMs) {
                            db.delete(JarvisDatabaseHelper.TABLE_MEMORIES, "mem_key = ?", arrayOf(key))
                            changes++
                        }
                    } else if (existing == null || remoteTs > existing.updatedAtMs) {
                        val values = ContentValues().apply {
                            put("mem_key", key)
                            put("content", m.optString("content").trim())
                            put("category", m.optString("category", "general").ifBlank { "general" })
                            put("updated_at_ms", remoteTs)
                        }
                        db.insertWithOnConflict(JarvisDatabaseHelper.TABLE_MEMORIES, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                        changes++
                    }
                }
            }

            val protos = payload.optJSONArray("protocols")
            if (protos != null) {
                val existingByTrigger = loadAllProtocols().associateBy { it.triggerPhrase.lowercase() }
                for (i in 0 until protos.length()) {
                    val p = protos.optJSONObject(i) ?: continue
                    val trig = p.optString("trigger_phrase").trim().lowercase()
                    if (trig.isBlank()) continue
                    val deleted = p.optInt("deleted", 0) != 0 || p.optBoolean("deleted", false)
                    val existing = existingByTrigger[trig]
                    if (existing?.isBuiltIn == true) continue
                    if (deleted) {
                        if (existing != null) {
                            db.delete(JarvisDatabaseHelper.TABLE_PROTOCOLS, "LOWER(trigger_phrase) = ? AND is_built_in = 0", arrayOf(trig))
                            changes++
                        }
                    } else if (existing == null) {
                        val values = ContentValues().apply {
                            put("name", p.optString("name", trig).trim())
                            put("trigger_phrase", trig)
                            put("description", p.optString("description", "").trim())
                            put("command_prompt", p.optString("command_prompt", "").trim())
                            put("is_built_in", 0)
                        }
                        db.insertWithOnConflict(JarvisDatabaseHelper.TABLE_PROTOCOLS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                        changes++
                    }
                }
            }

            val rems = payload.optJSONArray("reminders")
            if (rems != null) {
                val activeLocal = loadActiveReminders()
                val existingBySig = activeLocal.associateBy { "${it.title.lowercase()}|${it.triggerAtMs}" }
                val existingByUid = activeLocal.associateBy { "phone_${it.id}" }
                val now = System.currentTimeMillis()
                for (i in 0 until rems.length()) {
                    val r = rems.optJSONObject(i) ?: continue
                    val syncUid = r.optString("sync_uid").trim()
                    val deleted = r.optInt("deleted", 0) != 0 || r.optBoolean("deleted", false)
                    val active = r.optInt("active", 1) != 0
                    val dismissedAt = r.optLong("dismissed_at_ms", 0L)
                    val triggerAt = r.optLong("trigger_at_ms", 0L)
                    val title = r.optString("title").trim()
                    if (title.isBlank() && syncUid.isBlank()) continue
                    val sig = "${title.lowercase()}|$triggerAt"
                    val existing = existingByUid[syncUid]
                        ?: existingBySig[sig]
                        ?: if ((deleted || !active || dismissedAt > 0L) && title.isNotBlank()) {
                            activeLocal.firstOrNull { it.title.equals(title, ignoreCase = true) }
                        } else null
                    if (deleted || !active || dismissedAt > 0L) {
                        if (existing != null) {
                            val values = ContentValues().apply {
                                put("active", 0)
                                put("dismissed_at_ms", if (dismissedAt > 0L) dismissedAt else now)
                            }
                            db.update(JarvisDatabaseHelper.TABLE_REMINDERS, values, "id = ?", arrayOf(existing.id.toString()))
                            remotelyDismissedReminderIds.add(existing.id)
                            changes++
                        }
                        continue
                    }
                    if (title.isBlank() || triggerAt <= now) continue
                    if (existing == null) {
                        val values = ContentValues().apply {
                            put("title", title)
                            put("message", r.optString("message", title).trim())
                            put("trigger_at_ms", triggerAt)
                            put("repeat_daily", if (r.optInt("repeat_daily", 0) != 0) 1 else 0)
                            put("is_briefing", if (r.optInt("is_briefing", 0) != 0) 1 else 0)
                            put("active", 1)
                            put("dismissed_at_ms", 0L)
                        }
                        db.insert(JarvisDatabaseHelper.TABLE_REMINDERS, null, values)
                        changes++
                    }
                }
            }

            val devicesArr = payload.optJSONArray("devices")
            if (devicesArr != null) {
                val remoteList = buildList {
                    for (i in 0 until devicesArr.length()) {
                        val obj = devicesArr.optJSONObject(i) ?: continue
                        MeshDeviceRecord.fromWireJson(obj)?.let { add(it) }
                    }
                }
                if (remoteList.isNotEmpty()) {
                    val localById = loadAllMeshDevices().associateBy { it.deviceId }
                    val merged = MeshCrdtMerge.mergeDevices(localById, remoteList, selfDeviceId)
                    for (changedId in merged.changedIds) {
                        merged.merged[changedId]?.let { rec ->
                            writeMeshDeviceLocked(rec)
                            changes++
                        }
                    }
                    updatedSelf = merged.updatedSelfRecord
                }
            }

            val globalObj = payload.optJSONObject("global_config")
            if (globalObj != null) {
                val remoteGlobal = MeshGlobalConfigRecord.fromWireJson(globalObj, MeshGlobalConfigRecord.DEFAULT_CONFIG_ID)
                if (remoteGlobal != null) {
                    val localGlobal = loadMeshGlobalConfigLocked(MeshGlobalConfigRecord.DEFAULT_CONFIG_ID)
                    if (MeshCrdtMerge.shouldAdoptGlobalConfig(localGlobal, remoteGlobal)) {
                        writeMeshGlobalConfigLocked(remoteGlobal)
                        updatedGlobal = remoteGlobal
                        changes++
                    }
                }
            }

            val tailObj = payload.optJSONObject("conversation_tail")
            if (tailObj != null) {
                val remoteTail = MeshGlobalConfigRecord.fromWireJson(tailObj, MeshGlobalConfigRecord.CONVERSATION_TAIL_CONFIG_ID)
                if (remoteTail != null) {
                    val localTail = loadMeshGlobalConfigLocked(MeshGlobalConfigRecord.CONVERSATION_TAIL_CONFIG_ID)
                    if (MeshCrdtMerge.shouldAdoptGlobalConfig(localTail, remoteTail)) {
                        writeMeshGlobalConfigLocked(remoteTail)
                        updatedConversationTail = remoteTail
                        changes++
                    }
                }
            }

            val tokenArr = payload.optJSONArray("token_usage")
            var tokenUsageChanged = false
            if (tokenArr != null && tokenArr.length() > 0) {
                val fallbackMesh = activeMeshId?.trim()?.takeIf { it.isNotEmpty() } ?: this.activeMeshId.trim()
                val remoteUsage = MeshTokenUsageCrdt.parseFromJsonArray(tokenArr, fallbackMeshId = fallbackMesh)
                if (remoteUsage.isNotEmpty()) {
                    val localUsage = loadAllTokenUsageRowsLocked()
                    val mergedUsage = MeshTokenUsageCrdt.mergeRows(
                        localRows = localUsage,
                        remoteRows = remoteUsage,
                        selfDeviceId = selfDeviceId
                    )
                    for (row in mergedUsage.changedRows) {
                        writeTokenUsageRowLocked(row)
                        changes++
                        tokenUsageChanged = true
                    }
                }
            }

            val notesArr = payload.optJSONArray("notes")
            var notesChanged = false
            if (notesArr != null && notesArr.length() > 0) {
                val localNotesById = loadAllNotesIncludingDeletedLocked().associateBy { it.noteId }
                val mergedNotes = MeshCrdtMerge.mergeNotes(localNotesById, notesArr)
                for (changedId in mergedNotes.changedIds) {
                    mergedNotes.merged[changedId]?.let { note ->
                        writeNoteLocked(note)
                        remotelyUpdatedNotes.add(note)
                        changes++
                        notesChanged = true
                    }
                }
            }

            if (changes > 0) {
                _memories.value = loadAllMemories()
                _protocols.value = loadAllProtocols()
                _reminders.value = loadActiveReminders()
                _meshDevices.value = loadAllMeshDevices()
                if (notesChanged) {
                    _notes.value = loadVisibleNotes()
                }
                if (tokenUsageChanged) {
                    val targetMesh = activeMeshId?.trim()?.takeIf { it.isNotEmpty() } ?: this.activeMeshId.trim()
                    if (targetMesh.isNotEmpty()) {
                        _meshTokenUsage.value = MeshTokenUsageCrdt.summarizeMesh(
                            targetMesh,
                            loadTokenUsageRowsForMeshLocked(targetMesh)
                        )
                    }
                }
            }
        }

        if (remotelyDismissedReminderIds.isNotEmpty()) {
            onRemindersDismissedRemotely?.invoke(remotelyDismissedReminderIds.distinct())
        }
        if (remotelyUpdatedNotes.isNotEmpty()) {
            onNotesRemotelyUpdated?.invoke(remotelyUpdatedNotes.toList())
        }
        updatedGlobal?.let { gc -> onGlobalConfigRemotelyUpdated?.invoke(gc) }
        updatedConversationTail?.let { tail -> onConversationTailRemotelyUpdated?.invoke(tail) }
        updatedSelf?.let { selfRec -> onSelfDeviceRemotelyUpdated?.invoke(selfRec) }
        return changes
    }

    private fun loadRecentMessages(limit: Int = 80): List<ChatMessage> {
        val list = mutableListOf<ChatMessage>()
        val db = dbHelper.readableDatabase
        db.rawQuery(
            "SELECT id, role, content, timestamp_ms, traces_json FROM ${JarvisDatabaseHelper.TABLE_MESSAGES} ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val role = runCatching { MessageRole.valueOf(cursor.getString(1)) }.getOrDefault(MessageRole.SYSTEM)
                list.add(
                    ChatMessage(
                        id = cursor.getLong(0),
                        role = role,
                        content = cursor.getString(2),
                        timestampMs = cursor.getLong(3),
                        traces = parseTraces(cursor.getString(4))
                    )
                )
            }
        }
        return list.reversed()
    }

    private fun loadAllMemories(): List<JarvisMemory> {
        val list = mutableListOf<JarvisMemory>()
        val db = dbHelper.readableDatabase
        db.rawQuery(
            "SELECT id, mem_key, content, category, updated_at_ms FROM ${JarvisDatabaseHelper.TABLE_MEMORIES} ORDER BY updated_at_ms DESC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    JarvisMemory(
                        id = cursor.getLong(0),
                        key = cursor.getString(1),
                        content = cursor.getString(2),
                        category = cursor.getString(3),
                        updatedAtMs = cursor.getLong(4)
                    )
                )
            }
        }
        return list
    }

    private fun loadRecentAuditLogs(limit: Int = 100): List<AuditLogEntry> {
        val list = mutableListOf<AuditLogEntry>()
        val db = dbHelper.readableDatabase
        db.rawQuery(
            "SELECT id, timestamp_ms, tool_name, arguments_json, risk_level, approved, success, summary FROM ${JarvisDatabaseHelper.TABLE_AUDIT} ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val risk = runCatching { RiskLevel.valueOf(cursor.getString(4)) }.getOrDefault(RiskLevel.SAFE)
                list.add(
                    AuditLogEntry(
                        id = cursor.getLong(0),
                        timestampMs = cursor.getLong(1),
                        toolName = cursor.getString(2),
                        argumentsJson = cursor.getString(3),
                        riskLevel = risk,
                        approved = cursor.getInt(5) == 1,
                        success = cursor.getInt(6) == 1,
                        summary = cursor.getString(7)
                    )
                )
            }
        }
        return list
    }

    private fun loadAllProtocols(): List<JarvisProtocol> {
        val list = mutableListOf<JarvisProtocol>()
        val db = dbHelper.readableDatabase
        db.rawQuery(
            "SELECT id, name, trigger_phrase, description, command_prompt, is_built_in FROM ${JarvisDatabaseHelper.TABLE_PROTOCOLS} ORDER BY is_built_in DESC, name ASC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    JarvisProtocol(
                        id = cursor.getLong(0),
                        name = cursor.getString(1),
                        triggerPhrase = cursor.getString(2),
                        description = cursor.getString(3),
                        commandPrompt = cursor.getString(4),
                        isBuiltIn = cursor.getInt(5) == 1
                    )
                )
            }
        }
        return list
    }

    private fun loadActiveReminders(): List<JarvisReminder> = loadRemindersQuery(activeOnly = true)

    private fun loadAllReminders(): List<JarvisReminder> = loadRemindersQuery(activeOnly = false)

    private fun loadRemindersQuery(activeOnly: Boolean): List<JarvisReminder> {
        val list = mutableListOf<JarvisReminder>()
        val db = dbHelper.readableDatabase
        val where = if (activeOnly) "WHERE active = 1" else ""
        runCatching {
            db.rawQuery(
                "SELECT id, title, message, trigger_at_ms, repeat_daily, is_briefing, active, dismissed_at_ms FROM ${JarvisDatabaseHelper.TABLE_REMINDERS} $where ORDER BY trigger_at_ms ASC",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(
                        JarvisReminder(
                            id = cursor.getLong(0),
                            title = cursor.getString(1),
                            message = cursor.getString(2),
                            triggerAtMs = cursor.getLong(3),
                            repeatDaily = cursor.getInt(4) == 1,
                            isBriefing = cursor.getInt(5) == 1,
                            active = cursor.getInt(6) == 1,
                            dismissedAtMs = cursor.getLong(7)
                        )
                    )
                }
            }
        }
        return list
    }

    private fun writeMeshDeviceLocked(device: MeshDeviceRecord) {
        val values = ContentValues().apply {
            put("device_id", device.deviceId)
            put("display_name", device.displayName)
            put("device_type", MeshDeviceType.normalizeWire(device.deviceType))
            put("platform", device.platform.trim().lowercase().ifBlank { "android" })
            put("capabilities_json", JSONArray(device.capabilities).toString())
            put("lan_urls_json", JSONArray(device.lanUrls).toString())
            put("vpn_urls_json", JSONArray(device.vpnUrls).toString())
            put("per_device_settings_json", device.perDeviceSettingsJson.ifBlank { "{}" })
            put("battery_pct", device.batteryPct)
            put("charging", if (device.charging) 1 else 0)
            put("app_version", device.appVersion)
            put("last_seen_ms", device.lastSeenMs)
            put("updated_at_ms", device.updatedAtMs)
            put("revoked", if (device.revoked) 1 else 0)
        }
        dbHelper.writableDatabase.insertWithOnConflict(
            JarvisDatabaseHelper.TABLE_MESH_DEVICES,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    private fun loadMeshDeviceByIdLocked(deviceId: String): MeshDeviceRecord? {
        val db = dbHelper.readableDatabase
        return runCatching {
            db.rawQuery(
                """
                SELECT device_id, display_name, device_type, platform, capabilities_json, lan_urls_json, vpn_urls_json,
                       per_device_settings_json, battery_pct, charging, app_version, last_seen_ms, updated_at_ms, revoked
                FROM ${JarvisDatabaseHelper.TABLE_MESH_DEVICES}
                WHERE device_id = ?
                LIMIT 1
                """.trimIndent(),
                arrayOf(deviceId)
            ).use { cursor ->
                if (cursor.moveToFirst()) readMeshDeviceRow(cursor) else null
            }
        }.getOrNull()
    }

    private fun loadAllMeshDevices(): List<MeshDeviceRecord> {
        val list = mutableListOf<MeshDeviceRecord>()
        val db = dbHelper.readableDatabase
        runCatching {
            db.rawQuery(
                """
                SELECT device_id, display_name, device_type, platform, capabilities_json, lan_urls_json, vpn_urls_json,
                       per_device_settings_json, battery_pct, charging, app_version, last_seen_ms, updated_at_ms, revoked
                FROM ${JarvisDatabaseHelper.TABLE_MESH_DEVICES}
                ORDER BY display_name COLLATE NOCASE ASC
                """.trimIndent(),
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(readMeshDeviceRow(cursor))
                }
            }
        }
        return list
    }

    private fun readMeshDeviceRow(cursor: android.database.Cursor): MeshDeviceRecord {
        fun parseList(raw: String?): List<String> = runCatching {
            MeshDeviceRecord.jsonArrayToStrings(JSONArray(raw.orEmpty().ifBlank { "[]" }))
        }.getOrDefault(emptyList())

        return MeshDeviceRecord(
            deviceId = cursor.getString(0),
            displayName = cursor.getString(1),
            deviceType = cursor.getString(2),
            platform = cursor.getString(3),
            capabilities = parseList(cursor.getString(4)),
            lanUrls = parseList(cursor.getString(5)),
            vpnUrls = parseList(cursor.getString(6)),
            perDeviceSettingsJson = cursor.getString(7).orEmpty().ifBlank { "{}" },
            batteryPct = cursor.getInt(8),
            charging = cursor.getInt(9) == 1,
            appVersion = cursor.getString(10).orEmpty(),
            lastSeenMs = cursor.getLong(11),
            updatedAtMs = cursor.getLong(12),
            revoked = cursor.getInt(13) == 1
        )
    }

    private fun loadMeshGlobalConfigLocked(configId: String = MeshGlobalConfigRecord.DEFAULT_CONFIG_ID): MeshGlobalConfigRecord? {
        val db = dbHelper.readableDatabase
        return runCatching {
            db.rawQuery(
                "SELECT config_id, updated_at_ms, iv, ciphertext FROM ${JarvisDatabaseHelper.TABLE_MESH_GLOBAL_CONFIG} WHERE config_id = ? LIMIT 1",
                arrayOf(configId)
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    MeshGlobalConfigRecord(
                        configId = cursor.getString(0),
                        updatedAtMs = cursor.getLong(1),
                        iv = cursor.getString(2),
                        ciphertext = cursor.getString(3)
                    )
                } else null
            }
        }.getOrNull()
    }

    private fun writeMeshGlobalConfigLocked(config: MeshGlobalConfigRecord) {
        val values = ContentValues().apply {
            put("config_id", config.configId.ifBlank { MeshGlobalConfigRecord.DEFAULT_CONFIG_ID })
            put("updated_at_ms", config.updatedAtMs)
            put("iv", config.iv)
            put("ciphertext", config.ciphertext)
        }
        dbHelper.writableDatabase.insertWithOnConflict(
            JarvisDatabaseHelper.TABLE_MESH_GLOBAL_CONFIG,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    private fun writeTokenUsageRowLocked(row: DeviceTokenUsageRow) {
        val values = ContentValues().apply {
            put("mesh_id", row.meshId)
            put("device_id", row.deviceId)
            put("device_name", row.deviceName)
            put("platform", row.platform.trim().lowercase().ifBlank { "android" })
            put("prompt_tokens", row.promptTokens)
            put("cached_tokens", row.cachedTokens)
            put("output_tokens", row.outputTokens)
            put("thought_tokens", row.thoughtTokens)
            put("request_count", row.requestCount)
            put("total_cost_usd", row.totalCostUsd)
            put("by_model_json", row.byModelJson.ifBlank { "{}" })
            put("reset_epoch_ms", row.resetEpochMs)
            put("updated_at_ms", row.updatedAtMs)
        }
        dbHelper.writableDatabase.insertWithOnConflict(
            JarvisDatabaseHelper.TABLE_MESH_TOKEN_USAGE,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    private fun loadTokenUsageRowsForMeshLocked(meshId: String): List<DeviceTokenUsageRow> {
        val list = mutableListOf<DeviceTokenUsageRow>()
        val db = dbHelper.readableDatabase
        runCatching {
            db.rawQuery(
                """
                SELECT mesh_id, device_id, device_name, platform, prompt_tokens, cached_tokens,
                       output_tokens, thought_tokens, request_count, total_cost_usd,
                       by_model_json, reset_epoch_ms, updated_at_ms
                FROM ${JarvisDatabaseHelper.TABLE_MESH_TOKEN_USAGE}
                WHERE mesh_id = ?
                ORDER BY total_cost_usd DESC, device_name COLLATE NOCASE ASC
                """.trimIndent(),
                arrayOf(meshId)
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(readTokenUsageRow(cursor))
                }
            }
        }
        return list
    }

    private fun loadAllTokenUsageRowsLocked(): List<DeviceTokenUsageRow> {
        val list = mutableListOf<DeviceTokenUsageRow>()
        val db = dbHelper.readableDatabase
        runCatching {
            db.rawQuery(
                """
                SELECT mesh_id, device_id, device_name, platform, prompt_tokens, cached_tokens,
                       output_tokens, thought_tokens, request_count, total_cost_usd,
                       by_model_json, reset_epoch_ms, updated_at_ms
                FROM ${JarvisDatabaseHelper.TABLE_MESH_TOKEN_USAGE}
                ORDER BY mesh_id ASC, total_cost_usd DESC
                """.trimIndent(),
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(readTokenUsageRow(cursor))
                }
            }
        }
        return list
    }

    private fun readTokenUsageRow(cursor: android.database.Cursor): DeviceTokenUsageRow = DeviceTokenUsageRow(
        meshId = cursor.getString(0),
        deviceId = cursor.getString(1),
        deviceName = cursor.getString(2).orEmpty(),
        platform = cursor.getString(3).orEmpty().ifBlank { "android" },
        promptTokens = cursor.getLong(4),
        cachedTokens = cursor.getLong(5),
        outputTokens = cursor.getLong(6),
        thoughtTokens = cursor.getLong(7),
        requestCount = cursor.getLong(8),
        totalCostUsd = cursor.getDouble(9),
        byModelJson = cursor.getString(10).orEmpty().ifBlank { "{}" },
        resetEpochMs = cursor.getLong(11),
        updatedAtMs = cursor.getLong(12)
    )

    private fun writeNoteLocked(note: JarvisNote) {
        val values = ContentValues().apply {
            put("note_id", note.noteId)
            put("title", note.title)
            put("notebook", note.notebook.ifBlank { "Inbox" })
            put("tags_json", JSONArray(note.tags).toString())
            put("content_md", note.contentMd)
            put("pinned", if (note.pinned) 1 else 0)
            put("archived", if (note.archived) 1 else 0)
            put("deleted", if (note.deleted) 1 else 0)
            put("source_context", note.sourceContext)
            put("created_at_ms", note.createdAtMs)
            put("updated_at_ms", note.updatedAtMs)
        }
        dbHelper.writableDatabase.insertWithOnConflict(
            JarvisDatabaseHelper.TABLE_NOTES,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    private fun loadNoteByIdLocked(noteId: String, includeDeleted: Boolean): JarvisNote? {
        val db = dbHelper.readableDatabase
        val deletedClause = if (includeDeleted) "" else " AND deleted = 0"
        return runCatching {
            db.rawQuery(
                """
                SELECT note_id, title, notebook, tags_json, content_md, pinned, archived, deleted,
                       source_context, created_at_ms, updated_at_ms
                FROM ${JarvisDatabaseHelper.TABLE_NOTES}
                WHERE note_id = ?$deletedClause
                LIMIT 1
                """.trimIndent(),
                arrayOf(noteId)
            ).use { cursor ->
                if (cursor.moveToFirst()) readNoteRow(cursor) else null
            }
        }.getOrNull()
    }

    private fun loadVisibleNotes(): List<JarvisNote> {
        val list = mutableListOf<JarvisNote>()
        val db = dbHelper.readableDatabase
        runCatching {
            db.rawQuery(
                """
                SELECT note_id, title, notebook, tags_json, content_md, pinned, archived, deleted,
                       source_context, created_at_ms, updated_at_ms
                FROM ${JarvisDatabaseHelper.TABLE_NOTES}
                WHERE deleted = 0
                ORDER BY pinned DESC, updated_at_ms DESC
                """.trimIndent(),
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(readNoteRow(cursor))
                }
            }
        }
        return list
    }

    private fun loadAllNotesIncludingDeletedLocked(): List<JarvisNote> {
        val list = mutableListOf<JarvisNote>()
        val db = dbHelper.readableDatabase
        runCatching {
            db.rawQuery(
                """
                SELECT note_id, title, notebook, tags_json, content_md, pinned, archived, deleted,
                       source_context, created_at_ms, updated_at_ms
                FROM ${JarvisDatabaseHelper.TABLE_NOTES}
                ORDER BY updated_at_ms DESC
                """.trimIndent(),
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(readNoteRow(cursor))
                }
            }
        }
        return list
    }

    private fun readNoteRow(cursor: android.database.Cursor): JarvisNote = JarvisNote(
        noteId = cursor.getString(0),
        title = cursor.getString(1).orEmpty().ifBlank { "Untitled Note" },
        notebook = cursor.getString(2).orEmpty().ifBlank { "Inbox" },
        tags = JarvisNote.normalizeTagsList(cursor.getString(3)),
        contentMd = cursor.getString(4).orEmpty(),
        pinned = cursor.getInt(5) != 0,
        archived = cursor.getInt(6) != 0,
        deleted = cursor.getInt(7) != 0,
        sourceContext = cursor.getString(8).orEmpty(),
        createdAtMs = cursor.getLong(9),
        updatedAtMs = cursor.getLong(10)
    )

    private fun serializeTraces(traces: List<ToolExecutionTrace>): String {
        if (traces.isEmpty()) return "[]"
        val arr = JSONArray()
        traces.forEach { t ->
            arr.put(
                JSONObject().apply {
                    put("toolName", t.toolName)
                    put("argumentsSummary", t.argumentsSummary)
                    put("success", t.success)
                    put("output", t.output.take(400))
                    put("riskLevel", t.riskLevel.name)
                    put("durationMs", t.durationMs)
                    put("timestampMs", t.timestampMs)
                }
            )
        }
        return arr.toString()
    }

    private fun parseTraces(json: String?): List<ToolExecutionTrace> {
        if (json.isNullOrBlank() || json == "[]") return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        ToolExecutionTrace(
                            toolName = obj.optString("toolName"),
                            argumentsSummary = obj.optString("argumentsSummary"),
                            success = obj.optBoolean("success"),
                            output = obj.optString("output"),
                            riskLevel = runCatching { RiskLevel.valueOf(obj.optString("riskLevel")) }.getOrDefault(RiskLevel.SAFE),
                            durationMs = obj.optLong("durationMs"),
                            timestampMs = obj.optLong("timestampMs")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}
