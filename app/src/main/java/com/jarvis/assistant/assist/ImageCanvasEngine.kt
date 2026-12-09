package com.jarvis.assistant.assist

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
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
 * Normalized 0..1 vector drawing shape for painting onto an image canvas bitmap (v6.0.0 Drawing Studio).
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
    val svgPath: String = "",
    val id: String = "",
    val opacity: Float = 1f,
    val rotation: Float = 0f,
    val fillGradientStart: String = "",
    val fillGradientEnd: String = "",
    val gradientType: String = "linear",
    val shadow: Boolean = false,
    val arrowHead: String = "single",
    val tailX: Float = Float.NaN,
    val tailY: Float = Float.NaN,
    val tailStyle: String = "speech",
    val sides: Int = 5,
    val innerRadiusRatio: Float = 0.45f,
    val bracketStyle: String = "curly",
    val bracketSide: String = "auto",
    val icon: String = "",
    val group: String = ""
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
    data class AiPaint(val prompt: String) : ImageEditOp("ai_paint")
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
    const val MAX_VISION_DIMENSION = 1024
    const val VISION_JPEG_QUALITY = 74
    const val MAX_OPERATIONS_PER_BATCH = 96
    const val MAX_DRAW_SHAPES_PER_OP = 96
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
        "callout", "speech_bubble", "thought_bubble",
        "polygon", "star",
        "bracket", "brace", "curly_brace",
        "badge_icon", "stamp", "icon_badge",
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

            "ai_paint", "generative_edit", "inpaint", "restyle_image" -> {
                val p = firstMultilineStr(obj, "prompt", "instruction", "description", "text").take(800)
                if (p.isBlank()) null else ImageEditOp.AiPaint(p)
            }

            "draw", "annotate", "paint" -> {
                val opBrush = DrawBrush.fromWire(firstStr(obj, "brush", "tool"), defaultBrush)
                val shapes = mutableListOf<NormalizedCanvasShape>()
                val usedIds = mutableSetOf<String>()
                val shapesArr = obj.optJSONArray("shapes") ?: obj.optJSONArray("elements") ?: obj.optJSONArray("items")
                if (shapesArr != null) {
                    for (i in 0 until shapesArr.length()) {
                        if (shapes.size >= MAX_DRAW_SHAPES_PER_OP) break
                        shapesArr.optJSONObject(i)?.let { sObj ->
                            normalizeShape(sObj, opBrush, usedIds)?.let { shapes.add(it) }
                        }
                    }
                } else {
                    val nested = obj.optJSONObject("shape") ?: obj
                    normalizeShape(nested, opBrush, usedIds)?.let { shapes.add(it) }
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
     * Pure-JVM normalizer for a vector shape painted onto an image canvas (v6.0.0 Drawing Studio).
     */
    fun normalizeShape(
        obj: JSONObject,
        defaultBrush: DrawBrush = DrawBrush.MARKER,
        existingIds: MutableSet<String>? = null
    ): NormalizedCanvasShape? {
        val rawType = firstStr(obj, "shape", "type", "kind", "op")
            .lowercase()
            .replace('-', '_')
            .replace(' ', '_')
        val explicitSvg = firstStr(obj, "svg_path", "svgPath", "d")
        val pts = parsePointsList(obj)

        val canonicalType = when (rawType) {
            "freehand", "polyline", "stroke", "scribble", "curve" -> "freehand"
            "polygon", "poly", "triangle", "hexagon", "pentagon", "diamond" -> "polygon"
            "star", "sparkle" -> "star"
            "line", "segment", "underline", "highlighter" -> "line"
            "arrow", "pointer", "vector" -> "arrow"
            "rounded_rect", "round_rect", "rounded_rectangle" -> "rounded_rect"
            "rect", "rectangle", "box", "frame", "square" -> "rect"
            "ellipse", "oval" -> "ellipse"
            "circle", "ring", "dot" -> "circle"
            "callout", "speech_bubble", "thought_bubble", "bubble" -> "callout"
            "bracket", "brace", "curly_brace", "square_bracket" -> "bracket"
            "badge_icon", "stamp", "icon_badge", "icon" -> "badge_icon"
            "textbox", "text_box", "note", "sticky", "sticky_note", "callout_box" -> "textbox"
            "text", "label", "badge" -> "text"
            "svg_path", "svgpath", "svg" -> "svg_path"
            "draw", "annotate", "" -> when {
                explicitSvg.isNotBlank() -> "svg_path"
                firstStr(obj, "icon", "stamp").isNotBlank() -> "badge_icon"
                pts.size >= 2 -> "freehand"
                obj.has("tx") || obj.has("tail_x") || obj.has("tail") -> "callout"
                firstMultilineStr(obj, "text", "content").isNotBlank() && (
                    firstStr(obj, "box_style", "boxStyle", "style").isNotBlank() ||
                        obj.has("title") || obj.has("width") || obj.has("w")
                    ) -> "textbox"
                firstStr(obj, "text", "label").isNotBlank() -> "text"
                else -> return null
            }
            else -> return null
        }

        val brushStr = if (canonicalType in setOf("textbox", "callout", "bracket")) firstStr(obj, "brush", "tool")
        else firstStr(obj, "brush", "tool", "style")
        val brush = when {
            brushStr.isNotBlank() -> DrawBrush.fromWire(brushStr, defaultBrush)
            rawType == "highlighter" -> DrawBrush.HIGHLIGHTER
            else -> defaultBrush
        }
        val color = firstStr(obj, "color", "stroke", "accent_color").ifBlank { "amber" }
        val strokeWidth = (optDouble(obj, "stroke_width", "strokeWidth", "thickness", "line_width")
            ?: brush.defaultStrokeDp.toDouble()).toFloat().coerceIn(1f, 56f)
        val fill = obj.optBoolean("fill", canonicalType == "badge_icon")
        val dashed = obj.optBoolean("dashed", false)
        val smooth = obj.optBoolean("smooth", canonicalType == "freehand")
        val closed = obj.optBoolean("closed", canonicalType in setOf("polygon", "star"))
        val badge = obj.optBoolean("badge", true)
        val defaultCorner = when (canonicalType) {
            "rounded_rect" -> 18.0
            "textbox", "callout" -> 14.0
            else -> 0.0
        }
        val cornerRadius = (optDouble(obj, "corner_radius", "cornerRadius", "radius_px") ?: defaultCorner)
            .toFloat().coerceIn(0f, 80f)
        val rawCurve = optDouble(obj, "curve", "bend") ?: 0.0
        val curve = (if (abs(rawCurve) > 1.5) rawCurve / 1000.0 else rawCurve).toFloat().coerceIn(-0.8f, 0.8f)
        val fontSize = (optDouble(obj, "font_size", "text_size", "text_size_sp", "size")
            ?: if (canonicalType in setOf("textbox", "callout")) 20.0 else 24.0).toFloat().coerceIn(10f, 72f)
        val label = firstStr(obj, "label", "caption")

        // Phase 3 shared styling
        val rawOpacity = optDouble(obj, "opacity", "alpha") ?: 1.0
        val opacity = (if (rawOpacity > 1.0) rawOpacity / 100.0 else rawOpacity).toFloat().coerceIn(0.05f, 1f)
        val rotation = (optDouble(obj, "rotation", "angle", "rotate") ?: 0.0).toFloat()
        val (gradStart, gradEnd, gradType) = DrawingStudioHelper.parseFillGradient(obj)
        val shadow = obj.optBoolean("shadow", false)
        val arrowHead = DrawingStudioHelper.normalizeArrowHead(firstStr(obj, "arrow_head", "arrowHead", "head_style"))

        val rawId = firstStr(obj, "id", "shape_id", "shapeId", "name")
        val rawGroup = ShapeIdGenerator.sanitizeId(firstStr(obj, "group", "group_id", "groupId"))
        val idSet = existingIds ?: mutableSetOf()
        fun resolveId(txt: String = "", ttl: String = ""): String = ShapeIdGenerator.ensureSemanticId(
            rawId = rawId,
            type = canonicalType,
            label = label,
            text = txt,
            title = ttl,
            existingIds = idSet
        )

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
        val innerRRaw = optDouble(obj, "inner_radius", "innerRadius")
        val fromPair = optPointPair(obj, "from") ?: optPointPair(obj, "start")
        val toPair = optPointPair(obj, "to") ?: optPointPair(obj, "end")
        val tailPair = optPointPair(obj, "tail") ?: optPointPair(obj, "pointer")
        val txRaw = optDouble(obj, "tx", "tail_x", "tailX") ?: tailPair?.first
        val tyRaw = optDouble(obj, "ty", "tail_y", "tailY") ?: tailPair?.second

        val geomCandidates = listOfNotNull(
            x1Raw, y1Raw, x2Raw, y2Raw, xRaw, yRaw, wRaw, hRaw, rRaw, rxRaw, ryRaw, innerRRaw,
            fromPair?.first, fromPair?.second, toPair?.first, toPair?.second, txRaw, tyRaw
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

        val parsedShape: NormalizedCanvasShape? = when (canonicalType) {
            "freehand" -> {
                if (pts.size < 2) return null
                NormalizedCanvasShape(
                    type = "freehand",
                    id = resolveId(),
                    points = pts,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = brush,
                    fill = fill,
                    dashed = dashed,
                    smooth = smooth,
                    closed = closed,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow
                )
            }

            "polygon", "star" -> {
                val defaultSides = when (rawType) {
                    "triangle" -> 3
                    "diamond" -> 4
                    "pentagon" -> 5
                    "hexagon" -> 6
                    else -> if (canonicalType == "star") 5 else 6
                }
                val sides = (optDouble(obj, "sides", "vertices", "points_count", "n") ?: defaultSides.toDouble())
                    .roundToInt().coerceIn(3, 24)
                val cx = when {
                    normBox != null -> (normBox[0] + normBox[2]) * 0.5f
                    xRaw != null -> norm(xRaw)
                    x1Raw != null -> norm(x1Raw)
                    else -> 0.5f
                }
                val cy = when {
                    normBox != null -> (normBox[1] + normBox[3]) * 0.5f
                    yRaw != null -> norm(yRaw)
                    y1Raw != null -> norm(y1Raw)
                    else -> 0.5f
                }
                val rx = when {
                    normBox != null -> ((normBox[2] - normBox[0]) * 0.5f).coerceIn(0.01f, 0.5f)
                    rxRaw != null -> normSize(rxRaw).coerceIn(0.01f, 0.5f)
                    rRaw != null -> normSize(rRaw).coerceIn(0.01f, 0.5f)
                    else -> 0.10f
                }
                val ry = when {
                    normBox != null -> ((normBox[3] - normBox[1]) * 0.5f).coerceIn(0.01f, 0.5f)
                    ryRaw != null -> normSize(ryRaw).coerceIn(0.01f, 0.5f)
                    rRaw != null -> normSize(rRaw).coerceIn(0.01f, 0.5f)
                    else -> rx
                }
                val innerRatio = if (canonicalType == "star") {
                    val explicitRatio = optDouble(obj, "inner_radius_ratio", "innerRadiusRatio")?.toFloat()
                    when {
                        explicitRatio != null -> explicitRatio.coerceIn(0.15f, 0.90f)
                        innerRRaw != null -> (normSize(innerRRaw) / rx.coerceAtLeast(0.01f)).coerceIn(0.15f, 0.90f)
                        else -> 0.45f
                    }
                } else 1f
                val vertices = if (pts.size >= 3) pts else DrawingStudioHelper.computeRegularPolygonPoints(
                    cx = cx,
                    cy = cy,
                    rx = rx,
                    ry = ry,
                    sides = sides,
                    rotationDeg = 0f, // rotation applied via canvas matrix around center
                    innerRadiusRatio = if (canonicalType == "star") innerRatio else null
                )
                if (vertices.size < 3) return null
                NormalizedCanvasShape(
                    type = canonicalType,
                    id = resolveId(),
                    points = vertices,
                    x1 = cx,
                    y1 = cy,
                    rx = rx,
                    ry = ry,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = brush,
                    fill = fill,
                    dashed = dashed,
                    smooth = false,
                    closed = true,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow,
                    sides = sides,
                    innerRadiusRatio = innerRatio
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
                    id = resolveId(),
                    x1 = sx, y1 = sy, x2 = ex, y2 = ey,
                    curve = if (canonicalType == "arrow") curve else 0f,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = brush,
                    dashed = dashed,
                    opacity = opacity,
                    rotation = rotation,
                    shadow = shadow,
                    arrowHead = if (canonicalType == "arrow") arrowHead else "single"
                )
            }

            "bracket" -> {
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
                    normBox != null -> {
                        sx = normBox[0]; sy = normBox[1]; ex = normBox[2]; ey = normBox[3]
                    }
                    else -> return null
                }
                val defaultStyle = if (rawType in setOf("brace", "curly_brace")) "curly" else "square"
                val rawStyle = firstStr(obj, "style", "bracket_style", "bracketStyle").lowercase()
                val bStyle = when (rawStyle) {
                    "curly", "brace", "curly_brace" -> "curly"
                    "square", "bracket", "square_bracket" -> "square"
                    else -> defaultStyle
                }
                val bSide = firstStr(obj, "side", "direction", "facing").lowercase().ifBlank { "auto" }
                NormalizedCanvasShape(
                    type = "bracket",
                    id = resolveId(),
                    x1 = sx, y1 = sy, x2 = ex, y2 = ey,
                    label = label.ifBlank { firstStr(obj, "text") },
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = brush,
                    dashed = dashed,
                    opacity = opacity,
                    rotation = rotation,
                    shadow = shadow,
                    bracketStyle = bStyle,
                    bracketSide = bSide
                )
            }

            "badge_icon" -> {
                val cx = when {
                    normBox != null -> (normBox[0] + normBox[2]) * 0.5f
                    xRaw != null -> norm(xRaw)
                    x1Raw != null -> norm(x1Raw)
                    else -> 0.5f
                }
                val cy = when {
                    normBox != null -> (normBox[1] + normBox[3]) * 0.5f
                    yRaw != null -> norm(yRaw)
                    y1Raw != null -> norm(y1Raw)
                    else -> 0.5f
                }
                val rad = when {
                    rxRaw != null -> normSize(rxRaw).coerceIn(0.018f, 0.25f)
                    rRaw != null -> normSize(rRaw).coerceIn(0.018f, 0.25f)
                    normBox != null -> ((normBox[2] - normBox[0]) * 0.5f).coerceIn(0.018f, 0.25f)
                    else -> 0.036f
                }
                val icon = DrawingStudioHelper.normalizeBadgeIcon(firstStr(obj, "icon", "stamp", "symbol", "number", "text"))
                NormalizedCanvasShape(
                    type = "badge_icon",
                    id = resolveId(txt = icon),
                    x1 = cx, y1 = cy, rx = rad, ry = rad,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = brush,
                    fill = true,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow,
                    icon = icon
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
                    id = resolveId(),
                    x1 = l, y1 = t, x2 = r, y2 = b,
                    cornerRadius = if (canonicalType == "rounded_rect") cornerRadius.coerceAtLeast(10f) else cornerRadius,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = brush,
                    fill = fill,
                    dashed = dashed,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow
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
                    id = resolveId(),
                    x1 = cx, y1 = cy, rx = rx, ry = ry,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = brush,
                    fill = fill,
                    dashed = dashed,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow
                )
            }

            "textbox", "callout" -> {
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
                        val nw = wRaw?.let(::normSize) ?: 0.44f
                        l = ((1f - nw) * 0.5f).coerceIn(0.04f, 0.90f)
                        r = (l + nw).coerceAtMost(0.96f)
                        t = 0.12f
                        b = 0f
                    }
                }
                val tailStyle = if (rawType == "thought_bubble" || firstStr(obj, "tail_style", "bubble_style").lowercase() == "thought") {
                    "thought"
                } else "speech"
                val normTx = txRaw?.let(::norm) ?: if (canonicalType == "callout") ((l + r) * 0.5f) else Float.NaN
                val normTy = tyRaw?.let(::norm) ?: if (canonicalType == "callout") ((if (b > t) b else t + 0.14f) + 0.08f).coerceAtMost(0.98f) else Float.NaN
                NormalizedCanvasShape(
                    type = canonicalType,
                    id = resolveId(txt = txt, ttl = title),
                    x1 = l, y1 = t, x2 = r, y2 = b,
                    cornerRadius = cornerRadius,
                    text = txt,
                    title = title,
                    color = color,
                    brush = brush,
                    boxStyle = boxStyle,
                    textAlign = align,
                    fontSize = fontSize,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow,
                    tailX = normTx,
                    tailY = normTy,
                    tailStyle = tailStyle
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
                    id = resolveId(txt = txt),
                    x1 = tx, y1 = ty,
                    text = txt,
                    color = color,
                    brush = brush,
                    fontSize = fontSize,
                    badge = badge,
                    opacity = opacity,
                    rotation = rotation,
                    shadow = shadow
                )
            }

            "svg_path" -> {
                if (explicitSvg.isBlank()) return null
                NormalizedCanvasShape(
                    type = "svg_path",
                    id = resolveId(),
                    svgPath = explicitSvg,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = brush,
                    fill = fill,
                    dashed = dashed,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow
                )
            }

            else -> null
        }
        return parsedShape?.let { if (rawGroup.isNotBlank()) it.copy(group = rawGroup) else it }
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

    fun encodeJpegForVision(
        sourceBytes: ByteArray,
        maxDim: Int = MAX_VISION_DIMENSION,
        quality: Int = VISION_JPEG_QUALITY
    ): ByteArray? {
        val bmp = decodeWorkingBitmap(sourceBytes, maxDim) ?: return null
        return try {
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(45, 92), baos)
            baos.toByteArray()
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Single-pass Bitmap calibration grid overlay (v6.3.0):
     * Draws the crisp translucent 10x10 0..1000 coordinate calibration grid (or light edge ticks)
     * directly onto a mutable ARGB_8888 copy of [source] without mutating [source].
     */
    fun overlayCalibrationGridOnBitmap(
        source: Bitmap,
        lightTicksOnly: Boolean = false
    ): Bitmap {
        val copy = source.copy(Bitmap.Config.ARGB_8888, true) ?: return source
        val canvas = Canvas(copy)
        drawCalibrationGridOnCanvas(canvas, copy.width, copy.height, lightEdgeTicksOnly = lightTicksOnly)
        return copy
    }

    /**
     * Single-pass 1024px Vision JPEG encoder with optional in-memory calibration grid (v6.3.0):
     * Downscales [source] to [maxDimension] (default 1024px), draws the 0..1000 grid directly onto
     * the in-memory Bitmap when [drawGrid] is true, and encodes JPEG ONCE at [quality] (default 74) —
     * eliminating double JPEG encode/decode and cutting Vision prefill latency ~30-50%.
     */
    fun encodeVisionJpegWithGrid(
        source: Bitmap,
        maxDimension: Int = MAX_VISION_DIMENSION,
        quality: Int = VISION_JPEG_QUALITY,
        drawGrid: Boolean = true,
        lightTicksOnly: Boolean = false
    ): ByteArray {
        val scaled = capBitmapDimension(source, maxDimension)
        val working = if (drawGrid) {
            overlayCalibrationGridOnBitmap(scaled, lightTicksOnly = lightTicksOnly)
        } else {
            scaled
        }
        return try {
            val baos = ByteArrayOutputStream()
            working.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(45, 92), baos)
            baos.toByteArray()
        } finally {
            if (working !== scaled && working !== source && !working.isRecycled) {
                working.recycle()
            }
            if (scaled !== source && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    /**
     * Single-pass bytes -> 1024px Vision JPEG with optional in-memory calibration grid (v6.3.0).
     * Decodes [sourceBytes] ONCE, overlays the grid in-memory, and encodes JPEG ONCE.
     * Falls back cleanly to [sourceBytes] if decoding fails (e.g. synthetic bytes in JVM unit tests).
     */
    fun encodeVisionJpegWithGridFromBytes(
        sourceBytes: ByteArray,
        maxDimension: Int = MAX_VISION_DIMENSION,
        quality: Int = VISION_JPEG_QUALITY,
        drawGrid: Boolean = true,
        lightTicksOnly: Boolean = false
    ): ByteArray {
        if (sourceBytes.isEmpty()) return sourceBytes
        val bmp = decodeWorkingBitmap(sourceBytes, maxDimension) ?: return sourceBytes
        return try {
            if (drawGrid) {
                val canvas = Canvas(bmp)
                drawCalibrationGridOnCanvas(canvas, bmp.width, bmp.height, lightEdgeTicksOnly = lightTicksOnly)
            }
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(45, 92), baos)
            baos.toByteArray().takeIf { it.isNotEmpty() } ?: sourceBytes
        } catch (_: Throwable) {
            sourceBytes
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Phase 1 Calibration-Grid Vision Grounding (v6.0.0 -> v6.3.0 1024px / q74):
     * Renders a crisp translucent 10x10 0..1000 coordinate calibration grid (hairline lines at 100..900
     * plus edge tick numbers 100..900 along top & left borders) onto a TEMPORARY Vision copy ONLY.
     * Never displayed to the user! Falls back cleanly to [jpegBytes] if decoding fails (e.g. JVM unit tests).
     */
    fun overlayCalibrationGridJpeg(
        jpegBytes: ByteArray,
        lightEdgeTicksOnly: Boolean = false,
        maxDimension: Int = MAX_VISION_DIMENSION,
        quality: Int = VISION_JPEG_QUALITY
    ): ByteArray = encodeVisionJpegWithGridFromBytes(
        sourceBytes = jpegBytes,
        maxDimension = maxDimension,
        quality = quality,
        drawGrid = true,
        lightTicksOnly = lightEdgeTicksOnly
    )

    /**
     * Phase 1 Pass-2 Visual Self-Verification preview renderer (v6.0.0 -> v6.3.0 1024px / q74):
     * Draws Pass-1 shapes onto an off-screen Bitmap copy of [baseJpeg] with light edge ticks (100..900)
     * so Gemini Vision can inspect alignment, overlaps, clipping, and legibility before final render.
     */
    fun renderShapesPreviewForVerification(
        baseJpeg: ByteArray,
        shapes: List<NormalizedCanvasShape>,
        themePrimaryArgb: Int = 0xFFF0B44C.toInt(),
        maxDimension: Int = MAX_VISION_DIMENSION,
        quality: Int = VISION_JPEG_QUALITY
    ): ByteArray? {
        if (baseJpeg.isEmpty() || shapes.isEmpty()) return null
        val bmp = decodeWorkingBitmap(baseJpeg, maxDimension) ?: return null
        return try {
            applyDrawShapes(bmp, shapes, themePrimaryArgb)
            val canvas = Canvas(bmp)
            drawCalibrationGridOnCanvas(canvas, bmp.width, bmp.height, lightEdgeTicksOnly = true)
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(45, 92), baos)
            baos.toByteArray().takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        } finally {
            bmp.recycle()
        }
    }

    private fun drawCalibrationGridOnCanvas(
        canvas: Canvas,
        width: Int,
        height: Int,
        lightEdgeTicksOnly: Boolean
    ) {
        val ticks = DrawingStudioHelper.computeCalibrationGridTicks(width, height)
        if (ticks.isEmpty()) return
        val w = width.toFloat()
        val h = height.toFloat()
        val scale = (min(w, h) / 720f).coerceIn(0.65f, 1.8f)

        val shadowLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1.8f * scale).coerceIn(1.2f, 3.0f)
            color = packArgb(52, 0, 0, 0)
        }
        val gridLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1.0f * scale).coerceIn(0.8f, 1.8f)
            color = packArgb(84, 56, 189, 248) // crisp translucent cyan hairline
        }
        val midLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1.35f * scale).coerceIn(1.0f, 2.2f)
            color = packArgb(108, 240, 180, 76) // subtle amber highlight at 500 centerline
        }
        val tickBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = packArgb(if (lightEdgeTicksOnly) 150 else 188, 8, 12, 20)
        }
        val tickTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = (11.5f * scale).coerceIn(9.5f, 20f)
            color = packArgb(if (lightEdgeTicksOnly) 220 else 245, 224, 242, 254)
        }
        val fm = tickTextPaint.fontMetrics
        val textH = fm.descent - fm.ascent
        val padH = 3.5f * scale
        val padV = 1.8f * scale
        val tickLen = 10f * scale

        for (t in ticks) {
            val isMid = t.value == 500
            val linePaint = if (isMid) midLinePaint else gridLinePaint
            if (!lightEdgeTicksOnly) {
                // Full vertical & horizontal 10x10 hairlines
                canvas.drawLine(t.xPx, 0f, t.xPx, h, shadowLinePaint)
                canvas.drawLine(t.xPx, 0f, t.xPx, h, linePaint)
                canvas.drawLine(0f, t.yPx, w, t.yPx, shadowLinePaint)
                canvas.drawLine(0f, t.yPx, w, t.yPx, linePaint)
            } else {
                // Light edge tick marks only along borders
                canvas.drawLine(t.xPx, 0f, t.xPx, tickLen, linePaint)
                canvas.drawLine(0f, t.yPx, tickLen, t.yPx, linePaint)
            }

            val label = t.value.toString()
            val tw = tickTextPaint.measureText(label)
            // Top border X tick label
            val topBoxW = tw + padH * 2f
            val topBoxH = textH + padV * 2f
            val topL = (t.xPx - topBoxW * 0.5f).coerceIn(2f, (w - topBoxW - 2f).coerceAtLeast(2f))
            val topRect = RectF(topL, 2f * scale, topL + topBoxW, 2f * scale + topBoxH)
            canvas.drawRoundRect(topRect, 3f * scale, 3f * scale, tickBgPaint)
            canvas.drawText(label, topRect.left + padH, topRect.centerY() - (fm.descent + fm.ascent) * 0.5f, tickTextPaint)

            // Left border Y tick label
            val leftRect = RectF(
                2f * scale,
                (t.yPx - topBoxH * 0.5f).coerceIn(topBoxH + 4f * scale, (h - topBoxH - 2f).coerceAtLeast(2f)),
                2f * scale + topBoxW,
                (t.yPx - topBoxH * 0.5f).coerceIn(topBoxH + 4f * scale, (h - topBoxH - 2f).coerceAtLeast(2f)) + topBoxH
            )
            canvas.drawRoundRect(leftRect, 3f * scale, 3f * scale, tickBgPaint)
            canvas.drawText(label, leftRect.left + padH, leftRect.centerY() - (fm.descent + fm.ascent) * 0.5f, tickTextPaint)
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
        is ImageEditOp.AiPaint -> null // Handled asynchronously via GeminiLlmClient.editImageWithAi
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

    // --- Vector Drawing & TextBoxes (v6.0.0 Studio Engine) ---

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
            val opacity = shape.opacity.coerceIn(0.05f, 1f)
            val dashEffect = if (shape.dashed) {
                DashPathEffect(floatArrayOf(strokePx * 3.0f, strokePx * 2.0f), 0f)
            } else null

            val bounds01 = DrawingStudioHelper.computeNormalizedShapeBounds01(shape)
            val pivotX = ((bounds01[0] + bounds01[2]) * 0.5f) * w
            val pivotY = ((bounds01[1] + bounds01[3]) * 0.5f) * h
            val rotated = abs(shape.rotation) > 0.01f
            if (rotated) {
                canvas.save()
                canvas.rotate(shape.rotation, pivotX, pivotY)
            }

            when (shape.type) {
                "freehand", "polygon", "star" -> {
                    val pts = shape.points
                    if (pts.size < 2) {
                        if (rotated) canvas.restore()
                        continue
                    }
                    val path = Path()
                    path.moveTo(pts[0].first * w, pts[0].second * h)
                    if (shape.smooth && shape.type == "freehand" && pts.size >= 3) {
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
                    val isClosed = shape.closed || shape.type == "polygon" || shape.type == "star"
                    if (isClosed) path.close()

                    val pathBounds = RectF()
                    path.computeBounds(pathBounds, true)
                    if (shape.fill || (shape.fillGradientStart.isNotBlank() && shape.fillGradientEnd.isNotBlank())) {
                        val fp = createStudioFillPaint(shape, pathBounds, primary, opacity, if (shape.brush == DrawBrush.HIGHLIGHTER) 72 else 88)
                        canvas.drawPath(path, fp)
                    }
                    val useTaper = shape.type == "freehand" && !isClosed && pts.size >= 3 &&
                        shape.brush in setOf(DrawBrush.MARKER, DrawBrush.PEN, DrawBrush.PENCIL, DrawBrush.CALLIGRAPHY) &&
                        dashEffect == null
                    if (useTaper) {
                        strokeTaperedCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, opacity, shape.shadow)
                    } else {
                        strokeCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, dashEffect, opacity, shape.shadow)
                    }
                    if (shape.label.isNotBlank()) {
                        drawLabelChip(canvas, w, h, pathBounds, shape.label, primary, highlight, unitScale)
                    }
                }

                "line" -> {
                    val sx = shape.x1 * w; val sy = shape.y1 * h
                    val ex = shape.x2 * w; val ey = shape.y2 * h
                    val path = Path().apply { moveTo(sx, sy); lineTo(ex, ey) }
                    strokeCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, dashEffect, opacity, shape.shadow)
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
                    strokeCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, dashEffect, opacity, shape.shadow)

                    val endTanX = if (abs(shape.curve) > 0.001f) ex - ctrlX else dx
                    val endTanY = if (abs(shape.curve) > 0.001f) ey - ctrlY else dy
                    val endAngle = atan2(endTanY.toDouble(), endTanX.toDouble())
                    val headLen = max(14f * unitScale, strokePx * 2.8f).coerceAtMost(48f * unitScale)
                    drawCanvasArrowHead(canvas, ex, ey, endAngle, headLen, strokePx, shape.arrowHead, shape.brush, primary, opacity)

                    if (shape.arrowHead == "double") {
                        val startTanX = if (abs(shape.curve) > 0.001f) sx - ctrlX else -dx
                        val startTanY = if (abs(shape.curve) > 0.001f) sy - ctrlY else -dy
                        val startAngle = atan2(startTanY.toDouble(), startTanX.toDouble())
                        drawCanvasArrowHead(canvas, sx, sy, startAngle, headLen, strokePx, "single", shape.brush, primary, opacity)
                    }

                    if (shape.label.isNotBlank()) {
                        val lx = if (abs(shape.curve) > 0.001f) (mx + ctrlX) * 0.5f else mx
                        val ly = if (abs(shape.curve) > 0.001f) (my + ctrlY) * 0.5f else my
                        drawLabelChip(canvas, w, h, RectF(lx - 4f, ly - 4f, lx + 4f, ly + 4f), shape.label, primary, highlight, unitScale)
                    }
                }

                "bracket", "brace" -> {
                    val sx = shape.x1 * w; val sy = shape.y1 * h
                    val ex = shape.x2 * w; val ey = shape.y2 * h
                    val path = buildBracketPath(sx, sy, ex, ey, shape.bracketStyle, shape.bracketSide, unitScale)
                    strokeCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, dashEffect, opacity, shape.shadow)
                    if (shape.label.isNotBlank()) {
                        val bRect = RectF()
                        path.computeBounds(bRect, true)
                        drawLabelChip(canvas, w, h, bRect, shape.label, primary, highlight, unitScale)
                    }
                }

                "badge_icon" -> {
                    drawBadgeIconAnnotation(canvas, w, h, shape, primary, highlight, unitScale, opacity)
                }

                "rect", "rounded_rect" -> {
                    val left = min(shape.x1, shape.x2) * w
                    val right = max(shape.x1, shape.x2) * w
                    val top = min(shape.y1, shape.y2) * h
                    val bottom = max(shape.y1, shape.y2) * h
                    if (right - left < 2f || bottom - top < 2f) {
                        if (rotated) canvas.restore()
                        continue
                    }
                    val rect = RectF(left, top, right, bottom)
                    val cr = min(shape.cornerRadius * unitScale, min(rect.width(), rect.height()) * 0.45f)
                    val path = Path().apply { addRoundRect(rect, cr, cr, Path.Direction.CW) }
                    if (shape.fill || shape.brush == DrawBrush.HIGHLIGHTER || (shape.fillGradientStart.isNotBlank() && shape.fillGradientEnd.isNotBlank())) {
                        val fp = createStudioFillPaint(shape, rect, primary, opacity, if (shape.brush == DrawBrush.HIGHLIGHTER) 96 else 72)
                        canvas.drawRoundRect(rect, cr, cr, fp)
                    }
                    if (shape.brush != DrawBrush.HIGHLIGHTER || !shape.fill) {
                        strokeCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, dashEffect, opacity, shape.shadow)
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
                    if (shape.fill || (shape.fillGradientStart.isNotBlank() && shape.fillGradientEnd.isNotBlank())) {
                        val fp = createStudioFillPaint(shape, oval, primary, opacity, if (shape.brush == DrawBrush.HIGHLIGHTER) 72 else 68)
                        canvas.drawOval(oval, fp)
                    }
                    strokeCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, dashEffect, opacity, shape.shadow)
                    if (shape.label.isNotBlank()) {
                        drawLabelChip(canvas, w, h, oval, shape.label, primary, highlight, unitScale)
                    }
                }

                "svg_path" -> {
                    if (shape.svgPath.isBlank()) {
                        if (rotated) canvas.restore()
                        continue
                    }
                    val path = SvgPathHelper.buildAndroidPath(shape.svgPath, w, h)
                    val bounds = RectF()
                    path.computeBounds(bounds, true)
                    if (shape.fill || (shape.fillGradientStart.isNotBlank() && shape.fillGradientEnd.isNotBlank())) {
                        val fp = createStudioFillPaint(shape, bounds, primary, opacity, 76)
                        canvas.drawPath(path, fp)
                    }
                    strokeCanvasPath(canvas, path, shape.brush, strokePx, primary, highlight, unitScale, dashEffect, opacity, shape.shadow)
                    if (shape.label.isNotBlank() && !bounds.isEmpty) {
                        drawLabelChip(canvas, w, h, bounds, shape.label, primary, highlight, unitScale)
                    }
                }

                "text" -> {
                    drawTextAnnotation(canvas, w, h, shape, primary, highlight, unitScale, opacity)
                }

                "textbox" -> {
                    drawTextBoxAnnotation(canvas, w, h, shape, primary, highlight, unitScale, opacity)
                }

                "callout" -> {
                    drawCalloutAnnotation(canvas, w, h, shape, primary, highlight, unitScale, opacity)
                }
            }

            if (rotated) {
                canvas.restore()
            }
        }
        return src
    }

    private fun createStudioFillPaint(
        shape: NormalizedCanvasShape,
        bounds: RectF,
        primary: Int,
        opacity: Float,
        defaultAlpha: Int
    ): Paint {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            style = Paint.Style.FILL
        }
        if (shape.fillGradientStart.isNotBlank() && shape.fillGradientEnd.isNotBlank()) {
            val cStart = withAlpha(parseColorArgb(shape.fillGradientStart, primary), (225 * opacity).roundToInt())
            val cEnd = withAlpha(parseColorArgb(shape.fillGradientEnd, primary), (225 * opacity).roundToInt())
            if (shape.gradientType == "radial") {
                val r = max(bounds.width(), bounds.height()).coerceAtLeast(16f) * 0.65f
                paint.shader = RadialGradient(bounds.centerX(), bounds.centerY(), r, cStart, cEnd, Shader.TileMode.CLAMP)
            } else {
                paint.shader = LinearGradient(bounds.left, bounds.top, bounds.right, bounds.bottom, cStart, cEnd, Shader.TileMode.CLAMP)
            }
        } else {
            paint.color = withAlpha(primary, (defaultAlpha * opacity).roundToInt())
        }
        return paint
    }

    private fun drawCanvasArrowHead(
        canvas: Canvas,
        tipX: Float,
        tipY: Float,
        angle: Double,
        headLen: Float,
        strokePx: Float,
        headStyle: String,
        brush: DrawBrush,
        primary: Int,
        opacity: Float
    ) {
        val alpha = ((if (brush == DrawBrush.HIGHLIGHTER) 128 else 242) * opacity).roundToInt()
        when (headStyle) {
            "dot" -> {
                val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                    style = Paint.Style.FILL
                    color = withAlpha(primary, alpha)
                }
                canvas.drawCircle(tipX, tipY, max(strokePx * 1.15f, headLen * 0.34f), p)
            }
            "hollow" -> {
                val spread = 0.48
                val head = Path().apply {
                    moveTo(tipX, tipY)
                    lineTo(tipX - headLen * cos(angle - spread).toFloat(), tipY - headLen * sin(angle - spread).toFloat())
                    lineTo(tipX - headLen * cos(angle + spread).toFloat(), tipY - headLen * sin(angle + spread).toFloat())
                    close()
                }
                val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = packArgb((180 * opacity).roundToInt(), 8, 12, 20)
                }
                val st = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = max(2f, strokePx * 0.72f)
                    strokeJoin = Paint.Join.ROUND
                    color = withAlpha(primary, alpha)
                }
                canvas.drawPath(head, bg)
                canvas.drawPath(head, st)
            }
            else -> {
                val spread = 0.48
                val head = Path().apply {
                    moveTo(tipX, tipY)
                    lineTo(tipX - headLen * cos(angle - spread).toFloat(), tipY - headLen * sin(angle - spread).toFloat())
                    lineTo(tipX - headLen * cos(angle + spread).toFloat(), tipY - headLen * sin(angle + spread).toFloat())
                    close()
                }
                val headPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                    style = Paint.Style.FILL
                    color = withAlpha(primary, alpha)
                }
                canvas.drawPath(head, headPaint)
            }
        }
    }

    internal fun buildBracketPath(
        sx: Float,
        sy: Float,
        ex: Float,
        ey: Float,
        style: String,
        side: String,
        unitScale: Float
    ): Path {
        val dx = ex - sx
        val dy = ey - sy
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(12f)
        val ux = dx / len
        val uy = dy / len
        // Normal perpendicular vector pointing outward toward chosen side
        var nx = -uy
        var ny = ux
        when (side.lowercase()) {
            "left" -> if (nx > 0f) { nx = -nx; ny = -ny }
            "right" -> if (nx < 0f) { nx = -nx; ny = -ny }
            "top", "up" -> if (ny > 0f) { nx = -nx; ny = -ny }
            "bottom", "down" -> if (ny < 0f) { nx = -nx; ny = -ny }
        }
        val depth = (len * 0.14f).coerceIn(10f * unitScale, 36f * unitScale)
        val p = Path()
        if (style == "square") {
            p.moveTo(sx + nx * depth, sy + ny * depth)
            p.lineTo(sx, sy)
            p.lineTo(ex, ey)
            p.lineTo(ex + nx * depth, ey + ny * depth)
        } else {
            // Elegant curly brace with central apex pointing outward along (-nx, -ny)
            val mx = (sx + ex) * 0.5f
            val my = (sy + ey) * 0.5f
            val q1x = sx + dx * 0.25f; val q1y = sy + dy * 0.25f
            val q3x = sx + dx * 0.75f; val q3y = sy + dy * 0.75f
            val outX = -nx * depth; val outY = -ny * depth
            val midOutX = outX * 0.55f; val midOutY = outY * 0.55f
            p.moveTo(sx, sy)
            p.cubicTo(
                sx + midOutX, sy + midOutY,
                q1x + midOutX, q1y + midOutY,
                q1x + midOutX * 0.9f, q1y + midOutY * 0.9f
            )
            p.cubicTo(
                mx - dx * 0.12f + midOutX, my - dy * 0.12f + midOutY,
                mx + outX, my + outY,
                mx + outX, my + outY
            )
            p.cubicTo(
                mx + dx * 0.12f + midOutX, my + dy * 0.12f + midOutY,
                q3x + midOutX * 0.9f, q3y + midOutY * 0.9f,
                q3x + midOutX, q3y + midOutY
            )
            p.cubicTo(
                ex + midOutX, ey + midOutY,
                ex, ey,
                ex, ey
            )
        }
        return p
    }

    private fun drawBadgeIconAnnotation(
        canvas: Canvas,
        w: Float,
        h: Float,
        shape: NormalizedCanvasShape,
        primary: Int,
        highlight: Int,
        unitScale: Float,
        opacity: Float
    ) {
        val cx = shape.x1 * w
        val cy = shape.y1 * h
        val rad = (shape.rx * min(w, h)).coerceIn(14f * unitScale, 72f * unitScale)
        val rect = RectF(cx - rad, cy - rad, cx + rad, cy + rad)

        if (shape.shadow) {
            val sp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = packArgb((92 * opacity).roundToInt(), 0, 0, 0)
            }
            canvas.drawCircle(cx, cy + 2.5f * unitScale, rad * 1.04f, sp)
        }

        val bg = createStudioFillPaint(shape, rect, primary, opacity, 232)
        val border = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(2f, rad * 0.12f)
            color = withAlpha(highlight, (235 * opacity).roundToInt())
        }
        val fgColor = if (isDarkColor(primary)) 0xFFF8FAFC.toInt() else 0xFF0F172A.toInt()
        val symPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = max(2.5f, rad * 0.22f)
            color = withAlpha(fgColor, (248 * opacity).roundToInt())
        }

        when (shape.icon) {
            "warning" -> {
                val tri = Path().apply {
                    moveTo(cx, cy - rad)
                    lineTo(cx + rad * 0.96f, cy + rad * 0.82f)
                    lineTo(cx - rad * 0.96f, cy + rad * 0.82f)
                    close()
                }
                canvas.drawPath(tri, bg)
                canvas.drawPath(tri, border)
                canvas.drawLine(cx, cy - rad * 0.34f, cx, cy + rad * 0.22f, symPaint)
                val dotP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = symPaint.color }
                canvas.drawCircle(cx, cy + rad * 0.50f, rad * 0.13f, dotP)
            }
            "pin" -> {
                val pin = Path().apply {
                    addCircle(cx, cy - rad * 0.22f, rad * 0.72f, Path.Direction.CW)
                    moveTo(cx - rad * 0.52f, cy + rad * 0.18f)
                    lineTo(cx, cy + rad * 1.10f)
                    lineTo(cx + rad * 0.52f, cy + rad * 0.18f)
                    close()
                }
                canvas.drawPath(pin, bg)
                canvas.drawPath(pin, border)
                val dotP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = symPaint.color }
                canvas.drawCircle(cx, cy - rad * 0.22f, rad * 0.26f, dotP)
            }
            else -> {
                canvas.drawCircle(cx, cy, rad, bg)
                canvas.drawCircle(cx, cy, rad, border)
                when (shape.icon) {
                    "check" -> {
                        val p = Path().apply {
                            moveTo(cx - rad * 0.44f, cy + rad * 0.02f)
                            lineTo(cx - rad * 0.12f, cy + rad * 0.36f)
                            lineTo(cx + rad * 0.48f, cy - rad * 0.34f)
                        }
                        canvas.drawPath(p, symPaint)
                    }
                    "cross" -> {
                        val d = rad * 0.38f
                        canvas.drawLine(cx - d, cy - d, cx + d, cy + d, symPaint)
                        canvas.drawLine(cx + d, cy - d, cx - d, cy + d, symPaint)
                    }
                    "star" -> {
                        val starPts = DrawingStudioHelper.computeRegularPolygonPoints(0.5f, 0.5f, 0.5f, 0.5f, 5, 0f, 0.44f)
                        val sp = Path()
                        starPts.forEachIndexed { idx, (px, py) ->
                            val sx = cx + (px - 0.5f) * rad * 1.32f
                            val sy = cy + (py - 0.5f) * rad * 1.32f
                            if (idx == 0) sp.moveTo(sx, sy) else sp.lineTo(sx, sy)
                        }
                        sp.close()
                        val fp = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = symPaint.color }
                        canvas.drawPath(sp, fp)
                    }
                    else -> {
                        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            textSize = rad * 1.15f
                            color = symPaint.color
                        }
                        val labelTxt = shape.icon.uppercase().take(2)
                        val tw = tp.measureText(labelTxt)
                        val fm = tp.fontMetrics
                        canvas.drawText(labelTxt, cx - tw * 0.5f, cy - (fm.descent + fm.ascent) * 0.5f, tp)
                    }
                }
            }
        }
        if (shape.label.isNotBlank()) {
            drawLabelChip(canvas, w, h, rect, shape.label, primary, highlight, unitScale)
        }
    }

    private fun drawCalloutAnnotation(
        canvas: Canvas,
        w: Float,
        h: Float,
        shape: NormalizedCanvasShape,
        primary: Int,
        highlight: Int,
        unitScale: Float,
        opacity: Float
    ) {
        val margin = 8f * unitScale
        val maxBoxW = (w - margin * 2f).coerceAtLeast(80f)
        val minBoxW = min(100f * unitScale, maxBoxW)
        val widthFrac = if (shape.x2 > shape.x1) (shape.x2 - shape.x1) else 0.40f
        val boxW = (widthFrac * w).coerceIn(minBoxW, maxBoxW)
        val padH = 12f * unitScale
        val padV = 9f * unitScale
        val contentW = (boxW - padH * 2f).roundToInt().coerceAtLeast(48)

        val alignment = when (shape.textAlign.lowercase()) {
            "center" -> Layout.Alignment.ALIGN_CENTER
            "right" -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_NORMAL
        }
        val bodySizePx = (shape.fontSize * unitScale * 0.72f).coerceIn(12f, 52f)
        val headerSizePx = (bodySizePx * 0.88f).coerceIn(11f, 40f)
        val darkAccent = isDarkColor(primary)
        val isPaper = shape.boxStyle == TextBoxStyle.PAPER
        val isSticky = shape.boxStyle == TextBoxStyle.STICKY
        val bodyColor = when {
            isPaper -> if (darkAccent) primary else 0xFF0F172A.toInt()
            isSticky -> 0xFF1F2937.toInt()
            else -> 0xFFF4F7FB.toInt()
        }
        val headerColor = when {
            isPaper -> if (darkAccent) primary else 0xFF1E3A8A.toInt()
            isSticky -> 0xFF92400E.toInt()
            else -> highlight
        }

        val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            textSize = headerSizePx
            color = withAlpha(headerColor, (250 * opacity).roundToInt())
        }
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            textSize = bodySizePx
            color = withAlpha(bodyColor, (250 * opacity).roundToInt())
        }
        val headerLayout = if (shape.title.isNotBlank()) {
            StaticLayout.Builder.obtain(shape.title, 0, shape.title.length, headerPaint, contentW)
                .setAlignment(alignment).setLineSpacing(1.5f * unitScale, 1.08f).setIncludePad(false).build()
        } else null
        val bodyLayout = if (shape.text.isNotBlank()) {
            StaticLayout.Builder.obtain(shape.text, 0, shape.text.length, bodyPaint, contentW)
                .setAlignment(alignment).setLineSpacing(2f * unitScale, 1.12f).setIncludePad(false).build()
        } else null

        val divGap = if (headerLayout != null && bodyLayout != null) 6f * unitScale else 0f
        val contentH = padV * 2f + (headerLayout?.height?.toFloat() ?: 0f) + divGap + (bodyLayout?.height?.toFloat() ?: 0f)
        val explicitH = if (shape.y2 > shape.y1) (shape.y2 - shape.y1) * h else 0f
        val boxH = max(contentH, explicitH)
        val left = (shape.x1 * w).coerceIn(margin, (w - boxW - margin).coerceAtLeast(margin))
        val top = (shape.y1 * h).coerceIn(margin, (h - boxH - margin).coerceAtLeast(margin))
        val rect = RectF(left, top, left + boxW, top + boxH)
        val rad = min(shape.cornerRadius.coerceAtLeast(12f) * unitScale, min(boxW, boxH) * 0.42f)

        val bgColor = when {
            isPaper -> packArgb((244 * opacity).roundToInt(), 255, 255, 255)
            isSticky -> packArgb((242 * opacity).roundToInt(), 0xFE, 0xF3, 0xC7)
            else -> packArgb((228 * opacity).roundToInt(), 8, 12, 20)
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            style = Paint.Style.FILL
            color = bgColor
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * unitScale
            color = withAlpha(primary, (225 * opacity).roundToInt())
        }

        // Draw speech tail or thought bubbles pointing toward (tailX, tailY)
        if (!shape.tailX.isNaN() && !shape.tailY.isNaN()) {
            val tx = shape.tailX * w
            val ty = shape.tailY * h
            val anchorX = tx.coerceIn(rect.left + rad + 8f * unitScale, (rect.right - rad - 8f * unitScale).coerceAtLeast(rect.left + rad))
            val anchorY = ty.coerceIn(rect.top + rad, (rect.bottom - rad).coerceAtLeast(rect.top + rad))
            val edgeX: Float
            val edgeY: Float
            when {
                ty >= rect.bottom -> { edgeX = anchorX; edgeY = rect.bottom }
                ty <= rect.top -> { edgeX = anchorX; edgeY = rect.top }
                tx >= rect.right -> { edgeX = rect.right; edgeY = anchorY }
                else -> { edgeX = rect.left; edgeY = anchorY }
            }
            if (shape.tailStyle == "thought") {
                val r1 = 6.5f * unitScale
                val r2 = 4.2f * unitScale
                val d1x = edgeX + (tx - edgeX) * 0.36f; val d1y = edgeY + (ty - edgeY) * 0.36f
                val d2x = edgeX + (tx - edgeX) * 0.74f; val d2y = edgeY + (ty - edgeY) * 0.74f
                canvas.drawCircle(d1x, d1y, r1, bgPaint); canvas.drawCircle(d1x, d1y, r1, borderPaint)
                canvas.drawCircle(d2x, d2y, r2, bgPaint); canvas.drawCircle(d2x, d2y, r2, borderPaint)
            } else {
                val baseHalf = 9f * unitScale
                val tailPath = Path().apply {
                    if (ty >= rect.bottom || ty <= rect.top) {
                        moveTo((edgeX - baseHalf).coerceAtLeast(rect.left + rad * 0.5f), edgeY)
                        lineTo(tx, ty)
                        lineTo((edgeX + baseHalf).coerceAtMost(rect.right - rad * 0.5f), edgeY)
                    } else {
                        moveTo(edgeX, (edgeY - baseHalf).coerceAtLeast(rect.top + rad * 0.5f))
                        lineTo(tx, ty)
                        lineTo(edgeX, (edgeY + baseHalf).coerceAtMost(rect.bottom - rad * 0.5f))
                    }
                    close()
                }
                canvas.drawPath(tailPath, bgPaint)
                canvas.drawPath(tailPath, borderPaint)
            }
        }

        if (shape.shadow) {
            val sp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = packArgb((88 * opacity).roundToInt(), 0, 0, 0)
            }
            canvas.drawRoundRect(RectF(rect.left - 1f, rect.top + 3f * unitScale, rect.right + 1f, rect.bottom + 5f * unitScale), rad, rad, sp)
        }
        canvas.drawRoundRect(rect, rad, rad, bgPaint)
        canvas.drawRoundRect(rect, rad, rad, borderPaint)

        val textLeft = rect.left + padH
        var cursorY = rect.top + padV
        if (headerLayout != null) {
            canvas.save(); canvas.translate(textLeft, cursorY); headerLayout.draw(canvas); canvas.restore()
            cursorY += headerLayout.height + divGap
        }
        if (bodyLayout != null) {
            canvas.save(); canvas.translate(textLeft, cursorY); bodyLayout.draw(canvas); canvas.restore()
        }
    }

    /**
     * Natural Tapered Freehand Stroke renderer: gently tapers the first 12% and final 12%
     * of freehand marker/pen/pencil/calligraphy curves for authentic studio brushwork.
     */
    private fun strokeTaperedCanvasPath(
        canvas: Canvas,
        path: Path,
        brush: DrawBrush,
        strokePx: Float,
        primary: Int,
        highlight: Int,
        unitScale: Float,
        opacity: Float,
        dropShadow: Boolean
    ) {
        val pm = PathMeasure(path, false)
        val totalLen = pm.length
        if (totalLen < strokePx * 2.5f) {
            strokeCanvasPath(canvas, path, brush, strokePx, primary, highlight, unitScale, null, opacity, dropShadow)
            return
        }
        val taperLen = totalLen * 0.12f
        val bodyPath = Path()
        pm.getSegment(taperLen, totalLen - taperLen, bodyPath, true)
        strokeCanvasPath(canvas, bodyPath, brush, strokePx, primary, highlight, unitScale, null, opacity, dropShadow)

        val steps = 5
        val segPath = Path()
        for (i in 0 until steps) {
            val f0 = i.toFloat() / steps
            val f1 = (i + 1).toFloat() / steps
            val widthFactor = 0.34f + 0.66f * ((f0 + f1) * 0.5f)
            segPath.reset()
            pm.getSegment(taperLen * f0, taperLen * f1, segPath, true)
            strokeCanvasPath(canvas, segPath, brush, (strokePx * widthFactor).coerceAtLeast(1.4f), primary, highlight, unitScale, null, opacity, false)

            segPath.reset()
            pm.getSegment(totalLen - taperLen * f1, totalLen - taperLen * f0, segPath, true)
            strokeCanvasPath(canvas, segPath, brush, (strokePx * widthFactor).coerceAtLeast(1.4f), primary, highlight, unitScale, null, opacity, false)
        }
    }

    private fun strokeCanvasPath(
        canvas: Canvas,
        path: Path,
        brush: DrawBrush,
        strokePx: Float,
        primary: Int,
        highlight: Int,
        unitScale: Float,
        dashEffect: DashPathEffect?,
        opacity: Float = 1f,
        dropShadow: Boolean = false
    ) {
        val op = opacity.coerceIn(0.05f, 1f)
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            pathEffect = dashEffect
        }
        if (dropShadow && brush != DrawBrush.ERASER) {
            val sp = Paint(strokePaint).apply {
                strokeWidth = strokePx * 1.28f
                color = packArgb((88 * op).roundToInt(), 0, 0, 0)
                maskFilter = BlurMaskFilter((3.5f * unitScale).coerceIn(1.5f, 12f), BlurMaskFilter.Blur.NORMAL)
            }
            canvas.save()
            canvas.translate(1.5f * unitScale, 3.0f * unitScale)
            canvas.drawPath(path, sp)
            canvas.restore()
        }
        when (brush) {
            DrawBrush.MARKER -> {
                val shadow = Paint(strokePaint).apply {
                    strokeWidth = strokePx * 1.24f
                    color = packArgb((64 * op).roundToInt(), 4, 6, 10)
                }
                canvas.save()
                canvas.translate(0f, 1.5f * unitScale)
                canvas.drawPath(path, shadow)
                canvas.restore()

                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(primary, (232 * op).roundToInt())
                canvas.drawPath(path, strokePaint)
                if (strokePx >= 3.5f * unitScale) {
                    strokePaint.strokeWidth = strokePx * 0.32f
                    strokePaint.color = withAlpha(highlight, (92 * op).roundToInt())
                    canvas.drawPath(path, strokePaint)
                }
            }

            DrawBrush.HIGHLIGHTER -> {
                strokePaint.strokeCap = Paint.Cap.SQUARE
                strokePaint.strokeJoin = Paint.Join.MITER
                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(primary, (98 * op).roundToInt())
                canvas.drawPath(path, strokePaint)

                strokePaint.strokeWidth = strokePx * 0.52f
                strokePaint.color = withAlpha(highlight, (42 * op).roundToInt())
                canvas.drawPath(path, strokePaint)
            }

            DrawBrush.PEN -> {
                val outline = Paint(strokePaint).apply {
                    strokeWidth = strokePx + 2f * unitScale
                    color = packArgb((118 * op).roundToInt(), 6, 8, 12)
                }
                canvas.drawPath(path, outline)
                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(primary, (248 * op).roundToInt())
                canvas.drawPath(path, strokePaint)
            }

            DrawBrush.NEON -> {
                val glow = Paint(strokePaint).apply {
                    maskFilter = BlurMaskFilter((strokePx * 0.9f).coerceIn(2f, 24f), BlurMaskFilter.Blur.NORMAL)
                    strokeWidth = strokePx * 2.6f
                    color = withAlpha(primary, (96 * op).roundToInt())
                }
                canvas.drawPath(path, glow)

                strokePaint.strokeWidth = strokePx * 1.65f
                strokePaint.color = withAlpha(primary, (128 * op).roundToInt())
                canvas.drawPath(path, strokePaint)

                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(primary, (248 * op).roundToInt())
                canvas.drawPath(path, strokePaint)

                strokePaint.strokeWidth = (strokePx * 0.4f).coerceAtLeast(1.5f)
                strokePaint.color = withAlpha(highlight, (224 * op).roundToInt())
                canvas.drawPath(path, strokePaint)
            }

            DrawBrush.PENCIL -> {
                // Textured graphite pencil feel: matte base + fine broken grain pass + slight offset graphite tooth
                val grainDash = DashPathEffect(floatArrayOf(max(2f, strokePx * 1.1f), max(1.2f, strokePx * 0.55f)), 0f)
                strokePaint.strokeWidth = strokePx * 0.95f
                strokePaint.color = withAlpha(primary, (175 * op).roundToInt())
                canvas.drawPath(path, strokePaint)

                val toothPaint = Paint(strokePaint).apply {
                    pathEffect = dashEffect ?: grainDash
                    strokeWidth = strokePx * 0.78f
                    color = withAlpha(mixColor(primary, 30, 35, 42, 0.25f), (145 * op).roundToInt())
                }
                canvas.save()
                canvas.translate(0.7f * unitScale, 0.5f * unitScale)
                canvas.drawPath(path, toothPaint)
                canvas.restore()

                val lightGrain = Paint(strokePaint).apply {
                    pathEffect = dashEffect ?: DashPathEffect(floatArrayOf(max(1.5f, strokePx * 0.7f), max(1.8f, strokePx * 0.9f)), 2f)
                    strokeWidth = strokePx * 0.45f
                    color = withAlpha(highlight, (85 * op).roundToInt())
                }
                canvas.drawPath(path, lightGrain)
            }

            DrawBrush.AIRBRUSH -> {
                // Soft BlurMaskFilter feathered spray / shading
                val outerBlur = (strokePx * 0.95f).coerceIn(4f, 36f)
                val sprayOuter = Paint(strokePaint).apply {
                    maskFilter = BlurMaskFilter(outerBlur, BlurMaskFilter.Blur.NORMAL)
                    strokeWidth = strokePx * 1.45f
                    color = withAlpha(primary, (86 * op).roundToInt())
                }
                canvas.drawPath(path, sprayOuter)

                val sprayCore = Paint(strokePaint).apply {
                    maskFilter = BlurMaskFilter((outerBlur * 0.48f).coerceAtLeast(2f), BlurMaskFilter.Blur.NORMAL)
                    strokeWidth = strokePx * 0.75f
                    color = withAlpha(primary, (142 * op).roundToInt())
                }
                canvas.drawPath(path, sprayCore)
            }

            DrawBrush.CALLIGRAPHY -> {
                // Angled 45-degree chisel-nib ribbon stroke: broad downstrokes, crisp hairline cross-strokes
                val pm = PathMeasure(path, false)
                val nibHalf = strokePx * 0.58f
                val nibDx = nibHalf * 0.7071f
                val nibDy = -nibHalf * 0.7071f
                val nibPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeCap = Paint.Cap.BUTT
                    strokeWidth = max(2.2f, strokePx * 0.26f)
                    color = withAlpha(primary, (238 * op).roundToInt())
                }
                val pos = FloatArray(2)
                var hasContour = false
                while (true) {
                    val len = pm.length
                    if (len > 0f) {
                        hasContour = true
                        val step = max(1.4f, strokePx * 0.16f)
                        var d = 0f
                        while (d <= len) {
                            if (pm.getPosTan(d, pos, null)) {
                                canvas.drawLine(pos[0] - nibDx, pos[1] - nibDy, pos[0] + nibDx, pos[1] + nibDy, nibPaint)
                            }
                            d += step
                        }
                        if (pm.getPosTan(len, pos, null)) {
                            canvas.drawLine(pos[0] - nibDx, pos[1] - nibDy, pos[0] + nibDx, pos[1] + nibDy, nibPaint)
                        }
                    }
                    if (!pm.nextContour()) break
                }
                if (!hasContour) {
                    strokePaint.strokeCap = Paint.Cap.SQUARE
                    strokePaint.strokeWidth = strokePx
                    strokePaint.color = withAlpha(primary, (238 * op).roundToInt())
                    canvas.drawPath(path, strokePaint)
                }
            }

            DrawBrush.ERASER -> {
                // Clear stroke (used when flattening eraser directly onto raster layer)
                val erasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                    strokeWidth = strokePx
                    xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
                }
                canvas.drawPath(path, erasePaint)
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
        unitScale: Float,
        opacity: Float = 1f
    ) {
        val text = shape.text.trim()
        if (text.isEmpty()) return
        val op = opacity.coerceIn(0.05f, 1f)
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
                color = packArgb((228 * op).roundToInt(), 8, 11, 16)
            }
            val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.4f * unitScale
                color = withAlpha(primary, (215 * op).roundToInt())
            }
            canvas.drawRoundRect(rect, rad, rad, bg)
            canvas.drawRoundRect(rect, rad, rad, border)

            tp.color = withAlpha(0xFFF8FAFC.toInt(), (250 * op).roundToInt())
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
                color = if (darkInk) packArgb((225 * op).roundToInt(), 255, 255, 255) else packArgb((215 * op).roundToInt(), 6, 8, 12)
            }
            canvas.drawText(ellip, drawX, baseline, halo)
            tp.color = withAlpha(if (darkInk) primary else highlight, (250 * op).roundToInt())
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
        unitScale: Float,
        opacity: Float = 1f
    ) {
        val op = opacity.coerceIn(0.05f, 1f)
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
        var haloColor = packArgb((210 * op).roundToInt(), 6, 8, 12)

        when (boxStyle) {
            TextBoxStyle.GLASS -> {
                bodyColor = withAlpha(0xFFF4F7FB.toInt(), (250 * op).roundToInt())
                headerColor = withAlpha(highlight, (250 * op).roundToInt())
            }
            TextBoxStyle.PAPER -> {
                bodyColor = withAlpha(if (darkAccent) primary else 0xFF0F172A.toInt(), (250 * op).roundToInt())
                headerColor = withAlpha(if (darkAccent) primary else 0xFF1E3A8A.toInt(), (250 * op).roundToInt())
            }
            TextBoxStyle.STICKY -> {
                bodyColor = withAlpha(0xFF1F2937.toInt(), (250 * op).roundToInt())
                headerColor = withAlpha(if (darkAccent) primary else 0xFF92400E.toInt(), (250 * op).roundToInt())
            }
            TextBoxStyle.TRANSPARENT -> {
                useHalo = true
                bodyColor = withAlpha(if (darkAccent) primary else highlight, (250 * op).roundToInt())
                headerColor = bodyColor
                haloColor = if (darkAccent) packArgb((228 * op).roundToInt(), 255, 255, 255) else packArgb((215 * op).roundToInt(), 6, 8, 12)
            }
            TextBoxStyle.OUTLINE -> {
                useHalo = true
                bodyColor = withAlpha(if (darkAccent) primary else 0xFFF4F7FB.toInt(), (250 * op).roundToInt())
                headerColor = withAlpha(if (darkAccent) primary else highlight, (250 * op).roundToInt())
                haloColor = if (darkAccent) packArgb((210 * op).roundToInt(), 255, 255, 255) else packArgb((180 * op).roundToInt(), 6, 8, 12)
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
                bgPaint.color = packArgb((226 * op).roundToInt(), 8, 12, 20)
                canvas.drawRoundRect(rect, rad, rad, bgPaint)
                borderPaint.strokeWidth = 1.4f * unitScale
                borderPaint.color = withAlpha(primary, (210 * op).roundToInt())
                canvas.drawRoundRect(rect, rad, rad, borderPaint)
            }
            TextBoxStyle.PAPER -> {
                bgPaint.color = packArgb((244 * op).roundToInt(), 255, 255, 255)
                canvas.drawRoundRect(rect, rad, rad, bgPaint)
                borderPaint.strokeWidth = 1.2f * unitScale
                borderPaint.color = packArgb((230 * op).roundToInt(), 0xCB, 0xD5, 0xE1)
                canvas.drawRoundRect(rect, rad, rad, borderPaint)
            }
            TextBoxStyle.STICKY -> {
                bgPaint.color = packArgb((242 * op).roundToInt(), 0xFE, 0xF3, 0xC7)
                canvas.drawRoundRect(rect, rad, rad, bgPaint)
                borderPaint.strokeWidth = 1.3f * unitScale
                borderPaint.color = packArgb((228 * op).roundToInt(), 0xF5, 0x9E, 0x0B)
                canvas.drawRoundRect(rect, rad, rad, borderPaint)
            }
            TextBoxStyle.TRANSPARENT -> Unit
            TextBoxStyle.OUTLINE -> {
                bgPaint.color = packArgb((38 * op).roundToInt(), 8, 12, 20)
                canvas.drawRoundRect(rect, rad, rad, bgPaint)
                borderPaint.strokeWidth = 1.6f * unitScale
                borderPaint.color = withAlpha(primary, (235 * op).roundToInt())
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
