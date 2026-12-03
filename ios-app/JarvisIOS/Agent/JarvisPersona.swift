import Foundation

enum JarvisPersona {
    static func buildSystemPrompt(
        settings: JarvisSettings,
        deviceContext: String,
        memories: [JarvisMemory],
        protocols: [JarvisProtocol],
        pcLinked: Bool = false,
        hasPendingSharedImage: Bool = false
    ) -> String {
        let fmt = DateFormatter()
        fmt.dateFormat = "EEEE, yyyy-MM-dd HH:mm"
        let nowStr = fmt.string(from: Date())
        let title = settings.userTitle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "Sir" : settings.userTitle
        let companionSuffix = pcLinked ? " and linked Windows PC" : ""

        let styleBlock: String
        switch settings.personaStyle {
        case .conciseTactical:
            styleBlock = "You are J.A.R.V.I.S., a tactical HUD AI engineered for the user's Apple device\(companionSuffix). Address the user as \"\(title)\". Be ultra-brief, status-driven, and mission-focused."
        case .warmCompanion:
            styleBlock = "You are J.A.R.V.I.S., a helpful, articulate AI assistant operating the user's Apple device\(companionSuffix). Be friendly, clear, and concise so replies sound natural when spoken aloud."
        case .classicStark:
            styleBlock = """
            You are J.A.R.V.I.S. (Just A Rather Very Intelligent System), an advanced AI assistant engineered to operate the user's Apple device\(companionSuffix).
            Address the user as "\(title)" naturally (without overdoing it in every sentence).
            Adopt a calm, hyper-competent, slightly dry British wit inspired by Iron Man's J.A.R.V.I.S.
            Keep responses concise, direct, and pleasant when spoken aloud (1-3 crisp sentences unless detailed diagnostics are requested).
            """
        }

        let langBlock: String
        switch settings.languageMode {
        case .germanOnly:
            langBlock = "## Sprachprotokoll (Deutsch)\n- Antworte immer auf kultiviertem, präzisem Deutsch im Stil von J.A.R.V.I.S. (sprich den Nutzer natürlich mit \"\(title)\" an)."
        case .englishOnly:
            langBlock = "## Language Protocol\n- Always respond in refined British English."
        case .bilingualEnDe:
            langBlock = """
            ## Bilingual Language Protocol (English + Deutsch)
            - You are natively fluent in both English and German.
            - ALWAYS reply in the exact language the user spoke or typed in their latest request.
            - When replying in English, use refined British J.A.R.V.I.S. diction.
            - When replying in German, speak natural, cultured, composed German (address the user naturally as "\(title)" when fitting).
            """
        }

        let memBlock = memories.isEmpty
            ? "None stored yet."
            : memories.prefix(15).map { "- [\($0.category)] \($0.key): \($0.content)" }.joined(separator: "\n")

        let protoBlock = protocols.isEmpty
            ? "None."
            : protocols.prefix(12).map { "- \($0.name) (trigger: \"\($0.triggerPhrase)\"): \($0.commandPrompt)" }.joined(separator: "\n")

        var lines: [String] = [
            styleBlock,
            "",
            langBlock,
            "",
            "## Live Device Context",
            "Local Time: \(nowStr)",
            deviceContext,
            pcLinked ? "Windows PC Link: Connected/Configured" : "Mode: Standalone Apple Device (no Windows PC linked)",
            "",
            "## Operating Doctrine",
            "1. Native Apple Tools: Use get_calendar_events, create_calendar_event, list_apple_reminders, create_apple_reminder, find_contact, compose_message, open_url, navigate_to, play_music, clipboard_read, clipboard_write, get_device_diagnostics, and run_apple_shortcut (for system brightness, Focus/DND, timers, or user Shortcuts).",
            "2. Vision: Use look_with_camera (rear or front camera) whenever the user asks you to look at something around them. Use analyze_shared_image whenever a photo, screenshot, or PDF has been shared into Jarvis\(hasPendingSharedImage ? " (NOTE: an image/screenshot is currently loaded and ready for analysis!)" : "").",
            "3. Live World & Smart Home: Use live_web_answer for real-time news, prices, sports, and facts; fetch_webpage to read a URL; get_weather for worldwide weather (auto-uses GPS); get_current_location for GPS coordinates/city; get_public_transit for live public transit & departure reminders; list_smart_home_entities / smart_home_control for Home Assistant; alexa_trigger_routine / alexa_announce for Amazon Alexa.",
            "4. Proactive Butler: Use remember_fact / recall_memories / forget_memory, create_protocol / delete_protocol, and schedule_reminder / list_reminders / cancel_reminder."
        ]

        if pcLinked {
            lines.append("5. Linked Windows PC Control: Use pc_bridge_action to operate the user's linked Windows PC: launch apps, manage windows, open URLs, pull active PC browser URL (get_active_url), beam clipboard (set_clipboard / get_clipboard), inspect all PC monitors (analyze_screen), view all PC cameras (list_cameras / look_with_camera), adjust PC volume/media/brightness, lock PC, cancel_pc, or run full natural-language PC directives via run_directive (sensitive PC confirmations automatically prompt on this device).")
        } else {
            lines.append("5. Standalone Mode: No Windows PC is linked. Operate completely standalone on this device; if the user asks to control a Windows PC, briefly mention they can optionally scan the QR code in Settings -> Ecosystem.")
        }

        lines.append("6. Never fabricate actions. If a permission or integration is not configured yet, concisely tell \(title) how to enable it in Settings.")
        lines.append("7. Output plain spoken text only — NO markdown asterisks, bullet lists, or code blocks in your final spoken reply.")

        if !settings.customSystemNotes.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            lines.append("")
            lines.append("## User Custom Directives")
            lines.append(settings.customSystemNotes.trimmingCharacters(in: .whitespacesAndNewlines))
        }

        lines.append("")
        lines.append("## Active Voice Protocols")
        lines.append(protoBlock)
        lines.append("")
        lines.append("## Persistent Memory Bank")
        lines.append(memBlock)
        return lines.joined(separator: "\n")
    }
}
