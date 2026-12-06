package com.jarvis.assistant.agent

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

data class TokenRatesPerMillion(
    val inputUsd: Double,
    val outputUsd: Double,
    val cachedInputUsd: Double
)

data class ExtractedTokenUsage(
    val promptTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val thoughtTokens: Long = 0L
) {
    val totalTokens: Long get() = promptTokens + outputTokens + thoughtTokens
    val hasAny: Boolean get() = promptTokens > 0L || outputTokens > 0L || thoughtTokens > 0L || cachedTokens > 0L
}

data class TokenUsageEvent(
    val model: String,
    val promptTokens: Long,
    val outputTokens: Long,
    val thoughtTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val costUsd: Double,
    val baseUrl: String = ""
)

data class ModelTokenUsage(
    val model: String,
    val promptTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val thoughtTokens: Long = 0L,
    val requestCount: Long = 0L,
    val costUsd: Double = 0.0
) {
    val totalTokens: Long get() = promptTokens + outputTokens + thoughtTokens

    fun toJson(): JSONObject = JSONObject()
        .put("prompt_tokens", promptTokens)
        .put("cached_tokens", cachedTokens)
        .put("output_tokens", outputTokens)
        .put("thought_tokens", thoughtTokens)
        .put("request_count", requestCount)
        .put("cost_usd", costUsd)

    companion object {
        fun fromJson(model: String, obj: JSONObject): ModelTokenUsage = ModelTokenUsage(
            model = model,
            promptTokens = obj.optLong("prompt_tokens", 0L).coerceAtLeast(0L),
            cachedTokens = obj.optLong("cached_tokens", 0L).coerceAtLeast(0L),
            outputTokens = obj.optLong("output_tokens", 0L).coerceAtLeast(0L),
            thoughtTokens = obj.optLong("thought_tokens", 0L).coerceAtLeast(0L),
            requestCount = obj.optLong("request_count", obj.optLong("requests", 0L)).coerceAtLeast(0L),
            costUsd = obj.optDouble("cost_usd", obj.optDouble("total_cost_usd", 0.0))
                .takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        )
    }
}

data class DeviceTokenUsageRow(
    val meshId: String,
    val deviceId: String,
    val deviceName: String,
    val platform: String = "android",
    val promptTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val thoughtTokens: Long = 0L,
    val requestCount: Long = 0L,
    val totalCostUsd: Double = 0.0,
    val byModelJson: String = "{}",
    val resetEpochMs: Long = 0L,
    val updatedAtMs: Long = 0L
) {
    val totalTokens: Long get() = promptTokens + outputTokens + thoughtTokens

    fun toWireJson(): JSONObject = JSONObject()
        .put("mesh_id", meshId)
        .put("device_id", deviceId)
        .put("device_name", deviceName)
        .put("platform", platform.trim().lowercase().ifBlank { "android" })
        .put("prompt_tokens", promptTokens)
        .put("cached_tokens", cachedTokens)
        .put("output_tokens", outputTokens)
        .put("thought_tokens", thoughtTokens)
        .put("request_count", requestCount)
        .put("total_cost_usd", totalCostUsd)
        .put("by_model_json", byModelJson.ifBlank { "{}" })
        .put("reset_epoch_ms", resetEpochMs)
        .put("updated_at_ms", updatedAtMs)

    companion object {
        fun fromWireJson(obj: JSONObject, fallbackMeshId: String = ""): DeviceTokenUsageRow? {
            val meshId = obj.optString("mesh_id", "").trim().ifBlank { fallbackMeshId.trim() }
            val deviceId = obj.optString("device_id", "").trim()
            if (meshId.isBlank() || deviceId.isBlank()) return null

            val rawByModel = when (val bm = obj.opt("by_model_json") ?: obj.opt("by_model")) {
                is JSONObject -> bm.toString()
                is String -> bm.trim().ifBlank { "{}" }
                else -> "{}"
            }
            val safeByModelJson = runCatching { JSONObject(rawByModel).toString() }.getOrDefault("{}")
            val safeCost = obj.optDouble("total_cost_usd", 0.0)
                .takeIf { it.isFinite() && it >= 0.0 } ?: 0.0

            return DeviceTokenUsageRow(
                meshId = meshId,
                deviceId = deviceId,
                deviceName = obj.optString("device_name", "").trim().ifBlank { deviceId },
                platform = obj.optString("platform", "android").trim().lowercase().ifBlank { "android" },
                promptTokens = obj.optLong("prompt_tokens", 0L).coerceAtLeast(0L),
                cachedTokens = obj.optLong("cached_tokens", 0L).coerceAtLeast(0L),
                outputTokens = obj.optLong("output_tokens", 0L).coerceAtLeast(0L),
                thoughtTokens = obj.optLong("thought_tokens", 0L).coerceAtLeast(0L),
                requestCount = obj.optLong("request_count", 0L).coerceAtLeast(0L),
                totalCostUsd = safeCost,
                byModelJson = safeByModelJson,
                resetEpochMs = obj.optLong("reset_epoch_ms", 0L).coerceAtLeast(0L),
                updatedAtMs = obj.optLong("updated_at_ms", 0L).coerceAtLeast(0L)
            )
        }
    }
}

