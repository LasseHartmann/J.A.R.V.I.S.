package com.jarvis.assistant.services

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

data class PointF2D(val x: Float, val y: Float)

data class StrokeLine(val start: PointF2D, val end: PointF2D)

data class PinchStrokes(val finger1: StrokeLine, val finger2: StrokeLine)

data class RotateArcs(val finger1: List<PointF2D>, val finger2: List<PointF2D>)

/**
 * Pure-JVM touchscreen geometry & coordinate engine for J.A.R.V.I.S. Phone Pilot (v6.8.0).
 *
 * Keeps all coordinate normalization, pinch, rotation arc, multi-finger parallel stroke,
 * edge swipe, relative drag, scroll, and path parsing math free of Android framework
 * dependencies so every path calculation is deterministically unit-testable on the JVM.
 */
object GestureMath {

    private const val MIN_EDGE_MARGIN = 4f
    private const val MAX_PATH_POINTS = 64

    /**
     * Converts either `0.0..1.0` normalized OR `0..1000` Gemini Vision-scale coordinates
     * into unit `[0.0, 1.0]` range.
     */
    fun normalizeToUnit(v: Float): Float {
        if (!v.isFinite()) return 0.5f
        val unit = if (v > 1.0f && v <= 1000.0f) v / 1000.0f else v
        return unit.coerceIn(0.0f, 1.0f)
    }

    /**
     * Converts a normalized (`0.0..1.0`) or Vision-scale (`0..1000`) coordinate to screen pixels
     * clamped safely to `[4f, displayDim - 4f]`.
     */
    fun normalizeCoordinate(v: Float, displayDim: Int): Float {
        val dim = displayDim.coerceAtLeast(16)
        val unit = normalizeToUnit(v)
        val px = unit * dim.toFloat()
        return px.coerceIn(MIN_EDGE_MARGIN, (dim - 4).toFloat())
    }

    fun normalizePinchDirection(direction: String?): String? {
        val norm = direction?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_').orEmpty()
        return when (norm) {
            "", "out", "zoom_in", "zoomin", "expand", "pinch_out", "spread", "open" -> "out"
            "in", "zoom_out", "zoomout", "shrink", "pinch_in", "collapse", "close" -> "in"
            else -> null
        }
    }

    fun resolvePinchScale(scale: String?): Float {
        val raw = scale?.trim()?.lowercase().orEmpty()
        return when (raw) {
            "", "medium", "m", "normal" -> 0.26f
            "small", "s", "slight", "little" -> 0.14f
            "large", "l", "big", "far", "max" -> 0.40f
            else -> raw.toFloatOrNull()?.let { v ->
                val unit = if (v > 1.0f && v <= 1000.0f) v / 1000.0f else v
                unit.coerceIn(0.06f, 0.46f)
            } ?: 0.26f
        }
    }

    fun resolveScrollDistance(distance: String?): Float {
        val raw = distance?.trim()?.lowercase().orEmpty()
        return when (raw) {
            "", "medium", "m", "normal" -> 0.52f
            "small", "s", "short", "slight" -> 0.24f
            "large", "l", "long", "far", "full" -> 0.76f
            else -> raw.toFloatOrNull()?.let { v ->
                val unit = if (v > 1.0f && v <= 1000.0f) v / 1000.0f else v
                unit.coerceIn(0.08f, 0.88f)
            } ?: 0.52f
        }
    }

    fun resolveScrollDurationMs(speed: String?): Long {
        val raw = speed?.trim()?.lowercase().orEmpty()
        return when (raw) {
            "", "normal", "medium" -> 360L
            "slow", "gentle", "careful" -> 650L
            "fast", "fling", "quick" -> 150L
            else -> raw.toLongOrNull()?.coerceIn(80L, 2_000L) ?: 360L
        }
    }

