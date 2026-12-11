import Foundation
import Network
import Photos
import UIKit
import UserNotifications

struct MeshResolveOutcome: Equatable, Sendable {
    let targets: [MeshDeviceRecord]
    let fallbackFromPriorityName: String?
    let offlinePriorityName: String?
}

/// Native iOS/iPadOS Multi-Host N-Device J.A.R.V.I.S. Mesh v5.0.0 Client:
/// - Simultaneous WebSocket connections to ALL reachable mesh hosts (Desktop PC, Laptop PC, Android LAN host)
///   with automatic failover and `/ws/mesh` -> legacy `/ws/phone` fallback
/// - Dual Bonjour mDNS browsing (`_jarvis-mesh._tcp` + `_jarvis-link._tcp`) + stored LAN & Tailscale VPN roaming
/// - Loop-free mesh envelope routing (`msg_id`, `mesh_id`, `from_device_id`, `to_device_id`, `ttl`) with 60s dedup
/// - Universal 1-Scan QR pairing (`jarvis-mesh://v2` + legacy `jarvis-pair://v1`) with AES-256-GCM bootstrap
/// - End-to-end encrypted `global_config` sync + CRDT `mesh_devices` remote self-edit & revocation
/// - Targeted cross-device tool relay, bidirectional confirmation passthrough, and synced cancel
final class PcLinkClient: @unchecked Sendable {
    private final class PeerSocket {
        let endpointKey: String
        let task: URLSessionWebSocketTask
        var peerDeviceId: String = ""
        var peerName: String = ""
        var peerPlatform: String = ""
        var peerDeviceType: DeviceType = .desktop
        var connected: Bool = false
        var isLegacyEndpoint: Bool = false
        var receivedAnyMessage: Bool = false

        init(endpointKey: String, task: URLSessionWebSocketTask, isLegacyEndpoint: Bool = false) {
            self.endpointKey = endpointKey
            self.task = task
            self.isLegacyEndpoint = isLegacyEndpoint
        }
    }

    private final class PendingRelayEntry {
        let continuation: CheckedContinuation<(Bool, String, [String: Any]?), Never>
        var lastActivity: Date
        let startedAt: Date
        let idleTimeoutSec: Double
        let hardCapSec: Double

        init(
            continuation: CheckedContinuation<(Bool, String, [String: Any]?), Never>,
            idleTimeoutSec: Double,
            hardCapSec: Double
        ) {
            self.continuation = continuation
            let now = Date()
            self.lastActivity = now
            self.startedAt = now
            self.idleTimeoutSec = idleTimeoutSec
            self.hardCapSec = hardCapSec
        }
    }

    private let keychain: KeychainStore
    private let store: JarvisStore
    private let soundFX: StarkSoundEffects
    var onSettingsUpdated: ((JarvisSettings) -> Void)?

    private let lock = NSLock()
    private var peerSockets: [String: PeerSocket] = [:]
    private var discoveredEndpoints: Set<String> = []
    private var legacyFallbackEndpoints: Set<String> = []
    private var browsers: [NWBrowser] = []
    private var reconnectTask: Task<Void, Never>?
    private var heartbeatTask: Task<Void, Never>?
    private var activePcDirectiveDepth: Int = 0
    private var activeRemoteConfirmId: String?
    private var activeRemoteConfirmOriginDeviceId: String?
    private var seenMsgIds: [String: Date] = [:]
    private var pendingRelays: [String: PendingRelayEntry] = [:]
    private var recentWakeClaims: [WakeClaim] = []
    private var lastReceivedClipboardHash: String = ""
    private var lastPushedClipboardHash: String = ""
    private var cachedConversationTurns: [MeshConversationTurn] = []
    private var activeLocalHostPort: UInt16? = nil
    private var selfPlatformName: String = DeviceType.detectApplePlatformNonIsolated()

    var onStatusChange: ((PcLinkStatus) -> Void)?
    var onRemoteDirective: ((String) async -> String)?
    /// Detailed remote directive callback: `(directive, originDeviceId, requestId, speakOnTarget, resetSession, liveCaller)`.
    var onRemoteDirectiveDetailed: ((String, String, String, Bool, Bool, Bool) async -> String)?
    var onRemoteCancel: (() -> Void)?
    var onRemoteConfirmPrompt: ((String, String) async -> Bool)?
    /// Detailed remote confirmation prompt callback: `(toolName, summary, remoteDeviceName)`.
    var onRemoteConfirmPromptDetailed: ((String, String, String) async -> Bool)?
    var onRemoteConfirmReply: ((Bool) -> Void)?
    /// Detailed remote confirmation reply callback: `(confirmId, approved)`.
    var onRemoteConfirmReplyWithId: ((String, Bool) -> Void)?
    var onSyncMerged: (() -> Void)?
    var onMeshEvent: ((String) -> Void)?
    var onIntercomReceived: ((String, String, String, Bool) -> Void)?
    var onMediaPauseRequested: (() -> Void)?

    // v5.3.0 Universal Remote Tool RPC & Live Progress callbacks
    var localToolNamesProvider: (() -> [String])?
    var onListLocalTools: ((String?) -> (String, [[String: Any]]))?
    var onInvokeLocalTool: ((String, [String: Any], String, Bool) async -> (Bool, String, [String: Any]?))?
    var onConfirmRemoteAction: ((String, Bool) async -> (Bool, String))?
    /// Live remote progress callback: `(requestId, peerName, detail, step, maxSteps)`.
    var onRelayProgressReceived: ((String, String, String, Int, Int) -> Void)?

    private var currentStatus = PcLinkStatus()

    init(
        keychain: KeychainStore,
        store: JarvisStore,
        soundFX: StarkSoundEffects
    ) {
        self.keychain = keychain
        self.store = store
        self.soundFX = soundFX
    }

    func setSelfPlatform(_ platform: String) {
        withLock { selfPlatformName = platform }
    }

    func currentSelfPlatform() -> String {
        withLock { selfPlatformName }
    }

    func setActiveLocalHostPort(_ port: UInt16?) {
        withLock { activeLocalHostPort = port }
        Task { [weak self] in
            _ = await self?.syncSelfDeviceRecord(bumpUpdatedAt: false)
        }
    }

    private func settingsProvider() -> JarvisSettings {
        keychain.loadSettings()
    }

    private func updateSettings(_ mutate: (inout JarvisSettings) -> Void) {
        let updated = keychain.updateSettings(mutate)
        onSettingsUpdated?(updated)
    }

    var isConnected: Bool {
        withLock {
            peerSockets.values.contains { $0.connected }
        }
    }

    func onlineDeviceIds() -> Set<String> {
        let selfId = settingsProvider().deviceId
        return withLock {
            var set = Set(peerSockets.values.compactMap { sock -> String? in
                guard sock.connected, !sock.peerDeviceId.isEmpty else { return nil }
                return sock.peerDeviceId
            })
            if !selfId.isEmpty { set.insert(selfId) }
            return set
        }
    }

    func activeBaseUrl() -> String {
        let connectedEndpoint: String? = withLock {
            if let win = peerSockets.values.first(where: { $0.connected && $0.peerPlatform == "windows" }) {
                return win.endpointKey
            }
            if let any = peerSockets.values.first(where: { $0.connected }) {
                return any.endpointKey
            }
            return discoveredEndpoints.first
        }
        if let ep = connectedEndpoint, !ep.isEmpty { return ep }
        let saved = Self.normalizeBaseUrl(settingsProvider().pcBridgeUrl)
        if !saved.isEmpty { return saved }
        // Fallback to any stored peer LAN/VPN URL
        let selfId = settingsProvider().deviceId
        for dev in store.listMeshDevices(includeRevoked: false) where dev.deviceId != selfId {
            if let u = (dev.lanUrls + dev.vpnUrls).first(where: { !$0.isEmpty }) {
                return Self.normalizeBaseUrl(u)
            }
        }
        return ""
    }

    func start() {
        startMdnsDiscovery()
        Task { [weak self] in
            await self?.syncSelfDeviceRecord(bumpUpdatedAt: false)
            self?.recomputeAndEmitStatus()
        }
        reconnectTask?.cancel()
        reconnectTask = Task { [weak self] in
            var backoffNs: UInt64 = 2_500_000_000
            while !Task.isCancelled {
                guard let self else { return }
                let tok = self.keychain.getSecret(.pcBridgeToken)
                if !tok.isEmpty {
                    let candidates = self.collectCandidateEndpoints()
                    var attempted = false
                    for ep in candidates {
                        let alreadyOpen = self.withLock { self.peerSockets[ep] != nil }
                        if !alreadyOpen {
                            self.connectWebSocket(baseUrl: ep, token: tok)
                            attempted = true
                        }
                    }
                    if self.isConnected {
                        backoffNs = 6_000_000_000
                    } else if attempted {
                        backoffNs = min(18_000_000_000, backoffNs * 2)
                    } else {
                        backoffNs = 5_000_000_000
                    }
                } else {
                    backoffNs = 5_000_000_000
                }
                try? await Task.sleep(nanoseconds: backoffNs)
            }
        }
        startGlobalHeartbeatLoop()
    }

    func stop() {
        reconnectTask?.cancel()
        heartbeatTask?.cancel()
        let (oldBrowsers, oldSockets): ([NWBrowser], [PeerSocket]) = withLock {
            let b = browsers
            browsers.removeAll()
            let s = Array(peerSockets.values)
            peerSockets.removeAll()
            currentStatus.connected = false
            currentStatus.onlinePeerCount = 0
            currentStatus.onlineDeviceIds = []
            return (b, s)
        }
        for br in oldBrowsers { br.cancel() }
        for sock in oldSockets {
            sock.task.cancel(with: .normalClosure, reason: nil)
        }
        cancelAllPendingRelays(reason: "Mesh client stopped.")
        recomputeAndEmitStatus()
    }

    func unlinkPc() {
        leaveMesh(notifyMessage: nil)
    }

    func leaveMesh(notifyMessage: String? = nil) {
        let selfId = settingsProvider().deviceId
        updateSettings { cfg in
            cfg.pcBridgeUrl = ""
            cfg.meshId = ""
            cfg.meshGlobalConfigUpdatedAtMs = 0
            cfg.priorityDevices = [:]
        }
        keychain.setSecret(.pcBridgeToken, value: "")
        keychain.setSecret(.meshSecret, value: "")
        store.clearMeshData(preservingSelfDeviceId: selfId)

        let oldSockets: [PeerSocket] = withLock {
            discoveredEndpoints.removeAll()
            legacyFallbackEndpoints.removeAll()
            recentWakeClaims.removeAll()
            cachedConversationTurns.removeAll()
            lastReceivedClipboardHash = ""
            lastPushedClipboardHash = ""
            let s = Array(peerSockets.values)
            peerSockets.removeAll()
            currentStatus = PcLinkStatus()
            return s
        }
        for sock in oldSockets {
            sock.task.cancel(with: .normalClosure, reason: nil)
        }
        cancelAllPendingRelays(reason: "Disconnected from mesh.")
        recomputeAndEmitStatus()
        if let msg = notifyMessage, !msg.isEmpty {
            DispatchQueue.main.async { [weak self] in
                self?.onMeshEvent?(msg)
            }
        }
    }

    func reconnectNow() {
        let oldSockets: [PeerSocket] = withLock {
            let s = Array(peerSockets.values)
            peerSockets.removeAll()
            return s
        }
        for sock in oldSockets {
            sock.task.cancel(with: .normalClosure, reason: nil)
        }
        let tok = keychain.getSecret(.pcBridgeToken)
        guard !tok.isEmpty else {
            recomputeAndEmitStatus()
            return
        }
        let candidates = collectCandidateEndpoints()
        for ep in candidates {
            connectWebSocket(baseUrl: ep, token: tok)
        }
    }

    func addDiscoveredEndpoints(_ urls: [String]) {
        let cleaned = urls.map(Self.normalizeBaseUrl).filter { !$0.isEmpty }
        guard !cleaned.isEmpty else { return }
        withLock {
            for u in cleaned { discoveredEndpoints.insert(u) }
        }
        let tok = keychain.getSecret(.pcBridgeToken)
        if !tok.isEmpty {
            for u in cleaned {
                let exists = withLock { peerSockets[u] != nil }
                if !exists { connectWebSocket(baseUrl: u, token: tok) }
            }
        }
    }

    // MARK: - Self Record, Encrypted Global Config & Remote Device Edits

    @discardableResult
    func syncSelfDeviceRecord(bumpUpdatedAt: Bool = false) async -> MeshDeviceRecord {
        let s = keychain.ensureSelfIdentity()
        let dev = await AppleDeviceTelemetry.snapshot()
        let addrs = LocalNetworkAddresses.detect()
        let hostPort = withLock { activeLocalHostPort }
        let lanUrls = hostPort.map { p in addrs.lanIps.map { "http://\($0):\(p)" } } ?? []
        let vpnUrls = hostPort.map { p in addrs.vpnIps.map { "http://\($0):\(p)" } } ?? []
        let nowMs = Self.nowMs()
        let version = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "6.10.0"
        let plat = currentSelfPlatform()
        let existing = store.getMeshDevice(s.deviceId)
        let updatedTs: Int64
        if bumpUpdatedAt {
            updatedTs = max((existing?.updatedAtMs ?? 0) + 1, nowMs)
        } else {
            updatedTs = existing?.updatedAtMs ?? nowMs
        }

        let rec = MeshDeviceRecord(
            deviceId: s.deviceId,
            displayName: s.deviceName.isEmpty ? dev.deviceName : s.deviceName,
            deviceType: s.deviceType,
            platform: plat,
            capabilities: MeshCapabilities.appleDefault,
            lanUrls: lanUrls,
            vpnUrls: vpnUrls,
            perDeviceSettings: MeshDeviceSettings.fromLocalSettings(s),
            batteryPct: dev.batteryPct,
            charging: dev.charging,
            online: true,
            appVersion: version,
            lastSeenMs: nowMs,
            updatedAtMs: updatedTs,
            revoked: false
        )
        let saved = store.upsertMeshDevice(rec, notify: bumpUpdatedAt)
        if bumpUpdatedAt {
            broadcastDeviceUpdate(saved)
        }
        recomputeAndEmitStatus()
        return saved
    }

    func publishLocalGlobalConfig(settings: JarvisSettings? = nil) {
        let s = settings ?? settingsProvider()
        let secret = keychain.getSecret(.meshSecret).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !secret.isEmpty else { return }
        let nowMs = max(Self.nowMs(), s.meshGlobalConfigUpdatedAtMs + 1)
        do {
            let enc = try CryptoBootstrap.encryptGlobalConfig(
                meshSecret: secret,
                settings: s,
                keychain: keychain,
                updatedAtMs: nowMs
            )
            _ = keychain.updateSettings { $0.meshGlobalConfigUpdatedAtMs = nowMs }
            store.setGlobalConfig(enc, notify: true)
        } catch {
            // Ignore encryption error when key is malformed
        }
    }

