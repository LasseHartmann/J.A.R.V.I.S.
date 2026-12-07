package com.jarvis.assistant

import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.JarvisState
import com.jarvis.assistant.agent.PendingConfirmation
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.ToolCall
import com.jarvis.assistant.assist.AmbientPillStateResolver
import com.jarvis.assistant.assist.HyperIslandPayloadBuilder
import com.jarvis.assistant.assist.HyperIslandPhase
import com.jarvis.assistant.assist.HyperIslandSnapshot
import com.jarvis.assistant.assist.HyperIslandStateResolver
import com.jarvis.assistant.assist.RemoteConfirmationBanner
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HyperIslandV64Test {

    @Test
    fun resolverReturnsInactiveWhenPoweredOffOrIslandDisabled() {
        val powerOff = HyperIslandStateResolver.resolve(
            jarvisEnabled = false,
            hyperIslandEnabled = true,
            theme = HudColorTheme.JARVIS_AMBER,
            orchestratorState = JarvisState.EXECUTING,
            statusDetail = "draw_on_screen",
            isListening = true,
            isSpeakingHeadless = true,
            isAnyTaskRunning = true,
            streamingDrawStatus = "drawing"
        )
        assertFalse(powerOff.active)
        assertEquals(HyperIslandPhase.IDLE, powerOff.phase)

        val islandOff = HyperIslandStateResolver.resolve(
            jarvisEnabled = true,
            hyperIslandEnabled = false,
            theme = HudColorTheme.JARVIS_AMBER,
            orchestratorState = JarvisState.THINKING,
            statusDetail = "Analyzing",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = true
        )
        assertFalse(islandOff.active)
    }

    @Test
    fun resolverMapsStreamingDrawingPhasesWithProgressAndShortChips() {
        val scan = HyperIslandStateResolver.resolve(
            jarvisEnabled = true,
            hyperIslandEnabled = true,
            theme = HudColorTheme.ARC_FROST,
            orchestratorState = JarvisState.EXECUTING,
            statusDetail = "draw_on_screen",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = true,
            streamingDrawStatus = "scanning",
            streamingDrawTitle = "Top Hat"
        )
        assertTrue(scan.active)
        assertEquals(HyperIslandPhase.DRAWING_SCANNING, scan.phase)
        assertEquals(25, scan.progressPercent)
        assertEquals("Scan", scan.shortChipText)
        assertTrue(scan.shortChipText.length <= HyperIslandStateResolver.MAX_SHORT_CRITICAL_CHARS)
        assertTrue(scan.shouldFloatInitially)

        val draw = HyperIslandStateResolver.resolve(
            jarvisEnabled = true,
            hyperIslandEnabled = true,
            theme = HudColorTheme.JARVIS_AMBER,
            orchestratorState = JarvisState.EXECUTING,
            statusDetail = "draw_on_screen",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = true,
            streamingDrawStatus = "drawing",
            streamingDrawTitle = "Top Hat"
        )
        assertEquals(HyperIslandPhase.DRAWING_STREAMING, draw.phase)
        assertEquals(65, draw.progressPercent)
        assertEquals("Draw", draw.shortChipText)
        assertFalse(draw.shouldFloatInitially)

        val refine = HyperIslandStateResolver.resolve(
            jarvisEnabled = true,
            hyperIslandEnabled = true,
            theme = HudColorTheme.JARVIS_AMBER,
            orchestratorState = JarvisState.IDLE,
            statusDetail = "",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = false,
            streamingDrawStatus = "refining",
            streamingDrawTitle = "Top Hat"
        )
        assertTrue(refine.active)
        assertEquals(HyperIslandPhase.DRAWING_REFINING, refine.phase)
        assertEquals(90, refine.progressPercent)
        assertEquals("Refine", refine.shortChipText)
        assertEquals(HyperIslandStateResolver.REFINE_HEX, refine.accentHex)
    }

    @Test
    fun resolverPrioritizesLocalAndRemoteConfirmationsWithApproveDenyActions() {
        val localPending = PendingConfirmation(
            id = "c1",
            toolCall = ToolCall("tc1", "send_sms", JSONObject()),
            riskLevel = RiskLevel.SENSITIVE,
            title = "Send SMS",
            detail = "Send message to Alex",
            reason = "Outbound communication"
        )
        val localSnap = HyperIslandStateResolver.resolve(
            jarvisEnabled = true,
            hyperIslandEnabled = true,
            theme = HudColorTheme.JARVIS_AMBER,
            orchestratorState = JarvisState.AWAITING_AUTH,
            statusDetail = "Awaiting auth",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = true,
            pendingConfirmation = localPending
        )
        assertTrue(localSnap.active)
        assertEquals(HyperIslandPhase.AWAITING_AUTH, localSnap.phase)
        assertTrue(localSnap.showConfirmActions)
        assertFalse(localSnap.showStopAction)
        assertEquals("Confirm", localSnap.shortChipText)
        assertEquals(HyperIslandStateResolver.ALERT_HEX, localSnap.accentHex)

        val remoteBanner = RemoteConfirmationBanner(
            confirmId = "rc1",
            fromDeviceId = "pc-1",
            fromDeviceName = "Workstation",
            toolName = "run_shell",
            summary = "Run cleanup script",
            twoPhase = true
        )
        val remoteSnap = HyperIslandStateResolver.resolve(
            jarvisEnabled = true,
            hyperIslandEnabled = true,
            theme = HudColorTheme.JARVIS_AMBER,
            orchestratorState = JarvisState.IDLE,
            statusDetail = "",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = false,
            remoteConfirmBanner = remoteBanner
        )
        assertTrue(remoteSnap.active)
        assertEquals(HyperIslandPhase.AWAITING_AUTH, remoteSnap.phase)
        assertTrue(remoteSnap.showConfirmActions)
        assertTrue(remoteSnap.subtitle.contains("Run cleanup script"))
    }

    @Test
    fun resolverComputesStepProgressAndClampsShortChipText() {
        val stepSnap = HyperIslandStateResolver.resolve(
            jarvisEnabled = true,
            hyperIslandEnabled = true,
            theme = HudColorTheme.JARVIS_AMBER,
            orchestratorState = JarvisState.EXECUTING,
            statusDetail = "locate_and_tap",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = true,
            completedStepCount = 3,
            maxAgentSteps = 10
        )
        assertTrue(stepSnap.active)
        assertEquals(HyperIslandPhase.EXECUTING, stepSnap.phase)
        assertEquals("Step 4", stepSnap.shortChipText)
        assertNotNull(stepSnap.progressPercent)
        assertTrue(stepSnap.progressPercent!! in 20..95)
        assertFalse(stepSnap.indeterminate)

        assertEquals("1234567", HyperIslandStateResolver.clampShortChip("1234567890"))
        assertEquals("Short", HyperIslandStateResolver.clampShortChip("  Short  "))
    }

    @Test
    fun focusV3PayloadBuilderEmitsExactXiaomiProtocol3SchemaForProgressAndNonProgress() {
        // 1. Determinate progress -> circular smallIslandArea (combinePicInfo) + progressTextInfo + linear progressInfo
        val progressSnap = HyperIslandSnapshot(
            active = true,
            phase = HyperIslandPhase.DRAWING_STREAMING,
            title = "J.A.R.V.I.S.",
            subtitle = "Drawing · Top Hat",
            shortChipText = "Draw",
            progressPercent = 65,
            indeterminate = false,
            accentHex = "#F0B44C",
            accentArgb = 0xFFF0B44C.toInt(),
            showStopAction = true,
            showConfirmActions = false,
            shouldFloatInitially = false
        )
        val payload = HyperIslandPayloadBuilder.buildFocusParamJson(progressSnap, floatIsland = false)
        assertTrue(payload.getBoolean("isShowNotification"))
        val v2 = payload.getJSONObject("param_v2")
        assertEquals(3, v2.getInt("protocol"))
        assertEquals(HyperIslandPayloadBuilder.BUSINESS_ID, v2.getString("business"))
        assertTrue(v2.getBoolean("updatable"))
        assertFalse(v2.getBoolean("enableFloat"))
        assertFalse(v2.getBoolean("islandFirstFloat"))
        assertEquals(65, v2.getJSONObject("progressInfo").getInt("progress"))

        val baseInfo = v2.getJSONObject("baseInfo")
        assertEquals("J.A.R.V.I.S.", baseInfo.getString("title"))
        assertEquals("Draw", baseInfo.getString("subTitle"))
        assertEquals(HyperIslandPayloadBuilder.PIC_KEY_ORB, baseInfo.getString("picFunction"))

        val island = v2.getJSONObject("param_island")
        assertEquals(1, island.getInt("islandProperty"))
        assertEquals("#F0B44C", island.getString("highlightColor"))
        val small = island.getJSONObject("smallIslandArea")
        assertTrue(small.has("combinePicInfo"))
        assertEquals(
            65,
            small.getJSONObject("combinePicInfo").getJSONObject("progressInfo").getInt("progress")
        )
        val big = island.getJSONObject("bigIslandArea")
        assertEquals(
            "65%",
            big.getJSONObject("progressTextInfo").getJSONObject("textInfo").getString("title")
        )
        val buttons = v2.getJSONArray("textButton")
        assertEquals(2, buttons.length())
        assertEquals("Stop", buttons.getJSONObject(0).getString("actionTitle"))
        assertEquals(HyperIslandPayloadBuilder.ACTION_KEY_STOP, buttons.getJSONObject(0).getString("action"))
        assertEquals("HUD", buttons.getJSONObject(1).getString("actionTitle"))

        // 2. Non-progress confirmation -> picInfo smallIsland + imageTextInfoRight + Approve/Deny + float=true
        val confirmSnap = HyperIslandSnapshot(
            active = true,
            phase = HyperIslandPhase.AWAITING_AUTH,
            title = "Confirm Action",
            subtitle = "Send SMS to Alex",
            shortChipText = "Confirm",
            progressPercent = null,
            indeterminate = false,
            accentHex = "#EF4444",
            accentArgb = 0xFFEF4444.toInt(),
            showStopAction = false,
            showConfirmActions = true,
            shouldFloatInitially = true
        )
        val confirmPayload = HyperIslandPayloadBuilder.buildFocusParamJson(confirmSnap, floatIsland = true)
        val confirmV2 = confirmPayload.getJSONObject("param_v2")
        assertTrue(confirmV2.getBoolean("enableFloat"))
        assertTrue(confirmV2.getBoolean("islandFirstFloat"))
        assertNull(confirmV2.optJSONObject("progressInfo"))
        val confirmIsland = confirmV2.getJSONObject("param_island")
        assertEquals(3, confirmIsland.getInt("islandPriority"))
        assertTrue(confirmIsland.getJSONObject("smallIslandArea").has("picInfo"))
        assertEquals(
            "Confirm",
            confirmIsland.getJSONObject("bigIslandArea")
                .getJSONObject("imageTextInfoRight")
                .getJSONObject("textInfo")
                .getString("title")
        )
        val confirmBtns = confirmV2.getJSONArray("textButton")
        assertEquals(2, confirmBtns.length())
        assertEquals("Approve", confirmBtns.getJSONObject(0).getString("actionTitle"))
        assertEquals(HyperIslandPayloadBuilder.ACTION_KEY_APPROVE, confirmBtns.getJSONObject(0).getString("action"))
        assertEquals("Deny", confirmBtns.getJSONObject(1).getString("actionTitle"))
        assertEquals(HyperIslandPayloadBuilder.ACTION_KEY_DENY, confirmBtns.getJSONObject(1).getString("action"))
    }

    @Test
    fun ambientPillSuppressesWhenNativeIslandIsActiveAndSettingsDefaultsAreEnabled() {
        val visibleWithoutIsland = AmbientPillStateResolver.resolve(
            overlayVisible = false,
            orchestratorState = JarvisState.THINKING,
            statusDetail = "Thinking",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = true,
            suppressForNativeIsland = false
        )
        assertTrue(visibleWithoutIsland.visible)

        val hiddenWhenIslandActive = AmbientPillStateResolver.resolve(
            overlayVisible = false,
            orchestratorState = JarvisState.THINKING,
            statusDetail = "Thinking",
            isListening = false,
            isSpeakingHeadless = false,
            isAnyTaskRunning = true,
            suppressForNativeIsland = true
        )
        assertFalse(hiddenWhenIslandActive.visible)

        val defaults = JarvisSettings()
        assertTrue(defaults.hyperIslandEnabled)
        assertTrue(defaults.hyperIslandSuppressFloatingPill)
    }

    @Test
    fun manifestApplicationSettingsAndVersionWiringExist() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.permission.POST_PROMOTED_NOTIFICATIONS"))
        assertTrue(manifest.contains(".services.JarvisIslandActionReceiver"))

        val appSrc = File("src/main/java/com/jarvis/assistant/JarvisApplication.kt").readText()
        assertTrue(appSrc.contains("JarvisHyperIslandController"))
        assertTrue(appSrc.contains("hyperIslandController.start()"))
        assertTrue(appSrc.contains("hyperIslandController.cancelImmediately()"))
        assertTrue(appSrc.contains("hyperIslandController.shutdown()"))

        val sheetsSrc = File("src/main/java/com/jarvis/assistant/ui/screens/SettingsSheets.kt").readText()
        assertTrue(sheetsSrc.contains("ActiveSettingsSheet.HYPER_ISLAND"))
        assertTrue(sheetsSrc.contains("Test HyperIsland Live"))
        assertTrue(sheetsSrc.contains("openLiveUpdatesSettings"))

        val gradleSrc = File("build.gradle.kts").readText()
        assertTrue(gradleSrc.contains("\"6.4.0\""))
        assertTrue(gradleSrc.contains("?: 44"))
    }
}
