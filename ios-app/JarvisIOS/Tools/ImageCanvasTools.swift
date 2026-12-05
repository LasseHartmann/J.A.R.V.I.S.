import Foundation
import UIKit

/// Bridging callback target for `UIImageWriteToSavedPhotosAlbum` returning an async `(Bool, String)` result.
private final class PhotoAlbumSaveBridge: NSObject {
    private var continuation: CheckedContinuation<(Bool, String), Never>?
    private var retainedSelf: PhotoAlbumSaveBridge?

    @MainActor
    static func save(_ image: UIImage) async -> (Bool, String) {
        await withCheckedContinuation { (cont: CheckedContinuation<(Bool, String), Never>) in
            let bridge = PhotoAlbumSaveBridge()
            bridge.continuation = cont
            bridge.retainedSelf = bridge
            UIImageWriteToSavedPhotosAlbum(
                image,
                bridge,
                #selector(PhotoAlbumSaveBridge.image(_:didFinishSavingWithError:contextInfo:)),
                nil
            )
        }
    }

    @objc
    private func image(
        _ image: UIImage,
        didFinishSavingWithError error: Error?,
        contextInfo: UnsafeRawPointer?
    ) {
        let cont = continuation
        continuation = nil
        retainedSelf = nil
        if let err = error {
            cont?.resume(returning: (false, "Could not save photo: \(err.localizedDescription)"))
        } else {
            cont?.resume(returning: (true, "Saved edited image to Photos."))
        }
    }
}

/// MainActor observable state store owning the active floating movable & resizable image canvas,
/// 20-step compact Undo/Redo history stack, Reset to Original, Photos export, and active-window capture.
@MainActor
final class ImageCanvasStore: ObservableObject {
    @Published var session: ImageCanvasSessionState? = nil
    @Published var isTemporarilyHiddenForCapture: Bool = false
    @Published var statusToast: String = ""

    private(set) var workspaceSize: CGSize = CGSize(width: 430.0, height: 860.0)

    private var originalSnapshot: Data? = nil
    private var undoStack: [Data] = []
    private var redoStack: [Data] = []
    private var toastTask: Task<Void, Never>? = nil

    init() {}

    // MARK: - Workspace Geometry & Status Toast

    func updateWorkspaceSize(_ size: CGSize) {
        guard size.width >= 100.0, size.height >= 100.0 else { return }
        let changed = abs(workspaceSize.width - size.width) > 1.0 || abs(workspaceSize.height - size.height) > 1.0
        guard changed else { return }
        workspaceSize = size
        if var current = session {
            current.bounds = ImageCanvasEngine.clampWindowBounds(
                current.bounds,
                workspaceWidth: Double(size.width),
                workspaceHeight: Double(size.height)
            )
            session = current
        }
    }

