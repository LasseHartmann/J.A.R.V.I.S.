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
    case custom = "custom"
    case draw = "draw"

    var isScreenAnnotation: Bool {
        switch self {
        case .highlight, .circle, .callout, .draw:
            return true
        case .timeline, .bulletPoints, .steps, .stats, .custom:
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
        case .custom: return "CUSTOM HUD"
        case .draw: return "DRAWING"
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
        case "custom", "html", "svg", "diagram", "chart", "widget":
            return .custom
        case "draw", "sketch", "annotate", "doodle", "freehand":
            return .draw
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

/// A normalized 2D canvas point (`0.0...1.0`) for `draw_on_screen` freehand strokes.
struct DrawPoint: Codable, Equatable, Sendable {
    let x: Double
    let y: Double
}

/// Pure-Swift SVG path command parsed from an `svg_path` `d` string (`M/m`, `L/l`, `H/h`, `V/v`, `Q/q`, `C/c`, `Z/z`).
enum SvgPathCommand: Equatable, Sendable {
    case moveTo(x: Double, y: Double, relative: Bool)
    case lineTo(x: Double, y: Double, relative: Bool)
    case horizontalLineTo(x: Double, relative: Bool)
    case verticalLineTo(y: Double, relative: Bool)
    case quadCurveTo(cx: Double, cy: Double, x: Double, y: Double, relative: Bool)
    case cubicCurveTo(c1x: Double, c1y: Double, c2x: Double, c2y: Double, x: Double, y: Double, relative: Bool)
    case closePath
}

/// A single vector or freehand drawing primitive rendered by `VisualOverlayStageView` for `preset == .draw`.
struct DrawShape: Identifiable, Equatable, Sendable {
    let id: String
    let type: String
    let points: [DrawPoint]
    let x1: Double
    let y1: Double
    let x2: Double
    let y2: Double
    let rx: Double
    let ry: Double
    let cornerRadius: Double
    let curve: Double
    let text: String
    let label: String
    let color: String
    let strokeWidth: Double
    let smooth: Bool
    let closed: Bool
    let fill: Bool
    let dashed: Bool
    let badge: Bool
    let textSize: Double
    let svgPath: String
    let target: String
    let fromTarget: String
    let toTarget: String

    init(
        id: String = "shp_\(UUID().uuidString.prefix(8))",
        type: String,
        points: [DrawPoint] = [],
        x1: Double = 0.0,
        y1: Double = 0.0,
        x2: Double = 0.0,
        y2: Double = 0.0,
        rx: Double = 0.0,
        ry: Double = 0.0,
        cornerRadius: Double = 10.0,
        curve: Double = 0.0,
        text: String = "",
        label: String = "",
        color: String = "",
        strokeWidth: Double = 3.0,
        smooth: Bool = true,
        closed: Bool = false,
        fill: Bool = false,
        dashed: Bool = false,
        badge: Bool = true,
        textSize: Double = 14.0,
        svgPath: String = "",
        target: String = "",
        fromTarget: String = "",
        toTarget: String = ""
    ) {
        self.id = id
        self.type = type
        self.points = points
        self.x1 = x1
        self.y1 = y1
        self.x2 = x2
        self.y2 = y2
        self.rx = rx
        self.ry = ry
        self.cornerRadius = cornerRadius
        self.curve = curve
        self.text = text
        self.label = label
        self.color = color
        self.strokeWidth = strokeWidth
        self.smooth = smooth
        self.closed = closed
        self.fill = fill
        self.dashed = dashed
        self.badge = badge
        self.textSize = textSize
        self.svgPath = svgPath
        self.target = target
        self.fromTarget = fromTarget
        self.toTarget = toTarget
    }

    func withGeometry(
        x1: Double? = nil,
        y1: Double? = nil,
        x2: Double? = nil,
        y2: Double? = nil,
        rx: Double? = nil,
        ry: Double? = nil
    ) -> DrawShape {
        DrawShape(
            id: id,
            type: type,
            points: points,
            x1: x1 ?? self.x1,
            y1: y1 ?? self.y1,
            x2: x2 ?? self.x2,
            y2: y2 ?? self.y2,
            rx: rx ?? self.rx,
            ry: ry ?? self.ry,
            cornerRadius: cornerRadius,
            curve: curve,
            text: text,
            label: label,
            color: color,
            strokeWidth: strokeWidth,
            smooth: smooth,
            closed: closed,
            fill: fill,
            dashed: dashed,
            badge: badge,
            textSize: textSize,
            svgPath: svgPath,
            target: target,
            fromTarget: fromTarget,
            toTarget: toTarget
        )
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
    let html: String
    let shapes: [DrawShape]
    let cardWidth: Double
    let cardHeight: Double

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
        attachToSharedImage: Bool = false,
        html: String = "",
        shapes: [DrawShape] = [],
        cardWidth: Double = 420,
        cardHeight: Double = 360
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
        self.html = html
        self.shapes = shapes
        self.cardWidth = max(240.0, min(920.0, cardWidth))
        self.cardHeight = max(140.0, min(720.0, cardHeight))
    }
}

/// Builds a sandboxed offline Stark HTML document for `preset == .custom` HUD cards.
enum VisualOverlayHtmlBuilder {
    static let strictOfflineCsp =
        "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:"

    static func wrapCustomHtml(rawHtml: String, accentHex: String) -> String {
        let cleaned = VisualOverlayParser.stripCodeFences(rawHtml).trimmingCharacters(in: .whitespacesAndNewlines)
        let safeAccent = sanitizeHexColor(accentHex, fallback: "#F0B44C")
        let accentSoft = rgbaSoft(fromHex: safeAccent, alpha: 0.18)

        let headInjection = """
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
        <meta http-equiv="Content-Security-Policy" content="\(strictOfflineCsp)">
        <style id="jarvis-stark-theme">
        :root {
            --accent: \(safeAccent);
            --accent-soft: \(accentSoft);
            --text: rgba(255, 255, 255, 0.94);
            --muted: rgba(255, 255, 255, 0.64);
            --border: rgba(255, 255, 255, 0.14);
        }
        *, *::before, *::after { box-sizing: border-box; }
        html, body {
            margin: 0;
            padding: 0;
            width: 100%;
            min-height: 100%;
            background: transparent;
            color: var(--text);
            font-family: -apple-system, BlinkMacSystemFont, "SF Pro Display", "SF Pro Text", "Segoe UI", system-ui, sans-serif;
            font-size: 13px;
            line-height: 1.45;
            -webkit-font-smoothing: antialiased;
            overflow-x: hidden;
        }
        .jarvis-custom-stage {
            width: 100%;
            padding: 4px 2px;
        }
        svg, canvas, img {
            max-width: 100%;
            height: auto;
            display: block;
        }
        table {
            width: 100%;
            border-collapse: collapse;
            font-size: 12px;
        }
        th, td {
            padding: 6px 8px;
            border-bottom: 1px solid var(--border);
            text-align: left;
            color: var(--text);
        }
        th {
            color: var(--accent);
            font-weight: 600;
            text-transform: uppercase;
            font-size: 10px;
            letter-spacing: 0.08em;
        }
        code, pre {
            font-family: ui-monospace, "SF Mono", Menlo, monospace;
            background: rgba(255, 255, 255, 0.06);
            border: 1px solid var(--border);
            border-radius: 6px;
        }
        pre {
            padding: 8px 10px;
            overflow-x: auto;
        }
        code {
            padding: 1px 4px;
        }
        button {
            background: var(--accent-soft);
            color: var(--text);
            border: 1px solid var(--accent);
            border-radius: 8px;
            padding: 5px 10px;
            font: inherit;
            cursor: pointer;
        }
        </style>
        """

        let lower = cleaned.lowercased()
        if lower.contains("<html") || lower.contains("<!doctype") {
            if let headRange = cleaned.range(of: "<head[^>]*>", options: [.regularExpression, .caseInsensitive]) {
                var patched = cleaned
                patched.insert(contentsOf: "\n\(headInjection)\n", at: headRange.upperBound)
                return patched
            }
            if let htmlRange = cleaned.range(of: "<html[^>]*>", options: [.regularExpression, .caseInsensitive]) {
                var patched = cleaned
                patched.insert(contentsOf: "\n<head>\n\(headInjection)\n</head>\n", at: htmlRange.upperBound)
                return patched
            }
            return "<head>\n\(headInjection)\n</head>\n\(cleaned)"
        }

        return """
        <!DOCTYPE html>
        <html>
        <head>
        \(headInjection)
        </head>
        <body>
        <div class="jarvis-custom-stage">
        \(cleaned)
        </div>
        </body>
        </html>
        """
    }

    static func sanitizeHexColor(_ raw: String, fallback: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let stripped = trimmed.hasPrefix("#") ? String(trimmed.dropFirst()) : trimmed
        let hexChars = CharacterSet(charactersIn: "0123456789abcdefABCDEF")
        guard !stripped.isEmpty,
              stripped.unicodeScalars.allSatisfy({ (scalar: UnicodeScalar) -> Bool in hexChars.contains(scalar) }) else {
            return fallback
        }
        if stripped.count == 6 {
            return "#\(stripped.uppercased())"
        }
        if stripped.count == 3 {
            let expanded: String = stripped.map { (ch: Character) -> String in "\(ch)\(ch)" }.joined()
            return "#\(expanded.uppercased())"
        }
        return fallback
    }

    private static func rgbaSoft(fromHex hex: String, alpha: Double) -> String {
        let clean = hex.hasPrefix("#") ? String(hex.dropFirst()) : hex
        guard clean.count == 6, let value = UInt64(clean, radix: 16) else {
            return "rgba(240, 180, 76, \(alpha))"
        }
        let r = Int((value >> 16) & 0xFF)
        let g = Int((value >> 8) & 0xFF)
        let b = Int(value & 0xFF)
        return "rgba(\(r), \(g), \(b), \(alpha))"
    }
}

/// Normalized bounding box returned by Gemini Vision grounding (`0.0...1.0`).
struct GroundedVisionBox: Equatable, Sendable {
    let left01: Double
    let top01: Double
    let right01: Double
    let bottom01: Double
}

/// Tolerant parser for HUD card entries, Gemini Vision `box_2d` JSON, `draw_on_screen` shapes, and SVG paths.
enum VisualOverlayParser {
    private static let maxItems = 16
    static let maxDrawShapes = 48
    static let maxPointsPerStroke = 256
    static let maxSvgCommands = 512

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

    // MARK: - Draw Shape Parser (v5.5.0)

    static func parseDrawShapes(raw: String) -> [DrawShape] {
        let stripped = stripCodeFences(raw).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !stripped.isEmpty else { return [] }

        if let data = stripped.data(using: .utf8),
           let json = try? JSONSerialization.jsonObject(with: data) {
            return parseDrawShapesFromJsonObject(json)
        }

        // Tolerant bracket extraction if surrounded by stray prose
        if let firstBracket = stripped.firstIndex(of: "["),
           let lastBracket = stripped.lastIndex(of: "]"),
           firstBracket <= lastBracket {
            let slice = String(stripped[firstBracket...lastBracket])
            if let data = slice.data(using: .utf8),
               let json = try? JSONSerialization.jsonObject(with: data) {
                return parseDrawShapesFromJsonObject(json)
            }
        }
        if let firstBrace = stripped.firstIndex(of: "{"),
           let lastBrace = stripped.lastIndex(of: "}"),
           firstBrace <= lastBrace {
            let slice = String(stripped[firstBrace...lastBrace])
            if let data = slice.data(using: .utf8),
               let json = try? JSONSerialization.jsonObject(with: data) {
                return parseDrawShapesFromJsonObject(json)
            }
        }

        return []
    }

    static func parseDrawShapesFromJsonObject(_ json: Any) -> [DrawShape] {
        if let array = json as? [Any] {
            return parseDrawShapeArray(array)
        }
        if let dict = json as? [String: Any] {
            if let shapesArr = dict["shapes"] as? [Any] {
                return parseDrawShapeArray(shapesArr)
            }
            if let itemsArr = dict["items"] as? [Any] {
                return parseDrawShapeArray(itemsArr)
            }
            return parseDrawShapeArray([dict])
        }
        return []
    }

    static func parseDrawShapeArray(_ array: [Any]) -> [DrawShape] {
        var shapes: [DrawShape] = []
        shapes.reserveCapacity(min(array.count, maxDrawShapes))

        for (index, entry) in array.enumerated() {
            if shapes.count >= maxDrawShapes { break }
            guard let dict = entry as? [String: Any] else { continue }
            if let shape = parseSingleDrawShape(dict, index: index) {
                shapes.append(shape)
            }
        }
        return shapes
    }

    private static func parseSingleDrawShape(_ dict: [String: Any], index: Int) -> DrawShape? {
        let rawType = firstString(in: dict, keys: ["type", "shape", "kind"])
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")

        let svgPathRaw = firstString(in: dict, keys: ["svg_path", "svgPath", "d", "path"])
        let hasPoints = (dict["points"] as? [Any]) != nil
        let explicitText = firstString(in: dict, keys: ["text", "content"])
        let label = firstString(in: dict, keys: ["label", "title", "caption"])

        let normalizedType: String
        switch rawType {
        case "freehand", "stroke", "polyline", "sketch", "pen", "doodle":
            normalizedType = "freehand"
        case "line", "segment":
            normalizedType = "line"
        case "arrow", "pointer", "vector":
            normalizedType = "arrow"
        case "rect", "rectangle", "box", "square", "highlight":
            normalizedType = "rect"
        case "circle", "ellipse", "oval", "ring", "dot":
            normalizedType = "circle"
        case "text", "label", "caption", "note", "badge":
            normalizedType = "text"
        case "svg_path", "svg", "svgpath":
            normalizedType = "svg_path"
        case "":
            if !svgPathRaw.isEmpty {
                normalizedType = "svg_path"
            } else if hasPoints {
                normalizedType = "freehand"
            } else if !explicitText.isEmpty {
                normalizedType = "text"
            } else {
                normalizedType = "rect"
            }
        default:
            return nil
        }

        let shapeId = firstString(in: dict, keys: ["id"]).isEmpty
            ? "shp_\(index)_\(UUID().uuidString.prefix(6))"
            : firstString(in: dict, keys: ["id"])
        let color = firstString(in: dict, keys: ["color", "stroke", "stroke_color", "accent_color", "accent"])
        let strokeRaw = firstDouble(in: dict, keys: ["stroke_width", "strokeWidth", "thickness", "line_width"])
        let strokeWidth = max(1.0, min(24.0, strokeRaw ?? 3.0))
        let smooth = optionalBool(in: dict, key: "smooth") ?? true
        let closed = optionalBool(in: dict, key: "closed") ?? optionalBool(in: dict, key: "close") ?? false
        let fill = optionalBool(in: dict, key: "fill") ?? optionalBool(in: dict, key: "filled") ?? false
        let dashed = optionalBool(in: dict, key: "dashed") ?? optionalBool(in: dict, key: "dash") ?? false
        let badge = optionalBool(in: dict, key: "badge") ?? true
        let textSizeRaw = firstDouble(in: dict, keys: ["text_size", "textSize", "font_size", "fontSize"])
        let textSize = max(9.0, min(48.0, textSizeRaw ?? 14.0))
        let cornerRaw = firstDouble(in: dict, keys: ["corner_radius", "cornerRadius", "rx_px"])
        let cornerRadius = max(0.0, min(48.0, cornerRaw ?? 10.0))
        let curveRaw = firstDouble(in: dict, keys: ["curve", "bend", "arc"]) ?? 0.0
        let curveScaled = abs(curveRaw) > 1.0 ? (curveRaw / 100.0) : curveRaw
        let curve = max(-0.6, min(0.6, curveScaled))

        let target = firstString(in: dict, keys: ["target"])
        let fromTarget = firstString(in: dict, keys: ["from_target", "fromTarget", "start_target", "startTarget"])
        let toTarget = firstString(in: dict, keys: ["to_target", "toTarget", "end_target", "endTarget"])

        switch normalizedType {
        case "freehand":
            guard let rawPoints = dict["points"] as? [Any] else { return nil }
            let rawPairs = extractPointPairs(from: rawPoints, cap: maxPointsPerStroke)
            guard rawPairs.count >= 2 else { return nil }
            var maxCoord = 0.0
            for pair in rawPairs {
                maxCoord = max(maxCoord, max(abs(pair.0), abs(pair.1)))
            }
            let scale: Double = maxCoord > 1.0 ? 1000.0 : 1.0
            let points: [DrawPoint] = rawPairs.map { (pair: (Double, Double)) -> DrawPoint in
                DrawPoint(x: clamp01(pair.0 / scale), y: clamp01(pair.1 / scale))
            }
            var minX = 1.0
            var minY = 1.0
            var maxX = 0.0
            var maxY = 0.0
            for pt in points {
                minX = min(minX, pt.x)
                minY = min(minY, pt.y)
                maxX = max(maxX, pt.x)
                maxY = max(maxY, pt.y)
            }
            return DrawShape(
                id: shapeId,
                type: "freehand",
                points: points,
                x1: minX,
                y1: minY,
                x2: maxX,
                y2: maxY,
                cornerRadius: cornerRadius,
                curve: curve,
                text: explicitText,
                label: label,
                color: color,
                strokeWidth: strokeWidth,
                smooth: smooth,
                closed: closed,
                fill: fill,
                dashed: dashed,
                badge: badge,
                textSize: textSize,
                target: target,
                fromTarget: fromTarget,
                toTarget: toTarget
            )

        case "line", "arrow":
            let endpoints = extractEndpoints(from: dict)
            let hasExplicitCoords = endpoints != nil
            if !hasExplicitCoords && target.isEmpty && fromTarget.isEmpty && toTarget.isEmpty {
                return nil
            }
            let x1: Double
            let y1: Double
            let x2: Double
            let y2: Double
            if let ep = endpoints {
                let maxCoord = max(max(abs(ep.0), abs(ep.1)), max(abs(ep.2), abs(ep.3)))
                let scale: Double = maxCoord > 1.0 ? 1000.0 : 1.0
                x1 = clamp01(ep.0 / scale)
                y1 = clamp01(ep.1 / scale)
                x2 = clamp01(ep.2 / scale)
                y2 = clamp01(ep.3 / scale)
            } else {
                x1 = 0.20
                y1 = 0.30
                x2 = 0.72
                y2 = 0.55
            }
            return DrawShape(
                id: shapeId,
                type: normalizedType,
                x1: x1,
                y1: y1,
                x2: x2,
                y2: y2,
                cornerRadius: cornerRadius,
                curve: curve,
                text: explicitText,
                label: label,
                color: color,
                strokeWidth: strokeWidth,
                smooth: smooth,
                closed: closed,
                fill: fill,
                dashed: dashed,
                badge: badge,
                textSize: textSize,
                target: target,
                fromTarget: fromTarget,
                toTarget: toTarget
            )

        case "rect":
            if let box = extractBox2d(from: dict) {
                return DrawShape(
                    id: shapeId,
                    type: "rect",
                    x1: box.left01,
                    y1: box.top01,
                    x2: box.right01,
                    y2: box.bottom01,
                    cornerRadius: cornerRadius,
                    text: explicitText,
                    label: label,
                    color: color,
                    strokeWidth: strokeWidth,
                    fill: fill,
                    dashed: dashed,
                    badge: badge,
                    textSize: textSize,
                    target: target,
                    fromTarget: fromTarget,
                    toTarget: toTarget
                )
            }

            let rawX1 = firstDouble(in: dict, keys: ["x1", "left"])
            let rawY1 = firstDouble(in: dict, keys: ["y1", "top"])
            let rawX2 = firstDouble(in: dict, keys: ["x2", "right"])
            let rawY2 = firstDouble(in: dict, keys: ["y2", "bottom"])

            var left01 = 0.25
            var top01 = 0.30
            var right01 = 0.75
            var bottom01 = 0.60

            if let rx1 = rawX1, let ry1 = rawY1, let rx2 = rawX2, let ry2 = rawY2 {
                let maxCoord = max(max(abs(rx1), abs(ry1)), max(abs(rx2), abs(ry2)))
                let scale: Double = maxCoord > 1.0 ? 1000.0 : 1.0
                left01 = clamp01(min(rx1, rx2) / scale)
                right01 = clamp01(max(rx1, rx2) / scale)
                top01 = clamp01(min(ry1, ry2) / scale)
                bottom01 = clamp01(max(ry1, ry2) / scale)
            } else if let cx = asDouble(dict["cx"]), let cy = asDouble(dict["cy"]) {
                let rw = firstDouble(in: dict, keys: ["width", "w"])
                let rh = firstDouble(in: dict, keys: ["height", "h"])
                let maxCoord = max(max(abs(cx), abs(cy)), max(abs(rw ?? 0.0), abs(rh ?? 0.0)))
                let scale: Double = maxCoord > 1.0 ? 1000.0 : 1.0
                let cx01 = clamp01(cx / scale)
                let cy01 = clamp01(cy / scale)
                let w01 = rw.map { (v: Double) -> Double in max(0.02, min(0.98, abs(v) / scale)) } ?? 0.24
                let h01 = rh.map { (v: Double) -> Double in max(0.02, min(0.98, abs(v) / scale)) } ?? 0.16
                left01 = clamp01(cx01 - w01 * 0.5)
                right01 = clamp01(cx01 + w01 * 0.5)
                top01 = clamp01(cy01 - h01 * 0.5)
                bottom01 = clamp01(cy01 + h01 * 0.5)
            } else if let xVal = asDouble(dict["x"]), let yVal = asDouble(dict["y"]) {
                let rw = firstDouble(in: dict, keys: ["width", "w"])
                let rh = firstDouble(in: dict, keys: ["height", "h"])
                let maxCoord = max(max(abs(xVal), abs(yVal)), max(abs(rw ?? 0.0), abs(rh ?? 0.0)))
                let scale: Double = maxCoord > 1.0 ? 1000.0 : 1.0
                let x01 = clamp01(xVal / scale)
                let y01 = clamp01(yVal / scale)
                let w01 = rw.map { (v: Double) -> Double in max(0.02, min(0.98, abs(v) / scale)) } ?? 0.24
                let h01 = rh.map { (v: Double) -> Double in max(0.02, min(0.98, abs(v) / scale)) } ?? 0.16
                left01 = x01
                top01 = y01
                right01 = clamp01(x01 + w01)
                bottom01 = clamp01(y01 + h01)
            } else if target.isEmpty {
                return nil
            }

            return DrawShape(
                id: shapeId,
                type: "rect",
                x1: left01,
                y1: top01,
                x2: right01,
                y2: bottom01,
                cornerRadius: cornerRadius,
                text: explicitText,
                label: label,
                color: color,
                strokeWidth: strokeWidth,
                fill: fill,
                dashed: dashed,
                badge: badge,
                textSize: textSize,
                target: target,
                fromTarget: fromTarget,
                toTarget: toTarget
            )

        case "circle":
            if let box = extractBox2d(from: dict) {
                let cx = (box.left01 + box.right01) * 0.5
                let cy = (box.top01 + box.bottom01) * 0.5
                let rxVal = max(0.02, (box.right01 - box.left01) * 0.5)
                let ryVal = max(0.02, (box.bottom01 - box.top01) * 0.5)
                return DrawShape(
                    id: shapeId,
                    type: "circle",
                    x1: cx,
                    y1: cy,
                    x2: clamp01(cx + rxVal),
                    y2: clamp01(cy + ryVal),
                    rx: rxVal,
                    ry: ryVal,
                    text: explicitText,
                    label: label,
                    color: color,
                    strokeWidth: strokeWidth,
                    fill: fill,
                    dashed: dashed,
                    badge: badge,
                    textSize: textSize,
                    target: target,
                    fromTarget: fromTarget,
                    toTarget: toTarget
                )
            }

            let rawCx = firstDouble(in: dict, keys: ["cx", "x", "x1"])
            let rawCy = firstDouble(in: dict, keys: ["cy", "y", "y1"])
            let rawR = firstDouble(in: dict, keys: ["r", "radius"])
            let rawRx = asDouble(dict["rx"]) ?? rawR ?? firstDouble(in: dict, keys: ["width", "w"]).map { (v: Double) -> Double in v * 0.5 }
            let rawRy = asDouble(dict["ry"]) ?? rawR ?? firstDouble(in: dict, keys: ["height", "h"]).map { (v: Double) -> Double in v * 0.5 }

            if rawCx == nil && rawCy == nil && target.isEmpty {
                return nil
            }

            let cxRaw = rawCx ?? 500.0
            let cyRaw = rawCy ?? 500.0
            let maxCoord = max(max(abs(cxRaw), abs(cyRaw)), max(abs(rawRx ?? 0.0), abs(rawRy ?? 0.0)))
            let scale: Double = maxCoord > 1.0 ? 1000.0 : 1.0
            let cx01 = clamp01(cxRaw / scale)
            let cy01 = clamp01(cyRaw / scale)
            let rx01 = rawRx.map { (v: Double) -> Double in max(0.015, min(0.5, abs(v) / scale)) } ?? 0.08
            let ry01 = rawRy.map { (v: Double) -> Double in max(0.015, min(0.5, abs(v) / scale)) } ?? rx01

            return DrawShape(
                id: shapeId,
                type: "circle",
                x1: cx01,
                y1: cy01,
                x2: clamp01(cx01 + rx01),
                y2: clamp01(cy01 + ry01),
                rx: rx01,
                ry: ry01,
                text: explicitText,
                label: label,
                color: color,
                strokeWidth: strokeWidth,
                fill: fill,
                dashed: dashed,
                badge: badge,
                textSize: textSize,
                target: target,
                fromTarget: fromTarget,
                toTarget: toTarget
            )

        case "text":
            let displayText = !explicitText.isEmpty ? explicitText : label
            guard !displayText.isEmpty else { return nil }
            var x01 = 0.50
            var y01 = 0.22
            if let box = extractBox2d(from: dict) {
                x01 = (box.left01 + box.right01) * 0.5
                y01 = (box.top01 + box.bottom01) * 0.5
            } else if let rx = firstDouble(in: dict, keys: ["x", "x1"]), let ry = firstDouble(in: dict, keys: ["y", "y1"]) {
                let maxCoord = max(abs(rx), abs(ry))
                let scale: Double = maxCoord > 1.0 ? 1000.0 : 1.0
                x01 = clamp01(rx / scale)
                y01 = clamp01(ry / scale)
            }
            return DrawShape(
                id: shapeId,
                type: "text",
                x1: x01,
                y1: y01,
                text: displayText,
                label: label,
                color: color,
                strokeWidth: strokeWidth,
                fill: fill,
                dashed: dashed,
                badge: badge,
                textSize: textSize,
                target: target,
                fromTarget: fromTarget,
                toTarget: toTarget
            )

        case "svg_path":
            guard !svgPathRaw.isEmpty, !parseSvgPathCommands(svgPathRaw).isEmpty else { return nil }
            return DrawShape(
                id: shapeId,
                type: "svg_path",
                text: explicitText,
                label: label,
                color: color,
                strokeWidth: strokeWidth,
                closed: closed,
                fill: fill,
                dashed: dashed,
                badge: badge,
                textSize: textSize,
                svgPath: svgPathRaw,
                target: target,
                fromTarget: fromTarget,
                toTarget: toTarget
            )

        default:
            return nil
        }
    }

    private static func extractPointPairs(from rawPoints: [Any], cap: Int) -> [(Double, Double)] {
        var pairs: [(Double, Double)] = []
        pairs.reserveCapacity(min(rawPoints.count, cap))
        for item in rawPoints {
            if pairs.count >= cap { break }
            if let arr = item as? [Any], arr.count >= 2,
               let x = asDouble(arr[0]), let y = asDouble(arr[1]) {
                pairs.append((x, y))
            } else if let obj = item as? [String: Any],
                      let x = asDouble(obj["x"]), let y = asDouble(obj["y"]) {
                pairs.append((x, y))
            }
        }
        return pairs
    }

    private static func extractEndpoints(from dict: [String: Any]) -> (Double, Double, Double, Double)? {
        if let x1 = asDouble(dict["x1"]),
           let y1 = asDouble(dict["y1"]),
           let x2 = asDouble(dict["x2"]),
           let y2 = asDouble(dict["y2"]) {
            return (x1, y1, x2, y2)
        }
        if let fromPt = firstPoint(in: dict, keys: ["from", "start"]),
           let toPt = firstPoint(in: dict, keys: ["to", "end"]) {
            return (fromPt.0, fromPt.1, toPt.0, toPt.1)
        }
        if let pts = dict["points"] as? [Any] {
            let pairs = extractPointPairs(from: pts, cap: 2)
            if pairs.count >= 2 {
                return (pairs[0].0, pairs[0].1, pairs[1].0, pairs[1].1)
            }
        }
        return nil
    }

    private static func firstPoint(in dict: [String: Any], keys: [String]) -> (Double, Double)? {
        for key in keys {
            if let pt = extractSinglePoint(dict[key]) {
                return pt
            }
        }
        return nil
    }

    private static func firstDouble(in dict: [String: Any], keys: [String]) -> Double? {
        for key in keys {
            if let val = asDouble(dict[key]) {
                return val
            }
        }
        return nil
    }

    private static func extractSinglePoint(_ raw: Any?) -> (Double, Double)? {
        if let arr = raw as? [Any], arr.count >= 2,
           let x = asDouble(arr[0]), let y = asDouble(arr[1]) {
            return (x, y)
        }
        if let obj = raw as? [String: Any],
           let x = asDouble(obj["x"]), let y = asDouble(obj["y"]) {
            return (x, y)
        }
        return nil
    }

    private static func extractBox2d(from dict: [String: Any]) -> GroundedVisionBox? {
        let boxRaw = (dict["box_2d"] as? [Any]) ?? (dict["box2d"] as? [Any]) ?? (dict["bbox"] as? [Any])
        guard let coords = boxRaw, coords.count >= 4 else { return nil }
        let nums: [Double] = coords.prefix(4).compactMap { (item: Any) -> Double? in
            asDouble(item)
        }
        guard nums.count == 4 else { return nil }
        let ymin = nums[0]
        let xmin = nums[1]
        let ymax = nums[2]
        let xmax = nums[3]
        let maxCoord = max(max(abs(ymin), abs(xmin)), max(abs(ymax), abs(xmax)))
        let scale: Double = (maxCoord > 0.0 && maxCoord <= 1.0) ? 1.0 : 1000.0
        return GroundedVisionBox(
            left01: clamp01(min(xmin, xmax) / scale),
            top01: clamp01(min(ymin, ymax) / scale),
            right01: clamp01(max(xmin, xmax) / scale),
            bottom01: clamp01(max(ymin, ymax) / scale)
        )
    }

    // MARK: - Pure-Swift SVG Path Parser (M/m, L/l, H/h, V/v, Q/q, C/c, Z/z)

    static func parseSvgPathCommands(_ d: String) -> [SvgPathCommand] {
        let chars = Array(d)
        let count = chars.count
        var i = 0
        var commands: [SvgPathCommand] = []
        var activeCmd: Character? = nil

        func skipSeparators() {
            while i < count {
                let c = chars[i]
                if c == " " || c == "\t" || c == "\n" || c == "\r" || c == "," {
                    i += 1
                } else {
                    break
                }
            }
        }

        func isDigit(_ c: Character) -> Bool {
            guard let v = c.asciiValue else { return false }
            return v >= 48 && v <= 57
        }

        func readNumber() -> Double? {
            skipSeparators()
            guard i < count else { return nil }
            let start = i
            var hasDigits = false
            var hasDot = false

            if chars[i] == "+" || chars[i] == "-" {
                i += 1
            }
            while i < count {
                let c = chars[i]
                if isDigit(c) {
                    hasDigits = true
                    i += 1
                } else if c == "." && !hasDot {
                    hasDot = true
                    i += 1
                } else {
                    break
                }
            }
            guard hasDigits else {
                i = start
                return nil
            }
            // Optional exponent (e.g. 1e-3, 2.5E+2)
            if i < count && (chars[i] == "e" || chars[i] == "E") {
                let expStart = i
                i += 1
                if i < count && (chars[i] == "+" || chars[i] == "-") {
                    i += 1
                }
                var expDigits = false
                while i < count && isDigit(chars[i]) {
                    expDigits = true
                    i += 1
                }
                if !expDigits {
                    i = expStart
                }
            }

            let token = String(chars[start..<i])
            guard let value = Double(token), value.isFinite else {
                i = start
                return nil
            }
            return value
        }

        func isLetter(_ c: Character) -> Bool {
            guard let v = c.asciiValue else { return false }
            return (v >= 65 && v <= 90) || (v >= 97 && v <= 122)
        }

        while i < count && commands.count < maxSvgCommands {
            skipSeparators()
            guard i < count else { break }

            let ch = chars[i]
            if isLetter(ch) {
                activeCmd = ch
                i += 1
                if ch == "Z" || ch == "z" {
                    commands.append(.closePath)
                    activeCmd = nil
                    continue
                }
            }

            guard let cmd = activeCmd else {
                i += 1
                continue
            }

            switch cmd {
            case "M", "m":
                guard let x = readNumber(), let y = readNumber() else {
                    activeCmd = nil
                    continue
                }
                let rel = (cmd == "m")
                commands.append(.moveTo(x: x, y: y, relative: rel))
                // SVG spec: subsequent coordinate pairs after M/m are implicit L/l
                activeCmd = rel ? "l" : "L"

            case "L", "l":
                guard let x = readNumber(), let y = readNumber() else {
                    activeCmd = nil
                    continue
                }
                commands.append(.lineTo(x: x, y: y, relative: cmd == "l"))

            case "H", "h":
                guard let x = readNumber() else {
                    activeCmd = nil
                    continue
                }
                commands.append(.horizontalLineTo(x: x, relative: cmd == "h"))

            case "V", "v":
                guard let y = readNumber() else {
                    activeCmd = nil
                    continue
                }
                commands.append(.verticalLineTo(y: y, relative: cmd == "v"))

            case "Q", "q":
                guard let cx = readNumber(),
                      let cy = readNumber(),
                      let x = readNumber(),
                      let y = readNumber() else {
                    activeCmd = nil
                    continue
                }
                commands.append(.quadCurveTo(cx: cx, cy: cy, x: x, y: y, relative: cmd == "q"))

            case "C", "c":
                guard let c1x = readNumber(),
                      let c1y = readNumber(),
                      let c2x = readNumber(),
                      let c2y = readNumber(),
                      let x = readNumber(),
                      let y = readNumber() else {
                    activeCmd = nil
                    continue
                }
                commands.append(.cubicCurveTo(
                    c1x: c1x,
                    c1y: c1y,
                    c2x: c2x,
                    c2y: c2y,
                    x: x,
                    y: y,
                    relative: cmd == "c"
                ))

            default:
                // Skip unsupported SVG command parameters safely until the next command letter
                if readNumber() == nil {
                    activeCmd = nil
                }
            }
        }

        return commands
    }

    // MARK: - Multi-Target Vision Grounding Parser & Applier

    static func parseMultiTargetVisionBoxes(raw: String) -> [String: GroundedVisionBox] {
        let stripped = stripCodeFences(raw).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !stripped.isEmpty else { return [:] }

        let candidateJson: String
        if let firstBrace = stripped.firstIndex(of: "{"),
           let lastBrace = stripped.lastIndex(of: "}"),
           firstBrace <= lastBrace {
            candidateJson = String(stripped[firstBrace...lastBrace])
        } else if let firstBracket = stripped.firstIndex(of: "["),
                  let lastBracket = stripped.lastIndex(of: "]"),
                  firstBracket <= lastBracket {
            candidateJson = String(stripped[firstBracket...lastBracket])
        } else {
            candidateJson = stripped
        }

        guard let data = candidateJson.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) else {
            return [:]
        }

        var result: [String: GroundedVisionBox] = [:]

        func record(key: String, entry: [String: Any]) {
            let cleanKey = key.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            guard !cleanKey.isEmpty else { return }
            if optionalBool(in: entry, key: "found") == false { return }
            if let box = extractBox2d(from: entry) {
                result[cleanKey] = box
            }
        }

        if let dict = json as? [String: Any] {
            if let targetsDict = dict["targets"] as? [String: Any] {
                for (k, v) in targetsDict {
                    if let sub = v as? [String: Any] {
                        record(key: k, entry: sub)
                    } else if let coords = v as? [Any], coords.count >= 4,
                              let box = extractBox2d(from: ["box_2d": coords]) {
                        result[k.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()] = box
                    }
                }
            } else if let targetsArr = dict["targets"] as? [Any] {
                for item in targetsArr {
                    if let sub = item as? [String: Any] {
                        let k = firstString(in: sub, keys: ["target", "name", "label"])
                        record(key: k, entry: sub)
                    }
                }
            } else {
                for (k, v) in dict {
                    if let sub = v as? [String: Any] {
                        record(key: k, entry: sub)
                    }
                }
            }
        } else if let arr = json as? [Any] {
            for item in arr {
                if let sub = item as? [String: Any] {
                    let k = firstString(in: sub, keys: ["target", "name", "label"])
                    record(key: k, entry: sub)
                }
            }
        }

        return result
    }

    static func applyGroundedBoxes(
        shapes: [DrawShape],
        boxes: [String: GroundedVisionBox]
    ) -> (shapes: [DrawShape], resolvedCount: Int) {
        guard !boxes.isEmpty else { return (shapes, 0) }
        var resolvedCount = 0

        func lookup(_ key: String) -> GroundedVisionBox? {
            let norm = key.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            guard !norm.isEmpty else { return nil }
            return boxes[norm]
        }

        let updated: [DrawShape] = shapes.map { (shape: DrawShape) -> DrawShape in
            switch shape.type {
            case "rect":
                if let box = lookup(shape.target) {
                    resolvedCount += 1
                    return shape.withGeometry(
                        x1: box.left01,
                        y1: box.top01,
                        x2: max(box.left01 + 0.03, box.right01),
                        y2: max(box.top01 + 0.03, box.bottom01)
                    )
                }
                return shape

            case "circle":
                if let box = lookup(shape.target) {
                    resolvedCount += 1
                    let cx = (box.left01 + box.right01) * 0.5
                    let cy = (box.top01 + box.bottom01) * 0.5
                    let rxVal = max(0.03, (box.right01 - box.left01) * 0.54)
                    let ryVal = max(0.03, (box.bottom01 - box.top01) * 0.54)
                    return shape.withGeometry(
                        x1: cx,
                        y1: cy,
                        x2: clamp01(cx + rxVal),
                        y2: clamp01(cy + ryVal),
                        rx: rxVal,
                        ry: ryVal
                    )
                }
                return shape

            case "text":
                if let box = lookup(shape.target) {
                    resolvedCount += 1
                    let cx = (box.left01 + box.right01) * 0.5
                    let topAnchor = box.top01 > 0.12 ? (box.top01 - 0.045) : min(0.94, box.bottom01 + 0.045)
                    return shape.withGeometry(x1: cx, y1: clamp01(topAnchor))
                }
                return shape

            case "arrow", "line":
                var nx1 = shape.x1
                var ny1 = shape.y1
                var nx2 = shape.x2
                var ny2 = shape.y2
                var hit = false
                let fromBox = lookup(shape.fromTarget)
                let toBox = lookup(shape.toTarget) ?? lookup(shape.target)
                if let fb = fromBox {
                    nx1 = (fb.left01 + fb.right01) * 0.5
                    ny1 = (fb.top01 + fb.bottom01) * 0.5
                    hit = true
                }
                if let tb = toBox {
                    nx2 = (tb.left01 + tb.right01) * 0.5
                    ny2 = (tb.top01 + tb.bottom01) * 0.5
                    if fromBox == nil && shape.fromTarget.isEmpty && abs(nx1 - 0.20) < 0.001 && abs(ny1 - 0.30) < 0.001 {
                        // Place a clean lead-in origin pointing towards the resolved target
                        let dx = nx2 > 0.5 ? -0.18 : 0.18
                        let dy = ny2 > 0.35 ? -0.14 : 0.14
                        nx1 = clamp01(nx2 + dx)
                        ny1 = clamp01(ny2 + dy)
                    }
                    hit = true
                }
                if hit {
                    resolvedCount += 1
                    return shape.withGeometry(x1: nx1, y1: ny1, x2: nx2, y2: ny2)
                }
                return shape

            default:
                return shape
            }
        }

        return (updated, resolvedCount)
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

    static func stripCodeFences(_ raw: String) -> String {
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

    static func collectShapeTargets(_ shapes: [DrawShape]) -> [String] {
        var seen = Set<String>()
        var ordered: [String] = []
        for shape in shapes {
            let candidates = [shape.target, shape.fromTarget, shape.toTarget]
            for raw in candidates {
                let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
                let key = clean.lowercased()
                if !clean.isEmpty && seen.insert(key).inserted {
                    ordered.append(clean)
                }
            }
        }
        return ordered
    }
}

/// Shared multi-target Vision grounding helper used by `DrawOnScreenTool` and `ShowVisualOverlayTool(preset="draw")`.
private enum DrawVisionGrounder {
    static func groundIfNeeded(
        shapes: [DrawShape],
        ctx: ToolRuntimeContext
    ) async -> (shapes: [DrawShape], attachToSharedImage: Bool, note: String, error: String?) {
        let sharedJpeg = ctx.sharedImageProvider()
        let targets = VisualOverlayParser.collectShapeTargets(shapes)
        guard !targets.isEmpty, let jpegData = sharedJpeg else {
            return (shapes, sharedJpeg != nil, "", nil)
        }

        let targetListText: String = targets.enumerated().map { (pair: (offset: Int, element: String)) -> String in
            "\(pair.offset + 1). \"\(pair.element)\""
        }.joined(separator: "\n")

        let visionPrompt = """
        Locate EVERY requested UI element or object on this image:
        \(targetListText)
        Return ONLY a valid JSON object matching this exact schema:
        {"targets": {"<exact target string>": {"found": true, "box_2d": [ymin, xmin, ymax, xmax]}}}
        Coordinates in box_2d MUST be integers from 0 to 1000 relative to the full image (ymin=top, xmin=left, ymax=bottom, xmax=right).
        For any target that is not visible, set {"found": false}.
        """
        let visionSystem = "You are J.A.R.V.I.S. precision multi-target visual grounding core. Output strictly raw JSON only, no markdown or extra text."

        do {
            let rawVision = try await ctx.geminiFactory().analyzeImage(
                jpegData: jpegData,
                prompt: visionPrompt,
                systemInstruction: visionSystem
            )
            if rawVision.lowercased().contains("api key") {
                return (shapes, true, "", rawVision)
            }
            let boxes = VisualOverlayParser.parseMultiTargetVisionBoxes(raw: rawVision)
            let applied = VisualOverlayParser.applyGroundedBoxes(shapes: shapes, boxes: boxes)
            let note = applied.resolvedCount > 0
                ? " (grounded \(applied.resolvedCount)/\(targets.count) target(s) on shared image)"
                : " (shared image preview)"
            return (applied.shapes, true, note, nil)
        } catch {
            return (shapes, true, "", "Vision grounding failed for draw targets: \(error.localizedDescription)")
        }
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

private enum VisualToolArgHelper {
    static func stringArg(_ args: [String: Any], _ key: String) -> String {
        ((args[key] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func boolArg(_ args: [String: Any], _ key: String, defaultValue: Bool) -> Bool {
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

    static func normalizePosition(_ raw: String) -> String {
        let lower = raw.lowercased().replacingOccurrences(of: "-", with: "_").replacingOccurrences(of: " ", with: "_")
        let valid: Set<String> = ["top_right", "top_left", "top_center", "bottom_right", "bottom_left", "center"]
        return valid.contains(lower) ? lower : "top_right"
    }

    static func normalizeAccent(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let lower = trimmed.lowercased()
        let valid: Set<String> = ["theme", "amber", "cyan", "emerald", "red", "white"]
        if valid.contains(lower) {
            return lower
        }
        let hexCheck = VisualOverlayHtmlBuilder.sanitizeHexColor(trimmed, fallback: "")
        if !hexCheck.isEmpty {
            return hexCheck
        }
        return "theme"
    }

    static func parseShapesArg(_ args: [String: Any]) -> [DrawShape] {
        if let directArray = args["shapes_json"] as? [Any] {
            return VisualOverlayParser.parseDrawShapeArray(directArray)
        }
        if let directShapes = args["shapes"] as? [Any] {
            return VisualOverlayParser.parseDrawShapeArray(directShapes)
        }
        if let directDict = args["shapes_json"] as? [String: Any] {
            return VisualOverlayParser.parseDrawShapesFromJsonObject(directDict)
        }
        let rawStr = stringArg(args, "shapes_json")
        if !rawStr.isEmpty {
            return VisualOverlayParser.parseDrawShapes(raw: rawStr)
        }
        let fallbackStr = stringArg(args, "shapes")
        if !fallbackStr.isEmpty {
            return VisualOverlayParser.parseDrawShapes(raw: fallbackStr)
        }
        return []
    }
}

/// Projects a Stark holographic visual overlay (`custom`, `timeline`, `bullet_points`, `steps`, `stats`, `highlight`, `circle`, `callout`, `draw`).
struct ShowVisualOverlayTool: JarvisTool {
    private let overlayStore: VisualOverlayStore

    init(store: VisualOverlayStore) {
        self.overlayStore = store
    }

    let spec = ToolSpec(
        name: "show_visual_overlay",
        description: "Projects a Stark holographic visual overlay over J.A.R.V.I.S. or a shared screenshot/photo. Use preset='custom' with 'html' or 'svg' to build bespoke self-made diagrams, charts, tables, gauges, or interactive offline widgets inside a Stark dark glass card; use fast presets ('timeline', 'bullet_points', 'steps', 'stats') for structured HUD cards; use ('highlight', 'circle', 'callout') or 'draw' (with 'shapes_json') for direct screen/image annotations with optional Gemini Vision target grounding.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "preset",
                "string",
                "Visual preset: 'custom' (self-made HTML/CSS/SVG/Canvas widget), 'timeline', 'bullet_points', 'steps', 'stats', 'highlight', 'circle', 'callout', or 'draw'.",
                required: true,
                enumValues: ["custom", "timeline", "bullet_points", "highlight", "circle", "callout", "steps", "stats", "draw"]
            ),
            ToolParamSpec("title", "string", "Optional heading or annotation label text."),
            ToolParamSpec("subtitle", "string", "Optional subtitle, explanation, or context line."),
            ToolParamSpec("items_json", "string", "For HUD cards (timeline, bullet_points, steps, stats): JSON array of items or plain newline-separated lines."),
            ToolParamSpec("html", "string", "For preset='custom': self-contained HTML/CSS/SVG/JS markup rendered inside a sandboxed offline Stark HUD card. Use CSS vars --accent, --accent-soft, --text, --muted, --border."),
            ToolParamSpec("svg", "string", "Shorthand for preset='custom': raw <svg>...</svg> graphic rendered inside the Stark HUD card."),
            ToolParamSpec("shapes_json", "string", "For preset='draw': JSON array of drawing shapes (freehand, line, arrow, rect, circle, text, svg_path) in 0..1000 or 0..1 coordinates."),
            ToolParamSpec("card_width", "number", "Optional width in points for preset='custom' cards (default 420, clamped to screen)."),
            ToolParamSpec("card_height", "number", "Optional height in points for preset='custom' cards (default 360, clamped to screen)."),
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
                "Accent color override ('theme', 'amber', 'cyan', 'emerald', 'red', 'white', or #RRGGBB hex).",
                enumValues: ["theme", "amber", "cyan", "emerald", "red", "white"]
            ),
            ToolParamSpec("duration_sec", "number", "Auto-dismiss timeout in seconds (default 25 for custom/draw, 18 for cards, 10 for annotations; 0 stays until dismissed)."),
            ToolParamSpec("replace", "boolean", "If true (default), replaces existing overlays; if false, stacks alongside active overlays.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let presetRaw = VisualToolArgHelper.stringArg(args, "preset")
        guard !presetRaw.isEmpty else {
            return .fail("Missing required 'preset' parameter.")
        }

        let preset = VisualOverlayPreset.fromWire(presetRaw)
        var title = VisualToolArgHelper.stringArg(args, "title")
        let subtitle = VisualToolArgHelper.stringArg(args, "subtitle")
        let target = VisualToolArgHelper.stringArg(args, "target")
        let position = VisualToolArgHelper.normalizePosition(VisualToolArgHelper.stringArg(args, "position"))
        let accentColor = VisualToolArgHelper.normalizeAccent(VisualToolArgHelper.stringArg(args, "accent_color"))
        let replace = VisualToolArgHelper.boolArg(args, "replace", defaultValue: true)

        let defaultDuration: Double
        if preset == .custom || preset == .draw {
            defaultDuration = 25.0
        } else if preset.isScreenAnnotation {
            defaultDuration = 10.0
        } else {
            defaultDuration = 18.0
        }
        let durationSec = max(0.0, VisualOverlayParser.asDouble(args["duration_sec"]) ?? defaultDuration)

        let htmlRaw = VisualToolArgHelper.stringArg(args, "html")
        let svgRaw = VisualToolArgHelper.stringArg(args, "svg")
        let combinedHtml = !htmlRaw.isEmpty ? htmlRaw : svgRaw
        let cardWidth = VisualOverlayParser.asDouble(args["card_width"]) ?? 420.0
        let cardHeight = VisualOverlayParser.asDouble(args["card_height"]) ?? 360.0

        if preset == .custom && combinedHtml.isEmpty {
            return .fail("preset='custom' requires non-empty 'html' or 'svg' markup.")
        }

        var drawShapes: [DrawShape] = []
        if preset == .draw {
            drawShapes = VisualToolArgHelper.parseShapesArg(args)
            if drawShapes.isEmpty {
                return .fail("preset='draw' requires non-empty 'shapes_json' with valid drawing shapes.")
            }
        }

        let items: [VisualEntryItem]
        if preset == .custom || preset == .draw {
            items = []
        } else if let directArray = args["items_json"] as? [Any] {
            items = VisualOverlayParser.parseJsonArray(directArray, preset: preset)
        } else if let directItems = args["items"] as? [Any] {
            items = VisualOverlayParser.parseJsonArray(directItems, preset: preset)
        } else {
            let itemsRaw = VisualToolArgHelper.stringArg(args, "items_json")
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

        if preset == .draw {
            let grounded = await DrawVisionGrounder.groundIfNeeded(shapes: drawShapes, ctx: ctx)
            if let err = grounded.error {
                return .fail(err)
            }
            drawShapes = grounded.shapes
            attachToSharedImage = grounded.attachToSharedImage
            groundingNote = grounded.note
        } else if preset.isScreenAnnotation {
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
            attachToSharedImage: attachToSharedImage,
            html: combinedHtml,
            shapes: drawShapes,
            cardWidth: cardWidth,
            cardHeight: cardHeight
        )

        await overlayStore.show(item, replace: replace)

        let titleSummary = title.isEmpty ? "" : " '\(title)'"
        return .ok("Projected \(preset.rawValue) visual overlay\(titleSummary) (overlay_id=\(overlayId))\(groundingNote).")
    }
}

/// Draws glowing vector and freehand annotations directly over the J.A.R.V.I.S. workspace or a shared screenshot/photo.
struct DrawOnScreenTool: JarvisTool {
    private let overlayStore: VisualOverlayStore

    init(store: VisualOverlayStore) {
        self.overlayStore = store
    }

    let spec = ToolSpec(
        name: "draw_on_screen",
        description: "Draws glowing Stark vector & freehand sketches directly over the J.A.R.V.I.S. canvas or a shared screenshot/photo (pass-through & layered by default). Supports freehand strokes, lines, curved arrows, rectangles, circles/ellipses, text labels/badges, and SVG paths in 0..1000 or 0..1 coordinates, plus automatic single-pass Gemini Vision multi-target grounding via 'target', 'from_target', and 'to_target'.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "shapes_json",
                "string",
                "JSON array of drawing shapes. Each shape has 'type' (freehand|line|arrow|rect|circle|text|svg_path), coordinates (0..1000 or 0..1, or box_2d), optional styling (color, stroke_width, smooth, closed, fill, dashed, curve, corner_radius, badge, text_size, label, text, svg_path), and optional Vision grounding ('target', 'from_target', 'to_target').",
                required: true
            ),
            ToolParamSpec("title", "string", "Optional short label shown in the top-right dismiss pill."),
            ToolParamSpec("accent_color", "string", "Default accent color ('theme', 'amber', 'cyan', 'emerald', 'red', 'white', or #RRGGBB hex)."),
            ToolParamSpec("duration_sec", "number", "Auto-dismiss timeout in seconds (default 25, clamped 0..180; 0 stays until dismissed)."),
            ToolParamSpec("replace", "boolean", "If false (default), layers this sketch onto existing drawings; if true, replaces active overlays.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let parsedShapes = VisualToolArgHelper.parseShapesArg(args)
        guard !parsedShapes.isEmpty else {
            return .fail("Missing or invalid 'shapes_json' — provide a JSON array of drawing shapes (freehand, line, arrow, rect, circle, text, svg_path).")
        }

        let title = VisualToolArgHelper.stringArg(args, "title")
        let accentColor = VisualToolArgHelper.normalizeAccent(VisualToolArgHelper.stringArg(args, "accent_color"))
        let replace = VisualToolArgHelper.boolArg(args, "replace", defaultValue: false)
        let rawDuration = VisualOverlayParser.asDouble(args["duration_sec"]) ?? 25.0
        let durationSec = min(180.0, max(0.0, rawDuration))

        let grounded = await DrawVisionGrounder.groundIfNeeded(shapes: parsedShapes, ctx: ctx)
        if let err = grounded.error {
            return .fail(err)
        }

        let overlayId = "drw_\(UUID().uuidString.prefix(8))"
        let now = Date()
        let expiresAt: Date? = durationSec > 0.0 ? now.addingTimeInterval(durationSec) : nil

        let item = VisualOverlayItem(
            id: overlayId,
            preset: .draw,
            title: title,
            subtitle: "",
            items: [],
            position: "top_right",
            accentColor: accentColor,
            durationSec: durationSec,
            createdAt: now,
            expiresAt: expiresAt,
            attachToSharedImage: grounded.attachToSharedImage,
            html: "",
            shapes: grounded.shapes
        )

        await overlayStore.show(item, replace: replace)

        let titleSummary = title.isEmpty ? "" : " '\(title)'"
        return .ok("Drew \(grounded.shapes.count) shape(s) on screen\(titleSummary) (overlay_id=\(overlayId))\(grounded.note).")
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
