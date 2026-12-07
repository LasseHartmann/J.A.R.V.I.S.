package com.jarvis.assistant.assist

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.data.SecureSettingsStore
import com.jarvis.assistant.device.CameraPeekHelper
import com.jarvis.assistant.services.JarvisAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Interactive drawing tools in the v6.0.0 Floating Image Canvas Studio.
 */
enum class CanvasDrawTool(val label: String) {
    FREEHAND("Freehand"),
    ARROW("Arrow"),
    RECT("Rect"),
    CIRCLE("Circle"),
    TEXT("Text"),
    ERASER("Eraser"),
    SELECT("Select")
}

/**
 * Immutable snapshot of the active floating Image Canvas session (v6.0.0: raster base + non-destructive vector layers).
 */
data class ImageCanvasSnapshot(
    val windowId: String,
    val title: String,
    val source: String,
    val cameraLens: String,
    val originalBytes: ByteArray,
    val currentBytes: ByteArray,
    val imageWidth: Int,
    val imageHeight: Int,
    val undoDepth: Int,
    val redoDepth: Int,
    val revision: Int,
    val xPx: Int,
    val yPx: Int,
    val widthPx: Int,
    val heightPx: Int,
    val minimized: Boolean,
    val visible: Boolean,
    val statusBanner: String = "",
    val rasterBaseBytes: ByteArray = currentBytes,
    val vectorLayers: List<JSONObject> = emptyList(),
    val streamingStatus: String = ""
) {
    val canUndo: Boolean get() = undoDepth > 0
    val canRedo: Boolean get() = redoDepth > 0
    val vectorShapeIds: List<String>
        get() = vectorLayers.mapNotNull { it.optString("id", "").trim().takeIf(String::isNotBlank) }
}

data class ImageCanvasActionResult(
    val ok: Boolean,
    val message: String,
    val snapshot: ImageCanvasSnapshot? = null,
    val appliedOps: List<String> = emptyList(),
    val drawnShapeIds: List<String> = emptyList()
)

data class ImageCanvasSaveResult(
    val ok: Boolean,
    val message: String,
    val displayName: String = "",
    val uriString: String = ""
)

/**
 * Thread-safe manager for the J.A.R.V.I.S. Floating Movable & Resizable Image Canvas Window (v5.9.0).
 *
 * Hosts a compact interactive Stark dark-glass window via `TYPE_ACCESSIBILITY_OVERLAY` (zero extra
 * permissions when JarvisAccessibilityService is connected), with automatic `TYPE_APPLICATION_OVERLAY`
 * fallback whenever `Settings.canDrawOverlays(context)` is granted.
 *
 * Maintains a 20-step compressed Undo/Redo history stack + Reset to Original, supports live touch
 * drag-to-move, corner drag-to-resize, interactive finger drawing, minimize-to-pill, and clean
 * 140ms temporary hide during live screen capture so it never captures itself.
 */
