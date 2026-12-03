import Foundation

struct WakeClaim: Equatable, Sendable {
    let device: String // "phone" | "ipad" | "laptop"
    let peakRms: Float
    let screenUnlocked: Bool
    let userActiveLast30s: Bool
    let tsMs: Int64
}

/// Deterministic <65ms Smart Dual-Device Wake Arbitration
/// identical to windows-app/backend/jarvis_win/link/arbitration.py and JarvisPcLinkClient.kt.
enum WakeArbitrator {
    static func resolveWinner(local: WakeClaim, peer: WakeClaim) -> String {
        if local.screenUnlocked != peer.screenUnlocked {
            return local.screenUnlocked ? local.device : peer.device
        }
        if abs(local.peakRms - peer.peakRms) > 0.015 {
            return local.peakRms > peer.peakRms ? local.device : peer.device
        }
        if local.userActiveLast30s != peer.userActiveLast30s {
            return local.userActiveLast30s ? local.device : peer.device
        }
        if local.device == "laptop" || peer.device == "laptop" { return "laptop" }
        return min(local.device, peer.device)
    }
}
