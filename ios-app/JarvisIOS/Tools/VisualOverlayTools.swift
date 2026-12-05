import Foundation

/// Built-in Stark holographic visualisation presets shared 1:1 across Windows, Android, and iOS/iPadOS.
enum VisualOverlayPreset: String, Codable, CaseIterable, Sendable {
    case timeline = "timeline"
    case bulletPoints = "bullet_points"
    case highlight = "highlight"
    case circle = "circle"
    case callout = "callout"
    case steps = "steps"
    case stats = "stats"

    var isScreenAnnotation: Bool {
        switch self {
        case .highlight, .circle, .callout:
            return true
        case .timeline, .bulletPoints, .steps, .stats:
            return false
        }
    }

    var badgeLabel: String {
        switch self {
        case .timeline: return "TIMELINE"
        case .bulletPoints: return "BRIEFING"
        case .highlight: return "HIGHLIGHT"
        case .circle: return "TARGET"
        case .callout: return "CALLOUT"
        case .steps: return "STEPS"
        case .stats: return "METRICS"
        }
    }

    static func fromWire(_ raw: String) -> VisualOverlayPreset {
        let normalized = raw
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")

        switch normalized {
        case "timeline", "schedule":
            return .timeline
        case "bullet_points", "bullets", "bullet", "points", "list", "briefing":
            return .bulletPoints
        case "highlight", "spotlight", "box", "rect":
            return .highlight
        case "circle", "ring", "oval", "ellipse", "target":
            return .circle
        case "callout", "arrow", "pointer", "label":
            return .callout
        case "steps", "step", "walkthrough", "checklist":
            return .steps
        case "stats", "stat", "metrics", "metric", "kpi", "kpis", "comparison":
            return .stats
        default:
            return VisualOverlayPreset(rawValue: normalized) ?? .bulletPoints
        }
    }
}

/// A single structured row inside a HUD card overlay (`timeline`, `bullet_points`, `steps`, `stats`).
struct VisualEntryItem: Identifiable, Codable, Equatable, Sendable {
    let id: String
    let title: String
    let detail: String
    let time: String
    let status: String
    let value: String
    let done: Bool

    init(
        id: String = String(UUID().uuidString.prefix(8)),
        title: String,
        detail: String = "",
        time: String = "",
        status: String = "",
        value: String = "",
        done: Bool = false
    ) {
        self.id = id
        self.title = title
        self.detail = detail
        self.time = time
        self.status = status
        self.value = value
        self.done = done
    }
}

/// Active holographic visual overlay item rendered by `VisualOverlayStageView`.
struct VisualOverlayItem: Identifiable, Equatable, Sendable {
    let id: String
    let preset: VisualOverlayPreset
    let title: String
    let subtitle: String
    let items: [VisualEntryItem]
    let left01: Double
    let top01: Double
    let right01: Double
    let bottom01: Double
    let position: String
    let accentColor: String
    let durationSec: Double
    let createdAt: Date
    let expiresAt: Date?
    let attachToSharedImage: Bool

    init(
        id: String = "vis_\(UUID().uuidString.prefix(8))",
        preset: VisualOverlayPreset,
        title: String = "",
        subtitle: String = "",
        items: [VisualEntryItem] = [],
        left01: Double = 0.25,
        top01: Double = 0.30,
        right01: Double = 0.75,
        bottom01: Double = 0.58,
        position: String = "top_right",
        accentColor: String = "theme",
        durationSec: Double = 18.0,
        createdAt: Date = Date(),
        expiresAt: Date? = nil,
        attachToSharedImage: Bool = false
    ) {
        let clampedLeft = max(0.0, min(1.0, left01))
        let clampedTop = max(0.0, min(1.0, top01))
        let clampedRight = max(clampedLeft, min(1.0, right01))
        let clampedBottom = max(clampedTop, min(1.0, bottom01))

        self.id = id
        self.preset = preset
        self.title = title
        self.subtitle = subtitle
        self.items = items
        self.left01 = clampedLeft
        self.top01 = clampedTop
        self.right01 = clampedRight
        self.bottom01 = clampedBottom
        self.position = position
        self.accentColor = accentColor
        self.durationSec = max(0.0, durationSec)
        self.createdAt = createdAt
        self.expiresAt = expiresAt ?? (durationSec > 0 ? createdAt.addingTimeInterval(durationSec) : nil)
        self.attachToSharedImage = attachToSharedImage
    }
}

