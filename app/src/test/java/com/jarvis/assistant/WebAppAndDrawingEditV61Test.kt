package com.jarvis.assistant

import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.assist.AmbientPillStateResolver
import com.jarvis.assistant.assist.DrawBrush
import com.jarvis.assistant.assist.DrawingShapePatch
import com.jarvis.assistant.assist.DrawingStudioHelper
import com.jarvis.assistant.assist.ImageCanvasEngine
import com.jarvis.assistant.assist.ImageCanvasManager
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.assist.VisualOverlayItem
import com.jarvis.assistant.assist.VisualOverlayKind
import com.jarvis.assistant.assist.VisualOverlayParser
import com.jarvis.assistant.assist.WebAppHtmlSanitizer
import com.jarvis.assistant.assist.WebAppPresets
import com.jarvis.assistant.assist.WebAppWindowManager
import com.jarvis.assistant.tools.ControlWebAppWindowTool
import com.jarvis.assistant.tools.DrawOnScreenTool
import com.jarvis.assistant.tools.ModifyDrawingTool
import com.jarvis.assistant.tools.OpenWebAppWindowTool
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

class WebAppAndDrawingEditV61Test {

    // -------------------------------------------------------------------------
    // Part 1: Upgraded Post-Drawing Editing (scale, shape_id="all", batch, refine, inspect, restore)
    // -------------------------------------------------------------------------

    @Test
    fun scaleSingleAndAllMoveAndRestyleAllClampCleanlyOnScreenAndImageCanvas() = runTest {
        // 1. Scale single shape & shape_id="all" in DrawingStudioHelper.applyPatchesToDrawShapes
        val shapes = VisualOverlayParser.parseDrawShapes(
            """[
                {"type":"rect","id":"hat_brim","x1":300,"y1":400,"x2":500,"y2":450,"color":"amber"},
                {"type":"circle","id":"hat_dot","x":600,"y":425,"rx":50,"ry":50,"color":"red"},
                {"type":"svg_path","id":"curve_1","svg_path":"M 400 400 L 500 500","color":"cyan"}
            ]"""
        )
        assertEquals(3, shapes.size)

        // Single-shape scale 2x around its own center (0.4, 0.425): width 0.2 -> 0.4 => x1=0.2, x2=0.6
        val (scaledOne, c1) = DrawingStudioHelper.applyPatchesToDrawShapes(
            existing = shapes,
            patches = listOf(DrawingShapePatch(action = "scale", shapeId = "hat_brim", scaleFactor = 2.0f))
        )
        assertEquals(1, c1)
        val brim = scaledOne.first { it.id == "hat_brim" }
        assertEquals(0.20f, brim.x1, 0.005f)
        assertEquals(0.60f, brim.x2, 0.005f)
        assertEquals(0.375f, brim.y1, 0.005f)
        assertEquals(0.475f, brim.y2, 0.005f)
        // Other shapes untouched
        assertEquals(0.05f, scaledOne.first { it.id == "hat_dot" }.rx, 0.005f)

        // Extreme scale clamps cleanly inside 0..1 without NaN or overflow
        val (clampedExtreme, _) = DrawingStudioHelper.applyPatchesToDrawShapes(
            existing = shapes,
            patches = listOf(DrawingShapePatch(action = "scale", shapeId = "all", scaleFactor = 5.0f))
        )
        for (s in clampedExtreme) {
            val b = DrawingStudioHelper.computeDrawShapeBounds01(s)
            assertTrue("left out of bounds: ${b[0]}", b[0] in 0f..1f)
            assertTrue("top out of bounds: ${b[1]}", b[1] in 0f..1f)
            assertTrue("right out of bounds: ${b[2]}", b[2] in 0f..1f)
            assertTrue("bottom out of bounds: ${b[3]}", b[3] in 0f..1f)
        }

        // shape_id="all" move + restyle transforms every shape together
        val (allTransformed, cAll) = DrawingStudioHelper.applyPatchesToDrawShapes(
            existing = shapes,
            patches = listOf(
                DrawingShapePatch(action = "move", shapeId = "all", dx = 0.10f, dy = -0.05f),
                DrawingShapePatch(action = "restyle", shapeId = "all", color = "emerald", opacity = 0.8f)
            )
        )
        assertEquals(6, cAll) // 3 moved + 3 restyled
        assertEquals(0.40f, allTransformed[0].x1, 0.005f)
        assertEquals(0.35f, allTransformed[0].y1, 0.005f)
        assertEquals(0.70f, allTransformed[1].x1, 0.005f)
        assertTrue(allTransformed.all { it.color == "emerald" })
        assertTrue(allTransformed.all { kotlin.math.abs(it.opacity - 0.8f) < 0.005f })

        // 2. Same scale & shape_id="all" parity on applyPatchesToVectorLayerJson (floating Image Canvas)
        val vecLayers = shapes.map { DrawingStudioHelper.drawShapeToVectorJson(it) }
        val (patchedVecs, vecApplied) = DrawingStudioHelper.applyPatchesToVectorLayerJson(
            existingLayers = vecLayers,
            patches = listOf(
                DrawingShapePatch(action = "scale", shapeId = "all", scaleFactor = 0.5f),
                DrawingShapePatch(action = "restyle", shapeId = "all", color = "cyan")
            )
        )
        assertEquals(6, vecApplied)
        assertEquals(3, patchedVecs.size)
        val dotNorm = ImageCanvasEngine.normalizeShape(patchedVecs[1])!!
        assertEquals(0.025f, dotNorm.rx, 0.005f)
        assertEquals("cyan", dotNorm.color)
        assertEquals("cyan", ImageCanvasEngine.normalizeShape(patchedVecs[0])!!.color)
    }

