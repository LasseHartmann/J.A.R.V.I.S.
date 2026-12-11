package com.jarvis.assistant.assist

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.ChatMessage
import com.jarvis.assistant.agent.JarvisLanguageDetector
import com.jarvis.assistant.agent.JarvisLanguageMode
import com.jarvis.assistant.agent.JarvisOrchestrator
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.JarvisState
import com.jarvis.assistant.agent.MeshDeviceRecord
import com.jarvis.assistant.agent.MessageRole
import com.jarvis.assistant.agent.PendingConfirmation
import com.jarvis.assistant.agent.SpokenLanguage
import com.jarvis.assistant.data.JarvisRepository
import com.jarvis.assistant.data.SecureSettingsStore
import com.jarvis.assistant.link.JarvisPcLinkClient
import com.jarvis.assistant.voice.GeminiLiveClient
import com.jarvis.assistant.voice.JarvisSpeechOptions
import com.jarvis.assistant.voice.JarvisVoiceEngine
import com.jarvis.assistant.voice.LiveSessionConfig
import com.jarvis.assistant.voice.SentenceChunker
import com.jarvis.assistant.voice.StarkCue
import com.jarvis.assistant.voice.StarkSoundEffects
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

data class ActiveRemoteTarget(
    val deviceId: String,
    val displayName: String,
    val updatedAtMs: Long
)

data class RemoteConfirmationBanner(
    val confirmId: String,
    val fromDeviceId: String,
    val fromDeviceName: String,
    val toolName: String,
    val summary: String,
    val twoPhase: Boolean = false
)

object RemoteControlPolicy {
    const val IDLE_TIMEOUT_MS = 600_000L // 10 minutes

    private val exitPhrases = listOf(
        "stop controlling",
        "switch back",
        "exit remote",
        "leave remote",
        "end remote",
        "back to this phone",
        "back to this device",
        "control this phone",
        "zurück zu diesem gerät",
        "zurueck zu diesem geraet",
        "zurück zu diesem handy",
        "fernsteuerung beenden",
        "fernsteuerung stoppen",
        "remote beenden"
    )

    fun isQuickExitCommand(spoken: String): Boolean {
        val norm = spoken.trim().lowercase()
            .removePrefix("hey jarvis")
            .removePrefix("ok jarvis")
            .removePrefix("okay jarvis")
            .removePrefix("hallo jarvis")
            .removePrefix("jarvis")
            .trim(',', '.', '!', '?', ' ')
        if (norm.isBlank()) return false
        return exitPhrases.any { norm.contains(it) }
    }

