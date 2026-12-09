package com.jarvis.assistant.agent

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class MeshDeviceType(val wireValue: String, val displayName: String) {
    PHONE("phone", "Phone"),
    TABLET("tablet", "Tablet"),
    DESKTOP("desktop", "Desktop"),
    LAPTOP("laptop", "Laptop"),
    TV_HUB("tv_hub", "TV / Hub"),
    OTHER("other", "Other");

    companion object {
        fun fromWire(raw: String?): MeshDeviceType {
            val norm = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireValue == norm } ?: OTHER
        }

        fun normalizeWire(raw: String?): String = fromWire(raw).wireValue
    }
}

data class MeshPerDeviceSettings(
    val wakeWordEnabled: Boolean = true,
    val wakeWordModel: String = WakeWordModel.HEY_JARVIS.name,
    val ttsEnabled: Boolean = true,
    val showOverlayCaptions: Boolean = false,
    val hotkeyEnabled: Boolean = false,
    val safetyMode: String = SafetyMode.AUTONOMOUS.name,
    val liveClipboardAutoSync: Boolean = false,
    val conversationContinuityEnabled: Boolean = true
) {
    fun toJson(existingRaw: String = "{}"): JSONObject {
        val base = runCatching { JSONObject(existingRaw.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        base.put("wake_word_enabled", wakeWordEnabled)
        base.put("wake_word_model", wakeWordModel)
        base.put("tts_enabled", ttsEnabled)
        base.put("show_overlay_captions", showOverlayCaptions)
        base.put("hotkey_enabled", hotkeyEnabled)
        base.put("safety_mode", safetyMode)
        base.put("live_clipboard_auto_sync", liveClipboardAutoSync)
        base.put("conversation_continuity_enabled", conversationContinuityEnabled)
        return base
    }

    companion object {
        fun fromSettings(s: JarvisSettings): MeshPerDeviceSettings = MeshPerDeviceSettings(
            wakeWordEnabled = s.wakeWordEnabled,
            wakeWordModel = s.wakeWordModel.name,
            ttsEnabled = s.ttsEnabled,
            showOverlayCaptions = s.showOverlayCaptions,
            hotkeyEnabled = false,
            safetyMode = s.safetyMode.name,
            liveClipboardAutoSync = s.liveClipboardAutoSync,
            conversationContinuityEnabled = s.conversationContinuityEnabled
        )

        fun fromJson(raw: String?): MeshPerDeviceSettings {
            val obj = runCatching { JSONObject(raw.orEmpty().ifBlank { "{}" }) }.getOrDefault(JSONObject())
            return fromJsonObject(obj)
        }

        fun fromJsonObject(obj: JSONObject): MeshPerDeviceSettings = MeshPerDeviceSettings(
            wakeWordEnabled = obj.optBoolean("wake_word_enabled", true),
            wakeWordModel = obj.optString("wake_word_model", WakeWordModel.HEY_JARVIS.name)
                .ifBlank { WakeWordModel.HEY_JARVIS.name },
            ttsEnabled = obj.optBoolean("tts_enabled", true),
            showOverlayCaptions = obj.optBoolean("show_overlay_captions", false),
            hotkeyEnabled = obj.optBoolean("hotkey_enabled", false),
            safetyMode = obj.optString("safety_mode", SafetyMode.AUTONOMOUS.name)
                .ifBlank { SafetyMode.AUTONOMOUS.name },
            liveClipboardAutoSync = obj.optBoolean("live_clipboard_auto_sync", false),
            conversationContinuityEnabled = obj.optBoolean("conversation_continuity_enabled", true)
        )
    }
}

data class MeshDeviceRecord(
    val deviceId: String,
    val displayName: String,
    val deviceType: String = MeshDeviceType.OTHER.wireValue,
    val platform: String = "android",
    val capabilities: List<String> = emptyList(),
    val lanUrls: List<String> = emptyList(),
    val vpnUrls: List<String> = emptyList(),
    val perDeviceSettingsJson: String = "{}",
    val batteryPct: Int = -1,
    val charging: Boolean = false,
    val appVersion: String = "",
    val lastSeenMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val revoked: Boolean = false,
    val online: Boolean = false,
    val isSelf: Boolean = false
) {
    fun perDeviceSettings(): MeshPerDeviceSettings = MeshPerDeviceSettings.fromJson(perDeviceSettingsJson)

    fun allEndpoints(): List<String> = (lanUrls + vpnUrls)
        .map { it.trim().trimEnd('/') }
        .filter { it.startsWith("http://") || it.startsWith("https://") }
        .distinct()

    fun toWireJson(): JSONObject = JSONObject().apply {
        put("device_id", deviceId)
        put("display_name", displayName)
        put("device_type", MeshDeviceType.normalizeWire(deviceType))
        put("platform", platform.trim().lowercase().ifBlank { "android" })
        put("capabilities", JSONArray(capabilities))
        put("lan_urls", JSONArray(lanUrls))
        put("vpn_urls", JSONArray(vpnUrls))
        val pdsObj = runCatching { JSONObject(perDeviceSettingsJson.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        put("per_device_settings", pdsObj)
        put("battery_pct", batteryPct)
        put("charging", charging)
        put("app_version", appVersion)
        put("last_seen_ms", lastSeenMs)
        put("updated_at_ms", updatedAtMs)
        put("revoked", if (revoked) 1 else 0)
    }

    companion object {
        fun fromWireJson(obj: JSONObject): MeshDeviceRecord? {
            val id = obj.optString("device_id").trim()
            if (id.isBlank()) return null
            val name = obj.optString("display_name").trim().ifBlank { id }
            val type = MeshDeviceType.normalizeWire(obj.optString("device_type", "other"))
            val platform = obj.optString("platform", "android").trim().lowercase().ifBlank { "android" }
            val caps = jsonArrayToStrings(obj.optJSONArray("capabilities"))
            val lan = jsonArrayToStrings(obj.optJSONArray("lan_urls"))
            val vpn = jsonArrayToStrings(obj.optJSONArray("vpn_urls"))
            val pds = when (val rawPds = obj.opt("per_device_settings")) {
                is JSONObject -> rawPds.toString()
                is String -> rawPds.ifBlank { "{}" }
                else -> "{}"
            }
            val revokedInt = obj.optInt("revoked", -1)
            val revoked = if (revokedInt != -1) revokedInt != 0 else obj.optBoolean("revoked", false)
            return MeshDeviceRecord(
                deviceId = id,
                displayName = name,
                deviceType = type,
                platform = platform,
                capabilities = caps,
                lanUrls = lan,
                vpnUrls = vpn,
                perDeviceSettingsJson = pds,
                batteryPct = obj.optInt("battery_pct", -1),
                charging = obj.optBoolean("charging", false),
                appVersion = obj.optString("app_version", ""),
                lastSeenMs = obj.optLong("last_seen_ms", 0L),
                updatedAtMs = obj.optLong("updated_at_ms", 0L),
                revoked = revoked
            )
        }

        fun jsonArrayToStrings(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }
    }
}

data class MeshGlobalConfigRecord(
    val configId: String = DEFAULT_CONFIG_ID,
    val updatedAtMs: Long = 0L,
    val iv: String = "",
    val ciphertext: String = ""
) {
    fun isValid(): Boolean = updatedAtMs > 0L && iv.isNotBlank() && ciphertext.isNotBlank()

    fun toWireJson(): JSONObject = JSONObject()
        .put("updated_at_ms", updatedAtMs)
        .put("iv", iv)
        .put("ciphertext", ciphertext)

    companion object {
        const val DEFAULT_CONFIG_ID = "default"
        const val CONVERSATION_TAIL_CONFIG_ID = "conversation_tail"

        fun fromWireJson(obj: JSONObject, configId: String = DEFAULT_CONFIG_ID): MeshGlobalConfigRecord? {
            val updatedAt = obj.optLong("updated_at_ms", 0L)
            val iv = obj.optString("iv").trim()
            val ciphertext = obj.optString("ciphertext").trim()
            if (updatedAt <= 0L || iv.isBlank() || ciphertext.isBlank()) return null
            return MeshGlobalConfigRecord(
                configId = configId,
                updatedAtMs = updatedAt,
                iv = iv,
                ciphertext = ciphertext
            )
        }
    }
}

data class ConversationTurn(
    val role: String, // "user" | "assistant"
    val text: String,
    val tsMs: Long,
    val deviceName: String
) {
    fun toWireJson(): JSONObject = JSONObject()
        .put("role", role)
        .put("text", text)
        .put("ts_ms", tsMs)
        .put("device_name", deviceName)

    companion object {
        fun fromWireJson(obj: JSONObject): ConversationTurn? {
            val role = obj.optString("role").trim().lowercase()
            val text = obj.optString("text").trim()
            if (role.isBlank() || text.isBlank()) return null
            return ConversationTurn(
                role = role,
                text = text,
                tsMs = obj.optLong("ts_ms", 0L),
                deviceName = obj.optString("device_name", "Mesh Device").trim().ifBlank { "Mesh Device" }
            )
        }
    }
}

/**
 * Pure-JVM / Android-API-31+ AES-256-GCM cryptography & wire serialization helpers
 * conforming byte-for-byte to J.A.R.V.I.S. Unified N-Device Mesh Protocol v5.0.0.
 */
object MeshCrypto {

    private val secureRandom = SecureRandom()
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder = Base64.getUrlDecoder()

    fun generateDeviceId(): String = "dev_" + randomHex(12)

    fun generateMeshId(): String = "mesh_" + randomHex(12)

    fun generateMsgId(): String = "m_" + randomHex(12)

    fun generateMeshSecret(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return urlEncoder.encodeToString(bytes)
    }

    fun randomHex(chars: Int): String {
        val numBytes = (chars + 1) / 2
        val buf = ByteArray(numBytes)
        secureRandom.nextBytes(buf)
        val sb = StringBuilder(numBytes * 2)
        for (b in buf) {
            sb.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return sb.substring(0, chars)
    }

    fun decodeUrlSafeBase64(b64Url: String): ByteArray {
        val cleaned = b64Url.trim()
        val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        return urlDecoder.decode(padded)
    }

    fun encodeUrlSafeBase64(bytes: ByteArray): String = urlEncoder.encodeToString(bytes)

    /**
     * Encrypts JSON plaintext with AES-256-GCM: 12-byte random IV, 128-bit auth tag appended, zero AAD.
     * Returns Pair(ivB64UrlNoPad, ciphertextB64UrlNoPad).
     */
    fun encryptAesGcm(keyUrlSafeB64: String, plaintext: JSONObject): Pair<String, String> {
        val keyBytes = decodeUrlSafeBase64(keyUrlSafeB64)
        require(keyBytes.size == 32) { "AES-256 key must be 32 bytes (got ${keyBytes.size})" }
        val iv = ByteArray(12).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plaintext.toString().toByteArray(StandardCharsets.UTF_8))
        return encodeUrlSafeBase64(iv) to encodeUrlSafeBase64(ciphertext)
    }

    fun decryptAesGcm(keyUrlSafeB64: String, ivB64Url: String, ciphertextB64Url: String): JSONObject? =
        runCatching {
            val keyBytes = decodeUrlSafeBase64(keyUrlSafeB64)
            if (keyBytes.size != 32) return null
            val iv = decodeUrlSafeBase64(ivB64Url)
            val ct = decodeUrlSafeBase64(ciphertextB64Url)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            val plainBytes = cipher.doFinal(ct)
            JSONObject(String(plainBytes, StandardCharsets.UTF_8))
        }.getOrNull()

    /**
     * Exact global config plaintext keys shared across Windows, Android, and iOS/iPadOS.
     */
    fun buildGlobalConfigPlaintext(settings: JarvisSettings): JSONObject = JSONObject().apply {
        put("provider", settings.provider.name)
        put("gemini_api_key", settings.geminiApiKey)
        put("gemini_model", settings.geminiModel)
        put("thinking_level", ThinkingLevel.fromStored(settings.thinkingLevel).apiValue)
        put("auto_escalate_strong_model", settings.autoEscalateStrongModel)
        put("strong_model", settings.strongModel.trim().ifBlank { GeminiModel.NEON.apiId })
        put("live_voice_mode_enabled", settings.liveVoiceModeEnabled)
        put("live_voice_model", settings.liveVoiceModel.trim().ifBlank { LiveVoiceModel.GEMINI_4_LIVE.apiId })
        put("open_ai_api_key", settings.openAiApiKey)
        put("open_ai_base_url", settings.openAiBaseUrl)
        put("open_ai_model", settings.openAiModel)
        put("voice_profile", settings.voiceProfile.name)
        put("voice_profile_en", settings.voiceProfileEn.name)
        put("voice_profile_de", settings.voiceProfileDe.name)
        put("persona_style", settings.personaStyle.name)
        put("language_mode", settings.languageMode.name)
        put("user_title", settings.userTitle)
        put("hud_color_theme", settings.hudColorTheme.name)
        put("home_assistant_url", settings.homeAssistantUrl)
        put("home_assistant_token", settings.homeAssistantToken)
        put("alexa_voice_monkey_token", settings.alexaVoiceMonkeyToken)
        put("alexa_default_device", settings.alexaDefaultDevice)
        put("alexa_webhook_url", settings.alexaWebhookUrl)
        put("custom_system_notes", settings.customSystemNotes)
        put("max_agent_steps", settings.maxAgentSteps.coerceIn(2, 50))
        put("cost_currency", settings.costCurrency.code)
        put("notes_auto_show_window", settings.notesAutoShowWindow)
        put("google_client_id", settings.googleClientId)
        put("google_client_secret", settings.googleClientSecret)
        put("google_refresh_token", settings.googleRefreshToken)
        put("google_account_email", settings.googleAccountEmail)
        put("google_notes_drive_sync_enabled", settings.googleNotesDriveSyncEnabled)
        put("google_workspace_enterprise_keep", settings.googleWorkspaceEnterpriseKeep)
        put("spotify_client_id", settings.spotifyClientId)
        put("spotify_refresh_token", settings.spotifyRefreshToken)
        put("spotify_account_name", settings.spotifyAccountName)
        put("spotify_product_tier", settings.spotifyProductTier)
        put("priority_devices", priorityDevicesToJson(settings.priorityDevices))
    }

    fun normalizePriorityDevices(raw: Map<String, String>): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((k, v) in raw) {
            val cleanKey = k.trim()
            val cleanVal = v.trim()
            if (cleanKey.isNotEmpty() && cleanVal.isNotEmpty()) {
                out[MeshDeviceType.normalizeWire(cleanKey)] = cleanVal
            }
        }
        return out
    }

    fun priorityDevicesToJson(map: Map<String, String>): JSONObject {
        val obj = JSONObject()
        val normalized = normalizePriorityDevices(map)
        for ((k, v) in normalized) {
            obj.put(k, v)
        }
        return obj
    }

    fun parsePriorityDevicesJson(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val rawKey = keys.next().orEmpty().trim()
            if (rawKey.isEmpty() || obj.isNull(rawKey)) continue
            val rawVal = obj.optString(rawKey, "").trim()
            if (rawVal.isEmpty()) continue
            out[MeshDeviceType.normalizeWire(rawKey)] = rawVal
        }
        return out
    }

    fun parsePriorityDevicesJsonString(raw: String?): Map<String, String> {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return emptyMap()
        val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return emptyMap()
        return parsePriorityDevicesJson(obj)
    }

    /**
     * Pure-Kotlin helper that cleans up priority device slots when a device is revoked or changes device_type.
     * - If revoked == true: removes every category entry pointing to [deviceId].
     * - If newDeviceType != null: if [deviceId] was priority for a different old category, removes it from the
     *   old category and migrates it to [newDeviceType] when [newDeviceType] has no existing priority device.
     */
    fun prunePriorityDevicesForDevice(
        current: Map<String, String>,
        deviceId: String,
        newDeviceType: String? = null,
        revoked: Boolean = false
    ): Map<String, String> {
        val cleanId = deviceId.trim()
        if (cleanId.isEmpty() || current.isEmpty()) return normalizePriorityDevices(current)
        val out = LinkedHashMap(normalizePriorityDevices(current))
        if (revoked) {
            val it = out.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.equals(cleanId, ignoreCase = true)) {
                    it.remove()
                }
            }
            return out
        }
        if (newDeviceType != null) {
            val normNew = MeshDeviceType.normalizeWire(newDeviceType)
            var wasPriorityInOtherCategory = false
            val it = out.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.value.equals(cleanId, ignoreCase = true) && entry.key != normNew) {
                    it.remove()
                    wasPriorityInOtherCategory = true
                }
            }
            if (wasPriorityInOtherCategory && !out.containsKey(normNew)) {
                out[normNew] = cleanId
            }
        }
        return out
    }

    fun applyGlobalConfigPlaintext(
        current: JarvisSettings,
        plaintext: JSONObject,
        updatedAtMs: Long
    ): JarvisSettings {
        val provider = plaintext.optString("provider").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { AiProvider.valueOf(raw.uppercase()) }.getOrNull()
        } ?: current.provider

        val parsedLegacyVoice = plaintext.optString("voice_profile").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            JarvisVoiceProfile.entries.firstOrNull {
                it.name.equals(raw, ignoreCase = true) || it.geminiVoiceName.equals(raw, ignoreCase = true)
            }
        }
        val voiceProfile = parsedLegacyVoice ?: current.voiceProfile

        val voiceProfileEn = plaintext.optString("voice_profile_en").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            JarvisVoiceProfile.entries.firstOrNull {
                it.name.equals(raw, ignoreCase = true) || it.geminiVoiceName.equals(raw, ignoreCase = true)
            }
        } ?: (parsedLegacyVoice ?: current.voiceProfileEn)

        val voiceProfileDe = plaintext.optString("voice_profile_de").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            JarvisVoiceProfile.entries.firstOrNull {
                it.name.equals(raw, ignoreCase = true) || it.geminiVoiceName.equals(raw, ignoreCase = true)
            }
        } ?: (parsedLegacyVoice ?: current.voiceProfileDe)

        val personaStyle = plaintext.optString("persona_style").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { PersonaStyle.valueOf(raw.uppercase()) }.getOrNull()
        } ?: current.personaStyle

        val languageMode = plaintext.optString("language_mode").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { JarvisLanguageMode.valueOf(raw.uppercase()) }.getOrNull()
        } ?: current.languageMode

        val hudTheme = plaintext.optString("hud_color_theme").trim().takeIf { it.isNotEmpty() }?.let {
            HudColorTheme.fromStored(it)
        } ?: current.hudColorTheme

        fun optKey(name: String, fallback: String): String =
            if (plaintext.has(name) && !plaintext.isNull(name)) plaintext.optString(name, fallback) else fallback

        val geminiModel = optKey("gemini_model", current.geminiModel).ifBlank { current.geminiModel }
        val thinkingLevel = if (plaintext.has("thinking_level") && !plaintext.isNull("thinking_level")) {
            ThinkingLevel.fromStored(plaintext.optString("thinking_level", current.thinkingLevel)).apiValue
        } else {
            current.thinkingLevel
        }
        val autoEscalateStrongModel = if (
            plaintext.has("auto_escalate_strong_model") && !plaintext.isNull("auto_escalate_strong_model")
        ) {
            plaintext.optBoolean("auto_escalate_strong_model", current.autoEscalateStrongModel)
        } else {
            current.autoEscalateStrongModel
        }
        val strongModel = optKey("strong_model", current.strongModel).ifBlank { GeminiModel.NEON.apiId }
        val liveVoiceModeEnabled = if (
            plaintext.has("live_voice_mode_enabled") && !plaintext.isNull("live_voice_mode_enabled")
        ) {
            plaintext.optBoolean("live_voice_mode_enabled", current.liveVoiceModeEnabled)
        } else {
            current.liveVoiceModeEnabled
        }
        val liveVoiceModel = optKey("live_voice_model", current.liveVoiceModel)
            .ifBlank { LiveVoiceModel.GEMINI_4_LIVE.apiId }
        val maxAgentSteps = if (plaintext.has("max_agent_steps") && !plaintext.isNull("max_agent_steps")) {
            plaintext.optInt("max_agent_steps", current.maxAgentSteps).coerceIn(2, 50)
        } else {
            current.maxAgentSteps.coerceIn(2, 50)
        }
        val costCurrency = plaintext.optString("cost_currency").trim().takeIf { it.isNotEmpty() }?.let {
            CostCurrency.fromCode(it)
        } ?: current.costCurrency
        val notesAutoShowWindow = if (
            plaintext.has("notes_auto_show_window") && !plaintext.isNull("notes_auto_show_window")
        ) {
            plaintext.optBoolean("notes_auto_show_window", current.notesAutoShowWindow)
        } else {
            current.notesAutoShowWindow
        }
        val googleNotesDriveSyncEnabled = if (
            plaintext.has("google_notes_drive_sync_enabled") && !plaintext.isNull("google_notes_drive_sync_enabled")
        ) {
            plaintext.optBoolean("google_notes_drive_sync_enabled", current.googleNotesDriveSyncEnabled)
        } else {
            current.googleNotesDriveSyncEnabled
        }
        val googleWorkspaceEnterpriseKeep = if (
            plaintext.has("google_workspace_enterprise_keep") && !plaintext.isNull("google_workspace_enterprise_keep")
        ) {
            plaintext.optBoolean("google_workspace_enterprise_keep", current.googleWorkspaceEnterpriseKeep)
        } else {
            current.googleWorkspaceEnterpriseKeep
        }
        val priorityDevices = if (
            plaintext.has("priority_devices") && !plaintext.isNull("priority_devices")
        ) {
            when (val rawPriority = plaintext.opt("priority_devices")) {
                is JSONObject -> parsePriorityDevicesJson(rawPriority)
                is String -> parsePriorityDevicesJsonString(rawPriority)
                else -> current.priorityDevices
            }
        } else {
            current.priorityDevices
        }

        return current.copy(
            provider = provider,
            geminiApiKey = optKey("gemini_api_key", current.geminiApiKey),
            geminiModel = geminiModel,
            thinkingLevel = thinkingLevel,
            autoEscalateStrongModel = autoEscalateStrongModel,
            strongModel = strongModel,
            liveVoiceModeEnabled = liveVoiceModeEnabled,
            liveVoiceModel = liveVoiceModel,
            openAiApiKey = optKey("open_ai_api_key", current.openAiApiKey),
            openAiBaseUrl = optKey("open_ai_base_url", current.openAiBaseUrl).ifBlank { current.openAiBaseUrl },
            openAiModel = optKey("open_ai_model", current.openAiModel).ifBlank { current.openAiModel },
            voiceProfile = voiceProfile,
            voiceProfileEn = voiceProfileEn,
            voiceProfileDe = voiceProfileDe,
            personaStyle = personaStyle,
            languageMode = languageMode,
            userTitle = optKey("user_title", current.userTitle).ifBlank { "Sir" },
            hudColorTheme = hudTheme,
            homeAssistantUrl = optKey("home_assistant_url", current.homeAssistantUrl),
            homeAssistantToken = optKey("home_assistant_token", current.homeAssistantToken),
            alexaVoiceMonkeyToken = optKey("alexa_voice_monkey_token", current.alexaVoiceMonkeyToken),
            alexaDefaultDevice = optKey("alexa_default_device", current.alexaDefaultDevice),
            alexaWebhookUrl = optKey("alexa_webhook_url", current.alexaWebhookUrl),
            customSystemNotes = optKey("custom_system_notes", current.customSystemNotes),
            maxAgentSteps = maxAgentSteps,
            costCurrency = costCurrency,
            notesAutoShowWindow = notesAutoShowWindow,
            meshGlobalConfigUpdatedAtMs = maxOf(current.meshGlobalConfigUpdatedAtMs, updatedAtMs),
            priorityDevices = priorityDevices,
            googleClientId = optKey("google_client_id", current.googleClientId),
            googleClientSecret = optKey("google_client_secret", current.googleClientSecret),
            googleRefreshToken = optKey("google_refresh_token", current.googleRefreshToken),
            googleAccountEmail = optKey("google_account_email", current.googleAccountEmail),
            googleNotesDriveSyncEnabled = googleNotesDriveSyncEnabled,
            googleWorkspaceEnterpriseKeep = googleWorkspaceEnterpriseKeep,
            spotifyClientId = optKey("spotify_client_id", current.spotifyClientId),
            spotifyRefreshToken = optKey("spotify_refresh_token", current.spotifyRefreshToken),
            spotifyAccountName = optKey("spotify_account_name", current.spotifyAccountName),
            spotifyProductTier = optKey("spotify_product_tier", current.spotifyProductTier)
        )
    }

    fun hasGlobalConfigDifference(prev: JarvisSettings, next: JarvisSettings): Boolean =
        prev.provider != next.provider ||
            prev.geminiApiKey != next.geminiApiKey ||
            prev.geminiModel != next.geminiModel ||
            prev.thinkingLevel != next.thinkingLevel ||
            prev.autoEscalateStrongModel != next.autoEscalateStrongModel ||
            prev.strongModel != next.strongModel ||
            prev.liveVoiceModeEnabled != next.liveVoiceModeEnabled ||
            prev.liveVoiceModel != next.liveVoiceModel ||
            prev.openAiApiKey != next.openAiApiKey ||
            prev.openAiBaseUrl != next.openAiBaseUrl ||
            prev.openAiModel != next.openAiModel ||
            prev.voiceProfile != next.voiceProfile ||
            prev.voiceProfileEn != next.voiceProfileEn ||
            prev.voiceProfileDe != next.voiceProfileDe ||
            prev.personaStyle != next.personaStyle ||
            prev.languageMode != next.languageMode ||
            prev.userTitle != next.userTitle ||
            prev.hudColorTheme != next.hudColorTheme ||
            prev.homeAssistantUrl != next.homeAssistantUrl ||
            prev.homeAssistantToken != next.homeAssistantToken ||
            prev.alexaVoiceMonkeyToken != next.alexaVoiceMonkeyToken ||
            prev.alexaDefaultDevice != next.alexaDefaultDevice ||
            prev.alexaWebhookUrl != next.alexaWebhookUrl ||
            prev.customSystemNotes != next.customSystemNotes ||
            prev.maxAgentSteps != next.maxAgentSteps ||
            prev.costCurrency != next.costCurrency ||
            prev.notesAutoShowWindow != next.notesAutoShowWindow ||
            prev.googleClientId != next.googleClientId ||
            prev.googleClientSecret != next.googleClientSecret ||
            prev.googleRefreshToken != next.googleRefreshToken ||
            prev.googleAccountEmail != next.googleAccountEmail ||
            prev.googleNotesDriveSyncEnabled != next.googleNotesDriveSyncEnabled ||
            prev.googleWorkspaceEnterpriseKeep != next.googleWorkspaceEnterpriseKeep ||
            prev.spotifyClientId != next.spotifyClientId ||
            prev.spotifyRefreshToken != next.spotifyRefreshToken ||
            prev.spotifyAccountName != next.spotifyAccountName ||
            prev.spotifyProductTier != next.spotifyProductTier ||
            normalizePriorityDevices(prev.priorityDevices) != normalizePriorityDevices(next.priorityDevices)

    fun hasPerDeviceSettingsDifference(prev: JarvisSettings, next: JarvisSettings): Boolean =
        prev.deviceName != next.deviceName ||
            prev.deviceType != next.deviceType ||
            prev.wakeWordEnabled != next.wakeWordEnabled ||
            prev.wakeWordModel != next.wakeWordModel ||
            prev.ttsEnabled != next.ttsEnabled ||
            prev.showOverlayCaptions != next.showOverlayCaptions ||
            prev.safetyMode != next.safetyMode ||
            prev.liveClipboardAutoSync != next.liveClipboardAutoSync ||
            prev.conversationContinuityEnabled != next.conversationContinuityEnabled

    fun encryptGlobalConfig(settings: JarvisSettings, updatedAtMs: Long = System.currentTimeMillis()): MeshGlobalConfigRecord? {
        if (settings.meshSecret.isBlank()) return null
        return runCatching {
            val plain = buildGlobalConfigPlaintext(settings)
            val (iv, ct) = encryptAesGcm(settings.meshSecret, plain)
            MeshGlobalConfigRecord(
                configId = MeshGlobalConfigRecord.DEFAULT_CONFIG_ID,
                updatedAtMs = updatedAtMs,
                iv = iv,
                ciphertext = ct
            )
        }.getOrNull()
    }

    fun encryptConversationTail(
        meshSecret: String,
        turns: List<ConversationTurn>,
        updatedAtMs: Long = System.currentTimeMillis(),
        maxTurns: Int = 8
    ): MeshGlobalConfigRecord? {
        if (meshSecret.isBlank()) return null
        return runCatching {
            val trimmed = turns.takeLast(maxTurns)
            val arr = JSONArray()
            trimmed.forEach { t ->
                arr.put(t.copy(text = t.text.take(360)).toWireJson())
            }
            val plain = JSONObject().put("turns", arr)
            val (iv, ct) = encryptAesGcm(meshSecret, plain)
            MeshGlobalConfigRecord(
                configId = MeshGlobalConfigRecord.CONVERSATION_TAIL_CONFIG_ID,
                updatedAtMs = updatedAtMs,
                iv = iv,
                ciphertext = ct
            )
        }.getOrNull()
    }

    fun decryptConversationTail(
        meshSecret: String,
        record: MeshGlobalConfigRecord
    ): List<ConversationTurn>? {
        if (meshSecret.isBlank() || !record.isValid()) return null
        val plain = decryptAesGcm(meshSecret, record.iv, record.ciphertext) ?: return null
        val arr = plain.optJSONArray("turns") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                ConversationTurn.fromWireJson(item)?.let { add(it) }
            }
        }
    }

    fun mergeConversationTurns(
        local: List<ConversationTurn>,
        remote: List<ConversationTurn>,
        maxTurns: Int = 8
    ): List<ConversationTurn> {
        val seen = LinkedHashSet<String>()
        return (local + remote)
            .sortedBy { it.tsMs }
            .filter { t ->
                val sig = "${t.tsMs}|${t.role}|${t.text.take(80)}"
                seen.add(sig)
            }
            .takeLast(maxTurns)
    }

    fun applyRemoteSelfDeviceUpdate(current: JarvisSettings, remote: MeshDeviceRecord): JarvisSettings {
        val pdsObj = runCatching { JSONObject(remote.perDeviceSettingsJson.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val wakeWordEnabled = if (pdsObj.has("wake_word_enabled")) {
            pdsObj.optBoolean("wake_word_enabled", current.wakeWordEnabled)
        } else current.wakeWordEnabled
        val wakeWordModel = pdsObj.optString("wake_word_model").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { WakeWordModel.valueOf(raw.uppercase()) }.getOrNull()
        } ?: current.wakeWordModel
        val ttsEnabled = if (pdsObj.has("tts_enabled")) {
            pdsObj.optBoolean("tts_enabled", current.ttsEnabled)
        } else current.ttsEnabled
        val showCaptions = if (pdsObj.has("show_overlay_captions")) {
            pdsObj.optBoolean("show_overlay_captions", current.showOverlayCaptions)
        } else current.showOverlayCaptions
        val safetyMode = pdsObj.optString("safety_mode").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { SafetyMode.valueOf(raw.uppercase()) }.getOrNull()
        } ?: current.safetyMode
        val liveClipboard = if (pdsObj.has("live_clipboard_auto_sync")) {
            pdsObj.optBoolean("live_clipboard_auto_sync", current.liveClipboardAutoSync)
        } else current.liveClipboardAutoSync
        val continuity = if (pdsObj.has("conversation_continuity_enabled")) {
            pdsObj.optBoolean("conversation_continuity_enabled", current.conversationContinuityEnabled)
        } else current.conversationContinuityEnabled

        return current.copy(
            deviceName = remote.displayName.trim().ifBlank { current.deviceName },
            deviceType = MeshDeviceType.normalizeWire(remote.deviceType),
            wakeWordEnabled = wakeWordEnabled,
            wakeWordModel = wakeWordModel,
            ttsEnabled = ttsEnabled,
            showOverlayCaptions = showCaptions,
            safetyMode = safetyMode,
            liveClipboardAutoSync = liveClipboard,
            conversationContinuityEnabled = continuity
        )
    }
}

