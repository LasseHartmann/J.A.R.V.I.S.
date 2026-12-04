package com.jarvis.assistant

import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.AuditLogEntry
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisMemory
import com.jarvis.assistant.agent.JarvisOrchestrator
import com.jarvis.assistant.agent.JarvisProtocol
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.JarvisState
import com.jarvis.assistant.agent.LlmClient
import com.jarvis.assistant.agent.LlmMessage
import com.jarvis.assistant.agent.LlmResponse
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.SafetyMode
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.agent.ToolCall
import com.jarvis.assistant.agent.ToolResult
import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.tools.ToolExecutor
import com.jarvis.assistant.tools.ToolSpec
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JarvisOrchestratorTest {

    private class FakeStore : JarvisStore {
        val audits = mutableListOf<AuditLogEntry>()
        override fun getMemoriesSnapshot(): List<JarvisMemory> = emptyList()
        override fun upsertMemory(key: String, content: String, category: String) = Unit
        override fun deleteMemoryByKey(key: String): Boolean = false
        override fun getProtocolsSnapshot(): List<JarvisProtocol> = emptyList()
        override fun logAudit(
            toolName: String,
            argumentsJson: String,
            riskLevel: RiskLevel,
            approved: Boolean,
            success: Boolean,
            summary: String
        ) {
            audits.add(AuditLogEntry(0L, 0L, toolName, argumentsJson, riskLevel, approved, success, summary))
        }
    }

    private class FakeToolExecutor(
        private val specs: Map<String, ToolSpec>,
        private val onExec: (ToolCall) -> ToolResult
    ) : ToolExecutor {
        val executed = mutableListOf<String>()
        override fun allSpecs(): List<ToolSpec> = specs.values.toList()
        override fun findSpec(name: String): ToolSpec? = specs[name]
        override suspend fun execute(call: ToolCall): ToolResult {
            executed.add(call.name)
            return onExec(call)
        }
    }

    @Test
    fun multiStepAgentLoopExecutesToolAndReturnsFinalAnswer() = runTest {
        val store = FakeStore()
        val executor = FakeToolExecutor(
            specs = mapOf("open_app" to ToolSpec("open_app", "Open app", defaultRisk = RiskLevel.SAFE))
        ) { call -> ToolResult(call.id, call.name, true, "Launched Spotify") }

        var turns = 0
        val fakeLlm = object : LlmClient {
            override suspend fun complete(systemPrompt: String, messages: List<LlmMessage>, tools: List<ToolSpec>): LlmResponse {
                turns++
                return if (turns == 1) {
                    LlmResponse("", listOf(ToolCall("t1", "open_app", JSONObject().put("app_name", "Spotify"))))
                } else {
                    LlmResponse("Spotify is open and ready, Sir.")
                }
            }
        }

        val orchestrator = JarvisOrchestrator(
            toolExecutor = executor,
            store = store,
            settingsProvider = { JarvisSettings(provider = AiProvider.GEMINI, geminiApiKey = "key", localReflexFirst = false) },
            telemetrySummaryProvider = { "Android Device | Battery 88%" },
            llmClientFactory = { fakeLlm },
            foregroundPackageProvider = { "com.jarvis.assistant" },
            lastScreenNodesProvider = { emptyList() }
        )

        val outcome = orchestrator.processUserInput("Open Spotify and play my jazz mix", emptyList())
        assertEquals("Spotify is open and ready, Sir.", outcome.reply)
        assertEquals(listOf("open_app"), executor.executed)
        assertEquals(1, store.audits.size)
        assertTrue(store.audits.first().approved)
    }

    @Test
    fun sensitiveActionPausesForConfirmationAndRespectsDenial() = runTest {
        val store = FakeStore()
        val executor = FakeToolExecutor(
            specs = mapOf("send_sms" to ToolSpec("send_sms", "Send SMS", defaultRisk = RiskLevel.SENSITIVE))
        ) { call -> ToolResult(call.id, call.name, true, "SMS sent") }

        var turns = 0
        val fakeLlm = object : LlmClient {
            override suspend fun complete(systemPrompt: String, messages: List<LlmMessage>, tools: List<ToolSpec>): LlmResponse {
                turns++
                return if (turns == 1) {
                    LlmResponse("", listOf(ToolCall("s1", "send_sms", JSONObject().put("phone_number", "+49111").put("message", "Test"))))
                } else {
                    LlmResponse("Understood, Sir. I cancelled the SMS.")
                }
            }
        }

        val orchestrator = JarvisOrchestrator(
            toolExecutor = executor,
            store = store,
            settingsProvider = { JarvisSettings(provider = AiProvider.GEMINI, geminiApiKey = "key", safetyMode = SafetyMode.BALANCED, localReflexFirst = false) },
            telemetrySummaryProvider = { "Android Device" },
            llmClientFactory = { fakeLlm },
            foregroundPackageProvider = { "com.jarvis.assistant" },
            lastScreenNodesProvider = { emptyList() }
        )

        val deferredOutcome = async {
            orchestrator.processUserInput("Text +49111 saying Test", emptyList())
        }

        // Wait briefly for orchestrator to suspend on confirmation gate
        var waits = 0
        while (orchestrator.pendingConfirmation.value == null && waits < 50) {
            delay(10)
            waits++
        }
        assertNotNull(orchestrator.pendingConfirmation.value)
        orchestrator.resolveConfirmation(approved = false)

        val outcome = deferredOutcome.await()
        assertTrue(executor.executed.isEmpty())
        assertEquals(1, store.audits.size)
        assertFalse(store.audits.first().approved)
        assertTrue(outcome.reply.contains("cancelled", ignoreCase = true))
    }

    @Test
    fun liveToolCallResetsOrchestratorStateBackToIdle() = runTest {
        val store = FakeStore()
        val executor = FakeToolExecutor(
            specs = mapOf("locate_and_tap" to ToolSpec("locate_and_tap", "Tap target", defaultRisk = RiskLevel.SAFE))
        ) { call -> ToolResult(call.id, call.name, true, "Tapped search bar") }

        val orchestrator = JarvisOrchestrator(
            toolExecutor = executor,
            store = store,
            settingsProvider = { JarvisSettings(provider = AiProvider.GEMINI, geminiApiKey = "key") },
            telemetrySummaryProvider = { "Android Device" },
            llmClientFactory = { null }
        )

        val (result, _) = orchestrator.executeGuardedToolCallForLive(
            ToolCall("live_1", "locate_and_tap", JSONObject().put("target", "Search"))
        )
        assertTrue(result.success)
        assertEquals(JarvisState.IDLE, orchestrator.state.value)
        assertFalse(orchestrator.isBusy.value)
    }

    @Test
    fun remoteDirectiveUpgradesFlashLiteToHydrogenLowAndSkipsComplexReflex() = runTest {
        val store = FakeStore()
        val executor = FakeToolExecutor(
            specs = mapOf("open_app" to ToolSpec("open_app", "Open app", defaultRisk = RiskLevel.SAFE))
        ) { call -> ToolResult(call.id, call.name, true, "Opened YouTube") }

        var capturedSettings: JarvisSettings? = null
        val fakeLlm = object : LlmClient {
            override suspend fun complete(systemPrompt: String, messages: List<LlmMessage>, tools: List<ToolSpec>): LlmResponse {
                return LlmResponse("Opened YouTube and searched on phone, Sir.")
            }
        }

        val orchestrator = JarvisOrchestrator(
            toolExecutor = executor,
            store = store,
            settingsProvider = {
                JarvisSettings(
                    provider = AiProvider.GEMINI,
                    geminiApiKey = "key",
                    geminiModel = GeminiModel.FLASH_LITE_35.apiId,
                    thinkingLevel = ThinkingLevel.MINIMAL.apiValue,
                    localReflexFirst = true
                )
            },
            telemetrySummaryProvider = { "Android Device" },
            llmClientFactory = { s ->
                capturedSettings = s
                fakeLlm
            }
        )

        val outcome = orchestrator.processUserInput(
            rawInput = "Open YouTube, search for ambient space music, and play the first video",
            recentHistory = emptyList(),
            isRemoteDirective = true
        )
        assertTrue(outcome.reply.contains("YouTube"))
        assertEquals(GeminiModel.HYDROGEN.apiId, capturedSettings?.geminiModel)
        assertEquals(ThinkingLevel.LOW.apiValue, capturedSettings?.thinkingLevel)
        assertEquals(JarvisState.IDLE, orchestrator.state.value)
        assertFalse(orchestrator.isBusy.value)
    }

    @Test
    fun executeRemoteToolRunsThroughGuardAuditAndResetsIdle() = runTest {
        val store = FakeStore()
        val executor = FakeToolExecutor(
            specs = mapOf("set_volume" to ToolSpec("set_volume", "Adjust volume", defaultRisk = RiskLevel.SAFE))
        ) { call ->
            ToolResult(call.id, call.name, true, "Volume set to ${call.arguments.optInt("percent")}%")
        }

        val orchestrator = JarvisOrchestrator(
            toolExecutor = executor,
            store = store,
            settingsProvider = { JarvisSettings(deviceId = "dev_phone_1", deviceName = "Pocket Phone") },
            telemetrySummaryProvider = { "Android Device" },
            llmClientFactory = { null }
        )

        val (ok, output) = orchestrator.executeRemoteTool(
            toolName = "set_volume",
            arguments = JSONObject().put("percent", 45),
            originDeviceId = "dev_desk_1",
            liveCaller = true
        )
        assertTrue(ok)
        assertEquals("Volume set to 45%", output)
        assertEquals(listOf("set_volume"), executor.executed)
        assertEquals(1, store.audits.size)
        assertTrue(store.audits.first().approved)
        assertEquals(JarvisState.IDLE, orchestrator.state.value)
        assertFalse(orchestrator.isBusy.value)

        // Unknown tool fails cleanly and stays IDLE
        val (unknownOk, unknownMsg) = orchestrator.executeRemoteTool("nonexistent_tool", JSONObject())
        assertFalse(unknownOk)
        assertTrue(unknownMsg.contains("Unknown tool"))
        assertEquals(JarvisState.IDLE, orchestrator.state.value)
        assertFalse(orchestrator.isBusy.value)
    }

    @Test
    fun executeRemoteToolTwoPhaseConfirmationApproveDenyAndExpiry() = runTest {
        val store = FakeStore()
        val executor = FakeToolExecutor(
            specs = mapOf("send_sms" to ToolSpec("send_sms", "Send SMS", defaultRisk = RiskLevel.SENSITIVE))
        ) { call ->
            ToolResult(call.id, call.name, true, "SMS sent to ${call.arguments.optString("phone_number")}")
        }

        var nowMs = 1_000_000L
        val bannerEvents = mutableListOf<Triple<String, String, String>>()
        val orchestrator = JarvisOrchestrator(
            toolExecutor = executor,
            store = store,
            settingsProvider = {
                JarvisSettings(
                    deviceId = "dev_phone_self",
                    deviceName = "Pocket Phone",
                    safetyMode = SafetyMode.BALANCED
                )
            },
            telemetrySummaryProvider = { "Android Device" },
            llmClientFactory = { null },
            clock = { nowMs }
        )
        orchestrator.onSendRemoteConfirmBanner = { cid, tool, _, origin ->
            bannerEvents.add(Triple(cid, tool, origin))
        }

        // 1. Live caller triggers sensitive tool -> parks 2-phase confirm without executing
        val (parkedOk, parkedMsg) = orchestrator.executeRemoteTool(
            toolName = "send_sms",
            arguments = JSONObject().put("phone_number", "+15550100").put("message", "Hello"),
            originDeviceId = "dev_pc_caller",
            liveCaller = true
        )
        assertFalse(parkedOk)
        assertTrue(parkedMsg.startsWith("CONFIRMATION_REQUIRED [confirm_id=cnf_"))
        assertTrue(parkedMsg.contains("action='confirm_action'"))
        assertTrue(parkedMsg.contains("target_device='dev_phone_self'"))
        assertTrue(executor.executed.isEmpty())
        assertEquals(JarvisState.IDLE, orchestrator.state.value)
        assertFalse(orchestrator.isBusy.value)
        assertEquals(1, bannerEvents.size)
        val confirmId1 = bannerEvents.first().first
        assertEquals("send_sms", bannerEvents.first().second)
        assertEquals("dev_pc_caller", bannerEvents.first().third)
        assertTrue(orchestrator.hasParkedRemoteConfirmation(confirmId1))

        // 2. Approve executes the parked tool through ToolExecutor + logs approved audit + resets IDLE
        val (approveOk, approveOut) = orchestrator.resolveParkedRemoteConfirmation(confirmId1, approved = true)
        assertTrue(approveOk)
        assertEquals("SMS sent to +15550100", approveOut)
        assertEquals(listOf("send_sms"), executor.executed)
        assertEquals(1, store.audits.size)
        assertTrue(store.audits.last().approved)
        assertTrue(store.audits.last().success)
        assertFalse(orchestrator.hasParkedRemoteConfirmation(confirmId1))
        assertEquals(JarvisState.IDLE, orchestrator.state.value)
        assertFalse(orchestrator.isBusy.value)

        // 3. Second parked confirmation -> Deny does NOT execute tool and logs denied audit
        orchestrator.executeRemoteTool(
            toolName = "send_sms",
            arguments = JSONObject().put("phone_number", "+15550101").put("message", "Denied"),
            originDeviceId = "dev_pc_caller",
            liveCaller = true
        )
        val confirmId2 = bannerEvents.last().first
        val (denyOk, denyOut) = orchestrator.resolveParkedRemoteConfirmation(confirmId2, approved = false)
        assertFalse(denyOk)
        assertTrue(denyOut.contains("denied", ignoreCase = true))
        assertEquals(1, executor.executed.size) // Still only the first approved call executed
        assertEquals(2, store.audits.size)
        assertFalse(store.audits.last().approved)
        assertEquals(JarvisState.IDLE, orchestrator.state.value)

        // 4. Third parked confirmation -> expires after 60s TTL
        orchestrator.executeRemoteTool(
            toolName = "send_sms",
            arguments = JSONObject().put("phone_number", "+15550102").put("message", "Late"),
            originDeviceId = "dev_pc_caller",
            liveCaller = true
        )
        val confirmId3 = bannerEvents.last().first
        nowMs += JarvisOrchestrator.PARKED_CONFIRM_TTL_MS + 1_000L
        assertFalse(orchestrator.hasParkedRemoteConfirmation(confirmId3))
        val (expiredOk, expiredOut) = orchestrator.resolveParkedRemoteConfirmation(confirmId3, approved = true)
        assertFalse(expiredOk)
        assertTrue(expiredOut.contains("expired", ignoreCase = true) || expiredOut.contains("not found", ignoreCase = true))
        assertEquals(JarvisState.IDLE, orchestrator.state.value)
    }

    @Test
    fun statefulPerOriginRemoteSessionHistoryIsolatesResetsAndEmitsProgress() = runTest {
        val store = FakeStore()
        val executor = FakeToolExecutor(
            specs = mapOf("open_app" to ToolSpec("open_app", "Open app", defaultRisk = RiskLevel.SAFE))
        ) { call -> ToolResult(call.id, call.name, true, "Opened ${call.arguments.optString("app_name")}") }

        var nowMs = 5_000_000L
        val capturedHistories = mutableListOf<List<LlmMessage>>()
        var callCount = 0
        val fakeLlm = object : LlmClient {
            override suspend fun complete(systemPrompt: String, messages: List<LlmMessage>, tools: List<ToolSpec>): LlmResponse {
                capturedHistories.add(messages.toList())
                callCount++
                return if (callCount == 1) {
                    LlmResponse("", listOf(ToolCall("c1", "open_app", JSONObject().put("app_name", "Maps"))))
                } else {
                    LlmResponse("Completed turn $callCount, Sir.")
                }
            }
        }

        val orchestrator = JarvisOrchestrator(
            toolExecutor = executor,
            store = store,
            settingsProvider = {
                JarvisSettings(
                    provider = AiProvider.GEMINI,
                    geminiApiKey = "key",
                    localReflexFirst = false
                )
            },
            telemetrySummaryProvider = { "Android Device" },
            llmClientFactory = { fakeLlm },
            clock = { nowMs }
        )

        val progressEvents = mutableListOf<String>()
        // Origin A, Turn 1 (multi-step with tool call -> emits progress)
        val turn1 = orchestrator.processUserInput(
            rawInput = "Open Maps and check route",
            recentHistory = emptyList(),
            isRemoteDirective = true,
            originDeviceId = "dev_origin_a",
            onRemoteStepProgress = { step, maxSteps, toolName, detail ->
                progressEvents.add("$step/$maxSteps:$toolName:$detail")
            }
        )
        assertEquals("Completed turn 2, Sir.", turn1.reply)
        assertTrue("Expected remote progress events", progressEvents.any { it.contains("open_app") })

        // Origin A, Turn 2 sees Turn 1 user + assistant in session history
        orchestrator.processUserInput(
            rawInput = "Now switch to walking directions",
            recentHistory = emptyList(),
            isRemoteDirective = true,
            originDeviceId = "dev_origin_a"
        )
        val originATurn2Msgs = capturedHistories.last()
        assertEquals(3, originATurn2Msgs.size)
        assertEquals("Open Maps and check route", (originATurn2Msgs[0] as LlmMessage.User).content)
        assertEquals("Completed turn 2, Sir.", (originATurn2Msgs[1] as LlmMessage.Assistant).content)
        assertEquals("Now switch to walking directions", (originATurn2Msgs[2] as LlmMessage.User).content)

        // Origin B is completely isolated from Origin A
        orchestrator.processUserInput(
            rawInput = "Check battery status",
            recentHistory = emptyList(),
            isRemoteDirective = true,
            originDeviceId = "dev_origin_b"
        )
        val originBMsg = capturedHistories.last()
        assertEquals(1, originBMsg.size)
        assertEquals("Check battery status", (originBMsg[0] as LlmMessage.User).content)

        // Local turn is isolated from remote sessions
        orchestrator.processUserInput(
            rawInput = "Local question",
            recentHistory = emptyList(),
            isRemoteDirective = false
        )
        assertEquals(1, capturedHistories.last().size)

        // resetSession = true clears Origin A history cleanly
        orchestrator.processUserInput(
            rawInput = "Fresh remote task",
            recentHistory = emptyList(),
            isRemoteDirective = true,
            originDeviceId = "dev_origin_a",
            resetSession = true
        )
        assertEquals(1, capturedHistories.last().size)
        assertEquals("Fresh remote task", (capturedHistories.last()[0] as LlmMessage.User).content)

        // After 5-minute TTL, Origin A history expires automatically
        nowMs += JarvisOrchestrator.REMOTE_SESSION_TTL_MS + 1_000L
        orchestrator.processUserInput(
            rawInput = "After expiry task",
            recentHistory = emptyList(),
            isRemoteDirective = true,
            originDeviceId = "dev_origin_a"
        )
        assertEquals(1, capturedHistories.last().size)
        assertEquals("After expiry task", (capturedHistories.last()[0] as LlmMessage.User).content)
    }
}
