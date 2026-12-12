import Darwin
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
    case flashLite35 = "gemini-3.5-flash-lite"
    case flashLite31 = "gemini-3.1-flash-lite"
    case hydrogen = "gemini-4-hydrogen"
    case argon = "gemini-4-argon"
    case neon = "gemini-4-neon"
    case carbon = "gemini-4-carbon"

    var id: String { rawValue }
    var displayName: String {
        switch self {
        case .flashLite35: return "Gemini 3.5 Flash-Lite (Fastest ~350 tok/s)"
        case .flashLite31: return "Gemini 3.1 Flash-Lite (Ultra-Light)"
        case .hydrogen: return "Gemini 4 Hydrogen (Fastest)"
        case .argon: return "Gemini 4 Argon (Tool Precision)"
        case .neon: return "Gemini 4 Neon (Balanced Frontier)"
        case .carbon: return "Gemini 4 Carbon (Deep Reasoning)"
        }
    }
}

enum ThinkingLevel: String, Codable, CaseIterable, Identifiable, Sendable {
    case minimal = "MINIMAL"
    case low = "LOW"
    case medium = "MEDIUM"

    var id: String { rawValue }
    var displayName: String {
        switch self {
        case .minimal: return "Minimal (Turbo)"
        case .low: return "Low (Balanced)"
        case .medium: return "Medium (Deep)"
        }
    }

    static func fromWire(_ raw: String) -> ThinkingLevel {
        switch raw.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() {
        case "MINIMAL": return .minimal
        case "LOW": return .low
        case "MEDIUM": return .medium
        default: return .minimal
        }
    }
}

enum LiveVoiceModel: String, Codable, CaseIterable, Identifiable, Sendable {
    case gemini4Live = "gemini-4-live"
    case gemini38Live = "gemini-3.8-live"