/// Tolerant parser for HUD card entries (JSON arrays or plain lines) and Gemini Vision `box_2d` JSON.
enum VisualOverlayParser {
    private static let maxItems = 16

    static func parseItems(preset: VisualOverlayPreset, raw: String) -> [VisualEntryItem] {
        let trimmed = stripCodeFences(raw).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return [] }

        if let data = trimmed.data(using: .utf8),
           let json = try? JSONSerialization.jsonObject(with: data) {
            if let array = json as? [Any] {
                let parsed = parseJsonArray(array, preset: preset)
                if !parsed.isEmpty { return parsed }
            } else if let dict = json as? [String: Any],
                      let nested = dict["items"] as? [Any] {
                let parsed = parseJsonArray(nested, preset: preset)
                if !parsed.isEmpty { return parsed }
            }
        }

        return parsePlainLines(trimmed, preset: preset)
    }

    static func parseJsonArray(_ array: [Any], preset: VisualOverlayPreset) -> [VisualEntryItem] {
        var result: [VisualEntryItem] = []
        result.reserveCapacity(min(array.count, maxItems))

        for entry in array {
            if result.count >= maxItems { break }
            if let text = entry as? String {
                let clean = cleanLineText(text)
                if !clean.isEmpty {
                    result.append(makePlainLineItem(clean, preset: preset))
                }
            } else if let dict = entry as? [String: Any] {
                let titleVal = firstString(in: dict, keys: ["title", "label", "name", "step", "text", "heading", "metric"])
                let detailVal = firstString(in: dict, keys: ["detail", "note", "description", "subtitle", "body", "delta", "subtext"])
                let timeVal = firstString(in: dict, keys: ["time", "timestamp", "at", "when", "date"])
                var statusVal = firstString(in: dict, keys: ["status", "state"]).lowercased()
                let valueVal = firstString(in: dict, keys: ["value", "metric_value", "amount", "count", "stat"])
                let doneFlag = firstBool(in: dict, keys: ["done", "completed", "checked"])
                    || statusVal == "done"
                    || statusVal == "completed"
                let activeFlag = firstBool(in: dict, keys: ["active", "current"])

                if statusVal.isEmpty {
                    if doneFlag {
                        statusVal = "done"
                    } else if activeFlag {
                        statusVal = "active"
                    }
                }

                let resolvedTitle: String
                let resolvedDetail: String
                if !titleVal.isEmpty {
                    resolvedTitle = titleVal
                    resolvedDetail = detailVal
                } else if !detailVal.isEmpty {
                    resolvedTitle = detailVal
                    resolvedDetail = ""
                } else if !valueVal.isEmpty {
                    resolvedTitle = valueVal
                    resolvedDetail = ""
                } else {
                    continue
                }

                result.append(VisualEntryItem(
                    title: resolvedTitle,
                    detail: resolvedDetail,
                    time: timeVal,
                    status: statusVal,
                    value: valueVal,
                    done: doneFlag
                ))
            }
        }
        return result
    }

    static func parseVisionBox(
        raw: String
    ) -> (found: Bool, left01: Double, top01: Double, right01: Double, bottom01: Double, label: String, reason: String)? {
        let stripped = stripCodeFences(raw).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !stripped.isEmpty else { return nil }

        let candidateJson: String
        if let firstBrace = stripped.firstIndex(of: "{"),
           let lastBrace = stripped.lastIndex(of: "}"),
           firstBrace <= lastBrace {
            candidateJson = String(stripped[firstBrace...lastBrace])
        } else {
            candidateJson = stripped
        }

        guard let data = candidateJson.data(using: .utf8),
              let dict = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return nil
        }

        let label = firstString(in: dict, keys: ["label", "name", "target"])
        let reason = firstString(in: dict, keys: ["reason", "note", "error"])
        let explicitFound: Bool? = optionalBool(in: dict, key: "found")

        if explicitFound == false {
            return (found: false, left01: 0.0, top01: 0.0, right01: 0.0, bottom01: 0.0, label: label, reason: reason)
        }

        let boxRaw = (dict["box_2d"] as? [Any]) ?? (dict["box2d"] as? [Any]) ?? (dict["bbox"] as? [Any])
        if let coords = boxRaw, coords.count >= 4 {
            let nums: [Double] = coords.prefix(4).compactMap { (item: Any) -> Double? in
                asDouble(item)
            }
            if nums.count == 4 {
                // Gemini Vision box_2d order: [ymin, xmin, ymax, xmax] in 0..1000
                let ymin = nums[0]
                let xmin = nums[1]
                let ymax = nums[2]
                let xmax = nums[3]
                let maxCoord = max(max(ymin, xmin), max(ymax, xmax))
                let scale: Double = (maxCoord > 0.0 && maxCoord <= 1.0) ? 1.0 : 1000.0
                let top01 = clamp01(min(ymin, ymax) / scale)
                let bottom01 = clamp01(max(ymin, ymax) / scale)
                let left01 = clamp01(min(xmin, xmax) / scale)
                let right01 = clamp01(max(xmin, xmax) / scale)
                return (
                    found: true,
                    left01: left01,
                    top01: top01,
                    right01: right01,
                    bottom01: bottom01,
                    label: label,
                    reason: reason
                )
            }
        }

        if let xRaw = asDouble(dict["x"]), let yRaw = asDouble(dict["y"]) {
            let cx = normalizeCoord(xRaw)
            let cy = normalizeCoord(yRaw)
            let w = asDouble(dict["width"]).map { (v: Double) -> Double in normalizeSpan(v, fallback: 0.16) } ?? 0.16
            let h = asDouble(dict["height"]).map { (v: Double) -> Double in normalizeSpan(v, fallback: 0.10) } ?? 0.10
            let left01 = clamp01(cx - w / 2.0)
            let right01 = clamp01(cx + w / 2.0)
            let top01 = clamp01(cy - h / 2.0)
            let bottom01 = clamp01(cy + h / 2.0)
            return (
                found: true,
                left01: left01,
                top01: top01,
                right01: right01,
                bottom01: bottom01,
                label: label,
                reason: reason
            )
        }

        return nil
    }

    private static func parsePlainLines(_ raw: String, preset: VisualOverlayPreset) -> [VisualEntryItem] {
        let lines = raw.components(separatedBy: CharacterSet.newlines)
        var out: [VisualEntryItem] = []
        for line in lines {
            if out.count >= maxItems { break }
            let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { continue }
            out.append(makePlainLineItem(trimmed, preset: preset))
        }
        return out
    }

    private static func makePlainLineItem(_ line: String, preset: VisualOverlayPreset) -> VisualEntryItem {
        var working = line.trimmingCharacters(in: .whitespacesAndNewlines)
        var isDone = false

        // Strip leading bullet markers (-, *, •, –, —)
        let bulletPrefixes = ["- ", "• ", "* ", "– ", "— "]
        for prefix in bulletPrefixes {
            if working.hasPrefix(prefix) {
                working = String(working.dropFirst(prefix.count)).trimmingCharacters(in: .whitespaces)
                break
            }
        }

        // Check markdown checkboxes ([x], [ ])
        if working.hasPrefix("[x] ") || working.hasPrefix("[X] ") {
            isDone = true
            working = String(working.dropFirst(4)).trimmingCharacters(in: .whitespaces)
        } else if working.hasPrefix("[ ] ") {
            working = String(working.dropFirst(4)).trimmingCharacters(in: .whitespaces)
        }

        // Strip leading step numbers like "1. " or "02) " (preserve timestamps like "09:30")
        if let range = working.range(of: #"^\d{1,2}[.)]\s+"#, options: .regularExpression) {
            working = String(working[range.upperBound...]).trimmingCharacters(in: .whitespaces)
        }

        let status = isDone ? "done" : ""

        if preset == .stats {
            if let sepIdx = working.firstIndex(of: ":") {
                let left = String(working[..<sepIdx]).trimmingCharacters(in: .whitespaces)
                let right = String(working[working.index(after: sepIdx)...]).trimmingCharacters(in: .whitespaces)
                if !left.isEmpty && !right.isEmpty {
                    return VisualEntryItem(title: left, detail: "", time: "", status: status, value: right, done: isDone)
                }
            }
        } else if preset == .timeline {
            if let timeRange = working.range(of: #"^\d{1,2}:\d{2}(?:\s?[AaPp][Mm])?"#, options: .regularExpression) {
                let timePart = String(working[timeRange]).trimmingCharacters(in: .whitespaces)
                let rest = String(working[timeRange.upperBound...]).trimmingCharacters(in: .whitespaces)
                if let sepRange = rest.range(of: #"^[-–—|:]\s*"#, options: .regularExpression) {
                    let titlePart = String(rest[sepRange.upperBound...]).trimmingCharacters(in: .whitespaces)
                    if !timePart.isEmpty && !titlePart.isEmpty {
                        return VisualEntryItem(title: titlePart, detail: "", time: timePart, status: status, value: "", done: isDone)
                    }
                }
            }
        }

        return VisualEntryItem(title: working, detail: "", time: "", status: status, value: "", done: isDone)
    }

    private static func cleanLineText(_ text: String) -> String {
        text.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func stripCodeFences(_ raw: String) -> String {
        var text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.hasPrefix("```") {
            if let firstNewline = text.firstIndex(of: "\n") {
                text = String(text[text.index(after: firstNewline)...])
            } else {
                text = String(text.dropFirst(3))
            }
            if let endFence = text.range(of: "```", options: .backwards) {
                text = String(text[..<endFence.lowerBound])
            }
        }
        return text.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func firstString(in dict: [String: Any], keys: [String]) -> String {
        for key in keys {
            if let s = dict[key] as? String {
                let clean = s.trimmingCharacters(in: .whitespacesAndNewlines)
                if !clean.isEmpty { return clean }
            } else if let n = dict[key] as? NSNumber {
                if CFGetTypeID(n) == CFBooleanGetTypeID() { continue }
                return n.stringValue
            }
        }
        return ""
    }

    private static func firstBool(in dict: [String: Any], keys: [String]) -> Bool {
        for key in keys {
            if let b = optionalBool(in: dict, key: key) {
                return b
            }
        }
        return false
    }

    private static func optionalBool(in dict: [String: Any], key: String) -> Bool? {
        guard let raw = dict[key] else { return nil }
        if let b = raw as? Bool { return b }
        if let n = raw as? NSNumber { return n.intValue != 0 }
        if let s = raw as? String {
            let lower = s.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if ["true", "1", "yes", "done", "completed"].contains(lower) { return true }
            if ["false", "0", "no"].contains(lower) { return false }
        }
        return nil
    }

    static func asDouble(_ raw: Any?) -> Double? {
        guard let raw else { return nil }
        if let d = raw as? Double { return d.isFinite ? d : nil }
        if let f = raw as? Float { return f.isFinite ? Double(f) : nil }
        if let i = raw as? Int { return Double(i) }
        if let n = raw as? NSNumber {
            if CFGetTypeID(n) == CFBooleanGetTypeID() { return nil }
            let d = n.doubleValue
            return d.isFinite ? d : nil
        }
        if let s = raw as? String,
           let d = Double(s.trimmingCharacters(in: .whitespacesAndNewlines)),
           d.isFinite {
            return d
        }
        return nil
    }

    static func clamp01(_ value: Double) -> Double {
        max(0.0, min(1.0, value))
    }

    static func normalizeCoord(_ value: Double) -> Double {
        if value >= 0.0 && value <= 1.0 {
            return value
        }
        return clamp01(value / 1000.0)
    }

    static func normalizeSpan(_ value: Double, fallback: Double) -> Double {
        guard value > 0.0 else { return fallback }
        let normalized = value <= 1.0 ? value : (value / 1000.0)
        return max(0.04, min(0.95, normalized))
    }
}

/// MainActor observable store managing active holographic visual overlays, stacking (max 8), and TTL timers.
@MainActor
final class VisualOverlayStore: ObservableObject {
    static let maxActiveOverlays = 8

    @Published private(set) var activeOverlays: [VisualOverlayItem] = []

    private var dismissalTasks: [String: Task<Void, Never>] = [:]

    init() {}

    func show(_ item: VisualOverlayItem, replace: Bool = true) {
        if replace {
            for task in dismissalTasks.values {
                task.cancel()
            }
            dismissalTasks.removeAll()
            activeOverlays = [item]
        } else {
            dismissalTasks[item.id]?.cancel()
            dismissalTasks.removeValue(forKey: item.id)
            activeOverlays.removeAll { (existing: VisualOverlayItem) -> Bool in
                existing.id == item.id
            }
            activeOverlays.append(item)
            while activeOverlays.count > Self.maxActiveOverlays {
                let dropped = activeOverlays.removeFirst()
                dismissalTasks[dropped.id]?.cancel()
                dismissalTasks.removeValue(forKey: dropped.id)
            }
        }

        if item.durationSec > 0.0 {
            let overlayId = item.id
            let clampedSec = min(86_400.0, max(0.5, item.durationSec))
            let delayNs = UInt64(clampedSec * 1_000_000_000.0)
            let task = Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: delayNs)
                guard !Task.isCancelled else { return }
                self?.dismiss(id: overlayId)
            }
            dismissalTasks[overlayId] = task
        }
    }

    @discardableResult
    func dismiss(id: String?) -> Int {
        let cleanId = (id ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if cleanId.isEmpty {
            let count = activeOverlays.count
            clearAll()
            return count
        }
        dismissalTasks[cleanId]?.cancel()
        dismissalTasks.removeValue(forKey: cleanId)
        let before = activeOverlays.count
        activeOverlays.removeAll { (item: VisualOverlayItem) -> Bool in
            item.id == cleanId
        }
        return before - activeOverlays.count
    }

    func clearAll() {
        for task in dismissalTasks.values {
            task.cancel()
        }
        dismissalTasks.removeAll()
        activeOverlays.removeAll()
    }
}

