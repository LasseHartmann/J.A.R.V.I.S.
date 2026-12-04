import AVFoundation
import Foundation
import Speech

/// Handles 16 kHz VAD voice utterance recording AND resilient on-device / adaptive Apple Speech
/// recognition for foreground wake phrases + instant bilingual Cancel kill-switch.
final class VoiceCaptureEngine: @unchecked Sendable {
    private static let sessionLock = NSLock()
    private static var sharedSessionConfigured = false
    private static let rollingRefreshIntervalSec: TimeInterval = 45.0
    private static let quickFailureThresholdSec: TimeInterval = 2.5

    private let lock = NSLock()
    private let monitorQueue = DispatchQueue(label: "com.jarvis.ios.voice.monitor", qos: .userInitiated)

    // Utterance capture state
    private var captureEngine: AVAudioEngine?
    private var captureCancelled = false
    private var captureInProgress = false

    // Resilient foreground wake phrase & cancel monitor state
    private var monitorEngine: AVAudioEngine?
    private var recognitionRequest: SFSpeechAudioBufferRecognitionRequest?
    private var recognitionTask: SFSpeechRecognitionTask?
    private var monitorActive = false
    private var lastTriggerAt: Date = .distantPast

    private var monitorGeneration: UInt64 = 0
    private var isMonitorDesired = false
    private var desiredMonitorMode: MonitorMode?
    private var desiredLanguageMode: LanguageMode = .bilingualEnDe
    private var desiredOnTriggered: (@Sendable (String) -> Void)?

    private var restartWorkItem: DispatchWorkItem?
    private var rollingRefreshWorkItem: DispatchWorkItem?

    // Adaptive fallback & diagnostics state
    private var consecutiveFailures = 0
    private var sessionStartedAt: Date = .distantPast
    private var forceDisableOnDevice = false
    private var currentSessionUsedOnDevice = false
    private var currentRecognizerLocaleId = ""
    private var candidateLocaleOffset = 0
    private var lastLanguageModeConfigured: LanguageMode?
    private var lastMonitorStatus = ""
    private var lastNotifiedActive: Bool?
    private var lastNotifiedStatus: String?
    private var _onMonitorStateChanged: (@Sendable (Bool, String) -> Void)?

    private var notificationObservers: [NSObjectProtocol] = []

    enum MonitorMode: Equatable, Sendable {
        case wakePhrase(WakePhrase)
        case cancelKillSwitch
    }

    private enum SessionEndReason {
        case rollingRefresh
        case finalResult
        case recognitionError
        case startupFailure(String)
        case interruptionEnded
        case routeChanged
    }

    init() {
        registerAudioSessionObservers()
    }

    deinit {
        stopMonitorInternal(notifyStopped: false)
        cancelActiveCapture()
        for observer in notificationObservers {
            NotificationCenter.default.removeObserver(observer)
        }
        notificationObservers.removeAll()
    }

    // MARK: - Live Monitor Diagnostics & Callbacks

    /// Called whenever foreground wake / cancel listening changes armed state or hits a permission block.
    var onMonitorStateChanged: (@Sendable (Bool, String) -> Void)? {
        get {
            lock.lock()
            defer { lock.unlock() }
            return _onMonitorStateChanged
        }
        set {
            lock.lock()
            _onMonitorStateChanged = newValue
            let active = monitorActive
            let status = lastMonitorStatus
            lock.unlock()
            if !status.isEmpty {
                newValue?(active, status)
            }
        }
    }

    var isMonitorActive: Bool {
        lock.lock()
        defer { lock.unlock() }
        return monitorActive
    }

    var currentMonitorStatus: String {
        lock.lock()
        defer { lock.unlock() }
        return lastMonitorStatus
    }

    var isUsingOnDeviceRecognition: Bool {
        lock.lock()
        defer { lock.unlock() }
        return currentSessionUsedOnDevice
    }

    var activeRecognizerLocaleId: String {
        lock.lock()
        defer { lock.unlock() }
        return currentRecognizerLocaleId
    }

