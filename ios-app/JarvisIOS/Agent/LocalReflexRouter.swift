import Foundation
import UIKit

enum LocalReflexKind: String, Equatable, Sendable {
    case time
    case date
    case battery
    case clipboardRead
}

struct LocalReflexResult: Equatable, Sendable {
    let reply: String
    let language: SpokenLanguage
    let kind: LocalReflexKind
}

struct LocalReflexContext: Sendable {
    let now: Date
    let timeZone: TimeZone
    let batteryPct: Int
    let charging: Bool
    let thermalLabelEn: String
    let thermalLabelDe: String
    let freeStorageGb: Double?
    let clipboardText: String?
    let userTitle: String
    let languageMode: LanguageMode

    init(
        now: Date = Date(),
        timeZone: TimeZone = .current,
        batteryPct: Int = 100,
        charging: Bool = false,
        thermalLabelEn: String = "Nominal",
        thermalLabelDe: String = "normal",
        freeStorageGb: Double? = nil,
        clipboardText: String? = nil,
        userTitle: String = "Sir",
        languageMode: LanguageMode = .bilingualEnDe
    ) {
        self.now = now
        self.timeZone = timeZone
        self.batteryPct = batteryPct
        self.charging = charging
        self.thermalLabelEn = thermalLabelEn
        self.thermalLabelDe = thermalLabelDe
        self.freeStorageGb = freeStorageGb
        self.clipboardText = clipboardText
        self.userTitle = userTitle
        self.languageMode = languageMode
    }
}

/// Tier 0 zero-cloud instant local reflex router (`<50 ms`) for unambiguous EN + DE queries:
/// local time, today's date, battery/device status, and clipboard readback.
enum LocalReflexRouter {
    private static let wakePrefixes: [String] = [
        "hey jarvis", "ok jarvis", "okay jarvis", "hallo jarvis", "hi jarvis", "jarvis"
    ]

    private static let compoundGuards: [String] = [
        " and ", " und ", " then ", " dann "
    ]

    private static let timeRejectTokens: [String] = [
        " in ", " at ", " um ", " until ", " bis ", " alarm", " timer", " wecker",
        " timezone", " zeitzone", " flight", " flug", " train", " zug", " bus"
    ]

    private static let dateRejectTokens: [String] = [
        " next ", " last ", " nächst", " naechst", " letzt", " until ", " bis ",
        " christmas", " weihnacht", " ostern", " easter", " birthday", " geburtstag"
    ]

    private static let otherDeviceTokens: [String] = [
        "pc", "laptop", "notebook", "desktop", "computer", "windows", "android",
        "rechner", "watch", "airpods", "headphones", "kopfhörer", "kopfhoerer",
        "mesh", "handy", "phone"
    ]

    private static let clipboardRejectTokens: [String] = [
        "copy", "kopier", "write", "schreib", "send", "schick", "push", "pull",
        "sync", "pc", "mesh", "clear", "lösch", "loesch", "leeren"
    ]

    private static let timeEn: Set<String> = [
        "what time is it", "what's the time", "whats the time", "what is the time",
        "what is the current time", "what time is it now", "tell me the time",
        "current time", "time please", "do you have the time",
        "what's the current time", "whats the current time"
    ]

    private static let timeDe: Set<String> = [
        "wie spät ist es", "wie spaet ist es", "wie spät ist es jetzt", "wie spaet ist es jetzt",
        "wie viel uhr ist es", "wieviel uhr ist es", "welche uhrzeit ist es",
        "welche uhrzeit haben wir", "was ist die uhrzeit", "wie spät haben wir es",
        "wie spaet haben wir es", "wie spät haben wir", "wie spaet haben wir",
        "sag mir die uhrzeit", "aktuelle uhrzeit", "uhrzeit", "uhrzeit bitte",
        "wie spät", "wie spaet"
    ]

    private static let dateEn: Set<String> = [
        "what's the date", "whats the date", "what is the date", "what date is it",
        "what is today's date", "what is todays date", "what's today's date",
        "whats todays date", "what day is it", "what day is today",
        "what's today", "whats today", "today's date", "todays date",
        "current date", "date please"
    ]