class ImageCanvasManager(
    private val appContext: Context? = null,
    private val settingsStore: SecureSettingsStore? = null,
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val uiDispatcher: CoroutineDispatcher? = null,
    private val screenMetricsProvider: (() -> ScreenMetricsSnapshot)? = null,
    private val editBytesProcessor: ((ByteArray, List<JSONObject>, DrawBrush, Int) -> Pair<ByteArray, List<String>>?)? = null,
    private val imageDimensionDecoder: ((ByteArray) -> Pair<Int, Int>?)? = null
) {

    data class ScreenMetricsSnapshot(
        val widthPx: Int,
        val heightPx: Int,
        val density: Float,
        val topInsetPx: Int,
        val bottomInsetPx: Int
    )

    private data class CanvasHistoryEntry(
        val rasterBaseBytes: ByteArray,
        val currentBytes: ByteArray,
        val vectorLayers: List<JSONObject>,
        val imageWidth: Int,
        val imageHeight: Int
    )

    private class MutableSession(
        val windowId: String,
        var title: String,
        var source: String,
        var cameraLens: String,
        var originalBytes: ByteArray,
        var rasterBaseBytes: ByteArray,
        var currentBytes: ByteArray,
        var vectorLayers: MutableList<JSONObject> = mutableListOf(),
        var imageWidth: Int,
        var imageHeight: Int,
        val undoStack: ArrayDeque<CanvasHistoryEntry> = ArrayDeque(),
        val redoStack: ArrayDeque<CanvasHistoryEntry> = ArrayDeque(),
        var revision: Int = 1,
        var xPx: Int = 24,
        var yPx: Int = 140,
        var widthPx: Int = 780,
        var heightPx: Int = 820,
        var minimized: Boolean = false,
        var visible: Boolean = true,
        var statusBanner: String = "",
        var streamingStatus: String = ""
    ) {
        fun copyHistoryEntry(): CanvasHistoryEntry = CanvasHistoryEntry(
            rasterBaseBytes = rasterBaseBytes.copyOf(),
            currentBytes = currentBytes.copyOf(),
            vectorLayers = vectorLayers.map { JSONObject(it.toString()) },
            imageWidth = imageWidth,
            imageHeight = imageHeight
        )

        fun toSnapshot(): ImageCanvasSnapshot = ImageCanvasSnapshot(
            windowId = windowId,
            title = title,
            source = source,
            cameraLens = cameraLens,
            originalBytes = originalBytes,
            currentBytes = currentBytes,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            undoDepth = undoStack.size,
            redoDepth = redoStack.size,
            revision = revision,
            xPx = xPx,
            yPx = yPx,
            widthPx = widthPx,
            heightPx = heightPx,
            minimized = minimized,
            visible = visible,
            statusBanner = statusBanner,
            rasterBaseBytes = rasterBaseBytes,
            vectorLayers = vectorLayers.map { JSONObject(it.toString()) },
            streamingStatus = streamingStatus
        )
    }

    private val lock = Any()
    private val workerScope = CoroutineScope(SupervisorJob() + workerDispatcher)
    private var uiScope: CoroutineScope? = null

    private val _activeCanvas = MutableStateFlow<ImageCanvasSnapshot?>(null)
    val activeCanvas: StateFlow<ImageCanvasSnapshot?> = _activeCanvas.asStateFlow()

    private var session: MutableSession? = null
    private var lastClosedSession: MutableSession? = null
    private var statusClearJob: Job? = null
    private var bgRefineJob: Job? = null

    val hasArchivedSession: Boolean get() = synchronized(lock) { lastClosedSession != null }

    fun isBackgroundRefineActive(): Boolean = synchronized(lock) { bgRefineJob?.isActive == true }

    private fun cancelBackgroundRefineLocked() {
        bgRefineJob?.cancel()
        bgRefineJob = null
    }

    /**
     * Updates the live streaming status (`""` | `"scanning"` | `"drawing"` | `"refining"`) shown in
     * the floating Image Canvas header badge (v6.3.0).
     */
    fun setStreamingStatus(status: String, windowId: String? = null): ImageCanvasSnapshot? =
        synchronized(lock) {
            val s = resolveSessionLocked(windowId) ?: return null
            val clean = status.trim()
            if (s.streamingStatus == clean) return s.toSnapshot()
            s.streamingStatus = clean
            s.toSnapshot().also { _activeCanvas.value = it }
        }

    /**
     * Streams one or more vector draw ops live into `vectorLayers` during Vision `edit_image_window`,
     * recomposing the display image cleanly while pushing at most one Undo snapshot per streaming batch.
     */
    suspend fun appendStreamedVectorOps(
        ops: List<JSONObject>,
        defaultBrush: DrawBrush = DrawBrush.MARKER,
        windowId: String? = null,
        pushUndo: Boolean = false,
        status: String = "drawing"
    ): ImageCanvasActionResult = withContext(workerDispatcher) {
        if (ops.isEmpty()) {
            return@withContext ImageCanvasActionResult(false, "No streamed vector operations provided.")
        }
        val (startRaster, _, startVectors, expectedId, startW, startH) = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return@withContext ImageCanvasActionResult(false, noActiveWindowMessage(windowId))
            SessionWorkInput(
                rasterBytes = s.rasterBaseBytes.copyOf(),
                currentBytes = s.currentBytes.copyOf(),
                vectorLayers = s.vectorLayers.map { JSONObject(it.toString()) },
                windowId = s.windowId,
                width = s.imageWidth,
                height = s.imageHeight
            )
        }

        val themeArgb = activeThemePrimaryArgb()
        val workingVectors = startVectors.toMutableList()
        val usedIds = workingVectors.mapNotNull { it.optString("id", "").trim().takeIf(String::isNotBlank) }.toMutableSet()
        val appliedOps = mutableListOf<String>()
        val newShapeIds = mutableListOf<String>()

        for (rawOp in ops) {
            val typed = ImageCanvasEngine.parseSingleTypedOp(rawOp, defaultBrush) as? ImageEditOp.Draw ?: continue
            for (rawShape in typed.shapes) {
                if (rawShape.brush == DrawBrush.ERASER) {
                    val pts = if (rawShape.points.isNotEmpty()) rawShape.points else listOf(rawShape.x1 to rawShape.y1)
                    val beforeCount = workingVectors.size
                    val remaining = workingVectors.filterNot { vJson ->
                        val norm = ImageCanvasEngine.normalizeShape(vJson, defaultBrush)
                        norm != null && DrawingStudioHelper.eraserStrokeHitsNormalizedShape(pts, norm)
                    }
                    if (remaining.size != beforeCount) {
                        workingVectors.clear()
                        workingVectors.addAll(remaining)
                        appliedOps.add("erase")
                    }
                } else if (workingVectors.size < ImageCanvasEngine.MAX_DRAW_SHAPES_PER_OP) {
                    val uniqueId = ShapeIdGenerator.ensureSemanticId(
                        rawId = rawShape.id,
                        type = rawShape.type,
                        label = rawShape.label,
                        text = rawShape.text,
                        title = rawShape.title,
                        existingIds = usedIds
                    )
                    val stamped = rawShape.copy(id = uniqueId)
                    workingVectors.add(DrawingStudioHelper.normalizedShapeToVectorJson(stamped))
                    newShapeIds.add(uniqueId)
                    appliedOps.add("draw")
                }
            }
        }
        if (appliedOps.isEmpty()) {
            return@withContext ImageCanvasActionResult(false, "No valid vector shapes in streamed batch.")
        }

        val composedBytes = if (workingVectors.isNotEmpty()) {
            composeDisplayBytes(startRaster, workingVectors, defaultBrush, themeArgb) ?: startRaster
        } else {
            startRaster
        }

        val snap = synchronized(lock) {
            val s = session
            if (s == null || s.windowId != expectedId) {
                return@withContext ImageCanvasActionResult(false, "Active image canvas changed while streaming.")
            }
            if (pushUndo) {
                pushUndoLocked(s, s.copyHistoryEntry())
                s.redoStack.clear()
            }
            s.vectorLayers = workingVectors.map { JSONObject(it.toString()) }.toMutableList()
            s.currentBytes = composedBytes.copyOf()
            s.revision++
            s.streamingStatus = status.trim()
            s.toSnapshot().also { _activeCanvas.value = it }
        }
        ImageCanvasActionResult(
            ok = true,
            message = "Streamed ${appliedOps.size} vector edit${if (appliedOps.size == 1) "" else "s"} [rev=${snap.revision}, ${startW}x${startH}].",
            snapshot = snap,
            appliedOps = appliedOps,
            drawnShapeIds = newShapeIds
        )
    }

    /**
     * Applies Pass-2 background verification patches or full vector layer replacement in-place
     * (without adding a noisy extra Undo step) and clears `streamingStatus`.
     */
    suspend fun applyBackgroundRefinedVectors(
        windowId: String,
        patches: List<DrawingShapePatch>? = null,
        replaceLayers: List<JSONObject>? = null,
        defaultBrush: DrawBrush = DrawBrush.MARKER
    ): ImageCanvasActionResult = withContext(workerDispatcher) {
        val (raster, existingVectors, expectedId) = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return@withContext ImageCanvasActionResult(false, noActiveWindowMessage(windowId))
            Triple(
                s.rasterBaseBytes.copyOf(),
                s.vectorLayers.map { JSONObject(it.toString()) },
                s.windowId
            )
        }
        val nextVectors: List<JSONObject> = when {
            !replaceLayers.isNullOrEmpty() -> {
                val usedIds = mutableSetOf<String>()
                replaceLayers.take(ImageCanvasEngine.MAX_DRAW_SHAPES_PER_OP).mapNotNull { raw ->
                    ImageCanvasEngine.normalizeShape(raw, defaultBrush, usedIds)
                        ?.let { DrawingStudioHelper.normalizedShapeToVectorJson(it) }
                }
            }
            !patches.isNullOrEmpty() -> {
                val (patched, appliedCount) = DrawingStudioHelper.applyPatchesToVectorLayerJson(
                    existingLayers = existingVectors,
                    patches = patches,
                    defaultBrush = defaultBrush
                )
                if (appliedCount == 0) {
                    setStreamingStatus("", expectedId)
                    return@withContext ImageCanvasActionResult(false, "No matching vector shapes to refine.")
                }
                patched
            }
            else -> {
                setStreamingStatus("", expectedId)
                return@withContext ImageCanvasActionResult(false, "No refinement updates provided.")
            }
        }
        if (nextVectors.isEmpty()) {
            setStreamingStatus("", expectedId)
            return@withContext ImageCanvasActionResult(false, "Refinement produced empty vector layers.")
        }
        val themeArgb = activeThemePrimaryArgb()
        val recomposed = composeDisplayBytes(raster, nextVectors, defaultBrush, themeArgb) ?: raster
        val snap = synchronized(lock) {
            val s = session
            if (s == null || s.windowId != expectedId) {
                return@withContext ImageCanvasActionResult(false, "Active image canvas changed during background refine.")
            }
            s.vectorLayers = nextVectors.map { JSONObject(it.toString()) }.toMutableList()
            s.currentBytes = recomposed.copyOf()
            s.revision++
            s.streamingStatus = ""
            s.toSnapshot().also { _activeCanvas.value = it }
        }
        ImageCanvasActionResult(
            ok = true,
            message = "Refined ${nextVectors.size} vector shape${if (nextVectors.size == 1) "" else "s"} in '${snap.title}' [rev=${snap.revision}].",
            snapshot = snap,
            appliedOps = listOf("refine"),
            drawnShapeIds = snap.vectorShapeIds
        )
    }

    /**
     * Launches a managed non-blocking background Pass-2 verification job tied to [windowId].
     * Automatically cancels cleanly whenever `close()`, `reset()`, `openImage()`, `undo()`, or `redo()` runs!
     */
    fun launchBackgroundRefine(
        windowId: String,
        block: suspend () -> Unit
    ): Job {
        val cleanId = windowId.trim()
        val job = synchronized(lock) {
            cancelBackgroundRefineLocked()
            val active = resolveSessionLocked(cleanId)
            if (active == null) {
                return Job().apply { cancel() }
            }
            val created = workerScope.launch(start = CoroutineStart.LAZY) {
                val self = currentCoroutineContext()[Job]
                try {
                    block()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    Log.w(TAG, "Background image canvas refine failed for $cleanId: ${err.message}")
                } finally {
                    synchronized(lock) {
                        if (bgRefineJob === self) {
                            bgRefineJob = null
                        }
                    }
                    val cur = currentSnapshot()
                    if (cur != null && cur.windowId == cleanId && cur.streamingStatus == "refining") {
                        setStreamingStatus("", cleanId)
                    }
                }
            }
            bgRefineJob = created
            created
        }
        job.start()
        return job
    }

    @Volatile
    private var hostContext: Context? = null
    @Volatile
    private var hostWindowManager: WindowManager? = null
    @Volatile
    private var hostIsAccessibility: Boolean = false
    private var renderJob: Job? = null
    private var windowView: JarvisImageCanvasWindowView? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var windowAttached: Boolean = false
    @Volatile
    private var temporarilyHidden: Boolean = false

    // Optional hooks for retake overrides (useful in tests or custom hosts)
    var onRetakeCamera: (suspend (lens: String) -> Pair<ByteArray?, String>)? = null
    var onRetakeScreen: (suspend () -> Pair<ByteArray?, String>)? = null

    fun isHostAttached(): Boolean {
        if (hostWindowManager != null && hostContext != null) return true
        return canUseAppOverlayFallback()
    }

    fun isAccessibilityHostAttached(): Boolean = hostWindowManager != null && hostIsAccessibility

    private fun canUseAppOverlayFallback(): Boolean {
        val ctx = appContext ?: return false
        return runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)
    }

    fun currentSnapshot(): ImageCanvasSnapshot? = _activeCanvas.value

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
            Log.i(TAG, "Attached image canvas host (accessibility=$isAccessibilityHost)")
        }
    }

    fun detachWindowHost(context: Context? = null) {
        val scope = uiScope ?: return
        scope.launch {
            if (context == null || hostContext === context) {
                detachHostInternal()
                Log.i(TAG, "Detached image canvas host")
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

    /**
     * Temporarily hides the floating canvas overlay window so `takeScreenshot()` never captures
     * the floating image canvas itself. Waits 140ms on Main thread for SurfaceFlinger settle.
     */
    suspend fun <T> withTemporarilyHidden(block: suspend () -> T): T {
        val hadAttached = windowAttached && windowView != null
        if (!hadAttached) {
            return block()
        }
        val mainDisp = uiDispatcher ?: Dispatchers.Main.immediate
        temporarilyHidden = true
        runCatching {
            withContext(mainDisp) {
                windowView?.visibility = View.INVISIBLE
                windowView?.alpha = 0f
            }
        }
        delay(SELF_CAPTURE_HIDE_SETTLE_MS)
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
     * Opens a new image (or replaces the active window) in the floating canvas, optionally
     * initialized with live editable [initialVectorLayers] (e.g. promoted from screen marker overlay).
     */
    suspend fun openImage(
        imageBytes: ByteArray,
        source: String,
        cameraLens: String = "back",
        title: String = "",
        position: String? = "top_right",
        widthDp: Int? = null,
        heightDp: Int? = null,
        windowId: String? = null,
        initialCropBox: DoubleArray? = null,
        initialCropYMinFirst: Boolean = false,
        initialVectorLayers: List<JSONObject> = emptyList()
    ): ImageCanvasActionResult = withContext(workerDispatcher) {
        if (imageBytes.isEmpty()) {
            return@withContext ImageCanvasActionResult(false, "Cannot open empty image in canvas window.")
        }

        val normalizedBytes: ByteArray
        val imgW: Int
        val imgH: Int

        if (editBytesProcessor != null) {
            val maybeCropped = if (initialCropBox != null) {
                val cropObj = JSONObject().put("op", "crop").put(
                    if (initialCropYMinFirst) "box_2d" else "box",
                    JSONArray().apply { initialCropBox.forEach { put(it) } }
                )
                editBytesProcessor.invoke(imageBytes, listOf(cropObj), DrawBrush.MARKER, activeThemePrimaryArgb())?.first
                    ?: imageBytes
            } else imageBytes
            normalizedBytes = maybeCropped
            val dims = imageDimensionDecoder?.invoke(normalizedBytes) ?: (1080 to 1440)
            imgW = dims.first
            imgH = dims.second
        } else {
            val decoded = ImageCanvasEngine.decodeWorkingBitmap(imageBytes, ImageCanvasEngine.MAX_WORKING_DIMENSION)
                ?: return@withContext ImageCanvasActionResult(false, "Failed to decode captured image.")
            val processed = if (initialCropBox != null) {
                val cropObj = JSONObject().put("op", "crop").put(
                    if (initialCropYMinFirst) "box_2d" else "box",
                    JSONArray().apply { initialCropBox.forEach { put(it) } }
                )
                val (outBmp, _) = ImageCanvasEngine.applyOperations(decoded, listOf(cropObj))
                decoded.recycle()
                outBmp
            } else {
                decoded
            }
            imgW = processed.width
            imgH = processed.height
            normalizedBytes = ImageCanvasEngine.encodeSnapshotBytes(processed)
            processed.recycle()
        }

        val usedIds = mutableSetOf<String>()
        val cleanLayers = initialVectorLayers.mapNotNull { raw ->
            ImageCanvasEngine.normalizeShape(raw, DrawBrush.MARKER, usedIds)
                ?.let { DrawingStudioHelper.normalizedShapeToVectorJson(it) }
        }
        val themeArgb = activeThemePrimaryArgb()
        val displayBytes = if (cleanLayers.isNotEmpty()) {
            composeDisplayBytes(normalizedBytes, cleanLayers, DrawBrush.MARKER, themeArgb) ?: normalizedBytes
        } else {
            normalizedBytes
        }

        val metrics = resolveScreenMetrics()
        val density = metrics.density
        val minW = (ImageCanvasEngine.MIN_WINDOW_WIDTH_DP * density).roundToInt()
        val minH = (ImageCanvasEngine.MIN_WINDOW_HEIGHT_DP * density).roundToInt()
        val maxW = (metrics.widthPx - (16f * density).roundToInt()).coerceAtLeast(minW)
        val maxH = (metrics.heightPx * 0.80f).roundToInt().coerceAtLeast(minH)

        val defaultW = (widthDp?.coerceIn(ImageCanvasEngine.MIN_WINDOW_WIDTH_DP, 640)
            ?: ImageCanvasEngine.DEFAULT_WINDOW_WIDTH_DP) * density
        val defaultH = if (heightDp != null) {
            heightDp.coerceIn(ImageCanvasEngine.MIN_WINDOW_HEIGHT_DP, 860) * density
        } else {
            val aspect = if (imgW > 0 && imgH > 0) imgH.toFloat() / imgW.toFloat() else 1.0f
            val chromePx = (92f * density)
            val estBody = (defaultW * aspect.coerceIn(0.62f, 1.38f))
            (estBody + chromePx).coerceIn(minH.toFloat(), maxH * 0.72f)
        }

        val bounds = ImageCanvasEngine.resolvePositionBounds(
            position = position ?: "top_right",
            widthPx = defaultW.roundToInt(),
            heightPx = defaultH.roundToInt(),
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

        val cleanSource = if (source.trim().equals("screen", ignoreCase = true)) "screen" else "camera"
        val cleanLens = CameraPeekHelper.normalizeLens(cameraLens)
        val cleanId = windowId?.trim()?.takeIf { it.isNotBlank() } ?: "img_${UUID.randomUUID().toString().take(8)}"
        val cleanTitle = title.trim().ifBlank {
            if (cleanSource == "screen") "Screen Capture"
            else if (cleanLens == "front") "Front Camera" else "Camera Capture"
        }

        val snap = synchronized(lock) {
            cancelBackgroundRefineLocked()
            val newSession = MutableSession(
                windowId = cleanId,
                title = cleanTitle,
                source = cleanSource,
                cameraLens = cleanLens,
                originalBytes = normalizedBytes.copyOf(),
                rasterBaseBytes = normalizedBytes.copyOf(),
                currentBytes = displayBytes.copyOf(),
                vectorLayers = cleanLayers.toMutableList(),
                imageWidth = imgW,
                imageHeight = imgH,
                revision = 1,
                xPx = bounds.xPx,
                yPx = bounds.yPx,
                widthPx = bounds.widthPx,
                heightPx = bounds.heightPx,
                minimized = false,
                visible = true,
                statusBanner = ""
            )
            session = newSession
            newSession.toSnapshot().also { _activeCanvas.value = it }
        }

        ensureFallbackHostIfAvailable()
        val idsNote = DrawingStudioHelper.formatShapeIdsSummary(snap.vectorShapeIds)
        ImageCanvasActionResult(
            ok = true,
            message = "Opened floating image canvas '${snap.title}' (${imgW}x${imgH}) [window_id=${snap.windowId}].$idsNote",
            snapshot = snap,
            drawnShapeIds = snap.vectorShapeIds
        )
    }

    private fun composeDisplayBytes(
        rasterBytes: ByteArray,
        vectorLayers: List<JSONObject>,
        defaultBrush: DrawBrush,
        themeArgb: Int
    ): ByteArray? {
        if (vectorLayers.isEmpty()) return rasterBytes.copyOf()
        if (editBytesProcessor != null) {
            return editBytesProcessor.invoke(rasterBytes, vectorLayers, defaultBrush, themeArgb)?.first ?: rasterBytes.copyOf()
        }
        val srcBmp = ImageCanvasEngine.decodeWorkingBitmap(rasterBytes, ImageCanvasEngine.MAX_WORKING_DIMENSION)
            ?: return rasterBytes.copyOf()
        val (outBmp, _) = try {
            ImageCanvasEngine.applyOperations(
                source = srcBmp,
                ops = vectorLayers,
                defaultBrush = defaultBrush,
                themePrimaryArgb = themeArgb
            )
        } finally {
            srcBmp.recycle()
        }
        val bytes = ImageCanvasEngine.encodeSnapshotBytes(outBmp)
        outBmp.recycle()
        return bytes
    }

    /**
     * Applies one or more editing operations onto the active canvas image with non-destructive
     * vector layers (Phase 2):
     * - Pure vector `draw` ops append onto `vectorLayers` and compose cleanly onto `rasterBaseBytes`
     *   (never degrading underlying photo pixels; Eraser strokes remove intersecting vector shapes!).
     * - Raster/geometry ops (`crop`, `rotate`, `blur`, filters, etc.) flatten existing `vectorLayers`
     *   onto `rasterBaseBytes` first, apply the raster op, and keep any trailing `draw` ops as live
     *   editable `vectorLayers`.
     * Every batch pushes `(rasterBaseBytes, vectorLayers)` onto the 20-step Undo/Redo history stack!
     */
    suspend fun applyOperations(
        ops: List<JSONObject>,
        defaultBrush: DrawBrush = DrawBrush.MARKER,
        windowId: String? = null
    ): ImageCanvasActionResult = withContext(workerDispatcher) {
        if (ops.isEmpty()) {
            return@withContext ImageCanvasActionResult(false, "No image editing operations were provided.")
        }

        val (startRaster, startCurrent, startVectors, expectedId, startW, startH) = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return@withContext ImageCanvasActionResult(false, noActiveWindowMessage(windowId))
            SessionWorkInput(
                rasterBytes = s.rasterBaseBytes.copyOf(),
                currentBytes = s.currentBytes.copyOf(),
                vectorLayers = s.vectorLayers.map { JSONObject(it.toString()) },
                windowId = s.windowId,
                width = s.imageWidth,
                height = s.imageHeight
            )
        }

        val themeArgb = activeThemePrimaryArgb()
        var workingRaster = startRaster
        var workingVectors = startVectors.toMutableList()
        val appliedOps = mutableListOf<String>()
        val newShapeIds = mutableListOf<String>()
        val usedIds = workingVectors.mapNotNull { it.optString("id", "").trim().takeIf(String::isNotBlank) }.toMutableSet()
        var rasterDirty = false
        var vectorsDirty = false
        var newW = startW
        var newH = startH

        // Group consecutive raster ops vs draw ops so raster ops execute in a single pass
        val pendingRasterOps = mutableListOf<JSONObject>()

        fun flushPendingRaster(): Boolean {
            if (pendingRasterOps.isEmpty()) return true
            val batch = pendingRasterOps.toList()
            pendingRasterOps.clear()

            // Flatten live vectors onto workingRaster before applying raster/geometry ops
            val baseForRaster = if (workingVectors.isNotEmpty()) {
                val flattened = composeDisplayBytes(workingRaster, workingVectors, defaultBrush, themeArgb) ?: workingRaster
                workingVectors.clear()
                usedIds.clear()
                vectorsDirty = true
                flattened
            } else {
                workingRaster
            }

            if (editBytesProcessor != null) {
                val res = editBytesProcessor.invoke(baseForRaster, batch, defaultBrush, themeArgb) ?: return false
                if (res.second.isEmpty()) return false
                workingRaster = res.first
                appliedOps.addAll(res.second)
                imageDimensionDecoder?.invoke(workingRaster)?.let { (w, h) -> newW = w; newH = h }
                rasterDirty = true
                return true
            } else {
                val srcBmp = ImageCanvasEngine.decodeWorkingBitmap(baseForRaster, ImageCanvasEngine.MAX_WORKING_DIMENSION)
                    ?: return false
                val (outBmp, applied) = try {
                    ImageCanvasEngine.applyOperations(srcBmp, batch, defaultBrush, themeArgb)
                } finally {
                    srcBmp.recycle()
                }
                if (applied.isEmpty()) {
                    outBmp.recycle()
                    return false
                }
                newW = outBmp.width
                newH = outBmp.height
                workingRaster = ImageCanvasEngine.encodeSnapshotBytes(outBmp)
                outBmp.recycle()
                appliedOps.addAll(applied)
                rasterDirty = true
                return true
            }
        }

        for (rawOp in ops) {
            val typed = ImageCanvasEngine.parseSingleTypedOp(rawOp, defaultBrush) ?: continue
            if (typed is ImageEditOp.AiPaint) continue // handled asynchronously by EditImageWindowTool
            if (typed is ImageEditOp.Draw) {
                if (!flushPendingRaster()) {
                    return@withContext ImageCanvasActionResult(false, "Unable to apply raster image operations.")
                }
                for (rawShape in typed.shapes) {
                    if (rawShape.brush == DrawBrush.ERASER) {
                        val pts = if (rawShape.points.isNotEmpty()) rawShape.points else listOf(rawShape.x1 to rawShape.y1)
                        val beforeCount = workingVectors.size
                        workingVectors = workingVectors.filterNot { vJson ->
                            val norm = ImageCanvasEngine.normalizeShape(vJson, defaultBrush)
                            norm != null && DrawingStudioHelper.eraserStrokeHitsNormalizedShape(pts, norm)
                        }.toMutableList()
                        if (workingVectors.size != beforeCount) {
                            vectorsDirty = true
                            appliedOps.add("erase")
                        }
                    } else if (workingVectors.size < ImageCanvasEngine.MAX_DRAW_SHAPES_PER_OP) {
                        val uniqueId = ShapeIdGenerator.ensureSemanticId(
                            rawId = rawShape.id,
                            type = rawShape.type,
                            label = rawShape.label,
                            text = rawShape.text,
                            title = rawShape.title,
                            existingIds = usedIds
                        )
                        val stamped = rawShape.copy(id = uniqueId)
                        workingVectors.add(DrawingStudioHelper.normalizedShapeToVectorJson(stamped))
                        newShapeIds.add(uniqueId)
                        vectorsDirty = true
                        appliedOps.add("draw")
                    }
                }
            } else {
                pendingRasterOps.add(rawOp)
            }
        }
        flushPendingRaster()

        if (appliedOps.isEmpty()) {
            return@withContext ImageCanvasActionResult(false, "No valid editing operations could be applied.")
        }

        val finalDisplayBytes = if (workingVectors.isNotEmpty()) {
            composeDisplayBytes(workingRaster, workingVectors, defaultBrush, themeArgb) ?: workingRaster
        } else if (rasterDirty || vectorsDirty) {
            workingRaster
        } else {
            startCurrent
        }

        val snap = synchronized(lock) {
            val s = session
            if (s == null || s.windowId != expectedId) {
                return@withContext ImageCanvasActionResult(false, "Active image canvas changed while editing.")
            }
            pushUndoLocked(s, s.copyHistoryEntry())
            s.redoStack.clear()
            s.rasterBaseBytes = workingRaster.copyOf()
            s.vectorLayers = workingVectors.map { JSONObject(it.toString()) }.toMutableList()
            s.currentBytes = finalDisplayBytes.copyOf()
            s.imageWidth = newW
            s.imageHeight = newH
            s.revision++
            s.statusBanner = ""
            s.toSnapshot().also { _activeCanvas.value = it }
        }

        val idsNote = DrawingStudioHelper.formatShapeIdsSummary(newShapeIds)
        ImageCanvasActionResult(
            ok = true,
            message = "Applied ${appliedOps.size} edit${if (appliedOps.size == 1) "" else "s"} (${appliedOps.distinct().joinToString(", ")}) [rev=${snap.revision}, ${newW}x${newH}].$idsNote",
            snapshot = snap,
            appliedOps = appliedOps,
            drawnShapeIds = newShapeIds
        )
    }

    /**
     * Replaces the canvas raster base (flattening/clearing live vector layers) — used by Phase 4 `ai_paint`.
     */
    suspend fun replaceRasterImage(
        newBytes: ByteArray,
        appliedLabel: String = "ai_paint",
        windowId: String? = null
    ): ImageCanvasActionResult = withContext(workerDispatcher) {
        if (newBytes.isEmpty()) {
            return@withContext ImageCanvasActionResult(false, "AI paint returned empty image bytes.")
        }
        val expectedId = synchronized(lock) {
            resolveSessionLocked(windowId)?.windowId
                ?: return@withContext ImageCanvasActionResult(false, noActiveWindowMessage(windowId))
        }
        val encodedBytes: ByteArray
        val newW: Int
        val newH: Int
        if (editBytesProcessor != null) {
            encodedBytes = newBytes
            val dims = imageDimensionDecoder?.invoke(newBytes)
                ?: ((session?.imageWidth ?: 1080) to (session?.imageHeight ?: 1440))
            newW = dims.first; newH = dims.second
        } else {
            val bmp = ImageCanvasEngine.decodeWorkingBitmap(newBytes, ImageCanvasEngine.MAX_WORKING_DIMENSION)
                ?: return@withContext ImageCanvasActionResult(false, "Failed to decode AI-painted image.")
            newW = bmp.width; newH = bmp.height
            encodedBytes = ImageCanvasEngine.encodeSnapshotBytes(bmp)
            bmp.recycle()
        }
        val snap = synchronized(lock) {
            val s = session
            if (s == null || s.windowId != expectedId) {
                return@withContext ImageCanvasActionResult(false, "Active image canvas changed during AI paint.")
            }
            pushUndoLocked(s, s.copyHistoryEntry())
            s.redoStack.clear()
            s.rasterBaseBytes = encodedBytes.copyOf()
            s.vectorLayers.clear()
            s.currentBytes = encodedBytes.copyOf()
            s.imageWidth = newW
            s.imageHeight = newH
            s.revision++
            s.statusBanner = ""
            s.toSnapshot().also { _activeCanvas.value = it }
        }
        ImageCanvasActionResult(
            ok = true,
            message = "Applied AI generative paint [rev=${snap.revision}, ${newW}x${newH}].",
            snapshot = snap,
            appliedOps = listOf(appliedLabel)
        )
    }

    /**
     * Surgically edits non-destructive vector layers (`move`, `restyle`, `delete`, `add`) on the
     * active image canvas without degrading the underlying `rasterBaseBytes`, recording an Undo snapshot!
     */
    suspend fun modifyVectorLayer(
        patches: List<DrawingShapePatch>,
        defaultBrush: DrawBrush = DrawBrush.MARKER,
        windowId: String? = null
    ): ImageCanvasActionResult = withContext(workerDispatcher) {
        if (patches.isEmpty()) {
            return@withContext ImageCanvasActionResult(false, "No vector drawing patches provided.")
        }
        val (raster, existingVectors, expectedId) = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return@withContext ImageCanvasActionResult(false, noActiveWindowMessage(windowId))
            Triple(
                s.rasterBaseBytes.copyOf(),
                s.vectorLayers.map { JSONObject(it.toString()) },
                s.windowId
            )
        }
        val (updatedVectors, appliedCount) = DrawingStudioHelper.applyPatchesToVectorLayerJson(
            existingLayers = existingVectors,
            patches = patches,
            defaultBrush = defaultBrush
        )
        if (appliedCount == 0) {
            return@withContext ImageCanvasActionResult(false, "No matching vector shape found to modify in image canvas.")
        }
        val themeArgb = activeThemePrimaryArgb()
        val recomposed = if (updatedVectors.isNotEmpty()) {
            composeDisplayBytes(raster, updatedVectors, defaultBrush, themeArgb) ?: raster
        } else {
            raster
        }

        val snap = synchronized(lock) {
            val s = session
            if (s == null || s.windowId != expectedId) {
                return@withContext ImageCanvasActionResult(false, "Active image canvas changed while modifying vector layer.")
            }
            pushUndoLocked(s, s.copyHistoryEntry())
            s.redoStack.clear()
            s.vectorLayers = updatedVectors.map { JSONObject(it.toString()) }.toMutableList()
            s.currentBytes = recomposed.copyOf()
            s.revision++
            s.statusBanner = ""
            s.toSnapshot().also { _activeCanvas.value = it }
        }
        val idsNote = DrawingStudioHelper.formatShapeIdsSummary(snap.vectorShapeIds)
        ImageCanvasActionResult(
            ok = true,
            message = "Modified $appliedCount vector shape${if (appliedCount == 1) "" else "s"} in '${snap.title}' [rev=${snap.revision}].$idsNote",
            snapshot = snap,
            appliedOps = patches.map { it.action },
            drawnShapeIds = snap.vectorShapeIds
        )
    }

    /**
     * Atomically replaces all non-destructive vector layers on the active image canvas in one undoable step
     * (used by `modify_drawing(action="refine")` when `replace_all` is returned).
     */
    suspend fun replaceVectorLayers(
        newLayers: List<JSONObject>,
        defaultBrush: DrawBrush = DrawBrush.MARKER,
        windowId: String? = null
    ): ImageCanvasActionResult = withContext(workerDispatcher) {
        if (newLayers.isEmpty()) {
            return@withContext ImageCanvasActionResult(false, "No replacement vector shapes provided.")
        }
        val (raster, expectedId) = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return@withContext ImageCanvasActionResult(false, noActiveWindowMessage(windowId))
            s.rasterBaseBytes.copyOf() to s.windowId
        }
        val usedIds = mutableSetOf<String>()
        val cleanLayers = newLayers.take(ImageCanvasEngine.MAX_DRAW_SHAPES_PER_OP).mapNotNull { raw ->
            ImageCanvasEngine.normalizeShape(raw, defaultBrush, usedIds)
                ?.let { DrawingStudioHelper.normalizedShapeToVectorJson(it) }
        }
        if (cleanLayers.isEmpty()) {
            return@withContext ImageCanvasActionResult(false, "Could not parse any valid replacement vector shapes.")
        }
        val themeArgb = activeThemePrimaryArgb()
        val recomposed = composeDisplayBytes(raster, cleanLayers, defaultBrush, themeArgb) ?: raster

        val snap = synchronized(lock) {
            val s = session
            if (s == null || s.windowId != expectedId) {
                return@withContext ImageCanvasActionResult(false, "Active image canvas changed while replacing vector layer.")
            }
            pushUndoLocked(s, s.copyHistoryEntry())
            s.redoStack.clear()
            s.vectorLayers = cleanLayers.map { JSONObject(it.toString()) }.toMutableList()
            s.currentBytes = recomposed.copyOf()
            s.revision++
            s.statusBanner = ""
            s.toSnapshot().also { _activeCanvas.value = it }
        }
        val idsNote = DrawingStudioHelper.formatShapeIdsSummary(snap.vectorShapeIds)
        ImageCanvasActionResult(
            ok = true,
            message = "Replaced vector layer with ${cleanLayers.size} refined shape${if (cleanLayers.size == 1) "" else "s"} in '${snap.title}' [rev=${snap.revision}].$idsNote",
            snapshot = snap,
            appliedOps = listOf("replace_all"),
            drawnShapeIds = snap.vectorShapeIds
        )
    }

    fun listVectorShapes(windowId: String? = null): List<NormalizedCanvasShape> {
        val rawLayers = synchronized(lock) {
            resolveSessionLocked(windowId)?.vectorLayers?.map { JSONObject(it.toString()) }.orEmpty()
        }
        return rawLayers.mapNotNull { ImageCanvasEngine.normalizeShape(it) }
    }

    /**
     * Commits a direct interactive user finger stroke (normalized 0..1 image coordinates) to the canvas & Undo stack.
     */
    fun commitUserStroke(
        normalizedPoints: List<Pair<Float, Float>>,
        colorHex: String,
        brush: DrawBrush = DrawBrush.MARKER,
        strokeWidthDp: Float = 6.5f
    ) {
        if (normalizedPoints.isEmpty()) return
        val pts = if (normalizedPoints.size == 1) {
            val p = normalizedPoints[0]
            listOf(p, (p.first + 0.004f).coerceAtMost(1f) to (p.second + 0.004f).coerceAtMost(1f))
        } else normalizedPoints

        val ptsArr = JSONArray()
        for ((nx, ny) in pts) {
            ptsArr.put(
                JSONArray()
                    .put((nx.coerceIn(0f, 1f) * 1000f).roundToInt())
                    .put((ny.coerceIn(0f, 1f) * 1000f).roundToInt())
            )
        }
        val op = JSONObject()
            .put("op", "draw")
            .put("shape", "freehand")
            .put("points", ptsArr)
            .put("color", colorHex)
            .put("brush", brush.wireName)
            .put("stroke_width", strokeWidthDp.toDouble())
            .put("smooth", true)

        workerScope.launch {
            applyOperations(listOf(op), defaultBrush = brush)
        }
    }

    fun commitUserShape(shapeJson: JSONObject, brush: DrawBrush = DrawBrush.MARKER) {
        workerScope.launch {
            applyOperations(listOf(shapeJson), defaultBrush = brush)
        }
    }

    fun commitUserVectorPatch(patch: DrawingShapePatch) {
        workerScope.launch {
            modifyVectorLayer(listOf(patch))
        }
    }

    private data class SessionWorkInput(
        val rasterBytes: ByteArray,
        val currentBytes: ByteArray,
        val vectorLayers: List<JSONObject>,
        val windowId: String,
        val width: Int,
        val height: Int
    )

    fun undo(windowId: String? = null): ImageCanvasActionResult {
        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return ImageCanvasActionResult(false, noActiveWindowMessage(windowId))
            if (s.undoStack.isEmpty()) {
                return ImageCanvasActionResult(false, "Nothing to undo on '${s.title}'.", s.toSnapshot())
            }
            val prev = s.undoStack.removeLast()
            cancelBackgroundRefineLocked()
            pushRedoLocked(s, s.copyHistoryEntry())
            s.rasterBaseBytes = prev.rasterBaseBytes.copyOf()
            s.vectorLayers = prev.vectorLayers.map { JSONObject(it.toString()) }.toMutableList()
            s.currentBytes = prev.currentBytes.copyOf()
            s.imageWidth = prev.imageWidth
            s.imageHeight = prev.imageHeight
            updateDimsFromBytesLocked(s, s.currentBytes)
            s.revision++
            s.statusBanner = ""
            s.streamingStatus = ""
            s.toSnapshot().also { _activeCanvas.value = it }
        }
        return ImageCanvasActionResult(
            ok = true,
            message = "Undid last edit (undo=${snap.undoDepth}, redo=${snap.redoDepth}).",
            snapshot = snap
        )
    }

    fun redo(windowId: String? = null): ImageCanvasActionResult {
        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return ImageCanvasActionResult(false, noActiveWindowMessage(windowId))
            if (s.redoStack.isEmpty()) {
                return ImageCanvasActionResult(false, "Nothing to redo on '${s.title}'.", s.toSnapshot())
            }
            val next = s.redoStack.removeLast()
            cancelBackgroundRefineLocked()
            pushUndoLocked(s, s.copyHistoryEntry())
            s.rasterBaseBytes = next.rasterBaseBytes.copyOf()
            s.vectorLayers = next.vectorLayers.map { JSONObject(it.toString()) }.toMutableList()
            s.currentBytes = next.currentBytes.copyOf()
            s.imageWidth = next.imageWidth
            s.imageHeight = next.imageHeight
            updateDimsFromBytesLocked(s, s.currentBytes)
            s.revision++
            s.statusBanner = ""
            s.streamingStatus = ""
            s.toSnapshot().also { _activeCanvas.value = it }
        }
        return ImageCanvasActionResult(
            ok = true,
            message = "Redid edit (undo=${snap.undoDepth}, redo=${snap.redoDepth}).",
            snapshot = snap
        )
    }

    fun reset(windowId: String? = null): ImageCanvasActionResult {
        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return ImageCanvasActionResult(false, noActiveWindowMessage(windowId))
            cancelBackgroundRefineLocked()
            s.streamingStatus = ""
            if (s.currentBytes.contentEquals(s.originalBytes) && s.vectorLayers.isEmpty() && s.undoStack.isEmpty()) {
                return ImageCanvasActionResult(true, "Image '${s.title}' is already at its original capture.", s.toSnapshot().also { _activeCanvas.value = it })
            }
            pushUndoLocked(s, s.copyHistoryEntry())
            s.redoStack.clear()
            s.rasterBaseBytes = s.originalBytes.copyOf()
            s.vectorLayers.clear()
            s.currentBytes = s.originalBytes.copyOf()
            updateDimsFromBytesLocked(s, s.currentBytes)
            s.revision++
            s.statusBanner = ""
            s.toSnapshot().also { _activeCanvas.value = it }
        }
        return ImageCanvasActionResult(
            ok = true,
            message = "Reset '${snap.title}' to original capture.",
            snapshot = snap
        )
    }

    fun moveWindow(
        xPx: Int? = null,
        yPx: Int? = null,
        position: String? = null,
        windowId: String? = null
    ): ImageCanvasActionResult {
        val metrics = resolveScreenMetrics()
        val density = metrics.density
        val minW = (ImageCanvasEngine.MIN_WINDOW_WIDTH_DP * density).roundToInt()
        val minH = (ImageCanvasEngine.MIN_WINDOW_HEIGHT_DP * density).roundToInt()
        val maxW = (metrics.widthPx - (16f * density).roundToInt()).coerceAtLeast(minW)
        val maxH = (metrics.heightPx * 0.80f).roundToInt().coerceAtLeast(minH)

        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return ImageCanvasActionResult(false, noActiveWindowMessage(windowId))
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
            s.toSnapshot().also { _activeCanvas.value = it }
        }
        return ImageCanvasActionResult(
            ok = true,
            message = "Moved image canvas to (${snap.xPx}, ${snap.yPx}).",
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
    ): ImageCanvasActionResult {
        val metrics = resolveScreenMetrics()
        val density = metrics.density
        val minW = (ImageCanvasEngine.MIN_WINDOW_WIDTH_DP * density).roundToInt()
        val minH = (ImageCanvasEngine.MIN_WINDOW_HEIGHT_DP * density).roundToInt()
        val maxW = (metrics.widthPx - (16f * density).roundToInt()).coerceAtLeast(minW)
        val maxH = (metrics.heightPx * 0.80f).roundToInt().coerceAtLeast(minH)

        val preset = ImageCanvasEngine.resolveSizePresetDp(sizePreset)
        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return ImageCanvasActionResult(false, noActiveWindowMessage(windowId))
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
            s.toSnapshot().also { _activeCanvas.value = it }
        }
        return ImageCanvasActionResult(
            ok = true,
            message = "Resized image canvas to ${snap.widthPx}x${snap.heightPx}px.",
            snapshot = snap
        )
    }

    fun setMinimized(minimized: Boolean, windowId: String? = null): ImageCanvasActionResult {
        val snap = synchronized(lock) {
            val s = resolveSessionLocked(windowId)
                ?: return ImageCanvasActionResult(false, noActiveWindowMessage(windowId))
            s.minimized = minimized
            s.toSnapshot().also { _activeCanvas.value = it }
        }
        return ImageCanvasActionResult(
            ok = true,
            message = if (minimized) "Minimized image canvas to floating pill." else "Expanded image canvas window.",
            snapshot = snap
        )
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
            _activeCanvas.value = s.toSnapshot()
        }
    }

    fun close(windowId: String? = null): Boolean {
        val closed = synchronized(lock) {
            val s = session ?: return false
            if (!windowId.isNullOrBlank() && s.windowId != windowId.trim()) {
                return false
            }
            cancelBackgroundRefineLocked()
            lastClosedSession = MutableSession(
                windowId = s.windowId,
                title = s.title,
                source = s.source,
                cameraLens = s.cameraLens,
                originalBytes = s.originalBytes.copyOf(),
                rasterBaseBytes = s.rasterBaseBytes.copyOf(),
                currentBytes = s.currentBytes.copyOf(),
                vectorLayers = s.vectorLayers.map { JSONObject(it.toString()) }.toMutableList(),
                imageWidth = s.imageWidth,
                imageHeight = s.imageHeight,
                revision = s.revision,
                xPx = s.xPx,
                yPx = s.yPx,
                widthPx = s.widthPx,
                heightPx = s.heightPx,
                minimized = false,
                visible = true,
                statusBanner = ""
            ).also { archived ->
                for (entry in s.undoStack) archived.undoStack.addLast(entry)
                for (entry in s.redoStack) archived.redoStack.addLast(entry)
            }
            session = null
            _activeCanvas.value = null
            true
        }
        statusClearJob?.cancel()
        return closed
    }

    /**
     * Re-opens the most recently closed floating Image Canvas window with its `rasterBaseBytes`,
     * `vectorLayers`, Undo/Redo history, and window bounds intact!
     */
    fun restoreLastClosed(): ImageCanvasActionResult {
        val snap = synchronized(lock) {
            val archived = lastClosedSession
                ?: return ImageCanvasActionResult(false, "No recently closed floating image canvas to restore.")
            val restored = MutableSession(
                windowId = archived.windowId,
                title = archived.title,
                source = archived.source,
                cameraLens = archived.cameraLens,
                originalBytes = archived.originalBytes.copyOf(),
                rasterBaseBytes = archived.rasterBaseBytes.copyOf(),
                currentBytes = archived.currentBytes.copyOf(),
                vectorLayers = archived.vectorLayers.map { JSONObject(it.toString()) }.toMutableList(),
                imageWidth = archived.imageWidth,
                imageHeight = archived.imageHeight,
                revision = archived.revision + 1,
                xPx = archived.xPx,
                yPx = archived.yPx,
                widthPx = archived.widthPx,
                heightPx = archived.heightPx,
                minimized = false,
                visible = true,
                statusBanner = ""
            ).also { r ->
                for (entry in archived.undoStack) r.undoStack.addLast(entry)
                for (entry in archived.redoStack) r.redoStack.addLast(entry)
            }
            session = restored
            restored.toSnapshot().also { _activeCanvas.value = it }
        }
        ensureFallbackHostIfAvailable()
        val idsNote = DrawingStudioHelper.formatShapeIdsSummary(snap.vectorShapeIds)
        return ImageCanvasActionResult(
            ok = true,
            message = "Restored floating image canvas '${snap.title}' (${snap.vectorLayers.size} vector shape${if (snap.vectorLayers.size == 1) "" else "s"}) [window_id=${snap.windowId}].$idsNote",
            snapshot = snap,
            drawnShapeIds = snap.vectorShapeIds
        )
    }

    /**
     * Saves the active canvas image as a lossless PNG into `Pictures/JARVIS` via MediaStore
     * (API 31+ scoped storage — zero legacy WRITE_EXTERNAL_STORAGE permission required).
     */
    suspend fun saveToGallery(
        context: Context,
        filename: String? = null,
        windowId: String? = null
    ): ImageCanvasSaveResult = withContext(Dispatchers.IO) {
        val bytes = synchronized(lock) {
            resolveSessionLocked(windowId)?.currentBytes?.copyOf()
        } ?: return@withContext ImageCanvasSaveResult(false, noActiveWindowMessage(windowId))

        val pngBytes = run {
            val bmp = ImageCanvasEngine.decodeWorkingBitmap(bytes, ImageCanvasEngine.MAX_WORKING_DIMENSION)
            if (bmp != null) {
                try {
                    ImageCanvasEngine.encodePngBytes(bmp)
                } finally {
                    bmp.recycle()
                }
            } else {
                bytes
            }
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val baseName = sanitizeFilename(filename).ifBlank { "JARVIS_Canvas_$timestamp" }
        val displayName = if (baseName.endsWith(".png", ignoreCase = true)) baseName else "$baseName.png"

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/JARVIS")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        return@withContext runCatching {
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return@runCatching ImageCanvasSaveResult(false, "MediaStore rejected creating '$displayName'.")
            resolver.openOutputStream(uri)?.use { out ->
                out.write(pngBytes)
                out.flush()
            } ?: run {
                resolver.delete(uri, null, null)
                return@runCatching ImageCanvasSaveResult(false, "Unable to write PNG bytes to Gallery.")
            }
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            flashStatusBanner("Saved to Pictures/JARVIS ✓")
            ImageCanvasSaveResult(
                ok = true,
                message = "Saved PNG to Pictures/JARVIS/$displayName.",
                displayName = displayName,
                uriString = uri.toString()
            )
        }.getOrElse { err ->
            Log.w(TAG, "saveToGallery failed: ${err.message}")
            ImageCanvasSaveResult(false, "Failed to save image: ${err.message}")
        }
    }

    /**
     * Retakes the active capture (camera with optional lens flip, OR live screen with 140ms hide).
     */
    suspend fun retakeActiveCapture(toggleCameraLens: Boolean = false): ImageCanvasActionResult {
        val snap = currentSnapshot() ?: return ImageCanvasActionResult(false, "No active image canvas window.")
        val ctx = hostContext ?: appContext
        val isScreen = snap.source == "screen" && !toggleCameraLens
        val nextLens = if (toggleCameraLens) {
            if (snap.cameraLens == "front") "back" else "front"
        } else {
            snap.cameraLens
        }

        flashStatusBanner(if (isScreen) "Capturing screen…" else "Capturing $nextLens camera…")
        val (bytes, msg) = if (isScreen) {
            withTemporarilyHidden {
                val override = onRetakeScreen
                if (override != null) {
                    override.invoke()
                } else {
                    val a11y = JarvisAccessibilityService.instance
                    if (a11y == null) null to "Accessibility service offline for screen retake."
                    else a11y.captureScreenJpeg(maxDimension = 1280, quality = 86)
                }
            }
        } else {
            val override = onRetakeCamera
            if (override != null) {
                override.invoke(nextLens)
            } else if (ctx == null) {
                null to "No Android context available for camera retake."
            } else {
                CameraPeekHelper.captureCameraJpeg(ctx, lens = nextLens, maxDimension = 1280)
            }
        }

        if (bytes == null || bytes.isEmpty()) {
            flashStatusBanner(msg.take(40))
            return ImageCanvasActionResult(false, msg)
        }

        return withContext(workerDispatcher) {
            val normalizedBytes: ByteArray
            val imgW: Int
            val imgH: Int
            if (editBytesProcessor != null) {
                normalizedBytes = bytes
                val dims = imageDimensionDecoder?.invoke(bytes) ?: (snap.imageWidth to snap.imageHeight)
                imgW = dims.first; imgH = dims.second
            } else {
                val bmp = ImageCanvasEngine.decodeWorkingBitmap(bytes, ImageCanvasEngine.MAX_WORKING_DIMENSION)
                    ?: return@withContext ImageCanvasActionResult(false, "Failed to decode retaken image.")
                imgW = bmp.width; imgH = bmp.height
                normalizedBytes = ImageCanvasEngine.encodeSnapshotBytes(bmp)
                bmp.recycle()
            }

            val updated = synchronized(lock) {
                val s = session ?: return@withContext ImageCanvasActionResult(false, "Image canvas closed.")
                pushUndoLocked(s, s.copyHistoryEntry())
                s.redoStack.clear()
                s.source = if (isScreen) "screen" else "camera"
                s.cameraLens = nextLens
                s.originalBytes = normalizedBytes.copyOf()
                s.rasterBaseBytes = normalizedBytes.copyOf()
                s.vectorLayers.clear()
                s.currentBytes = normalizedBytes.copyOf()
                s.imageWidth = imgW
                s.imageHeight = imgH
                s.revision++
                s.statusBanner = ""
                s.toSnapshot().also { _activeCanvas.value = it }
            }
            flashStatusBanner(if (isScreen) "Screen retaken ✓" else "${nextLens.replaceFirstChar { it.uppercase() }} camera ✓")
            ImageCanvasActionResult(true, "Retook capture (${imgW}x${imgH}).", updated)
        }
    }

    fun flashStatusBanner(message: String, durationMs: Long = 2_400L) {
        synchronized(lock) {
            val s = session ?: return
            s.statusBanner = message
            _activeCanvas.value = s.toSnapshot()
        }
        statusClearJob?.cancel()
        statusClearJob = workerScope.launch {
            delay(durationMs)
            synchronized(lock) {
                val s = session ?: return@launch
                if (s.statusBanner == message) {
                    s.statusBanner = ""
                    _activeCanvas.value = s.toSnapshot()
                }
            }
        }
    }

    private fun pushUndoLocked(s: MutableSession, entry: CanvasHistoryEntry) {
        while (s.undoStack.size >= MAX_HISTORY_DEPTH) {
            s.undoStack.removeFirst()
        }
        s.undoStack.addLast(entry)
    }

    private fun pushRedoLocked(s: MutableSession, entry: CanvasHistoryEntry) {
        while (s.redoStack.size >= MAX_HISTORY_DEPTH) {
            s.redoStack.removeFirst()
        }
        s.redoStack.addLast(entry)
    }

    private fun updateDimsFromBytesLocked(s: MutableSession, bytes: ByteArray) {
        if (imageDimensionDecoder != null) {
            imageDimensionDecoder.invoke(bytes)?.let { (w, h) ->
                s.imageWidth = w; s.imageHeight = h
            }
            return
        }
        runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth > 0 && opts.outHeight > 0) {
                s.imageWidth = opts.outWidth
                s.imageHeight = opts.outHeight
            }
        }
    }

    private fun resolveSessionLocked(windowId: String?): MutableSession? {
        val s = session ?: return null
        val target = windowId?.trim().orEmpty()
        if (target.isEmpty() || s.windowId == target) return s
        return null
    }

    private fun noActiveWindowMessage(windowId: String?): String =
        if (windowId.isNullOrBlank()) {
            "No floating image canvas window is currently open. Call capture_image_window first."
        } else {
            "No active image canvas window matched '$windowId'."
        }

    private fun activeThemePrimaryArgb(): Int =
        settingsStore?.current()?.hudColorTheme?.primaryArgb ?: HudColorTheme.JARVIS_AMBER.primaryArgb

    internal fun resolveScreenMetrics(): ScreenMetricsSnapshot {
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
            return ScreenMetricsSnapshot(w, h, density, topInset, bottomInset)
        }
        return ScreenMetricsSnapshot(1080, 2400, 3f, 96, 72)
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
                combine(activeCanvas, themeFlow, hyperIslandPrimaryFlow) { snap, settings, islandPrimary ->
                    Triple(snap, settings.hudColorTheme, islandPrimary)
                }.collectLatest { (snap, theme, islandPrimary) ->
                    renderWindow(snap, theme, hyperIslandPrimary = islandPrimary)
                }
            } else {
                combine(activeCanvas, hyperIslandPrimaryFlow) { snap, islandPrimary ->
                    snap to islandPrimary
                }.collectLatest { (snap, islandPrimary) ->
                    renderWindow(snap, HudColorTheme.JARVIS_AMBER, hyperIslandPrimary = islandPrimary)
                }
            }
        }
    }

    private fun renderWindow(
        snap: ImageCanvasSnapshot?,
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
            if (params.x != snap.xPx || params.y != snap.yPx || params.width != targetW || params.height != targetH) {
                params.x = snap.xPx
                params.y = snap.yPx
                params.width = targetW
                params.height = targetH
                runCatching { wm.updateViewLayout(view, params) }
            }
        }
        if (!temporarilyHidden) {
            view.alpha = 1f
            view.visibility = View.VISIBLE
        }
        view.renderSnapshot(snap, theme, suppressStreamingBadge = hyperIslandPrimary)
    }

    private fun ensureWindowAttached(
        ctx: Context,
        wm: WindowManager,
        snap: ImageCanvasSnapshot
    ): JarvisImageCanvasWindowView? {
        val existing = windowView
        if (existing != null && windowAttached) return existing

        val params = buildWindowLayoutParams(snap)
        val view = existing ?: JarvisImageCanvasWindowView(
            context = ctx,
            manager = this,
            windowManager = wm,
            layoutParamsProvider = { windowParams },
            onSaveRequested = {
                workerScope.launch {
                    val res = saveToGallery(ctx)
                    if (!res.ok) flashStatusBanner(res.message.take(36))
                }
            },
            onRotate90Requested = {
                workerScope.launch {
                    applyOperations(listOf(JSONObject().put("op", "rotate").put("degrees", 90)))
                }
            },
            onRetakeRequested = { toggleLens ->
                workerScope.launch { retakeActiveCapture(toggleCameraLens = toggleLens) }
            }
        ).also { windowView = it }

        return runCatching {
            wm.addView(view, params)
            windowParams = params
            windowAttached = true
            Log.i(TAG, "Attached JarvisImageCanvasWindowView (type=${params.type}, ${params.width}x${params.height})")
            view
        }.onFailure { err ->
            Log.w(TAG, "Unable to attach floating image canvas window: ${err.message}")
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

    private fun buildWindowLayoutParams(snap: ImageCanvasSnapshot): WindowManager.LayoutParams {
        val overlayType = if (hostIsAccessibility) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        return WindowManager.LayoutParams(
            if (snap.minimized) WindowManager.LayoutParams.WRAP_CONTENT else snap.widthPx,
            if (snap.minimized) WindowManager.LayoutParams.WRAP_CONTENT else snap.heightPx,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = snap.xPx
            y = snap.yPx
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            title = "JarvisImageCanvas"
        }
    }

    companion object {
        private const val TAG = "JarvisImageCanvas"
        const val MAX_HISTORY_DEPTH = 20
        const val SELF_CAPTURE_HIDE_SETTLE_MS = 140L

        fun sanitizeFilename(raw: String?): String {
            val clean = raw?.trim().orEmpty()
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .trim('_', '.')
            return clean.take(64)
        }
    }
}

/**
 * Custom Stark dark-glass system-wide floating Image Canvas Studio window (v6.0.0 Phase 5):
 * - Drag top header bar OR image (when Draw Mode is OFF and zoom == 1x) to move smoothly anywhere on screen
 * - Drag tactile 32dp×32dp bottom-right corner handle to resize live
 * - Pinch Zoom (1x..4x) + pan while zoomed + double-tap reset zoom
 * - Before/After Compare (`👁`) toggle/hold to peek at the original unedited capture
 * - Expanded Draw Studio Mode: interactive tools (`Freehand`, `Arrow`, `Rect`, `Circle`, `Text`, `Eraser`, `Select`),
 *   brush picker (`Marker`, `Pen`, `Hi-Lite`, `Neon`, `Pencil`, `Airbrush`, `Calligraphy`), stroke size cycle,
 *   8 color swatches, and direct vector shape selection, drag-to-move, & delete!
 * - Minimizes cleanly to a tiny draggable thumbnail pill; tap pill to expand back!
 */
@SuppressLint("ViewConstructor")
class JarvisImageCanvasWindowView(
    context: Context,
    private val manager: ImageCanvasManager,
    private val windowManager: WindowManager,
    private val layoutParamsProvider: () -> WindowManager.LayoutParams?,
    private val onSaveRequested: () -> Unit,
    private val onRotate90Requested: () -> Unit,
    private val onRetakeRequested: (toggleLens: Boolean) -> Unit
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var currentSnapshot: ImageCanvasSnapshot? = null
    private var currentTheme: HudColorTheme = HudColorTheme.JARVIS_AMBER
    private var lastDecodedRevision: Int = -1
    private var decodedBitmap: Bitmap? = null
    private var decodedOriginalBitmap: Bitmap? = null
    private var lastOriginalHash: Int = 0

    private var drawModeEnabled: Boolean = false
    private var compareOriginalActive: Boolean = false
    private var activeTool: CanvasDrawTool = CanvasDrawTool.FREEHAND
    private var selectedBrushIndex: Int = 0
    private var selectedStrokeIndex: Int = 1
    private var selectedColorIndex: Int = 0
    private var selectedShapeId: String? = null
    private var noteCounter: Int = 1

    private val studioBrushes = listOf(
        DrawBrush.MARKER to "Marker",
        DrawBrush.PEN to "Pen",
        DrawBrush.HIGHLIGHTER to "Hi-Lite",
        DrawBrush.NEON to "Neon",
        DrawBrush.PENCIL to "Pencil",
        DrawBrush.AIRBRUSH to "Airbrush",
        DrawBrush.CALLIGRAPHY to "Callig"
    )
    private val strokeSizes = listOf(
        "S" to 3.2f,
        "M" to 6.5f,
        "L" to 13f,
        "XL" to 24f
    )
    private val colorSwatches = listOf(
        "#F0B44C" to "Amber",
        "#EF4444" to "Red",
        "#38BDF8" to "Cyan",
        "#10B981" to "Emerald",
        "#FDE047" to "Yellow",
        "#F472B6" to "Pink",
        "#F8FAFC" to "White",
        "#0F172A" to "Black"
    )

    // Full card container
    private val expandedCard: FrameLayout
    private val expandedBg: GradientDrawable
    private val headerBar: LinearLayout
    private val headerDot: View
    private val titleView: TextView
    private val streamingBadgeView: TextView
    private val streamingBadgeBg: GradientDrawable
    private var streamingPulseAnimator: ValueAnimator? = null
    private val sourceBadgeView: TextView
    private val sourceBadgeBg: GradientDrawable
    private val canvasImageView: InteractiveCanvasImageView
    private val statusPillView: TextView
    private val compareBadgeView: TextView
    private val drawStudioContainer: LinearLayout
    private val toolBtnMap = LinkedHashMap<CanvasDrawTool, Pair<TextView, GradientDrawable>>()
    private val deleteSelectedBtn: TextView
    private val brushCycleBtn: TextView
    private val sizeCycleBtn: TextView
    private val swatchViews = mutableListOf<View>()
    private val drawToggleBtn: TextView
    private val drawToggleBg: GradientDrawable
    private val compareBtn: TextView
    private val compareBtnBg: GradientDrawable
    private val undoBtn: TextView
    private val redoBtn: TextView
    private val lensSwitchBtn: TextView
    private val resizeGripView: ResizeGripView

    // Minimized floating thumbnail pill
    private val minimizedPill: LinearLayout
    private val minimizedBg: GradientDrawable
    private val miniThumbView: ImageView
    private val miniTitleView: TextView

    init {
        val pad = (2f * density).roundToInt()
        setPadding(pad, pad, pad, pad)

        // ----- EXPANDED CARD -----
        expandedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 15f * density
            setColor(0xE8080B12.toInt())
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
            setBackgroundColor(0x30FFFFFF)
            setPadding((10f * density).roundToInt(), (6f * density).roundToInt(), (6f * density).roundToInt(), (6f * density).roundToInt())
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
            text = "Image Canvas"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFF4F7FB.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        streamingBadgeBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 8f * density
            setColor(0x40F0B44C)
            setStroke((0.9f * density).roundToInt().coerceAtLeast(1), 0xCCF0B44C.toInt())
        }
        streamingBadgeView = TextView(context).apply {
            text = "Scanning…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFFFF3D6.toInt())
            background = streamingBadgeBg
            visibility = View.GONE
            setPadding((6f * density).roundToInt(), (2f * density).roundToInt(), (6f * density).roundToInt(), (2f * density).roundToInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = (4f * density).roundToInt()
                marginEnd = (2f * density).roundToInt()
            }
        }

        sourceBadgeBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 7f * density
            setColor(0x2EF0B44C)
            setStroke((0.8f * density).roundToInt().coerceAtLeast(1), 0x88F0B44C.toInt())
        }
        sourceBadgeView = TextView(context).apply {
            text = "CAM"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(0xFFFFF3D6.toInt())
            background = sourceBadgeBg
            setPadding((5f * density).roundToInt(), (2f * density).roundToInt(), (5f * density).roundToInt(), (2f * density).roundToInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = (4f * density).roundToInt()
                marginEnd = (4f * density).roundToInt()
            }
        }

        val minBtn = createHeaderIconButton("—", "Minimize image canvas") {
            manager.setMinimized(true)
        }
        val closeBtn = createHeaderIconButton("×", "Close image canvas") {
            manager.close()
        }

        headerBar.addView(headerDot)
        headerBar.addView(titleView)
        headerBar.addView(streamingBadgeView)
        headerBar.addView(sourceBadgeView)
        headerBar.addView(minBtn)
        headerBar.addView(closeBtn)
        contentCol.addView(headerBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 2. Center Interactive Image Canvas Frame (supports Pinch Zoom 1x..4x, Compare, Vector Select/Drag, Shape Tools)
        val imageStage = FrameLayout(context).apply {
            setBackgroundColor(0xFF04060A.toInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        canvasImageView = InteractiveCanvasImageView(
            context = context,
            isDrawModeProvider = { drawModeEnabled },
            activeToolProvider = { activeTool },
            activeColorProvider = { ImageCanvasEngine.parseColorArgb(colorSwatches[selectedColorIndex].first) },
            activeStrokeDpProvider = { currentStrokeWidthDp() },
            vectorShapesProvider = { manager.listVectorShapes() },
            selectedShapeIdProvider = { selectedShapeId },
            onSelectShape = { id ->
                selectedShapeId = id
                refreshSelectionUi()
            },
            onMoveSelectedShape = { id, dx, dy ->
                manager.commitUserVectorPatch(DrawingShapePatch(action = "move", shapeId = id, dx = dx, dy = dy))
            },
            onStrokeCompleted = { pts ->
                val brush = if (activeTool == CanvasDrawTool.ERASER) DrawBrush.ERASER else studioBrushes[selectedBrushIndex].first
                manager.commitUserStroke(pts, colorSwatches[selectedColorIndex].first, brush, currentStrokeWidthDp())
            },
            onTwoPointShapeCompleted = { tool, x1, y1, x2, y2 ->
                val hex = colorSwatches[selectedColorIndex].first
                val brush = studioBrushes[selectedBrushIndex].first
                val sw = currentStrokeWidthDp().toDouble()
                val sx = (x1 * 1000f).roundToInt(); val sy = (y1 * 1000f).roundToInt()
                val ex = (x2 * 1000f).roundToInt(); val ey = (y2 * 1000f).roundToInt()
                val shapeObj = when (tool) {
                    CanvasDrawTool.ARROW -> JSONObject()
                        .put("op", "draw").put("shape", "arrow")
                        .put("x1", sx).put("y1", sy).put("x2", ex).put("y2", ey)
                        .put("color", hex).put("brush", brush.wireName).put("stroke_width", sw)
                    CanvasDrawTool.RECT -> JSONObject()
                        .put("op", "draw").put("shape", "rounded_rect")
                        .put("x1", sx).put("y1", sy).put("x2", ex).put("y2", ey)
                        .put("color", hex).put("brush", brush.wireName).put("stroke_width", sw)
                    CanvasDrawTool.CIRCLE -> {
                        val cx = ((x1 + x2) * 500f).roundToInt()
                        val cy = ((y1 + y2) * 500f).roundToInt()
                        val rx = (abs(x2 - x1) * 500f).roundToInt().coerceAtLeast(24)
                        val ry = (abs(y2 - y1) * 500f).roundToInt().coerceAtLeast(24)
                        JSONObject()
                            .put("op", "draw").put("shape", "ellipse")
                            .put("x", cx).put("y", cy).put("rx", rx).put("ry", ry)
                            .put("color", hex).put("brush", brush.wireName).put("stroke_width", sw)
                    }
                    else -> null
                }
                if (shapeObj != null) {
                    manager.commitUserShape(shapeObj, brush)
                }
            },
            onTextTapPlaced = { nx, ny ->
                val hex = colorSwatches[selectedColorIndex].first
                val idx = noteCounter++
                val textObj = JSONObject()
                    .put("op", "draw").put("shape", "text")
                    .put("text", "Note $idx")
                    .put("x", (nx * 1000f).roundToInt())
                    .put("y", (ny * 1000f).roundToInt())
                    .put("color", hex)
                    .put("badge", true)
                manager.commitUserShape(textObj, DrawBrush.MARKER)
            },
            dragFallbackListener = createWindowDragTouchListener(allowTapRestore = false)
        )
        imageStage.addView(canvasImageView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        compareBadgeView = TextView(context).apply {
            text = "ORIGINAL"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(0xFFFFF3D6.toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * density
                setColor(0xCC080C14.toInt())
                setStroke((1f * density).roundToInt().coerceAtLeast(1), 0xCCF0B44C.toInt())
            }
            setPadding((8f * density).roundToInt(), (3f * density).roundToInt(), (8f * density).roundToInt(), (3f * density).roundToInt())
            visibility = View.GONE
            layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = (8f * density).roundToInt()
                topMargin = (8f * density).roundToInt()
            }
        }
        imageStage.addView(compareBadgeView)

        statusPillView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFF8FAFC.toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(0xDD080C14.toInt())
                setStroke((1f * density).roundToInt().coerceAtLeast(1), 0xCCF0B44C.toInt())
            }
            setPadding((10f * density).roundToInt(), (4f * density).roundToInt(), (10f * density).roundToInt(), (4f * density).roundToInt())
            visibility = View.GONE
            layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = (8f * density).roundToInt()
            }
        }
        imageStage.addView(statusPillView)
        contentCol.addView(imageStage)

        // 3. Expanded Draw Mode Studio Controls (2 compact rows, shown when Draw Mode is ON)
        drawStudioContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x32000000)
            visibility = View.GONE
        }

        // Row 3a: Interactive Tools (`Freehand`, `Arrow`, `Rect`, `Circle`, `Text`, `Eraser`, `Select`) + Selected Delete
        val toolScroller = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val toolRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((6f * density).roundToInt(), (4f * density).roundToInt(), (6f * density).roundToInt(), (2f * density).roundToInt())
        }
        for (tool in CanvasDrawTool.entries) {
            val bg = createToolbarChipBg(active = tool == activeTool)
            val btn = createToolbarButton(tool.label, "Select ${tool.label} tool", bg) {
                activeTool = tool
                if (tool != CanvasDrawTool.SELECT) {
                    selectedShapeId = null
                }
                refreshStudioToolUi()
            }
            toolBtnMap[tool] = btn to bg
            toolRow.addView(btn)
        }
        deleteSelectedBtn = createToolbarButton("🗑", "Delete selected shape") {
            val sid = selectedShapeId
            if (!sid.isNullOrBlank()) {
                selectedShapeId = null
                refreshSelectionUi()
                manager.commitUserVectorPatch(DrawingShapePatch(action = "delete", shapeId = sid))
            }
        }.apply {
            visibility = View.GONE
            setTextColor(0xFFFCA5A5.toInt())
        }
        toolRow.addView(deleteSelectedBtn)
        toolScroller.addView(toolRow)
        drawStudioContainer.addView(toolScroller)

        // Row 3b: Brush picker + Stroke size cycle + 8 Color Swatches
        val styleScroller = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val styleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((6f * density).roundToInt(), (2f * density).roundToInt(), (6f * density).roundToInt(), (4f * density).roundToInt())
        }
        brushCycleBtn = createToolbarButton("Marker", "Cycle studio brush") {
            selectedBrushIndex = (selectedBrushIndex + 1) % studioBrushes.size
            brushCycleBtn.text = studioBrushes[selectedBrushIndex].second
        }
        sizeCycleBtn = createToolbarButton("M", "Cycle stroke width") {
            selectedStrokeIndex = (selectedStrokeIndex + 1) % strokeSizes.size
            sizeCycleBtn.text = strokeSizes[selectedStrokeIndex].first
        }
        styleRow.addView(brushCycleBtn)
        styleRow.addView(sizeCycleBtn)

        val swatchSize = (18f * density).roundToInt()
        val swatchGap = (5f * density).roundToInt()
        colorSwatches.forEachIndexed { idx, (_, label) ->
            val v = View(context).apply {
                contentDescription = "Ink color $label"
                layoutParams = LinearLayout.LayoutParams(swatchSize, swatchSize).apply {
                    marginStart = swatchGap / 2
                    marginEnd = swatchGap / 2
                }
                setOnClickListener {
                    selectedColorIndex = idx
                    refreshSwatchSelection()
                }
            }
            swatchViews.add(v)
            styleRow.addView(v)
        }
        refreshSwatchSelection()
        styleScroller.addView(styleRow)
        drawStudioContainer.addView(styleScroller)
        contentCol.addView(drawStudioContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 4. Compact Bottom Stark Toolbar (leaves 32dp right clearance for corner resize grip)
        val toolbarScroller = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(0x22FFFFFF)
        }
        val toolbarRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((6f * density).roundToInt(), (5f * density).roundToInt(), (32f * density).roundToInt(), (5f * density).roundToInt())
        }

        drawToggleBg = createToolbarChipBg(active = false)
        drawToggleBtn = createToolbarButton("Draw", "Toggle studio drawing tools", drawToggleBg) {
            drawModeEnabled = !drawModeEnabled
            if (!drawModeEnabled) selectedShapeId = null
            drawStudioContainer.visibility = if (drawModeEnabled) View.VISIBLE else View.GONE
            refreshDrawToggleVisual()
            refreshStudioToolUi()
        }
        compareBtnBg = createToolbarChipBg(active = false)
        compareBtn = createToolbarButton("👁", "Compare with original capture", compareBtnBg) {
            compareOriginalActive = !compareOriginalActive
            applyCompareDisplay()
        }.apply {
            setOnLongClickListener {
                compareOriginalActive = true
                applyCompareDisplay()
                true
            }
        }
        val rotateBtn = createToolbarButton("↻", "Rotate 90 degrees") { onRotate90Requested() }
        undoBtn = createToolbarButton("↶", "Undo") { manager.undo() }
        redoBtn = createToolbarButton("↷", "Redo") { manager.redo() }
        val retakeBtn = createToolbarButton("⟳", "Retake capture") { onRetakeRequested(false) }
        lensSwitchBtn = createToolbarButton("⇄", "Switch front/rear camera") { onRetakeRequested(true) }
        val saveBtn = createToolbarButton("Save", "Save PNG to Gallery") { onSaveRequested() }

        toolbarRow.addView(drawToggleBtn)
        toolbarRow.addView(compareBtn)
        toolbarRow.addView(rotateBtn)
        toolbarRow.addView(undoBtn)
        toolbarRow.addView(redoBtn)
        toolbarRow.addView(retakeBtn)
        toolbarRow.addView(lensSwitchBtn)
        toolbarRow.addView(saveBtn)
        toolbarScroller.addView(toolbarRow)
        contentCol.addView(toolbarScroller, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        expandedCard.addView(contentCol)

        // 5. Tactile 32dp x 32dp Bottom-Right Corner Resize Grip
        val gripSize = (32f * density).roundToInt()
        resizeGripView = ResizeGripView(context).apply {
            contentDescription = "Drag to resize image window"
            layoutParams = LayoutParams(gripSize, gripSize).apply {
                gravity = Gravity.BOTTOM or Gravity.END
            }
            setOnTouchListener(createResizeTouchListener())
        }
        expandedCard.addView(resizeGripView)
        addView(expandedCard, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // ----- MINIMIZED FLOATING THUMBNAIL PILL -----
        minimizedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 22f * density
            setColor(0xE8080B12.toInt())
            setStroke((1.35f * density).roundToInt().coerceAtLeast(1), 0xCCF0B44C.toInt())
        }
        minimizedPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = minimizedBg
            elevation = 8f * density
            setPadding((6f * density).roundToInt(), (5f * density).roundToInt(), (8f * density).roundToInt(), (5f * density).roundToInt())
            visibility = View.GONE
            setOnTouchListener(createWindowDragTouchListener(allowTapRestore = true))
        }

        val thumbSz = (30f * density).roundToInt()
        miniThumbView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 8f * density
                setColor(0xFF111827.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(thumbSz, thumbSz).apply { marginEnd = (7f * density).roundToInt() }
        }
        miniTitleView = TextView(context).apply {
            text = "Canvas"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFF4F7FB.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = (104f * density).roundToInt()
        }
        val expandHint = TextView(context).apply {
            text = "⤢"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(0xFFF0B44C.toInt())
            setPadding((6f * density).roundToInt(), 0, (4f * density).roundToInt(), 0)
        }
        val miniClose = createHeaderIconButton("×", "Close image canvas") { manager.close() }

        minimizedPill.addView(miniThumbView)
        minimizedPill.addView(miniTitleView)
        minimizedPill.addView(expandHint)
        minimizedPill.addView(miniClose)
        addView(minimizedPill, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        refreshStudioToolUi()
    }

    private fun currentStrokeWidthDp(): Float {
        val base = strokeSizes[selectedStrokeIndex].second
        return if (studioBrushes[selectedBrushIndex].first == DrawBrush.HIGHLIGHTER) {
            (base * 2.2f).coerceIn(14f, 44f)
        } else base
    }

    fun renderSnapshot(
        snap: ImageCanvasSnapshot,
        theme: HudColorTheme,
        suppressStreamingBadge: Boolean = false
    ) {
        currentSnapshot = snap
        currentTheme = theme

        val accent = theme.primaryArgb
        val highlight = theme.accentArgb
        expandedBg.setStroke((1.35f * density).roundToInt().coerceAtLeast(1), ImageCanvasEngine.withAlpha(accent, 185))
        minimizedBg.setStroke((1.35f * density).roundToInt().coerceAtLeast(1), ImageCanvasEngine.withAlpha(accent, 205))
        (headerDot.background as? GradientDrawable)?.setColor(highlight)
        sourceBadgeBg.setColor(ImageCanvasEngine.withAlpha(accent, 44))
        sourceBadgeBg.setStroke((0.8f * density).roundToInt().coerceAtLeast(1), ImageCanvasEngine.withAlpha(accent, 140))
        sourceBadgeView.setTextColor(highlight)
        resizeGripView.setAccentColor(accent)
        refreshDrawToggleVisual()
        refreshStudioToolUi()

        titleView.text = snap.title
        miniTitleView.text = snap.title
        val cleanStreamStatus = snap.streamingStatus.trim().lowercase(Locale.US)
        val streamLabel = when (cleanStreamStatus) {
            "scanning" -> "Scanning…"
            "drawing" -> "Drawing…"
            "refining" -> "Refining…"
            else -> ""
        }
        if (streamLabel.isNotEmpty() && !suppressStreamingBadge) {
            streamingBadgeBg.setColor(ImageCanvasEngine.withAlpha(accent, 68))
            streamingBadgeBg.setStroke((0.9f * density).roundToInt().coerceAtLeast(1), ImageCanvasEngine.withAlpha(accent, 215))
            streamingBadgeView.setTextColor(highlight)
            streamingBadgeView.text = streamLabel
            streamingBadgeView.visibility = View.VISIBLE
            startStreamingPulse()
        } else {
            streamingBadgeView.visibility = View.GONE
            stopStreamingPulse()
        }
        sourceBadgeView.text = if (snap.source == "screen") {
            "SCREEN"
        } else if (snap.cameraLens == "front") {
            "FRONT"
        } else {
            "BACK"
        }
        lensSwitchBtn.visibility = if (snap.source == "camera") View.VISIBLE else View.GONE

        undoBtn.alpha = if (snap.canUndo) 1f else 0.36f
        undoBtn.isEnabled = snap.canUndo
        redoBtn.alpha = if (snap.canRedo) 1f else 0.36f
        redoBtn.isEnabled = snap.canRedo

        if (selectedShapeId != null && selectedShapeId !in snap.vectorShapeIds) {
            selectedShapeId = null
            refreshSelectionUi()
        }

        if (snap.statusBanner.isNotBlank()) {
            statusPillView.text = snap.statusBanner
            statusPillView.visibility = View.VISIBLE
        } else {
            statusPillView.visibility = View.GONE
        }

        if (snap.minimized) {
            expandedCard.visibility = View.GONE
            minimizedPill.visibility = View.VISIBLE
        } else {
            minimizedPill.visibility = View.GONE
            expandedCard.visibility = View.VISIBLE
        }

        val origHash = snap.originalBytes.contentHashCode()
        if (origHash != lastOriginalHash) {
            lastOriginalHash = origHash
            val nextOrig = runCatching {
                BitmapFactory.decodeByteArray(snap.originalBytes, 0, snap.originalBytes.size)
            }.getOrNull()
            if (nextOrig != null) {
                val oldOrig = decodedOriginalBitmap
                decodedOriginalBitmap = nextOrig
                if (oldOrig != null && oldOrig !== nextOrig && !oldOrig.isRecycled) oldOrig.recycle()
            }
        }

        if (snap.revision != lastDecodedRevision) {
            lastDecodedRevision = snap.revision
            val nextBmp = runCatching {
                BitmapFactory.decodeByteArray(snap.currentBytes, 0, snap.currentBytes.size)
            }.getOrNull()
            if (nextBmp != null) {
                val old = decodedBitmap
                decodedBitmap = nextBmp
                miniThumbView.setImageBitmap(nextBmp)
                applyCompareDisplay()
                if (old != null && old !== nextBmp && !old.isRecycled) {
                    old.recycle()
                }
            }
        } else {
            canvasImageView.invalidate()
        }
    }

    private fun applyCompareDisplay() {
        val accent = currentTheme.primaryArgb
        if (compareOriginalActive && decodedOriginalBitmap != null) {
            canvasImageView.setDisplayBitmap(decodedOriginalBitmap)
            compareBadgeView.visibility = View.VISIBLE
            compareBtnBg.setColor(ImageCanvasEngine.withAlpha(accent, 195))
            compareBtn.setTextColor(0xFF080A0E.toInt())
        } else {
            compareOriginalActive = false
            canvasImageView.setDisplayBitmap(decodedBitmap)
            compareBadgeView.visibility = View.GONE
            compareBtnBg.setColor(0x28FFFFFF)
            compareBtn.setTextColor(0xFFF4F7FB.toInt())
        }
    }

    fun releaseResources() {
        stopStreamingPulse()
        canvasImageView.setDisplayBitmap(null)
        miniThumbView.setImageBitmap(null)
        decodedBitmap?.let { if (!it.isRecycled) it.recycle() }
        decodedBitmap = null
        decodedOriginalBitmap?.let { if (!it.isRecycled) it.recycle() }
        decodedOriginalBitmap = null
        lastDecodedRevision = -1
        lastOriginalHash = 0
    }

    private fun startStreamingPulse() {
        val animatorsOn = runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
        if (!animatorsOn) {
            streamingBadgeView.alpha = 1f
            return
        }
        if (streamingPulseAnimator?.isRunning == true) return
        streamingPulseAnimator = ValueAnimator.ofFloat(0.45f, 1.0f).apply {
            duration = 620L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                streamingBadgeView.alpha = anim.animatedValue as Float
            }
            start()
        }
    }

    private fun stopStreamingPulse() {
        streamingPulseAnimator?.cancel()
        streamingPulseAnimator = null
        streamingBadgeView.alpha = 1f
    }

    override fun onDetachedFromWindow() {
        stopStreamingPulse()
        super.onDetachedFromWindow()
    }

    private fun refreshDrawToggleVisual() {
        val accent = currentTheme.primaryArgb
        if (drawModeEnabled) {
            drawToggleBg.setColor(ImageCanvasEngine.withAlpha(accent, 195))
            drawToggleBg.setStroke((1f * density).roundToInt().coerceAtLeast(1), currentTheme.accentArgb)
            drawToggleBtn.setTextColor(0xFF080A0E.toInt())
        } else {
            drawToggleBg.setColor(0x28FFFFFF)
            drawToggleBg.setStroke((0.8f * density).roundToInt().coerceAtLeast(1), 0x44FFFFFF)
            drawToggleBtn.setTextColor(0xFFF4F7FB.toInt())
        }
    }

    private fun refreshStudioToolUi() {
        val accent = currentTheme.primaryArgb
        for ((tool, pair) in toolBtnMap) {
            val (btn, bg) = pair
            val active = tool == activeTool
            if (active) {
                bg.setColor(ImageCanvasEngine.withAlpha(accent, 200))
                bg.setStroke((1f * density).roundToInt().coerceAtLeast(1), currentTheme.accentArgb)
                btn.setTextColor(0xFF080A0E.toInt())
            } else {
                bg.setColor(0x24FFFFFF)
                bg.setStroke((0.8f * density).roundToInt().coerceAtLeast(1), 0x40FFFFFF)
                btn.setTextColor(0xFFF4F7FB.toInt())
            }
        }
        refreshSelectionUi()
    }

    private fun refreshSelectionUi() {
        deleteSelectedBtn.visibility = if (drawModeEnabled && activeTool == CanvasDrawTool.SELECT && !selectedShapeId.isNullOrBlank()) {
            View.VISIBLE
        } else {
            View.GONE
        }
        canvasImageView.invalidate()
    }

    private fun refreshSwatchSelection() {
        swatchViews.forEachIndexed { idx, v ->
            val argb = ImageCanvasEngine.parseColorArgb(colorSwatches[idx].first)
            val selected = idx == selectedColorIndex
            v.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(argb)
                setStroke(
                    ((if (selected) 2.2f else 1f) * density).roundToInt().coerceAtLeast(1),
                    if (selected) 0xFFFFFFFF.toInt() else 0x80FFFFFF.toInt()
                )
            }
            v.scaleX = if (selected) 1.18f else 1.0f
            v.scaleY = if (selected) 1.18f else 1.0f
        }
    }

    private fun createHeaderIconButton(label: String, desc: String, onClick: () -> Unit): TextView {
        val sz = (24f * density).roundToInt()
        return TextView(context).apply {
            text = label
            contentDescription = desc
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFE2E8F0.toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x28FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                marginStart = (4f * density).roundToInt()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createToolbarChipBg(active: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 9f * density
        setColor(if (active) 0xCCF0B44C.toInt() else 0x28FFFFFF)
        setStroke((0.8f * density).roundToInt().coerceAtLeast(1), 0x44FFFFFF)
    }

    private fun createToolbarButton(
        label: String,
        desc: String,
        bg: GradientDrawable = createToolbarChipBg(false),
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        contentDescription = desc
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(0xFFF4F7FB.toInt())
        background = bg
        minWidth = (26f * density).roundToInt()
        setPadding((6.5f * density).roundToInt(), (3.5f * density).roundToInt(), (6.5f * density).roundToInt(), (3.5f * density).roundToInt())
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = (4f * density).roundToInt()
        }
        setOnClickListener { onClick() }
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
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!moved && hypot(dx.toDouble(), dy.toDouble()) > touchSlop * 0.6) {
                        moved = true
                    }
                    if (moved) {
                        val metrics = manager.resolveScreenMetrics()
                        val curW = if (params.width > 0) params.width else width.coerceAtLeast((120f * density).roundToInt())
                        val curH = if (params.height > 0) params.height else height.coerceAtLeast((44f * density).roundToInt())
                        val clamped = ImageCanvasEngine.clampWindowBounds(
                            xPx = (startX + dx).roundToInt(),
                            yPx = (startY + dy).roundToInt(),
                            widthPx = curW,
                            heightPx = curH,
                            screenWidthPx = metrics.widthPx,
                            screenHeightPx = metrics.heightPx,
                            minWidthPx = curW,
                            minHeightPx = curH,
                            maxWidthPx = metrics.widthPx,
                            maxHeightPx = metrics.heightPx,
                            topInsetPx = metrics.topInsetPx,
                            bottomInsetPx = metrics.bottomInsetPx,
                            edgeMarginPx = (4f * density).roundToInt()
                        )
                        params.x = clamped.xPx
                        params.y = clamped.yPx
                        runCatching { windowManager.updateViewLayout(this@JarvisImageCanvasWindowView, params) }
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
                    val minW = (ImageCanvasEngine.MIN_WINDOW_WIDTH_DP * density).roundToInt()
                    val minH = (ImageCanvasEngine.MIN_WINDOW_HEIGHT_DP * density).roundToInt()
                    val maxW = (metrics.widthPx - (16f * density).roundToInt()).coerceAtLeast(minW)
                    val maxH = (metrics.heightPx * 0.80f).roundToInt().coerceAtLeast(minH)

                    val desiredW = (startW + (ev.rawX - downRawX)).roundToInt()
                    val desiredH = (startH + (ev.rawY - downRawY)).roundToInt()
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
                    if (params.width != clamped.widthPx || params.height != clamped.heightPx ||
                        params.x != clamped.xPx || params.y != clamped.yPx
                    ) {
                        params.x = clamped.xPx
                        params.y = clamped.yPx
                        params.width = clamped.widthPx
                        params.height = clamped.heightPx
                        runCatching { windowManager.updateViewLayout(this@JarvisImageCanvasWindowView, params) }
                    }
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

    /**
     * Renders the active canvas bitmap with Pinch Zoom (1x..4x), double-tap zoom reset, live shape &
     * freehand preview, direct vector shape selection/drag bounding box, and window-drag fallback.
     */
    private class InteractiveCanvasImageView(
        context: Context,
        private val isDrawModeProvider: () -> Boolean,
        private val activeToolProvider: () -> CanvasDrawTool,
        private val activeColorProvider: () -> Int,
        private val activeStrokeDpProvider: () -> Float,
        private val vectorShapesProvider: () -> List<NormalizedCanvasShape>,
        private val selectedShapeIdProvider: () -> String?,
        private val onSelectShape: (String?) -> Unit,
        private val onMoveSelectedShape: (shapeId: String, dx01: Float, dy01: Float) -> Unit,
        private val onStrokeCompleted: (List<Pair<Float, Float>>) -> Unit,
        private val onTwoPointShapeCompleted: (tool: CanvasDrawTool, x1: Float, y1: Float, x2: Float, y2: Float) -> Unit,
        private val onTextTapPlaced: (nx: Float, ny: Float) -> Unit,
        private val dragFallbackListener: OnTouchListener
    ) : View(context) {

        private val density = resources.displayMetrics.density
        private var bitmap: Bitmap? = null
        private val imageDestRect = RectF()
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private val previewPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 5.5f * density
        }
        private val selectBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
            color = 0xFF38BDF8.toInt()
            pathEffect = DashPathEffect(floatArrayOf(8f * density, 5f * density), 0f)
        }

        // Pinch Zoom (1x..4x) + pan state
        private var zoomScale: Float = 1f
        private var panX: Float = 0f
        private var panY: Float = 0f
        private var lastPanTouchX: Float = 0f
        private var lastPanTouchY: Float = 0f
        private var isPanningZoomed: Boolean = false

        // Drawing / vector drag state
        private val activeNormPoints = mutableListOf<Pair<Float, Float>>()
        private val previewPath = Path()
        private var drawingActive = false
        private var startNormX = 0f
        private var startNormY = 0f
        private var curNormX = 0f
        private var curNormY = 0f
        private var draggingSelectedShapeId: String? = null
        private var dragDeltaNormX = 0f
        private var dragDeltaNormY = 0f

        private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val next = (zoomScale * detector.scaleFactor).coerceIn(1f, 4f)
                zoomScale = next
                if (zoomScale <= 1.02f) {
                    zoomScale = 1f
                    panX = 0f
                    panY = 0f
                } else {
                    clampPan()
                }
                drawingActive = false
                activeNormPoints.clear()
                invalidate()
                return true
            }
        })

        private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                zoomScale = 1f
                panX = 0f
                panY = 0f
                invalidate()
                return true
            }
        })

        fun setDisplayBitmap(bmp: Bitmap?) {
            bitmap = bmp
            computeImageDestRect()
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            computeImageDestRect()
        }

        private fun computeImageDestRect() {
            val bmp = bitmap
            if (bmp == null || bmp.isRecycled || width <= 0 || height <= 0) {
                imageDestRect.setEmpty()
                return
            }
            val bw = bmp.width.toFloat().coerceAtLeast(1f)
            val bh = bmp.height.toFloat().coerceAtLeast(1f)
            val scale = min(width.toFloat() / bw, height.toFloat() / bh)
            val dw = bw * scale
            val dh = bh * scale
            val left = (width - dw) * 0.5f
            val top = (height - dh) * 0.5f
            imageDestRect.set(left, top, left + dw, top + dh)
            clampPan()
        }

        private fun clampPan() {
            val maxPanX = ((width * (zoomScale - 1f)) * 0.5f).coerceAtLeast(0f)
            val maxPanY = ((height * (zoomScale - 1f)) * 0.5f).coerceAtLeast(0f)
            panX = panX.coerceIn(-maxPanX, maxPanX)
            panY = panY.coerceIn(-maxPanY, maxPanY)
        }

        private fun viewToNormalized(vx: Float, vy: Float): Pair<Float, Float> {
            val cx = width * 0.5f
            val cy = height * 0.5f
            val unzoomX = (vx - cx - panX) / zoomScale + cx
            val unzoomY = (vy - cy - panY) / zoomScale + cy
            val nx = ((unzoomX - imageDestRect.left) / imageDestRect.width()).coerceIn(0f, 1f)
            val ny = ((unzoomY - imageDestRect.top) / imageDestRect.height()).coerceIn(0f, 1f)
            return nx to ny
        }

        override fun onDraw(canvas: Canvas) {
            val bmp = bitmap
            if (bmp == null || bmp.isRecycled || imageDestRect.isEmpty) return

            canvas.save()
            val cx = width * 0.5f
            val cy = height * 0.5f
            canvas.translate(cx + panX, cy + panY)
            canvas.scale(zoomScale, zoomScale)
            canvas.translate(-cx, -cy)

            canvas.drawBitmap(bmp, null, imageDestRect, bitmapPaint)

            // Selected vector shape bounding box overlay (Select/Move mode)
            val selId = selectedShapeIdProvider()
            if (isDrawModeProvider() && activeToolProvider() == CanvasDrawTool.SELECT && !selId.isNullOrBlank()) {
                val target = vectorShapesProvider().firstOrNull { it.id == selId }
                if (target != null) {
                    val b = DrawingStudioHelper.computeNormalizedShapeBounds01(target)
                    val dx = if (draggingSelectedShapeId == selId) dragDeltaNormX else 0f
                    val dy = if (draggingSelectedShapeId == selId) dragDeltaNormY else 0f
                    val r = RectF(
                        imageDestRect.left + (b[0] + dx) * imageDestRect.width() - 4f * density,
                        imageDestRect.top + (b[1] + dy) * imageDestRect.height() - 4f * density,
                        imageDestRect.left + (b[2] + dx) * imageDestRect.width() + 4f * density,
                        imageDestRect.top + (b[3] + dy) * imageDestRect.height() + 4f * density
                    )
                    canvas.drawRoundRect(r, 6f * density, 6f * density, selectBoxPaint)
                }
            }

            // Live drawing preview
            if (drawingActive) {
                val tool = activeToolProvider()
                previewPaint.strokeWidth = (activeStrokeDpProvider() * density * 0.65f).coerceIn(2f * density, 24f * density)
                previewPaint.color = if (tool == CanvasDrawTool.ERASER) 0xAAEF4444.toInt() else activeColorProvider()
                when (tool) {
                    CanvasDrawTool.FREEHAND, CanvasDrawTool.ERASER -> {
                        if (activeNormPoints.isNotEmpty()) {
                            previewPath.reset()
                            val p0 = activeNormPoints[0]
                            previewPath.moveTo(
                                imageDestRect.left + p0.first * imageDestRect.width(),
                                imageDestRect.top + p0.second * imageDestRect.height()
                            )
                            for (i in 1 until activeNormPoints.size) {
                                val p = activeNormPoints[i]
                                previewPath.lineTo(
                                    imageDestRect.left + p.first * imageDestRect.width(),
                                    imageDestRect.top + p.second * imageDestRect.height()
                                )
                            }
                            canvas.drawPath(previewPath, previewPaint)
                        }
                    }
                    CanvasDrawTool.ARROW -> {
                        val sx = imageDestRect.left + startNormX * imageDestRect.width()
                        val sy = imageDestRect.top + startNormY * imageDestRect.height()
                        val ex = imageDestRect.left + curNormX * imageDestRect.width()
                        val ey = imageDestRect.top + curNormY * imageDestRect.height()
                        canvas.drawLine(sx, sy, ex, ey, previewPaint)
                    }
                    CanvasDrawTool.RECT -> {
                        val l = imageDestRect.left + min(startNormX, curNormX) * imageDestRect.width()
                        val r = imageDestRect.left + kotlin.math.max(startNormX, curNormX) * imageDestRect.width()
                        val t = imageDestRect.top + min(startNormY, curNormY) * imageDestRect.height()
                        val b = imageDestRect.top + kotlin.math.max(startNormY, curNormY) * imageDestRect.height()
                        canvas.drawRoundRect(RectF(l, t, r, b), 8f * density, 8f * density, previewPaint)
                    }
                    CanvasDrawTool.CIRCLE -> {
                        val l = imageDestRect.left + min(startNormX, curNormX) * imageDestRect.width()
                        val r = imageDestRect.left + kotlin.math.max(startNormX, curNormX) * imageDestRect.width()
                        val t = imageDestRect.top + min(startNormY, curNormY) * imageDestRect.height()
                        val b = imageDestRect.top + kotlin.math.max(startNormY, curNormY) * imageDestRect.height()
                        canvas.drawOval(RectF(l, t, r, b), previewPaint)
                    }
                    else -> Unit
                }
            }
            canvas.restore()
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)
            if (scaleDetector.isInProgress || event.pointerCount >= 2) {
                drawingActive = false
                draggingSelectedShapeId = null
                return true
            }

            if (!isDrawModeProvider()) {
                if (zoomScale > 1.02f) {
                    // Pan inside zoomed canvas when Draw Mode is OFF
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            lastPanTouchX = event.x
                            lastPanTouchY = event.y
                            isPanningZoomed = true
                            return true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (isPanningZoomed) {
                                panX += event.x - lastPanTouchX
                                panY += event.y - lastPanTouchY
                                lastPanTouchX = event.x
                                lastPanTouchY = event.y
                                clampPan()
                                invalidate()
                            }
                            return true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            isPanningZoomed = false
                            return true
                        }
                    }
                    return true
                }
                return dragFallbackListener.onTouch(this, event)
            }
            if (imageDestRect.isEmpty) return true

            val (nx, ny) = viewToNormalized(event.x, event.y)
            val tool = activeToolProvider()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startNormX = nx; startNormY = ny
                    curNormX = nx; curNormY = ny
                    when (tool) {
                        CanvasDrawTool.SELECT -> {
                            val hit = vectorShapesProvider().lastOrNull { s ->
                                DrawingStudioHelper.hitTestNormalizedShape(s, nx, ny, tolerance = 0.055f)
                            }
                            onSelectShape(hit?.id)
                            draggingSelectedShapeId = hit?.id
                            dragDeltaNormX = 0f
                            dragDeltaNormY = 0f
                            invalidate()
                        }
                        CanvasDrawTool.TEXT -> {
                            onTextTapPlaced(nx, ny)
                        }
                        CanvasDrawTool.FREEHAND, CanvasDrawTool.ERASER -> {
                            activeNormPoints.clear()
                            activeNormPoints.add(nx to ny)
                            drawingActive = true
                            invalidate()
                        }
                        CanvasDrawTool.ARROW, CanvasDrawTool.RECT, CanvasDrawTool.CIRCLE -> {
                            drawingActive = true
                            invalidate()
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    curNormX = nx; curNormY = ny
                    when (tool) {
                        CanvasDrawTool.SELECT -> {
                            if (draggingSelectedShapeId != null) {
                                dragDeltaNormX = nx - startNormX
                                dragDeltaNormY = ny - startNormY
                                invalidate()
                            }
                        }
                        CanvasDrawTool.FREEHAND, CanvasDrawTool.ERASER -> {
                            if (drawingActive) {
                                val last = activeNormPoints.lastOrNull()
                                if (last == null || abs(last.first - nx) > 0.004f || abs(last.second - ny) > 0.004f) {
                                    if (activeNormPoints.size < ImageCanvasEngine.MAX_DRAW_POINTS) {
                                        activeNormPoints.add(nx to ny)
                                    }
                                }
                                invalidate()
                            }
                        }
                        CanvasDrawTool.ARROW, CanvasDrawTool.RECT, CanvasDrawTool.CIRCLE -> {
                            if (drawingActive) invalidate()
                        }
                        else -> Unit
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    curNormX = nx; curNormY = ny
                    when (tool) {
                        CanvasDrawTool.SELECT -> {
                            val sid = draggingSelectedShapeId
                            if (sid != null && (abs(dragDeltaNormX) > 0.008f || abs(dragDeltaNormY) > 0.008f)) {
                                onMoveSelectedShape(sid, dragDeltaNormX, dragDeltaNormY)
                            }
                            draggingSelectedShapeId = null
                            dragDeltaNormX = 0f
                            dragDeltaNormY = 0f
                            invalidate()
                        }
                        CanvasDrawTool.FREEHAND, CanvasDrawTool.ERASER -> {
                            if (drawingActive) {
                                activeNormPoints.add(nx to ny)
                                val committed = activeNormPoints.toList()
                                activeNormPoints.clear()
                                drawingActive = false
                                invalidate()
                                onStrokeCompleted(committed)
                            }
                        }
                        CanvasDrawTool.ARROW, CanvasDrawTool.RECT, CanvasDrawTool.CIRCLE -> {
                            if (drawingActive) {
                                drawingActive = false
                                invalidate()
                                if (hypot((curNormX - startNormX).toDouble(), (curNormY - startNormY).toDouble()) > 0.015) {
                                    onTwoPointShapeCompleted(tool, startNormX, startNormY, curNormX, curNormY)
                                }
                            }
                        }
                        else -> Unit
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    activeNormPoints.clear()
                    drawingActive = false
                    draggingSelectedShapeId = null
                    dragDeltaNormX = 0f
                    dragDeltaNormY = 0f
                    invalidate()
                    return true
                }
            }
            return true
        }
    }

    /**
     * Crisp Stark corner resize chevron grip (32dp x 32dp touch target).
     */
    private class ResizeGripView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 1.9f * density
            color = 0xCCF0B44C.toInt()
        }

        fun setAccentColor(argb: Int) {
            linePaint.color = ImageCanvasEngine.withAlpha(argb, 215)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val pad = 5.5f * density
            // Two crisp diagonal Stark resize ticks + corner L bracket
            canvas.drawLine(w - pad - 11f * density, h - pad, w - pad, h - pad - 11f * density, linePaint)
            canvas.drawLine(w - pad - 6f * density, h - pad, w - pad, h - pad - 6f * density, linePaint)
        }
    }
}
