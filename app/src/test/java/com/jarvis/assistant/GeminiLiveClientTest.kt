package com.jarvis.assistant

import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.JarvisLanguageMode
import com.jarvis.assistant.agent.JarvisMemory
import com.jarvis.assistant.agent.JarvisOrchestrator
import com.jarvis.assistant.agent.JarvisPersona
import com.jarvis.assistant.agent.JarvisProtocol
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.LiveVoiceModel
import com.jarvis.assistant.agent.LlmClient
import com.jarvis.assistant.agent.LlmMessage
import com.jarvis.assistant.agent.LlmResponse
import com.jarvis.assistant.agent.MeshCrypto
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.SpokenLanguage
import com.jarvis.assistant.agent.ToolCall
import com.jarvis.assistant.agent.ToolResult
import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.tools.ToolExecutor
import com.jarvis.assistant.tools.ToolParam
import com.jarvis.assistant.tools.ToolSpec
import com.jarvis.assistant.voice.GeminiLiveClient
import com.jarvis.assistant.voice.GeminiTtsClient
import com.jarvis.assistant.voice.LiveServerEvent
import com.jarvis.assistant.voice.LiveSessionConfig
import com.jarvis.assistant.voice.StarkVoiceDsp
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class GeminiLiveClientTest {

    @Test
    fun buildSetupPayloadConformsToBidiGenerateContentCuratesToolsAndOmitsTextTags() {
        val livePrompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(languageMode = JarvisLanguageMode.BILINGUAL_EN_DE),
            telemetryContext = "Battery 88%",
            memories = emptyList(),
            forLiveAudio = true
        )
        // Live audio prompt MUST NOT leak [DE]/[EN] text prefix tags
        assertFalse(livePrompt.contains("[DE]"))
        assertFalse(livePrompt.contains("[EN]"))
        assertTrue(livePrompt.contains("Live Speech Mode"))
        assertTrue(livePrompt.contains("Just A Really Versatile Intelligent System"))

        // Construct 61 tools (including screen pilot tools, end_conversation & deep_think_specialist at the very end) to verify curation <= MAX_LIVE_TOOLS
        val manyTools = (1..60).map { i ->
            ToolSpec(
                name = when (i) {
                    1 -> "set_volume"
                    2 -> "mesh_device_action"
                    3 -> "locate_and_tap"
                    4 -> "read_screen"
                    5 -> "tap_element"
                    6 -> "type_text"
                    7 -> "scroll_screen"
                    8 -> "global_action"
                    9 -> "end_conversation"
                    else -> "extra_tool_$i"
                },
                description = "Tool $i",
                params = listOf(ToolParam("arg", "string", "Arg", required = true)),
                defaultRisk = RiskLevel.SAFE
            )
        } + ToolSpec(
            name = "deep_think_specialist",
            description = "Deep specialist on Gemini 4 Neon",
            params = listOf(
                ToolParam("task", "string", "Task", required = true),
                ToolParam("include_screen", "boolean", "Screen", required = false)
            ),
            defaultRisk = RiskLevel.SAFE
        )

        val payload = GeminiLiveClient.buildSetupPayload(
            model = "gemini-4-live",
            systemPrompt = livePrompt,
            voiceName = "Charon",
            tools = manyTools
        )

        assertTrue(payload.has("setup"))
        val setup = payload.getJSONObject("setup")
        assertEquals("models/gemini-4-live", setup.getString("model"))

        val genCfg = setup.getJSONObject("generationConfig")
        val modalities = genCfg.getJSONArray("responseModalities")
        assertEquals(1, modalities.length())
        assertEquals("AUDIO", modalities.getString(0))
        assertEquals(
            "Charon",
            genCfg.getJSONObject("speechConfig")
                .getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName")
        )

        val sysText = setup.getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        assertFalse(sysText.contains("[DE]"))
        assertFalse(sysText.contains("[EN]"))

        val decls = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertTrue("Curated live tools must be <= ${GeminiLiveClient.MAX_LIVE_TOOLS}, got ${decls.length()}", decls.length() <= GeminiLiveClient.MAX_LIVE_TOOLS)
        assertEquals(GeminiLiveClient.MAX_LIVE_TOOLS, decls.length())

        val names = (0 until decls.length()).map { decls.getJSONObject(it).getString("name") }
        assertTrue("deep_think_specialist must always be prioritized", "deep_think_specialist" in names)
        assertEquals("deep_think_specialist", names.first())
        for (req in listOf("end_conversation", "locate_and_tap", "read_screen", "tap_element", "type_text", "scroll_screen", "global_action", "set_volume", "mesh_device_action")) {
            assertTrue("$req must be curated for Gemini Live", req in names)
        }

        // Verify box_2d visual grounding parser on LocateAndTapTool
        val box = com.jarvis.assistant.tools.LocateAndTapTool.parseVisualBox(
            """{"found": true, "box_2d": [200, 300, 400, 700], "label": "Search bar", "is_sensitive": false}"""
        )
        assertNotNull(box)
        assertEquals(0.50f, box!!.xNorm01, 0.001f)
        assertEquals(0.30f, box.yNorm01, 0.001f)

        // Verify UPPERCASE Gemini parameter schema types
        val deepDecl = decls.getJSONObject(0)
        assertEquals("OBJECT", deepDecl.getJSONObject("parameters").getString("type"))
        assertEquals(
            "BOOLEAN",
            deepDecl.getJSONObject("parameters").getJSONObject("properties").getJSONObject("include_screen").getString("type")
        )
    }

    @Test
    fun buildRealtimeAudioChunkAndToolResponseMatchWireSpec() {
        val samplePcm = byteArrayOf(0x01, 0x02, 0x7F, -128, 0x10, 0x20)
        val audioFrame = GeminiLiveClient.buildRealtimeAudioChunk(samplePcm, sampleRateHz = 16_000)
        val chunk = audioFrame.getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", chunk.getString("mimeType"))
        assertArrayEquals(samplePcm, Base64.getDecoder().decode(chunk.getString("data")))

        val endFrame = GeminiLiveClient.buildAudioStreamEnd()
        assertTrue(endFrame.getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))

        val toolResp = GeminiLiveClient.buildToolResponse(
            listOf(
                ToolResult("call_42", "deep_think_specialist", true, "Analysis complete."),
                ToolResult("call_43", "set_volume", false, "Denied by user.")
            )
        )
        val fnResps = toolResp.getJSONObject("toolResponse").getJSONArray("functionResponses")
        assertEquals(2, fnResps.length())
        assertEquals("call_42", fnResps.getJSONObject(0).getString("id"))
        assertEquals("deep_think_specialist", fnResps.getJSONObject(0).getString("name"))
        assertEquals("Analysis complete.", fnResps.getJSONObject(0).getJSONObject("response").getString("result"))
        assertTrue(fnResps.getJSONObject(0).getJSONObject("response").getBoolean("success"))
        assertEquals("call_43", fnResps.getJSONObject(1).getString("id"))
        assertFalse(fnResps.getJSONObject(1).getJSONObject("response").getBoolean("success"))
    }

    @Test
    fun parseServerMessageHandlesAllBidiEventsAndDspProcessing() {
        // 1. setupComplete
        val setupEvents = GeminiLiveClient.parseServerMessage("""{"setupComplete":{}}""")
        assertEquals(listOf(LiveServerEvent.SetupComplete), setupEvents)

        // 2. inlineData 24 kHz PCM + StarkVoiceDsp
        val pcmSamples = shortArrayOf(0, 1200, -1200, 3400, -3400, 800)
        val rawBytes = ByteArray(pcmSamples.size * 2)
        for (i in pcmSamples.indices) {
            rawBytes[i * 2] = (pcmSamples[i].toInt() and 0xFF).toByte()
            rawBytes[i * 2 + 1] = ((pcmSamples[i].toInt() shr 8) and 0xFF).toByte()
        }
        val b64Audio = Base64.getEncoder().encodeToString(rawBytes)
        val audioJson = """
            {
              "serverContent": {
                "modelTurn": {
                  "parts": [
                    { "inlineData": { "mimeType": "audio/pcm;rate=24000", "data": "$b64Audio" } }
                  ]
                },
                "outputTranscription": { "text": "All systems nominal, Sir." }
              }
            }
        """.trimIndent()
        val audioEvents = GeminiLiveClient.parseServerMessage(audioJson)
        val outTranscript = audioEvents.filterIsInstance<LiveServerEvent.OutputTranscript>().single()
        assertEquals("All systems nominal, Sir.", outTranscript.text)
        val audioChunk = audioEvents.filterIsInstance<LiveServerEvent.AudioChunk>().single()
        assertEquals(24_000, audioChunk.sampleRateHz)
        assertArrayEquals(rawBytes, audioChunk.pcm16Bytes)

        val dsp = StarkVoiceDsp.StreamingProcessor(audioChunk.sampleRateHz)
        val processed = dsp.processChunk(StarkVoiceDsp.pcmBytesToShortsLittleEndian(audioChunk.pcm16Bytes))
        assertEquals(pcmSamples.size, processed.size)

        // 3. toolCall
        val toolJson = """
            {
              "toolCall": {
                "functionCalls": [
                  { "id": "fc_99", "name": "deep_think_specialist", "args": { "task": "Debug crash", "include_screen": true } }
                ]
              }
            }
        """.trimIndent()
        val toolEvents = GeminiLiveClient.parseServerMessage(toolJson)
        val tcEvent = toolEvents.filterIsInstance<LiveServerEvent.ToolCalls>().single()
        assertEquals(1, tcEvent.calls.size)
        assertEquals("fc_99", tcEvent.calls[0].id)
        assertEquals("deep_think_specialist", tcEvent.calls[0].name)
        assertEquals("Debug crash", tcEvent.calls[0].arguments.getString("task"))
        assertTrue(tcEvent.calls[0].arguments.getBoolean("include_screen"))

        // 4. interrupted (barge-in) + inputTranscription + turnComplete
        val controlEvents = GeminiLiveClient.parseServerMessage(
            """{"serverContent":{"interrupted":true,"inputTranscription":{"text":"Stopp"},"turnComplete":true}}"""
        )
        assertTrue(controlEvents.any { it is LiveServerEvent.Interrupted })
        assertTrue(controlEvents.any { it is LiveServerEvent.TurnComplete })
        assertEquals("Stopp", controlEvents.filterIsInstance<LiveServerEvent.InputTranscript>().single().text)
    }

    @Test
    fun modelCascadeFallbackAudioWavAndTier1BZeroRepeatRecovery() = runTest {
        val client = GeminiLiveClient()
        assertEquals(
            listOf(
                "gemini-4-live",
                "gemini-3.8-live",
                "gemini-2.5-flash-native-audio-preview-12-2025",
                "gemini-2.5-flash-native-audio-preview-09-2025"
            ),
            client.resolveModelOrder("gemini-4-live")
        )
        assertEquals(
            "gemini-3.8-live",
            client.resolveModelOrder("gemini-3.8-live").first()
        )
        assertTrue(
            GeminiLiveClient.buildWebSocketUrl("test_key_123")
                .startsWith("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=test_key_123")
        )

        // Blank API key cleanly triggers fallback instead of crashing
        val fallbackRes = client.runVoiceSession(
            config = LiveSessionConfig(apiKey = "", systemPrompt = "sys", tools = emptyList()),
            onExecuteTool = { c -> ToolResult(c.id, c.name, true, "ok") to com.jarvis.assistant.agent.ToolExecutionTrace(c.name, "{}", true, "ok", RiskLevel.SAFE, 1L) }
        )
        assertFalse(fallbackRes.handledByLive)
        assertNotNull(fallbackRes.fallbackReason)

        // WAV encoding round-trips cleanly & attaches as inlineData audio/wav on Tier 1B GeminiLlmClient
        val pcm16 = ByteArray(320) { (it % 120).toByte() }
        val wav = GeminiLiveClient.encodePcm16Wav(pcm16, sampleRateHz = 16_000)
        val decodedWav = StarkVoiceDsp.decodeWavFile(wav)
        assertNotNull(decodedWav)
        assertEquals(16_000, decodedWav!!.sampleRateHz)
        assertEquals(160, decodedWav.samples.size)

        val geminiRest = GeminiLlmClient(apiKey = "k", model = "gemini-3.5-flash-lite")
        val restBody = geminiRest.buildRequestBody(
            systemPrompt = "sys",
            messages = listOf(LlmMessage.User("Respond in spoken language", audioWav = wav)),
            tools = emptyList()
        )
        val userParts = restBody.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertEquals("audio/wav", userParts.getJSONObject(0).getJSONObject("inlineData").getString("mimeType"))

        // Tier 1B processAudioInput strips audioWav after step 1 without English amnesia & locks GERMAN via [DE]
        val seenMessagesPerStep = mutableListOf<List<LlmMessage>>()
        var turn = 0
        val fakeLlm = object : LlmClient {
            override suspend fun complete(systemPrompt: String, messages: List<LlmMessage>, tools: List<ToolSpec>): LlmResponse {
                seenMessagesPerStep.add(messages.toList())
                turn++
                return if (turn == 1) {
                    LlmResponse("", listOf(ToolCall("t1", "set_flashlight", JSONObject().put("enabled", true))))
                } else {
                    LlmResponse("[DE] Taschenlampe eingeschaltet, Sir.")
                }
            }
        }
        val store = object : JarvisStore {
            override fun getMemoriesSnapshot(): List<JarvisMemory> = emptyList()
            override fun upsertMemory(key: String, content: String, category: String) = Unit
            override fun deleteMemoryByKey(key: String): Boolean = false
            override fun getProtocolsSnapshot(): List<JarvisProtocol> = emptyList()
            override fun logAudit(toolName: String, argumentsJson: String, riskLevel: RiskLevel, approved: Boolean, success: Boolean, summary: String) = Unit
        }
        val executor = object : ToolExecutor {
            override fun allSpecs(): List<ToolSpec> = listOf(ToolSpec("set_flashlight", "Torch", defaultRisk = RiskLevel.SAFE))
            override fun findSpec(name: String): ToolSpec? = allSpecs().firstOrNull { it.name == name }
            override suspend fun execute(call: ToolCall): ToolResult = ToolResult(call.id, call.name, true, "Flashlight ON")
        }
        val orchestrator = JarvisOrchestrator(
            toolExecutor = executor,
            store = store,
            settingsProvider = { JarvisSettings(provider = AiProvider.GEMINI, geminiApiKey = "k") },
            telemetrySummaryProvider = { "Battery 90%" },
            llmClientFactory = { fakeLlm },
            foregroundPackageProvider = { "com.jarvis.assistant" },
            lastScreenNodesProvider = { emptyList() }
        )

        val outcome = orchestrator.processAudioInput(wav, emptyList())
        assertEquals("Taschenlampe eingeschaltet, Sir.", outcome.reply)
        assertEquals(SpokenLanguage.GERMAN, outcome.replyLanguage)
        assertEquals(2, seenMessagesPerStep.size)
        val step1User = seenMessagesPerStep[0].first() as LlmMessage.User
        val step2User = seenMessagesPerStep[1].first() as LlmMessage.User
        assertNotNull(step1User.audioWav)
        assertEquals(null, step2User.audioWav)
        assertTrue(step2User.content.contains("EXACT same language"))
    }

    @Test
    fun liveVoiceSettingsDefaultsAndMeshGlobalConfigSync() {
        val defaults = JarvisSettings()
        assertTrue(defaults.liveVoiceModeEnabled)
        assertEquals("gemini-4-live", defaults.liveVoiceModel)
        assertFalse(defaults.liveClipboardAutoSync)
        assertFalse(defaults.showOverlayCaptions)
        assertEquals(LiveVoiceModel.GEMINI_4_LIVE, LiveVoiceModel.fromApiId("gemini-4-live"))
        assertEquals(LiveVoiceModel.GEMINI_38_LIVE, LiveVoiceModel.fromApiId("gemini-3.8-live"))

        val secret = MeshCrypto.generateMeshSecret()
        val updated = defaults.copy(
            liveVoiceModeEnabled = false,
            liveVoiceModel = LiveVoiceModel.GEMINI_38_LIVE.apiId,
            meshSecret = secret
        )
        assertTrue(MeshCrypto.hasGlobalConfigDifference(defaults, updated))

        val enc = MeshCrypto.encryptGlobalConfig(updated, updatedAtMs = 1_780_000_000_000L)
        assertNotNull(enc)
        val dec = MeshCrypto.decryptAesGcm(secret, enc!!.iv, enc.ciphertext)
        assertNotNull(dec)
        assertFalse(dec!!.getBoolean("live_voice_mode_enabled"))
        assertEquals("gemini-3.8-live", dec.getString("live_voice_model"))

        val applied = MeshCrypto.applyGlobalConfigPlaintext(defaults.copy(meshSecret = secret), dec, enc.updatedAtMs)
        assertFalse(applied.liveVoiceModeEnabled)
        assertEquals("gemini-3.8-live", applied.liveVoiceModel)
    }

    @Test
    fun selectLiveToolsIncludesEndConversationAndV53MeshToolsWithin40Cap() {
        assertEquals(53, GeminiLiveClient.MAX_LIVE_TOOLS)
        val specs = listOf(
            ToolSpec("mesh_remote_tool", "Remote RPC"),
            ToolSpec("mesh_list_remote_tools", "List remote tools"),
            ToolSpec("mesh_remote_session", "Remote control session"),
            ToolSpec("deep_think_specialist", "Deep think"),
            ToolSpec("mesh_device_action", "Mesh action"),
            ToolSpec("end_conversation", "End conversation cleanly")
        ) + (1..55).map { ToolSpec("filler_tool_$it", "Filler $it") }

        val selected = GeminiLiveClient.selectLiveTools(specs)
        assertEquals(GeminiLiveClient.MAX_LIVE_TOOLS, selected.size)
        val names = selected.map { it.name }
        assertTrue("end_conversation" in names)
        assertTrue("mesh_remote_tool" in names)
        assertTrue("mesh_list_remote_tools" in names)
        assertTrue("mesh_remote_session" in names)
        assertTrue("deep_think_specialist" in names)
        assertTrue("mesh_device_action" in names)
    }

    @Test
    fun britishRpAndHochdeutschLanguageCodeLocksAnd25FallbackSafety() {
        // 1. Gemini Live: gemini-4-live / gemini-3.8-live emit en-GB / de-DE; gemini-2.5-* omits languageCode (avoids WS 1007)
        val liveEn = GeminiLiveClient.buildSetupPayload(
            model = "gemini-4-live",
            systemPrompt = "Hi",
            voiceName = "Alnilam",
            languageCode = "en-GB"
        ).getJSONObject("setup").getJSONObject("generationConfig").getJSONObject("speechConfig")
        assertEquals("en-GB", liveEn.getString("languageCode"))
        assertEquals("Alnilam", liveEn.getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"))

        val liveDe = GeminiLiveClient.buildSetupPayload(
            model = "gemini-3.8-live",
            systemPrompt = "Hallo",
            voiceName = "Puck",
            languageCode = "de-DE"
        ).getJSONObject("setup").getJSONObject("generationConfig").getJSONObject("speechConfig")
        assertEquals("de-DE", liveDe.getString("languageCode"))

        val live25 = GeminiLiveClient.buildSetupPayload(
            model = "gemini-2.5-flash-native-audio-preview-12-2025",
            systemPrompt = "Hi",
            voiceName = "Charon",
            languageCode = "en-GB"
        ).getJSONObject("setup").getJSONObject("generationConfig").getJSONObject("speechConfig")
        assertFalse(live25.has("languageCode"))

        // 2. Gemini TTS: gemini-3.8 / 3.1 / 4 emit en-GB / de-DE + RP/Hochdeutsch style; 2.5 omits languageCode
        val ttsClient = GeminiTtsClient()
        val ttsEn = ttsClient.buildTtsPayload("gemini-3.8-flash-lite-tts", "All systems nominal, Sir.", "Charon", SpokenLanguage.ENGLISH)
        val ttsEnSpeech = ttsEn.getJSONObject("generationConfig").getJSONObject("speechConfig")
        assertEquals("en-GB", ttsEnSpeech.getString("languageCode"))
        val enStyle = ttsEn.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0)
            .getJSONObject("speechMetadata").getString("style")
        assertTrue(enStyle.contains("British") && enStyle.contains("Received Pronunciation"))

        val ttsDe = ttsClient.buildTtsPayload("gemini-3.8-flash-tts", "Alle Systeme bereit, Sir.", "Puck", SpokenLanguage.GERMAN)
        assertEquals("de-DE", ttsDe.getJSONObject("generationConfig").getJSONObject("speechConfig").getString("languageCode"))
        val deStyle = ttsDe.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0)
            .getJSONObject("speechMetadata").getString("style")
        assertTrue(deStyle.contains("Hochdeutsch"))

        val tts31 = ttsClient.buildTtsPayload("gemini-3.1-flash-tts-preview", "Done, Sir.", "Alnilam", SpokenLanguage.ENGLISH)
        assertEquals("en-GB", tts31.getJSONObject("generationConfig").getJSONObject("speechConfig").getString("languageCode"))

        val tts25 = ttsClient.buildTtsPayload("gemini-2.5-flash-preview-tts", "Done, Sir.", "Charon", SpokenLanguage.ENGLISH)
        assertFalse(tts25.getJSONObject("generationConfig").getJSONObject("speechConfig").has("languageCode"))

        // 3. Persona prompt includes explicit London British RP & Hochdeutsch vocal accent rules
        val enPrompt = JarvisPersona.buildSystemPrompt(
            settings = JarvisSettings(languageMode = JarvisLanguageMode.ENGLISH_ONLY),
            telemetryContext = "Battery 90%",
            memories = emptyList(),
            forLiveAudio = true
        )
        assertTrue(enPrompt.contains("Received Pronunciation") && enPrompt.contains("British"))
    }
}