/**
 * Pure-Kotlin LWW CRDT merge rules for mesh_devices and mesh_global_config.
 * Used by JarvisRepository and directly verified in JVM unit tests.
 */
object MeshCrdtMerge {

    data class DeviceMergeResult(
        val merged: Map<String, MeshDeviceRecord>,
        val changedIds: Set<String>,
        val updatedSelfRecord: MeshDeviceRecord?
    )

    fun mergeDevices(
        localById: Map<String, MeshDeviceRecord>,
        remoteList: List<MeshDeviceRecord>,
        selfDeviceId: String = ""
    ): DeviceMergeResult {
        val result = localById.toMutableMap()
        val changed = mutableSetOf<String>()
        var selfUpdated: MeshDeviceRecord? = null

        for (remote in remoteList) {
            val id = remote.deviceId.trim()
            if (id.isBlank()) continue
            val existing = result[id]
            val shouldApply = existing == null || remote.updatedAtMs > existing.updatedAtMs
            if (shouldApply) {
                val mergedRecord = if (existing != null) {
                    remote.copy(
                        // Preserve fresher lastSeenMs / URLs when remote profile edit came from a 3rd peer
                        lastSeenMs = maxOf(remote.lastSeenMs, existing.lastSeenMs),
                        lanUrls = remote.lanUrls.ifEmpty { existing.lanUrls },
                        vpnUrls = remote.vpnUrls.ifEmpty { existing.vpnUrls },
                        capabilities = remote.capabilities.ifEmpty { existing.capabilities }
                    )
                } else remote
                result[id] = mergedRecord
                changed.add(id)
                if (selfDeviceId.isNotBlank() && id == selfDeviceId && existing != null && remote.updatedAtMs > existing.updatedAtMs) {
                    selfUpdated = mergedRecord
                } else if (selfDeviceId.isNotBlank() && id == selfDeviceId && existing == null && remote.updatedAtMs > 0L) {
                    selfUpdated = mergedRecord
                }
            }
        }
        return DeviceMergeResult(result, changed, selfUpdated)
    }

