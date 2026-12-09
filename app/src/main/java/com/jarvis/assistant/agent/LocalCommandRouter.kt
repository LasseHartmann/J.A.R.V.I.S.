package com.jarvis.assistant.agent

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class LocalCommandPlan(
    val toolCalls: List<ToolCall>,
    val composeReply: (List<ToolResult>, String) -> String
)

object LocalCommandRouter {

    fun match(
        rawInput: String,
        languageOverride: SpokenLanguage? = null,
        uiState: ActiveUiDomains = ActiveUiDomains()
    ): LocalCommandPlan? {
        val text = rawInput.trim()
        if (text.isBlank()) return null
        val lower = text.lowercase(Locale.ROOT)
            .removePrefix("hey jarvis")
            .removePrefix("ok jarvis")
            .removePrefix("okay jarvis")
            .removePrefix("hallo jarvis")
            .removePrefix("jarvis")
            .trim(',', '.', '!', '?', ' ')
        if (lower.isBlank()) return null

        val lang = languageOverride ?: JarvisLanguageDetector.detect(rawInput)
        val de = lang == SpokenLanguage.GERMAN

        // Built-in offline protocols work in both English & German
        matchBuiltInProtocolOffline(lower, de)?.let { return it }

        // Context-gated <5 ms deterministic drawing edit reflexes + additive-safe Vision refine (v6.9.0):
        // Strictly active ONLY when a screen drawing, recently archived (<5m) drawing, or image canvas exists.
        matchActiveDrawingEditReflex(text, lower, de, uiState)?.let { return it }

        // Instant 0-LLM-hop Screen-Draw Reflex (v6.8.2): routes unmistakable on-screen drawing/accessory
        // requests ("Give the car a top hat", "Sketch a mustache and monocle on him", "Circle the button")
        // directly to draw_on_screen at t=0ms — skipping Step-1 & Step-3 LLM round-trips (~2-3s saved)
        // and preventing any accidental fallback to deep_think_specialist.
        matchDirectDrawCommand(text, lower, de)?.let { return it }

        // Do not intercept multi-clause, remote-device, or ecosystem requests — escalate to Gemini 4
        if (lower.contains(" and ") ||
            lower.contains(" then ") ||
            lower.contains(" und ") ||
            lower.contains(" dann ") ||
            isRemoteOrEcosystemCommand(lower) ||
            (lower.contains("?") && !isSimpleStatusQuestion(lower))
        ) {
            return null
        }

        // 0. Instant Local Time & Date (EN + DE, <5 ms, zero cloud calls)
        if (lower in setOf(
                "what time is it", "what's the time", "whats the time", "tell me the time",
                "current time", "time please", "what is the time",
                "wie spät ist es", "wie spaet ist es", "wie viel uhr ist es", "wieviel uhr ist es",
                "wie spät haben wir es", "wie spaet haben wir es", "uhrzeit", "welche uhrzeit ist es",
                "sag mir die uhrzeit", "wie spät", "wie spaet"
            )
        ) {
            return LocalCommandPlan(
                toolCalls = emptyList(),
                composeReply = { _, title ->
                    val now = Date()
                    if (de) {
                        val timeStr = SimpleDateFormat("HH:mm", Locale.GERMANY).format(now)
                        "Es ist $timeStr Uhr, $title."
                    } else {
                        val timeStr = SimpleDateFormat("h:mm a", Locale.US).format(now)
                        "It is $timeStr, $title."
                    }
                }
            )
        }
        if (lower in setOf(
                "what date is it", "what's the date", "whats the date", "what day is it",
                "what day is today", "today's date", "todays date",
                "welches datum ist heute", "welches datum haben wir", "was für ein datum ist heute",
                "welcher tag ist heute", "heutiges datum"
            )
        ) {
            return LocalCommandPlan(
                toolCalls = emptyList(),
                composeReply = { _, title ->
                    val now = Date()
                    if (de) {
                        val dateStr = SimpleDateFormat("EEEE, 'der' d. MMMM yyyy", Locale.GERMANY).format(now)
                        "Heute ist $dateStr, $title."
                    } else {
                        val dateStr = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.US).format(now)
                        "Today is $dateStr, $title."
                    }
                }
            )
        }

        // 1. Flashlight / Torch (EN + DE)
        if (Regex("^(?:turn |switch |mach |mache |schalte |schalt )?(?:on )?(?:the |die |das )?(?:flashlight|torch|taschenlampe|licht)(?: on| an| ein| einschalten| anmachen)?$").matches(lower) &&
            (lower.contains("on") || lower.contains("an") || lower.contains("ein") || lower in setOf("flashlight", "torch", "taschenlampe")) &&
            !lower.contains("off") && !lower.contains("aus")
        ) {
            return single("set_flashlight", JSONObject().put("enabled", true)) { res, title ->
                if (res.success) {
                    if (de) "Taschenlampe eingeschaltet, $title." else "Flashlight engaged, $title."
                } else res.output
            }
        }
        if (Regex("^(?:turn |switch |mach |mache |schalte |schalt )?(?:off )?(?:the |die |das )?(?:flashlight|torch|taschenlampe|licht)(?: off| aus| ausschalten| ausmachen)?$").matches(lower) &&
            (lower.contains("off") || lower.contains("aus"))
        ) {
            return single("set_flashlight", JSONObject().put("enabled", false)) { res, title ->
                if (res.success) {
                    if (de) "Taschenlampe ausgeschaltet, $title." else "Flashlight extinguished, $title."
                } else res.output
            }
        }

