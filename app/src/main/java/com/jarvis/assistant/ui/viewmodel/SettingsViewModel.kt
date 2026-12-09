package com.jarvis.assistant.ui.viewmodel

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jarvis.assistant.BuildConfig
import com.jarvis.assistant.JarvisApplication
import com.jarvis.assistant.agent.AuditLogEntry
import com.jarvis.assistant.agent.CostCurrency
import com.jarvis.assistant.agent.JarvisLanguageMode
import com.jarvis.assistant.agent.JarvisMemory
import com.jarvis.assistant.agent.JarvisNote
import com.jarvis.assistant.agent.JarvisProtocol
import com.jarvis.assistant.agent.JarvisReminder
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.MeshDeviceRecord
import com.jarvis.assistant.agent.MeshPerDeviceSettings
import com.jarvis.assistant.agent.MeshTokenUsageSummary
import com.jarvis.assistant.agent.PendingConfirmation
import com.jarvis.assistant.agent.SpokenLanguage
import com.jarvis.assistant.assist.ActiveRemoteTarget
import com.jarvis.assistant.assist.RemoteConfirmationBanner
import com.jarvis.assistant.device.DeviceTelemetry
import com.jarvis.assistant.link.HostQrSession
import com.jarvis.assistant.link.PcLinkState
import com.jarvis.assistant.services.JarvisWakeWordService
import com.jarvis.assistant.services.ReminderScheduler
import com.jarvis.assistant.tools.GoogleKeepShareHelper
import com.jarvis.assistant.voice.JarvisSpeechOptions
import com.jarvis.assistant.voice.SpeakerVoiceprintEngine
import com.jarvis.assistant.widget.JarvisHudWidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

object JarvisAboutInfo {
    const val APP_NAME = "J.A.R.V.I.S."
    const val APP_ACRONYM = "Just A Really Versatile Intelligent System"
    const val GITHUB_REPO_URL = "https://github.com/LasseHartmann/J.A.R.V.I.S."
    const val GITHUB_RELEASES_URL = "https://github.com/LasseHartmann/J.A.R.V.I.S./releases"
    const val GITHUB_LATEST_RELEASE_API = "https://api.github.com/repos/LasseHartmann/J.A.R.V.I.S./releases/latest"

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").substringBefore("-").trim()

    fun isNewerSemver(latestTag: String, currentVersion: String): Boolean {
        val latestParts = normalizeVersion(latestTag).split(".").map { it.toIntOrNull() ?: 0 }
        val currentParts = normalizeVersion(currentVersion).split(".").map { it.toIntOrNull() ?: 0 }
        val len = maxOf(latestParts.size, currentParts.size)
        for (i in 0 until len) {
            val l = latestParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (l != c) return l > c
        }
        return false
    }
}

data class UpdateCheckUiState(
    val checking: Boolean = false,
    val latestVersion: String = "",
    val updateAvailable: Boolean = false,
    val releaseUrl: String = JarvisAboutInfo.GITHUB_RELEASES_URL,
    val statusMessage: String = ""
)

