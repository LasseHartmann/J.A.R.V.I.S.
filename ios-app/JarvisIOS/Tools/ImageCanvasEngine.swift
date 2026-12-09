import CoreGraphics
import CoreImage
import Foundation
import UIKit

/// Floating canvas window geometry in workspace points (top-left origin).
struct ImageCanvasBounds: Equatable, Sendable {
    static let minWidth: Double = 220.0
    static let minHeight: Double = 200.0
    static let defaultWidth: Double = 340.0
    static let defaultHeight: Double = 360.0

    var x: Double
    var y: Double
    var width: Double
    var height: Double

    init(
        x: Double = 24.0,
        y: Double = 72.0,
        width: Double = ImageCanvasBounds.defaultWidth,
        height: Double = ImageCanvasBounds.defaultHeight
    ) {
        self.x = x
        self.y = y
        self.width = width
        self.height = height
    }
}

/// Active state snapshot published by `ImageCanvasStore` to `ImageCanvasWindowView`.
struct ImageCanvasSessionState: Equatable {
    let windowId: String
    var title: String
    var source: String
    var cameraLens: String
    var currentImage: UIImage
    var imageRevision: Int
    var imagePixelWidth: Int
    var imagePixelHeight: Int
    var canUndo: Bool
    var canRedo: Bool
    var undoCount: Int
    var redoCount: Int
    var bounds: ImageCanvasBounds
    var isMinimized: Bool
    var lastSummary: String
    var vectorLayerCount: Int = 0
    var vectorLayerIds: [String] = []
    var hasOriginalComparison: Bool = false
    var streamingStatus: String = ""

    static func == (lhs: ImageCanvasSessionState, rhs: ImageCanvasSessionState) -> Bool {
        lhs.windowId == rhs.windowId
            && lhs.title == rhs.title
            && lhs.source == rhs.source
            && lhs.cameraLens == rhs.cameraLens
            && lhs.imageRevision == rhs.imageRevision
            && lhs.imagePixelWidth == rhs.imagePixelWidth
            && lhs.imagePixelHeight == rhs.imagePixelHeight
            && lhs.canUndo == rhs.canUndo
            && lhs.canRedo == rhs.canRedo
            && lhs.undoCount == rhs.undoCount
            && lhs.redoCount == rhs.redoCount
            && lhs.bounds == rhs.bounds
            && lhs.isMinimized == rhs.isMinimized
            && lhs.lastSummary == rhs.lastSummary
            && lhs.vectorLayerCount == rhs.vectorLayerCount
            && lhs.vectorLayerIds == rhs.vectorLayerIds
            && lhs.hasOriginalComparison == rhs.hasOriginalComparison
            && lhs.streamingStatus == rhs.streamingStatus
    }
}

/// Pure unit-testable incremental JSON stream scanner for Gemini SSE drawing & editing payloads.
/// Extracts early top-level `title` and `monitorNumber` before the target array opens, then immediately
/// parses and returns each complete top-level `{...}` dict the exact millisecond its closing `}` arrives.
final class IncrementalShapeStreamExtractor {
    private enum Mode {
        case seekingRoot
        case inRootObject
        case inTargetArray
        case finished
    }

    private static let quoteScalar: UnicodeScalar = "\""
    private static let backslashScalar: UnicodeScalar = "\\"
    private static let lBraceScalar: UnicodeScalar = "{"
    private static let rBraceScalar: UnicodeScalar = "}"
    private static let lBracketScalar: UnicodeScalar = "["
    private static let rBracketScalar: UnicodeScalar = "]"
    private static let colonScalar: UnicodeScalar = ":"
    private static let commaScalar: UnicodeScalar = ","

    let maxItems: Int
    let targetArrayKeys: Set<String>

    private(set) var title: String = ""
    private(set) var monitorNumber: Int? = nil
    private(set) var emittedCount: Int = 0

    private var mode: Mode = .seekingRoot
    private var startedInRootObject: Bool = false

    // Root-object state
    private var rootInString: Bool = false
    private var rootEscaped: Bool = false
    private var rootStringScalars = String.UnicodeScalarView()
    private var rootPendingKey: String? = nil
    private var rootExpectingValue: Bool = false
    private var rootScalarValueBuf: String = ""
    private var rootSkipDepth: Int = 0

    // Target-array state
    private var arrayObjDepth: Int = 0
    private var arrayInString: Bool = false
    private var arrayEscaped: Bool = false
    private var arrayObjScalars = String.UnicodeScalarView()

    init(
        maxItems: Int = 96,
        arrayKeys: Set<String> = ["shapes", "operations", "ops", "edits", "boxes", "items"]
    ) {
        self.maxItems = max(1, maxItems)
        self.targetArrayKeys = Set(arrayKeys.map { $0.lowercased() })
    }

    func reset() {
        title = ""
        monitorNumber = nil
        emittedCount = 0
        mode = .seekingRoot
        startedInRootObject = false
        rootInString = false
        rootEscaped = false
        rootStringScalars = String.UnicodeScalarView()
        rootPendingKey = nil
        rootExpectingValue = false
        rootScalarValueBuf = ""
        rootSkipDepth = 0
        arrayObjDepth = 0
        arrayInString = false
        arrayEscaped = false
        arrayObjScalars = String.UnicodeScalarView()
    }

    func feed(_ chunk: String) -> [[String: Any]] {
        guard !chunk.isEmpty, mode != .finished else { return [] }
        var completed: [[String: Any]] = []

        for scalar in chunk.unicodeScalars {
            switch mode {
            case .seekingRoot:
                if scalar == Self.lBracketScalar {
                    startedInRootObject = false
                    mode = .inTargetArray
                } else if scalar == Self.lBraceScalar {
                    startedInRootObject = true
                    mode = .inRootObject
                }

            case .inRootObject:
                processRootObjectScalar(scalar)

            case .inTargetArray:
                if let dict = processTargetArrayScalar(scalar) {
                    completed.append(dict)
                }

            case .finished:
                break
            }
        }

        return completed
    }

    private func processRootObjectScalar(_ scalar: UnicodeScalar) {
        if rootSkipDepth > 0 {
            if rootInString {
                if rootEscaped {
                    rootEscaped = false
                } else if scalar == Self.backslashScalar {
                    rootEscaped = true
                } else if scalar == Self.quoteScalar {
                    rootInString = false
                }
            } else {
                if scalar == Self.quoteScalar {
                    rootInString = true
                    rootEscaped = false
                } else if scalar == Self.lBraceScalar || scalar == Self.lBracketScalar {
                    rootSkipDepth += 1
                } else if scalar == Self.rBraceScalar || scalar == Self.rBracketScalar {
                    rootSkipDepth -= 1
                    if rootSkipDepth == 0 {
                        rootPendingKey = nil
                        rootExpectingValue = false
                        rootScalarValueBuf = ""
                    }
                }
            }
            return
        }

        if rootInString {
            rootStringScalars.append(scalar)
            if rootEscaped {
                rootEscaped = false
            } else if scalar == Self.backslashScalar {
                rootEscaped = true
            } else if scalar == Self.quoteScalar {
                rootInString = false
                let decoded = Self.decodeJsonStringLiteral(String(rootStringScalars))
                rootStringScalars = String.UnicodeScalarView()
                if rootExpectingValue {
                    applyRootStringValue(decoded, forKey: rootPendingKey)
                    rootPendingKey = nil
                    rootExpectingValue = false
                    rootScalarValueBuf = ""
                } else {
                    rootPendingKey = decoded
                }
            }
            return
        }

        if scalar == Self.quoteScalar {
            rootInString = true
            rootEscaped = false
            rootScalarValueBuf = ""
            rootStringScalars = String.UnicodeScalarView()
            rootStringScalars.append(scalar)
        } else if scalar == Self.colonScalar {
            if rootPendingKey != nil {
                rootExpectingValue = true
                rootScalarValueBuf = ""
            }
        } else if scalar == Self.lBracketScalar {
            let keyLower = (rootPendingKey ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if rootExpectingValue && targetArrayKeys.contains(keyLower) {
                rootPendingKey = nil
                rootExpectingValue = false
                rootScalarValueBuf = ""
                arrayObjDepth = 0
                arrayInString = false
                arrayEscaped = false
                arrayObjScalars = String.UnicodeScalarView()
                mode = .inTargetArray
            } else {
                rootSkipDepth = 1
            }
        } else if scalar == Self.lBraceScalar {
            rootSkipDepth = 1
        } else if scalar == Self.commaScalar || scalar == Self.rBraceScalar {
            if rootExpectingValue {
                applyRootScalarValue(rootScalarValueBuf, forKey: rootPendingKey)
            }
            rootPendingKey = nil
            rootExpectingValue = false
            rootScalarValueBuf = ""
            if scalar == Self.rBraceScalar {
                mode = .finished
            }
        } else if rootExpectingValue {
            rootScalarValueBuf.unicodeScalars.append(scalar)
        }
    }

    private func processTargetArrayScalar(_ scalar: UnicodeScalar) -> [String: Any]? {
        if arrayObjDepth == 0 {
            if arrayInString {
                if arrayEscaped {
                    arrayEscaped = false
                } else if scalar == Self.backslashScalar {
                    arrayEscaped = true
                } else if scalar == Self.quoteScalar {
                    arrayInString = false
                }
                return nil
            }
            if scalar == Self.quoteScalar {
                arrayInString = true
                arrayEscaped = false
            } else if scalar == Self.lBraceScalar {
                arrayObjDepth = 1
                arrayInString = false
                arrayEscaped = false
                arrayObjScalars = String.UnicodeScalarView()
                if emittedCount < maxItems {
                    arrayObjScalars.append(scalar)
                }
            } else if scalar == Self.rBracketScalar {
                if startedInRootObject {
                    rootPendingKey = nil
                    rootExpectingValue = false
                    rootScalarValueBuf = ""
                    mode = .inRootObject
                } else {
                    mode = .finished
                }
            }
            return nil
        }

        let shouldRecord = (emittedCount < maxItems)
        if shouldRecord {
            arrayObjScalars.append(scalar)
        }

        if arrayInString {
            if arrayEscaped {
                arrayEscaped = false
            } else if scalar == Self.backslashScalar {
                arrayEscaped = true
            } else if scalar == Self.quoteScalar {
                arrayInString = false
            }
            return nil
        }

        if scalar == Self.quoteScalar {
            arrayInString = true
            arrayEscaped = false
        } else if scalar == Self.lBraceScalar {
            arrayObjDepth += 1
        } else if scalar == Self.rBraceScalar {
            arrayObjDepth -= 1
            if arrayObjDepth == 0 {
                guard shouldRecord else {
                    arrayObjScalars = String.UnicodeScalarView()
                    return nil
                }
                let rawObj = String(arrayObjScalars)
                arrayObjScalars = String.UnicodeScalarView()
                if let data = rawObj.data(using: .utf8),
                   let parsed = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                    emittedCount += 1
                    return parsed
                }
            }
        }
        return nil
    }

