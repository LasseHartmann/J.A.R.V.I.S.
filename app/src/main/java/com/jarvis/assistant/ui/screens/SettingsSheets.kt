package com.jarvis.assistant.ui.screens

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.assistant.BuildConfig
import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.AuditLogEntry
import com.jarvis.assistant.agent.CostCurrency
import com.jarvis.assistant.agent.GeminiModel
import com.jarvis.assistant.agent.JarvisLanguageMode
import com.jarvis.assistant.agent.JarvisMemory
import com.jarvis.assistant.agent.JarvisNote
import com.jarvis.assistant.agent.JarvisProtocol
import com.jarvis.assistant.agent.JarvisReminder
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.JarvisVoiceProfile
import com.jarvis.assistant.agent.LiveVoiceModel
import com.jarvis.assistant.agent.MeshDeviceRecord
import com.jarvis.assistant.agent.MeshDeviceType
import com.jarvis.assistant.agent.MeshPerDeviceSettings
import com.jarvis.assistant.agent.MeshTokenUsageSummary
import com.jarvis.assistant.agent.PersonaStyle
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.agent.SafetyMode
import com.jarvis.assistant.agent.SpokenLanguage
import com.jarvis.assistant.agent.ThinkingLevel
import com.jarvis.assistant.agent.TokenUsageTracker
import com.jarvis.assistant.agent.VoiceprintSensitivity
import com.jarvis.assistant.agent.WakeWordModel
import com.jarvis.assistant.assist.NoteMarkdownBlock
import com.jarvis.assistant.assist.NotesManager
import com.jarvis.assistant.device.DeviceTelemetry
import com.jarvis.assistant.integrations.OAuthLoopbackManager
import com.jarvis.assistant.tools.ManageNotesTool
import com.jarvis.assistant.device.DeviceSetupHelper
import com.jarvis.assistant.device.OemBackgroundKind
import com.jarvis.assistant.link.HostQrSession
import com.jarvis.assistant.link.MeshQrGenerator
import com.jarvis.assistant.link.PcLinkState
import com.jarvis.assistant.link.QrScannerActivity
import com.jarvis.assistant.ui.components.JarvisIcons
import com.jarvis.assistant.ui.theme.JarvisPalette
import com.jarvis.assistant.ui.viewmodel.JarvisAboutInfo
import com.jarvis.assistant.ui.viewmodel.UpdateCheckUiState
import com.jarvis.assistant.ui.viewmodel.VoiceprintUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

enum class ActiveSettingsSheet {
    API_KEY,
    MODEL,
    VOICE,
    WAKE_IDENTITY,
    SAFETY,
    MESH_DEVICE_EDITOR,
    MESH_ADD_DEVICE_QR,
    ECOSYSTEM,
    ROUTINES,
    PERMISSIONS,
    HYPER_ISLAND,
    NOTES,
    MEMORY,
    ACTIVITY,
    ABOUT
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JarvisSheetHost(
    sheet: ActiveSettingsSheet,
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
    selectedMeshDeviceId: String? = null,
    meshStatusMessage: String = "",
    registeredToolsCount: Int = 0,
    updateCheckUi: UpdateCheckUiState = UpdateCheckUiState(),
    meshTokenUsage: MeshTokenUsageSummary = MeshTokenUsageSummary(),
    integrationsStatusMessage: String = "",
    oauthInProgress: String = "",
    accent: Color,
    onDismiss: () -> Unit,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onChangeCurrency: (CostCurrency) -> Unit = { c -> onUpdateSettings { it.copy(costCurrency = c) } },
    onResetTokenUsage: () -> Unit = {},
    onTestVoice: (SpokenLanguage?) -> Unit,
    onTestHyperIsland: () -> Unit = {},
    onRequestRuntimePermissions: () -> Unit,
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
    onClearAuditLogs: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = JarvisPalette.Graphite,
        contentColor = JarvisPalette.TextPrimary,
        scrimColor = Color.Black.copy(alpha = 0.72f),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp)
                .padding(bottom = 26.dp)
        ) {
            when (sheet) {
                ActiveSettingsSheet.API_KEY -> ApiKeySheetContent(settings, accent, onUpdateSettings, onDismiss)
                ActiveSettingsSheet.MODEL -> ModelPickerSheetContent(settings, accent, onUpdateSettings, onDismiss)
                ActiveSettingsSheet.VOICE -> VoiceStudioSheetContent(settings, accent, onUpdateSettings, onTestVoice)
                ActiveSettingsSheet.WAKE_IDENTITY -> WakeIdentitySheetContent(
                    settings = settings,
                    voiceprintUi = voiceprintUi,
                    accent = accent,
                    onUpdateSettings = onUpdateSettings,
                    onRecordSample = onRecordVoiceprintSample,
                    onTestVoiceprint = onTestVoiceprint,
                    onClearVoiceprints = onClearVoiceprints
                )
                ActiveSettingsSheet.SAFETY -> SafetySheetContent(settings, accent, onUpdateSettings)
                ActiveSettingsSheet.MESH_DEVICE_EDITOR -> {
                    val target = meshDevices.firstOrNull { it.deviceId == selectedMeshDeviceId }
                        ?: meshDevices.firstOrNull { it.isSelf || it.deviceId == settings.deviceId }
                    if (target != null) {
                        MeshDeviceEditorSheetContent(
                            device = target,
                            isSelf = target.isSelf || target.deviceId == settings.deviceId,
                            hasPeers = meshDevices.any { !it.isSelf && !it.revoked && it.deviceId != settings.deviceId },
                            isPriority = settings.isPriorityDevice(target.deviceId, target.deviceType),
                            meshStatusMessage = meshStatusMessage,
                            accent = accent,
                            onTogglePriority = { cat, enabled ->
                                onSetPriorityMeshDevice(target.deviceId, cat, enabled)
                            },
                            onSave = { name, type, pds ->
                                onUpdateMeshDevice(target.deviceId, name, type, pds, null)
                                onDismiss()
                            },
                            onPing = { onPingMeshDevice(target.deviceId) },
                            onRemove = {
                                if (target.isSelf || target.deviceId == settings.deviceId) {
                                    onLeaveMesh()
                                } else {
                                    onUpdateMeshDevice(target.deviceId, null, null, null, true)
                                }
                                onDismiss()
                            }
                        )
                    } else {
                        SheetHeading("Mesh device", "No device selected.")
                    }
                }
                ActiveSettingsSheet.MESH_ADD_DEVICE_QR -> MeshAddDeviceQrSheetContent(
                    pcLinkState = pcLinkState,
                    accent = accent,
                    onGetHostQrSession = onGetHostQrSession,
                    onPairMeshQr = onPairPcQr,
                    onDone = onDismiss
                )
                ActiveSettingsSheet.ECOSYSTEM -> EcosystemSheetContent(
                    settings = settings,
                    pcLinkState = pcLinkState,
                    integrationsStatusMessage = integrationsStatusMessage,
                    oauthInProgress = oauthInProgress,
                    accent = accent,
                    onUpdateSettings = onUpdateSettings,
                    onConnectGoogleWorkspace = onConnectGoogleWorkspace,
                    onDisconnectGoogleWorkspace = onDisconnectGoogleWorkspace,
                    onSyncGoogleDriveNotes = onSyncGoogleDriveNotes,
                    onConnectSpotify = onConnectSpotify,
                    onDisconnectSpotify = onDisconnectSpotify,
                    onTestAllIntegrations = onTestAllIntegrations,
                    onClearIntegrationsStatus = onClearIntegrationsStatus,
                    onPairPcQr = onPairPcQr,
                    onReconnectPc = onReconnectPc,
                    onDone = onDismiss
                )
                ActiveSettingsSheet.ROUTINES -> RoutinesSheetContent(protocols, reminders, onDeleteProtocol, onCancelReminder)
                ActiveSettingsSheet.PERMISSIONS -> PermissionsSheetContent(telemetry, accent, onRequestRuntimePermissions)
                ActiveSettingsSheet.HYPER_ISLAND -> HyperIslandSheetContent(
                    settings = settings,
                    telemetry = telemetry,
                    accent = accent,
                    onUpdateSettings = onUpdateSettings,
                    onTestHyperIsland = onTestHyperIsland
                )
                ActiveSettingsSheet.NOTES -> NotesSheetContent(
                    notes = notes,
                    settings = settings,
                    accent = accent,
                    onUpdateSettings = onUpdateSettings,
                    onSaveNote = onSaveNote,
                    onToggleCheckbox = onToggleNoteCheckbox,
                    onTogglePin = onToggleNotePin,
                    onDeleteNote = onDeleteNote,
                    onExportToKeep = onExportNoteToKeep,
                    onSyncDriveNotes = onSyncGoogleDriveNotes,
                    onPopOutWindow = { noteId ->
                        onOpenNoteFloatingWindow(noteId)
                        onDismiss()
                    }
                )
                ActiveSettingsSheet.MEMORY -> MemorySheetContent(memories, onDeleteMemory)
                ActiveSettingsSheet.ACTIVITY -> ActivitySheetContent(auditLogs, onClearAuditLogs)
                ActiveSettingsSheet.ABOUT -> AboutJarvisSheetContent(
                    settings = settings,
                    meshDevices = meshDevices,
                    registeredToolsCount = registeredToolsCount,
                    updateCheckUi = updateCheckUi,
                    meshTokenUsage = meshTokenUsage,
                    accent = accent,
                    onChangeCurrency = onChangeCurrency,
                    onResetTokenUsage = onResetTokenUsage,
                    onCheckForUpdates = onCheckForUpdates
                )
            }
        }
    }
}

@Composable
private fun ApiKeySheetContent(
    settings: JarvisSettings,
    accent: Color,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onDone: () -> Unit
) {
    var reveal by remember { mutableStateOf(false) }

    SheetHeading("Provider & API key", "Keys are encrypted with Android Hardware Keystore.")
    Spacer(Modifier.height(16.dp))

    SegmentedRow(
        options = AiProvider.entries,
        selected = settings.provider,
        labelOf = {
            when (it) {
                AiProvider.GEMINI -> "Gemini"
                AiProvider.OPENAI_COMPATIBLE -> "OpenAI / Ollama"
                AiProvider.LOCAL_ONLY -> "Offline"
            }
        },
        accent = accent,
        onSelect = { p -> onUpdateSettings { it.copy(provider = p) } }
    )

    Spacer(Modifier.height(18.dp))

    when (settings.provider) {
        AiProvider.GEMINI -> {
            MinimalTextField(
                value = settings.geminiApiKey,
                onValueChange = { v -> onUpdateSettings { it.copy(geminiApiKey = v) } },
                label = "Gemini API key",
                placeholder = "AIza...",
                secret = !reveal,
                trailing = {
                    IconButton(onClick = { reveal = !reveal }) {
                        Icon(
                            if (reveal) JarvisIcons.EyeOff else JarvisIcons.Eye,
                            contentDescription = "Toggle visibility",
                            tint = JarvisPalette.TextSecondary
                        )
                    }
                }
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = if (settings.geminiApiKey.isNotBlank()) {
                    "Encrypted and active for Gemini 4 models & neural J.A.R.V.I.S. voice."
                } else {
                    "Without a key, Jarvis runs instant offline commands (torch, volume, apps, timers, diagnostics)."
                },
                fontSize = 12.5.sp,
                color = if (settings.geminiApiKey.isNotBlank()) JarvisPalette.Success else JarvisPalette.TextSecondary
            )
        }

        AiProvider.OPENAI_COMPATIBLE -> {
            Text(
                text = "1-tap ultra-fast inference presets",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = JarvisPalette.TextSecondary
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PresetChip(
                    label = "Groq LPU",
                    selected = settings.openAiBaseUrl.contains("api.groq.com", ignoreCase = true),
                    accent = accent,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onUpdateSettings {
                            it.copy(
                                provider = AiProvider.OPENAI_COMPATIBLE,
                                openAiBaseUrl = "https://api.groq.com/openai/v1",
                                openAiModel = "llama-3.3-70b-versatile"
                            )
                        }
                    }
                )
                PresetChip(
                    label = "Cerebras",
                    selected = settings.openAiBaseUrl.contains("api.cerebras.ai", ignoreCase = true),
                    accent = accent,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onUpdateSettings {
                            it.copy(
                                provider = AiProvider.OPENAI_COMPATIBLE,
                                openAiBaseUrl = "https://api.cerebras.ai/v1",
                                openAiModel = "llama-3.3-70b"
                            )
                        }
                    }
                )
                PresetChip(
                    label = "OpenAI",
                    selected = settings.openAiBaseUrl.contains("api.openai.com", ignoreCase = true),
                    accent = accent,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onUpdateSettings {
                            it.copy(
                                provider = AiProvider.OPENAI_COMPATIBLE,
                                openAiBaseUrl = "https://api.openai.com/v1",
                                openAiModel = "gpt-4o-mini"
                            )
                        }
                    }
                )
            }
            Spacer(Modifier.height(14.dp))
            MinimalTextField(
                value = settings.openAiBaseUrl,
                onValueChange = { v -> onUpdateSettings { it.copy(openAiBaseUrl = v) } },
                label = "Base URL",
                placeholder = "https://api.openai.com/v1"
            )
            Spacer(Modifier.height(10.dp))
            MinimalTextField(
                value = settings.openAiApiKey,
                onValueChange = { v -> onUpdateSettings { it.copy(openAiApiKey = v) } },
                label = "API key (optional for local Ollama)",
                placeholder = "sk-...",
                secret = !reveal,
                trailing = {
                    IconButton(onClick = { reveal = !reveal }) {
                        Icon(
                            if (reveal) JarvisIcons.EyeOff else JarvisIcons.Eye,
                            contentDescription = "Toggle visibility",
                            tint = JarvisPalette.TextSecondary
                        )
                    }
                }
            )
            Spacer(Modifier.height(10.dp))
            MinimalTextField(
                value = settings.openAiModel,
                onValueChange = { v -> onUpdateSettings { it.copy(openAiModel = v) } },
                label = "Model name",
                placeholder = "gpt-4o-mini"
            )
        }

        AiProvider.LOCAL_ONLY -> {
            Text(
                text = "Offline mode runs zero cloud requests. Direct voice controls execute natively on your device.",
                fontSize = 13.5.sp,
                color = JarvisPalette.TextSecondary
            )
        }
    }

    Spacer(Modifier.height(22.dp))
    Button(
        onClick = onDone,
        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
    ) {
        Text("Done", fontWeight = FontWeight.Medium, fontSize = 15.sp)
    }
}