/// Projects a Stark holographic visual overlay (`timeline`, `bullet_points`, `steps`, `stats`, `highlight`, `circle`, `callout`).
struct ShowVisualOverlayTool: JarvisTool {
    private let overlayStore: VisualOverlayStore

    init(store: VisualOverlayStore) {
        self.overlayStore = store
    }

    let spec = ToolSpec(
        name: "show_visual_overlay",
        description: "Projects an instant Stark holographic visual overlay over J.A.R.V.I.S. or a shared screenshot/photo using one of 7 fast presets: HUD cards ('timeline', 'bullet_points', 'steps', 'stats') or screen/image annotations ('highlight', 'circle', 'callout'). For annotations on a shared screenshot, supply 'target' for automatic Gemini Vision box_2d grounding or explicit 0..1000 coordinates.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "preset",
                "string",
                "Visual preset: timeline, bullet_points, highlight, circle, callout, steps, or stats.",
                required: true,
                enumValues: ["timeline", "bullet_points", "highlight", "circle", "callout", "steps", "stats"]
            ),
            ToolParamSpec("title", "string", "Optional heading or annotation label text."),
            ToolParamSpec("subtitle", "string", "Optional subtitle, explanation, or context line."),
            ToolParamSpec("items_json", "string", "For HUD cards (timeline, bullet_points, steps, stats): JSON array of items or plain newline-separated lines."),
            ToolParamSpec("target", "string", "For highlight/circle/callout: natural-language target to locate on the shared screenshot/photo via Gemini Vision."),
            ToolParamSpec("x", "number", "Optional horizontal center coordinate (0..1000, or 0..1) for highlight/circle/callout."),
            ToolParamSpec("y", "number", "Optional vertical center coordinate (0..1000, or 0..1) for highlight/circle/callout."),
            ToolParamSpec("width", "number", "Optional box width (0..1000, or 0..1) for highlight/circle/callout."),
            ToolParamSpec("height", "number", "Optional box height (0..1000, or 0..1) for highlight/circle/callout."),
            ToolParamSpec(
                "position",
                "string",
                "HUD card anchor position (default top_right).",
                enumValues: ["top_right", "top_left", "top_center", "bottom_right", "bottom_left", "center"]
            ),
            ToolParamSpec(
                "accent_color",
                "string",
                "Accent color override or 'theme' to match the active HUD theme.",
                enumValues: ["theme", "amber", "cyan", "emerald", "red", "white"]
            ),
            ToolParamSpec("duration_sec", "number", "Auto-dismiss timeout in seconds (default 18 for cards, 10 for annotations; 0 stays until dismissed)."),
            ToolParamSpec("replace", "boolean", "If true (default), replaces existing overlays; if false, stacks alongside active overlays.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let presetRaw = stringArg(args, "preset")
        guard !presetRaw.isEmpty else {
            return .fail("Missing required 'preset' parameter.")
        }

        let preset = VisualOverlayPreset.fromWire(presetRaw)
        var title = stringArg(args, "title")
        let subtitle = stringArg(args, "subtitle")
        let target = stringArg(args, "target")
        let position = normalizePosition(stringArg(args, "position"))
        let accentColor = normalizeAccent(stringArg(args, "accent_color"))
        let replace = boolArg(args, "replace", defaultValue: true)
        let defaultDuration: Double = preset.isScreenAnnotation ? 10.0 : 18.0
        let durationSec = max(0.0, VisualOverlayParser.asDouble(args["duration_sec"]) ?? defaultDuration)

        let items: [VisualEntryItem]
        if let directArray = args["items_json"] as? [Any] {
            items = VisualOverlayParser.parseJsonArray(directArray, preset: preset)
        } else if let directItems = args["items"] as? [Any] {
            items = VisualOverlayParser.parseJsonArray(directItems, preset: preset)
        } else {
            let itemsRaw = stringArg(args, "items_json")
            items = VisualOverlayParser.parseItems(preset: preset, raw: itemsRaw)
        }

        let xArg = VisualOverlayParser.asDouble(args["x"])
        let yArg = VisualOverlayParser.asDouble(args["y"])
        let wArg = VisualOverlayParser.asDouble(args["width"])
        let hArg = VisualOverlayParser.asDouble(args["height"])

        var left01 = 0.28
        var top01 = 0.32
        var right01 = 0.72
        var bottom01 = 0.56
        var attachToSharedImage = false
        var groundingNote = ""

        if preset.isScreenAnnotation {
            let sharedJpeg = ctx.sharedImageProvider()
            if let xVal = xArg, let yVal = yArg {
                let cx = VisualOverlayParser.normalizeCoord(xVal)
                let cy = VisualOverlayParser.normalizeCoord(yVal)
                let defaultW: Double = preset == .callout ? 0.14 : 0.24
                let defaultH: Double = preset == .callout ? 0.10 : 0.16
                let w = wArg.map { (v: Double) -> Double in VisualOverlayParser.normalizeSpan(v, fallback: defaultW) } ?? defaultW
                let h = hArg.map { (v: Double) -> Double in VisualOverlayParser.normalizeSpan(v, fallback: defaultH) } ?? defaultH
                left01 = VisualOverlayParser.clamp01(cx - w / 2.0)
                right01 = VisualOverlayParser.clamp01(cx + w / 2.0)
                top01 = VisualOverlayParser.clamp01(cy - h / 2.0)
                bottom01 = VisualOverlayParser.clamp01(cy + h / 2.0)
                attachToSharedImage = (sharedJpeg != nil)
            } else if !target.isEmpty, let jpegData = sharedJpeg {
                let visionPrompt = """
                Locate the exact UI element or object on this image matching: "\(target)".
                Return ONLY a valid JSON object:
                {"found": true, "box_2d": [ymin, xmin, ymax, xmax], "label": "short label", "reason": "brief reason"}
                Coordinates in box_2d MUST be integers from 0 to 1000 relative to the full image (ymin=top, xmin=left, ymax=bottom, xmax=right).
                If the target is not visible, return {"found": false, "label": "", "reason": "why it is not visible"}.
                """
                let visionSystem = "You are J.A.R.V.I.S. precision visual grounding core. Output strictly raw JSON only, no markdown or extra text."
                do {
                    let rawVision = try await ctx.geminiFactory().analyzeImage(
                        jpegData: jpegData,
                        prompt: visionPrompt,
                        systemInstruction: visionSystem
                    )
                    if let parsedBox = VisualOverlayParser.parseVisionBox(raw: rawVision) {
                        if !parsedBox.found {
                            let reasonSuffix = parsedBox.reason.isEmpty ? "." : ": \(parsedBox.reason)"
                            return .fail("Could not locate '\(target)' on the shared image\(reasonSuffix)")
                        }
                        left01 = parsedBox.left01
                        top01 = parsedBox.top01
                        right01 = max(left01 + 0.04, parsedBox.right01)
                        bottom01 = max(top01 + 0.04, parsedBox.bottom01)
                        attachToSharedImage = true
                        if title.isEmpty && !parsedBox.label.isEmpty {
                            title = parsedBox.label
                        }
                        groundingNote = " (grounded on shared image)"
                    } else if rawVision.lowercased().contains("api key") {
                        return .fail(rawVision)
                    } else {
                        attachToSharedImage = true
                        groundingNote = " (shared image preview)"
                    }
                } catch {
                    return .fail("Vision grounding failed for '\(target)': \(error.localizedDescription)")
                }
            }
        }

        if title.isEmpty && !target.isEmpty {
            title = target
        }

        let overlayId = "vis_\(UUID().uuidString.prefix(8))"
        let now = Date()
        let expiresAt: Date? = durationSec > 0.0 ? now.addingTimeInterval(durationSec) : nil

        let item = VisualOverlayItem(
            id: overlayId,
            preset: preset,
            title: title,
            subtitle: subtitle,
            items: items,
            left01: left01,
            top01: top01,
            right01: right01,
            bottom01: bottom01,
            position: position,
            accentColor: accentColor,
            durationSec: durationSec,
            createdAt: now,
            expiresAt: expiresAt,
            attachToSharedImage: attachToSharedImage
        )

        await overlayStore.show(item, replace: replace)

        let titleSummary = title.isEmpty ? "" : " '\(title)'"
        return .ok("Projected \(preset.rawValue) visual overlay\(titleSummary) (overlay_id=\(overlayId))\(groundingNote).")
    }

