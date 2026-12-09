package com.jarvis.assistant.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.assistant.BuildConfig
import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.AuditLogEntry
import com.jarvis.assistant.agent.CostCurrency
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.agent.JarvisMemory
import com.jarvis.assistant.agent.JarvisNote
import com.jarvis.assistant.agent.JarvisProtocol
import com.jarvis.assistant.agent.JarvisReminder
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.MeshDeviceRecord
import com.jarvis.assistant.agent.MeshDeviceType
import com.jarvis.assistant.agent.MeshPerDeviceSettings
import com.jarvis.assistant.agent.MeshTokenUsageSummary
import com.jarvis.assistant.agent.PendingConfirmation
import com.jarvis.assistant.agent.SpokenLanguage
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.assist.ActiveRemoteTarget
import com.jarvis.assistant.assist.JarvisAssistActivity
import com.jarvis.assistant.assist.RemoteConfirmationBanner
import com.jarvis.assistant.device.DeviceTelemetry
import com.jarvis.assistant.device.DeviceSetupHelper
import com.jarvis.assistant.link.HostQrSession
import com.jarvis.assistant.link.PcLinkState
import com.jarvis.assistant.link.QrScannerActivity
import com.jarvis.assistant.services.JarvisVoiceInteractionService
import com.jarvis.assistant.ui.components.JarvisIcons
import com.jarvis.assistant.ui.components.MiniJarvisOrb
import com.jarvis.assistant.ui.theme.JarvisPalette
import com.jarvis.assistant.ui.viewmodel.UpdateCheckUiState
import com.jarvis.assistant.ui.viewmodel.VoiceprintUiState

