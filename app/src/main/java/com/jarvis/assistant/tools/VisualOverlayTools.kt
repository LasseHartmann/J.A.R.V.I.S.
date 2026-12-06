package com.jarvis.assistant.tools

import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.ModelRouteDecision
import com.jarvis.assistant.agent.ModelRouter
import com.jarvis.assistant.agent.ModelTier
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.TaskKind
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.assist.DrawBrush
import com.jarvis.assistant.assist.DrawShape
import com.jarvis.assistant.assist.DrawingStudioHelper
import com.jarvis.assistant.assist.ImageCanvasEngine
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.assist.ProjectionMode
import com.jarvis.assistant.assist.TextBoxStyle
import com.jarvis.assistant.assist.VisualOverlayHtmlBuilder
import com.jarvis.assistant.assist.VisualOverlayItem
import com.jarvis.assistant.assist.VisualOverlayKind
import com.jarvis.assistant.assist.VisualOverlayParser
import com.jarvis.assistant.services.JarvisAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

data class NormalizedTargetBox(
    val left01: Float,
    val top01: Float,
    val right01: Float,
    val bottom01: Float
) {
    val centerX01: Float get() = ((left01 + right01) * 0.5f).coerceIn(0f, 1f)
    val centerY01: Float get() = ((top01 + bottom01) * 0.5f).coerceIn(0f, 1f)
    val width01: Float get() = (right01 - left01).coerceAtLeast(0.02f)
    val height01: Float get() = (bottom01 - top01).coerceAtLeast(0.02f)
}

data class DrawGroundingResult(
    val ok: Boolean,
    val shapes: List<DrawShape>,
    val groundedCount: Int = 0,
    val errorMessage: String = ""
)

/**
 * Multi-target Gemini Vision grounder for over-screen drawings.
 * Collects all unique named target anchors (`target`, `fromTarget`, `toTarget`) across shapes,
 * locates ALL of them in ONE single Vision screenshot pass (honoring the Stark Security Shield),
 * and substitutes exact normalized 0..1 coordinates onto each shape.
 */
object DrawTargetGrounder {

    fun collectUniqueTargets(shapes: List<DrawShape>): List<String> {
        val seen = LinkedHashSet<String>()
        for (s in shapes) {
            if (s.target.isNotBlank()) seen.add(s.target.trim())
            if (s.fromTarget.isNotBlank()) seen.add(s.fromTarget.trim())
            if (s.toTarget.isNotBlank()) seen.add(s.toTarget.trim())
        }
        return seen.toList()
    }

    fun parseMultiTargetBoxes(
        raw: String,
        requestedTargets: List<String>
    ): Map<String, NormalizedTargetBox> {
        val cleaned = VisualOverlayHtmlBuilder.stripMarkdownFences(raw).trim()
        val match = Regex("\\{.*\\}", RegexOption.DOT_MATCHES_ALL).find(cleaned) ?: return emptyMap()
        val root = runCatching { JSONObject(match.value) }.getOrNull() ?: return emptyMap()

        val rawMap = LinkedHashMap<String, NormalizedTargetBox>()
        val targetsVal = root.opt("targets")
        when (targetsVal) {
            is JSONObject -> {
                val keys = targetsVal.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    parseBoxEntry(targetsVal.opt(key))?.let { rawMap[key.trim().lowercase()] = it }
                }
            }
            is JSONArray -> {
                for (i in 0 until targetsVal.length()) {
                    val obj = targetsVal.optJSONObject(i) ?: continue
                    val key = obj.optString("target", "").ifBlank { obj.optString("name", "") }.trim()
                    if (key.isNotEmpty()) {
                        parseBoxEntry(obj)?.let { rawMap[key.lowercase()] = it }
                    }
                }
            }
            else -> {
                val keys = root.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    parseBoxEntry(root.opt(key))?.let { rawMap[key.trim().lowercase()] = it }
                }
            }
        }

        val resolved = LinkedHashMap<String, NormalizedTargetBox>()
        for (req in requestedTargets) {
            val lower = req.trim().lowercase()
            val direct = rawMap[lower]
            if (direct != null) {
                resolved[req] = direct
            } else {
                val fuzzy = rawMap.entries.firstOrNull { (k, _) ->
                    k.contains(lower) || lower.contains(k)
                }?.value
                if (fuzzy != null) {
                    resolved[req] = fuzzy
                }
            }
        }
        return resolved
    }

    private fun parseBoxEntry(entry: Any?): NormalizedTargetBox? {
        return when (entry) {
            is JSONArray -> parseBoxArray(entry)
            is JSONObject -> {
                if (entry.has("found") && !entry.optBoolean("found", true)) return null
                val boxArr = entry.optJSONArray("box_2d") ?: entry.optJSONArray("box2d")
                if (boxArr != null) {
                    return parseBoxArray(boxArr)
                }
                val x = entry.optDouble("x_norm", Double.NaN)
                val y = entry.optDouble("y_norm", Double.NaN)
                if (!x.isNaN() && !y.isNaN()) {
                    val cx = (if (abs(x) > 1.0) x / 1000.0 else x).toFloat().coerceIn(0.02f, 0.98f)
                    val cy = (if (abs(y) > 1.0) y / 1000.0 else y).toFloat().coerceIn(0.02f, 0.98f)
                    NormalizedTargetBox(
                        left01 = (cx - 0.06f).coerceIn(0f, 1f),
                        top01 = (cy - 0.04f).coerceIn(0f, 1f),
                        right01 = (cx + 0.06f).coerceIn(0f, 1f),
                        bottom01 = (cy + 0.04f).coerceIn(0f, 1f)
                    )
                } else null
            }
            else -> null
        }
    }

    private fun parseBoxArray(arr: JSONArray): NormalizedTargetBox? {
        if (arr.length() != 4) return null
        val ymin = arr.optDouble(0, Double.NaN)
        val xmin = arr.optDouble(1, Double.NaN)
        val ymax = arr.optDouble(2, Double.NaN)
        val xmax = arr.optDouble(3, Double.NaN)
        if (ymin.isNaN() || xmin.isNaN() || ymax.isNaN() || xmax.isNaN()) return null
        val scale = if (maxOf(abs(ymin), abs(xmin), abs(ymax), abs(xmax)) > 1.0) 1000.0 else 1.0
        val l = (minOf(xmin, xmax) / scale).toFloat().coerceIn(0f, 1f)
        val t = (minOf(ymin, ymax) / scale).toFloat().coerceIn(0f, 1f)
        val r = (maxOf(xmin, xmax) / scale).toFloat().coerceIn((l + 0.02f).coerceAtMost(1f), 1f)
        val b = (maxOf(ymin, ymax) / scale).toFloat().coerceIn((t + 0.02f).coerceAtMost(1f), 1f)
        return NormalizedTargetBox(l, t, r, b)
    }

    fun applyGroundedBoxes(
        shapes: List<DrawShape>,
        boxes: Map<String, NormalizedTargetBox>
    ): Pair<List<DrawShape>, Int> {
        if (boxes.isEmpty()) return shapes to 0
        val lookup = boxes.entries.associate { (k, v) -> k.trim().lowercase() to v }
        fun findBox(name: String): NormalizedTargetBox? =
            name.trim().takeIf { it.isNotEmpty() }?.lowercase()?.let { lookup[it] }

        var groundedMatches = 0
        val updated = shapes.map { s ->
            val targetBox = findBox(s.target)
            val fromBox = findBox(s.fromTarget)
            val toBox = findBox(s.toTarget)
            if (targetBox == null && fromBox == null && toBox == null) return@map s

            when (s.type) {
                "arrow" -> {
                    var nx1 = s.x1
                    var ny1 = s.y1
                    var nx2 = s.x2
                    var ny2 = s.y2
                    if (fromBox != null) {
                        nx1 = fromBox.centerX01
                        ny1 = fromBox.centerY01
                        groundedMatches++
                    }
                    val destBox = toBox ?: targetBox
                    if (destBox != null) {
                        nx2 = destBox.centerX01
                        ny2 = destBox.centerY01
                        groundedMatches++
                        if (fromBox == null && nx1 == 0f && ny1 == 0f) {
                            nx1 = (if (nx2 >= 0.5f) nx2 - 0.18f else nx2 + 0.18f).coerceIn(0.06f, 0.94f)
                            ny1 = (if (ny2 >= 0.45f) ny2 - 0.14f else ny2 + 0.14f).coerceIn(0.08f, 0.92f)
                        }
                    }
                    s.copy(x1 = nx1, y1 = ny1, x2 = nx2, y2 = ny2)
                }

                "line" -> {
                    if (fromBox != null || toBox != null) {
                        var nx1 = s.x1; var ny1 = s.y1; var nx2 = s.x2; var ny2 = s.y2
                        if (fromBox != null) {
                            nx1 = fromBox.centerX01; ny1 = fromBox.centerY01; groundedMatches++
                        }
                        if (toBox != null) {
                            nx2 = toBox.centerX01; ny2 = toBox.centerY01; groundedMatches++
                        }
                        s.copy(x1 = nx1, y1 = ny1, x2 = nx2, y2 = ny2)
                    } else if (targetBox != null) {
                        groundedMatches++
                        val uy = if (s.brush == DrawBrush.HIGHLIGHTER) {
                            targetBox.centerY01
                        } else {
                            (targetBox.bottom01 + 0.008f).coerceIn(0.02f, 0.99f)
                        }
                        s.copy(x1 = targetBox.left01, y1 = uy, x2 = targetBox.right01, y2 = uy)
                    } else s
                }

                "rect" -> {
                    val box = targetBox ?: toBox ?: fromBox
                    if (box != null) {
                        groundedMatches++
                        s.copy(x1 = box.left01, y1 = box.top01, x2 = box.right01, y2 = box.bottom01)
                    } else s
                }

                "circle" -> {
                    val box = targetBox ?: toBox ?: fromBox
                    if (box != null) {
                        groundedMatches++
                        s.copy(
                            x1 = box.centerX01,
                            y1 = box.centerY01,
                            rx = (box.width01 * 0.56f).coerceIn(0.03f, 0.48f),
                            ry = (box.height01 * 0.56f).coerceIn(0.025f, 0.48f)
                        )
                    } else s
                }

                "text" -> {
                    val box = targetBox ?: toBox ?: fromBox
                    if (box != null) {
                        groundedMatches++
                        val ty = if (box.top01 >= 0.12f) {
                            (box.top01 - 0.035f).coerceAtLeast(0.04f)
                        } else {
                            (box.bottom01 + 0.04f).coerceAtMost(0.95f)
                        }
                        s.copy(x1 = box.centerX01, y1 = ty)
                    } else s
                }

                "textbox" -> {
                    val box = targetBox ?: toBox ?: fromBox
                    if (box != null) {
                        groundedMatches++
                        val explicitWidth = (s.x2 - s.x1).coerceAtLeast(0f)
                        val groundedRight = maxOf(
                            box.right01,
                            (box.left01 + 0.24f).coerceAtMost(0.98f),
                            (box.left01 + explicitWidth).coerceAtMost(0.98f)
                        )
                        val groundedBottom = if (s.y2 > s.y1) {
                            maxOf(box.bottom01, (box.top01 + (s.y2 - s.y1)).coerceAtMost(0.98f))
                        } else {
                            box.bottom01
                        }
                        s.copy(
                            x1 = box.left01,
                            y1 = box.top01,
                            x2 = groundedRight,
                            y2 = groundedBottom
                        )
                    } else s
                }

                "freehand" -> {
                    when {
                        s.points.isEmpty() && fromBox != null && toBox != null -> {
                            groundedMatches += 2
                            s.copy(
                                points = listOf(
                                    fromBox.centerX01 to fromBox.centerY01,
                                    toBox.centerX01 to toBox.centerY01
                                )
                            )
                        }
                        s.points.isEmpty() && targetBox != null -> {
                            groundedMatches++
                            val cx = targetBox.centerX01
                            val cy = targetBox.centerY01
                            val rx = (targetBox.width01 * 0.58f).coerceIn(0.035f, 0.46f)
                            val ry = (targetBox.height01 * 0.58f).coerceIn(0.025f, 0.46f)
                            val loopPts = (0..16).map { i ->
                                val theta = (i.toDouble() / 16.0) * 2.0 * PI
                                val px = (cx + cos(theta).toFloat() * rx).coerceIn(0.01f, 0.99f)
                                val py = (cy + sin(theta).toFloat() * ry).coerceIn(0.01f, 0.99f)
                                px to py
                            }
                            s.copy(points = loopPts, smooth = true)
                        }
                        else -> s
                    }
                }

                else -> s
            }
        }
        return updated to groundedMatches
    }

    suspend fun groundShapesOnScreen(
        shapes: List<DrawShape>,
        settingsProvider: () -> JarvisSettings,
        prepareScreenForPilot: suspend () -> Unit
    ): DrawGroundingResult {
        val uniqueTargets = collectUniqueTargets(shapes)
        if (uniqueTargets.isEmpty()) {
            return DrawGroundingResult(ok = true, shapes = shapes, groundedCount = 0)
        }

        val settings = settingsProvider()
        if (settings.geminiApiKey.isBlank()) {
            return DrawGroundingResult(
                ok = false,
                shapes = shapes,
                errorMessage = "Gemini API key is required to visually ground target anchors (${uniqueTargets.joinToString(", ")}) on screen (or pass direct 0..1000 coordinates)."
            )
        }
        val service = JarvisAccessibilityService.instance
            ?: return DrawGroundingResult(
                ok = false,
                shapes = shapes,
                errorMessage = "J.A.R.V.I.S. Phone Pilot (Accessibility Service) is offline. Enable it in Jarvis permissions to visually ground targets on screen."
            )

        prepareScreenForPilot()
        delay(120L)

        // Single screenshot honoring Stark Security Shield
        val (jpeg, capMsg) = service.captureScreenJpeg(maxDimension = 1280, quality = 85)
        if (jpeg == null || jpeg.isEmpty()) {
            return DrawGroundingResult(ok = false, shapes = shapes, errorMessage = capMsg)
        }

        val sanitized = ModelRouter.sanitizeModel(settings.geminiModel, GeminiModel.HYDROGEN.apiId)
        val visionModel = if (sanitized.contains("flash-lite", ignoreCase = true)) {
            GeminiModel.HYDROGEN.apiId
        } else {
            sanitized
        }
        val visionThinking = if (visionModel.contains("neon", true) || visionModel.contains("carbon", true)) {
            ThinkingLevel.MEDIUM.apiValue
        } else {
            ThinkingLevel.LOW.apiValue
        }
        val client = GeminiLlmClient(
            apiKey = settings.geminiApiKey,
            model = visionModel,
            thinkingLevel = visionThinking
        )

        val targetListText = uniqueTargets.mapIndexed { idx, t -> "${idx + 1}. \"$t\"" }.joinToString("\n")
        val prompt = """
            Locate ALL of the following UI elements on this smartphone screenshot in ONE single JSON response:
            $targetListText
            A translucent 10x10 0..1000 calibration grid (lines & edge ticks at 100..900) is overlaid onto this copy ONLY to help you read exact 0..1000 coordinates.
            Return ONLY a single compact JSON object with NO markdown fences:
            {"targets": {"<exact target name>": {"found": true, "box_2d": [ymin, xmin, ymax, xmax]}}}
            Rules:
            - Keys inside "targets" MUST match each requested target name verbatim.
            - box_2d is [ymin, xmin, ymax, xmax] read straight off the 0..1000 calibration grid (tight bounding box around each element).
            - Ignore the calibration grid lines and tick numbers themselves.
            - If a target is not visible on screen, set {"found": false}.
        """.trimIndent()

        val griddedJpeg = ImageCanvasEngine.overlayCalibrationGridJpeg(jpeg)
        val raw = client.analyzeImage(
            jpegBytes = griddedJpeg,
            prompt = prompt,
            systemInstruction = "You are a pixel-accurate mobile UI multi-target bounding-box locator. Return strictly valid JSON only."
        )

        val boxes = parseMultiTargetBoxes(raw, uniqueTargets)
        val (groundedShapes, matchedCount) = applyGroundedBoxes(shapes, boxes)
        if (matchedCount == 0 && shapes.all { hasNoExplicitCoords(it) }) {
            return DrawGroundingResult(
                ok = false,
                shapes = shapes,
                errorMessage = "Could not locate any requested targets on screen: ${uniqueTargets.joinToString(", ")}."
            )
        }
        return DrawGroundingResult(
            ok = true,
            shapes = groundedShapes,
            groundedCount = boxes.size
        )
    }

    private fun hasNoExplicitCoords(s: DrawShape): Boolean = when (s.type) {
        "freehand" -> s.points.size < 2
        "svg_path" -> s.svgPath.isBlank()
        "line", "arrow", "rect" -> s.x1 == 0f && s.y1 == 0f && s.x2 == 0f && s.y2 == 0f
        "circle", "textbox" -> s.x1 == 0f && s.y1 == 0f
        else -> false
    }
}

