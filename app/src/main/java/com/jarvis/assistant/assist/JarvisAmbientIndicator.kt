package com.jarvis.assistant.assist

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.agent.JarvisOrchestrator
import com.jarvis.assistant.agent.JarvisState
import com.jarvis.assistant.data.SecureSettingsStore
import com.jarvis.assistant.voice.JarvisVoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

data class AmbientPillSnapshot(
    val visible: Boolean,
    val state: JarvisState = JarvisState.IDLE,
    val label: String = ""
)

object AmbientPillStateResolver {

    /**
     * Pure state-machine mapping live orchestrator/voice/overlay signals into the small
     * passive floating pill. Never appears while the full-screen wake overlay is visible.
     */
    fun resolve(
        overlayVisible: Boolean,
        orchestratorState: JarvisState,
        statusDetail: String,
        isListening: Boolean,
        isSpeakingHeadless: Boolean,
        isAnyTaskRunning: Boolean = true,
        remoteProgressLabel: String = "",
        suppressForNativeIsland: Boolean = false
    ): AmbientPillSnapshot {
        if (overlayVisible || suppressForNativeIsland) {
            return AmbientPillSnapshot(visible = false)
        }

        val cleanRemote = remoteProgressLabel.trim()
        return when {
            orchestratorState == JarvisState.AWAITING_AUTH ->
                AmbientPillSnapshot(true, JarvisState.AWAITING_AUTH, if (isListening) "Listening" else "Confirm?")

            isListening ->
                AmbientPillSnapshot(true, JarvisState.LISTENING, "Listening")

            cleanRemote.isNotBlank() && isAnyTaskRunning ->
                AmbientPillSnapshot(true, JarvisState.EXECUTING, cleanRemote.take(28))

            orchestratorState == JarvisState.EXECUTING && isAnyTaskRunning ->
                AmbientPillSnapshot(true, JarvisState.EXECUTING, humanizeActionLabel(statusDetail))

            orchestratorState == JarvisState.THINKING && isAnyTaskRunning ->
                AmbientPillSnapshot(true, JarvisState.THINKING, "Thinking")

            isSpeakingHeadless ->
                AmbientPillSnapshot(true, JarvisState.SPEAKING, "Jarvis")

            else ->
                AmbientPillSnapshot(visible = false)
        }
    }