@Composable
private fun PresetChip(
    label: String,
    selected: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        color = if (selected) accent.copy(alpha = 0.18f) else JarvisPalette.Elevated,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(if (selected) 1.dp else 0.6.dp, if (selected) accent else JarvisPalette.HairlineStrong),
        modifier = modifier.clickable(onClick = onClick)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(vertical = 9.dp, horizontal = 8.dp)
        ) {
            Text(
                text = label,
                fontSize = 12.5.sp,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                color = if (selected) accent else JarvisPalette.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ModelPickerSheetContent(
    settings: JarvisSettings,
    accent: Color,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onDone: () -> Unit
) {
    val selectedThinking = ThinkingLevel.fromStored(settings.thinkingLevel)

    SheetHeading("Model & speed", "Choose the Gemini tier, thinking speed, and Tier 2 escalation.")
    Spacer(Modifier.height(14.dp))

    SheetGroupBox {
        GeminiModel.entries.forEachIndexed { idx, model ->
            val selected = settings.geminiModel.equals(model.apiId, ignoreCase = true)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        onUpdateSettings { it.copy(geminiModel = model.apiId, provider = AiProvider.GEMINI) }
                    }
                    .padding(horizontal = 16.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = model.displayName,
                        fontSize = 15.sp,
                        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                        color = if (selected) accent else JarvisPalette.TextPrimary
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(model.description, fontSize = 12.sp, color = JarvisPalette.TextSecondary)
                }
                if (selected) {
                    Icon(JarvisIcons.Check, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
                }
            }
            if (idx < GeminiModel.entries.lastIndex) SheetDivider()
        }
    }

    Spacer(Modifier.height(18.dp))
    Text(
        text = "Thinking speed",
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        color = JarvisPalette.TextSecondary
    )
    Spacer(Modifier.height(8.dp))
    SegmentedRow(
        options = ThinkingLevel.entries,
        selected = selectedThinking,
        labelOf = { it.displayName },
        accent = accent,
        onSelect = { lvl -> onUpdateSettings { it.copy(thinkingLevel = lvl.apiValue) } }
    )
    Spacer(Modifier.height(6.dp))
    Text(
        text = selectedThinking.description,
        fontSize = 12.sp,
        color = JarvisPalette.TextSecondary
    )

    Spacer(Modifier.height(16.dp))
    SheetGroupBox {
        SheetToggleRow(
            title = "Gemini 4 Live Voice (~0.39s WebSocket · auto-fallback)",
            subtitle = "On-demand bidirectional speech-to-speech with StarkVoiceDSP, barge-in & instant Tier 1B fallback",
            checked = settings.liveVoiceModeEnabled,
            accent = accent,
            onCheckedChange = { enabled -> onUpdateSettings { it.copy(liveVoiceModeEnabled = enabled) } }
        )
    }

    if (settings.liveVoiceModeEnabled) {
        val selectedLiveModel = LiveVoiceModel.fromApiId(settings.liveVoiceModel)
        Spacer(Modifier.height(10.dp))
        Text(
            text = "Live voice model",
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = JarvisPalette.TextSecondary
        )
        Spacer(Modifier.height(6.dp))
        SegmentedRow(
            options = LiveVoiceModel.entries,
            selected = selectedLiveModel,
            labelOf = { it.displayName },
            accent = accent,
            onSelect = { lm -> onUpdateSettings { it.copy(liveVoiceModel = lm.apiId) } }
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = selectedLiveModel.description,
            fontSize = 12.sp,
            color = JarvisPalette.TextSecondary
        )
    }

    Spacer(Modifier.height(16.dp))
    SheetGroupBox {
        SheetToggleRow(
            title = "Auto-escalate complex tasks → Gemini 4 Neon",
            subtitle = "Routes deep reasoning, coding, debugging & planning to ${GeminiModel.fromApiId(settings.strongModel).displayName} (MEDIUM)",
            checked = settings.autoEscalateStrongModel,
            accent = accent,
            onCheckedChange = { enabled -> onUpdateSettings { it.copy(autoEscalateStrongModel = enabled) } }
        )
    }

    Spacer(Modifier.height(20.dp))
    Button(
        onClick = onDone,
        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
    ) {
        Text("Done", fontWeight = FontWeight.Medium, fontSize = 15.sp)
    }
}

@Composable
private fun AboutJarvisSheetContent(
    settings: JarvisSettings,
    meshDevices: List<MeshDeviceRecord>,
    registeredToolsCount: Int,
    updateCheckUi: UpdateCheckUiState,
    meshTokenUsage: MeshTokenUsageSummary = MeshTokenUsageSummary(),
    accent: Color,
    onChangeCurrency: (CostCurrency) -> Unit = {},
    onResetTokenUsage: () -> Unit = {},
    onCheckForUpdates: () -> Unit
) {
    val context = LocalContext.current
    val openUrl: (String) -> Unit = { url ->
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    val remoteDevices = meshDevices.filter { !it.revoked && !it.isSelf && it.deviceId != settings.deviceId }
    val onlineCount = remoteDevices.count { it.online }
    val meshSummary = when {
        remoteDevices.isEmpty() -> "Standalone"
        onlineCount > 0 -> "Mesh · $onlineCount/${remoteDevices.size} online"
        else -> "Mesh · ${remoteDevices.size} paired (offline)"
    }
    val activeModelLabel = when (settings.provider) {
        AiProvider.GEMINI -> GeminiModel.fromApiId(settings.geminiModel).displayName
        AiProvider.OPENAI_COMPATIBLE -> settings.openAiModel.ifBlank { "Custom OpenAI" }
        AiProvider.LOCAL_ONLY -> "Offline Reflex Core"
    }
    val thinkingLabel = ThinkingLevel.fromStored(settings.thinkingLevel).apiValue
    val strongLabel = GeminiModel.fromApiId(settings.strongModel).displayName
    val voiceSummaryLabel = if (settings.hasDistinctBilingualVoices()) {
        "EN: ${settings.voiceProfileEn.geminiVoiceName} · DE: ${settings.voiceProfileDe.geminiVoiceName}"
    } else {
        val activeLang = if (settings.languageMode == JarvisLanguageMode.GERMAN_ONLY) {
            SpokenLanguage.GERMAN
        } else {
            SpokenLanguage.ENGLISH
        }
        settings.resolveVoiceForLanguage(activeLang).geminiVoiceName
    }
    val voiceEngineLabel = when {
        !settings.ttsEnabled -> "Muted"
        settings.neuralJarvisVoice && settings.geminiApiKey.isNotBlank() ->
            "Gemini Neural ($voiceSummaryLabel)"
        else -> "Offline System Voice"
    }
    val liveVoiceLabel = when {
        !settings.liveVoiceModeEnabled -> "Off (Tier 1B REST)"
        settings.provider != AiProvider.GEMINI -> "Standby (Gemini only)"
        settings.geminiApiKey.isBlank() -> "Standby (add Gemini key)"
        settings.hasDistinctBilingualVoices() -> "Auto Neural TTS (distinct EN/DE voices)"
        else -> "Active · ${LiveVoiceModel.fromApiId(settings.liveVoiceModel).displayName} (~0.39s)"
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = JarvisAboutInfo.APP_NAME,
            fontSize = 24.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.6.sp,
            color = JarvisPalette.TextPrimary
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = JarvisAboutInfo.APP_ACRONYM,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = accent
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Version ${BuildConfig.VERSION_NAME}  ·  Build ${BuildConfig.VERSION_CODE}",
            fontSize = 12.sp,
            color = JarvisPalette.TextSecondary
        )
    }

    Spacer(Modifier.height(18.dp))
    MeshTokenSpendCard(
        settings = settings,
        summary = meshTokenUsage,
        accent = accent,
        onChangeCurrency = onChangeCurrency,
        onReset = onResetTokenUsage
    )

    Spacer(Modifier.height(18.dp))
    Text("System Diagnostics", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))
    SheetGroupBox {
        AboutDiagRow("Version", "v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})")
        SheetDivider()
        AboutDiagRow("Platform", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        SheetDivider()
        AboutDiagRow("Device", "${settings.effectiveDeviceName()} · ${MeshDeviceType.fromWire(settings.deviceType).displayName}")
        SheetDivider()
        AboutDiagRow("Mesh Status", meshSummary, valueColor = if (onlineCount > 0) JarvisPalette.Success else JarvisPalette.TextSecondary)
        SheetDivider()
        AboutDiagRow("AI Model", "$activeModelLabel · $thinkingLabel")
        SheetDivider()
        AboutDiagRow(
            "Auto-Escalation",
            if (settings.autoEscalateStrongModel) "On → $strongLabel" else "Off",
            valueColor = if (settings.autoEscalateStrongModel) accent else JarvisPalette.TextSecondary
        )
        SheetDivider()
        AboutDiagRow("Voice Engine", voiceEngineLabel)
        SheetDivider()
        AboutDiagRow(
            "Live Voice Mode",
            liveVoiceLabel,
            valueColor = if (liveVoiceLabel.startsWith("Active")) JarvisPalette.Success else JarvisPalette.TextSecondary
        )
        SheetDivider()
        AboutDiagRow("Registered Tools", "$registeredToolsCount tools")
    }

    Spacer(Modifier.height(16.dp))
    Text("Architecture & Security", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))
    SheetGroupBox {
        AboutBadgeRow("Gemini 4 Live WebSocket · Auto-Fallback", "~0.39s bidirectional audio + StarkVoiceDSP + Neon Tier 2")
        SheetDivider()
        AboutBadgeRow("On-Device Wake & Voiceprint", "Zero-VRAM CPU openWakeWord + SpeakerNet ONNX")
        SheetDivider()
        AboutBadgeRow("Encrypted N-Device Mesh", "End-to-end AES-256-GCM config & relay sync")
        SheetDivider()
        AboutBadgeRow("Privacy Shield & Safety Guard", "Blocks secret leaks; voice confirmation on sensitive actions")
        SheetDivider()
        AboutBadgeRow("Hardware Keystore Secrets", "API keys & mesh tokens encrypted via Android Keystore")
    }

    Spacer(Modifier.height(16.dp))
    Text("Repository & Updates", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))
    SheetGroupBox {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { openUrl(JarvisAboutInfo.GITHUB_REPO_URL) }
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("GitHub Repository", fontSize = 14.5.sp, color = JarvisPalette.TextPrimary)
                Text("github.com/LasseHartmann/J.A.R.V.I.S.", fontSize = 12.sp, color = JarvisPalette.TextSecondary)
            }
            Icon(JarvisIcons.ChevronRight, contentDescription = null, tint = JarvisPalette.TextTertiary, modifier = Modifier.size(18.dp))
        }
        SheetDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { openUrl(JarvisAboutInfo.GITHUB_RELEASES_URL) }
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Releases & Changelog", fontSize = 14.5.sp, color = JarvisPalette.TextPrimary)
                Text("Download APK, Windows installer & iOS builds", fontSize = 12.sp, color = JarvisPalette.TextSecondary)
            }
            Icon(JarvisIcons.ChevronRight, contentDescription = null, tint = JarvisPalette.TextTertiary, modifier = Modifier.size(18.dp))
        }
    }

    Spacer(Modifier.height(14.dp))
    Button(
        onClick = onCheckForUpdates,
        enabled = !updateCheckUi.checking,
        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
    ) {
        Text(
            text = if (updateCheckUi.checking) "Checking for Updates..." else "Check for Updates",
            fontWeight = FontWeight.Medium,
            fontSize = 14.5.sp
        )
    }

    if (updateCheckUi.statusMessage.isNotBlank()) {
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = updateCheckUi.statusMessage,
                fontSize = 12.5.sp,
                color = when {
                    updateCheckUi.updateAvailable -> accent
                    updateCheckUi.statusMessage.startsWith("Up to date") -> JarvisPalette.Success
                    else -> JarvisPalette.TextSecondary
                },
                modifier = Modifier.weight(1f)
            )
            if (updateCheckUi.updateAvailable) {
                TextButton(onClick = { openUrl(updateCheckUi.releaseUrl) }) {
                    Text("Open Release", color = accent, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }

    Spacer(Modifier.height(12.dp))
    Text(
        text = "Open-source cross-platform AI assistant for Android, Windows, and iOS/iPadOS.",
        fontSize = 11.5.sp,
        color = JarvisPalette.TextTertiary
    )
}

@Composable
private fun MeshTokenSpendCard(
    settings: JarvisSettings,
    summary: MeshTokenUsageSummary,
    accent: Color,
    onChangeCurrency: (CostCurrency) -> Unit,
    onReset: () -> Unit
) {
    val currency = settings.costCurrency
    val formattedTotal = TokenUsageTracker.formatCost(summary.totalCostUsd, currency)
    val hasUsage = summary.totalTokens > 0L || summary.requestCount > 0L || summary.totalCostUsd > 0.0
    val meshLabel = settings.meshId.trim().takeIf { it.isNotBlank() }?.let { id ->
        if (id.length > 14) id.take(14) else id
    } ?: "Active Mesh"

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = "Mesh Token Spend",
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = JarvisPalette.TextSecondary
        )
        Text(
            text = meshLabel,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = JarvisPalette.TextTertiary
        )
    }
    Spacer(Modifier.height(8.dp))

    SheetGroupBox {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = formattedTotal,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = (-0.5).sp,
                        color = accent
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "${TokenUsageTracker.formatTokenCount(summary.totalTokens)} tokens · ${summary.requestCount} requests",
                        fontSize = 12.5.sp,
                        color = JarvisPalette.TextSecondary
                    )
                }
                TextButton(
                    onClick = onReset,
                    enabled = hasUsage,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "Reset",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (hasUsage) JarvisPalette.Danger else JarvisPalette.TextTertiary
                    )
                }
            }

            if (hasUsage) {
                Spacer(Modifier.height(4.dp))
                val breakdownParts = buildList {
                    add("In ${TokenUsageTracker.formatTokenCount(summary.promptTokens)}")
                    add("Out ${TokenUsageTracker.formatTokenCount(summary.outputTokens)}")
                    if (summary.thoughtTokens > 0L) {
                        add("Think ${TokenUsageTracker.formatTokenCount(summary.thoughtTokens)}")
                    }
                    if (summary.cachedTokens > 0L) {
                        add("Cached ${TokenUsageTracker.formatTokenCount(summary.cachedTokens)}")
                    }
                }
                Text(
                    text = breakdownParts.joinToString(" · "),
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = JarvisPalette.TextTertiary
                )
            }

            Spacer(Modifier.height(12.dp))
            SegmentedRow(
                options = CostCurrency.entries,
                selected = currency,
                labelOf = { "${it.code} ${it.symbol}" },
                accent = accent,
                onSelect = onChangeCurrency
            )
        }

        val activeDevices = summary.devices.filter {
            it.totalTokens > 0L || it.requestCount > 0L || it.totalCostUsd > 0.0
        }
        if (activeDevices.isNotEmpty()) {
            SheetDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "By device",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = JarvisPalette.TextTertiary
                )
                activeDevices.forEach { dev ->
                    val isSelf = dev.deviceId == settings.deviceId
                    val label = dev.deviceName.ifBlank { dev.deviceId } + if (isSelf) " (this)" else ""
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = label,
                            fontSize = 13.sp,
                            color = JarvisPalette.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "${TokenUsageTracker.formatTokenCount(dev.totalTokens)} tok · ${TokenUsageTracker.formatCost(dev.totalCostUsd, currency)}",
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = JarvisPalette.TextSecondary
                        )
                    }
                }
            }
        }

        if (summary.models.isNotEmpty()) {
            SheetDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Top models",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = JarvisPalette.TextTertiary
                )
                summary.models.take(5).forEach { m ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = m.model,
                            fontSize = 12.5.sp,
                            color = JarvisPalette.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "${TokenUsageTracker.formatTokenCount(m.totalTokens)} · ${TokenUsageTracker.formatCost(m.costUsd, currency)}",
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = JarvisPalette.TextSecondary
                        )
                    }
                }
            }
        } else if (!hasUsage) {
            SheetDivider()
            Text(
                text = "Tracks Gemini LLM, Live Voice, Neural TTS & OpenAI calls across all paired devices in this mesh.",
                fontSize = 12.sp,
                color = JarvisPalette.TextTertiary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp)
            )
        }
    }
}

