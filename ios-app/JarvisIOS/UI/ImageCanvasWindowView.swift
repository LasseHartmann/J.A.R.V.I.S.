import SwiftUI
import UIKit

/// Interactive Studio tools available inside the floating `ImageCanvasWindowView`.
enum CanvasDrawTool: String, CaseIterable, Identifiable {
    case freehand
    case line
    case arrow
    case rect
    case circle
    case textbox
    case eraser
    case selectMove

    var id: String { rawValue }

    var label: String {
        switch self {
        case .freehand: return "Draw"
        case .line: return "Line"
        case .arrow: return "Arrow"
        case .rect: return "Rect"
        case .circle: return "Circle"
        case .textbox: return "Text"
        case .eraser: return "Erase"
        case .selectMove: return "Select"
        }
    }

    var symbolName: String {
        switch self {
        case .freehand: return "scribble.variable"
        case .line: return "line.diagonal"
        case .arrow: return "arrow.up.right"
        case .rect: return "rectangle"
        case .circle: return "circle"
        case .textbox: return "textbox"
        case .eraser: return "eraser.fill"
        case .selectMove: return "cursorarrow.and.square.on.square.dashed"
        }
    }
}

/// Movable, resizable, minimizable, zoomable, and interactively drawable floating Stark glass Studio image window
/// rendered over `JarvisMainView` when an image canvas session is active.
struct ImageCanvasWindowView: View {
    @ObservedObject var store: ImageCanvasStore
    let theme: HudTheme
    let onRetake: (_ source: String, _ cameraLens: String) -> Void

    @State private var isDrawMode: Bool = false
    @State private var selectedTool: CanvasDrawTool = .freehand
    @State private var selectedColorName: String = "amber"
    @State private var customPickerColor: Color = Color(red: 0.941, green: 0.706, blue: 0.298)
    @State private var selectedBrush: DrawBrush = .marker
    @State private var strokeWidth: Double = 5.0
    @State private var strokeOpacity: Double = 1.0

    // Live interactive drawing & shape drag previews
    @State private var activeStrokePoints: [CGPoint] = []
    @State private var dragShapeStart01: CGPoint? = nil
    @State private var dragShapeCurrent01: CGPoint? = nil

    // Direct vector layer selection & live dragging
    @State private var selectedLayerId: String? = nil
    @State private var lastSelectDragPt01: CGPoint? = nil

    // Inline Text Box placement popover
    @State private var pendingTextAnchor01: CGPoint? = nil
    @State private var pendingTextInput: String = ""

    // Viewport gesture baselines (state lives in ImageCanvasStore for programmatic + user sync)
    @State private var pinchZoomStart: Double? = nil
    @State private var rotationStartDegrees: Double? = nil
    @State private var panStartOffset: CGSize? = nil
    @State private var isComparingOriginal: Bool = false

