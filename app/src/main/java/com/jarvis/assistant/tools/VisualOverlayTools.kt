package com.jarvis.assistant.tools

import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.assist.DrawShape
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.assist.VisualOverlayItem
import com.jarvis.assistant.assist.VisualOverlayParser
import com.jarvis.assistant.assist.VisualPreset
import com.jarvis.assistant.services.JarvisAccessibilityService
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
        val cleaned = raw.trim().let { t ->
            if (t.startsWith("```")) {
                t.substringAfter('\n', t.removePrefix("```")).substringBeforeLast("```").trim()
            } else t
        }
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
                // Soft fallback if model slightly trimmed/normalized punctuation in key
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
                            // Auto-place clean offset tail pointing straight at the grounded element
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
                        val uy = (targetBox.bottom01 + 0.008f).coerceIn(0.02f, 0.99f)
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

        val curModel = settings.geminiModel.lowercase()
        val visionModel = if (curModel.contains("flash-lite")) GeminiModel.HYDROGEN.apiId else settings.geminiModel
        val visionThinking = if (curModel.contains("flash-lite")) ThinkingLevel.LOW.apiValue else settings.thinkingLevel
        val client = GeminiLlmClient(
            apiKey = settings.geminiApiKey,
            model = visionModel,
            thinkingLevel = visionThinking
        )

        val targetListText = uniqueTargets.mapIndexed { idx, t -> "${idx + 1}. \"$t\"" }.joinToString("\n")
        val prompt = """
            Locate ALL of the following UI elements on this smartphone screenshot in ONE single JSON response:
            $targetListText
            Return ONLY a single compact JSON object with NO markdown fences:
            {"targets": {"<exact target name>": {"found": true, "box_2d": [ymin, xmin, ymax, xmax]}}}
            Rules:
            - Keys inside "targets" MUST match each requested target name verbatim.
            - box_2d is [ymin, xmin, ymax, xmax] normalized from 0 to 1000 (tight bounding box around each element).
            - If a target is not visible on screen, set {"found": false}.
        """.trimIndent()

        val raw = client.analyzeImage(
            jpegBytes = jpeg,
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
        "circle" -> s.x1 == 0f && s.y1 == 0f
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

class ShowVisualOverlayTool(
    private val visualOverlayManager: JarvisVisualOverlayManager,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {

    override val spec = ToolSpec(
        name = "show_visual_overlay",
        description = "Project an instant, non-blocking Stark holographic visual overlay over any app on screen. Supports self-made bespoke HTML/CSS/SVG/Canvas visualisations ('custom'), direct over-screen vector/freehand drawing ('draw'), floating structured HUD cards ('timeline', 'bullet_points', 'steps', 'stats'), and pass-through over-app screen annotations ('highlight', 'circle', 'callout') with automatic Gemini Vision 'target' grounding or direct 0..1000 x/y coordinates.",
        params = listOf(
            ToolParam(
                name = "preset",
                type = "string",
                description = "Visual preset: 'custom' (self-made HTML/CSS/SVG/Canvas HUD card), 'draw' (100% click-through over-screen vector/freehand drawing), 'timeline', 'bullet_points', 'steps', 'stats' (fast floating HUD cards), or 'highlight', 'circle', 'callout' (over-app screen annotations).",
                required = true,
                enumValues = listOf("custom", "draw", "timeline", "bullet_points", "highlight", "circle", "callout", "steps", "stats")
            ),
            ToolParam(
                name = "title",
                type = "string",
                description = "Heading for a HUD card or label for a screen annotation.",
                required = false
            ),
            ToolParam(
                name = "subtitle",
                type = "string",
                description = "Optional subtitle or callout explanation text.",
                required = false
            ),
            ToolParam(
                name = "html",
                type = "string",
                description = "For preset='custom': self-contained HTML/CSS/SVG/Canvas/JS visual (zero external URLs/CDN; use CSS variables --accent, --accent-soft, --text, --muted, --border).",
                required = false
            ),
            ToolParam(
                name = "svg",
                type = "string",
                description = "Shorthand for preset='custom': raw <svg>...</svg> markup wrapped automatically in a responsive transparent Stark HUD card.",
                required = false
            ),
            ToolParam(
                name = "shapes_json",
                type = "string",
                description = "For preset='draw': JSON array (or {\"shapes\":[...]}) of vector shapes (freehand, arrow, line, rect, circle, text, svg_path) in 0..1000 normalized screen coordinates or with Vision target/from_target/to_target.",
                required = false
            ),
            ToolParam(
                name = "card_width",
                type = "number",
                description = "Optional floating card width in dp for preset='custom' (default 340, range 220..440).",
                required = false
            ),
            ToolParam(
                name = "card_height",
                type = "number",
                description = "Optional floating card content height in dp for preset='custom' (default 360, range 140..640).",
                required = false
            ),
            ToolParam(
                name = "items_json",
                type = "string",
                description = "For timeline/bullet_points/steps/stats: JSON array (e.g. [{\"time\":\"09:00\",\"title\":\"Standup\",\"status\":\"done\"}] or [\"Point 1\",\"Point 2\"] or [{\"label\":\"Battery\",\"value\":\"92%\"}]) or newline-separated plain text.",
                required = false
            ),
            ToolParam(
                name = "target",
                type = "string",
                description = "For highlight/circle/callout: natural-language description of the on-screen UI element to locate automatically via Gemini Vision (e.g. 'the Search button', 'the Export icon').",
                required = false
            ),
            ToolParam(
                name = "x",
                type = "number",
                description = "Optional direct horizontal center coordinate (0..1000 or 0.0..1.0) for highlight/circle/callout.",
                required = false
            ),
            ToolParam(
                name = "y",
                type = "number",
                description = "Optional direct vertical center coordinate (0..1000 or 0.0..1.0) for highlight/circle/callout.",
                required = false
            ),
            ToolParam(
                name = "width",
                type = "number",
                description = "Optional bounding box width (0..1000 or 0.0..1.0) when providing direct x/y coordinates.",
                required = false
            ),
            ToolParam(
                name = "height",
                type = "number",
                description = "Optional bounding box height (0..1000 or 0.0..1.0) when providing direct x/y coordinates.",
                required = false
            ),
            ToolParam(
                name = "position",
                type = "string",
                description = "HUD card anchor position on screen: 'top_right' (default), 'top_left', 'top_center', 'bottom_right', 'bottom_left', 'bottom_center', or 'center'.",
                required = false,
                enumValues = listOf("top_right", "top_left", "top_center", "bottom_right", "bottom_left", "bottom_center", "center")
            ),
            ToolParam(
                name = "accent_color",
                type = "string",
                description = "Hologram accent color: 'theme' (default, follows active Amber/Frost/Mono HUD finish), 'amber', 'cyan', 'emerald', 'red', 'white', or hex '#RRGGBB'.",
                required = false
            ),
            ToolParam(
                name = "duration_sec",
                type = "number",
                description = "Auto-dismiss timer in seconds (defaults to 25s for custom/draw, 18s for HUD cards, 10s for screen annotations; 0 stays until dismissed; max 180s).",
                required = false
            ),
            ToolParam(
                name = "replace",
                type = "boolean",
                description = "If true (default), cleanly replaces active overlays. Set false to stack multiple annotations/cards simultaneously.",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val rawPreset = args.optString("preset", "").trim()
        val preset = VisualPreset.fromWire(rawPreset)
            ?: return ToolExecutionOutput(
                false,
                "Invalid preset '$rawPreset'. Use one of: custom, draw, timeline, bullet_points, highlight, circle, callout, steps, stats."
            )

        var title = args.optString("title", "").trim()
        val subtitle = args.optString("subtitle", "").trim()
        val position = VisualOverlayParser.normalizePosition(args.optString("position", "top_right"))
        val accentColor = VisualOverlayParser.normalizeAccentColor(args.optString("accent_color", "theme"))
        val replace = args.optBoolean("replace", true)
        val durationSec = (optVisualDouble(args, "duration_sec")?.toFloat() ?: preset.defaultDurationSec)
            .coerceIn(JarvisVisualOverlayManager.MIN_DURATION_SEC, JarvisVisualOverlayManager.MAX_DURATION_SEC)

        // 1. Self-made bespoke HTML/CSS/SVG/Canvas card (preset = "custom")
        if (preset == VisualPreset.CUSTOM) {
            val rawHtml = args.optString("html", "").trim()
            val rawSvg = args.optString("svg", "").trim()
            val resolvedHtml = when {
                rawHtml.isNotBlank() -> rawHtml
                rawSvg.isNotBlank() -> "<div style=\"display:flex;align-items:center;justify-content:center;width:100%;\">$rawSvg</div>"
                else -> return ToolExecutionOutput(
                    false,
                    "Preset 'custom' requires non-empty 'html' or 'svg' markup."
                )
            }
            val cardWidthDp = optVisualDouble(args, "card_width")?.toInt()?.coerceIn(220, 440) ?: 340
            val cardHeightDp = optVisualDouble(args, "card_height")?.toInt()?.coerceIn(140, 640) ?: 360

            val item = VisualOverlayItem(
                id = "vis_${UUID.randomUUID().toString().take(8)}",
                preset = VisualPreset.CUSTOM,
                title = title,
                subtitle = subtitle,
                items = emptyList(),
                left01 = 0f,
                top01 = 0f,
                right01 = 1f,
                bottom01 = 1f,
                position = position,
                accentColor = accentColor,
                durationSec = durationSec,
                createdAtMs = 0L,
                expiresAtMs = 0L,
                html = resolvedHtml,
                cardWidthDp = cardWidthDp,
                cardHeightDp = cardHeightDp
            )
            val shown = visualOverlayManager.show(item, replace = replace)
            val hostAttached = visualOverlayManager.isHostAttached()
            val hostNote = if (hostAttached) "" else {
                " (Note: enable J.A.R.V.I.S. Accessibility Service in Settings to display overlays over other apps.)"
            }
            val titleNote = if (shown.title.isNotBlank()) " '${shown.title}'" else ""
            val ttlNote = if (shown.durationSec > 0f) " for ${shown.durationSec.toInt()}s" else " until dismissed"
            val msg = "Projected custom HUD$titleNote (${shown.cardWidthDp}x${shown.cardHeightDp}dp)$ttlNote [overlay_id=${shown.id}].$hostNote"
            val data = JSONObject()
                .put("overlay_id", shown.id)
                .put("preset", shown.preset.wireName)
                .put("card_width", shown.cardWidthDp)
                .put("card_height", shown.cardHeightDp)
                .put("active_count", visualOverlayManager.activeOverlays.value.size)
                .put("host_attached", hostAttached)
            return ToolExecutionOutput(true, msg, data)
        }

        // 2. Direct over-screen vector/freehand drawing (preset = "draw")
        if (preset == VisualPreset.DRAW) {
            val shapesRaw = extractVisualArgString(args, "shapes_json", "shapes", "items_json")
            val parsedShapes = VisualOverlayParser.parseDrawShapes(shapesRaw)
            if (parsedShapes.isEmpty()) {
                return ToolExecutionOutput(
                    false,
                    "Preset 'draw' requires a non-empty 'shapes_json' array of valid drawing shapes."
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
                id = "vis_${UUID.randomUUID().toString().take(8)}",
                preset = VisualPreset.DRAW,
                title = title,
                subtitle = subtitle,
                items = emptyList(),
                left01 = 0f,
                top01 = 0f,
                right01 = 1f,
                bottom01 = 1f,
                position = position,
                accentColor = accentColor,
                durationSec = durationSec,
                createdAtMs = 0L,
                expiresAtMs = 0L,
                shapes = grounded.shapes
            )
            val shown = visualOverlayManager.show(item, replace = replace)
            val hostAttached = visualOverlayManager.isHostAttached()
            val hostNote = if (hostAttached) "" else {
                " (Note: enable J.A.R.V.I.S. Accessibility Service in Settings to display overlays over other apps.)"
            }
            val titleNote = if (shown.title.isNotBlank()) " '${shown.title}'" else ""
            val groundNote = if (grounded.groundedCount > 0) " (${grounded.groundedCount} vision target${if (grounded.groundedCount == 1) "" else "s"} grounded)" else ""
            val ttlNote = if (shown.durationSec > 0f) " for ${shown.durationSec.toInt()}s" else " until dismissed"
            val msg = "Drew ${shown.shapes.size} vector shape${if (shown.shapes.size == 1) "" else "s"} on screen$titleNote$groundNote$ttlNote [overlay_id=${shown.id}].$hostNote"
            val data = JSONObject()
                .put("overlay_id", shown.id)
                .put("preset", shown.preset.wireName)
                .put("shape_count", shown.shapes.size)
                .put("grounded_targets", grounded.groundedCount)
                .put("active_count", visualOverlayManager.activeOverlays.value.size)
                .put("host_attached", hostAttached)
            return ToolExecutionOutput(true, msg, data)
        }

        // 3. Fast structured HUD cards & Vision-grounded single-target annotations
        val itemsRaw = extractVisualArgString(args, "items_json", "items")
        val entries = VisualOverlayParser.parseItems(itemsRaw, preset)
        val target = args.optString("target", "").trim()

        val xArg = optVisualDouble(args, "x")
        val yArg = optVisualDouble(args, "y")
        val wArg = optVisualDouble(args, "width")
        val hArg = optVisualDouble(args, "height")

        var left01 = 0.35f
        var top01 = 0.40f
        var right01 = 0.65f
        var bottom01 = 0.56f
        var groundedSummary = ""

        if (preset.isScreenAnnotation) {
            if (xArg != null && yArg != null) {
                val cx = normalizeCoord01(xArg).coerceIn(0.02f, 0.98f)
                val cy = normalizeCoord01(yArg).coerceIn(0.02f, 0.98f)
                val bw = (wArg?.let { normalizeCoord01(it) }
                    ?: if (preset == VisualPreset.CALLOUT) 0.10f else 0.22f).coerceIn(0.04f, 0.95f)
                val bh = (hArg?.let { normalizeCoord01(it) }
                    ?: if (preset == VisualPreset.CALLOUT) 0.08f else 0.12f).coerceIn(0.03f, 0.90f)
                left01 = (cx - bw * 0.5f).coerceIn(0.01f, 0.97f)
                top01 = (cy - bh * 0.5f).coerceIn(0.01f, 0.97f)
                right01 = (cx + bw * 0.5f).coerceIn((left01 + 0.02f).coerceAtMost(0.99f), 0.99f)
                bottom01 = (cy + bh * 0.5f).coerceIn((top01 + 0.02f).coerceAtMost(0.99f), 0.99f)
                if (title.isBlank() && target.isNotBlank()) {
                    title = target
                }
                groundedSummary = " at (${(cx * 1000).toInt()}, ${(cy * 1000).toInt()})"
            } else if (target.isNotBlank()) {
                val settings = settingsProvider()
                if (settings.geminiApiKey.isBlank()) {
                    return ToolExecutionOutput(
                        false,
                        "Gemini API key is required to visually locate '$target' on screen (or pass direct x/y coordinates)."
                    )
                }
                val service = JarvisAccessibilityService.instance
                    ?: return ToolExecutionOutput(
                        false,
                        "J.A.R.V.I.S. Phone Pilot (Accessibility Service) is offline. Enable it in Jarvis permissions to visually ground '$target' on screen."
                    )

                prepareScreenForPilot()
                delay(120L)

                val (jpeg, capMsg) = service.captureScreenJpeg(maxDimension = 1280, quality = 85)
                if (jpeg == null || jpeg.isEmpty()) {
                    return ToolExecutionOutput(false, capMsg)
                }

                val curModel = settings.geminiModel.lowercase()
                val visionModel = if (curModel.contains("flash-lite")) GeminiModel.HYDROGEN.apiId else settings.geminiModel
                val visionThinking = if (curModel.contains("flash-lite")) ThinkingLevel.LOW.apiValue else settings.thinkingLevel
                val client = GeminiLlmClient(
                    apiKey = settings.geminiApiKey,
                    model = visionModel,
                    thinkingLevel = visionThinking
                )

                val prompt = """
                    Locate the exact UI element on this smartphone screenshot to annotate: "$target".
                    Return ONLY a single compact JSON object with NO markdown fences:
                    {"found": true, "box_2d": [120, 100, 180, 900], "x_norm": 500, "y_norm": 150, "label": "short name", "is_sensitive": false}
                    Rules:
                    - box_2d is [ymin, xmin, ymax, xmax] normalized from 0 to 1000 (tight bounding box around the element).
                    - x_norm / y_norm are the exact center (0..1000) of box_2d.
                    - If the element is not visible on screen, return {"found": false, "reason": "why"}.
                """.trimIndent()

                val raw = client.analyzeImage(
                    jpegBytes = jpeg,
                    prompt = prompt,
                    systemInstruction = "You are a pixel-accurate mobile UI bounding-box locator. Return strictly valid JSON only."
                )

                val parsed = LocateAndTapTool.parseVisualBox(raw)
                    ?: return ToolExecutionOutput(
                        false,
                        "Could not parse visual bounds for '$target' from Vision response: ${raw.take(140)}"
                    )
                if (!parsed.found) {
                    return ToolExecutionOutput(
                        false,
                        "Could not see '$target' on screen (${parsed.reason.ifBlank { "not visible" }})."
                    )
                }

                left01 = parsed.left01
                top01 = parsed.top01
                right01 = parsed.right01
                bottom01 = parsed.bottom01
                if (title.isBlank()) {
                    title = parsed.label.ifBlank { target }
                }
                groundedSummary = " on '${parsed.label.ifBlank { target }}'"
            } else {
                return ToolExecutionOutput(
                    false,
                    "Preset '${preset.wireName}' requires either 'target' (on-screen element description) or explicit 'x' and 'y' coordinates."
                )
            }
        } else if (title.isBlank() && subtitle.isBlank() && entries.isEmpty()) {
            return ToolExecutionOutput(
                false,
                "Provide at least 'title' or 'items_json' for the '${preset.wireName}' visual HUD card."
            )
        }

        val item = VisualOverlayItem(
            id = "vis_${UUID.randomUUID().toString().take(8)}",
            preset = preset,
            title = title,
            subtitle = subtitle,
            items = entries,
            left01 = left01,
            top01 = top01,
            right01 = right01,
            bottom01 = bottom01,
            position = position,
            accentColor = accentColor,
            durationSec = durationSec,
            createdAtMs = 0L,
            expiresAtMs = 0L
        )
        val shown = visualOverlayManager.show(item, replace = replace)
        val hostAttached = visualOverlayManager.isHostAttached()
        val hostNote = if (hostAttached) {
            ""
        } else {
            " (Note: enable J.A.R.V.I.S. Accessibility Service in Settings to display overlays over other apps.)"
        }
        val titleNote = if (shown.title.isNotBlank()) " '${shown.title}'" else ""
        val countNote = if (!preset.isScreenAnnotation && entries.isNotEmpty()) " (${entries.size} items)" else ""
        val ttlNote = if (shown.durationSec > 0f) " for ${shown.durationSec.toInt()}s" else " until dismissed"

        val msg = "Projected ${preset.wireName} HUD$titleNote$groundedSummary$countNote$ttlNote [overlay_id=${shown.id}].$hostNote"
        val data = JSONObject()
            .put("overlay_id", shown.id)
            .put("preset", shown.preset.wireName)
            .put("active_count", visualOverlayManager.activeOverlays.value.size)
            .put("host_attached", hostAttached)
            .put("left01", shown.left01.toDouble())
            .put("top01", shown.top01.toDouble())
            .put("right01", shown.right01.toDouble())
            .put("bottom01", shown.bottom01.toDouble())

        return ToolExecutionOutput(true, msg, data)
    }

    private fun normalizeCoord01(v: Double): Float =
        (if (v > 1.0) v / 1000.0 else v).toFloat()
}

class DrawOnScreenTool(
    private val visualOverlayManager: JarvisVisualOverlayManager,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {

    override val spec = ToolSpec(
        name = "draw_on_screen",
        description = "Draw glowing Stark laser freehand strokes, curved arrows, underlines, boxes, circles, SVG paths, and floating text badges directly over ANY app on screen (100% click-through). Supports 0..1000 normalized screen coordinates AND automatic single-pass Gemini Vision grounding via 'target', 'from_target', and 'to_target'. Layers cleanly by default (replace=false) so you can build multi-step sketches.",
        params = listOf(
            ToolParam(
                name = "shapes_json",
                type = "string",
                description = "JSON array (or {\"shapes\":[...]}) of up to 48 shapes. Supported types: 'freehand' (points:[[x,y],...], smooth, closed), 'arrow' (x1,y1,x2,y2 or from_target/to_target/target, curve), 'line' (x1,y1,x2,y2 or target to underline), 'rect' (box_2d or x1,y1,x2,y2 or target, corner_radius, fill), 'circle' (x,y,rx,ry/r or box_2d or target, fill), 'text' (text, x,y or target, badge, text_size_sp), 'svg_path' (svg_path/d in 0..1000). Optional per-shape 'color' ('theme','amber','cyan','emerald','red','white','#RRGGBB'), 'stroke_width', 'dashed', 'label'.",
                required = true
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
                description = "Default glow accent color for shapes without an explicit color: 'theme', 'amber', 'cyan', 'emerald', 'red', 'white', or '#RRGGBB'.",
                required = false
            ),
            ToolParam(
                name = "duration_sec",
                type = "number",
                description = "Auto-dismiss timer in seconds (default 25s; 0 stays until dismissed; range 0..180).",
                required = false
            ),
            ToolParam(
                name = "replace",
                type = "boolean",
                description = "If false (default), layers this sketch on top of existing drawings/overlays. Set true to clear previous overlays first.",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val shapesRaw = extractVisualArgString(args, "shapes_json", "shapes")
        val parsedShapes = VisualOverlayParser.parseDrawShapes(shapesRaw)
        if (parsedShapes.isEmpty()) {
            return ToolExecutionOutput(
                false,
                "Provide a valid non-empty 'shapes_json' array of drawing shapes (freehand, arrow, line, rect, circle, text, svg_path)."
            )
        }

        val title = args.optString("title", "").trim()
        val accentColor = VisualOverlayParser.normalizeAccentColor(args.optString("accent_color", "theme"))
        val replace = args.optBoolean("replace", false)
        val durationSec = (optVisualDouble(args, "duration_sec")?.toFloat() ?: DEFAULT_DRAW_DURATION_SEC)
            .coerceIn(JarvisVisualOverlayManager.MIN_DURATION_SEC, JarvisVisualOverlayManager.MAX_DURATION_SEC)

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
            preset = VisualPreset.DRAW,
            title = title,
            subtitle = "",
            items = emptyList(),
            left01 = 0f,
            top01 = 0f,
            right01 = 1f,
            bottom01 = 1f,
            position = "top_right",
            accentColor = accentColor,
            durationSec = durationSec,
            createdAtMs = 0L,
            expiresAtMs = 0L,
            shapes = grounded.shapes
        )
        val shown = visualOverlayManager.show(item, replace = replace)
        val hostAttached = visualOverlayManager.isHostAttached()
        val hostNote = if (hostAttached) {
            ""
        } else {
            " (Note: enable J.A.R.V.I.S. Accessibility Service in Settings to draw over other apps.)"
        }
        val titleNote = if (shown.title.isNotBlank()) " '${shown.title}'" else ""
        val groundNote = if (grounded.groundedCount > 0) {
            " (${grounded.groundedCount} vision target${if (grounded.groundedCount == 1) "" else "s"} grounded)"
        } else ""
        val ttlNote = if (shown.durationSec > 0f) " for ${shown.durationSec.toInt()}s" else " until dismissed"
        val msg = "Drew ${shown.shapes.size} shape${if (shown.shapes.size == 1) "" else "s"} over screen$titleNote$groundNote$ttlNote [overlay_id=${shown.id}].$hostNote"

        val data = JSONObject()
            .put("overlay_id", shown.id)
            .put("preset", shown.preset.wireName)
            .put("shape_count", shown.shapes.size)
            .put("grounded_targets", grounded.groundedCount)
            .put("active_count", visualOverlayManager.activeOverlays.value.size)
            .put("host_attached", hostAttached)

        return ToolExecutionOutput(true, msg, data)
    }

    companion object {
        const val DEFAULT_DRAW_DURATION_SEC = 25f
    }
}

class DismissVisualOverlayTool(
    private val visualOverlayManager: JarvisVisualOverlayManager
) : JarvisTool {

    override val spec = ToolSpec(
        name = "dismiss_visual_overlay",
        description = "Immediately dismiss a specific active visual overlay or screen drawing by overlay_id, or clear all active visual overlays and screen drawings when overlay_id is omitted.",
        params = listOf(
            ToolParam(
                name = "overlay_id",
                type = "string",
                description = "Optional overlay_id returned by show_visual_overlay or draw_on_screen. Omit or leave empty to clear all active visual overlays and screen drawings.",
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
            overlayId != null && removed > 0 -> "Dismissed visual overlay '$overlayId' ($remaining active remaining)."
            overlayId != null -> "No active visual overlay matched '$overlayId' ($remaining active)."
            removed > 0 -> "Cleared $removed active visual overlay${if (removed == 1) "" else "s"}."
            else -> "No active visual overlays to clear."
        }
        val data = JSONObject()
            .put("dismissed_count", removed)
            .put("remaining_count", remaining)
        return ToolExecutionOutput(true, msg, data)
    }
}
