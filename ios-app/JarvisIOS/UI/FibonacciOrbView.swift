import SwiftUI

/// Smooth 60–120 Hz ProMotion 3D Fibonacci Neural Particle Orb matching J.A.R.V.I.S. for Android & Windows.
struct FibonacciOrbView: View {
    let state: JarvisState
    let rms: Float
    let theme: HudTheme
    let size: CGFloat

    @StateObject private var motion = OrbMotionState()

    init(state: JarvisState, rms: Float, theme: HudTheme, size: CGFloat) {
        self.state = state
        self.rms = rms
        self.theme = theme
        self.size = size
    }

    var body: some View {
        let currentState = state
        let currentRms = rms
        let palette = OrbPalette.resolve(state: state, theme: theme)
        let motionState = motion

        TimelineView(.animation) { timeline in
            Canvas { ctx, canvasSize in
                motionState.render(
                    in: &ctx,
                    canvasSize: canvasSize,
                    now: timeline.date,
                    state: currentState,
                    rms: currentRms,
                    palette: palette
                )
            }
        }
        .frame(width: size, height: size)
        .contentShape(Circle())
    }
}

// MARK: - Palette

private struct OrbPalette {
    let primary: Color
    let secondary: Color
    let accent: Color

    static func resolve(state: JarvisState, theme: HudTheme) -> OrbPalette {
        switch state {
        case .error:
            return OrbPalette(
                primary: Color(red: 0.937, green: 0.267, blue: 0.267),
                secondary: Color(red: 0.725, green: 0.110, blue: 0.110),
                accent: Color(red: 0.996, green: 0.886, blue: 0.886)
            )
        case .awaitingAuth:
            return OrbPalette(
                primary: Color(red: 0.961, green: 0.620, blue: 0.043),
                secondary: Color(red: 0.851, green: 0.467, blue: 0.024),
                accent: Color(red: 0.996, green: 0.953, blue: 0.780)
            )
        default:
            return OrbPalette(
                primary: theme.primaryColor,
                secondary: theme.secondaryColor,
                accent: theme.accentColor
            )
        }
    }
}

// MARK: - Static Shared Fibonacci Geometry Cache

/// Precomputed once for the lifetime of the process — never rebuilt on frame renders or view updates.
private struct OrbLatticeGeometry: Sendable {
    static let shared = OrbLatticeGeometry()

    let count: Int
    let baseX: [Double]
    let baseY: [Double]
    let baseZ: [Double]
    let nodePhase: [Double]
    let edgeA: [Int]
    let edgeB: [Int]

    private init() {
        let nodeCount = 96
        let goldenAngle = Double.pi * (3.0 - sqrt(5.0))
        let twoPi = Double.pi * 2.0

        var xs = [Double](repeating: 0.0, count: nodeCount)
        var ys = [Double](repeating: 0.0, count: nodeCount)
        var zs = [Double](repeating: 0.0, count: nodeCount)
        var phases = [Double](repeating: 0.0, count: nodeCount)

        for i in 0..<nodeCount {
            let y = 1.0 - (Double(i) / Double(nodeCount - 1)) * 2.0
            let r = sqrt(max(0.0, 1.0 - y * y))
            let theta = goldenAngle * Double(i)
            xs[i] = cos(theta) * r
            ys[i] = y
            zs[i] = sin(theta) * r
            phases[i] = (Double(i) * 0.67).truncatingRemainder(dividingBy: twoPi)
        }

        let maxDistSq = 0.56 * 0.56
        var aList: [Int] = []
        var bList: [Int] = []
        aList.reserveCapacity(nodeCount * 4)
        bList.reserveCapacity(nodeCount * 4)

        for i in 0..<nodeCount {
            for j in (i + 1)..<nodeCount {
                let dx = xs[i] - xs[j]
                let dy = ys[i] - ys[j]
                let dz = zs[i] - zs[j]
                if dx * dx + dy * dy + dz * dz <= maxDistSq {
                    aList.append(i)
                    bList.append(j)
                }
            }
        }

        self.count = nodeCount
        self.baseX = xs
        self.baseY = ys
        self.baseZ = zs
        self.nodePhase = phases
        self.edgeA = aList
        self.edgeB = bList
    }
}