@Composable
fun JarvisSettingsScreen(
    settings: JarvisSettings,
    telemetry: DeviceTelemetry,
    memories: List<JarvisMemory>,
    notes: List<JarvisNote> = emptyList(),
    auditLogs: List<AuditLogEntry>,
    protocols: List<JarvisProtocol> = emptyList(),
    reminders: List<JarvisReminder> = emptyList(),
    voiceprintUi: VoiceprintUiState = VoiceprintUiState(),
    pcLinkState: PcLinkState = PcLinkState(),
    meshDevices: List<MeshDeviceRecord> = emptyList(),
    meshStatusMessage: String = "",
    activeRemoteTarget: ActiveRemoteTarget? = null,
    activeRemoteProgress: String = "",
    remoteConfirmBanner: RemoteConfirmationBanner? = null,
    pendingConfirmation: PendingConfirmation? = null,
    registeredToolsCount: Int = 0,
    updateCheckUi: UpdateCheckUiState = UpdateCheckUiState(),
    meshTokenUsage: MeshTokenUsageSummary = MeshTokenUsageSummary(),
    isHyperIslandPrimary: Boolean = false,
    integrationsStatusMessage: String = "",
    oauthInProgress: String = "",
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onSetJarvisEnabled: (Boolean) -> Unit = { enabled -> onUpdateSettings { it.copy(jarvisEnabled = enabled) } },
    onChangeCurrency: (CostCurrency) -> Unit = { c -> onUpdateSettings { it.copy(costCurrency = c) } },
    onResetTokenUsage: () -> Unit = {},
    onTestVoice: (SpokenLanguage?) -> Unit,
    onTestHyperIsland: () -> Unit = {},
    onPermissionsUpdated: () -> Unit,
    onRecordVoiceprintSample: () -> Unit = {},
    onTestVoiceprint: () -> Unit = {},
    onClearVoiceprints: () -> Unit = {},
    onPairPcQr: (String, Boolean) -> Unit = { _, _ -> },
    onReconnectPc: () -> Unit = {},
    onGetHostQrSession: (Boolean) -> HostQrSession? = { null },
    onUpdateMeshDevice: (String, String?, String?, MeshPerDeviceSettings?, Boolean?) -> Unit = { _, _, _, _, _ -> },
    onSetPriorityMeshDevice: (String, String?, Boolean) -> Unit = { _, _, _ -> },
    onPingMeshDevice: (String) -> Unit = {},
    onLeaveMesh: () -> Unit = {},
    onClearMeshStatus: () -> Unit = {},
    onSelectRemoteTarget: (String?, String?) -> Unit = { _, _ -> },
    onResolveRemoteConfirm: (Boolean) -> Unit = {},
    onResolveLocalConfirm: (Boolean) -> Unit = {},
    onCheckForUpdates: () -> Unit = {},
    onDeleteMemory: (Long) -> Unit,
    onSaveNote: (String?, String, String, String, List<String>, Boolean) -> JarvisNote = { id, title, md, nb, tags, pinned ->
        JarvisNote(noteId = id.orEmpty(), title = title, contentMd = md, notebook = nb, tags = tags, pinned = pinned)
    },
    onToggleNoteCheckbox: (String, Int) -> Unit = { _, _ -> },
    onToggleNotePin: (String) -> Unit = {},
    onDeleteNote: (String) -> Unit = {},
    onOpenNoteFloatingWindow: (String) -> Unit = {},
    onExportNoteToKeep: (String) -> Unit = {},
    onConnectGoogleWorkspace: () -> Unit = {},
    onDisconnectGoogleWorkspace: () -> Unit = {},
    onSyncGoogleDriveNotes: () -> Unit = {},
    onConnectSpotify: () -> Unit = {},
    onDisconnectSpotify: () -> Unit = {},
    onTestAllIntegrations: () -> Unit = {},
    onClearIntegrationsStatus: () -> Unit = {},
    onDeleteProtocol: (Long) -> Unit = {},
    onCancelReminder: (Long) -> Unit = {},
    onClearAuditLogs: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var activeSheet by remember { mutableStateOf<ActiveSettingsSheet?>(null) }
    var selectedMeshDeviceId by remember { mutableStateOf<String?>(null) }
    val accent = Color(settings.hudColorTheme.primaryArgb)

    val meshQrScanLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR_URI).orEmpty()
            if (uri.isNotBlank()) {
                onPairPcQr(uri, true)
            }
        }
    }

    val runtimePermissions = remember {
        buildList {
            add(Manifest.permission.RECORD_AUDIO)
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.READ_CONTACTS)
            add(Manifest.permission.CALL_PHONE)
            add(Manifest.permission.SEND_SMS)
            add(Manifest.permission.READ_CALENDAR)
            add(Manifest.permission.WRITE_CALENDAR)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }
    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { onPermissionsUpdated() }

    val activeModelLabel = when (settings.provider) {
        AiProvider.GEMINI -> GeminiModel.fromApiId(settings.geminiModel).displayName
        AiProvider.OPENAI_COMPATIBLE -> settings.openAiModel.ifBlank { "Custom model" }
        AiProvider.LOCAL_ONLY -> "Offline reflex"
    }

    val keyStatusLabel = when (settings.provider) {
        AiProvider.GEMINI -> if (settings.geminiApiKey.isNotBlank()) "Gemini · Saved" else "Add key"
        AiProvider.OPENAI_COMPATIBLE -> if (settings.hasActiveCloudKey()) "Connected" else "Configure"
        AiProvider.LOCAL_ONLY -> "Offline only"
    }

    val readyCount = listOf(
        telemetry.isDefaultAssistant,
        telemetry.micGranted,
        telemetry.accessibilityEnabled,
        telemetry.notificationAccessEnabled,
        telemetry.writeSettingsEnabled,
        telemetry.dndAccessEnabled,
        telemetry.batteryUnrestricted
    ).count { it }

    val launchWakeOverlay = {
        if (settings.jarvisEnabled) {
            JarvisVoiceInteractionService.triggerAssistantPopup(context)
        }
    }

    val remotePeersTop = meshDevices.filter { !it.revoked && !it.isSelf && it.deviceId != settings.deviceId }
    val onlinePeersTop = remotePeersTop.filter { it.online }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(JarvisPalette.Obsidian)
    ) {
        // COMPACT TOP BAR: MESH STATUS PILL + TARGET DEVICE PICKER PILL
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Mesh Status Pill
            Surface(
                color = JarvisPalette.PillSurface,
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(0.6.dp, JarvisPalette.HairlineStrong),
                modifier = Modifier.clickable { activeSheet = ActiveSettingsSheet.MESH_ADD_DEVICE_QR }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (onlinePeersTop.isNotEmpty()) JarvisPalette.Success else JarvisPalette.TextTertiary)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (onlinePeersTop.isNotEmpty()) {
                            "Mesh · ${onlinePeersTop.size} online"
                        } else if (remotePeersTop.isNotEmpty()) {
                            "Mesh · Offline"
                        } else {
                            "Mesh · Standalone"
                        },
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = JarvisPalette.TextSecondary,
                        maxLines = 1
                    )
                }
            }

            Spacer(Modifier.width(8.dp))

            // Target Device Picker Pill (Remote Control Mode)
            TargetDevicePickerPill(
                selfName = settings.effectiveDeviceName(),
                activeRemoteTarget = activeRemoteTarget,
                remotePeers = remotePeersTop,
                accent = accent,
                onSelectTarget = onSelectRemoteTarget
            )
        }

        // 1-TAP REMOTE / LOCAL CONFIRMATION BANNER (moved to HyperIsland when primary)
        if (!isHyperIslandPrimary) {
            if (remoteConfirmBanner != null) {
                ConfirmationActionBanner(
                    headerTitle = "Authorize · ${remoteConfirmBanner.fromDeviceName}",
                    toolName = remoteConfirmBanner.toolName,
                    summary = remoteConfirmBanner.summary,
                    accent = accent,
                    onApprove = { onResolveRemoteConfirm(true) },
                    onDeny = { onResolveRemoteConfirm(false) },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            } else if (pendingConfirmation != null) {
                ConfirmationActionBanner(
                    headerTitle = pendingConfirmation.title,
                    toolName = pendingConfirmation.toolCall.name,
                    summary = pendingConfirmation.detail.ifBlank { pendingConfirmation.reason },
                    accent = accent,
                    onApprove = { onResolveLocalConfirm(true) },
                    onDeny = { onResolveLocalConfirm(false) },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
        }

        // LIVE REMOTE PROGRESS STRIP (moved to HyperIsland when primary)
        if (!isHyperIslandPrimary && activeRemoteProgress.isNotBlank()) {
            Surface(
                color = accent.copy(alpha = 0.12f),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(0.6.dp, accent.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(accent)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = activeRemoteProgress,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = JarvisPalette.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp)
        ) {
        // MASTER POWER SWITCH (DEVICE-LOCAL)
        item {
            MasterPowerCard(
                enabled = settings.jarvisEnabled,
                accent = accent,
                onTogglePower = onSetJarvisEnabled
            )
        }

        // SERENE PURE-BLACK FLOATING HERO
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, bottom = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                MiniJarvisOrb(
                    finish = settings.hudColorTheme,
                    onClick = launchWakeOverlay,
                    size = 118.dp
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "Jarvis",
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = (-0.5).sp,
                    color = JarvisPalette.TextPrimary
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    val ready = settings.jarvisEnabled &&
                        telemetry.isDefaultAssistant &&
                        (settings.hasActiveCloudKey() || settings.provider == AiProvider.LOCAL_ONLY)
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    !settings.jarvisEnabled -> JarvisPalette.Danger
                                    ready -> JarvisPalette.Success
                                    else -> accent
                                }
                            )
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = when {
                            !settings.jarvisEnabled -> "Standby · Mic & overlays stopped"
                            settings.hasActiveCloudKey() || settings.provider == AiProvider.LOCAL_ONLY -> {
                                val wakeHint = if (settings.wakeWordEnabled && telemetry.micGranted) {
                                    "Say \"${settings.wakeWordModel.displayName}\" or hold power"
                                } else {
                                    "Hold power to wake"
                                }
                                "$activeModelLabel  ·  $wakeHint"
                            }
                            else -> "Add an API key to connect"
                        },
                        fontSize = 13.sp,
                        color = if (settings.jarvisEnabled) JarvisPalette.TextSecondary else JarvisPalette.Danger.copy(alpha = 0.85f)
                    )
                }

                Spacer(Modifier.height(18.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HeroActionPill(
                        label = if (isHyperIslandPrimary && settings.jarvisBallHomeScreenOnly) "Wake Jarvis" else "Preview wake",
                        icon = JarvisIcons.Wave,
                        accent = if (settings.jarvisEnabled) accent else JarvisPalette.TextTertiary,
                        enabled = settings.jarvisEnabled,
                        onClick = launchWakeOverlay
                    )
                    HeroActionPill(
                        label = "Test voice",
                        icon = JarvisIcons.Speaker,
                        accent = JarvisPalette.TextPrimary,
                        onClick = { onTestVoice(null) }
                    )
                }
            }
        }

        // GROUP 1: INTELLIGENCE
        item {
            SettingsGroup(title = "Intelligence") {
                NavigationRow(
                    icon = JarvisIcons.Key,
                    title = "Provider & API key",
                    value = keyStatusLabel,
                    valueColor = if (settings.hasActiveCloudKey() || settings.provider == AiProvider.LOCAL_ONLY) {
                        JarvisPalette.TextSecondary
                    } else accent,
                    onClick = { activeSheet = ActiveSettingsSheet.API_KEY }
                )
                GroupDivider()
                val modelSummary = if (settings.provider == AiProvider.GEMINI) {
                    val liveTag = if (settings.liveVoiceModeEnabled) " · Live" else ""
                    "$activeModelLabel · ${ThinkingLevel.fromStored(settings.thinkingLevel).displayName}$liveTag"
                } else {
                    activeModelLabel
                }
                NavigationRow(
                    icon = JarvisIcons.Sparkle,
                    title = "Model & speed",
                    value = modelSummary,
                    onClick = { activeSheet = ActiveSettingsSheet.MODEL }
                )
                GroupDivider()
                NavigationRow(
                    icon = JarvisIcons.Shield,
                    title = "Safety & confirmations",
                    value = settings.safetyMode.displayName,
                    onClick = { activeSheet = ActiveSettingsSheet.SAFETY }
                )
            }
        }

        // GROUP 2: VOICE & APPEARANCE
        item {
            SettingsGroup(title = "Voice & appearance") {
                val shortLang = when (settings.languageMode) {
                    com.jarvis.assistant.agent.JarvisLanguageMode.BILINGUAL_EN_DE -> "EN + DE"
                    com.jarvis.assistant.agent.JarvisLanguageMode.ENGLISH_ONLY -> "English"
                    com.jarvis.assistant.agent.JarvisLanguageMode.GERMAN_ONLY -> "Deutsch"
                }
                val voiceSummary = if (settings.hasDistinctBilingualVoices()) {
                    "EN: ${settings.voiceProfileEn.geminiVoiceName} · DE: ${settings.voiceProfileDe.geminiVoiceName}"
                } else {
                    val activeLang = if (settings.languageMode == com.jarvis.assistant.agent.JarvisLanguageMode.GERMAN_ONLY) {
                        com.jarvis.assistant.agent.SpokenLanguage.GERMAN
                    } else {
                        com.jarvis.assistant.agent.SpokenLanguage.ENGLISH
                    }
                    "$shortLang · ${settings.resolveVoiceForLanguage(activeLang).geminiVoiceName}"
                }
                NavigationRow(
                    icon = JarvisIcons.Voice,
                    title = "Voice & language",
                    value = voiceSummary,
                    onClick = { activeSheet = ActiveSettingsSheet.VOICE }
                )
                GroupDivider()
                ToggleRow(
                    icon = JarvisIcons.Wave,
                    title = "Say \"${settings.wakeWordModel.displayName}\" to wake",
                    checked = settings.wakeWordEnabled,
                    accent = accent,
                    onCheckedChange = { enabled ->
                        if (enabled && !telemetry.micGranted) {
                            permLauncher.launch(runtimePermissions)
                        }
                        onUpdateSettings { it.copy(wakeWordEnabled = enabled) }
                    }
                )
                GroupDivider()
                val vpLocked = settings.voiceprintLockEnabled && settings.hasEnrolledVoiceprint()
                NavigationRow(
                    icon = JarvisIcons.Shield,
                    title = "Wake word & voiceprint",
                    value = if (vpLocked) "${settings.wakeWordModel.displayName} · Locked" else settings.wakeWordModel.displayName,
                    valueColor = if (vpLocked) JarvisPalette.Success else JarvisPalette.TextSecondary,
                    onClick = { activeSheet = ActiveSettingsSheet.WAKE_IDENTITY }
                )
                GroupDivider()
                FinishSwatchRow(
                    selected = settings.hudColorTheme,
                    onSelect = { f -> onUpdateSettings { it.copy(hudColorTheme = f) } }
                )
                GroupDivider()
                ToggleRow(
                    icon = JarvisIcons.Eye,
                    title = "Show live text",
                    checked = settings.showOverlayCaptions,
                    accent = accent,
                    onCheckedChange = { v -> onUpdateSettings { it.copy(showOverlayCaptions = v) } }
                )
                GroupDivider()
                ToggleRow(
                    icon = JarvisIcons.Sliders,
                    title = "Hands-free follow-up",
                    checked = settings.continuousConversation,
                    accent = accent,
                    onCheckedChange = { v -> onUpdateSettings { it.copy(continuousConversation = v) } }
                )
                GroupDivider()
                ToggleRow(
                    icon = JarvisIcons.Bell,
                    title = "Sound cues",
                    checked = settings.soundEffectsEnabled,
                    accent = accent,
                    onCheckedChange = { v -> onUpdateSettings { it.copy(soundEffectsEnabled = v) } }
                )
            }
        }

        // GROUP 3: MESH DEVICES (UNIFIED N-DEVICE MESH v5.0.0)
        item {
            val selfRecord = meshDevices.firstOrNull { it.isSelf || it.deviceId == settings.deviceId }
                ?: MeshDeviceRecord(
                    deviceId = settings.deviceId.ifBlank { "dev_local" },
                    displayName = settings.effectiveDeviceName(),
                    deviceType = MeshDeviceType.normalizeWire(settings.deviceType),
                    platform = "android",
                    batteryPct = telemetry.batteryPercent,
                    charging = telemetry.isCharging,
                    online = true,
                    isSelf = true
                )
            val remoteDevices = meshDevices.filter { !it.revoked && !it.isSelf && it.deviceId != settings.deviceId }
            val onlineCount = remoteDevices.count { it.online }
            val headerSuffix = when {
                remoteDevices.isEmpty() -> "Standalone"
                onlineCount > 0 -> "$onlineCount of ${remoteDevices.size} online"
                else -> "${remoteDevices.size} paired · offline"
            }

            SettingsGroup(title = "Mesh Devices · $headerSuffix") {
                val selfIsPriority = settings.isPriorityDevice(selfRecord.deviceId, selfRecord.deviceType)
                // This Device card at top
                MeshDeviceRow(
                    device = selfRecord,
                    isSelf = true,
                    isPriority = selfIsPriority,
                    accent = accent,
                    onTogglePriority = {
                        onSetPriorityMeshDevice(selfRecord.deviceId, selfRecord.deviceType, !selfIsPriority)
                    },
                    onClick = {
                        onClearMeshStatus()
                        selectedMeshDeviceId = selfRecord.deviceId
                        activeSheet = ActiveSettingsSheet.MESH_DEVICE_EDITOR
                    }
                )
                GroupDivider()

                // All Mesh Devices (online & offline)
                if (remoteDevices.isEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = JarvisIcons.Mesh,
                            contentDescription = null,
                            tint = JarvisPalette.TextTertiary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = "No other mesh devices yet. Show QR or scan from Windows, iPad, or Android.",
                            fontSize = 12.5.sp,
                            color = JarvisPalette.TextSecondary
                        )
                    }
                } else {
                    remoteDevices.forEachIndexed { idx, peer ->
                        val peerIsPriority = settings.isPriorityDevice(peer.deviceId, peer.deviceType)
                        MeshDeviceRow(
                            device = peer,
                            isSelf = false,
                            isControlled = activeRemoteTarget?.deviceId == peer.deviceId,
                            isPriority = peerIsPriority,
                            accent = accent,
                            onTogglePriority = {
                                onSetPriorityMeshDevice(peer.deviceId, peer.deviceType, !peerIsPriority)
                            },
                            onClick = {
                                onClearMeshStatus()
                                selectedMeshDeviceId = peer.deviceId
                                activeSheet = ActiveSettingsSheet.MESH_DEVICE_EDITOR
                            }
                        )
                        if (idx < remoteDevices.lastIndex) GroupDivider()
                    }
                }

                GroupDivider()
                ToggleRowWithSubtitle(
                    icon = JarvisIcons.Sliders,
                    title = "Live Clipboard Auto-Sync",
                    subtitle = "Off by default · skips passwords & banking apps",
                    checked = settings.liveClipboardAutoSync,
                    accent = accent,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(liveClipboardAutoSync = enabled) }
                    }
                )
                GroupDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MeshQuickActionButton(
                        label = "Add Device (Show QR)",
                        icon = JarvisIcons.QrCode,
                        accent = accent,
                        primary = true,
                        modifier = Modifier.weight(1f),
                        onClick = { activeSheet = ActiveSettingsSheet.MESH_ADD_DEVICE_QR }
                    )
                    MeshQuickActionButton(
                        label = "Scan Mesh QR",
                        icon = JarvisIcons.Mesh,
                        accent = JarvisPalette.TextPrimary,
                        primary = false,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            meshQrScanLauncher.launch(Intent(context, QrScannerActivity::class.java))
                        }
                    )
                }
            }
        }

        // GROUP 4: PROACTIVE & ECOSYSTEM
        item {
            val haConfigured = settings.homeAssistantUrl.isNotBlank() && settings.homeAssistantToken.isNotBlank()
            val alexaConfigured = settings.alexaVoiceMonkeyToken.isNotBlank() || settings.alexaWebhookUrl.isNotBlank()
            val pcConfigured = settings.pcBridgeUrl.isNotBlank() && settings.pcBridgeToken.isNotBlank()
            val connectedParts = buildList {
                if (settings.isGoogleWorkspaceConnected()) add("Google")
                if (settings.isSpotifyConnected()) add("Spotify")
                if (haConfigured) add("HA")
                if (alexaConfigured) add("Alexa")
                if (pcLinkState.connected) add("PC Live")
                else if (pcConfigured) add("PC")
            }
            val ecosystemLabel = if (connectedParts.isEmpty()) "Configure" else connectedParts.joinToString(" · ")
            SettingsGroup(title = "Proactive & ecosystem") {
                ToggleRow(
                    icon = JarvisIcons.Speaker,
                    title = "Bluetooth message whisper",
                    checked = settings.bluetoothWhisperEnabled,
                    accent = accent,
                    onCheckedChange = { v -> onUpdateSettings { it.copy(bluetoothWhisperEnabled = v) } }
                )
                GroupDivider()
                NavigationRow(
                    icon = JarvisIcons.Sliders,
                    title = "Ecosystem & integrations",
                    value = ecosystemLabel,
                    valueColor = if (connectedParts.isNotEmpty()) JarvisPalette.Success else JarvisPalette.TextSecondary,
                    onClick = { activeSheet = ActiveSettingsSheet.ECOSYSTEM }
                )
                GroupDivider()
                NavigationRow(
                    icon = JarvisIcons.Clock,
                    title = "Routines & reminders",
                    value = "${protocols.size} · ${reminders.size} active",
                    onClick = { activeSheet = ActiveSettingsSheet.ROUTINES }
                )
            }
        }

        // GROUP 4: THIS DEVICE
        item {
            SettingsGroup(title = telemetry.deviceModel.ifBlank { "This device" }) {
                NavigationRow(
                    icon = JarvisIcons.Phone,
                    title = "Default assistant",
                    value = if (telemetry.isDefaultAssistant) "Active" else "Set up",
                    valueColor = if (telemetry.isDefaultAssistant) JarvisPalette.Success else accent,
                    onClick = { DeviceSetupHelper.openDefaultAssistantSettings(context) }
                )
                GroupDivider()
                NavigationRow(
                    icon = JarvisIcons.Shield,
                    title = "Device permissions",
                    value = "$readyCount of 7 ready",
                    valueColor = if (readyCount >= 6) JarvisPalette.Success else JarvisPalette.TextSecondary,
                    onClick = { activeSheet = ActiveSettingsSheet.PERMISSIONS }
                )
                GroupDivider()
                val islandRowTitle = if (telemetry.supportsXiaomiHyperIsland) {
                    "HyperIsland"
                } else {
                    "Live Updates"
                }
                val islandRowValue = when {
                    !settings.hyperIslandEnabled -> "Off"
                    telemetry.isLiveIslandReady -> "Active"
                    telemetry.isLiveIslandSupported -> "Enable"
                    else -> "Android 16+"
                }
                val islandRowColor = when {
                    !settings.hyperIslandEnabled -> JarvisPalette.TextTertiary
                    telemetry.isLiveIslandReady -> JarvisPalette.Success
                    telemetry.isLiveIslandSupported -> accent
                    else -> JarvisPalette.TextTertiary
                }
                NavigationRow(
                    icon = JarvisIcons.Sparkle,
                    title = islandRowTitle,
                    value = islandRowValue,
                    valueColor = islandRowColor,
                    onClick = { activeSheet = ActiveSettingsSheet.HYPER_ISLAND }
                )
            }
        }

        // GROUP 5: SMART NOTES (v6.2.0)
        item {
            val pinnedCount = notes.count { it.pinned }
            val notesSummary = when {
                notes.isEmpty() -> "Empty"
                pinnedCount > 0 -> "${notes.size} saved · $pinnedCount pinned"
                else -> "${notes.size} saved"
            }
            SettingsGroup(title = "Notes") {
                NavigationRow(
                    icon = JarvisIcons.Note,
                    title = "Smart Notes",
                    value = notesSummary,
                    valueColor = if (notes.isNotEmpty()) accent else JarvisPalette.TextSecondary,
                    onClick = { activeSheet = ActiveSettingsSheet.NOTES }
                )
                GroupDivider()
                ToggleRowWithSubtitle(
                    icon = JarvisIcons.Eye,
                    title = "Auto-show floating note window",
                    subtitle = "Open live Note Studio over any app when Jarvis takes notes",
                    checked = settings.notesAutoShowWindow,
                    accent = accent,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(notesAutoShowWindow = enabled) }
                    }
                )
            }
        }

        // GROUP 4: DATA
        item {
            SettingsGroup(title = "Data") {
                NavigationRow(
                    icon = JarvisIcons.Bookmark,
                    title = "Memory",
                    value = if (memories.isEmpty()) "Empty" else "${memories.size} saved",
                    onClick = { activeSheet = ActiveSettingsSheet.MEMORY }
                )
                GroupDivider()
                NavigationRow(
                    icon = JarvisIcons.Clock,
                    title = "Activity log",
                    value = if (auditLogs.isEmpty()) "None" else "${auditLogs.size}",
                    onClick = { activeSheet = ActiveSettingsSheet.ACTIVITY }
                )
            }
        }

        // GROUP 6: ABOUT
        item {
            SettingsGroup(title = "About") {
                NavigationRow(
                    icon = JarvisIcons.Info,
                    title = "About J.A.R.V.I.S.",
                    value = "v${BuildConfig.VERSION_NAME}",
                    onClick = { activeSheet = ActiveSettingsSheet.ABOUT }
                )
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
        }
    }

    activeSheet?.let { sheet ->
        JarvisSheetHost(
            sheet = sheet,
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
            selectedMeshDeviceId = selectedMeshDeviceId,
            meshStatusMessage = meshStatusMessage,
            registeredToolsCount = registeredToolsCount,
            updateCheckUi = updateCheckUi,
            meshTokenUsage = meshTokenUsage,
            integrationsStatusMessage = integrationsStatusMessage,
            oauthInProgress = oauthInProgress,
            accent = accent,
            onDismiss = { activeSheet = null },
            onUpdateSettings = onUpdateSettings,
            onChangeCurrency = onChangeCurrency,
            onResetTokenUsage = onResetTokenUsage,
            onTestVoice = onTestVoice,
            onTestHyperIsland = onTestHyperIsland,
            onRequestRuntimePermissions = { permLauncher.launch(runtimePermissions) },
            onRecordVoiceprintSample = onRecordVoiceprintSample,
            onTestVoiceprint = onTestVoiceprint,
            onClearVoiceprints = onClearVoiceprints,
            onPairPcQr = onPairPcQr,
            onReconnectPc = onReconnectPc,
            onGetHostQrSession = onGetHostQrSession,
            onUpdateMeshDevice = onUpdateMeshDevice,
            onSetPriorityMeshDevice = onSetPriorityMeshDevice,
            onPingMeshDevice = onPingMeshDevice,
            onLeaveMesh = onLeaveMesh,
            onCheckForUpdates = onCheckForUpdates,
            onDeleteMemory = onDeleteMemory,
            onSaveNote = onSaveNote,
            onToggleNoteCheckbox = onToggleNoteCheckbox,
            onToggleNotePin = onToggleNotePin,
            onDeleteNote = onDeleteNote,
            onOpenNoteFloatingWindow = onOpenNoteFloatingWindow,
            onExportNoteToKeep = onExportNoteToKeep,
            onConnectGoogleWorkspace = onConnectGoogleWorkspace,
            onDisconnectGoogleWorkspace = onDisconnectGoogleWorkspace,
            onSyncGoogleDriveNotes = onSyncGoogleDriveNotes,
            onConnectSpotify = onConnectSpotify,
            onDisconnectSpotify = onDisconnectSpotify,
            onTestAllIntegrations = onTestAllIntegrations,
            onClearIntegrationsStatus = onClearIntegrationsStatus,
            onDeleteProtocol = onDeleteProtocol,
            onCancelReminder = onCancelReminder,
            onClearAuditLogs = onClearAuditLogs
        )
    }
}

