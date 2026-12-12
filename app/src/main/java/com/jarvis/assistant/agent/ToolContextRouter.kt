package com.jarvis.assistant.agent

import com.jarvis.assistant.tools.ToolParam
import com.jarvis.assistant.tools.ToolSpec
import java.util.Locale

/**
 * High-level tool capability domains used for dynamic intent-gated tool filtering
 * and compact system-prompt pruning (v6.6.0).
 */
enum class ToolDomain {
    SCREEN_PILOT,
    DRAWING,
    IMAGE_CANVAS,
    WEB_APP,
    SMART_NOTES,
    COMMS,
    TRANSIT_NAV,
    CALENDAR_REMINDERS,
    SMART_HOME_IR,
    MESH,
    MEMORY_PROTOCOLS,
    GOOGLE_WORKSPACE,
    SPOTIFY
}

/**
 * Snapshot of currently active floating surfaces and remote-control session state
 * so follow-up commands ("make it bigger", "undo", "close it") always keep the
 * relevant domain tools active even without repeating domain nouns.
 */
data class ActiveUiDomains(
    val hasVisualOverlay: Boolean = false,
    val hasRecentArchivedDrawing: Boolean = false,
    val hasImageCanvas: Boolean = false,
    val hasWebAppWindow: Boolean = false,
    val hasNoteWindow: Boolean = false,
    val hasRemoteTarget: Boolean = false,
    val isRemoteDirective: Boolean = false
)

data class ToolRoutingResult(
    val selectedTools: List<ToolSpec>,
    val activeDomains: Set<ToolDomain>,
    val compacted: Boolean
)

/**
 * Pure JVM intent-gated tool router & schema compactor (v6.6.0).
 *
 * Cuts REST turn tool definitions from ~82 schemas down to ~14–28 directly relevant
 * tools (65–80% prompt-token reduction) while preserving:
 * - All core everyday tools on every turn
 * - Multi-intent queries (unions every matched domain pack)
 * - Active floating surface continuity (overlay, canvas, web app, notes, remote target)
 * - Uncataloged / synthetic / plugin tools (never dropped, ensuring full compatibility)
 */
object ToolContextRouter {

    private const val PASS_THROUGH_TOOL_THRESHOLD = 20

    val CORE_TOOL_NAMES: Set<String> = setOf(
        "end_conversation",
        "live_web_answer",
        "get_weather",
        "get_current_location",
        "open_app",
        "play_music",
        "set_volume",
        "set_flashlight",
        "media_control",
        "set_timer",
        "set_alarm",
        "schedule_reminder",
        "get_device_diagnostics",
        "deep_think_specialist"
    )

