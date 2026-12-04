package com.jarvis.assistant.link

import com.jarvis.assistant.agent.MeshDeviceRecord
import com.jarvis.assistant.agent.MeshDeviceType
import com.jarvis.assistant.services.ScreenTreeSerializer
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.LinkedHashMap
import kotlin.math.abs

/**
 * 60-second sliding-window msg_id deduplicator guaranteeing loop-free forwarding across N-device topologies.
 */
class MeshMsgDeduplicator(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val seen = LinkedHashMap<String, Long>(256, 0.75f, true)

    /**
     * Records [msgId] if not seen within [ttlMs].
     * Returns true if this is a brand-new message (should be handled/forwarded),
     * or false if it is a duplicate within the TTL window (must be dropped).
     * Legacy messages without a msg_id always return true for backward compatibility.
     */
    @Synchronized
    fun checkAndRecord(msgId: String?): Boolean {
        val id = msgId?.trim().orEmpty()
        if (id.isEmpty()) return true
        val now = clock()
        pruneExpiredLocked(now)
        val prev = seen[id]
        if (prev != null && (now - prev) < ttlMs) {
            return false
        }
        seen[id] = now
        while (seen.size > maxEntries) {
            val oldestKey = seen.entries.firstOrNull()?.key ?: break
            seen.remove(oldestKey)
        }
        return true
    }

    @Synchronized
    fun size(): Int {
        pruneExpiredLocked(clock())
        return seen.size
    }

    private fun pruneExpiredLocked(now: Long) {
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (now - entry.value >= ttlMs) {
                it.remove()
            }
        }
    }

    companion object {
        const val DEFAULT_TTL_MS = 60_000L
        const val DEFAULT_MAX_ENTRIES = 4096
    }
}

/**
 * Detects active non-loopback LAN IPv4 and Tailscale/VPN (100.64.0.0/10) IPv4 addresses
 * without any hardcoded IPs or personal network assumptions.
 */
object MeshNetworkInfo {

    data class LocalAddresses(
        val lanIps: List<String>,
        val vpnIps: List<String>
    ) {
        val primaryLanIp: String get() = lanIps.firstOrNull().orEmpty()
        val primaryVpnIp: String get() = vpnIps.firstOrNull().orEmpty()
        val bestReachableIp: String get() = primaryLanIp.ifBlank { primaryVpnIp }
    }

    fun isCgnatOrTailscaleIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        val c = parts[2].toIntOrNull() ?: return false
        val d = parts[3].toIntOrNull() ?: return false
        if (c !in 0..255 || d !in 0..255) return false
        return a == 100 && b in 64..127
    }

    fun isPrivateLanIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        val c = parts[2].toIntOrNull() ?: return false
        val d = parts[3].toIntOrNull() ?: return false
        if (c !in 0..255 || d !in 0..255) return false
        return when {
            a == 192 && b == 168 -> true
            a == 10 -> true
            a == 172 && b in 16..31 -> true
            else -> false
        }
    }

    fun isVpnInterfaceName(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("tun") ||
            n.startsWith("utun") ||
            n.startsWith("wg") ||
            n.contains("tailscale") ||
            n.contains("vpn") ||
            n.startsWith("ppp")
    }

    fun isCellularInterfaceName(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("rmnet") ||
            n.startsWith("ccmni") ||
            n.startsWith("pdp") ||
            n.startsWith("v4-rmnet")
    }

    fun detectLocalAddresses(): LocalAddresses {
        val preferredLan = mutableListOf<String>()
        val secondaryLan = mutableListOf<String>()
        val vpn = mutableListOf<String>()

        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val ifaceName = iface.name.orEmpty()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    val ip = addr.hostAddress?.trim().orEmpty()
                    if (ip.isBlank()) continue
                    when {
                        isCgnatOrTailscaleIpv4(ip) || isVpnInterfaceName(ifaceName) -> {
                            if (ip !in vpn) vpn.add(ip)
                        }
                        isPrivateLanIpv4(ip) && !isCellularInterfaceName(ifaceName) -> {
                            val lower = ifaceName.lowercase()
                            if (lower.startsWith("wlan") || lower.startsWith("eth") || lower.startsWith("en")) {
                                if (ip !in preferredLan) preferredLan.add(ip)
                            } else {
                                if (ip !in secondaryLan) secondaryLan.add(ip)
                            }
                        }
                    }
                }
            }
        }
        return LocalAddresses(
            lanIps = (preferredLan + secondaryLan).distinct(),
            vpnIps = vpn.distinct()
        )
    }

    /**
     * Seamless LAN + Tailscale Roaming endpoint priority:
     *  1. Live mDNS-resolved LAN endpoints
     *  2. Stored LAN URLs (RFC 1918)
     *  3. Stored VPN/Tailscale URLs (100.64.0.0/10)
     */
    fun prioritizeEndpoints(
        mdnsEndpoints: Collection<String>,
        lanUrls: List<String>,
        vpnUrls: List<String>
    ): List<String> {
        val ordered = LinkedHashSet<String>()
        fun addAllClean(items: Collection<String>) {
            for (raw in items) {
                val norm = raw.trim().trimEnd('/')
                if (norm.startsWith("http://") || norm.startsWith("https://")) {
                    ordered.add(norm)
                }
            }
        }
        addAllClean(mdnsEndpoints)
        addAllClean(lanUrls)
        addAllClean(vpnUrls)
        return ordered.toList()
    }
}

