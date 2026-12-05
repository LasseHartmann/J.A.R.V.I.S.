import AVFoundation
import Foundation

/// Decoded mono 16-bit PCM audio chunk paired with its dynamic sample rate.
struct DecodedAudioChunk: Sendable, Equatable {
    let samples: [Int16]
    let sampleRate: Int
}

/// Pipelined sentence-streaming speech session backed by Gemini Neural TTS,
/// one persistent click-free `StarkVoiceDSP` + `AVAudioEngine`, automatic neural
/// `AVAudioPlayer` WAV fallback if CoreAudio engine startup fails, and offline
/// `AVSpeechSynthesizer` fallback only when genuinely offline or all neural models fail.
final class SpeechStreamSession: @unchecked Sendable {
    private struct SentenceJob: Sendable {
        let text: String
        let language: SpokenLanguage
    }

    private enum PlaybackItem: Sendable {
        case pcmChunk(DecodedAudioChunk, model: String)
        case sentenceEnd(model: String)
        case offlineFallback(String, SpokenLanguage)
    }

    private struct RmsFrame: Sendable {
        let playAt: Date
        let rms: Float
    }

    private weak var client: GeminiTTSClient?
    private let apiKey: String
    private let neuralEnabled: Bool
    private let voiceProfile: VoiceProfile
    private let defaultLanguage: SpokenLanguage
    private let dspEnabled: Bool
    private let onRms: @Sendable (Float) -> Void

    private let sentenceStream: AsyncStream<SentenceJob>
    private let sentenceContinuation: AsyncStream<SentenceJob>.Continuation
    private let playbackStream: AsyncStream<PlaybackItem>
    private let playbackContinuation: AsyncStream<PlaybackItem>.Continuation

    private let stateLock = NSLock()
    private let audioLock = NSLock()

    private var _isStopped = false
    private var _finishCalled = false
    private var _enqueuedCount = 0
    private var synthTask: Task<Void, Never>?
    private var playbackTask: Task<Void, Never>?
    private var rmsDriverTask: Task<Void, Never>?

    // Protected by audioLock so scheduleBuffer and stop/detach can never race
    private var audioEngine: AVAudioEngine?
    private var playerNode: AVAudioPlayerNode?
    private var audioFormat: AVAudioFormat?
    private var engineSampleRate: Int = 0
    private var activeWavPlayer: AVAudioPlayer?
    private var audioStopped = false

    // Protected by stateLock for orb RMS timeline synchronization
    private var rmsQueue: [RmsFrame] = []
    private var estimatedPlaybackEnd: Date = .distantPast

    init(
        client: GeminiTTSClient,
        apiKey: String,
        neuralEnabled: Bool,
        voiceProfile: VoiceProfile,
        language: SpokenLanguage,
        dspEnabled: Bool,
        onRms: @escaping @Sendable (Float) -> Void
    ) {
        self.client = client
        self.apiKey = apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        self.neuralEnabled = neuralEnabled
        self.voiceProfile = voiceProfile
        self.defaultLanguage = language
        self.dspEnabled = dspEnabled
        self.onRms = onRms

        var sCont: AsyncStream<SentenceJob>.Continuation!
        self.sentenceStream = AsyncStream<SentenceJob> { c in sCont = c }
        self.sentenceContinuation = sCont

        var pCont: AsyncStream<PlaybackItem>.Continuation!
        self.playbackStream = AsyncStream<PlaybackItem> { c in pCont = c }
        self.playbackContinuation = pCont

        startPipeline()
    }

    var hasEnqueuedSpeech: Bool {
        withStateLock { _enqueuedCount > 0 }
    }

    /// Enqueues a spoken sentence synchronously and non-blockingly for immediate synthesis & playback.
    func enqueue(_ sentence: String, language: SpokenLanguage? = nil) {
        let parsed = LanguageDetector.parseAndStripTag(sentence)
        let clean = SentenceChunker.sanitizeForSpeech(parsed.cleanedText)
        guard !clean.isEmpty else { return }
        let accepted = withStateLock { () -> Bool in
            guard !_isStopped, !_finishCalled else { return false }
            _enqueuedCount += 1
            return true
        }
        guard accepted else { return }
        sentenceContinuation.yield(SentenceJob(text: clean, language: language ?? parsed.language ?? defaultLanguage))
    }

    /// Signals that no more sentences will be enqueued and awaits full audio playback completion.
    func finish() async {
        let shouldClose = withStateLock { () -> Bool in
            if _finishCalled { return false }
            _finishCalled = true
            return true
        }
        if shouldClose {
            sentenceContinuation.finish()
        }
        let (sTask, pTask) = withStateLock { (synthTask, playbackTask) }
        _ = await sTask?.value
        _ = await pTask?.value
    }

    /// Immediately halts network synthesis and audio playback for instant barge-in / Cancel.
    func stop() {
        let (alreadyStopped, tasks) = withStateLock { () -> (Bool, (Task<Void, Never>?, Task<Void, Never>?, Task<Void, Never>?)) in
            let wasStopped = _isStopped
            _isStopped = true
            _finishCalled = true
            rmsQueue.removeAll()
            estimatedPlaybackEnd = .distantPast
            return (wasStopped, (synthTask, playbackTask, rmsDriverTask))
        }

        sentenceContinuation.finish()
        playbackContinuation.finish()
        tasks.0?.cancel()
        tasks.1?.cancel()
        tasks.2?.cancel()

        tearDownAudioLocked(markStopped: true)

        if !alreadyStopped {
            client?.stopSystemSynthesizer()
            onRms(0)
        }
    }

    // MARK: - Internal Pipeline

    private func startPipeline() {
        let sTask = Task(priority: .userInitiated) { [weak self] in
            guard let self else { return }
            await self.runSynthesisLoop()
        }
        let pTask = Task(priority: .userInitiated) { [weak self] in
            guard let self else { return }
            await self.runPlaybackLoop()
        }
        withStateLock {
            self.synthTask = sTask
            self.playbackTask = pTask
        }
    }

    private func isStopped() -> Bool {
        withStateLock { _isStopped } || Task.isCancelled
    }

    private func runSynthesisLoop() async {
        defer {
            playbackContinuation.finish()
        }

        for await job in sentenceStream {
            if isStopped() { break }
            guard let client else { break }

            if neuralEnabled && !apiKey.isEmpty {
                let result = await client.streamGeminiSpeech(
                    apiKey: apiKey,
                    text: job.text,
                    voiceName: voiceProfile.geminiVoiceName,
                    language: job.language,
                    isCancelled: { [weak self] in
                        self?.isStopped() ?? true
                    },
                    onChunk: { [weak self] chunk, model in
                        guard let self, !self.isStopped() else { return }
                        self.playbackContinuation.yield(.pcmChunk(chunk, model: model))
                    }
                )

                if isStopped() { break }
                if result.succeeded {
                    playbackContinuation.yield(.sentenceEnd(model: result.modelUsed ?? "gemini-tts"))
                    continue
                }
            } else {
                let reason = !neuralEnabled ? "Neural voice disabled" : "Gemini API key not configured"
                client.recordDiagnostics(summary: "Offline System Voice", error: reason)
            }

            if !isStopped() {
                playbackContinuation.yield(.offlineFallback(job.text, job.language))
            }
        }
    }

