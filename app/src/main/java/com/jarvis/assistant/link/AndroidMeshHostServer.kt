package com.jarvis.assistant.link

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.jarvis.assistant.agent.MeshCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin embedded LAN Mesh Host Server for Android (ZERO external Gradle deps).
 *
 * Implements HTTP/1.1 + RFC 6455 WebSocket upgrade over `java.net.ServerSocket`:
 *  - `GET  /health`
 *  - `POST /pair/bootstrap` (AES-256-GCM bidirectional QR onboarding)
 *  - `POST /action` (HTTP action bridge for peers)
 *  - `WS   /ws/mesh` & `WS /ws/phone` (RFC 6455 bidirectional N-device mesh socket)
 *  - Advertises `_jarvis-mesh._tcp.` via Android `NsdManager` so iPads, Windows PCs,
 *    and other Android devices can connect directly even when all Windows PCs are off.
 */
class AndroidMeshHostServer(
    private val context: Context?,
    private val preferredPort: Int = DEFAULT_PORT,
    private val tokenValidator: (String) -> Boolean,
    private val healthInfoProvider: () -> JSONObject,
    private val onPairBootstrap: suspend (decryptedPeerBundle: JSONObject) -> JSONObject,
    private val onHttpAction: suspend (body: JSONObject) -> Pair<Boolean, JSONObject>,
    private val onWsConnected: (InboundMeshSession) -> Unit,
    private val onWsMessage: suspend (InboundMeshSession, String) -> Unit,
    private val onWsClosed: (InboundMeshSession) -> Unit
) {
    interface InboundMeshSession {
        val sessionId: String
        val remoteAddress: String
        var peerDeviceId: String?
        fun isOpen(): Boolean
        fun sendText(text: String): Boolean
        fun close(reason: String = "closing")
    }

    private val running = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = ConcurrentHashMap<String, SocketWsSession>()

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    var listeningPort: Int = 0
        private set

    @Volatile
    private var acceptJob: Job? = null
    @Volatile
    private var nsdManager: NsdManager? = null
    @Volatile
    private var registrationListener: NsdManager.RegistrationListener? = null

    @Volatile
    private var activeEphemeralKeyB64: String = ""
    @Volatile
    private var activeEphemeralKeyExpiresMs: Long = 0L

    fun isRunning(): Boolean = running.get() && listeningPort > 0

    fun getOrRotateEphemeralKey(forceNew: Boolean = false): String {
        val now = System.currentTimeMillis()
        if (!forceNew && activeEphemeralKeyB64.isNotBlank() && now < activeEphemeralKeyExpiresMs) {
            return activeEphemeralKeyB64
        }
        val key = MeshCrypto.generateMeshSecret()
        activeEphemeralKeyB64 = key
        activeEphemeralKeyExpiresMs = now + EPHEMERAL_KEY_TTL_MS
        return key
    }

    fun activeSessions(): List<InboundMeshSession> = sessions.values.filter { it.isOpen() }

    fun start(): Int {
        if (running.get() && listeningPort > 0) return listeningPort
        val ss = bindServerSocket(preferredPort) ?: return 0
        serverSocket = ss
        listeningPort = ss.localPort
        running.set(true)
        Log.i(TAG, "AndroidMeshHostServer listening on port $listeningPort")

        registerMdnsService(listeningPort)

        acceptJob = scope.launch {
            while (isActive && running.get()) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    if (!running.get()) break
                    continue
                }
                scope.launch { handleClientSocket(client) }
            }
        }
        return listeningPort
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        unregisterMdnsService()
        acceptJob?.cancel()
        acceptJob = null
        sessions.values.forEach { runCatching { it.close("server_shutdown") } }
        sessions.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        listeningPort = 0
        scope.cancel()
    }

    private fun bindServerSocket(port: Int): ServerSocket? {
        fun tryBind(p: Int): ServerSocket? = runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(p))
            }
        }.getOrNull()

        return tryBind(port) ?: tryBind(0)
    }

    private suspend fun handleClientSocket(socket: Socket) {
        var keepOpenForWs = false
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = HTTP_READ_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val output = socket.getOutputStream()

            val headerBlock = readHttpHeaderBlock(input) ?: return
            val lines = headerBlock.split("\r\n")
            val reqLine = lines.firstOrNull()?.trim().orEmpty()
            val parts = reqLine.split(' ')
            if (parts.size < 2) {
                writeJsonHttp(output, 400, "Bad Request", JSONObject().put("ok", false).put("error", "Malformed request"))
                return
            }

            val method = parts[0].uppercase()
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore('?')
            val queryParams = parseQueryParams(rawTarget.substringAfter('?', ""))

            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val k = line.substring(0, colon).trim().lowercase()
                    val v = line.substring(colon + 1).trim()
                    headers[k] = v
                }
            }

            val upgrade = headers["upgrade"].orEmpty().lowercase()
            if (method == "GET" && upgrade == "websocket" && (path == "/ws/mesh" || path == "/ws/phone")) {
                val token = extractAuthToken(headers, queryParams)
                if (!tokenValidator(token)) {
                    writeJsonHttp(output, 401, "Unauthorized", JSONObject().put("ok", false).put("error", "Unauthorized"))
                    return
                }
                val wsKey = headers["sec-websocket-key"].orEmpty().trim()
                if (wsKey.isBlank()) {
                    writeJsonHttp(output, 400, "Bad Request", JSONObject().put("ok", false).put("error", "Missing Sec-WebSocket-Key"))
                    return
                }
                val accept = computeWebSocketAccept(wsKey)
                val handshake = buildString {
                    append("HTTP/1.1 101 Switching Protocols\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Accept: ").append(accept).append("\r\n")
                    append("\r\n")
                }
                output.write(handshake.toByteArray(StandardCharsets.US_ASCII))
                output.flush()

                socket.soTimeout = 0 // Long-lived WebSocket
                keepOpenForWs = true
                runWebSocketSession(socket, input, output)
                return
            }

            when {
                method == "GET" && path == "/health" -> {
                    val info = runCatching { healthInfoProvider() }.getOrDefault(JSONObject().put("ok", true))
                    writeJsonHttp(output, 200, "OK", info)
                }

                method == "POST" && path == "/pair/bootstrap" -> {
                    val token = extractAuthToken(headers, queryParams)
                    if (!tokenValidator(token)) {
                        writeJsonHttp(output, 401, "Unauthorized", JSONObject().put("ok", false).put("error", "Unauthorized"))
                        return
                    }
                    val ek = activeEphemeralKeyB64
                    if (ek.isBlank() || System.currentTimeMillis() > activeEphemeralKeyExpiresMs) {
                        writeJsonHttp(output, 410, "Gone", JSONObject().put("ok", false).put("error", "Pairing QR expired; refresh QR on host."))
                        return
                    }
                    val bodyBytes = readHttpBody(input, headers)
                    val reqJson = runCatching { JSONObject(String(bodyBytes, StandardCharsets.UTF_8)) }.getOrNull()
                    if (reqJson == null) {
                        writeJsonHttp(output, 400, "Bad Request", JSONObject().put("ok", false).put("error", "Invalid JSON body"))
                        return
                    }
                    val iv = reqJson.optString("iv").trim()
                    val ct = reqJson.optString("ciphertext").trim()
                    val decrypted = MeshCrypto.decryptAesGcm(ek, iv, ct)
                    if (decrypted == null) {
                        writeJsonHttp(output, 403, "Forbidden", JSONObject().put("ok", false).put("error", "Bootstrap decryption failed"))
                        return
                    }
                    val returnBundle = runCatching { onPairBootstrap(decrypted) }.getOrElse { err ->
                        writeJsonHttp(output, 500, "Internal Server Error", JSONObject().put("ok", false).put("error", err.message ?: "Bootstrap error"))
                        return
                    }
                    val (respIv, respCt) = MeshCrypto.encryptAesGcm(ek, returnBundle)
                    val respObj = JSONObject()
                        .put("ok", true)
                        .put(
                            "pc_bootstrap",
                            JSONObject()
                                .put("iv", respIv)
                                .put("ciphertext", respCt)
                        )
                    writeJsonHttp(output, 200, "OK", respObj)
                }

                method == "POST" && path == "/action" -> {
                    val token = extractAuthToken(headers, queryParams)
                    if (!tokenValidator(token)) {
                        writeJsonHttp(output, 401, "Unauthorized", JSONObject().put("ok", false).put("error", "Unauthorized"))
                        return
                    }
                    val bodyBytes = readHttpBody(input, headers)
                    val reqJson = runCatching { JSONObject(String(bodyBytes, StandardCharsets.UTF_8)) }.getOrNull()
                        ?: JSONObject()
                    val (ok, respBody) = runCatching { onHttpAction(reqJson) }.getOrElse { err ->
                        false to JSONObject().put("ok", false).put("error", err.message ?: "Action error")
                    }
                    writeJsonHttp(output, if (ok) 200 else 400, if (ok) "OK" else "Bad Request", respBody)
                }

                else -> {
                    writeJsonHttp(output, 404, "Not Found", JSONObject().put("ok", false).put("error", "Not found: $path"))
                }
            }
        } catch (err: Throwable) {
            Log.d(TAG, "Client handler ended: ${err.message}")
        } finally {
            if (!keepOpenForWs) {
                runCatching { socket.close() }
            }
        }
    }

    private suspend fun runWebSocketSession(
        socket: Socket,
        input: BufferedInputStream,
        output: OutputStream
    ) {
        val sid = "in_${UUID.randomUUID().toString().take(8)}"
        val remoteAddr = socket.inetAddress?.hostAddress.orEmpty()
        val session = SocketWsSession(sid, remoteAddr, socket, output)
        sessions[sid] = session

        try {
            onWsConnected(session)
            val dataIn = DataInputStream(input)
            val fragmentBuffer = ByteArrayOutputStream()
            var fragmentedTextActive = false

            while (running.get() && session.isOpen()) {
                val b0 = try {
                    dataIn.readUnsignedByte()
                } catch (_: EOFException) {
                    break
                }
                val b1 = dataIn.readUnsignedByte()
                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                val len7 = b1 and 0x7F

                val payloadLen: Long = when (len7) {
                    126 -> dataIn.readUnsignedShort().toLong()
                    127 -> dataIn.readLong()
                    else -> len7.toLong()
                }
                if (payloadLen < 0L || payloadLen > MAX_WS_FRAME_BYTES) {
                    session.close("frame_too_large")
                    break
                }

                val maskKey = if (masked) {
                    ByteArray(4).also { dataIn.readFully(it) }
                } else null

                val payload = ByteArray(payloadLen.toInt())
                if (payloadLen > 0) {
                    dataIn.readFully(payload)
                    if (maskKey != null) {
                        for (i in payload.indices) {
                            payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                        }
                    }
                }

                when (opcode) {
                    0x8 -> { // Close
                        session.sendControlFrame(0x8, ByteArray(0))
                        break
                    }
                    0x9 -> { // Ping -> Pong
                        session.sendControlFrame(0xA, payload)
                    }
                    0xA -> { // Pong
                        // Ignore
                    }
                    0x1 -> { // Text frame
                        if (fin) {
                            val text = String(payload, StandardCharsets.UTF_8)
                            onWsMessage(session, text)
                        } else {
                            fragmentBuffer.reset()
                            fragmentBuffer.write(payload)
                            fragmentedTextActive = true
                        }
                    }
                    0x0 -> { // Continuation frame
                        if (fragmentedTextActive) {
                            if (fragmentBuffer.size() + payload.size > MAX_WS_FRAME_BYTES) {
                                session.close("message_too_large")
                                break
                            }
                            fragmentBuffer.write(payload)
                            if (fin) {
                                val text = String(fragmentBuffer.toByteArray(), StandardCharsets.UTF_8)
                                fragmentBuffer.reset()
                                fragmentedTextActive = false
                                onWsMessage(session, text)
                            }
                        }
                    }
                }
            }
        } catch (err: Throwable) {
            Log.d(TAG, "Inbound WS session $sid ended: ${err.message}")
        } finally {
            sessions.remove(sid)
            session.close("disconnected")
            onWsClosed(session)
        }
    }

    private fun extractAuthToken(headers: Map<String, String>, query: Map<String, String>): String {
        val auth = headers["authorization"].orEmpty().trim()
        if (auth.startsWith("Bearer ", ignoreCase = true)) {
            return auth.substring(7).trim()
        }
        return query["token"].orEmpty().trim()
    }

    private fun readHttpHeaderBlock(input: InputStream): String? {
        val out = ByteArrayOutputStream(512)
        var state = 0
        while (out.size() < MAX_HTTP_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) return null
            out.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) {
                return String(out.toByteArray(), StandardCharsets.ISO_8859_1)
                    .removeSuffix("\r\n\r\n")
            }
        }
        return null
    }

    private fun readHttpBody(input: BufferedInputStream, headers: Map<String, String>): ByteArray {
        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_HTTP_BODY_BYTES) ?: 0
        if (contentLength <= 0) return ByteArray(0)
        val buf = ByteArray(contentLength)
        var readTotal = 0
        while (readTotal < contentLength) {
            val n = input.read(buf, readTotal, contentLength - readTotal)
            if (n <= 0) break
            readTotal += n
        }
        return if (readTotal == contentLength) buf else buf.copyOf(readTotal)
    }

    private fun writeJsonHttp(output: OutputStream, status: Int, reason: String, body: JSONObject) {
        val payload = body.toString().toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(payload.size).append("\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        output.write(payload)
        output.flush()
    }

    private fun registerMdnsService(port: Int) {
        val ctx = context ?: return
        runCatching {
            val mgr = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = mgr
            val info = NsdServiceInfo().apply {
                serviceName = "JarvisMesh"
                serviceType = MDNS_MESH_SERVICE_TYPE
                setPort(port)
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    Log.i(TAG, "Registered mDNS ${serviceInfo.serviceType} as '${serviceInfo.serviceName}' on port $port")
                }
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "mDNS registration failed: code=$errorCode")
                }
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            }
            registrationListener = listener
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun unregisterMdnsService() {
        val l = registrationListener ?: return
        registrationListener = null
        runCatching { nsdManager?.unregisterService(l) }
    }

    private class SocketWsSession(
        override val sessionId: String,
        override val remoteAddress: String,
        private val socket: Socket,
        private val output: OutputStream
    ) : InboundMeshSession {
        private val writeLock = Any()
        private val open = AtomicBoolean(true)

        @Volatile
        override var peerDeviceId: String? = null

        override fun isOpen(): Boolean = open.get() && !socket.isClosed

        override fun sendText(text: String): Boolean {
            if (!isOpen()) return false
            return sendFrame(0x1, text.toByteArray(StandardCharsets.UTF_8))
        }

        fun sendControlFrame(opcode: Int, payload: ByteArray): Boolean {
            if (!isOpen()) return false
            return sendFrame(opcode, payload)
        }

        private fun sendFrame(opcode: Int, payload: ByteArray): Boolean = synchronized(writeLock) {
            if (!isOpen()) return false
            runCatching {
                val len = payload.size
                val header = when {
                    len < 126 -> byteArrayOf((0x80 or opcode).toByte(), len.toByte())
                    len <= 65_535 -> byteArrayOf(
                        (0x80 or opcode).toByte(),
                        126.toByte(),
                        ((len shr 8) and 0xFF).toByte(),
                        (len and 0xFF).toByte()
                    )
                    else -> {
                        val l = len.toLong()
                        byteArrayOf(
                            (0x80 or opcode).toByte(),
                            127.toByte(),
                            ((l ushr 56) and 0xFF).toByte(),
                            ((l ushr 48) and 0xFF).toByte(),
                            ((l ushr 40) and 0xFF).toByte(),
                            ((l ushr 32) and 0xFF).toByte(),
                            ((l ushr 24) and 0xFF).toByte(),
                            ((l ushr 16) and 0xFF).toByte(),
                            ((l ushr 8) and 0xFF).toByte(),
                            (l and 0xFF).toByte()
                        )
                    }
                }
                output.write(header)
                if (payload.isNotEmpty()) {
                    output.write(payload)
                }
                output.flush()
                true
            }.getOrElse {
                close("write_error")
                false
            }
        }

        override fun close(reason: String) {
            if (open.getAndSet(false)) {
                runCatching { socket.close() }
            }
        }
    }

    companion object {
        private const val TAG = "AndroidMeshHost"
        const val DEFAULT_PORT = 8765
        const val MDNS_MESH_SERVICE_TYPE = "_jarvis-mesh._tcp."
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val HTTP_READ_TIMEOUT_MS = 15_000
        private const val MAX_HTTP_HEADER_BYTES = 16 * 1024
        private const val MAX_HTTP_BODY_BYTES = 16 * 1024 * 1024
        private const val MAX_WS_FRAME_BYTES = 16 * 1024 * 1024
        private const val EPHEMERAL_KEY_TTL_MS = 15 * 60 * 1000L

        fun computeWebSocketAccept(clientKey: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
                .digest((clientKey.trim() + WS_GUID).toByteArray(StandardCharsets.US_ASCII))
            return Base64.getEncoder().encodeToString(sha1)
        }

        fun parseQueryParams(rawQuery: String): Map<String, String> {
            if (rawQuery.isBlank()) return emptyMap()
            val map = LinkedHashMap<String, String>()
            for (pair in rawQuery.split('&')) {
                if (pair.isBlank()) continue
                val eq = pair.indexOf('=')
                val k = if (eq >= 0) pair.substring(0, eq) else pair
                val v = if (eq >= 0) pair.substring(eq + 1) else ""
                val decK = runCatching { URLDecoder.decode(k, StandardCharsets.UTF_8.name()) }.getOrDefault(k)
                val decV = runCatching { URLDecoder.decode(v, StandardCharsets.UTF_8.name()) }.getOrDefault(v)
                map[decK] = decV
            }
            return map
        }
    }
}
