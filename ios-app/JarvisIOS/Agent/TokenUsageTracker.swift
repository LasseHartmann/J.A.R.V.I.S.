import Foundation

/// Per-1M-token USD pricing rates matching J.A.R.V.I.S. for Windows and Android.
struct ModelTokenPricing: Equatable, Sendable {
    let inputPerMillionUsd: Double
    let outputPerMillionUsd: Double
    let cachedInputPerMillionUsd: Double
}

/// Normalized token counts extracted from a Gemini or OpenAI-compatible API payload
/// with zero double-counting of thinking/reasoning tokens.
struct ExtractedTokenUsage: Equatable, Sendable {
    let promptTokens: Int64
    let outputTokens: Int64
    let thoughtTokens: Int64
    let cachedTokens: Int64
    let totalTokens: Int64
}

/// Emitted token usage event forwarded synchronously to the active orchestrator sink.
struct TokenUsageEvent: Equatable, Sendable {
    let model: String
    let promptTokens: Int64
    let outputTokens: Int64
    let thoughtTokens: Int64
    let cachedTokens: Int64
    let costUsd: Double
}

/// Per-device aggregated token spend row for a mesh.
struct DeviceTokenUsageRow: Equatable, Identifiable, Sendable {
    var id: String { deviceId }
    let deviceId: String
    let deviceName: String
    let platform: String
    let promptTokens: Int64
    let outputTokens: Int64
    let thoughtTokens: Int64
    let cachedTokens: Int64
    let requestCount: Int64
    let costUsd: Double
    let updatedAtMs: Int64

    var totalTokens: Int64 {
        promptTokens + outputTokens + thoughtTokens
    }

    var platformDisplayName: String {
        switch platform.lowercased() {
        case "windows": return "Windows"
        case "android": return "Android"
        case "ipados": return "iPadOS"
        case "ios": return "iOS"
        default: return platform.isEmpty ? "Unknown" : platform.capitalized
        }
    }
}

/// Per-model aggregated token spend row across all devices in a mesh.
struct ModelTokenUsageRow: Equatable, Identifiable, Sendable {
    var id: String { model }
    let model: String
    let promptTokens: Int64
    let outputTokens: Int64
    let thoughtTokens: Int64
    let cachedTokens: Int64
    let requestCount: Int64
    let costUsd: Double

    var totalTokens: Int64 {
        promptTokens + outputTokens + thoughtTokens
    }
}

/// Aggregated per-mesh token usage & spend summary rendered in About J.A.R.V.I.S.
struct MeshTokenUsageSummary: Equatable, Sendable {
    let meshId: String
    let promptTokens: Int64
    let outputTokens: Int64
    let thoughtTokens: Int64
    let cachedTokens: Int64
    let requestCount: Int64
    let costUsd: Double
    let resetEpochMs: Int64
    let devices: [DeviceTokenUsageRow]
    let models: [ModelTokenUsageRow]

    var totalTokens: Int64 {
        promptTokens + outputTokens + thoughtTokens
    }

    static let empty = MeshTokenUsageSummary(
        meshId: "standalone",
        promptTokens: 0,
        outputTokens: 0,
        thoughtTokens: 0,
        cachedTokens: 0,
        requestCount: 0,
        costUsd: 0.0,
        resetEpochMs: 0,
        devices: [],
        models: []
    )
}

/// Cross-platform token pricing table, usageMetadata extractor, currency formatter,
/// and synchronous thread-safe global telemetry sink.
enum TokenUsageTracker {
    private static let sinkLock = NSLock()
    private static var activeSink: (@Sendable (TokenUsageEvent) -> Void)? = nil