    val DOMAIN_TOOLS: Map<ToolDomain, Set<String>> = mapOf(
        ToolDomain.SCREEN_PILOT to setOf(
            "read_screen",
            "locate_and_tap",
            "tap_element",
            "tap_coordinates",
            "type_text",
            "scroll_screen",
            "drag_and_drop",
            "touch_gesture",
            "global_action",
            "wait_briefly",
            "analyze_screen_vision",
            "look_with_camera",
            "snap_and_file",
            "open_url",
            "web_search",
            "fetch_webpage",
            "list_installed_apps",
            "clipboard",
            "open_system_panel",
            "set_brightness",
            "set_ringer_mode",
            "set_dnd"
        ),
        ToolDomain.DRAWING to setOf(
            "draw_on_screen",
            "add_text_box",
            "modify_drawing",
            "project_on_screen",
            "dismiss_visual_overlay",
            "analyze_screen_vision",
            "deep_think_specialist"
        ),
        ToolDomain.IMAGE_CANVAS to setOf(
            "capture_image_window",
            "edit_image_window",
            "control_image_window",
            "modify_drawing",
            "look_with_camera",
            "analyze_screen_vision"
        ),
        ToolDomain.WEB_APP to setOf(
            "open_web_app_window",
            "control_web_app_window"
        ),
        ToolDomain.SMART_NOTES to setOf(
            "take_note",
            "manage_notes",
            "snap_and_file",
            "clipboard",
            "analyze_screen_vision",
            "look_with_camera"
        ),
        ToolDomain.COMMS to setOf(
            "find_contact",
            "make_call",
            "send_sms",
            "send_whatsapp",
            "get_notifications",
            "dismiss_notification",
            "reply_notification"
        ),
        ToolDomain.TRANSIT_NAV to setOf(
            "navigate_to",
            "get_public_transit",
            "get_current_location",
            "schedule_reminder"
        ),
        ToolDomain.CALENDAR_REMINDERS to setOf(
            "get_calendar_events",
            "create_calendar_event",
            "snap_and_file",
            "schedule_reminder",
            "list_reminders",
            "cancel_reminder",
            "dismiss_reminder"
        ),
        ToolDomain.SMART_HOME_IR to setOf(
            "control_ir_device",
            "list_smart_home_entities",
            "smart_home_control",
            "alexa_trigger_routine",
            "alexa_announce",
            "alexa_app_command",
            "switch_spotify_device"
        ),
        ToolDomain.MESH to setOf(
            "mesh_list_devices",
            "mesh_device_action",
            "mesh_remote_tool",
            "mesh_list_remote_tools",
            "mesh_remote_session",
            "mesh_rename_device",
            "mesh_set_priority_device",
            "mesh_intercom_announce",
            "mesh_handoff_media",
            "pc_bridge_action",
            "switch_spotify_device"
        ),
        ToolDomain.MEMORY_PROTOCOLS to setOf(
            "remember_fact",
            "recall_memories",
            "forget_memory",
            "list_protocols",
            "create_protocol",
            "delete_protocol"
        ),
        ToolDomain.GOOGLE_WORKSPACE to setOf(
            "google_gmail",
            "google_calendar",
            "google_drive",
            "google_docs",
            "google_sheets",
            "google_slides",
            "google_tasks",
            "google_contacts",
            "google_keep",
            "snap_and_file"
        ),
        ToolDomain.SPOTIFY to setOf(
            "spotify_control",
            "spotify_library",
            "play_music",
            "switch_spotify_device"
        )
    )

    private val ALL_CATALOGED_TOOLS: Set<String> =
        CORE_TOOL_NAMES + DOMAIN_TOOLS.values.flatten()

