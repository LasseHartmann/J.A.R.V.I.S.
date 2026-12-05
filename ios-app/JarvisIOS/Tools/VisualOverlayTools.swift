import Foundation

/// Preset-free visual overlay category rendered by `VisualOverlayStageView`.
enum VisualOverlayKind: String, Codable, Sendable {
    case draw = "draw"
    case project = "project"
}

/// Presentation mode for `project_on_screen` overlays.
enum ProjectionMode: String, Codable, Sendable {
    case fullscreen = "fullscreen"
    case card = "card"

    static func fromWire(_ raw: String) -> ProjectionMode {
        let normalized = raw
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
        switch normalized {
        case "card", "panel", "widget", "hud", "floating", "compact":
            return .card
        default:
            return .fullscreen
        }
    }
}

/// Physical and holographic brush styles for `draw_on_screen` screen marker strokes.
enum DrawBrush: String, Codable, CaseIterable, Sendable {
    case marker
    case highlighter
    case pen
    case neon

    var defaultStrokeWidth: Double {
        switch self {
        case .marker: return 5.0
        case .highlighter: return 16.0
        case .pen: return 2.2
        case .neon: return 3.5
        }
    }

    static func fromWire(_ raw: String) -> DrawBrush {
        let normalized = raw
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
        switch normalized {
        case "highlighter", "highlight", "chisel", "translucent":
            return .highlighter
        case "pen", "fine", "ink", "thin", "stylus", "pencil":
            return .pen
        case "neon", "laser", "glow", "hologram", "holo", "stark":
            return .neon
        case "marker", "felt", "sharpie", "bold", "whiteboard", "":
            return .marker
        default:
            return DrawBrush(rawValue: normalized) ?? .marker
        }
    }
}

/// Visual theme for first-class on-screen `textbox` shapes and `add_text_box` notes.
enum TextBoxStyle: String, Codable, CaseIterable, Sendable {
    case glass
    case paper
    case sticky
    case transparent
    case outline

    static func fromWire(_ raw: String) -> TextBoxStyle {
        let normalized = raw
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
        switch normalized {
        case "paper", "worksheet", "sheet", "card", "light", "white", "document":
            return .paper
        case "sticky", "sticky_note", "postit", "post_it", "note", "yellow":
            return .sticky
        case "transparent", "clear", "bare", "ink", "plain", "none", "overlay":
            return .transparent
        case "outline", "bordered", "border", "frame", "wireframe":
            return .outline
        case "glass", "stark", "dark", "hud", "frosted", "":
            return .glass
        default:
            return TextBoxStyle(rawValue: normalized) ?? .glass
        }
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

/// A single vector or freehand screen-marker primitive rendered by `VisualOverlayStageView`.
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
    let brush: DrawBrush
    let delayMs: Int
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
    let title: String
    let boxStyle: TextBoxStyle
    let textAlign: String
    let editable: Bool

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
        strokeWidth: Double = 5.0,
        brush: DrawBrush = .marker,
        delayMs: Int = 0,
        smooth: Bool = true,
        closed: Bool = false,
        fill: Bool = false,
        dashed: Bool = false,
        badge: Bool = true,
        textSize: Double = 14.0,
        svgPath: String = "",
        target: String = "",
        fromTarget: String = "",
        toTarget: String = "",
        title: String = "",
        boxStyle: TextBoxStyle = .glass,
        textAlign: String = "left",
        editable: Bool = true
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
        self.brush = brush
        self.delayMs = max(0, delayMs)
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
        self.title = title
        self.boxStyle = boxStyle
        self.textAlign = textAlign
        self.editable = editable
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
            brush: brush,
            delayMs: delayMs,
            smooth: smooth,
            closed: closed,
            fill: fill,
            dashed: dashed,
            badge: badge,
            textSize: textSize,
            svgPath: svgPath,
            target: target,
            fromTarget: fromTarget,
            toTarget: toTarget,
            title: title,
            boxStyle: boxStyle,
            textAlign: textAlign,
            editable: editable
        )
    }
}

/// Active preset-free drawing or holographic scene projection rendered by `VisualOverlayStageView`.
struct VisualOverlayItem: Identifiable, Equatable, Sendable {
    let id: String
    let kind: VisualOverlayKind
    let projectionMode: ProjectionMode
    let title: String
    let html: String
    let shapes: [DrawShape]
    let modelUsed: String
    let position: String
    let accentColor: String
    let cardWidth: Double
    let cardHeight: Double
    let durationSec: Double
    let createdAt: Date
    let expiresAt: Date?
    let attachToSharedImage: Bool

    init(
        id: String = "vis_\(UUID().uuidString.prefix(8))",
        kind: VisualOverlayKind,
        projectionMode: ProjectionMode = .fullscreen,
        title: String = "",
        html: String = "",
        shapes: [DrawShape] = [],
        modelUsed: String = "",
        position: String = "top_right",
        accentColor: String = "theme",
        cardWidth: Double = 420.0,
        cardHeight: Double = 360.0,
        durationSec: Double = 30.0,
        createdAt: Date = Date(),
        expiresAt: Date? = nil,
        attachToSharedImage: Bool = false
    ) {
        self.id = id
        self.kind = kind
        self.projectionMode = projectionMode
        self.title = title
        self.html = html
        self.shapes = shapes
        self.modelUsed = modelUsed
        self.position = position
        self.accentColor = accentColor
        self.cardWidth = max(240.0, min(920.0, cardWidth))
        self.cardHeight = max(140.0, min(720.0, cardHeight))
        self.durationSec = max(0.0, durationSec)
        self.createdAt = createdAt
        self.expiresAt = expiresAt ?? (durationSec > 0.0 ? createdAt.addingTimeInterval(durationSec) : nil)
        self.attachToSharedImage = attachToSharedImage
    }
}

/// Builds 100% sandboxed offline HTML documents for both floating Stark cards and full-viewport transparent scene projections.
enum VisualOverlayHtmlBuilder {
    static let strictOfflineCsp =
        "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:"