    fun resolveRelativeDistance(distance: String?): Float {
        val raw = distance?.trim()?.lowercase().orEmpty()
        return when (raw) {
            "tiny", "xs" -> 0.10f
            "small", "s", "short", "slight" -> 0.18f
            "", "medium", "m", "normal" -> 0.35f
            "large", "l", "long", "far" -> 0.58f
            else -> raw.toFloatOrNull()?.let { v ->
                val unit = if (v > 1.0f && v <= 1000.0f) v / 1000.0f else v
                unit.coerceIn(0.02f, 0.90f)
            } ?: 0.35f
        }
    }

    /**
     * Computes Finger 1 and Finger 2 start/end pixel endpoints for a two-finger pinch gesture.
     * - `"out"` / `"zoom_in"` / `"expand"`: fingers start close near `(cx, cy)` and move outward.
     * - `"in"` / `"zoom_out"` / `"shrink"`: fingers start wide and converge toward `(cx, cy)`.
     */
    fun computePinchEndpoints(
        cx: Float,
        cy: Float,
        minDim: Int,
        direction: String,
        scaleFactor: Float,
        angleDeg: Float = 45f,
        displayWidth: Int = 0,
        displayHeight: Int = 0
    ): PinchStrokes {
        val dim = minDim.coerceAtLeast(100).toFloat()
        val clampedScale = scaleFactor.coerceIn(0.06f, 0.46f)
        val innerR = (dim * 0.07f).coerceAtLeast(28f)
        val outerR = (innerR + dim * clampedScale).coerceAtMost(dim * 0.48f)
        val rad = Math.toRadians(angleDeg.toDouble())
        val dx = cos(rad).toFloat()
        val dy = sin(rad).toFloat()

        val p1Inner = clampPoint(cx - dx * innerR, cy - dy * innerR, displayWidth, displayHeight)
        val p2Inner = clampPoint(cx + dx * innerR, cy + dy * innerR, displayWidth, displayHeight)
        val p1Outer = clampPoint(cx - dx * outerR, cy - dy * outerR, displayWidth, displayHeight)
        val p2Outer = clampPoint(cx + dx * outerR, cy + dy * outerR, displayWidth, displayHeight)

        val pinchOut = (normalizePinchDirection(direction) ?: "out") == "out"
        return if (pinchOut) {
            PinchStrokes(
                finger1 = StrokeLine(p1Inner, p1Outer),
                finger2 = StrokeLine(p2Inner, p2Outer)
            )
        } else {
            PinchStrokes(
                finger1 = StrokeLine(p1Outer, p1Inner),
                finger2 = StrokeLine(p2Outer, p2Inner)
            )
        }
    }

    /**
     * Computes two antipodal multi-segment rotation arcs around `(cx, cy)`.
     * In Android screen coordinates (+X right, +Y down), positive [degrees] rotates clockwise
     * and negative [degrees] rotates counter-clockwise.
     */
    fun computeRotateArcPoints(
        cx: Float,
        cy: Float,
        radiusPx: Float,
        degrees: Float,
        steps: Int = 24,
        displayWidth: Int = 0,
        displayHeight: Int = 0
    ): RotateArcs {
        val clampedSteps = steps.coerceIn(4, 64)
        val r = radiusPx.coerceAtLeast(24f)
        val totalRad = Math.toRadians(degrees.coerceIn(-360f, 360f).toDouble())
        val f1 = ArrayList<PointF2D>(clampedSteps + 1)
        val f2 = ArrayList<PointF2D>(clampedSteps + 1)
        for (i in 0..clampedSteps) {
            val frac = i.toDouble() / clampedSteps.toDouble()
            val a1 = totalRad * frac
            val a2 = PI + a1
            f1.add(
                clampPoint(
                    cx + (r * cos(a1)).toFloat(),
                    cy + (r * sin(a1)).toFloat(),
                    displayWidth,
                    displayHeight
                )
            )
            f2.add(
                clampPoint(
                    cx + (r * cos(a2)).toFloat(),
                    cy + (r * sin(a2)).toFloat(),
                    displayWidth,
                    displayHeight
                )
            )
        }
        return RotateArcs(finger1 = f1, finger2 = f2)
    }

