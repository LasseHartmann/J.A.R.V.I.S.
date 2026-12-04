package com.jarvis.assistant.agent

import java.util.Locale

enum class JarvisLanguageMode(
    val displayName: String,
    val subtitle: String
) {
    BILINGUAL_EN_DE(
        displayName = "English + Deutsch",
        subtitle = "Auto-detect & reply in English or German"
    ),
    ENGLISH_ONLY(
        displayName = "English",
        subtitle = "Listen and respond in English"
    ),
    GERMAN_ONLY(
        displayName = "Deutsch",
        subtitle = "Immer auf Deutsch zuhören und antworten"
    )
}

enum class SpokenLanguage(
    val ttsBcp47: String,
    val sttBcp47: String,
    val locale: Locale
) {
    ENGLISH("en-GB", "en-US", Locale.UK),
    GERMAN("de-DE", "de-DE", Locale.GERMANY);

    companion object {
        fun fromBcp47(tag: String?): SpokenLanguage? {
            val norm = tag?.trim()?.lowercase().orEmpty()
            return when {
                norm.startsWith("de") -> GERMAN
                norm.startsWith("en") -> ENGLISH
                else -> null
            }
        }
    }
}

data class ParsedLanguageTag(
    val language: SpokenLanguage?,
    val text: String
)

/**
 * Stateful streaming prefix filter that captures a leading `[DE]` or `[EN]` response tag
 * across arbitrarily fragmented token chunks, locks the reply language on token 0, and
 * strips the tag before any text reaches captions or TTS.
 */
class StreamingLanguageTagFilter {
    private val pending = StringBuilder()
    private val clean = StringBuilder()
    private var resolved = false
    private var trimNextLeadingSpace = false

    @Volatile
    var detectedTag: SpokenLanguage? = null
        private set

    fun push(delta: String): String {
        if (delta.isEmpty()) return ""
        if (resolved) {
            val out = if (trimNextLeadingSpace) {
                val stripped = delta.trimStart()
                if (stripped.isNotEmpty()) {
                    trimNextLeadingSpace = false
                }
                stripped
            } else {
                delta
            }
            if (out.isNotEmpty()) clean.append(out)
            return out
        }

        pending.append(delta)
        val buf = pending.toString()
        val trimmedStart = buf.trimStart()
        if (trimmedStart.isEmpty()) return ""

        if (trimmedStart.length >= 4) {
            val head4 = trimmedStart.substring(0, 4).uppercase(Locale.ROOT)
            if (head4 == "[DE]" || head4 == "[EN]") {
                detectedTag = if (head4 == "[DE]") SpokenLanguage.GERMAN else SpokenLanguage.ENGLISH
                resolved = true
                val afterTag = trimmedStart.substring(4)
                pending.setLength(0)
                if (afterTag.isEmpty()) {
                    trimNextLeadingSpace = true
                    return ""
                }
                val strippedAfter = afterTag.trimStart()
                if (strippedAfter.isEmpty()) {
                    trimNextLeadingSpace = true
                    return ""
                }
                trimNextLeadingSpace = false
                clean.append(strippedAfter)
                return strippedAfter
            }
        }

        val upperPrefix = trimmedStart.uppercase(Locale.ROOT)
        val couldStillBeTag = "[DE]".startsWith(upperPrefix) || "[EN]".startsWith(upperPrefix)
        if (couldStillBeTag) {
            return ""
        }

        resolved = true
        pending.setLength(0)
        clean.append(buf)
        return buf
    }

    fun flush(): String {
        if (resolved || pending.isEmpty()) return ""
        resolved = true
        val parsed = JarvisLanguageDetector.parseLanguageTag(pending.toString())
        if (parsed.language != null) {
            detectedTag = parsed.language
        }
        pending.setLength(0)
        if (parsed.text.isNotEmpty()) {
            clean.append(parsed.text)
        }
        return parsed.text
    }