internal fun extractVisualArgString(args: JSONObject, vararg keys: String): String {
    for (k in keys) {
        if (args.has(k) && !args.isNull(k)) {
            val raw = args.opt(k) ?: continue
            return when (raw) {
                JSONObject.NULL -> ""
                is JSONArray -> raw.toString()
                is JSONObject -> raw.toString()
                is String -> raw
                else -> raw.toString()
            }
        }
    }
    return ""
}

internal fun optVisualDouble(args: JSONObject, key: String): Double? {
    if (!args.has(key) || args.isNull(key)) return null
    val raw = args.opt(key) ?: return null
    val d = when (raw) {
        is Number -> raw.toDouble()
        is String -> raw.trim().toDoubleOrNull()
        else -> null
    } ?: return null
    return if (d.isNaN() || d.isInfinite()) null else d
}

/**
 * Tool 1 (v5.6.0): Preset-Free Screen Marker & Vision Scene Marker Artist (`draw_on_screen`).
 *
 * Supports BOTH:
 * - Instant 0ms direct `shapes_json` (freehand, arrow, line, rect, circle, text, svg_path) with optional multi-target Vision grounding
 * - Vision Scene Marker Artist mode (`prompt` + `inspect_screen=true`): captures live screen (honoring Stark Security Shield),
 *   auto-routes via [ModelRouter] (`gemini-4-hydrogen` LOW for quick marks, `gemini-4-neon` MEDIUM for complex sketches/diagrams,
 *   `gemini-4-carbon` MEDIUM for frontier reasoning), generates scene-aligned marker strokes, and renders live 100% click-through.
 */
