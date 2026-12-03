import SwiftUI

/// Smooth 60-120Hz 3D Fibonacci Neural Particle Orb matching J.A.R.V.I.S. for Android & Windows.
struct FibonacciOrbView: View {
    let state: JarvisState
    let rms: Float
    let theme: HudTheme
    let size: CGFloat

    private struct Point3D {
        let x: Double
        let y: Double
        let z: Double
    }

    private let lattice: [Point3D] = {
        let count = 160
        let golden = Double.pi * (3.0 - sqrt(5.0))
        return (0..<count).map { i in
            let y = 1.0 - (Double(i) / Double(count - 1)) * 2.0
            let r = sqrt(max(0.0, 1.0 - y * y))
            let theta = golden * Double(i)
            return Point3D(x: cos(theta) * r, y: y, z: sin(theta) * r)
        }
    }()

    private var activeTint: Color {
        switch state {
        case .error: return Color(red: 0.96, green: 0.34, blue: 0.34)
        case .awaitingAuth: return Color(red: 0.98, green: 0.72, blue: 0.20)
        default: return theme.primaryColor
        }
    }

    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 60.0)) { timeline in
            let t = timeline.date.timeIntervalSinceReferenceDate
            Canvas { ctx, canvasSize in
                let cx = canvasSize.width * 0.5
                let cy = canvasSize.height * 0.5
                let energy = Double(min(1.0, max(0.0, rms)))

                let rotSpeed: Double
                switch state {
                case .idle: rotSpeed = 0.22
                case .listening: rotSpeed = 0.52 + energy * 0.65
                case .thinking, .executing: rotSpeed = 1.25
                case .speaking: rotSpeed = 0.72 + energy * 0.85
                case .awaitingAuth: rotSpeed = 0.45
                case .error: rotSpeed = 0.30
                }

                let rotY = t * rotSpeed
                let rotX = sin(t * 0.42) * 0.35
                let pulse = 1.0 + sin(t * 2.4) * 0.025 + energy * 0.14
                let baseRadius = min(canvasSize.width, canvasSize.height) * 0.34 * pulse

                // Soft atmospheric core glow
                let glowRect = CGRect(
                    x: cx - baseRadius * 1.45,
                    y: cy - baseRadius * 1.45,
                    width: baseRadius * 2.9,
                    height: baseRadius * 2.9
                )
                ctx.fill(
                    Path(ellipseIn: glowRect),
                    with: .radialGradient(
                        Gradient(colors: [
                            activeTint.opacity(0.32 + energy * 0.25),
                            theme.secondaryColor.opacity(0.10),
                            .clear
                        ]),
                        center: CGPoint(x: cx, y: cy),
                        startRadius: 2,
                        endRadius: baseRadius * 1.45
                    )
                )

                // Project & depth-sort 3D Fibonacci neural lattice
                let cosY = cos(rotY)
                let sinY = sin(rotY)
                let cosX = cos(rotX)
                let sinX = sin(rotX)

                var projected: [(x: Double, y: Double, z: Double, r: Double, a: Double)] = []
                projected.reserveCapacity(lattice.count)

                for (idx, p) in lattice.enumerated() {
                    let ripple = 1.0 + sin(t * 3.1 + Double(idx) * 0.27) * (0.03 + energy * 0.08)
                    let px = p.x * ripple
                    let py = p.y * ripple
                    let pz = p.z * ripple

                    let x1 = px * cosY - pz * sinY
                    let z1 = px * sinY + pz * cosY
                    let y2 = py * cosX - z1 * sinX
                    let z2 = py * sinX + z1 * cosX

                    let persp = 2.6 / (2.6 - z2)
                    let sx = cx + x1 * baseRadius * persp
                    let sy = cy + y2 * baseRadius * persp
                    let depth = (z2 + 1.0) * 0.5
                    let dotR = (1.15 + depth * 2.35) * (size / 220.0)
                    let alpha = 0.16 + depth * 0.80
                    projected.append((sx, sy, z2, dotR, alpha))
                }
                projected.sort { $0.z < $1.z }

                for pt in projected {
                    let rect = CGRect(x: pt.x - pt.r, y: pt.y - pt.r, width: pt.r * 2, height: pt.r * 2)
                    let color = pt.z > 0.55 ? theme.accentColor : activeTint
                    ctx.fill(Path(ellipseIn: rect), with: .color(color.opacity(pt.a)))
                }
            }
        }
        .frame(width: size, height: size)
        .contentShape(Circle())
    }
}