    func showStatusToast(_ message: String) {
        toastTask?.cancel()
        statusToast = message
        guard !message.isEmpty else { return }
        toastTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 2_600_000_000)
            guard !Task.isCancelled else { return }
            self?.statusToast = ""
        }
    }

    // MARK: - Open, Edit, Draw & History Stack

    @discardableResult
    func openImage(
        _ image: UIImage,
        title: String = "Image Canvas",
        source: String = "camera",
        cameraLens: String = "back",
        position: String? = nil,
        width: Double? = nil,
        height: Double? = nil,
        windowId: String? = nil
    ) -> ImageCanvasSessionState {
        let normalized = ImageCanvasEngine.normalizeWorkingImage(image, maxDim: ImageCanvasEngine.maxWorkingDimension)
        let px = ImageCanvasEngine.pixelSize(of: normalized)

        originalSnapshot = ImageCanvasEngine.encodeHistorySnapshot(normalized)
        undoStack.removeAll()
        redoStack.removeAll()

        let wsW = Double(workspaceSize.width)
        let wsH = Double(workspaceSize.height)
        let defaultW = wsW >= 700.0 ? 380.0 : min(320.0, max(240.0, wsW * 0.78))
        let imgAspect = Double(px.width) / Double(max(1, px.height))
        let resolvedW = width ?? defaultW
        let estimatedImageH = resolvedW / max(0.55, min(2.2, imgAspect))
        let defaultH = max(240.0, min(wsH * 0.62, estimatedImageH + 92.0))
        let resolvedH = height ?? defaultH

        let bounds = ImageCanvasEngine.boundsForPreset(
            position: position ?? "top_right",
            width: resolvedW,
            height: resolvedH,
            workspaceWidth: wsW,
            workspaceHeight: wsH
        )

        let cleanTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanId = (windowId ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedId = cleanId.isEmpty ? "img_\(UUID().uuidString.prefix(8))" : cleanId

        let state = ImageCanvasSessionState(
            windowId: resolvedId,
            title: cleanTitle.isEmpty ? "Image Canvas" : cleanTitle,
            source: source,
            cameraLens: cameraLens,
            currentImage: normalized,
            imageRevision: 1,
            imagePixelWidth: px.width,
            imagePixelHeight: px.height,
            canUndo: false,
            canRedo: false,
            undoCount: 0,
            redoCount: 0,
            bounds: bounds,
            isMinimized: false,
            lastSummary: "Captured from \(source) (\(px.width)×\(px.height))"
        )
        session = state
        showStatusToast("Opened \(state.title)")
        return state
    }

    @discardableResult
    func applyOperations(
        _ operations: [[String: Any]],
        summaryOverride: String? = nil
    ) -> (applied: [String], skipped: [String], width: Int, height: Int)? {
        guard var current = session else { return nil }
        guard !operations.isEmpty else {
            return ([], [], current.imagePixelWidth, current.imagePixelHeight)
        }

        let prevSnapshot = ImageCanvasEngine.encodeHistorySnapshot(current.currentImage)
        let result = ImageCanvasEngine.applyOperations(operations, to: current.currentImage)
        guard !result.applied.isEmpty else {
            return ([], result.skipped, current.imagePixelWidth, current.imagePixelHeight)
        }

        if let prevSnapshot {
            undoStack.append(prevSnapshot)
            while undoStack.count > ImageCanvasEngine.maxUndoSteps {
                undoStack.removeFirst()
            }
        }
        redoStack.removeAll()

        let px = ImageCanvasEngine.pixelSize(of: result.image)
        current.currentImage = result.image
        current.imageRevision += 1
        current.imagePixelWidth = px.width
        current.imagePixelHeight = px.height
        current.canUndo = !undoStack.isEmpty
        current.canRedo = false
        current.undoCount = undoStack.count
        current.redoCount = 0
        if let override = summaryOverride, !override.isEmpty {
            current.lastSummary = override
        } else {
            current.lastSummary = "Applied: \(result.applied.joined(separator: ", "))"
        }
        session = current
        showStatusToast(current.lastSummary)
        return (result.applied, result.skipped, px.width, px.height)
    }

    func commitUserStroke(
        pointsNormalized01: [CGPoint],
        colorName: String,
        brush: DrawBrush = .marker,
        strokeWidth: Double = 5.0
    ) {
        guard session != nil, pointsNormalized01.count >= 2 else { return }
        let normalizedPairs: [[Double]] = pointsNormalized01.map { (pt: CGPoint) -> [Double] in
            let x = ImageCanvasEngine.clampDouble(Double(pt.x), min: 0.0, max: 1.0) * 1000.0
            let y = ImageCanvasEngine.clampDouble(Double(pt.y), min: 0.0, max: 1.0) * 1000.0
            return [x, y]
        }
        let op: [String: Any] = [
            "op": "draw",
            "shape": "freehand",
            "points": normalizedPairs,
            "color": colorName,
            "brush": brush.rawValue,
            "stroke_width": strokeWidth
        ]
        _ = applyOperations([op], summaryOverride: "Drew \(brush.rawValue) stroke")
    }

    @discardableResult
    func undo() -> Bool {
        guard var current = session,
              let prevData = undoStack.popLast(),
              let prevImage = ImageCanvasEngine.decodeHistorySnapshot(prevData) else {
            return false
        }
        if let curData = ImageCanvasEngine.encodeHistorySnapshot(current.currentImage) {
            redoStack.append(curData)
            while redoStack.count > ImageCanvasEngine.maxUndoSteps {
                redoStack.removeFirst()
            }
        }
        let px = ImageCanvasEngine.pixelSize(of: prevImage)
        current.currentImage = prevImage
        current.imageRevision += 1
        current.imagePixelWidth = px.width
        current.imagePixelHeight = px.height
        current.canUndo = !undoStack.isEmpty
        current.canRedo = !redoStack.isEmpty
        current.undoCount = undoStack.count
        current.redoCount = redoStack.count
        current.lastSummary = "Undo (\(undoStack.count) left)"
        session = current
        showStatusToast("Undone")
        return true
    }

    @discardableResult
    func redo() -> Bool {
        guard var current = session,
              let nextData = redoStack.popLast(),
              let nextImage = ImageCanvasEngine.decodeHistorySnapshot(nextData) else {
            return false
        }
        if let curData = ImageCanvasEngine.encodeHistorySnapshot(current.currentImage) {
            undoStack.append(curData)
            while undoStack.count > ImageCanvasEngine.maxUndoSteps {
                undoStack.removeFirst()
            }
        }
        let px = ImageCanvasEngine.pixelSize(of: nextImage)
        current.currentImage = nextImage
        current.imageRevision += 1
        current.imagePixelWidth = px.width
        current.imagePixelHeight = px.height
        current.canUndo = !undoStack.isEmpty
        current.canRedo = !redoStack.isEmpty
        current.undoCount = undoStack.count
        current.redoCount = redoStack.count
        current.lastSummary = "Redo (\(redoStack.count) left)"
        session = current
        showStatusToast("Redone")
        return true
    }

    @discardableResult
    func reset() -> Bool {
        guard var current = session,
              let origData = originalSnapshot,
              let origImage = ImageCanvasEngine.decodeHistorySnapshot(origData) else {
            return false
        }
        undoStack.removeAll()
        redoStack.removeAll()
        let px = ImageCanvasEngine.pixelSize(of: origImage)
        current.currentImage = origImage
        current.imageRevision += 1
        current.imagePixelWidth = px.width
        current.imagePixelHeight = px.height
        current.canUndo = false
        current.canRedo = false
        current.undoCount = 0
        current.redoCount = 0
        current.lastSummary = "Reset to original (\(px.width)×\(px.height))"
        session = current
        showStatusToast("Reset to original")
        return true
    }

    // MARK: - Window Movement, Resizing, Minimize & Close

    func moveWindow(position: String? = nil, x: Double? = nil, y: Double? = nil) {
        guard var current = session else { return }
        let wsW = Double(workspaceSize.width)
        let wsH = Double(workspaceSize.height)

        var nextBounds = current.bounds
        if let pos = position, !pos.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            nextBounds = ImageCanvasEngine.boundsForPreset(
                position: pos,
                width: current.bounds.width,
                height: current.bounds.height,
                workspaceWidth: wsW,
                workspaceHeight: wsH
            )
        }
        if let explicitX = x {
            nextBounds.x = explicitX
        }
        if let explicitY = y {
            nextBounds.y = explicitY
        }
        current.bounds = ImageCanvasEngine.clampWindowBounds(nextBounds, workspaceWidth: wsW, workspaceHeight: wsH)
        session = current
    }

    func resizeWindow(sizePreset: String? = nil, width: Double? = nil, height: Double? = nil) {
        guard var current = session else { return }
        let wsW = Double(workspaceSize.width)
        let wsH = Double(workspaceSize.height)

        var nextBounds = current.bounds
        if let preset = sizePreset,
           !preset.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
           let dims = ImageCanvasEngine.sizeForPreset(preset, workspaceWidth: wsW, workspaceHeight: wsH) {
            nextBounds.width = dims.width
            nextBounds.height = dims.height
        }
        if let explicitW = width {
            nextBounds.width = explicitW
        }
        if let explicitH = height {
            nextBounds.height = explicitH
        }
        current.bounds = ImageCanvasEngine.clampWindowBounds(nextBounds, workspaceWidth: wsW, workspaceHeight: wsH)
        current.isMinimized = false
        session = current
    }

    func setWindowBounds(_ bounds: ImageCanvasBounds) {
        guard var current = session else { return }
        current.bounds = ImageCanvasEngine.clampWindowBounds(
            bounds,
            workspaceWidth: Double(workspaceSize.width),
            workspaceHeight: Double(workspaceSize.height)
        )
        session = current
    }

    func toggleMinimized() {
        guard var current = session else { return }
        current.isMinimized.toggle()
        session = current
    }

    func setMinimized(_ minimized: Bool) {
        guard var current = session else { return }
        current.isMinimized = minimized
        session = current
    }

    func close() {
        toastTask?.cancel()
        toastTask = nil
        session = nil
        originalSnapshot = nil
        undoStack.removeAll()
        redoStack.removeAll()
        statusToast = ""
    }

    // MARK: - Save to Photos, Vision Export & Active Window Snapshot

    func saveToPhotos(completion: ((Bool, String) -> Void)? = nil) {
        guard let image = session?.currentImage else {
            completion?(false, "No active image window to save.")
            return
        }
        Task { @MainActor [weak self] in
            let (ok, msg) = await PhotoAlbumSaveBridge.save(image)
            self?.showStatusToast(ok ? "Saved to Photos" : msg)
            completion?(ok, msg)
        }
    }

    func saveToPhotosAsync() async -> (Bool, String) {
        guard let image = session?.currentImage else {
            return (false, "No active image window to save.")
        }
        let (ok, msg) = await PhotoAlbumSaveBridge.save(image)
        showStatusToast(ok ? "Saved to Photos" : msg)
        return (ok, msg)
    }

    func currentImageJpegForVision() -> Data? {
        guard let image = session?.currentImage else { return nil }
        return ImageCanvasEngine.encodeForVision(image, maxDim: 1280.0)
    }

    /// Captures the active foreground `UIWindow` snapshot while temporarily hiding the floating image window
    /// so the canvas never captures itself recursively.
    func captureActiveWindowSnapshot() async -> UIImage? {
        let hadSession = (session != nil)
        if hadSession {
            isTemporarilyHiddenForCapture = true
            try? await Task.sleep(nanoseconds: 90_000_000)
        }
        defer {
            if hadSession {
                isTemporarilyHiddenForCapture = false
            }
        }

        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let activeScene = scenes.first(where: { $0.activationState == .foregroundActive }) ?? scenes.first
        let targetWindow = activeScene?.windows.first(where: { $0.isKeyWindow && !$0.isHidden })
            ?? activeScene?.windows.first(where: { !$0.isHidden })

        guard let window = targetWindow,
              window.bounds.width >= 20.0,
              window.bounds.height >= 20.0 else {
            return nil
        }

        let format = UIGraphicsImageRendererFormat()
        format.scale = min(2.0, window.screen.scale)
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(bounds: window.bounds, format: format)
        let snapshot = renderer.image { _ in
            window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
        }
        return ImageCanvasEngine.normalizeWorkingImage(snapshot, maxDim: ImageCanvasEngine.maxWorkingDimension)
    }
}

