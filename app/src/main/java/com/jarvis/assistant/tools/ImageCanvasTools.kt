package com.jarvis.assistant.tools

import android.content.Context
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.ModelRouteDecision
import com.jarvis.assistant.agent.ModelRouter
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.TaskKind
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.assist.DrawBrush
import com.jarvis.assistant.assist.ImageCanvasEngine
import com.jarvis.assistant.assist.ImageCanvasManager
import com.jarvis.assistant.device.CameraPeekHelper
import com.jarvis.assistant.services.JarvisAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

internal fun parseRegionBoxArg(args: JSONObject, key: String = "region_box"): DoubleArray? {
    if (!args.has(key) || args.isNull(key)) return null
    val raw = args.opt(key) ?: return null
    val arr: JSONArray? = when (raw) {
        is JSONArray -> raw
        is String -> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) null
            else if (trimmed.startsWith("[")) {
                runCatching { JSONArray(trimmed) }.getOrNull()
            } else {
                val parts = trimmed.split(',', ' ').mapNotNull { it.trim().toDoubleOrNull() }
                if (parts.size >= 4) JSONArray().apply { parts.take(4).forEach { put(it) } } else null
            }
        }
        else -> null
    }
    if (arr == null || arr.length() < 4) return null
    val out = DoubleArray(4) { arr.optDouble(it, Double.NaN) }
    return if (out.all { !it.isNaN() && !it.isInfinite() }) out else null
}

/**
 * Tool 1 (v5.9.0): Capture Camera (rear/front) or Live Screen into a Floating Movable & Resizable Image Canvas Window.
 */