    @Test
    fun modifyDrawingBatchRefineInspectAndArchiveRestoreWorkAtomically() = runTest {
        var fakeNow = 10_000L
        val visualManager = JarvisVisualOverlayManager(
            clock = { fakeNow },
            timerDispatcher = Dispatchers.Unconfined
        )
        val canvasManager = newJvmImageCanvasManager()
        val settings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.HYDROGEN.apiId,
            strongModel = GeminiModel.NEON.apiId
        )

        var refineCalls = 0
        var inspectCalls = 0
        val drawTool = DrawOnScreenTool(visualOverlayManager = visualManager)
        val modifyTool = ModifyDrawingTool(
            visualOverlayManager = visualManager,
            imageCanvasManager = canvasManager,
            screenCaptureOverride = { byteArrayOf(11, 22, 33, 44) to "ok" },
            settingsProvider = { settings },
            refineVisionOverride = { _, _, promptText, _ ->
                refineCalls++
                assertTrue(promptText.contains("hat_brim"))
                """{"ok":false,"summary":"Shifted drawing up and scaled brim","patches":[
                    {"action":"move","shape_id":"all","dx":0,"dy":-50},
                    {"action":"scale","shape_id":"hat_brim","scale_factor":1.5},
                    {"action":"restyle","shape_id":"all","color":"cyan"}
                ]}"""
            },
            inspectVisionOverride = { _, question ->
                inspectCalls++
                assertTrue(question.contains("hat_brim"))
                "The hat brim is neatly centered above the subject."
            }
        )

        // Draw initial 2 shapes
        val dRes = drawTool.execute(
            JSONObject().put(
                "shapes_json",
                """[
                    {"type":"rect","id":"hat_brim","x1":400,"y1":500,"x2":600,"y2":540,"color":"amber"},
                    {"type":"rect","id":"hat_top","x1":440,"y1":380,"x2":560,"y2":500,"color":"amber"}
                ]"""
            )
        )
        assertTrue(dRes.success)

        // 1. action="scale" with shape_id="all"
        val scaleRes = modifyTool.execute(
            JSONObject().put("action", "scale").put("shape_id", "all").put("scale_factor", 1.2)
        )
        assertTrue(scaleRes.success)
        assertEquals(2, scaleRes.data!!.getInt("modified_count"))

