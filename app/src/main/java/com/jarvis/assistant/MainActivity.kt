package com.jarvis.assistant

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.jarvis.assistant.ui.screens.JarvisSettingsScreen
import com.jarvis.assistant.ui.theme.JarvisPalette
import com.jarvis.assistant.ui.theme.StarkTheme
import com.jarvis.assistant.ui.viewmodel.SettingsViewModel

/**
 * Minimalist Jarvis Settings App.
 * The assistant itself is 100% voice-controlled via Default Digital Assistant wake overlay.
 */
class MainActivity : ComponentActivity() {

    private val viewModel: SettingsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        handleOAuthIntent(intent)

        setContent {
            val settings by viewModel.settings.collectAsState()
            val telemetry by viewModel.telemetry.collectAsState()
            val memories by viewModel.memories.collectAsState()
            val notes by viewModel.notes.collectAsState()
            val auditLogs by viewModel.auditLogs.collectAsState()
            val protocols by viewModel.protocols.collectAsState()
            val reminders by viewModel.reminders.collectAsState()
            val voiceprintUi by viewModel.voiceprintUi.collectAsState()
            val pcLinkState by viewModel.pcLinkState.collectAsState()
            val meshDevices by viewModel.meshDevices.collectAsState()
            val meshStatusMessage by viewModel.meshStatusMessage.collectAsState()
            val activeRemoteTarget by viewModel.activeRemoteTarget.collectAsState()
            val activeRemoteProgress by viewModel.activeRemoteProgress.collectAsState()
            val remoteConfirmBanner by viewModel.remoteConfirmBanner.collectAsState()
            val pendingConfirmation by viewModel.pendingConfirmation.collectAsState()
            val updateCheckUi by viewModel.updateCheckUi.collectAsState()
            val meshTokenUsage by viewModel.meshTokenUsage.collectAsState()
            val isHyperIslandPrimary by viewModel.isHyperIslandPrimary.collectAsState()
            val integrationsStatusMessage by viewModel.integrationsStatusMessage.collectAsState()
            val oauthInProgress by viewModel.oauthInProgress.collectAsState()

            StarkTheme(finish = settings.hudColorTheme) {
                Scaffold(
                    containerColor = JarvisPalette.Obsidian,
                    modifier = Modifier.fillMaxSize()
                ) { innerPadding ->
                    JarvisSettingsScreen(
                        settings = settings,
                        telemetry = telemetry,
                        memories = memories,
                        notes = notes,
                        auditLogs = auditLogs,
                        protocols = protocols,
                        reminders = reminders,
                        voiceprintUi = voiceprintUi,
                        pcLinkState = pcLinkState,
                        meshDevices = meshDevices,
                        meshStatusMessage = meshStatusMessage,
                        activeRemoteTarget = activeRemoteTarget,
                        activeRemoteProgress = activeRemoteProgress,
                        remoteConfirmBanner = remoteConfirmBanner,
                        pendingConfirmation = pendingConfirmation,
                        registeredToolsCount = viewModel.registeredToolsCount(),
                        updateCheckUi = updateCheckUi,
                        meshTokenUsage = meshTokenUsage,
                        isHyperIslandPrimary = isHyperIslandPrimary,
                        integrationsStatusMessage = integrationsStatusMessage,
                        oauthInProgress = oauthInProgress,
                        onUpdateSettings = viewModel::updateSettings,
                        onSetJarvisEnabled = viewModel::setJarvisEnabled,
                        onChangeCurrency = viewModel::setCostCurrency,
                        onResetTokenUsage = viewModel::resetMeshTokenUsage,
                        onTestVoice = viewModel::testVoiceSample,
                        onTestHyperIsland = viewModel::triggerHyperIslandPreview,
                        onPermissionsUpdated = viewModel::refreshTelemetry,
                        onRecordVoiceprintSample = viewModel::recordVoiceprintSample,
                        onTestVoiceprint = viewModel::testVoiceprintMatch,
                        onClearVoiceprints = viewModel::clearVoiceprints,
                        onPairPcQr = viewModel::pairWithPcQr,
                        onReconnectPc = viewModel::reconnectPcLink,
                        onGetHostQrSession = viewModel::getHostQrSession,
                        onUpdateMeshDevice = viewModel::updateMeshDevice,
                        onSetPriorityMeshDevice = viewModel::setMeshPriorityDevice,
                        onPingMeshDevice = viewModel::pingMeshDevice,
                        onLeaveMesh = viewModel::leaveMesh,
                        onClearMeshStatus = viewModel::clearMeshStatusMessage,
                        onSelectRemoteTarget = viewModel::selectRemoteTarget,
                        onResolveRemoteConfirm = viewModel::resolveRemoteConfirmBanner,
                        onResolveLocalConfirm = viewModel::resolveLocalConfirmation,
                        onCheckForUpdates = viewModel::checkForUpdates,
                        onDeleteMemory = viewModel::deleteMemory,
                        onSaveNote = viewModel::saveNote,
                        onToggleNoteCheckbox = viewModel::toggleNoteCheckbox,
                        onToggleNotePin = viewModel::toggleNotePin,
                        onDeleteNote = viewModel::deleteNote,
                        onOpenNoteFloatingWindow = viewModel::openNoteFloatingWindow,
                        onExportNoteToKeep = viewModel::exportNoteToGoogleKeep,
                        onConnectGoogleWorkspace = viewModel::connectGoogleWorkspace,
                        onDisconnectGoogleWorkspace = viewModel::disconnectGoogleWorkspace,
                        onSyncGoogleDriveNotes = viewModel::syncGoogleDriveNotesNow,
                        onConnectSpotify = viewModel::connectSpotify,
                        onDisconnectSpotify = viewModel::disconnectSpotify,
                        onTestAllIntegrations = viewModel::testAllIntegrations,
                        onClearIntegrationsStatus = viewModel::clearIntegrationsStatus,
                        onDeleteProtocol = viewModel::deleteProtocol,
                        onCancelReminder = viewModel::cancelReminder,
                        onClearAuditLogs = viewModel::clearAuditLogs,
                        modifier = Modifier.padding(innerPadding)
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOAuthIntent(intent)
    }

    private fun handleOAuthIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        (application as? JarvisApplication)?.container?.oauthLoopbackManager?.deliverDeepLinkCallback(uri)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshTelemetry()
    }
}
