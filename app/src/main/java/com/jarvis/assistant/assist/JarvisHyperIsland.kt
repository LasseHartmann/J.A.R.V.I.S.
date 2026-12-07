package com.jarvis.assistant.assist

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jarvis.assistant.MainActivity
import com.jarvis.assistant.R
import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.agent.JarvisOrchestrator
import com.jarvis.assistant.agent.JarvisState
import com.jarvis.assistant.agent.PendingConfirmation
import com.jarvis.assistant.data.SecureSettingsStore
import com.jarvis.assistant.device.DeviceSetupHelper
import com.jarvis.assistant.device.HyperIslandCapabilities
import com.jarvis.assistant.services.JarvisIslandActionReceiver
import com.jarvis.assistant.voice.JarvisVoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

enum class HyperIslandPhase {
    IDLE,
    LISTENING,
    THINKING,
    EXECUTING,
    DRAWING_SCANNING,
    DRAWING_STREAMING,
    DRAWING_REFINING,
    SPEAKING,
    AWAITING_AUTH,
    OVERLAY_ACTIVE,
    MINIMIZED_WINDOW,
    PREVIEW
}

enum class MinimizedWindowKind(val shortChip: String, val displayLabel: String) {
    NONE("", ""),
    IMAGE_CANVAS("Image", "Image Canvas"),
    WEB_APP("App", "Web App"),
    NOTE("Note", "Smart Note")
}

/**
 * Immutable live status snapshot rendered into both:
 * 1) Android 16/17 Native Live Updates (Promoted Ongoing Notifications + ProgressStyle)
 * 2) Xiaomi HyperOS 3+ HyperIsland (Focus Protocol v3 `miui.focus.param` + resource bundle)
 */
data class HyperIslandSnapshot(
    val active: Boolean = false,
    val phase: HyperIslandPhase = HyperIslandPhase.IDLE,
    val title: String = "J.A.R.V.I.S.",
    val subtitle: String = "",
    val shortChipText: String = "",
    val progressPercent: Int? = null,
    val indeterminate: Boolean = false,
    val accentHex: String = "#F0B44C",
    val accentArgb: Int = 0xFFF0B44C.toInt(),
    val showStopAction: Boolean = false,
    val showConfirmActions: Boolean = false,
    val showOverlayActions: Boolean = false,
    val canUndoOverlay: Boolean = false,
    val showWindowActions: Boolean = false,
    val minimizedWindowKind: MinimizedWindowKind = MinimizedWindowKind.NONE,
    val shouldFloatInitially: Boolean = false
) {
    companion object {
        val INACTIVE = HyperIslandSnapshot(active = false, phase = HyperIslandPhase.IDLE)
    }
}

/**
 * Pure JVM state-machine resolving live J.A.R.V.I.S. orchestrator, voice, streaming drawing,
 * active screen overlays, minimized floating windows, confirmations, and power signals into
 * a normalized [HyperIslandSnapshot].
 */
object HyperIslandStateResolver {

    const val MAX_SHORT_CRITICAL_CHARS = 7

    /**
     * Policy deciding whether the 3D J.A.R.V.I.S. Ball overlay should open.
     * When [jarvisBallHomeScreenOnly] is enabled and HyperIsland is active/ready,
     * the ball ONLY appears on the Home screen; inside any app or lock screen, J.A.R.V.I.S.
     * runs headlessly on the HyperIsland with zero screen blur and zero floating ball.
     */
    fun shouldShowJarvisBall(
        jarvisBallHomeScreenOnly: Boolean,
        isHyperIslandPrimary: Boolean,
        isOnHomeScreen: Boolean
    ): Boolean {
        if (!jarvisBallHomeScreenOnly) return true
        if (!isHyperIslandPrimary) return true
        return isOnHomeScreen
    }

