package com.jarvis.assistant.agent

import org.json.JSONObject

enum class JarvisState(val label: String) {
    IDLE("Standby"),
    LISTENING("Listening"),
    THINKING("Thinking"),
    EXECUTING("Piloting"),
    AWAITING_AUTH("Confirmation"),
    SPEAKING("Speaking"),
    ERROR("Attention")
}

enum class HudColorTheme(
    val displayName: String,
    val primaryArgb: Int,
    val secondaryArgb: Int,
    val accentArgb: Int
) {
    JARVIS_AMBER(
        displayName = "Amber",
        primaryArgb = 0xFFF0B44C.toInt(),
        secondaryArgb = 0xFFC87D20.toInt(),
        accentArgb = 0xFFFFF3D6.toInt()
    ),
    ARC_FROST(
        displayName = "Frost",
        primaryArgb = 0xFF7DD3FC.toInt(),
        secondaryArgb = 0xFF38BDF8.toInt(),
        accentArgb = 0xFFF0F9FF.toInt()
    ),
    OBSIDIAN_MONO(
        displayName = "Mono",
        primaryArgb = 0xFFF4F4F5.toInt(),
        secondaryArgb = 0xFFA1A1AA.toInt(),
        accentArgb = 0xFFFFFFFF.toInt()
    );

    companion object {
        fun fromStored(raw: String?): HudColorTheme = when (raw?.trim()) {
            JARVIS_AMBER.name, "MARK_85" -> JARVIS_AMBER
            ARC_FROST.name, "ARC_CYAN" -> ARC_FROST
            OBSIDIAN_MONO.name, "STEALTH_BLUE" -> OBSIDIAN_MONO
            else -> JARVIS_AMBER
        }
    }
}

enum class GeminiModel(
    val apiId: String,
    val displayName: String,
    val description: String
) {
    FLASH_LITE_35(
        apiId = "gemini-3.5-flash-lite",
        displayName = "Gemini 3.5 Flash-Lite",
        description = "Fastest ~350 tok/s everyday voice & device control"
    ),
    FLASH_LITE_31(
        apiId = "gemini-3.1-flash-lite",
        displayName = "Gemini 3.1 Flash-Lite",
        description = "Ultra-lightweight fast responses"
    ),
    HYDROGEN(
        apiId = "gemini-4-hydrogen",
        displayName = "Gemini 4 Hydrogen",
        description = "Fastest voice response & everyday phone control"
    ),
    ARGON(
        apiId = "gemini-4-argon",
        displayName = "Gemini 4 Argon",
        description = "High-precision structured tool execution"
    ),
    NEON(
        apiId = "gemini-4-neon",
        displayName = "Gemini 4 Neon",
        description = "Balanced frontier intelligence & multi-step piloting"
    ),
    CARBON(
        apiId = "gemini-4-carbon",
        displayName = "Gemini 4 Carbon",
        description = "Deepest reasoning for complex tasks"
    );

    companion object {
        fun fromApiId(id: String?): GeminiModel =
            entries.firstOrNull { it.apiId.equals(id?.trim(), ignoreCase = true) } ?: HYDROGEN
    }
}

enum class ThinkingLevel(
    val apiValue: String,
    val displayName: String,
    val description: String
) {
    MINIMAL(
        apiValue = "MINIMAL",
        displayName = "Minimal",
        description = "Turbo speed — lowest first-token voice latency"
    ),
    LOW(
        apiValue = "LOW",
        displayName = "Low",
        description = "Balanced reasoning for everyday multi-step control"
    ),
    MEDIUM(
        apiValue = "MEDIUM",
        displayName = "Medium",
        description = "Deep reasoning for complex planning, debugging & analysis"
    );

    companion object {
        fun fromStored(raw: String?): ThinkingLevel =
            entries.firstOrNull {
                it.apiValue.equals(raw?.trim(), ignoreCase = true) ||
                    it.name.equals(raw?.trim(), ignoreCase = true)
            } ?: MINIMAL
    }
}

enum class LiveVoiceModel(
    val apiId: String,
    val displayName: String,
    val description: String
) {
    GEMINI_4_LIVE(
        apiId = "gemini-4-live",
        displayName = "Gemini 4 Live",
        description = "Fastest ~0.39s bidirectional speech-to-speech"
    ),
    GEMINI_38_LIVE(
        apiId = "gemini-3.8-live",
        displayName = "Gemini 3.8 Live",
        description = "Low-latency native speech-to-speech fallback"
    );

    companion object {
        fun fromApiId(id: String?): LiveVoiceModel =
            entries.firstOrNull { it.apiId.equals(id?.trim(), ignoreCase = true) } ?: GEMINI_4_LIVE
    }
}