    private val domainKeywords: Map<ToolDomain, List<String>> = mapOf(
        ToolDomain.DRAWING to listOf(
            "draw", "sketch", "doodle", "circle", "underline", "highlight", "arrow", "annotate", "annotation",
            "marker", "highlighter", "calligraphy", "airbrush", "text box", "textbox", "sticky",
            "worksheet", "project ", "projection", "hologram", "overlay", "whiteboard",
            "top hat", "chop hat", "mustache", "moustache", "monocle", "sunglasses", "glasses", "crown",
            "beard", "bowtie", "bow tie", "hat on", "googly eyes",
            "erase", "redraw", "restore drawing", "undo drawing", "clear screen", "clear drawing",
            "zeichn", "skizz", "umkreis", "unterstreich", "markier", "pfeil", "textfeld",
            "zylinder", "schnurrbart", "monokel", "sonnenbrille", "krone", "hut auf", "male ",
            "arbeitsblatt", "projizier", "hologramm", "zeichnung", "radier", "lösch die zeichnung",
            "loesch die zeichnung", "wiederherstell"
        ),
        ToolDomain.IMAGE_CANVAS to listOf(
            "canvas", "image window", "photo window", "floating photo", "capture screen", "capture camera",
            "crop", "blur", "redact", "relight", "remove background", "ai paint", "inpaint", "filter",
            "photo edit", "edit this photo", "edit this image", "save image", "promote to window",
            "bildfenster", "bild bearbeiten", "foto bearbeiten", "zuschneiden", "unschärfe", "unschaerfe",
            "leinwand", "fenster speichern"
        ),
        ToolDomain.WEB_APP to listOf(
            "web app", "mini app", "mini-app", "widget", "dice", "roll a", "d20", "d6", "coin flip",
            "flip a coin", "toss a coin", "decision wheel", "spin wheel", "stopwatch", "pomodoro",
            "calculator", "scoreboard", "tally", "counter", "unit converter", "convert ", "metronome",
            "bpm", "scratchpad", "notepad", "tip splitter", "chess clock", "habit tracker", "tuner",
            "floating app", "floating window", "interactive",
            "würfel", "wuerfel", "münze", "muenze", "stoppuhr", "taschenrechner", "zähler", "zaehler",
            "umrechner", "einheiten", "metronom", "notizblock", "webapp", "miniapp"
        ),
        ToolDomain.SMART_NOTES to listOf(
            "note", "notes", "jot down", "write down", "take a note", "notebook", "checklist",
            "to-do", "todo", "flashcard", "study notes", "meeting notes", "markdown", "save what you",
            "save your reply", "save that", "export note",
            "notiz", "notier", "aufschreiben", "schreib auf", "schreib dir auf", "merkliste",
            "checkliste", "lernzettel", "mitschrift", "notizbuch"
        ),
        ToolDomain.COMMS to listOf(
            "whatsapp", "call ", "dial", "phone ", "ring ", "sms", "text ", "message", "contact",
            "notification", "notifications", "reply to", "unread", "email", "mail", "chat with",
            "anruf", "ruf ", "telefonier", "nachricht", "kontakt", "benachrichtigung", "antworten",
            "schreib ", "schick"
        ),
        ToolDomain.TRANSIT_NAV to listOf(
            "navigate", "navigation", "directions", "route", "drive to", "walk to", "bike to",
            "maps", "transit", "bus", "train", "tram", "subway", "u-bahn", "s-bahn", "departure",
            "departures", "when do i need to leave", "commute", "station",
            "navigier", "wegbeschreibung", "fahrplan", "abfahrt", "wann muss ich los", "zug", "bahn",
            "haltestelle", "bahnhof", "öpnv", "oepnv"
        ),
        ToolDomain.CALENDAR_REMINDERS to listOf(
            "calendar", "schedule", "appointment", "meeting", "event", "reminder", "reminders",
            "briefing", "morning briefing", "remind me", "agenda", "tomorrow", "next week",
            "kalender", "termin", "termine", "erinnerung", "erinnerungen", "erinnere mich", "morgen"
        ),
        ToolDomain.SMART_HOME_IR to listOf(
            "alexa", "echo", "smart home", "home assistant", "light", "lights", "lamp", "thermostat",
            "climate", "scene", "routine", "tv", "television", "remote", "ir ", "infrared",
            "samsung", "sony", "philips", "hisense", "lg ", "xiaomi tv", "spotify device", "echo show",
            "switch spotify", "play on ",
            "licht", "lichter", "lampe", "heizung", "fernseher", "fernbedienung", "szene", "steckdose"
        ),
        ToolDomain.MESH to listOf(
            "pc", "computer", "laptop", "desktop", "windows", "ipad", "tablet", "mac", "mesh",
            "other device", "all devices", "intercom", "broadcast", "announce", "handoff", "hand off",
            "remote control", "control my", "switch back", "stop controlling", "devices", "paired",
            "priority", "primary", "preferred", "default phone", "default pc", "haupt", "priorität", "prioritaet", "bevorzugt",
            "rechner", "gerät", "geraet", "geräte", "geraete", "durchsage", "fernsteuerung",
            "übergeben", "uebergeben", "auf meinem", "am pc"
        ),
        ToolDomain.MEMORY_PROTOCOLS to listOf(
            "remember", "memory", "memories", "forget", "protocol", "protocols", "routine",
            "my favorite", "my favourite", "i prefer", "i like ", "my name is", "call me ",
            "merk dir", "merke dir", "erinnerst du dich", "vergiss", "protokoll", "protokolle",
            "ich mag ", "mein lieblings"
        ),
        ToolDomain.GOOGLE_WORKSPACE to listOf(
            "gmail", "email", "e-mail", "emails", "e-mails", "mail", "inbox", "posteingang",
            "my mail", "meine mail", "meine mails", "mail an", "send mail", "check mail",
            "calendar", "kalender", "google calendar", "google kalender",
            "google drive", "my drive", "in drive", "on drive", "auf drive", "drive file",
            "drive folder", "drive notes", "sync notes", "notizen synchronisieren", "notizen sync",
            "google doc", "google docs", "docs", "my doc", "a doc", "document", "dokument",
            "google sheet", "google sheets", "sheet", "sheets", "spreadsheet", "tabelle",
            "tabellenkalkulation", "google slides", "slides", "slide", "presentation", "präsentation", "praesentation",
            "google tasks", "google task", "task list", "my tasks", "tasks", "task",
            "aufgabenliste", "meine aufgaben", "aufgabe", "aufgaben",
            "google contacts", "google kontakte", "google keep", "in keep", "to keep", "zu keep",
            "auf keep", "keep note", "keep notes", "keep-notiz", "workspace",
            "snap and file", "snap & file", "receipt", "quittung", "kassenbon", "beleg", "rechnung",
            "invoice", "expense", "expenses", "ausgaben", "flyer", "timetable", "stundenplan",
            "fahrplan", "log this", "file this", "eintragen", "ablegen", "einscannen", "abfotografieren"
        ),
        ToolDomain.SPOTIFY to listOf(
            "spotify", "playlist", "playlists", "queue", "warteschlange", "liked songs",
            "lieblingssongs", "shuffle", "zufallswiedergabe", "repeat", "wiederholen",
            "now playing", "what's playing", "whats playing", "what song", "was läuft", "was laeuft",
            "welcher song", "welches lied", "top tracks", "top artists", "recently played",
            "zuletzt gehört", "zuletzt gehoert", "album", "artist", "künstler", "kuenstler",
            "song", "track", "music", "musik", "mixtape", "curate", "tracklist", "track list",
            "workout mix", "chill mix", "study music", "driving music", "party mix", "road trip",
            "soundtrack", "lofi", "lo-fi", "synthwave", "bpm", "genre", "genres",
            "plan a playlist", "create a playlist", "make a playlist", "build a playlist",
            "erstelle eine playlist", "mach eine playlist", "plane eine playlist"
        ),
        ToolDomain.SCREEN_PILOT to listOf(
            "screen", "tap", "click", "press", "scroll", "swipe", "type ", "enter ", "button",
            "search in", "search on", "open url", "website", "webpage", "link", "http", ".com",
            ".de", ".org", "clipboard", "copy", "paste", "camera", "look at", "what am i looking",
            "what's on my", "whats on my", "brightness", "do not disturb", "dnd", "ringer",
            "silent", "vibrate", "wifi", "wi-fi", "bluetooth", "settings", "go back", "go home",
            "screenshot", "installed apps", "which apps", "this page", "this photo", "this image",
            "gallery", "photos", "photo album", "gallery album", "fotoalbum", "picture", "photo",
            "find a ", "find the ", "find my ", "search for", "lesson", "quiz",
            "galerie", "fotos", "foto", "bild", "finde ", "suche ", "lektion",
            "bildschirm", "tipp", "klick", "drück", "drueck", "scroll", "wisch", "eingeben",
            "webseite", "zwischenablage", "kopier", "einfüg", "einfueg", "kamera", "schau mal",
            "was ist auf", "helligkeit", "nicht stören", "nicht stoeren", "stumm", "lautlos",
            "wlan", "einstellungen", "zurück", "zurueck",
            "drag", "drop", "pinch", "zoom", "zoom in", "zoom out", "rotate", "fling",
            "edge swipe", "double tap", "double-tap", "long press", "hold", "slider",
            "reorder", "pan ", "two finger", "three finger", "split screen",
            "ziehe", "ziehen", "zieh", "zoomen", "reinzoomen", "rauszoomen",
            "hineinzoomen", "herauszoomen", "drehen", "doppeltipp",
            "gedrückt halten", "gedrueckt halten", "schieberegler", "verschieb"
        )
    )

