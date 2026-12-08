package com.jarvis.assistant

import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.AuditLogEntry
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.agent.JarvisMemory
import com.jarvis.assistant.agent.JarvisOrchestrator
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisProtocol
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.LlmClient
import com.jarvis.assistant.agent.LlmMessage
import com.jarvis.assistant.agent.LlmResponse
import com.jarvis.assistant.agent.ModelRouter
import com.jarvis.assistant.agent.ModelTier
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.SpokenLanguage
import com.jarvis.assistant.agent.TaskKind
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.agent.ToolCall
import com.jarvis.assistant.agent.ToolResult
import com.jarvis.assistant.assist.AmbientPillStateResolver
import com.jarvis.assistant.assist.DrawBrush
import com.jarvis.assistant.assist.DrawShape
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.assist.ProjectionMode
import com.jarvis.assistant.assist.SvgPathHelper
import com.jarvis.assistant.assist.TextBoxStyle
import com.jarvis.assistant.assist.VisualOverlayColors
import com.jarvis.assistant.assist.VisualOverlayHtmlBuilder
import com.jarvis.assistant.assist.VisualOverlayItem
import com.jarvis.assistant.assist.VisualOverlayKind
import com.jarvis.assistant.assist.VisualOverlayParser
import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.tools.AddTextBoxTool
import com.jarvis.assistant.tools.DeepThinkSpecialistTool
import com.jarvis.assistant.tools.DismissVisualOverlayTool
import com.jarvis.assistant.tools.DrawOnScreenTool
import com.jarvis.assistant.tools.DrawTargetGrounder
import com.jarvis.assistant.tools.LocateAndTapTool
import com.jarvis.assistant.tools.ProjectOnScreenTool
import com.jarvis.assistant.tools.ToolExecutor
import com.jarvis.assistant.tools.ToolSpec
import com.jarvis.assistant.voice.GeminiLiveClient
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class VisualOverlayTest {

    @Test
    fun modelRouterRoutesFastDeepFrontierAndNeverRoutesToDeprecatedArgon() {
        val baseSettings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.HYDROGEN.apiId,
            thinkingLevel = ThinkingLevel.LOW.apiValue,
            autoEscalateStrongModel = true,
            strongModel = GeminiModel.NEON.apiId
        )

        // 1. Simple everyday CHAT stays on FAST (gemini-4-hydrogen LOW)
        val fastChat = ModelRouter.route("Turn on the flashlight", baseSettings, TaskKind.CHAT)
        assertEquals(ModelTier.FAST, fastChat.tier)
        assertEquals("gemini-4-hydrogen", fastChat.model)
        assertEquals("LOW", fastChat.thinkingLevel)

        // 2. Bilingual EN + DE deep reasoning, coding, science, diagrams, and long prompts route to DEEP (gemini-4-neon MEDIUM)
        val deepPrompts = listOf(
            "Debug this Kotlin SQL query and regex parser",
            "Explain how the water cycle works step by step",
            "Erkläre mir warum der Wasserkreislauf funktioniert und berechne die Verdunstung",
            "Sketch a schematic circuit diagram with labels",
            "Project onto this photo a detailed anatomy diagram",
            "A".repeat(210)
        )
        for (p in deepPrompts) {
            val d = ModelRouter.route(p, baseSettings, TaskKind.CHAT)
            assertEquals("Expected DEEP tier for '$p'", ModelTier.DEEP, d.tier)
            assertEquals("gemini-4-neon", d.model)
            assertEquals("MEDIUM", d.thinkingLevel)
        }

        // 3. Bilingual EN + DE formal proofs, advanced math/physics, security audit, and explicit carbon route to FRONTIER (gemini-4-carbon MEDIUM)
        val frontierPrompts = listOf(
            "Prove that the square root of 2 is irrational",
            "Beweise den Satz des Pythagoras und leite die Formel herleiten",
            "Derive the eigenvalues of this quantum harmonic oscillator differential equation",
            "Perform a full cryptographic security audit and threat model",
            "Use carbon to analyze this relativity paradox",
            "Nutze Carbon und denk sehr tief über dieses Problem nach"
        )
        for (p in frontierPrompts) {
            val f = ModelRouter.route(p, baseSettings, TaskKind.CHAT)
            assertEquals("Expected FRONTIER tier for '$p'", ModelTier.FRONTIER, f.tier)
            assertEquals("gemini-4-carbon", f.model)
            assertEquals("MEDIUM", f.thinkingLevel)
        }

        // 4. Respects autoEscalateStrongModel=false on CHAT when requestedComplexity=="auto"
        val disabledAuto = baseSettings.copy(autoEscalateStrongModel = false)
        val noEsc = ModelRouter.route("Prove the Riemann hypothesis", disabledAuto, TaskKind.CHAT)
        assertEquals(ModelTier.FAST, noEsc.tier)
        assertEquals("gemini-4-hydrogen", noEsc.model)
        // Explicit complexity still overrides
        val explicitFrontier = ModelRouter.route("Hello", disabledAuto, TaskKind.CHAT, requestedComplexity = "frontier")
        assertEquals(ModelTier.FRONTIER, explicitFrontier.tier)
        assertEquals("gemini-4-carbon", explicitFrontier.model)

        // 5. TaskKind.DRAW: quick marks under 95 chars stay FAST (upgraded off flash-lite to hydrogen LOW!), complex sketches go DEEP, frontier goes CARBON
        val flashLiteSettings = baseSettings.copy(
            geminiModel = GeminiModel.FLASH_LITE_35.apiId,
            thinkingLevel = ThinkingLevel.MINIMAL.apiValue
        )
        val quickMarkEn = ModelRouter.route("Circle the Send button in red", flashLiteSettings, TaskKind.DRAW)
        assertEquals(ModelTier.FAST, quickMarkEn.tier)
        assertEquals("gemini-4-hydrogen", quickMarkEn.model)
        assertEquals("LOW", quickMarkEn.thinkingLevel)

        val quickMarkDe = ModelRouter.route("Unterstreiche die Überschrift mit gelbem Marker", flashLiteSettings, TaskKind.DRAW)
        assertEquals(ModelTier.FAST, quickMarkDe.tier)
        assertEquals("gemini-4-hydrogen", quickMarkDe.model)
        assertEquals("LOW", quickMarkDe.thinkingLevel)

        val complexSketch = ModelRouter.route("Sketch the water cycle with arrows from ocean to clouds", flashLiteSettings, TaskKind.DRAW)
        assertEquals(ModelTier.DEEP, complexSketch.tier)
        assertEquals("gemini-4-neon", complexSketch.model)
        assertEquals("LOW", complexSketch.thinkingLevel)

        val frontierSketch = ModelRouter.route("Draw the quantum wave function", flashLiteSettings, TaskKind.DRAW, requestedComplexity = "frontier")
        assertEquals(ModelTier.FRONTIER, frontierSketch.tier)
        assertEquals("gemini-4-carbon", frontierSketch.model)
        assertEquals("MEDIUM", frontierSketch.thinkingLevel)

        // 6. TaskKind.PROJECT: auto defaults to DEEP (gemini-4-neon MEDIUM), simple -> FAST (hydrogen LOW), frontier -> CARBON (MEDIUM)
        val projAuto = ModelRouter.route("Project the water cycle over this ocean photo", flashLiteSettings, TaskKind.PROJECT)
        assertEquals(ModelTier.DEEP, projAuto.tier)
        assertEquals("gemini-4-neon", projAuto.model)
        assertEquals("MEDIUM", projAuto.thinkingLevel)

        val projSimple = ModelRouter.route("Simple badge", flashLiteSettings, TaskKind.PROJECT, requestedComplexity = "simple")
        assertEquals(ModelTier.FAST, projSimple.tier)
        assertEquals("gemini-4-hydrogen", projSimple.model)
        assertEquals("LOW", projSimple.thinkingLevel)

        val projFrontier = ModelRouter.route("Project a quantum field diagram with eigenvalues", flashLiteSettings, TaskKind.PROJECT)
        assertEquals(ModelTier.FRONTIER, projFrontier.tier)
        assertEquals("gemini-4-carbon", projFrontier.model)
        assertEquals("MEDIUM", projFrontier.thinkingLevel)

        // 7. TaskKind.DEEP_THINK: defaults to DEEP (neon), upgrades proofs/frontier to CARBON
        val dtDeep = ModelRouter.route("Refactor this Kotlin state machine", baseSettings, TaskKind.DEEP_THINK)
        assertEquals(ModelTier.DEEP, dtDeep.tier)
        assertEquals("gemini-4-neon", dtDeep.model)
        val dtFrontier = ModelRouter.route("Prove this theorem formally", baseSettings, TaskKind.DEEP_THINK)
        assertEquals(ModelTier.FRONTIER, dtFrontier.tier)
        assertEquals("gemini-4-carbon", dtFrontier.model)
        val dtExplicitFrontier = ModelRouter.route("Analyze this", baseSettings, TaskKind.DEEP_THINK, requestedComplexity = "frontier")
        assertEquals(ModelTier.FRONTIER, dtExplicitFrontier.tier)
        assertEquals("gemini-4-carbon", dtExplicitFrontier.model)

        // 8. CRITICAL: NEVER routes to deprecated gemini-4-argon (HTTP 404) even if accidentally configured in settings!
        val argonPoisoned = baseSettings.copy(
            geminiModel = "gemini-4-argon",
            strongModel = "gemini-4-argon"
        )
        for (kind in TaskKind.entries) {
            for (c in listOf("auto", "simple", "complex", "frontier")) {
                val res = ModelRouter.route("Test prompt for $kind", argonPoisoned, kind, requestedComplexity = c)
                assertFalse(
                    "ModelRouter must NEVER route to deprecated gemini-4-argon (got ${res.model} for $kind/$c)",
                    res.model.contains("argon", ignoreCase = true)
                )
                assertNotEquals("gemini-4-argon", res.model)
            }
        }
        assertEquals("gemini-4-hydrogen", ModelRouter.route("Hi", argonPoisoned, TaskKind.CHAT).model)
        assertEquals("gemini-4-neon", ModelRouter.route("Debug Kotlin", argonPoisoned, TaskKind.CHAT).model)
        assertEquals("gemini-4-carbon", ModelRouter.route("Prove theorem", argonPoisoned, TaskKind.CHAT).model)
    }

    @Test
    fun orchestratorAutoRoutesFrontierPromptsToGemini4Carbon() = runTest {
        val store = object : JarvisStore {
            override fun getMemoriesSnapshot(): List<JarvisMemory> = emptyList()
            override fun upsertMemory(key: String, content: String, category: String) = Unit
            override fun deleteMemoryByKey(key: String): Boolean = false
            override fun getProtocolsSnapshot(): List<JarvisProtocol> = emptyList()
            override fun logAudit(toolName: String, argumentsJson: String, riskLevel: RiskLevel, approved: Boolean, success: Boolean, summary: String) = Unit
        }
        val executor = object : ToolExecutor {
            override fun allSpecs(): List<ToolSpec> = emptyList()
            override fun findSpec(name: String): ToolSpec? = null
            override suspend fun execute(call: ToolCall): ToolResult = ToolResult(call.id, call.name, true, "ok")
        }
        val captured = mutableListOf<JarvisSettings>()
        val fakeLlm = object : LlmClient {
            override suspend fun complete(systemPrompt: String, messages: List<LlmMessage>, tools: List<ToolSpec>): LlmResponse =
                LlmResponse("[EN] Done, Sir.")
        }
        val settings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.HYDROGEN.apiId,
            thinkingLevel = ThinkingLevel.LOW.apiValue,
            strongModel = GeminiModel.NEON.apiId,
            autoEscalateStrongModel = true,
            localReflexFirst = false
        )
        val orchestrator = JarvisOrchestrator(
            toolExecutor = executor,
            store = store,
            settingsProvider = { settings },
            telemetrySummaryProvider = { "Battery 90%" },
            llmClientFactory = { s ->
                captured.add(s)
                fakeLlm
            }
        )

        orchestrator.processUserInput("Prove that there are infinitely many primes", emptyList())
        assertEquals(GeminiModel.CARBON.apiId, captured.last().geminiModel)
        assertEquals(ThinkingLevel.MEDIUM.apiValue, captured.last().thinkingLevel)
    }

    @Test
    fun drawBrushWireParsingColorsAndStaggeredParseDrawShapesVerified() {
        // 1. DrawBrush wire parsing & defaults (v6.0.0: 8 studio brushes)
        assertEquals(8, DrawBrush.entries.size)
        assertEquals(DrawBrush.MARKER, DrawBrush.fromWire("marker"))
        assertEquals(DrawBrush.MARKER, DrawBrush.fromWire("felt_tip"))
        assertEquals(DrawBrush.HIGHLIGHTER, DrawBrush.fromWire("highlighter"))
        assertEquals(DrawBrush.HIGHLIGHTER, DrawBrush.fromWire("chisel"))
        assertEquals(DrawBrush.PEN, DrawBrush.fromWire("pen"))
        assertEquals(DrawBrush.PEN, DrawBrush.fromWire("fineliner"))
        assertEquals(DrawBrush.NEON, DrawBrush.fromWire("neon"))
        assertEquals(DrawBrush.NEON, DrawBrush.fromWire("laser"))
        assertEquals(DrawBrush.MARKER, DrawBrush.fromWire("unknown"))
        assertEquals(26f, DrawBrush.HIGHLIGHTER.defaultStrokeDp, 0.001f)

        // 2. Named yellow & pink colors + hex palette resolution
        assertEquals("yellow", VisualOverlayParser.normalizeAccentColor("yellow"))
        assertEquals("pink", VisualOverlayParser.normalizeAccentColor("pink"))
        assertEquals("pink", VisualOverlayParser.normalizeAccentColor("magenta"))
        val yellowPal = VisualOverlayColors.resolvePalette("yellow", HudColorTheme.JARVIS_AMBER)
        assertEquals(0xFFFDE047.toInt(), yellowPal.primaryArgb)
        val pinkPal = VisualOverlayColors.resolvePalette("pink", HudColorTheme.JARVIS_AMBER)
        assertEquals(0xFFF472B6.toInt(), pinkPal.primaryArgb)
        val hexPal = VisualOverlayColors.resolvePalette("#00FF88", HudColorTheme.JARVIS_AMBER)
        assertEquals(0xFF00FF88.toInt(), hexPal.primaryArgb)

        // 3. All 7 shape primitives + per-shape brushes + yellow/pink + staggered delays + target anchors
        val raw = """
            ```json
            {
              "shapes": [
                {"type": "freehand", "points": [[100, 200], [300, 400], [500, 250]], "brush": "marker", "smooth": true, "closed": false, "color": "pink", "stroke_width": 7},
                {"type": "arrow", "from": [100, 800], "to": [600, 300], "curve": 0.25, "label": "Evaporation", "brush": "neon", "color": "cyan", "delay_ms": 350},
                {"type": "line", "x1": 0.1, "y1": 0.9, "x2": 0.9, "y2": 0.9, "brush": "highlighter", "color": "yellow"},
                {"type": "rect", "box_2d": [200, 100, 400, 700], "corner_radius": 16, "fill": true, "brush": "pen", "color": "emerald"},
                {"type": "circle", "box_2d": [500, 300, 700, 700], "color": "red"},
                {"type": "text", "text": "Tap Here", "x": 500, "y": 150, "badge": true, "text_size_sp": 18, "color": "white"},
                {"type": "svg_path", "svg_path": "M 100 100 L 500 500 Z", "color": "#00FF88"},
                {"type": "arrow", "from_target": "Settings icon", "to_target": "Save button", "color": "cyan"},
                {"type": "rect", "target": "Search bar", "color": "amber"}
              ]
            }
            ```
        """.trimIndent()

        val shapes = VisualOverlayParser.parseDrawShapes(raw, defaultBrush = DrawBrush.MARKER)
        assertEquals(9, shapes.size)

        // freehand marker + pink + auto delay 0
        val fh = shapes[0]
        assertEquals("freehand", fh.type)
        assertEquals(DrawBrush.MARKER, fh.brush)
        assertEquals("pink", fh.color)
        assertEquals(7f, fh.strokeWidth, 0.001f)
        assertEquals(0L, fh.delayMs)

        // arrow neon + explicit delay_ms 350
        val arrow = shapes[1]
        assertEquals("arrow", arrow.type)
        assertEquals(DrawBrush.NEON, arrow.brush)
        assertEquals(350L, arrow.delayMs)
        assertEquals("Evaporation", arrow.label)

        // line highlighter + yellow + default 26dp width + auto staggered delay (2 * 120 = 240)
        val line = shapes[2]
        assertEquals("line", line.type)
        assertEquals(DrawBrush.HIGHLIGHTER, line.brush)
        assertEquals("yellow", line.color)
        assertEquals(26f, line.strokeWidth, 0.001f)
        assertEquals(240L, line.delayMs)

        // rect pen + auto staggered delay (3 * 120 = 360)
        val rect = shapes[3]
        assertEquals("rect", rect.type)
        assertEquals(DrawBrush.PEN, rect.brush)
        assertEquals(2.8f, rect.strokeWidth, 0.001f)
        assertEquals(360L, rect.delayMs)
        assertEquals(0.1f, rect.x1, 0.001f)
        assertEquals(0.2f, rect.y1, 0.001f)
        assertEquals(0.7f, rect.x2, 0.001f)
        assertEquals(0.4f, rect.y2, 0.001f)

        // circle, text, svg_path, target anchors
        assertEquals("circle", shapes[4].type)
        assertEquals(0.5f, shapes[4].x1, 0.001f)
        assertEquals("text", shapes[5].type)
        assertEquals("Tap Here", shapes[5].text)
        assertEquals("svg_path", shapes[6].type)
        assertEquals("#00FF88", shapes[6].color)
        assertEquals("Settings icon", shapes[7].fromTarget)
        assertEquals("Save button", shapes[7].toTarget)
        assertEquals("Search bar", shapes[8].target)

        // Capping: > 96 shapes capped at 96, > 256 points capped at 256
        val manyShapes = JSONArray()
        val hugePts = JSONArray()
        for (p in 0 until 400) hugePts.put(JSONArray().put(p * 3).put(p * 2))
        manyShapes.put(JSONObject().put("type", "freehand").put("points", hugePts))
        for (i in 1..110) {
            manyShapes.put(JSONObject().put("type", "line").put("x1", 0).put("y1", i * 8).put("x2", 1200).put("y2", i * 8))
        }
        val capped = VisualOverlayParser.parseDrawShapes(manyShapes.toString())
        assertEquals(VisualOverlayParser.MAX_DRAW_SHAPES, capped.size)
        assertEquals(VisualOverlayParser.MAX_DRAW_POINTS, capped[0].points.size)
        assertTrue(capped[0].points.all { it.first in 0f..1f && it.second in 0f..1f })
        assertEquals(1f, capped[1].x2, 0.001f)
    }

    @Test
    fun svgPathHelperAndDrawTargetGrounderVerified() {
        val d = "M100,200 300,400 l50-25 H600 h-50 V700 v20 Q650 750 700 800 q10 20 30 40 C750 850 800 850 850 800 c5 5 10 5 15 0 Z"
        val cmds = SvgPathHelper.tokenizeSvgPath(d)
        assertEquals(listOf('M', 'L', 'l', 'H', 'h', 'V', 'v', 'Q', 'q', 'C', 'c', 'Z'), cmds.map { it.cmd })

        val shapes = VisualOverlayParser.parseDrawShapes(
            """
            [
              {"type": "arrow", "from_target": "Source Button", "to_target": "Export Icon", "color": "cyan"},
              {"type": "line", "target": "Header Title", "brush": "highlighter", "color": "yellow"},
              {"type": "line", "target": "Header Title", "brush": "marker", "color": "pink"}
            ]
            """.trimIndent()
        )
        val targets = DrawTargetGrounder.collectUniqueTargets(shapes)
        assertEquals(listOf("Source Button", "Export Icon", "Header Title"), targets)

        val visionJson = """
            {
              "targets": {
                "Source Button": {"found": true, "box_2d": [200, 100, 300, 300]},
                "Export Icon": {"found": true, "box_2d": [700, 800, 800, 900]},
                "Header Title": {"found": true, "box_2d": [100, 200, 160, 600]}
              }
            }
        """.trimIndent()
        val boxes = DrawTargetGrounder.parseMultiTargetBoxes(visionJson, targets)
        val (grounded, count) = DrawTargetGrounder.applyGroundedBoxes(shapes, boxes)
        assertTrue(count >= 4)
        assertEquals(0.20f, grounded[0].x1, 0.001f)
        assertEquals(0.85f, grounded[0].x2, 0.001f)
        // Highlighter centers vertically over the text line (0.13); marker underlines below bottom (0.168)
        assertEquals(0.13f, grounded[1].y1, 0.001f)
        assertTrue(grounded[2].y1 > 0.16f)

        val withBox = LocateAndTapTool.parseVisualBox(
            """{"found": true, "box_2d": [200, 300, 400, 700], "label": "Export button"}"""
        )
        assertNotNull(withBox)
        assertEquals(0.50f, withBox!!.xNorm01, 0.001f)
    }

    @Test
    fun htmlBuilderEnforcesStrictOfflineCspAndTransparentFullscreenCss() {
        val svgFrag = """
            ```html
            <svg viewBox="0 0 1000 1000"><path d="M200 700 Q300 400 400 200" stroke="var(--accent)"/></svg>
            ```
        """.trimIndent()

        // 1. Fullscreen transparent projection wrapper
        val full = VisualOverlayHtmlBuilder.wrapFullscreenProjectionHtml(svgFrag, "#38BDF8")
        assertTrue(full.contains(VisualOverlayHtmlBuilder.STRICT_OFFLINE_CSP))
        assertTrue(full.contains("background: transparent !important;"))
        assertTrue(full.contains("width: 100vw;"))
        assertTrue(full.contains("height: 100vh;"))
        assertTrue(full.contains("overflow: hidden;"))
        assertTrue(full.contains("--accent: #38BDF8;"))
        assertTrue(full.contains("<svg viewBox=\"0 0 1000 1000\">"))
        assertFalse(full.contains("```"))

        // Strips any permissive CSP from full documents
        val hostileDoc = """
            <!DOCTYPE html>
            <html><head><meta http-equiv="Content-Security-Policy" content="default-src *"><title>X</title></head><body><svg></svg></body></html>
        """.trimIndent()
        val safeFull = VisualOverlayHtmlBuilder.wrapFullscreenProjectionHtml(hostileDoc, "bad")
        assertTrue(safeFull.contains(VisualOverlayHtmlBuilder.STRICT_OFFLINE_CSP))
        assertFalse(safeFull.contains("default-src *"))
        assertTrue(safeFull.contains("--accent: #F0B44C;"))

        // 2. Card HTML wrapper
        val card = VisualOverlayHtmlBuilder.wrapCustomHtml("<div><h3>Water Cycle</h3></div>", "#F472B6")
        assertTrue(card.contains(VisualOverlayHtmlBuilder.STRICT_OFFLINE_CSP))
        assertTrue(card.contains("--accent: #F472B6;"))
        assertTrue(card.contains("<h3>Water Cycle</h3>"))
    }

    @Test
    fun visualOverlayManagerLifecycleAndPresetFreeToolsDirectAndVisionModes() = runTest {
        var fakeNowMs = 50_000L
        val manager = JarvisVisualOverlayManager(settingsStore = null, clock = { fakeNowMs })
        assertFalse(manager.isHostAttached())

        val settings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.FLASH_LITE_35.apiId,
            strongModel = GeminiModel.NEON.apiId
        )

        val drawDecisions = mutableListOf<String>()
        val drawTool = DrawOnScreenTool(
            visualOverlayManager = manager,
            settingsProvider = { settings },
            screenCaptureOverride = { byteArrayOf(1, 2, 3) to "ok" },
            visionGeneratorOverride = { decision, jpeg, _, _ ->
                assertNotNull("Expected screen JPEG in Vision Artist mode", jpeg)
                drawDecisions.add("${decision.tier}:${decision.model}:${decision.thinkingLevel}")
                """[{"type":"circle","x":500,"y":400,"r":100,"brush":"marker","color":"pink","delay_ms":0},{"type":"arrow","x1":200,"y1":700,"x2":450,"y2":440,"brush":"neon","color":"cyan","delay_ms":160}]"""
            }
        )

        val projectDecisions = mutableListOf<String>()
        val projectTool = ProjectOnScreenTool(
            visualOverlayManager = manager,
            settingsProvider = { settings },
            screenCaptureOverride = { byteArrayOf(4, 5, 6) to "ok" },
            visionGeneratorOverride = { decision, jpeg, _, _ ->
                assertNotNull("Expected screen JPEG in Vision Projection mode", jpeg)
                projectDecisions.add("${decision.tier}:${decision.model}:${decision.thinkingLevel}")
                """```html
                <svg viewBox="0 0 1000 1000" style="width:100vw;height:100vh;background:transparent">
                  <text x="500" y="200">Condensation</text>
                </svg>
                ```""".trimIndent()
            }
        )
        val dismissTool = DismissVisualOverlayTool(manager)

        assertEquals("draw_on_screen", drawTool.spec.name)
        assertEquals(RiskLevel.SAFE, drawTool.spec.defaultRisk)
        assertEquals("project_on_screen", projectTool.spec.name)
        assertEquals(RiskLevel.SAFE, projectTool.spec.defaultRisk)
        assertEquals("dismiss_visual_overlay", dismissTool.spec.name)
        assertEquals(RiskLevel.SAFE, dismissTool.spec.defaultRisk)

        // 1. DrawOnScreenTool direct shapes_json mode (0ms, replace=false default, duration=60s default in v6.0.0)
        val directDraw = drawTool.execute(
            JSONObject()
                .put("brush", "highlighter")
                .put("accent_color", "yellow")
                .put("shapes_json", """[{"type":"line","x1":100,"y1":300,"x2":800,"y2":300}]""")
        )
        assertTrue(directDraw.success)
        assertEquals("draw", directDraw.data!!.getString("kind"))
        assertEquals("highlighter", directDraw.data!!.getString("brush"))
        assertEquals(1, manager.activeOverlays.value.size)
        assertEquals(60f, manager.activeOverlays.value.first().durationSec, 0.001f)
        assertEquals(DrawBrush.HIGHLIGHTER, manager.activeOverlays.value.first().shapes.first().brush)

        // 2. DrawOnScreenTool Vision Scene Marker Artist mode: simple mark -> FAST (gemini-4-hydrogen LOW)
        val quickVisionDraw = drawTool.execute(
            JSONObject()
                .put("prompt", "Circle the button in pink")
                .put("brush", "marker")
                .put("inspect_screen", true)
        )
        assertTrue(quickVisionDraw.success)
        assertEquals("gemini-4-hydrogen", quickVisionDraw.data!!.getString("model_used"))
        assertEquals("fast", quickVisionDraw.data!!.getString("tier"))
        assertEquals("FAST:gemini-4-hydrogen:LOW", drawDecisions.last())
        assertEquals(2, manager.activeOverlays.value.size) // layered (replace=false default)

        // 3. DrawOnScreenTool Vision Scene Marker Artist mode: complex diagram -> DEEP (gemini-4-neon LOW)
        val complexVisionDraw = drawTool.execute(
            JSONObject()
                .put("prompt", "Sketch the water cycle diagram over this photo of the ocean and clouds")
                .put("inspect_screen", true)
        )
        assertTrue(complexVisionDraw.success)
        assertEquals("gemini-4-neon", complexVisionDraw.data!!.getString("model_used"))
        assertEquals("deep", complexVisionDraw.data!!.getString("tier"))
        assertEquals("DEEP:gemini-4-neon:LOW", drawDecisions.last())
        assertEquals(3, manager.activeOverlays.value.size)

        // 4. ProjectOnScreenTool Vision Scene Projection mode: auto defaults to DEEP (gemini-4-neon MEDIUM), fullscreen 100% transparent
        val sceneProj = projectTool.execute(
            JSONObject()
                .put("prompt", "Project the animated water cycle onto the live photo of sea and clouds")
                .put("mode", "fullscreen")
                .put("inspect_screen", true)
                .put("duration_sec", 0)
        )
        assertTrue(sceneProj.success)
        assertEquals("project", sceneProj.data!!.getString("kind"))
        assertEquals("fullscreen", sceneProj.data!!.getString("mode"))
        assertEquals("gemini-4-neon", sceneProj.data!!.getString("model_used"))
        assertEquals("DEEP:gemini-4-neon:MEDIUM", projectDecisions.last())
        assertEquals(1, manager.activeOverlays.value.size) // replace=true default
        val projItem = manager.activeOverlays.value.first()
        assertEquals(VisualOverlayKind.PROJECT, projItem.kind)
        assertEquals(ProjectionMode.FULLSCREEN, projItem.projectionMode)
        assertEquals("gemini-4-neon", projItem.modelUsed)
        assertTrue(projItem.html.contains("Condensation"))
        assertFalse(projItem.html.contains("```"))

        // 5. ProjectOnScreenTool frontier complexity -> FRONTIER (gemini-4-carbon MEDIUM)
        val frontierProj = projectTool.execute(
            JSONObject()
                .put("prompt", "Project a quantum interference diagram")
                .put("complexity", "frontier")
                .put("inspect_screen", true)
                .put("replace", false)
                .put("duration_sec", 0)
        )
        assertTrue(frontierProj.success)
        assertEquals("gemini-4-carbon", frontierProj.data!!.getString("model_used"))
        assertEquals("FRONTIER:gemini-4-carbon:MEDIUM", projectDecisions.last())
        assertEquals(2, manager.activeOverlays.value.size)

        // 6. ProjectOnScreenTool direct card mode + SVG shorthand
        val directCard = projectTool.execute(
            JSONObject()
                .put("mode", "card")
                .put("title", "Radar")
                .put("svg", "<svg viewBox=\"0 0 100 100\"><circle cx=\"50\" cy=\"50\" r=\"40\"/></svg>")
                .put("card_width", 380)
                .put("card_height", 260)
                .put("replace", false)
                .put("duration_sec", 5)
        )
        assertTrue(directCard.success)
        assertEquals("card", directCard.data!!.getString("mode"))
        assertEquals(380, directCard.data!!.getInt("card_width"))
        assertEquals(3, manager.activeOverlays.value.size)

        // Prune expired deterministically
        fakeNowMs += 6_000L
        assertEquals(1, manager.pruneExpired())
        assertEquals(2, manager.activeOverlays.value.size)

        // Dismiss specific & dismiss all
        val firstId = manager.activeOverlays.value.first().id
        val dismissOne = dismissTool.execute(JSONObject().put("overlay_id", firstId))
        assertTrue(dismissOne.success)
        assertEquals(1, dismissOne.data!!.getInt("dismissed_count"))
        assertEquals(1, manager.activeOverlays.value.size)

        val dismissAll = dismissTool.execute(JSONObject())
        assertTrue(dismissAll.success)
        assertEquals(1, dismissAll.data!!.getInt("dismissed_count"))
        assertTrue(manager.activeOverlays.value.isEmpty())

        // Missing inputs fail cleanly
        assertFalse(drawTool.execute(JSONObject()).success)
        assertFalse(projectTool.execute(JSONObject()).success)
    }

    @Test
    fun zeroPresetsRemainAndRegistrationLiveCurationAmbientPillPersonaVerified() {
        val overlaySrc = File("src/main/java/com/jarvis/assistant/assist/JarvisVisualOverlay.kt").readText()
        val toolsSrc = File("src/main/java/com/jarvis/assistant/tools/VisualOverlayTools.kt").readText()
        val registrySrc = File("src/main/java/com/jarvis/assistant/tools/ToolRegistry.kt").readText()
        val liveSrc = File("src/main/java/com/jarvis/assistant/voice/GeminiLiveClient.kt").readText()

        // 1. Verify ZERO canned presets or ShowVisualOverlayTool remain
        assertFalse("VisualPreset must be removed", overlaySrc.contains("enum class VisualPreset"))
        assertFalse("VisualEntryItem must be removed", overlaySrc.contains("data class VisualEntryItem"))
        assertFalse("JarvisVisualCardView must be removed", overlaySrc.contains("class JarvisVisualCardView"))
        assertFalse("ShowVisualOverlayTool must be removed", toolsSrc.contains("class ShowVisualOverlayTool"))
        assertFalse("show_visual_overlay must be removed from ToolRegistry", registrySrc.contains("ShowVisualOverlayTool"))
        assertFalse("show_visual_overlay must be removed from GeminiLiveClient", liveSrc.contains("show_visual_overlay"))

        // 2. Verify new tools registered in ToolRegistry
        assertTrue(registrySrc.contains("DrawOnScreenTool("))
        assertTrue(registrySrc.contains("ProjectOnScreenTool("))
        assertTrue(registrySrc.contains("DismissVisualOverlayTool("))

        // 3. Verify GeminiLiveClient curates project_on_screen, draw_on_screen, dismiss_visual_overlay within 40-tool cap
        val specs = listOf(
            ToolSpec("deep_think_specialist", "Deep think"),
            ToolSpec("project_on_screen", "Project scene hologram"),
            ToolSpec("draw_on_screen", "Draw over screen"),
            ToolSpec("dismiss_visual_overlay", "Dismiss HUD overlay")
        ) + (1..55).map { ToolSpec("filler_tool_$it", "Filler $it") }

        val selected = GeminiLiveClient.selectLiveTools(specs)
        assertEquals(GeminiLiveClient.MAX_LIVE_TOOLS, selected.size)
        val selectedNames = selected.map { it.name }
        assertTrue("project_on_screen must be curated for Gemini Live", "project_on_screen" in selectedNames)
        assertTrue("draw_on_screen must be curated for Gemini Live", "draw_on_screen" in selectedNames)
        assertTrue("dismiss_visual_overlay must be curated for Gemini Live", "dismiss_visual_overlay" in selectedNames)
        assertFalse("show_visual_overlay must not be curated", "show_visual_overlay" in selectedNames)
        assertTrue(GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY.size <= GeminiLiveClient.MAX_LIVE_TOOLS)

        // 4. Verify Ambient Pill humanization
        assertEquals("Projecting HUD", AmbientPillStateResolver.humanizeActionLabel("Live • project_on_screen"))
        assertEquals("Drawing HUD", AmbientPillStateResolver.humanizeActionLabel("Live • draw_on_screen"))
        assertEquals("Clearing HUD", AmbientPillStateResolver.humanizeActionLabel("Step 1 • dismiss_visual_overlay"))

        // 5. Verify DeepThinkSpecialistTool exposes optional complexity param
        val dtTool = DeepThinkSpecialistTool(context = null, settingsProvider = { JarvisSettings() })
        val complexityParam = dtTool.spec.params.firstOrNull { it.name == "complexity" }
        assertNotNull(complexityParam)
        assertFalse(complexityParam!!.required)
        assertEquals(listOf("auto", "deep", "frontier"), complexityParam.enumValues)

        // 6. Verify JarvisPersona doctrine references draw_on_screen, project_on_screen, dismiss_visual_overlay, Neon/Carbon
        val prompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery 90%",
            memories = emptyList()
        )
        assertTrue(prompt.contains("draw_on_screen"))
        assertTrue(prompt.contains("project_on_screen"))
        assertTrue(prompt.contains("dismiss_visual_overlay"))
        assertTrue(prompt.contains("Gemini 4 Neon"))
        assertTrue(prompt.contains("Gemini 4 Carbon"))
        assertFalse(prompt.contains("show_visual_overlay"))
    }

    @Test
    fun geminiRequestSanitizesTurnSequenceAndAppliesThinkingAwareTokenBudgets() {
        val neonClient = GeminiLlmClient(apiKey = "k", model = GeminiModel.NEON.apiId)
        val carbonClient = GeminiLlmClient(apiKey = "k", model = GeminiModel.CARBON.apiId)
        val hydrogenClient = GeminiLlmClient(apiKey = "k", model = GeminiModel.HYDROGEN.apiId)
        val flashLiteClient = GeminiLlmClient(apiKey = "k", model = GeminiModel.FLASH_LITE_35.apiId)

        // 1. Token budget floors prevent thinking starvation on Neon / Carbon / Hydrogen / Flash-Lite
        val neonBody = neonClient.buildRequestBody(
            systemPrompt = "You are JARVIS",
            messages = listOf(
                // Malformed leading turns: Assistant + orphaned ToolOutput BEFORE first plain User
                LlmMessage.Assistant("Stale previous reply"),
                LlmMessage.ToolOutput("orphan_0", "draw_on_screen", "stale output"),
                LlmMessage.User("Draw a hat on the person"),
                // Dangling model functionCall immediately followed by a plain user turn
                LlmMessage.Assistant(
                    content = "",
                    toolCalls = listOf(ToolCall("dangling_1", "draw_on_screen", JSONObject().put("prompt", "hat")))
                ),
                LlmMessage.User("Try again with a top hat"),
                // Orphaned ToolOutput after a plain user turn (no preceding model functionCall)
                LlmMessage.ToolOutput("orphan_1", "draw_on_screen", "orphaned result"),
                // Valid tool-call / tool-output pair
                LlmMessage.Assistant(
                    content = "",
                    toolCalls = listOf(ToolCall("ok_1", "draw_on_screen", JSONObject().put("prompt", "top hat")))
                ),
                LlmMessage.ToolOutput("ok_1", "draw_on_screen", "Drew 5 strokes")
            ),
            tools = emptyList()
        )

        val neonMaxTokens = neonBody.getJSONObject("generationConfig").getInt("maxOutputTokens")
        assertTrue("Expected neon maxOutputTokens >= 8192, got $neonMaxTokens", neonMaxTokens >= 8192)

        val carbonBody = carbonClient.buildRequestBody("sys", listOf(LlmMessage.User("Prove theorem")), emptyList())
        val carbonMaxTokens = carbonBody.getJSONObject("generationConfig").getInt("maxOutputTokens")
        assertTrue("Expected carbon maxOutputTokens >= 8192, got $carbonMaxTokens", carbonMaxTokens >= 8192)
        assertEquals(12288, carbonClient.effectiveMaxOutputTokens("gemini-4-carbon", "MEDIUM", 8192))

        val hydrogenBody = hydrogenClient.buildRequestBody("sys", listOf(LlmMessage.User("Hi")), emptyList())
        assertTrue(hydrogenBody.getJSONObject("generationConfig").getInt("maxOutputTokens") >= 4096)

        val flashLiteBody = flashLiteClient.buildRequestBody("sys", listOf(LlmMessage.User("Hi")), emptyList())
        assertTrue(flashLiteBody.getJSONObject("generationConfig").getInt("maxOutputTokens") >= 2048)

        // 2. Sanitized contents must start with plain user turn, have no dangling functionCall, and no orphaned functionResponse
        val contents = neonBody.getJSONArray("contents")
        assertEquals(4, contents.length())
        assertEquals("user", contents.getJSONObject(0).getString("role"))
        assertEquals("Draw a hat on the person", contents.getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"))
        assertEquals("user", contents.getJSONObject(1).getString("role"))
        assertEquals("Try again with a top hat", contents.getJSONObject(1).getJSONArray("parts").getJSONObject(0).getString("text"))
        assertEquals("model", contents.getJSONObject(2).getString("role"))
        assertTrue(contents.getJSONObject(2).getJSONArray("parts").getJSONObject(0).has("functionCall"))
        assertEquals("user", contents.getJSONObject(3).getString("role"))
        assertTrue(contents.getJSONObject(3).getJSONArray("parts").getJSONObject(0).has("functionResponse"))

        // 3. StreamAccumulator tracks finishReason from SSE chunk (even when content has no spoken text)
        val acc = GeminiLlmClient.StreamAccumulator()
        neonClient.consumeSseChunk(
            """{"candidates":[{"content":{"role":"model","parts":[{"thought":true,"text":"thinking..."}]},"finishReason":"MAX_TOKENS"}]}""",
            acc
        )
        assertEquals("MAX_TOKENS", acc.finishReason)
        assertEquals("", acc.toResponse().text)
    }

    @Test
    fun geminiDeepThinkRequestSupportsResponseMimeTypeAndHighTokenBudget() {
        val neonClient = GeminiLlmClient(
            apiKey = "k",
            model = GeminiModel.NEON.apiId,
            thinkingLevel = ThinkingLevel.LOW.apiValue
        )
        val body = neonClient.buildDeepThinkRequestBody(
            task = "Return compact JSON shapes",
            imagesJpeg = listOf("Live screen" to byteArrayOf(1, 2, 3)),
            systemInstruction = "Marker artist",
            maxOutputTokens = 8192,
            temperature = 0.25,
            responseMimeType = "application/json"
        )
        val genCfg = body.getJSONObject("generationConfig")
        assertEquals("application/json", genCfg.getString("responseMimeType"))
        assertTrue("Expected deepThink maxOutputTokens >= 8192", genCfg.getInt("maxOutputTokens") >= 8192)
        assertEquals("LOW", genCfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))

        val carbonClient = GeminiLlmClient(apiKey = "k", model = GeminiModel.CARBON.apiId)
        val carbonDeep = carbonClient.buildDeepThinkRequestBody(
            task = "Project hologram",
            systemInstruction = "Architect"
        )
        assertEquals(12288, carbonDeep.getJSONObject("generationConfig").getInt("maxOutputTokens"))
        assertFalse(carbonDeep.getJSONObject("generationConfig").has("responseMimeType"))
    }

    @Test
    fun parseDrawShapesRecoversCompleteShapesFromTruncatedJsonArray() {
        // Model output truncated mid-array on MAX_TOKENS
        val truncatedArray = """
            [
              {"type":"freehand","points":[[340,260],[420,245],[560,245],[640,260]],"smooth":true,"brush":"marker","color":"#0F172A","stroke_width":8,"delay_ms":0},
              {"type":"rect","box_2d":[150,390,255,590],"corner_radius":8,"fill":true,"brush":"marker","color":"#0F172A","delay_ms":140},
              {"type":"text","text":"Top {Hat} \"Test\"","x":490,"y":120,"badge":false,"color":"#1D4ED8","delay_ms":280},
              {"type":"freehand","points":[[395,220],[460,218],[520,218],[58
        """.trimIndent()

        val recovered = VisualOverlayParser.parseDrawShapes(truncatedArray, defaultBrush = DrawBrush.MARKER)
        assertEquals("Should recover all 3 complete shapes before truncation", 3, recovered.size)
        assertEquals("freehand", recovered[0].type)
        assertEquals(4, recovered[0].points.size)
        assertEquals("rect", recovered[1].type)
        assertEquals("text", recovered[2].type)
        assertEquals("Top {Hat} \"Test\"", recovered[2].text)
        assertFalse(recovered[2].badge)
        assertEquals("#1D4ED8", recovered[2].color)

        // Also recovers from a truncated {"shapes":[...]} wrapper object with fenced markdown
        val truncatedWrapper = """
            ```json
            {"shapes":[{"type":"circle","x":500,"y":320,"rx":90,"ry":90,"color":"amber"},{"type":"line","x1":200,"y1":500,"x2":800,"y2":500,"color":"cyan"},{"type":"arrow","x1":100,"y1":
        """.trimIndent()
        val recoveredWrapper = VisualOverlayParser.parseDrawShapes(truncatedWrapper)
        assertEquals(2, recoveredWrapper.size)
        assertEquals("circle", recoveredWrapper[0].type)
        assertEquals("line", recoveredWrapper[1].type)

        // ModelRouter v6.3.0 fast-path: everyday sketches/hats/marks use Hydrogen LOW; worksheets stay Neon LOW
        val flashLiteSettings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.FLASH_LITE_35.apiId,
            strongModel = GeminiModel.NEON.apiId
        )
        assertEquals(
            GeminiModel.HYDROGEN.apiId,
            ModelRouter.route("Draw a top hat on the person in the photo", flashLiteSettings, TaskKind.DRAW).model
        )
        assertEquals(
            GeminiModel.NEON.apiId,
            ModelRouter.route("Arbeitsblatt ausfüllen mit den Antworten", flashLiteSettings, TaskKind.DRAW).model
        )
        assertEquals(
            GeminiModel.HYDROGEN.apiId,
            ModelRouter.route("Circle the Send button", flashLiteSettings, TaskKind.DRAW).model
        )
    }

    @Test
    fun orchestratorNeverFakesDoneWhenLastToolFailedAndModelReturnsBlankText() = runTest {
        val store = object : JarvisStore {
            override fun getMemoriesSnapshot(): List<JarvisMemory> = emptyList()
            override fun upsertMemory(key: String, content: String, category: String) = Unit
            override fun deleteMemoryByKey(key: String): Boolean = false
            override fun getProtocolsSnapshot(): List<JarvisProtocol> = emptyList()
            override fun logAudit(toolName: String, argumentsJson: String, riskLevel: RiskLevel, approved: Boolean, success: Boolean, summary: String) = Unit
        }
        val failingExecutor = object : ToolExecutor {
            override fun allSpecs(): List<ToolSpec> = listOf(
                ToolSpec("draw_on_screen", "Draw over screen", defaultRisk = RiskLevel.SAFE)
            )
            override fun findSpec(name: String): ToolSpec? = allSpecs().firstOrNull { it.name == name }
            override suspend fun execute(call: ToolCall): ToolResult = ToolResult(
                call.id,
                call.name,
                false,
                "Vision Screen Marker Artist (gemini-4-neon) did not return valid drawing shapes"
            )
        }

        // Turn 1 emits failing tool call; Turn 2 returns blank text (simulating MAX_TOKENS starvation)
        fun makeStarvedLlm(): LlmClient {
            var turn = 0
            return object : LlmClient {
                override suspend fun complete(systemPrompt: String, messages: List<LlmMessage>, tools: List<ToolSpec>): LlmResponse {
                    turn++
                    return if (turn == 1) {
                        LlmResponse("", listOf(ToolCall("t_fail", "draw_on_screen", JSONObject().put("prompt", "Draw a hat"))))
                    } else {
                        LlmResponse("   ")
                    }
                }
            }
        }

        val settings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.HYDROGEN.apiId,
            localReflexFirst = false,
            userTitle = "Sir"
        )

        val enOrchestrator = JarvisOrchestrator(
            toolExecutor = failingExecutor,
            store = store,
            settingsProvider = { settings },
            telemetrySummaryProvider = { "Battery 90%" },
            llmClientFactory = { makeStarvedLlm() }
        )
        val enOutcome = enOrchestrator.processUserInput("Draw a top hat on this photo", emptyList())
        assertFalse("Must NOT fake 'Done, Sir.' when last tool failed", enOutcome.reply.equals("Done, Sir.", ignoreCase = true))
        assertTrue("Expected honest failure prefix in English reply, got: ${enOutcome.reply}", enOutcome.reply.contains("couldn't complete", ignoreCase = true))
        assertTrue("Expected tool error detail in reply, got: ${enOutcome.reply}", enOutcome.reply.contains("did not return valid drawing shapes"))
        assertEquals(SpokenLanguage.ENGLISH, enOutcome.replyLanguage)

        val deOrchestrator = JarvisOrchestrator(
            toolExecutor = failingExecutor,
            store = store,
            settingsProvider = { settings },
            telemetrySummaryProvider = { "Battery 90%" },
            llmClientFactory = { makeStarvedLlm() }
        )
        val deOutcome = deOrchestrator.processUserInput("Zeichne einen Hut auf das Gesicht", emptyList())
        assertFalse("Must NOT fake 'Erledigt, Sir.' when last tool failed", deOutcome.reply.equals("Erledigt, Sir.", ignoreCase = true))
        assertTrue("Expected honest German failure reply, got: ${deOutcome.reply}", deOutcome.reply.contains("nicht abschließen", ignoreCase = true))
        assertEquals(SpokenLanguage.GERMAN, deOutcome.replyLanguage)

        // Vision overlay tools also convert thrown IOException into clean failed ToolExecutionOutput
        val manager = JarvisVisualOverlayManager(settingsStore = null)
        val failingDrawTool = DrawOnScreenTool(
            visualOverlayManager = manager,
            settingsProvider = { settings },
            screenCaptureOverride = { byteArrayOf(1, 2, 3) to "ok" },
            visionGeneratorOverride = { _, _, _, _ -> throw IOException("token budget exhausted") }
        )
        val drawOut = failingDrawTool.execute(JSONObject().put("prompt", "Draw a hat"))
        assertFalse(drawOut.success)
        assertTrue(drawOut.message.contains("token budget exhausted"))
    }

    @Test
    fun textBoxParserStylesNewlinesGeometryAndInkColorsVerified() {
        // 1. TextBoxStyle wire parsing
        assertEquals(5, TextBoxStyle.entries.size)
        assertEquals(TextBoxStyle.GLASS, TextBoxStyle.fromWire("glass"))
        assertEquals(TextBoxStyle.PAPER, TextBoxStyle.fromWire("paper"))
        assertEquals(TextBoxStyle.STICKY, TextBoxStyle.fromWire("sticky"))
        assertEquals(TextBoxStyle.TRANSPARENT, TextBoxStyle.fromWire("transparent"))
        assertEquals(TextBoxStyle.OUTLINE, TextBoxStyle.fromWire("outline"))
        assertEquals(TextBoxStyle.GLASS, TextBoxStyle.fromWire("unknown"))

        // 2. Worksheet ink colors: black (#0F172A), navy (#1E3A8A), blue (#2563EB)
        assertEquals("black", VisualOverlayParser.normalizeAccentColor("black"))
        assertEquals("navy", VisualOverlayParser.normalizeAccentColor("navy"))
        assertEquals("blue", VisualOverlayParser.normalizeAccentColor("blue"))
        assertEquals(0xFF0F172A.toInt(), VisualOverlayColors.resolvePalette("black", HudColorTheme.JARVIS_AMBER).primaryArgb)
        assertEquals(0xFF1E3A8A.toInt(), VisualOverlayColors.resolvePalette("navy", HudColorTheme.JARVIS_AMBER).primaryArgb)
        assertEquals(0xFF2563EB.toInt(), VisualOverlayColors.resolvePalette("blue", HudColorTheme.JARVIS_AMBER).primaryArgb)

        // 3. Parse textbox + sticky + note + callout_box with preserved \n newlines, box_2d, x/y default width & auto-height
        val longMultiline = "Line 1: Quadratic formula\nLine 2: x = (-b ± √(b² - 4ac)) / 2a\nLine 3: x₁ = 2, x₂ = -3"
        val raw = """
            [
              {
                "type": "textbox",
                "title": "Task 1 Solution",
                "text": "Line 1: Quadratic formula\nLine 2: x = (-b ± √(b² - 4ac)) / 2a\nLine 3: x₁ = 2, x₂ = -3",
                "x": 100,
                "y": 220,
                "box_style": "paper",
                "align": "center",
                "font_size": 17,
                "color": "navy"
              },
              {
                "type": "sticky",
                "title": "Reminder",
                "content": "Review step 2\nDouble-check units",
                "box_2d": [500, 120, 720, 820],
                "text_align": "right",
                "color": "black"
              },
              {
                "type": "note",
                "text": "Answer: 42\nVerified",
                "x": 200,
                "y": 400,
                "width": 450,
                "height": 140,
                "style": "transparent",
                "color": "blue"
              },
              {
                "type": "callout_box",
                "text": "Outlined note",
                "target": "Question 3 blank",
                "width": 520,
                "style": "outline"
              }
            ]
        """.trimIndent()

        val shapes = VisualOverlayParser.parseDrawShapes(raw)
        assertEquals(4, shapes.size)

        // First: textbox with x/y, default width 0.38, auto-height (y2 == 0f), preserved newlines, paper + navy
        val tb1 = shapes[0]
        assertEquals("textbox", tb1.type)
        assertEquals("Task 1 Solution", tb1.title)
        assertEquals(longMultiline, tb1.text)
        assertTrue("Newlines must be preserved verbatim", tb1.text.contains("\n"))
        assertEquals(3, tb1.text.lines().size)
        assertEquals(0.10f, tb1.x1, 0.001f)
        assertEquals(0.22f, tb1.y1, 0.001f)
        assertEquals(0.48f, tb1.x2, 0.001f) // 0.10 + default 0.38
        assertEquals(0f, tb1.y2, 0.001f)    // omitted height -> auto-height
        assertEquals(TextBoxStyle.PAPER, tb1.boxStyle)
        assertEquals("center", tb1.textAlign)
        assertEquals(17f, tb1.textSizeSp, 0.001f)
        assertEquals(10f, tb1.cornerRadius, 0.001f)
        assertEquals("navy", tb1.color)
        assertTrue(tb1.editable)

        // Second: sticky alias defaults to TextBoxStyle.STICKY + box_2d + black ink
        val tb2 = shapes[1]
        assertEquals("textbox", tb2.type)
        assertEquals(TextBoxStyle.STICKY, tb2.boxStyle)
        assertEquals("Reminder", tb2.title)
        assertEquals("Review step 2\nDouble-check units", tb2.text)
        assertEquals(0.12f, tb2.x1, 0.001f)
        assertEquals(0.50f, tb2.y1, 0.001f)
        assertEquals(0.82f, tb2.x2, 0.001f)
        assertEquals(0.72f, tb2.y2, 0.001f)
        assertEquals("right", tb2.textAlign)
        assertEquals(15f, tb2.textSizeSp, 0.001f)
        assertEquals("black", tb2.color)

        // Third: note alias -> textbox with explicit width/height + transparent + blue
        val tb3 = shapes[2]
        assertEquals("textbox", tb3.type)
        assertEquals(TextBoxStyle.TRANSPARENT, tb3.boxStyle)
        assertEquals("Answer: 42\nVerified", tb3.text)
        assertEquals(0.20f, tb3.x1, 0.001f)
        assertEquals(0.40f, tb3.y1, 0.001f)
        assertEquals(0.65f, tb3.x2, 0.001f)
        assertEquals(0.54f, tb3.y2, 0.001f)
        assertEquals("blue", tb3.color)

        // Fourth: target anchor with explicit width preserved prior to grounding
        val tb4 = shapes[3]
        assertEquals("textbox", tb4.type)
        assertEquals("Question 3 blank", tb4.target)
        assertEquals(TextBoxStyle.OUTLINE, tb4.boxStyle)
        assertEquals(0f, tb4.x1, 0.001f)
        assertEquals(0f, tb4.y1, 0.001f)
        assertEquals(0.52f, tb4.x2, 0.001f)

        // Text up to 1200 chars preserved
        val hugeText = "A".repeat(1350)
        val parsedHuge = VisualOverlayParser.parseDrawShapes(
            JSONArray().put(JSONObject().put("type", "textbox").put("text", hugeText)).toString()
        )
        assertEquals(1, parsedHuge.size)
        assertEquals(1200, parsedHuge.first().text.length)
    }

    @Test
    fun addTextBoxToolDirectBatchVisionModesAndTargetGroundingVerified() = runTest {
        val manager = JarvisVisualOverlayManager(settingsStore = null)
        val settings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.FLASH_LITE_35.apiId,
            strongModel = GeminiModel.NEON.apiId
        )

        val visionDecisions = mutableListOf<String>()
        val textBoxTool = AddTextBoxTool(
            visualOverlayManager = manager,
            settingsProvider = { settings },
            screenCaptureOverride = { byteArrayOf(7, 8, 9) to "ok" },
            visionGeneratorOverride = { decision, jpeg, _, _ ->
                assertNotNull("Expected live screenshot in Vision Auto-Placement mode", jpeg)
                visionDecisions.add("${decision.tier}:${decision.model}")
                """[{"type":"textbox","title":"Q1","text":"x = 4\ny = 7","x":180,"y":280,"width":360,"box_style":"paper","color":"navy"},{"type":"textbox","text":"Photosynthesis converts light into chemical energy.","x":180,"y":520,"width":640,"box_style":"transparent","color":"black"}]"""
            }
        )

        assertEquals("add_text_box", textBoxTool.spec.name)
        assertEquals(RiskLevel.SAFE, textBoxTool.spec.defaultRisk)

        // 1. Single text box mode (default duration 60s, replace=false)
        val singleOut = textBoxTool.execute(
            JSONObject()
                .put("title", "Formula")
                .put("text", "E = mc²\nc = 299,792,458 m/s")
                .put("x", 120)
                .put("y", 200)
                .put("style", "glass")
                .put("align", "left")
                .put("font_size", 16)
                .put("accent_color", "cyan")
        )
        assertTrue(singleOut.success)
        assertEquals("draw", singleOut.data!!.getString("kind"))
        assertEquals(1, singleOut.data!!.getInt("box_count"))
        assertEquals(1, manager.activeOverlays.value.size)
        val firstOverlay = manager.activeOverlays.value.first()
        assertEquals(VisualOverlayKind.DRAW, firstOverlay.kind)
        assertEquals(60f, firstOverlay.durationSec, 0.001f)
        assertEquals("textbox", firstOverlay.shapes.first().type)
        assertEquals("Formula", firstOverlay.shapes.first().title)
        assertEquals("E = mc²\nc = 299,792,458 m/s", firstOverlay.shapes.first().text)
        assertEquals(TextBoxStyle.GLASS, firstOverlay.shapes.first().boxStyle)

        // 2. Multi-box boxes_json mode stacks cleanly (replace=false default)
        val batchOut = textBoxTool.execute(
            JSONObject()
                .put("style", "paper")
                .put("accent_color", "navy")
                .put(
                    "boxes_json",
                    """[{"text":"Answer 1:\n12 cm","x":100,"y":300},{"text":"Answer 2:\n24 cm²","x":100,"y":500,"style":"sticky"}]"""
                )
        )
        assertTrue(batchOut.success)
        assertEquals(2, batchOut.data!!.getInt("box_count"))
        assertEquals(2, manager.activeOverlays.value.size)
        val batchShapes = manager.activeOverlays.value.last().shapes
        assertEquals(2, batchShapes.size)
        assertEquals(TextBoxStyle.PAPER, batchShapes[0].boxStyle)
        assertEquals("navy", batchShapes[0].color)
        assertEquals(TextBoxStyle.STICKY, batchShapes[1].boxStyle)

        // 3. Vision Auto-Placement prompt mode (worksheet -> Neon, thinking_level LOW, preserves smart paper/transparent styles)
        val visionOut = textBoxTool.execute(
            JSONObject()
                .put("prompt", "Fill the worksheet blanks with clean text boxes")
                .put("inspect_screen", true)
        )
        assertTrue(visionOut.success)
        assertEquals(2, visionOut.data!!.getInt("box_count"))
        assertEquals("gemini-4-neon", visionOut.data!!.getString("model_used"))
        assertEquals("LOW", visionOut.data!!.getString("thinking_level"))
        assertEquals("DEEP:gemini-4-neon", visionDecisions.last())
        assertEquals(3, manager.activeOverlays.value.size)
        val visionShapes = manager.activeOverlays.value.last().shapes
        assertEquals(TextBoxStyle.PAPER, visionShapes[0].boxStyle)
        assertEquals("navy", visionShapes[0].color)
        assertEquals("x = 4\ny = 7", visionShapes[0].text)
        assertEquals(TextBoxStyle.TRANSPARENT, visionShapes[1].boxStyle)
        assertEquals("black", visionShapes[1].color)

        // 4. Frontier complexity preserves Carbon MEDIUM thinking
        val frontierOut = textBoxTool.execute(
            JSONObject()
                .put("prompt", "Place formal proof steps in text boxes")
                .put("complexity", "frontier")
                .put("inspect_screen", true)
                .put("replace", true)
        )
        assertTrue(frontierOut.success)
        assertEquals("gemini-4-carbon", frontierOut.data!!.getString("model_used"))
        assertEquals("MEDIUM", frontierOut.data!!.getString("thinking_level"))
        assertEquals(1, manager.activeOverlays.value.size)

        // 5. DrawTargetGrounder grounds "textbox" targets (min width 0.24f and preserves larger explicit width)
        val targetBoxes = VisualOverlayParser.parseDrawShapes(
            """
            [
              {"type": "textbox", "text": "Compact answer", "target": "Blank A", "style": "transparent"},
              {"type": "textbox", "text": "Wide explanation", "target": "Blank A", "width": 500, "style": "paper"}
            ]
            """.trimIndent()
        )
        val resolvedBoxes = DrawTargetGrounder.parseMultiTargetBoxes(
            """{"targets": {"Blank A": {"found": true, "box_2d": [300, 200, 360, 320]}}}""",
            DrawTargetGrounder.collectUniqueTargets(targetBoxes)
        )
        val (groundedBoxes, groundedCount) = DrawTargetGrounder.applyGroundedBoxes(targetBoxes, resolvedBoxes)
        assertEquals(2, groundedCount)
        // Compact: box width 0.12 < 0.24 -> expanded to left01 + 0.24 = 0.44
        assertEquals(0.20f, groundedBoxes[0].x1, 0.001f)
        assertEquals(0.30f, groundedBoxes[0].y1, 0.001f)
        assertEquals(0.44f, groundedBoxes[0].x2, 0.001f)
        assertEquals(0.36f, groundedBoxes[0].y2, 0.001f)
        // Wide explicit width 0.50 > 0.24 -> preserved: left01 + 0.50 = 0.70
        assertEquals(0.20f, groundedBoxes[1].x1, 0.001f)
        assertEquals(0.70f, groundedBoxes[1].x2, 0.001f)

        // Missing inputs fail cleanly
        assertFalse(textBoxTool.execute(JSONObject()).success)
    }

    @Test
    fun addTextBoxRegisteredCuratedHumanizedRoutedAndInPersona() {
        val registrySrc = File("src/main/java/com/jarvis/assistant/tools/ToolRegistry.kt").readText()
        assertTrue("AddTextBoxTool must be registered in ToolRegistry", registrySrc.contains("AddTextBoxTool("))

        // Curated in GeminiLiveClient.selectLiveTools() without pushing out any existing curated tool
        val specs = listOf(
            ToolSpec("deep_think_specialist", "Deep think"),
            ToolSpec("project_on_screen", "Project scene hologram"),
            ToolSpec("draw_on_screen", "Draw over screen"),
            ToolSpec("add_text_box", "Place on-screen text box"),
            ToolSpec("dismiss_visual_overlay", "Dismiss HUD overlay")
        ) + (1..55).map { ToolSpec("filler_tool_$it", "Filler $it") }
        val selected = GeminiLiveClient.selectLiveTools(specs)
        assertEquals(GeminiLiveClient.MAX_LIVE_TOOLS, selected.size)
        val selectedNames = selected.map { it.name }
        assertTrue("add_text_box must be curated for Gemini Live", "add_text_box" in selectedNames)
        assertTrue(GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY.size <= GeminiLiveClient.MAX_LIVE_TOOLS)

        // Humanized in AmbientPillStateResolver
        assertEquals("Adding text box", AmbientPillStateResolver.humanizeActionLabel("Live • add_text_box"))
        assertEquals("Adding text box", AmbientPillStateResolver.humanizeActionLabel("Step 1 • add_text_box"))

        // ModelRouter v6.3.0 fast-path: quick sticky notes/text boxes route to Hydrogen LOW, while worksheets/diagrams route to Neon LOW
        val flashLiteSettings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.FLASH_LITE_35.apiId,
            strongModel = GeminiModel.NEON.apiId
        )
        for (p in listOf(
            "Fill in the worksheet blanks with text boxes",
            "Arbeitsblatt mit Textfeldern ausfüllen",
            "Add a text box explaining this circuit diagram"
        )) {
            assertEquals(
                "Expected Neon for '$p'",
                GeminiModel.NEON.apiId,
                ModelRouter.route(p, flashLiteSettings, TaskKind.DRAW).model
            )
        }
        for (p in listOf(
            "Pin a sticky note reminder here",
            "Mach eine Notiz auf den Bildschirm"
        )) {
            assertEquals(
                "Expected Hydrogen fast-path for '$p'",
                GeminiModel.HYDROGEN.apiId,
                ModelRouter.route(p, flashLiteSettings, TaskKind.DRAW).model
            )
        }

        // JarvisPersona Operating Doctrine #15 references add_text_box & styles
        val prompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery 90%",
            memories = emptyList()
        )
        assertTrue(prompt.contains("add_text_box"))
        assertTrue(prompt.contains("paper"))
        assertTrue(prompt.contains("transparent"))
    }
}