class DrawOnScreenTool(
    private val visualOverlayManager: JarvisVisualOverlayManager,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val screenCaptureOverride: (suspend () -> Pair<ByteArray?, String>)? = null,
    private val visionGeneratorOverride: (suspend (decision: ModelRouteDecision, jpeg: ByteArray?, prompt: String, systemInstruction: String) -> String)? = null,
    private val verifyGeneratorOverride: (suspend (previewJpeg: ByteArray, critiquePrompt: String, systemInstruction: String) -> String)? = null
) : JarvisTool {

    override val spec = ToolSpec(
        name = "draw_on_screen",
        description = "Draw directly over ANY app on screen with 8 studio brushes (marker, translucent highlighter, precision pen, Stark neon, graphite pencil, soft airbrush, angled calligraphy, eraser) and rich primitives (freehand, arrow, line, rect, circle, text, textbox, callout, polygon, star, bracket/brace, badge_icon, svg_path) — 100% click-through with staggered hand-drawn reveal, calibration-grid Vision precision, semantic shape IDs for follow-up modify_drawing edits, and automatic 2-pass visual self-verification ('Draw -> Inspect -> Refine') on complex drawings. Pass 'prompt' (with inspect_screen=true) for Vision Scene Marker Artist mode OR pass direct 'shapes_json' for instant 0ms vector drawing.",
        params = listOf(
            ToolParam(
                name = "prompt",
                type = "string",
                description = "Natural-language description of what to draw, circle, underline, highlight, or sketch onto the current screen (Vision Scene Marker Artist mode when shapes_json is omitted).",
                required = false
            ),
            ToolParam(
                name = "shapes_json",
                type = "string",
                description = "Optional direct JSON array (or {\"shapes\":[...]}) of up to 96 shapes for instant 0ms drawing: 'freehand', 'arrow', 'line', 'rect', 'circle', 'text', 'textbox', 'callout', 'polygon', 'star', 'bracket'/'brace', 'badge_icon', 'svg_path' in 0..1000 coordinates or with target/from_target/to_target. Supports semantic 'id', 'brush', 'color', 'stroke_width', 'opacity', 'rotation', 'fill', 'fill_gradient', 'shadow', 'arrow_head', 'delay_ms', 'dashed', 'label', 'box_style', 'title', 'align'.",
                required = false
            ),
            ToolParam(
                name = "brush",
                type = "string",
                description = "Default drawing brush: 'marker' (bold felt-tip, default), 'highlighter' (wide translucent chisel-tip), 'pen' (crisp precision ink), 'neon' (glowing Stark laser), 'pencil' (textured graphite), 'airbrush' (soft feathered shading), 'calligraphy' (angled chisel-nib), or 'eraser'.",
                required = false,
                enumValues = listOf("marker", "highlighter", "pen", "neon", "pencil", "airbrush", "calligraphy", "eraser")
            ),
            ToolParam(
                name = "inspect_screen",
                type = "boolean",
                description = "When true (default for prompt mode), captures the live screen (honoring Stark Security Shield) so strokes align accurately with photos, text, diagrams, or UI elements.",
                required = false
            ),
            ToolParam(
                name = "complexity",
                type = "string",
                description = "Model tier hint for prompt mode: 'auto' (default: Hydrogen for quick marks, Neon for sketches/diagrams, Carbon for frontier), 'simple', 'complex', or 'frontier'.",
                required = false,
                enumValues = listOf("auto", "simple", "complex", "frontier")
            ),
            ToolParam(
                name = "verify",
                type = "boolean",
                description = "Optional 2-pass visual self-verification ('Draw -> Inspect -> Refine'): renders Pass 1 onto a temporary off-screen copy and asks Gemini Vision to critique alignment/overlaps/legibility and apply surgical patches. Omit for automatic triggering on complex/multi-shape drawings; pass true to force or false to skip.",
                required = false
            ),
            ToolParam(
                name = "title",
                type = "string",
                description = "Optional short title describing this drawing layer.",
                required = false
            ),
            ToolParam(
                name = "accent_color",
                type = "string",
                description = "Default color for shapes without an explicit color: 'theme', 'amber', 'yellow', 'pink', 'cyan', 'emerald', 'red', 'white', or '#RRGGBB'.",
                required = false
            ),
            ToolParam(
                name = "duration_sec",
                type = "number",
                description = "Auto-dismiss timer in seconds (default 60s; 0 stays until dismissed; range 0..180).",
                required = false
            ),
            ToolParam(
                name = "replace",
                type = "boolean",
                description = "If false (default), layers this drawing on top of existing marks/projections. Set true to clear previous overlays first.",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val prompt = args.optString("prompt", "").trim()
        val shapesRaw = extractVisualArgString(args, "shapes_json", "shapes")
        val defaultBrush = DrawBrush.fromWire(args.optString("brush", ""), DrawBrush.MARKER)
        val complexity = args.optString("complexity", "auto").trim().ifBlank { "auto" }
        val title = args.optString("title", "").trim()
        val accentColor = VisualOverlayParser.normalizeAccentColor(args.optString("accent_color", "theme"))
        val replace = args.optBoolean("replace", false)
        val durationSec = (optVisualDouble(args, "duration_sec")?.toFloat() ?: DEFAULT_DRAW_DURATION_SEC)
            .coerceIn(JarvisVisualOverlayManager.MIN_DURATION_SEC, JarvisVisualOverlayManager.MAX_DURATION_SEC)

        // Mode A: Direct shapes_json (instant 0ms draw + optional multi-target Vision grounding)
        if (shapesRaw.isNotBlank()) {
            val parsedShapes = VisualOverlayParser.parseDrawShapes(shapesRaw, defaultBrush = defaultBrush)
            if (parsedShapes.isEmpty()) {
                return ToolExecutionOutput(
                    false,
                    "Could not parse any valid drawing shapes from 'shapes_json' (supported: freehand, arrow, line, rect, circle, text, textbox, svg_path)."
                )
            }
            val grounded = DrawTargetGrounder.groundShapesOnScreen(
                shapes = parsedShapes,
                settingsProvider = settingsProvider,
                prepareScreenForPilot = prepareScreenForPilot
            )
            if (!grounded.ok) {
                return ToolExecutionOutput(false, grounded.errorMessage)
            }
            val item = VisualOverlayItem(
                id = "draw_${UUID.randomUUID().toString().take(8)}",
                kind = VisualOverlayKind.DRAW,
                title = title,
                shapes = grounded.shapes,
                modelUsed = "",
                accentColor = accentColor,
                durationSec = durationSec
            )
            val shown = visualOverlayManager.show(item, replace = replace)
            val hostAttached = visualOverlayManager.isHostAttached()
            val hostNote = if (hostAttached) "" else {
                " (Note: enable J.A.R.V.I.S. Accessibility Service in Settings to draw over other apps.)"
            }
            val titleNote = if (shown.title.isNotBlank()) " '${shown.title}'" else ""
            val groundNote = if (grounded.groundedCount > 0) {
                " (${grounded.groundedCount} vision target${if (grounded.groundedCount == 1) "" else "s"} grounded)"
            } else ""
            val ttlNote = if (shown.durationSec > 0f) " for ${shown.durationSec.toInt()}s" else " until dismissed"
            val shapeIds = shown.shapes.map { it.id }
            val idsNote = DrawingStudioHelper.formatShapeIdsSummary(shapeIds)
            val msg = "Drew ${shown.shapes.size} ${defaultBrush.wireName} shape${if (shown.shapes.size == 1) "" else "s"} on screen$titleNote$groundNote$ttlNote [overlay_id=${shown.id}].$idsNote$hostNote"
            val data = JSONObject()
                .put("overlay_id", shown.id)
                .put("kind", shown.kind.wireName)
                .put("brush", defaultBrush.wireName)
                .put("shape_count", shown.shapes.size)
                .put("shape_ids", JSONArray(shapeIds))
                .put("grounded_targets", grounded.groundedCount)
                .put("verified", false)
                .put("active_count", visualOverlayManager.activeOverlays.value.size)
                .put("host_attached", hostAttached)
            return ToolExecutionOutput(true, msg, data)
        }

        // Mode B: Vision Scene Marker Artist mode via prompt + ModelRouter
        if (prompt.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Provide either 'shapes_json' (for direct vector strokes) or 'prompt' (for Vision Scene Marker Artist mode) to draw_on_screen."
            )
        }

        val settings = settingsProvider()
        if (visionGeneratorOverride == null && settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Gemini API key is required for Vision Scene Marker Artist mode (or pass direct 'shapes_json')."
            )
        }

        val verifyParam: Boolean? = if (args.has("verify") && !args.isNull("verify")) {
            args.optBoolean("verify")
        } else null

        val inspectScreen = args.optBoolean("inspect_screen", true)
        var rawScreenJpeg: ByteArray? = null
        if (inspectScreen) {
            val (jpeg, capMsg) = captureLiveScreen(prepareScreenForPilot, screenCaptureOverride)
            if (jpeg == null || jpeg.isEmpty()) {
                return ToolExecutionOutput(false, capMsg)
            }
            rawScreenJpeg = jpeg
        }
        // Phase 1 Calibration-Grid Vision Grounding: overlay 10x10 0..1000 grid on temporary Vision copy ONLY
        val visionJpeg: ByteArray? = rawScreenJpeg?.let { ImageCanvasEngine.overlayCalibrationGridJpeg(it) }

        val decision = ModelRouter.route(
            text = prompt,
            settings = settings,
            taskKind = TaskKind.DRAW,
            requestedComplexity = complexity
        )

        val artistSystem = """
            You are J.A.R.V.I.S. Vision Screen Marker Artist (v6.0 Drawing Studio).
            Output ONLY a single-line minified compact JSON array of 1 to 48 drawing shape objects (NO indentation, NO newlines, NO prose, NO markdown fences) aligned precisely to the 0..1000 normalized screen space (x: 0 left -> 1000 right, y: 0 top -> 1000 bottom).
            CALIBRATION GRID: When a translucent 10x10 0..1000 coordinate calibration grid (hairline lines and edge tick numbers 100..900 along top & left borders) is visible on the screenshot, read your exact x/y coordinates straight off those grid lines — NEVER draw the calibration grid or tick numbers yourself!
            Include a short semantic "id" on every shape (e.g. "top_hat_brim", "arrow_1", "note_1") so follow-up modify_drawing edits can target individual shapes.
            Supported shape types:
            - {"type":"freehand","id":"...","points":[[x,y],...],"smooth":true,"closed":false,"fill":false,"brush":"marker|highlighter|pen|neon|pencil|airbrush|calligraphy","color":"...","stroke_width":7,"opacity":1,"delay_ms":0} (up to 32 points per smooth freehand curve)
            - {"type":"arrow","id":"...","x1":...,"y1":...,"x2":...,"y2":...,"curve":0.18,"arrow_head":"single|double|hollow|dot","label":"optional","brush":"...","color":"...","stroke_width":6,"delay_ms":160}
            - {"type":"line","id":"...","x1":...,"y1":...,"x2":...,"y2":...,"dashed":false,"brush":"...","color":"...","stroke_width":6,"delay_ms":120}
            - {"type":"rect","id":"...","box_2d":[ymin,xmin,ymax,xmax],"corner_radius":12,"fill":false,"fill_gradient":["#start","#end"],"shadow":false,"rotation":0,"opacity":1,"brush":"...","color":"...","delay_ms":120}
            - {"type":"circle","id":"...","x":cx,"y":cy,"rx":rx,"ry":ry,"fill":false,"fill_gradient":["#start","#end"],"shadow":false,"opacity":1,"brush":"...","color":"...","delay_ms":120}
            - {"type":"polygon","id":"...","points":[[x,y],...],"fill":false,"color":"..."} OR {"type":"polygon","id":"...","cx":500,"cy":500,"radius":120,"sides":6,"rotation":0,"fill":true,"color":"..."}
            - {"type":"star","id":"...","cx":500,"cy":500,"radius":100,"inner_radius":42,"sides":5,"fill":true,"color":"amber"}
            - {"type":"callout","id":"...","text":"Speech or note text","x":...,"y":...,"width":340,"tx":targetX,"ty":targetY,"tail_style":"speech|thought","box_style":"glass|paper|sticky","color":"..."}
            - {"type":"bracket","id":"...","from":[x1,y1],"to":[x2,y2],"style":"curly|square","side":"left|right|top|bottom","label":"optional","color":"..."}
            - {"type":"badge_icon","id":"...","x":...,"y":...,"radius":34,"icon":"check|cross|warning|star|pin|1..9","color":"..."}
            - {"type":"text","id":"...","text":"Short label","x":...,"y":...,"badge":true,"text_size_sp":15,"color":"...","delay_ms":240}
            - {"type":"textbox","id":"...","text":"Multi-line\nwrapped text","title":"optional header","x":...,"y":...,"width":380,"box_style":"glass|paper|sticky|transparent|outline","align":"left|center|right","font_size":15,"color":"...","delay_ms":240}
            - {"type":"svg_path","id":"...","svg_path":"M ... Q ... C ... S ... T ... Z","fill":false,"fill_gradient":["#start","#end"],"brush":"...","color":"...","stroke_width":6,"delay_ms":160}
            Colors: 'yellow', 'pink', 'cyan', 'blue', 'navy', 'black', 'emerald', 'amber', 'red', 'white', or '#RRGGBB'.
            Brushes: 'marker' (bold felt-tip), 'highlighter' (wide translucent chisel-tip, stroke_width 24-30), 'pen' (fine precision ink), 'neon' (glowing Stark laser), 'pencil' (textured graphite sketch), 'airbrush' (soft feathered shading/glow), 'calligraphy' (angled chisel-nib).
            Worksheets & forms: when writing solved answers onto a white worksheet, quiz, or form, use {"type":"textbox","box_style":"paper"|"transparent","color":"navy"} (or "black" / "#1D4ED8") aligned directly over each blank line or answer field.
        """.trimIndent()

        val artistPrompt = buildString {
            appendLine("Task: $prompt")
            appendLine("Preferred default brush: ${defaultBrush.wireName}")
            if (accentColor != "theme") appendLine("Preferred accent color: $accentColor")
            if (visionJpeg != null) {
                appendLine("Inspect the attached live smartphone screenshot (with temporary 0..1000 calibration grid) carefully and read exact coordinates off the grid lines so every stroke, arrow, circle, highlight, callout, and written answer aligns precisely with the real objects, photos, blanks, text lines, or UI controls. Never draw the calibration grid itself.")
            }
            appendLine("Use semantic 'id' fields and staggered 'delay_ms' values (e.g. 0, 120, 240, 360...) so strokes animate smoothly in logical order. Output ONLY a single-line minified compact JSON array (1-48 shapes, <= 32 points per smooth freehand curve, no indentation, no newlines, no markdown fences).")
        }

        val artistThinking = when {
            decision.model.contains("neon", ignoreCase = true) -> ThinkingLevel.LOW.apiValue
            decision.model.contains("carbon", ignoreCase = true) && !complexity.equals("frontier", ignoreCase = true) ->
                ThinkingLevel.LOW.apiValue
            else -> decision.thinkingLevel
        }

        val rawResponse = try {
            if (visionGeneratorOverride != null) {
                visionGeneratorOverride.invoke(decision, visionJpeg, artistPrompt, artistSystem)
            } else {
                val client = GeminiLlmClient(
                    apiKey = settings.geminiApiKey,
                    model = decision.model,
                    thinkingLevel = artistThinking
                )
                val imgs = if (visionJpeg != null) listOf("Live smartphone screen with 0..1000 calibration grid" to visionJpeg) else emptyList()
                client.deepThink(
                    task = artistPrompt,
                    imagesJpeg = imgs,
                    systemInstruction = artistSystem,
                    maxOutputTokens = 8192,
                    temperature = 0.25,
                    responseMimeType = "application/json"
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            return ToolExecutionOutput(
                false,
                "Vision Screen Marker Artist (${decision.model}) failed: ${err.message ?: "unknown error"}"
            )
        }

        var shapes = VisualOverlayParser.parseDrawShapes(rawResponse, defaultBrush = defaultBrush)
        if (shapes.isEmpty()) {
            return ToolExecutionOutput(
                false,
                "Vision Screen Marker Artist (${decision.model}) did not return valid drawing shapes: ${rawResponse.take(160)}"
            )
        }

        // Phase 1 Pass-2 Visual Self-Verification ("Draw -> Inspect -> Refine")
        var verified = false
        var verificationRefined = false
        var verificationSummary = ""
        val shouldRunVerify = rawScreenJpeg != null && DrawingStudioHelper.shouldVerifyDrawing(
            prompt = prompt,
            complexity = complexity,
            verifyParam = verifyParam,
            routeTier = decision.tier,
            shapeCount = shapes.size
        )
        if (shouldRunVerify && (verifyGeneratorOverride != null || (visionGeneratorOverride == null && settings.geminiApiKey.isNotBlank()))) {
            val baseJpeg = rawScreenJpeg!!
            val normalizedForPreview = shapes.map { DrawingStudioHelper.drawShapeToNormalizedCanvasShape(it) }
            val renderedPreview = ImageCanvasEngine.renderShapesPreviewForVerification(baseJpeg, normalizedForPreview)
            val previewBytes = renderedPreview ?: if (verifyGeneratorOverride != null) baseJpeg else null
            if (previewBytes != null) {
                val pass1Json = JSONArray().apply {
                    shapes.forEach { put(DrawingStudioHelper.drawShapeToVectorJson(it)) }
                }.toString()
                val critiqueSystem = """
                    You are J.A.R.V.I.S. Visual Drawing Verifier.
                    Inspect the rendered preview showing Pass-1 shapes drawn on the base screenshot (with light 100..900 edge ticks for 0..1000 coordinate reference).
                    Check: (1) alignment to the real objects/text/blanks, (2) unwanted overlaps or clipping off screen, (3) contrast & legibility, (4) completeness for the requested task.
                    Return ONLY compact JSON (NO markdown fences):
                    - If Pass 1 looks well-aligned and clean: {"ok":true}
                    - If surgical fixes improve alignment/legibility: {"ok":false,"summary":"brief reason","patches":[{"action":"move","shape_id":"...","dx":0,"dy":-25},{"action":"restyle","shape_id":"...","color":"...","stroke_width":6},{"action":"delete","shape_id":"..."},{"action":"add","shape":{...}}]}
                    - If the entire layout needs redoing: {"ok":false,"summary":"brief reason","replace_all":[...]}
                """.trimIndent()
                val critiquePrompt = "Original task: $prompt\nPass-1 shapes (0..1000 space): $pass1Json\nInspect the rendered preview image and return {\"ok\":true} or targeted patches."
                try {
                    val critiqueRaw = if (verifyGeneratorOverride != null) {
                        verifyGeneratorOverride.invoke(previewBytes, critiquePrompt, critiqueSystem)
                    } else {
                        val verifierClient = GeminiLlmClient(
                            apiKey = settings.geminiApiKey,
                            model = GeminiModel.HYDROGEN.apiId,
                            thinkingLevel = ThinkingLevel.LOW.apiValue
                        )
                        verifierClient.deepThink(
                            task = critiquePrompt,
                            imagesJpeg = listOf("Pass-1 rendered drawing preview" to previewBytes),
                            systemInstruction = critiqueSystem,
                            maxOutputTokens = 4096,
                            temperature = 0.15,
                            responseMimeType = "application/json"
                        )
                    }
                    verified = true
                    val critique = DrawingStudioHelper.parseVerificationCritique(critiqueRaw)
                    verificationSummary = critique.notes
                    if (!critique.ok) {
                        val replaceArr = critique.replaceAllArray
                        if (replaceArr != null && replaceArr.length() > 0) {
                            val replaced = VisualOverlayParser.parseDrawShapes(
                                replaceArr.toString(),
                                defaultBrush = defaultBrush
                            )
                            if (replaced.isNotEmpty()) {
                                shapes = replaced
                                verificationRefined = true
                            }
                        } else if (critique.patches.isNotEmpty()) {
                            val (patched, appliedCount) = DrawingStudioHelper.applyPatchesToDrawShapes(
                                existing = shapes,
                                patches = critique.patches,
                                defaultBrush = defaultBrush
                            )
                            if (appliedCount > 0 && patched.isNotEmpty()) {
                                shapes = patched
                                verificationRefined = true
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Gracefully keep Pass 1 if verification fails
                }
            }
        }

        val item = VisualOverlayItem(
            id = "draw_${UUID.randomUUID().toString().take(8)}",
            kind = VisualOverlayKind.DRAW,
            title = title.ifBlank { prompt.take(42) },
            shapes = shapes,
            modelUsed = decision.model,
            accentColor = accentColor,
            durationSec = durationSec
        )
        val shown = visualOverlayManager.show(item, replace = replace)
        val hostAttached = visualOverlayManager.isHostAttached()
        val hostNote = if (hostAttached) "" else {
            " (Note: enable J.A.R.V.I.S. Accessibility Service in Settings to draw over other apps.)"
        }
        val ttlNote = if (shown.durationSec > 0f) " for ${shown.durationSec.toInt()}s" else " until dismissed"
        val verifyNote = when {
            verificationRefined -> " [verified & refined]"
            verified -> " [verified]"
            else -> ""
        }
        val shapeIds = shown.shapes.map { it.id }
        val idsNote = DrawingStudioHelper.formatShapeIdsSummary(shapeIds)
        val msg = "Drew ${shown.shapes.size} scene-aligned ${defaultBrush.wireName} stroke${if (shown.shapes.size == 1) "" else "s"} via ${decision.model} (${decision.tier.name.lowercase()})$verifyNote$ttlNote [overlay_id=${shown.id}].$idsNote$hostNote"

        val data = JSONObject()
            .put("overlay_id", shown.id)
            .put("kind", shown.kind.wireName)
            .put("brush", defaultBrush.wireName)
            .put("shape_count", shown.shapes.size)
            .put("shape_ids", JSONArray(shapeIds))
            .put("model_used", decision.model)
            .put("tier", decision.tier.name.lowercase())
            .put("thinking_level", artistThinking)
            .put("route_reason", decision.reason)
            .put("inspected_screen", rawScreenJpeg != null)
            .put("verified", verified)
            .put("verification_refined", verificationRefined)
            .put("verification_summary", verificationSummary)
            .put("active_count", visualOverlayManager.activeOverlays.value.size)
            .put("host_attached", hostAttached)

        return ToolExecutionOutput(true, msg, data)
    }

    companion object {
        const val DEFAULT_DRAW_DURATION_SEC = 60f
    }
}

/**
 * Tool 1b (v5.7.0): First-Class On-Screen Text Boxes (`add_text_box`).
 *
 * Places clean, multi-line word-wrapped text boxes (powered by Android `StaticLayout`) directly over
 * ANY Android app — stacking seamlessly with marker strokes and clearing via the Clear chip or
 * `dismiss_visual_overlay`.
 *
 * Supports THREE modes:
 * 1. Direct single text box (`text` + optional `title`, `target`, `x`/`y`/`width`/`height`, `style`, `align`, `font_size`, `accent_color`)
 * 2. Multi-box batch in ONE call (`boxes_json`)
 * 3. Vision Auto-Placement (`prompt` + `inspect_screen=true` default): captures live screen (Stark Security Shielded),
 *    routes via [ModelRouter] (`TaskKind.DRAW`), calls `GeminiLlmClient.deepThink` with `ThinkingLevel.LOW` (unless `frontier`),
 *    `maxOutputTokens = 8192`, `responseMimeType = "application/json"`, and places pixel-aligned `"textbox"` shapes
 *    (auto-choosing `"paper"`/`"transparent"` on white worksheets/PDFs and `"glass"`/`"sticky"` on dark screens/notes).
 */
class AddTextBoxTool(
    private val visualOverlayManager: JarvisVisualOverlayManager,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val screenCaptureOverride: (suspend () -> Pair<ByteArray?, String>)? = null,
    private val visionGeneratorOverride: (suspend (decision: ModelRouteDecision, jpeg: ByteArray?, prompt: String, systemInstruction: String) -> String)? = null
) : JarvisTool {

    override val spec = ToolSpec(
        name = "add_text_box",
        description = "Place one or more clean, multi-line word-wrapped text boxes, notes, explanations, or filled worksheet answers directly over ANY app on screen (100% click-through, auto-height so text never clips, stacks cleanly with marker strokes). Supports single 'text' (with optional x/y/width/height or Vision 'target'), multiple boxes in ONE call via 'boxes_json', OR Vision Auto-Placement via 'prompt' (inspect_screen=true default) which inspects the live screen and places aligned boxes (automatically picking 'paper'/'transparent' with dark ink for white worksheets/PDFs and 'glass'/'sticky' for dark screens/notes).",
        params = listOf(
            ToolParam(
                name = "text",
                type = "string",
                description = "Single text box content (supports multi-line \\n line breaks, up to 1200 chars).",
                required = false
            ),
            ToolParam(
                name = "boxes_json",
                type = "string",
                description = "JSON array of multiple text box objects in ONE call (each supports text, title, x, y, width, height, box_2d, target, style/box_style, align, font_size, color).",
                required = false
            ),
            ToolParam(
                name = "prompt",
                type = "string",
                description = "Natural-language Vision Auto-Placement instruction (inspect_screen=true default): inspects the live screen and places pixel-aligned text boxes onto blanks, worksheets, forms, or margins.",
                required = false
            ),
            ToolParam(
                name = "title",
                type = "string",
                description = "Optional short bold header line displayed above the body text (<= 90 chars).",
                required = false
            ),
            ToolParam(
                name = "target",
                type = "string",
                description = "Optional named UI element or worksheet region to visually ground the text box onto in one Vision pass.",
                required = false
            ),
            ToolParam(
                name = "x",
                type = "number",
                description = "Left X position in 0..1000 (or 0..1) normalized screen coordinates.",
                required = false
            ),
            ToolParam(
                name = "y",
                type = "number",
                description = "Top Y position in 0..1000 (or 0..1) normalized screen coordinates.",
                required = false
            ),
            ToolParam(
                name = "width",
                type = "number",
                description = "Optional text box width in 0..1000 (or 0..1) screen width (default 380 / 0.38).",
                required = false
            ),
            ToolParam(
                name = "height",
                type = "number",
                description = "Optional minimum box height in 0..1000 (or 0..1); omit for automatic height based on wrapped lines.",
                required = false
            ),
            ToolParam(
                name = "style",
                type = "string",
                description = "Visual text box theme: 'glass' (default dark translucent Stark card), 'paper' (white worksheet card with crisp dark/navy ink), 'sticky' (warm yellow sticky note), 'transparent' (bare multi-line ink directly over screen/worksheets), or 'outline' (tinted transparent box with crisp colored border).",
                required = false,
                enumValues = listOf("glass", "paper", "sticky", "transparent", "outline")
            ),
            ToolParam(
                name = "align",
                type = "string",
                description = "Multi-line text alignment: 'left' (default), 'center', or 'right'.",
                required = false,
                enumValues = listOf("left", "center", "right")
            ),
            ToolParam(
                name = "font_size",
                type = "number",
                description = "Body text size in sp (default 15, range 10..44).",
                required = false
            ),
            ToolParam(
                name = "accent_color",
                type = "string",
                description = "Accent or ink color: 'theme', 'black', 'navy', 'blue', 'amber', 'yellow', 'pink', 'cyan', 'emerald', 'red', 'white', or '#RRGGBB'.",
                required = false
            ),
            ToolParam(
                name = "inspect_screen",
                type = "boolean",
                description = "When true (default for prompt mode), captures the live screen (honoring Stark Security Shield) so text boxes align accurately with worksheets, blanks, or apps.",
                required = false
            ),
            ToolParam(
                name = "complexity",
                type = "string",
                description = "Model tier hint for prompt mode: 'auto' (default), 'simple', 'complex', or 'frontier'.",
                required = false,
                enumValues = listOf("auto", "simple", "complex", "frontier")
            ),
            ToolParam(
                name = "duration_sec",
                type = "number",
                description = "Auto-dismiss timer in seconds (default 60s; 0 stays until dismissed; range 0..180).",
                required = false
            ),
            ToolParam(
                name = "replace",
                type = "boolean",
                description = "If false (default), stacks cleanly alongside existing marks and text boxes. Set true to clear previous overlays first.",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val rawText = if (args.has("text") && !args.isNull("text")) {
            args.optString("text", "")
                .replace("\r\n", "\n")
                .replace("\r", "\n")
                .trim()
        } else ""
        val boxesRaw = extractVisualArgString(args, "boxes_json", "boxes")
        val prompt = args.optString("prompt", "").trim()
        val title = args.optString("title", "").replace('\n', ' ').trim().take(90)
        val target = args.optString("target", "").trim()
        val styleRaw = args.optString("style", "").ifBlank { args.optString("box_style", "") }.trim()
        val boxStyle = TextBoxStyle.fromWire(styleRaw, TextBoxStyle.GLASS)
        val alignRaw = args.optString("align", "").ifBlank { args.optString("text_align", "") }.trim().lowercase()
        val textAlign = when (alignRaw) {
            "center", "centre", "middle" -> "center"
            "right", "end" -> "right"
            else -> "left"
        }
        val fontSizeSp = (optVisualDouble(args, "font_size") ?: optVisualDouble(args, "text_size_sp") ?: 15.0)
            .toFloat().coerceIn(10f, 44f)
        val accentRaw = args.optString("accent_color", "").ifBlank { args.optString("color", "theme") }
        val accentColor = VisualOverlayParser.normalizeAccentColor(accentRaw)
        val complexity = args.optString("complexity", "auto").trim().ifBlank { "auto" }
        val replace = args.optBoolean("replace", false)
        val durationSec = (optVisualDouble(args, "duration_sec")?.toFloat() ?: DEFAULT_TEXTBOX_DURATION_SEC)
            .coerceIn(JarvisVisualOverlayManager.MIN_DURATION_SEC, JarvisVisualOverlayManager.MAX_DURATION_SEC)

        // Mode 1: Multi-box batch via boxes_json
        if (boxesRaw.isNotBlank()) {
            val parsedBoxes = parseTextBoxArray(
                raw = boxesRaw,
                defaultStyle = boxStyle,
                defaultAlign = textAlign,
                defaultFontSizeSp = fontSizeSp,
                defaultColor = accentColor
            )
            if (parsedBoxes.isEmpty()) {
                return ToolExecutionOutput(
                    false,
                    "Could not parse any valid text boxes from 'boxes_json' (each item needs non-empty 'text' or 'title')."
                )
            }
            val grounded = DrawTargetGrounder.groundShapesOnScreen(
                shapes = parsedBoxes,
                settingsProvider = settingsProvider,
                prepareScreenForPilot = prepareScreenForPilot
            )
            if (!grounded.ok) {
                return ToolExecutionOutput(false, grounded.errorMessage)
            }
            val item = VisualOverlayItem(
                id = "tbox_${UUID.randomUUID().toString().take(8)}",
                kind = VisualOverlayKind.DRAW,
                title = title,
                shapes = grounded.shapes,
                modelUsed = "",
                accentColor = accentColor,
                durationSec = durationSec
            )
            val shown = visualOverlayManager.show(item, replace = replace)
            val hostAttached = visualOverlayManager.isHostAttached()
            val hostNote = if (hostAttached) "" else {
                " (Note: enable J.A.R.V.I.S. Accessibility Service in Settings to display text boxes over other apps.)"
            }
            val groundNote = if (grounded.groundedCount > 0) {
                " (${grounded.groundedCount} vision target${if (grounded.groundedCount == 1) "" else "s"} grounded)"
            } else ""
            val ttlNote = if (shown.durationSec > 0f) " for ${shown.durationSec.toInt()}s" else " until dismissed"
            val shapeIds = shown.shapes.map { it.id }
            val idsNote = DrawingStudioHelper.formatShapeIdsSummary(shapeIds)
            val msg = "Placed ${shown.shapes.size} text box${if (shown.shapes.size == 1) "" else "es"} on screen$groundNote$ttlNote [overlay_id=${shown.id}].$idsNote$hostNote"
            val data = JSONObject()
                .put("overlay_id", shown.id)
                .put("kind", shown.kind.wireName)
                .put("box_count", shown.shapes.size)
                .put("shape_ids", JSONArray(shapeIds))
                .put("style", boxStyle.wireName)
                .put("grounded_targets", grounded.groundedCount)
                .put("active_count", visualOverlayManager.activeOverlays.value.size)
                .put("host_attached", hostAttached)
            return ToolExecutionOutput(true, msg, data)
        }

        // Mode 2: Single direct text box via text
        if (rawText.isNotBlank()) {
            val singleObj = JSONObject()
                .put("type", "textbox")
                .put("text", rawText)
                .put("box_style", boxStyle.wireName)
                .put("text_align", textAlign)
                .put("text_size_sp", fontSizeSp.toDouble())
                .put("color", accentColor)
                .put("delay_ms", 0)
            if (title.isNotBlank()) singleObj.put("title", title)
            if (target.isNotBlank()) singleObj.put("target", target)
            optVisualDouble(args, "x")?.let { singleObj.put("x", it) }
            optVisualDouble(args, "y")?.let { singleObj.put("y", it) }
            optVisualDouble(args, "width")?.let { singleObj.put("width", it) }
            optVisualDouble(args, "height")?.let { singleObj.put("height", it) }
            args.optJSONArray("box_2d")?.let { singleObj.put("box_2d", it) }

            val parsed = VisualOverlayParser.parseDrawShapes(JSONArray().put(singleObj).toString())
            if (parsed.isEmpty()) {
                return ToolExecutionOutput(false, "Could not build a valid text box from the supplied arguments.")
            }
            val grounded = DrawTargetGrounder.groundShapesOnScreen(
                shapes = parsed,
                settingsProvider = settingsProvider,
                prepareScreenForPilot = prepareScreenForPilot
            )
            if (!grounded.ok) {
                return ToolExecutionOutput(false, grounded.errorMessage)
            }
            val item = VisualOverlayItem(
                id = "tbox_${UUID.randomUUID().toString().take(8)}",
                kind = VisualOverlayKind.DRAW,
                title = title,
                shapes = grounded.shapes,
                modelUsed = "",
                accentColor = accentColor,
                durationSec = durationSec
            )
            val shown = visualOverlayManager.show(item, replace = replace)
            val hostAttached = visualOverlayManager.isHostAttached()
            val hostNote = if (hostAttached) "" else {
                " (Note: enable J.A.R.V.I.S. Accessibility Service in Settings to display text boxes over other apps.)"
            }
            val groundNote = if (grounded.groundedCount > 0) " (vision target grounded)" else ""
            val ttlNote = if (shown.durationSec > 0f) " for ${shown.durationSec.toInt()}s" else " until dismissed"
            val shapeIds = shown.shapes.map { it.id }
            val idsNote = DrawingStudioHelper.formatShapeIdsSummary(shapeIds)
            val msg = "Placed ${boxStyle.wireName} text box on screen$groundNote$ttlNote [overlay_id=${shown.id}].$idsNote$hostNote"
            val data = JSONObject()
                .put("overlay_id", shown.id)
                .put("kind", shown.kind.wireName)
                .put("box_count", shown.shapes.size)
                .put("shape_ids", JSONArray(shapeIds))
                .put("style", boxStyle.wireName)
                .put("align", textAlign)
                .put("grounded_targets", grounded.groundedCount)
                .put("active_count", visualOverlayManager.activeOverlays.value.size)
                .put("host_attached", hostAttached)
            return ToolExecutionOutput(true, msg, data)
        }

        // Mode 3: Vision Auto-Placement via prompt + ModelRouter
        if (prompt.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Provide 'text' (single text box), 'boxes_json' (multiple text boxes), or 'prompt' (Vision Auto-Placement) to add_text_box."
            )
        }

        val settings = settingsProvider()
        if (visionGeneratorOverride == null && settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Gemini API key is required for Vision Auto-Placement mode (or pass direct 'text' / 'boxes_json')."
            )
        }

        val inspectScreen = args.optBoolean("inspect_screen", true)
        var screenJpeg: ByteArray? = null
        if (inspectScreen) {
            val (jpeg, capMsg) = captureLiveScreen(prepareScreenForPilot, screenCaptureOverride)
            if (jpeg == null || jpeg.isEmpty()) {
                return ToolExecutionOutput(false, capMsg)
            }
            screenJpeg = ImageCanvasEngine.overlayCalibrationGridJpeg(jpeg)
        }

        val decision = ModelRouter.route(
            text = prompt,
            settings = settings,
            taskKind = TaskKind.DRAW,
            requestedComplexity = complexity
        )

        val tbThinking = if (
            decision.tier == ModelTier.FRONTIER ||
            complexity.equals("frontier", ignoreCase = true)
        ) {
            decision.thinkingLevel
        } else {
            ThinkingLevel.LOW.apiValue
        }

        val textBoxSystem = """
            You are J.A.R.V.I.S. Vision On-Screen Text Box Architect.
            Output ONLY a single-line minified compact JSON array of 1 to 48 "textbox" objects (NO indentation outside strings, NO prose, NO markdown fences) aligned precisely to the 0..1000 normalized smartphone screen space (x: 0 left -> 1000 right, y: 0 top -> 1000 bottom).
            CALIBRATION GRID: A translucent 10x10 0..1000 coordinate calibration grid (hairline lines & edge ticks at 100..900) is overlaid onto the attached screenshot ONLY to help you read exact x/y coordinates — read positions directly off the grid and NEVER draw or mention the grid itself!
            Schema for each text box:
            {"type":"textbox","id":"semantic_id","text":"Multi-line\nwrapped text","title":"optional short header","x":left,"y":top,"width":w,"box_style":"glass|paper|sticky|transparent|outline","align":"left|center|right","font_size":15,"color":"navy|black|blue|theme|amber|cyan|emerald|red|white|#RRGGBB","delay_ms":0}
            (You may also use "box_2d":[ymin,xmin,ymax,xmax] instead of x/y/width. Omit "height" so vertical height auto-sizes cleanly to wrapped lines without clipping!)
            SMART SURFACE STYLE SELECTION:
            - On white/light worksheets, PDFs, quizzes, forms, or documents: ALWAYS choose "box_style":"paper" (clean white card over dense areas) or "box_style":"transparent" (crisp multi-line ink directly over blank lines/answer boxes) with dark ink "navy" (#1E3A8A), "black" (#0F172A), or "blue" (#2563EB).
            - On dark apps, code editors, photos, videos, or dark-mode screens: choose "box_style":"glass" (sleek dark translucent Stark glass card) or "box_style":"sticky" (warm yellow sticky note for reminders/callouts) or "box_style":"outline".
            - Preserve real line breaks using \n inside "text" for lists, derivations, steps, or multi-line explanations.
            - Keep every text box cleanly inside margins (x >= 20, x + width <= 980, y >= 50) without overlapping other boxes.
        """.trimIndent()

        val textBoxPrompt = buildString {
            appendLine("Task: $prompt")
            if (title.isNotBlank()) appendLine("Preferred header title: $title")
            if (styleRaw.isNotBlank()) appendLine("Preferred box_style: ${boxStyle.wireName}")
            if (alignRaw.isNotBlank()) appendLine("Preferred text alignment: $textAlign")
            if (accentColor != "theme") appendLine("Preferred ink/accent color: $accentColor")
            if (screenJpeg != null) {
                appendLine("Inspect the attached live smartphone screenshot (with temporary 0..1000 calibration grid) carefully and read exact coordinates off the grid lines so every text box aligns directly over the exact blank lines, worksheet fields, margins, or UI regions. Never draw the calibration grid itself.")
            }
            appendLine("Output ONLY a single-line minified compact JSON array of 'textbox' objects (no prose, no markdown fences).")
        }

        val rawResponse = try {
            if (visionGeneratorOverride != null) {
                visionGeneratorOverride.invoke(decision, screenJpeg, textBoxPrompt, textBoxSystem)
            } else {
                val client = GeminiLlmClient(
                    apiKey = settings.geminiApiKey,
                    model = decision.model,
                    thinkingLevel = tbThinking
                )
                val imgs = if (screenJpeg != null) listOf("Live smartphone screen with 0..1000 calibration grid" to screenJpeg) else emptyList()
                client.deepThink(
                    task = textBoxPrompt,
                    imagesJpeg = imgs,
                    systemInstruction = textBoxSystem,
                    maxOutputTokens = 8192,
                    temperature = 0.2,
                    responseMimeType = "application/json"
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            return ToolExecutionOutput(
                false,
                "Vision Text Box Architect (${decision.model}) failed: ${err.message ?: "unknown error"}"
            )
        }

        val shapes = parseTextBoxArray(
            raw = rawResponse,
            defaultStyle = boxStyle,
            defaultAlign = textAlign,
            defaultFontSizeSp = fontSizeSp,
            defaultColor = accentColor
        )
        if (shapes.isEmpty()) {
            return ToolExecutionOutput(
                false,
                "Vision Text Box Architect (${decision.model}) did not return valid text boxes: ${rawResponse.take(160)}"
            )
        }

        val item = VisualOverlayItem(
            id = "tbox_${UUID.randomUUID().toString().take(8)}",
            kind = VisualOverlayKind.DRAW,
            title = title.ifBlank { prompt.take(42) },
            shapes = shapes,
            modelUsed = decision.model,
            accentColor = accentColor,
            durationSec = durationSec
        )
        val shown = visualOverlayManager.show(item, replace = replace)
        val hostAttached = visualOverlayManager.isHostAttached()
        val hostNote = if (hostAttached) "" else {
            " (Note: enable J.A.R.V.I.S. Accessibility Service in Settings to display text boxes over other apps.)"
        }
        val ttlNote = if (shown.durationSec > 0f) " for ${shown.durationSec.toInt()}s" else " until dismissed"
        val shapeIds = shown.shapes.map { it.id }
        val idsNote = DrawingStudioHelper.formatShapeIdsSummary(shapeIds)
        val msg = "Placed ${shown.shapes.size} scene-aligned text box${if (shown.shapes.size == 1) "" else "es"} via ${decision.model} (${decision.tier.name.lowercase()})$ttlNote [overlay_id=${shown.id}].$idsNote$hostNote"
        val data = JSONObject()
            .put("overlay_id", shown.id)
            .put("kind", shown.kind.wireName)
            .put("box_count", shown.shapes.size)
            .put("shape_ids", JSONArray(shapeIds))
            .put("style", shown.shapes.first().boxStyle.wireName)
            .put("model_used", decision.model)
            .put("tier", decision.tier.name.lowercase())
            .put("thinking_level", tbThinking)
            .put("route_reason", decision.reason)
            .put("inspected_screen", screenJpeg != null)
            .put("active_count", visualOverlayManager.activeOverlays.value.size)
            .put("host_attached", hostAttached)
        return ToolExecutionOutput(true, msg, data)
    }

    companion object {
        const val DEFAULT_TEXTBOX_DURATION_SEC = 60f

        internal fun parseTextBoxArray(
            raw: String,
            defaultStyle: TextBoxStyle = TextBoxStyle.GLASS,
            defaultAlign: String = "left",
            defaultFontSizeSp: Float = 15f,
            defaultColor: String = "theme"
        ): List<DrawShape> {
            val trimmed = VisualOverlayHtmlBuilder.stripMarkdownFences(raw).trim()
            if (trimmed.isEmpty()) return emptyList()

            val jsonArr: JSONArray? = when {
                trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull()
                trimmed.startsWith("{") -> {
                    val obj = runCatching { JSONObject(trimmed) }.getOrNull()
                    if (obj != null) {
                        obj.optJSONArray("boxes")
                            ?: obj.optJSONArray("textboxes")
                            ?: obj.optJSONArray("text_boxes")
                            ?: obj.optJSONArray("notes")
                            ?: obj.optJSONArray("shapes")
                            ?: obj.optJSONArray("items")
                            ?: JSONArray().put(obj)
                    } else null
                }
                else -> {
                    val arrMatch = Regex("\\[.*]", RegexOption.DOT_MATCHES_ALL).find(trimmed)
                    arrMatch?.let { m -> runCatching { JSONArray(m.value) }.getOrNull() }
                }
            }
            val rawObjects: List<JSONObject> = if (jsonArr != null && jsonArr.length() > 0) {
                buildList(jsonArr.length()) {
                    for (i in 0 until jsonArr.length()) {
                        jsonArr.optJSONObject(i)?.let { add(it) }
                    }
                }
            } else {
                VisualOverlayParser.recoverPartialJsonShapeObjects(trimmed)
            }
            if (rawObjects.isEmpty()) return emptyList()

            val normalizedArr = JSONArray()
            for (obj in rawObjects) {
                val copy = runCatching { JSONObject(obj.toString()) }.getOrElse { continue }
                val rawType = (copy.optString("type", "")
                    .ifBlank { copy.optString("shape", "") }
                    .ifBlank { copy.optString("kind", "") })
                    .trim().lowercase().replace('-', '_').replace(' ', '_')
                if (rawType.isEmpty() || rawType == "text") {
                    copy.put("type", "textbox")
                }
                val isStickyAlias = rawType == "sticky" || rawType == "sticky_note"
                if (!isStickyAlias &&
                    !copy.has("box_style") && !copy.has("boxStyle") && !copy.has("style")
                ) {
                    copy.put("box_style", defaultStyle.wireName)
                }
                if (!copy.has("align") && !copy.has("text_align") && !copy.has("textAlign")) {
                    copy.put("text_align", defaultAlign)
                }
                if (!copy.has("font_size") && !copy.has("text_size") &&
                    !copy.has("text_size_sp") && !copy.has("textSizeSp") && !copy.has("size")
                ) {
                    copy.put("text_size_sp", defaultFontSizeSp.toDouble())
                }
                if (!copy.has("color") && !copy.has("stroke") &&
                    !copy.has("accent_color") && !copy.has("accentColor") && defaultColor != "theme"
                ) {
                    copy.put("color", defaultColor)
                }
                normalizedArr.put(copy)
            }
            return VisualOverlayParser.parseDrawShapes(normalizedArr.toString())
        }
    }
}

/**
 * Tool 2 (v5.6.0): Preset-Free Scene-Aware Holographic Projection (`project_on_screen`).
 *
 * Supports BOTH:
 * - Direct `html` / `svg` projection (`mode="fullscreen"` 100% click-through transparent WebView OR `mode="card"` floating Stark glass HUD card)
 * - Vision Scene Projection mode (`prompt` + `inspect_screen=true`): captures live screen (honoring Stark Security Shield),
 *   auto-routes via [ModelRouter] to `gemini-4-neon` (MEDIUM) or `gemini-4-carbon` (MEDIUM), generates bespoke transparent
 *   full-viewport animated SVG/HTML aligned directly onto live photos/objects/apps on screen (e.g. animated water cycle over
 *   a live photo of the sea and clouds!), and projects 100% click-through!
 */
class ProjectOnScreenTool(
    private val visualOverlayManager: JarvisVisualOverlayManager,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val screenCaptureOverride: (suspend () -> Pair<ByteArray?, String>)? = null,
    private val visionGeneratorOverride: (suspend (decision: ModelRouteDecision, jpeg: ByteArray?, prompt: String, systemInstruction: String) -> String)? = null
) : JarvisTool {

    override val spec = ToolSpec(
        name = "project_on_screen",
        description = "Project bespoke, preset-free animated SVG/HTML/Canvas holograms directly over ANY Android app. In 'fullscreen' mode (default), projects a 100% click-through transparent full-viewport visual aligned to live photos, videos, maps, or apps on screen (e.g. projecting an animated water cycle directly over a photo of the sea and clouds!). In 'card' mode, projects a sleek floating interactive Stark glass HUD card. Pass 'prompt' (with inspect_screen=true) for Vision Scene Projection powered automatically by Gemini 4 Neon / Carbon via ModelRouter, OR pass direct 'html'/'svg'.",
        params = listOf(
            ToolParam(
                name = "prompt",
                type = "string",
                description = "Natural-language description of the animated scene projection or custom interactive HUD visual to craft (Vision Scene Projection mode when html/svg are omitted).",
                required = false
            ),
            ToolParam(
                name = "html",
                type = "string",
                description = "Direct self-contained HTML/CSS/SVG/Canvas/JS markup (zero external URLs/CDN; transparent background for fullscreen mode; CSS variables --accent, --accent-soft, --text, --muted, --border available).",
                required = false
            ),
            ToolParam(
                name = "svg",
                type = "string",
                description = "Direct <svg>...</svg> shorthand automatically wrapped in a responsive transparent viewport (fullscreen) or Stark HUD card.",
                required = false
            ),
            ToolParam(
                name = "mode",
                type = "string",
                description = "Projection surface: 'fullscreen' (default, 100% click-through transparent overlay across the entire screen) or 'card' (compact floating Stark glass HUD card).",
                required = false,
                enumValues = listOf("fullscreen", "card")
            ),
            ToolParam(
                name = "inspect_screen",
                type = "boolean",
                description = "When true (default for fullscreen prompt mode), captures the live screen (honoring Stark Security Shield) so the projection aligns directly onto objects, photos, or UI visible on screen.",
                required = false
            ),
            ToolParam(
                name = "complexity",
                type = "string",
                description = "Model tier hint for prompt mode: 'auto' (default: Gemini 4 Neon MEDIUM, auto-upgrading frontier scientific/system visualisations to Gemini 4 Carbon MEDIUM), 'simple', 'complex', or 'frontier'.",
                required = false,
                enumValues = listOf("auto", "simple", "complex", "frontier")
            ),
            ToolParam(
                name = "title",
                type = "string",
                description = "Optional short title for card header or status summary.",
                required = false
            ),
            ToolParam(
                name = "position",
                type = "string",
                description = "Anchor position for mode='card': 'top_right' (default), 'top_left', 'top_center', 'bottom_right', 'bottom_left', 'bottom_center', or 'center'.",
                required = false,
                enumValues = listOf("top_right", "top_left", "top_center", "bottom_right", "bottom_left", "bottom_center", "center")
            ),
            ToolParam(
                name = "card_width",
                type = "number",
                description = "Optional floating card width in dp for mode='card' (default 340, range 220..440).",
                required = false
            ),
            ToolParam(
                name = "card_height",
                type = "number",
                description = "Optional floating card content height in dp for mode='card' (default 360, range 140..640).",
                required = false
            ),
            ToolParam(
                name = "accent_color",
                type = "string",
                description = "Accent color: 'theme', 'amber', 'yellow', 'pink', 'cyan', 'emerald', 'red', 'white', or '#RRGGBB'.",
                required = false
            ),
            ToolParam(
                name = "duration_sec",
                type = "number",
                description = "Auto-dismiss timer in seconds (default 30s; 0 stays until dismissed; range 0..180).",
                required = false
            ),
            ToolParam(
                name = "replace",
                type = "boolean",
                description = "If true (default), cleanly replaces active overlays. Set false to layer alongside existing drawings or projections.",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val prompt = args.optString("prompt", "").trim()
        val rawHtml = args.optString("html", "").trim()
        val rawSvg = args.optString("svg", "").trim()
        val mode = ProjectionMode.fromWire(args.optString("mode", "fullscreen"))
        val complexity = args.optString("complexity", "auto").trim().ifBlank { "auto" }
        val title = args.optString("title", "").trim()
        val position = VisualOverlayParser.normalizePosition(args.optString("position", "top_right"))
        val accentColor = VisualOverlayParser.normalizeAccentColor(args.optString("accent_color", "theme"))
        val cardWidthDp = optVisualDouble(args, "card_width")?.toInt()?.coerceIn(220, 440) ?: 340
        val cardHeightDp = optVisualDouble(args, "card_height")?.toInt()?.coerceIn(140, 640) ?: 360
        val replace = args.optBoolean("replace", true)
        val durationSec = (optVisualDouble(args, "duration_sec")?.toFloat() ?: DEFAULT_PROJECT_DURATION_SEC)
            .coerceIn(JarvisVisualOverlayManager.MIN_DURATION_SEC, JarvisVisualOverlayManager.MAX_DURATION_SEC)

        // Mode A: Direct HTML / SVG projection
        if (rawHtml.isNotBlank() || rawSvg.isNotBlank()) {
            val resolvedHtml = when {
                rawHtml.isNotBlank() -> VisualOverlayHtmlBuilder.stripMarkdownFences(rawHtml)
                mode == ProjectionMode.FULLSCREEN ->
                    "<div style=\"position:fixed;inset:0;width:100vw;height:100vh;background:transparent;\">$rawSvg</div>"
                else ->
                    "<div style=\"display:flex;align-items:center;justify-content:center;width:100%;\">$rawSvg</div>"
            }
            val item = VisualOverlayItem(
                id = "proj_${UUID.randomUUID().toString().take(8)}",
                kind = VisualOverlayKind.PROJECT,
                projectionMode = mode,
                title = title,
                html = resolvedHtml,
                modelUsed = "",
                position = position,
                accentColor = accentColor,
                cardWidthDp = cardWidthDp,
                cardHeightDp = cardHeightDp,
                durationSec = durationSec
            )
            val shown = visualOverlayManager.show(item, replace = replace)
            val hostAttached = visualOverlayManager.isHostAttached()
            val hostNote = if (hostAttached) "" else {
                " (Note: enable J.A.R.V.I.S. Accessibility Service in Settings to project overlays over other apps.)"
            }
            val titleNote = if (shown.title.isNotBlank()) " '${shown.title}'" else ""
            val ttlNote = if (shown.durationSec > 0f) " for ${shown.durationSec.toInt()}s" else " until dismissed"
            val modeLabel = if (mode == ProjectionMode.FULLSCREEN) "fullscreen holographic projection" else "HUD card (${shown.cardWidthDp}x${shown.cardHeightDp}dp)"
            val msg = "Projected $modeLabel$titleNote$ttlNote [overlay_id=${shown.id}].$hostNote"
            val data = JSONObject()
                .put("overlay_id", shown.id)
                .put("kind", shown.kind.wireName)
                .put("mode", shown.projectionMode.wireName)
                .put("card_width", shown.cardWidthDp)
                .put("card_height", shown.cardHeightDp)
                .put("active_count", visualOverlayManager.activeOverlays.value.size)
                .put("host_attached", hostAttached)
            return ToolExecutionOutput(true, msg, data)
        }

        // Mode B: Vision Scene Projection mode via prompt + ModelRouter
        if (prompt.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Provide 'prompt' (for Vision Scene Projection) or direct 'html'/'svg' markup to project_on_screen."
            )
        }

        val settings = settingsProvider()
        if (visionGeneratorOverride == null && settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Gemini API key is required for Vision Scene Projection mode (or pass direct 'html'/'svg')."
            )
        }

        val inspectScreen = if (args.has("inspect_screen")) {
            args.optBoolean("inspect_screen", mode == ProjectionMode.FULLSCREEN)
        } else {
            mode == ProjectionMode.FULLSCREEN
        }

        var screenJpeg: ByteArray? = null
        if (inspectScreen) {
            val (jpeg, capMsg) = captureLiveScreen(prepareScreenForPilot, screenCaptureOverride)
            if (jpeg == null || jpeg.isEmpty()) {
                return ToolExecutionOutput(false, capMsg)
            }
            screenJpeg = jpeg
        }

        val decision = ModelRouter.route(
            text = prompt,
            settings = settings,
            taskKind = TaskKind.PROJECT,
            requestedComplexity = complexity
        )

        val projectionSystem = if (mode == ProjectionMode.FULLSCREEN) {
            """
            You are J.A.R.V.I.S. Holographic Scene Projection Architect.
            Output ONLY raw self-contained HTML/CSS/SVG (NO prose, NO markdown fences, ZERO external URLs/CDNs/fonts).
            CRITICAL FULLSCREEN TRANSPARENCY RULES:
            - The projection sits directly on top of the user's live Android screen! NEVER paint an opaque background rectangle covering the screen; keep the root background strictly transparent so the underlying photo, video, map, or app shines right through!
            - Use a responsive full-viewport `<svg viewBox="0 0 1000 1000" preserveAspectRatio="none" style="width:100vw;height:100vh;background:transparent">` (and/or transparent positioned HTML labels/animations).
            - Inspect the attached screenshot's exact coordinates (0..1000 x/y) and anchor every animated arrow, flow particle, callout pill, glow path, and scientific label precisely onto the real visual objects in the scene (e.g. rising evaporation waves right off the sea surface into the actual clouds, condensation swirls in the clouds, falling rain drops toward land/mountains, surface runoff back to sea).
            - Make labels effortlessly readable over any bright or dark background using translucent dark glass pills (`rgba(8,12,18,0.82)`) with crisp accent borders (`var(--accent)`) and vibrant high-contrast text.
            - Include smooth, tasteful CSS `@keyframes` or SVG `<animate>` / `<animateMotion>` motion so the projection feels alive like Tony Stark's HUD.
            """.trimIndent()
        } else {
            """
            You are J.A.R.V.I.S. Holographic HUD Card Architect.
            Output ONLY raw self-contained HTML/CSS/SVG/Canvas/JS fragment (NO prose, NO markdown fences, ZERO external URLs/CDNs/fonts).
            Use CSS variables `--accent`, `--accent-soft`, `--text`, `--muted`, `--border`, `--surface` on a transparent background so it blends seamlessly inside the dark Stark glass HUD card.
            Make diagrams, charts, formulas, tables, or interactive controls crisp, compact, legible on mobile screens, and visually impressive.
            """.trimIndent()
        }

        val projectionPrompt = buildString {
            appendLine("Projection goal: $prompt")
            appendLine("Mode: ${mode.wireName}")
            if (title.isNotBlank()) appendLine("Title: $title")
            if (accentColor != "theme") appendLine("Preferred accent color: $accentColor")
            if (screenJpeg != null) {
                appendLine("Study the attached live smartphone screenshot carefully and align every graphical element directly to the exact visual regions on screen.")
            }
            appendLine("Return ONLY the self-contained HTML/SVG markup with zero external links.")
        }

        val rawResponse = try {
            if (visionGeneratorOverride != null) {
                visionGeneratorOverride.invoke(decision, screenJpeg, projectionPrompt, projectionSystem)
            } else {
                val client = GeminiLlmClient(
                    apiKey = settings.geminiApiKey,
                    model = decision.model,
                    thinkingLevel = decision.thinkingLevel
                )
                val imgs = if (screenJpeg != null) listOf("Live smartphone screen" to screenJpeg) else emptyList()
                client.deepThink(
                    task = projectionPrompt,
                    imagesJpeg = imgs,
                    systemInstruction = projectionSystem,
                    maxOutputTokens = 12288,
                    temperature = 0.3
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            return ToolExecutionOutput(
                false,
                "Vision Scene Projection (${decision.model}) failed: ${err.message ?: "unknown error"}"
            )
        }

        val generatedHtml = extractMarkupFromModelOutput(rawResponse)
        if (generatedHtml.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Vision Scene Projection (${decision.model}) did not return valid HTML/SVG markup."
            )
        }

        val item = VisualOverlayItem(
            id = "proj_${UUID.randomUUID().toString().take(8)}",
            kind = VisualOverlayKind.PROJECT,
            projectionMode = mode,
            title = title.ifBlank { prompt.take(44) },
            html = generatedHtml,
            modelUsed = decision.model,
            position = position,
            accentColor = accentColor,
            cardWidthDp = cardWidthDp,
            cardHeightDp = cardHeightDp,
            durationSec = durationSec
        )
        val shown = visualOverlayManager.show(item, replace = replace)
        val hostAttached = visualOverlayManager.isHostAttached()
        val hostNote = if (hostAttached) "" else {
            " (Note: enable J.A.R.V.I.S. Accessibility Service in Settings to project overlays over other apps.)"
        }
        val ttlNote = if (shown.durationSec > 0f) " for ${shown.durationSec.toInt()}s" else " until dismissed"
        val msg = "Projected ${mode.wireName} scene hologram via ${decision.model} (${decision.tier.name.lowercase()})$ttlNote [overlay_id=${shown.id}].$hostNote"

        val data = JSONObject()
            .put("overlay_id", shown.id)
            .put("kind", shown.kind.wireName)
            .put("mode", shown.projectionMode.wireName)
            .put("model_used", decision.model)
            .put("tier", decision.tier.name.lowercase())
            .put("thinking_level", decision.thinkingLevel)
            .put("route_reason", decision.reason)
            .put("inspected_screen", screenJpeg != null)
            .put("card_width", shown.cardWidthDp)
            .put("card_height", shown.cardHeightDp)
            .put("active_count", visualOverlayManager.activeOverlays.value.size)
            .put("host_attached", hostAttached)

        return ToolExecutionOutput(true, msg, data)
    }

    companion object {
        const val DEFAULT_PROJECT_DURATION_SEC = 30f

        internal fun extractMarkupFromModelOutput(raw: String): String {
            val stripped = VisualOverlayHtmlBuilder.stripMarkdownFences(raw).trim()
            if (stripped.isEmpty()) return ""
            // If model wrapped HTML/SVG after brief text, jump to first tag cleanly
            val firstTag = stripped.indexOf('<')
            val lastTag = stripped.lastIndexOf('>')
            return if (firstTag in 0 until lastTag) {
                stripped.substring(firstTag, lastTag + 1).trim()
            } else {
                stripped
            }
        }
    }
}

internal suspend fun captureLiveScreen(
    prepareScreenForPilot: suspend () -> Unit,
    screenCaptureOverride: (suspend () -> Pair<ByteArray?, String>)?
): Pair<ByteArray?, String> {
    if (screenCaptureOverride != null) {
        return screenCaptureOverride.invoke()
    }
    val service = JarvisAccessibilityService.instance
        ?: return null to "J.A.R.V.I.S. Phone Pilot (Accessibility Service) is offline. Enable it in Jarvis permissions to inspect and draw/project onto the live screen."
    prepareScreenForPilot()
    delay(120L)
    return service.captureScreenJpeg(maxDimension = 1280, quality = 85)
}

/**
 * Tool 3: Dismiss a specific active screen drawing / projection or clear everything on screen.
 */
class DismissVisualOverlayTool(
    private val visualOverlayManager: JarvisVisualOverlayManager
) : JarvisTool {

    override val spec = ToolSpec(
        name = "dismiss_visual_overlay",
        description = "Immediately erase a specific active screen drawing or holographic projection by overlay_id, or clear all active drawings and projections when overlay_id is omitted.",
        params = listOf(
            ToolParam(
                name = "overlay_id",
                type = "string",
                description = "Optional overlay_id returned by draw_on_screen, add_text_box, or project_on_screen. Omit or leave empty to erase all active screen drawings, text boxes, and projections.",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val overlayId = args.optString("overlay_id", "").trim().takeIf { it.isNotBlank() }
        val removed = visualOverlayManager.dismiss(overlayId)
        val remaining = visualOverlayManager.activeOverlays.value.size
        val msg = when {
            overlayId != null && removed > 0 -> "Erased overlay '$overlayId' ($remaining active remaining)."
            overlayId != null -> "No active overlay matched '$overlayId' ($remaining active)."
            removed > 0 -> "Cleared $removed active screen drawing/projection overlay${if (removed == 1) "" else "s"}."
            else -> "No active screen drawings or projections to clear."
        }
        val data = JSONObject()
            .put("dismissed_count", removed)
            .put("remaining_count", remaining)
        return ToolExecutionOutput(true, msg, data)
    }
}