    private func runPlaybackLoop() async {
        var dsp: StarkVoiceDSP? = nil
        var dspRate: Int = 0
        var useWavPlayerFallback = false
        var wavFallbackSamples: [Int16] = []
        var wavFallbackRate: Int = 24_000
        var wavFallbackModel: String = ""
        var playedEngineAudio = false

        defer {
            stopRmsDriver()
            tearDownAudioLocked(markStopped: false)
            onRms(0)
            client?.clearActiveSessionIfMatching(self)
        }

        for await item in playbackStream {
            if isStopped() { break }

            switch item {
            case .pcmChunk(let chunk, let model):
                guard !chunk.samples.isEmpty else { continue }
                let rate = max(8_000, chunk.sampleRate)

                // Maintain ONE continuous stateful StarkVoiceDSP across chunks & sentences at matching sample rate
                if dspEnabled {
                    if dsp == nil || dspRate != rate {
                        dsp = StarkVoiceDSP(sampleRate: rate)
                        dspRate = rate
                    }
                } else {
                    dsp = nil
                    dspRate = rate
                }

                let processed = dsp?.processChunk(chunk.samples) ?? chunk.samples
                guard !processed.isEmpty else { continue }

                if !useWavPlayerFallback {
                    // If sample rate changed mid-session, drain existing engine cleanly before reconfiguring
                    if playedEngineAudio && currentEngineRate() != 0 && currentEngineRate() != rate {
                        await drainScheduledEngineAudio()
                        tearDownAudioLocked(markStopped: false)
                        playedEngineAudio = false
                    }

                    let scheduled = scheduleOnAudioEngine(
                        samples: processed,
                        sampleRate: rate,
                        model: model
                    )
                    if scheduled {
                        playedEngineAudio = true
                        startRmsDriverIfNeeded()
                        enqueueRmsFrames(samples: processed, sampleRate: rate)
                        continue
                    } else {
                        // AVAudioEngine failed (e.g. hardware route change): switch seamlessly to
                        // neural AVAudioPlayer WAV fallback so the user STILL hears Gemini Neural voice!
                        useWavPlayerFallback = true
                        tearDownAudioLocked(markStopped: false)
                        playedEngineAudio = false
                    }
                }

                // Neural WAV fallback accumulation
                if !wavFallbackSamples.isEmpty && wavFallbackRate != rate {
                    await playNeuralWavFallback(
                        samples: wavFallbackSamples,
                        sampleRate: wavFallbackRate,
                        model: wavFallbackModel.isEmpty ? model : wavFallbackModel
                    )
                    wavFallbackSamples.removeAll(keepingCapacity: true)
                }
                wavFallbackRate = rate
                wavFallbackModel = model
                wavFallbackSamples.append(contentsOf: processed)

            case .sentenceEnd(let model):
                if useWavPlayerFallback && !wavFallbackSamples.isEmpty {
                    let samplesToPlay = wavFallbackSamples
                    wavFallbackSamples.removeAll(keepingCapacity: true)
                    await playNeuralWavFallback(
                        samples: samplesToPlay,
                        sampleRate: wavFallbackRate,
                        model: wavFallbackModel.isEmpty ? model : wavFallbackModel
                    )
                }

            case .offlineFallback(let text, let lang):
                // Drain any pending neural playback before invoking AVSpeechSynthesizer
                if useWavPlayerFallback && !wavFallbackSamples.isEmpty {
                    let samplesToPlay = wavFallbackSamples
                    wavFallbackSamples.removeAll(keepingCapacity: true)
                    await playNeuralWavFallback(
                        samples: samplesToPlay,
                        sampleRate: wavFallbackRate,
                        model: wavFallbackModel
                    )
                }
                if playedEngineAudio {
                    await drainScheduledEngineAudio()
                    stopRmsDriver()
                    tearDownAudioLocked(markStopped: false)
                    playedEngineAudio = false
                }
                guard !isStopped(), let client else { break }
                GeminiTTSClient.configureSharedAudioSession()
                await client.speakSystemFallback(
                    text: text,
                    language: lang,
                    isCancelled: { [weak self] in self?.isStopped() ?? true },
                    onRms: onRms
                )
            }
        }

        // Flush any remaining neural WAV samples or drain AVAudioEngine buffers
        if !isStopped() {
            if useWavPlayerFallback && !wavFallbackSamples.isEmpty {
                await playNeuralWavFallback(
                    samples: wavFallbackSamples,
                    sampleRate: wavFallbackRate,
                    model: wavFallbackModel
                )
            } else if playedEngineAudio {
                await drainScheduledEngineAudio()
            }
        }
    }

    // MARK: - AVAudioEngine Streaming Playback

    private func currentEngineRate() -> Int {
        withAudioLock { engineSampleRate }
    }

    private func scheduleOnAudioEngine(samples: [Int16], sampleRate: Int, model: String) -> Bool {
        GeminiTTSClient.configureSharedAudioSession()

        return withAudioLock { () -> Bool in
            guard !audioStopped else { return false }

            if audioEngine == nil || playerNode == nil || audioFormat == nil || engineSampleRate != sampleRate {
                guard let format = AVAudioFormat(
                    commonFormat: .pcmFormatFloat32,
                    sampleRate: Double(sampleRate),
                    channels: 1,
                    interleaved: false
                ) else {
                    return false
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
                    client?.recordDiagnostics(
                        summary: "Gemini Neural (\(model)) [WAV]",
                        error: "AVAudioEngine start failed (using neural WAV playback): \(error.localizedDescription)"
                    )
                    return false
                }

                self.audioEngine = engine
                self.playerNode = node
                self.audioFormat = format
                self.engineSampleRate = sampleRate
            }

            guard let engine = self.audioEngine,
                  let node = self.playerNode,
                  let format = self.audioFormat else {
                return false
            }

            if !engine.isRunning {
                engine.prepare()
                do {
                    try engine.start()
                } catch {
                    client?.recordDiagnostics(
                        summary: "Gemini Neural (\(model)) [WAV]",
                        error: "AVAudioEngine restart failed (using neural WAV playback): \(error.localizedDescription)"
                    )
                    return false
                }
            }
            if !node.isPlaying {
                node.play()
            }

            guard let buffer = AVAudioPCMBuffer(
                pcmFormat: format,
                frameCapacity: AVAudioFrameCount(samples.count)
            ) else {
                return false
            }
            buffer.frameLength = AVAudioFrameCount(samples.count)
            if let ch = buffer.floatChannelData?[0] {
                for i in 0..<samples.count {
                    ch[i] = Float(samples[i]) / 32768.0
                }
            }

            // Explicit non-blocking Swift 5.9 overload (NOT the async scheduleBuffer overload)
            node.scheduleBuffer(buffer, completionHandler: nil)
            return true
        }
    }