    fun humanizeActionLabel(statusDetail: String): String {
        val raw = statusDetail.substringAfter("•", statusDetail).trim()
        val lower = raw.lowercase()
        return when {
            lower.startsWith("opening ") || lower.startsWith("tapping ") || lower.startsWith("scrolling ") ->
                raw.take(20)
            lower.contains("locate_and_tap") -> "Tapping screen"
            lower.contains("analyze_screen_vision") -> "Inspecting screen"
            lower.contains("project_on_screen") -> "Projecting HUD"
            lower.contains("draw_on_screen") -> "Drawing HUD"
            lower.contains("add_text_box") -> "Adding text box"
            lower.contains("modify_drawing") -> "Refining drawing"
            lower.contains("dismiss_visual_overlay") -> "Clearing HUD"
            lower.contains("capture_image_window") -> "Capturing image"
            lower.contains("edit_image_window") -> "Editing image"
            lower.contains("control_image_window") -> "Image window"
            lower.contains("open_web_app_window") -> "Opening web app"
            lower.contains("control_web_app_window") -> "Web app window"
            lower.contains("take_note") -> "Taking note"
            lower.contains("manage_notes") -> "Managing notes"
            lower.contains("look_with_camera") -> "Using camera"
            lower.contains("deep_think_specialist") -> "Deep thinking"
            lower.contains("end_conversation") -> "Standing by"
            lower.contains("live_web_answer") -> "Searching web"
            lower.contains("fetch_webpage") -> "Reading page"
            lower.contains("get_current_location") -> "Locating"
            lower.contains("get_weather") -> "Checking weather"
            lower.contains("public_transit") -> "Checking transit"
            lower.contains("send_whatsapp") -> "WhatsApp"
            lower.contains("play_music") -> "Starting music"
            lower.contains("switch_spotify_device") -> "Spotify Connect"
            lower.contains("spotify_control") -> "Spotify"
            lower.contains("spotify_library") -> "Spotify library"
            lower.contains("google_gmail") -> "Gmail"
            lower.contains("google_calendar") -> "Google Calendar"
            lower.contains("google_drive") -> "Google Drive"
            lower.contains("google_docs") -> "Google Docs"
            lower.contains("google_sheets") -> "Google Sheets"
            lower.contains("google_slides") -> "Google Slides"
            lower.contains("google_tasks") -> "Google Tasks"
            lower.contains("google_contacts") -> "Google Contacts"
            lower.contains("google_keep") -> "Google Keep"
            lower.contains("control_ir_device") -> "IR blaster"
            lower.contains("smart_home") -> "Smart home"
            lower.contains("alexa") -> "Amazon Alexa"
            lower.contains("mesh_device_action") ||
                lower.contains("mesh_intercom") ||
                lower.contains("mesh_handoff") ||
                lower.contains("mesh_remote_tool") ||
                lower.contains("mesh_list_remote_tools") ||
                lower.contains("mesh_remote_session") -> "Mesh control"
            lower.contains("pc_bridge") -> "PC bridge"
            lower.contains("protocol") -> "Updating routine"
            lower.contains("reminder") -> "Scheduling"
            lower.contains("open_app") -> "Opening app"
            lower.contains("tap_element") || lower.contains("tap_coordinates") -> "Tapping"
            lower.contains("type_text") -> "Typing"
            lower.contains("scroll_screen") -> "Scrolling"
            lower.contains("drag_and_drop") -> "Dragging"
            lower.contains("touch_gesture") -> "Gesturing"
            lower.contains("read_screen") -> "Reading screen"
            lower.contains("global_action") -> "Navigating"
            lower.contains("navigate_to") -> "Starting Maps"
            lower.contains("open_url") || lower.contains("web_search") -> "Opening web"
            lower.contains("set_volume") || lower.contains("set_ringer") -> "Audio"
            lower.contains("set_brightness") -> "Brightness"
            lower.contains("set_flashlight") -> "Flashlight"
            lower.contains("set_timer") || lower.contains("set_alarm") -> "Scheduling"
            lower.contains("send_sms") || lower.contains("reply_notification") -> "Messaging"
            lower.contains("make_call") -> "Calling"
            lower.contains("media_control") -> "Media"
            lower.contains("reflex") -> "Working"
            lower.contains("authorized") -> "Executing"
            lower.isBlank() || lower.contains("neural") -> "Working"
            else -> lower.replace('_', ' ').replaceFirstChar { it.uppercase() }.take(18)
        }
    }
}

/**
 * Manages the floating non-touchable passive animation pill hosted by JarvisAccessibilityService
 * via TYPE_ACCESSIBILITY_OVERLAY (zero extra permissions, zero Accessibility window occlusion).
 */
