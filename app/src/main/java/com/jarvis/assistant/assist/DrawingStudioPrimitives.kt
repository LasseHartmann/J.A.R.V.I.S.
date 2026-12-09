package com.jarvis.assistant.assist

import com.jarvis.assistant.agent.ModelTier
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure-JVM surgical patch applied to an active screen drawing or floating image canvas vector layer.
 */
data class DrawingShapePatch(
    val action: String, // "move", "scale", "rotate", "restyle", "delete", "add"
    val shapeId: String = "",
    val dx: Float? = null,
    val dy: Float? = null,
    val x: Float? = null,
    val y: Float? = null,
    val scaleFactor: Float? = null,
    val color: String? = null,
    val brush: String? = null,
    val strokeWidth: Float? = null,
    val opacity: Float? = null,
    val rotation: Float? = null,
    val fill: Boolean? = null,
    val text: String? = null,
    val title: String? = null,
    val label: String? = null,
    val shapeJson: JSONObject? = null,
    val shapeIds: List<String> = emptyList(),
    val group: String? = null,
    val angleDeg: Float? = null
)

/**
 * Pure-JVM parsed result of Pass-2 visual self-verification critique ("Draw -> Inspect -> Refine").
 */
data class DrawingVerificationCritique(
    val ok: Boolean,
    val patches: List<DrawingShapePatch> = emptyList(),
    val replaceAllArray: JSONArray? = null,
    val notes: String = ""
)

/**
 * Pure-JVM calibration tick entry for the 10x10 0..1000 coordinate vision grounding grid.
 */
data class CalibrationTick(
    val value: Int,
    val xPx: Float,
    val yPx: Float
)

/**
 * Pure-JVM semantic shape ID generator (e.g. "top_hat_brim", "arrow_1", "note_1").
 */
object ShapeIdGenerator {

    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

    fun sanitizeId(raw: String?): String {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
            .replace(NON_ALNUM_REGEX, "_")
            .trim('_')
            .take(32)
        return clean
    }

    fun basePrefixForType(type: String): String = when (type.trim().lowercase(Locale.US)) {
        "textbox" -> "note"
        "freehand" -> "stroke"
        "svg_path" -> "path"
        "rounded_rect" -> "rect"
        "badge_icon" -> "badge"
        "bracket", "brace" -> "brace"
        "" -> "shape"
        else -> sanitizeId(type).ifBlank { "shape" }
    }

    fun ensureSemanticId(
        rawId: String?,
        type: String,
        label: String = "",
        text: String = "",
        title: String = "",
        existingIds: MutableSet<String>
    ): String {
        val explicit = sanitizeId(rawId)
        if (explicit.isNotEmpty()) {
            return deduplicate(explicit, existingIds, forceNumericSuffix = false)
        }
        val semanticHint = listOf(label, title, text.lineSequence().firstOrNull().orEmpty())
            .firstOrNull { it.isNotBlank() }
            ?.let { sanitizeId(it).take(24) }
            .orEmpty()
        if (semanticHint.length >= 2) {
            return deduplicate(semanticHint, existingIds, forceNumericSuffix = false)
        }
        val prefix = basePrefixForType(type)
        return deduplicate(prefix, existingIds, forceNumericSuffix = true)
    }

    private fun deduplicate(
        base: String,
        existingIds: MutableSet<String>,
        forceNumericSuffix: Boolean
    ): String {
        if (!forceNumericSuffix && existingIds.add(base)) {
            return base
        }
        var n = if (forceNumericSuffix) 1 else 2
        while (true) {
            val candidate = "${base}_$n"
            if (existingIds.add(candidate)) return candidate
            n++
        }
    }
}

/**
 * Shared pure-JVM geometry, verification heuristics, hit-testing, and surgical vector patch helpers
 * for J.A.R.V.I.S. v6.0.0 Drawing Studio.
 */
object DrawingStudioHelper {

    val CALIBRATION_GRID_STEPS: IntArray = intArrayOf(100, 200, 300, 400, 500, 600, 700, 800, 900)

    private val VERIFY_PROMPT_HINTS = listOf(
        "sketch", "hat", "worksheet", "diagram", "illustration", "portrait", "precise", "exact",
        "draw a ", "face", "person", "anatomy", "circuit", "chart", "map", "graph", "blueprint",
        "arbeitsblatt", "skizze", "diagramm", "hut", "genau", "präzise", "porträt", "zeichne ein",
        "fill in", "ausfüllen", "solve", "label every", "callout", "flowchart"
    )

    private val GENERATIVE_PAINT_HINTS = listOf(
        "photorealistic", "realistic", "inpaint", "remove the ", "replace the ", "change the background",
        "make it look like", "oil painting", "watercolor", "anime style", "cyberpunk", "relight",
        "add sunglasses", "put sunglasses", "add a real", "studio lighting", "remove background",
        "ai paint", "ai_paint", "entferne den ", "hintergrund ändern", "realistisch", "fotorealistisch"
    )

    fun computeCalibrationGridTicks(width: Int, height: Int): List<CalibrationTick> {
        if (width <= 0 || height <= 0) return emptyList()
        return CALIBRATION_GRID_STEPS.map { step ->
            val frac = step / 1000f
            CalibrationTick(
                value = step,
                xPx = width * frac,
                yPx = height * frac
            )
        }
    }

    /**
     * Phase 1 heuristic deciding whether Pass-2 Visual Self-Verification ("Draw -> Inspect -> Refine")
     * runs automatically after Pass-1 generation.
     */
    fun shouldVerifyDrawing(
        prompt: String,
        complexity: String = "auto",
        verifyParam: Boolean? = null,
        routeTier: ModelTier = ModelTier.FAST,
        shapeCount: Int = 0
    ): Boolean {
        if (verifyParam == true) return true
        if (verifyParam == false) return false
        val cleanComp = complexity.trim().lowercase(Locale.US)
        if (cleanComp == "complex" || cleanComp == "frontier") return true
        if (routeTier != ModelTier.FAST) return true
        if (shapeCount >= 5) return true
        val lower = prompt.trim().lowercase(Locale.US)
        return VERIFY_PROMPT_HINTS.any { lower.contains(it) }
    }

    fun isGenerativePaintPrompt(prompt: String): Boolean {
        val lower = prompt.trim().lowercase(Locale.US)
        if (lower.isEmpty()) return false
        return GENERATIVE_PAINT_HINTS.any { lower.contains(it) }
    }

    fun normalizeDeltaOrCoord(raw: Double?): Float? {
        if (raw == null || raw.isNaN() || raw.isInfinite()) return null
        val norm = if (abs(raw) > 1.0) raw / 1000.0 else raw
        return norm.toFloat().coerceIn(-1f, 1f)
    }

    /**
     * Generates normalized 0..1 vertices for regular polygons (`innerRadiusRatio == null`)
     * or multi-pointed stars (`innerRadiusRatio != null`).
     */
    fun computeRegularPolygonPoints(
        cx: Float,
        cy: Float,
        rx: Float,
        ry: Float,
        sides: Int,
        rotationDeg: Float = 0f,
        innerRadiusRatio: Float? = null
    ): List<Pair<Float, Float>> {
        val n = sides.coerceIn(3, 24)
        val startAngleRad = Math.toRadians(rotationDeg.toDouble() - 90.0)
        val out = ArrayList<Pair<Float, Float>>(if (innerRadiusRatio != null) n * 2 else n)
        if (innerRadiusRatio != null) {
            val ratio = innerRadiusRatio.coerceIn(0.15f, 0.90f)
            val total = n * 2
            val step = (2.0 * PI) / total
            for (i in 0 until total) {
                val theta = startAngleRad + i * step
                val rScale = if (i % 2 == 0) 1f else ratio
                val px = (cx + cos(theta).toFloat() * rx * rScale).coerceIn(0f, 1f)
                val py = (cy + sin(theta).toFloat() * ry * rScale).coerceIn(0f, 1f)
                out.add(px to py)
            }
        } else {
            val step = (2.0 * PI) / n
            for (i in 0 until n) {
                val theta = startAngleRad + i * step
                val px = (cx + cos(theta).toFloat() * rx).coerceIn(0f, 1f)
                val py = (cy + sin(theta).toFloat() * ry).coerceIn(0f, 1f)
                out.add(px to py)
            }
        }
        return out
    }

    /**
     * Parses `fill_gradient` JSON (supports object `{"start":"#...","end":"#...","type":"linear|radial"}`,
     * 2-element array `["#...","#..."]`, or flat fields `fill_gradient_start` / `fill_gradient_end` / `gradient_type`).
     */
    fun parseFillGradient(obj: JSONObject): Triple<String, String, String> {
        var start = obj.optString("fill_gradient_start", "").ifBlank {
            obj.optString("fillGradientStart", "")
        }.trim()
        var end = obj.optString("fill_gradient_end", "").ifBlank {
            obj.optString("fillGradientEnd", "")
        }.trim()
        var gradType = obj.optString("gradient_type", "").ifBlank {
            obj.optString("gradientType", "linear")
        }.trim().lowercase(Locale.US)

        when (val fg = obj.opt("fill_gradient") ?: obj.opt("fillGradient") ?: obj.opt("gradient")) {
            is JSONArray -> {
                if (fg.length() >= 2) {
                    if (start.isBlank()) start = fg.optString(0, "").trim()
                    if (end.isBlank()) end = fg.optString(1, "").trim()
                }
            }
            is JSONObject -> {
                if (start.isBlank()) {
                    start = fg.optString("start", "").ifBlank { fg.optString("from", "") }.trim()
                }
                if (end.isBlank()) {
                    end = fg.optString("end", "").ifBlank { fg.optString("to", "") }.trim()
                }
                val t = fg.optString("type", "").trim().lowercase(Locale.US)
                if (t.isNotBlank()) gradType = t
            }
        }
        val cleanType = if (gradType == "radial") "radial" else "linear"
        return Triple(start, end, cleanType)
    }

    fun normalizeArrowHead(raw: String?): String = when (raw?.trim()?.lowercase(Locale.US)) {
        "double", "both", "bidirectional" -> "double"
        "hollow", "open", "outline" -> "hollow"
        "dot", "circle", "bullet" -> "dot"
        else -> "single"
    }

    fun normalizeBadgeIcon(raw: String?): String {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return when (clean) {
            "check", "checkmark", "tick", "ok", "done" -> "check"
            "cross", "x", "wrong", "error", "close" -> "cross"
            "warning", "warn", "alert", "exclamation", "!" -> "warning"
            "star", "favorite", "fav" -> "star"
            "pin", "location", "marker" -> "pin"
            "1", "2", "3", "4", "5", "6", "7", "8", "9" -> clean
            else -> if (clean.length == 1 && clean[0] in '1'..'9') clean else "check"
        }
    }

    fun isAllShapeTarget(shapeId: String?): Boolean {
        val clean = shapeId?.trim()?.lowercase(Locale.US).orEmpty()
        return clean == "all" || clean == "*" || clean == "everything" || clean == "entire" || clean == "drawing"
    }

    /**
     * Parses Pass-2 Vision critique or post-drawing refine JSON response:
     * `{"ok": true}` OR `{"ok": false, "patches": [...], "replace_all": [...]}` OR direct patch array `[...]`.
     */
    fun parseVerificationCritique(raw: String): DrawingVerificationCritique {
        val cleaned = VisualOverlayHtmlBuilder.stripMarkdownFences(raw).trim()
        if (cleaned.isEmpty()) return DrawingVerificationCritique(ok = true)
        if (cleaned.startsWith("[")) {
            val directPatches = parsePatchesArrayJson(cleaned)
            return if (directPatches.isEmpty()) {
                DrawingVerificationCritique(ok = true)
            } else {
                DrawingVerificationCritique(ok = false, patches = directPatches)
            }
        }
        val jsonStr = if (cleaned.startsWith("{")) cleaned else {
            Regex("\\{.*\\}", RegexOption.DOT_MATCHES_ALL).find(cleaned)?.value ?: return DrawingVerificationCritique(ok = true)
        }
        val root = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return DrawingVerificationCritique(ok = true)
        val ok = root.optBoolean("ok", false)
        val notes = root.optString("notes", "")
            .ifBlank { root.optString("summary", "") }
            .ifBlank { root.optString("reason", "") }
            .trim()
        if (ok) {
            return DrawingVerificationCritique(ok = true, notes = notes)
        }

        val replaceAll = root.optJSONArray("replace_all") ?: root.optJSONArray("replaceAll")
        if (replaceAll != null && replaceAll.length() > 0) {
            return DrawingVerificationCritique(ok = false, replaceAllArray = replaceAll, notes = notes)
        }

        val patchesArr = root.optJSONArray("patches") ?: root.optJSONArray("fixes") ?: root.optJSONArray("edits")
        val patches = mutableListOf<DrawingShapePatch>()
        if (patchesArr != null) {
            for (i in 0 until patchesArr.length()) {
                val pObj = patchesArr.optJSONObject(i) ?: continue
                parsePatchObject(pObj)?.let { patches.add(it) }
            }
        }
        return if (patches.isEmpty()) {
            DrawingVerificationCritique(ok = true, notes = notes)
        } else {
            DrawingVerificationCritique(ok = false, patches = patches, notes = notes)
        }
    }

