package com.jarvis.assistant.assist

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-JVM bounds record for the floating movable/resizable image canvas window.
 */
data class ImageCanvasBounds(
    val xPx: Int,
    val yPx: Int,
    val widthPx: Int,
    val heightPx: Int
)

/**
 * Pure-JVM integer pixel crop rectangle (avoids android.graphics.Rect stubbing in unit tests).
 */
data class ImageCropRect(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int
) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height
}

/**
 * Normalized 0..1 vector drawing shape for painting onto an image canvas bitmap.
 */
data class NormalizedCanvasShape(
    val type: String,
    val points: List<Pair<Float, Float>> = emptyList(),
    val x1: Float = 0f,
    val y1: Float = 0f,
    val x2: Float = 0f,
    val y2: Float = 0f,
    val rx: Float = 0.10f,
    val ry: Float = 0.10f,
    val cornerRadius: Float = 14f,
    val curve: Float = 0f,
    val text: String = "",
    val title: String = "",
    val label: String = "",
    val color: String = "amber",
    val strokeWidth: Float = DrawBrush.MARKER.defaultStrokeDp,
    val brush: DrawBrush = DrawBrush.MARKER,
    val boxStyle: TextBoxStyle = TextBoxStyle.GLASS,
    val textAlign: String = "left",
    val fontSize: Float = 22f,
    val fill: Boolean = false,
    val dashed: Boolean = false,
    val smooth: Boolean = true,
    val closed: Boolean = false,
    val badge: Boolean = true,
    val svgPath: String = ""
)

/**
 * Typed representation of parsed image editing operations for deterministic testing & validation.
 */
sealed class ImageEditOp(val opName: String) {
    data class Crop(val box: DoubleArray? = null, val boxIsYMinFirst: Boolean = false, val aspect: String? = null) : ImageEditOp("crop")
    data class Rotate(val degrees: Float) : ImageEditOp("rotate")
    data class Flip(val direction: String) : ImageEditOp("flip")
    data class Resize(val width: Int? = null, val height: Int? = null, val scale: Float? = null) : ImageEditOp("resize")
    data class Border(val widthPx: Float, val color: String, val cornerRadius: Float = 0f) : ImageEditOp("border")
    data class Brightness(val amount: Float) : ImageEditOp("brightness")
    data class Contrast(val factor: Float) : ImageEditOp("contrast")
    data class Saturation(val factor: Float) : ImageEditOp("saturation")
    data class Warmth(val amount: Float) : ImageEditOp("warmth")
    data class Sharpness(val amount: Float) : ImageEditOp("sharpness")
    data object AutoEnhance : ImageEditOp("auto_enhance")
    data object Grayscale : ImageEditOp("grayscale")
    data object Sepia : ImageEditOp("sepia")
    data object Invert : ImageEditOp("invert")
    data class Blur(val radius: Int) : ImageEditOp("blur")
    data class Pixelate(val blockSize: Int) : ImageEditOp("pixelate")
    data class Posterize(val levels: Int) : ImageEditOp("posterize")
    data class Vignette(val strength: Float) : ImageEditOp("vignette")
    data class Sketch(val edgeOnly: Boolean = false) : ImageEditOp("sketch")
    data class BlurRegion(val box: DoubleArray, val boxIsYMinFirst: Boolean, val radius: Int) : ImageEditOp("blur_region")
    data class PixelateRegion(val box: DoubleArray, val boxIsYMinFirst: Boolean, val blockSize: Int) : ImageEditOp("pixelate_region")
    data class RedactRegion(val box: DoubleArray, val boxIsYMinFirst: Boolean, val color: String, val label: String = "") : ImageEditOp("redact_region")
    data class SpotlightRegion(val box: DoubleArray, val boxIsYMinFirst: Boolean, val opacity: Float, val borderColor: String, val oval: Boolean = false) : ImageEditOp("spotlight_region")
    data class Caption(val text: String, val position: String = "bottom", val bgColor: String = "#D9080C14", val textColor: String = "#F8FAFC", val fontSize: Float = 26f) : ImageEditOp("caption")
    data class Draw(val shapes: List<NormalizedCanvasShape>) : ImageEditOp("draw")
}

/**
 * Pure Kotlin / Android bitmap editing engine for J.A.R.V.I.S. Floating Image Canvas (v5.9.0).
 *
 * Pure-JVM helpers (`clampWindowBounds`, `computeCropRect`, `extractJsonArrayFromModelText`,
 * `parseOperationsJson`, `parseTypedOperations`, `normalizeShape`, `parseColorArgb`) use zero
 * Android framework runtime calls so they are 100% deterministic in standard JVM unit tests.
 */
object ImageCanvasEngine {

    const val MAX_WORKING_DIMENSION = 1600
    const val MAX_VISION_DIMENSION = 1280
    const val MAX_OPERATIONS_PER_BATCH = 48
    const val MAX_DRAW_SHAPES_PER_OP = 48
    const val MAX_DRAW_POINTS = 256
    const val MIN_WINDOW_WIDTH_DP = 210
    const val MIN_WINDOW_HEIGHT_DP = 190
    const val DEFAULT_WINDOW_WIDTH_DP = 286
    const val DEFAULT_WINDOW_HEIGHT_DP = 290

    private val DIRECT_SHAPE_TYPES = setOf(
        "freehand", "polyline", "stroke", "scribble",
        "line", "segment", "underline", "highlighter",
        "arrow", "pointer", "vector",
        "rect", "rectangle", "rounded_rect", "round_rect", "box", "frame",
        "circle", "ellipse", "oval", "ring", "dot",
        "text", "label", "badge",
        "textbox", "text_box", "note", "sticky", "sticky_note",
        "svg_path", "svgpath", "svg"
    )

    // -------------------------------------------------------------------------
    // Pure-JVM ARGB bit helpers (safe in JVM unit tests where android.graphics.Color stubs to 0)
    // -------------------------------------------------------------------------

    fun packArgb(a: Int, r: Int, g: Int, b: Int): Int =
        ((a.coerceIn(0, 255) and 0xFF) shl 24) or
            ((r.coerceIn(0, 255) and 0xFF) shl 16) or
            ((g.coerceIn(0, 255) and 0xFF) shl 8) or
            (b.coerceIn(0, 255) and 0xFF)

    fun alphaOf(argb: Int): Int = (argb ushr 24) and 0xFF
    fun redOf(argb: Int): Int = (argb shr 16) and 0xFF
    fun greenOf(argb: Int): Int = (argb shr 8) and 0xFF
    fun blueOf(argb: Int): Int = argb and 0xFF

    fun withAlpha(argb: Int, alpha: Int): Int =
        packArgb(alpha, redOf(argb), greenOf(argb), blueOf(argb))

    fun isDarkColor(argb: Int): Boolean {
        val luma = (0.299f * redOf(argb) + 0.587f * greenOf(argb) + 0.114f * blueOf(argb)) / 255f
        return luma < 0.52f
    }

    fun parseColorArgb(raw: String?, fallback: Int = 0xFFF0B44C.toInt()): Int {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return fallback
        VisualOverlayColors.parseHexColorArgb(trimmed)?.let { return it }
        return when (trimmed.lowercase()) {
            "amber", "gold", "orange" -> 0xFFF0B44C.toInt()
            "red", "crimson", "danger", "alert" -> 0xFFEF4444.toInt()
            "cyan", "frost", "arc", "aqua" -> 0xFF38BDF8.toInt()
            "blue", "cobalt", "royal" -> 0xFF2563EB.toInt()
            "navy", "ink", "indigo" -> 0xFF1E3A8A.toInt()
            "emerald", "green", "mint", "success" -> 0xFF10B981.toInt()
            "yellow", "lemon", "highlighter" -> 0xFFFDE047.toInt()
            "pink", "magenta", "rose", "hotpink" -> 0xFFF472B6.toInt()
            "purple", "violet" -> 0xFFA855F7.toInt()
            "white", "silver", "mono" -> 0xFFF8FAFC.toInt()
            "black", "dark", "charcoal", "slate" -> 0xFF0F172A.toInt()
            "gray", "grey" -> 0xFF64748B.toInt()
            "transparent", "none", "clear" -> 0x00000000
            "theme" -> fallback
            else -> fallback
        }
    }

    private fun mixColor(argb: Int, targetR: Int, targetG: Int, targetB: Int, factor: Float): Int {
        val f = factor.coerceIn(0f, 1f)
        return packArgb(
            alphaOf(argb),
            (redOf(argb) + (targetR - redOf(argb)) * f).roundToInt(),
            (greenOf(argb) + (targetG - greenOf(argb)) * f).roundToInt(),
            (blueOf(argb) + (targetB - blueOf(argb)) * f).roundToInt()
        )
    }

    // -------------------------------------------------------------------------
    // Pure-JVM Window Bounds & Crop Geometry
    // -------------------------------------------------------------------------

    fun clampWindowBounds(
        xPx: Int,
        yPx: Int,
        widthPx: Int,
        heightPx: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        minWidthPx: Int,
        minHeightPx: Int,
        maxWidthPx: Int = (screenWidthPx - 16).coerceAtLeast(minWidthPx),
        maxHeightPx: Int = (screenHeightPx * 0.80f).roundToInt().coerceAtLeast(minHeightPx),
        topInsetPx: Int = 0,
        bottomInsetPx: Int = 0,
        edgeMarginPx: Int = 8
    ): ImageCanvasBounds {
        val safeScreenW = screenWidthPx.coerceAtLeast(120)
        val safeScreenH = screenHeightPx.coerceAtLeast(120)
        val effMinW = minWidthPx.coerceIn(64, safeScreenW)
        val effMinH = minHeightPx.coerceIn(64, safeScreenH)
        val effMaxW = maxWidthPx.coerceIn(effMinW, safeScreenW)
        val effMaxH = maxHeightPx.coerceIn(effMinH, (safeScreenH - topInsetPx - bottomInsetPx).coerceAtLeast(effMinH))

        val clampedW = widthPx.coerceIn(effMinW, effMaxW)
        val clampedH = heightPx.coerceIn(effMinH, effMaxH)

        val minX = edgeMarginPx.coerceAtMost((safeScreenW - clampedW).coerceAtLeast(0))
        val maxX = (safeScreenW - clampedW - edgeMarginPx).coerceAtLeast(minX)
        val minY = (topInsetPx + edgeMarginPx).coerceAtMost((safeScreenH - clampedH).coerceAtLeast(0))
        val maxY = (safeScreenH - bottomInsetPx - clampedH - edgeMarginPx).coerceAtLeast(minY)

        return ImageCanvasBounds(
            xPx = xPx.coerceIn(minX, maxX),
            yPx = yPx.coerceIn(minY, maxY),
            widthPx = clampedW,
            heightPx = clampedH
        )
    }

    fun resolvePositionBounds(
        position: String?,
        widthPx: Int,
        heightPx: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        minWidthPx: Int,
        minHeightPx: Int,
        maxWidthPx: Int = (screenWidthPx - 16).coerceAtLeast(minWidthPx),
        maxHeightPx: Int = (screenHeightPx * 0.80f).roundToInt().coerceAtLeast(minHeightPx),
        topInsetPx: Int = 0,
        bottomInsetPx: Int = 0,
        edgeMarginPx: Int = 12
    ): ImageCanvasBounds {
        val norm = VisualOverlayParser.normalizePosition(position)
        val clampedSize = clampWindowBounds(
            xPx = 0,
            yPx = 0,
            widthPx = widthPx,
            heightPx = heightPx,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            minWidthPx = minWidthPx,
            minHeightPx = minHeightPx,
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx,
            topInsetPx = topInsetPx,
            bottomInsetPx = bottomInsetPx,
            edgeMarginPx = edgeMarginPx
        )
        val w = clampedSize.widthPx
        val h = clampedSize.heightPx
        val usableH = (screenHeightPx - topInsetPx - bottomInsetPx).coerceAtLeast(h)

        val targetX = when (norm) {
            "top_left", "bottom_left" -> edgeMarginPx
            "top_center", "bottom_center", "center" -> (screenWidthPx - w) / 2
            else -> screenWidthPx - w - edgeMarginPx
        }
        val targetY = when (norm) {
            "bottom_left", "bottom_center", "bottom_right" -> screenHeightPx - bottomInsetPx - h - edgeMarginPx
            "center" -> topInsetPx + (usableH - h) / 2
            else -> topInsetPx + edgeMarginPx
        }
        return clampWindowBounds(
            xPx = targetX,
            yPx = targetY,
            widthPx = w,
            heightPx = h,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            minWidthPx = minWidthPx,
            minHeightPx = minHeightPx,
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx,
            topInsetPx = topInsetPx,
            bottomInsetPx = bottomInsetPx,
            edgeMarginPx = edgeMarginPx
        )
    }