        // 2. Volume controls (EN + DE)
        val volSetMatch = Regex("^(?:set |stell(?:e)? (?:die )?)?(media |medien|ring |klingel|ringer |alarm |wecker|notification |call )?(?:volume|lautstärke|lautstaerke)(?: to| auf)? (\\d{1,3})(?: ?%| prozent)?$").find(lower)
        if (volSetMatch != null) {
            val rawStream = volSetMatch.groupValues[1].trim()
            val stream = when {
                rawStream.startsWith("klingel") -> "ring"
                rawStream.startsWith("wecker") -> "alarm"
                rawStream.startsWith("medien") || rawStream.isBlank() -> "media"
                else -> rawStream
            }
            val pct = volSetMatch.groupValues[2].toInt().coerceIn(0, 100)
            return single("set_volume", JSONObject().put("stream", stream).put("percent", pct)) { res, title ->
                if (res.success) {
                    if (de) "Lautstärke auf $pct Prozent eingestellt, $title."
                    else "Audio calibrated — $stream volume is now at $pct%, $title."
                } else res.output
            }
        }
        if (lower in setOf(
                "volume up", "louder", "turn up volume", "turn up the volume", "turn the volume up", "volume up please",
                "lauter", "mach lauter", "mach mal lauter", "lautstärke hoch", "lautstaerke hoch", "mach es lauter", "etwas lauter", "bisschen lauter"
            )
        ) {
            return single("set_volume", JSONObject().put("stream", "media").put("delta", 20)) { res, title ->
                if (res.success) {
                    if (de) "Lautstärke erhöht, $title." else "Increased media volume, $title."
                } else res.output
            }
        }
        if (lower in setOf(
                "volume down", "quieter", "softer", "turn down volume", "turn down the volume", "turn the volume down", "volume down please",
                "leiser", "mach leiser", "mach mal leiser", "lautstärke runter", "lautstaerke runter", "mach es leiser", "etwas leiser", "bisschen leiser"
            )
        ) {
            return single("set_volume", JSONObject().put("stream", "media").put("delta", -20)) { res, title ->
                if (res.success) {
                    if (de) "Lautstärke verringert, $title." else "Lowered media volume, $title."
                } else res.output
            }
        }
        if (lower in setOf(
                "mute", "mute phone", "silent mode", "silence phone", "go silent",
                "stumm", "lautlos", "handy stumm", "stumm schalten", "stummschalten", "ton aus", "klingelton aus"
            )
        ) {
            return single("set_ringer_mode", JSONObject().put("mode", "silent")) { res, title ->
                if (res.success) {
                    if (de) "Klingelton stummgeschaltet, $title." else "Ringer silenced, $title."
                } else res.output
            }
        }
        if (lower in setOf("vibrate", "vibrate mode", "set vibrate", "vibrieren", "vibrationsmodus")) {
            return single("set_ringer_mode", JSONObject().put("mode", "vibrate")) { res, title ->
                if (res.success) {
                    if (de) "Auf Vibration umgestellt, $title." else "Ringer switched to vibrate, $title."
                } else res.output
            }
        }
        if (lower in setOf("unmute", "normal ringer", "sound on", "ringer normal", "ton an", "klingelton an", "nicht mehr stumm")) {
            return single("set_ringer_mode", JSONObject().put("mode", "normal")) { res, title ->
                if (res.success) {
                    if (de) "Klingelton wieder aktiviert, $title." else "Ringer restored to normal profile, $title."
                } else res.output
            }
        }

        // 3. Brightness controls (EN + DE)
        val brightMatch = Regex("^(?:set |stell(?:e)? (?:die )?)?(?:screen |bildschirm)?(?:brightness|helligkeit)(?: to| auf)? (\\d{1,3})(?: ?%| prozent)?$").find(lower)
        if (brightMatch != null) {
            val pct = brightMatch.groupValues[1].toInt().coerceIn(5, 100)
            return single("set_brightness", JSONObject().put("percent", pct)) { res, title ->
                if (res.success) {
                    if (de) "Helligkeit auf $pct Prozent eingestellt, $title."
                    else "Display brightness calibrated to $pct%, $title."
                } else res.output
            }
        }
        if (lower in setOf("auto brightness", "adaptive brightness", "automatic brightness", "automatische helligkeit", "auto helligkeit")) {
            return single("set_brightness", JSONObject().put("auto", true)) { res, title ->
                if (res.success) {
                    if (de) "Automatische Helligkeit aktiviert, $title." else "Adaptive brightness engaged, $title."
                } else res.output
            }
        }

        // 4. Do Not Disturb (EN + DE)
        if (lower in setOf(
                "enable do not disturb", "turn on do not disturb", "do not disturb on", "dnd on",
                "nicht stören an", "nicht stören einschalten", "nicht stören aktivieren", "bitte nicht stören an"
            )
        ) {
            return single("set_dnd", JSONObject().put("enabled", true)) { res, title ->
                if (res.success) {
                    if (de) "Nicht stören ist aktiv, $title." else "Do Not Disturb is active, $title."
                } else res.output
            }
        }
        if (lower in setOf(
                "disable do not disturb", "turn off do not disturb", "do not disturb off", "dnd off",
                "nicht stören aus", "nicht stören ausschalten", "nicht stören deaktivieren", "bitte nicht stören aus"
            )
        ) {
            return single("set_dnd", JSONObject().put("enabled", false)) { res, title ->
                if (res.success) {
                    if (de) "Nicht stören deaktiviert, $title." else "Do Not Disturb deactivated, $title."
                } else res.output
            }
        }

        // 5. Media Playback (EN + DE)
        val mediaAction = when (lower) {
            "play", "play music", "resume", "resume music",
            "musik abspielen", "abspielen", "weiter spielen", "weiterspielen", "spiel weiter",
            "musik weiter", "musik fortsetzen", "wiedergabe starten", "wiedergabe fortsetzen" -> "play"

            "pause", "pause music", "stop music",
            "musik pausieren", "pausieren", "pausiere musik", "pausiere die musik", "pause die musik",
            "musik stoppen", "stoppe die musik", "musik aus", "wiedergabe pausieren" -> "pause"

            "next", "next song", "next track", "skip", "skip song", "skip track",
            "nächster song", "naechster song", "nächstes lied", "naechstes lied",
            "nächster titel", "naechster titel", "nächstes", "naechstes", "nächster", "naechster",
            "überspringen", "ueberspringen", "weiter" -> "next"

            "previous", "previous song", "previous track", "last song",
            "vorheriger song", "vorheriges lied", "vorheriger titel", "vorheriges stück", "vorheriges stueck",
            "vorheriges", "vorheriger", "letztes lied", "letzter song", "letzter titel" -> "previous"

            else -> null
        }
        if (mediaAction != null) {
            return single("media_control", JSONObject().put("action", mediaAction)) { res, title ->
                if (res.success) {
                    if (de) {
                        when (mediaAction) {
                            "play" -> "Wiedergabe gestartet, $title."
                            "pause" -> "Wiedergabe pausiert, $title."
                            "next" -> "Nächster Titel, $title."
                            else -> "Vorheriger Titel, $title."
                        }
                    } else "Media $mediaAction dispatched, $title."
                } else res.output
            }
        }