@Composable
private fun MasterPowerCard(
    enabled: Boolean,
    accent: Color,
    onTogglePower: (Boolean) -> Unit
) {
    val statusColor = if (enabled) JarvisPalette.Success else JarvisPalette.Danger
    val cardSurface = if (enabled) JarvisPalette.Graphite else Color(0xFF1A0F12)
    val borderColor = if (enabled) {
        JarvisPalette.Success.copy(alpha = 0.36f)
    } else {
        JarvisPalette.Danger.copy(alpha = 0.44f)
    }

    Surface(
        color = cardSurface,
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(0.9.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onTogglePower(!enabled) }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(statusColor.copy(alpha = 0.14f))
                    .border(0.8.dp, statusColor.copy(alpha = 0.42f), CircleShape)
            ) {
                Icon(
                    imageVector = JarvisIcons.Power,
                    contentDescription = "J.A.R.V.I.S. Power",
                    tint = statusColor,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "J.A.R.V.I.S. Power",
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = JarvisPalette.TextPrimary
                )
                Spacer(Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(statusColor)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (enabled) {
                            "ON — Active"
                        } else {
                            "OFF — Standby (Mic & Overlays Stopped)"
                        },
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (enabled) JarvisPalette.Success else JarvisPalette.Danger.copy(alpha = 0.92f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = enabled,
                onCheckedChange = onTogglePower,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color(0xFF0A0A0C),
                    checkedTrackColor = JarvisPalette.Success,
                    uncheckedThumbColor = JarvisPalette.Danger.copy(alpha = 0.92f),
                    uncheckedTrackColor = JarvisPalette.Danger.copy(alpha = 0.22f),
                    uncheckedBorderColor = JarvisPalette.Danger.copy(alpha = 0.55f)
                )
            )
        }
    }
}