/**
 * Deterministic N-Way (<65 ms) Smart Wake Arbitration across arbitrary number of mesh devices.
 * Ranking: screenUnlocked (True > False) -> highest peakRms (margin > 0.015f)
 * -> userActiveLast30s (True > False) -> deterministic deviceId lexicographic tiebreak.
 */
object MeshWakeArbitrator {

    const val RMS_MARGIN = 0.015f

    fun resolveWinnerMany(claims: List<WakeClaim>): String {
        if (claims.isEmpty()) return ""
        if (claims.size == 1) return claims.first().canonicalId()

        // 1. Unlocked screen strictly beats locked screen
        val unlocked = claims.filter { it.screenUnlocked }
        val tier1 = if (unlocked.isNotEmpty()) unlocked else claims

        // 2. Highest peakRms wins if ahead by > 0.015f; keep everyone within 0.015f of max
        val maxRms = tier1.maxOf { it.peakRms }
        val tier2 = tier1.filter { (maxRms - it.peakRms) <= RMS_MARGIN }
        if (tier2.size == 1) return tier2.first().canonicalId()

        // 3. Recently active user beats inactive
        val active = tier2.filter { it.userActiveLast30s }
        val tier3 = if (active.isNotEmpty()) active else tier2
        if (tier3.size == 1) return tier3.first().canonicalId()

        // 4. Deterministic tiebreak: preserve legacy 2-device "laptop" preference when deviceId is blank,
        //    otherwise deterministic lexicographic lowest deviceId
        val allBlankIds = tier3.all { it.deviceId.isBlank() }
        if (allBlankIds && tier3.any { it.device == "laptop" }) {
            return "laptop"
        }
        return tier3.minBy { it.canonicalId() }.canonicalId()
    }

    private fun WakeClaim.canonicalId(): String = deviceId.trim().ifBlank { device.trim() }
}

/**
 * SHA-256 loop-guarded & privacy-shielded opt-in Live Clipboard Auto-Sync helper.
 * STRICTLY OFF unless liveAutoSyncEnabled == true.
 */
class MeshClipboardGuard(
    private val echoSuppressWindowMs: Long = 10_000L,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    @Volatile
    private var lastReceivedHash: String = ""
    @Volatile
    private var lastReceivedAtMs: Long = 0L
    @Volatile
    private var lastSentHash: String = ""

    @Synchronized
    fun shouldBroadcastLocalClip(
        text: String,
        liveAutoSyncEnabled: Boolean,
        isSensitiveClip: Boolean = false,
        foregroundPackage: String = ""
    ): String? {
        if (!liveAutoSyncEnabled) return null
        if (isSensitiveClip) return null
        if (foregroundPackage.isNotBlank() && ScreenTreeSerializer.isSensitivePackage(foregroundPackage)) return null
        val trimmed = text.trim()
        if (trimmed.isEmpty() || text.length > MAX_CLIP_CHARS) return null

        val hash = sha256Hex(text)
        val now = clock()
        if (hash == lastReceivedHash && (now - lastReceivedAtMs) < echoSuppressWindowMs) {
            return null // Suppress echo from clip just received from mesh
        }
        if (hash == lastSentHash) {
            return null // Duplicate OS callback for same clip
        }
        lastSentHash = hash
        return hash
    }

    @Synchronized
    fun shouldApplyRemoteClip(
        text: String,
        remoteSha256: String,
        liveAutoSyncEnabled: Boolean
    ): Boolean {
        if (!liveAutoSyncEnabled) return false
        if (text.isEmpty() || text.length > MAX_CLIP_CHARS) return false
        val computed = sha256Hex(text)
        if (remoteSha256.isNotBlank() && !remoteSha256.equals(computed, ignoreCase = true)) {
            return false
        }
        val now = clock()
        if (computed == lastSentHash && (now - lastReceivedAtMs) < echoSuppressWindowMs) {
            return false
        }
        lastReceivedHash = computed
        lastReceivedAtMs = now
        return true
    }

    companion object {
        const val MAX_CLIP_CHARS = 8_000

        fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(StandardCharsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(String.format("%02x", b.toInt() and 0xFF))
            }
            return sb.toString()
        }
    }
}