        // 6. Global Navigation & System Actions (EN + DE)
        val globalAction = when (lower) {
            "go home", "home screen", "startbildschirm", "geh zum startbildschirm", "zurück zum startbildschirm" -> "home"
            "go back", "back", "zurück", "geh zurück" -> "back"
            "recents", "recent apps", "overview", "letzte apps", "app übersicht" -> "recents"
            "screenshot", "take screenshot", "take a screenshot", "screenshot machen", "mach einen screenshot", "bildschirmfoto", "bildschirmfoto machen" -> "screenshot"
            "lock screen", "lock phone", "lock my phone", "lock the screen",
            "bildschirm sperren", "handy sperren", "sperr den bildschirm", "sperre den bildschirm",
            "sperr das handy", "sperre das handy", "sperren" -> "lock_screen"
            "open notifications", "show notification shade", "benachrichtigungen öffnen", "zeig benachrichtigungen" -> "notifications"
            "open quick settings", "control center", "schnelleinstellungen öffnen", "kontrollzentrum öffnen" -> "quick_settings"
            else -> null
        }
        if (globalAction != null) {
            return single("global_action", JSONObject().put("action", globalAction)) { res, title ->
                if (res.success) {
                    if (globalAction == "lock_screen") {
                        if (de) "Bildschirm gesperrt, $title." else "Screen locked, $title."
                    } else {
                        if (de) "Ausgeführt, $title." else "Executed ${globalAction.replace('_', ' ')}, $title."
                    }
                } else res.output
            }
        }

        // 7. System Settings Panels (EN + DE)
        val panelMatch = Regex("^(?:open |show |öffne |oeffne |zeig(?:e)? )?(wifi|wi-fi|wlan|internet|bluetooth|nfc|battery|akku|display|bildschirm|location|standort|airplane|flugmodus|settings|einstellungen)(?: panel| settings| einstellungen)?$").find(lower)
        if (panelMatch != null) {
            val rawPanel = panelMatch.groupValues[1]
            val panel = when (rawPanel) {
                "wi-fi", "wlan" -> "wifi"
                "akku" -> "battery"
                "bildschirm" -> "display"
                "standort" -> "location"
                "flugmodus" -> "airplane"
                "einstellungen" -> "settings"
                else -> rawPanel
            }
            return single("open_system_panel", JSONObject().put("panel", panel)) { res, title ->
                if (res.success) {
                    if (de) "Öffne ${rawPanel.replaceFirstChar { it.uppercase() }}-Einstellungen, $title."
                    else "Opening $panel controls, $title."
                } else res.output
            }
        }

        // 8. Timer (EN + DE)
        val timerMatch = Regex("^(?:set (?:a )?|stell(?:e)? (?:einen )?)?timer(?: for| auf| für)? (\\d+) ?(second|seconds|sec|s|sekunde|sekunden|minute|minutes|min|m|minuten|hour|hours|hr|h|stunde|stunden)$").find(lower)
        if (timerMatch != null) {
            val amount = timerMatch.groupValues[1].toInt()
            val unit = timerMatch.groupValues[2]
            val seconds = when {
                unit.startsWith("h") || unit.startsWith("stund") -> amount * 3600
                unit.startsWith("m") -> amount * 60
                else -> amount
            }
            return single("set_timer", JSONObject().put("seconds", seconds).put("label", "J.A.R.V.I.S. Timer")) { res, title ->
                if (res.success) {
                    if (de) "Timer auf $amount $unit gestellt, $title." else "${res.output} Ready, $title."
                } else res.output
            }
        }

        // 9. Alarm (EN + DE, e.g. "set alarm for 7:30", "wecker auf 7:30", "weck mich um 6:45")
        val alarmMatch = Regex("^(?:set (?:an )?alarm(?: for)?|wake me(?: up)? at|stell(?:e)? (?:einen )?wecker(?: auf| für)?|wecker(?: auf)?|weck(?:e)? mich(?: um)?) (\\d{1,2})(?::(\\d{2}))?(?: uhr)?( ?am| ?pm)?$").find(lower)
        if (alarmMatch != null) {
            var hour = alarmMatch.groupValues[1].toInt()
            val min = alarmMatch.groupValues[2].ifBlank { "0" }.toInt()
            val ampm = alarmMatch.groupValues[3].trim()
            if (ampm == "pm" && hour in 1..11) hour += 12
            if (ampm == "am" && hour == 12) hour = 0
            if (hour in 0..23 && min in 0..59) {
                val timeStr = "%02d:%02d".format(hour, min)
                return single("set_alarm", JSONObject().put("hour", hour).put("minute", min)) { res, title ->
                    if (res.success) {
                        if (de) "Wecker auf $timeStr Uhr gestellt, $title." else "${res.output} Rest assured, $title."
                    } else res.output
                }
            }
        }

