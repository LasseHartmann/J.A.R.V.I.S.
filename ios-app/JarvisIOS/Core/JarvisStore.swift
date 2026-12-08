import Foundation

struct SyncMergeOutcome: Equatable, Sendable {
    var changedCount: Int = 0
    var updatedSelfDevice: MeshDeviceRecord? = nil
    var updatedGlobalConfig: EncryptedGlobalConfig? = nil
    var updatedConversationTail: EncryptedConversationTail? = nil
    var dismissedReminderUids: [String] = []
    var devicesChanged: Bool = false
    var remindersChanged: Bool = false
    var tokenUsageChanged: Bool = false
    var notesChanged: Bool = false
}

struct MeshTokenModelBreakdown: Codable, Equatable, Sendable {
    var promptTokens: Int64 = 0
    var outputTokens: Int64 = 0
    var thoughtTokens: Int64 = 0
    var cachedTokens: Int64 = 0
    var requestCount: Int64 = 0
    var costUsd: Double = 0.0

    enum CodingKeys: String, CodingKey {
        case promptTokens = "prompt_tokens"
        case outputTokens = "output_tokens"
        case thoughtTokens = "thought_tokens"
        case cachedTokens = "cached_tokens"
        case requestCount = "request_count"
        case costUsd = "cost_usd"
    }

    init(
        promptTokens: Int64 = 0,
        outputTokens: Int64 = 0,
        thoughtTokens: Int64 = 0,
        cachedTokens: Int64 = 0,
        requestCount: Int64 = 0,
        costUsd: Double = 0.0
    ) {
        self.promptTokens = promptTokens
        self.outputTokens = outputTokens
        self.thoughtTokens = thoughtTokens
        self.cachedTokens = cachedTokens
        self.requestCount = requestCount
        self.costUsd = costUsd
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        promptTokens = try c.decodeIfPresent(Int64.self, forKey: .promptTokens) ?? 0
        outputTokens = try c.decodeIfPresent(Int64.self, forKey: .outputTokens) ?? 0
        thoughtTokens = try c.decodeIfPresent(Int64.self, forKey: .thoughtTokens) ?? 0
        cachedTokens = try c.decodeIfPresent(Int64.self, forKey: .cachedTokens) ?? 0
        requestCount = try c.decodeIfPresent(Int64.self, forKey: .requestCount) ?? 0
        costUsd = try c.decodeIfPresent(Double.self, forKey: .costUsd) ?? 0.0
    }

    func toWireDict() -> [String: Any] {
        let out: [String: Any] = [
            "prompt_tokens": promptTokens,
            "output_tokens": outputTokens,
            "thought_tokens": thoughtTokens,
            "cached_tokens": cachedTokens,
            "request_count": requestCount,
            "cost_usd": costUsd
        ]
        return out
    }
}

/// Persisted CRDT per-(mesh_id, device_id) token ledger row matching Windows & Android `mesh_token_usage`.
struct MeshTokenUsageRecord: Codable, Equatable, Sendable {
    var meshId: String
    var deviceId: String
    var deviceName: String
    var platform: String
    var promptTokens: Int64 = 0
    var outputTokens: Int64 = 0
    var thoughtTokens: Int64 = 0
    var cachedTokens: Int64 = 0
    var requestCount: Int64 = 0
    var costUsd: Double = 0.0
    var byModel: [String: MeshTokenModelBreakdown] = [:]
    var resetEpochMs: Int64 = 0
    var updatedAtMs: Int64 = 0

    var totalTokens: Int64 {
        promptTokens + outputTokens + thoughtTokens
    }

    enum CodingKeys: String, CodingKey {
        case meshId = "mesh_id"
        case deviceId = "device_id"
        case deviceName = "device_name"
        case platform
        case promptTokens = "prompt_tokens"
        case outputTokens = "output_tokens"
        case thoughtTokens = "thought_tokens"
        case cachedTokens = "cached_tokens"
        case requestCount = "request_count"
        case costUsd = "cost_usd"
        case byModel = "by_model"
        case resetEpochMs = "reset_epoch_ms"
        case updatedAtMs = "updated_at_ms"
    }

    init(
        meshId: String,
        deviceId: String,
        deviceName: String,
        platform: String,
        promptTokens: Int64 = 0,
        outputTokens: Int64 = 0,
        thoughtTokens: Int64 = 0,
        cachedTokens: Int64 = 0,
        requestCount: Int64 = 0,
        costUsd: Double = 0.0,
        byModel: [String: MeshTokenModelBreakdown] = [:],
        resetEpochMs: Int64 = 0,
        updatedAtMs: Int64 = 0
    ) {
        self.meshId = meshId
        self.deviceId = deviceId
        self.deviceName = deviceName
        self.platform = platform
        self.promptTokens = promptTokens
        self.outputTokens = outputTokens
        self.thoughtTokens = thoughtTokens
        self.cachedTokens = cachedTokens
        self.requestCount = requestCount
        self.costUsd = costUsd
        self.byModel = byModel
        self.resetEpochMs = resetEpochMs
        self.updatedAtMs = updatedAtMs
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        meshId = try c.decodeIfPresent(String.self, forKey: .meshId) ?? "standalone"
        deviceId = try c.decode(String.self, forKey: .deviceId)
        deviceName = try c.decodeIfPresent(String.self, forKey: .deviceName) ?? deviceId
        platform = try c.decodeIfPresent(String.self, forKey: .platform) ?? "unknown"
        promptTokens = try c.decodeIfPresent(Int64.self, forKey: .promptTokens) ?? 0
        outputTokens = try c.decodeIfPresent(Int64.self, forKey: .outputTokens) ?? 0
        thoughtTokens = try c.decodeIfPresent(Int64.self, forKey: .thoughtTokens) ?? 0
        cachedTokens = try c.decodeIfPresent(Int64.self, forKey: .cachedTokens) ?? 0
        requestCount = try c.decodeIfPresent(Int64.self, forKey: .requestCount) ?? 0
        costUsd = try c.decodeIfPresent(Double.self, forKey: .costUsd) ?? 0.0
        byModel = try c.decodeIfPresent([String: MeshTokenModelBreakdown].self, forKey: .byModel) ?? [:]
        resetEpochMs = try c.decodeIfPresent(Int64.self, forKey: .resetEpochMs) ?? 0
        updatedAtMs = try c.decodeIfPresent(Int64.self, forKey: .updatedAtMs) ?? 0
    }

    func toWireDict() -> [String: Any] {
        var modelDict: [String: Any] = [:]
        for (modelName, breakdown) in byModel {
            modelDict[modelName] = breakdown.toWireDict()
        }
        let byModelJson: String
        if let jsonData = try? JSONSerialization.data(withJSONObject: modelDict, options: []),
           let jsonStr = String(data: jsonData, encoding: .utf8) {
            byModelJson = jsonStr
        } else {
            byModelJson = "{}"
        }
        let out: [String: Any] = [
            "mesh_id": meshId,
            "device_id": deviceId,
            "device_name": deviceName,
            "platform": platform,
            "prompt_tokens": promptTokens,
            "cached_tokens": cachedTokens,
            "output_tokens": outputTokens,
            "thought_tokens": thoughtTokens,
            "request_count": requestCount,
            "total_cost_usd": costUsd,
            "by_model": modelDict,
            "by_model_json": byModelJson,
            "reset_epoch_ms": resetEpochMs,
            "updated_at_ms": updatedAtMs
        ]
        return out
    }