    /**
     * Computes `2..4` parallel stroke lines spaced perpendicular to the `(x1, y1) -> (x2, y2)` vector.
     */
    fun computeMultiFingerLines(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        fingers: Int,
        spacingPx: Float = 96f,
        displayWidth: Int = 0,
        displayHeight: Int = 0
    ): List<StrokeLine> {
        val count = fingers.coerceIn(2, 4)
        val spacing = spacingPx.coerceAtLeast(24f)
        val vx = x2 - x1
        val vy = y2 - y1
        val len = hypot(vx.toDouble(), vy.toDouble()).toFloat()
        val (px, py) = if (len < 1e-3f) {
            1f to 0f
        } else {
            (-vy / len) to (vx / len)
        }
        val centerIdx = (count - 1) / 2.0f
        return (0 until count).map { idx ->
            val offset = (idx - centerIdx) * spacing
            StrokeLine(
                start = clampPoint(x1 + px * offset, y1 + py * offset, displayWidth, displayHeight),
                end = clampPoint(x2 + px * offset, y2 + py * offset, displayWidth, displayHeight)
            )
        }
    }

    /**
     * Computes pixel start/end coordinates for system edge swipes:
     * `"left"`, `"right"`, `"top"`, `"top_left"`, `"top_right"`, `"bottom"`,
     * `"bottom_bar_left"`, `"bottom_bar_right"`.
     */
    fun computeEdgeSwipeCoords(edge: String, width: Int, height: Int): StrokeLine? {
        val w = width.coerceAtLeast(16).toFloat()
        val h = height.coerceAtLeast(16).toFloat()
        val topStartY = (h * 0.008f).coerceIn(MIN_EDGE_MARGIN, h * 0.04f)
        val bottomBarY = (h * 0.985f).coerceIn(MIN_EDGE_MARGIN, h - MIN_EDGE_MARGIN)
        val norm = edge.trim().lowercase().replace('-', '_').replace(' ', '_')
        return when (norm) {
            "left" -> StrokeLine(PointF2D(MIN_EDGE_MARGIN, h * 0.50f), PointF2D(w * 0.42f, h * 0.50f))
            "right" -> StrokeLine(PointF2D(w - MIN_EDGE_MARGIN, h * 0.50f), PointF2D(w * 0.58f, h * 0.50f))
            "top" -> StrokeLine(PointF2D(w * 0.50f, topStartY), PointF2D(w * 0.50f, h * 0.52f))
            "top_left" -> StrokeLine(PointF2D(w * 0.22f, topStartY), PointF2D(w * 0.22f, h * 0.52f))
            "top_right" -> StrokeLine(PointF2D(w * 0.80f, topStartY), PointF2D(w * 0.80f, h * 0.52f))
            "bottom" -> StrokeLine(PointF2D(w * 0.50f, h - MIN_EDGE_MARGIN), PointF2D(w * 0.50f, h * 0.45f))
            "bottom_bar_left" -> StrokeLine(PointF2D(w * 0.72f, bottomBarY), PointF2D(w * 0.22f, bottomBarY))
            "bottom_bar_right" -> StrokeLine(PointF2D(w * 0.28f, bottomBarY), PointF2D(w * 0.78f, bottomBarY))
            else -> null
        }
    }

