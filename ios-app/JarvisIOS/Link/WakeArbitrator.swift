import Foundation

struct WakeClaim: Equatable, Sendable {
    let device: String // "phone" | "ipad" | "laptop" | "desktop" | "tablet"
    let peakRms: Float
    let screenUnlocked: Bool
    let userActiveLast30s: Bool
    let tsMs: Int64
    let deviceId: String

    /// Canonical identifier used for N-way tie-breaking (`deviceId` when present, else `device`).
    var identifier: String {
        deviceId.isEmpty ? device : deviceId
    }

    init(
        device: String,
        peakRms: Float,
        screenUnlocked: Bool,
        userActiveLast30s: Bool,
        tsMs: Int64,
        deviceId: String = ""
    ) {
        self.device = device
        self.peakRms = peakRms
        self.screenUnlocked = screenUnlocked
        self.userActiveLast30s = userActiveLast30s
        self.tsMs = tsMs
        self.deviceId = deviceId
    }
}

/// Deterministic <65ms Smart N-Way Mesh Wake Arbitration
/// matching Windows (`arbitration.py`) and Android (`JarvisPcLinkClient.kt`).
enum WakeArbitrator {
    static let rmsSignificanceMargin: Float = 0.015

    /// Backward-compatible 2-device resolver.
    static func resolveWinner(local: WakeClaim, peer: WakeClaim) -> String {
        resolveWinner(claims: [local, peer])
    }

    /// Deterministic N-way resolver guaranteeing every node selects the exact same single winner
    /// regardless of arrival order:
    /// 1. Unlocked screen (`screenUnlocked == true`) beats locked devices
    /// 2. Higher peak RMS by margin `> 0.015` beats quieter devices
    /// 3. Recently active user (`userActiveLast30s == true`) beats inactive devices
    /// 4. Deterministic tie-break (`deviceId` lexicographically, or legacy `"laptop"` priority)
    static func resolveWinner(claims: [WakeClaim]) -> String {
        guard !claims.isEmpty else { return "" }
        if claims.count == 1 { return claims[0].identifier }

        // Deduplicate by identifier keeping the strongest/latest claim per device
        var byId: [String: WakeClaim] = [:]
        for claim in claims {
            let key = claim.identifier
            if let existing = byId[key] {
                if claim.peakRms > existing.peakRms || claim.tsMs > existing.tsMs {
                    byId[key] = claim
                }
            } else {
                byId[key] = claim
            }
        }
        var candidates = Array(byId.values)
        if candidates.count == 1 { return candidates[0].identifier }

        // 1. Unlocked screen tier
        let unlocked = candidates.filter(\.screenUnlocked)
        if !unlocked.isEmpty {
            candidates = unlocked
        }
        if candidates.count == 1 { return candidates[0].identifier }

        // 2. Peak RMS tier (anything within 0.015 of max RMS stays tied and advances)
        let maxRms = candidates.map(\.peakRms).max() ?? 0
        let rmsWinners = candidates.filter { (maxRms - $0.peakRms) <= rmsSignificanceMargin }
        if !rmsWinners.isEmpty {
            candidates = rmsWinners
        }
        if candidates.count == 1 { return candidates[0].identifier }

        // 3. User active in last 30s tier
        let active = candidates.filter(\.userActiveLast30s)
        if !active.isEmpty {
            candidates = active
        }
        if candidates.count == 1 { return candidates[0].identifier }

        // 4. Deterministic tie-break
        let allHaveDeviceIds = candidates.allSatisfy { !$0.deviceId.isEmpty }
        if allHaveDeviceIds {
            return candidates.map(\.deviceId).min() ?? candidates[0].identifier
        }
        if let laptop = candidates.first(where: { $0.device == "laptop" }) {
            return laptop.identifier
        }
        return candidates.map(\.identifier).min() ?? candidates[0].identifier
    }

    /// Broadcasts the local claim, waits `windowMs` (default 65 ms) for all mesh peers' claims,
    /// and resolves the single winning device identifier across all N participants.
    static func collectAndResolve(
        localClaim: WakeClaim,
        windowMs: UInt64 = 65,
        broadcast: (WakeClaim) -> Void,
        collectRemoteClaims: () -> [WakeClaim]
    ) async -> String {
        broadcast(localClaim)
        if windowMs > 0 {
            try? await Task.sleep(nanoseconds: windowMs * 1_000_000)
        }
        let remote = collectRemoteClaims()
        return resolveWinner(claims: [localClaim] + remote)
    }
}
