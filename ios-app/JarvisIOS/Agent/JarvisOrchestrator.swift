import Foundation
import Speech
import UIKit
import UserNotifications

/// Main @MainActor coordinator driving voice turns, tool loops, streaming Gemini TTS,
/// Hard Safety Rails (local + cross-device PC confirmation), instant voice cancel, and PC link.
@MainActor
final class JarvisOrchestrator: ObservableObject {
    static let shared = JarvisOrchestrator()

    @Published var state: JarvisState = .idle
    @Published var rmsLevel: Float = 0
    @Published var caption: String = ""
    @Published var messages: [ChatMessage] = []
    @Published var pendingConfirmation: PendingConfirmation? = nil
    @Published var pendingSharedImage: Data? = nil
    @Published var settings: JarvisSettings
    @Published var pcLinkStatus: PcLinkStatus = PcLinkStatus()
    @Published var toastMessage: String = ""

    let keychain: KeychainStore
    let store: JarvisStore
    let soundFX: StarkSoundEffects
    let tts: GeminiTTSClient
    let voiceCapture: VoiceCaptureEngine
    private(set) var registry: ToolRegistry!
    private(set) var pcLink: PcLinkClient!

    private var history: [LlmTurnMessage] = []
    private var lastTurnDate: Date = .distantPast
    private var activeTask: Task<Void, Never>?
    private var cancelRequested = false
    private var confirmContinuation: CheckedContinuation<Bool, Never>?
    private var isFromPcRelay = false