    /**
     * Computes normalized (`0.0..1.0`) destination coordinates for a relative drag from
     * `(startX, startY)` (accepts `0..1` or `0..1000`) in [direction] by [distanceNorm].
     */
    fun computeRelativeEnd(
        startX: Float,
        startY: Float,
        direction: String,
        distanceNorm: Float
    ): PointF2D {
        val sx = normalizeToUnit(startX)
        val sy = normalizeToUnit(startY)
        val d = distanceNorm.coerceIn(0.02f, 0.90f)
        val diag = d * 0.70710677f
        val dir = direction.trim().lowercase().replace('-', '_').replace(' ', '_')
        val (ex, ey) = when (dir) {
            "right" -> (sx + d) to sy
            "left" -> (sx - d) to sy
            "down" -> sx to (sy + d)
            "up" -> sx to (sy - d)
            "up_right", "ne" -> (sx + diag) to (sy - diag)
            "up_left", "nw" -> (sx - diag) to (sy - diag)
            "down_right", "se" -> (sx + diag) to (sy + diag)
            "down_left", "sw" -> (sx - diag) to (sy + diag)
            else -> sx to sy
        }
        return PointF2D(ex.coerceIn(0.01f, 0.99f), ey.coerceIn(0.01f, 0.99f))
    }

    /**
     * Computes pixel start/end points for scrolling the viewport in [direction]
     * (`down`/`up`/`left`/`right`), optionally anchored around `(anchorX, anchorY)`.
     * Note: scrolling viewport `"down"` moves the finger UP; scrolling `"right"` moves the finger LEFT.
     */
    fun computeScrollEndpoints(
        direction: String,
        distanceNorm: Float,
        width: Int,
        height: Int,
        anchorX: Float? = null,
        anchorY: Float? = null
    ): StrokeLine? {
        val w = width.coerceAtLeast(16).toFloat()
        val h = height.coerceAtLeast(16).toFloat()
        val dist = distanceNorm.coerceIn(0.08f, 0.88f)
        val ax = if (anchorX != null) normalizeCoordinate(anchorX, width) else w * 0.5f
        val ay = if (anchorY != null) normalizeCoordinate(anchorY, height) else h * 0.5f
        val halfY = (h * dist) / 2f
        val halfX = (w * dist) / 2f

        val dir = direction.trim().lowercase()
        return when (dir) {
            "down", "next" -> {
                val y1 = (ay + halfY).coerceIn(MIN_EDGE_MARGIN, h - MIN_EDGE_MARGIN)
                val y2 = (ay - halfY).coerceIn(MIN_EDGE_MARGIN, h - MIN_EDGE_MARGIN)
                StrokeLine(PointF2D(ax, y1), PointF2D(ax, y2))
            }
            "up", "previous" -> {
                val y1 = (ay - halfY).coerceIn(MIN_EDGE_MARGIN, h - MIN_EDGE_MARGIN)
                val y2 = (ay + halfY).coerceIn(MIN_EDGE_MARGIN, h - MIN_EDGE_MARGIN)
                StrokeLine(PointF2D(ax, y1), PointF2D(ax, y2))
            }
            "right" -> {
                val x1 = (ax + halfX).coerceIn(MIN_EDGE_MARGIN, w - MIN_EDGE_MARGIN)
                val x2 = (ax - halfX).coerceIn(MIN_EDGE_MARGIN, w - MIN_EDGE_MARGIN)
                StrokeLine(PointF2D(x1, ay), PointF2D(x2, ay))
            }
            "left" -> {
                val x1 = (ax - halfX).coerceIn(MIN_EDGE_MARGIN, w - MIN_EDGE_MARGIN)
                val x2 = (ax + halfX).coerceIn(MIN_EDGE_MARGIN, w - MIN_EDGE_MARGIN)
                StrokeLine(PointF2D(x1, ay), PointF2D(x2, ay))
            }
            else -> null
        }
    }

