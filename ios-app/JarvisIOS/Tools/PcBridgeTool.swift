import Foundation

/// Lists Self (`[THIS DEVICE]`) and all registered J.A.R.V.I.S. mesh devices with live online status, type, platform, battery, and capabilities.
struct MeshListDevicesTool: JarvisTool {
    let spec = ToolSpec(
        name: "mesh_list_devices",
        description: "Lists this Apple device ([THIS DEVICE]) and all registered devices in the J.A.R.V.I.S. mesh, including custom name, device type, platform, online/offline state, battery, and capabilities.",
        riskLevel: .safe,
        params: []
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let s = ctx.settingsProvider()
        let selfId = s.deviceId
        let onlineIds = ctx.onlineDeviceIdsProvider()
        var devices = ctx.store.listMeshDevices(includeRevoked: false)
        if !selfId.isEmpty && !devices.contains(where: { $0.deviceId == selfId }) {
            devices.insert(
                MeshDeviceRecord(
                    deviceId: selfId,
                    displayName: s.deviceName.isEmpty ? "Apple Device" : s.deviceName,
                    deviceType: s.deviceType,
                    platform: s.deviceType == .tablet ? "ipados" : "ios",
                    capabilities: MeshCapabilities.appleDefault,
                    online: true
                ),
                at: 0
            )
        }
        guard !devices.isEmpty else {
            return .ok("Only this standalone Apple device is registered.")
        }
        let sorted = devices.sorted { a, b in
            if (a.deviceId == selfId) != (b.deviceId == selfId) { return a.deviceId == selfId }
            let aOn = onlineIds.contains(a.deviceId) || a.online
            let bOn = onlineIds.contains(b.deviceId) || b.online
            if aOn != bOn { return aOn && !bOn }
            return a.displayName.localizedCaseInsensitiveCompare(b.displayName) == .orderedAscending
        }
        let priorityMap = JarvisSettings.normalizePriorityDevices(s.priorityDevices)
        let lines = sorted.map { dev -> String in
            let isSelf = dev.deviceId == selfId
            let prefix = isSelf ? "[THIS DEVICE] " : ""
            let isPriority = priorityMap[dev.deviceType.rawValue] == dev.deviceId
            let priorityTag = isPriority ? "[PRIORITY \(dev.deviceType.rawValue.uppercased())] " : ""
            let isOnline = isSelf || onlineIds.contains(dev.deviceId) || dev.online
            let status = isOnline ? "ONLINE" : "OFFLINE"
            let batt = dev.batteryPct >= 0 ? " | battery=\(dev.batteryPct)%\(dev.charging ? " charging" : "")" : ""
            let caps = dev.capabilities.isEmpty ? "standard" : dev.capabilities.joined(separator: ", ")
            return "- \(prefix)\(priorityTag)\(dev.displayName) (id=\(dev.deviceId), type=\(dev.deviceType.rawValue), platform=\(dev.platform)) — \(status)\(batt) | capabilities=[\(caps)]"
        }
        return .ok("J.A.R.V.I.S. Mesh Devices (\(sorted.count)):\n" + lines.joined(separator: "\n"))
    }
}