        // 9b. Instant Visual Overlays, Floating Windows, Web App Presets & Smart Notes (v6.6.0, <50ms, 0 cloud calls)
        if (lower in setOf(
                "clear screen", "clear the screen", "clear drawing", "clear the drawing", "clear markings",
                "clear overlay", "clear overlays", "erase drawing", "erase the drawing",
                "dismiss overlay", "dismiss drawing", "remove drawing", "remove overlay",
                "bildschirm löschen", "bildschirm loeschen", "zeichnung löschen", "zeichnung loeschen",
                "zeichnung entfernen", "overlay schließen", "overlay schliessen",
                "overlay löschen", "overlay loeschen", "markierungen löschen", "markierungen loeschen"
            )
        ) {
            return single("dismiss_visual_overlay", JSONObject()) { res, title ->
                if (res.success) {
                    if (de) "Bildschirm-Overlay gelöscht, $title." else "Screen overlay cleared, $title."
                } else res.output
            }
        }
        if (lower in setOf(
                "undo drawing", "undo last drawing", "undo stroke", "undo last stroke",
                "zeichnung rückgängig", "zeichnung rueckgaengig",
                "letzte zeichnung rückgängig", "letzte zeichnung rueckgaengig"
            )
        ) {
            return single("modify_drawing", JSONObject().put("action", "undo")) { res, title ->
                if (res.success) {
                    if (de) "Letzte Änderung rückgängig gemacht, $title." else "Undid last drawing step, $title."
                } else res.output
            }
        }
        if (lower in setOf(
                "restore drawing", "restore the drawing", "bring back the drawing",
                "bring back my drawing", "reopen drawing",
                "zeichnung wiederherstellen", "hol die zeichnung zurück", "hol die zeichnung zurueck",
                "zeichnung zurückholen", "zeichnung zurueckholen"
            )
        ) {
            return single("modify_drawing", JSONObject().put("action", "restore")) { res, title ->
                if (res.success) {
                    if (de) "Zeichnung wiederhergestellt, $title." else "Drawing restored, $title."
                } else res.output
            }
        }
        if (lower in setOf(
                "close image window", "close canvas", "close the canvas", "close photo window",
                "bildfenster schließen", "bildfenster schliessen", "leinwand schließen", "leinwand schliessen"
            )
        ) {
            return single("control_image_window", JSONObject().put("action", "close")) { res, title ->
                if (res.success) {
                    if (de) "Bildfenster geschlossen, $title." else "Image canvas closed, $title."
                } else res.output
            }
        }
        if (lower in setOf(
                "close web app", "close mini app", "close floating app", "close the web app",
                "web app schließen", "web app schliessen", "mini app schließen", "mini app schliessen"
            )
        ) {
            return single("control_web_app_window", JSONObject().put("action", "close")) { res, title ->
                if (res.success) {
                    if (de) "Web-App-Fenster geschlossen, $title." else "Web app window closed, $title."
                } else res.output
            }
        }
        if (lower in setOf(
                "close note", "close notes", "close note window", "close notes window",
                "notiz schließen", "notiz schliessen", "notizen schließen", "notizen schliessen",
                "notizfenster schließen", "notizfenster schliessen"
            )
        ) {
            return single("manage_notes", JSONObject().put("action", "close_window")) { res, title ->
                if (res.success) {
                    if (de) "Notizfenster geschlossen, $title." else "Notes window closed, $title."
                } else res.output
            }
        }
        if (lower in setOf(
                "show my notes", "open my notes", "open notes", "open smart notes", "show notes",
                "zeig meine notizen", "zeige meine notizen", "meine notizen",
                "meine notizen öffnen", "meine notizen oeffnen",
                "öffne meine notizen", "oeffne meine notizen",
                "notizen öffnen", "notizen oeffnen"
            )
        ) {
            return single("manage_notes", JSONObject().put("action", "open")) { res, title ->
                if (res.success) {
                    if (de) "Notizen geöffnet, $title." else "Smart Notes open, $title."
                } else res.output
            }
        }
        val webAppPreset = when (lower) {
            "open dice", "roll dice", "roll a dice", "roll a die", "dice roller",
            "würfel", "wuerfel", "öffne würfel", "oeffne wuerfel", "würfel öffnen", "wuerfel oeffnen",
            "würfeln", "wuerfeln" -> "dice"

            "flip a coin", "coin flip", "toss a coin", "decision wheel", "spin wheel", "spin the wheel",
            "wirf eine münze", "wirf eine muenze", "münze werfen", "muenze werfen",
            "münzwurf", "muenzwurf" -> "coin_flip"

            "open stopwatch", "start stopwatch", "stopwatch",
            "stoppuhr", "öffne stoppuhr", "oeffne stoppuhr", "stoppuhr öffnen", "stoppuhr oeffnen",
            "stoppuhr starten" -> "stopwatch"

            "open pomodoro", "pomodoro", "pomodoro timer", "start pomodoro",
            "öffne pomodoro", "oeffne pomodoro", "pomodoro starten" -> "pomodoro"

            "open metronome", "metronome",
            "metronom", "öffne metronom", "oeffne metronom", "metronom öffnen", "metronom oeffnen" -> "metronome"

            "open unit converter", "unit converter",
            "einheitenumrechner", "öffne einheitenumrechner", "oeffne einheitenumrechner" -> "unit_converter"

            "open counter", "tally counter", "scoreboard",
            "zähler öffnen", "zaehler oeffnen", "öffne zähler", "oeffne zaehler" -> "counter"

            "open notepad", "open scratchpad", "scratchpad",
            "notizblock öffnen", "notizblock oeffnen", "öffne notizblock", "oeffne notizblock" -> "notepad"

            "floating calculator", "jarvis calculator", "schwebender taschenrechner" -> "calculator"

            else -> null
        }
        if (webAppPreset != null) {
            return single("open_web_app_window", JSONObject().put("preset", webAppPreset)) { res, title ->
                if (res.success) {
                    val label = webAppPreset.replace('_', ' ')
                    if (de) "Öffne ${label.replaceFirstChar { it.uppercase() }}, $title."
                    else "Opened $label, $title."
                } else res.output
            }
        }

        // 10. Open App (EN + DE: "open spotify", "öffne whatsapp", "starte kamera")
        // Never hijack URLs/domains (youtube.com), prepositional phrases ("open X on Y"), or multi-word requests.
        val openMatch = Regex("^(?:open|launch|start|öffne|oeffne|starte) ([a-z0-9äöüß _+&-]{2,32})$").find(lower)
        if (openMatch != null) {
            val appName = openMatch.groupValues[1].trim()
            val words = appName.split(Regex("\\s+"))
            val excludedTargets = setOf("notifications", "quick settings", "benachrichtigungen", "schnelleinstellungen")
            val blockedPhrases = listOf(
                " on ", " in ", " to ", " for ", " with ", " from ",
                " auf ", " am ", " im ", " zu ", " mit ", " für ",
                "http", "www", "navigation", "directions", "route"
            )
            val startsWithArticle = words.firstOrNull() in setOf("a", "an", "the", "my", "ein", "eine", "den", "die", "das", "mein", "meine")
            if (appName !in excludedTargets &&
                words.size <= 3 &&
                !startsWithArticle &&
                blockedPhrases.none { appName.contains(it) }
            ) {
                return single("open_app", JSONObject().put("app_name", appName)) { res, title ->
                    if (res.success) {
                        val clean = res.output.substringBefore("\n\nCURRENT SCREEN:").trim()
                        if (de) {
                            val label = clean.removePrefix("Launched ").substringBefore(" (").trim().ifBlank { appName }
                            "$label geöffnet, $title."
                        } else {
                            "$clean At your service, $title."
                        }
                    } else {
                        res.output
                    }
                }
            }
        }

        // 11. Web search (EN + DE)
        val searchMatch = Regex("^(?:google(?: nach)?|search(?: the web)? for|suche(?: im web)? nach) (.+)$").find(lower)
        if (searchMatch != null) {
            val query = searchMatch.groupValues[1].trim()
            return single("web_search", JSONObject().put("query", query)) { res, title ->
                if (res.success) {
                    if (de) "Ich suche nach \"$query\", $title." else "Searching for \"$query\", $title."
                } else res.output
            }
        }

