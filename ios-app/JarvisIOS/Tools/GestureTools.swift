import CoreGraphics
import Foundation

/// Pure-Swift cross-device gesture translation mapper (`v6.8.0`) converting unified `perform_gesture`
/// arguments into the exact native movement & gesture tools on paired Android, Windows, or Apple mesh peers.
enum GestureRelayMapper {
    static let supportedGestures: [String] = [
        "tap",
        "double_tap",
        "triple_tap",
        "long_press",
        "drag",
        "long_press_drag",
        "swipe",
        "fling",
        "scroll",
        "pinch_out",
        "pinch_in",
        "rotate",
        "multi_finger_swipe",
        "edge_swipe",
        "path",
        "reset_view"
    ]

    /// Auto-normalizes either `0...1` or `0...1000` coordinates into clamped `0.0...1.0`.
    static func normalize01(_ raw: Double) -> Double {
        guard raw.isFinite else { return 0.5 }
        let unit = abs(raw) > 1.0 ? (raw / 1000.0) : raw
        return max(0.0, min(1.0, unit))
    }

    /// Auto-normalizes either `0...1` or `0...1000` coordinates into clamped `0.0...1000.0`.
    static func normalize1000(_ raw: Double) -> Double {
        normalize01(raw) * 1000.0
    }

    static func firstInt(in dict: [String: Any], keys: [String]) -> Int? {
        for key in keys {
            guard let raw = dict[key] else { continue }
            if let i = raw as? Int { return i }
            if let i64 = raw as? Int64 { return Int(i64) }
            if let d = raw as? Double, d.isFinite { return Int(d.rounded()) }
            if let n = raw as? NSNumber { return n.intValue }
            if let s = raw as? String {
                let trimmed = s.trimmingCharacters(in: .whitespacesAndNewlines)
                if let parsed = Int(trimmed) { return parsed }
                if let parsedD = Double(trimmed), parsedD.isFinite { return Int(parsedD.rounded()) }
            }
        }
        return nil
    }

    /// Parses optional `scale` (`"small"`, `"medium"`, `"large"`, or numeric value) into a positive multiplier.
    static func resolveScaleFactor(from args: [String: Any]) -> Double? {
        if let num = ImageCanvasEngine.firstDouble(in: args, keys: ["scale", "scale_factor"]), num.isFinite, num > 0.0 {
            return num
        }
        let raw = ImageCanvasEngine.firstString(in: args, keys: ["scale", "scale_factor"]).lowercased()
        guard !raw.isEmpty else { return nil }
        switch raw {
        case "small", "slight", "subtle", "tiny":
            return 1.25
        case "medium", "normal", "default":
            return 1.6
        case "large", "big", "strong", "far":
            return 2.25
        default:
            if let parsed = Double(raw), parsed.isFinite, parsed > 0.0 {
                return parsed
            }
            return nil
        }
    }

    static func resolveScrollNotches(from args: [String: Any]) -> Int {
        if let explicit = firstInt(in: args, keys: ["amount", "notches"]) {
            return max(1, min(25, explicit))
        }
        let rawScale = ImageCanvasEngine.firstString(in: args, keys: ["scale"]).lowercased()
        switch rawScale {
        case "small", "slight", "subtle":
            return 3
        case "large", "big", "strong", "far":
            return 10
        case "medium", "normal":
            return 5
        default:
            if let num = ImageCanvasEngine.firstDouble(in: args, keys: ["scale"]), num.isFinite, num > 0.0 {
                return max(1, min(25, Int((num * 5.0).rounded())))
            }
            return 5
        }
    }