// MARK: - AI Tools (Exact Parity with Windows & Android)

/// Captures an image from rear/front camera, current screen/workspace, shared photo, or clipboard
/// and opens it in the movable & resizable floating image canvas window.
struct CaptureImageWindowTool: JarvisTool {
    private let canvasStore: ImageCanvasStore

    init(store: ImageCanvasStore) {
        self.canvasStore = store
    }

    let spec = ToolSpec(
        name: "capture_image_window",
        description: "Captures an image from the device's rear/front camera ('camera'), the current app screen/workspace ('screen'), the pending shared photo ('shared'), or the clipboard ('clipboard') and displays it inside a floating movable & resizable image canvas window. Optionally crops via region_box and immediately inspects via analyze_prompt.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "source",
                "string",
                "Image capture source: 'camera' (rear/front camera), 'screen' (active workspace snapshot), 'shared' (pending shared image), or 'clipboard'.",
                required: true,
                enumValues: ["camera", "screen", "shared", "clipboard"]
            ),
            ToolParamSpec(
                "camera",
                "string",
                "Camera lens when source='camera': 'back' (default) or 'front'.",
                enumValues: ["back", "front"]
            ),
            ToolParamSpec(
                "region_box",
                "string",
                "Optional initial crop box [x1,y1,x2,y2] in 0..1000 normalized coordinates (e.g. '[100,100,900,800]')."
            ),
            ToolParamSpec("title", "string", "Optional title displayed in the floating image window header."),
            ToolParamSpec(
                "position",
                "string",
                "Initial window placement preset ('top_right', 'top_left', 'top_center', 'bottom_right', 'bottom_left', 'bottom_center', 'center', 'left', 'right')."
            ),
            ToolParamSpec("width", "number", "Optional initial floating window width in points (220..workspace width)."),
            ToolParamSpec("height", "number", "Optional initial floating window height in points (200..workspace height)."),
            ToolParamSpec("window_id", "string", "Optional custom identifier for the floating image window."),
            ToolParamSpec("analyze_prompt", "string", "Optional Vision question to immediately inspect the captured image with Gemini 4 Vision.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let rawSource = ImageCanvasEngine.firstString(in: args, keys: ["source"]).lowercased()
        guard !rawSource.isEmpty else {
            return .fail("Missing required 'source' ('camera', 'screen', 'shared', or 'clipboard').")
        }

        let cameraArg = ImageCanvasEngine.firstString(in: args, keys: ["camera", "lens"]).lowercased()
        var effectiveLens = (cameraArg == "front" || cameraArg == "selfie") ? "front" : "back"
        let titleArg = ImageCanvasEngine.firstString(in: args, keys: ["title"])
        let positionArg = ImageCanvasEngine.firstString(in: args, keys: ["position"])
        let widthArg = ImageCanvasEngine.firstDouble(in: args, keys: ["width"])
        let heightArg = ImageCanvasEngine.firstDouble(in: args, keys: ["height"])
        let windowIdArg = ImageCanvasEngine.firstString(in: args, keys: ["window_id"])
        let analyzePrompt = ImageCanvasEngine.firstString(in: args, keys: ["analyze_prompt"])

        var capturedImage: UIImage? = nil
        var resolvedSource = rawSource
        var defaultTitle = "Image Canvas"

        switch rawSource {
        case "camera", "rear_camera", "front_camera":
            if rawSource == "front_camera" {
                effectiveLens = "front"
            }
            resolvedSource = "camera"
            defaultTitle = effectiveLens == "front" ? "Front Camera" : "Rear Camera"
            if let jpeg = await CameraCaptureHelper.captureJPEG(lens: effectiveLens) {
                capturedImage = UIImage(data: jpeg)
            }
            if capturedImage == nil {
                return .fail("Could not capture frame from \(effectiveLens) camera. Ensure Camera permission is granted in iOS Settings.")
            }

        case "screen", "workspace", "screenshot":
            resolvedSource = "screen"
            defaultTitle = "Screen Capture"
            capturedImage = await canvasStore.captureActiveWindowSnapshot()
            if capturedImage == nil, let sharedBytes = ctx.sharedImageProvider(), let fallbackImg = UIImage(data: sharedBytes) {
                capturedImage = fallbackImg
                defaultTitle = "Shared Snapshot"
            }
            if capturedImage == nil {
                return .fail("Could not capture active screen snapshot.")
            }

        case "shared", "photo", "attachment":
            resolvedSource = "shared"
            defaultTitle = "Shared Image"
            if let sharedBytes = ctx.sharedImageProvider() {
                capturedImage = UIImage(data: sharedBytes)
            }
            if capturedImage == nil {
                return .fail("No shared image is currently loaded. Pick a photo or share an image into J.A.R.V.I.S. first.")
            }

        case "clipboard", "pasteboard":
            resolvedSource = "clipboard"
            defaultTitle = "Clipboard Image"
            capturedImage = await MainActor.run { UIPasteboard.general.image }
            if capturedImage == nil {
                return .fail("Clipboard does not currently contain an image.")
            }

        default:
            return .fail("Unsupported capture source '\(rawSource)'. Use 'camera', 'screen', 'shared', or 'clipboard'.")
        }

        guard var image = capturedImage else {
            return .fail("Image capture produced no pixel data.")
        }

        var cropNote = ""
        if let regionRaw = args["region_box"] {
            let cropOp: [String: Any] = ["op": "crop", "box": regionRaw]
            let cropRes = ImageCanvasEngine.applyOperations([cropOp], to: image)
            if !cropRes.applied.isEmpty {
                image = cropRes.image
                cropNote = " (cropped to region_box)"
            }
        }

        let session = await canvasStore.openImage(
            image,
            title: titleArg.isEmpty ? defaultTitle : titleArg,
            source: resolvedSource,
            cameraLens: effectiveLens,
            position: positionArg.isEmpty ? nil : positionArg,
            width: widthArg,
            height: heightArg,
            windowId: windowIdArg.isEmpty ? nil : windowIdArg
        )

        var reply = "Opened floating image window '\(session.title)' (window_id=\(session.windowId), \(session.imagePixelWidth)×\(session.imagePixelHeight), source=\(session.source))\(cropNote)."

        if !analyzePrompt.isEmpty {
            if let visionJpeg = await canvasStore.currentImageJpegForVision() {
                do {
                    let answer = try await ctx.geminiFactory().analyzeImage(
                        jpegData: visionJpeg,
                        prompt: analyzePrompt,
                        systemInstruction: "You are J.A.R.V.I.S. visual analysis core inspecting the active floating image canvas. Answer concisely and accurately in plain text."
                    )
                    reply += "\nVision analysis: \(answer)"
                } catch {
                    reply += "\nVision analysis failed: \(error.localizedDescription)"
                }
            }
        }

        return .ok(reply)
    }
}