    var id: String { rawValue }
    var displayName: String {
        switch self {
        case .gemini4Live: return "Gemini 4 Live (~0.39s Native Audio)"
        case .gemini38Live: return "Gemini 3.8 Live (Fast Audio)"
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

enum CostCurrency: String, Codable, CaseIterable, Identifiable, Sendable {
    case eur = "EUR"
    case usd = "USD"
    case gbp = "GBP"

    var id: String { rawValue }

    var symbol: String {
        switch self {
        case .eur: return "€"
        case .usd: return "$"
        case .gbp: return "£"
        }
    }

    var usdRate: Double {
        switch self {
        case .eur: return 0.92
        case .usd: return 1.00
        case .gbp: return 0.79
        }
    }

    var displayName: String {
        switch self {
        case .eur: return "Euro (€)"
        case .usd: return "US Dollar ($)"
        case .gbp: return "British Pound (£)"
        }
    }

    var shortLabel: String {
        switch self {
        case .eur: return "EUR €"
        case .usd: return "USD $"
        case .gbp: return "GBP £"
        }
    }

    static func fromCode(_ raw: String?) -> CostCurrency {
        guard let raw else { return .eur }
        let cleaned = raw.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        switch cleaned {
        case "USD", "$": return .usd
        case "GBP", "£": return .gbp
        case "EUR", "€": return .eur
        default: return .eur
        }
    }
}

enum VoiceProfile: String, Codable, CaseIterable, Identifiable, Sendable {
    case charon = "CHARON"
    case fenrir = "FENRIR"
    case orus = "ORUS"
    case puck = "PUCK"
    case alnilam = "ALNILAM"
    case enceladus = "ENCELADUS"

    var id: String { rawValue }
    var geminiVoiceName: String {
        switch self {
        case .charon: return "Charon"
        case .fenrir: return "Fenrir"
        case .orus: return "Orus"
        case .puck: return "Puck"
        case .alnilam: return "Alnilam"
        case .enceladus: return "Enceladus"
        }
    }
    var displayName: String {
        switch self {
        case .charon: return "Charon (Classic J.A.R.V.I.S.)"
        case .fenrir: return "Fenrir (Deep Tactical)"
        case .orus: return "Orus (Measured British)"
        case .puck: return "Puck (Crisp Energetic)"
        case .alnilam: return "Alnilam (Firm Command)"
        case .enceladus: return "Enceladus (Deep Core)"
        }
    }

    static func fromWire(_ raw: String) -> VoiceProfile? {
        let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        return VoiceProfile(rawValue: clean)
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

enum DeviceType: String, Codable, CaseIterable, Identifiable, Sendable {
    case desktop = "desktop"
    case laptop = "laptop"
    case phone = "phone"
    case tablet = "tablet"
    case tvHub = "tv_hub"
    case other = "other"

    var id: String { rawValue }

    var displayName: String {
        switch self {
        case .desktop: return "Desktop PC"
        case .laptop: return "Laptop"
        case .phone: return "Phone"
        case .tablet: return "Tablet"
        case .tvHub: return "TV Hub"
        case .other: return "Other"
        }
    }

    var symbolName: String {
        switch self {
        case .desktop: return "desktopcomputer"
        case .laptop: return "laptopcomputer"
        case .phone: return "iphone"
        case .tablet: return "ipad"
        case .tvHub: return "appletv"
        case .other: return "cpu"
        }
    }

    static func fromWire(_ raw: String) -> DeviceType {
        switch raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "desktop", "pc", "workstation": return .desktop
        case "laptop", "notebook": return .laptop
        case "phone", "iphone", "smartphone", "mobile", "handy": return .phone
        case "tablet", "ipad": return .tablet
        case "tv_hub", "tvhub", "tv": return .tvHub
        default: return DeviceType(rawValue: raw.lowercased()) ?? .other
        }
    }

    /// Non-isolated Apple hardware form-factor heuristic safe to call from any thread or initializer.
    static func detectAppleDeviceTypeNonIsolated() -> DeviceType {
        #if targetEnvironment(simulator)
        if let simModel = ProcessInfo.processInfo.environment["SIMULATOR_MODEL_IDENTIFIER"],
           simModel.lowercased().contains("ipad") {
            return .tablet
        }
        #endif
        var systemInfo = utsname()
        uname(&systemInfo)
        let machine = withUnsafePointer(to: &systemInfo.machine) {
            $0.withMemoryRebound(to: CChar.self, capacity: Int(_SYS_NAMELEN)) {
                String(cString: $0)
            }
        }
        return machine.lowercased().contains("ipad") ? .tablet : .phone
    }

    static func detectApplePlatformNonIsolated() -> String {
        detectAppleDeviceTypeNonIsolated() == .tablet ? "ipados" : "ios"
    }
}

enum MeshCapabilities {
    static let appleDefault: [String] = [
        "apple_calendar",
        "apple_reminders",
        "apple_contacts",
        "apple_shortcuts",
        "camera_peek",
        "clipboard",
        "tts_neural",
        "local_host"
    ]
}

struct MeshDeviceSettings: Codable, Equatable, Sendable {
    var wakeWordEnabled: Bool = true
    var wakeWordModel: String = WakePhrase.heyJarvis.rawValue
    var ttsEnabled: Bool = true
    var showOverlayCaptions: Bool = false
    var hotkeyEnabled: Bool = false
    var safetyMode: String = SafetyMode.autonomous.rawValue
    var liveClipboardAutoSync: Bool = false
    var conversationContinuityEnabled: Bool = true

    enum CodingKeys: String, CodingKey {
        case wakeWordEnabled = "wake_word_enabled"
        case wakeWordModel = "wake_word_model"
        case ttsEnabled = "tts_enabled"
        case showOverlayCaptions = "show_overlay_captions"
        case hotkeyEnabled = "hotkey_enabled"
        case safetyMode = "safety_mode"
        case liveClipboardAutoSync = "live_clipboard_auto_sync"
        case conversationContinuityEnabled = "conversation_continuity_enabled"
    }

    init(
        wakeWordEnabled: Bool = true,
        wakeWordModel: String = WakePhrase.heyJarvis.rawValue,
        ttsEnabled: Bool = true,
        showOverlayCaptions: Bool = false,
        hotkeyEnabled: Bool = false,
        safetyMode: String = SafetyMode.autonomous.rawValue,
        liveClipboardAutoSync: Bool = false,
        conversationContinuityEnabled: Bool = true
    ) {
        self.wakeWordEnabled = wakeWordEnabled
        self.wakeWordModel = wakeWordModel
        self.ttsEnabled = ttsEnabled
        self.showOverlayCaptions = showOverlayCaptions
        self.hotkeyEnabled = hotkeyEnabled
        self.safetyMode = safetyMode
        self.liveClipboardAutoSync = liveClipboardAutoSync
        self.conversationContinuityEnabled = conversationContinuityEnabled
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        wakeWordEnabled = try c.decodeIfPresent(Bool.self, forKey: .wakeWordEnabled) ?? true
        wakeWordModel = try c.decodeIfPresent(String.self, forKey: .wakeWordModel) ?? WakePhrase.heyJarvis.rawValue
        ttsEnabled = try c.decodeIfPresent(Bool.self, forKey: .ttsEnabled) ?? true
        showOverlayCaptions = try c.decodeIfPresent(Bool.self, forKey: .showOverlayCaptions) ?? false
        hotkeyEnabled = try c.decodeIfPresent(Bool.self, forKey: .hotkeyEnabled) ?? false
        safetyMode = try c.decodeIfPresent(String.self, forKey: .safetyMode) ?? SafetyMode.autonomous.rawValue
        liveClipboardAutoSync = try c.decodeIfPresent(Bool.self, forKey: .liveClipboardAutoSync) ?? false
        conversationContinuityEnabled = try c.decodeIfPresent(Bool.self, forKey: .conversationContinuityEnabled) ?? true
    }

    func toWireDict() -> [String: Any] {
        [
            "wake_word_enabled": wakeWordEnabled,
            "wake_word_model": wakeWordModel,
            "tts_enabled": ttsEnabled,
            "show_overlay_captions": showOverlayCaptions,
            "hotkey_enabled": hotkeyEnabled,
            "safety_mode": safetyMode,
            "live_clipboard_auto_sync": liveClipboardAutoSync,
            "conversation_continuity_enabled": conversationContinuityEnabled
        ]
    }

    static func fromWireDict(_ dict: [String: Any]) -> MeshDeviceSettings {
        func boolVal(_ key: String, fallback: Bool) -> Bool {
            if let b = dict[key] as? Bool { return b }
            if let n = dict[key] as? NSNumber { return n.intValue != 0 }
            if let s = dict[key] as? String { return s == "1" || s.lowercased() == "true" }
            return fallback
        }
        return MeshDeviceSettings(
            wakeWordEnabled: boolVal("wake_word_enabled", fallback: true),
            wakeWordModel: (dict["wake_word_model"] as? String) ?? WakePhrase.heyJarvis.rawValue,
            ttsEnabled: boolVal("tts_enabled", fallback: true),
            showOverlayCaptions: boolVal("show_overlay_captions", fallback: false),
            hotkeyEnabled: boolVal("hotkey_enabled", fallback: false),
            safetyMode: (dict["safety_mode"] as? String) ?? SafetyMode.autonomous.rawValue,
            liveClipboardAutoSync: boolVal("live_clipboard_auto_sync", fallback: false),
            conversationContinuityEnabled: boolVal("conversation_continuity_enabled", fallback: true)
        )
    }

    static func fromLocalSettings(_ s: JarvisSettings) -> MeshDeviceSettings {
        MeshDeviceSettings(
            wakeWordEnabled: s.foregroundWakeEnabled,
            wakeWordModel: s.wakePhrase.rawValue,
            ttsEnabled: s.ttsEnabled,
            showOverlayCaptions: s.showOverlayCaptions,
            hotkeyEnabled: false,
            safetyMode: s.safetyMode.rawValue,
            liveClipboardAutoSync: s.liveClipboardAutoSync,
            conversationContinuityEnabled: s.conversationContinuityEnabled
        )
    }
}

struct MeshDeviceRecord: Codable, Identifiable, Equatable, Sendable {
    var id: String { deviceId }
    var deviceId: String
    var displayName: String
    var deviceType: DeviceType
    var platform: String
    var capabilities: [String] = []
    var lanUrls: [String] = []
    var vpnUrls: [String] = []
    var perDeviceSettings: MeshDeviceSettings = MeshDeviceSettings()
    var batteryPct: Int = -1
    var charging: Bool = false
    var online: Bool = false
    var appVersion: String = "6.11.0"
    var lastSeenMs: Int64 = 0
    var updatedAtMs: Int64 = 0
    var revoked: Bool = false

    enum CodingKeys: String, CodingKey {
        case deviceId = "device_id"
        case displayName = "display_name"
        case deviceType = "device_type"
        case platform
        case capabilities
        case lanUrls = "lan_urls"
        case vpnUrls = "vpn_urls"
        case perDeviceSettings = "per_device_settings"
        case batteryPct = "battery_pct"
        case charging
        case online
        case appVersion = "app_version"
        case lastSeenMs = "last_seen_ms"
        case updatedAtMs = "updated_at_ms"
        case revoked
    }

    init(
        deviceId: String,
        displayName: String,
        deviceType: DeviceType,
        platform: String,
        capabilities: [String] = [],
        lanUrls: [String] = [],
        vpnUrls: [String] = [],
        perDeviceSettings: MeshDeviceSettings = MeshDeviceSettings(),
        batteryPct: Int = -1,
        charging: Bool = false,
        online: Bool = false,
        appVersion: String = "6.11.0",
        lastSeenMs: Int64 = 0,
        updatedAtMs: Int64 = 0,
        revoked: Bool = false
    ) {
        self.deviceId = deviceId
        self.displayName = displayName
        self.deviceType = deviceType
        self.platform = platform
        self.capabilities = capabilities
        self.lanUrls = lanUrls
        self.vpnUrls = vpnUrls
        self.perDeviceSettings = perDeviceSettings
        self.batteryPct = batteryPct
        self.charging = charging
        self.online = online
        self.appVersion = appVersion
        self.lastSeenMs = lastSeenMs
        self.updatedAtMs = updatedAtMs
        self.revoked = revoked
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        deviceId = try c.decode(String.self, forKey: .deviceId)
        displayName = try c.decodeIfPresent(String.self, forKey: .displayName) ?? deviceId
        if let dt = try? c.decode(DeviceType.self, forKey: .deviceType) {
            deviceType = dt
        } else if let raw = try c.decodeIfPresent(String.self, forKey: .deviceType) {
            deviceType = DeviceType.fromWire(raw)
        } else {
            deviceType = .other
        }
        platform = try c.decodeIfPresent(String.self, forKey: .platform) ?? "unknown"
        capabilities = try c.decodeIfPresent([String].self, forKey: .capabilities) ?? []
        lanUrls = try c.decodeIfPresent([String].self, forKey: .lanUrls) ?? []
        vpnUrls = try c.decodeIfPresent([String].self, forKey: .vpnUrls) ?? []
        perDeviceSettings = try c.decodeIfPresent(MeshDeviceSettings.self, forKey: .perDeviceSettings) ?? MeshDeviceSettings()
        batteryPct = try c.decodeIfPresent(Int.self, forKey: .batteryPct) ?? -1
        charging = try c.decodeIfPresent(Bool.self, forKey: .charging) ?? false
        online = try c.decodeIfPresent(Bool.self, forKey: .online) ?? false
        appVersion = try c.decodeIfPresent(String.self, forKey: .appVersion) ?? "6.11.0"
        lastSeenMs = try c.decodeIfPresent(Int64.self, forKey: .lastSeenMs) ?? 0
        updatedAtMs = try c.decodeIfPresent(Int64.self, forKey: .updatedAtMs) ?? 0
        if let b = try? c.decode(Bool.self, forKey: .revoked) {
            revoked = b
        } else if let n = try? c.decode(Int.self, forKey: .revoked) {
            revoked = n != 0
        } else {
            revoked = false
        }
    }

    var platformDisplayName: String {
        switch platform.lowercased() {
        case "windows": return "Windows"
        case "android": return "Android"
        case "ipados": return "iPadOS"
        case "ios": return "iOS"
        default: return platform.isEmpty ? "Unknown" : platform.capitalized
        }
    }

    func toWireDict() -> [String: Any] {
        [
            "device_id": deviceId,
            "display_name": displayName,
            "device_type": deviceType.rawValue,
            "platform": platform,
            "capabilities": capabilities,
            "lan_urls": lanUrls,
            "vpn_urls": vpnUrls,
            "per_device_settings": perDeviceSettings.toWireDict(),
            "battery_pct": batteryPct,
            "charging": charging,
            "app_version": appVersion,
            "last_seen_ms": lastSeenMs,
            "updated_at_ms": updatedAtMs,
            "revoked": revoked ? 1 : 0
        ]
    }

    static func fromWireDict(_ dict: [String: Any]) -> MeshDeviceRecord? {
        guard let devId = (dict["device_id"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
              !devId.isEmpty else {
            return nil
        }
        func int64Val(_ key: String) -> Int64 {
            if let v = dict[key] as? Int64 { return v }
            if let v = dict[key] as? Int { return Int64(v) }
            if let n = dict[key] as? NSNumber { return n.int64Value }
            if let s = dict[key] as? String, let v = Int64(s) { return v }
            return 0
        }
        func boolVal(_ key: String) -> Bool {
            if let b = dict[key] as? Bool { return b }
            if let n = dict[key] as? NSNumber { return n.intValue != 0 }
            if let s = dict[key] as? String { return s == "1" || s.lowercased() == "true" }
            return false
        }
        let batt: Int
        if let n = dict["battery_pct"] as? Int { batt = n }
        else if let n = dict["battery_pct"] as? NSNumber { batt = n.intValue }
        else { batt = -1 }

        let pdsDict = (dict["per_device_settings"] as? [String: Any]) ?? [:]
        let rawName = ((dict["display_name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let rawType = (dict["device_type"] as? String) ?? "other"
        let rawPlat = ((dict["platform"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()

        return MeshDeviceRecord(
            deviceId: devId,
            displayName: rawName.isEmpty ? devId : rawName,
            deviceType: DeviceType.fromWire(rawType),
            platform: rawPlat.isEmpty ? "unknown" : rawPlat,
            capabilities: (dict["capabilities"] as? [String]) ?? [],
            lanUrls: (dict["lan_urls"] as? [String]) ?? [],
            vpnUrls: (dict["vpn_urls"] as? [String]) ?? [],
            perDeviceSettings: MeshDeviceSettings.fromWireDict(pdsDict),
            batteryPct: batt,
            charging: boolVal("charging"),
            online: boolVal("online"),
            appVersion: (dict["app_version"] as? String) ?? "6.11.0",
            lastSeenMs: int64Val("last_seen_ms"),
            updatedAtMs: int64Val("updated_at_ms"),
            revoked: boolVal("revoked")
        )
    }
}

struct EncryptedGlobalConfig: Codable, Equatable, Sendable {
    var updatedAtMs: Int64
    var iv: String
    var ciphertext: String

    enum CodingKeys: String, CodingKey {
        case updatedAtMs = "updated_at_ms"
        case iv
        case ciphertext
    }

    func toWireDict() -> [String: Any] {
        [
            "updated_at_ms": updatedAtMs,
            "iv": iv,
            "ciphertext": ciphertext
        ]
    }

    static func fromWireDict(_ dict: [String: Any]) -> EncryptedGlobalConfig? {
        guard let iv = dict["iv"] as? String, !iv.isEmpty,
              let ct = dict["ciphertext"] as? String, !ct.isEmpty else {
            return nil
        }
        let ts: Int64
        if let v = dict["updated_at_ms"] as? Int64 { ts = v }
        else if let v = dict["updated_at_ms"] as? Int { ts = Int64(v) }
        else if let n = dict["updated_at_ms"] as? NSNumber { ts = n.int64Value }
        else if let s = dict["updated_at_ms"] as? String, let v = Int64(s) { ts = v }
        else { ts = 0 }
        return EncryptedGlobalConfig(updatedAtMs: ts, iv: iv, ciphertext: ct)
    }
}

struct MeshConversationTurn: Codable, Equatable, Sendable {
    var role: String // "user" | "assistant"
    var text: String
    var tsMs: Int64
    var deviceName: String

    enum CodingKeys: String, CodingKey {
        case role
        case text
        case tsMs = "ts_ms"
        case deviceName = "device_name"
    }

    init(role: String, text: String, tsMs: Int64, deviceName: String) {
        self.role = role
        self.text = text
        self.tsMs = tsMs
        self.deviceName = deviceName
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        role = try c.decodeIfPresent(String.self, forKey: .role) ?? "user"
        text = try c.decodeIfPresent(String.self, forKey: .text) ?? ""
        tsMs = try c.decodeIfPresent(Int64.self, forKey: .tsMs) ?? 0
        deviceName = try c.decodeIfPresent(String.self, forKey: .deviceName) ?? ""
    }

    func toWireDict() -> [String: Any] {
        [
            "role": role,
            "text": text,
            "ts_ms": tsMs,
            "device_name": deviceName
        ]
    }

    static func fromWireDict(_ dict: [String: Any]) -> MeshConversationTurn? {
        let text = ((dict["text"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return nil }
        let role = ((dict["role"] as? String) ?? "user").lowercased()
        let ts: Int64
        if let v = dict["ts_ms"] as? Int64 { ts = v }
        else if let v = dict["ts_ms"] as? Int { ts = Int64(v) }
        else if let n = dict["ts_ms"] as? NSNumber { ts = n.int64Value }
        else if let s = dict["ts_ms"] as? String, let v = Int64(s) { ts = v }
        else { ts = 0 }
        let devName = (dict["device_name"] as? String) ?? ""
        return MeshConversationTurn(role: role, text: text, tsMs: ts, deviceName: devName)
    }
}

struct EncryptedConversationTail: Codable, Equatable, Sendable {
    var updatedAtMs: Int64
    var iv: String
    var ciphertext: String

    enum CodingKeys: String, CodingKey {
        case updatedAtMs = "updated_at_ms"
        case iv
        case ciphertext
    }

    func toWireDict() -> [String: Any] {
        [
            "updated_at_ms": updatedAtMs,
            "iv": iv,
            "ciphertext": ciphertext
        ]
    }

    static func fromWireDict(_ dict: [String: Any]) -> EncryptedConversationTail? {
        guard let iv = dict["iv"] as? String, !iv.isEmpty,
              let ct = dict["ciphertext"] as? String, !ct.isEmpty else {
            return nil
        }
        let ts: Int64
        if let v = dict["updated_at_ms"] as? Int64 { ts = v }
        else if let v = dict["updated_at_ms"] as? Int { ts = Int64(v) }
        else if let n = dict["updated_at_ms"] as? NSNumber { ts = n.int64Value }
        else if let s = dict["updated_at_ms"] as? String, let v = Int64(s) { ts = v }
        else { ts = 0 }
        return EncryptedConversationTail(updatedAtMs: ts, iv: iv, ciphertext: ct)
    }
}

struct JarvisSettings: Codable, Equatable, Sendable {
    var provider: AiProvider = .gemini
    var geminiModel: String = GeminiModel.hydrogen.rawValue
    var thinkingLevel: ThinkingLevel = .minimal
    var autoEscalateStrongModel: Bool = true
    var strongModel: String = GeminiModel.neon.rawValue
    var liveVoiceModeEnabled: Bool = true
    var liveVoiceModel: String = LiveVoiceModel.gemini4Live.rawValue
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
    var voiceProfileEn: VoiceProfile = .charon
    var voiceProfileDe: VoiceProfile = .charon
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

    // Unified N-Device Mesh v5.0.0 fields
    var deviceId: String = ""
    var deviceName: String = ""
    var deviceType: DeviceType = DeviceType.detectAppleDeviceTypeNonIsolated()
    var meshId: String = ""
    var liveClipboardAutoSync: Bool = false
    var conversationContinuityEnabled: Bool = true
    var meshGlobalConfigUpdatedAtMs: Int64 = 0

    // Autonomous Action Limit & Per-Mesh Cost Currency (v5.8.0)
    static let minAgentSteps: Int = 2
    static let maxAgentStepsLimit: Int = 50
    static let defaultAgentSteps: Int = 14

    static func clampAgentSteps(_ value: Int) -> Int {
        min(maxAgentStepsLimit, max(minAgentSteps, value))
    }

    var maxAgentSteps: Int = 14
    var costCurrency: CostCurrency = .eur
    var notesAutoShowWindow: Bool = true
    /// Device-local Master Power Switch (v6.2.1) — intentionally excluded from global mesh config sync.
    var jarvisEnabled: Bool = true

    // Google Workspace (Free) & Spotify Web API (v6.7.0)
    var googleClientId: String = ""
    var googleAccountEmail: String = ""
    var googleNotesDriveSyncEnabled: Bool = true
    var googleWorkspaceEnterpriseKeep: Bool = false
    var spotifyClientId: String = ""
    var spotifyAccountName: String = ""
    var spotifyProductTier: String = ""

    // Mesh Priority Devices per category (v6.9.0) — synced atomically in encrypted mesh_global_config
    var priorityDevices: [String: String] = [:]

    static func normalizePriorityDevices(_ raw: [String: String]) -> [String: String] {
        var out: [String: String] = [:]
        for (rawKey, rawVal) in raw {
            let cleanKey = rawKey.trimmingCharacters(in: .whitespacesAndNewlines)
            let cleanVal = rawVal.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !cleanKey.isEmpty, !cleanVal.isEmpty else { continue }
            let canonicalKey = DeviceType.fromWire(cleanKey).rawValue
            out[canonicalKey] = cleanVal
        }
        return out
    }

    enum CodingKeys: String, CodingKey {
        case provider, geminiModel, thinkingLevel, autoEscalateStrongModel, strongModel
        case liveVoiceModeEnabled, liveVoiceModel
        case openAiBaseUrl, openAiModel, safetyMode, personaStyle, hudTheme
        case userTitle, customSystemNotes, ttsEnabled, neuralJarvisVoice, voiceProfile, voiceProfileEn, voiceProfileDe, intercomDspEnabled
        case soundEffectsEnabled, showOverlayCaptions, continuousConversation, languageMode
        case foregroundWakeEnabled, wakePhrase, pcBridgeUrl, homeAssistantUrl, alexaDefaultDevice
        case alexaWebhookUrl, deviceId, deviceName, deviceType, meshId
        case liveClipboardAutoSync, conversationContinuityEnabled, meshGlobalConfigUpdatedAtMs
        case maxAgentSteps, costCurrency, notesAutoShowWindow, jarvisEnabled
        case googleClientId, googleAccountEmail, googleNotesDriveSyncEnabled, googleWorkspaceEnterpriseKeep
        case spotifyClientId, spotifyAccountName, spotifyProductTier
        case priorityDevices
    }

    init() {}

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        provider = try c.decodeIfPresent(AiProvider.self, forKey: .provider) ?? .gemini
        geminiModel = try c.decodeIfPresent(String.self, forKey: .geminiModel) ?? GeminiModel.hydrogen.rawValue
        if let tl = try? c.decode(ThinkingLevel.self, forKey: .thinkingLevel) {
            thinkingLevel = tl
        } else if let tlStr = try c.decodeIfPresent(String.self, forKey: .thinkingLevel) {
            thinkingLevel = ThinkingLevel.fromWire(tlStr)
        } else {
            thinkingLevel = .minimal
        }
        autoEscalateStrongModel = try c.decodeIfPresent(Bool.self, forKey: .autoEscalateStrongModel) ?? true
        strongModel = try c.decodeIfPresent(String.self, forKey: .strongModel) ?? GeminiModel.neon.rawValue
        liveVoiceModeEnabled = try c.decodeIfPresent(Bool.self, forKey: .liveVoiceModeEnabled) ?? true
        liveVoiceModel = try c.decodeIfPresent(String.self, forKey: .liveVoiceModel) ?? LiveVoiceModel.gemini4Live.rawValue
        openAiBaseUrl = try c.decodeIfPresent(String.self, forKey: .openAiBaseUrl) ?? "https://api.openai.com/v1"
        openAiModel = try c.decodeIfPresent(String.self, forKey: .openAiModel) ?? "gpt-4o-mini"
        safetyMode = try c.decodeIfPresent(SafetyMode.self, forKey: .safetyMode) ?? .autonomous
        personaStyle = try c.decodeIfPresent(PersonaStyle.self, forKey: .personaStyle) ?? .classicStark
        hudTheme = try c.decodeIfPresent(HudTheme.self, forKey: .hudTheme) ?? .jarvisAmber
        userTitle = try c.decodeIfPresent(String.self, forKey: .userTitle) ?? "Sir"
        customSystemNotes = try c.decodeIfPresent(String.self, forKey: .customSystemNotes) ?? ""
        ttsEnabled = try c.decodeIfPresent(Bool.self, forKey: .ttsEnabled) ?? true
        neuralJarvisVoice = try c.decodeIfPresent(Bool.self, forKey: .neuralJarvisVoice) ?? true
        let decodedVoice = try c.decodeIfPresent(VoiceProfile.self, forKey: .voiceProfile) ?? .charon
        voiceProfile = decodedVoice
        voiceProfileEn = try c.decodeIfPresent(VoiceProfile.self, forKey: .voiceProfileEn) ?? decodedVoice
        voiceProfileDe = try c.decodeIfPresent(VoiceProfile.self, forKey: .voiceProfileDe) ?? decodedVoice
        intercomDspEnabled = try c.decodeIfPresent(Bool.self, forKey: .intercomDspEnabled) ?? true
        soundEffectsEnabled = try c.decodeIfPresent(Bool.self, forKey: .soundEffectsEnabled) ?? true
        showOverlayCaptions = try c.decodeIfPresent(Bool.self, forKey: .showOverlayCaptions) ?? false
        continuousConversation = try c.decodeIfPresent(Bool.self, forKey: .continuousConversation) ?? true
        languageMode = try c.decodeIfPresent(LanguageMode.self, forKey: .languageMode) ?? .bilingualEnDe
        foregroundWakeEnabled = try c.decodeIfPresent(Bool.self, forKey: .foregroundWakeEnabled) ?? true
        wakePhrase = try c.decodeIfPresent(WakePhrase.self, forKey: .wakePhrase) ?? .heyJarvis
        pcBridgeUrl = try c.decodeIfPresent(String.self, forKey: .pcBridgeUrl) ?? ""
        homeAssistantUrl = try c.decodeIfPresent(String.self, forKey: .homeAssistantUrl) ?? ""
        alexaDefaultDevice = try c.decodeIfPresent(String.self, forKey: .alexaDefaultDevice) ?? ""
        alexaWebhookUrl = try c.decodeIfPresent(String.self, forKey: .alexaWebhookUrl) ?? ""
        deviceId = try c.decodeIfPresent(String.self, forKey: .deviceId) ?? ""
        deviceName = try c.decodeIfPresent(String.self, forKey: .deviceName) ?? ""
        deviceType = try c.decodeIfPresent(DeviceType.self, forKey: .deviceType) ?? DeviceType.detectAppleDeviceTypeNonIsolated()
        meshId = try c.decodeIfPresent(String.self, forKey: .meshId) ?? ""
        liveClipboardAutoSync = try c.decodeIfPresent(Bool.self, forKey: .liveClipboardAutoSync) ?? false
        conversationContinuityEnabled = try c.decodeIfPresent(Bool.self, forKey: .conversationContinuityEnabled) ?? true
        meshGlobalConfigUpdatedAtMs = try c.decodeIfPresent(Int64.self, forKey: .meshGlobalConfigUpdatedAtMs) ?? 0
        let decodedSteps = try c.decodeIfPresent(Int.self, forKey: .maxAgentSteps) ?? Self.defaultAgentSteps
        maxAgentSteps = Self.clampAgentSteps(decodedSteps)
        if let decodedCurrency = try? c.decode(CostCurrency.self, forKey: .costCurrency) {
            costCurrency = decodedCurrency
        } else if let currencyStr = try c.decodeIfPresent(String.self, forKey: .costCurrency) {
            costCurrency = CostCurrency.fromCode(currencyStr)
        } else {
            costCurrency = .eur
        }
        notesAutoShowWindow = try c.decodeIfPresent(Bool.self, forKey: .notesAutoShowWindow) ?? true
        jarvisEnabled = try c.decodeIfPresent(Bool.self, forKey: .jarvisEnabled) ?? true
        googleClientId = try c.decodeIfPresent(String.self, forKey: .googleClientId) ?? ""
        googleAccountEmail = try c.decodeIfPresent(String.self, forKey: .googleAccountEmail) ?? ""
        googleNotesDriveSyncEnabled = try c.decodeIfPresent(Bool.self, forKey: .googleNotesDriveSyncEnabled) ?? true
        googleWorkspaceEnterpriseKeep = try c.decodeIfPresent(Bool.self, forKey: .googleWorkspaceEnterpriseKeep) ?? false
        spotifyClientId = try c.decodeIfPresent(String.self, forKey: .spotifyClientId) ?? ""
        spotifyAccountName = try c.decodeIfPresent(String.self, forKey: .spotifyAccountName) ?? ""
        spotifyProductTier = try c.decodeIfPresent(String.self, forKey: .spotifyProductTier) ?? ""
        let decodedPriority = try c.decodeIfPresent([String: String].self, forKey: .priorityDevices) ?? [:]
        priorityDevices = Self.normalizePriorityDevices(decodedPriority)
    }

    func resolveVoice(for language: SpokenLanguage) -> VoiceProfile {
        language == .german ? voiceProfileDe : voiceProfileEn
    }

    var hasDistinctBilingualVoices: Bool {
        languageMode == .bilingualEnDe && voiceProfileEn != voiceProfileDe
    }
}

struct JarvisMemory: Codable, Identifiable, Equatable, Sendable {
    var id: String { key }
    var key: String
    var content: String
    var category: String
    var updatedAtMs: Int64
    var deleted: Bool = false
}

/// Persistent CRDT mesh-synced Markdown note wire-compatible with Windows & Android (`v6.2.0`).
struct JarvisNote: Identifiable, Codable, Equatable, Sendable {
    var id: String { noteId }
    var noteId: String
    var title: String
    var notebook: String = "Inbox"
    var tags: [String] = []
    var contentMd: String
    var pinned: Bool = false
    var archived: Bool = false
    var deleted: Bool = false
    var sourceContext: String = ""
    var createdAtMs: Int64
    var updatedAtMs: Int64

    enum CodingKeys: String, CodingKey {
        case noteId = "note_id"
        case title
        case notebook
        case tags
        case tagsJson = "tags_json"
        case contentMd = "content_md"
        case pinned
        case archived
        case deleted
        case sourceContext = "source_context"
        case createdAtMs = "created_at_ms"
        case updatedAtMs = "updated_at_ms"
    }

    init(
        noteId: String,
        title: String,
        notebook: String = "Inbox",
        tags: [String] = [],
        contentMd: String,
        pinned: Bool = false,
        archived: Bool = false,
        deleted: Bool = false,
        sourceContext: String = "",
        createdAtMs: Int64,
        updatedAtMs: Int64
    ) {
        self.noteId = noteId
        self.title = title
        let cleanNb = notebook.trimmingCharacters(in: .whitespacesAndNewlines)
        self.notebook = cleanNb.isEmpty ? "Inbox" : cleanNb
        self.tags = Self.normalizeTags(tags)
        self.contentMd = contentMd
        self.pinned = pinned
        self.archived = archived
        self.deleted = deleted
        self.sourceContext = sourceContext
        self.createdAtMs = createdAtMs
        self.updatedAtMs = updatedAtMs
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        noteId = try c.decode(String.self, forKey: .noteId)
        let decodedTitle = try c.decodeIfPresent(String.self, forKey: .title) ?? "Untitled Note"
        title = decodedTitle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "Untitled Note" : decodedTitle
        let decodedNb = try c.decodeIfPresent(String.self, forKey: .notebook) ?? "Inbox"
        notebook = decodedNb.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "Inbox" : decodedNb
        if let arr = try? c.decode([String].self, forKey: .tags) {
            tags = Self.normalizeTags(arr)
        } else if let rawJson = try c.decodeIfPresent(String.self, forKey: .tagsJson) {
            tags = Self.parseTagsJson(rawJson)
        } else {
            tags = []
        }
        contentMd = try c.decodeIfPresent(String.self, forKey: .contentMd) ?? ""
        if let b = try? c.decode(Bool.self, forKey: .pinned) {
            pinned = b
        } else if let n = try? c.decode(Int.self, forKey: .pinned) {
            pinned = n != 0
        } else {
            pinned = false
        }
        if let b = try? c.decode(Bool.self, forKey: .archived) {
            archived = b
        } else if let n = try? c.decode(Int.self, forKey: .archived) {
            archived = n != 0
        } else {
            archived = false
        }
        if let b = try? c.decode(Bool.self, forKey: .deleted) {
            deleted = b
        } else if let n = try? c.decode(Int.self, forKey: .deleted) {
            deleted = n != 0
        } else {
            deleted = false
        }
        sourceContext = try c.decodeIfPresent(String.self, forKey: .sourceContext) ?? ""
        updatedAtMs = try c.decodeIfPresent(Int64.self, forKey: .updatedAtMs) ?? 0
        let decodedCreated = try c.decodeIfPresent(Int64.self, forKey: .createdAtMs) ?? 0
        createdAtMs = decodedCreated > 0 ? decodedCreated : updatedAtMs
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(noteId, forKey: .noteId)
        try c.encode(title, forKey: .title)
        try c.encode(notebook, forKey: .notebook)
        try c.encode(tags, forKey: .tags)
        try c.encode(Self.encodeTagsJson(tags), forKey: .tagsJson)
        try c.encode(contentMd, forKey: .contentMd)
        try c.encode(pinned, forKey: .pinned)
        try c.encode(archived, forKey: .archived)
        try c.encode(deleted, forKey: .deleted)
        try c.encode(sourceContext, forKey: .sourceContext)
        try c.encode(createdAtMs, forKey: .createdAtMs)
        try c.encode(updatedAtMs, forKey: .updatedAtMs)
    }

    static func normalizeTags(_ raw: [String]) -> [String] {
        var seen: Set<String> = []
        var out: [String] = []
        for item in raw {
            let clean = item
                .trimmingCharacters(in: .whitespacesAndNewlines)
                .trimmingCharacters(in: CharacterSet(charactersIn: "#"))
            guard !clean.isEmpty else { continue }
            let key = clean.lowercased()
            if !seen.contains(key) {
                seen.insert(key)
                out.append(clean)
            }
        }
        return out
    }

    static func encodeTagsJson(_ tags: [String]) -> String {
        let cleaned = normalizeTags(tags)
        guard let data = try? JSONSerialization.data(withJSONObject: cleaned, options: []),
              let str = String(data: data, encoding: .utf8) else {
            return "[]"
        }
        return str
    }

    static func parseTagsJson(_ raw: String) -> [String] {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return [] }
        if let data = trimmed.data(using: .utf8),
           let parsed = try? JSONSerialization.jsonObject(with: data) as? [Any] {
            let strs = parsed.compactMap { $0 as? String }
            return normalizeTags(strs)
        }
        let parts = trimmed.split(separator: ",").map { String($0) }
        return normalizeTags(parts)
    }

    func toWireDict() -> [String: Any] {
        let out: [String: Any] = [
            "note_id": noteId,
            "title": title,
            "notebook": notebook,
            "tags_json": Self.encodeTagsJson(tags),
            "content_md": contentMd,
            "pinned": pinned ? 1 : 0,
            "archived": archived ? 1 : 0,
            "deleted": deleted ? 1 : 0,
            "source_context": sourceContext,
            "created_at_ms": createdAtMs,
            "updated_at_ms": updatedAtMs
        ]
        return out
    }

    static func fromWireDict(_ dict: [String: Any]) -> JarvisNote? {
        var rawNoteId = ""
        if let s = dict["note_id"] as? String {
            rawNoteId = s
        } else if let s = dict["id"] as? String {
            rawNoteId = s
        }
        let cleanId = rawNoteId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanId.isEmpty else { return nil }

        func int64Val(_ key: String) -> Int64 {
            guard let raw = dict[key] else { return 0 }
            if let v = raw as? Int64 { return v }
            if let v = raw as? Int { return Int64(v) }
            if let n = raw as? NSNumber { return n.int64Value }
            if let s = raw as? String, let v = Int64(s.trimmingCharacters(in: .whitespacesAndNewlines)) { return v }
            return 0
        }

        func boolVal(_ key: String) -> Bool {
            guard let raw = dict[key] else { return false }
            if let b = raw as? Bool { return b }
            if let n = raw as? NSNumber { return n.intValue != 0 }
            if let s = raw as? String {
                let low = s.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                return low == "1" || low == "true"
            }
            return false
        }

        var rawTitle = ""
        if let s = dict["title"] as? String {
            rawTitle = s.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        let finalTitle = rawTitle.isEmpty ? "Untitled Note" : rawTitle

        var rawNotebook = ""
        if let s = dict["notebook"] as? String {
            rawNotebook = s.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        let finalNotebook = rawNotebook.isEmpty ? "Inbox" : rawNotebook

        var parsedTags: [String] = []
        if let rawJson = dict["tags_json"] as? String {
            parsedTags = parseTagsJson(rawJson)
        } else if let arr = dict["tags_json"] as? [String] {
            parsedTags = normalizeTags(arr)
        } else if let arr = dict["tags"] as? [String] {
            parsedTags = normalizeTags(arr)
        } else if let rawStr = dict["tags"] as? String {
            parsedTags = parseTagsJson(rawStr)
        }

        var contentMd = ""
        if let s = dict["content_md"] as? String {
            contentMd = s
        } else if let s = dict["content"] as? String {
            contentMd = s
        }

        var sourceContext = ""
        if let s = dict["source_context"] as? String {
            sourceContext = s
        }

        let updatedMs = int64Val("updated_at_ms")
        let rawCreatedMs = int64Val("created_at_ms")
        let createdMs = rawCreatedMs > 0 ? rawCreatedMs : updatedMs

        return JarvisNote(
            noteId: cleanId,
            title: finalTitle,
            notebook: finalNotebook,
            tags: parsedTags,
            contentMd: contentMd,
            pinned: boolVal("pinned"),
            archived: boolVal("archived"),
            deleted: boolVal("deleted"),
            sourceContext: sourceContext,
            createdAtMs: createdMs,
            updatedAtMs: updatedMs
        )
    }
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
    var dismissedAtMs: Int64 = 0
    var updatedAtMs: Int64
    var deleted: Bool = false

    enum CodingKeys: String, CodingKey {
        case syncUid, title, message, triggerAtMs, repeatDaily, isBriefing, active, dismissedAtMs, updatedAtMs, deleted
    }

    init(
        syncUid: String,
        title: String,
        message: String,
        triggerAtMs: Int64,
        repeatDaily: Bool = false,
        isBriefing: Bool = false,
        active: Bool = true,
        dismissedAtMs: Int64 = 0,
        updatedAtMs: Int64,
        deleted: Bool = false
    ) {
        self.syncUid = syncUid
        self.title = title
        self.message = message
        self.triggerAtMs = triggerAtMs
        self.repeatDaily = repeatDaily
        self.isBriefing = isBriefing
        self.active = active
        self.dismissedAtMs = dismissedAtMs
        self.updatedAtMs = updatedAtMs
        self.deleted = deleted
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        syncUid = try c.decode(String.self, forKey: .syncUid)
        title = try c.decodeIfPresent(String.self, forKey: .title) ?? "Reminder"
        message = try c.decodeIfPresent(String.self, forKey: .message) ?? ""
        triggerAtMs = try c.decodeIfPresent(Int64.self, forKey: .triggerAtMs) ?? 0
        repeatDaily = try c.decodeIfPresent(Bool.self, forKey: .repeatDaily) ?? false
        isBriefing = try c.decodeIfPresent(Bool.self, forKey: .isBriefing) ?? false
        active = try c.decodeIfPresent(Bool.self, forKey: .active) ?? true
        dismissedAtMs = try c.decodeIfPresent(Int64.self, forKey: .dismissedAtMs) ?? 0
        updatedAtMs = try c.decodeIfPresent(Int64.self, forKey: .updatedAtMs) ?? 0
        deleted = try c.decodeIfPresent(Bool.self, forKey: .deleted) ?? false
    }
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
    var remoteDeviceName: String = ""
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
    var meshId: String = ""
    var onlinePeerCount: Int = 0
    var totalMeshDevices: Int = 0
    var onlineDeviceIds: Set<String> = []
}
