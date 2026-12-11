package com.jarvis.assistant.tools

import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.services.GestureMath
import com.jarvis.assistant.services.JarvisAccessibilityService
import com.jarvis.assistant.services.ScreenTreeSerializer
import kotlinx.coroutines.delay
import org.json.JSONObject

private val RISKY_VISUAL_TAP_KEYWORDS = listOf(
    "buy now", "place order", "pay now", "confirm purchase", "checkout",
    "delete permanently", "uninstall", "factory reset", "format",
    "jetzt kaufen", "zahlungspflichtig", "endgültig löschen", "überweisen"
)

internal fun isRiskyVisualTargetLabel(label: String): Boolean {
    val lower = label.trim().lowercase()
    return lower.isNotEmpty() && RISKY_VISUAL_TAP_KEYWORDS.any { lower.contains(it) }
}

private fun optNullableFloat(args: JSONObject, key: String): Float? {
    if (!args.has(key) || args.isNull(key)) return null
    val v = args.optDouble(key, Double.NaN)
    return if (v.isFinite()) v.toFloat() else null
}

private fun optNullableLong(args: JSONObject, key: String): Long? {
    if (!args.has(key) || args.isNull(key)) return null
    val v = args.optLong(key, Long.MIN_VALUE)
    return if (v != Long.MIN_VALUE) v else null
}

private fun createVisionClient(settings: JarvisSettings): GeminiLlmClient {
    val curModel = settings.geminiModel.lowercase()
    val visionModel = if (curModel.contains("flash-lite")) GeminiModel.HYDROGEN.apiId else settings.geminiModel
    val visionThinking = if (curModel.contains("flash-lite")) ThinkingLevel.LOW.apiValue else settings.thinkingLevel
    return GeminiLlmClient(apiKey = settings.geminiApiKey, model = visionModel, thinkingLevel = visionThinking)
}

private suspend fun locateSingleVisualTarget(
    service: JarvisAccessibilityService,
    settings: JarvisSettings,
    target: String
): Pair<LocateAndTapTool.ParsedVisualBox?, String> {
    if (settings.geminiApiKey.isBlank()) {
        return null to "Gemini API key is required for visual screen targeting."
    }
    val (jpeg, capMsg) = service.captureScreenJpeg(maxDimension = 768, quality = 70)
    if (jpeg == null || jpeg.isEmpty()) {
        return null to capMsg
    }
    val client = createVisionClient(settings)
    val prompt = """
        Locate the exact UI element or photo/image thumbnail on this smartphone screenshot: "$target".
        Return ONLY a single compact JSON object with NO markdown fences:
        {"found": true, "box_2d": [120, 100, 180, 900], "x_norm": 500, "y_norm": 150, "label": "short name", "is_sensitive": false}
        Rules:
        - The target may be a UI button, search icon, text label, OR a specific visual photo/thumbnail inside a Gallery/Photos grid (e.g., a picture of a cat).
        - box_2d is [ymin, xmin, ymax, xmax] normalized from 0 to 1000 (tight bounding box around the target).
        - x_norm / y_norm are the exact center (0..1000) of box_2d.
        - Set is_sensitive=true if the target is a payment, purchase, money transfer, password, or permanent delete button.
        - If the element or photo is not visible on screen, return {"found": false, "reason": "why"}.
    """.trimIndent()
    val raw = client.analyzeImage(
        jpegBytes = jpeg,
        prompt = prompt,
        systemInstruction = "You are a pixel-accurate mobile UI and photo-thumbnail bounding-box locator. Return strictly valid JSON only."
    )
    val parsed = LocateAndTapTool.parseVisualBox(raw)
        ?: return null to "Could not parse visual coordinates from Vision response: ${raw.take(160)}"
    if (!parsed.found) {
        return null to "Could not see '$target' on the current screen (${parsed.reason.ifBlank { "not visible" }}). Next step: tap the app's Search icon/bar (e.g. locate_and_tap(target='Search icon', type_text='...', submit=true)) or call scroll_screen(direction='down') to reveal more items, then try locate_and_tap again."
    }
    return parsed to ""
}

private suspend fun captureUpdatedScreenSuffix(service: JarvisAccessibilityService, waitMs: Long = 600L): String {
    delay(waitMs)
    val snap = service.captureScreenSnapshot() ?: return ""
    if (snap.nodes.isEmpty() && !snap.isSensitiveApp) return ""
    return "\n\nCURRENT SCREEN:\n${ScreenTreeSerializer.formatForLlm(snap)}"
}