    /// Resolves the peer platform (`"android"`, `"windows"`, `"ios"`, `"ipados"`) for a `target_device` query
    /// using the mesh device registry with clean fallback heuristics.
    static func resolvePeerPlatform(
        target: String,
        devices: [MeshDeviceRecord],
        selfDeviceId: String = "",
        onlineDeviceIds: Set<String> = []
    ) -> String {
        let q = target.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let activePeers = devices.filter { !$0.revoked && $0.deviceId != selfDeviceId }

        if !q.isEmpty {
            if let exactId = activePeers.first(where: { $0.deviceId.lowercased() == q }) {
                return exactId.platform.lowercased()
            }
            if let exactName = activePeers.first(where: { $0.displayName.lowercased() == q }) {
                return exactName.platform.lowercased()
            }

            let candidates: [MeshDeviceRecord]
            switch q {
            case "pc", "windows", "windows pc", "computer":
                candidates = activePeers.filter {
                    $0.platform.lowercased() == "windows" || $0.deviceType == .desktop || $0.deviceType == .laptop
                }
            case "desktop", "desktop pc":
                candidates = activePeers.filter { $0.deviceType == .desktop }
            case "laptop", "notebook":
                candidates = activePeers.filter { $0.deviceType == .laptop }
            case "android":
                candidates = activePeers.filter { $0.platform.lowercased() == "android" }
            case "phone", "mobile", "smartphone":
                candidates = activePeers.filter { $0.deviceType == .phone || $0.platform.lowercased() == "android" }
            case "tablet", "ipad":
                candidates = activePeers.filter { $0.deviceType == .tablet || $0.platform.lowercased() == "ipados" }
            case "tv", "tv_hub", "tv hub":
                candidates = activePeers.filter { $0.deviceType == .tvHub }
            default:
                candidates = activePeers.filter { $0.displayName.lowercased().contains(q) }
            }

            if !candidates.isEmpty {
                let sorted = candidates.sorted { a, b in
                    let aOnline = onlineDeviceIds.contains(a.deviceId) || a.online
                    let bOnline = onlineDeviceIds.contains(b.deviceId) || b.online
                    if aOnline != bOnline { return aOnline && !bOnline }
                    return a.displayName.localizedCaseInsensitiveCompare(b.displayName) == .orderedAscending
                }
                return sorted[0].platform.lowercased()
            }
        }

        // Heuristic fallback when peer metadata has not synced yet
        if q.contains("win") || q == "pc" || q.contains("desktop") || q.contains("laptop") || q.contains("computer") {
            return "windows"
        }
        if q.contains("android") || q.contains("phone") || q.contains("mobile") || q.contains("pixel") || q.contains("galaxy") {
            return "android"
        }
        if q.contains("ipad") {
            return "ipados"
        }
        if q.contains("iphone") || q.contains("ios") {
            return "ios"
        }
        if activePeers.count == 1 {
            return activePeers[0].platform.lowercased()
        }
        if let firstOnline = activePeers.first(where: { onlineDeviceIds.contains($0.deviceId) || $0.online }) {
            return firstOnline.platform.lowercased()
        }
        return "android"
    }

    /// Maps unified `perform_gesture` arguments to the exact native tool name & parameter dictionary
    /// expected by an Android (`"android"`), Windows (`"windows"`), or Apple (`"ios"`/`"ipados"`) peer.
    static func mapForPeerPlatform(
        platform: String,
        args: [String: Any]
    ) -> (toolName: String, arguments: [String: Any]) {
        let plat = platform.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let rawGesture = ImageCanvasEngine.firstString(in: args, keys: ["gesture"])
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
        let gesture = rawGesture.isEmpty ? "tap" : rawGesture

        let target = ImageCanvasEngine.firstString(in: args, keys: ["target"])
        let fromTarget = ImageCanvasEngine.firstString(in: args, keys: ["from_target"])
        let toTarget = ImageCanvasEngine.firstString(in: args, keys: ["to_target"])
        let xNormRaw = ImageCanvasEngine.firstDouble(in: args, keys: ["x_norm", "x"])
        let yNormRaw = ImageCanvasEngine.firstDouble(in: args, keys: ["y_norm", "y"])
        let startXRaw = ImageCanvasEngine.firstDouble(in: args, keys: ["start_x"])
        let startYRaw = ImageCanvasEngine.firstDouble(in: args, keys: ["start_y"])
        let endXRaw = ImageCanvasEngine.firstDouble(in: args, keys: ["end_x"])
        let endYRaw = ImageCanvasEngine.firstDouble(in: args, keys: ["end_y"])
        let direction = ImageCanvasEngine.firstString(in: args, keys: ["direction"]).lowercased()
        let edge = ImageCanvasEngine.firstString(in: args, keys: ["edge"]).lowercased()
        let scaleStr = ImageCanvasEngine.firstString(in: args, keys: ["scale"])
        let scaleNum = ImageCanvasEngine.firstDouble(in: args, keys: ["scale"])
        let degrees = ImageCanvasEngine.firstDouble(in: args, keys: ["degrees"])
        let fingers = firstInt(in: args, keys: ["fingers"])
        let durationMs = firstInt(in: args, keys: ["duration_ms"])
        let holdBeforeDragMs = firstInt(in: args, keys: ["hold_before_drag_ms"])
        let pathPointsJson = ImageCanvasEngine.firstString(in: args, keys: ["path_points_json"])
        let monitorRaw = ImageCanvasEngine.firstString(in: args, keys: ["monitor"])

        if plat == "android" {
            return mapForAndroid(
                gesture: gesture,
                target: target,
                fromTarget: fromTarget,
                toTarget: toTarget,
                xNormRaw: xNormRaw,
                yNormRaw: yNormRaw,
                startXRaw: startXRaw,
                startYRaw: startYRaw,
                endXRaw: endXRaw,
                endYRaw: endYRaw,
                direction: direction,
                edge: edge,
                scaleStr: scaleStr,
                scaleNum: scaleNum,
                degrees: degrees,
                fingers: fingers,
                durationMs: durationMs,
                holdBeforeDragMs: holdBeforeDragMs,
                pathPointsJson: pathPointsJson
            )
        }

        if plat == "windows" {
            return mapForWindows(
                gesture: gesture,
                args: args,
                target: target,
                fromTarget: fromTarget,
                toTarget: toTarget,
                xNormRaw: xNormRaw,
                yNormRaw: yNormRaw,
                startXRaw: startXRaw,
                startYRaw: startYRaw,
                endXRaw: endXRaw,
                endYRaw: endYRaw,
                direction: direction,
                edge: edge,
                scaleStr: scaleStr,
                scaleNum: scaleNum,
                degrees: degrees,
                fingers: fingers,
                durationMs: durationMs,
                holdBeforeDragMs: holdBeforeDragMs,
                pathPointsJson: pathPointsJson,
                monitorRaw: monitorRaw
            )
        }

        // Apple peer (`ios` / `ipados`) or other peer implementing `perform_gesture`
        var forwarded = args
        forwarded.removeValue(forKey: "target_device")
        forwarded.removeValue(forKey: "device")
        let surf = ImageCanvasEngine.firstString(in: args, keys: ["surface"]).lowercased()
        if surf.isEmpty || surf == "remote" {
            forwarded["surface"] = "auto"
        }
        forwarded["gesture"] = gesture
        return ("perform_gesture", forwarded)
    }

