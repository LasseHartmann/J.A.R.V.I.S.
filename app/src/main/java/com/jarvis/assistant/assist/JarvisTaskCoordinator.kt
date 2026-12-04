package com.jarvis.assistant.assist

import android.util.Log
import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.ChatMessage
import com.jarvis.assistant.agent.JarvisLanguageDetector
import com.jarvis.assistant.agent.JarvisOrchestrator
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.JarvisState
import com.jarvis.assistant.agent.MessageRole
import com.jarvis.assistant.agent.PendingConfirmation
import com.jarvis.assistant.agent.SpokenLanguage
import com.jarvis.assistant.data.JarvisRepository
import com.jarvis.assistant.data.SecureSettingsStore
import com.jarvis.assistant.voice.GeminiLiveClient
import com.jarvis.assistant.voice.JarvisSpeechOptions
import com.jarvis.assistant.voice.JarvisVoiceEngine
import com.jarvis.assistant.voice.LiveSessionConfig
import com.jarvis.assistant.voice.SentenceChunker
import com.jarvis.assistant.voice.StarkCue
import com.jarvis.assistant.voice.StarkSoundEffects
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

interface OverlaySessionHandle {
    fun isOverlayVisible(): Boolean
    fun dismissForScreenPilot()
    fun onDirectiveStreamingCaption(text: String, audioStarted: Boolean)
    fun onStreamingSpeechComplete(finalReply: String, shouldExitImmediately: Boolean)
    fun onDirectiveReplyReady(reply: String, shouldExitImmediately: Boolean, replyLanguage: SpokenLanguage)
    fun onDirectiveAborted()
    fun onVoiceConfirmationPrompt(pending: PendingConfirmation, language: SpokenLanguage)
    fun onLiveStateUpdate(state: JarvisState, tag: String, primary: String, secondary: String) {}
}

/**
 * Application-scoped voice directive coordinator.
 * Survives hiding the VoiceInteractionSession / AssistActivity overlay so multi-step
 * Accessibility phone piloting (e.g. "Open WhatsApp and open the chat with Thomas")
 * runs cleanly with zero overlay occlusion, then speaks the final reply aloud.
 */
