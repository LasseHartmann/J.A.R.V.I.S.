import Foundation
import Network
import Photos
import UIKit
import UserNotifications

/// Native iOS/iPadOS <-> J.A.R.V.I.S. for Windows persistent WebSocket & mDNS client:
/// - NWBrowser mDNS (_jarvis-link._tcp.) discovery + saved/Tailscale fallback
/// - 1-Scan QR pairing with AES-256-GCM encrypted bootstrap transfer
/// - Real-time CRDT sync (memories, protocols, reminders)
/// - Bidirectional remote confirmation passthrough & synced cross-device cancel
/// - Inbound PC relays: Find My Device alarm, remote directives, URL/Maps handoff,
///   clipboard beam, screenshot->Photos & file->Files beam, and remote camera peek!
final class PcLinkClient: @unchecked Sendable {
    private let keychain: KeychainStore
    private let store: JarvisStore
    private let soundFX: StarkSoundEffects
    private let settingsProvider: () -> JarvisSettings
    private let updateSettings: ((inout JarvisSettings) -> Void) -> Void

    private let lock = NSLock()
    private var wsTask: URLSessionWebSocketTask?
    private var discoveredBaseUrl: String?
    private var browser: NWBrowser?
    private var reconnectTask: Task<Void, Never>?
    private var heartbeatTask: Task<Void, Never>?
    private var activePcDirectiveDepth: Int = 0
    private var activeRemoteConfirmId: String?

    var onStatusChange: ((PcLinkStatus) -> Void)?
    var onRemoteDirective: ((String) async -> String)?
    var onRemoteCancel: (() -> Void)?
    var onRemoteConfirmPrompt: ((String, String) async -> Bool)?
    var onRemoteConfirmReply: ((Bool) -> Void)?
    var onSyncMerged: (() -> Void)?

    private var currentStatus = PcLinkStatus()

    init(
        keychain: KeychainStore,
        store: JarvisStore,
        soundFX: StarkSoundEffects,
        settingsProvider: @escaping () -> JarvisSettings,
        updateSettings: @escaping ((inout JarvisSettings) -> Void) -> Void
    ) {
        self.keychain = keychain
        self.store = store
        self.soundFX = soundFX
        self.settingsProvider = settingsProvider
        self.updateSettings = updateSettings
    }

    var isConnected: Bool {
        lock.lock()
        defer { lock.unlock() }
        return wsTask != nil && currentStatus.connected
    }

    func activeBaseUrl() -> String {
        lock.lock()
        let disc = discoveredBaseUrl
        lock.unlock()
        if let d = disc, !d.isEmpty { return d }
        return settingsProvider().pcBridgeUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
    }

    func start() {
        startMdnsDiscovery()
        reconnectTask?.cancel()
        reconnectTask = Task { [weak self] in
            var backoffNs: UInt64 = 2_500_000_000
            while !Task.isCancelled {
                guard let self else { return }
                let tok = self.keychain.getSecret(.pcBridgeToken)
                let base = self.activeBaseUrl()
                if !tok.isEmpty && !base.isEmpty && !self.isConnected {
                    self.connectWebSocket(baseUrl: base, token: tok)
                    backoffNs = min(20_000_000_000, backoffNs * 2)
                } else if self.isConnected {
                    backoffNs = 4_000_000_000
                }
                try? await Task.sleep(nanoseconds: backoffNs)
            }
        }
    }

    func stop() {
        reconnectTask?.cancel()
        heartbeatTask?.cancel()
        browser?.cancel()
        lock.lock()
        let ws = wsTask
        wsTask = nil
        currentStatus.connected = false
        let snap = currentStatus
        lock.unlock()
        ws?.cancel(with: .normalClosure, reason: nil)
        emitStatus(snap)
    }

