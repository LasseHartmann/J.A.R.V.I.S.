import SwiftUI
import UIKit
import WebKit

/// Resolves Stark holographic accent colors and hex values from overlay/shape overrides or active `HudTheme`.
private enum VisualAccentPalette {
    static func resolve(name: String, theme: HudTheme) -> Color {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let lower = trimmed.lowercased()
        switch lower {
        case "amber":
            return Color(red: 0.941, green: 0.706, blue: 0.298)
        case "cyan":
            return Color(red: 0.320, green: 0.840, blue: 0.990)
        case "emerald":
            return Color(red: 0.204, green: 0.827, blue: 0.600)
        case "red":
            return Color(red: 0.973, green: 0.341, blue: 0.341)
        case "white":
            return Color.white
        case "", "theme":
            return theme.primaryColor
        default:
            if let hexColor = colorFromHex(trimmed) {
                return hexColor
            }
            return theme.primaryColor
        }
    }

    static func resolveShapeColor(shapeColor: String, fallback: Color, theme: HudTheme) -> Color {
        let trimmed = shapeColor.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return fallback }
        return resolve(name: trimmed, theme: theme)
    }

    static func resolveHex(name: String, theme: HudTheme) -> String {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        switch trimmed.lowercased() {
        case "amber":
            return "#F0B44C"
        case "cyan":
            return "#52D6FC"
        case "emerald":
            return "#34D399"
        case "red":
            return "#F85757"
        case "white":
            return "#FFFFFF"
        case "", "theme":
            return themeHex(theme)
        default:
            return VisualOverlayHtmlBuilder.sanitizeHexColor(trimmed, fallback: themeHex(theme))
        }
    }

    private static func themeHex(_ theme: HudTheme) -> String {
        switch theme {
        case .jarvisAmber: return "#F0B44C"
        case .arcFrost: return "#7DD3FC"
        case .obsidianMono: return "#F4F4F5"
        }
    }

    private static func colorFromHex(_ raw: String) -> Color? {
        let normalized = VisualOverlayHtmlBuilder.sanitizeHexColor(raw, fallback: "")
        guard normalized.count == 7 else { return nil }
        let hexDigits = String(normalized.dropFirst())
        guard let value = UInt64(hexDigits, radix: 16) else { return nil }
        let r = Double((value >> 16) & 0xFF) / 255.0
        let g = Double((value >> 8) & 0xFF) / 255.0
        let b = Double(value & 0xFF) / 255.0
        return Color(red: r, green: g, blue: b)
    }
}

/// 100% sandboxed offline `WKWebView` wrapper for `preset == .custom` Stark HTML/CSS/SVG/Canvas cards.
private struct SandboxedCustomWebView: UIViewRepresentable {
    let htmlContent: String

    func makeCoordinator() -> Coordinator {
        Coordinator()
    }

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.allowsInlineMediaPlayback = false
        config.suppressesIncrementalRendering = false
        let webpagePrefs = WKWebpagePreferences()
        webpagePrefs.allowsContentJavaScript = true
        config.defaultWebpagePreferences = webpagePrefs

        let webView = WKWebView(frame: .zero, configuration: config)
        webView.isOpaque = false
        webView.backgroundColor = .clear
        webView.scrollView.backgroundColor = .clear
        webView.scrollView.isOpaque = false
        webView.scrollView.showsHorizontalScrollIndicator = false
        webView.navigationDelegate = context.coordinator

        context.coordinator.lastLoadedHtml = htmlContent
        webView.loadHTMLString(htmlContent, baseURL: nil)
        return webView
    }

    func updateUIView(_ webView: WKWebView, context: Context) {
        if context.coordinator.lastLoadedHtml != htmlContent {
            context.coordinator.lastLoadedHtml = htmlContent
            webView.loadHTMLString(htmlContent, baseURL: nil)
        }
    }

    final class Coordinator: NSObject, WKNavigationDelegate {
        var lastLoadedHtml: String = ""

        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationAction: WKNavigationAction,
            decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
        ) {
            if navigationAction.navigationType == .other {
                let abs = navigationAction.request.url?.absoluteString.lowercased() ?? ""
                let scheme = navigationAction.request.url?.scheme?.lowercased() ?? ""
                if abs.isEmpty || abs == "about:blank" || scheme == "about" || scheme == "data" || scheme == "blob" {
                    decisionHandler(.allow)
                    return
                }
            }
            decisionHandler(.cancel)
        }
    }
}

/// Holographic Stark visual overlay stage layered over `JarvisMainView`.
/// Non-card regions pass taps straight through so the Fibonacci orb and controls remain unobstructed,
/// while HUD cards and shared-image preview frames respond immediately to dismiss taps.
struct VisualOverlayStageView: View {
    @ObservedObject var store: VisualOverlayStore
    let theme: HudTheme
    let sharedImageData: Data?

    @Environment(\.horizontalSizeClass) private var sizeClass

    private var activeOverlays: [VisualOverlayItem] {
        store.activeOverlays
    }

    private var annotations: [VisualOverlayItem] {
        activeOverlays.filter { (item: VisualOverlayItem) -> Bool in
            item.preset.isScreenAnnotation
        }
    }

    private var cards: [VisualOverlayItem] {
        activeOverlays.filter { (item: VisualOverlayItem) -> Bool in
            !item.preset.isScreenAnnotation
        }
    }

    private var sharedImage: UIImage? {
        guard let data = sharedImageData else { return nil }
        return UIImage(data: data)
    }

    private var isRegularWidth: Bool {
        sizeClass == .regular
    }

    var body: some View {
        ZStack {
            if !annotations.isEmpty {
                if let uiImage = sharedImage {
                    sharedImageAnnotationStage(uiImage: uiImage)
                        .transition(.asymmetric(
                            insertion: .scale(scale: 0.94).combined(with: .opacity),
                            removal: .opacity
                        ))
                } else {
                    workspaceAnnotationStage
                        .transition(.opacity)
                }
            }

            if !cards.isEmpty {
                hudCardsStage
                    .transition(.asymmetric(
                        insertion: .scale(scale: 0.94).combined(with: .opacity),
                        removal: .opacity
                    ))
            }
        }
        .animation(.spring(response: 0.34, dampingFraction: 0.84), value: activeOverlays)
    }

    // MARK: - Shared-Image Annotation Stage

