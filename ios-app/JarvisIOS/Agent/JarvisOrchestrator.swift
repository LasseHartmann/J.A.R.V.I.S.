import AVFoundation
import Foundation
import Speech
import UIKit
import UserNotifications

/// Synchronous lock-protected flag safe to read/write across Sendable tool callbacks and async loops.
private final class AtomicFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var value = false

    func get() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    func set(_ newValue: Bool) {
        lock.lock()
        defer { lock.unlock() }
        value = newValue
    }
}

/// Synchronous lock-protected string safe to read/write across Sendable tool callbacks and async loops.
private final class AtomicString: @unchecked Sendable {
    private let lock = NSLock()
    private var value = ""

    func get() -> String {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    func set(_ newValue: String) {
        lock.lock()
        defer { lock.unlock() }
        value = newValue
    }
}

/// Thread-safe bridge incrementally streaming Gemini 4 text deltas through `StreamingLanguageTagFilter`
/// and `SentenceChunker` into a pipelined `SpeechStreamSession` without capturing `@MainActor` state off-main.
private final class TurnSpeechBridge: @unchecked Sendable {
    private let lock = NSLock()
    private let tagFilter = StreamingLanguageTagFilter()
    private let chunker = SentenceChunker()
    private var session: SpeechStreamSession?
    private var accumulatedText = ""
    private var lockedLanguage: SpokenLanguage?
    private var started = false
    private var cancelled = false

    private let speak: Bool
    private let apiKey: String
    private let neuralEnabled: Bool
    private let voiceProfileEn: VoiceProfile
    private let voiceProfileDe: VoiceProfile
    private let languageMode: LanguageMode
    private let fallbackLanguage: SpokenLanguage
    private let dspEnabled: Bool
    private let tts: GeminiTTSClient
    private let voiceCapture: VoiceCaptureEngine
    private let onSpeakingStarted: @Sendable (SpeechStreamSession, String) -> Void
    private let onCaptionUpdate: @Sendable (String) -> Void
    private let onRms: @Sendable (Float) -> Void

    init(
        speak: Bool,
        apiKey: String,
        neuralEnabled: Bool,
        voiceProfileEn: VoiceProfile,
        voiceProfileDe: VoiceProfile,
        languageMode: LanguageMode,
        initialLanguage: SpokenLanguage? = nil,
        dspEnabled: Bool,
        tts: GeminiTTSClient,
        voiceCapture: VoiceCaptureEngine,
        onSpeakingStarted: @escaping @Sendable (SpeechStreamSession, String) -> Void,
        onCaptionUpdate: @escaping @Sendable (String) -> Void,
        onRms: @escaping @Sendable (Float) -> Void
    ) {
        self.speak = speak
        self.apiKey = apiKey
        self.neuralEnabled = neuralEnabled
        self.voiceProfileEn = voiceProfileEn
        self.voiceProfileDe = voiceProfileDe
        self.languageMode = languageMode
        self.fallbackLanguage = initialLanguage ?? (languageMode == .germanOnly ? .german : .english)
        self.lockedLanguage = initialLanguage
        self.dspEnabled = dspEnabled
        self.tts = tts
        self.voiceCapture = voiceCapture
        self.onSpeakingStarted = onSpeakingStarted
        self.onCaptionUpdate = onCaptionUpdate
        self.onRms = onRms
    }

    private func resolvedVoice(for language: SpokenLanguage) -> VoiceProfile {
        language == .german ? voiceProfileDe : voiceProfileEn
    }

    var resolvedLanguage: SpokenLanguage? {
        withLock { lockedLanguage ?? tagFilter.detectedLanguage }
    }

    private func resolveLanguageLocked(basis: String) -> SpokenLanguage {
        switch languageMode {
        case .germanOnly:
            return .german
        case .englishOnly:
            return .english
        case .bilingualEnDe:
            if let tagged = tagFilter.detectedLanguage {
                lockedLanguage = tagged
                return tagged
            }
            if let locked = lockedLanguage {
                return locked
            }
            let detected = LanguageDetector.detect(text: basis, mode: .bilingualEnDe, fallback: fallbackLanguage)
            return detected
        }
    }

    func pushDelta(_ delta: String) {
        guard !delta.isEmpty else { return }

        struct PushPlan {
            let toEnqueue: [(String, SpokenLanguage)]
            let shouldCreateSession: Bool
            let firstLang: SpokenLanguage
            let captionPreview: String
            let existingSession: SpeechStreamSession?
        }

        let plan: PushPlan? = withLock { () -> PushPlan? in
            guard !cancelled else { return nil }
            let cleanDelta = tagFilter.push(delta)
            if let tagged = tagFilter.detectedLanguage {
                lockedLanguage = tagged
            }
            guard speak, !cleanDelta.isEmpty else { return nil }

            accumulatedText.append(cleanDelta)
            let sentences = chunker.push(cleanDelta)
            guard !sentences.isEmpty else { return nil }

            let lang = resolveLanguageLocked(basis: accumulatedText)
            if lockedLanguage == nil {
                lockedLanguage = lang
            }
            let items: [(String, SpokenLanguage)] = sentences.map { ($0, lang) }
            let preview = SentenceChunker.sanitizeForSpeech(accumulatedText)
            return PushPlan(
                toEnqueue: items,
                shouldCreateSession: session == nil,
                firstLang: lang,
                captionPreview: preview,
                existingSession: session
            )
        }

        guard let plan, !plan.toEnqueue.isEmpty else { return }

        let activeSession: SpeechStreamSession
        if plan.shouldCreateSession {
            // Pause mic monitor cleanly before starting neural playback so AVAudioEngine
            // never contends with an active input tap or triggers speaker-echo self-cancels.
            voiceCapture.stopMonitor()
            let created = tts.createStreamSession(
                apiKey: apiKey,
                neuralEnabled: neuralEnabled,
                voiceProfile: resolvedVoice(for: plan.firstLang),
                language: plan.firstLang,
                dspEnabled: dspEnabled,
                onRms: onRms
            )
            let accepted = withLock { () -> Bool in
                guard !cancelled else { return false }
                session = created
                started = true
                return true
            }
            guard accepted else {
                created.stop()
                return
            }
            activeSession = created
            onSpeakingStarted(created, plan.captionPreview)
        } else if let existing = plan.existingSession {
            activeSession = existing
            if !plan.captionPreview.isEmpty {
                onCaptionUpdate(plan.captionPreview)
            }
        } else {
            return
        }

        for (sentence, lang) in plan.toEnqueue {
            activeSession.enqueue(sentence, language: lang)
        }
    }

    func flushFinal(fallbackText: String) {
        guard speak else { return }

        struct FlushPlan {
            let sentences: [String]
            let lang: SpokenLanguage
            let cleanCaption: String
            let shouldCreateSession: Bool
            let existingSession: SpeechStreamSession?
        }

        let plan: FlushPlan? = withLock { () -> FlushPlan? in
            guard !cancelled else { return nil }

            let tagTail = tagFilter.flush()
            if let tagged = tagFilter.detectedLanguage {
                lockedLanguage = tagged
            }

            var queued: [String] = []
            if !tagTail.isEmpty {
                accumulatedText.append(tagTail)
                queued.append(contentsOf: chunker.push(tagTail))
            }
            if let flushed = chunker.flush(), !flushed.isEmpty {
                queued.append(flushed)
            }

            let parsedFallback = LanguageDetector.parseAndStripTag(fallbackText)
            if let tagged = parsedFallback.language {
                lockedLanguage = tagged
            }
            let cleanFallback = SentenceChunker.sanitizeForSpeech(parsedFallback.cleanedText)
            let basis = !cleanFallback.isEmpty ? cleanFallback : accumulatedText
            let lang = resolveLanguageLocked(basis: basis)
            if lockedLanguage == nil {
                lockedLanguage = lang
            }

            if queued.isEmpty && !started && !cleanFallback.isEmpty {
                queued.append(cleanFallback)
            }

            let existing = session
            let captionText = cleanFallback.isEmpty ? (queued.joined(separator: " ")) : cleanFallback
            return FlushPlan(
                sentences: queued,
                lang: lang,
                cleanCaption: captionText,
                shouldCreateSession: !queued.isEmpty && existing == nil,
                existingSession: existing
            )
        }

        guard let plan else { return }
        guard !plan.sentences.isEmpty else {
            if plan.existingSession != nil && !plan.cleanCaption.isEmpty {
                onCaptionUpdate(plan.cleanCaption)
            }
            return
        }

        let activeSession: SpeechStreamSession
        if plan.shouldCreateSession {
            voiceCapture.stopMonitor()
            let created = tts.createStreamSession(
                apiKey: apiKey,
                neuralEnabled: neuralEnabled,
                voiceProfile: resolvedVoice(for: plan.lang),
                language: plan.lang,
                dspEnabled: dspEnabled,
                onRms: onRms
            )
            let accepted = withLock { () -> Bool in
                guard !cancelled else { return false }
                session = created
                started = true
                return true
            }
            guard accepted else {
                created.stop()
                return
            }
            activeSession = created
            onSpeakingStarted(created, plan.cleanCaption)
        } else if let existing = plan.existingSession {
            activeSession = existing
            if !plan.cleanCaption.isEmpty {
                onCaptionUpdate(plan.cleanCaption)
            }
        } else {
            return
        }

        for sentence in plan.sentences {
            activeSession.enqueue(sentence, language: plan.lang)
        }
    }

    func resetBeforeToolStep() async {
        let active = withLock { () -> SpeechStreamSession? in
            if let tagged = tagFilter.detectedLanguage, lockedLanguage == nil {
                lockedLanguage = tagged
            }
            tagFilter.reset()
            _ = chunker.flush()
            accumulatedText = ""
            let s = session
            session = nil
            started = false
            return s
        }
        if let active {
            await active.finish()
        }
    }

    func finish() async {
        let active = withLock { session }
        if let active {
            await active.finish()
        }
    }

    func cancel() {
        let active = withLock { () -> SpeechStreamSession? in
            cancelled = true
            tagFilter.reset()
            _ = chunker.flush()
            let s = session
            session = nil
            return s
        }
        active?.stop()
    }

    private func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }
}