class JarvisTaskCoordinator(
    private val orchestrator: JarvisOrchestrator,
    private val repository: JarvisRepository,
    private val settingsStore: SecureSettingsStore,
    private val voiceEngine: JarvisVoiceEngine,
    private val soundEffects: StarkSoundEffects,
    private val geminiLiveClient: GeminiLiveClient = GeminiLiveClient()
) {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val isLiveVoiceActive: StateFlow<Boolean> = geminiLiveClient.isActive
    val liveRmsLevel: StateFlow<Float> = geminiLiveClient.rmsLevel

    @Volatile
    private var activeOverlay: OverlaySessionHandle? = null

    @Volatile
    private var activeTaskJob: Job? = null

    private val _taskActive = MutableStateFlow(false)
    val taskActive: StateFlow<Boolean> = _taskActive.asStateFlow()

    @Volatile
    var lastSpokenLanguage: SpokenLanguage = SpokenLanguage.ENGLISH
        private set

    private val _overlayVisible = MutableStateFlow(false)
    val overlayVisible: StateFlow<Boolean> = _overlayVisible.asStateFlow()

    private val _headlessSpeechActive = MutableStateFlow(false)
    val headlessSpeechActive: StateFlow<Boolean> = _headlessSpeechActive.asStateFlow()

    @Volatile
    var onCancelPropagateToPc: (() -> Unit)? = null

    @Volatile
    var onInterceptRemoteConfirmation: ((PendingConfirmation) -> Boolean)? = null

    @Volatile
    var onTurnCompleted: ((userText: String, assistantReply: String) -> Unit)? = null

    private val exitAfterTools = setOf(
        "open_app", "navigate_to", "send_whatsapp", "play_music", "switch_spotify_device",
        "analyze_screen_vision", "alexa_app_command", "open_url", "web_search", "open_system_panel",
        "make_call", "global_action", "locate_and_tap", "read_screen", "tap_element", "tap_coordinates", "type_text", "scroll_screen"
    )

    init {
        appScope.launch {
            orchestrator.pendingConfirmation.collectLatest { pending ->
                if (pending != null) {
                    handleConfirmationRequest(pending)
                }
            }
        }
    }

    fun attachOverlay(handle: OverlaySessionHandle) {
        activeOverlay = handle
        _overlayVisible.value = true
        _headlessSpeechActive.value = false
    }

    fun detachOverlay(handle: OverlaySessionHandle) {
        if (activeOverlay === handle) {
            activeOverlay = null
            _overlayVisible.value = false
        }
    }

    fun isTaskActive(): Boolean = activeTaskJob?.isActive == true

    fun isLiveVoiceEligible(settings: JarvisSettings = settingsStore.current()): Boolean =
        settings.provider == AiProvider.GEMINI &&
            settings.liveVoiceModeEnabled &&
            settings.geminiApiKey.isNotBlank() &&
            settings.ttsEnabled

    /**
     * Runs a Gemini 4 Live (~0.39s WebSocket) bidirectional speech-to-speech voice turn.
     * - Streams 16 kHz mic audio in, plays 24 kHz StarkVoiceDsp audio out with instant barge-in.
     * - Executes curated core/mesh + deep_think_specialist (Gemini 4 Neon) tool calls through Hard Safety Rails.
     * - If Live fails before emitting audio:
     *   - When speech was already captured, transparently runs Tier 1B REST audio fallback (zero repeat!).
     *   - Otherwise invokes [onFallbackToStt] seamlessly so standard STT + Tier 0/1B takes over.
     */
    fun startLiveVoiceSession(onFallbackToStt: () -> Unit) {
        activeTaskJob?.cancel()
        geminiLiveClient.stop()
        voiceEngine.stopSpeaking()
        voiceEngine.stopListening()
        voiceEngine.stopCancelMonitor()

        val settingsSnapshot = settingsStore.current()
        if (!isLiveVoiceEligible(settingsSnapshot)) {
            onFallbackToStt()
            return
        }

        _taskActive.value = true
        activeTaskJob = appScope.launch {
            try {
                val liveConfig = LiveSessionConfig(
                    apiKey = settingsSnapshot.geminiApiKey,
                    preferredModel = settingsSnapshot.liveVoiceModel,
                    voiceName = settingsSnapshot.voiceProfile.geminiVoiceName,
                    systemPrompt = orchestrator.buildLiveSystemPrompt(settingsSnapshot),
                    tools = orchestrator.allToolSpecs(),
                    intercomDspEnabled = settingsSnapshot.intercomDspEnabled
                )

                val result = geminiLiveClient.runVoiceSession(
                    config = liveConfig,
                    onStateChanged = { st, detail ->
                        appScope.launch {
                            val tag = when (st) {
                                JarvisState.LISTENING -> "Listening"
                                JarvisState.SPEAKING -> "Jarvis"
                                JarvisState.EXECUTING -> "Working"
                                JarvisState.AWAITING_AUTH -> "Confirmation"
                                else -> "Thinking"
                            }
                            val secondary = if (st == JarvisState.EXECUTING) {
                                detail.substringAfter("•").trim().replace('_', ' ').replaceFirstChar { it.uppercase() }
                            } else ""
                            activeOverlay?.takeIf { it.isOverlayVisible() }
                                ?.onLiveStateUpdate(st, tag, "", secondary)
                        }
                    },
                    onInputTranscript = { transcript ->
                        appScope.launch {
                            activeOverlay?.takeIf { it.isOverlayVisible() }
                                ?.onLiveStateUpdate(JarvisState.LISTENING, "Listening", transcript, "")
                        }
                    },
                    onOutputTranscript = { replyText ->
                        appScope.launch {
                            activeOverlay?.takeIf { it.isOverlayVisible() }
                                ?.onDirectiveStreamingCaption(replyText, audioStarted = true)
                        }
                    },
                    onExecuteTool = { call ->
                        orchestrator.executeGuardedToolCallForLive(call)
                    }
                )

                if (result.aborted) {
                    soundEffects.play(StarkCue.ABORT)
                    activeOverlay?.onDirectiveAborted()
                    return@launch
                }

                if (result.handledByLive) {
                    val userText = result.userTranscript.ifBlank { "[Voice]" }
                    val assistantText = result.assistantTranscript
                    if (result.userTranscript.isNotBlank()) {
                        repository.addMessage(ChatMessage(role = MessageRole.USER, content = result.userTranscript))
                    }
                    if (assistantText.isNotBlank()) {
                        lastSpokenLanguage = JarvisLanguageDetector.detectReplyLanguage(assistantText, fallback = lastSpokenLanguage)
                        repository.addMessage(
                            ChatMessage(
                                role = MessageRole.ASSISTANT,
                                content = assistantText,
                                traces = result.traces
                            )
                        )
                        onTurnCompleted?.invoke(userText, assistantText)
                    }
                    soundEffects.play(StarkCue.DONE)
                    val usedScreenOrApp = result.traces.any { it.toolName in exitAfterTools && it.success }
                    val ov = activeOverlay
                    if (ov != null && ov.isOverlayVisible()) {
                        ov.onStreamingSpeechComplete(assistantText, usedScreenOrApp)
                    }
                    return@launch
                }

                // Live failed before emitting audio — transparent zero-repeat Tier 1B fallback!
                Log.i(TAG, "Gemini Live fallback triggered: ${result.fallbackReason ?: "unavailable"}")
                val bufferedWav = result.bufferedMicWav
                if (bufferedWav != null && bufferedWav.isNotEmpty()) {
                    _taskActive.value = false
                    submitBufferedAudioFallback(bufferedWav)
                } else {
                    _taskActive.value = false
                    onFallbackToStt()
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                geminiLiveClient.stop()
                throw ce
            } finally {
                _taskActive.value = false
                _headlessSpeechActive.value = false
                orchestrator.resetToIdle()
            }
        }
    }

    /**
     * Feeds RAM-buffered 16 kHz WAV audio directly into Tier 1B Gemini + Gemini 3.8 Neural TTS
     * when Gemini Live drops after speech began, so the user never has to repeat themselves.
     */
    fun submitBufferedAudioFallback(audioWav: ByteArray) {
        activeTaskJob?.cancel()
        val settingsSnapshot = settingsStore.current()
        _taskActive.value = true
        voiceEngine.startCancelMonitor(settingsSnapshot.languageMode) {
            triggerInstantVoiceCancel()
        }
        activeTaskJob = appScope.launch {
            val streamLock = Any()
            var streamSession: JarvisVoiceEngine.SpeechStreamSession? = null
            val sentenceChunker = SentenceChunker()
            var streamExitImmediately = false
            var streamFinalReply = ""
            var streamAudioStarted = false

            try {
                val history = repository.messages.value
                val outcome = orchestrator.processAudioInput(
                    audioWav = audioWav,
                    recentHistory = history,
                    fallbackLanguage = lastSpokenLanguage,
                    onStreamingText = { accumulated, delta, streamLang ->
                        val started = synchronized(streamLock) { streamAudioStarted }
                        appScope.launch {
                            activeOverlay?.takeIf { it.isOverlayVisible() }
                                ?.onDirectiveStreamingCaption(accumulated, started)
                        }
                        val s = settingsStore.current()
                        if (!s.ttsEnabled) return@processAudioInput
                        synchronized(streamLock) {
                            val readySentences = sentenceChunker.append(delta)
                            if (readySentences.isEmpty()) return@synchronized
                            val session = streamSession ?: run {
                                if (activeOverlay?.isOverlayVisible() != true) {
                                    _headlessSpeechActive.value = true
                                }
                                voiceEngine.openSpeechStream(
                                    options = buildSpeechOptions(s, language = streamLang),
                                    onAudioStarted = {
                                        val caption = synchronized(streamLock) {
                                            streamAudioStarted = true
                                            streamFinalReply.ifBlank { accumulated }
                                        }
                                        activeOverlay?.takeIf { it.isOverlayVisible() }
                                            ?.onDirectiveStreamingCaption(caption, audioStarted = true)
                                    },
                                    onAllFinished = {
                                        _headlessSpeechActive.value = false
                                        voiceEngine.stopCancelMonitor()
                                        val (replySnap, exitSnap) = synchronized(streamLock) {
                                            streamFinalReply to streamExitImmediately
                                        }
                                        activeOverlay?.takeIf { it.isOverlayVisible() }
                                            ?.onStreamingSpeechComplete(replySnap, exitSnap)
                                    }
                                ).also { streamSession = it }
                            }
                            readySentences.forEach { session.enqueueSentence(it) }
                        }
                    }
                )
                lastSpokenLanguage = outcome.replyLanguage
                repository.addMessage(
                    ChatMessage(role = MessageRole.ASSISTANT, content = outcome.reply, traces = outcome.traces)
                )
                if (!outcome.aborted) {
                    onTurnCompleted?.invoke("[Voice]", outcome.reply)
                }

                val usedScreenOrApp = outcome.traces.any { it.toolName in exitAfterTools && it.success }
                val overlay = activeOverlay
                if (outcome.aborted) {
                    voiceEngine.stopCancelMonitor()
                    synchronized(streamLock) { streamSession?.cancel() }
                    _headlessSpeechActive.value = false
                    soundEffects.play(StarkCue.ABORT)
                    overlay?.onDirectiveAborted()
                    return@launch
                }

                soundEffects.play(StarkCue.DONE)
                val activeStream = synchronized(streamLock) { streamSession }
                if (activeStream != null) {
                    val started = synchronized(streamLock) {
                        streamFinalReply = outcome.reply
                        streamExitImmediately = usedScreenOrApp
                        sentenceChunker.flush()?.let { activeStream.enqueueSentence(it) }
                        streamAudioStarted
                    }
                    overlay?.takeIf { it.isOverlayVisible() }?.onDirectiveStreamingCaption(outcome.reply, started)
                    activeStream.finish()
                } else if (overlay != null && overlay.isOverlayVisible()) {
                    overlay.onDirectiveReplyReady(outcome.reply, usedScreenOrApp, outcome.replyLanguage)
                } else {
                    val s = settingsStore.current()
                    if (s.ttsEnabled) {
                        _headlessSpeechActive.value = true
                        voiceEngine.speak(
                            text = outcome.reply,
                            options = buildSpeechOptions(s, language = outcome.replyLanguage),
                            onFinished = {
                                _headlessSpeechActive.value = false
                                voiceEngine.stopCancelMonitor()
                            }
                        )
                    } else {
                        voiceEngine.stopCancelMonitor()
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                voiceEngine.stopCancelMonitor()
                synchronized(streamLock) { streamSession?.cancel() }
                _headlessSpeechActive.value = false
                throw ce
            } finally {
                _taskActive.value = false
                if (!voiceEngine.isSpeaking.value && !_headlessSpeechActive.value) {
                    voiceEngine.stopCancelMonitor()
                }
            }
        }
    }

    /**
     * Called by screen/app tools before inspecting or tapping the phone.
     * Hides the full-screen Jarvis overlay without cancelling the running task,
     * giving Android WindowManager time to restore the target app to interactive accessibility windows.
     */
    suspend fun dismissOverlayForScreenPilot() {
        val handle = activeOverlay ?: return
        if (!handle.isOverlayVisible()) {
            _overlayVisible.value = false
            return
        }
        Log.i(TAG, "Dismissing Jarvis overlay cleanly so underlying app is unobstructed for Accessibility pilot")
        withContext(Dispatchers.Main.immediate) {
            handle.dismissForScreenPilot()
        }
        // Detach immediately and allow WindowManager to recompute interactive A11yWindow regions
        if (activeOverlay === handle) {
            activeOverlay = null
        }
        _overlayVisible.value = false
        delay(340L)
    }

    fun submitSpokenDirective(spoken: String, detectedLanguageHint: String? = null) {
        activeTaskJob?.cancel()
        val settingsSnapshot = settingsStore.current()
        val langHint = detectedLanguageHint ?: voiceEngine.lastDetectedLanguageTag
        lastSpokenLanguage = JarvisLanguageDetector.detect(
            text = spoken,
            sttHintTag = langHint,
            mode = settingsSnapshot.languageMode,
            fallback = lastSpokenLanguage
        )
        repository.addMessage(ChatMessage(role = MessageRole.USER, content = spoken))

        _taskActive.value = true
        // Arm instant voice "cancel" / "stop" / "abbrechen" kill-switch across THINKING, EXECUTING, and SPEAKING!
        voiceEngine.startCancelMonitor(settingsSnapshot.languageMode) {
            triggerInstantVoiceCancel()
        }
        activeTaskJob = appScope.launch {
            val streamLock = Any()
            var streamSession: JarvisVoiceEngine.SpeechStreamSession? = null
            val sentenceChunker = SentenceChunker()
            var streamExitImmediately = false
            var streamFinalReply = ""
            var streamAudioStarted = false

            try {
                val history = repository.messages.value.dropLast(1)
                val outcome = orchestrator.processUserInput(
                    rawInput = spoken,
                    recentHistory = history,
                    detectedLanguageHint = langHint,
                    onStreamingText = { accumulated, delta, streamLang ->
                        val started = synchronized(streamLock) { streamAudioStarted }
                        appScope.launch {
                            activeOverlay?.takeIf { it.isOverlayVisible() }
                                ?.onDirectiveStreamingCaption(accumulated, started)
                        }

                        val s = settingsStore.current()
                        if (!s.ttsEnabled) return@processUserInput

                        synchronized(streamLock) {
                            val readySentences = sentenceChunker.append(delta)
                            if (readySentences.isEmpty()) return@synchronized

                            val session = streamSession ?: run {
                                val overlayCurrentlyVisible = activeOverlay?.isOverlayVisible() == true
                                if (!overlayCurrentlyVisible) {
                                    _headlessSpeechActive.value = true
                                }
                                voiceEngine.openSpeechStream(
                                    options = buildSpeechOptions(s, language = streamLang),
                                    onAudioStarted = {
                                        val caption = synchronized(streamLock) {
                                            streamAudioStarted = true
                                            streamFinalReply.ifBlank { accumulated }
                                        }
                                        activeOverlay?.takeIf { it.isOverlayVisible() }
                                            ?.onDirectiveStreamingCaption(caption, audioStarted = true)
                                    },
                                    onAllFinished = {
                                        _headlessSpeechActive.value = false
                                        voiceEngine.stopCancelMonitor()
                                        val (replySnap, exitSnap) = synchronized(streamLock) {
                                            streamFinalReply to streamExitImmediately
                                        }
                                        val ov = activeOverlay
                                        if (ov != null && ov.isOverlayVisible()) {
                                            ov.onStreamingSpeechComplete(replySnap, exitSnap)
                                        }
                                    }
                                ).also { streamSession = it }
                            }
                            readySentences.forEach { session.enqueueSentence(it) }
                        }
                    }
                )
                lastSpokenLanguage = outcome.replyLanguage

                repository.addMessage(
                    ChatMessage(
                        role = MessageRole.ASSISTANT,
                        content = outcome.reply,
                        traces = outcome.traces
                    )
                )

                if (!outcome.aborted) {
                    onTurnCompleted?.invoke(spoken, outcome.reply)
                }

                val usedScreenOrApp = outcome.traces.any { it.toolName in exitAfterTools && it.success }
                val overlay = activeOverlay

                if (outcome.aborted) {
                    voiceEngine.stopCancelMonitor()
                    synchronized(streamLock) { streamSession?.cancel() }
                    _headlessSpeechActive.value = false
                    soundEffects.play(StarkCue.ABORT)
                    overlay?.onDirectiveAborted()
                    return@launch
                }

                soundEffects.play(StarkCue.DONE)
                val activeStream = synchronized(streamLock) { streamSession }
                if (activeStream != null) {
                    // Streamed sentence TTS already running — flush final fragment and finish cleanly!
                    val started = synchronized(streamLock) {
                        streamFinalReply = outcome.reply
                        streamExitImmediately = usedScreenOrApp
                        sentenceChunker.flush()?.let { activeStream.enqueueSentence(it) }
                        streamAudioStarted
                    }
                    if (overlay != null && overlay.isOverlayVisible()) {
                        overlay.onDirectiveStreamingCaption(outcome.reply, started)
                    }
                    activeStream.finish()
                } else if (overlay != null && overlay.isOverlayVisible()) {
                    overlay.onDirectiveReplyReady(
                        reply = outcome.reply,
                        shouldExitImmediately = usedScreenOrApp,
                        replyLanguage = outcome.replyLanguage
                    )
                } else {
                    // Overlay already hid for screen piloting — stream final J.A.R.V.I.S. reply over the target app!
                    val settings = settingsStore.current()
                    if (settings.ttsEnabled) {
                        _headlessSpeechActive.value = true
                        voiceEngine.speak(
                            text = outcome.reply,
                            options = buildSpeechOptions(settings, language = outcome.replyLanguage),
                            onFinished = {
                                _headlessSpeechActive.value = false
                                voiceEngine.stopCancelMonitor()
                            }
                        )
                    } else {
                        voiceEngine.stopCancelMonitor()
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                voiceEngine.stopCancelMonitor()
                synchronized(streamLock) { streamSession?.cancel() }
                _headlessSpeechActive.value = false
                throw ce
            } finally {
                _taskActive.value = false
                if (!voiceEngine.isSpeaking.value && !_headlessSpeechActive.value) {
                    voiceEngine.stopCancelMonitor()
                }
            }
        }
    }

    fun abortActiveTask() {
        geminiLiveClient.stop()
        voiceEngine.stopCancelMonitor()
        _taskActive.value = false
        _headlessSpeechActive.value = false
        orchestrator.abortCurrentTask()
        activeTaskJob?.cancel()
        activeTaskJob = null
    }

    fun triggerInstantVoiceCancel(fromRemote: Boolean = false) {
        Log.i(TAG, "Instant voice cancel kill-switch engaged (fromRemote=$fromRemote)!")
        geminiLiveClient.stop()
        voiceEngine.stopCancelMonitor()
        voiceEngine.stopSpeaking()
        abortActiveTask()
        soundEffects.play(StarkCue.ABORT)
        activeOverlay?.onDirectiveAborted()
        if (!fromRemote) {
            onCancelPropagateToPc?.invoke()
        }
    }

    /**
     * Speaks a confirmation prompt on the phone for a sensitive action requested on the linked Windows PC
     * (e.g. phone told PC to run PowerShell or shut down) and returns true if the user approves verbally.
     */
    suspend fun promptRemoteConfirmation(toolName: String, summary: String): Boolean {
        val settings = settingsStore.current()
        val lang = JarvisLanguageDetector.detect(summary, mode = settings.languageMode, fallback = lastSpokenLanguage)
        val prompt = if (lang == SpokenLanguage.GERMAN) {
            "PC-Bestätigung erforderlich: $summary. Soll ich fortfahren, ${settings.userTitle}?"
        } else {
            "PC authorization required: $summary. Shall I proceed, ${settings.userTitle}?"
        }
        val decision = kotlinx.coroutines.CompletableDeferred<Boolean>()
        soundEffects.play(StarkCue.AUTH_ALERT)
        withContext(Dispatchers.Main.immediate) {
            voiceEngine.stopCancelMonitor()
            voiceEngine.speak(
                text = prompt,
                options = buildSpeechOptions(settings, instantLocal = false, language = lang),
                onFinished = {
                    if (decision.isCompleted) return@speak
                    soundEffects.play(StarkCue.WAKE)
                    voiceEngine.startListening(
                        languageMode = settings.languageMode,
                        onFinalResult = { spoken ->
                            val approved = VoiceCommandClassifier.parseConfirmation(spoken) ?: false
                            if (!decision.isCompleted) decision.complete(approved)
                        },
                        onError = {
                            if (!decision.isCompleted) decision.complete(false)
                        }
                    )
                }
            )
        }
        return kotlinx.coroutines.withTimeoutOrNull(22_000L) { decision.await() } ?: false
    }

    private fun handleConfirmationRequest(pending: PendingConfirmation) {
        if (onInterceptRemoteConfirmation?.invoke(pending) == true) {
            Log.i(TAG, "Confirmation '${pending.toolCall.name}' forwarded to linked Windows laptop")
            return
        }
        voiceEngine.stopCancelMonitor()
        val lang = lastSpokenLanguage
        val overlay = activeOverlay
        if (overlay != null && overlay.isOverlayVisible()) {
            overlay.onVoiceConfirmationPrompt(pending, lang)
            return
        }
        // Headless voice-only confirmation while piloting an app underneath — uses neural Gemini J.A.R.V.I.S. voice
        val settings = settingsStore.current()
        val prompt = buildConfirmationPrompt(pending, settings.userTitle, lang)
        voiceEngine.speak(
            text = prompt,
            options = buildSpeechOptions(settings, instantLocal = false, language = lang),
            onFinished = {
                if (orchestrator.pendingConfirmation.value == null) return@speak
                soundEffects.play(StarkCue.WAKE)
                voiceEngine.startListening(
                    languageMode = settings.languageMode,
                    onFinalResult = { spoken ->
                        val approved = VoiceCommandClassifier.parseConfirmation(spoken) ?: false
                        orchestrator.resolveConfirmation(approved)
                    },
                    onError = {
                        orchestrator.resolveConfirmation(false)
                    }
                )
            }
        )
    }

    fun buildConfirmationPrompt(
        pending: PendingConfirmation,
        userTitle: String,
        language: SpokenLanguage = lastSpokenLanguage
    ): String = formatConfirmationPrompt(pending.detail, userTitle, language)

    fun buildSpeechOptions(
        s: JarvisSettings,
        instantLocal: Boolean = false,
        language: SpokenLanguage = lastSpokenLanguage
    ): JarvisSpeechOptions = JarvisSpeechOptions(
        geminiApiKey = s.geminiApiKey,
        neuralVoiceEnabled = s.neuralJarvisVoice,
        neuralVoiceName = s.voiceProfile.geminiVoiceName,
        intercomDspEnabled = s.intercomDspEnabled,
        speechRate = s.ttsSpeechRate,
        pitch = s.ttsPitch,
        preferInstantLocal = instantLocal,
        language = language
    )

    companion object {
        private const val TAG = "JarvisCoordinator"

        fun formatConfirmationPrompt(
            rawDetail: String,
            userTitle: String,
            language: SpokenLanguage = SpokenLanguage.ENGLISH
        ): String {
            val detail = rawDetail.trim()
            if (language == SpokenLanguage.GERMAN) {
                val dePhrase = when {
                    detail.startsWith("Tap '") && detail.endsWith("'") ->
                        "${detail.removePrefix("Tap '").removeSuffix("'")} antippen"
                    detail.startsWith("Tap ") ->
                        "${detail.removePrefix("Tap ")} antippen"
                    detail.startsWith("Dial ") ->
                        "${detail.removePrefix("Dial ")} anrufen"
                    detail.startsWith("To ") ->
                        "diese Nachricht senden"
                    detail.startsWith("Reply:") ->
                        "diese Antwort senden"
                    detail.startsWith("Enable ") ->
                        "${detail.removePrefix("Enable ")} aktivieren"
                    detail.startsWith("Disable ") ->
                        "${detail.removePrefix("Disable ")} deaktivieren"
                    detail.isNotBlank() ->
                        detail
                    else ->
                        "diese Aktion ausführen"
                }
                return "Soll ich $dePhrase, $userTitle?"
            }

            val phrase = when {
                detail.startsWith("Tap '") && detail.endsWith("'") ->
                    "tapping ${detail.removePrefix("Tap '").removeSuffix("'")}"
                detail.startsWith("Tap ") ->
                    "tapping ${detail.removePrefix("Tap ")}"
                detail.startsWith("Dial ") ->
                    "calling ${detail.removePrefix("Dial ")}"
                detail.startsWith("To ") ->
                    "sending that message"
                detail.startsWith("Reply:") ->
                    "sending that reply"
                detail.startsWith("Enable ") ->
                    "enabling ${detail.removePrefix("Enable ")}"
                detail.startsWith("Disable ") ->
                    "disabling ${detail.removePrefix("Disable ")}"
                detail.isNotBlank() ->
                    detail.replaceFirstChar { it.lowercase() }
                else ->
                    "this action"
            }
            return "Confirm $phrase, $userTitle?"
        }
    }
}
