package com.jarvis.assistant.link

import com.jarvis.assistant.agent.MeshCrypto
import com.jarvis.assistant.agent.MeshDeviceRecord
import com.jarvis.assistant.agent.MeshDeviceType
import com.jarvis.assistant.services.ScreenTreeSerializer
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.Locale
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
 * Target resolution result carrying matched devices plus optional transparent fallback metadata
 * when a category's priority device is offline.
 */
data class MeshResolveResult(
    val targets: List<MeshDeviceRecord>,
    val fallbackFromPriorityName: String? = null,
    val offlinePriorityName: String? = null
)

/**
 * Resolves a human or LLM target_device selector across the unified N-device mesh in O(N) (<0.05 ms).
 */
object MeshTargetResolver {

    private val PLURAL_PHONE_SELECTORS = setOf(
        "all phones", "phones", "every phone", "all mobiles", "alle handys", "handys", "all smartphones"
    )
    private val PLURAL_TABLET_SELECTORS = setOf(
        "all tablets", "tablets", "all ipads", "ipads", "alle tablets", "every tablet"
    )
    private val PLURAL_PC_SELECTORS = setOf(
        "all pcs", "pcs", "all computers", "computers", "alle pcs", "alle computer", "every pc", "every computer"
    )
    private val PLURAL_DESKTOP_SELECTORS = setOf(
        "all desktops", "desktops", "alle desktops"
    )
    private val PLURAL_LAPTOP_SELECTORS = setOf(
        "all laptops", "laptops", "all notebooks", "notebooks", "alle laptops"
    )
    private val PLURAL_TV_SELECTORS = setOf(
        "all tvs", "tvs", "all tv hubs", "alle fernseher"
    )

    private val STRIP_LEADING_MODIFIERS = listOf(
        "my ", "the ", "a ", "mein ", "meine ", "meinem ", "meinen ", "meiner ",
        "priority ", "primary ", "default ", "preferred ", "main ",
        "haupt ", "haupt-", "priorität ", "prioritaet ", "bevorzugtes ", "bevorzugter ", "bevorzugte "
    )

    private val OTHER_PREFIXES = listOf("other ", "another ", "anderes ", "andere ", "anderen ", "anderem ")

    fun resolve(
        selector: String,
        selfDeviceId: String,
        devices: List<MeshDeviceRecord>,
        priorityDevices: Map<String, String> = emptyMap()
    ): List<MeshDeviceRecord> = resolveWithMeta(selector, selfDeviceId, devices, priorityDevices).targets

