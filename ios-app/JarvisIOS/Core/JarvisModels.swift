import Foundation
import SwiftUI

enum JarvisState: String, Codable, Sendable {
    case idle = "IDLE"
    case listening = "LISTENING"
    case thinking = "THINKING"
    case executing = "EXECUTING"
    case awaitingAuth = "AWAITING_AUTH"
    case speaking = "SPEAKING"
    case error = "ERROR"

    var label: String {
        switch self {
        case .idle: return "Standby"
        case .listening: return "Listening"
        case .thinking: return "Thinking"
        case .executing: return "Executing"
        case .awaitingAuth: return "Confirmation"
        case .speaking: return "Speaking"
        case .error: return "Attention"
        }
    }
}

enum HudTheme: String, Codable, CaseIterable, Identifiable, Sendable {
    case jarvisAmber = "JARVIS_AMBER"
    case arcFrost = "ARC_FROST"
    case obsidianMono = "OBSIDIAN_MONO"

    var id: String { rawValue }

    var displayName: String {
        switch self {
        case .jarvisAmber: return "Amber"
        case .arcFrost: return "Frost"
        case .obsidianMono: return "Mono"
        }
    }

    var primaryColor: Color {
        switch self {
        case .jarvisAmber: return Color(red: 0.941, green: 0.706, blue: 0.298)
        case .arcFrost: return Color(red: 0.490, green: 0.827, blue: 0.988)
        case .obsidianMono: return Color(red: 0.957, green: 0.957, blue: 0.961)
        }
    }

    var secondaryColor: Color {
        switch self {
        case .jarvisAmber: return Color(red: 0.784, green: 0.490, blue: 0.125)
        case .arcFrost: return Color(red: 0.220, green: 0.741, blue: 0.973)
        case .obsidianMono: return Color(red: 0.631, green: 0.631, blue: 0.667)
        }
    }

    var accentColor: Color {
        switch self {
        case .jarvisAmber: return Color(red: 1.0, green: 0.953, blue: 0.839)
        case .arcFrost: return Color(red: 0.941, green: 0.976, blue: 1.0)
        case .obsidianMono: return .white
        }
    }

    static func fromStored(_ raw: String) -> HudTheme {
        switch raw.uppercased() {
        case "ARC_FROST", "STARK_FROST", "ARC_CYAN": return .arcFrost
        case "OBSIDIAN_MONO", "STEALTH_BLUE": return .obsidianMono
        default: return .jarvisAmber
        }
    }
}

enum AiProvider: String, Codable, CaseIterable, Identifiable, Sendable {
    case gemini = "GEMINI"
    case openAiCompatible = "OPENAI_COMPATIBLE"

    var id: String { rawValue }
    var displayName: String {
        switch self {
        case .gemini: return "Google Gemini"
        case .openAiCompatible: return "OpenAI / Local Ollama"
        }
    }
}

enum GeminiModel: String, Codable, CaseIterable, Identifiable, Sendable {
    case hydrogen = "gemini-4-hydrogen"
    case argon = "gemini-4-argon"
    case neon = "gemini-4-neon"
    case carbon = "gemini-4-carbon"

    var id: String { rawValue }
    var displayName: String {
        switch self {
        case .hydrogen: return "Gemini 4 Hydrogen (Fastest)"
        case .argon: return "Gemini 4 Argon (Tool Precision)"
        case .neon: return "Gemini 4 Neon (Balanced Frontier)"
        case .carbon: return "Gemini 4 Carbon (Deep Reasoning)"
        }
    }
}

enum LanguageMode: String, Codable, CaseIterable, Identifiable, Sendable {
    case bilingualEnDe = "BILINGUAL_EN_DE"
    case englishOnly = "ENGLISH_ONLY"
    case germanOnly = "GERMAN_ONLY"

    var id: String { rawValue }
    var displayName: String {
        switch self {
        case .bilingualEnDe: return "Bilingual (English + Deutsch)"
        case .englishOnly: return "English Only"
        case .germanOnly: return "Deutsch Only"
        }
    }
}

enum SpokenLanguage: String, Codable, Sendable {
    case english = "en"
    case german = "de"

    var localeIdentifier: String {
        self == .german ? "de-DE" : "en-GB"
    }
}

enum PersonaStyle: String, Codable, CaseIterable, Identifiable, Sendable {
    case classicStark = "CLASSIC_STARK"
    case conciseTactical = "CONCISE_TACTICAL"
    case warmCompanion = "WARM_COMPANION"

    var id: String { rawValue }
    var displayName: String {
        switch self {
        case .classicStark: return "Classic J.A.R.V.I.S."
        case .conciseTactical: return "Concise Tactical"
        case .warmCompanion: return "Warm Companion"
        }
    }
}

enum SafetyMode: String, Codable, CaseIterable, Identifiable, Sendable {
    case autonomous = "AUTONOMOUS"
    case balanced = "BALANCED"
    case strict = "STRICT"

    var id: String { rawValue }
    var displayName: String {
        switch self {
        case .autonomous: return "Autonomous (Confirm critical only)"
        case .balanced: return "Balanced (Confirm sensitive actions)"
        case .strict: return "Strict (Confirm all write actions)"
        }
    }
}

