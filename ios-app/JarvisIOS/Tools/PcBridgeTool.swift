import Foundation

/// Full two-way Windows PC control tool (dynamically hidden when running iOS/iPadOS standalone).
struct PcBridgeActionTool: JarvisTool {
    let spec = ToolSpec(
        name: "pc_bridge_action",
        description: "Controls the user's linked Windows PC over Wi-Fi/Tailscale: open URLs, pull active PC browser URL, launch apps, manage windows, check CPU/GPU telemetry, inspect ALL PC monitors with Vision, list or look through ALL PC cameras, copy/pull clipboard, lock PC, cancel active PC tasks, adjust brightness/volume/media, or run full natural-language PC directives (sensitive PC confirmations prompt on this device).",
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
            ToolParamSpec("value", "string", "URL, app name, Vision question, directive text, clipboard text, brightness %, or notification message."),
            ToolParamSpec("camera", "string", "Optional PC camera selector ('0', '1', name substring, or 'all')."),
            ToolParamSpec("title", "string", "Optional window title or notification title."),
            ToolParamSpec("command", "string", "Optional window_control action (focus, minimize, maximize, snap_left, snap_right, close).")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let base = ctx.pcBaseUrlProvider().trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        let tok = ctx.keychain.getSecret(.pcBridgeToken)
        guard !base.isEmpty, !tok.isEmpty, let url = URL(string: "\(base)/action") else {
            return .fail("No Windows PC is linked. Scan the QR code in Settings -> Ecosystem to pair.")
        }
        guard let action = (args["action"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(), !action.isEmpty else {
            return .fail("Missing 'action'.")
        }

        var payload: [String: Any] = ["action": action]
        for k in ["value", "camera", "title", "command"] {
            if let v = args[k] as? String, !v.isEmpty { payload[k] = v }
        }

        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.timeoutInterval = 55
        req.setValue("Bearer \(tok)", forHTTPHeaderField: "Authorization")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONSerialization.data(withJSONObject: payload)

        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 500
            let parsed = (try? JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
            let ok = (200...299).contains(code) && ((parsed["ok"] as? Bool) ?? true)
            let msg = (parsed["message"] as? String) ?? (parsed["detail"] as? String) ?? "PC HTTP \(code)"
            return ok ? .ok(msg) : .fail("Windows PC error: \(msg)")
        } catch {
            return .fail("Could not reach Windows PC at \(base): \(error.localizedDescription)")
        }
    }
}