    static func fromWireDict(_ dict: [String: Any]) -> MeshTokenUsageRecord? {
        guard let rawDevId = dict["device_id"] as? String else { return nil }
        let devId = rawDevId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !devId.isEmpty else { return nil }

        let rawMeshId: String
        if let m = dict["mesh_id"] as? String {
            rawMeshId = m
        } else {
            rawMeshId = ""
        }
        let meshId = JarvisStore.normalizeMeshId(rawMeshId)

        let rawName: String
        if let n = dict["device_name"] as? String, !n.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            rawName = n.trimmingCharacters(in: .whitespacesAndNewlines)
        } else if let n = dict["display_name"] as? String, !n.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            rawName = n.trimmingCharacters(in: .whitespacesAndNewlines)
        } else {
            rawName = devId
        }

        let rawPlatform: String
        if let p = dict["platform"] as? String, !p.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            rawPlatform = p.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        } else {
            rawPlatform = "unknown"
        }

        let prompt = max(Int64(0), JarvisStore.int64InDict(dict, keys: ["prompt_tokens", "promptTokens"]))
        let output = max(Int64(0), JarvisStore.int64InDict(dict, keys: ["output_tokens", "outputTokens"]))
        let thought = max(Int64(0), JarvisStore.int64InDict(dict, keys: ["thought_tokens", "thinking_tokens", "thoughtTokens"]))
        let cached = min(prompt, max(Int64(0), JarvisStore.int64InDict(dict, keys: ["cached_tokens", "cachedTokens"])))
        let reqCount = max(Int64(0), JarvisStore.int64InDict(dict, keys: ["request_count", "requests", "requestCount"]))
        let cost = max(0.0, JarvisStore.doubleInDict(dict, keys: ["total_cost_usd", "cost_usd", "totalCostUsd", "costUsd"]))
        let resetEpoch = max(Int64(0), JarvisStore.int64InDict(dict, keys: ["reset_epoch_ms", "resetEpochMs"]))
        let updatedAt = max(Int64(0), JarvisStore.int64InDict(dict, keys: ["updated_at_ms", "updatedAtMs"]))

        var parsedModels: [String: MeshTokenModelBreakdown] = [:]
        var rawModelsDict: [String: Any]? = nil
        let modelKeys = ["by_model", "by_model_json", "models", "models_json", "model_breakdown", "model_breakdown_json"]
        for key in modelKeys {
            if let d = dict[key] as? [String: Any] {
                rawModelsDict = d
                break
            } else if let s = dict[key] as? String,
                      let data = s.data(using: .utf8),
                      let d = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                rawModelsDict = d
                break
            }
        }
        if let rawModelsDict {
            for (modelKey, val) in rawModelsDict {
                let cleanKey = modelKey.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !cleanKey.isEmpty, let entry = val as? [String: Any] else { continue }
                let mPrompt = max(Int64(0), JarvisStore.int64InDict(entry, keys: ["prompt_tokens", "promptTokens"]))
                let mOutput = max(Int64(0), JarvisStore.int64InDict(entry, keys: ["output_tokens", "outputTokens"]))
                let mThought = max(Int64(0), JarvisStore.int64InDict(entry, keys: ["thought_tokens", "thinking_tokens", "thoughtTokens"]))
                let mCached = min(mPrompt, max(Int64(0), JarvisStore.int64InDict(entry, keys: ["cached_tokens", "cachedTokens"])))
                let mReqs = max(Int64(0), JarvisStore.int64InDict(entry, keys: ["request_count", "requests", "requestCount"]))
                let mCost = max(0.0, JarvisStore.doubleInDict(entry, keys: ["cost_usd", "costUsd"]))
                parsedModels[cleanKey] = MeshTokenModelBreakdown(
                    promptTokens: mPrompt,
                    outputTokens: mOutput,
                    thoughtTokens: mThought,
                    cachedTokens: mCached,
                    requestCount: mReqs,
                    costUsd: mCost
                )
            }
        }

        return MeshTokenUsageRecord(
            meshId: meshId,
            deviceId: devId,
            deviceName: rawName,
            platform: rawPlatform,
            promptTokens: prompt,
            outputTokens: output,
            thoughtTokens: thought,
            cachedTokens: cached,
            requestCount: reqCount,
            costUsd: cost,
            byModel: parsedModels,
            resetEpochMs: resetEpoch,
            updatedAtMs: updatedAt
        )
    }
}

/// Thread-safe local persistence & Last-Write-Wins CRDT sync store
/// wire-compatible with J.A.R.V.I.S. for Windows and Android (Unified Mesh v5.0.0).
final class JarvisStore: @unchecked Sendable {
    private struct PersistedData: Codable {
        var memories: [String: JarvisMemory] = [:]
        var protocols: [String: JarvisProtocol] = [:]
        var reminders: [String: JarvisReminder] = [:]
        var audits: [AuditLogEntry] = []
        var devices: [String: MeshDeviceRecord] = [:]
        var globalConfig: EncryptedGlobalConfig? = nil
        var conversationTail: EncryptedConversationTail? = nil
        var tokenUsage: [String: MeshTokenUsageRecord] = [:]
        var notes: [String: JarvisNote] = [:]

        enum CodingKeys: String, CodingKey {
            case memories, protocols, reminders, audits, devices, globalConfig, conversationTail, tokenUsage, notes
        }

