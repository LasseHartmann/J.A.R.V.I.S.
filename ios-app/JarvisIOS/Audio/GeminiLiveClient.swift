import AVFoundation
import Foundation

/// Parsed inbound server events from Gemini Live `BidiGenerateContent` WebSocket frames.
enum GeminiLiveServerEvent: Sendable {
    case setupComplete
    case audioChunk(DecodedAudioChunk)
    case inputTranscript(String)
    case outputTranscript(String)
    case textChunk(String)
    case toolCalls([ToolCallItem])
    case interrupted
    case turnComplete
    case usageMetadata(ExtractedTokenUsage)
    case error(String)
    case unknown
}

/// Outcome returned by a single on-demand Gemini Live voice session turn.
/// When `succeeded == false && !emittedAudio`, `bufferedAudioWav` carries the exact spoken 16 kHz WAV
/// so the orchestrator can transparently fall back to Tier 1B without asking the user to repeat.
struct GeminiLiveTurnResult: Sendable {
    let succeeded: Bool
    let emittedAudio: Bool
    let modelUsed: String?
    let inputTranscript: String
    let outputTranscript: String
    let bufferedAudioWav: Data?
    let failureReason: String
}

/// Native iOS/iPadOS Gemini 4 Live (`~0.39 s` Bidirectional Speech-to-Speech) WebSocket client.
/// Uses 100% native Apple frameworks (`URLSessionWebSocketTask`, `AVAudioEngine`, `StarkVoiceDSP`):
/// - Connects on demand only during active voice turns (0 idle quota)
/// - Model fallback cascade with working-model caching
/// - Streams 16 kHz mono PCM16 mic frames while buffering RAM WAV for zero-repeat Tier 1B fallback
/// - Plays 24 kHz PCM16 neural audio through stateful `StarkVoiceDSP` + instant barge-in
/// - Executes curated core, mesh, and Tier 2 `deep_think_specialist` (`gemini-4-neon`) tool calls
final class GeminiLiveClient: @unchecked Sendable {
    /// Exact model priority cascade matched to Windows (`gemini_live.py`) and Android (`GeminiLiveClient.kt`).
    static let defaultLiveModels: [String] = [
        "gemini-4-live",
        "gemini-3.8-live",
        "gemini-2.5-flash-native-audio-preview-12-2025",
        "gemini-2.5-flash-native-audio-preview-09-2025"
    ]

    /// Curated core + mesh + gestures + Tier 2 `deep_think_specialist` + Google Workspace, Snap & File & Spotify tools (45 tools).
    /// Google & Spotify tools are dynamically gated by `ToolRegistry.activeSpecs()` so disconnected accounts add 0 Live overhead.
    static let curatedLiveToolNames: [String] = [
        "deep_think_specialist",
        "end_conversation",
        "draw_on_screen",
        "add_text_box",
        "project_on_screen",
        "dismiss_visual_overlay",
        "modify_drawing",
        "capture_image_window",
        "edit_image_window",
        "control_image_window",
        "open_web_app_window",
        "control_web_app_window",
        "perform_gesture",
        "take_note",
        "manage_notes",
        "get_calendar_events",
        "create_calendar_event",
        "open_url",
        "navigate_to",
        "play_music",
        "look_with_camera",
        "analyze_shared_image",
        "live_web_answer",
        "get_weather",
        "smart_home_control",
        "remember_fact",
        "schedule_reminder",
        "mesh_list_devices",
        "mesh_device_action",
        "mesh_handoff_media",
        "mesh_remote_tool",
        "mesh_list_remote_tools",
        "mesh_remote_session",
        "google_docs",
        "google_drive",
        "google_gmail",
        "google_calendar",
        "google_sheets",
        "google_slides",
        "google_tasks",
        "google_contacts",
        "google_keep",
        "snap_and_file",
        "spotify_control",
        "spotify_library"
    ]

    private static let liveWsEndpointBase =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    private final class ReceiveRaceBox: @unchecked Sendable {
        private let lock = NSLock()
        private var continuation: CheckedContinuation<[GeminiLiveServerEvent], Error>?

        init(_ continuation: CheckedContinuation<[GeminiLiveServerEvent], Error>) {
            self.continuation = continuation
        }

        func finish(_ result: Result<[GeminiLiveServerEvent], Error>) {
            let cont: CheckedContinuation<[GeminiLiveServerEvent], Error>? = {
                lock.lock()
                defer { lock.unlock() }
                let c = continuation
                continuation = nil
                return c
            }()
            cont?.resume(with: result)
        }
    }

    private final class LiveMicBufferState: @unchecked Sendable {
        private let lock = NSLock()
        var converter: AVAudioConverter
        var pendingChunkSamples: [Int16] = []
        var ramSamples: [Int16] = []
        var speechStarted = false
        var lastVoiceTime = Date()
        let startTime = Date()
        var streamEnded = false
        var modelSpeaking = false
        var pauseMicForTool = false

        init(converter: AVAudioConverter) {
            self.converter = converter
        }

        func withLock<T>(_ body: (LiveMicBufferState) -> T) -> T {
            lock.lock()
            defer { lock.unlock() }
            return body(self)
        }
    }

    private let session: URLSession
    private let stateLock = NSLock()
    private let audioLock = NSLock()

    private var _cachedWorkingModel: String?
    private var _lastEngineSummary: String = ""
    private var _lastDiagnosticError: String = ""
    private var _stopped = false

    private var activeSocket: URLSessionWebSocketTask?
    private var activeMicContinuation: AsyncStream<Data>.Continuation?
    private var activeMicEngine: AVAudioEngine?
    private var activeSendTask: Task<Void, Never>?

