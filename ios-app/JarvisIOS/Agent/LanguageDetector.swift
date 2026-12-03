import Foundation

enum LanguageDetector {
    private static let germanWords: Set<String> = [
        "ich", "nicht", "und", "oder", "bitte", "danke", "mein", "meine", "meinem", "auf", "mit", "für",
        "ist", "sind", "war", "wird", "kann", "kannst", "öffne", "schließe", "starte", "stelle", "mache",
        "zeig", "zeige", "sag", "sage", "suche", "wetter", "uhrzeit", "erinnere", "erinnerung", "lautstärke",
        "helligkeit", "bildschirm", "handy", "telefon", "rechner", "musik", "leiser", "lauter", "stumm",
        "wann", "wie", "was", "wo", "warum", "heute", "morgen", "gerne", "natürlich", "erledigt", "abgebrochen"
    ]

    static func detect(text: String, mode: LanguageMode = .bilingualEnDe) -> SpokenLanguage {
        switch mode {
        case .germanOnly: return .german
        case .englishOnly: return .english
        case .bilingualEnDe:
            if text.isEmpty { return .english }
            if text.contains(where: { "äöüÄÖÜß".contains($0) }) { return .german }
            let words = text.lowercased().components(separatedBy: CharacterSet.alphanumerics.inverted)
            let hits = words.reduce(0) { $0 + (germanWords.contains($1) ? 1 : 0) }
            return hits >= 2 ? .german : .english
        }
    }
}
