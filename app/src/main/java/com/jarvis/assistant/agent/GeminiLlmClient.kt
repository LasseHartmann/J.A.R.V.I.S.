package com.jarvis.assistant.agent

import android.util.Base64
import android.util.Log
import com.jarvis.assistant.tools.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.net.InetSocketAddress
import java.net.Proxy
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

class GeminiLlmClient(
    private val apiKey: String,
    private val model: String,
    private val baseUrl: String = AiProvider.GEMINI.defaultBaseUrl,
    private val thinkingLevel: String? = null,
    private val httpClient: OkHttpClient = defaultHttpClient()
) : LlmClient {

    /**
     * Executes an OkHttp [Request] with immediate coroutine-cancellation propagation (calling
     * `call.cancel()` the instant the enclosing Job is cancelled so zombie blocking reads never
     * outlive a superseded turn) and automatic eviction of black-holed mobile NAT HTTP/2 sockets
     * on `SocketTimeoutException` / `EOFException`.
     */
    private suspend inline fun <T> executeCancellable(
        request: Request,
        readTimeoutSec: Long? = null,
        clientOverride: OkHttpClient? = null,
        block: (Response) -> T
    ): T {
        val baseClient = clientOverride ?: httpClient
        val effectiveClient = if (readTimeoutSec != null && (baseClient === sharedDefaultHttpClient || baseClient === visionFreshHttpClient)) {
            baseClient.newBuilder()
                .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
                .callTimeout(readTimeoutSec + 15L, TimeUnit.SECONDS)
                .build()
        } else {
            baseClient
        }
        val call = effectiveClient.newCall(request)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { call.cancel() }
            }
        }
        return try {
            call.execute().use { response ->
                block(response)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            currentCoroutineContext().ensureActive()
            if (err is SocketTimeoutException || err is InterruptedIOException || err is EOFException) {
                runCatching { effectiveClient.connectionPool.evictAll() }
            }
            throw err
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun complete(
        systemPrompt: String,
        messages: List<LlmMessage>,
        tools: List<ToolSpec>
    ): LlmResponse = withContext(Dispatchers.IO) {
        val cleanModel = model.trim().removePrefix("models/").ifBlank { AiProvider.GEMINI.defaultModel }
        val url = "${baseUrl.trimEnd('/')}/models/$cleanModel:generateContent?key=${apiKey.trim()}"
        val payloadStr = buildRequestBody(systemPrompt, messages, tools).toString()
        val readTimeoutSec = streamingReadTimeoutSecForModel(cleanModel)

        for (attempt in 0..1) {
            val request = buildJsonPostRequest(url, payloadStr)
            var shouldRetry = false
            val res = try {
                executeCancellable(request, readTimeoutSec = readTimeoutSec) { response ->
                    val bodyStr = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        if (attempt == 0 && (response.code == 503 || response.code == 502 || response.code == 429)) {
                            Log.w(TAG, "LLM complete transient HTTP ${response.code} on $cleanModel; retrying once")
                            shouldRetry = true
                            return@executeCancellable null
                        }
                        val errMsg = extractErrorMessage(bodyStr).ifBlank { "HTTP ${response.code}" }
                        throw IOException("Gemini API error (${response.code}): $errMsg")
                    }
                    TokenUsageTracker.emitFromGeminiResponse(cleanModel, bodyStr, baseUrl)
                    parseResponseBody(bodyStr)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (attempt == 0 && (err is SocketTimeoutException || err is InterruptedIOException || err is EOFException)) {
                    Log.w(TAG, "LLM complete transient ${err::class.java.simpleName} on $cleanModel; retrying once on clean socket")
                    shouldRetry = true
                    null
                } else {
                    throw err
                }
            }
            if (!shouldRetry && res != null) return@withContext res
        }
        LlmResponse(text = "No response returned by Gemini.")
    }

    override suspend fun completeStreaming(
        systemPrompt: String,
        messages: List<LlmMessage>,
        tools: List<ToolSpec>,
        onTextDelta: (String) -> Unit
    ): LlmResponse = withContext(Dispatchers.IO) {
        val cleanModel = model.trim().removePrefix("models/").ifBlank { AiProvider.GEMINI.defaultModel }
        val url = "${baseUrl.trimEnd('/')}/models/$cleanModel:streamGenerateContent?alt=sse&key=${apiKey.trim()}"
        val payload = buildRequestBody(systemPrompt, messages, tools)
        val startMs = System.currentTimeMillis()
        val streamReadTimeoutSec = streamingReadTimeoutSecForModel(cleanModel)
        Log.i(TAG, "LLM stream start model=$cleanModel tools=${tools.size} msgs=${messages.size}")

        for (attempt in 0..1) {
            val payloadStr = payload.toString()
            val request = buildJsonPostRequest(url, payloadStr, acceptEventStream = true)
            if (attempt == 0) {
                val wireBytes = request.body?.contentLength() ?: payloadStr.length.toLong()
                Log.i(TAG, "LLM stream payload raw=${payloadStr.length}B wire=${wireBytes}B model=$cleanModel")
            }

            var shouldRetry = false
            var emittedAnyDelta = false
            val result = try {
                executeCancellable(request, readTimeoutSec = streamReadTimeoutSec) { response ->
                    if (!response.isSuccessful) {
                        val bodyStr = response.body?.string().orEmpty()
                        val lowErr = bodyStr.lowercase()
                        if (attempt == 0 && response.code == 400 && lowErr.contains("thinking") && lowErr.contains("not supported")) {
                            val genCfg = payload.optJSONObject("generationConfig")
                            val tCfg = genCfg?.optJSONObject("thinkingConfig")
                            if (genCfg != null && tCfg != null) {
                                if (!tCfg.optString("thinkingLevel").equals("LOW", ignoreCase = true)) {
                                    genCfg.put("thinkingConfig", JSONObject().put("thinkingLevel", "LOW"))
                                } else {
                                    genCfg.remove("thinkingConfig")
                                }
                                shouldRetry = true
                                return@executeCancellable null
                            }
                        }
                        if (attempt == 0 && (response.code == 503 || response.code == 502 || response.code == 429)) {
                            Log.w(TAG, "LLM stream transient HTTP ${response.code} on $cleanModel; retrying once on fresh connection")
                            shouldRetry = true
                            return@executeCancellable null
                        }
                        val errMsg = extractErrorMessage(bodyStr).ifBlank { "HTTP ${response.code}" }
                        throw IOException("Gemini API error (${response.code}): $errMsg")
                    }
                    val source = response.body?.source()
                        ?: return@executeCancellable LlmResponse(text = "No response returned by Gemini.")

                    val acc = StreamAccumulator()
                    var firstTokenLogged = false
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val line = source.readUtf8Line() ?: break
                        if (!line.startsWith("data:")) continue
                        val dataJson = line.removePrefix("data:").trim()
                        if (dataJson.isEmpty() || dataJson == "[DONE]") continue

                        val delta = consumeSseChunk(dataJson, acc)
                        if (delta.isNotEmpty() && acc.toolCalls.isEmpty()) {
                            emittedAnyDelta = true
                            if (!firstTokenLogged) {
                                firstTokenLogged = true
                                Log.i(TAG, "LLM stream first-token=${System.currentTimeMillis() - startMs}ms model=$cleanModel")
                            }
                            onTextDelta(delta)
                        }
                    }
                    val built = acc.toResponse()
                    Log.i(
                        TAG,
                        "LLM stream done in ${System.currentTimeMillis() - startMs}ms model=$cleanModel " +
                            "tools=${built.toolCalls.joinToString(",") { it.name }.ifBlank { "none" }} chars=${built.text.length}"
                    )
                    acc.lastUsage?.let { usage ->
                        TokenUsageTracker.emit(
                            model = cleanModel,
                            promptTokens = usage.promptTokens,
                            outputTokens = usage.outputTokens,
                            thoughtTokens = usage.thoughtTokens,
                            cachedTokens = usage.cachedTokens,
                            baseUrl = baseUrl
                        )
                    }
                    if (attempt == 0 &&
                        built.text.isBlank() &&
                        built.toolCalls.isEmpty() &&
                        acc.finishReason.equals("MAX_TOKENS", ignoreCase = true)
                    ) {
                        Log.w(TAG, "LLM stream exhausted MAX_TOKENS with empty output (model=$cleanModel); retrying once with LOW thinking and 12288 tokens")
                        val genCfg = payload.optJSONObject("generationConfig")
                            ?: JSONObject().also { payload.put("generationConfig", it) }
                        genCfg.put("maxOutputTokens", 12288)
                        val lower = cleanModel.lowercase()
                        if (lower.startsWith("gemini-4") || lower.startsWith("gemini-3")) {
                            genCfg.put("thinkingConfig", JSONObject().put("thinkingLevel", ThinkingLevel.LOW.apiValue))
                        }
                        shouldRetry = true
                        return@executeCancellable null
                    }
                    built
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                Log.w(TAG, "LLM stream error (attempt=$attempt, emitted=$emittedAnyDelta) on $cleanModel: ${err::class.java.simpleName}: ${err.message}")
                if (attempt == 0 && !emittedAnyDelta &&
                    (err is SocketTimeoutException || err is InterruptedIOException || err is EOFException)
                ) {
                    Log.w(TAG, "LLM stream transient ${err::class.java.simpleName} on $cleanModel; retrying once on clean socket")
                    shouldRetry = true
                    null
                } else {
                    throw err
                }
            }
            if (!shouldRetry && result != null) return@withContext result
        }
        LlmResponse(text = "No response returned by Gemini.")
    }

    /**
     * Multimodal vision call (single JPEG inlineData -> Gemini 4) for Screen Vision and Camera Peek.
     */
    suspend fun analyzeImage(
        jpegBytes: ByteArray,
        prompt: String,
        systemInstruction: String = "You are J.A.R.V.I.S. visual analysis module. Answer accurately and concisely based strictly on the image."
    ): String = analyzeImages(
        imagesJpeg = listOf("" to jpegBytes),
        prompt = prompt,
        systemInstruction = systemInstruction
    )

    /**
     * Multi-image multimodal vision call (v6.8.3 Dual-Source Vision):
     * Sends one or more labeled JPEG images (e.g. "Phone Screen" + "Rear Camera") in a SINGLE
     * Gemini Vision request using the warm shared HTTP/2 singleton + coroutine cancellation.
     */
    suspend fun analyzeImages(
        imagesJpeg: List<Pair<String, ByteArray>>,
        prompt: String,
        systemInstruction: String = "You are J.A.R.V.I.S. visual analysis module. Answer accurately and concisely based strictly on the provided images."
    ): String = withContext(Dispatchers.IO) {
        val cleanModel = model.trim().removePrefix("models/").ifBlank { AiProvider.GEMINI.defaultModel }
        val url = "${baseUrl.trimEnd('/')}/models/$cleanModel:generateContent?key=${apiKey.trim()}"

        val lower = cleanModel.lowercase()
        val resolvedThinking = resolveThinkingLevel(lower)
        val genConfig = JSONObject()
            .put("temperature", 0.25)
            .put("maxOutputTokens", effectiveMaxOutputTokens(lower, resolvedThinking, 2048))
        if (lower.startsWith("gemini-4") || lower.startsWith("gemini-3")) {
            genConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", resolvedThinking))
        }

        val parts = JSONArray()
        for ((label, jpeg) in imagesJpeg) {
            if (jpeg.isEmpty()) continue
            if (label.isNotBlank()) {
                parts.put(JSONObject().put("text", "Image source: $label"))
            }
            val b64 = java.util.Base64.getEncoder().encodeToString(jpeg)
            parts.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", b64)
                )
            )
        }
        parts.put(JSONObject().put("text", prompt))

        val root = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", genConfig)

        val payloadStr = root.toString()
        val visionReadTimeoutSec = streamingReadTimeoutSecForModel(cleanModel)
        val startMs = System.currentTimeMillis()
        Log.i(TAG, "Vision start model=$cleanModel imgs=${imagesJpeg.size} raw=${payloadStr.length}B")

        val visionClient = if (httpClient === sharedDefaultHttpClient) visionFreshHttpClient else httpClient

        for (attempt in 0..1) {
            val req = buildJsonPostRequest(url, payloadStr)
            var shouldRetry = false
            val res = try {
                executeCancellable(req, readTimeoutSec = visionReadTimeoutSec, clientOverride = visionClient) { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        if (attempt == 0 && (resp.code == 503 || resp.code == 502 || resp.code == 429)) {
                            Log.w(TAG, "Vision transient HTTP ${resp.code} on $cleanModel; retrying once")
                            shouldRetry = true
                            return@executeCancellable null
                        }
                        val errMsg = extractErrorMessage(bodyStr).ifBlank { "HTTP ${resp.code}" }
                        throw IOException("Gemini Vision error (${resp.code}): $errMsg")
                    }
                    TokenUsageTracker.emitFromGeminiResponse(cleanModel, bodyStr, baseUrl)
                    val out = parseResponseBody(bodyStr).text.ifBlank { "No visual details returned." }
                    Log.i(TAG, "Vision done in ${System.currentTimeMillis() - startMs}ms model=$cleanModel chars=${out.length}")
                    out
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                Log.w(TAG, "Vision error (attempt=$attempt) on $cleanModel: ${err::class.java.simpleName}: ${err.message}")
                if (attempt == 0 && (err is SocketTimeoutException || err is InterruptedIOException || err is EOFException || err is SocketException)) {
                    Log.w(TAG, "Vision transient ${err::class.java.simpleName} on $cleanModel; retrying once on clean socket")
                    shouldRetry = true
                    null
                } else {
                    throw err
                }
            }
            if (!shouldRetry && res != null) return@withContext res
        }
        "No visual details returned."
    }

    /**
     * Streaming multimodal vision call (v6.3.0 Ultra-Fast Streaming Drawing Engine):
     * Uses `:streamGenerateContent?alt=sse` with the same `thinkingConfig`, optional `responseMimeType`,
     * and inline JPEG part as [analyzeImage], forwarding non-thought text deltas incrementally to
     * [onTextDelta] while emitting `usageMetadata` ONCE at stream end (zero double-counting).
     */
    suspend fun analyzeImageStream(
        jpegBytes: ByteArray,
        prompt: String,
        systemInstruction: String = "You are J.A.R.V.I.S. visual analysis module. Answer accurately and concisely based strictly on the image.",
        maxOutputTokens: Int = 8192,
        responseMimeType: String? = null,
        onTextDelta: suspend (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val cleanModel = model.trim().removePrefix("models/").ifBlank { AiProvider.GEMINI.defaultModel }
        val url = "${baseUrl.trimEnd('/')}/models/$cleanModel:streamGenerateContent?alt=sse&key=${apiKey.trim()}"
        val payload = buildAnalyzeImageStreamRequestBody(
            cleanModel = cleanModel,
            jpegBytes = jpegBytes,
            prompt = prompt,
            systemInstruction = systemInstruction,
            maxOutputTokens = maxOutputTokens,
            responseMimeType = responseMimeType
        )
        val startMs = System.currentTimeMillis()

        for (attempt in 0..1) {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "text/event-stream")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            var shouldRetry = false
            val streamResult = executeCancellable(req) { resp ->
                if (!resp.isSuccessful) {
                    val bodyStr = resp.body?.string().orEmpty()
                    val lowErr = bodyStr.lowercase()
                    if (attempt == 0 && resp.code == 400 && lowErr.contains("thinking") && lowErr.contains("not supported")) {
                        val genCfg = payload.optJSONObject("generationConfig")
                        val tCfg = genCfg?.optJSONObject("thinkingConfig")
                        if (genCfg != null && tCfg != null) {
                            if (!tCfg.optString("thinkingLevel").equals("LOW", ignoreCase = true)) {
                                genCfg.put("thinkingConfig", JSONObject().put("thinkingLevel", "LOW"))
                            } else {
                                genCfg.remove("thinkingConfig")
                            }
                            shouldRetry = true
                            return@executeCancellable null
                        }
                    }
                    val errMsg = extractErrorMessage(bodyStr).ifBlank { "HTTP ${resp.code}" }
                    throw IOException("Gemini Vision stream error (${resp.code}): $errMsg")
                }

                val source = resp.body?.source() ?: return@executeCancellable ""
                val acc = StreamAccumulator()
                var firstTokenLogged = false
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val dataJson = line.removePrefix("data:").trim()
                    if (dataJson.isEmpty() || dataJson == "[DONE]") continue

                    val delta = consumeSseChunk(dataJson, acc)
                    if (delta.isNotEmpty()) {
                        if (!firstTokenLogged) {
                            firstTokenLogged = true
                            Log.i(TAG, "Vision stream first-token=${System.currentTimeMillis() - startMs}ms model=$cleanModel")
                        }
                        onTextDelta(delta)
                    }
                }
                acc.lastUsage?.let { usage ->
                    TokenUsageTracker.emit(
                        model = cleanModel,
                        promptTokens = usage.promptTokens,
                        outputTokens = usage.outputTokens,
                        thoughtTokens = usage.thoughtTokens,
                        cachedTokens = usage.cachedTokens,
                        baseUrl = baseUrl
                    )
                }
                val fullText = acc.spokenText.toString().trim()
                if (fullText.isEmpty() && acc.blockReason.isNotBlank()) {
                    "Request blocked by Gemini safety filter (${acc.blockReason})."
                } else {
                    fullText
                }
            }
            if (!shouldRetry && streamResult != null) {
                return@withContext streamResult
            }
        }
        ""
    }

    internal fun buildAnalyzeImageStreamRequestBody(
        cleanModel: String,
        jpegBytes: ByteArray,
        prompt: String,
        systemInstruction: String,
        maxOutputTokens: Int = 8192,
        responseMimeType: String? = null
    ): JSONObject {
        val lower = cleanModel.lowercase()
        val resolvedThinking = resolveThinkingLevel(lower)
        val effectiveTokens = effectiveMaxOutputTokens(lower, resolvedThinking, maxOutputTokens).coerceIn(256, 16384)
        val genConfig = JSONObject()
            .put("temperature", 0.25)
            .put("maxOutputTokens", effectiveTokens)
        if (!responseMimeType.isNullOrBlank()) {
            genConfig.put("responseMimeType", responseMimeType.trim())
        }
        if (lower.startsWith("gemini-4") || lower.startsWith("gemini-3")) {
            genConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", resolvedThinking))
        }

        val parts = JSONArray()
        if (jpegBytes.isNotEmpty()) {
            val b64 = java.util.Base64.getEncoder().encodeToString(jpegBytes)
            parts.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", b64)
                )
            )
        }
        parts.put(JSONObject().put("text", prompt))

        return JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", genConfig)
    }

    /**
     * Deep Tier 2 specialist invocation (text + optional screen/camera JPEG images)
     * using configured strong model (typically gemini-4-neon with thinkingLevel=MEDIUM).
     */
    suspend fun deepThink(
        task: String,
        imagesJpeg: List<Pair<String, ByteArray>> = emptyList(),
        systemInstruction: String = "You are J.A.R.V.I.S. Tier 2 Deep Reasoning Specialist. Think carefully and return a clear, accurate, concise answer (plain text, matching the user's language) suitable for J.A.R.V.I.S. to relay or act upon.",
        maxOutputTokens: Int = 8192,
        temperature: Double = 0.25,
        responseMimeType: String? = null
    ): String = withContext(Dispatchers.IO) {
        val cleanModel = model.trim().removePrefix("models/").ifBlank { GeminiModel.NEON.apiId }
        val url = "${baseUrl.trimEnd('/')}/models/$cleanModel:generateContent?key=${apiKey.trim()}"
        val payload = buildDeepThinkRequestBody(
            task = task,
            imagesJpeg = imagesJpeg,
            systemInstruction = systemInstruction,
            maxOutputTokens = maxOutputTokens,
            temperature = temperature,
            responseMimeType = responseMimeType
        )

        for (attempt in 0..1) {
            val req = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val text = executeCancellable(req, readTimeoutSec = DEEP_THINK_READ_TIMEOUT_SEC) { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val errMsg = extractErrorMessage(bodyStr).ifBlank { "HTTP ${resp.code}" }
                    throw IOException("Gemini Deep Think error (${resp.code}): $errMsg")
                }
                TokenUsageTracker.emitFromGeminiResponse(cleanModel, bodyStr, baseUrl)
                val root = runCatching { JSONObject(bodyStr) }.getOrNull()
                val candidates = root?.optJSONArray("candidates")
                val hasCandidates = candidates != null && candidates.length() > 0
                val finishReason = candidates?.optJSONObject(0)?.optString("finishReason", "").orEmpty()
                val parsed = parseResponseBody(bodyStr)
                val blockReason = root?.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
                if (!hasCandidates && blockReason.isNotBlank()) {
                    return@executeCancellable parsed.text
                }
                val nonThoughtText = if (hasCandidates) parsed.text.trim() else ""
                if (nonThoughtText.isNotBlank()) {
                    return@executeCancellable nonThoughtText
                }
                Log.w(
                    TAG,
                    "Gemini Deep Think attempt=${attempt + 1} returned empty non-thought text (model=$cleanModel, finishReason=$finishReason)"
                )
                null
            }

            if (text != null) {
                return@withContext text
            }

            if (attempt == 0) {
                val genCfg = payload.optJSONObject("generationConfig")
                    ?: JSONObject().also { payload.put("generationConfig", it) }
                genCfg.put("maxOutputTokens", 16384)
                val lower = cleanModel.lowercase()
                if (lower.startsWith("gemini-4") || lower.startsWith("gemini-3")) {
                    genCfg.put("thinkingConfig", JSONObject().put("thinkingLevel", ThinkingLevel.LOW.apiValue))
                }
            }
        }
        throw IOException("Gemini Deep Think returned an empty response (token budget exhausted).")
    }

    /**
     * Phase 4 Hybrid AI Generative Paint Mode: calls Gemini native multimodal image-editing
     * models with `responseModalities = ["TEXT", "IMAGE"]`, trying the cached working model
     * first and falling back through [DEFAULT_IMAGE_EDIT_MODELS].
     *
     * @return Triple of `(editedImageBytes, noteOrError, modelUsed)`.
     */
    suspend fun editImageWithAi(
        imageBytes: ByteArray,
        prompt: String,
        mimeType: String = "image/jpeg"
    ): Triple<ByteArray?, String, String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Triple(null, "Gemini API key is not configured for AI paint.", "")
        }
        if (imageBytes.isEmpty()) {
            return@withContext Triple(null, "Source image is empty.", "")
        }
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isBlank()) {
            return@withContext Triple(null, "AI paint prompt is required.", "")
        }

        val candidates = buildList {
            cachedWorkingImageEditModel?.takeIf { it.isNotBlank() }?.let { add(it) }
            DEFAULT_IMAGE_EDIT_MODELS.forEach { m -> if (m !in this) add(m) }
        }
        val payload = buildImageEditRequestBody(imageBytes, cleanPrompt, mimeType)
        val payloadStr = payload.toString()
        var lastError = "No image-editing model returned an edited image."
        var lastModel = candidates.firstOrNull().orEmpty()

        for (candidate in candidates) {
            currentCoroutineContext().ensureActive()
            lastModel = candidate
            val url = "${baseUrl.trimEnd('/')}/models/$candidate:generateContent?key=${apiKey.trim()}"
            val req = Request.Builder()
                .url(url)
                .post(payloadStr.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            try {
                val attemptResult = executeCancellable(req, readTimeoutSec = DEEP_THINK_READ_TIMEOUT_SEC) { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val errMsg = extractErrorMessage(bodyStr).ifBlank { "HTTP ${resp.code}" }
                        lastError = "Gemini AI Paint ($candidate, HTTP ${resp.code}): $errMsg"
                        Log.w(TAG, lastError)
                        if (cachedWorkingImageEditModel == candidate && (resp.code == 404 || resp.code == 400)) {
                            cachedWorkingImageEditModel = null
                        }
                        return@executeCancellable null
                    }
                    TokenUsageTracker.emitFromGeminiResponse(candidate, bodyStr, baseUrl)
                    val (editedBytes, _, note) = parseImageEditResponse(bodyStr)
                    if (editedBytes != null && editedBytes.isNotEmpty()) {
                        cachedWorkingImageEditModel = candidate
                        Triple(editedBytes, note, candidate)
                    } else {
                        lastError = note.ifBlank { "Model $candidate returned no edited image payload." }
                        Log.w(TAG, "AI paint no-image response from $candidate: $lastError")
                        null
                    }
                }
                if (attemptResult != null) {
                    return@withContext attemptResult
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                lastError = "Gemini AI Paint ($candidate) failed: ${e.message ?: e::class.java.simpleName}"
                Log.w(TAG, lastError, e)
            }
        }
        Triple(null, lastError, lastModel)
    }

    internal fun buildDeepThinkRequestBody(
        task: String,
        imagesJpeg: List<Pair<String, ByteArray>> = emptyList(),
        systemInstruction: String,
        maxOutputTokens: Int = 8192,
        temperature: Double = 0.25,
        responseMimeType: String? = null
    ): JSONObject {
        val cleanModel = model.trim().removePrefix("models/").lowercase().ifBlank { GeminiModel.NEON.apiId }
        val rawLevel = thinkingLevel?.trim()?.takeIf { it.isNotBlank() }?.let { ThinkingLevel.fromStored(it).apiValue }
            ?: ThinkingLevel.MEDIUM.apiValue
        val level = if (rawLevel == ThinkingLevel.MINIMAL.apiValue && !supportsMinimalThinking(cleanModel)) {
            ThinkingLevel.LOW.apiValue
        } else {
            rawLevel
        }
        val effectiveTokens = effectiveMaxOutputTokens(cleanModel, level, maxOutputTokens).coerceIn(256, 16384)
        val genConfig = JSONObject()
            .put("temperature", temperature)
            .put("maxOutputTokens", effectiveTokens)
        if (!responseMimeType.isNullOrBlank()) {
            genConfig.put("responseMimeType", responseMimeType.trim())
        }
        if (cleanModel.startsWith("gemini-4") || cleanModel.startsWith("gemini-3")) {
            genConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", level))
        }

        val parts = JSONArray()
        for ((label, jpeg) in imagesJpeg) {
            if (jpeg.isEmpty()) continue
            if (label.isNotBlank()) {
                parts.put(JSONObject().put("text", "Attached visual context: $label"))
            }
            val b64 = java.util.Base64.getEncoder().encodeToString(jpeg)
            parts.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", b64)
                )
            )
        }
        parts.put(JSONObject().put("text", task))

        return JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", genConfig)
    }

    internal fun effectiveMaxOutputTokens(cleanModel: String, resolvedThinking: String, requested: Int): Int {
        val lower = cleanModel.trim().removePrefix("models/").lowercase()
        val floor = when {
            resolvedThinking.equals("MEDIUM", ignoreCase = true) ||
                lower.contains("neon") ||
                lower.contains("carbon") -> {
                if (requested >= 8192 && lower.contains("carbon")) 12288 else 8192
            }
            resolvedThinking.equals("LOW", ignoreCase = true) ||
                lower.contains("hydrogen") -> 4096
            else -> 2048
        }
        return maxOf(floor, requested).coerceIn(256, 16384)
    }

    internal fun resolveThinkingLevel(cleanModel: String): String {
        val explicit = thinkingLevel?.trim().orEmpty()
        if (explicit.isNotBlank()) {
            val resolved = ThinkingLevel.fromStored(explicit).apiValue
            return if (resolved == ThinkingLevel.MINIMAL.apiValue && !supportsMinimalThinking(cleanModel)) {
                ThinkingLevel.LOW.apiValue
            } else {
                resolved
            }
        }
        return defaultThinkingLevelForModel(cleanModel)
    }

    /**
     * Live Google Search Grounding call using Gemini's built-in {"google_search": {}} tool.
     * Kept separate from custom functionDeclarations as required by Gemini REST API.
     */
    suspend fun groundedWebSearch(query: String): String = withContext(Dispatchers.IO) {
        val cleanModel = model.trim().removePrefix("models/").ifBlank { AiProvider.GEMINI.defaultModel }
        val url = "${baseUrl.trimEnd('/')}/models/$cleanModel:generateContent?key=${apiKey.trim()}"

        val genConfig = JSONObject()
            .put("temperature", 0.2)
            .put("maxOutputTokens", 768)
        val lower = cleanModel.lowercase()
        if (lower.startsWith("gemini-4") || lower.startsWith("gemini-3")) {
            genConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", resolveThinkingLevel(lower)))
        }

        val root = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put(
                            "text",
                            "Use Google Search grounding to answer with accurate, up-to-date facts. Reply concisely in plain text (no markdown) in the same language as the query."
                        )
                    )
                )
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", query)))
                )
            )
            .put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            .put("generationConfig", genConfig)

        val req = Request.Builder()
            .url(url)
            .post(root.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        executeCancellable(req) { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errMsg = extractErrorMessage(bodyStr).ifBlank { "HTTP ${resp.code}" }
                throw IOException("Gemini Search Grounding error (${resp.code}): $errMsg")
            }
            TokenUsageTracker.emitFromGeminiResponse(cleanModel, bodyStr, baseUrl)
            val parsedText = parseResponseBody(bodyStr).text
            val sources = extractGroundingSources(bodyStr)
            if (sources.isNotEmpty()) {
                "$parsedText\nSources: ${sources.joinToString(", ")}"
            } else {
                parsedText.ifBlank { "No live web answer found." }
            }
        }
    }

    internal fun extractGroundingSources(bodyStr: String): List<String> = runCatching {
        val root = JSONObject(bodyStr)
        val cand = root.optJSONArray("candidates")?.optJSONObject(0) ?: return emptyList()
        val chunks = cand.optJSONObject("groundingMetadata")?.optJSONArray("groundingChunks") ?: return emptyList()
        val titles = LinkedHashSet<String>()
        for (i in 0 until chunks.length()) {
            val web = chunks.optJSONObject(i)?.optJSONObject("web") ?: continue
            val title = web.optString("title", "").trim()
            if (title.isNotBlank()) titles.add(title)
            if (titles.size >= 3) break
        }
        titles.toList()
    }.getOrDefault(emptyList())

    internal class StreamAccumulator {
        val spokenText = StringBuilder()
        val toolCalls = mutableListOf<ToolCall>()
        val rawParts = JSONArray()
        var blockReason: String = ""
        var finishReason: String = ""
        var lastUsage: ExtractedTokenUsage? = null

        fun toResponse(): LlmResponse {
            val text = spokenText.toString().trim()
            if (text.isEmpty() && toolCalls.isEmpty() && blockReason.isNotBlank()) {
                return LlmResponse("Request blocked by Gemini safety filter ($blockReason).")
            }
            return LlmResponse(
                text = text,
                toolCalls = toolCalls.toList(),
                rawGeminiParts = if (rawParts.length() > 0) JSONArray(rawParts.toString()) else null
            )
        }
    }

    internal fun consumeSseChunk(dataJson: String, acc: StreamAccumulator): String {
        val root = runCatching { JSONObject(dataJson) }.getOrNull() ?: return ""
        TokenUsageTracker.extractGeminiUsage(root)?.let { acc.lastUsage = it }
        val candidates = root.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val br = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            if (br.isNotBlank()) acc.blockReason = br
            return ""
        }
        val cand0 = candidates.getJSONObject(0)
        val fr = cand0.optString("finishReason", "").trim()
        if (fr.isNotBlank()) acc.finishReason = fr
        val parts = cand0.optJSONObject("content")?.optJSONArray("parts") ?: return ""
        val deltaBuilder = StringBuilder()

        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            acc.rawParts.put(JSONObject(part.toString()))

            val isInternalThought = part.optBoolean("thought", false)
            val txt = part.optString("text", "")
            if (txt.isNotEmpty() && !isInternalThought) {
                acc.spokenText.append(txt)
                deltaBuilder.append(txt)
            }

            val fnCall = part.optJSONObject("functionCall")
            if (fnCall != null) {
                val name = fnCall.optString("name", "")
                val args = fnCall.optJSONObject("args") ?: JSONObject()
                val sig = part.optString("thoughtSignature", "")
                    .ifBlank { part.optString("thought_signature", "") }
                    .ifBlank { null }
                if (name.isNotBlank()) {
                    acc.toolCalls.add(
                        ToolCall(
                            id = "gem_${UUID.randomUUID().toString().take(8)}",
                            name = name,
                            arguments = args,
                            thoughtSignature = sig
                        )
                    )
                }
            }
        }
        return deltaBuilder.toString()
    }

    internal fun buildRequestBody(
        systemPrompt: String,
        messages: List<LlmMessage>,
        tools: List<ToolSpec>
    ): JSONObject {
        val rawTurns = mutableListOf<JSONObject>()
        for (msg in messages) {
            when (msg) {
                is LlmMessage.User -> {
                    val userParts = JSONArray()
                    val audioBytes = msg.audioWav
                    if (audioBytes != null && audioBytes.isNotEmpty()) {
                        val b64 = java.util.Base64.getEncoder().encodeToString(audioBytes)
                        userParts.put(
                            JSONObject().put(
                                "inlineData",
                                JSONObject()
                                    .put("mimeType", "audio/wav")
                                    .put("data", b64)
                            )
                        )
                    }
                    if (msg.content.isNotBlank() || userParts.length() == 0) {
                        userParts.put(JSONObject().put("text", msg.content))
                    }
                    rawTurns.add(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", userParts)
                    )
                }

                is LlmMessage.Assistant -> {
                    val parts = if (msg.rawGeminiParts != null && msg.rawGeminiParts.length() > 0) {
                        // Preserve exact raw model parts (including thoughtSignature & thought blocks)
                        JSONArray(msg.rawGeminiParts.toString())
                    } else {
                        JSONArray().apply {
                            if (msg.content.isNotBlank()) {
                                put(JSONObject().put("text", msg.content))
                            }
                            for (tc in msg.toolCalls) {
                                val callPart = JSONObject().put(
                                    "functionCall",
                                    JSONObject()
                                        .put("name", tc.name)
                                        .put("args", tc.arguments)
                                )
                                if (!tc.thoughtSignature.isNullOrBlank()) {
                                    callPart.put("thoughtSignature", tc.thoughtSignature)
                                }
                                put(callPart)
                            }
                        }
                    }
                    if (parts.length() > 0) {
                        rawTurns.add(JSONObject().put("role", "model").put("parts", parts))
                    }
                }

                is LlmMessage.ToolOutput -> {
                    val fnResp = JSONObject()
                        .put("name", msg.toolName)
                        .put("response", JSONObject().put("result", msg.output))
                    val part = JSONObject().put("functionResponse", fnResp)

                    // Group consecutive functionResponse parts into one user turn as required by Gemini API
                    val lastTurn = rawTurns.lastOrNull()
                    val lastParts = lastTurn?.optJSONArray("parts")
                    val canAppend = lastTurn?.optString("role") == "user" &&
                        lastParts != null &&
                        lastParts.length() > 0 &&
                        lastParts.getJSONObject(0).has("functionResponse")

                    if (canAppend) {
                        lastParts!!.put(part)
                    } else {
                        rawTurns.add(
                            JSONObject()
                                .put("role", "user")
                                .put("parts", JSONArray().put(part))
                        )
                    }
                }
            }
        }

        val contents = sanitizeGeminiContents(rawTurns)

        val cleanModel = model.trim().removePrefix("models/").lowercase()
        val resolvedThinking = resolveThinkingLevel(cleanModel)
        val genConfig = JSONObject()
            .put("temperature", 0.35)
            .put("maxOutputTokens", effectiveMaxOutputTokens(cleanModel, resolvedThinking, 2048))
        if (cleanModel.startsWith("gemini-4") || cleanModel.startsWith("gemini-3")) {
            genConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", resolvedThinking))
        }

        val root = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            )
            put("contents", contents)
            put("generationConfig", genConfig)
        }

        if (tools.isNotEmpty()) {
            val declarations = JSONArray()
            for (tool in tools) {
                declarations.put(
                    JSONObject()
                        .put("name", tool.name)
                        .put("description", tool.description)
                        .put("parameters", toGeminiSchema(tool.toJsonSchema()))
                )
            }
            root.put(
                "tools",
                JSONArray().put(JSONObject().put("functionDeclarations", declarations))
            )
        }
        return root
    }

    internal fun parseResponseBody(bodyStr: String): LlmResponse {
        val root = JSONObject(bodyStr)
        val candidates = root.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val blockReason = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            return LlmResponse(
                text = if (blockReason.isNotBlank()) "Request blocked by Gemini safety filter ($blockReason)." else "No response returned by Gemini."
            )
        }
        val content = candidates.getJSONObject(0).optJSONObject("content")
        val parts = content?.optJSONArray("parts") ?: JSONArray()

        val textParts = mutableListOf<String>()
        val toolCalls = mutableListOf<ToolCall>()

        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            val isInternalThought = part.optBoolean("thought", false)
            val txt = part.optString("text", "")
            if (txt.isNotBlank() && !isInternalThought) {
                textParts.add(txt)
            }

            val fnCall = part.optJSONObject("functionCall")
            if (fnCall != null) {
                val name = fnCall.optString("name", "")
                val args = fnCall.optJSONObject("args") ?: JSONObject()
                val sig = part.optString("thoughtSignature", "")
                    .ifBlank { part.optString("thought_signature", "") }
                    .ifBlank { null }
                if (name.isNotBlank()) {
                    toolCalls.add(
                        ToolCall(
                            id = "gem_${UUID.randomUUID().toString().take(8)}",
                            name = name,
                            arguments = args,
                            thoughtSignature = sig
                        )
                    )
                }
            }
        }
        val rawCopy = if (parts.length() > 0) JSONArray(parts.toString()) else null
        return LlmResponse(
            text = textParts.joinToString("\n").trim(),
            toolCalls = toolCalls,
            rawGeminiParts = rawCopy
        )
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

    private fun isFunctionResponseTurn(turn: JSONObject): Boolean {
        if (turn.optString("role") != "user") return false
        val parts = turn.optJSONArray("parts") ?: return false
        for (i in 0 until parts.length()) {
            if (parts.optJSONObject(i)?.has("functionResponse") == true) return true
        }
        return false
    }

    private fun isPlainUserTurn(turn: JSONObject): Boolean =
        turn.optString("role") == "user" && !isFunctionResponseTurn(turn)

    private fun isModelFunctionCallTurn(turn: JSONObject): Boolean {
        if (turn.optString("role") != "model") return false
        val parts = turn.optJSONArray("parts") ?: return false
        for (i in 0 until parts.length()) {
            if (parts.optJSONObject(i)?.has("functionCall") == true) return true
        }
        return false
    }

    private fun stripFunctionCallParts(modelTurn: JSONObject): JSONObject? {
        val parts = modelTurn.optJSONArray("parts") ?: return null
        val kept = JSONArray()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            if (p.has("functionCall")) continue
            if (p.optBoolean("thought", false)) continue
            if (p.optString("text", "").isNotBlank()) {
                kept.put(JSONObject(p.toString()))
            }
        }
        return if (kept.length() > 0) {
            JSONObject().put("role", "model").put("parts", kept)
        } else {
            null
        }
    }

    private fun sanitizeGeminiContents(rawTurns: List<JSONObject>): JSONArray {
        val firstPlainUserIdx = rawTurns.indexOfFirst { isPlainUserTurn(it) }
        if (firstPlainUserIdx < 0) return JSONArray()

        val sanitized = mutableListOf<JSONObject>()
        for (i in firstPlainUserIdx until rawTurns.size) {
            val turn = rawTurns[i]
            when {
                isFunctionResponseTurn(turn) -> {
                    val prev = sanitized.lastOrNull()
                    if (prev != null && isModelFunctionCallTurn(prev)) {
                        sanitized.add(turn)
                    } else if (prev != null && isFunctionResponseTurn(prev)) {
                        val prevParts = prev.optJSONArray("parts")
                        val curParts = turn.optJSONArray("parts")
                        if (prevParts != null && curParts != null) {
                            for (k in 0 until curParts.length()) {
                                prevParts.put(curParts.get(k))
                            }
                        }
                    }
                    // Otherwise drop orphaned functionResponse without preceding model functionCall
                }

                isPlainUserTurn(turn) -> {
                    val prev = sanitized.lastOrNull()
                    if (prev != null && isModelFunctionCallTurn(prev)) {
                        sanitized.removeAt(sanitized.lastIndex)
                        stripFunctionCallParts(prev)?.let { sanitized.add(it) }
                    }
                    sanitized.add(turn)
                }

                isModelFunctionCallTurn(turn) -> {
                    val prev = sanitized.lastOrNull()
                    if (prev != null && isModelFunctionCallTurn(prev)) {
                        sanitized.removeAt(sanitized.lastIndex)
                        stripFunctionCallParts(prev)?.let { sanitized.add(it) }
                    }
                    val currentPrev = sanitized.lastOrNull()
                    if (currentPrev != null && currentPrev.optString("role") == "user") {
                        sanitized.add(turn)
                    } else if (currentPrev != null && currentPrev.optString("role") == "model") {
                        val prevParts = currentPrev.optJSONArray("parts")
                        val curParts = turn.optJSONArray("parts")
                        if (prevParts != null && curParts != null) {
                            for (k in 0 until curParts.length()) {
                                prevParts.put(curParts.get(k))
                            }
                        }
                    }
                }

                else -> {
                    val prev = sanitized.lastOrNull()
                    if (prev != null && isModelFunctionCallTurn(prev)) {
                        sanitized.removeAt(sanitized.lastIndex)
                        stripFunctionCallParts(prev)?.let { sanitized.add(it) }
                    }
                    sanitized.add(turn)
                }
            }
        }
        while (sanitized.isNotEmpty() && !isPlainUserTurn(sanitized.first())) {
            sanitized.removeAt(0)
        }
        val out = JSONArray()
        sanitized.forEach { out.put(it) }
        return out
    }

    private fun extractErrorMessage(body: String): String = runCatching {
        JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
    }.getOrDefault(body.take(200))

    companion object {
        private const val TAG = "GeminiLlm"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        val DEFAULT_IMAGE_EDIT_MODELS: List<String> = listOf(
            "gemini-3.1-flash-image-preview",
            "gemini-2.5-flash-image",
            "gemini-2.0-flash-preview-image-generation"
        )

        @Volatile
        private var cachedWorkingImageEditModel: String? = null

        internal fun clearCachedWorkingImageEditModel() {
            cachedWorkingImageEditModel = null
        }

        internal fun getCachedWorkingImageEditModel(): String? = cachedWorkingImageEditModel

        /**
         * Pure-JVM builder for Gemini native multimodal image-editing requests
         * (`generationConfig.responseModalities = ["TEXT", "IMAGE"]`).
         */
        fun buildImageEditRequestBody(
            imageBytes: ByteArray,
            prompt: String,
            mimeType: String = "image/jpeg"
        ): JSONObject {
            val safeMime = mimeType.trim().ifBlank { "image/jpeg" }
            val b64 = java.util.Base64.getEncoder().encodeToString(imageBytes)
            val editDirective =
                "Edit the provided image according to this instruction while preserving the original framing, " +
                    "aspect ratio, and untouched regions as faithfully as possible:\n$prompt"
            val parts = JSONArray()
                .put(JSONObject().put("text", editDirective))
                .put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", safeMime)
                            .put("data", b64)
                    )
                )
            val genConfig = JSONObject()
                .put("responseModalities", JSONArray().put("TEXT").put("IMAGE"))
            return JSONObject()
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", parts)
                    )
                )
                .put("generationConfig", genConfig)
        }

        /**
         * Pure-JVM parser extracting decoded image bytes, returned MIME type, and optional text note
         * from a Gemini multimodal `generateContent` JSON response.
         *
         * @return Triple of `(imageBytesOrNull, mimeType, textNote)`.
         */
        fun parseImageEditResponse(bodyStr: String): Triple<ByteArray?, String, String> {
            val root = runCatching { JSONObject(bodyStr) }.getOrNull()
                ?: return Triple(null, "", "Invalid JSON response from Gemini image edit.")
            val candidates = root.optJSONArray("candidates")
            if (candidates == null || candidates.length() == 0) {
                val blockReason = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
                val msg = if (blockReason.isNotBlank()) {
                    "Image edit blocked by safety filter ($blockReason)."
                } else {
                    "No candidates returned by Gemini image edit."
                }
                return Triple(null, "", msg)
            }
            var decodedBytes: ByteArray? = null
            var detectedMime = ""
            val textParts = mutableListOf<String>()

            for (cIdx in 0 until candidates.length()) {
                val parts = candidates.optJSONObject(cIdx)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?: continue
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.optBoolean("thought", false)) continue
                    val txt = part.optString("text", "").trim()
                    if (txt.isNotBlank()) textParts.add(txt)

                    if (decodedBytes == null) {
                        val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                        val rawB64 = inline?.optString("data", "").orEmpty().trim()
                        if (rawB64.isNotBlank()) {
                            val bytes = runCatching {
                                java.util.Base64.getDecoder().decode(rawB64.replace("\\s+".toRegex(), ""))
                            }.getOrNull()
                            if (bytes != null && bytes.isNotEmpty()) {
                                decodedBytes = bytes
                                detectedMime = inline?.optString("mimeType", "")
                                    .orEmpty()
                                    .ifBlank { inline?.optString("mime_type", "").orEmpty() }
                                    .ifBlank { "image/png" }
                            }
                        }
                    }
                }
                if (decodedBytes != null) break
            }
            return Triple(decodedBytes, detectedMime, textParts.joinToString("\n").trim())
        }

        fun supportsMinimalThinking(modelId: String): Boolean {
            val lower = modelId.trim().removePrefix("models/").lowercase()
            return lower.contains("flash-lite")
        }

        fun defaultThinkingLevelForModel(modelId: String): String {
            val lower = modelId.trim().removePrefix("models/").lowercase()
            return when {
                lower.contains("neon") || lower.contains("carbon") -> ThinkingLevel.MEDIUM.apiValue
                lower.contains("flash-lite") -> ThinkingLevel.MINIMAL.apiValue
                else -> ThinkingLevel.LOW.apiValue
            }
        }

        const val DEFAULT_READ_TIMEOUT_SEC = 30L
        const val DEFAULT_CALL_TIMEOUT_SEC = 45L
        const val DEEP_THINK_READ_TIMEOUT_SEC = 45L
        const val HTTP2_PING_INTERVAL_SEC = 20L
        const val GZIP_REQUEST_MIN_BYTES = 2_048
        private const val DEPRIORITIZED_IP_TTL_MS = 90_000L

        private val deprioritizedIps = ConcurrentHashMap<String, Long>()

        internal fun deprioritizeIp(hostAddress: String?, nowMs: Long = System.currentTimeMillis()) {
            val ip = hostAddress?.trim().orEmpty()
            if (ip.isNotEmpty()) {
                deprioritizedIps[ip] = nowMs + DEPRIORITIZED_IP_TTL_MS
            }
        }

        internal fun clearDeprioritizedIps() {
            deprioritizedIps.clear()
        }

        internal fun streamingReadTimeoutSecForModel(modelId: String): Long {
            val lower = modelId.trim().removePrefix("models/").lowercase()
            return when {
                lower.contains("flash-lite") -> 18L
                lower.contains("neon") || lower.contains("carbon") -> 35L
                else -> 24L
            }
        }

        /**
         * Builds a JSON POST [Request], transparently gzip-compressing payloads >= [GZIP_REQUEST_MIN_BYTES]
         * when talking to Google's `generativelanguage.googleapis.com` frontend (which natively
         * decompresses `Content-Encoding: gzip` before JSON parsing — cutting ~26 KB tool requests
         * down to ~4 KB / 3 TCP packets for vastly higher resilience on lossy mobile Wi-Fi).
         */
        internal fun buildJsonPostRequest(
            url: String,
            jsonBody: String,
            acceptEventStream: Boolean = false
        ): Request {
            val rawBytes = jsonBody.toByteArray(Charsets.UTF_8)
            val useGzip = rawBytes.size >= GZIP_REQUEST_MIN_BYTES &&
                url.contains("generativelanguage.googleapis.com", ignoreCase = true)
            val builder = Request.Builder().url(url)
            if (acceptEventStream) {
                builder.header("Accept", "text/event-stream")
            }
            if (useGzip) {
                val compressed = ByteArrayOutputStream(rawBytes.size / 3).use { bos ->
                    GZIPOutputStream(bos).use { gz -> gz.write(rawBytes) }
                    bos.toByteArray()
                }
                builder.header("Content-Encoding", "gzip")
                builder.post(compressed.toRequestBody(JSON_MEDIA_TYPE))
            } else {
                builder.post(rawBytes.toRequestBody(JSON_MEDIA_TYPE))
            }
            return builder.build()
        }

        /**
         * Sorts healthy IPv4 addresses ahead of recently-stalled IPs and IPv6 (retaining IPv6 as
         * fallback on IPv6-only cellular networks). Prevents 10s-45s dead-route or single-edge-IP
         * TLS hangs on dual-stack routers and lossy Wi-Fi links.
         */
        val preferIpv4Dns: Dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val all = Dns.SYSTEM.lookup(hostname)
                val now = System.currentTimeMillis()
                val v4 = all.filter { it is Inet4Address }
                val v6 = all.filterNot { it is Inet4Address }
                val healthyV4 = mutableListOf<InetAddress>()
                val penalizedV4 = mutableListOf<InetAddress>()
                for (addr in v4) {
                    val key = addr.hostAddress.orEmpty()
                    val expiry = deprioritizedIps[key]
                    if (expiry != null && expiry > now) {
                        penalizedV4.add(addr)
                    } else {
                        if (expiry != null) deprioritizedIps.remove(key)
                        healthyV4.add(addr)
                    }
                }
                return if (v4.isEmpty()) all else healthyV4 + penalizedV4 + v6
            }
        }

        private fun createDiagnosticEventListenerFactory(): EventListener.Factory = EventListener.Factory {
            object : EventListener() {
                private var t0 = 0L
                private var dnsStart = 0L
                private var dnsMs = -1L
                private var dnsIps = ""
                private var connStart = 0L
                private var connMs = -1L
                private var connAddr = ""
                private var tlsStart = 0L
                private var tlsMs = -1L
                private var reqDoneMs = -1L
                private var hdrStart = 0L
                private var hdrMs = -1L
                private var reused = true
                private var lastPhase = "init"

                override fun callStart(call: Call) {
                    t0 = System.currentTimeMillis()
                    lastPhase = "callStart"
                }

                override fun dnsStart(call: Call, domainName: String) {
                    dnsStart = System.currentTimeMillis()
                    lastPhase = "dns($domainName)"
                }

                override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
                    dnsMs = System.currentTimeMillis() - dnsStart
                    dnsIps = inetAddressList.take(4).joinToString(",") { it.hostAddress.orEmpty() }
                    lastPhase = "dnsDone"
                }

                override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                    reused = false
                    connStart = System.currentTimeMillis()
                    connAddr = inetSocketAddress.address?.hostAddress.orEmpty()
                    lastPhase = "connect($connAddr)"
                }

                override fun secureConnectStart(call: Call) {
                    tlsStart = System.currentTimeMillis()
                    lastPhase = "tls($connAddr)"
                }

                override fun secureConnectEnd(call: Call, handshake: okhttp3.Handshake?) {
                    tlsMs = System.currentTimeMillis() - tlsStart
                    lastPhase = "tlsDone"
                }

                override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
                    connMs = System.currentTimeMillis() - connStart
                    lastPhase = "connected($protocol)"
                }

                override fun connectionAcquired(call: Call, connection: okhttp3.Connection) {
                    if (connAddr.isEmpty()) {
                        connAddr = connection.route().socketAddress.address?.hostAddress.orEmpty()
                    }
                }

                override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) {
                    val elapsed = System.currentTimeMillis() - t0
                    val addr = inetSocketAddress.address?.hostAddress
                    deprioritizeIp(addr)
                    Log.w(TAG, "HTTP connectFailed @${elapsed}ms addr=$addr err=${ioe::class.java.simpleName}: ${ioe.message}")
                }

                override fun requestBodyEnd(call: Call, byteCount: Long) {
                    reqDoneMs = System.currentTimeMillis() - t0
                    lastPhase = "awaitHeaders(${byteCount}B)"
                }

                override fun responseHeadersStart(call: Call) {
                    hdrStart = System.currentTimeMillis()
                    lastPhase = "readingHeaders"
                }

                override fun responseHeadersEnd(call: Call, response: Response) {
                    hdrMs = System.currentTimeMillis() - t0
                    lastPhase = "headers(${response.code})"
                }

                override fun callFailed(call: Call, ioe: IOException) {
                    val total = System.currentTimeMillis() - t0
                    if (ioe is SocketTimeoutException || ioe is InterruptedIOException) {
                        deprioritizeIp(connAddr)
                    }
                    Log.w(
                        TAG,
                        "HTTP callFailed @${total}ms phase=$lastPhase reused=$reused dns=${dnsMs}ms[$dnsIps] " +
                            "conn=${connMs}ms[$connAddr] tls=${tlsMs}ms reqDone=${reqDoneMs}ms hdr=${hdrMs}ms " +
                            "err=${ioe::class.java.simpleName}: ${ioe.message}"
                    )
                }

                override fun callEnd(call: Call) {
                    val total = System.currentTimeMillis() - t0
                    if (total >= 2500L) {
                        Log.i(
                            TAG,
                            "HTTP slowCall @${total}ms reused=$reused dns=${dnsMs}ms[$dnsIps] " +
                                "conn=${connMs}ms[$connAddr] tls=${tlsMs}ms reqDone=${reqDoneMs}ms hdr=${hdrMs}ms"
                        )
                    }
                }
            }
        }

        /**
         * Modern TLS (1.3 + 1.2) + cleartext (LAN mesh peers) spec preserving HTTP/2 ALPN and 1-RTT TLS 1.3.
         */
        internal val fastMobileConnectionSpecs: List<ConnectionSpec> = listOf(
            ConnectionSpec.MODERN_TLS,
            ConnectionSpec.CLEARTEXT
        )

        private val sharedDefaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(preferIpv4Dns)
                .connectionSpecs(fastMobileConnectionSpecs)
                .eventListenerFactory(createDiagnosticEventListenerFactory())
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(8, 90, TimeUnit.SECONDS))
                .pingInterval(HTTP2_PING_INTERVAL_SEC, TimeUnit.SECONDS)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(DEFAULT_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                .callTimeout(DEFAULT_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        /**
         * Dedicated Vision upload client over HTTP/2 with its own short-lived pool so large
         * multimodal image POSTs never compete with or poison the primary text/LLM HTTP/2 pool.
         */
        private val visionFreshHttpClient: OkHttpClient by lazy {
            sharedDefaultHttpClient.newBuilder()
                .connectionPool(ConnectionPool(2, 15, TimeUnit.SECONDS))
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .build()
        }

        /**
         * Returns the process-wide shared HTTP/2 OkHttpClient singleton so all Gemini REST,
         * Vision, Drawing, Verifier, and TTS requests reuse the same warm TLS 1.3 socket pool.
         */
        fun defaultHttpClient(): OkHttpClient = sharedDefaultHttpClient
    }
}
