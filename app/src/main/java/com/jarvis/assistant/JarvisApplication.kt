package com.jarvis.assistant

import android.app.Application
import android.content.Context
import com.jarvis.assistant.agent.ActiveUiDomains
import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.GeminiLlmClient
import com.jarvis.assistant.agent.JarvisOrchestrator
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.JarvisState
import com.jarvis.assistant.agent.LlmClient
import com.jarvis.assistant.agent.OpenAiCompatibleLlmClient
import com.jarvis.assistant.agent.TokenUsageTracker
import com.jarvis.assistant.assist.ImageCanvasManager
import com.jarvis.assistant.assist.JarvisAmbientIndicator
import com.jarvis.assistant.assist.JarvisHyperIslandController
import com.jarvis.assistant.assist.JarvisTaskCoordinator
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.assist.NotesManager
import com.jarvis.assistant.assist.WebAppWindowManager
import com.jarvis.assistant.data.JarvisDatabaseHelper
import com.jarvis.assistant.data.JarvisRepository
import com.jarvis.assistant.data.SecureSettingsStore
import com.jarvis.assistant.device.DeviceTelemetryMonitor
import com.jarvis.assistant.device.InstalledAppsRepository
import com.jarvis.assistant.integrations.GoogleDriveNotesSync
import com.jarvis.assistant.integrations.GoogleWorkspaceClient
import com.jarvis.assistant.integrations.OAuthLoopbackManager
import com.jarvis.assistant.integrations.SpotifyClient
import com.jarvis.assistant.link.JarvisPcLinkClient
import com.jarvis.assistant.services.JarvisTileService
import com.jarvis.assistant.services.JarvisWakeWordService
import com.jarvis.assistant.services.ReminderScheduler
import com.jarvis.assistant.tools.ToolRegistry
import com.jarvis.assistant.voice.GeminiLiveClient
import com.jarvis.assistant.voice.JarvisVoiceEngine
import com.jarvis.assistant.voice.StarkCue
import com.jarvis.assistant.voice.StarkSoundEffects
import com.jarvis.assistant.widget.JarvisHudWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class JarvisAppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastTelemetryRefreshMs = AtomicLong(0L)
    private val lastGeminiPrewarmMs = AtomicLong(0L)

    /**
     * Shared singleton HTTP/2 OkHttpClient reused across all Gemini REST LLM turns
     * and Gemini Neural TTS streams to eliminate cold DNS + TCP + TLS handshakes.
     */
    val sharedGeminiHttpClient: OkHttpClient = buildSharedGeminiHttpClient()

    val settingsStore = SecureSettingsStore(appContext)
    val dbHelper = JarvisDatabaseHelper(appContext)
    val repository = JarvisRepository(dbHelper)
    val telemetryMonitor = DeviceTelemetryMonitor(appContext)
    val installedAppsRepository = InstalledAppsRepository(appContext)
    val soundEffects = StarkSoundEffects { settingsStore.current().soundEffectsEnabled }
    val voiceEngine = JarvisVoiceEngine(appContext, sharedGeminiHttpClient = sharedGeminiHttpClient)
    val geminiLiveClient = GeminiLiveClient()
    val visualOverlayManager = JarvisVisualOverlayManager(settingsStore)
    val imageCanvasManager = ImageCanvasManager(appContext = appContext, settingsStore = settingsStore)
    val webAppWindowManager = WebAppWindowManager(appContext = appContext, settingsStore = settingsStore)
    val notesManager = NotesManager(store = repository, appContext = appContext, settingsStore = settingsStore)

    // Google Workspace (Free Personal Suite + Drive Notes Sync) & Spotify PKCE Integrations (v6.7.0)
    val oauthLoopbackManager = OAuthLoopbackManager(httpClient = sharedGeminiHttpClient)
    val googleWorkspaceClient = GoogleWorkspaceClient(
        settingsProvider = { settingsStore.current() },
        httpClient = sharedGeminiHttpClient,
        oauthManager = oauthLoopbackManager
    )
    val googleDriveNotesSync = GoogleDriveNotesSync(
        googleClient = googleWorkspaceClient,
        store = repository,
        settingsProvider = { settingsStore.current() }
    )
    val spotifyClient = SpotifyClient(
        settingsProvider = { settingsStore.current() },
        onRefreshTokenRotated = { newRefreshToken ->
            val prev = settingsStore.current()
            settingsStore.update { it.copy(spotifyRefreshToken = newRefreshToken) }
            val next = settingsStore.current()
            if (::pcLinkClient.isInitialized) {
                pcLinkClient.onLocalSettingsChanged(prev, next)
            }
        },
        httpClient = sharedGeminiHttpClient,
        oauthManager = oauthLoopbackManager
    )

    lateinit var taskCoordinator: JarvisTaskCoordinator
        private set

    lateinit var ambientIndicator: JarvisAmbientIndicator
        private set

    lateinit var hyperIslandController: JarvisHyperIslandController
        private set

    lateinit var pcLinkClient: JarvisPcLinkClient
        private set

    val toolRegistry = ToolRegistry(
        context = appContext,
        appsRepo = installedAppsRepository,
        telemetryMonitor = telemetryMonitor,
        store = repository,
        settingsProvider = { settingsStore.current() },
        prepareScreenForPilot = {
            if (::taskCoordinator.isInitialized) {
                taskCoordinator.dismissOverlayForScreenPilot()
            }
        },
        pcBaseUrlProvider = {
            if (::pcLinkClient.isInitialized) pcLinkClient.resolveActiveBaseUrl()
            else settingsStore.current().pcBridgeUrl
        },
        meshClientProvider = {
            if (::pcLinkClient.isInitialized) pcLinkClient else null
        },
        isLiveVoiceProvider = {
            if (::taskCoordinator.isInitialized) taskCoordinator.isLiveVoiceActive.value else false
        },
        getRemoteControlTarget = {
            if (::taskCoordinator.isInitialized) {
                taskCoordinator.currentActiveRemoteTargetOrClear()?.let { it.deviceId to it.displayName }
            } else null
        },
        setRemoteControlTarget = { deviceId, displayName ->
            if (::taskCoordinator.isInitialized) {
                taskCoordinator.setRemoteControlTarget(deviceId, displayName)
            }
        },
        clearRemoteControlTarget = {
            if (::taskCoordinator.isInitialized) {
                taskCoordinator.clearRemoteControlTarget()
            }
        },
        visualOverlayManager = visualOverlayManager,
        imageCanvasManager = imageCanvasManager,
        webAppWindowManager = webAppWindowManager,
        notesManager = notesManager,
        lastAssistantReplyProvider = {
            if (::orchestratorRef.isInitialized && orchestratorRef.lastAssistantReply.isNotBlank()) {
                orchestratorRef.lastAssistantReply
            } else {
                repository.messages.value
                    .lastOrNull { it.role == com.jarvis.assistant.agent.MessageRole.ASSISTANT && it.content.isNotBlank() }
                    ?.content
                    .orEmpty()
            }
        },
        googleWorkspaceClientProvider = { googleWorkspaceClient },
        googleDriveNotesSyncProvider = { googleDriveNotesSync },
        spotifyClientProvider = { spotifyClient }
    )

    private lateinit var orchestratorRef: JarvisOrchestrator

    val orchestrator = JarvisOrchestrator(
        toolExecutor = toolRegistry,
        store = repository,
        settingsProvider = { settingsStore.current() },
        telemetrySummaryProvider = ::getCachedTelemetrySummary,
        llmClientFactory = ::createLlmClient,
        onStateFeedback = { state ->
            when (state) {
                JarvisState.EXECUTING -> soundEffects.play(StarkCue.EXECUTE)
                JarvisState.AWAITING_AUTH -> soundEffects.play(StarkCue.AUTH_ALERT)
                else -> Unit
            }
        },
        meshDevicesProvider = {
            if (::pcLinkClient.isInitialized) pcLinkClient.meshDevices.value else emptyList()
        },
        selfCapabilitiesProvider = {
            if (::pcLinkClient.isInitialized) pcLinkClient.detectSelfCapabilities() else emptyList()
        },
        recentCrossDeviceTurnsProvider = {
            if (::pcLinkClient.isInitialized) pcLinkClient.getRecentCrossDeviceContext() else emptyList()
        },
        activeRemoteTargetProvider = {
            if (::taskCoordinator.isInitialized) {
                taskCoordinator.currentActiveRemoteTargetOrClear()?.let { it.deviceId to it.displayName }
            } else null
        },
        activeUiDomainsProvider = {
            ActiveUiDomains(
                hasVisualOverlay = visualOverlayManager.activeOverlays.value.isNotEmpty(),
                hasRecentArchivedDrawing = visualOverlayManager.hasRecentArchivedDrawing(),
                hasImageCanvas = imageCanvasManager.activeCanvas.value != null,
                hasWebAppWindow = webAppWindowManager.activeWindow.value != null,
                hasNoteWindow = notesManager.activeWindow.value != null
            )
        },
        activeDrawingContextProvider = {
            visualOverlayManager.buildActiveDrawingContextSummary(imageCanvasManager)
        }
    )

    init {
        orchestratorRef = orchestrator
        taskCoordinator = JarvisTaskCoordinator(
            orchestrator = orchestrator,
            repository = repository,
            settingsStore = settingsStore,
            voiceEngine = voiceEngine,
            soundEffects = soundEffects,
            geminiLiveClient = geminiLiveClient,
            appContext = appContext
        )
        pcLinkClient = JarvisPcLinkClient(
            context = appContext,
            settingsStore = settingsStore,
            repository = repository,
            telemetryMonitor = telemetryMonitor,
            orchestratorProvider = { orchestrator }
        )
        hyperIslandController = JarvisHyperIslandController(
            context = appContext,
            orchestrator = orchestrator,
            voiceEngine = voiceEngine,
            settingsStore = settingsStore,
            taskCoordinator = taskCoordinator,
            visualOverlayManager = visualOverlayManager,
            imageCanvasManager = imageCanvasManager,
            webAppWindowManager = webAppWindowManager,
            notesManager = notesManager,
            remoteProgressFlow = pcLinkClient.activeRemoteProgress
        )
        visualOverlayManager.bindHyperIslandPrimary(hyperIslandController.isHyperIslandPrimary)
        imageCanvasManager.bindHyperIslandPrimary(hyperIslandController.isHyperIslandPrimary)
        webAppWindowManager.bindHyperIslandPrimary(hyperIslandController.isHyperIslandPrimary)
        notesManager.bindHyperIslandPrimary(hyperIslandController.isHyperIslandPrimary)
        ambientIndicator = JarvisAmbientIndicator(
            orchestrator = orchestrator,
            voiceEngine = voiceEngine,
            settingsStore = settingsStore,
            taskCoordinator = taskCoordinator,
            remoteProgressFlow = pcLinkClient.activeRemoteProgress,
            islandActiveFlow = hyperIslandController.isHyperIslandPrimary
        )
        taskCoordinator.pcLinkClientProvider = { pcLinkClient }
        taskCoordinator.onWakePrewarm = { prewarmGeminiConnectionAsync() }
        backgroundScope.launch {
            runCatching { telemetryMonitor.refresh() }
            lastTelemetryRefreshMs.set(System.currentTimeMillis())
        }
        taskCoordinator.onCancelPropagateToPc = { pcLinkClient.sendCancelRelay() }
        taskCoordinator.onInterceptRemoteConfirmation = { pending ->
            pcLinkClient.tryForwardConfirmationToLaptop(pending)
        }
        taskCoordinator.onTurnCompleted = { userText, assistantReply ->
            orchestrator.recordLastAssistantReply(assistantReply)
            pcLinkClient.recordCompletedTurn(userText, assistantReply)
        }
        orchestrator.onSendRemoteConfirmBanner = { confirmId, toolName, summary, originDeviceId ->
            pcLinkClient.sendParkedConfirmBanner(confirmId, toolName, summary, originDeviceId)
        }
        pcLinkClient.onRemoteCancel = {
            taskCoordinator.triggerInstantVoiceCancel(fromRemote = true)
        }
        pcLinkClient.onRemoteConfirmPrompt = { tool, summary ->
            taskCoordinator.promptRemoteConfirmation(tool, summary)
        }
        pcLinkClient.onRemoteConfirmPromptWithMeta = { confirmId, fromDeviceId, fromDeviceName, tool, summary ->
            taskCoordinator.promptRemoteConfirmation(
                toolName = tool,
                summary = summary,
                confirmId = confirmId,
                fromDeviceId = fromDeviceId,
                fromDeviceName = fromDeviceName
            )
        }
        pcLinkClient.onRemoteConfirmBanner = { confirmId, fromDeviceId, fromDeviceName, tool, summary ->
            taskCoordinator.showTwoPhaseRemoteConfirmBanner(
                confirmId = confirmId,
                fromDeviceId = fromDeviceId,
                fromDeviceName = fromDeviceName,
                toolName = tool,
                summary = summary
            )
        }
        pcLinkClient.onDismissRemoteConfirmBanner = { confirmId ->
            taskCoordinator.dismissRemoteConfirmBannerIfMatches(confirmId)
        }
        pcLinkClient.onSpeakRemoteReply = { reply, language ->
            taskCoordinator.speakRemoteReply(reply, language)
        }
        pcLinkClient.onInboundIntercom = { senderName, message, language ->
            val s = settingsStore.current()
            if (s.jarvisEnabled) {
                soundEffects.play(StarkCue.WAKE)
                if (s.ttsEnabled) {
                    val lang = if (language.equals("de", ignoreCase = true) || s.languageMode == com.jarvis.assistant.agent.JarvisLanguageMode.GERMAN_ONLY) {
                        com.jarvis.assistant.agent.SpokenLanguage.GERMAN
                    } else {
                        com.jarvis.assistant.agent.JarvisLanguageDetector.detect(message, mode = s.languageMode)
                    }
                    val spoken = if (lang == com.jarvis.assistant.agent.SpokenLanguage.GERMAN) {
                        "Durchsage von $senderName: $message"
                    } else {
                        "Intercom from $senderName: $message"
                    }
                    voiceEngine.speak(
                        text = spoken,
                        options = taskCoordinator.buildSpeechOptions(s, language = lang)
                    )
                }
            }
        }
        pcLinkClient.onSettingsRemotelyApplied = {
            val s = settingsStore.current()
            if (!s.isGoogleWorkspaceConnected()) googleWorkspaceClient.invalidateToken()
            if (!s.isSpotifyConnected()) spotifyClient.invalidateToken()
            JarvisWakeWordService.syncWithSettings(appContext, s)
            JarvisHudWidgetProvider.requestUpdate(appContext)
        }
        repository.onSyncMutation = { pcLinkClient.pushSyncSnapshotAsync() }
        repository.onNoteLocalMutation = { note -> googleDriveNotesSync.pushNoteAsync(note) }
        repository.onNotesRemotelyUpdated = { updatedNotes -> notesManager.onRemoteNotesSynced(updatedNotes) }
        repository.setActiveMeshId(settingsStore.current().meshId)
        notesManager.onQuickScreenCaptureRequested = { noteId ->
            val res = toolRegistry.execute(
                com.jarvis.assistant.agent.ToolCall(
                    id = "note_quick_screen",
                    name = "take_note",
                    arguments = org.json.JSONObject()
                        .put("note_id", noteId)
                        .put("source", "screen")
                        .put("mode", "adapt")
                        .put("show_window", true)
                )
            )
            res.success to res.output
        }
        notesManager.onQuickCameraCaptureRequested = { noteId ->
            val res = toolRegistry.execute(
                com.jarvis.assistant.agent.ToolCall(
                    id = "note_quick_camera",
                    name = "take_note",
                    arguments = org.json.JSONObject()
                        .put("note_id", noteId)
                        .put("source", "camera")
                        .put("mode", "adapt")
                        .put("show_window", true)
                )
            )
            res.success to res.output
        }
        visualOverlayManager.onPromoteToWindowRequested = {
            val res = toolRegistry.execute(
                com.jarvis.assistant.agent.ToolCall(
                    id = "promote_chip",
                    name = "modify_drawing",
                    arguments = org.json.JSONObject().put("action", "promote_to_window")
                )
            )
            res.success to res.output
        }

        val lastTokenSyncPushMs = AtomicLong(0L)
        val pendingTokenSyncScheduled = AtomicBoolean(false)
        TokenUsageTracker.registerSink { event ->
            val s = settingsStore.current()
            val meshId = s.meshId.trim()
            val devId = s.deviceId.trim()
            if (meshId.isBlank() || devId.isBlank()) return@registerSink
            repository.recordLocalTokenUsage(
                meshId = meshId,
                deviceId = devId,
                deviceName = s.effectiveDeviceName(),
                platform = "android",
                model = event.model,
                promptTokens = event.promptTokens,
                outputTokens = event.outputTokens,
                thoughtTokens = event.thoughtTokens,
                cachedTokens = event.cachedTokens,
                costUsd = event.costUsd
            )
            val now = System.currentTimeMillis()
            val elapsed = now - lastTokenSyncPushMs.get()
            if (elapsed >= TOKEN_SYNC_THROTTLE_MS) {
                lastTokenSyncPushMs.set(now)
                pcLinkClient.pushSyncSnapshotAsync()
            } else if (pendingTokenSyncScheduled.compareAndSet(false, true)) {
                val waitMs = (TOKEN_SYNC_THROTTLE_MS - elapsed).coerceAtLeast(1_000L)
                pcLinkClient.pushSyncSnapshotDelayed(waitMs) {
                    pendingTokenSyncScheduled.set(false)
                    lastTokenSyncPushMs.set(System.currentTimeMillis())
                }
            }
        }
    }

    /**
     * Device-local Master Power switch (v6.2.1).
     * Persists [enabled] locally and immediately shuts down or restores all active hooks and overlays.
     */
    fun setJarvisEnabled(enabled: Boolean) {
        settingsStore.update { it.copy(jarvisEnabled = enabled) }
        applyPowerState(enabled)
    }

    internal fun applyPowerState(enabled: Boolean) {
        if (!enabled) {
            JarvisWakeWordService.stop(appContext)
            taskCoordinator.cancelAllForPowerOff()
            visualOverlayManager.dismissAll()
            imageCanvasManager.close()
            webAppWindowManager.close()
            notesManager.closeWindow()
            ambientIndicator.setPreviewOverride(null)
            hyperIslandController.cancelImmediately()
        } else {
            JarvisWakeWordService.syncWithSettings(appContext, settingsStore.current())
        }
        JarvisHudWidgetProvider.requestUpdate(appContext)
        JarvisTileService.requestListeningStateUpdate(appContext)
    }

    /**
     * Zero-blocking telemetry snapshot for wake & prompt building (v6.6.0).
     * Immediately returns the latest cached snapshot and refreshes asynchronously on Dispatchers.IO
     * whenever stale (>10s), keeping StatFs / ActivityManager Binder IPC off the wake main thread.
     */
    fun getCachedTelemetrySummary(): String {
        val now = System.currentTimeMillis()
        val prev = lastTelemetryRefreshMs.get()
        if ((now - prev) >= TELEMETRY_REFRESH_TTL_MS && lastTelemetryRefreshMs.compareAndSet(prev, now)) {
            backgroundScope.launch {
                runCatching { telemetryMonitor.refresh() }
            }
        }
        return telemetryMonitor.telemetry.value.toCompactContextString()
    }

    /**
     * Pre-warms DNS + TLS 1.3 + HTTP/2 connection pool to generativelanguage.googleapis.com
     * asynchronously at wake time so the subsequent REST LLM / Neural TTS turn saves 150-400 ms.
     */
    fun prewarmGeminiConnectionAsync() {
        val settings = settingsStore.current()
        if (!settings.jarvisEnabled || settings.provider != AiProvider.GEMINI || settings.geminiApiKey.isBlank()) {
            return
        }
        val now = System.currentTimeMillis()
        val prev = lastGeminiPrewarmMs.get()
        if ((now - prev) < GEMINI_PREWARM_COOLDOWN_MS || !lastGeminiPrewarmMs.compareAndSet(prev, now)) {
            return
        }
        backgroundScope.launch {
            runCatching {
                val req = Request.Builder()
                    .url(GEMINI_PREWARM_URL)
                    .head()
                    .build()
                val fastPrewarmClient = sharedGeminiHttpClient.newBuilder()
                    .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                    .callTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                fastPrewarmClient.newCall(req).execute().use { /* keep socket pooled without blocking real requests */ }
            }
        }
    }

    companion object {
        private const val TOKEN_SYNC_THROTTLE_MS = 15_000L
        const val TELEMETRY_REFRESH_TTL_MS = 10_000L
        const val GEMINI_PREWARM_COOLDOWN_MS = 45_000L
        const val GEMINI_PREWARM_URL = "https://generativelanguage.googleapis.com/"

        fun buildSharedGeminiHttpClient(): OkHttpClient = GeminiLlmClient.defaultHttpClient()
    }

    private fun createLlmClient(settings: JarvisSettings): LlmClient? = when (settings.provider) {
        AiProvider.GEMINI -> {
            if (settings.geminiApiKey.isBlank()) null
            else GeminiLlmClient(
                apiKey = settings.geminiApiKey,
                model = settings.geminiModel,
                thinkingLevel = settings.thinkingLevel,
                httpClient = sharedGeminiHttpClient
            )
        }

        AiProvider.OPENAI_COMPATIBLE -> {
            if (!settings.hasActiveCloudKey()) null
            else OpenAiCompatibleLlmClient(
                apiKey = settings.openAiApiKey,
                baseUrl = settings.openAiBaseUrl,
                model = settings.openAiModel
            )
        }

        AiProvider.LOCAL_ONLY -> null
    }
}

class JarvisApplication : Application() {
    lateinit var container: JarvisAppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = JarvisAppContainer(this)
        container.hyperIslandController.start()
        container.pcLinkClient.start()
        runCatching {
            ReminderScheduler.rescheduleAllActive(this, container.repository)
        }
    }

    fun setJarvisEnabled(enabled: Boolean) {
        if (::container.isInitialized) {
            container.setJarvisEnabled(enabled)
        }
    }

    override fun onTerminate() {
        container.hyperIslandController.shutdown()
        container.geminiLiveClient.stop()
        container.pcLinkClient.shutdown()
        container.voiceEngine.shutdown()
        super.onTerminate()
    }
}
