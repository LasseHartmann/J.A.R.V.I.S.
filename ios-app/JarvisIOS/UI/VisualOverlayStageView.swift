import SwiftUI
import UIKit
import WebKit

/// Resolves Stark holographic and physical marker colors + hex values from overlay/shape overrides or active `HudTheme`.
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
        case "yellow":
            return Color(red: 0.992, green: 0.878, blue: 0.278)
        case "pink":
            return Color(red: 0.957, green: 0.447, blue: 0.714)
        case "white":
            return Color.white
        case "black":
            return Color(red: 15.0 / 255.0, green: 23.0 / 255.0, blue: 42.0 / 255.0)
        case "navy":
            return Color(red: 30.0 / 255.0, green: 58.0 / 255.0, blue: 138.0 / 255.0)
        case "blue":
            return Color(red: 37.0 / 255.0, green: 99.0 / 255.0, blue: 235.0 / 255.0)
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
        case "yellow":
            return "#FDE047"
        case "pink":
            return "#F472B6"
        case "white":
            return "#FFFFFF"
        case "black":
            return "#0F172A"
        case "navy":
            return "#1E3A8A"
        case "blue":
            return "#2563EB"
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

/// Formats subtle model tier pills (`NEON` / `CARBON`) for Vision-generated projections and marker drawings.
private enum VisualModelBadge {
    static func shortLabel(for modelUsed: String) -> String {
        let lower = modelUsed.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if lower.contains("carbon") { return "CARBON" }
        if lower.contains("neon") { return "NEON" }
        if lower.contains("hydrogen") { return "HYDROGEN" }
        return ""
    }
}

/// 100% sandboxed offline `WKWebView` wrapper for transparent full-screen scene projections and floating interactive cards.
private struct SandboxedCustomWebView: UIViewRepresentable {
    let htmlContent: String
    let isInteractive: Bool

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
        webView.scrollView.showsVerticalScrollIndicator = isInteractive
        webView.scrollView.isScrollEnabled = isInteractive
        webView.scrollView.bounces = isInteractive
        webView.isUserInteractionEnabled = isInteractive
        webView.navigationDelegate = context.coordinator