    func applyRemoteGlobalConfig(_ config: EncryptedGlobalConfig) {
        let secret = keychain.getSecret(.meshSecret).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !secret.isEmpty else { return }
        let current = settingsProvider()
        guard config.updatedAtMs > current.meshGlobalConfigUpdatedAtMs else { return }
        guard let dict = try? CryptoBootstrap.decryptGlobalConfig(meshSecret: secret, config: config) else { return }

        if let k = dict["gemini_api_key"] as? String, !k.isEmpty {
            keychain.setSecret(.geminiApiKey, value: k)
        }
        if let k = dict["open_ai_api_key"] as? String, !k.isEmpty {
            keychain.setSecret(.openAiApiKey, value: k)
        }
        if let k = dict["home_assistant_token"] as? String, !k.isEmpty {
            keychain.setSecret(.homeAssistantToken, value: k)
        }
        if let k = dict["alexa_voice_monkey_token"] as? String, !k.isEmpty {
            keychain.setSecret(.alexaVoiceMonkeyToken, value: k)
        }
        if let k = dict["google_client_secret"] as? String, !k.isEmpty {
            keychain.setSecret(.googleClientSecret, value: k)
        }
        if let k = dict["google_refresh_token"] as? String, !k.isEmpty {
            keychain.setSecret(.googleRefreshToken, value: k)
        }
        if let k = dict["spotify_refresh_token"] as? String, !k.isEmpty {
            keychain.setSecret(.spotifyRefreshToken, value: k)
        }

        updateSettings { cfg in
            if let p = dict["provider"] as? String, let prov = AiProvider(rawValue: p) { cfg.provider = prov }
            if let m = dict["gemini_model"] as? String, !m.isEmpty { cfg.geminiModel = m }
            if let tl = dict["thinking_level"] as? String, !tl.isEmpty { cfg.thinkingLevel = ThinkingLevel.fromWire(tl) }
            if let esc = dict["auto_escalate_strong_model"] as? Bool {
                cfg.autoEscalateStrongModel = esc
            } else if let escNum = dict["auto_escalate_strong_model"] as? NSNumber {
                cfg.autoEscalateStrongModel = escNum.intValue != 0
            } else if let escStr = dict["auto_escalate_strong_model"] as? String {
                cfg.autoEscalateStrongModel = escStr == "1" || escStr.lowercased() == "true"
            }
            if let sm = dict["strong_model"] as? String, !sm.isEmpty { cfg.strongModel = sm }
            if let lv = dict["live_voice_mode_enabled"] as? Bool {
                cfg.liveVoiceModeEnabled = lv
            } else if let lvNum = dict["live_voice_mode_enabled"] as? NSNumber {
                cfg.liveVoiceModeEnabled = lvNum.intValue != 0
            } else if let lvStr = dict["live_voice_mode_enabled"] as? String {
                cfg.liveVoiceModeEnabled = lvStr == "1" || lvStr.lowercased() == "true"
            }
            if let lm = dict["live_voice_model"] as? String, !lm.isEmpty { cfg.liveVoiceModel = lm }
            if let u = dict["open_ai_base_url"] as? String, !u.isEmpty { cfg.openAiBaseUrl = u }
            if let m = dict["open_ai_model"] as? String, !m.isEmpty { cfg.openAiModel = m }
            if let v = dict["voice_profile"] as? String, let vp = VoiceProfile.fromWire(v) {
                cfg.voiceProfile = vp
                if dict["voice_profile_en"] == nil { cfg.voiceProfileEn = vp }
                if dict["voice_profile_de"] == nil { cfg.voiceProfileDe = vp }
            }
            if let vEn = dict["voice_profile_en"] as? String, let vpEn = VoiceProfile.fromWire(vEn) {
                cfg.voiceProfileEn = vpEn
            }
            if let vDe = dict["voice_profile_de"] as? String, let vpDe = VoiceProfile.fromWire(vDe) {
                cfg.voiceProfileDe = vpDe
            }
            if let p = dict["persona_style"] as? String, let ps = PersonaStyle(rawValue: p) { cfg.personaStyle = ps }
            if let l = dict["language_mode"] as? String, let lm = LanguageMode(rawValue: l) { cfg.languageMode = lm }
            if let t = dict["user_title"] as? String, !t.isEmpty { cfg.userTitle = t }
            if let h = dict["hud_color_theme"] as? String, !h.isEmpty { cfg.hudTheme = HudTheme.fromStored(h) }
            if let ha = dict["home_assistant_url"] as? String { cfg.homeAssistantUrl = ha }
            if let ad = dict["alexa_default_device"] as? String { cfg.alexaDefaultDevice = ad }
            if let aw = dict["alexa_webhook_url"] as? String { cfg.alexaWebhookUrl = aw }
            if let notes = dict["custom_system_notes"] as? String { cfg.customSystemNotes = notes }
            if dict["max_agent_steps"] != nil {
                let rawSteps = Self.intFromAny(dict["max_agent_steps"], fallback: cfg.maxAgentSteps)
                cfg.maxAgentSteps = JarvisSettings.clampAgentSteps(rawSteps)
            }
            if let cur = dict["cost_currency"] as? String, !cur.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                cfg.costCurrency = CostCurrency.fromCode(cur)
            }
            if let autoNotes = dict["notes_auto_show_window"] as? Bool {
                cfg.notesAutoShowWindow = autoNotes
            } else if let autoNotesNum = dict["notes_auto_show_window"] as? NSNumber {
                cfg.notesAutoShowWindow = autoNotesNum.intValue != 0
            } else if let autoNotesStr = dict["notes_auto_show_window"] as? String {
                cfg.notesAutoShowWindow = autoNotesStr == "1" || autoNotesStr.lowercased() == "true"
            }
            if let v = dict["google_client_id"] as? String { cfg.googleClientId = v }
            if let v = dict["google_account_email"] as? String { cfg.googleAccountEmail = v }
            if dict["google_notes_drive_sync_enabled"] != nil {
                cfg.googleNotesDriveSyncEnabled = Self.boolFromAny(
                    dict["google_notes_drive_sync_enabled"],
                    defaultValue: cfg.googleNotesDriveSyncEnabled
                )
            }
            if dict["google_workspace_enterprise_keep"] != nil {
                cfg.googleWorkspaceEnterpriseKeep = Self.boolFromAny(
                    dict["google_workspace_enterprise_keep"],
                    defaultValue: cfg.googleWorkspaceEnterpriseKeep
                )
            }
            if let v = dict["spotify_client_id"] as? String { cfg.spotifyClientId = v }
            if let v = dict["spotify_account_name"] as? String { cfg.spotifyAccountName = v }
            if let v = dict["spotify_product_tier"] as? String { cfg.spotifyProductTier = v }
            if let rawPriority = dict["priority_devices"] as? [String: Any] {
                var parsedPriority: [String: String] = [:]
                for (k, v) in rawPriority {
                    if let strVal = v as? String {
                        parsedPriority[k] = strVal
                    }
                }
                cfg.priorityDevices = JarvisSettings.normalizePriorityDevices(parsedPriority)
            }
            cfg.meshGlobalConfigUpdatedAtMs = config.updatedAtMs
        }
    }

    func applyRemoteSelfDeviceUpdate(_ remote: MeshDeviceRecord) {
        if remote.revoked {
            leaveMesh(notifyMessage: "This device was removed from the J.A.R.V.I.S. mesh.")
            return
        }
        let pds = remote.perDeviceSettings
        updateSettings { cfg in
            if !remote.displayName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                cfg.deviceName = remote.displayName
            }
            cfg.deviceType = remote.deviceType
            cfg.foregroundWakeEnabled = pds.wakeWordEnabled
            if let wp = WakePhrase(rawValue: pds.wakeWordModel) {
                cfg.wakePhrase = wp
            }
            cfg.ttsEnabled = pds.ttsEnabled
            cfg.showOverlayCaptions = pds.showOverlayCaptions
            if let sm = SafetyMode(rawValue: pds.safetyMode) {
                cfg.safetyMode = sm
            }
            cfg.liveClipboardAutoSync = pds.liveClipboardAutoSync
            cfg.conversationContinuityEnabled = pds.conversationContinuityEnabled
        }
    }

    @discardableResult
    func editDeviceProfile(
        deviceId: String,
        displayName: String? = nil,
        deviceType: DeviceType? = nil,
        perDeviceSettings: MeshDeviceSettings? = nil
    ) -> MeshDeviceRecord? {
        let currentSettings = settingsProvider()
        let selfId = currentSettings.deviceId
        let previousType: DeviceType? = store.getMeshDevice(deviceId)?.deviceType
            ?? (deviceId == selfId ? currentSettings.deviceType : nil)
        if deviceId == selfId {
            updateSettings { cfg in
                if let dn = displayName?.trimmingCharacters(in: .whitespacesAndNewlines), !dn.isEmpty {
                    cfg.deviceName = dn
                }
                if let dt = deviceType {
                    cfg.deviceType = dt
                }
                if let pds = perDeviceSettings {
                    cfg.foregroundWakeEnabled = pds.wakeWordEnabled
                    if let wp = WakePhrase(rawValue: pds.wakeWordModel) { cfg.wakePhrase = wp }
                    cfg.ttsEnabled = pds.ttsEnabled
                    cfg.showOverlayCaptions = pds.showOverlayCaptions
                    if let sm = SafetyMode(rawValue: pds.safetyMode) { cfg.safetyMode = sm }
                    cfg.liveClipboardAutoSync = pds.liveClipboardAutoSync
                    cfg.conversationContinuityEnabled = pds.conversationContinuityEnabled
                }
            }
        }
        let updated = store.updateMeshDeviceProfile(
            deviceId: deviceId,
            displayName: displayName,
            deviceType: deviceType,
            perDeviceSettings: perDeviceSettings,
            notify: true
        )
        if let newType = deviceType, let oldType = previousType, oldType != newType {
            var nextMap = JarvisSettings.normalizePriorityDevices(settingsProvider().priorityDevices)
            if nextMap[oldType.rawValue] == deviceId {
                nextMap.removeValue(forKey: oldType.rawValue)
                if nextMap[newType.rawValue] == nil {
                    nextMap[newType.rawValue] = deviceId
                }
                var updatedSettings: JarvisSettings?
                updateSettings { cfg in
                    cfg.priorityDevices = nextMap
                    updatedSettings = cfg
                }
                if let updatedSettings {
                    publishLocalGlobalConfig(settings: updatedSettings)
                }
            }
        }
        if let updated {
            broadcastDeviceUpdate(updated)
            recomputeAndEmitStatus()
        }
        return updated
    }

    func removeDeviceFromMesh(deviceId: String) {
        let selfId = settingsProvider().deviceId
        if deviceId == selfId {
            leaveMesh(notifyMessage: "Left the J.A.R.V.I.S. mesh.")
            return
        }
        let existingMap = JarvisSettings.normalizePriorityDevices(settingsProvider().priorityDevices)
        let prunedMap = existingMap.filter { $0.value != deviceId }
        if prunedMap != existingMap {
            var updatedSettings: JarvisSettings?
            updateSettings { cfg in
                cfg.priorityDevices = prunedMap
                updatedSettings = cfg
            }
            if let updatedSettings {
                publishLocalGlobalConfig(settings: updatedSettings)
            }
        }
        if let revokedRec = store.updateMeshDeviceProfile(deviceId: deviceId, revoked: true, notify: true) {
            broadcastDeviceUpdate(revokedRec)
        }
        let matchingSockets: [PeerSocket] = withLock {
            let matching = peerSockets.values.filter { $0.peerDeviceId == deviceId }
            for sock in matching {
                peerSockets.removeValue(forKey: sock.endpointKey)
            }
            return matching
        }
        for sock in matchingSockets {
            sock.task.cancel(with: .normalClosure, reason: nil)
        }
        recomputeAndEmitStatus()
    }

    /// Sets or clears a Priority Device for a device category and syncs atomically via encrypted `mesh_global_config`.
    @discardableResult
    func setPriorityDevice(
        deviceId: String?,
        category: DeviceType? = nil,
        enabled: Bool = true
    ) -> (Bool, String) {
        let s = settingsProvider()
        let selfId = s.deviceId
        let cleanDevId = (deviceId ?? "").trimmingCharacters(in: .whitespacesAndNewlines)

        func lookupDevice(_ id: String) -> MeshDeviceRecord? {
            guard !id.isEmpty else { return nil }
            if let stored = store.getMeshDevice(id), !stored.revoked {
                return stored
            }
            if id == selfId {
                return MeshDeviceRecord(
                    deviceId: selfId,
                    displayName: s.deviceName.isEmpty ? "Apple Device" : s.deviceName,
                    deviceType: s.deviceType,
                    platform: currentSelfPlatform(),
                    capabilities: MeshCapabilities.appleDefault,
                    online: true
                )
            }
            return nil
        }

        let matchedRec = lookupDevice(cleanDevId)

        if enabled {
            guard let rec = matchedRec else {
                return (false, cleanDevId.isEmpty
                    ? "Specify a device to set as priority."
                    : "Mesh device '\(cleanDevId)' was not found.")
            }
            let targetCat = category ?? rec.deviceType
            var updatedSettings: JarvisSettings?
            updateSettings { cfg in
                var map = JarvisSettings.normalizePriorityDevices(cfg.priorityDevices)
                map[targetCat.rawValue] = rec.deviceId
                cfg.priorityDevices = map
                updatedSettings = cfg
            }
            if let updatedSettings {
                publishLocalGlobalConfig(settings: updatedSettings)
            }
            pushSyncSnapshotAsync()
            return (true, "Set '\(rec.displayName)' as Priority \(targetCat.displayName) and synced across the mesh.")
        } else {
            var removedDesc = ""
            var changed = false
            var updatedSettings: JarvisSettings?
            updateSettings { cfg in
                var map = JarvisSettings.normalizePriorityDevices(cfg.priorityDevices)
                if let explicitCat = category {
                    if map.removeValue(forKey: explicitCat.rawValue) != nil {
                        changed = true
                        removedDesc = "Cleared Priority \(explicitCat.displayName)."
                    } else {
                        removedDesc = "No Priority \(explicitCat.displayName) was set."
                    }
                } else if !cleanDevId.isEmpty {
                    let removedKeys = map.filter { $0.value == cleanDevId }.map(\.key)
                    for k in removedKeys {
                        map.removeValue(forKey: k)
                    }
                    if !removedKeys.isEmpty {
                        changed = true
                        let label = matchedRec?.displayName ?? cleanDevId
                        removedDesc = "Removed priority status from '\(label)'."
                    } else {
                        let label = matchedRec?.displayName ?? cleanDevId
                        removedDesc = "'\(label)' was not set as a priority device."
                    }
                } else if !map.isEmpty {
                    map.removeAll()
                    changed = true
                    removedDesc = "Cleared all priority mesh devices."
                } else {
                    removedDesc = "No priority mesh devices were set."
                }
                cfg.priorityDevices = map
                updatedSettings = cfg
            }
            if changed, let updatedSettings {
                publishLocalGlobalConfig(settings: updatedSettings)
                pushSyncSnapshotAsync()
            }
            return (true, removedDesc)
        }
    }

    /// Unified handler for `mesh_set_priority_device` voice/AI tool (`action`: `set` | `clear` | `status`).
    func handlePriorityCommand(
        action: String,
        targetDevice: String?,
        category: DeviceType?
    ) -> (Bool, String) {
        let normAction = action.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let s = settingsProvider()
        let selfId = s.deviceId
        let onlineIds = onlineDeviceIds()

        switch normAction {
        case "status":
            let map = JarvisSettings.normalizePriorityDevices(s.priorityDevices)
            guard !map.isEmpty else {
                return (true, "No priority mesh devices are configured yet.")
            }
            var lines: [String] = []
            for dt in DeviceType.allCases {
                guard let devId = map[dt.rawValue] else { continue }
                let stored = store.getMeshDevice(devId)
                let name: String
                if let stored {
                    name = stored.displayName
                } else if devId == selfId {
                    name = s.deviceName.isEmpty ? "Apple Device" : s.deviceName
                } else {
                    name = devId
                }
                let isOnline = (devId == selfId) || onlineIds.contains(devId)
                lines.append("- Priority \(dt.displayName): \(name) (\(devId), \(isOnline ? "ONLINE" : "OFFLINE"))")
            }
            return (true, "Priority Mesh Devices:\n" + lines.joined(separator: "\n"))

        case "set":
            let rawTarget = (targetDevice ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            guard !rawTarget.isEmpty else {
                return (false, "Missing 'target_device' to set as priority device.")
            }
            let matches = resolveTargetDevices(rawTarget)
            guard let dev = matches.first else {
                return (false, "No mesh device matched '\(rawTarget)'. Use mesh_list_devices to inspect connected devices.")
            }
            return setPriorityDevice(deviceId: dev.deviceId, category: category ?? dev.deviceType, enabled: true)

        case "clear":
            if let explicitCat = category {
                return setPriorityDevice(deviceId: nil, category: explicitCat, enabled: false)
            }
            let rawTarget = (targetDevice ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if rawTarget.isEmpty || rawTarget.lowercased() == "all" || rawTarget == "*" {
                return setPriorityDevice(deviceId: nil, category: nil, enabled: false)
            }
            let stripped = Self.stripCategoryModifiers(rawTarget.lowercased())
            switch stripped {
            case "phone", "mobile", "smartphone", "handy", "iphone", "android":
                return setPriorityDevice(deviceId: nil, category: .phone, enabled: false)
            case "desktop", "desktop pc":
                return setPriorityDevice(deviceId: nil, category: .desktop, enabled: false)
            case "laptop", "notebook":
                return setPriorityDevice(deviceId: nil, category: .laptop, enabled: false)
            case "pc", "windows", "windows pc", "computer":
                let map = JarvisSettings.normalizePriorityDevices(s.priorityDevices)
                if map[DeviceType.desktop.rawValue] != nil {
                    return setPriorityDevice(deviceId: nil, category: .desktop, enabled: false)
                }
                if map[DeviceType.laptop.rawValue] != nil {
                    return setPriorityDevice(deviceId: nil, category: .laptop, enabled: false)
                }
                return setPriorityDevice(deviceId: nil, category: .desktop, enabled: false)
            case "tablet", "ipad":
                return setPriorityDevice(deviceId: nil, category: .tablet, enabled: false)
            case "tv", "tv_hub", "tv hub":
                return setPriorityDevice(deviceId: nil, category: .tvHub, enabled: false)
            case "other":
                return setPriorityDevice(deviceId: nil, category: .other, enabled: false)
            default:
                break
            }
            let matches = resolveTargetDevices(rawTarget)
            if let dev = matches.first {
                return setPriorityDevice(deviceId: dev.deviceId, category: nil, enabled: false)
            }
            return (false, "No mesh device or category matched '\(rawTarget)'.")

        default:
            return (false, "Invalid priority action '\(action)': expected 'set', 'clear', or 'status'.")
        }
    }

    func renameDevice(target: String, newName: String?, newType: DeviceType?) async -> (Bool, String) {
        let matches = resolveTargetDevices(target)
        guard let dev = matches.first else {
            return (false, "No mesh device matched '\(target)'.")
        }
        let cleanName = newName?.trimmingCharacters(in: .whitespacesAndNewlines)
        if (cleanName == nil || cleanName!.isEmpty) && newType == nil {
            return (false, "Provide new_name and/or new_type to update '\(dev.displayName)'.")
        }
        guard let updated = editDeviceProfile(
            deviceId: dev.deviceId,
            displayName: (cleanName?.isEmpty == false) ? cleanName : nil,
            deviceType: newType,
            perDeviceSettings: nil
        ) else {
            return (false, "Could not update device '\(dev.displayName)'.")
        }
        return (true, "Updated device to '\(updated.displayName)' (\(updated.deviceType.displayName)) and synced across the mesh.")
    }

    func pingDevice(deviceId: String) async -> (Bool, String) {
        let selfId = settingsProvider().deviceId
        if deviceId == selfId {
            soundFX.play(.locatorBeacon)
            return (true, "Ringing locator beacon on this device.")
        }
        let targetName = store.getMeshDevice(deviceId)?.displayName ?? deviceId
        let hasConnected = isConnected
        if !hasConnected {
            return (false, "No mesh peer is currently connected to reach '\(targetName)'.")
        }
        let reqId = "ping_\(KeychainStore.randomHex(byteCount: 6))"
        let pingMsg: [String: Any] = [
            "type": "ping_device",
            "request_id": reqId
        ]
        sendEnvelope(pingMsg, toDeviceId: deviceId)
        let (ok, out) = await relayToDevice(target: deviceId, action: "ring_locator", payload: [:])
        if ok { return (true, out) }
        return (true, "Sent ping beacon to '\(targetName)'.")
    }

    // MARK: - 1-Scan Universal QR Pairing & Encrypted Bootstrap (`jarvis-mesh://v2` + `jarvis-pair://v1`)

    func pairFromQrUri(_ rawUri: String, syncKeysAndMemories: Bool) async -> Result<String, Error> {
        guard let parsed = CryptoBootstrap.parsePairingUri(rawUri) else {
            return .failure(NSError(domain: "JarvisLink", code: 1, userInfo: [NSLocalizedDescriptionKey: "Invalid J.A.R.V.I.S. QR code."]))
        }
        _ = keychain.ensureSelfIdentity()
        _ = await syncSelfDeviceRecord(bumpUpdatedAt: false)

        updateStatus {
            $0.isPairing = true
            $0.pairingStatus = "Connecting to \(parsed.hostDisplayName)..."
        }

        updateSettings { cfg in
            cfg.pcBridgeUrl = parsed.baseUrl
            if !parsed.meshId.isEmpty { cfg.meshId = parsed.meshId }
        }
        keychain.setSecret(.pcBridgeToken, value: parsed.token)
        withLock {
            for ep in parsed.candidateBaseUrls {
                discoveredEndpoints.insert(Self.normalizeBaseUrl(ep))
            }
        }

        var workingBaseUrl = parsed.baseUrl
        var summary = "Linked to \(parsed.hostDisplayName)"

        if syncKeysAndMemories && !parsed.ephemeralKeyB64.isEmpty {
            updateStatus { $0.pairingStatus = "Syncing encrypted keys & mesh state..." }
            let s = settingsProvider()
            let devSnap = await AppleDeviceTelemetry.snapshot()
            var bundle: [String: Any] = [
                "device_id": s.deviceId,
                "device_name": s.deviceName.isEmpty ? devSnap.deviceName : s.deviceName,
                "device_type": s.deviceType.rawValue,
                "platform": currentSelfPlatform(),
                "capabilities": MeshCapabilities.appleDefault,
                "app_version": Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "6.10.0",
                "provider": s.provider.rawValue,
                "gemini_model": s.geminiModel,
                "thinking_level": s.thinkingLevel.rawValue,
                "auto_escalate_strong_model": s.autoEscalateStrongModel,
                "strong_model": s.strongModel,
                "live_voice_mode_enabled": s.liveVoiceModeEnabled,
                "live_voice_model": s.liveVoiceModel,
                "open_ai_base_url": s.openAiBaseUrl,
                "open_ai_model": s.openAiModel,
                "voice_profile": s.voiceProfile.rawValue,
                "voice_profile_en": s.voiceProfileEn.rawValue,
                "voice_profile_de": s.voiceProfileDe.rawValue,
                "hud_color_theme": s.hudTheme.rawValue,
                "persona_style": s.personaStyle.rawValue,
                "language_mode": s.languageMode.rawValue,
                "user_title": s.userTitle,
                "wake_word_model": s.wakePhrase.rawValue,
                "custom_system_notes": s.customSystemNotes,
                "max_agent_steps": JarvisSettings.clampAgentSteps(s.maxAgentSteps),
                "cost_currency": s.costCurrency.rawValue,
                "notes_auto_show_window": s.notesAutoShowWindow,
                "google_client_id": s.googleClientId,
                "google_account_email": s.googleAccountEmail,
                "google_notes_drive_sync_enabled": s.googleNotesDriveSyncEnabled,
                "google_workspace_enterprise_keep": s.googleWorkspaceEnterpriseKeep,
                "spotify_client_id": s.spotifyClientId,
                "spotify_account_name": s.spotifyAccountName,
                "spotify_product_tier": s.spotifyProductTier,
                "sync_snapshot": store.exportSyncSnapshot()
            ]
            let gem = keychain.getSecret(.geminiApiKey)
            if !gem.isEmpty { bundle["gemini_api_key"] = gem }
            let oai = keychain.getSecret(.openAiApiKey)
            if !oai.isEmpty { bundle["open_ai_api_key"] = oai }
            let haTok = keychain.getSecret(.homeAssistantToken)
            if !s.homeAssistantUrl.isEmpty { bundle["home_assistant_url"] = s.homeAssistantUrl }
            if !haTok.isEmpty { bundle["home_assistant_token"] = haTok }
            let alexaTok = keychain.getSecret(.alexaVoiceMonkeyToken)
            if !alexaTok.isEmpty { bundle["alexa_voice_monkey_token"] = alexaTok }
            if !s.alexaDefaultDevice.isEmpty { bundle["alexa_default_device"] = s.alexaDefaultDevice }
            if !s.alexaWebhookUrl.isEmpty { bundle["alexa_webhook_url"] = s.alexaWebhookUrl }
            let googleSecret = keychain.getSecret(.googleClientSecret)
            if !googleSecret.isEmpty { bundle["google_client_secret"] = googleSecret }
            let googleRefresh = keychain.getSecret(.googleRefreshToken)
            if !googleRefresh.isEmpty { bundle["google_refresh_token"] = googleRefresh }
            let spotifyRefresh = keychain.getSecret(.spotifyRefreshToken)
            if !spotifyRefresh.isEmpty { bundle["spotify_refresh_token"] = spotifyRefresh }

            do {
                let enc = try CryptoBootstrap.encryptBundle(ephemeralKeyUrlSafeB64: parsed.ephemeralKeyB64, payload: bundle)
                let bodyBytes = try JSONSerialization.data(withJSONObject: ["iv": enc.iv, "ciphertext": enc.ciphertext])

                var responseData: Data? = nil
                var lastErr: Error? = nil

                // Try LAN IP first, then Tailscale/VPN IP automatically if LAN is unreachable!
                for candidate in parsed.candidateBaseUrls {
                    guard let url = URL(string: "\(candidate)/pair/bootstrap") else { continue }
                    var req = URLRequest(url: url)
                    req.httpMethod = "POST"
                    req.timeoutInterval = 10
                    req.setValue("Bearer \(parsed.token)", forHTTPHeaderField: "Authorization")
                    req.setValue("application/json", forHTTPHeaderField: "Content-Type")
                    req.httpBody = bodyBytes
                    do {
                        let (data, resp) = try await URLSession.shared.data(for: req)
                        if let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) {
                            responseData = data
                            workingBaseUrl = candidate
                            break
                        } else if let http = resp as? HTTPURLResponse {
                            let msg = String(data: data, encoding: .utf8) ?? "HTTP \(http.statusCode)"
                            lastErr = NSError(domain: "JarvisLink", code: http.statusCode, userInfo: [NSLocalizedDescriptionKey: msg])
                        }
                    } catch {
                        lastErr = error
                    }
                }

                guard let data = responseData else {
                    throw lastErr ?? NSError(domain: "JarvisLink", code: 2, userInfo: [NSLocalizedDescriptionKey: "Could not reach pairing host."])
                }

                updateSettings { $0.pcBridgeUrl = workingBaseUrl }

                var importedFromHost = 0
                if let respObj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                   let pcBoot = respObj["pc_bootstrap"] as? [String: Any],
                   let pIv = pcBoot["iv"] as? String,
                   let pCt = pcBoot["ciphertext"] as? String,
                   let pcBundle = try? CryptoBootstrap.decryptBundle(
                       ephemeralKeyUrlSafeB64: parsed.ephemeralKeyB64,
                       ivB64: pIv,
                       ciphertextB64: pCt
                   ) {
                    // Adopt mesh credentials (mesh_id, mesh_secret, mesh_token)
                    let adoptedMeshId = ((pcBundle["mesh_id"] as? String) ?? parsed.meshId).trimmingCharacters(in: .whitespacesAndNewlines)
                    if !adoptedMeshId.isEmpty {
                        updateSettings { $0.meshId = adoptedMeshId }
                    }
                    if let mSec = pcBundle["mesh_secret"] as? String, !mSec.isEmpty {
                        keychain.setSecret(.meshSecret, value: mSec)
                    }
                    if let mTok = pcBundle["mesh_token"] as? String, !mTok.isEmpty {
                        keychain.setSecret(.pcBridgeToken, value: mTok)
                    }

                    // Adopt API keys & secrets
                    if keychain.getSecret(.geminiApiKey).isEmpty,
                       let k = pcBundle["gemini_api_key"] as? String, !k.isEmpty {
                        keychain.setSecret(.geminiApiKey, value: k)
                        importedFromHost += 1
                    }
                    if keychain.getSecret(.openAiApiKey).isEmpty,
                       let k = pcBundle["open_ai_api_key"] as? String, !k.isEmpty {
                        keychain.setSecret(.openAiApiKey, value: k)
                        importedFromHost += 1
                    }
                    if keychain.getSecret(.homeAssistantToken).isEmpty,
                       let t = pcBundle["home_assistant_token"] as? String, !t.isEmpty {
                        keychain.setSecret(.homeAssistantToken, value: t)
                        importedFromHost += 1
                    }
                    if keychain.getSecret(.alexaVoiceMonkeyToken).isEmpty,
                       let t = pcBundle["alexa_voice_monkey_token"] as? String, !t.isEmpty {
                        keychain.setSecret(.alexaVoiceMonkeyToken, value: t)
                        importedFromHost += 1
                    }
                    if keychain.getSecret(.googleClientSecret).isEmpty,
                       let t = pcBundle["google_client_secret"] as? String, !t.isEmpty {
                        keychain.setSecret(.googleClientSecret, value: t)
                        importedFromHost += 1
                    }
                    if keychain.getSecret(.googleRefreshToken).isEmpty,
                       let t = pcBundle["google_refresh_token"] as? String, !t.isEmpty {
                        keychain.setSecret(.googleRefreshToken, value: t)
                        importedFromHost += 1
                    }
                    if keychain.getSecret(.spotifyRefreshToken).isEmpty,
                       let t = pcBundle["spotify_refresh_token"] as? String, !t.isEmpty {
                        keychain.setSecret(.spotifyRefreshToken, value: t)
                        importedFromHost += 1
                    }

                    updateSettings { cfg in
                        if let p = pcBundle["provider"] as? String, let prov = AiProvider(rawValue: p) { cfg.provider = prov }
                        if let m = pcBundle["gemini_model"] as? String, !m.isEmpty { cfg.geminiModel = m }
                        if let tl = pcBundle["thinking_level"] as? String, !tl.isEmpty { cfg.thinkingLevel = ThinkingLevel.fromWire(tl) }
                        if let esc = pcBundle["auto_escalate_strong_model"] as? Bool {
                            cfg.autoEscalateStrongModel = esc
                        } else if let escNum = pcBundle["auto_escalate_strong_model"] as? NSNumber {
                            cfg.autoEscalateStrongModel = escNum.intValue != 0
                        } else if let escStr = pcBundle["auto_escalate_strong_model"] as? String {
                            cfg.autoEscalateStrongModel = escStr == "1" || escStr.lowercased() == "true"
                        }
                        if let sm = pcBundle["strong_model"] as? String, !sm.isEmpty { cfg.strongModel = sm }
                        if let lv = pcBundle["live_voice_mode_enabled"] as? Bool {
                            cfg.liveVoiceModeEnabled = lv
                        } else if let lvNum = pcBundle["live_voice_mode_enabled"] as? NSNumber {
                            cfg.liveVoiceModeEnabled = lvNum.intValue != 0
                        } else if let lvStr = pcBundle["live_voice_mode_enabled"] as? String {
                            cfg.liveVoiceModeEnabled = lvStr == "1" || lvStr.lowercased() == "true"
                        }
                        if let lm = pcBundle["live_voice_model"] as? String, !lm.isEmpty { cfg.liveVoiceModel = lm }
                        if let u = pcBundle["open_ai_base_url"] as? String, !u.isEmpty { cfg.openAiBaseUrl = u }
                        if let m = pcBundle["open_ai_model"] as? String, !m.isEmpty { cfg.openAiModel = m }
                        if let v = pcBundle["voice_profile"] as? String, let vp = VoiceProfile.fromWire(v) {
                            cfg.voiceProfile = vp
                            if pcBundle["voice_profile_en"] == nil { cfg.voiceProfileEn = vp }
                            if pcBundle["voice_profile_de"] == nil { cfg.voiceProfileDe = vp }
                        }
                        if let vEn = pcBundle["voice_profile_en"] as? String, let vpEn = VoiceProfile.fromWire(vEn) {
                            cfg.voiceProfileEn = vpEn
                        }
                        if let vDe = pcBundle["voice_profile_de"] as? String, let vpDe = VoiceProfile.fromWire(vDe) {
                            cfg.voiceProfileDe = vpDe
                        }
                        if let h = pcBundle["hud_color_theme"] as? String, !h.isEmpty { cfg.hudTheme = HudTheme.fromStored(h) }
                        if let p = pcBundle["persona_style"] as? String, let ps = PersonaStyle(rawValue: p) { cfg.personaStyle = ps }
                        if let l = pcBundle["language_mode"] as? String, let lm = LanguageMode(rawValue: l) { cfg.languageMode = lm }
                        if let u = pcBundle["user_title"] as? String, !u.isEmpty { cfg.userTitle = u }
                        if let n = pcBundle["custom_system_notes"] as? String, !n.isEmpty { cfg.customSystemNotes = n }
                        if pcBundle["max_agent_steps"] != nil {
                            let rawSteps = Self.intFromAny(pcBundle["max_agent_steps"], fallback: cfg.maxAgentSteps)
                            cfg.maxAgentSteps = JarvisSettings.clampAgentSteps(rawSteps)
                        }
                        if let cur = pcBundle["cost_currency"] as? String, !cur.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                            cfg.costCurrency = CostCurrency.fromCode(cur)
                        }
                        if let autoNotes = pcBundle["notes_auto_show_window"] as? Bool {
                            cfg.notesAutoShowWindow = autoNotes
                        } else if let autoNotesNum = pcBundle["notes_auto_show_window"] as? NSNumber {
                            cfg.notesAutoShowWindow = autoNotesNum.intValue != 0
                        } else if let autoNotesStr = pcBundle["notes_auto_show_window"] as? String {
                            cfg.notesAutoShowWindow = autoNotesStr == "1" || autoNotesStr.lowercased() == "true"
                        }
                        if cfg.homeAssistantUrl.isEmpty, let ha = pcBundle["home_assistant_url"] as? String, !ha.isEmpty {
                            cfg.homeAssistantUrl = ha
                        }
                        if cfg.alexaDefaultDevice.isEmpty, let ad = pcBundle["alexa_default_device"] as? String, !ad.isEmpty {
                            cfg.alexaDefaultDevice = ad
                        }
                        if cfg.alexaWebhookUrl.isEmpty, let aw = pcBundle["alexa_webhook_url"] as? String, !aw.isEmpty {
                            cfg.alexaWebhookUrl = aw
                        }
                        if cfg.googleClientId.isEmpty, let v = pcBundle["google_client_id"] as? String, !v.isEmpty {
                            cfg.googleClientId = v
                        }
                        if cfg.googleAccountEmail.isEmpty, let v = pcBundle["google_account_email"] as? String, !v.isEmpty {
                            cfg.googleAccountEmail = v
                        }
                        if pcBundle["google_notes_drive_sync_enabled"] != nil {
                            cfg.googleNotesDriveSyncEnabled = Self.boolFromAny(
                                pcBundle["google_notes_drive_sync_enabled"],
                                defaultValue: cfg.googleNotesDriveSyncEnabled
                            )
                        }
                        if pcBundle["google_workspace_enterprise_keep"] != nil {
                            cfg.googleWorkspaceEnterpriseKeep = Self.boolFromAny(
                                pcBundle["google_workspace_enterprise_keep"],
                                defaultValue: cfg.googleWorkspaceEnterpriseKeep
                            )
                        }
                        if cfg.spotifyClientId.isEmpty, let v = pcBundle["spotify_client_id"] as? String, !v.isEmpty {
                            cfg.spotifyClientId = v
                        }
                        if cfg.spotifyAccountName.isEmpty, let v = pcBundle["spotify_account_name"] as? String, !v.isEmpty {
                            cfg.spotifyAccountName = v
                        }
                        if cfg.spotifyProductTier.isEmpty, let v = pcBundle["spotify_product_tier"] as? String, !v.isEmpty {
                            cfg.spotifyProductTier = v
                        }
                    }

                    if let snap = pcBundle["sync_snapshot"] as? [String: Any] {
                        let outcome = store.mergeSyncSnapshotDetailed(snap, selfDeviceId: settingsProvider().deviceId)
                        if let gc = outcome.updatedGlobalConfig {
                            applyRemoteGlobalConfig(gc)
                        }
                        if let selfUpdate = outcome.updatedSelfDevice {
                            applyRemoteSelfDeviceUpdate(selfUpdate)
                        }
                    }
                }

                // Register host device record in CRDT store if absent
                let hostDevId = parsed.hostDeviceId.isEmpty ? "dev_host_\(parsed.host.replacingOccurrences(of: ".", with: "_"))" : parsed.hostDeviceId
                if hostDevId != settingsProvider().deviceId && store.getMeshDevice(hostDevId) == nil {
                    let nowMs = Self.nowMs()
                    let lanList = parsed.host.isEmpty ? [] : ["http://\(parsed.host):\(parsed.port)"]
                    let vpnList = parsed.vpnHost.isEmpty ? [] : ["http://\(parsed.vpnHost):\(parsed.port)"]
                    let hostRec = MeshDeviceRecord(
                        deviceId: hostDevId,
                        displayName: parsed.hostDisplayName,
                        deviceType: parsed.hostDeviceType,
                        platform: parsed.hostPlatform.isEmpty ? "windows" : parsed.hostPlatform,
                        capabilities: [],
                        lanUrls: lanList,
                        vpnUrls: vpnList,
                        online: true,
                        appVersion: parsed.schemeVersion == "v2" ? "6.10.0" : "4.1.0",
                        lastSeenMs: nowMs,
                        updatedAtMs: nowMs,
                        revoked: false
                    )
                    _ = store.upsertMeshDevice(hostRec, notify: false)
                }

                // Ensure mesh credentials exist even after legacy v1 join
                _ = keychain.ensureMeshCredentials()
                summary = importedFromHost > 0
                    ? "Joined mesh & synced keys with \(parsed.hostDisplayName)"
                    : "Joined mesh via \(parsed.hostDisplayName)"
            } catch {
                updateStatus {
                    $0.isPairing = false
                    $0.pairingStatus = "Linked URL, bootstrap error: \(error.localizedDescription)"
                }
                reconnectNow()
                return .failure(error)
            }
        }

        updateStatus {
            $0.isPairing = false
            $0.pairingStatus = summary
        }
        reconnectNow()
        recomputeAndEmitStatus()
        return .success(summary)
    }

    // MARK: - Smart Capability Auto-Routing, Wake Arbitration, Intercom, Stark Drop, Continuity & Opt-In Clipboard

    /// Finds the best mesh device advertising a given capability (online peers preferred first).
    func findDevice(withCapability capability: String, excludeSelf: Bool = false) -> MeshDeviceRecord? {
        let needle = capability.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !needle.isEmpty else { return nil }
        let selfId = settingsProvider().deviceId
        let onlineIds = onlineDeviceIds()
        let matches = store.listMeshDevices(includeRevoked: false).compactMap { rec -> MeshDeviceRecord? in
            if excludeSelf && rec.deviceId == selfId { return nil }
            let hasCap = rec.capabilities.contains { $0.lowercased() == needle }
            guard hasCap else { return nil }
            var copy = rec
            copy.online = (rec.deviceId == selfId) || onlineIds.contains(rec.deviceId) || rec.online
            return copy
        }
        return matches.sorted { a, b in
            if a.online != b.online { return a.online && !b.online }
            if a.lastSeenMs != b.lastSeenMs { return a.lastSeenMs > b.lastSeenMs }
            return a.displayName < b.displayName
        }.first
    }

    /// Broadcasts a `wake_claim` across all connected mesh peers and resolves the unique N-way winner within 65 ms.
    func arbitrateWake(
        peakRms: Float,
        screenUnlocked: Bool = true,
        userActiveLast30s: Bool = true,
        windowMs: UInt64 = 65
    ) async -> Bool {
        guard isConnected else { return true }
        let s = keychain.ensureSelfIdentity()
        let nowMs = Self.nowMs()
        let localClaim = WakeClaim(
            device: s.deviceType.rawValue,
            peakRms: peakRms,
            screenUnlocked: screenUnlocked,
            userActiveLast30s: userActiveLast30s,
            tsMs: nowMs,
            deviceId: s.deviceId
        )
        let winner = await WakeArbitrator.collectAndResolve(
            localClaim: localClaim,
            windowMs: windowMs,
            broadcast: { claim in
                self.sendEnvelope([
                    "type": "wake_claim",
                    "device": claim.device,
                    "peak_rms": claim.peakRms,
                    "screen_unlocked": claim.screenUnlocked,
                    "user_active_last_30s": claim.userActiveLast30s,
                    "ts_ms": claim.tsMs
                ], toDeviceId: "*")
            },
            collectRemoteClaims: {
                let cutoff = Self.nowMs() - 1_500
                return self.withLock {
                    self.recentWakeClaims = self.recentWakeClaims.filter { $0.tsMs >= cutoff }
                    return self.recentWakeClaims
                }
            }
        )
        return winner.isEmpty || winner == localClaim.identifier
    }

    /// Broadcasts or targets an Intercom voice announcement across mesh device(s).
    func sendIntercom(target: String, message: String, language: String = "") async -> (Bool, String) {
        let cleanMsg = message.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanMsg.isEmpty else { return (false, "Missing intercom message.") }
        let targets = resolveTargetDevices(target)
        guard !targets.isEmpty else {
            return (false, "No mesh device matched '\(target)'.")
        }
        let s = settingsProvider()
        let selfId = s.deviceId
        let senderName = s.deviceName.isEmpty ? "Apple Device" : s.deviceName
        let lang = language.isEmpty ? LanguageDetector.detect(text: cleanMsg, mode: s.languageMode).rawValue : language

        var announcedNames: [String] = []
        for dev in targets {
            if dev.deviceId == selfId {
                soundFX.play(.wake)
                postLocalBanner(title: "Intercom from \(senderName)", body: cleanMsg)
                DispatchQueue.main.async { [weak self] in
                    self?.onIntercomReceived?(senderName, cleanMsg, lang, true)
                }
                announcedNames.append(dev.displayName)
                continue
            }
            let directSock: PeerSocket? = withLock {
                peerSockets.values.first(where: { $0.connected && $0.peerDeviceId == dev.deviceId })
            }
            if let sock = directSock, sock.isLegacyEndpoint {
                _ = await executeDirectHttpAction(
                    baseUrl: sock.endpointKey,
                    action: "notify",
                    payload: ["title": "Intercom from \(senderName)", "value": cleanMsg]
                )
            } else {
                sendEnvelope([
                    "type": "intercom",
                    "message": cleanMsg,
                    "sender_name": senderName,
                    "language": lang,
                    "speak": true
                ], toDeviceId: dev.deviceId)
            }
            announcedNames.append(dev.displayName)
        }
        return (true, "Broadcast intercom announcement to \(announcedNames.joined(separator: ", ")).")
    }

    /// Universal Stark Drop (up to 25 MB): beams an image or binary file to any mesh target device.
    func beamFileToDevice(target: String, filename: String, mimeType: String, bytes: Data) async -> (Bool, String) {
        guard !bytes.isEmpty else { return (false, "File data is empty.") }
        guard bytes.count <= 25 * 1024 * 1024 else {
            return (false, "File exceeds the 25 MB Stark Drop transfer limit.")
        }
        let cleanName = CryptoBootstrap.sanitizeFilename(filename)
        let payload: [String: Any] = [
            "filename": cleanName,
            "mime_type": mimeType,
            "data_b64": bytes.base64EncodedString()
        ]
        return await relayToDevice(target: target, action: "receive_file", payload: payload)
    }

    /// Hands off active media/URL to another mesh device and optionally pauses local playback.
    func handoffMedia(target: String, url: String?, pauseLocal: Bool = true) async -> (Bool, String) {
        var resolvedUrl = (url ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if resolvedUrl.isEmpty {
            let clip = await MainActor.run { UIPasteboard.general.string ?? "" }
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if clip.lowercased().hasPrefix("http://") || clip.lowercased().hasPrefix("https://") {
                resolvedUrl = clip
            }
        }
        if resolvedUrl.isEmpty, let winPeer = findDevice(withCapability: "screen_vision", excludeSelf: true), winPeer.online {
            let (ok, activeUrl) = await relayToDevice(target: winPeer.deviceId, action: "get_active_url", payload: [:])
            let trimmed = activeUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            if ok && (trimmed.lowercased().hasPrefix("http://") || trimmed.lowercased().hasPrefix("https://")) {
                resolvedUrl = trimmed
            }
        }
        guard !resolvedUrl.isEmpty else {
            return (false, "No URL specified or found on clipboard/browser to hand off.")
        }
        if pauseLocal {
            DispatchQueue.main.async { [weak self] in
                self?.onMediaPauseRequested?()
            }
        }
        return await relayToDevice(
            target: target,
            action: "media_handoff",
            payload: ["url": resolvedUrl, "value": resolvedUrl]
        )
    }

    // MARK: - Conversation Continuity ("Follow Me")

    func publishConversationTurn(role: String, text: String) {
        let s = settingsProvider()
        guard s.conversationContinuityEnabled else { return }
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        let secret = keychain.getSecret(.meshSecret).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !secret.isEmpty else { return }

        let nowMs = Self.nowMs()
        let devName = s.deviceName.isEmpty ? "Apple Device" : s.deviceName
        var turns = loadDecryptedConversationTurnsLockedFallback(secret: secret)
        turns.append(MeshConversationTurn(
            role: role,
            text: String(clean.prefix(400)),
            tsMs: nowMs,
            deviceName: devName
        ))
        if turns.count > 8 {
            turns = Array(turns.suffix(8))
        }
        withLock { cachedConversationTurns = turns }

        let existingTs = store.getConversationTail()?.updatedAtMs ?? 0
        let ts = max(existingTs + 1, nowMs)
        if let encrypted = try? CryptoBootstrap.encryptConversationTail(
            meshSecret: secret,
            turns: turns,
            updatedAtMs: ts
        ) {
            store.setConversationTail(encrypted, notify: true)
        }
    }

    func loadRecentCrossDeviceTurns(withinMinutes: Double = 30.0) -> [MeshConversationTurn] {
        let s = settingsProvider()
        guard s.conversationContinuityEnabled else { return [] }
        let secret = keychain.getSecret(.meshSecret).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !secret.isEmpty else { return [] }
        let allTurns = loadDecryptedConversationTurnsLockedFallback(secret: secret)
        let cutoffMs = Self.nowMs() - Int64(withinMinutes * 60.0 * 1000.0)
        let recent = allTurns.filter { $0.tsMs >= cutoffMs }
        guard let latest = recent.last else { return [] }
        let selfName = s.deviceName.isEmpty ? "Apple Device" : s.deviceName
        let hasRemoteTurn = recent.contains { !$0.deviceName.isEmpty && $0.deviceName != selfName }
        return (hasRemoteTurn || latest.tsMs >= cutoffMs) ? Array(recent.suffix(8)) : []
    }

    private func loadDecryptedConversationTurnsLockedFallback(secret: String) -> [MeshConversationTurn] {
        if let stored = store.getConversationTail(),
           let decoded = try? CryptoBootstrap.decryptConversationTail(meshSecret: secret, tail: stored) {
            withLock { cachedConversationTurns = decoded }
            return decoded
        }
        return withLock { cachedConversationTurns }
    }

    // MARK: - Opt-In Live Clipboard Auto-Sync (STRICTLY OFF BY DEFAULT)

    /// Evaluates whether an inbound `clipboard_push` should be accepted (enforcing opt-in + SHA-256 loop guard).
    func shouldAcceptInboundClipboardPush(text: String, sha256: String?) -> Bool {
        guard settingsProvider().liveClipboardAutoSync else { return false }
        let clean = String(text.prefix(8000))
        guard !clean.isEmpty else { return false }
        let hash = (sha256?.isEmpty == false) ? sha256!.lowercased() : CryptoBootstrap.sha256Hex(clean)
        return withLock {
            if hash == lastReceivedClipboardHash || hash == lastPushedClipboardHash {
                return false
            }
            lastReceivedClipboardHash = hash
            return true
        }
    }

    /// Called when the app returns to `.active`. Does NOTHING unless `liveClipboardAutoSync == true`.
    func handleForegroundClipboardAutoSync() async {
        guard settingsProvider().liveClipboardAutoSync else { return }
        guard isConnected else { return }
        let clip: String = await MainActor.run {
            guard UIPasteboard.general.hasStrings else { return "" }
            return UIPasteboard.general.string ?? ""
        }
        let clean = String(clip.prefix(8000))
        guard !clean.isEmpty else { return }
        let hash = CryptoBootstrap.sha256Hex(clean)
        let shouldSend: Bool = withLock {
            if hash == lastReceivedClipboardHash || hash == lastPushedClipboardHash {
                return false
            }
            lastPushedClipboardHash = hash
            return true
        }
        guard shouldSend else { return }
        sendEnvelope([
            "type": "clipboard_push",
            "text": clean,
            "sha256": hash,
            "auto_sync": true
        ], toDeviceId: "*")
    }

    /// Explicit 1-tap manual clipboard push to connected mesh devices (works even with auto-sync off).
    func pushClipboardToMeshManual() async -> (Bool, String) {
        let clip: String = await MainActor.run { UIPasteboard.general.string ?? "" }
        guard !clip.isEmpty else { return (false, "Clipboard is empty.") }
        let trimmed = String(clip.prefix(8000))
        let hash = CryptoBootstrap.sha256Hex(trimmed)
        withLock { lastPushedClipboardHash = hash }
        let (ok, msg) = await relayToDevice(target: "others", action: "set_clipboard", payload: ["text": trimmed, "value": trimmed])
        if ok {
            return (true, "Pushed \(trimmed.count) characters to mesh clipboard.")
        }
        if isConnected {
            sendEnvelope(["type": "clipboard_push", "text": trimmed, "sha256": hash, "auto_sync": false], toDeviceId: "*")
            return (true, "Broadcast \(trimmed.count) characters to mesh.")
        }
        return (false, msg)
    }

    /// Explicit 1-tap manual clipboard pull from linked PC / peer device.
    func pullClipboardFromPeerManual() async -> (Bool, String) {
        var result = await relayToDevice(target: "pc", action: "get_clipboard", payload: [:])
        if !result.0 {
            result = await relayToDevice(target: "others", action: "get_clipboard", payload: [:])
        }
        guard result.0 else { return result }
        let text = result.1
        guard !text.isEmpty else { return (false, "Remote clipboard is empty.") }
        let hash = CryptoBootstrap.sha256Hex(text)
        withLock { lastReceivedClipboardHash = hash }
        await MainActor.run { UIPasteboard.general.string = text }
        return (true, "Pulled \(text.count) characters to this device's clipboard.")
    }

    // MARK: - Targeted Mesh Device Resolution & Relay

    private static let singularCategoryAliases: Set<String> = [
        "pc", "windows", "windows pc", "computer",
        "desktop", "desktop pc",
        "laptop", "notebook",
        "phone", "mobile", "smartphone", "handy", "android", "iphone",
        "tablet", "ipad",
        "tv", "tv_hub", "tv hub"
    ]

    static func stripCategoryModifiers(_ rawLower: String) -> String {
        var s = rawLower.trimmingCharacters(in: .whitespacesAndNewlines)
        let leadingPrefixes = [
            "my ", "the ", "mein ", "meine ", "meinen ", "meinem ",
            "priority ", "primary ", "default ", "haupt "
        ]
        var changed = true
        while changed {
            changed = false
            for prefix in leadingPrefixes {
                if s.hasPrefix(prefix) {
                    s = String(s.dropFirst(prefix.count)).trimmingCharacters(in: .whitespacesAndNewlines)
                    changed = true
                    break
                }
            }
        }
        if s.hasPrefix("haupt"), s.count > 5 {
            let tail = String(s.dropFirst(5)).trimmingCharacters(in: CharacterSet(charactersIn: "- "))
            if singularCategoryAliases.contains(tail) {
                s = tail
            }
        }
        return s
    }

    /// Pure deterministic O(N) priority target resolver (shared by live runtime and unit tests).
    static func resolveTargets(
        _ target: String,
        devices: [MeshDeviceRecord],
        selfDeviceId: String,
        selfDeviceType: DeviceType = .phone,
        priorityDevices: [String: String] = [:]
    ) -> MeshResolveOutcome {
        let all = devices.filter { !$0.revoked }
        let q = target.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !q.isEmpty, !all.isEmpty else {
            return MeshResolveOutcome(targets: [], fallbackFromPriorityName: nil, offlinePriorityName: nil)
        }

        let priorityMap = JarvisSettings.normalizePriorityDevices(priorityDevices)
        func isPriority(_ dev: MeshDeviceRecord) -> Bool {
            priorityMap[dev.deviceType.rawValue] == dev.deviceId
        }

        // 1. Special keywords
        if q == "self" || q == "this" || q == "this device" || q == "local" || q == "here"
            || (!selfDeviceId.isEmpty && q == selfDeviceId.lowercased()) {
            return MeshResolveOutcome(
                targets: all.filter { $0.deviceId == selfDeviceId },
                fallbackFromPriorityName: nil,
                offlinePriorityName: nil
            )
        }
        if q == "all" || q == "everywhere" || q == "*" {
            return MeshResolveOutcome(targets: all, fallbackFromPriorityName: nil, offlinePriorityName: nil)
        }
        if q == "others" || q == "other devices" || q == "peers" {
            return MeshResolveOutcome(
                targets: all.filter { $0.deviceId != selfDeviceId },
                fallbackFromPriorityName: nil,
                offlinePriorityName: nil
            )
        }

        // 2. Plural category selectors -> broadcast to ALL matching devices (online if any online, else all)
        let pluralMatches: [MeshDeviceRecord]?
        switch q {
        case "all phones", "phones", "every phone", "alle handys", "handys":
            pluralMatches = all.filter { $0.deviceType == .phone }
        case "all tablets", "tablets", "all ipads", "ipads", "alle tablets":
            pluralMatches = all.filter { $0.deviceType == .tablet || (q.contains("ipad") && $0.platform == "ipados") }
        case "all pcs", "pcs", "all computers", "alle pcs":
            pluralMatches = all.filter { $0.platform == "windows" || $0.deviceType == .desktop || $0.deviceType == .laptop }
        case "all desktops", "desktops":
            pluralMatches = all.filter { $0.deviceType == .desktop }
        case "all laptops", "laptops":
            pluralMatches = all.filter { $0.deviceType == .laptop }
        case "all tvs", "tvs":
            pluralMatches = all.filter { $0.deviceType == .tvHub }
        default:
            pluralMatches = nil
        }
        if let matches = pluralMatches {
            guard !matches.isEmpty else {
                return MeshResolveOutcome(targets: [], fallbackFromPriorityName: nil, offlinePriorityName: nil)
            }
            let online = matches.filter(\.online)
            let pool = online.isEmpty ? matches : online
            let sorted = pool.sorted { a, b in
                let aP = isPriority(a)
                let bP = isPriority(b)
                if aP != bP { return aP && !bP }
                if a.lastSeenMs != b.lastSeenMs { return a.lastSeenMs > b.lastSeenMs }
                let cmp = a.displayName.localizedCaseInsensitiveCompare(b.displayName)
                if cmp != .orderedSame { return cmp == .orderedAscending }
                return a.deviceId < b.deviceId
            }
            return MeshResolveOutcome(targets: sorted, fallbackFromPriorityName: nil, offlinePriorityName: nil)
        }

        // 3. Exact deviceId match
        if let exactId = all.first(where: { $0.deviceId.lowercased() == q }) {
            return MeshResolveOutcome(targets: [exactId], fallbackFromPriorityName: nil, offlinePriorityName: nil)
        }

        // 4. Exact displayName match (case-insensitive; prefer online priority > online > offline priority)
        let exactNames = all.filter { $0.displayName.lowercased() == q }
        if !exactNames.isEmpty {
            let sorted = exactNames.sorted { a, b in
                let aOnP = a.online && isPriority(a)
                let bOnP = b.online && isPriority(b)
                if aOnP != bOnP { return aOnP && !bOnP }
                if a.online != b.online { return a.online && !b.online }
                let aP = isPriority(a)
                let bP = isPriority(b)
                if aP != bP { return aP && !bP }
                if a.lastSeenMs != b.lastSeenMs { return a.lastSeenMs > b.lastSeenMs }
                return a.deviceId < b.deviceId
            }
            return MeshResolveOutcome(targets: [sorted[0]], fallbackFromPriorityName: nil, offlinePriorityName: nil)
        }

        // 5. Singular category / platform selector -> single deterministic winner with priority precedence
        let cleaned = stripCategoryModifiers(q)
        let singularSpec: (candidates: [MeshDeviceRecord], priorityCategories: [DeviceType])?
        switch cleaned {
        case "pc", "windows", "windows pc", "computer":
            singularSpec = (
                all.filter { $0.platform == "windows" || $0.deviceType == .desktop || $0.deviceType == .laptop },
                [.desktop, .laptop]
            )
        case "desktop", "desktop pc":
            singularSpec = (all.filter { $0.deviceType == .desktop }, [.desktop])
        case "laptop", "notebook":
            singularSpec = (all.filter { $0.deviceType == .laptop }, [.laptop])
        case "phone", "mobile", "smartphone", "handy", "android", "iphone":
            singularSpec = (
                all.filter {
                    $0.deviceType == .phone
                        || (cleaned == "android" && $0.platform == "android")
                        || (cleaned == "iphone" && $0.platform == "ios")
                },
                [.phone]
            )
        case "tablet", "ipad":
            singularSpec = (
                all.filter { $0.deviceType == .tablet || (cleaned == "ipad" && $0.platform == "ipados") },
                [.tablet]
            )
        case "tv", "tv_hub", "tv hub":
            singularSpec = (all.filter { $0.deviceType == .tvHub }, [.tvHub])
        default:
            singularSpec = nil
        }

        if let spec = singularSpec, !spec.candidates.isEmpty {
            let candidates = spec.candidates
            let priorityRecs: [MeshDeviceRecord] = spec.priorityCategories.compactMap { cat in
                guard let pid = priorityMap[cat.rawValue] else { return nil }
                return candidates.first(where: { $0.deviceId == pid })
            }

            // (a) Online Priority device for this category
            if let onlinePriority = priorityRecs.first(where: { $0.online }) {
                return MeshResolveOutcome(
                    targets: [onlinePriority],
                    fallbackFromPriorityName: nil,
                    offlinePriorityName: nil
                )
            }

            // (b) Online fallback (non-self preferred when called from another device type, else highest lastSeenMs, then displayName)
            let onlineCandidates = candidates.filter(\.online)
            if !onlineCandidates.isEmpty {
                let preferNonSelf = !spec.priorityCategories.contains(selfDeviceType)
                let sortedOnline = onlineCandidates.sorted { a, b in
                    if preferNonSelf {
                        let aNonSelf = a.deviceId != selfDeviceId
                        let bNonSelf = b.deviceId != selfDeviceId
                        if aNonSelf != bNonSelf { return aNonSelf && !bNonSelf }
                    }
                    if a.lastSeenMs != b.lastSeenMs { return a.lastSeenMs > b.lastSeenMs }
                    let cmp = a.displayName.localizedCaseInsensitiveCompare(b.displayName)
                    if cmp != .orderedSame { return cmp == .orderedAscending }
                    return a.deviceId < b.deviceId
                }
                let offlinePrio = priorityRecs.first(where: { !$0.online })
                return MeshResolveOutcome(
                    targets: [sortedOnline[0]],
                    fallbackFromPriorityName: offlinePrio?.displayName,
                    offlinePriorityName: nil
                )
            }

            // (c) Offline Priority device
            if let offlinePriority = priorityRecs.first {
                return MeshResolveOutcome(
                    targets: [offlinePriority],
                    fallbackFromPriorityName: nil,
                    offlinePriorityName: offlinePriority.displayName
                )
            }

            // (d) Offline fallback
            let sortedOffline = candidates.sorted { a, b in
                if a.lastSeenMs != b.lastSeenMs { return a.lastSeenMs > b.lastSeenMs }
                let cmp = a.displayName.localizedCaseInsensitiveCompare(b.displayName)
                if cmp != .orderedSame { return cmp == .orderedAscending }
                return a.deviceId < b.deviceId
            }
            return MeshResolveOutcome(
                targets: [sortedOffline[0]],
                fallbackFromPriorityName: nil,
                offlinePriorityName: nil
            )
        }

        // 6. Case-insensitive substring on displayName
        let subMatches = all.filter { $0.displayName.lowercased().contains(q) }
        if !subMatches.isEmpty {
            let sorted = subMatches.sorted { a, b in
                let aOnP = a.online && isPriority(a)
                let bOnP = b.online && isPriority(b)
                if aOnP != bOnP { return aOnP && !bOnP }
                if a.online != b.online { return a.online && !b.online }
                let aP = isPriority(a)
                let bP = isPriority(b)
                if aP != bP { return aP && !bP }
                if a.displayName.count != b.displayName.count { return a.displayName.count < b.displayName.count }
                return a.displayName.localizedCaseInsensitiveCompare(b.displayName) == .orderedAscending
            }
            return MeshResolveOutcome(targets: [sorted[0]], fallbackFromPriorityName: nil, offlinePriorityName: nil)
        }

        return MeshResolveOutcome(targets: [], fallbackFromPriorityName: nil, offlinePriorityName: nil)
    }

    func resolveTargetDevicesWithMeta(
        _ target: String,
        onlineIdsOverride: Set<String>? = nil
    ) -> MeshResolveOutcome {
        let s = settingsProvider()
        let selfId = s.deviceId
        var all = store.listMeshDevices(includeRevoked: false)
        if !selfId.isEmpty && !all.contains(where: { $0.deviceId == selfId }) {
            all.insert(
                MeshDeviceRecord(
                    deviceId: selfId,
                    displayName: s.deviceName.isEmpty ? "Apple Device" : s.deviceName,
                    deviceType: s.deviceType,
                    platform: currentSelfPlatform(),
                    capabilities: MeshCapabilities.appleDefault,
                    online: true
                ),
                at: 0
            )
        }
        let onlineIds = onlineIdsOverride ?? onlineDeviceIds()
        all = all.map { rec in
            var copy = rec
            copy.online = onlineIds.contains(rec.deviceId) || rec.deviceId == selfId
            return copy
        }
        return Self.resolveTargets(
            target,
            devices: all,
            selfDeviceId: selfId,
            selfDeviceType: s.deviceType,
            priorityDevices: s.priorityDevices
        )
    }

    func resolveTargetDevices(_ target: String) -> [MeshDeviceRecord] {
        resolveTargetDevicesWithMeta(target).targets
    }

    func relayToDevice(target: String, action: String, payload: [String: Any] = [:]) async -> (Bool, String) {
        let outcome = resolveTargetDevicesWithMeta(target)
        let targets = outcome.targets
        let selfId = settingsProvider().deviceId
        let normAction = action.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()

        if targets.isEmpty {
            // Backward-compatible fallback: if targeting a Windows PC and pcBridgeUrl is configured directly
            let q = Self.stripCategoryModifiers(target.trimmingCharacters(in: .whitespacesAndNewlines).lowercased())
            if (q == "pc" || q == "desktop" || q == "laptop" || q == "windows" || q == "computer" || q == "others"),
               let httpRes = await executeDirectHttpAction(baseUrl: activeBaseUrl(), action: normAction, payload: payload) {
                return httpRes
            }
            return (false, "No mesh device matched '\(target)'. Use mesh_list_devices to inspect connected devices.")
        }

        if targets.count == 1, let single = targets.first {
            let (ok, rawMsg) = await relayToSingleDevice(single, selfId: selfId, action: normAction, payload: payload)
            var finalMsg = rawMsg
            if let fallbackName = outcome.fallbackFromPriorityName, !fallbackName.isEmpty {
                finalMsg += " (Note: priority device '\(fallbackName)' is offline; routed to '\(single.displayName)')"
            } else if !ok, let offlinePriority = outcome.offlinePriorityName, !offlinePriority.isEmpty,
                      !finalMsg.lowercased().contains("priority") {
                finalMsg = "Priority \(single.deviceType.displayName.lowercased()) '\(offlinePriority)' is currently offline or unreachable."
            }
            return (ok, finalMsg)
        }

        var parts: [String] = []
        var anyOk = false
        for dev in targets {
            let (ok, msg) = await relayToSingleDevice(dev, selfId: selfId, action: normAction, payload: payload)
            if ok { anyOk = true }
            parts.append("[\(dev.displayName)] \(msg)")
        }
        return (anyOk, parts.joined(separator: "\n"))
    }

    private func relayToSingleDevice(
        _ device: MeshDeviceRecord,
        selfId: String,
        action: String,
        payload: [String: Any]
    ) async -> (Bool, String) {
        if device.deviceId == selfId {
            let (ok, out, _) = await executeLocalSelfAction(action: action, payload: payload)
            return (ok, out)
        }

        // Check if we have a legacy /ws/phone direct connection to this device -> prefer direct HTTP /action
        let directSocket: PeerSocket? = withLock {
            peerSockets.values.first(where: { $0.connected && $0.peerDeviceId == device.deviceId })
        }
        if let sock = directSocket, sock.isLegacyEndpoint {
            if let res = await executeDirectHttpAction(baseUrl: sock.endpointKey, action: action, payload: payload) {
                return res
            }
        }

        // Prefer /ws/mesh relay_tool when connected to any mesh socket
        let hasMeshSocket = withLock {
            peerSockets.values.contains { $0.connected && !$0.isLegacyEndpoint }
        }
        if hasMeshSocket {
            let reqId = "rel_\(KeychainStore.randomHex(byteCount: 6))"
            let msg: [String: Any] = [
                "type": "relay_tool",
                "request_id": reqId,
                "action": action,
                "payload": payload
            ]
            let idleTimeoutSec: Double
            let hardCapSec: Double
            if action == "run_directive" {
                idleTimeoutSec = 95.0
                hardCapSec = 180.0
            } else if action == "invoke_tool" || action == "confirm_action" {
                idleTimeoutSec = 55.0
                hardCapSec = 95.0
            } else if ["analyze_screen", "look_with_camera", "camera_peek"].contains(action) {
                idleTimeoutSec = 48.0
                hardCapSec = 75.0
            } else {
                idleTimeoutSec = 20.0
                hardCapSec = 30.0
            }
            let (ok, out, _) = await sendMeshRelayAndAwaitResult(
                requestId: reqId,
                envelopeBody: msg,
                toDeviceId: device.deviceId,
                idleTimeoutSec: idleTimeoutSec,
                hardCapSec: hardCapSec
            )
            if ok { return (true, out) }
            // Never fall back to HTTP POST /action for run_directive / invoke_tool / confirm_action
            // after already sending over WS, otherwise a slow remote task could execute twice.
            if action == "run_directive" || action == "invoke_tool" || action == "confirm_action" {
                return (false, out)
            }
            // If WS relay failed/timed out for a read/simple action and peer has HTTP endpoints, try direct HTTP fallback
            let urls = (device.lanUrls + device.vpnUrls).map(Self.normalizeBaseUrl).filter { !$0.isEmpty }
            for u in urls {
                if let httpRes = await executeDirectHttpAction(baseUrl: u, action: action, payload: payload) {
                    return httpRes
                }
            }
            return (false, out)
        }

        // Direct HTTP fallback over stored LAN or Tailscale VPN URLs
        let urls = (device.lanUrls + device.vpnUrls).map(Self.normalizeBaseUrl).filter { !$0.isEmpty }
        for u in urls {
            if let httpRes = await executeDirectHttpAction(baseUrl: u, action: action, payload: payload) {
                return httpRes
            }
        }
        return (false, "Device '\(device.displayName)' is currently offline or unreachable.")
    }

    private func sendMeshRelayAndAwaitResult(
        requestId: String,
        envelopeBody: [String: Any],
        toDeviceId: String,
        idleTimeoutSec: Double,
        hardCapSec: Double
    ) async -> (Bool, String, [String: Any]?) {
        await withCheckedContinuation { (cont: CheckedContinuation<(Bool, String, [String: Any]?), Never>) in
            let entry = PendingRelayEntry(
                continuation: cont,
                idleTimeoutSec: idleTimeoutSec,
                hardCapSec: max(idleTimeoutSec, hardCapSec)
            )
            withLock {
                pendingRelays[requestId] = entry
            }
            sendEnvelope(envelopeBody, toDeviceId: toDeviceId)
            Task { [weak self] in
                while !Task.isCancelled {
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    guard let self else { return }
                    let check: (stillPending: Bool, timedOut: Bool) = self.withLock {
                        guard let current = self.pendingRelays[requestId] else {
                            return (false, false)
                        }
                        let now = Date()
                        let idleElapsed = now.timeIntervalSince(current.lastActivity)
                        let totalElapsed = now.timeIntervalSince(current.startedAt)
                        if idleElapsed >= current.idleTimeoutSec || totalElapsed >= current.hardCapSec {
                            return (true, true)
                        }
                        return (true, false)
                    }
                    if !check.stillPending { return }
                    if check.timedOut {
                        self.completePendingRelay(
                            requestId: requestId,
                            result: (false, "Timed out waiting for mesh response from device.", nil)
                        )
                        return
                    }
                }
            }
        }
    }

    private func bumpPendingRelayActivity(requestId: String) {
        guard !requestId.isEmpty else { return }
        let now = Date()
        withLock {
            pendingRelays[requestId]?.lastActivity = now
        }
    }

    private func completePendingRelay(requestId: String, result: (Bool, String, [String: Any]?)) {
        let entry: PendingRelayEntry? = withLock {
            pendingRelays.removeValue(forKey: requestId)
        }
        entry?.continuation.resume(returning: result)
    }

    private func cancelAllPendingRelays(reason: String) {
        let all: [PendingRelayEntry] = withLock {
            let values = Array(pendingRelays.values)
            pendingRelays.removeAll()
            return values
        }
        for entry in all {
            entry.continuation.resume(returning: (false, reason, nil))
        }
    }

    private func executeDirectHttpAction(baseUrl: String, action: String, payload: [String: Any]) async -> (Bool, String)? {
        let cleanBase = Self.normalizeBaseUrl(baseUrl)
        let tok = keychain.getSecret(.pcBridgeToken)
        guard !cleanBase.isEmpty, !tok.isEmpty, let url = URL(string: "\(cleanBase)/action") else {
            return nil
        }
        var body = payload
        body["action"] = action
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.timeoutInterval = action == "run_directive" ? 115 : 50
        req.setValue("Bearer \(tok)", forHTTPHeaderField: "Authorization")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONSerialization.data(withJSONObject: body)

        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 500
            let parsed = (try? JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
            let ok = (200...299).contains(code) && ((parsed["ok"] as? Bool) ?? true)
            let msg = (parsed["message"] as? String) ?? (parsed["detail"] as? String) ?? "HTTP \(code)"
            return (ok, msg)
        } catch {
            return nil
        }
    }

    // MARK: - Outbound Link Signals

    func pushSyncSnapshot() {
        pushSyncSnapshotAsync()
    }

    func pushSyncSnapshotAsync() {
        let payload: [String: Any] = [
            "type": "sync_delta",
            "payload": store.exportSyncSnapshot()
        ]
        sendEnvelope(payload, toDeviceId: "*")
    }

    func broadcastDeviceUpdate(_ record: MeshDeviceRecord) {
        let msg: [String: Any] = [
            "type": "device_update",
            "device": record.toWireDict()
        ]
        sendEnvelope(msg, toDeviceId: "*")
    }

    func sendCancelRelay() {
        sendEnvelope([
            "type": "cancel_relay",
            "ts_ms": Self.nowMs()
        ], toDeviceId: "*")
    }

    func sendRelayProgress(
        toDeviceId: String,
        requestId: String,
        step: Int,
        maxSteps: Int,
        tool: String,
        detail: String
    ) {
        let target = toDeviceId.trimmingCharacters(in: .whitespacesAndNewlines)
        let rid = requestId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !target.isEmpty, !rid.isEmpty else { return }
        let s = settingsProvider()
        let fromName = s.deviceName.isEmpty
            ? (s.deviceType == .tablet ? "Apple Tablet" : "Apple Phone")
            : s.deviceName
        sendEnvelope([
            "type": "relay_progress",
            "request_id": rid,
            "step": step,
            "max_steps": maxSteps,
            "tool": tool,
            "detail": detail,
            "from_device_name": fromName,
            "ts_ms": Self.nowMs()
        ], toDeviceId: target)
    }

    func tryForwardConfirmationToPc(
        confirmId: String,
        toolName: String,
        summary: String,
        toDeviceId explicitOrigin: String? = nil
    ) -> Bool {
        let cleanedExplicit = (explicitOrigin ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let (active, originId): (Bool, String) = withLock {
            let hasConnected = peerSockets.values.contains { $0.connected }
            let ok = (activePcDirectiveDepth > 0 || !cleanedExplicit.isEmpty) && hasConnected
            if ok { activeRemoteConfirmId = confirmId }
            let resolvedOrigin: String
            if !cleanedExplicit.isEmpty {
                resolvedOrigin = cleanedExplicit
            } else if let tracked = activeRemoteConfirmOriginDeviceId, !tracked.isEmpty {
                resolvedOrigin = tracked
            } else {
                resolvedOrigin = "*"
            }
            return (ok, resolvedOrigin)
        }
        guard active else { return false }
        let s = settingsProvider()
        let fromName = s.deviceName.isEmpty
            ? (s.deviceType == .tablet ? "Apple Tablet" : "Apple Phone")
            : s.deviceName
        sendEnvelope([
            "type": "confirm_prompt",
            "confirm_id": confirmId,
            "tool": toolName,
            "summary": summary,
            "from_device_name": fromName
        ], toDeviceId: originId)
        return true
    }

    @discardableResult
    func sendTargetedConfirmPrompt(
        toDeviceId: String,
        confirmId: String,
        toolName: String,
        summary: String
    ) -> Bool {
        let target = toDeviceId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !target.isEmpty, isConnected else { return false }
        let s = settingsProvider()
        let fromName = s.deviceName.isEmpty
            ? (s.deviceType == .tablet ? "Apple Tablet" : "Apple Phone")
            : s.deviceName
        sendEnvelope([
            "type": "confirm_prompt",
            "confirm_id": confirmId,
            "tool": toolName,
            "summary": summary,
            "from_device_name": fromName,
            "two_phase": true
        ], toDeviceId: target)
        return true
    }

    // MARK: - Multi-Host Persistent WebSockets (`/ws/mesh` + `/ws/phone` fallback)

    /// Deterministic roaming priority:
    /// 1. mDNS-resolved LAN endpoints (non-CGNAT)
    /// 2. Stored LAN URLs (`lan_urls` + non-CGNAT fallback `pcBridgeUrl`)
    /// 3. Tailscale / VPN URLs (`vpn_urls` + `100.64.0.0/10` CGNAT endpoints)
    static func prioritizeEndpoints(
        mdnsUrls: [String],
        savedBridgeUrl: String,
        peerLanUrls: [String],
        peerVpnUrls: [String],
        selfIps: Set<String> = []
    ) -> [String] {
        var mdnsLan: [String] = []
        var storedLan: [String] = []
        var vpnList: [String] = []

        func isVpnUrl(_ norm: String) -> Bool {
            guard let host = URL(string: norm)?.host else { return false }
            return LocalNetworkAddresses.isTailscaleCgnatIPv4(host)
        }

        func valid(_ raw: String) -> String? {
            let norm = Self.normalizeBaseUrl(raw)
            guard !norm.isEmpty else { return nil }
            if let host = URL(string: norm)?.host, selfIps.contains(host) {
                return nil
            }
            return norm
        }

        for raw in mdnsUrls {
            guard let norm = valid(raw) else { continue }
            if isVpnUrl(norm) { vpnList.append(norm) } else { mdnsLan.append(norm) }
        }
        for raw in peerLanUrls {
            guard let norm = valid(raw) else { continue }
            if isVpnUrl(norm) { vpnList.append(norm) } else { storedLan.append(norm) }
        }
        if let savedNorm = valid(savedBridgeUrl) {
            if isVpnUrl(savedNorm) { vpnList.append(savedNorm) } else { storedLan.append(savedNorm) }
        }
        for raw in peerVpnUrls {
            guard let norm = valid(raw) else { continue }
            vpnList.append(norm)
        }

        var ordered: [String] = []
        var seen: Set<String> = []
        for candidate in (mdnsLan + storedLan + vpnList) {
            if !seen.contains(candidate) {
                seen.insert(candidate)
                ordered.append(candidate)
            }
        }
        return ordered
    }

    private func collectCandidateEndpoints() -> [String] {
        let s = settingsProvider()
        let selfId = s.deviceId
        let selfAddrs = LocalNetworkAddresses.detect()
        let selfIps = Set(selfAddrs.lanIps + selfAddrs.vpnIps)

        let disc = withLock { Array(discoveredEndpoints) }
        var peerLan: [String] = []
        var peerVpn: [String] = []
        for dev in store.listMeshDevices(includeRevoked: false) where dev.deviceId != selfId {
            peerLan.append(contentsOf: dev.lanUrls)
            peerVpn.append(contentsOf: dev.vpnUrls)
        }
        return Self.prioritizeEndpoints(
            mdnsUrls: disc,
            savedBridgeUrl: s.pcBridgeUrl,
            peerLanUrls: peerLan,
            peerVpnUrls: peerVpn,
            selfIps: selfIps
        )
    }

    private func connectWebSocket(baseUrl: String, token: String) {
        let normBase = Self.normalizeBaseUrl(baseUrl)
        guard !normBase.isEmpty else { return }

        var wsBase = normBase
        if wsBase.lowercased().hasPrefix("https://") {
            wsBase = "wss://" + wsBase.dropFirst(8)
        } else if wsBase.lowercased().hasPrefix("http://") {
            wsBase = "ws://" + wsBase.dropFirst(7)
        } else if !wsBase.lowercased().hasPrefix("ws://") && !wsBase.lowercased().hasPrefix("wss://") {
            wsBase = "ws://" + wsBase
        }

        let s = settingsProvider()
        let useLegacy = withLock { legacyFallbackEndpoints.contains(normBase) }
        let encTok = token.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? token
        let encDev = s.deviceId.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? s.deviceId
        let encMesh = s.meshId.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? s.meshId

        let wsUrlStr = useLegacy
            ? "\(wsBase)/ws/phone?token=\(encTok)"
            : "\(wsBase)/ws/mesh?token=\(encTok)&device_id=\(encDev)&mesh_id=\(encMesh)"
        guard let url = URL(string: wsUrlStr) else { return }

        var req = URLRequest(url: url)
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let task = URLSession.shared.webSocketTask(with: req)
        let sock = PeerSocket(endpointKey: normBase, task: task, isLegacyEndpoint: useLegacy)

        let replaced: PeerSocket? = withLock {
            let prev = peerSockets[normBase]
            peerSockets[normBase] = sock
            return prev
        }
        replaced?.task.cancel(with: .normalClosure, reason: nil)

        task.resume()
        receiveLoop(for: sock)

        Task { [weak self] in
            guard let self else { return }
            await self.sendHelloAndHeartbeat(to: sock)
            self.pushSyncSnapshot(to: sock)
        }
    }

    private func startGlobalHeartbeatLoop() {
        heartbeatTask?.cancel()
        heartbeatTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 25_000_000_000)
                guard let self else { return }
                let activeSockets: [PeerSocket] = self.withLock {
                    Array(self.peerSockets.values.filter { $0.connected })
                }
                guard !activeSockets.isEmpty else { continue }
                await self.sendHeartbeatToAll(activeSockets)
            }
        }
    }

    private func sendHelloAndHeartbeat(to sock: PeerSocket) async {
        let s = keychain.ensureSelfIdentity()
        let dev = await AppleDeviceTelemetry.snapshot()
        let version = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "6.10.0"
        let plat = currentSelfPlatform()
        let toolNames = localToolNamesProvider?() ?? []
        let hello: [String: Any] = [
            "type": "hello",
            "device_id": s.deviceId,
            "display_name": s.deviceName.isEmpty ? dev.deviceName : s.deviceName,
            "hostname": s.deviceName.isEmpty ? dev.deviceName : s.deviceName,
            "device_type": s.deviceType.rawValue,
            "platform": plat,
            "capabilities": MeshCapabilities.appleDefault,
            "tool_names": toolNames,
            "app_version": version
        ]
        sendEnvelope(hello, toDeviceId: "*", on: [sock])
        await sendHeartbeatToAll([sock])
    }

    private func sendHeartbeatToAll(_ sockets: [PeerSocket]) async {
        let s = settingsProvider()
        let dev = await AppleDeviceTelemetry.snapshot()
        let activeRems = store.listReminders(activeOnly: true).count
        let version = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "6.10.0"
        let plat = currentSelfPlatform()
        if !s.deviceId.isEmpty {
            store.updateMeshDeviceRuntimeStatus(
                deviceId: s.deviceId,
                online: true,
                batteryPct: dev.batteryPct,
                charging: dev.charging,
                lastSeenMs: Self.nowMs()
            )
        }
        let hb: [String: Any] = [
            "type": "heartbeat",
            "device_id": s.deviceId,
            "device_name": s.deviceName.isEmpty ? dev.deviceName : s.deviceName,
            "device_type": s.deviceType.rawValue,
            "platform": plat,
            "battery_pct": dev.batteryPct,
            "charging": dev.charging,
            "network": "Wi-Fi",
            "upcoming_reminders": activeRems,
            "app_version": version
        ]
        sendEnvelope(hb, toDeviceId: "*", on: sockets)
    }

    private func pushSyncSnapshot(to sock: PeerSocket) {
        let payload: [String: Any] = [
            "type": "sync_delta",
            "payload": store.exportSyncSnapshot()
        ]
        sendEnvelope(payload, toDeviceId: "*", on: [sock])
    }

    private func receiveLoop(for sock: PeerSocket) {
        sock.task.receive { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(let message):
                let newlyConnected: Bool = self.withLock {
                    let was = sock.connected
                    sock.connected = true
                    sock.receivedAnyMessage = true
                    return !was
                }
                if newlyConnected {
                    self.recomputeAndEmitStatus()
                }
                if case .string(let text) = message {
                    Task { [weak self] in
                        await self?.handleServerMessage(text, fromSocket: sock)
                    }
                }
                self.receiveLoop(for: sock)

            case .failure:
                let (wasCurrent, shouldRetryLegacy, disconnectedPeerId): (Bool, Bool, String) = self.withLock {
                    guard self.peerSockets[sock.endpointKey] === sock else {
                        return (false, false, "")
                    }
                    self.peerSockets.removeValue(forKey: sock.endpointKey)
                    let retryLegacy: Bool
                    if !sock.receivedAnyMessage && !sock.isLegacyEndpoint {
                        self.legacyFallbackEndpoints.insert(sock.endpointKey)
                        retryLegacy = true
                    } else if sock.isLegacyEndpoint && !sock.receivedAnyMessage {
                        self.legacyFallbackEndpoints.remove(sock.endpointKey)
                        retryLegacy = false
                    } else {
                        retryLegacy = false
                    }
                    return (true, retryLegacy, sock.peerDeviceId)
                }

                if wasCurrent {
                    if !disconnectedPeerId.isEmpty {
                        let stillConnectedElsewhere = self.withLock {
                            self.peerSockets.values.contains { $0.connected && $0.peerDeviceId == disconnectedPeerId }
                        }
                        if !stillConnectedElsewhere {
                            self.store.updateMeshDeviceRuntimeStatus(deviceId: disconnectedPeerId, online: false)
                        }
                    }
                    self.recomputeAndEmitStatus()

                    if shouldRetryLegacy {
                        let tok = self.keychain.getSecret(.pcBridgeToken)
                        if !tok.isEmpty {
                            self.connectWebSocket(baseUrl: sock.endpointKey, token: tok)
                        }
                    }
                }
            }
        }
    }

    // MARK: - Loop-Free Mesh Envelope Transport & Forwarding

    private func wrapEnvelope(_ body: [String: Any], toDeviceId: String = "*", ttl: Int = 3) -> [String: Any] {
        let s = settingsProvider()
        var out = body
        let msgId: String
        if let existing = out["msg_id"] as? String, !existing.isEmpty {
            msgId = existing
        } else {
            msgId = "m_\(KeychainStore.randomHex(byteCount: 6))"
            out["msg_id"] = msgId
        }
        if out["mesh_id"] == nil && !s.meshId.isEmpty {
            out["mesh_id"] = s.meshId
        }
        if out["from_device_id"] == nil && !s.deviceId.isEmpty {
            out["from_device_id"] = s.deviceId
        }
        if out["to_device_id"] == nil {
            out["to_device_id"] = toDeviceId
        }
        if out["ttl"] == nil {
            out["ttl"] = ttl
        }
        recordSeenMessageId(msgId)
        return out
    }

    private func sendEnvelope(_ body: [String: Any], toDeviceId: String = "*", on explicitSockets: [PeerSocket]? = nil) {
        let wrapped = wrapEnvelope(body, toDeviceId: toDeviceId, ttl: 3)
        guard let data = try? JSONSerialization.data(withJSONObject: wrapped),
              let str = String(data: data, encoding: .utf8) else { return }

        let targets: [PeerSocket]
        if let explicit = explicitSockets {
            targets = explicit
        } else {
            targets = withLock {
                if toDeviceId != "*",
                   let direct = peerSockets.values.first(where: { $0.connected && $0.peerDeviceId == toDeviceId }) {
                    return [direct]
                }
                return Array(peerSockets.values.filter { $0.connected })
            }
        }
        for sock in targets {
            sock.task.send(.string(str)) { _ in }
        }
    }

    private func forwardMessage(_ msg: [String: Any], excluding fromSocket: PeerSocket, toDeviceId: String) {
        let ttl = (msg["ttl"] as? Int) ?? 1
        guard ttl > 1 else { return }
        var forwarded = msg
        forwarded["ttl"] = ttl - 1
        guard let data = try? JSONSerialization.data(withJSONObject: forwarded),
              let str = String(data: data, encoding: .utf8) else { return }

        let targets: [PeerSocket] = withLock {
            if toDeviceId != "*",
               let direct = peerSockets.values.first(where: { $0 !== fromSocket && $0.connected && $0.peerDeviceId == toDeviceId }) {
                return [direct]
            }
            return peerSockets.values.filter { $0 !== fromSocket && $0.connected }
        }
        for sock in targets {
            sock.task.send(.string(str)) { _ in }
        }
    }

    /// Returns `true` if `msgId` was already seen within the last 60 seconds; otherwise records it and returns `false`.
    private func isDuplicateOrRecordMessageId(_ msgId: String) -> Bool {
        guard !msgId.isEmpty else { return false }
        let now = Date()
        return withLock {
            let cutoff = now.addingTimeInterval(-60.0)
            if seenMsgIds.count > 200 {
                seenMsgIds = seenMsgIds.filter { $0.value >= cutoff }
            }
            if let prev = seenMsgIds[msgId], prev >= cutoff {
                return true
            }
            seenMsgIds[msgId] = now
            return false
        }
    }

    private func recordSeenMessageId(_ msgId: String) {
        guard !msgId.isEmpty else { return }
        let now = Date()
        withLock {
            seenMsgIds[msgId] = now
        }
    }

    private func handleServerMessage(_ raw: String, fromSocket: PeerSocket) async {
        guard let data = raw.data(using: .utf8),
              let msg = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let mtype = msg["type"] as? String else { return }

        // 1. Loop-free 60s deduplication
        if let msgId = msg["msg_id"] as? String, !msgId.isEmpty {
            if isDuplicateOrRecordMessageId(msgId) { return }
        }

        let s = settingsProvider()
        let selfId = s.deviceId

        // 2. Mesh isolation check
        if let incomingMeshId = (msg["mesh_id"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
           !incomingMeshId.isEmpty,
           !s.meshId.isEmpty,
           incomingMeshId != s.meshId {
            return
        }

        // 3. Ignore echoed messages from self
        let fromDeviceId = ((msg["from_device_id"] as? String) ?? (msg["device_id"] as? String) ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if !fromDeviceId.isEmpty && fromDeviceId == selfId {
            return
        }

        // 4. Mesh routing / forwarding
        let toDeviceId = ((msg["to_device_id"] as? String) ?? "*").trimmingCharacters(in: .whitespacesAndNewlines)
        let effectiveTarget = toDeviceId.isEmpty ? "*" : toDeviceId
        if effectiveTarget == "*" {
            forwardMessage(msg, excluding: fromSocket, toDeviceId: "*")
        } else if !selfId.isEmpty && effectiveTarget != selfId {
            forwardMessage(msg, excluding: fromSocket, toDeviceId: effectiveTarget)
            return
        }

        switch mtype {
        case "hello":
            let host = (msg["display_name"] as? String) ?? (msg["hostname"] as? String) ?? "Windows PC"
            let peerDevId = fromDeviceId.isEmpty ? "dev_peer_\(fromSocket.endpointKey.hashValue)" : fromDeviceId
            let peerPlat = ((msg["platform"] as? String) ?? "windows").lowercased()
            let peerType = DeviceType.fromWire((msg["device_type"] as? String) ?? "desktop")
            let caps = (msg["capabilities"] as? [String]) ?? []

            if let incomingMeshId = (msg["mesh_id"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
               !incomingMeshId.isEmpty, s.meshId.isEmpty {
                updateSettings { $0.meshId = incomingMeshId }
            }

            withLock {
                fromSocket.connected = true
                fromSocket.peerDeviceId = peerDevId
                fromSocket.peerName = host
                fromSocket.peerPlatform = peerPlat
                fromSocket.peerDeviceType = peerType
            }

            let nowMs = Self.nowMs()
            if store.getMeshDevice(peerDevId) == nil {
                let rec = MeshDeviceRecord(
                    deviceId: peerDevId,
                    displayName: host,
                    deviceType: peerType,
                    platform: peerPlat,
                    capabilities: caps,
                    lanUrls: [fromSocket.endpointKey],
                    online: true,
                    appVersion: (msg["app_version"] as? String) ?? "5.0.0",
                    lastSeenMs: nowMs,
                    updatedAtMs: nowMs,
                    revoked: false
                )
                _ = store.upsertMeshDevice(rec, notify: false)
            } else {
                store.updateMeshDeviceRuntimeStatus(
                    deviceId: peerDevId,
                    online: true,
                    lastSeenMs: nowMs,
                    capabilities: caps.isEmpty ? nil : caps
                )
            }
            recomputeAndEmitStatus()

        case "heartbeat", "heartbeat_ack":
            if !fromDeviceId.isEmpty {
                let batt: Int?
                if let n = msg["battery_pct"] as? Int { batt = n }
                else if let n = msg["battery_pct"] as? NSNumber { batt = n.intValue }
                else { batt = nil }
                let chg = msg["charging"] as? Bool
                store.updateMeshDeviceRuntimeStatus(
                    deviceId: fromDeviceId,
                    online: true,
                    batteryPct: batt,
                    charging: chg,
                    lastSeenMs: Self.nowMs()
                )
                recomputeAndEmitStatus()
            }

        case "sync_delta":
            if let payload = msg["payload"] as? [String: Any] {
                let outcome = store.mergeSyncSnapshotDetailed(payload, selfDeviceId: selfId)
                if let gc = outcome.updatedGlobalConfig {
                    applyRemoteGlobalConfig(gc)
                }
                if let updatedSelf = outcome.updatedSelfDevice {
                    applyRemoteSelfDeviceUpdate(updatedSelf)
                }
                if let tail = outcome.updatedConversationTail {
                    let secret = keychain.getSecret(.meshSecret).trimmingCharacters(in: .whitespacesAndNewlines)
                    if !secret.isEmpty,
                       let decoded = try? CryptoBootstrap.decryptConversationTail(meshSecret: secret, tail: tail) {
                        withLock { cachedConversationTurns = decoded }
                    }
                }
                if outcome.remindersChanged {
                    LocalReminderScheduler.syncAll(store.listReminders(activeOnly: true))
                }
                if !outcome.dismissedReminderUids.isEmpty {
                    LocalReminderScheduler.removeDelivered(syncUids: outcome.dismissedReminderUids)
                }
                if outcome.changedCount > 0 {
                    recomputeAndEmitStatus()
                    onSyncMerged?()
                }
            }

        case "wake_claim":
            let rmsFloat: Float
            if let f = msg["peak_rms"] as? Float { rmsFloat = f }
            else if let d = msg["peak_rms"] as? Double { rmsFloat = Float(d) }
            else if let n = msg["peak_rms"] as? NSNumber { rmsFloat = n.floatValue }
            else { rmsFloat = 0 }
            let unlocked = (msg["screen_unlocked"] as? Bool) ?? true
            let active30 = (msg["user_active_last_30s"] as? Bool) ?? false
            let tsMs: Int64
            if let v = msg["ts_ms"] as? Int64 { tsMs = v }
            else if let v = msg["ts_ms"] as? Int { tsMs = Int64(v) }
            else if let n = msg["ts_ms"] as? NSNumber { tsMs = n.int64Value }
            else { tsMs = Self.nowMs() }
            let claim = WakeClaim(
                device: (msg["device"] as? String) ?? (msg["device_type"] as? String) ?? "other",
                peakRms: rmsFloat,
                screenUnlocked: unlocked,
                userActiveLast30s: active30,
                tsMs: tsMs,
                deviceId: fromDeviceId
            )
            let cutoff = Self.nowMs() - 2_000
            withLock {
                recentWakeClaims = recentWakeClaims.filter { $0.tsMs >= cutoff }
                recentWakeClaims.append(claim)
            }

        case "intercom":
            let text = ((msg["message"] as? String) ?? (msg["text"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            guard !text.isEmpty else { return }
            let sender = ((msg["sender_name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)).flatMap { $0.isEmpty ? nil : $0 }
                ?? store.getMeshDevice(fromDeviceId)?.displayName
                ?? "Mesh Device"
            let lang = (msg["language"] as? String) ?? ""
            let speak = (msg["speak"] as? Bool) ?? true
            soundFX.play(.wake)
            postLocalBanner(title: "Intercom from \(sender)", body: text)
            DispatchQueue.main.async { [weak self] in
                self?.onIntercomReceived?(sender, text, lang, speak)
            }

        case "clipboard_push":
            let text = (msg["text"] as? String) ?? ""
            let sha = msg["sha256"] as? String
            if shouldAcceptInboundClipboardPush(text: text, sha256: sha) {
                let bounded = String(text.prefix(8000))
                await MainActor.run { UIPasteboard.general.string = bounded }
            }

        case "device_update":
            if let devDict = (msg["device"] as? [String: Any]) ?? (msg["payload"] as? [String: Any]) {
                let outcome = store.mergeSyncSnapshotDetailed(["devices": [devDict]], selfDeviceId: selfId)
                if let updatedSelf = outcome.updatedSelfDevice {
                    applyRemoteSelfDeviceUpdate(updatedSelf)
                }
                if outcome.changedCount > 0 {
                    recomputeAndEmitStatus()
                    onSyncMerged?()
                }
            }

        case "ping_device":
            soundFX.play(.locatorBeacon)
            postLocalBanner(title: "J.A.R.V.I.S. Mesh Ping", body: "Device locator ping received.")
            if let rid = msg["request_id"] as? String, !rid.isEmpty {
                sendEnvelope([
                    "type": "relay_result",
                    "request_id": rid,
                    "success": true,
                    "output": "Ringing locator beacon on \(settingsProvider().deviceName)."
                ], toDeviceId: fromDeviceId.isEmpty ? "*" : fromDeviceId)
            }

        case "cancel_relay":
            onRemoteCancel?()

        case "confirm_reply":
            let cid = ((msg["confirm_id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let approved = Self.boolFromAny(msg["approved"])
            withLock {
                if cid.isEmpty || activeRemoteConfirmId == cid {
                    activeRemoteConfirmId = nil
                }
            }
            if let detailed = onRemoteConfirmReplyWithId {
                detailed(cid, approved)
            } else {
                onRemoteConfirmReply?(approved)
            }

        case "confirm_prompt":
            let cid = (msg["confirm_id"] as? String) ?? ""
            let tool = (msg["tool"] as? String) ?? "mesh_action"
            let summary = (msg["summary"] as? String) ?? "confirm remote device action"
            let remoteName = ((msg["from_device_name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines))
                .flatMap { $0.isEmpty ? nil : $0 }
                ?? store.getMeshDevice(fromDeviceId)?.displayName
                ?? "Remote Device"
            let approved: Bool
            if let detailedPrompt = onRemoteConfirmPromptDetailed {
                approved = await detailedPrompt(tool, summary, remoteName)
            } else {
                approved = await (onRemoteConfirmPrompt?(tool, summary) ?? false)
            }
            sendEnvelope([
                "type": "confirm_reply",
                "confirm_id": cid,
                "approved": approved
            ], toDeviceId: fromDeviceId.isEmpty ? "*" : fromDeviceId)

        case "relay_progress":
            let rid = ((msg["request_id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let step = Self.intFromAny(msg["step"], fallback: 0)
            let maxSteps = Self.intFromAny(msg["max_steps"], fallback: 0)
            let tool = ((msg["tool"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let rawDetail = ((msg["detail"] as? String) ?? (msg["message"] as? String) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            let detail = rawDetail.isEmpty ? (tool.isEmpty ? "Working..." : tool) : rawDetail
            let peerName = ((msg["from_device_name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines))
                .flatMap { $0.isEmpty ? nil : $0 }
                ?? store.getMeshDevice(fromDeviceId)?.displayName
                ?? "Remote Device"
            if !rid.isEmpty {
                bumpPendingRelayActivity(requestId: rid)
            }
            DispatchQueue.main.async { [weak self] in
                self?.onRelayProgressReceived?(rid, peerName, detail, step, maxSteps)
            }

        case "relay_tool":
            let rid = (msg["request_id"] as? String) ?? ""
            let action = ((msg["action"] as? String) ?? "").lowercased()
            let payload = (msg["payload"] as? [String: Any]) ?? [:]
            let (ok, out, extra) = await executeInboundPcRelay(
                action: action,
                payload: payload,
                originDeviceId: fromDeviceId,
                requestId: rid
            )
            var reply: [String: Any] = [
                "type": "relay_result",
                "request_id": rid,
                "success": ok,
                "output": out
            ]
            if let extra { reply["data"] = extra }
            sendEnvelope(reply, toDeviceId: fromDeviceId.isEmpty ? "*" : fromDeviceId)

        case "relay_result":
            let rid = (msg["request_id"] as? String) ?? ""
            guard !rid.isEmpty else { return }
            let ok = (msg["success"] as? Bool) ?? false
            let out = (msg["output"] as? String) ?? (msg["message"] as? String) ?? (ok ? "Completed." : "Failed.")
            let extra = msg["data"] as? [String: Any]
            completePendingRelay(requestId: rid, result: (ok, out, extra))

        default:
            break
        }
    }

    // MARK: - Local Action Execution (Inbound Relays & Self-Targeted Mesh Actions)

    private func executeLocalSelfAction(action: String, payload: [String: Any]) async -> (Bool, String, [String: Any]?) {
        switch action {
        case "status", "telemetry":
            let snap = await AppleDeviceTelemetry.snapshot()
            return (true, snap.summary, nil)
        case "ping_device":
            soundFX.play(.locatorBeacon)
            return (true, "Ringing Stark locator beacon on this device.", nil)
        case "look_with_camera":
            let lens = ((payload["lens"] as? String) ?? (payload["camera"] as? String) ?? "back").lowercased()
            guard let jpeg = await CameraCaptureHelper.captureJPEG(lens: lens) else {
                return (false, "Could not capture camera frame on this device.", nil)
            }
            return (true, "Captured \(lens) camera frame (\(jpeg.count / 1024) KB).", ["jpeg_b64": jpeg.base64EncodedString()])
        default:
            return await executeInboundPcRelay(action: action, payload: payload, originDeviceId: "", requestId: "")
        }
    }

    private func executeInboundPcRelay(
        action: String,
        payload: [String: Any],
        originDeviceId: String,
        requestId: String = ""
    ) async -> (Bool, String, [String: Any]?) {
        switch action {
        case "list_tools":
            let filterRaw = (payload["filter"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
            let filter = (filterRaw?.isEmpty == false) ? filterRaw : nil
            guard let handler = onListLocalTools else {
                return (false, "Local tool listing is unavailable.", nil)
            }
            let (formatted, toolsArr) = handler(filter)
            return (true, formatted, ["tools": toolsArr])

        case "invoke_tool":
            let toolName = ((payload["tool_name"] as? String) ?? (payload["value"] as? String) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            guard !toolName.isEmpty else { return (false, "Missing 'tool_name'.", nil) }
            var argsDict: [String: Any] = [:]
            if let direct = payload["arguments"] as? [String: Any] {
                argsDict = direct
            } else if let rawJson = (payload["arguments_json"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                      !rawJson.isEmpty {
                guard let data = rawJson.data(using: .utf8),
                      let parsed = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                    return (false, "Invalid 'arguments_json' for tool '\(toolName)'.", nil)
                }
                argsDict = parsed
            }
            let liveCaller = Self.boolFromAny(payload["live_caller"])
            guard let invokeHandler = onInvokeLocalTool else {
                return (false, "Local tool invocation is unavailable.", nil)
            }
            withLock {
                activePcDirectiveDepth += 1
                if !originDeviceId.isEmpty {
                    activeRemoteConfirmOriginDeviceId = originDeviceId
                }
            }
            defer {
                withLock {
                    activePcDirectiveDepth = max(0, activePcDirectiveDepth - 1)
                    activeRemoteConfirmId = nil
                    if activePcDirectiveDepth == 0 {
                        activeRemoteConfirmOriginDeviceId = nil
                    }
                }
            }
            return await invokeHandler(toolName, argsDict, originDeviceId, liveCaller)

        case "confirm_action":
            var confirmId = ((payload["confirm_id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            var approved = Self.boolFromAny(payload["approved"])
            if confirmId.isEmpty,
               let rawVal = (payload["value"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
               !rawVal.isEmpty {
                let parts: [String] = rawVal.split(separator: ":", maxSplits: 1).map { (sub: Substring) -> String in
                    String(sub).trimmingCharacters(in: .whitespacesAndNewlines)
                }
                if parts.count == 2 {
                    confirmId = parts[0]
                    let verdict = parts[1].lowercased()
                    approved = (verdict == "approve" || verdict == "approved" || verdict == "yes" || verdict == "true" || verdict == "1")
                } else {
                    confirmId = rawVal
                }
            }
            guard !confirmId.isEmpty else {
                return (false, "Missing confirmation ID (expected '<confirm_id>:approve' or '<confirm_id>:deny').", nil)
            }
            guard let confirmHandler = onConfirmRemoteAction else {
                return (false, "Remote action confirmation handler is unavailable.", nil)
            }
            let (ok, msg) = await confirmHandler(confirmId, approved)
            return (ok, msg, nil)

        case "ring_locator", "ping_device":
            soundFX.play(.locatorBeacon)
            return (true, "Ringing Stark locator beacon on Apple device.", nil)

        case "status", "telemetry":
            let snap = await AppleDeviceTelemetry.snapshot()
            return (true, snap.summary, nil)

        case "run_directive":
            let directive = ((payload["directive"] as? String) ?? (payload["value"] as? String) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            guard !directive.isEmpty else { return (false, "Empty directive.", nil) }
            let speakOnTarget = Self.boolFromAny(payload["speak_on_target"])
            let resetSession = Self.boolFromAny(payload["reset_session"])
            let liveCaller = Self.boolFromAny(payload["live_caller"])
            withLock {
                activePcDirectiveDepth += 1
                if !originDeviceId.isEmpty {
                    activeRemoteConfirmOriginDeviceId = originDeviceId
                }
            }
            defer {
                withLock {
                    activePcDirectiveDepth = max(0, activePcDirectiveDepth - 1)
                    activeRemoteConfirmId = nil
                    if activePcDirectiveDepth == 0 {
                        activeRemoteConfirmOriginDeviceId = nil
                    }
                }
            }
            let reply: String
            if let detailed = onRemoteDirectiveDetailed {
                reply = await detailed(directive, originDeviceId, requestId, speakOnTarget, resetSession, liveCaller)
            } else {
                reply = await (onRemoteDirective?(directive) ?? "Executed on Apple device.")
            }
            return (true, reply, nil)

        case "open_url":
            var raw = ((payload["url"] as? String) ?? (payload["value"] as? String) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            guard !raw.isEmpty else { return (false, "Missing URL.", nil) }
            if !raw.contains("://") { raw = "https://\(raw)" }
            guard let url = URL(string: raw) else { return (false, "Invalid URL.", nil) }
            _ = await Self.openUrlOnMain(url)
            return (true, "Opened \(raw) on Apple device.", nil)

        case "navigate_to":
            let dest = ((payload["destination"] as? String) ?? (payload["value"] as? String) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            let mode = ((payload["travel_mode"] as? String) ?? "driving").lowercased()
            guard !dest.isEmpty else { return (false, "Missing destination.", nil) }
            let enc = dest.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? dest
            let flag = mode == "walking" ? "w" : (mode == "transit" ? "r" : "d")
            if let url = URL(string: "http://maps.apple.com/?daddr=\(enc)&dirflg=\(flag)") {
                _ = await Self.openUrlOnMain(url)
            }
            return (true, "Started Maps \(mode) navigation to \(dest).", nil)

        case "set_clipboard":
            let txt = (payload["text"] as? String) ?? (payload["value"] as? String) ?? ""
            guard !txt.isEmpty else { return (false, "Missing clipboard text.", nil) }
            await MainActor.run { UIPasteboard.general.string = txt }
            return (true, "Copied \(txt.count) characters to Apple device clipboard.", nil)

        case "get_clipboard":
            let txt = await MainActor.run { UIPasteboard.general.string ?? "" }
            if txt.isEmpty { return (false, "Apple device clipboard is empty.", nil) }
            return (true, txt, ["text": String(txt.prefix(8000))])

        case "camera_peek", "look_with_camera":
            let lens = ((payload["lens"] as? String) ?? (payload["camera"] as? String) ?? "back").lowercased()
            if !originDeviceId.isEmpty {
                let senderName = store.getMeshDevice(originDeviceId)?.displayName ?? "Mesh Peer"
                let notice = "Camera inspected via Mesh by \(senderName)"
                postLocalBanner(title: "Camera Privacy Alert", body: notice)
                DispatchQueue.main.async { [weak self] in
                    self?.onMeshEvent?(notice)
                }
            }
            guard let jpeg = await CameraCaptureHelper.captureJPEG(lens: lens) else {
                return (false, "Could not capture camera frame (ensure app is open and Camera permission is granted).", nil)
            }
            return (true, "Captured \(lens) camera frame.", ["jpeg_b64": jpeg.base64EncodedString()])

        case "intercom":
            let msgText = ((payload["message"] as? String) ?? (payload["value"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            guard !msgText.isEmpty else { return (false, "Empty intercom message.", nil) }
            let senderName = ((payload["sender_name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)).flatMap { $0.isEmpty ? nil : $0 }
                ?? store.getMeshDevice(originDeviceId)?.displayName
                ?? "Mesh Device"
            let lang = (payload["language"] as? String) ?? ""
            let speak = (payload["speak"] as? Bool) ?? true
            soundFX.play(.wake)
            postLocalBanner(title: "Intercom from \(senderName)", body: msgText)
            DispatchQueue.main.async { [weak self] in
                self?.onIntercomReceived?(senderName, msgText, lang, speak)
            }
            return (true, "Delivered intercom announcement on Apple device.", nil)

        case "media_pause":
            DispatchQueue.main.async { [weak self] in
                self?.onMediaPauseRequested?()
            }
            return (true, "Paused active audio on Apple device.", nil)

        case "media_handoff":
            var raw = ((payload["url"] as? String) ?? (payload["value"] as? String) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            guard !raw.isEmpty else { return (false, "Missing media handoff URL.", nil) }
            if !raw.contains("://") { raw = "https://\(raw)" }
            guard let url = URL(string: raw) else { return (false, "Invalid media handoff URL.", nil) }
            _ = await Self.openUrlOnMain(url)
            return (true, "Opened handed-off media \(raw) on Apple device.", nil)

        case "receive_file":
            let fname = CryptoBootstrap.sanitizeFilename((payload["filename"] as? String) ?? "jarvis_beam.bin")
            let mime = ((payload["mime_type"] as? String) ?? "application/octet-stream").lowercased()
            guard let b64 = payload["data_b64"] as? String,
                  let bytes = Data(base64Encoded: b64),
                  bytes.count <= 25 * 1024 * 1024 else {
                return (false, "Invalid or oversized file (>25 MB).", nil)
            }
            return await saveBeamedFile(filename: fname, mimeType: mime, bytes: bytes)

        case "set_gaming_relay":
            return (true, "Note: iPadOS/iOS does not allow forwarding third-party app notifications; Windows Gaming Mode remains active on PC.", nil)

        default:
            return (false, "Unsupported iOS relay action '\(action)'.", nil)
        }
    }

    @MainActor
    private static func openUrlOnMain(_ url: URL) async -> Bool {
        await UIApplication.shared.open(url)
    }

    private func saveBeamedFile(filename: String, mimeType: String, bytes: Data) async -> (Bool, String, [String: Any]?) {
        if mimeType.hasPrefix("image/"), let img = UIImage(data: bytes) {
            let saved = await saveImageToPhotos(img)
            if saved {
                postLocalBanner(title: "Screenshot Received from Mesh", body: "\(filename) saved to Photos.")
                return (true, "Saved '\(filename)' to Photos.", nil)
            }
        }
        guard let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first else {
            return (false, "Documents folder unavailable.", nil)
        }
        let dest = docs.appendingPathComponent(filename)
        do {
            try bytes.write(to: dest, options: .atomic)
            postLocalBanner(title: "File Received from Mesh", body: "\(filename) saved to Files -> J.A.R.V.I.S.")
            return (true, "Saved '\(filename)' (\(bytes.count / 1024) KB) to Files -> On My Device -> J.A.R.V.I.S.", nil)
        } catch {
            return (false, "Failed to save beamed file: \(error.localizedDescription)", nil)
        }
    }

    private func saveImageToPhotos(_ image: UIImage) async -> Bool {
        let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        guard status == .authorized || status == .limited else { return false }
        return await withCheckedContinuation { cont in
            PHPhotoLibrary.shared().performChanges({
                PHAssetChangeRequest.creationRequestForAsset(from: image)
            }) { ok, _ in
                cont.resume(returning: ok)
            }
        }
    }

    private func postLocalBanner(title: String, body: String) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default
        let req = UNNotificationRequest(identifier: "beam_\(UUID().uuidString)", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req)
    }

    // MARK: - Dual mDNS Auto-Discovery (`_jarvis-mesh._tcp` + `_jarvis-link._tcp`)

    private func startMdnsDiscovery() {
        let oldBrowsers: [NWBrowser] = withLock {
            let b = browsers
            browsers.removeAll()
            return b
        }
        for br in oldBrowsers { br.cancel() }

        let serviceTypes = ["_jarvis-mesh._tcp", "_jarvis-link._tcp"]
        var created: [NWBrowser] = []
        for svcType in serviceTypes {
            let desc = NWBrowser.Descriptor.bonjour(type: svcType, domain: nil)
            let params = NWParameters()
            params.includePeerToPeer = true
            let br = NWBrowser(for: desc, using: params)
            br.browseResultsChangedHandler = { [weak self] results, _ in
                guard let self else { return }
                for res in results {
                    if case .service(let name, let type, let domain, _) = res.endpoint {
                        self.resolveBonjourService(name: name, type: type, domain: domain)
                    }
                }
            }
            br.start(queue: .global(qos: .utility))
            created.append(br)
        }
        withLock { browsers = created }
    }

    private func resolveBonjourService(name: String, type: String, domain: String) {
        let conn = NWConnection(to: .service(name: name, type: type, domain: domain, interface: nil), using: .tcp)
        conn.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            if case .ready = state,
               let path = conn.currentPath,
               let remote = path.remoteEndpoint,
               case .hostPort(let host, let port) = remote {
                let hostStr = "\(host)".split(separator: "%").first.map(String.init) ?? ""
                if !hostStr.isEmpty && !LocalNetworkAddresses.isLoopbackOrLinkLocal(hostStr) {
                    let url = "http://\(hostStr):\(port.rawValue)"
                    let shouldConnect: Bool = self.withLock {
                        self.discoveredEndpoints.insert(url)
                        return self.peerSockets[url] == nil
                    }
                    let tok = self.keychain.getSecret(.pcBridgeToken)
                    if shouldConnect && !tok.isEmpty {
                        self.connectWebSocket(baseUrl: url, token: tok)
                    }
                }
                conn.cancel()
            } else if case .failed = state {
                conn.cancel()
            }
        }
        conn.start(queue: .global(qos: .utility))
    }

    // MARK: - Status Aggregation & Helpers

    func recomputeAndEmitStatus() {
        let s = settingsProvider()
        let selfId = s.deviceId
        let allDevs = store.listMeshDevices(includeRevoked: false)
        let snap: PcLinkStatus = withLock {
            let connectedPeers = peerSockets.values.filter { $0.connected }
            var onlineIds = Set(connectedPeers.compactMap { $0.peerDeviceId.isEmpty ? nil : $0.peerDeviceId })
            if !selfId.isEmpty { onlineIds.insert(selfId) }
            let peerCount = max(connectedPeers.count, onlineIds.subtracting([selfId]).count)
            let primaryPeer = connectedPeers.first(where: { $0.peerPlatform == "windows" }) ?? connectedPeers.first
            currentStatus.connected = !connectedPeers.isEmpty
            currentStatus.pcName = primaryPeer?.peerName ?? ""
            currentStatus.pcEndpoint = primaryPeer?.endpointKey ?? ""
            currentStatus.meshId = s.meshId
            currentStatus.onlinePeerCount = peerCount
            currentStatus.onlineDeviceIds = onlineIds
            let knownCount = allDevs.count
            currentStatus.totalMeshDevices = max(knownCount, peerCount + (selfId.isEmpty ? 0 : 1))
            return currentStatus
        }
        emitStatus(snap)
    }

    private func updateStatus(_ mutate: (inout PcLinkStatus) -> Void) {
        let snap: PcLinkStatus = withLock {
            mutate(&currentStatus)
            return currentStatus
        }
        emitStatus(snap)
    }

    private func emitStatus(_ status: PcLinkStatus) {
        DispatchQueue.main.async { [weak self] in
            self?.onStatusChange?(status)
        }
    }

    private func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }

    private static func boolFromAny(_ raw: Any?, defaultValue: Bool = false) -> Bool {
        if let b = raw as? Bool { return b }
        if let n = raw as? NSNumber { return n.intValue != 0 }
        if let s = raw as? String {
            let lower = s.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if ["1", "true", "yes", "approve", "approved"].contains(lower) { return true }
            if ["0", "false", "no", "deny", "denied"].contains(lower) { return false }
        }
        return defaultValue
    }

    private static func intFromAny(_ raw: Any?, fallback: Int = 0) -> Int {
        if let i = raw as? Int { return i }
        if let n = raw as? NSNumber { return n.intValue }
        if let s = raw as? String, let v = Int(s.trimmingCharacters(in: .whitespacesAndNewlines)) { return v }
        return fallback
    }

    private static func normalizeBaseUrl(_ raw: String) -> String {
        raw.trimmingCharacters(in: CharacterSet(charactersIn: "/ \n\r\t"))
    }

    private static func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000.0)
    }
}
