package com.jarvis.assistant

import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.CostCurrency
import com.jarvis.assistant.agent.DeviceTokenUsageRow
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.JarvisMemory
import com.jarvis.assistant.agent.JarvisOrchestrator
import com.jarvis.assistant.agent.JarvisProtocol
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.LiveTokenDeltaTracker
import com.jarvis.assistant.agent.LlmClient
import com.jarvis.assistant.agent.LlmMessage
import com.jarvis.assistant.agent.LlmResponse
import com.jarvis.assistant.agent.MeshCrypto
import com.jarvis.assistant.agent.MeshTokenUsageCrdt
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.TokenUsageEvent
import com.jarvis.assistant.agent.TokenUsageTracker
import com.jarvis.assistant.agent.ToolCall
import com.jarvis.assistant.agent.ToolResult
import com.jarvis.assistant.data.JarvisDatabaseHelper
import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.tools.ToolExecutor
import com.jarvis.assistant.tools.ToolSpec
import com.jarvis.assistant.voice.GeminiLiveClient
import com.jarvis.assistant.voice.LiveServerEvent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenUsageAndLimitsTest {

    @Test
    fun costCurrencyDefaultsToEurAndFormatsAllTiersCleanly() {
        assertEquals(CostCurrency.EUR, JarvisSettings().costCurrency)
        assertEquals(CostCurrency.EUR, CostCurrency.fromCode(null))
        assertEquals(CostCurrency.EUR, CostCurrency.fromCode(""))
        assertEquals(CostCurrency.EUR, CostCurrency.fromCode("unknown"))
        assertEquals(CostCurrency.EUR, CostCurrency.fromCode("eur"))
        assertEquals(CostCurrency.USD, CostCurrency.fromCode("USD"))
        assertEquals(CostCurrency.GBP, CostCurrency.fromCode("gbp"))

        assertEquals(0.92, CostCurrency.EUR.usdRate, 1e-9)
        assertEquals(1.00, CostCurrency.USD.usdRate, 1e-9)
        assertEquals(0.79, CostCurrency.GBP.usdRate, 1e-9)

        // Formatting tiers: < 0.01 -> 4 dec, < 1.00 -> 3 dec, >= 1.00 -> 2 dec
        assertEquals("€0.0000", TokenUsageTracker.formatCost(0.0, CostCurrency.EUR))
        assertEquals("$0.0042", TokenUsageTracker.formatCost(0.0042, CostCurrency.USD))
        assertEquals("€0.0039", TokenUsageTracker.formatCost(0.0042, CostCurrency.EUR)) // 0.0042 * 0.92 = 0.003864
        assertEquals("£0.0033", TokenUsageTracker.formatCost(0.0042, CostCurrency.GBP)) // 0.0042 * 0.79 = 0.003318

        assertEquals("$0.250", TokenUsageTracker.formatCost(0.25, CostCurrency.USD))
        assertEquals("€0.230", TokenUsageTracker.formatCost(0.25, CostCurrency.EUR))
        assertEquals("£0.198", TokenUsageTracker.formatCost(0.25, CostCurrency.GBP))

        assertEquals("$2.50", TokenUsageTracker.formatCost(2.50, CostCurrency.USD))
        assertEquals("€2.30", TokenUsageTracker.formatCost(2.50, CostCurrency.EUR))
        assertEquals("£1.98", TokenUsageTracker.formatCost(2.50, CostCurrency.GBP))
    }

    @Test
    fun maxAgentStepsAllowsUpTo50AndSyncsInEncryptedGlobalConfig() = runTest {
        val secret = MeshCrypto.generateMeshSecret()
        val base = JarvisSettings(meshSecret = secret)
        val updated = base.copy(maxAgentSteps = 45, costCurrency = CostCurrency.GBP)

        assertTrue(MeshCrypto.hasGlobalConfigDifference(base, updated))
        assertTrue(MeshCrypto.hasGlobalConfigDifference(base, base.copy(maxAgentSteps = 50)))
        assertTrue(MeshCrypto.hasGlobalConfigDifference(base, base.copy(costCurrency = CostCurrency.USD)))

        val enc = MeshCrypto.encryptGlobalConfig(updated, updatedAtMs = 1_790_000_000_000L)
        assertNotNull(enc)
        val dec = MeshCrypto.decryptAesGcm(secret, enc!!.iv, enc.ciphertext)
        assertNotNull(dec)
        assertEquals(45, dec!!.getInt("max_agent_steps"))
        assertEquals("GBP", dec.getString("cost_currency"))

        val applied = MeshCrypto.applyGlobalConfigPlaintext(base, dec, enc.updatedAtMs)
        assertEquals(45, applied.maxAgentSteps)
        assertEquals(CostCurrency.GBP, applied.costCurrency)

        // Clamping checks (>50 -> 50, <2 -> 2)
        val clampedHigh = MeshCrypto.applyGlobalConfigPlaintext(
            base,
            JSONObject().put("max_agent_steps", 99),
            enc.updatedAtMs + 1L
        )
        assertEquals(50, clampedHigh.maxAgentSteps)

        val clampedLow = MeshCrypto.applyGlobalConfigPlaintext(
            base,
            JSONObject().put("max_agent_steps", 0),
            enc.updatedAtMs + 2L
        )
        assertEquals(2, clampedLow.maxAgentSteps)

        // Orchestrator executes beyond old 20-step cap up to configured 35 steps and caps at 50
        val store = object : JarvisStore {
            override fun getMemoriesSnapshot(): List<JarvisMemory> = emptyList()
            override fun upsertMemory(key: String, content: String, category: String) = Unit
            override fun deleteMemoryByKey(key: String): Boolean = false
            override fun getProtocolsSnapshot(): List<JarvisProtocol> = emptyList()
            override fun logAudit(toolName: String, argumentsJson: String, riskLevel: RiskLevel, approved: Boolean, success: Boolean, summary: String) = Unit
        }
        var executedCount = 0
        val executor = object : ToolExecutor {
            override fun allSpecs(): List<ToolSpec> = listOf(ToolSpec("noop_step", "Step", defaultRisk = RiskLevel.SAFE))
            override fun findSpec(name: String): ToolSpec? = allSpecs().firstOrNull { it.name == name }
            override suspend fun execute(call: ToolCall): ToolResult {
                executedCount++
                return ToolResult(call.id, call.name, true, "ok #$executedCount")
            }
        }
        val endlessLlm = object : LlmClient {
            override suspend fun complete(systemPrompt: String, messages: List<LlmMessage>, tools: List<ToolSpec>): LlmResponse {
                return LlmResponse("", listOf(ToolCall("c_$executedCount", "noop_step", JSONObject())))
            }
        }

        val orchestrator35 = JarvisOrchestrator(
            toolExecutor = executor,
            store = store,
            settingsProvider = {
                JarvisSettings(
                    provider = AiProvider.GEMINI,
                    geminiApiKey = "test-key",
                    localReflexFirst = false,
                    maxAgentSteps = 35
                )
            },
            telemetrySummaryProvider = { "Android Device" },
            llmClientFactory = { endlessLlm }
        )
        val out35 = orchestrator35.processUserInput("Run long multi-step automation", emptyList())
        assertEquals(35, executedCount)
        assertTrue(out35.reply.contains("35"))

        // Configured > 50 must cap cleanly at 50
        executedCount = 0
        val orchestrator99 = JarvisOrchestrator(
            toolExecutor = executor,
            store = store,
            settingsProvider = {
                JarvisSettings(
                    provider = AiProvider.GEMINI,
                    geminiApiKey = "test-key",
                    localReflexFirst = false,
                    maxAgentSteps = 99
                )
            },
            telemetrySummaryProvider = { "Android Device" },
            llmClientFactory = { endlessLlm }
        )
        val out50 = orchestrator99.processUserInput("Run huge automation", emptyList())
        assertEquals(50, executedCount)
        assertTrue(out50.reply.contains("50"))
    }

    @Test
    fun pricingTableMatchesWindowsAndIosParityIncludingLocalZeroCost() {
        // Exact per-1M rates
        assertEquals(4.00, TokenUsageTracker.ratesForModel("gemini-4-carbon").inputUsd, 1e-9)
        assertEquals(20.00, TokenUsageTracker.ratesForModel("gemini-4-carbon").outputUsd, 1e-9)
        assertEquals(0.40, TokenUsageTracker.ratesForModel("gemini-4-carbon").cachedInputUsd, 1e-9)

        assertEquals(3.00, TokenUsageTracker.ratesForModel("gemini-4-neon").inputUsd, 1e-9)
        assertEquals(15.00, TokenUsageTracker.ratesForModel("gemini-4-neon").outputUsd, 1e-9)
        assertEquals(0.30, TokenUsageTracker.ratesForModel("gemini-4-neon").cachedInputUsd, 1e-9)

        assertEquals(1.50, TokenUsageTracker.ratesForModel("gemini-4-hydrogen").inputUsd, 1e-9)
        assertEquals(7.50, TokenUsageTracker.ratesForModel("gemini-4-hydrogen").outputUsd, 1e-9)
        assertEquals(0.15, TokenUsageTracker.ratesForModel("gemini-4-hydrogen").cachedInputUsd, 1e-9)

        assertEquals(1.50, TokenUsageTracker.ratesForModel("models/gemini-4-live").inputUsd, 1e-9)
        assertEquals(7.50, TokenUsageTracker.ratesForModel("models/gemini-4-live").outputUsd, 1e-9)
        assertEquals(0.15, TokenUsageTracker.ratesForModel("models/gemini-4-live").cachedInputUsd, 1e-9)

        assertEquals(0.75, TokenUsageTracker.ratesForModel("gemini-3.8-live").inputUsd, 1e-9)
        assertEquals(3.75, TokenUsageTracker.ratesForModel("gemini-2.5-flash-native-audio-preview-12-2025").outputUsd, 1e-9)
        assertEquals(0.075, TokenUsageTracker.ratesForModel("gemini-3.8-live").cachedInputUsd, 1e-9)

        // TTS must match TTS tier (0.50 / 10.00 / 0.05), NOT flash-lite or flash!
        val ttsRates = TokenUsageTracker.ratesForModel("gemini-3.8-flash-lite-tts")
        assertEquals(0.50, ttsRates.inputUsd, 1e-9)
        assertEquals(10.00, ttsRates.outputUsd, 1e-9)
        assertEquals(0.05, ttsRates.cachedInputUsd, 1e-9)

        assertEquals(0.30, TokenUsageTracker.ratesForModel("gemini-3.5-flash-lite").inputUsd, 1e-9)
        assertEquals(2.50, TokenUsageTracker.ratesForModel("gemini-3.5-flash-lite").outputUsd, 1e-9)
        assertEquals(0.03, TokenUsageTracker.ratesForModel("gemini-3.5-flash-lite").cachedInputUsd, 1e-9)

        assertEquals(0.75, TokenUsageTracker.ratesForModel("gemini-2.5-flash").inputUsd, 1e-9)
        assertEquals(3.75, TokenUsageTracker.ratesForModel("gemini-2.5-flash").outputUsd, 1e-9)

        assertEquals(2.00, TokenUsageTracker.ratesForModel("gemini-2.5-pro").inputUsd, 1e-9)
        assertEquals(12.00, TokenUsageTracker.ratesForModel("gemini-2.5-pro").outputUsd, 1e-9)

        assertEquals(0.15, TokenUsageTracker.ratesForModel("gpt-4o-mini").inputUsd, 1e-9)
        assertEquals(0.60, TokenUsageTracker.ratesForModel("gpt-4o-mini").outputUsd, 1e-9)
        assertEquals(0.075, TokenUsageTracker.ratesForModel("gpt-4o-mini").cachedInputUsd, 1e-9)

        assertEquals(2.50, TokenUsageTracker.ratesForModel("gpt-4o").inputUsd, 1e-9)
        assertEquals(10.00, TokenUsageTracker.ratesForModel("gpt-4o").outputUsd, 1e-9)
        assertEquals(1.25, TokenUsageTracker.ratesForModel("gpt-4o").cachedInputUsd, 1e-9)

        // Fallback tier
        assertEquals(1.00, TokenUsageTracker.ratesForModel("custom-mystery-model").inputUsd, 1e-9)
        assertEquals(5.00, TokenUsageTracker.ratesForModel("custom-mystery-model").outputUsd, 1e-9)
        assertEquals(0.10, TokenUsageTracker.ratesForModel("custom-mystery-model").cachedInputUsd, 1e-9)

        // Local Ollama is always $0.00
        assertEquals(
            0.0,
            TokenUsageTracker.calculateCostUsd(
                model = "llama3.3",
                promptTokens = 500_000,
                outputTokens = 100_000,
                baseUrl = "http://127.0.0.1:11434/v1"
            ),
            1e-9
        )
        assertEquals(
            0.0,
            TokenUsageTracker.calculateCostUsd(
                model = "gpt-4o",
                promptTokens = 500_000,
                outputTokens = 100_000,
                baseUrl = "http://localhost:11434/v1"
            ),
            1e-9
        )

        // Hydrogen cost check with cached input + thinking tokens:
        // 1,000,000 prompt (400,000 cached + 600,000 uncached) + 200,000 output + 100,000 thought
        // = 0.6 * 1.50 + 0.4 * 0.15 + 0.3 * 7.50 = 0.90 + 0.06 + 2.25 = $3.21
        val hydrogenCost = TokenUsageTracker.calculateCostUsd(
            model = "gemini-4-hydrogen",
            promptTokens = 1_000_000L,
            cachedTokens = 400_000L,
            outputTokens = 200_000L,
            thoughtTokens = 100_000L
        )
        assertEquals(3.21, hydrogenCost, 1e-6)
    }

    @Test
    fun extractGeminiUsageAvoidsDoubleCountingThinkingTokensAndTracksLiveDeltas() {
        // Case 1: thinking tokens SEPARATE from candidatesTokenCount (1000 + 200 + 300 = 1500)
        val separateRoot = JSONObject(
            """
            {
              "usageMetadata": {
                "promptTokenCount": 1000,
                "cachedContentTokenCount": 250,
                "candidatesTokenCount": 200,
                "thoughtsTokenCount": 300,
                "totalTokenCount": 1500
              }
            }
            """.trimIndent()
        )
        val sep = TokenUsageTracker.extractGeminiUsage(separateRoot)
        assertNotNull(sep)
        assertEquals(1000L, sep!!.promptTokens)
        assertEquals(250L, sep.cachedTokens)
        assertEquals(200L, sep.outputTokens)
        assertEquals(300L, sep.thoughtTokens)
        assertEquals(1500L, sep.totalTokens)

        // Case 2: candidatesTokenCount ALREADY includes thoughtsTokenCount (1000 + 500 = 1500, thoughts = 300)
        val inclusiveRoot = JSONObject(
            """
            {
              "usageMetadata": {
                "promptTokenCount": 1000,
                "candidatesTokenCount": 500,
                "thoughtsTokenCount": 300,
                "totalTokenCount": 1500
              }
            }
            """.trimIndent()
        )
        val inc = TokenUsageTracker.extractGeminiUsage(inclusiveRoot)
        assertNotNull(inc)
        assertEquals(1000L, inc!!.promptTokens)
        assertEquals(200L, inc.outputTokens)
        assertEquals(300L, inc.thoughtTokens)
        assertEquals(1500L, inc.totalTokens)

        // Case 3: Gemini SSE StreamAccumulator captures usageMetadata even on final usage-only chunk
        val client = GeminiLlmClient(apiKey = "k", model = "gemini-4-hydrogen")
        val acc = GeminiLlmClient.StreamAccumulator()
        client.consumeSseChunk("""{"candidates":[{"content":{"parts":[{"text":"Hello"}]}}]}""", acc)
        client.consumeSseChunk(
            """{"usageMetadata":{"promptTokenCount":400,"candidatesTokenCount":50,"thoughtsTokenCount":100,"totalTokenCount":550}}""",
            acc
        )
        assertNotNull(acc.lastUsage)
        assertEquals(400L, acc.lastUsage!!.promptTokens)
        assertEquals(50L, acc.lastUsage!!.outputTokens)
        assertEquals(100L, acc.lastUsage!!.thoughtTokens)

        // Case 4: Gemini Live parseServerMessage + incremental LiveTokenDeltaTracker
        val liveEvents1 = GeminiLiveClient.parseServerMessage(
            """{"usageMetadata":{"promptTokenCount":600,"responseTokenCount":120,"totalTokenCount":720}}"""
        )
        val liveUsage1 = liveEvents1.filterIsInstance<LiveServerEvent.UsageMetadata>().single().usage
        assertEquals(600L, liveUsage1.promptTokens)
        assertEquals(120L, liveUsage1.outputTokens)

        val deltaTracker = LiveTokenDeltaTracker()
        deltaTracker.observe(liveUsage1)
        val liveUsage2 = GeminiLiveClient.parseServerMessage(
            """{"usageMetadata":{"promptTokenCount":600,"responseTokenCount":200,"totalTokenCount":800}}"""
        ).filterIsInstance<LiveServerEvent.UsageMetadata>().single().usage
        deltaTracker.observe(liveUsage2)

        val turn1Delta = deltaTracker.flushDelta()!!
        assertEquals(600L, turn1Delta.promptTokens)
        assertEquals(200L, turn1Delta.outputTokens)
        // Second turn builds cumulatively on turn 1
        val liveUsage3 = GeminiLiveClient.parseServerMessage(
            """{"usageMetadata":{"promptTokenCount":950,"responseTokenCount":340,"totalTokenCount":1290}}"""
        ).filterIsInstance<LiveServerEvent.UsageMetadata>().single().usage
        deltaTracker.observe(liveUsage3)
        val turn2Delta = deltaTracker.flushDelta()!!
        assertEquals(350L, turn2Delta.promptTokens)
        assertEquals(140L, turn2Delta.outputTokens)

        // Global sink receives emitted events cleanly
        val received = mutableListOf<TokenUsageEvent>()
        try {
            TokenUsageTracker.registerSink { received.add(it) }
            TokenUsageTracker.emitFromGeminiJson("gemini-4-neon", inclusiveRoot)
            assertEquals(1, received.size)
            assertEquals("gemini-4-neon", received[0].model)
            assertEquals(200L, received[0].outputTokens)
            assertEquals(300L, received[0].thoughtTokens)
            assertTrue(received[0].costUsd > 0.0)
        } finally {
            TokenUsageTracker.registerSink(null)
        }
    }

    @Test
    fun crdtMeshTokenLedgerRecordsMergesIdempotentlyIsolatesMeshesAndPropagatesResetEpoch() {
        assertEquals(4, JarvisDatabaseHelper.DB_VERSION)
        assertEquals("mesh_token_usage", JarvisDatabaseHelper.TABLE_MESH_TOKEN_USAGE)

        val meshA = "mesh_alpha"
        val meshB = "mesh_beta"

        // 1. Phone records two local calls in meshA
        val phoneRow1 = MeshTokenUsageCrdt.recordLocalUsage(
            existingForMesh = emptyList(),
            meshId = meshA,
            deviceId = "dev_phone",
            deviceName = "Android Phone",
            platform = "android",
            model = "gemini-4-hydrogen",
            promptTokens = 100_000L,
            outputTokens = 20_000L,
            thoughtTokens = 5_000L,
            cachedTokens = 10_000L,
            costUsd = TokenUsageTracker.calculateCostUsd("gemini-4-hydrogen", 100_000L, 20_000L, 5_000L, 10_000L),
            nowMs = 10_000L
        )
        val phoneRow2 = MeshTokenUsageCrdt.recordLocalUsage(
            existingForMesh = listOf(phoneRow1),
            meshId = meshA,
            deviceId = "dev_phone",
            deviceName = "Android Phone",
            platform = "android",
            model = "gemini-3.8-flash-lite-tts",
            promptTokens = 2_000L,
            outputTokens = 10_000L,
            costUsd = TokenUsageTracker.calculateCostUsd("gemini-3.8-flash-lite-tts", 2_000L, 10_000L),
            nowMs = 11_000L
        )
        assertEquals(2L, phoneRow2.requestCount)
        assertEquals(102_000L, phoneRow2.promptTokens)
        assertEquals(30_000L, phoneRow2.outputTokens)
        assertEquals(5_000L, phoneRow2.thoughtTokens)

        // Windows PC records a call in meshA, and Tablet records a call in an isolated meshB
        val pcRow = MeshTokenUsageCrdt.recordLocalUsage(
            existingForMesh = emptyList(),
            meshId = meshA,
            deviceId = "dev_pc",
            deviceName = "Windows PC",
            platform = "windows",
            model = "gemini-4-neon",
            promptTokens = 50_000L,
            outputTokens = 10_000L,
            costUsd = TokenUsageTracker.calculateCostUsd("gemini-4-neon", 50_000L, 10_000L),
            nowMs = 12_000L
        )
        val otherMeshRow = MeshTokenUsageCrdt.recordLocalUsage(
            existingForMesh = emptyList(),
            meshId = meshB,
            deviceId = "dev_tablet",
            deviceName = "Tablet",
            platform = "ipados",
            model = "gemini-4-carbon",
            promptTokens = 500_000L,
            outputTokens = 100_000L,
            costUsd = TokenUsageTracker.calculateCostUsd("gemini-4-carbon", 500_000L, 100_000L),
            nowMs = 12_500L
        )

        // 2. Wire JSON round-trip & idempotent multi-device merge (merge 3x -> zero double-counting!)
        val wirePayload = MeshTokenUsageCrdt.exportToJsonArray(listOf(pcRow, phoneRow1, otherMeshRow))
        val parsedRemote = MeshTokenUsageCrdt.parseFromJsonArray(wirePayload)
        assertEquals(3, parsedRemote.size)

        val merge1 = MeshTokenUsageCrdt.mergeRows(
            localRows = listOf(phoneRow2),
            remoteRows = parsedRemote,
            selfDeviceId = "dev_phone"
        )
        val afterMerge1 = merge1.mergedByKey.values.toList()
        // Phone's own newer row (requestCount=2) must NOT regress to stale echo (phoneRow1, requestCount=1)
        assertEquals(2L, merge1.mergedByKey[meshA to "dev_phone"]!!.requestCount)
        assertEquals(1L, merge1.mergedByKey[meshA to "dev_pc"]!!.requestCount)

        // Merging the exact same payload again produces 0 changes (100% idempotent!)
        val merge2 = MeshTokenUsageCrdt.mergeRows(afterMerge1, parsedRemote, selfDeviceId = "dev_phone")
        assertTrue(merge2.changedRows.isEmpty())

        // 3. Mesh isolation: meshA summary MUST exclude meshB's expensive carbon spend
        val summaryA = MeshTokenUsageCrdt.summarizeMesh(meshA, afterMerge1)
        assertEquals(3L, summaryA.requestCount)
        assertEquals(2, summaryA.devices.size)
        assertEquals(3, summaryA.models.size) // hydrogen, tts, neon
        assertEquals(phoneRow2.totalCostUsd + pcRow.totalCostUsd, summaryA.totalCostUsd, 1e-9)

        val summaryB = MeshTokenUsageCrdt.summarizeMesh(meshB, afterMerge1)
        assertEquals(1L, summaryB.requestCount)
        assertEquals(otherMeshRow.totalCostUsd, summaryB.totalCostUsd, 1e-9)

        // 4. Reset on Windows PC propagates reset_epoch_ms to Phone, zeroing meshA but leaving meshB untouched!
        val pcResetRows = MeshTokenUsageCrdt.resetMesh(
            existingForMesh = listOf(pcRow),
            meshId = meshA,
            selfDeviceId = "dev_pc",
            selfDeviceName = "Windows PC",
            platform = "windows",
            nowMs = 20_000L
        )
        val resetEpoch = pcResetRows.first().resetEpochMs
        assertTrue(resetEpoch >= 20_000L)

        val afterResetMerge = MeshTokenUsageCrdt.mergeRows(
            localRows = afterMerge1,
            remoteRows = pcResetRows,
            selfDeviceId = "dev_phone"
        )
        val postResetAll = afterResetMerge.mergedByKey.values.toList()
        val summaryAAfterReset = MeshTokenUsageCrdt.summarizeMesh(meshA, postResetAll)
        assertEquals(0L, summaryAAfterReset.requestCount)
        assertEquals(0L, summaryAAfterReset.totalTokens)
        assertEquals(0.0, summaryAAfterReset.totalCostUsd, 1e-9)
        assertEquals(resetEpoch, summaryAAfterReset.resetEpochMs)

        // meshB is completely unaffected by meshA's reset!
        val summaryBAfterReset = MeshTokenUsageCrdt.summarizeMesh(meshB, postResetAll)
        assertEquals(otherMeshRow.totalCostUsd, summaryBAfterReset.totalCostUsd, 1e-9)

        // 5. Stale pre-reset row from an offline peer CANNOT resurrect pre-reset spend!
        val stalePreResetPeer = DeviceTokenUsageRow(
            meshId = meshA,
            deviceId = "dev_old_peer",
            deviceName = "Offline Peer",
            platform = "android",
            promptTokens = 999_999L,
            outputTokens = 100_000L,
            requestCount = 50L,
            totalCostUsd = 5.00,
            resetEpochMs = 0L,
            updatedAtMs = 99_999L
        )
        val afterStaleMerge = MeshTokenUsageCrdt.mergeRows(
            localRows = postResetAll,
            remoteRows = listOf(stalePreResetPeer),
            selfDeviceId = "dev_phone"
        )
        assertTrue(afterStaleMerge.changedRows.isEmpty())
        assertEquals(0.0, MeshTokenUsageCrdt.summarizeMesh(meshA, afterStaleMerge.mergedByKey.values.toList()).totalCostUsd, 1e-9)

        // 6. New post-reset call on Phone accumulates cleanly in the new resetEpoch
        val phonePostReset = MeshTokenUsageCrdt.recordLocalUsage(
            existingForMesh = postResetAll.filter { it.meshId == meshA },
            meshId = meshA,
            deviceId = "dev_phone",
            deviceName = "Android Phone",
            platform = "android",
            model = "gemini-3.5-flash-lite",
            promptTokens = 10_000L,
            outputTokens = 4_000L,
            costUsd = TokenUsageTracker.calculateCostUsd("gemini-3.5-flash-lite", 10_000L, 4_000L),
            nowMs = 25_000L
        )
        assertEquals(resetEpoch, phonePostReset.resetEpochMs)
        assertEquals(1L, phonePostReset.requestCount)
        assertFalse(phonePostReset.totalCostUsd == 0.0)
    }
}