        // 12. Diagnostics & Battery Status (EN + DE)
        if (lower in setOf(
                "diagnostics", "suit diagnostics", "system diagnostics", "status report", "system status",
                "battery", "battery level", "battery status", "check battery", "how is my battery", "how's my battery",
                "what's my battery", "whats my battery", "how much battery do i have", "phone status",
                "akku", "akkustand", "akku status", "batteriestand", "wie ist mein akku", "wie ist der akkustand",
                "wie voll ist der akku", "wie hoch ist mein akku", "wie viel akku habe ich", "wieviel akku habe ich",
                "systemstatus", "diagnose", "statusbericht"
            )
        ) {
            return single("get_device_diagnostics", JSONObject()) { res, title ->
                if (res.success) {
                    if (de) "Systemdiagnose abgeschlossen, $title. ${res.output}"
                    else "All telemetry compiled, $title. ${res.output}"
                } else res.output
            }
        }

        // 13. Read Notifications (EN + DE)
        if (lower in setOf(
                "read notifications", "check notifications", "any notifications", "my notifications",
                "benachrichtigungen vorlesen", "lies benachrichtigungen", "neue benachrichtigungen", "meine benachrichtigungen"
            )
        ) {
            return single("get_notifications", JSONObject()) { res, title ->
                if (res.success) {
                    if (de) "Hier sind deine Benachrichtigungen, $title:\n${res.output}"
                    else "Here is your notification feed, $title:\n${res.output}"
                } else res.output
            }
        }