    private static func mapForAndroid(
        gesture: String,
        target: String,
        fromTarget: String,
        toTarget: String,
        xNormRaw: Double?,
        yNormRaw: Double?,
        startXRaw: Double?,
        startYRaw: Double?,
        endXRaw: Double?,
        endYRaw: Double?,
        direction: String,
        edge: String,
        scaleStr: String,
        scaleNum: Double?,
        degrees: Double?,
        fingers: Int?,
        durationMs: Int?,
        holdBeforeDragMs: Int?,
        pathPointsJson: String
    ) -> (toolName: String, arguments: [String: Any]) {
        switch gesture {
        case "drag", "long_press_drag":
            var out: [String: Any] = [:]
            if !fromTarget.isEmpty { out["from_target"] = fromTarget }
            if !toTarget.isEmpty { out["to_target"] = toTarget }
            if let sx = startXRaw ?? xNormRaw { out["start_x"] = normalize01(sx) }
            if let sy = startYRaw ?? yNormRaw { out["start_y"] = normalize01(sy) }
            if let ex = endXRaw { out["end_x"] = normalize01(ex) }
            if let ey = endYRaw { out["end_y"] = normalize01(ey) }
            if !direction.isEmpty { out["direction"] = direction }
            if !scaleStr.isEmpty {
                out["distance"] = scaleStr
            } else if let sn = scaleNum {
                out["distance"] = String(sn)
            }
            if let dur = durationMs { out["duration_ms"] = dur }
            if gesture == "long_press_drag" {
                out["hold_before_drag_ms"] = holdBeforeDragMs ?? 600
            } else if let hold = holdBeforeDragMs {
                out["hold_before_drag_ms"] = hold
            }
            return ("drag_and_drop", out)

        case "scroll":
            let dir = ["up", "down", "left", "right"].contains(direction) ? direction : "down"
            var out: [String: Any] = ["direction": dir]
            if !scaleStr.isEmpty { out["distance"] = scaleStr }
            if let x = xNormRaw { out["x_norm"] = normalize01(x) }
            if let y = yNormRaw { out["y_norm"] = normalize01(y) }
            return ("scroll_screen", out)

        case "swipe":
            if startXRaw != nil || endXRaw != nil || startYRaw != nil || endYRaw != nil {
                var out: [String: Any] = [:]
                if let sx = startXRaw ?? xNormRaw { out["start_x"] = normalize01(sx) }
                if let sy = startYRaw ?? yNormRaw { out["start_y"] = normalize01(sy) }
                if let ex = endXRaw { out["end_x"] = normalize01(ex) }
                if let ey = endYRaw { out["end_y"] = normalize01(ey) }
                if !direction.isEmpty { out["direction"] = direction }
                if !scaleStr.isEmpty { out["distance"] = scaleStr }
                out["duration_ms"] = durationMs ?? 240
                return ("drag_and_drop", out)
            }
            let dir = ["up", "down", "left", "right"].contains(direction) ? direction : "down"
            return ("scroll_screen", ["direction": dir])

        case "tap", "triple_tap":
            let clicks = gesture == "triple_tap" ? 3 : 1
            if !target.isEmpty {
                var out: [String: Any] = ["target": target]
                if clicks > 1 { out["clicks"] = clicks }
                return ("locate_and_tap", out)
            }
            var out: [String: Any] = [
                "x_norm": normalize01(xNormRaw ?? 0.5),
                "y_norm": normalize01(yNormRaw ?? 0.5),
                "long_press": false
            ]
            if clicks > 1 { out["clicks"] = clicks }
            return ("tap_coordinates", out)

        case "pinch_out", "pinch_in", "rotate", "double_tap",
             "multi_finger_swipe", "edge_swipe", "fling", "path", "long_press", "reset_view":
            var out: [String: Any] = [:]
            if gesture == "long_press" {
                out["gesture"] = "hold"
                out["duration_ms"] = durationMs ?? 700
            } else if gesture == "reset_view" {
                out["gesture"] = "pinch_in"
                out["scale"] = "large"
            } else {
                out["gesture"] = gesture
            }
            if !target.isEmpty { out["target"] = target }
            if let x = xNormRaw { out["x_norm"] = normalize01(x) }
            if let y = yNormRaw { out["y_norm"] = normalize01(y) }
            if let sx = startXRaw { out["start_x"] = normalize01(sx) }
            if let sy = startYRaw { out["start_y"] = normalize01(sy) }
            if let ex = endXRaw { out["end_x"] = normalize01(ex) }
            if let ey = endYRaw { out["end_y"] = normalize01(ey) }
            if !direction.isEmpty { out["direction"] = direction }
            if !edge.isEmpty { out["edge"] = edge }
            if !scaleStr.isEmpty {
                out["scale"] = scaleStr
            } else if let sn = scaleNum {
                out["scale"] = sn
            }
            if let deg = degrees { out["degrees"] = deg }
            if let f = fingers {
                out["fingers"] = f
            } else if gesture == "multi_finger_swipe" {
                out["fingers"] = 2
            }
            if let dur = durationMs { out["duration_ms"] = dur }
            if !pathPointsJson.isEmpty { out["path_points_json"] = pathPointsJson }
            return ("touch_gesture", out)

        default:
            var out: [String: Any] = ["gesture": gesture]
            if !target.isEmpty { out["target"] = target }
            if let x = xNormRaw { out["x_norm"] = normalize01(x) }
            if let y = yNormRaw { out["y_norm"] = normalize01(y) }
            return ("touch_gesture", out)
        }
    }