    fun resolveSizePresetDp(sizePreset: String?): Pair<Int, Int>? =
        when (sizePreset?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_')) {
            "tiny", "mini", "compact", "small", "sm" -> 225 to 215
            "medium", "md", "default", "normal" -> DEFAULT_WINDOW_WIDTH_DP to DEFAULT_WINDOW_HEIGHT_DP
            "large", "lg", "big" -> 352 to 390
            "wide", "landscape" -> 356 to 250
            "tall", "portrait" -> 260 to 410
            "max", "full", "xlarge", "xl" -> 400 to 560
            else -> null
        }

    /**
     * Computes a pixel-clamped crop rectangle from either:
     * - `box`: `[x1, y1, x2, y2]` in `0..1000` (or `0..1`), OR `[ymin, xmin, ymax, xmax]` when `boxIsYMinFirst == true`
     * - `aspect`: `"1:1"`, `"16:9"`, `"4:3"`, `"9:16"`, `"3:2"`, `"4:5"`, or custom `"W:H"`
     */
    fun computeCropRect(
        imgWidth: Int,
        imgHeight: Int,
        box: DoubleArray? = null,
        aspect: String? = null,
        boxIsYMinFirst: Boolean = false
    ): ImageCropRect? {
        if (imgWidth < 8 || imgHeight < 8) return null

        if (box != null && box.size >= 4 && box.all { !it.isNaN() && !it.isInfinite() }) {
            val rawX1: Double
            val rawY1: Double
            val rawX2: Double
            val rawY2: Double
            if (boxIsYMinFirst) {
                rawY1 = box[0]; rawX1 = box[1]; rawY2 = box[2]; rawX2 = box[3]
            } else {
                rawX1 = box[0]; rawY1 = box[1]; rawX2 = box[2]; rawY2 = box[3]
            }
            val maxAbs = maxOf(abs(rawX1), abs(rawY1), abs(rawX2), abs(rawY2))
            val scale = if (maxAbs > 1.0) 1000.0 else 1.0
            val l01 = (min(rawX1, rawX2) / scale).coerceIn(0.0, 1.0)
            val t01 = (min(rawY1, rawY2) / scale).coerceIn(0.0, 1.0)
            val r01 = (max(rawX1, rawX2) / scale).coerceIn(0.0, 1.0)
            val b01 = (max(rawY1, rawY2) / scale).coerceIn(0.0, 1.0)

            val left = (l01 * imgWidth).roundToInt().coerceIn(0, imgWidth - 8)
            val top = (t01 * imgHeight).roundToInt().coerceIn(0, imgHeight - 8)
            val right = (r01 * imgWidth).roundToInt().coerceIn(left + 8, imgWidth)
            val bottom = (b01 * imgHeight).roundToInt().coerceIn(top + 8, imgHeight)
            val w = right - left
            val h = bottom - top
            if (w >= 8 && h >= 8) {
                return ImageCropRect(left, top, w, h)
            }
        }

        val ratio = parseAspectRatio(aspect) ?: return null
        val currentRatio = imgWidth.toDouble() / imgHeight.toDouble()
        val targetW: Int
        val targetH: Int
        if (currentRatio > ratio) {
            targetH = imgHeight
            targetW = (imgHeight * ratio).roundToInt().coerceIn(8, imgWidth)
        } else {
            targetW = imgWidth
            targetH = (imgWidth / ratio).roundToInt().coerceIn(8, imgHeight)
        }
        val left = ((imgWidth - targetW) / 2).coerceIn(0, imgWidth - targetW)
        val top = ((imgHeight - targetH) / 2).coerceIn(0, imgHeight - targetH)
        return ImageCropRect(left, top, targetW, targetH)
    }

    fun parseAspectRatio(raw: String?): Double? {
        val clean = raw?.trim()?.lowercase()?.replace('x', ':')?.replace('/', ':').orEmpty()
        if (clean.isEmpty()) return null
        return when (clean) {
            "square", "1:1" -> 1.0
            "16:9", "widescreen", "hd" -> 16.0 / 9.0
            "9:16", "story", "reel", "vertical" -> 9.0 / 16.0
            "4:3" -> 4.0 / 3.0
            "3:4" -> 3.0 / 4.0
            "3:2" -> 3.0 / 2.0
            "2:3" -> 2.0 / 3.0
            "4:5" -> 4.0 / 5.0
            "21:9", "cinema" -> 21.0 / 9.0
            else -> {
                val parts = clean.split(':')
                if (parts.size == 2) {
                    val a = parts[0].trim().toDoubleOrNull()
                    val b = parts[1].trim().toDoubleOrNull()
                    if (a != null && b != null && a > 0.0 && b > 0.0) a / b else null
                } else {
                    clean.toDoubleOrNull()?.takeIf { it > 0.1 && it < 10.0 }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Pure-JVM JSON Operations Parsing & Truncated Model Recovery
    // -------------------------------------------------------------------------

    fun extractJsonArrayFromModelText(raw: String): JSONArray {
        val trimmed = VisualOverlayHtmlBuilder.stripMarkdownFences(raw).trim()
        if (trimmed.isEmpty()) return JSONArray()

        // 1. Direct JSON array
        if (trimmed.startsWith("[")) {
            runCatching { JSONArray(trimmed) }.getOrNull()?.let { return it }
        }

        // 2. Wrapper object ({"operations": [...]} / {"ops": [...]} / {"edits": [...]} / {"shapes": [...]} or single op)
        if (trimmed.startsWith("{")) {
            val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            if (obj != null) {
                val arr = obj.optJSONArray("operations")
                    ?: obj.optJSONArray("ops")
                    ?: obj.optJSONArray("edits")
                    ?: obj.optJSONArray("actions")
                    ?: obj.optJSONArray("shapes")
                    ?: obj.optJSONArray("steps")
                if (arr != null) return arr
                if (obj.has("op") || obj.has("operation") || obj.has("action") || obj.has("type") || obj.has("shape")) {
                    return JSONArray().put(obj)
                }
            }
        }

        // 3. Embedded [...] array inside prose
        val arrMatch = Regex("\\[.*]", RegexOption.DOT_MATCHES_ALL).find(trimmed)
        if (arrMatch != null) {
            runCatching { JSONArray(arrMatch.value) }.getOrNull()?.let { return it }
        }

        // 4. Resilient truncated-JSON balanced `{...}` object recovery (e.g., MAX_TOKENS cut mid-array)
        val recovered = recoverBalancedJsonObjects(trimmed)
        val out = JSONArray()
        for (obj in recovered) out.put(obj)
        return out
    }

    private fun recoverBalancedJsonObjects(trimmed: String): List<JSONObject> {
        val wrapperMatch = Regex(""""(?:operations|ops|edits|actions|shapes|steps)"\s*:\s*\[""").find(trimmed)
        val firstBracket = trimmed.indexOf('[')
        val firstBrace = trimmed.indexOf('{')
        val scanStart = when {
            wrapperMatch != null -> wrapperMatch.range.last + 1
            firstBracket >= 0 && (firstBrace < 0 || firstBracket < firstBrace) -> firstBracket + 1
            else -> 0
        }

        val recovered = mutableListOf<JSONObject>()
        var inString = false
        var escaped = false
        var depth = 0
        var objStart = -1

        for (idx in scanStart until trimmed.length) {
            val c = trimmed[idx]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) objStart = idx
                    depth++
                }
                '}' -> {
                    if (depth > 0) {
                        depth--
                        if (depth == 0 && objStart >= 0) {
                            val slice = trimmed.substring(objStart, idx + 1)
                            runCatching { JSONObject(slice) }.getOrNull()?.let { recovered.add(it) }
                            objStart = -1
                            if (recovered.size >= MAX_OPERATIONS_PER_BATCH) break
                        }
                    }
                }
            }
        }
        return recovered
    }

    fun parseOperationsJson(raw: String): List<JSONObject> {
        val arr = extractJsonArrayFromModelText(raw)
        if (arr.length() == 0) return emptyList()
        val out = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) {
            if (out.size >= MAX_OPERATIONS_PER_BATCH) break
            val obj = arr.optJSONObject(i) ?: continue
            val opKey = firstStr(obj, "op", "operation", "action", "type", "shape")
            if (opKey.isNotBlank() || obj.has("shapes") || obj.has("shape") || obj.has("text")) {
                out.add(obj)
            }
        }
        return out
    }

    fun parseTypedOperations(
        raw: String,
        defaultBrush: DrawBrush = DrawBrush.MARKER
    ): List<ImageEditOp> = parseOperationsJson(raw).mapNotNull { parseSingleTypedOp(it, defaultBrush) }