data class MeshTokenUsageSummary(
    val meshId: String = "",
    val promptTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val thoughtTokens: Long = 0L,
    val requestCount: Long = 0L,
    val totalCostUsd: Double = 0.0,
    val resetEpochMs: Long = 0L,
    val devices: List<DeviceTokenUsageRow> = emptyList(),
    val models: List<ModelTokenUsage> = emptyList()
) {
    val totalTokens: Long get() = promptTokens + outputTokens + thoughtTokens
}

/**
 * Tracks incremental token deltas from cumulative Gemini Live WebSocket `usageMetadata` frames
 * so each Live turn emits exact non-double-counted token usage once per turn/session end.
 */
class LiveTokenDeltaTracker {
    private var lastCumPrompt: Long = 0L
    private var lastCumCached: Long = 0L
    private var lastCumOutput: Long = 0L
    private var lastCumThought: Long = 0L

    private var pendingPrompt: Long = 0L
    private var pendingCached: Long = 0L
    private var pendingOutput: Long = 0L
    private var pendingThought: Long = 0L

    @Synchronized
    fun observe(usage: ExtractedTokenUsage) {
        val dPrompt = if (usage.promptTokens >= lastCumPrompt) usage.promptTokens - lastCumPrompt else usage.promptTokens
        val dCached = if (usage.cachedTokens >= lastCumCached) usage.cachedTokens - lastCumCached else usage.cachedTokens
        val dOutput = if (usage.outputTokens >= lastCumOutput) usage.outputTokens - lastCumOutput else usage.outputTokens
        val dThought = if (usage.thoughtTokens >= lastCumThought) usage.thoughtTokens - lastCumThought else usage.thoughtTokens

        lastCumPrompt = usage.promptTokens
        lastCumCached = usage.cachedTokens
        lastCumOutput = usage.outputTokens
        lastCumThought = usage.thoughtTokens

        pendingPrompt += dPrompt.coerceAtLeast(0L)
        pendingCached += dCached.coerceAtLeast(0L)
        pendingOutput += dOutput.coerceAtLeast(0L)
        pendingThought += dThought.coerceAtLeast(0L)
    }

    @Synchronized
    fun flushDelta(): ExtractedTokenUsage? {
        if (pendingPrompt <= 0L && pendingCached <= 0L && pendingOutput <= 0L && pendingThought <= 0L) {
            return null
        }
        val out = ExtractedTokenUsage(
            promptTokens = pendingPrompt,
            cachedTokens = pendingCached.coerceIn(0L, pendingPrompt),
            outputTokens = pendingOutput,
            thoughtTokens = pendingThought
        )
        pendingPrompt = 0L
        pendingCached = 0L
        pendingOutput = 0L
        pendingThought = 0L
        return out
    }
}