    fun cleanText(): String = clean.toString()
}

/**
 * Fast, deterministic English vs German language detector combining zero-latency `[DE]`/`[EN]`
 * tags, balanced differential EN/DE lexicons, German diacritic & suffix morphology, and
 * non-biased STT hint tie-breaking.
 */
object JarvisLanguageDetector {

    private val leadingTagRegex = Regex("^\\s*\\[(DE|EN)]\\s*", RegexOption.IGNORE_CASE)

    // ~170 distinctly German tokens (deliberately excluding shared words like sir, jarvis, spotify, whatsapp, timer, ok, okay, an, in)
    private val germanWords = setOf(
        // Pronouns & determiners
        "ich", "du", "er", "sie", "es", "wir", "ihr", "mir", "mich", "dir", "dich", "uns", "euch", "ihnen",
        "mein", "meine", "meinen", "meinem", "meiner", "dein", "deine", "deinen", "sein", "seine", "unser", "unsere",
        "der", "die", "das", "den", "dem", "des", "ein", "eine", "einen", "einem", "einer", "dieses", "diese", "dieser",
        // Conjunctions, negation, adverbs, particles
        "und", "oder", "aber", "nicht", "kein", "keine", "keinen", "noch", "schon", "auch", "sehr", "bitte", "danke",
        "jetzt", "gleich", "sofort", "bald", "später", "spaeter", "immer", "nie", "oft", "etwas", "alles", "nichts",
        "viel", "viele", "mehr", "weniger", "hoch", "runter", "hier", "dort", "gerne", "gern", "natürlich", "natuerlich",
        "vielleicht", "einfach", "genau", "richtig", "falsch", "gut", "besser", "schlecht", "schnell", "langsam",
        // Auxiliaries & modal verbs
        "ist", "sind", "war", "waren", "bin", "bist", "seid", "habe", "hast", "hat", "haben", "habt",
        "kann", "kannst", "können", "koennen", "will", "willst", "wollen", "möchte", "moechte", "soll", "sollen",
        "muss", "müssen", "muessen", "wird", "werden", "würde", "wuerde", "darf",
        // Question words & prepositions
        "wie", "was", "wann", "wo", "wer", "warum", "wieso", "weshalb", "welche", "welcher", "welches", "wieviel",
        "auf", "aus", "mit", "für", "fuer", "von", "vom", "zu", "zum", "zur", "nach", "über", "ueber", "unter",
        "bei", "beim", "im", "am", "ins", "ans", "durch", "gegen", "ohne", "zwischen",
        // Crisp Stark confirmations & short replies
        "erledigt", "verstanden", "jawohl", "klar", "gemacht", "fertig", "ausgeführt", "ausgefuehrt",
        "pausiert", "gestartet", "geöffnet", "geoeffnet", "geschlossen", "gesperrt", "entsperrt",
        "aktiviert", "deaktiviert", "eingeschaltet", "ausgeschaltet", "abgebrochen", "gestoppt", "beendet",
        "eingestellt", "erhöht", "erhoeht", "verringert", "stummgeschaltet", "gesendet", "gespeichert",
        "hallo", "guten", "morgen", "abend", "nacht", "tag", "servus", "moin", "tschüss", "tschuess", "ja", "nein",
        // Actions & device verbs
        "öffne", "oeffne", "öffnen", "oeffnen", "starte", "starten", "mach", "mache", "machen", "stell", "stelle", "stellen",
        "schalte", "schalt", "schalten", "sende", "senden", "schick", "schicke", "schicken", "schreib", "schreibe", "schreiben",
        "ruf", "rufe", "anrufen", "zeig", "zeige", "zeigen", "lies", "lesen", "vorlesen", "such", "suche", "suchen",
        "spiel", "spiele", "spielen", "abspielen", "fortsetzen", "weiterspielen",
        "pausiere", "pausieren", "stopp", "stoppe", "stoppen", "weiter", "überspringen", "ueberspringen",
        "nächster", "naechster", "nächstes", "naechstes", "vorheriger", "vorheriges", "letzter", "letztes",
        "zurück", "zurueck", "geh", "gehe", "sperren", "sperre", "sperr", "schließen", "schliessen",
        "bestätigen", "bestaetigen", "bestätige", "abbrechen", "vergiss", "merke", "erinnere",
        "erkläre", "erklaere", "erklären", "vergleiche", "plane", "analysiere", "optimiere", "übersetze", "uebersetze",
        // Nouns: device, time, media, assistant
        "musik", "lied", "titel", "stück", "stueck", "wiedergabe", "startbildschirm", "bildschirm", "handy", "telefon", "gerät", "geraet",
        "taschenlampe", "licht", "lautstärke", "lautstaerke", "lauter", "leiser", "stumm", "lautlos", "vibrieren", "ton", "klingelton",
        "helligkeit", "automatische", "stören", "stoeren", "wecker", "weck", "wecke", "akku", "akkustand", "batterie", "batteriestand",
        "benachrichtigungen", "benachrichtigung", "nachricht", "nachrichten", "erinnerung", "erinnerungen", "termin", "termine", "kalender",
        "minuten", "minute", "sekunden", "sekunde", "stunden", "stunde", "uhr", "uhrzeit", "datum", "zeit", "spät", "spaet",
        "prozent", "modus", "protokoll", "nachtprotokoll", "fokusmodus", "tarnmodus", "bildschirmfoto", "wetter",
        "aktuell", "heute", "gestern", "woche", "monat", "jahr", "los", "hilfe", "frage", "antwort", "einstellungen", "zwischenablage"
    )