@Composable
private fun HeroActionPill(
    label: String,
    icon: ImageVector,
    accent: Color,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Surface(
        color = JarvisPalette.PillSurface,
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(0.6.dp, JarvisPalette.HairlineStrong),
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
            Text(
                text = label,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                color = if (enabled) JarvisPalette.TextPrimary else JarvisPalette.TextTertiary
            )
        }
    }
}

@Composable
private fun SettingsGroup(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            color = JarvisPalette.TextSecondary,
            modifier = Modifier.padding(start = 6.dp, bottom = 8.dp)
        )
        Surface(
            color = JarvisPalette.Graphite,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(0.5.dp, JarvisPalette.Hairline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(content = content)
        }
    }
}

@Composable
private fun NavigationRow(
    icon: ImageVector,
    title: String,
    value: String,
    valueColor: Color = JarvisPalette.TextSecondary,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = JarvisPalette.TextSecondary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(14.dp))
        Text(
            text = title,
            fontSize = 15.sp,
            color = JarvisPalette.TextPrimary,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = value,
            fontSize = 13.5.sp,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.width(4.dp))
        Icon(
            imageVector = JarvisIcons.ChevronRight,
            contentDescription = null,
            tint = JarvisPalette.TextTertiary,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun ToggleRow(
    icon: ImageVector,
    title: String,
    checked: Boolean,
    accent: Color,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = JarvisPalette.TextSecondary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(14.dp))
        Text(
            text = title,
            fontSize = 15.sp,
            color = JarvisPalette.TextPrimary,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF0A0A0C),
                checkedTrackColor = accent,
                uncheckedThumbColor = JarvisPalette.TextSecondary,
                uncheckedTrackColor = JarvisPalette.Elevated,
                uncheckedBorderColor = JarvisPalette.HairlineStrong
            )
        )
    }
}