/// Main @MainActor coordinator driving voice turns, tool loops, pipelined streaming Gemini TTS,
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
    @Published var meshDevices: [MeshDeviceRecord] = []
    @Published var meshTokenUsage: MeshTokenUsageSummary = .empty
    @Published var toastMessage: String = ""
    @Published var isWakeMonitorActive: Bool = false
    @Published var wakeStatusText: String = ""
    @Published var voiceEngineStatus: String = ""
    @Published var voiceEngineError: String = ""
    @Published var activeRemoteTargetId: String? = nil
    @Published var activeRemoteTargetName: String = ""
    @Published var remoteProgressBanner: String = ""
    @Published var isConnectingGoogle: Bool = false
    @Published var isSyncingDriveNotes: Bool = false
    @Published var isConnectingSpotify: Bool = false
    @Published var isTestingIntegrations: Bool = false
    @Published var googleDriveLastSyncSummary: String = ""
    @Published var integrationHealthChecks: [IntegrationHealthCheck] = []
    @Published var integrationHealthSummary: String = ""

    private struct RemoteSessionEntry {
        var updatedAt: Date
        var messages: [LlmTurnMessage]
    }

    private struct ParkedRemoteConfirm {
        let confirmId: String
        let originDeviceId: String
        let toolName: String
        let arguments: [String: Any]
        let summary: String
        let riskLevel: RiskLevel
        let createdAt: Date
    }

    static let masterOffMessage = "J.A.R.V.I.S. is OFF — tap the Power switch to re-enable."

    private static let remoteSessionTtlSec: TimeInterval = 300.0
    private static let remoteSessionMaxMessages: Int = 12
    private static let parkedConfirmTtlSec: TimeInterval = 60.0
    private static let remoteControlIdleTimeoutSec: TimeInterval = 600.0

    let keychain: KeychainStore
    let store: JarvisStore
    let soundFX: StarkSoundEffects
    let tts: GeminiTTSClient
    let liveClient: GeminiLiveClient
    let voiceCapture: VoiceCaptureEngine
    let visualOverlayStore: VisualOverlayStore
    let imageCanvasStore: ImageCanvasStore
    let webAppStore: WebAppWindowStore
    let notesWindowStore: NotesWindowStore
    private(set) var registry: ToolRegistry!
    private(set) var pcLink: PcLinkClient!

    private var history: [LlmTurnMessage] = []
    private var remoteSessions: [String: RemoteSessionEntry] = [:]
    private var parkedRemoteConfirms: [String: ParkedRemoteConfirm] = [:]
    private var activeRemoteTargetDate: Date = .distantPast
    private var lastTurnDate: Date = .distantPast
    private var activeTask: Task<Void, Never>?
    private var activeSpeechBridge: TurnSpeechBridge?
    private var activeSpeechSession: SpeechStreamSession?
    private var activeTurnToken: UInt64 = 0
    private var cancelRequested = false
    private let endConversationFlag = AtomicFlag()
    private let latestAssistantReplyBox = AtomicString()
    private var endConversationRequested: Bool {
        get { endConversationFlag.get() }
        set { endConversationFlag.set(newValue) }
    }
    private var confirmContinuation: CheckedContinuation<Bool, Never>?
    private var isFromPcRelay = false
    private var isLiveTurnActive = false
    private var lastTokenSyncPushAt: Date = .distantPast
    private var pendingTokenSyncTask: Task<Void, Never>? = nil
    private var lastAutoDriveSyncAt: Date = .distantPast

    static func makeDefaultTools(
        overlayStore: VisualOverlayStore,
        imageCanvasStore: ImageCanvasStore? = nil,
        webAppStore: WebAppWindowStore? = nil,
        notesWindowStore: NotesWindowStore? = nil,
        store: JarvisStore? = nil
    ) -> [any JarvisTool] {
        let canvasStore = imageCanvasStore ?? ImageCanvasStore()
        let appStore = webAppStore ?? WebAppWindowStore()
        let resolvedNotesStore = notesWindowStore ?? NotesWindowStore(store: store ?? JarvisStore())
        return [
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
            DismissReminderTool(),
            DeepThinkSpecialistTool(),
            EndConversationTool(),
            DrawOnScreenTool(store: overlayStore),
            AddTextBoxTool(store: overlayStore),
            ProjectOnScreenTool(store: overlayStore),
            DismissVisualOverlayTool(store: overlayStore),
            ModifyDrawingTool(overlayStore: overlayStore, canvasStore: canvasStore),
            CaptureImageWindowTool(store: canvasStore),
            EditImageWindowTool(store: canvasStore),
            ControlImageWindowTool(store: canvasStore),
            OpenWebAppWindowTool(store: appStore),
            ControlWebAppWindowTool(store: appStore),
            PerformGestureTool(imageCanvasStore: canvasStore, webAppStore: appStore),
            TakeNoteTool(notesStore: resolvedNotesStore),
            ManageNotesTool(notesStore: resolvedNotesStore),
            GoogleGmailTool(),
            GoogleCalendarTool(),
            GoogleDriveTool(),
            GoogleDocsTool(),
            GoogleSheetsTool(),
            GoogleSlidesTool(),
            GoogleTasksTool(),
            GoogleContactsTool(),
            GoogleKeepTool(),
            SnapAndFileTool(),
            SpotifyControlTool(),
            SpotifyLibraryTool(),
            MeshListDevicesTool(),
            MeshDeviceActionTool(),
            MeshRemoteTool(),
            MeshListRemoteToolsTool(),
            MeshRemoteSessionTool(),
            MeshRenameDeviceTool(),
            MeshSetPriorityDeviceTool(),
            MeshIntercomAnnounceTool(),
            MeshHandoffMediaTool(),
            PcBridgeActionTool()
        ]
    }

    init(keychain: KeychainStore = KeychainStore(), store: JarvisStore = JarvisStore()) {
        self.keychain = keychain
        self.store = store
        let detectedType: DeviceType = UIDevice.current.userInterfaceIdiom == .pad ? .tablet : .phone
        let detectedPlatform = detectedType == .tablet ? "ipados" : "ios"
        let detectedName = UIDevice.current.name.trimmingCharacters(in: .whitespacesAndNewlines)
        let loaded = keychain.ensureSelfIdentity(
            detectedType: detectedType,
            detectedName: detectedName.isEmpty ? nil : detectedName
        )
        self.settings = loaded
        self.soundFX = StarkSoundEffects { [keychain] in keychain.loadSettings().soundEffectsEnabled }
        self.tts = GeminiTTSClient()
        self.liveClient = GeminiLiveClient()
        self.voiceCapture = VoiceCaptureEngine()
        let overlayStore = VisualOverlayStore()
        self.visualOverlayStore = overlayStore
        let canvasStore = ImageCanvasStore()
        self.imageCanvasStore = canvasStore
        let appStore = WebAppWindowStore()
        self.webAppStore = appStore
        let notesStore = NotesWindowStore(store: store)
        self.notesWindowStore = notesStore

        self.voiceCapture.onMonitorStateChanged = { [weak self] active, status in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.isWakeMonitorActive = active
                self.wakeStatusText = status
            }
        }

        self.tts.onEngineStatusChanged = { [weak self] summary, error in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.voiceEngineStatus = summary
                self.voiceEngineError = error
            }
        }

        let allTools = Self.makeDefaultTools(
            overlayStore: overlayStore,
            imageCanvasStore: canvasStore,
            webAppStore: appStore,
            notesWindowStore: notesStore,
            store: store
        )
        self.registry = ToolRegistry(list: allTools, keychain: keychain) { [keychain] in
            keychain.loadSettings()
        }

        let link = PcLinkClient(
            keychain: keychain,
            store: store,
            soundFX: soundFX
        )
        link.setSelfPlatform(detectedPlatform)
        self.pcLink = link

        link.onSettingsUpdated = { [weak self] updated in
            Task { @MainActor [weak self] in
                self?.settings = updated
                self?.refreshForegroundWakeMonitor()
                self?.refreshMeshDevices()
                self?.refreshMeshTokenUsage()
            }
        }
        self.store.onMutation = {
            link.pushSyncSnapshotAsync()
        }
        self.store.onNotesMerged = { [weak self] in
            Task { @MainActor [weak self] in
                self?.notesWindowStore.reloadFromStore()
            }
        }
        link.onStatusChange = { [weak self] st in
            Task { @MainActor [weak self] in
                self?.pcLinkStatus = st
                self?.refreshMeshDevices()
                self?.refreshMeshTokenUsage()
            }
        }
        link.onSyncMerged = { [weak self] in
            Task { @MainActor [weak self] in
                self?.refreshMeshDevices()
                self?.refreshMeshTokenUsage()
                self?.notesWindowStore.reloadFromStore()
            }
        }
        link.onMeshEvent = { [weak self] msg in
            Task { @MainActor [weak self] in
                self?.showToast(msg)
                self?.refreshMeshDevices()
                self?.refreshMeshTokenUsage()
            }
        }
        link.onIntercomReceived = { [weak self] sender, message, language, speak in
            Task { @MainActor [weak self] in
                await self?.handleInboundIntercom(sender: sender, message: message, language: language, speak: speak)
            }
        }
        link.onMediaPauseRequested = { [weak self] in
            Task { @MainActor [weak self] in
                self?.handleInboundMediaPause()
            }
        }
        let reg = self.registry!
        link.localToolNamesProvider = {
            reg.allToolNames()
        }
        link.onListLocalTools = { [weak link, keychain] filter in
            let s = keychain.loadSettings()
            let devName = s.deviceName.isEmpty
                ? (s.deviceType == .tablet ? "Apple Tablet" : "Apple Phone")
                : s.deviceName
            let plat = link?.currentSelfPlatform() ?? DeviceType.detectApplePlatformNonIsolated()
            return JarvisOrchestrator.formatLocalTools(
                specs: reg.activeSpecs(),
                deviceName: devName,
                platform: plat,
                filter: filter
            )
        }
        link.onInvokeLocalTool = { [weak self] toolName, arguments, originDeviceId, liveCaller in
            guard let self else { return (false, "Orchestrator unavailable.", nil) }
            return await self.executeRemoteTool(
                toolName: toolName,
                arguments: arguments,
                originDeviceId: originDeviceId,
                liveCaller: liveCaller
            )
        }
        link.onConfirmRemoteAction = { [weak self] confirmId, approved in
            guard let self else { return (false, "Orchestrator unavailable.") }
            return await self.resolveParkedRemoteConfirmation(confirmId: confirmId, approved: approved)
        }
        link.onRemoteDirective = { [weak self] directive in
            guard let self else { return "Unavailable." }
            return await self.runTextDirective(directive, speak: false, fromPcRelay: true)
        }
        link.onRemoteDirectiveDetailed = { [weak self] directive, originDeviceId, requestId, speakOnTarget, resetSession, liveCaller in
            guard let self else { return "Unavailable." }
            return await self.runTextDirective(
                directive,
                speak: speakOnTarget,
                fromPcRelay: true,
                originDeviceId: originDeviceId,
                relayRequestId: requestId,
                resetRemoteSession: resetSession,
                remoteLiveCaller: liveCaller
            )
        }
        link.onRelayProgressReceived = { [weak self] _, peerName, detail, step, maxSteps in
            Task { @MainActor [weak self] in
                guard let self else { return }
                let stepPrefix: String
                if step > 0 && maxSteps > 0 {
                    stepPrefix = "[\(step)/\(maxSteps)] "
                } else if step > 0 {
                    stepPrefix = "[\(step)] "
                } else {
                    stepPrefix = ""
                }
                let banner = "\(peerName): \(stepPrefix)\(detail)"
                self.remoteProgressBanner = banner
                if self.state != .idle {
                    self.caption = banner
                }
            }
        }
        link.onRemoteCancel = { [weak self] in
            Task { @MainActor [weak self] in
                self?.instantVoiceCancel(propagateToPc: false)
            }
        }
        link.onRemoteConfirmPrompt = { [weak self] tool, summary in
            guard let self else { return false }
            return await self.promptRemotePcConfirmation(toolName: tool, summary: summary, remoteDeviceName: "")
        }
        link.onRemoteConfirmPromptDetailed = { [weak self] tool, summary, remoteDeviceName in
            guard let self else { return false }
            return await self.promptRemotePcConfirmation(
                toolName: tool,
                summary: summary,
                remoteDeviceName: remoteDeviceName
            )
        }
        link.onRemoteConfirmReply = { [weak self] approved in
            Task { @MainActor [weak self] in
                self?.resolveConfirmation(approved)
            }
        }
        link.onRemoteConfirmReplyWithId = { [weak self] confirmId, approved in
            Task { @MainActor [weak self] in
                guard let self else { return }
                if !confirmId.isEmpty && self.hasParkedRemoteConfirmation(confirmId) {
                    _ = await self.resolveParkedRemoteConfirmation(confirmId: confirmId, approved: approved)
                } else {
                    self.resolveConfirmation(approved)
                }
            }
        }

        TokenUsageTracker.registerSink { [weak self, store, keychain, weak link] event in
            let curSettings = keychain.loadSettings()
            let meshId = JarvisStore.normalizeMeshId(curSettings.meshId)
            let rawDevId = curSettings.deviceId.trimmingCharacters(in: .whitespacesAndNewlines)
            let devId = rawDevId.isEmpty ? "dev_local" : rawDevId
            let rawDevName = curSettings.deviceName.trimmingCharacters(in: .whitespacesAndNewlines)
            let devName = rawDevName.isEmpty
                ? (curSettings.deviceType == .tablet ? "Apple Tablet" : "Apple Phone")
                : rawDevName
            let platform = link?.currentSelfPlatform() ?? DeviceType.detectApplePlatformNonIsolated()
            store.recordTokenUsage(
                meshId: meshId,
                deviceId: devId,
                deviceName: devName,
                platform: platform,
                model: event.model,
                promptTokens: event.promptTokens,
                outputTokens: event.outputTokens,
                thoughtTokens: event.thoughtTokens,
                cachedTokens: event.cachedTokens,
                costUsd: event.costUsd
            )
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.refreshMeshTokenUsage()
                self.scheduleThrottledTokenSyncPush()
            }
        }

        self.refreshMeshDevices()
        self.refreshMeshTokenUsage()
        LocalReminderScheduler.syncAll(store.listReminders(activeOnly: true))
        if ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] == nil {
            link.start()
        }
    }

    // MARK: - Settings, Mesh State & Lifecycle

    /// Promotes the active live screen drawing into the editable floating image canvas window
    /// with live non-destructive `vectorLayers`, then dismisses the static screen overlay.
    func promoteScreenDrawingToWindow() {
        guard settings.jarvisEnabled else {
            showToast(Self.masterOffMessage)
            return
        }
        Task { @MainActor [weak self] in
            guard let self else { return }
            guard let drawOverlay = self.visualOverlayStore.latestDrawOverlay() else {
                self.showToast("No active screen drawing to promote.")
                return
            }
            let shapes = self.visualOverlayStore.allActiveDrawShapes()
            let fallbackColor = drawOverlay.accentColor == "theme" ? "amber" : drawOverlay.accentColor
            let vectorDicts = shapes.map { $0.toVectorDict(defaultColor: fallbackColor) }

            var baseImg: UIImage? = nil
            var src = "screen"
            if drawOverlay.attachToSharedImage,
               let shared = self.pendingSharedImage,
               let decoded = UIImage(data: shared) {
                baseImg = decoded
                src = "shared"
            }
            if baseImg == nil {
                baseImg = await self.imageCanvasStore.captureActiveWindowSnapshot()
            }
            if baseImg == nil,
               let shared = self.pendingSharedImage,
               let decoded = UIImage(data: shared) {
                baseImg = decoded
                src = "shared"
            }
            let finalBase = baseImg ?? ImageCanvasEngine.makeBlankCanvasImage(width: 900, height: 640)
            let title = drawOverlay.title.isEmpty ? "Promoted Drawing" : drawOverlay.title
            _ = self.imageCanvasStore.openImage(
                finalBase,
                title: title,
                source: src,
                cameraLens: "back",
                initialVectorLayers: vectorDicts
            )
            let drawIds = self.visualOverlayStore.activeOverlays
                .filter { $0.kind == .draw }
                .map { $0.id }
            for did in drawIds {
                _ = self.visualOverlayStore.dismiss(id: did)
            }
            self.showToast("Promoted \(vectorDicts.count) layer(s) to Studio window")
        }
    }

    /// Retakes or imports an image directly into the floating movable & resizable image canvas window.
    func retakeImageCanvas(source: String, cameraLens: String = "back") {
        guard settings.jarvisEnabled else {
            showToast(Self.masterOffMessage)
            return
        }
        let lowerSource = source.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let lens = (cameraLens.lowercased() == "front" || cameraLens.lowercased() == "selfie") ? "front" : "back"
        Task { @MainActor [weak self] in
            guard let self else { return }
            switch lowerSource {
            case "camera":
                guard let jpeg = await CameraCaptureHelper.captureJPEG(lens: lens),
                      let img = UIImage(data: jpeg) else {
                    self.showToast("Could not capture \(lens) camera frame. Allow Camera access in Settings.")
                    return
                }
                let title = lens == "front" ? "Front Camera" : "Rear Camera"
                self.imageCanvasStore.openImage(img, title: title, source: "camera", cameraLens: lens)

            case "screen":
                guard let snap = await self.imageCanvasStore.captureActiveWindowSnapshot() else {
                    self.showToast("Could not capture current screen snapshot.")
                    return
                }
                self.imageCanvasStore.openImage(snap, title: "Screen Capture", source: "screen", cameraLens: "back")

            case "shared":
                guard let data = self.pendingSharedImage, let img = UIImage(data: data) else {
                    self.showToast("No shared image loaded yet.")
                    return
                }
                self.imageCanvasStore.openImage(img, title: "Shared Image", source: "shared", cameraLens: "back")

            case "clipboard":
                guard let img = UIPasteboard.general.image else {
                    self.showToast("Clipboard has no image.")
                    return
                }
                self.imageCanvasStore.openImage(img, title: "Clipboard Image", source: "clipboard", cameraLens: "back")

            default:
                break
            }
        }
    }

    /// Quick UI capture action triggered from the floating Note Studio window (`+ Screen`, `+ Cam`, `+ Clipboard`).
    func captureToActiveNote(source: String, cameraLens: String = "back") {
        guard settings.jarvisEnabled else {
            showToast(Self.masterOffMessage)
            return
        }
        let lowerSource = source.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let lens = (cameraLens.lowercased() == "front" || cameraLens.lowercased() == "selfie") ? "front" : "back"
        Task { @MainActor [weak self] in
            guard let self else { return }
            self.notesWindowStore.showStatusBanner("Capturing \(lowerSource)...")
            let turnClient = self.buildGeminiClient()
            let ctx = self.buildToolRuntimeContext(
                turnSettings: self.settings,
                turnClient: turnClient,
                isLiveVoice: false
            )
            let tool = TakeNoteTool(notesStore: self.notesWindowStore)
            var toolArgs: [String: Any] = [
                "mode": "auto",
                "source": lowerSource,
                "camera": lens,
                "show_window": true
            ]
            if let activeId = self.notesWindowStore.activeNoteId {
                toolArgs["note_id"] = activeId
            }
            let result = await tool.execute(args: toolArgs, ctx: ctx)
            if !result.success {
                self.notesWindowStore.showStatusBanner(result.message)
                self.showToast(result.message)
            }
        }
    }

    func refreshMeshDevices() {
        let selfId = settings.deviceId
        let onlineIds = pcLink.onlineDeviceIds()
        var list = store.listMeshDevices(includeRevoked: false).map { rec -> MeshDeviceRecord in
            var copy = rec
            copy.online = (rec.deviceId == selfId) || onlineIds.contains(rec.deviceId)
            return copy
        }
        if !selfId.isEmpty && !list.contains(where: { $0.deviceId == selfId }) {
            list.insert(
                MeshDeviceRecord(
                    deviceId: selfId,
                    displayName: settings.deviceName.isEmpty ? "Apple Device" : settings.deviceName,
                    deviceType: settings.deviceType,
                    platform: pcLink.currentSelfPlatform(),
                    capabilities: MeshCapabilities.appleDefault,
                    perDeviceSettings: MeshDeviceSettings.fromLocalSettings(settings),
                    online: true
                ),
                at: 0
            )
        }
        meshDevices = list
    }

    func refreshMeshTokenUsage() {
        let meshId = JarvisStore.normalizeMeshId(settings.meshId)
        meshTokenUsage = store.meshTokenUsageSummary(meshId: meshId)
    }

    func resetMeshTokenUsage() {
        let meshId = JarvisStore.normalizeMeshId(settings.meshId)
        let devId = settings.deviceId.trimmingCharacters(in: .whitespacesAndNewlines)
        let devName = settings.deviceName.trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedName = devName.isEmpty
            ? (settings.deviceType == .tablet ? "Apple Tablet" : "Apple Phone")
            : devName
        store.resetMeshTokenUsage(
            meshId: meshId,
            selfDeviceId: devId.isEmpty ? "dev_local" : devId,
            selfDeviceName: resolvedName,
            platform: pcLink.currentSelfPlatform()
        )
        refreshMeshTokenUsage()
        pendingTokenSyncTask?.cancel()
        pendingTokenSyncTask = nil
        lastTokenSyncPushAt = Date()
        pcLink.pushSyncSnapshot()
    }

    private func scheduleThrottledTokenSyncPush() {
        let elapsed = Date().timeIntervalSince(lastTokenSyncPushAt)
        if elapsed >= 15.0 {
            pendingTokenSyncTask?.cancel()
            pendingTokenSyncTask = nil
            lastTokenSyncPushAt = Date()
            pcLink.pushSyncSnapshot()
            return
        }
        guard pendingTokenSyncTask == nil else { return }
        let delaySec = max(0.5, 15.0 - elapsed)
        pendingTokenSyncTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(delaySec * 1_000_000_000.0))
            guard let self, !Task.isCancelled else { return }
            self.pendingTokenSyncTask = nil
            self.lastTokenSyncPushAt = Date()
            self.pcLink.pushSyncSnapshot()
        }
    }

    func notifyGlobalSecretUpdated() {
        pcLink.publishLocalGlobalConfig(settings: settings)
    }

    // MARK: - Google Workspace & Spotify UI Helpers (v6.7.0)

    func connectGoogleWorkspace() async {
        guard !isConnectingGoogle else { return }
        let clientId = settings.googleClientId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clientId.isEmpty else {
            showToast("Enter your Google OAuth Client ID first.")
            return
        }
        isConnectingGoogle = true
        defer { isConnectingGoogle = false }

        do {
            let res = try await OAuthManager.authorizeGoogle(
                clientId: clientId,
                clientSecret: keychain.getSecret(.googleClientSecret),
                includeEnterpriseKeep: settings.googleWorkspaceEnterpriseKeep,
                existingRefreshToken: keychain.getSecret(.googleRefreshToken)
            )
            keychain.setSecret(.googleRefreshToken, value: res.refreshToken)
            await GoogleWorkspaceClient.shared.primeAccessToken(
                res.accessToken,
                expiresIn: res.expiresIn,
                clientId: clientId,
                refreshToken: res.refreshToken
            )
            updateSettings { cfg in
                cfg.googleClientId = clientId
                if !res.email.isEmpty {
                    cfg.googleAccountEmail = res.email
                }
            }
            notifyGlobalSecretUpdated()
            let label = res.email.isEmpty ? "Google Workspace" : res.email
            showToast("Connected \(label) and synced across your mesh.")
            if settings.googleNotesDriveSyncEnabled {
                await syncGoogleDriveNotesNow()
            }
        } catch {
            showToast(error.localizedDescription)
        }
    }

    func disconnectGoogleWorkspace() {
        keychain.setSecret(.googleRefreshToken, value: "")
        Task {
            await GoogleWorkspaceClient.shared.invalidateToken()
        }
        updateSettings { cfg in
            cfg.googleAccountEmail = ""
        }
        googleDriveLastSyncSummary = ""
        if !registry.isSpotifyConnected {
            integrationHealthChecks = []
            integrationHealthSummary = ""
        }
        showToast("Disconnected Google Workspace.")
    }

    func syncGoogleDriveNotesNow() async {
        guard !isSyncingDriveNotes else { return }
        guard registry.isGoogleWorkspaceConnected else {
            showToast("Connect Google Workspace first to sync Drive Notes.")
            return
        }
        isSyncingDriveNotes = true
        defer { isSyncingDriveNotes = false }

        let report = await GoogleDriveNotesSync.syncNow(
            store: store,
            keychain: keychain,
            settings: settings
        )
        lastAutoDriveSyncAt = Date()
        googleDriveLastSyncSummary = report.message
        if report.downloaded > 0 {
            notesWindowStore.reloadFromStore()
        }
        showToast(report.message)
    }

    func connectSpotify() async {
        guard !isConnectingSpotify else { return }
        let clientId = settings.spotifyClientId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clientId.isEmpty else {
            showToast("Enter your Spotify Client ID first.")
            return
        }
        isConnectingSpotify = true
        defer { isConnectingSpotify = false }

        do {
            let res = try await OAuthManager.authorizeSpotify(
                clientId: clientId,
                existingRefreshToken: keychain.getSecret(.spotifyRefreshToken)
            )
            keychain.setSecret(.spotifyRefreshToken, value: res.refreshToken)
            await SpotifyClient.shared.primeAccessToken(
                res.accessToken,
                expiresIn: res.expiresIn,
                clientId: clientId,
                refreshToken: res.refreshToken
            )
            updateSettings { cfg in
                cfg.spotifyClientId = clientId
                cfg.spotifyAccountName = res.accountName
                cfg.spotifyProductTier = res.productTier
            }
            notifyGlobalSecretUpdated()
            let acct = res.accountName.isEmpty ? "Spotify" : res.accountName
            let tier = res.productTier.isEmpty ? "" : " (\(res.productTier.capitalized))"
            showToast("Connected \(acct)\(tier) and synced across your mesh.")
        } catch {
            showToast(error.localizedDescription)
        }
    }

    func disconnectSpotify() {
        keychain.setSecret(.spotifyRefreshToken, value: "")
        Task {
            await SpotifyClient.shared.invalidateToken()
        }
        updateSettings { cfg in
            cfg.spotifyAccountName = ""
            cfg.spotifyProductTier = ""
        }
        if !registry.isGoogleWorkspaceConnected {
            integrationHealthChecks = []
            integrationHealthSummary = ""
        }
        showToast("Disconnected Spotify.")
    }

    func testAllIntegrations() async {
        guard !isTestingIntegrations else { return }
        let googleReady = registry.isGoogleWorkspaceConnected
        let spotifyReady = registry.isSpotifyConnected
        guard googleReady || spotifyReady else {
            integrationHealthChecks = []
            integrationHealthSummary = "Connect Google Workspace or Spotify first."
            showToast(integrationHealthSummary)
            return
        }

        isTestingIntegrations = true
        defer { isTestingIntegrations = false }

        let curSettings = settings
        let kc = keychain
        var results: [IntegrationHealthCheck] = []
        if googleReady {
            let googleChecks = await GoogleWorkspaceClient.shared.runFullHealthCheck(keychain: kc, settings: curSettings)
            results.append(contentsOf: googleChecks)
        }
        if spotifyReady {
            let spotifyChecks = await SpotifyClient.shared.runFullHealthCheck(keychain: kc, settings: curSettings)
            results.append(contentsOf: spotifyChecks)
        }

        integrationHealthChecks = results
        let passed = results.filter(\.ok).count
        let total = results.count
        integrationHealthSummary = "\(passed)/\(total) passed"
        showToast("Connection diagnostics: \(integrationHealthSummary).")
    }

    func exportNoteToGoogleKeep(noteId: String) {
        guard let note = store.getNote(noteId: noteId) else {
            showToast("Note not found.")
            return
        }
        Task { @MainActor [weak self] in
            let msg = await GoogleToolsHelper.exportToGoogleKeepApp(title: note.title, body: note.contentMd)
            self?.notesWindowStore.showStatusBanner("Copied for Google Keep")
            self?.showToast(msg)
        }
    }

    /// Device-local Master Power Switch (v6.2.1).
    /// Persists `settings.jarvisEnabled` locally ONLY (never synced over global mesh config).
    func setJarvisEnabled(_ enabled: Bool) {
        let changed = settings.jarvisEnabled != enabled
        if changed {
            var next = settings
            next.jarvisEnabled = enabled
            settings = next
            keychain.saveSettings(next)
        }
        if !enabled {
            performMasterPowerOffShutdown()
            if changed {
                showToast("J.A.R.V.I.S. is OFF on this device.")
            }
        } else {
            if changed {
                showToast("J.A.R.V.I.S. is ON.")
            }
            if settings.foregroundWakeEnabled
                && ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] == nil
                && (!VoiceCaptureEngine.isMicrophonePermissionGranted() || !VoiceCaptureEngine.isSpeechPermissionGranted()) {
                requestBasePermissions()
            } else {
                refreshForegroundWakeMonitor()
            }
        }
    }

    private func performMasterPowerOffShutdown() {
        voiceCapture.stopMonitor()
        voiceCapture.cancelActiveCapture()
        isWakeMonitorActive = false
        wakeStatusText = ""
        cancelCurrentTurn()
        visualOverlayStore.dismissAll()
        imageCanvasStore.close()
        webAppStore.close()
        notesWindowStore.closeWindow()
    }

    func updateSettings(_ mutate: (inout JarvisSettings) -> Void) {
        let prev = settings
        let wasWakeEnabled = prev.foregroundWakeEnabled
        var next = prev
        mutate(&next)
        next.maxAgentSteps = JarvisSettings.clampAgentSteps(next.maxAgentSteps)
        if prev.deviceType != next.deviceType, !next.deviceId.isEmpty {
            var pMap = JarvisSettings.normalizePriorityDevices(next.priorityDevices)
            if pMap[prev.deviceType.rawValue] == next.deviceId {
                pMap.removeValue(forKey: prev.deviceType.rawValue)
                if pMap[next.deviceType.rawValue] == nil {
                    pMap[next.deviceType.rawValue] = next.deviceId
                }
                next.priorityDevices = pMap
            }
        }
        settings = next
        keychain.saveSettings(next)

        let globalChanged = prev.provider != next.provider
            || prev.geminiModel != next.geminiModel
            || prev.thinkingLevel != next.thinkingLevel
            || prev.autoEscalateStrongModel != next.autoEscalateStrongModel
            || prev.strongModel != next.strongModel
            || prev.liveVoiceModeEnabled != next.liveVoiceModeEnabled
            || prev.liveVoiceModel != next.liveVoiceModel
            || prev.openAiBaseUrl != next.openAiBaseUrl
            || prev.openAiModel != next.openAiModel
            || prev.voiceProfile != next.voiceProfile
            || prev.voiceProfileEn != next.voiceProfileEn
            || prev.voiceProfileDe != next.voiceProfileDe
            || prev.personaStyle != next.personaStyle
            || prev.languageMode != next.languageMode
            || prev.userTitle != next.userTitle
            || prev.hudTheme != next.hudTheme
            || prev.homeAssistantUrl != next.homeAssistantUrl
            || prev.alexaDefaultDevice != next.alexaDefaultDevice
            || prev.alexaWebhookUrl != next.alexaWebhookUrl
            || prev.customSystemNotes != next.customSystemNotes
            || prev.maxAgentSteps != next.maxAgentSteps
            || prev.costCurrency != next.costCurrency
            || prev.notesAutoShowWindow != next.notesAutoShowWindow
            || prev.googleClientId != next.googleClientId
            || prev.googleAccountEmail != next.googleAccountEmail
            || prev.googleNotesDriveSyncEnabled != next.googleNotesDriveSyncEnabled
            || prev.googleWorkspaceEnterpriseKeep != next.googleWorkspaceEnterpriseKeep
            || prev.spotifyClientId != next.spotifyClientId
            || prev.spotifyAccountName != next.spotifyAccountName
            || prev.spotifyProductTier != next.spotifyProductTier
            || prev.priorityDevices != next.priorityDevices

        let selfProfileChanged = prev.deviceName != next.deviceName
            || prev.deviceType != next.deviceType
            || prev.foregroundWakeEnabled != next.foregroundWakeEnabled
            || prev.wakePhrase != next.wakePhrase
            || prev.ttsEnabled != next.ttsEnabled
            || prev.showOverlayCaptions != next.showOverlayCaptions
            || prev.safetyMode != next.safetyMode
            || prev.liveClipboardAutoSync != next.liveClipboardAutoSync
            || prev.conversationContinuityEnabled != next.conversationContinuityEnabled

        if globalChanged {
            pcLink.publishLocalGlobalConfig(settings: next)
        }
        if prev.meshId != next.meshId {
            refreshMeshTokenUsage()
        }
        if selfProfileChanged {
            let linkRef = pcLink!
            Task { [weak self] in
                _ = await linkRef.syncSelfDeviceRecord(bumpUpdatedAt: true)
                await MainActor.run { [weak self] in
                    self?.refreshMeshDevices()
                }
            }
        }

        if !next.jarvisEnabled && prev.jarvisEnabled {
            performMasterPowerOffShutdown()
        } else if next.jarvisEnabled && next.foregroundWakeEnabled && !wasWakeEnabled
            && ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] == nil
            && (!VoiceCaptureEngine.isMicrophonePermissionGranted() || !VoiceCaptureEngine.isSpeechPermissionGranted()) {
            requestBasePermissions()
        } else {
            refreshForegroundWakeMonitor()
        }
    }

    func requestBasePermissions() {
        guard settings.jarvisEnabled else { return }
        Task { @MainActor [weak self] in
            let micGranted = await VoiceCaptureEngine.requestMicrophonePermission()
            let speechGranted = await VoiceCaptureEngine.requestSpeechPermission()
            _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge])
            guard let self else { return }
            guard self.settings.jarvisEnabled else {
                self.refreshForegroundWakeMonitor()
                return
            }
            if !micGranted {
                self.isWakeMonitorActive = false
                self.wakeStatusText = "Microphone permission required"
            } else if !speechGranted {
                self.isWakeMonitorActive = false
                self.wakeStatusText = "Speech recognition permission required"
            }
            self.refreshForegroundWakeMonitor()
        }
    }

    func showToast(_ msg: String) {
        toastMessage = msg
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 2_800_000_000)
            if toastMessage == msg { toastMessage = "" }
        }
    }

    func handleAppBecameActive() {
        refreshForegroundWakeMonitor()
        guard settings.jarvisEnabled else { return }
        let linkRef = pcLink!
        Task {
            await linkRef.handleForegroundClipboardAutoSync()
        }
        if ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] == nil,
           settings.googleNotesDriveSyncEnabled,
           registry.isGoogleWorkspaceConnected,
           !isSyncingDriveNotes,
           Date().timeIntervalSince(lastAutoDriveSyncAt) > 300 {
            lastAutoDriveSyncAt = Date()
            let curSettings = settings
            let storeRef = store
            let kcRef = keychain
            Task { [weak self] in
                let report = await GoogleDriveNotesSync.syncNow(
                    store: storeRef,
                    keychain: kcRef,
                    settings: curSettings
                )
                await MainActor.run { [weak self] in
                    guard let self else { return }
                    self.googleDriveLastSyncSummary = report.message
                    if report.downloaded > 0 {
                        self.notesWindowStore.reloadFromStore()
                    }
                }
            }
        }
    }

    private func handleInboundIntercom(sender: String, message: String, language: String, speak: Bool) async {
        guard settings.jarvisEnabled else { return }
        let banner = "Intercom from \(sender): \(message)"
        showToast(banner)
        messages.append(ChatMessage(isUser: false, text: banner))
        if messages.count > 40 { messages.removeFirst(messages.count - 40) }
        guard speak && settings.ttsEnabled && state == .idle else { return }

        voiceCapture.stopMonitor()
        state = .speaking
        caption = banner
        let lang: SpokenLanguage
        if language.lowercased().hasPrefix("de") {
            lang = .german
        } else if language.lowercased().hasPrefix("en") {
            lang = .english
        } else {
            lang = LanguageDetector.detect(text: message, mode: settings.languageMode)
        }
        await tts.speak(
            text: message,
            apiKey: keychain.getSecret(.geminiApiKey),
            neuralEnabled: settings.neuralJarvisVoice,
            voiceProfile: settings.resolveVoice(for: lang),
            language: lang,
            dspEnabled: settings.intercomDspEnabled,
            onRms: { [weak self] lvl in
                Task { @MainActor [weak self] in self?.rmsLevel = lvl }
            }
        )
        state = .idle
        caption = ""
        rmsLevel = 0
        refreshForegroundWakeMonitor()
    }

    private func handleInboundMediaPause() {
        liveClient.stop()
        activeSpeechBridge?.cancel()
        activeSpeechBridge = nil
        activeSpeechSession?.stop()
        activeSpeechSession = nil
        tts.stopAll()
        if state == .speaking {
            state = .idle
            caption = ""
            rmsLevel = 0
        }
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        refreshForegroundWakeMonitor()
    }

    func refreshForegroundWakeMonitor() {
        guard state == .idle else { return }
        guard settings.jarvisEnabled, settings.foregroundWakeEnabled else {
            voiceCapture.stopMonitor()
            isWakeMonitorActive = false
            wakeStatusText = ""
            return
        }
        voiceCapture.startMonitor(mode: .wakePhrase(settings.wakePhrase), languageMode: settings.languageMode) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self, self.settings.jarvisEnabled, self.state == .idle else { return }
                if self.pcLink.isConnected {
                    let activeRecently = Date().timeIntervalSince(self.lastTurnDate) <= 30.0
                    let won = await self.pcLink.arbitrateWake(
                        peakRms: max(0.15, self.rmsLevel),
                        screenUnlocked: true,
                        userActiveLast30s: activeRecently
                    )
                    guard won, self.settings.jarvisEnabled, self.state == .idle else { return }
                }
                self.triggerVoiceSession()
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
        guard settings.jarvisEnabled else {
            showToast(Self.masterOffMessage)
            return
        }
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

    func cancelCurrentTurn() {
        instantVoiceCancel(propagateToPc: false)
    }

    func instantVoiceCancel(propagateToPc: Bool = true) {
        cancelRequested = true
        endConversationRequested = false
        activeTurnToken &+= 1
        voiceCapture.stopMonitor()
        voiceCapture.cancelActiveCapture()
        liveClient.stop()
        activeSpeechBridge?.cancel()
        activeSpeechBridge = nil
        activeSpeechSession?.stop()
        activeSpeechSession = nil
        tts.stopAll()
        resolveConfirmation(false)
        activeTask?.cancel()
        activeTask = nil
        rmsLevel = 0
        remoteProgressBanner = ""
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

    // MARK: - Remote Control Mode (v5.3.0)

    nonisolated static func isRemoteSessionExitPhrase(_ text: String) -> Bool {
        let lower = text
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "!", with: "")
            .replacingOccurrences(of: ".", with: "")
            .replacingOccurrences(of: "?", with: "")
            .replacingOccurrences(of: ",", with: " ")
        guard !lower.isEmpty else { return false }
        let triggers: [String] = [
            "stop controlling",
            "switch back",
            "exit remote",
            "leave remote",
            "end remote",
            "back to this device",
            "return to this device",
            "control this device",
            "zurück zu diesem gerät",
            "zurueck zu diesem geraet",
            "fernsteuerung beenden",
            "fernsteuerung stoppen",
            "remote modus beenden",
            "remote beenden"
        ]
        return triggers.contains { (phrase: String) -> Bool in
            lower.contains(phrase)
        }
    }

    func setRemoteControlTarget(deviceId: String?, displayName: String = "") {
        let cleanId = (deviceId ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanId.isEmpty, cleanId != settings.deviceId else {
            clearRemoteControlTarget()
            return
        }
        let cleanName = displayName.trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedName = !cleanName.isEmpty
            ? cleanName
            : (store.getMeshDevice(cleanId)?.displayName ?? cleanId)
        activeRemoteTargetId = cleanId
        activeRemoteTargetName = resolvedName
        activeRemoteTargetDate = Date()
        remoteProgressBanner = ""
    }

    func clearRemoteControlTarget() {
        activeRemoteTargetId = nil
        activeRemoteTargetName = ""
        activeRemoteTargetDate = .distantPast
        remoteProgressBanner = ""
    }

    func activeRemoteTargetIfValid() -> (id: String, name: String)? {
        guard let targetId = activeRemoteTargetId, !targetId.isEmpty else { return nil }
        if Date().timeIntervalSince(activeRemoteTargetDate) > Self.remoteControlIdleTimeoutSec {
            clearRemoteControlTarget()
            showToast("Remote control timed out after 10 min — back to this device.")
            return nil
        }
        let name = activeRemoteTargetName.isEmpty ? targetId : activeRemoteTargetName
        return (targetId, name)
    }

    func handleRemoteSessionTool(action: String, targetDevice: String?) async -> (Bool, String) {
        let norm = action.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        switch norm {
        case "status":
            if let active = activeRemoteTargetIfValid() {
                return (true, "Remote Control Mode is active, targeting '\(active.name)' (\(active.id)).")
            }
            return (true, "Remote Control Mode is off. Commands execute locally on this Apple device.")

        case "stop":
            if let prev = activeRemoteTargetIfValid() {
                clearRemoteControlTarget()
                return (true, "Stopped controlling '\(prev.name)'. Switched back to this Apple device.")
            }
            clearRemoteControlTarget()
            return (true, "Already controlling this Apple device.")

        case "start":
            guard let rawTarget = targetDevice?.trimmingCharacters(in: .whitespacesAndNewlines), !rawTarget.isEmpty else {
                return (false, "Specify 'target_device' to start Remote Control Mode.")
            }
            let selfId = settings.deviceId
            let matches = pcLink.resolveTargetDevices(rawTarget).filter { (dev: MeshDeviceRecord) -> Bool in
                dev.deviceId != selfId
            }
            guard let peer = matches.first else {
                return (false, "No remote mesh device matched '\(rawTarget)'. Use mesh_list_devices to inspect peers.")
            }
            setRemoteControlTarget(deviceId: peer.deviceId, displayName: peer.displayName)
            return (
                true,
                "Remote Control Mode active: now controlling '\(peer.displayName)'. Subsequent voice and text commands will execute directly on '\(peer.displayName)'. Say 'stop controlling' or 'switch back' to return."
            )

        default:
            return (false, "Unsupported remote session action '\(action)'.")
        }
    }

    // MARK: - Universal Remote Tool RPC & 2-Phase Confirmations (v5.3.0)

    nonisolated static func formatLocalTools(
        specs: [ToolSpec],
        deviceName: String,
        platform: String,
        filter: String?
    ) -> (String, [[String: Any]]) {
        let query = (filter ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let filtered: [ToolSpec]
        if query.isEmpty {
            filtered = specs
        } else {
            filtered = specs.filter { (spec: ToolSpec) -> Bool in
                spec.name.lowercased().contains(query) || spec.description.lowercased().contains(query)
            }
        }

        let toolsArr: [[String: Any]] = filtered.map { (spec: ToolSpec) -> [String: Any] in
            let paramsArr: [[String: Any]] = spec.params.map { (p: ToolParamSpec) -> [String: Any] in
                var entry: [String: Any] = [
                    "name": p.name,
                    "type": p.type,
                    "description": p.description,
                    "required": p.required
                ]
                if let enums = p.enumValues {
                    entry["enum"] = enums
                }
                return entry
            }
            return [
                "name": spec.name,
                "description": spec.description,
                "risk_level": spec.riskLevel.rawValue,
                "parameters": paramsArr
            ]
        }

        var lines: [String] = ["\(deviceName) (\(platform)) — \(filtered.count) tool(s):"]
        for spec in filtered {
            let paramSig = spec.params.map { (p: ToolParamSpec) -> String in
                p.required ? "\(p.name)*" : p.name
            }.joined(separator: ", ")
            lines.append("- \(spec.name)(\(paramSig)) [\(spec.riskLevel.rawValue)]: \(spec.description)")
        }
        return (lines.joined(separator: "\n"), toolsArr)
    }

    private func pruneExpiredParkedConfirms() {
        let now = Date()
        parkedRemoteConfirms = parkedRemoteConfirms.filter { (pair: (key: String, value: ParkedRemoteConfirm)) -> Bool in
            now.timeIntervalSince(pair.value.createdAt) <= Self.parkedConfirmTtlSec
        }
    }

    private func hasParkedRemoteConfirmation(_ confirmId: String) -> Bool {
        pruneExpiredParkedConfirms()
        return parkedRemoteConfirms[confirmId] != nil
    }

    private func parkRemoteConfirmation(
        tool: any JarvisTool,
        args: [String: Any],
        summary: String,
        originDeviceId: String
    ) -> String {
        pruneExpiredParkedConfirms()
        let confirmId = "cnf_\(UUID().uuidString.prefix(8))"
        parkedRemoteConfirms[confirmId] = ParkedRemoteConfirm(
            confirmId: confirmId,
            originDeviceId: originDeviceId,
            toolName: tool.spec.name,
            arguments: args,
            summary: summary,
            riskLevel: tool.spec.riskLevel,
            createdAt: Date()
        )
        if !originDeviceId.isEmpty {
            _ = pcLink.sendTargetedConfirmPrompt(
                toDeviceId: originDeviceId,
                confirmId: confirmId,
                toolName: tool.spec.name,
                summary: summary
            )
        }
        let selfName = settings.deviceName.isEmpty
            ? (settings.deviceType == .tablet ? "Apple Tablet" : "Apple Phone")
            : settings.deviceName
        let selfId = settings.deviceId.isEmpty ? selfName : settings.deviceId
        return "CONFIRMATION_REQUIRED [confirm_id=\(confirmId)]: \(selfName) requires authorization to \(summary). Ask the user; if approved call mesh_device_action(target_device='\(selfId)', action='confirm_action', value='\(confirmId):approve') or '\(confirmId):deny'."
    }

    func executeRemoteTool(
        toolName: String,
        arguments: [String: Any],
        originDeviceId: String,
        liveCaller: Bool
    ) async -> (Bool, String, [String: Any]?) {
        guard settings.jarvisEnabled else {
            return (false, Self.masterOffMessage, nil)
        }
        let cleanName = toolName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let tool = registry.tool(named: cleanName) else {
            return (false, "Unknown tool '\(cleanName)' on this Apple device. Call mesh_list_remote_tools to inspect available tools.", nil)
        }

        let (needsConfirm, summary) = tool.requiresConfirmation(args: arguments, safetyMode: settings.safetyMode)
        if needsConfirm {
            if liveCaller {
                let prompt = parkRemoteConfirmation(
                    tool: tool,
                    args: arguments,
                    summary: summary,
                    originDeviceId: originDeviceId
                )
                return (true, prompt, ["confirmation_required": true])
            }
            let prevRelay = isFromPcRelay
            isFromPcRelay = true
            let approved = await requestConfirmation(
                toolName: cleanName,
                summary: summary,
                isRemotePc: false,
                remoteOriginDeviceId: originDeviceId
            )
            isFromPcRelay = prevRelay
            if !approved {
                soundFX.play(.abort)
                store.logAudit(
                    toolName: cleanName,
                    riskLevel: tool.spec.riskLevel,
                    approved: false,
                    success: false,
                    summary: "Remote tool cancelled by user."
                )
                return (false, "Action cancelled by the user.", nil)
            }
        }

        let turnClient = buildGeminiClient()
        let ctx = buildToolRuntimeContext(turnSettings: settings, turnClient: turnClient, isLiveVoice: false)
        soundFX.play(.execute)
        let res = await tool.execute(args: arguments, ctx: ctx)
        store.logAudit(
            toolName: cleanName,
            riskLevel: tool.spec.riskLevel,
            approved: true,
            success: res.success,
            summary: res.message
        )
        return (res.success, res.message, nil)
    }

    func resolveParkedRemoteConfirmation(confirmId: String, approved: Bool) async -> (Bool, String) {
        pruneExpiredParkedConfirms()
        let cleanId = confirmId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let parked = parkedRemoteConfirms.removeValue(forKey: cleanId) else {
            return (false, "No pending confirmation found for '\(cleanId)' (it may have expired or already been resolved).")
        }
        if !approved {
            soundFX.play(.abort)
            store.logAudit(
                toolName: parked.toolName,
                riskLevel: parked.riskLevel,
                approved: false,
                success: false,
                summary: "Remote confirmation denied by user (\(cleanId))."
            )
            return (true, "Denied: '\(parked.toolName)' was cancelled.")
        }
        guard let tool = registry.tool(named: parked.toolName) else {
            return (false, "Tool '\(parked.toolName)' is no longer registered.")
        }
        let turnClient = buildGeminiClient()
        let ctx = buildToolRuntimeContext(turnSettings: settings, turnClient: turnClient, isLiveVoice: false)
        soundFX.play(.execute)
        let res = await tool.execute(args: parked.arguments, ctx: ctx)
        store.logAudit(
            toolName: parked.toolName,
            riskLevel: tool.spec.riskLevel,
            approved: true,
            success: res.success,
            summary: res.message
        )
        return (res.success, res.message)
    }

    func resolveConfirmation(_ approved: Bool) {
        pendingConfirmation = nil
        if let cont = confirmContinuation {
            confirmContinuation = nil
            cont.resume(returning: approved)
        }
    }

    // MARK: - Voice & Text Turns

    func startListening() {
        triggerVoiceSession()
    }

    func triggerVoiceSession() {
        guard settings.jarvisEnabled else {
            showToast(Self.masterOffMessage)
            return
        }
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
        endConversationRequested = false
        voiceCapture.stopMonitor()
        soundFX.play(.wake)
        state = .listening
        caption = "Listening..."

        if activeRemoteTargetIfValid() != nil {
            await runRemoteControlVoiceLoop()
            await finishVoiceLoopUI()
            return
        }

        let geminiApiKey = keychain.getSecret(.geminiApiKey).trimmingCharacters(in: .whitespacesAndNewlines)
        var useLiveMode = settings.provider == .gemini
            && settings.liveVoiceModeEnabled
            && settings.ttsEnabled
            && !geminiApiKey.isEmpty
            && !settings.hasDistinctBilingualVoices

        if useLiveMode {
            var liveTurns = 0
            while !cancelRequested && state != .error && liveTurns < 6 {
                if activeRemoteTargetIfValid() != nil {
                    if liveTurns > 0 && settings.continuousConversation {
                        await runRemoteControlVoiceLoop()
                    }
                    await finishVoiceLoopUI()
                    return
                }
                if liveTurns > 0 {
                    try? await Task.sleep(nanoseconds: 220_000_000)
                    if cancelRequested { break }
                    state = .listening
                    caption = "Listening for follow-up (Gemini Live)..."
                }

                endConversationRequested = false
                let liveResult = await executeLiveVoiceTurn(apiKey: geminiApiKey, isFollowUp: liveTurns > 0)
                if cancelRequested { break }

                if liveResult.succeeded {
                    if !liveResult.emittedAudio {
                        break
                    }
                    liveTurns += 1
                    if endConversationRequested || LanguageDetector.isConversationEndingPhrase(liveResult.inputTranscript) {
                        endConversationRequested = false
                        break
                    }
                    if !settings.continuousConversation {
                        break
                    }
                    if activeRemoteTargetIfValid() != nil {
                        await runRemoteControlVoiceLoop()
                        await finishVoiceLoopUI()
                        return
                    }
                    continue
                }

                // Transparent zero-repeat fallback to Tier 1B when Live fails or ends an empty turn without audio/tool call
                useLiveMode = false
                let capturedText = liveResult.inputTranscript.trimmingCharacters(in: .whitespacesAndNewlines)
                if !capturedText.isEmpty {
                    endConversationRequested = false
                    _ = await executeTurn(userText: capturedText, audioWav: nil, speak: settings.ttsEnabled)
                    if !endConversationRequested {
                        await runTier1BFollowUpLoop(startingTurnCount: liveTurns + 1)
                    }
                    endConversationRequested = false
                    await finishVoiceLoopUI()
                    return
                }
                if let bufferedWav = liveResult.bufferedAudioWav {
                    endConversationRequested = false
                    _ = await executeTurn(userText: "", audioWav: bufferedWav, speak: settings.ttsEnabled)
                    if !endConversationRequested {
                        await runTier1BFollowUpLoop(startingTurnCount: liveTurns + 1)
                    }
                    endConversationRequested = false
                    await finishVoiceLoopUI()
                    return
                }
                break
            }

            if useLiveMode || cancelRequested {
                endConversationRequested = false
                await finishVoiceLoopUI()
                return
            }
        }

        guard let wav = await voiceCapture.captureUtteranceWAV(
            maxDurationSec: 18.0,
            startTimeoutSec: 7.5,
            silenceTailSec: 1.65,
            onRms: { [weak self] lvl in
                Task { @MainActor [weak self] in self?.rmsLevel = lvl }
            }
        ), !cancelRequested else {
            if !cancelRequested && !VoiceCaptureEngine.isMicrophonePermissionGranted() {
                showToast("Enable Microphone access in iOS Settings to speak with J.A.R.V.I.S.")
            }
            state = .idle
            caption = ""
            rmsLevel = 0
            refreshForegroundWakeMonitor()
            return
        }

        endConversationRequested = false
        _ = await executeTurn(userText: "", audioWav: wav, speak: settings.ttsEnabled)
        if !endConversationRequested {
            await runTier1BFollowUpLoop(startingTurnCount: 0)
        }
        endConversationRequested = false
        await finishVoiceLoopUI()
    }

    private func runRemoteControlVoiceLoop() async {
        var turns = 0
        while !cancelRequested && state != .error && turns < 6 {
            guard let remote = activeRemoteTargetIfValid() else { break }
            if turns > 0 {
                try? await Task.sleep(nanoseconds: 280_000_000)
                if cancelRequested { break }
            }
            state = .listening
            caption = turns == 0
                ? "Listening → \(remote.name)..."
                : "Follow-up → \(remote.name)..."
            guard let wav = await voiceCapture.captureUtteranceWAV(
                maxDurationSec: turns == 0 ? 18.0 : 15.0,
                startTimeoutSec: turns == 0 ? 7.5 : 6.0,
                silenceTailSec: turns == 0 ? 1.65 : 1.50,
                onRms: { [weak self] lvl in
                    Task { @MainActor [weak self] in self?.rmsLevel = lvl }
                }
            ), !cancelRequested else {
                if turns == 0 && !cancelRequested && !VoiceCaptureEngine.isMicrophonePermissionGranted() {
                    showToast("Enable Microphone access in iOS Settings to speak with J.A.R.V.I.S.")
                }
                break
            }
            state = .thinking
            caption = "Transcribing for \(remote.name)..."
            let transcript = await buildGeminiClient(thinkingLevelOverride: .minimal)
                .transcribeAudio(wavData: wav, languageMode: settings.languageMode)
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if cancelRequested || transcript.isEmpty {
                break
            }
            endConversationRequested = LanguageDetector.isConversationEndingPhrase(transcript)
            _ = await runTextDirective(transcript, speak: settings.ttsEnabled, fromPcRelay: false)
            turns += 1
            if endConversationRequested || !settings.continuousConversation || activeRemoteTargetIfValid() == nil {
                endConversationRequested = false
                break
            }
        }
    }

    private func runTier1BFollowUpLoop(startingTurnCount: Int) async {
        var turns = startingTurnCount
        while settings.continuousConversation && !cancelRequested && !endConversationRequested && state != .error && turns < 5 {
            try? await Task.sleep(nanoseconds: 280_000_000)
            if cancelRequested || endConversationRequested { break }
            state = .listening
            caption = "Listening for follow-up..."
            guard let followWav = await voiceCapture.captureUtteranceWAV(
                maxDurationSec: 15.0,
                startTimeoutSec: 6.0,
                silenceTailSec: 1.50,
                onRms: { [weak self] lvl in
                    Task { @MainActor [weak self] in self?.rmsLevel = lvl }
                }
            ), !cancelRequested else {
                break
            }
            turns += 1
            endConversationRequested = false
            _ = await executeTurn(userText: "", audioWav: followWav, speak: settings.ttsEnabled)
            if endConversationRequested {
                break
            }
        }
    }

    private func finishVoiceLoopUI() async {
        if state == .error && !cancelRequested {
            try? await Task.sleep(nanoseconds: 2_200_000_000)
        } else if !cancelRequested {
            soundFX.play(.done)
        }
        state = .idle
        caption = ""
        rmsLevel = 0
        refreshForegroundWakeMonitor()
    }

    private func executeLiveVoiceTurn(apiKey: String, isFollowUp: Bool) async -> GeminiLiveTurnResult {
        activeTurnToken &+= 1
        let turnToken = activeTurnToken
        lastTurnDate = Date()
        isLiveTurnActive = true
        defer { isLiveTurnActive = false }

        let devSnap = AppleDeviceTelemetry.snapshot()
        refreshMeshDevices()
        let selfDev = meshDevices.first(where: { $0.deviceId == settings.deviceId })
        let crossDeviceContext: [MeshConversationTurn] = (history.count <= 1 && settings.conversationContinuityEnabled)
            ? pcLink.loadRecentCrossDeviceTurns(withinMinutes: 30.0)
            : []

        let activeDrawingCtx = visualOverlayStore.activeDrawingContextSummary(canvasStore: imageCanvasStore)
        let livePrompt = JarvisPersona.buildSystemPrompt(
            settings: settings,
            deviceContext: devSnap.summary,
            memories: store.listMemories(),
            protocols: store.listProtocols(),
            pcLinked: registry.isPcLinked,
            hasPendingSharedImage: pendingSharedImage != nil,
            selfDevice: selfDev,
            meshDevices: meshDevices,
            recentCrossDeviceTurns: crossDeviceContext,
            forLiveAudio: true,
            googleConnected: registry.isGoogleWorkspaceConnected,
            spotifyConnected: registry.isSpotifyConnected,
            activeDrawingContext: activeDrawingCtx
        )

        let turnSettings = settings
        let turnClient = buildGeminiClient()
        let ctx = buildToolRuntimeContext(turnSettings: turnSettings, turnClient: turnClient, isLiveVoice: true)
        let activeSpecs = registry.activeSpecs().map { $0.compacted() }
        let linkRef = pcLink!

        let liveVoiceLang: SpokenLanguage = turnSettings.languageMode == .germanOnly ? .german : .english
        let liveVoiceProfile = turnSettings.resolveVoice(for: liveVoiceLang)
        let liveLangCode = liveVoiceLang == .german ? "de-DE" : "en-GB"
        let result = await liveClient.runLiveTurn(
            apiKey: apiKey,
            preferredModel: turnSettings.liveVoiceModel,
            voiceProfile: liveVoiceProfile,
            languageCode: liveLangCode,
            dspEnabled: turnSettings.intercomDspEnabled,
            systemPrompt: livePrompt,
            tools: activeSpecs,
            maxListenSec: isFollowUp ? 15.0 : 18.0,
            startTimeoutSec: isFollowUp ? 6.0 : 7.5,
            silenceTailSec: isFollowUp ? 1.50 : 1.65,
            onStateChange: { [weak self] newState, newCaption in
                Task { @MainActor [weak self] in
                    guard let self, self.activeTurnToken == turnToken, !self.cancelRequested else { return }
                    self.state = newState
                    if !newCaption.isEmpty {
                        self.caption = newCaption
                    }
                }
            },
            onRms: { [weak self] lvl in
                Task { @MainActor [weak self] in
                    guard let self, self.activeTurnToken == turnToken, !self.cancelRequested else { return }
                    self.rmsLevel = lvl
                }
            },
            onOutputTranscript: { [weak self] text in
                Task { @MainActor [weak self] in
                    guard let self, self.activeTurnToken == turnToken, !self.cancelRequested else { return }
                    if !text.isEmpty {
                        self.caption = text
                    }
                }
            },
            onToolCalls: { [weak self] calls in
                guard let self else {
                    return calls.map { (tc: ToolCallItem) -> (id: String, name: String, result: String) in
                        (id: tc.id, name: tc.name, result: "Orchestrator unavailable.")
                    }
                }
                return await self.executeLiveToolCalls(calls, ctx: ctx)
            }
        )

        if !liveClient.lastEngineSummary.isEmpty {
            voiceEngineStatus = liveClient.lastEngineSummary
            voiceEngineError = liveClient.lastDiagnosticError
        }

        if result.succeeded && !cancelRequested {
            if !result.inputTranscript.isEmpty {
                messages.append(ChatMessage(isUser: true, text: result.inputTranscript))
                if turnSettings.conversationContinuityEnabled {
                    linkRef.publishConversationTurn(role: "user", text: result.inputTranscript)
                }
            }
            if !result.outputTranscript.isEmpty {
                latestAssistantReplyBox.set(result.outputTranscript)
                messages.append(ChatMessage(isUser: false, text: result.outputTranscript))
                if turnSettings.conversationContinuityEnabled {
                    linkRef.publishConversationTurn(role: "assistant", text: result.outputTranscript)
                }
            }
            if messages.count > 40 {
                messages.removeFirst(messages.count - 40)
            }
        }
        return result
    }

    private func executeLiveToolCalls(
        _ calls: [ToolCallItem],
        ctx: ToolRuntimeContext
    ) async -> [(id: String, name: String, result: String)] {
        var responses: [(id: String, name: String, result: String)] = []
        for tc in calls {
            if cancelRequested {
                responses.append((id: tc.id, name: tc.name, result: "Action cancelled by the user."))
                continue
            }
            guard let tool = registry.tool(named: tc.name) else {
                responses.append((id: tc.id, name: tc.name, result: "Unknown tool '\(tc.name)'."))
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
                responses.append((id: tc.id, name: tc.name, result: "Action cancelled by the user."))
                continue
            }
            soundFX.play(.execute)
            state = .executing
            caption = tc.name
            let res = await tool.execute(args: args, ctx: ctx)
            store.logAudit(toolName: tc.name, riskLevel: tool.spec.riskLevel, approved: true, success: res.success, summary: res.message)
            responses.append((id: tc.id, name: tc.name, result: res.message))
            state = .thinking
            caption = "Analyzing..."
        }
        return responses
    }

    private func buildToolRuntimeContext(
        turnSettings: JarvisSettings,
        turnClient: GeminiClient,
        isLiveVoice: Bool = false
    ) -> ToolRuntimeContext {
        let turnImage = pendingSharedImage
        let linkRef = pcLink!
        let turnPcUrl = linkRef.activeBaseUrl()
        let endFlag = endConversationFlag
        let replyBox = latestAssistantReplyBox
        return ToolRuntimeContext(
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
            },
            meshRelayHandler: { [weak self] target, action, payload in
                let result = await linkRef.relayToDevice(target: target, action: action, payload: payload)
                await MainActor.run { [weak self] in
                    guard let self else { return }
                    self.remoteProgressBanner = ""
                    if action == "confirm_action", self.pendingConfirmation != nil {
                        self.pendingConfirmation = nil
                    }
                }
                return result
            },
            meshRenameHandler: { [weak self] target, newName, newType in
                let result = await linkRef.renameDevice(target: target, newName: newName, newType: newType)
                await MainActor.run { [weak self] in
                    self?.refreshMeshDevices()
                }
                return result
            },
            onlineDeviceIdsProvider: {
                linkRef.onlineDeviceIds()
            },
            intercomHandler: { target, message in
                await linkRef.sendIntercom(target: target, message: message)
            },
            mediaHandoffHandler: { target, url, pauseLocal in
                await linkRef.handoffMedia(target: target, url: url, pauseLocal: pauseLocal)
            },
            beamImageHandler: { target, filename in
                guard let imgBytes = turnImage else {
                    return (false, "No photo or screenshot is loaded yet. Attach an image or run the Screenshot Shortcut first.")
                }
                return await linkRef.beamFileToDevice(
                    target: target,
                    filename: filename,
                    mimeType: "image/jpeg",
                    bytes: imgBytes
                )
            },
            isLiveVoice: isLiveVoice,
            remoteSessionHandler: { [weak self] action, target in
                guard let self else { return (false, "Orchestrator unavailable.") }
                return await self.handleRemoteSessionTool(action: action, targetDevice: target)
            },
            onEndConversationRequested: {
                endFlag.set(true)
            },
            lastAssistantReplyProvider: {
                replyBox.get()
            },
            imageCanvasStore: imageCanvasStore,
            webAppStore: webAppStore,
            meshPriorityHandler: { [weak self] action, target, category in
                let result = linkRef.handlePriorityCommand(action: action, targetDevice: target, category: category)
                await MainActor.run { [weak self] in
                    self?.refreshMeshDevices()
                }
                return result
            }
        )
    }

    @discardableResult
    func runTextDirective(
        _ text: String,
        speak: Bool = true,
        fromPcRelay: Bool = false,
        originDeviceId: String = "",
        relayRequestId: String = "",
        resetRemoteSession: Bool = false,
        remoteLiveCaller: Bool = false
    ) async -> String {
        guard settings.jarvisEnabled else {
            if !fromPcRelay {
                showToast(Self.masterOffMessage)
            }
            return Self.masterOffMessage
        }
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return "" }

        if fromPcRelay && resetRemoteSession {
            let originKey = originDeviceId.isEmpty ? "_default_remote" : originDeviceId
            remoteSessions.removeValue(forKey: originKey)
        }

        // Remote Control Mode proxy for local typed/voice directives
        if !fromPcRelay, let remote = activeRemoteTargetIfValid() {
            if Self.isRemoteSessionExitPhrase(clean) {
                clearRemoteControlTarget()
                let lang = LanguageDetector.detect(text: clean, mode: settings.languageMode)
                let title = settings.userTitle.isEmpty ? "Sir" : settings.userTitle
                let exitReply = lang == .german
                    ? "Fernsteuerung beendet. Ich bin wieder auf diesem Gerät aktiv, \(title)."
                    : "Remote control ended. Back on this device, \(title)."
                messages.append(ChatMessage(isUser: true, text: clean))
                messages.append(ChatMessage(isUser: false, text: exitReply))
                if messages.count > 40 { messages.removeFirst(messages.count - 40) }
                if speak && settings.ttsEnabled {
                    voiceCapture.stopMonitor()
                    state = .speaking
                    caption = exitReply
                    await tts.speak(
                        text: exitReply,
                        apiKey: keychain.getSecret(.geminiApiKey),
                        neuralEnabled: settings.neuralJarvisVoice,
                        voiceProfile: settings.resolveVoice(for: lang),
                        language: lang,
                        dspEnabled: settings.intercomDspEnabled,
                        onRms: { [weak self] lvl in
                            Task { @MainActor [weak self] in self?.rmsLevel = lvl }
                        }
                    )
                    state = .idle
                    caption = ""
                    rmsLevel = 0
                    refreshForegroundWakeMonitor()
                }
                return exitReply
            }

            activeRemoteTargetDate = Date()
            voiceCapture.stopMonitor()
            cancelRequested = false
            state = .executing
            remoteProgressBanner = "\(remote.name): Sending directive..."
            caption = remoteProgressBanner
            armCancelMonitorForActiveTurn()
            messages.append(ChatMessage(isUser: true, text: clean))
            if messages.count > 40 { messages.removeFirst(messages.count - 40) }

            defer {
                voiceCapture.stopMonitor()
                remoteProgressBanner = ""
                state = .idle
                caption = ""
                rmsLevel = 0
                refreshForegroundWakeMonitor()
            }

            let (ok, rawReply) = await pcLink.relayToDevice(
                target: remote.id,
                action: "run_directive",
                payload: ["directive": clean, "value": clean, "live_caller": false]
            )
            remoteProgressBanner = ""
            if cancelRequested { return "Cancelled." }

            let parsed = LanguageDetector.parseAndStripTag(rawReply)
            let sanitized = SentenceChunker.sanitizeForSpeech(parsed.cleanedText)
            let finalReply = ok
                ? (sanitized.isEmpty ? "Completed on \(remote.name)." : sanitized)
                : "[\(remote.name)] \(sanitized.isEmpty ? "Remote directive failed." : sanitized)"
            latestAssistantReplyBox.set(finalReply)
            messages.append(ChatMessage(isUser: false, text: finalReply))
            if messages.count > 40 { messages.removeFirst(messages.count - 40) }

            if speak && settings.ttsEnabled && !finalReply.isEmpty {
                voiceCapture.stopMonitor()
                state = .speaking
                caption = finalReply
                let replyLang = parsed.language ?? LanguageDetector.detect(text: finalReply, mode: settings.languageMode)
                await tts.speak(
                    text: finalReply,
                    apiKey: keychain.getSecret(.geminiApiKey),
                    neuralEnabled: settings.neuralJarvisVoice,
                    voiceProfile: settings.resolveVoice(for: replyLang),
                    language: replyLang,
                    dspEnabled: settings.intercomDspEnabled,
                    onRms: { [weak self] lvl in
                        Task { @MainActor [weak self] in self?.rmsLevel = lvl }
                    }
                )
                if !tts.lastEngineSummary.isEmpty {
                    voiceEngineStatus = tts.lastEngineSummary
                    voiceEngineError = tts.lastDiagnosticError
                }
            }
            return finalReply
        }

        let lowered = clean.lowercased()
        let matchesProtocol = store.listProtocols().contains { !$0.triggerPhrase.isEmpty && lowered.contains($0.triggerPhrase.lowercased()) }
        let skipReflexForComplexRemote = fromPcRelay && (clean.contains(",") || clean.contains(";") || clean.count > 42)
        if !matchesProtocol && !skipReflexForComplexRemote, let reflex = LocalReflexRouter.tryHandleLive(text: clean, settings: settings) {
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
            latestAssistantReplyBox.set(reflex.reply)
            messages.append(ChatMessage(isUser: true, text: clean))
            messages.append(ChatMessage(isUser: false, text: reflex.reply))
            if messages.count > 40 { messages.removeFirst(messages.count - 40) }
            if settings.conversationContinuityEnabled {
                pcLink.publishConversationTurn(role: "user", text: clean)
                pcLink.publishConversationTurn(role: "assistant", text: reflex.reply)
            }
            if speak && settings.ttsEnabled {
                state = .speaking
                caption = reflex.reply
                await tts.speak(
                    text: reflex.reply,
                    apiKey: keychain.getSecret(.geminiApiKey),
                    neuralEnabled: settings.neuralJarvisVoice,
                    voiceProfile: settings.resolveVoice(for: reflex.language),
                    language: reflex.language,
                    dspEnabled: settings.intercomDspEnabled,
                    onRms: { [weak self] lvl in
                        Task { @MainActor [weak self] in self?.rmsLevel = lvl }
                    }
                )
                if !tts.lastEngineSummary.isEmpty {
                    voiceEngineStatus = tts.lastEngineSummary
                    voiceEngineError = tts.lastDiagnosticError
                }
            }
            return reflex.reply
        }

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
        return await executeTurn(
            userText: clean,
            audioWav: nil,
            speak: speak,
            originDeviceId: originDeviceId,
            relayRequestId: relayRequestId,
            resetRemoteSession: resetRemoteSession,
            remoteLiveCaller: remoteLiveCaller
        )
    }

    /// Returns `(modelOverride, thinkingOverride)` when a turn should route to a higher tier
    /// via `ModelRouter` (`FAST`, `DEEP` `gemini-4-neon`, or `FRONTIER` `gemini-4-carbon`),
    /// or upgrade Flash-Lite -> `gemini-4-hydrogen` (`LOW`) for inbound mesh directives.
    /// Never routes to deprecated `gemini-4-argon` (HTTP 404).
    nonisolated static func resolvedTurnModelOverride(
        text: String,
        settings: JarvisSettings,
        isRemoteDirective: Bool
    ) -> (model: String, thinking: ThinkingLevel)? {
        guard settings.provider == .gemini else { return nil }
        let decision = ModelRouter.route(text: text, settings: settings, taskKind: .chat)
        let active = settings.geminiModel.trimmingCharacters(in: .whitespacesAndNewlines)
        let sanitizedActive = ModelRouter.sanitizeModel(active, fallback: GeminiModel.hydrogen.rawValue)

        if decision.tier == .frontier {
            if sanitizedActive != decision.model {
                return (decision.model, decision.thinkingLevel)
            }
            return nil
        }
        if decision.tier == .deep {
            if sanitizedActive != decision.model && sanitizedActive != GeminiModel.carbon.rawValue {
                return (decision.model, decision.thinkingLevel)
            }
            return nil
        }
        if isRemoteDirective && sanitizedActive.lowercased().contains("flash-lite") {
            return (GeminiModel.hydrogen.rawValue, .low)
        }
        if sanitizedActive != active {
            return (sanitizedActive, decision.thinkingLevel)
        }
        return nil
    }

    nonisolated static func shouldEscalateToStrongModel(text: String, settings: JarvisSettings) -> Bool {
        guard settings.autoEscalateStrongModel, settings.provider == .gemini else { return false }
        let active = settings.geminiModel.trimmingCharacters(in: .whitespacesAndNewlines)
        let decision = ModelRouter.route(text: text, settings: settings, taskKind: .chat)
        guard decision.tier != .fast else { return false }
        if active == decision.model || active == GeminiModel.carbon.rawValue {
            return false
        }
        return true
    }

    /// Slices rolling turn history to at most `maxCount` messages and advances past any leading
    /// `.assistant` or `.tool` turns so index `0` is ALWAYS a `.user` message.
    nonisolated static func trimHistoryCleanly(_ msgs: [LlmTurnMessage], maxCount: Int = 16) -> [LlmTurnMessage] {
        guard maxCount > 0, !msgs.isEmpty else { return [] }
        var start = max(0, msgs.count - maxCount)
        while start < msgs.count && msgs[start].role != .user {
            start += 1
        }
        guard start < msgs.count else { return [] }
        return Array(msgs[start...])
    }

    private func buildGeminiClient(
        modelOverride: String? = nil,
        thinkingLevelOverride: ThinkingLevel? = nil
    ) -> GeminiClient {
        switch settings.provider {
        case .gemini:
            let resolvedModel = ModelRouter.sanitizeModel(
                modelOverride ?? settings.geminiModel,
                fallback: GeminiModel.hydrogen.rawValue
            )
            return GeminiClient(
                provider: .gemini,
                apiKey: keychain.getSecret(.geminiApiKey),
                model: resolvedModel,
                thinkingLevel: thinkingLevelOverride ?? settings.thinkingLevel
            )
        case .openAiCompatible:
            return GeminiClient(
                provider: .openAiCompatible,
                apiKey: keychain.getSecret(.openAiApiKey),
                model: settings.openAiModel,
                openAiBaseUrl: settings.openAiBaseUrl
            )
        }
    }

    private func armCancelMonitorForActiveTurn() {
        guard !cancelRequested else { return }
        voiceCapture.startMonitor(mode: .cancelKillSwitch, languageMode: settings.languageMode) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.instantVoiceCancel(propagateToPc: true)
            }
        }
    }

    private func executeTurn(
        userText: String,
        audioWav: Data?,
        speak: Bool,
        originDeviceId: String = "",
        relayRequestId: String = "",
        resetRemoteSession: Bool = false,
        remoteLiveCaller: Bool = false
    ) async -> String {
        activeTurnToken &+= 1
        let turnToken = activeTurnToken
        if !userText.isEmpty && LanguageDetector.isConversationEndingPhrase(userText) {
            endConversationRequested = true
        }

        state = .thinking
        caption = userText.isEmpty ? "Processing..." : userText

        // Arm instant voice cancel kill-switch during THINKING & EXECUTING; paused automatically
        // right before neural TTS playback starts so AVAudioEngine never suffers session churn.
        armCancelMonitorForActiveTurn()

        if !isFromPcRelay {
            if Date().timeIntervalSince(lastTurnDate) > 180 {
                history.removeAll()
            }
            lastTurnDate = Date()
        }

        var effectiveText = userText
        if !effectiveText.isEmpty {
            let lowered = effectiveText.lowercased()
            if let proto = store.listProtocols().first(where: { !$0.triggerPhrase.isEmpty && lowered.contains($0.triggerPhrase) }) {
                effectiveText = "Execute Voice Protocol '\(proto.name)': \(proto.commandPrompt)\n(Original request: \(userText))"
            }
        }

        let userMsg: LlmTurnMessage
        if let wav = audioWav {
            let audioPrompt: String
            switch settings.languageMode {
            case .bilingualEnDe:
                audioPrompt = "Listen carefully to the user's spoken request in this audio (English or German). Execute any needed tools or reply concisely in the exact language spoken. Start your final spoken reply with [DE] or [EN]."
            case .germanOnly:
                audioPrompt = "Höre dir die gesprochene Anfrage aufmerksam an. Führe nötige Tools aus oder antworte präzise auf kultiviertem Deutsch."
            case .englishOnly:
                audioPrompt = "Listen carefully to the user's spoken request in this audio. Execute any needed tools or reply concisely in refined British English."
            }
            userMsg = LlmTurnMessage(
                role: .user,
                content: audioPrompt,
                audioWav: wav,
                imageJpeg: pendingSharedImage
            )
        } else {
            userMsg = LlmTurnMessage(role: .user, content: effectiveText, imageJpeg: pendingSharedImage)
        }
        let isRemoteDirective = isFromPcRelay && (audioWav == nil)
        let remoteOriginKey = originDeviceId.isEmpty ? "_default_remote" : originDeviceId
        var turnMessages: [LlmTurnMessage]
        if isRemoteDirective {
            // Stateful per-origin rolling remote session (300s TTL, max 12 messages), strictly isolated from local history
            let now = Date()
            remoteSessions = remoteSessions.filter { (pair: (key: String, value: RemoteSessionEntry)) -> Bool in
                now.timeIntervalSince(pair.value.updatedAt) <= Self.remoteSessionTtlSec
            }
            if resetRemoteSession {
                remoteSessions.removeValue(forKey: remoteOriginKey)
            }
            var sessionMsgs = remoteSessions[remoteOriginKey]?.messages ?? []
            sessionMsgs.append(userMsg)
            turnMessages = Self.trimHistoryCleanly(sessionMsgs, maxCount: Self.remoteSessionMaxMessages)
        } else {
            history.append(userMsg)
            history = Self.trimHistoryCleanly(history, maxCount: 16)
            turnMessages = history
        }

        let devSnap = AppleDeviceTelemetry.snapshot()
        refreshMeshDevices()
        let selfDev = meshDevices.first(where: { $0.deviceId == settings.deviceId })
        let crossDeviceContext: [MeshConversationTurn] = (turnMessages.count <= 1 && settings.conversationContinuityEnabled)
            ? pcLink.loadRecentCrossDeviceTurns(withinMinutes: 30.0)
            : []
        let activeDrawingCtx = visualOverlayStore.activeDrawingContextSummary(canvasStore: imageCanvasStore)
        let systemPrompt = JarvisPersona.buildSystemPrompt(
            settings: settings,
            deviceContext: devSnap.summary,
            memories: store.listMemories(),
            protocols: store.listProtocols(),
            pcLinked: registry.isPcLinked,
            hasPendingSharedImage: pendingSharedImage != nil,
            selfDevice: selfDev,
            meshDevices: meshDevices,
            recentCrossDeviceTurns: crossDeviceContext,
            googleConnected: registry.isGoogleWorkspaceConnected,
            spotifyConnected: registry.isSpotifyConnected,
            activeDrawingContext: activeDrawingCtx
        )
        let specs = registry.activeSpecs().map { $0.compacted() }
        let turnSettings = settings
        let modelOverride = (audioWav == nil)
            ? Self.resolvedTurnModelOverride(text: effectiveText, settings: turnSettings, isRemoteDirective: isRemoteDirective)
            : nil
        let turnClient = modelOverride != nil
            ? buildGeminiClient(modelOverride: modelOverride!.model, thinkingLevelOverride: modelOverride!.thinking)
            : buildGeminiClient()
        let linkRef = pcLink!
        let ctx = buildToolRuntimeContext(turnSettings: turnSettings, turnClient: turnClient, isLiveVoice: false)

        let initialTypedLanguage: SpokenLanguage?
        if audioWav == nil && !userText.isEmpty {
            let asEnFallback = LanguageDetector.detect(text: userText, mode: turnSettings.languageMode, fallback: .english)
            let asDeFallback = LanguageDetector.detect(text: userText, mode: turnSettings.languageMode, fallback: .german)
            initialTypedLanguage = (asEnFallback == asDeFallback) ? asEnFallback : nil
        } else {
            initialTypedLanguage = nil
        }

        let shouldSpeak = speak && turnSettings.ttsEnabled
        let speechBridge = TurnSpeechBridge(
            speak: shouldSpeak,
            apiKey: keychain.getSecret(.geminiApiKey),
            neuralEnabled: turnSettings.neuralJarvisVoice,
            voiceProfileEn: turnSettings.voiceProfileEn,
            voiceProfileDe: turnSettings.voiceProfileDe,
            languageMode: turnSettings.languageMode,
            initialLanguage: initialTypedLanguage,
            dspEnabled: turnSettings.intercomDspEnabled,
            tts: tts,
            voiceCapture: voiceCapture,
            onSpeakingStarted: { [weak self] session, text in
                Task { @MainActor [weak self] in
                    guard let self, self.activeTurnToken == turnToken, !self.cancelRequested else { return }
                    self.activeSpeechSession = session
                    self.state = .speaking
                    if !text.isEmpty {
                        self.caption = text
                    }
                }
            },
            onCaptionUpdate: { [weak self] text in
                Task { @MainActor [weak self] in
                    guard let self, self.activeTurnToken == turnToken, !self.cancelRequested else { return }
                    if !text.isEmpty {
                        self.caption = text
                    }
                }
            },
            onRms: { [weak self] lvl in
                Task { @MainActor [weak self] in
                    guard let self, self.activeTurnToken == turnToken, !self.cancelRequested else { return }
                    self.rmsLevel = lvl
                }
            }
        )
        activeSpeechBridge = speechBridge

        defer {
            voiceCapture.stopMonitor()
            if activeSpeechBridge === speechBridge {
                activeSpeechBridge = nil
            }
            activeSpeechSession = nil
            rmsLevel = 0
            if !tts.lastEngineSummary.isEmpty {
                voiceEngineStatus = tts.lastEngineSummary
                voiceEngineError = tts.lastDiagnosticError
            }
        }

        let llm = turnClient
        var finalReply = ""
        var rawFinalReply = ""
        var encounteredError = false
        var executedTraces: [String] = []

        let maxSteps = min(50, max(2, settings.maxAgentSteps))
        var appendedAssistantThisTurn = false
        do {
            for stepNumber in 1...maxSteps {
                if cancelRequested {
                    speechBridge.cancel()
                    if !isRemoteDirective && !appendedAssistantThisTurn,
                       let last = history.last, last.role == .user {
                        history.removeLast()
                    }
                    return "Cancelled."
                }
                let resp = try await llm.completeStreaming(
                    systemPrompt: systemPrompt,
                    messages: turnMessages,
                    tools: specs,
                    onTextDelta: { delta in
                        speechBridge.pushDelta(delta)
                    }
                )

                // Strip heavy inline audio/image from prior turn once consumed, preserving a strict
                // bilingual language lock so English tool outputs never flip a German voice turn.
                if !turnMessages.isEmpty {
                    let lastIdx = turnMessages.count - 1
                    if turnMessages[lastIdx].audioWav != nil {
                        turnMessages[lastIdx].audioWav = nil
                        turnMessages[lastIdx].content = "[User spoke a voice command — reply strictly in the EXACT same language they spoke, ignoring English tool outputs]"
                    }
                    turnMessages[lastIdx].imageJpeg = nil
                }

                turnMessages.append(LlmTurnMessage(
                    role: .assistant,
                    content: resp.text,
                    toolCalls: resp.toolCalls,
                    rawGeminiParts: resp.rawGeminiParts
                ))
                appendedAssistantThisTurn = true

                if resp.toolCalls.isEmpty {
                    rawFinalReply = resp.text
                    let parsed = LanguageDetector.parseAndStripTag(resp.text)
                    finalReply = SentenceChunker.sanitizeForSpeech(parsed.cleanedText)
                    break
                }

                // If any preamble text streamed before tool calls, finish/reset cleanly before executing tools
                await speechBridge.resetBeforeToolStep()
                armCancelMonitorForActiveTurn()

                for tc in resp.toolCalls {
                    if cancelRequested {
                        speechBridge.cancel()
                        return "Cancelled."
                    }
                    guard let tool = registry.tool(named: tc.name) else {
                        turnMessages.append(LlmTurnMessage(role: .tool, content: "Unknown tool '\(tc.name)'.", toolName: tc.name, toolCallId: tc.id))
                        continue
                    }
                    if isRemoteDirective && !originDeviceId.isEmpty && !relayRequestId.isEmpty {
                        linkRef.sendRelayProgress(
                            toDeviceId: originDeviceId,
                            requestId: relayRequestId,
                            step: stepNumber,
                            maxSteps: maxSteps,
                            tool: tc.name,
                            detail: "Running \(tc.name)..."
                        )
                    }
                    let args = tc.decodedArguments()
                    let (needsConfirm, summary) = tool.requiresConfirmation(args: args, safetyMode: settings.safetyMode)
                    var approved = true
                    if needsConfirm {
                        if isRemoteDirective && remoteLiveCaller {
                            let parkedPrompt = parkRemoteConfirmation(
                                tool: tool,
                                args: args,
                                summary: summary,
                                originDeviceId: originDeviceId
                            )
                            turnMessages.append(LlmTurnMessage(role: .tool, content: parkedPrompt, toolName: tc.name, toolCallId: tc.id))
                            remoteSessions[remoteOriginKey] = RemoteSessionEntry(
                                updatedAt: Date(),
                                messages: Self.trimHistoryCleanly(turnMessages, maxCount: Self.remoteSessionMaxMessages)
                            )
                            speechBridge.cancel()
                            return parkedPrompt
                        }
                        approved = await requestConfirmation(
                            toolName: tc.name,
                            summary: summary,
                            isRemotePc: false,
                            remoteOriginDeviceId: originDeviceId
                        )
                        if approved && !cancelRequested {
                            armCancelMonitorForActiveTurn()
                        }
                    }
                    if !approved {
                        soundFX.play(.abort)
                        store.logAudit(toolName: tc.name, riskLevel: tool.spec.riskLevel, approved: false, success: false, summary: "Cancelled by user.")
                        turnMessages.append(LlmTurnMessage(role: .tool, content: "Action cancelled by the user.", toolName: tc.name, toolCallId: tc.id))
                        continue
                    }

                    soundFX.play(.execute)
                    state = .executing
                    caption = tc.name
                    let res = await tool.execute(args: args, ctx: ctx)
                    store.logAudit(toolName: tc.name, riskLevel: tool.spec.riskLevel, approved: true, success: res.success, summary: res.message)
                    executedTraces.append("\(tc.name): \(String(res.message.prefix(90)))")
                    turnMessages.append(LlmTurnMessage(role: .tool, content: res.message, toolName: tc.name, toolCallId: tc.id))
                    state = .thinking
                    caption = "Analyzing..."
                }
            }
            if isRemoteDirective {
                remoteSessions[remoteOriginKey] = RemoteSessionEntry(
                    updatedAt: Date(),
                    messages: Self.trimHistoryCleanly(turnMessages, maxCount: Self.remoteSessionMaxMessages)
                )
            } else {
                history = Self.trimHistoryCleanly(turnMessages, maxCount: 16)
            }
            if finalReply.isEmpty && !executedTraces.isEmpty {
                finalReply = "Completed steps: " + executedTraces.suffix(3).joined(separator: "; ")
            }
        } catch {
            speechBridge.cancel()
            if !isRemoteDirective && !appendedAssistantThisTurn,
               let last = history.last, last.role == .user {
                history.removeLast()
            }
            if !cancelRequested {
                encounteredError = true
                finalReply = "Error: \(error.localizedDescription)"
                state = .error
                caption = finalReply
                soundFX.play(.abort)
            }
        }

        if !finalReply.isEmpty && !cancelRequested {
            if !encounteredError {
                latestAssistantReplyBox.set(finalReply)
            }
            messages.append(ChatMessage(isUser: false, text: finalReply))
            if messages.count > 40 { messages.removeFirst(messages.count - 40) }
            if !encounteredError && turnSettings.conversationContinuityEnabled {
                if !userText.isEmpty {
                    linkRef.publishConversationTurn(role: "user", text: userText)
                }
                linkRef.publishConversationTurn(role: "assistant", text: finalReply)
            }
            if !encounteredError && shouldSpeak {
                speechBridge.flushFinal(fallbackText: rawFinalReply.isEmpty ? finalReply : rawFinalReply)
                await speechBridge.finish()
            } else {
                speechBridge.cancel()
            }
        } else {
            speechBridge.cancel()
        }
        return finalReply
    }

    // MARK: - Hard Safety Rails (Local + Cross-Device Confirmation)

    private func requestConfirmation(
        toolName: String,
        summary: String,
        isRemotePc: Bool,
        remoteDeviceName: String = "",
        remoteOriginDeviceId: String = ""
    ) async -> Bool {
        let cid = "ios_cnf_\(UUID().uuidString.prefix(8))"
        if isFromPcRelay && pcLink.tryForwardConfirmationToPc(
            confirmId: cid,
            toolName: toolName,
            summary: summary,
            toDeviceId: remoteOriginDeviceId.isEmpty ? nil : remoteOriginDeviceId
        ) {
            return await waitForConfirmDecision(timeoutSec: 24.0)
        }

        // Pause cancel monitor so neural TTS confirmation prompt plays cleanly with zero audio-engine fighting
        voiceCapture.stopMonitor()
        soundFX.play(.authAlert)
        state = .awaitingAuth
        caption = summary
        pendingConfirmation = PendingConfirmation(
            id: cid,
            toolName: toolName,
            summary: summary,
            isRemotePc: isRemotePc,
            remoteDeviceName: remoteDeviceName
        )

        let lang = activeSpeechBridge?.resolvedLanguage ?? LanguageDetector.detect(text: summary, mode: settings.languageMode)
        if settings.ttsEnabled {
            let prefixDe = !remoteDeviceName.isEmpty ? "\(remoteDeviceName)-" : (isRemotePc ? "Remote-" : "")
            let prefixEn = !remoteDeviceName.isEmpty ? "\(remoteDeviceName) " : (isRemotePc ? "Remote " : "")
            let prompt = lang == .german
                ? "\(prefixDe)Bestätigung erforderlich: \(summary). Soll ich fortfahren?"
                : "\(prefixEn)Authorization required: \(summary). Shall I proceed?"
            await tts.speak(
                text: prompt,
                apiKey: keychain.getSecret(.geminiApiKey),
                neuralEnabled: settings.neuralJarvisVoice,
                voiceProfile: settings.resolveVoice(for: lang),
                language: lang,
                dspEnabled: settings.intercomDspEnabled,
                onRms: { [weak self] lvl in
                    Task { @MainActor [weak self] in self?.rmsLevel = lvl }
                }
            )
            if !tts.lastEngineSummary.isEmpty {
                voiceEngineStatus = tts.lastEngineSummary
                voiceEngineError = tts.lastDiagnosticError
            }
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

    private func promptRemotePcConfirmation(
        toolName: String,
        summary: String,
        remoteDeviceName: String = ""
    ) async -> Bool {
        if isLiveTurnActive {
            // During Gemini Live audio, avoid colliding with the live mic/speaker engine:
            // show the 1-tap Approve/Deny card directly while Gemini Live also handles spoken approval.
            let cid = "rem_cnf_\(UUID().uuidString.prefix(8))"
            soundFX.play(.authAlert)
            pendingConfirmation = PendingConfirmation(
                id: cid,
                toolName: toolName,
                summary: summary,
                isRemotePc: true,
                remoteDeviceName: remoteDeviceName
            )
            let approved = await waitForConfirmDecision(timeoutSec: 24.0)
            pendingConfirmation = nil
            return approved
        }
        let prevState = state
        let approved = await requestConfirmation(
            toolName: toolName,
            summary: summary,
            isRemotePc: true,
            remoteDeviceName: remoteDeviceName
        )
        if prevState == .idle {
            state = .idle
            caption = ""
            refreshForegroundWakeMonitor()
        } else {
            state = prevState
        }
        return approved
    }

    private func waitForConfirmDecision(timeoutSec: Double) async -> Bool {
        if let stale = confirmContinuation {
            confirmContinuation = nil
            stale.resume(returning: false)
        }
        let expectedId = pendingConfirmation?.id
        return await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
            confirmContinuation = cont
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: UInt64(timeoutSec * 1_000_000_000))
                guard let self else { return }
                if expectedId == nil || self.pendingConfirmation?.id == expectedId {
                    self.resolveConfirmation(false)
                }
            }
        }
    }
}