/// Edits or draws directly onto the image displayed inside the floating image canvas window,
/// supporting 25+ direct JSON operations AND Vision-guided natural-language `prompt` editing.
struct EditImageWindowTool: JarvisTool {
    private let canvasStore: ImageCanvasStore

    init(store: ImageCanvasStore) {
        self.canvasStore = store
    }

    let spec = ToolSpec(
        name: "edit_image_window",
        description: "Edits or draws directly onto the active floating image canvas (pushed into a 20-step Undo/Redo stack). Pass 'operations_json' for instant deterministic edits (crop, rotate, flip, resize, border, brightness, contrast, saturation, warmth, sharpness, auto_enhance, grayscale, sepia, invert, blur, pixelate, posterize, vignette, sketch/edge_detect, blur_region, pixelate_region, redact_region, spotlight_region, caption, draw [freehand|line|arrow|rect|rounded_rect|circle|ellipse|text|textbox]), OR pass 'prompt' for Vision-guided smart editing/drawing that inspects the current canvas image via Gemini 4 Vision and applies generated 0..1000 operations automatically.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "operations_json",
                "string",
                "JSON array of edit operations, e.g. '[{\"op\":\"auto_enhance\"},{\"op\":\"crop\",\"aspect\":\"16:9\"},{\"op\":\"blur_region\",\"box\":[200,150,450,350]},{\"op\":\"draw\",\"shape\":\"arrow\",\"x1\":200,\"y1\":200,\"x2\":550,\"y2\":450,\"color\":\"amber\",\"brush\":\"marker\",\"label\":\"Target\"}]'."
            ),
            ToolParamSpec(
                "prompt",
                "string",
                "Natural-language Vision-guided edit or drawing instruction (e.g. 'Blur the license plate, boost contrast, and draw a cyan neon circle around the red mug with a label')."
            ),
            ToolParamSpec(
                "brush",
                "string",
                "Default brush style for draw operations: 'marker' (default), 'highlighter', 'pen', or 'neon'.",
                enumValues: ["marker", "highlighter", "pen", "neon"]
            ),
            ToolParamSpec(
                "complexity",
                "string",
                "Optional model tier override for Vision prompt mode: 'auto' (default), 'simple' (Hydrogen), 'complex' (Neon), or 'frontier' (Carbon).",
                enumValues: ["auto", "simple", "complex", "frontier"]
            ),
            ToolParamSpec("window_id", "string", "Optional target floating image window ID (defaults to active window).")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        guard let activeSession = await canvasStore.session else {
            return .fail("No floating image window is currently open. Call capture_image_window first.")
        }