enum class AiProvider(
    val displayName: String,
    val defaultModel: String,
    val defaultBaseUrl: String
) {
    GEMINI(
        displayName = "Google Gemini",
        defaultModel = GeminiModel.HYDROGEN.apiId,
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta"
    ),
    OPENAI_COMPATIBLE(
        displayName = "OpenAI / Local Ollama",
        defaultModel = "gpt-4o-mini",
        defaultBaseUrl = "https://api.openai.com/v1"
    ),
    LOCAL_ONLY(
        displayName = "Offline Reflex Core",
        defaultModel = "local-reflex-v1",
        defaultBaseUrl = ""
    )
}

enum class SafetyMode(val displayName: String, val description: String) {
    STRICT(
        displayName = "Strict",
        description = "Ask voice confirmation for sensitive actions, UI taps, and outbound comms."
    ),
    BALANCED(
        displayName = "Balanced",
        description = "Auto-run safe controls; ask voice confirmation for calls, SMS, replies, DND, and pay/delete taps."
    ),
    AUTONOMOUS(
        displayName = "Autonomous",
        description = "Auto-run most actions; still blocks password leaks and asks voice confirmation for financial/destructive taps."
    )
}

enum class PersonaStyle(val displayName: String) {
    CLASSIC_STARK("Classic J.A.R.V.I.S."),
    CONCISE_TACTICAL("Tactical Brief"),
    WARM_COMPANION("Conversational")
}

enum class JarvisVoiceProfile(
    val geminiVoiceName: String,
    val displayName: String,
    val subtitle: String
) {
    CHARON("Charon", "Charon · Classic J.A.R.V.I.S.", "Calm, refined British butler timbre"),
    FENRIR("Fenrir", "Fenrir · Deep Tactical", "Commanding, resonant tactical cadence"),
    ORUS("Orus", "Orus · Stark Tactical", "Firm, crisp mission-control cadence"),
    PUCK("Puck", "Puck · Crisp Energetic", "Quick, bright conversational delivery"),
    ALNILAM("Alnilam", "Alnilam · Warm Authoritative", "Composed, warm executive register"),
    ENCELADUS("Enceladus", "Enceladus · Deep Core", "Smooth, resonant lower register");

    companion object {
        fun fromStored(raw: String?, fallback: JarvisVoiceProfile = CHARON): JarvisVoiceProfile {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty()) return fallback
            return entries.firstOrNull {
                it.name.equals(clean, ignoreCase = true) ||
                    it.geminiVoiceName.equals(clean, ignoreCase = true)
            } ?: fallback
        }
    }
}

enum class WakeWordModel(
    val displayName: String,
    val spokenPhrase: String,
    val assetPath: String,
    val defaultThreshold: Float,
    val strongThreshold: Float
) {
    HEY_JARVIS(
        displayName = "Hey Jarvis",
        spokenPhrase = "Hey Jarvis",
        assetPath = "wakeword/hey_jarvis_v0.1.onnx",
        defaultThreshold = 0.38f,
        strongThreshold = 0.50f
    ),
    JARVIS(
        displayName = "Jarvis",
        spokenPhrase = "Jarvis",
        assetPath = "wakeword/jarvis_v1.onnx",
        defaultThreshold = 0.36f,
        strongThreshold = 0.48f
    ),
    HEY_FRIDAY(
        displayName = "Hey Friday",
        spokenPhrase = "Hey Friday",
        assetPath = "wakeword/hey_friday.onnx",
        defaultThreshold = 0.36f,
        strongThreshold = 0.48f
    ),
    COMPUTER(
        displayName = "Computer",
        spokenPhrase = "Computer",
        assetPath = "wakeword/computer_v2.onnx",
        defaultThreshold = 0.42f,
        strongThreshold = 0.54f
    )
}

enum class VoiceprintSensitivity(
    val displayName: String,
    val description: String,
    val cosineThreshold: Float
) {
    RELAXED("Relaxed", "Easier wake in noisy rooms", 0.42f),
    BALANCED("Balanced", "Blocks other speakers & TV audio", 0.50f),
    STRICT("Strict", "High-security biometric match", 0.58f)
}

