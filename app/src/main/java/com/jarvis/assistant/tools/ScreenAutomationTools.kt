package com.jarvis.assistant.tools

import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.services.JarvisAccessibilityService
import com.jarvis.assistant.services.ScreenTreeSerializer
import kotlinx.coroutines.delay
import org.json.JSONObject

private val RISKY_VISUAL_TAP_KEYWORDS = listOf(
    "buy now", "place order", "pay now", "confirm purchase", "checkout",
    "delete permanently", "uninstall", "factory reset", "format",
    "jetzt kaufen", "zahlungspflichtig", "endgültig löschen", "überweisen"
)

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
        description = "Visually locates ANY button, search bar, video thumbnail, icon, link, or input box on the current phone screen using Gemini 4 Vision bounding-box grounding, taps it precisely, and can optionally type text and submit in one atomic step! Prefer this whenever tapping visual icons, search bars, videos, or web pages.",
        params = listOf(
            ToolParam("target", "string", "Clear description of what to tap (e.g. 'the search bar', 'the first YouTube video', 'Send icon', 'Play button').", required = true),
            ToolParam("type_text", "string", "Optional text to type immediately after tapping (for search bars & text inputs).", required = false),
            ToolParam("submit", "boolean", "If true and type_text is provided, submits/searches right after typing.", required = false),
            ToolParam("long_press", "boolean", "If true, performs a 700ms long press instead of a normal tap.", required = false)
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

        val settings = settingsProvider()
        if (settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(false, "Gemini API key is required for visual screen tapping.")
        }
        val service = JarvisAccessibilityService.instance
            ?: return ToolExecutionOutput(false, "J.A.R.V.I.S. Phone Pilot (Accessibility Service) is offline. Enable it in Jarvis permissions.")

        prepareScreenForPilot()
        delay(120L)

        val (jpeg, capMsg) = service.captureScreenJpeg(maxDimension = 1280, quality = 85)
        if (jpeg == null || jpeg.isEmpty()) {
            return ToolExecutionOutput(false, capMsg)
        }

        val curModel = settings.geminiModel.lowercase()
        val visionModel = if (curModel.contains("flash-lite")) GeminiModel.HYDROGEN.apiId else settings.geminiModel
        val visionThinking = if (curModel.contains("flash-lite")) ThinkingLevel.LOW.apiValue else settings.thinkingLevel
        val client = GeminiLlmClient(apiKey = settings.geminiApiKey, model = visionModel, thinkingLevel = visionThinking)

        val prompt = """
            Locate the exact UI element on this smartphone screenshot: "$target".
            Return ONLY a single compact JSON object with NO markdown fences:
            {"found": true, "box_2d": [120, 100, 180, 900], "x_norm": 500, "y_norm": 150, "label": "short name", "is_sensitive": false}
            Rules:
            - box_2d is [ymin, xmin, ymax, xmax] normalized from 0 to 1000 (tight bounding box around the tappable target).
            - x_norm / y_norm are the exact center (0..1000) of box_2d.
            - Set is_sensitive=true if the target is a payment, purchase, money transfer, password, or permanent delete button.
            - If the element is not visible on screen, return {"found": false, "reason": "why"}.
        """.trimIndent()

        val raw = client.analyzeImage(
            jpegBytes = jpeg,
            prompt = prompt,
            systemInstruction = "You are a pixel-accurate mobile UI bounding-box locator. Return strictly valid JSON only."
        )

        val parsed = parseVisualBox(raw)
            ?: return ToolExecutionOutput(false, "Could not parse visual coordinates from Vision response: ${raw.take(160)}")
        if (!parsed.found) {
            return ToolExecutionOutput(false, "Could not see '$target' on screen (${parsed.reason.ifBlank { "not visible" }}).")
        }
        val label = parsed.label.ifBlank { target }
        if (parsed.isSensitive || RISKY_VISUAL_TAP_KEYWORDS.any { label.lowercase().contains(it) }) {
            return ToolExecutionOutput(false, "Stopped before tapping '$label' because it looks like a sensitive financial/delete action.")
        }

        val (ok, tapMsg) = service.tapNormalizedCoordinates(parsed.xNorm01, parsed.yNorm01, longPress = longPress)
        if (!ok) {
            return ToolExecutionOutput(false, tapMsg)
        }

        var typedNote = ""
        if (textToType.isNotEmpty()) {
            delay(260L)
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
        description = "Tap or long-press normalized screen coordinates (0.0 to 1.0 along width and height). Returns updated CURRENT SCREEN.",
        params = listOf(
            ToolParam("x_norm", "number", "Horizontal coordinate from 0.0 (left) to 1.0 (right).", required = true),
            ToolParam("y_norm", "number", "Vertical coordinate from 0.0 (top) to 1.0 (bottom).", required = true),
            ToolParam("long_press", "boolean", "If true, performs a 700ms long press.", required = false)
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
        val (ok, msg) = service.tapNormalizedCoordinates(x, y, longPress)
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
        description = "Scroll or swipe the current screen in the specified direction. Returns updated CURRENT SCREEN.",
        params = listOf(
            ToolParam("direction", "string", "Direction to move viewport content.", required = true, enumValues = listOf("down", "up", "left", "right"))
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val service = JarvisAccessibilityService.instance
            ?: return ToolExecutionOutput(false, "Accessibility Service is offline.")
        prepareScreenForPilot()
        val dir = args.optString("direction", "down")
        val (ok, msg) = service.scrollScreen(dir)
        val suffix = if (ok) captureUpdatedScreenSuffix(service, waitMs = 500L) else ""
        return ToolExecutionOutput(ok, msg + suffix)
    }
}

class GlobalActionTool(
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {
    override val spec = ToolSpec(
        name = "global_action",
        description = "Perform an Android global navigation or system hardware action (home, back, recents, notifications, quick_settings, lock_screen, screenshot, power_dialog).",
        params = listOf(
            ToolParam(
                "action",
                "string",
                "Global system action name.",
                required = true,
                enumValues = listOf("home", "back", "recents", "notifications", "quick_settings", "lock_screen", "screenshot", "power_dialog")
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
