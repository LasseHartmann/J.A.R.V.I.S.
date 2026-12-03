import AVFoundation
import Foundation

enum StarkCue: Sendable {
    case wake
    case execute
    case authAlert
    case done
    case abort
    case locatorBeacon
}

/// Pure-Swift synthesized Stark acoustic chimes + loud Find-My-Device locator beacon.
/// Shares the unified `.playAndRecord` / `.default` audio session without interrupting
/// active neural TTS playback or foreground wake monitoring.
final class StarkSoundEffects: @unchecked Sendable {
    private let isEnabled: () -> Bool
    private var players: [AVAudioPlayer] = []
    private let lock = NSLock()

    init(isEnabled: @escaping () -> Bool) {
        self.isEnabled = isEnabled
    }

    func play(_ cue: StarkCue) {
        if cue != .locatorBeacon && !isEnabled() { return }
        let wav = Self.buildWav(for: cue)
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            Self.ensureCompatibleAudioSession(forceSpeaker: cue == .locatorBeacon)
            do {
                let player = try AVAudioPlayer(data: wav)
                player.volume = cue == .locatorBeacon ? 1.0 : 0.45
                player.prepareToPlay()
                guard player.play() else { return }
                self.withLock {
                    self.players.removeAll { !$0.isPlaying }
                    self.players.append(player)
                }
            } catch {
                // Ignore audio cue playback failure when audio hardware is busy
            }
        }
    }

    func stopAll() {
        let active = withLock { () -> [AVAudioPlayer] in
            let current = players
            players.removeAll()
            return current
        }
        for player in active {
            player.stop()
        }
    }

    /// Configures the unified audio session ONLY if not already in compatible `.playAndRecord` + `.default` mode,
    /// avoiding hardware route churn during concurrent `AVAudioEngine` playback or wake capture.
    private static func ensureCompatibleAudioSession(forceSpeaker: Bool) {
        let audioSession = AVAudioSession.sharedInstance()
        let desiredOptions: AVAudioSession.CategoryOptions = [
            .defaultToSpeaker,
            .allowBluetooth,
            .allowBluetoothA2DP,
            .mixWithOthers
        ]
        let alreadyUnified = audioSession.category == .playAndRecord
            && audioSession.mode == .default
            && audioSession.categoryOptions.contains(.mixWithOthers)
            && (!forceSpeaker || audioSession.categoryOptions.contains(.defaultToSpeaker))
        guard !alreadyUnified else { return }

        do {
            try audioSession.setCategory(.playAndRecord, mode: .default, options: desiredOptions)
        } catch {
            try? audioSession.setCategory(
                .playAndRecord,
                mode: .default,
                options: [.defaultToSpeaker, .allowBluetooth, .mixWithOthers]
            )
        }
        try? audioSession.setActive(true)
    }

    private func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }

    static func buildWav(for cue: StarkCue) -> Data {
        let sr = 24_000
        let pcm: [Int16]
        switch cue {
        case .wake:
            pcm = toneSequence([(520, 0.055, 0.35), (780, 0.085, 0.40)], sr: sr)
        case .execute:
            pcm = toneSequence([(660, 0.045, 0.30), (990, 0.055, 0.32)], sr: sr)
        case .authAlert:
            pcm = toneSequence([(740, 0.075, 0.45), (0, 0.04, 0), (880, 0.095, 0.48)], sr: sr)
        case .done:
            pcm = toneSequence([(760, 0.05, 0.30), (540, 0.075, 0.28)], sr: sr)
        case .abort:
            pcm = toneSequence([(440, 0.07, 0.38), (310, 0.11, 0.40)], sr: sr)
        case .locatorBeacon:
            pcm = toneSequence([
                (920, 0.22, 0.90), (0, 0.12, 0),
                (1180, 0.22, 0.92), (0, 0.12, 0),
                (920, 0.22, 0.90)
            ], sr: sr)
        }
        return encodePCM16Wav(samples: pcm, sampleRate: sr)
    }

    private static func toneSequence(_ tones: [(Double, Double, Double)], sr: Int) -> [Int16] {
        var out: [Int16] = []
        for (freq, dur, amp) in tones {
            let count = max(1, Int(Double(sr) * dur))
            for i in 0..<count {
                if freq <= 0 || amp <= 0 {
                    out.append(0)
                    continue
                }
                let t = Double(i) / Double(count)
                let env = sin(Double.pi * t)
                let sec = Double(i) / Double(sr)
                let val = (0.72 * sin(2.0 * Double.pi * freq * sec)
                    + 0.28 * sin(2.0 * Double.pi * freq * 1.5 * sec)) * env * amp
                out.append(Int16(max(-32767, min(32767, Int(val * 32767.0)))))
            }
        }
        return out
    }

    static func encodePCM16Wav(samples: [Int16], sampleRate: Int) -> Data {
        let validRate = max(8_000, sampleRate)
        let dataSize = UInt32(samples.count * 2)
        let chunkSize = UInt32(36) + dataSize
        var data = Data(capacity: 44 + Int(dataSize))
        data.append(contentsOf: "RIFF".utf8)
        data.append(littleEndian: chunkSize)
        data.append(contentsOf: "WAVE".utf8)
        data.append(contentsOf: "fmt ".utf8)
        data.append(littleEndian: UInt32(16))
        data.append(littleEndian: UInt16(1)) // PCM
        data.append(littleEndian: UInt16(1)) // Mono
        data.append(littleEndian: UInt32(validRate))
        data.append(littleEndian: UInt32(validRate * 2))
        data.append(littleEndian: UInt16(2))
        data.append(littleEndian: UInt16(16))
        data.append(contentsOf: "data".utf8)
        data.append(littleEndian: dataSize)
        if !samples.isEmpty {
            samples.withUnsafeBufferPointer { buf in
                if let base = buf.baseAddress {
                    let raw = UnsafeBufferPointer(
                        start: UnsafeRawPointer(base).assumingMemoryBound(to: UInt8.self),
                        count: Int(dataSize)
                    )
                    data.append(raw)
                }
            }
        }
        return data
    }
}

private extension Data {
    mutating func append<T: FixedWidthInteger>(littleEndian value: T) {
        var v = value.littleEndian
        Swift.withUnsafeBytes(of: &v) { append(contentsOf: $0) }
    }
}