    // Protected by audioLock so scheduleBuffer, barge-in stop, and teardown never race
    private var playbackEngine: AVAudioEngine?
    private var playerNode: AVAudioPlayerNode?
    private var playbackFormat: AVAudioFormat?
    private var playbackSampleRate: Int = 0
    private var dsp: StarkVoiceDSP?
    private var dspRate: Int = 0
    private var estimatedPlaybackEnd: Date = .distantPast
    private var audioStopped = false

    var lastEngineSummary: String {
        withStateLock { _lastEngineSummary }
    }

    var lastDiagnosticError: String {
        withStateLock { _lastDiagnosticError }
    }

    var cachedWorkingModel: String? {
        withStateLock { _cachedWorkingModel }
    }

    init() {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 30
        cfg.timeoutIntervalForResource = 180
        cfg.waitsForConnectivity = false
        self.session = URLSession(configuration: cfg)
    }

    func resetCachedModel() {
        withStateLock { _cachedWorkingModel = nil }
    }

    func orderedModels(preferred: String? = nil) -> [String] {
        let cached = withStateLock { _cachedWorkingModel }
        var list: [String] = []
        if let cached, !cached.isEmpty {
            list.append(cached)
        }
        if let pref = preferred?.trimmingCharacters(in: .whitespacesAndNewlines), !pref.isEmpty {
            let clean = pref.hasPrefix("models/") ? String(pref.dropFirst(7)) : pref
            if !clean.isEmpty && !list.contains(clean) {
                list.append(clean)
            }
        }
        for model in Self.defaultLiveModels where !list.contains(model) {
            list.append(model)
        }
        return list
    }

    /// Immediately cancels active WebSocket, mic capture, and neural audio playback (Cancel kill-switch).
    func stop() {
        let (ws, micCont, micEng, sendT) = withStateLock {
            () -> (URLSessionWebSocketTask?, AsyncStream<Data>.Continuation?, AVAudioEngine?, Task<Void, Never>?) in
            _stopped = true
            let s = activeSocket
            activeSocket = nil
            let mc = activeMicContinuation
            activeMicContinuation = nil
            let me = activeMicEngine
            activeMicEngine = nil
            let st = activeSendTask
            activeSendTask = nil
            return (s, mc, me, st)
        }
        micCont?.finish()
        sendT?.cancel()
        micEng?.inputNode.removeTap(onBus: 0)
        micEng?.stop()
        ws?.cancel(with: .normalClosure, reason: nil)
        tearDownPlayback(markStopped: true)
    }

    // MARK: - Live Voice Turn Lifecycle