class JarvisAmbientIndicator(
    private val orchestrator: JarvisOrchestrator,
    private val voiceEngine: JarvisVoiceEngine,
    private val settingsStore: SecureSettingsStore,
    private val taskCoordinator: JarvisTaskCoordinator,
    private val remoteProgressFlow: StateFlow<String> = MutableStateFlow(""),
    private val islandActiveFlow: StateFlow<Boolean> = MutableStateFlow(false)
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var hostContext: Context? = null
    private var windowManager: WindowManager? = null
    private var pillView: JarvisAmbientPillView? = null
    private var isAttachedToWindow = false
    private var collectJob: Job? = null
    private var rmsJob: Job? = null

    // Debug/preview override (null in normal operation)
    private val previewOverride = MutableStateFlow<AmbientPillSnapshot?>(null)

    private data class CoreInputs(
        val overlayVisible: Boolean,
        val state: JarvisState,
        val detail: String,
        val isListening: Boolean,
        val isSpeakingHeadless: Boolean
    )

    fun attachHost(serviceContext: Context) {
        scope.launch {
            detachHostInternal()
            hostContext = serviceContext
            windowManager = serviceContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            startObserving()
        }
    }

    fun detachHost(serviceContext: Context) {
        scope.launch {
            if (hostContext === serviceContext) {
                detachHostInternal()
            }
        }
    }

    fun setPreviewOverride(snapshot: AmbientPillSnapshot?) {
        previewOverride.value = snapshot
    }

    private fun startObserving() {
        collectJob?.cancel()
        rmsJob?.cancel()

        val coreFlow = combine(
            taskCoordinator.overlayVisible,
            orchestrator.state,
            orchestrator.statusDetail,
            voiceEngine.isListening,
            taskCoordinator.headlessSpeechActive
        ) { overlayVis, orchState, detail, listening, headlessSpeak ->
            CoreInputs(overlayVis, orchState, detail, listening, headlessSpeak)
        }

        val activeTaskAndRemoteFlow = combine(
            taskCoordinator.taskActive,
            taskCoordinator.isLiveVoiceActive,
            orchestrator.isBusy,
            remoteProgressFlow,
            islandActiveFlow
        ) { taskActive, liveActive, orchBusy, remoteProg, islandActive ->
            Triple(taskActive || liveActive || orchBusy, remoteProg, islandActive)
        }

        collectJob = scope.launch {
            combine(
                coreFlow,
                activeTaskAndRemoteFlow,
                voiceEngine.isSpeaking,
                settingsStore.settings,
                previewOverride
            ) { core, (anyTaskRunning, remoteProg, islandActive), speakingNow, settings, override ->
                val suppressPill = islandActive &&
                    settings.hyperIslandEnabled &&
                    settings.hyperIslandSuppressFloatingPill
                val resolved = if (!settings.jarvisEnabled) {
                    AmbientPillSnapshot(visible = false)
                } else {
                    override ?: AmbientPillStateResolver.resolve(
                        overlayVisible = core.overlayVisible,
                        orchestratorState = core.state,
                        statusDetail = core.detail,
                        isListening = core.isListening,
                        isSpeakingHeadless = core.isSpeakingHeadless && speakingNow,
                        isAnyTaskRunning = anyTaskRunning,
                        remoteProgressLabel = remoteProg,
                        suppressForNativeIsland = suppressPill
                    )
                }
                resolved to settings.hudColorTheme
            }.collectLatest { (snapshot, theme) ->
                applySnapshot(snapshot, theme)
            }
        }

        rmsJob = scope.launch {
            voiceEngine.rmsLevel.collectLatest { rms ->
                pillView?.setVoiceRms(rms)
            }
        }
    }

    private fun applySnapshot(snapshot: AmbientPillSnapshot, theme: HudColorTheme) {
        if (snapshot.visible) {
            val view = ensureAttachedView() ?: return
            view.showState(snapshot.state, snapshot.label, theme)
        } else {
            val view = pillView ?: return
            if (isAttachedToWindow) {
                view.hideGracefully {
                    removeViewFromWindow(view)
                }
            }
        }
    }

    private fun ensureAttachedView(): JarvisAmbientPillView? {
        val ctx = hostContext ?: return null
        val wm = windowManager ?: return null

        val existing = pillView
        if (existing != null && isAttachedToWindow) return existing

        val view = existing ?: JarvisAmbientPillView(ctx).also { pillView = it }
        val params = buildLayoutParams(ctx, wm)
        return runCatching {
            wm.addView(view, params)
            isAttachedToWindow = true
            view
        }.onFailure { err ->
            Log.w(TAG, "Unable to attach passive ambient pill: ${err.message}")
        }.getOrNull()
    }

    private fun removeViewFromWindow(view: JarvisAmbientPillView) {
        if (!isAttachedToWindow) return
        val wm = windowManager
        runCatching {
            wm?.removeViewImmediate(view)
        }
        isAttachedToWindow = false
    }

    private fun detachHostInternal() {
        collectJob?.cancel()
        collectJob = null
        rmsJob?.cancel()
        rmsJob = null
        pillView?.let { v ->
            v.stopImmediately()
            removeViewFromWindow(v)
        }
        pillView = null
        windowManager = null
        hostContext = null
    }

    private fun buildLayoutParams(ctx: Context, wm: WindowManager): WindowManager.LayoutParams {
        val density = ctx.resources.displayMetrics.density
        val topInsetPx = resolveTopSafeInsetPx(ctx, wm, density)

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topInsetPx + (6f * density).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            title = "JarvisAmbientPill"
        }
    }

    private fun resolveTopSafeInsetPx(ctx: Context, wm: WindowManager, density: Float): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = runCatching { wm.currentWindowMetrics }.getOrNull()
            if (metrics != null) {
                val insets = metrics.windowInsets
                val cutoutTop = insets.displayCutout?.safeInsetTop ?: 0
                val statusTop = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
                val top = maxOf(cutoutTop, statusTop)
                if (top > 0) return top
            }
        }
        val resId = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        val fallback = if (resId > 0) ctx.resources.getDimensionPixelSize(resId) else (36f * density).toInt()
        return fallback
    }

    companion object {
        private const val TAG = "JarvisAmbientPill"
    }
}
