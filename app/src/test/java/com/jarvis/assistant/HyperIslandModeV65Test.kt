package com.jarvis.assistant

import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.JarvisState
import com.jarvis.assistant.assist.HyperIslandPayloadBuilder
import com.jarvis.assistant.assist.HyperIslandPhase
import com.jarvis.assistant.assist.HyperIslandStateResolver
import com.jarvis.assistant.assist.MinimizedWindowKind
import com.jarvis.assistant.device.DeviceSetupHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HyperIslandModeV65Test {

    @Test
    fun homeScreenClassifierMatchesLaunchersAndRejectsAppsSettingsAndLockScreen() {
        val launchers = setOf("com.miui.home", "bitpit.launcher")

        assertTrue(DeviceSetupHelper.isHomeScreenPackage("com.miui.home", launchers, isKeyguardLocked = false))
        assertTrue(DeviceSetupHelper.isHomeScreenPackage("bitpit.launcher", launchers, isKeyguardLocked = false))

        // Lock screen must never count as Home screen
        assertFalse(DeviceSetupHelper.isHomeScreenPackage("com.miui.home", launchers, isKeyguardLocked = true))
        // Normal apps, Settings FallbackHome, and empty package must return false
        assertFalse(DeviceSetupHelper.isHomeScreenPackage("com.android.chrome", launchers, isKeyguardLocked = false))
        assertFalse(DeviceSetupHelper.isHomeScreenPackage("com.android.settings", launchers, isKeyguardLocked = false))
        assertFalse(DeviceSetupHelper.isHomeScreenPackage("", launchers, isKeyguardLocked = false))
    }

    @Test
    fun jarvisBallPolicyRestrictsBallStrictlyToHomeScreenWhenHyperIslandIsPrimary() {
        // HyperIsland active + Home-only enabled: ball ONLY on Home screen!
        assertTrue(
            HyperIslandStateResolver.shouldShowJarvisBall(
                jarvisBallHomeScreenOnly = true,
                isHyperIslandPrimary = true,
                isOnHomeScreen = true
            )
        )
        assertFalse(
            HyperIslandStateResolver.shouldShowJarvisBall(
                jarvisBallHomeScreenOnly = true,
                isHyperIslandPrimary = true,
                isOnHomeScreen = false
            )
        )

        // Fallback when HyperIsland isn't ready (e.g., non-island phone or toggled off)
        assertTrue(
            HyperIslandStateResolver.shouldShowJarvisBall(
                jarvisBallHomeScreenOnly = true,
                isHyperIslandPrimary = false,
                isOnHomeScreen = false
            )
        )

        // Explicit user override to allow ball everywhere
        assertTrue(
            HyperIslandStateResolver.shouldShowJarvisBall(
                jarvisBallHomeScreenOnly = false,
                isHyperIslandPrimary = true,
                isOnHomeScreen = false
            )
        )
    }

    @Test
    fun resolverStreamsLiveTranscriptsReplyPreviewsAndLiveVoiceStatesToHyperIsland() {
        val listening = HyperIslandStateResolver.resolve(
            jarvisEnabled = true,
            hyperIslandEnabled = true,
            theme = HudColorTheme.ARC_FROST,
            orchestratorState = JarvisState.IDLE,
            statusDetail = "",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = true,
            liveVoiceState = JarvisState.LISTENING,
            liveUserTranscript = "Set a 5 minute timer"
        )
        assertTrue(listening.active)
        assertEquals(HyperIslandPhase.LISTENING, listening.phase)
        assertEquals("Set a 5 minute timer", listening.subtitle)
        assertEquals("Listen", listening.shortChipText)
        assertTrue(listening.shouldFloatInitially)

        // Suppress initial float when Home-screen ball is already visible
        val listeningWithHomeBall = HyperIslandStateResolver.resolve(
            jarvisEnabled = true,
            hyperIslandEnabled = true,
            theme = HudColorTheme.ARC_FROST,
            orchestratorState = JarvisState.IDLE,
            statusDetail = "",
            isListening = true,
            isSpeakingHeadless = false,
            isAnyTaskRunning = true,
            suppressInitialFloat = true
        )
        assertTrue(listeningWithHomeBall.active)
        assertFalse(listeningWithHomeBall.shouldFloatInitially)

        val speaking = HyperIslandStateResolver.resolve(
            jarvisEnabled = true,
            hyperIslandEnabled = true,
            theme = HudColorTheme.JARVIS_AMBER,
            orchestratorState = JarvisState.IDLE,
            statusDetail = "",
            isListening = false,
            isSpeakingHeadless = true,
            isAnyTaskRunning = false,
            liveReplyPreview = "Timer set for 5 minutes, Sir."
        )
        assertTrue(speaking.active)
        assertEquals(HyperIslandPhase.SPEAKING, speaking.phase)
        assertEquals("Timer set for 5 minutes, Sir.", speaking.subtitle)
        assertEquals("Speak", speaking.shortChipText)
    }

    @Test
    fun resolverAndPayloadSupportActiveScreenOverlaysWithUndoAndClearActions() {
        val overlaySnap = HyperIslandStateResolver.resolve(
            jarvisEnabled = true,
            hyperIslandEnabled = true,
            theme = HudColorTheme.JARVIS_AMBER,
            orchestratorState = JarvisState.IDLE,
            statusDetail = "",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = false,
            hyperIslandReplaceOverlays = true,
            activeOverlayCount = 1,
            activeOverlayTitle = "Top Hat Sketch",
            activeOverlayMode = "Marker",
            canUndoOverlay = true
        )
        assertTrue(overlaySnap.active)
        assertEquals(HyperIslandPhase.OVERLAY_ACTIVE, overlaySnap.phase)
        assertEquals("Marker", overlaySnap.shortChipText)
        assertTrue(overlaySnap.showOverlayActions)
        assertTrue(overlaySnap.canUndoOverlay)

        val json = HyperIslandPayloadBuilder.buildFocusParamJson(overlaySnap, floatIsland = false)
        val buttons = json.getJSONObject("param_v2").getJSONArray("textButton")
        assertEquals(2, buttons.length())
        assertEquals("Undo", buttons.getJSONObject(0).getString("actionTitle"))
        assertEquals(HyperIslandPayloadBuilder.ACTION_KEY_UNDO, buttons.getJSONObject(0).getString("action"))
        assertEquals("Clear", buttons.getJSONObject(1).getString("actionTitle"))
        assertEquals(HyperIslandPayloadBuilder.ACTION_KEY_CLEAR, buttons.getJSONObject(1).getString("action"))

        // Without undo capability -> only Clear button
        val clearOnlySnap = overlaySnap.copy(canUndoOverlay = false)
        val clearOnlyButtons = HyperIslandPayloadBuilder.buildFocusParamJson(clearOnlySnap)
            .getJSONObject("param_v2").getJSONArray("textButton")
        assertEquals(1, clearOnlyButtons.length())
        assertEquals("Clear", clearOnlyButtons.getJSONObject(0).getString("actionTitle"))
    }

    @Test
    fun resolverAndPayloadSupportMinimizedFloatingWindowsWithRestoreAndCloseActions() {
        val minSnap = HyperIslandStateResolver.resolve(
            jarvisEnabled = true,
            hyperIslandEnabled = true,
            theme = HudColorTheme.ARC_FROST,
            orchestratorState = JarvisState.IDLE,
            statusDetail = "",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = false,
            hyperIslandReplaceOverlays = true,
            minimizedWindowKind = MinimizedWindowKind.WEB_APP,
            minimizedWindowTitle = "Stopwatch"
        )
        assertTrue(minSnap.active)
        assertEquals(HyperIslandPhase.MINIMIZED_WINDOW, minSnap.phase)
        assertEquals("App", minSnap.shortChipText)
        assertEquals(MinimizedWindowKind.WEB_APP, minSnap.minimizedWindowKind)
        assertTrue(minSnap.showWindowActions)
        assertTrue(minSnap.subtitle.contains("Stopwatch"))

        val buttons = HyperIslandPayloadBuilder.buildFocusParamJson(minSnap)
            .getJSONObject("param_v2").getJSONArray("textButton")
        assertEquals(2, buttons.length())
        assertEquals("Restore", buttons.getJSONObject(0).getString("actionTitle"))
        assertEquals(HyperIslandPayloadBuilder.ACTION_KEY_RESTORE, buttons.getJSONObject(0).getString("action"))
        assertEquals("Close", buttons.getJSONObject(1).getString("actionTitle"))
        assertEquals(HyperIslandPayloadBuilder.ACTION_KEY_CLOSE, buttons.getJSONObject(1).getString("action"))
    }

    @Test
    fun settingsDefaultsAndEndToEndWiringForHyperIslandFirstUiAreInPlace() {
        val defaults = JarvisSettings()
        assertTrue(defaults.hyperIslandEnabled)
        assertTrue(defaults.hyperIslandReplaceOverlays)
        assertTrue(defaults.jarvisBallHomeScreenOnly)

        val voiceSvc = File("src/main/java/com/jarvis/assistant/services/JarvisVoiceInteractionService.kt").readText()
        assertTrue(voiceSvc.contains("shouldShowJarvisBall"))
        assertTrue(voiceSvc.contains("startHeadlessVoiceSession"))

        val sessionSvc = File("src/main/java/com/jarvis/assistant/services/JarvisVoiceInteractionSessionService.kt").readText()
        assertTrue(sessionSvc.contains("shouldShowJarvisBall"))
        assertTrue(sessionSvc.contains("startHeadlessVoiceSession"))

        val assistAct = File("src/main/java/com/jarvis/assistant/assist/JarvisAssistActivity.kt").readText()
        assertTrue(assistAct.contains("shouldShowJarvisBall"))
        assertTrue(assistAct.contains("startHeadlessVoiceSession"))

        val appSrc = File("src/main/java/com/jarvis/assistant/JarvisApplication.kt").readText()
        assertTrue(appSrc.contains("visualOverlayManager.bindHyperIslandPrimary"))
        assertTrue(appSrc.contains("imageCanvasManager.bindHyperIslandPrimary"))
        assertTrue(appSrc.contains("webAppWindowManager.bindHyperIslandPrimary"))
        assertTrue(appSrc.contains("notesManager.bindHyperIslandPrimary"))

        val gradleSrc = File("build.gradle.kts").readText()
        assertTrue(gradleSrc.contains("\"6.10.0\""))
        assertTrue(gradleSrc.contains("?: 56"))
    }
}