    func runLiveTurn(
        apiKey: String,
        preferredModel: String,
        voiceProfile: VoiceProfile,
        languageCode: String = "en-GB",
        dspEnabled: Bool,
        systemPrompt: String,
        tools: [ToolSpec],
        maxListenSec: Double = 18.0,
        startTimeoutSec: Double = 7.5,
        silenceTailSec: Double = 1.65,
        onStateChange: @escaping @Sendable (JarvisState, String) -> Void,
        onRms: @escaping @Sendable (Float) -> Void,
        onOutputTranscript: @escaping @Sendable (String) -> Void,
        onToolCalls: @escaping @Sendable ([ToolCallItem]) async -> [(id: String, name: String, result: String)]
    ) async -> GeminiLiveTurnResult {
        let cleanKey = apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanKey.isEmpty else {
            return GeminiLiveTurnResult(
                succeeded: false,
                emittedAudio: false,
                modelUsed: nil,
                inputTranscript: "",
                outputTranscript: "",
                bufferedAudioWav: nil,
                failureReason: "Gemini API key is empty."
            )
        }

        // Verify microphone permission before opening WebSocket
        let micPerm = AVAudioApplication.shared.recordPermission
        if micPerm == .undetermined {
            let granted = await VoiceCaptureEngine.requestMicrophonePermission()
            if !granted {
                return GeminiLiveTurnResult(
                    succeeded: false,
                    emittedAudio: false,
                    modelUsed: nil,
                    inputTranscript: "",
                    outputTranscript: "",
                    bufferedAudioWav: nil,
                    failureReason: "Microphone permission required."
                )
            }
        } else if micPerm != .granted {
            return GeminiLiveTurnResult(
                succeeded: false,
                emittedAudio: false,
                modelUsed: nil,
                inputTranscript: "",
                outputTranscript: "",
                bufferedAudioWav: nil,
                failureReason: "Microphone permission required."
            )
        }

        withStateLock { _stopped = false }
        withAudioLock {
            audioStopped = false
            dsp = nil
            dspRate = 0
            estimatedPlaybackEnd = .distantPast
        }

        defer {
            tearDownAllActiveResources()
            onRms(0)
        }

        // 1. Connect WebSocket & perform BidiGenerateContent setup handshake with cascade
        let handshake = await connectWithCascade(
            apiKey: cleanKey,
            preferredModel: preferredModel,
            voiceName: voiceProfile.geminiVoiceName,
            languageCode: languageCode,
            systemPrompt: systemPrompt,
            tools: tools
        )

        guard let wsTask = handshake.wsTask, let activeModel = handshake.modelUsed else {
            return GeminiLiveTurnResult(
                succeeded: false,
                emittedAudio: false,
                modelUsed: nil,
                inputTranscript: "",
                outputTranscript: "",
                bufferedAudioWav: nil,
                failureReason: handshake.lastError
            )
        }

        if isStopped() {
            wsTask.cancel(with: .normalClosure, reason: nil)
            return GeminiLiveTurnResult(
                succeeded: false,
                emittedAudio: false,
                modelUsed: activeModel,
                inputTranscript: "",
                outputTranscript: "",
                bufferedAudioWav: nil,
                failureReason: "Cancelled."
            )
        }

        withStateLock { activeSocket = wsTask }

        // 2. Start unified AVAudioSession + 16 kHz mono PCM16 mic capture + RAM fallback buffer
        GeminiTTSClient.configureSharedAudioSession()
        guard let micSetup = startMicCapture(
            maxListenSec: maxListenSec,
            startTimeoutSec: startTimeoutSec,
            silenceTailSec: silenceTailSec,
            onRms: onRms
        ) else {
            return GeminiLiveTurnResult(
                succeeded: false,
                emittedAudio: false,
                modelUsed: activeModel,
                inputTranscript: "",
                outputTranscript: "",
                bufferedAudioWav: nil,
                failureReason: "Audio input unavailable."
            )
        }

        let micState = micSetup.bufferState
        let micStream = micSetup.stream
        onStateChange(.listening, "Listening (Gemini Live)...")

        // 3. Background task streaming 16 kHz PCM16 frames to WebSocket
        let sendTask = Task(priority: .userInitiated) { [weak self] in
            guard let self else { return }
            for await pcmChunk in micStream {
                if self.isStopped() { break }
                if micState.withLock({ $0.pauseMicForTool }) { continue }
                let frame = Self.buildRealtimeAudioChunk(pcm16Data: pcmChunk, sampleRate: 16_000)
                guard let jsonText = Self.serializeJson(frame) else { continue }
                do {
                    try await wsTask.send(.string(jsonText))
                } catch {
                    break
                }
            }
            if !self.isStopped() {
                let hadSpeech = micState.withLock { $0.speechStarted }
                if hadSpeech, let endJson = Self.serializeJson(Self.buildAudioStreamEnd()) {
                    try? await wsTask.send(.string(endJson))
                }
            }
        }
        withStateLock { activeSendTask = sendTask }

        // 4. Receive loop handling 24 kHz audio -> StarkVoiceDSP, barge-in, tool calls & turnComplete
        var emittedAudio = false
        var executedAnyTool = false
        var turnCompleted = false
        var pendingPostToolAudio = false
        var inputTranscript = ""
        var outputTranscript = ""
        var failureReason = ""
        var prevUsagePrompt: Int64 = 0
        var prevUsageOutput: Int64 = 0
        var prevUsageThought: Int64 = 0
        var prevUsageCached: Int64 = 0
        var pendingTurnPrompt: Int64 = 0
        var pendingTurnOutput: Int64 = 0
        var pendingTurnThought: Int64 = 0
        var pendingTurnCached: Int64 = 0

        func flushPendingLiveUsage() {
            guard pendingTurnPrompt > 0 || pendingTurnOutput > 0 || pendingTurnThought > 0 || pendingTurnCached > 0 else {
                return
            }
            TokenUsageTracker.emit(
                model: activeModel,
                promptTokens: pendingTurnPrompt,
                outputTokens: pendingTurnOutput,
                thoughtTokens: pendingTurnThought,
                cachedTokens: pendingTurnCached
            )
            pendingTurnPrompt = 0
            pendingTurnOutput = 0
            pendingTurnThought = 0
            pendingTurnCached = 0
        }

        while !isStopped() && !turnCompleted {
            // If mic timed out with zero speech and model hasn't spoken, exit quietly
            let timedOutSilent = micState.withLock { state -> Bool in
                state.streamEnded && !state.speechStarted && !state.modelSpeaking
            }
            if timedOutSilent && !emittedAudio {
                return GeminiLiveTurnResult(
                    succeeded: true,
                    emittedAudio: false,
                    modelUsed: activeModel,
                    inputTranscript: "",
                    outputTranscript: "",
                    bufferedAudioWav: nil,
                    failureReason: ""
                )
            }

            let events: [GeminiLiveServerEvent]
            do {
                let timeout: Double
                if pendingPostToolAudio {
                    timeout = 18.0
                } else if emittedAudio {
                    timeout = 15.0
                } else {
                    timeout = max(startTimeoutSec + 2.5, 8.0)
                }
                events = try await receiveEventsWithTimeout(wsTask: wsTask, timeoutSec: timeout, cancelSocketOnTimeout: true)
            } catch {
                if !isStopped() {
                    failureReason = error.localizedDescription
                }
                break
            }

            for event in events {
                if isStopped() { break }
                switch event {
                case .setupComplete, .unknown:
                    break

                case .error(let msg):
                    failureReason = msg
                    turnCompleted = true

                case .inputTranscript(let txt):
                    if !txt.isEmpty {
                        inputTranscript += txt
                    }

                case .outputTranscript(let txt):
                    let cleaned = LanguageDetector.parseAndStripTag(txt).cleanedText
                    if !cleaned.isEmpty {
                        outputTranscript += cleaned
                        onOutputTranscript(SentenceChunker.sanitizeForSpeech(outputTranscript))
                    }

                case .textChunk(let txt):
                    let cleaned = LanguageDetector.parseAndStripTag(txt).cleanedText
                    if !cleaned.isEmpty && outputTranscript.isEmpty {
                        onOutputTranscript(SentenceChunker.sanitizeForSpeech(cleaned))
                    }

                case .interrupted:
                    handleBargeIn()
                    micState.withLock { $0.modelSpeaking = false }
                    onRms(0)
                    onStateChange(.listening, "Listening...")

                case .audioChunk(let chunk):
                    guard !chunk.samples.isEmpty else { continue }
                    pendingPostToolAudio = false
                    if !emittedAudio {
                        emittedAudio = true
                        micState.withLock { $0.modelSpeaking = true }
                        onStateChange(.speaking, SentenceChunker.sanitizeForSpeech(outputTranscript))
                    }
                    let scheduledRms = scheduleLiveAudioChunk(chunk, dspEnabled: dspEnabled)
                    if let rmsVal = scheduledRms {
                        onRms(rmsVal)
                    }

                case .toolCalls(let calls):
                    guard !calls.isEmpty else { continue }
                    executedAnyTool = true
                    pendingPostToolAudio = true
                    micState.withLock { $0.pauseMicForTool = true }
                    let firstName = calls.first?.name ?? "tool"
                    onStateChange(.executing, firstName)
                    let responses = await onToolCalls(calls)
                    micState.withLock { $0.pauseMicForTool = false }
                    if isStopped() { break }
                    onStateChange(.thinking, "Analyzing...")
                    let respPayload = Self.buildToolResponse(responses: responses)
                    if let respJson = Self.serializeJson(respPayload) {
                        do {
                            try await wsTask.send(.string(respJson))
                        } catch {
                            failureReason = "Failed to send Live tool response: \(error.localizedDescription)"
                            turnCompleted = true
                        }
                    }

                case .usageMetadata(let usage):
                    let deltaPrompt = usage.promptTokens >= prevUsagePrompt ? (usage.promptTokens - prevUsagePrompt) : usage.promptTokens
                    let deltaOutput = usage.outputTokens >= prevUsageOutput ? (usage.outputTokens - prevUsageOutput) : usage.outputTokens
                    let deltaThought = usage.thoughtTokens >= prevUsageThought ? (usage.thoughtTokens - prevUsageThought) : usage.thoughtTokens
                    let deltaCached = usage.cachedTokens >= prevUsageCached ? (usage.cachedTokens - prevUsageCached) : usage.cachedTokens
                    prevUsagePrompt = usage.promptTokens
                    prevUsageOutput = usage.outputTokens
                    prevUsageThought = usage.thoughtTokens
                    prevUsageCached = usage.cachedTokens
                    pendingTurnPrompt += max(Int64(0), deltaPrompt)
                    pendingTurnOutput += max(Int64(0), deltaOutput)
                    pendingTurnThought += max(Int64(0), deltaThought)
                    pendingTurnCached += max(Int64(0), deltaCached)

                case .turnComplete:
                    flushPendingLiveUsage()
                    // Gemini 4 Live emits an in-flight turnComplete right after toolCall before
                    // generating the post-tool spoken reply; skip that stale frame once.
                    if pendingPostToolAudio {
                        pendingPostToolAudio = false
                    } else {
                        turnCompleted = true
                    }
                }
            }
        }

        flushPendingLiveUsage()

        // Stop mic capture and drain any remaining buffered neural audio cleanly
        stopMicCaptureOnly()
        sendTask.cancel()

        if emittedAudio && !isStopped() {
            await drainScheduledAudio()
        }

        let cleanInput = inputTranscript.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanOutput = SentenceChunker.sanitizeForSpeech(
            LanguageDetector.parseAndStripTag(outputTranscript).cleanedText
        )

        if Self.isLiveTurnHandled(
            emittedAudio: emittedAudio,
            executedAnyTool: executedAnyTool,
            assistantTranscript: cleanOutput
        ) {
            recordDiagnostics(summary: "Gemini Live (\(activeModel))", error: "")
            return GeminiLiveTurnResult(
                succeeded: true,
                emittedAudio: emittedAudio,
                modelUsed: activeModel,
                inputTranscript: cleanInput,
                outputTranscript: cleanOutput,
                bufferedAudioWav: nil,
                failureReason: ""
            )
        }

        // Live failed or ended an empty turnComplete without audio/tool/text: return exact buffered RAM WAV + transcript for seamless Tier 1B fallback!
        let resolvedFailure = !failureReason.isEmpty
            ? failureReason
            : (turnCompleted ? "Gemini Live ended turn without audio or tool call" : "Gemini Live disconnected before audio")
        let fallbackWav: Data? = micState.withLock { state -> Data? in
            guard (state.speechStarted || !cleanInput.isEmpty), state.ramSamples.count >= 4_000 else { return nil }
            return StarkSoundEffects.encodePCM16Wav(samples: state.ramSamples, sampleRate: 16_000)
        }
        recordDiagnostics(
            summary: "Tier 1B Fallback",
            error: resolvedFailure
        )
        return GeminiLiveTurnResult(
            succeeded: false,
            emittedAudio: false,
            modelUsed: nil,
            inputTranscript: cleanInput,
            outputTranscript: cleanOutput,
            bufferedAudioWav: fallbackWav,
            failureReason: resolvedFailure
        )
    }

