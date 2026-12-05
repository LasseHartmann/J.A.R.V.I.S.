import SwiftUI
import UIKit

/// Resolves Stark holographic accent colors from overlay override or active `HudTheme`.
private enum VisualAccentPalette {
    static func resolve(name: String, theme: HudTheme) -> Color {
        switch name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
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
        default:
            return theme.primaryColor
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

            // Compact top dismiss chip so workspace annotations stay 100% pass-through yet 1-tap dismissible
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
                            Text(primary.title.isEmpty ? primary.preset.badgeLabel : primary.title)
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
                    .accessibilityLabel("Dismiss visual annotation")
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
        let maxCardWidth: CGFloat = isRegularWidth ? 390 : 340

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
                            onDismiss: {
                                store.dismiss(id: item.id)
                            }
                        )
                        .frame(maxWidth: maxCardWidth)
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

    private func dismissAnnotations() {
        for item in annotations {
            store.dismiss(id: item.id)
        }
    }
}

// MARK: - Animated Vector Annotations (highlight, circle, callout)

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

// MARK: - HUD Preset Cards (timeline, bullet_points, steps, stats)

private struct HudPresetCardView: View {
    let item: VisualOverlayItem
    let theme: HudTheme
    let maxBodyHeight: CGFloat
    let onDismiss: () -> Void

    private var accent: Color {
        VisualAccentPalette.resolve(name: item.accentColor, theme: theme)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            cardHeader

            if !item.items.isEmpty {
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
        HStack(alignment: .top, spacing: 10) {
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

                if !item.subtitle.isEmpty && !item.items.isEmpty {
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