@Composable
private fun AboutDiagRow(
    label: String,
    value: String,
    valueColor: Color = JarvisPalette.TextPrimary
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 13.5.sp,
            color = JarvisPalette.TextSecondary,
            modifier = Modifier.weight(0.42f)
        )
        Text(
            text = value,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Medium,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(0.58f)
        )
    }
}

@Composable
private fun AboutBadgeRow(
    title: String,
    subtitle: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = JarvisIcons.Shield,
            contentDescription = null,
            tint = JarvisPalette.Success,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextPrimary)
            Text(subtitle, fontSize = 11.5.sp, color = JarvisPalette.TextSecondary)
        }
    }
}

@Composable
private fun VoiceStudioSheetContent(
    settings: JarvisSettings,
    accent: Color,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onTestVoice: (SpokenLanguage?) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            SheetHeading("Voice & language", "Bilingual EN/DE recognition & J.A.R.V.I.S. synthesis.")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Surface(
                color = JarvisPalette.Elevated,
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(0.6.dp, JarvisPalette.HairlineStrong),
                modifier = Modifier.clickable { onTestVoice(SpokenLanguage.ENGLISH) }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp)
                ) {
                    Icon(JarvisIcons.Play, contentDescription = null, tint = accent, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("EN", fontSize = 12.5.sp, color = JarvisPalette.TextPrimary)
                }
            }
            Surface(
                color = JarvisPalette.Elevated,
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(0.6.dp, JarvisPalette.HairlineStrong),
                modifier = Modifier.clickable { onTestVoice(SpokenLanguage.GERMAN) }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp)
                ) {
                    Icon(JarvisIcons.Play, contentDescription = null, tint = accent, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("DE", fontSize = 12.5.sp, color = JarvisPalette.TextPrimary)
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))
    SegmentedRow(
        options = JarvisLanguageMode.entries,
        selected = settings.languageMode,
        labelOf = {
            when (it) {
                JarvisLanguageMode.BILINGUAL_EN_DE -> "EN + DE"
                JarvisLanguageMode.ENGLISH_ONLY -> "English"
                JarvisLanguageMode.GERMAN_ONLY -> "Deutsch"
            }
        },
        accent = accent,
        onSelect = { m -> onUpdateSettings { it.copy(languageMode = m) } }
    )
    Spacer(Modifier.height(6.dp))
    Text(
        text = settings.languageMode.subtitle,
        fontSize = 12.sp,
        color = JarvisPalette.TextSecondary
    )

    Spacer(Modifier.height(16.dp))
    if (settings.languageMode == JarvisLanguageMode.BILINGUAL_EN_DE) {
        Text(
            text = "English Voice",
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = JarvisPalette.TextSecondary
        )
        Spacer(Modifier.height(8.dp))
        SheetGroupBox {
            JarvisVoiceProfile.entries.forEachIndexed { idx, profile ->
                val selected = settings.voiceProfileEn == profile
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onUpdateSettings { it.copy(voiceProfileEn = profile, voiceProfile = profile) }
                        }
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(profile.displayName, fontSize = 14.5.sp, color = if (selected) accent else JarvisPalette.TextPrimary)
                        Text(profile.subtitle, fontSize = 12.sp, color = JarvisPalette.TextSecondary)
                    }
                    if (selected) Icon(JarvisIcons.Check, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
                }
                if (idx < JarvisVoiceProfile.entries.lastIndex) SheetDivider()
            }
        }

        Spacer(Modifier.height(14.dp))
        Text(
            text = "German Voice (Deutsch)",
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = JarvisPalette.TextSecondary
        )
        Spacer(Modifier.height(8.dp))
        SheetGroupBox {
            JarvisVoiceProfile.entries.forEachIndexed { idx, profile ->
                val selected = settings.voiceProfileDe == profile
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onUpdateSettings { it.copy(voiceProfileDe = profile) }
                        }
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(profile.displayName, fontSize = 14.5.sp, color = if (selected) accent else JarvisPalette.TextPrimary)
                        Text(profile.subtitle, fontSize = 12.sp, color = JarvisPalette.TextSecondary)
                    }
                    if (selected) Icon(JarvisIcons.Check, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
                }
                if (idx < JarvisVoiceProfile.entries.lastIndex) SheetDivider()
            }
        }

        if (settings.hasDistinctBilingualVoices()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Distinct EN/DE voices automatically use Neural Streaming TTS per turn (matching voices use Gemini 4 Live).",
                fontSize = 11.5.sp,
                color = JarvisPalette.TextSecondary
            )
        }
    } else {
        val isGermanOnly = settings.languageMode == JarvisLanguageMode.GERMAN_ONLY
        val activeVoice = if (isGermanOnly) settings.voiceProfileDe else settings.voiceProfileEn
        SheetGroupBox {
            JarvisVoiceProfile.entries.forEachIndexed { idx, profile ->
                val selected = activeVoice == profile
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onUpdateSettings {
                                if (isGermanOnly) {
                                    it.copy(voiceProfileDe = profile, voiceProfile = profile)
                                } else {
                                    it.copy(voiceProfileEn = profile, voiceProfile = profile)
                                }
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(profile.displayName, fontSize = 14.5.sp, color = if (selected) accent else JarvisPalette.TextPrimary)
                        Text(profile.subtitle, fontSize = 12.sp, color = JarvisPalette.TextSecondary)
                    }
                    if (selected) Icon(JarvisIcons.Check, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
                }
                if (idx < JarvisVoiceProfile.entries.lastIndex) SheetDivider()
            }
        }
    }

    Spacer(Modifier.height(14.dp))
    SheetGroupBox {
        SheetToggleRow(
            title = "Gemini 4 Live Voice (~0.39s WebSocket · auto-fallback)",
            subtitle = "Instant bidirectional speech-to-speech; falls back seamlessly to Tier 1B",
            checked = settings.liveVoiceModeEnabled,
            accent = accent,
            onCheckedChange = { v -> onUpdateSettings { it.copy(liveVoiceModeEnabled = v) } }
        )
        SheetDivider()
        SheetToggleRow(
            title = "Neural Gemini audio",
            subtitle = "Higher realism British RP voice when Gemini key is set",
            checked = settings.neuralJarvisVoice,
            accent = accent,
            onCheckedChange = { v -> onUpdateSettings { it.copy(neuralJarvisVoice = v) } }
        )
        SheetDivider()
        SheetToggleRow(
            title = "Stark intercom acoustics",
            subtitle = "Presence EQ, broadcast leveling & subtle helmet sheen",
            checked = settings.intercomDspEnabled,
            accent = accent,
            onCheckedChange = { v -> onUpdateSettings { it.copy(intercomDspEnabled = v) } }
        )
        SheetDivider()
        SheetToggleRow(
            title = "Speak responses aloud",
            subtitle = "Turn off for silent visual subtitles only",
            checked = settings.ttsEnabled,
            accent = accent,
            onCheckedChange = { v -> onUpdateSettings { it.copy(ttsEnabled = v) } }
        )
        SheetDivider()
        SheetToggleRow(
            title = "Pause wake word when screen off",
            subtitle = "On-device ONNX detector (zero cloud audio); resumes on wake",
            checked = settings.wakeWordPauseScreenOff,
            accent = accent,
            onCheckedChange = { v -> onUpdateSettings { it.copy(wakeWordPauseScreenOff = v) } }
        )
    }

    Spacer(Modifier.height(14.dp))
    SegmentedRow(
        options = PersonaStyle.entries,
        selected = settings.personaStyle,
        labelOf = { it.displayName },
        accent = accent,
        onSelect = { p -> onUpdateSettings { it.copy(personaStyle = p) } }
    )

    Spacer(Modifier.height(12.dp))
    MinimalTextField(
        value = settings.userTitle,
        onValueChange = { v -> onUpdateSettings { it.copy(userTitle = v) } },
        label = "Address me as",
        placeholder = "Sir"
    )

    Spacer(Modifier.height(12.dp))
    Text(
        text = "Pace  ${"%.2f".format(settings.ttsSpeechRate)}x",
        fontSize = 12.5.sp,
        color = JarvisPalette.TextSecondary
    )
    @Suppress("DEPRECATION")
    Slider(
        value = settings.ttsSpeechRate,
        onValueChange = { v -> onUpdateSettings { it.copy(ttsSpeechRate = v) } },
        valueRange = 0.75f..1.40f,
        colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = JarvisPalette.Elevated)
    )
    Text(
        text = "Pitch  ${"%.2f".format(settings.ttsPitch)}",
        fontSize = 12.5.sp,
        color = JarvisPalette.TextSecondary
    )
    @Suppress("DEPRECATION")
    Slider(
        value = settings.ttsPitch,
        onValueChange = { v -> onUpdateSettings { it.copy(ttsPitch = v) } },
        valueRange = 0.75f..1.20f,
        colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = JarvisPalette.Elevated)
    )
}