    static func isLiveTurnHandled(
        emittedAudio: Bool,
        executedAnyTool: Bool,
        assistantTranscript: String
    ) -> Bool {
        emittedAudio || executedAnyTool || !assistantTranscript.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    // MARK: - Connection & Handshake Cascade

    private func connectWithCascade(
        apiKey: String,
        preferredModel: String,
        voiceName: String,
        languageCode: String,
        systemPrompt: String,
        tools: [ToolSpec]
    ) async -> (wsTask: URLSessionWebSocketTask?, modelUsed: String?, lastError: String) {
        guard let url = Self.makeWebSocketURL(apiKey: apiKey) else {
            return (nil, nil, "Invalid Gemini Live WebSocket URL.")
        }

        let models = orderedModels(preferred: preferredModel)
        var lastError = "No Gemini Live models available."

        for model in models {
            if isStopped() { return (nil, nil, "Cancelled.") }

            let payload = Self.buildSetupPayload(
                model: model,
                systemPrompt: systemPrompt,
                voiceName: voiceName,
                tools: tools,
                languageCode: languageCode
            )
            guard let setupJson = Self.serializeJson(payload) else {
                lastError = "Failed to encode Live setup payload for \(model)."
                continue
            }

            let wsTask = session.webSocketTask(with: url)
            wsTask.resume()

            do {
                try await wsTask.send(.string(setupJson))
                let events = try await receiveEventsWithTimeout(wsTask: wsTask, timeoutSec: 3.5, cancelSocketOnTimeout: true)
                if events.contains(where: { if case .setupComplete = $0 { return true }; return false }) {
                    withStateLock { _cachedWorkingModel = model }
                    recordDiagnostics(summary: "Gemini Live (\(model))", error: "")
                    return (wsTask, model, "")
                }
                if let errEvent = events.first(where: { if case .error = $0 { return true }; return false }),
                   case .error(let msg) = errEvent {
                    lastError = "Live setup rejected on \(model): \(msg)"
                } else {
                    lastError = "Unexpected Live handshake response on \(model)."
                }
            } catch {
                lastError = "Live handshake failed on \(model): \(error.localizedDescription)"
            }

            wsTask.cancel(with: .normalClosure, reason: nil)
        }

        recordDiagnostics(summary: "Tier 1B Fallback", error: lastError)
        return (nil, nil, lastError)
    }

    private func receiveEventsWithTimeout(
        wsTask: URLSessionWebSocketTask,
        timeoutSec: Double,
        cancelSocketOnTimeout: Bool
    ) async throws -> [GeminiLiveServerEvent] {
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<[GeminiLiveServerEvent], Error>) in
            let box = ReceiveRaceBox(cont)
            let timer = DispatchWorkItem {
                if cancelSocketOnTimeout {
                    wsTask.cancel(with: .goingAway, reason: nil)
                }
                box.finish(.failure(NSError(
                    domain: "JarvisLive",
                    code: 408,
                    userInfo: [NSLocalizedDescriptionKey: "Gemini Live timed out waiting for server frame."]
                )))
            }
            DispatchQueue.global(qos: .userInitiated).asyncAfter(
                deadline: .now() + max(0.2, timeoutSec),
                execute: timer
            )
            wsTask.receive { result in
                timer.cancel()
                switch result {
                case .success(let message):
                    let events: [GeminiLiveServerEvent]
                    switch message {
                    case .string(let text):
                        events = Self.parseServerMessage(text)
                    case .data(let data):
                        events = Self.parseServerMessage(data)
                    @unknown default:
                        events = [.unknown]
                    }
                    box.finish(.success(events))
                case .failure(let err):
                    box.finish(.failure(err))
                }
            }
        }
    }

    // MARK: - Mic Streaming + RAM Fallback Buffering (16 kHz Mono PCM16)

    private func startMicCapture(
        maxListenSec: Double,
        startTimeoutSec: Double,
        silenceTailSec: Double,
        onRms: @escaping @Sendable (Float) -> Void
    ) -> (stream: AsyncStream<Data>, bufferState: LiveMicBufferState)? {
        let engine = AVAudioEngine()
        let inputNode = engine.inputNode
        let hwFormat = inputNode.outputFormat(forBus: 0)
        guard hwFormat.sampleRate > 0 && hwFormat.channelCount > 0 else {
            return nil
        }

        guard let targetFormat = AVAudioFormat(
            commonFormat: .pcmFormatInt16,
            sampleRate: 16_000,
            channels: 1,
            interleaved: true
        ), let initialConverter = AVAudioConverter(from: hwFormat, to: targetFormat) else {
            return nil
        }

        let bufState = LiveMicBufferState(converter: initialConverter)
        var continuationBox: AsyncStream<Data>.Continuation!
        let stream = AsyncStream<Data> { cont in
            continuationBox = cont
        }
        let cont = continuationBox!

        inputNode.installTap(onBus: 0, bufferSize: 1024, format: nil) { buffer, _ in
            guard buffer.frameLength > 0, buffer.format.sampleRate > 0 else { return }

            let activeConverter = bufState.withLock { state -> AVAudioConverter in
                if state.converter.inputFormat != buffer.format,
                   let rebuilt = AVAudioConverter(from: buffer.format, to: targetFormat) {
                    state.converter = rebuilt
                }
                return state.converter
            }

            let ratio = 16_000.0 / buffer.format.sampleRate
            let outFrames = AVAudioFrameCount(max(1, Int(Double(buffer.frameLength) * ratio) + 32))
            guard let converted = AVAudioPCMBuffer(pcmFormat: targetFormat, frameCapacity: outFrames) else { return }
            var err: NSError?
            var provided = false
            activeConverter.convert(to: converted, error: &err) { _, outStatus in
                if provided {
                    outStatus.pointee = .noDataNow
                    return nil
                }
                provided = true
                outStatus.pointee = .haveData
                return buffer
            }
            guard err == nil, let ptr = converted.int16ChannelData?[0] else { return }
            let count = Int(converted.frameLength)
            guard count > 0 else { return }

            var sumSq: Double = 0
            var chunk = [Int16](repeating: 0, count: count)
            for i in 0..<count {
                let s = ptr[i]
                chunk[i] = s
                let f = Double(s) / 32768.0
                sumSq += f * f
            }
            let rms = Float(sqrt(sumSq / Double(count)))
            let now = Date()

            let (frameToSend, shouldFinishStream, emitMicRms) = bufState.withLock { state -> (Data?, Bool, Bool) in
                guard !state.streamEnded else { return (nil, false, false) }

                if rms > 0.018 {
                    state.speechStarted = true
                    state.lastVoiceTime = now
                }

                // Buffer up to ~16s of 16 kHz PCM16 in RAM for zero-repeat Tier 1B fallback
                if state.ramSamples.count < 256_000 {
                    if state.speechStarted || state.ramSamples.count < 8_000 {
                        state.ramSamples.append(contentsOf: chunk)
                        if !state.speechStarted && state.ramSamples.count > 8_000 {
                            state.ramSamples.removeFirst(state.ramSamples.count - 8_000)
                        }
                    }
                }

                state.pendingChunkSamples.append(contentsOf: chunk)
                var outData: Data? = nil
                if state.pendingChunkSamples.count >= 1_600 {
                    outData = Self.int16SamplesToLittleEndianData(state.pendingChunkSamples)
                    state.pendingChunkSamples.removeAll(keepingCapacity: true)
                }

                let elapsed = now.timeIntervalSince(state.startTime)
                var finishNow = false
                if !state.modelSpeaking {
                    if state.speechStarted && now.timeIntervalSince(state.lastVoiceTime) >= silenceTailSec && state.ramSamples.count > 4_800 {
                        finishNow = true
                    } else if !state.speechStarted && elapsed >= startTimeoutSec {
                        finishNow = true
                    } else if elapsed >= maxListenSec {
                        finishNow = true
                    }
                }

                if finishNow {
                    state.streamEnded = true
                    if outData == nil && !state.pendingChunkSamples.isEmpty {
                        outData = Self.int16SamplesToLittleEndianData(state.pendingChunkSamples)
                        state.pendingChunkSamples.removeAll(keepingCapacity: false)
                    }
                }
                return (outData, finishNow, !state.modelSpeaking)
            }

            if emitMicRms {
                onRms(min(1.0, rms * 6.0))
            }
            if let data = frameToSend {
                cont.yield(data)
            }
            if shouldFinishStream {
                cont.finish()
            }
        }

        engine.prepare()
        do {
            try engine.start()
        } catch {
            inputNode.removeTap(onBus: 0)
            cont.finish()
            return nil
        }

        withStateLock {
            activeMicEngine = engine
            activeMicContinuation = cont
        }
        return (stream, bufState)
    }

    private func stopMicCaptureOnly() {
        let (micCont, micEng) = withStateLock { () -> (AsyncStream<Data>.Continuation?, AVAudioEngine?) in
            let mc = activeMicContinuation
            activeMicContinuation = nil
            let me = activeMicEngine
            activeMicEngine = nil
            return (mc, me)
        }
        micCont?.finish()
        micEng?.inputNode.removeTap(onBus: 0)
        micEng?.stop()
    }

    // MARK: - 24 kHz StarkVoiceDSP Live Audio Playback & Barge-In

    private func scheduleLiveAudioChunk(_ chunk: DecodedAudioChunk, dspEnabled: Bool) -> Float? {
        let rate = max(8_000, chunk.sampleRate)
        GeminiTTSClient.configureSharedAudioSession()

        return withAudioLock { () -> Float? in
            guard !audioStopped else { return nil }

            let processed: [Int16]
            if dspEnabled {
                if dsp == nil || dspRate != rate {
                    dsp = StarkVoiceDSP(sampleRate: rate)
                    dspRate = rate
                }
                processed = dsp?.processChunk(chunk.samples) ?? chunk.samples
            } else {
                dsp = nil
                dspRate = rate
                processed = chunk.samples
            }
            guard !processed.isEmpty else { return nil }

            if playbackEngine == nil || playerNode == nil || playbackFormat == nil || playbackSampleRate != rate {
                let oldNode = playerNode
                let oldEng = playbackEngine
                oldNode?.stop()
                oldEng?.stop()
                if let oldEng, let oldNode { oldEng.detach(oldNode) }

                guard let format = AVAudioFormat(
                    commonFormat: .pcmFormatFloat32,
                    sampleRate: Double(rate),
                    channels: 1,
                    interleaved: false
                ) else {
                    return nil
                }
                let engine = AVAudioEngine()
                let node = AVAudioPlayerNode()
                engine.attach(node)
                engine.connect(node, to: engine.mainMixerNode, format: format)
                engine.mainMixerNode.outputVolume = 1.0
                engine.prepare()
                do {
                    try engine.start()
                    node.play()
                } catch {
                    node.stop()
                    engine.stop()
                    engine.detach(node)
                    return nil
                }
                playbackEngine = engine
                playerNode = node
                playbackFormat = format
                playbackSampleRate = rate
            }

            guard let engine = playbackEngine,
                  let node = playerNode,
                  let format = playbackFormat else {
                return nil
            }
            if !engine.isRunning {
                engine.prepare()
                do { try engine.start() } catch { return nil }
            }
            if !node.isPlaying {
                node.play()
            }

            guard let buffer = AVAudioPCMBuffer(
                pcmFormat: format,
                frameCapacity: AVAudioFrameCount(processed.count)
            ) else {
                return nil
            }
            buffer.frameLength = AVAudioFrameCount(processed.count)
            if let ch = buffer.floatChannelData?[0] {
                for i in 0..<processed.count {
                    ch[i] = Float(processed[i]) / 32768.0
                }
            }

            // Explicit non-blocking Swift 5.9 overload (NOT the async overload)
            node.scheduleBuffer(buffer, completionHandler: nil)

            let duration = Double(processed.count) / Double(rate)
            let now = Date()
            estimatedPlaybackEnd = max(now, estimatedPlaybackEnd).addingTimeInterval(duration)
            return GeminiTTSClient.computeRms(processed)
        }
    }

    private func handleBargeIn() {
        withAudioLock {
            playerNode?.stop()
            if let engine = playbackEngine, engine.isRunning {
                playerNode?.play()
            }
            estimatedPlaybackEnd = .distantPast
        }
    }

    private func drainScheduledAudio() async {
        while !isStopped() {
            let remaining = withAudioLock { () -> TimeInterval in
                estimatedPlaybackEnd.timeIntervalSinceNow + 0.12
            }
            if remaining <= 0 { break }
            let sleepSec = min(0.05, remaining)
            try? await Task.sleep(nanoseconds: UInt64(max(0.01, sleepSec) * 1_000_000_000))
        }
    }

    private func tearDownPlayback(markStopped: Bool) {
        withAudioLock {
            if markStopped {
                audioStopped = true
            }
            let node = playerNode
            let engine = playbackEngine
            playerNode = nil
            playbackEngine = nil
            playbackFormat = nil
            playbackSampleRate = 0
            dsp = nil
            dspRate = 0
            estimatedPlaybackEnd = .distantPast
            node?.stop()
            engine?.stop()
            if let engine, let node {
                engine.detach(node)
            }
        }
    }

    private func tearDownAllActiveResources() {
        let (ws, micCont, micEng, sendT) = withStateLock {
            () -> (URLSessionWebSocketTask?, AsyncStream<Data>.Continuation?, AVAudioEngine?, Task<Void, Never>?) in
            let s = activeSocket
            activeSocket = nil
            let mc = activeMicContinuation
            activeMicContinuation = nil
            let me = activeMicEngine
            activeMicEngine = nil
            let st = activeSendTask
            activeSendTask = nil
            return (s, mc, me, st)
        }
        micCont?.finish()
        sendT?.cancel()
        micEng?.inputNode.removeTap(onBus: 0)
        micEng?.stop()
        ws?.cancel(with: .normalClosure, reason: nil)
        tearDownPlayback(markStopped: false)
    }

    // MARK: - Static BidiGenerateContent Protocol Builders & Parser

    static func makeWebSocketURL(apiKey: String) -> URL? {
        let cleanKey = apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanKey.isEmpty, var comps = URLComponents(string: liveWsEndpointBase) else {
            return nil
        }
        comps.queryItems = [URLQueryItem(name: "key", value: cleanKey)]
        return comps.url
    }

    /// Filters tool specs down to the curated fast subset (up to `curatedLiveToolNames.count` = 45 tools, always prioritizing `deep_think_specialist`).
    static func curateToolsForLive(_ allSpecs: [ToolSpec], limit: Int = curatedLiveToolNames.count) -> [ToolSpec] {
        let maxCount = max(1, min(limit, curatedLiveToolNames.count))
        var byName: [String: ToolSpec] = [:]
        for spec in allSpecs {
            byName[spec.name] = spec
        }
        var selected: [ToolSpec] = []
        var used = Set<String>()
        for name in curatedLiveToolNames {
            if selected.count >= maxCount { break }
            if let spec = byName[name], used.insert(name).inserted {
                selected.append(spec)
            }
        }
        return selected
    }

    /// Cross-platform parity alias for `curateToolsForLive`.
    static func selectLiveTools(_ allSpecs: [ToolSpec], maxTools: Int = curatedLiveToolNames.count) -> [ToolSpec] {
        curateToolsForLive(allSpecs, limit: maxTools)
    }

    /// Defense-in-depth sanitizer removing any `[DE]`/`[EN]` text-tag instructions so Live never speaks literal tags.
    static func sanitizeSystemPromptForLive(_ raw: String) -> String {
        let lines = raw.components(separatedBy: "\n")
        let filtered: [String] = lines.filter { (line: String) -> Bool in
            !(line.contains("[DE]") || line.contains("[EN]"))
        }
        return filtered.joined(separator: "\n")
    }

    /// Gemini 3.8 / 4 Live models accept `speechConfig.languageCode` (`en-GB` / `de-DE`), locking authentic
    /// British RP instead of the default American/Southern accent while preserving bilingual German fluency.
    /// Gemini 2.5 native-audio previews reject `languageCode` with WS 1007, so omit it on 2.5 fallbacks.
    static func supportsLiveLanguageCode(model: String) -> Bool {
        let raw = model.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let bare = raw.hasPrefix("models/") ? String(raw.dropFirst(7)) : raw
        return bare.hasPrefix("gemini-3.8") || bare.hasPrefix("gemini-4")
    }

    /// Builds the first-frame `BidiGenerateContent` `setup` payload.
    static func buildSetupPayload(
        model: String,
        systemPrompt: String,
        voiceName: String,
        tools: [ToolSpec],
        languageCode: String = "en-GB"
    ) -> [String: Any] {
        let trimmed = model.trimmingCharacters(in: .whitespacesAndNewlines)
        let bareModel = trimmed.hasPrefix("models/") ? String(trimmed.dropFirst(7)) : trimmed
        let cleanPrompt = sanitizeSystemPromptForLive(systemPrompt)
        let curated = curateToolsForLive(tools, limit: curatedLiveToolNames.count)
        let cleanLang = languageCode.trimmingCharacters(in: .whitespacesAndNewlines)

        var speechConfig: [String: Any] = [
            "voiceConfig": [
                "prebuiltVoiceConfig": [
                    "voiceName": voiceName
                ]
            ]
        ]
        if !cleanLang.isEmpty && supportsLiveLanguageCode(model: bareModel) {
            speechConfig["languageCode"] = cleanLang
        }

        var setup: [String: Any] = [
            "model": "models/\(bareModel)",
            "generationConfig": [
                "responseModalities": ["AUDIO"],
                "speechConfig": speechConfig
            ],
            "systemInstruction": [
                "parts": [
                    ["text": cleanPrompt]
                ]
            ],
            "inputAudioTranscription": [String: Any](),
            "outputAudioTranscription": [String: Any]()
        ]

        if !curated.isEmpty {
            let declarations: [[String: Any]] = curated.map { (spec: ToolSpec) -> [String: Any] in
                spec.toGeminiDeclaration()
            }
            setup["tools"] = [["functionDeclarations": declarations]]
        }

        return ["setup": setup]
    }

    /// Builds a `realtimeInput.audio` frame carrying 16 kHz mono PCM16 audio bytes for Gemini 4 Live.
    static func buildRealtimeAudioChunk(pcm16Data: Data, sampleRate: Int = 16_000) -> [String: Any] {
        [
            "realtimeInput": [
                "audio": [
                    "mimeType": "audio/pcm;rate=\(sampleRate)",
                    "data": pcm16Data.base64EncodedString()
                ]
            ]
        ]
    }

    /// Signals end of user audio stream when local VAD closes cleanly.
    static func buildAudioStreamEnd() -> [String: Any] {
        [
            "realtimeInput": [
                "audioStreamEnd": true
            ]
        ]
    }

    /// Builds a `toolResponse.functionResponses` frame matching exact `id` and `name`.
    static func buildToolResponse(
        responses: [(id: String, name: String, result: String)]
    ) -> [String: Any] {
        let items: [[String: Any]] = responses.map { (entry: (id: String, name: String, result: String)) -> [String: Any] in
            [
                "id": entry.id,
                "name": entry.name,
                "response": ["result": entry.result]
            ]
        }
        return [
            "toolResponse": [
                "functionResponses": items
            ]
        ]
    }

    /// Parses an inbound JSON string WebSocket frame from Gemini Live.
    static func parseServerMessage(_ rawText: String) -> [GeminiLiveServerEvent] {
        guard let data = rawText.data(using: .utf8) else { return [.unknown] }
        return parseServerMessage(data)
    }

    /// Parses an inbound JSON binary/data WebSocket frame from Gemini Live.
    static func parseServerMessage(_ rawData: Data) -> [GeminiLiveServerEvent] {
        guard let root = try? JSONSerialization.jsonObject(with: rawData) as? [String: Any] else {
            return [.unknown]
        }

        var events: [GeminiLiveServerEvent] = []

        if root["setupComplete"] != nil {
            events.append(.setupComplete)
        }

        if let usage = TokenUsageTracker.extractGeminiUsage(from: root) {
            events.append(.usageMetadata(usage))
        }

        if let errObj = root["error"] as? [String: Any] {
            let msg = (errObj["message"] as? String) ?? "Gemini Live server error"
            events.append(.error(msg))
        }

        if let toolCall = root["toolCall"] as? [String: Any],
           let fcs = toolCall["functionCalls"] as? [[String: Any]] {
            var calls: [ToolCallItem] = []
            for fc in fcs {
                guard let name = fc["name"] as? String, !name.isEmpty else { continue }
                let callId = ((fc["id"] as? String)?.isEmpty == false)
                    ? (fc["id"] as! String)
                    : "call_\(UUID().uuidString.prefix(8))"
                let argsObj = (fc["args"] as? [String: Any]) ?? [:]
                let argsData = (try? JSONSerialization.data(withJSONObject: argsObj)) ?? Data("{}".utf8)
                let argsJson = String(data: argsData, encoding: .utf8) ?? "{}"
                calls.append(ToolCallItem(id: callId, name: name, argumentsJson: argsJson))
            }
            if !calls.isEmpty {
                events.append(.toolCalls(calls))
            }
        }

        if let sc = root["serverContent"] as? [String: Any] {
            if (sc["interrupted"] as? Bool) == true {
                events.append(.interrupted)
            }
            if let inTrans = sc["inputTranscription"] as? [String: Any],
               let txt = inTrans["text"] as? String, !txt.isEmpty {
                events.append(.inputTranscript(txt))
            }
            if let outTrans = sc["outputTranscription"] as? [String: Any],
               let txt = outTrans["text"] as? String, !txt.isEmpty {
                events.append(.outputTranscript(txt))
            }
            if let modelTurn = sc["modelTurn"] as? [String: Any],
               let parts = modelTurn["parts"] as? [[String: Any]] {
                for part in parts {
                    if let inline = (part["inlineData"] as? [String: Any]) ?? (part["inline_data"] as? [String: Any]),
                       let b64 = inline["data"] as? String,
                       !b64.isEmpty,
                       let decoded = Data(base64Encoded: b64, options: .ignoreUnknownCharacters),
                       !decoded.isEmpty {
                        let mime = (inline["mimeType"] as? String) ?? (inline["mime_type"] as? String) ?? ""
                        let isRiff = decoded.count >= 44
                            && decoded[decoded.startIndex] == 0x52
                            && decoded[decoded.index(decoded.startIndex, offsetBy: 1)] == 0x49
                            && decoded[decoded.index(decoded.startIndex, offsetBy: 2)] == 0x46
                            && decoded[decoded.index(decoded.startIndex, offsetBy: 3)] == 0x46
                        if isRiff, let wavChunk = GeminiTTSClient.decodeWavData(decoded) {
                            events.append(.audioChunk(wavChunk))
                        } else {
                            let rate = GeminiTTSClient.parseSampleRate(from: mime, defaultRate: 24_000)
                            let samples = GeminiTTSClient.pcmBytesToInt16LittleEndian(decoded)
                            if !samples.isEmpty {
                                events.append(.audioChunk(DecodedAudioChunk(samples: samples, sampleRate: rate)))
                            }
                        }
                    } else if (part["thought"] as? Bool) != true,
                              let txt = part["text"] as? String,
                              !txt.isEmpty {
                        events.append(.textChunk(txt))
                    }
                }
            }
            if (sc["turnComplete"] as? Bool) == true {
                events.append(.turnComplete)
            }
        }

        return events.isEmpty ? [.unknown] : events
    }

    // MARK: - Utilities & Synchronous Lock Helpers

    private static func serializeJson(_ obj: [String: Any]) -> String? {
        guard let data = try? JSONSerialization.data(withJSONObject: obj) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func int16SamplesToLittleEndianData(_ samples: [Int16]) -> Data {
        var out = Data(capacity: samples.count * 2)
        for sample in samples {
            var le = sample.littleEndian
            Swift.withUnsafeBytes(of: &le) { out.append(contentsOf: $0) }
        }
        return out
    }

    private func recordDiagnostics(summary: String, error: String) {
        withStateLock {
            _lastEngineSummary = summary
            _lastDiagnosticError = error
        }
    }

    private func isStopped() -> Bool {
        withStateLock { _stopped } || Task.isCancelled
    }

    private func withStateLock<T>(_ body: () -> T) -> T {
        stateLock.lock()
        defer { stateLock.unlock() }
        return body()
    }

    private func withAudioLock<T>(_ body: () -> T) -> T {
        audioLock.lock()
        defer { audioLock.unlock() }
        return body()
    }
}