    /// Resolves per-1M-token USD pricing with exact parity across Windows, Android, and iOS/iPadOS.
    static func pricingFor(model: String, baseUrl: String? = nil) -> ModelTokenPricing {
        if isLocalEndpoint(baseUrl: baseUrl) {
            return ModelTokenPricing(inputPerMillionUsd: 0.0, outputPerMillionUsd: 0.0, cachedInputPerMillionUsd: 0.0)
        }

        let trimmed = model.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let bare = trimmed.hasPrefix("models/") ? String(trimmed.dropFirst(7)) : trimmed
        if bare.hasPrefix("ollama/") {
            return ModelTokenPricing(inputPerMillionUsd: 0.0, outputPerMillionUsd: 0.0, cachedInputPerMillionUsd: 0.0)
        }

        // Specific modality/tier checks first so e.g. flash-lite-tts matches tts, not flash-lite,
        // and native-audio matches live audio, not generic flash.
        if bare.contains("tts") {
            return ModelTokenPricing(inputPerMillionUsd: 0.50, outputPerMillionUsd: 10.00, cachedInputPerMillionUsd: 0.05)
        }
        if bare.contains("image-preview") || bare.contains("flash-image") || bare.contains("image-generation") {
            return ModelTokenPricing(inputPerMillionUsd: 0.50, outputPerMillionUsd: 30.00, cachedInputPerMillionUsd: 0.05)
        }
        if bare.contains("gemini-4-live") {
            return ModelTokenPricing(inputPerMillionUsd: 1.50, outputPerMillionUsd: 7.50, cachedInputPerMillionUsd: 0.15)
        }
        if bare.contains("3.8-live") || bare.contains("native-audio") {
            return ModelTokenPricing(inputPerMillionUsd: 0.75, outputPerMillionUsd: 3.75, cachedInputPerMillionUsd: 0.075)
        }
        if bare.contains("carbon") {
            return ModelTokenPricing(inputPerMillionUsd: 4.00, outputPerMillionUsd: 20.00, cachedInputPerMillionUsd: 0.40)
        }
        if bare.contains("neon") {
            return ModelTokenPricing(inputPerMillionUsd: 3.00, outputPerMillionUsd: 15.00, cachedInputPerMillionUsd: 0.30)
        }
        if bare.contains("hydrogen") {
            return ModelTokenPricing(inputPerMillionUsd: 1.50, outputPerMillionUsd: 7.50, cachedInputPerMillionUsd: 0.15)
        }
        if bare.contains("flash-lite") {
            return ModelTokenPricing(inputPerMillionUsd: 0.30, outputPerMillionUsd: 2.50, cachedInputPerMillionUsd: 0.03)
        }
        if bare.contains("flash") {
            return ModelTokenPricing(inputPerMillionUsd: 0.75, outputPerMillionUsd: 3.75, cachedInputPerMillionUsd: 0.075)
        }
        if bare.contains("-pro") {
            return ModelTokenPricing(inputPerMillionUsd: 2.00, outputPerMillionUsd: 12.00, cachedInputPerMillionUsd: 0.20)
        }
        if bare.contains("gpt-4o-mini") {
            return ModelTokenPricing(inputPerMillionUsd: 0.15, outputPerMillionUsd: 0.60, cachedInputPerMillionUsd: 0.075)
        }
        if bare.contains("gpt-4o") {
            return ModelTokenPricing(inputPerMillionUsd: 2.50, outputPerMillionUsd: 10.00, cachedInputPerMillionUsd: 1.25)
        }
        return ModelTokenPricing(inputPerMillionUsd: 1.00, outputPerMillionUsd: 5.00, cachedInputPerMillionUsd: 0.10)
    }

