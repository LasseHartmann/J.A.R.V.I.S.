package com.jarvis.assistant.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.CostCurrency
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.agent.JarvisLanguageMode
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.JarvisVoiceProfile
import com.jarvis.assistant.agent.LiveVoiceModel
import com.jarvis.assistant.agent.MeshCrypto
import com.jarvis.assistant.agent.MeshDeviceType
import com.jarvis.assistant.agent.PersonaStyle
import com.jarvis.assistant.agent.SafetyMode
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.agent.VoiceprintSensitivity
import com.jarvis.assistant.agent.WakeWordModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecureSettingsStore(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<JarvisSettings> = _settings.asStateFlow()

    fun current(): JarvisSettings = _settings.value

    fun update(transform: (JarvisSettings) -> JarvisSettings) {
        val updated = transform(_settings.value)
        saveSettings(updated)
        _settings.value = updated
    }

    private fun loadSettings(): JarvisSettings {
        val provider = runCatching {
            AiProvider.valueOf(prefs.getString(KEY_PROVIDER, AiProvider.GEMINI.name) ?: AiProvider.GEMINI.name)
        }.getOrDefault(AiProvider.GEMINI)

        val safety = runCatching {
            SafetyMode.valueOf(prefs.getString(KEY_SAFETY_MODE, SafetyMode.AUTONOMOUS.name) ?: SafetyMode.AUTONOMOUS.name)
        }.getOrDefault(SafetyMode.AUTONOMOUS)

        val persona = runCatching {
            PersonaStyle.valueOf(prefs.getString(KEY_PERSONA, PersonaStyle.CLASSIC_STARK.name) ?: PersonaStyle.CLASSIC_STARK.name)
        }.getOrDefault(PersonaStyle.CLASSIC_STARK)

        val hudTheme = HudColorTheme.fromStored(prefs.getString(KEY_HUD_THEME, HudColorTheme.JARVIS_AMBER.name))

        val voiceProfile = JarvisVoiceProfile.fromStored(
            prefs.getString(KEY_VOICE_PROFILE, JarvisVoiceProfile.CHARON.name),
            fallback = JarvisVoiceProfile.CHARON
        )
        val voiceProfileEn = JarvisVoiceProfile.fromStored(
            prefs.getString(KEY_VOICE_PROFILE_EN, null),
            fallback = voiceProfile
        )
        val voiceProfileDe = JarvisVoiceProfile.fromStored(
            prefs.getString(KEY_VOICE_PROFILE_DE, null),
            fallback = voiceProfile
        )

        val languageMode = runCatching {
            JarvisLanguageMode.valueOf(
                prefs.getString(KEY_LANGUAGE_MODE, JarvisLanguageMode.BILINGUAL_EN_DE.name)
                    ?: JarvisLanguageMode.BILINGUAL_EN_DE.name
            )
        }.getOrDefault(JarvisLanguageMode.BILINGUAL_EN_DE)

        val wakeWordModel = runCatching {
            WakeWordModel.valueOf(
                prefs.getString(KEY_WAKE_WORD_MODEL, WakeWordModel.HEY_JARVIS.name)
                    ?: WakeWordModel.HEY_JARVIS.name
            )
        }.getOrDefault(WakeWordModel.HEY_JARVIS)

        val voiceprintSensitivity = runCatching {
            VoiceprintSensitivity.valueOf(
                prefs.getString(KEY_VOICEPRINT_SENSITIVITY, VoiceprintSensitivity.BALANCED.name)
                    ?: VoiceprintSensitivity.BALANCED.name
            )
        }.getOrDefault(VoiceprintSensitivity.BALANCED)

        val autoDeviceType = runCatching {
            val sw = appContext.resources.configuration.smallestScreenWidthDp
            if (sw >= 600) MeshDeviceType.TABLET.wireValue else MeshDeviceType.PHONE.wireValue
        }.getOrDefault(MeshDeviceType.PHONE.wireValue)

        val autoDeviceName = runCatching {
            Build.MODEL.orEmpty().replace(Regex("[\\r\\n\\t]+"), " ").trim().ifBlank { "Android Device" }
        }.getOrDefault("Android Device")

        var persistedBootstrap = false
        val storedDeviceId = prefs.getString(KEY_DEVICE_ID, "").orEmpty().trim()
        val deviceId = if (storedDeviceId.isNotBlank()) storedDeviceId else {
            persistedBootstrap = true
            MeshCrypto.generateDeviceId()
        }

        val storedDeviceName = prefs.getString(KEY_DEVICE_NAME, "").orEmpty().trim()
        val deviceName = if (storedDeviceName.isNotBlank()) storedDeviceName else {
            persistedBootstrap = true
            autoDeviceName
        }

        val storedDeviceType = prefs.getString(KEY_DEVICE_TYPE, "").orEmpty().trim()
        val deviceType = if (storedDeviceType.isNotBlank()) {
            MeshDeviceType.normalizeWire(storedDeviceType)
        } else {
            persistedBootstrap = true
            autoDeviceType
        }

        val storedMeshId = prefs.getString(KEY_MESH_ID, "").orEmpty().trim()
        val meshId = if (storedMeshId.isNotBlank()) storedMeshId else {
            persistedBootstrap = true
            MeshCrypto.generateMeshId()
        }

        val storedMeshSecret = decryptSecret(prefs.getString(KEY_MESH_SECRET, "") ?: "").trim()
        val meshSecret = if (storedMeshSecret.isNotBlank()) storedMeshSecret else {
            persistedBootstrap = true
            MeshCrypto.generateMeshSecret()
        }

        if (persistedBootstrap) {
            prefs.edit()
                .putString(KEY_DEVICE_ID, deviceId)
                .putString(KEY_DEVICE_NAME, deviceName)
                .putString(KEY_DEVICE_TYPE, deviceType)
                .putString(KEY_MESH_ID, meshId)
                .putString(KEY_MESH_SECRET, encryptSecret(meshSecret))
                .apply()
        }

        return JarvisSettings(
            jarvisEnabled = prefs.getBoolean(KEY_JARVIS_ENABLED, true),
            provider = provider,
            geminiApiKey = decryptSecret(prefs.getString(KEY_GEMINI_API_KEY, "") ?: ""),
            geminiModel = GeminiModel.fromApiId(prefs.getString(KEY_GEMINI_MODEL, GeminiModel.HYDROGEN.apiId)).apiId,
            thinkingLevel = ThinkingLevel.fromStored(prefs.getString(KEY_THINKING_LEVEL, ThinkingLevel.MINIMAL.apiValue)).apiValue,
            autoEscalateStrongModel = prefs.getBoolean(KEY_AUTO_ESCALATE_STRONG_MODEL, true),
            strongModel = prefs.getString(KEY_STRONG_MODEL, GeminiModel.NEON.apiId).orEmpty().trim().ifBlank { GeminiModel.NEON.apiId },
            liveVoiceModeEnabled = prefs.getBoolean(KEY_LIVE_VOICE_MODE_ENABLED, true),
            liveVoiceModel = prefs.getString(KEY_LIVE_VOICE_MODEL, LiveVoiceModel.GEMINI_4_LIVE.apiId)
                .orEmpty().trim().ifBlank { LiveVoiceModel.GEMINI_4_LIVE.apiId },
            openAiApiKey = decryptSecret(prefs.getString(KEY_OPENAI_API_KEY, "") ?: ""),
            openAiBaseUrl = prefs.getString(KEY_OPENAI_BASE_URL, AiProvider.OPENAI_COMPATIBLE.defaultBaseUrl) ?: AiProvider.OPENAI_COMPATIBLE.defaultBaseUrl,
            openAiModel = prefs.getString(KEY_OPENAI_MODEL, AiProvider.OPENAI_COMPATIBLE.defaultModel) ?: AiProvider.OPENAI_COMPATIBLE.defaultModel,
            safetyMode = safety,
            personaStyle = persona,
            hudColorTheme = hudTheme,
            userTitle = prefs.getString(KEY_USER_TITLE, "Sir") ?: "Sir",
            customSystemNotes = prefs.getString(KEY_CUSTOM_NOTES, "") ?: "",
            ttsEnabled = prefs.getBoolean(KEY_TTS_ENABLED, true),
            neuralJarvisVoice = prefs.getBoolean(KEY_NEURAL_VOICE, true),
            voiceProfile = voiceProfile,
            voiceProfileEn = voiceProfileEn,
            voiceProfileDe = voiceProfileDe,
            intercomDspEnabled = prefs.getBoolean(KEY_INTERCOM_DSP, true),
            ttsSpeechRate = prefs.getFloat(KEY_TTS_RATE, 1.03f),
            ttsPitch = prefs.getFloat(KEY_TTS_PITCH, 0.88f),
            soundEffectsEnabled = prefs.getBoolean(KEY_SFX_ENABLED, true),
            localReflexFirst = prefs.getBoolean(KEY_LOCAL_REFLEX, true),
            maxAgentSteps = prefs.getInt(KEY_MAX_STEPS, 10).coerceIn(2, 50),
            costCurrency = CostCurrency.fromCode(prefs.getString(KEY_COST_CURRENCY, CostCurrency.EUR.code)),
            continuousConversation = prefs.getBoolean(KEY_CONTINUOUS_CONV, true),
            autoDismissAfterReply = prefs.getBoolean(KEY_AUTO_DISMISS, true),
            showOverlayCaptions = prefs.getBoolean(KEY_SHOW_OVERLAY_CAPTIONS, false),
            languageMode = languageMode,
            wakeWordEnabled = prefs.getBoolean(KEY_WAKE_WORD_ENABLED, true),
            wakeWordPauseScreenOff = prefs.getBoolean(KEY_WAKE_WORD_PAUSE_SCREEN_OFF, true),
            wakeWordModel = wakeWordModel,
            voiceprintLockEnabled = prefs.getBoolean(KEY_VOICEPRINT_LOCK_ENABLED, false),
            voiceprintSensitivity = voiceprintSensitivity,
            enrolledVoiceprintsJson = decryptSecret(prefs.getString(KEY_VOICEPRINT_DATA, "") ?: ""),
            bluetoothWhisperEnabled = prefs.getBoolean(KEY_BT_WHISPER, true),
            homeAssistantUrl = prefs.getString(KEY_HA_URL, "") ?: "",
            homeAssistantToken = decryptSecret(prefs.getString(KEY_HA_TOKEN, "") ?: ""),
            pcBridgeUrl = prefs.getString(KEY_PC_BRIDGE_URL, "") ?: "",
            pcBridgeToken = decryptSecret(prefs.getString(KEY_PC_BRIDGE_TOKEN, "") ?: ""),
            alexaVoiceMonkeyToken = decryptSecret(prefs.getString(KEY_ALEXA_VM_TOKEN, "") ?: ""),
            alexaDefaultDevice = prefs.getString(KEY_ALEXA_DEFAULT_DEVICE, "") ?: "",
            alexaWebhookUrl = prefs.getString(KEY_ALEXA_WEBHOOK_URL, "") ?: "",
            deviceId = deviceId,
            deviceName = deviceName,
            deviceType = deviceType,
            meshId = meshId,
            meshSecret = meshSecret,
            liveClipboardAutoSync = prefs.getBoolean(KEY_LIVE_CLIPBOARD_AUTO_SYNC, false),
            conversationContinuityEnabled = prefs.getBoolean(KEY_CONVERSATION_CONTINUITY, true),
            notesAutoShowWindow = prefs.getBoolean(KEY_NOTES_AUTO_SHOW_WINDOW, true),
            hyperIslandEnabled = prefs.getBoolean(KEY_HYPER_ISLAND_ENABLED, true),
            hyperIslandSuppressFloatingPill = prefs.getBoolean(KEY_HYPER_ISLAND_SUPPRESS_PILL, true),
            hyperIslandReplaceOverlays = prefs.getBoolean(KEY_HYPER_ISLAND_REPLACE_OVERLAYS, true),
            jarvisBallHomeScreenOnly = prefs.getBoolean(KEY_JARVIS_BALL_HOME_ONLY, true),
            meshGlobalConfigUpdatedAtMs = prefs.getLong(KEY_MESH_GLOBAL_CONFIG_UPDATED_AT, 0L),
            priorityDevices = MeshCrypto.parsePriorityDevicesJsonString(
                prefs.getString(KEY_MESH_PRIORITY_DEVICES_JSON, "")
            ),
            googleClientId = prefs.getString(KEY_GOOGLE_CLIENT_ID, "") ?: "",
            googleClientSecret = decryptSecret(prefs.getString(KEY_GOOGLE_CLIENT_SECRET, "") ?: ""),
            googleRefreshToken = decryptSecret(prefs.getString(KEY_GOOGLE_REFRESH_TOKEN, "") ?: ""),
            googleAccountEmail = prefs.getString(KEY_GOOGLE_ACCOUNT_EMAIL, "") ?: "",
            googleNotesDriveSyncEnabled = prefs.getBoolean(KEY_GOOGLE_NOTES_DRIVE_SYNC_ENABLED, true),
            googleWorkspaceEnterpriseKeep = prefs.getBoolean(KEY_GOOGLE_WORKSPACE_ENTERPRISE_KEEP, false),
            spotifyClientId = prefs.getString(KEY_SPOTIFY_CLIENT_ID, "") ?: "",
            spotifyRefreshToken = decryptSecret(prefs.getString(KEY_SPOTIFY_REFRESH_TOKEN, "") ?: ""),
            spotifyAccountName = prefs.getString(KEY_SPOTIFY_ACCOUNT_NAME, "") ?: "",
            spotifyProductTier = prefs.getString(KEY_SPOTIFY_PRODUCT_TIER, "") ?: ""
        )
    }

    private fun saveSettings(s: JarvisSettings) {
        val safeDeviceId = s.deviceId.trim().ifBlank { MeshCrypto.generateDeviceId() }
        val safeDeviceName = s.deviceName.trim().ifBlank { "Android Device" }
        val safeDeviceType = MeshDeviceType.normalizeWire(s.deviceType)
        val safeMeshId = s.meshId.trim().ifBlank { MeshCrypto.generateMeshId() }
        val safeMeshSecret = s.meshSecret.trim().ifBlank { MeshCrypto.generateMeshSecret() }

        prefs.edit()
            .putBoolean(KEY_JARVIS_ENABLED, s.jarvisEnabled)
            .putString(KEY_PROVIDER, s.provider.name)
            .putString(KEY_GEMINI_API_KEY, encryptSecret(s.geminiApiKey.trim()))
            .putString(KEY_GEMINI_MODEL, s.geminiModel.trim().ifBlank { AiProvider.GEMINI.defaultModel })
            .putString(KEY_THINKING_LEVEL, ThinkingLevel.fromStored(s.thinkingLevel).apiValue)
            .putBoolean(KEY_AUTO_ESCALATE_STRONG_MODEL, s.autoEscalateStrongModel)
            .putString(KEY_STRONG_MODEL, s.strongModel.trim().ifBlank { GeminiModel.NEON.apiId })
            .putBoolean(KEY_LIVE_VOICE_MODE_ENABLED, s.liveVoiceModeEnabled)
            .putString(KEY_LIVE_VOICE_MODEL, s.liveVoiceModel.trim().ifBlank { LiveVoiceModel.GEMINI_4_LIVE.apiId })
            .putString(KEY_OPENAI_API_KEY, encryptSecret(s.openAiApiKey.trim()))
            .putString(KEY_OPENAI_BASE_URL, s.openAiBaseUrl.trim().ifBlank { AiProvider.OPENAI_COMPATIBLE.defaultBaseUrl })
            .putString(KEY_OPENAI_MODEL, s.openAiModel.trim().ifBlank { AiProvider.OPENAI_COMPATIBLE.defaultModel })
            .putString(KEY_SAFETY_MODE, s.safetyMode.name)
            .putString(KEY_PERSONA, s.personaStyle.name)
            .putString(KEY_HUD_THEME, s.hudColorTheme.name)
            .putString(KEY_USER_TITLE, s.userTitle.trim().ifBlank { "Sir" })
            .putString(KEY_CUSTOM_NOTES, s.customSystemNotes)
            .putBoolean(KEY_TTS_ENABLED, s.ttsEnabled)
            .putBoolean(KEY_NEURAL_VOICE, s.neuralJarvisVoice)
            .putString(KEY_VOICE_PROFILE, s.voiceProfile.name)
            .putString(KEY_VOICE_PROFILE_EN, s.voiceProfileEn.name)
            .putString(KEY_VOICE_PROFILE_DE, s.voiceProfileDe.name)
            .putBoolean(KEY_INTERCOM_DSP, s.intercomDspEnabled)
            .putFloat(KEY_TTS_RATE, s.ttsSpeechRate.coerceIn(0.6f, 1.6f))
            .putFloat(KEY_TTS_PITCH, s.ttsPitch.coerceIn(0.6f, 1.4f))
            .putBoolean(KEY_SFX_ENABLED, s.soundEffectsEnabled)
            .putBoolean(KEY_LOCAL_REFLEX, s.localReflexFirst)
            .putInt(KEY_MAX_STEPS, s.maxAgentSteps.coerceIn(2, 50))
            .putString(KEY_COST_CURRENCY, s.costCurrency.code)
            .putBoolean(KEY_CONTINUOUS_CONV, s.continuousConversation)
            .putBoolean(KEY_AUTO_DISMISS, s.autoDismissAfterReply)
            .putBoolean(KEY_SHOW_OVERLAY_CAPTIONS, s.showOverlayCaptions)
            .putString(KEY_LANGUAGE_MODE, s.languageMode.name)
            .putBoolean(KEY_WAKE_WORD_ENABLED, s.wakeWordEnabled)
            .putBoolean(KEY_WAKE_WORD_PAUSE_SCREEN_OFF, s.wakeWordPauseScreenOff)
            .putString(KEY_WAKE_WORD_MODEL, s.wakeWordModel.name)
            .putBoolean(KEY_VOICEPRINT_LOCK_ENABLED, s.voiceprintLockEnabled)
            .putString(KEY_VOICEPRINT_SENSITIVITY, s.voiceprintSensitivity.name)
            .putString(KEY_VOICEPRINT_DATA, encryptSecret(s.enrolledVoiceprintsJson))
            .putBoolean(KEY_BT_WHISPER, s.bluetoothWhisperEnabled)
            .putString(KEY_HA_URL, s.homeAssistantUrl.trim())
            .putString(KEY_HA_TOKEN, encryptSecret(s.homeAssistantToken.trim()))
            .putString(KEY_PC_BRIDGE_URL, s.pcBridgeUrl.trim())
            .putString(KEY_PC_BRIDGE_TOKEN, encryptSecret(s.pcBridgeToken.trim()))
            .putString(KEY_ALEXA_VM_TOKEN, encryptSecret(s.alexaVoiceMonkeyToken.trim()))
            .putString(KEY_ALEXA_DEFAULT_DEVICE, s.alexaDefaultDevice.trim())
            .putString(KEY_ALEXA_WEBHOOK_URL, s.alexaWebhookUrl.trim())
            .putString(KEY_DEVICE_ID, safeDeviceId)
            .putString(KEY_DEVICE_NAME, safeDeviceName)
            .putString(KEY_DEVICE_TYPE, safeDeviceType)
            .putString(KEY_MESH_ID, safeMeshId)
            .putString(KEY_MESH_SECRET, encryptSecret(safeMeshSecret))
            .putBoolean(KEY_LIVE_CLIPBOARD_AUTO_SYNC, s.liveClipboardAutoSync)
            .putBoolean(KEY_CONVERSATION_CONTINUITY, s.conversationContinuityEnabled)
            .putBoolean(KEY_NOTES_AUTO_SHOW_WINDOW, s.notesAutoShowWindow)
            .putBoolean(KEY_HYPER_ISLAND_ENABLED, s.hyperIslandEnabled)
            .putBoolean(KEY_HYPER_ISLAND_SUPPRESS_PILL, s.hyperIslandSuppressFloatingPill)
            .putBoolean(KEY_HYPER_ISLAND_REPLACE_OVERLAYS, s.hyperIslandReplaceOverlays)
            .putBoolean(KEY_JARVIS_BALL_HOME_ONLY, s.jarvisBallHomeScreenOnly)
            .putLong(KEY_MESH_GLOBAL_CONFIG_UPDATED_AT, s.meshGlobalConfigUpdatedAtMs)
            .putString(KEY_MESH_PRIORITY_DEVICES_JSON, MeshCrypto.priorityDevicesToJson(s.priorityDevices).toString())
            .putString(KEY_GOOGLE_CLIENT_ID, s.googleClientId.trim())
            .putString(KEY_GOOGLE_CLIENT_SECRET, encryptSecret(s.googleClientSecret.trim()))
            .putString(KEY_GOOGLE_REFRESH_TOKEN, encryptSecret(s.googleRefreshToken.trim()))
            .putString(KEY_GOOGLE_ACCOUNT_EMAIL, s.googleAccountEmail.trim())
            .putBoolean(KEY_GOOGLE_NOTES_DRIVE_SYNC_ENABLED, s.googleNotesDriveSyncEnabled)
            .putBoolean(KEY_GOOGLE_WORKSPACE_ENTERPRISE_KEEP, s.googleWorkspaceEnterpriseKeep)
            .putString(KEY_SPOTIFY_CLIENT_ID, s.spotifyClientId.trim())
            .putString(KEY_SPOTIFY_REFRESH_TOKEN, encryptSecret(s.spotifyRefreshToken.trim()))
            .putString(KEY_SPOTIFY_ACCOUNT_NAME, s.spotifyAccountName.trim())
            .putString(KEY_SPOTIFY_PRODUCT_TIER, s.spotifyProductTier.trim())
            .apply()
    }

    private fun getOrCreateKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        generator.generateKey()
    }.getOrNull()

    private fun encryptSecret(plain: String): String {
        if (plain.isEmpty()) return ""
        val key = getOrCreateKey() ?: return PLAIN_PREFIX + Base64.encodeToString(plain.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val cipherBytes = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
            val combined = ByteArray(1 + iv.size + cipherBytes.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(cipherBytes, 0, combined, 1 + iv.size, cipherBytes.size)
            ENC_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
        }.getOrElse {
            PLAIN_PREFIX + Base64.encodeToString(plain.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        }
    }

    private fun decryptSecret(stored: String): String {
        if (stored.isEmpty()) return ""
        if (stored.startsWith(PLAIN_PREFIX)) {
            return runCatching {
                String(Base64.decode(stored.removePrefix(PLAIN_PREFIX), Base64.NO_WRAP), StandardCharsets.UTF_8)
            }.getOrDefault("")
        }
        if (!stored.startsWith(ENC_PREFIX)) return stored
        val key = getOrCreateKey() ?: return ""
        return runCatching {
            val combined = Base64.decode(stored.removePrefix(ENC_PREFIX), Base64.NO_WRAP)
            val ivLen = combined[0].toInt() and 0xFF
            val iv = combined.copyOfRange(1, 1 + ivLen)
            val cipherBytes = combined.copyOfRange(1 + ivLen, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
        }.getOrDefault("")
    }

    companion object {
        private const val PREFS_NAME = "jarvis_secure_settings"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "jarvis_stark_aes_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val ENC_PREFIX = "enc_v1:"
        private const val PLAIN_PREFIX = "b64_v1:"

        const val KEY_JARVIS_ENABLED = "jarvis_enabled"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_THINKING_LEVEL = "thinking_level"
        private const val KEY_AUTO_ESCALATE_STRONG_MODEL = "auto_escalate_strong_model"
        private const val KEY_STRONG_MODEL = "strong_model"
        private const val KEY_LIVE_VOICE_MODE_ENABLED = "live_voice_mode_enabled"
        private const val KEY_LIVE_VOICE_MODEL = "live_voice_model"
        private const val KEY_OPENAI_API_KEY = "openai_api_key"
        private const val KEY_OPENAI_BASE_URL = "openai_base_url"
        private const val KEY_OPENAI_MODEL = "openai_model"
        private const val KEY_SAFETY_MODE = "safety_mode"
        private const val KEY_PERSONA = "persona_style"
        private const val KEY_HUD_THEME = "hud_color_theme"
        private const val KEY_USER_TITLE = "user_title"
        private const val KEY_CUSTOM_NOTES = "custom_system_notes"
        private const val KEY_TTS_ENABLED = "tts_enabled"
        private const val KEY_NEURAL_VOICE = "neural_jarvis_voice"
        private const val KEY_VOICE_PROFILE = "jarvis_voice_profile"
        private const val KEY_VOICE_PROFILE_EN = "jarvis_voice_profile_en"
        private const val KEY_VOICE_PROFILE_DE = "jarvis_voice_profile_de"
        private const val KEY_INTERCOM_DSP = "intercom_dsp_enabled"
        private const val KEY_TTS_RATE = "tts_rate"
        private const val KEY_TTS_PITCH = "tts_pitch"
        private const val KEY_SFX_ENABLED = "sfx_enabled"
        private const val KEY_LOCAL_REFLEX = "local_reflex_first"
        private const val KEY_MAX_STEPS = "max_agent_steps"
        private const val KEY_COST_CURRENCY = "cost_currency"
        private const val KEY_CONTINUOUS_CONV = "continuous_conversation"
        private const val KEY_AUTO_DISMISS = "auto_dismiss_after_reply"
        private const val KEY_SHOW_OVERLAY_CAPTIONS = "show_overlay_captions"
        private const val KEY_LANGUAGE_MODE = "language_mode"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        private const val KEY_WAKE_WORD_PAUSE_SCREEN_OFF = "wake_word_pause_screen_off"
        private const val KEY_WAKE_WORD_MODEL = "wake_word_model"
        private const val KEY_VOICEPRINT_LOCK_ENABLED = "voiceprint_lock_enabled"
        private const val KEY_VOICEPRINT_SENSITIVITY = "voiceprint_sensitivity"
        private const val KEY_VOICEPRINT_DATA = "voiceprint_data"
        private const val KEY_BT_WHISPER = "bluetooth_whisper_enabled"
        private const val KEY_HA_URL = "home_assistant_url"
        private const val KEY_HA_TOKEN = "home_assistant_token"
        private const val KEY_PC_BRIDGE_URL = "pc_bridge_url"
        private const val KEY_PC_BRIDGE_TOKEN = "pc_bridge_token"
        private const val KEY_ALEXA_VM_TOKEN = "alexa_vm_token"
        private const val KEY_ALEXA_DEFAULT_DEVICE = "alexa_default_device"
        private const val KEY_ALEXA_WEBHOOK_URL = "alexa_webhook_url"
        private const val KEY_DEVICE_ID = "mesh_device_id"
        private const val KEY_DEVICE_NAME = "mesh_device_name"
        private const val KEY_DEVICE_TYPE = "mesh_device_type"
        private const val KEY_MESH_ID = "mesh_id"
        private const val KEY_MESH_SECRET = "mesh_secret"
        private const val KEY_LIVE_CLIPBOARD_AUTO_SYNC = "live_clipboard_auto_sync"
        private const val KEY_CONVERSATION_CONTINUITY = "conversation_continuity_enabled"
        private const val KEY_NOTES_AUTO_SHOW_WINDOW = "notes_auto_show_window"
        const val KEY_HYPER_ISLAND_ENABLED = "hyper_island_enabled"
        const val KEY_HYPER_ISLAND_SUPPRESS_PILL = "hyper_island_suppress_floating_pill"
        const val KEY_HYPER_ISLAND_REPLACE_OVERLAYS = "hyper_island_replace_overlays"
        const val KEY_JARVIS_BALL_HOME_ONLY = "jarvis_ball_home_screen_only"
        private const val KEY_MESH_GLOBAL_CONFIG_UPDATED_AT = "mesh_global_config_updated_at_ms"
        private const val KEY_MESH_PRIORITY_DEVICES_JSON = "mesh_priority_devices_json"
        private const val KEY_GOOGLE_CLIENT_ID = "google_client_id"
        private const val KEY_GOOGLE_CLIENT_SECRET = "google_client_secret"
        private const val KEY_GOOGLE_REFRESH_TOKEN = "google_refresh_token"
        private const val KEY_GOOGLE_ACCOUNT_EMAIL = "google_account_email"
        private const val KEY_GOOGLE_NOTES_DRIVE_SYNC_ENABLED = "google_notes_drive_sync_enabled"
        private const val KEY_GOOGLE_WORKSPACE_ENTERPRISE_KEEP = "google_workspace_enterprise_keep"
        private const val KEY_SPOTIFY_CLIENT_ID = "spotify_client_id"
        private const val KEY_SPOTIFY_REFRESH_TOKEN = "spotify_refresh_token"
        private const val KEY_SPOTIFY_ACCOUNT_NAME = "spotify_account_name"
        private const val KEY_SPOTIFY_PRODUCT_TIER = "spotify_product_tier"
    }
}