enum VoiceProfile: String, Codable, CaseIterable, Identifiable, Sendable {
    case charon = "CHARON"
    case fenrir = "FENRIR"
    case orus = "ORUS"
    case puck = "PUCK"

    var id: String { rawValue }
    var geminiVoiceName: String {
        switch self {
        case .charon: return "Charon"
        case .fenrir: return "Fenrir"
        case .orus: return "Orus"
        case .puck: return "Puck"
        }
    }
    var displayName: String {
        switch self {
        case .charon: return "Charon (Classic J.A.R.V.I.S.)"
        case .fenrir: return "Fenrir (Deep Tactical)"
        case .orus: return "Orus (Measured British)"
        case .puck: return "Puck (Crisp Energetic)"
        }
    }
}

enum WakePhrase: String, Codable, CaseIterable, Identifiable, Sendable {
    case heyJarvis = "HEY_JARVIS"
    case jarvis = "JARVIS"
    case heyFriday = "HEY_FRIDAY"
    case computer = "COMPUTER"

    var id: String { rawValue }
    var displayName: String {
        switch self {
        case .heyJarvis: return "Hey Jarvis"
        case .jarvis: return "Jarvis"
        case .heyFriday: return "Hey Friday"
        case .computer: return "Computer"
        }
    }

    /// Exact wake phrases and common EN/DE Apple ASR phonetic mishearings (longest phrases first).
    var matchTriggers: [String] {
        switch self {
        case .heyJarvis:
            return [
                "hey jarvis", "ok jarvis", "okay jarvis", "hallo jarvis", "hi jarvis",
                "hey jarvas", "hey javis", "hey garvis", "hey charvis", "hey chavez",
                "hey service", "hey jarves", "hey jarwis", "hey yarvis", "hey djarvis",
                "hey chavis", "hey dschavis", "ok javis", "okay javis", "hallo javis",
                "hallo garvis", "hi javis", "a jarvis",
                "jarvis", "jarvas", "javis", "garvis", "jarwis", "yarvis", "djarvis"
            ]
        case .jarvis:
            return [
                "jarvis", "jarvas", "javis", "garvis", "charvis", "jarves",
                "jarwis", "yarvis", "djarvis"
            ]
        case .heyFriday:
            return [
                "hey friday", "ok friday", "okay friday", "hallo friday", "hi friday",
                "hey freitag", "ok freitag", "okay freitag", "hallo freitag", "hi freitag",
                "friday"
            ]
        case .computer:
            return ["computer", "komputer"]
        }
    }

    /// Priority contextual biasing strings for Apple's SFSpeechRecognitionRequest.
    var contextualHints: [String] {
        switch self {
        case .heyJarvis: return ["Hey Jarvis", "Jarvis", "J.A.R.V.I.S.", "Hallo Jarvis", "OK Jarvis"]
        case .jarvis: return ["Jarvis", "J.A.R.V.I.S.", "Hey Jarvis"]
        case .heyFriday: return ["Hey Friday", "Friday", "Hey Freitag", "Hallo Friday"]
        case .computer: return ["Computer", "Komputer", "Hey Computer"]
        }
    }

    private struct NormalizedToken {
        let word: String
        let range: Range<String.Index>
    }