        context.coordinator.lastLoadedHtml = htmlContent
        webView.loadHTMLString(htmlContent, baseURL: nil)
        return webView
    }

    func updateUIView(_ webView: WKWebView, context: Context) {
        webView.isUserInteractionEnabled = isInteractive
        webView.scrollView.isScrollEnabled = isInteractive
        webView.scrollView.bounces = isInteractive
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

/// Preset-free Stark screen marker & holographic scene projection stage layered over `JarvisMainView`.
/// Full-screen projections and marker drawings stay pass-through so the Fibonacci orb and controls remain unobstructed,
/// while shared-photo frames, top-right clear pills, and floating interactive cards respond cleanly to taps.
struct VisualOverlayStageView: View {
    @ObservedObject var store: VisualOverlayStore
    let theme: HudTheme
    let sharedImageData: Data?

    @Environment(\.horizontalSizeClass) private var sizeClass

    private var activeOverlays: [VisualOverlayItem] {
        store.activeOverlays
    }

    private var sceneItems: [VisualOverlayItem] {
        activeOverlays.filter { (item: VisualOverlayItem) -> Bool in
            item.kind == .draw || (item.kind == .project && item.projectionMode == .fullscreen)
        }
    }

    private var drawSceneItems: [VisualOverlayItem] {
        sceneItems.filter { (item: VisualOverlayItem) -> Bool in
            item.kind == .draw
        }
    }

    private var fullscreenProjectionItems: [VisualOverlayItem] {
        sceneItems.filter { (item: VisualOverlayItem) -> Bool in
            item.kind == .project && item.projectionMode == .fullscreen && !item.html.isEmpty
        }
    }

    private var cardItems: [VisualOverlayItem] {
        activeOverlays.filter { (item: VisualOverlayItem) -> Bool in
            item.kind == .project && item.projectionMode == .card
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
            if !sceneItems.isEmpty {
                if let uiImage = sharedImage {
                    sharedImageSceneStage(uiImage: uiImage)
                        .transition(.asymmetric(
                            insertion: .scale(scale: 0.94).combined(with: .opacity),
                            removal: .opacity
                        ))
                } else {
                    workspaceSceneStage
                        .transition(.opacity)
                }
            }

            if !cardItems.isEmpty {
                floatingCardsStage
                    .transition(.asymmetric(
                        insertion: .scale(scale: 0.94).combined(with: .opacity),
                        removal: .opacity
                    ))
            }
        }
        .animation(.spring(response: 0.34, dampingFraction: 0.84), value: activeOverlays)
    }

    // MARK: - Shared-Image Scene Projection & Marker Stage

    private func sharedImageSceneStage(uiImage: UIImage) -> some View {
        let primary = sceneItems.last ?? sceneItems[0]
        let accent = VisualAccentPalette.resolve(name: primary.accentColor, theme: theme)
        let modelBadge = VisualModelBadge.shortLabel(for: primary.modelUsed)
        let headerKindLabel = primary.kind == .project ? "SCENE PROJECTION" : "SCREEN MARKER"
        let imgWidth = Double(uiImage.size.width)
        let imgHeight = max(1.0, Double(uiImage.size.height))
        let imgAspect = CGFloat(max(0.25, min(4.0, imgWidth / imgHeight)))
        let maxCardWidth: CGFloat = isRegularWidth ? 580.0 : 356.0
        let maxImageHeight: CGFloat = isRegularWidth ? 420.0 : 300.0

        return VStack {
            Spacer(minLength: 0)
            VStack(spacing: 10) {
                HStack(spacing: 8) {
                    Circle()
                        .fill(accent)
                        .frame(width: 7, height: 7)
                        .shadow(color: accent.opacity(0.8), radius: 4)

                    Text(headerKindLabel)
                        .font(.system(size: 10, weight: .bold, design: .monospaced))
                        .tracking(1.4)
                        .foregroundStyle(accent)

                    if !modelBadge.isEmpty {
                        ModelBadgePill(label: modelBadge, accent: accent)
                    }

                    if !primary.title.isEmpty {
                        Text(primary.title)
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.white.opacity(0.92))
                            .lineLimit(1)
                    }

                    Spacer(minLength: 6)

                    Button {
                        dismissSceneItems()
                    } label: {
                        Image(systemName: "xmark")
                            .font(.system(size: 11, weight: .bold))
                            .foregroundStyle(.white.opacity(0.82))
                            .frame(width: 26, height: 26)
                            .background(Color.white.opacity(0.10), in: Circle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Dismiss scene overlay")
                }

                Image(uiImage: uiImage)
                    .resizable()
                    .aspectRatio(imgAspect, contentMode: .fit)
                    .frame(maxWidth: maxCardWidth - 24.0, maxHeight: maxImageHeight)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                    .overlay {
                        ZStack {
                            ForEach(fullscreenProjectionItems) { (item: VisualOverlayItem) in
                                let hex = VisualAccentPalette.resolveHex(name: item.accentColor, theme: theme)
                                let wrapped = VisualOverlayHtmlBuilder.wrapFullscreenProjectionHtml(
                                    rawHtml: item.html,
                                    accentHex: hex
                                )
                                SandboxedCustomWebView(htmlContent: wrapped, isInteractive: false)
                                    .allowsHitTesting(false)
                            }

                            if !drawSceneItems.isEmpty {
                                GeometryReader { geo in
                                    TimelineView(.animation) { timeline in
                                        ZStack(alignment: .topLeading) {
                                            ForEach(drawSceneItems) { (item: VisualOverlayItem) in
                                                let itemAccent = VisualAccentPalette.resolve(name: item.accentColor, theme: theme)
                                                DrawAnnotationOverlay(
                                                    item: item,
                                                    defaultAccent: itemAccent,
                                                    theme: theme,
                                                    canvasSize: geo.size,
                                                    now: timeline.date
                                                )
                                            }
                                        }
                                        .frame(width: geo.size.width, height: geo.size.height, alignment: .topLeading)
                                    }
                                }
                                .allowsHitTesting(false)
                            }
                        }
                        .clipShape(RoundedRectangle(cornerRadius: 12))
                        .allowsHitTesting(false)
                    }
                    .overlay(
                        RoundedRectangle(cornerRadius: 12)
                            .stroke(accent.opacity(0.38), lineWidth: 1)
                            .allowsHitTesting(false)
                    )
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

    // MARK: - Full-Workspace Transparent Projection & Marker Stage

    private var workspaceSceneStage: some View {
        let primary = sceneItems.last ?? sceneItems[0]
        let accent = VisualAccentPalette.resolve(name: primary.accentColor, theme: theme)
        let modelBadge = VisualModelBadge.shortLabel(for: primary.modelUsed)
        let defaultKindName = primary.kind == .project ? "Projection" : "Marker"
        let pillLabel = primary.title.isEmpty
            ? "\(defaultKindName) · Clear"
            : "\(primary.title) · Clear"

        return ZStack {
            ForEach(fullscreenProjectionItems) { (item: VisualOverlayItem) in
                let hex = VisualAccentPalette.resolveHex(name: item.accentColor, theme: theme)
                let wrapped = VisualOverlayHtmlBuilder.wrapFullscreenProjectionHtml(
                    rawHtml: item.html,
                    accentHex: hex
                )
                SandboxedCustomWebView(htmlContent: wrapped, isInteractive: false)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .allowsHitTesting(false)
            }

            if !drawSceneItems.isEmpty {
                GeometryReader { geo in
                    TimelineView(.animation) { timeline in
                        ZStack(alignment: .topLeading) {
                            ForEach(drawSceneItems) { (item: VisualOverlayItem) in
                                let itemAccent = VisualAccentPalette.resolve(name: item.accentColor, theme: theme)
                                DrawAnnotationOverlay(
                                    item: item,
                                    defaultAccent: itemAccent,
                                    theme: theme,
                                    canvasSize: geo.size,
                                    now: timeline.date
                                )
                            }
                        }
                        .frame(width: geo.size.width, height: geo.size.height, alignment: .topLeading)
                    }
                }
                .allowsHitTesting(false)
            }

            // Compact top-right dismiss pill so full-screen projections & marker strokes stay 100% pass-through
            VStack {
                HStack {
                    Spacer(minLength: 0)
                    Button {
                        dismissSceneItems()
                    } label: {
                        HStack(spacing: 6) {
                            Circle()
                                .fill(accent)
                                .frame(width: 6, height: 6)

                            if !modelBadge.isEmpty {
                                ModelBadgePill(label: modelBadge, accent: accent)
                            }

                            Text(pillLabel)
                                .font(.system(size: 11, weight: .semibold, design: .monospaced))
                                .foregroundStyle(.white.opacity(0.92))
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
                    .accessibilityLabel("Clear screen overlay")
                }
                .padding(.horizontal, 16)
                .padding(.top, 64)
                Spacer(minLength: 0)
            }
        }
    }

    // MARK: - Floating Self-Made Interactive Card Stage (`mode == .card`)

    private var floatingCardsStage: some View {
        let anchorPosition = cardItems.last?.position ?? "top_right"
        let verticalAnchor = resolvedVerticalAnchor(anchorPosition)
        let horizontalAnchor = resolvedHorizontalAnchor(anchorPosition)
        let customHeightCap: CGFloat = isRegularWidth ? 460.0 : 320.0

        return VStack(spacing: 0) {
            if verticalAnchor == .bottom || verticalAnchor == .center {
                Spacer(minLength: 0)
            }

            HStack(spacing: 0) {
                if horizontalAnchor == .trailing || horizontalAnchor == .center {
                    Spacer(minLength: 0)
                }

                VStack(spacing: 10) {
                    ForEach(cardItems) { (item: VisualOverlayItem) in
                        ProjectionCardView(
                            item: item,
                            theme: theme,
                            maxCustomHeight: customHeightCap,
                            onDismiss: {
                                store.dismiss(id: item.id)
                            }
                        )
                        .frame(maxWidth: resolvedCardMaxWidth(for: item))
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

    private func resolvedCardMaxWidth(for item: VisualOverlayItem) -> CGFloat {
        let requested = CGFloat(item.cardWidth)
        return isRegularWidth
            ? min(580.0, max(300.0, requested))
            : min(360.0, max(280.0, requested))
    }

    private func dismissSceneItems() {
        for item in sceneItems {
            store.dismiss(id: item.id)
        }
    }
}

// MARK: - Subtle Model Badge Pill & Label Pill

private struct ModelBadgePill: View {
    let label: String
    let accent: Color

    var body: some View {
        Text(label)
            .font(.system(size: 9, weight: .bold, design: .monospaced))
            .tracking(0.8)
            .foregroundStyle(accent)
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .background(accent.opacity(0.16), in: Capsule())
            .overlay(Capsule().stroke(accent.opacity(0.40), lineWidth: 0.8))
    }
}

private struct AnnotationBadgePill: View {
    let title: String
    let accent: Color

    var body: some View {
        Text(title)
            .font(.caption.weight(.bold))
            .foregroundStyle(.white)
            .lineLimit(2)
            .padding(.horizontal, 11)
            .padding(.vertical, 6)
            .background(
                Color(red: 0.05, green: 0.06, blue: 0.08).opacity(0.92),
                in: RoundedRectangle(cornerRadius: 10)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 10)
                    .stroke(accent.opacity(0.65), lineWidth: 1)
            )
            .shadow(color: Color.black.opacity(0.45), radius: 6)
    }
}

/// First-class wrapped multi-line on-screen text box rendered for `shape.type == "textbox"`.
private struct DrawTextBoxView: View {
    let shape: DrawShape
    let displayText: String
    let accentColor: Color
    let effectiveColorName: String
    let boxWidth: Double
    let minHeight: Double

    private var cleanColorName: String {
        effectiveColorName.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    private var isExplicitNonThemeColor: Bool {
        !cleanColorName.isEmpty && cleanColorName != "theme"
    }

    private var textAlignment: TextAlignment {
        switch shape.textAlign.lowercased() {
        case "center": return .center
        case "right": return .trailing
        default: return .leading
        }
    }

    private var stackAlignment: HorizontalAlignment {
        switch shape.textAlign.lowercased() {
        case "center": return .center
        case "right": return .trailing
        default: return .leading
        }
    }

    private var frameAlignment: Alignment {
        switch shape.textAlign.lowercased() {
        case "center": return .top
        case "right": return .topTrailing
        default: return .topLeading
        }
    }

    private var horizontalPadding: Double {
        switch shape.boxStyle {
        case .transparent: return 4.0
        case .paper: return 10.0
        case .glass, .sticky, .outline: return 11.0
        }
    }

    private var verticalPadding: Double {
        switch shape.boxStyle {
        case .transparent: return 2.0
        case .paper: return 7.0
        case .glass, .sticky, .outline: return 8.0
        }
    }

    private var cornerR: Double {
        max(0.0, min(24.0, shape.cornerRadius))
    }

    private var isLightInkName: Bool {
        switch cleanColorName {
        case "", "theme", "white", "yellow", "amber", "cyan", "pink":
            return true
        case "black", "navy", "blue", "red", "emerald":
            return false
        default:
            let hex = VisualOverlayHtmlBuilder.sanitizeHexColor(cleanColorName, fallback: "")
            guard hex.count == 7 else { return true }
            let digits = String(hex.dropFirst())
            guard let val = UInt64(digits, radix: 16) else { return true }
            let r = Double((val >> 16) & 0xFF) / 255.0
            let g = Double((val >> 8) & 0xFF) / 255.0
            let b = Double(val & 0xFF) / 255.0
            let luminance = 0.299 * r + 0.587 * g + 0.114 * b
            return luminance > 0.65
        }
    }

    private var backgroundFill: Color {
        switch shape.boxStyle {
        case .glass:
            return Color(red: 0.04, green: 0.06, blue: 0.10).opacity(0.90)
        case .paper:
            return Color.white.opacity(0.95)
        case .sticky:
            return Color(red: 0.996, green: 0.953, blue: 0.780).opacity(0.95)
        case .transparent:
            return Color.clear
        case .outline:
            return accentColor.opacity(0.14)
        }
    }

    private var borderColor: Color {
        switch shape.boxStyle {
        case .glass:
            return accentColor.opacity(0.65)
        case .paper:
            return Color(red: 0.79, green: 0.83, blue: 0.88).opacity(0.95)
        case .sticky:
            return Color(red: 0.961, green: 0.620, blue: 0.043).opacity(0.88)
        case .transparent:
            return Color.clear
        case .outline:
            return accentColor.opacity(0.90)
        }
    }

    private var borderWidth: Double {
        switch shape.boxStyle {
        case .glass: return 1.1
        case .paper: return 1.0
        case .sticky: return 1.2
        case .transparent: return 0.0
        case .outline: return 1.5
        }
    }

    private var titleColor: Color {
        switch shape.boxStyle {
        case .glass:
            return accentColor
        case .paper:
            return (isExplicitNonThemeColor && !isLightInkName)
                ? accentColor
                : Color(red: 0.06, green: 0.09, blue: 0.16)
        case .sticky:
            return Color(red: 0.573, green: 0.251, blue: 0.055)
        case .transparent:
            return accentColor
        case .outline:
            return accentColor
        }
    }

    private var bodyColor: Color {
        switch shape.boxStyle {
        case .glass:
            return Color.white.opacity(0.95)
        case .paper:
            return (isExplicitNonThemeColor && !isLightInkName)
                ? accentColor
                : Color(red: 0.06, green: 0.09, blue: 0.16)
        case .sticky:
            return Color(red: 0.12, green: 0.16, blue: 0.22)
        case .transparent:
            return accentColor
        case .outline:
            return (isExplicitNonThemeColor && !isLightInkName)
                ? accentColor
                : Color.white.opacity(0.95)
        }
    }

    private var bodyWeight: Font.Weight {
        switch shape.boxStyle {
        case .transparent: return .semibold
        case .glass, .paper, .sticky, .outline: return .medium
        }
    }

    private var shadowColor: Color {
        switch shape.boxStyle {
        case .glass:
            return Color.black.opacity(0.45)
        case .paper:
            return Color.black.opacity(0.22)
        case .sticky:
            return Color.black.opacity(0.28)
        case .transparent:
            let darkInk = isExplicitNonThemeColor && !isLightInkName
            return darkInk ? Color.clear : Color.black.opacity(0.75)
        case .outline:
            return Color.black.opacity(0.26)
        }
    }

    private var shadowRadius: Double {
        switch shape.boxStyle {
        case .glass: return 8.0
        case .paper: return 4.0
        case .sticky: return 6.0
        case .transparent:
            let darkInk = isExplicitNonThemeColor && !isLightInkName
            return darkInk ? 0.0 : 3.0
        case .outline: return 4.0
        }
    }

    private var shadowY: Double {
        switch shape.boxStyle {
        case .glass, .sticky: return 2.0
        case .paper, .outline: return 1.0
        case .transparent:
            let darkInk = isExplicitNonThemeColor && !isLightInkName
            return darkInk ? 0.0 : 1.0
        }
    }

    var body: some View {
        let innerWidth = max(40.0, boxWidth - horizontalPadding * 2.0)
        let innerMinHeight: CGFloat? = minHeight > 0.0
            ? CGFloat(max(0.0, minHeight - verticalPadding * 2.0))
            : nil
        let titleFontSize = max(10.0, shape.textSize - 1.5)

        VStack(alignment: stackAlignment, spacing: 4) {
            if !shape.title.isEmpty {
                Text(shape.title)
                    .font(.system(size: CGFloat(titleFontSize), weight: .bold))
                    .foregroundStyle(titleColor)
                    .multilineTextAlignment(textAlignment)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if !displayText.isEmpty {
                Text(displayText)
                    .font(.system(size: CGFloat(shape.textSize), weight: bodyWeight))
                    .foregroundStyle(bodyColor)
                    .multilineTextAlignment(textAlignment)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .frame(width: CGFloat(innerWidth), alignment: frameAlignment)
        .frame(minHeight: innerMinHeight, alignment: frameAlignment)
        .padding(.horizontal, CGFloat(horizontalPadding))
        .padding(.vertical, CGFloat(verticalPadding))
        .background(backgroundFill, in: RoundedRectangle(cornerRadius: CGFloat(cornerR)))
        .overlay(
            RoundedRectangle(cornerRadius: CGFloat(cornerR))
                .stroke(borderColor, lineWidth: CGFloat(borderWidth))
        )
        .shadow(color: shadowColor, radius: CGFloat(shadowRadius), x: 0, y: CGFloat(shadowY))
    }
}

// MARK: - Floating Interactive Projection Card (`mode == .card`)

private struct ProjectionCardView: View {
    let item: VisualOverlayItem
    let theme: HudTheme
    let maxCustomHeight: CGFloat
    let onDismiss: () -> Void

    private var accent: Color {
        VisualAccentPalette.resolve(name: item.accentColor, theme: theme)
    }

    private var accentHex: String {
        VisualAccentPalette.resolveHex(name: item.accentColor, theme: theme)
    }

    private var modelBadge: String {
        VisualModelBadge.shortLabel(for: item.modelUsed)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(alignment: .top, spacing: 10) {
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 6) {
                        Circle()
                            .fill(accent)
                            .frame(width: 7, height: 7)
                            .shadow(color: accent.opacity(0.85), radius: 4)

                        Text("PROJECTION")
                            .font(.system(size: 10, weight: .bold, design: .monospaced))
                            .tracking(1.6)
                            .foregroundStyle(accent)

                        if !modelBadge.isEmpty {
                            ModelBadgePill(label: modelBadge, accent: accent)
                        }
                    }

                    if !item.title.isEmpty {
                        Text(item.title)
                            .font(.headline.weight(.semibold))
                            .foregroundStyle(.white)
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
                .accessibilityLabel("Dismiss projection card")
            }

            if !item.html.isEmpty {
                let wrappedHtml = VisualOverlayHtmlBuilder.wrapCustomHtml(
                    rawHtml: item.html,
                    accentHex: accentHex
                )
                let resolvedHeight = min(maxCustomHeight, max(160.0, CGFloat(item.cardHeight)))
                SandboxedCustomWebView(htmlContent: wrappedHtml, isInteractive: true)
                    .frame(height: resolvedHeight)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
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
}

// MARK: - Live Screen Marker Canvas (`kind == .draw`, marker | highlighter | pen | neon)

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
            if canvasSize.width > 1.0 && canvasSize.height > 1.0 {
                ForEach(indexed) { (row: IndexedDrawShape) in
                    let delaySec: Double = row.shape.delayMs > 0
                        ? (Double(row.shape.delayMs) / 1000.0)
                        : min(1.2, Double(row.index) * 0.09)
                    let linearT = max(0.0, min(1.0, (ageSec - delaySec) / 0.50))
                    let inv = 1.0 - linearT
                    let reveal = 1.0 - (inv * inv * inv)
                    let shapeColor = VisualAccentPalette.resolveShapeColor(
                        shapeColor: row.shape.color,
                        fallback: defaultAccent,
                        theme: theme
                    )
                    if reveal > 0.001 {
                        drawSingleShape(shape: row.shape, color: shapeColor, reveal: reveal)
                    }
                }
            }
        }
        .frame(width: canvasSize.width, height: canvasSize.height, alignment: .topLeading)
    }

    @ViewBuilder
    private func styledStroke<S: Shape>(_ pathShape: S, shape: DrawShape, color: Color, reveal: Double) -> some View {
        let dashPattern: [CGFloat] = shape.dashed ? [9.0, 6.0] : []
        let trimEnd = CGFloat(reveal)

        switch shape.brush {
        case .marker:
            let width = max(4.0, shape.strokeWidth)
            let style = StrokeStyle(lineWidth: CGFloat(width), lineCap: .round, lineJoin: .round, dash: dashPattern)
            pathShape
                .trim(from: 0.0, to: trimEnd)
                .stroke(color.opacity(0.90), style: style)
                .shadow(color: Color.black.opacity(0.32), radius: 2.0, x: 0, y: 1)

        case .highlighter:
            let baseW = shape.strokeWidth >= 12.0 ? shape.strokeWidth : (shape.strokeWidth * 2.4)
            let width = min(36.0, max(14.0, baseW))
            let style = StrokeStyle(lineWidth: CGFloat(width), lineCap: .butt, lineJoin: .round, dash: dashPattern)
            pathShape
                .trim(from: 0.0, to: trimEnd)
                .stroke(color.opacity(0.42), style: style)

        case .pen:
            let width = max(1.5, min(4.5, shape.strokeWidth))
            let style = StrokeStyle(lineWidth: CGFloat(width), lineCap: .round, lineJoin: .round, dash: dashPattern)
            pathShape
                .trim(from: 0.0, to: trimEnd)
                .stroke(color.opacity(0.98), style: style)
                .shadow(color: Color.black.opacity(0.42), radius: 1.0, x: 0, y: 0.5)

        case .neon:
            let width = max(2.2, shape.strokeWidth)
            let haloStyle = StrokeStyle(lineWidth: CGFloat(width * 2.4), lineCap: .round, lineJoin: .round, dash: dashPattern)
            let coreStyle = StrokeStyle(lineWidth: CGFloat(width), lineCap: .round, lineJoin: .round, dash: dashPattern)
            let hotStyle = StrokeStyle(lineWidth: CGFloat(max(1.0, width * 0.35)), lineCap: .round, lineJoin: .round, dash: dashPattern)
            ZStack(alignment: .topLeading) {
                pathShape
                    .trim(from: 0.0, to: trimEnd)
                    .stroke(color.opacity(0.28), style: haloStyle)
                    .blur(radius: 3.5)
                pathShape
                    .trim(from: 0.0, to: trimEnd)
                    .stroke(color, style: coreStyle)
                    .shadow(color: color.opacity(0.85), radius: 8.0)
                pathShape
                    .trim(from: 0.0, to: trimEnd)
                    .stroke(Color.white.opacity(0.55), style: hotStyle)
            }
        }
    }

    private func fillAlpha(for brush: DrawBrush) -> Double {
        switch brush {
        case .highlighter: return 0.22
        case .marker: return 0.14
        case .pen: return 0.10
        case .neon: return 0.15
        }
    }

    @ViewBuilder
    private func styledArrowHead(_ headShape: DrawArrowHeadPath, brush: DrawBrush, color: Color, headOpacity: Double) -> some View {
        switch brush {
        case .highlighter:
            headShape
                .fill(color.opacity(0.46))
                .opacity(headOpacity)
        case .marker:
            headShape
                .fill(color.opacity(0.92))
                .shadow(color: Color.black.opacity(0.32), radius: 2.0, x: 0, y: 1)
                .opacity(headOpacity)
        case .pen:
            headShape
                .fill(color.opacity(0.98))
                .shadow(color: Color.black.opacity(0.40), radius: 1.0, x: 0, y: 0.5)
                .opacity(headOpacity)
        case .neon:
            headShape
                .fill(color)
                .shadow(color: color.opacity(0.85), radius: 7.0)
                .opacity(headOpacity)
        }
    }

    @ViewBuilder
    private func drawSingleShape(shape: DrawShape, color: Color, reveal: Double) -> some View {
        let w = Double(canvasSize.width)
        let h = Double(canvasSize.height)
        let fAlpha = fillAlpha(for: shape.brush)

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
                            .fill(color.opacity(fAlpha * reveal))
                    }
                    styledStroke(freehandShape, shape: shape, color: color, reveal: reveal)

                    if !shape.label.isEmpty {
                        let lx = max(68.0, min(w - 68.0, (shape.x1 + shape.x2) * 0.5 * w))
                        let lyRaw = shape.y1 * h - 18.0
                        let ly = lyRaw < 24.0 ? min(h - 24.0, shape.y2 * h + 18.0) : lyRaw
                        AnnotationBadgePill(title: shape.label, accent: color)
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
                styledStroke(lineShape, shape: shape, color: color, reveal: reveal)

                if !shape.label.isEmpty {
                    let mx = max(68.0, min(w - 68.0, (shape.x1 + shape.x2) * 0.5 * w))
                    let my = max(24.0, min(h - 24.0, (shape.y1 + shape.y2) * 0.5 * h - 16.0))
                    AnnotationBadgePill(title: shape.label, accent: color)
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

            let shaftShape = DrawArrowShaftPath(
                x1: x1d,
                y1: y1d,
                cx: cx,
                cy: cy,
                x2: x2d,
                y2: y2d
            )
            let headShape = DrawArrowHeadPath(
                fromX: x1d,
                fromY: y1d,
                controlX: cx,
                controlY: cy,
                toX: x2d,
                toY: y2d,
                strokeWidth: shape.strokeWidth
            )

            ZStack(alignment: .topLeading) {
                styledStroke(shaftShape, shape: shape, color: color, reveal: reveal)
                styledArrowHead(headShape, brush: shape.brush, color: color, headOpacity: headOpacity)

                if !shape.label.isEmpty {
                    let qx = 0.25 * x1d + 0.5 * cx + 0.25 * x2d
                    let qy = 0.25 * y1d + 0.5 * cy + 0.25 * y2d - 16.0
                    let lx = max(68.0, min(w - 68.0, qx))
                    let ly = max(24.0, min(h - 24.0, qy))
                    AnnotationBadgePill(title: shape.label, accent: color)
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
            let rectShape = DrawRectPath(
                x: rx1,
                y: ry1,
                width: rw,
                height: rh,
                cornerRadius: shape.cornerRadius
            )

            ZStack(alignment: .topLeading) {
                if shape.fill {
                    rectShape
                        .fill(color.opacity(fAlpha * reveal))
                }
                styledStroke(rectShape, shape: shape, color: color, reveal: reveal)

                if !shape.label.isEmpty {
                    let lx = max(72.0, min(w - 72.0, rcx))
                    let ly = ry1 < 38.0 ? min(h - 22.0, ry2 + 20.0) : max(22.0, ry1 - 20.0)
                    AnnotationBadgePill(title: shape.label, accent: color)
                        .position(x: CGFloat(lx), y: CGFloat(ly))
                        .opacity(reveal)
                }
            }

        case "circle":
            let cx = shape.x1 * w
            let cy = shape.y1 * h
            let ew = max(18.0, shape.rx * 2.0 * w)
            let eh = max(18.0, shape.ry * 2.0 * h)
            let ellipseShape = DrawEllipsePath(cx: cx, cy: cy, width: ew, height: eh)

            ZStack(alignment: .topLeading) {
                if shape.fill {
                    ellipseShape
                        .fill(color.opacity(fAlpha * reveal))
                }
                styledStroke(ellipseShape, shape: shape, color: color, reveal: reveal)

                if !shape.label.isEmpty {
                    let topEdge = cy - eh * 0.5
                    let botEdge = cy + eh * 0.5
                    let lx = max(72.0, min(w - 72.0, cx))
                    let ly = topEdge < 38.0 ? min(h - 22.0, botEdge + 20.0) : max(22.0, topEdge - 20.0)
                    AnnotationBadgePill(title: shape.label, accent: color)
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
                        .shadow(color: Color.black.opacity(0.45), radius: 6.0)
                        .position(x: CGFloat(tx), y: CGFloat(ty))
                        .opacity(reveal)
                } else {
                    Text(displayText)
                        .font(.system(size: fontSize, weight: .bold))
                        .foregroundStyle(color)
                        .multilineTextAlignment(.center)
                        .shadow(color: Color.black.opacity(0.85), radius: 4.0, x: 0, y: 1)
                        .position(x: CGFloat(tx), y: CGFloat(ty))
                        .opacity(reveal)
                }
            }

        case "textbox":
            let displayText = shape.text.isEmpty ? shape.label : shape.text
            if !displayText.isEmpty || !shape.title.isEmpty {
                let padMargin = 8.0
                let rawWFrac = max(0.18, shape.x2 - shape.x1)
                let maxAvailW = max(64.0, w - padMargin * 2.0)
                let boxWidth = min(maxAvailW, max(96.0, rawWFrac * w))
                let minBoxHeight: Double = shape.y2 > shape.y1 ? max(0.0, (shape.y2 - shape.y1) * h) : 0.0
                let maxX = max(padMargin, w - boxWidth - padMargin)
                let clampedX = max(padMargin, min(maxX, shape.x1 * w))
                let estMinBottomPad = max(44.0, min(minBoxHeight, h * 0.5))
                let maxY = max(padMargin, h - estMinBottomPad - padMargin)
                let clampedY = max(padMargin, min(maxY, shape.y1 * h))
                let effectiveColorName = shape.color.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                    ? item.accentColor
                    : shape.color
                DrawTextBoxView(
                    shape: shape,
                    displayText: displayText,
                    accentColor: color,
                    effectiveColorName: effectiveColorName,
                    boxWidth: boxWidth,
                    minHeight: minBoxHeight
                )
                .offset(x: CGFloat(clampedX), y: CGFloat(clampedY))
                .opacity(reveal)
            }

        case "svg_path":
            let commands = VisualOverlayParser.parseSvgPathCommands(shape.svgPath)
            if !commands.isEmpty {
                let svgShape = DrawSvgPathShape(commands: commands, canvasSize: canvasSize)
                let bounds = DrawSvgPathShape.approximateBounds(commands: commands, canvasSize: canvasSize)
                ZStack(alignment: .topLeading) {
                    if shape.fill {
                        svgShape
                            .fill(color.opacity(fAlpha * reveal))
                    }
                    styledStroke(svgShape, shape: shape, color: color, reveal: reveal)

                    if !shape.label.isEmpty {
                        let lx = max(72.0, min(w - 72.0, Double(bounds.midX)))
                        let ly = Double(bounds.minY) < 38.0
                            ? min(h - 22.0, Double(bounds.maxY) + 20.0)
                            : max(22.0, Double(bounds.minY) - 20.0)
                        AnnotationBadgePill(title: shape.label, accent: color)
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

// MARK: - Pure-Double Vector Path Primitives

private struct DrawRectPath: Shape {
    let x: Double
    let y: Double
    let width: Double
    let height: Double
    let cornerRadius: Double

    func path(in _: CGRect) -> Path {
        let clampedR = max(0.0, min(cornerRadius, min(width, height) * 0.5))
        let rect = CGRect(
            x: CGFloat(x),
            y: CGFloat(y),
            width: CGFloat(width),
            height: CGFloat(height)
        )
        return Path(roundedRect: rect, cornerRadius: CGFloat(clampedR))
    }
}

private struct DrawEllipsePath: Shape {
    let cx: Double
    let cy: Double
    let width: Double
    let height: Double

    func path(in _: CGRect) -> Path {
        let rect = CGRect(
            x: CGFloat(cx - width * 0.5),
            y: CGFloat(cy - height * 0.5),
            width: CGFloat(width),
            height: CGFloat(height)
        )
        return Path(ellipseIn: rect)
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
        let headLen = max(11.0, min(26.0, strokeWidth * 3.4))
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
