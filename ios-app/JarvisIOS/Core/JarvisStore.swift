import Foundation

struct SyncMergeOutcome: Equatable, Sendable {
    var changedCount: Int = 0
    var updatedSelfDevice: MeshDeviceRecord? = nil
    var updatedGlobalConfig: EncryptedGlobalConfig? = nil
    var updatedConversationTail: EncryptedConversationTail? = nil
    var dismissedReminderUids: [String] = []
    var devicesChanged: Bool = false
    var remindersChanged: Bool = false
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

        enum CodingKeys: String, CodingKey {
            case memories, protocols, reminders, audits, devices, globalConfig, conversationTail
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
        }
    }

    private let lock = NSLock()
    private let fileURL: URL
    private var state: PersistedData
    var onMutation: (() -> Void)?
    var onSelfDeviceMerged: ((MeshDeviceRecord) -> Void)?
    var onGlobalConfigMerged: ((EncryptedGlobalConfig) -> Void)?
    var onConversationTailMerged: ((EncryptedConversationTail) -> Void)?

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
        var out: [String: Any] = [
            "memories": mems,
            "protocols": protos,
            "reminders": rems,
            "devices": devs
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
    func mergeSyncSnapshot(_ snapshot: [String: Any]) -> Int {
        mergeSyncSnapshotDetailed(snapshot, selfDeviceId: nil).changedCount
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

        if outcome.changedCount > 0 { persistLocked() }
        let selfCb = onSelfDeviceMerged
        let gcCb = onGlobalConfigMerged
        let tailCb = onConversationTailMerged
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
        return outcome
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
