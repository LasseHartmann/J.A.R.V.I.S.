import Foundation

/// Stateful zero-latency streaming prefix stripper that intercepts `[DE]` / `[EN]` language tags
/// across arbitrary SSE chunk boundaries so tags lock TTS language on chunk 1 and are never spoken or shown.
final class StreamingLanguageTagFilter {
    private(set) var detectedLanguage: SpokenLanguage? = nil
    private var resolved = false
    private var stripNextLeadingWhitespace = false
    private var pendingPrefix = ""

    func reset() {
        detectedLanguage = nil
        resolved = false
        stripNextLeadingWhitespace = false
        pendingPrefix = ""
    }

    func push(_ delta: String) -> String {
        guard !delta.isEmpty else { return "" }
        if resolved {
            if stripNextLeadingWhitespace {
                let trimmed = String(delta.drop(while: { $0.isWhitespace || $0 == ":" }))
                if trimmed.isEmpty {
                    return ""
                }
                stripNextLeadingWhitespace = false
                return trimmed
            }
            return delta
        }

        pendingPrefix.append(delta)
        let trimmed = pendingPrefix.drop(while: { $0.isWhitespace })
        if trimmed.isEmpty {
            if pendingPrefix.count >= 8 {
                resolved = true
                let out = pendingPrefix
                pendingPrefix = ""
                return out
            }
            return ""
        }

        if trimmed.first != "[" {
            resolved = true
            let out = pendingPrefix
            pendingPrefix = ""
            return out
        }

        // Wait until at least 4 non-whitespace chars arrive (e.g. "[DE]")
        if trimmed.count < 4 {
            return ""
        }

        let idx1 = trimmed.index(after: trimmed.startIndex)
        let idx2 = trimmed.index(after: idx1)
        let idx3 = trimmed.index(after: idx2)
        let code = String(trimmed[idx1...idx2]).uppercased()
        if trimmed[idx3] == "]" && (code == "DE" || code == "EN") {
            detectedLanguage = (code == "DE") ? .german : .english
            resolved = true
            var rest = trimmed[trimmed.index(after: idx3)...]
            if let first = rest.first, first == ":" || first == "-" || first == "\u{2013}" {
                rest = rest.dropFirst()
            }
            var cleaned = String(rest.drop(while: { $0.isWhitespace }))
            if cleaned.hasPrefix("[") {
                cleaned = LanguageDetector.parseAndStripTag(cleaned).cleanedText
            }
            pendingPrefix = ""
            if cleaned.isEmpty {
                stripNextLeadingWhitespace = true
            }
            return cleaned
        }

        resolved = true
        let out = pendingPrefix
        pendingPrefix = ""
        return out
    }

    func flush() -> String {
        guard !pendingPrefix.isEmpty else {
            resolved = true
            stripNextLeadingWhitespace = false
            return ""
        }
        let parsed = LanguageDetector.parseAndStripTag(pendingPrefix)
        if let lang = parsed.language {
            detectedLanguage = lang
        }
        pendingPrefix = ""
        resolved = true
        stripNextLeadingWhitespace = false
        return parsed.cleanedText
    }
}

/// Balanced differential EN-vs-DE language detector with zero-latency `[DE]` / `[EN]` tag parsing,
/// crisp short German Stark confirmation coverage, and German morphological cues.
enum LanguageDetector {
    /// High-signal German confirmations, greetings, and device-control words (weight +2.5).
    private static let strongGermanWords: Set<String> = [
        "erledigt", "verstanden", "jawohl", "alles", "klar", "gemacht", "sofort",
        "pausiert", "gestartet", "geöffnet", "geoeffnet", "gesperrt", "entsperrt",
        "guten", "abend", "morgen", "mittag", "nacht", "hallo", "servus", "moin",
        "tschüss", "tschuess", "bitte", "danke", "gerne", "natürlich", "natuerlich",
        "abgebrochen", "aktiviert", "deaktiviert", "eingeschaltet", "ausgeschaltet",
        "helligkeit", "lautstärke", "lautstaerke", "lauter", "leiser", "stumm",
        "weiter", "vorheriges", "zurück", "zurueck", "akkustand", "zwischenablage",
        "taschenlampe", "erinnerung", "erinnerungen", "uhrzeit", "wetter", "kalender",
        "nachricht", "nachrichten", "anrufen", "öffne", "oeffne", "schließe", "schliesse",
        "starte", "beende", "stelle", "mache", "zeige", "zeig", "sage", "suche",
        "spiele", "spiel", "spielt", "schalte", "prüfe", "pruefe", "aktualisiert",
        "gespeichert", "gelöscht", "geloescht", "verfügbar", "verfuegbar", "verbunden",
        "getrennt", "willkommen", "entschuldigung", "selbstverständlich", "selbstverstaendlich",
        "ausgeführt", "ausgefuehrt", "bereit", "eingestellt", "erstellt", "gesendet",
        "verschickt", "geplant", "vorgelesen", "fertig", "genau", "richtig", "falsch",
        "sicher", "bestätigt", "bestaetigt", "abgeschlossen", "unterbrochen", "aufhören",
        "aufhoeren", "stopp"
    ]

