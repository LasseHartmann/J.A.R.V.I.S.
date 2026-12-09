package com.jarvis.assistant.tools

import android.content.Context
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
import com.jarvis.assistant.assist.DrawingShapePatch
import com.jarvis.assistant.assist.DrawingStudioHelper
import com.jarvis.assistant.assist.ImageCanvasActionResult
import com.jarvis.assistant.assist.ImageCanvasEngine
import com.jarvis.assistant.assist.ImageCanvasManager
import com.jarvis.assistant.assist.ImageEditOp
import com.jarvis.assistant.assist.IncrementalShapeStreamExtractor
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.assist.VisualOverlayHtmlBuilder
import com.jarvis.assistant.assist.VisualOverlayItem
import com.jarvis.assistant.assist.VisualOverlayKind
import com.jarvis.assistant.assist.VisualOverlayParser
import com.jarvis.assistant.device.CameraPeekHelper
import com.jarvis.assistant.services.JarvisAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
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
 * Tool 2 (v6.0.0): Edit & Draw on the Active Floating Image Canvas Window (`edit_image_window`).
 *
 * Supports:
 * - Instant deterministic `operations_json` (geometry, color/tone, filters, privacy/focus regions,
 *   caption banners, non-destructive vector drawing with 8 studio brushes + Phase 3 primitives,
 *   AND `{"op":"ai_paint","prompt":"..."}` Gemini native multimodal image editing!)
 * - Vision-guided `prompt` mode with Calibration-Grid Vision Grounding (temporary 10x10 `0..1000`
 *   grid overlaid on Vision copy ONLY), automatic 2-Pass Visual Self-Verification ("Draw -> Inspect -> Refine"),
 *   and Hybrid AI Generative Paint mode (`mode="paint"` or `mode="auto"`).
 */
