package com.jarvis.assistant.voice

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.util.Log
import com.jarvis.assistant.agent.ExtractedTokenUsage
import com.jarvis.assistant.agent.JarvisLanguageDetector
import com.jarvis.assistant.agent.JarvisState
import com.jarvis.assistant.agent.LiveTokenDeltaTracker
import com.jarvis.assistant.agent.TokenUsageTracker
import com.jarvis.assistant.agent.ToolCall
import com.jarvis.assistant.agent.ToolContextRouter
import com.jarvis.assistant.agent.ToolExecutionTrace
import com.jarvis.assistant.agent.ToolResult
import com.jarvis.assistant.assist.VoiceCommandClassifier
import com.jarvis.assistant.tools.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

sealed class LiveServerEvent {
    data object SetupComplete : LiveServerEvent()
    data object VoiceActivityStart : LiveServerEvent()
    data class AudioChunk(val pcm16Bytes: ByteArray, val sampleRateHz: Int = 24_000) : LiveServerEvent()
    data class OutputTranscript(val text: String) : LiveServerEvent()
    data class InputTranscript(val text: String) : LiveServerEvent()
    data class ToolCalls(val calls: List<ToolCall>) : LiveServerEvent()
    data class UsageMetadata(val usage: ExtractedTokenUsage) : LiveServerEvent()
    data object Interrupted : LiveServerEvent()
    data object TurnComplete : LiveServerEvent()
    data class GoAway(val timeLeft: String) : LiveServerEvent()
    data class Closed(val code: Int, val reason: String) : LiveServerEvent()
    data class Failure(val message: String) : LiveServerEvent()
}

data class LiveSessionConfig(
    val apiKey: String,
    val preferredModel: String = DEFAULT_LIVE_MODELS.first(),
    val voiceName: String = "Charon",
    val languageCode: String = "en-GB",
    val systemPrompt: String,
    val tools: List<ToolSpec>,
    val intercomDspEnabled: Boolean = true,
    val idleNoSpeechTimeoutMs: Long = 12_000L
) {
    companion object {
        val DEFAULT_LIVE_MODELS: List<String> = GeminiLiveClient.DEFAULT_LIVE_MODELS
    }
}

data class LiveSessionResult(
    val handledByLive: Boolean,
    val modelUsed: String = "",
    val userTranscript: String = "",
    val assistantTranscript: String = "",
    val traces: List<ToolExecutionTrace> = emptyList(),
    val bufferedMicWav: ByteArray? = null,
    val fallbackReason: String? = null,
    val aborted: Boolean = false
)

/**
 * Gemini 4 Live Bidirectional Speech-to-Speech WebSocket client (`BidiGenerateContent`).
 *
 * Connects on-demand only during an active voice session (0 idle quota), streams 16 kHz PCM16
 * mic audio in while buffering PCM16 in RAM for seamless zero-repeat Tier 1B fallback, executes
 * curated core/mesh + `deep_think_specialist` (`gemini-4-neon`) tool calls through Hard Safety
 * Rails, and plays streamed 24 kHz PCM16 responses through stateful `StarkVoiceDsp` + `AudioTrack`
 * with instant barge-in.
 */