    /// Core German lexicon (~160+ total German tokens combined with strongGermanWords, weight +1.4).
    private static let germanWords: Set<String> = [
        "ich", "du", "er", "sie", "es", "wir", "ihr", "mich", "mir", "dich", "dir",
        "sich", "uns", "euch", "ihnen", "mein", "meine", "meinem", "meinen", "meiner",
        "dein", "deine", "sein", "seine", "unser", "unsere", "der", "die", "das",
        "den", "dem", "des", "ein", "eine", "einem", "einen", "einer", "kein", "keine",
        "keinen", "nicht", "nichts", "nie", "niemals", "und", "oder", "aber", "doch",
        "denn", "weil", "dass", "wenn", "falls", "ob", "als", "wie", "was", "wer",
        "wo", "wann", "warum", "weshalb", "welche", "welcher", "welches", "mit", "auf",
        "für", "fuer", "von", "vom", "zu", "zum", "zur", "bei", "beim", "aus", "nach",
        "vor", "über", "ueber", "unter", "zwischen", "durch", "gegen", "ohne", "um",
        "am", "im", "ins", "ans", "ist", "sind", "waren", "bin", "bist", "seid",
        "wird", "werden", "wurde", "wurden", "hat", "haben", "habe", "hast", "hatte",
        "kann", "kannst", "können", "koennen", "konnte", "muss", "musst", "müssen",
        "muessen", "soll", "sollst", "sollen", "will", "willst", "wollen", "möchte",
        "moechte", "darf", "würde", "wuerde", "heute", "gestern", "jetzt", "gleich",
        "später", "spaeter", "bald", "immer", "oft", "manchmal", "schon", "noch",
        "bereits", "wieder", "sehr", "viel", "viele", "wenig", "mehr", "gut", "schlecht",
        "neu", "neue", "aktuell", "aktuelle", "hier", "dort", "ja", "nein", "alle",
        "musik", "bildschirm", "handy", "telefon", "rechner", "gerät", "geraet",
        "systeme", "prozent", "grad", "uhr", "datum", "tag", "woche", "monat", "jahr",
        "minute", "minuten", "stunde", "stunden", "sekunde", "sekunden", "wecker",
        "termin", "termine", "licht", "lichter", "heizung", "laut", "leise", "dunkel",
        "hell", "kurz", "klein", "groß", "gross", "fehler", "antwort", "frage", "hilfe",
        "ergebnis", "ergebnisse", "verbindung", "meldung", "bestätigung", "bestaetigung",
        "anfrage", "aufgabe", "befehl", "steuerung", "einstellung", "einstellungen",
        "zusammenfassung", "übersicht", "uebersicht", "spät", "spaet", "akku", "batterie",
        "temperatur", "speicher", "frei", "leer", "läuft", "laeuft", "lädt", "laedt"
    ]