    private val snapAndFileCues = listOf(
        "snap and file", "snap & file", "receipt", "quittung", "kassenbon", "beleg",
        "invoice", "flyer", "timetable", "stundenplan", "log this", "file this"
    )

    private val explicitUiPilotVerbs = listOf(
        "tap", "click", "press", "scroll", "swipe", "drag", "drop", "pinch", "zoom",
        "type ", "open ", "tipp", "klick", "wisch", "zieh", "öffne", "oeffne", "go back", "go home"
    )

    private val workspaceScreenCues = listOf(
        "this", "screen", "highlighted", "selected", "das", "hier", "bildschirm", "markiert"
    )

    private val followUpCues = listOf(
        "it", "that", "this", "undo", "redo", "bigger", "smaller", "move", "resize",
        "tilt", "rotate", "recolor", "refine", "swap", "replace",
        "change", "edit", "delete", "remove", "close", "save", "pin", "unpin", "restore",
        "es", "das", "dies", "größer", "groesser", "kleiner", "verschieb", "dreh", "färb", "faerb",
        "änder", "aender", "tausche", "ersetze",
        "lösch", "loesch", "schließ", "schliess", "speicher", "rückgängig", "rueckgaengig"
    )

    private val conversationalStarters = listOf(
        "what is ", "what's ", "whats ", "who is ", "who's ", "when is ", "when was ",
        "where is ", "why ", "how ", "explain ", "tell me ", "define ", "translate ",
        "calculate ", "weather", "temperature", "forecast", "news", "score", "price",
        "was ist ", "wer ist ", "wann ", "wo ist ", "warum ", "wieso ", "wie ",
        "erklär", "erklaer", "erzähl", "erzaehl", "übersetz", "uebersetz", "berechn",
        "wetter", "temperatur", "nachrichten", "danke", "thanks", "hello", "hi ", "hey", "hallo"
    )