    fun resolve(
        jarvisEnabled: Boolean,
        hyperIslandEnabled: Boolean,
        theme: HudColorTheme,
        orchestratorState: JarvisState,
        statusDetail: String,
        isListening: Boolean,
        isSpeakingHeadless: Boolean,
        isAnyTaskRunning: Boolean,
        remoteProgressLabel: String = "",
        streamingDrawStatus: String = "",
        streamingDrawTitle: String = "",
        completedStepCount: Int = 0,
        maxAgentSteps: Int = 10,
        pendingConfirmation: PendingConfirmation? = null,
        remoteConfirmBanner: RemoteConfirmationBanner? = null,
        previewOverride: HyperIslandSnapshot? = null,
        liveVoiceState: JarvisState = JarvisState.IDLE,
        liveVoiceDetail: String = "",
        liveUserTranscript: String = "",
        liveReplyPreview: String = "",
        hyperIslandReplaceOverlays: Boolean = true,
        activeOverlayCount: Int = 0,
        activeOverlayTitle: String = "",
        activeOverlayMode: String = "",
        canUndoOverlay: Boolean = false,
        minimizedWindowKind: MinimizedWindowKind = MinimizedWindowKind.NONE,
        minimizedWindowTitle: String = "",
        suppressInitialFloat: Boolean = false
    ): HyperIslandSnapshot {
        if (!jarvisEnabled || !hyperIslandEnabled) {
            return HyperIslandSnapshot.INACTIVE
        }

        if (previewOverride != null) {
            return previewOverride.copy(
                shortChipText = clampShortChip(previewOverride.shortChipText)
            )
        }

        val themeArgb = theme.primaryArgb
        val themeHex = argbToHex(themeArgb)
        val allowFloat = !suppressInitialFloat
        val cleanTranscript = liveUserTranscript.trim()
        val cleanReply = liveReplyPreview.trim()

        // 1. Highest priority: Safety Confirmation (local or cross-device mesh)
        if (remoteConfirmBanner != null) {
            val detail = remoteConfirmBanner.summary.trim().ifBlank {
                "${remoteConfirmBanner.fromDeviceName}: ${remoteConfirmBanner.toolName}"
            }
            return HyperIslandSnapshot(
                active = true,
                phase = HyperIslandPhase.AWAITING_AUTH,
                title = "Confirm Action",
                subtitle = detail.take(64),
                shortChipText = clampShortChip("Confirm"),
                progressPercent = null,
                indeterminate = false,
                accentHex = ALERT_HEX,
                accentArgb = ALERT_ARGB,
                showStopAction = false,
                showConfirmActions = true,
                shouldFloatInitially = true
            )
        }

        if (orchestratorState == JarvisState.AWAITING_AUTH ||
            liveVoiceState == JarvisState.AWAITING_AUTH ||
            pendingConfirmation != null
        ) {
            val detail = pendingConfirmation?.detail?.trim().orEmpty()
                .ifBlank { pendingConfirmation?.title?.trim().orEmpty() }
                .ifBlank { "Awaiting confirmation" }
            return HyperIslandSnapshot(
                active = true,
                phase = HyperIslandPhase.AWAITING_AUTH,
                title = "Confirm Action",
                subtitle = detail.take(64),
                shortChipText = clampShortChip(if (isListening) "Listen" else "Confirm"),
                progressPercent = null,
                indeterminate = false,
                accentHex = ALERT_HEX,
                accentArgb = ALERT_ARGB,
                showStopAction = false,
                showConfirmActions = true,
                shouldFloatInitially = true
            )
        }

        // 2. Live Streaming Drawing / Canvas Edit (v6.3.0) — stays active during async background Pass-2
        val normDrawStream = streamingDrawStatus.trim().lowercase()
        if (normDrawStream.isNotEmpty()) {
            val drawLabel = streamingDrawTitle.trim().ifBlank { "Screen overlay" }
            return when (normDrawStream) {
                "scanning" -> HyperIslandSnapshot(
                    active = true,
                    phase = HyperIslandPhase.DRAWING_SCANNING,
                    title = "J.A.R.V.I.S.",
                    subtitle = "Scanning · $drawLabel".take(64),
                    shortChipText = clampShortChip("Scan"),
                    progressPercent = 25,
                    indeterminate = false,
                    accentHex = SCAN_HEX,
                    accentArgb = SCAN_ARGB,
                    showStopAction = true,
                    shouldFloatInitially = allowFloat
                )

                "drawing" -> HyperIslandSnapshot(
                    active = true,
                    phase = HyperIslandPhase.DRAWING_STREAMING,
                    title = "J.A.R.V.I.S.",
                    subtitle = "Drawing · $drawLabel".take(64),
                    shortChipText = clampShortChip("Draw"),
                    progressPercent = 65,
                    indeterminate = false,
                    accentHex = themeHex,
                    accentArgb = themeArgb,
                    showStopAction = true,
                    shouldFloatInitially = false
                )

                "refining" -> HyperIslandSnapshot(
                    active = true,
                    phase = HyperIslandPhase.DRAWING_REFINING,
                    title = "J.A.R.V.I.S.",
                    subtitle = "Refining · $drawLabel".take(64),
                    shortChipText = clampShortChip("Refine"),
                    progressPercent = 90,
                    indeterminate = false,
                    accentHex = REFINE_HEX,
                    accentArgb = REFINE_ARGB,
                    showStopAction = true,
                    shouldFloatInitially = false
                )

                else -> HyperIslandSnapshot(
                    active = true,
                    phase = HyperIslandPhase.DRAWING_STREAMING,
                    title = "J.A.R.V.I.S.",
                    subtitle = "Drawing · $drawLabel".take(64),
                    shortChipText = clampShortChip("Draw"),
                    progressPercent = 50,
                    indeterminate = false,
                    accentHex = themeHex,
                    accentArgb = themeArgb,
                    showStopAction = true,
                    shouldFloatInitially = false
                )
            }
        }

        // 3. Active Voice Listening (Standard STT or Gemini 4 Live)
        if (isListening || liveVoiceState == JarvisState.LISTENING) {
            return HyperIslandSnapshot(
                active = true,
                phase = HyperIslandPhase.LISTENING,
                title = "J.A.R.V.I.S.",
                subtitle = if (cleanTranscript.isNotEmpty()) cleanTranscript.take(64) else "Listening for directive",
                shortChipText = clampShortChip("Listen"),
                progressPercent = null,
                indeterminate = true,
                accentHex = themeHex,
                accentArgb = themeArgb,
                showStopAction = true,
                shouldFloatInitially = allowFloat
            )
        }

        // 4. Cross-Device Mesh Remote Execution
        val cleanRemote = remoteProgressLabel.trim()
        if (cleanRemote.isNotBlank() && isAnyTaskRunning) {
            return HyperIslandSnapshot(
                active = true,
                phase = HyperIslandPhase.EXECUTING,
                title = "J.A.R.V.I.S. Mesh",
                subtitle = cleanRemote.take(64),
                shortChipText = clampShortChip("Mesh"),
                progressPercent = null,
                indeterminate = true,
                accentHex = themeHex,
                accentArgb = themeArgb,
                showStopAction = true,
                shouldFloatInitially = allowFloat
            )
        }

        // 5. Tool Execution / Multi-Step Agent Piloting (Orchestrator or Live Voice tool execution)
        val effectiveExec = (orchestratorState == JarvisState.EXECUTING && isAnyTaskRunning) ||
            liveVoiceState == JarvisState.EXECUTING
        if (effectiveExec) {
            val rawDetail = if (liveVoiceState == JarvisState.EXECUTING && liveVoiceDetail.isNotBlank()) {
                liveVoiceDetail
            } else {
                statusDetail
            }
            val actionLabel = AmbientPillStateResolver.humanizeActionLabel(rawDetail)
            val safeMax = maxAgentSteps.coerceIn(2, 50)
            val stepNum = (completedStepCount + 1).coerceAtLeast(1)
            val progressPct = if (completedStepCount > 0) {
                ((completedStepCount.toFloat() / safeMax.toFloat()) * 85f + 15f)
                    .toInt()
                    .coerceIn(18, 95)
            } else {
                null
            }
            val chipText = if (completedStepCount > 0) "Step $stepNum" else deriveShortChipForAction(actionLabel)
            return HyperIslandSnapshot(
                active = true,
                phase = HyperIslandPhase.EXECUTING,
                title = "J.A.R.V.I.S.",
                subtitle = if (completedStepCount > 0) "Step $stepNum · $actionLabel" else actionLabel,
                shortChipText = clampShortChip(chipText),
                progressPercent = progressPct,
                indeterminate = progressPct == null,
                accentHex = themeHex,
                accentArgb = themeArgb,
                showStopAction = true,
                shouldFloatInitially = allowFloat
            )
        }

        // 6. Neural Thinking (Orchestrator or Gemini Live)
        if ((orchestratorState == JarvisState.THINKING && isAnyTaskRunning) ||
            liveVoiceState == JarvisState.THINKING
        ) {
            return HyperIslandSnapshot(
                active = true,
                phase = HyperIslandPhase.THINKING,
                title = "J.A.R.V.I.S.",
                subtitle = if (cleanTranscript.isNotEmpty()) cleanTranscript.take(64) else "Analyzing directive",
                shortChipText = clampShortChip("Think"),
                progressPercent = null,
                indeterminate = true,
                accentHex = themeHex,
                accentArgb = themeArgb,
                showStopAction = true,
                shouldFloatInitially = false
            )
        }

        // 7. Speaking (Headless TTS or Gemini Live Audio)
        if (isSpeakingHeadless || liveVoiceState == JarvisState.SPEAKING) {
            return HyperIslandSnapshot(
                active = true,
                phase = HyperIslandPhase.SPEAKING,
                title = "J.A.R.V.I.S.",
                subtitle = if (cleanReply.isNotEmpty()) cleanReply.take(64) else "Speaking reply",
                shortChipText = clampShortChip("Speak"),
                progressPercent = null,
                indeterminate = false,
                accentHex = themeHex,
                accentArgb = themeArgb,
                showStopAction = true,
                shouldFloatInitially = false
            )
        }

        // 8. Active Screen Overlay Controls (replaces floating JarvisDrawClearChipView on screen!)
        if (hyperIslandReplaceOverlays && activeOverlayCount > 0) {
            val modeLabel = activeOverlayMode.trim().ifBlank { "Marker" }
            val overlayTitle = activeOverlayTitle.trim().ifBlank {
                if (activeOverlayCount == 1) "$modeLabel on screen" else "$activeOverlayCount overlays active"
            }
            val chip = when {
                modeLabel.equals("Text Box", ignoreCase = true) -> "Notes"
                modeLabel.equals("Projection", ignoreCase = true) -> "HUD"
                else -> "Marker"
            }
            return HyperIslandSnapshot(
                active = true,
                phase = HyperIslandPhase.OVERLAY_ACTIVE,
                title = "J.A.R.V.I.S. $modeLabel",
                subtitle = overlayTitle.take(64),
                shortChipText = clampShortChip(chip),
                progressPercent = null,
                indeterminate = false,
                accentHex = themeHex,
                accentArgb = themeArgb,
                showOverlayActions = true,
                canUndoOverlay = canUndoOverlay,
                shouldFloatInitially = false
            )
        }

        // 9. Minimized Floating Window Pill (replaces floating minimized Canvas/WebApp/Note bubble!)
        if (hyperIslandReplaceOverlays && minimizedWindowKind != MinimizedWindowKind.NONE) {
            val winTitle = minimizedWindowTitle.trim().ifBlank { minimizedWindowKind.displayLabel }
            return HyperIslandSnapshot(
                active = true,
                phase = HyperIslandPhase.MINIMIZED_WINDOW,
                title = minimizedWindowKind.displayLabel,
                subtitle = "$winTitle · Tap to restore".take(64),
                shortChipText = clampShortChip(minimizedWindowKind.shortChip),
                progressPercent = null,
                indeterminate = false,
                accentHex = themeHex,
                accentArgb = themeArgb,
                showWindowActions = true,
                minimizedWindowKind = minimizedWindowKind,
                shouldFloatInitially = false
            )
        }

        return HyperIslandSnapshot.INACTIVE
    }