    private func sharedImageAnnotationStage(uiImage: UIImage) -> some View {
        let primary = annotations.last ?? annotations[0]
        let accent = VisualAccentPalette.resolve(name: primary.accentColor, theme: theme)
        let imgAspect = max(0.25, min(4.0, uiImage.size.width / max(1.0, uiImage.size.height)))
        let maxCardWidth: CGFloat = isRegularWidth ? 560 : 350
        let maxImageHeight: CGFloat = isRegularWidth ? 400 : 280

        return VStack {
            Spacer(minLength: 0)
            VStack(spacing: 10) {
                HStack(spacing: 8) {
                    Circle()
                        .fill(accent)
                        .frame(width: 7, height: 7)
                        .shadow(color: accent.opacity(0.8), radius: 4)

                    Text("VISION · \(primary.preset.badgeLabel)")
                        .font(.system(size: 11, weight: .bold, design: .monospaced))
                        .tracking(1.4)
                        .foregroundStyle(accent)

                    if !primary.title.isEmpty {
                        Text(primary.title)
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.white.opacity(0.92))
                            .lineLimit(1)
                    }

                    Spacer(minLength: 6)

                    Button {
                        dismissAnnotations()
                    } label: {
                        Image(systemName: "xmark")
                            .font(.system(size: 11, weight: .bold))
                            .foregroundStyle(.white.opacity(0.82))
                            .frame(width: 26, height: 26)
                            .background(Color.white.opacity(0.10), in: Circle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Dismiss visual annotation")
                }

                Image(uiImage: uiImage)
                    .resizable()
                    .aspectRatio(imgAspect, contentMode: .fit)
                    .frame(maxWidth: maxCardWidth - 24, maxHeight: maxImageHeight)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                    .overlay {
                        GeometryReader { geo in
                            TimelineView(.animation) { timeline in
                                AnnotationCanvasLayer(
                                    annotations: annotations,
                                    theme: theme,
                                    canvasSize: geo.size,
                                    now: timeline.date
                                )
                            }
                        }
                        .allowsHitTesting(false)
                    }
                    .overlay(
                        RoundedRectangle(cornerRadius: 12)
                            .stroke(accent.opacity(0.35), lineWidth: 1)
                            .allowsHitTesting(false)
                    )

                if !primary.subtitle.isEmpty {
                    Text(primary.subtitle)
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.78))
                        .multilineTextAlignment(.center)
                        .lineLimit(3)
                }
            }
            .padding(14)
            .frame(maxWidth: maxCardWidth)
            .background(
                Color(red: 0.05, green: 0.06, blue: 0.08).opacity(0.94),
                in: RoundedRectangle(cornerRadius: 18)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 18)
                    .stroke(accent.opacity(0.45), lineWidth: 1)
            )
            .shadow(color: accent.opacity(0.18), radius: 18, x: 0, y: 6)
            .padding(.horizontal, 16)
            Spacer(minLength: 0)
        }
        .padding(.top, 64)
        .padding(.bottom, 78)
    }

    // MARK: - Workspace Annotation Stage (Pass-Through Over Canvas)

    private var workspaceAnnotationStage: some View {
        let primary = annotations.last ?? annotations[0]
        let accent = VisualAccentPalette.resolve(name: primary.accentColor, theme: theme)
        let pillLabel: String = {
            if primary.preset == .draw {
                return primary.title.isEmpty ? "Clear" : "\(primary.title) · Clear"
            }
            return primary.title.isEmpty ? primary.preset.badgeLabel : primary.title
        }()

        return ZStack {
            GeometryReader { geo in
                TimelineView(.animation) { timeline in
                    AnnotationCanvasLayer(
                        annotations: annotations,
                        theme: theme,
                        canvasSize: geo.size,
                        now: timeline.date
                    )
                }
            }
            .allowsHitTesting(false)

            // Compact top-right dismiss chip so workspace annotations stay 100% pass-through yet 1-tap dismissible
            VStack {
                HStack {
                    Spacer(minLength: 0)
                    Button {
                        dismissAnnotations()
                    } label: {
                        HStack(spacing: 6) {
                            Circle()
                                .fill(accent)
                                .frame(width: 6, height: 6)
                            Text(pillLabel)
                                .font(.system(size: 11, weight: .semibold, design: .monospaced))
                                .foregroundStyle(.white.opacity(0.90))
                                .lineLimit(1)
                            Image(systemName: "xmark")
                                .font(.system(size: 10, weight: .bold))
                                .foregroundStyle(accent)
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(Color(red: 0.05, green: 0.06, blue: 0.08).opacity(0.92), in: Capsule())
                        .overlay(Capsule().stroke(accent.opacity(0.45), lineWidth: 1))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Clear visual drawing")
                }
                .padding(.horizontal, 16)
                .padding(.top, 64)
                Spacer(minLength: 0)
            }
        }
    }

    // MARK: - HUD Preset Cards Stage

    private var hudCardsStage: some View {
        let anchorPosition = cards.last?.position ?? "top_right"
        let verticalAnchor = resolvedVerticalAnchor(anchorPosition)
        let horizontalAnchor = resolvedHorizontalAnchor(anchorPosition)
        let defaultMaxCardWidth: CGFloat = isRegularWidth ? 390 : 340
        let customHeightCap: CGFloat = isRegularWidth ? 460 : 320

        return VStack(spacing: 0) {
            if verticalAnchor == .bottom || verticalAnchor == .center {
                Spacer(minLength: 0)
            }

            HStack(spacing: 0) {
                if horizontalAnchor == .trailing || horizontalAnchor == .center {
                    Spacer(minLength: 0)
                }

                VStack(spacing: 10) {
                    ForEach(cards) { (item: VisualOverlayItem) in
                        HudPresetCardView(
                            item: item,
                            theme: theme,
                            maxBodyHeight: isRegularWidth ? 320 : 240,
                            maxCustomHeight: customHeightCap,
                            onDismiss: {
                                store.dismiss(id: item.id)
                            }
                        )
                        .frame(maxWidth: resolvedCardMaxWidth(for: item, defaultWidth: defaultMaxCardWidth))
                    }
                }

                if horizontalAnchor == .leading || horizontalAnchor == .center {
                    Spacer(minLength: 0)
                }
            }

            if verticalAnchor == .top || verticalAnchor == .center {
                Spacer(minLength: 0)
            }
        }
        .padding(.top, 64)
        .padding(.bottom, 80)
        .padding(.horizontal, 16)
    }

    private enum VerticalAnchor { case top, center, bottom }
    private enum HorizontalAnchor { case leading, center, trailing }

    private func resolvedVerticalAnchor(_ position: String) -> VerticalAnchor {
        switch position {
        case "bottom_left", "bottom_right":
            return .bottom
        case "center":
            return .center
        default:
            return .top
        }
    }

    private func resolvedHorizontalAnchor(_ position: String) -> HorizontalAnchor {
        if !isRegularWidth {
            return .center
        }
        switch position {
        case "top_left", "bottom_left":
            return .leading
        case "top_center", "center":
            return .center
        default:
            return .trailing
        }
    }

    private func resolvedCardMaxWidth(for item: VisualOverlayItem, defaultWidth: CGFloat) -> CGFloat {
        if item.preset == .custom {
            let requested = CGFloat(item.cardWidth)
            return isRegularWidth
                ? min(580.0, max(300.0, requested))
                : min(360.0, max(280.0, requested))
        }
        return defaultWidth
    }

    private func dismissAnnotations() {
        for item in annotations {
            store.dismiss(id: item.id)
        }
    }
}

// MARK: - Animated Vector Annotations (highlight, circle, callout, draw)

private struct AnnotationCanvasLayer: View {
    let annotations: [VisualOverlayItem]
    let theme: HudTheme
    let canvasSize: CGSize
    let now: Date

    var body: some View {
        let elapsed = now.timeIntervalSinceReferenceDate
        let pulse = 0.5 + 0.5 * sin(elapsed * 3.8)
        let dashPhase = CGFloat(elapsed * 26.0)

        return ZStack(alignment: .topLeading) {
            if canvasSize.width > 1.0 && canvasSize.height > 1.0 {
                ForEach(annotations) { (item: VisualOverlayItem) in
                    singleAnnotation(item: item, pulse: pulse, dashPhase: dashPhase)
                }
            }
        }
        .frame(width: canvasSize.width, height: canvasSize.height, alignment: .topLeading)
    }

    @ViewBuilder
    private func singleAnnotation(item: VisualOverlayItem, pulse: Double, dashPhase: CGFloat) -> some View {
        let accent = VisualAccentPalette.resolve(name: item.accentColor, theme: theme)
        let rect = resolvedRect(for: item)

        switch item.preset {
        case .highlight:
            HighlightAnnotationOverlay(
                rect: rect,
                canvasSize: canvasSize,
                title: item.title,
                subtitle: item.subtitle,
                accent: accent,
                pulse: pulse
            )
        case .circle:
            CircleAnnotationOverlay(
                rect: rect,
                canvasSize: canvasSize,
                title: item.title,
                subtitle: item.subtitle,
                accent: accent,
                pulse: pulse,
                dashPhase: dashPhase
            )
        case .callout:
            CalloutAnnotationOverlay(
                rect: rect,
                canvasSize: canvasSize,
                title: item.title,
                subtitle: item.subtitle,
                accent: accent,
                pulse: pulse
            )
        case .draw:
            DrawAnnotationOverlay(
                item: item,
                defaultAccent: accent,
                theme: theme,
                canvasSize: canvasSize,
                now: now
            )
        default:
            EmptyView()
        }
    }

    private func resolvedRect(for item: VisualOverlayItem) -> CGRect {
        let w = max(28.0, CGFloat(item.right01 - item.left01) * canvasSize.width)
        let h = max(24.0, CGFloat(item.bottom01 - item.top01) * canvasSize.height)
        let cx = CGFloat((item.left01 + item.right01) * 0.5) * canvasSize.width
        let cy = CGFloat((item.top01 + item.bottom01) * 0.5) * canvasSize.height
        let x = max(4.0, min(canvasSize.width - w - 4.0, cx - w * 0.5))
        let y = max(4.0, min(canvasSize.height - h - 4.0, cy - h * 0.5))
        return CGRect(x: x, y: y, width: min(w, max(24.0, canvasSize.width - 8.0)), height: min(h, max(20.0, canvasSize.height - 8.0)))
    }
}

// MARK: - Direct Over-Screen Drawing Overlay (`preset == .draw`)

private struct IndexedDrawShape: Identifiable {
    let index: Int
    let shape: DrawShape
    var id: String { shape.id }
}

private struct DrawAnnotationOverlay: View {
    let item: VisualOverlayItem
    let defaultAccent: Color
    let theme: HudTheme
    let canvasSize: CGSize
    let now: Date

    var body: some View {
        let ageSec = max(0.0, now.timeIntervalSince(item.createdAt))
        let indexed: [IndexedDrawShape] = item.shapes.enumerated().map { (pair: (offset: Int, element: DrawShape)) -> IndexedDrawShape in
            IndexedDrawShape(index: pair.offset, shape: pair.element)
        }

        ZStack(alignment: .topLeading) {
            ForEach(indexed) { (row: IndexedDrawShape) in
                let stagger = min(0.18, Double(row.index) * 0.03)
                let linearT = max(0.0, min(1.0, (ageSec - stagger) / 0.55))
                let inv = 1.0 - linearT
                let reveal = 1.0 - (inv * inv * inv)
                let shapeColor = VisualAccentPalette.resolveShapeColor(
                    shapeColor: row.shape.color,
                    fallback: defaultAccent,
                    theme: theme
                )
                drawSingleShape(shape: row.shape, color: shapeColor, reveal: reveal)
            }
        }
        .frame(width: canvasSize.width, height: canvasSize.height, alignment: .topLeading)
    }

    @ViewBuilder
    private func drawSingleShape(shape: DrawShape, color: Color, reveal: Double) -> some View {
        let w = Double(canvasSize.width)
        let h = Double(canvasSize.height)
        let dashPattern: [CGFloat] = shape.dashed ? [9.0, 6.0] : []
        let strokeStyle = StrokeStyle(
            lineWidth: CGFloat(shape.strokeWidth),
            lineCap: .round,
            lineJoin: .round,
            dash: dashPattern
        )

        switch shape.type {
        case "freehand":
            if shape.points.count >= 2 {
                let freehandShape = DrawFreehandPath(
                    points: shape.points,
                    canvasSize: canvasSize,
                    smooth: shape.smooth,
                    closed: shape.closed
                )
                ZStack(alignment: .topLeading) {
                    if shape.fill && shape.closed {
                        freehandShape
                            .fill(color.opacity(0.14 * reveal))
                    }
                    freehandShape
                        .trim(from: 0.0, to: CGFloat(reveal))
                        .stroke(color, style: strokeStyle)
                        .shadow(color: color.opacity(0.75), radius: 7.0)

                    if !shape.label.isEmpty {
                        let lx = max(68.0, min(w - 68.0, (shape.x1 + shape.x2) * 0.5 * w))
                        let lyRaw = shape.y1 * h - 18.0
                        let ly = lyRaw < 24.0 ? min(h - 24.0, shape.y2 * h + 18.0) : lyRaw
                        AnnotationBadgePill(title: shape.label, subtitle: "", accent: color)
                            .position(x: CGFloat(lx), y: CGFloat(ly))
                            .opacity(reveal)
                    }
                }
            }

        case "line":
            let lineShape = DrawLinePath(
                x1: shape.x1,
                y1: shape.y1,
                x2: shape.x2,
                y2: shape.y2,
                canvasSize: canvasSize
            )
            ZStack(alignment: .topLeading) {
                lineShape
                    .trim(from: 0.0, to: CGFloat(reveal))
                    .stroke(color, style: strokeStyle)
                    .shadow(color: color.opacity(0.72), radius: 6.0)

                if !shape.label.isEmpty {
                    let mx = max(68.0, min(w - 68.0, (shape.x1 + shape.x2) * 0.5 * w))
                    let my = max(24.0, min(h - 24.0, (shape.y1 + shape.y2) * 0.5 * h - 16.0))
                    AnnotationBadgePill(title: shape.label, subtitle: "", accent: color)
                        .position(x: CGFloat(mx), y: CGFloat(my))
                        .opacity(reveal)
                }
            }

        case "arrow":
            let x1d = shape.x1 * w
            let y1d = shape.y1 * h
            let x2d = shape.x2 * w
            let y2d = shape.y2 * h
            let dx = x2d - x1d
            let dy = y2d - y1d
            let cx = (x1d + x2d) * 0.5 - dy * shape.curve
            let cy = (y1d + y2d) * 0.5 + dx * shape.curve
            let headOpacity = reveal > 0.72 ? min(1.0, (reveal - 0.72) / 0.28) : 0.0

            ZStack(alignment: .topLeading) {
                DrawArrowShaftPath(
                    x1: x1d,
                    y1: y1d,
                    cx: cx,
                    cy: cy,
                    x2: x2d,
                    y2: y2d
                )
                .trim(from: 0.0, to: CGFloat(reveal))
                .stroke(color, style: strokeStyle)
                .shadow(color: color.opacity(0.75), radius: 6.0)

                DrawArrowHeadPath(
                    fromX: x1d,
                    fromY: y1d,
                    controlX: cx,
                    controlY: cy,
                    toX: x2d,
                    toY: y2d,
                    strokeWidth: shape.strokeWidth
                )
                .fill(color)
                .shadow(color: color.opacity(0.80), radius: 6.0)
                .opacity(headOpacity)

                if !shape.label.isEmpty {
                    let qx = 0.25 * x1d + 0.5 * cx + 0.25 * x2d
                    let qy = 0.25 * y1d + 0.5 * cy + 0.25 * y2d - 16.0
                    let lx = max(68.0, min(w - 68.0, qx))
                    let ly = max(24.0, min(h - 24.0, qy))
                    AnnotationBadgePill(title: shape.label, subtitle: "", accent: color)
                        .position(x: CGFloat(lx), y: CGFloat(ly))
                        .opacity(reveal)
                }
            }

        case "rect":
            let rx1 = min(shape.x1, shape.x2) * w
            let rx2 = max(shape.x1, shape.x2) * w
            let ry1 = min(shape.y1, shape.y2) * h
            let ry2 = max(shape.y1, shape.y2) * h
            let rw = max(14.0, rx2 - rx1)
            let rh = max(14.0, ry2 - ry1)
            let rcx = rx1 + rw * 0.5
            let rcy = ry1 + rh * 0.5
            let cr = CGFloat(shape.cornerRadius)

            ZStack(alignment: .topLeading) {
                if shape.fill {
                    RoundedRectangle(cornerRadius: cr)
                        .fill(color.opacity(0.14 * reveal))
                        .frame(width: CGFloat(rw), height: CGFloat(rh))
                        .position(x: CGFloat(rcx), y: CGFloat(rcy))
                }
                RoundedRectangle(cornerRadius: cr)
                    .trim(from: 0.0, to: CGFloat(reveal))
                    .stroke(color, style: strokeStyle)
                    .shadow(color: color.opacity(0.72), radius: 8.0)
                    .frame(width: CGFloat(rw), height: CGFloat(rh))
                    .position(x: CGFloat(rcx), y: CGFloat(rcy))

                if !shape.label.isEmpty {
                    let lx = max(72.0, min(w - 72.0, rcx))
                    let ly = ry1 < 38.0 ? min(h - 22.0, ry2 + 20.0) : max(22.0, ry1 - 20.0)
                    AnnotationBadgePill(title: shape.label, subtitle: "", accent: color)
                        .position(x: CGFloat(lx), y: CGFloat(ly))
                        .opacity(reveal)
                }
            }

        case "circle":
            let cx = shape.x1 * w
            let cy = shape.y1 * h
            let ew = max(18.0, shape.rx * 2.0 * w)
            let eh = max(18.0, shape.ry * 2.0 * h)

            ZStack(alignment: .topLeading) {
                if shape.fill {
                    Ellipse()
                        .fill(color.opacity(0.14 * reveal))
                        .frame(width: CGFloat(ew), height: CGFloat(eh))
                        .position(x: CGFloat(cx), y: CGFloat(cy))
                }
                Ellipse()
                    .trim(from: 0.0, to: CGFloat(reveal))
                    .stroke(color, style: strokeStyle)
                    .shadow(color: color.opacity(0.75), radius: 8.0)
                    .frame(width: CGFloat(ew), height: CGFloat(eh))
                    .position(x: CGFloat(cx), y: CGFloat(cy))

                if !shape.label.isEmpty {
                    let topEdge = cy - eh * 0.5
                    let botEdge = cy + eh * 0.5
                    let lx = max(72.0, min(w - 72.0, cx))
                    let ly = topEdge < 38.0 ? min(h - 22.0, botEdge + 20.0) : max(22.0, topEdge - 20.0)
                    AnnotationBadgePill(title: shape.label, subtitle: "", accent: color)
                        .position(x: CGFloat(lx), y: CGFloat(ly))
                        .opacity(reveal)
                }
            }

        case "text":
            let displayText = shape.text.isEmpty ? shape.label : shape.text
            if !displayText.isEmpty {
                let tx = max(56.0, min(w - 56.0, shape.x1 * w))
                let ty = max(24.0, min(h - 24.0, shape.y1 * h))
                let fontSize = CGFloat(shape.textSize)

                if shape.badge {
                    Text(displayText)
                        .font(.system(size: fontSize, weight: .bold))
                        .foregroundStyle(.white)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(
                            Color(red: 0.05, green: 0.06, blue: 0.08).opacity(0.92),
                            in: RoundedRectangle(cornerRadius: 10)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: 10)
                                .stroke(color.opacity(0.75), lineWidth: 1.2)
                        )
                        .shadow(color: color.opacity(0.35), radius: 8.0)
                        .position(x: CGFloat(tx), y: CGFloat(ty))
                        .opacity(reveal)
                } else {
                    Text(displayText)
                        .font(.system(size: fontSize, weight: .bold))
                        .foregroundStyle(color)
                        .multilineTextAlignment(.center)
                        .shadow(color: Color.black.opacity(0.85), radius: 4.0, x: 0, y: 1)
                        .shadow(color: color.opacity(0.55), radius: 6.0)
                        .position(x: CGFloat(tx), y: CGFloat(ty))
                        .opacity(reveal)
                }
            }

        case "svg_path":
            let commands = VisualOverlayParser.parseSvgPathCommands(shape.svgPath)
            if !commands.isEmpty {
                let svgShape = DrawSvgPathShape(commands: commands, canvasSize: canvasSize)
                let bounds = DrawSvgPathShape.approximateBounds(commands: commands, canvasSize: canvasSize)
                ZStack(alignment: .topLeading) {
                    if shape.fill {
                        svgShape
                            .fill(color.opacity(0.14 * reveal))
                    }
                    svgShape
                        .trim(from: 0.0, to: CGFloat(reveal))
                        .stroke(color, style: strokeStyle)
                        .shadow(color: color.opacity(0.75), radius: 7.0)

                    if !shape.label.isEmpty {
                        let lx = max(72.0, min(w - 72.0, Double(bounds.midX)))
                        let ly = Double(bounds.minY) < 38.0
                            ? min(h - 22.0, Double(bounds.maxY) + 20.0)
                            : max(22.0, Double(bounds.minY) - 20.0)
                        AnnotationBadgePill(title: shape.label, subtitle: "", accent: color)
                            .position(x: CGFloat(lx), y: CGFloat(ly))
                            .opacity(reveal)
                    }
                }
            }

        default:
            EmptyView()
        }
    }
}

