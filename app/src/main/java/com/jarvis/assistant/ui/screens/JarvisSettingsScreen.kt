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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.agent.JarvisMemory
import com.jarvis.assistant.agent.JarvisProtocol
import com.jarvis.assistant.agent.JarvisReminder
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.MeshDeviceRecord
import com.jarvis.assistant.agent.MeshDeviceType
import com.jarvis.assistant.agent.MeshPerDeviceSettings
import com.jarvis.assistant.agent.SpokenLanguage
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.assist.JarvisAssistActivity
import com.jarvis.assistant.device.DeviceTelemetry
import com.jarvis.assistant.device.DeviceSetupHelper
import com.jarvis.assistant.link.HostQrSession
import com.jarvis.assistant.link.PcLinkState
import com.jarvis.assistant.link.QrScannerActivity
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
    auditLogs: List<AuditLogEntry>,
    protocols: List<JarvisProtocol> = emptyList(),
    reminders: List<JarvisReminder> = emptyList(),
    voiceprintUi: VoiceprintUiState = VoiceprintUiState(),
    pcLinkState: PcLinkState = PcLinkState(),
    meshDevices: List<MeshDeviceRecord> = emptyList(),
    meshStatusMessage: String = "",
    registeredToolsCount: Int = 0,
    updateCheckUi: UpdateCheckUiState = UpdateCheckUiState(),
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onTestVoice: (SpokenLanguage?) -> Unit,
    onPermissionsUpdated: () -> Unit,
    onRecordVoiceprintSample: () -> Unit = {},
    onTestVoiceprint: () -> Unit = {},
    onClearVoiceprints: () -> Unit = {},
    onPairPcQr: (String, Boolean) -> Unit = { _, _ -> },
    onReconnectPc: () -> Unit = {},
    onGetHostQrSession: (Boolean) -> HostQrSession? = { null },
    onUpdateMeshDevice: (String, String?, String?, MeshPerDeviceSettings?, Boolean?) -> Unit = { _, _, _, _, _ -> },
    onPingMeshDevice: (String) -> Unit = {},
    onLeaveMesh: () -> Unit = {},
    onClearMeshStatus: () -> Unit = {},
    onCheckForUpdates: () -> Unit = {},
    onDeleteMemory: (Long) -> Unit,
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
        context.startActivity(
            Intent(context, JarvisAssistActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
        )
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(JarvisPalette.Obsidian),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp)
    ) {
        // SERENE PURE-BLACK FLOATING HERO
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 4.dp),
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
                    val ready = telemetry.isDefaultAssistant && (settings.hasActiveCloudKey() || settings.provider == AiProvider.LOCAL_ONLY)
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (ready) JarvisPalette.Success else accent)
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = if (settings.hasActiveCloudKey() || settings.provider == AiProvider.LOCAL_ONLY) {
                            val wakeHint = if (settings.wakeWordEnabled && telemetry.micGranted) {
                                "Say \"${settings.wakeWordModel.displayName}\" or hold power"
                            } else {
                                "Hold power to wake"
                            }
                            "$activeModelLabel  ·  $wakeHint"
                        } else {
                            "Add an API key to connect"
                        },
                        fontSize = 13.sp,
                        color = JarvisPalette.TextSecondary
                    )
                }

                Spacer(Modifier.height(18.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HeroActionPill(
                        label = "Preview wake",
                        icon = JarvisIcons.Wave,
                        accent = accent,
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
                NavigationRow(
                    icon = JarvisIcons.Voice,
                    title = "Voice & language",
                    value = "$shortLang · ${settings.voiceProfile.geminiVoiceName}",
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
                // This Device card at top
                MeshDeviceRow(
                    device = selfRecord,
                    isSelf = true,
                    accent = accent,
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
                        MeshDeviceRow(
                            device = peer,
                            isSelf = false,
                            accent = accent,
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

    activeSheet?.let { sheet ->
        JarvisSheetHost(
            sheet = sheet,
            settings = settings,
            telemetry = telemetry,
            memories = memories,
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
            accent = accent,
            onDismiss = { activeSheet = null },
            onUpdateSettings = onUpdateSettings,
            onTestVoice = onTestVoice,
            onRequestRuntimePermissions = { permLauncher.launch(runtimePermissions) },
            onRecordVoiceprintSample = onRecordVoiceprintSample,
            onTestVoiceprint = onTestVoiceprint,
            onClearVoiceprints = onClearVoiceprints,
            onPairPcQr = onPairPcQr,
            onReconnectPc = onReconnectPc,
            onGetHostQrSession = onGetHostQrSession,
            onUpdateMeshDevice = onUpdateMeshDevice,
            onPingMeshDevice = onPingMeshDevice,
            onLeaveMesh = onLeaveMesh,
            onCheckForUpdates = onCheckForUpdates,
            onDeleteMemory = onDeleteMemory,
            onDeleteProtocol = onDeleteProtocol,
            onCancelReminder = onCancelReminder,
            onClearAuditLogs = onClearAuditLogs
        )
    }
}

@Composable
private fun HeroActionPill(
    label: String,
    icon: ImageVector,
    accent: Color,
    onClick: () -> Unit
) {
    Surface(
        color = JarvisPalette.PillSurface,
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(0.6.dp, JarvisPalette.HairlineStrong),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
            Text(label, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextPrimary)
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
private fun MeshDeviceRow(
    device: MeshDeviceRecord,
    isSelf: Boolean,
    accent: Color,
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
                Spacer(Modifier.width(8.dp))
                Surface(
                    color = if (isSelf) accent.copy(alpha = 0.16f) else JarvisPalette.Elevated,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(0.5.dp, if (isSelf) accent.copy(alpha = 0.5f) else JarvisPalette.HairlineStrong)
                ) {
                    Text(
                        text = if (isSelf) "This Device · $typeLabel" else typeLabel,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (isSelf) accent else JarvisPalette.TextSecondary,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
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
        Spacer(Modifier.width(6.dp))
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