        let brushStr = ImageCanvasEngine.firstString(in: args, keys: ["brush"])
        let defaultBrush = DrawBrush.fromWire(brushStr)
        let prompt = ImageCanvasEngine.firstString(in: args, keys: ["prompt"])
        let rawComplexity = ImageCanvasEngine.firstString(in: args, keys: ["complexity"])
        let complexity = rawComplexity.isEmpty ? "auto" : rawComplexity

        var operations: [[String: Any]] = []
        if let directOpsVal = args["operations_json"] {
            operations = ImageCanvasEngine.parseOperationsArg(directOpsVal)
        } else if let altOpsVal = args["operations"] {
            operations = ImageCanvasEngine.parseOperationsArg(altOpsVal)
        }

        var modelUsed = ""

        if operations.isEmpty && !prompt.isEmpty {
            let apiKey = ctx.keychain.getSecret(.geminiApiKey).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !apiKey.isEmpty else {
                return .fail("Gemini API key is required for Vision-guided image editing. Add it in Settings -> AI Engine.")
            }
            guard let currentJpeg = await canvasStore.currentImageJpegForVision() else {
                return .fail("Could not encode current canvas image for Vision editing.")
            }

            let route = ModelRouter.route(
                text: prompt,
                settings: ctx.settingsProvider(),
                taskKind: .draw,
                requestedComplexity: complexity
            )
            // Always use LOW thinking + responseMimeType="application/json" + 8192 tokens for zero truncation.
            let plannerClient = GeminiClient(
                provider: .gemini,
                apiKey: apiKey,
                model: route.model,
                thinkingLevel: .low
            )

            let plannerPrompt = """
            Inspect the attached image carefully and generate the exact JSON array of image edit/draw operations to fulfill:
            "\(prompt)"

            Default draw brush: \(defaultBrush.rawValue)
            Coordinate system: 0..1000 normalized (x=0 left to 1000 right, y=0 top to 1000 bottom). Region boxes use [x1,y1,x2,y2].

            Output ONLY compact single-line minified JSON (a JSON array of 1 to 24 operation objects, NO markdown fences, NO prose):
            Geometry:
            - {"op":"crop","box":[x1,y1,x2,y2]} OR {"op":"crop","aspect":"1:1|16:9|4:3|9:16"}
            - {"op":"rotate","degrees":90}
            - {"op":"flip","direction":"horizontal|vertical"}
            - {"op":"resize","width":800,"height":600} OR {"op":"resize","scale":0.5}
            - {"op":"border","width":18,"color":"amber|#RRGGBB"}
            Tone & Filters:
            - {"op":"brightness","value":0.2} (-1.0..1.0)
            - {"op":"contrast","value":1.3} (0.2..3.0)
            - {"op":"saturation","value":1.4} (0.0..3.0)
            - {"op":"warmth","value":0.35} (-1.0 cool..1.0 warm)
            - {"op":"sharpness","value":0.8} (0.0..2.0)
            - {"op":"auto_enhance"}
            - {"op":"grayscale"} | {"op":"sepia","intensity":0.85} | {"op":"invert"} | {"op":"blur","radius":10} | {"op":"pixelate","scale":18} | {"op":"posterize","levels":6} | {"op":"vignette","intensity":1.2} | {"op":"sketch","intensity":3.5}
            Privacy & Focus Regions (align box tightly to the exact visual object!):
            - {"op":"blur_region","box":[x1,y1,x2,y2],"radius":20}
            - {"op":"pixelate_region","box":[x1,y1,x2,y2],"scale":18}
            - {"op":"redact_region","box":[x1,y1,x2,y2],"color":"black","label":""}
            - {"op":"spotlight_region","box":[x1,y1,x2,y2],"shape":"rect|circle","color":"amber","dim_alpha":0.62}
            Caption & Vector/Freehand Drawing:
            - {"op":"caption","position":"bottom|top","text":"Caption text","subtitle":""}
            - {"op":"draw","shape":"freehand","points":[[x,y],...],"brush":"\(defaultBrush.rawValue)","color":"amber|cyan|yellow|red|emerald|pink|white|black|navy|#RRGGBB","stroke_width":5}
            - {"op":"draw","shape":"arrow|line","x1":200,"y1":200,"x2":500,"y2":450,"curve":0.15,"brush":"\(defaultBrush.rawValue)","color":"amber","label":"Short label"}
            - {"op":"draw","shape":"rect|rounded_rect","box":[x1,y1,x2,y2],"corner_radius":14,"fill":false,"brush":"\(defaultBrush.rawValue)","color":"cyan","label":""}
            - {"op":"draw","shape":"circle|ellipse","cx":500,"cy":500,"rx":120,"ry":90,"fill":false,"brush":"\(defaultBrush.rawValue)","color":"yellow","label":""}
            - {"op":"draw","shape":"text","x":500,"y":120,"text":"Label","badge":true,"font_size":18,"color":"white"}
            - {"op":"draw","shape":"textbox","x":120,"y":180,"width":360,"title":"Header","text":"Multi-line\\nwrapped text","box_style":"glass|paper|sticky|transparent|outline","align":"left|center|right","color":"navy|white|amber"}
            Keep every freehand stroke <= 14 points.
            """

            let plannerSystem = "You are J.A.R.V.I.S. Vision Image Editor. Inspect the attached image and output strictly a single-line minified JSON array of 1-24 valid image edit/draw operation objects aligned to exact 0..1000 object coordinates. Zero commentary, zero markdown fences."

            do {
                let rawJson = try await plannerClient.generateDeepResponse(
                    prompt: plannerPrompt,
                    imageJpeg: currentJpeg,
                    systemInstruction: plannerSystem,
                    maxOutputTokens: 8192,
                    responseMimeType: "application/json"
                )
                operations = ImageCanvasEngine.parseOperationsJson(rawJson)
                guard !operations.isEmpty else {
                    return .fail("Vision image editor did not produce valid operations for '\(prompt)'.")
                }
                modelUsed = route.model
            } catch {
                return .fail("Vision image editing failed: \(error.localizedDescription)")
            }
        }