    // Floating window frame drag & resize
    @State private var dragStartBounds: ImageCanvasBounds? = nil
    @State private var resizeStartBounds: ImageCanvasBounds? = nil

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
        DrawSwatch(id: "pink", color: Color(red: 0.957, green: 0.447, blue: 0.714)),
        DrawSwatch(id: "white", color: Color.white),
        DrawSwatch(id: "black", color: Color(red: 0.06, green: 0.09, blue: 0.16))
    ]

    private var accent: Color { theme.primaryColor }

    private var selectedSwiftColor: Color {
        if let preset = Self.drawSwatches.first(where: { $0.id == selectedColorName }) {
            return preset.color
        }
        return customPickerColor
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
            .onChange(of: store.session?.windowId) { _, _ in
                resetInteractiveState()
            }
            .animation(.spring(response: 0.28, dampingFraction: 0.84), value: store.session?.isMinimized)
            .animation(.easeOut(duration: 0.18), value: store.session != nil)
        }
    }

    private var hasViewportTransform: Bool {
        store.viewportZoomScale > 1.01
            || abs(store.viewportPanX) > 1.0
            || abs(store.viewportPanY) > 1.0
            || abs(store.viewportRotationDegrees) > 0.5
    }

    private func resetInteractiveState() {
        activeStrokePoints = []
        dragShapeStart01 = nil
        dragShapeCurrent01 = nil
        selectedLayerId = nil
        lastSelectDragPt01 = nil
        pendingTextAnchor01 = nil
        pendingTextInput = ""
        pinchZoomStart = nil
        rotationStartDegrees = nil
        panStartOffset = nil
        _ = store.resetViewport()
        isComparingOriginal = false
    }

    // MARK: - Expanded Movable & Resizable Floating Studio Window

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
                    studioDrawControlsBar(session: session)
                }

                imageCanvasBody(session: session)

                bottomToolbar(session: session)
            }
            .frame(width: winWidth, height: winHeight)
            .background(
                Color(red: 0.045, green: 0.055, blue: 0.085).opacity(0.96),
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

            if session.vectorLayerCount > 0 {
                Text("\(session.vectorLayerCount)L")
                    .font(.system(size: 9, weight: .bold, design: .monospaced))
                    .foregroundStyle(accent)
                    .padding(.horizontal, 5)
                    .padding(.vertical, 1.5)
                    .background(accent.opacity(0.16), in: Capsule())
            }

            if !session.streamingStatus.isEmpty {
                StarkStreamingStatusBadge(status: session.streamingStatus, accent: accent)
            }

            Spacer(minLength: 4)

            Button {
                isDrawMode = false
                resetInteractiveState()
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
                resetInteractiveState()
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

    // MARK: - Studio Interactive Draw Toolbar (8 Tools, 7 Brushes, Colors + ColorPicker, Width & Opacity)

    private func studioDrawControlsBar(session: ImageCanvasSessionState) -> some View {
        VStack(spacing: 5) {
            // Row 1: 8 Tool Selector Chips (Freehand, Line, Arrow, Rect, Circle, Text Box, Eraser, Select/Move)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 4) {
                    ForEach(CanvasDrawTool.allCases) { tool in
                        let isSelected = (selectedTool == tool)
                        Button {
                            selectedTool = tool
                            activeStrokePoints = []
                            dragShapeStart01 = nil
                            dragShapeCurrent01 = nil
                            pendingTextAnchor01 = nil
                            if tool != .selectMove {
                                selectedLayerId = nil
                            }
                        } label: {
                            HStack(spacing: 3) {
                                Image(systemName: tool.symbolName)
                                    .font(.system(size: 10, weight: .semibold))
                                Text(tool.label)
                                    .font(.system(size: 9, weight: .semibold))
                            }
                            .foregroundStyle(isSelected ? Color.black : .white.opacity(0.85))
                            .padding(.horizontal, 7)
                            .padding(.vertical, 4)
                            .background(isSelected ? accent : Color.white.opacity(0.09), in: Capsule())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Tool \(tool.label)")
                    }
                }
                .padding(.horizontal, 8)
            }

            // Row 2: Brush Selector (7 studio brushes) OR Selected Vector Layer Actions
            if selectedTool == .selectMove {
                HStack(spacing: 8) {
                    if let selId = selectedLayerId {
                        Text("Selected: \(selId)")
                            .font(.system(size: 10, weight: .semibold, design: .monospaced))
                            .foregroundStyle(accent)
                            .lineLimit(1)
                        Spacer(minLength: 4)
                        Button {
                            if store.deleteVectorLayer(id: selId) {
                                selectedLayerId = nil
                            }
                        } label: {
                            HStack(spacing: 3) {
                                Image(systemName: "trash.fill")
                                    .font(.system(size: 9, weight: .bold))
                                Text("Delete")
                                    .font(.system(size: 9, weight: .bold))
                            }
                            .foregroundStyle(.white)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 3.5)
                            .background(Color.red.opacity(0.72), in: Capsule())
                        }
                        .buttonStyle(.plain)
                    } else {
                        Text(session.vectorLayerCount > 0 ? "Tap a vector shape to select & drag" : "No editable vector layers yet")
                            .font(.system(size: 10, weight: .medium))
                            .foregroundStyle(.white.opacity(0.65))
                            .lineLimit(1)
                        Spacer(minLength: 0)
                    }
                }
                .padding(.horizontal, 10)
            } else {
                // 7 Brush Styles Row
                if selectedTool != .eraser && selectedTool != .textbox {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 4) {
                            ForEach(DrawBrush.drawingBrushes, id: \.rawValue) { brush in
                                let active = (selectedBrush == brush)
                                Button {
                                    selectedBrush = brush
                                    strokeWidth = brush.defaultStrokeWidth
                                } label: {
                                    HStack(spacing: 3) {
                                        Image(systemName: brushSymbolName(for: brush))
                                            .font(.system(size: 9, weight: .semibold))
                                        Text(brush.shortDisplayName)
                                            .font(.system(size: 9, weight: .semibold, design: .monospaced))
                                    }
                                    .foregroundStyle(active ? Color.black : selectedSwiftColor)
                                    .padding(.horizontal, 7)
                                    .padding(.vertical, 3)
                                    .background(active ? selectedSwiftColor : selectedSwiftColor.opacity(0.14), in: Capsule())
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal, 8)
                    }
                }

                // Row 3: Color Swatches + Native ColorPicker + Stroke Width & Opacity
                HStack(spacing: 6) {
                    if selectedTool != .eraser {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 5) {
                                ForEach(Self.drawSwatches) { swatch in
                                    let isSelected = (swatch.id == selectedColorName)
                                    Button {
                                        selectedColorName = swatch.id
                                        customPickerColor = swatch.color
                                    } label: {
                                        Circle()
                                            .fill(swatch.color)
                                            .frame(width: 15, height: 15)
                                            .overlay(
                                                Circle()
                                                    .stroke(Color.white, lineWidth: isSelected ? 1.8 : 0.4)
                                                    .padding(isSelected ? -2 : 0)
                                            )
                                    }
                                    .buttonStyle(.plain)
                                    .accessibilityLabel("Color \(swatch.id)")
                                }

                                ColorPicker("", selection: $customPickerColor, supportsOpacity: false)
                                    .labelsHidden()
                                    .frame(width: 20, height: 20)
                                    .onChange(of: customPickerColor) { _, newColor in
                                        selectedColorName = hexString(from: newColor)
                                    }
                            }
                        }
                    }

                    // Width & Opacity compact controls
                    HStack(spacing: 6) {
                        HStack(spacing: 2) {
                            Image(systemName: "lineweight")
                                .font(.system(size: 9))
                                .foregroundStyle(.white.opacity(0.65))
                            Slider(value: $strokeWidth, in: 1.5...24.0)
                                .tint(selectedSwiftColor)
                                .frame(width: 48)
                        }
                        if selectedTool != .eraser {
                            HStack(spacing: 2) {
                                Image(systemName: "circle.lefthalf.filled")
                                    .font(.system(size: 9))
                                    .foregroundStyle(.white.opacity(0.65))
                                Slider(value: $strokeOpacity, in: 0.2...1.0)
                                    .tint(selectedSwiftColor)
                                    .frame(width: 44)
                            }
                        }
                    }
                }
                .padding(.horizontal, 8)
            }
        }
        .padding(.vertical, 6)
        .background(Color.black.opacity(0.52))
    }

    // MARK: - Image Surface, Vector Selection, Zoom/Pan & Before/After Compare

    private func imageCanvasBody(session: ImageCanvasSessionState) -> some View {
        GeometryReader { imgGeo in
            let containerSize = imgGeo.size
            let displayImage: UIImage = (isComparingOriginal ? store.originalComparisonImage() : nil) ?? session.currentImage
            let baseFitted = fittedImageRect(imageSize: displayImage.size, containerSize: containerSize)
            let transformedFitted = transformedImageRect(baseRect: baseFitted, containerSize: containerSize)

            ZStack(alignment: .topLeading) {
                Color.black.opacity(0.78)

                Image(uiImage: displayImage)
                    .resizable()
                    .interpolation(.high)
                    .frame(width: baseFitted.width, height: baseFitted.height)
                    .position(x: baseFitted.midX, y: baseFitted.midY)
                    .scaleEffect(CGFloat(store.viewportZoomScale), anchor: .center)
                    .rotationEffect(.degrees(store.viewportRotationDegrees), anchor: .center)
                    .offset(x: CGFloat(store.viewportPanX), y: CGFloat(store.viewportPanY))
                    .animation(.easeOut(duration: 0.16), value: store.viewportZoomScale)
                    .animation(.easeOut(duration: 0.16), value: store.viewportRotationDegrees)
                    .animation(.easeOut(duration: 0.14), value: store.viewportPanX)
                    .animation(.easeOut(duration: 0.14), value: store.viewportPanY)
                    .id("\(session.imageRevision)_\(isComparingOriginal ? 1 : 0)")

                // Selected vector layer dashed bounding highlight
                if isDrawMode,
                   selectedTool == .selectMove,
                   !isComparingOriginal,
                   let selId = selectedLayerId,
                   let bbox01 = store.boundingBoxNormalized01(forLayerId: selId) {
                    let selRect = CGRect(
                        x: transformedFitted.minX + bbox01.minX * transformedFitted.width,
                        y: transformedFitted.minY + bbox01.minY * transformedFitted.height,
                        width: max(18.0, bbox01.width * transformedFitted.width),
                        height: max(18.0, bbox01.height * transformedFitted.height)
                    )
                    RoundedRectangle(cornerRadius: 5)
                        .stroke(accent, style: StrokeStyle(lineWidth: 1.6, dash: [5, 4]))
                        .background(accent.opacity(0.10), in: RoundedRectangle(cornerRadius: 5))
                        .frame(width: selRect.width, height: selRect.height)
                        .position(x: selRect.midX, y: selRect.midY)
                        .allowsHitTesting(false)
                }

                // Interactive Gesture Surface
                if isDrawMode && !isComparingOriginal {
                    Color.clear
                        .contentShape(Rectangle())
                        .gesture(canvasInteractiveGesture(fittedRect: transformedFitted))
                } else if hasViewportTransform {
                    Color.clear
                        .contentShape(Rectangle())
                        .gesture(panZoomGesture())
                } else {
                    Color.clear
                        .contentShape(Rectangle())
                        .gesture(moveWindowGesture(session: session))
                }

                // Live Preview Overlay for Freehand / Line / Arrow / Rect / Circle / Eraser
                if isDrawMode && !isComparingOriginal {
                    liveToolPreviewOverlay(in: transformedFitted)
                        .allowsHitTesting(false)
                }

                // Top-left Before/After ORIGINAL indicator & Top-right Reset Zoom pill
                VStack {
                    HStack {
                        if isComparingOriginal {
                            Text("ORIGINAL")
                                .font(.system(size: 9, weight: .bold, design: .monospaced))
                                .foregroundStyle(.black)
                                .padding(.horizontal, 8)
                                .padding(.vertical, 3)
                                .background(accent, in: Capsule())
                        }
                        Spacer(minLength: 0)
                        if hasViewportTransform {
                            Button {
                                withAnimation(.easeOut(duration: 0.18)) {
                                    pinchZoomStart = nil
                                    rotationStartDegrees = nil
                                    panStartOffset = nil
                                    _ = store.resetViewport()
                                }
                            } label: {
                                let pillLabel: String = abs(store.viewportRotationDegrees) > 0.5
                                    ? String(format: "%.1f× · %.0f° · Reset", store.viewportZoomScale, store.viewportRotationDegrees)
                                    : String(format: "%.1f× · Reset", store.viewportZoomScale)
                                Text(pillLabel)
                                    .font(.system(size: 9, weight: .bold, design: .monospaced))
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 3.5)
                                    .background(Color.black.opacity(0.78), in: Capsule())
                                    .overlay(Capsule().stroke(accent.opacity(0.60), lineWidth: 0.9))
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel("Reset canvas viewport")
                        }
                    }
                    .padding(7)

                    Spacer(minLength: 0)

                    // Inline Text Box entry bar when user tapped canvas with Text Box tool
                    if let anchor = pendingTextAnchor01 {
                        HStack(spacing: 6) {
                            TextField("Type note text...", text: $pendingTextInput)
                                .font(.system(size: 11, weight: .medium))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 8)
                                .padding(.vertical, 5)
                                .background(Color.white.opacity(0.10), in: RoundedRectangle(cornerRadius: 8))
                                .submitLabel(.done)
                                .onSubmit { commitPendingTextBox(at: anchor) }

                            Button("Add") {
                                commitPendingTextBox(at: anchor)
                            }
                            .font(.system(size: 10, weight: .bold))
                            .foregroundStyle(.black)
                            .padding(.horizontal, 9)
                            .padding(.vertical, 5)
                            .background(accent, in: Capsule())
                            .buttonStyle(.plain)

                            Button {
                                pendingTextAnchor01 = nil
                                pendingTextInput = ""
                            } label: {
                                Image(systemName: "xmark")
                                    .font(.system(size: 9, weight: .bold))
                                    .foregroundStyle(.white.opacity(0.8))
                                    .frame(width: 22, height: 22)
                                    .background(Color.white.opacity(0.12), in: Circle())
                            }
                            .buttonStyle(.plain)
                        }
                        .padding(7)
                        .background(Color(red: 0.05, green: 0.06, blue: 0.10).opacity(0.95), in: RoundedRectangle(cornerRadius: 10))
                        .overlay(RoundedRectangle(cornerRadius: 10).stroke(accent.opacity(0.55), lineWidth: 1))
                        .padding(.horizontal, 8)
                        .padding(.bottom, 6)
                    } else if !store.statusToast.isEmpty {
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
                        .allowsHitTesting(false)
                        .transition(.opacity)
                    }
                }
            }
            .clipped()
            .contentShape(Rectangle())
            .simultaneousGesture(canvasPinchZoomGesture().simultaneously(with: canvasRotationGesture()))
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    @ViewBuilder
    private func liveToolPreviewOverlay(in fitted: CGRect) -> some View {
        if (selectedTool == .freehand || selectedTool == .eraser) && activeStrokePoints.count >= 2 {
            let previewColor = selectedTool == .eraser ? Color.white : selectedSwiftColor
            let effectiveOpacity = selectedTool == .eraser
                ? 0.55
                : (selectedBrush == .highlighter ? 0.42 : strokeOpacity)
            liveStrokePreviewPath(points01: activeStrokePoints, in: fitted)
                .stroke(
                    previewColor.opacity(effectiveOpacity),
                    style: StrokeStyle(
                        lineWidth: CGFloat(max(1.8, selectedTool == .eraser ? max(12.0, strokeWidth) : strokeWidth)),
                        lineCap: selectedBrush == .highlighter ? .butt : .round,
                        lineJoin: .round
                    )
                )
                .shadow(
                    color: (selectedTool == .freehand && selectedBrush == .neon) ? selectedSwiftColor.opacity(0.85) : .clear,
                    radius: (selectedTool == .freehand && selectedBrush == .neon) ? 6.0 : 0.0
                )
        } else if let p1n = dragShapeStart01, let p2n = dragShapeCurrent01 {
            let p1 = CGPoint(x: fitted.minX + p1n.x * fitted.width, y: fitted.minY + p1n.y * fitted.height)
            let p2 = CGPoint(x: fitted.minX + p2n.x * fitted.width, y: fitted.minY + p2n.y * fitted.height)
            let rect = CGRect(
                x: min(p1.x, p2.x),
                y: min(p1.y, p2.y),
                width: max(2.0, abs(p2.x - p1.x)),
                height: max(2.0, abs(p2.y - p1.y))
            )
            let stroke = StrokeStyle(lineWidth: CGFloat(max(2.0, strokeWidth * 0.85)), lineCap: .round, lineJoin: .round)

            switch selectedTool {
            case .line, .arrow:
                Path { p in
                    p.move(to: p1)
                    p.addLine(to: p2)
                    if selectedTool == .arrow {
                        let ang = atan2(p2.y - p1.y, p2.x - p1.x)
                        let len = CGFloat(max(12.0, strokeWidth * 2.8))
                        p.move(to: CGPoint(x: p2.x - len * cos(ang - 0.45), y: p2.y - len * sin(ang - 0.45)))
                        p.addLine(to: p2)
                        p.addLine(to: CGPoint(x: p2.x - len * cos(ang + 0.45), y: p2.y - len * sin(ang + 0.45)))
                    }
                }
                .stroke(selectedSwiftColor.opacity(strokeOpacity), style: stroke)

            case .rect:
                Path(roundedRect: rect, cornerRadius: 6)
                    .stroke(selectedSwiftColor.opacity(strokeOpacity), style: stroke)

            case .circle:
                Path(ellipseIn: rect)
                    .stroke(selectedSwiftColor.opacity(strokeOpacity), style: stroke)

            default:
                EmptyView()
            }
        }
    }

    // MARK: - Compact Bottom Action Toolbar

    private func bottomToolbar(session: ImageCanvasSessionState) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                // Draw Studio Toggle
                Button {
                    isDrawMode.toggle()
                    isComparingOriginal = false
                    activeStrokePoints = []
                    dragShapeStart01 = nil
                    dragShapeCurrent01 = nil
                    pendingTextAnchor01 = nil
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: isDrawMode ? "pencil.tip.crop.circle.fill" : "pencil.tip.crop.circle")
                            .font(.system(size: 12, weight: .semibold))
                        Text("Studio")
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
                .accessibilityLabel("Toggle studio draw toolbar")

                // Before / After Original Compare
                Button {
                    isComparingOriginal.toggle()
                } label: {
                    toolbarIconChip(
                        systemName: isComparingOriginal ? "eye.fill" : "eye",
                        disabled: !session.hasOriginalComparison && !session.canUndo,
                        tint: isComparingOriginal ? accent : nil
                    )
                }
                .buttonStyle(.plain)
                .disabled(!session.hasOriginalComparison && !session.canUndo)
                .accessibilityLabel("Compare before and after")

                // Zoom Out / Zoom In
                Button {
                    withAnimation(.easeOut(duration: 0.14)) {
                        store.setViewportZoom(store.viewportZoomScale - 0.5)
                    }
                } label: {
                    toolbarIconChip(systemName: "minus.magnifyingglass", disabled: store.viewportZoomScale <= 1.01)
                }
                .buttonStyle(.plain)
                .disabled(store.viewportZoomScale <= 1.01)
                .accessibilityLabel("Zoom out")

                Button {
                    withAnimation(.easeOut(duration: 0.14)) {
                        store.setViewportZoom(store.viewportZoomScale + 0.5)
                    }
                } label: {
                    toolbarIconChip(systemName: "plus.magnifyingglass", disabled: store.viewportZoomScale >= ImageCanvasStore.maxViewportZoom - 0.01)
                }
                .buttonStyle(.plain)
                .disabled(store.viewportZoomScale >= ImageCanvasStore.maxViewportZoom - 0.01)
                .accessibilityLabel("Zoom in")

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
                    isComparingOriginal = false
                    _ = store.undo()
                } label: {
                    toolbarIconChip(systemName: "arrow.uturn.backward", disabled: !session.canUndo)
                }
                .buttonStyle(.plain)
                .disabled(!session.canUndo)
                .accessibilityLabel("Undo edit")

                // Redo
                Button {
                    isComparingOriginal = false
                    _ = store.redo()
                } label: {
                    toolbarIconChip(systemName: "arrow.uturn.forward", disabled: !session.canRedo)
                }
                .buttonStyle(.plain)
                .disabled(!session.canRedo)
                .accessibilityLabel("Redo edit")

                // Reset to Original
                Button {
                    isComparingOriginal = false
                    selectedLayerId = nil
                    _ = store.reset()
                } label: {
                    toolbarIconChip(
                        systemName: "arrow.counterclockwise",
                        disabled: !session.canUndo && !session.canRedo && !session.hasOriginalComparison
                    )
                }
                .buttonStyle(.plain)
                .disabled(!session.canUndo && !session.canRedo && !session.hasOriginalComparison)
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
                let miniStatus = StarkStreamingStatusBadge.displayLabel(for: session.streamingStatus)
                Text(miniStatus.isEmpty ? "Tap to expand" : miniStatus)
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

    private func canvasPinchZoomGesture() -> some Gesture {
        MagnificationGesture()
            .onChanged { scale in
                let base = pinchZoomStart ?? store.viewportZoomScale
                if pinchZoomStart == nil {
                    pinchZoomStart = base
                }
                store.setViewportZoom(base * Double(scale))
            }
            .onEnded { _ in
                pinchZoomStart = nil
            }
    }

    private func canvasRotationGesture() -> some Gesture {
        RotationGesture()
            .onChanged { angle in
                let base = rotationStartDegrees ?? store.viewportRotationDegrees
                if rotationStartDegrees == nil {
                    rotationStartDegrees = base
                }
                store.setViewportRotation(base + angle.degrees)
            }
            .onEnded { _ in
                rotationStartDegrees = nil
            }
    }

    private func panZoomGesture() -> some Gesture {
        DragGesture(minimumDistance: 2, coordinateSpace: .local)
            .onChanged { value in
                let base = panStartOffset ?? CGSize(width: store.viewportPanX, height: store.viewportPanY)
                if panStartOffset == nil {
                    panStartOffset = base
                }
                store.setViewportPan(
                    x: Double(base.width + value.translation.width),
                    y: Double(base.height + value.translation.height)
                )
            }
            .onEnded { _ in
                panStartOffset = nil
            }
    }

    private func normalizedPoint01(from loc: CGPoint, in fittedRect: CGRect) -> CGPoint {
        guard fittedRect.width >= 4.0, fittedRect.height >= 4.0 else { return CGPoint(x: 0.5, y: 0.5) }
        let nx = ImageCanvasEngine.clampDouble(Double((loc.x - fittedRect.minX) / fittedRect.width), min: 0.0, max: 1.0)
        let ny = ImageCanvasEngine.clampDouble(Double((loc.y - fittedRect.minY) / fittedRect.height), min: 0.0, max: 1.0)
        return CGPoint(x: CGFloat(nx), y: CGFloat(ny))
    }

    private func canvasInteractiveGesture(fittedRect: CGRect) -> some Gesture {
        DragGesture(minimumDistance: 0, coordinateSpace: .local)
            .onChanged { value in
                let pt = normalizedPoint01(from: value.location, in: fittedRect)
                switch selectedTool {
                case .freehand, .eraser:
                    if let last = activeStrokePoints.last {
                        if hypot(pt.x - last.x, pt.y - last.y) < 0.004 { return }
                    }
                    activeStrokePoints.append(pt)

                case .line, .arrow, .rect, .circle:
                    if dragShapeStart01 == nil {
                        dragShapeStart01 = pt
                    }
                    dragShapeCurrent01 = pt

                case .textbox:
                    break

                case .selectMove:
                    if lastSelectDragPt01 == nil {
                        let startPt = normalizedPoint01(from: value.startLocation, in: fittedRect)
                        if let hitId = store.hitTestVectorLayer(atNormalized01: startPt) {
                            selectedLayerId = hitId
                            store.beginInteractiveLayerDrag()
                            lastSelectDragPt01 = startPt
                        } else {
                            selectedLayerId = nil
                            return
                        }
                    }
                    if let selId = selectedLayerId, let prev = lastSelectDragPt01 {
                        let dx = Double(pt.x - prev.x)
                        let dy = Double(pt.y - prev.y)
                        if abs(dx) > 0.001 || abs(dy) > 0.001 {
                            store.updateDraggedLayer(id: selId, dx01: dx, dy01: dy)
                            lastSelectDragPt01 = pt
                        }
                    }
                }
            }
            .onEnded { value in
                let endPt = normalizedPoint01(from: value.location, in: fittedRect)
                switch selectedTool {
                case .freehand:
                    let finished = activeStrokePoints
                    activeStrokePoints = []
                    if finished.count >= 2 {
                        store.commitUserStroke(
                            pointsNormalized01: finished,
                            colorName: selectedColorName,
                            brush: selectedBrush,
                            strokeWidth: strokeWidth,
                            opacity: strokeOpacity
                        )
                    }

                case .eraser:
                    let finished = activeStrokePoints
                    activeStrokePoints = []
                    if finished.count >= 2 {
                        store.commitUserStroke(
                            pointsNormalized01: finished,
                            colorName: "white",
                            brush: .eraser,
                            strokeWidth: max(12.0, strokeWidth),
                            opacity: 1.0
                        )
                    }

                case .line, .arrow, .rect, .circle:
                    let start = dragShapeStart01 ?? endPt
                    dragShapeStart01 = nil
                    dragShapeCurrent01 = nil
                    guard hypot(endPt.x - start.x, endPt.y - start.y) >= 0.015 else { return }
                    let x1 = Double(start.x) * 1000.0
                    let y1 = Double(start.y) * 1000.0
                    let x2 = Double(endPt.x) * 1000.0
                    let y2 = Double(endPt.y) * 1000.0
                    var shapeDict: [String: Any] = [
                        "op": "draw",
                        "color": selectedColorName,
                        "brush": selectedBrush.rawValue,
                        "stroke_width": strokeWidth,
                        "opacity": strokeOpacity
                    ]
                    if selectedTool == .line {
                        shapeDict["shape"] = "line"
                        shapeDict["x1"] = x1; shapeDict["y1"] = y1
                        shapeDict["x2"] = x2; shapeDict["y2"] = y2
                    } else if selectedTool == .arrow {
                        shapeDict["shape"] = "arrow"
                        shapeDict["x1"] = x1; shapeDict["y1"] = y1
                        shapeDict["x2"] = x2; shapeDict["y2"] = y2
                    } else if selectedTool == .rect {
                        shapeDict["shape"] = "rounded_rect"
                        shapeDict["box"] = [min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2)]
                    } else {
                        shapeDict["shape"] = "ellipse"
                        shapeDict["box"] = [min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2)]
                    }
                    _ = store.commitUserShape(shapeDict, summaryOverride: "Added \(selectedTool.label.lowercased())")

                case .textbox:
                    pendingTextAnchor01 = endPt
                    pendingTextInput = ""

                case .selectMove:
                    if lastSelectDragPt01 != nil {
                        store.commitInteractiveLayerDrag()
                        lastSelectDragPt01 = nil
                    } else {
                        selectedLayerId = store.hitTestVectorLayer(atNormalized01: endPt)
                    }
                }
            }
    }

    private func commitPendingTextBox(at anchor01: CGPoint) {
        let clean = pendingTextInput.trimmingCharacters(in: .whitespacesAndNewlines)
        pendingTextAnchor01 = nil
        pendingTextInput = ""
        guard !clean.isEmpty else { return }
        let shapeDict: [String: Any] = [
            "op": "draw",
            "shape": "textbox",
            "x": Double(anchor01.x) * 1000.0,
            "y": Double(anchor01.y) * 1000.0,
            "width": 340.0,
            "text": clean,
            "box_style": "glass",
            "color": selectedColorName,
            "opacity": strokeOpacity
        ]
        _ = store.commitUserShape(shapeDict, summaryOverride: "Added text box")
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

    private func transformedImageRect(baseRect: CGRect, containerSize: CGSize) -> CGRect {
        let cx = containerSize.width * 0.5
        let cy = containerSize.height * 0.5
        let scale = CGFloat(store.viewportZoomScale)
        let newW = baseRect.width * scale
        let newH = baseRect.height * scale
        let newMidX = cx + (baseRect.midX - cx) * scale + CGFloat(store.viewportPanX)
        let newMidY = cy + (baseRect.midY - cy) * scale + CGFloat(store.viewportPanY)
        return CGRect(
            x: newMidX - newW * 0.5,
            y: newMidY - newH * 0.5,
            width: newW,
            height: newH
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

    private func hexString(from swiftColor: Color) -> String {
        let ui = UIColor(swiftColor)
        var r: CGFloat = 0.0
        var g: CGFloat = 0.0
        var b: CGFloat = 0.0
        var a: CGFloat = 0.0
        guard ui.getRed(&r, green: &g, blue: &b, alpha: &a) else { return "amber" }
        let ri = Int(max(0, min(255, (Double(r) * 255.0).rounded())))
        let gi = Int(max(0, min(255, (Double(g) * 255.0).rounded())))
        let bi = Int(max(0, min(255, (Double(b) * 255.0).rounded())))
        return String(format: "#%02X%02X%02X", ri, gi, bi)
    }

    private func applyQuickOp(_ op: [String: Any], label: String) {
        isComparingOriginal = false
        _ = store.applyOperations([op], summaryOverride: label)
    }

    private func brushSymbolName(for brush: DrawBrush) -> String {
        switch brush {
        case .marker: return "paintbrush.pointed.fill"
        case .highlighter: return "highlighter"
        case .pen: return "pencil.tip"
        case .neon: return "sparkles"
        case .pencil: return "pencil"
        case .airbrush: return "wind"
        case .calligraphy: return "scribble"
        case .eraser: return "eraser.fill"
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
