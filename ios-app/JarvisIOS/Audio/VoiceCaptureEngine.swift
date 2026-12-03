import AVFoundation
import Foundation
import Speech

/// Handles 16 kHz VAD voice utterance recording AND on-device Apple Neural Engine
/// speech recognition for foreground wake phrases + instant bilingual Cancel kill-switch.
final class VoiceCaptureEngine: @unchecked Sendable {
    private let lock = NSLock()
    private var captureEngine: AVAudioEngine?
    private var captureCancelled = false

    // On-device foreground wake phrase & cancel monitor
    private var monitorEngine: AVAudioEngine?
    private var recognitionRequest: SFSpeechAudioBufferRecognitionRequest?
    private var recognitionTask: SFSpeechRecognitionTask?
    private var monitorActive = false
    private var lastTriggerAt: Date = .distantPast

    func cancelActiveCapture() {
        lock.lock()
        captureCancelled = true
        let eng = captureEngine
        captureEngine = nil
        lock.unlock()
        eng?.inputNode.removeTap(onBus: 0)
        eng?.stop()
    }

    /// Captures a single spoken utterance via VAD and returns 16 kHz mono 16-bit WAV bytes.
    func captureUtteranceWAV(
        maxDurationSec: Double = 11.0,
        startTimeoutSec: Double = 4.8,
        silenceTailSec: Double = 0.78,
        onRms: @escaping @Sendable (Float) -> Void
    ) async -> Data? {
        stopMonitor()
        lock.lock()
        captureCancelled = false
        lock.unlock()

        let audioSession = AVAudioSession.sharedInstance()
        do {
            try audioSession.setCategory(
                .playAndRecord,
                mode: .measurement,
                options: [.defaultToSpeaker, .allowBluetooth, .mixWithOthers]
            )
            try audioSession.setActive(true)
        } catch {
            return nil
        }

        let engine = AVAudioEngine()
        let inputNode = engine.inputNode
        let hwFormat = inputNode.outputFormat(forBus: 0)
        guard hwFormat.sampleRate > 0 else { return nil }

        guard let targetFormat = AVAudioFormat(
            commonFormat: .pcmFormatInt16,
            sampleRate: 16_000,
            channels: 1,
            interleaved: true
        ), let converter = AVAudioConverter(from: hwFormat, to: targetFormat) else {
            return nil
        }

        final class CaptureBufferState: @unchecked Sendable {
            let lock = NSLock()
            var samples: [Int16] = []
            var speechStarted = false
            var lastVoiceTime = Date()
            let startTime = Date()
            var done = false
        }
        let bufState = CaptureBufferState()

        inputNode.installTap(onBus: 0, bufferSize: 1024, format: hwFormat) { buffer, _ in
            let ratio = 16_000.0 / hwFormat.sampleRate
            let outFrames = AVAudioFrameCount(Double(buffer.frameLength) * ratio) + 16
            guard let converted = AVAudioPCMBuffer(pcmFormat: targetFormat, frameCapacity: outFrames) else { return }
            var err: NSError?
            var provided = false
            converter.convert(to: converted, error: &err) { _, outStatus in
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
            bufState.lock.lock()
            if rms > 0.018 {
                bufState.speechStarted = true
                bufState.lastVoiceTime = now
            }
            if bufState.speechStarted || bufState.samples.count < 8_000 {
                bufState.samples.append(contentsOf: chunk)
                if !bufState.speechStarted && bufState.samples.count > 8_000 {
                    bufState.samples.removeFirst(bufState.samples.count - 8_000)
                }
            }
            let elapsed = now.timeIntervalSince(bufState.startTime)
            if bufState.speechStarted && now.timeIntervalSince(bufState.lastVoiceTime) >= silenceTailSec && bufState.samples.count > 4_800 {
                bufState.done = true
            } else if !bufState.speechStarted && elapsed >= startTimeoutSec {
                bufState.done = true
            } else if elapsed >= maxDurationSec {
                bufState.done = true
            }
            bufState.lock.unlock()
        }

        lock.lock()
        self.captureEngine = engine
        lock.unlock()

        do {
            try engine.start()
        } catch {
            inputNode.removeTap(onBus: 0)
            return nil
        }

        while true {
            try? await Task.sleep(nanoseconds: 50_000_000)
            lock.lock()
            let cancelled = captureCancelled
            lock.unlock()
            bufState.lock.lock()
            let finished = bufState.done
            bufState.lock.unlock()
            if cancelled || finished { break }
        }

        inputNode.removeTap(onBus: 0)
        engine.stop()
        lock.lock()
        let wasCancelled = captureCancelled
        if self.captureEngine === engine { self.captureEngine = nil }
        lock.unlock()
        onRms(0)

        bufState.lock.lock()
        let captured = bufState.samples
        let hadSpeech = bufState.speechStarted
        bufState.lock.unlock()

        guard !wasCancelled, hadSpeech, captured.count >= 4_000 else {
            return nil
        }
        return StarkSoundEffects.encodePCM16Wav(samples: captured, sampleRate: 16_000)
    }

    // MARK: - On-Device Wake Phrase & Instant Cancel Monitor

    enum MonitorMode {
        case wakePhrase(WakePhrase)
        case cancelKillSwitch
    }

    func startMonitor(
        mode: MonitorMode,
        languageMode: LanguageMode,
        onTriggered: @escaping @Sendable (String) -> Void
    ) {
        stopMonitor()
        guard SFSpeechRecognizer.authorizationStatus() == .authorized else { return }

        let localeId = languageMode == .germanOnly ? "de-DE" : "en-US"
        guard let recognizer = SFSpeechRecognizer(locale: Locale(identifier: localeId))
                ?? SFSpeechRecognizer(locale: Locale(identifier: "en-US")),
              recognizer.isAvailable else { return }

        let audioSession = AVAudioSession.sharedInstance()
        try? audioSession.setCategory(
            .playAndRecord,
            mode: .measurement,
            options: [.defaultToSpeaker, .allowBluetooth, .mixWithOthers]
        )
        try? audioSession.setActive(true)

        let engine = AVAudioEngine()
        let req = SFSpeechAudioBufferRecognitionRequest()
        req.shouldReportPartialResults = true
        if recognizer.supportsOnDeviceRecognition {
            req.requiresOnDeviceRecognition = true
        }

        let inputNode = engine.inputNode
        let format = inputNode.outputFormat(forBus: 0)
        guard format.sampleRate > 0 else { return }
        inputNode.installTap(onBus: 0, bufferSize: 1024, format: format) { buffer, _ in
            req.append(buffer)
        }

        let task = recognizer.recognitionTask(with: req) { [weak self] result, error in
            guard let self else { return }
            if let text = result?.bestTranscription.formattedString, !text.isEmpty {
                let matched: Bool
                switch mode {
                case .cancelKillSwitch:
                    matched = CancelPhraseMatcher.isQuickCancelPhrase(text)
                        || text.split(separator: " ").last.map { CancelPhraseMatcher.isQuickCancelPhrase(String($0)) } == true
                case .wakePhrase(let phrase):
                    let lower = text.lowercased()
                    matched = phrase.matchTriggers.contains { lower.contains($0) }
                }
                if matched {
                    self.lock.lock()
                    let ok = Date().timeIntervalSince(self.lastTriggerAt) > 1.2
                    if ok { self.lastTriggerAt = Date() }
                    self.lock.unlock()
                    if ok {
                        self.stopMonitor()
                        onTriggered(text)
                    }
                }
            }
            if error != nil {
                self.stopMonitor()
            }
        }

        lock.lock()
        monitorEngine = engine
        recognitionRequest = req
        recognitionTask = task
        monitorActive = true
        lock.unlock()

        try? engine.start()
    }

    func stopMonitor() {
        lock.lock()
        let eng = monitorEngine
        let req = recognitionRequest
        let task = recognitionTask
        monitorEngine = nil
        recognitionRequest = nil
        recognitionTask = nil
        monitorActive = false
        lock.unlock()

        req?.endAudio()
        task?.cancel()
        eng?.inputNode.removeTap(onBus: 0)
        eng?.stop()
    }
}
