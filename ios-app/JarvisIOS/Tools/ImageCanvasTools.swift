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

/// Single Undo/Redo history entry storing raster base image bytes + non-destructive editable vector layers together.
struct ImageCanvasHistoryEntry {
    let rasterBaseData: Data
    let vectorLayers: [[String: Any]]
}

/// Snapshot archived automatically when a floating Image Canvas session is closed so `modify_drawing(action="restore")`
/// can bring it back intact with its raster base, vector layers, and Undo/Redo stacks.
struct ArchivedImageCanvasSession {
    let windowId: String
    let title: String
    let source: String
    let cameraLens: String
    let bounds: ImageCanvasBounds
    let originalSnapshot: Data?
    let rasterBaseData: Data
    let vectorLayers: [[String: Any]]
    let undoStack: [ImageCanvasHistoryEntry]
    let redoStack: [ImageCanvasHistoryEntry]
    let lastSummary: String
}

/// MainActor observable state store owning the active floating movable & resizable image canvas,
/// non-destructive editable vector layers, 20-step Undo/Redo history stack, post-close archive/restore,
/// Reset to Original, Before/After comparison, Photos export, and active-window capture.
@MainActor
final class ImageCanvasStore: ObservableObject {
    static let minViewportZoom: Double = 1.0
    static let maxViewportZoom: Double = 6.0
    static let maxViewportPan: Double = 600.0

    @Published var session: ImageCanvasSessionState? = nil
    @Published var isTemporarilyHiddenForCapture: Bool = false
    @Published var statusToast: String = ""
    @Published private(set) var activeVectorLayers: [[String: Any]] = []
    @Published private(set) var hasArchivedSession: Bool = false
    @Published var viewportZoomScale: Double = 1.0
    @Published var viewportPanX: Double = 0.0
    @Published var viewportPanY: Double = 0.0
    @Published var viewportRotationDegrees: Double = 0.0

    private(set) var lastClosedSession: ArchivedImageCanvasSession? = nil
    private(set) var workspaceSize: CGSize = CGSize(width: 430.0, height: 860.0)

    private var originalSnapshot: Data? = nil
    private var rasterBaseData: Data? = nil
    private var vectorLayers: [[String: Any]] = []
    private var undoStack: [ImageCanvasHistoryEntry] = []
    private var redoStack: [ImageCanvasHistoryEntry] = []
    private var dragSnapshotEntry: ImageCanvasHistoryEntry? = nil
    private var streamingUndoSnapshot: ImageCanvasHistoryEntry? = nil
    private var bgRefineTask: Task<Void, Never>? = nil
    private var toastTask: Task<Void, Never>? = nil

    var hasActiveBackgroundRefine: Bool {
        bgRefineTask != nil
    }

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

    // MARK: - Open, Non-Destructive Vector Layers, Edit & History Stack

    @discardableResult
    func openImage(
        _ image: UIImage,
        title: String = "Image Canvas",
        source: String = "camera",
        cameraLens: String = "back",
        position: String? = nil,
        width: Double? = nil,
        height: Double? = nil,
        windowId: String? = nil,
        initialVectorLayers: [[String: Any]] = []
    ) -> ImageCanvasSessionState {
        let normalized = ImageCanvasEngine.normalizeWorkingImage(image, maxDim: ImageCanvasEngine.maxWorkingDimension)
        let px = ImageCanvasEngine.pixelSize(of: normalized)
        let encoded = ImageCanvasEngine.encodeHistorySnapshot(normalized)

        cancelBackgroundRefine()
        streamingUndoSnapshot = nil
        originalSnapshot = encoded
        rasterBaseData = encoded
        let expandedVectors = initialVectorLayers.isEmpty
            ? []
            : ImageCanvasEngine.expandVectorDrawOperations(initialVectorLayers, existingIds: [])
        vectorLayers = expandedVectors
        activeVectorLayers = expandedVectors
        undoStack.removeAll()
        redoStack.removeAll()
        dragSnapshotEntry = nil
        viewportZoomScale = 1.0
        viewportPanX = 0.0
        viewportPanY = 0.0
        viewportRotationDegrees = 0.0

        let displayImage = expandedVectors.isEmpty
            ? normalized
            : ImageCanvasEngine.compositeVectorLayers(expandedVectors, onto: normalized, originalImage: normalized)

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
        let layerIds = expandedVectors.compactMap { ($0["id"] as? String) }.filter { !$0.isEmpty }
        let summary = expandedVectors.isEmpty
            ? "Captured from \(source) (\(px.width)×\(px.height))"
            : "Promoted \(expandedVectors.count) editable layer(s) (\(px.width)×\(px.height))"

        let state = ImageCanvasSessionState(
            windowId: resolvedId,
            title: cleanTitle.isEmpty ? "Image Canvas" : cleanTitle,
            source: source,
            cameraLens: cameraLens,
            currentImage: displayImage,
            imageRevision: 1,
            imagePixelWidth: px.width,
            imagePixelHeight: px.height,
            canUndo: false,
            canRedo: false,
            undoCount: 0,
            redoCount: 0,
            bounds: bounds,
            isMinimized: false,
            lastSummary: summary,
            vectorLayerCount: expandedVectors.count,
            vectorLayerIds: layerIds,
            hasOriginalComparison: !expandedVectors.isEmpty
        )
        session = state
        showStatusToast("Opened \(state.title)")
        return state
    }

    /// Applies operations non-destructively: draw ops append to `vectorLayers` (composited dynamically over `rasterBaseData`),
    /// while raster/geometry ops (`crop`/`rotate`/`blur`/etc.) cleanly flatten existing vector layers first.
    @discardableResult
    func applyOperations(
        _ operations: [[String: Any]],
        summaryOverride: String? = nil
    ) -> (applied: [String], skipped: [String], width: Int, height: Int)? {
        guard var current = session else { return nil }
        guard !operations.isEmpty else {
            return ([], [], current.imagePixelWidth, current.imagePixelHeight)
        }

        let curRasterData: Data
        let curRasterImage: UIImage
        if let existingData = rasterBaseData, let decoded = ImageCanvasEngine.decodeHistorySnapshot(existingData) {
            curRasterData = existingData
            curRasterImage = decoded
        } else {
            curRasterImage = ImageCanvasEngine.normalizeWorkingImage(current.currentImage, maxDim: ImageCanvasEngine.maxWorkingDimension)
            curRasterData = ImageCanvasEngine.encodeHistorySnapshot(curRasterImage) ?? Data()
        }
        let origImg: UIImage? = originalSnapshot.flatMap { ImageCanvasEngine.decodeHistorySnapshot($0) }

        let prevEntry = ImageCanvasHistoryEntry(rasterBaseData: curRasterData, vectorLayers: vectorLayers)
        var workingRaster = curRasterImage
        var workingVectors = vectorLayers
        var applied: [String] = []
        var skipped: [String] = []

        for rawOp in operations.prefix(ImageCanvasEngine.maxOperationsPerCall) {
            if ImageCanvasEngine.isVectorDrawOperation(rawOp) {
                let existingIds = Set(workingVectors.compactMap { ($0["id"] as? String) }.filter { !$0.isEmpty })
                let expanded = ImageCanvasEngine.expandVectorDrawOperations([rawOp], existingIds: existingIds)
                if expanded.isEmpty {
                    skipped.append("draw")
                    continue
                }
                var drawHit = false
                for layer in expanded {
                    let brush = DrawBrush.fromWire(ImageCanvasEngine.firstString(in: layer, keys: ["brush", "brush_style"]))
                    if brush == .eraser, let rawPts = layer["points"] as? [Any] {
                        let unitPts = rawPts.compactMap { (item: Any) -> CGPoint? in
                            if let arr = item as? [Any], arr.count >= 2,
                               let x = ImageCanvasEngine.asDouble(arr[0]),
                               let y = ImageCanvasEngine.asDouble(arr[1]) {
                                let sc: Double = max(abs(x), abs(y)) > 1.0 ? 1000.0 : 1.0
                                return CGPoint(x: CGFloat(x / sc), y: CGFloat(y / sc))
                            }
                            return nil
                        }
                        if !unitPts.isEmpty {
                            let beforeCount = workingVectors.count
                            workingVectors.removeAll { (existingLayer: [String: Any]) -> Bool in
                                ImageCanvasEngine.vectorLayerIntersectsStroke(existingLayer, strokePoints01: unitPts)
                            }
                            if workingVectors.count < beforeCount {
                                drawHit = true
                            }
                            if let orig = origImg {
                                // Restore original raster pixels under the eraser stroke
                                workingRaster = ImageCanvasEngine.compositeVectorLayers([layer], onto: workingRaster, originalImage: orig)
                                drawHit = true
                            }
                        }
                    } else {
                        if workingVectors.count < ImageCanvasEngine.maxShapes {
                            workingVectors.append(layer)
                            drawHit = true
                        }
                    }
                }
                if drawHit {
                    applied.append("draw")
                } else {
                    skipped.append("draw")
                }
            } else {
                // Raster / geometry / privacy / caption op: flatten active vectors first so coordinates & pixels stay exact
                if !workingVectors.isEmpty {
                    workingRaster = ImageCanvasEngine.compositeVectorLayers(workingVectors, onto: workingRaster, originalImage: origImg)
                    workingVectors.removeAll()
                }
                let res = ImageCanvasEngine.applyOperations([rawOp], to: workingRaster)
                if !res.applied.isEmpty {
                    workingRaster = res.image
                    applied.append(contentsOf: res.applied)
                } else {
                    skipped.append(contentsOf: res.skipped)
                }
            }
        }

        guard !applied.isEmpty else {
            return ([], skipped, current.imagePixelWidth, current.imagePixelHeight)
        }

        undoStack.append(prevEntry)
        while undoStack.count > ImageCanvasEngine.maxUndoSteps {
            undoStack.removeFirst()
        }
        redoStack.removeAll()

        rasterBaseData = ImageCanvasEngine.encodeHistorySnapshot(workingRaster)
        vectorLayers = workingVectors
        activeVectorLayers = workingVectors

        let composited = workingVectors.isEmpty
            ? workingRaster
            : ImageCanvasEngine.compositeVectorLayers(workingVectors, onto: workingRaster, originalImage: origImg)

        let px = ImageCanvasEngine.pixelSize(of: composited)
        current.currentImage = composited
        current.imageRevision += 1
        current.imagePixelWidth = px.width
        current.imagePixelHeight = px.height
        current.canUndo = !undoStack.isEmpty
        current.canRedo = false
        current.undoCount = undoStack.count
        current.redoCount = 0
        current.vectorLayerCount = workingVectors.count
        current.vectorLayerIds = workingVectors.compactMap { ($0["id"] as? String) }.filter { !$0.isEmpty }
        current.hasOriginalComparison = true
        if let override = summaryOverride, !override.isEmpty {
            current.lastSummary = override
        } else {
            current.lastSummary = "Applied: \(applied.joined(separator: ", "))"
        }
        session = current
        showStatusToast(current.lastSummary)
        return (applied, skipped, px.width, px.height)
    }

