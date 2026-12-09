import CoreGraphics
import Foundation
import UIKit

typealias VisualDrawBrush = DrawBrush
typealias ImageCanvasBrush = DrawBrush
typealias VisualDrawShape = DrawShape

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

/// Physical, studio, and holographic brush styles for `draw_on_screen` and `edit_image_window`.
enum DrawBrush: String, Codable, CaseIterable, Sendable {
    case marker
    case highlighter
    case pen
    case neon
    case pencil
    case airbrush
    case calligraphy
    case eraser

    /// The 7 active drawing brushes (excluding eraser, which has its own dedicated tool button).
    static let drawingBrushes: [DrawBrush] = [
        .marker, .pen, .highlighter, .neon, .pencil, .airbrush, .calligraphy
    ]

    var defaultStrokeWidth: Double {
        switch self {
        case .marker: return 5.0
        case .highlighter: return 16.0
        case .pen: return 2.2
        case .neon: return 3.5
        case .pencil: return 2.8
        case .airbrush: return 18.0
        case .calligraphy: return 7.0
        case .eraser: return 18.0
        }
    }

    var shortDisplayName: String {
        switch self {
        case .marker: return "Marker"
        case .highlighter: return "Hi-Lite"
        case .pen: return "Pen"
        case .neon: return "Neon"
        case .pencil: return "Pencil"
        case .airbrush: return "Airbrush"
        case .calligraphy: return "Callig"
        case .eraser: return "Eraser"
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
        case "pen", "fine", "ink", "thin", "stylus":
            return .pen
        case "neon", "laser", "glow", "hologram", "holo", "stark":
            return .neon
        case "pencil", "graphite", "sketch_pencil", "charcoal":
            return .pencil
        case "airbrush", "spray", "mist", "soft_brush", "feather", "shadow_brush":
            return .airbrush
        case "calligraphy", "nib", "fountain", "chisel_nib", "broad_nib", "brush_pen":
            return .calligraphy
        case "eraser", "erase", "rubber", "clear_stroke":
            return .eraser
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

/// Pure-Swift SVG path command parsed from an `svg_path` `d` string (`M/m`, `L/l`, `H/h`, `V/v`, `Q/q`, `C/c`, `S/s`, `T/t`, `Z/z`).
enum SvgPathCommand: Equatable, Sendable {
    case moveTo(x: Double, y: Double, relative: Bool)
    case lineTo(x: Double, y: Double, relative: Bool)
    case horizontalLineTo(x: Double, relative: Bool)
    case verticalLineTo(y: Double, relative: Bool)
    case quadCurveTo(cx: Double, cy: Double, x: Double, y: Double, relative: Bool)
    case smoothQuadCurveTo(x: Double, y: Double, relative: Bool)
    case cubicCurveTo(c1x: Double, c1y: Double, c2x: Double, c2y: Double, x: Double, y: Double, relative: Bool)
    case smoothCubicCurveTo(c2x: Double, c2y: Double, x: Double, y: Double, relative: Bool)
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
    // Phase 3 styling & rich primitives
    let opacity: Double
    let rotation: Double
    let fillGradient: [String]
    let gradientType: String
    let shadow: Bool
    let arrowHead: String
    let tailX: Double
    let tailY: Double
    let calloutStyle: String
    let sides: Int
    let innerRadius: Double
    let braceStyle: String
    let braceSide: String
    let iconName: String
    let group: String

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
        editable: Bool = true,
        opacity: Double = 1.0,
        rotation: Double = 0.0,
        fillGradient: [String] = [],
        gradientType: String = "linear",
        shadow: Bool = false,
        arrowHead: String = "single",
        tailX: Double = -1.0,
        tailY: Double = -1.0,
        calloutStyle: String = "speech",
        sides: Int = 5,
        innerRadius: Double = 0.0,
        braceStyle: String = "curly",
        braceSide: String = "auto",
        iconName: String = "",
        group: String = ""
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
        self.opacity = max(0.05, min(1.0, opacity))
        self.rotation = rotation
        self.fillGradient = fillGradient
        self.gradientType = gradientType
        self.shadow = shadow
        self.arrowHead = arrowHead
        self.tailX = tailX
        self.tailY = tailY
        self.calloutStyle = calloutStyle
        self.sides = max(3, min(32, sides))
        self.innerRadius = max(0.0, innerRadius)
        self.braceStyle = braceStyle
        self.braceSide = braceSide
        self.iconName = iconName
        self.group = group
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
            editable: editable,
            opacity: opacity,
            rotation: rotation,
            fillGradient: fillGradient,
            gradientType: gradientType,
            shadow: shadow,
            arrowHead: arrowHead,
            tailX: tailX,
            tailY: tailY,
            calloutStyle: calloutStyle,
            sides: sides,
            innerRadius: innerRadius,
            braceStyle: braceStyle,
            braceSide: braceSide,
            iconName: iconName,
            group: group
        )
    }

    func withDelayMs(_ newDelayMs: Int, id newId: String? = nil) -> DrawShape {
        DrawShape(
            id: newId ?? id,
            type: type,
            points: points,
            x1: x1,
            y1: y1,
            x2: x2,
            y2: y2,
            rx: rx,
            ry: ry,
            cornerRadius: cornerRadius,
            curve: curve,
            text: text,
            label: label,
            color: color,
            strokeWidth: strokeWidth,
            brush: brush,
            delayMs: max(0, newDelayMs),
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
            editable: editable,
            opacity: opacity,
            rotation: rotation,
            fillGradient: fillGradient,
            gradientType: gradientType,
            shadow: shadow,
            arrowHead: arrowHead,
            tailX: tailX,
            tailY: tailY,
            calloutStyle: calloutStyle,
            sides: sides,
            innerRadius: innerRadius,
            braceStyle: braceStyle,
            braceSide: braceSide,
            iconName: iconName,
            group: group
        )
    }

    func boundingBox01() -> (minX: Double, minY: Double, maxX: Double, maxY: Double) {
        switch type {
        case "freehand", "polygon", "star":
            if !points.isEmpty {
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
                return (minX, minY, maxX, maxY)
            }
            return (max(0.0, x1 - rx), max(0.0, y1 - ry), min(1.0, x1 + rx), min(1.0, y1 + ry))
        case "circle":
            let rX = max(0.015, rx)
            let rY = max(0.015, ry)
            return (max(0.0, x1 - rX), max(0.0, y1 - rY), min(1.0, x1 + rX), min(1.0, y1 + rY))
        case "badge_icon":
            let r = max(0.025, rx > 0.0 ? rx : 0.03)
            return (max(0.0, x1 - r), max(0.0, y1 - r), min(1.0, x1 + r), min(1.0, y1 + r))
        case "text":
            return (max(0.0, x1 - 0.08), max(0.0, y1 - 0.03), min(1.0, x1 + 0.08), min(1.0, y1 + 0.03))
        case "textbox":
            let left = min(x1, x2 > x1 ? x2 : min(1.0, x1 + 0.30))
            let right = max(x1 + 0.08, x2 > x1 ? x2 : min(1.0, x1 + 0.30))
            let bottom = y2 > y1 ? y2 : min(1.0, y1 + 0.12)
            return (left, y1, right, bottom)
        case "svg_path":
            if let b = VisualOverlayParser.svgPathBoundingBox01(svgPath) {
                return b
            }
            return (0.1, 0.1, 0.9, 0.9)
        default:
            let minX = min(x1, x2)
            let maxX = max(x1, x2)
            let minY = min(y1, y2)
            let maxY = max(y1, y2)
            return (minX, minY, maxX, maxY)
        }
    }

    func translated(dx01: Double, dy01: Double) -> DrawShape {
        let clamp = VisualOverlayParser.clamp01
        let shiftedPts: [DrawPoint] = points.map { (pt: DrawPoint) -> DrawPoint in
            DrawPoint(x: clamp(pt.x + dx01), y: clamp(pt.y + dy01))
        }
        let shiftedTailX: Double = tailX >= 0.0 ? clamp(tailX + dx01) : tailX
        let shiftedTailY: Double = tailY >= 0.0 ? clamp(tailY + dy01) : tailY
        let shiftedSvg = svgPath.isEmpty
            ? svgPath
            : VisualOverlayParser.translateSvgPath(svgPath, dx01: dx01, dy01: dy01)
        let nextY2: Double = (type == "textbox" && y2 <= 0.0) ? 0.0 : clamp(y2 + dy01)
        return DrawShape(
            id: id,
            type: type,
            points: shiftedPts,
            x1: clamp(x1 + dx01),
            y1: clamp(y1 + dy01),
            x2: clamp(x2 + dx01),
            y2: nextY2,
            rx: rx,
            ry: ry,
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
            svgPath: shiftedSvg,
            target: target,
            fromTarget: fromTarget,
            toTarget: toTarget,
            title: title,
            boxStyle: boxStyle,
            textAlign: textAlign,
            editable: editable,
            opacity: opacity,
            rotation: rotation,
            fillGradient: fillGradient,
            gradientType: gradientType,
            shadow: shadow,
            arrowHead: arrowHead,
            tailX: shiftedTailX,
            tailY: shiftedTailY,
            calloutStyle: calloutStyle,
            sides: sides,
            innerRadius: innerRadius,
            braceStyle: braceStyle,
            braceSide: braceSide,
            iconName: iconName,
            group: group
        )
    }

    func movedTo(x01: Double, y01: Double) -> DrawShape {
        let bbox = boundingBox01()
        let curCenterX = (bbox.minX + bbox.maxX) * 0.5
        let curCenterY = (bbox.minY + bbox.maxY) * 0.5
        return translated(dx01: x01 - curCenterX, dy01: y01 - curCenterY)
    }

    func scaled(factor: Double, aroundX01: Double? = nil, aroundY01: Double? = nil) -> DrawShape {
        let clampedFactor = max(0.15, min(5.0, factor.isFinite ? factor : 1.0))
        let clamp = VisualOverlayParser.clamp01
        let bbox = boundingBox01()
        let pivotX = aroundX01 ?? ((bbox.minX + bbox.maxX) * 0.5)
        let pivotY = aroundY01 ?? ((bbox.minY + bbox.maxY) * 0.5)

        func scaleX(_ v: Double) -> Double {
            clamp(pivotX + (v - pivotX) * clampedFactor)
        }
        func scaleY(_ v: Double) -> Double {
            clamp(pivotY + (v - pivotY) * clampedFactor)
        }

        let scaledPts: [DrawPoint] = points.map { (pt: DrawPoint) -> DrawPoint in
            DrawPoint(x: scaleX(pt.x), y: scaleY(pt.y))
        }
        let nextX1 = scaleX(x1)
        let nextY1 = scaleY(y1)
        let nextX2: Double
        let nextY2: Double
        if type == "textbox" {
            let curRight = x2 > x1 ? x2 : min(1.0, x1 + 0.30)
            nextX2 = max(min(1.0, nextX1 + 0.06), scaleX(curRight))
            nextY2 = y2 <= 0.0 ? 0.0 : max(min(1.0, nextY1 + 0.04), scaleY(y2))
        } else {
            nextX2 = scaleX(x2)
            nextY2 = scaleY(y2)
        }
        let nextRx = rx > 0.0 ? max(0.005, min(0.5, rx * clampedFactor)) : rx
        let nextRy = ry > 0.0 ? max(0.005, min(0.5, ry * clampedFactor)) : ry
        let nextInnerRadius = innerRadius > 0.0 ? max(0.003, min(0.5, innerRadius * clampedFactor)) : innerRadius
        let nextTailX = tailX >= 0.0 ? scaleX(tailX) : tailX
        let nextTailY = tailY >= 0.0 ? scaleY(tailY) : tailY
        let nextSvg = svgPath.isEmpty
            ? svgPath
            : VisualOverlayParser.scaleSvgPath(svgPath, factor: clampedFactor, pivotX01: pivotX, pivotY01: pivotY)
        let nextTextSize = type == "text"
            ? max(10.0, min(64.0, textSize * clampedFactor))
            : textSize

        return DrawShape(
            id: id,
            type: type,
            points: scaledPts,
            x1: nextX1,
            y1: nextY1,
            x2: nextX2,
            y2: nextY2,
            rx: nextRx,
            ry: nextRy,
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
            textSize: nextTextSize,
            svgPath: nextSvg,
            target: target,
            fromTarget: fromTarget,
            toTarget: toTarget,
            title: title,
            boxStyle: boxStyle,
            textAlign: textAlign,
            editable: editable,
            opacity: opacity,
            rotation: rotation,
            fillGradient: fillGradient,
            gradientType: gradientType,
            shadow: shadow,
            arrowHead: arrowHead,
            tailX: nextTailX,
            tailY: nextTailY,
            calloutStyle: calloutStyle,
            sides: sides,
            innerRadius: nextInnerRadius,
            braceStyle: braceStyle,
            braceSide: braceSide,
            iconName: iconName,
            group: group
        )
    }

    /// Rigidly rotates this shape clockwise by `angleDeg` around `(pivotX, pivotY)` in normalized `0..1` space.
    /// Vertex/path shapes (`freehand`, `line`, `arrow`, `bracket`, `svg_path`, vertex `polygon`/`star`) rotate their
    /// coordinates directly without incrementing `rotation` (avoiding double-rotation); box/center shapes orbit their
    /// center rigidly around the pivot and accumulate `rotation`.
    func rotated(byDegrees angleDeg: Double, pivotX: Double? = nil, pivotY: Double? = nil) -> DrawShape {
        guard angleDeg.isFinite, abs(angleDeg) >= 0.0001 else { return self }
        let clamp = VisualOverlayParser.clamp01
        let bbox = boundingBox01()
        let px = pivotX ?? ((bbox.minX + bbox.maxX) * 0.5)
        let py = pivotY ?? ((bbox.minY + bbox.maxY) * 0.5)
        let rad = angleDeg * Double.pi / 180.0
        let cosA = cos(rad)
        let sinA = sin(rad)

        func rot01(_ x: Double, _ y: Double) -> (Double, Double) {
            let dx = x - px
            let dy = y - py
            return (clamp(px + dx * cosA - dy * sinA), clamp(py + dx * sinA + dy * cosA))
        }

        func normDeg(_ deg: Double) -> Double {
            var v = deg.truncatingRemainder(dividingBy: 360.0)
            if abs(v) < 0.0001 { v = 0.0 }
            return v
        }

        var nextPoints = points
        var nextX1 = x1
        var nextY1 = y1
        var nextX2 = x2
        var nextY2 = y2
        var nextRx = rx
        var nextRy = ry
        var nextSvg = svgPath
        var nextTailX = tailX
        var nextTailY = tailY
        var nextRotation = rotation

        switch type {
        case "freehand":
            if !points.isEmpty {
                var minX = 1.0; var minY = 1.0; var maxX = 0.0; var maxY = 0.0
                nextPoints = points.map { (pt: DrawPoint) -> DrawPoint in
                    let (nx, ny) = rot01(pt.x, pt.y)
                    minX = min(minX, nx); minY = min(minY, ny)
                    maxX = max(maxX, nx); maxY = max(maxY, ny)
                    return DrawPoint(x: nx, y: ny)
                }
                nextX1 = minX; nextY1 = minY; nextX2 = maxX; nextY2 = maxY
            } else {
                let (nx1, ny1) = rot01(x1, y1)
                let (nx2, ny2) = rot01(x2, y2)
                nextX1 = nx1; nextY1 = ny1; nextX2 = nx2; nextY2 = ny2
            }

        case "polygon", "star":
            if !points.isEmpty {
                var minX = 1.0; var minY = 1.0; var maxX = 0.0; var maxY = 0.0
                nextPoints = points.map { (pt: DrawPoint) -> DrawPoint in
                    let (nx, ny) = rot01(pt.x, pt.y)
                    minX = min(minX, nx); minY = min(minY, ny)
                    maxX = max(maxX, nx); maxY = max(maxY, ny)
                    return DrawPoint(x: nx, y: ny)
                }
                let cx = (minX + maxX) * 0.5
                let cy = (minY + maxY) * 0.5
                nextRx = max(0.015, (maxX - minX) * 0.5)
                nextRy = max(0.015, (maxY - minY) * 0.5)
                nextX1 = cx
                nextY1 = cy
                nextX2 = clamp(cx + nextRx)
                nextY2 = clamp(cy + nextRy)
            } else {
                let (nx1, ny1) = rot01(x1, y1)
                nextX1 = nx1
                nextY1 = ny1
                nextX2 = clamp(nx1 + rx)
                nextY2 = clamp(ny1 + ry)
                nextRotation = normDeg(rotation + angleDeg)
            }

        case "line", "arrow", "bracket":
            let (nx1, ny1) = rot01(x1, y1)
            let (nx2, ny2) = rot01(x2, y2)
            nextX1 = nx1; nextY1 = ny1; nextX2 = nx2; nextY2 = ny2

        case "svg_path":
            if !svgPath.isEmpty {
                nextSvg = VisualOverlayParser.rotateSvgPath(svgPath, angleDeg: angleDeg, pivotX01: px, pivotY01: py)
            }

        case "circle", "badge_icon", "text":
            let (nx1, ny1) = rot01(x1, y1)
            nextX1 = nx1
            nextY1 = ny1
            if type != "text" {
                nextX2 = clamp(nx1 + rx)
                nextY2 = clamp(ny1 + ry)
            }
            nextRotation = normDeg(rotation + angleDeg)

        default:
            let curCx = (bbox.minX + bbox.maxX) * 0.5
            let curCy = (bbox.minY + bbox.maxY) * 0.5
            let (newCx, newCy) = rot01(curCx, curCy)
            let shiftX = newCx - curCx
            let shiftY = newCy - curCy
            nextX1 = clamp(x1 + shiftX)
            nextY1 = clamp(y1 + shiftY)
            nextX2 = clamp(x2 + shiftX)
            nextY2 = (type == "textbox" && y2 <= 0.0) ? 0.0 : clamp(y2 + shiftY)
            if tailX >= 0.0 { nextTailX = clamp(tailX + shiftX) }
            if tailY >= 0.0 { nextTailY = clamp(tailY + shiftY) }
            nextRotation = normDeg(rotation + angleDeg)
        }

        return DrawShape(
            id: id,
            type: type,
            points: nextPoints,
            x1: nextX1,
            y1: nextY1,
            x2: nextX2,
            y2: nextY2,
            rx: nextRx,
            ry: nextRy,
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
            svgPath: nextSvg,
            target: target,
            fromTarget: fromTarget,
            toTarget: toTarget,
            title: title,
            boxStyle: boxStyle,
            textAlign: textAlign,
            editable: editable,
            opacity: opacity,
            rotation: nextRotation,
            fillGradient: fillGradient,
            gradientType: gradientType,
            shadow: shadow,
            arrowHead: arrowHead,
            tailX: nextTailX,
            tailY: nextTailY,
            calloutStyle: calloutStyle,
            sides: sides,
            innerRadius: innerRadius,
            braceStyle: braceStyle,
            braceSide: braceSide,
            iconName: iconName,
            group: group
        )
    }

    func restyled(
        color: String? = nil,
        brush: DrawBrush? = nil,
        strokeWidth: Double? = nil,
        opacity: Double? = nil,
        rotation: Double? = nil,
        fill: Bool? = nil,
        text: String? = nil,
        label: String? = nil,
        shadow: Bool? = nil,
        arrowHead: String? = nil,
        group: String? = nil
    ) -> DrawShape {
        DrawShape(
            id: id,
            type: type,
            points: points,
            x1: x1,
            y1: y1,
            x2: x2,
            y2: y2,
            rx: rx,
            ry: ry,
            cornerRadius: cornerRadius,
            curve: curve,
            text: text ?? self.text,
            label: label ?? self.label,
            color: color ?? self.color,
            strokeWidth: strokeWidth ?? self.strokeWidth,
            brush: brush ?? self.brush,
            delayMs: delayMs,
            smooth: smooth,
            closed: closed,
            fill: fill ?? self.fill,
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
            editable: editable,
            opacity: opacity ?? self.opacity,
            rotation: rotation ?? self.rotation,
            fillGradient: fillGradient,
            gradientType: gradientType,
            shadow: shadow ?? self.shadow,
            arrowHead: arrowHead ?? self.arrowHead,
            tailX: tailX,
            tailY: tailY,
            calloutStyle: calloutStyle,
            sides: sides,
            innerRadius: innerRadius,
            braceStyle: braceStyle,
            braceSide: braceSide,
            iconName: iconName,
            group: group ?? self.group
        )
    }

    /// Serializes this screen shape into a normalized `0..1000` `ImageCanvasEngine` vector layer dictionary.
    func toVectorDict(defaultColor: String = "amber") -> [String: Any] {
        let resolvedColor = color.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? defaultColor : color
        var dict: [String: Any] = [
            "op": "draw",
            "id": id,
            "shape": type,
            "type": type,
            "brush": brush.rawValue,
            "color": resolvedColor,
            "stroke_width": strokeWidth,
            "opacity": opacity,
            "rotation": rotation,
            "fill": fill,
            "dashed": dashed,
            "closed": closed,
            "smooth": smooth,
            "shadow": shadow,
            "badge": badge,
            "font_size": textSize,
            "corner_radius": cornerRadius
        ]
        if !fillGradient.isEmpty {
            dict["fill_gradient"] = fillGradient
            dict["gradient_type"] = gradientType
        }
        if !label.isEmpty {
            dict["label"] = label
        }
        if !text.isEmpty {
            dict["text"] = text
        }
        if !title.isEmpty {
            dict["title"] = title
        }
        if !group.isEmpty {
            dict["group"] = group
        }

        switch type {
        case "freehand":
            let pairs: [[Double]] = points.map { (pt: DrawPoint) -> [Double] in
                [pt.x * 1000.0, pt.y * 1000.0]
            }
            dict["points"] = pairs
        case "line", "arrow":
            dict["x1"] = x1 * 1000.0
            dict["y1"] = y1 * 1000.0
            dict["x2"] = x2 * 1000.0
            dict["y2"] = y2 * 1000.0
            dict["curve"] = curve
            dict["arrow_head"] = arrowHead
        case "rect":
            dict["box"] = [x1 * 1000.0, y1 * 1000.0, x2 * 1000.0, y2 * 1000.0]
        case "circle":
            dict["cx"] = x1 * 1000.0
            dict["cy"] = y1 * 1000.0
            dict["rx"] = rx * 1000.0
            dict["ry"] = ry * 1000.0
        case "text":
            dict["x"] = x1 * 1000.0
            dict["y"] = y1 * 1000.0
        case "textbox":
            dict["x"] = x1 * 1000.0
            dict["y"] = y1 * 1000.0
            dict["width"] = max(80.0, (x2 - x1) * 1000.0)
            if y2 > y1 {
                dict["height"] = (y2 - y1) * 1000.0
            }
            dict["box_style"] = boxStyle.rawValue
            dict["align"] = textAlign
        case "svg_path":
            dict["svg_path"] = svgPath
        case "callout":
            dict["box"] = [x1 * 1000.0, y1 * 1000.0, x2 * 1000.0, y2 * 1000.0]
            if tailX >= 0.0 && tailY >= 0.0 {
                dict["tail"] = [tailX * 1000.0, tailY * 1000.0]
            }
            dict["callout_style"] = calloutStyle
            dict["align"] = textAlign
        case "polygon", "star":
            if !points.isEmpty {
                let pairs: [[Double]] = points.map { (pt: DrawPoint) -> [Double] in
                    [pt.x * 1000.0, pt.y * 1000.0]
                }
                dict["points"] = pairs
            }
            dict["cx"] = x1 * 1000.0
            dict["cy"] = y1 * 1000.0
            dict["radius"] = max(rx, ry) * 1000.0
            dict["sides"] = sides
            if innerRadius > 0.0 {
                dict["inner_radius"] = innerRadius * 1000.0
            }
        case "bracket":
            dict["x1"] = x1 * 1000.0
            dict["y1"] = y1 * 1000.0
            dict["x2"] = x2 * 1000.0
            dict["y2"] = y2 * 1000.0
            dict["brace_style"] = braceStyle
            dict["side"] = braceSide
        case "badge_icon":
            dict["x"] = x1 * 1000.0
            dict["y"] = y1 * 1000.0
            dict["radius"] = max(0.015, rx > 0.0 ? rx : 0.026) * 1000.0
            dict["icon"] = iconName.isEmpty ? "check" : iconName
        default:
            break
        }
        return dict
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
    let pinned: Bool
    let streamingStatus: String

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
        durationSec: Double = 60.0,
        createdAt: Date = Date(),
        expiresAt: Date? = nil,
        attachToSharedImage: Bool = false,
        pinned: Bool = false,
        streamingStatus: String = ""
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
        self.pinned = pinned
        self.streamingStatus = streamingStatus
        if pinned || !streamingStatus.isEmpty {
            self.expiresAt = nil
        } else {
            self.expiresAt = expiresAt ?? (self.durationSec > 0.0 ? createdAt.addingTimeInterval(self.durationSec) : nil)
        }
        self.attachToSharedImage = attachToSharedImage
    }

    func withShapes(_ newShapes: [DrawShape]) -> VisualOverlayItem {
        VisualOverlayItem(
            id: id,
            kind: kind,
            projectionMode: projectionMode,
            title: title,
            html: html,
            shapes: newShapes,
            modelUsed: modelUsed,
            position: position,
            accentColor: accentColor,
            cardWidth: cardWidth,
            cardHeight: cardHeight,
            durationSec: durationSec,
            createdAt: createdAt,
            expiresAt: expiresAt,
            attachToSharedImage: attachToSharedImage,
            pinned: pinned,
            streamingStatus: streamingStatus
        )
    }

    func withPinned(_ isPinned: Bool) -> VisualOverlayItem {
        let nextExpires: Date? = (isPinned || !streamingStatus.isEmpty)
            ? nil
            : (durationSec > 0.0 ? Date().addingTimeInterval(durationSec) : nil)
        return VisualOverlayItem(
            id: id,
            kind: kind,
            projectionMode: projectionMode,
            title: title,
            html: html,
            shapes: shapes,
            modelUsed: modelUsed,
            position: position,
            accentColor: accentColor,
            cardWidth: cardWidth,
            cardHeight: cardHeight,
            durationSec: durationSec,
            createdAt: createdAt,
            expiresAt: nextExpires,
            attachToSharedImage: attachToSharedImage,
            pinned: isPinned,
            streamingStatus: streamingStatus
        )
    }

    func withStreamingUpdate(
        shapes newShapes: [DrawShape]? = nil,
        title newTitle: String? = nil,
        streamingStatus newStatus: String? = nil,
        refreshExpiry: Bool = false
    ) -> VisualOverlayItem {
        let resolvedStatus = newStatus ?? streamingStatus
        let resolvedExpires: Date?
        if pinned || !resolvedStatus.isEmpty {
            resolvedExpires = nil
        } else if refreshExpiry {
            resolvedExpires = durationSec > 0.0 ? Date().addingTimeInterval(durationSec) : nil
        } else {
            resolvedExpires = expiresAt ?? (durationSec > 0.0 ? Date().addingTimeInterval(durationSec) : nil)
        }
        return VisualOverlayItem(
            id: id,
            kind: kind,
            projectionMode: projectionMode,
            title: newTitle ?? title,
            html: html,
            shapes: newShapes ?? shapes,
            modelUsed: modelUsed,
            position: position,
            accentColor: accentColor,
            cardWidth: cardWidth,
            cardHeight: cardHeight,
            durationSec: durationSec,
            createdAt: createdAt,
            expiresAt: resolvedExpires,
            attachToSharedImage: attachToSharedImage,
            pinned: pinned,
            streamingStatus: resolvedStatus
        )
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
    static let maxDrawShapes = 96
    static let maxPointsPerStroke = 512
    static let maxSvgCommands = 1024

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
        var usedIds = Set<String>()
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

            if let shape = parseSingleDrawShape(dict, index: index, defaultBrush: .pen, defaultDelayMs: index * 110, usedIds: &usedIds) {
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

    /// Generates a clean unique semantic shape ID (e.g. `"top_hat_brim"`, `"arrow_1"`, `"note_1"`).
    static func makeSemanticShapeId(
        explicitId: String = "",
        type: String,
        label: String = "",
        title: String = "",
        target: String = "",
        iconName: String = "",
        index: Int,
        usedIds: inout Set<String>
    ) -> String {
        func slugify(_ raw: String) -> String {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            guard !trimmed.isEmpty else { return "" }
            var out = ""
            var lastWasUnderscore = false
            for ch in trimmed {
                if ch.isASCII && (ch.isLetter || ch.isNumber) {
                    out.append(ch)
                    lastWasUnderscore = false
                } else if !out.isEmpty && !lastWasUnderscore {
                    out.append("_")
                    lastWasUnderscore = true
                }
                if out.count >= 28 { break }
            }
            while out.hasSuffix("_") { out.removeLast() }
            return out
        }

        let cleanExplicit = slugify(explicitId)
        let base: String
        if !cleanExplicit.isEmpty {
            base = cleanExplicit
        } else {
            let semanticSource = [label, title, target, iconName]
                .map { slugify($0) }
                .first { !$0.isEmpty } ?? ""
            if !semanticSource.isEmpty {
                base = semanticSource
            } else {
                let typeSlug: String
                switch type {
                case "textbox": typeSlug = "note"
                case "svg_path": typeSlug = "path"
                case "badge_icon": typeSlug = "badge"
                default: typeSlug = slugify(type).isEmpty ? "shape" : slugify(type)
                }
                base = "\(typeSlug)_\(index + 1)"
            }
        }

        if usedIds.insert(base).inserted {
            return base
        }
        var suffix = 2
        while true {
            let candidate = "\(base)_\(suffix)"
            if usedIds.insert(candidate).inserted {
                return candidate
            }
            suffix += 1
        }
    }

    static func parseDrawShapeArray(_ array: [Any], defaultBrush: DrawBrush = .marker) -> [DrawShape] {
        var shapes: [DrawShape] = []
        shapes.reserveCapacity(min(array.count, maxDrawShapes))
        var usedIds = Set<String>()

        for (index, entry) in array.enumerated() {
            if shapes.count >= maxDrawShapes { break }
            guard let dict = entry as? [String: Any] else { continue }
            if let shape = parseSingleDrawShape(dict, index: index, defaultBrush: defaultBrush, defaultDelayMs: 0, usedIds: &usedIds) {
                shapes.append(shape)
            }
        }
        return shapes
    }

    /// Parses a single incrementally streamed `{...}` shape dictionary with `delayMs = 0` for immediate live rendering.
    static func parseStreamedShapeDict(
        _ dict: [String: Any],
        index: Int,
        defaultBrush: DrawBrush = .marker,
        usedIds: inout Set<String>
    ) -> DrawShape? {
        parseSingleDrawShape(
            dict,
            index: index,
            defaultBrush: defaultBrush,
            defaultDelayMs: 0,
            usedIds: &usedIds
        )
    }

    static func normalizeGroupName(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !trimmed.isEmpty else { return "" }
        var out = ""
        var lastWasUnderscore = false
        for ch in trimmed {
            if ch.isASCII && (ch.isLetter || ch.isNumber) {
                out.append(ch)
                lastWasUnderscore = false
            } else if !out.isEmpty && !lastWasUnderscore {
                out.append("_")
                lastWasUnderscore = true
            }
            if out.count >= 32 { break }
        }
        while out.hasSuffix("_") { out.removeLast() }
        return out
    }

    private static func parseSingleDrawShape(
        _ dict: [String: Any],
        index: Int,
        defaultBrush: DrawBrush,
        defaultDelayMs: Int = 0,
        usedIds: inout Set<String>
    ) -> DrawShape? {
        guard let built = parseSingleDrawShapeCore(
            dict,
            index: index,
            defaultBrush: defaultBrush,
            defaultDelayMs: defaultDelayMs,
            usedIds: &usedIds
        ) else {
            return nil
        }
        let rawGroup = firstString(in: dict, keys: ["group", "group_id", "groupId", "object_group"])
        let cleanGroup = normalizeGroupName(rawGroup)
        return cleanGroup.isEmpty ? built : built.restyled(group: cleanGroup)
    }

    private static func parseSingleDrawShapeCore(
        _ dict: [String: Any],
        index: Int,
        defaultBrush: DrawBrush,
        defaultDelayMs: Int = 0,
        usedIds: inout Set<String>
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
        case "freehand", "stroke", "polyline", "sketch", "pen", "doodle", "marker", "highlighter", "pencil", "airbrush", "calligraphy", "eraser":
            normalizedType = "freehand"
        case "line", "segment", "underline":
            normalizedType = "line"
        case "arrow", "pointer", "vector":
            normalizedType = "arrow"
        case "rect", "rectangle", "box", "square", "highlight", "rounded_rect", "roundedrect":
            normalizedType = "rect"
        case "circle", "ellipse", "oval", "ring", "dot":
            normalizedType = "circle"
        case "text", "label", "caption", "badge":
            normalizedType = "text"
        case "textbox", "text_box", "note", "callout_box", "sticky", "sticky_note":
            normalizedType = "textbox"
        case "svg_path", "svg", "svgpath":
            normalizedType = "svg_path"
        case "callout", "speech_bubble", "thought_bubble", "bubble":
            normalizedType = "callout"
        case "polygon", "poly", "triangle", "hexagon", "pentagon", "diamond":
            normalizedType = "polygon"
        case "star":
            normalizedType = "star"
        case "bracket", "brace", "curly_brace", "square_bracket":
            normalizedType = "bracket"
        case "badge_icon", "stamp", "icon", "pin_badge", "step_badge":
            normalizedType = "badge_icon"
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

        let explicitId = firstString(in: dict, keys: ["id", "shape_id"])
        let rawTitleForId = firstString(in: dict, keys: ["title", "header", "heading"])
        let rawTargetForId = firstString(in: dict, keys: ["target"])
        let rawIconForId = firstString(in: dict, keys: ["icon", "badge_icon", "symbol", "name"])
        let shapeId = makeSemanticShapeId(
            explicitId: explicitId,
            type: normalizedType,
            label: label,
            title: rawTitleForId,
            target: rawTargetForId,
            iconName: rawIconForId,
            index: index,
            usedIds: &usedIds
        )
        let color = firstString(in: dict, keys: ["color", "stroke", "stroke_color", "accent_color", "accent"])

        let explicitBrushRaw = (normalizedType == "textbox" || normalizedType == "callout" || normalizedType == "bracket")
            ? firstString(in: dict, keys: ["brush", "brush_style"])
            : firstString(in: dict, keys: ["brush", "brush_style", "style"])
        let brush: DrawBrush
        if !explicitBrushRaw.isEmpty {
            brush = DrawBrush.fromWire(explicitBrushRaw)
        } else if ["highlighter", "pen", "pencil", "airbrush", "calligraphy", "eraser"].contains(rawType) {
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

        // Phase 3 styling fields
        let opacityRaw = firstDouble(in: dict, keys: ["opacity", "alpha"]) ?? 1.0
        let opacity = max(0.05, min(1.0, opacityRaw))
        let rotation = firstDouble(in: dict, keys: ["rotation", "angle", "rotate"]) ?? 0.0
        let fillGradient = parseGradientColors(in: dict)
        let gradTypeRaw = firstString(in: dict, keys: ["gradient_type", "gradientType"]).lowercased()
        let gradientType = gradTypeRaw == "radial" ? "radial" : "linear"
        let shadow = optionalBool(in: dict, key: "shadow") ?? optionalBool(in: dict, key: "drop_shadow") ?? false
        let arrowHeadRaw = firstString(in: dict, keys: ["arrow_head", "arrowhead", "head_style"]).lowercased()
        let arrowHead: String
        switch arrowHeadRaw {
        case "double", "both", "bidirectional": arrowHead = "double"
        case "hollow", "open", "outline": arrowHead = "hollow"
        case "dot", "circle", "bullet": arrowHead = "dot"
        default: arrowHead = "single"
        }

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
                toTarget: toTarget,
                opacity: opacity,
                rotation: rotation,
                fillGradient: fillGradient,
                gradientType: gradientType,
                shadow: shadow,
                arrowHead: arrowHead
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
                toTarget: toTarget,
                opacity: opacity,
                rotation: rotation,
                fillGradient: fillGradient,
                gradientType: gradientType,
                shadow: shadow,
                arrowHead: arrowHead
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
                    toTarget: toTarget,
                    opacity: opacity,
                    rotation: rotation,
                    fillGradient: fillGradient,
                    gradientType: gradientType,
                    shadow: shadow,
                    arrowHead: arrowHead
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
                toTarget: toTarget,
                opacity: opacity,
                rotation: rotation,
                fillGradient: fillGradient,
                gradientType: gradientType,
                shadow: shadow,
                arrowHead: arrowHead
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
                    toTarget: toTarget,
                    opacity: opacity,
                    rotation: rotation,
                    fillGradient: fillGradient,
                    gradientType: gradientType,
                    shadow: shadow,
                    arrowHead: arrowHead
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
                toTarget: toTarget,
                opacity: opacity,
                rotation: rotation,
                fillGradient: fillGradient,
                gradientType: gradientType,
                shadow: shadow,
                arrowHead: arrowHead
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
                toTarget: toTarget,
                opacity: opacity,
                rotation: rotation,
                fillGradient: fillGradient,
                gradientType: gradientType,
                shadow: shadow,
                arrowHead: arrowHead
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
                editable: resolvedEditable,
                opacity: opacity,
                rotation: rotation,
                fillGradient: fillGradient,
                gradientType: gradientType,
                shadow: shadow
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
                toTarget: toTarget,
                opacity: opacity,
                rotation: rotation,
                fillGradient: fillGradient,
                gradientType: gradientType,
                shadow: shadow
            )

        case "callout":
            let calloutText = normalizeMultilineText(
                firstString(in: dict, keys: ["text", "content", "label"]),
                maxLength: 600
            )
            let calloutTitle = firstString(in: dict, keys: ["title", "header"])
            guard !calloutText.isEmpty || !calloutTitle.isEmpty else { return nil }

            var left01 = 0.25
            var top01 = 0.16
            var right01 = 0.65
            var bottom01 = 0.34
            if let box = extractBox2d(from: dict) {
                left01 = box.left01
                top01 = box.top01
                right01 = max(box.left01 + 0.10, box.right01)
                bottom01 = max(box.top01 + 0.06, box.bottom01)
            } else if let boxArr = dict["box"] as? [Any], boxArr.count >= 4 {
                let vals = boxArr.prefix(4).compactMap { asDouble($0) }
                if vals.count == 4 {
                    let maxC = max(max(abs(vals[0]), abs(vals[1])), max(abs(vals[2]), abs(vals[3])))
                    let sc: Double = maxC > 1.0 ? 1000.0 : 1.0
                    left01 = clamp01(min(vals[0], vals[2]) / sc)
                    right01 = max(left01 + 0.10, clamp01(max(vals[0], vals[2]) / sc))
                    top01 = clamp01(min(vals[1], vals[3]) / sc)
                    bottom01 = max(top01 + 0.06, clamp01(max(vals[1], vals[3]) / sc))
                }
            } else {
                let rx = firstDouble(in: dict, keys: ["x", "x1", "left"]) ?? 240.0
                let ry = firstDouble(in: dict, keys: ["y", "y1", "top"]) ?? 160.0
                let rw = firstDouble(in: dict, keys: ["width", "w"]) ?? 340.0
                let rh = firstDouble(in: dict, keys: ["height", "h"]) ?? 140.0
                let maxC = max(max(abs(rx), abs(ry)), max(abs(rw), abs(rh)))
                let sc: Double = maxC > 1.0 ? 1000.0 : 1.0
                left01 = clamp01(rx / sc)
                top01 = clamp01(ry / sc)
                right01 = clamp01(left01 + max(0.10, abs(rw) / sc))
                bottom01 = clamp01(top01 + max(0.06, abs(rh) / sc))
            }

            var tailX01 = -1.0
            var tailY01 = -1.0
            if let tailPt = firstPoint(in: dict, keys: ["tail", "tail_point", "pointer", "to"]) {
                let sc: Double = max(abs(tailPt.0), abs(tailPt.1)) > 1.0 ? 1000.0 : 1.0
                tailX01 = clamp01(tailPt.0 / sc)
                tailY01 = clamp01(tailPt.1 / sc)
            } else if let tx = firstDouble(in: dict, keys: ["tail_x", "tx", "target_x"]),
                      let ty = firstDouble(in: dict, keys: ["tail_y", "ty", "target_y"]) {
                let sc: Double = max(abs(tx), abs(ty)) > 1.0 ? 1000.0 : 1.0
                tailX01 = clamp01(tx / sc)
                tailY01 = clamp01(ty / sc)
            } else {
                tailX01 = clamp01((left01 + right01) * 0.5)
                tailY01 = clamp01(bottom01 + 0.08)
            }

            let cStyleRaw = firstString(in: dict, keys: ["callout_style", "bubble_style", "style"]).lowercased()
            let calloutStyle = (rawType == "thought_bubble" || cStyleRaw == "thought") ? "thought" : "speech"
            let cAlign = normalizeTextAlign(firstString(in: dict, keys: ["align", "text_align"]))
            return DrawShape(
                id: shapeId,
                type: "callout",
                x1: left01,
                y1: top01,
                x2: right01,
                y2: bottom01,
                cornerRadius: max(12.0, cornerRadius),
                text: calloutText,
                label: label,
                color: color,
                strokeWidth: strokeWidth,
                brush: brush,
                delayMs: delayMs,
                fill: fill,
                dashed: dashed,
                badge: badge,
                textSize: max(11.0, textSize),
                target: target,
                fromTarget: fromTarget,
                toTarget: toTarget,
                title: calloutTitle,
                textAlign: cAlign,
                opacity: opacity,
                rotation: rotation,
                fillGradient: fillGradient,
                gradientType: gradientType,
                shadow: shadow,
                tailX: tailX01,
                tailY: tailY01,
                calloutStyle: calloutStyle
            )

        case "polygon", "star":
            let isStar = (normalizedType == "star")
            var pts: [DrawPoint] = []
            var cx01 = 0.5
            var cy01 = 0.5
            var rx01 = 0.10
            var ry01 = 0.10
            let defaultSides: Int
            switch rawType {
            case "triangle": defaultSides = 3
            case "diamond": defaultSides = 4
            case "pentagon", "star": defaultSides = 5
            default: defaultSides = 6
            }
            let rawSides = firstDouble(in: dict, keys: ["sides", "points_count", "vertices", "n"])
            let sidesCount = max(3, min(32, Int((rawSides ?? Double(defaultSides)).rounded())))
            var innerR01 = 0.0

            if let rawPoints = dict["points"] as? [Any], !isStar {
                let pairs = extractPointPairs(from: rawPoints, cap: maxPointsPerStroke)
                if pairs.count >= 3 {
                    var maxC = 0.0
                    for p in pairs { maxC = max(maxC, max(abs(p.0), abs(p.1))) }
                    let sc: Double = maxC > 1.0 ? 1000.0 : 1.0
                    pts = pairs.map { (p: (Double, Double)) -> DrawPoint in
                        DrawPoint(x: clamp01(p.0 / sc), y: clamp01(p.1 / sc))
                    }
                }
            }

            if pts.isEmpty {
                let rawCx = firstDouble(in: dict, keys: ["cx", "x", "x1"]) ?? 500.0
                let rawCy = firstDouble(in: dict, keys: ["cy", "y", "y1"]) ?? 500.0
                let rawRad = firstDouble(in: dict, keys: ["radius", "r", "rx"]) ?? 100.0
                let rawRadY = firstDouble(in: dict, keys: ["ry"]) ?? rawRad
                let rawInner = firstDouble(in: dict, keys: ["inner_radius", "innerRadius", "ri"])
                let maxC = max(max(abs(rawCx), abs(rawCy)), max(abs(rawRad), abs(rawInner ?? 0.0)))
                let sc: Double = maxC > 1.0 ? 1000.0 : 1.0
                cx01 = clamp01(rawCx / sc)
                cy01 = clamp01(rawCy / sc)
                rx01 = max(0.015, min(0.50, abs(rawRad) / sc))
                ry01 = max(0.015, min(0.50, abs(rawRadY) / sc))
                if isStar {
                    innerR01 = rawInner.map { max(0.005, min(rx01 * 0.95, abs($0) / sc)) } ?? (rx01 * 0.45)
                    let innerRy = ry01 * (innerR01 / max(0.001, rx01))
                    let totalVertices = sidesCount * 2
                    for idx in 0..<totalVertices {
                        let angle = -Double.pi * 0.5 + (Double(idx) * Double.pi / Double(sidesCount))
                        let rX = (idx % 2 == 0) ? rx01 : innerR01
                        let rY = (idx % 2 == 0) ? ry01 : innerRy
                        pts.append(DrawPoint(x: clamp01(cx01 + rX * cos(angle)), y: clamp01(cy01 + rY * sin(angle))))
                    }
                } else {
                    for idx in 0..<sidesCount {
                        let angle = -Double.pi * 0.5 + (Double(idx) * 2.0 * Double.pi / Double(sidesCount))
                        pts.append(DrawPoint(x: clamp01(cx01 + rx01 * cos(angle)), y: clamp01(cy01 + ry01 * sin(angle))))
                    }
                }
            } else {
                var minX = 1.0; var minY = 1.0; var maxX = 0.0; var maxY = 0.0
                for pt in pts {
                    minX = min(minX, pt.x); minY = min(minY, pt.y)
                    maxX = max(maxX, pt.x); maxY = max(maxY, pt.y)
                }
                cx01 = (minX + maxX) * 0.5
                cy01 = (minY + maxY) * 0.5
                rx01 = max(0.015, (maxX - minX) * 0.5)
                ry01 = max(0.015, (maxY - minY) * 0.5)
            }

            return DrawShape(
                id: shapeId,
                type: normalizedType,
                points: pts,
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
                smooth: false,
                closed: true,
                fill: fill || !fillGradient.isEmpty,
                dashed: dashed,
                badge: badge,
                textSize: textSize,
                target: target,
                fromTarget: fromTarget,
                toTarget: toTarget,
                opacity: opacity,
                rotation: rotation,
                fillGradient: fillGradient,
                gradientType: gradientType,
                shadow: shadow,
                sides: sidesCount,
                innerRadius: innerR01
            )

        case "bracket":
            guard let ep = extractEndpoints(from: dict) else { return nil }
            let maxC = max(max(abs(ep.0), abs(ep.1)), max(abs(ep.2), abs(ep.3)))
            let sc: Double = maxC > 1.0 ? 1000.0 : 1.0
            let bx1 = clamp01(ep.0 / sc)
            let by1 = clamp01(ep.1 / sc)
            let bx2 = clamp01(ep.2 / sc)
            let by2 = clamp01(ep.3 / sc)
            let bStyleRaw = firstString(in: dict, keys: ["brace_style", "bracket_style", "style"]).lowercased()
            let bStyle = (rawType == "square_bracket" || bStyleRaw == "square") ? "square" : "curly"
            let sideRaw = firstString(in: dict, keys: ["side", "direction", "facing"]).lowercased()
            let bSide = ["left", "right", "top", "bottom"].contains(sideRaw) ? sideRaw : "auto"
            return DrawShape(
                id: shapeId,
                type: "bracket",
                x1: bx1,
                y1: by1,
                x2: bx2,
                y2: by2,
                text: explicitText,
                label: label,
                color: color,
                strokeWidth: strokeWidth,
                brush: brush,
                delayMs: delayMs,
                dashed: dashed,
                badge: badge,
                textSize: textSize,
                target: target,
                fromTarget: fromTarget,
                toTarget: toTarget,
                opacity: opacity,
                rotation: rotation,
                shadow: shadow,
                braceStyle: bStyle,
                braceSide: bSide
            )

        case "badge_icon":
            let rawX = firstDouble(in: dict, keys: ["x", "cx", "x1"]) ?? 500.0
            let rawY = firstDouble(in: dict, keys: ["y", "cy", "y1"]) ?? 500.0
            let rawR = firstDouble(in: dict, keys: ["radius", "r", "size"]) ?? 26.0
            let maxC = max(abs(rawX), abs(rawY))
            let sc: Double = maxC > 1.0 ? 1000.0 : 1.0
            let rSc: Double = rawR > 1.0 ? 1000.0 : 1.0
            let ix01 = clamp01(rawX / sc)
            let iy01 = clamp01(rawY / sc)
            let ir01 = max(0.014, min(0.14, abs(rawR) / rSc))
            let rawIcon = firstString(in: dict, keys: ["icon", "badge_icon", "symbol", "name", "text", "label"]).lowercased()
            let resolvedIcon: String
            switch rawIcon {
            case "check", "checkmark", "ok", "tick", "done": resolvedIcon = "check"
            case "cross", "x", "error", "wrong", "close": resolvedIcon = "cross"
            case "warning", "warn", "alert", "caution", "!": resolvedIcon = "warning"
            case "star", "favorite", "fav": resolvedIcon = "star"
            case "pin", "location", "marker": resolvedIcon = "pin"
            case "1", "2", "3", "4", "5", "6", "7", "8", "9": resolvedIcon = rawIcon
            default: resolvedIcon = "check"
            }
            return DrawShape(
                id: shapeId,
                type: "badge_icon",
                x1: ix01,
                y1: iy01,
                x2: clamp01(ix01 + ir01),
                y2: clamp01(iy01 + ir01),
                rx: ir01,
                ry: ir01,
                text: explicitText,
                label: label,
                color: color,
                strokeWidth: strokeWidth,
                brush: brush,
                delayMs: delayMs,
                fill: true,
                badge: badge,
                textSize: textSize,
                target: target,
                opacity: opacity,
                rotation: rotation,
                fillGradient: fillGradient,
                gradientType: gradientType,
                shadow: shadow,
                iconName: resolvedIcon
            )

        default:
            return nil
        }
    }

    private static func parseGradientColors(in dict: [String: Any]) -> [String] {
        if let arr = dict["fill_gradient"] as? [Any] {
            let strs = arr.compactMap { ($0 as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
            if strs.count >= 2 { return Array(strs.prefix(4)) }
        }
        if let arr = dict["gradient"] as? [Any] {
            let strs = arr.compactMap { ($0 as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
            if strs.count >= 2 { return Array(strs.prefix(4)) }
        }
        if let s = dict["fill_gradient"] as? String {
            let parts = s.split(separator: ",").map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
            if parts.count >= 2 { return Array(parts.prefix(4)) }
        }
        return []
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

            case "T", "t":
                guard let x = readNumber(),
                      let y = readNumber() else {
                    activeCmd = nil
                    continue
                }
                commands.append(.smoothQuadCurveTo(x: x, y: y, relative: cmd == "t"))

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

            case "S", "s":
                guard let c2x = readNumber(),
                      let c2y = readNumber(),
                      let x = readNumber(),
                      let y = readNumber() else {
                    activeCmd = nil
                    continue
                }
                commands.append(.smoothCubicCurveTo(
                    c2x: c2x,
                    c2y: c2y,
                    x: x,
                    y: y,
                    relative: cmd == "s"
                ))

            default:
                if readNumber() == nil {
                    activeCmd = nil
                }
            }
        }

        return commands
    }

    /// Computes normalized `0..1` bounding box of an SVG path string.
    static func svgPathBoundingBox01(_ d: String) -> (minX: Double, minY: Double, maxX: Double, maxY: Double)? {
        let commands = parseSvgPathCommands(d)
        guard !commands.isEmpty else { return nil }
        var maxCoord = 0.0
        for cmd in commands {
            switch cmd {
            case .moveTo(let x, let y, _), .lineTo(let x, let y, _), .smoothQuadCurveTo(let x, let y, _):
                maxCoord = max(maxCoord, max(abs(x), abs(y)))
            case .horizontalLineTo(let x, _):
                maxCoord = max(maxCoord, abs(x))
            case .verticalLineTo(let y, _):
                maxCoord = max(maxCoord, abs(y))
            case .quadCurveTo(let cx, let cy, let x, let y, _), .smoothCubicCurveTo(let cx, let cy, let x, let y, _):
                maxCoord = max(maxCoord, max(max(abs(cx), abs(cy)), max(abs(x), abs(y))))
            case .cubicCurveTo(let c1x, let c1y, let c2x, let c2y, let x, let y, _):
                let m1 = max(abs(c1x), abs(c1y))
                let m2 = max(abs(c2x), abs(c2y))
                maxCoord = max(maxCoord, max(m1, max(m2, max(abs(x), abs(y)))))
            case .closePath:
                break
            }
        }
        let div: Double = maxCoord > 1.0 ? 1000.0 : 1.0
        var curX = 0.0; var curY = 0.0
        var startX = 0.0; var startY = 0.0
        var minX = 1.0; var minY = 1.0; var maxX = 0.0; var maxY = 0.0
        var any = false

        func include(_ x: Double, _ y: Double) {
            let nx = clamp01(x / div)
            let ny = clamp01(y / div)
            minX = min(minX, nx); maxX = max(maxX, nx)
            minY = min(minY, ny); maxY = max(maxY, ny)
            any = true
        }

        for cmd in commands {
            switch cmd {
            case .moveTo(let x, let y, let rel):
                curX = rel ? (curX + x) : x
                curY = rel ? (curY + y) : y
                startX = curX; startY = curY
                include(curX, curY)
            case .lineTo(let x, let y, let rel), .smoothQuadCurveTo(let x, let y, let rel):
                curX = rel ? (curX + x) : x
                curY = rel ? (curY + y) : y
                include(curX, curY)
            case .horizontalLineTo(let x, let rel):
                curX = rel ? (curX + x) : x
                include(curX, curY)
            case .verticalLineTo(let y, let rel):
                curY = rel ? (curY + y) : y
                include(curX, curY)
            case .quadCurveTo(let cx, let cy, let x, let y, let rel), .smoothCubicCurveTo(let cx, let cy, let x, let y, let rel):
                let acx = rel ? (curX + cx) : cx
                let acy = rel ? (curY + cy) : cy
                curX = rel ? (curX + x) : x
                curY = rel ? (curY + y) : y
                include(acx, acy)
                include(curX, curY)
            case .cubicCurveTo(let c1x, let c1y, let c2x, let c2y, let x, let y, let rel):
                include(rel ? (curX + c1x) : c1x, rel ? (curY + c1y) : c1y)
                include(rel ? (curX + c2x) : c2x, rel ? (curY + c2y) : c2y)
                curX = rel ? (curX + x) : x
                curY = rel ? (curY + y) : y
                include(curX, curY)
            case .closePath:
                curX = startX; curY = startY
            }
        }
        return any ? (minX, minY, maxX, maxY) : nil
    }

    /// Translates an SVG path `d` string by `(dx01, dy01)` in normalized `0..1` coordinates (preserving `0..1000` scale).
    static func translateSvgPath(_ d: String, dx01: Double, dy01: Double) -> String {
        let commands = parseSvgPathCommands(d)
        guard !commands.isEmpty else { return d }
        var maxCoord = 0.0
        for cmd in commands {
            switch cmd {
            case .moveTo(let x, let y, _), .lineTo(let x, let y, _), .smoothQuadCurveTo(let x, let y, _):
                maxCoord = max(maxCoord, max(abs(x), abs(y)))
            case .horizontalLineTo(let x, _):
                maxCoord = max(maxCoord, abs(x))
            case .verticalLineTo(let y, _):
                maxCoord = max(maxCoord, abs(y))
            case .quadCurveTo(let cx, let cy, let x, let y, _), .smoothCubicCurveTo(let cx, let cy, let x, let y, _):
                maxCoord = max(maxCoord, max(max(abs(cx), abs(cy)), max(abs(x), abs(y))))
            case .cubicCurveTo(let c1x, let c1y, let c2x, let c2y, let x, let y, _):
                maxCoord = max(maxCoord, max(max(abs(c1x), abs(c1y)), max(max(abs(c2x), abs(c2y)), max(abs(x), abs(y)))))
            case .closePath:
                break
            }
        }
        let scale: Double = maxCoord > 1.0 ? 1000.0 : 1.0
        let dx = dx01 * scale
        let dy = dy01 * scale
        func fmt(_ v: Double) -> String {
            scale > 1.0 ? String(format: "%.1f", v) : String(format: "%.4f", v)
        }
        var parts: [String] = []
        for cmd in commands {
            switch cmd {
            case .moveTo(let x, let y, let rel):
                if rel {
                    parts.append("m \(fmt(x)) \(fmt(y))")
                } else {
                    parts.append("M \(fmt(x + dx)) \(fmt(y + dy))")
                }
            case .lineTo(let x, let y, let rel):
                if rel {
                    parts.append("l \(fmt(x)) \(fmt(y))")
                } else {
                    parts.append("L \(fmt(x + dx)) \(fmt(y + dy))")
                }
            case .horizontalLineTo(let x, let rel):
                if rel {
                    parts.append("h \(fmt(x))")
                } else {
                    parts.append("H \(fmt(x + dx))")
                }
            case .verticalLineTo(let y, let rel):
                if rel {
                    parts.append("v \(fmt(y))")
                } else {
                    parts.append("V \(fmt(y + dy))")
                }
            case .quadCurveTo(let cx, let cy, let x, let y, let rel):
                if rel {
                    parts.append("q \(fmt(cx)) \(fmt(cy)) \(fmt(x)) \(fmt(y))")
                } else {
                    parts.append("Q \(fmt(cx + dx)) \(fmt(cy + dy)) \(fmt(x + dx)) \(fmt(y + dy))")
                }
            case .smoothQuadCurveTo(let x, let y, let rel):
                if rel {
                    parts.append("t \(fmt(x)) \(fmt(y))")
                } else {
                    parts.append("T \(fmt(x + dx)) \(fmt(y + dy))")
                }
            case .cubicCurveTo(let c1x, let c1y, let c2x, let c2y, let x, let y, let rel):
                if rel {
                    parts.append("c \(fmt(c1x)) \(fmt(c1y)) \(fmt(c2x)) \(fmt(c2y)) \(fmt(x)) \(fmt(y))")
                } else {
                    parts.append("C \(fmt(c1x + dx)) \(fmt(c1y + dy)) \(fmt(c2x + dx)) \(fmt(c2y + dy)) \(fmt(x + dx)) \(fmt(y + dy))")
                }
            case .smoothCubicCurveTo(let c2x, let c2y, let x, let y, let rel):
                if rel {
                    parts.append("s \(fmt(c2x)) \(fmt(c2y)) \(fmt(x)) \(fmt(y))")
                } else {
                    parts.append("S \(fmt(c2x + dx)) \(fmt(c2y + dy)) \(fmt(x + dx)) \(fmt(y + dy))")
                }
            case .closePath:
                parts.append("Z")
            }
        }
        return parts.joined(separator: " ")
    }

    /// Scales an SVG path `d` string around `(pivotX01, pivotY01)` in normalized `0..1` coordinates,
    /// preserving `0..1000` vs `0..1` scale and clamping cleanly inside canvas bounds.
    static func scaleSvgPath(
        _ d: String,
        factor: Double,
        pivotX01: Double,
        pivotY01: Double
    ) -> String {
        let commands = parseSvgPathCommands(d)
        guard !commands.isEmpty else { return d }
        let clampedFactor = max(0.15, min(5.0, factor.isFinite ? factor : 1.0))
        var maxCoord = 0.0
        for cmd in commands {
            switch cmd {
            case .moveTo(let x, let y, _), .lineTo(let x, let y, _), .smoothQuadCurveTo(let x, let y, _):
                maxCoord = max(maxCoord, max(abs(x), abs(y)))
            case .horizontalLineTo(let x, _):
                maxCoord = max(maxCoord, abs(x))
            case .verticalLineTo(let y, _):
                maxCoord = max(maxCoord, abs(y))
            case .quadCurveTo(let cx, let cy, let x, let y, _), .smoothCubicCurveTo(let cx, let cy, let x, let y, _):
                maxCoord = max(maxCoord, max(max(abs(cx), abs(cy)), max(abs(x), abs(y))))
            case .cubicCurveTo(let c1x, let c1y, let c2x, let c2y, let x, let y, _):
                maxCoord = max(maxCoord, max(max(abs(c1x), abs(c1y)), max(max(abs(c2x), abs(c2y)), max(abs(x), abs(y)))))
            case .closePath:
                break
            }
        }
        let scale: Double = maxCoord > 1.0 ? 1000.0 : 1.0
        let px = pivotX01 * scale
        let py = pivotY01 * scale
        func clampS(_ v: Double) -> Double {
            max(0.0, min(scale, v))
        }
        func sx(_ v: Double) -> Double {
            clampS(px + (v - px) * clampedFactor)
        }
        func sy(_ v: Double) -> Double {
            clampS(py + (v - py) * clampedFactor)
        }
        func fmt(_ v: Double) -> String {
            scale > 1.0 ? String(format: "%.1f", v) : String(format: "%.4f", v)
        }
        var parts: [String] = []
        for cmd in commands {
            switch cmd {
            case .moveTo(let x, let y, let rel):
                if rel {
                    parts.append("m \(fmt(x * clampedFactor)) \(fmt(y * clampedFactor))")
                } else {
                    parts.append("M \(fmt(sx(x))) \(fmt(sy(y)))")
                }
            case .lineTo(let x, let y, let rel):
                if rel {
                    parts.append("l \(fmt(x * clampedFactor)) \(fmt(y * clampedFactor))")
                } else {
                    parts.append("L \(fmt(sx(x))) \(fmt(sy(y)))")
                }
            case .horizontalLineTo(let x, let rel):
                if rel {
                    parts.append("h \(fmt(x * clampedFactor))")
                } else {
                    parts.append("H \(fmt(sx(x)))")
                }
            case .verticalLineTo(let y, let rel):
                if rel {
                    parts.append("v \(fmt(y * clampedFactor))")
                } else {
                    parts.append("V \(fmt(sy(y)))")
                }
            case .quadCurveTo(let cx, let cy, let x, let y, let rel):
                if rel {
                    parts.append("q \(fmt(cx * clampedFactor)) \(fmt(cy * clampedFactor)) \(fmt(x * clampedFactor)) \(fmt(y * clampedFactor))")
                } else {
                    parts.append("Q \(fmt(sx(cx))) \(fmt(sy(cy))) \(fmt(sx(x))) \(fmt(sy(y)))")
                }
            case .smoothQuadCurveTo(let x, let y, let rel):
                if rel {
                    parts.append("t \(fmt(x * clampedFactor)) \(fmt(y * clampedFactor))")
                } else {
                    parts.append("T \(fmt(sx(x))) \(fmt(sy(y)))")
                }
            case .cubicCurveTo(let c1x, let c1y, let c2x, let c2y, let x, let y, let rel):
                if rel {
                    parts.append("c \(fmt(c1x * clampedFactor)) \(fmt(c1y * clampedFactor)) \(fmt(c2x * clampedFactor)) \(fmt(c2y * clampedFactor)) \(fmt(x * clampedFactor)) \(fmt(y * clampedFactor))")
                } else {
                    parts.append("C \(fmt(sx(c1x))) \(fmt(sy(c1y))) \(fmt(sx(c2x))) \(fmt(sy(c2y))) \(fmt(sx(x))) \(fmt(sy(y)))")
                }
            case .smoothCubicCurveTo(let c2x, let c2y, let x, let y, let rel):
                if rel {
                    parts.append("s \(fmt(c2x * clampedFactor)) \(fmt(c2y * clampedFactor)) \(fmt(x * clampedFactor)) \(fmt(y * clampedFactor))")
                } else {
                    parts.append("S \(fmt(sx(c2x))) \(fmt(sy(c2y))) \(fmt(sx(x))) \(fmt(sy(y)))")
                }
            case .closePath:
                parts.append("Z")
            }
        }
        return parts.joined(separator: " ")
    }

    /// Rigidly rotates an SVG path `d` string clockwise by `angleDeg` around `(pivotX01, pivotY01)` in normalized `0..1`
    /// coordinates, preserving `0..1000` vs `0..1` scale and converting `H/h`, `V/v`, and relative segments to rotated absolute segments.
    static func rotateSvgPath(
        _ d: String,
        angleDeg: Double,
        pivotX01: Double,
        pivotY01: Double
    ) -> String {
        guard angleDeg.isFinite, abs(angleDeg) >= 0.0001 else { return d }
        let commands = parseSvgPathCommands(d)
        guard !commands.isEmpty else { return d }

        var maxCoord = 0.0
        for cmd in commands {
            switch cmd {
            case .moveTo(let x, let y, _), .lineTo(let x, let y, _), .smoothQuadCurveTo(let x, let y, _):
                maxCoord = max(maxCoord, max(abs(x), abs(y)))
            case .horizontalLineTo(let x, _):
                maxCoord = max(maxCoord, abs(x))
            case .verticalLineTo(let y, _):
                maxCoord = max(maxCoord, abs(y))
            case .quadCurveTo(let cx, let cy, let x, let y, _), .smoothCubicCurveTo(let cx, let cy, let x, let y, _):
                maxCoord = max(maxCoord, max(max(abs(cx), abs(cy)), max(abs(x), abs(y))))
            case .cubicCurveTo(let c1x, let c1y, let c2x, let c2y, let x, let y, _):
                maxCoord = max(maxCoord, max(max(abs(c1x), abs(c1y)), max(max(abs(c2x), abs(c2y)), max(abs(x), abs(y)))))
            case .closePath:
                break
            }
        }
        let scale: Double = maxCoord > 1.0 ? 1000.0 : 1.0
        let px = pivotX01 * scale
        let py = pivotY01 * scale
        let rad = angleDeg * Double.pi / 180.0
        let cosA = cos(rad)
        let sinA = sin(rad)

        func rot(_ x: Double, _ y: Double) -> (Double, Double) {
            let dx = x - px
            let dy = y - py
            let rx = max(0.0, min(scale, px + dx * cosA - dy * sinA))
            let ry = max(0.0, min(scale, py + dx * sinA + dy * cosA))
            return (rx, ry)
        }
        func fmt(_ v: Double) -> String {
            scale > 1.0 ? String(format: "%.1f", v) : String(format: "%.4f", v)
        }

        var curX = 0.0
        var curY = 0.0
        var startX = 0.0
        var startY = 0.0
        var parts: [String] = []
        parts.reserveCapacity(commands.count)

        for cmd in commands {
            switch cmd {
            case .moveTo(let x, let y, let rel):
                curX = rel ? (curX + x) : x
                curY = rel ? (curY + y) : y
                startX = curX
                startY = curY
                let (rx, ry) = rot(curX, curY)
                parts.append("M \(fmt(rx)) \(fmt(ry))")

            case .lineTo(let x, let y, let rel):
                curX = rel ? (curX + x) : x
                curY = rel ? (curY + y) : y
                let (rx, ry) = rot(curX, curY)
                parts.append("L \(fmt(rx)) \(fmt(ry))")

            case .horizontalLineTo(let x, let rel):
                curX = rel ? (curX + x) : x
                let (rx, ry) = rot(curX, curY)
                parts.append("L \(fmt(rx)) \(fmt(ry))")

            case .verticalLineTo(let y, let rel):
                curY = rel ? (curY + y) : y
                let (rx, ry) = rot(curX, curY)
                parts.append("L \(fmt(rx)) \(fmt(ry))")

            case .quadCurveTo(let cx, let cy, let x, let y, let rel):
                let acx = rel ? (curX + cx) : cx
                let acy = rel ? (curY + cy) : cy
                curX = rel ? (curX + x) : x
                curY = rel ? (curY + y) : y
                let (rcx, rcy) = rot(acx, acy)
                let (rx, ry) = rot(curX, curY)
                parts.append("Q \(fmt(rcx)) \(fmt(rcy)) \(fmt(rx)) \(fmt(ry))")

            case .smoothQuadCurveTo(let x, let y, let rel):
                curX = rel ? (curX + x) : x
                curY = rel ? (curY + y) : y
                let (rx, ry) = rot(curX, curY)
                parts.append("T \(fmt(rx)) \(fmt(ry))")

            case .cubicCurveTo(let c1x, let c1y, let c2x, let c2y, let x, let y, let rel):
                let ac1x = rel ? (curX + c1x) : c1x
                let ac1y = rel ? (curY + c1y) : c1y
                let ac2x = rel ? (curX + c2x) : c2x
                let ac2y = rel ? (curY + c2y) : c2y
                curX = rel ? (curX + x) : x
                curY = rel ? (curY + y) : y
                let (rc1x, rc1y) = rot(ac1x, ac1y)
                let (rc2x, rc2y) = rot(ac2x, ac2y)
                let (rx, ry) = rot(curX, curY)
                parts.append("C \(fmt(rc1x)) \(fmt(rc1y)) \(fmt(rc2x)) \(fmt(rc2y)) \(fmt(rx)) \(fmt(ry))")

            case .smoothCubicCurveTo(let c2x, let c2y, let x, let y, let rel):
                let ac2x = rel ? (curX + c2x) : c2x
                let ac2y = rel ? (curY + c2y) : c2y
                curX = rel ? (curX + x) : x
                curY = rel ? (curY + y) : y
                let (rc2x, rc2y) = rot(ac2x, ac2y)
                let (rx, ry) = rot(curX, curY)
                parts.append("S \(fmt(rc2x)) \(fmt(rc2y)) \(fmt(rx)) \(fmt(ry))")

            case .closePath:
                curX = startX
                curY = startY
                parts.append("Z")
            }
        }
        return parts.joined(separator: " ")
    }

    /// Computes combined normalized `0..1` bounding-box center across the given shape indices.
    private static func combinedCenter01(of shapes: [DrawShape], indices: [Int]) -> (cx: Double, cy: Double) {
        var minX = 1.0
        var minY = 1.0
        var maxX = 0.0
        var maxY = 0.0
        var found = false
        for idx in indices where idx >= 0 && idx < shapes.count {
            let b = shapes[idx].boundingBox01()
            minX = min(minX, b.minX)
            minY = min(minY, b.minY)
            maxX = max(maxX, b.maxX)
            maxY = max(maxY, b.maxY)
            found = true
        }
        guard found else { return (0.5, 0.5) }
        return ((minX + maxX) * 0.5, (minY + maxY) * 0.5)
    }

    /// Extracts explicit multi-shape IDs from a patch (`shape_ids` array or comma-separated string, or comma-separated `shape_id`).
    static func extractShapeIds(from patch: [String: Any]) -> [String] {
        var out: [String] = []
        if let arr = patch["shape_ids"] as? [Any] {
            for item in arr {
                if let s = item as? String {
                    let clean = s.trimmingCharacters(in: .whitespacesAndNewlines)
                    if !clean.isEmpty { out.append(clean) }
                }
            }
        } else if let str = patch["shape_ids"] as? String {
            let trimmed = str.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.hasPrefix("["),
               let data = trimmed.data(using: .utf8),
               let parsed = try? JSONSerialization.jsonObject(with: data) as? [Any] {
                for item in parsed {
                    if let s = item as? String {
                        let clean = s.trimmingCharacters(in: .whitespacesAndNewlines)
                        if !clean.isEmpty { out.append(clean) }
                    }
                }
            } else {
                for part in trimmed.split(separator: ",") {
                    let clean = String(part).trimmingCharacters(in: .whitespacesAndNewlines)
                    if !clean.isEmpty { out.append(clean) }
                }
            }
        }
        let singleId = firstString(in: patch, keys: ["shape_id", "id", "target_id"])
        if singleId.contains(",") {
            for part in singleId.split(separator: ",") {
                let clean = String(part).trimmingCharacters(in: .whitespacesAndNewlines)
                if !clean.isEmpty && !out.contains(clean) {
                    out.append(clean)
                }
            }
        }
        return out
    }

    /// Multi-target matcher resolving `"all"`/`"*"`, explicit `shape_ids`, exact `id`, semantic `group`,
    /// prefix (`q_`), token (`_q_`), suffix (`_q`), and substring across all shapes in that semantic object.
    static func findMatchingIndices(
        in shapes: [DrawShape],
        shapeId: String = "",
        shapeIds: [String] = [],
        group: String = ""
    ) -> [Int] {
        guard !shapes.isEmpty else { return [] }

        let cleanId = shapeId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let cleanGroup = normalizeGroupName(group)

        if cleanId == "all" || cleanId == "*" || cleanGroup == "all" || group.trimmingCharacters(in: .whitespacesAndNewlines) == "*" {
            return Array(shapes.indices)
        }

        func matchSingleQuery(_ rawQ: String, preferGroup: Bool) -> [Int] {
            let q = rawQ.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let qNorm = normalizeGroupName(q)
            guard !q.isEmpty else { return [] }
            if q == "all" || q == "*" { return Array(shapes.indices) }
            if q == "last" { return [shapes.count - 1] }

            if !preferGroup {
                let exactId = shapes.indices.filter { shapes[$0].id.lowercased() == q }
                if !exactId.isEmpty { return exactId }
            }

            let exactGrp = shapes.indices.filter { idx in
                let g = shapes[idx].group.lowercased()
                return !g.isEmpty && (g == q || (!qNorm.isEmpty && g == qNorm))
            }
            if !exactGrp.isEmpty { return exactGrp }

            if preferGroup {
                let exactId = shapes.indices.filter { shapes[$0].id.lowercased() == q || (!qNorm.isEmpty && shapes[$0].id.lowercased() == qNorm) }
                if !exactId.isEmpty { return exactId }
            }

            let tok = qNorm.isEmpty ? q : qNorm
            let semantic = shapes.indices.filter { idx in
                let idL = shapes[idx].id.lowercased()
                let gL = shapes[idx].group.lowercased()
                return idL.hasPrefix("\(tok)_")
                    || idL.contains("_\(tok)_")
                    || idL.hasSuffix("_\(tok)")
                    || gL.hasPrefix("\(tok)_")
                    || gL.contains("_\(tok)_")
                    || gL.hasSuffix("_\(tok)")
            }
            if !semantic.isEmpty { return semantic }

            return shapes.indices.filter { idx in
                let idL = shapes[idx].id.lowercased()
                let gL = shapes[idx].group.lowercased()
                let lblL = shapes[idx].label.lowercased()
                let titleL = shapes[idx].title.lowercased()
                return idL.contains(q)
                    || (!tok.isEmpty && (idL.contains(tok) || gL.contains(tok)))
                    || gL.contains(q)
                    || lblL.contains(q)
                    || titleL.contains(q)
            }
        }

        if !shapeIds.isEmpty {
            var matchedSet = Set<Int>()
            for token in shapeIds {
                for idx in matchSingleQuery(token, preferGroup: false) {
                    matchedSet.insert(idx)
                }
            }
            if !matchedSet.isEmpty {
                return matchedSet.sorted()
            }
        }

        if !cleanGroup.isEmpty {
            let groupMatched = matchSingleQuery(cleanGroup, preferGroup: true)
            if !groupMatched.isEmpty {
                return groupMatched
            }
        }

        if cleanId.isEmpty || cleanId == "last" {
            return [shapes.count - 1]
        }

        return matchSingleQuery(cleanId, preferGroup: false)
    }

    /// Serializes shapes into compact integer `0..1000` JSON omitting default fields for fast Vision `refine`.
    static func serializeShapesCompactForVision(_ shapes: [DrawShape], limit: Int = maxDrawShapes) -> String {
        let rows: [[String: Any]] = shapes.prefix(limit).map { (s: DrawShape) -> [String: Any] in
            let b = s.boundingBox01()
            let x1i = Int((b.minX * 1000.0).rounded())
            let y1i = Int((b.minY * 1000.0).rounded())
            let x2i = Int((b.maxX * 1000.0).rounded())
            let y2i = Int((b.maxY * 1000.0).rounded())
            var entry: [String: Any] = [
                "id": s.id,
                "type": s.type,
                "box": [x1i, y1i, x2i, y2i],
                "color": s.color.isEmpty ? "theme" : s.color
            ]
            if !s.group.isEmpty { entry["group"] = s.group }
            if s.brush != .marker { entry["brush"] = s.brush.rawValue }
            if s.opacity < 0.99 { entry["opacity"] = (s.opacity * 100.0).rounded() / 100.0 }
            if abs(s.rotation) >= 0.1 { entry["rotation"] = Int(s.rotation.rounded()) }
            if s.fill { entry["fill"] = true }
            if s.dashed { entry["dashed"] = true }
            if s.shadow { entry["shadow"] = true }
            if !s.label.isEmpty { entry["label"] = s.label }
            if !s.text.isEmpty { entry["text"] = String(s.text.prefix(80)) }
            return entry
        }
        guard let data = try? JSONSerialization.data(withJSONObject: rows, options: []),
              let jsonStr = String(data: data, encoding: .utf8) else {
            return "[]"
        }
        return jsonStr
    }

    /// Applies surgical `move`, `scale`, `rotate`, `restyle`, `delete`, `add`, or `replace_all` patches to a list of `DrawShape`s.
    static func applyShapePatches(
        to shapes: [DrawShape],
        patches: [[String: Any]],
        defaultBrush: DrawBrush = .marker
    ) -> (shapes: [DrawShape], modifiedCount: Int) {
        var current = shapes
        var modified = 0

        func resolveIndices(for patch: [String: Any]) -> [Int] {
            let targetId = firstString(in: patch, keys: ["shape_id", "id", "target_id"])
            let targetGroup = firstString(in: patch, keys: ["group", "group_id", "groupId"])
            let targetIds = extractShapeIds(from: patch)
            return findMatchingIndices(
                in: current,
                shapeId: targetId,
                shapeIds: targetIds,
                group: targetGroup
            )
        }

        for patch in patches {
            let action = firstString(in: patch, keys: ["action", "op", "operation"])
                .lowercased()
                .replacingOccurrences(of: "-", with: "_")
                .replacingOccurrences(of: " ", with: "_")

            switch action {
            case "replace_all", "replace":
                if let rawShapes = patch["shapes"] as? [Any] {
                    let parsed = parseDrawShapeArray(rawShapes, defaultBrush: defaultBrush)
                    if !parsed.isEmpty {
                        current = parsed
                        modified += parsed.count
                    }
                } else if let rawStr = patch["shapes_json"] as? String {
                    let parsed = parseDrawShapes(raw: rawStr, defaultBrush: defaultBrush)
                    if !parsed.isEmpty {
                        current = parsed
                        modified += parsed.count
                    }
                }

            case "move", "shift", "translate":
                let indices = resolveIndices(for: patch)
                guard !indices.isEmpty else { continue }
                let dxRaw = firstDouble(in: patch, keys: ["dx", "delta_x"])
                let dyRaw = firstDouble(in: patch, keys: ["dy", "delta_y"])
                let xRaw = firstDouble(in: patch, keys: ["x", "cx"])
                let yRaw = firstDouble(in: patch, keys: ["y", "cy"])

                if dxRaw != nil || dyRaw != nil {
                    let dxVal = dxRaw ?? 0.0
                    let dyVal = dyRaw ?? 0.0
                    let sc: Double = max(abs(dxVal), abs(dyVal)) > 1.0 ? 1000.0 : 1.0
                    let dx01 = dxVal / sc
                    let dy01 = dyVal / sc
                    for idx in indices {
                        current[idx] = current[idx].translated(dx01: dx01, dy01: dy01)
                        modified += 1
                    }
                } else if xRaw != nil || yRaw != nil {
                    if indices.count > 1 {
                        // Preserve relative layout when moving a whole group (e.g. group="top_hat" or shape_id="all")
                        let groupCenter = combinedCenter01(of: current, indices: indices)
                        let nx01: Double = xRaw.map { clamp01(abs($0) > 1.0 ? ($0 / 1000.0) : $0) } ?? groupCenter.cx
                        let ny01: Double = yRaw.map { clamp01(abs($0) > 1.0 ? ($0 / 1000.0) : $0) } ?? groupCenter.cy
                        let dx01 = nx01 - groupCenter.cx
                        let dy01 = ny01 - groupCenter.cy
                        for idx in indices {
                            current[idx] = current[idx].translated(dx01: dx01, dy01: dy01)
                            modified += 1
                        }
                    } else {
                        for idx in indices {
                            let bbox = current[idx].boundingBox01()
                            let curX = (bbox.minX + bbox.maxX) * 0.5
                            let curY = (bbox.minY + bbox.maxY) * 0.5
                            let nx01: Double = xRaw.map { clamp01(abs($0) > 1.0 ? ($0 / 1000.0) : $0) } ?? curX
                            let ny01: Double = yRaw.map { clamp01(abs($0) > 1.0 ? ($0 / 1000.0) : $0) } ?? curY
                            current[idx] = current[idx].movedTo(x01: nx01, y01: ny01)
                            modified += 1
                        }
                    }
                }

            case "scale", "resize":
                let indices = resolveIndices(for: patch)
                guard !indices.isEmpty else { continue }
                guard let rawFactor = firstDouble(in: patch, keys: ["scale_factor", "scale", "factor", "scaleFactor"]),
                      rawFactor.isFinite, rawFactor > 0.0 else { continue }
                let clampedFactor = max(0.15, min(5.0, rawFactor))
                let pivot = combinedCenter01(of: current, indices: indices)
                for idx in indices {
                    current[idx] = current[idx].scaled(
                        factor: clampedFactor,
                        aroundX01: indices.count > 1 ? pivot.cx : nil,
                        aroundY01: indices.count > 1 ? pivot.cy : nil
                    )
                    modified += 1
                }

            case "rotate", "tilt", "turn":
                let indices = resolveIndices(for: patch)
                guard !indices.isEmpty else { continue }
                let relAngle = firstDouble(in: patch, keys: ["angle_deg", "angleDeg", "delta_deg", "degrees", "angle"])
                let absRotation = firstDouble(in: patch, keys: ["rotation"])
                guard relAngle != nil || absRotation != nil else { continue }
                let pivot = combinedCenter01(of: current, indices: indices)
                for idx in indices {
                    let deltaDeg: Double
                    if let rel = relAngle {
                        deltaDeg = rel
                    } else if let targetRot = absRotation {
                        deltaDeg = targetRot - current[idx].rotation
                    } else {
                        continue
                    }
                    current[idx] = current[idx].rotated(
                        byDegrees: deltaDeg,
                        pivotX: indices.count > 1 ? pivot.cx : nil,
                        pivotY: indices.count > 1 ? pivot.cy : nil
                    )
                    modified += 1
                }

            case "restyle", "style", "update", "edit":
                let indices = resolveIndices(for: patch)
                guard !indices.isEmpty else { continue }
                let colorStr = firstString(in: patch, keys: ["color", "stroke_color", "accent_color"])
                let brushStr = firstString(in: patch, keys: ["brush", "brush_style"])
                let strokeW = firstDouble(in: patch, keys: ["stroke_width", "strokeWidth", "thickness"])
                let opacityVal = firstDouble(in: patch, keys: ["opacity", "alpha"])
                let rotVal = firstDouble(in: patch, keys: ["rotation", "angle"])
                let fillVal = optionalBool(in: patch, key: "fill") ?? optionalBool(in: patch, key: "filled")
                let textStr = firstString(in: patch, keys: ["text", "content"])
                let labelStr = firstString(in: patch, keys: ["label"])
                let shadowVal = optionalBool(in: patch, key: "shadow")
                let arrowHeadStr = firstString(in: patch, keys: ["arrow_head", "arrowhead"])
                for idx in indices {
                    current[idx] = current[idx].restyled(
                        color: colorStr.isEmpty ? nil : colorStr,
                        brush: brushStr.isEmpty ? nil : DrawBrush.fromWire(brushStr),
                        strokeWidth: strokeW.map { max(1.0, min(36.0, $0)) },
                        opacity: opacityVal.map { max(0.05, min(1.0, $0)) },
                        rotation: rotVal,
                        fill: fillVal,
                        text: textStr.isEmpty ? nil : textStr,
                        label: labelStr.isEmpty ? nil : labelStr,
                        shadow: shadowVal,
                        arrowHead: arrowHeadStr.isEmpty ? nil : arrowHeadStr
                    )
                    modified += 1
                }

            case "delete", "remove", "erase":
                let indices = Set(resolveIndices(for: patch))
                guard !indices.isEmpty else { continue }
                let before = current.count
                current = current.enumerated().compactMap { (pair: (offset: Int, element: DrawShape)) -> DrawShape? in
                    indices.contains(pair.offset) ? nil : pair.element
                }
                modified += (before - current.count)

            case "add", "append", "insert":
                var added: [DrawShape] = []
                if let rawShapes = patch["shapes"] as? [Any] {
                    added = parseDrawShapeArray(rawShapes, defaultBrush: defaultBrush)
                } else if let shapeObj = patch["shape"] as? [String: Any] {
                    added = parseDrawShapeArray([shapeObj], defaultBrush: defaultBrush)
                } else if let rawStr = patch["shapes_json"] as? String, !rawStr.isEmpty {
                    added = parseDrawShapes(raw: rawStr, defaultBrush: defaultBrush)
                } else if patch["type"] != nil || patch["points"] != nil || patch["svg_path"] != nil {
                    added = parseDrawShapeArray([patch], defaultBrush: defaultBrush)
                }
                if !added.isEmpty {
                    var usedIds = Set(current.map { $0.id })
                    for (offset, shp) in added.enumerated() {
                        if current.count >= maxDrawShapes { break }
                        let finalId = usedIds.contains(shp.id)
                            ? makeSemanticShapeId(explicitId: shp.id, type: shp.type, label: shp.label, title: shp.title, target: shp.target, iconName: shp.iconName, index: current.count + offset, usedIds: &usedIds)
                            : { usedIds.insert(shp.id); return shp.id }()
                        let adjusted = (finalId == shp.id) ? shp : DrawShape(
                            id: finalId,
                            type: shp.type,
                            points: shp.points,
                            x1: shp.x1,
                            y1: shp.y1,
                            x2: shp.x2,
                            y2: shp.y2,
                            rx: shp.rx,
                            ry: shp.ry,
                            cornerRadius: shp.cornerRadius,
                            curve: shp.curve,
                            text: shp.text,
                            label: shp.label,
                            color: shp.color,
                            strokeWidth: shp.strokeWidth,
                            brush: shp.brush,
                            delayMs: shp.delayMs,
                            smooth: shp.smooth,
                            closed: shp.closed,
                            fill: shp.fill,
                            dashed: shp.dashed,
                            badge: shp.badge,
                            textSize: shp.textSize,
                            svgPath: shp.svgPath,
                            target: shp.target,
                            fromTarget: shp.fromTarget,
                            toTarget: shp.toTarget,
                            title: shp.title,
                            boxStyle: shp.boxStyle,
                            textAlign: shp.textAlign,
                            editable: shp.editable,
                            opacity: shp.opacity,
                            rotation: shp.rotation,
                            fillGradient: shp.fillGradient,
                            gradientType: shp.gradientType,
                            shadow: shp.shadow,
                            arrowHead: shp.arrowHead,
                            tailX: shp.tailX,
                            tailY: shp.tailY,
                            calloutStyle: shp.calloutStyle,
                            sides: shp.sides,
                            innerRadius: shp.innerRadius,
                            braceStyle: shp.braceStyle,
                            braceSide: shp.braceSide,
                            iconName: shp.iconName,
                            group: shp.group
                        )
                        current.append(adjusted)
                        modified += 1
                    }
                }

            default:
                break
            }
        }

        return (current, modified)
    }

    /// Hit-tests whether a normalized `0..1` eraser stroke intersects a `DrawShape`.
    static func shapesIntersectStroke(
        shape: DrawShape,
        strokePoints01: [DrawPoint],
        hitPadding01: Double = 0.032
    ) -> Bool {
        guard !strokePoints01.isEmpty else { return false }
        if !shape.points.isEmpty {
            for sp in strokePoints01 {
                for pt in shape.points {
                    if hypot(sp.x - pt.x, sp.y - pt.y) <= hitPadding01 {
                        return true
                    }
                }
            }
            return false
        }
        let bbox = shape.boundingBox01()
        for sp in strokePoints01 {
            if sp.x >= (bbox.minX - hitPadding01)
                && sp.x <= (bbox.maxX + hitPadding01)
                && sp.y >= (bbox.minY - hitPadding01)
                && sp.y <= (bbox.maxY + hitPadding01) {
                return true
            }
        }
        return false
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
        A translucent 10x10 coordinate calibration grid (100..900) is overlaid ONLY on this reference copy so you can read exact 0..1000 coordinates accurately — ignore the grid lines as objects.
        Return ONLY a valid JSON object matching this exact schema:
        {"targets": {"<exact target string>": {"found": true, "box_2d": [ymin, xmin, ymax, xmax]}}}
        Coordinates in box_2d MUST be integers from 0 to 1000 relative to the full image (ymin=top, xmin=left, ymax=bottom, xmax=right).
        For any target that is not visible, set {"found": false}.
        """
        let visionSystem = "You are J.A.R.V.I.S. precision multi-target visual grounding core. Output strictly raw JSON only, no markdown or extra text."

        do {
            let calibratedJpeg = ImageCanvasEngine.overlayCalibrationGridJpeg(jpegData)
            let rawVision = try await ctx.geminiFactory().analyzeImage(
                jpegData: calibratedJpeg,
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

/// MainActor observable store managing active screen-marker drawings and holographic scene projections
/// (max 8 stacked, 20-step Undo/Redo for drawings, pin/unpin, live user co-drawing, and surgical shape patching).
@MainActor
final class VisualOverlayStore: ObservableObject {
    static let maxActiveOverlays = 8
    static let maxUndoSteps = 20
    static let autoRestoreWindowMs: Int64 = 300_000

    @Published private(set) var activeOverlays: [VisualOverlayItem] = []
    @Published private(set) var lastArchivedDrawOverlay: VisualOverlayItem? = nil
    @Published private(set) var lastArchivedDrawAtMs: Int64 = 0
    @Published private(set) var canUndo: Bool = false
    @Published private(set) var canRedo: Bool = false
    @Published private(set) var undoCount: Int = 0
    @Published private(set) var redoCount: Int = 0

    nonisolated static func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000.0)
    }

    var hasRecentArchivedDrawing: Bool {
        hasRecentArchivedDrawing(nowMs: Self.nowMs())
    }

    func hasRecentArchivedDrawing(nowMs: Int64) -> Bool {
        guard let archived = lastArchivedDrawOverlay, !archived.shapes.isEmpty else { return false }
        guard lastArchivedDrawAtMs > 0 else { return false }
        return (nowMs - lastArchivedDrawAtMs) <= Self.autoRestoreWindowMs
    }

    func setLastArchivedDrawAtMsForTesting(_ tsMs: Int64) {
        lastArchivedDrawAtMs = tsMs
    }

    /// Returns an active `.draw` overlay if present, or silently auto-restores a recently archived drawing
    /// within the 5-minute `autoRestoreWindowMs` so post-drawing edits never hit a hard 60s expiry cliff.
    @discardableResult
    func ensureActiveOrAutoRestoreDrawing(
        overlayId: String? = nil,
        nowMs: Int64 = VisualOverlayStore.nowMs()
    ) -> (overlay: VisualOverlayItem?, autoRestored: Bool) {
        if let active = latestDrawOverlay(id: overlayId) {
            return (active, false)
        }
        let cleanId = (overlayId ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard hasRecentArchivedDrawing(nowMs: nowMs),
              let archived = lastArchivedDrawOverlay,
              cleanId.isEmpty || archived.id == cleanId else {
            return (nil, false)
        }
        if let restored = restoreLastDrawing() {
            return (restored, true)
        }
        return (nil, false)
    }

    /// Zero-idle-token prompt context builder: returns `""` when no active/recent screen drawing or floating
    /// image canvas vector layer exists; otherwise emits a compact `## Active Drawing Surface` inventory.
    func activeDrawingContextSummary(
        canvasStore: ImageCanvasStore? = nil,
        nowMs: Int64 = VisualOverlayStore.nowMs()
    ) -> String {
        var sections: [String] = []

        func formatScreenInventory(for item: VisualOverlayItem) -> String {
            var grouped: [String: [String]] = [:]
            var groupOrder: [String] = []
            var ungrouped: [String] = []

            for shape in item.shapes.prefix(16) {
                let b = shape.boundingBox01()
                let cx = Int((((b.minX + b.maxX) * 0.5) * 1000.0).rounded())
                let cy = Int((((b.minY + b.maxY) * 0.5) * 1000.0).rounded())
                let w = Int(((b.maxX - b.minX) * 1000.0).rounded())
                let h = Int(((b.maxY - b.minY) * 1000.0).rounded())
                let col = shape.color.isEmpty ? "theme" : shape.color
                let desc = "\(shape.id)(\(shape.type),\(col),@\(cx),\(cy),\(w)x\(h))"
                if !shape.group.isEmpty {
                    if grouped[shape.group] == nil {
                        groupOrder.append(shape.group)
                        grouped[shape.group] = []
                    }
                    grouped[shape.group]?.append(desc)
                } else {
                    ungrouped.append(desc)
                }
            }

            var parts: [String] = []
            for g in groupOrder {
                if let list = grouped[g] {
                    parts.append("\(g):[\(list.joined(separator: ", "))]")
                }
            }
            if !ungrouped.isEmpty {
                parts.append(ungrouped.joined(separator: ", "))
            }
            if item.shapes.count > 16 {
                parts.append("+\(item.shapes.count - 16) more")
            }
            return parts.joined(separator: "; ")
        }

        if let activeDraw = latestDrawOverlay(), !activeDraw.shapes.isEmpty {
            let titlePart = activeDraw.title.isEmpty ? "" : " Title: \"\(activeDraw.title)\""
            sections.append("- Surface: screen [overlay_id=\(activeDraw.id), active, pinned=\(activeDraw.pinned)]\(titlePart)")
            sections.append("- Groups/Shapes (0..1000): \(formatScreenInventory(for: activeDraw))")
        } else if hasRecentArchivedDrawing(nowMs: nowMs), let archived = lastArchivedDrawOverlay {
            let ageSec = max(0, (nowMs - lastArchivedDrawAtMs) / 1000)
            let titlePart = archived.title.isEmpty ? "" : " Title: \"\(archived.title)\""
            sections.append("- Surface: screen [overlay_id=\(archived.id), archived_\(ageSec)s_ago (auto-restores on edit)]\(titlePart)")
            sections.append("- Groups/Shapes (0..1000): \(formatScreenInventory(for: archived))")
        }

        if let canvas = canvasStore,
           let session = canvas.session,
           !canvas.activeVectorLayers.isEmpty {
            var grouped: [String: [String]] = [:]
            var groupOrder: [String] = []
            var ungrouped: [String] = []
            let layers = canvas.activeVectorLayers
            for layer in layers.prefix(16) {
                let id = ImageCanvasEngine.firstString(in: layer, keys: ["id", "shape_id"])
                let type = ImageCanvasEngine.firstString(in: layer, keys: ["shape", "type"])
                let col = ImageCanvasEngine.firstString(in: layer, keys: ["color"])
                let grp = VisualOverlayParser.normalizeGroupName(ImageCanvasEngine.firstString(in: layer, keys: ["group", "group_id"]))
                let b = ImageCanvasEngine.vectorLayerBoundingBox01(layer)
                let cx = Int((Double(b.midX) * 1000.0).rounded())
                let cy = Int((Double(b.midY) * 1000.0).rounded())
                let w = Int((Double(b.width) * 1000.0).rounded())
                let h = Int((Double(b.height) * 1000.0).rounded())
                let desc = "\(id.isEmpty ? "layer" : id)(\(type.isEmpty ? "shape" : type),\(col.isEmpty ? "default" : col),@\(cx),\(cy),\(w)x\(h))"
                if !grp.isEmpty {
                    if grouped[grp] == nil {
                        groupOrder.append(grp)
                        grouped[grp] = []
                    }
                    grouped[grp]?.append(desc)
                } else {
                    ungrouped.append(desc)
                }
            }
            var parts: [String] = []
            for g in groupOrder {
                if let list = grouped[g] {
                    parts.append("\(g):[\(list.joined(separator: ", "))]")
                }
            }
            if !ungrouped.isEmpty {
                parts.append(ungrouped.joined(separator: ", "))
            }
            if layers.count > 16 {
                parts.append("+\(layers.count - 16) more")
            }
            sections.append("- Surface: image_window [window_id=\(session.windowId), active] Title: \"\(session.title)\"")
            sections.append("- Groups/Shapes (0..1000): \(parts.joined(separator: "; "))")
        }

        guard !sections.isEmpty else { return "" }
        sections.append("- Edit rule: Use modify_drawing (NEVER redraw from scratch) to move, scale, rotate, restyle, delete, add, or refine this drawing.")
        return "## Active Drawing Surface\n" + sections.joined(separator: "\n")
    }

    private var dismissalTasks: [String: Task<Void, Never>] = [:]
    private var bgRefineTasks: [String: Task<Void, Never>] = [:]
    private var undoStack: [[VisualOverlayItem]] = []
    private var redoStack: [[VisualOverlayItem]] = []

    var activeBackgroundRefineCount: Int {
        bgRefineTasks.count
    }

    func hasBackgroundRefineTask(for overlayId: String) -> Bool {
        bgRefineTasks[overlayId] != nil
    }

    init() {}

    func show(_ item: VisualOverlayItem, replace: Bool = true) {
        if item.kind == .draw {
            pushUndoSnapshot()
        }
        if replace {
            archiveLatestDraw(from: activeOverlays)
            for task in dismissalTasks.values {
                task.cancel()
            }
            dismissalTasks.removeAll()
            cancelAllBackgroundRefineTasks()
            activeOverlays = [item]
        } else {
            dismissalTasks[item.id]?.cancel()
            dismissalTasks.removeValue(forKey: item.id)
            bgRefineTasks[item.id]?.cancel()
            bgRefineTasks.removeValue(forKey: item.id)
            if let overwritten = activeOverlays.last(where: { $0.id == item.id && $0.kind == .draw && !$0.shapes.isEmpty }) {
                recordArchivedDraw(overwritten)
            }
            activeOverlays.removeAll { (existing: VisualOverlayItem) -> Bool in
                existing.id == item.id
            }
            activeOverlays.append(item)
            while activeOverlays.count > Self.maxActiveOverlays {
                let dropped = activeOverlays.removeFirst()
                if dropped.kind == .draw && !dropped.shapes.isEmpty {
                    recordArchivedDraw(dropped)
                }
                dismissalTasks[dropped.id]?.cancel()
                dismissalTasks.removeValue(forKey: dropped.id)
                bgRefineTasks[dropped.id]?.cancel()
                bgRefineTasks.removeValue(forKey: dropped.id)
            }
        }

        scheduleAutoDismissIfNeeded(for: item)
    }

    /// Starts a live streaming draw overlay at `t=0` with `streamingStatus = "scanning"` and empty `shapes`.
    @discardableResult
    func startStreamingOverlay(
        id: String = "drw_\(UUID().uuidString.prefix(8))",
        title: String = "",
        modelUsed: String = "",
        accentColor: String = "theme",
        durationSec: Double = 60.0,
        attachToSharedImage: Bool = false,
        replace: Bool = false
    ) -> VisualOverlayItem {
        let item = VisualOverlayItem(
            id: id,
            kind: .draw,
            projectionMode: .fullscreen,
            title: title,
            html: "",
            shapes: [],
            modelUsed: modelUsed,
            position: "top_right",
            accentColor: accentColor,
            durationSec: durationSec,
            createdAt: Date(),
            expiresAt: nil,
            attachToSharedImage: attachToSharedImage,
            pinned: false,
            streamingStatus: "scanning"
        )
        show(item, replace: replace)
        return item
    }

    /// Appends newly streamed shapes to an active overlay with `delayMs = 0` so strokes animate immediately.
    func appendStreamedShapes(
        overlayId: String,
        newShapes: [DrawShape],
        title: String? = nil
    ) {
        guard let idx = activeOverlays.firstIndex(where: { $0.id == overlayId }) else { return }
        let existing = activeOverlays[idx]
        var nextShapes = existing.shapes
        var usedIds = Set(nextShapes.map { $0.id })

        for shape in newShapes {
            if nextShapes.count >= VisualOverlayParser.maxDrawShapes { break }
            let resolvedId: String
            if usedIds.insert(shape.id).inserted {
                resolvedId = shape.id
            } else {
                resolvedId = VisualOverlayParser.makeSemanticShapeId(
                    explicitId: shape.id,
                    type: shape.type,
                    label: shape.label,
                    title: shape.title,
                    target: shape.target,
                    iconName: shape.iconName,
                    index: nextShapes.count,
                    usedIds: &usedIds
                )
            }
            nextShapes.append(shape.withDelayMs(0, id: resolvedId))
        }

        let cleanTitle = (title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedTitle = cleanTitle.isEmpty ? existing.title : cleanTitle
        let resolvedStatus: String
        if !newShapes.isEmpty && (existing.streamingStatus.isEmpty || existing.streamingStatus == "scanning") {
            resolvedStatus = "drawing"
        } else {
            resolvedStatus = existing.streamingStatus
        }

        activeOverlays[idx] = existing.withStreamingUpdate(
            shapes: nextShapes,
            title: resolvedTitle,
            streamingStatus: resolvedStatus,
            refreshExpiry: false
        )
    }

    /// Updates the live streaming status badge (`""`, `"scanning"`, `"drawing"`, `"refining"`) and optional title.
    func updateStreamingStatus(
        overlayId: String,
        status: String,
        title: String? = nil
    ) {
        guard let idx = activeOverlays.firstIndex(where: { $0.id == overlayId }) else { return }
        let existing = activeOverlays[idx]
        let cleanTitle = (title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedTitle = cleanTitle.isEmpty ? existing.title : cleanTitle
        let updated = existing.withStreamingUpdate(
            title: resolvedTitle,
            streamingStatus: status,
            refreshExpiry: status.isEmpty
        )
        activeOverlays[idx] = updated
        dismissalTasks[overlayId]?.cancel()
        dismissalTasks.removeValue(forKey: overlayId)
        if status.isEmpty {
            scheduleAutoDismissIfNeeded(for: updated)
        }
    }

    /// Smoothly applies Pass-2 refined shapes in-place on an active overlay and clears `streamingStatus`.
    func applyRefinedShapes(
        overlayId: String,
        refinedShapes: [DrawShape]
    ) {
        guard !refinedShapes.isEmpty,
              let idx = activeOverlays.firstIndex(where: { $0.id == overlayId }) else {
            return
        }
        let existing = activeOverlays[idx]
        let immediateShapes: [DrawShape] = refinedShapes.prefix(VisualOverlayParser.maxDrawShapes).map { (s: DrawShape) -> DrawShape in
            s.withDelayMs(0)
        }
        let updated = existing.withStreamingUpdate(
            shapes: immediateShapes,
            streamingStatus: "",
            refreshExpiry: true
        )
        activeOverlays[idx] = updated
        dismissalTasks[overlayId]?.cancel()
        dismissalTasks.removeValue(forKey: overlayId)
        scheduleAutoDismissIfNeeded(for: updated)
    }

    /// Launches a managed non-blocking Pass-2 background refinement task that cancels cleanly on dismiss/clearAll.
    func launchBackgroundRefine(
        overlayId: String,
        operation: @escaping @Sendable () async -> Void
    ) {
        guard activeOverlays.contains(where: { $0.id == overlayId }) else { return }
        bgRefineTasks[overlayId]?.cancel()
        updateStreamingStatus(overlayId: overlayId, status: "refining")
        let task = Task { [weak self] in
            await operation()
            await MainActor.run { [weak self] in
                guard let self else { return }
                self.bgRefineTasks.removeValue(forKey: overlayId)
                if let idx = self.activeOverlays.firstIndex(where: { $0.id == overlayId }),
                   self.activeOverlays[idx].streamingStatus == "refining" {
                    self.updateStreamingStatus(overlayId: overlayId, status: "")
                }
            }
        }
        bgRefineTasks[overlayId] = task
    }

    private func cancelAllBackgroundRefineTasks() {
        for task in bgRefineTasks.values {
            task.cancel()
        }
        bgRefineTasks.removeAll()
    }

    /// Restores the last dismissed, replaced, or expired `.draw` overlay back onto the active screen stage immediately.
    @discardableResult
    func restoreLastDrawing() -> VisualOverlayItem? {
        guard let archived = lastArchivedDrawOverlay, !archived.shapes.isEmpty else {
            return nil
        }
        let now = Date()
        let freshDuration = archived.durationSec > 0.0 ? max(60.0, archived.durationSec) : 0.0
        let restored = VisualOverlayItem(
            id: archived.id,
            kind: .draw,
            projectionMode: archived.projectionMode,
            title: archived.title,
            html: archived.html,
            shapes: archived.shapes,
            modelUsed: archived.modelUsed,
            position: archived.position,
            accentColor: archived.accentColor,
            cardWidth: archived.cardWidth,
            cardHeight: archived.cardHeight,
            durationSec: freshDuration,
            createdAt: now,
            expiresAt: archived.pinned ? nil : (freshDuration > 0.0 ? now.addingTimeInterval(freshDuration) : nil),
            attachToSharedImage: archived.attachToSharedImage,
            pinned: archived.pinned
        )
        show(restored, replace: false)
        return restored
    }

    @discardableResult
    func setPinned(id: String? = nil, pinned: Bool) -> Bool {
        guard let targetIdx = resolveDrawOverlayIndex(id: id) ?? resolveAnyOverlayIndex(id: id) else {
            return false
        }
        let existing = activeOverlays[targetIdx]
        let updated = existing.withPinned(pinned)
        activeOverlays[targetIdx] = updated
        dismissalTasks[updated.id]?.cancel()
        dismissalTasks.removeValue(forKey: updated.id)
        if !pinned {
            scheduleAutoDismissIfNeeded(for: updated)
        }
        return true
    }

    @discardableResult
    func undo() -> Bool {
        guard let previous = undoStack.popLast() else { return false }
        redoStack.append(activeOverlays)
        while redoStack.count > Self.maxUndoSteps {
            redoStack.removeFirst()
        }
        restoreOverlaysSnapshot(previous)
        refreshHistoryState()
        return true
    }

    @discardableResult
    func redo() -> Bool {
        guard let next = redoStack.popLast() else { return false }
        undoStack.append(activeOverlays)
        while undoStack.count > Self.maxUndoSteps {
            undoStack.removeFirst()
        }
        restoreOverlaysSnapshot(next)
        refreshHistoryState()
        return true
    }

    /// Appends a user-drawn finger / Apple Pencil stroke directly onto the active draw overlay
    /// (or removes intersecting shapes when `brush == .eraser`).
    @discardableResult
    func addUserStroke(
        pointsNormalized01: [CGPoint],
        colorName: String = "amber",
        brush: DrawBrush = .marker,
        strokeWidth: Double? = nil,
        opacity: Double = 1.0,
        overlayId: String? = nil
    ) -> DrawShape? {
        guard pointsNormalized01.count >= 2 else { return nil }
        let drawPts: [DrawPoint] = pointsNormalized01.map { (pt: CGPoint) -> DrawPoint in
            DrawPoint(
                x: VisualOverlayParser.clamp01(Double(pt.x)),
                y: VisualOverlayParser.clamp01(Double(pt.y))
            )
        }

        if brush == .eraser {
            guard let targetIdx = resolveDrawOverlayIndex(id: overlayId) else { return nil }
            let target = activeOverlays[targetIdx]
            let remaining = target.shapes.filter { (shape: DrawShape) -> Bool in
                !VisualOverlayParser.shapesIntersectStroke(shape: shape, strokePoints01: drawPts)
            }
            guard remaining.count != target.shapes.count else { return nil }
            pushUndoSnapshot()
            activeOverlays[targetIdx] = target.withShapes(remaining)
            return nil
        }

        var minX = 1.0; var minY = 1.0; var maxX = 0.0; var maxY = 0.0
        for pt in drawPts {
            minX = min(minX, pt.x); minY = min(minY, pt.y)
            maxX = max(maxX, pt.x); maxY = max(maxY, pt.y)
        }

        pushUndoSnapshot()
        if let targetIdx = resolveDrawOverlayIndex(id: overlayId) {
            let existing = activeOverlays[targetIdx]
            var usedIds = Set(existing.shapes.map { $0.id })
            let newId = VisualOverlayParser.makeSemanticShapeId(
                type: "user_stroke",
                index: existing.shapes.count,
                usedIds: &usedIds
            )
            let stroke = DrawShape(
                id: newId,
                type: "freehand",
                points: drawPts,
                x1: minX,
                y1: minY,
                x2: maxX,
                y2: maxY,
                color: colorName,
                strokeWidth: strokeWidth ?? brush.defaultStrokeWidth,
                brush: brush,
                delayMs: 0,
                smooth: true,
                opacity: opacity
            )
            var nextShapes = existing.shapes
            nextShapes.append(stroke)
            activeOverlays[targetIdx] = existing.withShapes(nextShapes)
            return stroke
        } else {
            let stroke = DrawShape(
                id: "user_stroke_1",
                type: "freehand",
                points: drawPts,
                x1: minX,
                y1: minY,
                x2: maxX,
                y2: maxY,
                color: colorName,
                strokeWidth: strokeWidth ?? brush.defaultStrokeWidth,
                brush: brush,
                delayMs: 0,
                smooth: true,
                opacity: opacity
            )
            let newOverlay = VisualOverlayItem(
                id: "drw_\(UUID().uuidString.prefix(8))",
                kind: .draw,
                projectionMode: .fullscreen,
                title: "Whiteboard",
                shapes: [stroke],
                accentColor: colorName,
                durationSec: 60.0,
                pinned: true
            )
            activeOverlays.append(newOverlay)
            return stroke
        }
    }

    /// Surgically patches shapes (`move`, `restyle`, `delete`, `add`, `replace_all`) in an active draw overlay.
    @discardableResult
    func modifyShapes(
        overlayId: String? = nil,
        patches: [[String: Any]],
        defaultBrush: DrawBrush = .marker
    ) -> (modifiedCount: Int, overlayId: String?, shapeIds: [String]) {
        guard !patches.isEmpty,
              let targetIdx = resolveDrawOverlayIndex(id: overlayId) else {
            return (0, nil, [])
        }
        let target = activeOverlays[targetIdx]
        let result = VisualOverlayParser.applyShapePatches(
            to: target.shapes,
            patches: patches,
            defaultBrush: defaultBrush
        )
        guard result.modifiedCount > 0 else {
            return (0, target.id, target.shapes.map { $0.id })
        }
        pushUndoSnapshot()
        let updated = target.withStreamingUpdate(shapes: result.shapes, refreshExpiry: true)
        activeOverlays[targetIdx] = updated
        dismissalTasks[updated.id]?.cancel()
        dismissalTasks.removeValue(forKey: updated.id)
        scheduleAutoDismissIfNeeded(for: updated)
        return (result.modifiedCount, target.id, result.shapes.map { $0.id })
    }

    func latestDrawOverlay(id: String? = nil) -> VisualOverlayItem? {
        guard let idx = resolveDrawOverlayIndex(id: id) else { return nil }
        return activeOverlays[idx]
    }

    func allActiveDrawShapes(overlayId: String? = nil) -> [DrawShape] {
        let cleanId = (overlayId ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanId.isEmpty, let match = activeOverlays.first(where: { $0.id == cleanId && $0.kind == .draw }) {
            return match.shapes
        }
        return activeOverlays.filter { $0.kind == .draw }.flatMap { $0.shapes }
    }

    @discardableResult
    func dismiss(id: String?) -> Int {
        let cleanId = (id ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if cleanId.isEmpty {
            let count = activeOverlays.count
            clearAll()
            return count
        }
        if let dyingDraw = activeOverlays.last(where: { $0.id == cleanId && $0.kind == .draw && !$0.shapes.isEmpty }) {
            recordArchivedDraw(dyingDraw)
        }
        dismissalTasks[cleanId]?.cancel()
        dismissalTasks.removeValue(forKey: cleanId)
        bgRefineTasks[cleanId]?.cancel()
        bgRefineTasks.removeValue(forKey: cleanId)
        let before = activeOverlays.count
        activeOverlays.removeAll { (item: VisualOverlayItem) -> Bool in
            item.id == cleanId
        }
        return before - activeOverlays.count
    }

    func clearAll() {
        archiveLatestDraw(from: activeOverlays)
        for task in dismissalTasks.values {
            task.cancel()
        }
        dismissalTasks.removeAll()
        cancelAllBackgroundRefineTasks()
        activeOverlays.removeAll()
    }

    func dismissAll() {
        clearAll()
    }

    private func recordArchivedDraw(_ item: VisualOverlayItem) {
        lastArchivedDrawOverlay = item
        lastArchivedDrawAtMs = Self.nowMs()
    }

    private func archiveLatestDraw(from items: [VisualOverlayItem]) {
        if let latest = items.last(where: { $0.kind == .draw && !$0.shapes.isEmpty }) {
            recordArchivedDraw(latest)
        }
    }

    // MARK: - Internal History & Timer Helpers

    private func resolveDrawOverlayIndex(id: String?) -> Int? {
        let cleanId = (id ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanId.isEmpty {
            return activeOverlays.lastIndex { $0.id == cleanId && $0.kind == .draw }
        }
        return activeOverlays.lastIndex { $0.kind == .draw }
    }

    private func resolveAnyOverlayIndex(id: String?) -> Int? {
        let cleanId = (id ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanId.isEmpty {
            return activeOverlays.lastIndex { $0.id == cleanId }
        }
        return activeOverlays.indices.last
    }

    private func pushUndoSnapshot() {
        undoStack.append(activeOverlays)
        while undoStack.count > Self.maxUndoSteps {
            undoStack.removeFirst()
        }
        redoStack.removeAll()
        refreshHistoryState()
    }

    private func refreshHistoryState() {
        canUndo = !undoStack.isEmpty
        canRedo = !redoStack.isEmpty
        undoCount = undoStack.count
        redoCount = redoStack.count
    }

    private func restoreOverlaysSnapshot(_ items: [VisualOverlayItem]) {
        for task in dismissalTasks.values {
            task.cancel()
        }
        dismissalTasks.removeAll()
        cancelAllBackgroundRefineTasks()
        activeOverlays = items
        for item in items {
            scheduleAutoDismissIfNeeded(for: item)
        }
    }

    private func scheduleAutoDismissIfNeeded(for item: VisualOverlayItem) {
        guard !item.pinned, item.streamingStatus.isEmpty, item.durationSec > 0.0 else { return }
        let overlayId = item.id
        let clampedSec = min(86_400.0, max(0.5, item.durationSec))
        let delayNs = UInt64(clampedSec * 1_000_000_000.0)
        let task = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: delayNs)
            guard !Task.isCancelled else { return }
            guard let self else { return }
            if let cur = self.activeOverlays.first(where: { $0.id == overlayId }), cur.pinned {
                return
            }
            self.dismiss(id: overlayId)
        }
        dismissalTasks[overlayId] = task
    }
}

private enum VisualToolArgHelper {
    static let validAccentNames: Set<String> = [
        "theme", "amber", "cyan", "emerald", "red", "white", "yellow", "pink", "black", "navy", "blue"
    ]

    static func stringArg(_ args: [String: Any], _ key: String) -> String {
        ((args[key] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func optionalBoolArg(_ args: [String: Any], _ key: String) -> Bool? {
        guard let raw = args[key] else { return nil }
        if let b = raw as? Bool { return b }
        if let n = raw as? NSNumber { return n.intValue != 0 }
        if let s = raw as? String {
            let lower = s.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if ["true", "1", "yes"].contains(lower) { return true }
            if ["false", "0", "no"].contains(lower) { return false }
        }
        return nil
    }

    static func formatShapeIdsSummary(_ shapes: [DrawShape], limit: Int = 12) -> String {
        guard !shapes.isEmpty else { return "" }
        let ids = shapes.prefix(limit).map { $0.id }
        let suffix = shapes.count > limit ? ", +\(shapes.count - limit) more" : ""
        return " shape_ids=[\(ids.joined(separator: ", "))\(suffix)]"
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

/// Actor-isolated SSE stream coalescer for `DrawOnScreenTool` (45ms flush window, zero lock usage in async code).
private actor DrawStreamShapeCoalescer {
    private let extractor = IncrementalShapeStreamExtractor(maxItems: VisualOverlayParser.maxDrawShapes)
    private let defaultBrush: DrawBrush
    private let explicitTitle: String
    private let minFlushIntervalNs: UInt64 = 45_000_000
    private var usedIds = Set<String>()
    private var pendingShapes: [DrawShape] = []
    private var allShapes: [DrawShape] = []
    private var latestTitle: String
    private var lastFlushNs: UInt64 = 0

    init(defaultBrush: DrawBrush, explicitTitle: String) {
        self.defaultBrush = defaultBrush
        self.explicitTitle = explicitTitle
        self.latestTitle = explicitTitle
    }

    func ingest(_ delta: String) -> (shapes: [DrawShape], title: String?)? {
        let dicts = extractor.feed(delta)
        if explicitTitle.isEmpty && !extractor.title.isEmpty && latestTitle != extractor.title {
            latestTitle = extractor.title
        }
        for dict in dicts {
            if allShapes.count >= VisualOverlayParser.maxDrawShapes { break }
            if let parsed = VisualOverlayParser.parseStreamedShapeDict(
                dict,
                index: allShapes.count,
                defaultBrush: defaultBrush,
                usedIds: &usedIds
            ) {
                let immediate = parsed.withDelayMs(0)
                allShapes.append(immediate)
                pendingShapes.append(immediate)
            }
        }
        guard !pendingShapes.isEmpty else { return nil }
        let nowNs = DispatchTime.now().uptimeNanoseconds
        if lastFlushNs == 0 || (nowNs &- lastFlushNs) >= minFlushIntervalNs {
            let batch = pendingShapes
            pendingShapes.removeAll()
            lastFlushNs = nowNs
            return (batch, latestTitle.isEmpty ? nil : latestTitle)
        }
        return nil
    }

    func flushRemaining() -> (pending: [DrawShape], all: [DrawShape], title: String) {
        if explicitTitle.isEmpty && !extractor.title.isEmpty {
            latestTitle = extractor.title
        }
        let batch = pendingShapes
        pendingShapes.removeAll()
        return (batch, allShapes, latestTitle)
    }
}

/// Draws live studio screen-marker strokes (marker, highlighter, pen, neon, pencil, airbrush, calligraphy, eraser)
/// directly over the workspace or a shared photo/screenshot with Calibration-Grid Vision Grounding,
/// live SSE stroke streaming, and non-blocking Pass-2 Self-Verification.
struct DrawOnScreenTool: JarvisTool {
    private let overlayStore: VisualOverlayStore

    init(store: VisualOverlayStore) {
        self.overlayStore = store
    }

    /// Builds the compact v6.3.0 Vision Artist prompt enforcing early `"title"` before `"shapes":[...]`,
    /// integer `0..1000` coordinates only, and omission of redundant default keys (`smooth`, `opacity`, `rotation`, `delay_ms`).
    static func buildVisionArtistPrompt(
        prompt: String,
        brush: DrawBrush,
        accentColor: String,
        hasSceneImage: Bool
    ) -> String {
        let sceneContext = hasSceneImage
            ? "Reference photo has a temporary 10x10 0..1000 calibration grid (100..900 lines & edge ticks) ONLY for coordinate reading — align every shape tightly onto real objects and NEVER draw the grid."
            : "No photo attached; compose cleanly across the 0..1000 canvas with margin (80..920)."

        return """
        Draw live screen-marker annotation for: "\(prompt)"
        Default brush: \(brush.rawValue) | Default accent: \(accentColor)
        \(sceneContext)

        Output STRICTLY compact single-line minified JSON (NO markdown fences, NO commentary, NO indentation):
        {"title":"Short 2-4 word title","shapes":[...1 to 48 shape objects...]}
        CRITICAL COMPACT RULES:
        - Emit "title" FIRST before "shapes":[...] so the HUD title updates before strokes finish.
        - Use INTEGER 0..1000 coordinates ONLY (e.g. 240, NEVER decimals like 240.5).
        - OMIT redundant default keys (omit smooth:true, opacity:1, rotation:0, fill:false, dashed:false, closed:false, shadow:false, and NEVER emit delay_ms — animation timing is computed client-side).
        - Give every key shape a concise semantic "id" (e.g. "hat_brim","arrow_1","note_1") and keep freehand strokes <= 28 integer [x,y] points.
        - For multi-part objects (e.g. a top hat, glasses, or labeled diagram element), assign a shared concise "group" tag (e.g. "group":"top_hat") to all shapes in that object so they can be moved, scaled, or rotated together.
        Brushes: marker, highlighter, pen, neon, pencil, airbrush, calligraphy.
        Optional non-default styling: opacity(0.1..0.95), rotation(deg), fill_gradient(["#hex1","#hex2"]), gradient_type("linear"|"radial"), shadow(true), fill(true), dashed(true), closed(true).
        Schemas (integer 0..1000 coords):
        - {"id":"s1","type":"freehand","points":[[x,y],...],"brush":"\(brush.rawValue)","color":"yellow|cyan|amber|pink|emerald|red|white|black|navy|blue|#RRGGBB","stroke_width":5}
        - {"id":"a1","type":"arrow","x1":200,"y1":300,"x2":500,"y2":450,"curve":0.2,"arrow_head":"single|double|hollow|dot","color":"amber","label":"short"}
        - {"id":"l1","type":"line","x1":100,"y1":700,"x2":850,"y2":700,"color":"cyan"}
        - {"id":"r1","type":"rect","x1":200,"y1":200,"x2":500,"y2":400,"corner_radius":12,"color":"yellow"}
        - {"id":"c1","type":"circle","cx":500,"cy":500,"rx":120,"ry":90,"color":"pink"}
        - {"id":"co1","type":"callout","box":[180,120,520,260],"tail":[480,380],"callout_style":"speech|thought","text":"Concise callout","color":"cyan"}
        - {"id":"p1","type":"polygon","cx":500,"cy":500,"radius":110,"sides":6,"fill":true,"color":"amber"} | {"id":"st1","type":"star","cx":500,"cy":500,"radius":110,"inner_radius":50,"sides":5,"fill":true,"color":"yellow"}
        - {"id":"b1","type":"bracket","x1":180,"y1":200,"x2":180,"y2":600,"brace_style":"curly|square","side":"left|right|top|bottom","label":"Group"}
        - {"id":"ic1","type":"badge_icon","x":300,"y":240,"radius":24,"icon":"check|cross|warning|star|pin|1..9","color":"emerald"}
        - {"id":"t1","type":"text","x":500,"y":120,"text":"Label","text_size":15,"color":"white"}
        - {"id":"n1","type":"textbox","x":120,"y":180,"width":360,"title":"Header","text":"Multi-line\\nnote","box_style":"glass|paper|sticky|transparent|outline","align":"left|center|right","color":"navy|white|amber"}
        - {"id":"cv1","type":"svg_path","svg_path":"M 200 600 Q 350 450 500 600","color":"cyan","stroke_width":5}
        For white worksheets use textbox with box_style:"paper"|"transparent" and "navy"/"black" ink; for dark screens use "glass"|"sticky".
        """
    }

    let spec = ToolSpec(
        name: "draw_on_screen",
        description: "Draw/sketch directly over the workspace or a shared photo/screenshot: pass 'prompt' (with inspect_screen=true) for Calibration-Grid Vision Artist drawing, OR pass 'shapes_json' for instant 0ms vector/freehand strokes (marker, highlighter, pen, neon, pencil, airbrush, calligraphy, eraser; freehand|line|arrow|rect|circle|text|textbox|svg_path|callout|polygon|star|bracket|badge_icon with optional semantic id, opacity, rotation, fill_gradient, shadow, arrow_head, multi-target Vision grounding, and automatic 2-Pass visual self-verification).",
        riskLevel: .safe,
        params: [
            ToolParamSpec("prompt", "string", "Natural-language drawing instruction for the Vision Scene Marker Artist (e.g. 'Circle the lighthouse and draw a marker arrow to the storm cloud')."),
            ToolParamSpec("shapes_json", "string", "Optional JSON array of direct shapes (freehand|line|arrow|rect|circle|text|textbox|svg_path|callout|polygon|star|bracket|badge_icon) in 0..1000 or 0..1 coordinates with optional id, brush, delay_ms, color, stroke_width, opacity, rotation, fill_gradient, gradient_type, shadow, arrow_head, smooth, closed, fill, dashed, curve, corner_radius, badge, text_size, label, text, title, box_style, align, svg_path, tail, sides, inner_radius, brace_style, side, icon, target, from_target, to_target."),
            ToolParamSpec(
                "brush",
                "string",
                "Default brush style: 'marker', 'highlighter', 'pen', 'neon', 'pencil', 'airbrush', 'calligraphy', or 'eraser'.",
                enumValues: ["marker", "highlighter", "pen", "neon", "pencil", "airbrush", "calligraphy", "eraser"]
            ),
            ToolParamSpec("inspect_screen", "boolean", "When true (default), inspects the currently shared photo/screenshot with a temporary 0..1000 calibration grid so strokes align pixel-accurately onto the real scene."),
            ToolParamSpec("verify", "boolean", "Optional 2-Pass visual self-verification toggle (auto-enables for complex sketches, >=5 shapes, or non-fast tiers; set false to skip)."),
            ToolParamSpec(
                "complexity",
                "string",
                "Optional model tier override for prompt artist mode: 'auto' (default), 'simple' (Hydrogen), 'complex' (Neon), or 'frontier' (Carbon).",
                enumValues: ["auto", "simple", "complex", "frontier"]
            ),
            ToolParamSpec("title", "string", "Optional short title shown on the overlay pill."),
            ToolParamSpec(
                "accent_color",
                "string",
                "Default color override ('theme', 'amber', 'cyan', 'emerald', 'red', 'white', 'yellow', 'pink', 'black', 'navy', 'blue', or #RRGGBB hex).",
                enumValues: ["theme", "amber", "cyan", "emerald", "red", "white", "yellow", "pink", "black", "navy", "blue"]
            ),
            ToolParamSpec("duration_sec", "number", "Auto-dismiss timeout in seconds (default 60, clamped 0..180; 0 stays until dismissed)."),
            ToolParamSpec("replace", "boolean", "If false (default), layers new strokes onto existing drawings; if true, replaces active overlays.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let prompt = VisualToolArgHelper.stringArg(args, "prompt")
        let brush = DrawBrush.fromWire(VisualToolArgHelper.stringArg(args, "brush"))
        let inspectScreen = VisualToolArgHelper.boolArg(args, "inspect_screen", defaultValue: true)
        let verifyParam = VisualToolArgHelper.optionalBoolArg(args, "verify")
        let complexity = VisualToolArgHelper.stringArg(args, "complexity").isEmpty
            ? "auto"
            : VisualToolArgHelper.stringArg(args, "complexity")
        let title = VisualToolArgHelper.stringArg(args, "title")
        let accentColor = VisualToolArgHelper.normalizeAccent(VisualToolArgHelper.stringArg(args, "accent_color"))
        let replace = VisualToolArgHelper.boolArg(args, "replace", defaultValue: false)
        let rawDuration = VisualOverlayParser.asDouble(args["duration_sec"]) ?? 60.0
        let durationSec = min(180.0, max(0.0, rawDuration))

        let directShapes = VisualToolArgHelper.parseShapesArg(args, defaultBrush: brush)
        var finalShapes: [DrawShape] = []
        var attachToSharedImage = false
        let modelUsed = ""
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

            let sharedJpeg = inspectScreen ? ctx.sharedImageProvider() : nil
            let overlayId = "drw_\(UUID().uuidString.prefix(8))"

            // t=0: Immediately display pulsing "Scanning..." pill before encoding & Vision streaming
            await overlayStore.startStreamingOverlay(
                id: overlayId,
                title: title,
                modelUsed: route.model,
                accentColor: accentColor,
                durationSec: durationSec,
                attachToSharedImage: sharedJpeg != nil,
                replace: replace
            )

            // Single-pass 1024px calibration grid JPEG capture (quality 0.74)
            let calibratedJpeg: Data? = sharedJpeg.flatMap { (raw: Data) -> Data? in
                guard let uiImg = UIImage(data: raw) else { return raw }
                let encoded = ImageCanvasEngine.encodeVisionJpegWithGrid(
                    from: uiImg,
                    maxDimension: 1024.0,
                    quality: 0.74,
                    drawGrid: true
                )
                return encoded.isEmpty ? raw : encoded
            }

            let artistPrompt = Self.buildVisionArtistPrompt(
                prompt: prompt,
                brush: brush,
                accentColor: accentColor,
                hasSceneImage: calibratedJpeg != nil
            )
            let artistSystem = "You are J.A.R.V.I.S. Vision Studio Artist. Output strictly compact single-line JSON {\"title\":\"...\",\"shapes\":[...]} with integer 0..1000 coordinates, omitting redundant defaults and delay_ms, aligned to the temporary calibration grid (never drawing the grid), zero prose and zero markdown fences."

            let artistClient = GeminiClient(
                provider: .gemini,
                apiKey: apiKey,
                model: route.model,
                thinkingLevel: artistThinking
            )
            let coalescer = DrawStreamShapeCoalescer(defaultBrush: brush, explicitTitle: title)
            let storeRef = overlayStore

            let rawJson = await artistClient.analyzeImageStream(
                jpegData: calibratedJpeg ?? Data(),
                prompt: artistPrompt,
                systemInstruction: artistSystem,
                modelOverride: route.model,
                thinkingLevelOverride: artistThinking,
                maxOutputTokens: 8192,
                responseMimeType: "application/json"
            ) { delta in
                if let flush = await coalescer.ingest(delta) {
                    await storeRef.appendStreamedShapes(
                        overlayId: overlayId,
                        newShapes: flush.shapes,
                        title: flush.title
                    )
                }
            }

            let remaining = await coalescer.flushRemaining()
            if !remaining.pending.isEmpty {
                await overlayStore.appendStreamedShapes(
                    overlayId: overlayId,
                    newShapes: remaining.pending,
                    title: remaining.title.isEmpty ? nil : remaining.title
                )
            }

            var streamedShapes = remaining.all
            let resolvedTitle = remaining.title

            // Fallback safety net for non-standard or single-object JSON payloads
            if streamedShapes.isEmpty && !rawJson.isEmpty {
                let fallbackParsed = VisualOverlayParser.parseDrawShapes(raw: rawJson, defaultBrush: brush)
                    .map { $0.withDelayMs(0) }
                if !fallbackParsed.isEmpty {
                    streamedShapes = fallbackParsed
                    await overlayStore.appendStreamedShapes(
                        overlayId: overlayId,
                        newShapes: fallbackParsed,
                        title: resolvedTitle.isEmpty ? nil : resolvedTitle
                    )
                }
            }

            guard !streamedShapes.isEmpty else {
                _ = await overlayStore.dismiss(id: overlayId)
                return .fail("Scene marker artist did not produce valid drawing shapes for '\(prompt)'.")
            }

            var verifyNote = ""
            if ImageCanvasEngine.shouldVerifyDrawing(
                prompt: prompt,
                complexity: complexity,
                verifyParam: verifyParam,
                routeTier: route.tier,
                shapeCount: streamedShapes.count
            ) {
                let pass1Shapes = streamedShapes
                let pass1BaseJpeg = sharedJpeg
                let pass1Prompt = prompt
                let pass1Brush = brush
                let pass1ApiKey = apiKey
                await overlayStore.launchBackgroundRefine(overlayId: overlayId) {
                    guard !Task.isCancelled else { return }
                    guard let previewJpeg = ImageCanvasEngine.renderShapesForVerification(pass1Shapes, baseJpeg: pass1BaseJpeg) else {
                        return
                    }
                    let shapeSummary: String = pass1Shapes.prefix(48).map { (s: DrawShape) -> String in
                        let b = s.boundingBox01()
                        let x1i = Int((b.minX * 1000.0).rounded())
                        let y1i = Int((b.minY * 1000.0).rounded())
                        let x2i = Int((b.maxX * 1000.0).rounded())
                        let y2i = Int((b.maxY * 1000.0).rounded())
                        return "{\"id\":\"\(s.id)\",\"type\":\"\(s.type)\",\"box\":[\(x1i),\(y1i),\(x2i),\(y2i)],\"color\":\"\(s.color)\",\"label\":\"\(s.label)\"}"
                    }.joined(separator: ",")

                    let verifierClient = GeminiClient(
                        provider: .gemini,
                        apiKey: pass1ApiKey,
                        model: GeminiModel.hydrogen.rawValue,
                        thinkingLevel: .low
                    )
                    let verifyPrompt = """
                    Inspect this Pass-1 drawing preview (with light 100..900 edge ticks ONLY for coordinate reference) against:
                    "\(pass1Prompt)"
                    Current shapes: [\(shapeSummary)]
                    Check alignment, overlaps, edge clipping, and text legibility.
                    If clean and accurate, return strictly: {"ok":true}
                    Otherwise return compact integer 0..1000 JSON:
                    {"ok":false,"issues":"brief note","patches":[{"action":"move","shape_id":"...","dx":0,"dy":-40},{"action":"restyle","shape_id":"...","color":"cyan","stroke_width":5},{"action":"delete","shape_id":"..."},{"action":"add","shape":{...}}]}
                    Or {"ok":false,"replace_all":[...full shapes array...]}.
                    """
                    let verifySystem = "You are J.A.R.V.I.S. Visual QA Verifier. Return strictly compact JSON only ({\"ok\":true} or targeted patches)."
                    guard !Task.isCancelled else { return }
                    guard let rawVerify = try? await verifierClient.generateDeepResponse(
                        prompt: verifyPrompt,
                        imageJpeg: previewJpeg,
                        systemInstruction: verifySystem,
                        maxOutputTokens: 4096,
                        responseMimeType: "application/json"
                    ), !Task.isCancelled else {
                        return
                    }
                    let verdict = ImageCanvasEngine.parseVerificationResponse(rawVerify)
                    if !verdict.approved && !verdict.patches.isEmpty {
                        let patched = VisualOverlayParser.applyShapePatches(
                            to: pass1Shapes,
                            patches: verdict.patches,
                            defaultBrush: pass1Brush
                        )
                        if patched.modifiedCount > 0 && !patched.shapes.isEmpty && !Task.isCancelled {
                            await storeRef.applyRefinedShapes(overlayId: overlayId, refinedShapes: patched.shapes)
                        }
                    }
                }
                verifyNote = " [refining in background]"
            } else {
                await overlayStore.updateStreamingStatus(
                    overlayId: overlayId,
                    status: "",
                    title: resolvedTitle.isEmpty ? nil : resolvedTitle
                )
            }

            let streamDetailNote = sharedJpeg != nil
                ? " via \(route.model) (streamed, 1024px grid)\(verifyNote)"
                : " via \(route.model) (streamed)\(verifyNote)"
            let titleSummary = resolvedTitle.isEmpty ? "" : " '\(resolvedTitle)'"
            let idsNote = VisualToolArgHelper.formatShapeIdsSummary(streamedShapes)
            return .ok("Drew \(streamedShapes.count) \(brush.rawValue) shape(s) on screen\(titleSummary) (overlay_id=\(overlayId)\(idsNote))\(streamDetailNote).")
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
        let idsNote = VisualToolArgHelper.formatShapeIdsSummary(finalShapes)
        return .ok("Drew \(finalShapes.count) \(brush.rawValue) shape(s) on screen\(titleSummary) (overlay_id=\(overlayId)\(idsNote))\(detailNote).")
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
            let calibratedJpeg: Data? = sharedJpeg.flatMap { (raw: Data) -> Data? in
                guard let uiImg = UIImage(data: raw) else { return raw }
                let encoded = ImageCanvasEngine.encodeVisionJpegWithGrid(
                    from: uiImg,
                    maxDimension: 1024.0,
                    quality: 0.74,
                    drawGrid: true
                )
                return encoded.isEmpty ? raw : encoded
            }
            let sceneContext = calibratedJpeg != nil
                ? "Reference photo/worksheet has a temporary 10x10 0..1000 calibration grid (100..900 lines & edge ticks) ONLY for coordinate reading — align every text box cleanly onto blanks/regions without overlap and NEVER draw the grid."
                : "No photo attached; lay out clean, well-spaced text boxes across the 0..1000 canvas leaving margin (60..940)."

            let boxPrompt = """
            Compose on-screen wrapped text box(es) for: "\(prompt)"
            Default style: \(defaultStyle.rawValue) | Default align: \(defaultAlign) | Default font_size: \(Int(defaultFontSize.rounded())) | Default color: \(accentColor)
            \(sceneContext)

            Output STRICTLY compact single-line minified JSON (NO indentation, NO markdown fences, NO commentary):
            {"title":"Short Title","boxes":[...1 to 48 text box objects...]}
            Use INTEGER 0..1000 coordinates ONLY (no decimals) and OMIT redundant defaults and delay_ms.
            Schema: {"id":"note_1","type":"textbox","x":120,"y":180,"width":360,"title":"Header","text":"Wrapped multi-line\\ntext","box_style":"glass|paper|sticky|transparent|outline","align":"left|center|right","font_size":15,"color":"navy|black|blue|white|amber|cyan|emerald|red|yellow|pink|#RRGGBB"}
            You may also use integer "box_2d":[ymin,xmin,ymax,xmax] to align tightly onto a worksheet blank.
            For white worksheets use "box_style":"paper" or "transparent" with "navy"/"black" ink; for dark screens use "glass" or "sticky".
            """
            let boxSystem = "You are J.A.R.V.I.S. Vision Text Box Composer. Output strictly compact single-line JSON {\"title\":\"...\",\"boxes\":[...]} with integer 0..1000 coordinates, zero prose and zero markdown fences."

            do {
                let rawJson = try await composerClient.generateDeepResponse(
                    prompt: boxPrompt,
                    imageJpeg: calibratedJpeg,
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
        let idsNote = VisualToolArgHelper.formatShapeIdsSummary(finalShapes)
        return .ok("Added \(finalShapes.count) \(defaultStyle.rawValue) text box(es) on screen\(titleSummary) (overlay_id=\(overlayId)\(idsNote))\(detailNote).")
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
