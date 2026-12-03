import Foundation

/// Thread-safe local persistence & Last-Write-Wins CRDT sync store
/// wire-compatible with J.A.R.V.I.S. for Windows and Android.
final class JarvisStore: @unchecked Sendable {
    private struct PersistedData: Codable {
        var memories: [String: JarvisMemory] = [:]
        var protocols: [String: JarvisProtocol] = [:]
        var reminders: [String: JarvisReminder] = [:]
        var audits: [AuditLogEntry] = []
    }

    private let lock = NSLock()
    private let fileURL: URL
    private var state: PersistedData
    var onMutation: (() -> Void)?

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
                "Enter distraction-free focus mode and optionally coordinate with a linked Windows PC.",
                "Summarize any urgent calendar events in the next 2 hours, lower PC volume to 25% if a Windows PC is linked, and announce Focus Protocol engaged."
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
                "Check live public transit or navigation, turn off smart lights if configured, and lock linked PC.",
                "Turn off smart-home/Alexa room lights if configured, check live public transit if a destination was mentioned, and lock the linked Windows PC if connected."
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
                "updated_at_ms": r.updatedAtMs,
                "deleted": r.deleted ? 1 : 0
            ]
        }
        return [
            "memories": mems,
            "protocols": protos,
            "reminders": rems
        ]
    }

    @discardableResult
    func mergeSyncSnapshot(_ snapshot: [String: Any]) -> Int {
        lock.lock()
        defer { lock.unlock() }
        var changed = 0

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
                changed += 1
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
                changed += 1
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
                    updatedAtMs: remoteTs,
                    deleted: Self.boolFlag(item["deleted"])
                )
                state.reminders[uid] = rec
                changed += 1
            }
        }

        if changed > 0 { persistLocked() }
        return changed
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