@Composable
private fun ToggleRowWithSubtitle(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    accent: Color,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = JarvisPalette.TextSecondary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 15.sp,
                color = JarvisPalette.TextPrimary
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = JarvisPalette.TextSecondary
            )
        }
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF0A0A0C),
                checkedTrackColor = accent,
                uncheckedThumbColor = JarvisPalette.TextSecondary,
                uncheckedTrackColor = JarvisPalette.Elevated,
                uncheckedBorderColor = JarvisPalette.HairlineStrong
            )
        )
    }
}

@Composable
private fun FinishSwatchRow(
    selected: HudColorTheme,
    onSelect: (HudColorTheme) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = JarvisIcons.Palette,
            contentDescription = null,
            tint = JarvisPalette.TextSecondary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(14.dp))
        Text(
            text = "Finish",
            fontSize = 15.sp,
            color = JarvisPalette.TextPrimary,
            modifier = Modifier.weight(1f)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            HudColorTheme.entries.forEach { finish ->
                val isSelected = finish == selected
                val swatchColor = Color(finish.primaryArgb)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .then(
                            if (isSelected) Modifier.border(1.5.dp, swatchColor, CircleShape)
                            else Modifier.border(0.6.dp, JarvisPalette.HairlineStrong, CircleShape)
                        )
                        .clickable { onSelect(finish) }
                ) {
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(swatchColor)
                    )
                }
            }
        }
    }
}

