package com.jarvis.assistant.tools

import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.assist.VisualOverlayItem
import com.jarvis.assistant.assist.VisualOverlayParser
import com.jarvis.assistant.assist.VisualPreset
import com.jarvis.assistant.services.JarvisAccessibilityService
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class ShowVisualOverlayTool(
    private val visualOverlayManager: JarvisVisualOverlayManager,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val prepareScreenForPilot: suspend () -> Unit = {}
) : JarvisTool {

    override val spec = ToolSpec(
        name = "show_visual_overlay",
        description = "Project an instant, click-through Stark holographic visual overlay over any app on screen using one of 7 fast presets: floating HUD cards ('timeline', 'bullet_points', 'steps', 'stats') or pass-through over-app screen annotations ('highlight', 'circle', 'callout') with automatic Gemini Vision 'target' grounding or direct 0..1000 x/y coordinates.",
        params = listOf(
            ToolParam(
                name = "preset",
                type = "string",
                description = "Visual preset: 'timeline', 'bullet_points', 'steps', 'stats' (floating HUD cards) or 'highlight', 'circle', 'callout' (over-app screen annotations).",
                required = true,
                enumValues = listOf("timeline", "bullet_points", "highlight", "circle", "callout", "steps", "stats")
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
                description = "Hologram accent color: 'theme' (default, follows active Amber/Frost/Mono HUD finish), 'amber', 'cyan', 'emerald', 'red', or 'white'.",
                required = false,
                enumValues = listOf("theme", "amber", "cyan", "emerald", "red", "white")
            ),
            ToolParam(
                name = "duration_sec",
                type = "number",
                description = "Auto-dismiss timer in seconds (defaults to 18s for HUD cards, 10s for screen annotations; 0 stays until dismissed; max 180s).",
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
                "Invalid preset '$rawPreset'. Use one of: timeline, bullet_points, highlight, circle, callout, steps, stats."
            )

        var title = args.optString("title", "").trim()
        val subtitle = args.optString("subtitle", "").trim()
        val itemsRaw = extractItemsRaw(args)
        val entries = VisualOverlayParser.parseItems(itemsRaw, preset)
        val target = args.optString("target", "").trim()
        val position = VisualOverlayParser.normalizePosition(args.optString("position", "top_right"))
        val accentColor = VisualOverlayParser.normalizeAccentColor(args.optString("accent_color", "theme"))
        val replace = args.optBoolean("replace", true)
        val durationSec = (optNullableDouble(args, "duration_sec")?.toFloat() ?: preset.defaultDurationSec)
            .coerceIn(JarvisVisualOverlayManager.MIN_DURATION_SEC, JarvisVisualOverlayManager.MAX_DURATION_SEC)

        val xArg = optNullableDouble(args, "x")
        val yArg = optNullableDouble(args, "y")
        val wArg = optNullableDouble(args, "width")
        val hArg = optNullableDouble(args, "height")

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

    private fun extractItemsRaw(args: JSONObject): String {
        val raw = when {
            args.has("items_json") && !args.isNull("items_json") -> args.opt("items_json")
            args.has("items") && !args.isNull("items") -> args.opt("items")
            else -> null
        }
        return when (raw) {
            null, JSONObject.NULL -> ""
            is JSONArray -> raw.toString()
            is JSONObject -> raw.toString()
            is String -> raw
            else -> raw.toString()
        }
    }

    private fun optNullableDouble(args: JSONObject, key: String): Double? {
        if (!args.has(key) || args.isNull(key)) return null
        val raw = args.opt(key) ?: return null
        val d = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        } ?: return null
        return if (d.isNaN() || d.isInfinite()) null else d
    }

    private fun normalizeCoord01(v: Double): Float =
        (if (v > 1.0) v / 1000.0 else v).toFloat()
}

class DismissVisualOverlayTool(
    private val visualOverlayManager: JarvisVisualOverlayManager
) : JarvisTool {

    override val spec = ToolSpec(
        name = "dismiss_visual_overlay",
        description = "Immediately dismiss a specific active visual overlay by overlay_id, or clear all active visual overlays when overlay_id is omitted.",
        params = listOf(
            ToolParam(
                name = "overlay_id",
                type = "string",
                description = "Optional overlay_id returned by show_visual_overlay. Omit or leave empty to clear all active visual overlays.",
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