@Composable
private fun WakeIdentitySheetContent(
    settings: JarvisSettings,
    voiceprintUi: VoiceprintUiState,
    accent: Color,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onRecordSample: () -> Unit,
    onTestVoiceprint: () -> Unit,
    onClearVoiceprints: () -> Unit
) {
    val enrolledCount = settings.enrolledVoiceprintCount()

    SheetHeading("Wake word & voiceprint", "100% on-device ONNX wake word & biometric speaker verification.")
    Spacer(Modifier.height(16.dp))

    Text("Custom wake word", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))
    SheetGroupBox {
        WakeWordModel.entries.forEachIndexed { idx, model ->
            val selected = settings.wakeWordModel == model
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onUpdateSettings { it.copy(wakeWordModel = model) } }
                    .padding(horizontal = 16.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "\"${model.displayName}\"",
                        fontSize = 15.sp,
                        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                        color = if (selected) accent else JarvisPalette.TextPrimary
                    )
                    Text(
                        text = "Local openWakeWord neural detector",
                        fontSize = 12.sp,
                        color = JarvisPalette.TextSecondary
                    )
                }
                if (selected) {
                    Icon(JarvisIcons.Check, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
                }
            }
            if (idx < WakeWordModel.entries.lastIndex) SheetDivider()
        }
    }

    Spacer(Modifier.height(18.dp))
    Text("Voiceprint lock (SpeakerNet ONNX)", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))

    SheetGroupBox {
        SheetToggleRow(
            title = "Only obey my voice",
            subtitle = if (enrolledCount > 0) {
                "Ignores friends & YouTube videos ($enrolledCount/3 samples enrolled)"
            } else {
                "Enroll at least 1 voice sample below to activate"
            },
            checked = settings.voiceprintLockEnabled && enrolledCount > 0,
            accent = accent,
            onCheckedChange = { enabled ->
                if (enabled && enrolledCount == 0) {
                    onRecordSample()
                } else {
                    onUpdateSettings { it.copy(voiceprintLockEnabled = enabled) }
                }
            }
        )
    }

    Spacer(Modifier.height(12.dp))
    SegmentedRow(
        options = VoiceprintSensitivity.entries,
        selected = settings.voiceprintSensitivity,
        labelOf = { it.displayName },
        accent = accent,
        onSelect = { sens -> onUpdateSettings { it.copy(voiceprintSensitivity = sens) } }
    )
    Spacer(Modifier.height(5.dp))
    Text(
        text = settings.voiceprintSensitivity.description,
        fontSize = 12.sp,
        color = JarvisPalette.TextSecondary
    )

    Spacer(Modifier.height(14.dp))
    SheetGroupBox {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Voiceprint samples ($enrolledCount / 3)",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = JarvisPalette.TextPrimary
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    repeat(3) { i ->
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(if (i < enrolledCount) JarvisPalette.Success else JarvisPalette.HairlineStrong)
                        )
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = voiceprintUi.statusMessage.ifBlank {
                    "Tap Record and say \"${settings.wakeWordModel.displayName}, good evening\" in your normal voice."
                },
                fontSize = 12.5.sp,
                color = when (voiceprintUi.lastTestPassed) {
                    true -> JarvisPalette.Success
                    false -> JarvisPalette.Warning
                    null -> JarvisPalette.TextSecondary
                }
            )

            if (voiceprintUi.isRecording) {
                Spacer(Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(JarvisPalette.Graphite)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(voiceprintUi.rmsLevel.coerceIn(0.06f, 1f))
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(accent)
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            Button(
                onClick = onRecordSample,
                enabled = !voiceprintUi.isRecording,
                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
            ) {
                Text(
                    text = when {
                        voiceprintUi.isRecording -> "Recording..."
                        enrolledCount < 3 -> "Record sample ${enrolledCount + 1} of 3"
                        else -> "Record fresh voice sample"
                    },
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.sp
                )
            }

            if (enrolledCount > 0) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onTestVoiceprint,
                        enabled = !voiceprintUi.isRecording
                    ) {
                        Text("Test my voice", color = accent, fontSize = 13.5.sp)
                    }
                    TextButton(
                        onClick = onClearVoiceprints,
                        enabled = !voiceprintUi.isRecording
                    ) {
                        Text("Erase voiceprint", color = JarvisPalette.Danger, fontSize = 13.5.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun SafetySheetContent(
    settings: JarvisSettings,
    accent: Color,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit
) {
    SheetHeading("Safety & autonomy", "Sensitive calls, messages, and payments always ask by voice.")
    Spacer(Modifier.height(14.dp))

    SheetGroupBox {
        SafetyMode.entries.forEachIndexed { idx, mode ->
            val selected = settings.safetyMode == mode
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onUpdateSettings { it.copy(safetyMode = mode) } }
                    .padding(horizontal = 16.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(mode.displayName, fontSize = 15.sp, color = if (selected) accent else JarvisPalette.TextPrimary)
                    Text(mode.description, fontSize = 12.sp, color = JarvisPalette.TextSecondary)
                }
                if (selected) Icon(JarvisIcons.Check, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
            }
            if (idx < SafetyMode.entries.lastIndex) SheetDivider()
        }
    }

    Spacer(Modifier.height(14.dp))
    SheetGroupBox {
        SheetToggleRow(
            title = "Instant offline reflex",
            subtitle = "Handle direct controls locally before contacting the cloud",
            checked = settings.localReflexFirst,
            accent = accent,
            onCheckedChange = { v -> onUpdateSettings { it.copy(localReflexFirst = v) } }
        )
        SheetDivider()
        SheetToggleRow(
            title = "Auto-dismiss after reply",
            subtitle = "Close the overlay cleanly once Jarvis finishes speaking",
            checked = settings.autoDismissAfterReply,
            accent = accent,
            onCheckedChange = { v -> onUpdateSettings { it.copy(autoDismissAfterReply = v) } }
        )
    }

    Spacer(Modifier.height(14.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = "Max autonomous screen steps",
            fontSize = 12.5.sp,
            color = JarvisPalette.TextSecondary
        )
        Text(
            text = "${settings.maxAgentSteps.coerceIn(2, 50)} / 50",
            fontSize = 12.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            color = accent
        )
    }
    @Suppress("DEPRECATION")
    Slider(
        value = settings.maxAgentSteps.coerceIn(2, 50).toFloat(),
        onValueChange = { v -> onUpdateSettings { it.copy(maxAgentSteps = v.roundToInt().coerceIn(2, 50)) } },
        valueRange = 2f..50f,
        steps = 47,
        colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = JarvisPalette.Elevated)
    )

    Spacer(Modifier.height(8.dp))
    MinimalTextField(
        value = settings.customSystemNotes,
        onValueChange = { v -> onUpdateSettings { it.copy(customSystemNotes = v) } },
        label = "Custom instructions (optional)",
        placeholder = "Keep answers extra brief...",
        singleLine = false
    )
}

@Composable
private fun MeshDeviceEditorSheetContent(
    device: MeshDeviceRecord,
    isSelf: Boolean,
    hasPeers: Boolean,
    isPriority: Boolean = false,
    meshStatusMessage: String,
    accent: Color,
    onTogglePriority: (category: String, enabled: Boolean) -> Unit = { _, _ -> },
    onSave: (name: String, deviceType: String, pds: MeshPerDeviceSettings) -> Unit,
    onPing: () -> Unit,
    onRemove: () -> Unit
) {
    val initialPds = remember(device.deviceId, device.perDeviceSettingsJson) { device.perDeviceSettings() }
    var editedName by remember(device.deviceId, device.displayName) { mutableStateOf(device.displayName) }
    var editedType by remember(device.deviceId, device.deviceType) {
        mutableStateOf(MeshDeviceType.fromWire(device.deviceType))
    }
    var priorityEnabled by remember(device.deviceId, isPriority) { mutableStateOf(isPriority) }
    var typeMenuExpanded by remember { mutableStateOf(false) }

    var wakeWordEnabled by remember(device.deviceId, initialPds) { mutableStateOf(initialPds.wakeWordEnabled) }
    var ttsEnabled by remember(device.deviceId, initialPds) { mutableStateOf(initialPds.ttsEnabled) }
    var showCaptions by remember(device.deviceId, initialPds) { mutableStateOf(initialPds.showOverlayCaptions) }
    var liveClipboardAutoSync by remember(device.deviceId, initialPds) { mutableStateOf(initialPds.liveClipboardAutoSync) }
    var safetyMode by remember(device.deviceId, initialPds) {
        mutableStateOf(runCatching { SafetyMode.valueOf(initialPds.safetyMode.uppercase()) }.getOrDefault(SafetyMode.AUTONOMOUS))
    }

    val statusText = when {
        isSelf -> "THIS DEVICE · ONLINE"
        device.online -> "ONLINE"
        else -> "OFFLINE (edits sync automatically on reconnect)"
    }
    val battText = if (device.batteryPct in 0..100) {
        " · ${device.batteryPct}%${if (device.charging) " ⚡" else ""}"
    } else ""

    SheetHeading(
        title = if (isSelf) "This device" else device.displayName,
        subtitle = "${device.platform.uppercase()} · ${editedType.displayName}$battText"
    )
    Spacer(Modifier.height(6.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(if (isSelf || device.online) JarvisPalette.Success else JarvisPalette.TextTertiary)
        )
        Spacer(Modifier.width(7.dp))
        Text(
            text = statusText,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = if (isSelf || device.online) JarvisPalette.Success else JarvisPalette.TextSecondary
        )
    }

    Spacer(Modifier.height(16.dp))
    MinimalTextField(
        value = editedName,
        onValueChange = { editedName = it },
        label = "Device name",
        placeholder = "e.g. Desk PC, Work Tablet, Main Phone"
    )

    Spacer(Modifier.height(12.dp))
    Text("Device type", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(6.dp))
    Box(modifier = Modifier.fillMaxWidth()) {
        Surface(
            color = JarvisPalette.Elevated,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(0.6.dp, JarvisPalette.HairlineStrong),
            modifier = Modifier
                .fillMaxWidth()
                .clickable { typeMenuExpanded = true }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = editedType.displayName,
                    fontSize = 15.sp,
                    color = JarvisPalette.TextPrimary
                )
                Icon(
                    imageVector = JarvisIcons.ChevronRight,
                    contentDescription = "Select device type",
                    tint = JarvisPalette.TextSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        DropdownMenu(
            expanded = typeMenuExpanded,
            onDismissRequest = { typeMenuExpanded = false },
            containerColor = JarvisPalette.Elevated
        ) {
            MeshDeviceType.entries.forEach { option ->
                val isSelected = option == editedType
                DropdownMenuItem(
                    text = {
                        Text(
                            text = option.displayName,
                            color = if (isSelected) accent else JarvisPalette.TextPrimary,
                            fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal
                        )
                    },
                    onClick = {
                        editedType = option
                        typeMenuExpanded = false
                    }
                )
            }
        }
    }

    Spacer(Modifier.height(14.dp))
    SheetGroupBox {
        SheetToggleRow(
            title = "Priority ${editedType.displayName}",
            subtitle = "Primary ${editedType.displayName.lowercase()} targeted for category voice commands (synced across mesh)",
            checked = priorityEnabled,
            accent = accent,
            onCheckedChange = { checked ->
                priorityEnabled = checked
                onTogglePriority(editedType.wireValue, checked)
            }
        )
    }

    Spacer(Modifier.height(16.dp))
    Text("Per-device settings", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))
    SheetGroupBox {
        SheetToggleRow(
            title = "Wake word",
            subtitle = "Hands-free local wake word detection on this device",
            checked = wakeWordEnabled,
            accent = accent,
            onCheckedChange = { wakeWordEnabled = it }
        )
        SheetDivider()
        SheetToggleRow(
            title = "TTS (Speak responses)",
            subtitle = "Read J.A.R.V.I.S. replies aloud on this device",
            checked = ttsEnabled,
            accent = accent,
            onCheckedChange = { ttsEnabled = it }
        )
        SheetDivider()
        SheetToggleRow(
            title = "Captions",
            subtitle = "Show live overlay captions while speaking",
            checked = showCaptions,
            accent = accent,
            onCheckedChange = { showCaptions = it }
        )
        SheetDivider()
        SheetToggleRow(
            title = "Live clipboard auto-sync",
            subtitle = "Automatically mirror clipboard across mesh (off by default)",
            checked = liveClipboardAutoSync,
            accent = accent,
            onCheckedChange = { liveClipboardAutoSync = it }
        )
    }

    Spacer(Modifier.height(14.dp))
    Text("Safety mode", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(6.dp))
    SegmentedRow(
        options = SafetyMode.entries,
        selected = safetyMode,
        labelOf = { it.displayName },
        accent = accent,
        onSelect = { safetyMode = it }
    )

    if (device.capabilities.isNotEmpty()) {
        Spacer(Modifier.height(14.dp))
        Text(
            text = "Capabilities: ${device.capabilities.joinToString(" · ")}",
            fontSize = 11.5.sp,
            color = JarvisPalette.TextTertiary
        )
    }

    if (meshStatusMessage.isNotBlank()) {
        Spacer(Modifier.height(10.dp))
        Text(
            text = meshStatusMessage,
            fontSize = 12.5.sp,
            color = accent
        )
    }

    Spacer(Modifier.height(18.dp))
    Button(
        onClick = {
            val nextPds = initialPds.copy(
                wakeWordEnabled = wakeWordEnabled,
                ttsEnabled = ttsEnabled,
                showOverlayCaptions = showCaptions,
                liveClipboardAutoSync = liveClipboardAutoSync,
                safetyMode = safetyMode.name
            )
            onSave(editedName.trim().ifBlank { device.displayName }, editedType.wireValue, nextPds)
        },
        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
    ) {
        Text("Save & sync to mesh", fontWeight = FontWeight.Medium, fontSize = 15.sp)
    }

    Spacer(Modifier.height(10.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        OutlinedButton(
            onClick = onPing,
            border = BorderStroke(0.8.dp, JarvisPalette.HairlineStrong),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .weight(1f)
                .height(44.dp)
        ) {
            Text("Ping / Ring", color = JarvisPalette.TextPrimary, fontSize = 13.5.sp)
        }
        if (!isSelf || hasPeers) {
            OutlinedButton(
                onClick = onRemove,
                border = BorderStroke(0.8.dp, JarvisPalette.Danger.copy(alpha = 0.6f)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
            ) {
                Text(
                    text = if (isSelf) "Leave Mesh" else "Remove",
                    color = JarvisPalette.Danger,
                    fontSize = 13.5.sp
                )
            }
        }
    }
}

@Composable
private fun MeshAddDeviceQrSheetContent(
    pcLinkState: PcLinkState,
    accent: Color,
    onGetHostQrSession: (Boolean) -> HostQrSession?,
    onPairMeshQr: (String, Boolean) -> Unit,
    onDone: () -> Unit
) {
    val context = LocalContext.current
    var qrSession by remember { mutableStateOf(onGetHostQrSession(false)) }
    var copiedNotice by remember { mutableStateOf(false) }

    val qrBitmap = remember(qrSession?.uri) {
        qrSession?.uri?.let { MeshQrGenerator.renderQrBitmap(it, sizePx = 560) }
    }

    val qrLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR_URI).orEmpty()
            if (uri.isNotBlank()) {
                onPairMeshQr(uri, true)
            }
        }
    }

    SheetHeading(
        title = "Add device to mesh",
        subtitle = "Scan this QR code from J.A.R.V.I.S. on Windows, iPad, or another Android device — even when all PCs are off."
    )
    Spacer(Modifier.height(16.dp))

    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = Color.White,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.size(240.dp)
        ) {
            if (qrBitmap != null) {
                Image(
                    bitmap = qrBitmap.asImageBitmap(),
                    contentDescription = "J.A.R.V.I.S. Mesh QR Code",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.padding(14.dp)
                )
            } else {
                Box(contentAlignment = Alignment.Center) {
                    Text("Generating QR...", color = Color.Black, fontSize = 13.sp)
                }
            }
        }
    }

    qrSession?.let { session ->
        Spacer(Modifier.height(14.dp))
        SheetGroupBox {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(
                    text = "Host: ${session.deviceName} · Port ${session.port}",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = JarvisPalette.TextPrimary
                )
                Spacer(Modifier.height(3.dp))
                val netLine = buildList {
                    if (session.lanIp.isNotBlank()) add("LAN ${session.lanIp}")
                    if (session.vpnIp.isNotBlank()) add("VPN ${session.vpnIp}")
                }.joinToString(" · ").ifBlank { "Connect to Wi-Fi or Tailscale" }
                Text(
                    text = "$netLine · Mesh ${session.meshId}",
                    fontSize = 12.sp,
                    color = JarvisPalette.TextSecondary
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = session.uri,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    color = JarvisPalette.TextTertiary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }

    if (copiedNotice) {
        Spacer(Modifier.height(8.dp))
        Text("Copied jarvis-mesh://v2 URI to clipboard.", fontSize = 12.sp, color = JarvisPalette.Success)
    }
    if (pcLinkState.pairingStatus.isNotBlank()) {
        Spacer(Modifier.height(8.dp))
        Text(pcLinkState.pairingStatus, fontSize = 12.sp, color = accent)
    }

    Spacer(Modifier.height(14.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = {
                val uri = qrSession?.uri.orEmpty()
                if (uri.isNotBlank()) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("J.A.R.V.I.S. Mesh QR", uri))
                    copiedNotice = true
                }
            },
            border = BorderStroke(0.8.dp, JarvisPalette.HairlineStrong),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .weight(1f)
                .height(44.dp)
        ) {
            Text("Copy URI", color = JarvisPalette.TextPrimary, fontSize = 13.5.sp)
        }
        OutlinedButton(
            onClick = {
                qrSession = onGetHostQrSession(true)
                copiedNotice = false
            },
            border = BorderStroke(0.8.dp, JarvisPalette.HairlineStrong),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .weight(1f)
                .height(44.dp)
        ) {
            Text("Refresh QR", color = JarvisPalette.TextPrimary, fontSize = 13.5.sp)
        }
    }

    Spacer(Modifier.height(10.dp))
    Button(
        onClick = { qrLauncher.launch(Intent(context, QrScannerActivity::class.java)) },
        enabled = !pcLinkState.isPairing,
        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp)
    ) {
        Text(
            text = if (pcLinkState.isPairing) "Joining Mesh..." else "Scan Mesh QR instead",
            fontWeight = FontWeight.Medium,
            fontSize = 14.sp
        )
    }

    Spacer(Modifier.height(8.dp))
    TextButton(
        onClick = onDone,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text("Done", color = JarvisPalette.TextSecondary, fontSize = 14.sp)
    }
}