    private static let dateDe: Set<String> = [
        "welches datum ist heute", "welches datum haben wir", "welches datum haben wir heute",
        "welches datum", "welches datum ist", "welcher tag ist heute",
        "was für ein tag ist heute", "was fuer ein tag ist heute",
        "was ist heute für ein tag", "was ist heute fuer ein tag",
        "heutiges datum", "aktuelles datum", "datum", "datum bitte"
    ]

    private static let batteryEn: Set<String> = [
        "battery", "battery level", "battery status", "battery percentage",
        "how much battery", "how much battery do i have", "how much battery is left",
        "what's my battery", "whats my battery", "what is my battery",
        "what's the battery", "whats the battery", "what is the battery",
        "what is the battery level", "check battery"
    ]

    private static let statusEn: Set<String> = [
        "status", "device status", "system status", "status report",
        "diagnostics", "system diagnostics"
    ]

    private static let batteryDe: Set<String> = [
        "akku", "akkustand", "akkustatus", "wie ist der akkustand", "wie ist mein akkustand",
        "wie hoch ist der akku", "wie viel akku habe ich", "wieviel akku habe ich",
        "wie viel akku", "wieviel akku", "wie viel prozent akku", "wieviel prozent akku",
        "batterie", "batteriestand", "batteriestatus"
    ]

    private static let statusDe: Set<String> = [
        "gerätestatus", "geraetestatus", "systemstatus", "statusbericht",
        "diagnose", "systemdiagnose"
    ]

    private static let clipboardEn: Set<String> = [
        "read clipboard", "read my clipboard", "read the clipboard",
        "what's in my clipboard", "whats in my clipboard", "what is in my clipboard",
        "what's on my clipboard", "whats on my clipboard", "what is on my clipboard",
        "what's in the clipboard", "whats in the clipboard", "what is in the clipboard",
        "show clipboard", "clipboard"
    ]

    private static let clipboardDe: Set<String> = [
        "zwischenablage vorlesen", "lies die zwischenablage vor", "lies meine zwischenablage vor",
        "lies die zwischenablage", "lies meine zwischenablage", "lies zwischenablage",
        "was ist in der zwischenablage", "was steht in der zwischenablage",
        "was ist in meiner zwischenablage", "was steht in meiner zwischenablage",
        "zwischenablage lesen", "zwischenablage zeigen", "zwischenablage"
    ]

    /// Evaluates a live typed command on the MainActor using live Apple telemetry & clipboard.
    @MainActor
    static func tryHandleLive(text: String, settings: JarvisSettings) -> LocalReflexResult? {
        let dev = AppleDeviceTelemetry.snapshot()
        let attrs = try? FileManager.default.attributesOfFileSystem(forPath: NSHomeDirectory())
        let freeBytes = (attrs?[.systemFreeSize] as? NSNumber)?.doubleValue
        let freeGb = freeBytes.map { $0 / (1024.0 * 1024.0 * 1024.0) }
        let thermalEn: String
        let thermalDe: String
        switch ProcessInfo.processInfo.thermalState {
        case .nominal:
            thermalEn = "nominal"
            thermalDe = "normal"
        case .fair:
            thermalEn = "warm"
            thermalDe = "leicht erhöht"
        case .serious:
            thermalEn = "hot"
            thermalDe = "hoch"
        case .critical:
            thermalEn = "critical"
            thermalDe = "kritisch"
        @unknown default:
            thermalEn = "nominal"
            thermalDe = "normal"
        }

        let ctx = LocalReflexContext(
            now: Date(),
            timeZone: .current,
            batteryPct: dev.batteryPct,
            charging: dev.charging,
            thermalLabelEn: thermalEn,
            thermalLabelDe: thermalDe,
            freeStorageGb: freeGb,
            clipboardText: UIPasteboard.general.string,
            userTitle: settings.userTitle,
            languageMode: settings.languageMode
        )
        return tryHandle(text: text, context: ctx)
    }