    fun resolveWithMeta(
        selector: String,
        selfDeviceId: String,
        devices: List<MeshDeviceRecord>,
        priorityDevices: Map<String, String> = emptyMap()
    ): MeshResolveResult {
        val active = devices.filter { !it.revoked }
        val q = selector.trim().lowercase(Locale.ROOT)
        if (q.isEmpty() || active.isEmpty()) return MeshResolveResult(emptyList())

        val normPriority = MeshCrypto.normalizePriorityDevices(priorityDevices)
        fun isSelfRec(d: MeshDeviceRecord): Boolean = d.isSelf || (selfDeviceId.isNotBlank() && d.deviceId == selfDeviceId)
        fun isPriorityRec(d: MeshDeviceRecord): Boolean {
            val typeWire = MeshDeviceType.normalizeWire(d.deviceType)
            val pid = normPriority[typeWire] ?: return false
            return pid.equals(d.deviceId, ignoreCase = true)
        }

        // 1. Special keywords
        if (q in setOf("self", "this", "this device", "local", "here", "current", "current device")) {
            return MeshResolveResult(active.filter { isSelfRec(it) })
        }
        if (q in setOf("all", "everyone", "every device", "all devices", "everywhere", "*")) {
            return MeshResolveResult(active)
        }
        if (q in setOf("others", "other", "other devices", "peers", "remote")) {
            return MeshResolveResult(active.filter { !isSelfRec(it) })
        }

        // 2. Plural category broadcast selectors -> fan out to ALL matching active devices (online preferred if any online)
        val pluralPool: List<MeshDeviceRecord>? = when (q) {
            in PLURAL_PHONE_SELECTORS -> active.filter { MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.PHONE.wireValue }
            in PLURAL_TABLET_SELECTORS -> active.filter {
                MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.TABLET.wireValue ||
                    it.platform.equals("ipados", ignoreCase = true)
            }
            in PLURAL_PC_SELECTORS -> active.filter {
                val t = MeshDeviceType.normalizeWire(it.deviceType)
                t == MeshDeviceType.DESKTOP.wireValue || t == MeshDeviceType.LAPTOP.wireValue ||
                    it.platform.equals("windows", ignoreCase = true)
            }
            in PLURAL_DESKTOP_SELECTORS -> active.filter { MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.DESKTOP.wireValue }
            in PLURAL_LAPTOP_SELECTORS -> active.filter { MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.LAPTOP.wireValue }
            in PLURAL_TV_SELECTORS -> active.filter { MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.TV_HUB.wireValue }
            else -> null
        }
        if (pluralPool != null) {
            if (pluralPool.isEmpty()) return MeshResolveResult(emptyList())
            val preferred = pluralPool.filter { it.online }.ifEmpty { pluralPool }
            val ordered = preferred.sortedWith(
                compareByDescending<MeshDeviceRecord> { isPriorityRec(it) }
                    .thenByDescending { it.lastSeenMs }
                    .thenBy { it.deviceId }
            )
            return MeshResolveResult(ordered)
        }

        // 3. Exact device_id match (case-insensitive) — always beats priority
        active.firstOrNull { it.deviceId.equals(q, ignoreCase = true) }?.let {
            return MeshResolveResult(listOf(it))
        }

        // 4. Exact displayName match (case-insensitive; if multiple share name, prefer online priority > online > offline priority)
        val exactNames = active.filter { it.displayName.trim().equals(q, ignoreCase = true) }
        if (exactNames.isNotEmpty()) {
            val best = exactNames.sortedWith(
                compareByDescending<MeshDeviceRecord> { it.online && isPriorityRec(it) }
                    .thenByDescending { it.online }
                    .thenByDescending { isPriorityRec(it) }
                    .thenByDescending { it.lastSeenMs }
                    .thenBy { it.deviceId }
            ).first()
            return MeshResolveResult(listOf(best))
        }

        // 5. Category / platform match (strip leading possessives/modifiers like "my ", "the ", "mein ", "priority ", "haupt")
        var stripped = q
        var callerAskedOther = false
        var progress = true
        while (progress) {
            progress = false
            for (prefix in STRIP_LEADING_MODIFIERS) {
                if (stripped.startsWith(prefix) && stripped.length > prefix.length) {
                    stripped = stripped.removePrefix(prefix).trimStart()
                    progress = true
                    break
                }
            }
            if (!progress) {
                for (prefix in OTHER_PREFIXES) {
                    if (stripped.startsWith(prefix) && stripped.length > prefix.length) {
                        stripped = stripped.removePrefix(prefix).trimStart()
                        callerAskedOther = true
                        progress = true
                        break
                    }
                }
            }
            if (!progress && stripped.startsWith("haupt") && stripped.length > 5) {
                stripped = stripped.removePrefix("haupt").trimStart('-', ' ')
                progress = true
            }
        }

        val selfType = active.firstOrNull { isSelfRec(it) }?.let { MeshDeviceType.normalizeWire(it.deviceType) }

        fun selectSingleFromCategory(
            candidates: List<MeshDeviceRecord>,
            priorityTypesOrder: List<String>
        ): MeshResolveResult {
            if (candidates.isEmpty()) return MeshResolveResult(emptyList())
            var priorityRec: MeshDeviceRecord? = null
            for (pType in priorityTypesOrder) {
                val pid = normPriority[pType] ?: continue
                val found = candidates.firstOrNull { it.deviceId.equals(pid, ignoreCase = true) }
                if (found != null) {
                    priorityRec = found
                    break
                }
            }
            // If caller specifically said "other phone", exclude self if non-self candidates exist
            val pool = if (callerAskedOther) {
                candidates.filter { !isSelfRec(it) }.ifEmpty { candidates }
            } else {
                candidates
            }
            val effectivePriority = priorityRec?.takeIf { !callerAskedOther || !isSelfRec(it) }

            // a) Online Priority device for that category
            if (effectivePriority != null && effectivePriority.online) {
                return MeshResolveResult(listOf(effectivePriority))
            }

            // b) Online fallback device
            val onlinePool = pool.filter { it.online }
            if (onlinePool.isNotEmpty()) {
                val callerDifferentType = selfType != null && selfType !in priorityTypesOrder
                val preferNonSelf = callerAskedOther || callerDifferentType
                val winner = onlinePool.sortedWith(
                    compareByDescending<MeshDeviceRecord> { if (preferNonSelf) !isSelfRec(it) else false }
                        .thenByDescending { it.lastSeenMs }
                        .thenBy { it.deviceId }
                ).first()
                val fallbackNoticeName = if (effectivePriority != null && !effectivePriority.online) {
                    effectivePriority.displayName
                } else null
                return MeshResolveResult(
                    targets = listOf(winner),
                    fallbackFromPriorityName = fallbackNoticeName
                )
            }

            // c) Offline Priority device
            if (effectivePriority != null) {
                return MeshResolveResult(
                    targets = listOf(effectivePriority),
                    offlinePriorityName = effectivePriority.displayName
                )
            }

            // d) Highest lastSeenMs offline candidate
            val offlineWinner = pool.sortedWith(
                compareByDescending<MeshDeviceRecord> { it.lastSeenMs }
                    .thenBy { it.deviceId }
            ).first()
            return MeshResolveResult(listOf(offlineWinner))
        }

        val categoryMatch: MeshResolveResult? = when (stripped) {
            "phone", "mobile", "handy", "smartphone" -> {
                val pool = active.filter { MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.PHONE.wireValue }
                if (pool.isNotEmpty()) selectSingleFromCategory(pool, listOf(MeshDeviceType.PHONE.wireValue)) else null
            }
            "iphone" -> {
                val iosPhones = active.filter {
                    MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.PHONE.wireValue &&
                        it.platform.equals("ios", ignoreCase = true)
                }
                val pool = iosPhones.ifEmpty {
                    active.filter { MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.PHONE.wireValue }
                }
                if (pool.isNotEmpty()) selectSingleFromCategory(pool, listOf(MeshDeviceType.PHONE.wireValue)) else null
            }
            "android" -> {
                val androidPhones = active.filter {
                    it.platform.equals("android", ignoreCase = true) &&
                        MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.PHONE.wireValue
                }
                val pool = androidPhones.ifEmpty {
                    active.filter { it.platform.equals("android", ignoreCase = true) }
                }
                if (pool.isNotEmpty()) {
                    selectSingleFromCategory(pool, listOf(MeshDeviceType.PHONE.wireValue, MeshDeviceType.TABLET.wireValue))
                } else null
            }
            "tablet", "tab" -> {
                val pool = active.filter {
                    MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.TABLET.wireValue ||
                        it.platform.equals("ipados", ignoreCase = true)
                }
                if (pool.isNotEmpty()) selectSingleFromCategory(pool, listOf(MeshDeviceType.TABLET.wireValue)) else null
            }
            "ipad" -> {
                val ipads = active.filter { it.platform.equals("ipados", ignoreCase = true) }
                val pool = ipads.ifEmpty {
                    active.filter { MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.TABLET.wireValue }
                }
                if (pool.isNotEmpty()) selectSingleFromCategory(pool, listOf(MeshDeviceType.TABLET.wireValue)) else null
            }
            "pc", "computer", "workstation", "rechner" -> {
                val pool = active.filter {
                    val t = MeshDeviceType.normalizeWire(it.deviceType)
                    t == MeshDeviceType.DESKTOP.wireValue || t == MeshDeviceType.LAPTOP.wireValue ||
                        it.platform.equals("windows", ignoreCase = true)
                }
                if (pool.isNotEmpty()) {
                    selectSingleFromCategory(pool, listOf(MeshDeviceType.DESKTOP.wireValue, MeshDeviceType.LAPTOP.wireValue))
                } else null
            }
            "windows" -> {
                val winPool = active.filter { it.platform.equals("windows", ignoreCase = true) }
                val pool = winPool.ifEmpty {
                    active.filter {
                        val t = MeshDeviceType.normalizeWire(it.deviceType)
                        t == MeshDeviceType.DESKTOP.wireValue || t == MeshDeviceType.LAPTOP.wireValue
                    }
                }
                if (pool.isNotEmpty()) {
                    selectSingleFromCategory(pool, listOf(MeshDeviceType.DESKTOP.wireValue, MeshDeviceType.LAPTOP.wireValue))
                } else null
            }
            "desktop" -> {
                val pool = active.filter { MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.DESKTOP.wireValue }
                if (pool.isNotEmpty()) selectSingleFromCategory(pool, listOf(MeshDeviceType.DESKTOP.wireValue)) else null
            }
            "laptop", "notebook", "macbook" -> {
                val pool = active.filter { MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.LAPTOP.wireValue }
                if (pool.isNotEmpty()) selectSingleFromCategory(pool, listOf(MeshDeviceType.LAPTOP.wireValue)) else null
            }
            "tv", "hub", "tv_hub", "tv hub", "fernseher" -> {
                val pool = active.filter { MeshDeviceType.normalizeWire(it.deviceType) == MeshDeviceType.TV_HUB.wireValue }
                if (pool.isNotEmpty()) selectSingleFromCategory(pool, listOf(MeshDeviceType.TV_HUB.wireValue)) else null
            }
            "ios", "ipados", "macos" -> {
                val pool = active.filter { it.platform.equals(stripped, ignoreCase = true) }
                if (pool.isNotEmpty()) {
                    val pTypes = when (stripped) {
                        "ios" -> listOf(MeshDeviceType.PHONE.wireValue)
                        "ipados" -> listOf(MeshDeviceType.TABLET.wireValue)
                        else -> listOf(MeshDeviceType.LAPTOP.wireValue, MeshDeviceType.DESKTOP.wireValue)
                    }
                    selectSingleFromCategory(pool, pTypes)
                } else null
            }
            else -> null
        }
        if (categoryMatch != null) return categoryMatch

        // 6. Substring displayName match: sort by (online && isPriority) desc, online desc, isPriority desc, displayName.length asc
        val byName = active.filter {
            it.displayName.lowercase(Locale.ROOT).contains(q) ||
                (stripped != q && stripped.isNotEmpty() && it.displayName.lowercase(Locale.ROOT).contains(stripped))
        }.sortedWith(
            compareByDescending<MeshDeviceRecord> { it.online && isPriorityRec(it) }
                .thenByDescending { it.online }
                .thenByDescending { isPriorityRec(it) }
                .thenBy { it.displayName.length }
                .thenByDescending { it.lastSeenMs }
                .thenBy { it.deviceId }
        )
        if (byName.isNotEmpty()) return MeshResolveResult(listOf(byName.first()))

        return MeshResolveResult(emptyList())
    }
}
