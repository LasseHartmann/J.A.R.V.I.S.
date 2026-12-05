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
    }
}

/// Result returned after applying one or more edit operations to a `UIImage`.
struct ImageCanvasApplyResult {
    let image: UIImage
    let applied: [String]
    let skipped: [String]
}

/// Pure CoreImage + CoreGraphics / UIKit image editing engine for J.A.R.V.I.S. v5.9.0.
/// Supports 25+ geometry, tone, filter, privacy-region, caption, and vector/freehand drawing ops.
enum ImageCanvasEngine {
    static let maxWorkingDimension: CGFloat = 1600.0
    static let maxUndoSteps: Int = 20
    static let maxOperationsPerCall: Int = 64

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

    /// Encodes a resized JPEG (<= 1280px) suitable for Gemini 4 Vision inspection & Vision-guided editing.
    static func encodeForVision(_ image: UIImage, maxDim: CGFloat = 1280.0) -> Data? {
        let resized = normalizeWorkingImage(image, maxDim: maxDim)
        return resized.jpegData(compressionQuality: 0.82)
    }

    static func pixelSize(of image: UIImage) -> (width: Int, height: Int) {
        if let cg = image.cgImage {
            return (max(1, cg.width), max(1, cg.height))
        }
        let w = max(1, Int((image.size.width * image.scale).rounded()))
        let h = max(1, Int((image.size.height * image.scale).rounded()))
        return (w, h)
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
        "circle", "ellipse", "oval", "text", "label", "textbox", "text_box", "sticky", "note"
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

    @discardableResult
    private static func drawSingleShape(
        _ dict: [String: Any],
        in cgCtx: CGContext,
        imageSize: CGSize,
        defaultBrush: DrawBrush,
        defaultColorStr: String
    ) -> Bool {
        let rawShape = firstString(in: dict, keys: ["shape", "type", "kind", "op"])
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")

        let shapeType: String
        if rawShape == "draw" || rawShape == "annotate" || rawShape == "markup" || rawShape.isEmpty {
            if dict["points"] != nil {
                shapeType = "freehand"
            } else if !firstString(in: dict, keys: ["box_style", "boxStyle"]).isEmpty {
                shapeType = "textbox"
            } else if !firstString(in: dict, keys: ["text"]).isEmpty && dict["x2"] == nil && dict["box"] == nil {
                shapeType = "text"
            } else {
                shapeType = "rect"
            }
        } else {
            shapeType = rawShape
        }

        let brushStr = firstString(in: dict, keys: ["brush", "brush_style"])
        let brush = brushStr.isEmpty ? defaultBrush : DrawBrush.fromWire(brushStr)

        let colorRaw = firstString(in: dict, keys: ["color", "stroke", "stroke_color", "accent_color"])
        let resolvedColorStr = colorRaw.isEmpty ? (defaultColorStr.isEmpty ? "amber" : defaultColorStr) : colorRaw
        let baseColor = parseColor(resolvedColorStr, fallback: parseColor("amber"))

        let dimScale = Double(max(imageSize.width, imageSize.height)) / 700.0
        let rawStroke = firstDouble(in: dict, keys: ["stroke_width", "strokeWidth", "thickness", "line_width"])
            ?? brush.defaultStrokeWidth
        let baseStrokeWidth = CGFloat(max(1.5, rawStroke * max(0.75, min(2.4, dimScale))))

        let fill = firstBool(in: dict, keys: ["fill", "filled"]) ?? false
        let dashed = firstBool(in: dict, keys: ["dashed", "dash"]) ?? false
        let closed = firstBool(in: dict, keys: ["closed", "close"]) ?? false
        let label = firstString(in: dict, keys: ["label"])

        switch shapeType {
        case "freehand", "stroke", "polyline", "sketch":
            guard let rawPoints = dict["points"] as? [Any] else { return false }
            let pts = parseNormalizedPoints(rawPoints, imageSize: imageSize)
            guard pts.count >= 2 else { return false }
            let path = buildSmoothPath(points: pts, closed: closed)
            strokeAndFillPath(path, in: cgCtx, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, fill: fill, dashed: dashed)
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
            let angle = atan2(tanY, tanX)
            let headLen = max(14.0, baseStrokeWidth * 3.2)
            let spread: CGFloat = 0.46
            let leftWing = CGPoint(
                x: p2.x - headLen * cos(angle - spread),
                y: p2.y - headLen * sin(angle - spread)
            )
            let rightWing = CGPoint(
                x: p2.x - headLen * cos(angle + spread),
                y: p2.y - headLen * sin(angle + spread)
            )
            let headPath = UIBezierPath()
            headPath.move(to: leftWing)
            headPath.addLine(to: p2)
            headPath.addLine(to: rightWing)
            strokeAndFillPath(headPath, in: cgCtx, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, fill: false, dashed: false)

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
            let path = UIBezierPath(rect: rect)
            strokeAndFillPath(path, in: cgCtx, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, fill: fill, dashed: dashed)
            if !label.isEmpty {
                drawBadgeLabel(label, at: CGPoint(x: rect.midX, y: max(18.0, rect.minY - 14.0)), color: baseColor, imageSize: imageSize)
            }
            return true

        case "rounded_rect", "roundedrect":
            guard let rect = parseBoxFromParams(dict, imageSize: imageSize) else { return false }
            let cornerR = CGFloat(clampDouble(firstDouble(in: dict, keys: ["corner_radius", "cornerRadius", "radius"]) ?? 14.0, min: 0.0, max: 80.0))
            let path = UIBezierPath(roundedRect: rect, cornerRadius: cornerR)
            strokeAndFillPath(path, in: cgCtx, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, fill: fill, dashed: dashed)
            if !label.isEmpty {
                drawBadgeLabel(label, at: CGPoint(x: rect.midX, y: max(18.0, rect.minY - 14.0)), color: baseColor, imageSize: imageSize)
            }
            return true

        case "circle", "ellipse", "oval", "ring":
            guard let ovalRect = parseOvalRect(dict, imageSize: imageSize, forceCircle: shapeType == "circle") else {
                return false
            }
            let path = UIBezierPath(ovalIn: ovalRect)
            strokeAndFillPath(path, in: cgCtx, color: baseColor, brush: brush, lineWidth: baseStrokeWidth, fill: fill, dashed: dashed)
            if !label.isEmpty {
                drawBadgeLabel(label, at: CGPoint(x: ovalRect.midX, y: max(18.0, ovalRect.minY - 14.0)), color: baseColor, imageSize: imageSize)
            }
            return true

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

    private static func strokeAndFillPath(
        _ path: UIBezierPath,
        in cgCtx: CGContext,
        color: UIColor,
        brush: DrawBrush,
        lineWidth: CGFloat,
        fill: Bool,
        dashed: Bool
    ) {
        cgCtx.saveGState()
        if dashed {
            let pattern: [CGFloat] = [max(8.0, lineWidth * 2.2), max(5.0, lineWidth * 1.4)]
            path.setLineDash(pattern, count: pattern.count, phase: 0.0)
        }

        switch brush {
        case .highlighter:
            let wideW = max(12.0, lineWidth * 2.4)
            path.lineCapStyle = .butt
            path.lineJoinStyle = .round
            path.lineWidth = wideW
            if fill {
                color.withAlphaComponent(0.28).setFill()
                path.fill()
            }
            color.withAlphaComponent(0.38).setStroke()
            path.stroke()

        case .pen:
            let thinW = max(1.5, lineWidth * 0.72)
            path.lineCapStyle = .round
            path.lineJoinStyle = .round
            path.lineWidth = thinW
            if fill {
                color.withAlphaComponent(0.22).setFill()
                path.fill()
            }
            color.withAlphaComponent(1.0).setStroke()
            path.stroke()

        case .neon:
            path.lineCapStyle = .round
            path.lineJoinStyle = .round
            if fill {
                color.withAlphaComponent(0.18).setFill()
                path.fill()
            }
            // Outer glow halo
            cgCtx.saveGState()
            cgCtx.setShadow(offset: .zero, blur: max(10.0, lineWidth * 2.8), color: color.withAlphaComponent(0.90).cgColor)
            path.lineWidth = lineWidth * 1.45
            color.withAlphaComponent(0.55).setStroke()
            path.stroke()
            cgCtx.restoreGState()

            // Vivid core
            path.lineWidth = lineWidth * 0.92
            color.withAlphaComponent(0.98).setStroke()
            path.stroke()

            // Crisp bright inner laser center
            path.lineWidth = max(1.2, lineWidth * 0.35)
            UIColor.white.withAlphaComponent(0.85).setStroke()
            path.stroke()

        case .marker:
            path.lineCapStyle = .round
            path.lineJoinStyle = .round
            path.lineWidth = lineWidth
            if fill {
                color.withAlphaComponent(0.26).setFill()
                path.fill()
            }
            color.withAlphaComponent(0.94).setStroke()
            path.stroke()
        }
        cgCtx.restoreGState()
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
