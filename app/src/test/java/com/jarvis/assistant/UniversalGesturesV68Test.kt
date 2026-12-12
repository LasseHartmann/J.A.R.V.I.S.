package com.jarvis.assistant

import com.jarvis.assistant.agent.JarvisLanguageMode
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.SafetyGuard
import com.jarvis.assistant.agent.SafetyMode
import com.jarvis.assistant.agent.ToolCall
import com.jarvis.assistant.agent.ToolContextRouter
import com.jarvis.assistant.agent.ToolDomain
import com.jarvis.assistant.assist.AmbientPillStateResolver
import com.jarvis.assistant.services.GestureMath
import com.jarvis.assistant.services.PointF2D
import com.jarvis.assistant.tools.DragAndDropTool
import com.jarvis.assistant.tools.GlobalActionTool
import com.jarvis.assistant.tools.LocateAndTapTool
import com.jarvis.assistant.tools.ScrollScreenTool
import com.jarvis.assistant.tools.TapCoordinatesTool
import com.jarvis.assistant.tools.ToolSpec
import com.jarvis.assistant.tools.TouchGestureTool
import com.jarvis.assistant.voice.GeminiLiveClient
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

class UniversalGesturesV68Test {

    private fun dist(a: PointF2D, b: PointF2D): Float =
        hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()).toFloat()

    // -------------------------------------------------------------------------
    // 1. GestureMath: Coordinate Normalization (0..1 & 0..1000 + Clamping)
    // -------------------------------------------------------------------------

    @Test
    fun gestureMathNormalizesUnitAndVision1000CoordinatesWithSafeClamping() {
        // Standard 0..1 coordinates
        assertEquals(540f, GestureMath.normalizeCoordinate(0.5f, 1080), 0.01f)
        assertEquals(600f, GestureMath.normalizeCoordinate(0.25f, 2400), 0.01f)
        assertEquals(4f, GestureMath.normalizeCoordinate(0.0f, 1080), 0.01f)
        assertEquals(1076f, GestureMath.normalizeCoordinate(1.0f, 1080), 0.01f)

        // Vision 0..1000 coordinates
        assertEquals(540f, GestureMath.normalizeCoordinate(500f, 1080), 0.01f)
        assertEquals(270f, GestureMath.normalizeCoordinate(250f, 1080), 0.01f)
        assertEquals(1800f, GestureMath.normalizeCoordinate(750f, 2400), 0.01f)
        assertEquals(1076f, GestureMath.normalizeCoordinate(1000f, 1080), 0.01f)

        // Out-of-range & non-finite safety
        assertEquals(4f, GestureMath.normalizeCoordinate(-0.5f, 1080), 0.01f)
        assertEquals(1076f, GestureMath.normalizeCoordinate(1500f, 1080), 0.01f)
        assertEquals(540f, GestureMath.normalizeCoordinate(Float.NaN, 1080), 0.01f)
        assertEquals(540f, GestureMath.normalizeCoordinate(Float.POSITIVE_INFINITY, 1080), 0.01f)
    }

    // -------------------------------------------------------------------------
    // 2. GestureMath: Pinch Endpoints (Out/Zoom-In vs In/Zoom-Out & Scales)
    // -------------------------------------------------------------------------

    @Test
    fun gestureMathPinchEndpointsExpandForZoomInAndConvergeForZoomOut() {
        val pinchOut = GestureMath.computePinchEndpoints(
            cx = 540f, cy = 1200f, minDim = 1080,
            direction = "out", scaleFactor = GestureMath.resolvePinchScale("medium"),
            angleDeg = 45f, displayWidth = 1080, displayHeight = 2400
        )
        val outStartSep = dist(pinchOut.finger1.start, pinchOut.finger2.start)
        val outEndSep = dist(pinchOut.finger1.end, pinchOut.finger2.end)
        assertTrue("pinch_out must spread fingers apart ($outStartSep -> $outEndSep)", outEndSep > outStartSep * 3f)

        // Midpoint of both fingers stays centered at (540, 1200)
        assertEquals(540f, (pinchOut.finger1.start.x + pinchOut.finger2.start.x) / 2f, 0.5f)
        assertEquals(1200f, (pinchOut.finger1.end.y + pinchOut.finger2.end.y) / 2f, 0.5f)

        val pinchIn = GestureMath.computePinchEndpoints(
            cx = 540f, cy = 1200f, minDim = 1080,
            direction = "zoom_out", scaleFactor = GestureMath.resolvePinchScale("medium"),
            angleDeg = 45f, displayWidth = 1080, displayHeight = 2400
        )
        val inStartSep = dist(pinchIn.finger1.start, pinchIn.finger2.start)
        val inEndSep = dist(pinchIn.finger1.end, pinchIn.finger2.end)
        assertTrue("pinch_in must converge fingers ($inStartSep -> $inEndSep)", inEndSep < inStartSep / 3f)
        assertEquals(outEndSep, inStartSep, 0.5f)
        assertEquals(outStartSep, inEndSep, 0.5f)

        // Scale presets strictly monotonic & aliases resolved
        val sSmall = GestureMath.resolvePinchScale("small")
        val sMed = GestureMath.resolvePinchScale("medium")
        val sLarge = GestureMath.resolvePinchScale("large")
        assertTrue(sSmall < sMed && sMed < sLarge)
        assertEquals("out", GestureMath.normalizePinchDirection("expand"))
        assertEquals("out", GestureMath.normalizePinchDirection("zoom_in"))
        assertEquals("in", GestureMath.normalizePinchDirection("shrink"))
        assertEquals("in", GestureMath.normalizePinchDirection("zoom_out"))
        assertNull(GestureMath.normalizePinchDirection("sideways"))

        // Near-edge pinch stays safely clamped within display bounds
        val edgePinch = GestureMath.computePinchEndpoints(
            cx = 60f, cy = 60f, minDim = 1080,
            direction = "out", scaleFactor = 0.40f, angleDeg = 0f,
            displayWidth = 1080, displayHeight = 2400
        )
        assertTrue(edgePinch.finger1.end.x >= 4f && edgePinch.finger1.end.x <= 1076f)
        assertTrue(edgePinch.finger2.end.x >= 4f && edgePinch.finger2.end.x <= 1076f)
    }

    // -------------------------------------------------------------------------
    // 3. GestureMath: Two-Finger Rotate Arcs (CW & CCW)
    // -------------------------------------------------------------------------

    @Test
    fun gestureMathRotateArcsGenerateSmoothAntipodalCwAndCcwPaths() {
        val cx = 540f
        val cy = 1200f
        val radius = 240f

        // Clockwise +90 degrees in Android screen coordinates (+Y down):
        // Finger 1 goes from 3 o'clock (cx+r, cy) -> 6 o'clock (cx, cy+r)
        // Finger 2 goes from 9 o'clock (cx-r, cy) -> 12 o'clock (cx, cy-r)
        val cw = GestureMath.computeRotateArcPoints(cx, cy, radius, degrees = 90f, steps = 24)
        assertEquals(25, cw.finger1.size)
        assertEquals(25, cw.finger2.size)
        assertEquals(cx + radius, cw.finger1.first().x, 0.5f)
        assertEquals(cy, cw.finger1.first().y, 0.5f)
        assertEquals(cx, cw.finger1.last().x, 0.5f)
        assertEquals(cy + radius, cw.finger1.last().y, 0.5f)
        assertEquals(cx, cw.finger2.last().x, 0.5f)
        assertEquals(cy - radius, cw.finger2.last().y, 0.5f)

        // Verify constant radius & antipodal symmetry at every waypoint
        for (i in cw.finger1.indices) {
            val d1 = dist(PointF2D(cx, cy), cw.finger1[i])
            val d2 = dist(PointF2D(cx, cy), cw.finger2[i])
            val sep = dist(cw.finger1[i], cw.finger2[i])
            assertEquals(radius, d1, 0.5f)
            assertEquals(radius, d2, 0.5f)
            assertEquals(radius * 2f, sep, 0.5f)
        }

        // Counter-clockwise -90 degrees:
        // Finger 1 goes from 3 o'clock (cx+r, cy) -> 12 o'clock (cx, cy-r)
        val ccw = GestureMath.computeRotateArcPoints(cx, cy, radius, degrees = -90f, steps = 16)
        assertEquals(17, ccw.finger1.size)
        assertEquals(cx, ccw.finger1.last().x, 0.5f)
        assertEquals(cy - radius, ccw.finger1.last().y, 0.5f)
        assertEquals(cx, ccw.finger2.last().x, 0.5f)
        assertEquals(cy + radius, ccw.finger2.last().y, 0.5f)
    }

    // -------------------------------------------------------------------------
    // 4. GestureMath: Multi-Finger Parallel Strokes (2, 3, 4 Fingers)
    // -------------------------------------------------------------------------

    @Test
    fun gestureMathMultiFingerLinesProduceParallelPerpendicularStrokes() {
        // 3-finger vertical swipe up: fingers spaced horizontally by 96px
        val threeUp = GestureMath.computeMultiFingerLines(540f, 1800f, 540f, 600f, fingers = 3, spacingPx = 96f)
        assertEquals(3, threeUp.size)
        assertEquals(444f, threeUp[0].start.x, 0.5f)
        assertEquals(540f, threeUp[1].start.x, 0.5f)
        assertEquals(636f, threeUp[2].start.x, 0.5f)
        for (line in threeUp) {
            assertEquals(1800f, line.start.y, 0.5f)
            assertEquals(600f, line.end.y, 0.5f)
            assertEquals(line.start.x, line.end.x, 0.5f)
        }

        // 2-finger horizontal swipe right: fingers spaced vertically by 100px
        val twoRight = GestureMath.computeMultiFingerLines(200f, 1200f, 880f, 1200f, fingers = 2, spacingPx = 100f)
        assertEquals(2, twoRight.size)
        assertEquals(1150f, twoRight[0].start.y, 0.5f)
        assertEquals(1250f, twoRight[1].start.y, 0.5f)
        assertEquals(200f, twoRight[0].start.x, 0.5f)
        assertEquals(880f, twoRight[0].end.x, 0.5f)

        // 4-finger diagonal swipe: perpendicular offset & clamping (1 -> 2, 7 -> 4)
        val fourDiag = GestureMath.computeMultiFingerLines(300f, 800f, 600f, 1200f, fingers = 4, spacingPx = 80f)
        assertEquals(4, fourDiag.size)
        val vx = 300f
        val vy = 400f
        val ox = fourDiag[1].start.x - fourDiag[0].start.x
        val oy = fourDiag[1].start.y - fourDiag[0].start.y
        assertEquals(0f, vx * ox + vy * oy, 1.0f) // strictly perpendicular dot product == 0
        assertEquals(80f, hypot(ox.toDouble(), oy.toDouble()).toFloat(), 0.5f)

        assertEquals(2, GestureMath.computeMultiFingerLines(540f, 1000f, 540f, 500f, fingers = 1).size)
        assertEquals(4, GestureMath.computeMultiFingerLines(540f, 1000f, 540f, 500f, fingers = 9).size)
    }

    // -------------------------------------------------------------------------
    // 5. GestureMath: Edge Swipes, Relative Drags, Scroll & Path Parsing
    // -------------------------------------------------------------------------

    @Test
    fun gestureMathEdgeSwipesRelativeDragsScrollAndPathParsingWorkAccurately() {
        val w = 1080
        val h = 2400

        // All 8 edge swipes
        val left = GestureMath.computeEdgeSwipeCoords("left", w, h)!!
        assertTrue(left.start.x <= 10f && left.end.x > w * 0.35f)
        val right = GestureMath.computeEdgeSwipeCoords("right", w, h)!!
        assertTrue(right.start.x >= w - 10f && right.end.x < w * 0.65f)
        val top = GestureMath.computeEdgeSwipeCoords("top", w, h)!!
        assertTrue(top.start.y <= 30f && top.end.y > h * 0.45f)
        val topLeft = GestureMath.computeEdgeSwipeCoords("top_left", w, h)!!
        assertTrue(topLeft.start.x < w * 0.35f && topLeft.end.y > h * 0.45f)
        val topRight = GestureMath.computeEdgeSwipeCoords("top_right", w, h)!!
        assertTrue(topRight.start.x > w * 0.65f && topRight.end.y > h * 0.45f)
        val bottom = GestureMath.computeEdgeSwipeCoords("bottom", w, h)!!
        assertTrue(bottom.start.y >= h - 10f && bottom.end.y < h * 0.55f)
        val barLeft = GestureMath.computeEdgeSwipeCoords("bottom_bar_left", w, h)!!
        assertTrue(barLeft.start.y > h * 0.95f && barLeft.start.x > barLeft.end.x)
        val barRight = GestureMath.computeEdgeSwipeCoords("bottom_bar_right", w, h)!!
        assertTrue(barRight.start.y > h * 0.95f && barRight.end.x > barRight.start.x)
        assertNull(GestureMath.computeEdgeSwipeCoords("center", w, h))

        // Relative drags (0..1 and 0..1000 start coords + clamping)
        val relRight = GestureMath.computeRelativeEnd(0.30f, 0.50f, "right", GestureMath.resolveRelativeDistance("medium"))
        assertEquals(0.65f, relRight.x, 0.005f)
        assertEquals(0.50f, relRight.y, 0.005f)

        val relUpVision = GestureMath.computeRelativeEnd(500f, 600f, "up", GestureMath.resolveRelativeDistance("small"))
        assertEquals(0.50f, relUpVision.x, 0.005f)
        assertEquals(0.42f, relUpVision.y, 0.005f)

        val relClamped = GestureMath.computeRelativeEnd(0.90f, 0.50f, "right", 0.50f)
        assertEquals(0.99f, relClamped.x, 0.001f)

        val relDiag = GestureMath.computeRelativeEnd(0.50f, 0.50f, "up_right", 0.20f)
        assertTrue(relDiag.x > 0.60f && relDiag.y < 0.40f)

        // Scroll presets & anchored carousel scroll
        assertEquals(0.24f, GestureMath.resolveScrollDistance("small"), 0.001f)
        assertEquals(0.52f, GestureMath.resolveScrollDistance("medium"), 0.001f)
        assertEquals(0.76f, GestureMath.resolveScrollDistance("large"), 0.001f)
        assertEquals(650L, GestureMath.resolveScrollDurationMs("slow"))
        assertEquals(360L, GestureMath.resolveScrollDurationMs("normal"))
        assertEquals(150L, GestureMath.resolveScrollDurationMs("fast"))
        assertEquals(150L, GestureMath.resolveScrollDurationMs("fling"))

        val carouselRight = GestureMath.computeScrollEndpoints("right", 0.52f, w, h, anchorX = 0.5f, anchorY = 0.25f)!!
        assertEquals(600f, carouselRight.start.y, 0.5f)
        assertEquals(600f, carouselRight.end.y, 0.5f)
        assertTrue(carouselRight.start.x > carouselRight.end.x) // scrolling viewport right moves finger left

        // Path parsing: array pairs (0..1 & 0..1000), object waypoints, 64-point cap, invalid JSON
        val parsedPairs = GestureMath.parsePathPointsJson("[[0.2, 0.3], [500, 500], [800, 750]]")
        assertEquals(3, parsedPairs.size)
        assertEquals(0.2f, parsedPairs[0].x, 0.001f)
        assertEquals(0.5f, parsedPairs[1].x, 0.001f)
        assertEquals(0.75f, parsedPairs[2].y, 0.001f)

        val parsedObjs = GestureMath.parsePathPointsJson("""[{"x": 100, "y": 200}, {"x_norm": 0.9, "y_norm": 0.8}]""")
        assertEquals(2, parsedObjs.size)
        assertEquals(0.1f, parsedObjs[0].x, 0.001f)
        assertEquals(0.8f, parsedObjs[1].y, 0.001f)

        val eightyPts = (1..80).joinToString(",", "[", "]") { "[${it / 100f}, 0.5]" }
        assertEquals(64, GestureMath.parsePathPointsJson(eightyPts).size)
        assertTrue(GestureMath.parsePathPointsJson("not json").isEmpty())
    }

    // -------------------------------------------------------------------------
    // 6. Tool Schemas, Vision Dual-Box Parser & Offline Safety Checks
    // -------------------------------------------------------------------------

    @Test
    fun upgradedAndNewScreenToolSchemasAndParsersMatchContract() = runTest {
        val locateTool = LocateAndTapTool(settingsProvider = { JarvisSettings() })
        val locateParams = locateTool.spec.params.associateBy { it.name }
        assertNotNull(locateParams["clicks"])
        assertNotNull(locateParams["hold_ms"])

        val tapCoordsTool = TapCoordinatesTool()
        val tapCoordsParams = tapCoordsTool.spec.params.associateBy { it.name }
        assertNotNull(tapCoordsParams["clicks"])
        assertNotNull(tapCoordsParams["hold_ms"])
        assertTrue(tapCoordsTool.spec.description.contains("1000"))

        val scrollTool = ScrollScreenTool()
        val scrollParams = scrollTool.spec.params.associateBy { it.name }
        assertEquals(listOf("small", "medium", "large"), scrollParams["distance"]?.enumValues)
        assertEquals(listOf("slow", "normal", "fast", "fling"), scrollParams["speed"]?.enumValues)
        assertNotNull(scrollParams["count"])
        assertNotNull(scrollParams["x_norm"])
        assertNotNull(scrollParams["y_norm"])

        val globalTool = GlobalActionTool()
        val globalEnum = globalTool.spec.params.single().enumValues.orEmpty()
        assertTrue("split_screen" in globalEnum)
        assertTrue("all_apps" in globalEnum)
        assertTrue("dismiss_notifications" in globalEnum)

        val dragTool = DragAndDropTool(settingsProvider = { JarvisSettings() })
        assertEquals("drag_and_drop", dragTool.spec.name)
        val dragParamNames = dragTool.spec.params.map { it.name }.toSet()
        for (req in listOf(
            "from_target", "to_target", "start_x", "start_y", "end_x", "end_y",
            "direction", "distance", "hold_before_drag_ms", "hold_after_drag_ms",
            "duration_ms", "path_points_json"
        )) {
            assertTrue("DragAndDropTool missing param '$req'", req in dragParamNames)
        }

        // Dual Vision JSON parser (both boxes in one response, including fenced JSON)
        val dualJson = """
            ```json
            {
              "from": {"found": true, "box_2d": [200, 100, 300, 200], "label": "Calendar icon", "is_sensitive": false},
              "to": {"found": true, "box_2d": [700, 600, 820, 800], "label": "Work folder", "is_sensitive": false}
            }
            ```
        """.trimIndent()
        val (fromBoxRaw, toBoxRaw) = DragAndDropTool.parseDualVisualBoxes(dualJson)
        val fromBox = requireNotNull(fromBoxRaw)
        val toBox = requireNotNull(toBoxRaw)
        assertTrue(fromBox.found && toBox.found)
        assertEquals(0.15f, fromBox.xNorm01, 0.005f)
        assertEquals(0.25f, fromBox.yNorm01, 0.005f)
        assertEquals(0.70f, toBox.xNorm01, 0.005f)
        assertEquals(0.76f, toBox.yNorm01, 0.005f)
        assertEquals("Calendar icon", fromBox.label)
        assertEquals("Work folder", toBox.label)

        val sensitiveDual = DragAndDropTool.parseDualVisualBoxes(
            """{"from":{"found":true,"x_norm":200,"y_norm":200,"label":"App","is_sensitive":false},"to":{"found":true,"x_norm":500,"y_norm":100,"label":"Uninstall","is_sensitive":true}}"""
        )
        assertTrue(sensitiveDual.second!!.isSensitive)

        val gestureTool = TouchGestureTool(settingsProvider = { JarvisSettings() })
        assertEquals("touch_gesture", gestureTool.spec.name)
        val gestureParams = gestureTool.spec.params.associateBy { it.name }
        assertEquals(
            listOf(
                "pinch_out", "pinch_in", "rotate", "double_tap", "double_tap_drag",
                "multi_finger_swipe", "edge_swipe", "fling", "hold", "path"
            ),
            gestureParams["gesture"]?.enumValues
        )
        assertTrue(gestureParams["gesture"]!!.required)
        assertEquals(
            listOf("left", "right", "top", "top_left", "top_right", "bottom", "bottom_bar_left", "bottom_bar_right"),
            gestureParams["edge"]?.enumValues
        )
        assertEquals("down", TouchGestureTool.resolveDoubleTapDragDirection("in"))
        assertEquals("up", TouchGestureTool.resolveDoubleTapDragDirection("out"))
        assertEquals("left", TouchGestureTool.resolveDoubleTapDragDirection("left"))

        // Invalid gesture rejected cleanly even when service is offline
        val invalidGesture = gestureTool.execute(JSONObject().put("gesture", "backflip"))
        assertFalse(invalidGesture.success)
        assertTrue(invalidGesture.message.contains("Invalid gesture"))

        // Offline service handled cleanly for drag_and_drop
        val offlineDrag = dragTool.execute(JSONObject().put("start_x", 0.2).put("start_y", 0.5).put("end_x", 0.8).put("end_y", 0.5))
        assertFalse(offlineDrag.success)
        assertTrue(offlineDrag.message.contains("Accessibility Service"))
    }

    // -------------------------------------------------------------------------
    // 7. ToolContextRouter: EN + DE Movement Routing
    // -------------------------------------------------------------------------

    @Test
    fun toolContextRouterRoutesEnglishAndGermanMovementVerbsToScreenPilot() {
        val fullCatalog = (ToolContextRouter.CORE_TOOL_NAMES + ToolContextRouter.DOMAIN_TOOLS.values.flatten())
            .distinct()
            .map { ToolSpec(name = it, description = "Tool $it", defaultRisk = RiskLevel.SAFE) }

        val movementUtterances = listOf(
            // English
            "Drag the Spotify icon into the media folder",
            "Pinch to zoom in on the map",
            "Zoom out a bit",
            "Rotate this photo 90 degrees",
            "Double-tap the video to skip forward",
            "Long press the message",
            "Move the slider to the right",
            "Reorder this playlist item upward",
            "Pan left on the map",
            "Do a three finger swipe down",
            "Edge swipe from the top right",
            "Toggle split screen",
            "Fling down the feed",
            // German
            "Ziehe das Symbol nach rechts",
            "Kannst du reinzoomen?",
            "Bitte rauszoomen",
            "Hineinzoomen auf die Karte",
            "Herauszoomen",
            "Foto drehen",
            "Doppeltipp auf das Bild",
            "Bitte gedrückt halten",
            "Schieberegler nach links verschieben"
        )

        for (utterance in movementUtterances) {
            val route = ToolContextRouter.selectToolsForTurn(utterance, fullCatalog)
            assertTrue("Expected SCREEN_PILOT for '$utterance'", ToolDomain.SCREEN_PILOT in route.activeDomains)
            assertTrue("Expected drag_and_drop for '$utterance'", route.selectedTools.any { it.name == "drag_and_drop" })
            assertTrue("Expected touch_gesture for '$utterance'", route.selectedTools.any { it.name == "touch_gesture" })
        }

        // Unrelated weather question remains lean without drag_and_drop or touch_gesture
        val weather = ToolContextRouter.selectToolsForTurn("What's the weather in London?", fullCatalog)
        assertFalse(ToolDomain.SCREEN_PILOT in weather.activeDomains)
        assertFalse(weather.selectedTools.any { it.name == "drag_and_drop" })
        assertFalse(weather.selectedTools.any { it.name == "touch_gesture" })
    }

    // -------------------------------------------------------------------------
    // 8. GeminiLiveClient Live Curation (53 Total, <= 42 Disconnected)
    // -------------------------------------------------------------------------

    @Test
    fun geminiLiveClientCuratesDragAndDropAndTouchGestureWithin53Cap() {
        assertEquals(54, GeminiLiveClient.MAX_LIVE_TOOLS)
        assertEquals(54, GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY.size)

        val scrollIdx = GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY.indexOf("scroll_screen")
        assertTrue(scrollIdx >= 0)
        assertEquals("drag_and_drop", GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY[scrollIdx + 1])
        assertEquals("touch_gesture", GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY[scrollIdx + 2])

        val allSpecs = GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY.map { ToolSpec(it, "Tool $it") } +
            (1..20).map { ToolSpec("extra_$it", "Extra $it") }
        val selected = GeminiLiveClient.selectLiveTools(allSpecs).map { it.name }
        assertEquals(54, selected.size)
        assertTrue("drag_and_drop" in selected)
        assertTrue("touch_gesture" in selected)

        val optionalEleven = setOf(
            "google_docs", "google_drive", "google_gmail", "google_calendar",
            "google_sheets", "google_slides", "google_tasks", "google_contacts",
            "google_keep", "spotify_control", "spotify_library"
        )
        val disconnectedSpecs = GeminiLiveClient.CURATED_LIVE_TOOL_PRIORITY
            .filterNot { it in optionalEleven }
            .map { ToolSpec(it, "Tool $it") }
        val selectedDisconnected = GeminiLiveClient.selectLiveTools(disconnectedSpecs)
        assertTrue(selectedDisconnected.size <= 43)
        assertEquals(43, selectedDisconnected.size)
        assertTrue(selectedDisconnected.any { it.name == "drag_and_drop" })
        assertTrue(selectedDisconnected.any { it.name == "touch_gesture" })
    }

    // -------------------------------------------------------------------------
    // 9. JarvisPersona Doctrine, SafetyGuard, Ambient Pill & Wiring (v6.8.0 / 49)
    // -------------------------------------------------------------------------

    @Test
    fun personaSafetyPillAndSourceWiringAreIntactForV680Build49() {
        val settings = JarvisSettings(languageMode = JarvisLanguageMode.BILINGUAL_EN_DE)

        val livePrompt = JarvisPersona.buildSystemPrompt(
            settings = settings,
            telemetryContext = "Battery 94%",
            memories = emptyList(),
            forLiveAudio = true,
            compactForLive = true
        )
        for (token in listOf(
            "drag_and_drop", "hold_before_drag_ms=600", "from_target", "to_target",
            "touch_gesture", "pinch_out", "pinch_in", "rotate", "double_tap_drag",
            "multi_finger_swipe", "edge_swipe", "fling", "hold", "path"
        )) {
            assertTrue("Live prompt missing '$token'", livePrompt.contains(token))
        }

        val restPrompt = JarvisPersona.buildSystemPrompt(
            settings = settings,
            telemetryContext = "Battery 94%",
            memories = emptyList(),
            activeDomains = setOf(ToolDomain.SCREEN_PILOT)
        )
        for (token in listOf(
            "drag_and_drop", "hold_before_drag_ms=600", "from_target", "to_target",
            "touch_gesture", "pinch_out", "pinch_in", "rotate", "double_tap_drag",
            "multi_finger_swipe", "edge_swipe"
        )) {
            assertTrue("REST prompt missing '$token'", restPrompt.contains(token))
        }

        // SafetyGuard protects financial apps & destructive drag targets
        val dragSpec = DragAndDropTool({ settings }).spec
        val gestureSpec = TouchGestureTool({ settings }).spec
        val bankingDrag = SafetyGuard.assess(
            ToolCall("1", "drag_and_drop", JSONObject().put("start_x", 0.2).put("start_y", 0.5).put("end_x", 0.8).put("end_y", 0.5)),
            dragSpec, SafetyMode.AUTONOMOUS, "com.paypal.android.p2pmobile", emptyList()
        )
        assertEquals(RiskLevel.CRITICAL, bankingDrag.riskLevel)
        assertTrue(bankingDrag.requiresConfirmation)

        val uninstallDrag = SafetyGuard.assess(
            ToolCall("2", "drag_and_drop", JSONObject().put("from_target", "Calendar icon").put("to_target", "Uninstall")),
            dragSpec, SafetyMode.AUTONOMOUS, "com.android.launcher", emptyList()
        )
        assertEquals(RiskLevel.CRITICAL, uninstallDrag.riskLevel)
        assertTrue(uninstallDrag.requiresConfirmation)

        val bankingGesture = SafetyGuard.assess(
            ToolCall("3", "touch_gesture", JSONObject().put("gesture", "pinch_out")),
            gestureSpec, SafetyMode.AUTONOMOUS, "com.paypal.android.p2pmobile", emptyList()
        )
        assertEquals(RiskLevel.CRITICAL, bankingGesture.riskLevel)

        // Ambient pill humanization
        assertEquals("Dragging", AmbientPillStateResolver.humanizeActionLabel("Live • drag_and_drop"))
        assertEquals("Gesturing", AmbientPillStateResolver.humanizeActionLabel("Step 1 • touch_gesture"))

        // Wiring & version 6.8.3 / build 52
        val gradleSrc = File("build.gradle.kts").readText()
        assertTrue(gradleSrc.contains("\"6.11.0\""))
        assertTrue(gradleSrc.contains("?: 57"))

        val regSrc = File("src/main/java/com/jarvis/assistant/tools/ToolRegistry.kt").readText()
        assertTrue(regSrc.contains("DragAndDropTool(settingsProvider, prepareScreenForPilot)"))
        assertTrue(regSrc.contains("TouchGestureTool(settingsProvider, prepareScreenForPilot)"))

        val a11ySrc = File("src/main/java/com/jarvis/assistant/services/JarvisAccessibilityService.kt").readText()
        assertTrue(a11ySrc.contains("maxOf(3_000L, expectedDurationMs + 2_500L)"))
        assertTrue(a11ySrc.contains("continueStroke("))
        assertTrue(a11ySrc.contains("GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN"))
        assertTrue(a11ySrc.contains("GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS"))
        assertTrue(a11ySrc.contains("GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE"))
        assertTrue(a11ySrc.contains("GLOBAL_ACTION_ACCESSIBILITY_BUTTON"))
    }
}