    /// Core English lexicon (~150 tokens, intentionally excluding bilingual titles like "sir", weight +1.4).
    private static let englishWords: Set<String> = [
        "the", "this", "that", "these", "those", "there", "here", "with", "from",
        "your", "you", "they", "them", "their", "we", "our", "she", "he", "his", "her",
        "its", "it", "is", "my", "me", "are", "have", "has", "had", "was", "were", "been", "being", "will",
        "would", "could", "should", "can", "cannot", "cant", "dont", "doesnt", "didnt",
        "wont", "isnt", "arent", "whats", "heres", "theres", "lets", "please", "thank",
        "thanks", "sorry", "certainly", "understood", "done", "completed", "paused",
        "resumed", "playing", "opened", "opening", "closed", "closing", "locked",
        "unlocked", "muted", "unmuted", "enabled", "disabled", "activated", "deactivated",
        "scheduled", "cancelled", "canceled", "deleted", "saved", "updated", "connected",
        "disconnected", "available", "unavailable", "ready", "standing", "evening",
        "morning", "afternoon", "night", "hello", "welcome", "goodbye", "good", "great",
        "sure", "yes", "nope", "right", "away", "now", "today", "tomorrow", "yesterday",
        "time", "date", "weather", "battery", "charging", "percent", "degrees", "volume",
        "brightness", "screen", "clipboard", "reminder", "reminders", "calendar", "event",
        "events", "message", "messages", "contact", "contacts", "music", "play", "pause",
        "next", "previous", "stop", "start", "open", "close", "turn", "set", "check",
        "show", "tell", "read", "write", "copy", "send", "search", "find", "look",
        "what", "where", "when", "why", "how", "who", "which", "and", "or", "but",
        "not", "for", "about", "into", "over", "under", "between", "after", "before",
        "during", "without", "because", "while", "until", "always", "never", "already",
        "still", "just", "very", "more", "most", "some", "any", "all", "both", "each",
        "every", "other", "another", "much", "many", "few", "first", "last", "new",
        "current", "currently", "systems", "operational", "online", "offline", "device",
        "devices", "phone", "tablet", "laptop", "desktop", "computer", "flashlight",
        "lights", "room", "home", "minutes", "hours", "seconds", "empty", "contains",
        "thermal", "storage", "free", "level", "running", "working", "proceed", "shall"
    ]

    private static let germanSuffixes: [String] = [
        "ung", "keit", "heit", "chen", "lein", "schaft", "ieren", "iert", "lich", "isch"
    ]

    /// Standalone EN & DE wrap-up, gratitude, and farewell phrases (apostrophes stripped).
    private static let conversationEndingPhrases: Set<String> = [
        // English
        "thats it", "that is it", "thats all", "that is all",
        "thank you", "thanks", "thank you very much", "thanks a lot", "many thanks",
        "im good", "all good", "all set", "im done", "were done",
        "nothing else", "no thanks", "no thank you", "never mind", "nevermind",
        "you can stop", "dismiss", "standby", "go to standby",
        "goodbye", "bye", "bye bye", "see you", "good night", "goodnight", "cheers",
        // German
        "danke", "danke sehr", "vielen dank", "dankeschön", "dankeschoen",
        "das wars", "das ist alles", "das reicht", "reicht", "reicht schon",
        "fertig", "ich bin fertig", "alles klar", "alles gut", "passt", "passt schon",
        "nichts weiter", "sonst nichts", "nein danke", "schon gut", "egal", "vergiss es",
        "tschüss", "tschuess", "tschau", "ciao", "auf wiedersehen", "bis dann",
        "bis später", "bis spaeter", "gute nacht"
    ]

    /// Optional polite address / acknowledgement wrappers around a closing phrase.
    private static let closingWrappers: Set<String> = [
        "hey jarvis", "jarvis", "alright", "okay", "ok"
    ]

    /// Word-leading follow-up request markers (matched with trailing space).
    private static let followUpSpacedMarkers: [String] = [
        "and ", "also ", "now ", "open ", "play ", "search ", "set ", "send ", "turn ",
        "und ", "noch ", "mach "
    ]

    /// Substring follow-up action stems in German.
    private static let followUpStemMarkers: [String] = [
        "öffne", "oeffne", "spiele", "suche", "stelle", "sende", "schalte"
    ]

