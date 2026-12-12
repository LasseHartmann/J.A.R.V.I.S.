package com.jarvis.assistant

import com.jarvis.assistant.agent.ActiveUiDomains
import com.jarvis.assistant.agent.ChatMessage
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisLanguageMode
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.LocalCommandRouter
import com.jarvis.assistant.agent.MessageRole
import com.jarvis.assistant.agent.ModelRouter
import com.jarvis.assistant.agent.ModelTier
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.SpokenLanguage
import com.jarvis.assistant.agent.TaskKind
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.agent.ToolContextRouter
import com.jarvis.assistant.agent.ToolDomain
import com.jarvis.assistant.agent.ToolResult
import com.jarvis.assistant.link.JarvisPcLinkClient
import com.jarvis.assistant.link.MeshEndpointBackoff
import com.jarvis.assistant.tools.ToolParam
import com.jarvis.assistant.tools.ToolSpec
import com.jarvis.assistant.voice.GeminiLiveClient
import com.jarvis.assistant.voice.JarvisVoiceEngine
import com.jarvis.assistant.voice.SentenceChunker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LatencyOptimizationV66Test {

    private fun buildFullCatalogSpecs(): List<ToolSpec> {
        val allNames = (ToolContextRouter.CORE_TOOL_NAMES + ToolContextRouter.DOMAIN_TOOLS.values.flatten())
            .toList()
        return allNames.map { name ->
            ToolSpec(
                name = name,
                description = "Detailed description for $name. " +
                    "This verbose secondary sentence explains many optional edge cases, formatting details, and example invocations that inflate prompt tokens.",
                params = listOf(
                    ToolParam(
                        name = "target",
                        type = "string",
                        description = "Verbose parameter guidance describing every nuance and example value for $name in great length.",
                        required = true,
                        enumValues = listOf("auto", "fast")
                    )
                ),
                defaultRisk = RiskLevel.SAFE
            )
        }
    }

    @Test
    fun toolContextRouterPrunesSimpleQueriesAndUnionsMultiIntentDomains() {
        val fullCatalog = buildFullCatalogSpecs()
        assertTrue("Catalog should represent large toolset", fullCatalog.size >= 60)

        // 1. Simple factual / weather query should drop >= 70% of tools
        val weatherRoute = ToolContextRouter.selectToolsForTurn(
            userInput = "What's the weather like today?",
            allSpecs = fullCatalog
        )
        assertTrue(
            "Weather query should stay lean (<= 18 tools), got ${weatherRoute.selectedTools.size}",
            weatherRoute.selectedTools.size <= 18
        )
        assertTrue(weatherRoute.activeDomains.isEmpty())
        assertTrue(weatherRoute.selectedTools.any { it.name == "get_weather" })
        assertTrue(weatherRoute.selectedTools.any { it.name == "live_web_answer" })
        assertFalse(weatherRoute.selectedTools.any { it.name == "draw_on_screen" })
        assertFalse(weatherRoute.selectedTools.any { it.name == "control_ir_device" })

        // 2. German multi-intent query unions COMMS + SMART_NOTES + SCREEN_PILOT
        val multiRoute = ToolContextRouter.selectToolsForTurn(
            userInput = "Mach Notizen von meinem Bildschirm und schick eine WhatsApp Nachricht",
            allSpecs = fullCatalog
        )
        assertTrue(ToolDomain.SMART_NOTES in multiRoute.activeDomains)
        assertTrue(ToolDomain.COMMS in multiRoute.activeDomains)
        assertTrue(ToolDomain.SCREEN_PILOT in multiRoute.activeDomains)
        assertTrue(multiRoute.selectedTools.any { it.name == "take_note" })
        assertTrue(multiRoute.selectedTools.any { it.name == "send_whatsapp" })
        assertFalse(multiRoute.selectedTools.any { it.name == "control_ir_device" })

        // 3. Active visual overlay continuity keeps DRAWING tools even on pronoun follow-up
        val followUpOverlay = ToolContextRouter.selectToolsForTurn(
            userInput = "Make it a bit bigger and move it left",
            allSpecs = fullCatalog,
            uiState = ActiveUiDomains(hasVisualOverlay = true)
        )
        assertTrue(ToolDomain.DRAWING in followUpOverlay.activeDomains)
        assertTrue(followUpOverlay.selectedTools.any { it.name == "modify_drawing" })

        // 4. Recent history continuity keeps WEB_APP active on follow-up
        val historyFollowUp = ToolContextRouter.selectToolsForTurn(
            userInput = "Close it please",
            allSpecs = fullCatalog,
            recentHistory = listOf(
                ChatMessage(role = MessageRole.USER, content = "Open a pomodoro timer"),
                ChatMessage(role = MessageRole.ASSISTANT, content = "Opened Pomodoro web app, Sir.")
            )
        )
        assertTrue(ToolDomain.WEB_APP in historyFollowUp.activeDomains)
        assertTrue(historyFollowUp.selectedTools.any { it.name == "control_web_app_window" })

        // 5. Synthetic / uncataloged tools are NEVER dropped
        val syntheticSpec = ToolSpec(
            name = "custom_plugin_tool",
            description = "Custom plugin",
            params = emptyList(),
            defaultRisk = RiskLevel.SAFE
        )
        val withCustom = ToolContextRouter.selectToolsForTurn(
            userInput = "What is the capital of France?",
            allSpecs = fullCatalog + syntheticSpec
        )
        assertTrue(withCustom.selectedTools.any { it.name == "custom_plugin_tool" })

        // 6. Schema compaction shortens verbose descriptions while preserving enum values & types
        val compacted = ToolContextRouter.compactToolSpec(fullCatalog.first(), maxToolDescChars = 80, maxParamDescChars = 50)
        assertTrue(compacted.description.length <= 82)
        assertTrue(compacted.params.first().description.length <= 52)
        assertEquals(listOf("auto", "fast"), compacted.params.first().enumValues)
        assertEquals("string", compacted.params.first().type)
        assertTrue(compacted.params.first().required)
    }

    @Test
    fun jarvisPersonaCompactRestAndLivePromptsCutPromptTokensSignificantly() {
        val settings = JarvisSettings(languageMode = JarvisLanguageMode.BILINGUAL_EN_DE)

        val fullPrompt = JarvisPersona.buildSystemPrompt(
            settings = settings,
            telemetryContext = "Battery 85%",
            memories = emptyList(),
            hasIrBlaster = true,
            pcLinked = true
        )
        val compactRestPrompt = JarvisPersona.buildSystemPrompt(
            settings = settings,
            telemetryContext = "Battery 85%",
            memories = emptyList(),
            hasIrBlaster = true,
            pcLinked = true,
            activeDomains = emptySet()
        )
        assertTrue(
            "Compact REST prompt (${compactRestPrompt.length}) should be < 50% of full prompt (${fullPrompt.length})",
            compactRestPrompt.length < fullPrompt.length * 0.50
        )
        assertTrue(compactRestPrompt.contains("end_conversation"))
        assertFalse(compactRestPrompt.contains("Drawing Studio v6.1"))
        assertFalse(compactRestPrompt.contains("Floating Interactive Web App Windows"))
        assertFalse(compactRestPrompt.contains("Smart Notes Studio"))

        // When DRAWING domain is active, Drawing Studio guidance IS included
        val drawingPrompt = JarvisPersona.buildSystemPrompt(
            settings = settings,
            telemetryContext = "Battery 85%",
            memories = emptyList(),
            activeDomains = setOf(ToolDomain.DRAWING)
        )
        assertTrue(drawingPrompt.contains("Drawing Studio v6.1"))
        assertFalse(drawingPrompt.contains("Smart Notes Studio"))

        // Compact Live prompt strips verbose multi-paragraph essays and never leaks [DE]/[EN] tags
        val fullLivePrompt = JarvisPersona.buildSystemPrompt(
            settings = settings,
            telemetryContext = "Battery 85%",
            memories = emptyList(),
            forLiveAudio = true,
            compactForLive = false
        )
        val compactLivePrompt = JarvisPersona.buildSystemPrompt(
            settings = settings,
            telemetryContext = "Battery 85%",
            memories = emptyList(),
            forLiveAudio = true,
            compactForLive = true
        )
        assertTrue(
            "Compact Live prompt (${compactLivePrompt.length}) should be < 55% of full Live prompt (${fullLivePrompt.length})",
            compactLivePrompt.length < fullLivePrompt.length * 0.55
        )
        assertFalse(compactLivePrompt.contains("[DE]"))
        assertFalse(compactLivePrompt.contains("[EN]"))
        assertTrue(compactLivePrompt.contains("Live Speech Mode"))
        assertTrue(compactLivePrompt.contains("end_conversation"))
    }

    @Test
    fun modelRouterKeepsSimpleDrawChatCommandsFastOnHydrogen() {
        val settings = JarvisSettings(
            geminiApiKey = "test",
            geminiModel = GeminiModel.HYDROGEN.apiId,
            thinkingLevel = ThinkingLevel.LOW.apiValue,
            autoEscalateStrongModel = true
        )

        val simpleDe = ModelRouter.route("Zeichne einen roten Hut auf das Foto", settings, TaskKind.CHAT)
        assertEquals(ModelTier.FAST, simpleDe.tier)
        assertEquals("gemini-4-hydrogen", simpleDe.model)

        val simpleEn = ModelRouter.route("Draw the arrow over there", settings, TaskKind.CHAT)
        assertEquals(ModelTier.FAST, simpleEn.tier)
        assertEquals("gemini-4-hydrogen", simpleEn.model)

        val complexDiagram = ModelRouter.route("Draw a diagram of the water cycle", settings, TaskKind.CHAT)
        assertEquals(ModelTier.DEEP, complexDiagram.tier)
        assertEquals("gemini-4-neon", complexDiagram.model)
    }

    @Test
    fun geminiLiveSetupIncludesFastNativeVadCompactedSchemasAndSnappyEndpointing() {
        val specs = buildFullCatalogSpecs().take(40)
        val compactPayload = GeminiLiveClient.buildSetupPayload(
            model = "gemini-4-live",
            systemPrompt = "Compact live prompt",
            voiceName = "Charon",
            tools = specs,
            includeRealtimeVad = true,
            compactSchemas = true
        )
        val verbosePayload = GeminiLiveClient.buildSetupPayload(
            model = "gemini-4-live",
            systemPrompt = "Compact live prompt",
            voiceName = "Charon",
            tools = specs,
            includeRealtimeVad = false,
            compactSchemas = false
        )

        val setup = compactPayload.getJSONObject("setup")
        val vad = setup.getJSONObject("realtimeInputConfig").getJSONObject("automaticActivityDetection")
        assertFalse(vad.getBoolean("disabled"))
        assertEquals("END_SENSITIVITY_LOW", vad.getString("endOfSpeechSensitivity"))
        assertEquals(GeminiLiveClient.NATIVE_VAD_SILENCE_DURATION_MS, vad.getInt("silenceDurationMs"))
        assertEquals(1_400, GeminiLiveClient.NATIVE_VAD_SILENCE_DURATION_MS)
        assertEquals(1_650L, GeminiLiveClient.TRAILING_SILENCE_END_MS)

        assertFalse(verbosePayload.getJSONObject("setup").has("realtimeInputConfig"))
        assertTrue(
            "Compact setup payload (${compactPayload.toString().length}) must be smaller than verbose (${verbosePayload.toString().length})",
            compactPayload.toString().length < verbosePayload.toString().length
        )
    }

    @Test
    fun sentenceChunkerEarlyFirstClauseFlushSpeedsUpFirstTtsChunkWithoutBreakingDefault() {
        val input = "Certainly, Sir — the weather in Berlin is currently eighteen degrees and partly cloudy. Enjoy your afternoon."

        // Default constructor preserves strict full-sentence boundary behavior
        val defaultChunker = SentenceChunker()
        val defaultEmitted = defaultChunker.append(input)
        assertEquals(1, defaultEmitted.size)
        assertTrue(defaultEmitted.first().endsWith("cloudy."))

        // Early first-clause flush emits the first clause immediately on '— ' or ', ' once >= 26 chars
        val earlyChunker = SentenceChunker(firstClauseEarlyFlush = true, minFirstClauseChars = 26)
        val part1 = earlyChunker.append("Good morning Sir, the weather forecast today, ")
        assertEquals(1, part1.size)
        assertEquals("Good morning Sir, the weather forecast today,", part1.first())

        // Subsequent chunks do NOT split on commas — they wait for a full sentence boundary
        val part2 = earlyChunker.append("calls for clear skies, mild wind, and 21 degrees.")
        assertEquals(0, part2.size) // no trailing space after '.' yet
        val part3 = earlyChunker.append(" Have a great day!")
        assertEquals(1, part3.size)
        assertTrue(part3.first().endsWith("21 degrees."))
        assertEquals("Have a great day!", earlyChunker.flush())

        // Numeric commas like "1,000" are never split
        val numChunker = SentenceChunker(firstClauseEarlyFlush = true, minFirstClauseChars = 15)
        val numOut = numChunker.append("The total distance is about 1,000 kilometers ")
        assertTrue(numOut.isEmpty())
    }

    @Test
    fun localCommandRouterHandlesExpandedOverlayWindowNotesAndWebAppReflexes() {
        // 1. Clear drawing / overlay (EN + DE)
        val clearEn = LocalCommandRouter.match("Clear the drawing")
        assertNotNull(clearEn)
        assertEquals("dismiss_visual_overlay", clearEn!!.toolCalls.single().name)

        val clearDe = LocalCommandRouter.match("Zeichnung löschen")
        assertNotNull(clearDe)
        assertEquals("dismiss_visual_overlay", clearDe!!.toolCalls.single().name)
        assertTrue(clearDe.composeReply(listOf(ToolResult("1", "dismiss_visual_overlay", true, "ok")), "Sir").contains("gelöscht"))

        // 2. Undo & Restore drawing (EN + DE)
        val undoEn = LocalCommandRouter.match("Undo drawing")
        assertNotNull(undoEn)
        assertEquals("modify_drawing", undoEn!!.toolCalls.single().name)
        assertEquals("undo", undoEn.toolCalls.single().arguments.getString("action"))

        val restoreDe = LocalCommandRouter.match("Zeichnung wiederherstellen")
        assertNotNull(restoreDe)
        assertEquals("modify_drawing", restoreDe!!.toolCalls.single().name)
        assertEquals("restore", restoreDe.toolCalls.single().arguments.getString("action"))

        // 3. Close floating windows
        val closeCanvas = LocalCommandRouter.match("Close canvas")
        assertEquals("control_image_window", closeCanvas!!.toolCalls.single().name)
        assertEquals("close", closeCanvas.toolCalls.single().arguments.getString("action"))

        val closeWeb = LocalCommandRouter.match("Web app schließen")
        assertEquals("control_web_app_window", closeWeb!!.toolCalls.single().name)
        assertEquals("close", closeWeb.toolCalls.single().arguments.getString("action"))

        val closeNote = LocalCommandRouter.match("Close notes")
        assertEquals("manage_notes", closeNote!!.toolCalls.single().name)
        assertEquals("close_window", closeNote.toolCalls.single().arguments.getString("action"))

        // 4. Open Smart Notes (EN + DE)
        val notesEn = LocalCommandRouter.match("Show my notes")
        assertEquals("manage_notes", notesEn!!.toolCalls.single().name)
        assertEquals("open", notesEn.toolCalls.single().arguments.getString("action"))

        val notesDe = LocalCommandRouter.match("Öffne meine Notizen")
        assertEquals("manage_notes", notesDe!!.toolCalls.single().name)
        assertEquals("open", notesDe.toolCalls.single().arguments.getString("action"))

        // 5. Built-in 0ms Web App presets (EN + DE)
        val presetCases = mapOf(
            "Roll a die" to "dice",
            "Würfeln" to "dice",
            "Flip a coin" to "coin_flip",
            "Wirf eine Münze" to "coin_flip",
            "Open stopwatch" to "stopwatch",
            "Öffne Stoppuhr" to "stopwatch",
            "Start pomodoro" to "pomodoro",
            "Open metronome" to "metronome",
            "Open unit converter" to "unit_converter",
            "Open counter" to "counter",
            "Open scratchpad" to "notepad",
            "Floating calculator" to "calculator"
        )
        for ((phrase, expectedPreset) in presetCases) {
            val plan = LocalCommandRouter.match(phrase)
            assertNotNull("Expected offline reflex for '$phrase'", plan)
            assertEquals("open_web_app_window", plan!!.toolCalls.single().name)
            assertEquals(expectedPreset, plan.toolCalls.single().arguments.getString("preset"))
        }

        // 6. Remote / multi-clause commands still escalate to Gemini
        assertNull(LocalCommandRouter.match("Clear drawing on my PC"))
        assertNull(LocalCommandRouter.match("Open stopwatch and set a timer for 5 minutes"))
    }

    @Test
    fun meshEndpointBackoffBacksOffExponentiallyAndResetsCleanly() {
        val backoff = MeshEndpointBackoff(initialDelayMs = 10_000L, maxDelayMs = 60_000L)
        val ep = "http://10.0.0.5:8765"

        assertTrue(backoff.shouldAttempt(ep, nowMs = 1_000L))

        // Failure 1 -> 10s
        assertEquals(10_000L, backoff.recordFailure(ep, nowMs = 1_000L))
        assertFalse(backoff.shouldAttempt(ep, nowMs = 5_000L))
        assertTrue(backoff.shouldAttempt(ep, nowMs = 11_000L))

        // Failure 2 -> 20s
        assertEquals(20_000L, backoff.recordFailure(ep, nowMs = 11_000L))
        assertFalse(backoff.shouldAttempt(ep, nowMs = 30_999L))
        assertTrue(backoff.shouldAttempt(ep, nowMs = 31_000L))

        // Failure 3 -> 40s
        assertEquals(40_000L, backoff.recordFailure(ep, nowMs = 31_000L))

        // Failure 4 & 5 -> capped at 60s
        assertEquals(60_000L, backoff.recordFailure(ep, nowMs = 71_000L))
        assertEquals(60_000L, backoff.recordFailure(ep, nowMs = 131_000L))
        assertEquals(5, backoff.failureCount(ep))

        // Success resets immediately
        backoff.recordSuccess(ep)
        assertEquals(0, backoff.failureCount(ep))
        assertTrue(backoff.shouldAttempt(ep, nowMs = 131_001L))

        // ResetAll clears all endpoints
        backoff.recordFailure(ep, nowMs = 200_000L)
        assertFalse(backoff.shouldAttempt(ep, nowMs = 201_000L))
        backoff.resetAll()
        assertTrue(backoff.shouldAttempt(ep, nowMs = 201_000L))
    }

    @Test
    fun sourceWiringAndVersion660Build46AreIntact() {
        assertEquals(1_800L, JarvisVoiceEngine.DEFAULT_STT_COMPLETE_SILENCE_MS)
        assertEquals(2_500L, JarvisVoiceEngine.DEFAULT_STT_MIN_LENGTH_MS)
        assertEquals(2_500L, JarvisPcLinkClient.OUTBOUND_WS_CONNECT_TIMEOUT_MS)

        val gradleSrc = File("build.gradle.kts").readText()
        assertTrue(gradleSrc.contains("\"6.11.0\""))
        assertTrue(gradleSrc.contains("?: 57"))

        val appSrc = File("src/main/java/com/jarvis/assistant/JarvisApplication.kt").readText()
        assertTrue(appSrc.contains("sharedGeminiHttpClient"))
        assertTrue(appSrc.contains("getCachedTelemetrySummary"))
        assertTrue(appSrc.contains("prewarmGeminiConnectionAsync"))
        assertTrue(appSrc.contains("activeUiDomainsProvider"))

        val liveSrc = File("src/main/java/com/jarvis/assistant/voice/GeminiLiveClient.kt").readText()
        assertTrue(liveSrc.contains("preConnectQueue"))
        assertTrue(liveSrc.contains("realtimeInputConfig"))
        assertTrue(liveSrc.contains("END_SENSITIVITY_LOW"))

        val islandSrc = File("src/main/java/com/jarvis/assistant/assist/JarvisHyperIsland.kt").readText()
        assertTrue(islandSrc.contains("refreshCapabilitiesAsync"))
        assertTrue(islandSrc.contains("getCachedCapabilitiesAndRefreshAsync"))

        val setupSrc = File("src/main/java/com/jarvis/assistant/device/DeviceSetupHelper.kt").readText()
        assertTrue(setupSrc.contains("HOME_LAUNCHER_CACHE_TTL_MS"))
        assertTrue(setupSrc.contains("cachedHomeLauncherPackages"))

        val coordSrc = File("src/main/java/com/jarvis/assistant/assist/JarvisTaskCoordinator.kt").readText()
        assertTrue(coordSrc.contains("SentenceChunker(firstClauseEarlyFlush = true)"))
        assertTrue(coordSrc.contains("onWakePrewarm"))
    }

    @Test
    fun v691InAppCameraGuardAndMultiStepAgenticUpgradePreventGalleryCameraHijack() {
        assertTrue(
            com.jarvis.assistant.tools.LookWithCameraTool.shouldSkipCameraForInAppUiRequest(
                question = "Find a picture of a cat",
                foregroundPackage = "com.miui.gallery"
            )
        )
        assertTrue(
            com.jarvis.assistant.tools.LookWithCameraTool.shouldSkipCameraForInAppUiRequest(
                question = "Find a photo of my dog in my gallery",
                foregroundPackage = ""
            )
        )
        assertFalse(
            com.jarvis.assistant.tools.LookWithCameraTool.shouldSkipCameraForInAppUiRequest(
                question = "What breed is this cat?",
                foregroundPackage = "com.miui.gallery"
            )
        )
        assertFalse(
            com.jarvis.assistant.tools.LookWithCameraTool.shouldSkipCameraForInAppUiRequest(
                question = "Look with the rear camera at what I'm holding",
                foregroundPackage = "com.miui.gallery"
            )
        )
        assertFalse(
            com.jarvis.assistant.tools.LookWithCameraTool.shouldSkipCameraForInAppUiRequest(
                question = "Find a picture of a cat",
                foregroundPackage = "com.miui.gallery",
                explicitCameraOnly = true
            )
        )

        assertTrue(
            com.jarvis.assistant.agent.JarvisOrchestrator.shouldUpgradeFlashLiteForAgenticTurn(
                input = "Open my gallery and find a picture of a cat",
                activeDomains = setOf(ToolDomain.SCREEN_PILOT)
            )
        )
        assertTrue(
            com.jarvis.assistant.agent.JarvisOrchestrator.shouldUpgradeFlashLiteForAgenticTurn(
                input = "Do the lesson",
                activeDomains = setOf(ToolDomain.SCREEN_PILOT)
            )
        )
        assertFalse(
            com.jarvis.assistant.agent.JarvisOrchestrator.shouldUpgradeFlashLiteForAgenticTurn(
                input = "What is the weather in Berlin?",
                activeDomains = emptySet()
            )
        )

        val routed = ToolContextRouter.detectDomains("Open my gallery and find a picture of a cat")
        assertTrue(ToolDomain.SCREEN_PILOT in routed)

        // Ensure 180-char schema compaction preserves the Gallery/camera guardrails intact
        val lookSpec = com.jarvis.assistant.tools.LookWithCameraTool(
            context = null,
            settingsProvider = { JarvisSettings() }
        ).spec
        val compactedLook = ToolContextRouter.compactToolSpec(lookSpec)
        assertTrue(
            "Compacted look_with_camera description should retain Gallery/Photos prohibition: ${compactedLook.description}",
            compactedLook.description.contains("NEVER use for Gallery/Photos", ignoreCase = true)
        )
        val locateSpec = com.jarvis.assistant.tools.LocateAndTapTool(
            settingsProvider = { JarvisSettings() }
        ).spec
        val compactedLocate = ToolContextRouter.compactToolSpec(locateSpec)
        assertTrue(
            "Compacted locate_and_tap description should retain look_with_camera prohibition: ${compactedLocate.description}",
            compactedLocate.description.contains("NEVER use look_with_camera", ignoreCase = true)
        )
    }

    @Test
    fun v691GzipPostCompressionAndStreamingTimeoutTiersWorkCleanly() {
        val largePayload = "{\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":\"" + "cat ".repeat(800) + "\"}]}]}"
        val gemUrl = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:streamGenerateContent?alt=sse&key=test"
        val gzReq = GeminiLlmClient.buildJsonPostRequest(gemUrl, largePayload, acceptEventStream = true)
        assertEquals("gzip", gzReq.header("Content-Encoding"))
        assertEquals("text/event-stream", gzReq.header("Accept"))
        val sink = okio.Buffer()
        gzReq.body!!.writeTo(sink)
        val wireBytes = sink.readByteArray()
        assertTrue("Gzip should shrink repetitive 3.2KB JSON substantially (was ${wireBytes.size}B)", wireBytes.size < 400)
        val inflated = java.util.zip.GZIPInputStream(wireBytes.inputStream()).bufferedReader().readText()
        assertEquals(largePayload, inflated)

        // Small payloads or non-Google hosts stay uncompressed
        val smallReq = GeminiLlmClient.buildJsonPostRequest(gemUrl, "{\"hi\":1}")
        assertNull(smallReq.header("Content-Encoding"))
        val thirdPartyReq = GeminiLlmClient.buildJsonPostRequest("https://api.example.com/v1/chat", largePayload)
        assertNull(thirdPartyReq.header("Content-Encoding"))

        // Streaming timeout tiers match model speed classes
        assertEquals(18L, GeminiLlmClient.streamingReadTimeoutSecForModel("gemini-3.5-flash-lite"))
        assertEquals(24L, GeminiLlmClient.streamingReadTimeoutSecForModel("gemini-4-hydrogen"))
        assertEquals(35L, GeminiLlmClient.streamingReadTimeoutSecForModel("gemini-4-neon"))
        assertEquals(35L, GeminiLlmClient.streamingReadTimeoutSecForModel("gemini-4-carbon"))

        // Active-task shortService FGS is wired to keep OEM network priority elevated during piloting
        val manifestSrc = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifestSrc.contains("JarvisActiveTaskService"))
        assertTrue(manifestSrc.contains("shortService"))
    }
}