@Composable
private fun TargetDevicePickerPill(
    selfName: String,
    activeRemoteTarget: ActiveRemoteTarget?,
    remotePeers: List<MeshDeviceRecord>,
    accent: Color,
    onSelectTarget: (String?, String?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val isControllingRemote = activeRemoteTarget != null
    val onlinePeers = remotePeers.filter { it.online }
    val offlinePeers = remotePeers.filter { !it.online }

    Box {
        Surface(
            color = if (isControllingRemote) accent.copy(alpha = 0.16f) else JarvisPalette.PillSurface,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(
                0.7.dp,
                if (isControllingRemote) accent.copy(alpha = 0.72f) else JarvisPalette.HairlineStrong
            ),
            modifier = Modifier.clickable { expanded = true }
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
            ) {
                if (isControllingRemote) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(accent)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Controlling: ${activeRemoteTarget.displayName}",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Spacer(Modifier.width(6.dp))
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(accent.copy(alpha = 0.20f))
                            .clickable {
                                expanded = false
                                onSelectTarget(null, null)
                            }
                    ) {
                        Icon(
                            imageVector = JarvisIcons.Close,
                            contentDescription = "Exit Remote Control",
                            tint = accent,
                            modifier = Modifier.size(11.dp)
                        )
                    }
                } else {
                    Icon(
                        imageVector = JarvisIcons.Phone,
                        contentDescription = null,
                        tint = JarvisPalette.TextSecondary,
                        modifier = Modifier.size(13.dp)
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = "This Phone",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = JarvisPalette.TextPrimary,
                        maxLines = 1
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = JarvisIcons.ChevronDown,
                        contentDescription = "Choose Target Device",
                        tint = JarvisPalette.TextSecondary,
                        modifier = Modifier.size(13.dp)
                    )
                }
            }
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = JarvisPalette.Graphite
        ) {
            DropdownMenuItem(
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(JarvisPalette.Success)
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f, fill = false)) {
                            Text(
                                text = "This Phone",
                                fontSize = 13.5.sp,
                                fontWeight = if (!isControllingRemote) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (!isControllingRemote) accent else JarvisPalette.TextPrimary
                            )
                            Text(
                                text = selfName,
                                fontSize = 11.sp,
                                color = JarvisPalette.TextSecondary
                            )
                        }
                        if (!isControllingRemote) {
                            Spacer(Modifier.width(8.dp))
                            Icon(JarvisIcons.Check, contentDescription = null, tint = accent, modifier = Modifier.size(15.dp))
                        }
                    }
                },
                onClick = {
                    expanded = false
                    onSelectTarget(null, null)
                }
            )

            if (onlinePeers.isNotEmpty() || offlinePeers.isNotEmpty()) {
                HorizontalDivider(thickness = 0.5.dp, color = JarvisPalette.Hairline)
            }

            onlinePeers.forEach { peer ->
                val isSelected = activeRemoteTarget?.deviceId == peer.deviceId
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(JarvisPalette.Success)
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f, fill = false)) {
                                Text(
                                    text = peer.displayName,
                                    fontSize = 13.5.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (isSelected) accent else JarvisPalette.TextPrimary
                                )
                                Text(
                                    text = "${MeshDeviceType.fromWire(peer.deviceType).displayName} · Online",
                                    fontSize = 11.sp,
                                    color = JarvisPalette.TextSecondary
                                )
                            }
                            if (isSelected) {
                                Spacer(Modifier.width(8.dp))
                                Icon(JarvisIcons.Check, contentDescription = null, tint = accent, modifier = Modifier.size(15.dp))
                            }
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelectTarget(peer.deviceId, peer.displayName)
                    }
                )
            }

            offlinePeers.forEach { peer ->
                DropdownMenuItem(
                    enabled = false,
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(JarvisPalette.TextTertiary)
                            )
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(
                                    text = peer.displayName,
                                    fontSize = 13.sp,
                                    color = JarvisPalette.TextTertiary
                                )
                                Text(
                                    text = "${MeshDeviceType.fromWire(peer.deviceType).displayName} · Offline",
                                    fontSize = 11.sp,
                                    color = JarvisPalette.TextTertiary
                                )
                            }
                        }
                    },
                    onClick = {}
                )
            }

            if (isControllingRemote) {
                HorizontalDivider(thickness = 0.5.dp, color = JarvisPalette.Hairline)
                DropdownMenuItem(
                    text = {
                        Text(
                            text = "Exit Remote Control",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = JarvisPalette.Warning
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelectTarget(null, null)
                    }
                )
            }
        }
    }
}

