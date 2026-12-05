import SwiftUI
import UIKit

/// Movable, resizable, minimizable, and interactively drawable floating Stark glass image window
/// rendered over `JarvisMainView` when an image canvas session is active.
struct ImageCanvasWindowView: View {
    @ObservedObject var store: ImageCanvasStore
    let theme: HudTheme
    let onRetake: (_ source: String, _ cameraLens: String) -> Void

    @State private var isDrawMode: Bool = false
    @State private var selectedColorName: String = "amber"
    @State private var selectedBrush: DrawBrush = .marker
    @State private var activeStrokePoints: [CGPoint] = []

    @State private var dragStartBounds: ImageCanvasBounds? = nil
    @State private var resizeStartBounds: ImageCanvasBounds? = nil
    @State private var pinchStartBounds: ImageCanvasBounds? = nil

    private static let workspaceCoordSpace = "ImageCanvasWorkspaceSpace"

    private struct DrawSwatch: Identifiable {
        let id: String
        let color: Color
    }

    private static let drawSwatches: [DrawSwatch] = [
        DrawSwatch(id: "amber", color: Color(red: 0.941, green: 0.706, blue: 0.298)),
        DrawSwatch(id: "cyan", color: Color(red: 0.320, green: 0.840, blue: 0.990)),
        DrawSwatch(id: "red", color: Color(red: 0.973, green: 0.341, blue: 0.341)),
        DrawSwatch(id: "yellow", color: Color(red: 0.992, green: 0.878, blue: 0.278)),
        DrawSwatch(id: "emerald", color: Color(red: 0.204, green: 0.827, blue: 0.600)),
        DrawSwatch(id: "white", color: Color.white)
    ]

    private var accent: Color { theme.primaryColor }

    private var selectedSwiftColor: Color {
        Self.drawSwatches.first(where: { $0.id == selectedColorName })?.color ?? accent
    }

    var body: some View {
        GeometryReader { geo in
            ZStack(alignment: .topLeading) {
                if let session = store.session, !store.isTemporarilyHiddenForCapture {
                    if session.isMinimized {
                        minimizedPill(session: session, workspaceSize: geo.size)
                            .transition(.scale(scale: 0.88).combined(with: .opacity))
                    } else {
                        expandedWindow(session: session, workspaceSize: geo.size)
                            .transition(.scale(scale: 0.94).combined(with: .opacity))
                    }
                }
            }
            .frame(width: geo.size.width, height: geo.size.height, alignment: .topLeading)
            .coordinateSpace(name: Self.workspaceCoordSpace)
            .onAppear {
                store.updateWorkspaceSize(geo.size)
            }
            .onChange(of: geo.size) { _, newSize in
                store.updateWorkspaceSize(newSize)
            }
            .animation(.spring(response: 0.28, dampingFraction: 0.84), value: store.session?.isMinimized)
            .animation(.easeOut(duration: 0.18), value: store.session != nil)
        }
    }

    // MARK: - Expanded Movable & Resizable Floating Window