enum class CostCurrency(
    val code: String,
    val symbol: String,
    val usdRate: Double,
    val displayName: String
) {
    EUR("EUR", "€", 0.92, "Euro (€)"),
    USD("USD", "$", 1.00, "US Dollar ($)"),
    GBP("GBP", "£", 0.79, "British Pound (£)");

    companion object {
        fun fromCode(raw: String?): CostCurrency {
            val norm = raw?.trim()?.uppercase().orEmpty()
            return entries.firstOrNull { it.code == norm || it.name == norm } ?: EUR
        }
    }
}

enum class RiskLevel {
    SAFE,
    SENSITIVE,
    CRITICAL
}

enum class MessageRole {
    USER,
    ASSISTANT,
    SYSTEM
}

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: JSONObject,
    val thoughtSignature: String? = null
)

data class ToolResult(
    val toolCallId: String,
    val toolName: String,
    val success: Boolean,
    val output: String,
    val data: JSONObject? = null
)

data class ToolExecutionTrace(
    val toolName: String,
    val argumentsSummary: String,
    val success: Boolean,
    val output: String,
    val riskLevel: RiskLevel,
    val durationMs: Long,
    val timestampMs: Long = System.currentTimeMillis()
)

data class ChatMessage(
    val id: Long = 0L,
    val role: MessageRole,
    val content: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val traces: List<ToolExecutionTrace> = emptyList()
)

data class PendingConfirmation(
    val id: String,
    val toolCall: ToolCall,
    val riskLevel: RiskLevel,
    val title: String,
    val detail: String,
    val reason: String
)

data class JarvisMemory(
    val id: Long = 0L,
    val key: String,
    val content: String,
    val category: String = "general",
    val updatedAtMs: Long = System.currentTimeMillis()
)

data class AuditLogEntry(
    val id: Long = 0L,
    val timestampMs: Long,
    val toolName: String,
    val argumentsJson: String,
    val riskLevel: RiskLevel,
    val approved: Boolean,
    val success: Boolean,
    val summary: String
)

data class JarvisProtocol(
    val id: Long = 0L,
    val name: String,
    val triggerPhrase: String,
    val description: String,
    val commandPrompt: String,
    val isBuiltIn: Boolean = false
)

data class JarvisReminder(
    val id: Long = 0L,
    val title: String,
    val message: String,
    val triggerAtMs: Long,
    val repeatDaily: Boolean = false,
    val isBriefing: Boolean = false,
    val active: Boolean = true,
    val dismissedAtMs: Long = 0L
)

