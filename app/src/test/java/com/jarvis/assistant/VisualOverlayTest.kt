package com.jarvis.assistant

import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.assist.AmbientPillStateResolver
import com.jarvis.assistant.assist.DrawShape
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.assist.SvgPathHelper
import com.jarvis.assistant.assist.VisualEntryItem
import com.jarvis.assistant.assist.VisualOverlayColors
import com.jarvis.assistant.assist.VisualOverlayHtmlBuilder
import com.jarvis.assistant.assist.VisualOverlayItem
import com.jarvis.assistant.assist.VisualOverlayParser
import com.jarvis.assistant.assist.VisualPreset
import com.jarvis.assistant.tools.DismissVisualOverlayTool
import com.jarvis.assistant.tools.DrawOnScreenTool
import com.jarvis.assistant.tools.DrawTargetGrounder
import com.jarvis.assistant.tools.LocateAndTapTool
import com.jarvis.assistant.tools.ShowVisualOverlayTool
import com.jarvis.assistant.tools.ToolSpec
import com.jarvis.assistant.voice.GeminiLiveClient
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VisualOverlayTest {

    @Test
    fun visualPresetWireParsingAndScreenAnnotationFlags() {
        val expected = listOf(
            Triple("custom", VisualPreset.CUSTOM, false to 25f),
            Triple("draw", VisualPreset.DRAW, true to 25f),
            Triple("timeline", VisualPreset.TIMELINE, false to 18f),
            Triple("bullet_points", VisualPreset.BULLET_POINTS, false to 18f),
            Triple("steps", VisualPreset.STEPS, false to 18f),
            Triple("stats", VisualPreset.STATS, false to 18f),
            Triple("highlight", VisualPreset.HIGHLIGHT, true to 10f),
            Triple("circle", VisualPreset.CIRCLE, true to 10f),
            Triple("callout", VisualPreset.CALLOUT, true to 10f)
        )
        assertEquals(9, VisualPreset.entries.size)
        for ((wire, preset, meta) in expected) {
            val (isAnnotation, expectedDuration) = meta
            assertEquals(preset, VisualPreset.fromWire(wire))
            assertEquals(preset, VisualPreset.fromWire("  ${wire.uppercase()} "))
            assertEquals(wire, preset.wireName)
            assertEquals(isAnnotation, preset.isScreenAnnotation)
            assertEquals(expectedDuration, preset.defaultDurationSec, 0.001f)
        }

        // Custom & Draw aliases
        for (alias in listOf("custom", "html", "svg", "diagram", "chart", "widget")) {
            assertEquals("Alias '$alias' should map to CUSTOM", VisualPreset.CUSTOM, VisualPreset.fromWire(alias))
        }
        for (alias in listOf("draw", "sketch", "annotate", "doodle", "freehand")) {
            assertEquals("Alias '$alias' should map to DRAW", VisualPreset.DRAW, VisualPreset.fromWire(alias))
        }

        assertEquals(VisualPreset.BULLET_POINTS, VisualPreset.fromWire("bullets"))
        assertEquals(VisualPreset.HIGHLIGHT, VisualPreset.fromWire("spotlight"))
        assertNull(VisualPreset.fromWire("unknown_preset"))
        assertNull(VisualPreset.fromWire(""))
        assertNull(VisualPreset.fromWire(null))
    }

    @Test
    fun visualOverlayParserHandlesTimelineBulletsStepsStatsJsonAndPlainText() {
        // 1. Timeline JSON
        val timelineJson = """
            [
              {"time": "09:00", "title": "Standup", "detail": "Engineering sync", "status": "done"},
              {"time": "11:30", "title": "Design Review", "detail": "HUD overlay spec", "status": "active"},
              {"time": "15:00", "title": "Launch", "status": "pending"}
            ]
        """.trimIndent()
        val timelineItems = VisualOverlayParser.parseItems(timelineJson, VisualPreset.TIMELINE)
        assertEquals(3, timelineItems.size)
        assertEquals("09:00", timelineItems[0].time)
        assertEquals("Standup", timelineItems[0].title)
        assertEquals("Engineering sync", timelineItems[0].detail)
        assertEquals("done", timelineItems[0].status)
        assertTrue(timelineItems[0].done)
        assertEquals("active", timelineItems[1].status)
        assertFalse(timelineItems[1].done)

        // 2. Bullet points JSON (string array) + plain text fallback
        val bulletJson = """["Arc reactor nominal", "Battery at 94%", "Mesh online"]"""
        val bulletFromJson = VisualOverlayParser.parseItems(bulletJson, VisualPreset.BULLET_POINTS)
        assertEquals(listOf("Arc reactor nominal", "Battery at 94%", "Mesh online"), bulletFromJson.map { it.title })

        val bulletPlain = """
            - First takeaway
            • Second takeaway
            3. Third takeaway
        """.trimIndent()
        val bulletFromPlain = VisualOverlayParser.parseItems(bulletPlain, VisualPreset.BULLET_POINTS)
        assertEquals(listOf("First takeaway", "Second takeaway", "Third takeaway"), bulletFromPlain.map { it.title })

        // 3. Steps JSON + plain checklist fallback
        val stepsJson = """
            ```json
            [
              {"title": "Open Settings", "done": true},
              {"title": "Enable Accessibility", "detail": "Allow Jarvis Pilot", "active": true},
              {"title": "Return to app"}
            ]
            ```
        """.trimIndent()
        val stepsItems = VisualOverlayParser.parseItems(stepsJson, VisualPreset.STEPS)
        assertEquals(3, stepsItems.size)
        assertTrue(stepsItems[0].done)
        assertEquals("done", stepsItems[0].status)
        assertEquals("active", stepsItems[1].status)
        assertEquals("Allow Jarvis Pilot", stepsItems[1].detail)

        val stepsPlain = "[x] Done step\n[ ] Next step"
        val parsedPlainSteps = VisualOverlayParser.parseItems(stepsPlain, VisualPreset.STEPS)
        assertEquals(2, parsedPlainSteps.size)
        assertTrue(parsedPlainSteps[0].done)
        assertEquals("Done step", parsedPlainSteps[0].title)
        assertFalse(parsedPlainSteps[1].done)
        assertEquals("Next step", parsedPlainSteps[1].title)

        // 4. Stats JSON + plain text fallback
        val statsJson = """[{"label": "Battery", "value": "92%", "note": "+4% fast charge"}, {"label": "Latency", "value": "390ms", "note": "Live"}]"""
        val statsItems = VisualOverlayParser.parseItems(statsJson, VisualPreset.STATS)
        assertEquals(2, statsItems.size)
        assertEquals("Battery", statsItems[0].title)
        assertEquals("92%", statsItems[0].value)
        assertEquals("+4% fast charge", statsItems[0].detail)

        val statsPlain = "CPU: 14% (Cool)\nRAM: 6.2 GB"
        val statsFromPlain = VisualOverlayParser.parseItems(statsPlain, VisualPreset.STATS)
        assertEquals(2, statsFromPlain.size)
        assertEquals("CPU", statsFromPlain[0].title)
        assertEquals("14%", statsFromPlain[0].value)
        assertEquals("Cool", statsFromPlain[0].detail)
        assertEquals("RAM", statsFromPlain[1].title)
        assertEquals("6.2 GB", statsFromPlain[1].value)

        // 5. Theme, semantic, and custom hex palette resolution
        val themePal = VisualOverlayColors.resolvePalette("theme", HudColorTheme.ARC_FROST)
        assertEquals(HudColorTheme.ARC_FROST.primaryArgb, themePal.primaryArgb)
        val emeraldPal = VisualOverlayColors.resolvePalette("emerald", HudColorTheme.JARVIS_AMBER)
        assertEquals(0xFF34D399.toInt(), emeraldPal.primaryArgb)
        val hexPal = VisualOverlayColors.resolvePalette("#00FF88", HudColorTheme.JARVIS_AMBER)
        assertEquals(0xFF00FF88.toInt(), hexPal.primaryArgb)
        assertEquals("#00FF88", VisualOverlayColors.toHexRgb(hexPal.primaryArgb))
    }

    @Test
    fun parseDrawShapesSupportsAllSevenTypesClampingAndTargetAnchors() {
        val raw = """
            ```json
            {
              "shapes": [
                {"type": "freehand", "points": [[100, 200], [300, 400], [500, 250]], "smooth": true, "closed": false, "color": "#00FF88", "stroke_width": 5},
                {"type": "arrow", "from": [100, 800], "to": [600, 300], "curve": 0.25, "label": "Look here", "color": "cyan"},
                {"type": "line", "x1": 0.1, "y1": 0.9, "x2": 0.9, "y2": 0.9, "dashed": true, "color": "amber"},
                {"type": "rect", "box_2d": [200, 100, 400, 700], "corner_radius": 16, "fill": true, "color": "emerald"},
                {"type": "circle", "box_2d": [500, 300, 700, 700], "color": "red"},
                {"type": "text", "text": "Tap Here", "x": 500, "y": 150, "badge": true, "text_size_sp": 18, "color": "white"},
                {"type": "svg_path", "svg_path": "M 100 100 L 500 500 Z", "color": "theme"},
                {"type": "arrow", "from_target": "Settings icon", "to_target": "Save button", "color": "cyan"},
                {"type": "rect", "target": "Search bar", "color": "amber"}
              ]
            }
            ```
        """.trimIndent()

        val shapes = VisualOverlayParser.parseDrawShapes(raw)
        assertEquals(9, shapes.size)

        // 1. freehand
        val fh = shapes[0]
        assertEquals("freehand", fh.type)
        assertEquals(3, fh.points.size)
        assertEquals(0.1f, fh.points[0].first, 0.001f)
        assertEquals(0.2f, fh.points[0].second, 0.001f)
        assertEquals(0.5f, fh.points[2].first, 0.001f)
        assertEquals(0.25f, fh.points[2].second, 0.001f)
        assertEquals("#00FF88", fh.color)
        assertEquals(5f, fh.strokeWidth, 0.001f)
        assertTrue(fh.smooth)
        assertFalse(fh.closed)

        // 2. arrow
        val arrow = shapes[1]
        assertEquals("arrow", arrow.type)
        assertEquals(0.1f, arrow.x1, 0.001f)
        assertEquals(0.8f, arrow.y1, 0.001f)
        assertEquals(0.6f, arrow.x2, 0.001f)
        assertEquals(0.3f, arrow.y2, 0.001f)
        assertEquals(0.25f, arrow.curve, 0.001f)
        assertEquals("Look here", arrow.label)
        assertEquals("cyan", arrow.color)

        // 3. line (0..1 normalized)
        val line = shapes[2]
        assertEquals("line", line.type)
        assertEquals(0.1f, line.x1, 0.001f)
        assertEquals(0.9f, line.y1, 0.001f)
        assertEquals(0.9f, line.x2, 0.001f)
        assertTrue(line.dashed)

        // 4. rect with box_2d [ymin, xmin, ymax, xmax]
        val rect = shapes[3]
        assertEquals("rect", rect.type)
        assertEquals(0.1f, rect.x1, 0.001f)
        assertEquals(0.2f, rect.y1, 0.001f)
        assertEquals(0.7f, rect.x2, 0.001f)
        assertEquals(0.4f, rect.y2, 0.001f)
        assertEquals(16f, rect.cornerRadius, 0.001f)
        assertTrue(rect.fill)

        // 5. circle with box_2d
        val circle = shapes[4]
        assertEquals("circle", circle.type)
        assertEquals(0.5f, circle.x1, 0.001f)
        assertEquals(0.6f, circle.y1, 0.001f)
        assertEquals(0.2f, circle.rx, 0.001f)
        assertEquals(0.1f, circle.ry, 0.001f)

        // 6. text
        val text = shapes[5]
        assertEquals("text", text.type)
        assertEquals("Tap Here", text.text)
        assertEquals(0.5f, text.x1, 0.001f)
        assertEquals(0.15f, text.y1, 0.001f)
        assertTrue(text.badge)
        assertEquals(18f, text.textSizeSp, 0.001f)

        // 7. svg_path
        val svg = shapes[6]
        assertEquals("svg_path", svg.type)
        assertEquals("M 100 100 L 500 500 Z", svg.svgPath)

        // 8 & 9. Target anchor fields preserved
        val targetArrow = shapes[7]
        assertEquals("Settings icon", targetArrow.fromTarget)
        assertEquals("Save button", targetArrow.toTarget)
        val targetRect = shapes[8]
        assertEquals("Search bar", targetRect.target)

        // Capping: > 48 shapes capped at 48, > 256 points capped at 256
        val manyShapes = JSONArray()
        val hugePts = JSONArray()
        for (p in 0 until 400) {
            hugePts.put(JSONArray().put(p * 3).put(p * 2))
        }
        manyShapes.put(JSONObject().put("type", "freehand").put("points", hugePts))
        for (i in 1..60) {
            manyShapes.put(JSONObject().put("type", "line").put("x1", 0).put("y1", i * 10).put("x2", 1200).put("y2", i * 10))
        }
        val capped = VisualOverlayParser.parseDrawShapes(manyShapes.toString())
        assertEquals(VisualOverlayParser.MAX_DRAW_SHAPES, capped.size)
        assertEquals(VisualOverlayParser.MAX_DRAW_POINTS, capped[0].points.size)
        assertTrue(capped[0].points.all { it.first in 0f..1f && it.second in 0f..1f })
        assertEquals(1f, capped[1].x2, 0.001f) // 1200 clamped cleanly to 1.0
    }

    @Test
    fun svgPathHelperTokenizesAllCommandsAndImplicitRepetitions() {
        val d = "M100,200 300,400 l50-25 H600 h-50 V700 v20 Q650 750 700 800 q10 20 30 40 C750 850 800 850 850 800 c5 5 10 5 15 0 Z"
        val cmds = SvgPathHelper.tokenizeSvgPath(d)

        assertEquals(
            listOf('M', 'L', 'l', 'H', 'h', 'V', 'v', 'Q', 'q', 'C', 'c', 'Z'),
            cmds.map { it.cmd }
        )
        assertEquals(listOf(100f, 200f), cmds[0].args)
        assertEquals(listOf(300f, 400f), cmds[1].args) // implicit L after M
        assertEquals(listOf(50f, -25f), cmds[2].args)
        assertEquals(listOf(600f), cmds[3].args)
        assertEquals(listOf(-50f), cmds[4].args)
        assertEquals(listOf(700f), cmds[5].args)
        assertEquals(listOf(20f), cmds[6].args)
        assertEquals(listOf(650f, 750f, 700f, 800f), cmds[7].args)
        assertEquals(listOf(10f, 20f, 30f, 40f), cmds[8].args)
        assertEquals(listOf(750f, 850f, 800f, 850f, 850f, 800f), cmds[9].args)
        assertEquals(listOf(5f, 5f, 10f, 5f, 15f, 0f), cmds[10].args)
        assertTrue(cmds[11].args.isEmpty())

        assertTrue(SvgPathHelper.tokenizeSvgPath("").isEmpty())
    }

    @Test
    fun visualOverlayHtmlBuilderInjectsStrictOfflineCspAndStarkCssVariables() {
        val fragment = """
            ```html
            <div class="box"><svg viewBox="0 0 100 40"><rect width="100" height="40"/></svg></div>
            ```
        """.trimIndent()
        val wrapped = VisualOverlayHtmlBuilder.wrapCustomHtml(fragment, "#38BDF8")

        assertTrue(wrapped.contains(VisualOverlayHtmlBuilder.STRICT_OFFLINE_CSP))
        assertTrue(wrapped.contains("default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:"))
        assertTrue(wrapped.contains("--accent: #38BDF8;"))
        assertTrue(wrapped.contains("--accent-soft: rgba(56, 189, 248, 0.16);"))
        assertTrue(wrapped.contains("--text:"))
        assertTrue(wrapped.contains("--muted:"))
        assertTrue(wrapped.contains("--border: rgba(56, 189, 248, 0.34);"))
        assertTrue(wrapped.contains("<svg viewBox=\"0 0 100 40\">"))
        assertFalse(wrapped.contains("```"))

        // Full HTML document strips any permissive CSP and injects strict CSP inside <head>
        val fullDoc = """
            <!DOCTYPE html>
            <html><head><meta http-equiv="Content-Security-Policy" content="default-src *"><title>T</title></head><body><canvas id="c"></canvas></body></html>
        """.trimIndent()
        val wrappedFull = VisualOverlayHtmlBuilder.wrapCustomHtml(fullDoc, "not-a-hex")
        assertTrue(wrappedFull.contains(VisualOverlayHtmlBuilder.STRICT_OFFLINE_CSP))
        assertFalse(wrappedFull.contains("default-src *"))
        assertTrue(wrappedFull.contains("--accent: #F0B44C;")) // clean fallback to Stark Amber
        assertTrue(wrappedFull.contains("<canvas id=\"c\"></canvas>"))
    }

    @Test
    fun drawTargetGrounderParsesMultiTargetBoxesAndSubstitutesCoordinates() {
        val shapes = VisualOverlayParser.parseDrawShapes(
            """
            [
              {"type": "arrow", "from_target": "Source Button", "to_target": "Export Icon", "color": "cyan"},
              {"type": "rect", "target": "Export Icon", "color": "emerald"},
              {"type": "line", "target": "Header Title", "color": "amber"},
              {"type": "circle", "target": "Source Button", "color": "red"},
              {"type": "text", "text": "Start", "target": "Source Button"}
            ]
            """.trimIndent()
        )
        val uniqueTargets = DrawTargetGrounder.collectUniqueTargets(shapes)
        assertEquals(listOf("Source Button", "Export Icon", "Header Title"), uniqueTargets)

        val visionJson = """
            {
              "targets": {
                "Source Button": {"found": true, "box_2d": [200, 100, 300, 300]},
                "Export Icon": {"found": true, "box_2d": [700, 800, 800, 900]},
                "Header Title": {"found": true, "box_2d": [100, 200, 160, 600]}
              }
            }
        """.trimIndent()

        val boxes = DrawTargetGrounder.parseMultiTargetBoxes(visionJson, uniqueTargets)
        assertEquals(3, boxes.size)

        val (grounded, matchCount) = DrawTargetGrounder.applyGroundedBoxes(shapes, boxes)
        assertTrue(matchCount >= 5)

        // Arrow from Source Button center (0.2, 0.25) -> Export Icon center (0.85, 0.75)
        val arrow = grounded[0]
        assertEquals(0.20f, arrow.x1, 0.001f)
        assertEquals(0.25f, arrow.y1, 0.001f)
        assertEquals(0.85f, arrow.x2, 0.001f)
        assertEquals(0.75f, arrow.y2, 0.001f)

        // Rect around Export Icon
        val rect = grounded[1]
        assertEquals(0.80f, rect.x1, 0.001f)
        assertEquals(0.70f, rect.y1, 0.001f)
        assertEquals(0.90f, rect.x2, 0.001f)
        assertEquals(0.80f, rect.y2, 0.001f)

        // Line underlines Header Title (left=0.20..right=0.60, y slightly below 0.16)
        val line = grounded[2]
        assertEquals(0.20f, line.x1, 0.001f)
        assertEquals(0.60f, line.x2, 0.001f)
        assertTrue(line.y1 > 0.16f && line.y1 < 0.18f)

        // Circle around Source Button
        val circle = grounded[3]
        assertEquals(0.20f, circle.x1, 0.001f)
        assertEquals(0.25f, circle.y1, 0.001f)
        assertTrue(circle.rx > 0.05f && circle.ry > 0.04f)

        // Text placed near Source Button
        val text = grounded[4]
        assertEquals(0.20f, text.x1, 0.001f)
        assertTrue(text.y1 < 0.20f)
    }

    @Test
    fun locateAndTapParseVisualBoxExtractsFullNormalizedBox2dAndFallback() {
        // Explicit box_2d [ymin, xmin, ymax, xmax] in 0..1000 space
        val withBox = LocateAndTapTool.parseVisualBox(
            """{"found": true, "box_2d": [200, 300, 400, 700], "label": "Export button", "is_sensitive": false}"""
        )
        assertNotNull(withBox)
        assertTrue(withBox!!.found)
        assertEquals(0.50f, withBox.xNorm01, 0.001f)
        assertEquals(0.30f, withBox.yNorm01, 0.001f)
        assertEquals(0.30f, withBox.left01, 0.001f)
        assertEquals(0.20f, withBox.top01, 0.001f)
        assertEquals(0.70f, withBox.right01, 0.001f)
        assertEquals(0.40f, withBox.bottom01, 0.001f)
        assertEquals("Export button", withBox.label)

        // Fallback when box_2d is omitted (only x_norm / y_norm present)
        val noBox = LocateAndTapTool.parseVisualBox(
            """{"found": true, "x_norm": 600, "y_norm": 250, "label": "Icon"}"""
        )
        assertNotNull(noBox)
        assertEquals(0.60f, noBox!!.xNorm01, 0.001f)
        assertEquals(0.25f, noBox.yNorm01, 0.001f)
        assertTrue(noBox.left01 < noBox.xNorm01 && noBox.right01 > noBox.xNorm01)
        assertTrue(noBox.top01 < noBox.yNorm01 && noBox.bottom01 > noBox.yNorm01)
    }

    @Test
    fun visualOverlayManagerHandlesReplaceStackingDismissClearAndClamping() {
        var fakeNowMs = 10_000L
        val manager = JarvisVisualOverlayManager(settingsStore = null, clock = { fakeNowMs })
        assertFalse(manager.isHostAttached())

        fun makeItem(id: String, preset: VisualPreset = VisualPreset.BULLET_POINTS, durationSec: Float = 0f) =
            VisualOverlayItem(
                id = id,
                preset = preset,
                title = "Overlay $id",
                subtitle = "",
                items = listOf(VisualEntryItem("Item $id")),
                left01 = -0.2f,
                top01 = 0.2f,
                right01 = 1.4f,
                bottom01 = 0.5f,
                position = "top_right",
                accentColor = "theme",
                durationSec = durationSec,
                createdAtMs = 0L,
                expiresAtMs = 0L
            )

        // Replace = true swaps existing
        val first = manager.show(makeItem("a", durationSec = 500f), replace = true)
        assertEquals(180f, first.durationSec, 0.001f) // clamped to 180s max
        assertEquals(0f, first.left01, 0.001f) // clamped to 0..1
        assertEquals(1f, first.right01, 0.001f)
        assertEquals(10_000L + 180_000L, first.expiresAtMs)
        assertEquals(listOf("a"), manager.activeOverlays.value.map { it.id })

        val second = manager.show(makeItem("b", durationSec = -10f), replace = true)
        assertEquals(0f, second.durationSec, 0.001f) // clamped to 0s min (persistent)
        assertEquals(0L, second.expiresAtMs)
        assertEquals(listOf("b"), manager.activeOverlays.value.map { it.id })

        // Replace = false stacks up to MAX_ACTIVE_OVERLAYS (8)
        for (i in 1..10) {
            manager.show(makeItem("s$i", VisualPreset.CIRCLE, durationSec = 0f), replace = false)
        }
        assertEquals(JarvisVisualOverlayManager.MAX_ACTIVE_OVERLAYS, manager.activeOverlays.value.size)
        assertEquals("s3", manager.activeOverlays.value.first().id)
        assertEquals("s10", manager.activeOverlays.value.last().id)

        // Dismiss specific ID
        assertEquals(1, manager.dismiss("s5"))
        assertEquals(7, manager.activeOverlays.value.size)
        assertFalse(manager.activeOverlays.value.any { it.id == "s5" })

        // clearDrawOverlays clears only DRAW layers
        manager.show(
            makeItem("d1", VisualPreset.DRAW, durationSec = 0f).copy(
                shapes = listOf(DrawShape(type = "line", x1 = 0.1f, y1 = 0.1f, x2 = 0.9f, y2 = 0.1f))
            ),
            replace = false
        )
        assertEquals(8, manager.activeOverlays.value.size)
        assertEquals(1, manager.clearDrawOverlays())
        assertEquals(7, manager.activeOverlays.value.size)
        assertFalse(manager.activeOverlays.value.any { it.preset == VisualPreset.DRAW })

        // Prune expired deterministically with fake clock
        manager.show(makeItem("exp", VisualPreset.CALLOUT, durationSec = 5f), replace = false)
        assertTrue(manager.activeOverlays.value.any { it.id == "exp" })
        fakeNowMs += 6_000L
        assertEquals(1, manager.pruneExpired())
        assertFalse(manager.activeOverlays.value.any { it.id == "exp" })

        // Clear all
        val cleared = manager.clearAll()
        assertEquals(7, cleared)
        assertTrue(manager.activeOverlays.value.isEmpty())
    }

    @Test
    fun showCustomAndDrawOnScreenToolsExecuteCleanly() = runTest {
        val manager = JarvisVisualOverlayManager(settingsStore = null, clock = { 50_000L })
        val showTool = ShowVisualOverlayTool(manager, settingsProvider = { JarvisSettings() })
        val drawTool = DrawOnScreenTool(manager, settingsProvider = { JarvisSettings() })
        val dismissTool = DismissVisualOverlayTool(manager)

        assertEquals("show_visual_overlay", showTool.spec.name)
        assertEquals(RiskLevel.SAFE, showTool.spec.defaultRisk)
        assertEquals("draw_on_screen", drawTool.spec.name)
        assertEquals(RiskLevel.SAFE, drawTool.spec.defaultRisk)
        assertEquals("dismiss_visual_overlay", dismissTool.spec.name)
        assertEquals(RiskLevel.SAFE, dismissTool.spec.defaultRisk)

        // 1. Custom HTML visual card
        val customHtmlOut = showTool.execute(
            JSONObject()
                .put("preset", "custom")
                .put("title", "Architecture Flow")
                .put("html", "<div><h3>Pipeline</h3><p>Live -> Neon</p></div>")
                .put("card_width", 380)
                .put("card_height", 280)
                .put("accent_color", "cyan")
                .put("duration_sec", 0)
        )
        assertTrue(customHtmlOut.success)
        assertEquals("custom", customHtmlOut.data!!.getString("preset"))
        assertEquals(380, customHtmlOut.data!!.getInt("card_width"))
        assertEquals(280, customHtmlOut.data!!.getInt("card_height"))
        assertEquals(1, manager.activeOverlays.value.size)
        val customItem = manager.activeOverlays.value.first()
        assertEquals(VisualPreset.CUSTOM, customItem.preset)
        assertTrue(customItem.html.contains("Pipeline"))

        // 2. Custom SVG shorthand
        val customSvgOut = showTool.execute(
            JSONObject()
                .put("preset", "custom")
                .put("title", "Radar")
                .put("svg", "<svg viewBox=\"0 0 100 100\"><circle cx=\"50\" cy=\"50\" r=\"40\"/></svg>")
                .put("duration_sec", 0)
                .put("replace", true)
        )
        assertTrue(customSvgOut.success)
        assertEquals(1, manager.activeOverlays.value.size)
        assertTrue(manager.activeOverlays.value.first().html.contains("<circle"))

        // 3. Missing html/svg fails cleanly
        val emptyCustom = showTool.execute(JSONObject().put("preset", "custom").put("title", "Empty"))
        assertFalse(emptyCustom.success)

        // 4. DrawOnScreenTool defaults to replace=false (effortless layered sketching!) & duration=25s
        val draw1 = drawTool.execute(
            JSONObject()
                .put("title", "Layer 1")
                .put("shapes_json", """[{"type":"arrow","x1":100,"y1":800,"x2":500,"y2":300,"curve":0.2}]""")
        )
        assertTrue(draw1.success)
        assertEquals("draw", draw1.data!!.getString("preset"))
        assertEquals(1, draw1.data!!.getInt("shape_count"))
        // Still layered on top of existing custom SVG card because replace defaults to false!
        assertEquals(2, manager.activeOverlays.value.size)
        assertEquals(25f, manager.activeOverlays.value.last().durationSec, 0.001f)

        val draw2 = drawTool.execute(
            JSONObject()
                .put("title", "Layer 2")
                .put("duration_sec", 0)
                .put("shapes_json", """[{"type":"circle","x":500,"y":500,"r":120},{"type":"text","text":"Check","x":500,"y":350}]""")
        )
        assertTrue(draw2.success)
        assertEquals(2, draw2.data!!.getInt("shape_count"))
        assertEquals(3, manager.activeOverlays.value.size)

        // 5. DrawOnScreenTool with replace=true clears previous layers cleanly
        val drawReplace = drawTool.execute(
            JSONObject()
                .put("replace", true)
                .put("duration_sec", 0)
                .put("shapes_json", """[{"type":"line","x1":100,"y1":500,"x2":900,"y2":500}]""")
        )
        assertTrue(drawReplace.success)
        assertEquals(1, manager.activeOverlays.value.size)
        assertEquals(VisualPreset.DRAW, manager.activeOverlays.value.first().preset)

        // 6. Standard HUD card + stacked coordinate circle + dismiss
        val cardOut = showTool.execute(
            JSONObject()
                .put("preset", "timeline")
                .put("title", "Today's Agenda")
                .put(
                    "items_json",
                    JSONArray()
                        .put(JSONObject().put("time", "09:00").put("title", "Sync").put("status", "done"))
                        .put(JSONObject().put("time", "14:00").put("title", "Demo").put("status", "active"))
                        .toString()
                )
                .put("position", "top_left")
                .put("accent_color", "cyan")
                .put("duration_sec", 0)
        )
        assertTrue(cardOut.success)
        val cardId = cardOut.data!!.getString("overlay_id")
        assertEquals(1, manager.activeOverlays.value.size)

        val circleOut = showTool.execute(
            JSONObject()
                .put("preset", "circle")
                .put("title", "Tap Export")
                .put("x", 800)
                .put("y", 200)
                .put("width", 160)
                .put("height", 80)
                .put("duration_sec", 0)
                .put("replace", false)
        )
        assertTrue(circleOut.success)
        val circleId = circleOut.data!!.getString("overlay_id")
        assertEquals(2, manager.activeOverlays.value.size)

        val badOut = showTool.execute(JSONObject().put("preset", "hologram_unicorn"))
        assertFalse(badOut.success)

        val dismissOne = dismissTool.execute(JSONObject().put("overlay_id", circleId))
        assertTrue(dismissOne.success)
        assertEquals(1, dismissOne.data!!.getInt("dismissed_count"))
        assertEquals(listOf(cardId), manager.activeOverlays.value.map { it.id })

        val dismissAll = dismissTool.execute(JSONObject())
        assertTrue(dismissAll.success)
        assertEquals(1, dismissAll.data!!.getInt("dismissed_count"))
        assertTrue(manager.activeOverlays.value.isEmpty())

        // 7. Verify ToolRegistry wires all three visual overlay & drawing tools
        val registrySource = File("src/main/java/com/jarvis/assistant/tools/ToolRegistry.kt").readText()
        assertTrue(registrySource.contains("ShowVisualOverlayTool("))
        assertTrue(registrySource.contains("DrawOnScreenTool("))
        assertTrue(registrySource.contains("DismissVisualOverlayTool("))
    }

    @Test
    fun liveToolsCurationAmbientPillLabelsAndPersonaIntegrationVerified() {
        // 1. GeminiLiveClient.selectLiveTools includes show_visual_overlay, draw_on_screen & dismiss_visual_overlay within 40-tool cap
        val specs = listOf(
            ToolSpec("deep_think_specialist", "Deep think"),
            ToolSpec("show_visual_overlay", "Project HUD overlay"),
            ToolSpec("draw_on_screen", "Draw over screen"),
            ToolSpec("dismiss_visual_overlay", "Dismiss HUD overlay")
        ) + (1..44).map { ToolSpec("filler_tool_$it", "Filler $it") }

        val selected = GeminiLiveClient.selectLiveTools(specs)
        assertEquals(GeminiLiveClient.MAX_LIVE_TOOLS, selected.size)
        val selectedNames = selected.map { it.name }
        assertTrue("show_visual_overlay must be curated for Gemini Live", "show_visual_overlay" in selectedNames)
        assertTrue("draw_on_screen must be curated for Gemini Live", "draw_on_screen" in selectedNames)
        assertTrue("dismiss_visual_overlay must be curated for Gemini Live", "dismiss_visual_overlay" in selectedNames)
        assertEquals(39, GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY.size)
        assertTrue(GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY.size <= GeminiLiveClient.MAX_LIVE_TOOLS)

        // 2. Ambient pill humanization
        assertEquals("Projecting HUD", AmbientPillStateResolver.humanizeActionLabel("Live • show_visual_overlay"))
        assertEquals("Drawing HUD", AmbientPillStateResolver.humanizeActionLabel("Live • draw_on_screen"))
        assertEquals("Clearing HUD", AmbientPillStateResolver.humanizeActionLabel("Step 1 • dismiss_visual_overlay"))

        // 3. JarvisPersona Operating Doctrine mentions all 3 visual/draw tools & all 9 presets
        val prompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery 90%",
            memories = emptyList()
        )
        assertTrue(prompt.contains("show_visual_overlay"))
        assertTrue(prompt.contains("draw_on_screen"))
        assertTrue(prompt.contains("dismiss_visual_overlay"))
        for (preset in VisualPreset.entries) {
            assertTrue("Persona should mention preset '${preset.wireName}'", prompt.contains(preset.wireName))
        }
    }
}
