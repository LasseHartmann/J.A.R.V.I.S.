import Foundation

/// Stateful Stark Helmet Intercom DSP processor (high-pass clarity, 2.7 kHz presence EQ,
/// 3-tap micro-reverb helmet sheen, and soft-knee limiter) — bit-for-bit matched to Android & Windows.
final class StarkVoiceDSP {
    private let sampleRate: Double
    private let hpAlpha: Double
    private var prevIn: Double = 0
    private var prevHp: Double = 0

    // Peaking biquad (2.7 kHz, +3.2 dB, Q=1.15)
    private let b0: Double
    private let b1: Double
    private let b2: Double
    private let a1: Double
    private let a2: Double
    private var x1: Double = 0
    private var x2: Double = 0
    private var y1: Double = 0
    private var y2: Double = 0

    // 3-tap helmet micro-reverb ring buffer
    private var ring: [Float]
    private var ringIdx: Int = 0
    private let d1: Int
    private let d2: Int
    private let d3: Int
    private var env: Double = 0.16

    init(sampleRate: Int = 24_000) {
        let sr = Double(max(8000, sampleRate))
        self.sampleRate = sr
        let rc = 1.0 / (2.0 * Double.pi * 115.0)
        let dt = 1.0 / sr
        self.hpAlpha = rc / (rc + dt)

        let aGain = pow(10.0, 3.2 / 40.0)
        let w0 = 2.0 * Double.pi * 2700.0 / sr
        let cosW0 = cos(w0)
        let alpha = sin(w0) / (2.0 * 1.15)
        let a0 = 1.0 + alpha / aGain
        self.b0 = (1.0 + alpha * aGain) / a0
        self.b1 = (-2.0 * cosW0) / a0
        self.b2 = (1.0 - alpha * aGain) / a0
        self.a1 = (-2.0 * cosW0) / a0
        self.a2 = (1.0 - alpha / aGain) / a0

        self.d1 = max(1, Int(sr * 0.011))
        self.d2 = max(2, Int(sr * 0.019))
        self.d3 = max(3, Int(sr * 0.029))
        self.ring = [Float](repeating: 0, count: d3 + 4)
    }

    func processChunk(_ samples: [Int16]) -> [Int16] {
        var out = [Int16](repeating: 0, count: samples.count)
        let rlen = ring.count
        for i in 0..<samples.count {
            let x = Double(samples[i]) / 32768.0
            let hp = hpAlpha * (prevHp + x - prevIn)
            prevIn = x
            prevHp = hp

            let eq = b0 * hp + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = hp
            y2 = y1
            y1 = eq

            ring[ringIdx] = Float(eq)
            let wet = Double(ring[(ringIdx - d1 + rlen) % rlen]) * 0.48
                - Double(ring[(ringIdx - d2 + rlen) % rlen]) * 0.31
                + Double(ring[(ringIdx - d3 + rlen) % rlen]) * 0.21
            ringIdx = (ringIdx + 1) % rlen

            let mixed = eq * 0.91 + wet * 0.09
            let lvl = abs(mixed)
            env = lvl > env ? (env * 0.985 + lvl * 0.015) : (env * 0.9992 + lvl * 0.0008)
            let gain = min(1.55, max(0.65, 0.24 / max(0.09, env)))
            let shaped = tanh(mixed * gain * 1.08)
            let val = Int(shaped * 31500.0)
            out[i] = Int16(max(-32768, min(32767, val)))
        }
        return out
    }
}

/// Incrementally splits streamed Gemini text deltas into crisp spoken sentences.
final class SentenceChunker {
    private var buffer: String = ""

    func push(_ delta: String) -> [String] {
        buffer.append(delta)
        var ready: [String] = []
        let terminators: Set<Character> = [".", "!", "?", "\n"]

        while true {
            var splitIdx: String.Index? = nil
            var idx = buffer.startIndex
            while idx < buffer.endIndex {
                let ch = buffer[idx]
                if terminators.contains(ch) {
                    let next = buffer.index(after: idx)
                    if next == buffer.endIndex || buffer[next].isWhitespace {
                        let dist = buffer.distance(from: buffer.startIndex, to: next)
                        if dist >= 18 || ch == "\n" {
                            splitIdx = next
                            break
                        }
                    }
                }
                idx = buffer.index(after: idx)
            }
            guard let cut = splitIdx else { break }
            let sentence = String(buffer[..<cut]).trimmingCharacters(in: .whitespacesAndNewlines)
            buffer = String(buffer[cut...]).trimmingCharacters(in: .whitespacesAndNewlines)
            if !sentence.isEmpty {
                ready.append(Self.sanitizeForSpeech(sentence))
            }
        }
        return ready
    }

    func flush() -> String? {
        let tail = Self.sanitizeForSpeech(buffer.trimmingCharacters(in: .whitespacesAndNewlines))
        buffer = ""
        return tail.isEmpty ? nil : tail
    }

    static func sanitizeForSpeech(_ raw: String) -> String {
        raw
            .replacingOccurrences(of: "**", with: "")
            .replacingOccurrences(of: "__", with: "")
            .replacingOccurrences(of: "`", with: "")
            .replacingOccurrences(of: "#", with: "")
            .replacingOccurrences(of: "*", with: "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

/// Standalone bilingual quick-cancel phrase and voice-confirmation classifier.
enum CancelPhraseMatcher {
    private static let cancelSet: Set<String> = [
        "cancel", "stop", "abort", "cancel that", "stop that", "stop now",
        "please cancel", "please stop", "never mind", "nevermind",
        "abbrechen", "abbruch", "stopp", "stopp jetzt", "aufhören", "aufhoeren",
        "hör auf", "hoer auf", "halt", "bitte abbrechen", "bitte stopp",
        "bitte aufhören", "bitte aufhoeren"
    ]

    private static let approveSet: Set<String> = [
        "yes", "yeah", "yep", "confirm", "confirmed", "approve", "approved",
        "proceed", "do it", "go ahead", "sure", "okay", "ok", "affirmative",
        "ja", "jawohl", "bestätigen", "bestaetigen", "ausführen", "ausfuehren", "mach es", "weiter"
    ]

    private static let rejectSet: Set<String> = [
        "no", "nope", "cancel", "stop", "abort", "deny", "reject", "don't", "do not",
        "nein", "abbrechen", "stopp", "nicht", "lass es"
    ]

    static func isQuickCancelPhrase(_ raw: String) -> Bool {
        var norm = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !norm.isEmpty else { return false }
        let prefixes = ["hey jarvis", "ok jarvis", "okay jarvis", "hallo jarvis", "jarvis"]
        for p in prefixes {
            if norm.hasPrefix(p) {
                norm = String(norm.dropFirst(p.count))
                break
            }
        }
        norm = norm.trimmingCharacters(in: CharacterSet.whitespacesAndNewlines.union(.punctuationCharacters))
        return cancelSet.contains(norm)
    }

    static func parseVoiceConfirmation(_ raw: String) -> Bool? {
        let norm = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .trimmingCharacters(in: .punctuationCharacters)
        guard !norm.isEmpty else { return nil }
        if rejectSet.contains(norm) || norm.hasPrefix("no ") || norm.hasPrefix("nein ") {
            return false
        }
        if approveSet.contains(norm) || norm.hasPrefix("yes ") || norm.hasPrefix("ja ") {
            return true
        }
        return nil
    }
}
