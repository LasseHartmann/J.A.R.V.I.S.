package com.jarvis.assistant.link

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.jarvis.assistant.BuildConfig
import com.jarvis.assistant.agent.AiProvider
import com.jarvis.assistant.agent.ConversationTurn
import com.jarvis.assistant.agent.CostCurrency
import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.agent.JarvisLanguageMode
import com.jarvis.assistant.agent.JarvisOrchestrator
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.JarvisVoiceProfile
import com.jarvis.assistant.agent.MeshCrypto
import com.jarvis.assistant.agent.MeshDeviceRecord
import com.jarvis.assistant.agent.MeshDeviceType
import com.jarvis.assistant.agent.MeshGlobalConfigRecord
import com.jarvis.assistant.agent.MeshPerDeviceSettings
import com.jarvis.assistant.agent.PendingConfirmation
import com.jarvis.assistant.agent.PersonaStyle
import com.jarvis.assistant.agent.SpokenLanguage
import com.jarvis.assistant.agent.VoiceprintSensitivity
import com.jarvis.assistant.agent.WakeWordModel
import com.jarvis.assistant.data.JarvisRepository
import com.jarvis.assistant.data.SecureSettingsStore
import com.jarvis.assistant.device.CameraPeekHelper
import com.jarvis.assistant.device.DeviceSetupHelper
import com.jarvis.assistant.device.DeviceTelemetryMonitor
import com.jarvis.assistant.device.InstalledAppsRepository
import com.jarvis.assistant.services.JarvisAccessibilityService
import com.jarvis.assistant.services.ReminderScheduler
import com.jarvis.assistant.services.ScreenTreeSerializer
import com.jarvis.assistant.tools.ToolSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

data class PcLinkState(
    val connected: Boolean = false,
    val pcName: String = "",
    val pcEndpoint: String = "",
    val pairingStatus: String = "",
    val isPairing: Boolean = false,
    val onlinePeerCount: Int = 0,
    val hostPort: Int = 0
)

data class WakeClaim(
    val device: String, // "phone" | "laptop" | device_id
    val peakRms: Float,
    val screenUnlocked: Boolean,
    val userActiveLast30s: Boolean,
    val tsMs: Long,
    val deviceId: String = ""
)

data class ParsedPairingQr(
    val host: String,
    val port: Int,
    val mdnsHost: String,
    val token: String,
    val ephemeralKeyB64: String,
    val pcId: String,
    val vpnHost: String = "",
    val meshId: String = "",
    val displayName: String = "",
    val deviceType: String = "",
    val platform: String = "",
    val isMeshV2: Boolean = false
) {
    val baseUrl: String get() = "http://$host:$port"
    val vpnBaseUrl: String get() = if (vpnHost.isNotBlank()) "http://$vpnHost:$port" else ""
}

data class HostQrSession(
    val uri: String,
    val lanIp: String,
    val vpnIp: String,
    val port: Int,
    val meshId: String,
    val deviceName: String
)

data class MeshRelayOutcome(
    val success: Boolean,
    val output: String,
    val data: JSONObject? = null
)

/**
 * Per-endpoint exponential backoff tracker for offline LAN/VPN mesh peers (v6.6.0).
 * Backs off `10s -> 20s -> 40s -> 60s` capped after consecutive socket failures so
 * offline desktop peers do not churn socket connects every 10 seconds, while resetting
 * immediately on mDNS discovery, network roaming, successful connect, or manual reconnect.
 */
class MeshEndpointBackoff(
    private val initialDelayMs: Long = 10_000L,
    private val maxDelayMs: Long = 60_000L
) {
    private data class Entry(val failures: Int, val nextAllowedMs: Long)

    private val entries = ConcurrentHashMap<String, Entry>()

    fun shouldAttempt(endpoint: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val key = endpoint.trim().trimEnd('/').lowercase()
        val e = entries[key] ?: return true
        return nowMs >= e.nextAllowedMs
    }

    fun recordFailure(endpoint: String, nowMs: Long = System.currentTimeMillis()): Long {
        val key = endpoint.trim().trimEnd('/').lowercase()
        val prevFailures = entries[key]?.failures ?: 0
        val nextFailures = prevFailures + 1
        val shift = (nextFailures - 1).coerceIn(0, 6)
        val delayMs = (initialDelayMs shl shift).coerceAtMost(maxDelayMs)
        entries[key] = Entry(failures = nextFailures, nextAllowedMs = nowMs + delayMs)
        return delayMs
    }

    fun recordSuccess(endpoint: String) {
        val key = endpoint.trim().trimEnd('/').lowercase()
        entries.remove(key)
    }

    fun resetEndpoint(endpoint: String) {
        val key = endpoint.trim().trimEnd('/').lowercase()
        entries.remove(key)
    }

    fun resetAll() {
        entries.clear()
    }

    fun failureCount(endpoint: String): Int {
        val key = endpoint.trim().trimEnd('/').lowercase()
        return entries[key]?.failures ?: 0
    }
}

/**
 * J.A.R.V.I.S. Unified N-Device Mesh Engine (v5.0.0) for Android.
 *
 * Preserves 100% backward compatibility with `JarvisPcLinkClient` public APIs and `jarvis-pair://v1`
 * while adding full peer-to-peer / multi-host mesh capabilities:
 *  - Embedded pure-Kotlin `AndroidMeshHostServer` (`/health`, `/pair/bootstrap`, `/action`, `/ws/mesh`, `/ws/phone`)
 *    advertising `_jarvis-mesh._tcp.` via `NsdManager` so iPads & Android devices connect directly even with all PCs off.
 *  - Simultaneous outbound connections to ALL reachable mesh hosts + legacy `/ws/phone` auto-fallback.
 *  - Dual mDNS browsing (`_jarvis-mesh._tcp.` and `_jarvis-link._tcp.`) + LAN & Tailscale/VPN `100.64.0.0/10` publishing.
 *  - Loop-free mesh envelope (`msg_id`, `mesh_id`, `from_device_id`, `to_device_id`, `ttl`) with 60s deduplication.
 *  - Bidirectional AES-256-GCM QR onboarding (`jarvis-mesh://v2` & legacy `jarvis-pair://v1`).
 *  - Encrypted `mesh_global_config` sync & CRDT LWW `mesh_devices` sync with live self-edit adoption & remote revocation.
 */
