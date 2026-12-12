package com.jarvis.assistant

import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.MeshCrypto
import com.jarvis.assistant.agent.MeshDeviceRecord
import com.jarvis.assistant.agent.MeshPerDeviceSettings
import com.jarvis.assistant.assist.ImageCanvasManager
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.assist.WebAppWindowManager
import com.jarvis.assistant.data.SecureSettingsStore
import com.jarvis.assistant.device.DeviceTelemetry
import com.jarvis.assistant.widget.JarvisHudWidgetProvider
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MasterPowerV621Test {

    @Test
    fun jarvisEnabledDefaultsToTrueAndIsStrictlyDeviceLocal() {
        val defaults = JarvisSettings()
        assertTrue("jarvisEnabled must default to true", defaults.jarvisEnabled)
        assertEquals("jarvis_enabled", SecureSettingsStore.KEY_JARVIS_ENABLED)

        // Turning off one device must NOT appear in global mesh config plaintext or diff
        val secret = MeshCrypto.generateMeshSecret()
        val enabledSettings = JarvisSettings(
            jarvisEnabled = true,
            userTitle = "Commander",
            meshSecret = secret
        )
        val disabledSettings = enabledSettings.copy(jarvisEnabled = false)

        val globalPlaintext = MeshCrypto.buildGlobalConfigPlaintext(disabledSettings)
        assertFalse("jarvis_enabled must NOT be in MeshGlobalConfig", globalPlaintext.has("jarvis_enabled"))
        assertFalse("jarvisEnabled must NOT be in MeshGlobalConfig", globalPlaintext.has("jarvisEnabled"))
        assertFalse(
            "Toggling jarvisEnabled must NOT trigger a global mesh config diff",
            MeshCrypto.hasGlobalConfigDifference(enabledSettings, disabledSettings)
        )

        // Applying a remote global mesh config must preserve local jarvisEnabled = false
        val encryptedFromPeer = MeshCrypto.encryptGlobalConfig(
            enabledSettings.copy(userTitle = "Captain"),
            updatedAtMs = 1_765_000_000_000L
        )
        assertNotNull(encryptedFromPeer)
        val decrypted = MeshCrypto.decryptAesGcm(secret, encryptedFromPeer!!.iv, encryptedFromPeer.ciphertext)
        assertNotNull(decrypted)

        val afterGlobalSync = MeshCrypto.applyGlobalConfigPlaintext(
            current = disabledSettings,
            plaintext = decrypted!!,
            updatedAtMs = encryptedFromPeer.updatedAtMs
        )
        assertEquals("Captain", afterGlobalSync.userTitle)
        assertFalse(
            "Remote global config sync must NEVER re-enable a locally powered-off device",
            afterGlobalSync.jarvisEnabled
        )

        // Per-device mesh sync must also keep jarvisEnabled strictly device-local
        val pdsJson = MeshPerDeviceSettings.fromSettings(disabledSettings).toJson()
        assertFalse("jarvis_enabled must NOT be in MeshPerDeviceSettings", pdsJson.has("jarvis_enabled"))
        assertFalse(
            "Toggling jarvisEnabled must NOT trigger per-device mesh sync diff",
            MeshCrypto.hasPerDeviceSettingsDifference(enabledSettings, disabledSettings)
        )
        val afterSelfRecordUpdate = MeshCrypto.applyRemoteSelfDeviceUpdate(
            current = disabledSettings,
            remote = MeshDeviceRecord(
                deviceId = "dev_self",
                displayName = "Phone",
                perDeviceSettingsJson = JSONObject().put("wake_word_enabled", true).toString()
            )
        )
        assertFalse(
            "Remote self-device profile update must preserve local jarvisEnabled = false",
            afterSelfRecordUpdate.jarvisEnabled
        )
    }

    @Test
    fun widgetFormattingAndVisualOverlayDismissAllReflectPowerState() {
        val telemetry = DeviceTelemetry(batteryPercent = 82, isCharging = false, networkLabel = "Wi-Fi")

        val offSettings = JarvisSettings(jarvisEnabled = false, wakeWordEnabled = true)
        assertEquals("OFF · Standby", JarvisHudWidgetProvider.formatStatusBadge(offSettings, telemetry))
        assertEquals("Powered off · Tap to open settings", JarvisHudWidgetProvider.formatWakeLine(offSettings))

        val onSettings = JarvisSettings(jarvisEnabled = true, wakeWordEnabled = true)
        assertTrue(JarvisHudWidgetProvider.formatStatusBadge(onSettings, telemetry).startsWith("82%"))
        assertTrue(JarvisHudWidgetProvider.formatWakeLine(onSettings).contains("Hey Jarvis"))

        // Visual overlay manager dismissAll() works cleanly without throwing
        val overlayMgr = JarvisVisualOverlayManager(settingsStore = null)
        assertEquals(0, overlayMgr.dismissAll())

        // Image canvas & web app managers close() cleanly when idle
        val canvasMgr = ImageCanvasManager(workerDispatcher = Dispatchers.Unconfined)
        assertFalse(canvasMgr.close())

        val webAppMgr = WebAppWindowManager(uiDispatcher = Dispatchers.Unconfined)
        assertFalse(webAppMgr.close())
    }

    @Test
    fun masterPowerWiringHooksUiAndVersion621Build42Verified() {
        val settingsStoreSrc = File("src/main/java/com/jarvis/assistant/data/SecureSettingsStore.kt").readText()
        val appSrc = File("src/main/java/com/jarvis/assistant/JarvisApplication.kt").readText()
        val vmSrc = File("src/main/java/com/jarvis/assistant/ui/viewmodel/SettingsViewModel.kt").readText()
        val wakeSrc = File("src/main/java/com/jarvis/assistant/services/JarvisWakeWordService.kt").readText()
        val tileSrc = File("src/main/java/com/jarvis/assistant/services/JarvisTileService.kt").readText()
        val assistActSrc = File("src/main/java/com/jarvis/assistant/assist/JarvisAssistActivity.kt").readText()
        val voiceSessSrc = File("src/main/java/com/jarvis/assistant/services/JarvisVoiceInteractionSessionService.kt").readText()
        val screenSrc = File("src/main/java/com/jarvis/assistant/ui/screens/JarvisSettingsScreen.kt").readText()
        val mainActSrc = File("src/main/java/com/jarvis/assistant/MainActivity.kt").readText()
        val gradleSrc = File("build.gradle.kts").readText()

        // 1. Persistence in SecureSettingsStore
        assertTrue(settingsStoreSrc.contains("const val KEY_JARVIS_ENABLED = \"jarvis_enabled\""))
        assertTrue(settingsStoreSrc.contains("prefs.getBoolean(KEY_JARVIS_ENABLED, true)"))
        assertTrue(settingsStoreSrc.contains(".putBoolean(KEY_JARVIS_ENABLED, s.jarvisEnabled)"))

        // 2. Application & ViewModel shutdown/restore helpers
        assertTrue(appSrc.contains("fun setJarvisEnabled(enabled: Boolean)"))
        assertTrue(appSrc.contains("JarvisWakeWordService.stop(appContext)"))
        assertTrue(appSrc.contains("taskCoordinator.cancelAllForPowerOff()"))
        assertTrue(appSrc.contains("visualOverlayManager.dismissAll()"))
        assertTrue(appSrc.contains("imageCanvasManager.close()"))
        assertTrue(appSrc.contains("webAppWindowManager.close()"))
        assertTrue(appSrc.contains("notesManager.closeWindow()"))
        assertTrue(vmSrc.contains("fun setJarvisEnabled(enabled: Boolean)"))

        // 3. Service & entry-point guards
        assertTrue(wakeSrc.contains("fun stop(context: Context)"))
        assertTrue(wakeSrc.contains("settings.jarvisEnabled && settings.wakeWordEnabled"))
        assertTrue(wakeSrc.contains("!currentSettings.jarvisEnabled"))
        assertTrue(tileSrc.contains("subtitle = \"OFF\""))
        assertTrue(assistActSrc.contains("!container.settingsStore.current().jarvisEnabled"))
        assertTrue(voiceSessSrc.contains("!app.container.settingsStore.current().jarvisEnabled"))

        // 4. Prominent Master Power Switch UI in JarvisSettingsScreen & MainActivity wiring
        assertTrue(screenSrc.contains("J.A.R.V.I.S. Power"))
        assertTrue(screenSrc.contains("ON — Active"))
        assertTrue(screenSrc.contains("OFF — Standby (Mic & Overlays Stopped)"))
        assertTrue(mainActSrc.contains("onSetJarvisEnabled = viewModel::setJarvisEnabled"))

        // 5. Version 6.8.3 / build 52
        assertTrue(gradleSrc.contains("\"6.11.0\""))
        assertTrue(gradleSrc.contains("?: 57"))
    }
}