@Composable
private fun EcosystemSheetContent(
    settings: JarvisSettings,
    pcLinkState: PcLinkState,
    integrationsStatusMessage: String = "",
    oauthInProgress: String = "",
    accent: Color,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onConnectGoogleWorkspace: () -> Unit = {},
    onDisconnectGoogleWorkspace: () -> Unit = {},
    onSyncGoogleDriveNotes: () -> Unit = {},
    onConnectSpotify: () -> Unit = {},
    onDisconnectSpotify: () -> Unit = {},
    onTestAllIntegrations: () -> Unit = {},
    onClearIntegrationsStatus: () -> Unit = {},
    onPairPcQr: (String, Boolean) -> Unit,
    onReconnectPc: () -> Unit,
    onDone: () -> Unit
) {
    val context = LocalContext.current
    var revealGoogleSecret by remember { mutableStateOf(false) }
    var showGoogleGuide by remember { mutableStateOf(false) }
    var showSpotifyGuide by remember { mutableStateOf(false) }
    var copyFeedback by remember { mutableStateOf("") }
    var revealHa by remember { mutableStateOf(false) }
    var revealAlexa by remember { mutableStateOf(false) }
    var revealPc by remember { mutableStateOf(false) }
    var syncBootstrapOnScan by remember { mutableStateOf(true) }

    val qrLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR_URI).orEmpty()
            if (uri.isNotBlank()) {
                onPairPcQr(uri, syncBootstrapOnScan)
            }
        }
    }

    val hasIrBlaster = remember(context) { DeviceSetupHelper.hasIrBlaster(context) }
    val pcConfigured = settings.pcBridgeUrl.isNotBlank() && settings.pcBridgeToken.isNotBlank()
    val googleConnected = settings.isGoogleWorkspaceConnected()
    val spotifyConnected = settings.isSpotifyConnected()

    SheetHeading(
        "Ecosystem & integrations",
        if (hasIrBlaster) "Free Google Workspace, Spotify PKCE, Windows PC link, Alexa, Home Assistant, and IR hardware."
        else "Free Google Workspace, Spotify PKCE, Windows PC link, Alexa, and Home Assistant."
    )
    Spacer(Modifier.height(14.dp))

    if (integrationsStatusMessage.isNotBlank() || copyFeedback.isNotBlank()) {
        val bannerText = copyFeedback.ifBlank { integrationsStatusMessage }
        Surface(
            color = accent.copy(alpha = 0.14f),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(0.6.dp, accent.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
            ) {
                Text(
                    text = bannerText,
                    fontSize = 12.5.sp,
                    color = JarvisPalette.TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = {
                        copyFeedback = ""
                        onClearIntegrationsStatus()
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                ) {
                    Text("Dismiss", fontSize = 11.5.sp, color = accent)
                }
            }
        }
        Spacer(Modifier.height(14.dp))
    }

    if (googleConnected || spotifyConnected) {
        OutlinedButton(
            onClick = onTestAllIntegrations,
            enabled = oauthInProgress.isBlank(),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(0.8.dp, accent.copy(alpha = 0.6f)),
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
        ) {
            Text(
                text = if (oauthInProgress == "testing") "Testing All Connections..." else "Test All Connections",
                color = accent,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Spacer(Modifier.height(14.dp))
    }

    // -------------------------------------------------------------------------
    // 1. GOOGLE WORKSPACE (FREE PERSONAL + OPTIONAL ENTERPRISE KEEP)
    // -------------------------------------------------------------------------
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("Google Workspace (Free)", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
        Text(
            text = if (googleConnected) {
                "CONNECTED · ${settings.googleAccountEmail.ifBlank { "Google" }}"
            } else {
                "NOT CONNECTED"
            },
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = if (googleConnected) JarvisPalette.Success else JarvisPalette.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
    Spacer(Modifier.height(8.dp))
    SheetGroupBox {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Full free personal Gmail, Calendar, Drive, Docs, Sheets, Slides, Tasks, Contacts & bidirectional Drive Notes Sync. Auto-syncs encrypted across your J.A.R.V.I.S. Mesh.",
                fontSize = 12.5.sp,
                color = JarvisPalette.TextSecondary
            )
            Spacer(Modifier.height(10.dp))
            MinimalTextField(
                value = settings.googleClientId,
                onValueChange = { v -> onUpdateSettings { it.copy(googleClientId = v) } },
                label = "Google OAuth Desktop Client ID",
                placeholder = "1234567890-xxxx.apps.googleusercontent.com"
            )
            Spacer(Modifier.height(10.dp))
            MinimalTextField(
                value = settings.googleClientSecret,
                onValueChange = { v -> onUpdateSettings { it.copy(googleClientSecret = v) } },
                label = "Google Client Secret (Desktop App)",
                placeholder = "GOCSPX-... (optional for pure PKCE)",
                secret = !revealGoogleSecret,
                trailing = {
                    IconButton(onClick = { revealGoogleSecret = !revealGoogleSecret }) {
                        Icon(
                            if (revealGoogleSecret) JarvisIcons.EyeOff else JarvisIcons.Eye,
                            contentDescription = "Toggle visibility",
                            tint = JarvisPalette.TextSecondary
                        )
                    }
                }
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onConnectGoogleWorkspace,
                    enabled = oauthInProgress.isBlank() && settings.googleClientId.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f).height(44.dp)
                ) {
                    Text(
                        text = when {
                            oauthInProgress == "google" -> "Authorizing Google..."
                            googleConnected -> "Reconnect Google"
                            else -> "Connect Google"
                        },
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.5.sp
                    )
                }
                if (googleConnected) {
                    TextButton(onClick = onDisconnectGoogleWorkspace) {
                        Text("Disconnect", color = JarvisPalette.TextSecondary, fontSize = 13.sp)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            SheetDivider()
            SheetToggleRow(
                title = "Google Drive Notes Sync",
                subtitle = "Bidirectional Markdown & Google Docs sync with 'J.A.R.V.I.S. Notes'",
                checked = settings.googleNotesDriveSyncEnabled,
                accent = accent,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(googleNotesDriveSyncEnabled = enabled) }
                }
            )
            if (googleConnected) {
                OutlinedButton(
                    onClick = onSyncGoogleDriveNotes,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.8.dp, accent.copy(alpha = 0.55f)),
                    modifier = Modifier.fillMaxWidth().height(40.dp)
                ) {
                    Text("Sync Notes Now", color = accent, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
                Spacer(Modifier.height(8.dp))
            }
            SheetDivider()
            SheetToggleRow(
                title = "Enterprise Google Keep API",
                subtitle = "Workspace Enterprise domains only. Personal @gmail.com accounts use Google Drive sync + 1-tap Keep share.",
                checked = settings.googleWorkspaceEnterpriseKeep,
                accent = accent,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(googleWorkspaceEnterpriseKeep = enabled) }
                }
            )
            TextButton(
                onClick = { showGoogleGuide = !showGoogleGuide },
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp)
            ) {
                Text(
                    text = if (showGoogleGuide) "Hide Free Setup Guide ▲" else "Free Setup Guide ▼",
                    color = accent,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            if (showGoogleGuide) {
                Surface(
                    color = JarvisPalette.Obsidian.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.6.dp, JarvisPalette.HairlineStrong),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(
                            text = "1. Open Google Cloud Console (free) -> Enable Gmail, Calendar, Drive, Docs, Sheets, Slides, Tasks & People APIs.",
                            fontSize = 11.5.sp,
                            color = JarvisPalette.TextSecondary
                        )
                        Text(
                            text = "2. Create OAuth 2.0 Client ID -> Application type: Desktop app. Loopback redirect http://127.0.0.1:<port>/oauth/google/callback works automatically with zero redirect config.",
                            fontSize = 11.5.sp,
                            color = JarvisPalette.TextSecondary
                        )
                        Text(
                            text = "3. Under OAuth Consent Screen -> Audience, publish to 'In production' (Personal use) so refresh tokens never expire after 7 days.",
                            fontSize = 11.5.sp,
                            color = JarvisPalette.TextSecondary
                        )
                        Text(
                            text = "4. Connect once here — J.A.R.V.I.S. syncs your encrypted credentials automatically to all paired Mesh devices.",
                            fontSize = 11.5.sp,
                            color = JarvisPalette.TextTertiary
                        )
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(18.dp))

    // -------------------------------------------------------------------------
    // 2. SPOTIFY WEB API (ZERO-SECRET PKCE)
    // -------------------------------------------------------------------------
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("Spotify Web API (PKCE)", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
        val rawTier = settings.spotifyProductTier.trim().lowercase()
        val tierLabel = when {
            rawTier == "free" || rawTier == "open" -> "Free"
            rawTier == "premium" -> "Premium"
            rawTier.isNotBlank() -> rawTier.replaceFirstChar { it.uppercase() }
            else -> ""
        }
        val acctName = settings.spotifyAccountName.trim()
        val spotifyStatusText = when {
            !spotifyConnected -> "NOT CONNECTED"
            acctName.isNotBlank() && tierLabel.isNotBlank() -> "CONNECTED · $acctName · ${tierLabel.uppercase()}"
            acctName.isNotBlank() -> "CONNECTED · $acctName"
            tierLabel.isNotBlank() -> "CONNECTED · ${tierLabel.uppercase()}"
            else -> "Connected"
        }
        Text(
            text = spotifyStatusText,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = if (spotifyConnected) JarvisPalette.Success else JarvisPalette.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
    Spacer(Modifier.height(8.dp))
    SheetGroupBox {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Zero-secret PKCE OAuth for instant playback, Connect device transfers, queue, playlists & liked songs. Free accounts get full library/search + instant native app playback fallback.",
                fontSize = 12.5.sp,
                color = JarvisPalette.TextSecondary
            )
            Spacer(Modifier.height(10.dp))
            MinimalTextField(
                value = settings.spotifyClientId,
                onValueChange = { v -> onUpdateSettings { it.copy(spotifyClientId = v) } },
                label = "Spotify App Client ID (no secret needed)",
                placeholder = "Paste Client ID from developer.spotify.com"
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onConnectSpotify,
                    enabled = oauthInProgress.isBlank() && settings.spotifyClientId.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f).height(44.dp)
                ) {
                    Text(
                        text = when {
                            oauthInProgress == "spotify" -> "Authorizing Spotify..."
                            spotifyConnected -> "Reconnect Spotify"
                            else -> "Connect Spotify"
                        },
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.5.sp
                    )
                }
                if (spotifyConnected) {
                    TextButton(onClick = onDisconnectSpotify) {
                        Text("Disconnect", color = JarvisPalette.TextSecondary, fontSize = 13.sp)
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            TextButton(
                onClick = { showSpotifyGuide = !showSpotifyGuide },
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp)
            ) {
                Text(
                    text = if (showSpotifyGuide) "Hide Free Setup Guide ▲" else "Free Setup Guide & Redirect URI ▼",
                    color = accent,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            if (showSpotifyGuide) {
                Surface(
                    color = JarvisPalette.Obsidian.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.6.dp, JarvisPalette.HairlineStrong),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "1. Open developer.spotify.com/dashboard -> Create free app (Web API) and copy its Client ID (zero secret needed).",
                            fontSize = 11.5.sp,
                            color = JarvisPalette.TextSecondary
                        )
                        Text(
                            text = "2. Add this exact Redirect URI (strictly 127.0.0.1, never localhost):",
                            fontSize = 11.5.sp,
                            color = JarvisPalette.TextSecondary
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = OAuthLoopbackManager.SPOTIFY_LOOPBACK_REDIRECT_URI,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = accent,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(
                                        ClipData.newPlainText(
                                            "Spotify Redirect URI",
                                            OAuthLoopbackManager.SPOTIFY_LOOPBACK_REDIRECT_URI
                                        )
                                    )
                                    copyFeedback = "Copied Spotify Redirect URI to clipboard."
                                },
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(0.7.dp, accent.copy(alpha = 0.55f)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text("Copy URI", color = accent, fontSize = 11.5.sp)
                            }
                        }
                        Text(
                            text = "Optional Android fallback URI: ${OAuthLoopbackManager.SPOTIFY_CUSTOM_REDIRECT_URI}. Tokens sync encrypted across your J.A.R.V.I.S. Mesh.",
                            fontSize = 11.sp,
                            color = JarvisPalette.TextTertiary
                        )
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(18.dp))

    // J.A.R.V.I.S. for Windows 1-Scan QR Link Card (Optional)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("J.A.R.V.I.S. for Windows (Optional)", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
        Text(
            text = when {
                pcLinkState.connected -> "LINKED · ${pcLinkState.pcName.ifBlank { "PC" }}"
                pcConfigured -> "OFFLINE"
                else -> "STANDALONE"
            },
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = if (pcLinkState.connected) JarvisPalette.Success else JarvisPalette.TextSecondary
        )
    }
    Spacer(Modifier.height(8.dp))
    SheetGroupBox {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Android works 100% standalone. Optionally scan the QR code in J.A.R.V.I.S. for Windows for two-way commands, tab/route handoff, clipboard & file beam, and real-time sync.",
                fontSize = 12.5.sp,
                color = JarvisPalette.TextSecondary
            )
            Spacer(Modifier.height(10.dp))
            SheetToggleRow(
                title = "Sync keys & voiceprint to PC",
                subtitle = "Encrypted AES-256-GCM transfer of Gemini key, Alexa/HA, theme & SpeakerNet voiceprint",
                checked = syncBootstrapOnScan,
                accent = accent,
                onCheckedChange = { syncBootstrapOnScan = it }
            )
            if (pcLinkState.pairingStatus.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = pcLinkState.pairingStatus,
                    fontSize = 12.sp,
                    color = accent
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { qrLauncher.launch(Intent(context, QrScannerActivity::class.java)) },
                    enabled = !pcLinkState.isPairing,
                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f).height(44.dp)
                ) {
                    Text(if (pcLinkState.isPairing) "Linking..." else "Scan QR to link PC", fontWeight = FontWeight.Medium, fontSize = 13.5.sp)
                }
                if (pcConfigured) {
                    TextButton(onClick = onReconnectPc) {
                        Text("Reconnect", color = accent, fontSize = 13.sp)
                    }
                    TextButton(
                        onClick = {
                            onUpdateSettings { it.copy(pcBridgeUrl = "", pcBridgeToken = "") }
                            onReconnectPc()
                        }
                    ) {
                        Text("Unlink", color = JarvisPalette.TextSecondary, fontSize = 13.sp)
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(10.dp))
    MinimalTextField(
        value = settings.pcBridgeUrl,
        onValueChange = { v -> onUpdateSettings { it.copy(pcBridgeUrl = v) } },
        label = "PC Link / Tailscale Fallback URL",
        placeholder = "http://192.168.1.50:8765"
    )
    Spacer(Modifier.height(10.dp))
    MinimalTextField(
        value = settings.pcBridgeToken,
        onValueChange = { v -> onUpdateSettings { it.copy(pcBridgeToken = v) } },
        label = "PC Link Auth Token",
        placeholder = "Auto-filled via QR scan",
        secret = !revealPc,
        trailing = {
            IconButton(onClick = { revealPc = !revealPc }) {
                Icon(
                    if (revealPc) JarvisIcons.EyeOff else JarvisIcons.Eye,
                    contentDescription = "Toggle visibility",
                    tint = JarvisPalette.TextSecondary
                )
            }
        }
    )

    Spacer(Modifier.height(18.dp))
    Text("Amazon Alexa", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(4.dp))
    Text(
        text = "For silent background routines & Echo announcements, link a free Voice Monkey (voicemonkey.io) token or any routine webhook — or leave blank to pilot the Alexa Android app directly.",
        fontSize = 12.sp,
        color = JarvisPalette.TextSecondary
    )
    Spacer(Modifier.height(8.dp))
    MinimalTextField(
        value = settings.alexaVoiceMonkeyToken,
        onValueChange = { v -> onUpdateSettings { it.copy(alexaVoiceMonkeyToken = v) } },
        label = "Voice Monkey API Token (optional)",
        placeholder = "Paste Voice Monkey token",
        secret = !revealAlexa,
        trailing = {
            IconButton(onClick = { revealAlexa = !revealAlexa }) {
                Icon(
                    if (revealAlexa) JarvisIcons.EyeOff else JarvisIcons.Eye,
                    contentDescription = "Toggle visibility",
                    tint = JarvisPalette.TextSecondary
                )
            }
        }
    )
    Spacer(Modifier.height(10.dp))
    MinimalTextField(
        value = settings.alexaDefaultDevice,
        onValueChange = { v -> onUpdateSettings { it.copy(alexaDefaultDevice = v) } },
        label = "Default Alexa Device / Trigger ID",
        placeholder = "e.g. living-room-echo"
    )
    Spacer(Modifier.height(10.dp))
    MinimalTextField(
        value = settings.alexaWebhookUrl,
        onValueChange = { v -> onUpdateSettings { it.copy(alexaWebhookUrl = v) } },
        label = "Custom Routine Webhook URL (optional)",
        placeholder = "https://... (IFTTT / Virtual Smart Home)"
    )

    Spacer(Modifier.height(18.dp))
    Text("Home Assistant", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))
    MinimalTextField(
        value = settings.homeAssistantUrl,
        onValueChange = { v -> onUpdateSettings { it.copy(homeAssistantUrl = v) } },
        label = "Server URL",
        placeholder = "http://homeassistant.local:8123"
    )
    Spacer(Modifier.height(10.dp))
    MinimalTextField(
        value = settings.homeAssistantToken,
        onValueChange = { v -> onUpdateSettings { it.copy(homeAssistantToken = v) } },
        label = "Long-Lived Access Token",
        placeholder = "eyJhbGciOi...",
        secret = !revealHa,
        trailing = {
            IconButton(onClick = { revealHa = !revealHa }) {
                Icon(
                    if (revealHa) JarvisIcons.EyeOff else JarvisIcons.Eye,
                    contentDescription = "Toggle visibility",
                    tint = JarvisPalette.TextSecondary
                )
            }
        }
    )

    if (hasIrBlaster) {
        Spacer(Modifier.height(16.dp))
        SheetGroupBox {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text("Built-in IR Blaster", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextPrimary)
                Spacer(Modifier.height(3.dp))
                Text(
                    text = "Hardware IR emitter detected and ready automatically. Try saying \"Turn off the Samsung TV\" or \"Mute the LG TV\".",
                    fontSize = 12.sp,
                    color = JarvisPalette.TextSecondary
                )
            }
        }
    }

    Spacer(Modifier.height(20.dp))
    Button(
        onClick = onDone,
        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
    ) {
        Text("Done", fontWeight = FontWeight.Medium, fontSize = 15.sp)
    }
}

@Composable
private fun RoutinesSheetContent(
    protocols: List<JarvisProtocol>,
    reminders: List<JarvisReminder>,
    onDeleteProtocol: (Long) -> Unit,
    onCancelReminder: (Long) -> Unit
) {
    val fmt = remember { SimpleDateFormat("EEE, MMM d · HH:mm", Locale.getDefault()) }

    SheetHeading("Routines & reminders", "Scheduled spoken reminders, briefings, and Stark Protocols.")
    Spacer(Modifier.height(16.dp))

    Text("Scheduled reminders & briefings", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))
    if (reminders.isEmpty()) {
        Text(
            text = "No active reminders. Try saying \"Remind me in 20 minutes to check the oven\" or \"Schedule a daily morning briefing at 7:30\".",
            fontSize = 13.sp,
            color = JarvisPalette.TextSecondary
        )
    } else {
        SheetGroupBox {
            reminders.forEachIndexed { idx, r ->
                val tags = buildList {
                    if (r.isBriefing) add("Briefing")
                    if (r.repeatDaily) add("Daily")
                }.joinToString(" · ")
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(r.title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextPrimary)
                        Text(
                            text = buildString {
                                append(fmt.format(Date(r.triggerAtMs)))
                                if (tags.isNotBlank()) append("  ·  $tags")
                            },
                            fontSize = 12.sp,
                            color = JarvisPalette.TextSecondary
                        )
                    }
                    IconButton(onClick = { onCancelReminder(r.id) }, modifier = Modifier.size(34.dp)) {
                        Icon(JarvisIcons.Trash, contentDescription = "Cancel", tint = JarvisPalette.TextSecondary, modifier = Modifier.size(18.dp))
                    }
                }
                if (idx < reminders.lastIndex) SheetDivider()
            }
        }
    }

    Spacer(Modifier.height(18.dp))
    Text("Stark Protocols", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))
    if (protocols.isEmpty()) {
        Text(
            text = "Ask Jarvis by voice to create custom routines like \"Create a Gym Mode protocol\".",
            fontSize = 13.sp,
            color = JarvisPalette.TextSecondary
        )
    } else {
        SheetGroupBox {
            protocols.forEachIndexed { idx, p ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(p.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextPrimary)
                        Text(
                            text = "\"${p.triggerPhrase}\" · ${p.description}",
                            fontSize = 12.sp,
                            color = JarvisPalette.TextSecondary,
                            maxLines = 2
                        )
                    }
                    if (!p.isBuiltIn) {
                        IconButton(onClick = { onDeleteProtocol(p.id) }, modifier = Modifier.size(34.dp)) {
                            Icon(JarvisIcons.Trash, contentDescription = "Delete", tint = JarvisPalette.TextSecondary, modifier = Modifier.size(18.dp))
                        }
                    }
                }
                if (idx < protocols.lastIndex) SheetDivider()
            }
        }
    }
}