    fun clampShortChip(raw: String): String {
        val clean = raw.trim().replace(Regex("\\s+"), " ")
        if (clean.length <= MAX_SHORT_CRITICAL_CHARS) return clean
        return clean.take(MAX_SHORT_CRITICAL_CHARS).trimEnd()
    }

    fun argbToHex(argb: Int): String =
        String.format("#%06X", argb and 0xFFFFFF)

    private fun deriveShortChipForAction(actionLabel: String): String {
        val lower = actionLabel.lowercase()
        return when {
            lower.contains("draw") || lower.contains("hud") -> "Draw"
            lower.contains("refin") -> "Refine"
            lower.contains("screen") || lower.contains("inspect") -> "Scan"
            lower.contains("search") || lower.contains("web") -> "Web"
            lower.contains("note") -> "Note"
            lower.contains("camera") -> "Cam"
            lower.contains("music") || lower.contains("spotify") -> "Music"
            lower.contains("whatsapp") || lower.contains("messag") -> "Msg"
            lower.contains("call") -> "Call"
            lower.contains("mesh") || lower.contains("pc") -> "Mesh"
            lower.contains("tap") || lower.contains("scroll") || lower.contains("typ") -> "Pilot"
            else -> "Active"
        }
    }

    const val ALERT_ARGB = 0xFFEF4444.toInt()
    const val ALERT_HEX = "#EF4444"
    const val SCAN_ARGB = 0xFF52D6FC.toInt()
    const val SCAN_HEX = "#52D6FC"
    const val REFINE_ARGB = 0xFF34D399.toInt()
    const val REFINE_HEX = "#34D399"
}

/**
 * Pure JVM builder for Xiaomi HyperOS 3+ Focus Protocol v3 (`miui.focus.param`) JSON payloads.
 * Strictly conforms to Xiaomi's `param_v2` (`protocol = 3`) + `param_island` (`smallIslandArea`,
 * `bigIslandArea`, `baseInfo`, `progressInfo`, `textButton`) schema with zero third-party deps.
 */
object HyperIslandPayloadBuilder {

    const val EXTRA_FOCUS_PARAM = "miui.focus.param"
    const val EXTRA_FOCUS_PICS = "miui.focus.pics"
    const val EXTRA_FOCUS_ACTIONS = "miui.focus.actions"
    const val EXTRA_FOCUS_TICKER = "miui.focus.ticker"

    const val PIC_KEY_ORB = "miui.focus.pic_jarvis_orb"
    const val ACTION_KEY_STOP = "miui.focus.action_stop"
    const val ACTION_KEY_OPEN = "miui.focus.action_open"
    const val ACTION_KEY_APPROVE = "miui.focus.action_approve"
    const val ACTION_KEY_DENY = "miui.focus.action_deny"
    const val ACTION_KEY_UNDO = "miui.focus.action_undo"
    const val ACTION_KEY_CLEAR = "miui.focus.action_clear"
    const val ACTION_KEY_RESTORE = "miui.focus.action_restore"
    const val ACTION_KEY_CLOSE = "miui.focus.action_close"

    const val BUSINESS_ID = "jarvis_assistant"
    const val FOCUS_PROTOCOL_VERSION = 3