    private static func mapForWindows(
        gesture: String,
        args: [String: Any],
        target: String,
        fromTarget: String,
        toTarget: String,
        xNormRaw: Double?,
        yNormRaw: Double?,
        startXRaw: Double?,
        startYRaw: Double?,
        endXRaw: Double?,
        endYRaw: Double?,
        direction: String,
        edge: String,
        scaleStr: String,
        scaleNum: Double?,
        degrees: Double?,
        fingers: Int?,
        durationMs: Int?,
        holdBeforeDragMs: Int?,
        pathPointsJson: String,
        monitorRaw: String
    ) -> (toolName: String, arguments: [String: Any]) {
        let monitorPrimary = monitorRaw.isEmpty ? "primary" : monitorRaw
        let monitorAll = monitorRaw.isEmpty ? "all" : monitorRaw

        switch gesture {
        case "drag", "long_press_drag":
            if !fromTarget.isEmpty || !toTarget.isEmpty {
                var out: [String: Any] = ["monitor": monitorAll]
                if !fromTarget.isEmpty { out["from_target"] = fromTarget }
                if !toTarget.isEmpty { out["to_target"] = toTarget }
                if !direction.isEmpty { out["direction"] = direction }
                if !scaleStr.isEmpty {
                    out["distance"] = scaleStr
                } else if let sn = scaleNum {
                    out["distance"] = String(sn)
                }
                if gesture == "long_press_drag" {
                    out["hold_before_drag_ms"] = holdBeforeDragMs ?? 550
                } else if let hold = holdBeforeDragMs {
                    out["hold_before_drag_ms"] = hold
                }
                if let dur = durationMs { out["duration_ms"] = dur }
                return ("pc_locate_and_drag", out)
            }
            var out: [String: Any] = [
                "start_x": normalize1000(startXRaw ?? xNormRaw ?? 0.3),
                "start_y": normalize1000(startYRaw ?? yNormRaw ?? 0.5),
                "end_x": normalize1000(endXRaw ?? 0.7),
                "end_y": normalize1000(endYRaw ?? 0.5),
                "button": "left",
                "monitor": monitorPrimary
            ]
            if gesture == "long_press_drag" {
                out["hold_before_drag_ms"] = holdBeforeDragMs ?? 550
            } else if let hold = holdBeforeDragMs {
                out["hold_before_drag_ms"] = hold
            }
            if let dur = durationMs { out["duration_ms"] = dur }
            return ("pc_mouse_drag", out)

        case "scroll", "swipe", "fling":
            if gesture == "swipe", (startXRaw != nil || endXRaw != nil || startYRaw != nil || endYRaw != nil) {
                return (
                    "pc_mouse_drag",
                    [
                        "start_x": normalize1000(startXRaw ?? xNormRaw ?? 0.3),
                        "start_y": normalize1000(startYRaw ?? yNormRaw ?? 0.5),
                        "end_x": normalize1000(endXRaw ?? 0.7),
                        "end_y": normalize1000(endYRaw ?? 0.5),
                        "button": "left",
                        "monitor": monitorPrimary,
                        "duration_ms": durationMs ?? 220
                    ]
                )
            }
            let dir = ["up", "down", "left", "right"].contains(direction) ? direction : "down"
            let notches = gesture == "fling" ? max(10, resolveScrollNotches(from: args)) : resolveScrollNotches(from: args)
            var out: [String: Any] = [
                "direction": dir,
                "amount": notches
            ]
            if let x = xNormRaw, let y = yNormRaw {
                out["x"] = normalize1000(x)
                out["y"] = normalize1000(y)
                out["monitor"] = monitorPrimary
            } else if !monitorRaw.isEmpty {
                out["monitor"] = monitorRaw
            }
            return ("pc_scroll", out)

        case "reset_view":
            return ("pc_press_hotkey", ["keys": "ctrl+0"])

        case "tap", "double_tap", "triple_tap":
            let clicks = gesture == "triple_tap" ? 3 : (gesture == "double_tap" ? 2 : 1)
            if !target.isEmpty {
                return (
                    "pc_locate_and_click",
                    [
                        "target": target,
                        "clicks": clicks,
                        "button": "left",
                        "monitor": monitorAll
                    ]
                )
            }
            return (
                "pc_mouse_click",
                [
                    "x": normalize1000(xNormRaw ?? 0.5),
                    "y": normalize1000(yNormRaw ?? 0.5),
                    "clicks": clicks,
                    "button": "left",
                    "monitor": monitorPrimary
                ]
            )

        case "pinch_out", "pinch_in", "rotate", "multi_finger_swipe",
             "path", "long_press", "edge_swipe":
            let winGesture: String
            switch gesture {
            case "multi_finger_swipe":
                let fCount = fingers ?? 3
                if fCount >= 4 {
                    winGesture = "four_finger_swipe"
                } else if fCount <= 2 {
                    winGesture = "two_finger_swipe"
                } else {
                    winGesture = "three_finger_swipe"
                }
            case "edge_swipe":
                winGesture = "three_finger_swipe"
            case "path":
                winGesture = "path_drag"
            case "long_press":
                winGesture = "mouse_hold"
            default:
                winGesture = gesture
            }
            var out: [String: Any] = ["gesture": winGesture]
            if !target.isEmpty { out["target"] = target }
            var hasCoord = false
            if let x = xNormRaw {
                out["x"] = normalize1000(x)
                hasCoord = true
            }
            if let y = yNormRaw {
                out["y"] = normalize1000(y)
                hasCoord = true
            }
            if hasCoord || !monitorRaw.isEmpty {
                out["monitor"] = monitorPrimary
            }
            if !direction.isEmpty {
                out["direction"] = direction
            } else if gesture == "edge_swipe", !edge.isEmpty {
                out["direction"] = edge.hasPrefix("top") ? "down" : (edge.hasPrefix("bottom") ? "up" : edge)
            }
            if !scaleStr.isEmpty {
                out["amount"] = scaleStr
            } else if let sn = scaleNum {
                out["amount"] = String(sn)
            }
            if let deg = degrees { out["degrees"] = deg }
            if let dur = durationMs {
                out["duration_ms"] = dur
            } else if gesture == "long_press" {
                out["duration_ms"] = 700
            }
            if !pathPointsJson.isEmpty { out["waypoints_json"] = pathPointsJson }
            return ("pc_touch_gesture", out)

        default:
            return ("pc_touch_gesture", ["gesture": gesture])
        }
    }
}

