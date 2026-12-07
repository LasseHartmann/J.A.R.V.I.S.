package com.jarvis.assistant.assist

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.data.SecureSettingsStore
import kotlinx.coroutines.CoroutineDispatcher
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
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Immutable snapshot of an active J.A.R.V.I.S. Floating Interactive Web App Window (v6.1.0).
 */
data class WebAppWindowSnapshot(
    val windowId: String,
    val title: String,
    val presetId: String,
    val rawHtml: String,
    val wrappedHtml: String,
    val configJson: String,
    val modelUsed: String,
    val revision: Int,
    val undoDepth: Int,
    val xPx: Int,
    val yPx: Int,
    val widthPx: Int,
    val heightPx: Int,
    val minimized: Boolean,
    val keyboardFocusable: Boolean,
    val reloadNonce: Int,
    val visible: Boolean = true
) {
    val canUndo: Boolean get() = undoDepth > 0
}

data class WebAppActionResult(
    val ok: Boolean,
    val message: String,
    val snapshot: WebAppWindowSnapshot? = null
)

/**
 * Thread-safe manager for J.A.R.V.I.S. v6.1.0 Floating Movable & Resizable Interactive Web App Windows.
 *
 * Hosts a sandboxed offline HTML5/CSS3/JS mini-app inside a Stark dark-glass overlay window via
 * `TYPE_ACCESSIBILITY_OVERLAY` (zero extra permissions when JarvisAccessibilityService is active),
 * with automatic `TYPE_APPLICATION_OVERLAY` fallback whenever `Settings.canDrawOverlays(context)`
 * is granted.
 *
 * Maintains a 10-step HTML undo history stack per window, supports all 10 built-in presets plus
 * custom Gemini-generated mini-apps, live drag-to-move, bottom-right corner drag-to-resize
 * (`220dp×220dp` up to `(screenW-16dp) × (screenH*0.82)`), smart keyboard focus toggle (`⌨`),
 * preset switcher, reload, and minimize-to-pill.
 */