    fun buildFocusParamJson(
        snapshot: HyperIslandSnapshot,
        floatIsland: Boolean = false
    ): JSONObject {
        val accent = snapshot.accentHex.ifBlank { "#F0B44C" }
        val chipText = HyperIslandStateResolver.clampShortChip(
            snapshot.shortChipText.ifBlank { "Active" }
        )
        val ticker = "${snapshot.title} · $chipText"
        val progress = snapshot.progressPercent?.coerceIn(0, 100)

        val orbPicInfo = JSONObject()
            .put("type", 1)
            .put("pic", PIC_KEY_ORB)

        val smallIslandArea = JSONObject().apply {
            if (progress != null) {
                put(
                    "combinePicInfo",
                    JSONObject()
                        .put("picInfo", orbPicInfo)
                        .put(
                            "progressInfo",
                            JSONObject()
                                .put("progress", progress)
                                .put("colorReach", accent)
                                .put("colorUnReach", "#33FFFFFF")
                                .put("isCCW", false)
                        )
                )
            } else {
                put("picInfo", orbPicInfo)
            }
        }

        val bigIslandArea = JSONObject().apply {
            put(
                "imageTextInfoLeft",
                JSONObject()
                    .put("type", 1)
                    .put("picInfo", orbPicInfo)
                    .put(
                        "textInfo",
                        JSONObject()
                            .put("title", snapshot.title)
                            .put("content", snapshot.subtitle.take(36))
                    )
            )
            if (progress != null) {
                put(
                    "progressTextInfo",
                    JSONObject()
                        .put(
                            "progressInfo",
                            JSONObject()
                                .put("progress", progress)
                                .put("colorReach", accent)
                                .put("colorUnReach", "#33FFFFFF")
                                .put("isCCW", false)
                        )
                        .put(
                            "textInfo",
                            JSONObject()
                                .put("title", "$progress%")
                                .put("showHighlightColor", true)
                        )
                )
            } else {
                put(
                    "imageTextInfoRight",
                    JSONObject()
                        .put("type", 2)
                        .put(
                            "textInfo",
                            JSONObject()
                                .put("title", chipText)
                                .put("showHighlightColor", true)
                        )
                )
            }
        }

        val paramIsland = JSONObject()
            .put("islandProperty", 1)
            .put("islandPriority", if (snapshot.phase == HyperIslandPhase.AWAITING_AUTH) 3 else 2)
            .put("islandOrder", false)
            .put("dismissIsland", false)
            .put("maxSize", false)
            .put("needCloseAnimation", true)
            .put("highlightColor", accent)
            .put("smallIslandArea", smallIslandArea)
            .put("bigIslandArea", bigIslandArea)

        val baseInfo = JSONObject()
            .put("type", 1)
            .put("title", snapshot.title)
            .put("subTitle", chipText)
            .put("content", snapshot.subtitle.ifBlank { "Active" })
            .put("picFunction", PIC_KEY_ORB)
            .put("colorSubTitle", accent)
            .put("colorSubTitleDark", accent)

        val textButtons = JSONArray().apply {
            when {
                snapshot.showConfirmActions -> {
                    put(
                        buildTextButton(
                            title = "Approve",
                            actionKey = ACTION_KEY_APPROVE,
                            actionIntentType = 2,
                            bgColor = "#1F34D399",
                            titleColor = "#34D399"
                        )
                    )
                    put(
                        buildTextButton(
                            title = "Deny",
                            actionKey = ACTION_KEY_DENY,
                            actionIntentType = 2,
                            bgColor = "#24EF4444",
                            titleColor = "#F87171"
                        )
                    )
                }

                snapshot.showOverlayActions -> {
                    if (snapshot.canUndoOverlay) {
                        put(
                            buildTextButton(
                                title = "Undo",
                                actionKey = ACTION_KEY_UNDO,
                                actionIntentType = 2,
                                bgColor = "#22FFFFFF",
                                titleColor = accent
                            )
                        )
                    }
                    put(
                        buildTextButton(
                            title = "Clear",
                            actionKey = ACTION_KEY_CLEAR,
                            actionIntentType = 2,
                            bgColor = "#24EF4444",
                            titleColor = "#F87171"
                        )
                    )
                }

                snapshot.showWindowActions -> {
                    put(
                        buildTextButton(
                            title = "Restore",
                            actionKey = ACTION_KEY_RESTORE,
                            actionIntentType = 2,
                            bgColor = "#22FFFFFF",
                            titleColor = accent
                        )
                    )
                    put(
                        buildTextButton(
                            title = "Close",
                            actionKey = ACTION_KEY_CLOSE,
                            actionIntentType = 2,
                            bgColor = "#24EF4444",
                            titleColor = "#F87171"
                        )
                    )
                }

                snapshot.showStopAction -> {
                    put(
                        buildTextButton(
                            title = "Stop",
                            actionKey = ACTION_KEY_STOP,
                            actionIntentType = 2,
                            bgColor = "#24EF4444",
                            titleColor = "#F87171"
                        )
                    )
                }
            }
        }

        val paramV2 = JSONObject()
            .put("protocol", FOCUS_PROTOCOL_VERSION)
            .put("business", BUSINESS_ID)
            .put("updatable", true)
            .put("ticker", ticker)
            .put("enableFloat", floatIsland)
            .put("isShowNotification", true)
            .put("islandFirstFloat", floatIsland)
            .put("showSmallIcon", true)
            .put("baseInfo", baseInfo)
            .put("param_island", paramIsland)

        if (textButtons.length() > 0) {
            paramV2.put("textButton", textButtons)
        }

        if (progress != null) {
            paramV2.put(
                "progressInfo",
                JSONObject()
                    .put("progress", progress)
                    .put("colorProgress", accent)
            )
        }

        return JSONObject()
            .put("param_v2", paramV2)
            .put("title", snapshot.title)
            .put("content", snapshot.subtitle.ifBlank { "Active" })
            .put("isShowNotification", true)
    }

    private fun buildTextButton(
        title: String,
        actionKey: String,
        actionIntentType: Int,
        bgColor: String,
        titleColor: String
    ): JSONObject = JSONObject()
        .put("type", 1)
        .put("actionTitle", title)
        .put("actionBgColor", bgColor)
        .put("actionBgColorDark", bgColor)
        .put("actionTitleColor", titleColor)
        .put("actionTitleColorDark", titleColor)
        .put("actionIntentType", actionIntentType)
        .put("actionIntent", actionKey)
        .put("action", actionKey)
}

/**
 * Application-scoped controller that drives live J.A.R.V.I.S. status onto:
 * - Xiaomi HyperIsland (HyperOS 3+ Focus Protocol v3)
 * - Native Android 16/17 Live Updates (Promoted Ongoing Notifications + ProgressStyle)
 *
 * Acts as the primary status & control UI whenever enabled and granted, removing duplicate
 * on-screen status pills, marker control chips, streaming badges, and minimized window pills,
 * while restricting the 3D J.A.R.V.I.S. Ball strictly to the Home Screen.
 */