    private val visualDemonstrativeRegex = Regex(
        "\\b(?:this|that|these|those|here|dies|diese|dieser|dieses|das hier|hier)\\b",
        RegexOption.IGNORE_CASE
    )

    private val visualIdentifyQuestionRegex = Regex(
        "(?:\\b(?:what|which|who)\\s+(?:breed|species|kind|type|model|make|brand|car|cat|dog|pet|animal|bird|plant|flower|tree|bug|insect|spider|mushroom|fruit|food|dish|drink|logo|font|building|landmark|shoe|watch|person|actor|actress|celebrity|character|place|country|flag|color|colour|language|symbol|sign|text|song|game|movie|anime|painting|artwork|object|thing)\\b|\\b(?:what\\s+is|what's|whats|who\\s+is|who's|whos|what\\s+are|what\\s+does)\\s+(?:this|that|these|those)\\b|\\b(?:was\\s+ist|wer\\s+ist|was\\s+sind|was\\s+steht|was\\s+f[uü]r\\s+ein(?:e|en|er|es)?)\\s+(?:das|dies|diese|dieser|dieses|hier)\\b|\\b(?:welche(?:r|s)?\\s+(?:rasse|art|marke|modell|pflanze|tier|katze|hund|auto|blume|vogel|stadt|person|sprache|schrift))\\b|\\b(?:identify|recognize|erkenn(?:st|e)?)\\s+(?:this|that|the|das|dies)\\b)",
        RegexOption.IGNORE_CASE
    )