    /// Pure deterministic evaluator (safe to call from any thread & XCTest).
    static func tryHandle(text: String, context: LocalReflexContext) -> LocalReflexResult? {
        let norm = normalize(text)
        guard !norm.isEmpty, norm.count <= 84 else { return nil }
        for guardToken in compoundGuards where norm.contains(guardToken) {
            return nil
        }

        let title = context.userTitle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? "Sir"
            : context.userTitle.trimmingCharacters(in: .whitespacesAndNewlines)

        // 1. Time reflex
        if !containsAny(norm, timeRejectTokens) {
            if timeDe.contains(norm) {
                let lang = resolveLanguage(matched: .german, mode: context.languageMode)
                return LocalReflexResult(reply: formatTimeReply(context: context, lang: lang, title: title), language: lang, kind: .time)
            }
            if timeEn.contains(norm) {
                let lang = resolveLanguage(matched: .english, mode: context.languageMode)
                return LocalReflexResult(reply: formatTimeReply(context: context, lang: lang, title: title), language: lang, kind: .time)
            }
        }

        // 2. Date reflex
        if !containsAny(norm, dateRejectTokens) {
            if dateDe.contains(norm) {
                let lang = resolveLanguage(matched: .german, mode: context.languageMode)
                return LocalReflexResult(reply: formatDateReply(context: context, lang: lang, title: title), language: lang, kind: .date)
            }
            if dateEn.contains(norm) {
                let lang = resolveLanguage(matched: .english, mode: context.languageMode)
                return LocalReflexResult(reply: formatDateReply(context: context, lang: lang, title: title), language: lang, kind: .date)
            }
        }

        // 3. Battery & Device Status reflex
        let normTokens = Set(norm.split(separator: " ").map(String.init))
        let mentionsOtherDevice = otherDeviceTokens.contains { normTokens.contains($0) }
        if !mentionsOtherDevice {
            if batteryDe.contains(norm) {
                let lang = resolveLanguage(matched: .german, mode: context.languageMode)
                return LocalReflexResult(reply: formatBatteryReply(context: context, lang: lang, title: title, fullStatus: false), language: lang, kind: .battery)
            }
            if statusDe.contains(norm) {
                let lang = resolveLanguage(matched: .german, mode: context.languageMode)
                return LocalReflexResult(reply: formatBatteryReply(context: context, lang: lang, title: title, fullStatus: true), language: lang, kind: .battery)
            }
            if batteryEn.contains(norm) {
                let lang = resolveLanguage(matched: .english, mode: context.languageMode)
                return LocalReflexResult(reply: formatBatteryReply(context: context, lang: lang, title: title, fullStatus: false), language: lang, kind: .battery)
            }
            if statusEn.contains(norm) {
                let lang = resolveLanguage(matched: .english, mode: context.languageMode)
                return LocalReflexResult(reply: formatBatteryReply(context: context, lang: lang, title: title, fullStatus: true), language: lang, kind: .battery)
            }
        }

        // 4. Clipboard Read reflex
        if !containsAny(norm, clipboardRejectTokens) {
            if clipboardDe.contains(norm) {
                let lang = resolveLanguage(matched: .german, mode: context.languageMode)
                return LocalReflexResult(reply: formatClipboardReply(context: context, lang: lang, title: title), language: lang, kind: .clipboardRead)
            }
            if clipboardEn.contains(norm) {
                let lang = resolveLanguage(matched: .english, mode: context.languageMode)
                return LocalReflexResult(reply: formatClipboardReply(context: context, lang: lang, title: title), language: lang, kind: .clipboardRead)
            }
        }

        return nil
    }

    // MARK: - Formatting & Normalization

    private static func normalize(_ raw: String) -> String {
        var s = raw
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "\u{2019}", with: "'")
            .replacingOccurrences(of: "\u{2018}", with: "'")

        let collapsed = s.split(whereSeparator: \.isWhitespace).map(String.init).joined(separator: " ")
        s = collapsed

