import CoreGraphics
import Foundation

/// Active floating interactive web mini-app window snapshot published by `WebAppWindowStore` to `WebAppWindowView`.
struct WebAppSessionState: Equatable, Sendable {
    let windowId: String
    var title: String
    var presetKey: String?
    var rawHtml: String
    var wrappedHtml: String
    var revision: Int
    var bounds: ImageCanvasBounds
    var isMinimized: Bool
    var canUndo: Bool
    var undoCount: Int
    var accentHex: String
    var configJson: String?
    var lastSummary: String
}

/// Undo history snapshot for a floating interactive web app window (up to 10 revisions).
private struct WebAppUndoEntry {
    let title: String
    let presetKey: String?
    let rawHtml: String
    let wrappedHtml: String
    let accentHex: String
    let configJson: String?
}

/// MainActor observable state store managing the active movable & resizable floating interactive web app window,
/// 10 built-in offline presets, custom AI-generated HTML5/CSS3/JS mini-apps, and a 10-step HTML undo history.
@MainActor
final class WebAppWindowStore: ObservableObject {
    static let minWidth: Double = 240.0
    static let minHeight: Double = 240.0
    static let maxUndoSteps: Int = 10

    @Published var session: WebAppSessionState? = nil
    @Published var statusToast: String = ""

    /// Async JavaScript evaluator attached by `SandboxedWebAppContainerView` when the `WKWebView` is mounted.
    var webViewScriptEvaluator: ((String) async -> String?)? = nil

    private(set) var workspaceSize: CGSize = CGSize(width: 430.0, height: 860.0)
    private var undoStack: [WebAppUndoEntry] = []
    private var toastTask: Task<Void, Never>? = nil

    init() {}

    // MARK: - Bounds Clamping & Workspace Geometry

    static func clampBounds(
        _ bounds: ImageCanvasBounds,
        workspaceWidth: Double,
        workspaceHeight: Double,
        margin: Double = 8.0
    ) -> ImageCanvasBounds {
        let safeWsW = max(256.0, workspaceWidth)
        let safeWsH = max(256.0, workspaceHeight)
        let safeMargin = max(0.0, min(margin, min(safeWsW, safeWsH) * 0.12))

        let maxW = max(200.0, safeWsW - safeMargin * 2.0)
        let maxH = max(200.0, safeWsH - safeMargin * 2.0)
        let effMinW = min(Self.minWidth, maxW)
        let effMinH = min(Self.minHeight, maxH)

        let clampedW = max(effMinW, min(maxW, bounds.width))
        let clampedH = max(effMinH, min(maxH, bounds.height))

        let maxX = max(safeMargin, safeWsW - safeMargin - clampedW)
        let maxY = max(safeMargin, safeWsH - safeMargin - clampedH)
        let clampedX = max(safeMargin, min(maxX, bounds.x))
        let clampedY = max(safeMargin, min(maxY, bounds.y))
        return ImageCanvasBounds(x: clampedX, y: clampedY, width: clampedW, height: clampedH)
    }