    fun detectDomains(
        userInput: String,
        recentHistory: List<ChatMessage> = emptyList(),
        uiState: ActiveUiDomains = ActiveUiDomains()
    ): Set<ToolDomain> {
        val lower = userInput.trim().lowercase(Locale.ROOT)
        val matched = LinkedHashSet<ToolDomain>()

        // 1. Active floating UI / remote-control continuity
        if (uiState.hasVisualOverlay || uiState.hasRecentArchivedDrawing) matched.add(ToolDomain.DRAWING)
        if (uiState.hasImageCanvas) matched.add(ToolDomain.IMAGE_CANVAS)
        if (uiState.hasWebAppWindow) matched.add(ToolDomain.WEB_APP)
        if (uiState.hasNoteWindow) matched.add(ToolDomain.SMART_NOTES)
        if (uiState.hasRemoteTarget || uiState.isRemoteDirective) {
            matched.add(ToolDomain.MESH)
            matched.add(ToolDomain.SCREEN_PILOT)
        }

        // 2. Direct keyword matching on current utterance
        val directMatched = LinkedHashSet<ToolDomain>()
        val isPureSnapAndFile = snapAndFileCues.any { lower.contains(it) } &&
            explicitUiPilotVerbs.none { lower.contains(it) }
        for ((domain, keywords) in domainKeywords) {
            // snap_and_file captures screen & camera internally — skip dragging all 22 UI-clicking
            // SCREEN_PILOT tools unless the user also asked for an explicit UI action verb!
            if (domain == ToolDomain.SCREEN_PILOT && isPureSnapAndFile) continue
            if (keywords.any { kw -> lower.contains(kw) }) {
                matched.add(domain)
                directMatched.add(domain)
            }
        }

        // 2b. When GOOGLE_WORKSPACE is matched and the utterance references on-screen/highlighted content,
        //     also include SCREEN_PILOT so analyze_screen_vision / read_screen / clipboard are immediately available
        //     (skipped for pure snap_and_file turns which capture screen/camera directly).
        if (!isPureSnapAndFile &&
            ToolDomain.GOOGLE_WORKSPACE in matched &&
            workspaceScreenCues.any { cue -> containsWorkspaceScreenCue(lower, cue) }
        ) {
            matched.add(ToolDomain.SCREEN_PILOT)
        }

        // 2c. Demonstrative visual-identification questions ("What breed is this cat?", "What car is this?",
        //     "What is this?", "Who is this?", "Welche Rasse ist diese Katze?", "Was ist das?")
        //     always include SCREEN_PILOT so BOTH look_with_camera(include_screen=true) and analyze_screen_vision are available!
        if (ToolDomain.SCREEN_PILOT !in matched && !isPureSnapAndFile && isVisualIdentificationQuestion(lower)) {
            matched.add(ToolDomain.SCREEN_PILOT)
        }

        // 3. Follow-up continuity: ONLY inherit domains from recentHistory when the current utterance
        //    is a pure anaphoric/refinement follow-up (no new direct domain matched, e.g. "close it please",
        //    "create it", "make it bigger", "undo"), preventing unrelated domains from 2 turns ago from
        //    bloating fresh explicit requests!
        if (recentHistory.isNotEmpty() &&
            directMatched.isEmpty() &&
            followUpCues.any { cue -> containsWordOrPrefix(lower, cue) }
        ) {
            val recentBlob = recentHistory.takeLast(2).joinToString(" ") { it.content.lowercase(Locale.ROOT) }
            for ((domain, keywords) in domainKeywords) {
                if (keywords.any { kw -> recentBlob.contains(kw) }) {
                    matched.add(domain)
                }
            }
        }

        // 4. Safety fallback for ambiguous imperative commands with zero domain matches
        //    that are NOT pure conversational/factual questions: include SCREEN_PILOT + DRAWING so
        //    both on-screen actions AND creative drawing phrasing ("give the car a top hat")
        //    succeed on the first turn without falling back to slow deep_think_specialist!
        if (matched.isEmpty() && lower.isNotBlank() && !isPurelyConversational(lower)) {
            matched.add(ToolDomain.SCREEN_PILOT)
            matched.add(ToolDomain.DRAWING)
        }

        return matched
    }

