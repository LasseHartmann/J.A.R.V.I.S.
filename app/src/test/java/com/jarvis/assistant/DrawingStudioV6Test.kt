package com.jarvis.assistant

import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.ModelTier
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.TokenUsageTracker
import com.jarvis.assistant.assist.AmbientPillStateResolver
import com.jarvis.assistant.assist.CanvasDrawTool
import com.jarvis.assistant.assist.DrawBrush
import com.jarvis.assistant.assist.DrawingShapePatch
import com.jarvis.assistant.assist.DrawingStudioHelper
import com.jarvis.assistant.assist.ImageCanvasEngine
import com.jarvis.assistant.assist.ImageCanvasManager
import com.jarvis.assistant.assist.ImageEditOp
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.assist.ShapeIdGenerator
import com.jarvis.assistant.assist.SvgPathHelper
import com.jarvis.assistant.assist.VisualOverlayParser
import com.jarvis.assistant.tools.DrawOnScreenTool
import com.jarvis.assistant.tools.EditImageWindowTool
import com.jarvis.assistant.tools.ModifyDrawingTool
import com.jarvis.assistant.tools.ToolSpec
import com.jarvis.assistant.voice.GeminiLiveClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class DrawingStudioV6Test {

    // -------------------------------------------------------------------------
    // Phase 1: Calibration Grid Math, SvgPathHelper S/s & T/t, shouldVerifyDrawing, 2-Pass Verification
    // -------------------------------------------------------------------------

    @Test
    fun phase1CalibrationGridMathSvgSmoothCommandsAndVerifyHeuristic() {
        // 1. Calibration grid tick coordinates 100..900
        val ticks = DrawingStudioHelper.computeCalibrationGridTicks(1000, 2000)
        assertEquals(9, ticks.size)
        assertEquals(listOf(100, 200, 300, 400, 500, 600, 700, 800, 900), ticks.map { it.value })
        assertEquals(100f, ticks[0].xPx, 0.001f)
        assertEquals(200f, ticks[0].yPx, 0.001f)
        assertEquals(500f, ticks[4].xPx, 0.001f)
        assertEquals(1000f, ticks[4].yPx, 0.001f)
        assertEquals(900f, ticks[8].xPx, 0.001f)
        assertEquals(1800f, ticks[8].yPx, 0.001f)
        assertTrue(DrawingStudioHelper.computeCalibrationGridTicks(0, 100).isEmpty())

        // 2. SvgPathHelper supports smooth cubic (S/s) & smooth quadratic (T/t)
        val cmds = SvgPathHelper.tokenizeSvgPath("M 100 200 C 150 100 250 100 300 200 S 450 300 500 200 s 50 -50 100 0 Q 650 100 700 200 T 800 200 t 50 0 Z")
        assertEquals(listOf('M', 'C', 'S', 's', 'Q', 'T', 't', 'Z'), cmds.map { it.cmd })
        assertEquals(4, cmds[2].args.size) // S has 4 args
        assertEquals(4, cmds[3].args.size) // s has 4 args
        assertEquals(2, cmds[5].args.size) // T has 2 args
        assertEquals(2, cmds[6].args.size) // t has 2 args

        // 3. Raised shape limits = 96
        assertEquals(96, VisualOverlayParser.MAX_DRAW_SHAPES)
        assertEquals(96, ImageCanvasEngine.MAX_DRAW_SHAPES_PER_OP)
        assertEquals(96, ImageCanvasEngine.MAX_OPERATIONS_PER_BATCH)

        // 4. shouldVerifyDrawing heuristic covers all branches
        assertTrue(DrawingStudioHelper.shouldVerifyDrawing("circle button", "simple", verifyParam = true, routeTier = ModelTier.FAST, shapeCount = 1))
        assertFalse(DrawingStudioHelper.shouldVerifyDrawing("draw a precise portrait hat diagram", "frontier", verifyParam = false, routeTier = ModelTier.FRONTIER, shapeCount = 20))
        assertTrue(DrawingStudioHelper.shouldVerifyDrawing("simple line", "complex", verifyParam = null, routeTier = ModelTier.FAST, shapeCount = 1))
        assertTrue(DrawingStudioHelper.shouldVerifyDrawing("simple line", "frontier", verifyParam = null, routeTier = ModelTier.FAST, shapeCount = 1))
        assertTrue(DrawingStudioHelper.shouldVerifyDrawing("simple line", "auto", verifyParam = null, routeTier = ModelTier.DEEP, shapeCount = 1))
        assertTrue(DrawingStudioHelper.shouldVerifyDrawing("highlight line", "auto", verifyParam = null, routeTier = ModelTier.FAST, shapeCount = 5))
        assertTrue(DrawingStudioHelper.shouldVerifyDrawing("Draw a top hat on his head", "auto", verifyParam = null, routeTier = ModelTier.FAST, shapeCount = 2))
        assertTrue(DrawingStudioHelper.shouldVerifyDrawing("Solve this worksheet neatly", "auto", verifyParam = null, routeTier = ModelTier.FAST, shapeCount = 2))
        assertTrue(DrawingStudioHelper.shouldVerifyDrawing("Place an exact illustration here", "auto", verifyParam = null, routeTier = ModelTier.FAST, shapeCount = 1))
        assertFalse(DrawingStudioHelper.shouldVerifyDrawing("Underline this title", "simple", verifyParam = null, routeTier = ModelTier.FAST, shapeCount = 2))
    }

    @Test
    fun phase1TwoPassSelfVerificationRefinesDrawOnScreenAndEditImageWindow() = runTest {
        val visualManager = JarvisVisualOverlayManager(
            clock = { 10_000L },
            timerDispatcher = Dispatchers.Unconfined
        )
        val settings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.HYDROGEN.apiId,
            strongModel = GeminiModel.NEON.apiId
        )

        var verifyCalls = 0
        val drawTool = DrawOnScreenTool(
            visualOverlayManager = visualManager,
            settingsProvider = { settings },
            screenCaptureOverride = { byteArrayOf(1, 2, 3, 4) to "ok" },
            visionGeneratorOverride = { _, _, _, _ ->
                """[
                    {"type":"rect","id":"top_hat_brim","box_2d":[300,400,340,600],"color":"black","fill":true},
                    {"type":"arrow","id":"hat_arrow","x1":200,"y1":200,"x2":420,"y2":310,"color":"amber"}
                ]"""
            },
            verifyGeneratorOverride = { _, critiquePrompt, _ ->
                verifyCalls++
                assertTrue(critiquePrompt.contains("top_hat_brim"))
                """{"ok":false,"summary":"Brim sits 40 units too low","patches":[
                    {"action":"move","shape_id":"top_hat_brim","dx":0,"dy":-40},
                    {"action":"restyle","shape_id":"hat_arrow","color":"cyan"}
                ]}"""
            }
        )

        val drawOut = drawTool.execute(
            JSONObject()
                .put("prompt", "Draw a top hat on the person")
                .put("inspect_screen", true)
        )
        assertTrue(drawOut.success)
        assertEquals(1, verifyCalls)
        assertTrue(drawOut.data!!.getBoolean("verified"))
        assertTrue(drawOut.data!!.getBoolean("verification_refined"))
        assertTrue(drawOut.message.contains("top_hat_brim"))
        val shapes = visualManager.activeDrawShapes()
        assertEquals(2, shapes.size)
        val brim = shapes.first { it.id == "top_hat_brim" }
        assertEquals(0.26f, brim.y1, 0.005f) // moved up by 0.04 from 0.30
        val arrow = shapes.first { it.id == "hat_arrow" }
        assertEquals("cyan", arrow.color)

        // verify=false skips Pass 2 even on complex prompt
        val skippedOut = drawTool.execute(
            JSONObject()
                .put("prompt", "Draw a top hat portrait diagram")
                .put("verify", false)
                .put("inspect_screen", true)
        )
        assertTrue(skippedOut.success)
        assertEquals(1, verifyCalls)
        assertFalse(skippedOut.data!!.getBoolean("verified"))

        // Pass 2 on EditImageWindowTool with ok=false patches
        val canvasManager = newJvmImageCanvasManager()
        canvasManager.openImage(byteArrayOf(10, 20, 30), source = "screen", title = "Verify Canvas")
        var canvasVerifyCalls = 0
        val editTool = EditImageWindowTool(
            imageCanvasManager = canvasManager,
            settingsProvider = { settings },
            visionEditGeneratorOverride = { _, _, _, _ ->
                """[{"op":"draw","shape":"circle","id":"face_ring","x":500,"y":500,"rx":120,"ry":120,"color":"red"}]"""
            },
            verifyGeneratorOverride = { _, _, _ ->
                canvasVerifyCalls++
                """{"ok":false,"summary":"Shift ring right and make emerald","patches":[
                    {"action":"move","shape_id":"face_ring","dx":50,"dy":0},
                    {"action":"restyle","shape_id":"face_ring","color":"emerald"}
                ]}"""
            }
        )
        val editOut = editTool.execute(
            JSONObject()
                .put("prompt", "Circle the face precisely")
                .put("verify", true)
        )
        assertTrue(editOut.success)
        assertEquals(1, canvasVerifyCalls)
        assertTrue(editOut.data!!.getBoolean("verified"))
        assertTrue(editOut.data!!.getBoolean("verification_refined"))
        val vecs = canvasManager.listVectorShapes()
        assertEquals(1, vecs.size)
        assertEquals("face_ring", vecs[0].id)
        assertEquals(0.55f, vecs[0].x1, 0.005f)
        assertEquals("emerald", vecs[0].color)
    }

    // -------------------------------------------------------------------------
    // Phase 2: Semantic IDs, Non-Destructive Vector Layers, Undo/Redo, Pin & ModifyDrawingTool
    // -------------------------------------------------------------------------

    @Test
    fun phase2SemanticIdsNonDestructiveLayersAndModifyDrawingToolVerified() = runTest {
        // 1. Semantic ID generation & deduplication
        val used = mutableSetOf<String>()
        assertEquals("top_hat_brim", ShapeIdGenerator.ensureSemanticId("Top Hat Brim!", "rect", existingIds = used))
        assertEquals("top_hat_brim_2", ShapeIdGenerator.ensureSemanticId("Top Hat Brim!", "rect", existingIds = used))
        assertEquals("arrow_1", ShapeIdGenerator.ensureSemanticId("", "arrow", existingIds = used))
        assertEquals("arrow_2", ShapeIdGenerator.ensureSemanticId("", "arrow", existingIds = used))
        assertEquals("note_1", ShapeIdGenerator.ensureSemanticId("", "textbox", existingIds = used))

        // 2. Screen VisualOverlayManager: pin/unpin (expiresAtMs=0), 20-step Undo/Redo, addUserStroke, ERASER
        val visualManager = JarvisVisualOverlayManager(
            clock = { 5_000L },
            timerDispatcher = Dispatchers.Unconfined
        )
        val canvasManager = newJvmImageCanvasManager()
        val drawTool = DrawOnScreenTool(visualOverlayManager = visualManager)
        val modifyTool = ModifyDrawingTool(
            visualOverlayManager = visualManager,
            imageCanvasManager = canvasManager,
            screenCaptureOverride = { byteArrayOf(7, 8, 9, 10) to "ok" }
        )

        assertEquals("modify_drawing", modifyTool.spec.name)
        assertEquals(RiskLevel.SAFE, modifyTool.spec.defaultRisk)
        val modifyActions = modifyTool.spec.params.first { it.name == "action" }.enumValues.orEmpty()
        for (expectedAction in listOf("move", "restyle", "delete", "add", "undo", "redo", "pin", "unpin", "promote_to_window", "list_shapes", "refine", "inspect", "scale", "batch", "restore")) {
            assertTrue("Missing modify_drawing action '$expectedAction'", expectedAction in modifyActions)
        }

        val dRes = drawTool.execute(
            JSONObject().put(
                "shapes_json",
                """[
                    {"type":"arrow","id":"focus_arrow","x1":100,"y1":200,"x2":400,"y2":350,"color":"amber"},
                    {"type":"rect","id":"box_a","box_2d":[500,500,700,800],"color":"cyan"}
                ]"""
            )
        )
        assertTrue(dRes.success)
        assertTrue(dRes.message.contains("focus_arrow"))
        assertEquals(60f, visualManager.activeOverlays.value.first().durationSec, 0.001f)
        assertTrue(visualManager.activeOverlays.value.first().expiresAtMs > 0L)

        // Pin & unpin screen drawing
        val pinRes = modifyTool.execute(JSONObject().put("action", "pin"))
        assertTrue(pinRes.success)
        assertTrue(visualManager.activeOverlays.value.first().pinned)
        assertEquals(0L, visualManager.activeOverlays.value.first().expiresAtMs)

        val unpinRes = modifyTool.execute(JSONObject().put("action", "unpin"))
        assertTrue(unpinRes.success)
        assertFalse(visualManager.activeOverlays.value.first().pinned)
        assertTrue(visualManager.activeOverlays.value.first().expiresAtMs > 0L)

        // Move & restyle & add & delete & undo & redo via ModifyDrawingTool
        val moveRes = modifyTool.execute(
            JSONObject().put("action", "move").put("shape_id", "focus_arrow").put("dx", 100).put("dy", -50)
        )
        assertTrue(moveRes.success)
        val movedArrow = visualManager.activeDrawShapes().first { it.id == "focus_arrow" }
        assertEquals(0.20f, movedArrow.x1, 0.005f)
        assertEquals(0.15f, movedArrow.y1, 0.005f)

        val restyleRes = modifyTool.execute(
            JSONObject()
                .put("action", "restyle")
                .put("shape_id", "focus_arrow")
                .put("color", "emerald")
                .put("brush", "calligraphy")
                .put("opacity", 0.75)
                .put("rotation", 15)
        )
        assertTrue(restyleRes.success)
        val restyled = visualManager.activeDrawShapes().first { it.id == "focus_arrow" }
        assertEquals("emerald", restyled.color)
        assertEquals(DrawBrush.CALLIGRAPHY, restyled.brush)
        assertEquals(0.75f, restyled.opacity, 0.005f)
        assertEquals(15f, restyled.rotation, 0.005f)

        val addRes = modifyTool.execute(
            JSONObject()
                .put("action", "add")
                .put("shapes_json", """{"type":"badge_icon","id":"check_1","x":850,"y":150,"icon":"check","color":"emerald"}""")
        )
        assertTrue(addRes.success)
        assertEquals(3, visualManager.activeDrawShapes().size)

        val listRes = modifyTool.execute(JSONObject().put("action", "list_shapes"))
        assertTrue(listRes.success)
        assertEquals(3, listRes.data!!.getInt("count"))

        val delRes = modifyTool.execute(JSONObject().put("action", "delete").put("shape_id", "box_a"))
        assertTrue(delRes.success)
        assertEquals(2, visualManager.activeDrawShapes().size)

        val undoRes = modifyTool.execute(JSONObject().put("action", "undo"))
        assertTrue(undoRes.success)
        assertEquals(3, visualManager.activeDrawShapes().size)

        val redoRes = modifyTool.execute(JSONObject().put("action", "redo"))
        assertTrue(redoRes.success)
        assertEquals(2, visualManager.activeDrawShapes().size)

        // Whiteboard user stroke & eraser removal (placed in bottom-left away from focus_arrow)
        val userStroke = visualManager.addUserStroke(listOf(0.10f to 0.85f, 0.15f to 0.90f), color = "pink", brush = DrawBrush.PENCIL)
        assertNotNull(userStroke)
        assertEquals(3, visualManager.activeDrawShapes().size)
        visualManager.addUserStroke(listOf(0.12f to 0.87f, 0.15f to 0.90f), brush = DrawBrush.ERASER)
        assertEquals(2, visualManager.activeDrawShapes().size)

        // Promote active screen drawing into movable floating Image Canvas window!
        val promoteRes = modifyTool.execute(JSONObject().put("action", "promote_to_window"))
        assertTrue(promoteRes.success)
        assertEquals(2, promoteRes.data!!.getInt("promoted_shapes"))
        assertTrue(visualManager.activeDrawShapes().isEmpty()) // static overlay dismissed!
        val winSnap = canvasManager.currentSnapshot()
        assertNotNull(winSnap)
        assertEquals(2, winSnap!!.vectorLayers.size)
        assertArrayEquals(byteArrayOf(7, 8, 9, 10), winSnap.rasterBaseBytes)

        // Now modify_drawing automatically targets the floating image_window non-destructive vector layer!
        val winMove = modifyTool.execute(
            JSONObject().put("action", "move").put("shape_id", "focus_arrow").put("dx", 50).put("dy", 50)
        )
        assertTrue(winMove.success)
        assertEquals("image_window", winMove.data!!.getString("target"))
        // Underlying rasterBaseBytes stays 100% untouched during pure vector edits!
        assertArrayEquals(byteArrayOf(7, 8, 9, 10), canvasManager.currentSnapshot()!!.rasterBaseBytes)

        // Eraser op on image canvas removes intersecting vector shape cleanly + undo restores it
        val eraseOp = JSONObject()
            .put("op", "draw")
            .put("shape", "freehand")
            .put("brush", "eraser")
            .put("points", JSONArray().put(JSONArray().put(850).put(150)).put(JSONArray().put(855).put(155)))
        val eraseRes = canvasManager.applyOperations(listOf(eraseOp))
        assertTrue(eraseRes.ok)
        assertEquals(1, canvasManager.listVectorShapes().size)
        assertTrue(canvasManager.undo().ok)
        assertEquals(2, canvasManager.listVectorShapes().size)
    }

    // -------------------------------------------------------------------------
    // Phase 3: 8 Studio Brushes & Rich Artistic Primitives / Styling
    // -------------------------------------------------------------------------

    @Test
    fun phase3ExpandedBrushesPrimitivesAndStylingParsedConsistently() {
        // 1. All 8 DrawBrush entries & wire aliases
        assertEquals(8, DrawBrush.entries.size)
        assertEquals(DrawBrush.PENCIL, DrawBrush.fromWire("pencil"))
        assertEquals(DrawBrush.PENCIL, DrawBrush.fromWire("graphite"))
        assertEquals(DrawBrush.AIRBRUSH, DrawBrush.fromWire("airbrush"))
        assertEquals(DrawBrush.AIRBRUSH, DrawBrush.fromWire("spray"))
        assertEquals(DrawBrush.CALLIGRAPHY, DrawBrush.fromWire("calligraphy"))
        assertEquals(DrawBrush.CALLIGRAPHY, DrawBrush.fromWire("fountain"))
        assertEquals(DrawBrush.ERASER, DrawBrush.fromWire("eraser"))
        assertEquals(DrawBrush.ERASER, DrawBrush.fromWire("rubber"))
        assertEquals(7, CanvasDrawTool.entries.size)

        // 2. Parse ALL Phase 3 primitives & styling in VisualOverlayParser AND ImageCanvasEngine
        val shapesJson = """
            [
              {"type":"callout","id":"tip_1","text":"Watch this peak","x":120,"y":120,"width":340,"tx":420,"ty":460,"tail_style":"thought","box_style":"paper","opacity":0.9,"rotation":4,"shadow":true,"color":"navy"},
              {"type":"polygon","id":"hex_1","cx":500,"cy":500,"radius":120,"sides":6,"rotation":30,"fill":true,"fill_gradient":["#FF6B00","#F0B44C"],"gradient_type":"radial","brush":"pencil"},
              {"type":"star","id":"star_1","cx":750,"cy":250,"radius":100,"inner_radius":40,"sides":5,"fill":true,"color":"amber","shadow":true,"brush":"airbrush"},
              {"type":"bracket","id":"brace_1","from":[150,300],"to":[150,700],"style":"curly","side":"left","label":"Section A","color":"cyan","brush":"calligraphy"},
              {"type":"badge_icon","id":"step_3","x":850,"y":850,"radius":38,"icon":"3","color":"emerald"},
              {"type":"arrow","id":"dbl_arrow","x1":200,"y1":800,"x2":700,"y2":800,"arrow_head":"double","opacity":0.85,"color":"pink"}
            ]
        """.trimIndent()

        val overlayShapes = VisualOverlayParser.parseDrawShapes(shapesJson)
        assertEquals(6, overlayShapes.size)

        val callout = overlayShapes[0]
        assertEquals("callout", callout.type)
        assertEquals("tip_1", callout.id)
        assertEquals("thought", callout.tailStyle)
        assertEquals(0.42f, callout.tailX, 0.005f)
        assertEquals(0.46f, callout.tailY, 0.005f)
        assertEquals(0.9f, callout.opacity, 0.005f)
        assertEquals(4f, callout.rotation, 0.005f)
        assertTrue(callout.shadow)

        val poly = overlayShapes[1]
        assertEquals("polygon", poly.type)
        assertEquals(6, poly.sides)
        assertEquals(6, poly.points.size)
        assertEquals(DrawBrush.PENCIL, poly.brush)
        assertEquals("#FF6B00", poly.fillGradientStart)
        assertEquals("#F0B44C", poly.fillGradientEnd)
        assertEquals("radial", poly.gradientType)

        val star = overlayShapes[2]
        assertEquals("star", star.type)
        assertEquals(5, star.sides)
        assertEquals(10, star.points.size) // 5 outer + 5 inner vertices
        assertEquals(0.40f, star.innerRadiusRatio, 0.02f)
        assertEquals(DrawBrush.AIRBRUSH, star.brush)

        val brace = overlayShapes[3]
        assertEquals("bracket", brace.type)
        assertEquals("curly", brace.bracketStyle)
        assertEquals("left", brace.bracketSide)
        assertEquals("Section A", brace.label)
        assertEquals(DrawBrush.CALLIGRAPHY, brace.brush)

        val badge = overlayShapes[4]
        assertEquals("badge_icon", badge.type)
        assertEquals("3", badge.icon)

        val dblArrow = overlayShapes[5]
        assertEquals("double", dblArrow.arrowHead)
        assertEquals(0.85f, dblArrow.opacity, 0.005f)

        // Same shapes parsed in ImageCanvasEngine (op="draw")
        val arr = JSONArray(shapesJson)
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val norm = ImageCanvasEngine.normalizeShape(obj)
            assertNotNull("Expected normalized canvas shape for index $i", norm)
            assertEquals(overlayShapes[i].type, norm!!.type)
            assertEquals(overlayShapes[i].id, norm.id)
        }
    }

    // -------------------------------------------------------------------------
    // Phase 4: Hybrid AI Generative Paint Mode + Token Pricing
    // -------------------------------------------------------------------------

    @Test
    fun phase4AiPaintRequestResponseParserTokenPricingAndToolExecution() = runTest {
        // 1. Token pricing for image-preview / flash-image / image-generation (0.50 / 30.00 / 0.05)
        for (model in GeminiLlmClient.DEFAULT_IMAGE_EDIT_MODELS) {
            val rates = TokenUsageTracker.ratesForModel(model)
            assertEquals("Input rate mismatch for $model", 0.50, rates.inputUsd, 0.0001)
            assertEquals("Output rate mismatch for $model", 30.00, rates.outputUsd, 0.0001)
            assertEquals("Cached rate mismatch for $model", 0.05, rates.cachedInputUsd, 0.0001)
        }

        // 2. Request builder sets responseModalities = ["TEXT", "IMAGE"] + base64 inlineData
        val sampleBytes = byteArrayOf(11, 22, 33, 44)
        val reqBody = GeminiLlmClient.buildImageEditRequestBody(sampleBytes, "Add dramatic studio lighting")
        val modalities = reqBody.getJSONObject("generationConfig").getJSONArray("responseModalities")
        assertEquals(listOf("TEXT", "IMAGE"), (0 until modalities.length()).map { modalities.getString(it) })
        val reqParts = reqBody.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        val inline = reqParts.getJSONObject(1).getJSONObject("inlineData")
        assertEquals("image/jpeg", inline.getString("mimeType"))
        assertEquals(Base64.getEncoder().encodeToString(sampleBytes), inline.getString("data"))

        // 3. Response parser decodes base64 inlineData image bytes + optional text note
        val expectedOut = byteArrayOf(55, 66, 77, 88, 99)
        val b64Out = Base64.getEncoder().encodeToString(expectedOut)
        val fakeResp = JSONObject().put(
            "candidates",
            JSONArray().put(
                JSONObject().put(
                    "content",
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", "Added warm golden hour lighting."))
                            .put(
                                JSONObject().put(
                                    "inlineData",
                                    JSONObject().put("mimeType", "image/png").put("data", b64Out)
                                )
                            )
                    )
                )
            )
        ).toString()
        val (decoded, mime, note) = GeminiLlmClient.parseImageEditResponse(fakeResp)
        assertNotNull(decoded)
        assertArrayEquals(expectedOut, decoded)
        assertEquals("image/png", mime)
        assertEquals("Added warm golden hour lighting.", note)

        // 4. ImageCanvasEngine parses op="ai_paint"
        val parsedOp = ImageCanvasEngine.parseSingleTypedOp(
            JSONObject().put("op", "ai_paint").put("prompt", "Turn into oil painting")
        )
        assertTrue(parsedOp is ImageEditOp.AiPaint)
        assertEquals("Turn into oil painting", (parsedOp as ImageEditOp.AiPaint).prompt)

        // 5. EditImageWindowTool executes mode="paint" AND operations_json op="ai_paint" + pushes Undo snapshot!
        val manager = newJvmImageCanvasManager()
        manager.openImage(byteArrayOf(1, 2, 3), source = "camera", title = "Portrait")
        var paintPrompts = mutableListOf<String>()
        val editTool = EditImageWindowTool(
            imageCanvasManager = manager,
            settingsProvider = { JarvisSettings(geminiApiKey = "test-key") },
            aiPaintOverride = { _, p ->
                paintPrompts.add(p)
                Triple(byteArrayOf(9, 8, 7, 6), "Painted cleanly", "gemini-3.1-flash-image-preview")
            }
        )

        val paintModeRes = editTool.execute(
            JSONObject()
                .put("prompt", "Add realistic vintage sunglasses")
                .put("mode", "paint")
        )
        assertTrue(paintModeRes.success)
        assertEquals("gemini-3.1-flash-image-preview", paintModeRes.data!!.getString("model_used"))
        assertEquals(1, paintModeRes.data!!.getInt("undo_depth"))
        assertArrayEquals(byteArrayOf(9, 8, 7, 6), manager.currentSnapshot()!!.currentBytes)

        // Undo restores original image cleanly
        assertTrue(manager.undo().ok)
        assertArrayEquals(byteArrayOf(1, 2, 3), manager.currentSnapshot()!!.currentBytes)

        // Inline op="ai_paint" inside operations_json
        val inlinePaintRes = editTool.execute(
            JSONObject().put("operations_json", """[{"op":"ai_paint","prompt":"Make it cyberpunk neon"}]""")
        )
        assertTrue(inlinePaintRes.success)
        assertEquals(listOf("Add realistic vintage sunglasses", "Make it cyberpunk neon"), paintPrompts)
    }

    // -------------------------------------------------------------------------
    // Phase 5 & Integration: Live Curation Cap <= 40, Ambient Pill, Persona, ToolRegistry & Version 6.0.0/39
    // -------------------------------------------------------------------------

    @Test
    fun phase5LiveCurationAmbientPillPersonaWiringAndVersion600Verified() {
        // 1. Gemini Live 40-tool cap preserved with modify_drawing included
        assertTrue(GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY.size <= GeminiLiveClient.MAX_LIVE_TOOLS)
        assertEquals(GeminiLiveClient.MAX_LIVE_TOOLS, GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY.size)
        assertTrue("modify_drawing" in GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY)

        val specs = listOf(
            ToolSpec("draw_on_screen", "Draw"),
            ToolSpec("modify_drawing", "Modify"),
            ToolSpec("edit_image_window", "Edit image")
        ) + (1..55).map { ToolSpec("filler_$it", "Filler $it") }
        val selected = GeminiLiveClient.selectLiveTools(specs).map { it.name }
        assertEquals(GeminiLiveClient.MAX_LIVE_TOOLS, selected.size)
        assertTrue("modify_drawing" in selected)

        // 2. Ambient pill humanization
        assertEquals("Refining drawing", AmbientPillStateResolver.humanizeActionLabel("Step 1 • modify_drawing"))

        // 3. Persona doctrine includes modify_drawing, ai_paint, 2-pass verification, and co-drawing
        val persona = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery 92%",
            memories = emptyList()
        )
        assertTrue(persona.contains("modify_drawing"))
        assertTrue(persona.contains("ai_paint"))
        assertTrue(persona.contains("mode='paint'"))
        assertTrue(persona.contains("verify"))
        assertTrue(persona.contains("co-draw"))

        // 4. Wiring in ToolRegistry, JarvisApplication, and version 6.0.0 (code 39) in app/build.gradle.kts
        val regSrc = File("src/main/java/com/jarvis/assistant/tools/ToolRegistry.kt").readText()
        val appSrc = File("src/main/java/com/jarvis/assistant/JarvisApplication.kt").readText()
        val gradleSrc = File("build.gradle.kts").readText()

        assertTrue(regSrc.contains("ModifyDrawingTool("))
        assertTrue(appSrc.contains("visualOverlayManager.onPromoteToWindowRequested"))
        assertTrue(gradleSrc.contains("\"6.11.0\""))
        assertTrue(gradleSrc.contains("?: 57"))
    }

    private fun newJvmImageCanvasManager(): ImageCanvasManager = ImageCanvasManager(
        workerDispatcher = Dispatchers.Unconfined,
        screenMetricsProvider = {
            ImageCanvasManager.ScreenMetricsSnapshot(1080, 2400, 3f, 96, 72)
        },
        editBytesProcessor = { before, ops, _, _ ->
            val typed = ops.mapNotNull { ImageCanvasEngine.parseSingleTypedOp(it) }
            if (typed.isEmpty()) null else (before + byteArrayOf(42)) to typed.map { it.opName }
        },
        imageDimensionDecoder = { _ -> 1080 to 1440 }
    )
}