class CaptureImageWindowTool(
    private val context: Context?,
    private val imageCanvasManager: ImageCanvasManager,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val cameraCaptureOverride: (suspend (lens: String) -> Pair<ByteArray?, String>)? = null,
    private val screenCaptureOverride: (suspend () -> Pair<ByteArray?, String>)? = null,
    private val visionAnalyzeOverride: (suspend (jpeg: ByteArray, prompt: String) -> String)? = null
) : JarvisTool {

    override val spec = ToolSpec(
        name = "capture_image_window",
        description = "Capture a photo from the rear or front camera OR capture the live phone screen (hiding any existing canvas window so it never captures itself) and display it in a small system-wide floating movable & resizable Image Canvas window on top of any app. Supports optional initial crop ('region_box' in 0..1000 [x1,y1,x2,y2]) and optional immediate Gemini Vision analysis ('analyze_prompt').",
        params = listOf(
            ToolParam(
                name = "source",
                type = "string",
                description = "Capture source: 'camera' (rear or front camera) or 'screen' (live phone screen).",
                required = true,
                enumValues = listOf("camera", "screen")
            ),
            ToolParam(
                name = "camera",
                type = "string",
                description = "Camera lens when source='camera': 'back' (default rear camera) or 'front' (selfie camera).",
                required = false,
                enumValues = listOf("back", "front")
            ),
            ToolParam(
                name = "region_box",
                type = "string",
                description = "Optional initial crop rectangle as JSON array '[x1,y1,x2,y2]' in 0..1000 normalized coordinates.",
                required = false
            ),
            ToolParam(
                name = "title",
                type = "string",
                description = "Optional short header title displayed in the floating image window.",
                required = false
            ),
            ToolParam(
                name = "position",
                type = "string",
                description = "Initial screen anchor position (default 'top_right').",
                required = false,
                enumValues = listOf("top_right", "top_left", "top_center", "bottom_right", "bottom_left", "bottom_center", "center")
            ),
            ToolParam(
                name = "width",
                type = "number",
                description = "Optional initial floating window width in dp (210..560, default ~286).",
                required = false
            ),
            ToolParam(
                name = "height",
                type = "number",
                description = "Optional initial floating window height in dp (190..720; omit to auto-fit image aspect ratio).",
                required = false
            ),
            ToolParam(
                name = "window_id",
                type = "string",
                description = "Optional explicit window identifier.",
                required = false
            ),
            ToolParam(
                name = "analyze_prompt",
                type = "string",
                description = "Optional question to immediately analyze the captured image with Gemini 4 Vision and include the visual answer.",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val sourceRaw = args.optString("source", "").trim().lowercase()
        val source = when (sourceRaw) {
            "screen", "screenshot", "display" -> "screen"
            "camera", "cam", "photo" -> "camera"
            else -> return ToolExecutionOutput(
                false,
                "Invalid or missing 'source'. Specify 'camera' or 'screen' for capture_image_window."
            )
        }
        val cameraLens = CameraPeekHelper.normalizeLens(args.optString("camera", "back"))
        val regionBox = parseRegionBoxArg(args, "region_box")
        val title = args.optString("title", "").trim()
        val position = args.optString("position", "top_right").trim().ifBlank { "top_right" }
        val widthDp = optVisualDouble(args, "width")?.roundToInt()
        val heightDp = optVisualDouble(args, "height")?.roundToInt()
        val windowId = args.optString("window_id", "").trim().takeIf { it.isNotBlank() }
        val analyzePrompt = args.optString("analyze_prompt", "").trim()

        val (capturedBytes, captureMsg) = if (source == "screen") {
            prepareScreenForPilot()
            delay(120L)
            imageCanvasManager.withTemporarilyHidden {
                if (screenCaptureOverride != null) {
                    screenCaptureOverride.invoke()
                } else {
                    val a11y = JarvisAccessibilityService.instance
                    if (a11y == null) {
                        null to "J.A.R.V.I.S. Phone Pilot (Accessibility Service) is offline. Enable it in Jarvis permissions to capture the live screen."
                    } else {
                        a11y.captureScreenJpeg(maxDimension = 1280, quality = 86)
                    }
                }
            }
        } else {
            if (cameraCaptureOverride != null) {
                cameraCaptureOverride.invoke(cameraLens)
            } else if (context == null) {
                null to "Camera context is unavailable."
            } else {
                CameraPeekHelper.captureCameraJpeg(context, lens = cameraLens, maxDimension = 1280)
            }
        }

        if (capturedBytes == null || capturedBytes.isEmpty()) {
            return ToolExecutionOutput(false, captureMsg)
        }

        val openRes = imageCanvasManager.openImage(
            imageBytes = capturedBytes,
            source = source,
            cameraLens = cameraLens,
            title = title,
            position = position,
            widthDp = widthDp,
            heightDp = heightDp,
            windowId = windowId,
            initialCropBox = regionBox,
            initialCropYMinFirst = false
        )
        if (!openRes.ok || openRes.snapshot == null) {
            return ToolExecutionOutput(false, openRes.message)
        }

        val snap = openRes.snapshot
        var analysisText = ""
        if (analyzePrompt.isNotBlank()) {
            analysisText = runVisionAnalysis(snap.currentBytes, analyzePrompt)
        }

        val hostAttached = imageCanvasManager.isHostAttached()
        val hostNote = if (hostAttached) "" else {
            " (Note: enable J.A.R.V.I.S. Accessibility Service or 'Draw over other apps' in Settings to display the floating canvas window.)"
        }
        val lensTag = if (source == "camera") " ($cameraLens camera)" else ""
        val cropNote = if (regionBox != null) " [cropped]" else ""
        val msg = buildString {
            append("Opened floating image canvas '${snap.title}'$lensTag$cropNote (${snap.imageWidth}x${snap.imageHeight}) [window_id=${snap.windowId}].$hostNote")
            if (analysisText.isNotBlank()) {
                append("\nVision analysis: $analysisText")
            }
        }
        val data = JSONObject()
            .put("window_id", snap.windowId)
            .put("title", snap.title)
            .put("source", snap.source)
            .put("camera", snap.cameraLens)
            .put("image_width", snap.imageWidth)
            .put("image_height", snap.imageHeight)
            .put("revision", snap.revision)
            .put("x_px", snap.xPx)
            .put("y_px", snap.yPx)
            .put("width_px", snap.widthPx)
            .put("height_px", snap.heightPx)
            .put("host_attached", hostAttached)
        if (analysisText.isNotBlank()) {
            data.put("analysis", analysisText)
        }
        return ToolExecutionOutput(true, msg, data)
    }

    private suspend fun runVisionAnalysis(imageBytes: ByteArray, prompt: String): String {
        val jpeg = ImageCanvasEngine.encodeJpegForVision(imageBytes) ?: imageBytes
        val override = visionAnalyzeOverride
        if (override != null) {
            return runCatching { override.invoke(jpeg, prompt) }
                .getOrElse { "Vision analysis error: ${it.message}" }
        }
        val settings = settingsProvider()
        if (settings.geminiApiKey.isBlank()) {
            return "(Skipped Vision analysis: Gemini API key not configured.)"
        }
        val sanitized = ModelRouter.sanitizeModel(settings.geminiModel, GeminiModel.HYDROGEN.apiId)
        val visionModel = if (sanitized.contains("flash-lite", ignoreCase = true)) {
            GeminiModel.HYDROGEN.apiId
        } else sanitized
        val client = GeminiLlmClient(apiKey = settings.geminiApiKey, model = visionModel)
        return try {
            client.analyzeImage(jpeg, prompt)
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            "(Vision analysis failed: ${err.message ?: "unknown error"})"
        }
    }
}

/**
 * Tool 2 (v5.9.0): Edit & Draw on the Active Floating Image Canvas Window (`edit_image_window`).
 *
 * Supports BOTH:
 * - Instant deterministic `operations_json` (25+ geometry, color/tone, filter, privacy/focus region,
 *   caption banner, and vector drawing / StaticLayout textbox operations)
 * - Vision-guided `prompt` mode: sends the CURRENT canvas image to Gemini 4 Vision auto-routed via
 *   [ModelRouter] (`responseMimeType="application/json"`, `maxOutputTokens=8192`, `ThinkingLevel.LOW`
 *   unless explicit `frontier`) and applies the generated `0..1000` operations directly onto the canvas!
 */
class EditImageWindowTool(
    private val imageCanvasManager: ImageCanvasManager,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val visionEditGeneratorOverride: (suspend (decision: ModelRouteDecision, jpeg: ByteArray, prompt: String, systemInstruction: String) -> String)? = null
) : JarvisTool {

    override val spec = ToolSpec(
        name = "edit_image_window",
        description = "Edit or draw directly on the active floating Image Canvas window with 20-step Undo/Redo history. Pass 'operations_json' for direct operations (crop, rotate, flip, resize, border, brightness, contrast, saturation, warmth, sharpness, auto_enhance, grayscale, sepia, invert, blur, pixelate, posterize, vignette, sketch, edge_detect, blur_region, pixelate_region, redact_region, spotlight_region, caption, draw: freehand/line/arrow/rect/rounded_rect/circle/ellipse/text/textbox in 0..1000 coords) OR pass natural-language 'prompt' for Vision-guided smart editing/drawing where Gemini 4 Vision inspects the current canvas image and generates exact aligned operations.",
        params = listOf(
            ToolParam(
                name = "operations_json",
                type = "string",
                description = "JSON array of one or more editing/drawing operation objects (e.g. [{\"op\":\"auto_enhance\"},{\"op\":\"crop\",\"aspect\":\"1:1\"},{\"op\":\"blur_region\",\"box\":[200,150,500,320]},{\"op\":\"draw\",\"shape\":\"arrow\",\"x1\":150,\"y1\":200,\"x2\":480,\"y2\":460,\"color\":\"red\"}]).",
                required = false
            ),
            ToolParam(
                name = "prompt",
                type = "string",
                description = "Natural-language Vision-guided edit or drawing instruction applied directly onto the current floating canvas image (e.g. 'blur the license plate and circle the sign in red', 'add a top hat on the person', 'auto enhance and add a bottom caption').",
                required = false
            ),
            ToolParam(
                name = "brush",
                type = "string",
                description = "Default drawing brush when adding strokes: 'marker' (default), 'highlighter', 'pen', or 'neon'.",
                required = false,
                enumValues = listOf("marker", "highlighter", "pen", "neon")
            ),
            ToolParam(
                name = "complexity",
                type = "string",
                description = "Model tier hint for Vision-guided prompt mode: 'auto' (default), 'simple', 'complex', or 'frontier'.",
                required = false,
                enumValues = listOf("auto", "simple", "complex", "frontier")
            ),
            ToolParam(
                name = "window_id",
                type = "string",
                description = "Optional target window_id (defaults to the active floating image canvas).",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val opsRaw = extractVisualArgString(args, "operations_json", "operations", "ops")
        val prompt = args.optString("prompt", "").trim()
        val brush = DrawBrush.fromWire(args.optString("brush", ""), DrawBrush.MARKER)
        val complexity = args.optString("complexity", "auto").trim().ifBlank { "auto" }
        val windowId = args.optString("window_id", "").trim().takeIf { it.isNotBlank() }

        val activeSnap = imageCanvasManager.currentSnapshot()
            ?: return ToolExecutionOutput(false, "No floating image canvas window is open. Call capture_image_window first.")
        if (windowId != null && activeSnap.windowId != windowId) {
            return ToolExecutionOutput(false, "No active image canvas window matched '$windowId'.")
        }

        // Mode A: Direct operations_json
        if (opsRaw.isNotBlank()) {
            val ops = ImageCanvasEngine.parseOperationsJson(opsRaw)
            if (ops.isEmpty()) {
                return ToolExecutionOutput(
                    false,
                    "Could not parse any valid image operations from 'operations_json'."
                )
            }
            val res = imageCanvasManager.applyOperations(ops, defaultBrush = brush, windowId = windowId)
            if (!res.ok || res.snapshot == null) {
                return ToolExecutionOutput(false, res.message)
            }
            val snap = res.snapshot
            val data = JSONObject()
                .put("window_id", snap.windowId)
                .put("revision", snap.revision)
                .put("applied_count", res.appliedOps.size)
                .put("applied_ops", JSONArray(res.appliedOps))
                .put("image_width", snap.imageWidth)
                .put("image_height", snap.imageHeight)
                .put("undo_depth", snap.undoDepth)
                .put("redo_depth", snap.redoDepth)
            return ToolExecutionOutput(true, res.message, data)
        }

        // Mode B: Vision-guided prompt mode on the CURRENT canvas image
        if (prompt.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Provide either 'operations_json' or 'prompt' to edit_image_window."
            )
        }

        val settings = settingsProvider()
        if (visionEditGeneratorOverride == null && settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Gemini API key is required for Vision-guided prompt editing (or pass direct 'operations_json')."
            )
        }

        val currentJpeg = ImageCanvasEngine.encodeJpegForVision(activeSnap.currentBytes)
            ?: activeSnap.currentBytes

        val decision = ModelRouter.route(
            text = prompt,
            settings = settings,
            taskKind = TaskKind.DRAW,
            requestedComplexity = complexity
        )
        // Always use LOW thinking for structured JSON op generation unless user explicitly requested frontier
        val editThinking = if (complexity.equals("frontier", ignoreCase = true)) {
            ThinkingLevel.MEDIUM.apiValue
        } else {
            ThinkingLevel.LOW.apiValue
        }

        val systemInstruction = """
            You are J.A.R.V.I.S. Vision Image Canvas Editor.
            Inspect the attached image carefully and output ONLY a single-line compact JSON array of 1 to 24 editing/drawing operation objects (NO prose, NO markdown fences, NO newlines).
            All coordinates are normalized 0..1000 (x: 0 left -> 1000 right, y: 0 top -> 1000 bottom).
            Supported operations:
            - Geometry: {"op":"crop","box":[x1,y1,x2,y2]} or {"op":"crop","aspect":"1:1|16:9|4:3|9:16"}, {"op":"rotate","degrees":90}, {"op":"flip","direction":"horizontal|vertical"}, {"op":"resize","width":800,"height":600} or {"op":"resize","scale":0.5}, {"op":"border","width":16,"color":"#F0B44C"}
            - Color & Tone: {"op":"brightness","amount":-1..1}, {"op":"contrast","factor":0.2..2.5}, {"op":"saturation","factor":0..2.5}, {"op":"warmth","amount":-1..1}, {"op":"sharpness","amount":0..2}, {"op":"auto_enhance"}
            - Filters: {"op":"grayscale"}, {"op":"sepia"}, {"op":"invert"}, {"op":"blur","radius":10}, {"op":"pixelate","block_size":16}, {"op":"posterize","levels":5}, {"op":"vignette","strength":0.55}, {"op":"sketch"}, {"op":"edge_detect"}
            - Privacy & Focus Regions (box=[x1,y1,x2,y2] in 0..1000): {"op":"blur_region","box":[x1,y1,x2,y2],"radius":18}, {"op":"pixelate_region","box":[x1,y1,x2,y2],"block_size":14}, {"op":"redact_region","box":[x1,y1,x2,y2],"color":"#080B12","label":"optional"}, {"op":"spotlight_region","box":[x1,y1,x2,y2],"opacity":0.62,"color":"amber","shape":"rect|oval"}
            - Caption: {"op":"caption","text":"...","position":"bottom|top"}
            - Drawing (op="draw", brush="marker|highlighter|pen|neon", color="amber|red|cyan|emerald|yellow|pink|blue|navy|white|black|#RRGGBB"):
              * {"op":"draw","shape":"freehand","points":[[x,y],...],"smooth":true,"closed":false,"fill":false,"color":"...","stroke_width":7,"brush":"..."} (keep <= 14 points per smooth curve)
              * {"op":"draw","shape":"line|arrow","x1":...,"y1":...,"x2":...,"y2":...,"curve":0.15,"label":"optional","color":"...","stroke_width":6}
              * {"op":"draw","shape":"rect|rounded_rect","box":[x1,y1,x2,y2],"fill":false,"color":"...","stroke_width":6}
              * {"op":"draw","shape":"circle|ellipse","x":cx,"y":cy,"rx":rx,"ry":ry,"fill":false,"color":"...","stroke_width":6}
              * {"op":"draw","shape":"text","text":"...","x":...,"y":...,"badge":true,"font_size":24,"color":"..."}
              * {"op":"draw","shape":"textbox","text":"Multi-line text","title":"optional","x":...,"y":...,"width":400,"box_style":"glass|paper|sticky|transparent|outline","color":"...","font_size":20}
        """.trimIndent()

        val userTask = buildString {
            appendLine("Edit request: $prompt")
            appendLine("Preferred default brush: ${brush.wireName}")
            appendLine("Current image resolution: ${activeSnap.imageWidth}x${activeSnap.imageHeight}.")
            appendLine("Align all region boxes, circles, arrows, sketches, and text boxes accurately to the real objects/text in the attached image. Output ONLY a compact JSON array of operations.")
        }

        val rawResponse = try {
            if (visionEditGeneratorOverride != null) {
                visionEditGeneratorOverride.invoke(decision, currentJpeg, userTask, systemInstruction)
            } else {
                val client = GeminiLlmClient(
                    apiKey = settings.geminiApiKey,
                    model = decision.model,
                    thinkingLevel = editThinking
                )
                client.deepThink(
                    task = userTask,
                    imagesJpeg = listOf("Current floating image canvas" to currentJpeg),
                    systemInstruction = systemInstruction,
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
                "Vision Image Editor (${decision.model}) failed: ${err.message ?: "unknown error"}"
            )
        }

        val ops = ImageCanvasEngine.parseOperationsJson(rawResponse)
        if (ops.isEmpty()) {
            return ToolExecutionOutput(
                false,
                "Vision Image Editor (${decision.model}) did not return valid operations: ${rawResponse.take(160)}"
            )
        }

        val res = imageCanvasManager.applyOperations(ops, defaultBrush = brush, windowId = windowId)
        if (!res.ok || res.snapshot == null) {
            return ToolExecutionOutput(false, res.message)
        }
        val snap = res.snapshot
        val msg = "Applied ${res.appliedOps.size} Vision-guided edit${if (res.appliedOps.size == 1) "" else "s"} (${res.appliedOps.distinct().joinToString(", ")}) via ${decision.model} [rev=${snap.revision}, ${snap.imageWidth}x${snap.imageHeight}]."
        val data = JSONObject()
            .put("window_id", snap.windowId)
            .put("revision", snap.revision)
            .put("applied_count", res.appliedOps.size)
            .put("applied_ops", JSONArray(res.appliedOps))
            .put("model_used", decision.model)
            .put("tier", decision.tier.name.lowercase())
            .put("thinking_level", editThinking)
            .put("image_width", snap.imageWidth)
            .put("image_height", snap.imageHeight)
            .put("undo_depth", snap.undoDepth)
            .put("redo_depth", snap.redoDepth)
        return ToolExecutionOutput(true, msg, data)
    }
}

/**
 * Tool 3 (v5.9.0): Control the Active Floating Image Canvas Window (`control_image_window`).
 *
 * Actions: `move`, `resize`, `undo`, `redo`, `reset`, `save`, `inspect`, `close`, `close_all`
 * (plus `minimize` / `expand` convenience aliases).
 */
class ControlImageWindowTool(
    private val context: Context?,
    private val imageCanvasManager: ImageCanvasManager,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val visionAnalyzeOverride: (suspend (jpeg: ByteArray, question: String) -> String)? = null
) : JarvisTool {

    override val spec = ToolSpec(
        name = "control_image_window",
        description = "Control the floating Image Canvas window: move it to a screen position or (x,y), resize it by preset ('small'|'medium'|'large'|'wide'|'tall') or width/height in dp, undo/redo edits, reset to the original capture, save a PNG to the device Gallery (Pictures/JARVIS), inspect the current edited image with Gemini 4 Vision, or close the window.",
        params = listOf(
            ToolParam(
                name = "action",
                type = "string",
                description = "Control action to perform on the floating image canvas window.",
                required = true,
                enumValues = listOf("move", "resize", "undo", "redo", "reset", "save", "inspect", "close", "close_all")
            ),
            ToolParam(
                name = "window_id",
                type = "string",
                description = "Optional target window_id (defaults to the active image canvas).",
                required = false
            ),
            ToolParam(
                name = "position",
                type = "string",
                description = "Screen anchor for action='move' (e.g. 'top_left', 'top_right', 'bottom_left', 'bottom_right', 'center').",
                required = false,
                enumValues = listOf("top_right", "top_left", "top_center", "bottom_right", "bottom_left", "bottom_center", "center")
            ),
            ToolParam(
                name = "size",
                type = "string",
                description = "Size preset for action='resize': 'small', 'medium', 'large', 'wide', 'tall', or 'max'.",
                required = false,
                enumValues = listOf("small", "medium", "large", "wide", "tall", "max")
            ),
            ToolParam(
                name = "x",
                type = "number",
                description = "Target left X pixel coordinate for action='move' (when position is omitted).",
                required = false
            ),
            ToolParam(
                name = "y",
                type = "number",
                description = "Target top Y pixel coordinate for action='move' (when position is omitted).",
                required = false
            ),
            ToolParam(
                name = "width",
                type = "number",
                description = "Target window width in dp for action='resize' (210..560).",
                required = false
            ),
            ToolParam(
                name = "height",
                type = "number",
                description = "Target window height in dp for action='resize' (190..720).",
                required = false
            ),
            ToolParam(
                name = "filename",
                type = "string",
                description = "Optional filename (without path) for action='save' (saved as PNG in Pictures/JARVIS).",
                required = false
            ),
            ToolParam(
                name = "question",
                type = "string",
                description = "Question for Gemini 4 Vision when action='inspect'.",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val action = args.optString("action", "").trim().lowercase().replace('-', '_')
        val windowId = args.optString("window_id", "").trim().takeIf { it.isNotBlank() }

        return when (action) {
            "move" -> {
                val position = args.optString("position", "").trim().takeIf { it.isNotBlank() }
                val xPx = optVisualDouble(args, "x")?.roundToInt()
                val yPx = optVisualDouble(args, "y")?.roundToInt()
                if (position == null && xPx == null && yPx == null) {
                    return ToolExecutionOutput(false, "Provide 'position' or 'x'/'y' for action='move'.")
                }
                val res = imageCanvasManager.moveWindow(xPx = xPx, yPx = yPx, position = position, windowId = windowId)
                actionResultToToolOutput("move", res)
            }

            "resize" -> {
                val sizePreset = args.optString("size", "").trim().takeIf { it.isNotBlank() }
                val wDp = optVisualDouble(args, "width")?.roundToInt()
                val hDp = optVisualDouble(args, "height")?.roundToInt()
                if (sizePreset == null && wDp == null && hDp == null) {
                    return ToolExecutionOutput(false, "Provide 'size' or 'width'/'height' for action='resize'.")
                }
                val res = imageCanvasManager.resizeWindow(
                    widthDp = wDp,
                    heightDp = hDp,
                    sizePreset = sizePreset,
                    windowId = windowId
                )
                actionResultToToolOutput("resize", res)
            }

            "undo" -> actionResultToToolOutput("undo", imageCanvasManager.undo(windowId))
            "redo" -> actionResultToToolOutput("redo", imageCanvasManager.redo(windowId))
            "reset" -> actionResultToToolOutput("reset", imageCanvasManager.reset(windowId))
            "minimize" -> actionResultToToolOutput("minimize", imageCanvasManager.setMinimized(true, windowId))
            "expand", "restore" -> actionResultToToolOutput("expand", imageCanvasManager.setMinimized(false, windowId))

            "save" -> {
                val ctx = context
                    ?: return ToolExecutionOutput(false, "Android context unavailable to save image to Gallery.")
                val filename = args.optString("filename", "").trim().takeIf { it.isNotBlank() }
                val saveRes = imageCanvasManager.saveToGallery(ctx, filename = filename, windowId = windowId)
                val data = JSONObject()
                    .put("action", "save")
                    .put("display_name", saveRes.displayName)
                    .put("uri", saveRes.uriString)
                ToolExecutionOutput(saveRes.ok, saveRes.message, data)
            }

            "inspect" -> {
                val snap = imageCanvasManager.currentSnapshot()
                    ?: return ToolExecutionOutput(false, "No floating image canvas window is open to inspect.")
                if (windowId != null && snap.windowId != windowId) {
                    return ToolExecutionOutput(false, "No active image canvas window matched '$windowId'.")
                }
                val question = args.optString("question", "").trim()
                    .ifBlank { "Describe the current edited image in the floating canvas window." }
                val jpeg = ImageCanvasEngine.encodeJpegForVision(snap.currentBytes) ?: snap.currentBytes
                val answer = try {
                    if (visionAnalyzeOverride != null) {
                        visionAnalyzeOverride.invoke(jpeg, question)
                    } else {
                        val settings = settingsProvider()
                        if (settings.geminiApiKey.isBlank()) {
                            return ToolExecutionOutput(false, "Gemini API key is required to inspect the image canvas.")
                        }
                        val sanitized = ModelRouter.sanitizeModel(settings.geminiModel, GeminiModel.HYDROGEN.apiId)
                        val visionModel = if (sanitized.contains("flash-lite", ignoreCase = true)) {
                            GeminiModel.HYDROGEN.apiId
                        } else sanitized
                        GeminiLlmClient(apiKey = settings.geminiApiKey, model = visionModel)
                            .analyzeImage(jpeg, question)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    return ToolExecutionOutput(false, "Image inspection failed: ${err.message ?: "unknown error"}")
                }
                val data = JSONObject()
                    .put("action", "inspect")
                    .put("window_id", snap.windowId)
                    .put("revision", snap.revision)
                    .put("analysis", answer)
                ToolExecutionOutput(true, answer, data)
            }

            "close", "close_all" -> {
                val targetId = if (action == "close_all") null else windowId
                val closed = imageCanvasManager.close(targetId)
                val msg = if (closed) {
                    "Closed floating image canvas window."
                } else {
                    "No active floating image canvas window to close."
                }
                val data = JSONObject()
                    .put("action", action)
                    .put("closed", closed)
                ToolExecutionOutput(true, msg, data)
            }

            else -> ToolExecutionOutput(
                false,
                "Unknown control_image_window action '$action'. Supported: move, resize, undo, redo, reset, save, inspect, close, close_all."
            )
        }
    }

    private fun actionResultToToolOutput(
        action: String,
        res: com.jarvis.assistant.assist.ImageCanvasActionResult
    ): ToolExecutionOutput {
        val data = JSONObject().put("action", action)
        res.snapshot?.let { s ->
            data.put("window_id", s.windowId)
                .put("revision", s.revision)
                .put("x_px", s.xPx)
                .put("y_px", s.yPx)
                .put("width_px", s.widthPx)
                .put("height_px", s.heightPx)
                .put("undo_depth", s.undoDepth)
                .put("redo_depth", s.redoDepth)
                .put("minimized", s.minimized)
        }
        return ToolExecutionOutput(res.ok, res.message, data)
    }
}
