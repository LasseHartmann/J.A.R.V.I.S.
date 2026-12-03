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

    var matchTriggers: [String] {
        switch self {
        case .heyJarvis: return ["hey jarvis", "ok jarvis", "okay jarvis", "hallo jarvis", "jarvis"]
        case .jarvis: return ["jarvis"]
        case .heyFriday: return ["hey friday", "friday"]
        case .computer: return ["computer"]
        }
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