/// Unified iOS/iPadOS programmatic movement & cross-device mesh gesture tool (`v6.8.0`).
/// - Operates directly on J.A.R.V.I.S.'s floating Image Canvas viewport (pinch zoom, pan, rotate, double-tap zoom, reset, window drag).
/// - Dispatches genuine synthetic DOM gestures inside J.A.R.V.I.S.'s floating WebApp `WKWebView`.
/// - Seamlessly delegates full touch/drag/pinch/rotate/scroll/path gestures to paired Android or Windows mesh peers via `target_device`.
/// - Honestly reports Apple's iOS/iPadOS third-party sandbox boundary when asked to inject touches into other iOS apps.
struct PerformGestureTool: JarvisTool {
    private let injectedCanvasStore: ImageCanvasStore?
    private let injectedWebAppStore: WebAppWindowStore?

    init(
        imageCanvasStore: ImageCanvasStore? = nil,
        webAppStore: WebAppWindowStore? = nil
    ) {
        self.injectedCanvasStore = imageCanvasStore
        self.injectedWebAppStore = webAppStore
    }

    let spec = ToolSpec(
        name: "perform_gesture",
        description: "Performs programmatic movements & gestures: pinch_out/pinch_in zoom, rotate, pan/drag/swipe/fling/scroll, tap/double_tap/triple_tap/long_press, multi_finger_swipe, edge_swipe, path, or reset_view. Works directly inside J.A.R.V.I.S.'s floating Image Canvas & Web App windows on iOS/iPadOS, OR delegates directly to any paired Android phone or Windows PC when 'target_device' is provided. Note: Apple's iOS sandbox blocks third-party apps from injecting touches into other iOS apps.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "gesture",
                "string",
                "Movement or gesture to perform.",
                required: true,
                enumValues: [
                    "tap", "double_tap", "triple_tap", "long_press",
                    "drag", "long_press_drag", "swipe", "fling", "scroll",
                    "pinch_out", "pinch_in", "rotate",
                    "multi_finger_swipe", "edge_swipe", "path", "reset_view"
                ]
            ),
            ToolParamSpec(
                "surface",
                "string",
                "Target surface: 'auto' (default), 'image_canvas', 'web_app', or 'remote'.",
                enumValues: ["auto", "image_canvas", "web_app", "remote"]
            ),
            ToolParamSpec(
                "target_device",
                "string",
                "Optional paired mesh peer name, device_id, or device type (e.g. 'phone', 'android', 'pc', 'windows') to execute the gesture remotely."
            ),
            ToolParamSpec("target", "string", "Optional visual target description for remote Vision-guided actions or window movement."),
            ToolParamSpec("from_target", "string", "Optional source UI target description for remote drag/drop."),
            ToolParamSpec("to_target", "string", "Optional destination UI target description for remote drag/drop."),
            ToolParamSpec("x_norm", "number", "Normalized X coordinate (0..1 or 0..1000, auto-normalized)."),
            ToolParamSpec("y_norm", "number", "Normalized Y coordinate (0..1 or 0..1000, auto-normalized)."),
            ToolParamSpec("start_x", "number", "Drag/swipe start X coordinate (0..1 or 0..1000, auto-normalized)."),
            ToolParamSpec("start_y", "number", "Drag/swipe start Y coordinate (0..1 or 0..1000, auto-normalized)."),
            ToolParamSpec("end_x", "number", "Drag/swipe end X coordinate (0..1 or 0..1000, auto-normalized)."),
            ToolParamSpec("end_y", "number", "Drag/swipe end Y coordinate (0..1 or 0..1000, auto-normalized)."),
            ToolParamSpec(
                "direction",
                "string",
                "Direction for scroll, swipe, fling, pinch, or multi-finger swipe.",
                enumValues: ["up", "down", "left", "right", "in", "out"]
            ),
            ToolParamSpec(
                "edge",
                "string",
                "Screen edge for edge_swipe.",
                enumValues: ["left", "right", "top", "top_left", "top_right", "bottom", "bottom_bar_left", "bottom_bar_right"]
            ),
            ToolParamSpec("scale", "string", "Magnitude or zoom scale: 'small', 'medium', 'large', or numeric factor (e.g. '2.0')."),
            ToolParamSpec("degrees", "number", "Rotation angle in degrees (positive clockwise, negative counter-clockwise)."),
            ToolParamSpec("fingers", "integer", "Number of fingers for multi_finger_swipe (2, 3, or 4)."),
            ToolParamSpec("duration_ms", "integer", "Gesture duration in milliseconds."),
            ToolParamSpec("hold_before_drag_ms", "integer", "Optional hold duration in milliseconds before dragging (for long_press_drag)."),
            ToolParamSpec("path_points_json", "string", "Optional JSON array of normalized [[x,y], ...] waypoints for 'path' gestures.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let gesture = ImageCanvasEngine.firstString(in: args, keys: ["gesture"])
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
        guard !gesture.isEmpty, GestureRelayMapper.supportedGestures.contains(gesture) else {
            let validList = GestureRelayMapper.supportedGestures.joined(separator: ", ")
            return .fail("Unsupported or missing 'gesture'. Supported values: \(validList).")
        }

        let rawSurface = ImageCanvasEngine.firstString(in: args, keys: ["surface"]).lowercased()
        let surface = rawSurface.isEmpty ? "auto" : rawSurface
        let targetDevice = ImageCanvasEngine.firstString(in: args, keys: ["target_device", "device"])
        let lowerTarget = targetDevice.lowercased()
        let isRemoteTarget = (
            (!targetDevice.isEmpty && lowerTarget != "self" && lowerTarget != "this" && lowerTarget != "this device")
                || surface == "remote"
        )

        // 1. Cross-Device Mesh Gesture Delegation (Android / Windows / Apple peer)
        if isRemoteTarget {
            return await executeRemoteGesture(
                targetDevice: targetDevice,
                args: args,
                ctx: ctx
            )
        }

        // 2. Local In-App Surfaces (Image Canvas viewport or floating WebApp WKWebView)
        let canvasStore = ctx.imageCanvasStore ?? injectedCanvasStore
        let webAppStore = ctx.webAppStore ?? injectedWebAppStore
        let canvasOpen: Bool
        if let cs = canvasStore {
            canvasOpen = await MainActor.run { cs.session != nil }
        } else {
            canvasOpen = false
        }
        let webAppOpen: Bool
        if let ws = webAppStore {
            webAppOpen = await MainActor.run { ws.session != nil }
        } else {
            webAppOpen = false
        }

        if surface == "image_canvas" && !canvasOpen {
            return .fail("No floating Image Canvas window is currently open. Call capture_image_window first, or pass 'target_device' to perform '\(gesture)' on a paired Android or Windows device.")
        }
        if surface == "web_app" && !webAppOpen {
            return .fail("No floating Web App window is currently open. Call open_web_app_window first, or pass 'target_device' to perform '\(gesture)' on a paired Android or Windows device.")
        }

        if canvasOpen, surface != "web_app", let canvas = canvasStore {
            let isWebOnlyGesture = (gesture == "tap" || gesture == "triple_tap" || gesture == "long_press")
            if !(isWebOnlyGesture && surface == "auto" && webAppOpen) {
                return await executeOnImageCanvas(
                    gesture: gesture,
                    args: args,
                    canvas: canvas
                )
            }
        }

        if webAppOpen, surface != "image_canvas", let webApp = webAppStore {
            return await executeOnWebApp(
                gesture: gesture,
                args: args,
                webApp: webApp
            )
        }

        // 3. Honest iOS / iPadOS Sandbox Boundary when no in-app surface is open
        return .fail(
            "Apple's iOS/iPadOS security sandbox prevents third-party apps from injecting system-wide touches, drags, swipes, or pinches into other iOS apps or the system UI. "
                + "Programmatic '\(gesture)' works inside J.A.R.V.I.S.'s floating Image Canvas or Web App windows, or directly on a paired Android or Windows peer by passing target_device (e.g. 'phone' or 'pc'). "
                + "For actions in other Apple apps, try run_apple_shortcut or enable Apple Voice Control / Switch Control in iOS Settings -> Accessibility."
        )
    }