class WebAppWindowManager(
    private val appContext: Context? = null,
    private val settingsStore: SecureSettingsStore? = null,
    private val uiDispatcher: CoroutineDispatcher? = null,
    private val screenMetricsProvider: (() -> ImageCanvasManager.ScreenMetricsSnapshot)? = null
) {

    private data class HtmlHistoryEntry(
        val title: String,
        val presetId: String,
        val rawHtml: String,
        val wrappedHtml: String,
        val configJson: String,
        val modelUsed: String
    )

    private class MutableWebAppSession(
        val windowId: String,
        var title: String,
        var presetId: String,
        var rawHtml: String,
        var wrappedHtml: String,
        var configJson: String,
        var modelUsed: String,
        val undoStack: ArrayDeque<HtmlHistoryEntry> = ArrayDeque(),
        var revision: Int = 1,
        var xPx: Int = 24,
        var yPx: Int = 140,
        var widthPx: Int = 900,
        var heightPx: Int = 1140,
        var minimized: Boolean = false,
        var keyboardFocusable: Boolean = false,
        var reloadNonce: Int = 1,
        var visible: Boolean = true
    ) {
        fun copyHistoryEntry(): HtmlHistoryEntry = HtmlHistoryEntry(
            title = title,
            presetId = presetId,
            rawHtml = rawHtml,
            wrappedHtml = wrappedHtml,
            configJson = configJson,
            modelUsed = modelUsed
        )

        fun toSnapshot(): WebAppWindowSnapshot = WebAppWindowSnapshot(
            windowId = windowId,
            title = title,
            presetId = presetId,
            rawHtml = rawHtml,
            wrappedHtml = wrappedHtml,
            configJson = configJson,
            modelUsed = modelUsed,
            revision = revision,
            undoDepth = undoStack.size,
            xPx = xPx,
            yPx = yPx,
            widthPx = widthPx,
            heightPx = heightPx,
            minimized = minimized,
            keyboardFocusable = keyboardFocusable,
            reloadNonce = reloadNonce,
            visible = visible
        )
    }

    private val lock = Any()
    private var uiScope: CoroutineScope? = null

    private val _activeWindow = MutableStateFlow<WebAppWindowSnapshot?>(null)
    val activeWindow: StateFlow<WebAppWindowSnapshot?> = _activeWindow.asStateFlow()

    private var session: MutableWebAppSession? = null

    @Volatile
    private var hostContext: Context? = null
    @Volatile
    private var hostWindowManager: WindowManager? = null
    @Volatile
    private var hostIsAccessibility: Boolean = false
    private var renderJob: Job? = null
    private var windowView: JarvisWebAppWindowView? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var windowAttached: Boolean = false
    @Volatile
    private var temporarilyHidden: Boolean = false

    fun currentSnapshot(): WebAppWindowSnapshot? = _activeWindow.value

    fun isHostAttached(): Boolean {
        if (hostWindowManager != null && hostContext != null) return true
        return canUseAppOverlayFallback()
    }

    fun isAccessibilityHostAttached(): Boolean = hostWindowManager != null && hostIsAccessibility

    private fun canUseAppOverlayFallback(): Boolean {
        val ctx = appContext ?: return false
        return runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)
    }

    fun attachWindowHost(
        windowManager: WindowManager,
        context: Context,
        isAccessibilityHost: Boolean = true
    ) {
        val scope = ensureUiScope()
        scope.launch {
            detachHostInternal()
            hostContext = context
            hostWindowManager = windowManager
            hostIsAccessibility = isAccessibilityHost
            startObserving(scope)
            Log.i(TAG, "Attached floating web app host (accessibility=$isAccessibilityHost)")
        }
    }

    fun detachWindowHost(context: Context? = null) {
        val scope = uiScope ?: return
        scope.launch {
            if (context == null || hostContext === context) {
                detachHostInternal()
                Log.i(TAG, "Detached floating web app host")
            }
        }
    }

    private fun ensureFallbackHostIfAvailable() {
        if (hostWindowManager != null && hostContext != null) return
        val ctx = appContext ?: return
        if (!canUseAppOverlayFallback()) return
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        attachWindowHost(wm, ctx, isAccessibilityHost = false)
    }

    suspend fun <T> withTemporarilyHidden(block: suspend () -> T): T {
        val hadAttached = windowAttached && windowView != null
        if (!hadAttached) return block()
        val mainDisp = uiDispatcher ?: Dispatchers.Main.immediate
        temporarilyHidden = true
        runCatching {
            withContext(mainDisp) {
                windowView?.visibility = View.INVISIBLE
                windowView?.alpha = 0f
            }
        }
        delay(120L)
        return try {
            block()
        } finally {
            temporarilyHidden = false
            runCatching {
                withContext(mainDisp) {
                    if (windowAttached && session != null && session?.visible == true) {
                        windowView?.alpha = 1f
                        windowView?.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    /**
     * Opens one of the 10 built-in Stark interactive mini-app presets with optional `configJson`.
     */
    fun openPreset(
        presetId: String,
        configJson: String = "",
        title: String = "",
        position: String? = "top_right",
        widthDp: Int? = null,
        heightDp: Int? = null,
        windowId: String? = null
    ): WebAppActionResult {
        val spec = WebAppPresets.resolvePreset(presetId)
            ?: return WebAppActionResult(
                false,
                "Unknown web app preset '$presetId'. Available presets: ${WebAppPresets.PRESET_IDS.joinToString(", ")}."
            )
        val rawHtml = WebAppPresets.getRawPresetHtml(spec.id)
            ?: return WebAppActionResult(false, "Preset '${spec.id}' HTML template unavailable.")

        val cleanConfig = WebAppHtmlSanitizer.normalizeConfigJson(configJson)
        val accentHex = activeThemeAccentHex()
        val wrapped = WebAppHtmlSanitizer.wrapWebAppHtml(rawHtml, accentHex = accentHex, configJson = cleanConfig)
        val cleanTitle = title.trim().ifBlank { "${spec.icon} ${spec.title}" }

        val snap = openSessionInternal(
            title = cleanTitle,
            presetId = spec.id,
            rawHtml = rawHtml,
            wrappedHtml = wrapped,
            configJson = cleanConfig,
            modelUsed = "",
            position = position,
            widthDp = widthDp ?: spec.defaultWidthDp,
            heightDp = heightDp ?: spec.defaultHeightDp,
            windowId = windowId
        )
        return WebAppActionResult(
            ok = true,
            message = "Opened interactive web app '${snap.title}' (preset=${spec.id}) [window_id=${snap.windowId}].",
            snapshot = snap
        )
    }

    /**
     * Opens a custom HTML5/CSS3/JS interactive mini-app (direct HTML or Gemini-generated).
     */
    fun openCustomHtml(
        rawHtml: String,
        title: String = "",
        configJson: String = "",
        modelUsed: String = "",
        position: String? = "top_right",
        widthDp: Int? = null,
        heightDp: Int? = null,
        windowId: String? = null
    ): WebAppActionResult {
        val sanitized = WebAppHtmlSanitizer.sanitizeRawHtml(rawHtml)
        if (sanitized.isBlank()) {
            return WebAppActionResult(false, "Cannot open empty HTML in floating web app window.")
        }
        val cleanConfig = WebAppHtmlSanitizer.normalizeConfigJson(configJson)
        val accentHex = activeThemeAccentHex()
        val wrapped = WebAppHtmlSanitizer.wrapWebAppHtml(sanitized, accentHex = accentHex, configJson = cleanConfig)
        val cleanTitle = title.trim().ifBlank { "J.A.R.V.I.S. Mini-App" }

        val snap = openSessionInternal(
            title = cleanTitle,
            presetId = "",
            rawHtml = sanitized,
            wrappedHtml = wrapped,
            configJson = cleanConfig,
            modelUsed = modelUsed,
            position = position,
            widthDp = widthDp ?: DEFAULT_WINDOW_WIDTH_DP,
            heightDp = heightDp ?: DEFAULT_WINDOW_HEIGHT_DP,
            windowId = windowId
        )
        return WebAppActionResult(
            ok = true,
            message = "Opened custom interactive web app '${snap.title}' [window_id=${snap.windowId}].",
            snapshot = snap
        )
    }

    private fun openSessionInternal(
        title: String,
        presetId: String,
        rawHtml: String,
        wrappedHtml: String,
        configJson: String,
        modelUsed: String,
        position: String?,
        widthDp: Int,
        heightDp: Int,
        windowId: String?
    ): WebAppWindowSnapshot {
        val metrics = resolveScreenMetrics()
        val density = metrics.density
        val minW = (MIN_WINDOW_WIDTH_DP * density).roundToInt()
        val minH = (MIN_WINDOW_HEIGHT_DP * density).roundToInt()
        val maxW = (metrics.widthPx - (16f * density).roundToInt()).coerceAtLeast(minW)
        val maxH = (metrics.heightPx * MAX_HEIGHT_FRACTION).roundToInt().coerceAtLeast(minH)

        val desiredW = (widthDp.coerceIn(MIN_WINDOW_WIDTH_DP, 640) * density).roundToInt()
        val desiredH = (heightDp.coerceIn(MIN_WINDOW_HEIGHT_DP, 860) * density).roundToInt()

        val bounds = ImageCanvasEngine.resolvePositionBounds(
            position = position ?: "top_right",
            widthPx = desiredW,
            heightPx = desiredH,
            screenWidthPx = metrics.widthPx,
            screenHeightPx = metrics.heightPx,
            minWidthPx = minW,
            minHeightPx = minH,
            maxWidthPx = maxW,
            maxHeightPx = maxH,
            topInsetPx = metrics.topInsetPx,
            bottomInsetPx = metrics.bottomInsetPx,
            edgeMarginPx = (10f * density).roundToInt()
        )
        val cleanId = windowId?.trim()?.takeIf { it.isNotBlank() } ?: "app_${UUID.randomUUID().toString().take(8)}"

        val snap = synchronized(lock) {
            val created = MutableWebAppSession(
                windowId = cleanId,
                title = title,
                presetId = presetId,
                rawHtml = rawHtml,
                wrappedHtml = wrappedHtml,
                configJson = configJson,
                modelUsed = modelUsed,
                revision = 1,
                xPx = bounds.xPx,
                yPx = bounds.yPx,
                widthPx = bounds.widthPx,
                heightPx = bounds.heightPx,
                minimized = false,
                keyboardFocusable = false,
                reloadNonce = 1,
                visible = true
            )
            session = created
            created.toSnapshot().also { _activeWindow.value = it }
        }
        ensureFallbackHostIfAvailable()
        return snap
    }

    /**
     * Updates the active window's HTML (pushing the previous version onto the 10-step undo history).
     */
    fun updateHtml(
        rawHtml: String,
        title: String? = null,
        configJson: String? = null,
        modelUsed: String? = null,
        windowId: String? = null
    ): WebAppActionResult {
        val sanitized = WebAppHtmlSanitizer.sanitizeRawHtml(rawHtml)
        if (sanitized.isBlank()) {
            return WebAppActionResult(false, "Cannot update web app window with empty HTML.")
        }
        val accentHex = activeThemeAccentHex()
        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return WebAppActionResult(false, noActiveWindowMessage(windowId))
            pushUndoLocked(s, s.copyHistoryEntry())
            val nextConfig = if (configJson != null) WebAppHtmlSanitizer.normalizeConfigJson(configJson) else s.configJson
            val wrapped = WebAppHtmlSanitizer.wrapWebAppHtml(sanitized, accentHex = accentHex, configJson = nextConfig)
            s.rawHtml = sanitized
            s.wrappedHtml = wrapped
            s.configJson = nextConfig
            if (!title.isNullOrBlank()) s.title = title.trim()
            if (!modelUsed.isNullOrBlank()) s.modelUsed = modelUsed.trim()
            s.presetId = ""
            s.revision++
            s.minimized = false
            s.toSnapshot().also { _activeWindow.value = it }
        }
        return WebAppActionResult(
            ok = true,
            message = "Updated interactive web app '${snap.title}' [rev=${snap.revision}, undo=${snap.undoDepth}].",
            snapshot = snap
        )
    }

    /**
     * Reverts the active floating web app to its previous HTML/preset state (up to 10 steps).
     */
    fun undo(windowId: String? = null): WebAppActionResult {
        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return WebAppActionResult(false, noActiveWindowMessage(windowId))
            if (s.undoStack.isEmpty()) {
                return WebAppActionResult(false, "Nothing to undo on '${s.title}'.", s.toSnapshot())
            }
            val prev = s.undoStack.removeLast()
            s.title = prev.title
            s.presetId = prev.presetId
            s.rawHtml = prev.rawHtml
            s.wrappedHtml = prev.wrappedHtml
            s.configJson = prev.configJson
            s.modelUsed = prev.modelUsed
            s.revision++
            s.toSnapshot().also { _activeWindow.value = it }
        }
        return WebAppActionResult(
            ok = true,
            message = "Undid last change on '${snap.title}' [rev=${snap.revision}, undo=${snap.undoDepth}].",
            snapshot = snap
        )
    }

    /**
     * Switches the active floating web app to another built-in preset (recording an undo snapshot).
     */
    fun switchPreset(
        presetId: String,
        configJson: String = "",
        title: String = "",
        windowId: String? = null
    ): WebAppActionResult {
        val spec = WebAppPresets.resolvePreset(presetId)
            ?: return WebAppActionResult(
                false,
                "Unknown web app preset '$presetId'. Available presets: ${WebAppPresets.PRESET_IDS.joinToString(", ")}."
            )
        val rawHtml = WebAppPresets.getRawPresetHtml(spec.id)
            ?: return WebAppActionResult(false, "Preset '${spec.id}' HTML template unavailable.")

        val cleanConfig = WebAppHtmlSanitizer.normalizeConfigJson(configJson)
        val accentHex = activeThemeAccentHex()
        val wrapped = WebAppHtmlSanitizer.wrapWebAppHtml(rawHtml, accentHex = accentHex, configJson = cleanConfig)
        val cleanTitle = title.trim().ifBlank { "${spec.icon} ${spec.title}" }

        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return openPreset(
                    presetId = spec.id,
                    configJson = cleanConfig,
                    title = cleanTitle,
                    windowId = windowId
                )
            pushUndoLocked(s, s.copyHistoryEntry())
            s.title = cleanTitle
            s.presetId = spec.id
            s.rawHtml = rawHtml
            s.wrappedHtml = wrapped
            s.configJson = cleanConfig
            s.modelUsed = ""
            s.revision++
            s.minimized = false
            s.toSnapshot().also { _activeWindow.value = it }
        }
        return WebAppActionResult(
            ok = true,
            message = "Switched web app window to '${snap.title}' (preset=${spec.id}) [rev=${snap.revision}].",
            snapshot = snap
        )
    }

    fun moveWindow(
        xPx: Int? = null,
        yPx: Int? = null,
        position: String? = null,
        windowId: String? = null
    ): WebAppActionResult {
        val metrics = resolveScreenMetrics()
        val density = metrics.density
        val minW = (MIN_WINDOW_WIDTH_DP * density).roundToInt()
        val minH = (MIN_WINDOW_HEIGHT_DP * density).roundToInt()
        val maxW = (metrics.widthPx - (16f * density).roundToInt()).coerceAtLeast(minW)
        val maxH = (metrics.heightPx * MAX_HEIGHT_FRACTION).roundToInt().coerceAtLeast(minH)

        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return WebAppActionResult(false, noActiveWindowMessage(windowId))
            val bounds = if (!position.isNullOrBlank()) {
                ImageCanvasEngine.resolvePositionBounds(
                    position = position,
                    widthPx = s.widthPx,
                    heightPx = s.heightPx,
                    screenWidthPx = metrics.widthPx,
                    screenHeightPx = metrics.heightPx,
                    minWidthPx = minW,
                    minHeightPx = minH,
                    maxWidthPx = maxW,
                    maxHeightPx = maxH,
                    topInsetPx = metrics.topInsetPx,
                    bottomInsetPx = metrics.bottomInsetPx,
                    edgeMarginPx = (10f * density).roundToInt()
                )
            } else {
                ImageCanvasEngine.clampWindowBounds(
                    xPx = xPx ?: s.xPx,
                    yPx = yPx ?: s.yPx,
                    widthPx = s.widthPx,
                    heightPx = s.heightPx,
                    screenWidthPx = metrics.widthPx,
                    screenHeightPx = metrics.heightPx,
                    minWidthPx = minW,
                    minHeightPx = minH,
                    maxWidthPx = maxW,
                    maxHeightPx = maxH,
                    topInsetPx = metrics.topInsetPx,
                    bottomInsetPx = metrics.bottomInsetPx,
                    edgeMarginPx = (8f * density).roundToInt()
                )
            }
            s.xPx = bounds.xPx
            s.yPx = bounds.yPx
            s.widthPx = bounds.widthPx
            s.heightPx = bounds.heightPx
            s.toSnapshot().also { _activeWindow.value = it }
        }
        return WebAppActionResult(
            ok = true,
            message = "Moved web app window '${snap.title}' to (${snap.xPx}, ${snap.yPx}).",
            snapshot = snap
        )
    }

    fun resizeWindow(
        widthPx: Int? = null,
        heightPx: Int? = null,
        widthDp: Int? = null,
        heightDp: Int? = null,
        sizePreset: String? = null,
        windowId: String? = null
    ): WebAppActionResult {
        val metrics = resolveScreenMetrics()
        val density = metrics.density
        val minW = (MIN_WINDOW_WIDTH_DP * density).roundToInt()
        val minH = (MIN_WINDOW_HEIGHT_DP * density).roundToInt()
        val maxW = (metrics.widthPx - (16f * density).roundToInt()).coerceAtLeast(minW)
        val maxH = (metrics.heightPx * MAX_HEIGHT_FRACTION).roundToInt().coerceAtLeast(minH)

        val preset = resolveWebAppSizePresetDp(sizePreset)
        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return WebAppActionResult(false, noActiveWindowMessage(windowId))
            val desiredW = when {
                widthPx != null && widthPx > 0 -> widthPx
                widthDp != null && widthDp > 0 -> (widthDp * density).roundToInt()
                preset != null -> (preset.first * density).roundToInt()
                else -> s.widthPx
            }
            val desiredH = when {
                heightPx != null && heightPx > 0 -> heightPx
                heightDp != null && heightDp > 0 -> (heightDp * density).roundToInt()
                preset != null -> (preset.second * density).roundToInt()
                else -> s.heightPx
            }
            val clamped = ImageCanvasEngine.clampWindowBounds(
                xPx = s.xPx,
                yPx = s.yPx,
                widthPx = desiredW,
                heightPx = desiredH,
                screenWidthPx = metrics.widthPx,
                screenHeightPx = metrics.heightPx,
                minWidthPx = minW,
                minHeightPx = minH,
                maxWidthPx = maxW,
                maxHeightPx = maxH,
                topInsetPx = metrics.topInsetPx,
                bottomInsetPx = metrics.bottomInsetPx,
                edgeMarginPx = (8f * density).roundToInt()
            )
            s.xPx = clamped.xPx
            s.yPx = clamped.yPx
            s.widthPx = clamped.widthPx
            s.heightPx = clamped.heightPx
            s.minimized = false
            s.toSnapshot().also { _activeWindow.value = it }
        }
        return WebAppActionResult(
            ok = true,
            message = "Resized web app window '${snap.title}' to ${snap.widthPx}x${snap.heightPx}px.",
            snapshot = snap
        )
    }

    fun reload(windowId: String? = null): WebAppActionResult {
        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return WebAppActionResult(false, noActiveWindowMessage(windowId))
            s.reloadNonce++
            s.toSnapshot().also { _activeWindow.value = it }
        }
        return WebAppActionResult(
            ok = true,
            message = "Reloaded web app '${snap.title}'.",
            snapshot = snap
        )
    }

    fun setMinimized(minimized: Boolean, windowId: String? = null): WebAppActionResult {
        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return WebAppActionResult(false, noActiveWindowMessage(windowId))
            s.minimized = minimized
            if (minimized) s.keyboardFocusable = false
            s.toSnapshot().also { _activeWindow.value = it }
        }
        return WebAppActionResult(
            ok = true,
            message = if (minimized) "Minimized web app '${snap.title}' to floating pill." else "Expanded web app '${snap.title}'.",
            snapshot = snap
        )
    }

    fun setKeyboardFocusable(focusable: Boolean, windowId: String? = null): WebAppActionResult {
        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return WebAppActionResult(false, noActiveWindowMessage(windowId))
            s.keyboardFocusable = focusable && !s.minimized
            s.toSnapshot().also { _activeWindow.value = it }
        }
        return WebAppActionResult(
            ok = true,
            message = if (snap.keyboardFocusable) "Keyboard input enabled for '${snap.title}'." else "Keyboard focus released back to underlying app.",
            snapshot = snap
        )
    }

    fun toggleKeyboardFocusable(windowId: String? = null): WebAppActionResult {
        val current = synchronized(lock) { resolveSessionLocked(windowId)?.keyboardFocusable ?: false }
        return setKeyboardFocusable(!current, windowId)
    }

    internal fun commitTouchBounds(xPx: Int, yPx: Int, widthPx: Int, heightPx: Int) {
        synchronized(lock) {
            val s = session ?: return
            s.xPx = xPx
            s.yPx = yPx
            if (!s.minimized) {
                s.widthPx = widthPx
                s.heightPx = heightPx
            }
            _activeWindow.value = s.toSnapshot()
        }
    }

    fun close(windowId: String? = null): Boolean {
        return synchronized(lock) {
            val s = session ?: return false
            if (!windowId.isNullOrBlank() && s.windowId != windowId.trim()) {
                return false
            }
            session = null
            _activeWindow.value = null
            true
        }
    }

    private fun pushUndoLocked(s: MutableWebAppSession, entry: HtmlHistoryEntry) {
        while (s.undoStack.size >= MAX_HISTORY_DEPTH) {
            s.undoStack.removeFirst()
        }
        s.undoStack.addLast(entry)
    }

    private fun resolveSessionLocked(windowId: String?): MutableWebAppSession? {
        val s = session ?: return null
        val target = windowId?.trim().orEmpty()
        return if (target.isEmpty() || s.windowId == target) s else null
    }

    private fun noActiveWindowMessage(windowId: String?): String =
        if (windowId.isNullOrBlank()) {
            "No floating web app window is currently open. Call open_web_app_window first."
        } else {
            "No active web app window matched '$windowId'."
        }

    private fun activeThemeAccentHex(): String {
        val argb = settingsStore?.current()?.hudColorTheme?.primaryArgb ?: HudColorTheme.JARVIS_AMBER.primaryArgb
        return VisualOverlayColors.toHexRgb(argb)
    }

    internal fun resolveScreenMetrics(): ImageCanvasManager.ScreenMetricsSnapshot {
        screenMetricsProvider?.invoke()?.let { return it }
        val ctx = hostContext ?: appContext
        val wm = hostWindowManager ?: (ctx?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
        if (ctx != null) {
            val dm = ctx.resources.displayMetrics
            val density = dm.density.coerceAtLeast(1f)
            var w = dm.widthPixels
            var h = dm.heightPixels
            var topInset = (36f * density).roundToInt()
            var bottomInset = (24f * density).roundToInt()
            if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    val m = wm.currentWindowMetrics
                    w = m.bounds.width().coerceAtLeast(320)
                    h = m.bounds.height().coerceAtLeast(480)
                    val ins = m.windowInsets
                    val cutTop = ins.displayCutout?.safeInsetTop ?: 0
                    val statusTop = ins.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
                    topInset = maxOf(cutTop, statusTop, (24f * density).roundToInt())
                    val cutBot = ins.displayCutout?.safeInsetBottom ?: 0
                    val navBot = ins.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
                    bottomInset = maxOf(cutBot, navBot, (12f * density).roundToInt())
                }
            }
            return ImageCanvasManager.ScreenMetricsSnapshot(w, h, density, topInset, bottomInset)
        }
        return ImageCanvasManager.ScreenMetricsSnapshot(1080, 2400, 3f, 96, 72)
    }

    // -------------------------------------------------------------------------
    // WindowManager Overlay Lifecycle
    // -------------------------------------------------------------------------

    private fun ensureUiScope(): CoroutineScope {
        val existing = uiScope
        if (existing != null) return existing
        val created = CoroutineScope(SupervisorJob() + (uiDispatcher ?: Dispatchers.Main.immediate))
        uiScope = created
        return created
    }

    private var hyperIslandPrimaryFlow: StateFlow<Boolean> = MutableStateFlow(false)

    fun bindHyperIslandPrimary(flow: StateFlow<Boolean>) {
        hyperIslandPrimaryFlow = flow
    }

    private fun startObserving(scope: CoroutineScope) {
        renderJob?.cancel()
        val themeFlow = settingsStore?.settings
        renderJob = scope.launch {
            if (themeFlow != null) {
                combine(activeWindow, themeFlow, hyperIslandPrimaryFlow) { snap, settings, islandPrimary ->
                    Triple(snap, settings.hudColorTheme, islandPrimary)
                }.collectLatest { (snap, theme, islandPrimary) ->
                    renderWindow(snap, theme, hyperIslandPrimary = islandPrimary)
                }
            } else {
                combine(activeWindow, hyperIslandPrimaryFlow) { snap, islandPrimary ->
                    snap to islandPrimary
                }.collectLatest { (snap, islandPrimary) ->
                    renderWindow(snap, HudColorTheme.JARVIS_AMBER, hyperIslandPrimary = islandPrimary)
                }
            }
        }
    }

    private fun renderWindow(
        snap: WebAppWindowSnapshot?,
        theme: HudColorTheme,
        hyperIslandPrimary: Boolean = false
    ) {
        val ctx = hostContext ?: return
        val wm = hostWindowManager ?: return
        if (snap == null || !snap.visible || (snap.minimized && hyperIslandPrimary)) {
            detachWindowView()
            return
        }

        val view = ensureWindowAttached(ctx, wm, snap) ?: return
        val params = windowParams
        if (params != null && windowAttached) {
            val targetW = if (snap.minimized) WindowManager.LayoutParams.WRAP_CONTENT else snap.widthPx
            val targetH = if (snap.minimized) WindowManager.LayoutParams.WRAP_CONTENT else snap.heightPx
            val targetFlags = computeLayoutFlags(snap.keyboardFocusable && !snap.minimized)
            val targetSoftInput = if (snap.keyboardFocusable && !snap.minimized) {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
            }
            if (params.x != snap.xPx ||
                params.y != snap.yPx ||
                params.width != targetW ||
                params.height != targetH ||
                params.flags != targetFlags ||
                params.softInputMode != targetSoftInput
            ) {
                params.x = snap.xPx
                params.y = snap.yPx
                params.width = targetW
                params.height = targetH
                params.flags = targetFlags
                params.softInputMode = targetSoftInput
                runCatching { wm.updateViewLayout(view, params) }
            }
        }
        if (!temporarilyHidden) {
            view.alpha = 1f
            view.visibility = View.VISIBLE
        }
        view.renderSnapshot(snap, theme)
    }

    private fun ensureWindowAttached(
        ctx: Context,
        wm: WindowManager,
        snap: WebAppWindowSnapshot
    ): JarvisWebAppWindowView? {
        val existing = windowView
        if (existing != null && windowAttached) return existing

        val params = buildWindowLayoutParams(snap)
        val view = existing ?: JarvisWebAppWindowView(
            context = ctx,
            manager = this,
            windowManager = wm,
            layoutParamsProvider = { windowParams }
        ).also { windowView = it }

        return runCatching {
            wm.addView(view, params)
            windowParams = params
            windowAttached = true
            Log.i(TAG, "Attached JarvisWebAppWindowView (type=${params.type}, ${params.width}x${params.height})")
            view
        }.onFailure { err ->
            Log.w(TAG, "Unable to attach floating web app window: ${err.message}")
        }.getOrNull()
    }

    private fun detachWindowView() {
        val view = windowView ?: return
        if (windowAttached) {
            runCatching { hostWindowManager?.removeViewImmediate(view) }
            windowAttached = false
        }
        windowParams = null
    }

    private fun detachHostInternal() {
        renderJob?.cancel()
        renderJob = null
        detachWindowView()
        windowView?.releaseResources()
        windowView = null
        hostWindowManager = null
        hostContext = null
        hostIsAccessibility = false
    }

    private fun computeLayoutFlags(focusable: Boolean): Int {
        return if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
    }

    private fun buildWindowLayoutParams(snap: WebAppWindowSnapshot): WindowManager.LayoutParams {
        val overlayType = if (hostIsAccessibility) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val focusable = snap.keyboardFocusable && !snap.minimized
        return WindowManager.LayoutParams(
            if (snap.minimized) WindowManager.LayoutParams.WRAP_CONTENT else snap.widthPx,
            if (snap.minimized) WindowManager.LayoutParams.WRAP_CONTENT else snap.heightPx,
            overlayType,
            computeLayoutFlags(focusable),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = snap.xPx
            y = snap.yPx
            if (focusable) {
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            title = "JarvisWebAppWindow"
        }
    }

    companion object {
        private const val TAG = "JarvisWebApp"
        const val MAX_HISTORY_DEPTH = 10
        const val MIN_WINDOW_WIDTH_DP = 220
        const val MIN_WINDOW_HEIGHT_DP = 220
        const val DEFAULT_WINDOW_WIDTH_DP = 310
        const val DEFAULT_WINDOW_HEIGHT_DP = 390
        const val MAX_HEIGHT_FRACTION = 0.82f

        fun resolveWebAppSizePresetDp(sizePreset: String?): Pair<Int, Int>? =
            when (sizePreset?.trim()?.lowercase()?.replace('-', '_')) {
                "small", "compact", "mini" -> 240 to 280
                "medium", "default", "normal" -> 310 to 390
                "large", "big" -> 360 to 500
                "wide" -> 380 to 340
                "tall" -> 300 to 560
                "max", "full" -> 420 to 680
                else -> null
            }
    }
}