private struct DrawFreehandPath: Shape {
    let points: [DrawPoint]
    let canvasSize: CGSize
    let smooth: Bool
    let closed: Bool

    func path(in _: CGRect) -> Path {
        var p = Path()
        guard points.count >= 2 else { return p }
        let w = Double(canvasSize.width)
        let h = Double(canvasSize.height)

        let pts: [CGPoint] = points.map { (pt: DrawPoint) -> CGPoint in
            CGPoint(x: CGFloat(pt.x * w), y: CGFloat(pt.y * h))
        }

        p.move(to: pts[0])
        if smooth && pts.count >= 3 {
            for i in 1..<(pts.count - 1) {
                let midX = (Double(pts[i].x) + Double(pts[i + 1].x)) * 0.5
                let midY = (Double(pts[i].y) + Double(pts[i + 1].y)) * 0.5
                p.addQuadCurve(
                    to: CGPoint(x: CGFloat(midX), y: CGFloat(midY)),
                    control: pts[i]
                )
            }
            p.addLine(to: pts[pts.count - 1])
        } else {
            for i in 1..<pts.count {
                p.addLine(to: pts[i])
            }
        }
        if closed {
            p.closeSubpath()
        }
        return p
    }
}

private struct DrawLinePath: Shape {
    let x1: Double
    let y1: Double
    let x2: Double
    let y2: Double
    let canvasSize: CGSize

