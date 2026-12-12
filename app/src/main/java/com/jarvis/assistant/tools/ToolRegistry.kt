package com.jarvis.assistant.tools

import android.content.Context
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.ToolCall
import com.jarvis.assistant.agent.ToolResult
import com.jarvis.assistant.assist.ImageCanvasManager
import com.jarvis.assistant.assist.JarvisVisualOverlayManager
import com.jarvis.assistant.assist.NotesManager
import com.jarvis.assistant.assist.WebAppWindowManager
import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.device.DeviceTelemetryMonitor
import com.jarvis.assistant.device.InstalledAppsRepository
import com.jarvis.assistant.integrations.GoogleDriveNotesSync
import com.jarvis.assistant.integrations.GoogleWorkspaceClient
import com.jarvis.assistant.integrations.SpotifyClient
import com.jarvis.assistant.link.JarvisPcLinkClient

interface ToolExecutor {
    fun allSpecs(): List<ToolSpec>
    fun findSpec(name: String): ToolSpec?
    suspend fun execute(call: ToolCall): ToolResult
}

class ToolRegistry(
    context: Context,
    appsRepo: InstalledAppsRepository,
    telemetryMonitor: DeviceTelemetryMonitor,
    store: JarvisStore,
    private val settingsProvider: () -> JarvisSettings = { JarvisSettings() },
    prepareScreenForPilot: suspend () -> Unit = {},
    pcBaseUrlProvider: () -> String = { settingsProvider().pcBridgeUrl },
    private val meshClientProvider: () -> JarvisPcLinkClient? = { null },
    private val isLiveVoiceProvider: () -> Boolean = { false },
    private val getRemoteControlTarget: () -> Pair<String, String>? = { null },
    private val setRemoteControlTarget: (String, String) -> Unit = { _, _ -> },
    private val clearRemoteControlTarget: () -> Unit = {},
    visualOverlayManager: JarvisVisualOverlayManager? = null,
    imageCanvasManager: ImageCanvasManager? = null,
    webAppWindowManager: WebAppWindowManager? = null,
    notesManager: NotesManager? = null,
    private val lastAssistantReplyProvider: () -> String = { "" },
    private val googleWorkspaceClientProvider: () -> GoogleWorkspaceClient = { GoogleWorkspaceClient(settingsProvider) },
    private val googleDriveNotesSyncProvider: () -> GoogleDriveNotesSync? = { null },
    private val spotifyClientProvider: () -> SpotifyClient = { SpotifyClient(settingsProvider) }
) : ToolExecutor {

    private val tools: Map<String, JarvisTool>

    init {
        val resolvedVisualOverlayManager = visualOverlayManager ?: JarvisVisualOverlayManager()
        val resolvedImageCanvasManager = imageCanvasManager ?: ImageCanvasManager(appContext = context)
        val resolvedWebAppWindowManager = webAppWindowManager ?: WebAppWindowManager(appContext = context)
        val resolvedNotesManager = notesManager ?: NotesManager(store = store, appContext = context)
        val list: List<JarvisTool> = listOf(
            // System Hardware & OS Controls
            EndConversationTool(),
            SetFlashlightTool(context),
            SetVolumeTool(context),
            SetRingerModeTool(context),
            SetBrightnessTool(context),
            SetDndTool(context),
            MediaControlTool(context),
            OpenSystemPanelTool(context),
            // Multimodal Vision (Dual-Source Screen & Rear Camera) & Tier 2 Deep Specialist
            AnalyzeScreenVisionTool(settingsProvider, prepareScreenForPilot, context),
            LookWithCameraTool(context, settingsProvider, prepareScreenForPilot),
            DeepThinkSpecialistTool(context, settingsProvider, prepareScreenForPilot),
            // Preset-Free Screen Marker, On-Screen Text Boxes, Surgical Editing & Holographic Projection (v5.6.0 - v6.1.0)
            DrawOnScreenTool(resolvedVisualOverlayManager, settingsProvider, prepareScreenForPilot),
            AddTextBoxTool(resolvedVisualOverlayManager, settingsProvider, prepareScreenForPilot),
            ModifyDrawingTool(resolvedVisualOverlayManager, resolvedImageCanvasManager, prepareScreenForPilot, settingsProvider = settingsProvider),
            ProjectOnScreenTool(resolvedVisualOverlayManager, settingsProvider, prepareScreenForPilot),
            DismissVisualOverlayTool(resolvedVisualOverlayManager),
            // Floating Movable & Resizable Image Canvas Window (v5.9.0 - v6.1.0)
            CaptureImageWindowTool(context, resolvedImageCanvasManager, settingsProvider, prepareScreenForPilot),
            EditImageWindowTool(resolvedImageCanvasManager, settingsProvider),
            ControlImageWindowTool(context, resolvedImageCanvasManager, settingsProvider),
            // Floating Movable & Resizable Interactive Web App Windows (v6.1.0)
            OpenWebAppWindowTool(resolvedWebAppWindowManager, settingsProvider),
            ControlWebAppWindowTool(resolvedWebAppWindowManager, settingsProvider),
            // Persistent CRDT Smart Notes, One-Shot Screen/Camera/Clipboard/Reply Capture & Floating Note Studio (v6.2.0)
            TakeNoteTool(
                context = context,
                store = store,
                notesManager = resolvedNotesManager,
                settingsProvider = settingsProvider,
                prepareScreenForPilot = prepareScreenForPilot,
                lastReplyProvider = lastAssistantReplyProvider,
                extraOverlayHider = { block ->
                    resolvedImageCanvasManager.withTemporarilyHidden {
                        resolvedWebAppWindowManager.withTemporarilyHidden {
                            block()
                        }
                    }
                }
            ),
            ManageNotesTool(context = context, store = store, notesManager = resolvedNotesManager),
            // Live Web Grounding, GPS, Weather & Public Transit
            LiveWebAnswerTool(settingsProvider),
            FetchWebpageTool(),
            GetCurrentLocationTool(context),
            GetWeatherTool(context),
            GetPublicTransitTool(context, store, settingsProvider),
            // App, Navigation & Direct Media/Messaging
            ListInstalledAppsTool(appsRepo),
            OpenAppTool(appsRepo, prepareScreenForPilot),
            NavigateToTool(context, prepareScreenForPilot),
            SendWhatsAppTool(context, prepareScreenForPilot),
            PlayMusicTool(
                context = context,
                prepareScreenForPilot = prepareScreenForPilot,
                spotifyClientProvider = { if (settingsProvider().isSpotifyConnected()) spotifyClientProvider() else null },
                settingsProvider = settingsProvider
            ),
            SwitchSpotifyDeviceTool(
                context = context,
                prepareScreenForPilot = prepareScreenForPilot,
                spotifyClientProvider = { if (settingsProvider().isSpotifyConnected()) spotifyClientProvider() else null },
                settingsProvider = settingsProvider
            ),
            OpenUrlTool(context, prepareScreenForPilot),
            WebSearchTool(context, prepareScreenForPilot),
            // Accessibility & Vision Screen Pilot
            ReadScreenTool(prepareScreenForPilot),
            LocateAndTapTool(settingsProvider, prepareScreenForPilot),
            TapElementTool(prepareScreenForPilot),
            TapCoordinatesTool(prepareScreenForPilot),
            TypeTextTool(prepareScreenForPilot),
            ScrollScreenTool(prepareScreenForPilot),
            DragAndDropTool(settingsProvider, prepareScreenForPilot),
            TouchGestureTool(settingsProvider, prepareScreenForPilot),
            GlobalActionTool(prepareScreenForPilot),
            WaitBrieflyTool(),
            // Communications & Notifications
            FindContactTool(context),
            MakeCallTool(context),
            SendSmsTool(context),
            GetNotificationsTool(),
            DismissNotificationTool(),
            ReplyNotificationTool(),
            // Productivity, Clock & Scheduled Reminders
            SetAlarmTool(context),
            SetTimerTool(context),
            ScheduleReminderTool(context, store),
            ListRemindersTool(store),
            CancelReminderTool(context, store),
            DismissReminderTool(context, store),
            GetCalendarEventsTool(context),
            CreateCalendarEventTool(context),
            ClipboardTool(context),
            // Suit Diagnostics
            GetDeviceDiagnosticsTool(telemetryMonitor),
            // Hardware IR Blaster & Smart Home / Alexa / PC Ecosystem
            ControlIrDeviceTool(context),
            ListSmartHomeEntitiesTool(settingsProvider),
            SmartHomeControlTool(settingsProvider),
            AlexaTriggerRoutineTool(settingsProvider),
            AlexaAnnounceTool(settingsProvider),
            AlexaAppCommandTool(context, prepareScreenForPilot),
            PcBridgeActionTool(settingsProvider, pcBaseUrlProvider, meshClientProvider, isLiveVoiceProvider),
            // Unified N-Device Mesh Tools (v5.0.0 — v5.3.0 Universal 1:1 Parity)
            MeshListDevicesTool(settingsProvider, meshClientProvider),
            MeshDeviceActionTool(settingsProvider, meshClientProvider, isLiveVoiceProvider),
            MeshRemoteTool(settingsProvider, meshClientProvider, isLiveVoiceProvider),
            MeshListRemoteToolsTool(settingsProvider, meshClientProvider),
            MeshRemoteSessionTool(
                settingsProvider = settingsProvider,
                meshClientProvider = meshClientProvider,
                getRemoteTarget = getRemoteControlTarget,
                setRemoteTarget = setRemoteControlTarget,
                clearRemoteTarget = clearRemoteControlTarget
            ),
            MeshRenameDeviceTool(settingsProvider, meshClientProvider),
            MeshSetPriorityDeviceTool(settingsProvider, meshClientProvider),
            MeshIntercomAnnounceTool(settingsProvider, meshClientProvider),
            MeshHandoffMediaTool(settingsProvider, meshClientProvider),
            // Memory & Stark Protocols
            RememberFactTool(store),
            RecallMemoriesTool(store),
            ForgetMemoryTool(store),
            ListProtocolsTool(store),
            CreateProtocolTool(store),
            DeleteProtocolTool(store),
            // Google Workspace (Free Personal Suite + Drive Notes Sync + Keep Bridge, v6.7.0)
            GoogleGmailTool(googleWorkspaceClientProvider),
            GoogleCalendarTool(googleWorkspaceClientProvider),
            GoogleDriveTool(googleWorkspaceClientProvider, googleDriveNotesSyncProvider),
            GoogleDocsTool(
                clientProvider = googleWorkspaceClientProvider,
                context = context,
                settingsProvider = settingsProvider,
                prepareScreenForPilot = prepareScreenForPilot
            ),
            GoogleSheetsTool(googleWorkspaceClientProvider),
            GoogleSlidesTool(googleWorkspaceClientProvider),
            GoogleTasksTool(googleWorkspaceClientProvider),
            GoogleContactsTool(googleWorkspaceClientProvider),
            GoogleKeepTool(context, store, googleWorkspaceClientProvider, settingsProvider),
            // One-Shot Snap & File (Visual Capture -> Structured Extraction -> Calendar/Sheets/Tasks/Docs/Notes, v6.10.0)
            SnapAndFileTool(
                context = context,
                store = store,
                notesManager = resolvedNotesManager,
                googleWorkspaceClientProvider = googleWorkspaceClientProvider,
                settingsProvider = settingsProvider,
                prepareScreenForPilot = prepareScreenForPilot
            ),
            // Spotify Web API (PKCE Playback, Connect & Library, v6.7.0+)
            SpotifyControlTool(
                context = context,
                clientProvider = spotifyClientProvider,
                prepareScreenForPilot = prepareScreenForPilot,
                settingsProvider = settingsProvider
            ),
            SpotifyLibraryTool(
                clientProvider = spotifyClientProvider,
                settingsProvider = settingsProvider,
                context = context,
                prepareScreenForPilot = prepareScreenForPilot
            )
        )
        tools = list.associateBy { it.spec.name }
    }

    private val hasIrBlaster: Boolean = com.jarvis.assistant.device.DeviceSetupHelper.hasIrBlaster(context)

    override fun allSpecs(): List<ToolSpec> {
        val settings = settingsProvider()
        val meshClient = meshClientProvider()
        val hasMeshRemote = meshClient?.meshDevices?.value?.any { !it.isSelf && !it.revoked } == true
        val pcLinked = (settings.pcBridgeUrl.isNotBlank() && settings.pcBridgeToken.isNotBlank()) ||
            meshClient?.meshDevices?.value?.any { !it.isSelf && !it.revoked && it.platform == "windows" } == true
        val googleConnected = settings.isGoogleWorkspaceConnected()
        val spotifyConnected = settings.isSpotifyConnected()
        return tools.values
            .filter { tool ->
                when (tool.spec.name) {
                    "control_ir_device" -> hasIrBlaster
                    "pc_bridge_action" -> pcLinked
                    "mesh_list_devices", "mesh_rename_device", "mesh_set_priority_device" -> meshClient != null
                    "mesh_device_action", "mesh_intercom_announce", "mesh_handoff_media",
                    "mesh_remote_tool", "mesh_list_remote_tools", "mesh_remote_session" ->
                        meshClient != null && (hasMeshRemote || pcLinked)
                    "google_gmail", "google_calendar", "google_drive", "google_docs",
                    "google_sheets", "google_slides", "google_tasks", "google_contacts", "google_keep" ->
                        googleConnected
                    "spotify_control", "spotify_library" -> spotifyConnected
                    else -> true
                }
            }
            .map { it.spec }
    }

    override fun findSpec(name: String): ToolSpec? = allSpecs().firstOrNull { it.name == name } ?: tools[name]?.spec

    override suspend fun execute(call: ToolCall): ToolResult {
        val tool = tools[call.name]
            ?: return ToolResult(
                toolCallId = call.id,
                toolName = call.name,
                success = false,
                output = "Unknown tool '${call.name}'."
            )
        return runCatching {
            val out = tool.execute(call.arguments)
            ToolResult(
                toolCallId = call.id,
                toolName = call.name,
                success = out.success,
                output = out.message,
                data = out.data
            )
        }.getOrElse { err ->
            ToolResult(
                toolCallId = call.id,
                toolName = call.name,
                success = false,
                output = "Tool '${call.name}' threw an error: ${err.message}"
            )
        }
    }
}
