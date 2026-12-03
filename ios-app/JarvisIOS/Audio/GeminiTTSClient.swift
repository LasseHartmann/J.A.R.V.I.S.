import AVFoundation
import Foundation

/// Streaming Gemini 3.8 Native Audio TTS (24 kHz PCM16) with Stark Helmet Intercom DSP
/// and automatic AVSpeechSynthesizer offline fallback.
final class GeminiTTSClient: NSObject, AVSpeechSynthesizerDelegate, @unchecked Sendable {
    private static let ttsModels = [
        "gemini-3.8-flash-lite-tts",
        "gemini-2.5-flash-preview-tts"
    ]

    private let session: URLSession
    private let lock = NSLock()
    private var audioEngine: AVAudioEngine?
    private var playerNode: AVAudioPlayerNode?
    private let synthesizer = AVSpeechSynthesizer()
    private var synthContinuation: CheckedContinuation<Void, Never>?
    private var isCancelled = false

    override init() {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 30
        cfg.timeoutIntervalForResource = 90
        self.session = URLSession(configuration: cfg)
        super.init()
        self.synthesizer.delegate = self
    }

    func stopAll() {
        lock.lock()
        isCancelled = true
        let node = playerNode
        let eng = audioEngine
        playerNode = nil
        audioEngine = nil
        let cont = synthContinuation
        synthContinuation = nil
        lock.unlock()

        node?.stop()
        eng?.stop()
        if synthesizer.isSpeaking {
            synthesizer.stopSpeaking(at: .immediate)
        }
        cont?.resume()
    }

    func speak(
        text: String,
        apiKey: String,
        neuralEnabled: Bool,
        voiceProfile: VoiceProfile,
        language: SpokenLanguage,
        dspEnabled: Bool,
        onRms: @escaping @Sendable (Float) -> Void
    ) async {
        let clean = SentenceChunker.sanitizeForSpeech(text)
        guard !clean.isEmpty else { return }

        lock.lock()
        isCancelled = false
        lock.unlock()

        configurePlaybackSession()

        if neuralEnabled && !apiKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            for model in Self.ttsModels {
                if cancelled() { return }
                let played = await streamGeminiAudio(
                    model: model,
                    text: clean,
                    apiKey: apiKey,
                    voiceName: voiceProfile.geminiVoiceName,
                    language: language,
                    dspEnabled: dspEnabled,
                    onRms: onRms
                )
                if played || cancelled() { return }
            }
        }