// MARK: - Monotonic Frame-Delta Motion State & Renderer

/// Reference-type animation state with NO `@Published` properties so per-frame mutation inside
/// `TimelineView(.animation)` causes zero SwiftUI view body invalidations.
private final class OrbMotionState: ObservableObject {
    private static let phaseWrap: Double = Double.pi * 200.0
    private static let edgeBucketCount: Int = 10

    // Core continuous phase & smoothed physics state
    var lastFrameDate: Date?
    var rotY: Double = 0.0
    var rotXPhase: Double = 0.0
    var ripplePhase: Double = 0.0
    var smoothRms: Double = 0.0
    var smoothSpeed: Double = 0.28
    var smoothPulse: Double = 1.0

    // Additional continuous transition accumulators (prevent any snap on state changes)
    private var breathPhase: Double = 0.0
    private var smoothBreathFreq: Double = 1.8
    private var smoothRippleAmp: Double = 0.022
    private var haloPhase: Double = 0.0
    private var thinkingOrbitPhase: Double = 0.0
    private var executingArcPhase: Double = 0.0
    private var listeningHaloAlpha: Double = 0.0
    private var thinkingHaloAlpha: Double = 0.0
    private var executingHaloAlpha: Double = 0.0

    // Reusable per-frame projection & depth-sort buffers (zero heap allocations per frame)
    private var projX: [Double]
    private var projY: [Double]
    private var projZ: [Double]
    private var depthOrder: [Int]

    init() {
        let count = OrbLatticeGeometry.shared.count
        self.projX = [Double](repeating: 0.0, count: count)
        self.projY = [Double](repeating: 0.0, count: count)
        self.projZ = [Double](repeating: 0.0, count: count)
        self.depthOrder = Array(0..<count)
    }