class GeminiLiveClient(
    private val httpClient: OkHttpClient = defaultLiveHttpClient()
) {
    @Volatile
    private var cachedWorkingModel: String? = null

    @Volatile
    private var lastPreferredModel: String? = null

    @Volatile
    private var activeWebSocket: WebSocket? = null

    @Volatile
    private var activeAudioRecord: AudioRecord? = null

    @Volatile
    private var activeAec: AcousticEchoCanceler? = null

    @Volatile
    private var activeAudioTrack: AudioTrack? = null

    private val stopRequested = AtomicBoolean(false)

    private val _isActive = MutableStateFlow(false)
    val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    fun getCachedWorkingModel(): String? = cachedWorkingModel

    fun clearCachedWorkingModel() {
        cachedWorkingModel = null
        lastPreferredModel = null
    }

    fun resolveModelOrder(preferredModel: String?): List<String> {
        val cleanPref = preferredModel?.trim()?.removePrefix("models/").orEmpty()
        if (cleanPref.isNotBlank() && lastPreferredModel != null &&
            !cleanPref.equals(lastPreferredModel, ignoreCase = true)
        ) {
            cachedWorkingModel = null
        }
        if (cleanPref.isNotBlank()) {
            lastPreferredModel = cleanPref
        }
        return buildList {
            cachedWorkingModel?.takeIf { it.isNotBlank() }?.let { add(it) }
            if (cleanPref.isNotBlank() && none { it.equals(cleanPref, ignoreCase = true) }) {
                add(cleanPref)
            }
            for (fallback in DEFAULT_LIVE_MODELS) {
                if (none { it.equals(fallback, ignoreCase = true) }) {
                    add(fallback)
                }
            }
        }
    }

    /**
     * Runs one complete on-demand Gemini Live voice turn and closes the WebSocket cleanly
     * upon turn completion, cancel, or fallback (0 idle quota).
     */
    suspend fun runVoiceSession(
        config: LiveSessionConfig,
        onStateChanged: (JarvisState, String) -> Unit = { _, _ -> },
        onRms: (Float) -> Unit = {},
        onInputTranscript: (String) -> Unit = {},
        onOutputTranscript: (String) -> Unit = {},
        onExecuteTool: suspend (ToolCall) -> Pair<ToolResult, ToolExecutionTrace>
    ): LiveSessionResult = withContext(Dispatchers.IO) {
        val cleanKey = config.apiKey.trim()
        if (cleanKey.isBlank()) {
            return@withContext LiveSessionResult(
                handledByLive = false,
                fallbackReason = "Missing Gemini API key."
            )
        }

        stopRequested.set(false)
        _isActive.value = true
        _rmsLevel.value = 0f

        val candidateModels = resolveModelOrder(config.preferredModel)
        val curatedTools = curateToolsForLive(config.tools)
        val wsUrl = buildWebSocketUrl(cleanKey)

        // Fire LISTENING immediately at t=0 so HyperIsland / HUD responds instantaneously
        // while the WebSocket connects and AudioRecord pre-captures speech in parallel.
        onStateChanged(JarvisState.LISTENING, "Listening")

        val connectedWsRef = AtomicReference<WebSocket?>(null)
        val activeEventsRef = AtomicReference<Channel<LiveServerEvent>?>(null)
        val micInitError = AtomicReference<String?>(null)
        val preConnectQueue = ConcurrentLinkedQueue<ByteArray>()
        val preConnectQueueCount = AtomicInteger(0)

        val fallbackPcmBuffer = ByteArrayOutputStream(32_768)
        val fallbackLock = Any()
        val hasEmittedAudio = AtomicBoolean(false)
        val hasDetectedSpeech = AtomicBoolean(false)
        val hasExecutedTool = AtomicBoolean(false)
        val pauseMicForTool = AtomicBoolean(false)
        val lastActivityMs = AtomicLong(System.currentTimeMillis())
        val lastSpeechMs = AtomicLong(0L)
        val lastServerEventMs = AtomicLong(System.currentTimeMillis())

        val userTranscriptBuf = StringBuilder()
        val assistantTranscriptBuf = StringBuilder()
        val traces = mutableListOf<ToolExecutionTrace>()

        var connectedWs: WebSocket? = null
        var connectedModel = ""
        var eventChannel: Channel<LiveServerEvent>? = null
        var lastHandshakeErr = "Unable to connect to Gemini Live."
        var turnCompleted = false
        var sessionError: String? = null

        try {
            coroutineScope {
                // Parallel t=0 Mic Pre-Capture Producer: opens AudioRecord immediately while the
                // WebSocket handshake runs so first syllables are never clipped and zero-repeat
                // Tier 1B fallback always has the complete utterance from t=0.
                val micJob = launch(Dispatchers.IO) {
                    val recorder = openLiveAudioRecord()
                    if (recorder == null) {
                        val errMsg = "Unable to initialize 16 kHz AudioRecord for Gemini Live."
                        micInitError.set(errMsg)
                        activeEventsRef.get()?.trySend(LiveServerEvent.Failure(errMsg))
                        return@launch
                    }
                    activeAudioRecord = recorder
                    attachEchoCanceler(recorder)

                    val chunkSamples = MIC_CHUNK_SAMPLES // 640 samples = 40 ms @ 16 kHz
                    val shortBuf = ShortArray(chunkSamples)
                    val byteBuf = ByteArray(chunkSamples * 2)
                    var speechFrames = 0
                    var sentStreamEndForUtterance = false

                    try {
                        recorder.startRecording()
                        while (isActive && !stopRequested.get()) {
                            val read = recorder.read(shortBuf, 0, chunkSamples)
                            if (read <= 0) {
                                if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_BAD_VALUE) {
                                    break
                                }
                                continue
                            }

                            val nowMs = System.currentTimeMillis()
                            val rms = computeNormalizedRms(shortBuf, read)
                            if (!hasEmittedAudio.get()) {
                                _rmsLevel.value = rms
                                onRms(rms)
                            }
                            if (rms >= SPEECH_RMS_THRESHOLD) {
                                speechFrames++
                                if (speechFrames >= 3) {
                                    hasDetectedSpeech.set(true)
                                }
                                lastSpeechMs.set(nowMs)
                                lastActivityMs.set(nowMs)
                                sentStreamEndForUtterance = false
                            }

                            // Pack little-endian PCM16 bytes
                            val byteCount = read * 2
                            val bb = ByteBuffer.wrap(byteBuf, 0, byteCount).order(ByteOrder.LITTLE_ENDIAN)
                            for (i in 0 until read) {
                                bb.putShort(shortBuf[i])
                            }
                            val frameBytes = byteBuf.copyOf(byteCount)

                            // Buffer in RAM while no audio emitted yet so Tier 1B can seamlessly take over on failure
                            if (!hasEmittedAudio.get()) {
                                synchronized(fallbackLock) {
                                    if (fallbackPcmBuffer.size() + frameBytes.size <= MAX_FALLBACK_PCM_BYTES) {
                                        fallbackPcmBuffer.write(frameBytes)
                                    }
                                }
                            }

                            // While a tool (e.g. a multi-step cross-device run_directive) is running, do not stream
                            // ambient room noise into Gemini Live so it never interrupts or cancels the in-flight tool call.
                            if (pauseMicForTool.get()) {
                                continue
                            }

                            val ws = connectedWsRef.get()
                            if (ws == null) {
                                // Still handshaking: queue PCM16 frame for immediate FIFO flush upon setupComplete
                                preConnectQueue.add(frameBytes)
                                if (preConnectQueueCount.incrementAndGet() > MAX_PRECONNECT_FRAMES) {
                                    if (preConnectQueue.poll() != null) {
                                        preConnectQueueCount.decrementAndGet()
                                    }
                                }
                                continue
                            }

                            // Single-writer FIFO flush of any pre-captured frames before sending the live frame
                            var flushedFailed = false
                            while (true) {
                                val queued = preConnectQueue.poll() ?: break
                                preConnectQueueCount.decrementAndGet()
                                val qMsg = buildRealtimeAudioChunk(queued, MIC_SAMPLE_RATE_HZ).toString()
                                if (!ws.send(qMsg)) {
                                    flushedFailed = true
                                    break
                                }
                            }
                            if (flushedFailed) break

                            val msg = buildRealtimeAudioChunk(frameBytes, MIC_SAMPLE_RATE_HZ).toString()
                            if (!ws.send(msg)) {
                                break
                            }

                            // Accelerate Gemini 4 Live turn-around once trailing silence follows speech
                            val lastSp = lastSpeechMs.get()
                            if (!hasEmittedAudio.get() &&
                                hasDetectedSpeech.get() &&
                                !sentStreamEndForUtterance &&
                                lastSp > 0L &&
                                (nowMs - lastSp) >= TRAILING_SILENCE_END_MS
                            ) {
                                sentStreamEndForUtterance = true
                                ws.send(buildAudioStreamEnd().toString())
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (err: Throwable) {
                        Log.w(TAG, "Live mic loop ended: ${err.message}")
                    } finally {
                        releaseAudioRecordQuietly(recorder)
                    }
                }

                // 1. Handshake & model cascade (runs IN PARALLEL with AudioRecord pre-capture!)
                val handshakeStartMs = System.currentTimeMillis()
                candidateLoop@ for (candidate in candidateModels) {
                    if (stopRequested.get() || micInitError.get() != null) break

                    // Try with high-sensitivity native VAD first; if the endpoint rejects
                    // realtimeInputConfig, retry the same candidate once without it before cascading.
                    var includeVad = true
                    for (vadAttempt in 0..1) {
                        if (stopRequested.get() || micInitError.get() != null) break@candidateLoop
                        val attemptChan = Channel<LiveServerEvent>(Channel.UNLIMITED)
                        val openDeferred = CompletableDeferred<Boolean>()
                        val setupDeferred = CompletableDeferred<Boolean>()
                        var attemptErr = "Setup timed out on $candidate"

                        val req = Request.Builder().url(wsUrl).build()
                        val ws = httpClient.newWebSocket(req, object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                val setupFrame = buildSetupPayload(
                                    model = candidate,
                                    systemPrompt = config.systemPrompt,
                                    voiceName = config.voiceName,
                                    tools = curatedTools,
                                    languageCode = config.languageCode,
                                    includeRealtimeVad = includeVad,
                                    compactSchemas = true
                                )
                                val sent = webSocket.send(setupFrame.toString())
                                openDeferred.complete(sent)
                                if (!sent) {
                                    attemptErr = "Failed to send setup frame for $candidate"
                                    setupDeferred.complete(false)
                                }
                            }

                            override fun onMessage(webSocket: WebSocket, text: String) {
                                dispatchInboundFrame(text, setupDeferred, attemptChan)
                            }

                            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                                dispatchInboundFrame(bytes.utf8(), setupDeferred, attemptChan)
                            }

                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                                attemptErr = "Closed ($code): $reason"
                                openDeferred.complete(false)
                                setupDeferred.complete(false)
                                attemptChan.trySend(LiveServerEvent.Closed(code, reason))
                                webSocket.close(1000, null)
                            }

                            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                                attemptErr = "Closed ($code): $reason"
                                openDeferred.complete(false)
                                setupDeferred.complete(false)
                                attemptChan.trySend(LiveServerEvent.Closed(code, reason))
                                attemptChan.close()
                            }

                            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                                val codePart = response?.code?.let { "HTTP $it " } ?: ""
                                attemptErr = "${codePart}${t.message ?: "WebSocket failure"}"
                                openDeferred.complete(false)
                                setupDeferred.complete(false)
                                attemptChan.trySend(LiveServerEvent.Failure(attemptErr))
                                attemptChan.close()
                            }
                        })
                        activeWebSocket = ws

                        val opened = withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) { openDeferred.await() } == true
                        val setupOk = if (opened) {
                            withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) { setupDeferred.await() } == true
                        } else {
                            false
                        }

                        if (setupOk && !stopRequested.get()) {
                            connectedWs = ws
                            connectedModel = candidate
                            eventChannel = attemptChan
                            cachedWorkingModel = candidate
                            Log.i(
                                TAG,
                                "Gemini Live setupComplete in ${System.currentTimeMillis() - handshakeStartMs}ms " +
                                    "model=$candidate tools=${curatedTools.size} preBufferedFrames=${preConnectQueueCount.get()}"
                            )
                            break@candidateLoop
                        } else {
                            lastHandshakeErr = attemptErr
                            Log.w(TAG, "Gemini Live candidate '$candidate' (vad=$includeVad) failed: $attemptErr")
                            runCatching { ws.close(1000, "cascade_next") }
                            runCatching { ws.cancel() }
                            attemptChan.close()
                            if (activeWebSocket === ws) activeWebSocket = null

                            val lowErr = attemptErr.lowercase()
                            val vadRejected = includeVad && (
                                lowErr.contains("realtimeinputconfig") ||
                                    lowErr.contains("automaticactivitydetection") ||
                                    lowErr.contains("invalid") ||
                                    lowErr.contains("1007")
                                )
                            if (vadRejected) {
                                includeVad = false
                                continue
                            }
                            break
                        }
                    }
                }

                val ws = connectedWs
                val events = eventChannel
                if (ws == null || events == null || micInitError.get() != null) {
                    sessionError = micInitError.get() ?: lastHandshakeErr
                    micJob.cancel()
                    runCatching { micJob.join() }
                    return@coroutineScope
                }

                // Publish connected WebSocket so micJob flushes pre-captured PCM16 frames immediately!
                activeEventsRef.set(events)
                connectedWsRef.set(ws)
                lastServerEventMs.set(System.currentTimeMillis())

                val playbackQueue = Channel<LiveServerEvent.AudioChunk>(Channel.UNLIMITED)
                val playbackPaused = AtomicBoolean(false)
                val usageDeltaTracker = LiveTokenDeltaTracker()
                val emitLiveUsageDelta: () -> Unit = {
                    usageDeltaTracker.flushDelta()?.let { delta ->
                        TokenUsageTracker.emit(
                            model = connectedModel,
                            promptTokens = delta.promptTokens,
                            outputTokens = delta.outputTokens,
                            thoughtTokens = delta.thoughtTokens,
                            cachedTokens = delta.cachedTokens
                        )
                    }
                }

                // Playback consumer: 24 kHz PCM16 -> stateful StarkVoiceDsp -> AudioTrack + RMS
                val playbackJob = launch(Dispatchers.IO) {
                    var track: AudioTrack? = null
                    var trackRate = 0
                    var dsp: StarkVoiceDsp.StreamingProcessor? = null
                    var carryByte: Byte? = null

                    try {
                        for (chunk in playbackQueue) {
                            if (stopRequested.get() || playbackPaused.get()) continue
                            if (chunk.pcm16Bytes.isEmpty()) continue

                            val combined = if (carryByte != null) {
                                ByteArray(chunk.pcm16Bytes.size + 1).apply {
                                    this[0] = carryByte!!
                                    System.arraycopy(chunk.pcm16Bytes, 0, this, 1, chunk.pcm16Bytes.size)
                                }
                            } else {
                                chunk.pcm16Bytes
                            }
                            val evenLen = combined.size and 1.inv()
                            carryByte = if ((combined.size and 1) == 1) combined[combined.size - 1] else null
                            if (evenLen < 2) continue

                            val aligned = if (evenLen == combined.size) combined else combined.copyOf(evenLen)
                            val rawShorts = StarkVoiceDsp.pcmBytesToShortsLittleEndian(aligned)
                            if (rawShorts.isEmpty()) continue

                            if (track == null || trackRate != chunk.sampleRateHz) {
                                releaseAudioTrackQuietly(track)
                                track = openLiveAudioTrack(chunk.sampleRateHz)
                                trackRate = chunk.sampleRateHz
                                dsp = if (config.intercomDspEnabled) {
                                    StarkVoiceDsp.StreamingProcessor(chunk.sampleRateHz)
                                } else null
                            }

                            val processed = dsp?.processChunk(rawShorts) ?: rawShorts
                            val outRms = computeNormalizedRms(processed)
                            _rmsLevel.value = outRms
                            onRms(outRms)

                            val t = track ?: continue
                            var offset = 0
                            while (offset < processed.size && !stopRequested.get() && !playbackPaused.get()) {
                                val n = minOf(1024, processed.size - offset)
                                val written = t.write(processed, offset, n, AudioTrack.WRITE_BLOCKING)
                                if (written <= 0) break
                                offset += written
                            }
                        }
                        if (hasEmittedAudio.get() && !stopRequested.get()) {
                            delay(150L)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (err: Throwable) {
                        Log.w(TAG, "Live playback error: ${err.message}")
                    } finally {
                        releaseAudioTrackQuietly(track)
                    }
                }

                // Idle + post-speech stall watchdog (never hang silently if user is quiet or server stalls)
                val idleWatchdogJob: Job = launch(Dispatchers.IO) {
                    while (isActive && !stopRequested.get()) {
                        delay(400L)
                        val nowMs = System.currentTimeMillis()
                        val idleFor = nowMs - lastActivityMs.get()
                        if (!hasEmittedAudio.get() && !hasDetectedSpeech.get() && idleFor >= config.idleNoSpeechTimeoutMs) {
                            Log.i(TAG, "Gemini Live idle timeout (${idleFor}ms) — closing WebSocket cleanly")
                            events.trySend(LiveServerEvent.Closed(1000, "idle_timeout"))
                            break
                        }
                        val lastSp = lastSpeechMs.get()
                        val sinceServer = nowMs - lastServerEventMs.get()
                        if (!hasEmittedAudio.get() &&
                            !hasExecutedTool.get() &&
                            hasDetectedSpeech.get() &&
                            lastSp > 0L &&
                            (nowMs - lastSp) >= POST_SPEECH_RESPONSE_TIMEOUT_MS &&
                            sinceServer >= POST_SPEECH_RESPONSE_TIMEOUT_MS
                        ) {
                            Log.w(TAG, "Gemini Live response stall after speech (${nowMs - lastSp}ms) — falling back to Tier 1B")
                            events.trySend(LiveServerEvent.Failure("Gemini Live response timed out after speech."))
                            break
                        }
                    }
                }

                // Main event loop
                var pendingPostToolAudio = false
                try {
                    for (ev in events) {
                        if (stopRequested.get()) break
                        val evNow = System.currentTimeMillis()
                        lastActivityMs.set(evNow)
                        lastServerEventMs.set(evNow)

                        when (ev) {
                            LiveServerEvent.SetupComplete -> Unit

                            LiveServerEvent.VoiceActivityStart -> {
                                hasDetectedSpeech.set(true)
                                if (lastSpeechMs.get() == 0L) lastSpeechMs.set(evNow)
                            }

                            is LiveServerEvent.AudioChunk -> {
                                pendingPostToolAudio = false
                                playbackPaused.set(false)
                                if (hasEmittedAudio.compareAndSet(false, true)) {
                                    onStateChanged(JarvisState.SPEAKING, "Jarvis")
                                }
                                playbackQueue.trySend(ev)
                            }

                            LiveServerEvent.Interrupted -> {
                                // Instant barge-in!
                                playbackPaused.set(true)
                                while (playbackQueue.tryReceive().isSuccess) { /* drain queued chunks */ }
                                flushAudioTrackForBargeIn()
                                playbackPaused.set(false)
                                onStateChanged(JarvisState.LISTENING, "Listening")
                            }

                            is LiveServerEvent.InputTranscript -> {
                                hasDetectedSpeech.set(true)
                                if (ev.text.isNotBlank()) {
                                    userTranscriptBuf.append(ev.text)
                                    val acc = userTranscriptBuf.toString().trim()
                                    onInputTranscript(acc)
                                    if (VoiceCommandClassifier.isQuickCancelPhrase(acc)) {
                                        stopRequested.set(true)
                                        break
                                    }
                                }
                            }

                            is LiveServerEvent.OutputTranscript -> {
                                if (ev.text.isNotBlank()) {
                                    assistantTranscriptBuf.append(ev.text)
                                    val cleanOut = JarvisLanguageDetector.stripLanguageTag(assistantTranscriptBuf.toString()).trim()
                                    if (cleanOut.isNotBlank()) {
                                        onOutputTranscript(cleanOut)
                                    }
                                }
                            }

                            is LiveServerEvent.UsageMetadata -> {
                                usageDeltaTracker.observe(ev.usage)
                            }

                            is LiveServerEvent.ToolCalls -> {
                                emitLiveUsageDelta()
                                hasExecutedTool.set(true)
                                pendingPostToolAudio = true
                                pauseMicForTool.set(true)
                                val results = mutableListOf<ToolResult>()
                                try {
                                    for (call in ev.calls) {
                                        if (stopRequested.get()) break
                                        onStateChanged(JarvisState.EXECUTING, "Live • ${call.name}")
                                        val (res, trace) = onExecuteTool(call)
                                        traces.add(trace)
                                        results.add(res)
                                    }
                                    if (!stopRequested.get() && results.isNotEmpty()) {
                                        val toolRespFrame = buildToolResponse(results).toString()
                                        ws.send(toolRespFrame)
                                    }
                                } finally {
                                    pauseMicForTool.set(false)
                                }
                            }

                            LiveServerEvent.TurnComplete -> {
                                emitLiveUsageDelta()
                                // Gemini 4 Live emits an in-flight turnComplete right after toolCall before
                                // generating the spoken post-tool reply; skip that stale frame once.
                                if (pendingPostToolAudio) {
                                    pendingPostToolAudio = false
                                    continue
                                }
                                turnCompleted = true
                                break
                            }

                            is LiveServerEvent.GoAway -> {
                                Log.w(TAG, "Gemini Live GoAway received (timeLeft=${ev.timeLeft})")
                                if (!hasEmittedAudio.get() && !hasExecutedTool.get()) {
                                    sessionError = "Server requested reconnect (goAway)"
                                }
                                break
                            }

                            is LiveServerEvent.Closed -> {
                                if (!hasEmittedAudio.get() && !hasExecutedTool.get() && ev.reason != "idle_timeout") {
                                    sessionError = "Live connection closed (${ev.code}): ${ev.reason}"
                                }
                                break
                            }

                            is LiveServerEvent.Failure -> {
                                sessionError = ev.message
                                break
                            }
                        }
                    }
                } finally {
                    emitLiveUsageDelta()
                    idleWatchdogJob.cancel()
                    micJob.cancel()
                    playbackQueue.close()
                    if (stopRequested.get()) {
                        playbackJob.cancel()
                    } else {
                        playbackJob.join()
                    }
                    runCatching { ws.close(1000, if (turnCompleted) "turn_complete" else "session_end") }
                    if (activeWebSocket === ws) activeWebSocket = null
                }
            }

            val cleanAssistant = JarvisLanguageDetector.stripLanguageTag(assistantTranscriptBuf.toString()).trim()
                .ifBlank {
                    if (hasExecutedTool.get() && traces.isNotEmpty()) traces.last().output.take(240) else ""
                }
            val cleanUser = userTranscriptBuf.toString().trim()
            val handled = isLiveTurnHandled(
                hasEmittedAudio = hasEmittedAudio.get(),
                hasExecutedTool = hasExecutedTool.get(),
                assistantTranscript = cleanAssistant,
                stopRequested = stopRequested.get()
            )
            if (turnCompleted && !handled && !stopRequested.get()) {
                Log.w(
                    TAG,
                    "Gemini Live emitted empty turnComplete without audio/tool/text (userTranscript=${cleanUser.length}ch) — triggering Tier 1B fallback"
                )
            }
            val bufferedWav = if (!handled && !stopRequested.get() && (hasDetectedSpeech.get() || cleanUser.isNotBlank())) {
                val rawPcm = synchronized(fallbackLock) { fallbackPcmBuffer.toByteArray() }
                if (rawPcm.size >= MIN_FALLBACK_PCM_BYTES) {
                    encodePcm16Wav(rawPcm, MIC_SAMPLE_RATE_HZ)
                } else null
            } else null
            val resolvedFallbackReason = when {
                handled -> null
                !sessionError.isNullOrBlank() -> sessionError
                turnCompleted -> "Gemini Live ended turn without audio or tool call"
                else -> "Gemini Live session ended before response"
            }

            LiveSessionResult(
                handledByLive = handled,
                modelUsed = connectedModel,
                userTranscript = cleanUser,
                assistantTranscript = cleanAssistant,
                traces = traces.toList(),
                bufferedMicWav = bufferedWav,
                fallbackReason = resolvedFallbackReason,
                aborted = stopRequested.get()
            )
        } catch (ce: CancellationException) {
            stop()
            throw ce
        } catch (err: Throwable) {
            Log.w(TAG, "Gemini Live session threw: ${err.message}")
            LiveSessionResult(
                handledByLive = false,
                fallbackReason = err.message ?: "Live session error",
                aborted = stopRequested.get()
            )
        } finally {
            stopInternalResources()
            _rmsLevel.value = 0f
            _isActive.value = false
        }
    }

    /** Instant kill-switch for UI, voice, or mesh Cancel. */
    fun stop() {
        stopRequested.set(true)
        stopInternalResources()
        _rmsLevel.value = 0f
        _isActive.value = false
    }

    private fun stopInternalResources() {
        val ws = activeWebSocket
        activeWebSocket = null
        if (ws != null) {
            runCatching { ws.close(1000, "cancelled") }
            runCatching { ws.cancel() }
        }
        val rec = activeAudioRecord
        activeAudioRecord = null
        releaseAudioRecordQuietly(rec)

        val track = activeAudioTrack
        activeAudioTrack = null
        releaseAudioTrackQuietly(track)
    }

    private fun dispatchInboundFrame(
        rawJson: String,
        setupDeferred: CompletableDeferred<Boolean>,
        channel: Channel<LiveServerEvent>
    ) {
        val parsed = parseServerMessage(rawJson)
        for (ev in parsed) {
            if (ev is LiveServerEvent.SetupComplete && !setupDeferred.isCompleted) {
                setupDeferred.complete(true)
            }
            channel.trySend(ev)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openLiveAudioRecord(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            MIC_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(MIC_CHUNK_SAMPLES * 4)

        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        )
        for (src in sources) {
            val rec = runCatching {
                AudioRecord(
                    src,
                    MIC_SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec
            }
            runCatching { rec?.release() }
        }
        return null
    }

    private fun attachEchoCanceler(recorder: AudioRecord) {
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                val aec = AcousticEchoCanceler.create(recorder.audioSessionId)
                aec?.enabled = true
                activeAec = aec
            }
        }
    }

    private fun releaseAudioRecordQuietly(recorder: AudioRecord?) {
        val aec = activeAec
        activeAec = null
        runCatching { aec?.release() }
        if (recorder != null) {
            runCatching {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            }
            runCatching { recorder.release() }
        }
        if (activeAudioRecord === recorder) activeAudioRecord = null
    }

    private fun openLiveAudioTrack(sampleRateHz: Int): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRateHz)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        activeAudioTrack = track
        track.play()
        return track
    }

    private fun flushAudioTrackForBargeIn() {
        val track = activeAudioTrack ?: return
        runCatching {
            track.pause()
            track.flush()
            track.play()
        }
    }

    private fun releaseAudioTrackQuietly(track: AudioTrack?) {
        if (track == null) return
        runCatching {
            track.pause()
            track.flush()
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
            track.release()
        }
        if (activeAudioTrack === track) activeAudioTrack = null
    }

    companion object {
        private const val TAG = "GeminiLive"
        const val WS_BASE_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

        const val MIC_SAMPLE_RATE_HZ = 16_000
        const val OUTPUT_DEFAULT_SAMPLE_RATE_HZ = 24_000
        const val MIC_CHUNK_SAMPLES = 640 // 40 ms @ 16 kHz
        const val MAX_LIVE_TOOLS = 54
        const val TRAILING_SILENCE_END_MS = 1_650L
        const val NATIVE_VAD_SILENCE_DURATION_MS = 1_400
        private const val HANDSHAKE_TIMEOUT_MS = 2_800L

        /**
         * Determines whether a Gemini Live session actually produced meaningful assistant output
         * (spoken audio, tool execution, or non-blank assistant transcript). Prevents silent empty
         * `turnComplete` frames from falsely succeeding without triggering Tier 1B fallback.
         */
        internal fun isLiveTurnHandled(
            hasEmittedAudio: Boolean,
            hasExecutedTool: Boolean,
            assistantTranscript: String,
            stopRequested: Boolean
        ): Boolean {
            if (stopRequested) return false
            return hasEmittedAudio || hasExecutedTool || assistantTranscript.isNotBlank()
        }
        private const val SPEECH_RMS_THRESHOLD = 0.025f
        private const val MAX_PRECONNECT_FRAMES = 150 // ~6 s of 40 ms PCM16 pre-capture buffer
        private const val POST_SPEECH_RESPONSE_TIMEOUT_MS = 10_000L
        private const val MIN_FALLBACK_PCM_BYTES = 6_400 // ~200 ms @ 16 kHz mono 16-bit
        private const val MAX_FALLBACK_PCM_BYTES = 640_000 // ~20 s cap

        val DEFAULT_LIVE_MODELS: List<String> = listOf(
            "gemini-4-live",
            "gemini-3.8-live",
            "gemini-2.5-flash-native-audio-preview-12-2025",
            "gemini-2.5-flash-native-audio-preview-09-2025"
        )

        val CURATED_LIVE_TOOL_PRIORITY: List<String> = listOf(
            "deep_think_specialist",
            "end_conversation",
            "locate_and_tap",
            "read_screen",
            "tap_element",
            "type_text",
            "scroll_screen",
            "drag_and_drop",
            "touch_gesture",
            "global_action",
            "analyze_screen_vision",
            "project_on_screen",
            "draw_on_screen",
            "modify_drawing",
            "add_text_box",
            "dismiss_visual_overlay",
            "capture_image_window",
            "edit_image_window",
            "control_image_window",
            "open_web_app_window",
            "control_web_app_window",
            "take_note",
            "manage_notes",
            "open_app",
            "play_music",
            "send_whatsapp",
            "navigate_to",
            "set_volume",
            "set_flashlight",
            "media_control",
            "get_weather",
            "live_web_answer",
            "look_with_camera",
            "set_timer",
            "set_alarm",
            "schedule_reminder",
            "mesh_list_devices",
            "mesh_device_action",
            "mesh_remote_tool",
            "mesh_list_remote_tools",
            "mesh_remote_session",
            "mesh_intercom_announce",
            "google_docs",
            "google_drive",
            "google_gmail",
            "google_calendar",
            "google_sheets",
            "google_slides",
            "google_tasks",
            "google_contacts",
            "google_keep",
            "snap_and_file",
            "spotify_control",
            "spotify_library"
        )

        val CURATED_LIVE_TOOL_NAMES: List<String> get() = CURATED_LIVE_TOOL_PRIORITY

        fun defaultLiveHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .dns(com.jarvis.assistant.agent.GeminiLlmClient.preferIpv4Dns)
            .connectionSpecs(com.jarvis.assistant.agent.GeminiLlmClient.fastMobileConnectionSpecs)
            .connectionPool(ConnectionPool(4, 5, TimeUnit.MINUTES))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // Required for persistent OkHttp WebSockets
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()

        fun buildWebSocketUrl(apiKey: String): String = "$WS_BASE_URL?key=${apiKey.trim()}"

        /**
         * Curates <= MAX_LIVE_TOOLS highest-priority core, mesh, Google Workspace, Spotify,
         * and Tier 2 (`deep_think_specialist`) tools so Gemini Live keeps low function-calling latency.
         */
        fun selectLiveTools(
            allSpecs: List<ToolSpec>,
            maxTools: Int = MAX_LIVE_TOOLS
        ): List<ToolSpec> = curateToolsForLive(allSpecs, maxTools)

        fun curateToolsForLive(
            allSpecs: List<ToolSpec>,
            maxTools: Int = MAX_LIVE_TOOLS
        ): List<ToolSpec> {
            val cap = maxTools.coerceIn(1, MAX_LIVE_TOOLS)
            val byName = allSpecs.associateBy { it.name }
            val selected = LinkedHashMap<String, ToolSpec>(cap)
            for (name in CURATED_LIVE_TOOL_PRIORITY) {
                if (selected.size >= cap) break
                byName[name]?.let { selected[name] = it }
            }
            if (selected.size < cap) {
                for (spec in allSpecs) {
                    if (selected.size >= cap) break
                    if (!selected.containsKey(spec.name)) {
                        selected[spec.name] = spec
                    }
                }
            }
            return selected.values.toList()
        }

        fun supportsLiveLanguageCode(model: String): Boolean {
            val low = model.trim().removePrefix("models/").lowercase()
            return low.startsWith("gemini-3.8") || low.startsWith("gemini-4")
        }

        /**
         * Builds the initial `BidiGenerateContent` `setup` JSON frame.
         */
        fun buildSetupPayload(
            model: String,
            systemPrompt: String,
            voiceName: String = "Charon",
            tools: List<ToolSpec> = emptyList(),
            languageCode: String = "en-GB",
            includeRealtimeVad: Boolean = true,
            compactSchemas: Boolean = true
        ): JSONObject {
            val cleanModel = model.trim().removePrefix("models/").ifBlank { DEFAULT_LIVE_MODELS.first() }
            val fullModel = "models/$cleanModel"
            val cleanLang = languageCode.trim()

            val speechConfig = JSONObject().put(
                "voiceConfig",
                JSONObject().put(
                    "prebuiltVoiceConfig",
                    JSONObject().put("voiceName", voiceName.ifBlank { "Charon" })
                )
            )
            if (cleanLang.isNotEmpty() && supportsLiveLanguageCode(cleanModel)) {
                speechConfig.put("languageCode", cleanLang)
            }

            val setup = JSONObject()
                .put("model", fullModel)
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("speechConfig", speechConfig)
                )
                .put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", systemPrompt))
                    )
                )
                .put("inputAudioTranscription", JSONObject())
                .put("outputAudioTranscription", JSONObject())

            if (includeRealtimeVad) {
                setup.put(
                    "realtimeInputConfig",
                    JSONObject().put(
                        "automaticActivityDetection",
                        JSONObject()
                            .put("disabled", false)
                            .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                            .put("silenceDurationMs", NATIVE_VAD_SILENCE_DURATION_MS)
                    )
                )
            }

            val curated = curateToolsForLive(tools)
            if (curated.isNotEmpty()) {
                val declarations = JSONArray()
                for (rawTool in curated) {
                    val tool = if (compactSchemas) {
                        ToolContextRouter.compactToolSpec(
                            spec = rawTool,
                            maxToolDescChars = 135,
                            maxParamDescChars = 72
                        )
                    } else {
                        rawTool
                    }
                    declarations.put(
                        JSONObject()
                            .put("name", tool.name)
                            .put("description", tool.description)
                            .put("parameters", toGeminiSchema(tool.toJsonSchema()))
                    )
                }
                setup.put(
                    "tools",
                    JSONArray().put(JSONObject().put("functionDeclarations", declarations))
                )
            }

            return JSONObject().put("setup", setup)
        }

        /**
         * Builds a `realtimeInput.audio` PCM16 frame for streaming microphone input to Gemini 4 Live.
         */
        fun buildRealtimeAudioChunk(
            pcm16Bytes: ByteArray,
            sampleRateHz: Int = MIC_SAMPLE_RATE_HZ
        ): JSONObject {
            val b64 = Base64.getEncoder().encodeToString(pcm16Bytes)
            val chunk = JSONObject()
                .put("mimeType", "audio/pcm;rate=$sampleRateHz")
                .put("data", b64)
            return JSONObject().put(
                "realtimeInput",
                JSONObject().put("audio", chunk)
            )
        }

        /**
         * Signals end-of-speech audio stream so Gemini 4 Live turns around immediately (~450ms).
         */
        fun buildAudioStreamEnd(): JSONObject =
            JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true))

        /**
         * Builds a `toolResponse.functionResponses` frame matching each call's exact `id` and `name`.
         */
        fun buildToolResponse(results: List<ToolResult>): JSONObject {
            val responses = JSONArray()
            for (r in results) {
                responses.put(
                    JSONObject()
                        .put("id", r.toolCallId)
                        .put("name", r.toolName)
                        .put(
                            "response",
                            JSONObject()
                                .put("result", r.output)
                                .put("success", r.success)
                        )
                )
            }
            return JSONObject().put(
                "toolResponse",
                JSONObject().put("functionResponses", responses)
            )
        }

        /**
         * Parses any inbound `BidiGenerateContent` server JSON message into strongly typed events.
         */
        fun parseServerMessage(rawJson: String): List<LiveServerEvent> {
            val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
            val out = mutableListOf<LiveServerEvent>()

            if (root.has("setupComplete")) {
                out.add(LiveServerEvent.SetupComplete)
            }

            root.optJSONObject("voiceActivity")?.optString("type", "")
                ?.takeIf { it.equals("ACTIVITY_START", ignoreCase = true) }
                ?.let { out.add(LiveServerEvent.VoiceActivityStart) }

            root.optJSONObject("goAway")?.let { ga ->
                out.add(LiveServerEvent.GoAway(ga.optString("timeLeft", "")))
            }

            TokenUsageTracker.extractGeminiUsage(root)?.let { usage ->
                out.add(LiveServerEvent.UsageMetadata(usage))
            }

            root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { fcArr ->
                val calls = mutableListOf<ToolCall>()
                for (i in 0 until fcArr.length()) {
                    val fc = fcArr.optJSONObject(i) ?: continue
                    val name = fc.optString("name", "").trim()
                    if (name.isBlank()) continue
                    val id = fc.optString("id", "").trim().ifBlank { "live_${UUID.randomUUID().toString().take(8)}" }
                    val args = fc.optJSONObject("args") ?: JSONObject()
                    calls.add(ToolCall(id = id, name = name, arguments = args))
                }
                if (calls.isNotEmpty()) {
                    out.add(LiveServerEvent.ToolCalls(calls))
                }
            }

            root.optJSONObject("serverContent")?.let { sc ->
                if (sc.optBoolean("interrupted", false)) {
                    out.add(LiveServerEvent.Interrupted)
                }

                sc.optJSONObject("inputTranscription")?.optString("text", "")
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { out.add(LiveServerEvent.InputTranscript(it)) }

                sc.optJSONObject("outputTranscription")?.optString("text", "")
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { out.add(LiveServerEvent.OutputTranscript(it)) }

                sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                    for (i in 0 until parts.length()) {
                        val part = parts.optJSONObject(i) ?: continue
                        val inline = part.optJSONObject("inlineData") ?: continue
                        val b64 = inline.optString("data", "").trim()
                        if (b64.isEmpty()) continue
                        val mime = inline.optString("mimeType", "")
                        val decoded = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: continue
                        if (decoded.isEmpty()) continue

                        if (decoded.size >= 44 &&
                            decoded[0].toInt().toChar() == 'R' &&
                            decoded[1].toInt().toChar() == 'I' &&
                            decoded[2].toInt().toChar() == 'F' &&
                            decoded[3].toInt().toChar() == 'F'
                        ) {
                            val wavDecoded = StarkVoiceDsp.decodeWavFile(decoded)
                            if (wavDecoded != null && wavDecoded.samples.isNotEmpty()) {
                                val pcmBytes = ByteArray(wavDecoded.samples.size * 2)
                                ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
                                    .asShortBuffer().put(wavDecoded.samples)
                                out.add(LiveServerEvent.AudioChunk(pcmBytes, wavDecoded.sampleRateHz))
                            }
                        } else {
                            val rate = Regex("rate=(\\d+)").find(mime)
                                ?.groupValues?.getOrNull(1)?.toIntOrNull()
                                ?: OUTPUT_DEFAULT_SAMPLE_RATE_HZ
                            out.add(LiveServerEvent.AudioChunk(decoded, rate))
                        }
                    }
                }

                if (sc.optBoolean("turnComplete", false)) {
                    out.add(LiveServerEvent.TurnComplete)
                }
            }

            return out
        }

        /**
         * Wraps raw little-endian PCM16 bytes in a standard 44-byte RIFF/WAVE header for
         * zero-repeat Tier 1B audio fallback.
         */
        fun encodePcm16Wav(
            pcm16Bytes: ByteArray,
            sampleRateHz: Int = MIC_SAMPLE_RATE_HZ,
            channels: Int = 1
        ): ByteArray {
            val byteRate = sampleRateHz * channels * 2
            val blockAlign = (channels * 2).toShort()
            val dataLen = pcm16Bytes.size
            val out = ByteArray(44 + dataLen)
            val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            bb.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
            bb.putInt(36 + dataLen)
            bb.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
            bb.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
            bb.putInt(16) // PCM fmt chunk size
            bb.putShort(1) // PCM format = 1
            bb.putShort(channels.toShort())
            bb.putInt(sampleRateHz)
            bb.putInt(byteRate)
            bb.putShort(blockAlign)
            bb.putShort(16) // 16 bits per sample
            bb.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
            bb.putInt(dataLen)
            System.arraycopy(pcm16Bytes, 0, out, 44, dataLen)
            return out
        }

        internal fun computeNormalizedRms(samples: ShortArray, count: Int = samples.size): Float {
            if (count <= 0) return 0f
            var sumSq = 0.0
            for (i in 0 until count) {
                val v = samples[i] / 32768.0
                sumSq += v * v
            }
            val rms = sqrt(sumSq / count.toDouble()).toFloat()
            return (rms * 4.5f).coerceIn(0f, 1f)
        }

        private fun toGeminiSchema(schema: JSONObject): JSONObject {
            val out = JSONObject()
            val keys = schema.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = schema.get(k)
                when {
                    k == "type" && v is String -> out.put(k, v.uppercase())
                    k == "properties" && v is JSONObject -> {
                        val propsOut = JSONObject()
                        val pKeys = v.keys()
                        while (pKeys.hasNext()) {
                            val pk = pKeys.next()
                            val pv = v.getJSONObject(pk)
                            propsOut.put(pk, toGeminiSchema(pv))
                        }
                        out.put(k, propsOut)
                    }
                    else -> out.put(k, v)
                }
            }
            return out
        }
    }
}