    func unlinkPc() {
        updateSettings { $0.pcBridgeUrl = "" }
        keychain.setSecret(.pcBridgeToken, value: "")
        lock.lock()
        discoveredBaseUrl = nil
        let ws = wsTask
        wsTask = nil
        currentStatus = PcLinkStatus()
        let snap = currentStatus
        lock.unlock()
        heartbeatTask?.cancel()
        ws?.cancel(with: .normalClosure, reason: nil)
        emitStatus(snap)
    }

    func reconnectNow() {
        lock.lock()
        let old = wsTask
        wsTask = nil
        lock.unlock()
        old?.cancel(with: .normalClosure, reason: nil)
        let tok = keychain.getSecret(.pcBridgeToken)
        let base = activeBaseUrl()
        if !tok.isEmpty && !base.isEmpty {
            connectWebSocket(baseUrl: base, token: tok)
        }
    }

    // MARK: - 1-Scan QR Pairing & Encrypted Bootstrap

    func pairFromQrUri(_ rawUri: String, syncKeysAndMemories: Bool) async -> Result<String, Error> {
        guard let parsed = CryptoBootstrap.parsePairingUri(rawUri) else {
            return .failure(NSError(domain: "JarvisLink", code: 1, userInfo: [NSLocalizedDescriptionKey: "Invalid J.A.R.V.I.S. QR code."]))
        }
        updateStatus {
            $0.isPairing = true
            $0.pairingStatus = "Connecting to \(parsed.host)..."
        }
        updateSettings { $0.pcBridgeUrl = parsed.baseUrl }
        keychain.setSecret(.pcBridgeToken, value: parsed.token)
        lock.lock()
        discoveredBaseUrl = parsed.baseUrl
        lock.unlock()

        var summary = "Linked to \(parsed.mdnsHost.isEmpty ? parsed.host : parsed.mdnsHost)"
        if syncKeysAndMemories && !parsed.ephemeralKeyB64.isEmpty {
            updateStatus { $0.pairingStatus = "Syncing encrypted keys & memories..." }
            let s = settingsProvider()
            let devSnap = await AppleDeviceTelemetry.snapshot()
            var bundle: [String: Any] = [
                "device_name": devSnap.deviceName,
                "gemini_model": s.geminiModel,
                "voice_profile": s.voiceProfile.rawValue,
                "hud_color_theme": s.hudTheme.rawValue,
                "persona_style": s.personaStyle.rawValue,
                "language_mode": s.languageMode.rawValue,
                "user_title": s.userTitle,
                "wake_word_model": s.wakePhrase.rawValue,
                "sync_snapshot": store.exportSyncSnapshot()
            ]
            let gem = keychain.getSecret(.geminiApiKey)
            if !gem.isEmpty { bundle["gemini_api_key"] = gem }
            let haTok = keychain.getSecret(.homeAssistantToken)
            if !s.homeAssistantUrl.isEmpty { bundle["home_assistant_url"] = s.homeAssistantUrl }
            if !haTok.isEmpty { bundle["home_assistant_token"] = haTok }
            let alexaTok = keychain.getSecret(.alexaVoiceMonkeyToken)
            if !alexaTok.isEmpty { bundle["alexa_voice_monkey_token"] = alexaTok }
            if !s.alexaDefaultDevice.isEmpty { bundle["alexa_default_device"] = s.alexaDefaultDevice }
            if !s.alexaWebhookUrl.isEmpty { bundle["alexa_webhook_url"] = s.alexaWebhookUrl }

            do {
                let enc = try CryptoBootstrap.encryptBundle(ephemeralKeyUrlSafeB64: parsed.ephemeralKeyB64, payload: bundle)
                guard let url = URL(string: "\(parsed.baseUrl)/pair/bootstrap") else {
                    throw NSError(domain: "JarvisLink", code: 2, userInfo: [NSLocalizedDescriptionKey: "Invalid bootstrap URL."])
                }
                var req = URLRequest(url: url)
                req.httpMethod = "POST"
                req.timeoutInterval = 12
                req.setValue("Bearer \(parsed.token)", forHTTPHeaderField: "Authorization")
                req.setValue("application/json", forHTTPHeaderField: "Content-Type")
                req.httpBody = try JSONSerialization.data(withJSONObject: ["iv": enc.iv, "ciphertext": enc.ciphertext])
                let (data, resp) = try await URLSession.shared.data(for: req)
                if let http = resp as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
                    let msg = String(data: data, encoding: .utf8) ?? "HTTP \(http.statusCode)"
                    throw NSError(domain: "JarvisLink", code: http.statusCode, userInfo: [NSLocalizedDescriptionKey: msg])
                }
                // Bidirectional encrypted bootstrap: if Windows returned its own AES-256-GCM encrypted
                // pc_bootstrap bundle (using the same single-use QR ephemeral key), import any missing
                // credentials and merge CRDT memories/protocols/reminders automatically!
                var importedFromPc = 0
                if let respObj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                   let pcBoot = respObj["pc_bootstrap"] as? [String: Any],
                   let pIv = pcBoot["iv"] as? String,
                   let pCt = pcBoot["ciphertext"] as? String,
                   let pcBundle = try? CryptoBootstrap.decryptBundle(
                       ephemeralKeyUrlSafeB64: parsed.ephemeralKeyB64,
                       ivB64: pIv,
                       ciphertextB64: pCt
                   ) {
                    if keychain.getSecret(.geminiApiKey).isEmpty,
                       let k = pcBundle["gemini_api_key"] as? String, !k.isEmpty {
                        keychain.setSecret(.geminiApiKey, value: k)
                        importedFromPc += 1
                    }
                    if keychain.getSecret(.homeAssistantToken).isEmpty,
                       let t = pcBundle["home_assistant_token"] as? String, !t.isEmpty {
                        keychain.setSecret(.homeAssistantToken, value: t)
                        importedFromPc += 1
                    }
                    if keychain.getSecret(.alexaVoiceMonkeyToken).isEmpty,
                       let t = pcBundle["alexa_voice_monkey_token"] as? String, !t.isEmpty {
                        keychain.setSecret(.alexaVoiceMonkeyToken, value: t)
                        importedFromPc += 1
                    }
                    updateSettings { cfg in
                        if let m = pcBundle["gemini_model"] as? String, !m.isEmpty { cfg.geminiModel = m }
                        if let v = pcBundle["voice_profile"] as? String, let vp = VoiceProfile(rawValue: v) { cfg.voiceProfile = vp }
                        if let h = pcBundle["hud_color_theme"] as? String, let ht = HudTheme(rawValue: h) { cfg.hudTheme = ht }
                        if let p = pcBundle["persona_style"] as? String, let ps = PersonaStyle(rawValue: p) { cfg.personaStyle = ps }
                        if let l = pcBundle["language_mode"] as? String, let lm = LanguageMode(rawValue: l) { cfg.languageMode = lm }
                        if let u = pcBundle["user_title"] as? String, !u.isEmpty { cfg.userTitle = u }
                        if cfg.homeAssistantUrl.isEmpty, let ha = pcBundle["home_assistant_url"] as? String, !ha.isEmpty {
                            cfg.homeAssistantUrl = ha
                        }
                        if cfg.alexaDefaultDevice.isEmpty, let ad = pcBundle["alexa_default_device"] as? String, !ad.isEmpty {
                            cfg.alexaDefaultDevice = ad
                        }
                        if cfg.alexaWebhookUrl.isEmpty, let aw = pcBundle["alexa_webhook_url"] as? String, !aw.isEmpty {
                            cfg.alexaWebhookUrl = aw
                        }
                    }
                    if let snap = pcBundle["sync_snapshot"] as? [String: Any] {
                        _ = store.mergeSyncSnapshot(snap)
                    }
                }
                let hostLabel = parsed.mdnsHost.isEmpty ? parsed.host : parsed.mdnsHost
                summary = importedFromPc > 0
                    ? "Paired & imported keys from \(hostLabel)"
                    : "Paired & synced with \(hostLabel)"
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
        return .success(summary)
    }

    // MARK: - Outbound Link Signals

    func pushSyncSnapshotAsync() {
        let payload: [String: Any] = [
            "type": "sync_delta",
            "payload": store.exportSyncSnapshot()
        ]
        sendJson(payload)
    }

    func sendCancelRelay() {
        sendJson([
            "type": "cancel_relay",
            "ts_ms": Int64(Date().timeIntervalSince1970 * 1000.0)
        ])
    }

    func tryForwardConfirmationToPc(confirmId: String, toolName: String, summary: String) -> Bool {
        lock.lock()
        let active = activePcDirectiveDepth > 0 && wsTask != nil && currentStatus.connected
        if active { activeRemoteConfirmId = confirmId }
        lock.unlock()
        guard active else { return false }
        sendJson([
            "type": "confirm_prompt",
            "confirm_id": confirmId,
            "tool": toolName,
            "summary": summary
        ])
        return true
    }

    // MARK: - Persistent WebSocket

    private func connectWebSocket(baseUrl: String, token: String) {
        var wsBase = baseUrl
        if wsBase.lowercased().hasPrefix("https://") {
            wsBase = "wss://" + wsBase.dropFirst(8)
        } else if wsBase.lowercased().hasPrefix("http://") {
            wsBase = "ws://" + wsBase.dropFirst(7)
        }
        let encTok = token.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? token
        guard let url = URL(string: "\(wsBase)/ws/phone?token=\(encTok)") else { return }

        var req = URLRequest(url: url)
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let task = URLSession.shared.webSocketTask(with: req)

        lock.lock()
        wsTask?.cancel(with: .normalClosure, reason: nil)
        wsTask = task
        lock.unlock()

        task.resume()
        receiveLoop(for: task, baseUrl: baseUrl)

        Task { [weak self] in
            await self?.sendHeartbeat()
            self?.pushSyncSnapshotAsync()
        }
        startHeartbeatLoop(for: task)
    }

    private func startHeartbeatLoop(for task: URLSessionWebSocketTask) {
        heartbeatTask?.cancel()
        heartbeatTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 25_000_000_000)
                guard let self else { return }
                self.lock.lock()
                let same = self.wsTask === task
                self.lock.unlock()
                if !same { return }
                await self.sendHeartbeat()
            }
        }
    }

    private func sendHeartbeat() async {
        let dev = await AppleDeviceTelemetry.snapshot()
        let activeRems = store.listReminders(activeOnly: true).count
        let version = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "4.1.0"
        sendJson([
            "type": "heartbeat",
            "device_name": dev.deviceName,
            "platform": "ios",
            "battery_pct": dev.batteryPct,
            "charging": dev.charging,
            "network": "Wi-Fi",
            "upcoming_reminders": activeRems,
            "app_version": version
        ])
    }

    private func receiveLoop(for task: URLSessionWebSocketTask, baseUrl: String) {
        task.receive { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(let message):
                self.updateStatus {
                    $0.connected = true
                    $0.pcEndpoint = baseUrl
                }
                if case .string(let text) = message {
                    Task { await self.handleServerMessage(text) }
                }
                self.receiveLoop(for: task, baseUrl: baseUrl)

            case .failure:
                self.lock.lock()
                let isCurrent = self.wsTask === task
                if isCurrent {
                    self.wsTask = nil
                    self.currentStatus.connected = false
                }
                let snap = self.currentStatus
                self.lock.unlock()
                if isCurrent {
                    self.heartbeatTask?.cancel()
                    self.emitStatus(snap)
                }
            }
        }
    }

    private func sendJson(_ dict: [String: Any]) {
        guard let data = try? JSONSerialization.data(withJSONObject: dict),
              let str = String(data: data, encoding: .utf8) else { return }
        lock.lock()
        let ws = wsTask
        lock.unlock()
        ws?.send(.string(str)) { _ in }
    }

    private func handleServerMessage(_ raw: String) async {
        guard let data = raw.data(using: .utf8),
              let msg = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let mtype = msg["type"] as? String else { return }

        switch mtype {
        case "hello":
            let host = (msg["hostname"] as? String) ?? "Windows PC"
            updateStatus {
                $0.connected = true
                $0.pcName = host
            }

        case "sync_delta":
            if let payload = msg["payload"] as? [String: Any] {
                let changed = store.mergeSyncSnapshot(payload)
                if changed > 0 {
                    LocalReminderScheduler.syncAll(store.listReminders(activeOnly: true))
                    onSyncMerged?()
                }
            }

        case "cancel_relay":
            onRemoteCancel?()

        case "confirm_reply":
            let approved = (msg["approved"] as? Bool) ?? false
            lock.lock()
            activeRemoteConfirmId = nil
            lock.unlock()
            onRemoteConfirmReply?(approved)

        case "confirm_prompt":
            let cid = (msg["confirm_id"] as? String) ?? ""
            let tool = (msg["tool"] as? String) ?? "pc_action"
            let summary = (msg["summary"] as? String) ?? "confirm Windows PC action"
            let approved = await (onRemoteConfirmPrompt?(tool, summary) ?? false)
            sendJson(["type": "confirm_reply", "confirm_id": cid, "approved": approved])

        case "relay_tool":
            let rid = (msg["request_id"] as? String) ?? ""
            let action = ((msg["action"] as? String) ?? "").lowercased()
            let payload = (msg["payload"] as? [String: Any]) ?? [:]
            let (ok, out, extra) = await executeInboundPcRelay(action: action, payload: payload)
            var reply: [String: Any] = [
                "type": "relay_result",
                "request_id": rid,
                "success": ok,
                "output": out
            ]
            if let extra { reply["data"] = extra }
            sendJson(reply)

        default:
            break
        }
    }

    private func executeInboundPcRelay(action: String, payload: [String: Any]) async -> (Bool, String, [String: Any]?) {
        switch action {
        case "ring_locator":
            soundFX.play(.locatorBeacon)
            return (true, "Ringing Stark locator beacon on Apple device.", nil)

        case "run_directive":
            let directive = ((payload["directive"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            guard !directive.isEmpty else { return (false, "Empty directive.", nil) }
            lock.lock()
            activePcDirectiveDepth += 1
            lock.unlock()
            defer {
                lock.lock()
                activePcDirectiveDepth = max(0, activePcDirectiveDepth - 1)
                activeRemoteConfirmId = nil
                lock.unlock()
            }
            let reply = await (onRemoteDirective?(directive) ?? "Executed on Apple device.")
            return (true, reply, nil)

        case "open_url":
            var raw = ((payload["url"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            guard !raw.isEmpty else { return (false, "Missing URL.", nil) }
            if !raw.contains("://") { raw = "https://\(raw)" }
            guard let url = URL(string: raw) else { return (false, "Invalid URL.", nil) }
            await MainActor.run { UIApplication.shared.open(url) }
            return (true, "Opened \(raw) on Apple device.", nil)

        case "navigate_to":
            let dest = ((payload["destination"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let mode = ((payload["travel_mode"] as? String) ?? "driving").lowercased()
            guard !dest.isEmpty else { return (false, "Missing destination.", nil) }
            let enc = dest.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? dest
            let flag = mode == "walking" ? "w" : (mode == "transit" ? "r" : "d")
            if let url = URL(string: "http://maps.apple.com/?daddr=\(enc)&dirflg=\(flag)") {
                await MainActor.run { UIApplication.shared.open(url) }
            }
            return (true, "Started Maps \(mode) navigation to \(dest).", nil)

        case "set_clipboard":
            let txt = (payload["text"] as? String) ?? ""
            guard !txt.isEmpty else { return (false, "Missing clipboard text.", nil) }
            await MainActor.run { UIPasteboard.general.string = txt }
            return (true, "Copied \(txt.count) characters to Apple device clipboard.", nil)

        case "get_clipboard":
            let txt = await MainActor.run { UIPasteboard.general.string ?? "" }
            if txt.isEmpty { return (false, "Apple device clipboard is empty.", nil) }
            return (true, txt, ["text": String(txt.prefix(8000))])

        case "camera_peek":
            let lens = ((payload["lens"] as? String) ?? "back").lowercased()
            guard let jpeg = await CameraCaptureHelper.captureJPEG(lens: lens) else {
                return (false, "Could not capture camera frame (ensure app is open and Camera permission is granted).", nil)
            }
            return (true, "Captured \(lens) camera frame.", ["jpeg_b64": jpeg.base64EncodedString()])

        case "receive_file":
            let fname = CryptoBootstrap.sanitizeFilename((payload["filename"] as? String) ?? "jarvis_beam.bin")
            let mime = ((payload["mime_type"] as? String) ?? "application/octet-stream").lowercased()
            guard let b64 = payload["data_b64"] as? String,
                  let bytes = Data(base64Encoded: b64),
                  bytes.count <= 15 * 1024 * 1024 else {
                return (false, "Invalid or oversized file (>15 MB).", nil)
            }
            return await saveBeamedFile(filename: fname, mimeType: mime, bytes: bytes)

        case "set_gaming_relay":
            return (true, "Note: iPadOS/iOS does not allow forwarding third-party app notifications; Windows Gaming Mode remains active on PC.", nil)

        default:
            return (false, "Unsupported iOS relay action '\(action)'.", nil)
        }
    }

    private func saveBeamedFile(filename: String, mimeType: String, bytes: Data) async -> (Bool, String, [String: Any]?) {
        if mimeType.hasPrefix("image/"), let img = UIImage(data: bytes) {
            let saved = await saveImageToPhotos(img)
            if saved {
                postLocalBanner(title: "Screenshot Received from PC", body: "\(filename) saved to Photos.")
                return (true, "Saved '\(filename)' to Photos.", nil)
            }
        }
        guard let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first else {
            return (false, "Documents folder unavailable.", nil)
        }
        let dest = docs.appendingPathComponent(filename)
        do {
            try bytes.write(to: dest, options: .atomic)
            postLocalBanner(title: "File Received from PC", body: "\(filename) saved to Files -> J.A.R.V.I.S.")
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

    // MARK: - mDNS Auto-Discovery (_jarvis-link._tcp.)

    private func startMdnsDiscovery() {
        browser?.cancel()
        let desc = NWBrowser.Descriptor.bonjour(type: "_jarvis-link._tcp", domain: nil)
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
        browser = br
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
                if !hostStr.isEmpty {
                    let url = "http://\(hostStr):\(port.rawValue)"
                    self.lock.lock()
                    self.discoveredBaseUrl = url
                    self.lock.unlock()
                    if !self.isConnected && !self.keychain.getSecret(.pcBridgeToken).isEmpty {
                        self.reconnectNow()
                    }
                }
                conn.cancel()
            } else if case .failed = state {
                conn.cancel()
            }
        }
        conn.start(queue: .global(qos: .utility))
    }

    private func updateStatus(_ mutate: (inout PcLinkStatus) -> Void) {
        lock.lock()
        mutate(&currentStatus)
        let snap = currentStatus
        lock.unlock()
        emitStatus(snap)
    }

    private func emitStatus(_ status: PcLinkStatus) {
        DispatchQueue.main.async { [weak self] in
            self?.onStatusChange?(status)
        }
    }
}
