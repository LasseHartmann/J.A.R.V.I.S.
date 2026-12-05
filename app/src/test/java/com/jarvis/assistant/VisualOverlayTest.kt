package com.jarvis.assistant

import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.assist.AmbientPillStateResolver
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.assist.VisualEntryItem
import com.jarvis.assistant.assist.VisualOverlayColors
import com.jarvis.assistant.assist.VisualOverlayItem
import com.jarvis.assistant.assist.VisualOverlayParser
import com.jarvis.assistant.assist.VisualPreset
import com.jarvis.assistant.tools.DismissVisualOverlayTool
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
            "timeline" to (VisualPreset.TIMELINE to false),
            "bullet_points" to (VisualPreset.BULLET_POINTS to false),
            "steps" to (VisualPreset.STEPS to false),
            "stats" to (VisualPreset.STATS to false),
            "highlight" to (VisualPreset.HIGHLIGHT to true),
            "circle" to (VisualPreset.CIRCLE to true),
            "callout" to (VisualPreset.CALLOUT to true)
        )
        assertEquals(7, VisualPreset.entries.size)
        for ((wire, pair) in expected) {
            val (preset, isAnnotation) = pair
            assertEquals(preset, VisualPreset.fromWire(wire))
            assertEquals(preset, VisualPreset.fromWire("  ${wire.uppercase()} "))
            assertEquals(wire, preset.wireName)
            assertEquals(isAnnotation, preset.isScreenAnnotation)
            assertEquals(if (isAnnotation) 10f else 18f, preset.defaultDurationSec, 0.001f)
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

        // 5. Theme & semantic palette resolution
        val themePal = VisualOverlayColors.resolvePalette("theme", HudColorTheme.ARC_FROST)
        assertEquals(HudColorTheme.ARC_FROST.primaryArgb, themePal.primaryArgb)
        val emeraldPal = VisualOverlayColors.resolvePalette("emerald", HudColorTheme.JARVIS_AMBER)
        assertEquals(0xFF34D399.toInt(), emeraldPal.primaryArgb)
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
    fun showAndDismissVisualOverlayToolsExecuteCleanlyForCardsAndCoordinates() = runTest {
        val manager = JarvisVisualOverlayManager(settingsStore = null, clock = { 50_000L })
        val showTool = ShowVisualOverlayTool(manager, settingsProvider = { JarvisSettings() })
        val dismissTool = DismissVisualOverlayTool(manager)

        assertEquals("show_visual_overlay", showTool.spec.name)
        assertEquals(RiskLevel.SAFE, showTool.spec.defaultRisk)
        assertEquals("dismiss_visual_overlay", dismissTool.spec.name)
        assertEquals(RiskLevel.SAFE, dismissTool.spec.defaultRisk)

        // 1. HUD card preset (timeline)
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
        assertNotNull(cardOut.data)
        val cardId = cardOut.data!!.getString("overlay_id")
        assertEquals("timeline", cardOut.data!!.getString("preset"))
        assertEquals(1, manager.activeOverlays.value.size)
        assertEquals("Today's Agenda", manager.activeOverlays.value.first().title)
        assertEquals(2, manager.activeOverlays.value.first().items.size)
        assertEquals("top_left", manager.activeOverlays.value.first().position)
        assertEquals("cyan", manager.activeOverlays.value.first().accentColor)

        // 2. Stack a coordinate-mode screen annotation (circle) with replace=false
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
        val circleItem = manager.activeOverlays.value.last()
        assertEquals(VisualPreset.CIRCLE, circleItem.preset)
        assertEquals(0.80f, circleItem.centerX01, 0.005f)
        assertEquals(0.20f, circleItem.centerY01, 0.005f)
        assertEquals(0.16f, circleItem.width01, 0.005f)
        assertEquals(0.08f, circleItem.height01, 0.005f)

        // 3. Invalid preset returns failure cleanly
        val badOut = showTool.execute(JSONObject().put("preset", "hologram_unicorn"))
        assertFalse(badOut.success)

        // 4. Dismiss specific overlay by ID, then clear remaining
        val dismissOne = dismissTool.execute(JSONObject().put("overlay_id", circleId))
        assertTrue(dismissOne.success)
        assertEquals(1, dismissOne.data!!.getInt("dismissed_count"))
        assertEquals(listOf(cardId), manager.activeOverlays.value.map { it.id })

        val dismissAll = dismissTool.execute(JSONObject())
        assertTrue(dismissAll.success)
        assertEquals(1, dismissAll.data!!.getInt("dismissed_count"))
        assertTrue(manager.activeOverlays.value.isEmpty())

        // 5. Verify ToolRegistry wires both visual overlay tools
        val registrySource = File("src/main/java/com/jarvis/assistant/tools/ToolRegistry.kt").readText()
        assertTrue(registrySource.contains("ShowVisualOverlayTool("))
        assertTrue(registrySource.contains("DismissVisualOverlayTool("))
    }

    @Test
    fun liveToolsCurationAmbientPillLabelsAndPersonaIntegrationVerified() {
        // 1. GeminiLiveClient.selectLiveTools includes both visual overlay tools within 40-tool cap
        val specs = listOf(
            ToolSpec("deep_think_specialist", "Deep think"),
            ToolSpec("show_visual_overlay", "Project HUD overlay"),
            ToolSpec("dismiss_visual_overlay", "Dismiss HUD overlay")
        ) + (1..44).map { ToolSpec("filler_tool_$it", "Filler $it") }

        val selected = GeminiLiveClient.selectLiveTools(specs)
        assertEquals(GeminiLiveClient.MAX_LIVE_TOOLS, selected.size)
        val selectedNames = selected.map { it.name }
        assertTrue("show_visual_overlay must be curated for Gemini Live", "show_visual_overlay" in selectedNames)
        assertTrue("dismiss_visual_overlay must be curated for Gemini Live", "dismiss_visual_overlay" in selectedNames)
        assertTrue(GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY.size <= GeminiLiveClient.MAX_LIVE_TOOLS)

        // 2. Ambient pill humanization
        assertEquals("Projecting HUD", AmbientPillStateResolver.humanizeActionLabel("Live • show_visual_overlay"))
        assertEquals("Clearing HUD", AmbientPillStateResolver.humanizeActionLabel("Step 1 • dismiss_visual_overlay"))

        // 3. JarvisPersona Operating Doctrine mentions visual overlay tools & all 7 presets
        val prompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery 90%",
            memories = emptyList()
        )
        assertTrue(prompt.contains("show_visual_overlay"))
        assertTrue(prompt.contains("dismiss_visual_overlay"))
        for (preset in VisualPreset.entries) {
            assertTrue("Persona should mention preset '${preset.wireName}'", prompt.contains(preset.wireName))
        }
    }
}