    func commitUserStroke(
        pointsNormalized01: [CGPoint],
        colorName: String,
        brush: DrawBrush = .marker,
        strokeWidth: Double = 5.0,
        opacity: Double = 1.0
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
            "stroke_width": strokeWidth,
            "opacity": ImageCanvasEngine.clampDouble(opacity, min: 0.05, max: 1.0)
        ]
        let label = brush == .eraser ? "Erased region" : "Drew \(brush.rawValue) stroke"
        _ = applyOperations([op], summaryOverride: label)
    }

    @discardableResult
    func commitUserShape(_ shapeDict: [String: Any], summaryOverride: String? = nil) -> String? {
        guard session != nil else { return nil }
        var op = shapeDict
        op["op"] = "draw"
        let outcome = applyOperations([op], summaryOverride: summaryOverride)
        guard let out = outcome, !out.applied.isEmpty else { return nil }
        return vectorLayers.last?["id"] as? String
    }

    /// Surgically patches non-destructive `vectorLayers` (`move`, `scale`, `restyle`, `delete`, `add`, `replace_all`)
    /// and re-composites immediately over `rasterBaseData`.
    @discardableResult
    func applyVectorPatches(
        patches: [[String: Any]],
        defaultBrush: DrawBrush = .marker,
        summaryOverride: String? = nil
    ) -> (modified: Int, shapeIds: [String]) {
        modifyVectorLayers(
            patches: patches,
            defaultBrush: defaultBrush,
            summaryOverride: summaryOverride
        )
    }

    /// Surgically patches non-destructive `vectorLayers` (`move`, `scale`, `restyle`, `delete`, `add`, `replace_all`)
    /// and re-composites immediately over `rasterBaseData`.
    @discardableResult
    func modifyVectorLayers(
        patches: [[String: Any]],
        defaultBrush: DrawBrush = .marker,
        summaryOverride: String? = nil
    ) -> (modified: Int, shapeIds: [String]) {
        guard var current = session,
              let curRasterData = rasterBaseData,
              let baseImg = ImageCanvasEngine.decodeHistorySnapshot(curRasterData) else {
            return (0, [])
        }
        let patched = ImageCanvasEngine.applyVectorPatches(
            to: vectorLayers,
            patches: patches,
            defaultBrush: defaultBrush
        )
        guard patched.modifiedCount > 0 else {
            return (0, current.vectorLayerIds)
        }

        let prevEntry = ImageCanvasHistoryEntry(rasterBaseData: curRasterData, vectorLayers: vectorLayers)
        undoStack.append(prevEntry)
        while undoStack.count > ImageCanvasEngine.maxUndoSteps {
            undoStack.removeFirst()
        }
        redoStack.removeAll()

        vectorLayers = patched.layers
        activeVectorLayers = patched.layers
        let origImg: UIImage? = originalSnapshot.flatMap { ImageCanvasEngine.decodeHistorySnapshot($0) }
        let composited = patched.layers.isEmpty
            ? baseImg
            : ImageCanvasEngine.compositeVectorLayers(patched.layers, onto: baseImg, originalImage: origImg)
        let px = ImageCanvasEngine.pixelSize(of: composited)
        let ids = patched.layers.compactMap { ($0["id"] as? String) }.filter { !$0.isEmpty }

        current.currentImage = composited
        current.imageRevision += 1
        current.imagePixelWidth = px.width
        current.imagePixelHeight = px.height
        current.canUndo = !undoStack.isEmpty
        current.canRedo = false
        current.undoCount = undoStack.count
        current.redoCount = 0
        current.vectorLayerCount = patched.layers.count
        current.vectorLayerIds = ids
        current.hasOriginalComparison = true
        current.lastSummary = summaryOverride ?? "Updated \(patched.modifiedCount) layer(s)"
        session = current
        showStatusToast(current.lastSummary)
        return (patched.modifiedCount, ids)
    }

    func hitTestVectorLayer(atNormalized01 point: CGPoint) -> String? {
        for layer in vectorLayers.reversed() {
            let bbox = ImageCanvasEngine.vectorLayerBoundingBox01(layer).insetBy(dx: -0.025, dy: -0.025)
            if bbox.contains(point), let id = layer["id"] as? String, !id.isEmpty {
                return id
            }
        }
        return nil
    }

    func boundingBoxNormalized01(forLayerId id: String) -> CGRect? {
        guard let layer = vectorLayers.first(where: { ($0["id"] as? String) == id }) else {
            return nil
        }
        return ImageCanvasEngine.vectorLayerBoundingBox01(layer)
    }

    func beginInteractiveLayerDrag() {
        guard dragSnapshotEntry == nil, let curRasterData = rasterBaseData else { return }
        dragSnapshotEntry = ImageCanvasHistoryEntry(rasterBaseData: curRasterData, vectorLayers: vectorLayers)
    }

    func updateDraggedLayer(id: String, dx01: Double, dy01: Double) {
        guard var current = session,
              let curRasterData = rasterBaseData,
              let baseImg = ImageCanvasEngine.decodeHistorySnapshot(curRasterData),
              let idx = vectorLayers.firstIndex(where: { ($0["id"] as? String) == id }) else {
            return
        }
        if dragSnapshotEntry == nil {
            dragSnapshotEntry = ImageCanvasHistoryEntry(rasterBaseData: curRasterData, vectorLayers: vectorLayers)
        }
        vectorLayers[idx] = ImageCanvasEngine.translateVectorDict(vectorLayers[idx], dx01: dx01, dy01: dy01)
        activeVectorLayers = vectorLayers
        let origImg: UIImage? = originalSnapshot.flatMap { ImageCanvasEngine.decodeHistorySnapshot($0) }
        current.currentImage = ImageCanvasEngine.compositeVectorLayers(vectorLayers, onto: baseImg, originalImage: origImg)
        current.imageRevision += 1
        session = current
    }

    func commitInteractiveLayerDrag() {
        guard let snapshot = dragSnapshotEntry else { return }
        dragSnapshotEntry = nil
        undoStack.append(snapshot)
        while undoStack.count > ImageCanvasEngine.maxUndoSteps {
            undoStack.removeFirst()
        }
        redoStack.removeAll()
        if var current = session {
            current.canUndo = !undoStack.isEmpty
            current.canRedo = false
            current.undoCount = undoStack.count
            current.redoCount = 0
            current.hasOriginalComparison = true
            current.lastSummary = "Moved vector layer"
            session = current
        }
    }

    @discardableResult
    func deleteVectorLayer(id: String) -> Bool {
        let patch: [String: Any] = ["action": "delete", "shape_id": id]
        let res = modifyVectorLayers(patches: [patch], summaryOverride: "Deleted \(id)")
        return res.modified > 0
    }

    func listVectorLayerSummaries() -> [(id: String, type: String, color: String, label: String)] {
        vectorLayers.map { (layer: [String: Any]) -> (id: String, type: String, color: String, label: String) in
            let id = ImageCanvasEngine.firstString(in: layer, keys: ["id", "shape_id"])
            let type = ImageCanvasEngine.firstString(in: layer, keys: ["shape", "type"])
            let color = ImageCanvasEngine.firstString(in: layer, keys: ["color"])
            let label = ImageCanvasEngine.firstString(in: layer, keys: ["label", "title", "text"])
            return (id, type.isEmpty ? "shape" : type, color, label)
        }
    }

    /// Commits a Gemini AI generative paint (`op: "ai_paint"`) output image into the 20-step Undo/Redo stack.
    @discardableResult
    func applyAiPaintedImage(_ paintedImage: UIImage, summary: String) -> Bool {
        guard var current = session else { return false }
        let curRasterData = rasterBaseData ?? ImageCanvasEngine.encodeHistorySnapshot(current.currentImage) ?? Data()
        let prevEntry = ImageCanvasHistoryEntry(rasterBaseData: curRasterData, vectorLayers: vectorLayers)

        let normalized = ImageCanvasEngine.normalizeWorkingImage(paintedImage, maxDim: ImageCanvasEngine.maxWorkingDimension)
        guard let nextData = ImageCanvasEngine.encodeHistorySnapshot(normalized) else { return false }

        undoStack.append(prevEntry)
        while undoStack.count > ImageCanvasEngine.maxUndoSteps {
            undoStack.removeFirst()
        }
        redoStack.removeAll()

        rasterBaseData = nextData
        vectorLayers.removeAll()
        activeVectorLayers.removeAll()

        let px = ImageCanvasEngine.pixelSize(of: normalized)
        current.currentImage = normalized
        current.imageRevision += 1
        current.imagePixelWidth = px.width
        current.imagePixelHeight = px.height
        current.canUndo = !undoStack.isEmpty
        current.canRedo = false
        current.undoCount = undoStack.count
        current.redoCount = 0
        current.vectorLayerCount = 0
        current.vectorLayerIds = []
        current.hasOriginalComparison = true
        current.lastSummary = summary
        session = current
        showStatusToast(summary)
        return true
    }

    func originalComparisonImage() -> UIImage? {
        guard let data = originalSnapshot else { return nil }
        return ImageCanvasEngine.decodeHistorySnapshot(data)
    }

    @discardableResult
    func undo() -> Bool {
        guard var current = session,
              let prevEntry = undoStack.popLast(),
              let prevBase = ImageCanvasEngine.decodeHistorySnapshot(prevEntry.rasterBaseData) else {
            return false
        }
        cancelBackgroundRefine()
        streamingUndoSnapshot = nil
        if let curRaster = rasterBaseData {
            redoStack.append(ImageCanvasHistoryEntry(rasterBaseData: curRaster, vectorLayers: vectorLayers))
            while redoStack.count > ImageCanvasEngine.maxUndoSteps {
                redoStack.removeFirst()
            }
        }
        rasterBaseData = prevEntry.rasterBaseData
        vectorLayers = prevEntry.vectorLayers
        activeVectorLayers = prevEntry.vectorLayers

        let origImg: UIImage? = originalSnapshot.flatMap { ImageCanvasEngine.decodeHistorySnapshot($0) }
        let display = prevEntry.vectorLayers.isEmpty
            ? prevBase
            : ImageCanvasEngine.compositeVectorLayers(prevEntry.vectorLayers, onto: prevBase, originalImage: origImg)
        let px = ImageCanvasEngine.pixelSize(of: display)
        current.currentImage = display
        current.imageRevision += 1
        current.imagePixelWidth = px.width
        current.imagePixelHeight = px.height
        current.canUndo = !undoStack.isEmpty
        current.canRedo = !redoStack.isEmpty
        current.undoCount = undoStack.count
        current.redoCount = redoStack.count
        current.vectorLayerCount = prevEntry.vectorLayers.count
        current.vectorLayerIds = prevEntry.vectorLayers.compactMap { ($0["id"] as? String) }.filter { !$0.isEmpty }
        current.hasOriginalComparison = !undoStack.isEmpty || !prevEntry.vectorLayers.isEmpty
        current.lastSummary = "Undo (\(undoStack.count) left)"
        session = current
        showStatusToast("Undone")
        return true
    }

    @discardableResult
    func redo() -> Bool {
        guard var current = session,
              let nextEntry = redoStack.popLast(),
              let nextBase = ImageCanvasEngine.decodeHistorySnapshot(nextEntry.rasterBaseData) else {
            return false
        }
        cancelBackgroundRefine()
        streamingUndoSnapshot = nil
        if let curRaster = rasterBaseData {
            undoStack.append(ImageCanvasHistoryEntry(rasterBaseData: curRaster, vectorLayers: vectorLayers))
            while undoStack.count > ImageCanvasEngine.maxUndoSteps {
                undoStack.removeFirst()
            }
        }
        rasterBaseData = nextEntry.rasterBaseData
        vectorLayers = nextEntry.vectorLayers
        activeVectorLayers = nextEntry.vectorLayers

        let origImg: UIImage? = originalSnapshot.flatMap { ImageCanvasEngine.decodeHistorySnapshot($0) }
        let display = nextEntry.vectorLayers.isEmpty
            ? nextBase
            : ImageCanvasEngine.compositeVectorLayers(nextEntry.vectorLayers, onto: nextBase, originalImage: origImg)
        let px = ImageCanvasEngine.pixelSize(of: display)
        current.currentImage = display
        current.imageRevision += 1
        current.imagePixelWidth = px.width
        current.imagePixelHeight = px.height
        current.canUndo = !undoStack.isEmpty
        current.canRedo = !redoStack.isEmpty
        current.undoCount = undoStack.count
        current.redoCount = redoStack.count
        current.vectorLayerCount = nextEntry.vectorLayers.count
        current.vectorLayerIds = nextEntry.vectorLayers.compactMap { ($0["id"] as? String) }.filter { !$0.isEmpty }
        current.hasOriginalComparison = true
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
        cancelBackgroundRefine()
        streamingUndoSnapshot = nil
        undoStack.removeAll()
        redoStack.removeAll()
        rasterBaseData = origData
        vectorLayers.removeAll()
        activeVectorLayers.removeAll()
        dragSnapshotEntry = nil
        viewportZoomScale = 1.0
        viewportPanX = 0.0
        viewportPanY = 0.0
        viewportRotationDegrees = 0.0
        let px = ImageCanvasEngine.pixelSize(of: origImage)
        current.currentImage = origImage
        current.imageRevision += 1
        current.imagePixelWidth = px.width
        current.imagePixelHeight = px.height
        current.canUndo = false
        current.canRedo = false
        current.undoCount = 0
        current.redoCount = 0
        current.vectorLayerCount = 0
        current.vectorLayerIds = []
        current.hasOriginalComparison = false
        current.streamingStatus = ""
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
        if let active = session {
            let savedRaster: Data
            if let existing = rasterBaseData, !existing.isEmpty {
                savedRaster = existing
            } else {
                savedRaster = ImageCanvasEngine.encodeHistorySnapshot(active.currentImage) ?? Data()
            }
            if !savedRaster.isEmpty {
                lastClosedSession = ArchivedImageCanvasSession(
                    windowId: active.windowId,
                    title: active.title,
                    source: active.source,
                    cameraLens: active.cameraLens,
                    bounds: active.bounds,
                    originalSnapshot: originalSnapshot,
                    rasterBaseData: savedRaster,
                    vectorLayers: vectorLayers,
                    undoStack: undoStack,
                    redoStack: redoStack,
                    lastSummary: active.lastSummary
                )
                hasArchivedSession = true
            }
        }
        cancelBackgroundRefine()
        streamingUndoSnapshot = nil
        toastTask?.cancel()
        toastTask = nil
        session = nil
        originalSnapshot = nil
        rasterBaseData = nil
        vectorLayers.removeAll()
        activeVectorLayers.removeAll()
        dragSnapshotEntry = nil
        undoStack.removeAll()
        redoStack.removeAll()
        viewportZoomScale = 1.0
        viewportPanX = 0.0
        viewportPanY = 0.0
        viewportRotationDegrees = 0.0
        statusToast = ""
    }

    // MARK: - Programmatic & Interactive Viewport Gestures (Zoom, Pan, Rotate, Reset)

    private static func normalizeViewportRotation(_ degrees: Double) -> Double {
        guard degrees.isFinite else { return 0.0 }
        var normalized = degrees.truncatingRemainder(dividingBy: 360.0)
        if abs(normalized) < 0.0001 {
            normalized = 0.0
        }
        return max(-360.0, min(360.0, normalized))
    }

    func setViewportZoom(_ scale: Double) {
        guard scale.isFinite else { return }
        let clamped = max(Self.minViewportZoom, min(Self.maxViewportZoom, scale))
        viewportZoomScale = clamped
        if clamped <= 1.01 {
            viewportPanX = 0.0
            viewportPanY = 0.0
        }
    }

    func setViewportPan(x: Double, y: Double) {
        if x.isFinite {
            viewportPanX = max(-Self.maxViewportPan, min(Self.maxViewportPan, x))
        }
        if y.isFinite {
            viewportPanY = max(-Self.maxViewportPan, min(Self.maxViewportPan, y))
        }
    }

    func setViewportRotation(_ degrees: Double) {
        viewportRotationDegrees = Self.normalizeViewportRotation(degrees)
    }

    @discardableResult
    func applyPinchZoom(direction: String, scaleFactor: Double? = nil) -> String {
        let dir = direction
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")

        let isZoomOut = (
            dir == "in"
                || dir == "pinch_in"
                || dir == "zoom_out"
                || dir == "shrink"
                || dir == "contract"
                || dir == "closer"
        )

        let multiplier: Double
        if let explicit = scaleFactor, explicit.isFinite, explicit > 0.0 {
            if isZoomOut {
                multiplier = explicit > 1.0 ? (1.0 / explicit) : explicit
            } else {
                multiplier = explicit >= 1.0 ? explicit : max(0.15, explicit)
            }
        } else {
            let step: Double
            switch dir {
            case "small", "slight", "subtle":
                step = 1.25
            case "large", "big", "strong", "far":
                step = 2.25
            case "medium", "normal", "default":
                step = 1.6
            default:
                step = 1.5
            }
            multiplier = isZoomOut ? (1.0 / step) : step
        }

        let nextZoom = max(Self.minViewportZoom, min(Self.maxViewportZoom, viewportZoomScale * multiplier))
        viewportZoomScale = nextZoom
        if nextZoom <= 1.01 {
            viewportPanX = 0.0
            viewportPanY = 0.0
        }
        if session != nil {
            showStatusToast(String(format: "Zoom %.2f×", viewportZoomScale))
        }
        return String(
            format: "Adjusted canvas viewport zoom to %.2f× (pan %.0f, %.0f; rotation %.0f°).",
            viewportZoomScale,
            viewportPanX,
            viewportPanY,
            viewportRotationDegrees
        )
    }

    @discardableResult
    func applyPan(dx: Double, dy: Double) -> String {
        let safeDx = dx.isFinite ? dx : 0.0
        let safeDy = dy.isFinite ? dy : 0.0
        viewportPanX = max(-Self.maxViewportPan, min(Self.maxViewportPan, viewportPanX + safeDx))
        viewportPanY = max(-Self.maxViewportPan, min(Self.maxViewportPan, viewportPanY + safeDy))
        if session != nil {
            showStatusToast(String(format: "Pan (%.0f, %.0f)", viewportPanX, viewportPanY))
        }
        return String(
            format: "Panned canvas viewport to (%.0f, %.0f) at %.2f× zoom.",
            viewportPanX,
            viewportPanY,
            viewportZoomScale
        )
    }

    @discardableResult
    func applyRotate(degrees: Double) -> String {
        let safeDeg = degrees.isFinite ? degrees : 0.0
        viewportRotationDegrees = Self.normalizeViewportRotation(viewportRotationDegrees + safeDeg)
        if session != nil {
            showStatusToast(String(format: "Rotated %.0f°", viewportRotationDegrees))
        }
        return String(
            format: "Rotated canvas viewport to %.1f° (delta %+.1f°).",
            viewportRotationDegrees,
            safeDeg
        )
    }

    @discardableResult
    func resetViewport() -> String {
        viewportZoomScale = 1.0
        viewportPanX = 0.0
        viewportPanY = 0.0
        viewportRotationDegrees = 0.0
        if session != nil {
            showStatusToast("Viewport reset")
        }
        return "Reset canvas viewport to 1.00× zoom, (0, 0) pan, 0° rotation."
    }

    // MARK: - Live Streaming & Managed Background Pass-2 Refinement

    func setStreamingStatus(_ status: String) {
        guard var current = session else { return }
        current.streamingStatus = status
        session = current
    }

    func cancelBackgroundRefine() {
        bgRefineTask?.cancel()
        bgRefineTask = nil
        if var current = session, current.streamingStatus == "refining" {
            current.streamingStatus = ""
            session = current
        }
    }

    func startStreamingEdit(status: String = "scanning") {
        guard var current = session else { return }
        cancelBackgroundRefine()
        let curRasterData: Data
        if let existing = rasterBaseData, !existing.isEmpty {
            curRasterData = existing
        } else {
            curRasterData = ImageCanvasEngine.encodeHistorySnapshot(current.currentImage) ?? Data()
        }
        streamingUndoSnapshot = ImageCanvasHistoryEntry(rasterBaseData: curRasterData, vectorLayers: vectorLayers)
        current.streamingStatus = status
        session = current
    }

    @discardableResult
    func appendStreamedVectorOps(
        _ ops: [[String: Any]],
        defaultBrush: DrawBrush = .marker
    ) -> Int {
        guard var current = session, !ops.isEmpty else { return 0 }
        let curRasterImage: UIImage
        if let existingData = rasterBaseData, let decoded = ImageCanvasEngine.decodeHistorySnapshot(existingData) {
            curRasterImage = decoded
        } else {
            curRasterImage = ImageCanvasEngine.normalizeWorkingImage(current.currentImage, maxDim: ImageCanvasEngine.maxWorkingDimension)
            rasterBaseData = ImageCanvasEngine.encodeHistorySnapshot(curRasterImage)
        }

        let existingIds = Set(vectorLayers.compactMap { ($0["id"] as? String) }.filter { !$0.isEmpty })
        let expanded = ImageCanvasEngine.expandVectorDrawOperations(
            ops,
            existingIds: existingIds,
            defaultBrush: defaultBrush
        )
        guard !expanded.isEmpty else { return 0 }

        if let snap = streamingUndoSnapshot {
            undoStack.append(snap)
            while undoStack.count > ImageCanvasEngine.maxUndoSteps {
                undoStack.removeFirst()
            }
            redoStack.removeAll()
            streamingUndoSnapshot = nil
        }

        var addedCount = 0
        for layer in expanded {
            if vectorLayers.count >= ImageCanvasEngine.maxShapes { break }
            vectorLayers.append(layer)
            addedCount += 1
        }
        guard addedCount > 0 else { return 0 }

        activeVectorLayers = vectorLayers
        let origImg: UIImage? = originalSnapshot.flatMap { ImageCanvasEngine.decodeHistorySnapshot($0) }
        let composited = ImageCanvasEngine.compositeVectorLayers(vectorLayers, onto: curRasterImage, originalImage: origImg)
        let px = ImageCanvasEngine.pixelSize(of: composited)

        current.currentImage = composited
        current.imageRevision += 1
        current.imagePixelWidth = px.width
        current.imagePixelHeight = px.height
        current.canUndo = !undoStack.isEmpty
        current.canRedo = !redoStack.isEmpty
        current.undoCount = undoStack.count
        current.redoCount = redoStack.count
        current.vectorLayerCount = vectorLayers.count
        current.vectorLayerIds = vectorLayers.compactMap { ($0["id"] as? String) }.filter { !$0.isEmpty }
        current.hasOriginalComparison = true
        current.streamingStatus = "drawing"
        session = current
        return addedCount
    }

    func finishStreamingEdit(status: String = "", summary: String? = nil) {
        streamingUndoSnapshot = nil
        guard var current = session else { return }
        current.streamingStatus = status
        if let summaryText = summary, !summaryText.isEmpty {
            current.lastSummary = summaryText
        }
        session = current
        if let summaryText = summary, !summaryText.isEmpty {
            showStatusToast(summaryText)
        }
    }

    func launchBackgroundRefine(
        expectedWindowId: String,
        operation: @escaping @Sendable () async -> Void
    ) {
        guard var current = session, current.windowId == expectedWindowId else { return }
        bgRefineTask?.cancel()
        current.streamingStatus = "refining"
        session = current
        let task = Task { [weak self] in
            await operation()
            await MainActor.run { [weak self] in
                guard let self else { return }
                self.bgRefineTask = nil
                if var cur = self.session,
                   cur.windowId == expectedWindowId,
                   cur.streamingStatus == "refining" {
                    cur.streamingStatus = ""
                    self.session = cur
                }
            }
        }
        bgRefineTask = task
    }

    @discardableResult
    func applyBackgroundVerificationResponse(
        expectedWindowId: String,
        rawVerify: String,
        defaultBrush: DrawBrush = .marker
    ) -> Int {
        guard var current = session,
              current.windowId == expectedWindowId else {
            return 0
        }
        let verdict = ImageCanvasEngine.parseVerificationResponse(rawVerify)
        if verdict.approved || verdict.patches.isEmpty {
            current.streamingStatus = ""
            session = current
            return 0
        }
        guard let curRasterData = rasterBaseData,
              let baseImg = ImageCanvasEngine.decodeHistorySnapshot(curRasterData) else {
            current.streamingStatus = ""
            session = current
            return 0
        }
        let patched = ImageCanvasEngine.applyVectorPatches(
            to: vectorLayers,
            patches: verdict.patches,
            defaultBrush: defaultBrush
        )
        guard patched.modifiedCount > 0 else {
            current.streamingStatus = ""
            session = current
            return 0
        }
        vectorLayers = patched.layers
        activeVectorLayers = patched.layers
        let origImg: UIImage? = originalSnapshot.flatMap { ImageCanvasEngine.decodeHistorySnapshot($0) }
        let composited = patched.layers.isEmpty
            ? baseImg
            : ImageCanvasEngine.compositeVectorLayers(patched.layers, onto: baseImg, originalImage: origImg)
        let px = ImageCanvasEngine.pixelSize(of: composited)

        current.currentImage = composited
        current.imageRevision += 1
        current.imagePixelWidth = px.width
        current.imagePixelHeight = px.height
        current.vectorLayerCount = patched.layers.count
        current.vectorLayerIds = patched.layers.compactMap { ($0["id"] as? String) }.filter { !$0.isEmpty }
        current.streamingStatus = ""
        current.lastSummary = "Refined \(patched.modifiedCount) adjustment(s)"
        session = current
        showStatusToast(current.lastSummary)
        return patched.modifiedCount
    }

    /// Decodes a Sendable JSON array `Data` payload on MainActor and appends streamed vector ops.
    @discardableResult
    func appendStreamedVectorOpsJson(
        _ data: Data,
        defaultBrush: DrawBrush = .marker
    ) -> Int {
        guard let ops = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]],
              !ops.isEmpty else {
            return 0
        }
        return appendStreamedVectorOps(ops, defaultBrush: defaultBrush)
    }

    /// Decodes a Sendable JSON array `Data` payload on MainActor and applies raster/geometry ops.
    func applyOperationsJsonData(_ data: Data) {
        guard let ops = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]],
              !ops.isEmpty else {
            return
        }
        _ = applyOperations(ops)
    }

    /// Restores the last closed floating Image Canvas session with its raster base, editable vector layers, and history intact.
    @discardableResult
    func restoreLastSession() -> ImageCanvasSessionState? {
        guard let archived = lastClosedSession,
              let baseImg = ImageCanvasEngine.decodeHistorySnapshot(archived.rasterBaseData) else {
            return nil
        }
        cancelBackgroundRefine()
        streamingUndoSnapshot = nil
        originalSnapshot = archived.originalSnapshot
        rasterBaseData = archived.rasterBaseData
        vectorLayers = archived.vectorLayers
        activeVectorLayers = archived.vectorLayers
        undoStack = archived.undoStack
        redoStack = archived.redoStack
        dragSnapshotEntry = nil
        viewportZoomScale = 1.0
        viewportPanX = 0.0
        viewportPanY = 0.0
        viewportRotationDegrees = 0.0

        let origImg: UIImage? = archived.originalSnapshot.flatMap { ImageCanvasEngine.decodeHistorySnapshot($0) }
        let composited = archived.vectorLayers.isEmpty
            ? baseImg
            : ImageCanvasEngine.compositeVectorLayers(archived.vectorLayers, onto: baseImg, originalImage: origImg)
        let px = ImageCanvasEngine.pixelSize(of: composited)
        let clampedBounds = ImageCanvasEngine.clampWindowBounds(
            archived.bounds,
            workspaceWidth: Double(workspaceSize.width),
            workspaceHeight: Double(workspaceSize.height)
        )
        let layerIds = archived.vectorLayers.compactMap { ($0["id"] as? String) }.filter { !$0.isEmpty }
        let restored = ImageCanvasSessionState(
            windowId: archived.windowId,
            title: archived.title,
            source: archived.source,
            cameraLens: archived.cameraLens,
            currentImage: composited,
            imageRevision: 1,
            imagePixelWidth: px.width,
            imagePixelHeight: px.height,
            canUndo: !undoStack.isEmpty,
            canRedo: !redoStack.isEmpty,
            undoCount: undoStack.count,
            redoCount: redoStack.count,
            bounds: clampedBounds,
            isMinimized: false,
            lastSummary: "Restored \(archived.title) (\(archived.vectorLayers.count) layer(s))",
            vectorLayerCount: archived.vectorLayers.count,
            vectorLayerIds: layerIds,
            hasOriginalComparison: !undoStack.isEmpty || !archived.vectorLayers.isEmpty
        )
        session = restored
        showStatusToast("Restored \(restored.title)")
        return restored
    }

    /// Renders the active floating image canvas composited with its vector layers and light coordinate edge ticks
    /// in a single pass for Vision inspection/refinement.
    func renderCurrentCompositeForVision(
        lightEdgeTicksOnly: Bool = true,
        maxDimension: CGFloat = 1024.0,
        quality: CGFloat = 0.74
    ) -> Data? {
        guard let cur = session else { return nil }
        if !vectorLayers.isEmpty,
           let baseData = rasterBaseData,
           let baseImg = ImageCanvasEngine.decodeHistorySnapshot(baseData) {
            let resized = ImageCanvasEngine.normalizeWorkingImage(baseImg, maxDim: maxDimension)
            let origImg = originalSnapshot.flatMap { ImageCanvasEngine.decodeHistorySnapshot($0) }
            let composited = ImageCanvasEngine.compositeVectorLayers(vectorLayers, onto: resized, originalImage: origImg)
            let encoded = ImageCanvasEngine.encodeVisionJpegWithGrid(
                from: composited,
                maxDimension: maxDimension,
                quality: quality,
                drawGrid: true,
                lightEdgeTicksOnly: lightEdgeTicksOnly
            )
            return encoded.isEmpty ? nil : encoded
        }
        let encoded = ImageCanvasEngine.encodeVisionJpegWithGrid(
            from: cur.currentImage,
            maxDimension: maxDimension,
            quality: quality,
            drawGrid: true,
            lightEdgeTicksOnly: lightEdgeTicksOnly
        )
        return encoded.isEmpty ? nil : encoded
    }

    /// Serializes active non-destructive vector layers into compact JSON (omitting defaults) for fast Vision refinement.
    func currentVectorLayersJson() -> String {
        let rows: [[String: Any]] = vectorLayers.prefix(ImageCanvasEngine.maxShapes).map { (layer: [String: Any]) -> [String: Any] in
            let b = ImageCanvasEngine.vectorLayerBoundingBox01(layer)
            let x1i = Int((Double(b.minX) * 1000.0).rounded())
            let y1i = Int((Double(b.minY) * 1000.0).rounded())
            let x2i = Int((Double(b.maxX) * 1000.0).rounded())
            let y2i = Int((Double(b.maxY) * 1000.0).rounded())
            var entry: [String: Any] = [
                "id": ImageCanvasEngine.firstString(in: layer, keys: ["id", "shape_id"]),
                "type": ImageCanvasEngine.firstString(in: layer, keys: ["shape", "type"]),
                "box": [x1i, y1i, x2i, y2i],
                "color": ImageCanvasEngine.firstString(in: layer, keys: ["color"])
            ]
            let grp = VisualOverlayParser.normalizeGroupName(ImageCanvasEngine.firstString(in: layer, keys: ["group", "group_id"]))
            if !grp.isEmpty { entry["group"] = grp }
            let brushStr = ImageCanvasEngine.firstString(in: layer, keys: ["brush", "brush_style"]).lowercased()
            if !brushStr.isEmpty && brushStr != "marker" { entry["brush"] = brushStr }
            if let rot = ImageCanvasEngine.firstDouble(in: layer, keys: ["rotation", "angle"]), abs(rot) >= 0.1 {
                entry["rotation"] = Int(rot.rounded())
            }
            if let op = ImageCanvasEngine.firstDouble(in: layer, keys: ["opacity", "alpha"]), op < 0.99 {
                entry["opacity"] = (op * 100.0).rounded() / 100.0
            }
            if ImageCanvasEngine.firstBool(in: layer, keys: ["fill", "filled"]) == true { entry["fill"] = true }
            let lbl = ImageCanvasEngine.firstString(in: layer, keys: ["label"])
            if !lbl.isEmpty { entry["label"] = lbl }
            let txt = ImageCanvasEngine.firstString(in: layer, keys: ["text"])
            if !txt.isEmpty { entry["text"] = String(txt.prefix(80)) }
            return entry
        }
        guard let data = try? JSONSerialization.data(withJSONObject: rows),
              let jsonStr = String(data: data, encoding: .utf8) else {
            return "[]"
        }
        return jsonStr
    }

    // MARK: - Save to Photos, Vision Export & Active Window Snapshot

    private func flattenedImageForExport() -> UIImage? {
        guard let cur = session else { return nil }
        if !vectorLayers.isEmpty,
           let baseData = rasterBaseData,
           let baseImg = ImageCanvasEngine.decodeHistorySnapshot(baseData) {
            let origImg = originalSnapshot.flatMap { ImageCanvasEngine.decodeHistorySnapshot($0) }
            return ImageCanvasEngine.compositeVectorLayers(vectorLayers, onto: baseImg, originalImage: origImg)
        }
        return cur.currentImage
    }

    func saveToPhotos(completion: ((Bool, String) -> Void)? = nil) {
        guard let image = flattenedImageForExport() else {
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
        guard let image = flattenedImageForExport() else {
            return (false, "No active image window to save.")
        }
        let (ok, msg) = await PhotoAlbumSaveBridge.save(image)
        showStatusToast(ok ? "Saved to Photos" : msg)
        return (ok, msg)
    }

    func currentImageJpegForVision() -> Data? {
        guard let image = session?.currentImage else { return nil }
        return ImageCanvasEngine.encodeForVision(image, maxDim: 1024.0, quality: 0.74)
    }

    /// Single-pass 1024px Vision JPEG + calibration grid directly from the in-memory canvas `UIImage`
    /// (zero intermediate JPEG encode/decode).
    func currentImageVisionJpegWithGrid(
        maxDimension: CGFloat = 1024.0,
        quality: CGFloat = 0.74,
        drawGrid: Bool = true,
        lightEdgeTicksOnly: Bool = false
    ) -> Data? {
        guard let image = session?.currentImage else { return nil }
        let data = ImageCanvasEngine.encodeVisionJpegWithGrid(
            from: image,
            maxDimension: maxDimension,
            quality: quality,
            drawGrid: drawGrid,
            lightEdgeTicksOnly: lightEdgeTicksOnly
        )
        return data.isEmpty ? nil : data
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

/// Actor-isolated SSE stream coalescer for `EditImageWindowTool` (45ms flush window, Sendable `Data` batches).
private actor CanvasStreamOpCoalescer {
    private let extractor = IncrementalShapeStreamExtractor(maxItems: ImageCanvasEngine.maxOperationsPerCall)
    private let explicitBrush: String
    private let minFlushIntervalNs: UInt64 = 45_000_000
    private var pendingDrawOps: [[String: Any]] = []
    private var lastFlushNs: UInt64 = 0
    private var totalOpCount: Int = 0
    private var drawOpCount: Int = 0

    init(explicitBrush: String) {
        self.explicitBrush = explicitBrush
    }

    func ingest(_ delta: String) -> (drawBatchJson: Data?, rasterBatchJson: Data?) {
        let dicts = extractor.feed(delta)
        guard !dicts.isEmpty else { return (nil, nil) }

        var rasterOps: [[String: Any]] = []
        for rawDict in dicts {
            if totalOpCount >= ImageCanvasEngine.maxOperationsPerCall { break }
            var op = rawDict
            if !explicitBrush.isEmpty && op["brush"] == nil && op["brush_style"] == nil {
                op["brush"] = explicitBrush
            }
            totalOpCount += 1
            if ImageCanvasEngine.isVectorDrawOperation(op) {
                drawOpCount += 1
                pendingDrawOps.append(op)
            } else {
                rasterOps.append(op)
            }
        }

        // If a raster op arrives, flush any preceding draw ops immediately so operation order stays exact
        if !rasterOps.isEmpty {
            let drawData = serializeBatch(pendingDrawOps)
            pendingDrawOps.removeAll()
            lastFlushNs = DispatchTime.now().uptimeNanoseconds
            let rasterData = serializeBatch(rasterOps)
            return (drawData, rasterData)
        }

        guard !pendingDrawOps.isEmpty else { return (nil, nil) }
        let nowNs = DispatchTime.now().uptimeNanoseconds
        if lastFlushNs == 0 || (nowNs &- lastFlushNs) >= minFlushIntervalNs {
            let drawData = serializeBatch(pendingDrawOps)
            pendingDrawOps.removeAll()
            lastFlushNs = nowNs
            return (drawData, nil)
        }
        return (nil, nil)
    }

    func flushRemaining() -> (pendingDrawJson: Data?, totalCount: Int, drawCount: Int) {
        let drawData = serializeBatch(pendingDrawOps)
        pendingDrawOps.removeAll()
        return (drawData, totalOpCount, drawOpCount)
    }

    private func serializeBatch(_ ops: [[String: Any]]) -> Data? {
        guard !ops.isEmpty else { return nil }
        return try? JSONSerialization.data(withJSONObject: ops)
    }
}

/// Edits or draws directly onto the image displayed inside the floating image canvas window,
/// supporting 25+ direct JSON ops, non-destructive editable vector layers, single-pass 1024px Calibration-Grid
/// Vision streaming with non-blocking Pass-2 visual self-verification, AND Gemini native AI generative paint.
struct EditImageWindowTool: JarvisTool {
    private let canvasStore: ImageCanvasStore

    init(store: ImageCanvasStore) {
        self.canvasStore = store
    }

    /// Builds the compact v6.3.0 Vision Canvas planner prompt enforcing early `"title"` before `"operations":[...]`,
    /// integer `0..1000` coordinates only, and omission of redundant defaults.
    static func buildVisionPlannerPrompt(prompt: String, defaultBrush: DrawBrush) -> String {
        return """
        Inspect the attached image and generate compact edit/draw operations to fulfill: "\(prompt)"
        Reference image has a temporary 10x10 0..1000 calibration grid (100..900 lines & edge ticks) ONLY for coordinate reading — NEVER draw the grid.
        Default draw brush: \(defaultBrush.rawValue)

        Output STRICTLY compact single-line minified JSON (NO markdown fences, NO prose, NO indentation):
        {"title":"Short 2-4 word title","operations":[...1 to 48 operation objects...]}
        CRITICAL COMPACT RULES:
        - Emit "title" FIRST before "operations":[...].
        - Use INTEGER 0..1000 coordinates ONLY (e.g. 240, NEVER decimals). Region boxes use [x1,y1,x2,y2].
        - OMIT redundant default keys (omit smooth:true, opacity:1, rotation:0, fill:false, dashed:false, shadow:false, and NEVER emit delay_ms).
        - Give every draw shape a concise semantic "id" (e.g. "hat_brim","arrow_1") and keep freehand strokes <= 28 integer [x,y] points.
        - For multi-part objects (e.g. a top hat, glasses, or labeled diagram part), assign a shared concise "group" tag (e.g. "group":"top_hat") to all shapes in that object so they transform together.
        Geometry: {"op":"crop","box":[x1,y1,x2,y2]} | {"op":"crop","aspect":"1:1|16:9|4:3|9:16"} | {"op":"rotate","degrees":90} | {"op":"flip","direction":"horizontal|vertical"} | {"op":"resize","width":800,"height":600} | {"op":"border","width":18,"color":"amber|#RRGGBB"}
        Tone & Filters: {"op":"brightness","value":0.2} | {"op":"contrast","value":1.3} | {"op":"saturation","value":1.4} | {"op":"warmth","value":0.35} | {"op":"sharpness","value":0.8} | {"op":"auto_enhance"} | {"op":"grayscale"} | {"op":"sepia","intensity":0.85} | {"op":"invert"} | {"op":"blur","radius":10} | {"op":"pixelate","scale":18} | {"op":"posterize","levels":6} | {"op":"vignette","intensity":1.2} | {"op":"sketch","intensity":3.5}
        Privacy & Focus: {"op":"blur_region","box":[x1,y1,x2,y2],"radius":20} | {"op":"pixelate_region","box":[x1,y1,x2,y2],"scale":18} | {"op":"redact_region","box":[x1,y1,x2,y2],"color":"black"} | {"op":"spotlight_region","box":[x1,y1,x2,y2],"shape":"rect|circle","color":"amber","dim_alpha":0.62}
        Caption & Non-Destructive Vector Draw (brushes: marker, highlighter, pen, neon, pencil, airbrush, calligraphy):
        - {"op":"caption","position":"bottom|top","text":"Caption text"}
        - {"op":"draw","id":"s1","shape":"freehand","points":[[x,y],...],"brush":"\(defaultBrush.rawValue)","color":"amber|cyan|yellow|red|emerald|pink|white|black|navy|#RRGGBB","stroke_width":5}
        - {"op":"draw","id":"a1","shape":"arrow|line","x1":200,"y1":200,"x2":500,"y2":450,"curve":0.15,"arrow_head":"single|double|hollow|dot","color":"amber","label":"Short"}
        - {"op":"draw","id":"r1","shape":"rect|rounded_rect","box":[x1,y1,x2,y2],"corner_radius":14,"color":"cyan"}
        - {"op":"draw","id":"c1","shape":"circle|ellipse","cx":500,"cy":500,"rx":120,"ry":90,"color":"yellow"}
        - {"op":"draw","id":"cv1","shape":"svg_path","svg_path":"M 200 600 Q 350 450 500 600","color":"cyan","stroke_width":5}
        - {"op":"draw","id":"co1","shape":"callout","box":[180,120,520,260],"tail":[480,380],"callout_style":"speech|thought","text":"Note","color":"cyan"}
        - {"op":"draw","id":"p1","shape":"polygon|star","cx":500,"cy":500,"radius":110,"inner_radius":50,"sides":5,"fill":true,"color":"yellow"}
        - {"op":"draw","id":"b1","shape":"bracket","x1":180,"y1":200,"x2":180,"y2":600,"brace_style":"curly|square","side":"left|right|top|bottom","label":"Group"}
        - {"op":"draw","id":"ic1","shape":"badge_icon","x":300,"y":240,"radius":24,"icon":"check|cross|warning|star|pin|1..9","color":"emerald"}
        - {"op":"draw","id":"t1","shape":"text","x":500,"y":120,"text":"Label","font_size":18,"color":"white"}
        - {"op":"draw","id":"n1","shape":"textbox","x":120,"y":180,"width":360,"title":"Header","text":"Multi-line\\ntext","box_style":"glass|paper|sticky|transparent|outline","align":"left|center|right","color":"navy|white|amber"}
        """
    }

    let spec = ToolSpec(
        name: "edit_image_window",
        description: "Edits or draws directly onto the active floating image canvas (pushed into a 20-step Undo/Redo stack with non-destructive editable vector layers). Pass 'operations_json' for instant deterministic ops (crop, rotate, flip, resize, border, brightness, contrast, saturation, warmth, sharpness, auto_enhance, grayscale, sepia, invert, blur, pixelate, posterize, vignette, sketch/edge_detect, blur_region, pixelate_region, redact_region, spotlight_region, caption, ai_paint, draw [freehand|line|arrow|rect|rounded_rect|circle|ellipse|text|textbox|svg_path|callout|polygon|star|bracket|badge_icon]), OR pass 'prompt' for Calibration-Grid Vision-guided editing/drawing (with automatic 2-pass self-verification) or mode='paint' for Gemini native photorealistic AI image editing.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "operations_json",
                "string",
                "JSON array of edit operations, e.g. '[{\"op\":\"auto_enhance\"},{\"op\":\"draw\",\"id\":\"arrow_1\",\"shape\":\"arrow\",\"x1\":200,\"y1\":200,\"x2\":550,\"y2\":450,\"color\":\"amber\",\"brush\":\"marker\",\"label\":\"Target\"}]' or '[{\"op\":\"ai_paint\",\"prompt\":\"Replace background with sunlit studio\"}]'."
            ),
            ToolParamSpec(
                "prompt",
                "string",
                "Natural-language Vision-guided edit, vector drawing, or AI generative paint instruction."
            ),
            ToolParamSpec(
                "mode",
                "string",
                "Editing mode for 'prompt': 'auto' (default — uses vector/filter pipeline or auto-selects AI paint for photorealistic/background/style requests), 'vector' (editable vector/filter ops), or 'paint' (Gemini native AI generative image editing).",
                enumValues: ["auto", "vector", "paint"]
            ),
            ToolParamSpec(
                "brush",
                "string",
                "Default brush style for draw operations: 'marker', 'highlighter', 'pen', 'neon', 'pencil', 'airbrush', 'calligraphy', or 'eraser'.",
                enumValues: ["marker", "highlighter", "pen", "neon", "pencil", "airbrush", "calligraphy", "eraser"]
            ),
            ToolParamSpec("verify", "boolean", "Optional 2-Pass visual self-verification toggle for Vision drawing prompts (auto-enables for complex sketches or >=5 shapes; set false to skip)."),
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
        let rawMode = ImageCanvasEngine.firstString(in: args, keys: ["mode"])
        let mode = rawMode.isEmpty ? "auto" : rawMode.lowercased()
        let verifyParam = ImageCanvasEngine.firstBool(in: args, keys: ["verify"])
        let rawComplexity = ImageCanvasEngine.firstString(in: args, keys: ["complexity"])
        let complexity = rawComplexity.isEmpty ? "auto" : rawComplexity

        var operations: [[String: Any]] = []
        if let directOpsVal = args["operations_json"] {
            operations = ImageCanvasEngine.parseOperationsArg(directOpsVal)
        } else if let altOpsVal = args["operations"] {
            operations = ImageCanvasEngine.parseOperationsArg(altOpsVal)
        }

        // Phase 4: Check for explicit `op: "ai_paint"` inside operations_json OR `mode: "paint"` / auto AI paint prompt
        if let aiPaintIdx = operations.firstIndex(where: {
            ImageCanvasEngine.firstString(in: $0, keys: ["op", "operation", "action"]).lowercased() == "ai_paint"
        }) {
            let paintOp = operations[aiPaintIdx]
            let paintPrompt = ImageCanvasEngine.firstString(in: paintOp, keys: ["prompt", "instruction", "text"])
            let resolvedPaintPrompt = paintPrompt.isEmpty ? prompt : paintPrompt
            guard !resolvedPaintPrompt.isEmpty else {
                return .fail("Operation 'ai_paint' requires a non-empty 'prompt'.")
            }
            let prefixOps = Array(operations[0..<aiPaintIdx])
            if !prefixOps.isEmpty {
                _ = await canvasStore.applyOperations(prefixOps)
            }
            let paintRes = await runAiPaint(prompt: resolvedPaintPrompt, windowId: activeSession.windowId, ctx: ctx)
            guard paintRes.success else { return paintRes }
            let suffixOps = (aiPaintIdx + 1 < operations.count) ? Array(operations[(aiPaintIdx + 1)...]) : []
            if !suffixOps.isEmpty {
                _ = await canvasStore.applyOperations(suffixOps)
            }
            return paintRes
        }

        if operations.isEmpty && !prompt.isEmpty && ImageCanvasEngine.shouldUseAiPaintMode(prompt: prompt, mode: mode) {
            return await runAiPaint(prompt: prompt, windowId: activeSession.windowId, ctx: ctx)
        }

        if operations.isEmpty && !prompt.isEmpty {
            let apiKey = ctx.keychain.getSecret(.geminiApiKey).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !apiKey.isEmpty else {
                return .fail("Gemini API key is required for Vision-guided image editing. Add it in Settings -> AI Engine.")
            }

            // t=0: Immediately display pulsing "Scanning..." badge in the floating canvas header
            await canvasStore.startStreamingEdit(status: "scanning")

            // Single-pass 1024px calibration grid JPEG directly from in-memory UIImage (zero double encode/decode)
            guard let calibratedJpeg = await canvasStore.currentImageVisionJpegWithGrid(
                maxDimension: 1024.0,
                quality: 0.74,
                drawGrid: true
            ) else {
                await canvasStore.finishStreamingEdit(status: "")
                return .fail("Could not encode current canvas image for Vision editing.")
            }

            let route = ModelRouter.route(
                text: prompt,
                settings: ctx.settingsProvider(),
                taskKind: .draw,
                requestedComplexity: complexity
            )
            let normComplexity = complexity.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let lowerModel = route.model.lowercased()
            let plannerThinking: ThinkingLevel
            if lowerModel.contains("neon") || (lowerModel.contains("carbon") && normComplexity != "frontier") {
                plannerThinking = .low
            } else {
                plannerThinking = route.thinkingLevel
            }

            let plannerClient = GeminiClient(
                provider: .gemini,
                apiKey: apiKey,
                model: route.model,
                thinkingLevel: plannerThinking
            )

            let plannerPrompt = Self.buildVisionPlannerPrompt(prompt: prompt, defaultBrush: defaultBrush)
            let plannerSystem = "You are J.A.R.V.I.S. Vision Studio Image Editor. Output strictly compact single-line JSON {\"title\":\"...\",\"operations\":[...]} with integer 0..1000 coordinates, omitting redundant defaults and delay_ms, aligned to the temporary calibration grid (never drawing the grid), zero prose and zero markdown fences."

            let coalescer = CanvasStreamOpCoalescer(explicitBrush: brushStr.isEmpty ? "" : defaultBrush.rawValue)
            let storeRef = canvasStore

            let rawJson = await plannerClient.analyzeImageStream(
                jpegData: calibratedJpeg,
                prompt: plannerPrompt,
                systemInstruction: plannerSystem,
                modelOverride: route.model,
                thinkingLevelOverride: plannerThinking,
                maxOutputTokens: 8192,
                responseMimeType: "application/json"
            ) { delta in
                let batches = await coalescer.ingest(delta)
                if let drawData = batches.drawBatchJson {
                    _ = await storeRef.appendStreamedVectorOpsJson(drawData, defaultBrush: defaultBrush)
                }
                if let rasterData = batches.rasterBatchJson {
                    await storeRef.applyOperationsJsonData(rasterData)
                }
            }

            let remaining = await coalescer.flushRemaining()
            if let tailDrawData = remaining.pendingDrawJson {
                _ = await canvasStore.appendStreamedVectorOpsJson(tailDrawData, defaultBrush: defaultBrush)
            }

            var appliedTotalCount = remaining.totalCount
            var appliedDrawCount = remaining.drawCount

            // Fallback safety net if model returned a single non-array object or non-standard JSON
            if appliedTotalCount == 0 && !rawJson.isEmpty {
                var parsedFallback = ImageCanvasEngine.parseOperationsJson(rawJson)
                if !brushStr.isEmpty {
                    parsedFallback = parsedFallback.map { (op: [String: Any]) -> [String: Any] in
                        var copy = op
                        if copy["brush"] == nil && copy["brush_style"] == nil {
                            copy["brush"] = defaultBrush.rawValue
                        }
                        return copy
                    }
                }
                if !parsedFallback.isEmpty,
                   let fallbackOut = await canvasStore.applyOperations(
                       parsedFallback,
                       summaryOverride: "Vision edit (\(parsedFallback.count) ops via \(route.model))"
                   ) {
                    appliedTotalCount = fallbackOut.applied.count
                    appliedDrawCount = parsedFallback.filter { ImageCanvasEngine.isVectorDrawOperation($0) }.count
                }
            }

            guard appliedTotalCount > 0 else {
                await canvasStore.finishStreamingEdit(status: "")
                return .fail("Vision image editor did not produce valid operations for '\(prompt)'.")
            }

            var streamVerifyNote = ""
            let windowId = activeSession.windowId
            if appliedDrawCount > 0,
               ImageCanvasEngine.shouldVerifyDrawing(
                   prompt: prompt,
                   complexity: complexity,
                   verifyParam: verifyParam,
                   routeTier: route.tier,
                   shapeCount: appliedDrawCount
               ) {
                let pass1Prompt = prompt
                let pass1ApiKey = apiKey
                let pass1Brush = defaultBrush
                await canvasStore.finishStreamingEdit(
                    status: "refining",
                    summary: "Vision edit (\(appliedTotalCount) ops via \(route.model))"
                )
                await canvasStore.launchBackgroundRefine(expectedWindowId: windowId) {
                    guard !Task.isCancelled else { return }
                    guard let previewJpeg = await storeRef.renderCurrentCompositeForVision(lightEdgeTicksOnly: true) else {
                        return
                    }
                    let layersJson = await storeRef.currentVectorLayersJson()
                    let verifierClient = GeminiClient(
                        provider: .gemini,
                        apiKey: pass1ApiKey,
                        model: GeminiModel.hydrogen.rawValue,
                        thinkingLevel: .low
                    )
                    let verifyPrompt = """
                    Inspect this Pass-1 canvas preview (with light 100..900 edge ticks ONLY for coordinate reference) against:
                    "\(pass1Prompt)"
                    Drawn vector layers: \(layersJson)
                    Check alignment, overlaps, clipping, and text legibility.
                    If clean and accurate, return strictly: {"ok":true}
                    Otherwise return compact integer 0..1000 JSON:
                    {"ok":false,"issues":"brief note","patches":[{"action":"move","shape_id":"...","dx":0,"dy":-40},{"action":"restyle","shape_id":"...","color":"cyan"},{"action":"delete","shape_id":"..."},{"action":"add","shape":{...}}]}
                    Or {"ok":false,"replace_all":[...full draw operations array...]}.
                    """
                    let verifySystem = "You are J.A.R.V.I.S. Visual QA Verifier. Output strictly compact JSON only."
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
                    _ = await storeRef.applyBackgroundVerificationResponse(
                        expectedWindowId: windowId,
                        rawVerify: rawVerify,
                        defaultBrush: pass1Brush
                    )
                }
                streamVerifyNote = " [refining in background]"
            } else {
                await canvasStore.finishStreamingEdit(
                    status: "",
                    summary: "Vision edit (\(appliedTotalCount) ops via \(route.model))"
                )
            }

            let updatedSession = await canvasStore.session
            let w = updatedSession?.imagePixelWidth ?? activeSession.imagePixelWidth
            let h = updatedSession?.imagePixelHeight ?? activeSession.imagePixelHeight
            let undoDepth = updatedSession?.undoCount ?? 0
            let layerIds = updatedSession?.vectorLayerIds ?? []
            let idsNote: String
            if layerIds.isEmpty {
                idsNote = ""
            } else {
                let shown = layerIds.prefix(12).joined(separator: ", ")
                let more = layerIds.count > 12 ? ", +\(layerIds.count - 12) more" : ""
                idsNote = ", shape_ids=[\(shown)\(more)]"
            }
            return .ok(
                "Applied \(appliedTotalCount) streamed operation(s) via \(route.model) (1024px grid)\(streamVerifyNote) to window '\(windowId)' (\(w)×\(h), undo_steps=\(undoDepth)\(idsNote))."
            )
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

        guard let outcome = await canvasStore.applyOperations(operations) else {
            return .fail("No active floating image window to edit.")
        }
        guard !outcome.applied.isEmpty else {
            let skipNote = outcome.skipped.isEmpty ? "" : " (skipped: \(outcome.skipped.joined(separator: ", ")))"
            return .fail("No valid image edit operations could be applied\(skipNote).")
        }

        let updatedSession = await canvasStore.session
        let undoDepth = updatedSession?.undoCount ?? 0
        let layerIds = updatedSession?.vectorLayerIds ?? []
        let idsNote: String
        if layerIds.isEmpty {
            idsNote = ""
        } else {
            let shown = layerIds.prefix(12).joined(separator: ", ")
            let more = layerIds.count > 12 ? ", +\(layerIds.count - 12) more" : ""
            idsNote = ", shape_ids=[\(shown)\(more)]"
        }
        let skippedNote = outcome.skipped.isEmpty ? "" : "; skipped: \(outcome.skipped.joined(separator: ", "))"
        return .ok(
            "Applied \(outcome.applied.count) operation(s) [\(outcome.applied.joined(separator: ", "))] to window '\(activeSession.windowId)' (\(outcome.width)×\(outcome.height), undo_steps=\(undoDepth)\(idsNote))\(skippedNote)."
        )
    }

    private func runAiPaint(
        prompt: String,
        windowId: String,
        ctx: ToolRuntimeContext
    ) async -> ToolExecutionOutput {
        let apiKey = ctx.keychain.getSecret(.geminiApiKey).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !apiKey.isEmpty else {
            return .fail("Gemini API key is required for AI generative paint mode. Add it in Settings -> AI Engine.")
        }
        guard let currentJpeg = await canvasStore.currentImageJpegForVision() else {
            return .fail("Could not encode current canvas image for AI paint.")
        }
        let client = GeminiClient(provider: .gemini, apiKey: apiKey)
        let result = await client.editImageWithAI(imageData: currentJpeg, prompt: prompt, mimeType: "image/jpeg")
        guard let paintedBytes = result.imageData,
              let paintedImg = UIImage(data: paintedBytes) else {
            return .fail("AI generative paint failed: \(result.text)")
        }
        let ok = await canvasStore.applyAiPaintedImage(paintedImg, summary: "AI Paint via \(result.modelUsed)")
        guard ok else {
            return .fail("Could not commit AI painted image to floating canvas window.")
        }
        let updated = await canvasStore.session
        let w = updated?.imagePixelWidth ?? 0
        let h = updated?.imagePixelHeight ?? 0
        let undoDepth = updated?.undoCount ?? 0
        let noteSuffix = result.text.isEmpty ? "" : " Note: \(String(result.text.prefix(160)))"
        return .ok("Applied AI generative paint via \(result.modelUsed) to window '\(windowId)' (\(w)×\(h), undo_steps=\(undoDepth)).\(noteSuffix)")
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

/// Unified conversational post-drawing editing tool (`modify_drawing` v6.1) operating seamlessly on BOTH
/// live screen overlays (`VisualOverlayStore`) AND floating image canvas vector layers (`ImageCanvasStore`).
/// Supports Vision-guided `refine`, visual `inspect`, atomic `batch`, group/single `scale`, post-close/expiry `restore`,
/// `move`, `restyle`, `delete`, `add`, `undo`/`redo`, `pin`/`unpin`, `promote_to_window`, and `list_shapes`.
struct ModifyDrawingTool: JarvisTool {
    private let overlayStore: VisualOverlayStore
    private let canvasStore: ImageCanvasStore

    init(overlayStore: VisualOverlayStore, canvasStore: ImageCanvasStore) {
        self.overlayStore = overlayStore
        self.canvasStore = canvasStore
    }

    let spec = ToolSpec(
        name: "modify_drawing",
        description: "Post-drawing editing tool for finished or active screen drawings and floating image window vector layers (auto-restores drawings expired within 5 minutes): Vision-guided 'refine' (inspects the composited finished drawing and applies multi-shape fixes in one undoable step), visual 'inspect', atomic 'batch' patches, group/multi-shape 'scale', 'rotate' (rigid shared-centroid rotation via angle_deg), 'move', 'restyle', 'delete', 'add', 'restore' (brings back a dismissed/expired screen drawing or closed image canvas), 'undo'/'redo', 'pin'/'unpin', 'promote_to_window', and 'list_shapes'.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "action",
                "string",
                "Modification action to perform.",
                required: true,
                enumValues: [
                    "refine", "inspect", "move", "scale", "rotate", "restyle", "delete", "add",
                    "batch", "restore", "undo", "redo", "pin", "unpin", "promote_to_window", "list_shapes"
                ]
            ),
            ToolParamSpec(
                "target",
                "string",
                "Target surface: 'auto' (default), 'screen' (live screen overlay), or 'image_window' (floating image canvas vector layers).",
                enumValues: ["auto", "screen", "image_window"]
            ),
            ToolParamSpec("shape_id", "string", "Semantic ID, prefix, group name, 'last', or 'all' (e.g. 'top_hat_brim', 'hat', 'all')."),
            ToolParamSpec("shape_ids", "string", "Optional comma-separated list or JSON array of shape IDs to transform together as one group."),
            ToolParamSpec("group", "string", "Optional semantic group name (e.g. 'top_hat') matching all shapes belonging to that object."),
            ToolParamSpec("angle_deg", "number", "Relative clockwise rotation delta in degrees for action='rotate' (e.g. 15 to tilt right, -15 to tilt left)."),
            ToolParamSpec("prompt", "string", "Natural-language Vision refinement instruction for action='refine' (e.g. 'Tilt the hat slightly right, make the band gold, and add a monocle')."),
            ToolParamSpec("question", "string", "Visual question to answer about the composited finished drawing for action='inspect'."),
            ToolParamSpec("scale_factor", "number", "Scale multiplier for action='scale' (e.g. 1.25 to enlarge 25%, 0.8 to shrink 20%; clamped 0.15..5.0)."),
            ToolParamSpec("patches_json", "string", "JSON array of surgical patch objects (move, scale, rotate, restyle, delete, add, replace_all) applied atomically in one undoable step for action='batch'."),
            ToolParamSpec("dx", "number", "Horizontal shift in 0..1000 (or 0..1) units for action='move'."),
            ToolParamSpec("dy", "number", "Vertical shift in 0..1000 (or 0..1) units for action='move'."),
            ToolParamSpec("x", "number", "Absolute target center X in 0..1000 (or 0..1) units for action='move'."),
            ToolParamSpec("y", "number", "Absolute target center Y in 0..1000 (or 0..1) units for action='move'."),
            ToolParamSpec("color", "string", "New stroke/accent color name or #RRGGBB hex for action='restyle'."),
            ToolParamSpec(
                "brush",
                "string",
                "New brush style for action='restyle' or 'add'.",
                enumValues: ["marker", "highlighter", "pen", "neon", "pencil", "airbrush", "calligraphy", "eraser"]
            ),
            ToolParamSpec("stroke_width", "number", "New stroke width (1..36) for action='restyle'."),
            ToolParamSpec("opacity", "number", "New opacity (0.05..1.0) for action='restyle'."),
            ToolParamSpec("rotation", "number", "Absolute rotation angle in degrees for action='rotate' or 'restyle'."),
            ToolParamSpec("fill", "boolean", "Toggle shape fill for action='restyle'."),
            ToolParamSpec("text", "string", "Updated text content for action='restyle'."),
            ToolParamSpec("shapes_json", "string", "JSON array/object of shape(s) to add for action='add'."),
            ToolParamSpec("window_id", "string", "Optional target floating image window ID."),
            ToolParamSpec("overlay_id", "string", "Optional target screen draw overlay ID.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = ImageCanvasEngine.firstString(in: args, keys: ["action"])
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
        guard !action.isEmpty else {
            return .fail("Missing required 'action' for modify_drawing.")
        }

        let rawTarget = ImageCanvasEngine.firstString(in: args, keys: ["target"]).lowercased()
        let overlayIdArg = ImageCanvasEngine.firstString(in: args, keys: ["overlay_id"])
        let windowIdArg = ImageCanvasEngine.firstString(in: args, keys: ["window_id"])
        let shapeIdArg = ImageCanvasEngine.firstString(in: args, keys: ["shape_id", "id"])
        let groupArg = ImageCanvasEngine.firstString(in: args, keys: ["group", "group_id"])
        let shapeIdsRaw = args["shape_ids"]

        // Post-completion archive restore (works even when no drawing is currently active!)
        if action == "restore" {
            return await handleRestore(
                rawTarget: rawTarget,
                overlayId: overlayIdArg,
                windowId: windowIdArg
            )
        }

        // Actions exclusive to screen overlays (auto-restore within 5 min if recently expired)
        if action == "pin" || action == "unpin" {
            let shouldPin = (action == "pin")
            let targetOverlayId = overlayIdArg.isEmpty ? nil : overlayIdArg
            _ = await overlayStore.ensureActiveOrAutoRestoreDrawing(overlayId: targetOverlayId)
            let ok = await overlayStore.setPinned(id: targetOverlayId, pinned: shouldPin)
            guard ok else {
                return .fail("No active screen drawing overlay found to \(action).")
            }
            return .ok(shouldPin
                ? "Pinned screen drawing (auto-expiry disabled until unpinned or cleared)."
                : "Unpinned screen drawing (auto-expiry timer resumed).")
        }

        if action == "promote_to_window" {
            let targetOverlayId = overlayIdArg.isEmpty ? nil : overlayIdArg
            _ = await overlayStore.ensureActiveOrAutoRestoreDrawing(overlayId: targetOverlayId)
            return await promoteScreenOverlayToWindow(overlayId: targetOverlayId, ctx: ctx)
        }

        let allowsAutoRestore = [
            "move", "shift", "translate", "scale", "resize", "rotate", "tilt", "turn",
            "restyle", "style", "update", "edit", "delete", "remove", "erase",
            "add", "append", "insert", "batch", "refine", "inspect", "list_shapes"
        ].contains(action)

        // Resolve target surface ("screen" vs "image_window"), auto-restoring recently archived screen drawings within 5m
        let resolvedTarget = await resolveTarget(
            rawTarget: rawTarget,
            overlayId: overlayIdArg,
            windowId: windowIdArg,
            shapeId: shapeIdArg.isEmpty ? groupArg : shapeIdArg,
            allowAutoRestore: allowsAutoRestore
        )
        guard let targetSurface = resolvedTarget else {
            return .fail("No active screen drawing or floating image window found. Use action='restore' if a finished drawing was dismissed or closed.")
        }

        if action == "undo" {
            if targetSurface == "image_window" {
                let ok = await canvasStore.undo()
                return ok ? .ok("Undid last edit on floating image window.") : .fail("Nothing to undo on floating image window.")
            }
            let ok = await overlayStore.undo()
            return ok ? .ok("Undid last screen drawing change.") : .fail("Nothing to undo on screen drawing.")
        }

        if action == "redo" {
            if targetSurface == "image_window" {
                let ok = await canvasStore.redo()
                return ok ? .ok("Redid edit on floating image window.") : .fail("Nothing to redo on floating image window.")
            }
            let ok = await overlayStore.redo()
            return ok ? .ok("Redid screen drawing change.") : .fail("Nothing to redo on screen drawing.")
        }

        if action == "list_shapes" {
            if targetSurface == "image_window" {
                let items = await canvasStore.listVectorLayerSummaries()
                guard !items.isEmpty else {
                    return .ok("Floating image window has 0 editable vector layers.")
                }
                let lines = items.map { (row: (id: String, type: String, color: String, label: String)) -> String in
                    let lbl = row.label.isEmpty ? "" : " \"\(row.label)\""
                    return "\(row.id) (\(row.type), \(row.color.isEmpty ? "default" : row.color))\(lbl)"
                }
                return .ok("Image window editable layers (\(items.count)): \(lines.joined(separator: "; ")).")
            } else {
                let shapes = await overlayStore.allActiveDrawShapes(overlayId: overlayIdArg.isEmpty ? nil : overlayIdArg)
                guard !shapes.isEmpty else {
                    return .ok("No active screen drawing shapes.")
                }
                let lines = shapes.map { (s: DrawShape) -> String in
                    let lbl = s.label.isEmpty ? (s.text.isEmpty ? "" : " \"\(String(s.text.prefix(24)))\"") : " \"\(s.label)\""
                    return "\(s.id) (\(s.type), \(s.brush.rawValue), \(s.color.isEmpty ? "theme" : s.color))\(lbl)"
                }
                return .ok("Screen drawing shapes (\(shapes.count)): \(lines.joined(separator: "; ")).")
            }
        }

        if action == "inspect" {
            let rawQ = ImageCanvasEngine.firstString(in: args, keys: ["question", "prompt"])
            let question = rawQ.isEmpty
                ? "Inspect the finished drawing composited over the scene. Summarize what is drawn, its colors, placement, and any alignment or legibility issues."
                : rawQ
            return await handleInspect(
                targetSurface: targetSurface,
                overlayId: overlayIdArg.isEmpty ? nil : overlayIdArg,
                question: question,
                ctx: ctx
            )
        }

        if action == "refine" {
            let prompt = ImageCanvasEngine.firstString(in: args, keys: ["prompt", "question"])
            guard !prompt.isEmpty else {
                return .fail("Provide a 'prompt' describing how to refine the drawing for action='refine'.")
            }
            let brushStr = ImageCanvasEngine.firstString(in: args, keys: ["brush"])
            let defaultBrush = brushStr.isEmpty ? DrawBrush.marker : DrawBrush.fromWire(brushStr)
            return await handleRefine(
                targetSurface: targetSurface,
                overlayId: overlayIdArg.isEmpty ? nil : overlayIdArg,
                prompt: prompt,
                defaultBrush: defaultBrush,
                ctx: ctx
            )
        }

        if action == "batch" {
            var patches: [[String: Any]] = []
            if let arr = args["patches_json"] as? [Any] {
                patches = arr.compactMap { $0 as? [String: Any] }
            } else if let arr = args["patches"] as? [Any] {
                patches = arr.compactMap { $0 as? [String: Any] }
            } else {
                let rawStr = ImageCanvasEngine.firstString(in: args, keys: ["patches_json", "patches"])
                patches = ImageCanvasEngine.parsePatchesJson(rawStr)
            }
            guard !patches.isEmpty else {
                return .fail("Provide a valid JSON array in 'patches_json' for action='batch'.")
            }
            let brushStr = ImageCanvasEngine.firstString(in: args, keys: ["brush"])
            let defaultBrush = brushStr.isEmpty ? DrawBrush.marker : DrawBrush.fromWire(brushStr)
            return await applyAtomicPatches(
                targetSurface: targetSurface,
                overlayId: overlayIdArg.isEmpty ? nil : overlayIdArg,
                patches: patches,
                defaultBrush: defaultBrush,
                actionLabel: "batch (\(patches.count) patch(es))"
            )
        }

        if action == "scale" || action == "resize" {
            guard let scaleFactor = ImageCanvasEngine.firstDouble(in: args, keys: ["scale_factor", "scale", "factor", "scaleFactor"]),
                  scaleFactor.isFinite, scaleFactor > 0.0 else {
                return .fail("Provide a positive numeric 'scale_factor' (e.g. 1.25 or 0.8) for action='scale'.")
            }
            var patch: [String: Any] = [
                "action": "scale",
                "scale_factor": scaleFactor
            ]
            if !shapeIdArg.isEmpty { patch["shape_id"] = shapeIdArg }
            if !groupArg.isEmpty { patch["group"] = groupArg }
            if let sids = shapeIdsRaw { patch["shape_ids"] = sids }
            return await applyAtomicPatches(
                targetSurface: targetSurface,
                overlayId: overlayIdArg.isEmpty ? nil : overlayIdArg,
                patches: [patch],
                defaultBrush: .marker,
                actionLabel: "scale"
            )
        }

        if action == "rotate" || action == "tilt" || action == "turn" {
            let angleDeg = ImageCanvasEngine.firstDouble(in: args, keys: ["angle_deg", "angleDeg", "delta_deg", "degrees", "angle"])
            let absRot = ImageCanvasEngine.firstDouble(in: args, keys: ["rotation"])
            guard angleDeg != nil || absRot != nil else {
                return .fail("Provide numeric 'angle_deg' (e.g. 15 or -15) or 'rotation' for action='rotate'.")
            }
            var patch: [String: Any] = ["action": "rotate"]
            if let a = angleDeg { patch["angle_deg"] = a }
            if let r = absRot { patch["rotation"] = r }
            if !shapeIdArg.isEmpty { patch["shape_id"] = shapeIdArg }
            if !groupArg.isEmpty { patch["group"] = groupArg }
            if let sids = shapeIdsRaw { patch["shape_ids"] = sids }
            return await applyAtomicPatches(
                targetSurface: targetSurface,
                overlayId: overlayIdArg.isEmpty ? nil : overlayIdArg,
                patches: [patch],
                defaultBrush: .marker,
                actionLabel: "rotate"
            )
        }

        // Build unified patch dictionary for move / restyle / delete / add
        var patch: [String: Any] = ["action": action]
        if !shapeIdArg.isEmpty { patch["shape_id"] = shapeIdArg }
        if !groupArg.isEmpty { patch["group"] = groupArg }
        if let sids = shapeIdsRaw { patch["shape_ids"] = sids }
        if let dx = ImageCanvasEngine.firstDouble(in: args, keys: ["dx"]) { patch["dx"] = dx }
        if let dy = ImageCanvasEngine.firstDouble(in: args, keys: ["dy"]) { patch["dy"] = dy }
        if let x = ImageCanvasEngine.firstDouble(in: args, keys: ["x"]) { patch["x"] = x }
        if let y = ImageCanvasEngine.firstDouble(in: args, keys: ["y"]) { patch["y"] = y }
        if let sf = ImageCanvasEngine.firstDouble(in: args, keys: ["scale_factor", "scale", "factor"]) {
            patch["scale_factor"] = sf
        }
        if let a = ImageCanvasEngine.firstDouble(in: args, keys: ["angle_deg", "angleDeg", "delta_deg", "degrees"]) {
            patch["angle_deg"] = a
        }
        let colorStr = ImageCanvasEngine.firstString(in: args, keys: ["color"])
        if !colorStr.isEmpty { patch["color"] = colorStr }
        let brushStr = ImageCanvasEngine.firstString(in: args, keys: ["brush"])
        if !brushStr.isEmpty { patch["brush"] = brushStr }
        if let sw = ImageCanvasEngine.firstDouble(in: args, keys: ["stroke_width", "strokeWidth"]) { patch["stroke_width"] = sw }
        if let op = ImageCanvasEngine.firstDouble(in: args, keys: ["opacity"]) { patch["opacity"] = op }
        if let rot = ImageCanvasEngine.firstDouble(in: args, keys: ["rotation"]) { patch["rotation"] = rot }
        if let fill = ImageCanvasEngine.firstBool(in: args, keys: ["fill"]) { patch["fill"] = fill }
        let textStr = ImageCanvasEngine.firstString(in: args, keys: ["text"])
        if !textStr.isEmpty { patch["text"] = textStr }
        if let shapesRaw = args["shapes_json"] { patch["shapes_json"] = shapesRaw }
        else if let shapesArr = args["shapes"] { patch["shapes"] = shapesArr }

        let defaultBrush = brushStr.isEmpty ? DrawBrush.marker : DrawBrush.fromWire(brushStr)
        return await applyAtomicPatches(
            targetSurface: targetSurface,
            overlayId: overlayIdArg.isEmpty ? nil : overlayIdArg,
            patches: [patch],
            defaultBrush: defaultBrush,
            actionLabel: action
        )
    }

    private func applyAtomicPatches(
        targetSurface: String,
        overlayId: String?,
        patches: [[String: Any]],
        defaultBrush: DrawBrush,
        actionLabel: String
    ) async -> ToolExecutionOutput {
        if targetSurface == "image_window" {
            let outcome = await canvasStore.applyVectorPatches(
                patches: patches,
                defaultBrush: defaultBrush,
                summaryOverride: "\(actionLabel.capitalized) vector layer(s)"
            )
            guard outcome.modified > 0 else {
                return .fail("Could not apply '\(actionLabel)' on floating image window (check shape_id or patch arguments).")
            }
            let idsPreview = outcome.shapeIds.prefix(12).joined(separator: ", ")
            return .ok("Applied '\(actionLabel)' to \(outcome.modified) image window vector layer(s) (shape_ids=[\(idsPreview)]).")
        } else {
            let outcome = await overlayStore.modifyShapes(
                overlayId: overlayId,
                patches: patches,
                defaultBrush: defaultBrush
            )
            guard outcome.modifiedCount > 0 else {
                return .fail("Could not apply '\(actionLabel)' on screen drawing (check shape_id or patch arguments).")
            }
            let idsPreview = outcome.shapeIds.prefix(12).joined(separator: ", ")
            return .ok("Applied '\(actionLabel)' to \(outcome.modifiedCount) screen shape(s) (overlay_id=\(outcome.overlayId ?? ""), shape_ids=[\(idsPreview)]).")
        }
    }

    private func handleRestore(
        rawTarget: String,
        overlayId: String,
        windowId: String
    ) async -> ToolExecutionOutput {
        let wantsWindow = (rawTarget == "image_window" || rawTarget == "window" || rawTarget == "canvas" || !windowId.isEmpty)
        let wantsScreen = (rawTarget == "screen" || rawTarget == "overlay" || !overlayId.isEmpty)

        if wantsWindow {
            if let restored = await canvasStore.restoreLastSession() {
                let idsPreview = restored.vectorLayerIds.prefix(12).joined(separator: ", ")
                return .ok("Restored closed floating image window '\(restored.title)' (window_id=\(restored.windowId), \(restored.vectorLayerCount) vector layer(s), shape_ids=[\(idsPreview)]).")
            }
            return .fail("No closed floating image window is archived to restore.")
        }

        if wantsScreen {
            if let restored = await overlayStore.restoreLastDrawing() {
                let idsPreview = restored.shapes.prefix(12).map { $0.id }.joined(separator: ", ")
                return .ok("Restored last screen drawing '\(restored.title.isEmpty ? restored.id : restored.title)' (\(restored.shapes.count) shape(s), overlay_id=\(restored.id), shape_ids=[\(idsPreview)]).")
            }
            return .fail("No dismissed or expired screen drawing is archived to restore.")
        }

        // Auto target: restore whichever inactive surface has an archive (prefer screen draw if inactive, then closed canvas)
        let hasActiveScreen = (await overlayStore.latestDrawOverlay() != nil)
        let hasArchivedScreen = (await overlayStore.lastArchivedDrawOverlay != nil)
        let hasActiveWindow = (await canvasStore.session != nil)
        let hasArchivedWindow = (await canvasStore.lastClosedSession != nil)

        if !hasActiveScreen && hasArchivedScreen {
            if let restored = await overlayStore.restoreLastDrawing() {
                let idsPreview = restored.shapes.prefix(12).map { $0.id }.joined(separator: ", ")
                return .ok("Restored last screen drawing '\(restored.title.isEmpty ? restored.id : restored.title)' (\(restored.shapes.count) shape(s), overlay_id=\(restored.id), shape_ids=[\(idsPreview)]).")
            }
        }
        if !hasActiveWindow && hasArchivedWindow {
            if let restored = await canvasStore.restoreLastSession() {
                let idsPreview = restored.vectorLayerIds.prefix(12).joined(separator: ", ")
                return .ok("Restored closed floating image window '\(restored.title)' (window_id=\(restored.windowId), \(restored.vectorLayerCount) vector layer(s), shape_ids=[\(idsPreview)]).")
            }
        }
        if hasArchivedScreen, let restored = await overlayStore.restoreLastDrawing() {
            let idsPreview = restored.shapes.prefix(12).map { $0.id }.joined(separator: ", ")
            return .ok("Restored last screen drawing '\(restored.title.isEmpty ? restored.id : restored.title)' (\(restored.shapes.count) shape(s), overlay_id=\(restored.id), shape_ids=[\(idsPreview)]).")
        }
        if hasArchivedWindow, let restored = await canvasStore.restoreLastSession() {
            let idsPreview = restored.vectorLayerIds.prefix(12).joined(separator: ", ")
            return .ok("Restored closed floating image window '\(restored.title)' (window_id=\(restored.windowId), \(restored.vectorLayerCount) vector layer(s), shape_ids=[\(idsPreview)]).")
        }
        return .fail("No dismissed screen drawing or closed image canvas is archived to restore.")
    }

    private func renderCompositeAndShapesJson(
        targetSurface: String,
        overlayId: String?,
        ctx: ToolRuntimeContext,
        maxDim: CGFloat = 1024.0,
        quality: CGFloat = 0.74
    ) async -> (jpeg: Data?, shapesJson: String, shapeCount: Int) {
        if targetSurface == "image_window" {
            let jpeg = await canvasStore.renderCurrentCompositeForVision(
                lightEdgeTicksOnly: true,
                maxDimension: maxDim,
                quality: quality
            )
            let json = await canvasStore.currentVectorLayersJson()
            let count = await canvasStore.session?.vectorLayerCount ?? 0
            return (jpeg, json, count)
        } else {
            let shapes = await overlayStore.allActiveDrawShapes(overlayId: overlayId)
            let sharedJpeg = ctx.sharedImageProvider()
            let jpeg = ImageCanvasEngine.renderShapesForVerification(
                shapes,
                baseJpeg: sharedJpeg,
                maxDim: maxDim,
                quality: quality
            )
            let json = VisualOverlayParser.serializeShapesCompactForVision(shapes)
            return (jpeg, json, shapes.count)
        }
    }

    private func handleInspect(
        targetSurface: String,
        overlayId: String?,
        question: String,
        ctx: ToolRuntimeContext
    ) async -> ToolExecutionOutput {
        let snap = await renderCompositeAndShapesJson(targetSurface: targetSurface, overlayId: overlayId, ctx: ctx)
        guard let compositeJpeg = snap.jpeg else {
            return .fail("Could not render composite preview of the drawing for visual inspection.")
        }
        let inspectPrompt = """
        Question: \(question)

        Current drawing shapes (\(snap.shapeCount) total, 0..1000 reference ticks along edges ONLY for orientation):
        \(snap.shapesJson)
        """
        do {
            let answer = try await ctx.geminiFactory().analyzeImage(
                jpegData: compositeJpeg,
                prompt: inspectPrompt,
                systemInstruction: "You are J.A.R.V.I.S. visual drawing inspector. Inspect the finished drawing composited over the scene and answer clearly and concisely in plain text. Reference shape IDs when helpful."
            )
            return .ok(answer)
        } catch {
            return .fail("Drawing visual inspection failed: \(error.localizedDescription)")
        }
    }

    private static func isSimpleRefineInstruction(_ prompt: String) -> Bool {
        let lower = prompt.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard lower.count <= 96 else { return false }
        let complexHints = [
            "redraw", "replace everything", "from scratch", "diagram", "worksheet",
            "annotate everything", "detailed", "blueprint", "flowchart", "circuit",
            "komplett neu", "von grund auf", "arbeitsblatt"
        ]
        if complexHints.contains(where: { lower.contains($0) }) { return false }
        let simpleHints = [
            "move", "shift", "nudge", "higher", "lower", "left", "right", "up", "down",
            "bigger", "larger", "smaller", "shrink", "enlarge", "scale", "resize",
            "rotate", "tilt", "turn", "angle", "color", "colour", "recolor", "gold",
            "red", "blue", "cyan", "green", "yellow", "white", "black", "amber", "pink",
            "delete", "remove", "erase", "hide", "thicker", "thinner", "opacity",
            "verschieb", "größer", "groesser", "kleiner", "dreh", "neig", "farbe", "lösch", "loesch", "entfern"
        ]
        return simpleHints.contains(where: { lower.contains($0) })
    }

    private func handleRefine(
        targetSurface: String,
        overlayId: String?,
        prompt: String,
        defaultBrush: DrawBrush,
        ctx: ToolRuntimeContext
    ) async -> ToolExecutionOutput {
        let apiKey = ctx.keychain.getSecret(.geminiApiKey).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !apiKey.isEmpty else {
            return .fail("Gemini API key is required for Vision-guided drawing refinement. Add it in Settings -> AI Engine.")
        }

        // Immediate t=0 visual progress feedback on active drawing surface
        let activeScreenId: String?
        if targetSurface == "image_window" {
            activeScreenId = nil
            await canvasStore.setStreamingStatus("refining")
        } else {
            activeScreenId = await overlayStore.latestDrawOverlay(id: overlayId)?.id
            if let oid = activeScreenId {
                await overlayStore.updateStreamingStatus(overlayId: oid, status: "refining")
            }
        }

        func clearRefiningStatus() async {
            if targetSurface == "image_window" {
                await canvasStore.setStreamingStatus("")
            } else if let oid = activeScreenId {
                await overlayStore.updateStreamingStatus(overlayId: oid, status: "")
            }
        }

        // Fast 768px @ 65% composite JPEG + compact default-stripped shape JSON
        let snap = await renderCompositeAndShapesJson(
            targetSurface: targetSurface,
            overlayId: overlayId,
            ctx: ctx,
            maxDim: 768.0,
            quality: 0.65
        )
        guard let compositeJpeg = snap.jpeg else {
            await clearRefiningStatus()
            return .fail("Could not render composite preview of the current drawing for refinement.")
        }

        let route = ModelRouter.route(
            text: prompt,
            settings: ctx.settingsProvider(),
            taskKind: .draw
        )
        let refineModel: String
        let refineThinking: ThinkingLevel
        let maxTokens: Int
        if route.tier == .fast {
            refineModel = GeminiModel.hydrogen.rawValue
            refineThinking = Self.isSimpleRefineInstruction(prompt) ? .minimal : .low
            maxTokens = 2048
        } else {
            refineModel = route.model
            refineThinking = .low
            maxTokens = 4096
        }

        let client = GeminiClient(
            provider: .gemini,
            apiKey: apiKey,
            model: refineModel,
            thinkingLevel: refineThinking
        )

        let refinePrompt = """
        Inspect this composited finished drawing (with light 100..900 edge ticks ONLY for coordinate reading) and apply the user's refinement request:
        "\(prompt)"

        Current shapes JSON (integer 0..1000 coords):
        \(snap.shapesJson)

        Return STRICTLY compact single-line JSON (no markdown fences, no commentary) with surgical patches to apply atomically:
        {"patches":[
          {"action":"move","group":"<group>","shape_id":"<id or all>","dx":0,"dy":-40},
          {"action":"scale","group":"<group>","shape_id":"<id or all>","scale_factor":1.2},
          {"action":"rotate","group":"<group>","shape_id":"<id or all>","angle_deg":-12},
          {"action":"restyle","shape_ids":["id1","id2"],"color":"cyan","brush":"neon","stroke_width":5,"opacity":0.9},
          {"action":"delete","group":"<group>","shape_id":"<id>"},
          {"action":"add","shape":{"id":"new_1","group":"<group>","type":"arrow","x1":200,"y1":300,"x2":500,"y2":400,"color":"amber"}}
        ]}
        Or if the whole drawing needs to be redrawn from scratch:
        {"replace_all":[...full array of shapes in integer 0..1000 coordinates...]}
        NEVER draw the reference ticks or grid. Prefer concise group patches ("group":"top_hat" or "shape_ids":[...]) over duplicating patches per sub-shape. Preserve existing shapes unless asked to remove or replace them.
        """
        let refineSystem = "You are J.A.R.V.I.S. Fast Vision Post-Drawing Editor. Output strictly compact single-line JSON containing a 'patches' array (move, scale, rotate, restyle, delete, add with group/shape_ids/shape_id) or 'replace_all' array, with zero prose."

        do {
            let rawJson = try await client.generateDeepResponse(
                prompt: refinePrompt,
                imageJpeg: compositeJpeg,
                systemInstruction: refineSystem,
                maxOutputTokens: maxTokens,
                responseMimeType: "application/json"
            )
            let patches = ImageCanvasEngine.parsePatchesJson(rawJson)
            guard !patches.isEmpty else {
                await clearRefiningStatus()
                return .fail("Vision refinement did not return any actionable drawing patches for '\(prompt)'.")
            }
            let applied = await applyAtomicPatches(
                targetSurface: targetSurface,
                overlayId: overlayId,
                patches: patches,
                defaultBrush: defaultBrush,
                actionLabel: "refine via \(refineModel)"
            )
            await clearRefiningStatus()
            return applied
        } catch {
            await clearRefiningStatus()
            return .fail("Vision-guided drawing refinement failed: \(error.localizedDescription)")
        }
    }

    private func resolveTarget(
        rawTarget: String,
        overlayId: String,
        windowId: String,
        shapeId: String,
        allowAutoRestore: Bool = false
    ) async -> String? {
        if rawTarget == "screen" || rawTarget == "overlay" {
            if allowAutoRestore {
                _ = await overlayStore.ensureActiveOrAutoRestoreDrawing(overlayId: overlayId.isEmpty ? nil : overlayId)
            }
            return "screen"
        }
        if rawTarget == "image_window" || rawTarget == "window" || rawTarget == "canvas" {
            return "image_window"
        }
        if !overlayId.isEmpty {
            if allowAutoRestore {
                _ = await overlayStore.ensureActiveOrAutoRestoreDrawing(overlayId: overlayId)
            }
            return "screen"
        }
        if !windowId.isEmpty { return "image_window" }

        var hasScreenDraw = (await overlayStore.latestDrawOverlay() != nil)
        let windowSession = await canvasStore.session
        let hasWindow = (windowSession != nil)

        if !shapeId.isEmpty && hasWindow && hasScreenDraw {
            let lowerId = shapeId.lowercased()
            let winIds = (windowSession?.vectorLayerIds ?? []).map { $0.lowercased() }
            if winIds.contains(where: { $0 == lowerId || $0.contains(lowerId) }) {
                return "image_window"
            }
            let screenShapes = await overlayStore.allActiveDrawShapes()
            if screenShapes.contains(where: {
                $0.id.lowercased() == lowerId
                    || $0.id.lowercased().contains(lowerId)
                    || $0.group.lowercased() == lowerId
                    || $0.group.lowercased().contains(lowerId)
            }) {
                return "screen"
            }
        }

        if hasScreenDraw { return "screen" }
        if hasWindow { return "image_window" }

        if allowAutoRestore {
            let restored = await overlayStore.ensureActiveOrAutoRestoreDrawing(overlayId: nil)
            hasScreenDraw = (restored.overlay != nil)
            if hasScreenDraw {
                return "screen"
            }
        }
        return nil
    }

    private func promoteScreenOverlayToWindow(
        overlayId: String?,
        ctx: ToolRuntimeContext
    ) async -> ToolExecutionOutput {
        guard let drawOverlay = await overlayStore.latestDrawOverlay(id: overlayId) else {
            return .fail("No active screen drawing overlay to promote to a floating image window.")
        }
        let allShapes = await overlayStore.allActiveDrawShapes(overlayId: overlayId)
        let vectorDicts = allShapes.map { $0.toVectorDict(defaultColor: drawOverlay.accentColor == "theme" ? "amber" : drawOverlay.accentColor) }

        var baseImage: UIImage? = nil
        var resolvedSource = "screen"
        if drawOverlay.attachToSharedImage,
           let sharedBytes = ctx.sharedImageProvider(),
           let decoded = UIImage(data: sharedBytes) {
            baseImage = decoded
            resolvedSource = "shared"
        }
        if baseImage == nil {
            baseImage = await canvasStore.captureActiveWindowSnapshot()
        }
        if baseImage == nil,
           let sharedBytes = ctx.sharedImageProvider(),
           let decoded = UIImage(data: sharedBytes) {
            baseImage = decoded
            resolvedSource = "shared"
        }
        let finalBase = baseImage ?? ImageCanvasEngine.makeBlankCanvasImage(width: 900, height: 640)
        let title = drawOverlay.title.isEmpty ? "Promoted Drawing" : drawOverlay.title

        let opened = await canvasStore.openImage(
            finalBase,
            title: title,
            source: resolvedSource,
            cameraLens: "back",
            initialVectorLayers: vectorDicts
        )

        // Dismiss static screen draw overlay(s) cleanly after promotion
        if let explicitId = overlayId, !explicitId.isEmpty {
            _ = await overlayStore.dismiss(id: explicitId)
        } else {
            let drawOverlayIds = await overlayStore.activeOverlays
                .filter { $0.kind == .draw }
                .map { $0.id }
            for did in drawOverlayIds {
                _ = await overlayStore.dismiss(id: did)
            }
        }

        let idsPreview = opened.vectorLayerIds.prefix(12).joined(separator: ", ")
        return .ok(
            "Promoted \(opened.vectorLayerCount) screen shape(s) into editable floating image window '\(opened.title)' (window_id=\(opened.windowId), shape_ids=[\(idsPreview)])."
        )
    }
}