    /**
     * Computes pixel start/end points for physical directional finger motion (used by multi-finger swipes),
     * where `"up"` physically moves fingers upward and `"down"` physically moves fingers downward.
     */
    fun computePhysicalSwipeLine(
        direction: String,
        distanceNorm: Float,
        width: Int,
        height: Int,
        anchorX: Float? = null,
        anchorY: Float? = null
    ): StrokeLine? {
        val w = width.coerceAtLeast(16).toFloat()
        val h = height.coerceAtLeast(16).toFloat()
        val dist = distanceNorm.coerceIn(0.08f, 0.85f)
        val ax = if (anchorX != null) normalizeCoordinate(anchorX, width) else w * 0.5f
        val ay = if (anchorY != null) normalizeCoordinate(anchorY, height) else h * 0.5f
        val halfY = (h * dist) / 2f
        val halfX = (w * dist) / 2f

        return when (direction.trim().lowercase()) {
            "up" -> StrokeLine(
                PointF2D(ax, (ay + halfY).coerceIn(MIN_EDGE_MARGIN, h - MIN_EDGE_MARGIN)),
                PointF2D(ax, (ay - halfY).coerceIn(MIN_EDGE_MARGIN, h - MIN_EDGE_MARGIN))
            )
            "down" -> StrokeLine(
                PointF2D(ax, (ay - halfY).coerceIn(MIN_EDGE_MARGIN, h - MIN_EDGE_MARGIN)),
                PointF2D(ax, (ay + halfY).coerceIn(MIN_EDGE_MARGIN, h - MIN_EDGE_MARGIN))
            )
            "left" -> StrokeLine(
                PointF2D((ax + halfX).coerceIn(MIN_EDGE_MARGIN, w - MIN_EDGE_MARGIN), ay),
                PointF2D((ax - halfX).coerceIn(MIN_EDGE_MARGIN, w - MIN_EDGE_MARGIN), ay)
            )
            "right" -> StrokeLine(
                PointF2D((ax - halfX).coerceIn(MIN_EDGE_MARGIN, w - MIN_EDGE_MARGIN), ay),
                PointF2D((ax + halfX).coerceIn(MIN_EDGE_MARGIN, w - MIN_EDGE_MARGIN), ay)
            )
            else -> null
        }
    }

    /**
     * Parses a JSON array of waypoints such as `[[0.2, 0.3], [0.5, 0.4], [0.8, 0.7]]`,
     * `[[200, 300], [800, 700]]`, or `[{"x": 0.2, "y": 0.3}, ...]`, normalizing each point
     * into `0.0..1.0` and capping at 64 waypoints.
     */
    fun parsePathPointsJson(raw: String?): List<PointF2D> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        val out = ArrayList<PointF2D>(minOf(arr.length(), MAX_PATH_POINTS))
        for (i in 0 until arr.length()) {
            if (out.size >= MAX_PATH_POINTS) break
            val item = arr.opt(i) ?: continue
            val pair: Pair<Double, Double>? = when (item) {
                is JSONArray -> if (item.length() >= 2) {
                    val x = item.optDouble(0, Double.NaN)
                    val y = item.optDouble(1, Double.NaN)
                    if (!x.isNaN() && !y.isNaN()) x to y else null
                } else null

                is JSONObject -> {
                    val x = item.optDouble("x", item.optDouble("x_norm", Double.NaN))
                    val y = item.optDouble("y", item.optDouble("y_norm", Double.NaN))
                    if (!x.isNaN() && !y.isNaN()) x to y else null
                }

                else -> null
            }
            if (pair != null && pair.first.isFinite() && pair.second.isFinite()) {
                out.add(PointF2D(normalizeToUnit(pair.first.toFloat()), normalizeToUnit(pair.second.toFloat())))
            }
        }
        return out
    }

    private fun clampPoint(x: Float, y: Float, width: Int, height: Int): PointF2D {
        return if (width > 0 && height > 0) {
            PointF2D(
                x.coerceIn(MIN_EDGE_MARGIN, (width - 4).coerceAtLeast(8).toFloat()),
                y.coerceIn(MIN_EDGE_MARGIN, (height - 4).coerceAtLeast(8).toFloat())
            )
        } else {
            PointF2D(x.coerceAtLeast(MIN_EDGE_MARGIN), y.coerceAtLeast(MIN_EDGE_MARGIN))
        }
    }
}