    func path(in _: CGRect) -> Path {
        var p = Path()
        let w = Double(canvasSize.width)
        let h = Double(canvasSize.height)
        p.move(to: CGPoint(x: CGFloat(x1 * w), y: CGFloat(y1 * h)))
        p.addLine(to: CGPoint(x: CGFloat(x2 * w), y: CGFloat(y2 * h)))
        return p
    }
}

private struct DrawArrowShaftPath: Shape {
    let x1: Double
    let y1: Double
    let cx: Double
    let cy: Double
    let x2: Double
    let y2: Double

    func path(in _: CGRect) -> Path {
        var p = Path()
        p.move(to: CGPoint(x: CGFloat(x1), y: CGFloat(y1)))
        p.addQuadCurve(
            to: CGPoint(x: CGFloat(x2), y: CGFloat(y2)),
            control: CGPoint(x: CGFloat(cx), y: CGFloat(cy))
        )
        return p
    }
}

private struct DrawArrowHeadPath: Shape {
    let fromX: Double
    let fromY: Double
    let controlX: Double
    let controlY: Double
    let toX: Double
    let toY: Double
    let strokeWidth: Double

    func path(in _: CGRect) -> Path {
        var p = Path()
        let tx = toX - controlX
        let ty = toY - controlY
        let tLen = hypot(tx, ty)

        let ux: Double
        let uy: Double
        if tLen > 0.001 {
            ux = tx / tLen
            uy = ty / tLen
        } else {
            let dx = toX - fromX
            let dy = toY - fromY
            let dLen = hypot(dx, dy)
            ux = dLen > 0.001 ? (dx / dLen) : 1.0
            uy = dLen > 0.001 ? (dy / dLen) : 0.0
        }

        let angle = atan2(uy, ux)
        let headLen = max(11.0, strokeWidth * 3.8)
        let spread = 0.44

        let tip = CGPoint(x: CGFloat(toX), y: CGFloat(toY))
        let leftPt = CGPoint(
            x: CGFloat(toX - headLen * cos(angle - spread)),
            y: CGFloat(toY - headLen * sin(angle - spread))
        )
        let rightPt = CGPoint(
            x: CGFloat(toX - headLen * cos(angle + spread)),
            y: CGFloat(toY - headLen * sin(angle + spread))
        )

        p.move(to: tip)
        p.addLine(to: leftPt)
        p.addLine(to: rightPt)
        p.closeSubpath()
        return p
    }
}