    fun parseSingleTypedOp(
        obj: JSONObject,
        defaultBrush: DrawBrush = DrawBrush.MARKER
    ): ImageEditOp? {
        val rawOp = firstStr(obj, "op", "operation", "action", "kind", "type")
            .lowercase()
            .replace('-', '_')
            .replace(' ', '_')

        // Direct shorthand shape objects placed straight into operations array
        if (rawOp in DIRECT_SHAPE_TYPES) {
            val shape = normalizeShape(obj, defaultBrush) ?: return null
            return ImageEditOp.Draw(listOf(shape))
        }

        return when (rawOp) {
            "crop" -> {
                val (box, yFirst) = extractBox(obj)
                val aspect = firstStr(obj, "aspect", "aspect_ratio", "ratio").takeIf { it.isNotBlank() }
                if (box == null && aspect == null) null else ImageEditOp.Crop(box, yFirst, aspect)
            }

            "rotate", "turn" -> {
                val deg = optDouble(obj, "degrees", "angle", "deg", "value")?.toFloat() ?: 90f
                ImageEditOp.Rotate(deg)
            }

            "flip", "mirror" -> {
                val dirRaw = firstStr(obj, "direction", "axis", "mode", "value").lowercase()
                val dir = if (dirRaw in setOf("v", "vertical", "y", "up_down")) "vertical" else "horizontal"
                ImageEditOp.Flip(dir)
            }

            "resize", "scale" -> {
                val w = optDouble(obj, "width", "w")?.roundToInt()?.takeIf { it > 0 }
                val h = optDouble(obj, "height", "h")?.roundToInt()?.takeIf { it > 0 }
                val s = optDouble(obj, "scale", "factor")?.toFloat()?.takeIf { it > 0.05f }
                if (w == null && h == null && s == null) null else ImageEditOp.Resize(w, h, s)
            }

            "border", "frame" -> {
                val w = (optDouble(obj, "width", "size", "thickness", "px") ?: 16.0).toFloat().coerceIn(1f, 200f)
                val color = firstStr(obj, "color", "stroke").ifBlank { "#F0B44C" }
                val radius = (optDouble(obj, "corner_radius", "radius") ?: 0.0).toFloat().coerceIn(0f, 120f)
                ImageEditOp.Border(w, color, radius)
            }

            "brightness", "exposure" -> {
                val raw = (optDouble(obj, "amount", "value", "delta", "level") ?: 0.15).toFloat()
                val norm = if (abs(raw) > 1.5f) (raw / 100f).coerceIn(-1f, 1f) else raw.coerceIn(-1f, 1f)
                ImageEditOp.Brightness(norm)
            }

            "contrast" -> {
                val raw = (optDouble(obj, "factor", "amount", "value", "level") ?: 1.25).toFloat()
                val factor = when {
                    abs(raw) > 3.5f -> (1f + raw / 100f).coerceIn(0.2f, 2.8f)
                    raw < 0f -> (1f + raw).coerceIn(0.2f, 2.8f)
                    obj.has("delta") -> (1f + raw).coerceIn(0.2f, 2.8f)
                    else -> raw.coerceIn(0.2f, 2.8f)
                }
                ImageEditOp.Contrast(factor)
            }

            "saturation", "saturate", "vibrance" -> {
                val raw = (optDouble(obj, "factor", "amount", "value", "level") ?: 1.35).toFloat()
                val factor = when {
                    abs(raw) > 3.5f -> (1f + raw / 100f).coerceIn(0f, 3.0f)
                    raw < 0f -> (1f + raw).coerceIn(0f, 3.0f)
                    obj.has("delta") -> (1f + raw).coerceIn(0f, 3.0f)
                    else -> raw.coerceIn(0f, 3.0f)
                }
                ImageEditOp.Saturation(factor)
            }

            "warmth", "temperature", "temp" -> {
                val raw = (optDouble(obj, "amount", "value", "delta", "level") ?: 0.25).toFloat()
                val norm = if (abs(raw) > 1.5f) (raw / 100f).coerceIn(-1f, 1f) else raw.coerceIn(-1f, 1f)
                ImageEditOp.Warmth(norm)
            }

            "sharpness", "sharpen" -> {
                val raw = (optDouble(obj, "amount", "value", "strength", "level") ?: 0.7).toFloat()
                val norm = if (raw > 2.5f) (raw / 100f).coerceIn(0f, 2f) else raw.coerceIn(0f, 2f)
                ImageEditOp.Sharpness(norm)
            }

            "auto_enhance", "enhance", "auto", "auto_fix" -> ImageEditOp.AutoEnhance
            "grayscale", "greyscale", "bw", "black_and_white", "monochrome" -> ImageEditOp.Grayscale
            "sepia", "vintage" -> ImageEditOp.Sepia
            "invert", "negative" -> ImageEditOp.Invert

            "blur", "gaussian_blur" -> {
                val r = (optDouble(obj, "radius", "amount", "strength", "value") ?: 8.0).roundToInt().coerceIn(1, 45)
                ImageEditOp.Blur(r)
            }

            "pixelate", "mosaic" -> {
                val bs = (optDouble(obj, "block_size", "blockSize", "size", "amount", "value") ?: 16.0)
                    .roundToInt().coerceIn(4, 96)
                ImageEditOp.Pixelate(bs)
            }

            "posterize", "poster" -> {
                val lv = (optDouble(obj, "levels", "colors", "steps", "value") ?: 5.0).roundToInt().coerceIn(2, 16)
                ImageEditOp.Posterize(lv)
            }

            "vignette" -> {
                val raw = (optDouble(obj, "strength", "intensity", "amount", "value") ?: 0.55).toFloat()
                val norm = if (raw > 1.5f) (raw / 100f).coerceIn(0.05f, 1f) else raw.coerceIn(0.05f, 1f)
                ImageEditOp.Vignette(norm)
            }

            "sketch", "pencil", "pencil_sketch" -> ImageEditOp.Sketch(edgeOnly = false)
            "edge_detect", "edges", "sobel", "outline_edges" -> ImageEditOp.Sketch(edgeOnly = true)

            "blur_region", "blur_box" -> {
                val (box, yFirst) = extractBox(obj)
                if (box == null) null else {
                    val r = (optDouble(obj, "radius", "amount", "strength") ?: 16.0).roundToInt().coerceIn(2, 48)
                    ImageEditOp.BlurRegion(box, yFirst, r)
                }
            }

            "pixelate_region", "mosaic_region", "censor_region" -> {
                val (box, yFirst) = extractBox(obj)
                if (box == null) null else {
                    val bs = (optDouble(obj, "block_size", "blockSize", "size", "amount") ?: 14.0)
                        .roundToInt().coerceIn(4, 80)
                    ImageEditOp.PixelateRegion(box, yFirst, bs)
                }
            }

            "redact_region", "redact", "blackout_region", "hide_region" -> {
                val (box, yFirst) = extractBox(obj)
                if (box == null) null else {
                    val color = firstStr(obj, "color", "fill_color").ifBlank { "#080B12" }
                    val label = firstStr(obj, "label", "text")
                    ImageEditOp.RedactRegion(box, yFirst, color, label)
                }
            }

            "spotlight_region", "spotlight", "focus_region" -> {
                val (box, yFirst) = extractBox(obj)
                if (box == null) null else {
                    val rawOpac = (optDouble(obj, "opacity", "dim", "strength") ?: 0.62).toFloat()
                    val opac = if (rawOpac > 1.5f) (rawOpac / 100f).coerceIn(0.15f, 0.92f) else rawOpac.coerceIn(0.15f, 0.92f)
                    val borderColor = firstStr(obj, "color", "border_color").ifBlank { "amber" }
                    val oval = firstStr(obj, "shape", "style").lowercase() in setOf("circle", "oval", "ellipse")
                    ImageEditOp.SpotlightRegion(box, yFirst, opac, borderColor, oval)
                }
            }

            "caption", "banner" -> {
                val text = firstMultilineStr(obj, "text", "caption", "label", "title").take(300)
                if (text.isBlank()) null else {
                    val posRaw = firstStr(obj, "position", "pos", "align_v").lowercase()
                    val pos = if (posRaw == "top") "top" else "bottom"
                    val bg = firstStr(obj, "bg_color", "background", "color").ifBlank { "#D9080C14" }
                    val fg = firstStr(obj, "text_color", "foreground").ifBlank { "#F8FAFC" }
                    val fs = (optDouble(obj, "font_size", "text_size", "size") ?: 26.0).toFloat().coerceIn(12f, 64f)
                    ImageEditOp.Caption(text, pos, bg, fg, fs)
                }
            }

            "draw", "annotate", "paint" -> {
                val opBrush = DrawBrush.fromWire(firstStr(obj, "brush", "tool"), defaultBrush)
                val shapes = mutableListOf<NormalizedCanvasShape>()
                val shapesArr = obj.optJSONArray("shapes") ?: obj.optJSONArray("elements") ?: obj.optJSONArray("items")
                if (shapesArr != null) {
                    for (i in 0 until shapesArr.length()) {
                        if (shapes.size >= MAX_DRAW_SHAPES_PER_OP) break
                        shapesArr.optJSONObject(i)?.let { sObj ->
                            normalizeShape(sObj, opBrush)?.let { shapes.add(it) }
                        }
                    }
                } else {
                    val nested = obj.optJSONObject("shape") ?: obj
                    normalizeShape(nested, opBrush)?.let { shapes.add(it) }
                }
                if (shapes.isEmpty()) null else ImageEditOp.Draw(shapes)
            }

            else -> {
                // Fallback: try interpreting as direct shape if geometry/text is present
                normalizeShape(obj, defaultBrush)?.let { ImageEditOp.Draw(listOf(it)) }
            }
        }
    }

