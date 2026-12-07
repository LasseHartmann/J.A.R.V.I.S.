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

class JarvisAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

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

    suspend fun tapNormalizedCoordinates(normX: Float, normY: Float, longPress: Boolean = false): Pair<Boolean, String> {
        delay(120L)
        val dm = resources.displayMetrics
        val x = (normX.coerceIn(0.01f, 0.99f) * dm.widthPixels)
        val y = (normY.coerceIn(0.01f, 0.99f) * dm.heightPixels)
        val ok = dispatchTap(x, y, durationMs = if (longPress) 700L else 60L)
        val kind = if (longPress) "Long-pressed" else "Tapped"
        val msg = if (ok) "$kind (${x.toInt()}, ${y.toInt()})" else "Gesture dispatch failed."
        Log.i(TAG, "tapNormalizedCoordinates ok=$ok: $msg")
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
        if (targetNode == null) {
            targetNode = findFirstEditableNode(root)
            if (targetNode != null && tapPoint == null) {
                val r = Rect()
                targetNode.getBoundsInScreen(r)
                if (r.width() > 4 && r.height() > 4) {
                    tapPoint = r.centerX().toFloat() to r.centerY().toFloat()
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

    suspend fun scrollScreen(direction: String): Pair<Boolean, String> {
        delay(120L)
        val dir = direction.trim().lowercase()
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()

        val (x1, y1, x2, y2) = when (dir) {
            "down", "next" -> arrayOf(w * 0.5f, h * 0.76f, w * 0.5f, h * 0.24f)
            "up", "previous" -> arrayOf(w * 0.5f, h * 0.24f, w * 0.5f, h * 0.76f)
            "right" -> arrayOf(w * 0.80f, h * 0.5f, w * 0.20f, h * 0.5f)
            "left" -> arrayOf(w * 0.20f, h * 0.5f, w * 0.80f, h * 0.5f)
            else -> return false to "Invalid scroll direction '$direction'. Use up, down, left, or right."
        }
        var ok = dispatchSwipe(x1, y1, x2, y2, durationMs = 360L)
        if (!ok && (dir == "down" || dir == "up")) {
            val root = findTargetApplicationRoot()
            val scrollable = root?.let { findFirstScrollableNode(it) }
            if (scrollable != null) {
                val action = if (dir == "down") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                ok = scrollable.performAction(action)
            }
        }
        Log.i(TAG, "scrollScreen dir=$dir ok=$ok")
        return ok to if (ok) "Scrolled $dir." else "Failed to dispatch scroll gesture."
    }

    fun performGlobalActionByName(action: String): Pair<Boolean, String> {
        val normalized = action.trim().lowercase().replace(" ", "_")
        val code = when (normalized) {
            "home" -> GLOBAL_ACTION_HOME
            "back" -> GLOBAL_ACTION_BACK
            "recents", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications", "notification_shade" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings", "control_center" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> GLOBAL_ACTION_POWER_DIALOG
            "lock", "lock_screen" -> GLOBAL_ACTION_LOCK_SCREEN
            "screenshot", "take_screenshot" -> GLOBAL_ACTION_TAKE_SCREENSHOT
            "dismiss_notifications" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
            } else GLOBAL_ACTION_BACK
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
                mainExecutor,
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
                mainExecutor,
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
        return dispatchGestureAsync(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchGestureAsync(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatchGestureAsync(gesture: GestureDescription): Boolean {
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
        return withTimeoutOrNull(2_500L) { deferred.await() } ?: false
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
