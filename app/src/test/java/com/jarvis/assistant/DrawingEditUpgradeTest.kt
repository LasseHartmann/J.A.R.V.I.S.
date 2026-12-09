package com.jarvis.assistant

import com.jarvis.assistant.agent.ActiveUiDomains
import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.LocalCommandRouter
import com.jarvis.assistant.agent.SpokenLanguage
import com.jarvis.assistant.agent.ToolContextRouter
import com.jarvis.assistant.agent.ToolDomain
import com.jarvis.assistant.assist.DrawShape
import com.jarvis.assistant.assist.DrawingShapePatch
import com.jarvis.assistant.assist.DrawingStudioHelper
import com.jarvis.assistant.assist.ImageCanvasEngine
import com.jarvis.assistant.assist.ImageCanvasManager
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.assist.VisualOverlayItem
import com.jarvis.assistant.assist.VisualOverlayKind
import com.jarvis.assistant.assist.VisualOverlayParser
import com.jarvis.assistant.tools.ModifyDrawingTool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DrawingEditUpgradeTest {

    private fun hatAndMustacheShapes(): List<DrawShape> = VisualOverlayParser.parseDrawShapes(
        """[
            {"type":"rect","id":"top_hat_crown","group":"top_hat","x1":440,"y1":200,"x2":560,"y2":300,"color":"black","fill":true},
            {"type":"rect","id":"top_hat_band","group":"top_hat","x1":440,"y1":280,"x2":560,"y2":300,"color":"red","fill":true},
            {"type":"rect","id":"top_hat_brim","group":"top_hat","x1":400,"y1":300,"x2":600,"y2":320,"color":"black","fill":true},
            {"type":"freehand","id":"mustache_left","group":"mustache","points":[[420,500],[460,480],[500,500]],"color":"amber"},
            {"type":"svg_path","id":"mustache_right","group":"mustache","svg_path":"M 500 500 L 580 500","color":"amber"}
        ]"""
    )

    @Test
    fun semanticGroupMoveScaleRotateRestyleDeleteTransformWholeObjectCleanly() {
        val shapes = hatAndMustacheShapes()
        assertEquals(5, shapes.size)
        assertEquals("top_hat", shapes[0].group)
        assertEquals("mustache", shapes[3].group)

        // 1. Move by group="top_hat" shifts ALL 3 hat shapes and leaves mustache untouched
        val (moved, movedCount) = DrawingStudioHelper.applyPatchesToDrawShapes(
            existing = shapes,
            patches = listOf(DrawingShapePatch(action = "move", group = "top_hat", dx = 0.05f, dy = -0.04f))
        )
        assertEquals(3, movedCount)
        assertEquals(0.49f, moved[0].x1, 0.002f)
        assertEquals(0.16f, moved[0].y1, 0.002f)
        assertEquals(0.45f, moved[2].x1, 0.002f)
        assertEquals(0.42f, moved[3].points.first().first, 0.002f) // mustache untouched

        // 2. Semantic prefix shape_id="hat" matches top_hat_crown, top_hat_band, top_hat_brim!
        val (scaledHat, scaleCount) = DrawingStudioHelper.applyPatchesToDrawShapes(
            existing = shapes,
            patches = listOf(DrawingShapePatch(action = "scale", shapeId = "hat", scaleFactor = 1.5f))
        )
        assertEquals(3, scaleCount)
        val brimBeforeW = shapes[2].x2 - shapes[2].x1
        val brimAfterW = scaledHat[2].x2 - scaledHat[2].x1
        assertEquals(brimBeforeW * 1.5f, brimAfterW, 0.005f)

        // 3. Explicit shapeIds union restyles ONLY selected shapes
        val (restyledPair, restyleCount) = DrawingStudioHelper.applyPatchesToDrawShapes(
            existing = shapes,
            patches = listOf(
                DrawingShapePatch(
                    action = "restyle",
                    shapeIds = listOf("top_hat_band", "mustache_left"),
                    color = "cyan"
                )
            )
        )
        assertEquals(2, restyleCount)
        assertEquals("black", restyledPair[0].color)
        assertEquals("cyan", restyledPair[1].color)
        assertEquals("cyan", restyledPair[3].color)
        assertEquals("amber", restyledPair[4].color)

        // 4. Group delete removes ALL shapes in "mustache" and preserves "top_hat"
        val (afterDelete, delCount) = DrawingStudioHelper.applyPatchesToDrawShapes(
            existing = shapes,
            patches = listOf(DrawingShapePatch(action = "delete", group = "mustache"))
        )
        assertEquals(2, delCount)
        assertEquals(3, afterDelete.size)
        assertTrue(afterDelete.all { it.group == "top_hat" })
    }

    @Test
    fun rigidRotationRotatesVerticesSvgPathsAndBoxCentersWithRotationAngle() {
        val shapes = hatAndMustacheShapes()
        // Top hat combined bounds: x=[0.40..0.60] (cx=0.50), y=[0.20..0.32] (cy=0.26)
        // Crown center before: (0.50, 0.25) -> 0.01 above shared centroid (0.50, 0.26)
        // Rotating +90 deg clockwise around (0.50, 0.26): (0.50, 0.25) -> (0.51, 0.26)!
        val (rotated, rotCount) = DrawingStudioHelper.applyPatchesToDrawShapes(
            existing = shapes,
            patches = listOf(DrawingShapePatch(action = "rotate", group = "top_hat", angleDeg = 90f))
        )
        assertEquals(3, rotCount)
        val rotCrown = rotated[0]
        val newCrownCx = (rotCrown.x1 + rotCrown.x2) * 0.5f
        val newCrownCy = (rotCrown.y1 + rotCrown.y2) * 0.5f
        assertEquals(0.51f, newCrownCx, 0.005f)
        assertEquals(0.26f, newCrownCy, 0.005f)
        assertEquals(90f, rotCrown.rotation, 0.01f)
        assertEquals(90f, rotated[2].rotation, 0.01f)
        // Mustache untouched
        assertEquals(0f, rotated[3].rotation, 0.01f)

        // Rotate freehand + svg_path group ("mustache") around its shared centroid
        val (rotMustache, mCount) = DrawingStudioHelper.applyPatchesToDrawShapes(
            existing = shapes,
            patches = listOf(DrawingShapePatch(action = "rotate", group = "mustache", angleDeg = 90f))
        )
        assertEquals(2, mCount)
        // Freehand points rotated around centroid (0.50, 0.49): (0.42, 0.50) -> dx=-0.08, dy=+0.01 => nx=0.50 - 0.01 = 0.49, ny=0.49 - 0.08 = 0.41
        val firstPt = rotMustache[3].points.first()
        assertEquals(0.49f, firstPt.first, 0.005f)
        assertEquals(0.41f, firstPt.second, 0.005f)
        // Vertex-rotated freehand must NOT double-rotate via shape.rotation
        assertEquals(0f, rotMustache[3].rotation, 0.01f)

        // SVG path rotated cleanly around (0.5, 0.5) by +90 deg: (600, 500) -> (500, 600)
        val rotSvg = DrawingStudioHelper.rotateSvgPath("M 500 500 L 600 500", 90f, 0.5f, 0.5f)
        assertTrue("Rotated SVG path should map (600,500) -> (500,600), got: $rotSvg", rotSvg.contains("500 600"))

        // Parity on applyPatchesToVectorLayerJson (Image Canvas layers)
        val vecLayers = shapes.map { DrawingStudioHelper.drawShapeToVectorJson(it) }
        val (patchedVecs, vecCount) = DrawingStudioHelper.applyPatchesToVectorLayerJson(
            existingLayers = vecLayers,
            patches = listOf(DrawingShapePatch(action = "rotate", group = "top_hat", angleDeg = 45f))
        )
        assertEquals(3, vecCount)
        assertEquals(45f, ImageCanvasEngine.normalizeShape(patchedVecs[0])!!.rotation, 0.01f)
        assertEquals(0f, ImageCanvasEngine.normalizeShape(patchedVecs[3])!!.rotation, 0.01f)
    }

    @Test
    fun fiveMinuteAutoRestoreAndCachedCleanBgWorkSeamlesslyInModifyDrawingTool() = runTest {
        var fakeNow = 100_000L
        val visualManager = JarvisVisualOverlayManager(
            clock = { fakeNow },
            timerDispatcher = Dispatchers.Unconfined
        )
        val canvasManager = ImageCanvasManager(
            workerDispatcher = Dispatchers.Unconfined,
            screenMetricsProvider = {
                ImageCanvasManager.ScreenMetricsSnapshot(1080, 2400, 3f, 96, 72)
            },
            editBytesProcessor = { before, ops, _, _ ->
                val typed = ops.mapNotNull { ImageCanvasEngine.parseSingleTypedOp(it) }
                if (typed.isEmpty()) null else before to typed.map { it.opName }
            },
            imageDimensionDecoder = { _ -> 1080 to 1440 }
        )
        val settings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.HYDROGEN.apiId
        )

        var captureCalls = 0
        var lastRefinePrompt = ""
        val modifyTool = ModifyDrawingTool(
            visualOverlayManager = visualManager,
            imageCanvasManager = canvasManager,
            screenCaptureOverride = {
                captureCalls++
                byteArrayOf(1, 2, 3, 4) to "fresh"
            },
            settingsProvider = { settings },
            refineVisionOverride = { _, _, promptText, _ ->
                lastRefinePrompt = promptText
                """{"ok":false,"summary":"Tilted hat","patches":[{"action":"rotate","group":"top_hat","angle_deg":15}]}"""
            }
        )

        // Show drawing with 5s TTL + populate clean background cache
        visualManager.show(
            VisualOverlayItem(
                id = "draw_hat_1",
                kind = VisualOverlayKind.DRAW,
                title = "Top hat on car",
                shapes = hatAndMustacheShapes(),
                durationSec = 5f
            ),
            replace = true
        )
        visualManager.cacheCleanScreenJpeg(byteArrayOf(9, 8, 7, 6), foregroundPkg = "miui.systemui.plugin", capturedAtMs = fakeNow)
        // Transient HyperOS/SystemUI/Jarvis overlay packages must NOT falsely evict the clean BG cache
        assertNotNull(visualManager.getCachedCleanScreenJpeg(currentForegroundPkg = "com.android.systemui", nowMs = fakeNow + 1_000L))
        assertNotNull(visualManager.getCachedCleanScreenJpeg(currentForegroundPkg = "com.jarvis.assistant", nowMs = fakeNow + 1_000L))
        visualManager.cacheCleanScreenJpeg(byteArrayOf(9, 8, 7, 6), foregroundPkg = "com.instagram.android", capturedAtMs = fakeNow)
        assertNotNull(visualManager.getCachedCleanScreenJpeg(currentForegroundPkg = "com.android.systemui", nowMs = fakeNow + 1_000L))
        assertNull(visualManager.getCachedCleanScreenJpeg(currentForegroundPkg = "com.whatsapp", nowMs = fakeNow + 1_000L))
        visualManager.cacheCleanScreenJpeg(byteArrayOf(9, 8, 7, 6), foregroundPkg = "", capturedAtMs = fakeNow)

        // 1. Within 45s while active: refine reuses cached clean screen JPEG (0 fresh screen captures!)
        fakeNow += 2_000L
        val refineCached = modifyTool.execute(
            JSONObject().put("action", "refine").put("prompt", "Tilt the hat slightly right")
        )
        assertTrue(refineCached.success)
        assertEquals(0, captureCalls)
        assertEquals(15f, visualManager.activeDrawShapes().first { it.id == "top_hat_crown" }.rotation, 0.01f)
        // Compact JSON must omit default keys like "delay_ms" and "smooth":true
        assertFalse(lastRefinePrompt.contains("\"delay_ms\""))
        assertFalse(lastRefinePrompt.contains("\"dashed\":false"))
        // Streaming status cleared back to "" after refine
        assertEquals("", visualManager.activeOverlays.value.first().streamingStatus)

        // 2. Explicit "re-scan" bypasses cache and captures fresh
        val refineRescan = modifyTool.execute(
            JSONObject().put("action", "refine").put("prompt", "Re-scan screen and tilt hat right")
        )
        assertTrue(refineRescan.success)
        assertEquals(1, captureCalls)

        // 3. Expire the drawing and advance 2 minutes (< 5-min auto-restore window):
        //    modify_drawing(action="scale") silently auto-restores & scales in ONE call!
        fakeNow += 10_000L
        assertEquals(1, visualManager.pruneExpired())
        assertTrue(visualManager.activeDrawShapes().isEmpty())
        assertTrue(visualManager.hasRecentArchivedDrawing(fakeNow))

        fakeNow += 120_000L // 2 minutes after expiry (< 5 min)
        assertTrue(visualManager.hasRecentArchivedDrawing(fakeNow))
        val autoRestoredEdit = modifyTool.execute(
            JSONObject().put("action", "scale").put("group", "top_hat").put("scale_factor", 1.2)
        )
        assertTrue(autoRestoredEdit.success)
        assertTrue(autoRestoredEdit.data!!.optBoolean("auto_restored", false))
        assertEquals(5, visualManager.activeDrawShapes().size)

        // 4. Expire again and advance > 5 minutes -> auto-restore window elapsed
        fakeNow += 10_000L
        assertEquals(1, visualManager.pruneExpired())
        fakeNow += JarvisVisualOverlayManager.AUTO_RESTORE_WINDOW_MS + 1_000L
        assertFalse(visualManager.hasRecentArchivedDrawing(fakeNow))
        val expiredEdit = modifyTool.execute(
            JSONObject().put("action", "scale").put("shape_id", "all").put("scale_factor", 1.2)
        )
        assertFalse(expiredEdit.success)
    }

    @Test
    fun compactVisionSerializerAndZeroIdleTokenPersonaContext() {
        val shapes = hatAndMustacheShapes()
        val verbose = JSONArray().apply {
            shapes.forEach { put(DrawingStudioHelper.drawShapeToVectorJson(it)) }
        }.toString()
        val compact = DrawingStudioHelper.serializeShapesCompactForVision(shapes)

        assertTrue("Compact JSON (${compact.length}) should be substantially smaller than verbose (${verbose.length})", compact.length < (verbose.length * 0.65))
        assertTrue(compact.contains("\"group\":\"top_hat\""))
        assertFalse(compact.contains("\"opacity\":1"))
        assertFalse(compact.contains("\"rotation\":0"))
        assertFalse(compact.contains("\"dashed\":false"))
        assertFalse(compact.contains("\"shadow\":false"))

        var fakeNow = 50_000L
        val mgr = JarvisVisualOverlayManager(clock = { fakeNow }, timerDispatcher = Dispatchers.Unconfined)

        // Idle -> 0 tokens in persona (REST & Live)
        assertEquals("", mgr.buildActiveDrawingContextSummary())
        val idleRest = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery: 80%",
            memories = emptyList(),
            activeDrawingContext = mgr.buildActiveDrawingContextSummary()
        )
        val idleLive = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery: 80%",
            memories = emptyList(),
            forLiveAudio = true,
            compactForLive = true,
            activeDrawingContext = mgr.buildActiveDrawingContextSummary()
        )
        assertFalse(idleRest.contains("## Active Drawing Surface"))
        assertFalse(idleLive.contains("## Active Drawing Surface"))

        // Active drawing -> compact summary injected into BOTH REST and Live prompts
        mgr.show(
            VisualOverlayItem(
                id = "draw_ctx_1",
                kind = VisualOverlayKind.DRAW,
                title = "Top hat on car",
                shapes = shapes,
                durationSec = 60f
            )
        )
        val activeSummary = mgr.buildActiveDrawingContextSummary()
        assertTrue(activeSummary.contains("draw_ctx_1"))
        assertTrue(activeSummary.contains("top_hat:["))
        assertTrue(activeSummary.contains("top_hat_crown"))
        assertTrue(activeSummary.contains("mustache:["))
        assertTrue(activeSummary.contains("NEVER redraw from scratch"))

        val activeRest = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery: 80%",
            memories = emptyList(),
            activeDrawingContext = activeSummary
        )
        val activeLive = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery: 80%",
            memories = emptyList(),
            forLiveAudio = true,
            compactForLive = true,
            activeDrawingContext = activeSummary
        )
        assertTrue(activeRest.contains("## Active Drawing Surface"))
        assertTrue(activeLive.contains("## Active Drawing Surface"))

        // ToolContextRouter keeps DRAWING active when hasRecentArchivedDrawing == true
        val archivedDomains = ToolContextRouter.detectDomains(
            userInput = "tilt it slightly right",
            uiState = ActiveUiDomains(hasVisualOverlay = false, hasRecentArchivedDrawing = true)
        )
        assertTrue(ToolDomain.DRAWING in archivedDomains)
    }

    @Test
    fun contextGatedLocalCommandRouterEditReflexesHaveZeroIdleFalsePositivesAndPreserveDrawings() {
        val idle = ActiveUiDomains()
        val activeOverlay = ActiveUiDomains(hasVisualOverlay = true)
        val recentArchived = ActiveUiDomains(hasRecentArchivedDrawing = true)

        // 1. ZERO false positives when idle!
        for (phrase in listOf("bigger", "make it bigger", "smaller", "move it left", "rotate it right", "make it cyan", "undo", "pin it")) {
            assertNull("Idle must NOT hijack '$phrase'", LocalCommandRouter.match(phrase, SpokenLanguage.ENGLISH, idle))
        }
        // Fresh draw when idle still routes to draw_on_screen
        val freshDraw = LocalCommandRouter.match("Give the car a top hat", SpokenLanguage.ENGLISH, idle)
        assertNotNull(freshDraw)
        assertEquals("draw_on_screen", freshDraw!!.toolCalls.first().name)

        // 2. Instant <5ms Scale reflexes (EN + DE)
        val big = LocalCommandRouter.match("make it bigger", SpokenLanguage.ENGLISH, activeOverlay)!!
        assertEquals("modify_drawing", big.toolCalls.first().name)
        assertEquals("scale", big.toolCalls.first().arguments.getString("action"))
        assertEquals("all", big.toolCalls.first().arguments.getString("shape_id"))
        assertEquals(1.25, big.toolCalls.first().arguments.getDouble("scale_factor"), 0.001)

        val slightBig = LocalCommandRouter.match("a bit bigger", SpokenLanguage.ENGLISH, recentArchived)!!
        assertEquals(1.15, slightBig.toolCalls.first().arguments.getDouble("scale_factor"), 0.001)

        val muchBig = LocalCommandRouter.match("much bigger", SpokenLanguage.ENGLISH, activeOverlay)!!
        assertEquals(1.45, muchBig.toolCalls.first().arguments.getDouble("scale_factor"), 0.001)

        val smallDe = LocalCommandRouter.match("mach es kleiner", SpokenLanguage.GERMAN, activeOverlay)!!
        assertEquals("scale", smallDe.toolCalls.first().arguments.getString("action"))
        assertEquals(0.8, smallDe.toolCalls.first().arguments.getDouble("scale_factor"), 0.001)

        // 3. Move reflexes (EN + DE)
        val up = LocalCommandRouter.match("move it up", SpokenLanguage.ENGLISH, activeOverlay)!!
        assertEquals("move", up.toolCalls.first().arguments.getString("action"))
        assertEquals(0, up.toolCalls.first().arguments.getInt("dx"))
        assertEquals(-70, up.toolCalls.first().arguments.getInt("dy"))

        val bitHigher = LocalCommandRouter.match("a bit higher", SpokenLanguage.ENGLISH, activeOverlay)!!
        assertEquals(-35, bitHigher.toolCalls.first().arguments.getInt("dy"))

        val leftDe = LocalCommandRouter.match("verschieb es nach links", SpokenLanguage.GERMAN, activeOverlay)!!
        assertEquals(-70, leftDe.toolCalls.first().arguments.getInt("dx"))

        // 4. Rotate reflexes (EN + DE)
        val rotRight = LocalCommandRouter.match("tilt it right", SpokenLanguage.ENGLISH, activeOverlay)!!
        assertEquals("rotate", rotRight.toolCalls.first().arguments.getString("action"))
        assertEquals(15, rotRight.toolCalls.first().arguments.getInt("angle_deg"))

        val rotLeftDe = LocalCommandRouter.match("dreh es nach links", SpokenLanguage.GERMAN, activeOverlay)!!
        assertEquals("rotate", rotLeftDe.toolCalls.first().arguments.getString("action"))
        assertEquals(-15, rotLeftDe.toolCalls.first().arguments.getInt("angle_deg"))

        // 5. Color reflexes (EN + DE)
        val cyan = LocalCommandRouter.match("make it cyan", SpokenLanguage.ENGLISH, activeOverlay)!!
        assertEquals("restyle", cyan.toolCalls.first().arguments.getString("action"))
        assertEquals("cyan", cyan.toolCalls.first().arguments.getString("color"))

        val redDe = LocalCommandRouter.match("mach es rot", SpokenLanguage.GERMAN, activeOverlay)!!
        assertEquals("restyle", redDe.toolCalls.first().arguments.getString("action"))
        assertEquals("red", redDe.toolCalls.first().arguments.getString("color"))

        // 6. Lifecycle reflexes when active overlay exists
        assertEquals("undo", LocalCommandRouter.match("undo", SpokenLanguage.ENGLISH, activeOverlay)!!.toolCalls.first().arguments.getString("action"))
        assertEquals("redo", LocalCommandRouter.match("redo", SpokenLanguage.ENGLISH, activeOverlay)!!.toolCalls.first().arguments.getString("action"))
        assertEquals("pin", LocalCommandRouter.match("keep it on screen", SpokenLanguage.ENGLISH, activeOverlay)!!.toolCalls.first().arguments.getString("action"))
        assertEquals("unpin", LocalCommandRouter.match("unpin it", SpokenLanguage.ENGLISH, activeOverlay)!!.toolCalls.first().arguments.getString("action"))

        // 7. Strict non-drawing guardrails even while overlay IS active!
        assertNull(LocalCommandRouter.match("make the font bigger", SpokenLanguage.ENGLISH, activeOverlay))
        assertNull(LocalCommandRouter.match("move the window left", SpokenLanguage.ENGLISH, activeOverlay))
        assertNull(LocalCommandRouter.match("make the note bigger", SpokenLanguage.ENGLISH, activeOverlay))
        assertNull(LocalCommandRouter.match("turn it off", SpokenLanguage.ENGLISH, activeOverlay))
        val louder = LocalCommandRouter.match("make it louder", SpokenLanguage.ENGLISH, activeOverlay)
        // Must NOT route to modify_drawing!
        assertTrue(louder == null || louder.toolCalls.first().name != "modify_drawing")

        // 8. Additive & visual refinement phrases route to modify_drawing(action="refine") — preserving existing drawing!
        val additiveAndEditPhrases = listOf(
            "also give it a mustache" to SpokenLanguage.ENGLISH,
            "now add a monocle" to SpokenLanguage.ENGLISH,
            "add a bowtie" to SpokenLanguage.ENGLISH,
            "put sunglasses on it too" to SpokenLanguage.ENGLISH,
            "mach noch eine brille dazu" to SpokenLanguage.GERMAN,
            "gib ihm auch einen schnurrbart" to SpokenLanguage.GERMAN,
            "fix the hat" to SpokenLanguage.ENGLISH,
            "change the hat to a crown" to SpokenLanguage.ENGLISH,
            "remove the mustache" to SpokenLanguage.ENGLISH,
            "move the hat onto the hood" to SpokenLanguage.ENGLISH,
            "tilt it slightly right and make the band gold" to SpokenLanguage.ENGLISH
        )
        for ((phrase, lang) in additiveAndEditPhrases) {
            val plan = LocalCommandRouter.match(phrase, lang, activeOverlay)
            assertNotNull("Expected refine reflex for '$phrase'", plan)
            assertEquals("'$phrase' must route to modify_drawing", "modify_drawing", plan!!.toolCalls.first().name)
            assertEquals("'$phrase' must use action='refine'", "refine", plan.toolCalls.first().arguments.getString("action"))
            assertTrue(plan.toolCalls.first().arguments.getString("prompt").isNotBlank())
        }

        // Clear drawing still goes to dismiss_visual_overlay even while active!
        val clearPlan = LocalCommandRouter.match("clear drawing", SpokenLanguage.ENGLISH, activeOverlay)!!
        assertEquals("dismiss_visual_overlay", clearPlan.toolCalls.first().name)
    }
}