/**
 * Resolves a human or LLM target_device selector across the unified N-device mesh.
 */
object MeshTargetResolver {

    fun resolve(
        selector: String,
        selfDeviceId: String,
        devices: List<MeshDeviceRecord>
    ): List<MeshDeviceRecord> {
        val active = devices.filter { !it.revoked }
        val q = selector.trim().lowercase()
        if (q.isEmpty()) return emptyList()

        // Special keywords
        if (q in setOf("self", "this", "this device", "local", "here", "current", "current device")) {
            return active.filter { it.deviceId == selfDeviceId }
        }
        if (q in setOf("all", "everyone", "every device", "all devices", "*")) {
            return active
        }
        if (q in setOf("others", "other", "other devices", "peers", "remote")) {
            return active.filter { it.deviceId != selfDeviceId }
        }

        // 1. Exact device_id match
        active.firstOrNull { it.deviceId.equals(q, ignoreCase = true) }?.let { return listOf(it) }

        // 2. Exact display_name match (case-insensitive)
        active.firstOrNull { it.displayName.trim().equals(q, ignoreCase = true) }?.let { return listOf(it) }

        // 3. Substring display_name match (prefer online devices first)
        val byName = active.filter { it.displayName.lowercase().contains(q) }
            .sortedByDescending { it.online }
        if (byName.isNotEmpty()) return listOf(byName.first())

        // 4. Device type match (or natural alias like "pc", "windows", "ipad", "android")
        val normalizedType = when (q) {
            "pc", "computer", "workstation" -> MeshDeviceType.DESKTOP.wireValue
            "notebook", "macbook" -> MeshDeviceType.LAPTOP.wireValue
            "ipad", "tab" -> MeshDeviceType.TABLET.wireValue
            "mobile", "handy", "smartphone", "iphone" -> MeshDeviceType.PHONE.wireValue
            "tv", "hub", "tv hub" -> MeshDeviceType.TV_HUB.wireValue
            else -> MeshDeviceType.entries.firstOrNull {
                it.wireValue == q || it.displayName.equals(q, ignoreCase = true)
            }?.wireValue
        }

        if (normalizedType != null) {
            val byType = active.filter { MeshDeviceType.normalizeWire(it.deviceType) == normalizedType }
                .sortedWith(compareByDescending<MeshDeviceRecord> { it.online }.thenByDescending { it.lastSeenMs })
            if (byType.isNotEmpty()) return listOf(byType.first())
            // Alias fallback: "pc" matches laptop if no desktop registered
            if (q in setOf("pc", "computer")) {
                val winOrLaptop = active.filter {
                    it.platform.equals("windows", ignoreCase = true) ||
                        it.deviceType.equals("laptop", ignoreCase = true)
                }.sortedByDescending { it.online }
                if (winOrLaptop.isNotEmpty()) return listOf(winOrLaptop.first())
            }
        }

        // 5. Platform match (e.g., "windows", "ipados", "ios", "android")
        val byPlatform = active.filter {
            it.platform.equals(q, ignoreCase = true) ||
                (q == "ipad" && it.platform.equals("ipados", ignoreCase = true))
        }.sortedWith(compareByDescending<MeshDeviceRecord> { it.online }.thenBy { it.deviceId == selfDeviceId })
        if (byPlatform.isNotEmpty()) return listOf(byPlatform.first())

        return emptyList()
    }
}