    private func expandedWindow(session: ImageCanvasSessionState, workspaceSize: CGSize) -> some View {
        let b = session.bounds
        let winWidth = CGFloat(b.width)
        let winHeight = CGFloat(b.height)
        let offsetX = CGFloat(b.x)
        let offsetY = CGFloat(b.y)

        return ZStack(alignment: .bottomTrailing) {
            VStack(spacing: 0) {
                headerBar(session: session)

                if isDrawMode {
                    drawControlsBar
                }

                imageCanvasBody(session: session)

                bottomToolbar(session: session)
            }
            .frame(width: winWidth, height: winHeight)
            .background(
                Color(red: 0.045, green: 0.055, blue: 0.085).opacity(0.95),
                in: RoundedRectangle(cornerRadius: 16)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 16)
                    .stroke(isDrawMode ? selectedSwiftColor.opacity(0.75) : accent.opacity(0.48), lineWidth: isDrawMode ? 1.4 : 1.0)
            )
            .clipShape(RoundedRectangle(cornerRadius: 16))
            .shadow(color: Color.black.opacity(0.58), radius: 18, x: 0, y: 8)
            .shadow(color: accent.opacity(0.14), radius: 10, x: 0, y: 2)

            // Dedicated tactile bottom-right corner resize grip
            cornerResizeGrip(session: session)
        }
        .simultaneousGesture(pinchResizeGesture(session: session))
        .offset(x: offsetX, y: offsetY)
    }

    // MARK: - Header Bar (Always Draggable)

    private func headerBar(session: ImageCanvasSessionState) -> some View {
        HStack(spacing: 7) {
            Image(systemName: sourceSymbolName(for: session.source))
                .font(.system(size: 11, weight: .semibold))
                .foregroundStyle(accent)

            Text(session.title)
                .font(.system(size: 12, weight: .semibold, design: .rounded))
                .foregroundStyle(.white.opacity(0.94))
                .lineLimit(1)

            Text("\(session.imagePixelWidth)×\(session.imagePixelHeight)")
                .font(.system(size: 9, weight: .medium, design: .monospaced))
                .foregroundStyle(.white.opacity(0.50))
                .lineLimit(1)

            Spacer(minLength: 4)

            Button {
                isDrawMode = false
                activeStrokePoints = []
                store.toggleMinimized()
            } label: {
                Image(systemName: "minus")
                    .font(.system(size: 10, weight: .bold))
                    .foregroundStyle(.white.opacity(0.80))
                    .frame(width: 24, height: 24)
                    .background(Color.white.opacity(0.08), in: Circle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Minimize image window")

            Button {
                isDrawMode = false
                activeStrokePoints = []
                store.close()
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 10, weight: .bold))
                    .foregroundStyle(.white.opacity(0.84))
                    .frame(width: 24, height: 24)
                    .background(Color.white.opacity(0.10), in: Circle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Close image window")
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .background(Color.white.opacity(0.04))
        .contentShape(Rectangle())
        .gesture(moveWindowGesture(session: session))
    }

    // MARK: - Interactive Draw Swatch & Brush Bar

    private var drawControlsBar: some View {
        HStack(spacing: 8) {
            HStack(spacing: 6) {
                ForEach(Self.drawSwatches) { swatch in
                    let isSelected = (swatch.id == selectedColorName)
                    Button {
                        selectedColorName = swatch.id
                    } label: {
                        Circle()
                            .fill(swatch.color)
                            .frame(width: 17, height: 17)
                            .overlay(
                                Circle()
                                    .stroke(Color.white, lineWidth: isSelected ? 2.0 : 0.0)
                                    .padding(-2)
                            )
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Draw color \(swatch.id)")
                }
            }

            Spacer(minLength: 4)

            Button {
                cycleBrush()
            } label: {
                HStack(spacing: 4) {
                    Image(systemName: brushSymbolName(for: selectedBrush))
                        .font(.system(size: 10, weight: .semibold))
                    Text(selectedBrush.rawValue.capitalized)
                        .font(.system(size: 10, weight: .semibold, design: .monospaced))
                }
                .foregroundStyle(selectedSwiftColor)
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(selectedSwiftColor.opacity(0.14), in: Capsule())
                .overlay(Capsule().stroke(selectedSwiftColor.opacity(0.45), lineWidth: 0.8))
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Switch brush style")
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(Color.black.opacity(0.45))
    }

    // MARK: - Image Surface & Live Finger / Apple Pencil Drawing Layer

    private func imageCanvasBody(session: ImageCanvasSessionState) -> some View {
        GeometryReader { imgGeo in
            let containerSize = imgGeo.size
            let fitted = fittedImageRect(imageSize: session.currentImage.size, containerSize: containerSize)

            ZStack(alignment: .topLeading) {
                Color.black.opacity(0.75)

                Image(uiImage: session.currentImage)
                    .resizable()
                    .interpolation(.high)
                    .frame(width: fitted.width, height: fitted.height)
                    .position(x: fitted.midX, y: fitted.midY)
                    .id(session.imageRevision)

                if isDrawMode {
                    Color.clear
                        .contentShape(Rectangle())
                        .gesture(userDrawGesture(fittedRect: fitted))
                } else {
                    Color.clear
                        .contentShape(Rectangle())
                        .gesture(moveWindowGesture(session: session))
                }

                if isDrawMode && activeStrokePoints.count >= 2 {
                    liveStrokePreviewPath(points01: activeStrokePoints, in: fitted)
                        .stroke(
                            selectedSwiftColor.opacity(selectedBrush == .highlighter ? 0.42 : 0.94),
                            style: StrokeStyle(
                                lineWidth: previewStrokeWidth(for: selectedBrush),
                                lineCap: selectedBrush == .highlighter ? .butt : .round,
                                lineJoin: .round
                            )
                        )
                        .shadow(
                            color: selectedBrush == .neon ? selectedSwiftColor.opacity(0.85) : .clear,
                            radius: selectedBrush == .neon ? 6.0 : 0.0
                        )
                        .allowsHitTesting(false)
                }

                if !store.statusToast.isEmpty {
                    VStack {
                        Spacer()
                        HStack {
                            Spacer()
                            Text(store.statusToast)
                                .font(.system(size: 10, weight: .semibold, design: .rounded))
                                .foregroundStyle(.white.opacity(0.94))
                                .lineLimit(1)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 4)
                                .background(Color.black.opacity(0.78), in: Capsule())
                                .overlay(Capsule().stroke(accent.opacity(0.45), lineWidth: 0.8))
                            Spacer()
                        }
                        .padding(.bottom, 6)
                    }
                    .allowsHitTesting(false)
                    .transition(.opacity)
                }
            }
            .contentShape(Rectangle())
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    // MARK: - Compact Bottom Action Toolbar

    private func bottomToolbar(session: ImageCanvasSessionState) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                // Draw Mode Toggle
                Button {
                    isDrawMode.toggle()
                    activeStrokePoints = []
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: isDrawMode ? "pencil.tip.crop.circle.fill" : "pencil.tip.crop.circle")
                            .font(.system(size: 12, weight: .semibold))
                        Text("Draw")
                            .font(.system(size: 10, weight: .semibold))
                    }
                    .foregroundStyle(isDrawMode ? Color.black : .white.opacity(0.88))
                    .padding(.horizontal, 8)
                    .padding(.vertical, 5)
                    .background(
                        isDrawMode ? selectedSwiftColor : Color.white.opacity(0.08),
                        in: Capsule()
                    )
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Toggle draw mode")

                // Quick Filters Menu
                Menu {
                    Button {
                        applyQuickOp(["op": "auto_enhance"], label: "Auto Enhance")
                    } label: {
                        Label("Auto Enhance", systemImage: "wand.and.stars")
                    }
                    Button {
                        applyQuickOp(["op": "grayscale"], label: "Grayscale")
                    } label: {
                        Label("Grayscale", systemImage: "circle.lefthalf.filled")
                    }
                    Button {
                        applyQuickOp(["op": "sepia"], label: "Sepia")
                    } label: {
                        Label("Sepia", systemImage: "sun.dust")
                    }
                    Button {
                        let op: [String: Any] = ["op": "blur", "radius": 8.0]
                        applyQuickOp(op, label: "Soft Blur")
                    } label: {
                        Label("Blur", systemImage: "drop.halffull")
                    }
                    Button {
                        applyQuickOp(["op": "invert"], label: "Invert Colors")
                    } label: {
                        Label("Invert", systemImage: "circle.righthalf.filled")
                    }
                    Button {
                        applyQuickOp(["op": "vignette"], label: "Vignette")
                    } label: {
                        Label("Vignette", systemImage: "camera.aperture")
                    }
                    Button {
                        applyQuickOp(["op": "sketch"], label: "Sketch Edges")
                    } label: {
                        Label("Sketch Edges", systemImage: "scribble")
                    }
                    Divider()
                    Button {
                        applyQuickOp(["op": "flip", "direction": "horizontal"], label: "Flipped Horizontal")
                    } label: {
                        Label("Flip Horizontal", systemImage: "arrow.left.and.right")
                    }
                    Button {
                        applyQuickOp(["op": "crop", "aspect": "1:1"], label: "Square Crop 1:1")
                    } label: {
                        Label("Crop 1:1", systemImage: "crop")
                    }
                } label: {
                    toolbarIconChip(systemName: "camera.filters")
                }
                .accessibilityLabel("Quick image filters")

                // Rotate 90°
                Button {
                    let op: [String: Any] = ["op": "rotate", "degrees": 90.0]
                    applyQuickOp(op, label: "Rotated 90°")
                } label: {
                    toolbarIconChip(systemName: "rotate.right")
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Rotate 90 degrees")

                // Undo
                Button {
                    _ = store.undo()
                } label: {
                    toolbarIconChip(systemName: "arrow.uturn.backward", disabled: !session.canUndo)
                }
                .buttonStyle(.plain)
                .disabled(!session.canUndo)
                .accessibilityLabel("Undo edit")

                // Redo
                Button {
                    _ = store.redo()
                } label: {
                    toolbarIconChip(systemName: "arrow.uturn.forward", disabled: !session.canRedo)
                }
                .buttonStyle(.plain)
                .disabled(!session.canRedo)
                .accessibilityLabel("Redo edit")

                // Reset to Original
                Button {
                    _ = store.reset()
                } label: {
                    toolbarIconChip(
                        systemName: "arrow.counterclockwise",
                        disabled: !session.canUndo && !session.canRedo
                    )
                }
                .buttonStyle(.plain)
                .disabled(!session.canUndo && !session.canRedo)
                .accessibilityLabel("Reset to original")

                // Retake Menu
                Menu {
                    Button {
                        onRetake("camera", "back")
                    } label: {
                        Label("Rear Camera", systemImage: "camera.fill")
                    }
                    Button {
                        onRetake("camera", "front")
                    } label: {
                        Label("Front Camera", systemImage: "camera.rotate.fill")
                    }
                    Button {
                        onRetake("screen", "back")
                    } label: {
                        Label("Screen Snapshot", systemImage: "macwindow")
                    }
                } label: {
                    toolbarIconChip(systemName: "camera.viewfinder")
                }
                .accessibilityLabel("Retake image")

                // Save to Photos
                Button {
                    store.saveToPhotos()
                } label: {
                    toolbarIconChip(systemName: "square.and.arrow.down", tint: accent)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Save to Photos")
            }
            .padding(.leading, 8)
            .padding(.trailing, 30)
            .padding(.vertical, 7)
        }
        .background(Color.white.opacity(0.04))
    }

    private func toolbarIconChip(systemName: String, disabled: Bool = false, tint: Color? = nil) -> some View {
        Image(systemName: systemName)
            .font(.system(size: 12, weight: .semibold))
            .foregroundStyle(
                disabled
                    ? Color.white.opacity(0.28)
                    : (tint ?? Color.white.opacity(0.88))
            )
            .frame(width: 28, height: 26)
            .background(Color.white.opacity(disabled ? 0.03 : 0.08), in: RoundedRectangle(cornerRadius: 8))
    }

    // MARK: - Tactile Bottom-Right Resize Grip

    private func cornerResizeGrip(session: ImageCanvasSessionState) -> some View {
        ZStack(alignment: .bottomTrailing) {
            Color.clear
            Path { path in
                path.move(to: CGPoint(x: 16, y: 24))
                path.addLine(to: CGPoint(x: 24, y: 16))
                path.move(to: CGPoint(x: 20, y: 24))
                path.addLine(to: CGPoint(x: 24, y: 20))
            }
            .stroke(accent.opacity(0.85), style: StrokeStyle(lineWidth: 1.8, lineCap: .round))
            .padding(2)
        }
        .frame(width: 30, height: 30)
        .contentShape(Rectangle())
        .gesture(
            DragGesture(minimumDistance: 1, coordinateSpace: .named(Self.workspaceCoordSpace))
                .onChanged { value in
                    let base = resizeStartBounds ?? session.bounds
                    if resizeStartBounds == nil {
                        resizeStartBounds = base
                    }
                    let proposed = ImageCanvasBounds(
                        x: base.x,
                        y: base.y,
                        width: base.width + Double(value.translation.width),
                        height: base.height + Double(value.translation.height)
                    )
                    store.setWindowBounds(proposed)
                }
                .onEnded { _ in
                    resizeStartBounds = nil
                }
        )
        .accessibilityLabel("Resize floating image window")
    }

    // MARK: - Minimized Draggable Thumbnail Pill

    private func minimizedPill(session: ImageCanvasSessionState, workspaceSize: CGSize) -> some View {
        let pillW: Double = 168.0
        let pillH: Double = 46.0
        let safeX = ImageCanvasEngine.clampDouble(session.bounds.x, min: 10.0, max: max(10.0, Double(workspaceSize.width) - pillW - 10.0))
        let safeY = ImageCanvasEngine.clampDouble(session.bounds.y, min: 10.0, max: max(10.0, Double(workspaceSize.height) - pillH - 10.0))

        return HStack(spacing: 8) {
            Image(uiImage: session.currentImage)
                .resizable()
                .aspectRatio(contentMode: .fill)
                .frame(width: 32, height: 32)
                .clipShape(RoundedRectangle(cornerRadius: 7))
                .overlay(RoundedRectangle(cornerRadius: 7).stroke(accent.opacity(0.55), lineWidth: 0.8))

            VStack(alignment: .leading, spacing: 1) {
                Text(session.title)
                    .font(.system(size: 11, weight: .semibold, design: .rounded))
                    .foregroundStyle(.white.opacity(0.95))
                    .lineLimit(1)
                Text("Tap to expand")
                    .font(.system(size: 9, weight: .medium))
                    .foregroundStyle(accent.opacity(0.85))
                    .lineLimit(1)
            }

            Spacer(minLength: 2)

            Button {
                store.close()
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 9, weight: .bold))
                    .foregroundStyle(.white.opacity(0.75))
                    .frame(width: 22, height: 22)
                    .background(Color.white.opacity(0.10), in: Circle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Close minimized image window")
        }
        .padding(.horizontal, 8)
        .frame(width: CGFloat(pillW), height: CGFloat(pillH))
        .background(Color(red: 0.05, green: 0.06, blue: 0.09).opacity(0.94), in: Capsule())
        .overlay(Capsule().stroke(accent.opacity(0.58), lineWidth: 1.0))
        .shadow(color: Color.black.opacity(0.55), radius: 12, x: 0, y: 5)
        .onTapGesture {
            store.setMinimized(false)
        }
        .gesture(moveWindowGesture(session: session))
        .offset(x: CGFloat(safeX), y: CGFloat(safeY))
    }

    // MARK: - Gestures & Coordinate Helpers

    private func moveWindowGesture(session: ImageCanvasSessionState) -> some Gesture {
        DragGesture(minimumDistance: 2, coordinateSpace: .named(Self.workspaceCoordSpace))
            .onChanged { value in
                let base = dragStartBounds ?? session.bounds
                if dragStartBounds == nil {
                    dragStartBounds = base
                }
                let proposed = ImageCanvasBounds(
                    x: base.x + Double(value.translation.width),
                    y: base.y + Double(value.translation.height),
                    width: base.width,
                    height: base.height
                )
                store.setWindowBounds(proposed)
            }
            .onEnded { _ in
                dragStartBounds = nil
            }
    }

    private func pinchResizeGesture(session: ImageCanvasSessionState) -> some Gesture {
        MagnificationGesture()
            .onChanged { scale in
                let base = pinchStartBounds ?? session.bounds
                if pinchStartBounds == nil {
                    pinchStartBounds = base
                }
                let factor = ImageCanvasEngine.clampDouble(Double(scale), min: 0.5, max: 2.2)
                let newW = base.width * factor
                let newH = base.height * factor
                let centerX = base.x + base.width * 0.5
                let centerY = base.y + base.height * 0.5
                let proposed = ImageCanvasBounds(
                    x: centerX - newW * 0.5,
                    y: centerY - newH * 0.5,
                    width: newW,
                    height: newH
                )
                store.setWindowBounds(proposed)
            }
            .onEnded { _ in
                pinchStartBounds = nil
            }
    }

    private func userDrawGesture(fittedRect: CGRect) -> some Gesture {
        DragGesture(minimumDistance: 0, coordinateSpace: .local)
            .onChanged { value in
                guard fittedRect.width >= 4.0, fittedRect.height >= 4.0 else { return }
                let normX = ImageCanvasEngine.clampDouble(
                    Double((value.location.x - fittedRect.minX) / fittedRect.width),
                    min: 0.0,
                    max: 1.0
                )
                let normY = ImageCanvasEngine.clampDouble(
                    Double((value.location.y - fittedRect.minY) / fittedRect.height),
                    min: 0.0,
                    max: 1.0
                )
                let pt = CGPoint(x: CGFloat(normX), y: CGFloat(normY))
                if let last = activeStrokePoints.last {
                    let dist = hypot(pt.x - last.x, pt.y - last.y)
                    if dist < 0.004 { return }
                }
                activeStrokePoints.append(pt)
            }
            .onEnded { _ in
                let finished = activeStrokePoints
                activeStrokePoints = []
                if finished.count >= 2 {
                    store.commitUserStroke(
                        pointsNormalized01: finished,
                        colorName: selectedColorName,
                        brush: selectedBrush,
                        strokeWidth: selectedBrush.defaultStrokeWidth
                    )
                }
            }
    }

    private func fittedImageRect(imageSize: CGSize, containerSize: CGSize) -> CGRect {
        let cw = max(1.0, containerSize.width)
        let ch = max(1.0, containerSize.height)
        let iw = max(1.0, imageSize.width)
        let ih = max(1.0, imageSize.height)
        let scale = min(cw / iw, ch / ih)
        let w = iw * scale
        let h = ih * scale
        return CGRect(
            x: (cw - w) * 0.5,
            y: (ch - h) * 0.5,
            width: w,
            height: h
        )
    }

    private func liveStrokePreviewPath(points01: [CGPoint], in rect: CGRect) -> Path {
        var path = Path()
        guard points01.count >= 2 else { return path }
        let mapped: [CGPoint] = points01.map { (pt: CGPoint) -> CGPoint in
            CGPoint(x: rect.minX + pt.x * rect.width, y: rect.minY + pt.y * rect.height)
        }
        path.move(to: mapped[0])
        if mapped.count == 2 {
            path.addLine(to: mapped[1])
        } else {
            for idx in 1..<(mapped.count - 1) {
                let mid = CGPoint(
                    x: (mapped[idx].x + mapped[idx + 1].x) * 0.5,
                    y: (mapped[idx].y + mapped[idx + 1].y) * 0.5
                )
                path.addQuadCurve(to: mid, control: mapped[idx])
            }
            if let last = mapped.last {
                path.addLine(to: last)
            }
        }
        return path
    }

    private func previewStrokeWidth(for brush: DrawBrush) -> CGFloat {
        switch brush {
        case .highlighter: return 14.0
        case .pen: return 2.2
        case .neon: return 4.0
        case .marker: return 4.5
        }
    }

    private func applyQuickOp(_ op: [String: Any], label: String) {
        _ = store.applyOperations([op], summaryOverride: label)
    }

    private func cycleBrush() {
        let all = DrawBrush.allCases
        guard let idx = all.firstIndex(of: selectedBrush) else {
            selectedBrush = .marker
            return
        }
        selectedBrush = all[(idx + 1) % all.count]
    }

    private func brushSymbolName(for brush: DrawBrush) -> String {
        switch brush {
        case .marker: return "paintbrush.pointed.fill"
        case .highlighter: return "highlighter"
        case .pen: return "pencil.tip"
        case .neon: return "sparkles"
        }
    }

    private func sourceSymbolName(for source: String) -> String {
        switch source.lowercased() {
        case "camera": return "camera.fill"
        case "screen": return "macwindow"
        case "clipboard": return "doc.on.clipboard"
        default: return "photo.fill"
        }
    }
}