    fun selectToolsForTurn(
        userInput: String,
        allSpecs: List<ToolSpec>,
        recentHistory: List<ChatMessage> = emptyList(),
        uiState: ActiveUiDomains = ActiveUiDomains(),
        compactDescriptions: Boolean = true
    ): ToolRoutingResult {
        val domains = detectDomains(userInput, recentHistory, uiState)
        if (allSpecs.size <= PASS_THROUGH_TOOL_THRESHOLD) {
            val out = if (compactDescriptions) allSpecs.map { compactToolSpec(it) } else allSpecs
            return ToolRoutingResult(selectedTools = out, activeDomains = domains, compacted = compactDescriptions)
        }

        val allowedNames = LinkedHashSet<String>(CORE_TOOL_NAMES)
        for (domain in domains) {
            DOMAIN_TOOLS[domain]?.let { allowedNames.addAll(it) }
        }

        val filtered = allSpecs.filter { spec ->
            spec.name in allowedNames || spec.name !in ALL_CATALOGED_TOOLS
        }
        val finalSpecs = if (compactDescriptions) {
            filtered.map { compactToolSpec(it) }
        } else {
            filtered
        }
        return ToolRoutingResult(
            selectedTools = finalSpecs,
            activeDomains = domains,
            compacted = compactDescriptions
        )
    }

    /**
     * Compacts verbose multi-sentence tool and parameter descriptions while preserving
     * tool names, types, enum values, required flags, and primary behavioral guidance.
     */
    fun compactToolSpec(
        spec: ToolSpec,
        maxToolDescChars: Int = 180,
        maxParamDescChars: Int = 90
    ): ToolSpec {
        val compactToolDesc = compactDescription(spec.description, maxToolDescChars)
        val compactParams = spec.params.map { param ->
            ToolParam(
                name = param.name,
                type = param.type,
                description = compactDescription(param.description, maxParamDescChars),
                required = param.required,
                enumValues = param.enumValues
            )
        }
        return spec.copy(description = compactToolDesc, params = compactParams)
    }

    fun compactDescription(raw: String, maxChars: Int): String {
        val singleLine = raw.replace(Regex("\\s+"), " ").trim()
        if (singleLine.length <= maxChars) return singleLine
        // Prefer cutting at a clean sentence boundary within [maxChars * 0.55 .. maxChars]
        val minPreferred = (maxChars * 0.55).toInt().coerceAtLeast(24)
        val slice = singleLine.substring(0, maxChars)
        val sentenceEnd = slice.lastIndexOf(". ")
        if (sentenceEnd >= minPreferred) {
            return slice.substring(0, sentenceEnd + 1).trim()
        }
        val wordEnd = slice.lastIndexOf(' ')
        return if (wordEnd >= minPreferred) {
            slice.substring(0, wordEnd).trimEnd(',', ';', ':') + "…"
        } else {
            slice.trimEnd() + "…"
        }
    }

    private fun isVisualIdentificationQuestion(lower: String): Boolean {
        if (visualIdentifyQuestionRegex.containsMatchIn(lower)) return true
        if (visualDemonstrativeRegex.containsMatchIn(lower) &&
            (lower.contains("breed") || lower.contains("species") || lower.contains("rasse") ||
                lower.contains("what is this") || lower.contains("what's this") || lower.contains("whats this") ||
                lower.contains("who is this") || lower.contains("who's this") || lower.contains("was ist das") ||
                lower.contains("wer ist das") || lower.contains("what kind of") || lower.contains("was für eine") ||
                lower.contains("was fuer eine"))
        ) {
            return true
        }
        return false
    }

    private fun isPurelyConversational(lower: String): Boolean {
        if (conversationalStarters.any { lower.startsWith(it) || lower.contains(it) }) return true
        if (lower.endsWith("?")) return true
        return false
    }

    private fun containsWordOrPrefix(text: String, token: String): Boolean {
        if (token.length <= 2) {
            return Regex("(^|\\b)${Regex.escape(token)}(\\b|$)").containsMatchIn(text)
        }
        return text.contains(token)
    }

    private fun containsWorkspaceScreenCue(text: String, cue: String): Boolean {
        if (cue.length <= 4) {
            return Regex("(^|\\b)${Regex.escape(cue)}(\\b|$)").containsMatchIn(text)
        }
        return text.contains(cue)
    }
}
