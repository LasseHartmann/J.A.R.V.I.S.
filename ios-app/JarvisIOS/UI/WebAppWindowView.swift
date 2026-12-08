import SwiftUI
import UIKit
import WebKit

/// 100% sandboxed offline `WKWebView` wrapper powering J.A.R.V.I.S. floating interactive web mini-apps.
/// Blocks all external navigation (`decisionHandler(.cancel)` for any non-`about:blank` / non-`jarvis.local` URL),
/// enables inline JS & Web Audio API playback, uses a transparent dark background, and reloads cleanly whenever `revision` changes.
private struct SandboxedWebAppContainerView: UIViewRepresentable {
    let windowId: String
    let revision: Int
    let htmlContent: String
    let store: WebAppWindowStore

    private static let localBaseURL = URL(string: "https://jarvis.local/")

    func makeCoordinator() -> Coordinator {
        Coordinator()
    }

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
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
        webView.scrollView.showsVerticalScrollIndicator = true
        webView.scrollView.bounces = true
        webView.scrollView.contentInsetAdjustmentBehavior = .never
        webView.navigationDelegate = context.coordinator
        webView.uiDelegate = context.coordinator

        context.coordinator.lastLoadedWindowId = windowId
        context.coordinator.lastLoadedRevision = revision
        attachScriptEvaluator(for: webView)
        webView.loadHTMLString(htmlContent, baseURL: Self.localBaseURL)
        return webView
    }

    func updateUIView(_ webView: WKWebView, context: Context) {
        attachScriptEvaluator(for: webView)
        if context.coordinator.lastLoadedWindowId != windowId
            || context.coordinator.lastLoadedRevision != revision {
            context.coordinator.lastLoadedWindowId = windowId
            context.coordinator.lastLoadedRevision = revision
            webView.loadHTMLString(htmlContent, baseURL: Self.localBaseURL)
        }
    }

    @MainActor
    private func attachScriptEvaluator(for webView: WKWebView) {
        store.webViewScriptEvaluator = { [weak webView] script in
            await withCheckedContinuation { (cont: CheckedContinuation<String?, Never>) in
                Task { @MainActor [weak webView] in
                    guard let wv = webView else {
                        cont.resume(returning: nil)
                        return
                    }
                    wv.evaluateJavaScript(script) { result, error in
                        if let err = error {
                            cont.resume(returning: "ERROR: \(err.localizedDescription)")
                        } else if let str = result as? String {
                            cont.resume(returning: str)
                        } else if let result = result {
                            cont.resume(returning: "\(result)")
                        } else {
                            cont.resume(returning: nil)
                        }
                    }
                }
            }
        }
    }

    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate {
        var lastLoadedWindowId: String = ""
        var lastLoadedRevision: Int = -1

        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationAction: WKNavigationAction,
            decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
        ) {
            guard navigationAction.navigationType == .other else {
                decisionHandler(.cancel)
                return
            }
            let url = navigationAction.request.url
            let abs = url?.absoluteString.lowercased() ?? ""
            let scheme = url?.scheme?.lowercased() ?? ""
            let host = url?.host?.lowercased() ?? ""

            if abs.isEmpty
                || abs == "about:blank"
                || scheme == "about"
                || host == "jarvis.local" {
                decisionHandler(.allow)
                return
            }
            decisionHandler(.cancel)
        }

        func webView(
            _ webView: WKWebView,
            createWebViewWith configuration: WKWebViewConfiguration,
            for navigationAction: WKNavigationAction,
            windowFeatures: WKWindowFeatures
        ) -> WKWebView? {
            return nil
        }
    }
}

/// Movable, resizable, minimizable floating Stark dark-glass PiP window hosting J.A.R.V.I.S.'s
/// 10 built-in offline interactive mini-apps and custom AI-generated HTML5/CSS3/JS mini-apps.
struct WebAppWindowView: View {
    @ObservedObject var store: WebAppWindowStore
    let theme: HudTheme