private struct DrawSvgPathShape: Shape {
    let commands: [SvgPathCommand]
    let canvasSize: CGSize

    func path(in _: CGRect) -> Path {
        Self.buildPath(commands: commands, canvasSize: canvasSize)
    }

    static func approximateBounds(commands: [SvgPathCommand], canvasSize: CGSize) -> CGRect {
        let built = buildPath(commands: commands, canvasSize: canvasSize)
        let box = built.boundingRect
        if box.isEmpty || box.isNull {
            return CGRect(x: canvasSize.width * 0.5, y: canvasSize.height * 0.5, width: 1.0, height: 1.0)
        }
        return box
    }

    private static func buildPath(commands: [SvgPathCommand], canvasSize: CGSize) -> Path {
        var p = Path()
        guard !commands.isEmpty else { return p }

        var maxCoord = 0.0
        for cmd in commands {
            switch cmd {
            case .moveTo(let x, let y, _), .lineTo(let x, let y, _):
                maxCoord = max(maxCoord, max(abs(x), abs(y)))
            case .horizontalLineTo(let x, _):
                maxCoord = max(maxCoord, abs(x))
            case .verticalLineTo(let y, _):
                maxCoord = max(maxCoord, abs(y))
            case .quadCurveTo(let cx, let cy, let x, let y, _):
                maxCoord = max(maxCoord, max(max(abs(cx), abs(cy)), max(abs(x), abs(y))))
            case .cubicCurveTo(let c1x, let c1y, let c2x, let c2y, let x, let y, _):
                let m1 = max(abs(c1x), abs(c1y))
                let m2 = max(abs(c2x), abs(c2y))
                let m3 = max(abs(x), abs(y))
                maxCoord = max(maxCoord, max(m1, max(m2, m3)))
            case .closePath:
                break
            }
        }

        let w = Double(canvasSize.width)
        let h = Double(canvasSize.height)
        let normDiv: Double = maxCoord > 1.0 ? 1000.0 : 1.0
        let scaleX = w / normDiv
        let scaleY = h / normDiv

        var curX = 0.0
        var curY = 0.0
        var startX = 0.0
        var startY = 0.0

        for cmd in commands {
            switch cmd {
            case .moveTo(let x, let y, let relative):
                curX = relative ? (curX + x) : x
                curY = relative ? (curY + y) : y
                startX = curX
                startY = curY
                p.move(to: CGPoint(x: CGFloat(curX * scaleX), y: CGFloat(curY * scaleY)))

            case .lineTo(let x, let y, let relative):
                curX = relative ? (curX + x) : x
                curY = relative ? (curY + y) : y
                p.addLine(to: CGPoint(x: CGFloat(curX * scaleX), y: CGFloat(curY * scaleY)))

            case .horizontalLineTo(let x, let relative):
                curX = relative ? (curX + x) : x
                p.addLine(to: CGPoint(x: CGFloat(curX * scaleX), y: CGFloat(curY * scaleY)))

            case .verticalLineTo(let y, let relative):
                curY = relative ? (curY + y) : y
                p.addLine(to: CGPoint(x: CGFloat(curX * scaleX), y: CGFloat(curY * scaleY)))

            case .quadCurveTo(let cx, let cy, let x, let y, let relative):
                let acx = relative ? (curX + cx) : cx
                let acy = relative ? (curY + cy) : cy
                let ax = relative ? (curX + x) : x
                let ay = relative ? (curY + y) : y
                p.addQuadCurve(
                    to: CGPoint(x: CGFloat(ax * scaleX), y: CGFloat(ay * scaleY)),
                    control: CGPoint(x: CGFloat(acx * scaleX), y: CGFloat(acy * scaleY))
                )
                curX = ax
                curY = ay

            case .cubicCurveTo(let c1x, let c1y, let c2x, let c2y, let x, let y, let relative):
                let ac1x = relative ? (curX + c1x) : c1x
                let ac1y = relative ? (curY + c1y) : c1y
                let ac2x = relative ? (curX + c2x) : c2x
                let ac2y = relative ? (curY + c2y) : c2y
                let ax = relative ? (curX + x) : x
                let ay = relative ? (curY + y) : y
                p.addCurve(
                    to: CGPoint(x: CGFloat(ax * scaleX), y: CGFloat(ay * scaleY)),
                    control1: CGPoint(x: CGFloat(ac1x * scaleX), y: CGFloat(ac1y * scaleY)),
                    control2: CGPoint(x: CGFloat(ac2x * scaleX), y: CGFloat(ac2y * scaleY))
                )
                curX = ax
                curY = ay

            case .closePath:
                p.closeSubpath()
                curX = startX
                curY = startY
            }
        }

        return p
    }
}