    fun isExpired(target: ActiveRemoteTarget, nowMs: Long = System.currentTimeMillis()): Boolean =
        (nowMs - target.updatedAtMs) >= IDLE_TIMEOUT_MS
}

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
    private val geminiLiveClient: GeminiLiveClient = GeminiLiveClient(),
    private val appContext: Context? = null
) {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val wifiLockGuard = Any()
    private var activeWifiLock: WifiManager.WifiLock? = null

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

    init {
        appScope.launch {
            combine(_taskActive, _headlessSpeechActive, voiceEngine.isSpeaking) { active, headless, speaking ->
                active || headless || speaking
            }.distinctUntilChanged().collectLatest { keepElevated ->
                syncActiveWifiLock(keepElevated)
            }
        }
    }

    private fun syncActiveWifiLock(active: Boolean) {
        val ctx = appContext ?: return
        if (active) {
            com.jarvis.assistant.services.JarvisActiveTaskService.start(ctx)
        } else {
            com.jarvis.assistant.services.JarvisActiveTaskService.stop(ctx)
        }
        synchronized(wifiLockGuard) {
            runCatching {
                if (active) {
                    val lock = activeWifiLock ?: run {
                        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                            ?: return@runCatching
                        wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Jarvis:ActiveTaskWifi")
                            .apply { setReferenceCounted(false) }
                            .also { activeWifiLock = it }
                    }
                    if (!lock.isHeld) {
                        lock.acquire()
                    }
                } else {
                    activeWifiLock?.let { lock ->
                        if (lock.isHeld) lock.release()
                    }
                }
            }
        }
    }

    private val _liveVoiceState = MutableStateFlow(JarvisState.IDLE)
    val liveVoiceState: StateFlow<JarvisState> = _liveVoiceState.asStateFlow()

    private val _liveVoiceDetail = MutableStateFlow("")
    val liveVoiceDetail: StateFlow<String> = _liveVoiceDetail.asStateFlow()

    private val _liveUserTranscript = MutableStateFlow("")
    val liveUserTranscript: StateFlow<String> = _liveUserTranscript.asStateFlow()

    private val _liveReplyPreview = MutableStateFlow("")
    val liveReplyPreview: StateFlow<String> = _liveReplyPreview.asStateFlow()

    @Volatile
    private var headlessSessionActive = false
    @Volatile
    private var headlessSessionContext: Context? = null
    @Volatile
    private var headlessPartialJob: Job? = null

    private val _activeRemoteTarget = MutableStateFlow<ActiveRemoteTarget?>(null)
    val activeRemoteTarget: StateFlow<ActiveRemoteTarget?> = _activeRemoteTarget.asStateFlow()

    private val _remoteConfirmBanner = MutableStateFlow<RemoteConfirmationBanner?>(null)
    val remoteConfirmBanner: StateFlow<RemoteConfirmationBanner?> = _remoteConfirmBanner.asStateFlow()

    @Volatile
    private var pendingRemoteConfirmDeferred: CompletableDeferred<Boolean>? = null
    @Volatile
    private var twoPhaseBannerExpiryJob: Job? = null

    @Volatile
    var pcLinkClientProvider: (() -> JarvisPcLinkClient?) = { null }

    @Volatile
    var onCancelPropagateToPc: (() -> Unit)? = null

    @Volatile
    var onInterceptRemoteConfirmation: ((PendingConfirmation) -> Boolean)? = null

    @Volatile
    var onTurnCompleted: ((userText: String, assistantReply: String) -> Unit)? = null

    @Volatile
    var onWakePrewarm: (() -> Unit)? = null

    private val exitAfterTools = setOf(
        "end_conversation",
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

    fun setRemoteControlTarget(deviceId: String, displayName: String) {
        val cleanId = deviceId.trim()
        val cleanName = displayName.trim().ifBlank { cleanId }
        if (cleanId.isBlank()) {
            clearRemoteControlTarget()
            return
        }
        _activeRemoteTarget.value = ActiveRemoteTarget(
            deviceId = cleanId,
            displayName = cleanName,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    fun clearRemoteControlTarget() {
        _activeRemoteTarget.value = null
    }

    fun currentActiveRemoteTargetOrClear(nowMs: Long = System.currentTimeMillis()): ActiveRemoteTarget? {
        val current = _activeRemoteTarget.value ?: return null
        if (RemoteControlPolicy.isExpired(current, nowMs)) {
            _activeRemoteTarget.value = null
            return null
        }
        return current
    }

    fun showTwoPhaseRemoteConfirmBanner(
        confirmId: String,
        fromDeviceId: String,
        fromDeviceName: String,
        toolName: String,
        summary: String
    ) {
        twoPhaseBannerExpiryJob?.cancel()
        val banner = RemoteConfirmationBanner(
            confirmId = confirmId,
            fromDeviceId = fromDeviceId,
            fromDeviceName = fromDeviceName.ifBlank { "Mesh Device" },
            toolName = toolName,
            summary = summary,
            twoPhase = true
        )
        _remoteConfirmBanner.value = banner
        soundEffects.play(StarkCue.AUTH_ALERT)
        twoPhaseBannerExpiryJob = appScope.launch {
            delay(JarvisOrchestrator.PARKED_CONFIRM_TTL_MS)
            if (_remoteConfirmBanner.value?.confirmId == confirmId) {
                _remoteConfirmBanner.value = null
            }
        }
    }

    fun dismissRemoteConfirmBannerIfMatches(confirmId: String) {
        val cid = confirmId.trim()
        if (cid.isNotBlank() && _remoteConfirmBanner.value?.confirmId == cid) {
            twoPhaseBannerExpiryJob?.cancel()
            _remoteConfirmBanner.value = null
        }
    }

    /**
     * Handles 1-tap Approve / Deny on the Android UI Remote Confirmation Banner.
     * Supports BOTH blocking `confirm_prompt` and 2-phase parked live confirmations.
     */
    fun resolveRemoteConfirmBanner(approved: Boolean) {
        val banner = _remoteConfirmBanner.value ?: return
        twoPhaseBannerExpiryJob?.cancel()
        _remoteConfirmBanner.value = null

        if (!banner.twoPhase) {
            pendingRemoteConfirmDeferred?.complete(approved)
            voiceEngine.stopSpeaking()
            voiceEngine.stopListening()
            return
        }

        // 2-phase parked confirmation: relay confirm_action directly back to the peer
        val client = pcLinkClientProvider() ?: return
        val target = client.meshDevices.value.firstOrNull { it.deviceId == banner.fromDeviceId }
            ?: MeshDeviceRecord(
                deviceId = banner.fromDeviceId,
                displayName = banner.fromDeviceName,
                online = true
            )
        val verb = if (approved) "approve" else "deny"
        appScope.launch {
            val payload = JSONObject()
                .put("confirm_id", banner.confirmId)
                .put("approved", approved)
                .put("value", "${banner.confirmId}:$verb")
            client.executeActionOnDevice(target, "confirm_action", payload)
        }
    }

    fun speakRemoteReply(reply: String, language: SpokenLanguage) {
        val s = settingsStore.current()
        if (!s.jarvisEnabled || !s.ttsEnabled || reply.isBlank()) return
        appScope.launch {
            _headlessSpeechActive.value = true
            voiceEngine.speak(
                text = reply,
                options = buildSpeechOptions(s, language = language),
                onFinished = {
                    _headlessSpeechActive.value = false
                }
            )
        }
    }

    /**
     * Runs a complete 100% headless voice turn directly on Xiaomi HyperIsland / Android 17 Live Updates
     * with ZERO frosted blur and ZERO J.A.R.V.I.S. ball overlay (used whenever the user is inside an app
     * or on the lock screen with HyperIsland active).
     */
    fun startHeadlessVoiceSession(
        context: Context,
        initialCommand: String? = null,
        languageHint: String? = null
    ) {
        val appCtx = context.applicationContext
        val settings = settingsStore.current()
        if (!settings.jarvisEnabled) return

        activeOverlay?.takeIf { it.isOverlayVisible() }?.dismissForScreenPilot()
        activeOverlay = null
        _overlayVisible.value = false

        headlessSessionContext = appCtx
        headlessSessionActive = true
        _liveUserTranscript.value = ""
        _liveReplyPreview.value = ""
        _liveVoiceDetail.value = ""

        triggerHeadlessWakeHaptic(appCtx)
        soundEffects.play(StarkCue.WAKE)
        onWakePrewarm?.invoke()

        if (!initialCommand.isNullOrBlank()) {
            _liveUserTranscript.value = initialCommand.trim()
            submitSpokenDirective(initialCommand, languageHint)
            return
        }

        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            headlessSessionActive = false
            val msg = "Microphone access is required, ${settings.userTitle}. Open Jarvis settings to enable it."
            _liveReplyPreview.value = msg
            if (settings.ttsEnabled) {
                _headlessSpeechActive.value = true
                voiceEngine.speak(
                    text = msg,
                    options = buildSpeechOptions(settings, language = SpokenLanguage.ENGLISH),
                    onFinished = {
                        _headlessSpeechActive.value = false
                        _liveReplyPreview.value = ""
                    }
                )
            }
            return
        }

        beginHeadlessVoiceListening(appCtx, isFollowUp = false)
    }

    private fun beginHeadlessVoiceListening(context: Context, isFollowUp: Boolean) {
        val settings = settingsStore.current()
        if (!settings.jarvisEnabled) {
            headlessSessionActive = false
            return
        }
        headlessSessionContext = context.applicationContext
        headlessSessionActive = true
        _liveUserTranscript.value = ""
        _liveReplyPreview.value = ""

        if (isLiveVoiceEligible(settings)) {
            startLiveVoiceSession(
                onFallbackToStt = {
                    if (headlessSessionActive && activeOverlay?.isOverlayVisible() != true) {
                        beginHeadlessStandardStt(context, isFollowUp = isFollowUp)
                    }
                }
            )
            return
        }

        beginHeadlessStandardStt(context, isFollowUp = isFollowUp)
    }

    private fun beginHeadlessStandardStt(context: Context, isFollowUp: Boolean) {
        val settings = settingsStore.current()
        headlessPartialJob?.cancel()
        headlessPartialJob = appScope.launch {
            voiceEngine.partialTranscript.collectLatest { partial ->
                if (!headlessSessionActive || activeOverlay?.isOverlayVisible() == true) return@collectLatest
                if (partial.isNotBlank() && voiceEngine.isListening.value) {
                    if (VoiceCommandClassifier.isQuickCancelPhrase(partial)) {
                        headlessSessionActive = false
                        voiceEngine.stopListening()
                        triggerInstantVoiceCancel()
                        return@collectLatest
                    }
                    _liveUserTranscript.value = partial.trim()
                }
            }
        }

        voiceEngine.startListening(
            languageMode = settings.languageMode,
            onFinalResult = { spoken ->
                headlessPartialJob?.cancel()
                headlessPartialJob = null
                if (!headlessSessionActive || activeOverlay?.isOverlayVisible() == true) return@startListening
                if (VoiceCommandClassifier.isDismissCommand(spoken)) {
                    headlessSessionActive = false
                    _liveUserTranscript.value = ""
                    soundEffects.play(StarkCue.ABORT)
                } else {
                    _liveUserTranscript.value = spoken.trim()
                    submitSpokenDirective(
                        spoken = spoken,
                        detectedLanguageHint = voiceEngine.lastDetectedLanguageTag
                    )
                }
            },
            onError = {
                headlessPartialJob?.cancel()
                headlessPartialJob = null
                headlessSessionActive = false
                _liveUserTranscript.value = ""
            }
        )
    }

    private fun maybeContinueHeadlessFollowUp(shouldEndSession: Boolean) {
        if (!headlessSessionActive || activeOverlay?.isOverlayVisible() == true) return
        val settings = settingsStore.current()
        val ctx = headlessSessionContext
        if (!shouldEndSession && settings.jarvisEnabled && settings.continuousConversation && ctx != null) {
            appScope.launch {
                delay(280L)
                if (headlessSessionActive && activeOverlay?.isOverlayVisible() != true && !isTaskActive()) {
                    beginHeadlessVoiceListening(ctx, isFollowUp = true)
                }
            }
        } else {
            headlessSessionActive = false
            _liveUserTranscript.value = ""
            _liveReplyPreview.value = ""
        }
    }

    private fun triggerHeadlessWakeHaptic(context: Context) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(VibrationEffect.createOneShot(24L, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    fun isLiveVoiceEligible(settings: JarvisSettings = settingsStore.current()): Boolean =
        settings.provider == AiProvider.GEMINI &&
            settings.liveVoiceModeEnabled &&
            settings.geminiApiKey.isNotBlank() &&
            settings.ttsEnabled &&
            !settings.hasDistinctBilingualVoices()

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
        onWakePrewarm?.invoke()

        _taskActive.value = true
        activeTaskJob = appScope.launch {
            var handedOffToFallback = false
            try {
                val liveVoiceLang = if (settingsSnapshot.languageMode == JarvisLanguageMode.GERMAN_ONLY) {
                    SpokenLanguage.GERMAN
                } else {
                    SpokenLanguage.ENGLISH
                }
                val liveLangCode = if (liveVoiceLang == SpokenLanguage.GERMAN) "de-DE" else "en-GB"
                val liveConfig = LiveSessionConfig(
                    apiKey = settingsSnapshot.geminiApiKey,
                    preferredModel = settingsSnapshot.liveVoiceModel,
                    voiceName = settingsSnapshot.resolveVoiceForLanguage(liveVoiceLang).geminiVoiceName,
                    languageCode = liveLangCode,
                    systemPrompt = orchestrator.buildLiveSystemPrompt(settingsSnapshot),
                    tools = orchestrator.allToolSpecs(),
                    intercomDspEnabled = settingsSnapshot.intercomDspEnabled
                )

                val result = geminiLiveClient.runVoiceSession(
                    config = liveConfig,
                    onStateChanged = { st, detail ->
                        appScope.launch {
                            _liveVoiceState.value = st
                            _liveVoiceDetail.value = detail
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
                            if (transcript.isNotBlank()) {
                                _liveUserTranscript.value = transcript.trim()
                            }
                            activeOverlay?.takeIf { it.isOverlayVisible() }
                                ?.onLiveStateUpdate(JarvisState.LISTENING, "Listening", transcript, "")
                        }
                    },
                    onOutputTranscript = { replyText ->
                        appScope.launch {
                            if (replyText.isNotBlank()) {
                                _liveReplyPreview.value = replyText.trim()
                            }
                            activeOverlay?.takeIf { it.isOverlayVisible() }
                                ?.onDirectiveStreamingCaption(replyText, audioStarted = true)
                        }
                    },
                    onExecuteTool = { call ->
                        orchestrator.executeGuardedToolCallForLive(call)
                    }
                )

                if (result.aborted) {
                    headlessSessionActive = false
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
                    val shouldEndSession = usedScreenOrApp ||
                        result.traces.any { it.toolName == "end_conversation" } ||
                        VoiceCommandClassifier.isConversationEndingPhrase(userText)
                    val ov = activeOverlay
                    if (ov != null && ov.isOverlayVisible()) {
                        ov.onStreamingSpeechComplete(assistantText, shouldEndSession)
                    } else {
                        maybeContinueHeadlessFollowUp(shouldEndSession)
                    }
                    return@launch
                }

                // Live failed or emitted a silent empty turnComplete — transparent zero-repeat Tier 1B fallback!
                val capturedTranscript = result.userTranscript.trim()
                val bufferedWav = result.bufferedMicWav
                Log.i(
                    TAG,
                    "Gemini Live fallback triggered: ${result.fallbackReason ?: "unavailable"} " +
                        "(transcript=${capturedTranscript.length}ch, wav=${bufferedWav?.size ?: 0}B)"
                )
                // Cleanly release Live state & job handle BEFORE launching fallback so our finally block
                // never clobbers the newly spawned Tier 1B task!
                handedOffToFallback = true
                _liveVoiceState.value = JarvisState.IDLE
                _liveVoiceDetail.value = ""
                _taskActive.value = false
                activeTaskJob = null
                when {
                    capturedTranscript.isNotBlank() -> {
                        submitSpokenDirective(capturedTranscript)
                    }
                    bufferedWav != null && bufferedWav.isNotEmpty() -> {
                        submitBufferedAudioFallback(bufferedWav)
                    }
                    else -> {
                        onFallbackToStt()
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                geminiLiveClient.stop()
                throw ce
            } finally {
                if (!handedOffToFallback) {
                    _taskActive.value = false
                    _headlessSpeechActive.value = false
                    _liveVoiceState.value = JarvisState.IDLE
                    _liveVoiceDetail.value = ""
                    orchestrator.resetToIdle()
                }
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
            val sentenceChunker = SentenceChunker(firstClauseEarlyFlush = true)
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
                            if (accumulated.isNotBlank()) {
                                _liveReplyPreview.value = accumulated.trim()
                            }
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
                val shouldEndSession = usedScreenOrApp ||
                    outcome.traces.any { it.toolName == "end_conversation" }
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
                        streamExitImmediately = shouldEndSession
                        sentenceChunker.flush()?.let { activeStream.enqueueSentence(it) }
                        streamAudioStarted
                    }
                    overlay?.takeIf { it.isOverlayVisible() }?.onDirectiveStreamingCaption(outcome.reply, started)
                    activeStream.finish()
                } else if (overlay != null && overlay.isOverlayVisible()) {
                    overlay.onDirectiveReplyReady(outcome.reply, shouldEndSession, outcome.replyLanguage)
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

        // Remote Control Mode: quick-exit or direct transparent proxy to the selected mesh peer!
        val activeRemote = currentActiveRemoteTargetOrClear()
        if (activeRemote != null) {
            if (RemoteControlPolicy.isQuickExitCommand(spoken)) {
                clearRemoteControlTarget()
                val exitReply = if (lastSpokenLanguage == SpokenLanguage.GERMAN) {
                    "Fernsteuerung beendet. Zurück auf diesem Gerät, ${settingsSnapshot.userTitle}."
                } else {
                    "Exited Remote Control Mode. Switched back to this device, ${settingsSnapshot.userTitle}."
                }
                repository.addMessage(ChatMessage(role = MessageRole.ASSISTANT, content = exitReply))
                soundEffects.play(StarkCue.DONE)
                val ov = activeOverlay
                if (ov != null && ov.isOverlayVisible()) {
                    ov.onDirectiveReplyReady(exitReply, shouldExitImmediately = false, replyLanguage = lastSpokenLanguage)
                } else if (settingsSnapshot.ttsEnabled) {
                    _headlessSpeechActive.value = true
                    voiceEngine.speak(
                        text = exitReply,
                        options = buildSpeechOptions(settingsSnapshot, language = lastSpokenLanguage),
                        onFinished = { _headlessSpeechActive.value = false }
                    )
                }
                return
            }

            val client = pcLinkClientProvider()
            if (client != null) {
                _activeRemoteTarget.value = activeRemote.copy(updatedAtMs = System.currentTimeMillis())
                _taskActive.value = true
                voiceEngine.startCancelMonitor(settingsSnapshot.languageMode) {
                    triggerInstantVoiceCancel()
                }
                activeTaskJob = appScope.launch {
                    try {
                        orchestrator.setStateExternal(JarvisState.EXECUTING, "Remote • ${activeRemote.displayName}")
                        val targetRec = client.meshDevices.value.firstOrNull { it.deviceId == activeRemote.deviceId }
                            ?: MeshDeviceRecord(
                                deviceId = activeRemote.deviceId,
                                displayName = activeRemote.displayName,
                                online = true
                            )
                        val payload = JSONObject()
                            .put("directive", spoken)
                            .put("value", spoken)
                            .put("live_caller", false)
                        val relayRes = client.executeActionOnDevice(targetRec, "run_directive", payload)
                        val replyText = relayRes.output.ifBlank {
                            if (relayRes.success) "Done on ${activeRemote.displayName}, ${settingsSnapshot.userTitle}."
                            else "${activeRemote.displayName} could not complete that request, ${settingsSnapshot.userTitle}."
                        }
                        val replyLang = JarvisLanguageDetector.detectReplyLanguage(replyText, fallback = lastSpokenLanguage)
                        lastSpokenLanguage = replyLang
                        repository.addMessage(ChatMessage(role = MessageRole.ASSISTANT, content = replyText))
                        onTurnCompleted?.invoke(spoken, replyText)
                        soundEffects.play(StarkCue.DONE)
                        val shouldEndRemote = VoiceCommandClassifier.isConversationEndingPhrase(spoken)
                        val ov = activeOverlay
                        if (ov != null && ov.isOverlayVisible()) {
                            ov.onDirectiveReplyReady(replyText, shouldExitImmediately = shouldEndRemote, replyLanguage = replyLang)
                        } else if (settingsStore.current().ttsEnabled) {
                            _headlessSpeechActive.value = true
                            voiceEngine.speak(
                                text = replyText,
                                options = buildSpeechOptions(settingsStore.current(), language = replyLang),
                                onFinished = {
                                    _headlessSpeechActive.value = false
                                    voiceEngine.stopCancelMonitor()
                                }
                            )
                        } else {
                            voiceEngine.stopCancelMonitor()
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        voiceEngine.stopCancelMonitor()
                        _headlessSpeechActive.value = false
                        throw ce
                    } finally {
                        orchestrator.resetToIdle()
                        _taskActive.value = false
                        if (!voiceEngine.isSpeaking.value && !_headlessSpeechActive.value) {
                            voiceEngine.stopCancelMonitor()
                        }
                    }
                }
                return
            }
        }

        _taskActive.value = true
        // Arm instant voice "cancel" / "stop" / "abbrechen" kill-switch across THINKING, EXECUTING, and SPEAKING!
        voiceEngine.startCancelMonitor(settingsSnapshot.languageMode) {
            triggerInstantVoiceCancel()
        }
        activeTaskJob = appScope.launch {
            val streamLock = Any()
            var streamSession: JarvisVoiceEngine.SpeechStreamSession? = null
            val sentenceChunker = SentenceChunker(firstClauseEarlyFlush = true)
            var streamExitImmediately = VoiceCommandClassifier.isConversationEndingPhrase(spoken)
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
                            if (accumulated.isNotBlank()) {
                                _liveReplyPreview.value = accumulated.trim()
                            }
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
                                        _liveReplyPreview.value = ""
                                        voiceEngine.stopCancelMonitor()
                                        val (replySnap, exitSnap) = synchronized(streamLock) {
                                            streamFinalReply to streamExitImmediately
                                        }
                                        val ov = activeOverlay
                                        if (ov != null && ov.isOverlayVisible()) {
                                            ov.onStreamingSpeechComplete(replySnap, exitSnap)
                                        } else {
                                            maybeContinueHeadlessFollowUp(exitSnap)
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
                val shouldEndSession = usedScreenOrApp ||
                    outcome.traces.any { it.toolName == "end_conversation" } ||
                    VoiceCommandClassifier.isConversationEndingPhrase(spoken)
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
                        streamExitImmediately = shouldEndSession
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
                        shouldExitImmediately = shouldEndSession,
                        replyLanguage = outcome.replyLanguage
                    )
                } else {
                    // Overlay already hid for screen piloting or headless HyperIsland turn — speak final reply!
                    val settings = settingsStore.current()
                    _liveReplyPreview.value = outcome.reply.trim()
                    if (settings.ttsEnabled) {
                        _headlessSpeechActive.value = true
                        voiceEngine.speak(
                            text = outcome.reply,
                            options = buildSpeechOptions(settings, language = outcome.replyLanguage),
                            onFinished = {
                                _headlessSpeechActive.value = false
                                _liveReplyPreview.value = ""
                                voiceEngine.stopCancelMonitor()
                                maybeContinueHeadlessFollowUp(shouldEndSession)
                            }
                        )
                    } else {
                        voiceEngine.stopCancelMonitor()
                        maybeContinueHeadlessFollowUp(shouldEndSession)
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
        headlessPartialJob?.cancel()
        headlessPartialJob = null
        headlessSessionActive = false
        geminiLiveClient.stop()
        voiceEngine.stopCancelMonitor()
        _taskActive.value = false
        _headlessSpeechActive.value = false
        _liveVoiceState.value = JarvisState.IDLE
        _liveVoiceDetail.value = ""
        _liveUserTranscript.value = ""
        _liveReplyPreview.value = ""
        orchestrator.abortCurrentTask()
        activeTaskJob?.cancel()
        activeTaskJob = null
    }

    /**
     * Immediately halts all active voice sessions, TTS playback, STT listening,
     * pending confirmation prompts, and any visible assist overlay when Master Power is switched OFF.
     */
    fun cancelAllForPowerOff() {
        geminiLiveClient.stop()
        voiceEngine.stopCancelMonitor()
        voiceEngine.stopListening()
        voiceEngine.stopSpeaking()
        twoPhaseBannerExpiryJob?.cancel()
        twoPhaseBannerExpiryJob = null
        _remoteConfirmBanner.value = null
        pendingRemoteConfirmDeferred?.let { deferred ->
            if (!deferred.isCompleted) deferred.complete(false)
        }
        pendingRemoteConfirmDeferred = null
        abortActiveTask()
        orchestrator.resetToIdle()
        val ov = activeOverlay
        if (ov != null) {
            appScope.launch {
                runCatching { ov.onDirectiveAborted() }
            }
        }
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
     * Speaks a confirmation prompt AND displays a 1-tap Approve/Deny banner in the Android UI
     * for a sensitive action requested on a remote mesh peer. Whichever resolves first (tap or voice) wins.
     */
    suspend fun promptRemoteConfirmation(
        toolName: String,
        summary: String,
        confirmId: String = "",
        fromDeviceId: String = "",
        fromDeviceName: String = "Mesh Device"
    ): Boolean {
        val settings = settingsStore.current()
        val peerLabel = fromDeviceName.trim().ifBlank { "Mesh Device" }
        val lang = JarvisLanguageDetector.detect(summary, mode = settings.languageMode, fallback = lastSpokenLanguage)
        val prompt = if (lang == SpokenLanguage.GERMAN) {
            "Bestätigung für $peerLabel erforderlich: $summary. Soll ich fortfahren, ${settings.userTitle}?"
        } else {
            "Authorization required on $peerLabel: $summary. Shall I proceed, ${settings.userTitle}?"
        }
        val decision = CompletableDeferred<Boolean>()
        pendingRemoteConfirmDeferred = decision
        _remoteConfirmBanner.value = RemoteConfirmationBanner(
            confirmId = confirmId,
            fromDeviceId = fromDeviceId,
            fromDeviceName = peerLabel,
            toolName = toolName,
            summary = summary,
            twoPhase = false
        )
        soundEffects.play(StarkCue.AUTH_ALERT)
        return try {
            // If Gemini Live voice is currently active, keep mic conflict-free and let the user use the 1-tap UI banner
            if (!isLiveVoiceActive.value) {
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
            }
            withTimeoutOrNull(22_000L) { decision.await() } ?: false
        } finally {
            if (pendingRemoteConfirmDeferred === decision) {
                pendingRemoteConfirmDeferred = null
            }
            if (_remoteConfirmBanner.value?.confirmId == confirmId && _remoteConfirmBanner.value?.twoPhase == false) {
                _remoteConfirmBanner.value = null
            }
        }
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
        neuralVoiceName = s.resolveVoiceForLanguage(language).geminiVoiceName,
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
