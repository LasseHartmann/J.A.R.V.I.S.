package com.jarvis.assistant.link

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import com.jarvis.assistant.BuildConfig
import com.jarvis.assistant.agent.JarvisOrchestrator
import com.jarvis.assistant.agent.JarvisSettings
import com.jarvis.assistant.agent.PendingConfirmation
import com.jarvis.assistant.data.JarvisRepository
import com.jarvis.assistant.data.SecureSettingsStore
import com.jarvis.assistant.device.CameraPeekHelper
import com.jarvis.assistant.device.DeviceTelemetryMonitor
import com.jarvis.assistant.services.ReminderScheduler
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
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

data class PcLinkState(
    val connected: Boolean = false,
    val pcName: String = "",
    val pcEndpoint: String = "",
    val pairingStatus: String = "",
    val isPairing: Boolean = false
)

data class WakeClaim(
    val device: String, // "phone" | "laptop"
    val peakRms: Float,
    val screenUnlocked: Boolean,
    val userActiveLast30s: Boolean,
    val tsMs: Long
)

data class ParsedPairingQr(
    val host: String,
    val port: Int,
    val mdnsHost: String,
    val token: String,
    val ephemeralKeyB64: String,
    val pcId: String
) {
    val baseUrl: String get() = "http://$host:$port"
}

/**
 * Bidirectional Android <-> J.A.R.V.I.S. for Windows link:
 *  - mDNS (_jarvis-link._tcp.) auto-discovery on home Wi-Fi with Tailscale/saved-URL fallback
 *  - Persistent authenticated WebSocket (/ws/phone)
 *  - 1-Scan QR pairing + AES-256-GCM encrypted bootstrap transfer
 *  - Real-time CRDT sync (memories, custom protocols, reminders)
 *  - <65ms Smart Dual-Device Wake Arbitration
 *  - Inbound relay handler (Find My Phone loud locator alarm + remote voice directives)
 */