    func updateWorkspaceSize(_ size: CGSize) {
        guard size.width >= 120.0, size.height >= 120.0 else { return }
        let changed = abs(workspaceSize.width - size.width) > 1.0 || abs(workspaceSize.height - size.height) > 1.0
        guard changed else { return }
        workspaceSize = size
        if var current = session {
            current.bounds = Self.clampBounds(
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
            try? await Task.sleep(nanoseconds: 2_400_000_000)
            guard !Task.isCancelled else { return }
            self?.statusToast = ""
        }
    }

    // MARK: - Open, Update, Undo, Preset Switch & Lifecycle

    @discardableResult
    func openPreset(
        preset rawPreset: String,
        configJson: String? = nil,
        title: String? = nil,
        accentHex: String = "#F0B44C",
        position: String? = nil,
        width: Double? = nil,
        height: Double? = nil,
        windowId: String? = nil
    ) -> WebAppSessionState? {
        guard let info = WebAppPresets.presetInfo(for: rawPreset),
              let rawTemplate = WebAppPresets.rawTemplate(forCanonicalKey: info.key) else {
            return nil
        }
        let cleanTitle = (title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedTitle = cleanTitle.isEmpty ? info.title : cleanTitle
        return openCustomHtml(
            rawTemplate,
            title: resolvedTitle,
            presetKey: info.key,
            configJson: configJson,
            accentHex: accentHex,
            position: position,
            width: width ?? info.defaultWidth,
            height: height ?? info.defaultHeight,
            windowId: windowId
        )
    }

    @discardableResult
    func openCustomHtml(
        _ rawHtml: String,
        title: String = "Interactive App",
        presetKey: String? = nil,
        configJson: String? = nil,
        accentHex: String = "#F0B44C",
        position: String? = nil,
        width: Double? = nil,
        height: Double? = nil,
        windowId: String? = nil
    ) -> WebAppSessionState {
        let sanitizedRaw = WebAppPresets.sanitizeRawHtml(rawHtml)
        let safeAccent = VisualOverlayHtmlBuilder.sanitizeHexColor(accentHex, fallback: "#F0B44C")
        let wrapped = WebAppPresets.wrapDocument(
            rawHtml: sanitizedRaw,
            accentHex: safeAccent,
            configJson: configJson
        )

        let wsW = Double(workspaceSize.width)
        let wsH = Double(workspaceSize.height)
        let defaultW = wsW >= 700.0 ? 360.0 : min(340.0, max(Self.minWidth, wsW * 0.84))
        let defaultH = wsH >= 700.0 ? 460.0 : min(440.0, max(Self.minHeight, wsH * 0.64))
        let rawBounds = ImageCanvasEngine.boundsForPreset(
            position: position ?? "top_right",
            width: width ?? defaultW,
            height: height ?? defaultH,
            workspaceWidth: wsW,
            workspaceHeight: wsH
        )
        let clampedBounds = Self.clampBounds(rawBounds, workspaceWidth: wsW, workspaceHeight: wsH)

        let cleanTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanId = (windowId ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedId = cleanId.isEmpty ? "app_\(UUID().uuidString.prefix(8))" : cleanId
        let finalTitle = cleanTitle.isEmpty ? "Interactive App" : cleanTitle

        undoStack.removeAll()
        let state = WebAppSessionState(
            windowId: resolvedId,
            title: finalTitle,
            presetKey: presetKey,
            rawHtml: sanitizedRaw,
            wrappedHtml: wrapped,
            revision: 1,
            bounds: clampedBounds,
            isMinimized: false,
            canUndo: false,
            undoCount: 0,
            accentHex: safeAccent,
            configJson: configJson,
            lastSummary: presetKey != nil ? "Opened preset '\(presetKey!)'" : "Opened custom web app '\(finalTitle)'"
        )
        session = state
        showStatusToast("Opened \(finalTitle)")
        return state
    }

    @discardableResult
    func updateHtml(
        _ rawHtml: String,
        title: String? = nil,
        presetKey: String? = nil,
        preservePresetKey: Bool = false,
        configJson: String? = nil,
        accentHex: String? = nil,
        summaryOverride: String? = nil
    ) -> Bool {
        guard var current = session else { return false }
        let sanitizedRaw = WebAppPresets.sanitizeRawHtml(rawHtml)
        guard !sanitizedRaw.isEmpty else { return false }

        pushUndoSnapshot(from: current)

        let nextAccent = accentHex.map { VisualOverlayHtmlBuilder.sanitizeHexColor($0, fallback: current.accentHex) } ?? current.accentHex
        let nextConfig = configJson ?? current.configJson
        let wrapped = WebAppPresets.wrapDocument(
            rawHtml: sanitizedRaw,
            accentHex: nextAccent,
            configJson: nextConfig
        )
        let cleanTitle = (title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanTitle.isEmpty {
            current.title = cleanTitle
        }
        if let explicitPreset = presetKey {
            current.presetKey = explicitPreset
        } else if !preservePresetKey {
            current.presetKey = nil
        }
        current.rawHtml = sanitizedRaw
        current.wrappedHtml = wrapped
        current.accentHex = nextAccent
        current.configJson = nextConfig
        current.revision += 1
        current.isMinimized = false
        current.canUndo = !undoStack.isEmpty
        current.undoCount = undoStack.count
        current.lastSummary = summaryOverride ?? "Updated '\(current.title)' (rev \(current.revision))"
        session = current
        showStatusToast(current.lastSummary)
        return true
    }

    @discardableResult
    func undo() -> Bool {
        guard var current = session, let prev = undoStack.popLast() else {
            return false
        }
        current.title = prev.title
        current.presetKey = prev.presetKey
        current.rawHtml = prev.rawHtml
        current.wrappedHtml = prev.wrappedHtml
        current.accentHex = prev.accentHex
        current.configJson = prev.configJson
        current.revision += 1
        current.canUndo = !undoStack.isEmpty
        current.undoCount = undoStack.count
        current.lastSummary = "Undid change (\(undoStack.count) left)"
        session = current
        showStatusToast("Undone")
        return true
    }

    @discardableResult
    func switchPreset(
        _ rawPreset: String,
        configJson: String? = nil,
        accentHex: String? = nil
    ) -> Bool {
        guard let info = WebAppPresets.presetInfo(for: rawPreset),
              let rawTemplate = WebAppPresets.rawTemplate(forCanonicalKey: info.key) else {
            return false
        }
        if session == nil {
            return openPreset(
                preset: info.key,
                configJson: configJson,
                title: info.title,
                accentHex: accentHex ?? "#F0B44C"
            ) != nil
        }
        return updateHtml(
            rawTemplate,
            title: info.title,
            presetKey: info.key,
            preservePresetKey: false,
            configJson: configJson ?? "{}",
            accentHex: accentHex,
            summaryOverride: "Switched to \(info.title)"
        )
    }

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
        if let explicitX = x { nextBounds.x = explicitX }
        if let explicitY = y { nextBounds.y = explicitY }
        current.bounds = Self.clampBounds(nextBounds, workspaceWidth: wsW, workspaceHeight: wsH)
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
        if let explicitW = width { nextBounds.width = explicitW }
        if let explicitH = height { nextBounds.height = explicitH }
        current.bounds = Self.clampBounds(nextBounds, workspaceWidth: wsW, workspaceHeight: wsH)
        current.isMinimized = false
        session = current
    }

    func setWindowBounds(_ bounds: ImageCanvasBounds) {
        guard var current = session else { return }
        current.bounds = Self.clampBounds(
            bounds,
            workspaceWidth: Double(workspaceSize.width),
            workspaceHeight: Double(workspaceSize.height)
        )
        session = current
    }

    func reload() {
        guard var current = session else { return }
        current.revision += 1
        current.lastSummary = "Reloaded '\(current.title)'"
        session = current
        showStatusToast("Reloaded")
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
        webViewScriptEvaluator = nil
        session = nil
        undoStack.removeAll()
        statusToast = ""
    }

    // MARK: - Synthetic WKWebView Gesture Bridge

    private nonisolated static func normalizeUnitCoord(_ raw: Double) -> Double {
        guard raw.isFinite else { return 0.5 }
        let unit = abs(raw) > 1.0 ? (raw / 1000.0) : raw
        return max(0.0, min(1.0, unit))
    }

    private nonisolated static func jsNumber(_ value: Double) -> String {
        let safe = value.isFinite ? value : 0.0
        return String(format: "%.4f", locale: Locale(identifier: "en_US_POSIX"), safe)
    }

    /// Builds a safe, self-contained synchronous IIFE JavaScript payload that dispatches genuine DOM
    /// `PointerEvent` / `MouseEvent` / `WheelEvent` / `scrollBy` / CSS `transform` zoom+rotate
    /// inside the active floating `WKWebView` mini-app.
    nonisolated static func buildGestureDispatchJavaScript(
        gesture: String,
        xNorm: Double = 0.5,
        yNorm: Double = 0.5,
        endXNorm: Double? = nil,
        endYNorm: Double? = nil,
        direction: String? = nil,
        scale: Double? = nil,
        degrees: Double? = nil,
        durationMs: Int? = nil
    ) -> String {
        let rawGesture = gesture
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")

        let canonicalGesture: String
        switch rawGesture {
        case "tap", "double_tap", "triple_tap", "long_press",
             "drag", "long_press_drag", "swipe", "fling", "scroll",
             "pinch_out", "pinch_in", "rotate", "reset_view":
            canonicalGesture = rawGesture
        default:
            canonicalGesture = "tap"
        }

        let rawDir = (direction ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
        let safeDir: String
        switch rawDir {
        case "up", "down", "left", "right", "in", "out":
            safeDir = rawDir
        default:
            safeDir = "down"
        }

        let nx = normalizeUnitCoord(xNorm)
        let ny = normalizeUnitCoord(yNorm)

        let defaultEndX: Double
        let defaultEndY: Double
        switch safeDir {
        case "up":
            defaultEndX = nx
            defaultEndY = max(0.06, ny - 0.35)
        case "down":
            defaultEndX = nx
            defaultEndY = min(0.94, ny + 0.35)
        case "left":
            defaultEndX = max(0.06, nx - 0.35)
            defaultEndY = ny
        case "right":
            defaultEndX = min(0.94, nx + 0.35)
            defaultEndY = ny
        default:
            defaultEndX = nx
            defaultEndY = min(0.94, ny + 0.35)
        }
        let ex = endXNorm.map(normalizeUnitCoord) ?? defaultEndX
        let ey = endYNorm.map(normalizeUnitCoord) ?? defaultEndY

        let defaultScale: Double
        if canonicalGesture == "pinch_out" {
            defaultScale = 1.35
        } else if canonicalGesture == "pinch_in" {
            defaultScale = 0.74
        } else {
            defaultScale = 1.0
        }
        let resolvedScale: Double
        if let sc = scale, sc.isFinite, sc > 0.0 {
            resolvedScale = max(0.15, min(6.0, sc))
        } else {
            resolvedScale = defaultScale
        }

        let rawDeg = degrees ?? (safeDir == "left" ? -15.0 : 15.0)
        let resolvedDeg = rawDeg.isFinite ? rawDeg.truncatingRemainder(dividingBy: 360.0) : 15.0

        let defaultDur: Int
        switch canonicalGesture {
        case "long_press": defaultDur = 650
        case "fling": defaultDur = 110
        case "swipe": defaultDur = 220
        case "drag", "long_press_drag": defaultDur = 360
        default: defaultDur = 120
        }
        let resolvedDur = max(40, min(3000, durationMs ?? defaultDur))

        let gestureBody: String
        switch canonicalGesture {
        case "tap":
            gestureBody = """
            firePtr(target, 'pointerdown', x, y, 1, 1);
            fireMouse(target, 'mousedown', x, y, 1, 1);
            firePtr(target, 'pointerup', x, y, 1, 0);
            fireMouse(target, 'mouseup', x, y, 1, 0);
            if (typeof target.click === 'function') { target.click(); } else { fireMouse(target, 'click', x, y, 1, 0); }
            return 'Tapped ' + label + ' at (' + x + ',' + y + ').';
            """

        case "double_tap":
            gestureBody = """
            for (var c = 1; c <= 2; c++) {
              firePtr(target, 'pointerdown', x, y, c, 1);
              fireMouse(target, 'mousedown', x, y, c, 1);
              firePtr(target, 'pointerup', x, y, c, 0);
              fireMouse(target, 'mouseup', x, y, c, 0);
              fireMouse(target, 'click', x, y, c, 0);
            }
            fireMouse(target, 'dblclick', x, y, 2, 0);
            return 'Double-tapped ' + label + ' at (' + x + ',' + y + ').';
            """

        case "triple_tap":
            gestureBody = """
            for (var c = 1; c <= 3; c++) {
              firePtr(target, 'pointerdown', x, y, c, 1);
              fireMouse(target, 'mousedown', x, y, c, 1);
              firePtr(target, 'pointerup', x, y, c, 0);
              fireMouse(target, 'mouseup', x, y, c, 0);
              fireMouse(target, 'click', x, y, c, 0);
            }
            fireMouse(target, 'dblclick', x, y, 2, 0);
            return 'Triple-tapped ' + label + ' at (' + x + ',' + y + ').';
            """

        case "long_press":
            gestureBody = """
            firePtr(target, 'pointerdown', x, y, 1, 1);
            fireMouse(target, 'mousedown', x, y, 1, 1);
            setTimeout(function() {
              fireMouse(target, 'contextmenu', x, y, 1, 0);
              firePtr(target, 'pointerup', x, y, 1, 0);
              fireMouse(target, 'mouseup', x, y, 1, 0);
            }, \(resolvedDur));
            return 'Long-pressed ' + label + ' at (' + x + ',' + y + ') for \(resolvedDur)ms.';
            """

        case "drag", "long_press_drag":
            gestureBody = """
            var steps = 8;
            firePtr(target, 'pointerdown', x, y, 1, 1);
            fireMouse(target, 'mousedown', x, y, 1, 1);
            for (var i = 1; i <= steps; i++) {
              var t = i / steps;
              var mx = Math.round(x + (ex - x) * t);
              var my = Math.round(y + (ey - y) * t);
              var moveEl = document.elementFromPoint(mx, my) || target;
              firePtr(moveEl, 'pointermove', mx, my, 0, 1);
              fireMouse(moveEl, 'mousemove', mx, my, 0, 1);
            }
            var endEl = document.elementFromPoint(ex, ey) || target;
            firePtr(endEl, 'pointerup', ex, ey, 1, 0);
            fireMouse(endEl, 'mouseup', ex, ey, 1, 0);
            return 'Dragged from (' + x + ',' + y + ') to (' + ex + ',' + ey + ').';
            """

        case "swipe", "fling":
            let mult = canonicalGesture == "fling" ? "2.2" : "1.0"
            let steps = canonicalGesture == "fling" ? "4" : "6"
            gestureBody = """
            var steps = \(steps);
            firePtr(target, 'pointerdown', x, y, 1, 1);
            fireMouse(target, 'mousedown', x, y, 1, 1);
            for (var i = 1; i <= steps; i++) {
              var t = i / steps;
              var mx = Math.round(x + (ex - x) * t);
              var my = Math.round(y + (ey - y) * t);
              firePtr(target, 'pointermove', mx, my, 0, 1);
              fireMouse(target, 'mousemove', mx, my, 0, 1);
            }
            firePtr(target, 'pointerup', ex, ey, 1, 0);
            fireMouse(target, 'mouseup', ex, ey, 1, 0);
            var sdx = Math.round((x - ex) * \(mult));
            var sdy = Math.round((y - ey) * \(mult));
            scrollNearest(target, sdx, sdy);
            window.scrollBy({ left: sdx, top: sdy, behavior: 'smooth' });
            return 'Performed \(canonicalGesture) from (' + x + ',' + y + ') to (' + ex + ',' + ey + ').';
            """

        case "scroll":
            let mag = max(80.0, min(900.0, 260.0 * resolvedScale))
            let dxStr: String
            let dyStr: String
            switch safeDir {
            case "up":
                dxStr = "0"
                dyStr = jsNumber(-mag)
            case "left":
                dxStr = jsNumber(-mag)
                dyStr = "0"
            case "right":
                dxStr = jsNumber(mag)
                dyStr = "0"
            default:
                dxStr = "0"
                dyStr = jsNumber(mag)
            }
            gestureBody = """
            var sdx = Math.round(\(dxStr));
            var sdy = Math.round(\(dyStr));
            if (typeof WheelEvent === 'function' && target) {
              target.dispatchEvent(new WheelEvent('wheel', {
                bubbles: true, cancelable: true, view: window,
                deltaX: sdx, deltaY: sdy, clientX: x, clientY: y
              }));
            }
            scrollNearest(target, sdx, sdy);
            window.scrollBy({ left: sdx, top: sdy, behavior: 'smooth' });
            return 'Scrolled \(safeDir) (' + sdx + ',' + sdy + ') inside web app.';
            """

        case "pinch_out", "pinch_in":
            let isZoomIn = (canonicalGesture == "pinch_out")
            let multVal: Double
            if isZoomIn {
                multVal = resolvedScale >= 1.0 ? resolvedScale : (1.0 / max(0.2, resolvedScale))
            } else {
                multVal = resolvedScale < 1.0 ? resolvedScale : (1.0 / max(1.05, resolvedScale))
            }
            let wheelDelta = isZoomIn ? "-120" : "120"
            let verb = isZoomIn ? "Pinched out (zoomed in)" : "Pinched in (zoomed out)"
            gestureBody = """
            if (typeof WheelEvent === 'function' && target) {
              target.dispatchEvent(new WheelEvent('wheel', {
                bubbles: true, cancelable: true, view: window,
                ctrlKey: true, deltaY: \(wheelDelta), clientX: x, clientY: y
              }));
            }
            var curS = (typeof window.__jarvisViewScale === 'number') ? window.__jarvisViewScale : 1.0;
            var curR = (typeof window.__jarvisViewRot === 'number') ? window.__jarvisViewRot : 0.0;
            applyViewTransform(curS * \(jsNumber(multVal)), curR);
            return '\(verb) to ' + window.__jarvisViewScale.toFixed(2) + 'x.';
            """

        case "rotate":
            gestureBody = """
            var curS = (typeof window.__jarvisViewScale === 'number') ? window.__jarvisViewScale : 1.0;
            var curR = (typeof window.__jarvisViewRot === 'number') ? window.__jarvisViewRot : 0.0;
            applyViewTransform(curS, curR + \(jsNumber(resolvedDeg)));
            return 'Rotated web app view to ' + window.__jarvisViewRot.toFixed(1) + ' deg.';
            """

        case "reset_view":
            gestureBody = """
            applyViewTransform(1.0, 0.0);
            window.scrollTo({ left: 0, top: 0, behavior: 'smooth' });
            return 'Reset web app view transform and scroll.';
            """

        default:
            gestureBody = "return 'No-op gesture.';"
        }

        return """
        (function() {
          try {
            var vw = Math.max(1, window.innerWidth || document.documentElement.clientWidth || 320);
            var vh = Math.max(1, window.innerHeight || document.documentElement.clientHeight || 480);
            var x = Math.round(vw * \(jsNumber(nx)));
            var y = Math.round(vh * \(jsNumber(ny)));
            var ex = Math.round(vw * \(jsNumber(ex)));
            var ey = Math.round(vh * \(jsNumber(ey)));
            var target = document.elementFromPoint(x, y) || document.body || document.documentElement;
            var label = target ? (target.tagName + (target.id ? '#' + target.id : '')) : 'document';
            function firePtr(el, type, cx, cy, detail, btns) {
              if (!el || typeof PointerEvent !== 'function') return;
              el.dispatchEvent(new PointerEvent(type, {
                bubbles: true, cancelable: true, composed: true, view: window,
                pointerId: 1, pointerType: 'touch', isPrimary: true,
                clientX: cx, clientY: cy, button: 0, buttons: btns, detail: detail || 0
              }));
            }
            function fireMouse(el, type, cx, cy, detail, btns) {
              if (!el || typeof MouseEvent !== 'function') return;
              el.dispatchEvent(new MouseEvent(type, {
                bubbles: true, cancelable: true, composed: true, view: window,
                clientX: cx, clientY: cy, button: 0, buttons: btns, detail: detail || 0
              }));
            }
            function scrollNearest(el, dx, dy) {
              var cur = el;
              while (cur && cur !== document.body && cur !== document.documentElement) {
                if ((dy !== 0 && cur.scrollHeight > cur.clientHeight + 2) || (dx !== 0 && cur.scrollWidth > cur.clientWidth + 2)) {
                  if (typeof cur.scrollBy === 'function') { cur.scrollBy({ left: dx, top: dy, behavior: 'smooth' }); }
                  break;
                }
                cur = cur.parentElement;
              }
            }
            function applyViewTransform(nextScale, nextRot) {
              window.__jarvisViewScale = Math.max(0.5, Math.min(5.0, nextScale));
              var normR = nextRot % 360;
              if (Math.abs(normR) < 0.001) { normR = 0; }
              window.__jarvisViewRot = normR;
              var root = document.body || document.documentElement;
              if (root) {
                root.style.transformOrigin = '50% 50%';
                root.style.transition = 'transform 160ms ease-out';
                if (Math.abs(window.__jarvisViewScale - 1.0) < 0.01 && Math.abs(window.__jarvisViewRot) < 0.5) {
                  root.style.transform = '';
                } else {
                  root.style.transform = 'scale(' + window.__jarvisViewScale.toFixed(3) + ') rotate(' + window.__jarvisViewRot.toFixed(1) + 'deg)';
                }
              }
            }
            \(gestureBody)
          } catch (e) {
            return 'ERROR: ' + (e && e.message ? e.message : String(e));
          }
        })();
        """
    }

    func dispatchSurfaceGesture(
        gesture: String,
        xNorm: Double = 0.5,
        yNorm: Double = 0.5,
        endXNorm: Double? = nil,
        endYNorm: Double? = nil,
        direction: String? = nil,
        scale: Double? = nil,
        degrees: Double? = nil,
        durationMs: Int? = nil
    ) async -> (Bool, String) {
        guard let active = session else {
            return (false, "No floating web app window is currently open.")
        }
        if active.isMinimized {
            setMinimized(false)
        }
        let js = Self.buildGestureDispatchJavaScript(
            gesture: gesture,
            xNorm: xNorm,
            yNorm: yNorm,
            endXNorm: endXNorm,
            endYNorm: endYNorm,
            direction: direction,
            scale: scale,
            degrees: degrees,
            durationMs: durationMs
        )
        guard let evaluator = webViewScriptEvaluator else {
            return (false, "Floating web app '\(active.title)' WebView is not attached yet.")
        }
        if let rawReply = await evaluator(js) {
            let trimmed = rawReply.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.hasPrefix("ERROR:") {
                return (false, trimmed)
            }
            if !trimmed.isEmpty {
                showStatusToast(trimmed)
                return (true, "[\(active.title)] \(trimmed)")
            }
        }
        let fallbackMsg = "Dispatched '\(gesture)' inside floating web app '\(active.title)'."
        showStatusToast(fallbackMsg)
        return (true, fallbackMsg)
    }

    private func pushUndoSnapshot(from state: WebAppSessionState) {
        let entry = WebAppUndoEntry(
            title: state.title,
            presetKey: state.presetKey,
            rawHtml: state.rawHtml,
            wrappedHtml: state.wrappedHtml,
            accentHex: state.accentHex,
            configJson: state.configJson
        )
        undoStack.append(entry)
        while undoStack.count > Self.maxUndoSteps {
            undoStack.removeFirst()
        }
    }
}

// MARK: - Accent Hex Helper

private enum WebAppAccentHelper {
    static func hex(for theme: HudTheme) -> String {
        switch theme {
        case .jarvisAmber: return "#F0B44C"
        case .arcFrost: return "#7DD3FC"
        case .obsidianMono: return "#F4F4F5"
        }
    }
}

// MARK: - AI Tools (`open_web_app_window` & `control_web_app_window`)

/// Opens a movable & resizable floating interactive web mini-app window using either one of 10 instant offline presets,
/// direct self-contained HTML5/CSS3/JS, or a custom AI-generated mini-app via Gemini `ModelRouter`.
struct OpenWebAppWindowTool: JarvisTool {
    private let appStore: WebAppWindowStore

    init(store: WebAppWindowStore) {
        self.appStore = store
    }

    let spec = ToolSpec(
        name: "open_web_app_window",
        description: "Opens a movable & resizable floating interactive web mini-app window inside J.A.R.V.I.S. Pass 'preset' for 10 instant 0ms offline Stark apps ('dice', 'stopwatch', 'timer', 'pomodoro', 'calculator', 'counter', 'coin_flip', 'unit_converter', 'metronome', 'notepad' — accepts natural aliases & optional 'config_json'), OR pass 'prompt' to generate a custom interactive offline HTML5/CSS3/JS mini-app via Gemini, OR pass direct 'html'.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "preset",
                "string",
                "Optional built-in offline mini-app preset key or alias.",
                enumValues: [
                    "dice", "stopwatch", "timer", "pomodoro", "calculator",
                    "counter", "coin_flip", "unit_converter", "metronome", "notepad"
                ]
            ),
            ToolParamSpec("prompt", "string", "Natural-language specification for a custom interactive HTML5/CSS3/JS mini-app generated via Gemini (e.g. 'Build an interactive mortgage calculator with live monthly breakdown')."),
            ToolParamSpec("html", "string", "Optional direct self-contained offline HTML5/CSS3/JS markup."),
            ToolParamSpec("config_json", "string", "Optional JSON configuration object injected into window.__JARVIS_CONFIG__ (e.g. '{\"sides\":20,\"count\":2,\"auto_roll\":true}' or '{\"minutes\":10,\"auto_start\":true}')."),
            ToolParamSpec("title", "string", "Optional title displayed in the floating window header."),
            ToolParamSpec(
                "position",
                "string",
                "Initial anchor position: 'top_right' (default), 'top_left', 'top_center', 'bottom_right', 'bottom_left', 'bottom_center', 'center', 'left', or 'right'."
            ),
            ToolParamSpec("width", "number", "Optional initial window width in points (min 240)."),
            ToolParamSpec("height", "number", "Optional initial window height in points (min 240)."),
            ToolParamSpec("window_id", "string", "Optional explicit window identifier."),
            ToolParamSpec(
                "complexity",
                "string",
                "Optional Gemini model tier override when generating a custom mini-app from 'prompt': 'auto' (default), 'simple', 'complex', or 'frontier'.",
                enumValues: ["auto", "simple", "complex", "frontier"]
            )
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let presetArg = ImageCanvasEngine.firstString(in: args, keys: ["preset", "app", "preset_key"])
        let promptArg = ImageCanvasEngine.firstString(in: args, keys: ["prompt", "description"])
        let htmlArg = ImageCanvasEngine.firstString(in: args, keys: ["html"])
        let configArg = extractConfigJsonString(from: args)
        let titleArg = ImageCanvasEngine.firstString(in: args, keys: ["title"])
        let positionArg = ImageCanvasEngine.firstString(in: args, keys: ["position"])
        let widthArg = ImageCanvasEngine.firstDouble(in: args, keys: ["width"])
        let heightArg = ImageCanvasEngine.firstDouble(in: args, keys: ["height"])
        let windowIdArg = ImageCanvasEngine.firstString(in: args, keys: ["window_id"])
        let rawComplexity = ImageCanvasEngine.firstString(in: args, keys: ["complexity"])
        let complexity = rawComplexity.isEmpty ? "auto" : rawComplexity

        let accentHex = WebAppAccentHelper.hex(for: ctx.settingsProvider().hudTheme)

        // 1. Instant 0ms Built-In Preset path
        if !presetArg.isEmpty {
            if let opened = await appStore.openPreset(
                preset: presetArg,
                configJson: configArg,
                title: titleArg.isEmpty ? nil : titleArg,
                accentHex: accentHex,
                position: positionArg.isEmpty ? nil : positionArg,
                width: widthArg,
                height: heightArg,
                windowId: windowIdArg.isEmpty ? nil : windowIdArg
            ) {
                return .ok(
                    "Opened floating web app '\(opened.title)' (preset=\(opened.presetKey ?? presetArg), window_id=\(opened.windowId), \(Int(opened.bounds.width.rounded()))×\(Int(opened.bounds.height.rounded())))."
                )
            }
            let available = WebAppPresets.allPresetKeys.joined(separator: ", ")
            return .fail("Unknown web app preset '\(presetArg)'. Available presets: \(available).")
        }

        // 2. Direct self-contained HTML path
        if !htmlArg.isEmpty {
            let resolvedTitle = titleArg.isEmpty ? "Interactive App" : titleArg
            let opened = await appStore.openCustomHtml(
                htmlArg,
                title: resolvedTitle,
                presetKey: nil,
                configJson: configArg,
                accentHex: accentHex,
                position: positionArg.isEmpty ? nil : positionArg,
                width: widthArg,
                height: heightArg,
                windowId: windowIdArg.isEmpty ? nil : windowIdArg
            )
            return .ok(
                "Opened custom floating web app '\(opened.title)' (window_id=\(opened.windowId), \(Int(opened.bounds.width.rounded()))×\(Int(opened.bounds.height.rounded())))."
            )
        }

        // 3. Gemini AI Mini-App Generator path
        guard !promptArg.isEmpty else {
            let available = WebAppPresets.allPresetKeys.joined(separator: ", ")
            return .fail("Provide 'preset' (\(available)), 'prompt', or 'html' for open_web_app_window.")
        }

        let apiKey = ctx.keychain.getSecret(.geminiApiKey).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !apiKey.isEmpty else {
            return .fail("Gemini API key is required to generate a custom interactive web app. Add it in Settings -> AI Engine, or use one of the 10 offline presets.")
        }

        let route = ModelRouter.route(
            text: promptArg,
            settings: ctx.settingsProvider(),
            taskKind: .project,
            requestedComplexity: complexity
        )
        let client = GeminiClient(
            provider: .gemini,
            apiKey: apiKey,
            model: route.model,
            thinkingLevel: route.thinkingLevel
        )

        let genPrompt = """
        Build a sleek, tactile, self-contained offline HTML5/CSS3/JS interactive mini-app for:
        "\(promptArg)"

        Requirements:
        1. 100% offline & sandbox-safe: ZERO external scripts, CDNs, fonts, images, fetch calls, iframes, objects, embeds, or external links.
        2. Mobile & iPad responsive Stark dark-glass aesthetic (transparent body background, use CSS vars --accent, --accent-soft, --surface, --border, --text, --muted already injected into :root).
        3. Clean touch targets, crisp tabular numbers, smooth CSS transitions, and optional Web Audio API feedback if helpful.
        4. Read optional initial config from `window.__JARVIS_CONFIG__ || {}`.
        5. Output ONLY raw HTML/CSS/JS markup (no markdown fences, no commentary).
        """
        let genSystem = "You are J.A.R.V.I.S. Interactive Web App Engineer. Output strictly clean, self-contained offline HTML5/CSS3/JS markup with zero prose and zero external URLs."

        do {
            let rawGenerated = try await client.generateDeepResponse(
                prompt: genPrompt,
                imageJpeg: nil,
                systemInstruction: genSystem,
                maxOutputTokens: 8192
            )
            let sanitized = WebAppPresets.sanitizeRawHtml(rawGenerated)
            guard !sanitized.isEmpty else {
                return .fail("AI mini-app generator returned empty HTML for '\(promptArg)'.")
            }
            let derivedTitle: String
            if !titleArg.isEmpty {
                derivedTitle = titleArg
            } else {
                let shortPrompt = promptArg.count <= 32 ? promptArg : (String(promptArg.prefix(29)) + "...")
                derivedTitle = shortPrompt
            }
            let opened = await appStore.openCustomHtml(
                sanitized,
                title: derivedTitle,
                presetKey: nil,
                configJson: configArg,
                accentHex: accentHex,
                position: positionArg.isEmpty ? nil : positionArg,
                width: widthArg ?? 360.0,
                height: heightArg ?? 460.0,
                windowId: windowIdArg.isEmpty ? nil : windowIdArg
            )
            return .ok(
                "Generated & opened custom floating web app '\(opened.title)' via \(route.model) (window_id=\(opened.windowId), \(Int(opened.bounds.width.rounded()))×\(Int(opened.bounds.height.rounded())))."
            )
        } catch {
            return .fail("Custom web app generation failed: \(error.localizedDescription)")
        }
    }

    private func extractConfigJsonString(from args: [String: Any]) -> String? {
        if let rawStr = args["config_json"] as? String {
            let trimmed = rawStr.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty { return trimmed }
        }
        if let rawStr2 = args["config"] as? String {
            let trimmed = rawStr2.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty { return trimmed }
        }
        if let obj = args["config_json"], JSONSerialization.isValidJSONObject(obj),
           let data = try? JSONSerialization.data(withJSONObject: obj),
           let encoded = String(data: data, encoding: .utf8) {
            return encoded
        }
        if let obj = args["config"], JSONSerialization.isValidJSONObject(obj),
           let data = try? JSONSerialization.data(withJSONObject: obj),
           let encoded = String(data: data, encoding: .utf8) {
            return encoded
        }
        return nil
    }
}

/// Controls the active floating interactive web app window: update HTML (direct or AI-guided), undo, move,
/// resize, switch between the 10 presets, reload, list status & presets, or close/close_all.
struct ControlWebAppWindowTool: JarvisTool {
    private let appStore: WebAppWindowStore

    init(store: WebAppWindowStore) {
        self.appStore = store
    }

    let spec = ToolSpec(
        name: "control_web_app_window",
        description: "Controls the active floating interactive web app window: update (AI prompt or raw HTML), undo (10-step history), move (position preset or x/y), resize (size preset or width/height), switch_preset (any of the 10 built-in presets), reload, list (active window + preset catalog), or close/close_all.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "action",
                "string",
                "Control action to perform on the floating web app window.",
                required: true,
                enumValues: ["update", "undo", "move", "resize", "switch_preset", "reload", "list", "close", "close_all"]
            ),
            ToolParamSpec("window_id", "string", "Optional target floating web app window ID."),
            ToolParamSpec("prompt", "string", "Natural-language modification request for action='update' (AI edits the live HTML mini-app)."),
            ToolParamSpec("html", "string", "Direct replacement HTML5/CSS3/JS markup for action='update'."),
            ToolParamSpec(
                "preset",
                "string",
                "Target preset key or alias for action='switch_preset'.",
                enumValues: [
                    "dice", "stopwatch", "timer", "pomodoro", "calculator",
                    "counter", "coin_flip", "unit_converter", "metronome", "notepad"
                ]
            ),
            ToolParamSpec("config_json", "string", "Optional JSON config injected into window.__JARVIS_CONFIG__ for action='switch_preset' or 'update'."),
            ToolParamSpec("position", "string", "Preset position for action='move' ('top_right', 'top_left', 'top_center', 'bottom_right', 'bottom_left', 'bottom_center', 'center', 'left', 'right')."),
            ToolParamSpec("size", "string", "Preset size for action='resize' ('small', 'medium', 'large', 'wide', 'tall')."),
            ToolParamSpec("x", "number", "Explicit X coordinate in workspace points for action='move'."),
            ToolParamSpec("y", "number", "Explicit Y coordinate in workspace points for action='move'."),
            ToolParamSpec("width", "number", "Explicit width in points for action='resize'."),
            ToolParamSpec("height", "number", "Explicit height in points for action='resize'.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = ImageCanvasEngine.firstString(in: args, keys: ["action"])
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
        guard !action.isEmpty else {
            return .fail("Missing required 'action' for control_web_app_window.")
        }

        if action == "list" {
            let presetList = WebAppPresets.allPresetKeys.joined(separator: ", ")
            if let active = await appStore.session {
                let presetNote = active.presetKey.map { "preset=\($0), " } ?? "custom, "
                return .ok(
                    "Active floating web app: '\(active.title)' (window_id=\(active.windowId), \(presetNote)rev=\(active.revision), undo_steps=\(active.undoCount), minimized=\(active.isMinimized), \(Int(active.bounds.width.rounded()))×\(Int(active.bounds.height.rounded())) at x=\(Int(active.bounds.x.rounded())), y=\(Int(active.bounds.y.rounded()))). Built-in presets (10): \(presetList)."
                )
            }
            return .ok("No floating web app window is open. Built-in presets (10): \(presetList).")
        }

        if action == "close" || action == "close_all" {
            let hadOpen = (await appStore.session != nil)
            await appStore.close()
            return hadOpen
                ? .ok("Closed floating web app window.")
                : .ok("No floating web app window was open.")
        }

        if action == "switch_preset" {
            let presetArg = ImageCanvasEngine.firstString(in: args, keys: ["preset", "app", "preset_key"])
            guard !presetArg.isEmpty else {
                return .fail("Provide 'preset' for control_web_app_window(action='switch_preset').")
            }
            let configArg = extractConfigJsonString(from: args)
            let accentHex = WebAppAccentHelper.hex(for: ctx.settingsProvider().hudTheme)
            let ok = await appStore.switchPreset(presetArg, configJson: configArg, accentHex: accentHex)
            guard ok, let updated = await appStore.session else {
                let available = WebAppPresets.allPresetKeys.joined(separator: ", ")
                return .fail("Unknown web app preset '\(presetArg)'. Available presets: \(available).")
            }
            return .ok("Switched floating web app to '\(updated.title)' (preset=\(updated.presetKey ?? presetArg), rev=\(updated.revision)).")
        }

        guard let active = await appStore.session else {
            return .fail("No floating web app window is currently open. Call open_web_app_window first.")
        }

        switch action {
        case "move":
            let pos = ImageCanvasEngine.firstString(in: args, keys: ["position"])
            let xVal = ImageCanvasEngine.firstDouble(in: args, keys: ["x"])
            let yVal = ImageCanvasEngine.firstDouble(in: args, keys: ["y"])
            await appStore.moveWindow(position: pos.isEmpty ? nil : pos, x: xVal, y: yVal)
            let updated = await appStore.session
            let b = updated?.bounds ?? active.bounds
            return .ok("Moved web app window '\(active.windowId)' to x=\(Int(b.x.rounded())), y=\(Int(b.y.rounded())) (\(Int(b.width.rounded()))×\(Int(b.height.rounded()))).")

        case "resize":
            let sizeStr = ImageCanvasEngine.firstString(in: args, keys: ["size"])
            let wVal = ImageCanvasEngine.firstDouble(in: args, keys: ["width"])
            let hVal = ImageCanvasEngine.firstDouble(in: args, keys: ["height"])
            await appStore.resizeWindow(sizePreset: sizeStr.isEmpty ? nil : sizeStr, width: wVal, height: hVal)
            let updated = await appStore.session
            let b = updated?.bounds ?? active.bounds
            return .ok("Resized web app window '\(active.windowId)' to \(Int(b.width.rounded()))×\(Int(b.height.rounded())).")

        case "reload":
            await appStore.reload()
            let updated = await appStore.session
            return .ok("Reloaded floating web app '\(active.title)' (rev=\(updated?.revision ?? active.revision)).")

        case "undo":
            let ok = await appStore.undo()
            guard ok else {
                return .fail("Nothing to undo on floating web app '\(active.windowId)'.")
            }
            let updated = await appStore.session
            return .ok("Undid last update on floating web app '\(updated?.title ?? active.title)' (rev=\(updated?.revision ?? active.revision), undo_steps=\(updated?.undoCount ?? 0)).")

        case "update":
            let htmlArg = ImageCanvasEngine.firstString(in: args, keys: ["html"])
            let promptArg = ImageCanvasEngine.firstString(in: args, keys: ["prompt"])
            let configArg = extractConfigJsonString(from: args)

            if !htmlArg.isEmpty {
                let ok = await appStore.updateHtml(
                    htmlArg,
                    configJson: configArg,
                    summaryOverride: "Updated HTML"
                )
                guard ok else { return .fail("Could not apply HTML update to floating web app.") }
                let updated = await appStore.session
                return .ok("Updated floating web app '\(updated?.title ?? active.title)' (rev=\(updated?.revision ?? active.revision), undo_steps=\(updated?.undoCount ?? 0)).")
            }

            if !promptArg.isEmpty {
                let apiKey = ctx.keychain.getSecret(.geminiApiKey).trimmingCharacters(in: .whitespacesAndNewlines)
                guard !apiKey.isEmpty else {
                    return .fail("Gemini API key is required for AI-guided web app updates. Add it in Settings -> AI Engine.")
                }
                let route = ModelRouter.route(
                    text: promptArg,
                    settings: ctx.settingsProvider(),
                    taskKind: .project
                )
                let client = GeminiClient(
                    provider: .gemini,
                    apiKey: apiKey,
                    model: route.model,
                    thinkingLevel: route.thinkingLevel
                )
                let editPrompt = """
                Modify the following self-contained offline HTML5/CSS3/JS mini-app according to the user's request:
                "\(promptArg)"

                Current HTML:
                \(active.rawHtml)

                Rules:
                - Preserve existing Stark dark-glass styling & working interactive features unless asked to change them.
                - Keep it 100% offline & sandbox-safe (zero external URLs, scripts, CDNs, iframes, embeds).
                - Output ONLY the complete updated HTML/CSS/JS markup with zero prose and zero markdown fences.
                """
                let editSystem = "You are J.A.R.V.I.S. Interactive Web App Engineer. Return strictly the updated self-contained offline HTML5/CSS3/JS markup with no markdown fences."
                do {
                    let rawUpdated = try await client.generateDeepResponse(
                        prompt: editPrompt,
                        imageJpeg: nil,
                        systemInstruction: editSystem,
                        maxOutputTokens: 8192
                    )
                    let ok = await appStore.updateHtml(
                        rawUpdated,
                        configJson: configArg,
                        summaryOverride: "AI updated via \(route.model)"
                    )
                    guard ok else { return .fail("AI update did not produce valid HTML.") }
                    let updated = await appStore.session
                    return .ok("Updated floating web app '\(updated?.title ?? active.title)' via \(route.model) (rev=\(updated?.revision ?? active.revision), undo_steps=\(updated?.undoCount ?? 0)).")
                } catch {
                    return .fail("AI web app update failed: \(error.localizedDescription)")
                }
            }

            if let cfg = configArg, !cfg.isEmpty {
                let ok = await appStore.updateHtml(
                    active.rawHtml,
                    presetKey: active.presetKey,
                    preservePresetKey: true,
                    configJson: cfg,
                    summaryOverride: "Updated app config"
                )
                guard ok else { return .fail("Could not update floating web app configuration.") }
                let updated = await appStore.session
                return .ok("Updated configuration for floating web app '\(updated?.title ?? active.title)' (rev=\(updated?.revision ?? active.revision)).")
            }

            return .fail("Provide 'prompt', 'html', or 'config_json' for control_web_app_window(action='update').")

        default:
            return .fail("Unsupported control_web_app_window action '\(action)'. Use update, undo, move, resize, switch_preset, reload, list, close, or close_all.")
        }
    }

    private func extractConfigJsonString(from args: [String: Any]) -> String? {
        if let rawStr = args["config_json"] as? String {
            let trimmed = rawStr.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty { return trimmed }
        }
        if let rawStr2 = args["config"] as? String {
            let trimmed = rawStr2.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty { return trimmed }
        }
        if let obj = args["config_json"], JSONSerialization.isValidJSONObject(obj),
           let data = try? JSONSerialization.data(withJSONObject: obj),
           let encoded = String(data: data, encoding: .utf8) {
            return encoded
        }
        if let obj = args["config"], JSONSerialization.isValidJSONObject(obj),
           let data = try? JSONSerialization.data(withJSONObject: obj),
           let encoded = String(data: data, encoding: .utf8) {
            return encoded
        }
        return nil
    }
}