    /**
     * Parses a JSON array (or `{"patches":[...]}` wrapper or single patch object) into typed [DrawingShapePatch]es.
     */
    fun parsePatchesArrayJson(raw: String): List<DrawingShapePatch> {
        val cleaned = VisualOverlayHtmlBuilder.stripMarkdownFences(raw).trim()
        if (cleaned.isEmpty()) return emptyList()
        val arr: JSONArray? = when {
            cleaned.startsWith("[") -> runCatching { JSONArray(cleaned) }.getOrNull()
            cleaned.startsWith("{") -> {
                val obj = runCatching { JSONObject(cleaned) }.getOrNull()
                if (obj == null) null
                else obj.optJSONArray("patches")
                    ?: obj.optJSONArray("edits")
                    ?: obj.optJSONArray("fixes")
                    ?: JSONArray().put(obj)
            }
            else -> {
                val match = Regex("\\[.*\\]", RegexOption.DOT_MATCHES_ALL).find(cleaned)?.value
                match?.let { runCatching { JSONArray(it) }.getOrNull() }
            }
        }
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val pObj = arr.optJSONObject(i) ?: continue
                parsePatchObject(pObj)?.let { add(it) }
            }
        }
    }

    fun parseShapeIdsList(raw: Any?): List<String> {
        val out = LinkedHashSet<String>()
        when (raw) {
            null, JSONObject.NULL -> Unit
            is JSONArray -> {
                for (i in 0 until raw.length()) {
                    val s = raw.optString(i, "").trim()
                    if (s.isNotEmpty()) out.add(s)
                }
            }
            is Iterable<*> -> {
                raw.forEach { item ->
                    val s = item?.toString()?.trim().orEmpty()
                    if (s.isNotEmpty()) out.add(s)
                }
            }
            is String -> {
                val t = raw.trim()
                if (t.startsWith("[")) {
                    val arr = runCatching { JSONArray(t) }.getOrNull()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val s = arr.optString(i, "").trim()
                            if (s.isNotEmpty()) out.add(s)
                        }
                    }
                } else if (t.isNotEmpty()) {
                    t.split(',', ';').forEach { part ->
                        val s = part.trim()
                        if (s.isNotEmpty()) out.add(s)
                    }
                }
            }
        }
        return out.toList()
    }

    fun parsePatchObject(obj: JSONObject): DrawingShapePatch? {
        val action = obj.optString("action", "").ifBlank { obj.optString("op", "") }
            .trim().lowercase(Locale.US).replace('-', '_')
        if (action !in setOf("move", "scale", "rotate", "restyle", "delete", "add")) return null

        fun optD(vararg keys: String): Double? {
            for (k in keys) {
                if (obj.has(k) && !obj.isNull(k)) {
                    val v = obj.opt(k)
                    val d = when (v) {
                        is Number -> v.toDouble()
                        is String -> v.trim().toDoubleOrNull()
                        else -> null
                    }
                    if (d != null && !d.isNaN() && !d.isInfinite()) return d
                }
            }
            return null
        }

        fun optS(vararg keys: String): String? {
            for (k in keys) {
                if (obj.has(k) && !obj.isNull(k)) {
                    val s = obj.optString(k, "").trim()
                    if (s.isNotEmpty() && !s.equals("null", ignoreCase = true)) return s
                }
            }
            return null
        }

        val rawShapeIds = when {
            obj.has("shape_ids") && !obj.isNull("shape_ids") -> parseShapeIdsList(obj.opt("shape_ids"))
            obj.has("shapeIds") && !obj.isNull("shapeIds") -> parseShapeIdsList(obj.opt("shapeIds"))
            else -> emptyList()
        }
        val explicitAngleDeg = optD("angle_deg", "angleDeg", "delta_angle", "degrees", "angle_delta")?.toFloat()
        val explicitRotation = optD("rotation")?.toFloat()
        val fallbackAngle = optD("angle")?.toFloat()
        val angleDeg = explicitAngleDeg ?: if (action == "rotate" && explicitRotation == null) fallbackAngle else null
        val rotation = explicitRotation ?: if (action != "rotate") fallbackAngle else null

        val shapeJson = obj.optJSONObject("shape") ?: if (action == "add" && (obj.has("type") || obj.has("points") || obj.has("text"))) obj else null
        return DrawingShapePatch(
            action = action,
            shapeId = optS("shape_id", "shapeId", "id").orEmpty(),
            dx = normalizeDeltaOrCoord(optD("dx")),
            dy = normalizeDeltaOrCoord(optD("dy")),
            x = normalizeDeltaOrCoord(optD("x")),
            y = normalizeDeltaOrCoord(optD("y")),
            scaleFactor = optD("scale_factor", "scaleFactor", "scale")?.toFloat()?.coerceIn(0.1f, 5.0f),
            color = optS("color", "accent_color"),
            brush = optS("brush"),
            strokeWidth = optD("stroke_width", "strokeWidth")?.toFloat()?.coerceIn(1f, 56f),
            opacity = optD("opacity")?.toFloat()?.coerceIn(0.05f, 1f),
            rotation = rotation,
            fill = if (obj.has("fill") && !obj.isNull("fill")) obj.optBoolean("fill") else null,
            text = optS("text"),
            title = optS("title"),
            label = optS("label"),
            shapeJson = shapeJson,
            shapeIds = rawShapeIds,
            group = optS("group", "group_id", "groupId"),
            angleDeg = angleDeg
        )
    }

    /**
     * Translates all coordinates of a [DrawShape] by normalized `(dx01, dy01)`.
     */
    fun translateDrawShape(shape: DrawShape, dx01: Float, dy01: Float): DrawShape {
        fun shiftX(v: Float): Float = (v + dx01).coerceIn(0f, 1f)
        fun shiftY(v: Float): Float = (v + dy01).coerceIn(0f, 1f)
        return when (shape.type) {
            "freehand", "polygon", "star" -> {
                val movedPts = shape.points.map { (px, py) -> shiftX(px) to shiftY(py) }
                shape.copy(
                    points = movedPts,
                    x1 = if (shape.x1 != 0f || shape.y1 != 0f) shiftX(shape.x1) else shape.x1,
                    y1 = if (shape.x1 != 0f || shape.y1 != 0f) shiftY(shape.y1) else shape.y1
                )
            }
            "line", "arrow", "rect", "bracket", "brace" -> shape.copy(
                x1 = shiftX(shape.x1),
                y1 = shiftY(shape.y1),
                x2 = shiftX(shape.x2),
                y2 = shiftY(shape.y2)
            )
            "textbox" -> shape.copy(
                x1 = shiftX(shape.x1),
                y1 = shiftY(shape.y1),
                x2 = if (shape.x2 > 0f) shiftX(shape.x2) else shape.x2,
                y2 = if (shape.y2 > 0f) shiftY(shape.y2) else shape.y2
            )
            "callout" -> shape.copy(
                x1 = shiftX(shape.x1),
                y1 = shiftY(shape.y1),
                x2 = if (shape.x2 > 0f) shiftX(shape.x2) else shape.x2,
                y2 = if (shape.y2 > 0f) shiftY(shape.y2) else shape.y2,
                tailX = if (!shape.tailX.isNaN()) shiftX(shape.tailX) else Float.NaN,
                tailY = if (!shape.tailY.isNaN()) shiftY(shape.tailY) else Float.NaN
            )
            "circle", "text", "badge_icon" -> shape.copy(
                x1 = shiftX(shape.x1),
                y1 = shiftY(shape.y1)
            )
            "svg_path" -> shape.copy(
                svgPath = translateSvgPath(shape.svgPath, dx01, dy01)
            )
            else -> shape.copy(x1 = shiftX(shape.x1), y1 = shiftY(shape.y1))
        }
    }

    fun moveDrawShapeTo(shape: DrawShape, targetX01: Float?, targetY01: Float?): DrawShape {
        val bounds = computeDrawShapeBounds01(shape)
        val cx = (bounds[0] + bounds[2]) * 0.5f
        val cy = (bounds[1] + bounds[3]) * 0.5f
        val dx = if (targetX01 != null) targetX01 - cx else 0f
        val dy = if (targetY01 != null) targetY01 - cy else 0f
        return translateDrawShape(shape, dx, dy)
    }

    fun computeCombinedDrawBounds01(shapes: List<DrawShape>): FloatArray {
        if (shapes.isEmpty()) return floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)
        var minL = 1f; var minT = 1f; var maxR = 0f; var maxB = 0f
        for (s in shapes) {
            val b = computeDrawShapeBounds01(s)
            if (b[0] < minL) minL = b[0]
            if (b[1] < minT) minT = b[1]
            if (b[2] > maxR) maxR = b[2]
            if (b[3] > maxB) maxB = b[3]
        }
        return floatArrayOf(minL.coerceIn(0f, 1f), minT.coerceIn(0f, 1f), maxR.coerceIn(0f, 1f), maxB.coerceIn(0f, 1f))
    }

    fun computeCombinedNormalizedBounds01(shapes: List<NormalizedCanvasShape>): FloatArray {
        if (shapes.isEmpty()) return floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)
        var minL = 1f; var minT = 1f; var maxR = 0f; var maxB = 0f
        for (s in shapes) {
            val b = computeNormalizedShapeBounds01(s)
            if (b[0] < minL) minL = b[0]
            if (b[1] < minT) minT = b[1]
            if (b[2] > maxR) maxR = b[2]
            if (b[3] > maxB) maxB = b[3]
        }
        return floatArrayOf(minL.coerceIn(0f, 1f), minT.coerceIn(0f, 1f), maxR.coerceIn(0f, 1f), maxB.coerceIn(0f, 1f))
    }

    /**
     * Scales a [DrawShape] by [scaleFactor] around normalized pivot `(pivotX01, pivotY01)`,
     * clamping every output coordinate cleanly inside `0..1`.
     */
    fun scaleDrawShape(shape: DrawShape, scaleFactor: Float, pivotX01: Float, pivotY01: Float): DrawShape {
        val factor = scaleFactor.coerceIn(0.1f, 5.0f)
        fun sx(v: Float): Float = (pivotX01 + (v - pivotX01) * factor).coerceIn(0f, 1f)
        fun sy(v: Float): Float = (pivotY01 + (v - pivotY01) * factor).coerceIn(0f, 1f)
        return when (shape.type) {
            "freehand", "polygon", "star" -> {
                val scaledPts = shape.points.map { (px, py) -> sx(px) to sy(py) }
                shape.copy(
                    points = scaledPts,
                    x1 = if (shape.x1 != 0f || shape.y1 != 0f) sx(shape.x1) else shape.x1,
                    y1 = if (shape.x1 != 0f || shape.y1 != 0f) sy(shape.y1) else shape.y1,
                    rx = (shape.rx * factor).coerceIn(0.008f, 0.5f),
                    ry = (shape.ry * factor).coerceIn(0.008f, 0.5f)
                )
            }
            "line", "arrow", "rect", "bracket", "brace" -> shape.copy(
                x1 = sx(shape.x1),
                y1 = sy(shape.y1),
                x2 = sx(shape.x2),
                y2 = sy(shape.y2)
            )
            "textbox" -> shape.copy(
                x1 = sx(shape.x1),
                y1 = sy(shape.y1),
                x2 = if (shape.x2 > 0f) sx(shape.x2) else shape.x2,
                y2 = if (shape.y2 > 0f) sy(shape.y2) else shape.y2,
                textSizeSp = (shape.textSizeSp * factor).coerceIn(9f, 56f)
            )
            "callout" -> shape.copy(
                x1 = sx(shape.x1),
                y1 = sy(shape.y1),
                x2 = if (shape.x2 > 0f) sx(shape.x2) else shape.x2,
                y2 = if (shape.y2 > 0f) sy(shape.y2) else shape.y2,
                tailX = if (!shape.tailX.isNaN()) sx(shape.tailX) else Float.NaN,
                tailY = if (!shape.tailY.isNaN()) sy(shape.tailY) else Float.NaN,
                textSizeSp = (shape.textSizeSp * factor).coerceIn(9f, 56f)
            )
            "circle", "badge_icon" -> shape.copy(
                x1 = sx(shape.x1),
                y1 = sy(shape.y1),
                rx = (shape.rx * factor).coerceIn(0.008f, 0.5f),
                ry = (shape.ry * factor).coerceIn(0.008f, 0.5f)
            )
            "text" -> shape.copy(
                x1 = sx(shape.x1),
                y1 = sy(shape.y1),
                textSizeSp = (shape.textSizeSp * factor).coerceIn(9f, 56f)
            )
            "svg_path" -> shape.copy(
                svgPath = scaleSvgPath(shape.svgPath, factor, pivotX01, pivotY01)
            )
            else -> shape.copy(
                x1 = sx(shape.x1),
                y1 = sy(shape.y1),
                x2 = if (shape.x2 > 0f) sx(shape.x2) else shape.x2,
                y2 = if (shape.y2 > 0f) sy(shape.y2) else shape.y2
            )
        }
    }

    /**
     * Scales an SVG path string in `0..1000` (or `0..1`) space around normalized pivot `(pivotX01, pivotY01)`.
     */
    fun scaleSvgPath(d: String, scaleFactor: Float, pivotX01: Float, pivotY01: Float): String {
        val cmds = SvgPathHelper.tokenizeSvgPath(d)
        if (cmds.isEmpty()) return d
        val factor = scaleFactor.coerceIn(0.1f, 5.0f)
        var maxAbs = 0f
        for (c in cmds) for (v in c.args) maxAbs = max(maxAbs, abs(v))
        val coordScale = if (maxAbs > 1.0f) 1000f else 1f
        val px = pivotX01 * coordScale
        val py = pivotY01 * coordScale
        val sb = StringBuilder()

        fun fmtAbs(v: Float): String = if (coordScale > 1f) v.coerceIn(0f, 1000f).roundToInt().toString()
        else String.format(Locale.US, "%.4f", v.coerceIn(0f, 1f))

        fun fmtRel(v: Float): String = if (coordScale > 1f) v.coerceIn(-1000f, 1000f).roundToInt().toString()
        else String.format(Locale.US, "%.4f", v.coerceIn(-1f, 1f))

        fun sx(v: Float): Float = px + (v - px) * factor
        fun sy(v: Float): Float = py + (v - py) * factor

        for (c in cmds) {
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(c.cmd)
            val a = c.args
            when (c.cmd) {
                'M', 'L', 'T' -> sb.append(' ').append(fmtAbs(sx(a[0]))).append(' ').append(fmtAbs(sy(a[1])))
                'H' -> sb.append(' ').append(fmtAbs(sx(a[0])))
                'V' -> sb.append(' ').append(fmtAbs(sy(a[0])))
                'Q', 'S' -> sb.append(' ').append(fmtAbs(sx(a[0]))).append(' ').append(fmtAbs(sy(a[1])))
                    .append(' ').append(fmtAbs(sx(a[2]))).append(' ').append(fmtAbs(sy(a[3])))
                'C' -> sb.append(' ').append(fmtAbs(sx(a[0]))).append(' ').append(fmtAbs(sy(a[1])))
                    .append(' ').append(fmtAbs(sx(a[2]))).append(' ').append(fmtAbs(sy(a[3])))
                    .append(' ').append(fmtAbs(sx(a[4]))).append(' ').append(fmtAbs(sy(a[5])))
                'Z', 'z' -> Unit
                else -> {
                    for (v in a) {
                        sb.append(' ').append(fmtRel(v * factor))
                    }
                }
            }
        }
        return sb.toString()
    }

    /**
     * Rotates a point `(x, y)` clockwise by `angleDeg` around pivot `(px, py)` in screen-space coordinates.
     */
    private fun rotatePoint01(x: Float, y: Float, cosA: Float, sinA: Float, px: Float, py: Float): Pair<Float, Float> {
        val dx = x - px
        val dy = y - py
        val nx = (px + dx * cosA - dy * sinA).coerceIn(0f, 1f)
        val ny = (py + dx * sinA + dy * cosA).coerceIn(0f, 1f)
        return nx to ny
    }

    /**
     * Rigidly rotates an SVG path string in `0..1000` (or `0..1`) space clockwise by [angleDeg]
     * around normalized pivot `(pivotX01, pivotY01)`.
     */
    fun rotateSvgPath(d: String, angleDeg: Float, pivotX01: Float, pivotY01: Float): String {
        if (abs(angleDeg) < 0.001f) return d
        val cmds = SvgPathHelper.tokenizeSvgPath(d)
        if (cmds.isEmpty()) return d
        var maxAbs = 0f
        for (c in cmds) for (v in c.args) maxAbs = max(maxAbs, abs(v))
        val coordScale = if (maxAbs > 1.0f) 1000f else 1f
        val px = pivotX01 * coordScale
        val py = pivotY01 * coordScale
        val rad = Math.toRadians(angleDeg.toDouble())
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()

        fun rot(x: Float, y: Float): Pair<Float, Float> {
            val dx = x - px
            val dy = y - py
            val nx = (px + dx * cosA - dy * sinA).coerceIn(0f, coordScale)
            val ny = (py + dx * sinA + dy * cosA).coerceIn(0f, coordScale)
            return nx to ny
        }

        fun fmt(v: Float): String = if (coordScale > 1f) v.coerceIn(0f, 1000f).roundToInt().toString()
        else String.format(Locale.US, "%.4f", v.coerceIn(0f, 1f))

        var curX = 0f
        var curY = 0f
        var startX = 0f
        var startY = 0f
        val sb = StringBuilder()

        fun appendPair(p: Pair<Float, Float>) {
            sb.append(' ').append(fmt(p.first)).append(' ').append(fmt(p.second))
        }

        for (c in cmds) {
            if (sb.isNotEmpty()) sb.append(' ')
            val a = c.args
            when (c.cmd) {
                'M' -> {
                    curX = a[0]; curY = a[1]; startX = curX; startY = curY
                    sb.append('M'); appendPair(rot(curX, curY))
                }
                'm' -> {
                    curX += a[0]; curY += a[1]; startX = curX; startY = curY
                    sb.append('M'); appendPair(rot(curX, curY))
                }
                'L' -> {
                    curX = a[0]; curY = a[1]
                    sb.append('L'); appendPair(rot(curX, curY))
                }
                'l' -> {
                    curX += a[0]; curY += a[1]
                    sb.append('L'); appendPair(rot(curX, curY))
                }
                'H' -> {
                    curX = a[0]
                    sb.append('L'); appendPair(rot(curX, curY))
                }
                'h' -> {
                    curX += a[0]
                    sb.append('L'); appendPair(rot(curX, curY))
                }
                'V' -> {
                    curY = a[0]
                    sb.append('L'); appendPair(rot(curX, curY))
                }
                'v' -> {
                    curY += a[0]
                    sb.append('L'); appendPair(rot(curX, curY))
                }
                'T' -> {
                    curX = a[0]; curY = a[1]
                    sb.append('T'); appendPair(rot(curX, curY))
                }
                't' -> {
                    curX += a[0]; curY += a[1]
                    sb.append('T'); appendPair(rot(curX, curY))
                }
                'Q', 'S' -> {
                    val p1 = rot(a[0], a[1])
                    curX = a[2]; curY = a[3]
                    val p2 = rot(curX, curY)
                    sb.append(c.cmd); appendPair(p1); appendPair(p2)
                }
                'q', 's' -> {
                    val p1 = rot(curX + a[0], curY + a[1])
                    curX += a[2]; curY += a[3]
                    val p2 = rot(curX, curY)
                    sb.append(c.cmd.uppercaseChar()); appendPair(p1); appendPair(p2)
                }
                'C' -> {
                    val p1 = rot(a[0], a[1])
                    val p2 = rot(a[2], a[3])
                    curX = a[4]; curY = a[5]
                    val p3 = rot(curX, curY)
                    sb.append('C'); appendPair(p1); appendPair(p2); appendPair(p3)
                }
                'c' -> {
                    val p1 = rot(curX + a[0], curY + a[1])
                    val p2 = rot(curX + a[2], curY + a[3])
                    curX += a[4]; curY += a[5]
                    val p3 = rot(curX, curY)
                    sb.append('C'); appendPair(p1); appendPair(p2); appendPair(p3)
                }
                'Z', 'z' -> {
                    curX = startX; curY = startY
                    sb.append('Z')
                }
            }
        }
        return sb.toString()
    }

    /**
     * Rigidly rotates a [DrawShape] clockwise by [angleDeg] around normalized pivot `(pivotX01, pivotY01)`.
     * - Vertex/endpoint shapes (`freehand`, `polygon`, `star`, `line`, `arrow`, `bracket`, `brace`, `svg_path`):
     *   rotate all vertices/endpoints/SVG control points directly.
     * - Box/center shapes (`rect`, `circle`, `text`, `textbox`, `callout`, `badge_icon`):
     *   rotate the shape center around `(pivotX01, pivotY01)` AND add [angleDeg] to `shape.rotation`.
     */
    fun rotateDrawShape(shape: DrawShape, angleDeg: Float, pivotX01: Float, pivotY01: Float): DrawShape {
        if (abs(angleDeg) < 0.001f) return shape
        val rad = Math.toRadians(angleDeg.toDouble())
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()
        fun rp(x: Float, y: Float): Pair<Float, Float> = rotatePoint01(x, y, cosA, sinA, pivotX01, pivotY01)

        return when (shape.type) {
            "freehand", "polygon", "star" -> {
                val rotPts = shape.points.map { (x, y) -> rp(x, y) }
                val (nx1, ny1) = if (shape.x1 != 0f || shape.y1 != 0f) rp(shape.x1, shape.y1) else shape.x1 to shape.y1
                shape.copy(points = rotPts, x1 = nx1, y1 = ny1)
            }
            "line", "arrow", "bracket", "brace" -> {
                val (nx1, ny1) = rp(shape.x1, shape.y1)
                val (nx2, ny2) = rp(shape.x2, shape.y2)
                shape.copy(x1 = nx1, y1 = ny1, x2 = nx2, y2 = ny2)
            }
            "rect" -> {
                val cx = (shape.x1 + shape.x2) * 0.5f
                val cy = (shape.y1 + shape.y2) * 0.5f
                val (ncx, ncy) = rp(cx, cy)
                val dx = ncx - cx
                val dy = ncy - cy
                shape.copy(
                    x1 = (shape.x1 + dx).coerceIn(0f, 1f),
                    y1 = (shape.y1 + dy).coerceIn(0f, 1f),
                    x2 = (shape.x2 + dx).coerceIn(0f, 1f),
                    y2 = (shape.y2 + dy).coerceIn(0f, 1f),
                    rotation = shape.rotation + angleDeg
                )
            }
            "textbox" -> {
                val b = computeDrawShapeBounds01(shape)
                val cx = (b[0] + b[2]) * 0.5f
                val cy = (b[1] + b[3]) * 0.5f
                val (ncx, ncy) = rp(cx, cy)
                val dx = ncx - cx
                val dy = ncy - cy
                shape.copy(
                    x1 = (shape.x1 + dx).coerceIn(0f, 1f),
                    y1 = (shape.y1 + dy).coerceIn(0f, 1f),
                    x2 = if (shape.x2 > 0f) (shape.x2 + dx).coerceIn(0f, 1f) else shape.x2,
                    y2 = if (shape.y2 > 0f) (shape.y2 + dy).coerceIn(0f, 1f) else shape.y2,
                    rotation = shape.rotation + angleDeg
                )
            }
            "callout" -> {
                val b = computeDrawShapeBounds01(shape)
                val cx = (b[0] + b[2]) * 0.5f
                val cy = (b[1] + b[3]) * 0.5f
                val (ncx, ncy) = rp(cx, cy)
                val dx = ncx - cx
                val dy = ncy - cy
                val (ntx, nty) = if (!shape.tailX.isNaN() && !shape.tailY.isNaN()) {
                    rp(shape.tailX, shape.tailY)
                } else {
                    Float.NaN to Float.NaN
                }
                shape.copy(
                    x1 = (shape.x1 + dx).coerceIn(0f, 1f),
                    y1 = (shape.y1 + dy).coerceIn(0f, 1f),
                    x2 = if (shape.x2 > 0f) (shape.x2 + dx).coerceIn(0f, 1f) else shape.x2,
                    y2 = if (shape.y2 > 0f) (shape.y2 + dy).coerceIn(0f, 1f) else shape.y2,
                    tailX = ntx,
                    tailY = nty,
                    rotation = shape.rotation + angleDeg
                )
            }
            "circle", "text", "badge_icon" -> {
                val (nx, ny) = rp(shape.x1, shape.y1)
                shape.copy(x1 = nx, y1 = ny, rotation = shape.rotation + angleDeg)
            }
            "svg_path" -> shape.copy(svgPath = rotateSvgPath(shape.svgPath, angleDeg, pivotX01, pivotY01))
            else -> {
                val (nx, ny) = rp(shape.x1, shape.y1)
                shape.copy(x1 = nx, y1 = ny, rotation = shape.rotation + angleDeg)
            }
        }
    }

    fun rotateNormalizedShape(shape: NormalizedCanvasShape, angleDeg: Float, pivotX01: Float, pivotY01: Float): NormalizedCanvasShape {
        if (abs(angleDeg) < 0.001f) return shape
        val rad = Math.toRadians(angleDeg.toDouble())
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()
        fun rp(x: Float, y: Float): Pair<Float, Float> = rotatePoint01(x, y, cosA, sinA, pivotX01, pivotY01)

        return when (shape.type) {
            "freehand", "polygon", "star" -> {
                val rotPts = shape.points.map { (x, y) -> rp(x, y) }
                val (nx1, ny1) = if (shape.x1 != 0f || shape.y1 != 0f) rp(shape.x1, shape.y1) else shape.x1 to shape.y1
                shape.copy(points = rotPts, x1 = nx1, y1 = ny1)
            }
            "line", "arrow", "bracket", "brace" -> {
                val (nx1, ny1) = rp(shape.x1, shape.y1)
                val (nx2, ny2) = rp(shape.x2, shape.y2)
                shape.copy(x1 = nx1, y1 = ny1, x2 = nx2, y2 = ny2)
            }
            "rect", "rounded_rect" -> {
                val cx = (shape.x1 + shape.x2) * 0.5f
                val cy = (shape.y1 + shape.y2) * 0.5f
                val (ncx, ncy) = rp(cx, cy)
                val dx = ncx - cx
                val dy = ncy - cy
                shape.copy(
                    x1 = (shape.x1 + dx).coerceIn(0f, 1f),
                    y1 = (shape.y1 + dy).coerceIn(0f, 1f),
                    x2 = (shape.x2 + dx).coerceIn(0f, 1f),
                    y2 = (shape.y2 + dy).coerceIn(0f, 1f),
                    rotation = shape.rotation + angleDeg
                )
            }
            "textbox" -> {
                val b = computeNormalizedShapeBounds01(shape)
                val cx = (b[0] + b[2]) * 0.5f
                val cy = (b[1] + b[3]) * 0.5f
                val (ncx, ncy) = rp(cx, cy)
                val dx = ncx - cx
                val dy = ncy - cy
                shape.copy(
                    x1 = (shape.x1 + dx).coerceIn(0f, 1f),
                    y1 = (shape.y1 + dy).coerceIn(0f, 1f),
                    x2 = if (shape.x2 > 0f) (shape.x2 + dx).coerceIn(0f, 1f) else shape.x2,
                    y2 = if (shape.y2 > 0f) (shape.y2 + dy).coerceIn(0f, 1f) else shape.y2,
                    rotation = shape.rotation + angleDeg
                )
            }
            "callout" -> {
                val b = computeNormalizedShapeBounds01(shape)
                val cx = (b[0] + b[2]) * 0.5f
                val cy = (b[1] + b[3]) * 0.5f
                val (ncx, ncy) = rp(cx, cy)
                val dx = ncx - cx
                val dy = ncy - cy
                val (ntx, nty) = if (!shape.tailX.isNaN() && !shape.tailY.isNaN()) {
                    rp(shape.tailX, shape.tailY)
                } else {
                    Float.NaN to Float.NaN
                }
                shape.copy(
                    x1 = (shape.x1 + dx).coerceIn(0f, 1f),
                    y1 = (shape.y1 + dy).coerceIn(0f, 1f),
                    x2 = if (shape.x2 > 0f) (shape.x2 + dx).coerceIn(0f, 1f) else shape.x2,
                    y2 = if (shape.y2 > 0f) (shape.y2 + dy).coerceIn(0f, 1f) else shape.y2,
                    tailX = ntx,
                    tailY = nty,
                    rotation = shape.rotation + angleDeg
                )
            }
            "circle", "ellipse", "text", "badge_icon" -> {
                val (nx, ny) = rp(shape.x1, shape.y1)
                shape.copy(x1 = nx, y1 = ny, rotation = shape.rotation + angleDeg)
            }
            "svg_path" -> shape.copy(svgPath = rotateSvgPath(shape.svgPath, angleDeg, pivotX01, pivotY01))
            else -> {
                val (nx, ny) = rp(shape.x1, shape.y1)
                shape.copy(x1 = nx, y1 = ny, rotation = shape.rotation + angleDeg)
            }
        }
    }

    /**
     * Multi-target shape index resolver supporting:
     * 1. `"all"` / `"*"` -> every shape
     * 2. Explicit `shapeIds` (or comma-separated `shapeId`) -> exact union of matched indices
     * 3. Explicit `group` -> every shape in that semantic group / prefix / token
     * 4. Exact single `id` match -> single shape
     * 5. Semantic group / prefix (`"${q}_"`) / token (`"_${q}_"`, `"_${q}"`) / substring match -> ALL matching shapes!
     */
    fun findMatchingIndices(
        size: Int,
        idAt: (Int) -> String,
        groupAt: (Int) -> String,
        labelAt: (Int) -> String,
        shapeId: String = "",
        shapeIds: List<String> = emptyList(),
        group: String? = null
    ): List<Int> {
        if (size <= 0) return emptyList()
        if (isAllShapeTarget(shapeId) || isAllShapeTarget(group) || shapeIds.any { isAllShapeTarget(it) }) {
            return (0 until size).toList()
        }

        // Explicit multi-ID union (either shapeIds list or comma-separated shapeId)
        val multiTokens = LinkedHashSet<String>()
        shapeIds.forEach { raw -> raw.trim().takeIf { it.isNotEmpty() }?.let { multiTokens.add(it) } }
        if (shapeId.contains(',')) {
            shapeId.split(',').forEach { part ->
                part.trim().takeIf { it.isNotEmpty() }?.let { multiTokens.add(it) }
            }
        }
        if (multiTokens.isNotEmpty()) {
            val matched = LinkedHashSet<Int>()
            for (tok in multiTokens) {
                val cleanTok = tok.lowercase(Locale.US)
                val sanTok = ShapeIdGenerator.sanitizeId(cleanTok).ifBlank { cleanTok }
                var foundExact = false
                for (i in 0 until size) {
                    if (idAt(i).equals(cleanTok, ignoreCase = true)) {
                        matched.add(i)
                        foundExact = true
                    }
                }
                if (!foundExact) {
                    for (i in 0 until size) {
                        val g = groupAt(i)
                        val id = idAt(i)
                        if (g.equals(cleanTok, true) || g.equals(sanTok, true) ||
                            id.startsWith("${sanTok}_", true) ||
                            id.contains("_${sanTok}_", true) ||
                            id.endsWith("_${sanTok}", true)
                        ) {
                            matched.add(i)
                        }
                    }
                }
            }
            return matched.sorted()
        }

        fun matchSemanticPool(rawQuery: String): List<Int> {
            val q = rawQuery.trim().lowercase(Locale.US)
            if (q.isEmpty()) return emptyList()
            val qSan = ShapeIdGenerator.sanitizeId(q).ifBlank { q }

            val groupOrToken = mutableListOf<Int>()
            for (i in 0 until size) {
                val id = idAt(i)
                val g = groupAt(i)
                if (g.equals(q, ignoreCase = true) ||
                    g.equals(qSan, ignoreCase = true) ||
                    id.equals(q, ignoreCase = true) ||
                    id.equals(qSan, ignoreCase = true) ||
                    id.startsWith("${qSan}_", ignoreCase = true) ||
                    id.contains("_${qSan}_", ignoreCase = true) ||
                    id.endsWith("_${qSan}", ignoreCase = true)
                ) {
                    groupOrToken.add(i)
                }
            }
            if (groupOrToken.isNotEmpty()) return groupOrToken

            val substring = mutableListOf<Int>()
            for (i in 0 until size) {
                val idL = idAt(i).lowercase(Locale.US)
                val lblL = labelAt(i).lowercase(Locale.US)
                val grpL = groupAt(i).lowercase(Locale.US)
                if (idL.contains(q) || lblL.contains(q) || grpL.contains(q) ||
                    (qSan != q && (idL.contains(qSan) || grpL.contains(qSan)))
                ) {
                    substring.add(i)
                }
            }
            return substring
        }

        val cleanGroup = group?.trim().orEmpty()
        if (cleanGroup.isNotEmpty()) {
            val byGroup = matchSemanticPool(cleanGroup)
            if (byGroup.isNotEmpty()) return byGroup
        }

        val cleanId = shapeId.trim().lowercase(Locale.US)
        if (cleanId.isEmpty()) {
            return if (cleanGroup.isNotEmpty()) emptyList() else listOf(size - 1)
        }

        // Exact single id match
        for (i in 0 until size) {
            if (idAt(i).equals(cleanId, ignoreCase = true)) return listOf(i)
        }

        // Semantic group / prefix / token / substring match -> ALL matching indices!
        return matchSemanticPool(cleanId)
    }

    fun findMatchingDrawIndices(
        list: List<DrawShape>,
        shapeId: String = "",
        shapeIds: List<String> = emptyList(),
        group: String? = null
    ): List<Int> = findMatchingIndices(
        size = list.size,
        idAt = { list[it].id },
        groupAt = { list[it].group },
        labelAt = { list[it].label },
        shapeId = shapeId,
        shapeIds = shapeIds,
        group = group
    )

    fun findMatchingNormalizedIndices(
        list: List<NormalizedCanvasShape>,
        shapeId: String = "",
        shapeIds: List<String> = emptyList(),
        group: String? = null
    ): List<Int> = findMatchingIndices(
        size = list.size,
        idAt = { list[it].id },
        groupAt = { list[it].group },
        labelAt = { list[it].label },
        shapeId = shapeId,
        shapeIds = shapeIds,
        group = group
    )

    fun applyPatchesToDrawShapes(
        existing: List<DrawShape>,
        patches: List<DrawingShapePatch>,
        defaultBrush: DrawBrush = DrawBrush.MARKER
    ): Pair<List<DrawShape>, Int> {
        if (patches.isEmpty()) return existing to 0
        val list = existing.toMutableList()
        val usedIds = list.mapNotNull { it.id.takeIf(String::isNotBlank) }.toMutableSet()
        var applied = 0

        fun restyleOne(cur: DrawShape, patch: DrawingShapePatch): DrawShape = cur.copy(
            color = patch.color?.let { VisualOverlayParser.normalizeAccentColor(it) } ?: cur.color,
            brush = patch.brush?.let { DrawBrush.fromWire(it, cur.brush) } ?: cur.brush,
            strokeWidth = patch.strokeWidth ?: cur.strokeWidth,
            opacity = patch.opacity?.coerceIn(0.05f, 1f) ?: cur.opacity,
            rotation = patch.rotation ?: cur.rotation,
            fill = patch.fill ?: cur.fill,
            text = patch.text ?: cur.text,
            title = patch.title ?: cur.title,
            label = patch.label ?: cur.label
        )

        for (patch in patches) {
            when (patch.action) {
                "delete" -> {
                    val indices = findMatchingDrawIndices(list, patch.shapeId, patch.shapeIds, patch.group)
                    if (indices.isNotEmpty()) {
                        for (idx in indices.sortedDescending()) {
                            list.removeAt(idx)
                        }
                        applied += indices.size
                    }
                }
                "move" -> {
                    val indices = findMatchingDrawIndices(list, patch.shapeId, patch.shapeIds, patch.group)
                    if (indices.isNotEmpty()) {
                        val matchedShapes = indices.map { list[it] }
                        val (dx, dy) = if (patch.x != null || patch.y != null) {
                            val combined = computeCombinedDrawBounds01(matchedShapes)
                            val cx = (combined[0] + combined[2]) * 0.5f
                            val cy = (combined[1] + combined[3]) * 0.5f
                            (if (patch.x != null) patch.x - cx else 0f) to (if (patch.y != null) patch.y - cy else 0f)
                        } else {
                            (patch.dx ?: 0f) to (patch.dy ?: 0f)
                        }
                        for (idx in indices) {
                            list[idx] = translateDrawShape(list[idx], dx, dy)
                        }
                        applied += indices.size
                    }
                }
                "scale" -> {
                    val factor = patch.scaleFactor?.coerceIn(0.1f, 5.0f) ?: continue
                    val indices = findMatchingDrawIndices(list, patch.shapeId, patch.shapeIds, patch.group)
                    if (indices.isNotEmpty()) {
                        val combined = computeCombinedDrawBounds01(indices.map { list[it] })
                        val cx = (combined[0] + combined[2]) * 0.5f
                        val cy = (combined[1] + combined[3]) * 0.5f
                        for (idx in indices) {
                            list[idx] = scaleDrawShape(list[idx], factor, cx, cy)
                        }
                        applied += indices.size
                    }
                }
                "rotate" -> {
                    val indices = findMatchingDrawIndices(list, patch.shapeId, patch.shapeIds, patch.group)
                    if (indices.isNotEmpty()) {
                        val matchedShapes = indices.map { list[it] }
                        val deltaDeg = patch.angleDeg
                            ?: patch.rotation?.let { absTarget -> absTarget - matchedShapes.first().rotation }
                            ?: continue
                        val combined = computeCombinedDrawBounds01(matchedShapes)
                        val cx = (combined[0] + combined[2]) * 0.5f
                        val cy = (combined[1] + combined[3]) * 0.5f
                        for (idx in indices) {
                            list[idx] = rotateDrawShape(list[idx], deltaDeg, cx, cy)
                        }
                        applied += indices.size
                    }
                }
                "restyle" -> {
                    val indices = findMatchingDrawIndices(list, patch.shapeId, patch.shapeIds, patch.group)
                    if (indices.isNotEmpty()) {
                        for (idx in indices) {
                            list[idx] = restyleOne(list[idx], patch)
                        }
                        applied += indices.size
                    }
                }
                "add" -> {
                    val sObj = patch.shapeJson ?: continue
                    val parsed = VisualOverlayParser.parseDrawShapes(JSONArray().put(sObj).toString(), defaultBrush)
                    val fallbackGroup = patch.group?.let { ShapeIdGenerator.sanitizeId(it) }.orEmpty()
                    for (s in parsed) {
                        if (list.size >= VisualOverlayParser.MAX_DRAW_SHAPES) break
                        val uniqueId = ShapeIdGenerator.ensureSemanticId(
                            rawId = s.id,
                            type = s.type,
                            label = s.label,
                            text = s.text,
                            title = s.title,
                            existingIds = usedIds
                        )
                        val resolvedGroup = s.group.ifBlank { fallbackGroup }
                        list.add(s.copy(id = uniqueId, delayMs = 0L, group = resolvedGroup))
                        applied++
                    }
                }
            }
        }
        return list to applied
    }

    /**
     * Translates an SVG path string in `0..1000` (or `0..1`) space by `(dx01, dy01)`.
     */
    fun translateSvgPath(d: String, dx01: Float, dy01: Float): String {
        val cmds = SvgPathHelper.tokenizeSvgPath(d)
        if (cmds.isEmpty()) return d
        var maxAbs = 0f
        for (c in cmds) for (v in c.args) maxAbs = max(maxAbs, abs(v))
        val scale = if (maxAbs > 1.0f) 1000f else 1f
        val sdx = dx01 * scale
        val sdy = dy01 * scale
        val sb = StringBuilder()
        fun fmt(v: Float): String = if (scale > 1f) v.coerceIn(0f, 1000f).roundToInt().toString()
        else String.format(Locale.US, "%.4f", v.coerceIn(0f, 1f))

        for (c in cmds) {
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(c.cmd)
            val a = c.args
            when (c.cmd) {
                'M', 'L', 'T' -> sb.append(' ').append(fmt(a[0] + sdx)).append(' ').append(fmt(a[1] + sdy))
                'H' -> sb.append(' ').append(fmt(a[0] + sdx))
                'V' -> sb.append(' ').append(fmt(a[0] + sdy))
                'Q', 'S' -> sb.append(' ').append(fmt(a[0] + sdx)).append(' ').append(fmt(a[1] + sdy))
                    .append(' ').append(fmt(a[2] + sdx)).append(' ').append(fmt(a[3] + sdy))
                'C' -> sb.append(' ').append(fmt(a[0] + sdx)).append(' ').append(fmt(a[1] + sdy))
                    .append(' ').append(fmt(a[2] + sdx)).append(' ').append(fmt(a[3] + sdy))
                    .append(' ').append(fmt(a[4] + sdx)).append(' ').append(fmt(a[5] + sdy))
                'Z', 'z' -> Unit
                else -> {
                    // Relative commands stay unchanged (offset already applied to absolute M/L/etc.)
                    for (v in a) {
                        sb.append(' ')
                        sb.append(if (scale > 1f) v.roundToInt().toString() else String.format(Locale.US, "%.4f", v))
                    }
                }
            }
        }
        return sb.toString()
    }

    /**
     * Pure-JVM normalized 0..1 bounding box `[left, top, right, bottom]` of a [DrawShape].
     */
    fun computeDrawShapeBounds01(s: DrawShape): FloatArray = when (s.type) {
        "freehand", "polygon", "star" -> {
            if (s.points.isEmpty()) floatArrayOf(s.x1 - s.rx, s.y1 - s.ry, s.x1 + s.rx, s.y1 + s.ry)
            else {
                var l = 1f; var t = 1f; var r = 0f; var b = 0f
                for ((px, py) in s.points) {
                    if (px < l) l = px; if (px > r) r = px
                    if (py < t) t = py; if (py > b) b = py
                }
                floatArrayOf(l, t, r, b)
            }
        }
        "line", "arrow", "rect", "bracket", "brace" -> floatArrayOf(
            min(s.x1, s.x2), min(s.y1, s.y2), max(s.x1, s.x2), max(s.y1, s.y2)
        )
        "textbox", "callout" -> {
            val r = if (s.x2 > s.x1) s.x2 else (s.x1 + 0.36f).coerceAtMost(1f)
            val b = if (s.y2 > s.y1) s.y2 else (s.y1 + 0.12f).coerceAtMost(1f)
            floatArrayOf(s.x1, s.y1, r, b)
        }
        "circle", "badge_icon" -> floatArrayOf(
            (s.x1 - s.rx).coerceIn(0f, 1f),
            (s.y1 - s.ry).coerceIn(0f, 1f),
            (s.x1 + s.rx).coerceIn(0f, 1f),
            (s.y1 + s.ry).coerceIn(0f, 1f)
        )
        "text" -> floatArrayOf(
            (s.x1 - 0.10f).coerceIn(0f, 1f),
            (s.y1 - 0.03f).coerceIn(0f, 1f),
            (s.x1 + 0.10f).coerceIn(0f, 1f),
            (s.y1 + 0.03f).coerceIn(0f, 1f)
        )
        "svg_path" -> computeSvgPathBounds01(s.svgPath)
        else -> floatArrayOf(s.x1, s.y1, max(s.x1, s.x2), max(s.y1, s.y2))
    }

    fun computeNormalizedShapeBounds01(s: NormalizedCanvasShape): FloatArray = when (s.type) {
        "freehand", "polygon", "star" -> {
            if (s.points.isEmpty()) floatArrayOf(s.x1 - s.rx, s.y1 - s.ry, s.x1 + s.rx, s.y1 + s.ry)
            else {
                var l = 1f; var t = 1f; var r = 0f; var b = 0f
                for ((px, py) in s.points) {
                    if (px < l) l = px; if (px > r) r = px
                    if (py < t) t = py; if (py > b) b = py
                }
                floatArrayOf(l, t, r, b)
            }
        }
        "line", "arrow", "rect", "rounded_rect", "bracket", "brace" -> floatArrayOf(
            min(s.x1, s.x2), min(s.y1, s.y2), max(s.x1, s.x2), max(s.y1, s.y2)
        )
        "textbox", "callout" -> {
            val r = if (s.x2 > s.x1) s.x2 else (s.x1 + 0.40f).coerceAtMost(1f)
            val b = if (s.y2 > s.y1) s.y2 else (s.y1 + 0.12f).coerceAtMost(1f)
            floatArrayOf(s.x1, s.y1, r, b)
        }
        "circle", "ellipse", "badge_icon" -> floatArrayOf(
            (s.x1 - s.rx).coerceIn(0f, 1f),
            (s.y1 - s.ry).coerceIn(0f, 1f),
            (s.x1 + s.rx).coerceIn(0f, 1f),
            (s.y1 + s.ry).coerceIn(0f, 1f)
        )
        "text" -> floatArrayOf(
            (s.x1 - 0.10f).coerceIn(0f, 1f),
            (s.y1 - 0.03f).coerceIn(0f, 1f),
            (s.x1 + 0.10f).coerceIn(0f, 1f),
            (s.y1 + 0.03f).coerceIn(0f, 1f)
        )
        "svg_path" -> computeSvgPathBounds01(s.svgPath)
        else -> floatArrayOf(s.x1, s.y1, max(s.x1, s.x2), max(s.y1, s.y2))
    }

    private fun computeSvgPathBounds01(d: String): FloatArray {
        val cmds = SvgPathHelper.tokenizeSvgPath(d)
        if (cmds.isEmpty()) return floatArrayOf(0.4f, 0.4f, 0.6f, 0.6f)
        var maxAbs = 0f
        for (c in cmds) for (v in c.args) maxAbs = max(maxAbs, abs(v))
        val scale = if (maxAbs > 1.0f) 1000f else 1f
        var cx = 0f; var cy = 0f
        var minX = 1f; var minY = 1f; var maxX = 0f; var maxY = 0f
        fun record(x: Float, y: Float) {
            val nx = (x / scale).coerceIn(0f, 1f)
            val ny = (y / scale).coerceIn(0f, 1f)
            if (nx < minX) minX = nx; if (nx > maxX) maxX = nx
            if (ny < minY) minY = ny; if (ny > maxY) maxY = ny
        }
        for (c in cmds) {
            val a = c.args
            when (c.cmd) {
                'M', 'L', 'T' -> { cx = a[0]; cy = a[1]; record(cx, cy) }
                'm', 'l', 't' -> { cx += a[0]; cy += a[1]; record(cx, cy) }
                'H' -> { cx = a[0]; record(cx, cy) }
                'h' -> { cx += a[0]; record(cx, cy) }
                'V' -> { cy = a[0]; record(cx, cy) }
                'v' -> { cy += a[0]; record(cx, cy) }
                'Q', 'S' -> { record(a[0], a[1]); cx = a[2]; cy = a[3]; record(cx, cy) }
                'q', 's' -> { record(cx + a[0], cy + a[1]); cx += a[2]; cy += a[3]; record(cx, cy) }
                'C' -> { record(a[0], a[1]); record(a[2], a[3]); cx = a[4]; cy = a[5]; record(cx, cy) }
                'c' -> { record(cx + a[0], cy + a[1]); record(cx + a[2], cy + a[3]); cx += a[4]; cy += a[5]; record(cx, cy) }
            }
        }
        return if (maxX >= minX && maxY >= minY) floatArrayOf(minX, minY, maxX, maxY)
        else floatArrayOf(0.4f, 0.4f, 0.6f, 0.6f)
    }

    fun hitTestBounds01(bounds: FloatArray, nx: Float, ny: Float, tolerance: Float = 0.04f): Boolean =
        nx in (bounds[0] - tolerance)..(bounds[2] + tolerance) &&
            ny in (bounds[1] - tolerance)..(bounds[3] + tolerance)

    fun hitTestDrawShape(shape: DrawShape, nx: Float, ny: Float, tolerance: Float = 0.045f): Boolean {
        if (shape.type == "freehand" && shape.points.size >= 2) {
            return shape.points.any { (px, py) -> hypot((px - nx).toDouble(), (py - ny).toDouble()) <= tolerance }
        }
        return hitTestBounds01(computeDrawShapeBounds01(shape), nx, ny, tolerance)
    }

    fun hitTestNormalizedShape(shape: NormalizedCanvasShape, nx: Float, ny: Float, tolerance: Float = 0.045f): Boolean {
        if (shape.type == "freehand" && shape.points.size >= 2) {
            return shape.points.any { (px, py) -> hypot((px - nx).toDouble(), (py - ny).toDouble()) <= tolerance }
        }
        return hitTestBounds01(computeNormalizedShapeBounds01(shape), nx, ny, tolerance)
    }

    fun eraserStrokeHitsDrawShape(eraserPts: List<Pair<Float, Float>>, shape: DrawShape, tolerance: Float = 0.05f): Boolean =
        eraserPts.any { (nx, ny) -> hitTestDrawShape(shape, nx, ny, tolerance) }

    fun eraserStrokeHitsNormalizedShape(eraserPts: List<Pair<Float, Float>>, shape: NormalizedCanvasShape, tolerance: Float = 0.05f): Boolean =
        eraserPts.any { (nx, ny) -> hitTestNormalizedShape(shape, nx, ny, tolerance) }

    /**
     * Converts a [DrawShape] into a canonical [NormalizedCanvasShape] for unified rendering
     * (used by Pass-2 off-screen self-verification preview and promotion to floating image canvas).
     */
    fun drawShapeToNormalizedCanvasShape(s: DrawShape): NormalizedCanvasShape = NormalizedCanvasShape(
        type = s.type,
        id = s.id,
        points = s.points,
        x1 = s.x1,
        y1 = s.y1,
        x2 = s.x2,
        y2 = s.y2,
        rx = s.rx,
        ry = s.ry,
        cornerRadius = s.cornerRadius,
        curve = s.curve,
        text = s.text,
        title = s.title,
        label = s.label,
        color = s.color,
        strokeWidth = s.strokeWidth,
        brush = s.brush,
        boxStyle = s.boxStyle,
        textAlign = s.textAlign,
        fontSize = s.textSizeSp * 1.35f,
        fill = s.fill,
        dashed = s.dashed,
        smooth = s.smooth,
        closed = s.closed,
        badge = s.badge,
        svgPath = s.svgPath,
        opacity = s.opacity,
        rotation = s.rotation,
        fillGradientStart = s.fillGradientStart,
        fillGradientEnd = s.fillGradientEnd,
        gradientType = s.gradientType,
        shadow = s.shadow,
        arrowHead = s.arrowHead,
        tailX = s.tailX,
        tailY = s.tailY,
        tailStyle = s.tailStyle,
        sides = s.sides,
        innerRadiusRatio = s.innerRadiusRatio,
        bracketStyle = s.bracketStyle,
        bracketSide = s.bracketSide,
        icon = s.icon,
        group = s.group
    )

    /**
     * Serializes a [NormalizedCanvasShape] into a canonical `op="draw"` JSONObject (0..1000 coordinates)
     * stored inside `ImageCanvasManager`'s non-destructive `vectorLayers`.
     */
    fun normalizedShapeToVectorJson(s: NormalizedCanvasShape): JSONObject {
        val obj = JSONObject()
            .put("op", "draw")
            .put("shape", s.type)
            .put("type", s.type)
            .put("id", s.id)
            .put("color", s.color)
            .put("brush", s.brush.wireName)
            .put("stroke_width", s.strokeWidth.toDouble())
            .put("fill", s.fill)
            .put("dashed", s.dashed)
            .put("smooth", s.smooth)
            .put("closed", s.closed)
            .put("badge", s.badge)
            .put("opacity", s.opacity.toDouble())
            .put("rotation", s.rotation.toDouble())
            .put("shadow", s.shadow)
            .put("arrow_head", s.arrowHead)

        if (s.label.isNotBlank()) obj.put("label", s.label)
        if (s.group.isNotBlank()) obj.put("group", s.group)
        if (s.text.isNotBlank()) obj.put("text", s.text)
        if (s.title.isNotBlank()) obj.put("title", s.title)
        if (s.fillGradientStart.isNotBlank() && s.fillGradientEnd.isNotBlank()) {
            obj.put("fill_gradient_start", s.fillGradientStart)
            obj.put("fill_gradient_end", s.fillGradientEnd)
            obj.put("gradient_type", s.gradientType)
        }

        fun to1000(v: Float): Int = (v.coerceIn(0f, 1f) * 1000f).roundToInt()

        when (s.type) {
            "freehand", "polygon", "star" -> {
                val pts = JSONArray()
                for ((px, py) in s.points) {
                    pts.put(JSONArray().put(to1000(px)).put(to1000(py)))
                }
                obj.put("points", pts)
                obj.put("sides", s.sides)
                obj.put("inner_radius_ratio", s.innerRadiusRatio.toDouble())
            }
            "line", "arrow" -> {
                obj.put("x1", to1000(s.x1)).put("y1", to1000(s.y1))
                obj.put("x2", to1000(s.x2)).put("y2", to1000(s.y2))
                if (s.curve != 0f) obj.put("curve", s.curve.toDouble())
            }
            "rect", "rounded_rect" -> {
                obj.put("x1", to1000(s.x1)).put("y1", to1000(s.y1))
                obj.put("x2", to1000(s.x2)).put("y2", to1000(s.y2))
                obj.put("corner_radius", s.cornerRadius.toDouble())
            }
            "circle", "ellipse" -> {
                obj.put("x", to1000(s.x1)).put("y", to1000(s.y1))
                obj.put("rx", to1000(s.rx)).put("ry", to1000(s.ry))
            }
            "textbox" -> {
                obj.put("x1", to1000(s.x1)).put("y1", to1000(s.y1))
                obj.put("x2", to1000(s.x2))
                if (s.y2 > s.y1) obj.put("y2", to1000(s.y2))
                obj.put("corner_radius", s.cornerRadius.toDouble())
                obj.put("box_style", s.boxStyle.wireName)
                obj.put("align", s.textAlign)
                obj.put("font_size", s.fontSize.toDouble())
            }
            "callout" -> {
                obj.put("x1", to1000(s.x1)).put("y1", to1000(s.y1))
                obj.put("x2", to1000(s.x2))
                if (s.y2 > s.y1) obj.put("y2", to1000(s.y2))
                if (!s.tailX.isNaN() && !s.tailY.isNaN()) {
                    obj.put("tx", to1000(s.tailX)).put("ty", to1000(s.tailY))
                }
                obj.put("tail_style", s.tailStyle)
                obj.put("corner_radius", s.cornerRadius.toDouble())
                obj.put("box_style", s.boxStyle.wireName)
                obj.put("align", s.textAlign)
                obj.put("font_size", s.fontSize.toDouble())
            }
            "bracket", "brace" -> {
                obj.put("x1", to1000(s.x1)).put("y1", to1000(s.y1))
                obj.put("x2", to1000(s.x2)).put("y2", to1000(s.y2))
                obj.put("style", s.bracketStyle)
                obj.put("side", s.bracketSide)
            }
            "badge_icon" -> {
                obj.put("x", to1000(s.x1)).put("y", to1000(s.y1))
                obj.put("rx", to1000(s.rx)).put("ry", to1000(s.ry))
                obj.put("icon", s.icon)
            }
            "text" -> {
                obj.put("x", to1000(s.x1)).put("y", to1000(s.y1))
                obj.put("font_size", s.fontSize.toDouble())
            }
            "svg_path" -> {
                obj.put("svg_path", s.svgPath)
            }
        }
        return obj
    }

    fun drawShapeToVectorJson(s: DrawShape): JSONObject =
        normalizedShapeToVectorJson(drawShapeToNormalizedCanvasShape(s))

    fun translateNormalizedShape(shape: NormalizedCanvasShape, dx01: Float, dy01: Float): NormalizedCanvasShape {
        fun sx(v: Float): Float = (v + dx01).coerceIn(0f, 1f)
        fun sy(v: Float): Float = (v + dy01).coerceIn(0f, 1f)
        return when (shape.type) {
            "freehand", "polygon", "star" -> shape.copy(
                points = shape.points.map { (px, py) -> sx(px) to sy(py) },
                x1 = if (shape.x1 != 0f || shape.y1 != 0f) sx(shape.x1) else shape.x1,
                y1 = if (shape.x1 != 0f || shape.y1 != 0f) sy(shape.y1) else shape.y1
            )
            "line", "arrow", "rect", "rounded_rect", "bracket", "brace" -> shape.copy(
                x1 = sx(shape.x1), y1 = sy(shape.y1), x2 = sx(shape.x2), y2 = sy(shape.y2)
            )
            "textbox" -> shape.copy(
                x1 = sx(shape.x1), y1 = sy(shape.y1),
                x2 = if (shape.x2 > 0f) sx(shape.x2) else shape.x2,
                y2 = if (shape.y2 > 0f) sy(shape.y2) else shape.y2
            )
            "callout" -> shape.copy(
                x1 = sx(shape.x1), y1 = sy(shape.y1),
                x2 = if (shape.x2 > 0f) sx(shape.x2) else shape.x2,
                y2 = if (shape.y2 > 0f) sy(shape.y2) else shape.y2,
                tailX = if (!shape.tailX.isNaN()) sx(shape.tailX) else Float.NaN,
                tailY = if (!shape.tailY.isNaN()) sy(shape.tailY) else Float.NaN
            )
            "circle", "ellipse", "text", "badge_icon" -> shape.copy(x1 = sx(shape.x1), y1 = sy(shape.y1))
            "svg_path" -> shape.copy(svgPath = translateSvgPath(shape.svgPath, dx01, dy01))
            else -> shape.copy(x1 = sx(shape.x1), y1 = sy(shape.y1))
        }
    }

    fun scaleNormalizedShape(
        shape: NormalizedCanvasShape,
        scaleFactor: Float,
        pivotX01: Float,
        pivotY01: Float
    ): NormalizedCanvasShape {
        val factor = scaleFactor.coerceIn(0.1f, 5.0f)
        fun sx(v: Float): Float = (pivotX01 + (v - pivotX01) * factor).coerceIn(0f, 1f)
        fun sy(v: Float): Float = (pivotY01 + (v - pivotY01) * factor).coerceIn(0f, 1f)
        return when (shape.type) {
            "freehand", "polygon", "star" -> shape.copy(
                points = shape.points.map { (px, py) -> sx(px) to sy(py) },
                x1 = if (shape.x1 != 0f || shape.y1 != 0f) sx(shape.x1) else shape.x1,
                y1 = if (shape.x1 != 0f || shape.y1 != 0f) sy(shape.y1) else shape.y1,
                rx = (shape.rx * factor).coerceIn(0.008f, 0.5f),
                ry = (shape.ry * factor).coerceIn(0.008f, 0.5f)
            )
            "line", "arrow", "rect", "rounded_rect", "bracket", "brace" -> shape.copy(
                x1 = sx(shape.x1), y1 = sy(shape.y1), x2 = sx(shape.x2), y2 = sy(shape.y2)
            )
            "textbox" -> shape.copy(
                x1 = sx(shape.x1), y1 = sy(shape.y1),
                x2 = if (shape.x2 > 0f) sx(shape.x2) else shape.x2,
                y2 = if (shape.y2 > 0f) sy(shape.y2) else shape.y2,
                fontSize = (shape.fontSize * factor).coerceIn(10f, 72f)
            )
            "callout" -> shape.copy(
                x1 = sx(shape.x1), y1 = sy(shape.y1),
                x2 = if (shape.x2 > 0f) sx(shape.x2) else shape.x2,
                y2 = if (shape.y2 > 0f) sy(shape.y2) else shape.y2,
                tailX = if (!shape.tailX.isNaN()) sx(shape.tailX) else Float.NaN,
                tailY = if (!shape.tailY.isNaN()) sy(shape.tailY) else Float.NaN,
                fontSize = (shape.fontSize * factor).coerceIn(10f, 72f)
            )
            "circle", "ellipse", "badge_icon" -> shape.copy(
                x1 = sx(shape.x1),
                y1 = sy(shape.y1),
                rx = (shape.rx * factor).coerceIn(0.008f, 0.5f),
                ry = (shape.ry * factor).coerceIn(0.008f, 0.5f)
            )
            "text" -> shape.copy(
                x1 = sx(shape.x1),
                y1 = sy(shape.y1),
                fontSize = (shape.fontSize * factor).coerceIn(10f, 72f)
            )
            "svg_path" -> shape.copy(svgPath = scaleSvgPath(shape.svgPath, factor, pivotX01, pivotY01))
            else -> shape.copy(
                x1 = sx(shape.x1),
                y1 = sy(shape.y1),
                x2 = if (shape.x2 > 0f) sx(shape.x2) else shape.x2,
                y2 = if (shape.y2 > 0f) sy(shape.y2) else shape.y2
            )
        }
    }

    fun applyPatchToNormalizedShape(shape: NormalizedCanvasShape, patch: DrawingShapePatch): NormalizedCanvasShape =
        when (patch.action) {
            "move" -> {
                if (patch.x != null || patch.y != null) {
                    val b = computeNormalizedShapeBounds01(shape)
                    val cx = (b[0] + b[2]) * 0.5f
                    val cy = (b[1] + b[3]) * 0.5f
                    translateNormalizedShape(
                        shape,
                        if (patch.x != null) patch.x - cx else 0f,
                        if (patch.y != null) patch.y - cy else 0f
                    )
                } else {
                    translateNormalizedShape(shape, patch.dx ?: 0f, patch.dy ?: 0f)
                }
            }
            "scale" -> {
                val factor = patch.scaleFactor?.coerceIn(0.1f, 5.0f) ?: return shape
                val b = computeNormalizedShapeBounds01(shape)
                val cx = (b[0] + b[2]) * 0.5f
                val cy = (b[1] + b[3]) * 0.5f
                scaleNormalizedShape(shape, factor, cx, cy)
            }
            "restyle" -> shape.copy(
                color = patch.color ?: shape.color,
                brush = patch.brush?.let { DrawBrush.fromWire(it, shape.brush) } ?: shape.brush,
                strokeWidth = patch.strokeWidth ?: shape.strokeWidth,
                opacity = patch.opacity?.coerceIn(0.05f, 1f) ?: shape.opacity,
                rotation = patch.rotation ?: shape.rotation,
                fill = patch.fill ?: shape.fill,
                text = patch.text ?: shape.text,
                title = patch.title ?: shape.title,
                label = patch.label ?: shape.label
            )
            else -> shape
        }

    /**
     * Applies a list of [DrawingShapePatch]es onto a list of vector-layer `JSONObject`s.
     * Supports single-shape, semantic group, multi-ID, AND `shape_id="all"` `move`, `scale`, `rotate`, `restyle`, and `delete`.
     */
    fun applyPatchesToVectorLayerJson(
        existingLayers: List<JSONObject>,
        patches: List<DrawingShapePatch>,
        defaultBrush: DrawBrush = DrawBrush.MARKER
    ): Pair<List<JSONObject>, Int> {
        if (patches.isEmpty()) return existingLayers to 0
        val normalized = existingLayers.mapNotNull { ImageCanvasEngine.normalizeShape(it, defaultBrush) }.toMutableList()
        val usedIds = normalized.mapNotNull { it.id.takeIf(String::isNotBlank) }.toMutableSet()
        var applied = 0

        for (patch in patches) {
            when (patch.action) {
                "delete" -> {
                    val indices = findMatchingNormalizedIndices(normalized, patch.shapeId, patch.shapeIds, patch.group)
                    if (indices.isNotEmpty()) {
                        for (idx in indices.sortedDescending()) {
                            normalized.removeAt(idx)
                        }
                        applied += indices.size
                    }
                }
                "move" -> {
                    val indices = findMatchingNormalizedIndices(normalized, patch.shapeId, patch.shapeIds, patch.group)
                    if (indices.isNotEmpty()) {
                        val matched = indices.map { normalized[it] }
                        val (dx, dy) = if (patch.x != null || patch.y != null) {
                            val combined = computeCombinedNormalizedBounds01(matched)
                            val cx = (combined[0] + combined[2]) * 0.5f
                            val cy = (combined[1] + combined[3]) * 0.5f
                            (if (patch.x != null) patch.x - cx else 0f) to (if (patch.y != null) patch.y - cy else 0f)
                        } else {
                            (patch.dx ?: 0f) to (patch.dy ?: 0f)
                        }
                        for (idx in indices) {
                            normalized[idx] = translateNormalizedShape(normalized[idx], dx, dy)
                        }
                        applied += indices.size
                    }
                }
                "scale" -> {
                    val factor = patch.scaleFactor?.coerceIn(0.1f, 5.0f) ?: continue
                    val indices = findMatchingNormalizedIndices(normalized, patch.shapeId, patch.shapeIds, patch.group)
                    if (indices.isNotEmpty()) {
                        val combined = computeCombinedNormalizedBounds01(indices.map { normalized[it] })
                        val cx = (combined[0] + combined[2]) * 0.5f
                        val cy = (combined[1] + combined[3]) * 0.5f
                        for (idx in indices) {
                            normalized[idx] = scaleNormalizedShape(normalized[idx], factor, cx, cy)
                        }
                        applied += indices.size
                    }
                }
                "rotate" -> {
                    val indices = findMatchingNormalizedIndices(normalized, patch.shapeId, patch.shapeIds, patch.group)
                    if (indices.isNotEmpty()) {
                        val matched = indices.map { normalized[it] }
                        val deltaDeg = patch.angleDeg
                            ?: patch.rotation?.let { absTarget -> absTarget - matched.first().rotation }
                            ?: continue
                        val combined = computeCombinedNormalizedBounds01(matched)
                        val cx = (combined[0] + combined[2]) * 0.5f
                        val cy = (combined[1] + combined[3]) * 0.5f
                        for (idx in indices) {
                            normalized[idx] = rotateNormalizedShape(normalized[idx], deltaDeg, cx, cy)
                        }
                        applied += indices.size
                    }
                }
                "restyle" -> {
                    val indices = findMatchingNormalizedIndices(normalized, patch.shapeId, patch.shapeIds, patch.group)
                    if (indices.isNotEmpty()) {
                        for (idx in indices) {
                            normalized[idx] = applyPatchToNormalizedShape(normalized[idx], patch)
                        }
                        applied += indices.size
                    }
                }
                "add" -> {
                    val sObj = patch.shapeJson ?: continue
                    val parsed = ImageCanvasEngine.normalizeShape(sObj, defaultBrush) ?: continue
                    if (normalized.size < ImageCanvasEngine.MAX_DRAW_SHAPES_PER_OP) {
                        val uid = ShapeIdGenerator.ensureSemanticId(
                            rawId = parsed.id,
                            type = parsed.type,
                            label = parsed.label,
                            text = parsed.text,
                            title = parsed.title,
                            existingIds = usedIds
                        )
                        val fallbackGroup = patch.group?.let { ShapeIdGenerator.sanitizeId(it) }.orEmpty()
                        normalized.add(parsed.copy(id = uid, group = parsed.group.ifBlank { fallbackGroup }))
                        applied++
                    }
                }
            }
        }
        return normalized.map { normalizedShapeToVectorJson(it) } to applied
    }

    /**
     * Compact Vision serializer (~50% smaller JSON) stripping default fields
     * (`smooth=true`, `opacity=1`, `rotation=0`, `fill=false`, `dashed=false`, `shadow=false`, `delayMs=0`)
     * and emitting integer `0..1000` coordinates for high-speed Vision refine prompts.
     */
    fun serializeShapesCompactForVision(shapes: List<DrawShape>): String {
        val arr = JSONArray()
        fun to1000(v: Float): Int = (v.coerceIn(0f, 1f) * 1000f).roundToInt()
        for (s in shapes) {
            val obj = JSONObject()
                .put("type", s.type)
                .put("id", s.id)
                .put("color", s.color)
            if (s.group.isNotBlank()) obj.put("group", s.group)
            if (s.brush != DrawBrush.MARKER) obj.put("brush", s.brush.wireName)
            if (abs(s.strokeWidth - s.brush.defaultStrokeDp) > 0.25f) {
                obj.put("stroke_width", s.strokeWidth.roundToInt())
            }
            if (s.fill) obj.put("fill", true)
            if (s.dashed) obj.put("dashed", true)
            if (s.shadow) obj.put("shadow", true)
            if (s.type == "freehand" && !s.smooth) obj.put("smooth", false)
            if (s.type == "freehand" && s.closed) obj.put("closed", true)
            if (abs(s.opacity - 1f) > 0.01f) obj.put("opacity", ((s.opacity * 100f).roundToInt() / 100.0))
            if (abs(s.rotation) > 0.1f) obj.put("rotation", s.rotation.roundToInt())
            if (s.label.isNotBlank()) obj.put("label", s.label)
            if (s.text.isNotBlank()) obj.put("text", s.text)
            if (s.title.isNotBlank()) obj.put("title", s.title)

            when (s.type) {
                "freehand", "polygon", "star" -> {
                    val pts = JSONArray()
                    for ((px, py) in s.points) {
                        pts.put(JSONArray().put(to1000(px)).put(to1000(py)))
                    }
                    obj.put("points", pts)
                }
                "line", "arrow" -> {
                    obj.put("x1", to1000(s.x1)).put("y1", to1000(s.y1))
                    obj.put("x2", to1000(s.x2)).put("y2", to1000(s.y2))
                    if (s.type == "arrow" && s.curve != 0f) obj.put("curve", ((s.curve * 100f).roundToInt() / 100.0))
                    if (s.type == "arrow" && s.arrowHead != "single") obj.put("arrow_head", s.arrowHead)
                }
                "rect" -> {
                    obj.put("x1", to1000(s.x1)).put("y1", to1000(s.y1))
                    obj.put("x2", to1000(s.x2)).put("y2", to1000(s.y2))
                }
                "circle" -> {
                    obj.put("x", to1000(s.x1)).put("y", to1000(s.y1))
                    obj.put("rx", to1000(s.rx)).put("ry", to1000(s.ry))
                }
                "textbox" -> {
                    obj.put("x1", to1000(s.x1)).put("y1", to1000(s.y1))
                    obj.put("x2", to1000(s.x2))
                    if (s.y2 > s.y1) obj.put("y2", to1000(s.y2))
                    if (s.boxStyle != TextBoxStyle.GLASS) obj.put("box_style", s.boxStyle.wireName)
                }
                "callout" -> {
                    obj.put("x1", to1000(s.x1)).put("y1", to1000(s.y1))
                    obj.put("x2", to1000(s.x2))
                    if (s.y2 > s.y1) obj.put("y2", to1000(s.y2))
                    if (!s.tailX.isNaN() && !s.tailY.isNaN()) {
                        obj.put("tx", to1000(s.tailX)).put("ty", to1000(s.tailY))
                    }
                }
                "bracket", "brace" -> {
                    obj.put("x1", to1000(s.x1)).put("y1", to1000(s.y1))
                    obj.put("x2", to1000(s.x2)).put("y2", to1000(s.y2))
                    obj.put("style", s.bracketStyle)
                    if (s.bracketSide != "auto") obj.put("side", s.bracketSide)
                }
                "badge_icon" -> {
                    obj.put("x", to1000(s.x1)).put("y", to1000(s.y1))
                    obj.put("rx", to1000(s.rx))
                    obj.put("icon", s.icon)
                }
                "text" -> {
                    obj.put("x", to1000(s.x1)).put("y", to1000(s.y1))
                }
                "svg_path" -> {
                    obj.put("svg_path", s.svgPath)
                }
            }
            arr.put(obj)
        }
        return arr.toString()
    }

    fun serializeNormalizedShapesCompactForVision(shapes: List<NormalizedCanvasShape>): String =
        serializeShapesCompactForVision(shapes.map { normalizedShapeToDrawShape(it) })

    fun normalizedShapeToDrawShape(s: NormalizedCanvasShape): DrawShape = DrawShape(
        type = when (s.type) {
            "rounded_rect" -> "rect"
            "ellipse" -> "circle"
            else -> s.type
        },
        points = s.points,
        x1 = s.x1,
        y1 = s.y1,
        x2 = s.x2,
        y2 = s.y2,
        rx = s.rx,
        ry = s.ry,
        cornerRadius = s.cornerRadius,
        curve = s.curve,
        text = s.text,
        label = s.label,
        color = s.color,
        strokeWidth = s.strokeWidth,
        brush = s.brush,
        smooth = s.smooth,
        closed = s.closed,
        fill = s.fill,
        dashed = s.dashed,
        badge = s.badge,
        textSizeSp = (s.fontSize / 1.35f).coerceIn(10f, 44f),
        svgPath = s.svgPath,
        title = s.title,
        boxStyle = s.boxStyle,
        textAlign = s.textAlign,
        id = s.id,
        opacity = s.opacity,
        rotation = s.rotation,
        fillGradientStart = s.fillGradientStart,
        fillGradientEnd = s.fillGradientEnd,
        gradientType = s.gradientType,
        shadow = s.shadow,
        arrowHead = s.arrowHead,
        tailX = s.tailX,
        tailY = s.tailY,
        tailStyle = s.tailStyle,
        sides = s.sides,
        innerRadiusRatio = s.innerRadiusRatio,
        bracketStyle = s.bracketStyle,
        bracketSide = s.bracketSide,
        icon = s.icon,
        group = s.group
    )

    /**
     * Compact ~45-90 token summary of an active (or recently archived) drawing for system-prompt
     * injection. Returns empty string when [shapes] is empty (zero idle token cost).
     */
    fun formatActiveDrawingContext(
        overlayId: String,
        title: String,
        shapes: List<DrawShape>,
        pinned: Boolean = false,
        archivedSecondsAgo: Long? = null,
        surface: String = "screen"
    ): String {
        if (shapes.isEmpty()) return ""
        val idKey = if (surface == "image_window") "window_id" else "overlay_id"
        val stateLabel = if (archivedSecondsAgo != null) {
            "archived ${archivedSecondsAgo}s ago (auto-restores on edit)"
        } else {
            "active"
        }
        val titlePart = title.trim().take(48).takeIf { it.isNotEmpty() }?.let { " Title: \"$it\"" }.orEmpty()

        // Infer shared prefix groups for shapes without an explicit group tag
        val prefixCounts = HashMap<String, Int>()
        for (s in shapes) {
            if (s.group.isBlank()) {
                val p = s.id.substringBeforeLast('_', "").trim()
                if (p.length >= 2) {
                    prefixCounts[p] = (prefixCounts[p] ?: 0) + 1
                }
            }
        }

        val grouped = LinkedHashMap<String, MutableList<DrawShape>>()
        val maxListed = 16
        for (s in shapes.take(maxListed)) {
            val inferred = s.group.ifBlank {
                val p = s.id.substringBeforeLast('_', "").trim()
                if (p.length >= 2 && (prefixCounts[p] ?: 0) >= 2) p else ""
            }
            grouped.getOrPut(inferred) { mutableListOf() }.add(s)
        }

        val groupParts = grouped.entries.map { (grp, items) ->
            val desc = items.joinToString(", ") { s ->
                val b = computeDrawShapeBounds01(s)
                val cx = ((b[0] + b[2]) * 500f).roundToInt().coerceIn(0, 1000)
                val cy = ((b[1] + b[3]) * 500f).roundToInt().coerceIn(0, 1000)
                val w = ((b[2] - b[0]) * 1000f).roundToInt().coerceAtLeast(1)
                val h = ((b[3] - b[1]) * 1000f).roundToInt().coerceAtLeast(1)
                val rotPart = if (abs(s.rotation) >= 1f) ",r${s.rotation.roundToInt()}" else ""
                "${s.id}(${s.type},${s.color},@${cx},${cy},${w}x${h}$rotPart)"
            }
            if (grp.isNotBlank()) "$grp:[$desc]" else desc
        }
        val extra = if (shapes.size > maxListed) ", +${shapes.size - maxListed} more" else ""

        return buildString {
            appendLine("- Surface: $surface [$idKey=$overlayId, $stateLabel, pinned=$pinned]$titlePart")
            appendLine("- Groups/Shapes (0..1000): ${groupParts.joinToString("; ")}$extra")
            append("- Edit rule: Use modify_drawing (NEVER redraw from scratch) to move, scale, rotate, restyle, delete, add, or refine this drawing (target whole objects via group=\"...\", shape_id=\"<prefix>\", shape_ids, or shape_id=\"all\").")
        }
    }

    /**
     * Compact summary of drawn shape IDs for orchestrator tool responses (max 12 IDs listed).
     */
    fun formatShapeIdsSummary(ids: List<String>): String {
        val clean = ids.filter { it.isNotBlank() }
        if (clean.isEmpty()) return ""
        val shown = clean.take(12).joinToString(", ")
        val more = if (clean.size > 12) ", +${clean.size - 12} more" else ""
        return " shapes=[$shown$more]"
    }
}