class ReadScreenTool(
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {
    override val spec = ToolSpec(
        name = "read_screen",
        description = "Inspect the current foreground screen UI tree (returns numbered interactive elements #1, #2... with labels and coordinates; passwords and banking apps are automatically redacted).",
        params = emptyList(),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val service = JarvisAccessibilityService.instance
            ?: return ToolExecutionOutput(
                false,
                "J.A.R.V.I.S. Phone Pilot (Accessibility Service) is offline. Enable it in Jarvis permissions."
            )
        prepareScreenForPilot()
        val snapshot = service.captureScreenSnapshotAsync()
            ?: return ToolExecutionOutput(false, "No active UI window available to inspect right now.")
        val formatted = ScreenTreeSerializer.formatForLlm(snapshot)
        return ToolExecutionOutput(
            true,
            formatted,
            JSONObject()
                .put("package", snapshot.packageName)
                .put("node_count", snapshot.nodes.size)
                .put("sensitive_app", snapshot.isSensitiveApp)
        )
    }
}

class TapElementTool(
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {
    override val spec = ToolSpec(
        name = "tap_element",
        description = "Tap a UI element on the current screen by its #node_id or visible text / content description. Automatically returns the updated CURRENT SCREEN tree.",
        params = listOf(
            ToolParam("node_id", "integer", "Element index number from the most recent CURRENT SCREEN output.", required = false),
            ToolParam("query", "string", "Visible text or button label to tap if node_id is omitted.", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val service = JarvisAccessibilityService.instance
            ?: return ToolExecutionOutput(false, "Accessibility Service is offline. Enable it in Jarvis permissions.")
        prepareScreenForPilot()
        val nodeId = if (args.has("node_id") && !args.isNull("node_id")) args.optInt("node_id") else null
        val query = args.optString("query", "").takeIf { it.isNotBlank() }
        val (ok, msg) = service.tapElement(nodeId, query)
        val suffix = if (ok) captureUpdatedScreenSuffix(service) else ""
        return ToolExecutionOutput(ok, msg + suffix)
    }
}

class LocateAndTapTool(
    private val settingsProvider: () -> JarvisSettings,
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {
    override val spec = ToolSpec(
        name = "locate_and_tap",
        description = "Visually find and tap ANY photo/thumbnail ('a picture of a cat' in Gallery), button, search icon, or input on screen (NEVER use look_with_camera); optionally types & submits.",
        params = listOf(
            ToolParam("target", "string", "Clear description of what to tap (e.g. 'a picture of a cat', 'Search magnifying glass icon', 'the search bar', 'the first YouTube video', 'Send icon').", required = true),
            ToolParam("type_text", "string", "Optional text to type immediately after tapping (for search bars & text inputs).", required = false),
            ToolParam("submit", "boolean", "If true and type_text is provided, submits/searches right after typing.", required = false),
            ToolParam("long_press", "boolean", "If true, performs a 700ms long press instead of a normal tap.", required = false),
            ToolParam("clicks", "integer", "Number of taps: 1 (default), 2 (double-tap), or 3 (triple-tap).", required = false),
            ToolParam("hold_ms", "integer", "Custom press-and-hold duration in milliseconds (40-5000). Overrides long_press when set.", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val target = args.optString("target", "").trim()
        if (target.isBlank()) {
            return ToolExecutionOutput(false, "Missing 'target' description to locate and tap.")
        }
        val textToType = args.optString("type_text", "")
        val submit = args.optBoolean("submit", false)
        val longPress = args.optBoolean("long_press", false)
        val clicks = args.optInt("clicks", 1).coerceIn(1, 3)
        val holdMs = optNullableLong(args, "hold_ms")?.takeIf { it > 0L }?.coerceIn(40L, 5_000L)

        val settings = settingsProvider()
        if (settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(false, "Gemini API key is required for visual screen tapping.")
        }
        val service = JarvisAccessibilityService.instance
            ?: return ToolExecutionOutput(false, "J.A.R.V.I.S. Phone Pilot (Accessibility Service) is offline. Enable it in Jarvis permissions.")

        prepareScreenForPilot()
        delay(120L)

        val (parsed, errMsg) = locateSingleVisualTarget(service, settings, target)
        if (parsed == null) {
            return ToolExecutionOutput(false, errMsg)
        }
        val label = parsed.label.ifBlank { target }
        if (parsed.isSensitive || isRiskyVisualTargetLabel(label) || isRiskyVisualTargetLabel(target)) {
            return ToolExecutionOutput(false, "Stopped before tapping '$label' because it looks like a sensitive financial/delete action.")
        }

        val (ok, tapMsg) = service.tapNormalizedCoordinates(
            parsed.xNorm01,
            parsed.yNorm01,
            longPress = longPress,
            clicks = clicks,
            holdMs = holdMs
        )
        if (!ok) {
            return ToolExecutionOutput(false, tapMsg)
        }

        var typedNote = ""
        if (textToType.isNotEmpty()) {
            // Wait up to ~900ms for animated search pages (e.g. Flutter MIUI Gallery) to mount an editable field
            delay(260L)
            var foundEditable = false
            for (poll in 0..4) {
                val snap = service.captureScreenSnapshot()
                if (snap?.nodes?.any { it.editable } == true) {
                    foundEditable = true
                    break
                }
                if (poll < 4) delay(160L)
            }
            if (!foundEditable) {
                delay(180L)
            }
            val (tOk, tMsg) = service.typeText(nodeId = null, text = textToType, submit = submit)
            typedNote = if (tOk) " $tMsg" else " (Typing failed: $tMsg)"
        }

        val suffix = captureUpdatedScreenSuffix(service, waitMs = 650L)
        return ToolExecutionOutput(true, "$tapMsg Target: '$label'.$typedNote$suffix")
    }

    data class ParsedVisualBox(
        val found: Boolean,
        val xNorm01: Float,
        val yNorm01: Float,
        val label: String,
        val isSensitive: Boolean,
        val reason: String,
        val left01: Float = (xNorm01 - 0.08f).coerceIn(0f, 1f),
        val top01: Float = (yNorm01 - 0.05f).coerceIn(0f, 1f),
        val right01: Float = (xNorm01 + 0.08f).coerceIn(0f, 1f),
        val bottom01: Float = (yNorm01 + 0.05f).coerceIn(0f, 1f)
    )

    companion object {
        fun parseVisualBox(raw: String): ParsedVisualBox? {
            val match = Regex("\\{.*\\}", RegexOption.DOT_MATCHES_ALL).find(raw) ?: return null
            val obj = runCatching { JSONObject(match.value) }.getOrNull() ?: return null
            return parseVisualBoxObject(obj)
        }

        internal fun parseVisualBoxObject(obj: JSONObject): ParsedVisualBox {
            val found = obj.optBoolean("found", false)
            var x1000 = obj.optDouble("x_norm", 500.0)
            var y1000 = obj.optDouble("y_norm", 500.0)
            var parsedLeft: Float? = null
            var parsedTop: Float? = null
            var parsedRight: Float? = null
            var parsedBottom: Float? = null
            val box = obj.optJSONArray("box_2d")
            if (box != null && box.length() == 4) {
                val ymin = box.optDouble(0, Double.NaN)
                val xmin = box.optDouble(1, Double.NaN)
                val ymax = box.optDouble(2, Double.NaN)
                val xmax = box.optDouble(3, Double.NaN)
                if (!ymin.isNaN() && !xmin.isNaN() && !ymax.isNaN() && !xmax.isNaN()) {
                    val scale = if (maxOf(ymin, xmin, ymax, xmax) > 1.0) 1000.0 else 1.0
                    parsedLeft = (minOf(xmin, xmax) / scale).toFloat().coerceIn(0f, 1f)
                    parsedTop = (minOf(ymin, ymax) / scale).toFloat().coerceIn(0f, 1f)
                    parsedRight = (maxOf(xmin, xmax) / scale).toFloat().coerceIn(0f, 1f)
                    parsedBottom = (maxOf(ymin, ymax) / scale).toFloat().coerceIn(0f, 1f)
                    x1000 = (xmin + xmax) / 2.0
                    y1000 = (ymin + ymax) / 2.0
                }
            }
            val nx = if (x1000 > 1.0) (x1000 / 1000.0) else x1000
            val ny = if (y1000 > 1.0) (y1000 / 1000.0) else y1000
            val cx = nx.toFloat().coerceIn(0.01f, 0.99f)
            val cy = ny.toFloat().coerceIn(0.01f, 0.99f)
            val left01 = (parsedLeft ?: (cx - 0.08f)).coerceIn(0f, 1f)
            val top01 = (parsedTop ?: (cy - 0.05f)).coerceIn(0f, 1f)
            val right01 = (parsedRight ?: (cx + 0.08f)).coerceIn(0f, 1f).let { r ->
                if (r > left01) r else (left01 + 0.02f).coerceAtMost(1f)
            }
            val bottom01 = (parsedBottom ?: (cy + 0.05f)).coerceIn(0f, 1f).let { b ->
                if (b > top01) b else (top01 + 0.02f).coerceAtMost(1f)
            }
            return ParsedVisualBox(
                found = found,
                xNorm01 = cx,
                yNorm01 = cy,
                label = obj.optString("label", "").trim(),
                isSensitive = obj.optBoolean("is_sensitive", false),
                reason = obj.optString("reason", "").trim(),
                left01 = left01,
                top01 = top01,
                right01 = right01,
                bottom01 = bottom01
            )
        }
    }
}

class TapCoordinatesTool(
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {
    override val spec = ToolSpec(
        name = "tap_coordinates",
        description = "Tap, multi-tap (1-5 clicks), or press-and-hold screen coordinates (accepts 0.0..1.0 normalized OR 0..1000 Vision-scale). Returns updated CURRENT SCREEN.",
        params = listOf(
            ToolParam("x_norm", "number", "Horizontal coordinate in 0.0..1.0 OR 0..1000 (left to right).", required = true),
            ToolParam("y_norm", "number", "Vertical coordinate in 0.0..1.0 OR 0..1000 (top to bottom).", required = true),
            ToolParam("long_press", "boolean", "If true, performs a 700ms long press.", required = false),
            ToolParam("clicks", "integer", "Number of consecutive taps (1-5; 2=double-tap, 3=triple-tap). Default 1.", required = false),
            ToolParam("hold_ms", "integer", "Custom press-and-hold duration in milliseconds (40-5000). Overrides long_press when set.", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val service = JarvisAccessibilityService.instance
            ?: return ToolExecutionOutput(false, "Accessibility Service is offline.")
        prepareScreenForPilot()
        val x = args.optDouble("x_norm", 0.5).toFloat()
        val y = args.optDouble("y_norm", 0.5).toFloat()
        val longPress = args.optBoolean("long_press", false)
        val clicks = args.optInt("clicks", 1).coerceIn(1, 5)
        val holdMs = optNullableLong(args, "hold_ms")?.takeIf { it > 0L }?.coerceIn(40L, 5_000L)
        val (ok, msg) = service.tapNormalizedCoordinates(x, y, longPress = longPress, clicks = clicks, holdMs = holdMs)
        val suffix = if (ok) captureUpdatedScreenSuffix(service) else ""
        return ToolExecutionOutput(ok, msg + suffix)
    }
}

class TypeTextTool(
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {
    override val spec = ToolSpec(
        name = "type_text",
        description = "Type text into a specified editable node_id or the currently focused input field. Returns updated CURRENT SCREEN.",
        params = listOf(
            ToolParam("text", "string", "The text to enter.", required = true),
            ToolParam("node_id", "integer", "Optional editable node_id from CURRENT SCREEN.", required = false),
            ToolParam("submit", "boolean", "If true, presses the IME enter/search key after typing.", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val service = JarvisAccessibilityService.instance
            ?: return ToolExecutionOutput(false, "Accessibility Service is offline.")
        prepareScreenForPilot()
        val text = args.optString("text", "")
        val nodeId = if (args.has("node_id") && !args.isNull("node_id")) args.optInt("node_id") else null
        val submit = args.optBoolean("submit", false)
        val (ok, msg) = service.typeText(nodeId, text, submit)
        val suffix = if (ok) captureUpdatedScreenSuffix(service, waitMs = 700L) else ""
        return ToolExecutionOutput(ok, msg + suffix)
    }
}

class ScrollScreenTool(
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {
    override val spec = ToolSpec(
        name = "scroll_screen",
        description = "Scroll or fling the current screen (or a specific carousel/pane via x_norm/y_norm) with configurable distance, speed, and repeat count. Returns updated CURRENT SCREEN.",
        params = listOf(
            ToolParam("direction", "string", "Direction to move viewport content.", required = true, enumValues = listOf("down", "up", "left", "right")),
            ToolParam("distance", "string", "Scroll distance: small, medium (default), or large.", required = false, enumValues = listOf("small", "medium", "large")),
            ToolParam("speed", "string", "Scroll speed: slow, normal (default), fast, or fling.", required = false, enumValues = listOf("slow", "normal", "fast", "fling")),
            ToolParam("count", "integer", "Number of repeated swipes (1-6, default 1).", required = false),
            ToolParam("x_norm", "number", "Optional horizontal anchor (0.0..1.0 or 0..1000) to scroll inside a specific carousel or split pane.", required = false),
            ToolParam("y_norm", "number", "Optional vertical anchor (0.0..1.0 or 0..1000) to scroll inside a specific carousel or split pane.", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val service = JarvisAccessibilityService.instance
            ?: return ToolExecutionOutput(false, "Accessibility Service is offline.")
        prepareScreenForPilot()
        val dir = args.optString("direction", "down")
        val distance = args.optString("distance", "medium").ifBlank { "medium" }
        val speed = args.optString("speed", "normal").ifBlank { "normal" }
        val count = args.optInt("count", 1).coerceIn(1, 6)
        val xNorm = optNullableFloat(args, "x_norm")
        val yNorm = optNullableFloat(args, "y_norm")
        val (ok, msg) = service.scrollScreen(
            direction = dir,
            distance = distance,
            speed = speed,
            count = count,
            anchorX = xNorm,
            anchorY = yNorm
        )
        val suffix = if (ok) captureUpdatedScreenSuffix(service, waitMs = 500L) else ""
        return ToolExecutionOutput(ok, msg + suffix)
    }
}

class DragAndDropTool(
    private val settingsProvider: () -> JarvisSettings,
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {
    override val spec = ToolSpec(
        name = "drag_and_drop",
        description = "Drag and drop items, sliders, seekbars, home-screen icons, widgets, list items, maps, or multi-waypoint paths via Gemini Vision targets (from_target/to_target resolved in one screenshot), normalized coords (0..1 or 0..1000), relative direction+distance, or path_points_json. Pass hold_before_drag_ms=600 for icons/widgets/reordering/text handles so the finger never lifts. Returns updated CURRENT SCREEN.",
        params = listOf(
            ToolParam("from_target", "string", "Visual description of the item, icon, slider thumb, or handle to grab.", required = false),
            ToolParam("to_target", "string", "Visual description of the drop destination (resolved in the same Vision screenshot).", required = false),
            ToolParam("start_x", "number", "Start X coordinate (0.0..1.0 or 0..1000) when dragging by coordinates.", required = false),
            ToolParam("start_y", "number", "Start Y coordinate (0.0..1.0 or 0..1000) when dragging by coordinates.", required = false),
            ToolParam("end_x", "number", "End X coordinate (0.0..1.0 or 0..1000).", required = false),
            ToolParam("end_y", "number", "End Y coordinate (0.0..1.0 or 0..1000).", required = false),
            ToolParam("direction", "string", "Relative drag direction from start point.", required = false, enumValues = SUPPORTED_DIRECTIONS),
            ToolParam("distance", "string", "Relative drag distance: small, medium (default), large, or numeric fraction.", required = false),
            ToolParam("hold_before_drag_ms", "integer", "Hold duration (ms) before dragging without lifting finger (e.g. 600 for icons, widgets, list reordering, text handles).", required = false),
            ToolParam("hold_after_drag_ms", "integer", "Optional settle hold (ms) at drop destination before lifting finger.", required = false),
            ToolParam("duration_ms", "integer", "Drag travel duration in ms (80-4000, default 450).", required = false),
            ToolParam("path_points_json", "string", "Optional JSON array [[x1,y1],[x2,y2],...] (0..1 or 0..1000) for a continuous multi-waypoint drag.", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val service = JarvisAccessibilityService.instance
            ?: return ToolExecutionOutput(false, "J.A.R.V.I.S. Phone Pilot (Accessibility Service) is offline. Enable it in Jarvis permissions.")

        val fgPkg = service.resolveLiveForegroundPackage()
        if (ScreenTreeSerializer.isSensitivePackage(fgPkg)) {
            return ToolExecutionOutput(false, "Drag-and-drop blocked on protected financial/password app ($fgPkg) under the Stark Security Shield.")
        }

        val fromTarget = args.optString("from_target", "").trim()
        val toTarget = args.optString("to_target", "").trim()
        val pathPointsJson = args.optString("path_points_json", "").trim()
        val direction = args.optString("direction", "").trim()
        val distance = args.optString("distance", "medium").ifBlank { "medium" }
        val durationMs = args.optLong("duration_ms", 450L).coerceIn(80L, 4_000L)
        val holdBeforeMs = args.optLong("hold_before_drag_ms", 0L).coerceIn(0L, 3_000L)
        val holdAfterMs = args.optLong("hold_after_drag_ms", 0L).coerceIn(0L, 2_000L)

        if (isRiskyVisualTargetLabel(fromTarget) || isRiskyVisualTargetLabel(toTarget)) {
            return ToolExecutionOutput(false, "Stopped drag-and-drop because a target looks like a sensitive financial/delete action.")
        }

        prepareScreenForPilot()

        // Mode 1: Continuous multi-waypoint path drag
        if (pathPointsJson.isNotEmpty()) {
            val points = GestureMath.parsePathPointsJson(pathPointsJson)
            if (points.size < 2) {
                return ToolExecutionOutput(false, "Invalid path_points_json: expected at least 2 [x, y] waypoints.")
            }
            val (ok, msg) = service.performPathGesture(
                points = points.map { it.x to it.y },
                durationMs = durationMs,
                holdBeforeDragMs = holdBeforeMs
            )
            val suffix = if (ok) captureUpdatedScreenSuffix(service, waitMs = 600L) else ""
            return ToolExecutionOutput(ok, msg + suffix)
        }

        var startX = optNullableFloat(args, "start_x")
        var startY = optNullableFloat(args, "start_y")
        var endX = optNullableFloat(args, "end_x")
        var endY = optNullableFloat(args, "end_y")
        var fromLabel = fromTarget
        var toLabel = toTarget

        val needVisionFrom = fromTarget.isNotEmpty() && (startX == null || startY == null)
        val needVisionTo = toTarget.isNotEmpty() && (endX == null || endY == null)

        if (needVisionFrom || needVisionTo) {
            val settings = settingsProvider()
            if (settings.geminiApiKey.isBlank()) {
                return ToolExecutionOutput(false, "Gemini API key is required for visual drag-and-drop targeting.")
            }
            delay(120L)

            if (needVisionFrom && needVisionTo) {
                val (jpeg, capMsg) = service.captureScreenJpeg(maxDimension = 1280, quality = 85)
                if (jpeg == null || jpeg.isEmpty()) {
                    return ToolExecutionOutput(false, capMsg)
                }
                val client = createVisionClient(settings)
                val prompt = """
                    Locate TWO UI targets on this smartphone screenshot for a drag-and-drop gesture:
                    - FROM (item to grab): "$fromTarget"
                    - TO (drop destination): "$toTarget"
                    Return ONLY a single compact JSON object with NO markdown fences:
                    {"from":{"found":true,"box_2d":[100,100,180,220],"x_norm":160,"y_norm":140,"label":"short name","is_sensitive":false},"to":{"found":true,"box_2d":[500,400,620,600],"x_norm":500,"y_norm":560,"label":"short name","is_sensitive":false}}
                    Rules:
                    - box_2d is [ymin, xmin, ymax, xmax] normalized from 0 to 1000.
                    - x_norm / y_norm are the exact center (0..1000) of each target.
                    - Set is_sensitive=true if either target is a payment, purchase, money transfer, password, or permanent delete/uninstall control.
                    - If a target is not visible, set its "found": false and provide "reason".
                """.trimIndent()
                val raw = client.analyzeImage(
                    jpegBytes = jpeg,
                    prompt = prompt,
                    systemInstruction = "You are a pixel-accurate mobile UI bounding-box locator. Return strictly valid JSON only."
                )
                val (fromBox, toBox) = parseDualVisualBoxes(raw)
                if (fromBox == null || !fromBox.found) {
                    val reason = fromBox?.reason?.ifBlank { "not visible" } ?: "unparseable Vision response"
                    return ToolExecutionOutput(false, "Could not locate drag source '$fromTarget' on screen ($reason).")
                }
                if (toBox == null || !toBox.found) {
                    val reason = toBox?.reason?.ifBlank { "not visible" } ?: "unparseable Vision response"
                    return ToolExecutionOutput(false, "Could not locate drop target '$toTarget' on screen ($reason).")
                }
                fromLabel = fromBox.label.ifBlank { fromTarget }
                toLabel = toBox.label.ifBlank { toTarget }
                if (fromBox.isSensitive || toBox.isSensitive ||
                    isRiskyVisualTargetLabel(fromLabel) || isRiskyVisualTargetLabel(toLabel)
                ) {
                    return ToolExecutionOutput(
                        false,
                        "Stopped drag-and-drop ('$fromLabel' -> '$toLabel') because it looks like a sensitive financial/delete action."
                    )
                }
                startX = fromBox.xNorm01
                startY = fromBox.yNorm01
                endX = toBox.xNorm01
                endY = toBox.yNorm01
            } else if (needVisionFrom) {
                val (fromBox, err) = locateSingleVisualTarget(service, settings, fromTarget)
                if (fromBox == null) return ToolExecutionOutput(false, err)
                fromLabel = fromBox.label.ifBlank { fromTarget }
                if (fromBox.isSensitive || isRiskyVisualTargetLabel(fromLabel)) {
                    return ToolExecutionOutput(false, "Stopped before dragging '$fromLabel' because it looks like a sensitive financial/delete action.")
                }
                startX = fromBox.xNorm01
                startY = fromBox.yNorm01
            } else {
                val (toBox, err) = locateSingleVisualTarget(service, settings, toTarget)
                if (toBox == null) return ToolExecutionOutput(false, err)
                toLabel = toBox.label.ifBlank { toTarget }
                if (toBox.isSensitive || isRiskyVisualTargetLabel(toLabel)) {
                    return ToolExecutionOutput(false, "Stopped before dropping onto '$toLabel' because it looks like a sensitive financial/delete action.")
                }
                endX = toBox.xNorm01
                endY = toBox.yNorm01
            }
        }

        val resolvedStartX = startX
            ?: return ToolExecutionOutput(false, "Missing drag start point. Provide 'from_target' or 'start_x'/'start_y'.")
        val resolvedStartY = startY
            ?: return ToolExecutionOutput(false, "Missing drag start point. Provide 'from_target' or 'start_x'/'start_y'.")

        val resolvedEndX: Float
        val resolvedEndY: Float
        if (endX != null && endY != null) {
            resolvedEndX = endX
            resolvedEndY = endY
        } else if (direction.isNotEmpty()) {
            val dirNorm = direction.lowercase().replace('-', '_').replace(' ', '_')
            if (dirNorm !in SUPPORTED_DIRECTIONS) {
                return ToolExecutionOutput(false, "Invalid relative drag direction '$direction'. Use ${SUPPORTED_DIRECTIONS.joinToString(", ")}.")
            }
            val distNorm = GestureMath.resolveRelativeDistance(distance)
            val dest = GestureMath.computeRelativeEnd(resolvedStartX, resolvedStartY, dirNorm, distNorm)
            resolvedEndX = dest.x
            resolvedEndY = dest.y
        } else {
            return ToolExecutionOutput(false, "Missing drag destination. Provide 'to_target', 'end_x'/'end_y', or 'direction'.")
        }

        val (ok, msg) = service.dragScreen(
            startX = resolvedStartX,
            startY = resolvedStartY,
            endX = resolvedEndX,
            endY = resolvedEndY,
            durationMs = durationMs,
            holdBeforeDragMs = holdBeforeMs,
            holdAfterDragMs = holdAfterMs
        )
        val targetNote = buildString {
            if (fromLabel.isNotEmpty()) append(" From: '$fromLabel'.")
            if (toLabel.isNotEmpty()) append(" To: '$toLabel'.")
        }
        val suffix = if (ok) captureUpdatedScreenSuffix(service, waitMs = 600L) else ""
        return ToolExecutionOutput(ok, "$msg$targetNote$suffix")
    }

    companion object {
        val SUPPORTED_DIRECTIONS: List<String> = listOf(
            "up", "down", "left", "right", "up_left", "up_right", "down_left", "down_right"
        )

        /**
         * Parses a single Vision JSON payload containing both `"from"` and `"to"` bounding boxes.
         */
        fun parseDualVisualBoxes(
            raw: String
        ): Pair<LocateAndTapTool.ParsedVisualBox?, LocateAndTapTool.ParsedVisualBox?> {
            val match = Regex("\\{.*\\}", RegexOption.DOT_MATCHES_ALL).find(raw) ?: return null to null
            val obj = runCatching { JSONObject(match.value) }.getOrNull() ?: return null to null
            val fromObj = obj.optJSONObject("from") ?: obj.optJSONObject("source")
            val toObj = obj.optJSONObject("to") ?: obj.optJSONObject("destination")
            val fromBox = fromObj?.let { LocateAndTapTool.parseVisualBoxObject(it) }
            val toBox = toObj?.let { LocateAndTapTool.parseVisualBoxObject(it) }
            return fromBox to toBox
        }
    }
}

class TouchGestureTool(
    private val settingsProvider: () -> JarvisSettings,
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {
    override val spec = ToolSpec(
        name = "touch_gesture",
        description = "Perform advanced multi-touch and touchscreen gestures: pinch_out (zoom in), pinch_in (zoom out), rotate, double_tap, double_tap_drag (one-handed zoom), multi_finger_swipe (2-4 fingers), edge_swipe (system edges/control center/bottom bar), fling, hold, or custom path. Optionally pass 'target' to center on a visual element via Gemini Vision. Returns updated CURRENT SCREEN.",
        params = listOf(
            ToolParam("gesture", "string", "Gesture type to execute.", required = true, enumValues = SUPPORTED_GESTURES),
            ToolParam("target", "string", "Optional visual element to center/anchor the gesture on via Gemini Vision.", required = false),
            ToolParam("x_norm", "number", "Optional center/start X coordinate (0.0..1.0 or 0..1000, default 0.5).", required = false),
            ToolParam("y_norm", "number", "Optional center/start Y coordinate (0.0..1.0 or 0..1000, default 0.5).", required = false),
            ToolParam("end_x", "number", "Optional end X coordinate for double_tap_drag or multi_finger_swipe.", required = false),
            ToolParam("end_y", "number", "Optional end Y coordinate for double_tap_drag or multi_finger_swipe.", required = false),
            ToolParam("direction", "string", "Direction for fling, multi_finger_swipe, or double_tap_drag.", required = false, enumValues = SUPPORTED_DIRECTIONS),
            ToolParam("edge", "string", "Screen edge for edge_swipe.", required = false, enumValues = SUPPORTED_EDGES),
            ToolParam("scale", "string", "Zoom or swipe magnitude: small, medium (default), large, or numeric fraction.", required = false),
            ToolParam("degrees", "number", "Rotation angle in degrees for rotate (+ clockwise, - counter-clockwise, default 90).", required = false),
            ToolParam("fingers", "integer", "Number of fingers for multi_finger_swipe (2, 3, or 4; default 2).", required = false),
            ToolParam("duration_ms", "integer", "Custom gesture duration in milliseconds.", required = false),
            ToolParam("path_points_json", "string", "JSON array [[x1,y1],[x2,y2],...] (0..1 or 0..1000) for path gesture.", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val gesture = args.optString("gesture", "").trim().lowercase().replace('-', '_')
        if (gesture !in SUPPORTED_GESTURES) {
            return ToolExecutionOutput(false, "Invalid gesture '$gesture'. Use one of: ${SUPPORTED_GESTURES.joinToString(", ")}.")
        }
        val service = JarvisAccessibilityService.instance
            ?: return ToolExecutionOutput(false, "J.A.R.V.I.S. Phone Pilot (Accessibility Service) is offline. Enable it in Jarvis permissions.")

        val fgPkg = service.resolveLiveForegroundPackage()
        if (ScreenTreeSerializer.isSensitivePackage(fgPkg)) {
            return ToolExecutionOutput(false, "Touch gesture blocked on protected financial/password app ($fgPkg) under the Stark Security Shield.")
        }

        val target = args.optString("target", "").trim()
        if (isRiskyVisualTargetLabel(target)) {
            return ToolExecutionOutput(false, "Stopped gesture on '$target' because it looks like a sensitive financial/delete action.")
        }

        prepareScreenForPilot()

        val optX = optNullableFloat(args, "x_norm")
        val optY = optNullableFloat(args, "y_norm")
        val optEndX = optNullableFloat(args, "end_x")
        val optEndY = optNullableFloat(args, "end_y")
        val direction = args.optString("direction", "").trim().lowercase()
        val edgeArg = args.optString("edge", "").trim().lowercase()
        val scale = args.optString("scale", "medium").ifBlank { "medium" }
        val degrees = args.optDouble("degrees", 90.0).toFloat()
        val fingers = args.optInt("fingers", 2).coerceIn(2, 4)
        val durationMs = optNullableLong(args, "duration_ms")?.takeIf { it > 0L }
        val pathPointsJson = args.optString("path_points_json", "").trim()

        var cx = optX ?: 0.5f
        var cy = optY ?: 0.5f
        var anchorX = optX
        var anchorY = optY
        var targetNote = ""

        val gestureUsesAnchor = gesture !in setOf("edge_swipe", "path")
        if (target.isNotEmpty() && gestureUsesAnchor && (optX == null || optY == null)) {
            delay(120L)
            val (box, err) = locateSingleVisualTarget(service, settingsProvider(), target)
            if (box == null) {
                return ToolExecutionOutput(false, err)
            }
            val label = box.label.ifBlank { target }
            if (box.isSensitive || isRiskyVisualTargetLabel(label)) {
                return ToolExecutionOutput(false, "Stopped before gesturing on '$label' because it looks like a sensitive financial/delete action.")
            }
            cx = box.xNorm01
            cy = box.yNorm01
            anchorX = box.xNorm01
            anchorY = box.yNorm01
            targetNote = " Target: '$label'."
        }

        val (ok, msg) = when (gesture) {
            "pinch_out" -> service.pinchScreen(
                centerX = cx,
                centerY = cy,
                direction = "out",
                scale = scale,
                durationMs = durationMs ?: 420L
            )

            "pinch_in" -> service.pinchScreen(
                centerX = cx,
                centerY = cy,
                direction = "in",
                scale = scale,
                durationMs = durationMs ?: 420L
            )

            "rotate" -> service.rotateScreen(
                centerX = cx,
                centerY = cy,
                degrees = degrees,
                durationMs = durationMs ?: 520L
            )

            "double_tap" -> service.tapNormalizedCoordinates(
                normX = cx,
                normY = cy,
                longPress = false,
                clicks = 2,
                holdMs = durationMs?.coerceIn(40L, 250L)
            )

            "double_tap_drag" -> {
                val (ex, ey) = if (optEndX != null && optEndY != null) {
                    optEndX to optEndY
                } else {
                    val dragDir = resolveDoubleTapDragDirection(direction)
                    val dest = GestureMath.computeRelativeEnd(cx, cy, dragDir, GestureMath.resolveRelativeDistance(scale))
                    dest.x to dest.y
                }
                service.doubleTapAndDrag(
                    normX = cx,
                    normY = cy,
                    endX = ex,
                    endY = ey,
                    durationMs = durationMs ?: 450L
                )
            }

            "multi_finger_swipe" -> service.multiFingerSwipe(
                direction = direction.ifBlank { "up" },
                fingers = fingers,
                distance = scale,
                durationMs = durationMs ?: 380L,
                startX = anchorX,
                startY = anchorY,
                endX = optEndX,
                endY = optEndY
            )

            "edge_swipe" -> {
                val resolvedEdge = edgeArg.ifBlank { direction }
                if (resolvedEdge.isBlank()) {
                    return ToolExecutionOutput(false, "Missing 'edge' for edge_swipe. Use one of: ${SUPPORTED_EDGES.joinToString(", ")}.")
                }
                service.edgeSwipe(resolvedEdge, durationMs = durationMs ?: 280L)
            }

            "fling" -> service.scrollScreen(
                direction = direction.ifBlank { "down" },
                distance = if (args.has("scale") && scale.isNotBlank()) scale else "large",
                speed = "fling",
                count = 1,
                anchorX = anchorX,
                anchorY = anchorY
            )

            "hold" -> service.tapNormalizedCoordinates(
                normX = cx,
                normY = cy,
                longPress = true,
                clicks = 1,
                holdMs = (durationMs ?: 800L).coerceIn(150L, 5_000L)
            )

            "path" -> {
                val points = GestureMath.parsePathPointsJson(pathPointsJson)
                if (points.size < 2) {
                    return ToolExecutionOutput(false, "Gesture 'path' requires path_points_json with at least 2 [x, y] waypoints.")
                }
                service.performPathGesture(
                    points = points.map { it.x to it.y },
                    durationMs = durationMs ?: 600L
                )
            }

            else -> false to "Unsupported gesture '$gesture'."
        }

        val suffix = if (ok) captureUpdatedScreenSuffix(service, waitMs = 550L) else ""
        return ToolExecutionOutput(ok, "$msg$targetNote$suffix")
    }

    companion object {
        val SUPPORTED_GESTURES: List<String> = listOf(
            "pinch_out", "pinch_in", "rotate", "double_tap", "double_tap_drag",
            "multi_finger_swipe", "edge_swipe", "fling", "hold", "path"
        )

        val SUPPORTED_DIRECTIONS: List<String> = listOf("up", "down", "left", "right", "in", "out")

        val SUPPORTED_EDGES: List<String> = listOf(
            "left", "right", "top", "top_left", "top_right", "bottom", "bottom_bar_left", "bottom_bar_right"
        )

        /**
         * Maps one-handed double-tap-and-drag zoom directions:
         * `"in"` -> drag `"down"` (zoom in on Maps/Chrome/Photos),
         * `"out"` -> drag `"up"` (zoom out), otherwise keeps explicit cardinal direction.
         */
        fun resolveDoubleTapDragDirection(direction: String?): String = when (direction?.trim()?.lowercase().orEmpty()) {
            "", "in", "down", "zoom_in" -> "down"
            "out", "up", "zoom_out" -> "up"
            "left" -> "left"
            "right" -> "right"
            else -> "down"
        }
    }
}

class GlobalActionTool(
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {
    override val spec = ToolSpec(
        name = "global_action",
        description = "Perform an Android global navigation or system hardware action (home, back, recents, notifications, quick_settings, lock_screen, screenshot, power_dialog, split_screen, all_apps, dismiss_notifications).",
        params = listOf(
            ToolParam(
                "action",
                "string",
                "Global system action name.",
                required = true,
                enumValues = listOf(
                    "home", "back", "recents", "notifications", "quick_settings",
                    "lock_screen", "screenshot", "power_dialog",
                    "split_screen", "all_apps", "dismiss_notifications"
                )
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val service = JarvisAccessibilityService.instance
            ?: return ToolExecutionOutput(false, "Accessibility Service is offline. Enable Phone Pilot in Jarvis permissions.")
        prepareScreenForPilot()
        val action = args.optString("action", "home")
        val (ok, msg) = service.performGlobalActionByName(action)
        return ToolExecutionOutput(ok, msg)
    }
}

class WaitBrieflyTool : JarvisTool {
    override val spec = ToolSpec(
        name = "wait_briefly",
        description = "Pause briefly (250-3000ms) only if waiting for a slow network load.",
        params = listOf(
            ToolParam("milliseconds", "integer", "Duration to wait in milliseconds (default 900).", required = false)
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val ms = args.optLong("milliseconds", 900L).coerceIn(250L, 3000L)
        delay(ms)
        return ToolExecutionOutput(true, "Waited ${ms}ms.")
    }
}