@Composable
private fun PermissionsSheetContent(
    telemetry: DeviceTelemetry,
    accent: Color,
    onRequestRuntimePermissions: () -> Unit
) {
    val context = LocalContext.current
    val oemKind = remember { DeviceSetupHelper.detectOemBackgroundKind() }

    SheetHeading("Device permissions", "Enable system access so Jarvis can control your device.")
    Spacer(Modifier.height(14.dp))

    Button(
        onClick = onRequestRuntimePermissions,
        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp)
    ) {
        Text("Grant mic, camera, location, contacts & calendar", fontWeight = FontWeight.Medium, fontSize = 13.5.sp)
    }

    Spacer(Modifier.height(14.dp))
    Text("Sensors & vision", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))
    SheetGroupBox {
        PermRow("Camera vision", "Real-world object & sign recognition", telemetry.cameraGranted) {
            onRequestRuntimePermissions()
        }
        SheetDivider()
        PermRow("GPS location", "Local weather & location context", telemetry.locationGranted) {
            onRequestRuntimePermissions()
        }
    }

    Spacer(Modifier.height(16.dp))
    Text("Core control", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))
    SheetGroupBox {
        PermRow("Accessibility pilot", "Read screen, tap, type & gestures", telemetry.accessibilityEnabled) {
            DeviceSetupHelper.openAccessibilitySettings(context)
        }
        SheetDivider()
        PermRow("Notifications", "Read, dismiss & reply by voice", telemetry.notificationAccessEnabled) {
            DeviceSetupHelper.openNotificationListenerSettings(context)
        }
        SheetDivider()
        PermRow("System settings", "Control screen brightness", telemetry.writeSettingsEnabled) {
            DeviceSetupHelper.openWriteSettings(context)
        }
        SheetDivider()
        PermRow("Do Not Disturb", "Silent mode & Focus protocol", telemetry.dndAccessEnabled) {
            DeviceSetupHelper.openDndAccessSettings(context)
        }
        if (telemetry.isLiveIslandSupported) {
            SheetDivider()
            val liveTitle = if (telemetry.supportsXiaomiHyperIsland) {
                "HyperIsland & Live Updates"
            } else {
                "Live Updates (Promoted)"
            }
            PermRow(
                liveTitle,
                "Show live capsule around camera cutout during voice, piloting & drawing",
                telemetry.isLiveIslandReady
            ) {
                DeviceSetupHelper.openLiveUpdatesSettings(context)
            }
        }
    }

    Spacer(Modifier.height(16.dp))
    Text(oemKind.sectionTitle, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))
    SheetGroupBox {
        if (oemKind != OemBackgroundKind.STANDARD) {
            PermRow("Autostart & background apps", "Keep wake word and pilot active after reboot", null) {
                DeviceSetupHelper.openOemAutostart(context)
            }
            SheetDivider()
        }
        if (oemKind == OemBackgroundKind.XIAOMI) {
            PermRow("Background pop-ups", "Allow opening apps from voice overlay", null) {
                DeviceSetupHelper.openOemBackgroundPermissions(context)
            }
            SheetDivider()
        }
        PermRow("Unrestricted battery", "Prevent Android from pausing Jarvis in standby", telemetry.batteryUnrestricted) {
            DeviceSetupHelper.openBatteryOptimizationSettings(context)
        }
        SheetDivider()
        PermRow("App info", "Allow restricted settings if needed", null) {
            DeviceSetupHelper.openAppDetailsSettings(context)
        }
    }
}

