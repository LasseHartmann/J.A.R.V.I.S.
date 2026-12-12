package com.jarvis.assistant

import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.assist.AmbientPillStateResolver
import com.jarvis.assistant.assist.DrawBrush
import com.jarvis.assistant.assist.ImageCanvasEngine
import com.jarvis.assistant.assist.ImageCanvasManager
import com.jarvis.assistant.assist.ImageEditOp
import com.jarvis.assistant.assist.TextBoxStyle
import com.jarvis.assistant.device.CameraPeekHelper
import com.jarvis.assistant.tools.CaptureImageWindowTool
import com.jarvis.assistant.tools.ControlImageWindowTool
import com.jarvis.assistant.tools.EditImageWindowTool
import com.jarvis.assistant.tools.ToolSpec
import com.jarvis.assistant.voice.GeminiLiveClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ImageCanvasTest {

    @Test
    fun parseOperationsJsonHandlesFencesWrappersProseTruncatedVisionOutputAndAll25PlusOps() {
        // 1. Markdown-fenced wrapper covering geometry, color/tone, filters, regions, caption, and vector draw shapes
        val fullFenced = """
            ```json
            {
              "operations": [
                {"op": "crop", "box": [100, 150, 900, 850]},
                {"op": "rotate", "degrees": 90},
                {"op": "flip", "direction": "horizontal"},
                {"op": "resize", "width": 800},
                {"op": "border", "width": 14, "color": "amber"},
                {"op": "brightness", "amount": 0.25},
                {"op": "contrast", "factor": 1.3},
                {"op": "saturation", "factor": 1.2},
                {"op": "warmth", "amount": 0.35},
                {"op": "sharpness", "amount": 0.8},
                {"op": "auto_enhance"},
                {"op": "grayscale"},
                {"op": "sepia"},
                {"op": "invert"},
                {"op": "blur", "radius": 12},
                {"op": "pixelate", "block_size": 18},
                {"op": "posterize", "levels": 6},
                {"op": "vignette", "strength": 0.6},
                {"op": "sketch"},
                {"op": "edge_detect"},
                {"op": "blur_region", "box": [200, 200, 450, 350], "radius": 20},
                {"op": "pixelate_region", "box": [500, 500, 750, 680], "block_size": 12},
                {"op": "redact_region", "box": [100, 700, 400, 780], "color": "#080B12", "label": "CONFIDENTIAL"},
                {"op": "spotlight_region", "box": [300, 300, 650, 650], "opacity": 0.65, "shape": "oval"},
                {"op": "caption", "text": "Stark Telemetry Snapshot", "position": "bottom"},
                {"op": "draw", "shape": "arrow", "x1": 100, "y1": 200, "x2": 500, "y2": 400, "brush": "neon", "color": "cyan"},
                {"op": "draw", "shape": "textbox", "text": "Line 1\nLine 2", "title": "Note", "x": 120, "y": 140, "width": 420, "box_style": "paper", "color": "navy"},
                {"op": "draw", "shape": "rounded_rect", "box": [150, 150, 400, 300], "fill": true, "color": "#10B981"},
                {"op": "draw", "shape": "freehand", "points": [[100, 100], [250, 200], [400, 150]], "brush": "highlighter", "color": "yellow"}
              ]
            }
            ```
        """.trimIndent()

        val rawOps = ImageCanvasEngine.parseOperationsJson(fullFenced)
        assertEquals(29, rawOps.size)
        val typed = ImageCanvasEngine.parseTypedOperations(fullFenced)
        assertEquals(29, typed.size)
        assertTrue(typed[0] is ImageEditOp.Crop)
        assertEquals(90f, (typed[1] as ImageEditOp.Rotate).degrees, 0.01f)
        assertEquals("horizontal", (typed[2] as ImageEditOp.Flip).direction)
        assertEquals(800, (typed[3] as ImageEditOp.Resize).width)
        assertEquals(14f, (typed[4] as ImageEditOp.Border).widthPx, 0.01f)
        assertTrue(typed[10] is ImageEditOp.AutoEnhance)
        assertTrue(typed[18] is ImageEditOp.Sketch && !(typed[18] as ImageEditOp.Sketch).edgeOnly)
        assertTrue(typed[19] is ImageEditOp.Sketch && (typed[19] as ImageEditOp.Sketch).edgeOnly)
        assertEquals("CONFIDENTIAL", (typed[22] as ImageEditOp.RedactRegion).label)
        assertTrue((typed[23] as ImageEditOp.SpotlightRegion).oval)
        assertEquals("bottom", (typed[24] as ImageEditOp.Caption).position)

        val arrowDraw = (typed[25] as ImageEditOp.Draw).shapes.single()
        assertEquals("arrow", arrowDraw.type)
        assertEquals(DrawBrush.NEON, arrowDraw.brush)
        assertEquals(0.1f, arrowDraw.x1, 0.001f)
        assertEquals(0.5f, arrowDraw.x2, 0.001f)

        val tbDraw = (typed[26] as ImageEditOp.Draw).shapes.single()
        assertEquals("textbox", tbDraw.type)
        assertEquals(TextBoxStyle.PAPER, tbDraw.boxStyle)
        assertEquals("Note", tbDraw.title)
        assertEquals("Line 1\nLine 2", tbDraw.text)

        val rrectDraw = (typed[27] as ImageEditOp.Draw).shapes.single()
        assertEquals("rounded_rect", rrectDraw.type)
        assertTrue(rrectDraw.fill)

        val fhDraw = (typed[28] as ImageEditOp.Draw).shapes.single()
        assertEquals("freehand", fhDraw.type)
        assertEquals(DrawBrush.HIGHLIGHTER, fhDraw.brush)
        assertEquals(3, fhDraw.points.size)

        // 2. Truncated Vision JSON array recovery (e.g. cut off mid-JSON on token limit)
        val truncatedVision = """
            ```json
            [
              {"op":"blur_region","box":[180,220,420,310],"radius":18},
              {"op":"draw","shape":"circle","x":600,"y":450,"rx":120,"ry":120,"color":"red","label":"Target {A}"},
              {"op":"draw","shape":"freehand","points":[[100,100],[200,200],[30
        """.trimIndent()
        val recovered = ImageCanvasEngine.parseTypedOperations(truncatedVision)
        assertEquals("Should recover both complete operations before truncation", 2, recovered.size)
        assertTrue(recovered[0] is ImageEditOp.BlurRegion)
        val recCircle = (recovered[1] as ImageEditOp.Draw).shapes.single()
        assertEquals("circle", recCircle.type)
        assertEquals("Target {A}", recCircle.label)

        // 3. Prose-wrapped array + single-object shorthand + pure-JVM color parsing
        val proseWrapped = "Sure, here are the edits: [{\"op\":\"sepia\"},{\"type\":\"ellipse\",\"cx\":500,\"cy\":500,\"rx\":200,\"ry\":100,\"color\":\"#38BDF8\"}]"
        val proseTyped = ImageCanvasEngine.parseTypedOperations(proseWrapped)
        assertEquals(2, proseTyped.size)
        assertTrue(proseTyped[0] is ImageEditOp.Sepia)
        assertEquals("ellipse", (proseTyped[1] as ImageEditOp.Draw).shapes.single().type)

        assertEquals(0xFF38BDF8.toInt(), ImageCanvasEngine.parseColorArgb("#38BDF8"))
        assertEquals(0xFFEF4444.toInt(), ImageCanvasEngine.parseColorArgb("red"))
        assertEquals(0xFFF0B44C.toInt(), ImageCanvasEngine.parseColorArgb("amber"))
    }

    @Test
    fun computeCropRectHandlesNormalizedBoxesBox2dAndAspectRatios() {
        // 1. [x1, y1, x2, y2] in 0..1000
        val r1 = ImageCanvasEngine.computeCropRect(1000, 800, box = doubleArrayOf(100.0, 250.0, 600.0, 750.0))
        assertNotNull(r1)
        assertEquals(100, r1!!.left)
        assertEquals(200, r1.top)
        assertEquals(500, r1.width)
        assertEquals(400, r1.height)

        // 2. [x1, y1, x2, y2] in 0..1 with inverted corners
        val r2 = ImageCanvasEngine.computeCropRect(1000, 1000, box = doubleArrayOf(0.8, 0.9, 0.2, 0.1))
        assertNotNull(r2)
        assertEquals(200, r2!!.left)
        assertEquals(100, r2.top)
        assertEquals(600, r2.width)
        assertEquals(800, r2.height)

        // 3. Gemini box_2d [ymin, xmin, ymax, xmax]
        val r3 = ImageCanvasEngine.computeCropRect(
            1000, 500,
            box = doubleArrayOf(200.0, 100.0, 600.0, 700.0),
            boxIsYMinFirst = true
        )
        assertNotNull(r3)
        assertEquals(100, r3!!.left)
        assertEquals(100, r3.top)
        assertEquals(600, r3.width)
        assertEquals(200, r3.height)

        // 4. Aspect ratios: 1:1, 16:9, 4:3, 9:16
        val sq = ImageCanvasEngine.computeCropRect(1600, 900, aspect = "1:1")!!
        assertEquals(900, sq.width)
        assertEquals(900, sq.height)
        assertEquals(350, sq.left)
        assertEquals(0, sq.top)

        val wide = ImageCanvasEngine.computeCropRect(1000, 1000, aspect = "16:9")!!
        assertEquals(1000, wide.width)
        assertEquals(563, wide.height)

        val fourThree = ImageCanvasEngine.computeCropRect(1600, 900, aspect = "4:3")!!
        assertEquals(1200, fourThree.width)
        assertEquals(900, fourThree.height)

        val tall = ImageCanvasEngine.computeCropRect(1600, 900, aspect = "9:16")!!
        assertEquals(506, tall.width)
        assertEquals(900, tall.height)

        assertNull(ImageCanvasEngine.computeCropRect(1000, 1000, box = null, aspect = "invalid"))
    }

    @Test
    fun clampWindowBoundsAndResizeClampingKeepWindowInsideScreenSafeBounds() {
        val density = 3f
        val screenW = 1080
        val screenH = 2400
        val minW = (ImageCanvasEngine.MIN_WINDOW_WIDTH_DP * density).toInt() // 630
        val minH = (ImageCanvasEngine.MIN_WINDOW_HEIGHT_DP * density).toInt() // 570
        val maxW = screenW - (16 * density).toInt() // 1032
        val maxH = (screenH * 0.80f).toInt() // 1920

        // Too small + negative off-screen coordinates clamp cleanly
        val small = ImageCanvasEngine.clampWindowBounds(
            xPx = -200, yPx = -50, widthPx = 100, heightPx = 80,
            screenWidthPx = screenW, screenHeightPx = screenH,
            minWidthPx = minW, minHeightPx = minH, maxWidthPx = maxW, maxHeightPx = maxH,
            topInsetPx = 96, bottomInsetPx = 72, edgeMarginPx = 24
        )
        assertEquals(minW, small.widthPx)
        assertEquals(minH, small.heightPx)
        assertEquals(24, small.xPx)
        assertEquals(120, small.yPx)

        // Too huge + far bottom-right clamp cleanly
        val huge = ImageCanvasEngine.clampWindowBounds(
            xPx = 5000, yPx = 5000, widthPx = 2500, heightPx = 3000,
            screenWidthPx = screenW, screenHeightPx = screenH,
            minWidthPx = minW, minHeightPx = minH, maxWidthPx = maxW, maxHeightPx = maxH,
            topInsetPx = 96, bottomInsetPx = 72, edgeMarginPx = 24
        )
        assertEquals(maxW, huge.widthPx)
        assertEquals(maxH, huge.heightPx)
        assertTrue(huge.xPx + huge.widthPx <= screenW)
        assertTrue(huge.yPx + huge.heightPx <= screenH - 72)

        // Anchor positions resolve accurately
        val topLeft = ImageCanvasEngine.resolvePositionBounds(
            "top_left", 750, 750, screenW, screenH, minW, minH, maxW, maxH, topInsetPx = 96, bottomInsetPx = 72, edgeMarginPx = 24
        )
        assertEquals(24, topLeft.xPx)
        assertEquals(120, topLeft.yPx)

        val bottomRight = ImageCanvasEngine.resolvePositionBounds(
            "bottom_right", 750, 750, screenW, screenH, minW, minH, maxW, maxH, topInsetPx = 96, bottomInsetPx = 72, edgeMarginPx = 24
        )
        assertEquals(screenW - 750 - 24, bottomRight.xPx)
        assertEquals(screenH - 72 - 750 - 24, bottomRight.yPx)
    }

    @Test
    fun managerEnforces20StepUndoRedoResetAndBoundsInvariants() = runTest {
        var stepCounter = 0
        val manager = ImageCanvasManager(
            workerDispatcher = Dispatchers.Unconfined,
            screenMetricsProvider = {
                ImageCanvasManager.ScreenMetricsSnapshot(1080, 2400, 3f, 96, 72)
            },
            editBytesProcessor = { before, ops, _, _ ->
                val typed = ops.mapNotNull { ImageCanvasEngine.parseSingleTypedOp(it) }
                if (typed.isEmpty()) null
                else {
                    stepCounter++
                    val next = before + byteArrayOf(stepCounter.toByte())
                    next to typed.map { it.opName }
                }
            },
            imageDimensionDecoder = { bytes -> (800 + bytes.size) to 600 }
        )

        val orig = byteArrayOf(10, 20, 30)
        val opened = manager.openImage(orig, source = "camera", cameraLens = "front", title = "Test Shot")
        assertTrue(opened.ok)
        val initSnap = manager.currentSnapshot()!!
        assertEquals(1, initSnap.revision)
        assertEquals(0, initSnap.undoDepth)
        assertEquals(0, initSnap.redoDepth)
        assertEquals("front", initSnap.cameraLens)

        // Apply 25 edits -> undo stack must cap strictly at 20
        for (i in 1..25) {
            val res = manager.applyOperations(listOf(JSONObject().put("op", "brightness").put("amount", 0.05)))
            assertTrue(res.ok)
        }
        val after25 = manager.currentSnapshot()!!
        assertEquals(26, after25.revision)
        assertEquals(ImageCanvasManager.MAX_HISTORY_DEPTH, after25.undoDepth)
        assertEquals(0, after25.redoDepth)
        assertEquals(28, after25.currentBytes.size) // 3 orig + 25 edits

        // Undo twice -> redoDepth becomes 2, bytes shrink by 2
        assertTrue(manager.undo().ok)
        assertTrue(manager.undo().ok)
        val afterUndo = manager.currentSnapshot()!!
        assertEquals(18, afterUndo.undoDepth)
        assertEquals(2, afterUndo.redoDepth)
        assertEquals(26, afterUndo.currentBytes.size)

        // Redo once -> redoDepth becomes 1
        assertTrue(manager.redo().ok)
        val afterRedo = manager.currentSnapshot()!!
        assertEquals(19, afterRedo.undoDepth)
        assertEquals(1, afterRedo.redoDepth)
        assertEquals(27, afterRedo.currentBytes.size)

        // New edit clears redo stack
        assertTrue(manager.applyOperations(listOf(JSONObject().put("op", "sepia"))).ok)
        assertEquals(0, manager.currentSnapshot()!!.redoDepth)

        // Reset restores original bytes and stays undoable
        val resetRes = manager.reset()
        assertTrue(resetRes.ok)
        assertArrayEquals(orig, manager.currentSnapshot()!!.currentBytes)
        assertTrue(manager.currentSnapshot()!!.canUndo)
        assertTrue(manager.undo().ok)
        assertEquals(28, manager.currentSnapshot()!!.currentBytes.size)

        // Move, Resize, Minimize, Expand, Close
        val moved = manager.moveWindow(position = "bottom_left")
        assertTrue(moved.ok)
        assertTrue(moved.snapshot!!.xPx <= 60)

        val resized = manager.resizeWindow(sizePreset = "small")
        assertTrue(resized.ok)
        assertEquals((225 * 3f).toInt(), resized.snapshot!!.widthPx)

        assertTrue(manager.setMinimized(true).snapshot!!.minimized)
        assertFalse(manager.setMinimized(false).snapshot!!.minimized)

        assertTrue(manager.close())
        assertNull(manager.currentSnapshot())
        assertFalse(manager.undo().ok)
    }

    @Test
    fun allThreeToolsVerifyContractsVisionGuidedEditAndControlActions() = runTest {
        val manager = ImageCanvasManager(
            workerDispatcher = Dispatchers.Unconfined,
            screenMetricsProvider = {
                ImageCanvasManager.ScreenMetricsSnapshot(1080, 2400, 3f, 96, 72)
            },
            editBytesProcessor = { before, ops, _, _ ->
                val typed = ops.mapNotNull { ImageCanvasEngine.parseSingleTypedOp(it) }
                if (typed.isEmpty()) null else (before + byteArrayOf(99)) to typed.map { it.opName }
            },
            imageDimensionDecoder = { _ -> 1080 to 1440 }
        )

        val settings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.FLASH_LITE_35.apiId,
            strongModel = GeminiModel.NEON.apiId
        )

        var lastLensCaptured = ""
        val captureTool = CaptureImageWindowTool(
            context = null,
            imageCanvasManager = manager,
            settingsProvider = { settings },
            cameraCaptureOverride = { lens ->
                lastLensCaptured = lens
                byteArrayOf(1, 2, 3, 4) to "ok"
            },
            screenCaptureOverride = { byteArrayOf(5, 6, 7, 8) to "ok" },
            visionAnalyzeOverride = { _, q -> "Analysis for: $q" }
        )

        val routedModels = mutableListOf<String>()
        val editTool = EditImageWindowTool(
            imageCanvasManager = manager,
            settingsProvider = { settings },
            visionEditGeneratorOverride = { decision, _, _, _ ->
                routedModels.add("${decision.model}:${decision.tier}")
                """[{"op":"blur_region","box":[100,100,300,200]},{"op":"draw","shape":"circle","x":500,"y":500,"rx":100,"ry":100,"color":"red"}]"""
            }
        )

        val controlTool = ControlImageWindowTool(
            context = null,
            imageCanvasManager = manager,
            settingsProvider = { settings },
            visionAnalyzeOverride = { _, q -> "Inspected: $q" }
        )

        // 1. Verify exact specs, names, risk, and parameters
        assertEquals("capture_image_window", captureTool.spec.name)
        assertEquals(RiskLevel.SAFE, captureTool.spec.defaultRisk)
        assertEquals(
            setOf("source", "camera", "region_box", "title", "position", "width", "height", "window_id", "analyze_prompt"),
            captureTool.spec.params.map { it.name }.toSet()
        )
        assertTrue(captureTool.spec.params.first { it.name == "source" }.required)

        assertEquals("edit_image_window", editTool.spec.name)
        assertEquals(RiskLevel.SAFE, editTool.spec.defaultRisk)
        assertEquals(
            setOf("operations_json", "prompt", "brush", "complexity", "verify", "mode", "window_id"),
            editTool.spec.params.map { it.name }.toSet()
        )

        assertEquals("control_image_window", controlTool.spec.name)
        assertEquals(RiskLevel.SAFE, controlTool.spec.defaultRisk)
        assertEquals(
            setOf("action", "window_id", "position", "size", "x", "y", "width", "height", "filename", "question"),
            controlTool.spec.params.map { it.name }.toSet()
        )
        val actionParam = controlTool.spec.params.first { it.name == "action" }
        assertTrue(actionParam.required)
        assertEquals(
            listOf("move", "resize", "undo", "redo", "reset", "save", "inspect", "close", "close_all"),
            actionParam.enumValues
        )

        // 2. Capture front camera + immediate analyze_prompt
        val capFront = captureTool.execute(
            JSONObject()
                .put("source", "camera")
                .put("camera", "front")
                .put("title", "Selfie Check")
                .put("analyze_prompt", "Is lighting good?")
        )
        assertTrue(capFront.success)
        assertEquals("front", lastLensCaptured)
        assertTrue(capFront.message.contains("Analysis for: Is lighting good?"))
        val winId = capFront.data!!.getString("window_id")

        // 3. Direct operations_json edit
        val directEdit = editTool.execute(
            JSONObject()
                .put("window_id", winId)
                .put("operations_json", """[{"op":"auto_enhance"},{"op":"caption","text":"Ready"}]""")
        )
        assertTrue(directEdit.success)
        assertEquals(2, directEdit.data!!.getInt("applied_count"))
        assertEquals(2, directEdit.data!!.getInt("revision"))

        // 4. Vision-guided prompt edit (auto-routed via ModelRouter v6.3.0 fast-path: everyday person/face mark -> Hydrogen LOW)
        val visionEdit = editTool.execute(
            JSONObject()
                .put("prompt", "Blur the badge and circle the person's face in red")
                .put("brush", "marker")
        )
        assertTrue(visionEdit.success)
        assertEquals("gemini-4-hydrogen", visionEdit.data!!.getString("model_used"))
        assertEquals("LOW", visionEdit.data!!.getString("thinking_level"))
        assertEquals(2, visionEdit.data!!.getInt("applied_count"))
        assertEquals(3, visionEdit.data!!.getInt("revision"))
        assertEquals("gemini-4-hydrogen:FAST", routedModels.last())

        // 5. Control tool: move, resize, inspect, undo, redo, reset, close
        assertTrue(controlTool.execute(JSONObject().put("action", "move").put("position", "center")).success)
        assertTrue(controlTool.execute(JSONObject().put("action", "resize").put("width", 320).put("height", 360)).success)
        val inspect = controlTool.execute(JSONObject().put("action", "inspect").put("question", "What changed?"))
        assertTrue(inspect.success)
        assertEquals("Inspected: What changed?", inspect.message)
        assertTrue(controlTool.execute(JSONObject().put("action", "undo")).success)
        assertTrue(controlTool.execute(JSONObject().put("action", "redo")).success)
        assertTrue(controlTool.execute(JSONObject().put("action", "reset")).success)
        assertTrue(controlTool.execute(JSONObject().put("action", "close_all")).success)
        assertNull(manager.currentSnapshot())

        // 6. Screen capture with region_box
        val capScreen = captureTool.execute(
            JSONObject()
                .put("source", "screen")
                .put("region_box", "[100, 100, 900, 800]")
        )
        assertTrue(capScreen.success)
        assertEquals("screen", capScreen.data!!.getString("source"))
    }

    @Test
    fun cameraLensHelperWiringPersonaLiveCurationAndVersion590Verified() {
        // 1. CameraPeekHelper lens normalization & JPEG orientation math
        assertEquals("front", CameraPeekHelper.normalizeLens("front"))
        assertEquals("front", CameraPeekHelper.normalizeLens("selfie"))
        assertEquals("back", CameraPeekHelper.normalizeLens("rear"))
        assertEquals("back", CameraPeekHelper.normalizeLens(null))
        assertEquals(90, CameraPeekHelper.computeJpegOrientation(90, 0, isFrontFacing = false))
        assertEquals(0, CameraPeekHelper.computeJpegOrientation(90, 90, isFrontFacing = false))
        assertEquals(270, CameraPeekHelper.computeJpegOrientation(270, 0, isFrontFacing = true))
        assertEquals(0, CameraPeekHelper.computeJpegOrientation(270, 90, isFrontFacing = true))

        // 2. Wiring in Application, AccessibilityService, ToolRegistry, build.gradle.kts
        val appSrc = File("src/main/java/com/jarvis/assistant/JarvisApplication.kt").readText()
        val a11ySrc = File("src/main/java/com/jarvis/assistant/services/JarvisAccessibilityService.kt").readText()
        val regSrc = File("src/main/java/com/jarvis/assistant/tools/ToolRegistry.kt").readText()
        val gradleSrc = File("build.gradle.kts").readText()

        assertTrue(appSrc.contains("val imageCanvasManager = ImageCanvasManager("))
        assertTrue(a11ySrc.contains("imageCanvasManager?.attachWindowHost("))
        assertTrue(a11ySrc.contains("imageCanvasManager?.detachWindowHost("))
        assertTrue(regSrc.contains("CaptureImageWindowTool("))
        assertTrue(regSrc.contains("EditImageWindowTool("))
        assertTrue(regSrc.contains("ControlImageWindowTool("))
        assertTrue(gradleSrc.contains("\"6.11.0\""))
        assertTrue(gradleSrc.contains("?: 57"))

        // 3. Persona doctrine includes all 3 image canvas tools
        val prompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery 95%",
            memories = emptyList()
        )
        assertTrue(prompt.contains("capture_image_window"))
        assertTrue(prompt.contains("edit_image_window"))
        assertTrue(prompt.contains("control_image_window"))

        // 4. Ambient pill humanization + Gemini Live tool curation within 40-tool cap
        assertEquals("Capturing image", AmbientPillStateResolver.humanizeActionLabel("Live • capture_image_window"))
        assertEquals("Editing image", AmbientPillStateResolver.humanizeActionLabel("Step 1 • edit_image_window"))
        assertEquals("Image window", AmbientPillStateResolver.humanizeActionLabel("Step 2 • control_image_window"))

        val specs = listOf(
            ToolSpec("capture_image_window", "Capture image"),
            ToolSpec("edit_image_window", "Edit image"),
            ToolSpec("control_image_window", "Control image window")
        ) + (1..55).map { ToolSpec("filler_$it", "Filler $it") }
        val selectedNames = GeminiLiveClient.selectLiveTools(specs).map { it.name }
        assertEquals(GeminiLiveClient.MAX_LIVE_TOOLS, selectedNames.size)
        assertTrue("capture_image_window" in selectedNames)
        assertTrue("edit_image_window" in selectedNames)
        assertTrue("control_image_window" in selectedNames)
    }
}