    @State private var dragStartBounds: ImageCanvasBounds? = nil
    @State private var resizeStartBounds: ImageCanvasBounds? = nil

    private static let workspaceCoordSpace = "WebAppWindowWorkspaceSpace"

    private var accent: Color { theme.primaryColor }

    private var accentHex: String {
        switch theme {
        case .jarvisAmber: return "#F0B44C"
        case .arcFrost: return "#7DD3FC"
        case .obsidianMono: return "#F4F4F5"
        }
    }

    var body: some View {
        GeometryReader { geo in
            ZStack(alignment: .topLeading) {
                if let session = store.session {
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

    // MARK: - Expanded Movable & Resizable Floating Stark Window

    private func expandedWindow(session: WebAppSessionState, workspaceSize: CGSize) -> some View {
        let clamped = WebAppWindowStore.clampBounds(
            session.bounds,
            workspaceWidth: Double(workspaceSize.width),
            workspaceHeight: Double(workspaceSize.height)
        )
        let winWidth = CGFloat(clamped.width)
        let winHeight = CGFloat(clamped.height)
        let offsetX = CGFloat(clamped.x)
        let offsetY = CGFloat(clamped.y)

        return ZStack(alignment: .bottomTrailing) {
            VStack(spacing: 0) {
                headerBar(session: session)

                Divider()
                    .background(Color.white.opacity(0.08))

                ZStack(alignment: .bottom) {
                    SandboxedWebAppContainerView(
                        windowId: session.windowId,
                        revision: session.revision,
                        htmlContent: session.wrappedHtml,
                        store: store
                    )
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(Color(red: 0.032, green: 0.042, blue: 0.068).opacity(0.92))

                    if !store.statusToast.isEmpty {
                        Text(store.statusToast)
                            .font(.system(size: 10, weight: .semibold, design: .rounded))
                            .foregroundStyle(.white.opacity(0.94))
                            .lineLimit(1)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 4)
                            .background(Color.black.opacity(0.80), in: Capsule())
                            .overlay(Capsule().stroke(accent.opacity(0.45), lineWidth: 0.8))
                            .padding(.bottom, 10)
                            .allowsHitTesting(false)
                            .transition(.opacity)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .frame(width: winWidth, height: winHeight)
            .background(
                Color(red: 0.045, green: 0.055, blue: 0.085).opacity(0.96),
                in: RoundedRectangle(cornerRadius: 16)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 16)
                    .stroke(accent.opacity(0.48), lineWidth: 1.0)
            )
            .clipShape(RoundedRectangle(cornerRadius: 16))
            .shadow(color: Color.black.opacity(0.60), radius: 18, x: 0, y: 8)
            .shadow(color: accent.opacity(0.14), radius: 10, x: 0, y: 2)

            // Dedicated tactile bottom-right corner resize grip
            cornerResizeGrip(session: session)
        }
        .offset(x: offsetX, y: offsetY)
    }

    // MARK: - Compact Stark Header (Draggable Title Bar + Preset Switcher + Undo + Reload + Minimize + Close)

    private func headerBar(session: WebAppSessionState) -> some View {
        let iconName = symbolName(for: session.presetKey)

        return HStack(spacing: 6) {
            // Preset Switcher Menu (all 10 built-in presets)
            Menu {
                ForEach(WebAppPresets.catalog) { item in
                    Button {
                        _ = store.switchPreset(item.key, accentHex: accentHex)
                    } label: {
                        if session.presetKey == item.key {
                            Label("\(item.title) (Active)", systemImage: "checkmark")
                        } else {
                            Label(item.title, systemImage: item.symbolName)
                        }
                    }
                }
            } label: {
                HStack(spacing: 5) {
                    Image(systemName: iconName)
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(accent)

                    Text(session.title)
                        .font(.system(size: 12, weight: .semibold, design: .rounded))
                        .foregroundStyle(.white.opacity(0.95))
                        .lineLimit(1)

                    Image(systemName: "chevron.down")
                        .font(.system(size: 8, weight: .bold))
                        .foregroundStyle(accent.opacity(0.80))
                }
                .padding(.horizontal, 7)
                .padding(.vertical, 4)
                .background(Color.white.opacity(0.06), in: Capsule())
            }
            .accessibilityLabel("Switch web app preset")

            Spacer(minLength: 4)

            if session.canUndo {
                Button {
                    _ = store.undo()
                } label: {
                    headerIconChip(systemName: "arrow.uturn.backward")
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Undo web app update")
            }

            Button {
                store.reload()
            } label: {
                headerIconChip(systemName: "arrow.clockwise")
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Reload web app")

            Button {
                store.toggleMinimized()
            } label: {
                headerIconChip(systemName: "minus")
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Minimize web app window")

            Button {
                store.close()
            } label: {
                headerIconChip(systemName: "xmark", bright: true)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Close web app window")
        }
        .padding(.horizontal, 9)
        .padding(.vertical, 7)
        .background(Color.white.opacity(0.04))
        .contentShape(Rectangle())
        .gesture(moveWindowGesture(session: session))
    }

    private func headerIconChip(systemName: String, bright: Bool = false) -> some View {
        Image(systemName: systemName)
            .font(.system(size: 10, weight: .bold))
            .foregroundStyle(.white.opacity(bright ? 0.88 : 0.78))
            .frame(width: 24, height: 24)
            .background(Color.white.opacity(bright ? 0.11 : 0.08), in: Circle())
    }

    // MARK: - Tactile Bottom-Right Corner Resize Grip

    private func cornerResizeGrip(session: WebAppSessionState) -> some View {
        ZStack(alignment: .bottomTrailing) {
            Color.clear
            Path { path in
                path.move(to: CGPoint(x: 16, y: 24))
                path.addLine(to: CGPoint(x: 24, y: 16))
                path.move(to: CGPoint(x: 20, y: 24))
                path.addLine(to: CGPoint(x: 24, y: 20))
            }
            .stroke(accent.opacity(0.88), style: StrokeStyle(lineWidth: 1.8, lineCap: .round))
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
        .accessibilityLabel("Resize floating web app window")
    }

    // MARK: - Minimized Draggable Compact Pill

    private func minimizedPill(session: WebAppSessionState, workspaceSize: CGSize) -> some View {
        let pillW: Double = 176.0
        let pillH: Double = 44.0
        let safeX = ImageCanvasEngine.clampDouble(
            session.bounds.x,
            min: 10.0,
            max: max(10.0, Double(workspaceSize.width) - pillW - 10.0)
        )
        let safeY = ImageCanvasEngine.clampDouble(
            session.bounds.y,
            min: 10.0,
            max: max(10.0, Double(workspaceSize.height) - pillH - 10.0)
        )

        return HStack(spacing: 8) {
            Image(systemName: symbolName(for: session.presetKey))
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(.black)
                .frame(width: 28, height: 28)
                .background(accent, in: Circle())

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
            .accessibilityLabel("Close minimized web app window")
        }
        .padding(.horizontal, 8)
        .frame(width: CGFloat(pillW), height: CGFloat(pillH))
        .background(Color(red: 0.05, green: 0.06, blue: 0.09).opacity(0.95), in: Capsule())
        .overlay(Capsule().stroke(accent.opacity(0.58), lineWidth: 1.0))
        .shadow(color: Color.black.opacity(0.55), radius: 12, x: 0, y: 5)
        .onTapGesture {
            store.setMinimized(false)
        }
        .gesture(moveWindowGesture(session: session))
        .offset(x: CGFloat(safeX), y: CGFloat(safeY))
    }

    // MARK: - Move Gesture & Icon Helpers

    private func moveWindowGesture(session: WebAppSessionState) -> some Gesture {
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

    private func symbolName(for presetKey: String?) -> String {
        if let key = presetKey, let info = WebAppPresets.presetInfo(for: key) {
            return info.symbolName
        }
        return "sparkles.rectangle.stack.fill"
    }
}