    func render(
        in ctx: inout GraphicsContext,
        canvasSize: CGSize,
        now: Date,
        state: JarvisState,
        rms: Float,
        palette: OrbPalette
    ) {
        let minDim = Double(min(canvasSize.width, canvasSize.height))
        guard minDim > 1.0 else { return }

        advance(to: now, state: state, rms: rms)

        let geo = OrbLatticeGeometry.shared
        let cx = Double(canvasSize.width) * 0.5
        let cy = Double(canvasSize.height) * 0.5
        let scaleFactor = max(0.65, min(1.35, minDim / 220.0))
        let baseRadius = minDim * 0.295 * smoothPulse
        let maxHaloRadius = minDim * 0.46

        // 1. Soft outer atmospheric radial glow reacting smoothly to smoothRms
        let auraRadius = min(minDim * 0.495, baseRadius * (1.54 + smoothRms * 0.22))
        let auraRect = CGRect(
            x: cx - auraRadius,
            y: cy - auraRadius,
            width: auraRadius * 2.0,
            height: auraRadius * 2.0
        )
        ctx.fill(
            Path(ellipseIn: auraRect),
            with: .radialGradient(
                Gradient(stops: [
                    Gradient.Stop(color: palette.accent.opacity(0.22 + smoothRms * 0.16), location: 0.0),
                    Gradient.Stop(color: palette.primary.opacity(0.18 + smoothRms * 0.14), location: 0.38),
                    Gradient.Stop(color: palette.secondary.opacity(0.06 + smoothRms * 0.05), location: 0.72),
                    Gradient.Stop(color: .clear, location: 1.0)
                ]),
                center: CGPoint(x: cx, y: cy),
                startRadius: 0,
                endRadius: CGFloat(auraRadius)
            )
        )

        // 2. Smoothly blended passive state halo (acoustic ripples / thinking orbit / executing arcs)
        drawPassiveHalo(
            in: &ctx,
            cx: cx,
            cy: cy,
            baseRadius: baseRadius,
            maxRadius: maxHaloRadius,
            scaleFactor: scaleFactor,
            palette: palette
        )

        // 3. Project 3D Fibonacci sphere lattice with continuous organic wave displacement
        let rotX = 0.24 + sin(rotXPhase) * 0.24
        let cosY = cos(rotY)
        let sinY = sin(rotY)
        let cosX = cos(rotX)
        let sinX = sin(rotX)
        let cameraDist = 3.0
        let count = geo.count

        for i in 0..<count {
            let wave = 1.0 + sin(ripplePhase + geo.nodePhase[i]) * smoothRippleAmp
            let px = geo.baseX[i] * wave
            let py = geo.baseY[i] * wave
            let pz = geo.baseZ[i] * wave

            let x1 = px * cosY - pz * sinY
            let z1 = px * sinY + pz * cosY
            let y2 = py * cosX - z1 * sinX
            let z2 = py * sinX + z1 * cosX

            let persp = cameraDist / (cameraDist - z2)
            projX[i] = cx + x1 * baseRadius * persp
            projY[i] = cy + y2 * baseRadius * persp
            projZ[i] = z2
        }

        // 4. Luminous synaptic connecting threads, batched by depth layer (back-to-front)
        let bucketCount = Self.edgeBucketCount
        var edgePaths = [Path](repeating: Path(), count: bucketCount)
        let edgeCount = geo.edgeA.count

        for e in 0..<edgeCount {
            let a = geo.edgeA[e]
            let b = geo.edgeB[e]
            let avgZ = (projZ[a] + projZ[b]) * 0.5
            let depth = min(1.0, max(0.0, (avgZ + 1.0) * 0.5))
            let bIdx = min(bucketCount - 1, Int(depth * Double(bucketCount)))
            edgePaths[bIdx].move(to: CGPoint(x: projX[a], y: projY[a]))
            edgePaths[bIdx].addLine(to: CGPoint(x: projX[b], y: projY[b]))
        }

        let energyBoost = 0.88 + smoothRms * 0.40
        for b in 0..<bucketCount {
            guard !edgePaths[b].isEmpty else { continue }
            let d = (Double(b) + 0.5) / Double(bucketCount)
            let edgeAlpha = min(0.64, (0.055 + d * 0.34) * energyBoost)
            let edgeColor = d > 0.55 ? palette.primary : palette.secondary
            let lineWidth = CGFloat((0.50 + d * 0.65) * scaleFactor)
            ctx.stroke(
                edgePaths[b],
                with: .color(edgeColor.opacity(edgeAlpha)),
                style: StrokeStyle(lineWidth: lineWidth, lineCap: .round)
            )
        }

        // 5. In-place insertion sort on nearly-sorted frame-to-frame depth indices (O(n), zero alloc)
        for i in 1..<count {
            let key = depthOrder[i]
            let keyZ = projZ[key]
            var j = i - 1
            while j >= 0 && projZ[depthOrder[j]] > keyZ {
                depthOrder[j + 1] = depthOrder[j]
                j -= 1
            }
            depthOrder[j + 1] = key
        }

        // 6. Depth-sorted glowing Fibonacci lattice nodes + volumetric inner Stark reactor core at z == 0
        var coreDrawn = false
        for i in 0..<count {
            let idx = depthOrder[i]
            let z = projZ[idx]

            if !coreDrawn && z >= 0.0 {
                drawInnerReactorCore(in: &ctx, cx: cx, cy: cy, baseRadius: baseRadius, palette: palette)
                coreDrawn = true
            }

            let depth = min(1.0, max(0.0, (z + 1.0) * 0.5))
            let nodeR = (1.05 + depth * 2.05) * (1.0 + smoothRms * 0.22) * scaleFactor
            let alpha = 0.22 + depth * 0.78
            let x = projX[idx]
            let y = projY[idx]

            // Subtle luminous bloom behind foreground particles
            if depth > 0.62 {
                let bloomR = nodeR * 2.15
                let bloomAlpha = (depth - 0.55) * (0.32 + smoothRms * 0.16)
                let bloomRect = CGRect(x: x - bloomR, y: y - bloomR, width: bloomR * 2.0, height: bloomR * 2.0)
                ctx.fill(Path(ellipseIn: bloomRect), with: .color(palette.primary.opacity(bloomAlpha)))
            }

            let nodeColor: Color
            if depth > 0.74 {
                nodeColor = palette.accent
            } else if depth > 0.38 {
                nodeColor = palette.primary
            } else {
                nodeColor = palette.secondary
            }

            let dotRect = CGRect(x: x - nodeR, y: y - nodeR, width: nodeR * 2.0, height: nodeR * 2.0)
            ctx.fill(Path(ellipseIn: dotRect), with: .color(nodeColor.opacity(alpha)))
        }

        if !coreDrawn {
            drawInnerReactorCore(in: &ctx, cx: cx, cy: cy, baseRadius: baseRadius, palette: palette)
        }
    }

