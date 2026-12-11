package com.jarvis.assistant.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.jarvis.assistant.JarvisApplication
import com.jarvis.assistant.assist.ImageCanvasEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

class JarvisAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "jarvis-screenshot-worker").apply { isDaemon = true }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        runCatching {
            val container = (applicationContext as? JarvisApplication)?.container
            container?.ambientIndicator?.attachHost(this)
            container?.visualOverlayManager?.attachHost(this)
            (getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.let { wm ->
                container?.imageCanvasManager?.attachWindowHost(wm, this, isAccessibilityHost = true)
                container?.webAppWindowManager?.attachWindowHost(wm, this, isAccessibilityHost = true)
                container?.notesManager?.attachWindowHost(wm, this, isAccessibilityHost = true)
            }
        }
        Log.i(TAG, "JarvisAccessibilityService connected (canPerformGestures=true)")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            currentForegroundPackage = pkg
        }
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onDestroy() {
        runCatching {
            val container = (applicationContext as? JarvisApplication)?.container
            container?.ambientIndicator?.detachHost(this)
            container?.visualOverlayManager?.detachHost(this)
            container?.imageCanvasManager?.detachWindowHost(this)
            container?.webAppWindowManager?.detachWindowHost(this)
            container?.notesManager?.detachWindowHost(this)
        }
        if (instance === this) {
            instance = null
        }
        runCatching { screenshotExecutor.shutdownNow() }
        super.onDestroy()
    }

    /**
     * Resolves the live foreground application package from active Accessibility windows
     * (ignoring J.A.R.V.I.S. overlays), falling back to [currentForegroundPackage].
     */
    fun resolveLiveForegroundPackage(): String {
        val fromTarget = runCatching {
            findTargetApplicationRoot()?.packageName?.toString().orEmpty()
        }.getOrDefault("")
        if (fromTarget.isNotBlank() && fromTarget != packageName) {
            currentForegroundPackage = fromTarget
            return fromTarget
        }
        val fromActive = runCatching {
            rootInActiveWindow?.packageName?.toString().orEmpty()
        }.getOrDefault("")
        if (fromActive.isNotBlank() && fromActive != packageName) {
            currentForegroundPackage = fromActive
            return fromActive
        }
        return currentForegroundPackage
    }

    /**
     * Looks past J.A.R.V.I.S.'s own translucent voice overlay window to target the real
     * underlying application window (e.g. Spotify, WhatsApp, Chrome, Settings, Launcher).
     */
    private fun findTargetApplicationRoot(): AccessibilityNodeInfo? {
        val candidates = runCatching {
            windows
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .mapNotNull { w ->
                    val r = w.root ?: return@mapNotNull null
                    val pkg = r.packageName?.toString().orEmpty()
                    if (pkg == packageName) return@mapNotNull null
                    Triple(w, r, r.childCount)
                }
        }.getOrDefault(emptyList())

        val preferred = candidates
            .sortedWith(
                compareByDescending<Triple<AccessibilityWindowInfo, AccessibilityNodeInfo, Int>> { it.first.isFocused }
                    .thenByDescending { it.first.isActive }
                    .thenByDescending { it.third > 0 }
                    .thenByDescending { it.first.layer }
            )
            .firstOrNull()
            ?.second
        if (preferred != null) return preferred

        val active = rootInActiveWindow
        if (active != null && active.packageName?.toString() != packageName) {
            return active
        }
        return active
    }

    /** Captures the foreground UI tree, retrying briefly once if an overlay just dismissed. */
    suspend fun captureScreenSnapshotAsync(): ScreenSnapshot? {
        val first = captureScreenSnapshot()
        if (first != null && (first.nodes.isNotEmpty() || first.isSensitiveApp) && first.packageName != packageName) {
            return first
        }
        delay(240L)
        return captureScreenSnapshot() ?: first
    }

    fun captureScreenSnapshot(): ScreenSnapshot? {
        val root = findTargetApplicationRoot() ?: return null
        val dm = resources.displayMetrics
        val pkg = root.packageName?.toString().orEmpty().ifBlank { currentForegroundPackage }
        val isSensitive = ScreenTreeSerializer.isSensitivePackage(pkg)

        val nodes = mutableListOf<UiNodeSnapshot>()
        val counter = intArrayOf(1)

        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_DEPTH || nodes.size >= MAX_NODES) return
            if (!node.isVisibleToUser) return

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val hasBounds = rect.width() > 2 && rect.height() > 2

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val clickable = node.isClickable
            val editable = node.isEditable
            val scrollable = node.isScrollable
            val isPassword = node.isPassword

            val isMeaningful = hasBounds && (
                text.isNotBlank() || desc.isNotBlank() || clickable || editable || scrollable
            )

            if (isMeaningful) {
                @Suppress("DEPRECATION")
                val checkedState = if (node.isCheckable) node.isChecked else null
                nodes.add(
                    UiNodeSnapshot(
                        index = counter[0]++,
                        text = if (isSensitive || isPassword) "" else text,
                        contentDescription = if (isSensitive || isPassword) "" else desc,
                        className = node.className?.toString().orEmpty(),
                        viewId = node.viewIdResourceName.orEmpty(),
                        left = rect.left,
                        top = rect.top,
                        right = rect.right,
                        bottom = rect.bottom,
                        clickable = clickable,
                        editable = editable,
                        scrollable = scrollable,
                        checked = checkedState,
                        focused = node.isFocused,
                        isPassword = isPassword
                    )
                )
            }

            for (i in 0 until node.childCount) {
                if (nodes.size >= MAX_NODES) break
                traverse(node.getChild(i), depth + 1)
            }
        }

        traverse(root, 0)
        val snapshot = ScreenSnapshot(
            packageName = pkg,
            screenWidth = dm.widthPixels,
            screenHeight = dm.heightPixels,
            isSensitiveApp = isSensitive,
            nodes = nodes
        )
        lastSnapshot = snapshot
        Log.i(TAG, "captureScreenSnapshot: pkg=$pkg nodes=${nodes.size} sensitive=$isSensitive")
        return snapshot
    }

    suspend fun tapElement(nodeId: Int?, query: String?): Pair<Boolean, String> {
        val snapshot = (if (nodeId != null) lastSnapshot else null) ?: captureScreenSnapshotAsync()
            ?: return false to "Unable to inspect active screen window."

        val target = when {
            nodeId != null -> snapshot.nodes.firstOrNull { it.index == nodeId }
            !query.isNullOrBlank() -> findBestMatchingNode(snapshot.nodes, query)
            else -> null
        } ?: return false to "Element not found on screen (nodeId=$nodeId, query=$query). Try locate_and_tap for visual icons/buttons or read_screen first."

        val isBrowserOrWeb = BROWSER_PACKAGES.any { snapshot.packageName.contains(it, ignoreCase = true) }

        // On native Android views try Accessibility ACTION_CLICK first; on browsers/WebViews prefer physical gesture tap
        if (!isBrowserOrWeb) {
            val root = findTargetApplicationRoot()
            if (root != null) {
                val liveMatch = findLiveNodeByBounds(root, target.left, target.top, target.right, target.bottom)
                if (liveMatch != null) {
                    var clickableNode: AccessibilityNodeInfo? = liveMatch
                    var hops = 0
                    while (clickableNode != null && !clickableNode.isClickable && hops < 4) {
                        clickableNode = clickableNode.parent
                        hops++
                    }
                    if (clickableNode != null && clickableNode.isClickable) {
                        if (clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            val msg = "Tapped #${target.index} (${target.primaryLabel.ifBlank { target.viewId }}) via ACTION_CLICK"
                            Log.i(TAG, msg)
                            return true to msg
                        }
                    }
                }
            }
        }

        // Brief yield so any transitioning voice overlay has cleared touchable insets
        delay(120L)

        val dm = resources.displayMetrics
        val cx = target.centerX.toFloat().coerceIn(8f, (dm.widthPixels - 8).coerceAtLeast(16).toFloat())
        val cy = target.centerY.toFloat().coerceIn(8f, (dm.heightPixels - 8).coerceAtLeast(16).toFloat())
        val tapped = dispatchTap(cx, cy)
        val msg = if (tapped) {
            "Tapped #${target.index} (${target.primaryLabel.ifBlank { target.viewId }}) at (${cx.toInt()}, ${cy.toInt()}) via gesture"
        } else {
            "Failed to dispatch tap gesture on #${target.index}."
        }
        Log.i(TAG, "tapElement result ok=$tapped: $msg")
        return tapped to msg
    }

    suspend fun tapNormalizedCoordinates(
        normX: Float,
        normY: Float,
        longPress: Boolean = false,
        clicks: Int = 1,
        holdMs: Long? = null
    ): Pair<Boolean, String> {
        delay(120L)
        val dm = resources.displayMetrics
        val x = GestureMath.normalizeCoordinate(normX, dm.widthPixels)
        val y = GestureMath.normalizeCoordinate(normY, dm.heightPixels)
        val tapCount = clicks.coerceIn(1, 5)
        val durationMs = when {
            holdMs != null -> holdMs.coerceIn(40L, 5_000L)
            longPress -> 700L
            tapCount > 1 -> 55L
            else -> 60L
        }

        var ok = true
        for (i in 0 until tapCount) {
            ok = dispatchTap(x, y, durationMs = durationMs)
            if (!ok) break
            if (i < tapCount - 1) {
                delay(75L)
            }
        }

        val msg = if (ok) {
            when {
                tapCount == 2 -> "Double-tapped (${x.toInt()}, ${y.toInt()})"
                tapCount == 3 -> "Triple-tapped (${x.toInt()}, ${y.toInt()})"
                tapCount > 3 -> "Tapped (${x.toInt()}, ${y.toInt()}) x$tapCount"
                holdMs != null -> "Held (${x.toInt()}, ${y.toInt()}) for ${durationMs}ms"
                longPress -> "Long-pressed (${x.toInt()}, ${y.toInt()})"
                else -> "Tapped (${x.toInt()}, ${y.toInt()})"
            }
        } else {
            "Gesture dispatch failed."
        }
        Log.i(TAG, "tapNormalizedCoordinates ok=$ok clicks=$tapCount dur=${durationMs}ms: $msg")
        return ok to msg
    }

    suspend fun dragScreen(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 450L,
        holdBeforeDragMs: Long = 0L,
        holdAfterDragMs: Long = 0L
    ): Pair<Boolean, String> {
        delay(120L)
        val dm = resources.displayMetrics
        val sx = GestureMath.normalizeCoordinate(startX, dm.widthPixels)
        val sy = GestureMath.normalizeCoordinate(startY, dm.heightPixels)
        val ex = GestureMath.normalizeCoordinate(endX, dm.widthPixels)
        val ey = GestureMath.normalizeCoordinate(endY, dm.heightPixels)
        val dragMs = durationMs.coerceIn(80L, 4_000L)
        val preHoldMs = holdBeforeDragMs.coerceIn(0L, 3_000L)
        val postHoldMs = holdAfterDragMs.coerceIn(0L, 2_000L)

        val dragPath = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }

        val ok = when {
            preHoldMs > 0L -> {
                val holdPath = Path().apply { moveTo(sx, sy) }
                val holdStroke = GestureDescription.StrokeDescription(holdPath, 0L, preHoldMs, true)
                val heldOk = dispatchGestureAsync(
                    GestureDescription.Builder().addStroke(holdStroke).build(),
                    expectedDurationMs = preHoldMs
                )
                if (!heldOk) {
                    false
                } else {
                    val dragStroke = holdStroke.continueStroke(dragPath, 0L, dragMs, postHoldMs > 0L)
                    val draggedOk = dispatchGestureAsync(
                        GestureDescription.Builder().addStroke(dragStroke).build(),
                        expectedDurationMs = dragMs
                    )
                    if (draggedOk && postHoldMs > 0L) {
                        val settlePath = Path().apply { moveTo(ex, ey) }
                        val settleStroke = dragStroke.continueStroke(settlePath, 0L, postHoldMs, false)
                        dispatchGestureAsync(
                            GestureDescription.Builder().addStroke(settleStroke).build(),
                            expectedDurationMs = postHoldMs
                        )
                    } else {
                        draggedOk
                    }
                }
            }

            postHoldMs > 0L -> {
                val dragStroke = GestureDescription.StrokeDescription(dragPath, 0L, dragMs, true)
                val draggedOk = dispatchGestureAsync(
                    GestureDescription.Builder().addStroke(dragStroke).build(),
                    expectedDurationMs = dragMs
                )
                if (!draggedOk) {
                    false
                } else {
                    val settlePath = Path().apply { moveTo(ex, ey) }
                    val settleStroke = dragStroke.continueStroke(settlePath, 0L, postHoldMs, false)
                    dispatchGestureAsync(
                        GestureDescription.Builder().addStroke(settleStroke).build(),
                        expectedDurationMs = postHoldMs
                    )
                }
            }

            else -> dispatchSwipe(sx, sy, ex, ey, durationMs = dragMs)
        }

        val holdNote = buildString {
            if (preHoldMs > 0L) append(" after ${preHoldMs}ms hold")
            if (postHoldMs > 0L) append(" with ${postHoldMs}ms settle")
        }
        val msg = if (ok) {
            "Dragged from (${sx.toInt()}, ${sy.toInt()}) to (${ex.toInt()}, ${ey.toInt()})$holdNote (${dragMs}ms)."
        } else {
            "Drag gesture failed from (${sx.toInt()}, ${sy.toInt()}) to (${ex.toInt()}, ${ey.toInt()})."
        }
        Log.i(TAG, "dragScreen ok=$ok: $msg")
        return ok to msg
    }

    suspend fun doubleTapAndDrag(
        normX: Float,
        normY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 450L
    ): Pair<Boolean, String> {
        delay(120L)
        val dm = resources.displayMetrics
        val sx = GestureMath.normalizeCoordinate(normX, dm.widthPixels)
        val sy = GestureMath.normalizeCoordinate(normY, dm.heightPixels)
        val ex = GestureMath.normalizeCoordinate(endX, dm.widthPixels)
        val ey = GestureMath.normalizeCoordinate(endY, dm.heightPixels)
        val dragMs = durationMs.coerceIn(100L, 3_000L)

        val tap1Ok = dispatchTap(sx, sy, durationMs = 55L)
        if (!tap1Ok) {
            return false to "Double-tap-and-drag failed on initial tap."
        }
        delay(75L)
        val dragOk = dispatchSwipe(sx, sy, ex, ey, durationMs = dragMs)
        val msg = if (dragOk) {
            "Double-tapped and dragged from (${sx.toInt()}, ${sy.toInt()}) to (${ex.toInt()}, ${ey.toInt()}) (${dragMs}ms)."
        } else {
            "Double-tap-and-drag failed on drag stroke."
        }
        Log.i(TAG, "doubleTapAndDrag ok=$dragOk: $msg")
        return dragOk to msg
    }

    suspend fun pinchScreen(
        centerX: Float = 0.5f,
        centerY: Float = 0.5f,
        direction: String = "out",
        scale: String = "medium",
        angleDeg: Float = 45f,
        durationMs: Long = 420L
    ): Pair<Boolean, String> {
        val resolvedDir = GestureMath.normalizePinchDirection(direction)
            ?: return false to "Invalid pinch direction '$direction'. Use 'out' (zoom in) or 'in' (zoom out)."
        delay(120L)
        val dm = resources.displayMetrics
        val cx = GestureMath.normalizeCoordinate(centerX, dm.widthPixels)
        val cy = GestureMath.normalizeCoordinate(centerY, dm.heightPixels)
        val minDim = minOf(dm.widthPixels, dm.heightPixels)
        val scaleFactor = GestureMath.resolvePinchScale(scale)
        val dur = durationMs.coerceIn(120L, 2_500L)

        val strokes = GestureMath.computePinchEndpoints(
            cx = cx,
            cy = cy,
            minDim = minDim,
            direction = resolvedDir,
            scaleFactor = scaleFactor,
            angleDeg = angleDeg,
            displayWidth = dm.widthPixels,
            displayHeight = dm.heightPixels
        )
        val p1 = Path().apply {
            moveTo(strokes.finger1.start.x, strokes.finger1.start.y)
            lineTo(strokes.finger1.end.x, strokes.finger1.end.y)
        }
        val p2 = Path().apply {
            moveTo(strokes.finger2.start.x, strokes.finger2.start.y)
            lineTo(strokes.finger2.end.x, strokes.finger2.end.y)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0L, dur))
            .addStroke(GestureDescription.StrokeDescription(p2, 0L, dur))
            .build()
        val ok = dispatchGestureAsync(gesture, expectedDurationMs = dur)
        val actionLabel = if (resolvedDir == "out") "zoomed in" else "zoomed out"
        val msg = if (ok) {
            "Pinched $resolvedDir ($actionLabel, scale=$scale) at (${cx.toInt()}, ${cy.toInt()})."
        } else {
            "Pinch-$resolvedDir gesture failed."
        }
        Log.i(TAG, "pinchScreen ok=$ok: $msg")
        return ok to msg
    }

    suspend fun rotateScreen(
        centerX: Float = 0.5f,
        centerY: Float = 0.5f,
        degrees: Float = 90f,
        radius: Float = 0.22f,
        durationMs: Long = 520L
    ): Pair<Boolean, String> {
        delay(120L)
        val dm = resources.displayMetrics
        val cx = GestureMath.normalizeCoordinate(centerX, dm.widthPixels)
        val cy = GestureMath.normalizeCoordinate(centerY, dm.heightPixels)
        val minDim = minOf(dm.widthPixels, dm.heightPixels)
        val clampedRadiusPx = minDim * radius.coerceIn(0.08f, 0.44f)
        val clampedDeg = degrees.coerceIn(-360f, 360f)
        val dur = durationMs.coerceIn(150L, 3_000L)

        val arcs = GestureMath.computeRotateArcPoints(
            cx = cx,
            cy = cy,
            radiusPx = clampedRadiusPx,
            degrees = clampedDeg,
            steps = 24,
            displayWidth = dm.widthPixels,
            displayHeight = dm.heightPixels
        )
        val p1 = Path().apply {
            moveTo(arcs.finger1.first().x, arcs.finger1.first().y)
            for (i in 1 until arcs.finger1.size) {
                lineTo(arcs.finger1[i].x, arcs.finger1[i].y)
            }
        }
        val p2 = Path().apply {
            moveTo(arcs.finger2.first().x, arcs.finger2.first().y)
            for (i in 1 until arcs.finger2.size) {
                lineTo(arcs.finger2[i].x, arcs.finger2[i].y)
            }
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0L, dur))
            .addStroke(GestureDescription.StrokeDescription(p2, 0L, dur))
            .build()
        val ok = dispatchGestureAsync(gesture, expectedDurationMs = dur)
        val dirWord = if (clampedDeg >= 0f) "clockwise" else "counter-clockwise"
        val msg = if (ok) {
            "Rotated ${kotlin.math.abs(clampedDeg).toInt()}° $dirWord around (${cx.toInt()}, ${cy.toInt()})."
        } else {
            "Rotate gesture failed."
        }
        Log.i(TAG, "rotateScreen ok=$ok: $msg")
        return ok to msg
    }

    suspend fun multiFingerSwipe(
        direction: String = "up",
        fingers: Int = 2,
        distance: String = "medium",
        durationMs: Long = 380L,
        startX: Float? = null,
        startY: Float? = null,
        endX: Float? = null,
        endY: Float? = null
    ): Pair<Boolean, String> {
        delay(120L)
        val dm = resources.displayMetrics
        val fingerCount = fingers.coerceIn(2, 4)
        val dur = durationMs.coerceIn(100L, 2_500L)

        val baseLine = if (startX != null && startY != null && endX != null && endY != null) {
            StrokeLine(
                start = PointF2D(
                    GestureMath.normalizeCoordinate(startX, dm.widthPixels),
                    GestureMath.normalizeCoordinate(startY, dm.heightPixels)
                ),
                end = PointF2D(
                    GestureMath.normalizeCoordinate(endX, dm.widthPixels),
                    GestureMath.normalizeCoordinate(endY, dm.heightPixels)
                )
            )
        } else {
            val distNorm = GestureMath.resolveScrollDistance(distance)
            GestureMath.computePhysicalSwipeLine(
                direction = direction,
                distanceNorm = distNorm,
                width = dm.widthPixels,
                height = dm.heightPixels,
                anchorX = startX,
                anchorY = startY
            ) ?: return false to "Invalid multi-finger swipe direction '$direction'. Use up, down, left, or right."
        }

        val spacingPx = (minOf(dm.widthPixels, dm.heightPixels) * 0.09f).coerceIn(64f, 130f)
        val lines = GestureMath.computeMultiFingerLines(
            x1 = baseLine.start.x,
            y1 = baseLine.start.y,
            x2 = baseLine.end.x,
            y2 = baseLine.end.y,
            fingers = fingerCount,
            spacingPx = spacingPx,
            displayWidth = dm.widthPixels,
            displayHeight = dm.heightPixels
        )
        val builder = GestureDescription.Builder()
        for (line in lines) {
            val p = Path().apply {
                moveTo(line.start.x, line.start.y)
                lineTo(line.end.x, line.end.y)
            }
            builder.addStroke(GestureDescription.StrokeDescription(p, 0L, dur))
        }
        val ok = dispatchGestureAsync(builder.build(), expectedDurationMs = dur)
        val msg = if (ok) {
            "Performed $fingerCount-finger swipe $direction (${dur}ms)."
        } else {
            "$fingerCount-finger swipe $direction failed."
        }
        Log.i(TAG, "multiFingerSwipe ok=$ok: $msg")
        return ok to msg
    }

    suspend fun edgeSwipe(edge: String, durationMs: Long = 280L): Pair<Boolean, String> {
        delay(120L)
        val dm = resources.displayMetrics
        val line = GestureMath.computeEdgeSwipeCoords(edge, dm.widthPixels, dm.heightPixels)
            ?: return false to "Invalid edge '$edge'. Use left, right, top, top_left, top_right, bottom, bottom_bar_left, or bottom_bar_right."
        val dur = durationMs.coerceIn(100L, 1_500L)
        val ok = dispatchSwipe(line.start.x, line.start.y, line.end.x, line.end.y, durationMs = dur)
        val msg = if (ok) "Performed edge swipe from '$edge'." else "Edge swipe from '$edge' failed."
        Log.i(TAG, "edgeSwipe edge=$edge ok=$ok")
        return ok to msg
    }

    suspend fun performPathGesture(
        points: List<Pair<Float, Float>>,
        durationMs: Long = 600L,
        holdBeforeDragMs: Long = 0L
    ): Pair<Boolean, String> {
        if (points.size < 2) {
            return false to "Path gesture requires at least 2 waypoints."
        }
        delay(120L)
        val dm = resources.displayMetrics
        val capped = points.take(64).map { (nx, ny) ->
            GestureMath.normalizeCoordinate(nx, dm.widthPixels) to GestureMath.normalizeCoordinate(ny, dm.heightPixels)
        }
        val dur = durationMs.coerceIn(100L, 5_000L)
        val preHoldMs = holdBeforeDragMs.coerceIn(0L, 3_000L)

        val path = Path().apply {
            moveTo(capped.first().first, capped.first().second)
            for (i in 1 until capped.size) {
                lineTo(capped[i].first, capped[i].second)
            }
        }

        val ok = if (preHoldMs > 0L) {
            val holdPath = Path().apply { moveTo(capped.first().first, capped.first().second) }
            val holdStroke = GestureDescription.StrokeDescription(holdPath, 0L, preHoldMs, true)
            val heldOk = dispatchGestureAsync(
                GestureDescription.Builder().addStroke(holdStroke).build(),
                expectedDurationMs = preHoldMs
            )
            if (!heldOk) {
                false
            } else {
                val pathStroke = holdStroke.continueStroke(path, 0L, dur, false)
                dispatchGestureAsync(
                    GestureDescription.Builder().addStroke(pathStroke).build(),
                    expectedDurationMs = dur
                )
            }
        } else {
            val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
            dispatchGestureAsync(
                GestureDescription.Builder().addStroke(stroke).build(),
                expectedDurationMs = dur
            )
        }

        val msg = if (ok) {
            "Executed ${capped.size}-point path gesture (${dur}ms${if (preHoldMs > 0L) ", pre-hold ${preHoldMs}ms" else ""})."
        } else {
            "Path gesture failed."
        }
        Log.i(TAG, "performPathGesture ok=$ok points=${capped.size}")
        return ok to msg
    }

    suspend fun typeText(nodeId: Int?, text: String, submit: Boolean): Pair<Boolean, String> {
        var root = findTargetApplicationRoot() ?: return false to "No active window to receive text."
        val snapshot = lastSnapshot ?: captureScreenSnapshotAsync()

        var targetNode: AccessibilityNodeInfo? = null
        var tapPoint: Pair<Float, Float>? = null
        if (nodeId != null && snapshot != null) {
            val snap = snapshot.nodes.firstOrNull { it.index == nodeId }
            if (snap != null) {
                tapPoint = snap.centerX.toFloat() to snap.centerY.toFloat()
                targetNode = findLiveNodeByBounds(root, snap.left, snap.top, snap.right, snap.bottom)
            }
        }
        if (targetNode == null) {
            targetNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }
        if (targetNode == null || !targetNode.isEditable) {
            var editable = findFirstEditableNode(root)
            // Flutter/animated search overlays (e.g. MIUI Gallery) can take ~300-600ms to mount EditText
            if (editable == null) {
                for (attempt in 0..2) {
                    delay(180L)
                    root = findTargetApplicationRoot() ?: root
                    editable = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                        ?: findFirstEditableNode(root)
                    if (editable != null) break
                }
            }
            if (editable != null) {
                targetNode = editable
                if (tapPoint == null) {
                    val r = Rect()
                    editable.getBoundsInScreen(r)
                    if (r.width() > 4 && r.height() > 4) {
                        tapPoint = r.centerX().toFloat() to r.centerY().toFloat()
                    }
                }
            }
        }

        // Physically tap input field first so Chrome/WebView/Compose editors actually open & accept focus
        if (tapPoint != null) {
            dispatchTap(tapPoint.first, tapPoint.second)
            delay(180L)
            root = findTargetApplicationRoot() ?: root
            targetNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: targetNode ?: findFirstEditableNode(root)
        }
        if (targetNode == null) {
            return false to "No editable input field found on screen. Use locate_and_tap on the search/input box first."
        }

        targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var entered = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

        // Fallback for Chrome/WebViews/Compose fields that reject ACTION_SET_TEXT: Clipboard + ACTION_PASTE
        if (!entered) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (cm != null) {
                runCatching {
                    cm.setPrimaryClip(ClipData.newPlainText("jarvis_input", text))
                    delay(60L)
                    entered = targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }
            }
        }
        if (!entered) {
            return false to "Target input field rejected both ACTION_SET_TEXT and ACTION_PASTE."
        }

        if (submit) {
            var submitted = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                submitted = targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            if (!submitted) {
                delay(140L)
                val postSnap = captureScreenSnapshot()
                val submitBtn = postSnap?.nodes?.firstOrNull { n ->
                    n.clickable && (
                        n.primaryLabel.equals("Search", ignoreCase = true) ||
                            n.primaryLabel.equals("Suchen", ignoreCase = true) ||
                            n.primaryLabel.equals("Send", ignoreCase = true) ||
                            n.primaryLabel.equals("Senden", ignoreCase = true) ||
                            n.primaryLabel.equals("Go", ignoreCase = true)
                        )
                }
                if (submitBtn != null) {
                    dispatchTap(submitBtn.centerX.toFloat(), submitBtn.centerY.toFloat())
                }
            }
        }
        return true to "Entered text (${text.length} chars)${if (submit) " and submitted" else ""}."
    }

    suspend fun scrollScreen(
        direction: String,
        distance: String = "medium",
        speed: String = "normal",
        count: Int = 1,
        anchorX: Float? = null,
        anchorY: Float? = null
    ): Pair<Boolean, String> {
        delay(120L)
        val dir = direction.trim().lowercase()
        val dm = resources.displayMetrics
        val distNorm = GestureMath.resolveScrollDistance(distance)
        val durMs = GestureMath.resolveScrollDurationMs(speed)
        val repeatCount = count.coerceIn(1, 6)

        val line = GestureMath.computeScrollEndpoints(
            direction = dir,
            distanceNorm = distNorm,
            width = dm.widthPixels,
            height = dm.heightPixels,
            anchorX = anchorX,
            anchorY = anchorY
        ) ?: return false to "Invalid scroll direction '$direction'. Use up, down, left, or right."

        var completed = 0
        for (i in 0 until repeatCount) {
            var stepOk = dispatchSwipe(line.start.x, line.start.y, line.end.x, line.end.y, durationMs = durMs)
            if (!stepOk && (dir == "down" || dir == "up")) {
                val root = findTargetApplicationRoot()
                val scrollable = root?.let { findFirstScrollableNode(it) }
                if (scrollable != null) {
                    val action = if (dir == "down") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    stepOk = scrollable.performAction(action)
                }
            }
            if (!stepOk) break
            completed++
            if (i < repeatCount - 1) {
                delay(140L)
            }
        }
        val ok = completed > 0
        val countNote = if (repeatCount > 1) " ($completed/$repeatCount)" else ""
        Log.i(TAG, "scrollScreen dir=$dir dist=$distance speed=$speed completed=$completed/$repeatCount")
        return ok to if (ok) "Scrolled $dir$countNote ($distance, $speed)." else "Failed to dispatch scroll gesture."
    }

    fun performGlobalActionByName(action: String): Pair<Boolean, String> {
        val normalized = action.trim().lowercase().replace('-', '_').replace(" ", "_")
        val code = when (normalized) {
            "home" -> GLOBAL_ACTION_HOME
            "back" -> GLOBAL_ACTION_BACK
            "recents", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications", "notification_shade" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings", "control_center" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> GLOBAL_ACTION_POWER_DIALOG
            "lock", "lock_screen" -> GLOBAL_ACTION_LOCK_SCREEN
            "screenshot", "take_screenshot" -> GLOBAL_ACTION_TAKE_SCREENSHOT
            "split_screen", "toggle_split_screen" -> GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
            "all_apps", "app_drawer" -> GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS
            "accessibility_button" -> GLOBAL_ACTION_ACCESSIBILITY_BUTTON
            "dismiss_notifications" -> GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
            else -> return false to "Unknown global action '$action'."
        }
        val ok = performGlobalAction(code)
        Log.i(TAG, "performGlobalAction action=$normalized ok=$ok")
        return ok to if (ok) "Executed system action: $normalized" else "System rejected global action: $normalized"
    }

    /**
     * Captures a compressed JPEG screenshot of the current screen via Android 11+ AccessibilityService.takeScreenshot
     * (requires zero MediaProjection dialog). Automatically refuses banking/password apps for privacy.
     */
    suspend fun captureScreenJpeg(maxDimension: Int = 1080, quality: Int = 78): Pair<ByteArray?, String> {
        val pkg = currentForegroundPackage
        if (ScreenTreeSerializer.isSensitivePackage(pkg)) {
            return null to "Screen vision blocked on protected financial/password app ($pkg) under the Stark Security Shield."
        }
        val deferred = CompletableDeferred<Pair<ByteArray?, String>>()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val result = runCatching {
                            val hwBuf = screenshot.hardwareBuffer
                            val wrapped = Bitmap.wrapHardwareBuffer(hwBuf, screenshot.colorSpace)
                            hwBuf.close()
                            if (wrapped == null) {
                                return@runCatching null to "Hardware screenshot buffer could not be decoded."
                            }
                            val soft = wrapped.copy(Bitmap.Config.ARGB_8888, false)
                            wrapped.recycle()
                            val scaled = scaleBitmapIfNeeded(soft, maxDimension)
                            if (scaled !== soft) soft.recycle()
                            val baos = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(45, 92), baos)
                            val w = scaled.width
                            val h = scaled.height
                            scaled.recycle()
                            val bytes = baos.toByteArray()
                            Log.i(TAG, "captureScreenJpeg ok: ${w}x${h} (${bytes.size / 1024} KB) pkg=$pkg")
                            bytes to "Captured screen (${w}x${h}) of $pkg."
                        }.getOrElse { err ->
                            null to "Screenshot decode error: ${err.message}"
                        }
                        deferred.complete(result)
                    }

                    override fun onFailure(errorCode: Int) {
                        deferred.complete(null to "Android takeScreenshot failed (code=$errorCode).")
                    }
                }
            )
        } catch (err: Throwable) {
            return null to "Unable to request screen capture: ${err.message}"
        }
        return withTimeoutOrNull(4_500L) { deferred.await() }
            ?: (null to "Screen capture timed out.")
    }

    /**
     * Single-pass 1024px Vision screen capture (v6.3.0 Ultra-Fast Streaming Drawing Engine):
     * Captures the live screen ONCE, downscales to [maxDimension] (1024px default), draws the
     * 0..1000 calibration grid directly onto the in-memory Bitmap via [ImageCanvasEngine.encodeVisionJpegWithGrid],
     * and encodes JPEG ONCE at [quality] (74) — eliminating double JPEG encode/decode.
     *
     * @return Triple of `(visionGriddedJpeg, optionalCleanBaseJpeg, statusMessage)`.
     */
    suspend fun captureScreenVisionJpeg(
        maxDimension: Int = ImageCanvasEngine.MAX_VISION_DIMENSION,
        quality: Int = ImageCanvasEngine.VISION_JPEG_QUALITY,
        drawGrid: Boolean = true,
        includeCleanJpeg: Boolean = false
    ): Triple<ByteArray?, ByteArray?, String> {
        val pkg = currentForegroundPackage
        if (ScreenTreeSerializer.isSensitivePackage(pkg)) {
            return Triple(
                null,
                null,
                "Screen vision blocked on protected financial/password app ($pkg) under the Stark Security Shield."
            )
        }
        val deferred = CompletableDeferred<Triple<ByteArray?, ByteArray?, String>>()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val result = runCatching {
                            val hwBuf = screenshot.hardwareBuffer
                            val wrapped = Bitmap.wrapHardwareBuffer(hwBuf, screenshot.colorSpace)
                            hwBuf.close()
                            if (wrapped == null) {
                                return@runCatching Triple(null, null, "Hardware screenshot buffer could not be decoded.")
                            }
                            val soft = wrapped.copy(Bitmap.Config.ARGB_8888, false)
                            wrapped.recycle()
                            val scaled = scaleBitmapIfNeeded(soft, maxDimension)
                            if (scaled !== soft) soft.recycle()
                            val w = scaled.width
                            val h = scaled.height
                            val q = quality.coerceIn(45, 92)
                            val cleanBytes = if (includeCleanJpeg) {
                                ImageCanvasEngine.encodeVisionJpegWithGrid(
                                    source = scaled,
                                    maxDimension = maxDimension,
                                    quality = q,
                                    drawGrid = false
                                )
                            } else null
                            val visionBytes = ImageCanvasEngine.encodeVisionJpegWithGrid(
                                source = scaled,
                                maxDimension = maxDimension,
                                quality = q,
                                drawGrid = drawGrid
                            )
                            scaled.recycle()
                            Log.i(TAG, "captureScreenVisionJpeg ok: ${w}x${h} (${visionBytes.size / 1024} KB, grid=$drawGrid) pkg=$pkg")
                            Triple(visionBytes, cleanBytes, "Captured screen (${w}x${h}) of $pkg.")
                        }.getOrElse { err ->
                            Triple(null, null, "Screenshot decode error: ${err.message}")
                        }
                        deferred.complete(result)
                    }

                    override fun onFailure(errorCode: Int) {
                        deferred.complete(Triple(null, null, "Android takeScreenshot failed (code=$errorCode)."))
                    }
                }
            )
        } catch (err: Throwable) {
            return Triple(null, null, "Unable to request screen capture: ${err.message}")
        }
        return withTimeoutOrNull(4_500L) { deferred.await() }
            ?: Triple(null, null, "Screen capture timed out.")
    }

    private fun scaleBitmapIfNeeded(src: Bitmap, maxDim: Int): Bitmap {
        val longest = maxOf(src.width, src.height)
        if (longest <= maxDim) return src
        val ratio = maxDim.toFloat() / longest.toFloat()
        val newW = (src.width * ratio).toInt().coerceAtLeast(1)
        val newH = (src.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, newW, newH, true)
    }

    private suspend fun dispatchTap(x: Float, y: Float, durationMs: Long = 60L): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchGestureAsync(GestureDescription.Builder().addStroke(stroke).build(), expectedDurationMs = durationMs)
    }

    private suspend fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchGestureAsync(GestureDescription.Builder().addStroke(stroke).build(), expectedDurationMs = durationMs)
    }

    private suspend fun dispatchGestureAsync(gesture: GestureDescription, expectedDurationMs: Long = 500L): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    deferred.complete(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    deferred.complete(false)
                }
            },
            mainHandler
        )
        if (!dispatched) {
            Log.w(TAG, "dispatchGesture returned false immediately")
            return false
        }
        val timeoutMs = maxOf(3_000L, expectedDurationMs + 2_500L)
        return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
    }

    private fun findBestMatchingNode(nodes: List<UiNodeSnapshot>, query: String): UiNodeSnapshot? {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return null
        nodes.firstOrNull { it.text.equals(q, ignoreCase = true) || it.contentDescription.equals(q, ignoreCase = true) }?.let { return it }
        nodes.firstOrNull { (it.text.contains(q, ignoreCase = true) || it.contentDescription.contains(q, ignoreCase = true)) && it.clickable }?.let { return it }
        nodes.firstOrNull { it.text.contains(q, ignoreCase = true) || it.contentDescription.contains(q, ignoreCase = true) || it.viewId.contains(q, ignoreCase = true) }?.let { return it }

        // Multi-token fuzzy match ignoring generic UI filler words ("the search button" -> "Search")
        val tokens = q.split(Regex("[^a-zA-Z0-9äöüÄÖÜß]+"))
            .filter { it.length >= 2 && it !in UI_QUERY_STOP_WORDS }
        if (tokens.isEmpty()) return null
        return nodes
            .map { node ->
                val hay = "${node.text} ${node.contentDescription} ${node.viewId.substringAfterLast('/')}".lowercase()
                var score = 0
                for (tok in tokens) {
                    if (hay.contains(tok)) score += 10
                }
                if (score > 0 && node.clickable) score += 3
                if (score > 0 && node.editable) score += 2
                node to score
            }
            .filter { it.second >= 10 }
            .maxByOrNull { it.second }
            ?.first
    }

    private fun findLiveNodeByBounds(
        root: AccessibilityNodeInfo,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        depth: Int = 0
    ): AccessibilityNodeInfo? {
        if (depth > MAX_DEPTH) return null
        val rect = Rect()
        root.getBoundsInScreen(rect)
        if (kotlin.math.abs(rect.left - left) <= 6 &&
            kotlin.math.abs(rect.top - top) <= 6 &&
            kotlin.math.abs(rect.right - right) <= 6 &&
            kotlin.math.abs(rect.bottom - bottom) <= 6
        ) {
            return root
        }
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findLiveNodeByBounds(child, left, top, right, bottom, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun findFirstScrollableNode(root: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > MAX_DEPTH) return null
        if (root.isScrollable && root.isVisibleToUser) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findFirstScrollableNode(child, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun findFirstEditableNode(root: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > MAX_DEPTH) return null
        if (root.isEditable && root.isVisibleToUser) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findFirstEditableNode(child, depth + 1)
            if (found != null) return found
        }
        return null
    }

    companion object {
        private const val TAG = "JarvisPilot"
        private const val MAX_DEPTH = 42
        private const val MAX_NODES = 220
        private val BROWSER_PACKAGES = listOf("chrome", "firefox", "brave", "emmx", "sbrowser", "opera", "webview")
        private val UI_QUERY_STOP_WORDS = setOf(
            "the", "a", "an", "button", "icon", "tab", "bar", "field", "box", "click", "tap", "press", "on", "in",
            "der", "die", "das", "den", "dem", "knopf", "button", "symbol", "feld", "leiste", "auf", "im", "tippe", "klicke"
        )

        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

        @Volatile
        var currentForegroundPackage: String = ""
            private set

        @Volatile
        var lastSnapshot: ScreenSnapshot? = null
            private set
    }
}