    /**
     * Pure-JVM normalizer for a vector shape painted onto an image canvas.
     */
    fun normalizeShape(
        obj: JSONObject,
        defaultBrush: DrawBrush = DrawBrush.MARKER
    ): NormalizedCanvasShape? {
        val rawType = firstStr(obj, "shape", "type", "kind", "op")
            .lowercase()
            .replace('-', '_')
            .replace(' ', '_')
        val explicitSvg = firstStr(obj, "svg_path", "svgPath", "d")
        val pts = parsePointsList(obj)

        val canonicalType = when (rawType) {
            "freehand", "polyline", "stroke", "scribble", "curve", "polygon" -> "freehand"
            "line", "segment", "underline", "highlighter" -> "line"
            "arrow", "pointer", "vector" -> "arrow"
            "rounded_rect", "round_rect", "rounded_rectangle" -> "rounded_rect"
            "rect", "rectangle", "box", "frame", "square" -> "rect"
            "ellipse", "oval" -> "ellipse"
            "circle", "ring", "dot" -> "circle"
            "textbox", "text_box", "note", "sticky", "sticky_note", "callout_box" -> "textbox"
            "text", "label", "badge", "callout" -> "text"
            "svg_path", "svgpath", "svg" -> "svg_path"
            "draw", "annotate", "" -> when {
                explicitSvg.isNotBlank() -> "svg_path"
                pts.size >= 2 -> "freehand"
                firstMultilineStr(obj, "text", "content").isNotBlank() && (
                    firstStr(obj, "box_style", "boxStyle", "style").isNotBlank() ||
                        obj.has("title") || obj.has("width") || obj.has("w")
                    ) -> "textbox"
                firstStr(obj, "text", "label").isNotBlank() -> "text"
                else -> return null
            }
            else -> return null
        }

        val brushStr = if (canonicalType == "textbox") firstStr(obj, "brush", "tool")
        else firstStr(obj, "brush", "tool", "style")
        val brush = when {
            brushStr.isNotBlank() -> DrawBrush.fromWire(brushStr, defaultBrush)
            rawType == "highlighter" -> DrawBrush.HIGHLIGHTER
            else -> defaultBrush
        }
        val color = firstStr(obj, "color", "stroke", "accent_color").ifBlank { "amber" }
        val strokeWidth = (optDouble(obj, "stroke_width", "strokeWidth", "thickness", "line_width")
            ?: brush.defaultStrokeDp.toDouble()).toFloat().coerceIn(1f, 56f)
        val fill = obj.optBoolean("fill", false)
        val dashed = obj.optBoolean("dashed", false)
        val smooth = obj.optBoolean("smooth", true)
        val closed = obj.optBoolean("closed", rawType == "polygon")
        val badge = obj.optBoolean("badge", true)
        val defaultCorner = when (canonicalType) {
            "rounded_rect" -> 18.0
            "textbox" -> 12.0
            else -> 0.0
        }
        val cornerRadius = (optDouble(obj, "corner_radius", "cornerRadius", "radius_px") ?: defaultCorner)
            .toFloat().coerceIn(0f, 80f)
        val rawCurve = optDouble(obj, "curve", "bend") ?: 0.0
        val curve = (if (abs(rawCurve) > 1.5) rawCurve / 1000.0 else rawCurve).toFloat().coerceIn(-0.8f, 0.8f)
        val fontSize = (optDouble(obj, "font_size", "text_size", "text_size_sp", "size")
            ?: if (canonicalType == "textbox") 20.0 else 24.0).toFloat().coerceIn(10f, 72f)
        val label = firstStr(obj, "label", "caption")

        val (rawBox, boxYFirst) = extractBox(obj)
        val x1Raw = optDouble(obj, "x1", "left")
        val y1Raw = optDouble(obj, "y1", "top")
        val x2Raw = optDouble(obj, "x2", "right")
        val y2Raw = optDouble(obj, "y2", "bottom")
        val xRaw = optDouble(obj, "x", "cx")
        val yRaw = optDouble(obj, "y", "cy")
        val wRaw = optDouble(obj, "width", "w")
        val hRaw = optDouble(obj, "height", "h")
        val rRaw = optDouble(obj, "r", "radius")
        val rxRaw = optDouble(obj, "rx")
        val ryRaw = optDouble(obj, "ry")
        val fromPair = optPointPair(obj, "from") ?: optPointPair(obj, "start")
        val toPair = optPointPair(obj, "to") ?: optPointPair(obj, "end")

        val geomCandidates = listOfNotNull(
            x1Raw, y1Raw, x2Raw, y2Raw, xRaw, yRaw, wRaw, hRaw, rRaw, rxRaw, ryRaw,
            fromPair?.first, fromPair?.second, toPair?.first, toPair?.second
        )
        val geomScale = if (geomCandidates.any { abs(it) > 1.0 }) 1000.0 else 1.0
        fun norm(v: Double): Float = (v / geomScale).toFloat().coerceIn(0f, 1f)
        fun normSize(v: Double): Float = (abs(v) / geomScale).toFloat().coerceIn(0.005f, 1f)

        val normBox: FloatArray? = rawBox?.let { b ->
            val maxA = maxOf(abs(b[0]), abs(b[1]), abs(b[2]), abs(b[3]))
            val s = if (maxA > 1.0) 1000.0 else 1.0
            val bx1 = if (boxYFirst) b[1] else b[0]
            val by1 = if (boxYFirst) b[0] else b[1]
            val bx2 = if (boxYFirst) b[3] else b[2]
            val by2 = if (boxYFirst) b[2] else b[3]
            floatArrayOf(
                (min(bx1, bx2) / s).toFloat().coerceIn(0f, 1f),
                (min(by1, by2) / s).toFloat().coerceIn(0f, 1f),
                (max(bx1, bx2) / s).toFloat().coerceIn(0f, 1f),
                (max(by1, by2) / s).toFloat().coerceIn(0f, 1f)
            )
        }

        return when (canonicalType) {
            "freehand" -> {
                if (pts.size < 2) return null
                NormalizedCanvasShape(
                    type = "freehand",
                    points = pts,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = brush,
                    fill = fill,
                    dashed = dashed,
                    smooth = smooth,
                    closed = closed
                )
            }

            "line", "arrow" -> {
                val sx: Float; val sy: Float; val ex: Float; val ey: Float
                when {
                    fromPair != null && toPair != null -> {
                        sx = norm(fromPair.first); sy = norm(fromPair.second)
                        ex = norm(toPair.first); ey = norm(toPair.second)
                    }
                    x1Raw != null && y1Raw != null && x2Raw != null && y2Raw != null -> {
                        sx = norm(x1Raw); sy = norm(y1Raw)
                        ex = norm(x2Raw); ey = norm(y2Raw)
                    }
                    pts.size >= 2 -> {
                        sx = pts.first().first; sy = pts.first().second
                        ex = pts.last().first; ey = pts.last().second
                    }
                    else -> return null
                }
                NormalizedCanvasShape(
                    type = canonicalType,
                    x1 = sx, y1 = sy, x2 = ex, y2 = ey,
                    curve = if (canonicalType == "arrow") curve else 0f,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = brush,
                    dashed = dashed
                )
            }

            "rect", "rounded_rect" -> {
                val l: Float; val t: Float; val r: Float; val b: Float
                when {
                    normBox != null -> {
                        l = normBox[0]; t = normBox[1]; r = normBox[2]; b = normBox[3]
                    }
                    x1Raw != null && y1Raw != null && x2Raw != null && y2Raw != null -> {
                        l = min(norm(x1Raw), norm(x2Raw)); r = max(norm(x1Raw), norm(x2Raw))
                        t = min(norm(y1Raw), norm(y2Raw)); b = max(norm(y1Raw), norm(y2Raw))
                    }
                    xRaw != null && yRaw != null && wRaw != null && hRaw != null -> {
                        val nw = normSize(wRaw); val nh = normSize(hRaw)
                        if (obj.has("cx") || obj.has("cy")) {
                            val cx = norm(xRaw); val cy = norm(yRaw)
                            l = (cx - nw * 0.5f).coerceIn(0f, 1f); t = (cy - nh * 0.5f).coerceIn(0f, 1f)
                            r = (cx + nw * 0.5f).coerceIn(0f, 1f); b = (cy + nh * 0.5f).coerceIn(0f, 1f)
                        } else {
                            l = norm(xRaw); t = norm(yRaw)
                            r = (l + nw).coerceIn(0f, 1f); b = (t + nh).coerceIn(0f, 1f)
                        }
                    }
                    else -> return null
                }
                NormalizedCanvasShape(
                    type = canonicalType,
                    x1 = l, y1 = t, x2 = r, y2 = b,
                    cornerRadius = if (canonicalType == "rounded_rect") cornerRadius.coerceAtLeast(10f) else cornerRadius,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = brush,
                    fill = fill,
                    dashed = dashed
                )
            }

            "circle", "ellipse" -> {
                val cx: Float; val cy: Float; val rx: Float; val ry: Float
                when {
                    normBox != null -> {
                        cx = (normBox[0] + normBox[2]) * 0.5f
                        cy = (normBox[1] + normBox[3]) * 0.5f
                        rx = ((normBox[2] - normBox[0]) * 0.5f).coerceIn(0.01f, 0.5f)
                        ry = ((normBox[3] - normBox[1]) * 0.5f).coerceIn(0.01f, 0.5f)
                    }
                    x1Raw != null && y1Raw != null && x2Raw != null && y2Raw != null && rRaw == null && rxRaw == null && ryRaw == null -> {
                        val l = min(norm(x1Raw), norm(x2Raw)); val r = max(norm(x1Raw), norm(x2Raw))
                        val t = min(norm(y1Raw), norm(y2Raw)); val b = max(norm(y1Raw), norm(y2Raw))
                        cx = (l + r) * 0.5f; cy = (t + b) * 0.5f
                        rx = ((r - l) * 0.5f).coerceIn(0.01f, 0.5f)
                        ry = ((b - t) * 0.5f).coerceIn(0.01f, 0.5f)
                    }
                    (xRaw != null || x1Raw != null) && (yRaw != null || y1Raw != null) -> {
                        cx = norm(xRaw ?: x1Raw!!)
                        cy = norm(yRaw ?: y1Raw!!)
                        val baseRx = rxRaw?.let(::normSize) ?: rRaw?.let(::normSize) ?: wRaw?.let { normSize(it) * 0.5f } ?: 0.10f
                        val baseRy = ryRaw?.let(::normSize) ?: rRaw?.let(::normSize) ?: hRaw?.let { normSize(it) * 0.5f } ?: baseRx
                        rx = baseRx.coerceIn(0.01f, 0.5f)
                        ry = baseRy.coerceIn(0.01f, 0.5f)
                    }
                    else -> return null
                }
                NormalizedCanvasShape(
                    type = canonicalType,
                    x1 = cx, y1 = cy, rx = rx, ry = ry,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = brush,
                    fill = fill,
                    dashed = dashed
                )
            }

            "textbox" -> {
                val txt = firstMultilineStr(obj, "text", "content", "label").take(1200)
                val title = firstStr(obj, "title", "header", "heading").take(90)
                if (txt.isBlank() && title.isBlank()) return null
                val defaultStyle = if (rawType in setOf("sticky", "sticky_note")) TextBoxStyle.STICKY else TextBoxStyle.GLASS
                val boxStyle = TextBoxStyle.fromWire(firstStr(obj, "box_style", "boxStyle", "style"), defaultStyle)
                val align = when (firstStr(obj, "align", "text_align", "textAlign").lowercase()) {
                    "center", "centre", "middle" -> "center"
                    "right", "end" -> "right"
                    else -> "left"
                }
                val l: Float; val t: Float; val r: Float; val b: Float
                when {
                    normBox != null -> {
                        l = normBox[0]; t = normBox[1]
                        r = max(normBox[2], (l + 0.14f).coerceAtMost(0.98f))
                        b = normBox[3]
                    }
                    x1Raw != null && y1Raw != null && x2Raw != null && y2Raw != null -> {
                        l = min(norm(x1Raw), norm(x2Raw)); r = max(norm(x1Raw), norm(x2Raw))
                        t = min(norm(y1Raw), norm(y2Raw)); b = max(norm(y1Raw), norm(y2Raw))
                    }
                    (xRaw != null || x1Raw != null) && (yRaw != null || y1Raw != null) -> {
                        val ox = norm(xRaw ?: x1Raw!!)
                        val oy = norm(yRaw ?: y1Raw!!)
                        val nw = wRaw?.let(::normSize) ?: 0.42f
                        l = if (ox + nw > 1f) (1f - nw).coerceAtLeast(0f) else ox
                        r = (l + nw).coerceAtMost(1f)
                        t = oy
                        b = if (hRaw != null && hRaw > 0.0) (t + normSize(hRaw)).coerceAtMost(1f) else 0f
                    }
                    else -> {
                        val nw = wRaw?.let(::normSize) ?: 0.48f
                        l = ((1f - nw) * 0.5f).coerceIn(0.04f, 0.90f)
                        r = (l + nw).coerceAtMost(0.96f)
                        t = 0.12f
                        b = 0f
                    }
                }
                NormalizedCanvasShape(
                    type = "textbox",
                    x1 = l, y1 = t, x2 = r, y2 = b,
                    cornerRadius = cornerRadius,
                    text = txt,
                    title = title,
                    color = color,
                    brush = brush,
                    boxStyle = boxStyle,
                    textAlign = align,
                    fontSize = fontSize
                )
            }

            "text" -> {
                val txt = firstStr(obj, "text", "label", "content", "title").take(240)
                if (txt.isBlank()) return null
                val tx: Float; val ty: Float
                when {
                    normBox != null -> {
                        tx = (normBox[0] + normBox[2]) * 0.5f
                        ty = (normBox[1] + normBox[3]) * 0.5f
                    }
                    (xRaw != null || x1Raw != null) && (yRaw != null || y1Raw != null) -> {
                        tx = norm(xRaw ?: x1Raw!!)
                        ty = norm(yRaw ?: y1Raw!!)
                    }
                    else -> {
                        tx = 0.5f; ty = 0.5f
                    }
                }
                NormalizedCanvasShape(
                    type = "text",
                    x1 = tx, y1 = ty,
                    text = txt,
                    color = color,
                    brush = brush,
                    fontSize = fontSize,
                    badge = badge
                )
            }

            "svg_path" -> {
                if (explicitSvg.isBlank()) return null
                NormalizedCanvasShape(
                    type = "svg_path",
                    svgPath = explicitSvg,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = brush,
                    fill = fill,
                    dashed = dashed
                )
            }

            else -> null
        }
    }

    private fun extractBox(obj: JSONObject): Pair<DoubleArray?, Boolean> {
        val box2d = obj.optJSONArray("box_2d") ?: obj.optJSONArray("box2d")
        if (box2d != null && box2d.length() >= 4) {
            val vals = DoubleArray(4) { box2d.optDouble(it, Double.NaN) }
            if (vals.all { !it.isNaN() && !it.isInfinite() }) return vals to true
        }
        val box = obj.optJSONArray("box") ?: obj.optJSONArray("region") ?: obj.optJSONArray("rect") ?: obj.optJSONArray("region_box")
        if (box != null && box.length() >= 4) {
            val vals = DoubleArray(4) { box.optDouble(it, Double.NaN) }
            if (vals.all { !it.isNaN() && !it.isInfinite() }) return vals to false
        }
        val x1 = optDouble(obj, "x1", "left")
        val y1 = optDouble(obj, "y1", "top")
        val x2 = optDouble(obj, "x2", "right")
        val y2 = optDouble(obj, "y2", "bottom")
        if (x1 != null && y1 != null && x2 != null && y2 != null) {
            return doubleArrayOf(x1, y1, x2, y2) to false
        }
        val x = optDouble(obj, "x")
        val y = optDouble(obj, "y")
        val w = optDouble(obj, "width", "w")
        val h = optDouble(obj, "height", "h")
        if (x != null && y != null && w != null && h != null) {
            return doubleArrayOf(x, y, x + w, y + h) to false
        }
        return null to false
    }

    private fun parsePointsList(obj: JSONObject): List<Pair<Float, Float>> {
        val arr = obj.optJSONArray("points")
            ?: obj.optJSONArray("pts")
            ?: obj.optJSONArray("coords")
            ?: (obj.opt("path") as? JSONArray)
            ?: return emptyList()
        val raw = mutableListOf<Pair<Double, Double>>()
        var maxAbs = 0.0
        for (i in 0 until arr.length()) {
            if (raw.size >= MAX_DRAW_POINTS) break
            val el = arr.opt(i) ?: continue
            val pair = when (el) {
                is JSONArray -> if (el.length() >= 2) {
                    val a = el.optDouble(0, Double.NaN)
                    val b = el.optDouble(1, Double.NaN)
                    if (!a.isNaN() && !b.isNaN()) a to b else null
                } else null
                is JSONObject -> {
                    val a = el.optDouble("x", Double.NaN)
                    val b = el.optDouble("y", Double.NaN)
                    if (!a.isNaN() && !b.isNaN()) a to b else null
                }
                else -> null
            }
            if (pair != null) {
                maxAbs = maxOf(maxAbs, abs(pair.first), abs(pair.second))
                raw.add(pair)
            }
        }
        if (raw.isEmpty()) return emptyList()
        val scale = if (maxAbs > 1.0) 1000.0 else 1.0
        return raw.map { (px, py) ->
            (px / scale).toFloat().coerceIn(0f, 1f) to (py / scale).toFloat().coerceIn(0f, 1f)
        }
    }