class EditImageWindowTool(
    private val imageCanvasManager: ImageCanvasManager,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val visionEditGeneratorOverride: (suspend (decision: ModelRouteDecision, jpeg: ByteArray, prompt: String, systemInstruction: String) -> String)? = null,
    private val verifyGeneratorOverride: (suspend (previewJpeg: ByteArray, critiquePrompt: String, systemInstruction: String) -> String)? = null,
    private val aiPaintOverride: (suspend (imageBytes: ByteArray, prompt: String) -> Triple<ByteArray?, String, String>)? = null,
    private val visionEditStreamGeneratorOverride: (suspend (decision: ModelRouteDecision, jpeg: ByteArray, prompt: String, systemInstruction: String, onDelta: suspend (String) -> Unit) -> String)? = null
) : JarvisTool {

    override val spec = ToolSpec(
        name = "edit_image_window",
        description = "Edit or draw directly on the active floating Image Canvas window with non-destructive editable vector layers and 20-step Undo/Redo history. Pass 'operations_json' for direct operations (crop, rotate, flip, resize, border, brightness, contrast, saturation, warmth, sharpness, auto_enhance, grayscale, sepia, invert, blur, pixelate, posterize, vignette, sketch, edge_detect, blur_region, pixelate_region, redact_region, spotlight_region, caption, ai_paint, or draw: freehand/line/arrow/rect/rounded_rect/circle/ellipse/text/textbox/callout/polygon/star/bracket/badge_icon/svg_path in 0..1000 coords) OR pass natural-language 'prompt' for Calibration-Grid Vision-guided editing/drawing (with optional 2-pass visual self-verification) or Hybrid AI Generative Paint ('mode=paint' / photorealistic pixel edits).",
        params = listOf(
            ToolParam(
                name = "operations_json",
                type = "string",
                description = "JSON array of up to 96 editing/drawing operation objects (e.g. [{\"op\":\"auto_enhance\"},{\"op\":\"crop\",\"aspect\":\"1:1\"},{\"op\":\"ai_paint\",\"prompt\":\"add realistic vintage sunglasses\"},{\"op\":\"draw\",\"shape\":\"arrow\",\"id\":\"arrow_1\",\"x1\":150,\"y1\":200,\"x2\":480,\"y2\":460,\"color\":\"red\"}]).",
                required = false
            ),
            ToolParam(
                name = "prompt",
                type = "string",
                description = "Natural-language Vision-guided edit, vector drawing, or AI generative paint instruction applied directly onto the current floating canvas image.",
                required = false
            ),
            ToolParam(
                name = "brush",
                type = "string",
                description = "Default drawing brush when adding strokes: 'marker' (default), 'highlighter', 'pen', 'neon', 'pencil', 'airbrush', 'calligraphy', or 'eraser'.",
                required = false,
                enumValues = listOf("marker", "highlighter", "pen", "neon", "pencil", "airbrush", "calligraphy", "eraser")
            ),
            ToolParam(
                name = "complexity",
                type = "string",
                description = "Model tier hint for Vision-guided prompt mode: 'auto' (default), 'simple', 'complex', or 'frontier'.",
                required = false,
                enumValues = listOf("auto", "simple", "complex", "frontier")
            ),
            ToolParam(
                name = "verify",
                type = "boolean",
                description = "Optional 2-pass visual self-verification ('Draw -> Inspect -> Refine'): inspects rendered Pass-1 vector shapes and applies surgical fixes before committing. Omit for automatic triggering on complex/multi-shape drawings; pass true to force or false to skip.",
                required = false
            ),
            ToolParam(
                name = "mode",
                type = "string",
                description = "Edit mode for prompt requests: 'auto' (default: chooses vector/filter editing or AI paint automatically), 'vector' (crisp non-destructive vector drawing & deterministic filters), or 'paint' (Gemini native multimodal photorealistic AI pixel editing).",
                required = false,
                enumValues = listOf("auto", "vector", "paint")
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
        val mode = args.optString("mode", "auto").trim().lowercase().ifBlank { "auto" }
        val verifyParam: Boolean? = if (args.has("verify") && !args.isNull("verify")) {
            args.optBoolean("verify")
        } else null
        val windowId = args.optString("window_id", "").trim().takeIf { it.isNotBlank() }

        val activeSnap = imageCanvasManager.currentSnapshot()
            ?: return ToolExecutionOutput(false, "No floating image canvas window is open. Call capture_image_window first.")
        if (windowId != null && activeSnap.windowId != windowId) {
            return ToolExecutionOutput(false, "No active image canvas window matched '$windowId'.")
        }

        val settings = settingsProvider()

        // Mode A: Direct operations_json (including optional inline op="ai_paint")
        if (opsRaw.isNotBlank()) {
            val ops = ImageCanvasEngine.parseOperationsJson(opsRaw)
            if (ops.isEmpty()) {
                return ToolExecutionOutput(
                    false,
                    "Could not parse any valid image operations from 'operations_json'."
                )
            }
            return executeOperationPipeline(
                ops = ops,
                defaultBrush = brush,
                windowId = windowId,
                settings = settings,
                modelUsed = "",
                tierLabel = "",
                thinkingLevel = "",
                verified = false,
                verificationRefined = false,
                isVisionGuided = false
            )
        }

        // Mode B: Prompt-driven editing (Hybrid AI Paint OR Calibration-Grid Vision Vector/Filter Edit)
        if (prompt.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Provide either 'operations_json' or 'prompt' to edit_image_window."
            )
        }

        val hasCustomVisionGenerator = visionEditStreamGeneratorOverride != null || visionEditGeneratorOverride != null
        val wantsDirectAiPaint = mode == "paint" || (
            mode == "auto" &&
                !hasCustomVisionGenerator &&
                DrawingStudioHelper.isGenerativePaintPrompt(prompt)
            )
        if (wantsDirectAiPaint) {
            return runAiPaintOp(
                aiPrompt = prompt,
                windowId = windowId,
                settings = settings
            )
        }

        if (!hasCustomVisionGenerator && settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(
                false,
                "Gemini API key is required for Vision-guided prompt editing (or pass direct 'operations_json')."
            )
        }

        val targetWindowId = activeSnap.windowId
        // t=0: Immediately show sleek "Scanning…" header badge on the floating Image Canvas window!
        imageCanvasManager.setStreamingStatus("scanning", targetWindowId)

        // Single-pass 1024px / q74 Vision JPEG with in-memory calibration grid (zero double encode/decode!)
        val griddedJpeg = ImageCanvasEngine.encodeVisionJpegWithGridFromBytes(
            sourceBytes = activeSnap.currentBytes,
            maxDimension = ImageCanvasEngine.MAX_VISION_DIMENSION,
            quality = ImageCanvasEngine.VISION_JPEG_QUALITY,
            drawGrid = true
        )

        val decision = ModelRouter.route(
            text = prompt,
            settings = settings,
            taskKind = TaskKind.DRAW,
            requestedComplexity = complexity
        )
        val editThinking = if (complexity.equals("frontier", ignoreCase = true)) {
            ThinkingLevel.MEDIUM.apiValue
        } else {
            ThinkingLevel.LOW.apiValue
        }

        val systemInstruction = VISION_EDIT_SYSTEM_PROMPT
        val userTask = buildString {
            appendLine("Edit request: $prompt")
            appendLine("Default brush: ${brush.wireName}")
            if (mode == "vector") appendLine("Mode: vector (use deterministic filters/vector shapes, do not emit ai_paint).")
            appendLine("Resolution: ${activeSnap.imageWidth}x${activeSnap.imageHeight}.")
            appendLine("Emit compact single-line JSON with \"title\" BEFORE \"operations\":[...] (or \"shapes\":[...]). Use integer 0..1000 coordinates ONLY (no decimals) read straight off the calibration grid; never draw the grid. Omit redundant defaults (smooth:true, opacity:1, rotation:0, fill:false, shadow:false, delay_ms).")
        }

        val extractor = IncrementalShapeStreamExtractor(
            arrayKeys = listOf("operations", "ops", "shapes", "edits", "actions"),
            maxItems = ImageCanvasEngine.MAX_OPERATIONS_PER_BATCH
        )
        val allStreamedOps = mutableListOf<JSONObject>()
        val pendingStreamDrawOps = mutableListOf<JSONObject>()
        val deferredOps = mutableListOf<JSONObject>()
        val liveAppliedOps = mutableListOf<String>()
        val liveDrawnIds = mutableListOf<String>()
        var hasDeferredNonDrawOp = false
        var pushedUndoForStream = false
        var lastFlushMs = 0L

        suspend fun flushStreamedDraws(force: Boolean) {
            if (pendingStreamDrawOps.isEmpty()) return
            val now = System.currentTimeMillis()
            if (!force && lastFlushMs > 0L && (now - lastFlushMs) < STREAM_FRAME_COALESCE_MS) return
            val batch = pendingStreamDrawOps.toList()
            pendingStreamDrawOps.clear()
            lastFlushMs = now
            val res = imageCanvasManager.appendStreamedVectorOps(
                ops = batch,
                defaultBrush = brush,
                windowId = targetWindowId,
                pushUndo = !pushedUndoForStream,
                status = "drawing"
            )
            if (res.ok) {
                pushedUndoForStream = true
                liveAppliedOps.addAll(res.appliedOps)
                liveDrawnIds.addAll(res.drawnShapeIds)
            }
        }

        suspend fun handleStreamDelta(delta: String) {
            if (delta.isEmpty()) return
            val newObjs = extractor.feed(delta)
            for (obj in newObjs) {
                if (allStreamedOps.size >= ImageCanvasEngine.MAX_OPERATIONS_PER_BATCH) break
                allStreamedOps.add(obj)
                val typed = ImageCanvasEngine.parseSingleTypedOp(obj, brush)
                if (!hasDeferredNonDrawOp && typed is ImageEditOp.Draw) {
                    pendingStreamDrawOps.add(obj)
                } else {
                    hasDeferredNonDrawOp = true
                    deferredOps.add(obj)
                }
            }
            if (!hasDeferredNonDrawOp) {
                flushStreamedDraws(force = false)
            }
        }

        val rawResponse = try {
            when {
                visionEditStreamGeneratorOverride != null -> {
                    visionEditStreamGeneratorOverride.invoke(decision, griddedJpeg, userTask, systemInstruction, ::handleStreamDelta)
                }
                visionEditGeneratorOverride != null -> {
                    val full = visionEditGeneratorOverride.invoke(decision, griddedJpeg, userTask, systemInstruction)
                    handleStreamDelta(full)
                    full
                }
                else -> {
                    val client = GeminiLlmClient(
                        apiKey = settings.geminiApiKey,
                        model = decision.model,
                        thinkingLevel = editThinking
                    )
                    client.analyzeImageStream(
                        jpegBytes = griddedJpeg,
                        prompt = userTask,
                        systemInstruction = systemInstruction,
                        maxOutputTokens = 8192,
                        responseMimeType = "application/json",
                        onTextDelta = { delta -> handleStreamDelta(delta) }
                    )
                }
            }
        } catch (ce: CancellationException) {
            imageCanvasManager.setStreamingStatus("", targetWindowId)
            throw ce
        } catch (err: Throwable) {
            imageCanvasManager.setStreamingStatus("", targetWindowId)
            return ToolExecutionOutput(
                false,
                "Vision Image Editor (${decision.model}) failed: ${err.message ?: "unknown error"}"
            )
        }

        // Flush any remaining buffered vector draw ops that arrived before any raster op
        flushStreamedDraws(force = true)

        // Fallback parse if model emitted a single bare op object outside an array wrapper
        if (allStreamedOps.isEmpty()) {
            val fallbackOps = ImageCanvasEngine.parseOperationsJson(rawResponse)
            for (obj in fallbackOps) {
                allStreamedOps.add(obj)
                val typed = ImageCanvasEngine.parseSingleTypedOp(obj, brush)
                if (!hasDeferredNonDrawOp && typed is ImageEditOp.Draw) {
                    pendingStreamDrawOps.add(obj)
                } else {
                    hasDeferredNonDrawOp = true
                    deferredOps.add(obj)
                }
            }
            flushStreamedDraws(force = true)
        }

        if (allStreamedOps.isEmpty()) {
            imageCanvasManager.setStreamingStatus("", targetWindowId)
            return ToolExecutionOutput(
                false,
                "Vision Image Editor (${decision.model}) did not return valid operations: ${rawResponse.take(160)}"
            )
        }

        // Execute any deferred raster / ai_paint / post-raster draw ops in exact order
        val appliedAll = mutableListOf<String>().apply { addAll(liveAppliedOps) }
        val drawnIdsAll = mutableListOf<String>().apply { addAll(liveDrawnIds) }
        var aiPaintModelUsed = ""
        var aiPaintNote = ""

        if (deferredOps.isNotEmpty()) {
            val deferredOut = executeOperationPipeline(
                ops = deferredOps,
                defaultBrush = brush,
                windowId = targetWindowId,
                settings = settings,
                modelUsed = decision.model,
                tierLabel = decision.tier.name.lowercase(),
                thinkingLevel = editThinking,
                verified = false,
                verificationRefined = false,
                isVisionGuided = true
            )
            if (!deferredOut.success) {
                imageCanvasManager.setStreamingStatus("", targetWindowId)
                return deferredOut
            }
            deferredOut.data?.optJSONArray("applied_ops")?.let { arr ->
                for (i in 0 until arr.length()) appliedAll.add(arr.optString(i))
            }
            deferredOut.data?.optJSONArray("shape_ids")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i)
                    if (id.isNotBlank() && id !in drawnIdsAll) drawnIdsAll.add(id)
                }
            }
            aiPaintModelUsed = deferredOut.data?.optString("model_used", "").orEmpty()
                .takeIf { it.isNotBlank() && it != decision.model }.orEmpty()
            aiPaintNote = deferredOut.data?.optString("ai_paint_note", "").orEmpty()
        }

        // Non-blocking Background Pass-2 Visual Self-Verification ("Draw -> Inspect -> Refine")
        val verifiedFlag = AtomicBoolean(false)
        val refinedFlag = AtomicBoolean(false)
        var verificationPending = false

        val pass1DrawShapes = allStreamedOps.flatMap { rawOp ->
            (ImageCanvasEngine.parseSingleTypedOp(rawOp, brush) as? ImageEditOp.Draw)?.shapes.orEmpty()
        }
        val shouldVerify = pass1DrawShapes.isNotEmpty() && DrawingStudioHelper.shouldVerifyDrawing(
            prompt = prompt,
            complexity = complexity,
            verifyParam = verifyParam,
            routeTier = decision.tier,
            shapeCount = pass1DrawShapes.size
        )
        val canVerify = verifyGeneratorOverride != null || (!hasCustomVisionGenerator && settings.geminiApiKey.isNotBlank())

        if (shouldVerify && canVerify) {
            val postPass1Snap = imageCanvasManager.currentSnapshot()
            val baseRasterForPreview = postPass1Snap?.rasterBaseBytes ?: activeSnap.currentBytes
            val currentVectorsForPreview = imageCanvasManager.listVectorShapes(targetWindowId).ifEmpty { pass1DrawShapes }
            imageCanvasManager.setStreamingStatus("refining", targetWindowId)
            val bgJob = imageCanvasManager.launchBackgroundRefine(targetWindowId) {
                val renderedPreview = ImageCanvasEngine.renderShapesPreviewForVerification(baseRasterForPreview, currentVectorsForPreview)
                val previewBytes = renderedPreview ?: if (verifyGeneratorOverride != null) {
                    ImageCanvasEngine.encodeJpegForVision(baseRasterForPreview) ?: baseRasterForPreview
                } else null
                if (previewBytes == null) {
                    imageCanvasManager.setStreamingStatus("", targetWindowId)
                    return@launchBackgroundRefine
                }
                val pass1Vectors = currentVectorsForPreview.map { DrawingStudioHelper.normalizedShapeToVectorJson(it) }
                val pass1Json = JSONArray().apply { pass1Vectors.forEach { put(it) } }.toString()
                val critiqueSystem = """
                    You are J.A.R.V.I.S. Visual Drawing Verifier.
                    Inspect the rendered preview showing Pass-1 vector shapes drawn on the canvas image (with light 100..900 edge ticks for 0..1000 coordinate reference).
                    Check alignment, overlaps, clipping, contrast, and completeness.
                    Return ONLY compact JSON (NO markdown fences, integer 0..1000 coords only):
                    - If Pass 1 looks clean and accurately aligned: {"ok":true}
                    - If surgical fixes improve it: {"ok":false,"summary":"brief reason","patches":[{"action":"move","shape_id":"...","dx":0,"dy":-20},{"action":"restyle","shape_id":"...","color":"...","stroke_width":6},{"action":"delete","shape_id":"..."},{"action":"add","shape":{...}}]}
                    - If the shapes need full replacement: {"ok":false,"summary":"brief reason","replace_all":[...]}
                """.trimIndent()
                val critiquePrompt = "Edit request: $prompt\nPass-1 vector shapes (0..1000 space): $pass1Json\nInspect the rendered preview image and return {\"ok\":true} or targeted patches."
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
                        imagesJpeg = listOf("Pass-1 rendered image canvas preview" to previewBytes),
                        systemInstruction = critiqueSystem,
                        maxOutputTokens = 4096,
                        temperature = 0.15,
                        responseMimeType = "application/json"
                    )
                }
                verifiedFlag.set(true)
                val critique = DrawingStudioHelper.parseVerificationCritique(critiqueRaw)
                var appliedUpdate = false
                if (!critique.ok) {
                    val replaceArr = critique.replaceAllArray
                    if (replaceArr != null && replaceArr.length() > 0) {
                        val replacedLayers = buildList {
                            for (i in 0 until replaceArr.length()) {
                                val o = replaceArr.optJSONObject(i) ?: continue
                                val copy = runCatching { JSONObject(o.toString()) }.getOrNull() ?: continue
                                if (!copy.has("op")) copy.put("op", "draw")
                                add(copy)
                            }
                        }
                        if (replacedLayers.isNotEmpty()) {
                            val res = imageCanvasManager.applyBackgroundRefinedVectors(
                                windowId = targetWindowId,
                                replaceLayers = replacedLayers,
                                defaultBrush = brush
                            )
                            if (res.ok) {
                                refinedFlag.set(true)
                                appliedUpdate = true
                            }
                        }
                    } else if (critique.patches.isNotEmpty()) {
                        val res = imageCanvasManager.applyBackgroundRefinedVectors(
                            windowId = targetWindowId,
                            patches = critique.patches,
                            defaultBrush = brush
                        )
                        if (res.ok) {
                            refinedFlag.set(true)
                            appliedUpdate = true
                        }
                    }
                }
                if (!appliedUpdate) {
                    imageCanvasManager.setStreamingStatus("", targetWindowId)
                }
            }
            verificationPending = bgJob.isActive
        } else {
            imageCanvasManager.setStreamingStatus("", targetWindowId)
        }

        val snap = imageCanvasManager.currentSnapshot()
            ?: return ToolExecutionOutput(false, "Active image canvas was closed during edit.")
        val verified = verifiedFlag.get()
        val verificationRefined = refinedFlag.get()
        val verifyTag = when {
            verificationRefined -> " [verified & refined]"
            verified -> " [verified]"
            verificationPending -> " [refining in background]"
            else -> ""
        }
        val effectiveModel = aiPaintModelUsed.ifBlank { decision.model }
        val finalIds = snap.vectorShapeIds.ifEmpty { drawnIdsAll }
        val idsNote = DrawingStudioHelper.formatShapeIdsSummary(finalIds)
        val msg = buildString {
            append("Applied ${appliedAll.size} Vision-guided edit${if (appliedAll.size == 1) "" else "s"} (${appliedAll.distinct().joinToString(", ")}) via $effectiveModel$verifyTag [rev=${snap.revision}, ${snap.imageWidth}x${snap.imageHeight}].$idsNote")
            if (aiPaintNote.isNotBlank()) {
                append(" ($aiPaintNote)")
            }
        }
        val data = JSONObject()
            .put("window_id", snap.windowId)
            .put("revision", snap.revision)
            .put("applied_count", appliedAll.size)
            .put("applied_ops", JSONArray(appliedAll))
            .put("shape_ids", JSONArray(finalIds))
            .put("verified", verified)
            .put("verification_refined", verificationRefined)
            .put("verification_pending", verificationPending)
            .put("streaming_status", snap.streamingStatus)
            .put("image_width", snap.imageWidth)
            .put("image_height", snap.imageHeight)
            .put("undo_depth", snap.undoDepth)
            .put("redo_depth", snap.redoDepth)
            .put("model_used", effectiveModel)
            .put("tier", decision.tier.name.lowercase())
            .put("thinking_level", editThinking)
        if (aiPaintNote.isNotBlank()) data.put("ai_paint_note", aiPaintNote)
        return ToolExecutionOutput(true, msg, data)
    }

    private suspend fun executeOperationPipeline(
        ops: List<JSONObject>,
        defaultBrush: DrawBrush,
        windowId: String?,
        settings: JarvisSettings,
        modelUsed: String,
        tierLabel: String,
        thinkingLevel: String,
        verified: Boolean,
        verificationRefined: Boolean,
        isVisionGuided: Boolean
    ): ToolExecutionOutput {
        val appliedAll = mutableListOf<String>()
        val drawnIdsAll = mutableListOf<String>()
        val pendingBatch = mutableListOf<JSONObject>()
        var lastResult: ImageCanvasActionResult? = null
        var aiPaintModelUsed = ""
        var aiPaintNote = ""

        suspend fun flushBatch(): ToolExecutionOutput? {
            if (pendingBatch.isEmpty()) return null
            val batch = pendingBatch.toList()
            pendingBatch.clear()
            val res = imageCanvasManager.applyOperations(batch, defaultBrush = defaultBrush, windowId = windowId)
            if (!res.ok || res.snapshot == null) {
                return ToolExecutionOutput(false, res.message)
            }
            lastResult = res
            appliedAll.addAll(res.appliedOps)
            drawnIdsAll.addAll(res.drawnShapeIds)
            return null
        }

        for (rawOp in ops) {
            val typed = ImageCanvasEngine.parseSingleTypedOp(rawOp, defaultBrush)
            if (typed is ImageEditOp.AiPaint) {
                flushBatch()?.let { return it }
                val paintRes = performAiPaintStep(typed.prompt, windowId, settings)
                if (!paintRes.ok || paintRes.actionResult?.snapshot == null) {
                    return ToolExecutionOutput(false, paintRes.errorMessage)
                }
                lastResult = paintRes.actionResult
                appliedAll.add("ai_paint")
                aiPaintModelUsed = paintRes.modelUsed
                if (paintRes.note.isNotBlank()) aiPaintNote = paintRes.note
            } else {
                pendingBatch.add(rawOp)
            }
        }
        flushBatch()?.let { return it }

        val snap = lastResult?.snapshot
            ?: return ToolExecutionOutput(false, "No valid editing operations could be applied.")

        val verifyTag = when {
            verificationRefined -> " [verified & refined]"
            verified -> " [verified]"
            else -> ""
        }
        val effectiveModel = aiPaintModelUsed.ifBlank { modelUsed }
        val idsNote = DrawingStudioHelper.formatShapeIdsSummary(drawnIdsAll.ifEmpty { snap.vectorShapeIds })
        val msg = buildString {
            if (isVisionGuided) {
                append("Applied ${appliedAll.size} Vision-guided edit${if (appliedAll.size == 1) "" else "s"} (${appliedAll.distinct().joinToString(", ")}) via $effectiveModel$verifyTag [rev=${snap.revision}, ${snap.imageWidth}x${snap.imageHeight}].$idsNote")
            } else {
                append("Applied ${appliedAll.size} edit${if (appliedAll.size == 1) "" else "s"} (${appliedAll.distinct().joinToString(", ")}) [rev=${snap.revision}, ${snap.imageWidth}x${snap.imageHeight}].$idsNote")
            }
            if (aiPaintNote.isNotBlank()) {
                append(" ($aiPaintNote)")
            }
        }
        val data = JSONObject()
            .put("window_id", snap.windowId)
            .put("revision", snap.revision)
            .put("applied_count", appliedAll.size)
            .put("applied_ops", JSONArray(appliedAll))
            .put("shape_ids", JSONArray(drawnIdsAll.ifEmpty { snap.vectorShapeIds }))
            .put("verified", verified)
            .put("verification_refined", verificationRefined)
            .put("image_width", snap.imageWidth)
            .put("image_height", snap.imageHeight)
            .put("undo_depth", snap.undoDepth)
            .put("redo_depth", snap.redoDepth)
        if (effectiveModel.isNotBlank()) data.put("model_used", effectiveModel)
        if (tierLabel.isNotBlank()) data.put("tier", tierLabel)
        if (thinkingLevel.isNotBlank()) data.put("thinking_level", thinkingLevel)
        if (aiPaintNote.isNotBlank()) data.put("ai_paint_note", aiPaintNote)
        return ToolExecutionOutput(true, msg, data)
    }

    private data class AiPaintStepOutcome(
        val ok: Boolean,
        val actionResult: ImageCanvasActionResult? = null,
        val modelUsed: String = "",
        val note: String = "",
        val errorMessage: String = ""
    )

    private suspend fun performAiPaintStep(
        aiPrompt: String,
        windowId: String?,
        settings: JarvisSettings
    ): AiPaintStepOutcome {
        val snap = imageCanvasManager.currentSnapshot()
            ?: return AiPaintStepOutcome(false, errorMessage = "No active floating image canvas window.")
        if (aiPaintOverride == null && settings.geminiApiKey.isBlank()) {
            return AiPaintStepOutcome(false, errorMessage = "Gemini API key is required for AI generative paint mode.")
        }
        // currentBytes already includes composed live vector layers (flattened cleanly before AI paint!)
        val flatJpeg = ImageCanvasEngine.encodeJpegForVision(snap.currentBytes) ?: snap.currentBytes
        val (editedBytes, noteOrErr, usedModel) = try {
            if (aiPaintOverride != null) {
                aiPaintOverride.invoke(flatJpeg, aiPrompt)
            } else {
                GeminiLlmClient(
                    apiKey = settings.geminiApiKey,
                    model = GeminiLlmClient.DEFAULT_IMAGE_EDIT_MODELS.first()
                ).editImageWithAi(flatJpeg, aiPrompt, mimeType = "image/jpeg")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            return AiPaintStepOutcome(false, errorMessage = "AI generative paint failed: ${err.message ?: "unknown error"}")
        }
        if (editedBytes == null || editedBytes.isEmpty()) {
            return AiPaintStepOutcome(
                ok = false,
                modelUsed = usedModel,
                errorMessage = noteOrErr.ifBlank { "AI generative paint did not return an edited image." }
            )
        }
        val replaceRes = imageCanvasManager.replaceRasterImage(
            newBytes = editedBytes,
            appliedLabel = "ai_paint",
            windowId = windowId
        )
        if (!replaceRes.ok || replaceRes.snapshot == null) {
            return AiPaintStepOutcome(false, modelUsed = usedModel, errorMessage = replaceRes.message)
        }
        return AiPaintStepOutcome(
            ok = true,
            actionResult = replaceRes,
            modelUsed = usedModel.ifBlank { GeminiLlmClient.DEFAULT_IMAGE_EDIT_MODELS.first() },
            note = noteOrErr
        )
    }

    private suspend fun runAiPaintOp(
        aiPrompt: String,
        windowId: String?,
        settings: JarvisSettings
    ): ToolExecutionOutput {
        val outcome = performAiPaintStep(aiPrompt, windowId, settings)
        val snap = outcome.actionResult?.snapshot
        if (!outcome.ok || snap == null) {
            return ToolExecutionOutput(false, outcome.errorMessage)
        }
        val noteSuffix = if (outcome.note.isNotBlank()) " — ${outcome.note}" else ""
        val msg = "Applied AI generative paint via ${outcome.modelUsed} [rev=${snap.revision}, ${snap.imageWidth}x${snap.imageHeight}].$noteSuffix"
        val data = JSONObject()
            .put("window_id", snap.windowId)
            .put("revision", snap.revision)
            .put("applied_count", 1)
            .put("applied_ops", JSONArray().put("ai_paint"))
            .put("mode", "paint")
            .put("model_used", outcome.modelUsed)
            .put("image_width", snap.imageWidth)
            .put("image_height", snap.imageHeight)
            .put("undo_depth", snap.undoDepth)
            .put("redo_depth", snap.redoDepth)
        if (outcome.note.isNotBlank()) data.put("ai_paint_note", outcome.note)
        return ToolExecutionOutput(true, msg, data)
    }

    companion object {
        const val STREAM_FRAME_COALESCE_MS = 45L

        internal val VISION_EDIT_SYSTEM_PROMPT = """
            You are J.A.R.V.I.S. Vision Image Canvas Editor (v6.3 Streaming Drawing Studio).
            Output ONLY single-line minified JSON (NO prose, NO markdown fences, NO newlines) with "title" BEFORE "operations":[...] (or "shapes":[...]):
            {"title":"Short title","operations":[...]}
            COORDINATES: Integer 0..1000 ONLY (no decimals; x: 0 left -> 1000 right, y: 0 top -> 1000 bottom). Read exact integer positions straight off the translucent 10x10 0..1000 calibration grid — NEVER draw the grid or ticks!
            COMPACTNESS: Omit redundant defaults (smooth:true, opacity:1, rotation:0, fill:false, dashed:false, shadow:false, delay_ms is computed client-side). Include a short semantic "id" on every draw shape (1-48 ops, <= 24 points per freehand curve).
            Operations:
            - Geometry: {"op":"crop","box":[x1,y1,x2,y2]} | {"op":"crop","aspect":"1:1|16:9|4:3|9:16"}, {"op":"rotate","degrees":90}, {"op":"flip","direction":"horizontal|vertical"}, {"op":"resize","width":800,"height":600} | {"op":"resize","scale":0.5}, {"op":"border","width":16,"color":"#F0B44C"}
            - Tone/Filters: brightness/warmth(-1..1), contrast/saturation(0.2..2.5), sharpness(0..2), auto_enhance, grayscale, sepia, invert, blur(radius), pixelate(block_size), posterize(levels), vignette(strength), sketch, edge_detect
            - Regions (integer box [x1,y1,x2,y2]): blur_region, pixelate_region, redact_region, spotlight_region, caption(text,position)
            - AI Paint (photorealistic pixel edits/removal/relighting): {"op":"ai_paint","prompt":"..."}
            - Non-Destructive Vector Drawing (op="draw", brush="marker|highlighter|pen|neon|pencil|airbrush|calligraphy|eraser", color="amber|red|cyan|emerald|yellow|pink|blue|navy|white|black|#RRGGBB"):
              * {"op":"draw","shape":"freehand","id":"...","points":[[x,y],...],"color":"...","stroke_width":7}
              * {"op":"draw","shape":"line|arrow","id":"...","x1":...,"y1":...,"x2":...,"y2":...,"curve":0.15,"arrow_head":"double|hollow|dot","label":"...","color":"...","stroke_width":6}
              * {"op":"draw","shape":"rect|rounded_rect","id":"...","box":[x1,y1,x2,y2],"color":"...","stroke_width":6}
              * {"op":"draw","shape":"circle|ellipse","id":"...","x":cx,"y":cy,"rx":rx,"ry":ry,"color":"...","stroke_width":6}
              * {"op":"draw","shape":"polygon","id":"...","cx":500,"cy":500,"radius":120,"sides":6,"fill":true,"color":"..."} | {"op":"draw","shape":"star","id":"...","cx":500,"cy":500,"radius":100,"inner_radius":42,"sides":5,"fill":true,"color":"amber"}
              * {"op":"draw","shape":"callout","id":"...","text":"...","x":...,"y":...,"width":360,"tx":...,"ty":...,"box_style":"glass|paper|sticky","color":"..."}
              * {"op":"draw","shape":"bracket","id":"...","from":[x1,y1],"to":[x2,y2],"style":"curly|square","side":"left|right|top|bottom","label":"...","color":"..."}
              * {"op":"draw","shape":"badge_icon","id":"...","x":...,"y":...,"radius":36,"icon":"check|cross|warning|star|pin|1..9","color":"..."}
              * {"op":"draw","shape":"text","id":"...","text":"...","x":...,"y":...,"color":"..."}
              * {"op":"draw","shape":"textbox","id":"...","text":"...","title":"...","x":...,"y":...,"width":400,"box_style":"glass|paper|sticky|transparent|outline","color":"..."}
              * {"op":"draw","shape":"svg_path","id":"...","svg_path":"M ... Q ... C ... Z","color":"..."}
        """.trimIndent()
    }
}