    private func stringArg(_ args: [String: Any], _ key: String) -> String {
        ((args[key] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private func boolArg(_ args: [String: Any], _ key: String, defaultValue: Bool) -> Bool {
        guard let raw = args[key] else { return defaultValue }
        if let b = raw as? Bool { return b }
        if let n = raw as? NSNumber { return n.intValue != 0 }
        if let s = raw as? String {
            let lower = s.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if ["true", "1", "yes"].contains(lower) { return true }
            if ["false", "0", "no"].contains(lower) { return false }
        }
        return defaultValue
    }

    private func normalizePosition(_ raw: String) -> String {
        let lower = raw.lowercased().replacingOccurrences(of: "-", with: "_").replacingOccurrences(of: " ", with: "_")
        let valid: Set<String> = ["top_right", "top_left", "top_center", "bottom_right", "bottom_left", "center"]
        return valid.contains(lower) ? lower : "top_right"
    }

    private func normalizeAccent(_ raw: String) -> String {
        let lower = raw.lowercased()
        let valid: Set<String> = ["theme", "amber", "cyan", "emerald", "red", "white"]
        return valid.contains(lower) ? lower : "theme"
    }
}

/// Dismisses a specific holographic visual overlay by ID, or clears all active overlays.
struct DismissVisualOverlayTool: JarvisTool {
    private let overlayStore: VisualOverlayStore

    init(store: VisualOverlayStore) {
        self.overlayStore = store
    }

    let spec = ToolSpec(
        name: "dismiss_visual_overlay",
        description: "Dismisses an active holographic visual overlay by overlay_id, or clears all active visual overlays when overlay_id is omitted.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("overlay_id", "string", "Optional overlay_id to dismiss. Leave empty to dismiss all active visual overlays.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let overlayId = ((args["overlay_id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if overlayId.isEmpty {
            let cleared = await overlayStore.dismiss(id: nil)
            if cleared > 0 {
                return .ok("Dismissed \(cleared) active visual overlay(s).")
            }
            return .ok("No active visual overlays to dismiss.")
        }

        let removed = await overlayStore.dismiss(id: overlayId)
        if removed > 0 {
            return .ok("Dismissed visual overlay '\(overlayId)'.")
        }
        return .ok("Visual overlay '\(overlayId)' was not active.")
    }
}