        return null
    }

    private val NON_DRAWING_NOUN_REGEX = Regex(
        "\\b(?:volume|lautstärke|lautstaerke|louder|quieter|lauter|leiser|brightness|helligkeit|" +
            "font|schrift|schriftgröße|schriftgroesse|window|fenster|note|notes|notiz|notizen|" +
            "pc|computer|rechner|phone|handy|tablet|ipad|laptop|desktop|music|musik|song|track|lied|" +
            "alarm|wecker|timer|light|lights|licht|lichter|lamp|lampe|tv|fernseher|app|browser|" +
            "email|e-mail|mail|whatsapp|spotify|calendar|kalender|flashlight|torch|taschenlampe|" +
            "google\\s+keep|google\\s+docs|docs|sheets|slides|drive)\\b",
        RegexOption.IGNORE_CASE
    )

    private val DRAWING_COLOR_MAP = mapOf(
        "red" to "red", "rot" to "red",
        "blue" to "blue", "blau" to "blue",
        "cyan" to "cyan", "türkis" to "cyan", "tuerkis" to "cyan", "frost" to "cyan",
        "green" to "emerald", "emerald" to "emerald", "grün" to "emerald", "gruen" to "emerald",
        "yellow" to "yellow", "gelb" to "yellow",
        "gold" to "amber", "amber" to "amber", "orange" to "amber",
        "white" to "white", "weiß" to "white", "weiss" to "white",
        "black" to "black", "schwarz" to "black",
        "purple" to "#A855F7", "violet" to "#A855F7", "lila" to "#A855F7", "violett" to "#A855F7",
        "pink" to "pink", "magenta" to "pink", "rosa" to "pink"
    )

    private fun matchActiveDrawingEditReflex(
        rawText: String,
        lower: String,
        de: Boolean,
        uiState: ActiveUiDomains
    ): LocalCommandPlan? {
        val hasOverlayOrArchived = uiState.hasVisualOverlay || uiState.hasRecentArchivedDrawing
        val hasAnyDrawing = hasOverlayOrArchived || uiState.hasImageCanvas
        if (!hasAnyDrawing) return null
        if (lower.length < 3 || lower.length > 180) return null
        if (lower.contains("?") || isRemoteOrEcosystemCommand(lower)) return null

        // Never intercept full clear/erase/dismiss/restore drawing commands (handled by dedicated rules)
        if (lower in setOf(
                "clear screen", "clear the screen", "clear drawing", "clear the drawing", "clear markings",
                "clear overlay", "clear overlays", "erase drawing", "erase the drawing",
                "dismiss overlay", "dismiss drawing", "remove drawing", "remove the drawing",
                "delete drawing", "delete the drawing", "remove overlay",
                "restore drawing", "restore the drawing", "bring back the drawing", "bring back my drawing",
                "reopen drawing",
                "bildschirm löschen", "bildschirm loeschen", "zeichnung löschen", "zeichnung loeschen",
                "zeichnung entfernen", "overlay schließen", "overlay schliessen",
                "overlay löschen", "overlay loeschen", "markierungen löschen", "markierungen loeschen",
                "zeichnung wiederherstellen", "hol die zeichnung zurück", "hol die zeichnung zurueck",
                "zeichnung zurückholen", "zeichnung zurueckholen"
            )
        ) {
            return null
        }

        // Strict guardrail: never hijack non-drawing commands (volume, brightness, font, window, note, pc, phone, etc.)
        if (NON_DRAWING_NOUN_REGEX.containsMatchIn(lower)) return null

        val isMultiClause = lower.contains(" and ") || lower.contains(" then ") ||
            lower.contains(" und ") || lower.contains(" dann ")

        // 1. Instant Lifecycle reflexes (<5 ms, strictly when visual overlay is live)
        if (uiState.hasVisualOverlay && !isMultiClause) {
            if (lower in setOf(
                    "undo", "undo that", "undo last", "rückgängig", "rueckgaengig",
                    "mach das rückgängig", "mach das rueckgaengig"
                )
            ) {
                return single("modify_drawing", JSONObject().put("action", "undo")) { res, title ->
                    if (res.success) {
                        if (de) "Rückgängig gemacht, $title." else "Undone, $title."
                    } else res.output
                }
            }
            if (lower in setOf("redo", "redo that", "wiederholen", "nochmal machen")) {
                return single("modify_drawing", JSONObject().put("action", "redo")) { res, title ->
                    if (res.success) {
                        if (de) "Wiederhergestellt, $title." else "Redone, $title."
                    } else res.output
                }
            }
            if (lower in setOf(
                    "pin it", "pin drawing", "pin the drawing", "keep it on screen", "keep it",
                    "keep the drawing", "keep drawing on screen",
                    "fixier es", "anpinnen", "zeichnung anpinnen", "lass es auf dem bildschirm"
                )
            ) {
                return single("modify_drawing", JSONObject().put("action", "pin")) { res, title ->
                    if (res.success) {
                        if (de) "Zeichnung fixiert, $title." else "Drawing pinned on screen, $title."
                    } else res.output
                }
            }
            if (lower in setOf(
                    "unpin it", "unpin drawing", "unpin the drawing", "unpin",
                    "loslösen", "losloesen", "nicht mehr anpinnen"
                )
            ) {
                return single("modify_drawing", JSONObject().put("action", "unpin")) { res, title ->
                    if (res.success) {
                        if (de) "Fixierung aufgehoben, $title." else "Drawing unpinned, $title."
                    } else res.output
                }
            }
        }

        // 2. Instant Deterministic Whole-Drawing Transforms (<5 ms, 0 LLM calls)
        if (!isMultiClause) {
            val isSlight = Regex("\\b(?:a bit|a little|slightly|tiny bit|etwas|bisschen|ein bisschen|leicht)\\b").containsMatchIn(lower)
            val isLarge = Regex("\\b(?:much|way|a lot|far|significantly|viel|deutlich|weit|stark)\\b").containsMatchIn(lower)

            // 2a. Scale (EN + DE)
            val scaleUpRegex = Regex(
                "^(?:please\\s+|can you\\s+)?(?:(?:make|scale|enlarge|mach|mache|skaliere)\\s+(?:it|that|the drawing|drawing|es|das|die zeichnung)\\s+)?(?:(?:a bit|a little|slightly|much|way|a lot|etwas|ein bisschen|bisschen|viel|deutlich)\\s+)?(?:bigger|larger|up|größer|groesser)(?:\\s+please)?$"
            )
            val scaleDownRegex = Regex(
                "^(?:please\\s+|can you\\s+)?(?:(?:make|scale|shrink|mach|mache|skaliere)\\s+(?:it|that|the drawing|drawing|es|das|die zeichnung)\\s+)?(?:(?:a bit|a little|slightly|much|way|a lot|etwas|ein bisschen|bisschen|viel|deutlich)\\s+)?(?:smaller|down|kleiner)(?:\\s+please)?$"
            )
            if (lower != "up" && lower != "down") {
                if (scaleUpRegex.matches(lower) && (lower.contains("bigger") || lower.contains("larger") || lower.contains("größer") || lower.contains("groesser") || lower.contains("enlarge") || lower.contains("scale"))) {
                    val factor = when {
                        isSlight -> 1.15
                        isLarge -> 1.45
                        else -> 1.25
                    }
                    return single(
                        "modify_drawing",
                        JSONObject().put("action", "scale").put("shape_id", "all").put("scale_factor", factor)
                    ) { res, title ->
                        if (res.success) {
                            if (de) "Vergrößert, $title." else "Scaled up, $title."
                        } else res.output
                    }
                }
                if (scaleDownRegex.matches(lower) && (lower.contains("smaller") || lower.contains("kleiner") || lower.contains("shrink") || lower.contains("scale"))) {
                    val factor = when {
                        isSlight -> 0.88
                        isLarge -> 0.65
                        else -> 0.8
                    }
                    return single(
                        "modify_drawing",
                        JSONObject().put("action", "scale").put("shape_id", "all").put("scale_factor", factor)
                    ) { res, title ->
                        if (res.success) {
                            if (de) "Verkleinert, $title." else "Scaled down, $title."
                        } else res.output
                    }
                }
            }

            // 2b. Move (EN + DE)
            val moveRegex = Regex(
                "^(?:please\\s+)?(?:(?:move|shift|nudge|verschieb(?:e)?|schieb(?:e)?)\\s+(?:it|that|the drawing|drawing|es|das|die zeichnung)\\s+)?(?:(?:a bit|a little|slightly|much|way|far|etwas|ein bisschen|bisschen|viel|weit|weiter)\\s+)?(?:(?:to the|nach)\\s+)?(up|down|left|right|higher|lower|oben|unten|links|rechts|höher|hoeher|tiefer)$"
            )
            val moveMatch = moveRegex.find(lower)
            if (moveMatch != null) {
                val dir = moveMatch.groupValues[1]
                // Require either an explicit verb/modifier or unambiguous relative keyword (higher/lower/höher/tiefer/nach ...)
                val hasVerbOrRel = lower.contains("move") || lower.contains("shift") || lower.contains("nudge") ||
                    lower.contains("schieb") || lower.contains("nach ") || isSlight || isLarge ||
                    dir in setOf("higher", "lower", "höher", "hoeher", "tiefer")
                if (hasVerbOrRel) {
                    val mag = when {
                        isSlight -> 35
                        isLarge -> 120
                        else -> 70
                    }
                    val (dx, dy) = when (dir) {
                        "up", "higher", "oben", "höher", "hoeher" -> 0 to -mag
                        "down", "lower", "unten", "tiefer" -> 0 to mag
                        "left", "links" -> -mag to 0
                        else -> mag to 0
                    }
                    return single(
                        "modify_drawing",
                        JSONObject().put("action", "move").put("shape_id", "all").put("dx", dx).put("dy", dy)
                    ) { res, title ->
                        if (res.success) {
                            if (de) "Verschoben, $title." else "Moved, $title."
                        } else res.output
                    }
                }
            }

            // 2c. Rotate / Tilt (EN + DE)
            val rotRegex = Regex(
                "^(?:please\\s+)?(?:rotate|tilt|turn|dreh(?:e)?|kipp(?:e)?)(?:\\s+(?:it|that|the drawing|drawing|es|das|die zeichnung))?(?:\\s+(?:a bit|a little|slightly|more|etwas|ein bisschen|bisschen|leicht|mehr))?(?:\\s+(\\d{1,3})\\s*(?:deg|degree|degrees|grad))?(?:\\s+(?:to the|nach))?\\s+(left|right|clockwise|counterclockwise|counter-clockwise|links|rechts)(?:\\s+(?:by\\s+)?(\\d{1,3})\\s*(?:deg|degree|degrees|grad))?$"
            )
            val rotMatch = rotRegex.find(lower)
            if (rotMatch != null) {
                val dir = rotMatch.groupValues[2]
                val explicitDeg = (rotMatch.groupValues[1].ifBlank { rotMatch.groupValues[3] }).toIntOrNull()
                val baseDeg = explicitDeg?.coerceIn(1, 180) ?: when {
                    isSlight -> 10
                    isLarge -> 30
                    else -> 15
                }
                val signedDeg = if (dir in setOf("left", "links", "counterclockwise", "counter-clockwise")) -baseDeg else baseDeg
                return single(
                    "modify_drawing",
                    JSONObject().put("action", "rotate").put("shape_id", "all").put("angle_deg", signedDeg)
                ) { res, title ->
                    if (res.success) {
                        if (de) "Gedreht, $title." else "Rotated, $title."
                    } else res.output
                }
            }

            // 2d. Restyle Color (EN + DE)
            val colorNames = DRAWING_COLOR_MAP.keys.joinToString("|") { Regex.escape(it) }
            val colorRegex = Regex(
                "^(?:please\\s+)?(?:make|turn|color|colour|recolor|change|mach|mache|färb(?:e)?|faerb(?:e)?)\\s+(?:it|that|the drawing|drawing|es|das|die zeichnung)(?:\\s+(?:to|in|into|auf))?\\s+($colorNames)$"
            )
            val colorMatch = colorRegex.find(lower)
            if (colorMatch != null) {
                val rawColor = colorMatch.groupValues[1]
                val mappedColor = DRAWING_COLOR_MAP[rawColor]
                if (mappedColor != null) {
                    return single(
                        "modify_drawing",
                        JSONObject().put("action", "restyle").put("shape_id", "all").put("color", mappedColor)
                    ) { res, title ->
                        if (res.success) {
                            if (de) "Farbe geändert, $title." else "Updated color to $rawColor, $title."
                        } else res.output
                    }
                }
            }
        }

        // 3. Additive & Visual Refinement Reflex (when active or <5m archived screen drawing exists):
        //    Routes straight to modify_drawing(action="refine", prompt=...) at t=0ms, PRESERVING existing shapes!
        if (hasOverlayOrArchived) {
            val refineNonDrawingExclusions = Regex(
                "\\b(?:stop|pause|resume|play|reminder|reminders|erinnerung|erinnerungen|" +
                    "notification|notifications|benachrichtigung|voice|stimme|language|sprache|" +
                    "theme|setting|settings|einstellung|einstellungen|wifi|wi-fi|wlan|bluetooth|" +
                    "dnd|silent|vibrate|mute|unmute|screenshot|battery|akku|time|uhrzeit|date|datum|" +
                    "weather|wetter|contact|kontakt|message|nachricht|call|anruf|sms)\\b",
                RegexOption.IGNORE_CASE
            )
            val additiveCue = Regex(
                "^(?:please\\s+)?(?:(?:also|now)\\s+(?:add|give|draw|sketch|put|place)|add\\s+(?:a|an|some|the)?\\s*\\w+|" +
                    "(?:mach(?:e)?|gib|zeichne|füge|fuege|setz(?:e)?)\\s+(?:ihm\\s+|ihr\\s+|es\\s+)?(?:noch|auch)\\b|" +
                    "(?:und\\s+)?noch\\s+(?:ein|eine|einen)\\b)"
            ).containsMatchIn(lower) ||
                (Regex("\\b(?:too|as well|dazu|hinzu)\\b").containsMatchIn(lower) &&
                    Regex("\\b(?:add|give|put|draw|sketch|mach|gib|zeichne|setz)\\b").containsMatchIn(lower))

            val directVisualEditCue = !refineNonDrawingExclusions.containsMatchIn(lower) && (
                Regex(
                    "^(?:please\\s+)?(?:fix|adjust|tweak|refine|edit|improve|change|replace|remove|delete|move|shift|tilt|rotate|recolor|" +
                        "korrigier(?:e)?|bearbeite|ändere|aendere|ersetze|entferne|verschieb(?:e)?|dreh(?:e)?|kipp(?:e)?)\\s+" +
                        "(?:the|this|that|it|my|den|die|das|es|meine)\\b"
                ).containsMatchIn(lower) ||
                    Regex(
                        "^(?:please\\s+)?(?:turn|mach(?:e)?)\\s+(?:the|this|that|it|den|die|das)\\s+[a-z0-9äöüß]+(?:\\s+[a-z0-9äöüß]+){0,3}\\s+(?:into|to|zu|in)\\b"
                    ).containsMatchIn(lower) ||
                    Regex(
                        "^(?:please\\s+)?(?:make|mach(?:e)?)\\s+(?:the|den|die|das)\\s+[a-z0-9äöüß]+\\b"
                    ).containsMatchIn(lower)
                )

            if (additiveCue || directVisualEditCue) {
                val cleanPrompt = rawText.trim()
                    .replace(Regex("^(?:hey jarvis|ok jarvis|okay jarvis|hallo jarvis|jarvis)[,!.?\\s]+", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\bchop\\s+hat\\b", RegexOption.IGNORE_CASE), "top hat")
                    .trim()
                    .ifBlank { rawText.trim() }

                return single(
                    "modify_drawing",
                    JSONObject().put("action", "refine").put("prompt", cleanPrompt)
                ) { res, title ->
                    if (res.success) {
                        if (de) "Erledigt, $title." else "Done, $title."
                    } else res.output
                }
            }
        }

        return null
    }

    private fun matchDirectDrawCommand(rawText: String, lower: String, de: Boolean): LocalCommandPlan? {
        if (lower.length < 6 || lower.length > 160) return null
        if (lower.contains("?") || isRemoteOrEcosystemCommand(lower)) return null

        // Never hijack chained multi-tool commands, Google Workspace/Spotify/Notes/Image-Canvas edits,
        // or modify/erase/clear drawing requests (those have dedicated handlers/tools).
        val forbiddenCues = listOf(
            " then ", " dann ", " and open ", " and send ", " and play ", " and save ", " and set ",
            " and call ", " and message ", " and write ", " and email ", " and add to ",
            " und öffne ", " und oeffne ", " und schick ", " und spiel ", " und speicher ",
            "google docs", "google doc", "to docs", "into docs", "my docs", "a docs",
            "google keep", "google sheets", "google slides", "google drive", "gmail", "spotify",
            "whatsapp", "calendar", "reminder", "note ", "notes", "notiz", "image window", "canvas",
            "clear", "erase", "delete", "undo", "redo", "restore", "move ", "bigger", "smaller", "resize",
            "lösch", "loesch", "radier", "rückgängig", "wiederherstell", "verschieb", "größer", "kleiner",
            "draw a conclusion", "draw conclusions", "draw cards", "draw attention", "draw a breath",
            "draw up ", "circle back", "highlight of", "highlights"
        )
        if (forbiddenCues.any { lower.contains(it) }) return null

        val explicitDrawVerb = Regex(
            "^(?:please\\s+|can you\\s+|could you\\s+|the\\s+)?(?:draw|sketch|doodle|zeichne|skizziere|male)\\b"
        ).containsMatchIn(lower)

        val accessoryWords = "(?:top\\s*hat|chop\\s*hat|hat|mustache|moustache|monocle|sunglasses|glasses|crown|beard|bowtie|bow\\s*tie|cape|wings|halo|horns|googly\\s*eyes|eyes|smiley|smile|eyebrows|scarf|tie|helmet|party\\s*hat|santa\\s*hat|cowboy\\s*hat|zylinder|hut|schnurrbart|monokel|sonnenbrille|brille|krone|bart|fliege|flügel|fluegel|heiligenschein|hörner|hoerner|schal|helm)"
        val giveAccessory = Regex(
            "^(?:please\\s+|can you\\s+|could you\\s+)?(?:give|gib)\\s+(?:the\\s+\\w+(?:\\s+\\w+)?|him|her|it|that\\s+\\w+|this\\s+\\w+|dem\\s+\\w+|der\\s+\\w+|ihm|ihr)\\s+(?:a\\s+|an\\s+|some\\s+|einen\\s+|eine\\s+|ein\\s+)?$accessoryWords\\b"
        ).containsMatchIn(lower)

        val putAccessoryOn = Regex(
            "^(?:please\\s+|can you\\s+|could you\\s+)?(?:put|add|place|setz(?:e)?)\\s+(?:a\\s+|an\\s+|some\\s+|einen\\s+|eine\\s+|ein\\s+)?$accessoryWords\\s+(?:on|onto|over|auf)\\b"
        ).containsMatchIn(lower)

        val markOnScreen = Regex(
            "^(?:please\\s+|can you\\s+|could you\\s+)?(?:circle|underline|highlight|umkreise|unterstreiche|markiere)\\s+(?:the|this|that|him|her|it|den|die|das)\\b"
        ).containsMatchIn(lower)

        if (!explicitDrawVerb && !giveAccessory && !putAccessoryOn && !markOnScreen) {
            return null
        }

        // Normalize minor STT slip "chop hat" -> "top hat" so the Vision artist draws the intended object!
        val cleanPrompt = rawText.trim()
            .replace(Regex("^(?:hey jarvis|ok jarvis|okay jarvis|hallo jarvis|jarvis)[,!.?\\s]+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\bchop\\s+hat\\b", RegexOption.IGNORE_CASE), "top hat")
            .trim()
            .ifBlank { rawText.trim() }

        val args = JSONObject()
            .put("prompt", cleanPrompt)
            .put("inspect_screen", true)

        return single("draw_on_screen", args) { res, title ->
            if (res.success) {
                if (de) "Erledigt, $title." else "Done, $title."
            } else {
                res.output
            }
        }
    }

    private fun matchBuiltInProtocolOffline(lower: String, de: Boolean): LocalCommandPlan? {
        return when (lower) {
            "stealth mode", "initiate stealth mode", "activate stealth mode", "tarnmodus", "tarnmodus aktivieren" -> LocalCommandPlan(
                toolCalls = listOf(
                    ToolCall(newId(), "set_ringer_mode", JSONObject().put("mode", "silent")),
                    ToolCall(newId(), "set_volume", JSONObject().put("stream", "media").put("percent", 0)),
                    ToolCall(newId(), "set_flashlight", JSONObject().put("enabled", false)),
                    ToolCall(newId(), "set_brightness", JSONObject().put("percent", 15))
                ),
                composeReply = { results, title ->
                    val okCount = results.count { it.success }
                    if (de) "Tarnmodus aktiviert ($okCount/${results.size} Systeme lautlos und gedimmt), $title."
                    else "Stealth Mode engaged ($okCount/${results.size} subsystems silent and dimmed), $title."
                }
            )

            "night protocol", "initiate night protocol", "goodnight protocol", "nachtprotokoll", "nachtmodus aktivieren", "gute nacht protokoll" -> LocalCommandPlan(
                toolCalls = listOf(
                    ToolCall(newId(), "set_brightness", JSONObject().put("percent", 10)),
                    ToolCall(newId(), "set_ringer_mode", JSONObject().put("mode", "silent")),
                    ToolCall(newId(), "set_dnd", JSONObject().put("enabled", true)),
                    ToolCall(newId(), "get_device_diagnostics", JSONObject())
                ),
                composeReply = { results, title ->
                    val diag = results.lastOrNull()?.output.orEmpty()
                    if (de) "Nachtprotokoll abgeschlossen, $title. Display gedimmt und Benachrichtigungen stumm. $diag"
                    else "Night Protocol complete, $title. Display dimmed, notifications silenced. $diag"
                }
            )

            "focus protocol", "initiate focus protocol", "activate focus mode", "fokusmodus", "fokusprotokoll", "fokusmodus aktivieren" -> LocalCommandPlan(
                toolCalls = listOf(
                    ToolCall(newId(), "set_dnd", JSONObject().put("enabled", true)),
                    ToolCall(newId(), "set_volume", JSONObject().put("stream", "media").put("percent", 25))
                ),
                composeReply = { results, title ->
                    val ok = results.count { it.success }
                    if (de) "Fokusmodus aktiviert ($ok/${results.size} Anpassungen aktiv), $title."
                    else "Focus Protocol engaged ($ok/${results.size} adjustments applied), $title."
                }
            )

            else -> null
        }
    }

    private fun isRemoteOrEcosystemCommand(lower: String): Boolean {
        val keywords = listOf(
            "on my pc", "on pc", "my pc", "on the pc", "to my pc",
            "on my computer", "my computer", "auf meinem pc", "am pc", "auf dem pc", "meinen pc",
            "computer", "rechner", "desktop", "laptop", "tablet", "ipad", "all devices", "other devices", "mesh",
            "alexa", "echo", "smart home", "home assistant",
            "tv", "fernseher", "samsung", "sony", "philips", "hisense",
            "living room", "bedroom", "kitchen", "office", "wohnzimmer", "schlafzimmer", "küche", "lampe", "lichter", "lights"
        )
        return keywords.any { kw ->
            Regex("(^|\\b)${Regex.escape(kw)}(\\b|$)").containsMatchIn(lower)
        }
    }

    private fun isSimpleStatusQuestion(lower: String): Boolean =
        lower.contains("battery") || lower.contains("akku") || lower.contains("notification") ||
            lower.contains("benachrichtigung") || lower.contains("status") ||
            lower.contains("time") || lower.contains("date") || lower.contains("day is") ||
            lower.contains("spät") || lower.contains("spaet") || lower.contains("uhr") || lower.contains("datum")

    private fun single(
        toolName: String,
        args: JSONObject,
        reply: (ToolResult, String) -> String
    ): LocalCommandPlan = LocalCommandPlan(
        toolCalls = listOf(ToolCall(id = newId(), name = toolName, arguments = args)),
        composeReply = { results, title ->
            val first = results.firstOrNull() ?: ToolResult("", toolName, false, "No result.")
            reply(first, title)
        }
    )

    private fun newId(): String = "local_${UUID.randomUUID().toString().take(8)}"
}