private struct HighlightAnnotationOverlay: View {
    let rect: CGRect
    let canvasSize: CGSize
    let title: String
    let subtitle: String
    let accent: Color
    let pulse: Double

    var body: some View {
        let reticleExpand = CGFloat(pulse * 3.0)
        let bracketLen = max(10.0, min(20.0, min(rect.width, rect.height) * 0.28))

        ZStack(alignment: .topLeading) {
            RoundedRectangle(cornerRadius: 10)
                .fill(accent.opacity(0.08 + 0.09 * pulse))
                .overlay(
                    RoundedRectangle(cornerRadius: 10)
                        .stroke(accent.opacity(0.68 + 0.28 * pulse), lineWidth: 1.8)
                )
                .shadow(color: accent.opacity(0.45), radius: 10)
                .frame(width: rect.width, height: rect.height)
                .position(x: rect.midX, y: rect.midY)

            CornerReticlesPath(
                rect: rect.insetBy(dx: -reticleExpand, dy: -reticleExpand),
                bracketLength: bracketLen
            )
            .stroke(accent, style: StrokeStyle(lineWidth: 2.8, lineCap: .round, lineJoin: .round))
            .shadow(color: accent.opacity(0.75), radius: 6)

            if !title.isEmpty || !subtitle.isEmpty {
                let placeBelow = rect.minY < 46.0
                let badgeY = placeBelow
                    ? min(canvasSize.height - 22.0, rect.maxY + 22.0)
                    : max(22.0, rect.minY - 22.0)
                let badgeX = max(84.0, min(canvasSize.width - 84.0, rect.midX))

                AnnotationBadgePill(title: title, subtitle: subtitle, accent: accent)
                    .position(x: badgeX, y: badgeY)
            }
        }
    }
}

private struct CornerReticlesPath: Shape {
    let rect: CGRect
    let bracketLength: CGFloat

    func path(in _: CGRect) -> Path {
        var p = Path()
        let l = bracketLength

        // Top-left
        p.move(to: CGPoint(x: rect.minX, y: rect.minY + l))
        p.addLine(to: CGPoint(x: rect.minX, y: rect.minY))
        p.addLine(to: CGPoint(x: rect.minX + l, y: rect.minY))

        // Top-right
        p.move(to: CGPoint(x: rect.maxX - l, y: rect.minY))
        p.addLine(to: CGPoint(x: rect.maxX, y: rect.minY))
        p.addLine(to: CGPoint(x: rect.maxX, y: rect.minY + l))

        // Bottom-right
        p.move(to: CGPoint(x: rect.maxX, y: rect.maxY - l))
        p.addLine(to: CGPoint(x: rect.maxX, y: rect.maxY))
        p.addLine(to: CGPoint(x: rect.maxX - l, y: rect.maxY))

        // Bottom-left
        p.move(to: CGPoint(x: rect.minX + l, y: rect.maxY))
        p.addLine(to: CGPoint(x: rect.minX, y: rect.maxY))
        p.addLine(to: CGPoint(x: rect.minX, y: rect.maxY - l))

        return p
    }
}

private struct CircleAnnotationOverlay: View {
    let rect: CGRect
    let canvasSize: CGSize
    let title: String
    let subtitle: String
    let accent: Color
    let pulse: Double
    let dashPhase: CGFloat

    var body: some View {
        let paddedW = min(canvasSize.width - 10.0, max(44.0, rect.width * 1.16))
        let paddedH = min(canvasSize.height - 10.0, max(44.0, rect.height * 1.16))
        let outerGrow = CGFloat(8.0 + pulse * 5.0)
        let ellipseRect = CGRect(
            x: rect.midX - paddedW * 0.5,
            y: rect.midY - paddedH * 0.5,
            width: paddedW,
            height: paddedH
        )

        ZStack(alignment: .topLeading) {
            Ellipse()
                .stroke(
                    accent.opacity(0.45 + 0.30 * pulse),
                    style: StrokeStyle(lineWidth: 1.5, lineCap: .round, dash: [8, 6], dashPhase: dashPhase)
                )
                .frame(width: paddedW + outerGrow, height: paddedH + outerGrow)
                .position(x: rect.midX, y: rect.midY)

            Ellipse()
                .fill(accent.opacity(0.06 + 0.06 * pulse))
                .overlay(
                    Ellipse()
                        .stroke(accent.opacity(0.90), lineWidth: 2.6)
                )
                .shadow(color: accent.opacity(0.65), radius: 9)
                .frame(width: paddedW, height: paddedH)
                .position(x: rect.midX, y: rect.midY)

            CardinalTicksPath(rect: ellipseRect, tickLength: 7.0)
                .stroke(accent, style: StrokeStyle(lineWidth: 2.0, lineCap: .round))

            if !title.isEmpty || !subtitle.isEmpty {
                let placeBelow = ellipseRect.minY < 46.0
                let badgeY = placeBelow
                    ? min(canvasSize.height - 22.0, ellipseRect.maxY + 24.0)
                    : max(22.0, ellipseRect.minY - 24.0)
                let badgeX = max(84.0, min(canvasSize.width - 84.0, rect.midX))

                AnnotationBadgePill(title: title, subtitle: subtitle, accent: accent)
                    .position(x: badgeX, y: badgeY)
            }
        }
    }
}

private struct CardinalTicksPath: Shape {
    let rect: CGRect
    let tickLength: CGFloat

    func path(in _: CGRect) -> Path {
        var p = Path()
        let t = tickLength
        // North
        p.move(to: CGPoint(x: rect.midX, y: rect.minY - t * 0.6))
        p.addLine(to: CGPoint(x: rect.midX, y: rect.minY + t * 0.6))
        // South
        p.move(to: CGPoint(x: rect.midX, y: rect.maxY - t * 0.6))
        p.addLine(to: CGPoint(x: rect.midX, y: rect.maxY + t * 0.6))
        // West
        p.move(to: CGPoint(x: rect.minX - t * 0.6, y: rect.midY))
        p.addLine(to: CGPoint(x: rect.minX + t * 0.6, y: rect.midY))
        // East
        p.move(to: CGPoint(x: rect.maxX - t * 0.6, y: rect.midY))
        p.addLine(to: CGPoint(x: rect.maxX + t * 0.6, y: rect.midY))
        return p
    }
}

private struct CalloutAnnotationOverlay: View {
    let rect: CGRect
    let canvasSize: CGSize
    let title: String
    let subtitle: String
    let accent: Color
    let pulse: Double

    var body: some View {
        let targetPt = CGPoint(x: rect.midX, y: rect.midY)
        let placeLeft = targetPt.x > canvasSize.width * 0.54
        let placeBelow = targetPt.y < canvasSize.height * 0.30
        let dx: CGFloat = placeLeft ? -min(110.0, canvasSize.width * 0.28) : min(110.0, canvasSize.width * 0.28)
        let dy: CGFloat = placeBelow ? 64.0 : -64.0
        let badgeCenter = CGPoint(
            x: max(92.0, min(canvasSize.width - 92.0, targetPt.x + dx)),
            y: max(30.0, min(canvasSize.height - 30.0, targetPt.y + dy))
        )
        let rippleSize: CGFloat = CGFloat(18.0 + pulse * 14.0)

        ZStack(alignment: .topLeading) {
            CalloutArrowPath(from: badgeCenter, to: targetPt)
                .stroke(accent, style: StrokeStyle(lineWidth: 2.4, lineCap: .round, lineJoin: .round))
                .shadow(color: accent.opacity(0.75), radius: 6)

            Circle()
                .stroke(accent.opacity(0.60 - 0.35 * pulse), lineWidth: 1.8)
                .frame(width: rippleSize, height: rippleSize)
                .position(targetPt)

            Circle()
                .fill(accent)
                .frame(width: 9, height: 9)
                .shadow(color: accent.opacity(0.9), radius: 6)
                .position(targetPt)

            AnnotationBadgePill(
                title: title.isEmpty ? "TARGET" : title,
                subtitle: subtitle,
                accent: accent
            )
            .position(badgeCenter)
        }
    }
}

