package com.jarvis.assistant.agent

import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.services.JarvisAccessibilityService
import com.jarvis.assistant.services.UiNodeSnapshot
import com.jarvis.assistant.tools.ToolExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class ParkedRemoteConfirm(
    val confirmId: String,
    val toolCall: ToolCall,
    val assessment: SafetyAssessment,
    val originDeviceId: String,
    val createdAtMs: Long
)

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
    private val recentCrossDeviceTurnsProvider: () -> List<ConversationTurn> = { emptyList() },
    private val activeRemoteTargetProvider: () -> Pair<String, String>? = { null },
    private val activeUiDomainsProvider: () -> ActiveUiDomains = { ActiveUiDomains() },
    private val activeDrawingContextProvider: () -> String = { "" },
    private val clock: () -> Long = { System.currentTimeMillis() }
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

    // Per-origin rolling remote directive sessions (max 12 messages, 5 min TTL, isolated from local chat history)
    private val remoteSessions = ConcurrentHashMap<String, Pair<Long, MutableList<LlmMessage>>>()
    private val remoteSessionLock = Any()

    // 2-phase deadlock-free parked confirmations for live remote callers (60s TTL)
    private val parkedRemoteConfirms = ConcurrentHashMap<String, ParkedRemoteConfirm>()

    @Volatile
    var onSendRemoteConfirmBanner: ((confirmId: String, toolName: String, summary: String, originDeviceId: String) -> Unit)? = null

    @Volatile
    var lastAssistantReply: String = ""
        private set

    fun recordLastAssistantReply(reply: String) {
        val clean = reply.trim()
        if (clean.isNotEmpty()) {
            lastAssistantReply = clean
        }
    }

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

    fun clearRemoteSession(originDeviceId: String) {
        val key = originDeviceId.trim().ifBlank { DEFAULT_REMOTE_SESSION_KEY }
        synchronized(remoteSessionLock) {
            remoteSessions.remove(key)
        }
    }

    fun hasParkedRemoteConfirmation(confirmId: String): Boolean {
        pruneExpiredParkedConfirms(clock())
        return parkedRemoteConfirms.containsKey(confirmId.trim())
    }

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
            forLiveAudio = true,
            activeRemoteTarget = activeRemoteTargetProvider(),
            compactForLive = true,
            googleWorkspaceConnected = settings.isGoogleWorkspaceConnected(),
            spotifyConnected = settings.isSpotifyConnected(),
            activeDrawingContext = activeDrawingContextProvider()
        )
    }

    /**
     * Universal Remote Tool RPC: executes any registered local tool on behalf of a mesh peer
     * through the exact same ToolExecutor + SafetyGuard + Audit Log pipeline.
     * Always runs enterRun()/exitRun() and resets JarvisState.IDLE in finally so the ambient pill never sticks.
     */
    suspend fun executeRemoteTool(
        toolName: String,
        arguments: JSONObject,
        originDeviceId: String = "",
        liveCaller: Boolean = false
    ): Pair<Boolean, String> {
        val cleanName = toolName.trim()
        if (cleanName.isBlank()) return false to "Missing 'tool_name'."
        if (toolExecutor.findSpec(cleanName) == null) {
            return false to "Unknown tool '$cleanName'."
        }
        val settings = settingsProvider()
        val call = ToolCall(
            id = "rem_${UUID.randomUUID().toString().take(8)}",
            name = cleanName,
            arguments = arguments
        )
        enterRun()
        transition(JarvisState.EXECUTING, formatExecutingDetail(1, call))
        return try {
            val (result, trace) = runGuardedToolCall(
                call = call,
                settings = settings,
                originDeviceId = originDeviceId,
                parkIfRequiresConfirm = liveCaller
            )
            _liveTraces.value = _liveTraces.value + trace
            result.success to result.output
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            false to "Remote tool '$cleanName' failed: ${err.message ?: "unknown error"}"
        } finally {
            exitRun()
            transition(JarvisState.IDLE, "Standby")
        }
    }

    /**
     * Resolves a 2-phase parked remote confirmation (from live caller voice reply or 1-tap UI banner).
     * Executes the parked ToolCall through toolExecutor.execute + audit log on approval, or logs denial cleanly.
     */
    suspend fun resolveParkedRemoteConfirmation(
        confirmId: String,
        approved: Boolean
    ): Pair<Boolean, String> {
        val cid = confirmId.trim()
        if (cid.isBlank()) return false to "Missing confirmation ID."
        val now = clock()
        pruneExpiredParkedConfirms(now)
        val parked = parkedRemoteConfirms.remove(cid)
            ?: return false to "Confirmation '$cid' was not found or has expired."

        val argsStr = parked.toolCall.arguments.toString()
        val startMs = clock()
        enterRun()
        return try {
            if (!approved) {
                val deniedMsg = "Action '${parked.toolCall.name}' was denied by the user."
                store.logAudit(
                    toolName = parked.toolCall.name,
                    argumentsJson = argsStr,
                    riskLevel = parked.assessment.riskLevel,
                    approved = false,
                    success = false,
                    summary = deniedMsg
                )
                val trace = ToolExecutionTrace(
                    toolName = parked.toolCall.name,
                    argumentsSummary = argsStr.take(120),
                    success = false,
                    output = deniedMsg,
                    riskLevel = parked.assessment.riskLevel,
                    durationMs = (clock() - startMs).coerceAtLeast(0L)
                )
                _liveTraces.value = _liveTraces.value + trace
                false to deniedMsg
            } else {
                transition(JarvisState.EXECUTING, "Authorized • ${parked.toolCall.name}")
                val result = toolExecutor.execute(parked.toolCall)
                val elapsed = (clock() - startMs).coerceAtLeast(0L)
                store.logAudit(
                    toolName = parked.toolCall.name,
                    argumentsJson = argsStr,
                    riskLevel = parked.assessment.riskLevel,
                    approved = true,
                    success = result.success,
                    summary = result.output.take(300)
                )
                val trace = ToolExecutionTrace(
                    toolName = parked.toolCall.name,
                    argumentsSummary = argsStr.take(120),
                    success = result.success,
                    output = result.output.take(300),
                    riskLevel = parked.assessment.riskLevel,
                    durationMs = elapsed
                )
                _liveTraces.value = _liveTraces.value + trace
                result.success to result.output
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            false to "Authorized tool '${parked.toolCall.name}' threw an error: ${err.message ?: "unknown error"}"
        } finally {
            exitRun()
            transition(JarvisState.IDLE, "Standby")
        }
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

            val rawToolSpecs = toolExecutor.allSpecs()
            val toolSpecs = rawToolSpecs.map { ToolContextRouter.compactToolSpec(it) }
            val systemPrompt = JarvisPersona.buildSystemPrompt(
                settings = settings,
                telemetryContext = telemetrySummaryProvider(),
                memories = store.getMemoriesSnapshot(),
                replyLanguage = lockedLang,
                hasIrBlaster = rawToolSpecs.any { it.name == "control_ir_device" },
                pcLinked = rawToolSpecs.any { it.name == "pc_bridge_action" },
                selfCapabilities = selfCapabilitiesProvider(),
                meshDevices = meshDevicesProvider(),
                recentCrossDeviceTurns = recentCrossDeviceTurnsProvider(),
                forLiveAudio = false,
                activeRemoteTarget = activeRemoteTargetProvider(),
                googleWorkspaceConnected = settings.isGoogleWorkspaceConnected(),
                spotifyConnected = settings.isSpotifyConnected(),
                activeDrawingContext = activeDrawingContextProvider()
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

            val maxSteps = settings.maxAgentSteps.coerceIn(2, 50)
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
                    val cleanText = parsed.text.trim()
                    val finalReply = cleanText.ifBlank {
                        buildBlankResponseFallback(lockedLang, settings.userTitle, traces)
                    }
                    val replyLang = when (settings.languageMode) {
                        JarvisLanguageMode.ENGLISH_ONLY -> SpokenLanguage.ENGLISH
                        JarvisLanguageMode.GERMAN_ONLY -> SpokenLanguage.GERMAN
                        JarvisLanguageMode.BILINGUAL_EN_DE -> {
                            taggedLang ?: if (cleanText.isBlank()) {
                                lockedLang
                            } else {
                                JarvisLanguageDetector.detectReplyLanguage(finalReply, fallback = lockedLang)
                            }
                        }
                    }
                    recordLastAssistantReply(finalReply)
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
            currentCoroutineContext().ensureActive()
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
        originDeviceId: String = "",
        resetSession: Boolean = false,
        liveCaller: Boolean = false,
        onRemoteStepProgress: ((step: Int, maxSteps: Int, toolName: String, detail: String) -> Unit)? = null,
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

        val remoteSessionKey = if (isRemoteDirective) {
            originDeviceId.trim().ifBlank { DEFAULT_REMOTE_SESSION_KEY }
        } else ""
        if (isRemoteDirective && resetSession) {
            clearRemoteSession(remoteSessionKey)
        }

        enterRun()
        try {
            // 1. Try fast offline Local Reflex Router when enabled or when no cloud LLM is configured.
            // Skip single-step reflexes for multi-clause/long remote mesh directives so Gemini 4 pilots every step cleanly.
            val skipReflexForComplexRemote = isRemoteDirective && (
                effectiveInput.contains(",") ||
                    effectiveInput.contains(";") ||
                    effectiveInput.length > 42
                )
            val reflexUiDomains = activeUiDomainsProvider()
            val localPlan = if (!skipReflexForComplexRemote && (settings.localReflexFirst || !settings.hasActiveCloudKey())) {
                LocalCommandRouter.match(rawInput, userLang, reflexUiDomains)
                    ?: LocalCommandRouter.match(effectiveInput, userLang, reflexUiDomains)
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
                    if (isRemoteDirective) {
                        onRemoteStepProgress?.invoke(1, localPlan.toolCalls.size.coerceAtLeast(1), call.name, formatExecutingDetail(1, call))
                    }
                    val (result, trace) = runGuardedToolCall(
                        call = call,
                        settings = settings,
                        originDeviceId = originDeviceId,
                        parkIfRequiresConfirm = isRemoteDirective && liveCaller
                    )
                    traces.add(trace)
                    _liveTraces.value = traces.toList()
                    results.add(result)
                    if (isRemoteDirective && liveCaller && result.output.startsWith(CONFIRMATION_REQUIRED_PREFIX)) {
                        appendRemoteSessionTurn(remoteSessionKey, effectiveInput, result.output)
                        transition(JarvisState.IDLE, "Confirmation required")
                        return OrchestratorOutcome(reply = result.output, traces = traces, replyLanguage = userLang)
                    }
                }
                val reply = localPlan.composeReply(results, settings.userTitle)
                recordLastAssistantReply(reply)
                if (isRemoteDirective) {
                    appendRemoteSessionTurn(remoteSessionKey, effectiveInput, reply)
                }
                val finalLang = JarvisLanguageDetector.detectReplyLanguage(reply, fallback = userLang)
                transition(JarvisState.IDLE, "Reflex task complete")
                return OrchestratorOutcome(reply = reply, traces = traces, replyLanguage = finalLang)
            }

            val allToolSpecs = toolExecutor.allSpecs()
            val activeRemote = if (isRemoteDirective) null else activeRemoteTargetProvider()
            val uiDomains = activeUiDomainsProvider().copy(
                hasRemoteTarget = activeRemote != null,
                isRemoteDirective = isRemoteDirective
            )
            val toolRouting = ToolContextRouter.selectToolsForTurn(
                userInput = effectiveInput,
                allSpecs = allToolSpecs,
                recentHistory = recentHistory,
                uiState = uiDomains,
                compactDescriptions = true
            )

            // 2. Escalate to Cloud / Local LLM Agentic Loop via Automatic Multi-Tier ModelRouter:
            //    - FAST (primary / Flash-Lite MINIMAL) for quick everyday commands & responsive in-app piloting
            //    - DEEP (Gemini 4 Neon, MEDIUM) for coding, science, planning, complex sketches & projections
            //    - FRONTIER (Gemini 4 Carbon, MEDIUM) for formal proofs, advanced physics/math & deep system design
            //    - Remote mesh directives upgrade off Flash-Lite to Gemini 4 Hydrogen (LOW) for reliable multi-step piloting.
            val routeDecision = ModelRouter.route(effectiveInput, settings, TaskKind.CHAT)
            val currentModelClean = settings.geminiModel.trim()
            val isFlashLitePrimary = settings.provider == AiProvider.GEMINI &&
                currentModelClean.contains("flash-lite", ignoreCase = true)
            val escalatedTier = settings.provider == AiProvider.GEMINI &&
                routeDecision.tier != ModelTier.FAST &&
                !currentModelClean.equals(routeDecision.model, ignoreCase = true)
            val upgradedRemoteModel = isRemoteDirective &&
                !escalatedTier &&
                isFlashLitePrimary
            val turnSettings = when {
                escalatedTier -> settings.copy(
                    geminiModel = routeDecision.model,
                    thinkingLevel = routeDecision.thinkingLevel
                )
                upgradedRemoteModel -> settings.copy(
                    geminiModel = GeminiModel.HYDROGEN.apiId,
                    thinkingLevel = ThinkingLevel.LOW.apiValue
                )
                settings.provider == AiProvider.GEMINI && currentModelClean.contains("argon", ignoreCase = true) -> settings.copy(
                    geminiModel = routeDecision.model,
                    thinkingLevel = routeDecision.thinkingLevel
                )
                else -> settings
            }
            val activeLlmClient = llmClientFactory(turnSettings)
            if (activeLlmClient == null) {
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

            val toolSpecs = toolRouting.selectedTools
            val systemPrompt = JarvisPersona.buildSystemPrompt(
                settings = settings,
                telemetryContext = telemetrySummaryProvider(),
                memories = store.getMemoriesSnapshot(),
                replyLanguage = userLang,
                hasIrBlaster = allToolSpecs.any { it.name == "control_ir_device" },
                pcLinked = allToolSpecs.any { it.name == "pc_bridge_action" },
                selfCapabilities = selfCapabilitiesProvider(),
                meshDevices = meshDevicesProvider(),
                recentCrossDeviceTurns = recentCrossDeviceTurnsProvider(),
                activeRemoteTarget = activeRemote,
                activeDomains = toolRouting.activeDomains,
                googleWorkspaceConnected = settings.isGoogleWorkspaceConnected(),
                spotifyConnected = settings.isSpotifyConnected(),
                activeDrawingContext = activeDrawingContextProvider()
            )
            val messages = mutableListOf<LlmMessage>()
            if (isRemoteDirective) {
                messages.addAll(loadRemoteSessionMessages(remoteSessionKey))
            } else {
                recentHistory.takeLast(12).forEach { m ->
                    when (m.role) {
                        MessageRole.USER -> messages.add(LlmMessage.User(m.content))
                        MessageRole.ASSISTANT -> messages.add(LlmMessage.Assistant(m.content))
                        MessageRole.SYSTEM -> Unit
                    }
                }
            }
            messages.add(LlmMessage.User(effectiveInput))

            val maxSteps = if (isRemoteDirective) {
                maxOf(12, settings.maxAgentSteps).coerceIn(2, 50)
            } else {
                settings.maxAgentSteps.coerceIn(2, 50)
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

                val thinkingLabel = if (escalatedTier && step == 1) {
                    val tierLabel = if (routeDecision.tier == ModelTier.FRONTIER) "Frontier reasoning" else "Deep thinking"
                    "$tierLabel (${GeminiModel.fromApiId(turnSettings.geminiModel).displayName})..."
                } else {
                    "Neural cycle $step/$maxSteps..."
                }
                transition(JarvisState.THINKING, thinkingLabel)
                if (isRemoteDirective && step > 1) {
                    onRemoteStepProgress?.invoke(step, maxSteps, "thinking", "Thinking ($step/$maxSteps)")
                }
                val stepToolSpecs = if (step >= 2 &&
                    ToolDomain.SCREEN_PILOT !in toolRouting.activeDomains &&
                    shouldExpandScreenPilotForFollowUpStep(traces)
                ) {
                    val pilotNames = ToolContextRouter.DOMAIN_TOOLS[ToolDomain.SCREEN_PILOT].orEmpty()
                    val existingNames = toolSpecs.mapTo(HashSet()) { it.name }
                    val extraPilot = allToolSpecs
                        .filter { it.name in pilotNames && it.name !in existingNames }
                        .map { ToolContextRouter.compactToolSpec(it) }
                    if (extraPilot.isEmpty()) toolSpecs else toolSpecs + extraPilot
                } else {
                    toolSpecs
                }
                val tagFilter = StreamingLanguageTagFilter()
                val response = activeLlmClient.completeStreaming(systemPrompt, messages, stepToolSpecs) { delta ->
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
                    val parsed = JarvisLanguageDetector.parseLanguageTag(response.text)
                    val taggedLang = parsed.language ?: tagFilter.detectedTag
                    val cleanText = parsed.text.trim()
                    val finalReply = cleanText.ifBlank {
                        buildBlankResponseFallback(userLang, settings.userTitle, traces)
                    }
                    val replyLang = when (settings.languageMode) {
                        JarvisLanguageMode.ENGLISH_ONLY -> SpokenLanguage.ENGLISH
                        JarvisLanguageMode.GERMAN_ONLY -> SpokenLanguage.GERMAN
                        JarvisLanguageMode.BILINGUAL_EN_DE -> {
                            taggedLang ?: if (cleanText.isBlank()) {
                                userLang
                            } else {
                                JarvisLanguageDetector.detectReplyLanguage(finalReply, fallback = userLang)
                            }
                        }
                    }
                    if (isRemoteDirective) {
                        appendRemoteSessionTurn(remoteSessionKey, effectiveInput, finalReply)
                    }
                    recordLastAssistantReply(finalReply)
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
                    val execDetail = formatExecutingDetail(step, call)
                    transition(JarvisState.EXECUTING, execDetail)
                    if (isRemoteDirective) {
                        onRemoteStepProgress?.invoke(step, maxSteps, call.name, execDetail)
                    }
                    val (result, trace) = runGuardedToolCall(
                        call = call,
                        settings = settings,
                        originDeviceId = originDeviceId,
                        parkIfRequiresConfirm = isRemoteDirective && liveCaller
                    )
                    traces.add(trace)
                    _liveTraces.value = traces.toList()
                    if (isRemoteDirective && liveCaller && result.output.startsWith(CONFIRMATION_REQUIRED_PREFIX)) {
                        appendRemoteSessionTurn(remoteSessionKey, effectiveInput, result.output)
                        transition(JarvisState.IDLE, "Confirmation required")
                        return OrchestratorOutcome(reply = result.output, traces = traces, replyLanguage = userLang)
                    }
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
            if (isRemoteDirective) {
                appendRemoteSessionTurn(remoteSessionKey, effectiveInput, limitMsg)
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
            currentCoroutineContext().ensureActive()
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
        settings: JarvisSettings,
        originDeviceId: String = "",
        parkIfRequiresConfirm: Boolean = false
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
        val startMs = clock()

        if (assessment.requiresConfirmation) {
            if (parkIfRequiresConfirm) {
                val now = clock()
                pruneExpiredParkedConfirms(now)
                val confirmId = "cnf_${UUID.randomUUID().toString().take(8)}"
                parkedRemoteConfirms[confirmId] = ParkedRemoteConfirm(
                    confirmId = confirmId,
                    toolCall = call,
                    assessment = assessment,
                    originDeviceId = originDeviceId,
                    createdAtMs = now
                )
                runCatching {
                    onSendRemoteConfirmBanner?.invoke(confirmId, call.name, assessment.detail, originDeviceId)
                }
                val selfName = settings.effectiveDeviceName()
                val selfId = settings.deviceId.ifBlank { selfName }
                val confirmMsg = "$CONFIRMATION_REQUIRED_PREFIX$confirmId]: $selfName requires authorization to ${assessment.detail}. " +
                    "Ask the user; if approved call mesh_device_action(target_device='$selfId', action='confirm_action', value='$confirmId:approve') or '$confirmId:deny'."
                val res = ToolResult(call.id, call.name, false, confirmMsg)
                val trace = ToolExecutionTrace(
                    toolName = call.name,
                    argumentsSummary = argsStr.take(120),
                    success = false,
                    output = confirmMsg.take(300),
                    riskLevel = assessment.riskLevel,
                    durationMs = (clock() - startMs).coerceAtLeast(0L)
                )
                return res to trace
            }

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
                val trace = ToolExecutionTrace(call.name, argsStr.take(120), false, deniedMsg, assessment.riskLevel, (clock() - startMs).coerceAtLeast(0L))
                return res to trace
            }
            transition(JarvisState.EXECUTING, "Authorized • ${call.name}")
        }

        val result = toolExecutor.execute(call)
        val elapsed = (clock() - startMs).coerceAtLeast(0L)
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

    private fun buildBlankResponseFallback(
        lang: SpokenLanguage,
        userTitle: String,
        traces: List<ToolExecutionTrace>
    ): String {
        val lastTrace = traces.lastOrNull()
        if (lastTrace != null && !lastTrace.success) {
            val detail = lastTrace.output.trim().take(140).ifBlank { "tool '${lastTrace.toolName}' failed" }
            return if (lang == SpokenLanguage.GERMAN) {
                "Ich konnte das nicht abschließen, $userTitle: $detail"
            } else {
                "I couldn't complete that, $userTitle: $detail"
            }
        }
        return if (lang == SpokenLanguage.GERMAN) {
            "Erledigt, $userTitle."
        } else {
            "Done, $userTitle."
        }
    }

    private fun loadRemoteSessionMessages(sessionKey: String): List<LlmMessage> {
        val now = clock()
        synchronized(remoteSessionLock) {
            // Prune stale sessions
            val it = remoteSessions.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (now - entry.value.first > REMOTE_SESSION_TTL_MS) {
                    it.remove()
                }
            }
            val existing = remoteSessions[sessionKey] ?: return emptyList()
            if (now - existing.first > REMOTE_SESSION_TTL_MS) {
                remoteSessions.remove(sessionKey)
                return emptyList()
            }
            val list = existing.second
            while (list.isNotEmpty() && list.first() !is LlmMessage.User) {
                list.removeAt(0)
            }
            return list.toList()
        }
    }

    private fun appendRemoteSessionTurn(sessionKey: String, userText: String, assistantReply: String) {
        if (sessionKey.isBlank()) return
        val now = clock()
        synchronized(remoteSessionLock) {
            val prev = remoteSessions[sessionKey]
            val list = if (prev != null && (now - prev.first) <= REMOTE_SESSION_TTL_MS) {
                prev.second
            } else {
                mutableListOf()
            }
            if (userText.isNotBlank()) list.add(LlmMessage.User(userText))
            if (assistantReply.isNotBlank()) list.add(LlmMessage.Assistant(assistantReply))
            while (list.size > REMOTE_SESSION_MAX_MESSAGES) {
                list.removeAt(0)
            }
            while (list.isNotEmpty() && list.first() !is LlmMessage.User) {
                list.removeAt(0)
            }
            remoteSessions[sessionKey] = now to list
        }
    }

    private fun pruneExpiredParkedConfirms(now: Long) {
        val it = parkedRemoteConfirms.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (now - entry.value.createdAtMs > PARKED_CONFIRM_TTL_MS) {
                it.remove()
            }
        }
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
        const val REMOTE_SESSION_TTL_MS = 5L * 60L * 1000L
        const val REMOTE_SESSION_MAX_MESSAGES = 12
        const val PARKED_CONFIRM_TTL_MS = 60_000L
        const val CONFIRMATION_REQUIRED_PREFIX = "CONFIRMATION_REQUIRED [confirm_id="
        private const val DEFAULT_REMOTE_SESSION_KEY = "remote_default"

        private val CHAINED_CLAUSE_MARKERS = listOf(
            " and ", " then ", " after that ", " und ", " dann ", " danach "
        )

        private val INTERACTIVE_UI_ACTION_CUES = listOf(
            "find a ", "find the ", "find my ", "search ", "locate ", "gallery", "photos",
            "do the ", "complete the ", "finish the ", "lesson", "quiz", "scroll ",
            "tap ", "click ", "drag ", "pinch ", "zoom ", "select ", "pick ",
            "galerie", "finde ", "suche ", "lektion", "mach die ", "tipp ", "klick "
        )

        private val UI_FOLLOWUP_TRIGGER_TOOLS = setOf(
            "open_app", "open_url", "send_whatsapp", "read_screen", "locate_and_tap",
            "analyze_screen_vision", "tap_element", "type_text", "scroll_screen",
            "drag_and_drop", "touch_gesture", "global_action"
        )

        private val UI_FOLLOWUP_ERROR_HINTS = listOf(
            "tap ", "click ", "on screen", "open the app", "ui ", "button", "accessibility"
        )

        /**
         * Determines whether Step 2+ of an agentic turn actually needs all 22 `SCREEN_PILOT` UI-pilot
         * tools injected. Non-UI tool chains (Spotify, Google Workspace, Snap & File, Notes, Weather,
         * Smart Home) stay lean (~15 KB instead of ~28 KB) on their final confirmation step!
         */
        fun shouldExpandScreenPilotForFollowUpStep(traces: List<ToolExecutionTrace>): Boolean {
            if (traces.isEmpty()) return false
            return traces.any { trace ->
                if (trace.toolName in UI_FOLLOWUP_TRIGGER_TOOLS) return@any true
                if (trace.output.contains("CURRENT SCREEN", ignoreCase = true)) return@any true
                if (!trace.success) {
                    val lowOut = trace.output.lowercase()
                    if (UI_FOLLOWUP_ERROR_HINTS.any { lowOut.contains(it) }) return@any true
                }
                false
            }
        }

        /**
         * Determines whether a turn on `gemini-3.5-flash-lite` should upgrade to fast
         * `gemini-4-hydrogen (LOW)` for reliable multi-step UI navigation and intent comprehension,
         * while keeping simple 1-step chat/tool turns on `flash-lite`.
         */
        fun shouldUpgradeFlashLiteForAgenticTurn(
            input: String,
            activeDomains: Set<ToolDomain> = emptySet(),
            isRemoteDirective: Boolean = false,
            autoEscalateEnabled: Boolean = true
        ): Boolean {
            if (isRemoteDirective) return true
            if (!autoEscalateEnabled) return false
            val low = input.trim().lowercase()
            if (low.isEmpty()) return false
            if (CHAINED_CLAUSE_MARKERS.any { low.contains(it) }) return true
            if (ToolDomain.SCREEN_PILOT in activeDomains && INTERACTIVE_UI_ACTION_CUES.any { low.contains(it) }) {
                return true
            }
            return false
        }

        /**
         * Pre-flight complexity check backed by [ModelRouter]: returns true when the turn will
         * automatically escalate beyond the user's fast primary model to DEEP (Gemini 4 Neon)
         * or FRONTIER (Gemini 4 Carbon).
         */
        fun shouldAutoEscalate(input: String, settings: JarvisSettings): Boolean {
            if (settings.provider != AiProvider.GEMINI) return false
            if (!settings.autoEscalateStrongModel) return false
            val decision = ModelRouter.route(input, settings, TaskKind.CHAT)
            if (decision.tier == ModelTier.FAST) return false
            return !settings.geminiModel.trim().equals(decision.model, ignoreCase = true)
        }
    }
}