    static func wrapFullscreenProjectionHtml(rawHtml: String, accentHex: String) -> String {
        let cleaned = VisualOverlayParser.stripCodeFences(rawHtml).trimmingCharacters(in: .whitespacesAndNewlines)
        let safeAccent = sanitizeHexColor(accentHex, fallback: "#F0B44C")
        let accentSoft = rgbaSoft(fromHex: safeAccent, alpha: 0.18)

        let cspMeta = """
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
        <meta http-equiv="Content-Security-Policy" content="\(strictOfflineCsp)">
        """

        let projectionStyle = """
        <style id="jarvis-fullscreen-projection">
        :root {
            --accent: \(safeAccent);
            --accent-soft: \(accentSoft);
            --text: rgba(255, 255, 255, 0.96);
            --muted: rgba(255, 255, 255, 0.74);
            --border: rgba(255, 255, 255, 0.18);
        }
        *, *::before, *::after { box-sizing: border-box; }
        html, body {
            background: transparent !important;
            width: 100vw;
            height: 100vh;
            margin: 0;
            padding: 0;
            overflow: hidden;
            color: var(--text);
            font-family: -apple-system, BlinkMacSystemFont, "SF Pro Display", "SF Pro Text", "Segoe UI", system-ui, sans-serif;
            -webkit-font-smoothing: antialiased;
        }
        .jarvis-projection-stage {
            position: fixed;
            inset: 0;
            width: 100vw;
            height: 100vh;
            background: transparent !important;
            overflow: hidden;
            pointer-events: none;
        }
        .jarvis-projection-stage > svg {
            width: 100%;
            height: 100%;
            display: block;
        }
        </style>
        """

        let headInjection = "\(cspMeta)\n\(projectionStyle)"
        let lower = cleaned.lowercased()
        if lower.contains("<html") || lower.contains("<!doctype") {
            var patched = cleaned
            if let headOpenRange = patched.range(of: "<head[^>]*>", options: [.regularExpression, .caseInsensitive]) {
                patched.insert(contentsOf: "\n\(cspMeta)\n", at: headOpenRange.upperBound)
                if let headCloseRange = patched.range(of: "</head>", options: [.caseInsensitive]) {
                    patched.insert(contentsOf: "\n\(projectionStyle)\n", at: headCloseRange.lowerBound)
                } else if let reOpen = patched.range(of: "<head[^>]*>", options: [.regularExpression, .caseInsensitive]) {
                    patched.insert(contentsOf: "\n\(projectionStyle)\n", at: reOpen.upperBound)
                }
                return patched
            }
            if let htmlRange = patched.range(of: "<html[^>]*>", options: [.regularExpression, .caseInsensitive]) {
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
        <div class="jarvis-projection-stage">
        \(cleaned)
        </div>
        </body>
        </html>
        """
    }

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

/// Tolerant parser for screen-marker shapes, pure-Swift SVG paths, and multi-target Gemini Vision grounding boxes.
enum VisualOverlayParser {
    static let maxDrawShapes = 48
    static let maxPointsPerStroke = 256
    static let maxSvgCommands = 512

    // MARK: - Draw Shape Parser (v5.6.0 Brush + Delay Support)

    static func parseDrawShapes(raw: String, defaultBrush: DrawBrush = .marker) -> [DrawShape] {
        let stripped = stripCodeFences(raw).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !stripped.isEmpty else { return [] }

        if let data = stripped.data(using: .utf8),
           let json = try? JSONSerialization.jsonObject(with: data) {
            return parseDrawShapesFromJsonObject(json, defaultBrush: defaultBrush)
        }

        if let firstBracket = stripped.firstIndex(of: "["),
           let lastBracket = stripped.lastIndex(of: "]"),
           firstBracket <= lastBracket {
            let slice = String(stripped[firstBracket...lastBracket])
            if let data = slice.data(using: .utf8),
               let json = try? JSONSerialization.jsonObject(with: data) {
                return parseDrawShapesFromJsonObject(json, defaultBrush: defaultBrush)
            }
        }
        if let firstBrace = stripped.firstIndex(of: "{"),
           let lastBrace = stripped.lastIndex(of: "}"),
           firstBrace <= lastBrace {
            let slice = String(stripped[firstBrace...lastBrace])
            if let data = slice.data(using: .utf8),
               let json = try? JSONSerialization.jsonObject(with: data) {
                return parseDrawShapesFromJsonObject(json, defaultBrush: defaultBrush)
            }
        }

        // Resilient truncated-JSON recovery: extract every complete balanced `{...}` shape object
        // so partially truncated model outputs still render all completed strokes cleanly.
        let recoveredObjects = recoverPartialJsonObjects(from: stripped)
        if !recoveredObjects.isEmpty {
            return parseDrawShapeArray(recoveredObjects, defaultBrush: defaultBrush)
        }

        return []
    }

    /// Scans a partially truncated JSON array or `{"shapes":[...]}` payload and extracts every
    /// complete, balanced top-level `{...}` JSON dictionary (respecting quoted strings & escapes).
    static func recoverPartialJsonObjects(from raw: String) -> [[String: Any]] {
        func scanBalancedObjects(in slice: Substring) -> [[String: Any]] {
            var results: [[String: Any]] = []
            var depth = 0
            var inString = false
            var escaped = false
            var objStart: Substring.Index? = nil

            var idx = slice.startIndex
            while idx < slice.endIndex {
                let ch = slice[idx]
                if inString {
                    if escaped {
                        escaped = false
                    } else if ch == "\\" {
                        escaped = true
                    } else if ch == "\"" {
                        inString = false
                    }
                } else {
                    if ch == "\"" {
                        inString = true
                    } else if ch == "{" {
                        if depth == 0 {
                            objStart = idx
                        }
                        depth += 1
                    } else if ch == "}" {
                        if depth > 0 {
                            depth -= 1
                            if depth == 0, let start = objStart {
                                let objStr = String(slice[start...idx])
                                if let data = objStr.data(using: .utf8),
                                   let dict = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                                    results.append(dict)
                                }
                                objStart = nil
                                if results.count >= maxDrawShapes {
                                    break
                                }
                            }
                        }
                    }
                }
                idx = slice.index(after: idx)
            }
            return results
        }

        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return [] }

        let primary = scanBalancedObjects(in: trimmed[...])
        if !primary.isEmpty {
            return primary
        }

        // If an outer wrapper object like `{"shapes":[{...},{...},{"type":...` was truncated before closing,
        // start scanning right after the opening `[` to recover all completed inner shape objects.
        if let bracketIdx = trimmed.firstIndex(of: "[") {
            let afterBracket = trimmed.index(after: bracketIdx)
            if afterBracket < trimmed.endIndex {
                return scanBalancedObjects(in: trimmed[afterBracket...])
            }
        }
        return []
    }

    static func parseDrawShapesFromJsonObject(_ json: Any, defaultBrush: DrawBrush = .marker) -> [DrawShape] {
        if let array = json as? [Any] {
            return parseDrawShapeArray(array, defaultBrush: defaultBrush)
        }
        if let dict = json as? [String: Any] {
            let wrapperBrushRaw = firstString(in: dict, keys: ["brush", "style"])
            let effectiveBrush = wrapperBrushRaw.isEmpty ? defaultBrush : DrawBrush.fromWire(wrapperBrushRaw)
            if let shapesArr = dict["shapes"] as? [Any] {
                return parseDrawShapeArray(shapesArr, defaultBrush: effectiveBrush)
            }
            if let boxesArr = dict["boxes"] as? [Any] {
                return parseDrawShapeArray(boxesArr, defaultBrush: effectiveBrush)
            }
            if let itemsArr = dict["items"] as? [Any] {
                return parseDrawShapeArray(itemsArr, defaultBrush: effectiveBrush)
            }
            return parseDrawShapeArray([dict], defaultBrush: effectiveBrush)
        }
        return []
    }

    /// Parses one or more text box definitions (from `boxes_json` or Vision prompt JSON) with automatic
    /// truncated-JSON recovery and fallback inheritance for `style`, `align`, `font_size`, and `color`.
    static func parseTextBoxes(
        raw: String,
        defaultStyle: TextBoxStyle = .glass,
        defaultAlign: String = "left",
        defaultFontSize: Double = 15.0,
        defaultColor: String = ""
    ) -> [DrawShape] {
        let stripped = stripCodeFences(raw).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !stripped.isEmpty else { return [] }

        if let data = stripped.data(using: .utf8),
           let json = try? JSONSerialization.jsonObject(with: data) {
            return parseTextBoxesFromJsonObject(
                json,
                defaultStyle: defaultStyle,
                defaultAlign: defaultAlign,
                defaultFontSize: defaultFontSize,
                defaultColor: defaultColor
            )
        }

        if let firstBracket = stripped.firstIndex(of: "["),
           let lastBracket = stripped.lastIndex(of: "]"),
           firstBracket <= lastBracket {
            let slice = String(stripped[firstBracket...lastBracket])
            if let data = slice.data(using: .utf8),
               let json = try? JSONSerialization.jsonObject(with: data) {
                return parseTextBoxesFromJsonObject(
                    json,
                    defaultStyle: defaultStyle,
                    defaultAlign: defaultAlign,
                    defaultFontSize: defaultFontSize,
                    defaultColor: defaultColor
                )
            }
        }
        if let firstBrace = stripped.firstIndex(of: "{"),
           let lastBrace = stripped.lastIndex(of: "}"),
           firstBrace <= lastBrace {
            let slice = String(stripped[firstBrace...lastBrace])
            if let data = slice.data(using: .utf8),
               let json = try? JSONSerialization.jsonObject(with: data) {
                return parseTextBoxesFromJsonObject(
                    json,
                    defaultStyle: defaultStyle,
                    defaultAlign: defaultAlign,
                    defaultFontSize: defaultFontSize,
                    defaultColor: defaultColor
                )
            }
        }

        let recovered = recoverPartialJsonObjects(from: stripped)
        if !recovered.isEmpty {
            return parseTextBoxArray(
                recovered,
                defaultStyle: defaultStyle,
                defaultAlign: defaultAlign,
                defaultFontSize: defaultFontSize,
                defaultColor: defaultColor
            )
        }
        return []
    }

    static func parseTextBoxesFromJsonObject(
        _ json: Any,
        defaultStyle: TextBoxStyle = .glass,
        defaultAlign: String = "left",
        defaultFontSize: Double = 15.0,
        defaultColor: String = ""
    ) -> [DrawShape] {
        if let array = json as? [Any] {
            return parseTextBoxArray(
                array,
                defaultStyle: defaultStyle,
                defaultAlign: defaultAlign,
                defaultFontSize: defaultFontSize,
                defaultColor: defaultColor
            )
        }
        if let dict = json as? [String: Any] {
            let wrapperStyleRaw = firstString(in: dict, keys: ["box_style", "boxStyle", "style"])
            let effectiveStyle = wrapperStyleRaw.isEmpty ? defaultStyle : TextBoxStyle.fromWire(wrapperStyleRaw)
            if let boxesArr = dict["boxes"] as? [Any] {
                return parseTextBoxArray(
                    boxesArr,
                    defaultStyle: effectiveStyle,
                    defaultAlign: defaultAlign,
                    defaultFontSize: defaultFontSize,
                    defaultColor: defaultColor
                )
            }
            if let shapesArr = dict["shapes"] as? [Any] {
                return parseTextBoxArray(
                    shapesArr,
                    defaultStyle: effectiveStyle,
                    defaultAlign: defaultAlign,
                    defaultFontSize: defaultFontSize,
                    defaultColor: defaultColor
                )
            }
            if let itemsArr = dict["items"] as? [Any] {
                return parseTextBoxArray(
                    itemsArr,
                    defaultStyle: effectiveStyle,
                    defaultAlign: defaultAlign,
                    defaultFontSize: defaultFontSize,
                    defaultColor: defaultColor
                )
            }
            return parseTextBoxArray(
                [dict],
                defaultStyle: effectiveStyle,
                defaultAlign: defaultAlign,
                defaultFontSize: defaultFontSize,
                defaultColor: defaultColor
            )
        }
        return []
    }

    static func parseTextBoxArray(
        _ array: [Any],
        defaultStyle: TextBoxStyle = .glass,
        defaultAlign: String = "left",
        defaultFontSize: Double = 15.0,
        defaultColor: String = ""
    ) -> [DrawShape] {
        var shapes: [DrawShape] = []
        shapes.reserveCapacity(min(array.count, maxDrawShapes))
        let normDefaultAlign = normalizeTextAlign(defaultAlign)
        let clampedFontSize = max(10.0, min(44.0, defaultFontSize))

        for (index, entry) in array.enumerated() {
            if shapes.count >= maxDrawShapes { break }
            guard let rawDict = entry as? [String: Any] else { continue }
            var dict = rawDict

            let rawType = firstString(in: dict, keys: ["type", "shape", "kind"])
                .lowercased()
                .replacingOccurrences(of: "-", with: "_")
                .replacingOccurrences(of: " ", with: "_")
            let isStickyAlias = (rawType == "sticky" || rawType == "sticky_note")
            if rawType.isEmpty || rawType == "text" || rawType == "label" || rawType == "caption" {
                dict["type"] = "textbox"
            }

            let explicitStyle = firstString(in: dict, keys: ["box_style", "boxStyle", "style"])
            if explicitStyle.isEmpty && !isStickyAlias {
                dict["box_style"] = defaultStyle.rawValue
            }

            let explicitAlign = firstString(in: dict, keys: ["text_align", "textAlign", "align", "alignment"])
            if explicitAlign.isEmpty {
                dict["align"] = normDefaultAlign
            }

            if firstDouble(in: dict, keys: ["size", "font_size", "fontSize", "text_size", "textSize", "text_size_sp"]) == nil {
                dict["font_size"] = clampedFontSize
            }

            let explicitColor = firstString(in: dict, keys: ["color", "stroke", "stroke_color", "accent_color", "accent"])
            if explicitColor.isEmpty && !defaultColor.isEmpty && defaultColor != "theme" {
                dict["color"] = defaultColor
            }

            if let shape = parseSingleDrawShape(dict, index: index, defaultBrush: .pen, defaultDelayMs: index * 110) {
                shapes.append(shape)
            }
        }
        return shapes
    }

    static func normalizeTextAlign(_ raw: String) -> String {
        switch raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "center", "middle", "centered":
            return "center"
        case "right", "trailing", "end":
            return "right"
        default:
            return "left"
        }
    }

    static func normalizeMultilineText(_ raw: String, maxLength: Int) -> String {
        let normalized = raw
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if normalized.count <= maxLength {
            return normalized
        }
        return String(normalized.prefix(maxLength))
    }

    static func parseDrawShapeArray(_ array: [Any], defaultBrush: DrawBrush = .marker) -> [DrawShape] {
        var shapes: [DrawShape] = []
        shapes.reserveCapacity(min(array.count, maxDrawShapes))

        for (index, entry) in array.enumerated() {
            if shapes.count >= maxDrawShapes { break }
            guard let dict = entry as? [String: Any] else { continue }
            if let shape = parseSingleDrawShape(dict, index: index, defaultBrush: defaultBrush, defaultDelayMs: 0) {
                shapes.append(shape)
            }
        }
        return shapes
    }

    private static func parseSingleDrawShape(
        _ dict: [String: Any],
        index: Int,
        defaultBrush: DrawBrush,
        defaultDelayMs: Int = 0
    ) -> DrawShape? {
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
        case "freehand", "stroke", "polyline", "sketch", "pen", "doodle", "marker", "highlighter":
            normalizedType = "freehand"
        case "line", "segment", "underline":
            normalizedType = "line"
        case "arrow", "pointer", "vector":
            normalizedType = "arrow"
        case "rect", "rectangle", "box", "square", "highlight":
            normalizedType = "rect"
        case "circle", "ellipse", "oval", "ring", "dot":
            normalizedType = "circle"
        case "text", "label", "caption", "badge":
            normalizedType = "text"
        case "textbox", "text_box", "note", "callout_box", "sticky", "sticky_note":
            normalizedType = "textbox"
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

        let explicitId = firstString(in: dict, keys: ["id"])
        let shapeId = explicitId.isEmpty ? "shp_\(index)_\(UUID().uuidString.prefix(6))" : explicitId
        let color = firstString(in: dict, keys: ["color", "stroke", "stroke_color", "accent_color", "accent"])

        let explicitBrushRaw = normalizedType == "textbox"
            ? firstString(in: dict, keys: ["brush", "brush_style"])
            : firstString(in: dict, keys: ["brush", "brush_style", "style"])
        let brush: DrawBrush
        if !explicitBrushRaw.isEmpty {
            brush = DrawBrush.fromWire(explicitBrushRaw)
        } else if rawType == "highlighter" || rawType == "pen" {
            brush = DrawBrush.fromWire(rawType)
        } else {
            brush = defaultBrush
        }

        let strokeRaw = firstDouble(in: dict, keys: ["stroke_width", "strokeWidth", "thickness", "line_width"])
        let strokeWidth = max(1.0, min(36.0, strokeRaw ?? brush.defaultStrokeWidth))

        let delayRaw = firstDouble(in: dict, keys: ["delay_ms", "delayMs", "delay"])
        let delayMs = max(0, min(10_000, Int((delayRaw ?? Double(defaultDelayMs)).rounded())))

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
                brush: brush,
                delayMs: delayMs,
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
                brush: brush,
                delayMs: delayMs,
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
                    brush: brush,
                    delayMs: delayMs,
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
                brush: brush,
                delayMs: delayMs,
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
                    brush: brush,
                    delayMs: delayMs,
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
                brush: brush,
                delayMs: delayMs,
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
                brush: brush,
                delayMs: delayMs,
                fill: fill,
                dashed: dashed,
                badge: badge,
                textSize: textSize,
                target: target,
                fromTarget: fromTarget,
                toTarget: toTarget
            )

        case "textbox":
            let rawBoxText = firstString(in: dict, keys: ["text", "content", "label", "target"])
            let boxText = normalizeMultilineText(rawBoxText, maxLength: 1200)
            let rawTitle = firstString(in: dict, keys: ["title", "header", "heading"])
            let cleanTitle = rawTitle.count <= 90 ? rawTitle : String(rawTitle.prefix(90))
            guard !boxText.isEmpty || !cleanTitle.isEmpty else { return nil }

            let boxStyleRaw = firstString(in: dict, keys: ["box_style", "boxStyle", "style"])
            let resolvedBoxStyle: TextBoxStyle
            if !boxStyleRaw.isEmpty {
                resolvedBoxStyle = TextBoxStyle.fromWire(boxStyleRaw)
            } else if rawType == "sticky" || rawType == "sticky_note" {
                resolvedBoxStyle = .sticky
            } else {
                resolvedBoxStyle = .glass
            }

            let resolvedAlign = normalizeTextAlign(
                firstString(in: dict, keys: ["text_align", "textAlign", "align", "alignment"])
            )
            let resolvedEditable = optionalBool(in: dict, key: "editable") ?? true
            let tbTextSizeRaw = firstDouble(in: dict, keys: ["size", "font_size", "fontSize", "text_size", "textSize", "text_size_sp"])
            let tbTextSize = max(10.0, min(44.0, tbTextSizeRaw ?? 15.0))

            var left01 = 0.32
            var top01 = 0.18
            var right01 = 0.68
            var bottom01 = 0.0

            if let box = extractBox2d(from: dict) {
                left01 = box.left01
                top01 = box.top01
                right01 = max(box.left01 + 0.04, box.right01)
                bottom01 = box.bottom01
            } else {
                let rawX1 = firstDouble(in: dict, keys: ["x1", "left"])
                let rawY1 = firstDouble(in: dict, keys: ["y1", "top"])
                let rawX2 = firstDouble(in: dict, keys: ["x2", "right"])
                let rawY2 = firstDouble(in: dict, keys: ["y2", "bottom"])

                if let rx1 = rawX1, let ry1 = rawY1, let rx2 = rawX2 {
                    let maxCoord = max(max(abs(rx1), abs(ry1)), max(abs(rx2), abs(rawY2 ?? 0.0)))
                    let scale: Double = maxCoord > 1.0 ? 1000.0 : 1.0
                    left01 = clamp01(min(rx1, rx2) / scale)
                    right01 = clamp01(max(rx1, rx2) / scale)
                    if let ry2 = rawY2, ry2 > 0.0 {
                        top01 = clamp01(min(ry1, ry2) / scale)
                        bottom01 = clamp01(max(ry1, ry2) / scale)
                    } else {
                        top01 = clamp01(ry1 / scale)
                        bottom01 = 0.0
                    }
                } else {
                    let rawX = firstDouble(in: dict, keys: ["x", "x1", "left"])
                    let rawY = firstDouble(in: dict, keys: ["y", "y1", "top"])
                    let rawW = firstDouble(in: dict, keys: ["width", "w"])
                    let rawH = firstDouble(in: dict, keys: ["height", "h"])

                    let maxCoord = max(
                        max(abs(rawX ?? 0.0), abs(rawY ?? 0.0)),
                        max(abs(rawW ?? 0.0), abs(rawH ?? 0.0))
                    )
                    let scale: Double = maxCoord > 1.0 ? 1000.0 : 1.0
                    let w01: Double = rawW.map { (v: Double) -> Double in
                        max(0.10, min(0.96, abs(v) / scale))
                    } ?? 0.36
                    let h01: Double = rawH.map { (v: Double) -> Double in
                        v > 0.0 ? max(0.03, min(0.94, v / scale)) : 0.0
                    } ?? 0.0

                    if rawX != nil || rawY != nil {
                        let x01 = rawX.map { (v: Double) -> Double in clamp01(v / scale) } ?? clamp01(0.50 - w01 * 0.5)
                        let y01 = rawY.map { (v: Double) -> Double in clamp01(v / scale) } ?? 0.18
                        left01 = x01
                        top01 = y01
                        right01 = clamp01(x01 + w01)
                        bottom01 = h01 > 0.0 ? clamp01(y01 + h01) : 0.0
                    } else {
                        left01 = clamp01(0.50 - w01 * 0.5)
                        top01 = 0.18
                        right01 = clamp01(left01 + w01)
                        bottom01 = h01 > 0.0 ? clamp01(top01 + h01) : 0.0
                    }
                }
            }

            return DrawShape(
                id: shapeId,
                type: "textbox",
                x1: left01,
                y1: top01,
                x2: right01,
                y2: bottom01,
                cornerRadius: cornerRadius,
                text: boxText,
                label: label,
                color: color,
                strokeWidth: strokeWidth,
                brush: brush,
                delayMs: delayMs,
                fill: fill,
                dashed: dashed,
                badge: badge,
                textSize: tbTextSize,
                target: target,
                fromTarget: fromTarget,
                toTarget: toTarget,
                title: cleanTitle,
                boxStyle: resolvedBoxStyle,
                textAlign: resolvedAlign,
                editable: resolvedEditable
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
                brush: brush,
                delayMs: delayMs,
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

    private static func firstArray(in dict: [String: Any], keys: [String]) -> [Any]? {
        for key in keys {
            if let arr = dict[key] as? [Any] {
                return arr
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
        guard let coords = firstArray(in: dict, keys: ["box_2d", "box2d", "bbox"]),
              coords.count >= 4 else {
            return nil
        }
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
                    } else if let coords = v as? [Any], coords.count >= 4 {
                        let boxDict: [String: Any] = ["box_2d": coords]
                        if let box = extractBox2d(from: boxDict) {
                            result[k.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()] = box
                        }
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

            case "textbox":
                if let box = lookup(shape.target) {
                    resolvedCount += 1
                    let nx1 = box.left01
                    let ny1 = box.top01
                    let nx2 = max(box.right01, min(0.98, box.left01 + 0.24))
                    let ny2 = box.bottom01
                    return shape.withGeometry(x1: nx1, y1: ny1, x2: nx2, y2: ny2)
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

    static func firstString(in dict: [String: Any], keys: [String]) -> String {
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

/// Shared multi-target Vision grounding helper used by `DrawOnScreenTool` when `shapes_json` includes target labels.
private enum DrawVisionGrounder {
    static func groundIfNeeded(
        shapes: [DrawShape],
        inspectScreen: Bool,
        ctx: ToolRuntimeContext
    ) async -> (shapes: [DrawShape], attachToSharedImage: Bool, note: String, error: String?) {
        let sharedJpeg = inspectScreen ? ctx.sharedImageProvider() : nil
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

/// MainActor observable store managing active screen-marker drawings and holographic scene projections (max 8 stacked).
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
    static let validAccentNames: Set<String> = [
        "theme", "amber", "cyan", "emerald", "red", "white", "yellow", "pink", "black", "navy", "blue"
    ]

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
        if validAccentNames.contains(lower) {
            return lower
        }
        let hexCheck = VisualOverlayHtmlBuilder.sanitizeHexColor(trimmed, fallback: "")
        if !hexCheck.isEmpty {
            return hexCheck
        }
        return "theme"
    }

    static func parseShapesArg(_ args: [String: Any], defaultBrush: DrawBrush) -> [DrawShape] {
        if let directArray = args["shapes_json"] as? [Any] {
            return VisualOverlayParser.parseDrawShapeArray(directArray, defaultBrush: defaultBrush)
        }
        if let directShapes = args["shapes"] as? [Any] {
            return VisualOverlayParser.parseDrawShapeArray(directShapes, defaultBrush: defaultBrush)
        }
        if let directDict = args["shapes_json"] as? [String: Any] {
            return VisualOverlayParser.parseDrawShapesFromJsonObject(directDict, defaultBrush: defaultBrush)
        }
        let rawStr = stringArg(args, "shapes_json")
        if !rawStr.isEmpty {
            return VisualOverlayParser.parseDrawShapes(raw: rawStr, defaultBrush: defaultBrush)
        }
        let fallbackStr = stringArg(args, "shapes")
        if !fallbackStr.isEmpty {
            return VisualOverlayParser.parseDrawShapes(raw: fallbackStr, defaultBrush: defaultBrush)
        }
        return []
    }

    static func hasBoxesArg(_ args: [String: Any]) -> Bool {
        if let arr = args["boxes_json"] as? [Any], !arr.isEmpty { return true }
        if let arr = args["boxes"] as? [Any], !arr.isEmpty { return true }
        if args["boxes_json"] is [String: Any] { return true }
        if !stringArg(args, "boxes_json").isEmpty { return true }
        if !stringArg(args, "boxes").isEmpty { return true }
        return false
    }

    static func parseTextBoxesArg(
        _ args: [String: Any],
        defaultStyle: TextBoxStyle,
        defaultAlign: String,
        defaultFontSize: Double,
        defaultColor: String
    ) -> [DrawShape] {
        if let directArray = args["boxes_json"] as? [Any] {
            return VisualOverlayParser.parseTextBoxArray(
                directArray,
                defaultStyle: defaultStyle,
                defaultAlign: defaultAlign,
                defaultFontSize: defaultFontSize,
                defaultColor: defaultColor
            )
        }
        if let directBoxes = args["boxes"] as? [Any] {
            return VisualOverlayParser.parseTextBoxArray(
                directBoxes,
                defaultStyle: defaultStyle,
                defaultAlign: defaultAlign,
                defaultFontSize: defaultFontSize,
                defaultColor: defaultColor
            )
        }
        if let directDict = args["boxes_json"] as? [String: Any] {
            return VisualOverlayParser.parseTextBoxesFromJsonObject(
                directDict,
                defaultStyle: defaultStyle,
                defaultAlign: defaultAlign,
                defaultFontSize: defaultFontSize,
                defaultColor: defaultColor
            )
        }
        let rawStr = stringArg(args, "boxes_json")
        if !rawStr.isEmpty {
            return VisualOverlayParser.parseTextBoxes(
                raw: rawStr,
                defaultStyle: defaultStyle,
                defaultAlign: defaultAlign,
                defaultFontSize: defaultFontSize,
                defaultColor: defaultColor
            )
        }
        let fallbackStr = stringArg(args, "boxes")
        if !fallbackStr.isEmpty {
            return VisualOverlayParser.parseTextBoxes(
                raw: fallbackStr,
                defaultStyle: defaultStyle,
                defaultAlign: defaultAlign,
                defaultFontSize: defaultFontSize,
                defaultColor: defaultColor
            )
        }
        return []
    }
}

/// Draws live screen-marker strokes (marker, highlighter, pen, neon) directly over the workspace or a shared photo/screenshot.
/// Supports both instant direct `shapes_json` and Vision Scene Marker Artist mode via `prompt`.
struct DrawOnScreenTool: JarvisTool {
    private let overlayStore: VisualOverlayStore

    init(store: VisualOverlayStore) {
        self.overlayStore = store
    }

    let spec = ToolSpec(
        name: "draw_on_screen",
        description: "Draws live screen-marker strokes (marker, highlighter, pen, neon) directly over the J.A.R.V.I.S. workspace or a shared photo/screenshot. Pass 'shapes_json' for instant 0ms vector/freehand strokes (with optional multi-target Vision grounding via target/from_target/to_target), OR pass 'prompt' for Vision Scene Marker Artist mode (automatically routes via ModelRouter to Hydrogen, Neon, or Carbon and aligns marker strokes directly onto objects in the shared photo when inspect_screen=true).",
        riskLevel: .safe,
        params: [
            ToolParamSpec("prompt", "string", "Natural-language drawing instruction for the Vision Scene Marker Artist (e.g. 'Circle the lighthouse and draw a marker arrow to the storm cloud')."),
            ToolParamSpec("shapes_json", "string", "Optional JSON array of direct shapes (freehand|line|arrow|rect|circle|text|textbox|svg_path) in 0..1000 or 0..1 coordinates with optional brush, delay_ms, color, stroke_width, smooth, closed, fill, dashed, curve, corner_radius, badge, text_size, label, text, title, box_style, align, svg_path, target, from_target, to_target."),
            ToolParamSpec(
                "brush",
                "string",
                "Default brush style: 'marker' (bold felt marker), 'highlighter' (wide translucent chisel), 'pen' (crisp fine ink), or 'neon' (glowing Stark laser).",
                enumValues: ["marker", "highlighter", "pen", "neon"]
            ),
            ToolParamSpec("inspect_screen", "boolean", "When true (default), inspects the currently shared photo/screenshot with Gemini Vision so marker strokes align pixel-accurately onto the real scene."),
            ToolParamSpec(
                "complexity",
                "string",
                "Optional model tier override for prompt artist mode: 'auto' (default), 'simple' (Hydrogen), 'complex' (Neon), or 'frontier' (Carbon).",
                enumValues: ["auto", "simple", "complex", "frontier"]
            ),
            ToolParamSpec("title", "string", "Optional short title shown on the clear pill."),
            ToolParamSpec(
                "accent_color",
                "string",
                "Default color override ('theme', 'amber', 'cyan', 'emerald', 'red', 'white', 'yellow', 'pink', 'black', 'navy', 'blue', or #RRGGBB hex).",
                enumValues: ["theme", "amber", "cyan", "emerald", "red", "white", "yellow", "pink", "black", "navy", "blue"]
            ),
            ToolParamSpec("duration_sec", "number", "Auto-dismiss timeout in seconds (default 30, clamped 0..180; 0 stays until dismissed)."),
            ToolParamSpec("replace", "boolean", "If false (default), layers new strokes onto existing drawings; if true, replaces active overlays.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let prompt = VisualToolArgHelper.stringArg(args, "prompt")
        let brush = DrawBrush.fromWire(VisualToolArgHelper.stringArg(args, "brush"))
        let inspectScreen = VisualToolArgHelper.boolArg(args, "inspect_screen", defaultValue: true)
        let complexity = VisualToolArgHelper.stringArg(args, "complexity").isEmpty
            ? "auto"
            : VisualToolArgHelper.stringArg(args, "complexity")
        let title = VisualToolArgHelper.stringArg(args, "title")
        let accentColor = VisualToolArgHelper.normalizeAccent(VisualToolArgHelper.stringArg(args, "accent_color"))
        let replace = VisualToolArgHelper.boolArg(args, "replace", defaultValue: false)
        let rawDuration = VisualOverlayParser.asDouble(args["duration_sec"]) ?? 30.0
        let durationSec = min(180.0, max(0.0, rawDuration))

        let directShapes = VisualToolArgHelper.parseShapesArg(args, defaultBrush: brush)
        var finalShapes: [DrawShape] = []
        var attachToSharedImage = false
        var modelUsed = ""
        var detailNote = ""

        if !directShapes.isEmpty {
            let grounded = await DrawVisionGrounder.groundIfNeeded(
                shapes: directShapes,
                inspectScreen: inspectScreen,
                ctx: ctx
            )
            if let err = grounded.error {
                return .fail(err)
            }
            finalShapes = grounded.shapes
            attachToSharedImage = grounded.attachToSharedImage
            detailNote = grounded.note
        } else if !prompt.isEmpty {
            let apiKey = ctx.keychain.getSecret(.geminiApiKey).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !apiKey.isEmpty else {
                return .fail("Gemini API key is required for AI scene marker drawing. Add it in Settings -> AI Engine.")
            }

            let route = ModelRouter.route(
                text: prompt,
                settings: ctx.settingsProvider(),
                taskKind: .draw,
                requestedComplexity: complexity
            )
            let normComplexity = complexity.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let lowerModel = route.model.lowercased()
            let artistThinking: ThinkingLevel
            if lowerModel.contains("neon") || (lowerModel.contains("carbon") && normComplexity != "frontier") {
                artistThinking = .low
            } else {
                artistThinking = route.thinkingLevel
            }
            let artistClient = GeminiClient(
                provider: .gemini,
                apiKey: apiKey,
                model: route.model,
                thinkingLevel: artistThinking
            )
            let sharedJpeg = inspectScreen ? ctx.sharedImageProvider() : nil
            let sceneContext = sharedJpeg != nil
                ? "An exact photo/screenshot is attached. Inspect the real visual regions and objects carefully, and align EVERY circle, freehand stroke, arrow, highlight, and label directly onto those exact coordinates (0..1000)."
                : "No photo is attached; compose a clean, well-balanced sketch across the 0..1000 workspace canvas leaving breathing room around edges (80..920)."

            let artistPrompt = """
            Draw the following live screen-marker annotation:
            "\(prompt)"

            Default brush: \(brush.rawValue)
            Default accent: \(accentColor)
            \(sceneContext)

            Output ONLY compact single-line minified JSON (NO indentation, NO newlines, NO markdown fences, NO commentary): a JSON array of 1 to 24 shape objects.
            Keep every smooth freehand curve concise with at most 14 [x,y] points (the renderer applies smooth Catmull-Rom curves automatically).
            Supported shape types in 0..1000 normalized coordinates:
            - {"type":"freehand","points":[[x,y],...],"brush":"\(brush.rawValue)","color":"yellow|cyan|amber|pink|emerald|red|white|black|navy|blue|#RRGGBB","stroke_width":5,"smooth":true,"closed":false,"delay_ms":0,"label":""}
            - {"type":"arrow","x1":200,"y1":300,"x2":500,"y2":450,"curve":0.2,"brush":"\(brush.rawValue)","color":"amber","stroke_width":5,"delay_ms":150,"label":"short label"}
            - {"type":"line","x1":100,"y1":700,"x2":850,"y2":700,"brush":"\(brush.rawValue)","dashed":false,"color":"cyan","delay_ms":100}
            - {"type":"rect","x1":200,"y1":200,"x2":500,"y2":400,"brush":"\(brush.rawValue)","fill":false,"corner_radius":12,"color":"yellow","delay_ms":200,"label":""}
            - {"type":"circle","cx":500,"cy":500,"rx":120,"ry":90,"brush":"\(brush.rawValue)","fill":false,"color":"pink","delay_ms":250,"label":""}
            - {"type":"text","x":500,"y":120,"text":"Concise Label","badge":true,"text_size":15,"color":"white","delay_ms":300}
            - {"type":"textbox","x":120,"y":180,"width":360,"title":"Optional Header","text":"Wrapped multi-line\\ntext box note","box_style":"glass|paper|sticky|transparent|outline","align":"left|center|right","font_size":15,"color":"navy|black|white|amber","delay_ms":280}
            - {"type":"svg_path","svg_path":"M 200 600 Q 350 450 500 600","brush":"\(brush.rawValue)","color":"cyan","stroke_width":5,"delay_ms":200}

            For filling static worksheets or writing multi-line answers/notes directly onto blanks or panels, use "type":"textbox" with "box_style":"paper" or "transparent" and crisp contrasting ink ("navy"/"black"/"#1D4ED8" on white paper; "glass"/"sticky" for notes on dark screens), OR "type":"text" with "badge":false and "brush":"pen" for single short blanks.
            Use staggered delay_ms (0, 140, 280, 420...) so strokes draw naturally one after another like a human hand with a real \(brush.rawValue).
            """
            let artistSystem = "You are J.A.R.V.I.S. Vision Scene Marker Artist. Output strictly a single-line minified JSON array of 1-24 drawing shape objects (<=14 points per freehand curve) with zero whitespace formatting, zero prose, and zero code fences."

            do {
                let rawJson = try await artistClient.generateDeepResponse(
                    prompt: artistPrompt,
                    imageJpeg: sharedJpeg,
                    systemInstruction: artistSystem,
                    maxOutputTokens: 8192,
                    responseMimeType: "application/json"
                )
                let generated = VisualOverlayParser.parseDrawShapes(raw: rawJson, defaultBrush: brush)
                guard !generated.isEmpty else {
                    return .fail("Scene marker artist did not produce valid drawing shapes for '\(prompt)'.")
                }
                finalShapes = generated
                attachToSharedImage = (sharedJpeg != nil)
                modelUsed = route.model
                detailNote = sharedJpeg != nil
                    ? " via \(route.model) (scene-grounded on shared image)"
                    : " via \(route.model)"
            } catch {
                return .fail("Scene marker artist failed: \(error.localizedDescription)")
            }
        } else {
            return .fail("Provide either 'shapes_json' or 'prompt' for draw_on_screen.")
        }

        let overlayId = "drw_\(UUID().uuidString.prefix(8))"
        let now = Date()
        let expiresAt: Date? = durationSec > 0.0 ? now.addingTimeInterval(durationSec) : nil

        let item = VisualOverlayItem(
            id: overlayId,
            kind: .draw,
            projectionMode: .fullscreen,
            title: title,
            html: "",
            shapes: finalShapes,
            modelUsed: modelUsed,
            position: "top_right",
            accentColor: accentColor,
            durationSec: durationSec,
            createdAt: now,
            expiresAt: expiresAt,
            attachToSharedImage: attachToSharedImage
        )

        await overlayStore.show(item, replace: replace)

        let titleSummary = title.isEmpty ? "" : " '\(title)'"
        return .ok("Drew \(finalShapes.count) \(brush.rawValue) shape(s) on screen\(titleSummary) (overlay_id=\(overlayId))\(detailNote).")
    }
}

/// First-class on-screen multi-line text boxes, sticky notes, explanations, and worksheet answer fills (`add_text_box`).
/// Supports single `text`, multi-box `boxes_json`, and Vision `prompt` mode over shared photos/worksheets or the full workspace.
struct AddTextBoxTool: JarvisTool {
    private let overlayStore: VisualOverlayStore

    init(store: VisualOverlayStore) {
        self.overlayStore = store
    }

    let spec = ToolSpec(
        name: "add_text_box",
        description: "Places crisp, wrapped multi-line on-screen text boxes, sticky notes, callout explanations, or filled worksheet answers directly over the workspace or a shared photo/worksheet. Supports 3 modes: (1) single 'text' with optional x/y/width/height or 'target' Vision anchor, (2) multi-box 'boxes_json' array for placing multiple boxes at once, or (3) Vision 'prompt' mode (inspects the shared photo/worksheet via ModelRouter to align text boxes onto exact regions/blanks). Choose style='paper' or 'transparent' with 'navy'/'black' ink for bright worksheets, or 'glass'/'sticky'/'outline' for dark screens and notes.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("text", "string", "Multi-line body text (up to 1200 chars, supports \\n newlines) for placing a single text box."),
            ToolParamSpec("boxes_json", "string", "Optional JSON array of multiple text box objects (each supporting text, title, x, y, width, height, box_2d, target, style/box_style, align, font_size, color, delay_ms)."),
            ToolParamSpec("prompt", "string", "Natural-language instruction for Vision Text Box Composer mode (e.g. 'Place paper-style navy answer boxes on each blank of this worksheet')."),
            ToolParamSpec("title", "string", "Optional compact bold header for the text box (<= 90 chars) and overlay pill."),
            ToolParamSpec("target", "string", "Optional Vision anchor description (e.g. 'Question 2 blank') to ground the text box onto the shared image."),
            ToolParamSpec("x", "number", "Optional left X coordinate in 0..1000 (or 0..1) normalized canvas space."),
            ToolParamSpec("y", "number", "Optional top Y coordinate in 0..1000 (or 0..1) normalized canvas space."),
            ToolParamSpec("width", "number", "Optional box width in 0..1000 (or 0..1) normalized space (default 360 / 0.36)."),
            ToolParamSpec("height", "number", "Optional minimum box height in 0..1000 (or 0..1) space (omit or 0 to auto-size vertically to fit wrapped text)."),
            ToolParamSpec(
                "style",
                "string",
                "Visual box theme: 'glass' (Stark dark translucent, default), 'paper' (crisp white worksheet paper), 'sticky' (warm yellow sticky note), 'transparent' (bare wrapped ink text directly on the photo/worksheet), or 'outline' (translucent tint with colored border).",
                enumValues: ["glass", "paper", "sticky", "transparent", "outline"]
            ),
            ToolParamSpec(
                "align",
                "string",
                "Text alignment inside the box: 'left' (default), 'center', or 'right'.",
                enumValues: ["left", "center", "right"]
            ),
            ToolParamSpec("font_size", "number", "Body font size in points (default 15, clamped 10..44)."),
            ToolParamSpec(
                "accent_color",
                "string",
                "Ink / accent color ('theme', 'amber', 'cyan', 'emerald', 'red', 'white', 'yellow', 'pink', 'black', 'navy', 'blue', or #RRGGBB hex).",
                enumValues: ["theme", "amber", "cyan", "emerald", "red", "white", "yellow", "pink", "black", "navy", "blue"]
            ),
            ToolParamSpec("inspect_screen", "boolean", "When true (default), inspects the currently shared photo/worksheet with Gemini Vision for prompt mode or target grounding."),
            ToolParamSpec(
                "complexity",
                "string",
                "Optional model tier override for prompt mode: 'auto' (default), 'simple' (Hydrogen), 'complex' (Neon), or 'frontier' (Carbon).",
                enumValues: ["auto", "simple", "complex", "frontier"]
            ),
            ToolParamSpec("duration_sec", "number", "Auto-dismiss timeout in seconds (default 60, clamped 0..300; 0 stays until dismissed)."),
            ToolParamSpec("replace", "boolean", "If false (default), layers new text boxes alongside existing overlays; if true, replaces active overlays.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let rawText = VisualToolArgHelper.stringArg(args, "text")
        let text = VisualOverlayParser.normalizeMultilineText(rawText, maxLength: 1200)
        let prompt = VisualToolArgHelper.stringArg(args, "prompt")
        let rawTitle = VisualToolArgHelper.stringArg(args, "title")
        let title = rawTitle.count <= 90 ? rawTitle : String(rawTitle.prefix(90))
        let target = VisualToolArgHelper.stringArg(args, "target")

        let rawStyle = !VisualToolArgHelper.stringArg(args, "style").isEmpty
            ? VisualToolArgHelper.stringArg(args, "style")
            : VisualToolArgHelper.stringArg(args, "box_style")
        let defaultStyle = TextBoxStyle.fromWire(rawStyle)
        let defaultAlign = VisualOverlayParser.normalizeTextAlign(VisualToolArgHelper.stringArg(args, "align"))
        let fontSizeRaw = VisualOverlayParser.asDouble(args["font_size"])
        let defaultFontSize = max(10.0, min(44.0, fontSizeRaw ?? 15.0))
        let rawAccent = VisualToolArgHelper.stringArg(args, "accent_color")
        let accentColor = VisualToolArgHelper.normalizeAccent(rawAccent)
        let explicitColorForShape = (!rawAccent.isEmpty && accentColor != "theme") ? accentColor : ""

        let inspectScreen = VisualToolArgHelper.boolArg(args, "inspect_screen", defaultValue: true)
        let rawComplexity = VisualToolArgHelper.stringArg(args, "complexity")
        let complexity = rawComplexity.isEmpty ? "auto" : rawComplexity
        let replace = VisualToolArgHelper.boolArg(args, "replace", defaultValue: false)
        let rawDuration = VisualOverlayParser.asDouble(args["duration_sec"]) ?? 60.0
        let durationSec = min(300.0, max(0.0, rawDuration))

        var finalShapes: [DrawShape] = []
        var attachToSharedImage = false
        var modelUsed = ""
        var detailNote = ""

        if VisualToolArgHelper.hasBoxesArg(args) {
            let parsedBoxes = VisualToolArgHelper.parseTextBoxesArg(
                args,
                defaultStyle: defaultStyle,
                defaultAlign: defaultAlign,
                defaultFontSize: defaultFontSize,
                defaultColor: explicitColorForShape
            )
            guard !parsedBoxes.isEmpty else {
                return .fail("Could not parse any valid text boxes from 'boxes_json'.")
            }
            let grounded = await DrawVisionGrounder.groundIfNeeded(
                shapes: parsedBoxes,
                inspectScreen: inspectScreen,
                ctx: ctx
            )
            if let err = grounded.error {
                return .fail(err)
            }
            finalShapes = grounded.shapes
            attachToSharedImage = grounded.attachToSharedImage
            detailNote = grounded.note
        } else if !text.isEmpty {
            var singleDict: [String: Any] = [
                "type": "textbox",
                "text": text,
                "box_style": defaultStyle.rawValue,
                "align": defaultAlign,
                "font_size": defaultFontSize
            ]
            if !title.isEmpty {
                singleDict["title"] = title
            }
            if !target.isEmpty {
                singleDict["target"] = target
            }
            if let xVal = VisualOverlayParser.asDouble(args["x"]) {
                singleDict["x"] = xVal
            }
            if let yVal = VisualOverlayParser.asDouble(args["y"]) {
                singleDict["y"] = yVal
            }
            if let wVal = VisualOverlayParser.asDouble(args["width"]) {
                singleDict["width"] = wVal
            }
            if let hVal = VisualOverlayParser.asDouble(args["height"]) {
                singleDict["height"] = hVal
            }
            if !explicitColorForShape.isEmpty {
                singleDict["color"] = explicitColorForShape
            }

            let parsedSingle = VisualOverlayParser.parseTextBoxArray(
                [singleDict],
                defaultStyle: defaultStyle,
                defaultAlign: defaultAlign,
                defaultFontSize: defaultFontSize,
                defaultColor: explicitColorForShape
            )
            guard !parsedSingle.isEmpty else {
                return .fail("Could not construct valid text box from provided arguments.")
            }
            let grounded = await DrawVisionGrounder.groundIfNeeded(
                shapes: parsedSingle,
                inspectScreen: inspectScreen,
                ctx: ctx
            )
            if let err = grounded.error {
                return .fail(err)
            }
            finalShapes = grounded.shapes
            attachToSharedImage = grounded.attachToSharedImage
            detailNote = grounded.note
        } else if !prompt.isEmpty {
            let apiKey = ctx.keychain.getSecret(.geminiApiKey).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !apiKey.isEmpty else {
                return .fail("Gemini API key is required for Vision text box composition. Add it in Settings -> AI Engine.")
            }

            let route = ModelRouter.route(
                text: prompt,
                settings: ctx.settingsProvider(),
                taskKind: .draw,
                requestedComplexity: complexity
            )
            let normComplexity = complexity.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let lowerModel = route.model.lowercased()
            let composerThinking: ThinkingLevel
            if lowerModel.contains("neon") || (lowerModel.contains("carbon") && normComplexity != "frontier") {
                composerThinking = .low
            } else {
                composerThinking = route.thinkingLevel
            }
            let composerClient = GeminiClient(
                provider: .gemini,
                apiKey: apiKey,
                model: route.model,
                thinkingLevel: composerThinking
            )
            let sharedJpeg = inspectScreen ? ctx.sharedImageProvider() : nil
            let sceneContext = sharedJpeg != nil
                ? "An exact photo/worksheet is attached. Inspect every blank, question, region, or object carefully and align each text box onto exact 0..1000 coordinates (using box_2d or x/y/width) without overlapping neighboring text."
                : "No photo is attached; lay out clean, well-spaced text boxes across the 0..1000 workspace canvas leaving breathing room around edges (60..940)."

            let boxPrompt = """
            Compose on-screen wrapped text box(es) for the following request:
            "\(prompt)"

            Default style: \(defaultStyle.rawValue)
            Default alignment: \(defaultAlign)
            Default font_size: \(Int(defaultFontSize.rounded()))
            Default color: \(accentColor)
            \(sceneContext)

            Output ONLY compact single-line minified JSON (NO indentation, NO markdown fences, NO commentary): a JSON array of 1 to 24 text box objects.
            Schema for each text box object (0..1000 normalized coordinates):
            {"type":"textbox","x":120,"y":180,"width":360,"title":"Optional short header","text":"Wrapped multi-line\\ntext content","box_style":"glass|paper|sticky|transparent|outline","align":"left|center|right","font_size":15,"color":"navy|black|blue|white|amber|cyan|emerald|red|yellow|pink|#RRGGBB","delay_ms":0}
            You may also use "box_2d":[ymin,xmin,ymax,xmax] instead of x/y/width when aligning tightly to a worksheet blank or visual box.
            For white worksheets or static forms, prefer "box_style":"paper" or "transparent" with crisp "navy" or "black" ink. For notes on dark screens, prefer "glass" or "sticky".
            """
            let boxSystem = "You are J.A.R.V.I.S. Vision Text Box Composer. Output strictly a single-line minified JSON array of 1-24 textbox objects with zero prose and zero markdown fences."

            do {
                let rawJson = try await composerClient.generateDeepResponse(
                    prompt: boxPrompt,
                    imageJpeg: sharedJpeg,
                    systemInstruction: boxSystem,
                    maxOutputTokens: 8192,
                    responseMimeType: "application/json"
                )
                let generated = VisualOverlayParser.parseTextBoxes(
                    raw: rawJson,
                    defaultStyle: defaultStyle,
                    defaultAlign: defaultAlign,
                    defaultFontSize: defaultFontSize,
                    defaultColor: explicitColorForShape
                )
                guard !generated.isEmpty else {
                    return .fail("Text box Vision composer did not produce valid text boxes for '\(prompt)'.")
                }
                finalShapes = generated
                attachToSharedImage = (sharedJpeg != nil)
                modelUsed = route.model
                detailNote = sharedJpeg != nil
                    ? " via \(route.model) (grounded on shared image)"
                    : " via \(route.model)"
            } catch {
                return .fail("Text box Vision composer failed: \(error.localizedDescription)")
            }
        } else {
            return .fail("Provide 'text', 'boxes_json', or 'prompt' for add_text_box.")
        }

        let overlayId = "txt_\(UUID().uuidString.prefix(8))"
        let now = Date()
        let expiresAt: Date? = durationSec > 0.0 ? now.addingTimeInterval(durationSec) : nil

        let item = VisualOverlayItem(
            id: overlayId,
            kind: .draw,
            projectionMode: .fullscreen,
            title: title,
            html: "",
            shapes: finalShapes,
            modelUsed: modelUsed,
            position: "top_right",
            accentColor: accentColor,
            durationSec: durationSec,
            createdAt: now,
            expiresAt: expiresAt,
            attachToSharedImage: attachToSharedImage
        )

        await overlayStore.show(item, replace: replace)

        let titleSummary = title.isEmpty ? "" : " '\(title)'"
        return .ok("Added \(finalShapes.count) \(defaultStyle.rawValue) text box(es) on screen\(titleSummary) (overlay_id=\(overlayId))\(detailNote).")
    }
}

/// Projects preset-free transparent animated scene overlays directly onto the workspace or shared photo,
/// or floats bespoke interactive offline HTML/CSS/SVG/Canvas cards.
struct ProjectOnScreenTool: JarvisTool {
    private let overlayStore: VisualOverlayStore

    init(store: VisualOverlayStore) {
        self.overlayStore = store
    }

    let spec = ToolSpec(
        name: "project_on_screen",
        description: "Projects preset-free holographic visualisations directly onto the screen or shared photo. Use mode='fullscreen' (default) for transparent animated SVG/HTML scene projections aligned over the exact shared photo (e.g. animated water cycle over a photo of the sea and clouds) or across the workspace, OR mode='card' for a floating bespoke interactive HTML/CSS/SVG/Canvas card. Pass 'html'/'svg' directly OR pass 'prompt' for Vision Scene Projection mode (automatically routes via ModelRouter to Gemini 4 Neon MEDIUM or Gemini 4 Carbon MEDIUM).",
        riskLevel: .safe,
        params: [
            ToolParamSpec("prompt", "string", "Natural-language scene projection or interactive widget request (e.g. 'Explain the water cycle with rising evaporation waves over the sea, condensation in the clouds, and falling rain')."),
            ToolParamSpec("html", "string", "Optional self-contained offline HTML/CSS/SVG/Canvas/JS markup to project directly."),
            ToolParamSpec("svg", "string", "Optional raw <svg>...</svg> shorthand to project directly."),
            ToolParamSpec(
                "mode",
                "string",
                "Projection mode: 'fullscreen' (default — transparent full-viewport / full-photo scene overlay) or 'card' (floating Stark glass card).",
                enumValues: ["fullscreen", "card"]
            ),
            ToolParamSpec("inspect_screen", "boolean", "When true (default), inspects the currently shared photo/screenshot with Gemini Vision so transparent animated elements align directly over the exact photo regions."),
            ToolParamSpec(
                "complexity",
                "string",
                "Optional model tier override for prompt projection mode: 'auto' (default), 'simple' (Hydrogen), 'complex' (Neon), or 'frontier' (Carbon).",
                enumValues: ["auto", "simple", "complex", "frontier"]
            ),
            ToolParamSpec("title", "string", "Optional short title shown in the projection pill or card header."),
            ToolParamSpec(
                "position",
                "string",
                "Card anchor position when mode='card' (default top_right).",
                enumValues: ["top_right", "top_left", "top_center", "bottom_right", "bottom_left", "center"]
            ),
            ToolParamSpec("card_width", "number", "Optional width in points for mode='card' (default 420)."),
            ToolParamSpec("card_height", "number", "Optional height in points for mode='card' (default 360)."),
            ToolParamSpec(
                "accent_color",
                "string",
                "Accent color override ('theme', 'amber', 'cyan', 'emerald', 'red', 'white', 'yellow', 'pink', or #RRGGBB hex).",
                enumValues: ["theme", "amber", "cyan", "emerald", "red", "white", "yellow", "pink"]
            ),
            ToolParamSpec("duration_sec", "number", "Auto-dismiss timeout in seconds (default 30, clamped 0..300; 0 stays until dismissed)."),
            ToolParamSpec("replace", "boolean", "If true (default), replaces active overlays; if false, stacks alongside active overlays.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let prompt = VisualToolArgHelper.stringArg(args, "prompt")
        let htmlRaw = VisualToolArgHelper.stringArg(args, "html")
        let svgRaw = VisualToolArgHelper.stringArg(args, "svg")
        let directMarkup = !htmlRaw.isEmpty ? htmlRaw : svgRaw

        let mode = ProjectionMode.fromWire(VisualToolArgHelper.stringArg(args, "mode"))
        let inspectScreen = VisualToolArgHelper.boolArg(args, "inspect_screen", defaultValue: true)
        let complexity = VisualToolArgHelper.stringArg(args, "complexity").isEmpty
            ? "auto"
            : VisualToolArgHelper.stringArg(args, "complexity")
        let title = VisualToolArgHelper.stringArg(args, "title")
        let position = VisualToolArgHelper.normalizePosition(VisualToolArgHelper.stringArg(args, "position"))
        let accentColor = VisualToolArgHelper.normalizeAccent(VisualToolArgHelper.stringArg(args, "accent_color"))
        let cardWidth = VisualOverlayParser.asDouble(args["card_width"]) ?? 420.0
        let cardHeight = VisualOverlayParser.asDouble(args["card_height"]) ?? 360.0
        let replace = VisualToolArgHelper.boolArg(args, "replace", defaultValue: true)
        let rawDuration = VisualOverlayParser.asDouble(args["duration_sec"]) ?? 30.0
        let durationSec = min(300.0, max(0.0, rawDuration))

        let sharedJpeg = inspectScreen ? ctx.sharedImageProvider() : nil
        var finalHtml = ""
        var attachToSharedImage = false
        var modelUsed = ""
        var detailNote = ""

        if !directMarkup.isEmpty {
            finalHtml = VisualOverlayParser.stripCodeFences(directMarkup)
            attachToSharedImage = (mode == .fullscreen && sharedJpeg != nil)
            if attachToSharedImage {
                detailNote = " (projected onto shared image)"
            }
        } else if !prompt.isEmpty {
            let apiKey = ctx.keychain.getSecret(.geminiApiKey).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !apiKey.isEmpty else {
                return .fail("Gemini API key is required for AI scene projection. Add it in Settings -> AI Engine.")
            }

            let route = ModelRouter.route(
                text: prompt,
                settings: ctx.settingsProvider(),
                taskKind: .project,
                requestedComplexity: complexity
            )
            let projClient = GeminiClient(
                provider: .gemini,
                apiKey: apiKey,
                model: route.model,
                thinkingLevel: route.thinkingLevel
            )

            let projPrompt: String
            let projSystem: String
            if mode == .fullscreen && sharedJpeg != nil {
                projPrompt = """
                Create a transparent full-frame animated SVG/HTML holographic scene projection directly over the attached photo for:
                "\(prompt)"

                Requirements:
                1. Inspect the exact visual regions in the attached photo (e.g. sea/water surface, sky/clouds, mountains, objects, UI regions) and align every animated graphic, flow arrow, wave, particle, and callout pill precisely onto those exact coordinates using an inline `<svg viewBox="0 0 1000 1000" preserveAspectRatio="none" style="width:100%;height:100%;background:transparent;">`.
                2. Background MUST stay 100% transparent so the underlying photo shines through completely unobstructed.
                3. Include smooth, vivid CSS `@keyframes` animations (e.g. rising wavy heat/evaporation lines, swirling condensation loops, falling rain droplets, pulsing flow paths, glowing arrowheads).
                4. Style every text label inside a crisp compact dark translucent pill (`rgba(8, 10, 16, 0.78)` with subtle colored border) so labels remain razor-sharp over both bright sky and dark water.
                5. 100% self-contained offline markup — ZERO external URLs, CDNs, scripts, or web fonts.
                Output ONLY raw HTML/SVG markup with zero markdown fences or prose.
                """
                projSystem = "You are J.A.R.V.I.S. Vision Scene Projection Architect. Output strictly clean, transparent-background, self-contained animated HTML/SVG markup aligned to the attached photo."
            } else if mode == .fullscreen {
                projPrompt = """
                Create a transparent full-viewport animated SVG/HTML holographic projection for:
                "\(prompt)"

                Requirements:
                1. Use an inline responsive `<svg viewBox="0 0 1000 1000" preserveAspectRatio="xMidYMid meet" style="width:100%;height:100%;background:transparent;">` or transparent positioned HTML with smooth CSS `@keyframes` animations.
                2. Background MUST stay 100% transparent (never paint a solid full-screen backdrop).
                3. Use crisp Stark holographic contrast, legible dark translucent label pills, and `--accent` / `#52D6FC` / `#F0B44C` / `#34D399` highlights.
                4. 100% self-contained offline markup — ZERO external URLs, CDNs, or web fonts.
                Output ONLY raw HTML/SVG markup with zero markdown fences or prose.
                """
                projSystem = "You are J.A.R.V.I.S. Holographic Projection Architect. Output strictly clean, transparent-background, self-contained animated HTML/SVG markup."
            } else {
                projPrompt = """
                Build a bespoke, self-contained offline interactive HTML/CSS/SVG/Canvas widget card for:
                "\(prompt)"

                Requirements:
                1. Style using Stark HUD CSS variables (`--accent`, `--accent-soft`, `--text`, `--muted`, `--border`) on a transparent background (the host provides the dark glass card frame).
                2. Keep layout clean, responsive, legible, and visually rich (diagrams, live SVG charts, gauges, tables, or interactive controls).
                3. 100% offline — ZERO external URLs, CDNs, or remote images.
                Output ONLY raw HTML/SVG markup with zero markdown fences or prose.
                """
                projSystem = "You are J.A.R.V.I.S. Interactive HUD Widget Architect. Output strictly clean, self-contained offline HTML/SVG markup."
            }

            do {
                let rawMarkup = try await projClient.generateDeepResponse(
                    prompt: projPrompt,
                    imageJpeg: sharedJpeg,
                    systemInstruction: projSystem,
                    maxOutputTokens: 12288
                )
                let cleaned = VisualOverlayParser.stripCodeFences(rawMarkup).trimmingCharacters(in: .whitespacesAndNewlines)
                guard !cleaned.isEmpty, cleaned.contains("<"), cleaned.contains(">") else {
                    return .fail("Scene projection model did not return valid HTML/SVG markup for '\(prompt)'.")
                }
                finalHtml = cleaned
                attachToSharedImage = (mode == .fullscreen && sharedJpeg != nil)
                modelUsed = route.model
                detailNote = attachToSharedImage
                    ? " via \(route.model) (scene-projected onto shared image)"
                    : " via \(route.model)"
            } catch {
                return .fail("Scene projection failed: \(error.localizedDescription)")
            }
        } else {
            return .fail("Provide 'prompt', 'html', or 'svg' for project_on_screen.")
        }

        let overlayId = "prj_\(UUID().uuidString.prefix(8))"
        let now = Date()
        let expiresAt: Date? = durationSec > 0.0 ? now.addingTimeInterval(durationSec) : nil

        let item = VisualOverlayItem(
            id: overlayId,
            kind: .project,
            projectionMode: mode,
            title: title,
            html: finalHtml,
            shapes: [],
            modelUsed: modelUsed,
            position: position,
            accentColor: accentColor,
            cardWidth: cardWidth,
            cardHeight: cardHeight,
            durationSec: durationSec,
            createdAt: now,
            expiresAt: expiresAt,
            attachToSharedImage: attachToSharedImage
        )

        await overlayStore.show(item, replace: replace)

        let titleSummary = title.isEmpty ? "" : " '\(title)'"
        return .ok("Projected \(mode.rawValue) visual\(titleSummary) (overlay_id=\(overlayId))\(detailNote).")
    }
}

/// Dismisses a specific active drawing or projection by ID, or erases all active visuals when omitted.
struct DismissVisualOverlayTool: JarvisTool {
    private let overlayStore: VisualOverlayStore

    init(store: VisualOverlayStore) {
        self.overlayStore = store
    }

    let spec = ToolSpec(
        name: "dismiss_visual_overlay",
        description: "Dismisses a specific active drawing or projection by overlay_id, or erases all active drawings and projections when overlay_id is omitted.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("overlay_id", "string", "Optional overlay_id to dismiss. Leave empty to clear all active drawings and projections.")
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