private struct CalloutArrowPath: Shape {
    let from: CGPoint
    let to: CGPoint

    func path(in _: CGRect) -> Path {
        var p = Path()
        let control = CGPoint(x: from.x, y: to.y)
        p.move(to: from)
        p.addQuadCurve(to: to, control: control)

        // Tangent at t = 1 for quadratic Bezier is (to - control)
        let tx = Double(to.x - control.x)
        let ty = Double(to.y - control.y)
        let len = hypot(tx, ty)
        let ux = len > 0.001 ? tx / len : (to.x >= from.x ? 1.0 : -1.0)
        let uy = len > 0.001 ? ty / len : 0.0
        let headLen = 11.0
        let headAngle = 0.45
        let baseAngle = atan2(uy, ux)

        let leftPt = CGPoint(
            x: Double(to.x) - headLen * cos(baseAngle - headAngle),
            y: Double(to.y) - headLen * sin(baseAngle - headAngle)
        )
        let rightPt = CGPoint(
            x: Double(to.x) - headLen * cos(baseAngle + headAngle),
            y: Double(to.y) - headLen * sin(baseAngle + headAngle)
        )

        p.move(to: leftPt)
        p.addLine(to: to)
        p.addLine(to: rightPt)
        return p
    }
}

private struct AnnotationBadgePill: View {
    let title: String
    let subtitle: String
    let accent: Color

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            if !title.isEmpty {
                Text(title)
                    .font(.caption.weight(.bold))
                    .foregroundStyle(.white)
                    .lineLimit(2)
            }
            if !subtitle.isEmpty {
                Text(subtitle)
                    .font(.caption2)
                    .foregroundStyle(.white.opacity(0.76))
                    .lineLimit(2)
            }
        }
        .padding(.horizontal, 11)
        .padding(.vertical, 6)
        .background(
            Color(red: 0.05, green: 0.06, blue: 0.08).opacity(0.94),
            in: RoundedRectangle(cornerRadius: 10)
        )
        .overlay(
            RoundedRectangle(cornerRadius: 10)
                .stroke(accent.opacity(0.65), lineWidth: 1)
        )
        .shadow(color: accent.opacity(0.28), radius: 8)
    }
}

// MARK: - HUD Preset Cards (custom, timeline, bullet_points, steps, stats)

private struct HudPresetCardView: View {
    let item: VisualOverlayItem
    let theme: HudTheme
    let maxBodyHeight: CGFloat
    let maxCustomHeight: CGFloat
    let onDismiss: () -> Void

    private var accent: Color {
        VisualAccentPalette.resolve(name: item.accentColor, theme: theme)
    }

    private var accentHex: String {
        VisualAccentPalette.resolveHex(name: item.accentColor, theme: theme)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            cardHeader

            if item.preset == .custom && !item.html.isEmpty {
                let wrappedHtml = VisualOverlayHtmlBuilder.wrapCustomHtml(
                    rawHtml: item.html,
                    accentHex: accentHex
                )
                let resolvedHeight = min(maxCustomHeight, max(160.0, CGFloat(item.cardHeight)))
                SandboxedCustomWebView(htmlContent: wrappedHtml)
                    .frame(height: resolvedHeight)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
            } else if !item.items.isEmpty {
                ScrollView(.vertical, showsIndicators: false) {
                    presetBody
                }
                .frame(maxHeight: maxBodyHeight)
            } else if !item.subtitle.isEmpty {
                Text(item.subtitle)
                    .font(.subheadline)
                    .foregroundStyle(.white.opacity(0.84))
            }
        }
        .padding(16)
        .background(
            ZStack {
                RoundedRectangle(cornerRadius: 18)
                    .fill(Color(red: 0.05, green: 0.06, blue: 0.08).opacity(0.92))
                RoundedRectangle(cornerRadius: 18)
                    .fill(
                        LinearGradient(
                            colors: [accent.opacity(0.09), Color.clear],
                            startPoint: .topLeading,
                            endPoint: .bottomTrailing
                        )
                    )
            }
        )
        .overlay(
            RoundedRectangle(cornerRadius: 18)
                .stroke(accent.opacity(0.45), lineWidth: 1)
        )
        .shadow(color: accent.opacity(0.16), radius: 16, x: 0, y: 6)
    }

    private var cardHeader: some View {
        let hasBodyContent = !item.items.isEmpty || (item.preset == .custom && !item.html.isEmpty)

        return HStack(alignment: .top, spacing: 10) {
            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 6) {
                    Circle()
                        .fill(accent)
                        .frame(width: 7, height: 7)
                        .shadow(color: accent.opacity(0.85), radius: 4)

                    Text(item.preset.badgeLabel)
                        .font(.system(size: 10, weight: .bold, design: .monospaced))
                        .tracking(1.6)
                        .foregroundStyle(accent)

                    if item.preset == .steps && !item.items.isEmpty {
                        let doneCount = item.items.filter { (entry: VisualEntryItem) -> Bool in
                            entry.done || entry.status == "done"
                        }.count
                        Text("\(doneCount)/\(item.items.count)")
                            .font(.system(size: 10, weight: .semibold, design: .monospaced))
                            .foregroundStyle(.white.opacity(0.75))
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(accent.opacity(0.16), in: Capsule())
                    }
                }

                if !item.title.isEmpty {
                    Text(item.title)
                        .font(.headline.weight(.semibold))
                        .foregroundStyle(.white)
                        .fixedSize(horizontal: false, vertical: true)
                }

                if !item.subtitle.isEmpty && hasBodyContent {
                    Text(item.subtitle)
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.68))
                        .fixedSize(horizontal: false, vertical: true)
                }
            }

            Spacer(minLength: 4)

            Button(action: onDismiss) {
                Image(systemName: "xmark")
                    .font(.system(size: 11, weight: .bold))
                    .foregroundStyle(.white.opacity(0.78))
                    .frame(width: 26, height: 26)
                    .background(Color.white.opacity(0.08), in: Circle())
                    .overlay(Circle().stroke(Color.white.opacity(0.12), lineWidth: 0.8))
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Dismiss visual overlay")
        }
    }

    @ViewBuilder
    private var presetBody: some View {
        switch item.preset {
        case .timeline:
            TimelinePresetBody(items: item.items, accent: accent)
        case .steps:
            StepsPresetBody(items: item.items, accent: accent)
        case .stats:
            StatsPresetBody(items: item.items, accent: accent)
        default:
            BulletPointsPresetBody(items: item.items, accent: accent)
        }
    }
}

private struct IndexedVisualEntry: Identifiable {
    let index: Int
    let entry: VisualEntryItem
    var id: String { entry.id }
}

private struct TimelinePresetBody: View {
    let items: [VisualEntryItem]
    let accent: Color