    // MARK: - Remote Mesh Delegation

    private func executeRemoteGesture(
        targetDevice: String,
        args: [String: Any],
        ctx: ToolRuntimeContext
    ) async -> ToolExecutionOutput {
        let selfId = ctx.settingsProvider().deviceId
        let devices = ctx.store.listMeshDevices(includeRevoked: false)
        let onlineIds = ctx.onlineDeviceIdsProvider()

        var resolvedTarget = targetDevice.trimmingCharacters(in: .whitespacesAndNewlines)
        if resolvedTarget.isEmpty {
            let peers = devices.filter { !$0.revoked && $0.deviceId != selfId }
            if let preferred = peers.first(where: { onlineIds.contains($0.deviceId) || $0.online }) ?? peers.first {
                resolvedTarget = preferred.deviceId
            } else {
                return .fail("No paired remote mesh device is available for remote gesture execution. Link an Android or Windows device in Settings -> Mesh Devices.")
            }
        }

        let platform = GestureRelayMapper.resolvePeerPlatform(
            target: resolvedTarget,
            devices: devices,
            selfDeviceId: selfId,
            onlineDeviceIds: onlineIds
        )
        let mapped = GestureRelayMapper.mapForPeerPlatform(platform: platform, args: args)
        let payload: [String: Any] = [
            "tool_name": mapped.toolName,
            "arguments": mapped.arguments,
            "live_caller": ctx.isLiveVoice
        ]
        let (ok, msg) = await ctx.meshRelayHandler(resolvedTarget, "invoke_tool", payload)
        return ok ? .ok(msg) : .fail(msg)
    }