        for prefix in wakePrefixes {
            if s.hasPrefix(prefix) {
                let rest = s.dropFirst(prefix.count)
                if let first = rest.first, first == " " || first == "," || first == ":" || first == "!" {
                    s = String(rest).trimmingCharacters(in: CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: ",:!?.")))
                    break
                }
            }
        }

        return s.trimmingCharacters(in: CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "?!.,;:")))
    }

    private static func containsAny(_ text: String, _ needles: [String]) -> Bool {
        for needle in needles {
            if text.contains(needle) { return true }
        }
        return false
    }

    private static func resolveLanguage(matched: SpokenLanguage, mode: LanguageMode) -> SpokenLanguage {
        switch mode {
        case .germanOnly: return .german
        case .englishOnly: return .english
        case .bilingualEnDe: return matched
        }
    }

    private static func formatTimeReply(context: LocalReflexContext, lang: SpokenLanguage, title: String) -> String {
        let fmt = DateFormatter()
        fmt.timeZone = context.timeZone
        if lang == .german {
            fmt.locale = Locale(identifier: "de_DE")
            fmt.dateFormat = "HH:mm"
            return "Es ist \(fmt.string(from: context.now)) Uhr, \(title)."
        } else {
            fmt.locale = Locale(identifier: "en_US_POSIX")
            fmt.dateFormat = "h:mm a"
            return "It is \(fmt.string(from: context.now)), \(title)."
        }
    }

    private static func formatDateReply(context: LocalReflexContext, lang: SpokenLanguage, title: String) -> String {
        let fmt = DateFormatter()
        fmt.timeZone = context.timeZone
        if lang == .german {
            fmt.locale = Locale(identifier: "de_DE")
            fmt.dateFormat = "EEEE, d. MMMM yyyy"
            return "Heute ist \(fmt.string(from: context.now)), \(title)."
        } else {
            fmt.locale = Locale(identifier: "en_GB")
            fmt.dateFormat = "EEEE, d MMMM yyyy"
            return "Today is \(fmt.string(from: context.now)), \(title)."
        }
    }

    private static func formatBatteryReply(
        context: LocalReflexContext,
        lang: SpokenLanguage,
        title: String,
        fullStatus: Bool
    ) -> String {
        let pct = context.batteryPct
        if lang == .german {
            let battDesc: String
            if pct >= 0 {
                battDesc = "\(pct) Prozent\(context.charging ? " und das Gerät lädt" : "")"
            } else {
                battDesc = "derzeit nicht verfügbar"
            }
            if fullStatus {
                let storagePart = context.freeStorageGb.map { String(format: ", %.1f GB freier Speicher", $0) } ?? ""
                return "Alle Systeme nominal, \(title). Akku bei \(battDesc), Temperatur \(context.thermalLabelDe)\(storagePart)."
            }
            return "Der Akkustand liegt bei \(battDesc), \(title)."
        } else {
            let battDesc: String
            if pct >= 0 {
                battDesc = "\(pct) percent\(context.charging ? " and charging" : "")"
            } else {
                battDesc = "currently unavailable"
            }
            if fullStatus {
                let storagePart = context.freeStorageGb.map { String(format: ", %.1f GB free storage", $0) } ?? ""
                return "All systems nominal, \(title). Battery is at \(battDesc), thermal state \(context.thermalLabelEn)\(storagePart)."
            }
            return "Battery is at \(battDesc), \(title)."
        }
    }

    private static func formatClipboardReply(context: LocalReflexContext, lang: SpokenLanguage, title: String) -> String {
        let raw = (context.clipboardText ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if raw.isEmpty {
            return lang == .german
                ? "Die Zwischenablage ist derzeit leer, \(title)."
                : "The clipboard is currently empty, \(title)."
        }
        let preview = raw.count > 360 ? String(raw.prefix(360)) + "..." : raw
        return lang == .german
            ? "In der Zwischenablage steht: \(preview)"
            : "Your clipboard contains: \(preview)"
    }
}