    var body: some View {
        let indexed: [IndexedVisualEntry] = items.enumerated().map { (pair: (offset: Int, element: VisualEntryItem)) -> IndexedVisualEntry in
            IndexedVisualEntry(index: pair.offset, entry: pair.element)
        }

        VStack(alignment: .leading, spacing: 0) {
            ForEach(indexed) { (row: IndexedVisualEntry) in
                let entry = row.entry
                let isLast = row.index == indexed.count - 1
                let isDone = entry.done || entry.status == "done" || entry.status == "completed"
                let isActive = !isDone && (entry.status == "active" || entry.status == "current" || entry.status == "in_progress")

                HStack(alignment: .top, spacing: 12) {
                    VStack(spacing: 0) {
                        ZStack {
                            if isActive {
                                Circle()
                                    .fill(accent.opacity(0.28))
                                    .frame(width: 18, height: 18)
                                Circle()
                                    .fill(accent)
                                    .frame(width: 9, height: 9)
                                    .shadow(color: accent.opacity(0.9), radius: 5)
                            } else if isDone {
                                Circle()
                                    .fill(accent)
                                    .frame(width: 14, height: 14)
                                Image(systemName: "checkmark")
                                    .font(.system(size: 8, weight: .bold))
                                    .foregroundStyle(.black)
                            } else {
                                Circle()
                                    .fill(Color(red: 0.05, green: 0.06, blue: 0.08))
                                    .frame(width: 12, height: 12)
                                    .overlay(Circle().stroke(accent.opacity(0.60), lineWidth: 1.6))
                            }
                        }
                        .frame(width: 18, height: 18)

                        if !isLast {
                            Rectangle()
                                .fill(accent.opacity(isDone ? 0.55 : 0.24))
                                .frame(width: 1.6)
                                .frame(minHeight: 22)
                        }
                    }

                    VStack(alignment: .leading, spacing: 3) {
                        if !entry.time.isEmpty {
                            Text(entry.time)
                                .font(.system(size: 11, weight: .semibold, design: .monospaced))
                                .foregroundStyle(accent)
                        }

                        Text(entry.title)
                            .font(.subheadline.weight(isActive ? .semibold : .medium))
                            .foregroundStyle(isDone ? .white.opacity(0.75) : .white)
                            .fixedSize(horizontal: false, vertical: true)

                        if !entry.detail.isEmpty {
                            Text(entry.detail)
                                .font(.caption)
                                .foregroundStyle(.white.opacity(0.66))
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    .padding(.bottom, isLast ? 2 : 12)
                }
            }
        }
    }
}

private struct BulletPointsPresetBody: View {
    let items: [VisualEntryItem]
    let accent: Color

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            ForEach(items) { (entry: VisualEntryItem) in
                HStack(alignment: .top, spacing: 10) {
                    Circle()
                        .fill(accent)
                        .frame(width: 6, height: 6)
                        .shadow(color: accent.opacity(0.8), radius: 3)
                        .padding(.top, 6)

                    VStack(alignment: .leading, spacing: 2) {
                        HStack(alignment: .firstTextBaseline, spacing: 6) {
                            Text(entry.title)
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(.white.opacity(0.95))
                                .fixedSize(horizontal: false, vertical: true)

                            if !entry.value.isEmpty {
                                Spacer(minLength: 4)
                                Text(entry.value)
                                    .font(.system(size: 12, weight: .semibold, design: .monospaced))
                                    .foregroundStyle(accent)
                            }
                        }

                        if !entry.detail.isEmpty {
                            Text(entry.detail)
                                .font(.caption)
                                .foregroundStyle(.white.opacity(0.68))
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                }
            }
        }
    }
}

private struct StepsPresetBody: View {
    let items: [VisualEntryItem]
    let accent: Color

    var body: some View {
        let indexed: [IndexedVisualEntry] = items.enumerated().map { (pair: (offset: Int, element: VisualEntryItem)) -> IndexedVisualEntry in
            IndexedVisualEntry(index: pair.offset, entry: pair.element)
        }

        VStack(alignment: .leading, spacing: 9) {
            ForEach(indexed) { (row: IndexedVisualEntry) in
                let entry = row.entry
                let stepNum = String(format: "%02d", row.index + 1)
                let isDone = entry.done || entry.status == "done" || entry.status == "completed"
                let isActive = !isDone && (entry.status == "active" || entry.status == "current" || entry.status == "in_progress")

                HStack(alignment: .top, spacing: 10) {
                    ZStack {
                        RoundedRectangle(cornerRadius: 7)
                            .fill(isActive || isDone ? accent : Color.white.opacity(0.06))
                            .overlay(
                                RoundedRectangle(cornerRadius: 7)
                                    .stroke(accent.opacity(isActive ? 0.95 : 0.40), lineWidth: 1)
                            )
                        if isDone {
                            Image(systemName: "checkmark")
                                .font(.system(size: 11, weight: .bold))
                                .foregroundStyle(.black)
                        } else {
                            Text(stepNum)
                                .font(.system(size: 11, weight: .bold, design: .monospaced))
                                .foregroundStyle(isActive ? .black : accent)
                        }
                    }
                    .frame(width: 26, height: 24)

                    VStack(alignment: .leading, spacing: 2) {
                        Text(entry.title)
                            .font(.subheadline.weight(isActive ? .semibold : .medium))
                            .foregroundStyle(isDone ? .white.opacity(0.68) : .white)
                            .fixedSize(horizontal: false, vertical: true)

                        if !entry.detail.isEmpty {
                            Text(entry.detail)
                                .font(.caption)
                                .foregroundStyle(.white.opacity(0.66))
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                }
                .padding(.horizontal, isActive ? 8 : 0)
                .padding(.vertical, isActive ? 6 : 0)
                .background(
                    RoundedRectangle(cornerRadius: 10)
                        .fill(isActive ? accent.opacity(0.11) : Color.clear)
                )
            }
        }
    }
}

private struct StatsPresetBody: View {
    let items: [VisualEntryItem]
    let accent: Color

    private let columns: [GridItem] = [
        GridItem(.flexible(), spacing: 10),
        GridItem(.flexible(), spacing: 10)
    ]

    var body: some View {
        LazyVGrid(columns: columns, alignment: .leading, spacing: 10) {
            ForEach(items) { (entry: VisualEntryItem) in
                VStack(alignment: .leading, spacing: 4) {
                    Text(entry.title.uppercased())
                        .font(.system(size: 10, weight: .semibold, design: .monospaced))
                        .tracking(0.8)
                        .foregroundStyle(.white.opacity(0.60))
                        .lineLimit(1)

                    Text(entry.value.isEmpty ? entry.title : entry.value)
                        .font(.system(size: 19, weight: .bold, design: .monospaced))
                        .foregroundStyle(accent)
                        .lineLimit(1)
                        .minimumScaleFactor(0.7)

                    if !entry.detail.isEmpty {
                        Text(entry.detail)
                            .font(.caption2)
                            .foregroundStyle(.white.opacity(0.68))
                            .lineLimit(2)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(10)
                .background(Color.white.opacity(0.05), in: RoundedRectangle(cornerRadius: 12))
                .overlay(
                    RoundedRectangle(cornerRadius: 12)
                        .stroke(accent.opacity(0.24), lineWidth: 0.9)
                )
            }
        }
    }
}