/**
 * Pure-JVM incremental character-by-character JSON object extractor (v6.3.0 Ultra-Fast Streaming Drawing Engine).
 *
 * Feeds arbitrary SSE text deltas and emits each complete top-level `{...}` object inside either a
 * root wrapper array (`"shapes":[...]`, `"operations":[...]`, `"ops":[...]`, `"boxes":[...]`) OR a
 * direct top-level `[...]` array the exact millisecond its closing `}` arrives.
 *
 * Also extracts root `"title"` and `"monitor_number"` metadata early before the target array opens,
 * handles arbitrary chunk splits across keys/strings/escapes/nested arrays/objects, strips leading
 * markdown fences/prose safely, and tolerates truncated streams without crashing.
 */
class IncrementalShapeStreamExtractor(
    private val arrayKeys: List<String> = listOf("shapes", "operations", "ops", "boxes"),
    private val maxItems: Int = 96
) {
    var title: String = ""
    var monitorNumber: Int? = null

    private val normalizedArrayKeys: Set<String> = arrayKeys.map { it.trim().lowercase(Locale.US) }.toSet()

    private enum class State {
        SEEKING_ROOT,
        SKIPPING_FENCE_HEADER,
        ROOT_EXPECT_KEY_OR_END,
        ROOT_READING_KEY,
        ROOT_EXPECT_COLON,
        ROOT_EXPECT_VALUE,
        ROOT_READING_STRING_VALUE,
        ROOT_READING_PRIMITIVE_VALUE,
        ROOT_SKIP_COMPOUND,
        IN_TARGET_ARRAY,
        DONE
    }

    private var state: State = State.SEEKING_ROOT
    private var startedWithRootObject: Boolean = false
    private var targetArrayCompleted: Boolean = false
    private var emittedCount: Int = 0

    // Root key/value scanning state
    private val tokenBuf = StringBuilder()
    private var currentRootKey: String = ""
    private var rootEscaped: Boolean = false

    // Compound skipping state inside root object (non-target arrays/objects)
    private var skipDepth: Int = 0
    private var skipInString: Boolean = false
    private var skipEscaped: Boolean = false

    // Target array item extraction state
    private val itemBuf = StringBuilder()
    private var itemDepth: Int = 0
    private var itemInString: Boolean = false
    private var itemEscaped: Boolean = false
    private var arraySkipString: Boolean = false
    private var arraySkipEscaped: Boolean = false

    fun feed(chunk: String): List<JSONObject> {
        if (chunk.isEmpty() || state == State.DONE) return emptyList()
        val emitted = mutableListOf<JSONObject>()

        for (i in 0 until chunk.length) {
            val c = chunk[i]
            when (state) {
                State.SEEKING_ROOT -> {
                    when (c) {
                        '`' -> state = State.SKIPPING_FENCE_HEADER
                        '{' -> {
                            startedWithRootObject = true
                            state = State.ROOT_EXPECT_KEY_OR_END
                        }
                        '[' -> {
                            startedWithRootObject = false
                            enterTargetArray()
                        }
                        else -> Unit // ignore leading whitespace or prose before JSON
                    }
                }

                State.SKIPPING_FENCE_HEADER -> {
                    if (c == '\n' || c == '\r') {
                        state = State.SEEKING_ROOT
                    } else if (c == '{') {
                        startedWithRootObject = true
                        state = State.ROOT_EXPECT_KEY_OR_END
                    } else if (c == '[') {
                        startedWithRootObject = false
                        enterTargetArray()
                    }
                }

                State.ROOT_EXPECT_KEY_OR_END -> {
                    when {
                        c == '"' -> {
                            tokenBuf.clear()
                            tokenBuf.append('"')
                            rootEscaped = false
                            state = State.ROOT_READING_KEY
                        }
                        c == '}' -> state = State.DONE
                        else -> Unit // whitespace or ','
                    }
                }

                State.ROOT_READING_KEY -> {
                    tokenBuf.append(c)
                    if (rootEscaped) {
                        rootEscaped = false
                    } else if (c == '\\') {
                        rootEscaped = true
                    } else if (c == '"') {
                        currentRootKey = decodeJsonStringToken(tokenBuf.toString())
                        tokenBuf.clear()
                        state = State.ROOT_EXPECT_COLON
                    }
                }

                State.ROOT_EXPECT_COLON -> {
                    if (c == ':') {
                        state = State.ROOT_EXPECT_VALUE
                    } else if (c == '}') {
                        state = State.DONE
                    }
                }

                State.ROOT_EXPECT_VALUE -> {
                    when {
                        c.isWhitespace() -> Unit
                        c == '[' -> {
                            val keyNorm = currentRootKey.trim().lowercase(Locale.US)
                            if (!targetArrayCompleted && keyNorm in normalizedArrayKeys) {
                                currentRootKey = ""
                                enterTargetArray()
                            } else {
                                skipDepth = 1
                                skipInString = false
                                skipEscaped = false
                                state = State.ROOT_SKIP_COMPOUND
                            }
                        }
                        c == '{' -> {
                            skipDepth = 1
                            skipInString = false
                            skipEscaped = false
                            state = State.ROOT_SKIP_COMPOUND
                        }
                        c == '"' -> {
                            tokenBuf.clear()
                            tokenBuf.append('"')
                            rootEscaped = false
                            state = State.ROOT_READING_STRING_VALUE
                        }
                        else -> {
                            tokenBuf.clear()
                            tokenBuf.append(c)
                            state = State.ROOT_READING_PRIMITIVE_VALUE
                        }
                    }
                }

                State.ROOT_READING_STRING_VALUE -> {
                    tokenBuf.append(c)
                    if (rootEscaped) {
                        rootEscaped = false
                    } else if (c == '\\') {
                        rootEscaped = true
                    } else if (c == '"') {
                        val decoded = decodeJsonStringToken(tokenBuf.toString())
                        applyRootScalar(currentRootKey, decoded)
                        tokenBuf.clear()
                        currentRootKey = ""
                        state = State.ROOT_EXPECT_KEY_OR_END
                    }
                }

                State.ROOT_READING_PRIMITIVE_VALUE -> {
                    if (c == ',' || c == '}' || c.isWhitespace()) {
                        val rawVal = tokenBuf.toString().trim()
                        applyRootScalar(currentRootKey, rawVal)
                        tokenBuf.clear()
                        currentRootKey = ""
                        state = if (c == '}') State.DONE else State.ROOT_EXPECT_KEY_OR_END
                    } else {
                        tokenBuf.append(c)
                    }
                }

                State.ROOT_SKIP_COMPOUND -> {
                    if (skipInString) {
                        if (skipEscaped) {
                            skipEscaped = false
                        } else if (c == '\\') {
                            skipEscaped = true
                        } else if (c == '"') {
                            skipInString = false
                        }
                    } else {
                        when (c) {
                            '"' -> skipInString = true
                            '{', '[' -> skipDepth++
                            '}', ']' -> {
                                skipDepth--
                                if (skipDepth <= 0) {
                                    currentRootKey = ""
                                    state = State.ROOT_EXPECT_KEY_OR_END
                                }
                            }
                        }
                    }
                }

                State.IN_TARGET_ARRAY -> {
                    if (itemDepth == 0) {
                        if (arraySkipString) {
                            if (arraySkipEscaped) {
                                arraySkipEscaped = false
                            } else if (c == '\\') {
                                arraySkipEscaped = true
                            } else if (c == '"') {
                                arraySkipString = false
                            }
                        } else {
                            when (c) {
                                '{' -> {
                                    itemDepth = 1
                                    itemInString = false
                                    itemEscaped = false
                                    itemBuf.clear()
                                    itemBuf.append('{')
                                }
                                ']' -> {
                                    targetArrayCompleted = true
                                    state = if (startedWithRootObject) State.ROOT_EXPECT_KEY_OR_END else State.DONE
                                }
                                '"' -> {
                                    arraySkipString = true
                                    arraySkipEscaped = false
                                }
                            }
                        }
                    } else {
                        itemBuf.append(c)
                        if (itemInString) {
                            if (itemEscaped) {
                                itemEscaped = false
                            } else if (c == '\\') {
                                itemEscaped = true
                            } else if (c == '"') {
                                itemInString = false
                            }
                        } else {
                            when (c) {
                                '"' -> itemInString = true
                                '{' -> itemDepth++
                                '}' -> {
                                    itemDepth--
                                    if (itemDepth == 0) {
                                        if (emittedCount < maxItems) {
                                            val parsed = runCatching { JSONObject(itemBuf.toString()) }.getOrNull()
                                            if (parsed != null) {
                                                emitted.add(parsed)
                                                emittedCount++
                                            }
                                        }
                                        itemBuf.clear()
                                    }
                                }
                            }
                        }
                    }
                }

                State.DONE -> break
            }
        }
        return emitted
    }

    private fun enterTargetArray() {
        state = State.IN_TARGET_ARRAY
        itemDepth = 0
        itemInString = false
        itemEscaped = false
        arraySkipString = false
        arraySkipEscaped = false
        itemBuf.clear()
    }

    private fun applyRootScalar(key: String, value: String) {
        when (key.trim().lowercase(Locale.US)) {
            "title" -> {
                val trimmed = value.trim()
                if (trimmed.isNotEmpty() && title.isEmpty()) {
                    title = trimmed
                }
            }
            "monitor_number", "monitornumber", "monitor" -> {
                value.trim().toIntOrNull()?.let { monitorNumber = it }
            }
        }
    }

    private fun decodeJsonStringToken(quotedToken: String): String {
        if (quotedToken.length < 2) return ""
        return runCatching {
            JSONObject("{\"v\":$quotedToken}").getString("v")
        }.getOrElse {
            quotedToken.removeSurrounding("\"")
        }
    }
}