@Composable
private fun ConfirmationActionBanner(
    headerTitle: String,
    toolName: String,
    summary: String,
    accent: Color,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = JarvisPalette.Warning.copy(alpha = 0.11f),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(0.9.dp, JarvisPalette.Warning.copy(alpha = 0.65f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = JarvisIcons.Shield,
                    contentDescription = null,
                    tint = JarvisPalette.Warning,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    text = headerTitle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = JarvisPalette.Warning,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Surface(
                    color = JarvisPalette.Elevated,
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(0.5.dp, JarvisPalette.HairlineStrong)
                ) {
                    Text(
                        text = toolName,
                        fontSize = 10.5.sp,
                        color = JarvisPalette.TextSecondary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = summary,
                fontSize = 13.5.sp,
                color = JarvisPalette.TextPrimary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onDeny,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.8.dp, JarvisPalette.HairlineStrong),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Deny", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextPrimary)
                }
                Button(
                    onClick = onApprove,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = accent,
                        contentColor = Color(0xFF0A0A0C)
                    ),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Approve", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun MeshDeviceRow(
    device: MeshDeviceRecord,
    isSelf: Boolean,
    isControlled: Boolean = false,
    isPriority: Boolean = false,
    accent: Color,
    onTogglePriority: () -> Unit = {},
    onClick: () -> Unit
) {
    val typeLabel = MeshDeviceType.fromWire(device.deviceType).displayName
    val platLabel = when (device.platform.lowercase()) {
        "windows" -> "Windows"
        "ipados" -> "iPadOS"
        "ios" -> "iOS"
        "android" -> "Android"
        else -> device.platform.replaceFirstChar { it.uppercase() }
    }
    val battPart = if (device.batteryPct in 0..100) {
        " · ${device.batteryPct}%${if (device.charging) " ⚡" else ""}"
    } else ""

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (isSelf || device.online) JarvisPalette.Success else JarvisPalette.TextTertiary)
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = device.displayName,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = JarvisPalette.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(Modifier.width(6.dp))
                Surface(
                    color = if (isSelf || isControlled) accent.copy(alpha = 0.16f) else JarvisPalette.Elevated,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(0.5.dp, if (isSelf || isControlled) accent.copy(alpha = 0.5f) else JarvisPalette.HairlineStrong)
                ) {
                    Text(
                        text = when {
                            isSelf -> "This Device · $typeLabel"
                            isControlled -> "Controlling · $typeLabel"
                            else -> typeLabel
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (isSelf || isControlled) accent else JarvisPalette.TextSecondary,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
                if (isPriority) {
                    Spacer(Modifier.width(5.dp))
                    Surface(
                        color = accent.copy(alpha = 0.20f),
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(0.6.dp, accent.copy(alpha = 0.72f))
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Icon(
                                imageVector = JarvisIcons.StarFilled,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier.size(10.dp)
                            )
                            Spacer(Modifier.width(3.dp))
                            Text(
                                text = "PRIORITY",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = accent,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = buildString {
                    append(platLabel)
                    append(if (isSelf || device.online) " · Online" else " · Offline")
                    append(battPart)
                },
                fontSize = 12.sp,
                color = JarvisPalette.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(
            onClick = onTogglePriority,
            modifier = Modifier.size(34.dp)
        ) {
            Icon(
                imageVector = if (isPriority) JarvisIcons.StarFilled else JarvisIcons.Star,
                contentDescription = if (isPriority) "Remove priority $typeLabel" else "Set as priority $typeLabel",
                tint = if (isPriority) accent else JarvisPalette.TextTertiary,
                modifier = Modifier.size(17.dp)
            )
        }
        Spacer(Modifier.width(2.dp))
        Icon(
            imageVector = JarvisIcons.ChevronRight,
            contentDescription = null,
            tint = JarvisPalette.TextTertiary,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun MeshQuickActionButton(
    label: String,
    icon: ImageVector,
    accent: Color,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        color = if (primary) accent.copy(alpha = 0.14f) else JarvisPalette.Elevated,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(0.7.dp, if (primary) accent.copy(alpha = 0.5f) else JarvisPalette.HairlineStrong),
        modifier = modifier.clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = if (primary) accent else JarvisPalette.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun GroupDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 50.dp, end = 16.dp),
        thickness = 0.5.dp,
        color = JarvisPalette.Hairline
    )
}
