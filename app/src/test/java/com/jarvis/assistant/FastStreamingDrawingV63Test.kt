package com.jarvis.assistant

import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.ModelRouter
import com.jarvis.assistant.agent.ModelTier
import com.jarvis.assistant.agent.TaskKind
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.agent.TokenUsageEvent
import com.jarvis.assistant.agent.TokenUsageTracker
import com.jarvis.assistant.assist.DrawBrush
import com.jarvis.assistant.assist.DrawShape
import com.jarvis.assistant.assist.ImageCanvasEngine
import com.jarvis.assistant.assist.ImageCanvasManager
import com.jarvis.assistant.assist.IncrementalShapeStreamExtractor
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.tools.DrawOnScreenTool
import com.jarvis.assistant.tools.EditImageWindowTool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class FastStreamingDrawingV63Test {

    // -------------------------------------------------------------------------
    // 1. Streaming Vision Client (GeminiLlmClient.analyzeImageStream)
    // -------------------------------------------------------------------------

    @Test
    fun analyzeImageStreamStreamsNonThoughtDeltasAndEmitsUsageOnce() = runTest {
        var capturedUrl = ""
        var capturedBody = ""
        val ssePayload = buildString {
            // Chunk 1: internal thought (must NOT be streamed to onTextDelta) + intermediate usage
            appendLine(
                """data: {"candidates":[{"content":{"parts":[{"text":"internal thinking","thought":true}]}}],"usageMetadata":{"promptTokenCount":420,"candidatesTokenCount":5,"thoughtsTokenCount":12}}"""
            )
            appendLine()
            // Chunk 2: first real JSON fragment + updated usage
            appendLine(
                """data: {"candidates":[{"content":{"parts":[{"text":"{\"title\":\"Top Hat\",\"shapes\":["}]}}],"usageMetadata":{"promptTokenCount":420,"candidatesTokenCount":18,"thoughtsTokenCount":12}}"""
            )
            appendLine()
            // Chunk 3: second real JSON fragment + final usage
            appendLine(
                """data: {"candidates":[{"content":{"parts":[{"text":"{\"type\":\"circle\",\"x\":500,\"y\":250,\"rx\":90,\"ry\":40}]}"}]}}],"usageMetadata":{"promptTokenCount":420,"candidatesTokenCount":45,"thoughtsTokenCount":12}}"""
            )
            appendLine()
            appendLine("data: [DONE]")
        }

        val fakeClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                capturedUrl = req.url.toString()
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedBody = buf.readUtf8()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ssePayload.toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }
            .build()

        val client = GeminiLlmClient(
            apiKey = "test-api-key",
            model = GeminiModel.HYDROGEN.apiId,
            thinkingLevel = ThinkingLevel.LOW.apiValue,
            httpClient = fakeClient
        )

        val usageEvents = mutableListOf<TokenUsageEvent>()
        val streamedDeltas = mutableListOf<String>()
        val sampleJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02)

        TokenUsageTracker.registerSink { ev -> usageEvents.add(ev) }
        try {
            val fullText = client.analyzeImageStream(
                jpegBytes = sampleJpeg,
                prompt = "Draw a top hat",
                systemInstruction = "Return JSON only.",
                maxOutputTokens = 4096,
                responseMimeType = "application/json"
            ) { delta ->
                streamedDeltas.add(delta)
            }

            // Endpoint uses :streamGenerateContent?alt=sse
            assertTrue(capturedUrl.contains("/models/gemini-4-hydrogen:streamGenerateContent?alt=sse&key=test-api-key"))

            // Request body includes thinkingConfig, responseMimeType, and inline JPEG part
            val reqJson = JSONObject(capturedBody)
            val genCfg = reqJson.getJSONObject("generationConfig")
            assertEquals("application/json", genCfg.getString("responseMimeType"))
            assertEquals("LOW", genCfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))
            val parts = reqJson.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
            val inline = parts.getJSONObject(0).getJSONObject("inlineData")
            assertEquals("image/jpeg", inline.getString("mimeType"))
            assertEquals(Base64.getEncoder().encodeToString(sampleJpeg), inline.getString("data"))

            // Only non-thought deltas streamed incrementally
            assertEquals(2, streamedDeltas.size)
            assertFalse(streamedDeltas.any { it.contains("internal thinking") })
            assertEquals(
                """{"title":"Top Hat","shapes":[{"type":"circle","x":500,"y":250,"rx":90,"ry":40}]}""",
                fullText
            )

            // TokenUsageTracker emitted ONCE at stream end (zero double-counting!)
            assertEquals(1, usageEvents.size)
            assertEquals(420L, usageEvents[0].promptTokens)
            assertEquals(45L, usageEvents[0].outputTokens)
            assertEquals(12L, usageEvents[0].thoughtTokens)
        } finally {
            TokenUsageTracker.registerSink(null)
        }
    }

    // -------------------------------------------------------------------------
    // 2. Pure-JVM IncrementalShapeStreamExtractor
    // -------------------------------------------------------------------------

    @Test
    fun incrementalShapeStreamExtractorHandlesSplitChunksEscapesNestedPointsEarlyMetaAndTruncation() {
        // Case A: Wrapper object with early title + monitor_number, split awkwardly across escapes & nested arrays/objects
        val extractor = IncrementalShapeStreamExtractor()

        val c1 = "```json\n{\"tit"
        val c2 = "le\":\"Top \\\"Hat\\\" Sketch\",\"moni"
        val c3 = "tor_number\":2,\"meta\":{\"ignored\":[1,2]},\"sha"
        val c4 = "pes\":["
        assertTrue(extractor.feed(c1).isEmpty())
        assertTrue(extractor.feed(c2).isEmpty())
        // Title is ALREADY extracted before "shapes":[ even opens!
        assertEquals("Top \"Hat\" Sketch", extractor.title)
        assertTrue(extractor.feed(c3).isEmpty())
        // monitorNumber is ALREADY extracted before "shapes":[ opens!
        assertEquals(2, extractor.monitorNumber)
        assertTrue(extractor.feed(c4).isEmpty())

        // Shape 1 arrives across chunks with escaped quotes & braces inside string value + nested points array
        val s1PartA = "{\"type\":\"freehand\",\"id\":\"brim\",\"points\":[[300,400],[500,"
        val s1PartB = "390],[700,400]],\"label\":\"Say \\\"hi\\\" {braces} [ok]\",\"color\":\"black\"}"
        assertTrue(extractor.feed(s1PartA).isEmpty())
        val emitted1 = extractor.feed(s1PartB)
        assertEquals(1, emitted1.size)
        assertEquals("freehand", emitted1[0].getString("type"))
        assertEquals("brim", emitted1[0].getString("id"))
        assertEquals("Say \"hi\" {braces} [ok]", emitted1[0].getString("label"))
        assertEquals(3, emitted1[0].getJSONArray("points").length())

        // Shape 2 has a nested object ("fill_gradient") and split backslash escape across chunks
        val s2PartA = ",{\"type\":\"rect\",\"id\":\"crown\",\"box_2d\":[200,420,380,580],\"fill_gradient\":{\"start\":\"#111\",\"end\":\"#333\"},\"title\":\"Line\\"
        val s2PartB = "\"Quote\"}"
        assertTrue(extractor.feed(s2PartA).isEmpty())
        val emitted2 = extractor.feed(s2PartB)
        assertEquals(1, emitted2.size)
        assertEquals("rect", emitted2[0].getString("type"))
        assertEquals("crown", emitted2[0].getString("id"))
        assertEquals("Line\"Quote", emitted2[0].getString("title"))
        assertEquals("#111", emitted2[0].getJSONObject("fill_gradient").getString("start"))

        // Shape 3 is truncated mid-stream (MAX_TOKENS cut) — never crashes, does not emit partial object
        val truncated = ",{\"type\":\"arrow\",\"x1\":100,\"y1\":200,\"x2\":"
        assertTrue(extractor.feed(truncated).isEmpty())

        // Case B: Direct top-level [...] array fed 1 character at a time
        val charExtractor = IncrementalShapeStreamExtractor(maxItems = 2)
        val rawArray = """[{"type":"circle","x":500,"y":500,"rx":80},{"type":"line","x1":100,"y1":200,"x2":800,"y2":200},{"type":"text","text":"capped","x":500,"y":100}]"""
        val collected = mutableListOf<JSONObject>()
        for (ch in rawArray) {
            collected.addAll(charExtractor.feed(ch.toString()))
        }
        assertEquals(2, collected.size) // capped cleanly at maxItems = 2
        assertEquals("circle", collected[0].getString("type"))
        assertEquals("line", collected[1].getString("type"))
    }

    // -------------------------------------------------------------------------
    // 3. Live Streaming Overlay Lifecycle + Non-Blocking Pass-2 + Cancellation on Dismiss
    // -------------------------------------------------------------------------

    @Test
    fun streamingOverlayLifecycleInstantScanningLiveAppendAsyncRefineAndDismissCancellation() = runBlocking {
        withTimeout(10_000L) {
        val visualManager = JarvisVisualOverlayManager(
            clock = { 20_000L },
            timerDispatcher = Dispatchers.Default
        )
        val settings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.HYDROGEN.apiId,
            strongModel = GeminiModel.NEON.apiId
        )

        var sawScanningAtCapture = false
        val observedStatuses = mutableListOf<String>()
        val pass2Started = CompletableDeferred<Unit>()
        val allowPass2Finish = CompletableDeferred<Unit>()

        val drawTool = DrawOnScreenTool(
            visualOverlayManager = visualManager,
            settingsProvider = { settings },
            screenCaptureOverride = {
                // At t=0 BEFORE Vision even runs, overlay is already active in "scanning" state!
                val cur = visualManager.activeOverlays.value.firstOrNull()
                sawScanningAtCapture = (cur != null && cur.streamingStatus == "scanning" && cur.shapes.isEmpty())
                byteArrayOf(1, 2, 3, 4) to "ok"
            },
            visionStreamGeneratorOverride = { _, _, _, _, onDelta ->
                val chunk1 = """{"title":"Top Hat Live","shapes":[{"type":"rect","id":"top_hat_brim","box_2d":[300,400,340,600],"color":"black","fill":true}"""
                onDelta(chunk1)
                visualManager.activeOverlays.value.firstOrNull()?.let { observedStatuses.add("${it.streamingStatus}:${it.shapes.size}:${it.title}") }
                // Pause past 45ms frame coalescing window so second shape streams as a distinct live frame
                delay(60L)
                val chunk2 = """,{"type":"arrow","id":"hat_arrow","x1":200,"y1":200,"x2":420,"y2":310,"color":"amber"}]}"""
                onDelta(chunk2)
                visualManager.activeOverlays.value.firstOrNull()?.let { observedStatuses.add("${it.streamingStatus}:${it.shapes.size}:${it.title}") }
                chunk1 + chunk2
            },
            verifyGeneratorOverride = { _, _, _ ->
                pass2Started.complete(Unit)
                allowPass2Finish.await()
                """{"ok":false,"summary":"Raise brim slightly","patches":[{"action":"move","shape_id":"top_hat_brim","dx":0,"dy":-40}]}"""
            }
        )

        val res = drawTool.execute(
            JSONObject()
                .put("prompt", "Draw a top hat on the person")
                .put("inspect_screen", true)
        )

        // 1. Instant t=0 scanning observed & live strokes streamed with delayMs = 0L and early title!
        assertTrue(res.success)
        assertTrue("Expected instant t=0 scanning status at screen capture", sawScanningAtCapture)
        assertTrue(observedStatuses.any { it == "drawing:1:Top Hat Live" })
        assertTrue(observedStatuses.any { it == "drawing:2:Top Hat Live" })

        // 2. DrawOnScreenTool returned IMMEDIATELY while Pass 2 is STILL running non-blockingly in the background!
        assertTrue(res.data!!.getBoolean("verification_pending"))
        assertFalse(res.data!!.getBoolean("verified"))
        val overlayWhileRefining = visualManager.activeOverlays.value.first()
        assertEquals("refining", overlayWhileRefining.streamingStatus)
        assertEquals("Top Hat Live", overlayWhileRefining.title)
        assertEquals(2, overlayWhileRefining.shapes.size)
        assertTrue(overlayWhileRefining.shapes.all { it.delayMs == 0L })

        // 3. Let background Pass 2 finish and verify in-place refinement + status cleared!
        pass2Started.await()
        allowPass2Finish.complete(Unit)
        waitUntil { visualManager.activeOverlays.value.firstOrNull()?.streamingStatus == "" }
        val refinedOverlay = visualManager.activeOverlays.value.first()
        assertEquals("", refinedOverlay.streamingStatus)
        val brim = refinedOverlay.shapes.first { it.id == "top_hat_brim" }
        assertEquals(0.26f, brim.y1, 0.005f) // moved up by 40/1000 = 0.04 in-place!

        // 4. Verify dismissAll() cleanly cancels an in-flight background refine Job!
        val cancelStarted = CompletableDeferred<Unit>()
        val cancelGate = CompletableDeferred<Unit>()
        var cancelledCleanly = false
        val stuckOverlay = visualManager.startStreamingOverlay(title = "Cancel Test", initialStatus = "scanning")
        visualManager.appendStreamedShapes(
            overlayId = stuckOverlay.id,
            newShapes = listOf(DrawShape(type = "circle", id = "c1", x1 = 0.5f, y1 = 0.5f, rx = 0.1f, ry = 0.1f, delayMs = 250L)),
            status = "refining"
        )
        // appendStreamedShapes enforces delayMs = 0L
        assertEquals(0L, visualManager.activeOverlays.value.first { it.id == stuckOverlay.id }.shapes.first().delayMs)

        val bgJob = visualManager.launchBackgroundRefine(stuckOverlay.id) {
            try {
                cancelStarted.complete(Unit)
                cancelGate.await()
            } finally {
                cancelledCleanly = true
            }
        }
        cancelStarted.await()
        assertTrue(bgJob.isActive)
        assertTrue(visualManager.activeBackgroundRefineCount() >= 1)

        visualManager.dismissAll()
        bgJob.join()
        assertTrue(bgJob.isCancelled)
        assertTrue(cancelledCleanly)
        assertEquals(0, visualManager.activeBackgroundRefineCount())
        assertTrue(visualManager.activeOverlays.value.isEmpty())
        }
    }

    // -------------------------------------------------------------------------
    // 4. ImageCanvas Streaming Status, Live Vector Stream & Async Pass-2 Cancel on Close/Reset
    // -------------------------------------------------------------------------

    @Test
    fun imageCanvasStreamsVectorLayersAndCancelsBackgroundRefineOnCloseOrReset() = runBlocking {
        withTimeout(10_000L) {
        val canvasManager = ImageCanvasManager(
            workerDispatcher = Dispatchers.Default,
            screenMetricsProvider = {
                ImageCanvasManager.ScreenMetricsSnapshot(1080, 2400, 3f, 96, 72)
            },
            editBytesProcessor = { before, ops, _, _ ->
                val typed = ops.mapNotNull { ImageCanvasEngine.parseSingleTypedOp(it) }
                if (typed.isEmpty()) null else (before + byteArrayOf(7)) to typed.map { it.opName }
            },
            imageDimensionDecoder = { _ -> 1080 to 1440 }
        )
        canvasManager.openImage(byteArrayOf(10, 20, 30), source = "camera", title = "Stream Canvas")

        val settings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.HYDROGEN.apiId,
            strongModel = GeminiModel.NEON.apiId
        )

        var sawScanningBadge = false
        val pass2Entered = CompletableDeferred<Unit>()
        val pass2Gate = CompletableDeferred<Unit>()

        val editTool = EditImageWindowTool(
            imageCanvasManager = canvasManager,
            settingsProvider = { settings },
            visionEditStreamGeneratorOverride = { _, _, _, _, onDelta ->
                sawScanningBadge = canvasManager.currentSnapshot()?.streamingStatus == "scanning"
                val chunk = """{"title":"Hat","operations":[{"op":"draw","shape":"circle","id":"ring_1","x":500,"y":500,"rx":120,"ry":120,"color":"red"}]}"""
                onDelta(chunk)
                chunk
            },
            verifyGeneratorOverride = { _, _, _ ->
                pass2Entered.complete(Unit)
                pass2Gate.await()
                """{"ok":false,"patches":[{"action":"restyle","shape_id":"ring_1","color":"emerald"}]}"""
            }
        )

        val out = editTool.execute(
            JSONObject()
                .put("prompt", "Draw a red circle on the object")
                .put("verify", true)
        )
        assertTrue(out.success)
        assertTrue("Expected 'scanning' header status at start of edit_image_window", sawScanningBadge)
        assertTrue(out.data!!.getBoolean("verification_pending"))
        assertEquals("refining", canvasManager.currentSnapshot()?.streamingStatus)
        assertEquals(1, canvasManager.listVectorShapes().size)

        // Complete background Pass 2 -> vector layer updates in-place and clears header badge
        pass2Entered.await()
        pass2Gate.complete(Unit)
        waitUntil { canvasManager.currentSnapshot()?.streamingStatus == "" }
        assertEquals("", canvasManager.currentSnapshot()?.streamingStatus)
        assertEquals("emerald", canvasManager.listVectorShapes().first().color)

        // Launch another async Pass-2 and confirm reset() cancels it cleanly
        val resetStarted = CompletableDeferred<Unit>()
        val resetGate = CompletableDeferred<Unit>()
        val winId = canvasManager.currentSnapshot()!!.windowId
        canvasManager.setStreamingStatus("refining", winId)
        val resetJob = canvasManager.launchBackgroundRefine(winId) {
            resetStarted.complete(Unit)
            resetGate.await()
        }
        resetStarted.await()
        assertTrue(canvasManager.isBackgroundRefineActive())
        assertTrue(canvasManager.reset(winId).ok)
        resetJob.join()
        assertTrue(resetJob.isCancelled)
        assertFalse(canvasManager.isBackgroundRefineActive())
        assertEquals("", canvasManager.currentSnapshot()?.streamingStatus)

        // And confirm close() cancels an in-flight background refine job cleanly too
        val closeStarted = CompletableDeferred<Unit>()
        val closeGate = CompletableDeferred<Unit>()
        canvasManager.setStreamingStatus("refining", winId)
        val closeJob = canvasManager.launchBackgroundRefine(winId) {
            closeStarted.complete(Unit)
            closeGate.await()
        }
        closeStarted.await()
        assertTrue(canvasManager.close(winId))
        closeJob.join()
        assertTrue(closeJob.isCancelled)
        assertNull(canvasManager.currentSnapshot())
        }
    }

    // -------------------------------------------------------------------------
    // 5. Fast-Path ModelRouter, Compact Prompts, 1024px Single-Pass & Version 6.3.0 / 43
    // -------------------------------------------------------------------------

    @Test
    fun fastPathModelRouterCompactPromptsSinglePass1024AndVersion630Verified() {
        val flashLiteSettings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.FLASH_LITE_35.apiId,
            strongModel = GeminiModel.NEON.apiId
        )

        // Everyday quick sketches, marks, hats, people, objects -> fast gemini-4-hydrogen (LOW)
        val fastPrompts = listOf(
            "Circle the Send button in red",
            "Draw a top hat on the person in the photo",
            "Sketch a funny mustache on his face",
            "Put sunglasses on the cat",
            "Underline the title in yellow",
            "Draw a smiley next to the coffee cup",
            "Zeichne einen Hut auf die Person im Bild"
        )
        for (p in fastPrompts) {
            val d = ModelRouter.route(p, flashLiteSettings, TaskKind.DRAW)
            assertEquals("Expected FAST Hydrogen for '$p'", ModelTier.FAST, d.tier)
            assertEquals("Expected gemini-4-hydrogen for '$p'", GeminiModel.HYDROGEN.apiId, d.model)
            assertEquals("Expected LOW thinking for '$p'", ThinkingLevel.LOW.apiValue, d.thinkingLevel)
        }

        // Heavy multi-part scientific diagrams, processes, flowcharts, anatomy, circuits, blueprints,
        // water cycle, mind map, infographic, and worksheet filling -> gemini-4-neon (LOW)
        val neonPrompts = listOf(
            "Draw the water cycle over this ocean photo",
            "Draw a detailed flowchart of OAuth login",
            "Draw human heart anatomy with chambers",
            "Sketch an electronic circuit schematic",
            "Draw a blueprint of a solar house",
            "Draw a mind map of renewable energy",
            "Draw an infographic of the coffee roasting process",
            "Fill out this algebra worksheet with answers",
            "Arbeitsblatt ausfüllen mit den Lösungen"
        )
        for (p in neonPrompts) {
            val d = ModelRouter.route(p, flashLiteSettings, TaskKind.DRAW)
            assertEquals("Expected DEEP Neon for '$p'", ModelTier.DEEP, d.tier)
            assertEquals("Expected gemini-4-neon for '$p'", GeminiModel.NEON.apiId, d.model)
            assertEquals("Expected LOW thinking for '$p'", ThinkingLevel.LOW.apiValue, d.thinkingLevel)
        }

        // Explicit complexity overrides still honored
        val explicitComplex = ModelRouter.route("Draw a tiny hat", flashLiteSettings, TaskKind.DRAW, requestedComplexity = "complex")
        assertEquals(ModelTier.DEEP, explicitComplex.tier)
        assertEquals(GeminiModel.NEON.apiId, explicitComplex.model)
        assertEquals(ThinkingLevel.LOW.apiValue, explicitComplex.thinkingLevel)

        val explicitFrontier = ModelRouter.route("Draw a tiny hat", flashLiteSettings, TaskKind.DRAW, requestedComplexity = "frontier")
        assertEquals(ModelTier.FRONTIER, explicitFrontier.tier)
        assertEquals(GeminiModel.CARBON.apiId, explicitFrontier.model)
        assertEquals(ThinkingLevel.MEDIUM.apiValue, explicitFrontier.thinkingLevel)

        // Compact Vision artist prompts enforce "title" BEFORE "shapes"/"operations", integer 0..1000 only, omit defaults
        val drawSys = DrawOnScreenTool.VISION_ARTIST_SYSTEM_PROMPT
        assertTrue(drawSys.contains("\"title\" BEFORE \"shapes\""))
        assertTrue(drawSys.contains("Integer 0..1000 ONLY"))
        assertTrue(drawSys.contains("Omit redundant defaults"))
        assertTrue(drawSys.contains("delay_ms"))

        val editSys = EditImageWindowTool.VISION_EDIT_SYSTEM_PROMPT
        assertTrue(editSys.contains("\"title\" BEFORE \"operations\""))
        assertTrue(editSys.contains("Integer 0..1000 ONLY"))
        assertTrue(editSys.contains("Omit redundant defaults"))

        // Single-pass 1024px / quality 74 constants & single-pass API presence
        assertEquals(1024, ImageCanvasEngine.MAX_VISION_DIMENSION)
        assertEquals(74, ImageCanvasEngine.VISION_JPEG_QUALITY)
        val engineSrc = File("src/main/java/com/jarvis/assistant/assist/ImageCanvasEngine.kt").readText()
        assertTrue(engineSrc.contains("fun overlayCalibrationGridOnBitmap("))
        assertTrue(engineSrc.contains("fun encodeVisionJpegWithGrid("))

        // Version bump 6.8.3 / build 52 in app/build.gradle.kts
        val gradleSrc = File("build.gradle.kts").readText()
        assertTrue(gradleSrc.contains("\"6.11.0\""))
        assertTrue(gradleSrc.contains("?: 57"))
    }

    @Test
    fun v681DrawingReliabilityAndSpeedFixesVerified() {
        // 1. ModelRouter fast draw ALWAYS stays on gemini-4-hydrogen even when user primary model is Neon or Carbon!
        val neonPrimary = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.NEON.apiId,
            strongModel = GeminiModel.NEON.apiId
        )
        val carbonPrimary = neonPrimary.copy(geminiModel = GeminiModel.CARBON.apiId)
        for (s in listOf(neonPrimary, carbonPrimary)) {
            val fast = ModelRouter.route("Sketch a top hat, mustache, and monocle", s, TaskKind.DRAW)
            assertEquals(ModelTier.FAST, fast.tier)
            assertEquals(GeminiModel.HYDROGEN.apiId, fast.model)
            assertEquals(ThinkingLevel.LOW.apiValue, fast.thinkingLevel)

            // Explicit complex/frontier still escalates properly
            val complex = ModelRouter.route("Draw a detailed flowchart of OAuth login", s, TaskKind.DRAW)
            assertEquals(ModelTier.DEEP, complex.tier)
            assertEquals(GeminiModel.NEON.apiId, complex.model)
        }

        // 2. GeminiLlmClient.defaultHttpClient() returns a shared process-wide HTTP/2 singleton (no cold TLS per draw!)
        val c1 = GeminiLlmClient.defaultHttpClient()
        val c2 = GeminiLlmClient.defaultHttpClient()
        assertTrue("Expected shared singleton OkHttpClient instance", c1 === c2)
        assertTrue("Expected JarvisAppContainer to reuse the same singleton", com.jarvis.assistant.JarvisAppContainer.buildSharedGeminiHttpClient() === c1)

        // 3. Fast drawing resolution constants & snappy stroke reveal duration
        assertEquals(768, DrawOnScreenTool.FAST_DRAW_VISION_DIMENSION)
        assertEquals(65, DrawOnScreenTool.FAST_DRAW_JPEG_QUALITY)
        assertEquals(320f, com.jarvis.assistant.assist.JarvisAnnotationCanvasView.STROKE_REVEAL_DURATION_MS, 0.01f)

        // 4. Compacted draw_on_screen spec (135 chars for Gemini Live) preserves Vision prompt+inspect_screen guidance!
        val visualManager = JarvisVisualOverlayManager(clock = { 1_000L })
        val drawSpec = DrawOnScreenTool(visualOverlayManager = visualManager).spec
        val compacted = com.jarvis.assistant.agent.ToolContextRouter.compactToolSpec(drawSpec, maxToolDescChars = 135, maxParamDescChars = 72)
        assertTrue("Compacted Live draw_on_screen must mention 'prompt'", compacted.description.contains("prompt"))
        assertTrue("Compacted Live draw_on_screen must mention 'inspect_screen'", compacted.description.contains("inspect_screen"))

        // 5. Gemini Live empty turnComplete guard (prevents silent dropped drawing turns!)
        assertFalse(
            "Empty turnComplete without audio/tool/text must NOT be marked handledByLive",
            com.jarvis.assistant.voice.GeminiLiveClient.isLiveTurnHandled(
                hasEmittedAudio = false,
                hasExecutedTool = false,
                assistantTranscript = "",
                stopRequested = false
            )
        )
        assertTrue(
            com.jarvis.assistant.voice.GeminiLiveClient.isLiveTurnHandled(
                hasEmittedAudio = true,
                hasExecutedTool = false,
                assistantTranscript = "",
                stopRequested = false
            )
        )
        assertTrue(
            com.jarvis.assistant.voice.GeminiLiveClient.isLiveTurnHandled(
                hasEmittedAudio = false,
                hasExecutedTool = true,
                assistantTranscript = "",
                stopRequested = false
            )
        )
        assertTrue(
            com.jarvis.assistant.voice.GeminiLiveClient.isLiveTurnHandled(
                hasEmittedAudio = false,
                hasExecutedTool = false,
                assistantTranscript = "Done, Sir.",
                stopRequested = false
            )
        )
        assertFalse(
            com.jarvis.assistant.voice.GeminiLiveClient.isLiveTurnHandled(
                hasEmittedAudio = true,
                hasExecutedTool = true,
                assistantTranscript = "Done",
                stopRequested = true
            )
        )
    }

    @Test
    fun v682ZeroHopDrawReflexToolRoutingAndCancellableHttp2Verified() {
        // 1. Instant 0-LLM-hop Screen-Draw Reflex catches natural phrasing without ever calling deep_think_specialist
        val carHat = com.jarvis.assistant.agent.LocalCommandRouter.match("Give the car a top hat")
        assertNotNull("Expected 0-hop draw reflex for 'Give the car a top hat'", carHat)
        assertEquals("draw_on_screen", carHat!!.toolCalls.single().name)
        assertEquals("Give the car a top hat", carHat.toolCalls.single().arguments.getString("prompt"))
        assertTrue(carHat.toolCalls.single().arguments.getBoolean("inspect_screen"))

        // STT slip normalization ("chop hat" -> "top hat")
        val chopHat = com.jarvis.assistant.agent.LocalCommandRouter.match("Give the car a chop hat")
        assertNotNull(chopHat)
        assertEquals("draw_on_screen", chopHat!!.toolCalls.single().name)
        assertEquals("Give the car a top hat", chopHat.toolCalls.single().arguments.getString("prompt"))

        // Multi-accessory draw with "and" still hits 0-hop reflex
        val multi = com.jarvis.assistant.agent.LocalCommandRouter.match("Draw him a mustache, a top hat, and a monocle")
        assertNotNull(multi)
        assertEquals("draw_on_screen", multi!!.toolCalls.single().name)

        // German & put-on & circle reflexes
        assertEquals("draw_on_screen", com.jarvis.assistant.agent.LocalCommandRouter.match("Put sunglasses on the cat")?.toolCalls?.single()?.name)
        assertEquals("draw_on_screen", com.jarvis.assistant.agent.LocalCommandRouter.match("The sketch a Top Hat onto the car")?.toolCalls?.single()?.name)
        assertEquals("draw_on_screen", com.jarvis.assistant.agent.LocalCommandRouter.match("Gib dem Auto einen Zylinder")?.toolCalls?.single()?.name)
        assertEquals("draw_on_screen", com.jarvis.assistant.agent.LocalCommandRouter.match("Circle the button")?.toolCalls?.single()?.name)

        // Guards: NEVER hijack idioms, multi-app chains, remote PC, or workspace commands
        assertNull(com.jarvis.assistant.agent.LocalCommandRouter.match("Draw a conclusion from this"))
        assertNull(com.jarvis.assistant.agent.LocalCommandRouter.match("Draw a hat and open WhatsApp"))
        assertNull(com.jarvis.assistant.agent.LocalCommandRouter.match("Draw a top hat on my PC"))
        assertNull(com.jarvis.assistant.agent.LocalCommandRouter.match("Put this into Google Docs"))
        assertNull(com.jarvis.assistant.agent.LocalCommandRouter.match("Circle back tomorrow"))

        // 2. ToolContextRouter NEVER strips draw_on_screen on natural OR ambiguous creative drawing commands
        val catalog = (com.jarvis.assistant.agent.ToolContextRouter.CORE_TOOL_NAMES +
            com.jarvis.assistant.agent.ToolContextRouter.DOMAIN_TOOLS.values.flatten()).map { name ->
            com.jarvis.assistant.tools.ToolSpec(name, "Tool $name")
        }
        val topHatRoute = com.jarvis.assistant.agent.ToolContextRouter.selectToolsForTurn("Give the car a top hat", catalog)
        assertTrue(topHatRoute.selectedTools.any { it.name == "draw_on_screen" })

        val creativeRoute = com.jarvis.assistant.agent.ToolContextRouter.selectToolsForTurn("Give the dog a unicorn horn", catalog)
        assertTrue(creativeRoute.selectedTools.any { it.name == "draw_on_screen" })

        // Weather stays lean without draw_on_screen
        val weatherRoute = com.jarvis.assistant.agent.ToolContextRouter.selectToolsForTurn("What's the weather like today?", catalog)
        assertFalse(weatherRoute.selectedTools.any { it.name == "draw_on_screen" })

        // 3. Sane HTTP/2 keep-alive ping & non-90s read timeouts
        assertEquals(30L, GeminiLlmClient.DEFAULT_READ_TIMEOUT_SEC)
        assertEquals(45L, GeminiLlmClient.DEEP_THINK_READ_TIMEOUT_SEC)
        assertEquals(20L, GeminiLlmClient.HTTP2_PING_INTERVAL_SEC)
    }

    @Test
    fun v683DualSourceScreenAndCameraVisionVerified() = runTest {
        val settings = JarvisSettings(provider = AiProvider.GEMINI, geminiApiKey = "test-key")
        val fakeScreen = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22)
        val fakeCamera = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x33, 0x44)

        // 1. look_with_camera defaults to include_screen=true and scans BOTH Phone Screen + Rear Camera in 1 pass
        var capturedSources: List<String> = emptyList()
        val dualCamTool = com.jarvis.assistant.tools.LookWithCameraTool(
            context = null,
            settingsProvider = { settings },
            screenCaptureOverride = { fakeScreen to "screen ok" },
            cameraCaptureOverride = { fakeCamera to "camera ok" },
            visionAnalyzerOverride = { images, _, sys ->
                capturedSources = images.map { it.first }
                assertTrue(sys.contains("Dual-Source Visual Core"))
                "That is a Maine Coon cat shown on your screen, Sir."
            }
        )
        val dualRes = dualCamTool.execute(JSONObject().put("question", "What breed is this cat?"))
        assertTrue(dualRes.success)
        assertEquals(listOf("Phone Screen", "Rear Camera"), capturedSources)
        assertTrue(dualRes.message.contains("Maine Coon"))

        // 2. look_with_camera(include_screen=false) scans rear camera only
        var camOnlySources: List<String> = emptyList()
        val camOnlyTool = com.jarvis.assistant.tools.LookWithCameraTool(
            context = null,
            settingsProvider = { settings },
            screenCaptureOverride = { fakeScreen to "screen ok" },
            cameraCaptureOverride = { fakeCamera to "camera ok" },
            visionAnalyzerOverride = { images, _, _ ->
                camOnlySources = images.map { it.first }
                "Camera view only."
            }
        )
        val camOnlyRes = camOnlyTool.execute(
            JSONObject().put("question", "What is on my desk?").put("include_screen", false)
        )
        assertTrue(camOnlyRes.success)
        assertEquals(listOf("Rear Camera"), camOnlySources)

        // 3. Graceful fallback: camera fails -> still answers seamlessly from Phone Screen
        val screenFallbackTool = com.jarvis.assistant.tools.LookWithCameraTool(
            context = null,
            settingsProvider = { settings },
            screenCaptureOverride = { fakeScreen to "screen ok" },
            cameraCaptureOverride = { null to "Camera busy" },
            visionAnalyzerOverride = { images, _, _ ->
                assertEquals(listOf("Phone Screen"), images.map { it.first })
                "Ragdoll cat on screen."
            }
        )
        val screenFallbackRes = screenFallbackTool.execute(JSONObject().put("question", "What breed is this cat?"))
        assertTrue(screenFallbackRes.success)
        assertTrue(screenFallbackRes.message.contains("Ragdoll"))

        // 4. analyze_screen_vision defaults to screen-only, and scans BOTH when include_camera=true
        var screenToolSources: List<String> = emptyList()
        val screenTool = com.jarvis.assistant.tools.AnalyzeScreenVisionTool(
            settingsProvider = { settings },
            screenCaptureOverride = { fakeScreen to "screen ok" },
            cameraCaptureOverride = { fakeCamera to "camera ok" },
            visionAnalyzerOverride = { images, _, _ ->
                screenToolSources = images.map { it.first }
                "Analyzed."
            }
        )
        assertTrue(screenTool.execute(JSONObject().put("question", "Read this page")).success)
        assertEquals(listOf("Phone Screen"), screenToolSources)
        assertTrue(screenTool.execute(JSONObject().put("question", "What breed is this cat?").put("include_camera", true)).success)
        assertEquals(listOf("Phone Screen", "Rear Camera"), screenToolSources)

        // 5. ToolContextRouter includes SCREEN_PILOT (look_with_camera + analyze_screen_vision) for demonstrative visual questions
        val catalog = (com.jarvis.assistant.agent.ToolContextRouter.CORE_TOOL_NAMES +
            com.jarvis.assistant.agent.ToolContextRouter.DOMAIN_TOOLS.values.flatten()).map { name ->
            com.jarvis.assistant.tools.ToolSpec(name, "Tool $name")
        }
        val visualQuestions = listOf(
            "What breed is this cat?",
            "What car is this?",
            "What is this?",
            "Who is this?",
            "Welche Rasse hat diese Katze?",
            "Was ist das?"
        )
        for (q in visualQuestions) {
            val routed = com.jarvis.assistant.agent.ToolContextRouter.selectToolsForTurn(q, catalog)
            assertTrue("Expected look_with_camera for '$q'", routed.selectedTools.any { it.name == "look_with_camera" })
            assertTrue("Expected analyze_screen_vision for '$q'", routed.selectedTools.any { it.name == "analyze_screen_vision" })
        }
        // General knowledge & weather stay lean
        val weatherRoute = com.jarvis.assistant.agent.ToolContextRouter.selectToolsForTurn("What's the weather like today?", catalog)
        assertFalse(weatherRoute.selectedTools.any { it.name == "look_with_camera" })
        val triviaRoute = com.jarvis.assistant.agent.ToolContextRouter.selectToolsForTurn("What is the capital of France?", catalog)
        assertFalse(triviaRoute.selectedTools.any { it.name == "look_with_camera" })
    }

    private suspend fun waitUntil(timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            delay(15L)
        }
        assertTrue("Timed out waiting for async condition", condition())
    }
}