/**
 * Stark dark-glass Movable & Resizable Floating Interactive Web App Window View (v6.1.0).
 *
 * - Drag top header bar -> live `WindowManager.updateViewLayout()` clamped inside screen bounds
 * - Drag bottom-right tactile `32dp×32dp` resize grip -> live width/height resize between
 *   `220dp×220dp` and `(screenW-16dp) × (screenH*0.82)`
 * - Sandboxed offline `WebView` (`https://jarvis.local/`, `blockNetworkLoads = true`,
 *   zero file/content/DOM-storage access, strict non-`jarvis.local` navigation blocking)
 * - Smart Keyboard Input Toggle (`⌨`) switching `FLAG_NOT_FOCUSABLE` dynamically
 * - Compact Header Controls: Preset Switcher (`⊞`), Keyboard (`⌨`), Reload (`↻`), Minimize (`—`), Close (`×`)
 */
@SuppressLint("ViewConstructor", "SetJavaScriptEnabled", "ClickableViewAccessibility")
class JarvisWebAppWindowView(
    context: Context,
    private val manager: WebAppWindowManager,
    private val windowManager: WindowManager,
    private val layoutParamsProvider: () -> WindowManager.LayoutParams?
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var currentSnapshot: WebAppWindowSnapshot? = null
    private var currentTheme: HudColorTheme = HudColorTheme.JARVIS_AMBER
    private var lastLoadedKey: String = ""
    private var presetDrawerOpen: Boolean = false

    // Expanded dark-glass card
    private val expandedCard: FrameLayout
    private val expandedBg: GradientDrawable
    private val headerBar: LinearLayout
    private val headerDot: View
    private val titleView: TextView
    private val presetBtn: TextView
    private val presetBtnBg: GradientDrawable
    private val keyboardBtn: TextView
    private val keyboardBtnBg: GradientDrawable
    private val presetDrawer: HorizontalScrollView
    private val presetChipsRow: LinearLayout
    private val webView: WebView
    private val resizeGripView: WebAppResizeGripView

    // Minimized floating pill
    private val minimizedPill: LinearLayout
    private val minimizedBg: GradientDrawable
    private val miniDot: View
    private val miniTitleView: TextView

    init {
        val pad = (2f * density).roundToInt()
        setPadding(pad, pad, pad, pad)

        // ----- EXPANDED CARD -----
        expandedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 15f * density
            setColor(0xEB080B12.toInt())
            setStroke((1.35f * density).roundToInt().coerceAtLeast(1), 0xB8F0B44C.toInt())
        }
        expandedCard = FrameLayout(context).apply {
            background = expandedBg
            elevation = 10f * density
            clipToOutline = true
        }

        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // 1. Draggable Top Header Bar
        headerBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x28FFFFFF)
            setPadding((9f * density).roundToInt(), (6f * density).roundToInt(), (6f * density).roundToInt(), (6f * density).roundToInt())
            setOnTouchListener(createWindowDragTouchListener(allowTapRestore = false))
        }

        headerDot = View(context).apply {
            val sz = (7f * density).roundToInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginEnd = (6f * density).roundToInt() }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFFFF3D6.toInt())
            }
        }

        titleView = TextView(context).apply {
            text = "J.A.R.V.I.S. App"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFF4F7FB.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        presetBtnBg = createHeaderBtnBg(false)
        presetBtn = createHeaderButton("⊞", "Switch web app preset", presetBtnBg) {
            presetDrawerOpen = !presetDrawerOpen
            presetDrawer.visibility = if (presetDrawerOpen) View.VISIBLE else View.GONE
            refreshHeaderToggleStates()
        }.apply {
            setOnLongClickListener {
                val nextId = WebAppPresets.nextPresetId(currentSnapshot?.presetId)
                manager.switchPreset(nextId)
                true
            }
        }

        keyboardBtnBg = createHeaderBtnBg(false)
        keyboardBtn = createHeaderButton("⌨", "Toggle keyboard input", keyboardBtnBg) {
            manager.toggleKeyboardFocusable()
        }

        val reloadBtn = createHeaderButton("↻", "Reload web app") {
            manager.reload()
        }
        val minBtn = createHeaderButton("—", "Minimize web app") {
            manager.setMinimized(true)
        }
        val closeBtn = createHeaderButton("×", "Close web app") {
            manager.close()
        }

        headerBar.addView(headerDot)
        headerBar.addView(titleView)
        headerBar.addView(presetBtn)
        headerBar.addView(keyboardBtn)
        headerBar.addView(reloadBtn)
        headerBar.addView(minBtn)
        headerBar.addView(closeBtn)
        contentCol.addView(headerBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 2. Collapsible In-Window Preset Switcher Drawer (safe over TYPE_ACCESSIBILITY_OVERLAY)
        presetChipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((7f * density).roundToInt(), (5f * density).roundToInt(), (7f * density).roundToInt(), (5f * density).roundToInt())
        }
        for (spec in WebAppPresets.ALL_PRESETS) {
            val chip = TextView(context).apply {
                text = "${spec.icon} ${spec.title}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(0xFFF4F7FB.toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 9f * density
                    setColor(0x28FFFFFF)
                    setStroke((0.8f * density).roundToInt().coerceAtLeast(1), 0x48FFFFFF)
                }
                setPadding((8f * density).roundToInt(), (4f * density).roundToInt(), (8f * density).roundToInt(), (4f * density).roundToInt())
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = (5f * density).roundToInt()
                }
                setOnClickListener {
                    presetDrawerOpen = false
                    presetDrawer.visibility = View.GONE
                    refreshHeaderToggleStates()
                    manager.switchPreset(spec.id)
                }
            }
            presetChipsRow.addView(chip)
        }
        presetDrawer = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(0x38000000)
            visibility = View.GONE
            addView(presetChipsRow)
        }
        contentCol.addView(presetDrawer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 3. Sandboxed Offline WebView
        webView = WebView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                blockNetworkLoads = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                mediaPlaybackRequiresUserGesture = false
                builtInZoomControls = false
                displayZoomControls = false
                setSupportZoom(false)
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val host = request?.url?.host?.lowercase().orEmpty()
                    return host != "jarvis.local"
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url ?: return blockedResponse()
                    val scheme = uri.scheme?.lowercase().orEmpty()
                    val host = uri.host?.lowercase().orEmpty()
                    if (scheme == "data" || scheme == "blob") return null
                    if (scheme == "https" && host == "jarvis.local") return null
                    return blockedResponse()
                }

                private fun blockedResponse(): WebResourceResponse =
                    WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
        }
        contentCol.addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        expandedCard.addView(contentCol)

        // 4. Tactile 32dp x 32dp Bottom-Right Corner Resize Grip
        val gripSize = (32f * density).roundToInt()
        resizeGripView = WebAppResizeGripView(context).apply {
            contentDescription = "Drag to resize web app window"
            layoutParams = LayoutParams(gripSize, gripSize).apply {
                gravity = Gravity.BOTTOM or Gravity.END
            }
            setOnTouchListener(createResizeTouchListener())
        }
        expandedCard.addView(resizeGripView)
        addView(expandedCard, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // ----- MINIMIZED FLOATING PILL -----
        minimizedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 22f * density
            setColor(0xEB080B12.toInt())
            setStroke((1.35f * density).roundToInt().coerceAtLeast(1), 0xCCF0B44C.toInt())
        }
        minimizedPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = minimizedBg
            elevation = 8f * density
            setPadding((10f * density).roundToInt(), (6f * density).roundToInt(), (8f * density).roundToInt(), (6f * density).roundToInt())
            visibility = View.GONE
            setOnTouchListener(createWindowDragTouchListener(allowTapRestore = true))
        }
        miniDot = View(context).apply {
            val sz = (8f * density).roundToInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginEnd = (7f * density).roundToInt() }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFF0B44C.toInt())
            }
        }
        miniTitleView = TextView(context).apply {
            text = "App"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFF4F7FB.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = (128f * density).roundToInt()
        }
        val expandHint = TextView(context).apply {
            text = "⤢"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(0xFFF0B44C.toInt())
            setPadding((7f * density).roundToInt(), 0, (4f * density).roundToInt(), 0)
        }
        val miniClose = createHeaderButton("×", "Close web app") { manager.close() }
        minimizedPill.addView(miniDot)
        minimizedPill.addView(miniTitleView)
        minimizedPill.addView(expandHint)
        minimizedPill.addView(miniClose)
        addView(minimizedPill, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev?.actionMasked == MotionEvent.ACTION_OUTSIDE && currentSnapshot?.keyboardFocusable == true) {
            hideSoftKeyboard()
            manager.setKeyboardFocusable(false)
        }
        return super.dispatchTouchEvent(ev)
    }

    fun renderSnapshot(snap: WebAppWindowSnapshot, theme: HudColorTheme) {
        val prevFocusable = currentSnapshot?.keyboardFocusable == true
        currentSnapshot = snap
        currentTheme = theme

        val accent = theme.primaryArgb
        val highlight = theme.accentArgb
        expandedBg.setStroke((1.35f * density).roundToInt().coerceAtLeast(1), ImageCanvasEngine.withAlpha(accent, 190))
        minimizedBg.setStroke((1.35f * density).roundToInt().coerceAtLeast(1), ImageCanvasEngine.withAlpha(accent, 210))
        (headerDot.background as? GradientDrawable)?.setColor(highlight)
        (miniDot.background as? GradientDrawable)?.setColor(accent)
        resizeGripView.setAccentColor(accent)
        refreshHeaderToggleStates()

        titleView.text = snap.title
        miniTitleView.text = snap.title

        if (snap.minimized) {
            expandedCard.visibility = View.GONE
            minimizedPill.visibility = View.VISIBLE
            if (prevFocusable) hideSoftKeyboard()
        } else {
            minimizedPill.visibility = View.GONE
            expandedCard.visibility = View.VISIBLE
            if (snap.keyboardFocusable && !prevFocusable) {
                webView.isFocusable = true
                webView.isFocusableInTouchMode = true
                webView.requestFocus()
            } else if (!snap.keyboardFocusable && prevFocusable) {
                hideSoftKeyboard()
            }
        }

        val themeHex = VisualOverlayColors.toHexRgb(accent)
        val loadKey = "${snap.windowId}:${snap.revision}:${snap.reloadNonce}:$themeHex"
        if (loadKey != lastLoadedKey) {
            lastLoadedKey = loadKey
            val themedHtml = WebAppHtmlSanitizer.wrapWebAppHtml(
                rawHtml = snap.rawHtml,
                accentHex = themeHex,
                configJson = snap.configJson
            )
            webView.loadDataWithBaseURL("https://jarvis.local/", themedHtml, "text/html", "utf-8", null)
        }
    }

    fun releaseResources() {
        hideSoftKeyboard()
        runCatching {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.removeAllViews()
            webView.destroy()
        }
        lastLoadedKey = ""
    }

    private fun hideSoftKeyboard() {
        runCatching {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(windowToken, 0)
        }
    }

    private fun refreshHeaderToggleStates() {
        val accent = currentTheme.primaryArgb
        val kbdOn = currentSnapshot?.keyboardFocusable == true
        styleHeaderToggle(keyboardBtn, keyboardBtnBg, kbdOn, accent)
        styleHeaderToggle(presetBtn, presetBtnBg, presetDrawerOpen, accent)
    }

    private fun styleHeaderToggle(btn: TextView, bg: GradientDrawable, active: Boolean, accent: Int) {
        if (active) {
            bg.setColor(ImageCanvasEngine.withAlpha(accent, 210))
            btn.setTextColor(0xFF080B12.toInt())
        } else {
            bg.setColor(0x28FFFFFF)
            btn.setTextColor(0xFFE2E8F0.toInt())
        }
    }

    private fun createHeaderBtnBg(active: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(if (active) 0xCCF0B44C.toInt() else 0x28FFFFFF)
    }

    private fun createHeaderButton(
        label: String,
        desc: String,
        bg: GradientDrawable = createHeaderBtnBg(false),
        onClick: () -> Unit
    ): TextView {
        val sz = (24f * density).roundToInt()
        return TextView(context).apply {
            text = label
            contentDescription = desc
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFE2E8F0.toInt())
            background = bg
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                marginStart = (4f * density).roundToInt()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createWindowDragTouchListener(allowTapRestore: Boolean): OnTouchListener {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        return OnTouchListener { _, ev ->
            val params = layoutParamsProvider() ?: return@OnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downRawX).roundToInt()
                    val dy = (ev.rawY - downRawY).roundToInt()
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                    }
                    if (moved) {
                        val metrics = manager.resolveScreenMetrics()
                        val w = if (params.width > 0) params.width else width.coerceAtLeast(160)
                        val h = if (params.height > 0) params.height else height.coerceAtLeast(60)
                        val edge = (6f * density).roundToInt()
                        val minX = edge
                        val maxX = (metrics.widthPx - w - edge).coerceAtLeast(minX)
                        val minY = metrics.topInsetPx + edge
                        val maxY = (metrics.heightPx - metrics.bottomInsetPx - h - edge).coerceAtLeast(minY)
                        params.x = (startX + dx).coerceIn(minX, maxX)
                        params.y = (startY + dy).coerceIn(minY, maxY)
                        runCatching { windowManager.updateViewLayout(this@JarvisWebAppWindowView, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        manager.commitTouchBounds(params.x, params.y, params.width, params.height)
                    } else if (allowTapRestore && ev.actionMasked == MotionEvent.ACTION_UP) {
                        manager.setMinimized(false)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun createResizeTouchListener(): OnTouchListener {
        var downRawX = 0f
        var downRawY = 0f
        var startW = 0
        var startH = 0
        return OnTouchListener { _, ev ->
            val params = layoutParamsProvider() ?: return@OnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startW = if (params.width > 0) params.width else width
                    startH = if (params.height > 0) params.height else height
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val metrics = manager.resolveScreenMetrics()
                    val minW = (WebAppWindowManager.MIN_WINDOW_WIDTH_DP * density).roundToInt()
                    val minH = (WebAppWindowManager.MIN_WINDOW_HEIGHT_DP * density).roundToInt()
                    val maxW = (metrics.widthPx - (16f * density).roundToInt()).coerceAtLeast(minW)
                    val maxH = (metrics.heightPx * WebAppWindowManager.MAX_HEIGHT_FRACTION).roundToInt().coerceAtLeast(minH)

                    val desiredW = (startW + (ev.rawX - downRawX).roundToInt()).coerceIn(minW, maxW)
                    val desiredH = (startH + (ev.rawY - downRawY).roundToInt()).coerceIn(minH, maxH)
                    val clamped = ImageCanvasEngine.clampWindowBounds(
                        xPx = params.x,
                        yPx = params.y,
                        widthPx = desiredW,
                        heightPx = desiredH,
                        screenWidthPx = metrics.widthPx,
                        screenHeightPx = metrics.heightPx,
                        minWidthPx = minW,
                        minHeightPx = minH,
                        maxWidthPx = maxW,
                        maxHeightPx = maxH,
                        topInsetPx = metrics.topInsetPx,
                        bottomInsetPx = metrics.bottomInsetPx,
                        edgeMarginPx = (8f * density).roundToInt()
                    )
                    params.x = clamped.xPx
                    params.y = clamped.yPx
                    params.width = clamped.widthPx
                    params.height = clamped.heightPx
                    runCatching { windowManager.updateViewLayout(this@JarvisWebAppWindowView, params) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    manager.commitTouchBounds(params.x, params.y, params.width, params.height)
                    true
                }
                else -> false
            }
        }
    }

    private class WebAppResizeGripView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * density
            strokeCap = Paint.Cap.ROUND
            color = 0xCCF0B44C.toInt()
        }

        fun setAccentColor(argb: Int) {
            paint.color = ImageCanvasEngine.withAlpha(argb, 210)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val pad = 6f * density
            val step = 5f * density
            for (i in 0..2) {
                val offset = pad + i * step
                canvas.drawLine(w - offset, h - pad, w - pad, h - offset, paint)
            }
        }
    }
}
