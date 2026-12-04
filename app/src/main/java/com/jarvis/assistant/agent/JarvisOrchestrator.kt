package com.jarvis.assistant.agent

import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.services.JarvisAccessibilityService
import com.jarvis.assistant.services.UiNodeSnapshot
import com.jarvis.assistant.tools.ToolExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class OrchestratorOutcome(
    val reply: String,
    val traces: List<ToolExecutionTrace>,
    val aborted: Boolean = false,
    val replyLanguage: SpokenLanguage = SpokenLanguage.ENGLISH
)

class JarvisOrchestrator(
    private val toolExecutor: ToolExecutor,
    private val store: JarvisStore,
    private val settingsProvider: () -> JarvisSettings,
    private val telemetrySummaryProvider: () -> String,
    private val llmClientFactory: (JarvisSettings) -> LlmClient?,
    private val foregroundPackageProvider: () -> String = { JarvisAccessibilityService.currentForegroundPackage },
    private val lastScreenNodesProvider: () -> List<UiNodeSnapshot> = { JarvisAccessibilityService.lastSnapshot?.nodes.orEmpty() },
    private val onStateFeedback: (JarvisState) -> Unit = {},
    private val meshDevicesProvider: () -> List<MeshDeviceRecord> = { emptyList() },
    private val selfCapabilitiesProvider: () -> List<String> = { emptyList() },
    private val recentCrossDeviceTurnsProvider: () -> List<ConversationTurn> = { emptyList() }
) {

    private val _state = MutableStateFlow(JarvisState.IDLE)
    val state: StateFlow<JarvisState> = _state.asStateFlow()

    private val _statusDetail = MutableStateFlow("All systems standing by")
    val statusDetail: StateFlow<String> = _statusDetail.asStateFlow()

    private val _pendingConfirmation = MutableStateFlow<PendingConfirmation?>(null)
    val pendingConfirmation: StateFlow<PendingConfirmation?> = _pendingConfirmation.asStateFlow()

    private val _liveTraces = MutableStateFlow<List<ToolExecutionTrace>>(emptyList())
    val liveTraces: StateFlow<List<ToolExecutionTrace>> = _liveTraces.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val activeRuns = AtomicInteger(0)

    @Volatile
    private var confirmationDeferred: CompletableDeferred<Boolean>? = null
    private val abortFlag = AtomicBoolean(false)

    fun setStateExternal(newState: JarvisState, detail: String = newState.label) {
        _state.value = newState
        _statusDetail.value = detail
    }

    fun resetToIdle(detail: String = "Standby") {
        if (activeRuns.get() <= 0) {
            _isBusy.value = false
        }
        transition(JarvisState.IDLE, detail)
    }

    private fun enterRun() {
        activeRuns.incrementAndGet()
        _isBusy.value = true
    }

    private fun exitRun() {
        if (activeRuns.decrementAndGet() <= 0) {
            activeRuns.set(0)
            _isBusy.value = false
        }
    }

    fun resolveConfirmation(approved: Boolean) {
        val pending = confirmationDeferred
        confirmationDeferred = null
        _pendingConfirmation.value = null
        pending?.complete(approved)
    }

    fun abortCurrentTask() {
        abortFlag.set(true)
        resolveConfirmation(false)
        transition(JarvisState.IDLE, "Operation aborted by user")
    }

    fun allToolSpecs() = toolExecutor.allSpecs()

    fun buildLiveSystemPrompt(settings: JarvisSettings = settingsProvider()): String {
        val toolSpecs = toolExecutor.allSpecs()
        return JarvisPersona.buildSystemPrompt(
            settings = settings,
            telemetryContext = telemetrySummaryProvider(),
            memories = store.getMemoriesSnapshot(),
            replyLanguage = SpokenLanguage.ENGLISH,
            hasIrBlaster = toolSpecs.any { it.name == "control_ir_device" },
            pcLinked = toolSpecs.any { it.name == "pc_bridge_action" },
            selfCapabilities = selfCapabilitiesProvider(),
            meshDevices = meshDevicesProvider(),
            recentCrossDeviceTurns = recentCrossDeviceTurnsProvider(),
            forLiveAudio = true
        )
    }

    /**
     * Executes a single tool call requested by Gemini Live through the exact same Hard Safety Rails
     * (SafetyGuard + voice confirmation gate + audit log + live traces) as REST turns.
     * Always resets orchestrator state back to IDLE in `finally` so the floating ambient pill
     * never remains stuck on the last executed action.
     */
    suspend fun executeGuardedToolCallForLive(call: ToolCall): Pair<ToolResult, ToolExecutionTrace> {
        val settings = settingsProvider()
        enterRun()
        transition(JarvisState.EXECUTING, formatExecutingDetail(1, call))
        return try {
            val pair = runGuardedToolCall(call, settings)
            _liveTraces.value = _liveTraces.value + pair.second
            pair
        } finally {
            exitRun()
            transition(JarvisState.IDLE, "Standby")
        }
    }

    /**
     * Zero-repeat Tier 1B audio fallback: feeds RAM-buffered 16 kHz WAV directly into Gemini
     * (Flash-Lite / Hydrogen) when Gemini Live disconnects before emitting audio.
     */
    suspend fun processAudioInput(
        audioWav: ByteArray,
        recentHistory: List<ChatMessage>,
        fallbackLanguage: SpokenLanguage = SpokenLanguage.ENGLISH,
        onStreamingText: ((accumulated: String, delta: String, replyLanguage: SpokenLanguage) -> Unit)? = null
    ): OrchestratorOutcome {
        abortFlag.set(false)
        _liveTraces.value = emptyList()
        val settings = settingsProvider()
        val traces = mutableListOf<ToolExecutionTrace>()
        var lockedLang = when (settings.languageMode) {
            JarvisLanguageMode.ENGLISH_ONLY -> SpokenLanguage.ENGLISH
            JarvisLanguageMode.GERMAN_ONLY -> SpokenLanguage.GERMAN
            JarvisLanguageMode.BILINGUAL_EN_DE -> fallbackLanguage
        }

        enterRun()
        try {
            val llmClient = llmClientFactory(settings)
            if (llmClient == null) {
                transition(JarvisState.IDLE, "Offline Reflex Core active")
                val msg = if (lockedLang == SpokenLanguage.GERMAN) {
                    "Mein Cloud-Kern ist nicht verbunden, ${settings.userTitle}."
                } else {
                    "My cloud neural core is not connected, ${settings.userTitle}."
                }
                return OrchestratorOutcome(reply = msg, traces = traces, replyLanguage = lockedLang)
            }

            val toolSpecs = toolExecutor.allSpecs()
            val systemPrompt = JarvisPersona.buildSystemPrompt(
                settings = settings,
                telemetryContext = telemetrySummaryProvider(),
                memories = store.getMemoriesSnapshot(),
                replyLanguage = lockedLang,
                hasIrBlaster = toolSpecs.any { it.name == "control_ir_device" },
                pcLinked = toolSpecs.any { it.name == "pc_bridge_action" },
                selfCapabilities = selfCapabilitiesProvider(),
                meshDevices = meshDevicesProvider(),
                recentCrossDeviceTurns = recentCrossDeviceTurnsProvider(),
                forLiveAudio = false
            )

            val messages = mutableListOf<LlmMessage>()
            recentHistory.takeLast(12).forEach { m ->
                when (m.role) {
                    MessageRole.USER -> messages.add(LlmMessage.User(m.content))
                    MessageRole.ASSISTANT -> messages.add(LlmMessage.Assistant(m.content))
                    MessageRole.SYSTEM -> Unit
                }
            }
            val audioMsgIdx = messages.size
            messages.add(
                LlmMessage.User(
                    content = "Respond strictly in the exact language spoken in this voice recording.",
                    audioWav = audioWav
                )
            )

            val maxSteps = settings.maxAgentSteps.coerceIn(2, 20)
            for (step in 1..maxSteps) {
                if (abortFlag.get()) {
                    transition(JarvisState.IDLE, "Aborted")
                    return OrchestratorOutcome(
                        reply = if (lockedLang == SpokenLanguage.GERMAN) "Auftrag abgebrochen, ${settings.userTitle}." else "Task aborted, ${settings.userTitle}.",
                        traces = traces,
                        aborted = true,
                        replyLanguage = lockedLang
                    )
                }

                transition(JarvisState.THINKING, "Neural cycle $step/$maxSteps...")
                val tagFilter = StreamingLanguageTagFilter()
                val response = llmClient.completeStreaming(systemPrompt, messages, toolSpecs) { delta ->
                    if (!abortFlag.get() && delta.isNotEmpty()) {
                        val cleanDelta = tagFilter.push(delta)
                        if (cleanDelta.isNotEmpty()) {
                            val accText = tagFilter.cleanText()
                            tagFilter.detectedTag?.let { lockedLang = it }
                            val streamLang = when (settings.languageMode) {
                                JarvisLanguageMode.ENGLISH_ONLY -> SpokenLanguage.ENGLISH
                                JarvisLanguageMode.GERMAN_ONLY -> SpokenLanguage.GERMAN
                                JarvisLanguageMode.BILINGUAL_EN_DE -> {
                                    tagFilter.detectedTag ?: if (accText.length >= 12) {
                                        JarvisLanguageDetector.detectReplyLanguage(accText, fallback = lockedLang)
                                    } else {
                                        lockedLang
                                    }
                                }
                            }
                            onStreamingText?.invoke(accText, cleanDelta, streamLang)
                        }
                    }
                }
                val trailingFlush = tagFilter.flush()
                if (!abortFlag.get() && trailingFlush.isNotEmpty() && response.toolCalls.isEmpty()) {
                    val accText = tagFilter.cleanText()
                    tagFilter.detectedTag?.let { lockedLang = it }
                    val streamLang = when (settings.languageMode) {
                        JarvisLanguageMode.ENGLISH_ONLY -> SpokenLanguage.ENGLISH
                        JarvisLanguageMode.GERMAN_ONLY -> SpokenLanguage.GERMAN
                        JarvisLanguageMode.BILINGUAL_EN_DE -> {
                            tagFilter.detectedTag ?: JarvisLanguageDetector.detectReplyLanguage(accText, fallback = lockedLang)
                        }
                    }
                    onStreamingText?.invoke(accText, trailingFlush, streamLang)
                }

                // Strip heavy WAV payload after step 1 without causing English-only language amnesia
                if (step == 1 && audioMsgIdx < messages.size) {
                    messages[audioMsgIdx] = LlmMessage.User(
                        content = "[User spoke a voice command — reply strictly in the EXACT same language they spoke, ignoring English tool outputs]",
                        audioWav = null
                    )
                }

                if (response.toolCalls.isEmpty()) {
                    val parsed = JarvisLanguageDetector.parseLanguageTag(response.text)
                    val taggedLang = parsed.language ?: tagFilter.detectedTag
                    val defaultDone = if (lockedLang == SpokenLanguage.GERMAN) "Erledigt, ${settings.userTitle}." else "Done, ${settings.userTitle}."
                    val finalReply = parsed.text.trim().ifBlank { defaultDone }
                    val replyLang = when (settings.languageMode) {
                        JarvisLanguageMode.ENGLISH_ONLY -> SpokenLanguage.ENGLISH
                        JarvisLanguageMode.GERMAN_ONLY -> SpokenLanguage.GERMAN
                        JarvisLanguageMode.BILINGUAL_EN_DE -> {
                            taggedLang ?: JarvisLanguageDetector.detectReplyLanguage(finalReply, fallback = lockedLang)
                        }
                    }
                    transition(JarvisState.IDLE, "Standby")
                    return OrchestratorOutcome(reply = finalReply, traces = traces, replyLanguage = replyLang)
                }

                messages.add(LlmMessage.Assistant(response.text, response.toolCalls, response.rawGeminiParts))
                for (call in response.toolCalls) {
                    if (abortFlag.get()) {
                        transition(JarvisState.IDLE, "Aborted")
                        return OrchestratorOutcome(
                            reply = if (lockedLang == SpokenLanguage.GERMAN) "Vorgang gestoppt, ${settings.userTitle}." else "Operation halted, ${settings.userTitle}.",
                            traces = traces,
                            aborted = true,
                            replyLanguage = lockedLang
                        )
                    }
                    transition(JarvisState.EXECUTING, formatExecutingDetail(step, call))
                    val (result, trace) = runGuardedToolCall(call, settings)
                    traces.add(trace)
                    _liveTraces.value = traces.toList()
                    messages.add(LlmMessage.ToolOutput(call.id, call.name, result.output))
                }
            }

            transition(JarvisState.IDLE, "Max pilot steps reached")
            return OrchestratorOutcome(
                reply = if (lockedLang == SpokenLanguage.GERMAN) "Sicherheitslimit erreicht, ${settings.userTitle}." else "Maximum autonomous step limit reached, ${settings.userTitle}.",
                traces = traces,
                replyLanguage = lockedLang
            )
        } catch (ce: CancellationException) {
            transition(JarvisState.IDLE, "Cancelled")
            throw ce
        } catch (err: Throwable) {
            transition(JarvisState.IDLE, err.message ?: "Execution error")
            return OrchestratorOutcome(
                reply = if (lockedLang == SpokenLanguage.GERMAN) "Systemfehler aufgetreten, ${settings.userTitle}: ${err.message ?: "Unbekannter Fehler"}" else "I encountered a systems fault, ${settings.userTitle}: ${err.message ?: "Unknown error"}",
                traces = traces,
                replyLanguage = lockedLang
            )
        } finally {
            exitRun()
        }
    }

    suspend fun processUserInput(
        rawInput: String,
        recentHistory: List<ChatMessage>,
        detectedLanguageHint: String? = null,
        isRemoteDirective: Boolean = false,
        onStreamingText: ((accumulated: String, delta: String, replyLanguage: SpokenLanguage) -> Unit)? = null
    ): OrchestratorOutcome {
        abortFlag.set(false)
        _liveTraces.value = emptyList()
        val settings = settingsProvider()
        val traces = mutableListOf<ToolExecutionTrace>()
        val userLang = JarvisLanguageDetector.detect(
            text = rawInput,
            sttHintTag = detectedLanguageHint,
            mode = settings.languageMode
        )

        // Expand custom/built-in protocols when triggered by name or trigger phrase
        val effectiveInput = expandProtocolIfMatched(rawInput, settings)

        enterRun()
        try {
            // 1. Try fast offline Local Reflex Router when enabled or when no cloud LLM is configured.
            // Skip single-step reflexes for multi-clause/long remote mesh directives so Gemini 4 pilots every step cleanly.
            val skipReflexForComplexRemote = isRemoteDirective && (
                effectiveInput.contains(",") ||
                    effectiveInput.contains(";") ||
                    effectiveInput.length > 42
                )
            val localPlan = if (!skipReflexForComplexRemote && (settings.localReflexFirst || !settings.hasActiveCloudKey())) {
                LocalCommandRouter.match(rawInput, userLang) ?: LocalCommandRouter.match(effectiveInput, userLang)
            } else null

            if (localPlan != null) {
                transition(JarvisState.EXECUTING, "Reflex Core executing...")
                val results = mutableListOf<ToolResult>()
                for (call in localPlan.toolCalls) {
                    if (abortFlag.get()) {
                        val abortMsg = if (userLang == SpokenLanguage.GERMAN) {
                            "Vorgang abgebrochen, ${settings.userTitle}."
                        } else {
                            "Operation aborted, ${settings.userTitle}."
                        }
                        return OrchestratorOutcome(abortMsg, traces, aborted = true, replyLanguage = userLang)
                    }
                    val (result, trace) = runGuardedToolCall(call, settings)
                    traces.add(trace)
                    _liveTraces.value = traces.toList()
                    results.add(result)
                }
                val reply = localPlan.composeReply(results, settings.userTitle)
                val finalLang = JarvisLanguageDetector.detectReplyLanguage(reply, fallback = userLang)
                transition(JarvisState.IDLE, "Reflex task complete")
                return OrchestratorOutcome(reply = reply, traces = traces, replyLanguage = finalLang)
            }

            // 2. Escalate to Cloud / Local LLM Agentic Loop:
            //    - Auto-escalate deep reasoning/coding prompts to Tier 2 (Gemini 4 Neon, MEDIUM)
            //    - Auto-upgrade inbound cross-device remote directives off Flash-Lite to Gemini 4 Hydrogen (LOW)
            //      so multi-step visual screen-piloting & complex cross-device tasks match Gemini 4 Live quality.
            val escalatedToStrong = shouldAutoEscalate(effectiveInput, settings)
            val upgradedRemoteModel = isRemoteDirective &&
                !escalatedToStrong &&
                settings.provider == AiProvider.GEMINI &&
                settings.geminiModel.contains("flash-lite", ignoreCase = true)
            val turnSettings = when {
                escalatedToStrong -> settings.copy(
                    geminiModel = settings.strongModel.trim().ifBlank { GeminiModel.NEON.apiId },
                    thinkingLevel = ThinkingLevel.MEDIUM.apiValue
                )
                upgradedRemoteModel -> settings.copy(
                    geminiModel = GeminiModel.HYDROGEN.apiId,
                    thinkingLevel = ThinkingLevel.LOW.apiValue
                )
                else -> settings
            }
            val llmClient = llmClientFactory(turnSettings)
            if (llmClient == null) {
                transition(JarvisState.IDLE, "Offline Reflex Core active")
                val offlineMsg = if (userLang == SpokenLanguage.GERMAN) {
                    "Mein Cloud-Kern ist noch nicht verbunden, ${settings.userTitle}. Direkte Offline-Befehle wie Taschenlampe, Lautstärke, Helligkeit, Apps öffnen, Timer und Wecker funktionieren bereits. Hinterlege einen Gemini-API-Schlüssel in den Einstellungen für volle Intelligenz."
                } else {
                    "My cloud neural core is not connected yet, ${settings.userTitle}. " +
                        "Instant offline commands (flashlight, volume, brightness, open apps, timers, alarms, media, diagnostics, and Night/Focus/Stealth protocols) work right now. " +
                        "Add a Google Gemini key or local Ollama endpoint in the Core Settings tab to unlock full conversational intelligence and autonomous multi-step screen control."
                }
                return OrchestratorOutcome(
                    reply = offlineMsg,
                    traces = traces,
                    replyLanguage = userLang
                )
            }

            val toolSpecs = toolExecutor.allSpecs()
            val systemPrompt = JarvisPersona.buildSystemPrompt(
                settings = settings,
                telemetryContext = telemetrySummaryProvider(),
                memories = store.getMemoriesSnapshot(),
                replyLanguage = userLang,
                hasIrBlaster = toolSpecs.any { it.name == "control_ir_device" },
                pcLinked = toolSpecs.any { it.name == "pc_bridge_action" },
                selfCapabilities = selfCapabilitiesProvider(),
                meshDevices = meshDevicesProvider(),
                recentCrossDeviceTurns = recentCrossDeviceTurnsProvider()
            )
            val messages = mutableListOf<LlmMessage>()
            recentHistory.takeLast(12).forEach { m ->
                when (m.role) {
                    MessageRole.USER -> messages.add(LlmMessage.User(m.content))
                    MessageRole.ASSISTANT -> messages.add(LlmMessage.Assistant(m.content))
                    MessageRole.SYSTEM -> Unit
                }
            }
            messages.add(LlmMessage.User(effectiveInput))

            val maxSteps = if (isRemoteDirective) {
                maxOf(12, settings.maxAgentSteps).coerceIn(2, 20)
            } else {
                settings.maxAgentSteps.coerceIn(2, 20)
            }

            for (step in 1..maxSteps) {
                if (abortFlag.get()) {
                    transition(JarvisState.IDLE, "Aborted")
                    val msg = if (userLang == SpokenLanguage.GERMAN) {
                        "Auftrag abgebrochen, ${settings.userTitle}."
                    } else {
                        "Task aborted on your mark, ${settings.userTitle}."
                    }
                    return OrchestratorOutcome(msg, traces, aborted = true, replyLanguage = userLang)
                }

                val thinkingLabel = if (escalatedToStrong && step == 1) {
                    "Deep thinking (${GeminiModel.fromApiId(turnSettings.geminiModel).displayName})..."
                } else {
                    "Neural cycle $step/$maxSteps..."
                }
                transition(JarvisState.THINKING, thinkingLabel)
                val tagFilter = StreamingLanguageTagFilter()
                val response = llmClient.completeStreaming(systemPrompt, messages, toolSpecs) { delta ->
                    if (!abortFlag.get() && delta.isNotEmpty()) {
                        val cleanDelta = tagFilter.push(delta)
                        if (cleanDelta.isNotEmpty()) {
                            val accText = tagFilter.cleanText()
                            val streamLang = when (settings.languageMode) {
                                JarvisLanguageMode.ENGLISH_ONLY -> SpokenLanguage.ENGLISH
                                JarvisLanguageMode.GERMAN_ONLY -> SpokenLanguage.GERMAN
                                JarvisLanguageMode.BILINGUAL_EN_DE -> {
                                    tagFilter.detectedTag ?: if (accText.length >= 12) {
                                        JarvisLanguageDetector.detectReplyLanguage(accText, fallback = userLang)
                                    } else {
                                        userLang
                                    }
                                }
                            }
                            onStreamingText?.invoke(accText, cleanDelta, streamLang)
                        }
                    }
                }
                val trailingFlush = tagFilter.flush()
                if (!abortFlag.get() && trailingFlush.isNotEmpty() && response.toolCalls.isEmpty()) {
                    val accText = tagFilter.cleanText()
                    val streamLang = when (settings.languageMode) {
                        JarvisLanguageMode.ENGLISH_ONLY -> SpokenLanguage.ENGLISH
                        JarvisLanguageMode.GERMAN_ONLY -> SpokenLanguage.GERMAN
                        JarvisLanguageMode.BILINGUAL_EN_DE -> {
                            tagFilter.detectedTag ?: JarvisLanguageDetector.detectReplyLanguage(accText, fallback = userLang)
                        }
                    }
                    onStreamingText?.invoke(accText, trailingFlush, streamLang)
                }

                if (abortFlag.get()) {
                    transition(JarvisState.IDLE, "Aborted")
                    val msg = if (userLang == SpokenLanguage.GERMAN) {
                        "Auftrag abgebrochen, ${settings.userTitle}."
                    } else {
                        "Task aborted, ${settings.userTitle}."
                    }
                    return OrchestratorOutcome(msg, traces, aborted = true, replyLanguage = userLang)
                }

                if (response.toolCalls.isEmpty()) {
                    val defaultDone = if (userLang == SpokenLanguage.GERMAN) {
                        "Erledigt, ${settings.userTitle}."
                    } else {
                        "Done, ${settings.userTitle}."
                    }
                    val parsed = JarvisLanguageDetector.parseLanguageTag(response.text)
                    val taggedLang = parsed.language ?: tagFilter.detectedTag
                    val finalReply = parsed.text.trim().ifBlank { defaultDone }
                    val replyLang = when (settings.languageMode) {
                        JarvisLanguageMode.ENGLISH_ONLY -> SpokenLanguage.ENGLISH
                        JarvisLanguageMode.GERMAN_ONLY -> SpokenLanguage.GERMAN
                        JarvisLanguageMode.BILINGUAL_EN_DE -> {
                            taggedLang ?: JarvisLanguageDetector.detectReplyLanguage(finalReply, fallback = userLang)
                        }
                    }
                    transition(JarvisState.IDLE, "Standby")
                    return OrchestratorOutcome(reply = finalReply, traces = traces, replyLanguage = replyLang)
                }

                messages.add(LlmMessage.Assistant(response.text, response.toolCalls, response.rawGeminiParts))

                for (call in response.toolCalls) {
                    if (abortFlag.get()) {
                        transition(JarvisState.IDLE, "Aborted")
                        val msg = if (userLang == SpokenLanguage.GERMAN) {
                            "Vorgang gestoppt, ${settings.userTitle}."
                        } else {
                            "Operation halted, ${settings.userTitle}."
                        }
                        return OrchestratorOutcome(msg, traces, aborted = true, replyLanguage = userLang)
                    }
                    transition(JarvisState.EXECUTING, formatExecutingDetail(step, call))
                    val (result, trace) = runGuardedToolCall(call, settings)
                    traces.add(trace)
                    _liveTraces.value = traces.toList()
                    messages.add(
                        LlmMessage.ToolOutput(
                            toolCallId = call.id,
                            toolName = call.name,
                            output = result.output
                        )
                    )
                }
            }

            transition(JarvisState.IDLE, "Max pilot steps reached")
            val traceSummary = if (isRemoteDirective && traces.isNotEmpty()) {
                " Last actions: " + traces.takeLast(3).joinToString("; ") { "${it.toolName}: ${it.output.take(70)}" }
            } else ""
            val limitMsg = if (userLang == SpokenLanguage.GERMAN) {
                "Ich habe das Sicherheitslimit von $maxSteps Schritten erreicht, ${settings.userTitle}.$traceSummary"
            } else {
                "I reached the maximum autonomous step limit ($maxSteps) for safety, ${settings.userTitle}.$traceSummary"
            }
            return OrchestratorOutcome(
                reply = limitMsg,
                traces = traces,
                replyLanguage = userLang
            )
        } catch (ce: CancellationException) {
            transition(JarvisState.IDLE, "Cancelled")
            throw ce
        } catch (err: Throwable) {
            transition(JarvisState.IDLE, err.message ?: "Execution error")
            val errReply = if (userLang == SpokenLanguage.GERMAN) {
                "Systemfehler aufgetreten, ${settings.userTitle}: ${err.message ?: "Unbekannter Fehler"}"
            } else {
                "I encountered a systems fault, ${settings.userTitle}: ${err.message ?: "Unknown error"}"
            }
            return OrchestratorOutcome(
                reply = errReply,
                traces = traces,
                replyLanguage = userLang
            )
        } finally {
            exitRun()
        }
    }

    private suspend fun runGuardedToolCall(
        call: ToolCall,
        settings: JarvisSettings
    ): Pair<ToolResult, ToolExecutionTrace> {
        val spec = toolExecutor.findSpec(call.name)
        val assessment = SafetyGuard.assess(
            call = call,
            spec = spec,
            safetyMode = settings.safetyMode,
            foregroundPackage = foregroundPackageProvider(),
            lastNodes = lastScreenNodesProvider()
        )

        val argsStr = call.arguments.toString()
        val startMs = System.currentTimeMillis()

        if (assessment.requiresConfirmation) {
            val deferred = CompletableDeferred<Boolean>()
            confirmationDeferred = deferred
            _pendingConfirmation.value = PendingConfirmation(
                id = UUID.randomUUID().toString(),
                toolCall = call,
                riskLevel = assessment.riskLevel,
                title = assessment.title,
                detail = assessment.detail,
                reason = assessment.reason
            )
            transition(JarvisState.AWAITING_AUTH, assessment.title)
            val approved = deferred.await()
            if (!approved) {
                val deniedMsg = "Action '${call.name}' was denied by the user."
                store.logAudit(call.name, argsStr, assessment.riskLevel, approved = false, success = false, summary = deniedMsg)
                val res = ToolResult(call.id, call.name, false, deniedMsg)
                val trace = ToolExecutionTrace(call.name, argsStr.take(120), false, deniedMsg, assessment.riskLevel, System.currentTimeMillis() - startMs)
                return res to trace
            }
            transition(JarvisState.EXECUTING, "Authorized • ${call.name}")
        }

        val result = toolExecutor.execute(call)
        val elapsed = System.currentTimeMillis() - startMs
        store.logAudit(
            toolName = call.name,
            argumentsJson = argsStr,
            riskLevel = assessment.riskLevel,
            approved = true,
            success = result.success,
            summary = result.output.take(300)
        )
        val trace = ToolExecutionTrace(
            toolName = call.name,
            argumentsSummary = argsStr.take(120),
            success = result.success,
            output = result.output.take(300),
            riskLevel = assessment.riskLevel,
            durationMs = elapsed
        )
        return result to trace
    }

    private fun expandProtocolIfMatched(rawInput: String, settings: JarvisSettings): String {
        val normalized = rawInput.trim().lowercase()
            .removePrefix("hey jarvis")
            .removePrefix("jarvis")
            .removePrefix("run ")
            .removePrefix("initiate ")
            .removePrefix("activate ")
            .trim(',', '.', '!', ' ')

        val matched = store.getProtocolsSnapshot().firstOrNull { p ->
            p.triggerPhrase.equals(normalized, ignoreCase = true) ||
                p.name.equals(normalized, ignoreCase = true)
        }
        return if (matched != null && settings.hasActiveCloudKey()) matched.commandPrompt else rawInput
    }

    private fun formatExecutingDetail(step: Int, call: ToolCall): String {
        val hint = when (call.name) {
            "open_app" -> call.arguments.optString("app_name", "").trim()
                .replaceFirstChar { it.uppercase() }
                .take(14)
                .takeIf { it.isNotBlank() }
                ?.let { "Opening $it" }

            "tap_element" -> call.arguments.optString("query", "").trim()
                .take(12)
                .takeIf { it.isNotBlank() }
                ?.let { "Tapping $it" }

            "scroll_screen" -> call.arguments.optString("direction", "").trim().lowercase()
                .takeIf { it in setOf("up", "down", "left", "right") }
                ?.let { "Scrolling $it" }

            else -> null
        }
        return if (hint != null) "Step $step • $hint" else "Step $step • ${call.name}"
    }

    private fun transition(newState: JarvisState, detail: String) {
        _state.value = newState
        _statusDetail.value = detail
        onStateFeedback(newState)
    }

    companion object {
        private val complexityPatterns = listOf(
            // English deep reasoning, coding, debugging & multi-step planning
            "debug", "refactor", "architect", "architecture", "algorithm", "optimize",
            "explain in detail", "step by step", "step-by-step", "compare and contrast",
            "trade-offs", "tradeoffs", "write a script", "write code", "code review",
            "stack trace", "exception", "sql query", "regex", "derive", "prove that",
            "deep dive", "roadmap", "itinerary", "multi-step plan", "design a system",
            "kotlin", "python", "typescript", "javascript", "swift",
            // German deep reasoning, coding, debugging & multi-step planning
            "debugge", "debuggen", "refaktor", "architektur", "algorithmus", "optimiere", "optimieren",
            "ausführlich", "ausfuehrlich", "schritt für schritt", "schritt-für-schritt",
            "vergleiche", "vor- und nachteile", "schreib ein skript", "schreibe code",
            "programmiere", "analysiere", "erstelle einen plan", "reiseplan", "zeitplan",
            "erkläre mir genau", "erklaere mir genau", "fehlermeldung", "komplex"
        ).map { kw -> Regex("(^|\\b)${Regex.escape(kw)}(\\b|$)", RegexOption.IGNORE_CASE) }

        /**
         * Lightweight pre-flight complexity router: when autoEscalateStrongModel is enabled
         * and the prompt clearly requires deep reasoning, coding/debugging, or multi-step planning,
         * routes the turn directly to strongModel (default: gemini-4-neon, MEDIUM thinking).
         */
        fun shouldAutoEscalate(input: String, settings: JarvisSettings): Boolean {
            if (settings.provider != AiProvider.GEMINI) return false
            if (!settings.autoEscalateStrongModel) return false
            val targetStrong = settings.strongModel.trim().ifBlank { GeminiModel.NEON.apiId }
            val currentModel = settings.geminiModel.trim()
            if (currentModel.equals(targetStrong, ignoreCase = true) ||
                currentModel.equals(GeminiModel.CARBON.apiId, ignoreCase = true)
            ) {
                return false
            }
            val clean = input.trim()
            if (clean.length > 220) return true
            return complexityPatterns.any { it.containsMatchIn(clean) }
        }
    }
}