    private func applyRootStringValue(_ value: String, forKey key: String?) {
        let lowerKey = (key ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let cleaned = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleaned.isEmpty else { return }
        if lowerKey == "title" || lowerKey == "heading" || lowerKey == "name" {
            if title.isEmpty {
                title = cleaned
            }
        } else if lowerKey == "monitor" || lowerKey == "monitor_number" || lowerKey == "monitornumber" {
            if monitorNumber == nil, let num = Int(cleaned) {
                monitorNumber = num
            }
        }
    }

    private func applyRootScalarValue(_ rawScalar: String, forKey key: String?) {
        let lowerKey = (key ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard lowerKey == "monitor" || lowerKey == "monitor_number" || lowerKey == "monitornumber" else {
            return
        }
        let cleaned = rawScalar.trimmingCharacters(in: .whitespacesAndNewlines)
        if monitorNumber == nil {
            if let intVal = Int(cleaned) {
                monitorNumber = intVal
            } else if let dblVal = Double(cleaned), dblVal.isFinite {
                monitorNumber = Int(dblVal.rounded())
            }
        }
    }

    private static func decodeJsonStringLiteral(_ rawQuoted: String) -> String {
        if let data = rawQuoted.data(using: .utf8),
           let parsed = try? JSONSerialization.jsonObject(with: data, options: .fragmentsAllowed) as? String {
            return parsed
        }
        var inner = rawQuoted
        if inner.hasPrefix("\"") { inner.removeFirst() }
        if inner.hasSuffix("\"") { inner.removeLast() }
        return inner
    }
}

/// Parsed outcome from Pass-2 visual self-verification ("Draw -> Inspect -> Refine").
struct DrawingVerificationVerdict {
    let approved: Bool
    let issues: String
    let patches: [[String: Any]]
}

/// Result returned after applying one or more edit operations to a `UIImage`.
struct ImageCanvasApplyResult {
    let image: UIImage
    let applied: [String]
    let skipped: [String]
}

/// Pure CoreImage + CoreGraphics / UIKit image editing & studio vector engine for J.A.R.V.I.S. v6.1.0.
/// Supports 25+ geometry, tone, filter, privacy-region, caption, calibration-grid grounding,
/// 2-pass visual self-verification, 8 studio brushes, SVG Bézier paths, and non-destructive vector layers.
enum ImageCanvasEngine {
    static let maxWorkingDimension: CGFloat = 1600.0
    static let maxUndoSteps: Int = 20
    static let maxShapes: Int = 96
    static let maxOperationsPerCall: Int = 96

    private static let sharedCIContext: CIContext = CIContext(options: [
        .useSoftwareRenderer: false
    ])

    // MARK: - Normalization & Compact History Encoding

    /// Redraws an image upright (`scale = 1.0`, `.up` orientation) and caps longest dimension to `maxDim`.
    static func normalizeWorkingImage(
        _ image: UIImage,
        maxDim: CGFloat = maxWorkingDimension
    ) -> UIImage {
        let srcW = max(1.0, image.size.width * image.scale)
        let srcH = max(1.0, image.size.height * image.scale)
        let longest = max(srcW, srcH)
        let ratio: CGFloat = longest > maxDim ? (maxDim / longest) : 1.0
        let targetW = max(1.0, (srcW * ratio).rounded())
        let targetH = max(1.0, (srcH * ratio).rounded())
        let targetSize = CGSize(width: targetW, height: targetH)

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = false
        let renderer = UIGraphicsImageRenderer(size: targetSize, format: format)
        return renderer.image { _ in
            image.draw(in: CGRect(origin: .zero, size: targetSize))
        }
    }

    /// Compresses a working image into compact JPEG bytes for memory-efficient 20-step Undo/Redo history.
    static func encodeHistorySnapshot(_ image: UIImage) -> Data? {
        if let jpeg = image.jpegData(compressionQuality: 0.90) {
            return jpeg
        }
        return image.pngData()
    }

    static func decodeHistorySnapshot(_ data: Data) -> UIImage? {
        guard let raw = UIImage(data: data) else { return nil }
        return normalizeWorkingImage(raw, maxDim: maxWorkingDimension)
    }

    /// Encodes a resized JPEG (<= 1024px, quality 0.74) suitable for fast Gemini 4 Vision inspection & editing.
    static func encodeForVision(_ image: UIImage, maxDim: CGFloat = 1024.0, quality: CGFloat = 0.74) -> Data? {
        let resized = normalizeWorkingImage(image, maxDim: maxDim)
        return resized.jpegData(compressionQuality: quality)
    }

    static func pixelSize(of image: UIImage) -> (width: Int, height: Int) {
        if let cg = image.cgImage {
            return (max(1, cg.width), max(1, cg.height))
        }
        let w = max(1, Int((image.size.width * image.scale).rounded()))
        let h = max(1, Int((image.size.height * image.scale).rounded()))
        return (w, h)
    }

    // MARK: - Phase 1: Single-Pass 1024px Calibration-Grid Vision Grounding & 2-Pass Self-Verification

    /// Single-pass Vision JPEG encoder: downscales `image` to `maxDimension` (default 1024px),
    /// optionally draws the translucent 10x10 `0..1000` calibration grid directly onto the in-memory surface,
    /// and encodes JPEG ONCE (cutting Vision prefill latency 30-50% with zero double JPEG encode/decode).
    static func encodeVisionJpegWithGrid(
        from image: UIImage,
        maxDimension: CGFloat = 1024.0,
        quality: CGFloat = 0.74,
        drawGrid: Bool = true,
        lightEdgeTicksOnly: Bool = false
    ) -> Data {
        let rendered: UIImage
        if drawGrid {
            rendered = overlayCalibrationGrid(
                on: image,
                lightEdgeTicksOnly: lightEdgeTicksOnly,
                maxDim: maxDimension
            )
        } else {
            rendered = normalizeWorkingImage(image, maxDim: maxDimension)
        }
        return rendered.jpegData(compressionQuality: quality) ?? Data()
    }

    /// Renders a crisp translucent 10x10 `0..1000` coordinate calibration grid (hairline lines at 100..900
    /// + compact edge coordinate ticks 100..900 along top & left borders) onto a NEW off-screen copy ONLY
    /// for Gemini Vision grounding (never mutates or displays to the user).
    static func overlayCalibrationGrid(
        on image: UIImage,
        lightEdgeTicksOnly: Bool = false,
        maxDim: CGFloat = 1024.0
    ) -> UIImage {
        let srcW = max(1.0, image.size.width * image.scale)
        let srcH = max(1.0, image.size.height * image.scale)
        let longest = max(srcW, srcH)
        let ratio: CGFloat = longest > maxDim ? (maxDim / longest) : 1.0
        let targetW = max(1.0, (srcW * ratio).rounded())
        let targetH = max(1.0, (srcH * ratio).rounded())
        let size = CGSize(width: targetW, height: targetH)
        guard size.width >= 16.0, size.height >= 16.0 else {
            return normalizeWorkingImage(image, maxDim: maxDim)
        }

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = false
        let renderer = UIGraphicsImageRenderer(size: size, format: format)
        return renderer.image { ctx in
            image.draw(in: CGRect(origin: .zero, size: size))
            let cg = ctx.cgContext
            cg.saveGState()

            let minDim = min(size.width, size.height)
            let fontSize = CGFloat(max(8.5, min(14.0, Double(minDim) * 0.017)))
            let tickFont = UIFont.monospacedSystemFont(ofSize: fontSize, weight: .bold)
            let textAttrs: [NSAttributedString.Key: Any] = [
                .font: tickFont,
                .foregroundColor: UIColor(red: 0.72, green: 0.94, blue: 1.0, alpha: 0.95)
            ]

            let darkLineColor = UIColor.black.withAlphaComponent(lightEdgeTicksOnly ? 0.14 : 0.30).cgColor
            let brightLineColor = UIColor(red: 0.32, green: 0.84, blue: 0.99, alpha: lightEdgeTicksOnly ? 0.16 : 0.42).cgColor
            let tickLen = CGFloat(max(6.0, min(14.0, Double(minDim) * 0.018)))

            for step in 1...9 {
                let frac = CGFloat(step) / 10.0
                let x = (size.width * frac).rounded() + 0.5
                let y = (size.height * frac).rounded() + 0.5
                let label = "\(step * 100)"
                let nsLabel = NSString(string: label)
                let labelSz = nsLabel.size(withAttributes: textAttrs)

                // Hairline grid lines (full lines for Pass-1 grounding; subtle guide hairlines + crisp ticks for Pass-2)
                cg.setLineWidth(lightEdgeTicksOnly ? 1.0 : 1.6)
                cg.setStrokeColor(darkLineColor)
                cg.move(to: CGPoint(x: x, y: 0.0))
                cg.addLine(to: CGPoint(x: x, y: size.height))
                cg.move(to: CGPoint(x: 0.0, y: y))
                cg.addLine(to: CGPoint(x: size.width, y: y))
                cg.strokePath()

                cg.setLineWidth(0.8)
                cg.setStrokeColor(brightLineColor)
                cg.move(to: CGPoint(x: x, y: 0.0))
                cg.addLine(to: CGPoint(x: x, y: size.height))
                cg.move(to: CGPoint(x: 0.0, y: y))
                cg.addLine(to: CGPoint(x: size.width, y: y))
                cg.strokePath()

                // Crisp edge tick marks along top and left borders
                cg.setLineWidth(1.4)
                cg.setStrokeColor(UIColor(red: 0.32, green: 0.84, blue: 0.99, alpha: 0.85).cgColor)
                cg.move(to: CGPoint(x: x, y: 0.0))
                cg.addLine(to: CGPoint(x: x, y: tickLen))
                cg.move(to: CGPoint(x: 0.0, y: y))
                cg.addLine(to: CGPoint(x: tickLen, y: y))
                cg.strokePath()

                // Top border coordinate pill ("100".."900")
                let padX: CGFloat = 3.0
                let padY: CGFloat = 1.5
                let topW = labelSz.width + padX * 2.0
                let topH = labelSz.height + padY * 2.0
                let topX = max(2.0, min(size.width - topW - 2.0, x - topW * 0.5))
                let topRect = CGRect(x: topX, y: 2.0, width: topW, height: topH)
                UIColor(red: 0.03, green: 0.05, blue: 0.09, alpha: 0.72).setFill()
                UIBezierPath(roundedRect: topRect, cornerRadius: 3.0).fill()
                nsLabel.draw(at: CGPoint(x: topRect.minX + padX, y: topRect.minY + padY), withAttributes: textAttrs)

                // Left border coordinate pill ("100".."900")
                let leftW = labelSz.width + padX * 2.0
                let leftH = labelSz.height + padY * 2.0
                let leftY = max(topRect.maxY + 2.0, min(size.height - leftH - 2.0, y - leftH * 0.5))
                let leftRect = CGRect(x: 2.0, y: leftY, width: leftW, height: leftH)
                UIColor(red: 0.03, green: 0.05, blue: 0.09, alpha: 0.72).setFill()
                UIBezierPath(roundedRect: leftRect, cornerRadius: 3.0).fill()
                nsLabel.draw(at: CGPoint(x: leftRect.minX + padX, y: leftRect.minY + padY), withAttributes: textAttrs)
            }

            cg.restoreGState()
        }
    }

    /// Overlays the translucent 10x10 `0..1000` coordinate calibration grid onto encoded JPEG bytes
    /// for temporary Gemini Vision transmission ONLY (single-pass 1024px, quality 0.74).
    static func overlayCalibrationGridJpeg(
        _ data: Data,
        lightEdgeTicksOnly: Bool = false,
        maxDimension: CGFloat = 1024.0,
        quality: CGFloat = 0.74
    ) -> Data {
        guard let img = UIImage(data: data) else { return data }
        let encoded = encodeVisionJpegWithGrid(
            from: img,
            maxDimension: maxDimension,
            quality: quality,
            drawGrid: true,
            lightEdgeTicksOnly: lightEdgeTicksOnly
        )
        return encoded.isEmpty ? data : encoded
    }

    private static let verificationHintKeywords: [String] = [
        "sketch", "hat", "worksheet", "diagram", "illustration", "portrait",
        "precise", "exact", "skizze", "hut", "arbeitsblatt", "diagramm",
        "genau", "präzise", "praezise", "porträt", "portraet", "align", "ausrichten"
    ]

    /// Decides whether Pass-2 Visual Self-Verification ("Draw -> Inspect -> Refine") should run.
    static func shouldVerifyDrawing(
        prompt: String,
        complexity: String,
        verifyParam: Bool?,
        routeTier: ModelTier,
        shapeCount: Int
    ) -> Bool {
        if let explicit = verifyParam {
            return explicit
        }
        let normComp = complexity.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if normComp == "complex" || normComp == "frontier" || normComp == "deep" || normComp == "neon" || normComp == "carbon" {
            return true
        }
        if routeTier != .fast {
            return true
        }
        if shapeCount >= 5 {
            return true
        }
        let lowerPrompt = prompt.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        for hint in verificationHintKeywords {
            if hint == "hat" || hint == "hut" {
                let tokens = lowerPrompt.components(separatedBy: CharacterSet.alphanumerics.inverted)
                if tokens.contains(hint) { return true }
            } else if lowerPrompt.contains(hint) {
                return true
            }
        }
        return false
    }

    private static let aiPaintHintKeywords: [String] = [
        "photorealistic", "photo realistic", "oil painting", "watercolor", "watercolour",
        "replace background", "change background", "remove background", "remove object",
        "remove the", "inpaint", "make it look like", "style transfer", "anime style",
        "cyberpunk style", "turn into", "studio lighting", "photoshop", "cinematic lighting",
        "relight", "generative fill", "ai paint", "hintergrund ersetzen", "hintergrund ändern",
        "fotorealistisch", "ölbild", "oelbild", "aquarell", "retuschier", "entferne das", "entferne den"
    ]

    /// Decides whether `edit_image_window` should invoke native Gemini AI generative paint mode.
    static func shouldUseAiPaintMode(prompt: String, mode: String) -> Bool {
        let normMode = mode.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if normMode == "paint" || normMode == "ai_paint" || normMode == "generative" {
            return true
        }
        if normMode == "vector" || normMode == "draw" {
            return false
        }
        let lower = prompt.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !lower.isEmpty else { return false }
        for cue in aiPaintHintKeywords {
            if lower.contains(cue) {
                return true
            }
        }
        return false
    }

    /// Parses Pass-2 Visual QA JSON response (`{"ok":true}` or targeted patches / `replace_all`).
    static func parseVerificationResponse(_ raw: String) -> DrawingVerificationVerdict {
        let cleaned = stripCodeFences(raw).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleaned.isEmpty else {
            return DrawingVerificationVerdict(approved: true, issues: "", patches: [])
        }
        var jsonSlice = cleaned
        if let first = cleaned.firstIndex(of: "{"),
           let last = cleaned.lastIndex(of: "}"),
           first <= last {
            jsonSlice = String(cleaned[first...last])
        }
        guard let data = jsonSlice.data(using: .utf8),
              let dict = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return DrawingVerificationVerdict(approved: true, issues: "", patches: [])
        }

        let okFlag = firstBool(in: dict, keys: ["ok", "approved", "valid"]) ?? true
        let issues = firstString(in: dict, keys: ["issues", "reason", "notes", "critique"])
        if okFlag {
            return DrawingVerificationVerdict(approved: true, issues: issues, patches: [])
        }

        var patches: [[String: Any]] = []
        if let replaceArr = dict["replace_all"] as? [Any], !replaceArr.isEmpty {
            let patch: [String: Any] = ["action": "replace_all", "shapes": replaceArr]
            patches.append(patch)
        } else if let rawPatches = dict["patches"] as? [Any] {
            for item in rawPatches {
                if let d = item as? [String: Any] {
                    patches.append(d)
                }
            }
        } else if let rawOps = dict["operations"] as? [Any], !rawOps.isEmpty {
            let patch: [String: Any] = ["action": "replace_all", "shapes": rawOps]
            patches.append(patch)
        }

        return DrawingVerificationVerdict(approved: patches.isEmpty, issues: issues, patches: patches)
    }

    /// Creates a clean dark Stark canvas image used when verifying screen drawings without a shared photo.
    static func makeBlankCanvasImage(width: Int = 800, height: Int = 600) -> UIImage {
        let size = CGSize(width: CGFloat(max(64, width)), height: CGFloat(max(64, height)))
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(size: size, format: format)
        return renderer.image { ctx in
            ctx.cgContext.setFillColor(UIColor(red: 0.04, green: 0.05, blue: 0.08, alpha: 1.0).cgColor)
            ctx.cgContext.fill(CGRect(origin: .zero, size: size))
        }
    }

    /// Composites Pass-1 `DrawShape`s onto an off-screen copy of `baseJpeg` (with light edge ticks)
    /// for Pass-2 Gemini Vision self-verification or fast Vision `refine`.
    static func renderShapesForVerification(
        _ shapes: [DrawShape],
        baseJpeg: Data?,
        maxDim: CGFloat = 1024.0,
        quality: CGFloat = 0.74
    ) -> Data? {
        guard !shapes.isEmpty else { return nil }
        let baseImg: UIImage
        if let raw = baseJpeg, let decoded = UIImage(data: raw) {
            baseImg = normalizeWorkingImage(decoded, maxDim: maxDim)
        } else {
            let blankW = maxDim <= 800.0 ? Int(maxDim) : 800
            let blankH = max(480, Int((Double(blankW) * 0.75).rounded()))
            baseImg = makeBlankCanvasImage(width: blankW, height: blankH)
        }
        let vectorDicts = shapes.map { $0.toVectorDict() }
        let composited = compositeVectorLayers(vectorDicts, onto: baseImg)
        let encoded = encodeVisionJpegWithGrid(
            from: composited,
            maxDimension: maxDim,
            quality: quality,
            drawGrid: true,
            lightEdgeTicksOnly: true
        )
        return encoded.isEmpty ? nil : encoded
    }

    /// Composites Pass-1 vector layer dicts onto an off-screen copy of `baseImage` (with light edge ticks)
    /// for Pass-2 Gemini Vision self-verification in `EditImageWindowTool` (1024px, quality 0.74).
    static func renderVectorLayersForVerification(_ layers: [[String: Any]], onto baseImage: UIImage) -> Data? {
        guard !layers.isEmpty else { return nil }
        let resized = normalizeWorkingImage(baseImage, maxDim: 1024.0)
        let composited = compositeVectorLayers(layers, onto: resized)
        let encoded = encodeVisionJpegWithGrid(
            from: composited,
            maxDimension: 1024.0,
            quality: 0.74,
            drawGrid: true,
            lightEdgeTicksOnly: true
        )
        return encoded.isEmpty ? nil : encoded
    }

    // MARK: - Phase 2: Non-Destructive Editable Vector Layer Engine

    static func isVectorDrawOperation(_ dict: [String: Any]) -> Bool {
        let op = resolvedOpName(for: dict)
        return op == "draw" || op == "annotate" || op == "markup"
    }

    /// Expands draw operations (including nested `shapes: [...]`) into individual editable vector layer dicts
    /// with guaranteed unique semantic `"id"` keys.
    static func expandVectorDrawOperations(
        _ ops: [[String: Any]],
        existingIds: Set<String> = [],
        defaultBrush: DrawBrush = .marker
    ) -> [[String: Any]] {
        var usedIds = existingIds
        var result: [[String: Any]] = []
        var counter = existingIds.count

        for op in ops {
            guard isVectorDrawOperation(op) else { continue }
            let parentBrush = firstString(in: op, keys: ["brush", "brush_style"])
            let parentColor = firstString(in: op, keys: ["color", "stroke_color", "accent_color"])
            let parentGroup = VisualOverlayParser.normalizeGroupName(firstString(in: op, keys: ["group", "group_id", "groupId", "object_group"]))

            var rawList: [[String: Any]] = []
            if let nested = op["shapes"] as? [Any] {
                for item in nested {
                    if let d = item as? [String: Any] {
                        rawList.append(d)
                    }
                }
            } else {
                rawList.append(op)
            }

            for rawItem in rawList {
                if result.count >= maxShapes { break }
                var copy = rawItem
                copy["op"] = "draw"
                if firstString(in: copy, keys: ["brush", "brush_style"]).isEmpty {
                    copy["brush"] = parentBrush.isEmpty ? defaultBrush.rawValue : parentBrush
                }
                if firstString(in: copy, keys: ["color", "stroke", "stroke_color", "accent_color"]).isEmpty && !parentColor.isEmpty {
                    copy["color"] = parentColor
                }

                let explicitId = firstString(in: copy, keys: ["id", "shape_id"])
                let inferredShape = inferVectorShapeType(copy)
                let label = firstString(in: copy, keys: ["label"])
                let title = firstString(in: copy, keys: ["title", "header"])
                let target = firstString(in: copy, keys: ["target"])
                let iconName = firstString(in: copy, keys: ["icon", "badge_icon", "symbol"])
                let assignedId = VisualOverlayParser.makeSemanticShapeId(
                    explicitId: explicitId,
                    type: inferredShape,
                    label: label,
                    title: title,
                    target: target,
                    iconName: iconName,
                    index: counter,
                    usedIds: &usedIds
                )
                copy["id"] = assignedId
                let itemGroup = VisualOverlayParser.normalizeGroupName(firstString(in: copy, keys: ["group", "group_id", "groupId", "object_group"]))
                let finalGroup = itemGroup.isEmpty ? parentGroup : itemGroup
                if !finalGroup.isEmpty {
                    copy["group"] = finalGroup
                }
                if firstString(in: copy, keys: ["shape", "type"]).isEmpty {
                    copy["shape"] = inferredShape
                }
                result.append(copy)
                counter += 1
            }
        }
        return result
    }

    /// Dynamically composites all non-destructive `vectorLayers` over `baseImage` without mutating `baseImage`.
    static func compositeVectorLayers(
        _ layers: [[String: Any]],
        onto baseImage: UIImage,
        originalImage: UIImage? = nil
    ) -> UIImage {
        guard !layers.isEmpty else { return baseImage }
        let working = normalizeWorkingImage(baseImage, maxDim: maxWorkingDimension)
        return renderOverImage(working) { cgCtx in
            for layer in layers.prefix(maxShapes) {
                let brush = DrawBrush.fromWire(firstString(in: layer, keys: ["brush", "brush_style"]))
                if brush == .eraser, let orig = originalImage {
                    eraseToOriginalPixels(layer, in: cgCtx, imageSize: working.size, originalImage: orig)
                } else {
                    _ = drawSingleShape(
                        layer,
                        in: cgCtx,
                        imageSize: working.size,
                        defaultBrush: .marker,
                        defaultColorStr: "amber"
                    )
                }
            }
        }
    }

    /// Computes normalized `0..1` bounding rect of a vector layer dictionary for hit-testing & selection UI.
    static func vectorLayerBoundingBox01(_ dict: [String: Any]) -> CGRect {
        let unitSize = CGSize(width: 1000.0, height: 1000.0)
        let shapeType = inferVectorShapeType(dict)

        switch shapeType {
        case "freehand", "stroke", "polyline", "sketch":
            if let rawPts = dict["points"] as? [Any] {
                let pts = parseNormalizedPoints(rawPts, imageSize: unitSize)
                if !pts.isEmpty {
                    var minX = CGFloat(1000.0); var minY = CGFloat(1000.0)
                    var maxX = CGFloat(0.0); var maxY = CGFloat(0.0)
                    for pt in pts {
                        minX = min(minX, pt.x); minY = min(minY, pt.y)
                        maxX = max(maxX, pt.x); maxY = max(maxY, pt.y)
                    }
                    return CGRect(
                        x: minX / 1000.0,
                        y: minY / 1000.0,
                        width: max(0.03, (maxX - minX) / 1000.0),
                        height: max(0.03, (maxY - minY) / 1000.0)
                    )
                }
            }
        case "line", "segment", "underline", "arrow", "pointer", "vector", "bracket", "brace", "curly_brace", "square_bracket":
            if let (p1, p2) = parseEndpoints(dict, imageSize: unitSize) {
                let minX = min(p1.x, p2.x) / 1000.0
                let minY = min(p1.y, p2.y) / 1000.0
                let maxX = max(p1.x, p2.x) / 1000.0
                let maxY = max(p1.y, p2.y) / 1000.0
                return CGRect(x: minX, y: minY, width: max(0.04, maxX - minX), height: max(0.04, maxY - minY))
            }
        case "circle", "ellipse", "oval", "ring":
            if let oval = parseOvalRect(dict, imageSize: unitSize, forceCircle: shapeType == "circle") {
                return CGRect(x: oval.minX / 1000.0, y: oval.minY / 1000.0, width: max(0.04, oval.width / 1000.0), height: max(0.04, oval.height / 1000.0))
            }
        case "polygon", "poly", "triangle", "hexagon", "pentagon", "diamond", "star":
            let pts = resolvePolygonOrStarPoints(dict, imageSize: unitSize, isStar: shapeType == "star", shapeAlias: shapeType)
            if !pts.isEmpty {
                var minX = CGFloat(1000.0); var minY = CGFloat(1000.0)
                var maxX = CGFloat(0.0); var maxY = CGFloat(0.0)
                for pt in pts {
                    minX = min(minX, pt.x); minY = min(minY, pt.y)
                    maxX = max(maxX, pt.x); maxY = max(maxY, pt.y)
                }
                return CGRect(x: minX / 1000.0, y: minY / 1000.0, width: max(0.04, (maxX - minX) / 1000.0), height: max(0.04, (maxY - minY) / 1000.0))
            }
        case "svg_path", "svg", "svgpath":
            let d = firstString(in: dict, keys: ["svg_path", "svgPath", "d", "path"])
            if let b = VisualOverlayParser.svgPathBoundingBox01(d) {
                return CGRect(
                    x: CGFloat(b.minX),
                    y: CGFloat(b.minY),
                    width: CGFloat(max(0.04, b.maxX - b.minX)),
                    height: CGFloat(max(0.04, b.maxY - b.minY))
                )
            }
        case "badge_icon", "stamp", "icon", "pin_badge", "step_badge":
            let xRaw = firstDouble(in: dict, keys: ["x", "cx", "x1"]) ?? 500.0
            let yRaw = firstDouble(in: dict, keys: ["y", "cy", "y1"]) ?? 500.0
            let pt = normalizedPoint(x: xRaw, y: yRaw, imageSize: unitSize)
            let rRaw = firstDouble(in: dict, keys: ["radius", "r", "size"]) ?? 26.0
            let rNorm = CGFloat(max(0.025, rRaw > 1.0 ? (rRaw / 1000.0) : rRaw))
            return CGRect(x: pt.x / 1000.0 - rNorm, y: pt.y / 1000.0 - rNorm, width: rNorm * 2.0, height: rNorm * 2.0)
        case "text", "label":
            let xRaw = firstDouble(in: dict, keys: ["x", "cx", "x1"]) ?? 500.0
            let yRaw = firstDouble(in: dict, keys: ["y", "cy", "y1"]) ?? 500.0
            let pt = normalizedPoint(x: xRaw, y: yRaw, imageSize: unitSize)
            return CGRect(x: max(0.0, pt.x / 1000.0 - 0.10), y: max(0.0, pt.y / 1000.0 - 0.035), width: 0.20, height: 0.07)
        case "textbox", "text_box", "sticky", "sticky_note", "note", "callout", "speech_bubble", "thought_bubble", "bubble":
            if let box = parseBoxFromParams(dict, imageSize: unitSize) {
                return CGRect(x: box.minX / 1000.0, y: box.minY / 1000.0, width: max(0.08, box.width / 1000.0), height: max(0.06, box.height / 1000.0))
            }
            let xRaw = firstDouble(in: dict, keys: ["x", "x1"]) ?? 100.0
            let yRaw = firstDouble(in: dict, keys: ["y", "y1"]) ?? 100.0
            let wRaw = firstDouble(in: dict, keys: ["width", "w"]) ?? 340.0
            let hRaw = firstDouble(in: dict, keys: ["height", "h"]) ?? 120.0
            let pt = normalizedPoint(x: xRaw, y: yRaw, imageSize: unitSize)
            let wN = CGFloat(max(0.08, wRaw > 1.0 ? (wRaw / 1000.0) : wRaw))
            let hN = CGFloat(max(0.07, hRaw > 1.0 ? (hRaw / 1000.0) : hRaw))
            return CGRect(x: pt.x / 1000.0, y: pt.y / 1000.0, width: wN, height: hN)
        default:
            break
        }

        if let box = parseBoxFromParams(dict, imageSize: unitSize) {
            return CGRect(x: box.minX / 1000.0, y: box.minY / 1000.0, width: max(0.04, box.width / 1000.0), height: max(0.04, box.height / 1000.0))
        }
        return CGRect(x: 0.4, y: 0.4, width: 0.2, height: 0.2)
    }

    static func vectorLayerIntersectsStroke(
        _ dict: [String: Any],
        strokePoints01: [CGPoint],
        hitPadding01: Double = 0.032
    ) -> Bool {
        guard !strokePoints01.isEmpty else { return false }
        let unitSize = CGSize(width: 1.0, height: 1.0)
        if let rawPts = dict["points"] as? [Any] {
            let pts = parseNormalizedPoints(rawPts, imageSize: unitSize)
            if !pts.isEmpty {
                for sp in strokePoints01 {
                    for pt in pts {
                        if Double(hypot(sp.x - pt.x, sp.y - pt.y)) <= hitPadding01 {
                            return true
                        }
                    }
                }
                return false
            }
        }
        let pad = CGFloat(hitPadding01)
        let expanded = vectorLayerBoundingBox01(dict).insetBy(dx: -pad, dy: -pad)
        for sp in strokePoints01 {
            if expanded.contains(sp) {
                return true
            }
        }
        return false
    }

    /// Translates all coordinate fields of a vector layer dictionary by `(dx01, dy01)` in `0..1` normalized units.
    static func translateVectorDict(_ dict: [String: Any], dx01: Double, dy01: Double) -> [String: Any] {
        var copy = dict
        let dx1000 = dx01 * 1000.0
        let dy1000 = dy01 * 1000.0

        func shiftScalar(_ val: Double, delta01: Double, delta1000: Double, use1000: Bool) -> Double {
            if use1000 {
                return clampDouble(val + delta1000, min: 0.0, max: 1000.0)
            }
            return clampDouble(val + delta01, min: 0.0, max: 1.0)
        }

        if let rawPts = copy["points"] as? [Any] {
            let unitPts = parseNormalizedPoints(rawPts, imageSize: CGSize(width: 1000.0, height: 1000.0))
            if !unitPts.isEmpty {
                let shifted: [[Double]] = unitPts.map { (pt: CGPoint) -> [Double] in
                    [
                        clampDouble(Double(pt.x) + dx1000, min: 0.0, max: 1000.0),
                        clampDouble(Double(pt.y) + dy1000, min: 0.0, max: 1000.0)
                    ]
                }
                copy["points"] = shifted
            }
        }

        if let boxRaw = copy["box"], let rect = parseNormalizedBox(boxRaw, imageSize: CGSize(width: 1000.0, height: 1000.0)) {
            let nx1 = clampDouble(Double(rect.minX) + dx1000, min: 0.0, max: 1000.0)
            let ny1 = clampDouble(Double(rect.minY) + dy1000, min: 0.0, max: 1000.0)
            let nx2 = clampDouble(Double(rect.maxX) + dx1000, min: 0.0, max: 1000.0)
            let ny2 = clampDouble(Double(rect.maxY) + dy1000, min: 0.0, max: 1000.0)
            copy["box"] = [nx1, ny1, nx2, ny2]
        }

        if let box2d = copy["box_2d"] as? [Any], box2d.count >= 4 {
            let vals = box2d.prefix(4).compactMap { asDouble($0) }
            if vals.count == 4 {
                let use1000 = (vals.map { abs($0) }.max() ?? 0.0) > 1.0
                copy["box_2d"] = [
                    shiftScalar(vals[0], delta01: dy01, delta1000: dy1000, use1000: use1000),
                    shiftScalar(vals[1], delta01: dx01, delta1000: dx1000, use1000: use1000),
                    shiftScalar(vals[2], delta01: dy01, delta1000: dy1000, use1000: use1000),
                    shiftScalar(vals[3], delta01: dx01, delta1000: dx1000, use1000: use1000)
                ]
            }
        }

        if let x1 = asDouble(copy["x1"]), let y1 = asDouble(copy["y1"]) {
            let x2 = asDouble(copy["x2"])
            let y2 = asDouble(copy["y2"])
            let maxV = max(max(abs(x1), abs(y1)), max(abs(x2 ?? 0.0), abs(y2 ?? 0.0)))
            let use1000 = maxV > 1.0
            copy["x1"] = shiftScalar(x1, delta01: dx01, delta1000: dx1000, use1000: use1000)
            copy["y1"] = shiftScalar(y1, delta01: dy01, delta1000: dy1000, use1000: use1000)
            if let x2v = x2 { copy["x2"] = shiftScalar(x2v, delta01: dx01, delta1000: dx1000, use1000: use1000) }
            if let y2v = y2 { copy["y2"] = shiftScalar(y2v, delta01: dy01, delta1000: dy1000, use1000: use1000) }
        }

        if let cx = asDouble(copy["cx"]), let cy = asDouble(copy["cy"]) {
            let use1000 = max(abs(cx), abs(cy)) > 1.0
            copy["cx"] = shiftScalar(cx, delta01: dx01, delta1000: dx1000, use1000: use1000)
            copy["cy"] = shiftScalar(cy, delta01: dy01, delta1000: dy1000, use1000: use1000)
        }

        if let x = asDouble(copy["x"]), let y = asDouble(copy["y"]) {
            let use1000 = max(abs(x), abs(y)) > 1.0
            copy["x"] = shiftScalar(x, delta01: dx01, delta1000: dx1000, use1000: use1000)
            copy["y"] = shiftScalar(y, delta01: dy01, delta1000: dy1000, use1000: use1000)
        }

        if let tailArr = copy["tail"] as? [Any], tailArr.count >= 2,
           let tx = asDouble(tailArr[0]), let ty = asDouble(tailArr[1]) {
            let use1000 = max(abs(tx), abs(ty)) > 1.0
            copy["tail"] = [
                shiftScalar(tx, delta01: dx01, delta1000: dx1000, use1000: use1000),
                shiftScalar(ty, delta01: dy01, delta1000: dy1000, use1000: use1000)
            ]
        } else if let tx = asDouble(copy["tail_x"]), let ty = asDouble(copy["tail_y"]) {
            let use1000 = max(abs(tx), abs(ty)) > 1.0
            copy["tail_x"] = shiftScalar(tx, delta01: dx01, delta1000: dx1000, use1000: use1000)
            copy["tail_y"] = shiftScalar(ty, delta01: dy01, delta1000: dy1000, use1000: use1000)
        }

        for svgKey in ["svg_path", "svgPath", "d"] {
            if let d = copy[svgKey] as? String, !d.isEmpty {
                copy[svgKey] = VisualOverlayParser.translateSvgPath(d, dx01: dx01, dy01: dy01)
            }
        }

        return copy
    }

    /// Scales all coordinate and size fields of a vector layer dictionary around `(pivotX01, pivotY01)`
    /// in normalized `0..1` space, clamping cleanly inside `0..1000` / `0..1`.
    static func scaleVectorDict(
        _ dict: [String: Any],
        factor: Double,
        pivotX01: Double,
        pivotY01: Double
    ) -> [String: Any] {
        var copy = dict
        let clampedFactor = clampDouble(factor.isFinite ? factor : 1.0, min: 0.15, max: 5.0)
        let pivotX1000 = pivotX01 * 1000.0
        let pivotY1000 = pivotY01 * 1000.0

        func scaleScalar(_ val: Double, pivot01: Double, pivot1000: Double, use1000: Bool) -> Double {
            if use1000 {
                return clampDouble(pivot1000 + (val - pivot1000) * clampedFactor, min: 0.0, max: 1000.0)
            }
            return clampDouble(pivot01 + (val - pivot01) * clampedFactor, min: 0.0, max: 1.0)
        }

        func scaleExtent(_ val: Double, use1000: Bool) -> Double {
            if use1000 {
                return clampDouble(val * clampedFactor, min: 5.0, max: 1000.0)
            }
            return clampDouble(val * clampedFactor, min: 0.005, max: 1.0)
        }

        if let rawPts = copy["points"] as? [Any] {
            let unitPts = parseNormalizedPoints(rawPts, imageSize: CGSize(width: 1000.0, height: 1000.0))
            if !unitPts.isEmpty {
                let scaled: [[Double]] = unitPts.map { (pt: CGPoint) -> [Double] in
                    [
                        clampDouble(pivotX1000 + (Double(pt.x) - pivotX1000) * clampedFactor, min: 0.0, max: 1000.0),
                        clampDouble(pivotY1000 + (Double(pt.y) - pivotY1000) * clampedFactor, min: 0.0, max: 1000.0)
                    ]
                }
                copy["points"] = scaled
            }
        }

        if let boxRaw = copy["box"], let rect = parseNormalizedBox(boxRaw, imageSize: CGSize(width: 1000.0, height: 1000.0)) {
            let nx1 = clampDouble(pivotX1000 + (Double(rect.minX) - pivotX1000) * clampedFactor, min: 0.0, max: 1000.0)
            let ny1 = clampDouble(pivotY1000 + (Double(rect.minY) - pivotY1000) * clampedFactor, min: 0.0, max: 1000.0)
            let nx2 = clampDouble(pivotX1000 + (Double(rect.maxX) - pivotX1000) * clampedFactor, min: 0.0, max: 1000.0)
            let ny2 = clampDouble(pivotY1000 + (Double(rect.maxY) - pivotY1000) * clampedFactor, min: 0.0, max: 1000.0)
            copy["box"] = [min(nx1, nx2), min(ny1, ny2), max(nx1, nx2), max(ny1, ny2)]
        }

        if let box2d = copy["box_2d"] as? [Any], box2d.count >= 4 {
            let vals = box2d.prefix(4).compactMap { asDouble($0) }
            if vals.count == 4 {
                let use1000 = (vals.map { abs($0) }.max() ?? 0.0) > 1.0
                let ny1 = scaleScalar(vals[0], pivot01: pivotY01, pivot1000: pivotY1000, use1000: use1000)
                let nx1 = scaleScalar(vals[1], pivot01: pivotX01, pivot1000: pivotX1000, use1000: use1000)
                let ny2 = scaleScalar(vals[2], pivot01: pivotY01, pivot1000: pivotY1000, use1000: use1000)
                let nx2 = scaleScalar(vals[3], pivot01: pivotX01, pivot1000: pivotX1000, use1000: use1000)
                copy["box_2d"] = [min(ny1, ny2), min(nx1, nx2), max(ny1, ny2), max(nx1, nx2)]
            }
        }

        if let x1 = asDouble(copy["x1"]), let y1 = asDouble(copy["y1"]) {
            let x2 = asDouble(copy["x2"])
            let y2 = asDouble(copy["y2"])
            let maxV = max(max(abs(x1), abs(y1)), max(abs(x2 ?? 0.0), abs(y2 ?? 0.0)))
            let use1000 = maxV > 1.0
            copy["x1"] = scaleScalar(x1, pivot01: pivotX01, pivot1000: pivotX1000, use1000: use1000)
            copy["y1"] = scaleScalar(y1, pivot01: pivotY01, pivot1000: pivotY1000, use1000: use1000)
            if let x2v = x2 { copy["x2"] = scaleScalar(x2v, pivot01: pivotX01, pivot1000: pivotX1000, use1000: use1000) }
            if let y2v = y2 { copy["y2"] = scaleScalar(y2v, pivot01: pivotY01, pivot1000: pivotY1000, use1000: use1000) }
        }

        if let cx = asDouble(copy["cx"]), let cy = asDouble(copy["cy"]) {
            let use1000 = max(abs(cx), abs(cy)) > 1.0
            copy["cx"] = scaleScalar(cx, pivot01: pivotX01, pivot1000: pivotX1000, use1000: use1000)
            copy["cy"] = scaleScalar(cy, pivot01: pivotY01, pivot1000: pivotY1000, use1000: use1000)
        }

        if let x = asDouble(copy["x"]), let y = asDouble(copy["y"]) {
            let use1000 = max(abs(x), abs(y)) > 1.0
            copy["x"] = scaleScalar(x, pivot01: pivotX01, pivot1000: pivotX1000, use1000: use1000)
            copy["y"] = scaleScalar(y, pivot01: pivotY01, pivot1000: pivotY1000, use1000: use1000)
        }

        for rKey in ["rx", "ry", "radius", "r", "inner_radius"] {
            if let rv = asDouble(copy[rKey]), rv > 0.0 {
                let use1000 = rv > 1.0
                let maxR = use1000 ? 500.0 : 0.5
                let minR = use1000 ? 5.0 : 0.005
                copy[rKey] = clampDouble(rv * clampedFactor, min: minR, max: maxR)
            }
        }

        for dimKey in ["width", "w", "height", "h"] {
            if let dv = asDouble(copy[dimKey]), dv > 0.0 {
                let use1000 = dv > 1.0
                copy[dimKey] = scaleExtent(dv, use1000: use1000)
            }
        }

        let inferred = inferVectorShapeType(copy)
        if inferred == "text", let fs = firstDouble(in: copy, keys: ["font_size", "text_size"]) {
            copy["font_size"] = clampDouble(fs * clampedFactor, min: 10.0, max: 64.0)
        }

        if let tailArr = copy["tail"] as? [Any], tailArr.count >= 2,
           let tx = asDouble(tailArr[0]), let ty = asDouble(tailArr[1]) {
            let use1000 = max(abs(tx), abs(ty)) > 1.0
            copy["tail"] = [
                scaleScalar(tx, pivot01: pivotX01, pivot1000: pivotX1000, use1000: use1000),
                scaleScalar(ty, pivot01: pivotY01, pivot1000: pivotY1000, use1000: use1000)
            ]
        } else if let tx = asDouble(copy["tail_x"]), let ty = asDouble(copy["tail_y"]) {
            let use1000 = max(abs(tx), abs(ty)) > 1.0
            copy["tail_x"] = scaleScalar(tx, pivot01: pivotX01, pivot1000: pivotX1000, use1000: use1000)
            copy["tail_y"] = scaleScalar(ty, pivot01: pivotY01, pivot1000: pivotY1000, use1000: use1000)
        }

        for svgKey in ["svg_path", "svgPath", "d"] {
            if let d = copy[svgKey] as? String, !d.isEmpty {
                copy[svgKey] = VisualOverlayParser.scaleSvgPath(
                    d,
                    factor: clampedFactor,
                    pivotX01: pivotX01,
                    pivotY01: pivotY01
                )
            }
        }

        return copy
    }

    /// Rigidly rotates a vector layer dictionary clockwise by `angleDeg` around `(pivotX01, pivotY01)` in normalized `0..1` space.
    /// Vertex/path layers rotate their points/SVG directly (leaving `rotation` untouched to prevent double-rotation);
    /// box/center layers orbit their center rigidly around the pivot and accumulate `rotation`.
    static func rotateVectorDict(
        _ dict: [String: Any],
        angleDeg: Double,
        pivotX01: Double,
        pivotY01: Double
    ) -> [String: Any] {
        guard angleDeg.isFinite, abs(angleDeg) >= 0.0001 else { return dict }
        let rad = angleDeg * Double.pi / 180.0
        let cosA = cos(rad)
        let sinA = sin(rad)
        let pivotX1000 = pivotX01 * 1000.0
        let pivotY1000 = pivotY01 * 1000.0

        func rotPair(_ x: Double, _ y: Double, px: Double, py: Double, maxVal: Double) -> (Double, Double) {
            let dx = x - px
            let dy = y - py
            return (
                clampDouble(px + dx * cosA - dy * sinA, min: 0.0, max: maxVal),
                clampDouble(py + dx * sinA + dy * cosA, min: 0.0, max: maxVal)
            )
        }

        func normDeg(_ deg: Double) -> Double {
            var v = deg.truncatingRemainder(dividingBy: 360.0)
            if abs(v) < 0.0001 { v = 0.0 }
            return v
        }

        let shapeType = inferVectorShapeType(dict)
        let isVertexPoly = (shapeType == "polygon" || shapeType == "poly" || shapeType == "triangle" || shapeType == "hexagon" || shapeType == "pentagon" || shapeType == "diamond" || shapeType == "star")
            && (dict["points"] as? [Any])?.isEmpty == false
        let isVertexOrPath = isVertexPoly || [
            "freehand", "stroke", "polyline", "sketch",
            "line", "segment", "underline", "arrow", "pointer", "vector",
            "bracket", "brace", "curly_brace", "square_bracket",
            "svg_path", "svg", "svgpath"
        ].contains(shapeType)

        if isVertexOrPath {
            var copy = dict
            if let rawPts = copy["points"] as? [Any] {
                let unitPts = parseNormalizedPoints(rawPts, imageSize: CGSize(width: 1000.0, height: 1000.0))
                if !unitPts.isEmpty {
                    let rotated: [[Double]] = unitPts.map { (pt: CGPoint) -> [Double] in
                        let (nx, ny) = rotPair(Double(pt.x), Double(pt.y), px: pivotX1000, py: pivotY1000, maxVal: 1000.0)
                        return [nx, ny]
                    }
                    copy["points"] = rotated
                }
            }
            if let x1 = asDouble(copy["x1"]), let y1 = asDouble(copy["y1"]),
               let x2 = asDouble(copy["x2"]), let y2 = asDouble(copy["y2"]) {
                let use1000 = max(max(abs(x1), abs(y1)), max(abs(x2), abs(y2))) > 1.0
                let px = use1000 ? pivotX1000 : pivotX01
                let py = use1000 ? pivotY1000 : pivotY01
                let maxV = use1000 ? 1000.0 : 1.0
                let (nx1, ny1) = rotPair(x1, y1, px: px, py: py, maxVal: maxV)
                let (nx2, ny2) = rotPair(x2, y2, px: px, py: py, maxVal: maxV)
                copy["x1"] = nx1
                copy["y1"] = ny1
                copy["x2"] = nx2
                copy["y2"] = ny2
            }
            for svgKey in ["svg_path", "svgPath", "d"] {
                if let d = copy[svgKey] as? String, !d.isEmpty {
                    copy[svgKey] = VisualOverlayParser.rotateSvgPath(
                        d,
                        angleDeg: angleDeg,
                        pivotX01: pivotX01,
                        pivotY01: pivotY01
                    )
                }
            }
            return copy
        }

        // Box / center-defined layer: orbit center around pivot and accumulate rotation
        let bbox = vectorLayerBoundingBox01(dict)
        let curCx = Double(bbox.midX)
        let curCy = Double(bbox.midY)
        let (newCx, newCy) = rotPair(curCx, curCy, px: pivotX01, py: pivotY01, maxVal: 1.0)
        var copy = translateVectorDict(dict, dx01: newCx - curCx, dy01: newCy - curCy)
        let oldRot = firstDouble(in: copy, keys: ["rotation", "angle", "rotate"]) ?? 0.0
        copy["rotation"] = normDeg(oldRot + angleDeg)
        return copy
    }

    private static func combinedVectorCenter01(of layers: [[String: Any]], indices: [Int]) -> (cx: Double, cy: Double) {
        var minX = 1.0
        var minY = 1.0
        var maxX = 0.0
        var maxY = 0.0
        var found = false
        for idx in indices where idx >= 0 && idx < layers.count {
            let b = vectorLayerBoundingBox01(layers[idx])
            minX = min(minX, Double(b.minX))
            minY = min(minY, Double(b.minY))
            maxX = max(maxX, Double(b.maxX))
            maxY = max(maxY, Double(b.maxY))
            found = true
        }
        guard found else { return (0.5, 0.5) }
        return ((minX + maxX) * 0.5, (minY + maxY) * 0.5)
    }

    /// Parses a `patches_json` payload (JSON array, `{"patches":[...]}`, `{"replace_all":[...]}`, or single patch dict).
    static func parsePatchesJson(_ raw: String) -> [[String: Any]] {
        let cleaned = stripCodeFences(raw).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleaned.isEmpty else { return [] }

        func extract(from parsed: Any) -> [[String: Any]] {
            if let arr = parsed as? [Any] {
                return arr.compactMap { $0 as? [String: Any] }
            }
            if let dict = parsed as? [String: Any] {
                if let replaceArr = dict["replace_all"] as? [Any], !replaceArr.isEmpty {
                    let patch: [String: Any] = ["action": "replace_all", "shapes": replaceArr]
                    return [patch]
                }
                if let patchesArr = dict["patches"] as? [Any] {
                    return patchesArr.compactMap { $0 as? [String: Any] }
                }
                if let opsArr = dict["operations"] as? [Any] {
                    return opsArr.compactMap { $0 as? [String: Any] }
                }
                if dict["action"] != nil || dict["op"] != nil || dict["operation"] != nil {
                    return [dict]
                }
            }
            return []
        }

        if let data = cleaned.data(using: .utf8),
           let parsed = try? JSONSerialization.jsonObject(with: data) {
            let res = extract(from: parsed)
            if !res.isEmpty { return res }
        }
        if let arrStr = extractJsonArray(from: cleaned),
           let data = arrStr.data(using: .utf8),
           let parsed = try? JSONSerialization.jsonObject(with: data) {
            let res = extract(from: parsed)
            if !res.isEmpty { return res }
        }
        if let first = cleaned.firstIndex(of: "{"),
           let last = cleaned.lastIndex(of: "}"),
           first <= last {
            let slice = String(cleaned[first...last])
            if let data = slice.data(using: .utf8),
               let parsed = try? JSONSerialization.jsonObject(with: data) {
                return extract(from: parsed)
            }
        }
        return []
    }

    /// Multi-target matcher for floating canvas vector layers supporting `"all"`/`"*"`, explicit `shape_ids`,
    /// semantic `group`, exact `id`, prefix (`q_`), token (`_q_`), suffix (`_q`), and substring matching.
    static func findMatchingVectorIndices(
        in layers: [[String: Any]],
        shapeId: String = "",
        shapeIds: [String] = [],
        group: String = ""
    ) -> [Int] {
        guard !layers.isEmpty else { return [] }

        let cleanId = shapeId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let cleanGroup = VisualOverlayParser.normalizeGroupName(group)

        if cleanId == "all" || cleanId == "*" || cleanGroup == "all" || group.trimmingCharacters(in: .whitespacesAndNewlines) == "*" {
            return Array(layers.indices)
        }

        func layerId(_ idx: Int) -> String {
            firstString(in: layers[idx], keys: ["id", "shape_id"]).lowercased()
        }
        func layerGroup(_ idx: Int) -> String {
            VisualOverlayParser.normalizeGroupName(firstString(in: layers[idx], keys: ["group", "group_id", "groupId", "object_group"]))
        }

        func matchSingleQuery(_ rawQ: String, preferGroup: Bool) -> [Int] {
            let q = rawQ.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let qNorm = VisualOverlayParser.normalizeGroupName(q)
            guard !q.isEmpty else { return [] }
            if q == "all" || q == "*" { return Array(layers.indices) }
            if q == "last" { return [layers.count - 1] }

            if !preferGroup {
                let exactId = layers.indices.filter { layerId($0) == q }
                if !exactId.isEmpty { return exactId }
            }

            let exactGrp = layers.indices.filter { idx in
                let g = layerGroup(idx)
                return !g.isEmpty && (g == q || (!qNorm.isEmpty && g == qNorm))
            }
            if !exactGrp.isEmpty { return exactGrp }

            if preferGroup {
                let exactId = layers.indices.filter { layerId($0) == q || (!qNorm.isEmpty && layerId($0) == qNorm) }
                if !exactId.isEmpty { return exactId }
            }

            let tok = qNorm.isEmpty ? q : qNorm
            let semantic = layers.indices.filter { idx in
                let idL = layerId(idx)
                let gL = layerGroup(idx)
                return idL.hasPrefix("\(tok)_")
                    || idL.contains("_\(tok)_")
                    || idL.hasSuffix("_\(tok)")
                    || gL.hasPrefix("\(tok)_")
                    || gL.contains("_\(tok)_")
                    || gL.hasSuffix("_\(tok)")
            }
            if !semantic.isEmpty { return semantic }

            return layers.indices.filter { idx in
                let idL = layerId(idx)
                let gL = layerGroup(idx)
                let lblL = firstString(in: layers[idx], keys: ["label"]).lowercased()
                let titleL = firstString(in: layers[idx], keys: ["title"]).lowercased()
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
            return [layers.count - 1]
        }

        return matchSingleQuery(cleanId, preferGroup: false)
    }

    /// Surgically applies `move`, `scale`, `rotate`, `restyle`, `delete`, `add`, or `replace_all` patches to non-destructive vector layers.
    static func applyVectorPatches(
        to layers: [[String: Any]],
        patches: [[String: Any]],
        defaultBrush: DrawBrush = .marker
    ) -> (layers: [[String: Any]], modifiedCount: Int) {
        var current = layers
        var modified = 0

        func resolveIndices(for patch: [String: Any]) -> [Int] {
            let targetId = firstString(in: patch, keys: ["shape_id", "id", "target_id"])
            let targetGroup = firstString(in: patch, keys: ["group", "group_id", "groupId"])
            let targetIds = VisualOverlayParser.extractShapeIds(from: patch)
            return findMatchingVectorIndices(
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
                var replacementRaw: [[String: Any]] = []
                if let rawShapes = patch["shapes"] as? [Any] {
                    replacementRaw = rawShapes.compactMap { $0 as? [String: Any] }
                } else if let rawStr = patch["shapes_json"] as? String {
                    replacementRaw = parseOperationsJson(rawStr)
                }
                let expanded = expandVectorDrawOperations(replacementRaw, existingIds: [], defaultBrush: defaultBrush)
                if !expanded.isEmpty {
                    current = expanded
                    modified += expanded.count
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
                    for idx in indices {
                        current[idx] = translateVectorDict(current[idx], dx01: dxVal / sc, dy01: dyVal / sc)
                        modified += 1
                    }
                } else if xRaw != nil || yRaw != nil {
                    if indices.count > 1 {
                        let groupCenter = combinedVectorCenter01(of: current, indices: indices)
                        let targetX: Double = xRaw.map { clampDouble(abs($0) > 1.0 ? ($0 / 1000.0) : $0, min: 0.0, max: 1.0) } ?? groupCenter.cx
                        let targetY: Double = yRaw.map { clampDouble(abs($0) > 1.0 ? ($0 / 1000.0) : $0, min: 0.0, max: 1.0) } ?? groupCenter.cy
                        let dx01 = targetX - groupCenter.cx
                        let dy01 = targetY - groupCenter.cy
                        for idx in indices {
                            current[idx] = translateVectorDict(current[idx], dx01: dx01, dy01: dy01)
                            modified += 1
                        }
                    } else {
                        for idx in indices {
                            let bbox = vectorLayerBoundingBox01(current[idx])
                            let curX = Double(bbox.midX)
                            let curY = Double(bbox.midY)
                            let targetX: Double = xRaw.map { clampDouble(abs($0) > 1.0 ? ($0 / 1000.0) : $0, min: 0.0, max: 1.0) } ?? curX
                            let targetY: Double = yRaw.map { clampDouble(abs($0) > 1.0 ? ($0 / 1000.0) : $0, min: 0.0, max: 1.0) } ?? curY
                            current[idx] = translateVectorDict(current[idx], dx01: targetX - curX, dy01: targetY - curY)
                            modified += 1
                        }
                    }
                }

            case "scale", "resize":
                let indices = resolveIndices(for: patch)
                guard !indices.isEmpty else { continue }
                guard let rawFactor = firstDouble(in: patch, keys: ["scale_factor", "scale", "factor", "scaleFactor"]),
                      rawFactor.isFinite, rawFactor > 0.0 else { continue }
                let clampedFactor = clampDouble(rawFactor, min: 0.15, max: 5.0)
                let groupPivot = combinedVectorCenter01(of: current, indices: indices)
                for idx in indices {
                    let pivotX: Double
                    let pivotY: Double
                    if indices.count > 1 {
                        pivotX = groupPivot.cx
                        pivotY = groupPivot.cy
                    } else {
                        let b = vectorLayerBoundingBox01(current[idx])
                        pivotX = Double(b.midX)
                        pivotY = Double(b.midY)
                    }
                    current[idx] = scaleVectorDict(current[idx], factor: clampedFactor, pivotX01: pivotX, pivotY01: pivotY)
                    modified += 1
                }

            case "rotate", "tilt", "turn":
                let indices = resolveIndices(for: patch)
                guard !indices.isEmpty else { continue }
                let relAngle = firstDouble(in: patch, keys: ["angle_deg", "angleDeg", "delta_deg", "degrees", "angle"])
                let absRotation = firstDouble(in: patch, keys: ["rotation"])
                guard relAngle != nil || absRotation != nil else { continue }
                let groupPivot = combinedVectorCenter01(of: current, indices: indices)
                for idx in indices {
                    let pivotX: Double
                    let pivotY: Double
                    if indices.count > 1 {
                        pivotX = groupPivot.cx
                        pivotY = groupPivot.cy
                    } else {
                        let b = vectorLayerBoundingBox01(current[idx])
                        pivotX = Double(b.midX)
                        pivotY = Double(b.midY)
                    }
                    let deltaDeg: Double
                    if let rel = relAngle {
                        deltaDeg = rel
                    } else if let targetRot = absRotation {
                        let curRot = firstDouble(in: current[idx], keys: ["rotation", "angle", "rotate"]) ?? 0.0
                        deltaDeg = targetRot - curRot
                    } else {
                        continue
                    }
                    current[idx] = rotateVectorDict(current[idx], angleDeg: deltaDeg, pivotX01: pivotX, pivotY01: pivotY)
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
                let fillVal = firstBool(in: patch, keys: ["fill", "filled"])
                let textStr = firstString(in: patch, keys: ["text", "content"])
                let labelStr = firstString(in: patch, keys: ["label"])
                let shadowVal = firstBool(in: patch, keys: ["shadow"])
                let arrowHeadStr = firstString(in: patch, keys: ["arrow_head", "arrowhead"])

                for idx in indices {
                    var copy = current[idx]
                    if !colorStr.isEmpty { copy["color"] = colorStr }
                    if !brushStr.isEmpty { copy["brush"] = DrawBrush.fromWire(brushStr).rawValue }
                    if let sw = strokeW { copy["stroke_width"] = clampDouble(sw, min: 1.0, max: 36.0) }
                    if let op = opacityVal { copy["opacity"] = clampDouble(op, min: 0.05, max: 1.0) }
                    if let rot = rotVal { copy["rotation"] = rot }
                    if let fl = fillVal { copy["fill"] = fl }
                    if !textStr.isEmpty { copy["text"] = textStr }
                    if !labelStr.isEmpty { copy["label"] = labelStr }
                    if let sh = shadowVal { copy["shadow"] = sh }
                    if !arrowHeadStr.isEmpty { copy["arrow_head"] = arrowHeadStr }
                    current[idx] = copy
                    modified += 1
                }

            case "delete", "remove", "erase":
                let indices = Set(resolveIndices(for: patch))
                guard !indices.isEmpty else { continue }
                let before = current.count
                current = current.enumerated().compactMap { (pair: (offset: Int, element: [String: Any])) -> [String: Any]? in
                    indices.contains(pair.offset) ? nil : pair.element
                }
                modified += (before - current.count)

            case "add", "append", "insert":
                var toAddRaw: [[String: Any]] = []
                if let arr = patch["shapes"] as? [Any] {
                    toAddRaw = arr.compactMap { $0 as? [String: Any] }
                } else if let obj = patch["shape"] as? [String: Any] {
                    toAddRaw = [obj]
                } else if let rawStr = patch["shapes_json"] as? String, !rawStr.isEmpty {
                    toAddRaw = parseOperationsJson(rawStr)
                } else if patch["shape"] != nil || patch["type"] != nil || patch["points"] != nil || patch["svg_path"] != nil {
                    var cleaned = patch
                    cleaned["op"] = "draw"
                    toAddRaw = [cleaned]
                }
                let existingIds = Set(current.map { firstString(in: $0, keys: ["id", "shape_id"]) }.filter { !$0.isEmpty })
                let expanded = expandVectorDrawOperations(toAddRaw, existingIds: existingIds, defaultBrush: defaultBrush)
                for item in expanded {
                    if current.count >= maxShapes { break }
                    current.append(item)
                    modified += 1
                }

            default:
                break
            }
        }
        return (current, modified)
    }

    private static func inferVectorShapeType(_ dict: [String: Any]) -> String {
        let rawShape = firstString(in: dict, keys: ["shape", "type", "kind", "op"])
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
        if rawShape == "draw" || rawShape == "annotate" || rawShape == "markup" || rawShape.isEmpty {
            if !firstString(in: dict, keys: ["svg_path", "svgPath", "d"]).isEmpty {
                return "svg_path"
            } else if dict["points"] != nil {
                return "freehand"
            } else if !firstString(in: dict, keys: ["icon", "badge_icon"]).isEmpty {
                return "badge_icon"
            } else if dict["tail"] != nil || dict["tail_x"] != nil {
                return "callout"
            } else if !firstString(in: dict, keys: ["box_style", "boxStyle"]).isEmpty {
                return "textbox"
            } else if !firstString(in: dict, keys: ["text"]).isEmpty && dict["x2"] == nil && dict["box"] == nil {
                return "text"
            } else {
                return "rect"
            }
        }
        return rawShape
    }

    private static func eraseToOriginalPixels(
        _ dict: [String: Any],
        in cgCtx: CGContext,
        imageSize: CGSize,
        originalImage: UIImage
    ) {
        guard let rawPts = dict["points"] as? [Any] else { return }
        let pts = parseNormalizedPoints(rawPts, imageSize: imageSize)
        guard pts.count >= 2 else { return }
        let dimScale = Double(max(imageSize.width, imageSize.height)) / 700.0
        let rawStroke = firstDouble(in: dict, keys: ["stroke_width", "strokeWidth", "thickness"]) ?? DrawBrush.eraser.defaultStrokeWidth
        let width = CGFloat(max(8.0, rawStroke * max(0.85, min(2.4, dimScale))))
        let smoothPath = buildSmoothPath(points: pts, closed: false)
        let strokedCG = smoothPath.cgPath.copy(
            strokingWithWidth: width,
            lineCap: .round,
            lineJoin: .round,
            miterLimit: 4.0
        )
        cgCtx.saveGState()
        cgCtx.addPath(strokedCG)
        cgCtx.clip()
        originalImage.draw(in: CGRect(origin: .zero, size: imageSize))
        cgCtx.restoreGState()
    }

    // MARK: - Window Bounds & Preset Geometry Helpers

    static func clampWindowBounds(
        _ bounds: ImageCanvasBounds,
        workspaceWidth: Double,
        workspaceHeight: Double,
        margin: Double = 8.0
    ) -> ImageCanvasBounds {
        let safeWsW = max(240.0, workspaceWidth)
        let safeWsH = max(240.0, workspaceHeight)
        let safeMargin = max(0.0, min(margin, min(safeWsW, safeWsH) * 0.15))

        let maxW = max(180.0, safeWsW - safeMargin * 2.0)
        let maxH = max(180.0, safeWsH - safeMargin * 2.0)
        let minW = min(ImageCanvasBounds.minWidth, maxW)
        let minH = min(ImageCanvasBounds.minHeight, maxH)

        let clampedW = max(minW, min(maxW, bounds.width))
        let clampedH = max(minH, min(maxH, bounds.height))

        let maxX = max(safeMargin, safeWsW - safeMargin - clampedW)
        let maxY = max(safeMargin, safeWsH - safeMargin - clampedH)
        let clampedX = max(safeMargin, min(maxX, bounds.x))
        let clampedY = max(safeMargin, min(maxY, bounds.y))

        return ImageCanvasBounds(x: clampedX, y: clampedY, width: clampedW, height: clampedH)
    }

    static func sizeForPreset(
        _ rawSize: String,
        workspaceWidth: Double,
        workspaceHeight: Double
    ) -> (width: Double, height: Double)? {
        let key = rawSize
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
        let wsW = max(320.0, workspaceWidth)
        let wsH = max(320.0, workspaceHeight)

        switch key {
        case "small", "compact", "mini", "tiny":
            return (min(260.0, wsW * 0.72), min(280.0, wsH * 0.44))
        case "medium", "normal", "default", "standard":
            return (min(360.0, wsW * 0.84), min(390.0, wsH * 0.56))
        case "large", "big", "expanded", "max", "maximize":
            return (min(560.0, wsW * 0.92), min(580.0, wsH * 0.76))
        case "wide", "landscape":
            return (min(580.0, wsW * 0.92), min(330.0, wsH * 0.50))
        case "tall", "portrait":
            return (min(340.0, wsW * 0.80), min(580.0, wsH * 0.76))
        default:
            return nil
        }
    }

    static func boundsForPreset(
        position: String,
        width: Double,
        height: Double,
        workspaceWidth: Double,
        workspaceHeight: Double,
        margin: Double = 14.0
    ) -> ImageCanvasBounds {
        let safeWsW = max(240.0, workspaceWidth)
        let safeWsH = max(240.0, workspaceHeight)
        let clampedDim = clampWindowBounds(
            ImageCanvasBounds(x: margin, y: margin, width: width, height: height),
            workspaceWidth: safeWsW,
            workspaceHeight: safeWsH,
            margin: margin
        )
        let w = clampedDim.width
        let h = clampedDim.height

        let key = position
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")

        let topY = min(safeWsH - margin - h, max(margin, 64.0))
        let bottomY = max(margin, safeWsH - margin - h - 74.0)
        let centerY = max(margin, (safeWsH - h) * 0.5)
        let leftX = margin
        let rightX = max(margin, safeWsW - margin - w)
        let centerX = max(margin, (safeWsW - w) * 0.5)

        let rawBounds: ImageCanvasBounds
        switch key {
        case "top_left", "upper_left":
            rawBounds = ImageCanvasBounds(x: leftX, y: topY, width: w, height: h)
        case "top_center", "top":
            rawBounds = ImageCanvasBounds(x: centerX, y: topY, width: w, height: h)
        case "bottom_left", "lower_left":
            rawBounds = ImageCanvasBounds(x: leftX, y: bottomY, width: w, height: h)
        case "bottom_right", "lower_right":
            rawBounds = ImageCanvasBounds(x: rightX, y: bottomY, width: w, height: h)
        case "bottom_center", "bottom":
            rawBounds = ImageCanvasBounds(x: centerX, y: bottomY, width: w, height: h)
        case "center", "middle":
            rawBounds = ImageCanvasBounds(x: centerX, y: centerY, width: w, height: h)
        case "left":
            rawBounds = ImageCanvasBounds(x: leftX, y: centerY, width: w, height: h)
        case "right":
            rawBounds = ImageCanvasBounds(x: rightX, y: centerY, width: w, height: h)
        default: // "top_right", "upper_right", ""
            rawBounds = ImageCanvasBounds(x: rightX, y: topY, width: w, height: h)
        }
        return clampWindowBounds(rawBounds, workspaceWidth: safeWsW, workspaceHeight: safeWsH, margin: margin)
    }

    // MARK: - JSON Parsing & Partial Recovery

    /// Strips optional markdown fences and extracts the outermost JSON array substring if present.
    static func extractJsonArray(from raw: String) -> String? {
        let stripped = stripCodeFences(raw).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !stripped.isEmpty else { return nil }

        if stripped.hasPrefix("[") && stripped.hasSuffix("]") {
            return stripped
        }
        if let first = stripped.firstIndex(of: "["),
           let last = stripped.lastIndex(of: "]"),
           first <= last {
            return String(stripped[first...last])
        }
        return nil
    }

    /// Parses an `operations_json` string (raw array, wrapped `{"operations":[...]}`, single op object,
    /// markdown-fenced output, or partially truncated JSON array) into a normalized array of operation dicts.
    static func parseOperationsJson(_ raw: String) -> [[String: Any]] {
        let stripped = stripCodeFences(raw).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !stripped.isEmpty else { return [] }

        if let data = stripped.data(using: .utf8),
           let parsed = try? JSONSerialization.jsonObject(with: data) {
            let extracted = extractOperationsFromJsonObject(parsed)
            if !extracted.isEmpty {
                return Array(extracted.prefix(maxOperationsPerCall))
            }
        }

        if let arraySlice = extractJsonArray(from: stripped),
           let data = arraySlice.data(using: .utf8),
           let parsed = try? JSONSerialization.jsonObject(with: data) {
            let extracted = extractOperationsFromJsonObject(parsed)
            if !extracted.isEmpty {
                return Array(extracted.prefix(maxOperationsPerCall))
            }
        }

        if let firstBrace = stripped.firstIndex(of: "{"),
           let lastBrace = stripped.lastIndex(of: "}"),
           firstBrace <= lastBrace {
            let objSlice = String(stripped[firstBrace...lastBrace])
            if let data = objSlice.data(using: .utf8),
               let parsed = try? JSONSerialization.jsonObject(with: data) {
                let extracted = extractOperationsFromJsonObject(parsed)
                if !extracted.isEmpty {
                    return Array(extracted.prefix(maxOperationsPerCall))
                }
            }
        }

        let recovered = recoverBalancedOperationObjects(from: stripped)
        return Array(recovered.prefix(maxOperationsPerCall))
    }

    static func parseOperationsArg(_ value: Any?) -> [[String: Any]] {
        guard let value else { return [] }
        if let str = value as? String {
            return parseOperationsJson(str)
        }
        if let dictArr = value as? [[String: Any]] {
            return Array(dictArr.prefix(maxOperationsPerCall))
        }
        return Array(extractOperationsFromJsonObject(value).prefix(maxOperationsPerCall))
    }

    private static func extractOperationsFromJsonObject(_ json: Any) -> [[String: Any]] {
        if let array = json as? [Any] {
            return normalizeOperationArray(array, wrapAsDrawIfUntyped: false)
        }
        if let dict = json as? [String: Any] {
            if let ops = dict["operations"] as? [Any] {
                return normalizeOperationArray(ops, wrapAsDrawIfUntyped: false)
            }
            if let ops = dict["ops"] as? [Any] {
                return normalizeOperationArray(ops, wrapAsDrawIfUntyped: false)
            }
            if let edits = dict["edits"] as? [Any] {
                return normalizeOperationArray(edits, wrapAsDrawIfUntyped: false)
            }
            if let shapes = dict["shapes"] as? [Any] {
                return normalizeOperationArray(shapes, wrapAsDrawIfUntyped: true)
            }
            return normalizeOperationArray([dict], wrapAsDrawIfUntyped: false)
        }
        return []
    }

    private static func normalizeOperationArray(_ rawArray: [Any], wrapAsDrawIfUntyped: Bool) -> [[String: Any]] {
        var result: [[String: Any]] = []
        result.reserveCapacity(min(rawArray.count, maxOperationsPerCall))
        for item in rawArray {
            guard var dict = item as? [String: Any] else { continue }
            let existingOp = firstString(in: dict, keys: ["op", "operation", "action", "filter"])
            if existingOp.isEmpty && wrapAsDrawIfUntyped {
                dict["op"] = "draw"
            }
            result.append(dict)
            if result.count >= maxOperationsPerCall {
                break
            }
        }
        return result
    }

    private static func recoverBalancedOperationObjects(from raw: String) -> [[String: Any]] {
        func scan(in slice: Substring) -> [[String: Any]] {
            var objects: [[String: Any]] = []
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
                                let candidate = String(slice[start...idx])
                                if let data = candidate.data(using: .utf8),
                                   let dict = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                                    objects.append(dict)
                                }
                                objStart = nil
                                if objects.count >= maxOperationsPerCall {
                                    break
                                }
                            }
                        }
                    }
                }
                idx = slice.index(after: idx)
            }
            return objects
        }

        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return [] }

        let direct = scan(in: trimmed[...])
        if !direct.isEmpty {
            return direct
        }
        if let bracketIdx = trimmed.firstIndex(of: "[") {
            let afterBracket = trimmed.index(after: bracketIdx)
            if afterBracket < trimmed.endIndex {
                return scan(in: trimmed[afterBracket...])
            }
        }
        return []
    }

    static func stripCodeFences(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix("```") else { return trimmed }
        var lines = trimmed.components(separatedBy: .newlines)
        if !lines.isEmpty, lines[0].trimmingCharacters(in: .whitespaces).hasPrefix("```") {
            lines.removeFirst()
        }
        if let last = lines.last, last.trimmingCharacters(in: .whitespaces).hasPrefix("```") {
            lines.removeLast()
        }
        return lines.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
    }

    // MARK: - Main Operation Pipeline

    static func applyOperations(_ operations: [[String: Any]], to sourceImage: UIImage) -> ImageCanvasApplyResult {
        var working = normalizeWorkingImage(sourceImage, maxDim: maxWorkingDimension)
        var applied: [String] = []
        var skipped: [String] = []

        for rawOp in operations.prefix(maxOperationsPerCall) {
            let opName = resolvedOpName(for: rawOp)
            if opName.isEmpty {
                skipped.append("unknown")
                continue
            }

            if let updated = applySingleOperation(opName: opName, params: rawOp, to: working) {
                working = updated
                applied.append(opName)
            } else {
                skipped.append(opName)
            }
        }

        return ImageCanvasApplyResult(image: working, applied: applied, skipped: skipped)
    }

    private static let directDrawShapeNames: Set<String> = [
        "freehand", "stroke", "polyline", "line", "arrow",
        "rect", "rectangle", "rounded_rect", "roundedrect",
        "circle", "ellipse", "oval", "text", "label", "textbox", "text_box", "sticky", "note",
        "svg_path", "svg", "svgpath",
        "callout", "speech_bubble", "thought_bubble", "bubble",
        "polygon", "poly", "triangle", "hexagon", "pentagon", "diamond", "star",
        "bracket", "brace", "curly_brace", "square_bracket",
        "badge_icon", "stamp", "icon", "pin_badge", "step_badge"
    ]

    private static func resolvedOpName(for dict: [String: Any]) -> String {
        let raw = firstString(in: dict, keys: ["op", "operation", "action", "filter", "type", "shape"])
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
        if directDrawShapeNames.contains(raw) {
            return "draw"
        }
        return raw
    }

    private static func applySingleOperation(
        opName: String,
        params: [String: Any],
        to image: UIImage
    ) -> UIImage? {
        switch opName {
        // MARK: Geometry
        case "crop":
            return opCrop(image: image, params: params)
        case "rotate":
            return opRotate(image: image, params: params)
        case "flip", "mirror":
            return opFlip(image: image, params: params)
        case "resize", "scale":
            return opResize(image: image, params: params)
        case "border", "frame":
            return opBorder(image: image, params: params)

        // MARK: Color & Tone
        case "brightness":
            return opBrightness(image: image, params: params)
        case "contrast":
            return opContrast(image: image, params: params)
        case "saturation", "saturate":
            return opSaturation(image: image, params: params)
        case "warmth", "temperature", "tint":
            return opWarmth(image: image, params: params)
        case "sharpness", "sharpen":
            return opSharpness(image: image, params: params)
        case "auto_enhance", "enhance", "autoenhance":
            return opAutoEnhance(image: image)

        // MARK: Filters
        case "grayscale", "greyscale", "mono", "bw", "black_and_white":
            return applySimpleCIFilter(image: image, filterName: "CIPhotoEffectMono", parameters: [:])
        case "sepia":
            let intensity = clampDouble(firstDouble(in: params, keys: ["intensity", "value", "amount"]) ?? 0.85, min: 0.0, max: 1.0)
            return applySimpleCIFilter(image: image, filterName: "CISepiaTone", parameters: [kCIInputIntensityKey: intensity])
        case "invert", "negative":
            return opInvert(image: image)
        case "blur", "gaussian_blur":
            let radius = clampDouble(firstDouble(in: params, keys: ["radius", "value", "amount", "strength"]) ?? 8.0, min: 0.5, max: 60.0)
            return opGaussianBlur(image: image, radius: radius)
        case "pixelate", "mosaic":
            let minDim = Double(min(image.size.width, image.size.height))
            let defaultScale = max(8.0, min(48.0, minDim / 36.0))
            let scale = clampDouble(firstDouble(in: params, keys: ["scale", "size", "block_size", "value", "amount"]) ?? defaultScale, min: 2.0, max: 100.0)
            return opPixelate(image: image, scale: scale)
        case "posterize":
            let levels = clampDouble(firstDouble(in: params, keys: ["levels", "value", "amount"]) ?? 6.0, min: 2.0, max: 30.0)
            return applySimpleCIFilter(image: image, filterName: "CIColorPosterize", parameters: ["inputLevels": levels])
        case "vignette":
            let intensity = clampDouble(firstDouble(in: params, keys: ["intensity", "value", "amount", "strength"]) ?? 1.2, min: 0.0, max: 3.0)
            let radius = clampDouble(firstDouble(in: params, keys: ["radius"]) ?? 1.5, min: 0.2, max: 5.0)
            return applySimpleCIFilter(
                image: image,
                filterName: "CIVignette",
                parameters: [kCIInputIntensityKey: intensity, kCIInputRadiusKey: radius]
            )
        case "sketch", "edge_detect", "edges", "outline_edges":
            let intensity = clampDouble(firstDouble(in: params, keys: ["intensity", "value", "amount", "strength"]) ?? 3.5, min: 0.5, max: 20.0)
            return opEdgeDetect(image: image, intensity: intensity)

        // MARK: Privacy & Focus Regions
        case "blur_region":
            return opBlurRegion(image: image, params: params)
        case "pixelate_region", "mosaic_region":
            return opPixelateRegion(image: image, params: params)
        case "redact_region", "censor_region", "blackout_region":
            return opRedactRegion(image: image, params: params)
        case "spotlight_region", "focus_region", "highlight_region":
            return opSpotlightRegion(image: image, params: params)

        // MARK: Caption & Drawing
        case "caption", "banner":
            return opCaption(image: image, params: params)
        case "draw", "annotate", "markup":
            return opDraw(image: image, params: params)

        default:
            return nil
        }
    }

    // MARK: - Geometry Implementations

    private static func opCrop(image: UIImage, params: [String: Any]) -> UIImage? {
        let size = image.size
        guard size.width >= 2.0, size.height >= 2.0 else { return nil }

        let cropRect: CGRect
        if let parsedBox = parseBoxFromParams(params, imageSize: size) {
            cropRect = parsedBox
        } else {
            let aspectRaw = firstString(in: params, keys: ["aspect", "aspect_ratio", "ratio"])
            guard let targetAspect = parseAspectRatio(aspectRaw) else {
                return nil
            }
            let currentAspect = Double(size.width / size.height)
            let w: Double
            let h: Double
            if currentAspect > targetAspect {
                h = Double(size.height)
                w = h * targetAspect
            } else {
                w = Double(size.width)
                h = w / targetAspect
            }
            let originX = (Double(size.width) - w) * 0.5
            let originY = (Double(size.height) - h) * 0.5
            cropRect = CGRect(
                x: CGFloat(originX),
                y: CGFloat(originY),
                width: CGFloat(max(8.0, w)),
                height: CGFloat(max(8.0, h))
            )
        }

        let bounded = cropRect.intersection(CGRect(origin: .zero, size: size)).integral
        guard bounded.width >= 8.0, bounded.height >= 8.0 else { return nil }

        if let cg = image.cgImage, let croppedCg = cg.cropping(to: bounded) {
            return UIImage(cgImage: croppedCg, scale: 1.0, orientation: .up)
        }

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = false
        let renderer = UIGraphicsImageRenderer(size: bounded.size, format: format)
        return renderer.image { _ in
            image.draw(at: CGPoint(x: -bounded.origin.x, y: -bounded.origin.y))
        }
    }

    private static func parseAspectRatio(_ raw: String) -> Double? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !trimmed.isEmpty else { return nil }
        switch trimmed {
        case "square", "1:1": return 1.0
        case "16:9", "widescreen": return 16.0 / 9.0
        case "4:3": return 4.0 / 3.0
        case "9:16", "vertical", "story": return 9.0 / 16.0
        case "3:2": return 3.0 / 2.0
        case "2:3": return 2.0 / 3.0
        case "4:5": return 4.0 / 5.0
        default:
            let parts = trimmed.replacingOccurrences(of: "/", with: ":").split(separator: ":")
            if parts.count == 2,
               let a = Double(parts[0].trimmingCharacters(in: .whitespaces)),
               let b = Double(parts[1].trimmingCharacters(in: .whitespaces)),
               a > 0.0, b > 0.0 {
                return a / b
            }
            if let numeric = Double(trimmed), numeric > 0.1, numeric < 10.0 {
                return numeric
            }
            return nil
        }
    }

    private static func opRotate(image: UIImage, params: [String: Any]) -> UIImage? {
        let degRaw = firstDouble(in: params, keys: ["degrees", "angle", "deg", "value"]) ?? 90.0
        let normalizedDeg = degRaw.truncatingRemainder(dividingBy: 360.0)
        let radians = CGFloat(normalizedDeg * Double.pi / 180.0)

        let origW = image.size.width
        let origH = image.size.height
        let absCos = abs(cos(radians))
        let absSin = abs(sin(radians))
        let newW = max(1.0, (origW * absCos + origH * absSin).rounded())
        let newH = max(1.0, (origW * absSin + origH * absCos).rounded())
        let newSize = CGSize(width: newW, height: newH)

        let bgColorStr = firstString(in: params, keys: ["background", "bg_color", "fill_color"])
        let bgColor: UIColor? = bgColorStr.isEmpty ? nil : parseColor(bgColorStr, fallback: .black)

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = false
        let renderer = UIGraphicsImageRenderer(size: newSize, format: format)
        let rotated = renderer.image { ctx in
            let cgCtx = ctx.cgContext
            if let bg = bgColor {
                cgCtx.setFillColor(bg.cgColor)
                cgCtx.fill(CGRect(origin: .zero, size: newSize))
            }
            cgCtx.translateBy(x: newSize.width * 0.5, y: newSize.height * 0.5)
            cgCtx.rotate(by: radians)
            image.draw(in: CGRect(x: -origW * 0.5, y: -origH * 0.5, width: origW, height: origH))
        }
        return normalizeWorkingImage(rotated, maxDim: maxWorkingDimension)
    }

    private static func opFlip(image: UIImage, params: [String: Any]) -> UIImage? {
        let dirRaw = firstString(in: params, keys: ["direction", "axis", "mode", "orientation"]).lowercased()
        let vertical = (dirRaw == "vertical" || dirRaw == "v" || dirRaw == "y" || dirRaw == "up_down")
        let size = image.size

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = false
        let renderer = UIGraphicsImageRenderer(size: size, format: format)
        return renderer.image { ctx in
            let cgCtx = ctx.cgContext
            if vertical {
                cgCtx.translateBy(x: 0.0, y: size.height)
                cgCtx.scaleBy(x: 1.0, y: -1.0)
            } else {
                cgCtx.translateBy(x: size.width, y: 0.0)
                cgCtx.scaleBy(x: -1.0, y: 1.0)
            }
            image.draw(in: CGRect(origin: .zero, size: size))
        }
    }

    private static func opResize(image: UIImage, params: [String: Any]) -> UIImage? {
        let origW = Double(image.size.width)
        let origH = Double(image.size.height)
        guard origW >= 1.0, origH >= 1.0 else { return nil }

        let targetW: Double
        let targetH: Double
        if let scale = firstDouble(in: params, keys: ["scale", "factor"]), scale > 0.05 {
            let clampedScale = clampDouble(scale, min: 0.05, max: 4.0)
            targetW = origW * clampedScale
            targetH = origH * clampedScale
        } else {
            let reqW = firstDouble(in: params, keys: ["width", "w"])
            let reqH = firstDouble(in: params, keys: ["height", "h"])
            if let w = reqW, let h = reqH, w > 0.0, h > 0.0 {
                targetW = w
                targetH = h
            } else if let w = reqW, w > 0.0 {
                targetW = w
                targetH = origH * (w / origW)
            } else if let h = reqH, h > 0.0 {
                targetH = h
                targetW = origW * (h / origH)
            } else {
                return nil
            }
        }

        let maxDim = Double(maxWorkingDimension)
        var finalW = clampDouble(targetW, min: 16.0, max: maxDim)
        var finalH = clampDouble(targetH, min: 16.0, max: maxDim)
        let longest = max(finalW, finalH)
        if longest > maxDim {
            let ratio = maxDim / longest
            finalW = max(16.0, finalW * ratio)
            finalH = max(16.0, finalH * ratio)
        }

        let newSize = CGSize(width: CGFloat(finalW.rounded()), height: CGFloat(finalH.rounded()))
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = false
        let renderer = UIGraphicsImageRenderer(size: newSize, format: format)
        return renderer.image { _ in
            image.draw(in: CGRect(origin: .zero, size: newSize))
        }
    }

    private static func opBorder(image: UIImage, params: [String: Any]) -> UIImage? {
        let bwDouble = clampDouble(firstDouble(in: params, keys: ["width", "thickness", "size", "padding"]) ?? 16.0, min: 1.0, max: 200.0)
        let bw = CGFloat(bwDouble.rounded())
        let colorStr = firstString(in: params, keys: ["color", "border_color", "fill"])
        let borderColor = parseColor(colorStr.isEmpty ? "amber" : colorStr, fallback: parseColor("amber"))

        let newSize = CGSize(width: image.size.width + bw * 2.0, height: image.size.height + bw * 2.0)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = false
        let renderer = UIGraphicsImageRenderer(size: newSize, format: format)
        let bordered = renderer.image { ctx in
            ctx.cgContext.setFillColor(borderColor.cgColor)
            ctx.cgContext.fill(CGRect(origin: .zero, size: newSize))
            image.draw(in: CGRect(x: bw, y: bw, width: image.size.width, height: image.size.height))
        }
        return normalizeWorkingImage(bordered, maxDim: maxWorkingDimension)
    }

    // MARK: - Color, Tone & CoreImage Filters

    private static func opBrightness(image: UIImage, params: [String: Any]) -> UIImage? {
        let ciDelta: Double
        if let factor = firstDouble(in: params, keys: ["factor"]) {
            ciDelta = clampDouble((factor - 1.0) * 0.5, min: -0.8, max: 0.8)
        } else {
            let raw = firstDouble(in: params, keys: ["value", "amount", "delta", "brightness"]) ?? 0.2
            if raw > 1.0 && raw <= 3.0 {
                ciDelta = clampDouble((raw - 1.0) * 0.5, min: -0.8, max: 0.8)
            } else if abs(raw) > 3.0 {
                ciDelta = clampDouble((raw / 100.0) * 0.5, min: -0.8, max: 0.8)
            } else {
                ciDelta = clampDouble(raw * 0.5, min: -0.8, max: 0.8)
            }
        }
        return applySimpleCIFilter(
            image: image,
            filterName: "CIColorControls",
            parameters: [kCIInputBrightnessKey: ciDelta]
        )
    }

    private static func opContrast(image: UIImage, params: [String: Any]) -> UIImage? {
        let factor: Double
        if let explicitFactor = firstDouble(in: params, keys: ["factor"]) {
            factor = clampDouble(explicitFactor, min: 0.2, max: 3.0)
        } else {
            let raw = firstDouble(in: params, keys: ["value", "amount", "contrast"]) ?? 1.25
            if raw < 0.0 {
                factor = clampDouble(1.0 + raw, min: 0.2, max: 3.0)
            } else if raw == 0.0 {
                factor = 1.0
            } else if raw > 3.0 {
                factor = clampDouble(1.0 + raw / 100.0, min: 0.2, max: 3.0)
            } else {
                factor = clampDouble(raw, min: 0.2, max: 3.0)
            }
        }
        return applySimpleCIFilter(
            image: image,
            filterName: "CIColorControls",
            parameters: [kCIInputContrastKey: factor]
        )
    }

    private static func opSaturation(image: UIImage, params: [String: Any]) -> UIImage? {
        let factor: Double
        if let explicitFactor = firstDouble(in: params, keys: ["factor"]) {
            factor = clampDouble(explicitFactor, min: 0.0, max: 3.0)
        } else {
            let raw = firstDouble(in: params, keys: ["value", "amount", "saturation"]) ?? 1.35
            if raw < 0.0 {
                factor = clampDouble(1.0 + raw, min: 0.0, max: 3.0)
            } else if raw > 3.0 {
                factor = clampDouble(1.0 + raw / 100.0, min: 0.0, max: 3.0)
            } else {
                factor = clampDouble(raw, min: 0.0, max: 3.0)
            }
        }
        return applySimpleCIFilter(
            image: image,
            filterName: "CIColorControls",
            parameters: [kCIInputSaturationKey: factor]
        )
    }

    private static func opWarmth(image: UIImage, params: [String: Any]) -> UIImage? {
        let raw = firstDouble(in: params, keys: ["value", "amount", "warmth", "temperature"]) ?? 0.35
        let normalized: Double = abs(raw) > 2.0 ? clampDouble(raw / 100.0, min: -1.0, max: 1.0) : clampDouble(raw, min: -1.0, max: 1.0)
        let tintRaw = firstDouble(in: params, keys: ["tint"]) ?? 0.0
        let tintShift = clampDouble(tintRaw, min: -1.0, max: 1.0) * 50.0

        // Higher inputNeutral Kelvin mapped to 6500K target warms the image (adds orange/red);
        // lower inputNeutral Kelvin mapped to 6500K cools the image (adds blue).
        let sourceTemp = clampDouble(6500.0 + normalized * 3000.0, min: 2500.0, max: 11500.0)
        return applySimpleCIFilter(
            image: image,
            filterName: "CITemperatureAndTint",
            parameters: [
                "inputNeutral": CIVector(x: CGFloat(sourceTemp), y: CGFloat(tintShift)),
                "inputTargetNeutral": CIVector(x: 6500.0, y: 0.0)
            ]
        )
    }

    private static func opSharpness(image: UIImage, params: [String: Any]) -> UIImage? {
        let raw = firstDouble(in: params, keys: ["value", "amount", "sharpness", "strength"]) ?? 0.7
        let sharpness = clampDouble(raw, min: 0.0, max: 2.0)
        return applySimpleCIFilter(
            image: image,
            filterName: "CISharpenLuminance",
            parameters: [kCIInputSharpnessKey: sharpness]
        )
    }

    private static func opAutoEnhance(image: UIImage) -> UIImage? {
        guard let ciInput = makeCIImage(from: image) else { return nil }
        let extent = ciInput.extent
        let autoFilters = ciInput.autoAdjustmentFilters(options: [
            CIImageAutoAdjustmentOption.redEye: false
        ])
        var current = ciInput
        var appliedAny = false
        for filter in autoFilters {
            filter.setValue(current, forKey: kCIInputImageKey)
            if let out = filter.outputImage {
                current = out.cropped(to: extent)
                appliedAny = true
            }
        }
        if !appliedAny {
            if let fallback = CIFilter(name: "CIColorControls") {
                fallback.setValue(current, forKey: kCIInputImageKey)
                fallback.setValue(1.10, forKey: kCIInputContrastKey)
                fallback.setValue(1.12, forKey: kCIInputSaturationKey)
                fallback.setValue(0.03, forKey: kCIInputBrightnessKey)
                if let out = fallback.outputImage {
                    current = out.cropped(to: extent)
                }
            }
        }
        return renderCIImage(current, extent: extent)
    }

    private static func opGaussianBlur(image: UIImage, radius: Double) -> UIImage? {
        guard let ciInput = makeCIImage(from: image),
              let filter = CIFilter(name: "CIGaussianBlur") else { return nil }
        let extent = ciInput.extent
        filter.setValue(ciInput.clampedToExtent(), forKey: kCIInputImageKey)
        filter.setValue(radius, forKey: kCIInputRadiusKey)
        guard let output = filter.outputImage?.cropped(to: extent) else { return nil }
        return renderCIImage(output, extent: extent)
    }

    private static func opInvert(image: UIImage) -> UIImage? {
        guard let cg = image.cgImage else { return nil }
        let width = cg.width
        let height = cg.height
        guard width > 0, height > 0 else { return nil }

        let bytesPerRow = width * 4
        var bytes = [UInt8](repeating: 0, count: bytesPerRow * height)
        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
        guard let ctx = CGContext(
            data: &bytes,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: bytesPerRow,
            space: colorSpace,
            bitmapInfo: bitmapInfo
        ) else { return nil }

        ctx.draw(cg, in: CGRect(x: 0.0, y: 0.0, width: CGFloat(width), height: CGFloat(height)))
        var i = 0
        let count = bytes.count
        while i + 3 < count {
            let a = Int(bytes[i + 3])
            if a == 255 {
                bytes[i] = 255 &- bytes[i]
                bytes[i + 1] = 255 &- bytes[i + 1]
                bytes[i + 2] = 255 &- bytes[i + 2]
            } else if a > 0 {
                bytes[i] = UInt8(max(0, min(a, a - Int(bytes[i]))))
                bytes[i + 1] = UInt8(max(0, min(a, a - Int(bytes[i + 1]))))
                bytes[i + 2] = UInt8(max(0, min(a, a - Int(bytes[i + 2]))))
            }
            i += 4
        }
        guard let outCG = ctx.makeImage() else { return nil }
        return UIImage(cgImage: outCG, scale: 1.0, orientation: .up)
    }

    private static func opPixelate(image: UIImage, scale: Double) -> UIImage? {
        guard let ciInput = makeCIImage(from: image),
              let filter = CIFilter(name: "CIPixellate") else { return nil }
        let extent = ciInput.extent
        filter.setValue(ciInput.clampedToExtent(), forKey: kCIInputImageKey)
        filter.setValue(scale, forKey: kCIInputScaleKey)
        filter.setValue(CIVector(x: extent.midX, y: extent.midY), forKey: kCIInputCenterKey)
        guard let output = filter.outputImage?.cropped(to: extent) else { return nil }
        return renderCIImage(output, extent: extent)
    }

    private static func opEdgeDetect(image: UIImage, intensity: Double) -> UIImage? {
        guard let ciInput = makeCIImage(from: image),
              let filter = CIFilter(name: "CIEdges") else { return nil }
        let extent = ciInput.extent
        filter.setValue(ciInput.clampedToExtent(), forKey: kCIInputImageKey)
        filter.setValue(intensity, forKey: kCIInputIntensityKey)
        guard let edgeOut = filter.outputImage?.cropped(to: extent) else { return nil }
        let blackBg = CIImage(color: CIColor.black).cropped(to: extent)
        let composited = edgeOut.composited(over: blackBg).cropped(to: extent)
        return renderCIImage(composited, extent: extent)
    }

    private static func applySimpleCIFilter(
        image: UIImage,
        filterName: String,
        parameters: [String: Any]
    ) -> UIImage? {
        guard let ciInput = makeCIImage(from: image),
              let filter = CIFilter(name: filterName) else { return nil }
        let extent = ciInput.extent
        filter.setValue(ciInput, forKey: kCIInputImageKey)
        for (key, value) in parameters {
            filter.setValue(value, forKey: key)
        }
        guard let output = filter.outputImage?.cropped(to: extent) else { return nil }
        return renderCIImage(output, extent: extent)
    }

    private static func makeCIImage(from image: UIImage) -> CIImage? {
        if let cg = image.cgImage {
            return CIImage(cgImage: cg)
        }
        return CIImage(image: image)
    }

    private static func renderCIImage(_ ciImage: CIImage, extent: CGRect) -> UIImage? {
        guard let cg = sharedCIContext.createCGImage(ciImage, from: extent) else { return nil }
        return UIImage(cgImage: cg, scale: 1.0, orientation: .up)
    }

    // MARK: - Privacy & Focus Region Operations

    private static func opBlurRegion(image: UIImage, params: [String: Any]) -> UIImage? {
        guard let region = parseBoxFromParams(params, imageSize: image.size) else { return nil }
        let radius = clampDouble(firstDouble(in: params, keys: ["radius", "strength", "amount", "value"]) ?? 18.0, min: 2.0, max: 60.0)
        guard let blurred = opGaussianBlur(image: image, radius: radius) else { return nil }
        let cornerR = CGFloat(clampDouble(firstDouble(in: params, keys: ["corner_radius", "cornerRadius"]) ?? 0.0, min: 0.0, max: 60.0))

        return renderOverImage(image) { cgCtx in
            cgCtx.saveGState()
            let clipPath = cornerR > 0.0
                ? UIBezierPath(roundedRect: region, cornerRadius: cornerR)
                : UIBezierPath(rect: region)
            clipPath.addClip()
            blurred.draw(in: CGRect(origin: .zero, size: image.size))
            cgCtx.restoreGState()
        }
    }

    private static func opPixelateRegion(image: UIImage, params: [String: Any]) -> UIImage? {
        guard let region = parseBoxFromParams(params, imageSize: image.size) else { return nil }
        let minDim = Double(min(region.width, region.height))
        let defaultScale = max(8.0, min(32.0, minDim / 8.0))
        let scale = clampDouble(firstDouble(in: params, keys: ["scale", "size", "block_size", "amount", "value"]) ?? defaultScale, min: 4.0, max: 80.0)
        guard let pixelated = opPixelate(image: image, scale: scale) else { return nil }
        let cornerR = CGFloat(clampDouble(firstDouble(in: params, keys: ["corner_radius", "cornerRadius"]) ?? 0.0, min: 0.0, max: 60.0))

        return renderOverImage(image) { cgCtx in
            cgCtx.saveGState()
            let clipPath = cornerR > 0.0
                ? UIBezierPath(roundedRect: region, cornerRadius: cornerR)
                : UIBezierPath(rect: region)
            clipPath.addClip()
            pixelated.draw(in: CGRect(origin: .zero, size: image.size))
            cgCtx.restoreGState()
        }
    }

    private static func opRedactRegion(image: UIImage, params: [String: Any]) -> UIImage? {
        guard let region = parseBoxFromParams(params, imageSize: image.size) else { return nil }
        let colorStr = firstString(in: params, keys: ["color", "fill_color"])
        let fillColor = parseColor(colorStr.isEmpty ? "black" : colorStr, fallback: .black)
        let cornerR = CGFloat(clampDouble(firstDouble(in: params, keys: ["corner_radius", "cornerRadius"]) ?? 4.0, min: 0.0, max: 60.0))
        let labelText = firstString(in: params, keys: ["label", "text"])

        return renderOverImage(image) { cgCtx in
            cgCtx.saveGState()
            let path = UIBezierPath(roundedRect: region, cornerRadius: cornerR)
            fillColor.setFill()
            path.fill()

            if !labelText.isEmpty {
                let fontSize = CGFloat(max(10.0, min(36.0, Double(region.height) * 0.42)))
                let attrs: [NSAttributedString.Key: Any] = [
                    .font: UIFont.monospacedSystemFont(ofSize: fontSize, weight: .bold),
                    .foregroundColor: UIColor.white.withAlphaComponent(0.92)
                ]
                let nsStr = NSString(string: labelText)
                let textSize = nsStr.size(withAttributes: attrs)
                let drawOrigin = CGPoint(
                    x: region.midX - textSize.width * 0.5,
                    y: region.midY - textSize.height * 0.5
                )
                nsStr.draw(at: drawOrigin, withAttributes: attrs)
            }
            cgCtx.restoreGState()
        }
    }

    private static func opSpotlightRegion(image: UIImage, params: [String: Any]) -> UIImage? {
        guard let region = parseBoxFromParams(params, imageSize: image.size) else { return nil }
        let dimAlpha = CGFloat(clampDouble(firstDouble(in: params, keys: ["dim_alpha", "alpha", "dim", "opacity"]) ?? 0.62, min: 0.15, max: 0.92))
        let shapeKind = firstString(in: params, keys: ["shape", "style"]).lowercased()
        let isOval = (shapeKind == "circle" || shapeKind == "ellipse" || shapeKind == "oval")
        let borderColorStr = firstString(in: params, keys: ["color", "border_color", "accent_color"])
        let borderColor = parseColor(borderColorStr.isEmpty ? "amber" : borderColorStr, fallback: parseColor("amber"))
        let strokeW = CGFloat(clampDouble(firstDouble(in: params, keys: ["stroke_width", "border_width", "width"]) ?? 4.0, min: 0.0, max: 24.0))
        let cornerR = CGFloat(clampDouble(firstDouble(in: params, keys: ["corner_radius", "cornerRadius"]) ?? 12.0, min: 0.0, max: 80.0))

        return renderOverImage(image) { cgCtx in
            cgCtx.saveGState()
            let outerPath = UIBezierPath(rect: CGRect(origin: .zero, size: image.size))
            let cutoutPath: UIBezierPath
            if isOval {
                cutoutPath = UIBezierPath(ovalIn: region)
            } else {
                cutoutPath = UIBezierPath(roundedRect: region, cornerRadius: cornerR)
            }
            outerPath.append(cutoutPath)
            outerPath.usesEvenOddFillRule = true

            UIColor.black.withAlphaComponent(dimAlpha).setFill()
            outerPath.fill()

            if strokeW > 0.0 {
                borderColor.setStroke()
                cutoutPath.lineWidth = strokeW
                cutoutPath.stroke()
            }
            cgCtx.restoreGState()
        }
    }

    // MARK: - Caption Operation

    private static func opCaption(image: UIImage, params: [String: Any]) -> UIImage? {
        let text = firstString(in: params, keys: ["text", "caption", "title", "label"])
        guard !text.isEmpty else { return nil }
        let subtitle = firstString(in: params, keys: ["subtitle", "subtext"])
        let posRaw = firstString(in: params, keys: ["position", "anchor"]).lowercased()
        let isTop = (posRaw == "top" || posRaw == "header")
        let modeRaw = firstString(in: params, keys: ["bar_mode", "mode"]).lowercased()
        let extendCanvas = (modeRaw == "extend" || modeRaw == "outside" || modeRaw == "append")

        let bgStr = firstString(in: params, keys: ["bg_color", "background", "bar_color"])
        let bgColor = bgStr.isEmpty
            ? UIColor(red: 0.04, green: 0.05, blue: 0.09, alpha: extendCanvas ? 1.0 : 0.84)
            : parseColor(bgStr, fallback: UIColor(red: 0.04, green: 0.05, blue: 0.09, alpha: 0.84))
        let textStr = firstString(in: params, keys: ["text_color", "color", "foreground"])
        let textColor = parseColor(textStr.isEmpty ? "white" : textStr, fallback: .white)
        let accentStr = firstString(in: params, keys: ["accent_color", "border_color"])
        let accentColor = parseColor(accentStr.isEmpty ? "amber" : accentStr, fallback: parseColor("amber"))

        let imgW = image.size.width
        let imgH = image.size.height
        let defaultFontSize = max(14.0, min(42.0, Double(imgW) * 0.042))
        let fontSize = CGFloat(clampDouble(firstDouble(in: params, keys: ["font_size", "text_size", "size"]) ?? defaultFontSize, min: 11.0, max: 72.0))
        let subFontSize = max(10.0, fontSize * 0.72)

        let padX: CGFloat = max(14.0, imgW * 0.035)
        let padY: CGFloat = max(10.0, fontSize * 0.55)
        let maxTextW = max(40.0, imgW - padX * 2.0)

        let para = NSMutableParagraphStyle()
        para.alignment = .center
        para.lineBreakMode = .byWordWrapping

        let mainAttrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: fontSize, weight: .bold),
            .foregroundColor: textColor,
            .paragraphStyle: para
        ]
        let subAttrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: subFontSize, weight: .medium),
            .foregroundColor: textColor.withAlphaComponent(0.80),
            .paragraphStyle: para
        ]

        let mainRect = NSString(string: text).boundingRect(
            with: CGSize(width: maxTextW, height: imgH * 0.4),
            options: [.usesLineFragmentOrigin, .usesFontLeading],
            attributes: mainAttrs,
            context: nil
        )
        let subRect: CGRect = subtitle.isEmpty ? .zero : NSString(string: subtitle).boundingRect(
            with: CGSize(width: maxTextW, height: imgH * 0.25),
            options: [.usesLineFragmentOrigin, .usesFontLeading],
            attributes: subAttrs,
            context: nil
        )
        let gapY: CGFloat = subtitle.isEmpty ? 0.0 : max(4.0, fontSize * 0.22)
        let barH = ceil(mainRect.height + subRect.height + gapY + padY * 2.0)

        let outSize = extendCanvas ? CGSize(width: imgW, height: imgH + barH) : image.size
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = false
        let renderer = UIGraphicsImageRenderer(size: outSize, format: format)
        let rendered = renderer.image { ctx in
            let imgOriginY: CGFloat = (extendCanvas && isTop) ? barH : 0.0
            image.draw(in: CGRect(x: 0.0, y: imgOriginY, width: imgW, height: imgH))

            let barY: CGFloat = isTop ? 0.0 : (outSize.height - barH)
            let barRect = CGRect(x: 0.0, y: barY, width: imgW, height: barH)
            ctx.cgContext.setFillColor(bgColor.cgColor)
            ctx.cgContext.fill(barRect)

            // Crisp Stark accent divider rule along the inner edge of the caption bar
            let ruleY: CGFloat = isTop ? (barRect.maxY - 1.5) : barRect.minY
            ctx.cgContext.setFillColor(accentColor.withAlphaComponent(0.75).cgColor)
            ctx.cgContext.fill(CGRect(x: 0.0, y: ruleY, width: imgW, height: 1.5))

            let mainDrawRect = CGRect(x: padX, y: barY + padY, width: maxTextW, height: ceil(mainRect.height) + 2.0)
            NSString(string: text).draw(in: mainDrawRect, withAttributes: mainAttrs)

            if !subtitle.isEmpty {
                let subDrawRect = CGRect(
                    x: padX,
                    y: mainDrawRect.maxY + gapY,
                    width: maxTextW,
                    height: ceil(subRect.height) + 2.0
                )
                NSString(string: subtitle).draw(in: subDrawRect, withAttributes: subAttrs)
            }
        }
        return normalizeWorkingImage(rendered, maxDim: maxWorkingDimension)
    }

    // MARK: - Vector & Freehand Drawing Operations

    private static func opDraw(image: UIImage, params: [String: Any]) -> UIImage? {
        var shapeDicts: [[String: Any]] = []
        if let shapesArr = params["shapes"] as? [Any] {
            for item in shapesArr {
                if let d = item as? [String: Any] {
                    shapeDicts.append(d)
                }
            }
        } else {
            shapeDicts.append(params)
        }
        guard !shapeDicts.isEmpty else { return nil }

        let defaultBrushStr = firstString(in: params, keys: ["brush", "brush_style"])
        let defaultBrush = DrawBrush.fromWire(defaultBrushStr)
        let defaultColorStr = firstString(in: params, keys: ["color", "stroke_color", "accent_color"])

        var drewCount = 0
        let output = renderOverImage(image) { cgCtx in
            for shapeDict in shapeDicts {
                if drawSingleShape(
                    shapeDict,
                    in: cgCtx,
                    imageSize: image.size,
                    defaultBrush: defaultBrush,
                    defaultColorStr: defaultColorStr
                ) {
                    drewCount += 1
                }
            }
        }
        return drewCount > 0 ? output : nil
    }

    /// Builds a crisp anti-aliased `UIBezierPath` from an SVG path string (`M/m, L/l, H/h, V/v, Q/q, C/c, S/s, T/t, Z/z`).
    static func buildSvgBezierPath(from d: String, imageSize: CGSize) -> UIBezierPath? {
        let commands = VisualOverlayParser.parseSvgPathCommands(d)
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

        let normDiv: Double = maxCoord > 1.0 ? 1000.0 : 1.0
        let scaleX = Double(imageSize.width) / normDiv
        let scaleY = Double(imageSize.height) / normDiv

        let cgPath = CGMutablePath()
        var curX = 0.0
        var curY = 0.0
        var startX = 0.0
        var startY = 0.0
        var lastCubicCtrl2: (Double, Double)? = nil
        var lastQuadCtrl: (Double, Double)? = nil

        for cmd in commands {
            switch cmd {
            case .moveTo(let x, let y, let rel):
                curX = rel ? (curX + x) : x
                curY = rel ? (curY + y) : y
                startX = curX
                startY = curY
                cgPath.move(to: CGPoint(x: CGFloat(curX * scaleX), y: CGFloat(curY * scaleY)))
                lastCubicCtrl2 = nil
                lastQuadCtrl = nil

            case .lineTo(let x, let y, let rel):
                curX = rel ? (curX + x) : x
                curY = rel ? (curY + y) : y
                cgPath.addLine(to: CGPoint(x: CGFloat(curX * scaleX), y: CGFloat(curY * scaleY)))
                lastCubicCtrl2 = nil
                lastQuadCtrl = nil

            case .horizontalLineTo(let x, let rel):
                curX = rel ? (curX + x) : x
                cgPath.addLine(to: CGPoint(x: CGFloat(curX * scaleX), y: CGFloat(curY * scaleY)))
                lastCubicCtrl2 = nil
                lastQuadCtrl = nil

            case .verticalLineTo(let y, let rel):
                curY = rel ? (curY + y) : y
                cgPath.addLine(to: CGPoint(x: CGFloat(curX * scaleX), y: CGFloat(curY * scaleY)))
                lastCubicCtrl2 = nil
                lastQuadCtrl = nil

            case .quadCurveTo(let cx, let cy, let x, let y, let rel):
                let acx = rel ? (curX + cx) : cx
                let acy = rel ? (curY + cy) : cy
                let ax = rel ? (curX + x) : x
                let ay = rel ? (curY + y) : y
                cgPath.addQuadCurve(
                    to: CGPoint(x: CGFloat(ax * scaleX), y: CGFloat(ay * scaleY)),
                    control: CGPoint(x: CGFloat(acx * scaleX), y: CGFloat(acy * scaleY))
                )
                lastQuadCtrl = (acx, acy)
                lastCubicCtrl2 = nil
                curX = ax
                curY = ay

            case .smoothQuadCurveTo(let x, let y, let rel):
                let acx: Double
                let acy: Double
                if let prev = lastQuadCtrl {
                    acx = 2.0 * curX - prev.0
                    acy = 2.0 * curY - prev.1
                } else {
                    acx = curX
                    acy = curY
                }
                let ax = rel ? (curX + x) : x
                let ay = rel ? (curY + y) : y
                cgPath.addQuadCurve(
                    to: CGPoint(x: CGFloat(ax * scaleX), y: CGFloat(ay * scaleY)),
                    control: CGPoint(x: CGFloat(acx * scaleX), y: CGFloat(acy * scaleY))
                )
                lastQuadCtrl = (acx, acy)
                lastCubicCtrl2 = nil
                curX = ax
                curY = ay

            case .cubicCurveTo(let c1x, let c1y, let c2x, let c2y, let x, let y, let rel):
                let ac1x = rel ? (curX + c1x) : c1x
                let ac1y = rel ? (curY + c1y) : c1y
                let ac2x = rel ? (curX + c2x) : c2x
                let ac2y = rel ? (curY + c2y) : c2y
                let ax = rel ? (curX + x) : x
                let ay = rel ? (curY + y) : y
                cgPath.addCurve(
                    to: CGPoint(x: CGFloat(ax * scaleX), y: CGFloat(ay * scaleY)),
                    control1: CGPoint(x: CGFloat(ac1x * scaleX), y: CGFloat(ac1y * scaleY)),
                    control2: CGPoint(x: CGFloat(ac2x * scaleX), y: CGFloat(ac2y * scaleY))
                )
                lastCubicCtrl2 = (ac2x, ac2y)
                lastQuadCtrl = nil
                curX = ax
                curY = ay

            case .smoothCubicCurveTo(let c2x, let c2y, let x, let y, let rel):
                let ac1x: Double
                let ac1y: Double
                if let prev = lastCubicCtrl2 {
                    ac1x = 2.0 * curX - prev.0
                    ac1y = 2.0 * curY - prev.1
                } else {
                    ac1x = curX
                    ac1y = curY
                }
                let ac2x = rel ? (curX + c2x) : c2x
                let ac2y = rel ? (curY + c2y) : c2y
                let ax = rel ? (curX + x) : x
                let ay = rel ? (curY + y) : y
                cgPath.addCurve(
                    to: CGPoint(x: CGFloat(ax * scaleX), y: CGFloat(ay * scaleY)),
                    control1: CGPoint(x: CGFloat(ac1x * scaleX), y: CGFloat(ac1y * scaleY)),
                    control2: CGPoint(x: CGFloat(ac2x * scaleX), y: CGFloat(ac2y * scaleY))
                )
                lastCubicCtrl2 = (ac2x, ac2y)
                lastQuadCtrl = nil
                curX = ax
                curY = ay

            case .closePath:
                cgPath.closeSubpath()
                curX = startX
                curY = startY
                lastCubicCtrl2 = nil
                lastQuadCtrl = nil
            }
        }

        return UIBezierPath(cgPath: cgPath)
    }

    private static func parseGradientUIColors(in dict: [String: Any]) -> [UIColor] {
        var names: [String] = []
        if let arr = dict["fill_gradient"] as? [Any] {
            names = arr.compactMap { ($0 as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        } else if let arr = dict["gradient"] as? [Any] {
            names = arr.compactMap { ($0 as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        } else if let s = dict["fill_gradient"] as? String {
            names = s.split(separator: ",").map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        }
        guard names.count >= 2 else { return [] }
        return names.prefix(4).map { parseColor($0, fallback: parseColor("amber")) }
    }

    private static func resolvePolygonOrStarPoints(
        _ dict: [String: Any],
        imageSize: CGSize,
        isStar: Bool,
        shapeAlias: String
    ) -> [CGPoint] {
        if let rawPts = dict["points"] as? [Any], !isStar {
            let parsed = parseNormalizedPoints(rawPts, imageSize: imageSize)
            if parsed.count >= 3 { return parsed }
        }
        let defaultSides: Int
        switch shapeAlias {
        case "triangle": defaultSides = 3
        case "diamond": defaultSides = 4
        case "pentagon", "star": defaultSides = 5
        default: defaultSides = 6
        }
        let sides = max(3, min(32, Int((firstDouble(in: dict, keys: ["sides", "points_count", "vertices", "n"]) ?? Double(defaultSides)).rounded())))
        let cxRaw = firstDouble(in: dict, keys: ["cx", "x", "x1"]) ?? 500.0
        let cyRaw = firstDouble(in: dict, keys: ["cy", "y", "y1"]) ?? 500.0
        let center = normalizedPoint(x: cxRaw, y: cyRaw, imageSize: imageSize)
        let radRaw = firstDouble(in: dict, keys: ["radius", "r", "rx"]) ?? 100.0
        let radYRaw = firstDouble(in: dict, keys: ["ry"]) ?? radRaw
        let innerRaw = firstDouble(in: dict, keys: ["inner_radius", "innerRadius", "ri"])

        let minDim = min(imageSize.width, imageSize.height)
        let radScale: Double = radRaw > 1.0 ? 1000.0 : 1.0
        let rxPx = max(6.0, CGFloat(abs(radRaw) / radScale) * minDim)
        let ryPx: CGFloat = (firstDouble(in: dict, keys: ["ry"]) != nil)
            ? max(6.0, CGFloat(abs(radYRaw) / (radYRaw > 1.0 ? 1000.0 : 1.0)) * minDim)
            : rxPx

        var pts: [CGPoint] = []
        if isStar {
            let innerPx: CGFloat
            if let ir = innerRaw {
                let irScale: Double = ir > 1.0 ? 1000.0 : 1.0
                innerPx = max(3.0, min(rxPx * 0.92, CGFloat(abs(ir) / irScale) * minDim))
            } else {
                innerPx = rxPx * 0.45
            }
            let innerRy = ryPx * (innerPx / max(1.0, rxPx))
            let total = sides * 2
            pts.reserveCapacity(total)
            for idx in 0..<total {
                let angle = -CGFloat.pi * 0.5 + (CGFloat(idx) * CGFloat.pi / CGFloat(sides))
                let rx = (idx % 2 == 0) ? rxPx : innerPx
                let ry = (idx % 2 == 0) ? ryPx : innerRy
                pts.append(CGPoint(x: center.x + rx * cos(angle), y: center.y + ry * sin(angle)))
            }
        } else {
            pts.reserveCapacity(sides)
            for idx in 0..<sides {
                let angle = -CGFloat.pi * 0.5 + (CGFloat(idx) * 2.0 * CGFloat.pi / CGFloat(sides))
                pts.append(CGPoint(x: center.x + rxPx * cos(angle), y: center.y + ryPx * sin(angle)))
            }
        }
        return pts
    }

    @discardableResult
    private static func drawSingleShape(
        _ dict: [String: Any],
        in cgCtx: CGContext,
        imageSize: CGSize,
        defaultBrush: DrawBrush,
        defaultColorStr: String
    ) -> Bool {
        let shapeType = inferVectorShapeType(dict)

        let brushStr = firstString(in: dict, keys: ["brush", "brush_style"])
        let brush = brushStr.isEmpty ? defaultBrush : DrawBrush.fromWire(brushStr)

        let colorRaw = firstString(in: dict, keys: ["color", "stroke", "stroke_color", "accent_color"])
        let resolvedColorStr = colorRaw.isEmpty ? (defaultColorStr.isEmpty ? "amber" : defaultColorStr) : colorRaw
        let baseColor = parseColor(resolvedColorStr, fallback: parseColor("amber"))

        let dimScale = Double(max(imageSize.width, imageSize.height)) / 700.0
        let rawStroke = firstDouble(in: dict, keys: ["stroke_width", "strokeWidth", "thickness", "line_width"])
            ?? brush.defaultStrokeWidth
        let baseStrokeWidth = CGFloat(max(1.5, rawStroke * max(0.75, min(2.4, dimScale))))

        let gradientColors = parseGradientUIColors(in: dict)
        let gradTypeRaw = firstString(in: dict, keys: ["gradient_type", "gradientType"]).lowercased()
        let isRadialGradient = (gradTypeRaw == "radial")
        let fill = (firstBool(in: dict, keys: ["fill", "filled"]) ?? false) || !gradientColors.isEmpty
        let dashed = firstBool(in: dict, keys: ["dashed", "dash"]) ?? false
        let closed = firstBool(in: dict, keys: ["closed", "close"]) ?? false
        let label = firstString(in: dict, keys: ["label"])
        let opacity = CGFloat(clampDouble(firstDouble(in: dict, keys: ["opacity", "alpha"]) ?? 1.0, min: 0.05, max: 1.0))
        let rotationDeg = firstDouble(in: dict, keys: ["rotation", "angle", "rotate"]) ?? 0.0
        let hasShadow = firstBool(in: dict, keys: ["shadow", "drop_shadow"]) ?? false
        let arrowHeadStyle = firstString(in: dict, keys: ["arrow_head", "arrowhead", "head_style"]).lowercased()

        let bbox01 = vectorLayerBoundingBox01(dict)
        let pivot = CGPoint(
            x: bbox01.midX * imageSize.width,
            y: bbox01.midY * imageSize.height
        )

        cgCtx.saveGState()
        cgCtx.setShouldAntialias(true)
        cgCtx.setAllowsAntialiasing(true)
        if opacity < 0.999 {
            cgCtx.setAlpha(opacity)
        }
        if abs(rotationDeg) > 0.01 {
            cgCtx.translateBy(x: pivot.x, y: pivot.y)
            cgCtx.rotate(by: CGFloat(rotationDeg * Double.pi / 180.0))
            cgCtx.translateBy(x: -pivot.x, y: -pivot.y)
        }
        if hasShadow && brush != .neon {
            cgCtx.setShadow(
                offset: CGSize(width: 0.0, height: 3.0),
                blur: 8.0,
                color: UIColor.black.withAlphaComponent(0.45).cgColor
            )
        }
        defer { cgCtx.restoreGState() }

        switch shapeType {
        case "freehand", "stroke", "polyline", "sketch":
            guard let rawPoints = dict["points"] as? [Any] else { return false }
            let pts = parseNormalizedPoints(rawPoints, imageSize: imageSize)
            guard pts.count >= 2 else { return false }
            let path = buildSmoothPath(points: pts, closed: closed)
            if fill && closed {
                fillShapePath(path, in: cgCtx, color: baseColor, brush: brush, gradientColors: gradientColors, isRadial: isRadialGradient)
            }
            if !closed && !dashed && (brush == .marker || brush == .pen || brush == .pencil || brush == .calligraphy) {
                drawTaperedFreehandStroke(points: pts, in: cgCtx, color: baseColor, brush: brush, lineWidth: baseStrokeWidth)
            } else if brush == .airbrush {
                drawAirbrushStroke(points: pts, in: cgCtx, color: baseColor, lineWidth: baseStrokeWidth)
            } else {
                strokeAndFillPath(
                    path,
                    in: cgCtx,
                    color: baseColor,
                    brush: brush,
                    lineWidth: baseStrokeWidth,
                    fill: false,
                    dashed: dashed,
                    gradientColors: gradientColors,
                    isRadial: isRadialGradient
                )
            }
            if !label.isEmpty, let mid = pts[safe: pts.count / 2] {
                drawBadgeLabel(label, at: mid, color: baseColor, imageSize: imageSize)
            }
            return true

        case "line", "segment", "underline":
            guard let (p1, p2) = parseEndpoints(dict, imageSize: imageSize) else { return false }
            let path = UIBezierPath()
            path.move(to: p1)
            path.addLine(to: p2)
            strokeAndFillPath(path, in: cgCtx, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, fill: false, dashed: dashed)
            if !label.isEmpty {
                let mid = CGPoint(x: (p1.x + p2.x) * 0.5, y: (p1.y + p2.y) * 0.5 - 12.0)
                drawBadgeLabel(label, at: mid, color: baseColor, imageSize: imageSize)
            }
            return true

        case "arrow", "pointer", "vector":
            guard let (p1, p2) = parseEndpoints(dict, imageSize: imageSize) else { return false }
            let curveRaw = firstDouble(in: dict, keys: ["curve", "bend"]) ?? 0.0
            let curve = max(-0.6, min(0.6, abs(curveRaw) > 1.0 ? (curveRaw / 100.0) : curveRaw))

            let dx = p2.x - p1.x
            let dy = p2.y - p1.y
            let length = hypot(dx, dy)
            guard length >= 2.0 else { return false }

            let ctrl = CGPoint(
                x: (p1.x + p2.x) * 0.5 - dy * CGFloat(curve),
                y: (p1.y + p2.y) * 0.5 + dx * CGFloat(curve)
            )
            let shaft = UIBezierPath()
            shaft.move(to: p1)
            if abs(curve) > 0.01 {
                shaft.addQuadCurve(to: p2, controlPoint: ctrl)
            } else {
                shaft.addLine(to: p2)
            }
            strokeAndFillPath(shaft, in: cgCtx, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, fill: false, dashed: dashed)

            let tanX = abs(curve) > 0.01 ? (p2.x - ctrl.x) : dx
            let tanY = abs(curve) > 0.01 ? (p2.y - ctrl.y) : dy
            let endAngle = atan2(tanY, tanX)
            drawArrowTip(at: p2, angle: endAngle, style: arrowHeadStyle, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, in: cgCtx)

            if arrowHeadStyle == "double" || arrowHeadStyle == "both" || arrowHeadStyle == "bidirectional" {
                let startTanX = abs(curve) > 0.01 ? (p1.x - ctrl.x) : -dx
                let startTanY = abs(curve) > 0.01 ? (p1.y - ctrl.y) : -dy
                let startAngle = atan2(startTanY, startTanX)
                drawArrowTip(at: p1, angle: startAngle, style: "single", color: baseColor, brush: brush, lineWidth: baseStrokeWidth, in: cgCtx)
            }

            if !label.isEmpty {
                let labelPt = CGPoint(
                    x: (p1.x + p2.x) * 0.5 - dy * CGFloat(curve) * 0.5,
                    y: (p1.y + p2.y) * 0.5 + dx * CGFloat(curve) * 0.5 - 14.0
                )
                drawBadgeLabel(label, at: labelPt, color: baseColor, imageSize: imageSize)
            }
            return true

        case "rect", "rectangle", "box", "square":
            guard let rect = parseBoxFromParams(dict, imageSize: imageSize) else { return false }
            let cornerR = CGFloat(clampDouble(firstDouble(in: dict, keys: ["corner_radius", "cornerRadius"]) ?? 0.0, min: 0.0, max: 80.0))
            let path = cornerR > 0.0 ? UIBezierPath(roundedRect: rect, cornerRadius: cornerR) : UIBezierPath(rect: rect)
            strokeAndFillPath(path, in: cgCtx, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, fill: fill, dashed: dashed, gradientColors: gradientColors, isRadial: isRadialGradient)
            if !label.isEmpty {
                drawBadgeLabel(label, at: CGPoint(x: rect.midX, y: max(18.0, rect.minY - 14.0)), color: baseColor, imageSize: imageSize)
            }
            return true

        case "rounded_rect", "roundedrect":
            guard let rect = parseBoxFromParams(dict, imageSize: imageSize) else { return false }
            let cornerR = CGFloat(clampDouble(firstDouble(in: dict, keys: ["corner_radius", "cornerRadius", "radius"]) ?? 14.0, min: 0.0, max: 80.0))
            let path = UIBezierPath(roundedRect: rect, cornerRadius: cornerR)
            strokeAndFillPath(path, in: cgCtx, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, fill: fill, dashed: dashed, gradientColors: gradientColors, isRadial: isRadialGradient)
            if !label.isEmpty {
                drawBadgeLabel(label, at: CGPoint(x: rect.midX, y: max(18.0, rect.minY - 14.0)), color: baseColor, imageSize: imageSize)
            }
            return true

        case "circle", "ellipse", "oval", "ring":
            guard let ovalRect = parseOvalRect(dict, imageSize: imageSize, forceCircle: shapeType == "circle") else {
                return false
            }
            let path = UIBezierPath(ovalIn: ovalRect)
            strokeAndFillPath(path, in: cgCtx, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, fill: fill, dashed: dashed, gradientColors: gradientColors, isRadial: isRadialGradient)
            if !label.isEmpty {
                drawBadgeLabel(label, at: CGPoint(x: ovalRect.midX, y: max(18.0, ovalRect.minY - 14.0)), color: baseColor, imageSize: imageSize)
            }
            return true

        case "svg_path", "svg", "svgpath":
            let d = firstString(in: dict, keys: ["svg_path", "svgPath", "d", "path"])
            guard let path = buildSvgBezierPath(from: d, imageSize: imageSize) else { return false }
            if closed { path.close() }
            strokeAndFillPath(path, in: cgCtx, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, fill: fill, dashed: dashed, gradientColors: gradientColors, isRadial: isRadialGradient)
            if !label.isEmpty {
                let bounds = path.bounds
                let lx = bounds.isEmpty ? imageSize.width * 0.5 : bounds.midX
                let ly = bounds.isEmpty ? imageSize.height * 0.2 : max(18.0, bounds.minY - 14.0)
                drawBadgeLabel(label, at: CGPoint(x: lx, y: ly), color: baseColor, imageSize: imageSize)
            }
            return true

        case "polygon", "poly", "triangle", "hexagon", "pentagon", "diamond", "star":
            let isStar = (shapeType == "star")
            let pts = resolvePolygonOrStarPoints(dict, imageSize: imageSize, isStar: isStar, shapeAlias: shapeType)
            guard pts.count >= 3 else { return false }
            let path = UIBezierPath()
            path.move(to: pts[0])
            for idx in 1..<pts.count {
                path.addLine(to: pts[idx])
            }
            path.close()
            strokeAndFillPath(path, in: cgCtx, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, fill: fill, dashed: dashed, gradientColors: gradientColors, isRadial: isRadialGradient)
            if !label.isEmpty {
                let bounds = path.bounds
                drawBadgeLabel(label, at: CGPoint(x: bounds.midX, y: max(18.0, bounds.minY - 14.0)), color: baseColor, imageSize: imageSize)
            }
            return true

        case "callout", "speech_bubble", "thought_bubble", "bubble":
            return drawCalloutBubble(dict, in: cgCtx, imageSize: imageSize, accentColor: baseColor, lineWidth: baseStrokeWidth, shapeAlias: shapeType, gradientColors: gradientColors, isRadial: isRadialGradient)

        case "bracket", "brace", "curly_brace", "square_bracket":
            return drawBracketOrBrace(dict, in: cgCtx, imageSize: imageSize, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, dashed: dashed, shapeAlias: shapeType, label: label)

        case "badge_icon", "stamp", "icon", "pin_badge", "step_badge":
            return drawBadgeIconStamp(dict, in: cgCtx, imageSize: imageSize, color: baseColor, label: label)

        case "text", "label":
            let text = firstString(in: dict, keys: ["text", "content", "label"])
            guard !text.isEmpty else { return false }
            let xRaw = firstDouble(in: dict, keys: ["x", "cx", "x1"]) ?? 500.0
            let yRaw = firstDouble(in: dict, keys: ["y", "cy", "y1"]) ?? 500.0
            let pt = normalizedPoint(x: xRaw, y: yRaw, imageSize: imageSize)
            let fontRaw = firstDouble(in: dict, keys: ["font_size", "text_size", "size"]) ?? 18.0
            let scaledFont = CGFloat(clampDouble(fontRaw * max(0.9, min(2.2, dimScale)), min: 11.0, max: 84.0))
            let badge = firstBool(in: dict, keys: ["badge"]) ?? true
            if badge {
                drawBadgeLabel(text, at: pt, color: baseColor, imageSize: imageSize, explicitFontSize: scaledFont)
            } else {
                let attrs: [NSAttributedString.Key: Any] = [
                    .font: UIFont.systemFont(ofSize: scaledFont, weight: .bold),
                    .foregroundColor: baseColor
                ]
                let nsStr = NSString(string: text)
                let sz = nsStr.size(withAttributes: attrs)
                let drawPt = CGPoint(
                    x: max(4.0, min(imageSize.width - sz.width - 4.0, pt.x - sz.width * 0.5)),
                    y: max(4.0, min(imageSize.height - sz.height - 4.0, pt.y - sz.height * 0.5))
                )
                nsStr.draw(at: drawPt, withAttributes: attrs)
            }
            return true

        case "textbox", "text_box", "sticky", "sticky_note", "note":
            return drawTextBox(dict, in: cgCtx, imageSize: imageSize, defaultColorStr: resolvedColorStr, shapeAlias: shapeType)

        default:
            return false
        }
    }

    private static func drawArrowTip(
        at tip: CGPoint,
        angle: CGFloat,
        style: String,
        color: UIColor,
        brush: DrawBrush,
        lineWidth: CGFloat,
        in cgCtx: CGContext
    ) {
        if style == "dot" || style == "circle" || style == "bullet" {
            let r = max(5.0, lineWidth * 1.45)
            let dotRect = CGRect(x: tip.x - r, y: tip.y - r, width: r * 2.0, height: r * 2.0)
            let dotPath = UIBezierPath(ovalIn: dotRect)
            cgCtx.saveGState()
            color.withAlphaComponent(brush == .highlighter ? 0.55 : 0.96).setFill()
            dotPath.fill()
            UIColor.white.withAlphaComponent(0.75).setStroke()
            dotPath.lineWidth = max(1.0, lineWidth * 0.3)
            dotPath.stroke()
            cgCtx.restoreGState()
            return
        }

        let headLen = max(14.0, lineWidth * 3.2)
        let spread: CGFloat = 0.46
        let leftWing = CGPoint(x: tip.x - headLen * cos(angle - spread), y: tip.y - headLen * sin(angle - spread))
        let rightWing = CGPoint(x: tip.x - headLen * cos(angle + spread), y: tip.y - headLen * sin(angle + spread))

        if style == "hollow" || style == "open" || style == "outline" {
            let tri = UIBezierPath()
            tri.move(to: tip)
            tri.addLine(to: leftWing)
            tri.addLine(to: rightWing)
            tri.close()
            cgCtx.saveGState()
            UIColor(red: 0.04, green: 0.06, blue: 0.10, alpha: 0.92).setFill()
            tri.fill()
            color.withAlphaComponent(0.96).setStroke()
            tri.lineWidth = max(1.8, lineWidth * 0.85)
            tri.lineJoinStyle = .round
            tri.stroke()
            cgCtx.restoreGState()
            return
        }

        let headPath = UIBezierPath()
        headPath.move(to: leftWing)
        headPath.addLine(to: tip)
        headPath.addLine(to: rightWing)
        strokeAndFillPath(headPath, in: cgCtx, color: color, brush: brush, lineWidth: lineWidth, fill: false, dashed: false)
    }

    private static func fillShapePath(
        _ path: UIBezierPath,
        in cgCtx: CGContext,
        color: UIColor,
        brush: DrawBrush,
        gradientColors: [UIColor],
        isRadial: Bool
    ) {
        let alpha: CGFloat
        switch brush {
        case .highlighter: alpha = 0.28
        case .pen, .pencil: alpha = 0.22
        case .neon: alpha = 0.20
        case .airbrush: alpha = 0.18
        case .calligraphy, .marker, .eraser: alpha = 0.30
        }

        if gradientColors.count >= 2 {
            cgCtx.saveGState()
            path.addClip()
            let cgColors = gradientColors.map { $0.withAlphaComponent(max(0.45, alpha * 2.2)).cgColor } as CFArray
            let colorSpace = CGColorSpaceCreateDeviceRGB()
            if let gradient = CGGradient(colorsSpace: colorSpace, colors: cgColors, locations: nil) {
                let bounds = path.bounds
                if isRadial {
                    let center = CGPoint(x: bounds.midX, y: bounds.midY)
                    let radius = max(4.0, hypot(bounds.width, bounds.height) * 0.5)
                    cgCtx.drawRadialGradient(gradient, startCenter: center, startRadius: 0.0, endCenter: center, endRadius: radius, options: [.drawsAfterEndLocation])
                } else {
                    cgCtx.drawLinearGradient(gradient, start: CGPoint(x: bounds.minX, y: bounds.minY), end: CGPoint(x: bounds.maxX, y: bounds.maxY), options: [.drawsBeforeStartLocation, .drawsAfterEndLocation])
                }
            }
            cgCtx.restoreGState()
        } else {
            color.withAlphaComponent(alpha).setFill()
            path.fill()
        }
    }

    /// Natural tapered freehand stroke rendering: tapers the first 12% and final 12% of the path smoothly
    /// for `marker`, `pen`, `pencil` (graphite grain), and `calligraphy` (45° chisel-nib width modulation).
    private static func drawTaperedFreehandStroke(
        points: [CGPoint],
        in cgCtx: CGContext,
        color: UIColor,
        brush: DrawBrush,
        lineWidth: CGFloat
    ) {
        guard points.count >= 2 else { return }

        // Densify curve via quadratic midpoint interpolation so taper & calligraphy nib look silky smooth
        var dense: [CGPoint] = [points[0]]
        if points.count == 2 {
            let steps = 12
            for s in 1...steps {
                let t = CGFloat(s) / CGFloat(steps)
                dense.append(CGPoint(
                    x: points[0].x + (points[1].x - points[0].x) * t,
                    y: points[0].y + (points[1].y - points[0].y) * t
                ))
            }
        } else {
            var prevAnchor = points[0]
            for idx in 1..<(points.count - 1) {
                let ctrl = points[idx]
                let mid = CGPoint(x: (ctrl.x + points[idx + 1].x) * 0.5, y: (ctrl.y + points[idx + 1].y) * 0.5)
                let subSteps = 6
                for s in 1...subSteps {
                    let t = CGFloat(s) / CGFloat(subSteps)
                    let inv = 1.0 - t
                    let qx = inv * inv * prevAnchor.x + 2.0 * inv * t * ctrl.x + t * t * mid.x
                    let qy = inv * inv * prevAnchor.y + 2.0 * inv * t * ctrl.y + t * t * mid.y
                    dense.append(CGPoint(x: qx, y: qy))
                }
                prevAnchor = mid
            }
            if let last = points.last {
                dense.append(last)
            }
        }

        // Compute cumulative arc length
        var cumDist: [CGFloat] = [0.0]
        cumDist.reserveCapacity(dense.count)
        for idx in 1..<dense.count {
            let d = hypot(dense[idx].x - dense[idx - 1].x, dense[idx].y - dense[idx - 1].y)
            cumDist.append(cumDist[idx - 1] + d)
        }
        let totalLen = max(1.0, cumDist.last ?? 1.0)

        let baseW: CGFloat
        let strokeAlpha: CGFloat
        switch brush {
        case .pen:
            baseW = max(1.5, lineWidth * 0.72)
            strokeAlpha = 1.0
        case .pencil:
            baseW = max(1.6, lineWidth * 0.78)
            strokeAlpha = 0.78
        case .calligraphy:
            baseW = max(3.0, lineWidth * 1.35)
            strokeAlpha = 0.96
        default: // .marker
            baseW = lineWidth
            strokeAlpha = 0.94
        }

        let nibAngle: CGFloat = CGFloat.pi / 4.0

        cgCtx.saveGState()
        cgCtx.setLineCap(.round)
        cgCtx.setLineJoin(.round)

        for idx in 1..<dense.count {
            let p0 = dense[idx - 1]
            let p1 = dense[idx]
            let midDist = (cumDist[idx - 1] + cumDist[idx]) * 0.5
            let progress = midDist / totalLen

            // Natural 12% taper at start and end of freehand stroke
            let taper: CGFloat
            if progress < 0.12 {
                taper = 0.28 + 0.72 * (progress / 0.12)
            } else if progress > 0.88 {
                taper = 0.28 + 0.72 * ((1.0 - progress) / 0.12)
            } else {
                taper = 1.0
            }

            var segW = max(1.0, baseW * taper)
            if brush == .calligraphy {
                let segAngle = atan2(p1.y - p0.y, p1.x - p0.x)
                let nibFactor = 0.24 + 0.76 * abs(sin(segAngle - nibAngle))
                segW = max(1.2, segW * nibFactor)
            }

            cgCtx.setLineWidth(segW)
            cgCtx.setStrokeColor(color.withAlphaComponent(strokeAlpha).cgColor)
            cgCtx.beginPath()
            cgCtx.move(to: p0)
            cgCtx.addLine(to: p1)
            cgCtx.strokePath()

            // Graphite grain texture passes for `.pencil`
            if brush == .pencil {
                let jitter = CGFloat(((idx * 37) % 5) - 2) * max(0.35, segW * 0.16)
                cgCtx.setLineWidth(max(0.8, segW * 0.45))
                cgCtx.setStrokeColor(color.withAlphaComponent(0.32).cgColor)
                cgCtx.beginPath()
                cgCtx.move(to: CGPoint(x: p0.x + jitter, y: p0.y - jitter * 0.6))
                cgCtx.addLine(to: CGPoint(x: p1.x - jitter * 0.5, y: p1.y + jitter * 0.7))
                cgCtx.strokePath()
            }
        }
        cgCtx.restoreGState()
    }

    /// Soft feathered spray / shadow dabbing along freehand points for `.airbrush`.
    private static func drawAirbrushStroke(
        points: [CGPoint],
        in cgCtx: CGContext,
        color: UIColor,
        lineWidth: CGFloat
    ) {
        guard points.count >= 2 else { return }
        let radius = max(10.0, lineWidth * 1.4)
        let stepDist = max(3.0, radius * 0.28)
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        let cgColors = [
            color.withAlphaComponent(0.22).cgColor,
            color.withAlphaComponent(0.08).cgColor,
            color.withAlphaComponent(0.0).cgColor
        ] as CFArray
        let locations: [CGFloat] = [0.0, 0.55, 1.0]
        guard let gradient = CGGradient(colorsSpace: colorSpace, colors: cgColors, locations: locations) else {
            return
        }

        cgCtx.saveGState()
        for idx in 1..<points.count {
            let p0 = points[idx - 1]
            let p1 = points[idx]
            let dist = hypot(p1.x - p0.x, p1.y - p0.y)
            let steps = max(1, Int((dist / stepDist).rounded(.up)))
            for s in 0...steps {
                let t = CGFloat(s) / CGFloat(steps)
                let center = CGPoint(x: p0.x + (p1.x - p0.x) * t, y: p0.y + (p1.y - p0.y) * t)
                cgCtx.drawRadialGradient(
                    gradient,
                    startCenter: center,
                    startRadius: 0.0,
                    endCenter: center,
                    endRadius: radius,
                    options: []
                )
            }
        }
        cgCtx.restoreGState()
    }

    private static func strokeAndFillPath(
        _ path: UIBezierPath,
        in cgCtx: CGContext,
        color: UIColor,
        brush: DrawBrush,
        lineWidth: CGFloat,
        fill: Bool,
        dashed: Bool,
        gradientColors: [UIColor] = [],
        isRadial: Bool = false
    ) {
        cgCtx.saveGState()
        if dashed {
            let pattern: [CGFloat] = [max(8.0, lineWidth * 2.2), max(5.0, lineWidth * 1.4)]
            path.setLineDash(pattern, count: pattern.count, phase: 0.0)
        }

        if fill {
            fillShapePath(path, in: cgCtx, color: color, brush: brush, gradientColors: gradientColors, isRadial: isRadial)
        }

        switch brush {
        case .highlighter:
            let wideW = max(12.0, lineWidth * 2.4)
            path.lineCapStyle = .butt
            path.lineJoinStyle = .round
            path.lineWidth = wideW
            color.withAlphaComponent(0.38).setStroke()
            path.stroke()

        case .pen:
            let thinW = max(1.5, lineWidth * 0.72)
            path.lineCapStyle = .round
            path.lineJoinStyle = .round
            path.lineWidth = thinW
            color.withAlphaComponent(1.0).setStroke()
            path.stroke()

        case .neon:
            path.lineCapStyle = .round
            path.lineJoinStyle = .round
            cgCtx.saveGState()
            cgCtx.setShadow(offset: .zero, blur: max(10.0, lineWidth * 2.8), color: color.withAlphaComponent(0.90).cgColor)
            path.lineWidth = lineWidth * 1.45
            color.withAlphaComponent(0.55).setStroke()
            path.stroke()
            cgCtx.restoreGState()

            path.lineWidth = lineWidth * 0.92
            color.withAlphaComponent(0.98).setStroke()
            path.stroke()

            path.lineWidth = max(1.2, lineWidth * 0.35)
            UIColor.white.withAlphaComponent(0.85).setStroke()
            path.stroke()

        case .pencil:
            let baseW = max(1.6, lineWidth * 0.78)
            path.lineCapStyle = .round
            path.lineJoinStyle = .round
            // Soft outer graphite tooth
            path.lineWidth = baseW * 1.35
            color.withAlphaComponent(0.28).setStroke()
            path.stroke()
            // Textured dotted graphite core
            let grainPath = path.copy() as? UIBezierPath ?? path
            let grainPattern: [CGFloat] = [max(2.0, baseW * 0.9), max(1.0, baseW * 0.45)]
            grainPath.setLineDash(grainPattern, count: grainPattern.count, phase: 0.0)
            grainPath.lineWidth = baseW
            color.withAlphaComponent(0.84).setStroke()
            grainPath.stroke()

        case .airbrush:
            path.lineCapStyle = .round
            path.lineJoinStyle = .round
            let softW = max(10.0, lineWidth * 2.0)
            cgCtx.saveGState()
            cgCtx.setShadow(offset: .zero, blur: softW * 0.75, color: color.withAlphaComponent(0.55).cgColor)
            path.lineWidth = softW
            color.withAlphaComponent(0.20).setStroke()
            path.stroke()
            cgCtx.restoreGState()

            path.lineWidth = softW * 0.55
            color.withAlphaComponent(0.32).setStroke()
            path.stroke()

        case .calligraphy:
            // Angled chisel-nib twin pass for vector shapes
            path.lineCapStyle = .square
            path.lineJoinStyle = .bevel
            path.lineWidth = max(2.5, lineWidth * 1.15)
            color.withAlphaComponent(0.94).setStroke()
            path.stroke()

            cgCtx.saveGState()
            cgCtx.translateBy(x: max(1.0, lineWidth * 0.25), y: -max(1.0, lineWidth * 0.25))
            path.lineWidth = max(1.4, lineWidth * 0.55)
            color.withAlphaComponent(0.70).setStroke()
            path.stroke()
            cgCtx.restoreGState()

        case .eraser:
            path.lineCapStyle = .round
            path.lineJoinStyle = .round
            path.lineWidth = max(10.0, lineWidth * 1.8)
            cgCtx.setBlendMode(.clear)
            UIColor.clear.setStroke()
            path.stroke()

        case .marker:
            path.lineCapStyle = .round
            path.lineJoinStyle = .round
            path.lineWidth = lineWidth
            color.withAlphaComponent(0.94).setStroke()
            path.stroke()
        }
        cgCtx.restoreGState()
    }

    // MARK: - Phase 3 Rich Primitives (`callout`, `bracket`/`brace`, `badge_icon`)

    private static func drawCalloutBubble(
        _ dict: [String: Any],
        in cgCtx: CGContext,
        imageSize: CGSize,
        accentColor: UIColor,
        lineWidth: CGFloat,
        shapeAlias: String,
        gradientColors: [UIColor],
        isRadial: Bool
    ) -> Bool {
        let title = firstString(in: dict, keys: ["title", "header"])
        let body = firstString(in: dict, keys: ["text", "content", "label"])
            .replacingOccurrences(of: "\\n", with: "\n")
        guard !title.isEmpty || !body.isEmpty else { return false }

        let boxRect: CGRect
        if let parsed = parseBoxFromParams(dict, imageSize: imageSize) {
            boxRect = parsed
        } else {
            let xRaw = firstDouble(in: dict, keys: ["x", "x1"]) ?? 220.0
            let yRaw = firstDouble(in: dict, keys: ["y", "y1"]) ?? 160.0
            let wRaw = firstDouble(in: dict, keys: ["width", "w"]) ?? 340.0
            let hRaw = firstDouble(in: dict, keys: ["height", "h"]) ?? 140.0
            let origin = normalizedPoint(x: xRaw, y: yRaw, imageSize: imageSize)
            let wPx = max(100.0, CGFloat(wRaw > 1.0 ? (wRaw / 1000.0) : wRaw) * imageSize.width)
            let hPx = max(60.0, CGFloat(hRaw > 1.0 ? (hRaw / 1000.0) : hRaw) * imageSize.height)
            boxRect = CGRect(
                x: max(8.0, min(imageSize.width - wPx - 8.0, origin.x)),
                y: max(8.0, min(imageSize.height - hPx - 8.0, origin.y)),
                width: wPx,
                height: hPx
            )
        }

        let tailPt: CGPoint
        if let tailArr = dict["tail"] as? [Any], tailArr.count >= 2,
           let tx = asDouble(tailArr[0]), let ty = asDouble(tailArr[1]) {
            tailPt = normalizedPoint(x: tx, y: ty, imageSize: imageSize)
        } else if let tx = firstDouble(in: dict, keys: ["tail_x", "tx"]),
                  let ty = firstDouble(in: dict, keys: ["tail_y", "ty"]) {
            tailPt = normalizedPoint(x: tx, y: ty, imageSize: imageSize)
        } else {
            tailPt = CGPoint(x: boxRect.midX, y: min(imageSize.height - 8.0, boxRect.maxY + 36.0))
        }

        let styleRaw = firstString(in: dict, keys: ["callout_style", "bubble_style", "style"]).lowercased()
        let isThought = (shapeAlias == "thought_bubble" || styleRaw == "thought")
        let cornerR = CGFloat(clampDouble(firstDouble(in: dict, keys: ["corner_radius", "cornerRadius"]) ?? 16.0, min: 6.0, max: 32.0))

        cgCtx.saveGState()
        let bubblePath = UIBezierPath(roundedRect: boxRect, cornerRadius: cornerR)

        if isThought {
            // Draw 3 descending circular thought dots from bubble edge to tailPt
            let anchor = CGPoint(
                x: max(boxRect.minX + 16.0, min(boxRect.maxX - 16.0, tailPt.x)),
                y: tailPt.y >= boxRect.midY ? boxRect.maxY : boxRect.minY
            )
            let dotFracs: [(CGFloat, CGFloat)] = [(0.25, 7.5), (0.58, 5.2), (0.88, 3.4)]
            for (f, rad) in dotFracs {
                let cx = anchor.x + (tailPt.x - anchor.x) * f
                let cy = anchor.y + (tailPt.y - anchor.y) * f
                let dot = UIBezierPath(ovalIn: CGRect(x: cx - rad, y: cy - rad, width: rad * 2.0, height: rad * 2.0))
                UIColor(red: 0.04, green: 0.06, blue: 0.11, alpha: 0.92).setFill()
                dot.fill()
                accentColor.withAlphaComponent(0.90).setStroke()
                dot.lineWidth = max(1.4, lineWidth * 0.45)
                dot.stroke()
            }
        } else {
            // Pointed speech tail from closest horizontal edge
            let anchorX = max(boxRect.minX + 22.0, min(boxRect.maxX - 22.0, tailPt.x))
            let anchorY: CGFloat = tailPt.y >= boxRect.midY ? (boxRect.maxY - 2.0) : (boxRect.minY + 2.0)
            let baseHalfW = min(14.0, boxRect.width * 0.14)
            let tailPath = UIBezierPath()
            tailPath.move(to: CGPoint(x: anchorX - baseHalfW, y: anchorY))
            tailPath.addLine(to: tailPt)
            tailPath.addLine(to: CGPoint(x: anchorX + baseHalfW, y: anchorY))
            tailPath.close()
            UIColor(red: 0.04, green: 0.06, blue: 0.11, alpha: 0.92).setFill()
            tailPath.fill()
            accentColor.withAlphaComponent(0.90).setStroke()
            tailPath.lineWidth = max(1.8, lineWidth * 0.55)
            tailPath.lineJoinStyle = .round
            tailPath.stroke()
        }

        if gradientColors.count >= 2 {
            fillShapePath(bubblePath, in: cgCtx, color: accentColor, brush: .marker, gradientColors: gradientColors, isRadial: isRadial)
        } else {
            UIColor(red: 0.04, green: 0.06, blue: 0.11, alpha: 0.92).setFill()
            bubblePath.fill()
        }
        accentColor.withAlphaComponent(0.92).setStroke()
        bubblePath.lineWidth = max(1.8, lineWidth * 0.55)
        bubblePath.stroke()

        // Wrapped text inside callout
        let dimScale = Double(max(imageSize.width, imageSize.height)) / 700.0
        let fontRaw = firstDouble(in: dict, keys: ["font_size", "text_size", "size"]) ?? 15.0
        let bodyFontSize = CGFloat(clampDouble(fontRaw * max(0.85, min(1.9, dimScale)), min: 11.0, max: 44.0))
        let padX: CGFloat = 12.0
        let padY: CGFloat = 8.0
        let innerRect = boxRect.insetBy(dx: padX, dy: padY)
        let para = NSMutableParagraphStyle()
        para.alignment = .left
        para.lineBreakMode = .byWordWrapping
        let combined = title.isEmpty ? body : (body.isEmpty ? title : "\(title)\n\(body)")
        let attrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: bodyFontSize, weight: .semibold),
            .foregroundColor: UIColor.white.withAlphaComponent(0.96),
            .paragraphStyle: para
        ]
        NSString(string: combined).draw(in: innerRect, withAttributes: attrs)
        cgCtx.restoreGState()
        return true
    }

    private static func drawBracketOrBrace(
        _ dict: [String: Any],
        in cgCtx: CGContext,
        imageSize: CGSize,
        color: UIColor,
        brush: DrawBrush,
        lineWidth: CGFloat,
        dashed: Bool,
        shapeAlias: String,
        label: String
    ) -> Bool {
        guard let (p1, p2) = parseEndpoints(dict, imageSize: imageSize) else { return false }
        let dx = p2.x - p1.x
        let dy = p2.y - p1.y
        let span = hypot(dx, dy)
        guard span >= 8.0 else { return false }

        let styleRaw = firstString(in: dict, keys: ["brace_style", "bracket_style", "style"]).lowercased()
        let isSquare = (shapeAlias == "square_bracket" || styleRaw == "square")
        let sideRaw = firstString(in: dict, keys: ["side", "direction", "facing"]).lowercased()

        // Unit direction vector along span and outward normal vector
        let ux = dx / span
        let uy = dy / span
        var nx = -uy
        var ny = ux
        if sideRaw == "left" && nx > 0.0 { nx = -nx; ny = -ny }
        else if sideRaw == "right" && nx < 0.0 { nx = -nx; ny = -ny }
        else if sideRaw == "top" && ny > 0.0 { nx = -nx; ny = -ny }
        else if sideRaw == "bottom" && ny < 0.0 { nx = -nx; ny = -ny }

        let depth = max(12.0, min(36.0, span * 0.14))
        let mid = CGPoint(x: (p1.x + p2.x) * 0.5, y: (p1.y + p2.y) * 0.5)
        let tip = CGPoint(x: mid.x + nx * depth, y: mid.y + ny * depth)

        let path = UIBezierPath()
        if isSquare {
            let c1 = CGPoint(x: p1.x + nx * depth, y: p1.y + ny * depth)
            let c2 = CGPoint(x: p2.x + nx * depth, y: p2.y + ny * depth)
            path.move(to: p1)
            path.addLine(to: c1)
            path.addLine(to: c2)
            path.addLine(to: p2)
        } else {
            // Smooth curly brace with two symmetric S-curves meeting at `tip`
            let halfDepth = depth * 0.52
            let q1 = CGPoint(x: p1.x + ux * (span * 0.25) + nx * halfDepth, y: p1.y + uy * (span * 0.25) + ny * halfDepth)
            let q2 = CGPoint(x: p1.x + ux * (span * 0.75) + nx * halfDepth, y: p1.y + uy * (span * 0.75) + ny * halfDepth)
            let c1 = CGPoint(x: p1.x + nx * halfDepth, y: p1.y + ny * halfDepth)
            let c2 = CGPoint(x: mid.x + nx * halfDepth, y: mid.y + ny * halfDepth)
            let c3 = CGPoint(x: p2.x + nx * halfDepth, y: p2.y + ny * halfDepth)
            path.move(to: p1)
            path.addQuadCurve(to: q1, controlPoint: c1)
            path.addQuadCurve(to: tip, controlPoint: c2)
            path.addQuadCurve(to: q2, controlPoint: c2)
            path.addQuadCurve(to: p2, controlPoint: c3)
        }

        strokeAndFillPath(path, in: cgCtx, color: color, brush: brush, lineWidth: lineWidth, fill: false, dashed: dashed)
        if !label.isEmpty {
            let lblPos = CGPoint(x: tip.x + nx * 24.0, y: tip.y + ny * 24.0)
            drawBadgeLabel(label, at: lblPos, color: color, imageSize: imageSize)
        }
        return true
    }

    private static func drawBadgeIconStamp(
        _ dict: [String: Any],
        in cgCtx: CGContext,
        imageSize: CGSize,
        color: UIColor,
        label: String
    ) -> Bool {
        let xRaw = firstDouble(in: dict, keys: ["x", "cx", "x1"]) ?? 500.0
        let yRaw = firstDouble(in: dict, keys: ["y", "cy", "y1"]) ?? 500.0
        let center = normalizedPoint(x: xRaw, y: yRaw, imageSize: imageSize)
        let radRaw = firstDouble(in: dict, keys: ["radius", "r", "size"]) ?? 26.0
        let rScale: Double = radRaw > 1.0 ? 1000.0 : 1.0
        let minDim = min(imageSize.width, imageSize.height)
        let radius = max(14.0, min(64.0, CGFloat(abs(radRaw) / rScale) * minDim))
        let rawIcon = firstString(in: dict, keys: ["icon", "badge_icon", "symbol", "name", "text"]).lowercased()
        let iconKey: String
        switch rawIcon {
        case "cross", "x", "error", "wrong": iconKey = "cross"
        case "warning", "warn", "alert", "!": iconKey = "warning"
        case "star", "favorite": iconKey = "star"
        case "pin", "location": iconKey = "pin"
        case "1", "2", "3", "4", "5", "6", "7", "8", "9": iconKey = rawIcon
        default: iconKey = "check"
        }

        cgCtx.saveGState()
        switch iconKey {
        case "warning":
            let tri = UIBezierPath()
            tri.move(to: CGPoint(x: center.x, y: center.y - radius))
            tri.addLine(to: CGPoint(x: center.x + radius * 0.96, y: center.y + radius * 0.82))
            tri.addLine(to: CGPoint(x: center.x - radius * 0.96, y: center.y + radius * 0.82))
            tri.close()
            color.withAlphaComponent(0.94).setFill()
            tri.fill()
            UIColor.white.withAlphaComponent(0.92).setStroke()
            tri.lineWidth = max(1.8, radius * 0.10)
            tri.lineJoinStyle = .round
            tri.stroke()

            let ex = UIBezierPath()
            ex.move(to: CGPoint(x: center.x, y: center.y - radius * 0.35))
            ex.addLine(to: CGPoint(x: center.x, y: center.y + radius * 0.22))
            UIColor.black.setStroke()
            ex.lineWidth = max(2.2, radius * 0.16)
            ex.lineCapStyle = .round
            ex.stroke()
            let dotR = max(1.8, radius * 0.10)
            UIColor.black.setFill()
            UIBezierPath(ovalIn: CGRect(x: center.x - dotR, y: center.y + radius * 0.42 - dotR, width: dotR * 2.0, height: dotR * 2.0)).fill()

        case "pin":
            let pin = UIBezierPath()
            let topCenter = CGPoint(x: center.x, y: center.y - radius * 0.30)
            let headR = radius * 0.65
            pin.addArc(withCenter: topCenter, radius: headR, startAngle: CGFloat.pi * 0.82, endAngle: CGFloat.pi * 0.18, clockwise: true)
            pin.addLine(to: CGPoint(x: center.x, y: center.y + radius))
            pin.close()
            color.withAlphaComponent(0.95).setFill()
            pin.fill()
            UIColor.white.withAlphaComponent(0.90).setStroke()
            pin.lineWidth = max(1.6, radius * 0.09)
            pin.stroke()
            let holeR = headR * 0.38
            UIColor.white.setFill()
            UIBezierPath(ovalIn: CGRect(x: topCenter.x - holeR, y: topCenter.y - holeR, width: holeR * 2.0, height: holeR * 2.0)).fill()

        case "star":
            let bg = UIBezierPath(ovalIn: CGRect(x: center.x - radius, y: center.y - radius, width: radius * 2.0, height: radius * 2.0))
            UIColor(red: 0.05, green: 0.07, blue: 0.12, alpha: 0.90).setFill()
            bg.fill()
            color.withAlphaComponent(0.92).setStroke()
            bg.lineWidth = max(1.8, radius * 0.10)
            bg.stroke()

            let starPath = UIBezierPath()
            let outerR = radius * 0.68
            let innerR = outerR * 0.44
            for i in 0..<10 {
                let ang = -CGFloat.pi * 0.5 + CGFloat(i) * CGFloat.pi / 5.0
                let rr = (i % 2 == 0) ? outerR : innerR
                let pt = CGPoint(x: center.x + rr * cos(ang), y: center.y + rr * sin(ang))
                if i == 0 { starPath.move(to: pt) } else { starPath.addLine(to: pt) }
            }
            starPath.close()
            color.setFill()
            starPath.fill()

        default:
            // Circular badge for check, cross, or numbered step 1..9
            let circle = UIBezierPath(ovalIn: CGRect(x: center.x - radius, y: center.y - radius, width: radius * 2.0, height: radius * 2.0))
            color.withAlphaComponent(0.94).setFill()
            circle.fill()
            UIColor.white.withAlphaComponent(0.92).setStroke()
            circle.lineWidth = max(1.8, radius * 0.10)
            circle.stroke()

            if iconKey == "check" {
                let ck = UIBezierPath()
                ck.move(to: CGPoint(x: center.x - radius * 0.42, y: center.y + radius * 0.04))
                ck.addLine(to: CGPoint(x: center.x - radius * 0.10, y: center.y + radius * 0.36))
                ck.addLine(to: CGPoint(x: center.x + radius * 0.46, y: center.y - radius * 0.30))
                UIColor.white.setStroke()
                ck.lineWidth = max(2.4, radius * 0.16)
                ck.lineCapStyle = .round
                ck.lineJoinStyle = .round
                ck.stroke()
            } else if iconKey == "cross" {
                let cr = UIBezierPath()
                let off = radius * 0.36
                cr.move(to: CGPoint(x: center.x - off, y: center.y - off))
                cr.addLine(to: CGPoint(x: center.x + off, y: center.y + off))
                cr.move(to: CGPoint(x: center.x + off, y: center.y - off))
                cr.addLine(to: CGPoint(x: center.x - off, y: center.y + off))
                UIColor.white.setStroke()
                cr.lineWidth = max(2.4, radius * 0.16)
                cr.lineCapStyle = .round
                cr.stroke()
            } else {
                let attrs: [NSAttributedString.Key: Any] = [
                    .font: UIFont.systemFont(ofSize: radius * 1.12, weight: .heavy),
                    .foregroundColor: UIColor.white
                ]
                let ns = NSString(string: iconKey)
                let sz = ns.size(withAttributes: attrs)
                ns.draw(at: CGPoint(x: center.x - sz.width * 0.5, y: center.y - sz.height * 0.5), withAttributes: attrs)
            }
        }

        if !label.isEmpty && label.lowercased() != iconKey {
            drawBadgeLabel(label, at: CGPoint(x: center.x, y: min(imageSize.height - 18.0, center.y + radius + 16.0)), color: color, imageSize: imageSize)
        }
        cgCtx.restoreGState()
        return true
    }

    private static func drawBadgeLabel(
        _ text: String,
        at center: CGPoint,
        color: UIColor,
        imageSize: CGSize,
        explicitFontSize: CGFloat? = nil
    ) {
        let fontSize = explicitFontSize ?? CGFloat(max(13.0, min(28.0, Double(imageSize.width) * 0.026)))
        let attrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: fontSize, weight: .bold),
            .foregroundColor: UIColor.white
        ]
        let nsStr = NSString(string: text)
        let textSize = nsStr.size(withAttributes: attrs)
        let padX: CGFloat = max(8.0, fontSize * 0.55)
        let padY: CGFloat = max(5.0, fontSize * 0.30)
        let boxW = textSize.width + padX * 2.0
        let boxH = textSize.height + padY * 2.0
        let clampedX = max(6.0, min(imageSize.width - boxW - 6.0, center.x - boxW * 0.5))
        let clampedY = max(6.0, min(imageSize.height - boxH - 6.0, center.y - boxH * 0.5))
        let pillRect = CGRect(x: clampedX, y: clampedY, width: boxW, height: boxH)

        let path = UIBezierPath(roundedRect: pillRect, cornerRadius: min(12.0, boxH * 0.35))
        UIColor(red: 0.04, green: 0.06, blue: 0.10, alpha: 0.90).setFill()
        path.fill()
        color.withAlphaComponent(0.85).setStroke()
        path.lineWidth = 1.5
        path.stroke()

        nsStr.draw(at: CGPoint(x: pillRect.minX + padX, y: pillRect.minY + padY), withAttributes: attrs)
    }

    private static func drawTextBox(
        _ dict: [String: Any],
        in cgCtx: CGContext,
        imageSize: CGSize,
        defaultColorStr: String,
        shapeAlias: String
    ) -> Bool {
        let title = firstString(in: dict, keys: ["title", "header"])
        let body = firstString(in: dict, keys: ["text", "content", "body", "label"])
            .replacingOccurrences(of: "\\n", with: "\n")
        guard !title.isEmpty || !body.isEmpty else { return false }

        let styleRaw = firstString(in: dict, keys: ["box_style", "boxStyle", "style"])
        let boxStyle: TextBoxStyle
        if !styleRaw.isEmpty {
            boxStyle = TextBoxStyle.fromWire(styleRaw)
        } else if shapeAlias == "sticky" || shapeAlias == "sticky_note" {
            boxStyle = .sticky
        } else {
            boxStyle = .glass
        }

        let alignRaw = firstString(in: dict, keys: ["align", "text_align", "textAlign"]).lowercased()
        let textAlignment: NSTextAlignment
        switch alignRaw {
        case "center", "middle": textAlignment = .center
        case "right", "trailing": textAlignment = .right
        default: textAlignment = .left
        }

        let accentColor = parseColor(defaultColorStr, fallback: parseColor("amber"))
        let dimScale = Double(max(imageSize.width, imageSize.height)) / 700.0
        let fontRaw = firstDouble(in: dict, keys: ["font_size", "text_size", "size"]) ?? 16.0
        let bodyFontSize = CGFloat(clampDouble(fontRaw * max(0.85, min(2.0, dimScale)), min: 11.0, max: 56.0))
        let titleFontSize = max(10.0, bodyFontSize * 0.92)

        let boxOriginX: CGFloat
        let boxOriginY: CGFloat
        let boxWidth: CGFloat
        let minBoxHeight: CGFloat
        if let explicitRect = parseBoxFromParams(dict, imageSize: imageSize) {
            boxOriginX = explicitRect.minX
            boxOriginY = explicitRect.minY
            boxWidth = max(80.0, explicitRect.width)
            minBoxHeight = explicitRect.height
        } else {
            let xRaw = firstDouble(in: dict, keys: ["x", "x1"]) ?? 100.0
            let yRaw = firstDouble(in: dict, keys: ["y", "y1"]) ?? 100.0
            let wRaw = firstDouble(in: dict, keys: ["width", "w"]) ?? 380.0
            let hRaw = firstDouble(in: dict, keys: ["height", "h"]) ?? 0.0
            let pt = normalizedPoint(x: xRaw, y: yRaw, imageSize: imageSize)
            let wScale: Double = wRaw > 1.0 ? (wRaw / 1000.0) : wRaw
            let hScale: Double = hRaw > 1.0 ? (hRaw / 1000.0) : hRaw
            boxOriginX = pt.x
            boxOriginY = pt.y
            boxWidth = max(90.0, min(imageSize.width - 16.0, CGFloat(wScale) * imageSize.width))
            minBoxHeight = hScale > 0.0 ? CGFloat(hScale) * imageSize.height : 0.0
        }

        let padX: CGFloat = boxStyle == .transparent ? 4.0 : 12.0
        let padY: CGFloat = boxStyle == .transparent ? 3.0 : 10.0
        let innerW = max(40.0, boxWidth - padX * 2.0)

        let para = NSMutableParagraphStyle()
        para.alignment = textAlignment
        para.lineBreakMode = .byWordWrapping

        let bgColor: UIColor
        let borderColor: UIColor
        let borderW: CGFloat
        let titleColor: UIColor
        let bodyColor: UIColor

        switch boxStyle {
        case .paper:
            bgColor = UIColor.white.withAlphaComponent(0.95)
            borderColor = UIColor(red: 0.78, green: 0.82, blue: 0.88, alpha: 0.95)
            borderW = 1.2
            let darkInk = isDarkColor(accentColor) ? accentColor : UIColor(red: 0.06, green: 0.09, blue: 0.16, alpha: 1.0)
            titleColor = darkInk
            bodyColor = darkInk
        case .sticky:
            bgColor = UIColor(red: 0.996, green: 0.953, blue: 0.780, alpha: 0.95)
            borderColor = UIColor(red: 0.961, green: 0.620, blue: 0.043, alpha: 0.88)
            borderW = 1.4
            titleColor = UIColor(red: 0.573, green: 0.251, blue: 0.055, alpha: 1.0)
            bodyColor = UIColor(red: 0.12, green: 0.16, blue: 0.22, alpha: 1.0)
        case .transparent:
            bgColor = .clear
            borderColor = .clear
            borderW = 0.0
            titleColor = accentColor
            bodyColor = accentColor
        case .outline:
            bgColor = accentColor.withAlphaComponent(0.16)
            borderColor = accentColor.withAlphaComponent(0.92)
            borderW = 1.8
            titleColor = accentColor
            bodyColor = UIColor.white.withAlphaComponent(0.96)
        case .glass:
            bgColor = UIColor(red: 0.04, green: 0.06, blue: 0.10, alpha: 0.90)
            borderColor = accentColor.withAlphaComponent(0.72)
            borderW = 1.4
            titleColor = accentColor
            bodyColor = UIColor.white.withAlphaComponent(0.95)
        }

        let titleAttrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: titleFontSize, weight: .bold),
            .foregroundColor: titleColor,
            .paragraphStyle: para
        ]
        let bodyAttrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: bodyFontSize, weight: boxStyle == .transparent ? .semibold : .medium),
            .foregroundColor: bodyColor,
            .paragraphStyle: para
        ]

        let titleMeasure: CGRect = title.isEmpty ? .zero : NSString(string: title).boundingRect(
            with: CGSize(width: innerW, height: imageSize.height),
            options: [.usesLineFragmentOrigin, .usesFontLeading],
            attributes: titleAttrs,
            context: nil
        )
        let bodyMeasure: CGRect = body.isEmpty ? .zero : NSString(string: body).boundingRect(
            with: CGSize(width: innerW, height: imageSize.height),
            options: [.usesLineFragmentOrigin, .usesFontLeading],
            attributes: bodyAttrs,
            context: nil
        )
        let gap: CGFloat = (!title.isEmpty && !body.isEmpty) ? 5.0 : 0.0
        let contentH = ceil(titleMeasure.height) + ceil(bodyMeasure.height) + gap + padY * 2.0
        let totalH = max(minBoxHeight, contentH)

        let clampedX = max(4.0, min(imageSize.width - boxWidth - 4.0, boxOriginX))
        let clampedY = max(4.0, min(imageSize.height - totalH - 4.0, boxOriginY))
        let boxRect = CGRect(x: clampedX, y: clampedY, width: boxWidth, height: totalH)

        let cornerR = CGFloat(clampDouble(firstDouble(in: dict, keys: ["corner_radius", "cornerRadius"]) ?? 10.0, min: 0.0, max: 32.0))
        cgCtx.saveGState()
        if boxStyle != .transparent {
            let boxPath = UIBezierPath(roundedRect: boxRect, cornerRadius: cornerR)
            bgColor.setFill()
            boxPath.fill()
            if borderW > 0.0 {
                borderColor.setStroke()
                boxPath.lineWidth = borderW
                boxPath.stroke()
            }
        }

        var cursorY = boxRect.minY + padY
        if !title.isEmpty {
            let h = ceil(titleMeasure.height) + 2.0
            NSString(string: title).draw(in: CGRect(x: boxRect.minX + padX, y: cursorY, width: innerW, height: h), withAttributes: titleAttrs)
            cursorY += h + gap
        }
        if !body.isEmpty {
            let h = ceil(bodyMeasure.height) + 2.0
            NSString(string: body).draw(in: CGRect(x: boxRect.minX + padX, y: cursorY, width: innerW, height: h), withAttributes: bodyAttrs)
        }
        cgCtx.restoreGState()
        return true
    }

    private static func buildSmoothPath(points: [CGPoint], closed: Bool) -> UIBezierPath {
        let path = UIBezierPath()
        guard let first = points.first else { return path }
        path.move(to: first)
        if points.count == 2 {
            path.addLine(to: points[1])
        } else {
            for idx in 1..<(points.count - 1) {
                let mid = CGPoint(
                    x: (points[idx].x + points[idx + 1].x) * 0.5,
                    y: (points[idx].y + points[idx + 1].y) * 0.5
                )
                path.addQuadCurve(to: mid, controlPoint: points[idx])
            }
            if let last = points.last {
                path.addLine(to: last)
            }
        }
        if closed {
            path.close()
        }
        return path
    }

    private static func renderOverImage(_ image: UIImage, drawBlock: (CGContext) -> Void) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = false
        let renderer = UIGraphicsImageRenderer(size: image.size, format: format)
        return renderer.image { ctx in
            image.draw(in: CGRect(origin: .zero, size: image.size))
            drawBlock(ctx.cgContext)
        }
    }

    // MARK: - Coordinate, Box & Color Parsing Helpers

    static func parseNormalizedBox(_ raw: Any?, imageSize: CGSize) -> CGRect? {
        guard let raw else { return nil }
        if let arr = raw as? [Any], arr.count >= 4 {
            let vals = arr.prefix(4).compactMap { asDouble($0) }
            guard vals.count == 4 else { return nil }
            let maxVal = max(max(abs(vals[0]), abs(vals[1])), max(abs(vals[2]), abs(vals[3])))
            let scale: Double = maxVal > 1.0 ? 1000.0 : 1.0
            let x1 = clampDouble(vals[0] / scale, min: 0.0, max: 1.0)
            let y1 = clampDouble(vals[1] / scale, min: 0.0, max: 1.0)
            let x2 = clampDouble(vals[2] / scale, min: 0.0, max: 1.0)
            let y2 = clampDouble(vals[3] / scale, min: 0.0, max: 1.0)
            let left = min(x1, x2)
            let right = max(x1, x2)
            let top = min(y1, y2)
            let bottom = max(y1, y2)
            let w = (right - left) * Double(imageSize.width)
            let h = (bottom - top) * Double(imageSize.height)
            guard w >= 2.0, h >= 2.0 else { return nil }
            return CGRect(
                x: CGFloat(left * Double(imageSize.width)),
                y: CGFloat(top * Double(imageSize.height)),
                width: CGFloat(w),
                height: CGFloat(h)
            )
        }
        if let str = raw as? String {
            let trimmed = str.trimmingCharacters(in: .whitespacesAndNewlines)
            if let data = trimmed.data(using: .utf8),
               let parsed = try? JSONSerialization.jsonObject(with: data) {
                return parseNormalizedBox(parsed, imageSize: imageSize)
            }
            let parts = trimmed
                .replacingOccurrences(of: "[", with: "")
                .replacingOccurrences(of: "]", with: "")
                .split(separator: ",")
                .compactMap { Double($0.trimmingCharacters(in: .whitespaces)) }
            if parts.count >= 4 {
                return parseNormalizedBox(parts, imageSize: imageSize)
            }
        }
        if let dict = raw as? [String: Any] {
            return parseBoxFromParams(dict, imageSize: imageSize)
        }
        return nil
    }

    private static func parseBoxFromParams(_ dict: [String: Any], imageSize: CGSize) -> CGRect? {
        if let boxRaw = dict["box"] {
            if let rect = parseNormalizedBox(boxRaw, imageSize: imageSize) { return rect }
        }
        if let regionRaw = dict["region_box"] {
            if let rect = parseNormalizedBox(regionRaw, imageSize: imageSize) { return rect }
        }
        if let rectRaw = dict["rect"] {
            if let rect = parseNormalizedBox(rectRaw, imageSize: imageSize) { return rect }
        }
        if let box2d = dict["box_2d"] as? [Any], box2d.count >= 4 {
            // Gemini box_2d convention is [ymin, xmin, ymax, xmax]
            let vals = box2d.prefix(4).compactMap { asDouble($0) }
            if vals.count == 4 {
                let reordered: [Double] = [vals[1], vals[0], vals[3], vals[2]]
                if let rect = parseNormalizedBox(reordered, imageSize: imageSize) { return rect }
            }
        }
        if let x1 = firstDouble(in: dict, keys: ["x1", "left"]),
           let y1 = firstDouble(in: dict, keys: ["y1", "top"]),
           let x2 = firstDouble(in: dict, keys: ["x2", "right"]),
           let y2 = firstDouble(in: dict, keys: ["y2", "bottom"]) {
            return parseNormalizedBox([x1, y1, x2, y2], imageSize: imageSize)
        }
        if let x = firstDouble(in: dict, keys: ["x"]),
           let y = firstDouble(in: dict, keys: ["y"]),
           let w = firstDouble(in: dict, keys: ["width", "w"]),
           let h = firstDouble(in: dict, keys: ["height", "h"]),
           w > 0.0, h > 0.0 {
            return parseNormalizedBox([x, y, x + w, y + h], imageSize: imageSize)
        }
        return nil
    }

    private static func parseOvalRect(_ dict: [String: Any], imageSize: CGSize, forceCircle: Bool) -> CGRect? {
        if let boxRect = parseBoxFromParams(dict, imageSize: imageSize) {
            if forceCircle {
                let side = min(boxRect.width, boxRect.height)
                return CGRect(x: boxRect.midX - side * 0.5, y: boxRect.midY - side * 0.5, width: side, height: side)
            }
            return boxRect
        }
        guard let cxRaw = firstDouble(in: dict, keys: ["cx", "x"]),
              let cyRaw = firstDouble(in: dict, keys: ["cy", "y"]) else {
            return nil
        }
        let center = normalizedPoint(x: cxRaw, y: cyRaw, imageSize: imageSize)
        let rRaw = firstDouble(in: dict, keys: ["r", "radius"])
        let rxRaw = firstDouble(in: dict, keys: ["rx", "radius_x"]) ?? rRaw ?? 80.0
        let ryRaw = firstDouble(in: dict, keys: ["ry", "radius_y"]) ?? rRaw ?? rxRaw

        let rxNorm = rxRaw > 1.0 ? (rxRaw / 1000.0) : rxRaw
        let ryNorm = ryRaw > 1.0 ? (ryRaw / 1000.0) : ryRaw
        let rxPx: CGFloat
        let ryPx: CGFloat
        if forceCircle && firstDouble(in: dict, keys: ["ry", "radius_y"]) == nil {
            let minDim = min(imageSize.width, imageSize.height)
            let rad = max(4.0, CGFloat(rxNorm) * minDim)
            rxPx = rad
            ryPx = rad
        } else {
            rxPx = max(4.0, CGFloat(rxNorm) * imageSize.width)
            ryPx = max(4.0, CGFloat(ryNorm) * imageSize.height)
        }
        return CGRect(x: center.x - rxPx, y: center.y - ryPx, width: rxPx * 2.0, height: ryPx * 2.0)
    }

    private static func parseEndpoints(_ dict: [String: Any], imageSize: CGSize) -> (CGPoint, CGPoint)? {
        if let x1 = firstDouble(in: dict, keys: ["x1", "from_x", "start_x"]),
           let y1 = firstDouble(in: dict, keys: ["y1", "from_y", "start_y"]),
           let x2 = firstDouble(in: dict, keys: ["x2", "to_x", "end_x"]),
           let y2 = firstDouble(in: dict, keys: ["y2", "to_y", "end_y"]) {
            let maxVal = max(max(abs(x1), abs(y1)), max(abs(x2), abs(y2)))
            let scale: Double = maxVal > 1.0 ? 1000.0 : 1.0
            let p1 = CGPoint(
                x: CGFloat(clampDouble(x1 / scale, min: 0.0, max: 1.0)) * imageSize.width,
                y: CGFloat(clampDouble(y1 / scale, min: 0.0, max: 1.0)) * imageSize.height
            )
            let p2 = CGPoint(
                x: CGFloat(clampDouble(x2 / scale, min: 0.0, max: 1.0)) * imageSize.width,
                y: CGFloat(clampDouble(y2 / scale, min: 0.0, max: 1.0)) * imageSize.height
            )
            return (p1, p2)
        }
        if let pts = dict["points"] as? [Any] {
            let parsed = parseNormalizedPoints(pts, imageSize: imageSize)
            if parsed.count >= 2, let first = parsed.first, let last = parsed.last {
                return (first, last)
            }
        }
        return nil
    }

    private static func parseNormalizedPoints(_ rawPoints: [Any], imageSize: CGSize) -> [CGPoint] {
        var pairs: [(Double, Double)] = []
        pairs.reserveCapacity(min(rawPoints.count, 512))
        for item in rawPoints.prefix(512) {
            if let arr = item as? [Any], arr.count >= 2,
               let x = asDouble(arr[0]), let y = asDouble(arr[1]) {
                pairs.append((x, y))
            } else if let dict = item as? [String: Any],
                      let x = firstDouble(in: dict, keys: ["x"]),
                      let y = firstDouble(in: dict, keys: ["y"]) {
                pairs.append((x, y))
            }
        }
        guard !pairs.isEmpty else { return [] }
        var maxCoord = 0.0
        for p in pairs {
            maxCoord = max(maxCoord, max(abs(p.0), abs(p.1)))
        }
        let scale: Double = maxCoord > 1.0 ? 1000.0 : 1.0
        return pairs.map { (pair: (Double, Double)) -> CGPoint in
            CGPoint(
                x: CGFloat(clampDouble(pair.0 / scale, min: 0.0, max: 1.0)) * imageSize.width,
                y: CGFloat(clampDouble(pair.1 / scale, min: 0.0, max: 1.0)) * imageSize.height
            )
        }
    }

    private static func normalizedPoint(x: Double, y: Double, imageSize: CGSize) -> CGPoint {
        let maxVal = max(abs(x), abs(y))
        let scale: Double = maxVal > 1.0 ? 1000.0 : 1.0
        return CGPoint(
            x: CGFloat(clampDouble(x / scale, min: 0.0, max: 1.0)) * imageSize.width,
            y: CGFloat(clampDouble(y / scale, min: 0.0, max: 1.0)) * imageSize.height
        )
    }

    static func parseColor(
        _ raw: String?,
        fallback: UIColor = UIColor(red: 0.941, green: 0.706, blue: 0.298, alpha: 1.0)
    ) -> UIColor {
        guard let raw else { return fallback }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return fallback }
        switch trimmed.lowercased() {
        case "amber", "gold", "theme":
            return UIColor(red: 0.941, green: 0.706, blue: 0.298, alpha: 1.0)
        case "cyan", "frost", "aqua":
            return UIColor(red: 0.320, green: 0.840, blue: 0.990, alpha: 1.0)
        case "emerald", "green":
            return UIColor(red: 0.204, green: 0.827, blue: 0.600, alpha: 1.0)
        case "red", "crimson":
            return UIColor(red: 0.973, green: 0.341, blue: 0.341, alpha: 1.0)
        case "yellow":
            return UIColor(red: 0.992, green: 0.878, blue: 0.278, alpha: 1.0)
        case "pink", "magenta":
            return UIColor(red: 0.957, green: 0.447, blue: 0.714, alpha: 1.0)
        case "orange":
            return UIColor(red: 0.976, green: 0.451, blue: 0.086, alpha: 1.0)
        case "purple", "violet":
            return UIColor(red: 0.659, green: 0.333, blue: 0.969, alpha: 1.0)
        case "white":
            return .white
        case "black":
            return UIColor(red: 0.059, green: 0.090, blue: 0.165, alpha: 1.0)
        case "navy":
            return UIColor(red: 0.118, green: 0.227, blue: 0.541, alpha: 1.0)
        case "blue":
            return UIColor(red: 0.145, green: 0.388, blue: 0.922, alpha: 1.0)
        case "gray", "grey":
            return UIColor(white: 0.55, alpha: 1.0)
        case "clear", "transparent":
            return .clear
        default:
            let cleaned = trimmed.hasPrefix("#") ? String(trimmed.dropFirst()) : trimmed
            let hexChars = CharacterSet(charactersIn: "0123456789abcdefABCDEF")
            guard cleaned.unicodeScalars.allSatisfy({ hexChars.contains($0) }) else {
                return fallback
            }
            if cleaned.count == 6, let val = UInt64(cleaned, radix: 16) {
                let r = CGFloat((val >> 16) & 0xFF) / 255.0
                let g = CGFloat((val >> 8) & 0xFF) / 255.0
                let b = CGFloat(val & 0xFF) / 255.0
                return UIColor(red: r, green: g, blue: b, alpha: 1.0)
            }
            if cleaned.count == 3, let val = UInt64(cleaned, radix: 16) {
                let r = CGFloat(((val >> 8) & 0xF) * 17) / 255.0
                let g = CGFloat(((val >> 4) & 0xF) * 17) / 255.0
                let b = CGFloat((val & 0xF) * 17) / 255.0
                return UIColor(red: r, green: g, blue: b, alpha: 1.0)
            }
            if cleaned.count == 8, let val = UInt64(cleaned, radix: 16) {
                let r = CGFloat((val >> 24) & 0xFF) / 255.0
                let g = CGFloat((val >> 16) & 0xFF) / 255.0
                let b = CGFloat((val >> 8) & 0xFF) / 255.0
                let a = CGFloat(val & 0xFF) / 255.0
                return UIColor(red: r, green: g, blue: b, alpha: a)
            }
            return fallback
        }
    }

    private static func isDarkColor(_ color: UIColor) -> Bool {
        var r: CGFloat = 0.0
        var g: CGFloat = 0.0
        var b: CGFloat = 0.0
        var a: CGFloat = 0.0
        guard color.getRed(&r, green: &g, blue: &b, alpha: &a) else { return false }
        let lum = 0.299 * Double(r) + 0.587 * Double(g) + 0.114 * Double(b)
        return lum < 0.55
    }

    // MARK: - Typed Dictionary Extraction Helpers (Swift 5.9 Safe)

    static func firstString(in dict: [String: Any], keys: [String]) -> String {
        for key in keys {
            if let s = dict[key] as? String {
                let trimmed = s.trimmingCharacters(in: .whitespacesAndNewlines)
                if !trimmed.isEmpty {
                    return trimmed
                }
            }
        }
        return ""
    }

    static func firstDouble(in dict: [String: Any], keys: [String]) -> Double? {
        for key in keys {
            if let val = asDouble(dict[key]) {
                return val
            }
        }
        return nil
    }

    static func firstBool(in dict: [String: Any], keys: [String]) -> Bool? {
        for key in keys {
            guard let raw = dict[key] else { continue }
            if let b = raw as? Bool { return b }
            if let n = raw as? NSNumber { return n.intValue != 0 }
            if let s = raw as? String {
                let lower = s.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                if ["true", "1", "yes"].contains(lower) { return true }
                if ["false", "0", "no"].contains(lower) { return false }
            }
        }
        return nil
    }

    static func asDouble(_ raw: Any?) -> Double? {
        guard let raw else { return nil }
        if let d = raw as? Double { return d.isFinite ? d : nil }
        if let f = raw as? Float { return f.isFinite ? Double(f) : nil }
        if let i = raw as? Int { return Double(i) }
        if let n = raw as? NSNumber {
            let v = n.doubleValue
            return v.isFinite ? v : nil
        }
        if let s = raw as? String {
            let trimmed = s.trimmingCharacters(in: .whitespacesAndNewlines)
            if let v = Double(trimmed), v.isFinite {
                return v
            }
        }
        return nil
    }

    static func clampDouble(_ value: Double, min lo: Double, max hi: Double) -> Double {
        Swift.max(lo, Swift.min(hi, value))
    }
}

private extension Array {
    subscript(safe index: Int) -> Element? {
        indices.contains(index) ? self[index] : nil
    }
}