/**
 * Exact cross-platform (Windows / Android / iOS) token pricing, metadata parsing,
 * currency formatting, and thread-safe global reporting sink.
 */
object TokenUsageTracker {

    private val sinkRef = AtomicReference<((TokenUsageEvent) -> Unit)?>(null)

    fun registerSink(sink: ((TokenUsageEvent) -> Unit)?) {
        sinkRef.set(sink)
    }

    fun normalizeModelName(model: String): String =
        model.trim().removePrefix("models/").ifBlank { "unknown" }

    fun isLocalEndpoint(baseUrl: String?): Boolean {
        val lower = baseUrl?.trim()?.lowercase().orEmpty()
        if (lower.isEmpty()) return false
        return lower.contains("127.0.0.1") ||
            lower.contains("localhost") ||
            lower.contains("0.0.0.0") ||
            lower.contains("[::1]") ||
            lower.contains("://::1")
    }

    /**
     * Exact per-1M-token USD pricing table (input, output, cachedInput) shared with Windows & iOS.
     */
    fun ratesForModel(model: String, baseUrl: String = ""): TokenRatesPerMillion {
        if (isLocalEndpoint(baseUrl)) {
            return TokenRatesPerMillion(0.0, 0.0, 0.0)
        }
        val m = normalizeModelName(model).lowercase()
        return when {
            m.startsWith("local-") || m.startsWith("ollama/") -> TokenRatesPerMillion(0.0, 0.0, 0.0)
            m.contains("carbon") -> TokenRatesPerMillion(4.00, 20.00, 0.40)
            m.contains("neon") -> TokenRatesPerMillion(3.00, 15.00, 0.30)
            m.contains("hydrogen") -> TokenRatesPerMillion(1.50, 7.50, 0.15)
            m.contains("gemini-4-live") -> TokenRatesPerMillion(1.50, 7.50, 0.15)
            m.contains("3.8-live") || m.contains("native-audio") -> TokenRatesPerMillion(0.75, 3.75, 0.075)
            m.contains("tts") -> TokenRatesPerMillion(0.50, 10.00, 0.05)
            m.contains("image-preview") || m.contains("flash-image") || m.contains("image-generation") ->
                TokenRatesPerMillion(0.50, 30.00, 0.05)
            m.contains("flash-lite") -> TokenRatesPerMillion(0.30, 2.50, 0.03)
            m.contains("flash") -> TokenRatesPerMillion(0.75, 3.75, 0.075)
            m.contains("-pro") -> TokenRatesPerMillion(2.00, 12.00, 0.20)
            m.contains("gpt-4o-mini") -> TokenRatesPerMillion(0.15, 0.60, 0.075)
            m.contains("gpt-4o") -> TokenRatesPerMillion(2.50, 10.00, 1.25)
            else -> TokenRatesPerMillion(1.00, 5.00, 0.10)
        }
    }

    fun calculateCostUsd(
        model: String,
        promptTokens: Long,
        outputTokens: Long,
        thoughtTokens: Long = 0L,
        cachedTokens: Long = 0L,
        baseUrl: String = ""
    ): Double {
        val rates = ratesForModel(model, baseUrl)
        if (rates.inputUsd == 0.0 && rates.outputUsd == 0.0 && rates.cachedInputUsd == 0.0) {
            return 0.0
        }
        val safePrompt = promptTokens.coerceAtLeast(0L)
        val safeCached = cachedTokens.coerceIn(0L, safePrompt)
        val uncachedPrompt = (safePrompt - safeCached).coerceAtLeast(0L)
        val safeOutput = outputTokens.coerceAtLeast(0L)
        val safeThought = thoughtTokens.coerceAtLeast(0L)
        val usd = (
            uncachedPrompt.toDouble() * rates.inputUsd +
                safeCached.toDouble() * rates.cachedInputUsd +
                (safeOutput + safeThought).toDouble() * rates.outputUsd
            ) / 1_000_000.0
        return if (usd.isFinite() && usd > 0.0) usd else 0.0
    }