@Composable
private fun HyperIslandSheetContent(
    settings: JarvisSettings,
    telemetry: DeviceTelemetry,
    accent: Color,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onTestHyperIsland: () -> Unit
) {
    val context = LocalContext.current
    val sheetTitle = if (telemetry.supportsXiaomiHyperIsland) {
        "HyperIsland & Live Updates"
    } else {
        "Android Live Updates"
    }
    val sheetSub = if (telemetry.supportsXiaomiHyperIsland) {
        "Stream J.A.R.V.I.S. voice, piloting, confirmations, and live drawing progress directly into Xiaomi HyperIsland (Focus v${telemetry.hyperOsFocusProtocolVersion.coerceAtLeast(3)}) and Android 16/17 Live Updates."
    } else {
        "Show live J.A.R.V.I.S. status chips and progress capsules via native Android 16/17 Promoted Ongoing Notifications."
    }

    SheetHeading(sheetTitle, sheetSub)
    Spacer(Modifier.height(14.dp))

    Text("Device status", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))
    SheetGroupBox {
        PermRow(
            title = "Android Live Updates",
            subtitle = if (telemetry.supportsLiveUpdates) {
                "Promoted ongoing status chip & ProgressStyle (${telemetry.androidVersion})"
            } else {
                "Requires Android 16 (API 36) or newer"
            },
            granted = if (telemetry.supportsLiveUpdates) telemetry.canPostPromotedNotifications else false
        ) {
            DeviceSetupHelper.openLiveUpdatesSettings(context)
        }
        if (telemetry.supportsXiaomiHyperIsland) {
            SheetDivider()
            PermRow(
                title = "Xiaomi HyperIsland (Focus v${telemetry.hyperOsFocusProtocolVersion.coerceAtLeast(3)})",
                subtitle = if (telemetry.xiaomiFocusPermissionGranted) {
                    "Native punch-hole capsule & expanded card granted"
                } else {
                    "Enable HyperIsland / Focus notifications in App Notifications"
                },
                granted = telemetry.xiaomiFocusPermissionGranted
            ) {
                DeviceSetupHelper.openAppNotificationSettings(context)
            }
        }
        SheetDivider()
        PermRow(
            title = "Post notifications",
            subtitle = "Required to publish live island status updates",
            granted = telemetry.postNotificationsGranted
        ) {
            DeviceSetupHelper.openAppNotificationSettings(context)
        }
    }

    Spacer(Modifier.height(16.dp))
    Text("Behavior", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextSecondary)
    Spacer(Modifier.height(8.dp))
    SheetGroupBox {
        SheetToggleRow(
            title = if (telemetry.supportsXiaomiHyperIsland) "Enable HyperIsland" else "Enable Live Updates",
            subtitle = "Show listening, thinking, piloting, drawing, overlays & confirmation cards",
            checked = settings.hyperIslandEnabled,
            accent = accent
        ) { enabled ->
            onUpdateSettings { it.copy(hyperIslandEnabled = enabled) }
        }
        SheetDivider()
        SheetToggleRow(
            title = "Jarvis ball on Home screen only",
            subtitle = "Show the 3D Jarvis ball only on your Home screen; in-app wakes run headlessly on HyperIsland",
            checked = settings.jarvisBallHomeScreenOnly,
            accent = accent
        ) { homeOnly ->
            onUpdateSettings { it.copy(jarvisBallHomeScreenOnly = homeOnly) }
        }
        SheetDivider()
        SheetToggleRow(
            title = "Move overlays & pills to HyperIsland",
            subtitle = "Replace floating status pills, drawing chips, streaming badges & minimized window bubbles",
            checked = settings.hyperIslandReplaceOverlays,
            accent = accent
        ) { replace ->
            onUpdateSettings { it.copy(hyperIslandReplaceOverlays = replace, hyperIslandSuppressFloatingPill = replace) }
        }
    }

    Spacer(Modifier.height(16.dp))
    if (!telemetry.postNotificationsGranted) {
        Text(
            text = "Notifications are currently turned off for J.A.R.V.I.S. — enable Show notifications (and HyperIsland / Live Updates) in App Notifications below before testing.",
            fontSize = 12.sp,
            color = accent,
            modifier = Modifier.padding(bottom = 10.dp)
        )
    }
    Button(
        onClick = {
            if (telemetry.postNotificationsGranted) {
                onTestHyperIsland()
            } else {
                DeviceSetupHelper.openAppNotificationSettings(context)
            }
        },
        enabled = settings.jarvisEnabled && settings.hyperIslandEnabled,
        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp)
    ) {
        Icon(JarvisIcons.Play, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            if (telemetry.postNotificationsGranted) "Test HyperIsland Live (9s)" else "Enable Notifications to Test",
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.5.sp
        )
    }

    Spacer(Modifier.height(10.dp))
    OutlinedButton(
        onClick = { DeviceSetupHelper.openLiveUpdatesSettings(context) },
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(0.8.dp, JarvisPalette.HairlineStrong),
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
    ) {
        Text("Open Live Updates / HyperIsland Settings", color = JarvisPalette.TextPrimary, fontSize = 13.sp)
    }

    if (telemetry.supportsXiaomiHyperIsland) {
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = { DeviceSetupHelper.openAppNotificationSettings(context) },
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(0.8.dp, JarvisPalette.Hairline),
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
        ) {
            Text("Open Xiaomi App Notification Toggles", color = JarvisPalette.TextSecondary, fontSize = 12.5.sp)
        }
    }
}