    // MARK: - Permissions (iOS 17+)

    static func isMicrophonePermissionGranted() -> Bool {
        AVAudioApplication.shared.recordPermission == .granted
    }

    static func isSpeechPermissionGranted() -> Bool {
        SFSpeechRecognizer.authorizationStatus() == .authorized
    }

    /// Requests iOS 17+ Microphone record permission asynchronously.
    static func requestMicrophonePermission() async -> Bool {
        switch AVAudioApplication.shared.recordPermission {
        case .granted:
            return true
        case .denied:
            return false
        case .undetermined:
            return await AVAudioApplication.requestRecordPermission()
        @unknown default:
            return await AVAudioApplication.requestRecordPermission()
        }
    }

    /// Requests Apple Speech Recognition authorization asynchronously.
    static func requestSpeechPermission() async -> Bool {
        switch SFSpeechRecognizer.authorizationStatus() {
        case .authorized:
            return true
        case .denied, .restricted:
            return false
        case .notDetermined:
            return await withCheckedContinuation { cont in
                SFSpeechRecognizer.requestAuthorization { status in
                    cont.resume(returning: status == .authorized)
                }
            }
        @unknown default:
            return false
        }
    }

    // MARK: - Unified Shared AVAudioSession

    /// Configures a single unified `.playAndRecord` / `.default` audio session shared across
    /// VoiceCaptureEngine, GeminiTTSClient, and StarkSoundEffects so engines never fight each other.
    @discardableResult
    static func configureSharedAudioSession(forceReconfigure: Bool = false) -> Bool {
        sessionLock.lock()
        defer { sessionLock.unlock() }

        let audioSession = AVAudioSession.sharedInstance()
        let desiredOptions: AVAudioSession.CategoryOptions = [
            .defaultToSpeaker,
            .allowBluetooth,
            .allowBluetoothA2DP,
            .mixWithOthers
        ]
        let needsCategoryUpdate = forceReconfigure
            || !sharedSessionConfigured
            || audioSession.category != .playAndRecord
            || audioSession.mode != .default
            || !audioSession.categoryOptions.contains(desiredOptions)

        do {
            if needsCategoryUpdate {
                try audioSession.setCategory(
                    .playAndRecord,
                    mode: .default,
                    options: desiredOptions
                )
            }
            try audioSession.setActive(true, options: [])
            sharedSessionConfigured = true
            return true
        } catch {
            do {
                try audioSession.setCategory(
                    .playAndRecord,
                    mode: .default,
                    options: [.defaultToSpeaker, .mixWithOthers]
                )
                try audioSession.setActive(true, options: [])
                sharedSessionConfigured = true
                return true
            } catch {
                sharedSessionConfigured = false
                return false
            }
        }
    }

    // MARK: - Utterance Recording (16 kHz Mono PCM16 WAV with VAD)

    func cancelActiveCapture() {
        lock.lock()
        captureCancelled = true
        let eng = captureEngine
        captureEngine = nil
        lock.unlock()
        eng?.inputNode.removeTap(onBus: 0)
        eng?.stop()
    }

    private final class CaptureBufferState: @unchecked Sendable {
        private let lock = NSLock()
        var converter: AVAudioConverter
        var samples: [Int16] = []
        var speechStarted = false
        var lastVoiceTime = Date()
        let startTime = Date()
        var done = false

        init(converter: AVAudioConverter) {
            self.converter = converter
        }

        func withLock<T>(_ body: (CaptureBufferState) -> T) -> T {
            lock.lock()
            defer { lock.unlock() }
            return body(self)
        }
    }