    private static func preprocessAcronyms(_ raw: String) -> String {
        let pattern = #"(?i)\bj\.\s*a\.\s*r\.\s*v\.\s*i\.\s*s\.?"#
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return raw }
        let fullRange = NSRange(raw.startIndex..<raw.endIndex, in: raw)
        return regex.stringByReplacingMatches(in: raw, options: [], range: fullRange, withTemplate: "Jarvis")
    }

    private static func tokenizeWithRanges(_ text: String) -> [NormalizedToken] {
        var tokens: [NormalizedToken] = []
        var tokenStart: String.Index? = nil
        var idx = text.startIndex
        while idx < text.endIndex {
            let ch = text[idx]
            if ch.isLetter || ch.isNumber {
                if tokenStart == nil { tokenStart = idx }
            } else if let start = tokenStart {
                let word = String(text[start..<idx]).lowercased()
                if !word.isEmpty {
                    tokens.append(NormalizedToken(word: word, range: start..<idx))
                }
                tokenStart = nil
            }
            idx = text.index(after: idx)
        }
        if let start = tokenStart {
            let word = String(text[start..<text.endIndex]).lowercased()
            if !word.isEmpty {
                tokens.append(NormalizedToken(word: word, range: start..<text.endIndex))
            }
        }
        return tokens
    }

    private func findMatchEndIndex(in tokens: [NormalizedToken]) -> Int? {
        guard !tokens.isEmpty else { return nil }
        let words = tokens.map(\.word)
        var bestEnd: Int? = nil
        var bestLen = 0

        for trigger in matchTriggers {
            let triggerWords = trigger.split(separator: " ").map(String.init)
            let tLen = triggerWords.count
            guard tLen > 0, tLen <= words.count else { continue }

            var start = words.count - tLen
            while start >= 0 {
                var allEqual = true
                for offset in 0..<tLen {
                    if words[start + offset] != triggerWords[offset] {
                        allEqual = false
                        break
                    }
                }
                if allEqual {
                    let end = start + tLen
                    if let currentBest = bestEnd {
                        if end > currentBest || (end == currentBest && tLen > bestLen) {
                            bestEnd = end
                            bestLen = tLen
                        }
                    } else {
                        bestEnd = end
                        bestLen = tLen
                    }
                    break
                }
                start -= 1
            }
        }
        return bestEnd
    }

    /// Checks whether the normalized tail (last 8 words, punctuation stripped) of a transcript
    /// matches this wake phrase or one of its common English/German Apple ASR phonetic variants.
    func matchesTranscript(_ rawTranscript: String) -> Bool {
        let prepared = Self.preprocessAcronyms(rawTranscript)
        let allTokens = Self.tokenizeWithRanges(prepared)
        guard !allTokens.isEmpty else { return false }
        let tail = Array(allTokens.suffix(8))
        return findMatchEndIndex(in: tail) != nil
    }

    /// Extracts an optional trailing spoken command after the wake phrase when at least 2 words follow it.
    func extractTrailingCommand(from rawTranscript: String) -> String? {
        let prepared = Self.preprocessAcronyms(rawTranscript)
        let tokens = Self.tokenizeWithRanges(prepared)
        guard !tokens.isEmpty else { return nil }

        let windowStart = max(0, tokens.count - 16)
        let windowTokens = Array(tokens[windowStart...])
        guard let localMatchEnd = findMatchEndIndex(in: windowTokens) else { return nil }

        let trailingCount = windowTokens.count - localMatchEnd
        guard trailingCount >= 2 else { return nil }

        let commandStart = windowTokens[localMatchEnd].range.lowerBound
        let rawTail = String(prepared[commandStart...])
            .trimmingCharacters(in: CharacterSet.whitespacesAndNewlines)
        return rawTail.isEmpty ? nil : rawTail
    }
}

enum RiskLevel: String, Codable, Sendable {
    case safe = "SAFE"
    case sensitive = "SENSITIVE"
    case critical = "CRITICAL"
}

struct JarvisSettings: Codable, Equatable, Sendable {
    var provider: AiProvider = .gemini
    var geminiModel: String = GeminiModel.hydrogen.rawValue
    var openAiBaseUrl: String = "https://api.openai.com/v1"
    var openAiModel: String = "gpt-4o-mini"
    var safetyMode: SafetyMode = .autonomous
    var personaStyle: PersonaStyle = .classicStark
    var hudTheme: HudTheme = .jarvisAmber
    var userTitle: String = "Sir"
    var customSystemNotes: String = ""
    var ttsEnabled: Bool = true
    var neuralJarvisVoice: Bool = true
    var voiceProfile: VoiceProfile = .charon
    var intercomDspEnabled: Bool = true
    var soundEffectsEnabled: Bool = true
    var showOverlayCaptions: Bool = false
    var continuousConversation: Bool = true
    var languageMode: LanguageMode = .bilingualEnDe
    var foregroundWakeEnabled: Bool = true
    var wakePhrase: WakePhrase = .heyJarvis
    var pcBridgeUrl: String = ""
    var homeAssistantUrl: String = ""
    var alexaDefaultDevice: String = ""
    var alexaWebhookUrl: String = ""
}

struct JarvisMemory: Codable, Identifiable, Equatable, Sendable {
    var id: String { key }
    var key: String
    var content: String
    var category: String
    var updatedAtMs: Int64
    var deleted: Bool = false
}

struct JarvisProtocol: Codable, Identifiable, Equatable, Sendable {
    var id: String { triggerPhrase }
    var name: String
    var triggerPhrase: String
    var description: String
    var commandPrompt: String
    var isBuiltIn: Bool = false
    var updatedAtMs: Int64
    var deleted: Bool = false
}

struct JarvisReminder: Codable, Identifiable, Equatable, Sendable {
    var id: String { syncUid }
    var syncUid: String
    var title: String
    var message: String
    var triggerAtMs: Int64
    var repeatDaily: Bool = false
    var isBriefing: Bool = false
    var active: Bool = true
    var updatedAtMs: Int64
    var deleted: Bool = false
}

struct AuditLogEntry: Codable, Identifiable, Equatable, Sendable {
    var id: UUID = UUID()
    var timestampMs: Int64
    var toolName: String
    var riskLevel: RiskLevel
    var approved: Bool
    var success: Bool
    var summary: String
}

struct PendingConfirmation: Identifiable, Equatable, Sendable {
    var id: String
    var toolName: String
    var summary: String
    var isRemotePc: Bool = false
}

struct ChatMessage: Identifiable, Equatable, Sendable {
    var id: UUID = UUID()
    var isUser: Bool
    var text: String
    var timestamp: Date = Date()
}

struct PcLinkStatus: Equatable, Sendable {
    var connected: Bool = false
    var pcName: String = ""
    var pcEndpoint: String = ""
    var pairingStatus: String = ""
    var isPairing: Bool = false
}