        init() {}

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            memories = try c.decodeIfPresent([String: JarvisMemory].self, forKey: .memories) ?? [:]
            protocols = try c.decodeIfPresent([String: JarvisProtocol].self, forKey: .protocols) ?? [:]
            reminders = try c.decodeIfPresent([String: JarvisReminder].self, forKey: .reminders) ?? [:]
            audits = try c.decodeIfPresent([AuditLogEntry].self, forKey: .audits) ?? []
            devices = try c.decodeIfPresent([String: MeshDeviceRecord].self, forKey: .devices) ?? [:]
            globalConfig = try c.decodeIfPresent(EncryptedGlobalConfig.self, forKey: .globalConfig)
            conversationTail = try c.decodeIfPresent(EncryptedConversationTail.self, forKey: .conversationTail)
            tokenUsage = try c.decodeIfPresent([String: MeshTokenUsageRecord].self, forKey: .tokenUsage) ?? [:]
            notes = try c.decodeIfPresent([String: JarvisNote].self, forKey: .notes) ?? [:]
        }
    }

    private let lock = NSLock()
    private let fileURL: URL
    private var state: PersistedData
    var onMutation: (() -> Void)?
    var onSelfDeviceMerged: ((MeshDeviceRecord) -> Void)?
    var onGlobalConfigMerged: ((EncryptedGlobalConfig) -> Void)?
    var onConversationTailMerged: ((EncryptedConversationTail) -> Void)?
    var onNotesMerged: (() -> Void)?

    init(fileURL: URL? = nil) {
        if let custom = fileURL {
            self.fileURL = custom
        } else {
            let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
                ?? FileManager.default.temporaryDirectory
            let dir = support.appendingPathComponent("JarvisIOS", isDirectory: true)
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            self.fileURL = dir.appendingPathComponent("jarvis_store.json")
        }
        if let data = try? Data(contentsOf: self.fileURL),
           let decoded = try? JSONDecoder().decode(PersistedData.self, from: data) {
            self.state = decoded
        } else {
            self.state = PersistedData()
        }
        seedBuiltInProtocols()
    }

    private func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000.0)
    }

    private func seedBuiltInProtocols() {
        lock.lock()
        defer { lock.unlock() }
        let defaults: [(String, String, String, String)] = [
            (
                "Focus Protocol",
                "focus protocol",
                "Enter distraction-free focus mode across all linked mesh devices.",
                "Summarize urgent calendar events in the next 2 hours, pause media on other mesh devices, lower connected PC volume to 25%, enable DND on any capable phone peer, and announce Focus Protocol engaged."
            ),
            (
                "Study Mode",
                "study mode",
                "Coordinate quiet study across all online mesh devices.",
                "Pause media on all other mesh devices, enable DND on any capable phone peer, lower connected PC volume to 20%, and confirm Study Mode is active."
            ),
            (
                "Gaming Mode",
                "gaming mode",
                "Prepare linked PC and mobile devices for uninterrupted gaming.",
                "Enable DND or quiet mode on any capable mobile peer, mute non-gaming media on other mesh devices, and announce Gaming Mode engaged across the mesh."
            ),
            (
                "Bedtime",
                "bedtime",
                "Wind down every connected device and smart home for the night.",
                "Lock connected desktop and laptop PCs, pause media on all other mesh devices, enable DND on any capable phone peer, turn off smart-home/Alexa lights if configured, and bid goodnight."
            ),
            (
                "Morning Briefing",
                "morning briefing",
                "Read live weather, today's calendar events, active reminders, and device status.",
                "Deliver a crisp morning briefing with live local weather, today's calendar events, active reminders, and device battery status."
            ),
            (
                "Leaving Home",
                "leaving home",
                "Check live public transit or navigation, turn off smart lights, and lock linked PCs.",
                "Turn off smart-home/Alexa room lights if configured, check live public transit if a destination was mentioned, pause media on home devices, and lock all connected desktop/laptop PCs."
            )
        ]
        var changed = false
        for (name, trig, desc, prompt) in defaults {
            let key = trig.lowercased()
            if state.protocols[key] == nil {
                state.protocols[key] = JarvisProtocol(
                    name: name,
                    triggerPhrase: key,
                    description: desc,
                    commandPrompt: prompt,
                    isBuiltIn: true,
                    updatedAtMs: 1,
                    deleted: false
                )
                changed = true
            }
        }
        if changed { persistLocked() }
    }

    private func persistLocked() {
        if let data = try? JSONEncoder().encode(state) {
            try? data.write(to: fileURL, options: .atomic)
        }
    }

    // MARK: - Memories

    func listMemories() -> [JarvisMemory] {
        lock.lock()
        defer { lock.unlock() }
        return state.memories.values
            .filter { !$0.deleted }
            .sorted { $0.updatedAtMs > $1.updatedAtMs }
    }

    @discardableResult
    func upsertMemory(key: String, content: String, category: String = "general", updatedAtMs: Int64? = nil) -> JarvisMemory {
        let normKey = key.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let rec = JarvisMemory(
            key: normKey,
            content: content.trimmingCharacters(in: .whitespacesAndNewlines),
            category: category.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "general" : category,
            updatedAtMs: updatedAtMs ?? nowMs(),
            deleted: false
        )
        lock.lock()
        state.memories[normKey] = rec
        persistLocked()
        lock.unlock()
        onMutation?()
        return rec
    }

    func deleteMemory(key: String) -> Bool {
        let normKey = key.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        lock.lock()
        guard var existing = state.memories[normKey], !existing.deleted else {
            lock.unlock()
            return false
        }
        existing.deleted = true
        existing.updatedAtMs = nowMs()
        state.memories[normKey] = existing
        persistLocked()
        lock.unlock()
        onMutation?()
        return true
    }

    // MARK: - Protocols

    func listProtocols() -> [JarvisProtocol] {
        lock.lock()
        defer { lock.unlock() }
        return state.protocols.values
            .filter { !$0.deleted }
            .sorted {
                if $0.isBuiltIn != $1.isBuiltIn { return $0.isBuiltIn && !$1.isBuiltIn }
                return $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending
            }
    }

    @discardableResult
    func upsertProtocol(name: String, triggerPhrase: String, description: String, commandPrompt: String) -> JarvisProtocol {
        let trig = triggerPhrase.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let rec = JarvisProtocol(
            name: name.trimmingCharacters(in: .whitespacesAndNewlines),
            triggerPhrase: trig,
            description: description.trimmingCharacters(in: .whitespacesAndNewlines),
            commandPrompt: commandPrompt.trimmingCharacters(in: .whitespacesAndNewlines),
            isBuiltIn: false,
            updatedAtMs: nowMs(),
            deleted: false
        )
        lock.lock()
        state.protocols[trig] = rec
        persistLocked()
        lock.unlock()
        onMutation?()
        return rec
    }

    func deleteProtocol(triggerOrName: String) -> Bool {
        let q = triggerOrName.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        lock.lock()
        guard let matchKey = state.protocols.first(where: {
            !$0.value.deleted && !$0.value.isBuiltIn && ($0.key == q || $0.value.name.lowercased() == q)
        })?.key, var rec = state.protocols[matchKey] else {
            lock.unlock()
            return false
        }
        rec.deleted = true
        rec.updatedAtMs = nowMs()
        state.protocols[matchKey] = rec
        persistLocked()
        lock.unlock()
        onMutation?()
        return true
    }

    // MARK: - Reminders

    func listReminders(activeOnly: Bool = true) -> [JarvisReminder] {
        lock.lock()
        defer { lock.unlock() }
        return state.reminders.values
            .filter { !$0.deleted && (!activeOnly || $0.active) }
            .sorted { $0.triggerAtMs < $1.triggerAtMs }
    }

    @discardableResult
    func addReminder(
        title: String,
        message: String,
        triggerAtMs: Int64,
        repeatDaily: Bool = false,
        isBriefing: Bool = false,
        syncUid: String? = nil
    ) -> JarvisReminder {
        let uid = syncUid ?? "rem_\(UUID().uuidString.prefix(12).lowercased())"
        let rec = JarvisReminder(
            syncUid: uid,
            title: title.trimmingCharacters(in: .whitespacesAndNewlines),
            message: message.trimmingCharacters(in: .whitespacesAndNewlines),
            triggerAtMs: triggerAtMs,
            repeatDaily: repeatDaily,
            isBriefing: isBriefing,
            active: true,
            updatedAtMs: nowMs(),
            deleted: false
        )
        lock.lock()
        state.reminders[uid] = rec
        persistLocked()
        lock.unlock()
        onMutation?()
        return rec
    }

    func cancelReminder(syncUidOrTitle: String) -> Bool {
        let q = syncUidOrTitle.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        lock.lock()
        guard let matchKey = state.reminders.first(where: {
            !$0.value.deleted && ($0.key.lowercased() == q || $0.value.title.lowercased().contains(q))
        })?.key, var rec = state.reminders[matchKey] else {
            lock.unlock()
            return false
        }
        rec.active = false
        rec.deleted = true
        rec.updatedAtMs = nowMs()
        state.reminders[matchKey] = rec
        persistLocked()
        lock.unlock()
        onMutation?()
        return true
    }

    /// Marks a reminder as dismissed everywhere across the mesh (`dismissed_at_ms = now`, `active = false`).
    @discardableResult
    func dismissReminder(syncUidOrTitle: String) -> JarvisReminder? {
        let q = syncUidOrTitle.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        lock.lock()
        guard let matchKey = state.reminders.first(where: {
            !$0.value.deleted && ($0.key.lowercased() == q || $0.value.title.lowercased().contains(q))
        })?.key, var rec = state.reminders[matchKey] else {
            lock.unlock()
            return nil
        }
        let ts = max(rec.updatedAtMs + 1, nowMs())
        rec.dismissedAtMs = ts
        rec.active = false
        rec.updatedAtMs = ts
        state.reminders[matchKey] = rec
        persistLocked()
        lock.unlock()
        onMutation?()
        return rec
    }

    // MARK: - Smart Notes (CRDT Mesh-Synced Markdown Notes)

    @discardableResult
    func upsertNote(
        noteId: String? = nil,
        title: String,
        contentMd: String,
        notebook: String? = nil,
        tags: [String]? = nil,
        pinned: Bool? = nil,
        archived: Bool? = nil,
        sourceContext: String? = nil,
        updatedAtMs: Int64? = nil
    ) -> JarvisNote {
        let rawId = (noteId ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedId = rawId.isEmpty ? "note_\(UUID().uuidString.prefix(12).lowercased())" : rawId

        lock.lock()
        let existing = state.notes[resolvedId]
        let now = nowMs()
        let ts: Int64
        if let explicitTs = updatedAtMs {
            ts = explicitTs
        } else if let prev = existing {
            ts = max(prev.updatedAtMs + 1, now)
        } else {
            ts = now
        }
        let createdTs: Int64
        if let prev = existing, prev.createdAtMs > 0 {
            createdTs = prev.createdAtMs
        } else {
            createdTs = ts
        }

        let cleanTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        let finalTitle = cleanTitle.isEmpty ? (existing?.title ?? "Untitled Note") : cleanTitle

        let resolvedNotebook: String
        if let nb = notebook?.trimmingCharacters(in: .whitespacesAndNewlines), !nb.isEmpty {
            resolvedNotebook = nb
        } else if let prevNb = existing?.notebook, !prevNb.isEmpty {
            resolvedNotebook = prevNb
        } else {
            resolvedNotebook = "Inbox"
        }

        let resolvedTags: [String]
        if let explicitTags = tags {
            resolvedTags = JarvisNote.normalizeTags(explicitTags)
        } else if let prevTags = existing?.tags {
            resolvedTags = prevTags
        } else {
            resolvedTags = []
        }

        let resolvedPinned = pinned ?? existing?.pinned ?? false
        let resolvedArchived = archived ?? existing?.archived ?? false
        let resolvedSource = sourceContext ?? existing?.sourceContext ?? ""

        let rec = JarvisNote(
            noteId: resolvedId,
            title: finalTitle,
            notebook: resolvedNotebook,
            tags: resolvedTags,
            contentMd: contentMd,
            pinned: resolvedPinned,
            archived: resolvedArchived,
            deleted: false,
            sourceContext: resolvedSource,
            createdAtMs: createdTs,
            updatedAtMs: ts
        )
        state.notes[resolvedId] = rec
        persistLocked()
        lock.unlock()
        onMutation?()
        return rec
    }

    func getNote(noteId: String, includeDeleted: Bool = false) -> JarvisNote? {
        let cleanId = noteId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanId.isEmpty else { return nil }
        lock.lock()
        defer { lock.unlock() }
        guard let rec = state.notes[cleanId] else { return nil }
        if !includeDeleted && rec.deleted { return nil }
        return rec
    }

    func findNoteByTitle(_ title: String, includeArchived: Bool = false) -> JarvisNote? {
        let q = title.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !q.isEmpty else { return nil }
        lock.lock()
        defer { lock.unlock() }
        let candidates = state.notes.values.filter { !$0.deleted && (includeArchived || !$0.archived) }
        if let exact = candidates
            .filter({ $0.title.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == q })
            .sorted(by: { $0.updatedAtMs > $1.updatedAtMs })
            .first {
            return exact
        }
        return candidates
            .filter { $0.title.lowercased().contains(q) }
            .sorted { a, b in
                if a.pinned != b.pinned { return a.pinned && !b.pinned }
                return a.updatedAtMs > b.updatedAtMs
            }
            .first
    }

    func listNotes(
        notebook: String? = nil,
        query: String? = nil,
        includeArchived: Bool = false
    ) -> [JarvisNote] {
        let cleanNb = (notebook ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let cleanQ = (query ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        lock.lock()
        defer { lock.unlock() }
        return state.notes.values
            .filter { note in
                guard !note.deleted else { return false }
                if !includeArchived && note.archived { return false }
                if !cleanNb.isEmpty && cleanNb != "all" && note.notebook.lowercased() != cleanNb {
                    return false
                }
                if !cleanQ.isEmpty {
                    let hayTitle = note.title.lowercased()
                    let hayBody = note.contentMd.lowercased()
                    let hayNb = note.notebook.lowercased()
                    let hayTags = note.tags.joined(separator: " ").lowercased()
                    if !hayTitle.contains(cleanQ)
                        && !hayBody.contains(cleanQ)
                        && !hayNb.contains(cleanQ)
                        && !hayTags.contains(cleanQ) {
                        return false
                    }
                }
                return true
            }
            .sorted { a, b in
                if a.pinned != b.pinned { return a.pinned && !b.pinned }
                if a.updatedAtMs != b.updatedAtMs { return a.updatedAtMs > b.updatedAtMs }
                return a.title.localizedCaseInsensitiveCompare(b.title) == .orderedAscending
            }
    }

    func searchNotes(query: String, includeArchived: Bool = false) -> [JarvisNote] {
        let cleanQ = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !cleanQ.isEmpty else {
            return listNotes(includeArchived: includeArchived)
        }
        let tokens = cleanQ.split(whereSeparator: { $0.isWhitespace }).map(String.init).filter { !$0.isEmpty }
        lock.lock()
        defer { lock.unlock() }

        var scored: [(note: JarvisNote, score: Int)] = []
        for note in state.notes.values {
            guard !note.deleted, (includeArchived || !note.archived) else { continue }
            let titleLow = note.title.lowercased()
            let nbLow = note.notebook.lowercased()
            let tagsLow = note.tags.joined(separator: " ").lowercased()
            let bodyLow = note.contentMd.lowercased()

            var score = 0
            if titleLow == cleanQ { score += 100 }
            else if titleLow.contains(cleanQ) { score += 60 }
            if tagsLow.contains(cleanQ) { score += 40 }
            if nbLow.contains(cleanQ) { score += 25 }
            if bodyLow.contains(cleanQ) { score += 30 }

            if tokens.count > 1 {
                var matchedAll = true
                for tok in tokens {
                    if titleLow.contains(tok) {
                        score += 18
                    } else if tagsLow.contains(tok) {
                        score += 12
                    } else if nbLow.contains(tok) {
                        score += 8
                    } else if bodyLow.contains(tok) {
                        score += 6
                    } else {
                        matchedAll = false
                    }
                }
                if matchedAll { score += 25 }
            }

            if score > 0 {
                scored.append((note: note, score: score))
            }
        }

        return scored.sorted { a, b in
            if a.score != b.score { return a.score > b.score }
            if a.note.pinned != b.note.pinned { return a.note.pinned && !b.note.pinned }
            return a.note.updatedAtMs > b.note.updatedAtMs
        }.map(\.note)
    }

    @discardableResult
    func deleteNote(noteId: String) -> Bool {
        let cleanId = noteId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanId.isEmpty else { return false }
        lock.lock()
        guard var existing = state.notes[cleanId], !existing.deleted else {
            lock.unlock()
            return false
        }
        existing.deleted = true
        existing.updatedAtMs = max(existing.updatedAtMs + 1, nowMs())
        state.notes[cleanId] = existing
        persistLocked()
        lock.unlock()
        onMutation?()
        return true
    }

    func listAllNotesIncludingDeleted() -> [JarvisNote] {
        lock.lock()
        defer { lock.unlock() }
        return Array(state.notes.values)
    }

    // MARK: - Audit Logs

    func logAudit(toolName: String, riskLevel: RiskLevel, approved: Bool, success: Bool, summary: String) {
        let entry = AuditLogEntry(
            timestampMs: nowMs(),
            toolName: toolName,
            riskLevel: riskLevel,
            approved: approved,
            success: success,
            summary: String(summary.prefix(240))
        )
        lock.lock()
        state.audits.insert(entry, at: 0)
        if state.audits.count > 120 {
            state.audits = Array(state.audits.prefix(120))
        }
        persistLocked()
        lock.unlock()
    }

    func listAuditLogs(limit: Int = 50) -> [AuditLogEntry] {
        lock.lock()
        defer { lock.unlock() }
        return Array(state.audits.prefix(limit))
    }

    func clearAuditLogs() {
        lock.lock()
        state.audits.removeAll()
        persistLocked()
        lock.unlock()
    }

    // MARK: - Mesh Devices & Encrypted Global Config

    func listMeshDevices(includeRevoked: Bool = false) -> [MeshDeviceRecord] {
        lock.lock()
        defer { lock.unlock() }
        return state.devices.values
            .filter { includeRevoked || !$0.revoked }
            .sorted { a, b in
                if a.online != b.online { return a.online && !b.online }
                return a.displayName.localizedCaseInsensitiveCompare(b.displayName) == .orderedAscending
            }
    }

    func getMeshDevice(_ deviceId: String) -> MeshDeviceRecord? {
        lock.lock()
        defer { lock.unlock() }
        return state.devices[deviceId]
    }

    @discardableResult
    func upsertMeshDevice(_ record: MeshDeviceRecord, notify: Bool = true) -> MeshDeviceRecord {
        lock.lock()
        var rec = record
        if rec.updatedAtMs <= 0 {
            rec.updatedAtMs = nowMs()
        }
        state.devices[rec.deviceId] = rec
        persistLocked()
        lock.unlock()
        if notify { onMutation?() }
        return rec
    }

    @discardableResult
    func updateMeshDeviceProfile(
        deviceId: String,
        displayName: String? = nil,
        deviceType: DeviceType? = nil,
        perDeviceSettings: MeshDeviceSettings? = nil,
        revoked: Bool? = nil,
        updatedAtMs: Int64? = nil,
        notify: Bool = true
    ) -> MeshDeviceRecord? {
        lock.lock()
        guard var rec = state.devices[deviceId] else {
            lock.unlock()
            return nil
        }
        if let dn = displayName?.trimmingCharacters(in: .whitespacesAndNewlines), !dn.isEmpty {
            rec.displayName = dn
        }
        if let dt = deviceType {
            rec.deviceType = dt
        }
        if let pds = perDeviceSettings {
            rec.perDeviceSettings = pds
        }
        if let rev = revoked {
            rec.revoked = rev
        }
        let targetTs = updatedAtMs ?? nowMs()
        rec.updatedAtMs = max(rec.updatedAtMs + 1, targetTs)
        state.devices[deviceId] = rec
        persistLocked()
        lock.unlock()
        if notify { onMutation?() }
        return rec
    }

    func updateMeshDeviceRuntimeStatus(
        deviceId: String,
        online: Bool? = nil,
        batteryPct: Int? = nil,
        charging: Bool? = nil,
        lastSeenMs: Int64? = nil,
        lanUrls: [String]? = nil,
        vpnUrls: [String]? = nil,
        capabilities: [String]? = nil
    ) {
        lock.lock()
        guard var rec = state.devices[deviceId] else {
            lock.unlock()
            return
        }
        if let online { rec.online = online }
        if let batteryPct, batteryPct >= 0 { rec.batteryPct = batteryPct }
        if let charging { rec.charging = charging }
        if let lastSeenMs, lastSeenMs > rec.lastSeenMs { rec.lastSeenMs = lastSeenMs }
        if let lanUrls, !lanUrls.isEmpty { rec.lanUrls = lanUrls }
        if let vpnUrls, !vpnUrls.isEmpty { rec.vpnUrls = vpnUrls }
        if let capabilities, !capabilities.isEmpty { rec.capabilities = capabilities }
        state.devices[deviceId] = rec
        persistLocked()
        lock.unlock()
    }

    func getGlobalConfig() -> EncryptedGlobalConfig? {
        lock.lock()
        defer { lock.unlock() }
        return state.globalConfig
    }

    func setGlobalConfig(_ config: EncryptedGlobalConfig?, notify: Bool = true) {
        lock.lock()
        if let cfg = config {
            if let existing = state.globalConfig, existing.updatedAtMs > cfg.updatedAtMs {
                lock.unlock()
                return
            }
            state.globalConfig = cfg
        } else {
            state.globalConfig = nil
        }
        persistLocked()
        lock.unlock()
        if notify { onMutation?() }
    }

    func getConversationTail() -> EncryptedConversationTail? {
        lock.lock()
        defer { lock.unlock() }
        return state.conversationTail
    }

    func setConversationTail(_ tail: EncryptedConversationTail?, notify: Bool = true) {
        lock.lock()
        if let t = tail {
            if let existing = state.conversationTail, existing.updatedAtMs > t.updatedAtMs {
                lock.unlock()
                return
            }
            state.conversationTail = t
        } else {
            state.conversationTail = nil
        }
        persistLocked()
        lock.unlock()
        if notify { onMutation?() }
    }

    func clearMeshData(preservingSelfDeviceId: String? = nil) {
        lock.lock()
        if let selfId = preservingSelfDeviceId, let selfRec = state.devices[selfId] {
            var kept = selfRec
            kept.revoked = false
            kept.online = true
            state.devices = [selfId: kept]
        } else {
            state.devices.removeAll()
        }
        state.globalConfig = nil
        state.conversationTail = nil
        persistLocked()
        lock.unlock()
    }

    // MARK: - CRDT Per-Mesh Token Usage Ledger (`PRIMARY KEY (mesh_id, device_id)`)

    static func normalizeMeshId(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? "standalone" : trimmed
    }

    private static func tokenUsageCompositeKey(meshId: String, deviceId: String) -> String {
        "\(normalizeMeshId(meshId))::\(deviceId)"
    }

    func recordTokenUsage(
        meshId: String,
        deviceId: String,
        deviceName: String,
        platform: String,
        model: String,
        promptTokens: Int64,
        outputTokens: Int64,
        thoughtTokens: Int64 = 0,
        cachedTokens: Int64 = 0,
        costUsd: Double
    ) {
        let normMesh = Self.normalizeMeshId(meshId)
        let normDev = deviceId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !normDev.isEmpty else { return }

        let safePrompt = max(Int64(0), promptTokens)
        let safeOutput = max(Int64(0), outputTokens)
        let safeThought = max(Int64(0), thoughtTokens)
        let safeCached = min(safePrompt, max(Int64(0), cachedTokens))
        let safeCost = max(0.0, costUsd)
        guard safePrompt > 0 || safeOutput > 0 || safeThought > 0 || safeCached > 0 || safeCost > 0.0 else {
            return
        }

        let cleanName = deviceName.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanPlat = platform.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let rawModel = model.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanModel = rawModel.isEmpty ? "unknown" : rawModel
        let key = Self.tokenUsageCompositeKey(meshId: normMesh, deviceId: normDev)

        lock.lock()
        var meshResetEpoch: Int64 = 0
        for existingRow in state.tokenUsage.values where existingRow.meshId == normMesh {
            if existingRow.resetEpochMs > meshResetEpoch {
                meshResetEpoch = existingRow.resetEpochMs
            }
        }

        var rec: MeshTokenUsageRecord
        if let existing = state.tokenUsage[key] {
            rec = existing
            if rec.resetEpochMs < meshResetEpoch {
                rec.promptTokens = 0
                rec.outputTokens = 0
                rec.thoughtTokens = 0
                rec.cachedTokens = 0
                rec.requestCount = 0
                rec.costUsd = 0.0
                rec.byModel = [:]
                rec.resetEpochMs = meshResetEpoch
            }
        } else {
            rec = MeshTokenUsageRecord(
                meshId: normMesh,
                deviceId: normDev,
                deviceName: cleanName.isEmpty ? normDev : cleanName,
                platform: cleanPlat.isEmpty ? "unknown" : cleanPlat,
                resetEpochMs: meshResetEpoch,
                updatedAtMs: 0
            )
        }

        if !cleanName.isEmpty {
            rec.deviceName = cleanName
        }
        if !cleanPlat.isEmpty {
            rec.platform = cleanPlat
        }
        rec.promptTokens += safePrompt
        rec.outputTokens += safeOutput
        rec.thoughtTokens += safeThought
        rec.cachedTokens += safeCached
        rec.requestCount += 1
        rec.costUsd += safeCost

        var modelEntry = rec.byModel[cleanModel] ?? MeshTokenModelBreakdown()
        modelEntry.promptTokens += safePrompt
        modelEntry.outputTokens += safeOutput
        modelEntry.thoughtTokens += safeThought
        modelEntry.cachedTokens += safeCached
        modelEntry.requestCount += 1
        modelEntry.costUsd += safeCost
        rec.byModel[cleanModel] = modelEntry

        rec.updatedAtMs = max(rec.updatedAtMs + 1, nowMs())
        state.tokenUsage[key] = rec
        persistLocked()
        lock.unlock()
    }

    func meshTokenUsageSummary(meshId: String) -> MeshTokenUsageSummary {
        let normMesh = Self.normalizeMeshId(meshId)
        lock.lock()
        let matchingRows = state.tokenUsage.values.filter { $0.meshId == normMesh }
        lock.unlock()

        var maxResetEpoch: Int64 = 0
        for row in matchingRows {
            if row.resetEpochMs > maxResetEpoch {
                maxResetEpoch = row.resetEpochMs
            }
        }

        var totalPrompt: Int64 = 0
        var totalOutput: Int64 = 0
        var totalThought: Int64 = 0
        var totalCached: Int64 = 0
        var totalRequests: Int64 = 0
        var totalCostUsd: Double = 0.0
        var deviceRows: [DeviceTokenUsageRow] = []
        var aggregatedModels: [String: MeshTokenModelBreakdown] = [:]

        for row in matchingRows where row.resetEpochMs >= maxResetEpoch {
            totalPrompt += row.promptTokens
            totalOutput += row.outputTokens
            totalThought += row.thoughtTokens
            totalCached += row.cachedTokens
            totalRequests += row.requestCount
            totalCostUsd += row.costUsd

            if row.requestCount > 0 || row.totalTokens > 0 || row.costUsd > 0.0 {
                deviceRows.append(
                    DeviceTokenUsageRow(
                        deviceId: row.deviceId,
                        deviceName: row.deviceName,
                        platform: row.platform,
                        promptTokens: row.promptTokens,
                        outputTokens: row.outputTokens,
                        thoughtTokens: row.thoughtTokens,
                        cachedTokens: row.cachedTokens,
                        requestCount: row.requestCount,
                        costUsd: row.costUsd,
                        updatedAtMs: row.updatedAtMs
                    )
                )
            }

            for (modelName, m) in row.byModel {
                var acc = aggregatedModels[modelName] ?? MeshTokenModelBreakdown()
                acc.promptTokens += m.promptTokens
                acc.outputTokens += m.outputTokens
                acc.thoughtTokens += m.thoughtTokens
                acc.cachedTokens += m.cachedTokens
                acc.requestCount += m.requestCount
                acc.costUsd += m.costUsd
                aggregatedModels[modelName] = acc
            }
        }

        deviceRows.sort { a, b in
            if a.costUsd != b.costUsd { return a.costUsd > b.costUsd }
            if a.totalTokens != b.totalTokens { return a.totalTokens > b.totalTokens }
            return a.deviceName.localizedCaseInsensitiveCompare(b.deviceName) == .orderedAscending
        }

        let modelRows: [ModelTokenUsageRow] = aggregatedModels.compactMap { (modelName, m) -> ModelTokenUsageRow? in
            let tot = m.promptTokens + m.outputTokens + m.thoughtTokens
            guard m.requestCount > 0 || tot > 0 || m.costUsd > 0.0 else { return nil }
            return ModelTokenUsageRow(
                model: modelName,
                promptTokens: m.promptTokens,
                outputTokens: m.outputTokens,
                thoughtTokens: m.thoughtTokens,
                cachedTokens: m.cachedTokens,
                requestCount: m.requestCount,
                costUsd: m.costUsd
            )
        }.sorted { a, b in
            if a.costUsd != b.costUsd { return a.costUsd > b.costUsd }
            if a.totalTokens != b.totalTokens { return a.totalTokens > b.totalTokens }
            return a.model.localizedCaseInsensitiveCompare(b.model) == .orderedAscending
        }

        return MeshTokenUsageSummary(
            meshId: normMesh,
            promptTokens: totalPrompt,
            outputTokens: totalOutput,
            thoughtTokens: totalThought,
            cachedTokens: totalCached,
            requestCount: totalRequests,
            costUsd: totalCostUsd,
            resetEpochMs: maxResetEpoch,
            devices: deviceRows,
            models: modelRows
        )
    }

    /// Resets all token counters for `meshId` by bumping `reset_epoch_ms` and retaining a zeroed self row
    /// so the reset propagates cleanly to every peer in the mesh on sync.
    @discardableResult
    func resetMeshTokenUsage(
        meshId: String,
        selfDeviceId: String,
        selfDeviceName: String,
        platform: String
    ) -> Int64 {
        let normMesh = Self.normalizeMeshId(meshId)
        let normSelfId = selfDeviceId.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanSelfName = selfDeviceName.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanPlat = platform.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()

        lock.lock()
        var maxEpoch: Int64 = 0
        var maxUpdated: Int64 = 0
        for row in state.tokenUsage.values where row.meshId == normMesh {
            if row.resetEpochMs > maxEpoch { maxEpoch = row.resetEpochMs }
            if row.updatedAtMs > maxUpdated { maxUpdated = row.updatedAtMs }
        }
        let resetTs = max(nowMs(), max(maxEpoch + 1, maxUpdated + 1))

        let keysToZero: [String] = state.tokenUsage.compactMap { (entry: (key: String, value: MeshTokenUsageRecord)) -> String? in
            entry.value.meshId == normMesh ? entry.key : nil
        }
        for key in keysToZero {
            if var row = state.tokenUsage[key] {
                row.promptTokens = 0
                row.outputTokens = 0
                row.thoughtTokens = 0
                row.cachedTokens = 0
                row.requestCount = 0
                row.costUsd = 0.0
                row.byModel = [:]
                row.resetEpochMs = resetTs
                row.updatedAtMs = resetTs
                state.tokenUsage[key] = row
            }
        }

        if !normSelfId.isEmpty {
            let selfKey = Self.tokenUsageCompositeKey(meshId: normMesh, deviceId: normSelfId)
            state.tokenUsage[selfKey] = MeshTokenUsageRecord(
                meshId: normMesh,
                deviceId: normSelfId,
                deviceName: cleanSelfName.isEmpty ? normSelfId : cleanSelfName,
                platform: cleanPlat.isEmpty ? "unknown" : cleanPlat,
                promptTokens: 0,
                outputTokens: 0,
                thoughtTokens: 0,
                cachedTokens: 0,
                requestCount: 0,
                costUsd: 0.0,
                byModel: [:],
                resetEpochMs: resetTs,
                updatedAtMs: resetTs
            )
        }

        persistLocked()
        lock.unlock()
        return resetTs
    }

    // MARK: - CRDT Snapshot Export & Merge (Wire-compatible with Windows & Android)

    func exportSyncSnapshot() -> [String: Any] {
        lock.lock()
        defer { lock.unlock() }
        let mems: [[String: Any]] = state.memories.values.map { m in
            [
                "mem_key": m.key,
                "content": m.content,
                "category": m.category,
                "updated_at_ms": m.updatedAtMs,
                "deleted": m.deleted ? 1 : 0
            ]
        }
        let protos: [[String: Any]] = state.protocols.values.filter { !$0.isBuiltIn }.map { p in
            [
                "name": p.name,
                "trigger_phrase": p.triggerPhrase,
                "description": p.description,
                "command_prompt": p.commandPrompt,
                "is_built_in": 0,
                "updated_at_ms": p.updatedAtMs,
                "deleted": p.deleted ? 1 : 0
            ]
        }
        let rems: [[String: Any]] = state.reminders.values.map { r in
            [
                "sync_uid": r.syncUid,
                "title": r.title,
                "message": r.message,
                "trigger_at_ms": r.triggerAtMs,
                "repeat_daily": r.repeatDaily ? 1 : 0,
                "is_briefing": r.isBriefing ? 1 : 0,
                "active": r.active ? 1 : 0,
                "dismissed_at_ms": r.dismissedAtMs,
                "updated_at_ms": r.updatedAtMs,
                "deleted": r.deleted ? 1 : 0
            ]
        }
        let devs: [[String: Any]] = state.devices.values.map { $0.toWireDict() }
        let tokenRows: [[String: Any]] = state.tokenUsage.values.map { $0.toWireDict() }
        let noteRows: [[String: Any]] = state.notes.values.map { $0.toWireDict() }
        var out: [String: Any] = [
            "memories": mems,
            "protocols": protos,
            "reminders": rems,
            "devices": devs,
            "token_usage": tokenRows,
            "notes": noteRows
        ]
        if let gc = state.globalConfig {
            out["global_config"] = gc.toWireDict()
        }
        if let tail = state.conversationTail {
            out["conversation_tail"] = tail.toWireDict()
        }
        return out
    }

    @discardableResult
    func mergeSyncSnapshot(_ snapshot: [String: Any], selfDeviceId: String? = nil) -> Int {
        mergeSyncSnapshotDetailed(snapshot, selfDeviceId: selfDeviceId).changedCount
    }

    @discardableResult
    func mergeSyncSnapshotDetailed(_ snapshot: [String: Any], selfDeviceId: String? = nil) -> SyncMergeOutcome {
        lock.lock()
        var outcome = SyncMergeOutcome()

        if let mems = snapshot["memories"] as? [[String: Any]] {
            for item in mems {
                guard let rawKey = (item["mem_key"] as? String) ?? (item["key"] as? String) else { continue }
                let key = rawKey.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                guard !key.isEmpty else { continue }
                let remoteTs = Self.int64Value(item["updated_at_ms"])
                if let local = state.memories[key], local.updatedAtMs >= remoteTs { continue }
                let rec = JarvisMemory(
                    key: key,
                    content: (item["content"] as? String) ?? "",
                    category: (item["category"] as? String) ?? "general",
                    updatedAtMs: remoteTs,
                    deleted: Self.boolFlag(item["deleted"])
                )
                state.memories[key] = rec
                outcome.changedCount += 1
            }
        }

        if let protos = snapshot["protocols"] as? [[String: Any]] {
            for item in protos {
                guard let rawTrig = item["trigger_phrase"] as? String else { continue }
                let trig = rawTrig.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                guard !trig.isEmpty else { continue }
                if let local = state.protocols[trig], local.isBuiltIn { continue }
                let remoteTs = Self.int64Value(item["updated_at_ms"])
                if let local = state.protocols[trig], local.updatedAtMs >= remoteTs { continue }
                let rec = JarvisProtocol(
                    name: (item["name"] as? String) ?? trig,
                    triggerPhrase: trig,
                    description: (item["description"] as? String) ?? "",
                    commandPrompt: (item["command_prompt"] as? String) ?? "",
                    isBuiltIn: false,
                    updatedAtMs: remoteTs,
                    deleted: Self.boolFlag(item["deleted"])
                )
                state.protocols[trig] = rec
                outcome.changedCount += 1
            }
        }

        if let rems = snapshot["reminders"] as? [[String: Any]] {
            for item in rems {
                guard let uid = item["sync_uid"] as? String, !uid.isEmpty else { continue }
                let remoteTs = Self.int64Value(item["updated_at_ms"])
                if let local = state.reminders[uid], local.updatedAtMs >= remoteTs { continue }
                let rec = JarvisReminder(
                    syncUid: uid,
                    title: (item["title"] as? String) ?? "Reminder",
                    message: (item["message"] as? String) ?? "",
                    triggerAtMs: Self.int64Value(item["trigger_at_ms"]),
                    repeatDaily: Self.boolFlag(item["repeat_daily"]),
                    isBriefing: Self.boolFlag(item["is_briefing"]),
                    active: Self.boolFlag(item["active"], defaultValue: true),
                    dismissedAtMs: Self.int64Value(item["dismissed_at_ms"]),
                    updatedAtMs: remoteTs,
                    deleted: Self.boolFlag(item["deleted"])
                )
                state.reminders[uid] = rec
                outcome.changedCount += 1
                outcome.remindersChanged = true
                if rec.dismissedAtMs > 0 || !rec.active || rec.deleted {
                    outcome.dismissedReminderUids.append(uid)
                }
            }
        }

        if let devs = snapshot["devices"] as? [[String: Any]] {
            for item in devs {
                guard var remote = MeshDeviceRecord.fromWireDict(item) else { continue }
                if let local = state.devices[remote.deviceId] {
                    if remote.updatedAtMs > local.updatedAtMs {
                        remote.online = local.online || remote.online
                        if remote.lanUrls.isEmpty { remote.lanUrls = local.lanUrls }
                        if remote.vpnUrls.isEmpty { remote.vpnUrls = local.vpnUrls }
                        if remote.capabilities.isEmpty { remote.capabilities = local.capabilities }
                        state.devices[remote.deviceId] = remote
                        outcome.changedCount += 1
                        outcome.devicesChanged = true
                        if let selfId = selfDeviceId, remote.deviceId == selfId {
                            outcome.updatedSelfDevice = remote
                        }
                    } else if remote.lastSeenMs > local.lastSeenMs {
                        var refreshed = local
                        refreshed.lastSeenMs = remote.lastSeenMs
                        if remote.batteryPct >= 0 { refreshed.batteryPct = remote.batteryPct }
                        refreshed.charging = remote.charging
                        if !remote.lanUrls.isEmpty { refreshed.lanUrls = remote.lanUrls }
                        if !remote.vpnUrls.isEmpty { refreshed.vpnUrls = remote.vpnUrls }
                        if !remote.capabilities.isEmpty { refreshed.capabilities = remote.capabilities }
                        state.devices[remote.deviceId] = refreshed
                    }
                } else {
                    state.devices[remote.deviceId] = remote
                    outcome.changedCount += 1
                    outcome.devicesChanged = true
                    if let selfId = selfDeviceId, remote.deviceId == selfId {
                        outcome.updatedSelfDevice = remote
                    }
                }
            }
        }

        if let gcDict = snapshot["global_config"] as? [String: Any],
           let remoteGc = EncryptedGlobalConfig.fromWireDict(gcDict) {
            if let localGc = state.globalConfig {
                if remoteGc.updatedAtMs > localGc.updatedAtMs {
                    state.globalConfig = remoteGc
                    outcome.changedCount += 1
                    outcome.updatedGlobalConfig = remoteGc
                }
            } else {
                state.globalConfig = remoteGc
                outcome.changedCount += 1
                outcome.updatedGlobalConfig = remoteGc
            }
        }

        if let tailDict = snapshot["conversation_tail"] as? [String: Any],
           let remoteTail = EncryptedConversationTail.fromWireDict(tailDict) {
            if let localTail = state.conversationTail {
                if remoteTail.updatedAtMs > localTail.updatedAtMs {
                    state.conversationTail = remoteTail
                    outcome.changedCount += 1
                    outcome.updatedConversationTail = remoteTail
                }
            } else {
                state.conversationTail = remoteTail
                outcome.changedCount += 1
                outcome.updatedConversationTail = remoteTail
            }
        }

        if let rawUsageList = snapshot["token_usage"] as? [[String: Any]] {
            var incomingByMesh: [String: [MeshTokenUsageRecord]] = [:]
            for item in rawUsageList {
                guard let parsed = MeshTokenUsageRecord.fromWireDict(item) else { continue }
                incomingByMesh[parsed.meshId, default: []].append(parsed)
            }

            for (meshId, remoteRows) in incomingByMesh {
                var localMaxReset: Int64 = 0
                for localRow in state.tokenUsage.values where localRow.meshId == meshId {
                    if localRow.resetEpochMs > localMaxReset {
                        localMaxReset = localRow.resetEpochMs
                    }
                }
                var remoteMaxReset: Int64 = 0
                for r in remoteRows {
                    if r.resetEpochMs > remoteMaxReset {
                        remoteMaxReset = r.resetEpochMs
                    }
                }

                // Reset-epoch dominance: a newer remote reset zeroes all local rows for this mesh_id
                if remoteMaxReset > localMaxReset {
                    let localKeys: [String] = state.tokenUsage.compactMap { (entry: (key: String, value: MeshTokenUsageRecord)) -> String? in
                        entry.value.meshId == meshId ? entry.key : nil
                    }
                    for key in localKeys {
                        if var row = state.tokenUsage[key] {
                            row.promptTokens = 0
                            row.outputTokens = 0
                            row.thoughtTokens = 0
                            row.cachedTokens = 0
                            row.requestCount = 0
                            row.costUsd = 0.0
                            row.byModel = [:]
                            row.resetEpochMs = remoteMaxReset
                            row.updatedAtMs = remoteMaxReset
                            state.tokenUsage[key] = row
                        }
                    }
                    outcome.changedCount += 1
                    outcome.tokenUsageChanged = true
                }

                let effectiveReset = max(localMaxReset, remoteMaxReset)

                for var remote in remoteRows {
                    // Reject stale pre-reset records so old counts never resurrect
                    if remote.resetEpochMs < effectiveReset {
                        continue
                    }
                    remote.resetEpochMs = effectiveReset
                    let key = Self.tokenUsageCompositeKey(meshId: meshId, deviceId: remote.deviceId)

                    if let local = state.tokenUsage[key] {
                        // Identical record -> idempotent no-op
                        if local == remote {
                            continue
                        }
                        if let selfId = selfDeviceId, !selfId.isEmpty, remote.deviceId == selfId {
                            // Never let a peer echo shrink or double-count our own live counters within the same epoch
                            let strictlyAhead = remote.updatedAtMs > local.updatedAtMs
                                && (remote.totalTokens > local.totalTokens || remote.requestCount > local.requestCount)
                            if strictlyAhead {
                                state.tokenUsage[key] = remote
                                outcome.changedCount += 1
                                outcome.tokenUsageChanged = true
                            }
                            continue
                        }

                        let remoteNewer = remote.updatedAtMs > local.updatedAtMs
                            || (remote.updatedAtMs == local.updatedAtMs && (remote.requestCount > local.requestCount || remote.totalTokens > local.totalTokens))
                        if remoteNewer {
                            state.tokenUsage[key] = remote
                            outcome.changedCount += 1
                            outcome.tokenUsageChanged = true
                        }
                    } else {
                        state.tokenUsage[key] = remote
                        outcome.changedCount += 1
                        outcome.tokenUsageChanged = true
                    }
                }
            }
        }

        if let rawNotes = snapshot["notes"] as? [[String: Any]] {
            for item in rawNotes {
                guard let remote = JarvisNote.fromWireDict(item) else { continue }
                if let local = state.notes[remote.noteId] {
                    guard remote.updatedAtMs > local.updatedAtMs else { continue }
                    state.notes[remote.noteId] = remote
                    outcome.changedCount += 1
                    outcome.notesChanged = true
                } else {
                    state.notes[remote.noteId] = remote
                    outcome.changedCount += 1
                    outcome.notesChanged = true
                }
            }
        }

        if outcome.changedCount > 0 { persistLocked() }
        let selfCb = onSelfDeviceMerged
        let gcCb = onGlobalConfigMerged
        let tailCb = onConversationTailMerged
        let notesCb = onNotesMerged
        lock.unlock()

        if let updatedSelf = outcome.updatedSelfDevice {
            selfCb?(updatedSelf)
        }
        if let updatedGc = outcome.updatedGlobalConfig {
            gcCb?(updatedGc)
        }
        if let updatedTail = outcome.updatedConversationTail {
            tailCb?(updatedTail)
        }
        if outcome.notesChanged {
            notesCb?()
        }
        return outcome
    }

    fileprivate static func int64InDict(_ dict: [String: Any], keys: [String]) -> Int64 {
        for key in keys {
            if let raw = dict[key] {
                return int64Value(raw)
            }
        }
        return 0
    }

    fileprivate static func doubleInDict(_ dict: [String: Any], keys: [String]) -> Double {
        for key in keys {
            if let raw = dict[key] {
                if let d = raw as? Double { return d }
                if let f = raw as? Float { return Double(f) }
                if let i = raw as? Int { return Double(i) }
                if let i64 = raw as? Int64 { return Double(i64) }
                if let n = raw as? NSNumber { return n.doubleValue }
                if let s = raw as? String, let v = Double(s.trimmingCharacters(in: .whitespacesAndNewlines)) {
                    return v
                }
            }
        }
        return 0.0
    }

    private static func int64Value(_ raw: Any?) -> Int64 {
        if let n = raw as? Int64 { return n }
        if let n = raw as? Int { return Int64(n) }
        if let n = raw as? NSNumber { return n.int64Value }
        if let s = raw as? String, let v = Int64(s) { return v }
        return 0
    }

    private static func boolFlag(_ raw: Any?, defaultValue: Bool = false) -> Bool {
        if let b = raw as? Bool { return b }
        if let n = raw as? NSNumber { return n.intValue != 0 }
        if let s = raw as? String { return s == "1" || s.lowercased() == "true" }
        return defaultValue
    }
}