class JarvisPcLinkClient(
    private val context: Context,
    private val settingsStore: SecureSettingsStore,
    private val repository: JarvisRepository,
    private val telemetryMonitor: DeviceTelemetryMonitor,
    private val orchestratorProvider: () -> JarvisOrchestrator
) {
    private interface MeshSocketLink {
        val linkId: String
        var peerDeviceId: String?
        val endpointUrl: String
        fun isOpen(): Boolean
        fun send(text: String): Boolean
        fun close(reason: String)
    }

    private class OutboundWsLink(
        override val linkId: String,
        override val endpointUrl: String,
        @Volatile var socket: WebSocket? = null,
        @Volatile var open: Boolean = false,
        @Volatile override var peerDeviceId: String? = null,
        var usedLegacyPath: Boolean = false
    ) : MeshSocketLink {
        override fun isOpen(): Boolean = open && socket != null
        override fun send(text: String): Boolean = if (open) socket?.send(text) == true else false
        override fun close(reason: String) {
            open = false
            runCatching { socket?.close(1000, reason) }
            socket = null
        }
    }

    private class InboundWsLink(
        private val session: AndroidMeshHostServer.InboundMeshSession
    ) : MeshSocketLink {
        override val linkId: String get() = session.sessionId
        override val endpointUrl: String get() = "inbound://${session.remoteAddress}"
        override var peerDeviceId: String?
            get() = session.peerDeviceId
            set(value) { session.peerDeviceId = value }
        override fun isOpen(): Boolean = session.isOpen()
        override fun send(text: String): Boolean = session.sendText(text)
        override fun close(reason: String) = session.close(reason)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(OUTBOUND_WS_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // Required for long-lived WebSocket
        .writeTimeout(10, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val actionHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(115, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(PcLinkState())
    val state: StateFlow<PcLinkState> = _state.asStateFlow()

    private val _meshDevices = MutableStateFlow<List<MeshDeviceRecord>>(emptyList())
    val meshDevices: StateFlow<List<MeshDeviceRecord>> = _meshDevices.asStateFlow()

    private val _activeRemoteProgress = MutableStateFlow("")
    val activeRemoteProgress: StateFlow<String> = _activeRemoteProgress.asStateFlow()

    private val deduplicator = MeshMsgDeduplicator()
    private val endpointBackoff = MeshEndpointBackoff()
    private val outboundLinks = ConcurrentHashMap<String, OutboundWsLink>() // keyed by normalized endpoint URL
    private val inboundLinks = ConcurrentHashMap<String, InboundWsLink>()   // keyed by sessionId
    private val discoveredEndpoints = ConcurrentHashMap<String, Long>()     // baseUrl -> discoveredAtMs
    private val pendingRelayWaiters = ConcurrentHashMap<String, CompletableDeferred<MeshRelayOutcome>>()
    private val pendingRelayHeartbeats = ConcurrentHashMap<String, Long>()

    @Volatile
    private var discoveredBaseUrl: String? = null
    private val recentWakeClaims = CopyOnWriteArrayList<WakeClaim>()
    private val clipboardGuard = MeshClipboardGuard()
    private val clipboardListenerRegistered = AtomicBoolean(false)
    @Volatile
    private var primaryClipChangedListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    @Volatile
    private var connectivityCallback: ConnectivityManager.NetworkCallback? = null

    private val conversationLock = Any()
    private val cachedConversationTurns = mutableListOf<ConversationTurn>()
    @Volatile
    private var cachedConversationTailUpdatedAtMs: Long = 0L

    @Volatile
    var onRemoteCancel: (() -> Unit)? = null

    @Volatile
    var onRemoteConfirmPrompt: (suspend (tool: String, summary: String) -> Boolean)? = null

    @Volatile
    var onRemoteConfirmPromptWithMeta: (suspend (confirmId: String, fromDeviceId: String, fromDeviceName: String, tool: String, summary: String) -> Boolean)? = null

    @Volatile
    var onRemoteConfirmBanner: ((confirmId: String, fromDeviceId: String, fromDeviceName: String, tool: String, summary: String) -> Unit)? = null

    @Volatile
    var onDismissRemoteConfirmBanner: ((confirmId: String) -> Unit)? = null

    @Volatile
    var onSpeakRemoteReply: ((reply: String, language: SpokenLanguage) -> Unit)? = null

    @Volatile
    var onSettingsRemotelyApplied: (() -> Unit)? = null

    @Volatile
    var onInboundIntercom: ((senderName: String, message: String, language: String) -> Unit)? = null

    private val gamingToastRelayEnabled = AtomicBoolean(false)
    private val activeLaptopDirectiveCount = AtomicInteger(0)
    private val activeRemoteConfirmId = AtomicReference<String?>(null)
    private val activeDirectiveSenderId = AtomicReference<String?>(null)
    private val applyingRemoteSettings = AtomicBoolean(false)

    private var reconnectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var nsdManager: NsdManager? = null
    private var meshDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var legacyDiscoveryListener: NsdManager.DiscoveryListener? = null

    private val hostServer = AndroidMeshHostServer(
        context = context.applicationContext,
        preferredPort = AndroidMeshHostServer.DEFAULT_PORT,
        tokenValidator = { token -> validateMeshToken(token) },
        healthInfoProvider = { buildHealthPayload() },
        onPairBootstrap = { peerBundle -> handleInboundPairBootstrap(peerBundle) },
        onHttpAction = { body -> handleInboundHttpAction(body) },
        onWsConnected = { session -> handleInboundWsConnected(session) },
        onWsMessage = { session, text -> handleInboundWsMessage(session, text) },
        onWsClosed = { session -> handleInboundWsClosed(session) }
    )

    init {
        repository.onGlobalConfigRemotelyUpdated = { remoteConfig ->
            applyRemoteGlobalConfigIfNewer(remoteConfig)
        }
        repository.onConversationTailRemotelyUpdated = { remoteTail ->
            applyRemoteConversationTail(remoteTail)
        }
        repository.onSelfDeviceRemotelyUpdated = { remoteSelf ->
            applyRemoteSelfRecord(remoteSelf)
        }
        repository.onRemindersDismissedRemotely = { dismissedIds ->
            dismissedIds.forEach { id ->
                runCatching {
                    ReminderScheduler.cancelAlarm(context, id)
                    ReminderScheduler.cancelNotification(context, id)
                }
            }
        }
        scope.launch {
            repository.meshDevices.collect {
                publishLiveMeshDevices()
            }
        }
    }

    private fun allActiveLinks(): List<MeshSocketLink> {
        val out = outboundLinks.values.filter { it.isOpen() }
        val inp = inboundLinks.values.filter { it.isOpen() }
        return out + inp
    }

    private fun validateMeshToken(token: String): Boolean {
        val t = token.trim()
        if (t.isBlank()) return false
        val s = settingsStore.current()
        if (s.pcBridgeToken.isNotBlank() && t == s.pcBridgeToken.trim()) return true
        if (s.meshSecret.isNotBlank() && t == s.meshSecret.trim()) return true
        return false
    }

    fun isGamingToastRelayEnabled(): Boolean = gamingToastRelayEnabled.get() && allActiveLinks().isNotEmpty()

    fun setGamingToastRelayEnabled(enabled: Boolean) {
        gamingToastRelayEnabled.set(enabled)
    }

    fun sendCancelRelay() {
        val msg = wrapEnvelope("cancel_relay", toDeviceId = "*") {
            put("ts_ms", System.currentTimeMillis())
        }
        broadcastToAllLinks(msg)
    }

    fun forwardUrgentNotification(appName: String, title: String, text: String) {
        if (!gamingToastRelayEnabled.get() || allActiveLinks().isEmpty()) return
        val msg = wrapEnvelope("phone_notification", toDeviceId = "*") {
            put("app", appName.take(60))
            put("title", title.take(120))
            put("text", text.take(220))
        }
        broadcastToAllLinks(msg)
    }

    /**
     * When a remote mesh peer triggered a directive that hits a sensitive Hard Safety Rail,
     * forwards the confirmation prompt back to that peer so the user confirms there.
     */
    fun tryForwardConfirmationToLaptop(pending: PendingConfirmation): Boolean {
        if (activeLaptopDirectiveCount.get() <= 0) return false
        val links = allActiveLinks()
        if (links.isEmpty()) return false
        val cid = "ph_cnf_${UUID.randomUUID().toString().take(8)}"
        activeRemoteConfirmId.set(cid)
        val summary = pending.detail.ifBlank { pending.title }
        val targetId = activeDirectiveSenderId.get().orEmpty().trim().ifBlank { "*" }
        val selfName = settingsStore.current().effectiveDeviceName()
        val msg = wrapEnvelope("confirm_prompt", toDeviceId = targetId) {
            put("confirm_id", cid)
            put("tool", pending.toolCall.name)
            put("summary", summary)
            put("from_device_name", selfName)
            put("two_phase", false)
        }
        return sendTargetedOrBroadcast(targetId, msg)
    }

    /**
     * Sends a non-blocking 1-tap confirmation UI banner strictly to [originDeviceId]
     * for a 2-phase parked confirmation triggered by a live voice caller.
     */
    fun sendParkedConfirmBanner(
        confirmId: String,
        toolName: String,
        summary: String,
        originDeviceId: String
    ): Boolean {
        val links = allActiveLinks()
        if (links.isEmpty()) return false
        val selfId = settingsStore.current().deviceId
        val targetId = originDeviceId.trim().ifBlank { activeDirectiveSenderId.get().orEmpty().trim() }
        if (targetId.isBlank() || targetId == selfId) return false
        val selfName = settingsStore.current().effectiveDeviceName()
        val msg = wrapEnvelope("confirm_prompt", toDeviceId = targetId) {
            put("confirm_id", confirmId)
            put("tool", toolName)
            put("summary", summary)
            put("from_device_name", selfName)
            put("two_phase", true)
        }
        return sendTargetedOrBroadcast(targetId, msg)
    }

    fun start() {
        val port = runCatching { hostServer.start() }.getOrDefault(0)
        _state.value = _state.value.copy(hostPort = port)
        repository.setActiveMeshId(settingsStore.current().meshId)
        ensureSelfDeviceRegistered(triggerSync = false)
        loadPersistedConversationTail()
        publishLiveMeshDevices()
        startMdnsDiscovery()
        registerNetworkRoamingCallback()
        syncClipboardAutoSyncListener()

        if (reconnectJob?.isActive != true) {
            reconnectJob = scope.launch {
                var backoffMs = 2_500L
                while (isActive) {
                    runCatching {
                        ensureSelfDeviceRegistered(triggerSync = false)
                        connectMissingMeshPeers()
                    }
                    backoffMs = if (allActiveLinks().isNotEmpty()) 5_000L else (backoffMs * 2).coerceAtMost(20_000L)
                    delay(backoffMs)
                }
            }
        }
        if (heartbeatJob?.isActive != true) {
            heartbeatJob = scope.launch {
                while (isActive) {
                    delay(25_000L)
                    runCatching {
                        refreshSelfTelemetryInRepo()
                        broadcastHeartbeatToAllLinks()
                        publishLiveMeshDevices()
                    }
                }
            }
        }
    }

    fun reconnectNow() {
        endpointBackoff.resetAll()
        val existingOut = outboundLinks.values.toList()
        outboundLinks.clear()
        existingOut.forEach { it.close("reconnecting") }

        scope.launch {
            val s = settingsStore.current()
            ensureSelfDeviceRegistered(triggerSync = false)
            if (s.pcBridgeToken.isBlank() && repository.listMeshDevices().none { it.deviceId != s.deviceId }) {
                discoveredBaseUrl = null
                refreshPcLinkState()
                publishLiveMeshDevices()
                return@launch
            }
            connectMissingMeshPeers()
            refreshPcLinkState()
            publishLiveMeshDevices()
        }
    }

    /**
     * Resolves the best active peer HTTP base URL (Windows PC preferred for backward-compatible `pc_bridge_action`).
     */
    fun resolveActiveBaseUrl(settings: JarvisSettings = settingsStore.current()): String {
        val selfId = settings.deviceId
        val peers = _meshDevices.value.filter { !it.isSelf && !it.revoked && it.deviceId != selfId }
        val priorityPcIds = listOfNotNull(
            settings.priorityDeviceIdFor(MeshDeviceType.DESKTOP.wireValue),
            settings.priorityDeviceIdFor(MeshDeviceType.LAPTOP.wireValue)
        )
        for (pid in priorityPcIds) {
            val priorityPeer = peers.firstOrNull {
                it.online && it.deviceId.equals(pid, ignoreCase = true) && it.allEndpoints().isNotEmpty()
            }
            if (priorityPeer != null) return priorityPeer.allEndpoints().first()
        }
        val onlineWindows = peers.firstOrNull { it.online && it.platform == "windows" && it.allEndpoints().isNotEmpty() }
        if (onlineWindows != null) return onlineWindows.allEndpoints().first()

        val onlineAny = peers.firstOrNull { it.online && it.allEndpoints().isNotEmpty() }
        if (onlineAny != null) return onlineAny.allEndpoints().first()

        val disc = discoveredBaseUrl?.trim()?.trimEnd('/')
        if (!disc.isNullOrBlank() && !isSelfEndpoint(disc)) return disc

        val saved = settings.pcBridgeUrl.trim().trimEnd('/')
        if (saved.isNotBlank() && !isSelfEndpoint(saved)) return saved

        val anyEndpoint = peers.firstOrNull { it.allEndpoints().isNotEmpty() }?.allEndpoints()?.firstOrNull()
        return anyEndpoint.orEmpty()
    }

    fun pushSyncSnapshotAsync() {
        if (allActiveLinks().isEmpty()) return
        scope.launch {
            ensureSelfDeviceRegistered(triggerSync = false)
            val snap = repository.exportSyncSnapshot(meshId = settingsStore.current().meshId)
            val msg = wrapEnvelope("sync_delta", toDeviceId = "*") {
                put("payload", snap)
            }
            broadcastToAllLinks(msg)
        }
    }

    fun pushSyncSnapshotDelayed(delayMs: Long, onFired: () -> Unit = {}) {
        scope.launch {
            delay(delayMs.coerceAtLeast(250L))
            try {
                if (allActiveLinks().isNotEmpty()) {
                    ensureSelfDeviceRegistered(triggerSync = false)
                    val snap = repository.exportSyncSnapshot(meshId = settingsStore.current().meshId)
                    val msg = wrapEnvelope("sync_delta", toDeviceId = "*") {
                        put("payload", snap)
                    }
                    broadcastToAllLinks(msg)
                }
            } finally {
                onFired()
            }
        }
    }

    fun detectSelfCapabilities(): List<String> = buildList {
        add("whatsapp")
        add("phone_calls")
        add("sms")
        add("screen_vision")
        add("camera_peek")
        if (DeviceSetupHelper.hasIrBlaster(context)) {
            add("ir_blaster")
        }
        add("dnd")
        add("clipboard")
        add("tts_neural")
        add("local_host")
    }

    fun buildSelfDeviceRecord(existing: MeshDeviceRecord? = null): MeshDeviceRecord {
        val s = settingsStore.current()
        val t = runCatching { telemetryMonitor.telemetry.value }.getOrNull()
        val addrs = MeshNetworkInfo.detectLocalAddresses()
        val port = hostServer.listeningPort.takeIf { it > 0 } ?: AndroidMeshHostServer.DEFAULT_PORT
        val lanUrls = addrs.lanIps.map { "http://$it:$port" }
        val vpnUrls = addrs.vpnIps.map { "http://$it:$port" }
        val now = System.currentTimeMillis()
        val pds = MeshPerDeviceSettings.fromSettings(s).toJson(existing?.perDeviceSettingsJson ?: "{}")
        return MeshDeviceRecord(
            deviceId = s.deviceId,
            displayName = s.effectiveDeviceName(),
            deviceType = MeshDeviceType.normalizeWire(s.deviceType),
            platform = "android",
            capabilities = detectSelfCapabilities(),
            lanUrls = lanUrls,
            vpnUrls = vpnUrls,
            perDeviceSettingsJson = pds.toString(),
            batteryPct = t?.batteryPercent ?: existing?.batteryPct ?: -1,
            charging = t?.isCharging ?: existing?.charging ?: false,
            appVersion = BuildConfig.VERSION_NAME,
            lastSeenMs = now,
            updatedAtMs = existing?.updatedAtMs?.takeIf { it > 0L } ?: now,
            revoked = false,
            online = true,
            isSelf = true
        )
    }

    /**
     * Generates/refreshes a live `jarvis-mesh://v2` onboarding QR URI hosted by this Android device.
     */
    fun getOrCreateHostQrSession(forceRefresh: Boolean = false): HostQrSession {
        val port = if (hostServer.isRunning()) hostServer.listeningPort else runCatching { hostServer.start() }.getOrDefault(AndroidMeshHostServer.DEFAULT_PORT)
        _state.value = _state.value.copy(hostPort = port)
        val s = settingsStore.current()
        val ek = hostServer.getOrRotateEphemeralKey(forceNew = forceRefresh)
        val addrs = MeshNetworkInfo.detectLocalAddresses()
        val hostIp = addrs.bestReachableIp.ifBlank { "127.0.0.1" }
        val vpnIp = if (addrs.primaryLanIp.isNotBlank()) addrs.primaryVpnIp else ""
        val tok = s.effectiveMeshToken()
        val uri = MeshQrGenerator.buildMeshQrUri(
            host = hostIp,
            vpnHost = vpnIp,
            port = port,
            mdnsHost = "",
            token = tok,
            ephemeralKeyB64 = ek,
            meshId = s.meshId,
            hostDeviceId = s.deviceId,
            displayName = s.effectiveDeviceName(),
            deviceType = s.deviceType,
            platform = "android"
        )
        return HostQrSession(
            uri = uri,
            lanIp = addrs.primaryLanIp,
            vpnIp = addrs.primaryVpnIp,
            port = port,
            meshId = s.meshId,
            deviceName = s.effectiveDeviceName()
        )
    }

    /**
     * Encrypts and persists the latest `mesh_global_config` (AES-256-GCM LWW-CRDT) and broadcasts
     * a mesh sync delta to all connected peers.
     */
    fun publishLocalGlobalConfig(updatedSettings: JarvisSettings = settingsStore.current()) {
        if (updatedSettings.meshSecret.isBlank()) return
        val now = System.currentTimeMillis()
        val ts = maxOf(now, updatedSettings.meshGlobalConfigUpdatedAtMs + 1L)
        val encrypted = MeshCrypto.encryptGlobalConfig(updatedSettings, ts) ?: return
        if (applyingRemoteSettings.compareAndSet(false, true)) {
            try {
                settingsStore.update { it.copy(meshGlobalConfigUpdatedAtMs = maxOf(it.meshGlobalConfigUpdatedAtMs, ts)) }
            } finally {
                applyingRemoteSettings.set(false)
            }
        }
        repository.upsertMeshGlobalConfig(encrypted, triggerSync = false)
        pushSyncSnapshotAsync()
    }

    /**
     * Designates or clears a Priority Device for a mesh category (`phone`, `desktop`, `laptop`, `tablet`, `tv_hub`, `other`),
     * persisting locally and atomically syncing via encrypted `mesh_global_config` CRDT across all peers.
     */
    suspend fun setPriorityDevice(
        deviceId: String?,
        category: String? = null,
        enabled: Boolean = true
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val settings = settingsStore.current()
        val activeDevices = _meshDevices.value.filter { !it.revoked }
        val explicitCategory = normalizePriorityCategory(category)
        val rawSelector = deviceId?.trim().orEmpty()

        if (enabled) {
            val target = resolvePriorityTarget(rawSelector, settings, activeDevices)
                ?: return@withContext false to "No mesh device matched '${rawSelector.ifBlank { "(none)" }}'."
            val resolvedCategory = explicitCategory ?: MeshDeviceType.normalizeWire(target.deviceType)
            val updatedMap = LinkedHashMap(MeshCrypto.normalizePriorityDevices(settings.priorityDevices))
            updatedMap[resolvedCategory] = target.deviceId

            if (applyingRemoteSettings.compareAndSet(false, true)) {
                try {
                    settingsStore.update { it.copy(priorityDevices = updatedMap.toMap()) }
                } finally {
                    applyingRemoteSettings.set(false)
                }
            } else {
                settingsStore.update { it.copy(priorityDevices = updatedMap.toMap()) }
            }
            publishLocalGlobalConfig(settingsStore.current())
            publishLiveMeshDevices()
            val typeLabel = MeshDeviceType.fromWire(resolvedCategory).displayName
            true to "Set '${target.displayName}' as Priority $typeLabel and synced across the J.A.R.V.I.S. Mesh."
        } else {
            val updatedMap = LinkedHashMap(MeshCrypto.normalizePriorityDevices(settings.priorityDevices))
            val removedSummary: String
            when {
                explicitCategory != null -> {
                    val prev = updatedMap.remove(explicitCategory)
                    val typeLabel = MeshDeviceType.fromWire(explicitCategory).displayName
                    if (prev == null) {
                        return@withContext true to "No Priority $typeLabel was configured."
                    }
                    removedSummary = "Cleared Priority $typeLabel and synced across the J.A.R.V.I.S. Mesh."
                }
                rawSelector.isNotBlank() -> {
                    val selectorAsCat = normalizePriorityCategory(rawSelector)
                    val matchedDevice = resolvePriorityTarget(rawSelector, settings, activeDevices)
                    var removedCount = 0
                    if (matchedDevice != null) {
                        val it = updatedMap.entries.iterator()
                        while (it.hasNext()) {
                            if (it.next().value.equals(matchedDevice.deviceId, ignoreCase = true)) {
                                it.remove()
                                removedCount++
                            }
                        }
                    } else if (selectorAsCat != null) {
                        if (updatedMap.remove(selectorAsCat) != null) removedCount++
                    } else {
                        val it = updatedMap.entries.iterator()
                        while (it.hasNext()) {
                            if (it.next().value.equals(rawSelector, ignoreCase = true)) {
                                it.remove()
                                removedCount++
                            }
                        }
                    }
                    if (removedCount == 0) {
                        return@withContext true to "No priority device assignment matched '$rawSelector'."
                    }
                    val label = matchedDevice?.displayName ?: rawSelector
                    removedSummary = "Removed priority status from '$label' and synced across the J.A.R.V.I.S. Mesh."
                }
                else -> {
                    if (updatedMap.isEmpty()) {
                        return@withContext true to "No priority devices are currently set."
                    }
                    updatedMap.clear()
                    removedSummary = "Cleared all priority device assignments and synced across the J.A.R.V.I.S. Mesh."
                }
            }

            if (applyingRemoteSettings.compareAndSet(false, true)) {
                try {
                    settingsStore.update { it.copy(priorityDevices = updatedMap.toMap()) }
                } finally {
                    applyingRemoteSettings.set(false)
                }
            } else {
                settingsStore.update { it.copy(priorityDevices = updatedMap.toMap()) }
            }
            publishLocalGlobalConfig(settingsStore.current())
            publishLiveMeshDevices()
            true to removedSummary
        }
    }

    private fun resolvePriorityTarget(
        selector: String,
        settings: JarvisSettings,
        activeDevices: List<MeshDeviceRecord>
    ): MeshDeviceRecord? {
        if (selector.isBlank()) return null
        activeDevices.firstOrNull { it.deviceId.equals(selector, ignoreCase = true) }?.let { return it }
        return MeshTargetResolver.resolve(
            selector = selector,
            selfDeviceId = settings.deviceId,
            devices = activeDevices,
            priorityDevices = settings.priorityDevices
        ).firstOrNull()
    }

    private fun normalizePriorityCategory(raw: String?): String? {
        val clean = raw?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_').orEmpty()
        if (clean.isEmpty()) return null
        return when (clean) {
            "phone", "mobile", "handy", "smartphone", "iphone" -> MeshDeviceType.PHONE.wireValue
            "desktop", "pc", "computer", "workstation", "rechner" -> MeshDeviceType.DESKTOP.wireValue
            "laptop", "notebook", "macbook" -> MeshDeviceType.LAPTOP.wireValue
            "tablet", "ipad", "tab" -> MeshDeviceType.TABLET.wireValue
            "tv", "tv_hub", "hub", "fernseher" -> MeshDeviceType.TV_HUB.wireValue
            "other" -> MeshDeviceType.OTHER.wireValue
            else -> null
        }
    }

    /**
     * Called when local Android settings change in SettingsViewModel.
     * Encrypts & syncs `mesh_global_config` (AES-256-GCM) and/or self `mesh_devices` profile via CRDT.
     */
    fun onLocalSettingsChanged(prev: JarvisSettings, next: JarvisSettings) {
        if (applyingRemoteSettings.get()) return
        val globalChanged = MeshCrypto.hasGlobalConfigDifference(prev, next)
        val perDeviceChanged = MeshCrypto.hasPerDeviceSettingsDifference(prev, next)
        if (prev.liveClipboardAutoSync != next.liveClipboardAutoSync) {
            syncClipboardAutoSyncListener()
        }
        if (!globalChanged && !perDeviceChanged) return

        scope.launch {
            val now = System.currentTimeMillis()
            if (globalChanged && next.meshSecret.isNotBlank()) {
                val ts = maxOf(now, next.meshGlobalConfigUpdatedAtMs + 1L)
                val encrypted = MeshCrypto.encryptGlobalConfig(next, ts)
                if (encrypted != null) {
                    if (applyingRemoteSettings.compareAndSet(false, true)) {
                        try {
                            settingsStore.update { it.copy(meshGlobalConfigUpdatedAtMs = ts) }
                        } finally {
                            applyingRemoteSettings.set(false)
                        }
                    }
                    repository.upsertMeshGlobalConfig(encrypted, triggerSync = false)
                }
            }
            if (perDeviceChanged) {
                val existing = repository.getMeshDevice(next.deviceId)
                val ts = maxOf(now, (existing?.updatedAtMs ?: 0L) + 1L)
                val selfRec = buildSelfDeviceRecord(existing).copy(updatedAtMs = ts)
                repository.upsertMeshDevice(selfRec, triggerSync = false)
                broadcastDeviceUpdate(selfRec)
            }
            pushSyncSnapshotAsync()
            publishLiveMeshDevices()
        }
    }

    /**
     * Edits any device (self OR remote, online OR offline) and syncs via CRDT across the entire mesh!
     */
    fun updateDeviceProfile(
        deviceId: String,
        displayName: String? = null,
        deviceType: String? = null,
        perDeviceSettings: MeshPerDeviceSettings? = null,
        revoked: Boolean? = null
    ): MeshDeviceRecord? {
        val s = settingsStore.current()
        if (deviceId == s.deviceId) {
            if (revoked == true) {
                leaveMeshCleanly()
                return null
            }
            val cleanName = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: s.deviceName
            val cleanType = deviceType?.let { MeshDeviceType.normalizeWire(it) } ?: s.deviceType
            val prunedPriority = if (deviceType != null && cleanType != MeshDeviceType.normalizeWire(s.deviceType)) {
                MeshCrypto.prunePriorityDevicesForDevice(s.priorityDevices, s.deviceId, newDeviceType = cleanType, revoked = false)
            } else {
                s.priorityDevices
            }
            val priorityChanged = MeshCrypto.normalizePriorityDevices(prunedPriority) != MeshCrypto.normalizePriorityDevices(s.priorityDevices)
            if (applyingRemoteSettings.compareAndSet(false, true)) {
                try {
                    settingsStore.update { curr ->
                        var next = curr.copy(
                            deviceName = cleanName,
                            deviceType = cleanType,
                            priorityDevices = if (priorityChanged) prunedPriority else curr.priorityDevices
                        )
                        if (perDeviceSettings != null) {
                            next = next.copy(
                                wakeWordEnabled = perDeviceSettings.wakeWordEnabled,
                                wakeWordModel = runCatching { WakeWordModel.valueOf(perDeviceSettings.wakeWordModel) }.getOrDefault(curr.wakeWordModel),
                                ttsEnabled = perDeviceSettings.ttsEnabled,
                                showOverlayCaptions = perDeviceSettings.showOverlayCaptions,
                                safetyMode = runCatching { com.jarvis.assistant.agent.SafetyMode.valueOf(perDeviceSettings.safetyMode) }.getOrDefault(curr.safetyMode),
                                liveClipboardAutoSync = perDeviceSettings.liveClipboardAutoSync,
                                conversationContinuityEnabled = perDeviceSettings.conversationContinuityEnabled
                            )
                        }
                        next
                    }
                } finally {
                    applyingRemoteSettings.set(false)
                }
            }
            val existing = repository.getMeshDevice(s.deviceId)
            val ts = maxOf(System.currentTimeMillis(), (existing?.updatedAtMs ?: 0L) + 1L)
            val updated = buildSelfDeviceRecord(existing).copy(updatedAtMs = ts)
            repository.upsertMeshDevice(updated, triggerSync = false)
            scope.launch {
                if (priorityChanged) {
                    publishLocalGlobalConfig(settingsStore.current())
                }
                broadcastDeviceUpdate(updated)
                pushSyncSnapshotAsync()
            }
            publishLiveMeshDevices()
            onSettingsRemotelyApplied?.invoke()
            return updated
        }

        val existing = repository.getMeshDevice(deviceId) ?: return null
        val pdsJson = perDeviceSettings?.toJson(existing.perDeviceSettingsJson)?.toString()
        val updated = repository.updateMeshDeviceProfile(
            deviceId = deviceId,
            displayName = displayName,
            deviceType = deviceType,
            perDeviceSettingsJson = pdsJson,
            revoked = revoked,
            triggerSync = false
        ) ?: return null

        val oldType = MeshDeviceType.normalizeWire(existing.deviceType)
        val newType = MeshDeviceType.normalizeWire(updated.deviceType)
        val prunedPriority = when {
            revoked == true -> MeshCrypto.prunePriorityDevicesForDevice(s.priorityDevices, deviceId, revoked = true)
            deviceType != null && newType != oldType -> MeshCrypto.prunePriorityDevicesForDevice(
                s.priorityDevices,
                deviceId,
                newDeviceType = newType,
                revoked = false
            )
            else -> s.priorityDevices
        }
        val priorityChanged = MeshCrypto.normalizePriorityDevices(prunedPriority) != MeshCrypto.normalizePriorityDevices(s.priorityDevices)
        if (priorityChanged) {
            if (applyingRemoteSettings.compareAndSet(false, true)) {
                try {
                    settingsStore.update { it.copy(priorityDevices = prunedPriority) }
                } finally {
                    applyingRemoteSettings.set(false)
                }
            } else {
                settingsStore.update { it.copy(priorityDevices = prunedPriority) }
            }
        }

        scope.launch {
            if (priorityChanged) {
                publishLocalGlobalConfig(settingsStore.current())
            }
            broadcastDeviceUpdate(updated)
            pushSyncSnapshotAsync()
            if (revoked == true) {
                outboundLinks.entries.filter { it.value.peerDeviceId == deviceId }.forEach { (k, v) ->
                    outboundLinks.remove(k)
                    v.close("device_revoked")
                }
                inboundLinks.entries.filter { it.value.peerDeviceId == deviceId }.forEach { (k, v) ->
                    inboundLinks.remove(k)
                    v.close("device_revoked")
                }
                refreshPcLinkState()
            }
            publishLiveMeshDevices()
        }
        return updated
    }

    suspend fun pingDevice(targetDeviceId: String): Result<String> {
        val selfId = settingsStore.current().deviceId
        if (targetDeviceId == selfId) {
            playPhoneLocatorAlarm()
            return Result.success("Ringing this device (${settingsStore.current().effectiveDeviceName()}).")
        }
        val target = _meshDevices.value.firstOrNull { it.deviceId == targetDeviceId }
            ?: return Result.failure(IllegalArgumentException("Device not found in mesh."))
        val outcome = executeActionOnDevice(target, "ring_locator", JSONObject())
        return if (outcome.success) {
            Result.success(outcome.output)
        } else {
            // Also fire best-effort ping_device broadcast for peers that implement ping_device directly
            val pingMsg = wrapEnvelope("ping_device", toDeviceId = targetDeviceId) {
                put("ts_ms", System.currentTimeMillis())
            }
            val sent = sendTargetedOrBroadcast(targetDeviceId, pingMsg)
            if (sent) Result.success("Sent ping signal to ${target.displayName}.")
            else Result.failure(IllegalStateException(outcome.output))
        }
    }

    /**
     * Executes an action on any mesh device: runs locally if targeting Self,
     * else relays over mesh WebSocket (`relay_tool`) or falls back to direct HTTP `POST /action`.
     */
    suspend fun executeActionOnDevice(
        target: MeshDeviceRecord,
        action: String,
        payload: JSONObject = JSONObject()
    ): MeshRelayOutcome {
        val selfId = settingsStore.current().deviceId
        if (target.deviceId == selfId || target.isSelf) {
            return executeLocalMeshAction(action.lowercase(), payload, senderDeviceId = selfId)
        }

        val normAction = action.trim().lowercase()
        val relayTimeoutMs = when (normAction) {
            "run_directive" -> DIRECTIVE_IDLE_TIMEOUT_MS
            "analyze_screen", "look_with_camera", "camera_peek", "beam_screenshot", "receive_file" -> MEDIA_RELAY_TIMEOUT_MS
            else -> RELAY_TIMEOUT_MS
        }
        val links = allActiveLinks()
        if (links.isNotEmpty() && (target.online || links.any { it.peerDeviceId == target.deviceId })) {
            val reqId = "req_${UUID.randomUUID().toString().take(10)}"
            val deferred = CompletableDeferred<MeshRelayOutcome>()
            pendingRelayWaiters[reqId] = deferred
            pendingRelayHeartbeats[reqId] = System.currentTimeMillis()
            if (normAction == "run_directive" || normAction == "invoke_tool") {
                val toolHint = if (normAction == "invoke_tool") {
                    payload.optString("tool_name").ifBlank { payload.optString("value") }.replace('_', ' ').trim()
                } else "Working..."
                _activeRemoteProgress.value = "${target.displayName} · ${toolHint.ifBlank { "Working..." }}"
            }
            val msg = wrapEnvelope("relay_tool", toDeviceId = target.deviceId) {
                put("request_id", reqId)
                put("action", normAction)
                put("payload", payload)
            }
            val sent = sendTargetedOrBroadcast(target.deviceId, msg)
            if (sent) {
                val awaited = try {
                    if (normAction == "run_directive") {
                        awaitRelayWithProgressHeartbeat(
                            reqId = reqId,
                            deferred = deferred,
                            idleTimeoutMs = DIRECTIVE_IDLE_TIMEOUT_MS,
                            hardCapMs = DIRECTIVE_HARD_CAP_MS
                        )
                    } else {
                        withTimeoutOrNull(relayTimeoutMs) { deferred.await() }
                    }
                } finally {
                    pendingRelayWaiters.remove(reqId)
                    pendingRelayHeartbeats.remove(reqId)
                    if (pendingRelayWaiters.isEmpty()) {
                        _activeRemoteProgress.value = ""
                    }
                    if (normAction == "confirm_action") {
                        parseConfirmActionPayload(payload)?.first?.let { cid ->
                            onDismissRemoteConfirmBanner?.invoke(cid)
                        }
                    }
                }
                if (awaited != null) return awaited
                // Never fall through to HTTP POST /action after a directive/action was already transmitted over WS;
                // falling back would double-execute multi-step tasks while the remote device is still working.
                return MeshRelayOutcome(
                    false,
                    "Timed out waiting (${relayTimeoutMs / 1000}s) for ${target.displayName} to finish '$normAction'."
                )
            } else {
                pendingRelayWaiters.remove(reqId)
                pendingRelayHeartbeats.remove(reqId)
                if (pendingRelayWaiters.isEmpty()) {
                    _activeRemoteProgress.value = ""
                }
            }
        }

        // Direct HTTP /action fallback for endpoints that expose HTTP action bridge (Windows, Android host, iPad host)
        val token = settingsStore.current().effectiveMeshToken()
        val endpoints = target.allEndpoints().filterNot { isSelfEndpoint(it) }
        if (token.isNotBlank() && endpoints.isNotEmpty()) {
            val body = JSONObject().put("action", normAction)
            val keys = payload.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k != "action") body.put(k, payload.get(k))
            }
            val httpRes = postHttpActionToEndpoints(endpoints, token, body, target.displayName)
            if (httpRes != null) return httpRes
        }

        return MeshRelayOutcome(
            false,
            "${target.displayName} (${target.deviceType}) is currently offline or unreachable on the mesh."
        )
    }

    private suspend fun awaitRelayWithProgressHeartbeat(
        reqId: String,
        deferred: CompletableDeferred<MeshRelayOutcome>,
        idleTimeoutMs: Long,
        hardCapMs: Long
    ): MeshRelayOutcome? {
        val startMs = System.currentTimeMillis()
        while (true) {
            if (deferred.isCompleted) return deferred.await()
            val now = System.currentTimeMillis()
            val lastBeat = pendingRelayHeartbeats[reqId] ?: startMs
            val remainingIdle = (lastBeat + idleTimeoutMs) - now
            val remainingHard = (startMs + hardCapMs) - now
            val waitMs = minOf(remainingIdle, remainingHard)
            if (waitMs <= 0L) return null
            val res = withTimeoutOrNull(waitMs.coerceAtMost(2_000L)) { deferred.await() }
            if (res != null) return res
        }
    }

    private suspend fun postHttpActionToEndpoints(
        endpoints: List<String>,
        token: String,
        body: JSONObject,
        deviceLabel: String
    ): MeshRelayOutcome? = withContext(Dispatchers.IO) {
        var lastErr: String? = null
        for (base in endpoints) {
            val res = runCatching {
                val req = Request.Builder()
                    .url("${base.trimEnd('/')}/action")
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json")
                    .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                actionHttpClient.newCall(req).execute().use { resp ->
                    val txt = resp.body?.string().orEmpty()
                    val parsed = runCatching { JSONObject(txt) }.getOrNull()
                    if (resp.isSuccessful && parsed?.optBoolean("ok", true) != false) {
                        val msg = parsed?.optString("message").orEmpty()
                            .ifBlank { "Executed '${body.optString("action")}' on $deviceLabel." }
                        MeshRelayOutcome(true, msg, parsed)
                    } else {
                        val err = parsed?.optString("error").orEmpty().ifBlank { txt.take(160) }
                        if (err.startsWith(JarvisOrchestrator.CONFIRMATION_REQUIRED_PREFIX)) {
                            MeshRelayOutcome(false, err, parsed)
                        } else {
                            MeshRelayOutcome(false, "$deviceLabel returned HTTP ${resp.code}: $err", parsed)
                        }
                    }
                }
            }
            if (res.isSuccess) return@withContext res.getOrNull()
            lastErr = res.exceptionOrNull()?.message
        }
        if (lastErr != null) MeshRelayOutcome(false, "Could not reach $deviceLabel: $lastErr") else null
    }

    /**
     * Smart Capability Auto-Routing: locates the best online mesh device advertising [capability].
     */
    fun findDeviceWithCapability(capability: String, includeSelf: Boolean = true): MeshDeviceRecord? =
        findDeviceWithCapability(
            devices = _meshDevices.value,
            capability = capability,
            selfDeviceId = settingsStore.current().deviceId,
            includeSelf = includeSelf
        )

    /**
     * Sends an Intercom / Broadcast message to a mesh target (speaks aloud + chime + notification).
     */
    suspend fun sendIntercom(target: MeshDeviceRecord, message: String): MeshRelayOutcome {
        val clean = message.trim()
        if (clean.isBlank()) return MeshRelayOutcome(false, "Missing intercom message.")
        val s = settingsStore.current()
        val langHint = when (s.languageMode) {
            JarvisLanguageMode.GERMAN_ONLY -> "de"
            else -> "en"
        }
        if (target.deviceId == s.deviceId || target.isSelf) {
            handleLocalIntercom(s.effectiveDeviceName(), clean, langHint)
            return MeshRelayOutcome(true, "Broadcasted intercom locally on ${s.effectiveDeviceName()}.")
        }
        val payload = JSONObject()
            .put("message", clean)
            .put("sender_name", s.effectiveDeviceName())
            .put("language", langHint)
            .put("speak", true)
        val relayRes = executeActionOnDevice(target, "intercom", payload)
        if (relayRes.success) return relayRes

        // Best-effort top-level intercom envelope fallback if peer expects top-level intercom frame
        val env = wrapEnvelope("intercom", toDeviceId = target.deviceId) {
            put("message", clean)
            put("sender_name", s.effectiveDeviceName())
            put("language", langHint)
            put("speak", true)
        }
        return if (sendTargetedOrBroadcast(target.deviceId, env)) {
            MeshRelayOutcome(true, "Sent intercom broadcast to ${target.displayName}.")
        } else {
            relayRes
        }
    }

    /**
     * Universal Stark Drop (up to 25 MB): beams a local Android file to ANY target mesh device via `receive_file`.
     */
    suspend fun sendFileToDevice(
        target: MeshDeviceRecord,
        localFilePath: String,
        openAfter: Boolean = false
    ): MeshRelayOutcome = withContext(Dispatchers.IO) {
        val file = File(localFilePath.trim())
        if (!file.exists() || !file.isFile || !file.canRead()) {
            return@withContext MeshRelayOutcome(false, "Cannot read local file at '$localFilePath'.")
        }
        val size = file.length()
        if (size <= 0L) {
            return@withContext MeshRelayOutcome(false, "File '${file.name}' is empty.")
        }
        if (size > MAX_BEAM_FILE_BYTES) {
            return@withContext MeshRelayOutcome(false, "File '${file.name}' exceeds the 25 MB Stark Drop limit.")
        }
        val bytes = runCatching { file.readBytes() }.getOrElse { err ->
            return@withContext MeshRelayOutcome(false, "Failed reading '${file.name}': ${err.message}")
        }
        val mime = guessMimeType(file.name)
        val b64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val payload = JSONObject()
            .put("filename", sanitizeFilename(file.name))
            .put("mime_type", mime)
            .put("data_b64", b64)
            .put("open_after", openAfter)
        executeActionOnDevice(target, "receive_file", payload)
    }

    /**
     * Pauses local Android media playback via AudioManager media key dispatch.
     */
    fun pauseLocalMedia(): Boolean = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)
        val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)
        am.dispatchMediaKeyEvent(down)
        am.dispatchMediaKeyEvent(up)
        true
    }.getOrDefault(false)

    /**
     * Cross-Device Media & Tab Handoff: pauses local playback (if requested) and hands off a URL/media link to [target].
     */
    suspend fun handoffMediaToDevice(
        target: MeshDeviceRecord,
        explicitUrl: String? = null,
        pauseLocal: Boolean = true
    ): MeshRelayOutcome {
        var resolvedUrl = explicitUrl?.trim().orEmpty()
        if (resolvedUrl.isBlank()) {
            // Try reading a URL from local clipboard as fallback
            val clipText = withContext(Dispatchers.Main) {
                runCatching {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = cm.primaryClip
                    if (clip != null && clip.itemCount > 0) {
                        clip.getItemAt(0).coerceToText(context)?.toString()?.trim().orEmpty()
                    } else ""
                }.getOrDefault("")
            }
            if (clipText.startsWith("http://", ignoreCase = true) || clipText.startsWith("https://", ignoreCase = true)) {
                resolvedUrl = clipText
            }
        }
        if (pauseLocal) {
            pauseLocalMedia()
        }
        if (resolvedUrl.isBlank()) {
            return MeshRelayOutcome(
                false,
                "No media/page URL was provided (and no URL found on clipboard) to hand off to ${target.displayName}."
            )
        }
        val payload = JSONObject()
            .put("url", resolvedUrl)
            .put("value", resolvedUrl)
        val handoffRes = executeActionOnDevice(target, "media_handoff", payload)
        if (handoffRes.success) return handoffRes
        return executeActionOnDevice(target, "open_url", payload)
    }

    /**
     * Conversation Continuity ("Follow Me"): appends latest completed turn to rolling 8-turn encrypted tail
     * and syncs across all mesh devices when `conversationContinuityEnabled == true`.
     */
    fun recordCompletedTurn(userText: String, assistantReply: String) {
        val s = settingsStore.current()
        if (!s.conversationContinuityEnabled || s.meshSecret.isBlank()) return
        val uClean = userText.trim()
        val aClean = assistantReply.trim()
        if (uClean.isBlank() && aClean.isBlank()) return

        scope.launch {
            val now = System.currentTimeMillis()
            val selfName = s.effectiveDeviceName()
            val newTurns = buildList {
                if (uClean.isNotBlank()) add(ConversationTurn("user", uClean.take(360), now, selfName))
                if (aClean.isNotBlank()) add(ConversationTurn("assistant", aClean.take(360), now + 1L, selfName))
            }
            val merged = synchronized(conversationLock) {
                val updated = MeshCrypto.mergeConversationTurns(cachedConversationTurns, newTurns, maxTurns = 8)
                cachedConversationTurns.clear()
                cachedConversationTurns.addAll(updated)
                cachedConversationTailUpdatedAtMs = maxOf(now + 1L, cachedConversationTailUpdatedAtMs + 1L)
                updated to cachedConversationTailUpdatedAtMs
            }
            val encrypted = MeshCrypto.encryptConversationTail(s.meshSecret, merged.first, updatedAtMs = merged.second)
            if (encrypted != null) {
                repository.upsertConversationTailConfig(encrypted, triggerSync = false)
                pushSyncSnapshotAsync()
            }
        }
    }

    /**
     * Returns recent cross-device conversation turns (within 30 minutes) when another mesh device
     * was active recently and `conversationContinuityEnabled` is enabled.
     */
    fun getRecentCrossDeviceContext(windowMs: Long = CONVERSATION_CONTINUITY_WINDOW_MS): List<ConversationTurn> {
        val s = settingsStore.current()
        if (!s.conversationContinuityEnabled) return emptyList()
        val selfName = s.effectiveDeviceName()
        val cutoff = System.currentTimeMillis() - windowMs
        return synchronized(conversationLock) {
            val recent = cachedConversationTurns.filter { it.tsMs >= cutoff }
            val hasRemoteTurn = recent.any { !it.deviceName.equals(selfName, ignoreCase = true) }
            if (hasRemoteTurn) recent.takeLast(8) else emptyList()
        }
    }

    private fun loadPersistedConversationTail() {
        val s = settingsStore.current()
        if (s.meshSecret.isBlank()) return
        val stored = repository.getConversationTailConfig() ?: return
        applyRemoteConversationTail(stored)
    }

    private fun applyRemoteConversationTail(remoteTail: MeshGlobalConfigRecord) {
        val s = settingsStore.current()
        if (s.meshSecret.isBlank() || !remoteTail.isValid()) return
        val turns = MeshCrypto.decryptConversationTail(s.meshSecret, remoteTail) ?: return
        synchronized(conversationLock) {
            if (remoteTail.updatedAtMs < cachedConversationTailUpdatedAtMs) return
            val merged = MeshCrypto.mergeConversationTurns(cachedConversationTurns, turns, maxTurns = 8)
            cachedConversationTurns.clear()
            cachedConversationTurns.addAll(merged)
            cachedConversationTailUpdatedAtMs = remoteTail.updatedAtMs
        }
    }

    /**
     * <65ms Smart N-Way Wake Arbitration across all connected mesh devices.
     * Collects ALL wake_claim frames arriving during the 65ms window and runs deterministic N-way ranking.
     */
    suspend fun arbitratePhoneWake(peakRms: Float, screenUnlocked: Boolean): Boolean {
        if (allActiveLinks().isEmpty()) return true
        val s = settingsStore.current()
        val now = System.currentTimeMillis()
        val local = WakeClaim(
            device = "phone",
            peakRms = peakRms,
            screenUnlocked = screenUnlocked,
            userActiveLast30s = screenUnlocked,
            tsMs = now,
            deviceId = s.deviceId
        )
        val payload = wrapEnvelope("wake_claim", toDeviceId = "*") {
            put("device", local.device)
            put("device_id", s.deviceId)
            put("peak_rms", local.peakRms.toDouble())
            put("screen_unlocked", local.screenUnlocked)
            put("user_active_last30s", local.userActiveLast30s)
            put("ts_ms", local.tsMs)
        }
        broadcastToAllLinks(payload)

        // Collect all peer wake claims over the full 65ms arbitration window (N-way arbitration)
        delay(ARBITRATION_WINDOW_MS)

        val windowStart = now - 350L
        val peerClaims = recentWakeClaims.filter { claim ->
            claim.tsMs >= windowStart && claim.deviceId != s.deviceId
        }
        // Prune stale wake claims
        recentWakeClaims.removeAll { it.tsMs < windowStart }

        if (peerClaims.isEmpty()) return true
        val allClaims = listOf(local) + peerClaims
        val winner = MeshWakeArbitrator.resolveWinnerMany(allClaims)
        Log.i(TAG, "N-Way wake arbitration (${allClaims.size} devices): winner=$winner (self=${s.deviceId}, localRms=$peakRms)")
        return winner == s.deviceId || winner == "phone"
    }

    /**
     * Parses BOTH `jarvis-mesh://v2?...` AND legacy `jarvis-pair://v1?...` QR URIs,
     * performs bidirectional AES-256-GCM bootstrap (pushing local keys/snapshot AND importing returned
     * `pc_bootstrap` mesh_id, mesh_secret, mesh_token, settings, and CRDT snapshot), and connects to the mesh.
     */
    suspend fun pairFromQrUri(rawUri: String, syncSecretsAndData: Boolean): Result<String> = withContext(Dispatchers.IO) {
        val parsed = parsePairingUri(rawUri)
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid J.A.R.V.I.S. Mesh QR code."))

        val peerDisplayLabel = parsed.displayName.ifBlank { parsed.mdnsHost.ifBlank { parsed.host } }
        _state.value = _state.value.copy(isPairing = true, pairingStatus = "Connecting to $peerDisplayLabel...")

        if (applyingRemoteSettings.compareAndSet(false, true)) {
            try {
                settingsStore.update { curr ->
                    curr.copy(
                        pcBridgeUrl = parsed.baseUrl,
                        pcBridgeToken = parsed.token,
                        meshId = parsed.meshId.ifBlank { curr.meshId }
                    )
                }
            } finally {
                applyingRemoteSettings.set(false)
            }
        }
        discoveredBaseUrl = parsed.baseUrl

        val candidateBases = listOfNotNull(
            parsed.baseUrl.takeIf { it.isNotBlank() },
            parsed.vpnBaseUrl.takeIf { it.isNotBlank() }
        ).distinct()
        var activeEndpoint = parsed.baseUrl

        var summary = "Linked to $peerDisplayLabel"
        if (parsed.ephemeralKeyB64.isNotBlank() && (syncSecretsAndData || parsed.isMeshV2)) {
            _state.value = _state.value.copy(pairingStatus = "Exchanging encrypted mesh credentials...")
            ensureSelfDeviceRegistered(triggerSync = false)
            val s = settingsStore.current()
            val selfRec = buildSelfDeviceRecord(repository.getMeshDevice(s.deviceId))

            val bundle = JSONObject().apply {
                put("device_id", s.deviceId)
                put("device_name", s.effectiveDeviceName())
                put("display_name", s.effectiveDeviceName())
                put("device_type", s.deviceType)
                put("platform", "android")
                put("capabilities", JSONArray(selfRec.capabilities))
                put("lan_urls", JSONArray(selfRec.lanUrls))
                put("vpn_urls", JSONArray(selfRec.vpnUrls))
                put("mesh_id", parsed.meshId.ifBlank { s.meshId })
                put("mesh_secret", s.meshSecret)
                put("mesh_token", parsed.token)
                if (syncSecretsAndData) {
                    if (s.geminiApiKey.isNotBlank()) put("gemini_api_key", s.geminiApiKey)
                    put("provider", s.provider.name)
                    put("gemini_model", s.geminiModel)
                    if (s.openAiApiKey.isNotBlank()) put("open_ai_api_key", s.openAiApiKey)
                    if (s.openAiBaseUrl.isNotBlank()) put("open_ai_base_url", s.openAiBaseUrl)
                    if (s.openAiModel.isNotBlank()) put("open_ai_model", s.openAiModel)
                    put("voice_profile", s.voiceProfile.name)
                    put("voice_profile_en", s.voiceProfileEn.name)
                    put("voice_profile_de", s.voiceProfileDe.name)
                    put("hud_color_theme", s.hudColorTheme.name)
                    put("persona_style", s.personaStyle.name)
                    put("language_mode", s.languageMode.name)
                    put("user_title", s.userTitle)
                    put("wake_word_model", s.wakeWordModel.name)
                    put("voiceprint_lock_enabled", s.voiceprintLockEnabled)
                    put("voiceprint_sensitivity", s.voiceprintSensitivity.name)
                    if (s.enrolledVoiceprintsJson.isNotBlank()) {
                        put("enrolled_voiceprints_json", s.enrolledVoiceprintsJson)
                    }
                    if (s.homeAssistantUrl.isNotBlank()) put("home_assistant_url", s.homeAssistantUrl)
                    if (s.homeAssistantToken.isNotBlank()) put("home_assistant_token", s.homeAssistantToken)
                    if (s.alexaVoiceMonkeyToken.isNotBlank()) put("alexa_voice_monkey_token", s.alexaVoiceMonkeyToken)
                    if (s.alexaDefaultDevice.isNotBlank()) put("alexa_default_device", s.alexaDefaultDevice)
                    if (s.alexaWebhookUrl.isNotBlank()) put("alexa_webhook_url", s.alexaWebhookUrl)
                    if (s.customSystemNotes.isNotBlank()) put("custom_system_notes", s.customSystemNotes)
                    put("max_agent_steps", s.maxAgentSteps.coerceIn(2, 50))
                    put("cost_currency", s.costCurrency.code)
                    if (s.googleClientId.isNotBlank()) put("google_client_id", s.googleClientId)
                    if (s.googleClientSecret.isNotBlank()) put("google_client_secret", s.googleClientSecret)
                    if (s.googleRefreshToken.isNotBlank()) put("google_refresh_token", s.googleRefreshToken)
                    if (s.googleAccountEmail.isNotBlank()) put("google_account_email", s.googleAccountEmail)
                    put("google_notes_drive_sync_enabled", s.googleNotesDriveSyncEnabled)
                    put("google_workspace_enterprise_keep", s.googleWorkspaceEnterpriseKeep)
                    if (s.spotifyClientId.isNotBlank()) put("spotify_client_id", s.spotifyClientId)
                    if (s.spotifyRefreshToken.isNotBlank()) put("spotify_refresh_token", s.spotifyRefreshToken)
                    if (s.spotifyAccountName.isNotBlank()) put("spotify_account_name", s.spotifyAccountName)
                    if (s.spotifyProductTier.isNotBlank()) put("spotify_product_tier", s.spotifyProductTier)
                }
                put("sync_snapshot", repository.exportSyncSnapshot(meshId = parsed.meshId.ifBlank { s.meshId }))
            }

            val encrypted = encryptBootstrapBundle(parsed.ephemeralKeyB64, bundle)
            val bodyJson = JSONObject()
                .put("iv", encrypted.first)
                .put("ciphertext", encrypted.second)
                .toString()

            var respText: String? = null
            var lastError: Throwable? = null
            for (base in candidateBases) {
                val req = Request.Builder()
                    .url("$base/pair/bootstrap")
                    .header("Authorization", "Bearer ${parsed.token}")
                    .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                val attempt = runCatching {
                    httpClient.newCall(req).execute().use { resp ->
                        val txt = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            throw IllegalStateException("HTTP ${resp.code}: ${txt.take(140)}")
                        }
                        txt
                    }
                }
                if (attempt.isSuccess) {
                    activeEndpoint = base
                    respText = attempt.getOrNull()
                    break
                } else {
                    lastError = attempt.exceptionOrNull()
                }
            }

            if (respText == null) {
                val err = lastError?.message ?: "Bootstrap transfer failed"
                _state.value = _state.value.copy(isPairing = false, pairingStatus = "Linked URL, bootstrap error: $err")
                reconnectNow()
                return@withContext Result.failure(IllegalStateException(err))
            }

            // Decrypt bidirectional `pc_bootstrap` response if present (mesh_id, mesh_secret, settings, CRDT snapshot)
            val respObj = runCatching { JSONObject(respText) }.getOrNull()
            val pcBootstrapEnc = respObj?.optJSONObject("pc_bootstrap")
            if (pcBootstrapEnc != null) {
                val bIv = pcBootstrapEnc.optString("iv").trim()
                val bCt = pcBootstrapEnc.optString("ciphertext").trim()
                val remoteBundle = MeshCrypto.decryptAesGcm(parsed.ephemeralKeyB64, bIv, bCt)
                if (remoteBundle != null) {
                    applyDecryptedPeerBootstrap(remoteBundle, adoptMeshCredentials = true)
                }
            }
            summary = "Joined mesh via $peerDisplayLabel"
        }

        // Upsert host peer from QR metadata so it appears immediately in Mesh Devices
        val hostDevId = parsed.pcId.ifBlank { "dev_host_${parsed.host.hashCode().toUInt().toString(16).take(8)}" }
        if (hostDevId != settingsStore.current().deviceId) {
            val now = System.currentTimeMillis()
            val existingPeer = repository.getMeshDevice(hostDevId)
            val lanList = buildList {
                if (activeEndpoint.isNotBlank() && activeEndpoint == parsed.baseUrl) add(parsed.baseUrl)
                else if (parsed.baseUrl.isNotBlank()) add(parsed.baseUrl)
                existingPeer?.lanUrls?.forEach { if (it !in this) add(it) }
            }
            val vpnList = buildList {
                if (parsed.vpnBaseUrl.isNotBlank()) add(parsed.vpnBaseUrl)
                existingPeer?.vpnUrls?.forEach { if (it !in this) add(it) }
            }
            val inferredPlatform = parsed.platform.ifBlank { "windows" }
            val inferredType = parsed.deviceType.ifBlank {
                if (inferredPlatform == "windows") MeshDeviceType.DESKTOP.wireValue else MeshDeviceType.OTHER.wireValue
            }
            val hostRecord = (existingPeer ?: MeshDeviceRecord(
                deviceId = hostDevId,
                displayName = peerDisplayLabel,
                deviceType = MeshDeviceType.normalizeWire(inferredType),
                platform = inferredPlatform,
                updatedAtMs = now
            )).copy(
                lanUrls = lanList,
                vpnUrls = vpnList,
                lastSeenMs = now
            )
            repository.upsertMeshDevice(hostRecord, triggerSync = false)
        }

        _state.value = _state.value.copy(isPairing = false, pairingStatus = summary, pcEndpoint = activeEndpoint)
        publishLiveMeshDevices()
        reconnectNow()
        Result.success(summary)
    }

    private fun applyDecryptedPeerBootstrap(remoteBundle: JSONObject, adoptMeshCredentials: Boolean) {
        val remoteMeshId = remoteBundle.optString("mesh_id").trim()
        val remoteMeshSecret = remoteBundle.optString("mesh_secret").trim()
        val remoteMeshToken = remoteBundle.optString("mesh_token").trim()
            .ifBlank { remoteBundle.optString("pc_bridge_token").trim() }

        if (applyingRemoteSettings.compareAndSet(false, true)) {
            try {
                settingsStore.update { curr ->
                    var next = curr
                    if (adoptMeshCredentials) {
                        if (remoteMeshId.isNotBlank()) next = next.copy(meshId = remoteMeshId)
                        if (remoteMeshSecret.isNotBlank()) next = next.copy(meshSecret = remoteMeshSecret)
                        if (remoteMeshToken.isNotBlank()) next = next.copy(pcBridgeToken = remoteMeshToken)
                    }
                    // Import cloud keys & shared settings when local values are empty OR remote explicitly provides them
                    val rProvider = remoteBundle.optString("provider").trim()
                    if (rProvider.isNotBlank() && next.geminiApiKey.isBlank() && next.openAiApiKey.isBlank()) {
                        runCatching { AiProvider.valueOf(rProvider.uppercase()) }.getOrNull()?.let {
                            next = next.copy(provider = it)
                        }
                    }
                    val rGemKey = remoteBundle.optString("gemini_api_key").trim()
                    if (rGemKey.isNotBlank() && next.geminiApiKey.isBlank()) {
                        next = next.copy(geminiApiKey = rGemKey)
                    }
                    val rGemModel = remoteBundle.optString("gemini_model").trim()
                    if (rGemModel.isNotBlank() && next.geminiApiKey.isNotBlank() && curr.geminiApiKey.isBlank()) {
                        next = next.copy(geminiModel = rGemModel)
                    }
                    val rOaiKey = remoteBundle.optString("open_ai_api_key").trim()
                    if (rOaiKey.isNotBlank() && next.openAiApiKey.isBlank()) {
                        next = next.copy(openAiApiKey = rOaiKey)
                    }
                    val rOaiUrl = remoteBundle.optString("open_ai_base_url").trim()
                    if (rOaiUrl.isNotBlank() && curr.openAiApiKey.isBlank()) {
                        next = next.copy(openAiBaseUrl = rOaiUrl)
                    }
                    val rOaiModel = remoteBundle.optString("open_ai_model").trim()
                    if (rOaiModel.isNotBlank() && curr.openAiApiKey.isBlank()) {
                        next = next.copy(openAiModel = rOaiModel)
                    }
                    val rHaUrl = remoteBundle.optString("home_assistant_url").trim()
                    if (rHaUrl.isNotBlank() && next.homeAssistantUrl.isBlank()) {
                        next = next.copy(homeAssistantUrl = rHaUrl)
                    }
                    val rHaTok = remoteBundle.optString("home_assistant_token").trim()
                    if (rHaTok.isNotBlank() && next.homeAssistantToken.isBlank()) {
                        next = next.copy(homeAssistantToken = rHaTok)
                    }
                    val rAlexaTok = remoteBundle.optString("alexa_voice_monkey_token").trim()
                    if (rAlexaTok.isNotBlank() && next.alexaVoiceMonkeyToken.isBlank()) {
                        next = next.copy(alexaVoiceMonkeyToken = rAlexaTok)
                    }
                    val rAlexaDev = remoteBundle.optString("alexa_default_device").trim()
                    if (rAlexaDev.isNotBlank() && next.alexaDefaultDevice.isBlank()) {
                        next = next.copy(alexaDefaultDevice = rAlexaDev)
                    }
                    val rAlexaHook = remoteBundle.optString("alexa_webhook_url").trim()
                    if (rAlexaHook.isNotBlank() && next.alexaWebhookUrl.isBlank()) {
                        next = next.copy(alexaWebhookUrl = rAlexaHook)
                    }
                    val rGoogleCid = remoteBundle.optString("google_client_id").trim()
                    if (rGoogleCid.isNotBlank() && next.googleClientId.isBlank()) {
                        next = next.copy(googleClientId = rGoogleCid)
                    }
                    val rGoogleSecret = remoteBundle.optString("google_client_secret").trim()
                    if (rGoogleSecret.isNotBlank() && next.googleClientSecret.isBlank()) {
                        next = next.copy(googleClientSecret = rGoogleSecret)
                    }
                    val rGoogleRefresh = remoteBundle.optString("google_refresh_token").trim()
                    if (rGoogleRefresh.isNotBlank() && next.googleRefreshToken.isBlank()) {
                        next = next.copy(googleRefreshToken = rGoogleRefresh)
                    }
                    val rGoogleEmail = remoteBundle.optString("google_account_email").trim()
                    if (rGoogleEmail.isNotBlank() && next.googleAccountEmail.isBlank()) {
                        next = next.copy(googleAccountEmail = rGoogleEmail)
                    }
                    if (remoteBundle.has("google_notes_drive_sync_enabled") && !remoteBundle.isNull("google_notes_drive_sync_enabled")) {
                        next = next.copy(googleNotesDriveSyncEnabled = remoteBundle.optBoolean("google_notes_drive_sync_enabled", next.googleNotesDriveSyncEnabled))
                    }
                    if (remoteBundle.has("google_workspace_enterprise_keep") && !remoteBundle.isNull("google_workspace_enterprise_keep")) {
                        next = next.copy(googleWorkspaceEnterpriseKeep = remoteBundle.optBoolean("google_workspace_enterprise_keep", next.googleWorkspaceEnterpriseKeep))
                    }
                    val rSpotifyCid = remoteBundle.optString("spotify_client_id").trim()
                    if (rSpotifyCid.isNotBlank() && next.spotifyClientId.isBlank()) {
                        next = next.copy(spotifyClientId = rSpotifyCid)
                    }
                    val rSpotifyRefresh = remoteBundle.optString("spotify_refresh_token").trim()
                    if (rSpotifyRefresh.isNotBlank() && next.spotifyRefreshToken.isBlank()) {
                        next = next.copy(spotifyRefreshToken = rSpotifyRefresh)
                    }
                    val rSpotifyName = remoteBundle.optString("spotify_account_name").trim()
                    if (rSpotifyName.isNotBlank() && next.spotifyAccountName.isBlank()) {
                        next = next.copy(spotifyAccountName = rSpotifyName)
                    }
                    val rSpotifyTier = remoteBundle.optString("spotify_product_tier").trim()
                    if (rSpotifyTier.isNotBlank() && next.spotifyProductTier.isBlank()) {
                        next = next.copy(spotifyProductTier = rSpotifyTier)
                    }
                    val rVp = remoteBundle.optString("enrolled_voiceprints_json").trim()
                    if (rVp.isNotBlank() && next.enrolledVoiceprintsJson.isBlank()) {
                        next = next.copy(enrolledVoiceprintsJson = rVp)
                    }
                    if (curr.geminiApiKey.isBlank()) {
                        remoteBundle.optString("voice_profile").trim().takeIf { it.isNotEmpty() }?.let { raw ->
                            JarvisVoiceProfile.entries.firstOrNull {
                                it.name.equals(raw, ignoreCase = true) || it.geminiVoiceName.equals(raw, ignoreCase = true)
                            }?.let {
                                next = next.copy(
                                    voiceProfile = it,
                                    voiceProfileEn = it,
                                    voiceProfileDe = it
                                )
                            }
                        }
                        remoteBundle.optString("voice_profile_en").trim().takeIf { it.isNotEmpty() }?.let { raw ->
                            JarvisVoiceProfile.entries.firstOrNull {
                                it.name.equals(raw, ignoreCase = true) || it.geminiVoiceName.equals(raw, ignoreCase = true)
                            }?.let { next = next.copy(voiceProfileEn = it) }
                        }
                        remoteBundle.optString("voice_profile_de").trim().takeIf { it.isNotEmpty() }?.let { raw ->
                            JarvisVoiceProfile.entries.firstOrNull {
                                it.name.equals(raw, ignoreCase = true) || it.geminiVoiceName.equals(raw, ignoreCase = true)
                            }?.let { next = next.copy(voiceProfileDe = it) }
                        }
                        remoteBundle.optString("persona_style").trim().takeIf { it.isNotEmpty() }?.let { raw ->
                            runCatching { PersonaStyle.valueOf(raw.uppercase()) }.getOrNull()?.let {
                                next = next.copy(personaStyle = it)
                            }
                        }
                        remoteBundle.optString("language_mode").trim().takeIf { it.isNotEmpty() }?.let { raw ->
                            runCatching { JarvisLanguageMode.valueOf(raw.uppercase()) }.getOrNull()?.let {
                                next = next.copy(languageMode = it)
                            }
                        }
                        remoteBundle.optString("hud_color_theme").trim().takeIf { it.isNotEmpty() }?.let { raw ->
                            next = next.copy(hudColorTheme = HudColorTheme.fromStored(raw))
                        }
                        remoteBundle.optString("user_title").trim().takeIf { it.isNotEmpty() }?.let {
                            next = next.copy(userTitle = it)
                        }
                        remoteBundle.optString("custom_system_notes").takeIf { it.isNotBlank() && next.customSystemNotes.isBlank() }?.let {
                            next = next.copy(customSystemNotes = it)
                        }
                        if (remoteBundle.has("max_agent_steps") && !remoteBundle.isNull("max_agent_steps")) {
                            next = next.copy(maxAgentSteps = remoteBundle.optInt("max_agent_steps", next.maxAgentSteps).coerceIn(2, 50))
                        }
                        remoteBundle.optString("cost_currency").trim().takeIf { it.isNotEmpty() }?.let { raw ->
                            next = next.copy(costCurrency = CostCurrency.fromCode(raw))
                        }
                    }
                    next
                }
            } finally {
                applyingRemoteSettings.set(false)
            }
        }

        // Upsert joining/host peer record if included at top level
        val peerDevId = remoteBundle.optString("device_id").trim()
        val selfId = settingsStore.current().deviceId
        if (peerDevId.isNotBlank() && peerDevId != selfId) {
            val now = System.currentTimeMillis()
            val peerRec = MeshDeviceRecord(
                deviceId = peerDevId,
                displayName = remoteBundle.optString("display_name").ifBlank {
                    remoteBundle.optString("device_name", peerDevId)
                }.trim(),
                deviceType = MeshDeviceType.normalizeWire(remoteBundle.optString("device_type", "other")),
                platform = remoteBundle.optString("platform", "android").trim().lowercase(),
                capabilities = MeshDeviceRecord.jsonArrayToStrings(remoteBundle.optJSONArray("capabilities")),
                lanUrls = MeshDeviceRecord.jsonArrayToStrings(remoteBundle.optJSONArray("lan_urls")),
                vpnUrls = MeshDeviceRecord.jsonArrayToStrings(remoteBundle.optJSONArray("vpn_urls")),
                lastSeenMs = now,
                updatedAtMs = now
            )
            repository.upsertMeshDevice(peerRec, triggerSync = false)
        }

        val currentMeshId = settingsStore.current().meshId
        repository.setActiveMeshId(currentMeshId)
        val snap = remoteBundle.optJSONObject("sync_snapshot")
        if (snap != null) {
            val changed = repository.mergeSyncSnapshot(
                payload = snap,
                selfDeviceId = settingsStore.current().deviceId,
                activeMeshId = currentMeshId
            )
            if (changed > 0) {
                runCatching { ReminderScheduler.rescheduleAllActive(context, repository) }
            }
        }
        onSettingsRemotelyApplied?.invoke()
    }

    private suspend fun handleInboundPairBootstrap(peerBundle: JSONObject): JSONObject {
        // Ensure our node has an active mesh token saved when onboarding a peer
        val sBefore = settingsStore.current()
        if (sBefore.pcBridgeToken.isBlank()) {
            if (applyingRemoteSettings.compareAndSet(false, true)) {
                try {
                    settingsStore.update { it.copy(pcBridgeToken = it.effectiveMeshToken()) }
                } finally {
                    applyingRemoteSettings.set(false)
                }
            }
        }

        applyDecryptedPeerBootstrap(peerBundle, adoptMeshCredentials = false)
        ensureSelfDeviceRegistered(triggerSync = false)

        val s = settingsStore.current()
        if (repository.getMeshGlobalConfig() == null && s.meshSecret.isNotBlank()) {
            val ts = maxOf(System.currentTimeMillis(), s.meshGlobalConfigUpdatedAtMs)
            MeshCrypto.encryptGlobalConfig(s, ts)?.let {
                repository.upsertMeshGlobalConfig(it, triggerSync = false)
            }
        }

        val selfRec = buildSelfDeviceRecord(repository.getMeshDevice(s.deviceId))
        val response = MeshCrypto.buildGlobalConfigPlaintext(s).apply {
            put("mesh_id", s.meshId)
            put("mesh_secret", s.meshSecret)
            put("mesh_token", s.effectiveMeshToken())
            put("device_id", s.deviceId)
            put("display_name", s.effectiveDeviceName())
            put("device_type", s.deviceType)
            put("platform", "android")
            put("capabilities", JSONArray(selfRec.capabilities))
            put("lan_urls", JSONArray(selfRec.lanUrls))
            put("vpn_urls", JSONArray(selfRec.vpnUrls))
            if (s.enrolledVoiceprintsJson.isNotBlank()) {
                put("enrolled_voiceprints_json", s.enrolledVoiceprintsJson)
            }
            put("sync_snapshot", repository.exportSyncSnapshot(meshId = s.meshId))
        }

        scope.launch {
            publishLiveMeshDevices()
            pushSyncSnapshotAsync()
        }
        return response
    }

    private suspend fun handleInboundHttpAction(body: JSONObject): Pair<Boolean, JSONObject> {
        val action = body.optString("action").trim().lowercase()
        if (action.isBlank()) {
            return false to JSONObject().put("ok", false).put("error", "Missing action")
        }
        val outcome = executeLocalMeshAction(
            action = action,
            payload = body,
            senderDeviceId = body.optString("from_device_id"),
            requestId = body.optString("request_id")
        )
        val resp = JSONObject()
            .put("ok", outcome.success)
            .put("message", outcome.output)
        if (!outcome.success) resp.put("error", outcome.output)
        outcome.data?.let { resp.put("data", it) }
        return outcome.success to resp
    }

    private fun buildHealthPayload(): JSONObject {
        val s = settingsStore.current()
        return JSONObject()
            .put("ok", true)
            .put("status", "ok")
            .put("protocol", "5.0.0")
            .put("device_id", s.deviceId)
            .put("mesh_id", s.meshId)
            .put("display_name", s.effectiveDeviceName())
            .put("device_type", s.deviceType)
            .put("platform", "android")
            .put("port", hostServer.listeningPort)
            .put("app_version", BuildConfig.VERSION_NAME)
    }

    private fun handleInboundWsConnected(session: AndroidMeshHostServer.InboundMeshSession) {
        val link = InboundWsLink(session)
        inboundLinks[session.sessionId] = link
        Log.i(TAG, "Inbound mesh peer connected from ${session.remoteAddress} (${session.sessionId})")
        sendHelloAndSync(link)
        refreshPcLinkState()
        publishLiveMeshDevices()
    }

    private suspend fun handleInboundWsMessage(session: AndroidMeshHostServer.InboundMeshSession, text: String) {
        val link = inboundLinks[session.sessionId] ?: return
        handleIncomingMeshMessage(link, text)
    }

    private fun handleInboundWsClosed(session: AndroidMeshHostServer.InboundMeshSession) {
        inboundLinks.remove(session.sessionId)
        Log.d(TAG, "Inbound mesh peer disconnected (${session.sessionId})")
        refreshPcLinkState()
        publishLiveMeshDevices()
    }

    private fun connectMissingMeshPeers() {
        val s = settingsStore.current()
        val token = s.pcBridgeToken.trim()
        val knownPeers = repository.listMeshDevices(includeRevoked = false)
            .filter { it.deviceId != s.deviceId }

        if (token.isBlank() && knownPeers.isEmpty()) return
        val effectiveTok = token.ifBlank { s.meshSecret.trim() }
        if (effectiveTok.isBlank()) return

        val connectedPeerIds = allActiveLinks().mapNotNull { it.peerDeviceId }.toSet()
        val activeMdns = discoveredEndpoints.keys.toList()

        // 1. Connect to all non-revoked mesh peers using Seamless LAN + Tailscale Roaming priority:
        //    mDNS-resolved LAN -> stored lan_urls -> stored vpn_urls (100.64.0.0/10)
        for (peer in knownPeers) {
            if (peer.deviceId in connectedPeerIds) continue
            val mdnsMatch = activeMdns.filter { ep -> ep in peer.lanUrls }
            val prioritized = MeshNetworkInfo.prioritizeEndpoints(mdnsMatch, peer.lanUrls, peer.vpnUrls)
                .filterNot { isSelfEndpoint(it) }
            val endpoint = prioritized.firstOrNull { !outboundLinks.containsKey(it) } ?: continue
            connectOutboundWebSocket(endpoint, effectiveTok, expectedPeerId = peer.deviceId, useLegacyPath = false)
        }

        // 2. Connect to legacy saved pcBridgeUrl if not already covered
        val savedUrl = s.pcBridgeUrl.trim().trimEnd('/')
        if (savedUrl.isNotBlank() && !isSelfEndpoint(savedUrl) && !outboundLinks.containsKey(savedUrl)) {
            val alreadyLinkedToUrl = outboundLinks.values.any { it.endpointUrl == savedUrl && it.isOpen() }
            if (!alreadyLinkedToUrl) {
                connectOutboundWebSocket(savedUrl, effectiveTok, expectedPeerId = null, useLegacyPath = false)
            }
        }

        // 3. Connect to freshly mDNS-discovered endpoints when already part of a mesh
        val now = System.currentTimeMillis()
        for ((ep, seenAt) in discoveredEndpoints.entries) {
            if (now - seenAt > 180_000L) {
                discoveredEndpoints.remove(ep)
                continue
            }
            if (isSelfEndpoint(ep) || outboundLinks.containsKey(ep)) continue
            connectOutboundWebSocket(ep, effectiveTok, expectedPeerId = null, useLegacyPath = false)
        }
    }

    private fun isSelfEndpoint(baseUrl: String): Boolean {
        val port = hostServer.listeningPort
        if (port <= 0) return false
        val cleaned = baseUrl.trim().trimEnd('/').lowercase()
        val addrs = MeshNetworkInfo.detectLocalAddresses()
        val ownIps = (addrs.lanIps + addrs.vpnIps + listOf("127.0.0.1", "localhost")).toSet()
        return ownIps.any { ip -> cleaned == "http://$ip:$port" || cleaned == "https://$ip:$port" }
    }

    private fun connectOutboundWebSocket(
        baseUrl: String,
        token: String,
        expectedPeerId: String?,
        useLegacyPath: Boolean,
        bypassBackoff: Boolean = false
    ) {
        val normalized = baseUrl.trim().trimEnd('/')
        if (normalized.isBlank() || isSelfEndpoint(normalized)) return
        if (!bypassBackoff && !endpointBackoff.shouldAttempt(normalized)) return

        val wsBase = normalized
            .replaceFirst("https://", "wss://", ignoreCase = true)
            .replaceFirst("http://", "ws://", ignoreCase = true)
        val path = if (useLegacyPath) "/ws/phone" else "/ws/mesh"
        val encodedTok = java.net.URLEncoder.encode(token, StandardCharsets.UTF_8.name())
        val wsUrl = "$wsBase$path?token=$encodedTok"

        val link = OutboundWsLink(
            linkId = "out_${UUID.randomUUID().toString().take(8)}",
            endpointUrl = normalized,
            peerDeviceId = expectedPeerId,
            usedLegacyPath = useLegacyPath
        )
        val prev = outboundLinks.put(normalized, link)
        prev?.close("replaced")

        val req = Request.Builder()
            .url(wsUrl)
            .header("Authorization", "Bearer $token")
            .build()

        val ws = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                link.socket = ws
                link.open = true
                endpointBackoff.recordSuccess(normalized)
                Log.i(TAG, "Connected to J.A.R.V.I.S. mesh peer at $normalized ($path)")
                sendHelloAndSync(link)
                refreshPcLinkState()
                publishLiveMeshDevices()
            }

            override fun onMessage(ws: WebSocket, text: String) {
                scope.launch { handleIncomingMeshMessage(link, text) }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (outboundLinks[normalized] === link) {
                    outboundLinks.remove(normalized)
                }
                link.open = false
                refreshPcLinkState()
                publishLiveMeshDevices()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val respCode = response?.code ?: 0
                if (outboundLinks[normalized] === link) {
                    outboundLinks.remove(normalized)
                }
                link.open = false
                // Automatic backward-compatible fallback to legacy /ws/phone on 404
                if (!useLegacyPath && (respCode == 404 || respCode == 405)) {
                    Log.i(TAG, "Peer $normalized returned HTTP $respCode on /ws/mesh, falling back to /ws/phone")
                    connectOutboundWebSocket(normalized, token, expectedPeerId, useLegacyPath = true, bypassBackoff = true)
                    return
                }
                val nextRetryMs = endpointBackoff.recordFailure(normalized)
                refreshPcLinkState()
                publishLiveMeshDevices()
                Log.d(TAG, "Mesh peer socket offline ($normalized): ${t.message} (next retry in ${nextRetryMs / 1000}s)")
            }
        })
        link.socket = ws
    }

    private fun sendHelloAndSync(link: MeshSocketLink) {
        val s = settingsStore.current()
        val selfRec = buildSelfDeviceRecord(repository.getMeshDevice(s.deviceId))
        val toolNames = runCatching { orchestratorProvider().allToolSpecs().map { it.name } }.getOrDefault(emptyList())
        val hello = wrapEnvelope("hello", toDeviceId = link.peerDeviceId ?: "*") {
            put("device_id", s.deviceId)
            put("hostname", s.effectiveDeviceName())
            put("display_name", s.effectiveDeviceName())
            put("device_type", s.deviceType)
            put("platform", "android")
            put("capabilities", JSONArray(selfRec.capabilities))
            put("tool_names", JSONArray(toolNames))
            put("lan_urls", JSONArray(selfRec.lanUrls))
            put("vpn_urls", JSONArray(selfRec.vpnUrls))
            put("app_version", BuildConfig.VERSION_NAME)
        }
        link.send(hello.toString())
        sendHeartbeatToLink(link)
        val snap = repository.exportSyncSnapshot(meshId = settingsStore.current().meshId)
        val syncMsg = wrapEnvelope("sync_delta", toDeviceId = "*") {
            put("payload", snap)
        }
        link.send(syncMsg.toString())
    }

    private fun broadcastHeartbeatToAllLinks() {
        val links = allActiveLinks()
        if (links.isEmpty()) return
        links.forEach { sendHeartbeatToLink(it) }
    }

    private fun sendHeartbeatToLink(link: MeshSocketLink) {
        val s = settingsStore.current()
        val t = runCatching { telemetryMonitor.refresh() }.getOrNull()
        val rems = repository.getRemindersSnapshot().count { it.active }
        val addrs = MeshNetworkInfo.detectLocalAddresses()
        val port = hostServer.listeningPort.takeIf { it > 0 } ?: AndroidMeshHostServer.DEFAULT_PORT
        val msg = wrapEnvelope("heartbeat", toDeviceId = link.peerDeviceId ?: "*") {
            put("device_id", s.deviceId)
            put("device_name", s.effectiveDeviceName())
            put("display_name", s.effectiveDeviceName())
            put("device_type", s.deviceType)
            put("platform", "android")
            put("battery_pct", t?.batteryPercent ?: 0)
            put("charging", t?.isCharging ?: false)
            put("network", t?.networkLabel ?: "Wi-Fi")
            put("upcoming_reminders", rems)
            put("app_version", BuildConfig.VERSION_NAME)
            put("lan_urls", JSONArray(addrs.lanIps.map { "http://$it:$port" }))
            put("vpn_urls", JSONArray(addrs.vpnIps.map { "http://$it:$port" }))
            put("capabilities", JSONArray(detectSelfCapabilities()))
        }
        link.send(msg.toString())
    }

    private fun broadcastDeviceUpdate(record: MeshDeviceRecord) {
        val msg = wrapEnvelope("device_update", toDeviceId = "*") {
            put("device", record.toWireJson())
        }
        broadcastToAllLinks(msg)
    }

    private fun wrapEnvelope(
        type: String,
        toDeviceId: String = "*",
        ttl: Int = 3,
        block: JSONObject.() -> Unit = {}
    ): JSONObject {
        val s = settingsStore.current()
        val msgId = MeshCrypto.generateMsgId()
        deduplicator.checkAndRecord(msgId)
        return JSONObject().apply {
            put("type", type)
            put("msg_id", msgId)
            put("mesh_id", s.meshId)
            put("from_device_id", s.deviceId)
            put("to_device_id", toDeviceId)
            put("ttl", ttl)
            block()
        }
    }

    private fun broadcastToAllLinks(msg: JSONObject, excludeLinkId: String? = null) {
        val serialized = msg.toString()
        for (link in allActiveLinks()) {
            if (excludeLinkId != null && link.linkId == excludeLinkId) continue
            runCatching { link.send(serialized) }
        }
    }

    private fun sendTargetedOrBroadcast(targetDeviceId: String, msg: JSONObject, excludeLinkId: String? = null): Boolean {
        val serialized = msg.toString()
        val links = allActiveLinks().filter { it.linkId != excludeLinkId }
        if (links.isEmpty()) return false
        if (targetDeviceId.isNotBlank() && targetDeviceId != "*") {
            val direct = links.firstOrNull { it.peerDeviceId == targetDeviceId }
            if (direct != null) {
                return runCatching { direct.send(serialized) }.getOrDefault(false)
            }
        }
        var sentAny = false
        for (link in links) {
            if (runCatching { link.send(serialized) }.getOrDefault(false)) {
                sentAny = true
            }
        }
        return sentAny
    }

    private suspend fun handleIncomingMeshMessage(sourceLink: MeshSocketLink, raw: String) {
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val s = settingsStore.current()
        val selfId = s.deviceId

        // 1. 60-second msg_id deduplication (loop-free forwarding guarantee)
        val msgId = msg.optString("msg_id").trim()
        if (!deduplicator.checkAndRecord(msgId)) return

        // 2. Mesh isolation check (accept legacy messages with blank mesh_id)
        val remoteMeshId = msg.optString("mesh_id").trim()
        if (remoteMeshId.isNotBlank() && s.meshId.isNotBlank() && remoteMeshId != s.meshId) {
            return
        }

        val type = msg.optString("type").trim()
        val fromId = msg.optString("from_device_id").trim().ifBlank { msg.optString("device_id").trim() }
        val toId = msg.optString("to_device_id").trim()
        val ttl = msg.optInt("ttl", 3)

        // Associate direct peer socket identity on hello or first message
        if (fromId.isNotBlank() && fromId != selfId) {
            if (type == "hello" || sourceLink.peerDeviceId.isNullOrBlank()) {
                sourceLink.peerDeviceId = fromId
            }
        }

        // 3. Loop-free mesh forwarding
        if (toId.isNotBlank() && toId != "*" && toId != selfId) {
            if (ttl > 1) {
                val fwd = JSONObject(msg.toString()).put("ttl", ttl - 1)
                sendTargetedOrBroadcast(toId, fwd, excludeLinkId = sourceLink.linkId)
            }
            return
        }
        if (toId == "*" && ttl > 1) {
            val fwd = JSONObject(msg.toString()).put("ttl", ttl - 1)
            broadcastToAllLinks(fwd, excludeLinkId = sourceLink.linkId)
        }

        // 4. Local handling
        when (type) {
            "hello" -> {
                val peerId = fromId.ifBlank { "dev_peer_${sourceLink.endpointUrl.hashCode().toUInt().toString(16).take(8)}" }
                sourceLink.peerDeviceId = peerId
                val hostName = msg.optString("display_name").ifBlank { msg.optString("hostname", "Mesh Device") }.trim()
                val now = System.currentTimeMillis()
                val existing = repository.getMeshDevice(peerId)
                val lanUrls = MeshDeviceRecord.jsonArrayToStrings(msg.optJSONArray("lan_urls")).ifEmpty {
                    if (sourceLink.endpointUrl.startsWith("http")) listOf(sourceLink.endpointUrl) else emptyList()
                }
                val vpnUrls = MeshDeviceRecord.jsonArrayToStrings(msg.optJSONArray("vpn_urls"))
                val caps = MeshDeviceRecord.jsonArrayToStrings(msg.optJSONArray("capabilities"))
                if (existing == null) {
                    val rec = MeshDeviceRecord(
                        deviceId = peerId,
                        displayName = hostName,
                        deviceType = MeshDeviceType.normalizeWire(msg.optString("device_type", "desktop")),
                        platform = msg.optString("platform", "windows").trim().lowercase(),
                        capabilities = caps,
                        lanUrls = lanUrls,
                        vpnUrls = vpnUrls,
                        appVersion = msg.optString("app_version", ""),
                        lastSeenMs = now,
                        updatedAtMs = now
                    )
                    repository.upsertMeshDevice(rec, triggerSync = false)
                } else {
                    repository.updateMeshDeviceTelemetry(
                        deviceId = peerId,
                        batteryPct = existing.batteryPct,
                        charging = existing.charging,
                        lastSeenMs = now,
                        lanUrls = lanUrls,
                        vpnUrls = vpnUrls,
                        capabilities = caps,
                        appVersion = msg.optString("app_version", "")
                    )
                }
                _state.value = _state.value.copy(connected = true, pcName = hostName)
                refreshPcLinkState()
                publishLiveMeshDevices()
            }

            "heartbeat" -> {
                val now = System.currentTimeMillis()
                if (fromId.isNotBlank() && fromId != selfId) {
                    val existing = repository.getMeshDevice(fromId)
                    val lanUrls = MeshDeviceRecord.jsonArrayToStrings(msg.optJSONArray("lan_urls"))
                    val vpnUrls = MeshDeviceRecord.jsonArrayToStrings(msg.optJSONArray("vpn_urls"))
                    val caps = MeshDeviceRecord.jsonArrayToStrings(msg.optJSONArray("capabilities"))
                    val batt = msg.optInt("battery_pct", -1)
                    val charging = msg.optBoolean("charging", false)
                    val ver = msg.optString("app_version", "")
                    if (existing == null) {
                        val name = msg.optString("display_name").ifBlank { msg.optString("device_name", fromId) }.trim()
                        repository.upsertMeshDevice(
                            MeshDeviceRecord(
                                deviceId = fromId,
                                displayName = name,
                                deviceType = MeshDeviceType.normalizeWire(msg.optString("device_type", "other")),
                                platform = msg.optString("platform", "windows").trim().lowercase(),
                                capabilities = caps,
                                lanUrls = lanUrls,
                                vpnUrls = vpnUrls,
                                batteryPct = batt,
                                charging = charging,
                                appVersion = ver,
                                lastSeenMs = now,
                                updatedAtMs = now
                            ),
                            triggerSync = false
                        )
                    } else {
                        repository.updateMeshDeviceTelemetry(
                            deviceId = fromId,
                            batteryPct = batt,
                            charging = charging,
                            lastSeenMs = now,
                            lanUrls = lanUrls,
                            vpnUrls = vpnUrls,
                            capabilities = caps,
                            appVersion = ver
                        )
                    }
                    publishLiveMeshDevices()
                }
                if (sourceLink is InboundWsLink) {
                    val ack = wrapEnvelope("heartbeat_ack", toDeviceId = fromId.ifBlank { "*" }) {
                        put("ts_ms", now)
                    }
                    sourceLink.send(ack.toString())
                }
            }

            "heartbeat_ack" -> {
                if (fromId.isNotBlank() && fromId != selfId) {
                    repository.updateMeshDeviceTelemetry(
                        deviceId = fromId,
                        batteryPct = -1,
                        charging = false,
                        lastSeenMs = System.currentTimeMillis()
                    )
                    publishLiveMeshDevices()
                }
            }

            "device_update" -> {
                val devObj = msg.optJSONObject("device") ?: msg
                val singlePayload = JSONObject().put("devices", JSONArray().put(devObj))
                repository.mergeSyncSnapshot(singlePayload, selfDeviceId = selfId)
                publishLiveMeshDevices()
            }

            "sync_delta" -> {
                val payload = msg.optJSONObject("payload") ?: return
                val changed = repository.mergeSyncSnapshot(
                    payload = payload,
                    selfDeviceId = selfId,
                    activeMeshId = settingsStore.current().meshId
                )
                if (changed > 0) {
                    runCatching { ReminderScheduler.rescheduleAllActive(context, repository) }
                    publishLiveMeshDevices()
                }
            }

            "wake_claim" -> {
                val claimDeviceId = msg.optString("from_device_id").trim()
                    .ifBlank { msg.optString("device_id").trim() }
                val claim = WakeClaim(
                    device = msg.optString("device", "laptop"),
                    peakRms = msg.optDouble("peak_rms", 0.0).toFloat(),
                    screenUnlocked = msg.optBoolean("screen_unlocked", false),
                    userActiveLast30s = msg.optBoolean("user_active_last30s", false),
                    tsMs = System.currentTimeMillis(),
                    deviceId = claimDeviceId
                )
                recentWakeClaims.add(claim)
                val cutoff = System.currentTimeMillis() - 1_000L
                recentWakeClaims.removeAll { it.tsMs < cutoff }
            }

            "intercom" -> {
                val message = msg.optString("message").trim()
                if (message.isNotBlank()) {
                    val senderName = msg.optString("sender_name").trim()
                        .ifBlank { resolveSenderDisplayName(fromId) }
                    val lang = msg.optString("language", "en").trim().lowercase()
                    handleLocalIntercom(senderName, message, lang)
                }
            }

            "clipboard_push" -> {
                val currentSettings = settingsStore.current()
                // STRICT OPT-IN: NEVER touch Android clipboard unless liveClipboardAutoSync == true!
                if (!currentSettings.liveClipboardAutoSync) return
                val text = msg.optString("text")
                val sha = msg.optString("sha256").trim()
                if (clipboardGuard.shouldApplyRemoteClip(text, sha, liveAutoSyncEnabled = true)) {
                    withContext(Dispatchers.Main) {
                        runCatching {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("J.A.R.V.I.S. Mesh", text))
                        }
                    }
                }
            }

            "confirm_reply" -> {
                val cid = msg.optString("confirm_id").trim()
                val approved = msg.optBoolean("approved", false)
                val orch = orchestratorProvider()
                if (cid.isNotBlank() && orch.hasParkedRemoteConfirmation(cid)) {
                    scope.launch {
                        orch.resolveParkedRemoteConfirmation(cid, approved)
                    }
                } else {
                    val expected = activeRemoteConfirmId.get()
                    if (expected == null || cid.isBlank() || cid == expected) {
                        activeRemoteConfirmId.set(null)
                        orch.resolveConfirmation(approved)
                    }
                }
            }

            "confirm_prompt" -> {
                val cid = msg.optString("confirm_id").trim()
                val tool = msg.optString("tool", "mesh_action")
                val summary = msg.optString("summary", "confirm remote device action")
                val fromDeviceName = msg.optString("from_device_name").trim()
                    .ifBlank { resolveSenderDisplayName(fromId) }
                val twoPhase = msg.optBoolean("two_phase", false)
                val replyTarget = fromId.ifBlank { "*" }
                if (twoPhase) {
                    onRemoteConfirmBanner?.invoke(cid, fromId, fromDeviceName, tool, summary)
                } else {
                    scope.launch {
                        val approved = runCatching {
                            onRemoteConfirmPromptWithMeta?.invoke(cid, fromId, fromDeviceName, tool, summary)
                                ?: onRemoteConfirmPrompt?.invoke(tool, summary)
                                ?: false
                        }.getOrDefault(false)
                        val reply = wrapEnvelope("confirm_reply", toDeviceId = replyTarget) {
                            put("confirm_id", cid)
                            put("approved", approved)
                        }
                        sendTargetedOrBroadcast(replyTarget, reply)
                    }
                }
            }

            "relay_progress" -> {
                val rid = msg.optString("request_id").trim()
                val detail = msg.optString("detail").trim()
                    .ifBlank { msg.optString("tool").trim().replace('_', ' ') }
                val step = msg.optInt("step", 0)
                val maxSteps = msg.optInt("max_steps", 0)
                if (rid.isNotBlank() && pendingRelayWaiters.containsKey(rid)) {
                    pendingRelayHeartbeats[rid] = System.currentTimeMillis()
                }
                val peerName = resolveSenderDisplayName(fromId)
                val label = buildString {
                    append(peerName)
                    if (detail.isNotBlank()) {
                        append(" · ")
                        append(detail)
                    } else if (step > 0 && maxSteps > 0) {
                        append(" · Step $step/$maxSteps")
                    }
                }
                if (label.isNotBlank()) {
                    _activeRemoteProgress.value = label
                }
            }

            "cancel_relay" -> {
                Log.i(TAG, "Received cross-device cancel_relay from mesh!")
                onRemoteCancel?.invoke()
            }

            "ping_device" -> {
                val rid = msg.optString("request_id")
                scope.launch {
                    playPhoneLocatorAlarm()
                    if (rid.isNotBlank()) {
                        val replyTarget = fromId.ifBlank { "*" }
                        val reply = wrapEnvelope("relay_result", toDeviceId = replyTarget) {
                            put("request_id", rid)
                            put("success", true)
                            put("output", "Ringing locator beacon on ${settingsStore.current().effectiveDeviceName()}.")
                        }
                        sendTargetedOrBroadcast(replyTarget, reply)
                    }
                }
            }

            "relay_result" -> {
                val rid = msg.optString("request_id").trim()
                if (rid.isNotBlank()) {
                    pendingRelayWaiters.remove(rid)?.complete(
                        MeshRelayOutcome(
                            success = msg.optBoolean("success", false),
                            output = msg.optString("output", ""),
                            data = msg.optJSONObject("data")
                        )
                    )
                }
            }

            "relay_tool" -> {
                val rid = msg.optString("request_id")
                val action = msg.optString("action").lowercase()
                val payload = msg.optJSONObject("payload") ?: JSONObject()
                val replyTarget = fromId.ifBlank { "*" }
                scope.launch {
                    val outcome = executeLocalMeshAction(action, payload, senderDeviceId = fromId, requestId = rid)
                    val reply = wrapEnvelope("relay_result", toDeviceId = replyTarget) {
                        put("request_id", rid)
                        put("success", outcome.success)
                        put("output", outcome.output)
                        outcome.data?.let { put("data", it) }
                    }
                    if (fromId.isBlank()) {
                        sourceLink.send(reply.toString())
                    } else {
                        sendTargetedOrBroadcast(replyTarget, reply)
                    }
                }
            }
        }
    }

    private fun applyRemoteGlobalConfigIfNewer(remote: MeshGlobalConfigRecord) {
        val s = settingsStore.current()
        if (s.meshSecret.isBlank() || remote.updatedAtMs <= s.meshGlobalConfigUpdatedAtMs) return
        val plain = MeshCrypto.decryptAesGcm(s.meshSecret, remote.iv, remote.ciphertext) ?: return
        if (applyingRemoteSettings.compareAndSet(false, true)) {
            try {
                settingsStore.update { curr ->
                    if (remote.updatedAtMs <= curr.meshGlobalConfigUpdatedAtMs) curr
                    else MeshCrypto.applyGlobalConfigPlaintext(curr, plain, remote.updatedAtMs)
                }
            } finally {
                applyingRemoteSettings.set(false)
            }
        }
        Log.i(TAG, "Applied encrypted mesh_global_config (updated_at_ms=${remote.updatedAtMs})")
        onSettingsRemotelyApplied?.invoke()
    }

    private fun applyRemoteSelfRecord(remoteSelf: MeshDeviceRecord) {
        if (remoteSelf.revoked) {
            Log.w(TAG, "This device was revoked from the mesh — leaving mesh cleanly.")
            leaveMeshCleanly()
            return
        }
        if (applyingRemoteSettings.compareAndSet(false, true)) {
            try {
                settingsStore.update { curr ->
                    MeshCrypto.applyRemoteSelfDeviceUpdate(curr, remoteSelf)
                }
            } finally {
                applyingRemoteSettings.set(false)
            }
        }
        Log.i(TAG, "Applied remote self-profile edit: name='${remoteSelf.displayName}', type='${remoteSelf.deviceType}'")
        syncClipboardAutoSyncListener()
        publishLiveMeshDevices()
        onSettingsRemotelyApplied?.invoke()
    }

    fun leaveMeshCleanly() {
        outboundLinks.values.forEach { it.close("left_mesh") }
        outboundLinks.clear()
        inboundLinks.values.forEach { it.close("left_mesh") }
        inboundLinks.clear()
        discoveredEndpoints.clear()
        discoveredBaseUrl = null

        val selfId = settingsStore.current().deviceId
        repository.deleteRemoteMeshDevices(keepSelfDeviceId = selfId)

        if (applyingRemoteSettings.compareAndSet(false, true)) {
            try {
                settingsStore.update { curr ->
                    curr.copy(
                        pcBridgeUrl = "",
                        pcBridgeToken = "",
                        meshId = MeshCrypto.generateMeshId(),
                        meshSecret = MeshCrypto.generateMeshSecret(),
                        meshGlobalConfigUpdatedAtMs = 0L,
                        priorityDevices = emptyMap()
                    )
                }
            } finally {
                applyingRemoteSettings.set(false)
            }
        }
        repository.setActiveMeshId(settingsStore.current().meshId)
        ensureSelfDeviceRegistered(triggerSync = false)
        _state.value = PcLinkState(hostPort = hostServer.listeningPort)
        publishLiveMeshDevices()
        onSettingsRemotelyApplied?.invoke()
    }

    private fun ensureSelfDeviceRegistered(triggerSync: Boolean) {
        val s = settingsStore.current()
        if (s.deviceId.isBlank()) return
        val existing = repository.getMeshDevice(s.deviceId)
        val selfRec = buildSelfDeviceRecord(existing)
        repository.upsertMeshDevice(selfRec, triggerSync = triggerSync)
    }

    private fun refreshSelfTelemetryInRepo() {
        val s = settingsStore.current()
        if (s.deviceId.isBlank()) return
        val t = runCatching { telemetryMonitor.telemetry.value }.getOrNull()
        val addrs = MeshNetworkInfo.detectLocalAddresses()
        val port = hostServer.listeningPort.takeIf { it > 0 } ?: AndroidMeshHostServer.DEFAULT_PORT
        repository.updateMeshDeviceTelemetry(
            deviceId = s.deviceId,
            batteryPct = t?.batteryPercent ?: -1,
            charging = t?.isCharging ?: false,
            lastSeenMs = System.currentTimeMillis(),
            lanUrls = addrs.lanIps.map { "http://$it:$port" },
            vpnUrls = addrs.vpnIps.map { "http://$it:$port" },
            capabilities = detectSelfCapabilities(),
            appVersion = BuildConfig.VERSION_NAME
        )
    }

    private fun publishLiveMeshDevices() {
        val s = settingsStore.current()
        val selfId = s.deviceId
        val activeLinks = allActiveLinks()
        val connectedPeerIds = activeLinks.mapNotNull { it.peerDeviceId }.toSet()
        val anyMeshSocketOpen = activeLinks.isNotEmpty()
        val now = System.currentTimeMillis()

        val stored = repository.listMeshDevices(includeRevoked = false)
        val selfExisting = stored.firstOrNull { it.deviceId == selfId }
        val selfLive = buildSelfDeviceRecord(selfExisting).copy(online = true, isSelf = true)

        val remotes = stored
            .filter { it.deviceId != selfId && !it.revoked }
            .map { dev ->
                val isOnline = dev.deviceId in connectedPeerIds ||
                    (anyMeshSocketOpen && dev.lastSeenMs > 0L && (now - dev.lastSeenMs) <= PEER_ONLINE_FRESHNESS_MS)
                dev.copy(online = isOnline, isSelf = false)
            }
            .sortedWith(compareByDescending<MeshDeviceRecord> { it.online }.thenBy { it.displayName.lowercase() })

        _meshDevices.value = listOf(selfLive) + remotes
        refreshPcLinkState()
    }

    private fun refreshPcLinkState() {
        val links = allActiveLinks()
        val connected = links.isNotEmpty()
        val peers = _meshDevices.value.filter { !it.isSelf && !it.revoked }
        val onlinePeers = peers.filter { it.online }
        val primaryPeer = onlinePeers.firstOrNull { it.platform == "windows" }
            ?: onlinePeers.firstOrNull()
        val pcName = primaryPeer?.displayName ?: _state.value.pcName
        val endpoint = primaryPeer?.allEndpoints()?.firstOrNull()
            ?: outboundLinks.values.firstOrNull { it.isOpen() }?.endpointUrl
            ?: _state.value.pcEndpoint
        _state.value = _state.value.copy(
            connected = connected,
            pcName = pcName,
            pcEndpoint = endpoint,
            onlinePeerCount = onlinePeers.size,
            hostPort = hostServer.listeningPort
        )
    }

    private suspend fun executeLocalMeshAction(
        action: String,
        payload: JSONObject,
        senderDeviceId: String,
        requestId: String = ""
    ): MeshRelayOutcome {
        val selfSettings = settingsStore.current()
        val selfName = selfSettings.effectiveDeviceName()
        val selfId = selfSettings.deviceId
        return when (action) {
            "list_tools" -> {
                val filter = payload.optString("filter").ifBlank { payload.optString("value") }.trim()
                val specs = orchestratorProvider().allToolSpecs()
                formatToolListPayload(selfName, specs, filter)
            }

            "invoke_tool" -> {
                val toolName = payload.optString("tool_name")
                    .ifBlank { payload.optString("value") }
                    .trim()
                if (toolName.isBlank()) {
                    return MeshRelayOutcome(false, "Missing 'tool_name' for invoke_tool.")
                }
                val argsObj = parseInvokeToolArguments(payload)
                val liveCaller = payload.optBoolean("live_caller", false)
                val isRemoteSender = senderDeviceId.isNotBlank() && senderDeviceId != selfId
                val wakeLock = if (toolName in UI_APP_TOOL_NAMES) acquireBriefScreenWakeLock("invoke_$toolName") else null
                if (isRemoteSender) {
                    activeLaptopDirectiveCount.incrementAndGet()
                    activeDirectiveSenderId.set(senderDeviceId)
                }
                try {
                    val (ok, output) = orchestratorProvider().executeRemoteTool(
                        toolName = toolName,
                        arguments = argsObj,
                        originDeviceId = senderDeviceId,
                        liveCaller = liveCaller
                    )
                    MeshRelayOutcome(success = ok, output = output)
                } catch (err: Throwable) {
                    MeshRelayOutcome(false, "Remote tool '$toolName' failed on $selfName: ${err.message}")
                } finally {
                    releaseWakeLockSafely(wakeLock)
                    if (isRemoteSender) {
                        activeLaptopDirectiveCount.decrementAndGet()
                        activeRemoteConfirmId.set(null)
                        activeDirectiveSenderId.set(null)
                    }
                }
            }

            "confirm_action" -> {
                val parsed = parseConfirmActionPayload(payload)
                    ?: return MeshRelayOutcome(false, "Missing confirmation payload (expected '<confirm_id>:approve' or '<confirm_id>:deny').")
                val (confirmId, approved) = parsed
                val orch = orchestratorProvider()
                if (orch.hasParkedRemoteConfirmation(confirmId)) {
                    val (ok, output) = orch.resolveParkedRemoteConfirmation(confirmId, approved)
                    MeshRelayOutcome(success = ok, output = output)
                } else if (activeRemoteConfirmId.get() == confirmId) {
                    activeRemoteConfirmId.set(null)
                    orch.resolveConfirmation(approved)
                    MeshRelayOutcome(true, if (approved) "Approved confirmation $confirmId." else "Denied confirmation $confirmId.")
                } else {
                    val (ok, output) = orch.resolveParkedRemoteConfirmation(confirmId, approved)
                    MeshRelayOutcome(success = ok, output = output)
                }
            }

            "ring_locator", "ping", "ring" -> {
                playPhoneLocatorAlarm()
                MeshRelayOutcome(true, "Ringing Stark locator beacon on $selfName.")
            }

            "status", "telemetry" -> {
                val diag = runCatching { telemetryMonitor.refresh().toCompactContextString() }
                    .getOrDefault("$selfName online")
                MeshRelayOutcome(true, diag)
            }

            "cancel", "cancel_pc" -> {
                onRemoteCancel?.invoke()
                MeshRelayOutcome(true, "Cancelled active task on $selfName.")
            }

            "notify" -> {
                val title = payload.optString("title", "J.A.R.V.I.S.").ifBlank { "J.A.R.V.I.S." }
                val message = payload.optString("value").ifBlank { payload.optString("message", "") }.trim()
                if (message.isBlank()) return MeshRelayOutcome(false, "Missing notification message.")
                postMeshNotification(title, message)
                MeshRelayOutcome(true, "Delivered notification to $selfName.")
            }

            "volume_up", "volume_down", "volume_mute" -> {
                runCatching {
                    val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    when (action) {
                        "volume_up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                        "volume_down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                        "volume_mute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
                    }
                    MeshRelayOutcome(true, "Adjusted volume ($action) on $selfName.")
                }.getOrElse { err ->
                    MeshRelayOutcome(false, "Could not adjust volume on $selfName: ${err.message}")
                }
            }

            "run_directive" -> {
                val directive = payload.optString("directive")
                    .ifBlank { payload.optString("value") }
                    .ifBlank { payload.optString("text") }
                    .trim()
                if (directive.isBlank()) return MeshRelayOutcome(false, "Empty directive.")
                val speakOnTarget = payload.optBoolean("speak_on_target", false)
                val resetSession = payload.optBoolean("reset_session", false)
                val liveCaller = payload.optBoolean("live_caller", false)
                val isRemoteSender = senderDeviceId.isNotBlank() && senderDeviceId != selfId
                val replyTarget = if (isRemoteSender) senderDeviceId else ""
                activeLaptopDirectiveCount.incrementAndGet()
                if (isRemoteSender) {
                    activeDirectiveSenderId.set(senderDeviceId)
                }
                val wakeLock = acquireBriefScreenWakeLock("directive")
                val orch = orchestratorProvider()
                try {
                    val outcome = orch.processUserInput(
                        rawInput = directive,
                        recentHistory = emptyList(),
                        isRemoteDirective = true,
                        originDeviceId = senderDeviceId,
                        resetSession = resetSession,
                        liveCaller = liveCaller,
                        onRemoteStepProgress = { step, maxSteps, toolName, detail ->
                            if (requestId.isNotBlank() && replyTarget.isNotBlank()) {
                                val progressFrame = wrapEnvelope("relay_progress", toDeviceId = replyTarget) {
                                    put("request_id", requestId)
                                    put("step", step)
                                    put("max_steps", maxSteps)
                                    put("tool", toolName)
                                    put("detail", detail)
                                }
                                sendTargetedOrBroadcast(replyTarget, progressFrame)
                            }
                        }
                    )
                    val isLocked = runCatching {
                        (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
                    }.getOrDefault(false)
                    val screenToolFailed = outcome.traces.any {
                        !it.success && it.toolName in setOf("locate_and_tap", "tap_element", "type_text", "read_screen", "scroll_screen", "analyze_screen_vision")
                    }
                    val lockedHint = if (isLocked && screenToolFailed) {
                        " (Note: $selfName's screen is currently locked — unlock it to allow UI screen control.)"
                    } else ""
                    val replyText = (outcome.reply.ifBlank { "Executed on $selfName." } + lockedHint).trim()
                    if (speakOnTarget && !outcome.aborted && !replyText.startsWith(JarvisOrchestrator.CONFIRMATION_REQUIRED_PREFIX)) {
                        runCatching { onSpeakRemoteReply?.invoke(replyText, outcome.replyLanguage) }
                    }
                    MeshRelayOutcome(success = !outcome.aborted, output = replyText)
                } catch (err: Throwable) {
                    MeshRelayOutcome(false, "Execution error on $selfName: ${err.message}")
                } finally {
                    releaseWakeLockSafely(wakeLock)
                    orch.resetToIdle()
                    activeLaptopDirectiveCount.decrementAndGet()
                    activeRemoteConfirmId.set(null)
                    activeDirectiveSenderId.set(null)
                }
            }

            "open_url" -> {
                val rawUrl = payload.optString("url").ifBlank { payload.optString("value") }.trim()
                if (rawUrl.isBlank()) return MeshRelayOutcome(false, "Missing URL for handoff.")
                val url = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) rawUrl else "https://$rawUrl"
                val wakeLock = acquireBriefScreenWakeLock("open_url")
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (InstalledAppsRepository.startActivityWithBalFallback(context, intent)) {
                        MeshRelayOutcome(true, "Opened $url on $selfName.")
                    } else {
                        MeshRelayOutcome(false, "Could not open URL on $selfName.")
                    }
                } finally {
                    releaseWakeLockSafely(wakeLock)
                }
            }

            "navigate_to" -> {
                val dest = payload.optString("destination").ifBlank { payload.optString("value") }.trim()
                if (dest.isBlank()) return MeshRelayOutcome(false, "Missing navigation destination.")
                val mode = payload.optString("travel_mode", "driving").trim().lowercase()
                val encodedDest = Uri.encode(dest)
                val navUri = when (mode) {
                    "transit" -> Uri.parse("https://www.google.com/maps/dir/?api=1&destination=$encodedDest&travelmode=transit")
                    "walking" -> Uri.parse("google.navigation:q=$encodedDest&mode=w")
                    "bicycling" -> Uri.parse("google.navigation:q=$encodedDest&mode=b")
                    else -> Uri.parse("google.navigation:q=$encodedDest&mode=d")
                }
                val wakeLock = acquireBriefScreenWakeLock("navigate")
                try {
                    val intent = Intent(Intent.ACTION_VIEW, navUri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (mode != "transit") setPackage("com.google.android.apps.maps")
                    }
                    val ok = InstalledAppsRepository.startActivityWithBalFallback(context, intent) || run {
                        val fallback = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://www.google.com/maps/dir/?api=1&destination=$encodedDest&travelmode=$mode")
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        InstalledAppsRepository.startActivityWithBalFallback(context, fallback)
                    }
                    if (ok) {
                        MeshRelayOutcome(true, "Started Google Maps $mode navigation to $dest on $selfName.")
                    } else {
                        MeshRelayOutcome(false, "Could not launch navigation on $selfName.")
                    }
                } finally {
                    releaseWakeLockSafely(wakeLock)
                }
            }

            "set_clipboard" -> {
                val text = payload.optString("text").ifBlank { payload.optString("value") }
                if (text.isBlank()) return MeshRelayOutcome(false, "Missing text for clipboard.")
                withContext(Dispatchers.Main) {
                    runCatching {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("J.A.R.V.I.S.", text))
                        MeshRelayOutcome(true, "Copied ${text.length} characters to $selfName's clipboard.")
                    }.getOrElse { err ->
                        MeshRelayOutcome(false, "Failed to set clipboard on $selfName: ${err.message}")
                    }
                }
            }

            "get_clipboard" -> {
                withContext(Dispatchers.Main) {
                    runCatching {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = cm.primaryClip
                        val text = if (clip != null && clip.itemCount > 0) {
                            clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
                        } else ""
                        if (text.isBlank()) {
                            MeshRelayOutcome(
                                false,
                                "$selfName clipboard is empty (or Android blocked background clipboard read while Jarvis is not on screen)."
                            )
                        } else {
                            MeshRelayOutcome(true, text, JSONObject().put("text", text.take(8000)))
                        }
                    }.getOrElse { err ->
                        MeshRelayOutcome(false, "Could not read clipboard on $selfName: ${err.message}")
                    }
                }
            }

            "intercom" -> {
                val message = payload.optString("message").ifBlank { payload.optString("value") }.trim()
                if (message.isBlank()) return MeshRelayOutcome(false, "Missing intercom message.")
                val senderName = payload.optString("sender_name").trim()
                    .ifBlank { resolveSenderDisplayName(senderDeviceId) }
                val lang = payload.optString("language", "en").trim().lowercase()
                handleLocalIntercom(senderName, message, lang)
                MeshRelayOutcome(true, "Delivered intercom announcement on $selfName.")
            }

            "media_pause" -> {
                val ok = pauseLocalMedia()
                if (ok) MeshRelayOutcome(true, "Paused media playback on $selfName.")
                else MeshRelayOutcome(false, "Could not pause media playback on $selfName.")
            }

            "media_handoff" -> {
                val rawUrl = payload.optString("url").ifBlank { payload.optString("value") }.trim()
                if (rawUrl.isBlank()) return MeshRelayOutcome(false, "Missing URL for media handoff.")
                val url = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) rawUrl else "https://$rawUrl"
                val wakeLock = acquireBriefScreenWakeLock("media_handoff")
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (InstalledAppsRepository.startActivityWithBalFallback(context, intent)) {
                        MeshRelayOutcome(true, "Opened handed-off media/page $url on $selfName.")
                    } else {
                        MeshRelayOutcome(false, "Could not open handed-off URL on $selfName.")
                    }
                } finally {
                    releaseWakeLockSafely(wakeLock)
                }
            }

            "analyze_screen" -> {
                val isRemote = senderDeviceId.isNotBlank() && senderDeviceId != settingsStore.current().deviceId
                val fgPkg = JarvisAccessibilityService.currentForegroundPackage
                if (isRemote && ScreenTreeSerializer.isSensitivePackage(fgPkg)) {
                    return MeshRelayOutcome(
                        false,
                        "Blocked by Stark Privacy Shield: protected banking or password app ($fgPkg) is open on $selfName."
                    )
                }
                if (isRemote) {
                    showRemoteInspectionPrivacyIndicator("Screen", senderDeviceId)
                }
                val question = payload.optString("value").ifBlank { "Describe what is currently on the screen." }
                val snap = JarvisAccessibilityService.lastSnapshot
                val screenText = snap?.nodes?.take(40)?.joinToString("\n") { it.primaryLabel }.orEmpty()
                if (screenText.isNotBlank()) {
                    MeshRelayOutcome(true, "Screen context on $selfName (app=${fgPkg.ifBlank { "unknown" }}):\n$screenText")
                } else {
                    val outcome = runCatching {
                        orchestratorProvider().processUserInput("Use analyze_screen_vision to answer: $question", emptyList())
                    }.getOrNull()
                    if (outcome != null) MeshRelayOutcome(true, outcome.reply)
                    else MeshRelayOutcome(false, "Screen vision is unavailable on $selfName right now.")
                }
            }

            "receive_file" -> {
                val filename = sanitizeFilename(payload.optString("filename", "jarvis_beam_${System.currentTimeMillis()}.bin"))
                val mimeType = payload.optString("mime_type", "application/octet-stream").ifBlank { "application/octet-stream" }
                val dataB64 = payload.optString("data_b64")
                val openAfter = payload.optBoolean("open_after", false)
                if (dataB64.isBlank()) return MeshRelayOutcome(false, "Empty file payload.")
                val bytes = runCatching { Base64.decode(dataB64, Base64.DEFAULT) }.getOrNull()
                    ?: return MeshRelayOutcome(false, "Invalid base64 file payload.")
                if (bytes.size > MAX_BEAM_FILE_BYTES) {
                    return MeshRelayOutcome(false, "File exceeds 25 MB Stark Drop limit.")
                }
                saveBeamedFileAndNotify(filename, mimeType, bytes, openAfter)
            }

            "camera_peek", "look_with_camera" -> {
                val isRemote = senderDeviceId.isNotBlank() && senderDeviceId != settingsStore.current().deviceId
                if (isRemote) {
                    showRemoteInspectionPrivacyIndicator("Camera", senderDeviceId)
                }
                val lens = payload.optString("lens").ifBlank { payload.optString("camera", "back") }.trim().lowercase()
                val (jpeg, note) = CameraPeekHelper.captureCameraJpeg(context, lens = lens, maxDimension = 1080)
                if (jpeg == null) {
                    MeshRelayOutcome(false, note)
                } else {
                    val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                    MeshRelayOutcome(true, note, JSONObject().put("jpeg_b64", b64))
                }
            }

            "set_gaming_relay" -> {
                val enabled = payload.optBoolean("gaming_toast_relay", false)
                gamingToastRelayEnabled.set(enabled)
                val dndNote = if (payload.has("enable_dnd")) {
                    val wantDnd = payload.optBoolean("enable_dnd", false)
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    if (nm != null && nm.isNotificationPolicyAccessGranted) {
                        nm.setInterruptionFilter(
                            if (wantDnd) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                            else NotificationManager.INTERRUPTION_FILTER_ALL
                        )
                        if (wantDnd) " Do Not Disturb enabled." else " Do Not Disturb disabled."
                    } else {
                        " (Grant Do Not Disturb access in Android settings to also auto-toggle DND.)"
                    }
                } else ""
                val stateLabel = if (enabled) "enabled" else "disabled"
                MeshRelayOutcome(true, "Gaming Mode urgent toast relay $stateLabel on $selfName.$dndNote")
            }

            else -> MeshRelayOutcome(false, "Unsupported Android mesh action '$action'.")
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireBriefScreenWakeLock(tagSuffix: String): PowerManager.WakeLock? = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
        val wl = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "jarvis:remote_$tagSuffix"
        )
        wl.setReferenceCounted(false)
        wl.acquire(10_000L)
        wl
    }.getOrNull()

    private fun releaseWakeLockSafely(wl: PowerManager.WakeLock?) {
        if (wl == null) return
        runCatching { if (wl.isHeld) wl.release() }
    }

    private fun resolveSenderDisplayName(senderDeviceId: String): String {
        if (senderDeviceId.isBlank()) return "J.A.R.V.I.S. Mesh"
        return _meshDevices.value.firstOrNull { it.deviceId == senderDeviceId }?.displayName
            ?: "Mesh Peer"
    }

    private fun handleLocalIntercom(senderName: String, message: String, language: String) {
        postMeshNotification("Intercom from $senderName", message)
        onInboundIntercom?.invoke(senderName, message, language)
    }

    private fun showRemoteInspectionPrivacyIndicator(kind: String, senderDeviceId: String) {
        val sender = resolveSenderDisplayName(senderDeviceId)
        val banner = "$kind inspected via Mesh by $sender"
        postMeshNotification("J.A.R.V.I.S. Mesh Privacy", banner)
        Handler(Looper.getMainLooper()).post {
            runCatching { Toast.makeText(context, banner, Toast.LENGTH_LONG).show() }
        }
    }

    fun syncClipboardAutoSyncListener() {
        val enabled = settingsStore.current().liveClipboardAutoSync
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@post
                if (enabled) {
                    if (clipboardListenerRegistered.compareAndSet(false, true)) {
                        val listener = ClipboardManager.OnPrimaryClipChangedListener {
                            handleLocalClipboardChanged(cm)
                        }
                        primaryClipChangedListener = listener
                        cm.addPrimaryClipChangedListener(listener)
                        Log.i(TAG, "Opt-in Live Clipboard Auto-Sync listener registered.")
                    }
                } else {
                    if (clipboardListenerRegistered.compareAndSet(true, false)) {
                        primaryClipChangedListener?.let { cm.removePrimaryClipChangedListener(it) }
                        primaryClipChangedListener = null
                        Log.i(TAG, "Live Clipboard Auto-Sync listener unregistered.")
                    }
                }
            }
        }
    }

    private fun handleLocalClipboardChanged(cm: ClipboardManager) {
        val s = settingsStore.current()
        if (!s.liveClipboardAutoSync || allActiveLinks().isEmpty()) return
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return
        if (clip.itemCount <= 0) return

        val isSensitive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
        } else false

        val text = runCatching { clip.getItemAt(0).coerceToText(context)?.toString().orEmpty() }.getOrDefault("")
        val fgPkg = JarvisAccessibilityService.currentForegroundPackage
        val sha = clipboardGuard.shouldBroadcastLocalClip(
            text = text,
            liveAutoSyncEnabled = true,
            isSensitiveClip = isSensitive,
            foregroundPackage = fgPkg
        ) ?: return

        scope.launch {
            val msg = wrapEnvelope("clipboard_push", toDeviceId = "*") {
                put("text", text)
                put("sha256", sha)
                put("auto_sync", true)
            }
            broadcastToAllLinks(msg)
        }
    }

    private fun registerNetworkRoamingCallback() {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            if (connectivityCallback != null) return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    endpointBackoff.resetAll()
                    scope.launch {
                        delay(800L)
                        refreshSelfTelemetryInRepo()
                        broadcastHeartbeatToAllLinks()
                        connectMissingMeshPeers()
                        publishLiveMeshDevices()
                    }
                }
                override fun onLost(network: Network) {
                    scope.launch {
                        delay(800L)
                        refreshSelfTelemetryInRepo()
                        connectMissingMeshPeers()
                        publishLiveMeshDevices()
                    }
                }
            }
            connectivityCallback = cb
            cm.registerDefaultNetworkCallback(cb)
        }
    }

    private fun unregisterNetworkRoamingCallback() {
        val cb = connectivityCallback ?: return
        connectivityCallback = null
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        }
    }

    private fun postMeshNotification(title: String, body: String) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channelId = "jarvis_mesh_alerts"
            if (nm.getNotificationChannel(channelId) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(channelId, "J.A.R.V.I.S. Mesh Alerts", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val notif = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .build()
            nm.notify((title + body).hashCode(), notif)
        }
    }

    private fun saveBeamedFileAndNotify(
        filename: String,
        mimeType: String,
        bytes: ByteArray,
        openAfter: Boolean
    ): MeshRelayOutcome = runCatching {
        val selfName = settingsStore.current().effectiveDeviceName()
        val isImage = mimeType.startsWith("image/", ignoreCase = true)
        val collection = if (isImage) {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }
        val relPath = if (isImage) {
            "${Environment.DIRECTORY_PICTURES}/Jarvis"
        } else {
            "${Environment.DIRECTORY_DOWNLOADS}/Jarvis"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values)
            ?: return MeshRelayOutcome(false, "Could not create MediaStore entry for $filename.")
        resolver.openOutputStream(uri)?.use { it.write(bytes) }
            ?: return MeshRelayOutcome(false, "Could not write beamed file $filename.")
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        postBeamedFileNotification(filename, relPath, viewIntent)
        if (openAfter) {
            InstalledAppsRepository.startActivityWithBalFallback(context, viewIntent)
        }
        MeshRelayOutcome(true, "Saved '$filename' (${bytes.size / 1024} KB) to $relPath on $selfName.")
    }.getOrElse { err ->
        MeshRelayOutcome(false, "Failed to save beamed file '$filename': ${err.message}")
    }

    private fun postBeamedFileNotification(filename: String, folder: String, viewIntent: Intent) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channelId = "jarvis_file_beam"
            if (nm.getNotificationChannel(channelId) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(channelId, "J.A.R.V.I.S. File Beam", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val pi = PendingIntent.getActivity(
                context,
                filename.hashCode(),
                viewIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Received via J.A.R.V.I.S. Mesh")
                .setContentText("$filename · $folder")
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(filename.hashCode(), notif)
        }
    }

    /** Plays an unmistakable 3-pulse Stark sonar alarm via USAGE_ALARM so Find/Ping cuts through silent mode. */
    private fun playPhoneLocatorAlarm() {
        runCatching {
            val sr = 24_000
            val pulseSamples = (sr * 0.22).toInt()
            val gapSamples = (sr * 0.12).toInt()
            val total = pulseSamples * 3 + gapSamples * 2
            val pcm = ShortArray(total)
            for (p in 0 until 3) {
                val base = p * (pulseSamples + gapSamples)
                for (i in 0 until pulseSamples) {
                    val t = i.toDouble() / pulseSamples
                    val env = sin(PI * t)
                    val sec = i.toDouble() / sr
                    val s = (0.65 * sin(2.0 * PI * 920.0 * sec) + 0.35 * sin(2.0 * PI * 1380.0 * sec)) * env * 0.85
                    pcm[base + i] = (s * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            track.play()
            Thread.sleep((total * 1000L / sr) + 120L)
            track.stop()
            track.release()
        }
    }

    private fun startMdnsDiscovery() {
        runCatching {
            val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = mgr
            val meshListener = buildDiscoveryListener(mgr, "jarvis-mesh")
            val legacyListener = buildDiscoveryListener(mgr, "jarvis-link")
            meshDiscoveryListener = meshListener
            legacyDiscoveryListener = legacyListener
            mgr.discoverServices(MDNS_MESH_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, meshListener)
            mgr.discoverServices(MDNS_LEGACY_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, legacyListener)
        }
    }

    private fun buildDiscoveryListener(mgr: NsdManager, keyword: String): NsdManager.DiscoveryListener =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains(keyword)) return
                @Suppress("DEPRECATION")
                mgr.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val host = info.host?.hostAddress ?: return
                        val port = info.port
                        if (port > 0 && host.isNotBlank()) {
                            val resolved = "http://$host:$port"
                            if (isSelfEndpoint(resolved)) return
                            Log.i(TAG, "mDNS discovered Jarvis peer ($keyword) at $resolved")
                            endpointBackoff.resetEndpoint(resolved)
                            discoveredEndpoints[resolved] = System.currentTimeMillis()
                            discoveredBaseUrl = resolved
                            val s = settingsStore.current()
                            if (s.pcBridgeToken.isNotBlank() && !outboundLinks.containsKey(resolved)) {
                                scope.launch { connectMissingMeshPeers() }
                            }
                        }
                    }
                })
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

    fun shutdown() {
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        unregisterNetworkRoamingCallback()
        Handler(Looper.getMainLooper()).post {
            if (clipboardListenerRegistered.compareAndSet(true, false)) {
                runCatching {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    primaryClipChangedListener?.let { cm?.removePrimaryClipChangedListener(it) }
                    primaryClipChangedListener = null
                }
            }
        }
        outboundLinks.values.forEach { it.close("shutdown") }
        outboundLinks.clear()
        inboundLinks.values.forEach { it.close("shutdown") }
        inboundLinks.clear()
        runCatching { hostServer.stop() }
        meshDiscoveryListener?.let { l -> runCatching { nsdManager?.stopServiceDiscovery(l) } }
        legacyDiscoveryListener?.let { l -> runCatching { nsdManager?.stopServiceDiscovery(l) } }
    }

    companion object {
        private const val TAG = "JarvisMesh"
        const val MDNS_MESH_SERVICE_TYPE = "_jarvis-mesh._tcp."
        const val MDNS_LEGACY_SERVICE_TYPE = "_jarvis-link._tcp."
        private const val ARBITRATION_WINDOW_MS = 65L
        private const val RELAY_TIMEOUT_MS = 22_000L
        private const val MEDIA_RELAY_TIMEOUT_MS = 45_000L
        const val DIRECTIVE_IDLE_TIMEOUT_MS = 95_000L
        const val DIRECTIVE_HARD_CAP_MS = 180_000L
        private const val PEER_ONLINE_FRESHNESS_MS = 75_000L
        const val MAX_BEAM_FILE_BYTES = 25 * 1024 * 1024
        const val CONVERSATION_CONTINUITY_WINDOW_MS = 30L * 60L * 1000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val UI_APP_TOOL_NAMES = setOf(
            "open_app", "open_url", "web_search", "navigate_to", "send_whatsapp",
            "play_music", "switch_spotify_device", "locate_and_tap", "read_screen",
            "tap_element", "tap_coordinates", "type_text", "scroll_screen",
            "global_action", "analyze_screen_vision", "alexa_app_command", "open_system_panel"
        )

        fun formatToolListPayload(
            deviceName: String,
            specs: List<ToolSpec>,
            filter: String = ""
        ): MeshRelayOutcome {
            val cleanFilter = filter.trim().lowercase()
            val filtered = if (cleanFilter.isBlank()) {
                specs
            } else {
                specs.filter { spec ->
                    spec.name.lowercase().contains(cleanFilter) ||
                        spec.description.lowercase().contains(cleanFilter)
                }
            }
            val toolsArray = JSONArray()
            filtered.forEach { spec ->
                val paramsArr = JSONArray()
                spec.params.forEach { p ->
                    paramsArr.put(
                        JSONObject()
                            .put("name", p.name)
                            .put("type", p.type)
                            .put("required", p.required)
                    )
                }
                toolsArray.put(
                    JSONObject()
                        .put("name", spec.name)
                        .put("description", spec.description)
                        .put("risk", spec.defaultRisk.name.lowercase())
                        .put("params", paramsArr)
                )
            }
            val formattedList = if (filtered.isEmpty()) {
                if (cleanFilter.isBlank()) "No tools registered on $deviceName."
                else "No tools on $deviceName matched filter '$filter'."
            } else {
                "$deviceName tools (${filtered.size}):\n" + filtered.joinToString("\n") { spec ->
                    val paramSig = spec.params.joinToString(", ") { p ->
                        if (p.required) "${p.name}*" else p.name
                    }
                    "- ${spec.name}($paramSig) [${spec.defaultRisk.name.lowercase()}]: ${spec.description.take(120)}"
                }
            }
            return MeshRelayOutcome(
                success = true,
                output = formattedList,
                data = JSONObject().put("tools", toolsArray)
            )
        }

        fun parseInvokeToolArguments(payload: JSONObject): JSONObject {
            payload.optJSONObject("arguments")?.let { return it }
            val rawArgs = payload.opt("arguments")
            if (rawArgs is String && rawArgs.trim().startsWith("{")) {
                runCatching { return JSONObject(rawArgs.trim()) }
            }
            val argsJson = payload.optString("arguments_json").trim()
            if (argsJson.startsWith("{")) {
                runCatching { return JSONObject(argsJson) }
            }
            return JSONObject()
        }

        fun parseConfirmActionPayload(payload: JSONObject): Pair<String, Boolean>? {
            val explicitId = payload.optString("confirm_id").trim()
            if (explicitId.isNotBlank() && payload.has("approved")) {
                return explicitId to payload.optBoolean("approved", false)
            }
            val rawVal = payload.optString("value").trim()
            if (rawVal.contains(":")) {
                val cid = rawVal.substringBefore(":").trim()
                val verb = rawVal.substringAfter(":").trim().lowercase()
                if (cid.isNotBlank()) {
                    val approved = verb in setOf("approve", "approved", "yes", "true", "confirm", "allow", "1")
                    return cid to approved
                }
            }
            if (explicitId.isNotBlank()) {
                return explicitId to payload.optBoolean("approved", false)
            }
            return null
        }

        fun findDeviceWithCapability(
            devices: List<MeshDeviceRecord>,
            capability: String,
            selfDeviceId: String = "",
            includeSelf: Boolean = true
        ): MeshDeviceRecord? {
            val needle = capability.trim().lowercase()
            if (needle.isEmpty()) return null
            val candidates = devices.filter { dev ->
                !dev.revoked &&
                    dev.online &&
                    (includeSelf || (!dev.isSelf && dev.deviceId != selfDeviceId)) &&
                    dev.capabilities.any { it.equals(needle, ignoreCase = true) }
            }
            if (candidates.isEmpty()) return null
            return candidates.sortedWith(
                compareByDescending<MeshDeviceRecord> { includeSelf && (it.isSelf || it.deviceId == selfDeviceId) }
                    .thenByDescending { it.lastSeenMs }
            ).first()
        }

        private fun guessMimeType(filename: String): String = when (filename.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "pdf" -> "application/pdf"
            "txt", "md", "log" -> "text/plain"
            "json" -> "application/json"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }

        /** Identical deterministic winner rule shared with windows-app/backend/jarvis_win/link/arbitration.py */
        fun resolveWakeWinner(local: WakeClaim, peer: WakeClaim): String {
            if (local.screenUnlocked != peer.screenUnlocked) {
                return if (local.screenUnlocked) local.device else peer.device
            }
            if (abs(local.peakRms - peer.peakRms) > 0.015f) {
                return if (local.peakRms > peer.peakRms) local.device else peer.device
            }
            if (local.userActiveLast30s != peer.userActiveLast30s) {
                return if (local.userActiveLast30s) local.device else peer.device
            }
            return if (local.device == "laptop" || peer.device == "laptop") "laptop"
            else minOf(local.device, peer.device)
        }

        fun sanitizeFilename(raw: String): String {
            val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
            val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_")
            return cleaned.ifBlank { "jarvis_beam.bin" }.take(120)
        }

        /**
         * Pure-Kotlin parser supporting BOTH v5.0.0 `jarvis-mesh://v2?...` AND legacy `jarvis-pair://v1?...`.
         * Uses `URLDecoder` (no `android.net.Uri` dependency) so it works identically on Android & JVM unit tests.
         */
        fun parsePairingUri(raw: String): ParsedPairingQr? {
            val trimmed = raw.trim()
            val isMeshV2 = trimmed.startsWith("jarvis-mesh://")
            val isLegacyV1 = trimmed.startsWith("jarvis-pair://")
            if (!isMeshV2 && !isLegacyV1) return null

            val query = trimmed.substringAfter('?', "")
            if (query.isBlank()) return null

            val params = LinkedHashMap<String, String>()
            for (pair in query.split('&')) {
                if (pair.isBlank()) continue
                val eq = pair.indexOf('=')
                val k = if (eq >= 0) pair.substring(0, eq) else pair
                val v = if (eq >= 0) pair.substring(eq + 1) else ""
                val decK = runCatching { URLDecoder.decode(k, StandardCharsets.UTF_8.name()) }.getOrDefault(k)
                val decV = runCatching { URLDecoder.decode(v, StandardCharsets.UTF_8.name()) }.getOrDefault(v)
                params[decK] = decV
            }

            val host = params["host"]?.trim().orEmpty()
            val port = params["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 8765
            val tok = params["tok"]?.trim().orEmpty()
            if (host.isBlank() || tok.isBlank()) return null

            return ParsedPairingQr(
                host = host,
                port = port,
                mdnsHost = params["mdns"]?.trim().orEmpty(),
                token = tok,
                ephemeralKeyB64 = params["ek"]?.trim().orEmpty(),
                pcId = params["id"]?.trim().orEmpty(),
                vpnHost = params["vpn"]?.trim().orEmpty(),
                meshId = params["mid"]?.trim().orEmpty(),
                displayName = params["name"]?.trim().orEmpty(),
                deviceType = params["type"]?.trim()?.lowercase().orEmpty(),
                platform = params["plat"]?.trim()?.lowercase().orEmpty(),
                isMeshV2 = isMeshV2
            )
        }

        const val OUTBOUND_WS_CONNECT_TIMEOUT_MS = 2_500L

        fun encryptBootstrapBundle(ekUrlSafeB64: String, payload: JSONObject): Pair<String, String> =
            MeshCrypto.encryptAesGcm(ekUrlSafeB64, payload)
    }
}