    // MARK: - Local Image Canvas Viewport Gestures

    private func executeOnImageCanvas(
        gesture: String,
        args: [String: Any],
        canvas: ImageCanvasStore
    ) async -> ToolExecutionOutput {
        let wasMinimized = await MainActor.run { canvas.session?.isMinimized == true }
        if wasMinimized {
            await canvas.setMinimized(false)
        }

        let direction = ImageCanvasEngine.firstString(in: args, keys: ["direction"]).lowercased()
        let target = ImageCanvasEngine.firstString(in: args, keys: ["target"]).lowercased()
        let scaleFactor = GestureRelayMapper.resolveScaleFactor(from: args)
        let degrees = ImageCanvasEngine.firstDouble(in: args, keys: ["degrees"])
        let startXRaw = ImageCanvasEngine.firstDouble(in: args, keys: ["start_x"])
        let startYRaw = ImageCanvasEngine.firstDouble(in: args, keys: ["start_y"])
        let endXRaw = ImageCanvasEngine.firstDouble(in: args, keys: ["end_x"])
        let endYRaw = ImageCanvasEngine.firstDouble(in: args, keys: ["end_y"])

        switch gesture {
        case "pinch_out":
            let dir: String
            if direction == "in" {
                dir = "in"
            } else if scaleFactor == nil {
                let rawScale = ImageCanvasEngine.firstString(in: args, keys: ["scale"]).lowercased()
                dir = ["small", "medium", "large"].contains(rawScale) ? rawScale : "out"
            } else {
                dir = "out"
            }
            let msg = await canvas.applyPinchZoom(direction: dir, scaleFactor: scaleFactor)
            return .ok(msg)

        case "pinch_in":
            let msg = await canvas.applyPinchZoom(direction: "in", scaleFactor: scaleFactor)
            return .ok(msg)

        case "rotate":
            let deg = degrees ?? (direction == "left" ? -15.0 : 15.0)
            let msg = await canvas.applyRotate(degrees: deg)
            return .ok(msg)

        case "reset_view":
            let msg = await canvas.resetViewport()
            return .ok(msg)

        case "double_tap":
            let currentZoom = await canvas.viewportZoomScale
            if currentZoom > 1.05 {
                let msg = await canvas.resetViewport()
                return .ok(msg)
            } else {
                let msg = await canvas.applyPinchZoom(direction: "out", scaleFactor: scaleFactor ?? 2.0)
                return .ok(msg)
            }

        case "drag", "long_press_drag", "swipe", "fling", "scroll", "multi_finger_swipe":
            let bounds = await MainActor.run { canvas.session?.bounds ?? ImageCanvasBounds() }
            let (dx, dy) = computeCanvasDelta(
                gesture: gesture,
                direction: direction,
                scaleFactor: scaleFactor,
                startXRaw: startXRaw,
                startYRaw: startYRaw,
                endXRaw: endXRaw,
                endYRaw: endYRaw,
                bounds: bounds
            )
            if target.contains("window") || target.contains("header") || target.contains("title") {
                await canvas.moveWindow(x: bounds.x + dx, y: bounds.y + dy)
                let updated = await MainActor.run { canvas.session?.bounds ?? bounds }
                return .ok("Moved floating Image Canvas window to x=\(Int(updated.x.rounded())), y=\(Int(updated.y.rounded())).")
            }
            let msg = await canvas.applyPan(dx: dx, dy: dy)
            return .ok(msg)

        case "tap":
            if let x = ImageCanvasEngine.firstDouble(in: args, keys: ["x_norm", "x"]),
               let y = ImageCanvasEngine.firstDouble(in: args, keys: ["y_norm", "y"]) {
                let pt = CGPoint(x: GestureRelayMapper.normalize01(x), y: GestureRelayMapper.normalize01(y))
                if let hitId = await canvas.hitTestVectorLayer(atNormalized01: pt) {
                    return .ok("Tapped vector layer '\(hitId)' on Image Canvas at (\(Int((Double(pt.x) * 1000).rounded())), \(Int((Double(pt.y) * 1000).rounded()))). Use modify_drawing to edit it.")
                }
            }
            return .ok("Image Canvas viewport is active. Supported canvas gestures: pinch_out, pinch_in, rotate, drag/pan, swipe, scroll, double_tap (zoom toggle), and reset_view.")

        default:
            return .fail("Gesture '\(gesture)' is not applicable to the Image Canvas viewport. Supported canvas gestures: pinch_out, pinch_in, rotate, drag, swipe, fling, scroll, double_tap, reset_view.")
        }
    }