    fun convertFromUsd(costUsd: Double, currency: CostCurrency): Double {
        val safeUsd = if (costUsd.isFinite() && costUsd > 0.0) costUsd else 0.0
        return safeUsd * currency.usdRate
    }

    /**
     * Formats USD spend in [currency] with 4 decimals (< 0.01), 3 decimals (< 1.00),
     * 2 decimals (>= 1.00), prefixed with €/$/£.
     */
    fun formatCost(costUsd: Double, currency: CostCurrency = CostCurrency.EUR): String {
        val converted = convertFromUsd(costUsd, currency)
        return when {
            converted < 0.01 -> String.format(Locale.US, "%s%.4f", currency.symbol, converted)
            converted < 1.00 -> String.format(Locale.US, "%s%.3f", currency.symbol, converted)
            else -> String.format(Locale.US, "%s%.2f", currency.symbol, converted)
        }
    }

    fun formatTokenCount(tokens: Long): String {
        val t = tokens.coerceAtLeast(0L)
        return when {
            t >= 1_000_000L -> String.format(Locale.US, "%.2fM", t / 1_000_000.0)
            t >= 10_000L -> String.format(Locale.US, "%.1fK", t / 1_000.0)
            t >= 1_000L -> String.format(Locale.US, "%.2fK", t / 1_000.0)
            else -> t.toString()
        }
    }

    /**
     * Extracts token counts from a Gemini REST, SSE, TTS, or Live WebSocket JSON object's
     * `usageMetadata`, avoiding double-counting `thoughtsTokenCount` when `totalTokenCount`
     * indicates `candidatesTokenCount` / `responseTokenCount` already includes thinking tokens.
     */
    fun extractGeminiUsage(root: JSONObject): ExtractedTokenUsage? {
        val meta = root.optJSONObject("usageMetadata") ?: return null
        val prompt = meta.optLong("promptTokenCount", 0L).coerceAtLeast(0L)
        val cached = meta.optLong("cachedContentTokenCount", 0L).coerceIn(0L, prompt)
        val rawCand = meta.optLong("candidatesTokenCount", 0L).coerceAtLeast(0L)
        val rawResp = meta.optLong("responseTokenCount", 0L).coerceAtLeast(0L)
        val rawOut = if (rawCand > 0L) rawCand else rawResp
        val thought = meta.optLong("thoughtsTokenCount", 0L).coerceAtLeast(0L)
        val total = meta.optLong("totalTokenCount", 0L).coerceAtLeast(0L)

        val output = when {
            rawOut > 0L && thought > 0L && total > 0L && (prompt + rawOut + thought) > total -> {
                // `candidatesTokenCount` / `responseTokenCount` already includes `thoughtsTokenCount`
                (rawOut - thought).coerceAtLeast(0L)
            }
            rawOut == 0L && total > 0L -> {
                (total - prompt - thought).coerceAtLeast(0L)
            }
            else -> rawOut
        }

        val extracted = ExtractedTokenUsage(
            promptTokens = prompt,
            cachedTokens = cached,
            outputTokens = output,
            thoughtTokens = thought
        )
        return extracted.takeIf { it.hasAny }
    }

    /**
     * Extracts token counts from an OpenAI-compatible `/chat/completions` JSON response's `usage` block.
     */
    fun extractOpenAiUsage(root: JSONObject): ExtractedTokenUsage? {
        val usage = root.optJSONObject("usage") ?: return null
        val prompt = usage.optLong("prompt_tokens", 0L).coerceAtLeast(0L)
        val cached = usage.optJSONObject("prompt_tokens_details")
            ?.optLong("cached_tokens", 0L)?.coerceIn(0L, prompt) ?: 0L
        val completion = usage.optLong("completion_tokens", 0L).coerceAtLeast(0L)
        val reasoning = usage.optJSONObject("completion_tokens_details")
            ?.optLong("reasoning_tokens", 0L)?.coerceAtLeast(0L) ?: 0L
        val output = (completion - reasoning).coerceAtLeast(0L)
        val extracted = ExtractedTokenUsage(
            promptTokens = prompt,
            cachedTokens = cached,
            outputTokens = output,
            thoughtTokens = reasoning
        )
        return extracted.takeIf { it.hasAny }
    }