        // 2. action="batch" executes multiple patches in ONE atomic undoable step
        val depthBeforeBatch = visualManager.undoDepth
        val batchRes = modifyTool.execute(
            JSONObject()
                .put("action", "batch")
                .put(
                    "patches_json",
                    """[
                        {"action":"move","shape_id":"all","dx":40,"dy":20},
                        {"action":"restyle","shape_id":"hat_top","color":"emerald"},
                        {"action":"add","shape":{"type":"star","id":"hat_star","cx":500,"cy":420,"radius":35,"color":"yellow"}}
                    ]"""
                )
        )
        assertTrue(batchRes.success)
        assertEquals(depthBeforeBatch + 1, visualManager.undoDepth) // 1 atomic undo entry!
        assertEquals(3, visualManager.activeDrawShapes().size)
        assertEquals("emerald", visualManager.activeDrawShapes().first { it.id == "hat_top" }.color)

        // Single undo reverses the ENTIRE batch cleanly
        assertTrue(modifyTool.execute(JSONObject().put("action", "undo")).success)
        assertEquals(2, visualManager.activeDrawShapes().size)
        assertEquals("amber", visualManager.activeDrawShapes().first { it.id == "hat_top" }.color)

        // 3. action="refine" Vision-guided post-drawing edit + single atomic undo
        val depthBeforeRefine = visualManager.undoDepth
        val refineRes = modifyTool.execute(
            JSONObject()
                .put("action", "refine")
                .put("prompt", "Move the hat up slightly, widen the brim, and make everything cyan")
        )
        assertTrue(refineRes.success)
        assertEquals(1, refineCalls)
        assertEquals(depthBeforeRefine + 1, visualManager.undoDepth)
        assertTrue(visualManager.activeDrawShapes().all { it.color == "cyan" })

        // 4. action="inspect" visually inspects the composited finished drawing
        val inspectRes = modifyTool.execute(
            JSONObject().put("action", "inspect").put("question", "Is the hat aligned?")
        )
        assertTrue(inspectRes.success)
        assertEquals(1, inspectCalls)
        assertTrue(inspectRes.message.contains("centered"))

        // 5. Post-completion archive on screen overlay: dismiss -> archived -> action="restore" brings it back!
        val dismissed = visualManager.dismiss()
        assertEquals(1, dismissed)
        assertTrue(visualManager.activeDrawShapes().isEmpty())
        assertNotNull(visualManager.lastArchivedDrawItem)

        val restoreScreenRes = modifyTool.execute(JSONObject().put("action", "restore"))
        assertTrue(restoreScreenRes.success)
        assertEquals("screen", restoreScreenRes.data!!.getString("target"))
        assertEquals(2, visualManager.activeDrawShapes().size)

        // Archive also captures expired drawings!
        val shortDraw = VisualOverlayItem(
            id = "draw_expiring",
            kind = VisualOverlayKind.DRAW,
            title = "Expiring",
            shapes = visualManager.activeDrawShapes(),
            durationSec = 5f
        )
        visualManager.show(shortDraw, replace = true)
        fakeNow += 10_000L
        assertEquals(1, visualManager.pruneExpired())
        assertTrue(visualManager.activeDrawShapes().isEmpty())
        assertEquals("draw_expiring", visualManager.lastArchivedDrawItem?.id)
        val restoredExpired = visualManager.restoreLastDrawing()
        assertNotNull(restoredExpired)
        assertEquals(2, visualManager.activeDrawShapes().size)

        // 6. ImageCanvasManager archive on close -> restore keeps rasterBaseBytes & vectorLayers intact!
        val origRaster = byteArrayOf(7, 14, 21, 28)
        canvasManager.openImage(
            imageBytes = origRaster,
            source = "camera",
            title = "Archived Canvas",
            initialVectorLayers = listOf(
                JSONObject().put("op", "draw").put("shape", "arrow").put("id", "a1")
                    .put("x1", 100).put("y1", 100).put("x2", 400).put("y2", 400).put("color", "amber")
            )
        )
        assertNotNull(canvasManager.currentSnapshot())
        assertTrue(canvasManager.close())
        assertNull(canvasManager.currentSnapshot())
        assertTrue(canvasManager.hasArchivedSession)