    private func advance(to now: Date, state: JarvisState, rms: Float) {
        let dt: Double
        if let prev = lastFrameDate {
            let rawDt = now.timeIntervalSince(prev)
            if rawDt < 0.0 {
                // Wall clock adjusted backwards; re-anchor without stalling or jumping.
                lastFrameDate = now
                dt = 0.0
            } else {
                if rawDt > 0.0 {
                    lastFrameDate = now
                }
                dt = min(0.05, max(0.0, rawDt))
            }
        } else {
            lastFrameDate = now
            dt = 0.0
        }

        guard dt > 0.0 else { return }

        // Exponentially smooth audio RMS (fast attack, smooth release; framerate-independent 60–120 Hz)
        let clampedRms: Double = rms.isFinite ? min(1.0, max(0.0, Double(rms))) : 0.0
        let rmsRate = clampedRms > smoothRms ? 16.0 : 6.5
        smoothRms += (clampedRms - smoothRms) * (1.0 - exp(-dt * rmsRate))

        // Target motion parameters per J.A.R.V.I.S. state
        let targetSpeed: Double
        let targetBreathFreq: Double
        let targetPulseBase: Double
        let targetPulseAmp: Double
        let targetRippleAmp: Double

        switch state {
        case .idle:
            targetSpeed = 0.28
            targetBreathFreq = 1.8
            targetPulseBase = 1.0
            targetPulseAmp = 0.024
            targetRippleAmp = 0.022
        case .listening:
            targetSpeed = 0.58 + smoothRms * 0.55
            targetBreathFreq = 2.8
            targetPulseBase = 1.0 + smoothRms * 0.14
            targetPulseAmp = 0.030
            targetRippleAmp = 0.032 + smoothRms * 0.095
        case .thinking:
            targetSpeed = 1.28
            targetBreathFreq = 4.2
            targetPulseBase = 0.96
            targetPulseAmp = 0.040
            targetRippleAmp = 0.048
        case .executing:
            targetSpeed = 1.55
            targetBreathFreq = 5.4
            targetPulseBase = 0.98
            targetPulseAmp = 0.044
            targetRippleAmp = 0.055
        case .speaking:
            targetSpeed = 0.78 + smoothRms * 0.65
            targetBreathFreq = 3.4
            targetPulseBase = 1.0 + smoothRms * 0.15
            targetPulseAmp = 0.032
            targetRippleAmp = 0.038 + smoothRms * 0.105
        case .awaitingAuth:
            targetSpeed = 0.48
            targetBreathFreq = 2.4
            targetPulseBase = 1.0
            targetPulseAmp = 0.032
            targetRippleAmp = 0.030
        case .error:
            targetSpeed = 0.32
            targetBreathFreq = 2.0
            targetPulseBase = 0.98
            targetPulseAmp = 0.026
            targetRippleAmp = 0.025
        }

        // Smooth speed, breathing, and ripple amplitude transitions
        smoothSpeed += (targetSpeed - smoothSpeed) * min(1.0, dt * 5.0)

        let stateBlend = 1.0 - exp(-dt * 6.0)
        smoothBreathFreq += (targetBreathFreq - smoothBreathFreq) * stateBlend
        smoothRippleAmp += (targetRippleAmp - smoothRippleAmp) * stateBlend

        // Integrate all angular & wave phases monotonically — zero snapping or twitching ever
        rotY = (rotY + dt * smoothSpeed).truncatingRemainder(dividingBy: Self.phaseWrap)
        rotXPhase = (rotXPhase + dt * (0.38 + smoothSpeed * 0.14)).truncatingRemainder(dividingBy: Self.phaseWrap)
        ripplePhase = (ripplePhase + dt * (2.2 + smoothRms * 2.5)).truncatingRemainder(dividingBy: Self.phaseWrap)
        breathPhase = (breathPhase + dt * smoothBreathFreq).truncatingRemainder(dividingBy: Self.phaseWrap)

        let targetPulse = targetPulseBase + sin(breathPhase) * targetPulseAmp
        smoothPulse += (targetPulse - smoothPulse) * (1.0 - exp(-dt * 10.0))

        // Smoothly cross-fade passive state halos and advance their monotonic phases
        let haloBlend = 1.0 - exp(-dt * 7.0)
        let targetListening = (state == .listening || state == .awaitingAuth) ? 1.0 : 0.0
        let targetThinking = state == .thinking ? 1.0 : 0.0
        let targetExecuting = state == .executing ? 1.0 : 0.0

        listeningHaloAlpha += (targetListening - listeningHaloAlpha) * haloBlend
        thinkingHaloAlpha += (targetThinking - thinkingHaloAlpha) * haloBlend
        executingHaloAlpha += (targetExecuting - executingHaloAlpha) * haloBlend

        if listeningHaloAlpha > 0.002 {
            haloPhase = (haloPhase + dt * (0.58 + smoothRms * 0.24)).truncatingRemainder(dividingBy: 1.0)
        }
        if thinkingHaloAlpha > 0.002 {
            thinkingOrbitPhase = (thinkingOrbitPhase + dt * 2.35).truncatingRemainder(dividingBy: Self.phaseWrap)
        }
        if executingHaloAlpha > 0.002 {
            executingArcPhase = (executingArcPhase + dt * 3.65).truncatingRemainder(dividingBy: Self.phaseWrap)
        }
    }

