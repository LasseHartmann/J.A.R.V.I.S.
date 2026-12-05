package com.jarvis.assistant

import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.AuditLogEntry
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisLanguageDetector
import com.jarvis.assistant.agent.JarvisLanguageMode
import com.jarvis.assistant.agent.JarvisMemory
import com.jarvis.assistant.agent.JarvisOrchestrator
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisProtocol
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.JarvisVoiceProfile
import com.jarvis.assistant.agent.LlmClient
import com.jarvis.assistant.agent.LlmMessage
import com.jarvis.assistant.agent.LlmResponse
import com.jarvis.assistant.agent.LocalCommandRouter
import com.jarvis.assistant.agent.MeshCrypto
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.SpokenLanguage
import com.jarvis.assistant.agent.StreamingLanguageTagFilter
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.agent.ToolCall
import com.jarvis.assistant.agent.ToolResult
import com.jarvis.assistant.assist.AmbientPillStateResolver
import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.tools.DeepThinkSpecialistTool
import com.jarvis.assistant.tools.EndConversationTool
import com.jarvis.assistant.tools.ToolExecutor
import com.jarvis.assistant.tools.ToolSpec
import com.jarvis.assistant.ui.viewmodel.JarvisAboutInfo
import com.jarvis.assistant.voice.GeminiTtsClient
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Release51UpgradeTest {

    @Test
    fun languageTagParsingStrippingAndFragmentedStreamingFilter() {
        val parsedDe = JarvisLanguageDetector.parseLanguageTag("[DE] Erledigt, Sir.")
        assertEquals(SpokenLanguage.GERMAN, parsedDe.language)
        assertEquals("Erledigt, Sir.", parsedDe.text)
        assertEquals("Erledigt, Sir.", JarvisLanguageDetector.stripLanguageTag("[DE] Erledigt, Sir."))

        val parsedEn = JarvisLanguageDetector.parseLanguageTag("  [en] Done, Sir.")
        assertEquals(SpokenLanguage.ENGLISH, parsedEn.language)
        assertEquals("Done, Sir.", parsedEn.text)

        val parsedNone = JarvisLanguageDetector.parseLanguageTag("Good evening, Sir.")
        assertNull(parsedNone.language)
        assertEquals("Good evening, Sir.", parsedNone.text)

        // Fragmented streaming chunks across tag boundary
        val filter = StreamingLanguageTagFilter()
        assertEquals("", filter.push("["))
        assertEquals("", filter.push("DE"))
        assertEquals("", filter.push("] "))
        assertEquals(SpokenLanguage.GERMAN, filter.detectedTag)
        assertEquals("Erledigt, ", filter.push("Erledigt, "))
        assertEquals("Sir.", filter.push("Sir."))
        assertEquals("", filter.flush())
        assertEquals("Erledigt, Sir.", filter.cleanText())

        // Split right after closing bracket, space arrives on next chunk
        val filterSplit = StreamingLanguageTagFilter()
        assertEquals("", filterSplit.push("[DE]"))
        assertEquals(SpokenLanguage.GERMAN, filterSplit.detectedTag)
        assertEquals("Verstanden.", filterSplit.push(" Verstanden."))
        assertEquals("Verstanden.", filterSplit.cleanText())

        // Non-tag bracketed content is preserved cleanly
        val filterBracket = StreamingLanguageTagFilter()
        assertEquals("", filterBracket.push("["))
        assertEquals("[1] First step", filterBracket.push("1] First step"))
        assertNull(filterBracket.detectedTag)
        assertEquals("[1] First step", filterBracket.cleanText())
    }

    @Test
    fun shortGermanPhrasesAndMorphologyWinOverStaleEnglishSttHint() {
        val shortGerman = listOf(
            "Erledigt, Sir.",
            "Verstanden.",
            "Alles klar.",
            "Musik pausiert.",
            "Guten Abend, Sir.",
            "Jawohl, Sir.",
            "Aktiviert.",
            "Deaktiviert.",
            "Gesperrt.",
            "Sofort, Sir.",
            "Gemacht.",
            "Geöffnet.",
            "Gestartet."
        )
        for (phrase in shortGerman) {
            assertEquals(
                "Expected GERMAN over stale en-US hint for '$phrase'",
                SpokenLanguage.GERMAN,
                JarvisLanguageDetector.detect(phrase, sttHintTag = "en-US")
            )
        }

        // German suffix morphology (-ung, -keit, -heit, -chen)
        assertEquals(SpokenLanguage.GERMAN, JarvisLanguageDetector.detect("Verbindung", sttHintTag = "en-US"))
        assertEquals(SpokenLanguage.GERMAN, JarvisLanguageDetector.detect("Sicherheit", sttHintTag = "en-US"))
        assertEquals(SpokenLanguage.GERMAN, JarvisLanguageDetector.detect("Geschwindigkeit", sttHintTag = "en-US"))
        assertEquals(SpokenLanguage.GERMAN, JarvisLanguageDetector.detect("Bisschen", sttHintTag = "en-US"))

        // English exceptions must NOT falsely detect German
        assertEquals(SpokenLanguage.ENGLISH, JarvisLanguageDetector.detect("Open the kitchen light", sttHintTag = "de-DE"))
        assertEquals(SpokenLanguage.ENGLISH, JarvisLanguageDetector.detect("Done, Sir.", sttHintTag = "de-DE"))

        // Truly ambiguous single app name still follows STT hint
        assertEquals(SpokenLanguage.GERMAN, JarvisLanguageDetector.detect("Spotify", sttHintTag = "de-DE"))
        assertEquals(SpokenLanguage.ENGLISH, JarvisLanguageDetector.detect("Spotify", sttHintTag = "en-US"))
    }

    @Test
    fun bilingualPersonaRemovesEnglishBiasAndInstructsLanguageTagAndExpansion() {
        val prompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(languageMode = JarvisLanguageMode.BILINGUAL_EN_DE),
            telemetryContext = "Battery 85%",
            memories = emptyList(),
            replyLanguage = SpokenLanguage.ENGLISH
        )
        assertTrue(prompt.contains("Just A Really Versatile Intelligent System"))
        assertFalse(prompt.contains("Just A Rather Very Intelligent System"))
        assertFalse(prompt.contains("detected for this turn: English"))
        assertTrue(prompt.contains("[DE]"))
        assertTrue(prompt.contains("[EN]"))
        assertTrue(prompt.contains("deep_think_specialist"))
    }

    @Test
    fun flashLiteModelsThinkingLevelsAndMeshGlobalConfigSync() {
        assertEquals("gemini-3.5-flash-lite", GeminiModel.FLASH_LITE_35.apiId)
        assertEquals("Gemini 3.5 Flash-Lite", GeminiModel.FLASH_LITE_35.displayName)
        assertEquals("gemini-3.1-flash-lite", GeminiModel.FLASH_LITE_31.apiId)
        assertEquals(GeminiModel.FLASH_LITE_35, GeminiModel.fromApiId("gemini-3.5-flash-lite"))
        assertEquals(GeminiModel.FLASH_LITE_31, GeminiModel.fromApiId("gemini-3.1-flash-lite"))
        assertEquals(GeminiModel.NEON, GeminiModel.fromApiId("gemini-4-neon"))

        assertEquals("MINIMAL", ThinkingLevel.MINIMAL.apiValue)
        assertEquals("LOW", ThinkingLevel.LOW.apiValue)
        assertEquals("MEDIUM", ThinkingLevel.MEDIUM.apiValue)
        assertEquals(ThinkingLevel.MINIMAL, ThinkingLevel.fromStored("minimal"))
        assertEquals(ThinkingLevel.MEDIUM, ThinkingLevel.fromStored("MEDIUM"))

        // Verify default thinkingConfig per model tier + MINIMAL -> LOW clamping on Gemini 4 models
        val flashLiteClient = GeminiLlmClient(apiKey = "k", model = GeminiModel.FLASH_LITE_35.apiId)
        val flashLiteBody = flashLiteClient.buildRequestBody("sys", listOf(LlmMessage.User("Hi")), emptyList())
        assertEquals(
            "MINIMAL",
            flashLiteBody.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel")
        )

        val hydrogenDefaultClient = GeminiLlmClient(apiKey = "k", model = GeminiModel.HYDROGEN.apiId)
        val hydrogenDefaultBody = hydrogenDefaultClient.buildRequestBody("sys", listOf(LlmMessage.User("Hi")), emptyList())
        assertEquals(
            "LOW",
            hydrogenDefaultBody.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel")
        )

        val hydrogenMinimalClamped = GeminiLlmClient(
            apiKey = "k",
            model = GeminiModel.HYDROGEN.apiId,
            thinkingLevel = ThinkingLevel.MINIMAL.apiValue
        )
        val hydrogenMinimalBody = hydrogenMinimalClamped.buildRequestBody("sys", listOf(LlmMessage.User("Hi")), emptyList())
        assertEquals(
            "LOW",
            hydrogenMinimalBody.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel")
        )

        val neonClient = GeminiLlmClient(apiKey = "k", model = GeminiModel.NEON.apiId)
        val neonBody = neonClient.buildRequestBody("sys", listOf(LlmMessage.User("Analyze")), emptyList())
        assertEquals(
            "MEDIUM",
            neonBody.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel")
        )

        // Explicit thinkingLevel override
        val lowClient = GeminiLlmClient(apiKey = "k", model = GeminiModel.FLASH_LITE_35.apiId, thinkingLevel = "LOW")
        val lowBody = lowClient.buildRequestBody("sys", listOf(LlmMessage.User("Hi")), emptyList())
        assertEquals(
            "LOW",
            lowBody.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel")
        )

        // Deep think request body includes MEDIUM thinking and optional JPEG inlineData
        val deepBody = neonClient.buildDeepThinkRequestBody(
            task = "Debug this crash",
            imagesJpeg = listOf("Phone screenshot" to byteArrayOf(1, 2, 3, 4)),
            systemInstruction = "Deep specialist"
        )
        assertEquals(
            "MEDIUM",
            deepBody.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel")
        )
        val deepParts = deepBody.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertTrue(deepParts.length() >= 3)
        assertEquals("image/jpeg", deepParts.getJSONObject(1).getJSONObject("inlineData").getString("mimeType"))

        // Settings defaults & encrypted mesh_global_config round-trip
        val defaults = JarvisSettings()
        assertEquals("MINIMAL", defaults.thinkingLevel)
        assertTrue(defaults.autoEscalateStrongModel)
        assertEquals("gemini-4-neon", defaults.strongModel)
        assertFalse(defaults.liveClipboardAutoSync)
        assertFalse(defaults.showOverlayCaptions)

        val secret = MeshCrypto.generateMeshSecret()
        val src = defaults.copy(
            geminiModel = GeminiModel.FLASH_LITE_35.apiId,
            thinkingLevel = ThinkingLevel.LOW.apiValue,
            autoEscalateStrongModel = false,
            strongModel = GeminiModel.CARBON.apiId,
            meshSecret = secret
        )
        assertTrue(MeshCrypto.hasGlobalConfigDifference(defaults, src))
        val enc = MeshCrypto.encryptGlobalConfig(src, updatedAtMs = 1_770_000_000_000L)
        assertNotNull(enc)
        val dec = MeshCrypto.decryptAesGcm(secret, enc!!.iv, enc.ciphertext)
        assertNotNull(dec)
        val applied = MeshCrypto.applyGlobalConfigPlaintext(defaults.copy(meshSecret = secret), dec!!, enc.updatedAtMs)
        assertEquals(GeminiModel.FLASH_LITE_35.apiId, applied.geminiModel)
        assertEquals("LOW", applied.thinkingLevel)
        assertFalse(applied.autoEscalateStrongModel)
        assertEquals(GeminiModel.CARBON.apiId, applied.strongModel)
    }

    @Test
    fun deepThinkSpecialistSpecAndRegistrationVerified() {
        val tool = DeepThinkSpecialistTool(context = null, settingsProvider = { JarvisSettings() })
        val spec = tool.spec
        assertEquals("deep_think_specialist", spec.name)
        assertEquals(RiskLevel.SAFE, spec.defaultRisk)
        assertEquals(listOf("task", "include_screen", "include_camera", "complexity"), spec.params.map { it.name })
        assertTrue(spec.params[0].required)
        assertFalse(spec.params[1].required)
        assertFalse(spec.params[2].required)
        assertFalse(spec.params[3].required)
        assertEquals("Deep thinking", AmbientPillStateResolver.humanizeActionLabel("deep_think_specialist"))

        // Confirm ToolRegistry registers DeepThinkSpecialistTool
        val registryFile = File("src/main/java/com/jarvis/assistant/tools/ToolRegistry.kt")
        assertTrue(registryFile.exists())
        assertTrue(registryFile.readText().contains("DeepThinkSpecialistTool("))
    }

    @Test
    fun orchestratorStripsStreamingLanguageTagAndAutoEscalatesComplexPrompts() = runTest {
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

        val capturedSettings = mutableListOf<JarvisSettings>()
        val streamedDeltas = mutableListOf<String>()
        val streamedLangs = mutableListOf<SpokenLanguage>()

        val streamingLlm = object : LlmClient {
            override suspend fun complete(systemPrompt: String, messages: List<LlmMessage>, tools: List<ToolSpec>): LlmResponse =
                LlmResponse("[DE] Erledigt, Sir.")

            override suspend fun completeStreaming(
                systemPrompt: String,
                messages: List<LlmMessage>,
                tools: List<ToolSpec>,
                onTextDelta: (String) -> Unit
            ): LlmResponse {
                listOf("[", "DE", "] ", "Erledigt, ", "Sir.").forEach(onTextDelta)
                return LlmResponse("[DE] Erledigt, Sir.")
            }
        }

        val baseSettings = JarvisSettings(
            provider = AiProvider.GEMINI,
            geminiApiKey = "test-key",
            geminiModel = GeminiModel.FLASH_LITE_35.apiId,
            thinkingLevel = ThinkingLevel.MINIMAL.apiValue,
            autoEscalateStrongModel = true,
            strongModel = GeminiModel.NEON.apiId,
            localReflexFirst = false
        )

        val orchestrator = JarvisOrchestrator(
            toolExecutor = executor,
            store = store,
            settingsProvider = { baseSettings },
            telemetrySummaryProvider = { "Battery 90%" },
            llmClientFactory = { s ->
                capturedSettings.add(s)
                streamingLlm
            },
            foregroundPackageProvider = { "com.jarvis.assistant" },
            lastScreenNodesProvider = { emptyList() }
        )

        // 1. Simple prompt stays on Flash-Lite MINIMAL, strips [DE] from stream + final reply, and locks GERMAN!
        val simpleOutcome = orchestrator.processUserInput(
            rawInput = "Sag mir hallo",
            recentHistory = emptyList(),
            detectedLanguageHint = "en-US"
        ) { acc, delta, lang ->
            assertFalse("Streamed caption must never contain [DE]: $acc", acc.contains("[DE]"))
            streamedDeltas.add(delta)
            streamedLangs.add(lang)
        }
        assertEquals("Erledigt, Sir.", simpleOutcome.reply)
        assertEquals(SpokenLanguage.GERMAN, simpleOutcome.replyLanguage)
        assertEquals("Erledigt, Sir.", streamedDeltas.joinToString(""))
        assertTrue(streamedLangs.all { it == SpokenLanguage.GERMAN })
        assertEquals(GeminiModel.FLASH_LITE_35.apiId, capturedSettings.last().geminiModel)
        assertEquals("MINIMAL", capturedSettings.last().thinkingLevel)

        // 2. Complex debugging/planning prompt auto-escalates to Gemini 4 Neon (MEDIUM)!
        assertTrue(JarvisOrchestrator.shouldAutoEscalate("Debugge diese Kotlin Fehlermeldung Schritt für Schritt", baseSettings))
        assertTrue(JarvisOrchestrator.shouldAutoEscalate("Compare and contrast microservices architecture trade-offs", baseSettings))
        assertFalse(JarvisOrchestrator.shouldAutoEscalate("What is the weather?", baseSettings))
        assertFalse(JarvisOrchestrator.shouldAutoEscalate("Debug this Kotlin script", baseSettings.copy(autoEscalateStrongModel = false)))

        orchestrator.processUserInput(
            rawInput = "Debug this Kotlin coroutine exception step by step",
            recentHistory = emptyList()
        )
        assertEquals(GeminiModel.NEON.apiId, capturedSettings.last().geminiModel)
        assertEquals("MEDIUM", capturedSettings.last().thinkingLevel)
    }

    @Test
    fun expandedGermanAndEnglishTier0ReflexesRunFastInSpokenLanguage() {
        val startNs = System.nanoTime()

        // Volume DE
        val louder = LocalCommandRouter.match("Lauter")!!
        assertEquals("set_volume", louder.toolCalls.first().name)
        assertEquals(20, louder.toolCalls.first().arguments.getInt("delta"))
        assertEquals("Lautstärke erhöht, Sir.", louder.composeReply(listOf(ToolResult("1", "set_volume", true, "ok")), "Sir"))

        val quieter = LocalCommandRouter.match("Leiser")!!
        assertEquals(-20, quieter.toolCalls.first().arguments.getInt("delta"))
        assertEquals("Lautstärke verringert, Sir.", quieter.composeReply(listOf(ToolResult("1", "set_volume", true, "ok")), "Sir"))

        val mute = LocalCommandRouter.match("Stumm")!!
        assertEquals("set_ringer_mode", mute.toolCalls.first().name)
        assertEquals("Klingelton stummgeschaltet, Sir.", mute.composeReply(listOf(ToolResult("1", "set_ringer_mode", true, "ok")), "Sir"))

        val volPct = LocalCommandRouter.match("Lautstärke 40 Prozent")!!
        assertEquals(40, volPct.toolCalls.first().arguments.getInt("percent"))
        assertEquals("Lautstärke auf 40 Prozent eingestellt, Sir.", volPct.composeReply(listOf(ToolResult("1", "set_volume", true, "ok")), "Sir"))

        // Media DE
        val pause = LocalCommandRouter.match("Musik pausieren")!!
        assertEquals("pause", pause.toolCalls.first().arguments.getString("action"))
        assertEquals("Wiedergabe pausiert, Sir.", pause.composeReply(listOf(ToolResult("1", "media_control", true, "ok")), "Sir"))

        val next = LocalCommandRouter.match("Weiter")!!
        assertEquals("next", next.toolCalls.first().arguments.getString("action"))
        assertEquals("Nächster Titel, Sir.", next.composeReply(listOf(ToolResult("1", "media_control", true, "ok")), "Sir"))

        val prev = LocalCommandRouter.match("Vorheriges")!!
        assertEquals("previous", prev.toolCalls.first().arguments.getString("action"))
        assertEquals("Vorheriger Titel, Sir.", prev.composeReply(listOf(ToolResult("1", "media_control", true, "ok")), "Sir"))

        // Flashlight DE
        val torchOn = LocalCommandRouter.match("Taschenlampe an")!!
        assertTrue(torchOn.toolCalls.first().arguments.getBoolean("enabled"))
        assertEquals("Taschenlampe eingeschaltet, Sir.", torchOn.composeReply(listOf(ToolResult("1", "set_flashlight", true, "ok")), "Sir"))

        val torchOff = LocalCommandRouter.match("Taschenlampe aus")!!
        assertFalse(torchOff.toolCalls.first().arguments.getBoolean("enabled"))
        assertEquals("Taschenlampe ausgeschaltet, Sir.", torchOff.composeReply(listOf(ToolResult("1", "set_flashlight", true, "ok")), "Sir"))

        // Instant zero-tool Time & Date (DE + EN)
        val timeDe = LocalCommandRouter.match("Wie spät ist es?")!!
        assertTrue(timeDe.toolCalls.isEmpty())
        val timeDeReply = timeDe.composeReply(emptyList(), "Sir")
        assertTrue("Expected German time reply, got: $timeDeReply", timeDeReply.startsWith("Es ist ") && timeDeReply.contains("Uhr, Sir."))

        val timeEn = LocalCommandRouter.match("What time is it?")!!
        assertTrue(timeEn.toolCalls.isEmpty())
        val timeEnReply = timeEn.composeReply(emptyList(), "Sir")
        assertTrue("Expected English time reply, got: $timeEnReply", timeEnReply.startsWith("It is ") && timeEnReply.endsWith(", Sir."))

        // Battery & Lock Screen DE
        val battDe = LocalCommandRouter.match("Akkustand")!!
        assertEquals("get_device_diagnostics", battDe.toolCalls.first().name)
        assertTrue(battDe.composeReply(listOf(ToolResult("1", "get_device_diagnostics", true, "Battery 80%")), "Sir").startsWith("Systemdiagnose"))

        val lockDe = LocalCommandRouter.match("Bildschirm sperren")!!
        assertEquals("lock_screen", lockDe.toolCalls.first().arguments.getString("action"))
        assertEquals("Bildschirm gesperrt, Sir.", lockDe.composeReply(listOf(ToolResult("1", "global_action", true, "ok")), "Sir"))

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("Tier 0 reflexes took too long: ${elapsedMs}ms", elapsedMs < 200L)
    }

    @Test
    fun germanGemini38TtsStylingAndAboutSemverCheck() {
        val tts = GeminiTtsClient()
        val payloadDe = tts.buildTtsPayload(
            model = "gemini-3.8-flash-lite-tts",
            cleanText = "YouTube und Spotify sind bereit, Sir.",
            voiceName = "Charon",
            language = SpokenLanguage.GERMAN
        )
        val part = payloadDe.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0)
        assertEquals("YouTube und Spotify sind bereit, Sir.", part.getString("text"))
        val style = part.getJSONObject("speechMetadata").getString("style")
        assertTrue(style.contains("Hochdeutsch"))
        assertTrue(style.contains("YouTube"))
        assertTrue(style.contains("Spotify"))
        assertTrue(style.contains("WhatsApp"))
        assertTrue(style.contains("iPad"))

        assertEquals("Just A Really Versatile Intelligent System", JarvisAboutInfo.APP_ACRONYM)
        assertEquals("https://github.com/LasseHartmann/J.A.R.V.I.S.", JarvisAboutInfo.GITHUB_REPO_URL)
        assertEquals("https://api.github.com/repos/LasseHartmann/J.A.R.V.I.S./releases/latest", JarvisAboutInfo.GITHUB_LATEST_RELEASE_API)

        assertTrue(JarvisAboutInfo.isNewerSemver("v5.2.0", "5.1.0"))
        assertTrue(JarvisAboutInfo.isNewerSemver("5.1.1", "5.1.0"))
        assertFalse(JarvisAboutInfo.isNewerSemver("v5.1.0", "5.1.0"))
        assertFalse(JarvisAboutInfo.isNewerSemver("v5.0.0", "5.1.0"))
    }

    @Test
    fun v531EndConversationToolAndSixUnifiedBilingualVoicesVerified() = runTest {
        // 1. EndConversationTool spec, execution, registration & persona doctrine
        val endTool = EndConversationTool()
        assertEquals("end_conversation", endTool.spec.name)
        assertEquals(RiskLevel.SAFE, endTool.spec.defaultRisk)
        assertEquals(listOf("farewell_reason"), endTool.spec.params.map { it.name })
        assertFalse(endTool.spec.params.first().required)
        val out = endTool.execute(org.json.JSONObject().put("farewell_reason", "user_thanks"))
        assertTrue(out.success)
        assertEquals("Conversation marked to end cleanly after your brief sign-off.", out.message)
        assertEquals("Standing by", AmbientPillStateResolver.humanizeActionLabel("end_conversation"))

        val registryFile = File("src/main/java/com/jarvis/assistant/tools/ToolRegistry.kt")
        assertTrue(registryFile.exists())
        assertTrue(registryFile.readText().contains("EndConversationTool()"))

        val prompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(),
            telemetryContext = "Battery 90%",
            memories = emptyList()
        )
        assertTrue(prompt.contains("end_conversation"))

        // 2. All 6 unified Gemini neural voices
        assertEquals(
            listOf("Charon", "Fenrir", "Orus", "Puck", "Alnilam", "Enceladus"),
            JarvisVoiceProfile.entries.map { it.geminiVoiceName }
        )
        assertEquals(JarvisVoiceProfile.FENRIR, JarvisVoiceProfile.fromStored("Fenrir"))
        assertEquals(JarvisVoiceProfile.ALNILAM, JarvisVoiceProfile.fromStored("ALNILAM"))
        assertEquals(JarvisVoiceProfile.PUCK, JarvisVoiceProfile.fromStored("puck"))
        assertEquals(JarvisVoiceProfile.CHARON, JarvisVoiceProfile.fromStored("unknown_voice"))

        // 3. Independent EN/DE voice resolution & distinct bilingual routing flag
        val defaults = JarvisSettings()
        assertEquals(JarvisVoiceProfile.CHARON, defaults.voiceProfileEn)
        assertEquals(JarvisVoiceProfile.CHARON, defaults.voiceProfileDe)
        assertFalse(defaults.hasDistinctBilingualVoices())
        assertFalse(defaults.liveClipboardAutoSync)
        assertFalse(defaults.showOverlayCaptions)

        val bilingualDistinct = defaults.copy(
            languageMode = JarvisLanguageMode.BILINGUAL_EN_DE,
            voiceProfileEn = JarvisVoiceProfile.CHARON,
            voiceProfileDe = JarvisVoiceProfile.FENRIR
        )
        assertTrue(bilingualDistinct.hasDistinctBilingualVoices())
        assertEquals(JarvisVoiceProfile.CHARON, bilingualDistinct.resolveVoiceForLanguage(SpokenLanguage.ENGLISH))
        assertEquals(JarvisVoiceProfile.FENRIR, bilingualDistinct.resolveVoiceForLanguage(SpokenLanguage.GERMAN))

        val bilingualMatching = bilingualDistinct.copy(voiceProfileDe = JarvisVoiceProfile.CHARON)
        assertFalse(bilingualMatching.hasDistinctBilingualVoices())

        val germanOnly = bilingualDistinct.copy(languageMode = JarvisLanguageMode.GERMAN_ONLY)
        assertFalse(germanOnly.hasDistinctBilingualVoices())
        assertEquals(JarvisVoiceProfile.FENRIR, germanOnly.resolveVoiceForLanguage(SpokenLanguage.GERMAN))

        val englishOnly = bilingualDistinct.copy(languageMode = JarvisLanguageMode.ENGLISH_ONLY)
        assertFalse(englishOnly.hasDistinctBilingualVoices())
        assertEquals(JarvisVoiceProfile.CHARON, englishOnly.resolveVoiceForLanguage(SpokenLanguage.ENGLISH))
    }
}