    static func isLocalEndpoint(baseUrl: String?) -> Bool {
        guard let raw = baseUrl?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return false
        }
        let lower = raw.lowercased()
        if let host = URL(string: lower)?.host?.lowercased() {
            if host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "0.0.0.0" {
                return true
            }
        }
        return lower.contains("://localhost") || lower.contains("://127.0.0.1") || lower.contains("://[::1]")
    }

    /// Extracts Gemini `usageMetadata` without double-counting thinking tokens.
    static func extractGeminiUsage(from root: [String: Any]) -> ExtractedTokenUsage? {
        let meta: [String: Any]
        if let m = root["usageMetadata"] as? [String: Any] {
            meta = m
        } else if let m = root["usage_metadata"] as? [String: Any] {
            meta = m
        } else {
            return nil
        }

        let prompt = max(Int64(0), int64Value(in: meta, keys: ["promptTokenCount", "prompt_token_count"]))
        let rawCached = max(Int64(0), int64Value(in: meta, keys: ["cachedContentTokenCount", "cached_content_token_count"]))
        let cached = min(prompt, rawCached)
        let rawOutput = max(
            Int64(0),
            int64Value(in: meta, keys: ["candidatesTokenCount", "responseTokenCount", "candidates_token_count", "response_token_count"])
        )
        let thoughts = max(Int64(0), int64Value(in: meta, keys: ["thoughtsTokenCount", "thoughts_token_count"]))
        let reportedTotal = max(Int64(0), int64Value(in: meta, keys: ["totalTokenCount", "total_token_count"]))

        var output = rawOutput
        if reportedTotal > 0 {
            if thoughts > 0 && rawOutput >= thoughts {
                let sumSeparate = prompt + rawOutput + thoughts
                let sumCombined = prompt + rawOutput
                let diffSeparate = abs(sumSeparate - reportedTotal)
                let diffCombined = abs(sumCombined - reportedTotal)
                if sumSeparate != reportedTotal && diffCombined < diffSeparate {
                    output = max(Int64(0), rawOutput - thoughts)
                }
            } else if rawOutput == 0 && thoughts == 0 && reportedTotal > prompt {
                output = reportedTotal - prompt
            }
        }

        let computedSum = prompt + output + thoughts
        let effectiveTotal = computedSum > 0 ? computedSum : reportedTotal
        guard effectiveTotal > 0 || cached > 0 else {
            return nil
        }

        return ExtractedTokenUsage(
            promptTokens: prompt,
            outputTokens: output,
            thoughtTokens: thoughts,
            cachedTokens: cached,
            totalTokens: effectiveTotal
        )
    }

    /// Extracts OpenAI / Ollama `usage` object without double-counting reasoning tokens.
    static func extractOpenAiUsage(from root: [String: Any]) -> ExtractedTokenUsage? {
        guard let usage = root["usage"] as? [String: Any] else {
            return nil
        }

        let prompt = max(Int64(0), int64Value(in: usage, keys: ["prompt_tokens", "input_tokens"]))
        let completion = max(Int64(0), int64Value(in: usage, keys: ["completion_tokens", "output_tokens"]))
        let reportedTotal = max(Int64(0), int64Value(in: usage, keys: ["total_tokens"]))

        var cached: Int64 = 0
        if let promptDetails = usage["prompt_tokens_details"] as? [String: Any] {
            cached = min(prompt, max(Int64(0), int64Value(in: promptDetails, keys: ["cached_tokens"])))
        } else if let inputDetails = usage["input_tokens_details"] as? [String: Any] {
            cached = min(prompt, max(Int64(0), int64Value(in: inputDetails, keys: ["cached_tokens"])))
        }

        var thoughts: Int64 = 0
        if let compDetails = usage["completion_tokens_details"] as? [String: Any] {
            thoughts = max(Int64(0), int64Value(in: compDetails, keys: ["reasoning_tokens"]))
        } else if let outDetails = usage["output_tokens_details"] as? [String: Any] {
            thoughts = max(Int64(0), int64Value(in: outDetails, keys: ["reasoning_tokens"]))
        }

        // OpenAI completion_tokens includes reasoning_tokens; subtract so we never double-count.
        let output: Int64
        if thoughts > 0 && completion >= thoughts {
            output = completion - thoughts
        } else if completion == 0 && thoughts == 0 && reportedTotal > prompt {
            output = reportedTotal - prompt
        } else {
            output = completion
        }

        let computedSum = prompt + output + thoughts
        let effectiveTotal = computedSum > 0 ? computedSum : reportedTotal
        guard effectiveTotal > 0 || cached > 0 else {
            return nil
        }

        return ExtractedTokenUsage(
            promptTokens: prompt,
            outputTokens: output,
            thoughtTokens: thoughts,
            cachedTokens: cached,
            totalTokens: effectiveTotal
        )
    }

    /// Computes estimated USD spend using uncached input, cached input, and non-double-counted output + thinking tokens.
    static func calculateCostUsd(
        model: String,
        promptTokens: Int64,
        outputTokens: Int64,
        thoughtTokens: Int64 = 0,
        cachedTokens: Int64 = 0,
        baseUrl: String? = nil
    ) -> Double {
        let pricing = pricingFor(model: model, baseUrl: baseUrl)
        let safePrompt = max(Int64(0), promptTokens)
        let safeCached = min(safePrompt, max(Int64(0), cachedTokens))
        let uncachedPrompt = safePrompt - safeCached
        let billableOutput = max(Int64(0), outputTokens) + max(Int64(0), thoughtTokens)

        let promptUsd = (Double(uncachedPrompt) * pricing.inputPerMillionUsd) / 1_000_000.0
        let cachedUsd = (Double(safeCached) * pricing.cachedInputPerMillionUsd) / 1_000_000.0
        let outputUsd = (Double(billableOutput) * pricing.outputPerMillionUsd) / 1_000_000.0
        return max(0.0, promptUsd + cachedUsd + outputUsd)
    }

    private static let posixLocale = Locale(identifier: "en_US_POSIX")

    /// Formats USD spend in the chosen currency (`EUR €` default, `USD $`, `GBP £`)
    /// with 4 decimals `< 0.01`, 3 decimals `< 1.00`, and 2 decimals `>= 1.00`.
    static func formatCost(usd: Double, currency: CostCurrency) -> String {
        let converted = max(0.0, usd) * currency.usdRate
        let formatted: String
        if converted < 0.01 {
            formatted = String(format: "%.4f", locale: posixLocale, converted)
        } else if converted < 1.00 {
            formatted = String(format: "%.3f", locale: posixLocale, converted)
        } else {
            formatted = String(format: "%.2f", locale: posixLocale, converted)
        }
        return "\(currency.symbol)\(formatted)"
    }

    /// Compact human-readable token formatter (`842`, `12.4K`, `1.25M`).
    static func formatTokenCount(_ count: Int64) -> String {
        let safe = max(Int64(0), count)
        if safe >= 1_000_000 {
            return String(format: "%.2fM", locale: posixLocale, Double(safe) / 1_000_000.0)
        }
        if safe >= 1_000 {
            return String(format: "%.1fK", locale: posixLocale, Double(safe) / 1_000.0)
        }
        return "\(safe)"
    }

    /// Registers the active synchronous telemetry sink (thread-safe, never called under async locks).
    static func registerSink(_ handler: (@Sendable (TokenUsageEvent) -> Void)?) {
        sinkLock.lock()
        activeSink = handler
        sinkLock.unlock()
    }

    /// Emits a token usage event to the registered sink synchronously (safe to invoke from async contexts).
    static func emit(
        model: String,
        promptTokens: Int64,
        outputTokens: Int64,
        thoughtTokens: Int64 = 0,
        cachedTokens: Int64 = 0,
        baseUrl: String? = nil
    ) {
        let safePrompt = max(Int64(0), promptTokens)
        let safeOutput = max(Int64(0), outputTokens)
        let safeThought = max(Int64(0), thoughtTokens)
        let safeCached = min(safePrompt, max(Int64(0), cachedTokens))
        guard safePrompt > 0 || safeOutput > 0 || safeThought > 0 || safeCached > 0 else {
            return
        }

        let trimmedModel = model.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanModel = trimmedModel.hasPrefix("models/") ? String(trimmedModel.dropFirst(7)) : trimmedModel
        let resolvedModel = cleanModel.isEmpty ? "unknown" : cleanModel
        let cost = calculateCostUsd(
            model: resolvedModel,
            promptTokens: safePrompt,
            outputTokens: safeOutput,
            thoughtTokens: safeThought,
            cachedTokens: safeCached,
            baseUrl: baseUrl
        )
        let event = TokenUsageEvent(
            model: resolvedModel,
            promptTokens: safePrompt,
            outputTokens: safeOutput,
            thoughtTokens: safeThought,
            cachedTokens: safeCached,
            costUsd: cost
        )

        sinkLock.lock()
        let currentSink = activeSink
        sinkLock.unlock()
        currentSink?(event)
    }

    static func emit(model: String, usage: ExtractedTokenUsage, baseUrl: String? = nil) {
        emit(
            model: model,
            promptTokens: usage.promptTokens,
            outputTokens: usage.outputTokens,
            thoughtTokens: usage.thoughtTokens,
            cachedTokens: usage.cachedTokens,
            baseUrl: baseUrl
        )
    }

    // MARK: - Sequential Safe Any? Unwrapping

    private static func int64Value(in dict: [String: Any], keys: [String]) -> Int64 {
        for key in keys {
            if let raw = dict[key] {
                if let v = raw as? Int64 { return v }
                if let v = raw as? Int { return Int64(v) }
                if let n = raw as? NSNumber { return n.int64Value }
                if let s = raw as? String, let v = Int64(s.trimmingCharacters(in: .whitespacesAndNewlines)) {
                    return v
                }
            }
        }
        return 0
    }
}