        guard !operations.isEmpty else {
            return .fail("Provide either 'operations_json' or 'prompt' for edit_image_window.")
        }

        // Apply explicit default brush override to draw operations that don't specify one
        if !brushStr.isEmpty {
            operations = operations.map { (op: [String: Any]) -> [String: Any] in
                var copy = op
                if copy["brush"] == nil && copy["brush_style"] == nil {
                    copy["brush"] = defaultBrush.rawValue
                }
                return copy
            }
        }

        let summaryOverride: String? = modelUsed.isEmpty
            ? nil
            : "Vision edit (\(operations.count) ops via \(modelUsed))"

        guard let outcome = await canvasStore.applyOperations(operations, summaryOverride: summaryOverride) else {
            return .fail("No active floating image window to edit.")
        }
        guard !outcome.applied.isEmpty else {
            let skipNote = outcome.skipped.isEmpty ? "" : " (skipped: \(outcome.skipped.joined(separator: ", ")))"
            return .fail("No valid image edit operations could be applied\(skipNote).")
        }

        let updatedSession = await canvasStore.session
        let undoDepth = updatedSession?.undoCount ?? 0
        let viaNote = modelUsed.isEmpty ? "" : " via \(modelUsed)"
        let skippedNote = outcome.skipped.isEmpty ? "" : "; skipped: \(outcome.skipped.joined(separator: ", "))"
        return .ok(
            "Applied \(outcome.applied.count) operation(s) [\(outcome.applied.joined(separator: ", "))]\(viaNote) to window '\(activeSession.windowId)' (\(outcome.width)×\(outcome.height), undo_steps=\(undoDepth))\(skippedNote)."
        )
    }
}