    private fun optPointPair(obj: JSONObject, key: String): Pair<Double, Double>? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return when (val raw = obj.opt(key)) {
            is JSONArray -> if (raw.length() >= 2) {
                val a = raw.optDouble(0, Double.NaN)
                val b = raw.optDouble(1, Double.NaN)
                if (!a.isNaN() && !b.isNaN()) a to b else null
            } else null
            is JSONObject -> {
                val a = raw.optDouble("x", Double.NaN)
                val b = raw.optDouble("y", Double.NaN)
                if (!a.isNaN() && !b.isNaN()) a to b else null
            }
            else -> null
        }
    }

    private fun firstStr(obj: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val v = obj.opt(k)
                if (v is String || v is Number || v is Boolean) {
                    val s = v.toString().trim()
                    if (s.isNotEmpty() && !s.equals("null", ignoreCase = true)) return s
                }
            }
        }
        return ""
    }

    private fun firstMultilineStr(obj: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val v = obj.opt(k)
                if (v is String || v is Number || v is Boolean) {
                    val s = v.toString().replace("\r\n", "\n").replace("\r", "\n").trim()
                    if (s.isNotEmpty() && !s.equals("null", ignoreCase = true)) return s
                }
            }
        }
        return ""
    }

    private fun optDouble(obj: JSONObject, vararg keys: String): Double? {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val v = obj.opt(k) ?: continue
                val d = when (v) {
                    is Number -> v.toDouble()
                    is String -> v.trim().toDoubleOrNull()
                    else -> null
                } ?: continue
                if (!d.isNaN() && !d.isInfinite()) return d
            }
        }
        return null
    }

    // -------------------------------------------------------------------------
    // Bitmap Decode / Encode Helpers (Android Runtime)
    // -------------------------------------------------------------------------

    fun decodeWorkingBitmap(bytes: ByteArray, maxDim: Int = MAX_WORKING_DIMENSION): Bitmap? {
        if (bytes.isEmpty()) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val rawW = opts.outWidth
        val rawH = opts.outHeight
        if (rawW <= 0 || rawH <= 0) return null

        var sample = 1
        while (max(rawW / sample, rawH / sample) > maxDim * 2) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
        val capped = capBitmapDimension(decoded, maxDim)
        if (capped !== decoded) decoded.recycle()
        return ensureMutableArgb8888(capped)
    }

    fun encodeSnapshotBytes(bitmap: Bitmap): ByteArray {
        val baos = ByteArrayOutputStream()
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        bitmap.compress(format, 92, baos)
        return baos.toByteArray()
    }

    fun encodePngBytes(bitmap: Bitmap): ByteArray {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
        return baos.toByteArray()
    }

    fun encodeJpegForVision(sourceBytes: ByteArray, maxDim: Int = MAX_VISION_DIMENSION): ByteArray? {
        val bmp = decodeWorkingBitmap(sourceBytes, maxDim) ?: return null
        return try {
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 86, baos)
            baos.toByteArray()
        } finally {
            bmp.recycle()
        }
    }

    fun capBitmapDimension(src: Bitmap, maxDim: Int = MAX_WORKING_DIMENSION): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxDim) return src
        val ratio = maxDim.toFloat() / longest.toFloat()
        val nw = (src.width * ratio).roundToInt().coerceAtLeast(1)
        val nh = (src.height * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, nw, nh, true)
    }

    private fun ensureMutableArgb8888(src: Bitmap): Bitmap {
        if (src.isMutable && src.config == Bitmap.Config.ARGB_8888) return src
        val copy = src.copy(Bitmap.Config.ARGB_8888, true)
        src.recycle()
        return copy
    }

    // -------------------------------------------------------------------------
    // Complete Bitmap Pipeline (25+ Editing Operations)
    // -------------------------------------------------------------------------

    /**
     * Applies a sequence of JSON editing operations to a fresh mutable copy of [source]
     * (never mutating or recycling [source]) and returns the resulting Bitmap plus a summary
     * list of applied operations.
     */
    fun applyOperations(
        source: Bitmap,
        ops: List<JSONObject>,
        defaultBrush: DrawBrush = DrawBrush.MARKER,
        themePrimaryArgb: Int = 0xFFF0B44C.toInt()
    ): Pair<Bitmap, List<String>> {
        val cappedInitial = capBitmapDimension(source, MAX_WORKING_DIMENSION)
        var current = if (cappedInitial === source) {
            source.copy(Bitmap.Config.ARGB_8888, true)
        } else {
            ensureMutableArgb8888(cappedInitial)
        }

        val applied = mutableListOf<String>()
        for (rawOp in ops) {
            val typed = parseSingleTypedOp(rawOp, defaultBrush) ?: continue
            val next = applySingleOp(current, typed, themePrimaryArgb)
            if (next != null) {
                if (next !== current) {
                    current.recycle()
                    current = next
                }
                applied.add(typed.opName)
            }
        }
        return current to applied
    }

    private fun applySingleOp(
        src: Bitmap,
        op: ImageEditOp,
        themePrimaryArgb: Int
    ): Bitmap? = when (op) {
        is ImageEditOp.Crop -> applyCrop(src, op)
        is ImageEditOp.Rotate -> applyRotate(src, op.degrees)
        is ImageEditOp.Flip -> applyFlip(src, op.direction == "vertical")
        is ImageEditOp.Resize -> applyResize(src, op)
        is ImageEditOp.Border -> applyBorder(src, op, themePrimaryArgb)
        is ImageEditOp.Brightness -> applyBrightness(src, op.amount)
        is ImageEditOp.Contrast -> applyContrast(src, op.factor)
        is ImageEditOp.Saturation -> applySaturation(src, op.factor)
        is ImageEditOp.Warmth -> applyWarmth(src, op.amount)
        is ImageEditOp.Sharpness -> applySharpness(src, op.amount)
        ImageEditOp.AutoEnhance -> applyAutoEnhance(src)
        ImageEditOp.Grayscale -> applySaturation(src, 0f)
        ImageEditOp.Sepia -> applySepia(src)
        ImageEditOp.Invert -> applyInvert(src)
        is ImageEditOp.Blur -> applyFastBoxBlur(src, op.radius)
        is ImageEditOp.Pixelate -> applyPixelate(src, op.blockSize)
        is ImageEditOp.Posterize -> applyPosterize(src, op.levels)
        is ImageEditOp.Vignette -> applyVignette(src, op.strength)
        is ImageEditOp.Sketch -> applySketchOrEdge(src, op.edgeOnly)
        is ImageEditOp.BlurRegion -> applyBlurRegion(src, op)
        is ImageEditOp.PixelateRegion -> applyPixelateRegion(src, op)
        is ImageEditOp.RedactRegion -> applyRedactRegion(src, op, themePrimaryArgb)
        is ImageEditOp.SpotlightRegion -> applySpotlightRegion(src, op, themePrimaryArgb)
        is ImageEditOp.Caption -> applyCaption(src, op, themePrimaryArgb)
        is ImageEditOp.Draw -> applyDrawShapes(src, op.shapes, themePrimaryArgb)
    }

    // --- Geometry ---

    private fun applyCrop(src: Bitmap, op: ImageEditOp.Crop): Bitmap? {
        val rect = computeCropRect(src.width, src.height, op.box, op.aspect, op.boxIsYMinFirst) ?: return null
        val cropped = Bitmap.createBitmap(src, rect.left, rect.top, rect.width, rect.height)
        return ensureMutableArgb8888(cropped)
    }

    private fun applyRotate(src: Bitmap, degrees: Float): Bitmap {
        val norm = ((degrees % 360f) + 360f) % 360f
        if (norm < 0.01f || abs(norm - 360f) < 0.01f) return src
        val matrix = Matrix().apply { postRotate(norm) }
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        val capped = capBitmapDimension(rotated, MAX_WORKING_DIMENSION)
        if (capped !== rotated) rotated.recycle()
        return ensureMutableArgb8888(capped)
    }

    private fun applyFlip(src: Bitmap, vertical: Boolean): Bitmap {
        val matrix = Matrix().apply {
            if (vertical) postScale(1f, -1f) else postScale(-1f, 1f)
        }
        val flipped = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        return ensureMutableArgb8888(flipped)
    }

    private fun applyResize(src: Bitmap, op: ImageEditOp.Resize): Bitmap? {
        val targetW: Int
        val targetH: Int
        when {
            op.scale != null -> {
                targetW = (src.width * op.scale).roundToInt().coerceIn(32, MAX_WORKING_DIMENSION)
                targetH = (src.height * op.scale).roundToInt().coerceIn(32, MAX_WORKING_DIMENSION)
            }
            op.width != null && op.height != null -> {
                targetW = op.width.coerceIn(32, MAX_WORKING_DIMENSION)
                targetH = op.height.coerceIn(32, MAX_WORKING_DIMENSION)
            }
            op.width != null -> {
                targetW = op.width.coerceIn(32, MAX_WORKING_DIMENSION)
                targetH = ((targetW.toFloat() / src.width) * src.height).roundToInt().coerceIn(32, MAX_WORKING_DIMENSION)
            }
            op.height != null -> {
                targetH = op.height.coerceIn(32, MAX_WORKING_DIMENSION)
                targetW = ((targetH.toFloat() / src.height) * src.width).roundToInt().coerceIn(32, MAX_WORKING_DIMENSION)
            }
            else -> return null
        }
        val scaled = Bitmap.createScaledBitmap(src, targetW, targetH, true)
        return ensureMutableArgb8888(scaled)
    }

    private fun applyBorder(src: Bitmap, op: ImageEditOp.Border, themePrimaryArgb: Int): Bitmap {
        val borderPx = if (op.widthPx in 0.001f..1f) {
            (min(src.width, src.height) * op.widthPx).roundToInt().coerceIn(2, 160)
        } else {
            op.widthPx.roundToInt().coerceIn(2, 160)
        }
        val outW = (src.width + borderPx * 2).coerceAtMost(MAX_WORKING_DIMENSION)
        val outH = (src.height + borderPx * 2).coerceAtMost(MAX_WORKING_DIMENSION)
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val borderColor = parseColorArgb(op.color, themePrimaryArgb)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = borderColor
        }
        val outerRect = RectF(0f, 0f, outW.toFloat(), outH.toFloat())
        if (op.cornerRadius > 0f) {
            canvas.drawRoundRect(outerRect, op.cornerRadius, op.cornerRadius, bgPaint)
        } else {
            canvas.drawRect(outerRect, bgPaint)
        }
        val dst = Rect(borderPx, borderPx, outW - borderPx, outH - borderPx)
        canvas.drawBitmap(src, null, dst, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    // --- Color & Tone ---

    private fun applyColorMatrix(src: Bitmap, matrix: ColorMatrix): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(matrix)
        }
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }

    private fun applyBrightness(src: Bitmap, amount: Float): Bitmap {
        val shift = amount.coerceIn(-1f, 1f) * 165f
        val cm = ColorMatrix(
            floatArrayOf(
                1f, 0f, 0f, 0f, shift,
                0f, 1f, 0f, 0f, shift,
                0f, 0f, 1f, 0f, shift,
                0f, 0f, 0f, 1f, 0f
            )
        )
        return applyColorMatrix(src, cm)
    }

    private fun applyContrast(src: Bitmap, factor: Float): Bitmap {
        val c = factor.coerceIn(0.2f, 2.8f)
        val t = (1f - c) * 128f
        val cm = ColorMatrix(
            floatArrayOf(
                c, 0f, 0f, 0f, t,
                0f, c, 0f, 0f, t,
                0f, 0f, c, 0f, t,
                0f, 0f, 0f, 1f, 0f
            )
        )
        return applyColorMatrix(src, cm)
    }

    private fun applySaturation(src: Bitmap, factor: Float): Bitmap {
        val cm = ColorMatrix().apply { setSaturation(factor.coerceIn(0f, 3f)) }
        return applyColorMatrix(src, cm)
    }

    private fun applyWarmth(src: Bitmap, amount: Float): Bitmap {
        val w = amount.coerceIn(-1f, 1f)
        val rScale = (1f + w * 0.22f).coerceIn(0.6f, 1.4f)
        val gScale = (1f + w * 0.06f).coerceIn(0.8f, 1.2f)
        val bScale = (1f - w * 0.22f).coerceIn(0.6f, 1.4f)
        val cm = ColorMatrix(
            floatArrayOf(
                rScale, 0f, 0f, 0f, w * 14f,
                0f, gScale, 0f, 0f, w * 4f,
                0f, 0f, bScale, 0f, -w * 14f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        return applyColorMatrix(src, cm)
    }

    private fun applySharpness(src: Bitmap, amount: Float): Bitmap {
        val k = amount.coerceIn(0f, 2.0f)
        if (k <= 0.01f) return src
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        System.arraycopy(pixels, 0, out, 0, pixels.size)

        val centerWeight = 1f + 4f * k
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                val c = pixels[idx]
                val u = pixels[idx - w]
                val d = pixels[idx + w]
                val l = pixels[idx - 1]
                val r = pixels[idx + 1]

                val nr = (redOf(c) * centerWeight - (redOf(u) + redOf(d) + redOf(l) + redOf(r)) * k).roundToInt().coerceIn(0, 255)
                val ng = (greenOf(c) * centerWeight - (greenOf(u) + greenOf(d) + greenOf(l) + greenOf(r)) * k).roundToInt().coerceIn(0, 255)
                val nb = (blueOf(c) * centerWeight - (blueOf(u) + blueOf(d) + blueOf(l) + blueOf(r)) * k).roundToInt().coerceIn(0, 255)
                out[idx] = packArgb(alphaOf(c), nr, ng, nb)
            }
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun applyAutoEnhance(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val histR = IntArray(256)
        val histG = IntArray(256)
        val histB = IntArray(256)
        for (p in pixels) {
            histR[redOf(p)]++
            histG[greenOf(p)]++
            histB[blueOf(p)]++
        }
        val total = pixels.size.coerceAtLeast(1)
        val lowCut = (total * 0.015).toInt()
        val highCut = (total * 0.985).toInt()

        fun findBounds(hist: IntArray): Pair<Int, Int> {
            var acc = 0
            var lo = 0
            var hi = 255
            for (i in 0..255) {
                acc += hist[i]
                if (acc >= lowCut) {
                    lo = i; break
                }
            }
            acc = 0
            for (i in 0..255) {
                acc += hist[i]
                if (acc >= highCut) {
                    hi = i; break
                }
            }
            if (hi <= lo + 8) {
                lo = 0; hi = 255
            }
            return lo to hi
        }

        val (rLo, rHi) = findBounds(histR)
        val (gLo, gHi) = findBounds(histG)
        val (bLo, bHi) = findBounds(histB)

        val lutR = IntArray(256) { v -> (((v - rLo) * 255f) / (rHi - rLo)).roundToInt().coerceIn(0, 255) }
        val lutG = IntArray(256) { v -> (((v - gLo) * 255f) / (gHi - gLo)).roundToInt().coerceIn(0, 255) }
        val lutB = IntArray(256) { v -> (((v - bLo) * 255f) / (bHi - bLo)).roundToInt().coerceIn(0, 255) }

        for (i in pixels.indices) {
            val p = pixels[i]
            // Blend 75% stretched + 25% original to avoid harsh clipping
            val nr = ((lutR[redOf(p)] * 3 + redOf(p)) / 4).coerceIn(0, 255)
            val ng = ((lutG[greenOf(p)] * 3 + greenOf(p)) / 4).coerceIn(0, 255)
            val nb = ((lutB[blueOf(p)] * 3 + blueOf(p)) / 4).coerceIn(0, 255)
            pixels[i] = packArgb(alphaOf(p), nr, ng, nb)
        }
        val stretched = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        stretched.setPixels(pixels, 0, w, 0, 0, w, h)
        val saturated = applySaturation(stretched, 1.12f)
        stretched.recycle()
        return saturated
    }

    // --- Filters ---

    private fun applySepia(src: Bitmap): Bitmap {
        val cm = ColorMatrix(
            floatArrayOf(
                0.393f, 0.769f, 0.189f, 0f, 0f,
                0.349f, 0.686f, 0.168f, 0f, 0f,
                0.272f, 0.534f, 0.131f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        return applyColorMatrix(src, cm)
    }

    private fun applyInvert(src: Bitmap): Bitmap {
        val cm = ColorMatrix(
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        return applyColorMatrix(src, cm)
    }

    /**
     * Fast separable 3-pass sliding-window box blur (approximates Gaussian blur smoothly in O(W*H)
     * with zero RenderScript dependency — works identically on every Android API 31+ device).
     */
    private fun applyFastBoxBlur(src: Bitmap, radius: Int): Bitmap {
        val r = radius.coerceIn(1, 48)
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3) return src
        val bufA = IntArray(w * h)
        val bufB = IntArray(w * h)
        src.getPixels(bufA, 0, w, 0, 0, w, h)

        val passRadius = max(1, (r * 0.65f).roundToInt())
        repeat(3) {
            boxBlurHorizontal(bufA, bufB, w, h, passRadius)
            boxBlurVertical(bufB, bufA, w, h, passRadius)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(bufA, 0, w, 0, 0, w, h)
        return out
    }

    private fun boxBlurHorizontal(src: IntArray, dst: IntArray, w: Int, h: Int, radius: Int) {
        val window = radius * 2 + 1
        val maxX = w - 1
        for (y in 0 until h) {
            val row = y * w
            var aSum = 0
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (dx in -radius..radius) {
                val p = src[row + dx.coerceIn(0, maxX)]
                aSum += alphaOf(p)
                rSum += redOf(p)
                gSum += greenOf(p)
                bSum += blueOf(p)
            }
            for (x in 0 until w) {
                dst[row + x] = packArgb(aSum / window, rSum / window, gSum / window, bSum / window)
                val outIdx = row + (x - radius).coerceIn(0, maxX)
                val inIdx = row + (x + radius + 1).coerceIn(0, maxX)
                val pOut = src[outIdx]
                val pIn = src[inIdx]
                aSum += alphaOf(pIn) - alphaOf(pOut)
                rSum += redOf(pIn) - redOf(pOut)
                gSum += greenOf(pIn) - greenOf(pOut)
                bSum += blueOf(pIn) - blueOf(pOut)
            }
        }
    }

    private fun boxBlurVertical(src: IntArray, dst: IntArray, w: Int, h: Int, radius: Int) {
        val window = radius * 2 + 1
        val maxY = h - 1
        for (x in 0 until w) {
            var aSum = 0
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (dy in -radius..radius) {
                val p = src[dy.coerceIn(0, maxY) * w + x]
                aSum += alphaOf(p)
                rSum += redOf(p)
                gSum += greenOf(p)
                bSum += blueOf(p)
            }
            for (y in 0 until h) {
                dst[y * w + x] = packArgb(aSum / window, rSum / window, gSum / window, bSum / window)
                val outY = (y - radius).coerceIn(0, maxY)
                val inY = (y + radius + 1).coerceIn(0, maxY)
                val pOut = src[outY * w + x]
                val pIn = src[inY * w + x]
                aSum += alphaOf(pIn) - alphaOf(pOut)
                rSum += redOf(pIn) - redOf(pOut)
                gSum += greenOf(pIn) - greenOf(pOut)
                bSum += blueOf(pIn) - blueOf(pOut)
            }
        }
    }

    private fun applyPixelate(src: Bitmap, blockSize: Int): Bitmap {
        val w = src.width
        val h = src.height
        val bs = blockSize.coerceIn(4, max(4, min(w, h) / 2))
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        var y = 0
        while (y < h) {
            val yEnd = min(y + bs, h)
            var x = 0
            while (x < w) {
                val xEnd = min(x + bs, w)
                var aSum = 0L; var rSum = 0L; var gSum = 0L; var bSum = 0L; var count = 0L
                for (py in y until yEnd) {
                    val row = py * w
                    for (px in x until xEnd) {
                        val p = pixels[row + px]
                        aSum += alphaOf(p); rSum += redOf(p); gSum += greenOf(p); bSum += blueOf(p)
                        count++
                    }
                }
                val avg = packArgb(
                    (aSum / count).toInt(),
                    (rSum / count).toInt(),
                    (gSum / count).toInt(),
                    (bSum / count).toInt()
                )
                for (py in y until yEnd) {
                    val row = py * w
                    for (px in x until xEnd) {
                        pixels[row + px] = avg
                    }
                }
                x += bs
            }
            y += bs
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun applyPosterize(src: Bitmap, levels: Int): Bitmap {
        val lv = levels.coerceIn(2, 16)
        val step = 255f / (lv - 1)
        val lut = IntArray(256) { v -> ((v / step).roundToInt() * step).roundToInt().coerceIn(0, 255) }
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val p = pixels[i]
            pixels[i] = packArgb(alphaOf(p), lut[redOf(p)], lut[greenOf(p)], lut[blueOf(p)])
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun applyVignette(src: Bitmap, strength: Float): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val cx = out.width * 0.5f
        val cy = out.height * 0.5f
        val radius = hypot(cx.toDouble(), cy.toDouble()).toFloat().coerceAtLeast(1f)
        val edgeAlpha = (strength.coerceIn(0.05f, 1f) * 230f).roundToInt()
        val shader = RadialGradient(
            cx, cy, radius,
            intArrayOf(0x00000000, 0x00000000, packArgb(edgeAlpha, 0, 0, 0)),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.shader = shader }
        canvas.drawRect(0f, 0f, out.width.toFloat(), out.height.toFloat(), paint)
        return out
    }

    private fun applySketchOrEdge(src: Bitmap, edgeOnly: Boolean): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val gray = IntArray(w * h) { i ->
            val p = pixels[i]
            (0.299f * redOf(p) + 0.587f * greenOf(p) + 0.114f * blueOf(p)).roundToInt()
        }
        val out = IntArray(w * h) { if (edgeOnly) 0xFF080A0E.toInt() else 0xFFF7F5F0.toInt() }

        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val tl = gray[row - w + x - 1]; val tc = gray[row - w + x]; val tr = gray[row - w + x + 1]
                val ml = gray[row + x - 1]; val mr = gray[row + x + 1]
                val bl = gray[row + w + x - 1]; val bc = gray[row + w + x]; val br = gray[row + w + x + 1]
                val gx = -tl + tr - 2 * ml + 2 * mr - bl + br
                val gy = -tl - 2 * tc - tr + bl + 2 * bc + br
                val mag = sqrt((gx * gx + gy * gy).toDouble()).roundToInt().coerceIn(0, 255)
                out[row + x] = if (edgeOnly) {
                    packArgb(255, mag, mag, mag)
                } else {
                    val v = (248 - (mag * 1.15f).roundToInt()).coerceIn(22, 248)
                    packArgb(255, v, (v * 0.99f).roundToInt(), (v * 0.96f).roundToInt())
                }
            }
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, w, 0, 0, w, h)
        return bmp
    }

    // --- Privacy & Focus Regions ---

    private fun applyBlurRegion(src: Bitmap, op: ImageEditOp.BlurRegion): Bitmap? {
        val rect = computeCropRect(src.width, src.height, op.box, null, op.boxIsYMinFirst) ?: return null
        val sub = Bitmap.createBitmap(src, rect.left, rect.top, rect.width, rect.height)
        val blurred = applyFastBoxBlur(sub, op.radius)
        sub.recycle()
        val canvas = Canvas(src)
        canvas.drawBitmap(blurred, rect.left.toFloat(), rect.top.toFloat(), null)
        blurred.recycle()
        return src
    }

    private fun applyPixelateRegion(src: Bitmap, op: ImageEditOp.PixelateRegion): Bitmap? {
        val rect = computeCropRect(src.width, src.height, op.box, null, op.boxIsYMinFirst) ?: return null
        val sub = Bitmap.createBitmap(src, rect.left, rect.top, rect.width, rect.height)
        val pix = applyPixelate(sub, op.blockSize)
        sub.recycle()
        val canvas = Canvas(src)
        canvas.drawBitmap(pix, rect.left.toFloat(), rect.top.toFloat(), null)
        pix.recycle()
        return src
    }

    private fun applyRedactRegion(src: Bitmap, op: ImageEditOp.RedactRegion, themePrimaryArgb: Int): Bitmap? {
        val rect = computeCropRect(src.width, src.height, op.box, null, op.boxIsYMinFirst) ?: return null
        val canvas = Canvas(src)
        val r = RectF(rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat())
        val fillColor = parseColorArgb(op.color, 0xFF080B12.toInt())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        val cr = min(r.width(), r.height()) * 0.10f
        canvas.drawRoundRect(r, cr, cr, paint)

        if (op.label.isNotBlank()) {
            val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                textSize = (min(r.height() * 0.45f, 32f)).coerceIn(11f, 34f)
                color = if (isDarkColor(fillColor)) 0xFFF8FAFC.toInt() else 0xFF0F172A.toInt()
            }
            val ellip = TextUtils.ellipsize(op.label, tp, (r.width() - 12f).coerceAtLeast(16f), TextUtils.TruncateAt.END).toString()
            val tw = tp.measureText(ellip)
            val fm = tp.fontMetrics
            val baseline = r.centerY() - (fm.descent + fm.ascent) * 0.5f
            canvas.drawText(ellip, r.centerX() - tw * 0.5f, baseline, tp)
        }
        return src
    }

    private fun applySpotlightRegion(src: Bitmap, op: ImageEditOp.SpotlightRegion, themePrimaryArgb: Int): Bitmap? {
        val rect = computeCropRect(src.width, src.height, op.box, null, op.boxIsYMinFirst) ?: return null
        val overlay = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val ovCanvas = Canvas(overlay)
        ovCanvas.drawColor(packArgb((op.opacity * 255f).roundToInt().coerceIn(30, 235), 4, 7, 12))

        val focusRect = RectF(rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat())
        val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        val cr = min(focusRect.width(), focusRect.height()) * 0.12f
        if (op.oval) {
            ovCanvas.drawOval(focusRect, clearPaint)
        } else {
            ovCanvas.drawRoundRect(focusRect, cr, cr, clearPaint)
        }

        val canvas = Canvas(src)
        canvas.drawBitmap(overlay, 0f, 0f, null)
        overlay.recycle()

        val ringColor = parseColorArgb(op.borderColor, themePrimaryArgb)
        val strokePx = (min(src.width, src.height) * 0.006f).coerceIn(3f, 9f)
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            color = withAlpha(ringColor, 240)
        }
        if (op.oval) {
            canvas.drawOval(focusRect, ringPaint)
        } else {
            canvas.drawRoundRect(focusRect, cr, cr, ringPaint)
        }
        return src
    }

    // --- Caption Banner ---

    private fun applyCaption(src: Bitmap, op: ImageEditOp.Caption, themePrimaryArgb: Int): Bitmap {
        val w = src.width
        val h = src.height
        val scale = (min(w, h) / 600f).coerceIn(0.65f, 2.2f)
        val padH = (20f * scale).roundToInt()
        val padV = (14f * scale).roundToInt()
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            textSize = (op.fontSize * scale).coerceIn(14f, 72f)
            color = parseColorArgb(op.textColor, 0xFFF8FAFC.toInt())
        }
        val availW = (w - padH * 2).coerceAtLeast(64)
        val layout = StaticLayout.Builder.obtain(op.text, 0, op.text.length, textPaint, availW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(2f * scale, 1.1f)
            .setIncludePad(false)
            .build()

        val bannerH = (layout.height + padV * 2).coerceAtMost((h * 0.40f).roundToInt())
        val topY = if (op.position == "top") 0f else (h - bannerH).toFloat()
        val canvas = Canvas(src)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = parseColorArgb(op.bgColor, 0xD9080C14.toInt())
        }
        canvas.drawRect(0f, topY, w.toFloat(), topY + bannerH, bgPaint)

        // Subtle Stark accent rule
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = withAlpha(themePrimaryArgb, 185)
        }
        val lineY = if (op.position == "top") topY + bannerH - max(2f, 2f * scale) else topY
        canvas.drawRect(0f, lineY, w.toFloat(), lineY + max(2f, 2f * scale), accentPaint)

        canvas.save()
        canvas.translate(padH.toFloat(), topY + padV.toFloat())
        layout.draw(canvas)
        canvas.restore()
        return src
    }

    // --- Vector Drawing & TextBoxes ---

    private fun applyDrawShapes(
        src: Bitmap,
        shapes: List<NormalizedCanvasShape>,
        themePrimaryArgb: Int
    ): Bitmap {
        val canvas = Canvas(src)
        val w = src.width.toFloat()
        val h = src.height.toFloat()
        val unitScale = (min(w, h) / 420f).coerceIn(0.65f, 3.0f)

        for (shape in shapes) {
            val primary = parseColorArgb(shape.color, themePrimaryArgb)
            val highlight = mixColor(primary, 255, 255, 255, 0.56f)
            val strokePx = (shape.strokeWidth * unitScale).coerceIn(2f, 96f)
            val dashEffect = if (shape.dashed) {
                DashPathEffect(floatArrayOf(strokePx * 3.0f, strokePx * 2.0f), 0f)
            } else null

            when (shape.type) {
                "freehand" -> {
                    val pts = shape.points
                    if (pts.size < 2) continue
                    val path = Path()
                    path.moveTo(pts[0].first * w, pts[0].second * h)
                    if (shape.smooth && pts.size >= 3) {
                        for (i in 1 until pts.size - 1) {
                            val cx = pts[i].first * w
                            val cy = pts[i].second * h
                            val mx = (cx + pts[i + 1].first * w) * 0.5f
                            val my = (cy + pts[i + 1].second * h) * 0.5f
                            path.quadTo(cx, cy, mx, my)
                        }
                        path.lineTo(pts.last().first * w, pts.last().second * h)
                    } else {
                        for (i in 1 until pts.size) {
                            path.lineTo(pts[i].first * w, pts[i].second * h)
                        }
                    }
                    if (shape.closed) path.close()
                    if (shape.fill) {
                        val fp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            style = Paint.Style.FILL
                            color = withAlpha(primary, if (shape.brush == DrawBrush.HIGHLIGHTER) 64 else 48)
                        }
                        canvas.drawPath(path, fp)
                    }
                    strokeCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, dashEffect)
                    if (shape.label.isNotBlank()) {
                        val bounds = RectF()
                        path.computeBounds(bounds, true)
                        drawLabelChip(canvas, w, h, bounds, shape.label, primary, highlight, unitScale)
                    }
                }

                "line" -> {
                    val sx = shape.x1 * w; val sy = shape.y1 * h
                    val ex = shape.x2 * w; val ey = shape.y2 * h
                    val path = Path().apply { moveTo(sx, sy); lineTo(ex, ey) }
                    strokeCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, dashEffect)
                    if (shape.label.isNotBlank()) {
                        val mx = (sx + ex) * 0.5f; val my = (sy + ey) * 0.5f
                        drawLabelChip(canvas, w, h, RectF(mx - 4f, my - 4f, mx + 4f, my + 4f), shape.label, primary, highlight, unitScale)
                    }
                }

                "arrow" -> {
                    val sx = shape.x1 * w; val sy = shape.y1 * h
                    val ex = shape.x2 * w; val ey = shape.y2 * h
                    val dx = ex - sx; val dy = ey - sy
                    val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
                    val mx = (sx + ex) * 0.5f; val my = (sy + ey) * 0.5f
                    val ctrlX = mx + (-dy / dist) * (shape.curve * dist)
                    val ctrlY = my + (dx / dist) * (shape.curve * dist)

                    val path = Path().apply {
                        moveTo(sx, sy)
                        if (abs(shape.curve) > 0.001f) quadTo(ctrlX, ctrlY, ex, ey) else lineTo(ex, ey)
                    }
                    strokeCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, dashEffect)

                    val tanX = if (abs(shape.curve) > 0.001f) ex - ctrlX else dx
                    val tanY = if (abs(shape.curve) > 0.001f) ey - ctrlY else dy
                    val angle = atan2(tanY.toDouble(), tanX.toDouble())
                    val headLen = max(14f * unitScale, strokePx * 2.8f).coerceAtMost(48f * unitScale)
                    val spread = 0.48
                    val head = Path().apply {
                        moveTo(ex, ey)
                        lineTo(ex - headLen * cos(angle - spread).toFloat(), ey - headLen * sin(angle - spread).toFloat())
                        lineTo(ex - headLen * cos(angle + spread).toFloat(), ey - headLen * sin(angle + spread).toFloat())
                        close()
                    }
                    val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.FILL
                        color = withAlpha(primary, if (shape.brush == DrawBrush.HIGHLIGHTER) 128 else 242)
                    }
                    canvas.drawPath(head, headPaint)

                    if (shape.label.isNotBlank()) {
                        val lx = if (abs(shape.curve) > 0.001f) (mx + ctrlX) * 0.5f else mx
                        val ly = if (abs(shape.curve) > 0.001f) (my + ctrlY) * 0.5f else my
                        drawLabelChip(canvas, w, h, RectF(lx - 4f, ly - 4f, lx + 4f, ly + 4f), shape.label, primary, highlight, unitScale)
                    }
                }

                "rect", "rounded_rect" -> {
                    val left = min(shape.x1, shape.x2) * w
                    val right = max(shape.x1, shape.x2) * w
                    val top = min(shape.y1, shape.y2) * h
                    val bottom = max(shape.y1, shape.y2) * h
                    if (right - left < 2f || bottom - top < 2f) continue
                    val rect = RectF(left, top, right, bottom)
                    val cr = min(shape.cornerRadius * unitScale, min(rect.width(), rect.height()) * 0.45f)
                    val path = Path().apply { addRoundRect(rect, cr, cr, Path.Direction.CW) }
                    if (shape.fill || shape.brush == DrawBrush.HIGHLIGHTER) {
                        val fp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            style = Paint.Style.FILL
                            color = withAlpha(primary, if (shape.brush == DrawBrush.HIGHLIGHTER) 96 else 48)
                        }
                        canvas.drawRoundRect(rect, cr, cr, fp)
                    }
                    if (shape.brush != DrawBrush.HIGHLIGHTER || !shape.fill) {
                        strokeCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, dashEffect)
                    }
                    if (shape.label.isNotBlank()) {
                        drawLabelChip(canvas, w, h, rect, shape.label, primary, highlight, unitScale)
                    }
                }

                "circle", "ellipse" -> {
                    val cx = shape.x1 * w
                    val cy = shape.y1 * h
                    val rxPx = if (shape.type == "circle") {
                        (shape.rx * min(w, h)).coerceAtLeast(8f * unitScale)
                    } else {
                        (shape.rx * w).coerceAtLeast(8f * unitScale)
                    }
                    val ryPx = if (shape.type == "circle" && abs(shape.rx - shape.ry) < 0.001f) {
                        rxPx
                    } else {
                        (shape.ry * h).coerceAtLeast(8f * unitScale)
                    }
                    val oval = RectF(cx - rxPx, cy - ryPx, cx + rxPx, cy + ryPx)
                    val path = Path().apply { addOval(oval, Path.Direction.CW) }
                    if (shape.fill) {
                        val fp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            style = Paint.Style.FILL
                            color = withAlpha(primary, if (shape.brush == DrawBrush.HIGHLIGHTER) 72 else 44)
                        }
                        canvas.drawOval(oval, fp)
                    }
                    strokeCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, dashEffect)
                    if (shape.label.isNotBlank()) {
                        drawLabelChip(canvas, w, h, oval, shape.label, primary, highlight, unitScale)
                    }
                }

                "svg_path" -> {
                    if (shape.svgPath.isBlank()) continue
                    val path = SvgPathHelper.buildAndroidPath(shape.svgPath, w, h)
                    if (shape.fill) {
                        val fp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            style = Paint.Style.FILL
                            color = withAlpha(primary, 52)
                        }
                        canvas.drawPath(path, fp)
                    }
                    strokeCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, dashEffect)
                }

                "text" -> {
                    drawTextAnnotation(canvas, w, h, shape, primary, highlight, unitScale)
                }

                "textbox" -> {
                    drawTextBoxAnnotation(canvas, w, h, shape, primary, highlight, unitScale)
                }
            }
        }
        return src
    }

    private fun strokeCanvasPath(
        canvas: Canvas,
        path: Path,
        brush: DrawBrush,
        strokePx: Float,
        primary: Int,
        highlight: Int,
        unitScale: Float,
        dashEffect: DashPathEffect?
    ) {
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            pathEffect = dashEffect
        }
        when (brush) {
            DrawBrush.MARKER -> {
                val shadow = Paint(strokePaint).apply {
                    strokeWidth = strokePx * 1.24f
                    color = packArgb(64, 4, 6, 10)
                }
                canvas.save()
                canvas.translate(0f, 1.5f * unitScale)
                canvas.drawPath(path, shadow)
                canvas.restore()

                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(primary, 232)
                canvas.drawPath(path, strokePaint)
                if (strokePx >= 3.5f * unitScale) {
                    strokePaint.strokeWidth = strokePx * 0.32f
                    strokePaint.color = withAlpha(highlight, 92)
                    canvas.drawPath(path, strokePaint)
                }
            }

            DrawBrush.HIGHLIGHTER -> {
                strokePaint.strokeCap = Paint.Cap.SQUARE
                strokePaint.strokeJoin = Paint.Join.MITER
                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(primary, 98)
                canvas.drawPath(path, strokePaint)

                strokePaint.strokeWidth = strokePx * 0.52f
                strokePaint.color = withAlpha(highlight, 42)
                canvas.drawPath(path, strokePaint)
            }

            DrawBrush.PEN -> {
                val outline = Paint(strokePaint).apply {
                    strokeWidth = strokePx + 2f * unitScale
                    color = packArgb(118, 6, 8, 12)
                }
                canvas.drawPath(path, outline)
                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(primary, 248)
                canvas.drawPath(path, strokePaint)
            }

            DrawBrush.NEON -> {
                val glow = Paint(strokePaint).apply {
                    maskFilter = BlurMaskFilter((strokePx * 0.9f).coerceIn(2f, 24f), BlurMaskFilter.Blur.NORMAL)
                    strokeWidth = strokePx * 2.6f
                    color = withAlpha(primary, 96)
                }
                canvas.drawPath(path, glow)

                strokePaint.strokeWidth = strokePx * 1.65f
                strokePaint.color = withAlpha(primary, 128)
                canvas.drawPath(path, strokePaint)

                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(primary, 248)
                canvas.drawPath(path, strokePaint)

                strokePaint.strokeWidth = (strokePx * 0.4f).coerceAtLeast(1.5f)
                strokePaint.color = withAlpha(highlight, 224)
                canvas.drawPath(path, strokePaint)
            }
        }
    }

    private fun drawTextAnnotation(
        canvas: Canvas,
        w: Float,
        h: Float,
        shape: NormalizedCanvasShape,
        primary: Int,
        highlight: Int,
        unitScale: Float
    ) {
        val text = shape.text.trim()
        if (text.isEmpty()) return
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            textSize = (shape.fontSize * unitScale * 0.72f).coerceIn(13f, 72f)
        }
        val maxW = (w - 32f * unitScale).coerceAtLeast(64f)
        val ellip = TextUtils.ellipsize(text, tp, maxW, TextUtils.TruncateAt.END).toString()
        val textW = tp.measureText(ellip)
        val fm = tp.fontMetrics
        val textH = fm.descent - fm.ascent
        val cx = shape.x1 * w
        val cy = shape.y1 * h

        if (shape.badge) {
            val padH = 11f * unitScale
            val padV = 6f * unitScale
            val pillW = (textW + padH * 2f).coerceAtMost(w - 16f * unitScale)
            val pillH = max(26f * unitScale, textH + padV * 2f)
            val left = (cx - pillW * 0.5f).coerceIn(8f * unitScale, (w - pillW - 8f * unitScale).coerceAtLeast(8f * unitScale))
            val top = (cy - pillH * 0.5f).coerceIn(8f * unitScale, (h - pillH - 8f * unitScale).coerceAtLeast(8f * unitScale))
            val rect = RectF(left, top, left + pillW, top + pillH)
            val rad = pillH * 0.5f

            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = packArgb(228, 8, 11, 16)
            }
            val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.4f * unitScale
                color = withAlpha(primary, 215)
            }
            canvas.drawRoundRect(rect, rad, rad, bg)
            canvas.drawRoundRect(rect, rad, rad, border)

            tp.color = 0xFFF8FAFC.toInt()
            val baseline = rect.centerY() - (fm.descent + fm.ascent) * 0.5f
            canvas.drawText(ellip, rect.left + padH, baseline, tp)
        } else {
            val drawX = (cx - textW * 0.5f).coerceIn(8f, (w - textW - 8f).coerceAtLeast(8f))
            val baseline = (cy - (fm.descent + fm.ascent) * 0.5f).coerceIn(textH, h - 8f)
            val darkInk = isDarkColor(primary)
            val halo = TextPaint(tp).apply {
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeWidth = 3.5f * unitScale
                color = if (darkInk) packArgb(225, 255, 255, 255) else packArgb(215, 6, 8, 12)
            }
            canvas.drawText(ellip, drawX, baseline, halo)
            tp.color = if (darkInk) primary else highlight
            canvas.drawText(ellip, drawX, baseline, tp)
        }
    }

    private fun drawTextBoxAnnotation(
        canvas: Canvas,
        w: Float,
        h: Float,
        shape: NormalizedCanvasShape,
        primary: Int,
        highlight: Int,
        unitScale: Float
    ) {
        val boxStyle = shape.boxStyle
        val margin = 8f * unitScale
        val maxBoxW = (w - margin * 2f).coerceAtLeast(80f)
        val minBoxW = min(100f * unitScale, maxBoxW)
        val widthFrac = if (shape.x2 > shape.x1) (shape.x2 - shape.x1) else 0.44f
        val boxW = (widthFrac * w).coerceIn(minBoxW, maxBoxW)

        val padH = if (boxStyle == TextBoxStyle.TRANSPARENT) 6f * unitScale else 11f * unitScale
        val padV = if (boxStyle == TextBoxStyle.TRANSPARENT) 4f * unitScale else 9f * unitScale
        val contentW = (boxW - padH * 2f).roundToInt().coerceAtLeast(48)

        val alignment = when (shape.textAlign.lowercase()) {
            "center" -> Layout.Alignment.ALIGN_CENTER
            "right" -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_NORMAL
        }
        val bodySizePx = (shape.fontSize * unitScale * 0.72f).coerceIn(12f, 56f)
        val headerSizePx = (bodySizePx * 0.88f).coerceIn(11f, 44f)

        val darkAccent = isDarkColor(primary)
        val bodyColor: Int
        val headerColor: Int
        var useHalo = false
        var haloColor = packArgb(210, 6, 8, 12)

        when (boxStyle) {
            TextBoxStyle.GLASS -> {
                bodyColor = 0xFFF4F7FB.toInt()
                headerColor = highlight
            }
            TextBoxStyle.PAPER -> {
                bodyColor = if (darkAccent) primary else 0xFF0F172A.toInt()
                headerColor = if (darkAccent) primary else 0xFF1E3A8A.toInt()
            }
            TextBoxStyle.STICKY -> {
                bodyColor = 0xFF1F2937.toInt()
                headerColor = if (darkAccent) primary else 0xFF92400E.toInt()
            }
            TextBoxStyle.TRANSPARENT -> {
                useHalo = true
                bodyColor = if (darkAccent) primary else highlight
                headerColor = bodyColor
                haloColor = if (darkAccent) packArgb(228, 255, 255, 255) else packArgb(215, 6, 8, 12)
            }
            TextBoxStyle.OUTLINE -> {
                useHalo = true
                bodyColor = if (darkAccent) primary else 0xFFF4F7FB.toInt()
                headerColor = if (darkAccent) primary else highlight
                haloColor = if (darkAccent) packArgb(210, 255, 255, 255) else packArgb(180, 6, 8, 12)
            }
        }

        val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            textSize = headerSizePx
            color = headerColor
        }
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            textSize = bodySizePx
            color = bodyColor
        }

        val headerLayout = if (shape.title.isNotBlank()) {
            StaticLayout.Builder.obtain(shape.title, 0, shape.title.length, headerPaint, contentW)
                .setAlignment(alignment)
                .setLineSpacing(1.5f * unitScale, 1.08f)
                .setIncludePad(false)
                .build()
        } else null
        val bodyLayout = if (shape.text.isNotBlank()) {
            StaticLayout.Builder.obtain(shape.text, 0, shape.text.length, bodyPaint, contentW)
                .setAlignment(alignment)
                .setLineSpacing(2f * unitScale, 1.12f)
                .setIncludePad(false)
                .build()
        } else null

        val divGap = if (headerLayout != null && bodyLayout != null) 7f * unitScale else 0f
        val contentH = padV * 2f + (headerLayout?.height?.toFloat() ?: 0f) + divGap + (bodyLayout?.height?.toFloat() ?: 0f)
        val explicitH = if (shape.y2 > shape.y1) (shape.y2 - shape.y1) * h else 0f
        val boxH = max(contentH, explicitH)

        val left = (shape.x1 * w).coerceIn(margin, (w - boxW - margin).coerceAtLeast(margin))
        val top = (shape.y1 * h).coerceIn(margin, (h - boxH - margin).coerceAtLeast(margin))
        val rect = RectF(left, top, left + boxW, top + boxH)
        val rad = min(shape.cornerRadius * unitScale, min(boxW, boxH) * 0.42f)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        when (boxStyle) {
            TextBoxStyle.GLASS -> {
                bgPaint.color = packArgb(226, 8, 12, 20)
                canvas.drawRoundRect(rect, rad, rad, bgPaint)
                borderPaint.strokeWidth = 1.4f * unitScale
                borderPaint.color = withAlpha(primary, 210)
                canvas.drawRoundRect(rect, rad, rad, borderPaint)
            }
            TextBoxStyle.PAPER -> {
                bgPaint.color = packArgb(244, 255, 255, 255)
                canvas.drawRoundRect(rect, rad, rad, bgPaint)
                borderPaint.strokeWidth = 1.2f * unitScale
                borderPaint.color = packArgb(230, 0xCB, 0xD5, 0xE1)
                canvas.drawRoundRect(rect, rad, rad, borderPaint)
            }
            TextBoxStyle.STICKY -> {
                bgPaint.color = packArgb(242, 0xFE, 0xF3, 0xC7)
                canvas.drawRoundRect(rect, rad, rad, bgPaint)
                borderPaint.strokeWidth = 1.3f * unitScale
                borderPaint.color = packArgb(228, 0xF5, 0x9E, 0x0B)
                canvas.drawRoundRect(rect, rad, rad, borderPaint)
            }
            TextBoxStyle.TRANSPARENT -> Unit
            TextBoxStyle.OUTLINE -> {
                bgPaint.color = packArgb(38, 8, 12, 20)
                canvas.drawRoundRect(rect, rad, rad, bgPaint)
                borderPaint.strokeWidth = 1.6f * unitScale
                borderPaint.color = withAlpha(primary, 235)
                canvas.drawRoundRect(rect, rad, rad, borderPaint)
            }
        }

        val textLeft = rect.left + padH
        var cursorY = rect.top + padV
        if (headerLayout != null) {
            if (useHalo) {
                val hp = TextPaint(headerPaint).apply {
                    style = Paint.Style.STROKE
                    strokeJoin = Paint.Join.ROUND
                    strokeWidth = 3f * unitScale
                    color = haloColor
                }
                val hLay = StaticLayout.Builder.obtain(shape.title, 0, shape.title.length, hp, contentW)
                    .setAlignment(alignment).setLineSpacing(1.5f * unitScale, 1.08f).setIncludePad(false).build()
                canvas.save(); canvas.translate(textLeft, cursorY); hLay.draw(canvas); canvas.restore()
            }
            canvas.save(); canvas.translate(textLeft, cursorY); headerLayout.draw(canvas); canvas.restore()
            cursorY += headerLayout.height + divGap
        }
        if (bodyLayout != null) {
            if (useHalo) {
                val bp = TextPaint(bodyPaint).apply {
                    style = Paint.Style.STROKE
                    strokeJoin = Paint.Join.ROUND
                    strokeWidth = 3f * unitScale
                    color = haloColor
                }
                val bLay = StaticLayout.Builder.obtain(shape.text, 0, shape.text.length, bp, contentW)
                    .setAlignment(alignment).setLineSpacing(2f * unitScale, 1.12f).setIncludePad(false).build()
                canvas.save(); canvas.translate(textLeft, cursorY); bLay.draw(canvas); canvas.restore()
            }
            canvas.save(); canvas.translate(textLeft, cursorY); bodyLayout.draw(canvas); canvas.restore()
        }
    }

    private fun drawLabelChip(
        canvas: Canvas,
        w: Float,
        h: Float,
        anchor: RectF,
        label: String,
        primary: Int,
        highlight: Int,
        unitScale: Float
    ) {
        val txt = label.trim().take(48)
        if (txt.isEmpty()) return
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            textSize = (13f * unitScale).coerceIn(12f, 32f)
            color = 0xFFF8FAFC.toInt()
        }
        val tw = tp.measureText(txt)
        val padH = 10f * unitScale
        val chipW = (tw + padH * 2f).coerceAtMost(w - 16f)
        val chipH = (26f * unitScale).coerceIn(22f, 52f)
        val top = if (anchor.top - chipH - 6f * unitScale >= 6f) {
            anchor.top - chipH - 6f * unitScale
        } else {
            (anchor.bottom + 6f * unitScale).coerceAtMost(h - chipH - 6f)
        }
        val left = (anchor.centerX() - chipW * 0.5f).coerceIn(8f, (w - chipW - 8f).coerceAtLeast(8f))
        val rect = RectF(left, top, left + chipW, top + chipH)
        val rad = chipH * 0.5f

        canvas.drawRoundRect(rect, rad, rad, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL; color = packArgb(224, 8, 10, 14)
        })
        canvas.drawRoundRect(rect, rad, rad, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1.2f * unitScale; color = withAlpha(primary, 200)
        })
        val fm = tp.fontMetrics
        val baseline = rect.centerY() - (fm.descent + fm.ascent) * 0.5f
        val ellip = TextUtils.ellipsize(txt, tp, (chipW - padH * 2f).coerceAtLeast(16f), TextUtils.TruncateAt.END).toString()
        canvas.drawText(ellip, rect.left + padH, baseline, tp)
    }
}