    // ~145 distinctly English tokens (balanced against German; shared words excluded)
    private val englishWords = setOf(
        // Pronouns & determiners
        "i", "you", "we", "they", "he", "she", "it", "me", "my", "your", "our", "their", "him", "her", "us", "them",
        "the", "a", "this", "that", "these", "those", "some", "any", "every", "all",
        // Conjunctions, negation, adverbs, particles
        "and", "or", "but", "not", "no", "yes", "please", "thanks", "thank", "with", "for", "from", "to", "on", "off",
        "at", "by", "of", "about", "into", "over", "under", "up", "down", "now", "here", "there", "very", "just",
        "also", "still", "already", "always", "never", "more", "less", "again", "right", "sure", "certainly", "indeed",
        // Auxiliaries & modals
        "is", "are", "was", "were", "am", "be", "been", "being", "have", "has", "had", "do", "does", "did",
        "can", "could", "would", "will", "should", "may", "might", "must",
        // Question words
        "what", "whats", "how", "hows", "when", "where", "who", "why", "which",
        // Actions & device verbs
        "open", "launch", "close", "turn", "switch", "set", "make", "put", "send", "write", "call", "dial",
        "show", "read", "check", "find", "search", "tell", "say", "play", "resume", "skip", "next", "previous", "stop",
        "go", "back", "home", "lock", "unlock", "scroll", "tap", "click", "type", "take", "explain", "compare", "debug", "analyze", "plan",
        // Crisp English confirmations & greetings
        "hello", "good", "morning", "afternoon", "evening", "night", "confirm", "confirmed", "cancel", "cancelled",
        "abort", "aborted", "dismiss", "mind", "stand", "anything", "else", "ready", "done", "understood", "certainly",
        "launched", "opened", "closed", "locked", "enabled", "disabled", "engaged", "extinguished", "calibrated",
        "paused", "resumed", "increased", "lowered", "silenced", "restored", "completed", "scheduled", "dispatched",
        // Nouns: device, time, media, assistant
        "screen", "phone", "device", "music", "song", "track", "screenshot", "flashlight", "torch", "light", "lights",
        "volume", "louder", "quieter", "softer", "mute", "unmute", "silent", "vibrate", "ringer", "sound",
        "brightness", "adaptive", "disturb", "wake", "battery", "diagnostics", "notifications", "notification", "message", "messages",
        "reminder", "reminders", "calendar", "clipboard", "settings", "minutes", "minute", "seconds", "second",
        "hours", "hour", "percent", "weather", "time", "date", "today", "tomorrow", "yesterday", "week", "month", "year"
    )