/// Moves, resizes, undoes, redoes, resets, saves to Photos, inspects via Gemini Vision, or closes
/// the floating image canvas window.
struct ControlImageWindowTool: JarvisTool {
    private let canvasStore: ImageCanvasStore

    init(store: ImageCanvasStore) {
        self.canvasStore = store
    }

    let spec = ToolSpec(
        name: "control_image_window",
        description: "Controls the active floating image canvas window: move (preset or x/y), resize (preset or width/height), undo, redo, reset to original, save to Apple Photos, inspect current edited image with Gemini Vision, or close/close_all.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "action",
                "string",
                "Control action to perform on the floating image window.",
                required: true,
                enumValues: ["move", "resize", "undo", "redo", "reset", "save", "inspect", "close", "close_all"]
            ),
            ToolParamSpec("window_id", "string", "Optional target floating image window ID."),
            ToolParamSpec(
                "position",
                "string",
                "Preset position for action='move' ('top_right', 'top_left', 'top_center', 'bottom_right', 'bottom_left', 'bottom_center', 'center', 'left', 'right')."
            ),
            ToolParamSpec(
                "size",
                "string",
                "Preset size for action='resize' ('small', 'medium', 'large', 'wide', 'tall')."
            ),
            ToolParamSpec("x", "number", "Explicit X coordinate in workspace points for action='move'."),
            ToolParamSpec("y", "number", "Explicit Y coordinate in workspace points for action='move'."),
            ToolParamSpec("width", "number", "Explicit width in points for action='resize'."),
            ToolParamSpec("height", "number", "Explicit height in points for action='resize'."),
            ToolParamSpec("filename", "string", "Optional export filename note for action='save'."),
            ToolParamSpec("question", "string", "Question to ask Gemini 4 Vision when action='inspect'.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = ImageCanvasEngine.firstString(in: args, keys: ["action"])
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
        guard !action.isEmpty else {
            return .fail("Missing required 'action' for control_image_window.")
        }

        if action == "close" || action == "close_all" {
            let hadOpen = (await canvasStore.session != nil)
            await canvasStore.close()
            return hadOpen
                ? .ok("Closed floating image window.")
                : .ok("No floating image window was open.")
        }

        guard let active = await canvasStore.session else {
            return .fail("No floating image window is currently open. Call capture_image_window first.")
        }

        switch action {
        case "move":
            let pos = ImageCanvasEngine.firstString(in: args, keys: ["position"])
            let xVal = ImageCanvasEngine.firstDouble(in: args, keys: ["x"])
            let yVal = ImageCanvasEngine.firstDouble(in: args, keys: ["y"])
            await canvasStore.moveWindow(
                position: pos.isEmpty ? nil : pos,
                x: xVal,
                y: yVal
            )
            let updated = await canvasStore.session
            let b = updated?.bounds ?? active.bounds
            return .ok("Moved image window '\(active.windowId)' to x=\(Int(b.x.rounded())), y=\(Int(b.y.rounded())) (\(Int(b.width.rounded()))×\(Int(b.height.rounded()))).")

        case "resize":
            let sizeStr = ImageCanvasEngine.firstString(in: args, keys: ["size"])
            let wVal = ImageCanvasEngine.firstDouble(in: args, keys: ["width"])
            let hVal = ImageCanvasEngine.firstDouble(in: args, keys: ["height"])
            await canvasStore.resizeWindow(
                sizePreset: sizeStr.isEmpty ? nil : sizeStr,
                width: wVal,
                height: hVal
            )
            let updated = await canvasStore.session
            let b = updated?.bounds ?? active.bounds
            return .ok("Resized image window '\(active.windowId)' to \(Int(b.width.rounded()))×\(Int(b.height.rounded())) at x=\(Int(b.x.rounded())), y=\(Int(b.y.rounded())).")

        case "minimize":
            await canvasStore.setMinimized(true)
            return .ok("Minimized floating image window '\(active.windowId)' to compact pill.")

        case "expand", "restore":
            await canvasStore.setMinimized(false)
            return .ok("Expanded floating image window '\(active.windowId)'.")

        case "undo":
            let ok = await canvasStore.undo()
            guard ok else { return .fail("Nothing to undo on floating image window '\(active.windowId)'.") }
            let updated = await canvasStore.session
            return .ok("Undid last edit on '\(active.windowId)' (undo_steps=\(updated?.undoCount ?? 0), redo_steps=\(updated?.redoCount ?? 0)).")

        case "redo":
            let ok = await canvasStore.redo()
            guard ok else { return .fail("Nothing to redo on floating image window '\(active.windowId)'.") }
            let updated = await canvasStore.session
            return .ok("Redid edit on '\(active.windowId)' (undo_steps=\(updated?.undoCount ?? 0), redo_steps=\(updated?.redoCount ?? 0)).")

        case "reset":
            let ok = await canvasStore.reset()
            guard ok else { return .fail("Could not reset image window '\(active.windowId)' to original.") }
            let updated = await canvasStore.session
            return .ok("Reset image window '\(active.windowId)' to original (\(updated?.imagePixelWidth ?? 0)×\(updated?.imagePixelHeight ?? 0)).")

        case "save":
            let (ok, msg) = await canvasStore.saveToPhotosAsync()
            let fileNote = ImageCanvasEngine.firstString(in: args, keys: ["filename"])
            if ok {
                return fileNote.isEmpty ? .ok(msg) : .ok("\(msg) (\(fileNote))")
            }
            return .fail(msg)

        case "inspect":
            let rawQ = ImageCanvasEngine.firstString(in: args, keys: ["question", "prompt"])
            let question = rawQ.isEmpty ? "Describe the current edited image in the floating canvas window concisely." : rawQ
            guard let jpeg = await canvasStore.currentImageJpegForVision() else {
                return .fail("Could not encode active image for Vision inspection.")
            }
            do {
                let answer = try await ctx.geminiFactory().analyzeImage(
                    jpegData: jpeg,
                    prompt: question,
                    systemInstruction: "You are J.A.R.V.I.S. visual analysis core inspecting the current floating image canvas. Answer clearly and concisely in plain text."
                )
                return .ok(answer)
            } catch {
                return .fail("Image inspection failed: \(error.localizedDescription)")
            }

        default:
            return .fail("Unsupported control_image_window action '\(action)'. Use move, resize, undo, redo, reset, save, inspect, close, or close_all.")
        }
    }
}