    private func drainScheduledEngineAudio() async {
        while !isStopped() {
            let remaining = withStateLock { () -> TimeInterval in
                estimatedPlaybackEnd.timeIntervalSinceNow + 0.14
            }
            if remaining <= 0 { break }
            let sleepSec = min(0.05, remaining)
            try? await Task.sleep(nanoseconds: UInt64(max(0.01, sleepSec) * 1_000_000_000))
        }
    }

    // MARK: - Neural AVAudioPlayer WAV Fallback

    private func playNeuralWavFallback(samples: [Int16], sampleRate: Int, model: String) async {
        guard !samples.isEmpty, !isStopped() else { return }
        GeminiTTSClient.configureSharedAudioSession()

        let wavData = StarkSoundEffects.encodePCM16Wav(samples: samples, sampleRate: sampleRate)
        let startedPlayer: AVAudioPlayer? = withAudioLock {
            guard !audioStopped else { return nil }
            do {
                let player = try AVAudioPlayer(data: wavData)
                player.isMeteringEnabled = true
                player.volume = 1.0
                player.prepareToPlay()
                if !player.play() {
                    try? AVAudioSession.sharedInstance().setActive(true)
                    player.prepareToPlay()
                    guard player.play() else { return nil }
                }
                self.activeWavPlayer = player
                return player
            } catch {
                client?.recordDiagnostics(
                    summary: "Gemini Neural (\(model)) [WAV]",
                    error: "Neural WAV playback failed: \(error.localizedDescription)"
                )
                return nil
            }
        }

        guard let player = startedPlayer else { return }
        let label = model.isEmpty ? "Gemini Neural [WAV]" : "Gemini Neural (\(model)) [WAV]"
        client?.recordDiagnostics(summary: label, error: "")

        let deadline = Date().addingTimeInterval(max(0.4, player.duration + 1.5))
        while !isStopped() && Date() < deadline {
            let sampledDb: Float? = withAudioLock {
                guard !audioStopped, activeWavPlayer === player, player.isPlaying else {
                    return nil
                }
                player.updateMeters()
                return player.averagePower(forChannel: 0)
            }
            guard let db = sampledDb else { break }

            let linear = db <= -60.0 ? 0.0 : pow(10.0, Double(db) / 20.0)
            let scaled = Float(min(1.0, max(0.0, linear * 2.8)))
            onRms(scaled)

            try? await Task.sleep(nanoseconds: 40_000_000)
        }

        withAudioLock {
            if activeWavPlayer === player {
                player.stop()
                activeWavPlayer = nil
            }
        }
        onRms(0)
    }

    // MARK: - Orb RMS Timeline Synchronization

    private func enqueueRmsFrames(samples: [Int16], sampleRate: Int) {
        let now = Date()
        let sliceLen = max(1, sampleRate / 20) // ~50 ms RMS windows
        let (startAt, isImmediate) = withStateLock { () -> (Date, Bool) in
            let start = max(now, estimatedPlaybackEnd)
            return (start, start <= now)
        }

        var frames: [RmsFrame] = []
        frames.reserveCapacity((samples.count / sliceLen) + 1)
        var firstRms: Float? = nil
        var offset = 0
        while offset < samples.count {
            let end = min(samples.count, offset + sliceLen)
            let rms = GeminiTTSClient.computeRms(samples, start: offset, end: end)
            if firstRms == nil { firstRms = rms }
            let playAt = startAt.addingTimeInterval(Double(offset) / Double(sampleRate))
            frames.append(RmsFrame(playAt: playAt, rms: rms))
            offset = end
        }
        let endAt = startAt.addingTimeInterval(Double(samples.count) / Double(sampleRate))

        withStateLock {
            rmsQueue.append(contentsOf: frames)
            estimatedPlaybackEnd = max(estimatedPlaybackEnd, endAt)
        }

        if isImmediate, let initial = firstRms {
            onRms(initial)
        }
    }

    private func startRmsDriverIfNeeded() {
        let alreadyRunning = withStateLock { rmsDriverTask != nil }
        guard !alreadyRunning else { return }

        let task = Task(priority: .utility) { [weak self] in
            while let self, !self.isStopped() {
                let now = Date()
                let nextRms: Float? = self.withStateLock {
                    var latest: Float? = nil
                    var popCount = 0
                    for frame in self.rmsQueue {
                        if frame.playAt <= now {
                            latest = frame.rms
                            popCount += 1
                        } else {
                            break
                        }
                    }
                    if popCount > 0 {
                        self.rmsQueue.removeFirst(popCount)
                    }
                    if latest == nil && self.rmsQueue.isEmpty && now > self.estimatedPlaybackEnd.addingTimeInterval(0.08) {
                        return 0
                    }
                    return latest
                }
                if let rms = nextRms {
                    self.onRms(rms)
                }
                try? await Task.sleep(nanoseconds: 40_000_000)
            }
        }
        withStateLock {
            if rmsDriverTask == nil {
                rmsDriverTask = task
            } else {
                task.cancel()
            }
        }
    }

    private func stopRmsDriver() {
        let task = withStateLock { () -> Task<Void, Never>? in
            let t = rmsDriverTask
            rmsDriverTask = nil
            rmsQueue.removeAll()
            return t
        }
        task?.cancel()
    }