        val restoreWinRes = modifyTool.execute(
            JSONObject().put("action", "restore").put("target", "image_window")
        )
        assertTrue(restoreWinRes.success)
        assertEquals("image_window", restoreWinRes.data!!.getString("target"))
        val reopened = canvasManager.currentSnapshot()
        assertNotNull(reopened)
        assertArrayEquals(origRaster, reopened!!.rasterBaseBytes)
        assertEquals(1, reopened.vectorLayers.size)
        assertEquals("a1", reopened.vectorShapeIds.single())
    }

    // -------------------------------------------------------------------------
    // Part 2: All 10 Presets, Alias Resolution, Config Injection, CSP Sanitizer
    // -------------------------------------------------------------------------

    @Test
    fun all10PresetsAliasesConfigInjectionAndCspSanitizerVerified() {
        val expectedPresets = listOf(
            "dice", "stopwatch", "timer", "pomodoro", "calculator",
            "counter", "coin_flip", "unit_converter", "metronome", "notepad"
        )
        assertEquals(10, WebAppPresets.ALL_PRESETS.size)
        assertEquals(expectedPresets, WebAppPresets.PRESET_IDS)

        // Verify all 10 presets render valid self-contained HTML under 128 KB with strict CSP & zero remote URLs
        for (id in expectedPresets) {
            val pair = WebAppPresets.renderPresetHtml(id, accentHex = "#38BDF8", configJson = """{"test_key":42}""")
            assertNotNull("Preset '$id' must resolve", pair)
            val (spec, wrapped) = pair!!
            assertEquals(id, spec.id)
            assertTrue("Preset '$id' must include strict CSP", wrapped.contains(WebAppHtmlSanitizer.STRICT_WEB_APP_CSP))
            assertTrue("Preset '$id' must inject window.__JARVIS_CONFIG__", wrapped.contains("window.__JARVIS_CONFIG__ = {\"test_key\":42};"))
            assertTrue("Preset '$id' must inherit accent color", wrapped.contains("--accent: #38BDF8;"))
            assertTrue("Preset '$id' must include interactive <script>", wrapped.contains("<script>"))
            assertFalse("Preset '$id' must have zero external http links", wrapped.contains("http://"))
            assertFalse("Preset '$id' must have zero external https links", wrapped.contains("https://"))
            assertTrue(
                "Preset '$id' must stay well under 128 KB",
                wrapped.toByteArray(Charsets.UTF_8).size <= WebAppHtmlSanitizer.MAX_HTML_BYTES
            )
        }

        // Alias resolution (English & German)
        assertEquals("dice", WebAppPresets.resolvePreset("d20")?.id)
        assertEquals("dice", WebAppPresets.resolvePreset("würfel")?.id)
        assertEquals("stopwatch", WebAppPresets.resolvePreset("stoppuhr")?.id)
        assertEquals("timer", WebAppPresets.resolvePreset("countdown")?.id)
        assertEquals("pomodoro", WebAppPresets.resolvePreset("focus_timer")?.id)
        assertEquals("calculator", WebAppPresets.resolvePreset("taschenrechner")?.id)
        assertEquals("counter", WebAppPresets.resolvePreset("scoreboard")?.id)
        assertEquals("coin_flip", WebAppPresets.resolvePreset("spin_wheel")?.id)
        assertEquals("coin_flip", WebAppPresets.resolvePreset("glücksrad")?.id)
        assertEquals("unit_converter", WebAppPresets.resolvePreset("currency")?.id)
        assertEquals("metronome", WebAppPresets.resolvePreset("tap_tempo")?.id)
        assertEquals("notepad", WebAppPresets.resolvePreset("checklist")?.id)
        assertNull(WebAppPresets.resolvePreset("totally_unknown_xyz"))

        // CSP sanitizer strips <iframe>, <object>, <embed>, <base>, <meta http-equiv="refresh">, weak CSP, and escapes </script> in config
        val hostileHtml = """
            <html><head>
            <meta http-equiv="Content-Security-Policy" content="default-src *">
            <meta http-equiv="refresh" content="0;url=https://evil.example/">
            <base href="https://evil.example/">
            </head><body>
            <div>Safe Content</div>
            <iframe src="https://evil.example/">bad</iframe>
            <object data="x.swf"></object>
            <embed src="y.swf">
            </body></html>
        """.trimIndent()
        val wrappedHostile = WebAppHtmlSanitizer.wrapWebAppHtml(
            rawHtml = hostileHtml,
            configJson = """{"label":"</script><script>alert(1)</script>"}"""
        )
        assertTrue(wrappedHostile.contains("Safe Content"))
        assertTrue(wrappedHostile.contains(WebAppHtmlSanitizer.STRICT_WEB_APP_CSP))
        assertFalse(wrappedHostile.contains("<iframe", ignoreCase = true))
        assertFalse(wrappedHostile.contains("<object", ignoreCase = true))
        assertFalse(wrappedHostile.contains("<embed", ignoreCase = true))
        assertFalse(wrappedHostile.contains("<base", ignoreCase = true))
        assertFalse(wrappedHostile.contains("http-equiv=\"refresh\"", ignoreCase = true))
        assertFalse(wrappedHostile.contains("default-src *"))
        assertFalse(wrappedHostile.contains("</script><script>alert(1)"))
        assertTrue(wrappedHostile.contains("<\\/script>"))

        // 128 KB UTF-8 hard cap enforced
        val hugePayload = "<div>" + "A".repeat(200_000) + "</div>"
        val capped = WebAppHtmlSanitizer.wrapWebAppHtml(hugePayload)
        val byteLen = capped.toByteArray(Charsets.UTF_8).size
        assertTrue("Expected <= 128 KB, got $byteLen", byteLen <= WebAppHtmlSanitizer.MAX_HTML_BYTES)
        assertTrue(capped.contains(WebAppHtmlSanitizer.STRICT_WEB_APP_CSP))
    }

    // -------------------------------------------------------------------------
    // Part 2: WebAppWindowManager + OpenWebAppWindowTool + ControlWebAppWindowTool
    // -------------------------------------------------------------------------

    @Test
    fun webAppManagerLifecycleUndoBoundsAndToolsWorkEndToEnd() = runTest {
        val manager = WebAppWindowManager(
            screenMetricsProvider = {
                ImageCanvasManager.ScreenMetricsSnapshot(1080, 2400, 3f, 96, 72)
            }
        )
        val settings = JarvisSettings(provider = AiProvider.GEMINI, geminiApiKey = "test-key")
        var genCalls = 0
        var updCalls = 0

        val openTool = OpenWebAppWindowTool(
            webAppWindowManager = manager,
            settingsProvider = { settings },
            htmlGeneratorOverride = { _, prompt, _ ->
                genCalls++
                assertTrue(prompt.contains("Tip Splitter"))
                "<div><h1>Tip Splitter</h1><button>Split</button></div>"
            }
        )
        val controlTool = ControlWebAppWindowTool(
            webAppWindowManager = manager,
            settingsProvider = { settings },
            htmlUpdaterOverride = { _, curHtml, prompt, _ ->
                updCalls++
                assertTrue(curHtml.contains("Tip Splitter"))
                assertTrue(prompt.contains("round up"))
                "<div><h1>Tip Splitter Pro</h1><button>Round Up</button></div>"
            }
        )

        // Tool specs & RiskLevel.SAFE
        assertEquals("open_web_app_window", openTool.spec.name)
        assertEquals(RiskLevel.SAFE, openTool.spec.defaultRisk)
        assertEquals(WebAppPresets.PRESET_IDS, openTool.spec.params.first { it.name == "preset" }.enumValues)
        assertEquals("control_web_app_window", controlTool.spec.name)
        assertEquals(RiskLevel.SAFE, controlTool.spec.defaultRisk)
        assertEquals(
            listOf("update", "undo", "move", "resize", "switch_preset", "reload", "list", "close", "close_all"),
            controlTool.spec.params.first { it.name == "action" }.enumValues
        )

        // 1. Open built-in preset with config_json
        val diceOut = openTool.execute(
            JSONObject()
                .put("preset", "dice")
                .put("config_json", """{"sides":20,"count":2,"modifier":5,"auto_roll":true}""")
                .put("position", "bottom_right")
        )
        assertTrue(diceOut.success)
        assertEquals("dice", diceOut.data!!.getString("preset"))
        val snap1 = manager.currentSnapshot()!!
        assertTrue(snap1.wrappedHtml.contains("\"sides\":20"))
        assertFalse(snap1.keyboardFocusable)

        // 2. Keyboard toggle & minimize/restore
        assertTrue(manager.toggleKeyboardFocusable().snapshot!!.keyboardFocusable)
        assertTrue(manager.setMinimized(true).snapshot!!.minimized)
        assertFalse(manager.currentSnapshot()!!.keyboardFocusable) // minimized disables keyboard focus cleanly
        assertFalse(manager.setMinimized(false).snapshot!!.minimized)

        // 3. Switch preset via tool + undo back to dice
        val switchOut = controlTool.execute(
            JSONObject().put("action", "switch_preset").put("preset", "pomodoro").put("config_json", """{"focus_min":30}""")
        )
        assertTrue(switchOut.success)
        assertEquals("pomodoro", manager.currentSnapshot()!!.presetId)
        assertEquals(1, manager.currentSnapshot()!!.undoDepth)

        val undoOut = controlTool.execute(JSONObject().put("action", "undo"))
        assertTrue(undoOut.success)
        assertEquals("dice", manager.currentSnapshot()!!.presetId)

        // 4. Move & resize bounds clamping (220dp..screenW-16dp, 220dp..screenH*0.82)
        assertTrue(controlTool.execute(JSONObject().put("action", "move").put("position", "top_left")).success)
        val resizeSmall = controlTool.execute(JSONObject().put("action", "resize").put("width", 50).put("height", 50))
        assertTrue(resizeSmall.success)
        assertEquals(220 * 3, manager.currentSnapshot()!!.widthPx) // clamped to 220dp * 3f
        assertEquals(220 * 3, manager.currentSnapshot()!!.heightPx)

        val resizeHuge = controlTool.execute(JSONObject().put("action", "resize").put("width", 9999).put("height", 9999))
        assertTrue(resizeHuge.success)
        assertEquals(1080 - 16 * 3, manager.currentSnapshot()!!.widthPx)
        assertEquals((2400 * 0.82f).toInt(), manager.currentSnapshot()!!.heightPx)

        // 5. Reload increments reloadNonce
        val nonceBefore = manager.currentSnapshot()!!.reloadNonce
        assertTrue(controlTool.execute(JSONObject().put("action", "reload")).success)
        assertEquals(nonceBefore + 1, manager.currentSnapshot()!!.reloadNonce)

        // 6. Custom AI mini-app generation + prompt update + 10-step undo history cap
        val customOut = openTool.execute(
            JSONObject().put("prompt", "Tip Splitter calculator").put("title", "Tip Splitter")
        )
        assertTrue(customOut.success)
        assertEquals(1, genCalls)
        assertTrue(manager.currentSnapshot()!!.rawHtml.contains("Tip Splitter"))

        val updOut = controlTool.execute(
            JSONObject().put("action", "update").put("prompt", "Add a round up toggle")
        )
        assertTrue(updOut.success)
        assertEquals(1, updCalls)
        assertTrue(manager.currentSnapshot()!!.rawHtml.contains("Tip Splitter Pro"))

        // Push 14 direct HTML updates and verify 10-step history cap!
        for (i in 1..14) {
            assertTrue(manager.updateHtml("<div>Version $i</div>").ok)
        }
        assertEquals(WebAppWindowManager.MAX_HISTORY_DEPTH, manager.currentSnapshot()!!.undoDepth)
        assertEquals(10, manager.currentSnapshot()!!.undoDepth)

        // 7. List & close
        val listOut = controlTool.execute(JSONObject().put("action", "list"))
        assertTrue(listOut.success)
        assertTrue(listOut.data!!.getBoolean("active"))
        assertEquals(10, listOut.data!!.getJSONArray("presets").length())

        val closeOut = controlTool.execute(JSONObject().put("action", "close"))
        assertTrue(closeOut.success)
        assertNull(manager.currentSnapshot())
    }

    // -------------------------------------------------------------------------
    // Integration: Live Curation <= 40, Ambient Pill, Persona, Wiring & Version 6.1.0/40
    // -------------------------------------------------------------------------

    @Test
    fun v61LiveCurationAmbientPillPersonaWiringAndVersion40Verified() {
        // 1. Live tool curation stays strictly <= 40 (exact 40) with both new WebApp tools + modify_drawing
        assertEquals(GeminiLiveClient.MAX_LIVE_TOOLS, GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY.size)
        assertTrue("open_web_app_window" in GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY)
        assertTrue("control_web_app_window" in GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY)
        assertTrue("modify_drawing" in GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY)

        val specs = listOf(
            ToolSpec("open_web_app_window", "Open web app"),
            ToolSpec("control_web_app_window", "Control web app"),
            ToolSpec("modify_drawing", "Modify drawing")
        ) + (1..55).map { ToolSpec("filler_$it", "Filler $it") }
        val selected = GeminiLiveClient.selectLiveTools(specs).map { it.name }
        assertEquals(GeminiLiveClient.MAX_LIVE_TOOLS, selected.size)
        assertTrue("open_web_app_window" in selected)
        assertTrue("control_web_app_window" in selected)
        assertTrue("modify_drawing" in selected)

        // 2. Ambient pill labels
        assertEquals("Opening web app", AmbientPillStateResolver.humanizeActionLabel("Live • open_web_app_window"))
        assertEquals("Web app window", AmbientPillStateResolver.humanizeActionLabel("Step 2 • control_web_app_window"))

        // 3. Persona doctrine mentions upgraded modify_drawing v6.1 + open/control_web_app_window + all 10 presets
        val persona = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery 95%",
            memories = emptyList()
        )
        for (token in listOf(
            "modify_drawing", "refine", "inspect", "scale", "batch", "restore", "shape_id='all'",
            "open_web_app_window", "control_web_app_window"
        ) + WebAppPresets.PRESET_IDS) {
            assertTrue("Persona doctrine missing '$token'", persona.contains(token))
        }

        // 4. Wiring in Application, AccessibilityService, ToolRegistry & build.gradle.kts version 6.1.0 / 40
        val appSrc = File("src/main/java/com/jarvis/assistant/JarvisApplication.kt").readText()
        val a11ySrc = File("src/main/java/com/jarvis/assistant/services/JarvisAccessibilityService.kt").readText()
        val regSrc = File("src/main/java/com/jarvis/assistant/tools/ToolRegistry.kt").readText()
        val gradleSrc = File("build.gradle.kts").readText()

        assertTrue(appSrc.contains("val webAppWindowManager = WebAppWindowManager("))
        assertTrue(a11ySrc.contains("webAppWindowManager?.attachWindowHost("))
        assertTrue(a11ySrc.contains("webAppWindowManager?.detachWindowHost("))
        assertTrue(regSrc.contains("OpenWebAppWindowTool("))
        assertTrue(regSrc.contains("ControlWebAppWindowTool("))
        assertTrue(gradleSrc.contains("\"6.10.0\""))
        assertTrue(gradleSrc.contains("?: 56"))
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