    private func drawInnerReactorCore(
        in ctx: inout GraphicsContext,
        cx: Double,
        cy: Double,
        baseRadius: Double,
        palette: OrbPalette
    ) {
        let coreRadius = baseRadius * (0.30 + smoothRms * 0.08)
        let coreRect = CGRect(
            x: cx - coreRadius,
            y: cy - coreRadius,
            width: coreRadius * 2.0,
            height: coreRadius * 2.0
        )
        ctx.fill(
            Path(ellipseIn: coreRect),
            with: .radialGradient(
                Gradient(stops: [
                    Gradient.Stop(color: Color.white.opacity(0.88), location: 0.0),
                    Gradient.Stop(color: palette.accent.opacity(0.60 + smoothRms * 0.18), location: 0.24),
                    Gradient.Stop(color: palette.primary.opacity(0.26 + smoothRms * 0.14), location: 0.54),
                    Gradient.Stop(color: .clear, location: 1.0)
                ]),
                center: CGPoint(x: cx, y: cy),
                startRadius: 0,
                endRadius: CGFloat(coreRadius)
            )
        )
    }

    private func drawPassiveHalo(
        in ctx: inout GraphicsContext,
        cx: Double,
        cy: Double,
        baseRadius: Double,
        maxRadius: Double,
        scaleFactor: Double,
        palette: OrbPalette
    ) {
        // Listening / Awaiting Auth: gentle expanding acoustic ripples
        if listeningHaloAlpha > 0.005 {
            let lineWidth = CGFloat(1.1 * scaleFactor)
            for i in 0..<2 {
                let p = (haloPhase + Double(i) * 0.5).truncatingRemainder(dividingBy: 1.0)
                let ringR = min(maxRadius, baseRadius * (1.06 + p * (0.36 + smoothRms * 0.14)))
                let fadeIn = min(1.0, p / 0.12)
                let ringAlpha = fadeIn * (1.0 - p) * (0.24 + smoothRms * 0.28) * listeningHaloAlpha
                let rect = CGRect(x: cx - ringR, y: cy - ringR, width: ringR * 2.0, height: ringR * 2.0)
                ctx.stroke(Path(ellipseIn: rect), with: .color(palette.primary.opacity(ringAlpha)), lineWidth: lineWidth)
            }
        }

        // Thinking: delicate orbital synapse track + twin luminous sparks
        if thinkingHaloAlpha > 0.005 {
            let orbitR = min(maxRadius, baseRadius * 1.24)
            let orbitRect = CGRect(x: cx - orbitR, y: cy - orbitR, width: orbitR * 2.0, height: orbitR * 2.0)
            ctx.stroke(
                Path(ellipseIn: orbitRect),
                with: .color(palette.primary.opacity(0.16 * thinkingHaloAlpha)),
                lineWidth: CGFloat(0.9 * scaleFactor)
            )

            let haloR = 4.8 * scaleFactor
            let sparkR = 1.9 * scaleFactor
            for i in 0..<2 {
                let angle = thinkingOrbitPhase + Double(i) * Double.pi
                let sx = cx + cos(angle) * orbitR
                let sy = cy + sin(angle) * orbitR

                let haloRect = CGRect(x: sx - haloR, y: sy - haloR, width: haloR * 2.0, height: haloR * 2.0)
                ctx.fill(Path(ellipseIn: haloRect), with: .color(palette.primary.opacity(0.30 * thinkingHaloAlpha)))

                let sparkRect = CGRect(x: sx - sparkR, y: sy - sparkR, width: sparkR * 2.0, height: sparkR * 2.0)
                ctx.fill(Path(ellipseIn: sparkRect), with: .color(palette.accent.opacity(0.92 * thinkingHaloAlpha)))
            }
        }

        // Executing: twin kinetic precision arcs rotating around the core
        if executingHaloAlpha > 0.005 {
            let arcR = CGFloat(min(maxRadius, baseRadius * 1.22))
            let center = CGPoint(x: cx, y: cy)
            let sweep = 1.012 // ~58 degrees
            let strokeStyle = StrokeStyle(lineWidth: CGFloat(1.55 * scaleFactor), lineCap: .round)

            var primaryArc = Path()
            primaryArc.addArc(
                center: center,
                radius: arcR,
                startAngle: .radians(executingArcPhase),
                endAngle: .radians(executingArcPhase + sweep),
                clockwise: false
            )
            ctx.stroke(primaryArc, with: .color(palette.accent.opacity(0.75 * executingHaloAlpha)), style: strokeStyle)

            var secondaryArc = Path()
            secondaryArc.addArc(
                center: center,
                radius: arcR,
                startAngle: .radians(executingArcPhase + Double.pi),
                endAngle: .radians(executingArcPhase + Double.pi + sweep),
                clockwise: false
            )
            ctx.stroke(secondaryArc, with: .color(palette.primary.opacity(0.46 * executingHaloAlpha)), style: strokeStyle)
        }
    }
}