    fun shouldAdoptGlobalConfig(
        local: MeshGlobalConfigRecord?,
        remote: MeshGlobalConfigRecord
    ): Boolean {
        if (!remote.isValid()) return false
        return local == null || remote.updatedAtMs > local.updatedAtMs
    }

    data class ReminderMergeResult(
        val reminders: List<JarvisReminder>,
        val dismissedLocalIds: List<Long>
    )

    /**
     * Pure-Kotlin LWW/Dismiss-Everywhere CRDT reminder merge helper.
     * Any remote reminder with dismissedAtMs > 0 or active == false dismisses matching local active reminders.
     */
    fun mergeReminders(
        localActive: List<JarvisReminder>,
        remotePayload: JSONArray,
        nowMs: Long = System.currentTimeMillis()
    ): ReminderMergeResult {
        val byId = localActive.associateBy { it.id }.toMutableMap()
        val dismissedIds = mutableListOf<Long>()
        var nextSyntheticId = (localActive.maxOfOrNull { it.id } ?: 0L) + 1L

        for (i in 0 until remotePayload.length()) {
            val r = remotePayload.optJSONObject(i) ?: continue
            val syncUid = r.optString("sync_uid").trim()
            val deleted = r.optInt("deleted", 0) != 0 || r.optBoolean("deleted", false)
            val active = r.optInt("active", 1) != 0
            val dismissedAt = r.optLong("dismissed_at_ms", 0L)
            val triggerAt = r.optLong("trigger_at_ms", 0L)
            val title = r.optString("title").trim()
            if (title.isBlank() && syncUid.isBlank()) continue

            val existing = byId.values.firstOrNull { rem ->
                ("phone_${rem.id}" == syncUid) ||
                    (rem.title.equals(title, ignoreCase = true) && rem.triggerAtMs == triggerAt) ||
                    ((deleted || !active || dismissedAt > 0L) && title.isNotBlank() && rem.title.equals(title, ignoreCase = true))
            }
            if (deleted || !active || dismissedAt > 0L) {
                if (existing != null && existing.active) {
                    byId[existing.id] = existing.copy(
                        active = false,
                        dismissedAtMs = if (dismissedAt > 0L) dismissedAt else nowMs
                    )
                    dismissedIds.add(existing.id)
                }
                continue
            }
            if (title.isBlank() || triggerAt <= nowMs) continue
            if (existing == null) {
                val id = nextSyntheticId++
                byId[id] = JarvisReminder(
                    id = id,
                    title = title,
                    message = r.optString("message", title).trim(),
                    triggerAtMs = triggerAt,
                    repeatDaily = r.optInt("repeat_daily", 0) != 0,
                    isBriefing = r.optInt("is_briefing", 0) != 0,
                    active = true,
                    dismissedAtMs = 0L
                )
            }
        }
        return ReminderMergeResult(byId.values.toList(), dismissedIds)
    }