class JarvisPcLinkClient(
    private val context: Context,
    private val settingsStore: SecureSettingsStore,
    private val repository: JarvisRepository,
    private val telemetryMonitor: DeviceTelemetryMonitor,
    private val orchestratorProvider: () -> JarvisOrchestrator
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // Required for long-lived WebSocket
        .writeTimeout(10, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(PcLinkState())
    val state: StateFlow<PcLinkState> = _state.asStateFlow()

    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var discoveredBaseUrl: String? = null
    @Volatile
    private var recentPeerClaim: WakeClaim? = null
    @Volatile
    private var recentPeerClaimAtMs: Long = 0L
    @Volatile
    private var pendingPeerWaiter: CompletableDeferred<WakeClaim>? = null

    @Volatile
    var onRemoteCancel: (() -> Unit)? = null

    @Volatile
    var onRemoteConfirmPrompt: (suspend (tool: String, summary: String) -> Boolean)? = null

    private val gamingToastRelayEnabled = AtomicBoolean(false)
    private val activeLaptopDirectiveCount = AtomicInteger(0)
    private val activeRemoteConfirmId = AtomicReference<String?>(null)

    private var reconnectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun isGamingToastRelayEnabled(): Boolean = gamingToastRelayEnabled.get() && webSocket != null

    fun setGamingToastRelayEnabled(enabled: Boolean) {
        gamingToastRelayEnabled.set(enabled)
    }

    fun sendCancelRelay() {
        val ws = webSocket ?: return
        runCatching {
            ws.send(
                JSONObject()
                    .put("type", "cancel_relay")
                    .put("ts_ms", System.currentTimeMillis())
                    .toString()
            )
        }
    }

    fun forwardUrgentNotification(appName: String, title: String, text: String) {
        val ws = webSocket ?: return
        if (!gamingToastRelayEnabled.get()) return
        runCatching {
            ws.send(
                JSONObject()
                    .put("type", "phone_notification")
                    .put("app", appName.take(60))
                    .put("title", title.take(120))
                    .put("text", text.take(220))
                    .toString()
            )
        }
    }

    /**
     * When the Windows laptop triggered a phone directive that hits a sensitive Hard Safety Rail,
     * forwards the confirmation prompt directly to the laptop so the user confirms on the PC.
     */
    fun tryForwardConfirmationToLaptop(pending: PendingConfirmation): Boolean {
        val ws = webSocket ?: return false
        if (activeLaptopDirectiveCount.get() <= 0) return false
        val cid = "ph_cnf_${UUID.randomUUID().toString().take(8)}"
        activeRemoteConfirmId.set(cid)
        val summary = pending.detail.ifBlank { pending.title }
        return runCatching {
            ws.send(
                JSONObject()
                    .put("type", "confirm_prompt")
                    .put("confirm_id", cid)
                    .put("tool", pending.toolCall.name)
                    .put("summary", summary)
                    .toString()
            )
        }.getOrDefault(false)
    }

    fun start() {
        startMdnsDiscovery()
        if (reconnectJob?.isActive != true) {
            reconnectJob = scope.launch {
                var backoffMs = 2_500L
                while (isActive) {
                    val s = settingsStore.current()
                    val url = resolveActiveBaseUrl(s)
                    val tok = s.pcBridgeToken.trim()
                    if (url.isNotBlank() && tok.isNotBlank() && webSocket == null) {
                        connectWebSocket(url, tok)
                        backoffMs = (backoffMs * 2).coerceAtMost(20_000L)
                    } else if (webSocket != null) {
                        backoffMs = 3_000L
                    }
                    delay(backoffMs)
                }
            }
        }
    }

    fun reconnectNow() {
        webSocket?.close(1000, "reconnecting")
        webSocket = null
        scope.launch {
            val s = settingsStore.current()
            val tok = s.pcBridgeToken.trim()
            if (tok.isBlank() || s.pcBridgeUrl.trim().isBlank()) {
                discoveredBaseUrl = null
                _state.value = PcLinkState()
                return@launch
            }
            val url = resolveActiveBaseUrl(s)
            if (url.isNotBlank()) {
                connectWebSocket(url, tok)
            }
        }
    }

    fun resolveActiveBaseUrl(settings: JarvisSettings = settingsStore.current()): String {
        val disc = discoveredBaseUrl?.trim()?.trimEnd('/')
        if (!disc.isNullOrBlank()) return disc
        return settings.pcBridgeUrl.trim().trimEnd('/')
    }

    fun pushSyncSnapshotAsync() {
        val ws = webSocket ?: return
        scope.launch {
            val snap = repository.exportSyncSnapshot()
            val msg = JSONObject()
                .put("type", "sync_delta")
                .put("payload", snap)
            ws.send(msg.toString())
        }
    }

    /**
     * <65ms Smart Dual-Device Wake Arbitration.
     * Returns true if this phone should wake; returns false if the linked laptop won.
     */
    suspend fun arbitratePhoneWake(peakRms: Float, screenUnlocked: Boolean): Boolean {
        val ws = webSocket ?: return true
        val now = System.currentTimeMillis()
        val local = WakeClaim(
            device = "phone",
            peakRms = peakRms,
            screenUnlocked = screenUnlocked,
            userActiveLast30s = screenUnlocked,
            tsMs = now
        )
        val payload = JSONObject()
            .put("type", "wake_claim")
            .put("device", local.device)
            .put("peak_rms", local.peakRms.toDouble())
            .put("screen_unlocked", local.screenUnlocked)
            .put("user_active_last_30s", local.userActiveLast30s)
            .put("ts_ms", local.tsMs)
        runCatching { ws.send(payload.toString()) }

        // Check if laptop claim already arrived in the last 350ms
        val earlyPeer = recentPeerClaim
        if (earlyPeer != null && (now - recentPeerClaimAtMs) <= 350L) {
            recentPeerClaim = null
            val winner = resolveWakeWinner(local, earlyPeer)
            Log.i(TAG, "Wake arbitration (early peer): winner=$winner (phoneRms=$peakRms, pcRms=${earlyPeer.peakRms})")
            return winner == "phone"
        }

        val deferred = CompletableDeferred<WakeClaim>()
        pendingPeerWaiter = deferred
        val peer = try {
            withTimeoutOrNull(ARBITRATION_WINDOW_MS) { deferred.await() }
        } finally {
            pendingPeerWaiter = null
        }

        if (peer == null) return true
        val winner = resolveWakeWinner(local, peer)
        Log.i(TAG, "Wake arbitration (dual): winner=$winner (phoneUnlocked=$screenUnlocked, pcUnlocked=${peer.screenUnlocked})")
        return winner == "phone"
    }

    /**
     * Parses a QR code from J.A.R.V.I.S. for Windows, saves link credentials,
     * optionally transfers encrypted API keys/voiceprint/memories, and connects WebSocket.
     */
    suspend fun pairFromQrUri(rawUri: String, syncSecretsAndData: Boolean): Result<String> = withContext(Dispatchers.IO) {
        val parsed = parsePairingUri(rawUri)
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid Jarvis QR code."))

        _state.value = _state.value.copy(isPairing = true, pairingStatus = "Connecting to ${parsed.host}...")
        settingsStore.update {
            it.copy(
                pcBridgeUrl = parsed.baseUrl,
                pcBridgeToken = parsed.token
            )
        }
        discoveredBaseUrl = parsed.baseUrl

        var summary = "Linked to ${parsed.mdnsHost.ifBlank { parsed.host }}"
        if (syncSecretsAndData && parsed.ephemeralKeyB64.isNotBlank()) {
            _state.value = _state.value.copy(pairingStatus = "Transferring encrypted keys & voiceprint...")
            val s = settingsStore.current()
            val bundle = JSONObject().apply {
                put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                if (s.geminiApiKey.isNotBlank()) put("gemini_api_key", s.geminiApiKey)
                put("gemini_model", s.geminiModel)
                put("voice_profile", s.voiceProfile.name)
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
                put("sync_snapshot", repository.exportSyncSnapshot())
            }

            val encrypted = encryptBootstrapBundle(parsed.ephemeralKeyB64, bundle)
            val body = JSONObject()
                .put("iv", encrypted.first)
                .put("ciphertext", encrypted.second)
                .toString()
                .toRequestBody(JSON_MEDIA_TYPE)

            val req = Request.Builder()
                .url("${parsed.baseUrl}/pair/bootstrap")
                .header("Authorization", "Bearer ${parsed.token}")
                .post(body)
                .build()

            val postResult = runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    val txt = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code}: ${txt.take(140)}")
                    }
                    txt
                }
            }
            if (postResult.isFailure) {
                val err = postResult.exceptionOrNull()?.message ?: "Bootstrap transfer failed"
                _state.value = _state.value.copy(isPairing = false, pairingStatus = "Linked URL, bootstrap error: $err")
                reconnectNow()
                return@withContext Result.failure(IllegalStateException(err))
            }
            summary = "Paired & synced settings + voiceprint to ${parsed.mdnsHost.ifBlank { parsed.host }}"
        }

        _state.value = _state.value.copy(isPairing = false, pairingStatus = summary)
        reconnectNow()
        Result.success(summary)
    }

    private fun connectWebSocket(baseUrl: String, token: String) {
        val wsBase = baseUrl
            .replaceFirst("https://", "wss://", ignoreCase = true)
            .replaceFirst("http://", "ws://", ignoreCase = true)
        val wsUrl = "$wsBase/ws/phone?token=${Uri.encode(token)}"
        val req = Request.Builder()
            .url(wsUrl)
            .header("Authorization", "Bearer $token")
            .build()

        val ws = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                webSocket = ws
                _state.value = _state.value.copy(connected = true, pcEndpoint = baseUrl)
                Log.i(TAG, "Connected to J.A.R.V.I.S. for Windows at $baseUrl")
                sendHeartbeat(ws)
                pushSyncSnapshotAsync()
                startHeartbeatLoop(ws)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                scope.launch { handleServerMessage(ws, text) }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (webSocket === ws) {
                    webSocket = null
                    heartbeatJob?.cancel()
                    _state.value = _state.value.copy(connected = false)
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === ws) {
                    webSocket = null
                    heartbeatJob?.cancel()
                }
                _state.value = _state.value.copy(connected = false)
                Log.d(TAG, "PC link socket offline: ${t.message}")
            }
        })
        webSocket = ws
    }

    private fun startHeartbeatLoop(ws: WebSocket) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && webSocket === ws) {
                delay(25_000L)
                if (webSocket === ws) sendHeartbeat(ws)
            }
        }
    }

    private fun sendHeartbeat(ws: WebSocket) {
        val t = runCatching { telemetryMonitor.refresh() }.getOrNull()
        val rems = repository.getRemindersSnapshot().count { it.active }
        val msg = JSONObject().apply {
            put("type", "heartbeat")
            put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            put("battery_pct", t?.batteryPercent ?: 0)
            put("charging", t?.isCharging ?: false)
            put("network", t?.networkLabel ?: "Wi-Fi")
            put("upcoming_reminders", rems)
            put("app_version", BuildConfig.VERSION_NAME)
        }
        ws.send(msg.toString())
    }

    private suspend fun handleServerMessage(ws: WebSocket, raw: String) {
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (msg.optString("type")) {
            "hello" -> {
                val host = msg.optString("hostname", "Windows PC")
                _state.value = _state.value.copy(connected = true, pcName = host)
            }

            "wake_claim" -> {
                val claim = WakeClaim(
                    device = msg.optString("device", "laptop"),
                    peakRms = msg.optDouble("peak_rms", 0.0).toFloat(),
                    screenUnlocked = msg.optBoolean("screen_unlocked", false),
                    userActiveLast30s = msg.optBoolean("user_active_last_30s", false),
                    tsMs = msg.optLong("ts_ms", System.currentTimeMillis())
                )
                recentPeerClaim = claim
                recentPeerClaimAtMs = System.currentTimeMillis()
                pendingPeerWaiter?.complete(claim)
            }

            "sync_delta" -> {
                val payload = msg.optJSONObject("payload") ?: return
                val changed = repository.mergeSyncSnapshot(payload)
                if (changed > 0) {
                    runCatching { ReminderScheduler.rescheduleAllActive(context, repository) }
                }
            }

            "confirm_reply" -> {
                val cid = msg.optString("confirm_id")
                val expected = activeRemoteConfirmId.get()
                if (expected == null || cid.isBlank() || cid == expected) {
                    activeRemoteConfirmId.set(null)
                    val approved = msg.optBoolean("approved", false)
                    orchestratorProvider().resolveConfirmation(approved)
                }
            }

            "confirm_prompt" -> {
                val cid = msg.optString("confirm_id")
                val tool = msg.optString("tool", "pc_action")
                val summary = msg.optString("summary", "confirm PC action")
                scope.launch {
                    val approved = runCatching {
                        onRemoteConfirmPrompt?.invoke(tool, summary) ?: false
                    }.getOrDefault(false)
                    val reply = JSONObject()
                        .put("type", "confirm_reply")
                        .put("confirm_id", cid)
                        .put("approved", approved)
                    runCatching { ws.send(reply.toString()) }
                }
            }

            "cancel_relay" -> {
                Log.i(TAG, "Received cross-device cancel_relay from Windows PC!")
                onRemoteCancel?.invoke()
            }

            "relay_tool" -> {
                val rid = msg.optString("request_id")
                val action = msg.optString("action").lowercase()
                val payload = msg.optJSONObject("payload") ?: JSONObject()
                scope.launch {
                    val outcome = executeInboundLaptopRelay(action, payload)
                    val reply = JSONObject()
                        .put("type", "relay_result")
                        .put("request_id", rid)
                        .put("success", outcome.success)
                        .put("output", outcome.output)
                    outcome.data?.let { reply.put("data", it) }
                    ws.send(reply.toString())
                }
            }
        }
    }

    private data class RelayOutcome(
        val success: Boolean,
        val output: String,
        val data: JSONObject? = null
    )

    private suspend fun executeInboundLaptopRelay(action: String, payload: JSONObject): RelayOutcome {
        return when (action) {
            "ring_locator" -> {
                playPhoneLocatorAlarm()
                RelayOutcome(true, "Ringing Stark locator beacon on ${Build.MODEL}.")
            }

            "run_directive" -> {
                val directive = payload.optString("directive").trim()
                if (directive.isBlank()) return RelayOutcome(false, "Empty phone directive.")
                activeLaptopDirectiveCount.incrementAndGet()
                try {
                    val orch = orchestratorProvider()
                    val outcome = orch.processUserInput(directive, emptyList())
                    RelayOutcome(true, outcome.reply.ifBlank { "Executed on phone." })
                } catch (err: Throwable) {
                    RelayOutcome(false, "Phone execution error: ${err.message}")
                } finally {
                    activeLaptopDirectiveCount.decrementAndGet()
                    activeRemoteConfirmId.set(null)
                }
            }

            "open_url" -> {
                val rawUrl = payload.optString("url").trim()
                if (rawUrl.isBlank()) return RelayOutcome(false, "Missing URL for handoff.")
                val url = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) rawUrl else "https://$rawUrl"
                runCatching {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    RelayOutcome(true, "Opened $url on ${Build.MODEL}.")
                }.getOrElse { err ->
                    RelayOutcome(false, "Could not open URL on phone: ${err.message}")
                }
            }

            "navigate_to" -> {
                val dest = payload.optString("destination").trim()
                if (dest.isBlank()) return RelayOutcome(false, "Missing navigation destination.")
                val mode = payload.optString("travel_mode", "driving").trim().lowercase()
                val encodedDest = Uri.encode(dest)
                val navUri = when (mode) {
                    "transit" -> Uri.parse("https://www.google.com/maps/dir/?api=1&destination=$encodedDest&travelmode=transit")
                    "walking" -> Uri.parse("google.navigation:q=$encodedDest&mode=w")
                    "bicycling" -> Uri.parse("google.navigation:q=$encodedDest&mode=b")
                    else -> Uri.parse("google.navigation:q=$encodedDest&mode=d")
                }
                runCatching {
                    val intent = Intent(Intent.ACTION_VIEW, navUri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (mode != "transit") setPackage("com.google.android.apps.maps")
                    }
                    runCatching { context.startActivity(intent) }.getOrElse {
                        val fallback = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://www.google.com/maps/dir/?api=1&destination=$encodedDest&travelmode=$mode")
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(fallback)
                    }
                    RelayOutcome(true, "Started Google Maps $mode navigation to $dest on ${Build.MODEL}.")
                }.getOrElse { err ->
                    RelayOutcome(false, "Could not launch navigation on phone: ${err.message}")
                }
            }

            "set_clipboard" -> {
                val text = payload.optString("text")
                if (text.isBlank()) return RelayOutcome(false, "Missing text for phone clipboard.")
                withContext(Dispatchers.Main) {
                    runCatching {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("J.A.R.V.I.S.", text))
                        RelayOutcome(true, "Copied ${text.length} characters to your phone's clipboard.")
                    }.getOrElse { err ->
                        RelayOutcome(false, "Failed to set phone clipboard: ${err.message}")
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
                            RelayOutcome(
                                false,
                                "Phone clipboard is empty (or Android blocked background clipboard read while Jarvis is not on screen)."
                            )
                        } else {
                            RelayOutcome(true, text, JSONObject().put("text", text.take(8000)))
                        }
                    }.getOrElse { err ->
                        RelayOutcome(false, "Could not read phone clipboard: ${err.message}")
                    }
                }
            }

            "receive_file" -> {
                val filename = sanitizeFilename(payload.optString("filename", "jarvis_beam_${System.currentTimeMillis()}.bin"))
                val mimeType = payload.optString("mime_type", "application/octet-stream").ifBlank { "application/octet-stream" }
                val dataB64 = payload.optString("data_b64")
                val openAfter = payload.optBoolean("open_after", false)
                if (dataB64.isBlank()) return RelayOutcome(false, "Empty file payload.")
                val bytes = runCatching { Base64.decode(dataB64, Base64.DEFAULT) }.getOrNull()
                    ?: return RelayOutcome(false, "Invalid base64 file payload.")
                if (bytes.size > 15 * 1024 * 1024) {
                    return RelayOutcome(false, "File exceeds 15 MB Wi-Fi beam limit.")
                }
                saveBeamedFileAndNotify(filename, mimeType, bytes, openAfter)
            }

            "camera_peek" -> {
                val lens = payload.optString("lens", "back").trim().lowercase()
                val (jpeg, note) = CameraPeekHelper.captureCameraJpeg(context, lens = lens, maxDimension = 1080)
                if (jpeg == null) {
                    RelayOutcome(false, note)
                } else {
                    val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
                    RelayOutcome(true, note, JSONObject().put("jpeg_b64", b64))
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
                        if (wantDnd) " Phone Do Not Disturb enabled." else " Phone Do Not Disturb disabled."
                    } else {
                        " (Grant Do Not Disturb access in Android settings to also auto-toggle DND.)"
                    }
                } else ""
                val stateLabel = if (enabled) "enabled" else "disabled"
                RelayOutcome(true, "Gaming Mode urgent toast relay $stateLabel on ${Build.MODEL}.$dndNote")
            }

            else -> RelayOutcome(false, "Unsupported phone relay action '$action'.")
        }
    }

    private fun saveBeamedFileAndNotify(
        filename: String,
        mimeType: String,
        bytes: ByteArray,
        openAfter: Boolean
    ): RelayOutcome = runCatching {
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
            ?: return RelayOutcome(false, "Could not create MediaStore entry for $filename.")
        resolver.openOutputStream(uri)?.use { it.write(bytes) }
            ?: return RelayOutcome(false, "Could not write beamed file $filename.")
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        postBeamedFileNotification(filename, relPath, viewIntent)
        if (openAfter) {
            runCatching { context.startActivity(viewIntent) }
        }
        RelayOutcome(true, "Saved '$filename' (${bytes.size / 1024} KB) to $relPath on ${Build.MODEL}.")
    }.getOrElse { err ->
        RelayOutcome(false, "Failed to save beamed file '$filename': ${err.message}")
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
                .setContentTitle("Received from PC")
                .setContentText("$filename · $folder")
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(filename.hashCode(), notif)
        }
    }

    /** Plays an unmistakable 3-pulse Stark sonar alarm via USAGE_ALARM so Find My Phone cuts through silent mode. */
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
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}
                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (!serviceInfo.serviceType.contains("jarvis-link")) return
                    @Suppress("DEPRECATION")
                    mgr.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = info.host?.hostAddress ?: return
                            val port = info.port
                            if (port > 0 && host.isNotBlank()) {
                                val resolved = "http://$host:$port"
                                Log.i(TAG, "mDNS discovered Jarvis Windows at $resolved")
                                discoveredBaseUrl = resolved
                                if (webSocket == null && settingsStore.current().pcBridgeToken.isNotBlank()) {
                                    reconnectNow()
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
            discoveryListener = listener
            mgr.discoverServices(MDNS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    fun shutdown() {
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        webSocket?.close(1000, "shutdown")
        webSocket = null
        discoveryListener?.let { l -> runCatching { nsdManager?.stopServiceDiscovery(l) } }
    }

    companion object {
        private const val TAG = "JarvisPcLink"
        private const val MDNS_SERVICE_TYPE = "_jarvis-link._tcp."
        private const val ARBITRATION_WINDOW_MS = 65L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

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

        fun parsePairingUri(raw: String): ParsedPairingQr? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("jarvis-pair://")) return null
            val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
            val host = uri.getQueryParameter("host")?.trim().orEmpty()
            val port = uri.getQueryParameter("port")?.toIntOrNull() ?: 8765
            val tok = uri.getQueryParameter("tok")?.trim().orEmpty()
            if (host.isBlank() || tok.isBlank()) return null
            return ParsedPairingQr(
                host = host,
                port = port,
                mdnsHost = uri.getQueryParameter("mdns")?.trim().orEmpty(),
                token = tok,
                ephemeralKeyB64 = uri.getQueryParameter("ek")?.trim().orEmpty(),
                pcId = uri.getQueryParameter("id")?.trim().orEmpty()
            )
        }

        fun encryptBootstrapBundle(ekUrlSafeB64: String, payload: JSONObject): Pair<String, String> {
            val padded = ekUrlSafeB64 + "=".repeat((4 - ekUrlSafeB64.length % 4) % 4)
            val keyBytes = Base64.decode(padded, Base64.URL_SAFE)
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            val ciphertext = cipher.doFinal(payload.toString().toByteArray(Charsets.UTF_8))
            val flags = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            return Base64.encodeToString(iv, flags) to Base64.encodeToString(ciphertext, flags)
        }
    }
}