    private func tearDownAudioLocked(markStopped: Bool) {
        withAudioLock {
            if markStopped {
                audioStopped = true
            }
            let node = playerNode
            let engine = audioEngine
            let wavPlayer = activeWavPlayer
            playerNode = nil
            audioEngine = nil
            audioFormat = nil
            engineSampleRate = 0
            activeWavPlayer = nil

            node?.stop()
            engine?.stop()
            if let engine, let node {
                engine.detach(node)
            }
            wavPlayer?.stop()
        }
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

/// Streaming Gemini 3.8 Native Audio TTS (dynamic PCM16 / WAV) with Stark Helmet Intercom DSP,
/// pipelined sentence streaming (`SpeechStreamSession`), model caching, non-streaming fallback,
/// neural `AVAudioPlayer` WAV fallback, and automatic `AVSpeechSynthesizer` offline fallback.
final class GeminiTTSClient: NSObject, AVSpeechSynthesizerDelegate, @unchecked Sendable {
    /// Exact priority order matched to Android (`GeminiTtsClient.kt`) and Windows (`tts_dsp.py`).
    static let defaultTtsModels: [String] = [
        "gemini-3.8-flash-lite-tts",
        "gemini-3.8-flash-tts",
        "gemini-3.1-flash-tts-preview",
        "gemini-2.5-flash-preview-tts"
    ]

    private static let geminiBaseUrl = "https://generativelanguage.googleapis.com/v1beta"

    private let session: URLSession
    private let lock = NSLock()
    private let synthesizer = AVSpeechSynthesizer()
    private var synthContinuation: CheckedContinuation<Void, Never>?
    private var synthToken: UInt64 = 0
    private var isCancelled = false

    private var activeSession: SpeechStreamSession?
    private var _cachedWorkingModel: String?
    private var _lastEngineSummary: String = ""
    private var _lastDiagnosticError: String = ""
    private var _onEngineStatusChanged: (@Sendable (String, String) -> Void)?

    /// Thread-safe summary of the most recent active voice engine
    /// (e.g. `"Gemini Neural (gemini-3.8-flash-lite-tts)"` or `"Offline System Voice"`).
    var lastEngineSummary: String {
        withLock { _lastEngineSummary }
    }

    /// Thread-safe diagnostic error from the most recent failed neural TTS or engine attempt (empty on healthy neural playback).
    var lastDiagnosticError: String {
        withLock { _lastDiagnosticError }
    }

    /// Cached first-working Gemini TTS model so subsequent turns skip retrying unavailable models.
    var cachedWorkingModel: String? {
        withLock { _cachedWorkingModel }
    }

    /// Optional callback invoked whenever `lastEngineSummary` or `lastDiagnosticError` updates.
    var onEngineStatusChanged: (@Sendable (String, String) -> Void)? {
        get { withLock { _onEngineStatusChanged } }
        set { withLock { _onEngineStatusChanged = newValue } }
    }

    override init() {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 28
        cfg.timeoutIntervalForResource = 90
        cfg.httpMaximumConnectionsPerHost = 6
        cfg.waitsForConnectivity = false
        self.session = URLSession(configuration: cfg)
        super.init()
        self.synthesizer.delegate = self
    }

    deinit {
        let cont = withLock { () -> CheckedContinuation<Void, Never>? in
            let c = synthContinuation
            synthContinuation = nil
            return c
        }
        cont?.resume()
    }

    func resetCachedModel() {
        withLock { _cachedWorkingModel = nil }
    }

    /// Configures the unified iOS/iPadOS `.playAndRecord` + `.default` audio session shared with
    /// `VoiceCaptureEngine` and `StarkSoundEffects` so `AVAudioEngine` never crashes from mode conflicts.
    static func configureSharedAudioSession() {
        let audioSession = AVAudioSession.sharedInstance()
        let desiredOptions: AVAudioSession.CategoryOptions = [
            .defaultToSpeaker,
            .allowBluetooth,
            .allowBluetoothA2DP,
            .mixWithOthers
        ]
        let alreadyConfigured = audioSession.category == .playAndRecord
            && audioSession.mode == .default
            && audioSession.categoryOptions.contains(.defaultToSpeaker)
            && audioSession.categoryOptions.contains(.mixWithOthers)
        if !alreadyConfigured {
            do {
                try audioSession.setCategory(.playAndRecord, mode: .default, options: desiredOptions)
            } catch {
                try? audioSession.setCategory(
                    .playAndRecord,
                    mode: .default,
                    options: [.defaultToSpeaker, .allowBluetooth, .mixWithOthers]
                )
            }
        }
        try? audioSession.setActive(true)
    }

    /// Creates a pipelined low-latency speech session that accepts incremental sentences via `enqueue(_:)`,
    /// maintains one continuous `StarkVoiceDSP` + `AVAudioEngine` across sentences, and plays immediately.
    func createStreamSession(
        apiKey: String,
        neuralEnabled: Bool,
        voiceProfile: VoiceProfile,
        language: SpokenLanguage,
        dspEnabled: Bool,
        onRms: @escaping @Sendable (Float) -> Void
    ) -> SpeechStreamSession {
        stopAll()
        withLock {
            isCancelled = false
        }
        let streamSession = SpeechStreamSession(
            client: self,
            apiKey: apiKey,
            neuralEnabled: neuralEnabled,
            voiceProfile: voiceProfile,
            language: language,
            dspEnabled: dspEnabled,
            onRms: onRms
        )
        withLock {
            activeSession = streamSession
        }
        return streamSession
    }

    /// Stops any active streaming session or offline `AVSpeechSynthesizer` utterance immediately.
    func stopAll() {
        let (sessionToStop, contToResume) = withLock { () -> (SpeechStreamSession?, CheckedContinuation<Void, Never>?) in
            isCancelled = true
            synthToken &+= 1
            let s = activeSession
            activeSession = nil
            let c = synthContinuation
            synthContinuation = nil
            return (s, c)
        }

        sessionToStop?.stop()
        if synthesizer.isSpeaking {
            synthesizer.stopSpeaking(at: .immediate)
        }
        contToResume?.resume()
    }

    /// Speaks a complete reply using pipelined sentence streaming for sub-second time-to-first-audio.
    func speak(
        text: String,
        apiKey: String,
        neuralEnabled: Bool,
        voiceProfile: VoiceProfile,
        language: SpokenLanguage,
        dspEnabled: Bool,
        onRms: @escaping @Sendable (Float) -> Void
    ) async {
        let parsed = LanguageDetector.parseAndStripTag(text)
        let clean = SentenceChunker.sanitizeForSpeech(parsed.cleanedText)
        guard !clean.isEmpty else { return }
        let effectiveLanguage = parsed.language ?? language

        let streamSession = createStreamSession(
            apiKey: apiKey,
            neuralEnabled: neuralEnabled,
            voiceProfile: voiceProfile,
            language: effectiveLanguage,
            dspEnabled: dspEnabled,
            onRms: onRms
        )

        let chunker = SentenceChunker()
        for sentence in chunker.push(clean) {
            streamSession.enqueue(sentence)
        }
        if let tail = chunker.flush() {
            streamSession.enqueue(tail)
        }
        await streamSession.finish()
    }

    // MARK: - Internal Streaming & Non-Streaming Gemini TTS Transport

    func orderedModels() -> [String] {
        let cached = withLock { _cachedWorkingModel }
        var list: [String] = []
        if let cached, !cached.isEmpty {
            list.append(cached)
        }
        for model in Self.defaultTtsModels where !list.contains(model) {
            list.append(model)
        }
        return list
    }

    func recordDiagnostics(summary: String, error: String) {
        let callback = withLock { () -> (@Sendable (String, String) -> Void)? in
            _lastEngineSummary = summary
            _lastDiagnosticError = error
            return _onEngineStatusChanged
        }
        callback?(summary, error)
    }

    func clearActiveSessionIfMatching(_ streamSession: SpeechStreamSession) {
        withLock {
            if activeSession === streamSession {
                activeSession = nil
            }
        }
    }

    func stopSystemSynthesizer() {
        let cont = withLock { () -> CheckedContinuation<Void, Never>? in
            synthToken &+= 1
            let c = synthContinuation
            synthContinuation = nil
            return c
        }
        if synthesizer.isSpeaking {
            synthesizer.stopSpeaking(at: .immediate)
        }
        cont?.resume()
    }

    func streamGeminiSpeech(
        apiKey: String,
        text: String,
        voiceName: String,
        language: SpokenLanguage,
        isCancelled checkCancelled: @escaping @Sendable () -> Bool,
        onChunk: @escaping @Sendable (DecodedAudioChunk, String) async -> Void
    ) async -> (succeeded: Bool, modelUsed: String?) {
        let cleanKey = apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanText = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanKey.isEmpty else {
            recordDiagnostics(summary: "Offline System Voice", error: "Gemini API key is empty")
            return (false, nil)
        }
        guard !cleanText.isEmpty else {
            return (false, nil)
        }

        let models = orderedModels()
        var lastError = ""
        var offlineAbort = false

        // Phase 1: Low-latency SSE streaming (:streamGenerateContent?alt=sse)
        for model in models {
            if isClientOrCallCancelled(checkCancelled) { return (false, nil) }

            guard let url = Self.makeEndpointURL(model: model, apiKey: cleanKey, streaming: true) else {
                lastError = "Invalid endpoint URL for \(model)"
                continue
            }

            let payload = Self.buildPayload(model: model, text: cleanText, voiceName: voiceName, language: language)
            guard let body = try? JSONSerialization.data(withJSONObject: payload) else {
                lastError = "Failed to serialize TTS payload for \(model)"
                continue
            }

            var req = URLRequest(url: url)
            req.httpMethod = "POST"
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.setValue("text/event-stream", forHTTPHeaderField: "Accept")
            req.httpBody = body

            var emittedAny = false
            var carryByte: UInt8? = nil

            do {
                let (bytes, response) = try await session.bytes(for: req)
                guard let http = response as? HTTPURLResponse else {
                    lastError = "Non-HTTP response on \(model)"
                    continue
                }

                if !(200...299).contains(http.statusCode) {
                    var errLines: [String] = []
                    for try await errLine in bytes.lines {
                        if isClientOrCallCancelled(checkCancelled) { return (false, nil) }
                        errLines.append(errLine)
                        if errLines.count >= 16 { break }
                    }
                    let errBody = errLines.joined(separator: "\n")
                    let detail = Self.extractApiErrorMessage(from: errBody) ?? String(errBody.prefix(180))
                    let suffix = detail.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "" : ": \(detail)"
                    lastError = "HTTP \(http.statusCode) on \(model)\(suffix)"
                    continue
                }

                var pendingData = ""
                var rawNonSseLines: [String] = []
                var sawSsePrefix = false
                var streamErrorDetail = ""
                var streamSampleRate = 24_000
                var lastUsage: ExtractedTokenUsage? = nil

                for try await line in bytes.lines {
                    if isClientOrCallCancelled(checkCancelled) {
                        if let usage = lastUsage {
                            TokenUsageTracker.emit(model: model, usage: usage)
                        }
                        return (emittedAny, emittedAny ? model : nil)
                    }

                    let trimmed = line.trimmingCharacters(in: .whitespaces)
                    if trimmed.hasPrefix("data:") {
                        sawSsePrefix = true
                        let piece = String(trimmed.dropFirst(5)).trimmingCharacters(in: .whitespaces)
                        if piece.isEmpty || piece == "[DONE]" {
                            pendingData = ""
                            continue
                        }

                        let candidate = pendingData.isEmpty ? piece : (pendingData + "\n" + piece)
                        let extracted = Self.extractAudioChunksSinglePass(
                            from: candidate,
                            carryByte: carryByte,
                            defaultSampleRate: streamSampleRate
                        )
                        if extracted.validJSON {
                            pendingData = ""
                            carryByte = extracted.carryByte
                            if let u = extracted.usage {
                                lastUsage = u
                            }
                            if extracted.chunks.isEmpty, let apiErr = extracted.apiError {
                                streamErrorDetail = apiErr
                            }
                            for chunk in extracted.chunks where !chunk.samples.isEmpty {
                                streamSampleRate = chunk.sampleRate
                                if !emittedAny {
                                    emittedAny = true
                                    withLock { _cachedWorkingModel = model }
                                    recordDiagnostics(summary: "Gemini Neural (\(model))", error: "")
                                }
                                await onChunk(chunk, model)
                            }
                        } else if candidate.count < 8_000_000 {
                            pendingData = candidate
                        } else {
                            pendingData = ""
                        }
                    } else if !sawSsePrefix {
                        if !trimmed.hasPrefix("event:") && !trimmed.hasPrefix("id:") && !trimmed.hasPrefix("retry:") && !trimmed.hasPrefix(":") {
                            if rawNonSseLines.count < 2_000 {
                                rawNonSseLines.append(line)
                            }
                        }
                    }
                }

                // Attempt to flush any trailing multi-chunk JSON or non-SSE body returned on HTTP 200
                if !emittedAny && !pendingData.isEmpty {
                    let extracted = Self.extractAudioChunksSinglePass(
                        from: pendingData,
                        carryByte: carryByte,
                        defaultSampleRate: streamSampleRate
                    )
                    if let u = extracted.usage {
                        lastUsage = u
                    }
                    for chunk in extracted.chunks where !chunk.samples.isEmpty {
                        streamSampleRate = chunk.sampleRate
                        if !emittedAny {
                            emittedAny = true
                            withLock { _cachedWorkingModel = model }
                            recordDiagnostics(summary: "Gemini Neural (\(model))", error: "")
                        }
                        await onChunk(chunk, model)
                    }
                    if !emittedAny, let apiErr = extracted.apiError {
                        streamErrorDetail = apiErr
                    }
                }

                if !emittedAny && !rawNonSseLines.isEmpty {
                    let joined = rawNonSseLines.joined(separator: "\n")
                    let extracted = Self.extractAudioChunksSinglePass(
                        from: joined,
                        carryByte: nil,
                        defaultSampleRate: streamSampleRate
                    )
                    if let u = extracted.usage {
                        lastUsage = u
                    }
                    for chunk in extracted.chunks where !chunk.samples.isEmpty {
                        if !emittedAny {
                            emittedAny = true
                            withLock { _cachedWorkingModel = model }
                            recordDiagnostics(summary: "Gemini Neural (\(model))", error: "")
                        }
                        await onChunk(chunk, model)
                    }
                    if !emittedAny, let apiErr = extracted.apiError {
                        streamErrorDetail = apiErr
                    }
                }

                if let usage = lastUsage {
                    TokenUsageTracker.emit(model: model, usage: usage)
                }

                if emittedAny {
                    return (true, model)
                }

                lastError = streamErrorDetail.isEmpty
                    ? "SSE stream returned no audio on \(model)"
                    : "SSE error on \(model): \(streamErrorDetail)"
            } catch is CancellationError {
                return (false, nil)
            } catch {
                if isClientOrCallCancelled(checkCancelled) { return (false, nil) }
                if let urlErr = error as? URLError {
                    if urlErr.code == .cancelled {
                        return (false, nil)
                    }
                    lastError = "Network error on \(model): \(urlErr.localizedDescription)"
                    if urlErr.code == .notConnectedToInternet
                        || urlErr.code == .dataNotAllowed
                        || urlErr.code == .cannotFindHost {
                        offlineAbort = true
                        break
                    }
                } else {
                    lastError = "Stream error on \(model): \(error.localizedDescription)"
                }
            }
        }

        // Phase 2: Non-streaming :generateContent fallback if SSE yielded no audio (matches Android)
        if !offlineAbort && !isClientOrCallCancelled(checkCancelled) {
            let batch = await synthesizeNonStreaming(
                apiKey: cleanKey,
                text: cleanText,
                voiceName: voiceName,
                language: language,
                isCancelled: checkCancelled
            )
            if let model = batch.modelUsed, !batch.chunks.isEmpty {
                withLock { _cachedWorkingModel = model }
                recordDiagnostics(summary: "Gemini Neural (\(model))", error: "")
                for chunk in batch.chunks where !chunk.samples.isEmpty {
                    if isClientOrCallCancelled(checkCancelled) { return (true, model) }
                    await onChunk(chunk, model)
                }
                return (true, model)
            }
            if !batch.lastError.isEmpty {
                lastError = batch.lastError
            }
        }

        if !isClientOrCallCancelled(checkCancelled) {
            recordDiagnostics(
                summary: "Offline System Voice",
                error: lastError.isEmpty ? "All Gemini TTS models failed" : lastError
            )
        }
        return (false, nil)
    }

    private func synthesizeNonStreaming(
        apiKey: String,
        text: String,
        voiceName: String,
        language: SpokenLanguage,
        isCancelled checkCancelled: @escaping @Sendable () -> Bool
    ) async -> (chunks: [DecodedAudioChunk], modelUsed: String?, lastError: String) {
        let models = orderedModels()
        var lastError = ""

        for model in models {
            if isClientOrCallCancelled(checkCancelled) { return ([], nil, "") }
            guard let url = Self.makeEndpointURL(model: model, apiKey: apiKey, streaming: false) else {
                continue
            }
            let payload = Self.buildPayload(model: model, text: text, voiceName: voiceName, language: language)
            guard let body = try? JSONSerialization.data(withJSONObject: payload) else {
                continue
            }

            var req = URLRequest(url: url)
            req.httpMethod = "POST"
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.setValue("application/json", forHTTPHeaderField: "Accept")
            req.httpBody = body

            do {
                let (data, response) = try await session.data(for: req)
                guard let http = response as? HTTPURLResponse else {
                    lastError = "Non-HTTP response on \(model) (:generateContent)"
                    continue
                }
                let bodyStr = String(data: data, encoding: .utf8) ?? ""
                if !(200...299).contains(http.statusCode) {
                    let detail = Self.extractApiErrorMessage(from: bodyStr) ?? String(bodyStr.prefix(180))
                    let suffix = detail.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "" : ": \(detail)"
                    lastError = "HTTP \(http.statusCode) on \(model) (:generateContent)\(suffix)"
                    continue
                }

                let extracted = Self.extractAudioChunksSinglePass(
                    from: bodyStr,
                    carryByte: nil,
                    defaultSampleRate: 24_000
                )
                if let usage = extracted.usage {
                    TokenUsageTracker.emit(model: model, usage: usage)
                }
                let nonEmpty = extracted.chunks.filter { !$0.samples.isEmpty }
                if !nonEmpty.isEmpty {
                    return (nonEmpty, model, "")
                }
                lastError = "Empty audio in :generateContent response on \(model)"
            } catch is CancellationError {
                return ([], nil, "")
            } catch {
                if isClientOrCallCancelled(checkCancelled) { return ([], nil, "") }
                if let urlErr = error as? URLError, urlErr.code == .cancelled {
                    return ([], nil, "")
                }
                lastError = "Fallback error on \(model): \(error.localizedDescription)"
            }
        }

        return ([], nil, lastError)
    }

    // MARK: - Offline AVSpeechSynthesizer Fallback

    func speakSystemFallback(
        text: String,
        language: SpokenLanguage,
        isCancelled checkCancelled: @escaping @Sendable () -> Bool,
        onRms: @escaping @Sendable (Float) -> Void
    ) async {
        guard !isClientOrCallCancelled(checkCancelled) else { return }

        let utterance = AVSpeechUtterance(string: text)
        utterance.voice = Self.preferredSystemVoice(for: language)
        utterance.rate = 0.51
        utterance.pitchMultiplier = 0.90

        onRms(0.28)
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            let (shouldSpeak, token, staleCont) = withLock { () -> (Bool, UInt64, CheckedContinuation<Void, Never>?) in
                if isCancelled || checkCancelled() {
                    return (false, synthToken, nil)
                }
                synthToken &+= 1
                let myToken = synthToken
                let previous = synthContinuation
                synthContinuation = cont
                return (true, myToken, previous)
            }
            staleCont?.resume()
            guard shouldSpeak else {
                cont.resume()
                return
            }

            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                let stillValid = self.withLock {
                    !self.isCancelled && self.synthToken == token && !checkCancelled()
                }
                if stillValid {
                    self.synthesizer.speak(utterance)
                } else {
                    let pending = self.withLock { () -> CheckedContinuation<Void, Never>? in
                        guard self.synthToken == token else { return nil }
                        let c = self.synthContinuation
                        self.synthContinuation = nil
                        return c
                    }
                    pending?.resume()
                }
            }
        }
        onRms(0)
    }