    fun emit(
        model: String,
        promptTokens: Long,
        outputTokens: Long,
        thoughtTokens: Long = 0L,
        cachedTokens: Long = 0L,
        baseUrl: String = ""
    ) {
        val safePrompt = promptTokens.coerceAtLeast(0L)
        val safeCached = cachedTokens.coerceIn(0L, safePrompt)
        val safeOutput = outputTokens.coerceAtLeast(0L)
        val safeThought = thoughtTokens.coerceAtLeast(0L)
        if (safePrompt == 0L && safeOutput == 0L && safeThought == 0L && safeCached == 0L) return

        val cleanModel = normalizeModelName(model)
        val costUsd = calculateCostUsd(
            model = cleanModel,
            promptTokens = safePrompt,
            outputTokens = safeOutput,
            thoughtTokens = safeThought,
            cachedTokens = safeCached,
            baseUrl = baseUrl
        )
        val event = TokenUsageEvent(
            model = cleanModel,
            promptTokens = safePrompt,
            outputTokens = safeOutput,
            thoughtTokens = safeThought,
            cachedTokens = safeCached,
            costUsd = costUsd,
            baseUrl = baseUrl
        )
        runCatching { sinkRef.get()?.invoke(event) }
    }

    fun emitFromGeminiJson(model: String, root: JSONObject, baseUrl: String = "") {
        val usage = extractGeminiUsage(root) ?: return
        emit(
            model = model,
            promptTokens = usage.promptTokens,
            outputTokens = usage.outputTokens,
            thoughtTokens = usage.thoughtTokens,
            cachedTokens = usage.cachedTokens,
            baseUrl = baseUrl
        )
    }

    fun emitFromGeminiResponse(model: String, bodyStr: String, baseUrl: String = "") {
        val root = runCatching { JSONObject(bodyStr) }.getOrNull() ?: return
        emitFromGeminiJson(model, root, baseUrl)
    }

    fun emitFromOpenAiResponse(model: String, bodyStr: String, baseUrl: String = "") {
        val root = runCatching { JSONObject(bodyStr) }.getOrNull() ?: return
        val usage = extractOpenAiUsage(root) ?: return
        emit(
            model = model,
            promptTokens = usage.promptTokens,
            outputTokens = usage.outputTokens,
            thoughtTokens = usage.thoughtTokens,
            cachedTokens = usage.cachedTokens,
            baseUrl = baseUrl
        )
    }
}

/**
 * Pure-Kotlin per-mesh CRDT token ledger engine shared by `JarvisRepository` and JVM unit tests.
 *
 * Guarantees:
 * - Complete isolation by `mesh_id`
 * - Zero double-counting on repeated idempotent sync snapshots (per-device cumulative rows)
 * - Deterministic mesh-wide `reset_epoch_ms` dominance across all devices (stale pre-reset rows cannot resurrect spend)
 */
object MeshTokenUsageCrdt {

    data class MergeResult(
        val changedRows: List<DeviceTokenUsageRow>,
        val mergedByKey: Map<Pair<String, String>, DeviceTokenUsageRow>
    )