    private func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }

    /// Captures a single spoken utterance via VAD and returns 16 kHz mono 16-bit WAV bytes.
    func captureUtteranceWAV(
        maxDurationSec: Double = 11.0,
        startTimeoutSec: Double = 4.8,
        silenceTailSec: Double = 0.78,
        onRms: @escaping @Sendable (Float) -> Void
    ) async -> Data? {
        stopMonitor()

        let micPerm = AVAudioApplication.shared.recordPermission
        if micPerm == .undetermined {
            let granted = await Self.requestMicrophonePermission()
            if !granted {
                notifyMonitorState(active: false, status: "Microphone permission required")
                return nil
            }
        } else if micPerm != .granted {
            notifyMonitorState(active: false, status: "Microphone permission required")
            return nil
        }

        withLock {
            captureCancelled = false
            captureInProgress = true
        }
        defer {
            withLock {
                captureInProgress = false
            }
        }

        guard Self.configureSharedAudioSession() else {
            notifyMonitorState(active: false, status: "Audio session unavailable")
            return nil
        }

        let engine = AVAudioEngine()
        let inputNode = engine.inputNode
        let hwFormat = inputNode.outputFormat(forBus: 0)
        guard hwFormat.sampleRate > 0 && hwFormat.channelCount > 0 else {
            notifyMonitorState(active: false, status: "Audio input unavailable")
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

        let bufState = CaptureBufferState(converter: initialConverter)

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
            onRms(min(1.0, rms * 6.0))

            let now = Date()
            bufState.withLock { state in
                if rms > 0.018 {
                    state.speechStarted = true
                    state.lastVoiceTime = now
                }
                if state.speechStarted || state.samples.count < 8_000 {
                    state.samples.append(contentsOf: chunk)
                    if !state.speechStarted && state.samples.count > 8_000 {
                        state.samples.removeFirst(state.samples.count - 8_000)
                    }
                }
                let elapsed = now.timeIntervalSince(state.startTime)
                if state.speechStarted && now.timeIntervalSince(state.lastVoiceTime) >= silenceTailSec && state.samples.count > 4_800 {
                    state.done = true
                } else if !state.speechStarted && elapsed >= startTimeoutSec {
                    state.done = true
                } else if elapsed >= maxDurationSec {
                    state.done = true
                }
            }
        }

        let registered = withLock { () -> Bool in
            if captureCancelled { return false }
            self.captureEngine = engine
            return true
        }
        if !registered {
            inputNode.removeTap(onBus: 0)
            return nil
        }

        engine.prepare()
        do {
            try engine.start()
        } catch {
            withLock {
                if self.captureEngine === engine { self.captureEngine = nil }
            }
            inputNode.removeTap(onBus: 0)
            return nil
        }

        while true {
            try? await Task.sleep(nanoseconds: 50_000_000)
            let cancelled = withLock { captureCancelled }
            let finished = bufState.withLock { $0.done }
            if cancelled || finished || Task.isCancelled { break }
        }

        let (wasCancelled, shouldStop) = withLock { () -> (Bool, Bool) in
            let cancelled = captureCancelled || Task.isCancelled
            let stop = self.captureEngine === engine
            if stop { self.captureEngine = nil }
            return (cancelled, stop)
        }
        if shouldStop {
            inputNode.removeTap(onBus: 0)
            engine.stop()
        }
        onRms(0)

        let (captured, hadSpeech) = bufState.withLock { ($0.samples, $0.speechStarted) }

        guard !wasCancelled, hadSpeech, captured.count >= 4_000 else {
            return nil
        }
        return StarkSoundEffects.encodePCM16Wav(samples: captured, sampleRate: 16_000)
    }

    // MARK: - Resilient On-Device / Adaptive Wake Phrase & Instant Cancel Monitor

    func startMonitor(
        mode: MonitorMode,
        languageMode: LanguageMode,
        onTriggered: @escaping @Sendable (String) -> Void
    ) {
        guard AVAudioApplication.shared.recordPermission == .granted else {
            stopMonitorInternal(notifyStopped: false)
            notifyMonitorState(active: false, status: "Microphone permission required")
            return
        }
        guard SFSpeechRecognizer.authorizationStatus() == .authorized else {
            stopMonitorInternal(notifyStopped: false)
            let auth = SFSpeechRecognizer.authorizationStatus()
            let msg = auth == .restricted ? "Speech recognition restricted" : "Speech recognition permission required"
            notifyMonitorState(active: false, status: msg)
            return
        }

        lock.lock()
        if isMonitorDesired,
           monitorActive,
           desiredMonitorMode == mode,
           desiredLanguageMode == languageMode,
           monitorEngine?.isRunning == true {
            desiredOnTriggered = onTriggered
            let status = Self.armedStatusText(for: mode)
            lock.unlock()
            notifyMonitorState(active: true, status: status)
            return
        }

        // Tear down any existing task/timers before launching the new generation
        let oldRestart = restartWorkItem
        let oldRefresh = rollingRefreshWorkItem
        restartWorkItem = nil
        rollingRefreshWorkItem = nil

        let oldEng = monitorEngine
        let oldReq = recognitionRequest
        let oldTask = recognitionTask
        monitorEngine = nil
        recognitionRequest = nil
        recognitionTask = nil
        monitorActive = false

        monitorGeneration &+= 1
        let gen = monitorGeneration
        isMonitorDesired = true
        desiredMonitorMode = mode
        desiredLanguageMode = languageMode
        desiredOnTriggered = onTriggered
        consecutiveFailures = 0

        if lastLanguageModeConfigured != languageMode {
            lastLanguageModeConfigured = languageMode
            forceDisableOnDevice = false
            candidateLocaleOffset = 0
        }
        lock.unlock()

        oldRestart?.cancel()
        oldRefresh?.cancel()
        Self.teardownAudioResources(engine: oldEng, request: oldReq, task: oldTask)

        monitorQueue.async { [weak self] in
            self?.launchMonitorSession(generation: gen)
        }
    }

    func stopMonitor() {
        stopMonitorInternal(notifyStopped: true)
    }

    private func stopMonitorInternal(notifyStopped: Bool) {
        lock.lock()
        monitorGeneration &+= 1
        isMonitorDesired = false
        desiredMonitorMode = nil
        desiredOnTriggered = nil
        consecutiveFailures = 0

        let oldRestart = restartWorkItem
        let oldRefresh = rollingRefreshWorkItem
        restartWorkItem = nil
        rollingRefreshWorkItem = nil

        let eng = monitorEngine
        let req = recognitionRequest
        let task = recognitionTask
        monitorEngine = nil
        recognitionRequest = nil
        recognitionTask = nil
        monitorActive = false
        lock.unlock()

        oldRestart?.cancel()
        oldRefresh?.cancel()
        Self.teardownAudioResources(engine: eng, request: req, task: task)

        if notifyStopped {
            notifyMonitorState(active: false, status: "")
        }
    }

    // MARK: - Monitor Session Lifecycle (Rolling Refresh + Auto-Restart + On-Device Fallback)

    private func launchMonitorSession(generation gen: UInt64) {
        lock.lock()
        guard isMonitorDesired, monitorGeneration == gen, !captureInProgress,
              let mode = desiredMonitorMode else {
            lock.unlock()
            return
        }
        let langMode = desiredLanguageMode
        let disableOnDevice = forceDisableOnDevice
        let localeOffset = candidateLocaleOffset
        lock.unlock()

        guard AVAudioApplication.shared.recordPermission == .granted else {
            stopMonitorInternal(notifyStopped: false)
            notifyMonitorState(active: false, status: "Microphone permission required")
            return
        }
        guard SFSpeechRecognizer.authorizationStatus() == .authorized else {
            stopMonitorInternal(notifyStopped: false)
            notifyMonitorState(active: false, status: "Speech recognition permission required")
            return
        }

        guard let recognizer = Self.selectBestRecognizer(for: langMode, candidateOffset: localeOffset) else {
            handleSessionEnded(generation: gen, reason: .startupFailure("Speech recognizer unavailable"), error: nil)
            return
        }

        guard Self.configureSharedAudioSession() else {
            handleSessionEnded(generation: gen, reason: .startupFailure("Audio session unavailable"), error: nil)
            return
        }

        let engine = AVAudioEngine()
        let inputNode = engine.inputNode
        let hwFormat = inputNode.outputFormat(forBus: 0)
        guard hwFormat.sampleRate > 0 && hwFormat.channelCount > 0 else {
            handleSessionEnded(generation: gen, reason: .startupFailure("Audio input unavailable"), error: nil)
            return
        }

        let req = SFSpeechAudioBufferRecognitionRequest()
        req.shouldReportPartialResults = true
        req.taskHint = .dictation
        req.addsPunctuation = false
        req.contextualStrings = Self.buildContextualStrings(for: mode)
        let useOnDevice = !disableOnDevice && recognizer.supportsOnDeviceRecognition
        req.requiresOnDeviceRecognition = useOnDevice

        inputNode.installTap(onBus: 0, bufferSize: 1024, format: nil) { buffer, _ in
            guard buffer.frameLength > 0 else { return }
            req.append(buffer)
        }

        // Verify generation BEFORE creating the recognition task
        lock.lock()
        guard isMonitorDesired, monitorGeneration == gen, !captureInProgress else {
            lock.unlock()
            inputNode.removeTap(onBus: 0)
            return
        }
        lock.unlock()

        let task = recognizer.recognitionTask(with: req) { [weak self] result, error in
            guard let self else { return }
            guard self.isCurrentGeneration(gen) else { return }

            if let text = result?.bestTranscription.formattedString, !text.isEmpty {
                // Receiving valid partial text confirms the recognizer is healthy
                self.lock.lock()
                self.consecutiveFailures = 0
                self.lock.unlock()

                let matched: Bool
                switch mode {
                case .cancelKillSwitch:
                    matched = Self.matchesCancelTranscript(text)
                case .wakePhrase(let phrase):
                    matched = phrase.matchesTranscript(text)
                }

                if matched {
                    var handlerToCall: (@Sendable (String) -> Void)?
                    self.lock.lock()
                    if self.monitorGeneration == gen && self.isMonitorDesired {
                        let now = Date()
                        if now.timeIntervalSince(self.lastTriggerAt) > 1.2 {
                            self.lastTriggerAt = now
                            handlerToCall = self.desiredOnTriggered
                        }
                    }
                    self.lock.unlock()

                    if let handler = handlerToCall {
                        self.stopMonitor()
                        handler(text)
                    }
                    return
                }
            }

            if let error {
                self.handleSessionEnded(generation: gen, reason: .recognitionError, error: error)
            } else if result?.isFinal == true {
                self.handleSessionEnded(generation: gen, reason: .finalResult, error: nil)
            }
        }

        let refreshWork = DispatchWorkItem { [weak self] in
            self?.handleSessionEnded(generation: gen, reason: .rollingRefresh, error: nil)
        }

        lock.lock()
        guard isMonitorDesired, monitorGeneration == gen, !captureInProgress else {
            lock.unlock()
            refreshWork.cancel()
            Self.teardownAudioResources(engine: engine, request: req, task: task)
            return
        }
        monitorEngine = engine
        recognitionRequest = req
        recognitionTask = task
        monitorActive = true
        sessionStartedAt = Date()
        currentSessionUsedOnDevice = useOnDevice
        currentRecognizerLocaleId = recognizer.locale.identifier
        rollingRefreshWorkItem?.cancel()
        rollingRefreshWorkItem = refreshWork
        lock.unlock()

        engine.prepare()
        do {
            try engine.start()
        } catch {
            handleSessionEnded(generation: gen, reason: .startupFailure("Audio engine unavailable"), error: error)
            return
        }

        // Re-check generation after engine.start() in case stopMonitor() raced with start()
        lock.lock()
        let stillValid = isMonitorDesired && monitorGeneration == gen && !captureInProgress && monitorEngine === engine
        lock.unlock()
        if !stillValid {
            refreshWork.cancel()
            Self.teardownAudioResources(engine: engine, request: req, task: task)
            return
        }

        monitorQueue.asyncAfter(deadline: .now() + Self.rollingRefreshIntervalSec, execute: refreshWork)
        notifyMonitorState(active: true, status: Self.armedStatusText(for: mode))
    }

    private func handleSessionEnded(generation gen: UInt64, reason: SessionEndReason, error: Error?) {
        var nextGen: UInt64 = 0
        var delaySec: TimeInterval = 0.40
        var statusUpdate: (Bool, String)?
        var oldEng: AVAudioEngine?
        var oldReq: SFSpeechAudioBufferRecognitionRequest?
        var oldTask: SFSpeechRecognitionTask?
        var oldRefresh: DispatchWorkItem?
        var oldRestart: DispatchWorkItem?

        lock.lock()
        guard isMonitorDesired, monitorGeneration == gen, !captureInProgress else {
            lock.unlock()
            return
        }

        // Advance generation immediately so stale callbacks from the old task are ignored
        monitorGeneration &+= 1
        nextGen = monitorGeneration

        oldEng = monitorEngine
        oldReq = recognitionRequest
        oldTask = recognitionTask
        oldRefresh = rollingRefreshWorkItem
        oldRestart = restartWorkItem
        monitorEngine = nil
        recognitionRequest = nil
        recognitionTask = nil
        rollingRefreshWorkItem = nil
        restartWorkItem = nil
        monitorActive = false

        let elapsed = Date().timeIntervalSince(sessionStartedAt)
        let usedOnDevice = currentSessionUsedOnDevice

        switch reason {
        case .rollingRefresh:
            consecutiveFailures = 0
            delaySec = 0.25

        case .finalResult:
            consecutiveFailures = 0
            delaySec = 0.35

        case .interruptionEnded, .routeChanged:
            consecutiveFailures = 0
            delaySec = 0.45

        case .startupFailure(let msg):
            consecutiveFailures += 1
            delaySec = min(5.0, 0.50 * pow(1.8, Double(max(0, consecutiveFailures - 1))))
            if consecutiveFailures >= 2 {
                statusUpdate = (false, msg)
            }

        case .recognitionError:
            let nsErr = error as NSError?
            let isNoSpeechAfterRunning = (nsErr?.code == 1110) && (elapsed >= Self.quickFailureThresholdSec)
            let onDeviceBroken = usedOnDevice && (elapsed < Self.quickFailureThresholdSec || Self.isOnDeviceFailure(error))

            if onDeviceBroken {
                // Offline speech pack missing or failed quickly -> fall back to server-assisted recognition immediately
                forceDisableOnDevice = true
                consecutiveFailures = 0
                delaySec = 0.35
            } else if isNoSpeechAfterRunning {
                // Normal Apple Speech silence timeout after active listening
                consecutiveFailures = 0
                delaySec = 0.40
            } else {
                consecutiveFailures += 1
                // If server-assisted mode also fails immediately (e.g. device offline), cycle to next locale candidate
                if forceDisableOnDevice && elapsed < Self.quickFailureThresholdSec && consecutiveFailures >= 2 {
                    candidateLocaleOffset = (candidateLocaleOffset + 1) % 64
                    forceDisableOnDevice = false
                }
                delaySec = min(5.0, 0.45 * pow(1.8, Double(max(0, consecutiveFailures - 1))))
                if consecutiveFailures >= 3 {
                    statusUpdate = (false, "Reconnecting wake mic...")
                }
            }
        }

        let work = DispatchWorkItem { [weak self] in
            self?.launchMonitorSession(generation: nextGen)
        }
        restartWorkItem = work
        lock.unlock()

        oldRefresh?.cancel()
        oldRestart?.cancel()
        Self.teardownAudioResources(engine: oldEng, request: oldReq, task: oldTask)

        if let (active, status) = statusUpdate {
            notifyMonitorState(active: active, status: status)
        }

        monitorQueue.asyncAfter(deadline: .now() + delaySec, execute: work)
    }

    // MARK: - Audio Session Interruption & Route Recovery

    private func registerAudioSessionObservers() {
        let nc = NotificationCenter.default

        let interruptionObs = nc.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: nil,
            queue: nil
        ) { [weak self] notification in
            guard let self,
                  let info = notification.userInfo,
                  let rawType = info[AVAudioSessionInterruptionTypeKey] as? UInt,
                  let type = AVAudioSession.InterruptionType(rawValue: rawType) else {
                return
            }

            switch type {
            case .began:
                self.pauseMonitorForInterruption()
            case .ended:
                self.resumeMonitorAfterInterruption()
            @unknown default:
                break
            }
        }

        let routeObs = nc.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: nil,
            queue: nil
        ) { [weak self] notification in
            guard let self,
                  let info = notification.userInfo,
                  let rawReason = info[AVAudioSessionRouteChangeReasonKey] as? UInt,
                  let reason = AVAudioSession.RouteChangeReason(rawValue: rawReason) else {
                return
            }

            switch reason {
            case .newDeviceAvailable, .oldDeviceUnavailable, .wakeFromSleep:
                self.lock.lock()
                let shouldRestart = self.isMonitorDesired && !self.captureInProgress
                let gen = self.monitorGeneration
                self.lock.unlock()
                if shouldRestart {
                    _ = Self.configureSharedAudioSession(forceReconfigure: true)
                    self.handleSessionEnded(generation: gen, reason: .routeChanged, error: nil)
                }
            default:
                break
            }
        }

        notificationObservers = [interruptionObs, routeObs]
    }

    private func pauseMonitorForInterruption() {
        lock.lock()
        guard isMonitorDesired else {
            lock.unlock()
            return
        }
        // Keep isMonitorDesired = true so interruption .ended can resume automatically
        monitorGeneration &+= 1
        let oldRestart = restartWorkItem
        let oldRefresh = rollingRefreshWorkItem
        restartWorkItem = nil
        rollingRefreshWorkItem = nil

        let eng = monitorEngine
        let req = recognitionRequest
        let task = recognitionTask
        monitorEngine = nil
        recognitionRequest = nil
        recognitionTask = nil
        monitorActive = false
        lock.unlock()

        oldRestart?.cancel()
        oldRefresh?.cancel()
        Self.teardownAudioResources(engine: eng, request: req, task: task)
    }

    private func resumeMonitorAfterInterruption() {
        lock.lock()
        guard isMonitorDesired, !captureInProgress else {
            lock.unlock()
            return
        }
        let gen = monitorGeneration
        lock.unlock()

        _ = Self.configureSharedAudioSession(forceReconfigure: true)
        handleSessionEnded(generation: gen, reason: .interruptionEnded, error: nil)
    }

    // MARK: - Helpers & Pure Matching Utilities

    private func isCurrentGeneration(_ gen: UInt64) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return isMonitorDesired && monitorGeneration == gen && !captureInProgress
    }

    private func notifyMonitorState(active: Bool, status: String) {
        lock.lock()
        lastMonitorStatus = status
        let changed = (lastNotifiedActive != active) || (lastNotifiedStatus != status)
        if changed {
            lastNotifiedActive = active
            lastNotifiedStatus = status
        }
        let callback = _onMonitorStateChanged
        lock.unlock()

        if changed {
            callback?(active, status)
        }
    }

    private static func teardownAudioResources(
        engine: AVAudioEngine?,
        request: SFSpeechAudioBufferRecognitionRequest?,
        task: SFSpeechRecognitionTask?
    ) {
        request?.endAudio()
        task?.cancel()
        engine?.inputNode.removeTap(onBus: 0)
        engine?.stop()
    }

    private static func armedStatusText(for mode: MonitorMode) -> String {
        switch mode {
        case .wakePhrase(let phrase):
            return "Listening for \"\(phrase.displayName)\""
        case .cancelKillSwitch:
            return "Voice cancel armed"
        }
    }

    static func buildContextualStrings(for mode: MonitorMode) -> [String] {
        var hints: [String] = []
        if case .wakePhrase(let phrase) = mode {
            hints.append(contentsOf: phrase.contextualHints)
        }
        let defaults = [
            "Hey Jarvis", "Jarvis", "Hallo Jarvis", "OK Jarvis", "J.A.R.V.I.S.",
            "Hey Friday", "Hey Freitag", "Computer", "Komputer",
            "Cancel", "Stop", "Abort",
            "Abbrechen", "Stopp", "Aufhören", "Bitte abbrechen", "Bitte stopp"
        ]
        for item in defaults where !hints.contains(item) {
            hints.append(item)
        }
        return hints
    }

    /// Returns ordered, deduplicated Speech recognizer locale identifiers for the active language mode.
    static func preferredLocaleIdentifiers(
        for languageMode: LanguageMode,
        enUsSupportsOnDevice: Bool,
        currentLocaleId: String = Locale.current.identifier
    ) -> [String] {
        let rawList: [String]
        let isGermanDevice = currentLocaleId.replacingOccurrences(of: "_", with: "-").lowercased().hasPrefix("de")
        switch languageMode {
        case .germanOnly:
            rawList = ["de-DE", currentLocaleId, "en-US"]
        case .englishOnly:
            rawList = ["en-US", "en-GB", currentLocaleId]
        case .bilingualEnDe:
            if isGermanDevice {
                rawList = ["de-DE", currentLocaleId, "en-US", "en-GB"]
            } else if enUsSupportsOnDevice {
                rawList = ["en-US", currentLocaleId, "de-DE", "en-GB"]
            } else {
                rawList = [currentLocaleId, "de-DE", "en-US", "en-GB"]
            }
        }

        var seen = Set<String>()
        var result: [String] = []
        for id in rawList {
            let trimmed = id.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { continue }
            let canonical = trimmed.replacingOccurrences(of: "_", with: "-").lowercased()
            if seen.insert(canonical).inserted {
                result.append(trimmed)
            }
        }
        return result
    }

    private static func selectBestRecognizer(for languageMode: LanguageMode, candidateOffset: Int) -> SFSpeechRecognizer? {
        let enUsRecognizer = SFSpeechRecognizer(locale: Locale(identifier: "en-US"))
        let enUsOnDevice = (enUsRecognizer?.isAvailable == true) && (enUsRecognizer?.supportsOnDeviceRecognition == true)

        let ids = preferredLocaleIdentifiers(
            for: languageMode,
            enUsSupportsOnDevice: enUsOnDevice
        )
        var available: [SFSpeechRecognizer] = []
        for id in ids {
            if let rec = SFSpeechRecognizer(locale: Locale(identifier: id)), rec.isAvailable {
                available.append(rec)
            }
        }
        if available.isEmpty, let fallback = SFSpeechRecognizer(), fallback.isAvailable {
            available.append(fallback)
        }
        guard !available.isEmpty else { return nil }
        let idx = (candidateOffset & 0x7FFF_FFFF) % available.count
        return available[idx]
    }

    private static func isOnDeviceFailure(_ error: Error?) -> Bool {
        guard let nsErr = error as NSError? else { return false }
        // Common Apple SFSpeechRecognizer on-device / local asset failure codes (1101, 1104, 1107, 1700)
        if [1101, 1104, 1107, 1700].contains(nsErr.code) {
            return true
        }
        let desc = nsErr.localizedDescription.lowercased()
        return desc.contains("asset")
            || desc.contains("on-device")
            || desc.contains("offline")
            || desc.contains("dictation")
            || desc.contains("siri")
    }

    /// Instant bilingual Cancel detector checking the full utterance and the trailing 1-3 words
    /// so mid-stream speech or acoustic echo before "Cancel" / "Stop" / "Abbrechen" still halts immediately.
    static func matchesCancelTranscript(_ rawTranscript: String) -> Bool {
        let trimmed = rawTranscript.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        if CancelPhraseMatcher.isQuickCancelPhrase(trimmed) {
            return true
        }
        let words = trimmed.split(whereSeparator: \.isWhitespace).map(String.init)
        guard !words.isEmpty else { return false }
        for tailCount in 1...min(3, words.count) {
            let candidate = words.suffix(tailCount).joined(separator: " ")
            if CancelPhraseMatcher.isQuickCancelPhrase(candidate) {
                return true
            }
        }
        return false
    }
}