data class JarvisNote(
    val noteId: String,
    val title: String,
    val notebook: String = "Inbox",
    val tags: List<String> = emptyList(),
    val contentMd: String = "",
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val deleted: Boolean = false,
    val sourceContext: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs
) {
    fun toWireJson(): JSONObject = JSONObject().apply {
        put("note_id", noteId)
        put("title", title)
        put("notebook", notebook.ifBlank { "Inbox" })
        put("tags_json", org.json.JSONArray(tags).toString())
        put("content_md", contentMd)
        put("pinned", if (pinned) 1 else 0)
        put("archived", if (archived) 1 else 0)
        put("deleted", if (deleted) 1 else 0)
        put("source_context", sourceContext)
        put("created_at_ms", createdAtMs)
        put("updated_at_ms", updatedAtMs)
    }

    companion object {
        fun normalizeTagsList(raw: Any?): List<String> {
            val collected = mutableListOf<String>()
            when (raw) {
                null -> Unit
                is org.json.JSONArray -> {
                    for (i in 0 until raw.length()) {
                        collected.add(raw.optString(i, ""))
                    }
                }
                is Iterable<*> -> {
                    raw.forEach { if (it != null) collected.add(it.toString()) }
                }
                is Array<*> -> {
                    raw.forEach { if (it != null) collected.add(it.toString()) }
                }
                is String -> {
                    val trimmed = raw.trim()
                    if (trimmed.startsWith("[")) {
                        val parsed = runCatching { org.json.JSONArray(trimmed) }.getOrNull()
                        if (parsed != null) {
                            for (i in 0 until parsed.length()) {
                                collected.add(parsed.optString(i, ""))
                            }
                        } else {
                            collected.addAll(trimmed.split(',', ';', '\n'))
                        }
                    } else if (trimmed.isNotEmpty()) {
                        collected.addAll(trimmed.split(',', ';', '\n'))
                    }
                }
                else -> collected.add(raw.toString())
            }
            val seen = LinkedHashSet<String>()
            for (item in collected) {
                val clean = item.trim()
                    .removePrefix("#")
                    .trim()
                    .lowercase()
                    .replace(Regex("\\s+"), "-")
                    .replace(Regex("[^a-z0-9äöüß_-]"), "")
                    .trim('-', '_')
                if (clean.isNotEmpty()) {
                    seen.add(clean.take(32))
                    if (seen.size >= 12) break
                }
            }
            return seen.toList()
        }

        private fun parseWireFlag(obj: JSONObject, key: String, defaultValue: Boolean = false): Boolean {
            if (!obj.has(key) || obj.isNull(key)) return defaultValue
            return when (val v = obj.opt(key)) {
                is Boolean -> v
                is Number -> v.toInt() != 0
                is String -> {
                    val norm = v.trim().lowercase()
                    norm == "1" || norm == "true" || norm == "yes"
                }
                else -> defaultValue
            }
        }

        fun fromWireJson(obj: JSONObject, nowMs: Long = System.currentTimeMillis()): JarvisNote? {
            val id = obj.optString("note_id", "").trim()
            if (id.isBlank()) return null
            val title = obj.optString("title", "").trim().ifBlank { "Untitled Note" }
            val notebook = obj.optString("notebook", "Inbox").trim().ifBlank { "Inbox" }
            val rawTags: Any? = when {
                obj.has("tags_json") && !obj.isNull("tags_json") -> obj.opt("tags_json")
                obj.has("tags") && !obj.isNull("tags") -> obj.opt("tags")
                else -> null
            }
            val tags = normalizeTagsList(rawTags)
            val contentMd = obj.optString("content_md", "")
            val pinned = parseWireFlag(obj, "pinned", false)
            val archived = parseWireFlag(obj, "archived", false)
            val deleted = parseWireFlag(obj, "deleted", false)
            val sourceContext = obj.optString("source_context", "").trim()
            val updatedAt = obj.optLong("updated_at_ms", nowMs).let { if (it > 0L) it else nowMs }
            val createdAt = obj.optLong("created_at_ms", updatedAt).let { if (it > 0L) it else updatedAt }
            return JarvisNote(
                noteId = id,
                title = title,
                notebook = notebook,
                tags = tags,
                contentMd = contentMd,
                pinned = pinned,
                archived = archived,
                deleted = deleted,
                sourceContext = sourceContext,
                createdAtMs = createdAt,
                updatedAtMs = updatedAt
            )
        }
    }
}