    private val englishUngExceptions = setOf(
        "young", "strong", "belong", "among", "sprung", "strung", "wrung", "stung", "swung", "clung", "flung", "slung"
    )

    private val englishChenExceptions = setOf("kitchen", "lichen", "ashen")

    private val tokenRegex = Regex("[a-zA-ZäöüÄÖÜß]+")

    fun parseLanguageTag(text: String): ParsedLanguageTag {
        val match = leadingTagRegex.find(text) ?: return ParsedLanguageTag(null, text)
        val lang = if (match.groupValues[1].equals("DE", ignoreCase = true)) {
            SpokenLanguage.GERMAN
        } else {
            SpokenLanguage.ENGLISH
        }
        return ParsedLanguageTag(lang, text.substring(match.range.last + 1))
    }

    fun stripLanguageTag(text: String): String = parseLanguageTag(text).text

    fun detect(
        text: String,
        sttHintTag: String? = null,
        mode: JarvisLanguageMode = JarvisLanguageMode.BILINGUAL_EN_DE,
        fallback: SpokenLanguage = SpokenLanguage.ENGLISH
    ): SpokenLanguage {
        when (mode) {
            JarvisLanguageMode.ENGLISH_ONLY -> return SpokenLanguage.ENGLISH
            JarvisLanguageMode.GERMAN_ONLY -> return SpokenLanguage.GERMAN
            JarvisLanguageMode.BILINGUAL_EN_DE -> Unit
        }

        val trimmed = text.trim()
        val hintLang = SpokenLanguage.fromBcp47(sttHintTag)
        if (trimmed.isEmpty()) return hintLang ?: fallback

        // 1. Zero-latency explicit [DE] / [EN] tag always wins immediately
        val tagged = parseLanguageTag(trimmed)
        if (tagged.language != null) return tagged.language

        val cleanText = tagged.text
        var deScore = 0
        var enScore = 0

        // 2. German diacritics are an immediate high-confidence signal
        if (cleanText.any { it in "äöüÄÖÜß" }) {
            deScore += 4
        }

        // 3. Balanced lexical + German suffix morphology scoring
        val tokens = tokenRegex.findAll(cleanText.lowercase(Locale.ROOT)).map { it.value }.toList()
        for (tok in tokens) {
            val isDe = tok in germanWords
            val isEn = tok in englishWords
            if (isDe) deScore += 2
            if (isEn) enScore += 2

            if (!isDe && !isEn && tok.length >= 5) {
                when {
                    tok.length >= 6 && (tok.endsWith("keit") || tok.endsWith("heit") || tok.endsWith("schaft")) -> deScore += 2
                    tok.length >= 6 && tok.endsWith("ung") && tok !in englishUngExceptions -> deScore += 2
                    tok.endsWith("chen") && tok !in englishChenExceptions -> deScore += 2
                }
            }
        }

        // 4. Lexical evidence ALWAYS beats a stale STT hint (e.g., short German replies when STT stayed en-US).
        // STT hint only breaks genuine lexical ties (e.g., neutral app names like "Spotify").
        return when {
            deScore > enScore -> SpokenLanguage.GERMAN
            enScore > deScore -> SpokenLanguage.ENGLISH
            else -> hintLang ?: fallback
        }
    }

    fun detectReplyLanguage(
        replyText: String,
        fallback: SpokenLanguage
    ): SpokenLanguage = detect(
        text = replyText,
        sttHintTag = null,
        mode = JarvisLanguageMode.BILINGUAL_EN_DE,
        fallback = fallback
    )
}