        if !cancelled() {
            await speakSystemFallback(text: clean, language: language, onRms: onRms)
        }
    }

    private func cancelled() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return isCancelled
    }

    private func configurePlaybackSession() {
        let audioSession = AVAudioSession.sharedInstance()
        try? audioSession.setCategory(
            .playAndRecord,
            mode: .voiceChat,
            options: [.defaultToSpeaker, .allowBluetooth, .mixWithOthers]
        )
        try? audioSession.setActive(true)
    }

    private func streamGeminiAudio(
        model: String,
        text: String,
        apiKey: String,
        voiceName: String,
        language: SpokenLanguage,
        dspEnabled: Bool,
        onRms: @escaping @Sendable (Float) -> Void
    ) async -> Bool {
        guard let url = URL(
            string: "https://generativelanguage.googleapis.com/v1beta/models/\(model):streamGenerateContent?alt=sse&key=\(apiKey)"
        ) else { return false }

        let payload = Self.buildPayload(model: model, text: text, voiceName: voiceName, language: language)
        guard let body = try? JSONSerialization.data(withJSONObject: payload) else { return false }

        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = body

        do {
            let (bytes, response) = try await session.bytes(for: req)
            guard let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
                return false
            }

            let sampleRate = 24_000
            let dsp = dspEnabled ? StarkVoiceDSP(sampleRate: sampleRate) : nil
            let engine = AVAudioEngine()
            let node = AVAudioPlayerNode()
            guard let format = AVAudioFormat(
                commonFormat: .pcmFormatFloat32,
                sampleRate: Double(sampleRate),
                channels: 1,
                interleaved: false
            ) else { return false }

            engine.attach(node)
            engine.connect(node, to: engine.mainMixerNode, format: format)
            try engine.start()
            node.play()

            lock.lock()
            self.audioEngine = engine
            self.playerNode = node
            lock.unlock()

            var carryByte: UInt8? = nil
            var scheduledBuffers = 0
            var totalDurationSec: Double = 0
            let playbackStart = Date()

            for try await line in bytes.lines {
                if cancelled() { break }
                guard line.hasPrefix("data:") else { continue }
                let jsonStr = String(line.dropFirst(5)).trimmingCharacters(in: .whitespaces)
                if jsonStr.isEmpty || jsonStr == "[DONE]" { continue }

                let rawPcm = Self.extractInlineAudioBytes(from: jsonStr)
                if rawPcm.isEmpty { continue }

                var combined = Data()
                if let carry = carryByte {
                    combined.append(carry)
                    carryByte = nil
                }
                combined.append(rawPcm)
                if combined.count % 2 == 1 {
                    carryByte = combined.removeLast()
                }
                guard combined.count >= 2 else { continue }

                let sampleCount = combined.count / 2
                var pcm16 = [Int16](repeating: 0, count: sampleCount)
                _ = pcm16.withUnsafeMutableBytes { dst in
                    combined.copyBytes(to: dst)
                }

                let processed = dsp?.processChunk(pcm16) ?? pcm16
                let rms = Self.computeRms(processed)
                onRms(rms)

                guard let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(processed.count)) else {
                    continue
                }
                buffer.frameLength = AVAudioFrameCount(processed.count)
                if let ch = buffer.floatChannelData?[0] {
                    for i in 0..<processed.count {
                        ch[i] = Float(processed[i]) / 32768.0
                    }
                }
                node.scheduleBuffer(buffer, completionHandler: nil)
                scheduledBuffers += 1
                totalDurationSec += Double(processed.count) / Double(sampleRate)
            }

            if scheduledBuffers == 0 {
                stopAll()
                return false
            }

            // Wait for remaining queued audio to finish playing unless cancelled
            let elapsed = Date().timeIntervalSince(playbackStart)
            let remaining = max(0.05, totalDurationSec - elapsed + 0.12)
            let steps = max(1, Int(remaining / 0.06))
            for _ in 0..<steps {
                if cancelled() { break }
                try? await Task.sleep(nanoseconds: 60_000_000)
            }
            onRms(0)
            node.stop()
            engine.stop()
            return true
        } catch {
            return false
        }
    }

    private func speakSystemFallback(
        text: String,
        language: SpokenLanguage,
        onRms: @escaping @Sendable (Float) -> Void
    ) async {
        let utterance = AVSpeechUtterance(string: text)
        utterance.voice = AVSpeechSynthesisVoice(language: language.localeIdentifier)
        utterance.rate = 0.51
        utterance.pitchMultiplier = 0.90
        onRms(0.28)
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            lock.lock()
            if isCancelled {
                lock.unlock()
                cont.resume()
                return
            }
            synthContinuation = cont
            lock.unlock()
            DispatchQueue.main.async { [weak self] in
                self?.synthesizer.speak(utterance)
            }
        }
        onRms(0)
    }

    func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) {
        lock.lock()
        let cont = synthContinuation
        synthContinuation = nil
        lock.unlock()
        cont?.resume()
    }

    func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance) {
        lock.lock()
        let cont = synthContinuation
        synthContinuation = nil
        lock.unlock()
        cont?.resume()
    }

    static func buildPayload(model: String, text: String, voiceName: String, language: SpokenLanguage) -> [String: Any] {
        let isGen38 = model.lowercased().hasPrefix("gemini-3.8") || model.lowercased().hasPrefix("gemini-4")
        let part: [String: Any]
        if isGen38 {
            let style = language == .german
                ? "kultiviert, ruhig, vornehmer deutscher KI-Butler, klar und präzise"
                : "refined British RP male AI butler, calm, articulate, crisp pacing"
            part = ["text": text, "speechMetadata": ["style": style]]
        } else {
            let prefix = language == .german
                ? "Kultivierter, ruhiger deutscher KI-Butler (J.A.R.V.I.S.), klar und präzise. Lies nur:\n"
                : "Refined British RP male AI butler (J.A.R.V.I.S.), calm and crisp. Read only:\n"
            part = ["text": prefix + text]
        }
        return [
            "contents": [["role": "user", "parts": [part]]],
            "generationConfig": [
                "responseModalities": ["AUDIO"],
                "speechConfig": [
                    "voiceConfig": [
                        "prebuiltVoiceConfig": ["voiceName": voiceName]
                    ]
                ]
            ]
        ]
    }

    static func extractInlineAudioBytes(from jsonStr: String) -> Data {
        guard let data = jsonStr.data(using: .utf8),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let candidates = root["candidates"] as? [[String: Any]],
              let first = candidates.first,
              let content = first["content"] as? [String: Any],
              let parts = content["parts"] as? [[String: Any]] else {
            return Data()
        }
        var out = Data()
        for part in parts {
            if let inline = part["inlineData"] as? [String: Any],
               let b64 = inline["data"] as? String,
               let decoded = Data(base64Encoded: b64) {
                // Skip WAV header if Gemini ever wraps PCM in RIFF
                if decoded.count > 44, String(data: decoded.prefix(4), encoding: .ascii) == "RIFF" {
                    out.append(decoded.dropFirst(44))
                } else {
                    out.append(decoded)
                }
            }
        }
        return out
    }

    private static func computeRms(_ samples: [Int16]) -> Float {
        guard !samples.isEmpty else { return 0 }
        var sumSq: Double = 0
        for s in samples {
            let f = Double(s) / 32768.0
            sumSq += f * f
        }
        return Float(min(1.0, sqrt(sumSq / Double(samples.count)) * 3.5))
    }
}