    fun parseByModelJson(raw: String?): Map<String, ModelTokenUsage> {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty() || clean == "{}") return emptyMap()
        return runCatching {
            val obj = JSONObject(clean)
            val out = LinkedHashMap<String, ModelTokenUsage>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val model = keys.next().trim()
                if (model.isBlank()) continue
                val entry = obj.optJSONObject(model) ?: continue
                out[model] = ModelTokenUsage.fromJson(model, entry)
            }
            out
        }.getOrDefault(emptyMap())
    }

    fun serializeByModel(models: Map<String, ModelTokenUsage>): String {
        if (models.isEmpty()) return "{}"
        val root = JSONObject()
        for ((k, v) in models) {
            root.put(k, v.toJson())
        }
        return root.toString()
    }

    fun recordLocalUsage(
        existingForMesh: List<DeviceTokenUsageRow>,
        meshId: String,
        deviceId: String,
        deviceName: String,
        platform: String = "android",
        model: String,
        promptTokens: Long,
        outputTokens: Long,
        thoughtTokens: Long = 0L,
        cachedTokens: Long = 0L,
        costUsd: Double,
        nowMs: Long = System.currentTimeMillis()
    ): DeviceTokenUsageRow {
        val cleanMesh = meshId.trim()
        val cleanDev = deviceId.trim()
        val cleanName = deviceName.trim().ifBlank { cleanDev }
        val cleanPlatform = platform.trim().lowercase().ifBlank { "android" }
        val cleanModel = TokenUsageTracker.normalizeModelName(model)

        val meshMaxReset = existingForMesh
            .filter { it.meshId == cleanMesh }
            .maxOfOrNull { it.resetEpochMs } ?: 0L
        val current = existingForMesh.firstOrNull { it.meshId == cleanMesh && it.deviceId == cleanDev }

        val base = if (current != null && current.resetEpochMs >= meshMaxReset) {
            current
        } else {
            DeviceTokenUsageRow(
                meshId = cleanMesh,
                deviceId = cleanDev,
                deviceName = cleanName,
                platform = cleanPlatform,
                resetEpochMs = meshMaxReset,
                updatedAtMs = meshMaxReset
            )
        }

        val safePrompt = promptTokens.coerceAtLeast(0L)
        val safeCached = cachedTokens.coerceIn(0L, safePrompt)
        val safeOutput = outputTokens.coerceAtLeast(0L)
        val safeThought = thoughtTokens.coerceAtLeast(0L)
        val safeCost = if (costUsd.isFinite() && costUsd > 0.0) costUsd else 0.0

        val byModel = parseByModelJson(base.byModelJson).toMutableMap()
        val prevModel = byModel[cleanModel] ?: ModelTokenUsage(model = cleanModel)
        byModel[cleanModel] = prevModel.copy(
            promptTokens = prevModel.promptTokens + safePrompt,
            cachedTokens = prevModel.cachedTokens + safeCached,
            outputTokens = prevModel.outputTokens + safeOutput,
            thoughtTokens = prevModel.thoughtTokens + safeThought,
            requestCount = prevModel.requestCount + 1L,
            costUsd = prevModel.costUsd + safeCost
        )

        val nextUpdated = maxOf(nowMs, base.updatedAtMs + 1L)
        return base.copy(
            deviceName = cleanName,
            platform = cleanPlatform,
            promptTokens = base.promptTokens + safePrompt,
            cachedTokens = base.cachedTokens + safeCached,
            outputTokens = base.outputTokens + safeOutput,
            thoughtTokens = base.thoughtTokens + safeThought,
            requestCount = base.requestCount + 1L,
            totalCostUsd = base.totalCostUsd + safeCost,
            byModelJson = serializeByModel(byModel),
            resetEpochMs = maxOf(base.resetEpochMs, meshMaxReset),
            updatedAtMs = nextUpdated
        )
    }

    /**
     * Resets every tracked row in [meshId] to a strictly newer `reset_epoch_ms` and guarantees
     * a zeroed self row exists so the reset epoch propagates cleanly across the mesh.
     */
    fun resetMesh(
        existingForMesh: List<DeviceTokenUsageRow>,
        meshId: String,
        selfDeviceId: String,
        selfDeviceName: String,
        platform: String = "android",
        nowMs: Long = System.currentTimeMillis()
    ): List<DeviceTokenUsageRow> {
        val cleanMesh = meshId.trim()
        val cleanSelfId = selfDeviceId.trim()
        if (cleanMesh.isBlank()) return emptyList()

        val inMesh = existingForMesh.filter { it.meshId == cleanMesh }
        val maxExistingEpoch = inMesh.maxOfOrNull { maxOf(it.resetEpochMs, it.updatedAtMs) } ?: 0L
        val resetEpoch = maxOf(nowMs, maxExistingEpoch + 1L)

        val updated = LinkedHashMap<String, DeviceTokenUsageRow>()
        for (row in inMesh) {
            updated[row.deviceId] = row.copy(
                promptTokens = 0L,
                cachedTokens = 0L,
                outputTokens = 0L,
                thoughtTokens = 0L,
                requestCount = 0L,
                totalCostUsd = 0.0,
                byModelJson = "{}",
                resetEpochMs = resetEpoch,
                updatedAtMs = resetEpoch
            )
        }
        if (cleanSelfId.isNotBlank()) {
            val prevSelf = updated[cleanSelfId]
            updated[cleanSelfId] = DeviceTokenUsageRow(
                meshId = cleanMesh,
                deviceId = cleanSelfId,
                deviceName = selfDeviceName.trim().ifBlank { prevSelf?.deviceName ?: cleanSelfId },
                platform = platform.trim().lowercase().ifBlank { prevSelf?.platform ?: "android" },
                promptTokens = 0L,
                cachedTokens = 0L,
                outputTokens = 0L,
                thoughtTokens = 0L,
                requestCount = 0L,
                totalCostUsd = 0.0,
                byModelJson = "{}",
                resetEpochMs = resetEpoch,
                updatedAtMs = resetEpoch
            )
        }
        return updated.values.toList()
    }

    fun exportToJsonArray(rows: List<DeviceTokenUsageRow>): JSONArray {
        val arr = JSONArray()
        rows.forEach { arr.put(it.toWireJson()) }
        return arr
    }

    fun parseFromJsonArray(arr: JSONArray?, fallbackMeshId: String = ""): List<DeviceTokenUsageRow> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                DeviceTokenUsageRow.fromWireJson(obj, fallbackMeshId)?.let { add(it) }
            }
        }
    }

    /**
     * Merges incoming remote [remoteRows] into [localRows] per `mesh_id`:
     * 1. Computes `meshMaxReset` per `mesh_id` across local and remote rows.
     * 2. Any local row (including self) with `resetEpochMs < meshMaxReset` is zeroed & advanced to `meshMaxReset`.
     * 3. Any remote row with `resetEpochMs < meshMaxReset` is ignored (stale pre-reset data).
     * 4. Within `meshMaxReset`, peer rows adopt strictly newer/higher cumulative snapshots idempotently (no double-counting);
     *    self row protects local monotonic counters against stale echoes.
     */
    fun mergeRows(
        localRows: List<DeviceTokenUsageRow>,
        remoteRows: List<DeviceTokenUsageRow>,
        selfDeviceId: String = ""
    ): MergeResult {
        val result = LinkedHashMap<Pair<String, String>, DeviceTokenUsageRow>()
        localRows.forEach { result[it.meshId to it.deviceId] = it }
        val changed = LinkedHashMap<Pair<String, String>, DeviceTokenUsageRow>()

        val touchedMeshes = remoteRows.map { it.meshId }.toSet()
        for (meshId in touchedMeshes) {
            val localInMesh = result.values.filter { it.meshId == meshId }
            val remoteInMesh = remoteRows.filter { it.meshId == meshId }
            val meshMaxReset = maxOf(
                localInMesh.maxOfOrNull { it.resetEpochMs } ?: 0L,
                remoteInMesh.maxOfOrNull { it.resetEpochMs } ?: 0L
            )

            // Step 1: Advance & zero any local rows from an older reset epoch
            if (meshMaxReset > 0L) {
                for (local in localInMesh) {
                    if (local.resetEpochMs < meshMaxReset) {
                        val zeroed = local.copy(
                            promptTokens = 0L,
                            cachedTokens = 0L,
                            outputTokens = 0L,
                            thoughtTokens = 0L,
                            requestCount = 0L,
                            totalCostUsd = 0.0,
                            byModelJson = "{}",
                            resetEpochMs = meshMaxReset,
                            updatedAtMs = maxOf(local.updatedAtMs, meshMaxReset)
                        )
                        val key = meshId to local.deviceId
                        result[key] = zeroed
                        changed[key] = zeroed
                    }
                }
            }

            // Step 2: Merge remote rows at the active epoch
            for (remote in remoteInMesh) {
                if (remote.resetEpochMs < meshMaxReset) continue
                val key = meshId to remote.deviceId
                val existing = result[key]
                val isSelf = selfDeviceId.isNotBlank() && remote.deviceId == selfDeviceId

                val shouldAdopt = when {
                    existing == null -> true
                    remote.resetEpochMs > existing.resetEpochMs -> true
                    remote.resetEpochMs < existing.resetEpochMs -> false
                    isSelf -> {
                        // Self is authoritative within its epoch; only adopt if remote is strictly ahead (e.g. restore)
                        remote.requestCount > existing.requestCount ||
                            remote.totalTokens > existing.totalTokens
                    }
                    else -> {
                        if (remote.requestCount < existing.requestCount && remote.totalTokens <= existing.totalTokens) {
                            false
                        } else {
                            remote.updatedAtMs > existing.updatedAtMs ||
                                remote.requestCount > existing.requestCount ||
                                remote.totalTokens > existing.totalTokens
                        }
                    }
                }

                if (shouldAdopt && remote != existing) {
                    val normalized = remote.copy(resetEpochMs = meshMaxReset)
                    result[key] = normalized
                    changed[key] = normalized
                }
            }
        }

        return MergeResult(
            changedRows = changed.values.toList(),
            mergedByKey = result
        )
    }

    fun summarizeMesh(meshId: String, rowsForMesh: List<DeviceTokenUsageRow>): MeshTokenUsageSummary {
        val cleanMesh = meshId.trim()
        val scoped = rowsForMesh.filter { it.meshId == cleanMesh }
        if (scoped.isEmpty()) {
            return MeshTokenUsageSummary(meshId = cleanMesh)
        }
        val maxReset = scoped.maxOfOrNull { it.resetEpochMs } ?: 0L
        val activeRows = scoped.filter { it.resetEpochMs >= maxReset }

        var prompt = 0L
        var cached = 0L
        var output = 0L
        var thought = 0L
        var requests = 0L
        var costUsd = 0.0
        val modelTotals = LinkedHashMap<String, ModelTokenUsage>()

        for (row in activeRows) {
            prompt += row.promptTokens
            cached += row.cachedTokens
            output += row.outputTokens
            thought += row.thoughtTokens
            requests += row.requestCount
            costUsd += row.totalCostUsd

            for ((modelName, mu) in parseByModelJson(row.byModelJson)) {
                val acc = modelTotals[modelName] ?: ModelTokenUsage(model = modelName)
                modelTotals[modelName] = acc.copy(
                    promptTokens = acc.promptTokens + mu.promptTokens,
                    cachedTokens = acc.cachedTokens + mu.cachedTokens,
                    outputTokens = acc.outputTokens + mu.outputTokens,
                    thoughtTokens = acc.thoughtTokens + mu.thoughtTokens,
                    requestCount = acc.requestCount + mu.requestCount,
                    costUsd = acc.costUsd + mu.costUsd
                )
            }
        }

        val sortedDevices = activeRows.sortedWith(
            compareByDescending<DeviceTokenUsageRow> { it.totalCostUsd }
                .thenByDescending { it.totalTokens }
                .thenBy { it.deviceName.lowercase() }
        )
        val sortedModels = modelTotals.values
            .filter { it.totalTokens > 0L || it.requestCount > 0L || it.costUsd > 0.0 }
            .sortedWith(
                compareByDescending<ModelTokenUsage> { it.costUsd }
                    .thenByDescending { it.totalTokens }
                    .thenBy { it.model.lowercase() }
            )

        return MeshTokenUsageSummary(
            meshId = cleanMesh,
            promptTokens = prompt,
            cachedTokens = cached,
            outputTokens = output,
            thoughtTokens = thought,
            requestCount = requests,
            totalCostUsd = costUsd,
            resetEpochMs = maxReset,
            devices = sortedDevices,
            models = sortedModels
        )
    }
}