    func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) {
        let cont = withLock { () -> CheckedContinuation<Void, Never>? in
            let c = synthContinuation
            synthContinuation = nil
            return c
        }
        cont?.resume()
    }

    func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance) {
        let cont = withLock { () -> CheckedContinuation<Void, Never>? in
            let c = synthContinuation
            synthContinuation = nil
            return c
        }
        cont?.resume()
    }

    // MARK: - Payload, WAV & SSE Parsing Helpers

    /// Gemini 3.x / 4.x TTS models accept `speechConfig.languageCode` (`en-GB` / `de-DE`); omit on 2.5 fallbacks.
    static func supportsTtsLanguageCode(model: String) -> Bool {
        let raw = model.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let bare = raw.hasPrefix("models/") ? String(raw.dropFirst(7)) : raw
        return bare.hasPrefix("gemini-3") || bare.hasPrefix("gemini-4")
    }

    static func buildPayload(model: String, text: String, voiceName: String, language: SpokenLanguage) -> [String: Any] {
        let rawLower = model.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let lower = rawLower.hasPrefix("models/") ? String(rawLower.dropFirst(7)) : rawLower
        let isGen38 = lower.hasPrefix("gemini-3.8") || lower.hasPrefix("gemini-4")
        let part: [String: Any]
        if isGen38 {
            let style = language == .german
                ? "kultiviertes, klares Standard-Hochdeutsch eines vornehmen deutschen KI-Butlers im Kinostil; ruhige souveräne Betonung ohne amerikanischen Akzent, präzise Artikulation, natürliche Aussprache moderner englischer Lehnwörter wie YouTube, Spotify, WhatsApp und iPad sowie natürlicher deutscher Uhrzeiten und Zahlen"
                : "refined London British English Received Pronunciation male AI butler, crisp non-rhotic diction, calm, articulate, composed cinematic pacing, strictly UK British accent"
            part = ["text": text, "speechMetadata": ["style": style]]
        } else {
            let prefix = language == .german
                ? "Kultivierter, ruhiger deutscher KI-Butler (J.A.R.V.I.S.) in klarem Standard-Hochdeutsch ohne amerikanischen Akzent, mit natürlicher Aussprache moderner Lehnwörter (YouTube, Spotify, WhatsApp, iPad) und deutscher Uhrzeiten und Zahlen. Lies nur:\n"
                : "Refined London British English (Received Pronunciation) male AI butler (J.A.R.V.I.S.), calm, crisp, strictly UK British accent. Read only:\n"
            part = ["text": prefix + text]
        }
        var speechConfig: [String: Any] = [
            "voiceConfig": [
                "prebuiltVoiceConfig": ["voiceName": voiceName]
            ]
        ]
        if supportsTtsLanguageCode(model: lower) {
            speechConfig["languageCode"] = language == .german ? "de-DE" : "en-GB"
        }
        return [
            "contents": [["role": "user", "parts": [part]]],
            "generationConfig": [
                "responseModalities": ["AUDIO"],
                "speechConfig": speechConfig
            ]
        ]
    }

    /// Parses dynamic `rate=<Hz>` from an inlineData `mimeType` string (defaulting to `defaultRate`, 24,000 Hz).
    static func parseSampleRate(from mimeType: String, defaultRate: Int = 24_000) -> Int {
        guard !mimeType.isEmpty,
              let regex = try? NSRegularExpression(pattern: "rate=(\\d+)", options: [.caseInsensitive]) else {
            return defaultRate
        }
        let range = NSRange(mimeType.startIndex..<mimeType.endIndex, in: mimeType)
        if let match = regex.firstMatch(in: mimeType, options: [], range: range),
           match.numberOfRanges >= 2,
           let numRange = Range(match.range(at: 1), in: mimeType),
           let rate = Int(mimeType[numRange]),
           (8_000...96_000).contains(rate) {
            return rate
        }
        return defaultRate
    }

    /// Parses a RIFF/WAV container, reading sample rate from the `fmt ` chunk (bytes 24..27 in standard headers),
    /// stripping the WAV header, and downmixing multi-channel PCM16 audio to mono if needed.
    static func decodeWavData(_ wav: Data) -> DecodedAudioChunk? {
        let bytes = [UInt8](wav)
        guard bytes.count >= 44 else { return nil }
        // Verify "RIFF" magic
        guard bytes[0] == 0x52, bytes[1] == 0x49, bytes[2] == 0x46, bytes[3] == 0x46 else {
            return nil
        }

        func readUInt16LE(_ offset: Int) -> UInt16 {
            UInt16(bytes[offset]) | (UInt16(bytes[offset + 1]) << 8)
        }

        func readUInt32LE(_ offset: Int) -> UInt32 {
            UInt32(bytes[offset])
                | (UInt32(bytes[offset + 1]) << 8)
                | (UInt32(bytes[offset + 2]) << 16)
                | (UInt32(bytes[offset + 3]) << 24)
        }

        // Standard 44-byte WAV header stores sample rate at bytes 24..27 (little-endian UInt32)
        let headerRate = Int(readUInt32LE(24))
        var sampleRate = (8_000...96_000).contains(headerRate) ? headerRate : 24_000
        var channels = 1
        var bitsPerSample = 16
        var dataStart: Int? = nil
        var dataSize = 0

        var pos = 12
        while pos + 8 <= bytes.count {
            let chunkId = String(bytes: bytes[pos..<(pos + 4)], encoding: .ascii) ?? ""
            let rawChunkSize = readUInt32LE(pos + 4)
            let chunkData = pos + 8

            if chunkId == "fmt " && chunkData + 16 <= bytes.count {
                let parsedChannels = Int(readUInt16LE(chunkData + 2))
                if (1...8).contains(parsedChannels) {
                    channels = parsedChannels
                }
                let parsedRate = Int(readUInt32LE(chunkData + 4))
                if (8_000...96_000).contains(parsedRate) {
                    sampleRate = parsedRate
                }
                let parsedBits = Int(readUInt16LE(chunkData + 14))
                if parsedBits > 0 {
                    bitsPerSample = parsedBits
                }
            } else if chunkId == "data" {
                dataStart = chunkData
                let available = bytes.count - chunkData
                if rawChunkSize == 0 || rawChunkSize == 0xFFFF_FFFF {
                    dataSize = available
                } else {
                    dataSize = min(available, Int(rawChunkSize))
                }
                break
            }

            if rawChunkSize > UInt32(bytes.count) {
                break
            }
            let step = Int(rawChunkSize)
            pos = chunkData + step + (step & 1)
        }

        let startOffset = dataStart ?? 44
        let byteCount = dataStart != nil ? dataSize : (bytes.count - 44)
        guard bitsPerSample == 16, startOffset < bytes.count, byteCount >= 2 else {
            return nil
        }

        let pcmData = Data(bytes[startOffset..<(startOffset + byteCount)])
        let rawSamples = pcmBytesToInt16LittleEndian(pcmData)
        guard !rawSamples.isEmpty else { return nil }

        let monoSamples: [Int16]
        if channels <= 1 {
            monoSamples = rawSamples
        } else {
            let frames = rawSamples.count / channels
            var mixed = [Int16](repeating: 0, count: frames)
            for f in 0..<frames {
                var sum = 0
                for c in 0..<channels {
                    sum += Int(rawSamples[f * channels + c])
                }
                mixed[f] = Int16(max(-32768, min(32767, sum / channels)))
            }
            monoSamples = mixed
        }

        return DecodedAudioChunk(samples: monoSamples, sampleRate: sampleRate)
    }

    /// Extracts decoded PCM16 chunks + dynamic sample rates from a Gemini SSE JSON object or JSON array,
    /// stripping RIFF/WAV headers and carrying odd bytes across streaming chunk boundaries.
    static func extractAudioChunks(
        from jsonStr: String,
        carryByte: UInt8? = nil
    ) -> (chunks: [DecodedAudioChunk], carryByte: UInt8?) {
        let parsed = extractAudioChunksSinglePass(from: jsonStr, carryByte: carryByte, defaultSampleRate: 24_000)
        return (parsed.chunks, parsed.carryByte)
    }

    private static func extractAudioChunksSinglePass(
        from jsonStr: String,
        carryByte: UInt8?,
        defaultSampleRate: Int
    ) -> (validJSON: Bool, chunks: [DecodedAudioChunk], carryByte: UInt8?, apiError: String?, usage: ExtractedTokenUsage?) {
        guard let data = jsonStr.data(using: .utf8),
              let parsed = try? JSONSerialization.jsonObject(with: data) else {
            return (false, [], carryByte, nil, nil)
        }

        let roots: [[String: Any]]
        if let single = parsed as? [String: Any] {
            roots = [single]
        } else if let array = parsed as? [[String: Any]] {
            roots = array
        } else {
            return (true, [], carryByte, nil, nil)
        }

        var out: [DecodedAudioChunk] = []
        var carry = carryByte
        var apiError: String? = nil
        var activeDefaultRate = defaultSampleRate
        var latestUsage: ExtractedTokenUsage? = nil

        for root in roots {
            if let u = TokenUsageTracker.extractGeminiUsage(from: root) {
                latestUsage = u
            }
            if apiError == nil,
               let err = root["error"] as? [String: Any],
               let msg = err["message"] as? String,
               !msg.isEmpty {
                apiError = msg
            }

            guard let candidates = root["candidates"] as? [[String: Any]] else { continue }
            for candidate in candidates {
                guard let content = candidate["content"] as? [String: Any],
                      let parts = content["parts"] as? [[String: Any]] else { continue }
                for part in parts {
                    guard let inline = (part["inlineData"] as? [String: Any]) ?? (part["inline_data"] as? [String: Any]),
                          let b64 = inline["data"] as? String,
                          !b64.isEmpty,
                          let decoded = Data(base64Encoded: b64, options: .ignoreUnknownCharacters),
                          !decoded.isEmpty else {
                        continue
                    }

                    let mime = (inline["mimeType"] as? String) ?? (inline["mime_type"] as? String) ?? ""
                    let isRiff: Bool
                    if decoded.count >= 4 {
                        let magic = [UInt8](decoded.prefix(4))
                        isRiff = magic[0] == 0x52 && magic[1] == 0x49 && magic[2] == 0x46 && magic[3] == 0x46
                    } else {
                        isRiff = false
                    }

                    // Properly decode & strip RIFF/WAV header whenever bytes start with "RIFF" (even if mimeType omits "wav"),
                    // while allowing non-RIFF continuation chunks under "audio/wav" to decode cleanly as raw PCM16.
                    if isRiff && decoded.count >= 44 {
                        if let wavChunk = decodeWavData(decoded) {
                            activeDefaultRate = wavChunk.sampleRate
                            out.append(wavChunk)
                        }
                        carry = nil
                        continue
                    }

                    let rate = parseSampleRate(from: mime, defaultRate: activeDefaultRate)
                    var combined = Data()
                    if let c = carry {
                        combined.append(c)
                        carry = nil
                    }
                    combined.append(decoded)
                    if combined.count % 2 == 1 {
                        carry = combined.removeLast()
                    }
                    if combined.count >= 2 {
                        let samples = pcmBytesToInt16LittleEndian(combined)
                        if !samples.isEmpty {
                            activeDefaultRate = rate
                            out.append(DecodedAudioChunk(samples: samples, sampleRate: rate))
                        }
                    }
                }
            }
        }

        return (true, out, carry, apiError, latestUsage)
    }

    /// Backward-compatible helper returning raw little-endian PCM16 bytes with any RIFF/WAV header stripped.
    static func extractInlineAudioBytes(from jsonStr: String) -> Data {
        let extracted = extractAudioChunks(from: jsonStr, carryByte: nil)
        guard !extracted.chunks.isEmpty else { return Data() }
        let totalSamples = extracted.chunks.reduce(0) { $0 + $1.samples.count }
        var out = Data(capacity: totalSamples * 2)
        for chunk in extracted.chunks {
            for sample in chunk.samples {
                var le = sample.littleEndian
                Swift.withUnsafeBytes(of: &le) { out.append(contentsOf: $0) }
            }
        }
        return out
    }

    static func extractApiErrorMessage(from rawBody: String) -> String? {
        guard let data = rawBody.data(using: .utf8),
              let parsed = try? JSONSerialization.jsonObject(with: data) else {
            return nil
        }
        if let dict = parsed as? [String: Any],
           let err = dict["error"] as? [String: Any],
           let msg = err["message"] as? String,
           !msg.isEmpty {
            return msg
        }
        if let arr = parsed as? [[String: Any]],
           let first = arr.first,
           let err = first["error"] as? [String: Any],
           let msg = err["message"] as? String,
           !msg.isEmpty {
            return msg
        }
        return nil
    }

    static func pcmBytesToInt16LittleEndian(_ data: Data) -> [Int16] {
        let evenCount = data.count & ~1
        guard evenCount >= 2 else { return [] }
        let sampleCount = evenCount / 2
        var out = [Int16](repeating: 0, count: sampleCount)
        data.withUnsafeBytes { rawBuf in
            guard let base = rawBuf.bindMemory(to: UInt8.self).baseAddress else { return }
            for i in 0..<sampleCount {
                let lo = UInt16(base[i * 2])
                let hi = UInt16(base[i * 2 + 1])
                out[i] = Int16(bitPattern: lo | (hi << 8))
            }
        }
        return out
    }

    static func computeRms(_ samples: [Int16], start: Int = 0, end: Int? = nil) -> Float {
        let lo = max(0, start)
        let hi = min(samples.count, end ?? samples.count)
        let count = hi - lo
        guard count > 0 else { return 0 }
        var sumSq: Double = 0
        for i in lo..<hi {
            let f = Double(samples[i]) / 32768.0
            sumSq += f * f
        }
        return Float(min(1.0, sqrt(sumSq / Double(count)) * 3.5))
    }

    // MARK: - Private Utilities

    private static func makeEndpointURL(model: String, apiKey: String, streaming: Bool) -> URL? {
        let action = streaming ? "streamGenerateContent" : "generateContent"
        guard var comps = URLComponents(string: "\(geminiBaseUrl)/models/\(model):\(action)") else {
            return nil
        }
        var items: [URLQueryItem] = []
        if streaming {
            items.append(URLQueryItem(name: "alt", value: "sse"))
        }
        items.append(URLQueryItem(name: "key", value: apiKey))
        comps.queryItems = items
        return comps.url
    }

    private static func preferredSystemVoice(for language: SpokenLanguage) -> AVSpeechSynthesisVoice? {
        let targetLocale = language.localeIdentifier.lowercased()
        let langPrefix = language == .german ? "de" : "en"
        let preferredNames: [String] = language == .german
            ? ["markus", "martin", "viktor", "yannick"]
            : ["daniel", "arthur", "oliver", "jamie", "gordon"]

        let candidates = AVSpeechSynthesisVoice.speechVoices().filter {
            $0.language.lowercased().hasPrefix(langPrefix)
        }
        let best = candidates.max { a, b in
            voiceScore(a, targetLocale: targetLocale, preferredNames: preferredNames)
                < voiceScore(b, targetLocale: targetLocale, preferredNames: preferredNames)
        }
        return best ?? AVSpeechSynthesisVoice(language: language.localeIdentifier)
    }

    private static func voiceScore(
        _ voice: AVSpeechSynthesisVoice,
        targetLocale: String,
        preferredNames: [String]
    ) -> Int {
        var score = 0
        if voice.language.lowercased() == targetLocale {
            score += 200
        }
        switch voice.quality {
        case .premium: score += 150
        case .enhanced: score += 100
        default: break
        }
        let lowerName = voice.name.lowercased()
        if preferredNames.contains(where: { lowerName.contains($0) }) {
            score += 80
        }
        if voice.gender == .male {
            score += 50
        } else if voice.gender == .female {
            score -= 40
        }
        return score
    }

    private func isClientOrCallCancelled(_ checkCancelled: @Sendable () -> Bool) -> Bool {
        withLock { isCancelled } || checkCancelled() || Task.isCancelled
    }

    private func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }
}