@Composable
private fun NotesSheetContent(
    notes: List<JarvisNote>,
    settings: JarvisSettings,
    accent: Color,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onSaveNote: (String?, String, String, String, List<String>, Boolean) -> JarvisNote,
    onToggleCheckbox: (String, Int) -> Unit,
    onTogglePin: (String) -> Unit,
    onDeleteNote: (String) -> Unit,
    onExportToKeep: (String) -> Unit = {},
    onSyncDriveNotes: () -> Unit = {},
    onPopOutWindow: (String) -> Unit
) {
    val context = LocalContext.current
    val dateFmt = remember { SimpleDateFormat("MMM d · HH:mm", Locale.getDefault()) }

    var searchQuery by remember { mutableStateOf("") }
    var selectedFilter by remember { mutableStateOf("ALL") } // "ALL", "PINNED", or notebook name
    var selectedNoteId by remember { mutableStateOf<String?>(null) }
    var creatingNew by remember { mutableStateOf(false) }
    var editingMode by remember { mutableStateOf(false) }
    var statusNotice by remember { mutableStateOf("") }

    // Editor draft fields
    var draftTitle by remember { mutableStateOf("") }
    var draftNotebook by remember { mutableStateOf("Inbox") }
    var draftTags by remember { mutableStateOf("") }
    var draftContent by remember { mutableStateOf("") }
    var draftPinned by remember { mutableStateOf(false) }

    val openNote = remember(notes, selectedNoteId) {
        selectedNoteId?.let { id -> notes.firstOrNull { it.noteId == id } }
    }

    fun startEditingExisting(note: JarvisNote) {
        draftTitle = note.title
        draftNotebook = note.notebook
        draftTags = note.tags.joinToString(", ")
        draftContent = note.contentMd
        draftPinned = note.pinned
        editingMode = true
        creatingNew = false
        statusNotice = ""
    }

    fun startCreatingNew() {
        selectedNoteId = null
        draftTitle = ""
        draftNotebook = if (selectedFilter != "ALL" && selectedFilter != "PINNED") selectedFilter else "Inbox"
        draftTags = ""
        draftContent = ""
        draftPinned = false
        creatingNew = true
        editingMode = true
        statusNotice = ""
    }

    fun shareNoteMd(note: JarvisNote) {
        val md = ManageNotesTool.formatExportMarkdown(note)
        runCatching {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/markdown"
                putExtra(Intent.EXTRA_SUBJECT, note.title)
                putExtra(Intent.EXTRA_TEXT, md)
            }
            context.startActivity(Intent.createChooser(sendIntent, "Share ${note.title}.md"))
        }.onFailure {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText(note.title, md))
            statusNotice = "Copied Markdown to clipboard."
        }
    }

    fun copyNoteMd(note: JarvisNote) {
        val md = ManageNotesTool.formatExportMarkdown(note)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(note.title, md))
        statusNotice = "Copied Markdown to clipboard."
    }

    if (creatingNew || openNote != null) {
        // ----- NOTE DETAIL / EDITOR VIEW -----
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(
                onClick = {
                    selectedNoteId = null
                    creatingNew = false
                    editingMode = false
                    statusNotice = ""
                },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
            ) {
                Text("← All notes", color = accent, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (openNote != null) {
                    PresetChip(
                        label = if (editingMode) "Preview" else "Edit",
                        selected = editingMode,
                        accent = accent,
                        onClick = {
                            if (editingMode) {
                                editingMode = false
                            } else {
                                startEditingExisting(openNote)
                            }
                        }
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        if (editingMode || creatingNew) {
            SheetHeading(
                title = if (creatingNew) "New note" else "Edit note",
                subtitle = "Markdown checklists (- [ ] item) become clickable across all mesh devices."
            )
            Spacer(Modifier.height(12.dp))
            MinimalTextField(
                value = draftTitle,
                onValueChange = { draftTitle = it },
                label = "Title",
                placeholder = "Meeting notes, Physics formulas..."
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    MinimalTextField(
                        value = draftNotebook,
                        onValueChange = { draftNotebook = it },
                        label = "Notebook",
                        placeholder = "Inbox"
                    )
                }
                Box(modifier = Modifier.weight(1f)) {
                    MinimalTextField(
                        value = draftTags,
                        onValueChange = { draftTags = it },
                        label = "Tags",
                        placeholder = "study, work"
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            MinimalTextField(
                value = draftContent,
                onValueChange = { draftContent = it },
                label = "Markdown content",
                placeholder = "## Key Points\n- [ ] Action item\n- Important fact",
                singleLine = false
            )
            Spacer(Modifier.height(14.dp))
            Button(
                onClick = {
                    val saved = onSaveNote(
                        openNote?.noteId,
                        draftTitle.ifBlank { "Untitled Note" },
                        draftContent,
                        draftNotebook.ifBlank { "Inbox" },
                        NotesManager.normalizeTags(draftTags),
                        openNote?.pinned ?: draftPinned
                    )
                    selectedNoteId = saved.noteId
                    creatingNew = false
                    editingMode = false
                    statusNotice = "Saved & synced to mesh."
                },
                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
            ) {
                Text("Save note", fontWeight = FontWeight.Medium, fontSize = 14.5.sp)
            }
        } else if (openNote != null) {
            Text(
                text = (if (openNote.pinned) "★ " else "") + openNote.title,
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
                color = JarvisPalette.TextPrimary
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = accent.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(0.6.dp, accent.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = openNote.notebook,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = accent,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
                openNote.tags.forEach { tag ->
                    Surface(
                        color = JarvisPalette.Elevated,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(0.5.dp, JarvisPalette.HairlineStrong)
                    ) {
                        Text(
                            text = "#$tag",
                            fontSize = 11.sp,
                            color = JarvisPalette.TextSecondary,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                }
                Text(
                    text = dateFmt.format(Date(openNote.updatedAtMs)),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = JarvisPalette.TextTertiary,
                    modifier = Modifier.padding(start = 4.dp)
                )
            }

            Spacer(Modifier.height(12.dp))

            // Primary Pop-Out Floating Window CTA
            Button(
                onClick = { onPopOutWindow(openNote.noteId) },
                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
            ) {
                Text("Pop Out Floating Window", fontWeight = FontWeight.Medium, fontSize = 14.sp)
            }

            Spacer(Modifier.height(8.dp))

            // Compact secondary actions: Pin, Keep, Share .md, Copy, Delete
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                PresetChip(
                    label = if (openNote.pinned) "Unpin" else "Pin",
                    selected = openNote.pinned,
                    accent = accent,
                    modifier = Modifier.weight(1f),
                    onClick = { onTogglePin(openNote.noteId) }
                )
                PresetChip(
                    label = "Keep",
                    selected = false,
                    accent = accent,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onExportToKeep(openNote.noteId)
                        statusNotice = "Sent '${openNote.title}' to Google Keep."
                    }
                )
                PresetChip(
                    label = "Share",
                    selected = false,
                    accent = accent,
                    modifier = Modifier.weight(1f),
                    onClick = { shareNoteMd(openNote) }
                )
                PresetChip(
                    label = "Copy",
                    selected = false,
                    accent = accent,
                    modifier = Modifier.weight(1f),
                    onClick = { copyNoteMd(openNote) }
                )
                PresetChip(
                    label = "Delete",
                    selected = false,
                    accent = JarvisPalette.Danger,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onDeleteNote(openNote.noteId)
                        selectedNoteId = null
                    }
                )
            }

            if (statusNotice.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(statusNotice, fontSize = 12.sp, color = accent)
            }

            Spacer(Modifier.height(14.dp))

            // Rendered Markdown & Interactive Checkboxes Preview Card
            SheetGroupBox {
                Column(modifier = Modifier.padding(14.dp)) {
                    val blocks = remember(openNote.contentMd) {
                        NotesManager.extractMarkdownPreviewBlocks(openNote.contentMd)
                    }
                    if (blocks.isEmpty()) {
                        Text(
                            text = "Empty note. Tap Edit to add Markdown or ask Jarvis to take notes from your screen.",
                            fontSize = 13.sp,
                            color = JarvisPalette.TextSecondary
                        )
                    } else {
                        blocks.forEach { block ->
                            when (block) {
                                is NoteMarkdownBlock.Heading -> {
                                    Text(
                                        text = block.text,
                                        fontSize = when (block.level) {
                                            1 -> 17.sp
                                            2 -> 15.5.sp
                                            else -> 14.sp
                                        },
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (block.level <= 2) JarvisPalette.TextPrimary else accent,
                                        modifier = Modifier.padding(top = 8.dp, bottom = 3.dp)
                                    )
                                }

                                is NoteMarkdownBlock.Checkbox -> {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { onToggleCheckbox(openNote.noteId, block.lineIndex) }
                                            .padding(
                                                start = (block.indentLevel * 12).dp,
                                                top = 5.dp,
                                                bottom = 5.dp
                                            ),
                                        verticalAlignment = Alignment.Top
                                    ) {
                                        Text(
                                            text = if (block.checked) "☑" else "☐",
                                            fontSize = 16.sp,
                                            color = if (block.checked) accent else JarvisPalette.TextSecondary,
                                            modifier = Modifier.padding(end = 9.dp)
                                        )
                                        Text(
                                            text = block.text,
                                            fontSize = 13.5.sp,
                                            color = if (block.checked) JarvisPalette.TextTertiary else JarvisPalette.TextPrimary,
                                            textDecoration = if (block.checked) TextDecoration.LineThrough else TextDecoration.None,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }

                                is NoteMarkdownBlock.Bullet -> {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = (block.indentLevel * 12).dp, top = 3.dp, bottom = 3.dp),
                                        verticalAlignment = Alignment.Top
                                    ) {
                                        Text("•", fontSize = 14.sp, color = accent, modifier = Modifier.padding(end = 8.dp))
                                        Text(block.text, fontSize = 13.5.sp, color = JarvisPalette.TextPrimary, modifier = Modifier.weight(1f))
                                    }
                                }

                                is NoteMarkdownBlock.Numbered -> {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = (block.indentLevel * 12).dp, top = 3.dp, bottom = 3.dp),
                                        verticalAlignment = Alignment.Top
                                    ) {
                                        Text(
                                            text = block.number,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = accent,
                                            modifier = Modifier.padding(end = 7.dp)
                                        )
                                        Text(block.text, fontSize = 13.5.sp, color = JarvisPalette.TextPrimary, modifier = Modifier.weight(1f))
                                    }
                                }

                                is NoteMarkdownBlock.Quote -> {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 4.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .width(3.dp)
                                                .height(18.dp)
                                                .background(accent.copy(alpha = 0.75f))
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(block.text, fontSize = 13.sp, color = JarvisPalette.TextSecondary)
                                    }
                                }

                                is NoteMarkdownBlock.CodeLine -> {
                                    Text(
                                        text = block.text,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        color = JarvisPalette.TextSecondary,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(JarvisPalette.Obsidian.copy(alpha = 0.6f))
                                            .padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }

                                is NoteMarkdownBlock.TableRow -> {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(if (block.isHeader) accent.copy(alpha = 0.14f) else Color.Transparent)
                                            .padding(horizontal = 6.dp, vertical = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        block.cells.forEach { cell ->
                                            Text(
                                                text = cell,
                                                fontSize = 12.5.sp,
                                                fontWeight = if (block.isHeader) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (block.isHeader) accent else JarvisPalette.TextPrimary,
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                }

                                is NoteMarkdownBlock.Divider -> {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(vertical = 8.dp),
                                        thickness = 0.6.dp,
                                        color = JarvisPalette.HairlineStrong
                                    )
                                }

                                is NoteMarkdownBlock.Paragraph -> {
                                    Text(
                                        text = block.text,
                                        fontSize = 13.5.sp,
                                        color = JarvisPalette.TextPrimary,
                                        modifier = Modifier.padding(vertical = 3.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        return
    }

    // ----- NOTES BROWSER LIST VIEW -----
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            SheetHeading("Smart Notes", "CRDT mesh-synced Markdown notes & live floating studio.")
        }
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = { startCreatingNew() },
            colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0A0C)),
            shape = RoundedCornerShape(12.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Text("+ New", fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }

    Spacer(Modifier.height(12.dp))

    // Auto-show Floating Note Window setting toggle (+ Google Drive Sync quick row when connected)
    SheetGroupBox {
        SheetToggleRow(
            title = "Auto-show Floating Note Window",
            subtitle = "Automatically display & update floating Note Studio when Jarvis takes notes",
            checked = settings.notesAutoShowWindow,
            accent = accent,
            onCheckedChange = { enabled ->
                onUpdateSettings { it.copy(notesAutoShowWindow = enabled) }
            }
        )
        if (settings.isGoogleWorkspaceConnected()) {
            SheetDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Google Drive Sync", fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextPrimary)
                    Text(
                        text = "Folder 'J.A.R.V.I.S. Notes' · ${if (settings.googleNotesDriveSyncEnabled) "Auto-sync on" else "Manual"}",
                        fontSize = 11.5.sp,
                        color = JarvisPalette.TextSecondary
                    )
                }
                OutlinedButton(
                    onClick = {
                        onSyncDriveNotes()
                        statusNotice = "Syncing with Google Drive..."
                    },
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.7.dp, accent.copy(alpha = 0.55f)),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text("Sync Drive", color = accent, fontSize = 12.sp)
                }
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    MinimalTextField(
        value = searchQuery,
        onValueChange = { searchQuery = it },
        label = "Search notes",
        placeholder = "Filter by title, tag, notebook, or text..."
    )

    Spacer(Modifier.height(10.dp))

    val notebooks = remember(notes) {
        notes.map { it.notebook.ifBlank { "Inbox" } }.distinct().sorted()
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        PresetChip(
            label = "All (${notes.size})",
            selected = selectedFilter == "ALL",
            accent = accent,
            onClick = { selectedFilter = "ALL" }
        )
        val pinnedCount = notes.count { it.pinned }
        PresetChip(
            label = "★ Pinned ($pinnedCount)",
            selected = selectedFilter == "PINNED",
            accent = accent,
            onClick = { selectedFilter = "PINNED" }
        )
        notebooks.forEach { nb ->
            PresetChip(
                label = nb,
                selected = selectedFilter.equals(nb, ignoreCase = true),
                accent = accent,
                onClick = { selectedFilter = nb }
            )
        }
    }

    Spacer(Modifier.height(14.dp))

    val filteredNotes = remember(notes, searchQuery, selectedFilter) {
        val q = searchQuery.trim().lowercase()
        notes.filter { n ->
            val filterMatch = when (selectedFilter) {
                "ALL" -> true
                "PINNED" -> n.pinned
                else -> n.notebook.equals(selectedFilter, ignoreCase = true)
            }
            val queryMatch = q.isBlank() ||
                n.title.lowercase().contains(q) ||
                n.contentMd.lowercase().contains(q) ||
                n.notebook.lowercase().contains(q) ||
                n.tags.any { it.lowercase().contains(q) }
            filterMatch && queryMatch
        }
    }

    if (filteredNotes.isEmpty()) {
        Text(
            text = if (notes.isEmpty()) {
                "No notes saved yet. Say \"Hey Jarvis, take notes from my screen\" or tap + New above."
            } else {
                "No notes match your filter."
            },
            fontSize = 13.5.sp,
            color = JarvisPalette.TextSecondary
        )
    } else {
        SheetGroupBox {
            filteredNotes.forEachIndexed { idx, note ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            selectedNoteId = note.noteId
                            editingMode = false
                            creatingNew = false
                            statusNotice = ""
                        }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (note.pinned) {
                                Text("★ ", fontSize = 13.sp, color = accent)
                            }
                            Text(
                                text = note.title,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = JarvisPalette.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                        }
                        Spacer(Modifier.height(2.dp))
                        val snippet = note.contentMd
                            .lines()
                            .map { it.trim() }
                            .filter { it.isNotBlank() }
                            .take(2)
                            .joinToString(" · ")
                            .ifBlank { "(Empty note)" }
                        Text(
                            text = snippet,
                            fontSize = 12.sp,
                            color = JarvisPalette.TextSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = note.notebook,
                                fontSize = 11.sp,
                                color = accent
                            )
                            if (note.tags.isNotEmpty()) {
                                Text(
                                    text = note.tags.take(3).joinToString(" ") { "#$it" },
                                    fontSize = 11.sp,
                                    color = JarvisPalette.TextTertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                text = dateFmt.format(Date(note.updatedAtMs)),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                color = JarvisPalette.TextTertiary
                            )
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                    IconButton(
                        onClick = { onPopOutWindow(note.noteId) },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Text("⤢", fontSize = 15.sp, color = accent)
                    }
                    IconButton(
                        onClick = { onDeleteNote(note.noteId) },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            JarvisIcons.Trash,
                            contentDescription = "Delete note",
                            tint = JarvisPalette.TextSecondary,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
                if (idx < filteredNotes.lastIndex) SheetDivider()
            }
        }
    }
}

@Composable
private fun MemorySheetContent(
    memories: List<JarvisMemory>,
    onDeleteMemory: (Long) -> Unit
) {
    SheetHeading("Memory", "Facts Jarvis remembers across conversations.")
    Spacer(Modifier.height(14.dp))

    if (memories.isEmpty()) {
        Text(
            text = "Nothing saved yet. Ask Jarvis by voice to remember preferences, routines, or details.",
            fontSize = 13.5.sp,
            color = JarvisPalette.TextSecondary
        )
    } else {
        SheetGroupBox {
            memories.forEachIndexed { idx, m ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(m.key.replace('_', ' ').replaceFirstChar { it.uppercase() }, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextPrimary)
                        Text(m.content, fontSize = 12.5.sp, color = JarvisPalette.TextSecondary)
                    }
                    IconButton(onClick = { onDeleteMemory(m.id) }, modifier = Modifier.size(34.dp)) {
                        Icon(JarvisIcons.Trash, contentDescription = "Delete", tint = JarvisPalette.TextSecondary, modifier = Modifier.size(18.dp))
                    }
                }
                if (idx < memories.lastIndex) SheetDivider()
            }
        }
    }
}

@Composable
private fun ActivitySheetContent(
    auditLogs: List<AuditLogEntry>,
    onClear: () -> Unit
) {
    val fmt = remember { SimpleDateFormat("MMM d · HH:mm", Locale.getDefault()) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            SheetHeading("Activity", "Recent phone actions executed by Jarvis.")
        }
        if (auditLogs.isNotEmpty()) {
            TextButton(onClick = onClear) {
                Text("Clear", color = JarvisPalette.Danger, fontSize = 13.sp)
            }
        }
    }
    Spacer(Modifier.height(12.dp))

    if (auditLogs.isEmpty()) {
        Text("No phone actions recorded yet.", fontSize = 13.5.sp, color = JarvisPalette.TextSecondary)
    } else {
        SheetGroupBox {
            auditLogs.take(25).forEachIndexed { idx, entry ->
                val dotColor = when {
                    !entry.approved || !entry.success -> JarvisPalette.Danger
                    entry.riskLevel == RiskLevel.SAFE -> JarvisPalette.Success
                    else -> JarvisPalette.Warning
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = entry.toolName.replace('_', ' ').replaceFirstChar { it.uppercase() },
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = JarvisPalette.TextPrimary
                            )
                            Text(
                                text = fmt.format(Date(entry.timestampMs)),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = JarvisPalette.TextTertiary
                            )
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(entry.summary, fontSize = 12.sp, color = JarvisPalette.TextSecondary, maxLines = 2)
                    }
                }
                if (idx < minOf(24, auditLogs.lastIndex)) SheetDivider()
            }
        }
    }
}

@Composable
private fun SheetHeading(title: String, subtitle: String) {
    Text(title, fontSize = 20.sp, fontWeight = FontWeight.Medium, color = JarvisPalette.TextPrimary)
    Spacer(Modifier.height(3.dp))
    Text(subtitle, fontSize = 13.sp, color = JarvisPalette.TextSecondary)
}

@Composable
private fun SheetGroupBox(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = JarvisPalette.Elevated,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(0.5.dp, JarvisPalette.Hairline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(content = content)
    }
}

@Composable
private fun SheetDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        thickness = 0.5.dp,
        color = JarvisPalette.Hairline
    )
}

@Composable
private fun SheetToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    accent: Color,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.5.sp, color = JarvisPalette.TextPrimary)
            Text(subtitle, fontSize = 12.sp, color = JarvisPalette.TextSecondary)
        }
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF0A0A0C),
                checkedTrackColor = accent,
                uncheckedThumbColor = JarvisPalette.TextSecondary,
                uncheckedTrackColor = JarvisPalette.Graphite,
                uncheckedBorderColor = JarvisPalette.HairlineStrong
            )
        )
    }
}

@Composable
private fun PermRow(
    title: String,
    subtitle: String,
    granted: Boolean?,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(
                    when (granted) {
                        true -> JarvisPalette.Success
                        false -> JarvisPalette.Warning
                        null -> JarvisPalette.TextTertiary
                    }
                )
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.5.sp, color = JarvisPalette.TextPrimary)
            Text(subtitle, fontSize = 12.sp, color = JarvisPalette.TextSecondary)
        }
        Text(
            text = if (granted == true) "On" else "Open",
            fontSize = 13.sp,
            color = if (granted == true) JarvisPalette.Success else JarvisPalette.TextSecondary
        )
    }
}

@Composable
private fun <T> SegmentedRow(
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    accent: Color,
    onSelect: (T) -> Unit
) {
    Surface(
        color = JarvisPalette.Elevated,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(0.5.dp, JarvisPalette.Hairline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            options.forEach { item ->
                val isSelected = item == selected
                Surface(
                    color = if (isSelected) accent else Color.Transparent,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onSelect(item) }
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.padding(vertical = 9.dp, horizontal = 4.dp)
                    ) {
                        Text(
                            text = labelOf(item),
                            fontSize = 12.5.sp,
                            fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal,
                            color = if (isSelected) Color(0xFF0A0A0C) else JarvisPalette.TextSecondary,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MinimalTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    singleLine: Boolean = true,
    secret: Boolean = false,
    trailing: (@Composable () -> Unit)? = null
) {
    @Suppress("DEPRECATION")
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 12.5.sp) },
        placeholder = { Text(placeholder, color = JarvisPalette.TextTertiary, fontSize = 14.sp) },
        singleLine = singleLine,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        trailingIcon = trailing,
        shape = RoundedCornerShape(14.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = JarvisPalette.HairlineStrong,
            unfocusedBorderColor = JarvisPalette.Hairline,
            focusedContainerColor = JarvisPalette.Elevated,
            unfocusedContainerColor = JarvisPalette.Elevated,
            focusedTextColor = JarvisPalette.TextPrimary,
            unfocusedTextColor = JarvisPalette.TextPrimary,
            focusedLabelColor = JarvisPalette.TextSecondary,
            unfocusedLabelColor = JarvisPalette.TextSecondary
        ),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
    )
}