    /// Pure bilingual EN/DE classifier detecting standalone wrap-up, gratitude, and farewell
    /// utterances so J.A.R.V.I.S. can close the follow-up microphone cleanly without false positives.
    static func isConversationEndingPhrase(_ raw: String) -> Bool {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !trimmed.contains("?") else { return false }

        let lowered = trimmed
            .lowercased()
            .replacingOccurrences(of: "\u{2019}", with: "'")
            .replacingOccurrences(of: "\u{2018}", with: "'")
            .replacingOccurrences(of: "j.a.r.v.i.s.", with: "jarvis")
            .replacingOccurrences(of: "j.a.r.v.i.s", with: "jarvis")

        // Normalize contractions & strip apostrophes, then replace other punctuation with spaces.
        let noApostrophes = lowered.replacingOccurrences(of: "'", with: "")
        let tokens: [String] = noApostrophes
            .components(separatedBy: CharacterSet.alphanumerics.inverted)
            .filter { (tok: String) -> Bool in !tok.isEmpty }

        guard !tokens.isEmpty, tokens.count <= 7 else { return false }
        let normalized = tokens.joined(separator: " ")

        // Reject follow-up action stems immediately.
        for stem in followUpStemMarkers {
            if normalized.contains(stem) {
                return false
            }
        }

        // Reject follow-up word markers (allowing the closing phrase "all set").
        let guardBasis = normalized.replacingOccurrences(of: "all set", with: "all_set")
        for marker in followUpSpacedMarkers {
            if guardBasis.hasPrefix(marker) || guardBasis.contains(" " + marker) {
                return false
            }
        }

        // Partition tokens into 1+ closing phrases with optional wrappers (requiring at least 1 real closing phrase).
        let n = tokens.count
        var dpNoClosing = [Bool](repeating: false, count: n + 1)
        var dpWithClosing = [Bool](repeating: false, count: n + 1)
        dpNoClosing[0] = true

        for i in 0..<n {
            guard dpNoClosing[i] || dpWithClosing[i] else { continue }
            let upper = min(n, i + 4)
            for j in (i + 1)...upper {
                let phrase = tokens[i..<j].joined(separator: " ")
                if conversationEndingPhrases.contains(phrase) {
                    dpWithClosing[j] = true
                } else if closingWrappers.contains(phrase) {
                    if dpWithClosing[i] { dpWithClosing[j] = true }
                    if dpNoClosing[i] { dpNoClosing[j] = true }
                }
            }
        }
        return dpWithClosing[n]
    }

    /// Parses and strips a leading `[DE]` or `[EN]` response tag (case-insensitive).
    static func parseAndStripTag(_ raw: String) -> (language: SpokenLanguage?, cleanedText: String) {
        var working = raw
        var detected: SpokenLanguage? = nil

        while true {
            let trimmedStart = working.drop(while: { $0.isWhitespace })
            guard trimmedStart.count >= 4, trimmedStart.first == "[" else { break }
            let idx1 = trimmedStart.index(after: trimmedStart.startIndex)
            let idx2 = trimmedStart.index(after: idx1)
            let idx3 = trimmedStart.index(after: idx2)
            guard trimmedStart[idx3] == "]" else { break }
            let code = String(trimmedStart[idx1...idx2]).uppercased()
            if code == "DE" {
                if detected == nil { detected = .german }
            } else if code == "EN" {
                if detected == nil { detected = .english }
            } else {
                break
            }
            var rest = trimmedStart[trimmedStart.index(after: idx3)...]
            if let first = rest.first, first == ":" || first == "-" || first == "\u{2013}" {
                rest = rest.dropFirst()
            }
            working = String(rest.drop(while: { $0.isWhitespace }))
        }

        if detected != nil {
            return (detected, working)
        }
        return (nil, raw)
    }

    static func detect(
        text: String,
        mode: LanguageMode = .bilingualEnDe,
        fallback: SpokenLanguage = .english
    ) -> SpokenLanguage {
        switch mode {
        case .germanOnly:
            return .german
        case .englishOnly:
            return .english
        case .bilingualEnDe:
            let parsed = parseAndStripTag(text)
            if let tagged = parsed.language {
                return tagged
            }
            let body = parsed.cleanedText.trimmingCharacters(in: .whitespacesAndNewlines)
            if body.isEmpty { return fallback }

            let normalized = body
                .lowercased()
                .replacingOccurrences(of: "\u{2019}", with: "")
                .replacingOccurrences(of: "'", with: "")

            let tokens = normalized
                .components(separatedBy: CharacterSet.alphanumerics.inverted)
                .filter { !$0.isEmpty }
            if tokens.isEmpty { return fallback }

            var deScore: Double = 0
            var enScore: Double = 0

            for tok in tokens {
                if tok.contains(where: { "äöüß".contains($0) }) {
                    deScore += 3.5
                }
                if strongGermanWords.contains(tok) {
                    deScore += 2.5
                    continue
                }
                let inDe = germanWords.contains(tok)
                let inEn = englishWords.contains(tok)
                if inDe && !inEn {
                    deScore += 1.4
                } else if inEn && !inDe {
                    enScore += 1.4
                } else if !inEn && tok.count >= 6 {
                    if germanSuffixes.contains(where: { tok.hasSuffix($0) }) {
                        deScore += 1.2
                    }
                }
            }

            if deScore > enScore && deScore >= 1.2 {
                return .german
            }
            if enScore > deScore && enScore >= 1.2 {
                return .english
            }
            return fallback
        }
    }
}
