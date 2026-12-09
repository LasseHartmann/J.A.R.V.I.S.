package com.jarvis.assistant.tools

import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.MeshCrypto
import com.jarvis.assistant.agent.MeshDeviceRecord
import com.jarvis.assistant.agent.MeshDeviceType
import com.jarvis.assistant.agent.RiskLevel
import com.jarvis.assistant.link.JarvisPcLinkClient
import com.jarvis.assistant.link.MeshResolveResult
import com.jarvis.assistant.link.MeshTargetResolver
import org.json.JSONArray
import org.json.JSONObject

private fun formatPriorityFallbackNote(resolved: MeshResolveResult, target: MeshDeviceRecord): String {
    val offlineName = resolved.fallbackFromPriorityName?.trim().orEmpty()
    if (offlineName.isEmpty()) return ""
    return " (Note: priority ${target.deviceType} '$offlineName' is offline; routed to '${target.displayName}')"
}

class MeshListDevicesTool(
    private val settingsProvider: () -> JarvisSettings,
    private val meshClientProvider: () -> JarvisPcLinkClient?
) : JarvisTool {

    override val spec = ToolSpec(
        name = "mesh_list_devices",
        description = "Lists this device ([THIS DEVICE]) and all other registered devices in the user's J.A.R.V.I.S. N-Device Mesh, including display name, device type, platform, live online/offline status, battery level, and capabilities.",
        params = listOf(
            ToolParam(
                name = "include_offline",
                type = "boolean",
                description = "Whether to include offline devices (default true)."
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val includeOffline = if (args.has("include_offline") && !args.isNull("include_offline")) {
            args.optBoolean("include_offline", true)
        } else true

        val client = meshClientProvider()
        val settings = settingsProvider()
        val devices = client?.meshDevices?.value?.takeIf { it.isNotEmpty() } ?: listOf(
            MeshDeviceRecord(
                deviceId = settings.deviceId.ifBlank { "dev_local" },
                displayName = settings.effectiveDeviceName(),
                deviceType = MeshDeviceType.normalizeWire(settings.deviceType),
                platform = "android",
                online = true,
                isSelf = true
            )
        )

        val visible = devices.filter { !it.revoked && (includeOffline || it.online || it.isSelf) }
        val lines = visible.map { d ->
            val tag = if (d.isSelf || d.deviceId == settings.deviceId) "[THIS DEVICE]" else if (d.online) "[ONLINE]" else "[OFFLINE]"
            val isPriority = settings.isPriorityDevice(d.deviceId, d.deviceType)
            val priorityTag = if (isPriority) " [PRIORITY ${MeshDeviceType.normalizeWire(d.deviceType).uppercase()}]" else ""
            val batt = if (d.batteryPct in 0..100) {
                val chg = if (d.charging) " charging" else ""
                " | battery=${d.batteryPct}%$chg"
            } else ""
            val caps = if (d.capabilities.isNotEmpty()) " | caps=${d.capabilities.joinToString(",")}" else ""
            "$tag$priorityTag ${d.displayName} (id=${d.deviceId}, type=${d.deviceType}, platform=${d.platform}$batt$caps)"
        }
        val arr = JSONArray()
        visible.forEach { d ->
            val isPriority = settings.isPriorityDevice(d.deviceId, d.deviceType)
            arr.put(
                d.toWireJson()
                    .put("online", d.online)
                    .put("is_self", d.isSelf)
                    .put("is_priority", isPriority)
            )
        }
        return ToolExecutionOutput(
            success = true,
            message = "J.A.R.V.I.S. Mesh Devices (${visible.size}):\n" + lines.joinToString("\n"),
            data = JSONObject()
                .put("devices", arr)
                .put("priority_devices", MeshCrypto.priorityDevicesToJson(settings.priorityDevices))
        )
    }
}

class MeshDeviceActionTool(
    private val settingsProvider: () -> JarvisSettings,
    private val meshClientProvider: () -> JarvisPcLinkClient?,
    private val isLiveVoiceProvider: () -> Boolean = { false }
) : JarvisTool {

    override val spec = ToolSpec(
        name = "mesh_device_action",
        description = "Executes an action on any device in the J.A.R.V.I.S. Mesh (Windows Desktop/Laptop, iPad/iPhone, or Android Phone/Tablet). Resolves target_device by device_id, custom name, device_type (desktop/laptop/phone/tablet/tv_hub), 'self', 'others', or 'all'. Runs locally with zero network round-trip if targeting Self. IMPORTANT: For ANY multi-step, screen-control, clicking, typing, searching, or complicated task on another device, ALWAYS delegate the ENTIRE complete goal in ONE single call using action='run_directive' with the full instructions in 'value' so the target device's own Gemini 4 visual pilot executes every step autonomously.",
        params = listOf(
            ToolParam(
                name = "target_device",
                type = "string",
                description = "Target device selector: device_id, display name (or substring), device_type (desktop, laptop, phone, tablet, tv_hub), 'self', 'others', or 'all'.",
                required = true
            ),
            ToolParam(
                name = "action",
                type = "string",
                description = "Action to execute: run_directive, confirm_action, list_tools, invoke_tool, ping, ring_locator, intercom, status, telemetry, open_url, get_active_url, navigate_to, launch_app, window_control, analyze_screen, list_cameras, look_with_camera, camera_peek, receive_file, beam_screenshot, media_pause, media_handoff, set_clipboard, get_clipboard, cancel, lock_pc, brightness, media_play_pause, media_next, media_prev, volume_mute, volume_up, volume_down, notify.",
                required = true
            ),
            ToolParam(
                name = "value",
                type = "string",
                description = "Primary argument: COMPLETE multi-step natural-language goal for run_directive, '<confirm_id>:approve' or '<confirm_id>:deny' for confirm_action, URL for open_url, clipboard text for set_clipboard, app name for launch_app, vision question, brightness %, or notification message."
            ),
            ToolParam(
                name = "camera",
                type = "string",
                description = "Optional camera selector (e.g. '0', 'webcam', 'all')."
            ),
            ToolParam(
                name = "title",
                type = "string",
                description = "Optional notification title or window title."
            ),
            ToolParam(
                name = "command",
                type = "string",
                description = "Optional sub-command (e.g. window_control: focus, minimize, maximize, snap_left, snap_right, close)."
            ),
            ToolParam(
                name = "lens",
                type = "string",
                description = "Optional mobile camera lens: 'back' or 'front'."
            ),
            ToolParam(
                name = "destination",
                type = "string",
                description = "Optional navigation destination address/place for navigate_to."
            ),
            ToolParam(
                name = "travel_mode",
                type = "string",
                description = "Optional travel mode for navigate_to: driving, walking, transit, bicycling."
            ),
            ToolParam(
                name = "monitor",
                type = "string",
                description = "Optional desktop monitor selector for analyze_screen."
            ),
            ToolParam(
                name = "path",
                type = "string",
                description = "Optional file path for file operations or handoff."
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = meshClientProvider()
            ?: return ToolExecutionOutput(false, "Mesh client is not initialized.")
        val selector = args.optString("target_device").trim()
        val action = args.optString("action").trim().lowercase()
        if (selector.isBlank() || action.isBlank()) {
            return ToolExecutionOutput(false, "Both 'target_device' and 'action' are required.")
        }

        val settings = settingsProvider()
        val allDevices = client.meshDevices.value
        val resolved = MeshTargetResolver.resolveWithMeta(
            selector = selector,
            selfDeviceId = settings.deviceId,
            devices = allDevices,
            priorityDevices = settings.priorityDevices
        )
        val targets = resolved.targets
        if (targets.isEmpty()) {
            val available = allDevices.filter { !it.revoked }.joinToString(", ") { "${it.displayName} (${it.deviceType})" }
            return ToolExecutionOutput(
                false,
                "No mesh device matched '$selector'. Available devices: ${available.ifBlank { "none" }}."
            )
        }

        val payload = JSONObject().apply {
            listOf("value", "camera", "title", "command", "lens", "destination", "travel_mode", "monitor", "path")
                .forEach { key ->
                    val v = args.optString(key).trim()
                    if (v.isNotEmpty()) put(key, v)
                }
            if (args.has("value")) {
                val v = args.optString("value").trim()
                if (v.isNotEmpty()) {
                    when (action) {
                        "run_directive" -> put("directive", v)
                        "open_url" -> put("url", v)
                        "set_clipboard" -> put("text", v)
                        "navigate_to" -> if (!has("destination")) put("destination", v)
                    }
                }
            }
            if (action == "run_directive" || action == "invoke_tool") {
                put("live_caller", isLiveVoiceProvider())
            }
            if (args.has("reset_session") && !args.isNull("reset_session")) {
                put("reset_session", args.optBoolean("reset_session", false))
            }
            if (args.has("speak_on_target") && !args.isNull("speak_on_target")) {
                put("speak_on_target", args.optBoolean("speak_on_target", false))
            }
        }

        val localPath = args.optString("path").trim()
        val openAfter = args.optBoolean("open_after", false)

        if (targets.size == 1) {
            val target = targets.first()
            val res = if (action == "receive_file" && localPath.isNotBlank() && !args.has("data_b64")) {
                client.sendFileToDevice(target, localPath, openAfter = openAfter)
            } else {
                client.executeActionOnDevice(target, action, payload)
            }
            val fallbackNote = formatPriorityFallbackNote(resolved, target)
            return ToolExecutionOutput(res.success, res.output + fallbackNote, res.data)
        }

        val outcomes = mutableListOf<String>()
        var anySuccess = false
        for (target in targets) {
            val res = if (action == "receive_file" && localPath.isNotBlank() && !args.has("data_b64")) {
                client.sendFileToDevice(target, localPath, openAfter = openAfter)
            } else {
                client.executeActionOnDevice(target, action, payload)
            }
            if (res.success) anySuccess = true
            val prefix = if (res.success) "OK" else "FAIL"
            outcomes.add("${target.displayName} [$prefix]: ${res.output}")
        }
        return ToolExecutionOutput(
            success = anySuccess,
            message = outcomes.joinToString("\n")
        )
    }
}

class MeshIntercomAnnounceTool(
    private val settingsProvider: () -> JarvisSettings,
    private val meshClientProvider: () -> JarvisPcLinkClient?
) : JarvisTool {

    override val spec = ToolSpec(
        name = "mesh_intercom_announce",
        description = "Broadcasts a spoken Intercom announcement (with Stark chime + notification + Neural TTS) to a specific device, device type, 'others', or 'all' devices on the J.A.R.V.I.S. Mesh.",
        params = listOf(
            ToolParam(
                name = "target_device",
                type = "string",
                description = "Target device selector: display name, device_type (desktop, laptop, phone, tablet, tv_hub), device_id, 'others', or 'all'.",
                required = true
            ),
            ToolParam(
                name = "message",
                type = "string",
                description = "Spoken announcement text to broadcast on the target device(s).",
                required = true
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = meshClientProvider()
            ?: return ToolExecutionOutput(false, "Mesh client is not initialized.")
        val selector = args.optString("target_device").trim()
        val message = args.optString("message").trim()
        if (selector.isBlank() || message.isBlank()) {
            return ToolExecutionOutput(false, "Both 'target_device' and 'message' are required.")
        }
        val settings = settingsProvider()
        val resolved = MeshTargetResolver.resolveWithMeta(
            selector = selector,
            selfDeviceId = settings.deviceId,
            devices = client.meshDevices.value,
            priorityDevices = settings.priorityDevices
        )
        val targets = resolved.targets
        if (targets.isEmpty()) {
            return ToolExecutionOutput(false, "No mesh device matched '$selector' for intercom announcement.")
        }
        val lines = mutableListOf<String>()
        var anyOk = false
        for (target in targets) {
            val res = client.sendIntercom(target, message)
            if (res.success) anyOk = true
            lines.add("${target.displayName}: ${res.output}")
        }
        val fallbackNote = if (targets.size == 1) formatPriorityFallbackNote(resolved, targets.first()) else ""
        return ToolExecutionOutput(anyOk, lines.joinToString("\n") + fallbackNote)
    }
}

class MeshHandoffMediaTool(
    private val settingsProvider: () -> JarvisSettings,
    private val meshClientProvider: () -> JarvisPcLinkClient?
) : JarvisTool {

    override val spec = ToolSpec(
        name = "mesh_handoff_media",
        description = "Hands off the current media/video/webpage URL from this device to another mesh device (e.g., move a YouTube video or article to a Tablet or Desktop), optionally pausing local media playback automatically.",
        params = listOf(
            ToolParam(
                name = "target_device",
                type = "string",
                description = "Target device selector: display name, device_type (desktop, laptop, tablet, phone, tv_hub), or device_id.",
                required = true
            ),
            ToolParam(
                name = "url",
                type = "string",
                description = "Optional media or webpage URL to open on the target device (if omitted, uses a URL from the local clipboard)."
            ),
            ToolParam(
                name = "pause_local",
                type = "boolean",
                description = "Whether to pause media playback on this device when handing off (default true)."
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = meshClientProvider()
            ?: return ToolExecutionOutput(false, "Mesh client is not initialized.")
        val selector = args.optString("target_device").trim()
        if (selector.isBlank()) {
            return ToolExecutionOutput(false, "'target_device' is required.")
        }
        val url = args.optString("url").trim().takeIf { it.isNotEmpty() }
        val pauseLocal = if (args.has("pause_local") && !args.isNull("pause_local")) {
            args.optBoolean("pause_local", true)
        } else true

        val settings = settingsProvider()
        val resolved = MeshTargetResolver.resolveWithMeta(
            selector = selector,
            selfDeviceId = settings.deviceId,
            devices = client.meshDevices.value,
            priorityDevices = settings.priorityDevices
        )
        val target = resolved.targets.firstOrNull()
            ?: return ToolExecutionOutput(false, "No mesh device matched '$selector' for media handoff.")

        val res = client.handoffMediaToDevice(target, explicitUrl = url, pauseLocal = pauseLocal)
        val fallbackNote = formatPriorityFallbackNote(resolved, target)
        return ToolExecutionOutput(res.success, res.output + fallbackNote, res.data)
    }
}

class MeshRenameDeviceTool(
    private val settingsProvider: () -> JarvisSettings,
    private val meshClientProvider: () -> JarvisPcLinkClient?
) : JarvisTool {

    override val spec = ToolSpec(
        name = "mesh_rename_device",
        description = "Renames and/or updates the device_type of ANY device in the J.A.R.V.I.S. Mesh (including 'self') and synchronizes the change across all devices via CRDT.",
        params = listOf(
            ToolParam(
                name = "target_device",
                type = "string",
                description = "Device to edit: 'self', device_id, current display name, or device_type.",
                required = true
            ),
            ToolParam(
                name = "new_name",
                type = "string",
                description = "New human-friendly display name for the device."
            ),
            ToolParam(
                name = "new_type",
                type = "string",
                description = "New device type classification.",
                enumValues = listOf("desktop", "laptop", "phone", "tablet", "tv_hub", "other")
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = meshClientProvider()
            ?: return ToolExecutionOutput(false, "Mesh client is not initialized.")
        val selector = args.optString("target_device").trim()
        val newName = args.optString("new_name").trim().takeIf { it.isNotEmpty() }
        val newType = args.optString("new_type").trim().takeIf { it.isNotEmpty() }
            ?.let { MeshDeviceType.normalizeWire(it) }

        if (selector.isBlank()) {
            return ToolExecutionOutput(false, "'target_device' is required.")
        }
        if (newName == null && newType == null) {
            return ToolExecutionOutput(false, "Provide at least 'new_name' or 'new_type'.")
        }

        val settings = settingsProvider()
        val matched = MeshTargetResolver.resolve(
            selector = selector,
            selfDeviceId = settings.deviceId,
            devices = client.meshDevices.value,
            priorityDevices = settings.priorityDevices
        )
        val target = matched.firstOrNull()
            ?: return ToolExecutionOutput(false, "Could not find a mesh device matching '$selector'.")

        val updated = client.updateDeviceProfile(
            deviceId = target.deviceId,
            displayName = newName,
            deviceType = newType
        ) ?: return ToolExecutionOutput(false, "Failed to update profile for '${target.displayName}'.")

        val summary = buildString {
            append("Updated '${target.displayName}' -> '${updated.displayName}' (type: ${updated.deviceType})")
            append(" and synced across the J.A.R.V.I.S. Mesh.")
        }
        return ToolExecutionOutput(
            success = true,
            message = summary,
            data = updated.toWireJson()
        )
    }
}

class MeshRemoteTool(
    private val settingsProvider: () -> JarvisSettings,
    private val meshClientProvider: () -> JarvisPcLinkClient?,
    private val isLiveVoiceProvider: () -> Boolean = { false }
) : JarvisTool {

    override val spec = ToolSpec(
        name = "mesh_remote_tool",
        description = "Directly invokes ANY specific registered tool on another device in the J.A.R.V.I.S. Mesh (e.g., set_volume, open_app, navigate_to, send_whatsapp, run_powershell, create_apple_reminder) with structured JSON arguments and zero extra LLM round-trip. Call mesh_list_remote_tools first if unsure of exact tool names or parameters.",
        params = listOf(
            ToolParam(
                name = "target_device",
                type = "string",
                description = "Target device selector: device_id, display name (or substring), device_type (desktop, laptop, phone, tablet, tv_hub), or 'self'.",
                required = true
            ),
            ToolParam(
                name = "tool_name",
                type = "string",
                description = "Exact registered tool name to invoke on the target device.",
                required = true
            ),
            ToolParam(
                name = "arguments_json",
                type = "string",
                description = "Optional JSON object string of arguments for the remote tool (e.g. '{\"app_name\":\"Spotify\"}').",
                required = false
            ),
            ToolParam(
                name = "return_preview",
                type = "boolean",
                description = "Optional boolean requesting post-action preview/context when supported (default false).",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = meshClientProvider()
            ?: return ToolExecutionOutput(false, "Mesh client is not initialized.")
        val selector = args.optString("target_device").trim()
        val toolName = args.optString("tool_name").trim()
        if (selector.isBlank() || toolName.isBlank()) {
            return ToolExecutionOutput(false, "Both 'target_device' and 'tool_name' are required.")
        }

        val parsedArgs: JSONObject = when {
            args.optJSONObject("arguments") != null -> args.optJSONObject("arguments")!!
            args.optString("arguments_json").trim().isNotEmpty() -> {
                val raw = args.optString("arguments_json").trim()
                runCatching { JSONObject(raw) }.getOrElse {
                    return ToolExecutionOutput(false, "Invalid 'arguments_json': must be a valid JSON object string.")
                }
            }
            else -> JSONObject()
        }

        val settings = settingsProvider()
        val allDevices = client.meshDevices.value
        val resolved = MeshTargetResolver.resolveWithMeta(
            selector = selector,
            selfDeviceId = settings.deviceId,
            devices = allDevices,
            priorityDevices = settings.priorityDevices
        )
        val target = resolved.targets.firstOrNull()
            ?: run {
                val available = allDevices.filter { !it.revoked }.joinToString(", ") { "${it.displayName} (${it.deviceType})" }
                return ToolExecutionOutput(
                    false,
                    "No mesh device matched '$selector'. Available devices: ${available.ifBlank { "none" }}."
                )
            }

        val payload = JSONObject()
            .put("tool_name", toolName)
            .put("arguments", parsedArgs)
            .put("arguments_json", parsedArgs.toString())
            .put("live_caller", isLiveVoiceProvider())
            .put("return_preview", args.optBoolean("return_preview", false))

        val res = client.executeActionOnDevice(target, "invoke_tool", payload)
        val fallbackNote = formatPriorityFallbackNote(resolved, target)
        return ToolExecutionOutput(res.success, res.output + fallbackNote, res.data)
    }
}

class MeshListRemoteToolsTool(
    private val settingsProvider: () -> JarvisSettings,
    private val meshClientProvider: () -> JarvisPcLinkClient?
) : JarvisTool {

    override val spec = ToolSpec(
        name = "mesh_list_remote_tools",
        description = "Lists registered tools (names, descriptions, risk levels, and parameters) available on another device in the J.A.R.V.I.S. Mesh so you can call them directly with mesh_remote_tool.",
        params = listOf(
            ToolParam(
                name = "target_device",
                type = "string",
                description = "Target device selector: device_id, display name, device_type (desktop, laptop, phone, tablet, tv_hub), or 'self'.",
                required = true
            ),
            ToolParam(
                name = "filter",
                type = "string",
                description = "Optional case-insensitive keyword filter to narrow the returned tool list.",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val client = meshClientProvider()
            ?: return ToolExecutionOutput(false, "Mesh client is not initialized.")
        val selector = args.optString("target_device").trim()
        if (selector.isBlank()) {
            return ToolExecutionOutput(false, "'target_device' is required.")
        }
        val filter = args.optString("filter").trim()
        val settings = settingsProvider()
        val resolved = MeshTargetResolver.resolveWithMeta(
            selector = selector,
            selfDeviceId = settings.deviceId,
            devices = client.meshDevices.value,
            priorityDevices = settings.priorityDevices
        )
        val target = resolved.targets.firstOrNull()
            ?: return ToolExecutionOutput(false, "No mesh device matched '$selector'.")

        val payload = JSONObject().apply {
            if (filter.isNotBlank()) put("filter", filter)
        }
        val res = client.executeActionOnDevice(target, "list_tools", payload)
        val fallbackNote = formatPriorityFallbackNote(resolved, target)
        return ToolExecutionOutput(res.success, res.output + fallbackNote, res.data)
    }
}

class MeshRemoteSessionTool(
    private val settingsProvider: () -> JarvisSettings,
    private val meshClientProvider: () -> JarvisPcLinkClient?,
    private val getRemoteTarget: () -> Pair<String, String>? = { null },
    private val setRemoteTarget: (deviceId: String, displayName: String) -> Unit = { _, _ -> },
    private val clearRemoteTarget: () -> Unit = {}
) : JarvisTool {

    override val spec = ToolSpec(
        name = "mesh_remote_session",
        description = "Starts, stops, or checks Remote Control Mode so all subsequent commands automatically route to a chosen mesh device (with 10-minute idle auto-return to this device).",
        params = listOf(
            ToolParam(
                name = "action",
                type = "string",
                description = "Session action: 'start' to begin controlling target_device, 'stop' to return control to this device, or 'status' to check the current target.",
                required = true,
                enumValues = listOf("start", "stop", "status")
            ),
            ToolParam(
                name = "target_device",
                type = "string",
                description = "Target device selector required when action='start' (device_id, display name, or device_type).",
                required = false
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val action = args.optString("action").trim().lowercase()
        val settings = settingsProvider()
        val selfName = settings.effectiveDeviceName()

        return when (action) {
            "status" -> {
                val active = getRemoteTarget()
                if (active == null) {
                    ToolExecutionOutput(true, "Controlling this device locally ($selfName).")
                } else {
                    ToolExecutionOutput(
                        true,
                        "Remote Control Mode active: controlling ${active.second} (id=${active.first}).",
                        JSONObject().put("device_id", active.first).put("display_name", active.second)
                    )
                }
            }

            "stop" -> {
                clearRemoteTarget()
                ToolExecutionOutput(true, "Exited Remote Control Mode. Returned control to $selfName.")
            }

            "start" -> {
                val selector = args.optString("target_device").trim()
                if (selector.isBlank()) {
                    return ToolExecutionOutput(false, "'target_device' is required when action='start'.")
                }
                val client = meshClientProvider()
                    ?: return ToolExecutionOutput(false, "Mesh client is not initialized.")
                val resolved = MeshTargetResolver.resolveWithMeta(
                    selector = selector,
                    selfDeviceId = settings.deviceId,
                    devices = client.meshDevices.value,
                    priorityDevices = settings.priorityDevices
                )
                val target = resolved.targets.firstOrNull()
                    ?: return ToolExecutionOutput(false, "No mesh device matched '$selector'.")
                if (target.isSelf || target.deviceId == settings.deviceId) {
                    clearRemoteTarget()
                    return ToolExecutionOutput(true, "Returned control to this device ($selfName).")
                }
                setRemoteTarget(target.deviceId, target.displayName)
                val fallbackNote = formatPriorityFallbackNote(resolved, target)
                ToolExecutionOutput(
                    true,
                    "Remote Control Mode active: now controlling ${target.displayName} (${target.deviceType}). Subsequent commands will route directly to ${target.displayName} until you say 'stop controlling' or 10 minutes of inactivity.$fallbackNote",
                    JSONObject().put("device_id", target.deviceId).put("display_name", target.displayName)
                )
            }

            else -> ToolExecutionOutput(false, "Unsupported action '$action'. Expected 'start', 'stop', or 'status'.")
        }
    }
}

class MeshSetPriorityDeviceTool(
    private val settingsProvider: () -> JarvisSettings,
    private val meshClientProvider: () -> JarvisPcLinkClient?,
    private val setPriorityOverride: (suspend (deviceId: String?, category: String?, enabled: Boolean) -> Pair<Boolean, String>)? = null
) : JarvisTool {

    override val spec = ToolSpec(
        name = "mesh_set_priority_device",
        description = "Sets, clears, or inspects Priority Devices per category (phone, desktop, laptop, tablet, tv_hub, other) in the J.A.R.V.I.S. Mesh so category commands like 'my phone' or 'my PC' deterministically target the chosen device across all paired peers.",
        params = listOf(
            ToolParam(
                name = "action",
                type = "string",
                description = "Operation to perform: 'set' to assign a priority device, 'clear' to remove a priority assignment, or 'status' to list current priority devices.",
                required = true,
                enumValues = listOf("set", "clear", "status")
            ),
            ToolParam(
                name = "target_device",
                type = "string",
                description = "Device name, device_id, 'self', or category (required for action='set'; optional for action='clear').",
                required = false
            ),
            ToolParam(
                name = "category",
                type = "string",
                description = "Optional category override (defaults to the matched device's device_type).",
                required = false,
                enumValues = listOf("phone", "desktop", "laptop", "tablet", "tv_hub", "other")
            )
        ),
        defaultRisk = RiskLevel.SAFE
    )

    override suspend fun execute(args: JSONObject): ToolExecutionOutput {
        val action = args.optString("action").trim().lowercase()
        val targetDevice = args.optString("target_device").trim().takeIf { it.isNotEmpty() }
        val category = args.optString("category").trim().takeIf { it.isNotEmpty() }
        val settings = settingsProvider()
        val client = meshClientProvider()

        return when (action) {
            "status" -> {
                val map = MeshCrypto.normalizePriorityDevices(settings.priorityDevices)
                val devicesById = client?.meshDevices?.value?.associateBy { it.deviceId }.orEmpty()
                if (map.isEmpty()) {
                    return ToolExecutionOutput(
                        true,
                        "No priority devices are currently configured in the J.A.R.V.I.S. Mesh.",
                        JSONObject().put("priority_devices", JSONObject())
                    )
                }
                val lines = map.entries.map { (cat, devId) ->
                    val rec = devicesById[devId]
                    val typeLabel = MeshDeviceType.fromWire(cat).displayName
                    val namePart = when {
                        rec != null -> "${rec.displayName} (${if (rec.isSelf) "this device" else if (rec.online) "online" else "offline"}, id=$devId)"
                        devId == settings.deviceId -> "${settings.effectiveDeviceName()} (this device, id=$devId)"
                        else -> "id=$devId"
                    }
                    "- Priority $typeLabel: $namePart"
                }
                ToolExecutionOutput(
                    true,
                    "Current Mesh Priority Devices:\n" + lines.joinToString("\n"),
                    JSONObject().put("priority_devices", MeshCrypto.priorityDevicesToJson(map))
                )
            }

            "set" -> {
                if (targetDevice == null) {
                    return ToolExecutionOutput(false, "'target_device' is required when action='set'.")
                }
                val (ok, msg) = if (setPriorityOverride != null) {
                    setPriorityOverride.invoke(targetDevice, category, true)
                } else {
                    val c = client ?: return ToolExecutionOutput(false, "Mesh client is not initialized.")
                    c.setPriorityDevice(deviceId = targetDevice, category = category, enabled = true)
                }
                ToolExecutionOutput(
                    ok,
                    msg,
                    JSONObject().put("priority_devices", MeshCrypto.priorityDevicesToJson(settingsProvider().priorityDevices))
                )
            }

            "clear" -> {
                val (ok, msg) = if (setPriorityOverride != null) {
                    setPriorityOverride.invoke(targetDevice, category, false)
                } else {
                    val c = client ?: return ToolExecutionOutput(false, "Mesh client is not initialized.")
                    c.setPriorityDevice(deviceId = targetDevice, category = category, enabled = false)
                }
                ToolExecutionOutput(
                    ok,
                    msg,
                    JSONObject().put("priority_devices", MeshCrypto.priorityDevicesToJson(settingsProvider().priorityDevices))
                )
            }

            else -> ToolExecutionOutput(false, "Unsupported action '$action'. Expected 'set', 'clear', or 'status'.")
        }
    }
}