/// Unified N-Device Mesh action router: resolves `target_device` by `device_id`, `display_name`,
/// `device_type` (desktop, laptop, phone, tablet, tv_hub), `"self"`, `"others"`, or `"all"`.
/// Runs locally when targeting Self, or relays cleanly through the mesh!
struct MeshDeviceActionTool: JarvisTool {
    let spec = ToolSpec(
        name: "mesh_device_action",
        description: "Executes an action on any specific device in the J.A.R.V.I.S. mesh by name, device_id, device_type (desktop, laptop, phone, tablet, tv_hub), 'self', 'others', or 'all'. Runs locally if targeting this device, otherwise relays over Wi-Fi/Tailscale mesh. IMPORTANT: For ANY multi-step, screen-control, clicking, typing, searching, messaging, or complicated task on another device, ALWAYS delegate the ENTIRE complete goal in ONE single call using action='run_directive' with the full instructions in 'value' so the target device's own Gemini 4 visual pilot executes every step autonomously.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("target_device", "string", "Target device ID, display name (or substring), device type (desktop, laptop, phone, tablet, tv_hub), 'self', 'others', or 'all'.", required: true),
            ToolParamSpec(
                "action", "string", "Action to execute on the target device.", required: true,
                enumValues: [
                    "status", "telemetry", "open_url", "get_active_url", "launch_app", "window_control",
                    "analyze_screen", "list_cameras", "look_with_camera", "camera_peek", "run_directive",
                    "set_clipboard", "get_clipboard", "navigate_to", "ring_locator", "ping_device",
                    "intercom", "media_pause", "media_handoff", "beam_image", "beam_screenshot",
                    "cancel_pc", "lock_pc", "brightness", "media_play_pause", "media_next", "media_prev",
                    "volume_mute", "volume_up", "volume_down", "notify",
                    "list_tools", "invoke_tool", "confirm_action"
                ]
            ),
            ToolParamSpec("value", "string", "URL, app name, Vision question, COMPLETE multi-step natural-language directive for run_directive (include every detail/step in one call), clipboard text, brightness %, or notification message."),
            ToolParamSpec("camera", "string", "Optional camera selector ('0', '1', name substring, or 'all')."),
            ToolParamSpec("title", "string", "Optional window title or notification title."),
            ToolParamSpec("command", "string", "Optional window_control command (focus, minimize, maximize, snap_left, snap_right, close)."),
            ToolParamSpec("lens", "string", "Optional mobile camera lens ('back' or 'front')."),
            ToolParamSpec("destination", "string", "Optional navigation destination."),
            ToolParamSpec("travel_mode", "string", "Optional navigation travel mode (driving, walking, transit)."),
            ToolParamSpec("monitor", "string", "Optional monitor index or selector for screen capture."),
            ToolParamSpec("path", "string", "Optional file path for file actions.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        guard let target = (args["target_device"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !target.isEmpty else {
            return .fail("Missing 'target_device'.")
        }
        guard let action = (args["action"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(), !action.isEmpty else {
            return .fail("Missing 'action'.")
        }

        if action == "beam_image" || action == "beam_screenshot" {
            let fname = ((args["title"] as? String) ?? (args["path"] as? String) ?? "jarvis_drop.jpg")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            let (ok, msg) = await ctx.beamImageHandler(target, fname.isEmpty ? "jarvis_drop.jpg" : fname)
            return ok ? .ok(msg) : .fail(msg)
        }
        if action == "intercom" {
            let message = ((args["value"] as? String) ?? (args["title"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let (ok, msg) = await ctx.intercomHandler(target, message)
            return ok ? .ok(msg) : .fail(msg)
        }

        var payload: [String: Any] = [:]
        for k in ["value", "camera", "title", "command", "lens", "destination", "travel_mode", "monitor", "path"] {
            if let v = args[k] as? String, !v.isEmpty {
                payload[k] = v
            }
        }
        // Map friendly aliases expected by cross-platform relay handlers
        if let val = payload["value"] as? String {
            if action == "open_url" && payload["url"] == nil { payload["url"] = val }
            if action == "run_directive" && payload["directive"] == nil { payload["directive"] = val }
            if action == "set_clipboard" && payload["text"] == nil { payload["text"] = val }
            if action == "navigate_to" && payload["destination"] == nil { payload["destination"] = val }
        }
        if action == "run_directive" || action == "invoke_tool" {
            payload["live_caller"] = ctx.isLiveVoice
        }

        let (ok, msg) = await ctx.meshRelayHandler(target, action, payload)
        return ok ? .ok(msg) : .fail(msg)
    }
}

/// Directly invokes ANY single native tool on a remote J.A.R.V.I.S. mesh device with exact JSON arguments (v5.3.0).
struct MeshRemoteTool: JarvisTool {
    let spec = ToolSpec(
        name: "mesh_remote_tool",
        description: "Directly invokes ANY single native tool on another J.A.R.V.I.S. mesh device with exact JSON arguments (1:1 cross-device parity without an extra LLM hop). Use mesh_list_remote_tools if unsure of the exact tool name or arguments.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("target_device", "string", "Target device ID, display name (or substring), or device type (desktop, laptop, phone, tablet, tv_hub).", required: true),
            ToolParamSpec("tool_name", "string", "Exact native tool name on the target device (e.g. get_calendar_events, whatsapp_send_message, run_powershell, analyze_screen).", required: true),
            ToolParamSpec("arguments_json", "string", "Optional JSON object string of arguments for the remote tool, e.g. '{\"query\":\"standup\"}'."),
            ToolParamSpec("return_preview", "boolean", "Optional flag requesting a compact preview when supported (default false).")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        guard let target = (args["target_device"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !target.isEmpty else {
            return .fail("Missing 'target_device'.")
        }
        guard let toolName = (args["tool_name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !toolName.isEmpty else {
            return .fail("Missing 'tool_name'.")
        }

        var parsedArgs: [String: Any] = [:]
        if let directDict = args["arguments"] as? [String: Any] {
            parsedArgs = directDict
        } else if let rawJson = (args["arguments_json"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !rawJson.isEmpty {
            guard let data = rawJson.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                return .fail("Invalid 'arguments_json': expected a valid JSON object string.")
            }
            parsedArgs = obj
        }

        let returnPreview: Bool
        if let b = args["return_preview"] as? Bool {
            returnPreview = b
        } else if let n = args["return_preview"] as? NSNumber {
            returnPreview = n.intValue != 0
        } else {
            returnPreview = false
        }

        var payload: [String: Any] = [
            "tool_name": toolName,
            "arguments": parsedArgs,
            "live_caller": ctx.isLiveVoice,
            "return_preview": returnPreview
        ]
        if let rawJson = (args["arguments_json"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !rawJson.isEmpty {
            payload["arguments_json"] = rawJson
        }

        let (ok, msg) = await ctx.meshRelayHandler(target, "invoke_tool", payload)
        return ok ? .ok(msg) : .fail(msg)
    }
}

/// Lists all registered native tools on a remote J.A.R.V.I.S. mesh device (v5.3.0).
struct MeshListRemoteToolsTool: JarvisTool {
    let spec = ToolSpec(
        name: "mesh_list_remote_tools",
        description: "Lists the native tools (names, risk levels, parameters, and descriptions) registered on another J.A.R.V.I.S. mesh device, optionally filtered by keyword.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("target_device", "string", "Target device ID, display name (or substring), or device type (desktop, laptop, phone, tablet, tv_hub).", required: true),
            ToolParamSpec("filter", "string", "Optional keyword filter to narrow down remote tools (e.g. 'calendar', 'whatsapp', 'window', 'camera').")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        guard let target = (args["target_device"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !target.isEmpty else {
            return .fail("Missing 'target_device'.")
        }
        var payload: [String: Any] = [:]
        if let filter = (args["filter"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !filter.isEmpty {
            payload["filter"] = filter
        }
        let (ok, msg) = await ctx.meshRelayHandler(target, "list_tools", payload)
        return ok ? .ok(msg) : .fail(msg)
    }
}

/// Starts, stops, or checks Remote Control Mode locking this Apple device onto a target mesh peer (v5.3.0).
struct MeshRemoteSessionTool: JarvisTool {
    let spec = ToolSpec(
        name: "mesh_remote_session",
        description: "Activates, deactivates, or checks Remote Control Mode so all subsequent voice and text turns on this Apple device control a chosen remote mesh device directly (with live progress updates and 10-minute idle auto-return).",
        riskLevel: .safe,
        params: [
            ToolParamSpec("action", "string", "Remote control session action.", required: true, enumValues: ["start", "stop", "status"]),
            ToolParamSpec("target_device", "string", "Target mesh device ID, display name, or device type (required when action='start').")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        guard let action = (args["action"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
              ["start", "stop", "status"].contains(action) else {
            return .fail("Invalid 'action': expected 'start', 'stop', or 'status'.")
        }
        let targetRaw = (args["target_device"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let target = (targetRaw?.isEmpty == false) ? targetRaw : nil
        if action == "start" && target == nil {
            return .fail("Missing 'target_device' to start remote control mode.")
        }
        let (ok, msg) = await ctx.remoteSessionHandler(action, target)
        return ok ? .ok(msg) : .fail(msg)
    }
}

/// Renames or changes the `device_type` of ANY device in the mesh (including `"self"`) and syncs via CRDT.
struct MeshRenameDeviceTool: JarvisTool {
    let spec = ToolSpec(
        name: "mesh_rename_device",
        description: "Renames or updates the device_type of any device in the J.A.R.V.I.S. mesh (including 'self') and syncs across all devices automatically.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("target_device", "string", "Target device ('self', device_id, current display name, or device_type).", required: true),
            ToolParamSpec("new_name", "string", "New display name for the device."),
            ToolParamSpec("new_type", "string", "New device type.", enumValues: ["desktop", "laptop", "phone", "tablet", "tv_hub", "other"])
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        guard let target = (args["target_device"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !target.isEmpty else {
            return .fail("Missing 'target_device'.")
        }
        let newName = (args["new_name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let newTypeRaw = (args["new_type"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let newType = (newTypeRaw?.isEmpty == false) ? DeviceType.fromWire(newTypeRaw!) : nil
        let (ok, msg) = await ctx.meshRenameHandler(target, (newName?.isEmpty == false) ? newName : nil, newType)
        return ok ? .ok(msg) : .fail(msg)
    }
}

/// Sets, clears, or checks the Priority Device per category (phone, desktop, laptop, tablet, tv_hub) across the J.A.R.V.I.S. mesh (v6.9.0).
struct MeshSetPriorityDeviceTool: JarvisTool {
    let spec = ToolSpec(
        name: "mesh_set_priority_device",
        description: "Sets, clears, or checks the Priority Device for a device category (phone, desktop, laptop, tablet, tv_hub, other) in the J.A.R.V.I.S. mesh and syncs atomically across all linked devices. Category commands like 'my phone' or 'my PC' always target the designated priority device first.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "action",
                "string",
                "Priority action: 'set' (designate target_device as priority), 'clear' (remove priority for a category or device), or 'status' (list current priority devices).",
                required: true,
                enumValues: ["set", "clear", "status"]
            ),
            ToolParamSpec("target_device", "string", "Target device name, device_id, 'self', or category (required for action='set'; optional for action='clear')."),
            ToolParamSpec(
                "category",
                "string",
                "Optional device category override (defaults to the matched device's device_type).",
                enumValues: ["desktop", "laptop", "phone", "tablet", "tv_hub", "other"]
            )
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        guard let action = (args["action"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
              ["set", "clear", "status"].contains(action) else {
            return .fail("Invalid 'action': expected 'set', 'clear', or 'status'.")
        }
        let targetRaw = (args["target_device"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let target = (targetRaw?.isEmpty == false) ? targetRaw : nil
        if action == "set" && target == nil {
            return .fail("Missing 'target_device' to set as priority device.")
        }
        let catRaw = (args["category"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let category = (catRaw?.isEmpty == false) ? DeviceType.fromWire(catRaw!) : nil
        let (ok, msg) = await ctx.meshPriorityHandler(action, target, category)
        return ok ? .ok(msg) : .fail(msg)
    }
}

/// Broadcasts or targets a spoken Intercom announcement across J.A.R.V.I.S. mesh devices.
struct MeshIntercomAnnounceTool: JarvisTool {
    let spec = ToolSpec(
        name: "mesh_intercom_announce",
        description: "Broadcasts a spoken Intercom voice announcement (with Stark chime & banner) to one or all J.A.R.V.I.S. mesh devices.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("target_device", "string", "Target device name, device_id, device_type, 'others', or 'all'.", required: true),
            ToolParamSpec("message", "string", "Message to announce aloud on the target device(s).", required: true)
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        guard let target = (args["target_device"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !target.isEmpty else {
            return .fail("Missing 'target_device'.")
        }
        guard let message = (args["message"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !message.isEmpty else {
            return .fail("Missing 'message'.")
        }
        let (ok, msg) = await ctx.intercomHandler(target, message)
        return ok ? .ok(msg) : .fail(msg)
    }
}

/// Hands off an active video, webpage, or media URL to another mesh device and optionally pauses local playback.
struct MeshHandoffMediaTool: JarvisTool {
    let spec = ToolSpec(
        name: "mesh_handoff_media",
        description: "Hands off a media/YouTube/web URL (or current clipboard/PC browser tab) to another mesh device and optionally pauses playback on this device.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("target_device", "string", "Target device name, device_id, or device_type (desktop, laptop, phone, tablet, tv_hub).", required: true),
            ToolParamSpec("url", "string", "Optional URL to hand off (auto-uses clipboard or active PC browser tab if omitted)."),
            ToolParamSpec("pause_local", "boolean", "Whether to pause active audio on this device first (default true).")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        guard let target = (args["target_device"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !target.isEmpty else {
            return .fail("Missing 'target_device'.")
        }
        let url = (args["url"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let pauseLocal = (args["pause_local"] as? Bool) ?? true
        let (ok, msg) = await ctx.mediaHandoffHandler(target, (url?.isEmpty == false) ? url : nil, pauseLocal)
        return ok ? .ok(msg) : .fail(msg)
    }
}

/// Backward-compatible Windows PC bridge alias routing through the Unified N-Device Mesh
/// (falling back to direct HTTP `/action` if paired to a legacy v1 host).
struct PcBridgeActionTool: JarvisTool {
    let spec = ToolSpec(
        name: "pc_bridge_action",
        description: "Backward-compatible alias that controls a linked Windows PC over the J.A.R.V.I.S. mesh: open URLs, pull active PC browser URL, launch apps, manage windows, check CPU/GPU telemetry, inspect ALL PC monitors with Vision, list or look through ALL PC cameras, copy/pull clipboard, lock PC, cancel active PC tasks, adjust brightness/volume/media, or run full natural-language PC directives.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "action", "string", "Action to execute on the Windows PC.", required: true,
                enumValues: [
                    "status", "telemetry", "open_url", "get_active_url", "launch_app", "window_control",
                    "analyze_screen", "list_cameras", "look_with_camera", "run_directive",
                    "set_clipboard", "get_clipboard", "cancel_pc", "lock_pc",
                    "brightness", "media_play_pause", "media_next", "media_prev",
                    "volume_mute", "volume_up", "volume_down", "notify"
                ]
            ),
            ToolParamSpec("value", "string", "URL, app name, Vision question, COMPLETE multi-step natural-language directive for run_directive (include every detail/step in one call), clipboard text, brightness %, or notification message."),
            ToolParamSpec("camera", "string", "Optional PC camera selector ('0', '1', name substring, or 'all')."),
            ToolParamSpec("title", "string", "Optional window title or notification title."),
            ToolParamSpec("command", "string", "Optional window_control action (focus, minimize, maximize, snap_left, snap_right, close).")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        guard let action = (args["action"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(), !action.isEmpty else {
            return .fail("Missing 'action'.")
        }

        if action == "beam_image" || action == "beam_screenshot" {
            let fname = ((args["title"] as? String) ?? (args["path"] as? String) ?? "jarvis_drop.jpg")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            let (ok, msg) = await ctx.beamImageHandler("pc", fname.isEmpty ? "jarvis_drop.jpg" : fname)
            return ok ? .ok(msg) : .fail(msg)
        }
        if action == "intercom" {
            let message = ((args["value"] as? String) ?? (args["title"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let (ok, msg) = await ctx.intercomHandler("pc", message)
            return ok ? .ok(msg) : .fail(msg)
        }

        var payload: [String: Any] = [:]
        for k in ["value", "camera", "title", "command"] {
            if let v = args[k] as? String, !v.isEmpty { payload[k] = v }
        }
        if let val = payload["value"] as? String {
            if action == "open_url" && payload["url"] == nil { payload["url"] = val }
            if action == "run_directive" && payload["directive"] == nil { payload["directive"] = val }
            if action == "set_clipboard" && payload["text"] == nil { payload["text"] = val }
        }
        if action == "run_directive" {
            payload["live_caller"] = ctx.isLiveVoice
        }
        let (ok, msg) = await ctx.meshRelayHandler("pc", action, payload)
        if ok || action == "run_directive" {
            return ok ? .ok(msg) : .fail(msg)
        }

        // Direct fallback for legacy single-PC setup without a registered device record
        let base = ctx.pcBaseUrlProvider().trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        let tok = ctx.keychain.getSecret(.pcBridgeToken)
        guard !base.isEmpty, !tok.isEmpty, let url = URL(string: "\(base)/action") else {
            return .fail(msg.isEmpty ? "No Windows PC is linked. Scan a Mesh QR code in Settings -> Mesh Devices." : msg)
        }

        var httpPayload = payload
        httpPayload["action"] = action
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.timeoutInterval = 55
        req.setValue("Bearer \(tok)", forHTTPHeaderField: "Authorization")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONSerialization.data(withJSONObject: httpPayload)

        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 500
            let parsed = (try? JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
            let reqOk = (200...299).contains(code) && ((parsed["ok"] as? Bool) ?? true)
            let reqMsg = (parsed["message"] as? String) ?? (parsed["detail"] as? String) ?? "PC HTTP \(code)"
            return reqOk ? .ok(reqMsg) : .fail("Windows PC error: \(reqMsg)")
        } catch {
            return .fail("Could not reach Windows PC at \(base): \(error.localizedDescription)")
        }
    }
}