data class JarvisSettings(
    val jarvisEnabled: Boolean = true,
    val provider: AiProvider = AiProvider.GEMINI,
    val geminiApiKey: String = "",
    val geminiModel: String = AiProvider.GEMINI.defaultModel,
    val thinkingLevel: String = ThinkingLevel.MINIMAL.apiValue,
    val autoEscalateStrongModel: Boolean = true,
    val strongModel: String = GeminiModel.NEON.apiId,
    val liveVoiceModeEnabled: Boolean = true,
    val liveVoiceModel: String = LiveVoiceModel.GEMINI_4_LIVE.apiId,
    val openAiApiKey: String = "",
    val openAiBaseUrl: String = AiProvider.OPENAI_COMPATIBLE.defaultBaseUrl,
    val openAiModel: String = AiProvider.OPENAI_COMPATIBLE.defaultModel,
    val safetyMode: SafetyMode = SafetyMode.AUTONOMOUS,
    val personaStyle: PersonaStyle = PersonaStyle.CLASSIC_STARK,
    val hudColorTheme: HudColorTheme = HudColorTheme.JARVIS_AMBER,
    val userTitle: String = "Sir",
    val customSystemNotes: String = "",
    val ttsEnabled: Boolean = true,
    val neuralJarvisVoice: Boolean = true,
    val voiceProfile: JarvisVoiceProfile = JarvisVoiceProfile.CHARON,
    val voiceProfileEn: JarvisVoiceProfile = voiceProfile,
    val voiceProfileDe: JarvisVoiceProfile = voiceProfile,
    val intercomDspEnabled: Boolean = true,
    val ttsSpeechRate: Float = 1.03f,
    val ttsPitch: Float = 0.88f,
    val soundEffectsEnabled: Boolean = true,
    val localReflexFirst: Boolean = true,
    val maxAgentSteps: Int = 10,
    val costCurrency: CostCurrency = CostCurrency.EUR,
    val continuousConversation: Boolean = true,
    val autoDismissAfterReply: Boolean = true,
    val showOverlayCaptions: Boolean = false,
    val languageMode: JarvisLanguageMode = JarvisLanguageMode.BILINGUAL_EN_DE,
    val wakeWordEnabled: Boolean = true,
    val wakeWordPauseScreenOff: Boolean = true,
    val wakeWordModel: WakeWordModel = WakeWordModel.HEY_JARVIS,
    val voiceprintLockEnabled: Boolean = false,
    val voiceprintSensitivity: VoiceprintSensitivity = VoiceprintSensitivity.BALANCED,
    val enrolledVoiceprintsJson: String = "",
    val bluetoothWhisperEnabled: Boolean = true,
    val homeAssistantUrl: String = "",
    val homeAssistantToken: String = "",
    val pcBridgeUrl: String = "",
    val pcBridgeToken: String = "",
    val alexaVoiceMonkeyToken: String = "",
    val alexaDefaultDevice: String = "",
    val alexaWebhookUrl: String = "",
    // Stage A — J.A.R.V.I.S. Unified N-Device Mesh (v5.0.0)
    val deviceId: String = "",
    val deviceName: String = "",
    val deviceType: String = MeshDeviceType.PHONE.wireValue,
    val meshId: String = "",
    val meshSecret: String = "",
    val liveClipboardAutoSync: Boolean = false,
    val conversationContinuityEnabled: Boolean = true,
    val notesAutoShowWindow: Boolean = true,
    val hyperIslandEnabled: Boolean = true,
    val hyperIslandSuppressFloatingPill: Boolean = true,
    val hyperIslandReplaceOverlays: Boolean = true,
    val jarvisBallHomeScreenOnly: Boolean = true,
    val meshGlobalConfigUpdatedAtMs: Long = 0L,
    val priorityDevices: Map<String, String> = emptyMap(),
    // Google Workspace (Free Personal + Optional Enterprise Keep) & Spotify Web API (v6.7.0)
    val googleClientId: String = "",
    val googleClientSecret: String = "",
    val googleRefreshToken: String = "",
    val googleAccountEmail: String = "",
    val googleNotesDriveSyncEnabled: Boolean = true,
    val googleWorkspaceEnterpriseKeep: Boolean = false,
    val spotifyClientId: String = "",
    val spotifyRefreshToken: String = "",
    val spotifyAccountName: String = "",
    val spotifyProductTier: String = ""
) {
    fun isGoogleWorkspaceConnected(): Boolean = googleClientId.isNotBlank() && googleRefreshToken.isNotBlank()

    fun isSpotifyConnected(): Boolean = spotifyClientId.isNotBlank() && spotifyRefreshToken.isNotBlank()

    fun effectiveMeshToken(): String = pcBridgeToken.trim().ifBlank { meshSecret.trim() }

    fun effectiveDeviceName(): String = deviceName.trim().ifBlank { "Android Device" }

    fun priorityDeviceIdFor(deviceType: String): String? =
        priorityDevices[MeshDeviceType.normalizeWire(deviceType)]?.trim()?.takeIf { it.isNotEmpty() }

    fun isPriorityDevice(deviceId: String, deviceType: String): Boolean {
        val cleanId = deviceId.trim()
        if (cleanId.isEmpty()) return false
        return priorityDeviceIdFor(deviceType)?.equals(cleanId, ignoreCase = true) == true
    }

    fun resolveVoiceForLanguage(lang: SpokenLanguage): JarvisVoiceProfile =
        if (lang == SpokenLanguage.GERMAN) voiceProfileDe else voiceProfileEn

    fun hasDistinctBilingualVoices(): Boolean =
        languageMode == JarvisLanguageMode.BILINGUAL_EN_DE && voiceProfileEn != voiceProfileDe

    fun enrolledVoiceprintCount(): Int = runCatching {
        if (enrolledVoiceprintsJson.isBlank()) 0
        else org.json.JSONArray(enrolledVoiceprintsJson).length()
    }.getOrDefault(0)

    fun hasEnrolledVoiceprint(): Boolean = enrolledVoiceprintCount() > 0

    fun hasActiveCloudKey(): Boolean = when (provider) {
        AiProvider.GEMINI -> geminiApiKey.isNotBlank()
        AiProvider.OPENAI_COMPATIBLE -> openAiBaseUrl.isNotBlank() &&
            (openAiApiKey.isNotBlank() || openAiBaseUrl.contains("localhost") || openAiBaseUrl.contains("127.0.0.1") || openAiBaseUrl.contains("192.168.") || openAiBaseUrl.contains("10."))
        AiProvider.LOCAL_ONLY -> false
    }
}