class JarvisHyperIslandController(
    private val context: Context,
    private val orchestrator: JarvisOrchestrator,
    private val voiceEngine: JarvisVoiceEngine,
    private val settingsStore: SecureSettingsStore,
    private val taskCoordinator: JarvisTaskCoordinator,
    private val visualOverlayManager: JarvisVisualOverlayManager,
    private val imageCanvasManager: ImageCanvasManager,
    private val webAppWindowManager: WebAppWindowManager? = null,
    private val notesManager: NotesManager? = null,
    private val remoteProgressFlow: StateFlow<String> = MutableStateFlow("")
) {
    private val appContext: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _isIslandVisiblyActive = MutableStateFlow(false)
    val isIslandVisiblyActive: StateFlow<Boolean> = _isIslandVisiblyActive.asStateFlow()

    /**
     * True whenever HyperIsland / Android 17 Live Updates is enabled, granted, and ready to
     * replace redundant on-screen status UI (floating pill, drawing chip, canvas badge,
     * minimized window bubbles, and in-app banners).
     */
    private val _isHyperIslandPrimary = MutableStateFlow(false)
    val isHyperIslandPrimary: StateFlow<Boolean> = _isHyperIslandPrimary.asStateFlow()

    private val previewOverride = MutableStateFlow<HyperIslandSnapshot?>(null)
    private var previewJob: Job? = null
    private var observeJob: Job? = null

    @Volatile
    private var currentlyPosted = false
    @Volatile
    private var lastPostedKey: String = ""
    @Volatile
    private var activeSessionStartedMs: Long = 0L
    @Volatile
    private var cachedCapabilities: HyperIslandCapabilities = HyperIslandCapabilities()
    @Volatile
    private var lastCapsRefreshMs: Long = 0L
    private val capsRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private val orbIconCache = LinkedHashMap<Int, Icon>()

    private data class OverlayAndWindowSignal(
        val streamingDrawStatus: String,
        val streamingDrawTitle: String,
        val activeOverlayCount: Int,
        val activeOverlayTitle: String,
        val activeOverlayMode: String,
        val canUndoOverlay: Boolean,
        val minimizedKind: MinimizedWindowKind,
        val minimizedTitle: String
    )

    private data class CoreAgentSignal(
        val state: JarvisState,
        val detail: String,
        val isBusy: Boolean,
        val stepCount: Int,
        val pendingConfirm: PendingConfirmation?
    )

    private data class LiveTextPack(
        val userTranscript: String,
        val replyPreview: String,
        val liveVoiceState: JarvisState,
        val liveVoiceDetail: String
    )

    private data class TaskActivityPack(
        val isTaskRunning: Boolean,
        val overlayVisible: Boolean,
        val remoteConfirm: RemoteConfirmationBanner?,
        val remoteProgress: String
    )

    private data class VoiceTaskSignal(
        val isListening: Boolean,
        val isSpeakingHeadless: Boolean,
        val isTaskRunning: Boolean,
        val overlayVisible: Boolean,
        val liveVoiceState: JarvisState,
        val liveVoiceDetail: String,
        val userTranscript: String,
        val replyPreview: String,
        val remoteConfirm: RemoteConfirmationBanner?,
        val remoteProgress: String
    )

    fun start() {
        if (observeJob?.isActive == true) return
        ensureNotificationChannel()
        refreshCapabilitiesAsync(force = true)

        val coreAgentFlow = combine(
            orchestrator.state,
            orchestrator.statusDetail,
            orchestrator.isBusy,
            orchestrator.liveTraces,
            orchestrator.pendingConfirmation
        ) { state, detail, busy, traces, confirm ->
            CoreAgentSignal(
                state = state,
                detail = detail,
                isBusy = busy,
                stepCount = traces.size,
                pendingConfirm = confirm
            )
        }

        val liveTextFlow = combine(
            voiceEngine.partialTranscript,
            taskCoordinator.liveUserTranscript,
            taskCoordinator.liveReplyPreview,
            taskCoordinator.liveVoiceState,
            taskCoordinator.liveVoiceDetail
        ) { partial, liveUser, liveReply, liveSt, liveDet ->
            LiveTextPack(
                userTranscript = liveUser.ifBlank { partial },
                replyPreview = liveReply,
                liveVoiceState = liveSt,
                liveVoiceDetail = liveDet
            )
        }

        val voiceTaskFlow = combine(
            voiceEngine.isListening,
            voiceEngine.isSpeaking,
            taskCoordinator.headlessSpeechActive,
            combine(
                taskCoordinator.taskActive,
                taskCoordinator.isLiveVoiceActive,
                taskCoordinator.overlayVisible,
                taskCoordinator.remoteConfirmBanner,
                remoteProgressFlow
            ) { tActive, liveActive, ovVis, remConfirm, remProg ->
                TaskActivityPack(
                    isTaskRunning = tActive || liveActive,
                    overlayVisible = ovVis,
                    remoteConfirm = remConfirm,
                    remoteProgress = remProg
                )
            },
            liveTextFlow
        ) { listening, speakingNow, headlessSpeak, taskPack, livePack ->
            VoiceTaskSignal(
                isListening = listening,
                isSpeakingHeadless = headlessSpeak && speakingNow,
                isTaskRunning = taskPack.isTaskRunning,
                overlayVisible = taskPack.overlayVisible,
                liveVoiceState = livePack.liveVoiceState,
                liveVoiceDetail = livePack.liveVoiceDetail,
                userTranscript = livePack.userTranscript,
                replyPreview = livePack.replyPreview,
                remoteConfirm = taskPack.remoteConfirm,
                remoteProgress = taskPack.remoteProgress
            )
        }

        val webAppFlow: StateFlow<WebAppWindowSnapshot?> = webAppWindowManager?.activeWindow ?: MutableStateFlow(null)
        val noteFlow: StateFlow<NoteWindowSnapshot?> = notesManager?.activeWindow ?: MutableStateFlow(null)

        val overlayAndWindowFlow = combine(
            visualOverlayManager.activeOverlays,
            visualOverlayManager.whiteboardMode,
            imageCanvasManager.activeCanvas,
            webAppFlow,
            noteFlow
        ) { overlays, isWhiteboard, canvas, webApp, noteWin ->
            val streamingOverlay = overlays.lastOrNull { it.streamingStatus.isNotBlank() }
            val streamStatus: String
            val streamTitle: String
            when {
                streamingOverlay != null -> {
                    streamStatus = streamingOverlay.streamingStatus
                    streamTitle = streamingOverlay.title.ifBlank { "Screen overlay" }
                }

                canvas != null && canvas.streamingStatus.isNotBlank() -> {
                    streamStatus = canvas.streamingStatus
                    streamTitle = canvas.title.ifBlank { "Image canvas" }
                }

                else -> {
                    streamStatus = ""
                    streamTitle = ""
                }
            }

            // Screen overlays whose floating marker chip moves to HyperIsland (when not finger-drawing in whiteboard mode)
            val passThroughOverlays = if (isWhiteboard) emptyList() else overlays.filter { item ->
                (item.kind == VisualOverlayKind.DRAW && item.shapes.isNotEmpty()) ||
                    (item.kind == VisualOverlayKind.PROJECT && item.projectionMode == ProjectionMode.FULLSCREEN && item.html.isNotBlank())
            }
            val latestOverlay = passThroughOverlays.lastOrNull()
            val overlayMode = when {
                latestOverlay == null -> ""
                latestOverlay.kind == VisualOverlayKind.PROJECT -> "Projection"
                passThroughOverlays.all { o -> o.shapes.all { it.type == "textbox" } } -> "Text Box"
                else -> "Marker"
            }
            val totalShapes = passThroughOverlays.sumOf { it.shapes.size }
            val overlayTitle = when {
                latestOverlay == null -> ""
                latestOverlay.title.isNotBlank() -> latestOverlay.title
                totalShapes > 0 -> "$totalShapes shape${if (totalShapes == 1) "" else "s"} on screen"
                else -> "$overlayMode active"
            }

            val (minKind, minTitle) = when {
                canvas != null && canvas.minimized -> MinimizedWindowKind.IMAGE_CANVAS to canvas.title
                webApp != null && webApp.minimized -> MinimizedWindowKind.WEB_APP to webApp.title
                noteWin != null && noteWin.minimized -> MinimizedWindowKind.NOTE to noteWin.title
                else -> MinimizedWindowKind.NONE to ""
            }

            OverlayAndWindowSignal(
                streamingDrawStatus = streamStatus,
                streamingDrawTitle = streamTitle,
                activeOverlayCount = passThroughOverlays.size,
                activeOverlayTitle = overlayTitle,
                activeOverlayMode = overlayMode,
                canUndoOverlay = passThroughOverlays.any { it.kind == VisualOverlayKind.DRAW },
                minimizedKind = minKind,
                minimizedTitle = minTitle
            )
        }

        observeJob = scope.launch {
            combine(
                coreAgentFlow,
                voiceTaskFlow,
                overlayAndWindowFlow,
                settingsStore.settings,
                previewOverride
            ) { core, vt, ovWin, settings, preview ->
                val caps = getCachedCapabilitiesAndRefreshAsync()
                val primaryReady = settings.jarvisEnabled &&
                    settings.hyperIslandEnabled &&
                    settings.hyperIslandReplaceOverlays &&
                    hasPostNotificationsPermission() &&
                    caps.isAnyLiveIslandReady
                _isHyperIslandPrimary.value = primaryReady

                val anyRunning = vt.isTaskRunning || core.isBusy
                HyperIslandStateResolver.resolve(
                    jarvisEnabled = settings.jarvisEnabled,
                    hyperIslandEnabled = settings.hyperIslandEnabled,
                    theme = settings.hudColorTheme,
                    orchestratorState = core.state,
                    statusDetail = core.detail,
                    isListening = vt.isListening,
                    isSpeakingHeadless = vt.isSpeakingHeadless,
                    isAnyTaskRunning = anyRunning,
                    remoteProgressLabel = vt.remoteProgress,
                    streamingDrawStatus = ovWin.streamingDrawStatus,
                    streamingDrawTitle = ovWin.streamingDrawTitle,
                    completedStepCount = core.stepCount,
                    maxAgentSteps = settings.maxAgentSteps,
                    pendingConfirmation = core.pendingConfirm,
                    remoteConfirmBanner = vt.remoteConfirm,
                    previewOverride = preview,
                    liveVoiceState = vt.liveVoiceState,
                    liveVoiceDetail = vt.liveVoiceDetail,
                    liveUserTranscript = vt.userTranscript,
                    liveReplyPreview = vt.replyPreview,
                    hyperIslandReplaceOverlays = settings.hyperIslandReplaceOverlays && primaryReady,
                    activeOverlayCount = ovWin.activeOverlayCount,
                    activeOverlayTitle = ovWin.activeOverlayTitle,
                    activeOverlayMode = ovWin.activeOverlayMode,
                    canUndoOverlay = ovWin.canUndoOverlay,
                    minimizedWindowKind = ovWin.minimizedKind,
                    minimizedWindowTitle = ovWin.minimizedTitle,
                    suppressInitialFloat = vt.overlayVisible
                )
            }.collectLatest { snapshot ->
                applySnapshot(snapshot)
            }
        }
    }

    fun refreshCapabilities(force: Boolean = false): HyperIslandCapabilities {
        val now = System.currentTimeMillis()
        if (force || (now - lastCapsRefreshMs) > CAPS_REFRESH_TTL_MS) {
            cachedCapabilities = DeviceSetupHelper.detectHyperIslandCapabilities(appContext)
            lastCapsRefreshMs = now
            publishPrimaryFlag(cachedCapabilities)
        }
        return cachedCapabilities
    }

    /**
     * Non-blocking capability probe executed on Dispatchers.IO so wake and flow emissions
     * never stall the main thread on Xiaomi `canShowFocus` Binder IPC or NotificationManager calls.
     */
    fun refreshCapabilitiesAsync(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastCapsRefreshMs) <= CAPS_REFRESH_TTL_MS) return
        if (!capsRefreshInFlight.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                val detected = DeviceSetupHelper.detectHyperIslandCapabilities(appContext)
                cachedCapabilities = detected
                lastCapsRefreshMs = System.currentTimeMillis()
                publishPrimaryFlag(detected)
            } finally {
                capsRefreshInFlight.set(false)
            }
        }
    }

    private fun getCachedCapabilitiesAndRefreshAsync(): HyperIslandCapabilities {
        refreshCapabilitiesAsync(force = false)
        return cachedCapabilities
    }

    private fun publishPrimaryFlag(caps: HyperIslandCapabilities) {
        val settings = settingsStore.current()
        _isHyperIslandPrimary.value = settings.jarvisEnabled &&
            settings.hyperIslandEnabled &&
            settings.hyperIslandReplaceOverlays &&
            hasPostNotificationsPermission() &&
            caps.isAnyLiveIslandReady
    }

    /**
     * Live gate for whether to display the 3D J.A.R.V.I.S. Ball overlay or run headlessly
     * on the HyperIsland. Uses cached capabilities immediately (zero wake-time Binder IPC)
     * and schedules an async refresh when stale (v6.6.0).
     */
    fun shouldShowJarvisBall(context: Context = appContext): Boolean {
        val settings = settingsStore.current()
        if (!settings.jarvisBallHomeScreenOnly) return true
        val caps = if (lastCapsRefreshMs == 0L) {
            refreshCapabilities(force = true)
        } else {
            getCachedCapabilitiesAndRefreshAsync()
        }
        val islandReady = settings.jarvisEnabled &&
            settings.hyperIslandEnabled &&
            hasPostNotificationsPermission() &&
            caps.isAnyLiveIslandReady
        if (!islandReady) return true
        return DeviceSetupHelper.isOnHomeScreen(context)
    }

    fun runDemoPreview() {
        previewJob?.cancel()
        refreshCapabilities(force = true)
        val theme = settingsStore.current().hudColorTheme
        val themeHex = HyperIslandStateResolver.argbToHex(theme.primaryArgb)
        previewJob = scope.launch {
            previewOverride.value = HyperIslandSnapshot(
                active = true,
                phase = HyperIslandPhase.PREVIEW,
                title = "J.A.R.V.I.S.",
                subtitle = "Scanning screen · HyperIsland live",
                shortChipText = "Scan",
                progressPercent = 25,
                indeterminate = false,
                accentHex = HyperIslandStateResolver.SCAN_HEX,
                accentArgb = HyperIslandStateResolver.SCAN_ARGB,
                showStopAction = true,
                shouldFloatInitially = true
            )
            delay(2_800L)
            previewOverride.value = HyperIslandSnapshot(
                active = true,
                phase = HyperIslandPhase.PREVIEW,
                title = "J.A.R.V.I.S.",
                subtitle = "Streaming strokes · 65% complete",
                shortChipText = "Draw",
                progressPercent = 65,
                indeterminate = false,
                accentHex = themeHex,
                accentArgb = theme.primaryArgb,
                showStopAction = true,
                shouldFloatInitially = false
            )
            delay(2_800L)
            previewOverride.value = HyperIslandSnapshot(
                active = true,
                phase = HyperIslandPhase.PREVIEW,
                title = "J.A.R.V.I.S.",
                subtitle = "Refining alignment · 90% complete",
                shortChipText = "Refine",
                progressPercent = 90,
                indeterminate = false,
                accentHex = HyperIslandStateResolver.REFINE_HEX,
                accentArgb = HyperIslandStateResolver.REFINE_ARGB,
                showStopAction = true,
                shouldFloatInitially = false
            )
            delay(2_800L)
            previewOverride.value = null
        }
    }

    fun cancelPreview() {
        previewJob?.cancel()
        previewJob = null
        previewOverride.value = null
    }

    fun cancelImmediately() {
        cancelPreview()
        clearPostedNotification()
    }

    fun shutdown() {
        cancelImmediately()
        observeJob?.cancel()
        observeJob = null
    }

    private fun applySnapshot(snapshot: HyperIslandSnapshot) {
        if (!snapshot.active) {
            clearPostedNotification()
            return
        }

        if (!hasPostNotificationsPermission()) {
            _isIslandVisiblyActive.value = false
            return
        }

        val caps = refreshCapabilities(force = !currentlyPosted)
        if (!caps.isAnyLiveIslandSupported) {
            clearPostedNotification()
            return
        }

        val dedupKey = "${snapshot.phase}|${snapshot.title}|${snapshot.subtitle}|${snapshot.shortChipText}|${snapshot.progressPercent}|${snapshot.indeterminate}|${snapshot.accentHex}|${snapshot.showConfirmActions}|${snapshot.showStopAction}|${snapshot.showOverlayActions}|${snapshot.canUndoOverlay}|${snapshot.showWindowActions}|${snapshot.minimizedWindowKind}"
        if (currentlyPosted && dedupKey == lastPostedKey) {
            return
        }

        val isInitialPost = !currentlyPosted
        if (isInitialPost) {
            activeSessionStartedMs = System.currentTimeMillis()
        }
        val shouldFloat = (isInitialPost && snapshot.shouldFloatInitially) ||
            (snapshot.phase == HyperIslandPhase.AWAITING_AUTH && lastPostedKey.startsWith("AWAITING_AUTH").not())

        ensureNotificationChannel()
        val notification = buildDualPathNotification(snapshot, caps, floatIsland = shouldFloat)
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            nm.notify(NOTIFICATION_ID, notification)
            currentlyPosted = true
            lastPostedKey = dedupKey
            _isIslandVisiblyActive.value = caps.isAnyLiveIslandReady
        }.onFailure { err ->
            Log.w(TAG, "Failed posting HyperIsland/Live Update notification: ${err.message}")
            _isIslandVisiblyActive.value = false
        }
    }

    private fun clearPostedNotification() {
        if (currentlyPosted) {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            runCatching { nm?.cancel(NOTIFICATION_ID) }
        }
        currentlyPosted = false
        lastPostedKey = ""
        activeSessionStartedMs = 0L
        _isIslandVisiblyActive.value = false
    }

    private fun hasPostNotificationsPermission(): Boolean {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (nm != null && !nm.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureNotificationChannel() {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "J.A.R.V.I.S. Live Island",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Live status capsule for Xiaomi HyperIsland and Android 16/17 Live Updates"
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(channel)
    }

    @SuppressLint("NewApi")
    private fun buildDualPathNotification(
        snapshot: HyperIslandSnapshot,
        caps: HyperIslandCapabilities,
        floatIsland: Boolean
    ): Notification {
        val stopPi = buildActionBroadcastPendingIntent(JarvisIslandActionReceiver.ACTION_STOP, REQ_STOP)
        val approvePi = buildActionBroadcastPendingIntent(JarvisIslandActionReceiver.ACTION_APPROVE, REQ_APPROVE)
        val denyPi = buildActionBroadcastPendingIntent(JarvisIslandActionReceiver.ACTION_DENY, REQ_DENY)
        val undoPi = buildActionBroadcastPendingIntent(JarvisIslandActionReceiver.ACTION_UNDO_OVERLAY, REQ_UNDO)
        val clearPi = buildActionBroadcastPendingIntent(JarvisIslandActionReceiver.ACTION_CLEAR_OVERLAY, REQ_CLEAR)
        val restorePi = buildWindowActionPendingIntent(
            JarvisIslandActionReceiver.ACTION_RESTORE_WINDOW,
            snapshot.minimizedWindowKind,
            REQ_RESTORE
        )
        val closeWinPi = buildWindowActionPendingIntent(
            JarvisIslandActionReceiver.ACTION_CLOSE_WINDOW,
            snapshot.minimizedWindowKind,
            REQ_CLOSE_WIN
        )

        val contentIntent = if (snapshot.showWindowActions && snapshot.minimizedWindowKind != MinimizedWindowKind.NONE) {
            restorePi
        } else {
            PendingIntent.getActivity(
                appContext,
                REQ_OPEN_APP,
                Intent(appContext, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                ),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val xiaomiExtras = if (caps.supportsXiaomiHyperIsland) {
            buildXiaomiFocusExtras(
                snapshot = snapshot,
                floatIsland = floatIsland,
                stopPi = stopPi,
                approvePi = approvePi,
                denyPi = denyPi,
                undoPi = undoPi,
                clearPi = clearPi,
                restorePi = restorePi,
                closeWinPi = closeWinPi
            )
        } else {
            null
        }

        if (Build.VERSION.SDK_INT >= 36) {
            val builder = Notification.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_jarvis_tile)
                .setContentTitle(snapshot.title)
                .setContentText(snapshot.subtitle.ifBlank { "Active" })
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setColor(snapshot.accentArgb)
                .setWhen(activeSessionStartedMs.takeIf { it > 0L } ?: System.currentTimeMillis())
                .setShowWhen(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(
                    if (snapshot.progressPercent != null || snapshot.indeterminate) {
                        Notification.CATEGORY_PROGRESS
                    } else {
                        Notification.CATEGORY_STATUS
                    }
                )
                .setRequestPromotedOngoing(true)
                .setShortCriticalText(snapshot.shortChipText.ifBlank { "Active" })

            val pct = snapshot.progressPercent
            if (pct != null || snapshot.indeterminate) {
                val style = Notification.ProgressStyle()
                    .addProgressSegment(
                        Notification.ProgressStyle.Segment(100).setColor(snapshot.accentArgb)
                    )
                    .setStyledByProgress(true)
                if (pct != null) {
                    style.setProgress(pct.coerceIn(0, 100))
                } else {
                    style.setProgressIndeterminate(true)
                }
                builder.setStyle(style)
            } else {
                builder.setStyle(
                    Notification.BigTextStyle().bigText(snapshot.subtitle.ifBlank { "Active" })
                )
            }

            val actionIcon = Icon.createWithResource(appContext, R.drawable.ic_jarvis_tile)
            when {
                snapshot.showConfirmActions -> {
                    builder.addAction(Notification.Action.Builder(actionIcon, "Approve", approvePi).build())
                    builder.addAction(Notification.Action.Builder(actionIcon, "Deny", denyPi).build())
                }

                snapshot.showOverlayActions -> {
                    if (snapshot.canUndoOverlay) {
                        builder.addAction(Notification.Action.Builder(actionIcon, "Undo", undoPi).build())
                    }
                    builder.addAction(Notification.Action.Builder(actionIcon, "Clear", clearPi).build())
                }

                snapshot.showWindowActions -> {
                    builder.addAction(Notification.Action.Builder(actionIcon, "Restore", restorePi).build())
                    builder.addAction(Notification.Action.Builder(actionIcon, "Close", closeWinPi).build())
                }

                snapshot.showStopAction -> {
                    builder.addAction(Notification.Action.Builder(actionIcon, "Stop", stopPi).build())
                }
            }

            if (xiaomiExtras != null) {
                builder.addExtras(xiaomiExtras)
            }
            return builder.build()
        }

        // API 31–35 fallback
        val compat = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_jarvis_tile)
            .setContentTitle(snapshot.title)
            .setContentText(snapshot.subtitle.ifBlank { "Active" })
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setColor(snapshot.accentArgb)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)

        val pct = snapshot.progressPercent
        if (pct != null) {
            compat.setProgress(100, pct.coerceIn(0, 100), false)
        } else if (snapshot.indeterminate) {
            compat.setProgress(0, 0, true)
        }

        when {
            snapshot.showConfirmActions -> {
                compat.addAction(R.drawable.ic_jarvis_tile, "Approve", approvePi)
                compat.addAction(R.drawable.ic_jarvis_tile, "Deny", denyPi)
            }

            snapshot.showOverlayActions -> {
                if (snapshot.canUndoOverlay) {
                    compat.addAction(R.drawable.ic_jarvis_tile, "Undo", undoPi)
                }
                compat.addAction(R.drawable.ic_jarvis_tile, "Clear", clearPi)
            }

            snapshot.showWindowActions -> {
                compat.addAction(R.drawable.ic_jarvis_tile, "Restore", restorePi)
                compat.addAction(R.drawable.ic_jarvis_tile, "Close", closeWinPi)
            }

            snapshot.showStopAction -> {
                compat.addAction(R.drawable.ic_jarvis_tile, "Stop", stopPi)
            }
        }

        if (xiaomiExtras != null) {
            compat.addExtras(xiaomiExtras)
        }
        return compat.build()
    }

    private fun buildXiaomiFocusExtras(
        snapshot: HyperIslandSnapshot,
        floatIsland: Boolean,
        stopPi: PendingIntent,
        approvePi: PendingIntent,
        denyPi: PendingIntent,
        undoPi: PendingIntent,
        clearPi: PendingIntent,
        restorePi: PendingIntent,
        closeWinPi: PendingIntent
    ): Bundle {
        val json = HyperIslandPayloadBuilder.buildFocusParamJson(snapshot, floatIsland = floatIsland)
        val orbIcon = getOrCreateStarkOrbIcon(snapshot.accentArgb)
        val transparentIcon = Icon.createWithResource(
            appContext,
            android.R.drawable.screen_background_light_transparent
        )

        val picsBundle = Bundle().apply {
            putParcelable(HyperIslandPayloadBuilder.PIC_KEY_ORB, orbIcon)
        }

        val actionsBundle = Bundle().apply {
            when {
                snapshot.showConfirmActions -> {
                    putParcelable(
                        HyperIslandPayloadBuilder.ACTION_KEY_APPROVE,
                        Notification.Action.Builder(transparentIcon, "Approve", approvePi).build()
                    )
                    putParcelable(
                        HyperIslandPayloadBuilder.ACTION_KEY_DENY,
                        Notification.Action.Builder(transparentIcon, "Deny", denyPi).build()
                    )
                }

                snapshot.showOverlayActions -> {
                    if (snapshot.canUndoOverlay) {
                        putParcelable(
                            HyperIslandPayloadBuilder.ACTION_KEY_UNDO,
                            Notification.Action.Builder(transparentIcon, "Undo", undoPi).build()
                        )
                    }
                    putParcelable(
                        HyperIslandPayloadBuilder.ACTION_KEY_CLEAR,
                        Notification.Action.Builder(transparentIcon, "Clear", clearPi).build()
                    )
                }

                snapshot.showWindowActions -> {
                    putParcelable(
                        HyperIslandPayloadBuilder.ACTION_KEY_RESTORE,
                        Notification.Action.Builder(transparentIcon, "Restore", restorePi).build()
                    )
                    putParcelable(
                        HyperIslandPayloadBuilder.ACTION_KEY_CLOSE,
                        Notification.Action.Builder(transparentIcon, "Close", closeWinPi).build()
                    )
                }

                snapshot.showStopAction -> {
                    putParcelable(
                        HyperIslandPayloadBuilder.ACTION_KEY_STOP,
                        Notification.Action.Builder(transparentIcon, "Stop", stopPi).build()
                    )
                }
            }
        }

        return Bundle().apply {
            putString(HyperIslandPayloadBuilder.EXTRA_FOCUS_PARAM, json.toString())
            putBundle(HyperIslandPayloadBuilder.EXTRA_FOCUS_PICS, picsBundle)
            putBundle(HyperIslandPayloadBuilder.EXTRA_FOCUS_ACTIONS, actionsBundle)
            putString(
                HyperIslandPayloadBuilder.EXTRA_FOCUS_TICKER,
                "${snapshot.title} · ${snapshot.shortChipText}"
            )
        }
    }

    private fun buildActionBroadcastPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(appContext, JarvisIslandActionReceiver::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildWindowActionPendingIntent(
        action: String,
        kind: MinimizedWindowKind,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(appContext, JarvisIslandActionReceiver::class.java).apply {
            this.action = action
            putExtra(JarvisIslandActionReceiver.EXTRA_WINDOW_KIND, kind.name)
        }
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun getOrCreateStarkOrbIcon(accentArgb: Int): Icon {
        orbIconCache[accentArgb]?.let { return it }
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = size * 0.5f
        val cy = size * 0.5f

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0A0C10.toInt()
            style = Paint.Style.FILL
        }
        canvas.drawCircle(cx, cy, size * 0.48f, bgPaint)

        val glowColor = Color.argb(
            130,
            Color.red(accentArgb),
            Color.green(accentArgb),
            Color.blue(accentArgb)
        )
        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx,
                cy,
                size * 0.45f,
                intArrayOf(glowColor, Color.TRANSPARENT),
                floatArrayOf(0.25f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawCircle(cx, cy, size * 0.45f, glowPaint)

        val outerRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentArgb
            style = Paint.Style.STROKE
            strokeWidth = 5.5f
        }
        canvas.drawCircle(cx, cy, size * 0.36f, outerRing)

        val innerRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(
                185,
                Color.red(accentArgb),
                Color.green(accentArgb),
                Color.blue(accentArgb)
            )
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        canvas.drawCircle(cx, cy, size * 0.23f, innerRing)

        val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawCircle(cx, cy, size * 0.11f, corePaint)

        val icon = Icon.createWithBitmap(bmp)
        orbIconCache[accentArgb] = icon
        return icon
    }

    companion object {
        private const val TAG = "JarvisHyperIsland"
        const val CHANNEL_ID = "jarvis_live_island_v1"
        const val NOTIFICATION_ID = 4291
        const val CAPS_REFRESH_TTL_MS = 15_000L

        private const val REQ_OPEN_APP = 42900
        private const val REQ_STOP = 42901
        private const val REQ_APPROVE = 42903
        private const val REQ_DENY = 42904
        private const val REQ_UNDO = 42905
        private const val REQ_CLEAR = 42906
        private const val REQ_RESTORE = 42907
        private const val REQ_CLOSE_WIN = 42908
    }
}