    private func computeCanvasDelta(
        gesture: String,
        direction: String,
        scaleFactor: Double?,
        startXRaw: Double?,
        startYRaw: Double?,
        endXRaw: Double?,
        endYRaw: Double?,
        bounds: ImageCanvasBounds
    ) -> (Double, Double) {
        if let sx = startXRaw, let sy = startYRaw, let ex = endXRaw, let ey = endYRaw {
            let dx = (GestureRelayMapper.normalize01(ex) - GestureRelayMapper.normalize01(sx)) * max(200.0, bounds.width)
            let dy = (GestureRelayMapper.normalize01(ey) - GestureRelayMapper.normalize01(sy)) * max(200.0, bounds.height)
            return (dx, dy)
        }
        let baseStep = 120.0 * (scaleFactor ?? 1.0) * (gesture == "fling" ? 1.6 : 1.0)
        switch direction {
        case "left":
            return (gesture == "scroll" ? baseStep : -baseStep, 0.0)
        case "right":
            return (gesture == "scroll" ? -baseStep : baseStep, 0.0)
        case "up":
            return (0.0, gesture == "scroll" ? baseStep : -baseStep)
        case "down":
            return (0.0, gesture == "scroll" ? -baseStep : baseStep)
        default:
            return (0.0, gesture == "scroll" ? -baseStep : baseStep)
        }
    }

    // MARK: - Local Floating WebApp WKWebView Gestures

    private func executeOnWebApp(
        gesture: String,
        args: [String: Any],
        webApp: WebAppWindowStore
    ) async -> ToolExecutionOutput {
        let xNorm = GestureRelayMapper.normalize01(
            ImageCanvasEngine.firstDouble(in: args, keys: ["x_norm", "x", "start_x"]) ?? 0.5
        )
        let yNorm = GestureRelayMapper.normalize01(
            ImageCanvasEngine.firstDouble(in: args, keys: ["y_norm", "y", "start_y"]) ?? 0.5
        )
        let endXNorm = ImageCanvasEngine.firstDouble(in: args, keys: ["end_x"]).map(GestureRelayMapper.normalize01)
        let endYNorm = ImageCanvasEngine.firstDouble(in: args, keys: ["end_y"]).map(GestureRelayMapper.normalize01)
        let direction = ImageCanvasEngine.firstString(in: args, keys: ["direction"]).lowercased()
        let scale = GestureRelayMapper.resolveScaleFactor(from: args)
        let degrees = ImageCanvasEngine.firstDouble(in: args, keys: ["degrees"])
        let durationMs = GestureRelayMapper.firstInt(in: args, keys: ["duration_ms"])

        let mappedGesture: String
        switch gesture {
        case "multi_finger_swipe", "edge_swipe":
            mappedGesture = "swipe"
        case "path":
            mappedGesture = "drag"
        default:
            mappedGesture = gesture
        }

        let (ok, msg) = await webApp.dispatchSurfaceGesture(
            gesture: mappedGesture,
            xNorm: xNorm,
            yNorm: yNorm,
            endXNorm: endXNorm,
            endYNorm: endYNorm,
            direction: direction.isEmpty ? nil : direction,
            scale: scale,
            degrees: degrees,
            durationMs: durationMs
        )
        return ok ? .ok(msg) : .fail(msg)
    }
}