    data class NotesMergeResult(
        val merged: Map<String, JarvisNote>,
        val changedIds: Set<String>
    )

    /**
     * Pure-Kotlin LWW CRDT merge helper for Smart Notes (`notes` wire array).
     * Resolves conflicts strictly by Last-Write-Wins on `updated_at_ms`, preserving soft-delete
     * tombstones (`deleted = true`) so deletions propagate reliably across all mesh devices.
     */
    fun mergeNotes(
        localById: Map<String, JarvisNote>,
        remotePayload: JSONArray,
        nowMs: Long = System.currentTimeMillis()
    ): NotesMergeResult {
        val result = localById.toMutableMap()
        val changed = mutableSetOf<String>()
        for (i in 0 until remotePayload.length()) {
            val obj = remotePayload.optJSONObject(i) ?: continue
            val remote = JarvisNote.fromWireJson(obj, nowMs = nowMs) ?: continue
            val existing = result[remote.noteId]
            val shouldAdopt = existing == null || remote.updatedAtMs > existing.updatedAtMs
            if (shouldAdopt) {
                val mergedNote = if (existing != null) {
                    remote.copy(
                        createdAtMs = minOf(existing.createdAtMs, remote.createdAtMs).takeIf { it > 0L }
                            ?: remote.createdAtMs
                    )
                } else {
                    remote
                }
                result[remote.noteId] = mergedNote
                changed.add(remote.noteId)
            }
        }
        return NotesMergeResult(result, changed)
    }
}