    init(keychain: KeychainStore = KeychainStore(), store: JarvisStore = JarvisStore()) {
        self.keychain = keychain
        self.store = store
        let loaded = keychain.loadSettings()
        self.settings = loaded
        self.soundFX = StarkSoundEffects { [keychain] in keychain.loadSettings().soundEffectsEnabled }
        self.tts = GeminiTTSClient()
        self.voiceCapture = VoiceCaptureEngine()

        let allTools: [any JarvisTool] = [
            GetDeviceDiagnosticsTool(),
            GetCalendarEventsTool(),
            CreateCalendarEventTool(),
            ListAppleRemindersTool(),
            CreateAppleReminderTool(),
            FindContactTool(),
            OpenUrlTool(),
            NavigateToTool(),
            PlayMusicTool(),
            ComposeMessageTool(),
            ClipboardReadTool(),
            ClipboardWriteTool(),
            LookWithCameraTool(),
            AnalyzeSharedImageTool(),
            RunAppleShortcutTool(),
            LiveWebAnswerTool(),
            FetchWebpageTool(),
            GetCurrentLocationTool(),
            GetWeatherTool(),
            GetPublicTransitTool(),
            ListSmartHomeEntitiesTool(),
            SmartHomeControlTool(),
            AlexaTriggerRoutineTool(),
            AlexaAnnounceTool(),
            RememberFactTool(),
            RecallMemoriesTool(),
            ForgetMemoryTool(),
            CreateProtocolTool(),
            DeleteProtocolTool(),
            ScheduleReminderTool(),
            ListRemindersTool(),
            CancelReminderTool(),
            PcBridgeActionTool()
        ]
        self.registry = ToolRegistry(list: allTools, keychain: keychain) { [keychain] in
            keychain.loadSettings()
        }

        let link = PcLinkClient(
            keychain: keychain,
            store: store,
            soundFX: soundFX
        )
        self.pcLink = link

        link.onSettingsUpdated = { [weak self] updated in
            Task { @MainActor [weak self] in
                self?.settings = updated
                self?.refreshForegroundWakeMonitor()
            }
        }
        self.store.onMutation = {
            link.pushSyncSnapshotAsync()
        }
        link.onStatusChange = { [weak self] st in
            Task { @MainActor [weak self] in
                self?.pcLinkStatus = st
            }
        }
        link.onRemoteDirective = { [weak self] directive in
            guard let self else { return "Unavailable." }
            return await self.runTextDirective(directive, speak: false, fromPcRelay: true)
        }
        link.onRemoteCancel = { [weak self] in
            Task { @MainActor [weak self] in
                self?.instantVoiceCancel(propagateToPc: false)
            }
        }
        link.onRemoteConfirmPrompt = { [weak self] tool, summary in
            guard let self else { return false }
            return await self.promptRemotePcConfirmation(toolName: tool, summary: summary)
        }
        link.onRemoteConfirmReply = { [weak self] approved in
            Task { @MainActor [weak self] in
                self?.resolveConfirmation(approved)
            }
        }

        LocalReminderScheduler.syncAll(store.listReminders(activeOnly: true))
        if ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] == nil {
            link.start()
        }
    }

    // MARK: - Settings & Lifecycle

    func updateSettings(_ mutate: (inout JarvisSettings) -> Void) {
        var next = settings
        mutate(&next)
        settings = next
        keychain.saveSettings(next)
        refreshForegroundWakeMonitor()
    }

    func requestBasePermissions() {
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
        SFSpeechRecognizer.requestAuthorization { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.refreshForegroundWakeMonitor()
            }
        }
    }

    func showToast(_ msg: String) {
        toastMessage = msg
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 2_800_000_000)
            if toastMessage == msg { toastMessage = "" }
        }
    }

    func refreshForegroundWakeMonitor() {
        guard state == .idle, settings.foregroundWakeEnabled else {
            if state == .idle { voiceCapture.stopMonitor() }
            return
        }
        voiceCapture.startMonitor(mode: .wakePhrase(settings.wakePhrase), languageMode: settings.languageMode) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.triggerVoiceSession()
            }
        }
    }

    func handleIncomingFileURL(_ url: URL) {
        let accessed = url.startAccessingSecurityScopedResource()
        defer { if accessed { url.stopAccessingSecurityScopedResource() } }
        if let data = try? Data(contentsOf: url),
           let img = UIImage(data: data),
           let resized = CameraCaptureHelper.resizeIfNeeded(img, maxDim: 1440),
           let jpeg = resized.jpegData(compressionQuality: 0.82) {
            pendingSharedImage = jpeg
            showToast("Image loaded — ask J.A.R.V.I.S. anything about it.")
        }
    }

    func handleDeepLink(_ url: URL) {
        guard url.scheme?.lowercased() == "jarvis" else { return }
        let host = (url.host ?? "").lowercased()
        let comps = URLComponents(url: url, resolvingAgainstBaseURL: false)
        let q = comps?.queryItems?.first(where: { $0.name == "q" || $0.name == "text" })?.value ?? ""
        if host == "wake" {
            triggerVoiceSession()
        } else if host == "ask" && !q.isEmpty {
            Task { _ = await runTextDirective(q, speak: settings.ttsEnabled) }
        } else if host == "vision" {
            if let img = UIPasteboard.general.image,
               let resized = CameraCaptureHelper.resizeIfNeeded(img, maxDim: 1440),
               let jpeg = resized.jpegData(compressionQuality: 0.82) {
                pendingSharedImage = jpeg
                let prompt = q.isEmpty ? "Explain what is shown on this screenshot." : q
                Task { _ = await runTextDirective(prompt, speak: settings.ttsEnabled) }
            } else {
                showToast("Copy or share a screenshot first.")
            }
        }
    }

    // MARK: - Instant Cancel & Confirmation Resolution

    func instantVoiceCancel(propagateToPc: Bool = true) {
        cancelRequested = true
        voiceCapture.stopMonitor()
        voiceCapture.cancelActiveCapture()
        tts.stopAll()
        resolveConfirmation(false)
        activeTask?.cancel()
        activeTask = nil
        rmsLevel = 0
        if state != .idle {
            soundFX.play(.abort)
        }
        state = .idle
        caption = ""
        if propagateToPc && pcLink.isConnected {
            pcLink.sendCancelRelay()
        }
        refreshForegroundWakeMonitor()
    }

    func resolveConfirmation(_ approved: Bool) {
        pendingConfirmation = nil
        if let cont = confirmContinuation {
            confirmContinuation = nil
            cont.resume(returning: approved)
        }
    }

    // MARK: - Voice & Text Turns

    func triggerVoiceSession() {
        if state != .idle {
            instantVoiceCancel(propagateToPc: false)
            return
        }
        guard keychain.hasActiveApiKey(for: settings) else {
            state = .error
            caption = "Add your Gemini API key in Settings (or scan Windows PC QR)."
            soundFX.play(.abort)
            Task { @MainActor in
                try? await Task.sleep(nanoseconds: 2_600_000_000)
                if state == .error { state = .idle; caption = "" }
            }
            return
        }

        cancelRequested = false
        activeTask = Task { [weak self] in
            guard let self else { return }
            await self.runVoiceLoop()
        }
    }

    private func runVoiceLoop() async {
        voiceCapture.stopMonitor()
        soundFX.play(.wake)
        state = .listening
        caption = "Listening..."

        guard let wav = await voiceCapture.captureUtteranceWAV(
            maxDurationSec: 11.0,
            startTimeoutSec: 5.0,
            silenceTailSec: 0.78,
            onRms: { [weak self] lvl in
                Task { @MainActor [weak self] in self?.rmsLevel = lvl }
            }
        ), !cancelRequested else {
            state = .idle
            caption = ""
            refreshForegroundWakeMonitor()
            return
        }

        _ = await executeTurn(userText: "", audioWav: wav, speak: settings.ttsEnabled)

        var turns = 0
        while settings.continuousConversation && !cancelRequested && turns < 5 {
            try? await Task.sleep(nanoseconds: 280_000_000)
            if cancelRequested { break }
            state = .listening
            caption = "Listening for follow-up..."
            guard let followWav = await voiceCapture.captureUtteranceWAV(
                maxDurationSec: 10.0,
                startTimeoutSec: 4.2,
                silenceTailSec: 0.72,
                onRms: { [weak self] lvl in
                    Task { @MainActor [weak self] in self?.rmsLevel = lvl }
                }
            ), !cancelRequested else {
                break
            }
            turns += 1
            _ = await executeTurn(userText: "", audioWav: followWav, speak: settings.ttsEnabled)
        }

        if !cancelRequested {
            soundFX.play(.done)
        }
        state = .idle
        caption = ""
        rmsLevel = 0
        refreshForegroundWakeMonitor()
    }

    @discardableResult
    func runTextDirective(_ text: String, speak: Bool = true, fromPcRelay: Bool = false) async -> String {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return "" }
        guard keychain.hasActiveApiKey(for: settings) else {
            return "Configure your Gemini API key in Settings or scan the Windows PC QR code."
        }
        voiceCapture.stopMonitor()
        cancelRequested = false
        isFromPcRelay = fromPcRelay
        defer {
            isFromPcRelay = false
            state = .idle
            caption = ""
            rmsLevel = 0
            refreshForegroundWakeMonitor()
        }
        messages.append(ChatMessage(isUser: true, text: clean))
        if messages.count > 40 { messages.removeFirst(messages.count - 40) }
        return await executeTurn(userText: clean, audioWav: nil, speak: speak)
    }

    private func buildGeminiClient() -> GeminiClient {
        switch settings.provider {
        case .gemini:
            return GeminiClient(provider: .gemini, apiKey: keychain.getSecret(.geminiApiKey), model: settings.geminiModel)
        case .openAiCompatible:
            return GeminiClient(
                provider: .openAiCompatible,
                apiKey: keychain.getSecret(.openAiApiKey),
                model: settings.openAiModel,
                openAiBaseUrl: settings.openAiBaseUrl
            )
        }
    }

    private func executeTurn(userText: String, audioWav: Data?, speak: Bool) async -> String {
        state = .thinking
        caption = userText.isEmpty ? "Processing..." : userText

        // Arm instant voice cancel kill-switch across THINKING, EXECUTING, and SPEAKING!
        voiceCapture.startMonitor(mode: .cancelKillSwitch, languageMode: settings.languageMode) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.instantVoiceCancel(propagateToPc: true)
            }
        }
        defer { voiceCapture.stopMonitor() }

        if Date().timeIntervalSince(lastTurnDate) > 180 {
            history.removeAll()
        }
        lastTurnDate = Date()

        var effectiveText = userText
        if !effectiveText.isEmpty {
            let lowered = effectiveText.lowercased()
            if let proto = store.listProtocols().first(where: { !$0.triggerPhrase.isEmpty && lowered.contains($0.triggerPhrase) }) {
                effectiveText = "Execute Voice Protocol '\(proto.name)': \(proto.commandPrompt)\n(Original request: \(userText))"
            }
        }

        let userMsg: LlmTurnMessage
        if let wav = audioWav {
            userMsg = LlmTurnMessage(
                role: .user,
                content: "Listen carefully to the user's spoken request in this audio (English or German). Execute any needed tools or reply concisely in the exact language spoken.",
                audioWav: wav,
                imageJpeg: pendingSharedImage
            )
        } else {
            userMsg = LlmTurnMessage(role: .user, content: effectiveText, imageJpeg: pendingSharedImage)
        }
        history.append(userMsg)
        if history.count > 12 { history.removeFirst(history.count - 12) }

        let devSnap = AppleDeviceTelemetry.snapshot()
        let systemPrompt = JarvisPersona.buildSystemPrompt(
            settings: settings,
            deviceContext: devSnap.summary,
            memories: store.listMemories(),
            protocols: store.listProtocols(),
            pcLinked: registry.isPcLinked,
            hasPendingSharedImage: pendingSharedImage != nil
        )
        let specs = registry.activeSpecs()
        let turnSettings = settings
        let turnClient = buildGeminiClient()
        let turnImage = pendingSharedImage
        let turnPcUrl = pcLink.activeBaseUrl()
        let ctx = ToolRuntimeContext(
            keychain: keychain,
            store: store,
            settingsProvider: { turnSettings },
            geminiFactory: { turnClient },
            pcBaseUrlProvider: { turnPcUrl },
            sharedImageProvider: { turnImage },
            onReminderChanged: { [weak self] in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    LocalReminderScheduler.syncAll(self.store.listReminders(activeOnly: true))
                }
            }
        )

        let llm = turnClient
        var finalReply = ""

        do {
            for _ in 0..<8 {
                if cancelRequested { return "Cancelled." }
                let resp = try await llm.completeStreaming(
                    systemPrompt: systemPrompt,
                    messages: history,
                    tools: specs,
                    onTextDelta: { _ in }
                )

                // Strip heavy inline audio/image from prior turn once consumed
                if !history.isEmpty {
                    let lastIdx = history.count - 1
                    if history[lastIdx].audioWav != nil {
                        history[lastIdx].audioWav = nil
                        history[lastIdx].content = "[User spoke a voice command]"
                    }
                    history[lastIdx].imageJpeg = nil
                }

                history.append(LlmTurnMessage(
                    role: .assistant,
                    content: resp.text,
                    toolCalls: resp.toolCalls,
                    rawGeminiParts: resp.rawGeminiParts
                ))

                if resp.toolCalls.isEmpty {
                    finalReply = SentenceChunker.sanitizeForSpeech(resp.text)
                    break
                }

                for tc in resp.toolCalls {
                    if cancelRequested { return "Cancelled." }
                    guard let tool = registry.tool(named: tc.name) else {
                        history.append(LlmTurnMessage(role: .tool, content: "Unknown tool '\(tc.name)'.", toolName: tc.name, toolCallId: tc.id))
                        continue
                    }
                    let args = tc.decodedArguments()
                    let (needsConfirm, summary) = tool.requiresConfirmation(args: args, safetyMode: settings.safetyMode)
                    var approved = true
                    if needsConfirm {
                        approved = await requestConfirmation(toolName: tc.name, summary: summary, isRemotePc: false)
                    }
                    if !approved {
                        soundFX.play(.abort)
                        store.logAudit(toolName: tc.name, riskLevel: tool.spec.riskLevel, approved: false, success: false, summary: "Cancelled by user.")
                        history.append(LlmTurnMessage(role: .tool, content: "Action cancelled by the user.", toolName: tc.name, toolCallId: tc.id))
                        continue
                    }

                    soundFX.play(.execute)
                    state = .executing
                    caption = tc.name
                    let res = await tool.execute(args: args, ctx: ctx)
                    store.logAudit(toolName: tc.name, riskLevel: tool.spec.riskLevel, approved: true, success: res.success, summary: res.message)
                    history.append(LlmTurnMessage(role: .tool, content: res.message, toolName: tc.name, toolCallId: tc.id))
                    state = .thinking
                    caption = "Analyzing..."
                }
            }
        } catch {
            if !cancelRequested {
                finalReply = "Error: \(error.localizedDescription)"
                state = .error
                caption = finalReply
                soundFX.play(.abort)
            }
        }

        if !finalReply.isEmpty && !cancelRequested {
            messages.append(ChatMessage(isUser: false, text: finalReply))
            if messages.count > 40 { messages.removeFirst(messages.count - 40) }
            if speak && settings.ttsEnabled {
                state = .speaking
                caption = finalReply
                let lang = LanguageDetector.detect(text: finalReply, mode: settings.languageMode)
                await tts.speak(
                    text: finalReply,
                    apiKey: keychain.getSecret(.geminiApiKey),
                    neuralEnabled: settings.neuralJarvisVoice,
                    voiceProfile: settings.voiceProfile,
                    language: lang,
                    dspEnabled: settings.intercomDspEnabled,
                    onRms: { [weak self] lvl in
                        Task { @MainActor [weak self] in self?.rmsLevel = lvl }
                    }
                )
            }
        }
        return finalReply
    }

    // MARK: - Hard Safety Rails (Local + Cross-Device Confirmation)

    private func requestConfirmation(toolName: String, summary: String, isRemotePc: Bool) async -> Bool {
        let cid = "ios_cnf_\(UUID().uuidString.prefix(8))"
        if isFromPcRelay && pcLink.tryForwardConfirmationToPc(confirmId: cid, toolName: toolName, summary: summary) {
            return await waitForConfirmDecision(timeoutSec: 24.0)
        }

        soundFX.play(.authAlert)
        state = .awaitingAuth
        caption = summary
        pendingConfirmation = PendingConfirmation(id: cid, toolName: toolName, summary: summary, isRemotePc: isRemotePc)

        let lang = LanguageDetector.detect(text: summary, mode: settings.languageMode)
        if settings.ttsEnabled {
            let prompt = lang == .german
                ? "\(isRemotePc ? "PC-" : "")Bestätigung erforderlich: \(summary). Soll ich fortfahren?"
                : "\(isRemotePc ? "PC " : "")Authorization required: \(summary). Shall I proceed?"
            await tts.speak(
                text: prompt,
                apiKey: keychain.getSecret(.geminiApiKey),
                neuralEnabled: settings.neuralJarvisVoice,
                voiceProfile: settings.voiceProfile,
                language: lang,
                dspEnabled: settings.intercomDspEnabled,
                onRms: { [weak self] lvl in
                    Task { @MainActor [weak self] in self?.rmsLevel = lvl }
                }
            )
        }

        // Simultaneously allow spoken Yes/No OR 1-tap Confirm/Cancel button
        let voiceTask = Task { [weak self] in
            guard let self else { return }
            if let wav = await self.voiceCapture.captureUtteranceWAV(maxDurationSec: 5.5, startTimeoutSec: 4.5, silenceTailSec: 0.6, onRms: { _ in }) {
                let verdict = await self.buildGeminiClient().classifyVoiceConfirmation(wavData: wav)
                if verdict == "APPROVE" { self.resolveConfirmation(true) }
                else if verdict == "REJECT" { self.resolveConfirmation(false) }
            }
        }
        let approved = await waitForConfirmDecision(timeoutSec: 22.0)
        voiceTask.cancel()
        voiceCapture.cancelActiveCapture()
        pendingConfirmation = nil
        return approved
    }

    private func promptRemotePcConfirmation(toolName: String, summary: String) async -> Bool {
        let approved = await requestConfirmation(toolName: toolName, summary: summary, isRemotePc: true)
        state = .idle
        caption = ""
        return approved
    }

    private func waitForConfirmDecision(timeoutSec: Double) async -> Bool {
        await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
            confirmContinuation = cont
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: UInt64(timeoutSec * 1_000_000_000))
                self?.resolveConfirmation(false)
            }
        }
    }
}