/**
 * Tool 2b (v6.1.0): Unified Post-Drawing Editing & Vision-Guided Refinement (`modify_drawing`).
 *
 * Operates seamlessly across BOTH active live screen drawings (`JarvisVisualOverlayManager`)
 * and floating Image Canvas non-destructive vector layers (`ImageCanvasManager`):
 * `refine` (Vision-guided multi-shape post-drawing edit), `inspect` (Vision critique/Q&A on finished drawing),
 * `move`, `scale`, `restyle`, `delete`, `add`, `batch` (atomic multi-patch), `undo`, `redo`,
 * `pin`, `unpin`, `promote_to_window`, `restore` (post-completion archive), and `list_shapes`.
 * Supports `shape_id="all"` on `move`, `scale`, and `restyle` to transform an entire finished drawing together!
 */
class ModifyDrawingTool(
    private val visualOverlayManager: JarvisVisualOverlayManager,
    private val imageCanvasManager: ImageCanvasManager,
    private val prepareScreenForPilot: suspend () -> Unit = {},
    private val screenCaptureOverride: (suspend () -> Pair<ByteArray?, String>)? = null,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    private val refineVisionOverride: (suspend (decision: ModelRouteDecision, compositeJpeg: ByteArray, prompt: String, systemInstruction: String) -> String)? = null,
    private val inspectVisionOverride: (suspend (compositeJpeg: ByteArray, question: String) -> String)? = null
) : JarvisTool {

    override val spec = ToolSpec(
        name = "modify_drawing",
        description = "Edit/refine an ALREADY-VISIBLE (or recently archived <5m) drawing (for brand-new drawings use draw_on_screen). Supports action='refine' with natural-language 'prompt' for fast Vision-guided multi-shape refinement over the composited drawing, 'inspect' with 'question' to visually verify, 'move'/'scale'/'rotate'/'restyle'/'delete' targeting a single 'shape_id', multi-ID 'shape_ids', semantic 'group' (e.g. 'top_hat'), or shape_id='all', 'batch' with 'patches_json' for atomic multi-shape edits, 'add', 'undo'/'redo', 'pin'/'unpin', 'promote_to_window', 'restore', or 'list_shapes'.",
        params = listOf(
            ToolParam(
                name = "action",
                type = "string",
                description = "Post-drawing editing action to execute.",
                required = true,
                enumValues = listOf(
                    "refine", "inspect", "move", "scale", "rotate", "restyle", "delete", "add", "batch",
                    "undo", "redo", "pin", "unpin", "promote_to_window", "restore", "list_shapes"
                )
            ),
            ToolParam(
                name = "target",
                type = "string",
                description = "Target drawing surface: 'auto' (default, resolves by shape_id or active surface), 'screen' (live screen overlay), or 'image_window' (floating Image Canvas vector layer).",
                required = false,
                enumValues = listOf("auto", "screen", "image_window")
            ),
            ToolParam(
                name = "prompt",
                type = "string",
                description = "Natural-language visual refinement instruction for action='refine' (e.g. 'shift the hat slightly higher on his head and tilt it 10 degrees', 'add a monocle', 'make all labels cyan').",
                required = false
            ),
            ToolParam(
                name = "question",
                type = "string",
                description = "Visual inspection question for action='inspect' (e.g. 'Does the arrow point accurately to the button?').",
                required = false
            ),
            ToolParam(
                name = "shape_id",
                type = "string",
                description = "Semantic shape ID, prefix (e.g. 'hat' matches hat_crown/hat_band/hat_brim), comma-separated IDs, or 'all' to transform every shape together. Omit to target the most recently drawn shape.",
                required = false
            ),
            ToolParam(
                name = "shape_ids",
                type = "string",
                description = "Optional JSON array or comma-separated list of shape IDs to transform together as one rigid unit.",
                required = false
            ),
            ToolParam(
                name = "group",
                type = "string",
                description = "Optional semantic group tag (e.g. 'top_hat', 'mustache') to move, scale, rotate, restyle, or delete every shape in that object together.",
                required = false
            ),
            ToolParam(
                name = "angle_deg",
                type = "number",
                description = "Relative clockwise rotation angle in degrees for action='rotate' around the shape/group shared centroid (positive = clockwise/right, negative = counter-clockwise/left).",
                required = false
            ),
            ToolParam(
                name = "scale_factor",
                type = "number",
                description = "Scale multiplier for action='scale' around the shape center (or combined drawing center when shape_id='all'), e.g. 1.25 to enlarge 25%, 0.75 to shrink 25% (range 0.1..5.0).",
                required = false
            ),
            ToolParam(
                name = "patches_json",
                type = "string",
                description = "JSON array of patch objects for action='batch' applied atomically in one undoable step (e.g. [{\"action\":\"move\",\"shape_id\":\"all\",\"dx\":0,\"dy\":-30},{\"action\":\"scale\",\"shape_id\":\"hat_brim\",\"scale_factor\":1.2}]).",
                required = false
            ),
            ToolParam(
                name = "dx",
                type = "number",
                description = "Horizontal offset for action='move' in 0..1000 (or 0..1) units (positive=right, negative=left).",
                required = false
            ),
            ToolParam(
                name = "dy",
                type = "number",
                description = "Vertical offset for action='move' in 0..1000 (or 0..1) units (positive=down, negative=up).",
                required = false
            ),
            ToolParam(
                name = "x",
                type = "number",
                description = "Optional absolute target center X in 0..1000 (or 0..1) for action='move'.",
                required = false
            ),
            ToolParam(
                name = "y",
                type = "number",
                description = "Optional absolute target center Y in 0..1000 (or 0..1) for action='move'.",
                required = false
            ),
            ToolParam(
                name = "color",
                type = "string",
                description = "New color for action='restyle' (e.g. 'cyan', 'amber', 'red', 'emerald', '#RRGGBB').",
                required = false
            ),
            ToolParam(
                name = "brush",
                type = "string",
                description = "New brush for action='restyle' (or default brush for action='add'/'refine').",
                required = false,
                enumValues = listOf("marker", "highlighter", "pen", "neon", "pencil", "airbrush", "calligraphy", "eraser")
            ),
            ToolParam(
                name = "stroke_width",
                type = "number",
                description = "New stroke thickness in dp for action='restyle' (1..44).",
                required = false
            ),
            ToolParam(
                name = "opacity",
                type = "number",
                description = "New shape opacity for action='restyle' (0.05..1.0).",
                required = false
            ),
            ToolParam(
                name = "rotation",
                type = "number",
                description = "New rotation angle in degrees for action='restyle'.",
                required = false
            ),
            ToolParam(
                name = "fill",
                type = "boolean",
                description = "Toggle filled vs outline mode for action='restyle'.",
                required = false
            ),
            ToolParam(
                name = "text",
                type = "string",
                description = "Updated text content for text/textbox/callout shapes when action='restyle'.",
                required = false
            ),
            ToolParam(
                name = "shapes_json",
                type = "string",
                description = "JSON shape object or JSON array of shape objects to append when action='add'.",
                required = false
            ),
            ToolParam(
                name = "complexity",
                type = "string",
                description = "Optional ModelRouter complexity hint for action='refine': 'auto' (default), 'simple', 'complex', or 'frontier'.",
                required = false,
                enumValues = listOf("auto", "simple", "complex", "frontier")
            ),
            ToolParam(
                name = "window_id",
                type = "string",
                description = "Optional target floating image window_id.",
                required = false
            ),
            ToolParam(
                name = "overlay_id",
                type = "string",
                description = "Optional target screen drawing overlay_id.",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val action = args.optString("action", "").trim().lowercase().replace('-', '_')
        val targetArg = args.optString("target", "auto").trim().lowercase().replace('-', '_')
        val shapeId = args.optString("shape_id", "").trim()
        val shapeIds = when {
            args.has("shape_ids") && !args.isNull("shape_ids") -> DrawingStudioHelper.parseShapeIdsList(args.opt("shape_ids"))
            args.has("shapeIds") && !args.isNull("shapeIds") -> DrawingStudioHelper.parseShapeIdsList(args.opt("shapeIds"))
            else -> emptyList()
        }
        val group = args.optString("group", "").ifBlank { args.optString("group_id", "") }.trim().takeIf { it.isNotBlank() }
        val windowId = args.optString("window_id", "").trim().takeIf { it.isNotBlank() }
        val overlayId = args.optString("overlay_id", "").trim().takeIf { it.isNotBlank() }
        val defaultBrush = DrawBrush.fromWire(args.optString("brush", ""), DrawBrush.MARKER)

        if (action.isBlank()) {
            return ToolExecutionOutput(false, "Missing required 'action' parameter for modify_drawing.")
        }

        if (action == "restore") {
            return restoreArchivedDrawing(targetArg = targetArg, windowId = windowId, overlayId = overlayId)
        }

        // Seamless 5-minute auto-restore on edit actions so recently expired screen drawings never hit a cliff
        val autoRestoreActions = setOf("move", "scale", "rotate", "restyle", "delete", "add", "batch", "refine", "inspect", "pin")
        var wasAutoRestored = false
        if (action in autoRestoreActions &&
            targetArg !in setOf("image_window", "window", "canvas") &&
            windowId == null &&
            visualOverlayManager.activeDrawShapes(overlayId).isEmpty()
        ) {
            val hasActiveImageCanvas = targetArg == "auto" && overlayId == null && imageCanvasManager.currentSnapshot() != null
            if (!hasActiveImageCanvas) {
                val (_, restored) = visualOverlayManager.ensureActiveOrAutoRestoreDrawing(overlayId)
                wasAutoRestored = restored
            }
        }

        val resolvedTarget = resolveTarget(
            targetArg = targetArg,
            action = action,
            shapeId = shapeId,
            shapeIds = shapeIds,
            group = group,
            windowId = windowId,
            overlayId = overlayId
        )

        val result = when (action) {
            "refine" -> {
                val prompt = args.optString("prompt", "").trim()
                if (prompt.isBlank()) {
                    return ToolExecutionOutput(false, "Provide a non-empty 'prompt' describing how to visually refine the drawing for action='refine'.")
                }
                val complexity = args.optString("complexity", "auto").trim().ifBlank { "auto" }
                refineDrawingWithVision(
                    target = resolvedTarget,
                    prompt = prompt,
                    defaultBrush = defaultBrush,
                    complexity = complexity,
                    windowId = windowId,
                    overlayId = overlayId
                )
            }

            "inspect" -> {
                val question = args.optString("question", "").trim()
                    .ifBlank { args.optString("prompt", "").trim() }
                    .ifBlank { "Inspect the current finished drawing over the screen/image, check alignment, clarity, and completeness, and describe what is drawn." }
                inspectDrawingWithVision(
                    target = resolvedTarget,
                    question = question,
                    windowId = windowId,
                    overlayId = overlayId
                )
            }

            "pin", "unpin" -> {
                val wantPinned = action == "pin"
                val (ok, msg) = visualOverlayManager.setPinned(overlayId = overlayId, pinned = wantPinned)
                val data = JSONObject()
                    .put("action", action)
                    .put("target", "screen")
                    .put("pinned", wantPinned)
                ToolExecutionOutput(ok, msg, data)
            }

            "promote_to_window" -> promoteScreenDrawingToWindow(overlayId)

            "list_shapes" -> listShapes(targetArg, resolvedTarget, windowId, overlayId)

            "undo" -> if (resolvedTarget == "image_window") {
                val res = imageCanvasManager.undo(windowId)
                ToolExecutionOutput(
                    res.ok,
                    res.message,
                    JSONObject()
                        .put("action", "undo")
                        .put("target", "image_window")
                        .put("undo_depth", res.snapshot?.undoDepth ?: 0)
                        .put("redo_depth", res.snapshot?.redoDepth ?: 0)
                )
            } else {
                val (ok, msg) = visualOverlayManager.undo()
                ToolExecutionOutput(
                    ok,
                    msg,
                    JSONObject()
                        .put("action", "undo")
                        .put("target", "screen")
                        .put("undo_depth", visualOverlayManager.undoDepth)
                        .put("redo_depth", visualOverlayManager.redoDepth)
                )
            }

            "redo" -> if (resolvedTarget == "image_window") {
                val res = imageCanvasManager.redo(windowId)
                ToolExecutionOutput(
                    res.ok,
                    res.message,
                    JSONObject()
                        .put("action", "redo")
                        .put("target", "image_window")
                        .put("undo_depth", res.snapshot?.undoDepth ?: 0)
                        .put("redo_depth", res.snapshot?.redoDepth ?: 0)
                )
            } else {
                val (ok, msg) = visualOverlayManager.redo()
                ToolExecutionOutput(
                    ok,
                    msg,
                    JSONObject()
                        .put("action", "redo")
                        .put("target", "screen")
                        .put("undo_depth", visualOverlayManager.undoDepth)
                        .put("redo_depth", visualOverlayManager.redoDepth)
                )
            }

            "move", "scale", "rotate", "restyle", "delete" -> {
                val patch = buildPatchFromArgs(action, shapeId, shapeIds, group, args)
                    ?: return ToolExecutionOutput(false, "Provide valid parameters for modify_drawing action='$action'.")
                applyPatchesToTarget(
                    target = resolvedTarget,
                    action = action,
                    patches = listOf(patch),
                    defaultBrush = defaultBrush,
                    windowId = windowId,
                    overlayId = overlayId
                )
            }

            "batch" -> {
                val patchesRaw = extractVisualArgString(args, "patches_json", "patches", "edits")
                val patches = DrawingStudioHelper.parsePatchesArrayJson(patchesRaw)
                if (patches.isEmpty()) {
                    return ToolExecutionOutput(
                        false,
                        "Provide a valid 'patches_json' JSON array of patch objects for modify_drawing action='batch'."
                    )
                }
                applyPatchesToTarget(
                    target = resolvedTarget,
                    action = "batch",
                    patches = patches,
                    defaultBrush = defaultBrush,
                    windowId = windowId,
                    overlayId = overlayId
                )
            }

            "add" -> {
                val shapesRaw = extractVisualArgString(args, "shapes_json", "shapes", "shape")
                val shapeObjs = parseShapeObjectsForAdd(shapesRaw)
                if (shapeObjs.isEmpty()) {
                    return ToolExecutionOutput(false, "Provide valid 'shapes_json' (JSON shape object or array) for modify_drawing action='add'.")
                }
                val patches = shapeObjs.map { DrawingShapePatch(action = "add", shapeJson = it) }
                if (resolvedTarget == "screen" && visualOverlayManager.activeDrawShapes(overlayId).isEmpty()) {
                    val parsed = VisualOverlayParser.parseDrawShapes(JSONArray(shapeObjs).toString(), defaultBrush)
                    if (parsed.isEmpty()) {
                        return ToolExecutionOutput(false, "Could not parse valid shapes to add on screen.")
                    }
                    val item = VisualOverlayItem(
                        id = overlayId ?: "draw_${UUID.randomUUID().toString().take(8)}",
                        kind = VisualOverlayKind.DRAW,
                        title = "Drawing",
                        shapes = parsed,
                        durationSec = DrawOnScreenTool.DEFAULT_DRAW_DURATION_SEC
                    )
                    val shown = visualOverlayManager.show(item, replace = false)
                    val ids = shown.shapes.map { it.id }
                    val idsNote = DrawingStudioHelper.formatShapeIdsSummary(ids)
                    return ToolExecutionOutput(
                        true,
                        "Added ${shown.shapes.size} shape${if (shown.shapes.size == 1) "" else "s"} on screen [overlay_id=${shown.id}].$idsNote",
                        JSONObject()
                            .put("action", "add")
                            .put("target", "screen")
                            .put("overlay_id", shown.id)
                            .put("modified_count", shown.shapes.size)
                            .put("shape_ids", JSONArray(ids))
                    )
                }
                applyPatchesToTarget(
                    target = resolvedTarget,
                    action = "add",
                    patches = patches,
                    defaultBrush = defaultBrush,
                    windowId = windowId,
                    overlayId = overlayId
                )
            }

            else -> ToolExecutionOutput(
                false,
                "Unknown modify_drawing action '$action'. Supported: refine, inspect, move, scale, rotate, restyle, delete, add, batch, undo, redo, pin, unpin, promote_to_window, restore, list_shapes."
            )
        }
        return if (wasAutoRestored && result.success) {
            val enriched = (result.data ?: JSONObject()).put("auto_restored", true)
            result.copy(data = enriched)
        } else {
            result
        }
    }

    private fun resolveTarget(
        targetArg: String,
        action: String,
        shapeId: String,
        shapeIds: List<String> = emptyList(),
        group: String? = null,
        windowId: String?,
        overlayId: String?
    ): String {
        if (targetArg == "screen") return "screen"
        if (targetArg == "image_window" || targetArg == "window" || targetArg == "canvas") return "image_window"
        if (windowId != null) return "image_window"
        if (overlayId != null) return "screen"
        if (action in setOf("pin", "unpin", "promote_to_window")) return "screen"

        val windowSnap = imageCanvasManager.currentSnapshot()
        val windowShapes = if (windowSnap != null) imageCanvasManager.listVectorShapes() else emptyList()
        val screenShapes = visualOverlayManager.activeDrawShapes()

        val hasSpecificSelector = (shapeId.isNotBlank() && !DrawingStudioHelper.isAllShapeTarget(shapeId)) ||
            shapeIds.isNotEmpty() || !group.isNullOrBlank()
        if (hasSpecificSelector) {
            val inWindow = DrawingStudioHelper.findMatchingNormalizedIndices(windowShapes, shapeId, shapeIds, group).isNotEmpty()
            val inScreen = DrawingStudioHelper.findMatchingDrawIndices(screenShapes, shapeId, shapeIds, group).isNotEmpty()
            if (inWindow && !inScreen) return "image_window"
            if (inScreen && !inWindow) return "screen"
        }

        return when {
            action in setOf("undo", "redo") -> {
                if (windowSnap != null && (windowSnap.canUndo || windowSnap.canRedo) && !visualOverlayManager.canUndo && !visualOverlayManager.canRedo) {
                    "image_window"
                } else if (screenShapes.isNotEmpty() || visualOverlayManager.canUndo || visualOverlayManager.canRedo) {
                    "screen"
                } else if (windowSnap != null) {
                    "image_window"
                } else {
                    "screen"
                }
            }
            screenShapes.isNotEmpty() && windowShapes.isEmpty() -> "screen"
            windowShapes.isNotEmpty() && screenShapes.isEmpty() -> "image_window"
            windowSnap != null && screenShapes.isEmpty() -> "image_window"
            else -> "screen"
        }
    }

    private fun restoreArchivedDrawing(
        targetArg: String,
        windowId: String?,
        overlayId: String?
    ): ToolExecutionOutput {
        val preferWindow = targetArg in setOf("image_window", "window", "canvas") || windowId != null
        val preferScreen = targetArg == "screen" || overlayId != null

        fun tryRestoreScreen(): ToolExecutionOutput? {
            val restored = visualOverlayManager.restoreLastDrawing() ?: return null
            val ids = restored.shapes.map { it.id }
            val idsNote = DrawingStudioHelper.formatShapeIdsSummary(ids)
            return ToolExecutionOutput(
                true,
                "Restored last screen drawing '${restored.title.ifBlank { "Drawing" }}' (${restored.shapes.size} shape${if (restored.shapes.size == 1) "" else "s"}) [overlay_id=${restored.id}].$idsNote",
                JSONObject()
                    .put("action", "restore")
                    .put("target", "screen")
                    .put("overlay_id", restored.id)
                    .put("restored_count", restored.shapes.size)
                    .put("shape_ids", JSONArray(ids))
            )
        }

        fun tryRestoreWindow(): ToolExecutionOutput? {
            if (!imageCanvasManager.hasArchivedSession) return null
            val res = imageCanvasManager.restoreLastClosed()
            if (!res.ok || res.snapshot == null) return null
            val s = res.snapshot
            return ToolExecutionOutput(
                true,
                res.message,
                JSONObject()
                    .put("action", "restore")
                    .put("target", "image_window")
                    .put("window_id", s.windowId)
                    .put("restored_count", s.vectorLayers.size)
                    .put("shape_ids", JSONArray(s.vectorShapeIds))
            )
        }

        if (preferWindow) {
            return tryRestoreWindow()
                ?: ToolExecutionOutput(false, "No recently closed floating Image Canvas drawing to restore.")
        }
        if (preferScreen) {
            return tryRestoreScreen()
                ?: ToolExecutionOutput(false, "No archived screen drawing available to restore.")
        }

        // Auto target: restore archived screen drawing if screen is currently clear, else closed image canvas
        if (visualOverlayManager.activeDrawShapes().isEmpty() && visualOverlayManager.lastArchivedDrawItem != null) {
            tryRestoreScreen()?.let { return it }
        }
        if (imageCanvasManager.currentSnapshot() == null && imageCanvasManager.hasArchivedSession) {
            tryRestoreWindow()?.let { return it }
        }
        tryRestoreScreen()?.let { return it }
        tryRestoreWindow()?.let { return it }
        return ToolExecutionOutput(false, "No dismissed, expired, or closed drawing is available to restore.")
    }

    private suspend fun buildCompositeDrawingJpeg(
        target: String,
        windowId: String?,
        overlayId: String?,
        modelTier: ModelTier = ModelTier.FAST,
        forceRescan: Boolean = false
    ): Triple<ByteArray?, String, String> {
        if (target == "image_window") {
            val snap = imageCanvasManager.currentSnapshot()
                ?: return Triple(null, "", "No active floating Image Canvas window found.")
            if (windowId != null && snap.windowId != windowId) {
                return Triple(null, "", "No active image canvas window matched '$windowId'.")
            }
            val shapes = imageCanvasManager.listVectorShapes(windowId)
            val shapesJson = DrawingStudioHelper.serializeNormalizedShapesCompactForVision(shapes)
            val composite = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val baseJpeg = ImageCanvasEngine.encodeJpegForVision(snap.rasterBaseBytes) ?: snap.rasterBaseBytes
                val currentJpeg = ImageCanvasEngine.encodeJpegForVision(snap.currentBytes) ?: snap.currentBytes
                if (shapes.isNotEmpty()) {
                    ImageCanvasEngine.renderShapesPreviewForVerification(baseJpeg, shapes)
                        ?: ImageCanvasEngine.overlayCalibrationGridJpeg(currentJpeg, lightEdgeTicksOnly = true)
                } else {
                    ImageCanvasEngine.overlayCalibrationGridJpeg(currentJpeg, lightEdgeTicksOnly = true)
                }
            }
            return Triple(composite, shapesJson, "")
        }

        val activeShapes = visualOverlayManager.activeDrawShapes(overlayId)
        if (activeShapes.isEmpty()) {
            return Triple(null, "", "No active screen drawing found. Call action='restore' first if the drawing expired or was dismissed.")
        }

        val fgPkg = JarvisAccessibilityService.currentForegroundPackage
        val cachedClean = if (!forceRescan) {
            visualOverlayManager.getCachedCleanScreenJpeg(currentForegroundPkg = fgPkg)
        } else null

        val screenBytes: ByteArray?
        val capMsg: String
        if (cachedClean != null && cachedClean.isNotEmpty()) {
            screenBytes = cachedClean
            capMsg = "cached"
            runCatching { android.util.Log.i("ModifyDrawing", "Reused cached clean screen BG (${cachedClean.size / 1024} KB, fg=$fgPkg)") }
        } else {
            val capDim = if (modelTier == ModelTier.FAST) DrawOnScreenTool.FAST_DRAW_VISION_DIMENSION else ImageCanvasEngine.MAX_VISION_DIMENSION
            val capQuality = if (modelTier == ModelTier.FAST) DrawOnScreenTool.FAST_DRAW_JPEG_QUALITY else ImageCanvasEngine.VISION_JPEG_QUALITY
            val (freshBytes, msg) = visualOverlayManager.withOverlaysTemporarilyHidden {
                imageCanvasManager.withTemporarilyHidden {
                    if (screenCaptureOverride != null) {
                        screenCaptureOverride.invoke()
                    } else {
                        val a11y = JarvisAccessibilityService.instance
                        if (a11y == null) {
                            null to "J.A.R.V.I.S. Phone Pilot (Accessibility Service) is offline. Enable it to visually inspect or refine screen drawings."
                        } else {
                            prepareScreenForPilot()
                            delay(90L)
                            a11y.captureScreenJpeg(maxDimension = capDim, quality = capQuality)
                        }
                    }
                }
            }
            screenBytes = freshBytes
            capMsg = msg
            if (freshBytes != null && freshBytes.isNotEmpty()) {
                visualOverlayManager.cacheCleanScreenJpeg(freshBytes, fgPkg)
            }
        }
        if (screenBytes == null || screenBytes.isEmpty()) {
            return Triple(null, "", capMsg)
        }
        val normShapes = activeShapes.map { DrawingStudioHelper.drawShapeToNormalizedCanvasShape(it) }
        val shapesJson = DrawingStudioHelper.serializeShapesCompactForVision(activeShapes)
        val composite = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            ImageCanvasEngine.renderShapesPreviewForVerification(screenBytes, normShapes) ?: screenBytes
        }
        return Triple(composite, shapesJson, "")
    }

    private fun shouldForceScreenRescan(prompt: String): Boolean {
        val lower = prompt.lowercase()
        return lower.contains("re-scan") ||
            lower.contains("rescan") ||
            lower.contains("screen changed") ||
            lower.contains("new screen") ||
            lower.contains("neu scannen") ||
            lower.contains("bildschirm hat sich geändert") ||
            lower.contains("bildschirm hat sich geaendert")
    }

    private fun isSimpleRefineRequest(prompt: String): Boolean {
        val lower = prompt.lowercase()
        if (lower.length > 120) return false
        val structuralCues = listOf(
            "redraw", "from scratch", "replace everything", "worksheet", "diagram", "flowchart",
            "circuit", "blueprint", "portrait", "completely different", "komplett neu"
        )
        return structuralCues.none { lower.contains(it) }
    }

    private suspend fun refineDrawingWithVision(
        target: String,
        prompt: String,
        defaultBrush: DrawBrush,
        complexity: String,
        windowId: String?,
        overlayId: String?
    ): ToolExecutionOutput {
        val settings = settingsProvider()
        if (refineVisionOverride == null && settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(false, "Gemini API key is required for Vision-guided post-drawing refinement.")
        }

        val decision = ModelRouter.route(
            text = prompt,
            settings = settings,
            taskKind = TaskKind.DRAW,
            requestedComplexity = complexity
        )

        // Instant t=0ms visual "Refining…" status feedback (HyperIsland + overlay chip), always cleared in finally
        if (target == "image_window") {
            imageCanvasManager.setStreamingStatus("refining", windowId)
        } else {
            visualOverlayManager.setStatusHint(overlayId, "refining")
        }

        try {
            val forceRescan = shouldForceScreenRescan(prompt)
            val (compositeJpeg, currentShapesJson, errMsg) = buildCompositeDrawingJpeg(
                target = target,
                windowId = windowId,
                overlayId = overlayId,
                modelTier = decision.tier,
                forceRescan = forceRescan
            )
            if (compositeJpeg == null || compositeJpeg.isEmpty()) {
                return ToolExecutionOutput(false, errMsg.ifBlank { "Unable to capture composited drawing preview for refinement." })
            }

            val systemInstruction = """
                You are J.A.R.V.I.S. Post-Drawing Vision Editor (v6.9).
                Inspect the attached composite image showing the CURRENT finished drawing overlaid onto the screen/canvas (with light 100..900 edge ticks for 0..1000 coordinate reference) along with the CURRENT shapes JSON.
                PRESERVE all existing shapes unless asked to remove or replace them. Prefer compact group patches when transforming multi-part objects.
                Return ONLY compact single-line JSON (NO prose, NO markdown fences, integer 0..1000 coords):
                - Surgical patches (preferred): {"ok":false,"summary":"brief note","patches":[...]}
                  Supported patch objects (target via "shape_id", "shape_ids":[...], "group":"...", or "shape_id":"all"):
                  * {"action":"move","group":"top_hat","dx":0,"dy":-25} or {"action":"move","shape_id":"<id>|all","x":500,"y":300}
                  * {"action":"scale","group":"top_hat","scale_factor":1.25}
                  * {"action":"rotate","group":"top_hat","angle_deg":12} (positive=clockwise/right, negative=counter-clockwise/left)
                  * {"action":"restyle","shape_id":"<id>|all","color":"cyan","brush":"neon","stroke_width":6,"opacity":0.9,"rotation":10,"fill":true,"text":"updated"}
                  * {"action":"delete","group":"mustache"} or {"action":"delete","shape_id":"<id>|all"}
                  * {"action":"add","shape":{"type":"arrow|rect|circle|freehand|text|textbox|callout|polygon|star|bracket|badge_icon|svg_path","id":"...","group":"...","color":"...",...}}
                - Full replacement (ONLY if geometry must be redrawn from scratch): {"ok":false,"summary":"brief note","replace_all":[...]}
                - Already matches with no changes needed: {"ok":true,"summary":"brief note"}
            """.trimIndent()

            val userTask = buildString {
                appendLine("Refinement request: $prompt")
                appendLine("Target surface: $target")
                appendLine("Current shapes JSON (0..1000 space): $currentShapesJson")
                appendLine("Return ONLY compact JSON patches (or replace_all) that fulfill the request cleanly while preserving untouched parts.")
            }

            val refineThinking = when {
                decision.tier == ModelTier.FAST && isSimpleRefineRequest(prompt) -> ThinkingLevel.MINIMAL.apiValue
                else -> ThinkingLevel.LOW.apiValue
            }
            val refineMaxTokens = if (decision.tier == ModelTier.FAST) 2048 else 4096

            val rawResponse = try {
                if (refineVisionOverride != null) {
                    refineVisionOverride.invoke(decision, compositeJpeg, userTask, systemInstruction)
                } else {
                    val client = GeminiLlmClient(
                        apiKey = settings.geminiApiKey,
                        model = decision.model,
                        thinkingLevel = refineThinking
                    )
                    client.deepThink(
                        task = userTask,
                        imagesJpeg = listOf("Composited finished drawing with 100..900 coordinate edge ticks" to compositeJpeg),
                        systemInstruction = systemInstruction,
                        maxOutputTokens = refineMaxTokens,
                        temperature = 0.2,
                        responseMimeType = "application/json"
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                return ToolExecutionOutput(false, "Vision post-drawing refine (${decision.model}) failed: ${err.message ?: "unknown error"}")
            }

            val critique = DrawingStudioHelper.parseVerificationCritique(rawResponse)
            if (critique.ok) {
                val note = critique.notes.ifBlank { "Current drawing already matches the request." }
                return ToolExecutionOutput(
                    true,
                    "Refinement verified via ${decision.model}: $note",
                    JSONObject()
                        .put("action", "refine")
                        .put("target", target)
                        .put("model_used", decision.model)
                        .put("tier", decision.tier.name.lowercase())
                        .put("modified_count", 0)
                        .put("notes", note)
                )
            }

            val replaceArr = critique.replaceAllArray
            if (replaceArr != null && replaceArr.length() > 0) {
                return if (target == "image_window") {
                    val layers = buildList {
                        for (i in 0 until replaceArr.length()) {
                            val o = replaceArr.optJSONObject(i) ?: continue
                            val copy = runCatching { JSONObject(o.toString()) }.getOrNull() ?: continue
                            if (!copy.has("op")) copy.put("op", "draw")
                            add(copy)
                        }
                    }
                    val res = imageCanvasManager.replaceVectorLayers(layers, defaultBrush, windowId)
                    val data = JSONObject()
                        .put("action", "refine")
                        .put("target", "image_window")
                        .put("model_used", decision.model)
                        .put("tier", decision.tier.name.lowercase())
                        .put("replaced_all", true)
                        .put("shape_ids", JSONArray(res.drawnShapeIds))
                        .put("notes", critique.notes)
                    res.snapshot?.let { s ->
                        data.put("window_id", s.windowId)
                            .put("revision", s.revision)
                            .put("undo_depth", s.undoDepth)
                            .put("redo_depth", s.redoDepth)
                    }
                    val noteSuffix = if (critique.notes.isNotBlank()) " (${critique.notes})" else ""
                    ToolExecutionOutput(res.ok, "${res.message}$noteSuffix", data)
                } else {
                    val parsedShapes = VisualOverlayParser.parseDrawShapes(replaceArr.toString(), defaultBrush)
                    if (parsedShapes.isEmpty()) {
                        return ToolExecutionOutput(false, "Vision refine returned replace_all with no valid shapes.")
                    }
                    val (count, ids) = visualOverlayManager.replaceDrawShapes(overlayId, parsedShapes)
                    if (count <= 0) {
                        return ToolExecutionOutput(false, "Unable to replace active screen drawing shapes.")
                    }
                    val idsNote = DrawingStudioHelper.formatShapeIdsSummary(ids)
                    val noteSuffix = if (critique.notes.isNotBlank()) " — ${critique.notes}" else ""
                    ToolExecutionOutput(
                        true,
                        "Refined screen drawing via ${decision.model} (replaced with $count shape${if (count == 1) "" else "s"}).$idsNote$noteSuffix",
                        JSONObject()
                            .put("action", "refine")
                            .put("target", "screen")
                            .put("model_used", decision.model)
                            .put("tier", decision.tier.name.lowercase())
                            .put("replaced_all", true)
                            .put("modified_count", count)
                            .put("shape_ids", JSONArray(ids))
                            .put("undo_depth", visualOverlayManager.undoDepth)
                            .put("redo_depth", visualOverlayManager.redoDepth)
                            .put("notes", critique.notes)
                    )
                }
            }

            if (critique.patches.isEmpty()) {
                return ToolExecutionOutput(false, "Vision refine (${decision.model}) did not return actionable drawing patches.")
            }

            val out = applyPatchesToTarget(
                target = target,
                action = "refine",
                patches = critique.patches,
                defaultBrush = defaultBrush,
                windowId = windowId,
                overlayId = overlayId
            )
            val enrichedData = (out.data ?: JSONObject())
                .put("model_used", decision.model)
                .put("tier", decision.tier.name.lowercase())
                .put("patch_count", critique.patches.size)
                .put("notes", critique.notes)
            val noteSuffix = if (critique.notes.isNotBlank()) " — ${critique.notes}" else ""
            return out.copy(
                message = if (out.success) "${out.message} [via ${decision.model}]$noteSuffix" else out.message,
                data = enrichedData
            )
        } finally {
            if (target == "image_window") {
                imageCanvasManager.setStreamingStatus("", windowId)
            } else {
                visualOverlayManager.setStatusHint(overlayId, "")
            }
        }
    }

    private suspend fun inspectDrawingWithVision(
        target: String,
        question: String,
        windowId: String?,
        overlayId: String?
    ): ToolExecutionOutput {
        val settings = settingsProvider()
        if (inspectVisionOverride == null && settings.geminiApiKey.isBlank()) {
            return ToolExecutionOutput(false, "Gemini API key is required to visually inspect the drawing.")
        }

        val (compositeJpeg, currentShapesJson, errMsg) = buildCompositeDrawingJpeg(target, windowId, overlayId)
        if (compositeJpeg == null || compositeJpeg.isEmpty()) {
            return ToolExecutionOutput(false, errMsg.ifBlank { "Unable to capture composited drawing for inspection." })
        }

        val fullQuestion = buildString {
            appendLine(question)
            appendLine("Current drawing shapes JSON (0..1000 space): $currentShapesJson")
            appendLine("Answer concisely based on the composited drawing shown over the image/screen.")
        }

        val answer = try {
            if (inspectVisionOverride != null) {
                inspectVisionOverride.invoke(compositeJpeg, fullQuestion)
            } else {
                val sanitized = ModelRouter.sanitizeModel(settings.geminiModel, GeminiModel.HYDROGEN.apiId)
                val visionModel = if (sanitized.contains("flash-lite", ignoreCase = true)) {
                    GeminiModel.HYDROGEN.apiId
                } else sanitized
                GeminiLlmClient(apiKey = settings.geminiApiKey, model = visionModel)
                    .analyzeImage(compositeJpeg, fullQuestion)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            return ToolExecutionOutput(false, "Drawing visual inspection failed: ${err.message ?: "unknown error"}")
        }

        val shapeCount = runCatching { JSONArray(currentShapesJson).length() }.getOrDefault(0)
        return ToolExecutionOutput(
            true,
            answer,
            JSONObject()
                .put("action", "inspect")
                .put("target", target)
                .put("shape_count", shapeCount)
                .put("analysis", answer)
        )
    }

    private fun buildPatchFromArgs(
        action: String,
        shapeId: String,
        shapeIds: List<String>,
        group: String?,
        args: JSONObject
    ): DrawingShapePatch? {
        return when (action) {
            "delete" -> DrawingShapePatch(action = "delete", shapeId = shapeId, shapeIds = shapeIds, group = group)
            "move" -> {
                val dx = DrawingStudioHelper.normalizeDeltaOrCoord(optVisualDouble(args, "dx"))
                val dy = DrawingStudioHelper.normalizeDeltaOrCoord(optVisualDouble(args, "dy"))
                val x = DrawingStudioHelper.normalizeDeltaOrCoord(optVisualDouble(args, "x"))
                val y = DrawingStudioHelper.normalizeDeltaOrCoord(optVisualDouble(args, "y"))
                if (dx == null && dy == null && x == null && y == null) return null
                DrawingShapePatch(
                    action = "move",
                    shapeId = shapeId,
                    shapeIds = shapeIds,
                    group = group,
                    dx = dx,
                    dy = dy,
                    x = x,
                    y = y
                )
            }
            "scale" -> {
                val rawFactor = optVisualDouble(args, "scale_factor")
                    ?: optVisualDouble(args, "scale")
                    ?: return null
                if (rawFactor <= 0.0) return null
                DrawingShapePatch(
                    action = "scale",
                    shapeId = shapeId,
                    shapeIds = shapeIds,
                    group = group,
                    scaleFactor = rawFactor.toFloat().coerceIn(0.1f, 5.0f)
                )
            }
            "rotate" -> {
                val angleDeg = (optVisualDouble(args, "angle_deg")
                    ?: optVisualDouble(args, "degrees")
                    ?: optVisualDouble(args, "angle"))?.toFloat()
                val rotation = optVisualDouble(args, "rotation")?.toFloat()
                if (angleDeg == null && rotation == null) return null
                DrawingShapePatch(
                    action = "rotate",
                    shapeId = shapeId,
                    shapeIds = shapeIds,
                    group = group,
                    angleDeg = angleDeg,
                    rotation = rotation
                )
            }
            "restyle" -> {
                val color = args.optString("color", "").trim().takeIf { it.isNotBlank() }
                val brush = args.optString("brush", "").trim().takeIf { it.isNotBlank() }
                val strokeW = optVisualDouble(args, "stroke_width")?.toFloat()?.coerceIn(1f, 44f)
                val opacity = optVisualDouble(args, "opacity")?.toFloat()?.coerceIn(0.05f, 1f)
                val rotation = optVisualDouble(args, "rotation")?.toFloat()
                val fill = if (args.has("fill") && !args.isNull("fill")) args.optBoolean("fill") else null
                val text = if (args.has("text") && !args.isNull("text")) args.optString("text", "") else null
                if (color == null && brush == null && strokeW == null && opacity == null && rotation == null && fill == null && text == null) {
                    return null
                }
                DrawingShapePatch(
                    action = "restyle",
                    shapeId = shapeId,
                    shapeIds = shapeIds,
                    group = group,
                    color = color,
                    brush = brush,
                    strokeWidth = strokeW,
                    opacity = opacity,
                    rotation = rotation,
                    fill = fill,
                    text = text
                )
            }
            else -> null
        }
    }

    private fun parseShapeObjectsForAdd(raw: String): List<JSONObject> {
        val trimmed = VisualOverlayHtmlBuilder.stripMarkdownFences(raw).trim()
        if (trimmed.isEmpty()) return emptyList()
        return when {
            trimmed.startsWith("[") -> {
                val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return emptyList()
                buildList {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(it) }
                    }
                }
            }
            trimmed.startsWith("{") -> {
                val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return emptyList()
                val nested = obj.optJSONArray("shapes") ?: obj.optJSONArray("items")
                if (nested != null) {
                    buildList {
                        for (i in 0 until nested.length()) {
                            nested.optJSONObject(i)?.let { add(it) }
                        }
                    }
                } else {
                    listOf(obj)
                }
            }
            else -> emptyList()
        }
    }

    private suspend fun applyPatchesToTarget(
        target: String,
        action: String,
        patches: List<DrawingShapePatch>,
        defaultBrush: DrawBrush,
        windowId: String?,
        overlayId: String?
    ): ToolExecutionOutput {
        return if (target == "image_window") {
            val res = imageCanvasManager.modifyVectorLayer(
                patches = patches,
                defaultBrush = defaultBrush,
                windowId = windowId
            )
            val data = JSONObject()
                .put("action", action)
                .put("target", "image_window")
                .put("shape_ids", JSONArray(res.drawnShapeIds))
            res.snapshot?.let { s ->
                data.put("window_id", s.windowId)
                    .put("revision", s.revision)
                    .put("undo_depth", s.undoDepth)
                    .put("redo_depth", s.redoDepth)
            }
            ToolExecutionOutput(res.ok, res.message, data)
        } else {
            val (modified, remainingIds) = visualOverlayManager.modifyShapes(
                overlayId = overlayId,
                patches = patches,
                defaultBrush = defaultBrush
            )
            if (modified <= 0) {
                return ToolExecutionOutput(
                    false,
                    "No matching active screen shape found to $action. Call modify_drawing with action='list_shapes' to inspect active shape IDs."
                )
            }
            val idsNote = DrawingStudioHelper.formatShapeIdsSummary(remainingIds)
            val data = JSONObject()
                .put("action", action)
                .put("target", "screen")
                .put("modified_count", modified)
                .put("shape_ids", JSONArray(remainingIds))
                .put("undo_depth", visualOverlayManager.undoDepth)
                .put("redo_depth", visualOverlayManager.redoDepth)
            ToolExecutionOutput(
                true,
                "Applied '$action' to $modified screen shape${if (modified == 1) "" else "s"}.$idsNote",
                data
            )
        }
    }

    private fun listShapes(
        targetArg: String,
        resolvedTarget: String,
        windowId: String?,
        overlayId: String?
    ): ToolExecutionOutput {
        val screenList = if (targetArg == "auto" || resolvedTarget == "screen") {
            visualOverlayManager.listDrawShapes(overlayId)
        } else emptyList()
        val windowSnap = if (targetArg == "auto" || resolvedTarget == "image_window") {
            imageCanvasManager.currentSnapshot()
        } else null
        val windowList = if (windowSnap != null) imageCanvasManager.listVectorShapes(windowId) else emptyList()

        val shapesJson = JSONArray()
        val lines = mutableListOf<String>()
        for ((ovId, s) in screenList) {
            shapesJson.put(
                JSONObject()
                    .put("surface", "screen")
                    .put("overlay_id", ovId)
                    .put("id", s.id)
                    .put("type", s.type)
                    .put("brush", s.brush.wireName)
                    .put("color", s.color)
                    .put("label", s.label.ifBlank { s.text.take(40) })
            )
            lines.add("screen:${s.id} (${s.type}, ${s.brush.wireName}, ${s.color})")
        }
        for (s in windowList) {
            shapesJson.put(
                JSONObject()
                    .put("surface", "image_window")
                    .put("window_id", windowSnap?.windowId.orEmpty())
                    .put("id", s.id)
                    .put("type", s.type)
                    .put("brush", s.brush.wireName)
                    .put("color", s.color)
                    .put("label", s.label.ifBlank { s.text.take(40) })
            )
            lines.add("window:${s.id} (${s.type}, ${s.brush.wireName}, ${s.color})")
        }

        val msg = if (lines.isEmpty()) {
            "No editable vector shapes are currently active."
        } else {
            "Active shapes (${lines.size}): ${lines.joinToString("; ")}"
        }
        val data = JSONObject()
            .put("action", "list_shapes")
            .put("count", lines.size)
            .put("shapes", shapesJson)
            .put("shape_ids", JSONArray(screenList.map { it.second.id } + windowList.map { it.id }))
        return ToolExecutionOutput(true, msg, data)
    }

    private suspend fun promoteScreenDrawingToWindow(overlayId: String?): ToolExecutionOutput {
        val drawShapes = visualOverlayManager.activeDrawShapes(overlayId)
        if (drawShapes.isEmpty()) {
            return ToolExecutionOutput(false, "No active screen drawing to promote into a floating image window.")
        }
        val activeTitle = visualOverlayManager.activeOverlays.value
            .lastOrNull { it.kind == VisualOverlayKind.DRAW && (overlayId == null || it.id == overlayId) }
            ?.title.orEmpty()

        val (capturedBytes, capMsg) = visualOverlayManager.withOverlaysTemporarilyHidden {
            imageCanvasManager.withTemporarilyHidden {
                if (screenCaptureOverride != null) {
                    screenCaptureOverride.invoke()
                } else {
                    val a11y = JarvisAccessibilityService.instance
                    if (a11y == null) {
                        null to "J.A.R.V.I.S. Phone Pilot (Accessibility Service) is offline. Enable it to promote screen drawings into a floating image window."
                    } else {
                        prepareScreenForPilot()
                        delay(120L)
                        a11y.captureScreenJpeg(maxDimension = 1280, quality = 86)
                    }
                }
            }
        }
        if (capturedBytes == null || capturedBytes.isEmpty()) {
            return ToolExecutionOutput(false, capMsg)
        }

        val vectorLayers = drawShapes.map { DrawingStudioHelper.drawShapeToVectorJson(it) }
        val openRes = imageCanvasManager.openImage(
            imageBytes = capturedBytes,
            source = "screen",
            title = activeTitle.ifBlank { "Drawing Studio" },
            position = "center",
            widthDp = 340,
            initialVectorLayers = vectorLayers
        )
        if (!openRes.ok || openRes.snapshot == null) {
            return ToolExecutionOutput(false, openRes.message)
        }

        // Dismiss the static screen draw overlay now that its shapes live in the movable floating canvas
        if (overlayId != null) {
            visualOverlayManager.dismiss(overlayId)
        } else {
            visualOverlayManager.clearDrawOverlays()
        }

        val snap = openRes.snapshot
        val idsNote = DrawingStudioHelper.formatShapeIdsSummary(snap.vectorShapeIds)
        val msg = "Promoted ${vectorLayers.size} screen drawing shape${if (vectorLayers.size == 1) "" else "s"} into movable floating Image Canvas '${snap.title}' [window_id=${snap.windowId}].$idsNote"
        val data = JSONObject()
            .put("action", "promote_to_window")
            .put("window_id", snap.windowId)
            .put("promoted_shapes", vectorLayers.size)
            .put("shape_ids", JSONArray(snap.vectorShapeIds))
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