data class VoiceprintUiState(
    val isRecording: Boolean = false,
    val rmsLevel: Float = 0f,
    val statusMessage: String = "",
    val lastTestMatchPercent: Int? = null,
    val lastTestPassed: Boolean? = null
)

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val container = (application as JarvisApplication).container

    val settings: StateFlow<JarvisSettings> = container.settingsStore.settings
    val telemetry: StateFlow<DeviceTelemetry> = container.telemetryMonitor.telemetry
    val memories: StateFlow<List<JarvisMemory>> = container.repository.memories
    val notes: StateFlow<List<JarvisNote>> = container.repository.notesFlow
    val auditLogs: StateFlow<List<AuditLogEntry>> = container.repository.auditLogs
    val protocols: StateFlow<List<JarvisProtocol>> = container.repository.protocols
    val reminders: StateFlow<List<JarvisReminder>> = container.repository.reminders
    val pcLinkState: StateFlow<PcLinkState> = container.pcLinkClient.state
    val meshDevices: StateFlow<List<MeshDeviceRecord>> = container.pcLinkClient.meshDevices
    val meshTokenUsage: StateFlow<MeshTokenUsageSummary> = container.repository.meshTokenUsageFlow
    val activeRemoteTarget: StateFlow<ActiveRemoteTarget?> = container.taskCoordinator.activeRemoteTarget
    val activeRemoteProgress: StateFlow<String> = container.pcLinkClient.activeRemoteProgress
    val remoteConfirmBanner: StateFlow<RemoteConfirmationBanner?> = container.taskCoordinator.remoteConfirmBanner
    val pendingConfirmation: StateFlow<PendingConfirmation?> = container.orchestrator.pendingConfirmation
    val isHyperIslandPrimary: StateFlow<Boolean> = container.hyperIslandController.isHyperIslandPrimary

    private val _meshStatusMessage = MutableStateFlow("")
    val meshStatusMessage: StateFlow<String> = _meshStatusMessage.asStateFlow()

    private val _voiceprintUi = MutableStateFlow(VoiceprintUiState())
    val voiceprintUi: StateFlow<VoiceprintUiState> = _voiceprintUi.asStateFlow()

    private val _updateCheckUi = MutableStateFlow(UpdateCheckUiState())
    val updateCheckUi: StateFlow<UpdateCheckUiState> = _updateCheckUi.asStateFlow()

    private val _integrationsStatusMessage = MutableStateFlow("")
    val integrationsStatusMessage: StateFlow<String> = _integrationsStatusMessage.asStateFlow()

    private val _oauthInProgress = MutableStateFlow("")
    val oauthInProgress: StateFlow<String> = _oauthInProgress.asStateFlow()

    private val updateHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    fun registeredToolsCount(): Int = container.toolRegistry.allSpecs().size

    fun checkForUpdates() {
        if (_updateCheckUi.value.checking) return
        _updateCheckUi.value = _updateCheckUi.value.copy(
            checking = true,
            statusMessage = "Checking GitHub releases..."
        )
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val req = Request.Builder()
                        .url(JarvisAboutInfo.GITHUB_LATEST_RELEASE_API)
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "JARVIS-Android/${BuildConfig.VERSION_NAME}")
                        .get()
                        .build()
                    updateHttpClient.newCall(req).execute().use { resp ->
                        val bodyStr = resp.body?.string().orEmpty()
                        if (resp.code == 404) {
                            return@use UpdateCheckUiState(
                                checking = false,
                                latestVersion = BuildConfig.VERSION_NAME,
                                updateAvailable = false,
                                releaseUrl = JarvisAboutInfo.GITHUB_RELEASES_URL,
                                statusMessage = "Up to date (v${BuildConfig.VERSION_NAME})."
                            )
                        }
                        if (!resp.isSuccessful) {
                            return@use UpdateCheckUiState(
                                checking = false,
                                releaseUrl = JarvisAboutInfo.GITHUB_RELEASES_URL,
                                statusMessage = "GitHub returned HTTP ${resp.code}."
                            )
                        }
                        val obj = JSONObject(bodyStr)
                        val tag = obj.optString("tag_name", "").trim()
                        val htmlUrl = obj.optString("html_url", JarvisAboutInfo.GITHUB_RELEASES_URL)
                            .trim()
                            .ifBlank { JarvisAboutInfo.GITHUB_RELEASES_URL }
                        val normalizedLatest = JarvisAboutInfo.normalizeVersion(tag).ifBlank { BuildConfig.VERSION_NAME }
                        val newer = JarvisAboutInfo.isNewerSemver(tag, BuildConfig.VERSION_NAME)
                        UpdateCheckUiState(
                            checking = false,
                            latestVersion = normalizedLatest,
                            updateAvailable = newer,
                            releaseUrl = htmlUrl,
                            statusMessage = if (newer) {
                                "Update available: v$normalizedLatest (current v${BuildConfig.VERSION_NAME})"
                            } else {
                                "Up to date (v${BuildConfig.VERSION_NAME})"
                            }
                        )
                    }
                }.getOrElse { err ->
                    UpdateCheckUiState(
                        checking = false,
                        releaseUrl = JarvisAboutInfo.GITHUB_RELEASES_URL,
                        statusMessage = "Update check failed: ${err.message ?: "offline"}"
                    )
                }
            }
            _updateCheckUi.value = result
        }
    }

    init {
        viewModelScope.launch {
            while (isActive) {
                container.telemetryMonitor.refresh()
                delay(4_000L)
            }
        }
    }

    fun refreshTelemetry() {
        container.hyperIslandController.refreshCapabilities(force = true)
        container.telemetryMonitor.refresh()
        container.repository.reloadMeshTokenUsage(container.settingsStore.current().meshId)
        syncWakeWordService()
        JarvisHudWidgetProvider.requestUpdate(getApplication())
    }

    fun triggerHyperIslandPreview() {
        container.hyperIslandController.runDemoPreview()
        container.telemetryMonitor.refresh()
    }

    fun syncWakeWordService() {
        JarvisWakeWordService.syncWithSettings(getApplication(), container.settingsStore.current())
    }

    fun setJarvisEnabled(enabled: Boolean) {
        (getApplication<Application>() as JarvisApplication).setJarvisEnabled(enabled)
    }

    fun updateSettings(transform: (JarvisSettings) -> JarvisSettings) {
        val prev = container.settingsStore.current()
        container.settingsStore.update(transform)
        val next = container.settingsStore.current()
        if (prev.jarvisEnabled != next.jarvisEnabled) {
            container.applyPowerState(next.jarvisEnabled)
        }
        if (prev.pcBridgeUrl != next.pcBridgeUrl || prev.pcBridgeToken != next.pcBridgeToken) {
            container.pcLinkClient.reconnectNow()
        }
        container.pcLinkClient.onLocalSettingsChanged(prev, next)
        syncWakeWordService()
        JarvisHudWidgetProvider.requestUpdate(getApplication())
    }

    fun getHostQrSession(forceRefresh: Boolean = false): HostQrSession =
        container.pcLinkClient.getOrCreateHostQrSession(forceRefresh)

    fun updateMeshDevice(
        deviceId: String,
        displayName: String? = null,
        deviceType: String? = null,
        perDeviceSettings: MeshPerDeviceSettings? = null,
        revoked: Boolean? = null
    ) {
        val updated = container.pcLinkClient.updateDeviceProfile(
            deviceId = deviceId,
            displayName = displayName,
            deviceType = deviceType,
            perDeviceSettings = perDeviceSettings,
            revoked = revoked
        )
        if (revoked == true) {
            _meshStatusMessage.value = "Removed device from mesh."
        } else if (updated != null) {
            _meshStatusMessage.value = "Saved ${updated.displayName} & synced to mesh."
        }
        syncWakeWordService()
        JarvisHudWidgetProvider.requestUpdate(getApplication())
    }

    fun pingMeshDevice(deviceId: String) {
        viewModelScope.launch {
            _meshStatusMessage.value = "Pinging device..."
            val res = container.pcLinkClient.pingDevice(deviceId)
            _meshStatusMessage.value = res.fold(
                onSuccess = { it },
                onFailure = { it.message ?: "Ping failed." }
            )
        }
    }

    fun setMeshPriorityDevice(deviceId: String, category: String? = null, enabled: Boolean = true) {
        viewModelScope.launch {
            val (_, msg) = container.pcLinkClient.setPriorityDevice(
                deviceId = deviceId,
                category = category,
                enabled = enabled
            )
            _meshStatusMessage.value = msg
            JarvisHudWidgetProvider.requestUpdate(getApplication())
        }
    }

    fun leaveMesh() {
        container.pcLinkClient.leaveMeshCleanly()
        _meshStatusMessage.value = "Left mesh cleanly."
        JarvisHudWidgetProvider.requestUpdate(getApplication())
    }

    fun clearMeshStatusMessage() {
        _meshStatusMessage.value = ""
    }

    fun selectRemoteTarget(deviceId: String?, displayName: String? = null) {
        if (deviceId.isNullOrBlank()) {
            container.taskCoordinator.clearRemoteControlTarget()
        } else {
            container.taskCoordinator.setRemoteControlTarget(deviceId, displayName.orEmpty().ifBlank { deviceId })
        }
    }

    fun resolveRemoteConfirmBanner(approved: Boolean) {
        container.taskCoordinator.resolveRemoteConfirmBanner(approved)
    }

    fun resolveLocalConfirmation(approved: Boolean) {
        container.orchestrator.resolveConfirmation(approved)
    }

    fun pairWithPcQr(qrUri: String, syncSecretsAndData: Boolean) {
        viewModelScope.launch {
            container.pcLinkClient.pairFromQrUri(qrUri, syncSecretsAndData)
            JarvisHudWidgetProvider.requestUpdate(getApplication())
        }
    }

    fun reconnectPcLink() {
        container.pcLinkClient.reconnectNow()
    }

    fun recordVoiceprintSample() {
        if (_voiceprintUi.value.isRecording) return
        viewModelScope.launch {
            val app = getApplication<Application>()
            val phrase = container.settingsStore.current().wakeWordModel.displayName
            _voiceprintUi.value = VoiceprintUiState(
                isRecording = true,
                statusMessage = "Listening... say \"$phrase, good evening\""
            )
            // Temporarily release standby wake-word mic so AudioRecord has exclusive access across Android OEMs
            runCatching { app.stopService(Intent(app, JarvisWakeWordService::class.java)) }
            delay(280L)

            try {
                val pcm = SpeakerVoiceprintEngine.recordEnrollmentClip(
                    context = app,
                    durationMs = 2_400L,
                    onRms = { rms ->
                        _voiceprintUi.value = _voiceprintUi.value.copy(rmsLevel = rms)
                    }
                )
                if (pcm == null) {
                    _voiceprintUi.value = VoiceprintUiState(
                        statusMessage = "Microphone unavailable — grant Mic permission first."
                    )
                    return@launch
                }

                _voiceprintUi.value = _voiceprintUi.value.copy(
                    isRecording = false,
                    rmsLevel = 0f,
                    statusMessage = "Analyzing neural voiceprint..."
                )

                val emb = withContext(Dispatchers.Default) {
                    SpeakerVoiceprintEngine.fromAssets(app).use { engine ->
                        engine.extractEmbedding(pcm)
                    }
                }

                if (emb == null) {
                    _voiceprintUi.value = VoiceprintUiState(
                        statusMessage = "Too quiet — please speak clearly closer to the mic and try again."
                    )
                    return@launch
                }

                val current = container.settingsStore.current()
                val existing = SpeakerVoiceprintEngine.parseVoiceprints(current.enrolledVoiceprintsJson).toMutableList()
                existing.add(emb)
                while (existing.size > 3) existing.removeAt(0)
                val serialized = SpeakerVoiceprintEngine.serializeVoiceprints(existing)
                val autoEnable = existing.size >= 2 || current.voiceprintLockEnabled

                container.settingsStore.update {
                    it.copy(
                        enrolledVoiceprintsJson = serialized,
                        voiceprintLockEnabled = autoEnable
                    )
                }
                JarvisHudWidgetProvider.requestUpdate(app)

                _voiceprintUi.value = VoiceprintUiState(
                    statusMessage = if (existing.size >= 3) {
                        "Voiceprint complete (3/3 samples). Voiceprint Lock is active."
                    } else {
                        "Saved sample ${existing.size}/3. Record ${3 - existing.size} more for best accuracy."
                    }
                )
            } catch (err: Throwable) {
                _voiceprintUi.value = VoiceprintUiState(
                    statusMessage = "Enrollment error: ${err.message ?: "unknown"}"
                )
            } finally {
                syncWakeWordService()
            }
        }
    }

    fun testVoiceprintMatch() {
        if (_voiceprintUi.value.isRecording) return
        val current = container.settingsStore.current()
        val enrolled = SpeakerVoiceprintEngine.parseVoiceprints(current.enrolledVoiceprintsJson)
        if (enrolled.isEmpty()) {
            _voiceprintUi.value = VoiceprintUiState(statusMessage = "Record at least one voice sample first.")
            return
        }

        viewModelScope.launch {
            val app = getApplication<Application>()
            _voiceprintUi.value = VoiceprintUiState(
                isRecording = true,
                statusMessage = "Listening... say \"${current.wakeWordModel.displayName}\" now"
            )
            runCatching { app.stopService(Intent(app, JarvisWakeWordService::class.java)) }
            delay(280L)

            try {
                val pcm = SpeakerVoiceprintEngine.recordEnrollmentClip(
                    context = app,
                    durationMs = 2_200L,
                    onRms = { rms ->
                        _voiceprintUi.value = _voiceprintUi.value.copy(rmsLevel = rms)
                    }
                )
                if (pcm == null) {
                    _voiceprintUi.value = VoiceprintUiState(statusMessage = "Microphone unavailable.")
                    return@launch
                }

                _voiceprintUi.value = _voiceprintUi.value.copy(
                    isRecording = false,
                    rmsLevel = 0f,
                    statusMessage = "Comparing voiceprint..."
                )

                val score = withContext(Dispatchers.Default) {
                    SpeakerVoiceprintEngine.fromAssets(app).use { engine ->
                        engine.verify(pcm, enrolled)
                    }
                }
                val pct = (score * 100f).roundToInt().coerceIn(0, 100)
                val threshold = current.voiceprintSensitivity.cosineThreshold
                val passed = score >= threshold
                val threshPct = (threshold * 100f).roundToInt()

                _voiceprintUi.value = VoiceprintUiState(
                    statusMessage = if (passed) {
                        "Verified ($pct% match · threshold $threshPct%)"
                    } else {
                        "Rejected ($pct% match · needs $threshPct%)"
                    },
                    lastTestMatchPercent = pct,
                    lastTestPassed = passed
                )
            } catch (err: Throwable) {
                _voiceprintUi.value = VoiceprintUiState(statusMessage = "Verification failed: ${err.message}")
            } finally {
                syncWakeWordService()
            }
        }
    }

    fun clearVoiceprints() {
        container.settingsStore.update {
            it.copy(enrolledVoiceprintsJson = "", voiceprintLockEnabled = false)
        }
        _voiceprintUi.value = VoiceprintUiState(statusMessage = "Voiceprint erased.")
        syncWakeWordService()
        JarvisHudWidgetProvider.requestUpdate(getApplication())
    }

    fun testVoiceSample(languageOverride: SpokenLanguage? = null) {
        val s = container.settingsStore.current()
        val lang = languageOverride ?: when (s.languageMode) {
            JarvisLanguageMode.GERMAN_ONLY -> SpokenLanguage.GERMAN
            else -> SpokenLanguage.ENGLISH
        }
        val sampleText = if (lang == SpokenLanguage.GERMAN) {
            "J.A.R.V.I.S. ist online und zu Ihren Diensten, ${s.userTitle}. Alle Systeme laufen einwandfrei."
        } else {
            "J.A.R.V.I.S. online and at your service, ${s.userTitle}. All systems are operational."
        }
        container.voiceEngine.speak(
            text = sampleText,
            options = JarvisSpeechOptions(
                geminiApiKey = s.geminiApiKey,
                neuralVoiceEnabled = s.neuralJarvisVoice,
                neuralVoiceName = s.resolveVoiceForLanguage(lang).geminiVoiceName,
                intercomDspEnabled = s.intercomDspEnabled,
                speechRate = s.ttsSpeechRate,
                pitch = s.ttsPitch,
                language = lang
            )
        )
    }

    fun deleteMemory(id: Long) {
        container.repository.deleteMemoryById(id)
    }

    fun saveNote(
        noteId: String?,
        title: String,
        contentMd: String,
        notebook: String,
        tags: List<String>,
        pinned: Boolean = false
    ): JarvisNote {
        val cleanId = noteId?.trim().orEmpty()
        val existing = if (cleanId.isNotEmpty()) container.repository.getNote(cleanId) else null
        return if (existing != null) {
            container.notesManager.recordUndoSnapshot(existing)
            val saved = container.repository.upsertNote(
                existing.copy(
                    title = title.trim().ifBlank { existing.title },
                    contentMd = contentMd,
                    notebook = notebook.trim().ifBlank { "Inbox" },
                    tags = JarvisNote.normalizeTagsList(tags),
                    pinned = pinned
                ),
                triggerSync = true
            )
            container.notesManager.refreshWindowForNote(saved, statusBanner = "Updated in app", openIfClosed = false)
            saved
        } else {
            container.repository.upsertNote(
                JarvisNote(
                    noteId = cleanId,
                    title = title.trim().ifBlank { "Untitled Note" },
                    notebook = notebook.trim().ifBlank { "Inbox" },
                    tags = JarvisNote.normalizeTagsList(tags),
                    contentMd = contentMd,
                    pinned = pinned,
                    sourceContext = "app"
                ),
                triggerSync = true
            )
        }
    }

    fun toggleNoteCheckbox(noteId: String, lineIndex: Int) {
        container.notesManager.toggleCheckbox(noteId, lineIndex)
    }

    fun toggleNotePin(noteId: String) {
        val existing = container.repository.getNote(noteId) ?: return
        val saved = container.repository.upsertNote(existing.copy(pinned = !existing.pinned), triggerSync = true)
        container.notesManager.refreshWindowForNote(saved, openIfClosed = false)
    }

    fun deleteNote(noteId: String) {
        if (container.repository.deleteNote(noteId, triggerSync = true) && container.notesManager.activeNoteId == noteId) {
            container.notesManager.closeWindow()
        }
    }

    fun openNoteFloatingWindow(noteId: String) {
        container.notesManager.openWindow(noteId = noteId)
    }

    fun exportNoteToGoogleKeep(noteId: String) {
        val note = container.repository.getNote(noteId) ?: return
        viewModelScope.launch {
            val outcome = GoogleKeepShareHelper.exportNoteToKeep(getApplication(), note)
            _integrationsStatusMessage.value = outcome.message
        }
    }

    fun clearIntegrationsStatus() {
        _integrationsStatusMessage.value = ""
    }

    fun connectGoogleWorkspace() {
        if (_oauthInProgress.value.isNotBlank()) return
        val s = container.settingsStore.current()
        if (s.googleClientId.isBlank()) {
            _integrationsStatusMessage.value = "Enter your Google OAuth Desktop Client ID first."
            return
        }
        _oauthInProgress.value = "google"
        _integrationsStatusMessage.value = "Opening Google sign-in in your browser..."
        viewModelScope.launch {
            try {
                val res = container.oauthLoopbackManager.authorizeGoogleWorkspace(
                    context = getApplication(),
                    clientId = s.googleClientId,
                    clientSecret = s.googleClientSecret,
                    includeEnterpriseKeep = s.googleWorkspaceEnterpriseKeep
                )
                if (res.success) {
                    container.googleWorkspaceClient.primeAccessToken(
                        accessToken = res.accessToken,
                        expiresInSec = res.expiresInSec,
                        refreshToken = res.refreshToken
                    )
                    updateSettings {
                        it.copy(
                            googleRefreshToken = res.refreshToken,
                            googleAccountEmail = res.email
                        )
                    }
                    val emailLabel = res.email.ifBlank { "Google account" }
                    _integrationsStatusMessage.value = "Connected Google Workspace ($emailLabel) & synced encrypted to Mesh."
                    if (container.settingsStore.current().googleNotesDriveSyncEnabled) {
                        val syncReport = container.googleDriveNotesSync.syncBidirectional()
                        if (syncReport.success) {
                            _integrationsStatusMessage.value = "Connected $emailLabel · ${syncReport.message}"
                        }
                    }
                } else {
                    _integrationsStatusMessage.value = res.error.ifBlank { "Google Workspace sign-in cancelled." }
                }
            } finally {
                _oauthInProgress.value = ""
            }
        }
    }

    fun disconnectGoogleWorkspace() {
        container.googleWorkspaceClient.invalidateToken()
        updateSettings {
            it.copy(
                googleRefreshToken = "",
                googleAccountEmail = ""
            )
        }
        _integrationsStatusMessage.value = "Disconnected Google Workspace."
    }

    fun syncGoogleDriveNotesNow() {
        if (!container.settingsStore.current().isGoogleWorkspaceConnected()) {
            _integrationsStatusMessage.value = "Connect Google Workspace first to sync Drive notes."
            return
        }
        _integrationsStatusMessage.value = "Syncing Smart Notes with Google Drive..."
        viewModelScope.launch {
            val report = container.googleDriveNotesSync.syncBidirectional()
            _integrationsStatusMessage.value = report.message
        }
    }

    fun connectSpotify() {
        if (_oauthInProgress.value.isNotBlank()) return
        val s = container.settingsStore.current()
        if (s.spotifyClientId.isBlank()) {
            _integrationsStatusMessage.value = "Enter your Spotify App Client ID first."
            return
        }
        _oauthInProgress.value = "spotify"
        _integrationsStatusMessage.value = "Opening Spotify sign-in in your browser..."
        viewModelScope.launch {
            try {
                val res = container.oauthLoopbackManager.authorizeSpotify(
                    context = getApplication(),
                    clientId = s.spotifyClientId
                )
                if (res.success) {
                    container.spotifyClient.primeAccessToken(
                        accessToken = res.accessToken,
                        expiresInSec = res.expiresInSec,
                        refreshToken = res.refreshToken
                    )
                    updateSettings {
                        it.copy(
                            spotifyRefreshToken = res.refreshToken,
                            spotifyAccountName = res.displayName,
                            spotifyProductTier = res.productTier
                        )
                    }
                    val tierSuffix = res.productTier.takeIf { it.isNotBlank() }?.let { " (${it.replaceFirstChar { c -> c.uppercase() }})" }.orEmpty()
                    val nameLabel = res.displayName.ifBlank { "Spotify" }
                    _integrationsStatusMessage.value = "Connected Spotify: $nameLabel$tierSuffix & synced encrypted to Mesh."
                } else {
                    _integrationsStatusMessage.value = res.error.ifBlank { "Spotify sign-in cancelled." }
                }
            } finally {
                _oauthInProgress.value = ""
            }
        }
    }

    fun disconnectSpotify() {
        container.spotifyClient.invalidateToken()
        updateSettings {
            it.copy(
                spotifyRefreshToken = "",
                spotifyAccountName = "",
                spotifyProductTier = ""
            )
        }
        _integrationsStatusMessage.value = "Disconnected Spotify."
    }

    fun testAllIntegrations() {
        if (_oauthInProgress.value.isNotBlank()) return
        val s = container.settingsStore.current()
        if (!s.isGoogleWorkspaceConnected() && !s.isSpotifyConnected()) {
            _integrationsStatusMessage.value = "Connect Google Workspace or Spotify first to test live connections."
            return
        }
        _oauthInProgress.value = "testing"
        _integrationsStatusMessage.value = "Testing Google Workspace & Spotify connections..."
        viewModelScope.launch {
            try {
                val reportLines = withContext(Dispatchers.IO) {
                    val lines = mutableListOf<String>()
                    Log.i("JarvisIntegrationTest", "=== Starting Live Integration Health Check ===")
                    if (s.isGoogleWorkspaceConnected()) {
                        container.googleWorkspaceClient.runFullHealthCheck().forEach { item ->
                            val status = if (item.ok) "PASS" else "FAIL"
                            val line = "Google ${item.service}: $status — ${item.detail}"
                            Log.i("JarvisIntegrationTest", line)
                            lines.add(line)
                        }
                        if (s.googleNotesDriveSyncEnabled) {
                            val syncReport = container.googleDriveNotesSync.syncBidirectional()
                            val status = if (syncReport.success) "PASS" else "FAIL"
                            val line = "Google Drive Notes Sync: $status — ${syncReport.message}"
                            Log.i("JarvisIntegrationTest", line)
                            lines.add(line)
                        }
                    }
                    if (s.isSpotifyConnected()) {
                        container.spotifyClient.runFullHealthCheck().forEach { item ->
                            val status = if (item.ok) "PASS" else "FAIL"
                            val line = "${item.service}: $status — ${item.detail}"
                            Log.i("JarvisIntegrationTest", line)
                            lines.add(line)
                        }
                    }
                    Log.i("JarvisIntegrationTest", "=== Integration Health Check Complete ===")
                    lines
                }
                val passed = reportLines.count { it.contains(": PASS") }
                _integrationsStatusMessage.value = buildString {
                    appendLine("Connection Test ($passed/${reportLines.size} passed):")
                    reportLines.forEach { appendLine("• $it") }
                }.trim()
            } catch (err: Throwable) {
                val msg = "Connection test failed: ${err.message ?: "unknown error"}"
                Log.w("JarvisIntegrationTest", msg)
                _integrationsStatusMessage.value = msg
            } finally {
                _oauthInProgress.value = ""
            }
        }
    }

    fun deleteProtocol(id: Long) {
        container.repository.deleteProtocol(id)
    }

    fun cancelReminder(id: Long) {
        ReminderScheduler.cancelAlarm(getApplication(), id)
        container.repository.deleteReminder(id)
        JarvisHudWidgetProvider.requestUpdate(getApplication())
    }

    fun clearAuditLogs() {
        container.repository.clearAuditLogs()
    }

    fun setCostCurrency(currency: CostCurrency) {
        updateSettings { it.copy(costCurrency = currency) }
    }

    fun resetMeshTokenUsage() {
        val s = container.settingsStore.current()
        val meshId = s.meshId.trim()
        val deviceId = s.deviceId.trim()
        if (meshId.isBlank() || deviceId.isBlank()) return
        container.repository.resetMeshTokenUsage(
            meshId = meshId,
            selfDeviceId = deviceId,
            selfDeviceName = s.effectiveDeviceName(),
            platform = "android"
        )
        container.pcLinkClient.pushSyncSnapshotAsync()
    }
}
