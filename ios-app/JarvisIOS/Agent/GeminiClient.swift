import Foundation

struct ToolParamSpec: Sendable {
    let name: String
    let type: String
    let description: String
    let required: Bool
    let enumValues: [String]?

    init(_ name: String, _ type: String, _ description: String, required: Bool = false, enumValues: [String]? = nil) {
        self.name = name
        self.type = type
        self.description = description
        self.required = required
        self.enumValues = enumValues
    }
}

struct ToolSpec: Sendable {
    let name: String
    let description: String
    let riskLevel: RiskLevel
    let params: [ToolParamSpec]

    /// Compacts verbose multi-sentence tool and parameter descriptions while preserving every
    /// tool name, risk level, parameter type, required flag, and enum value verbatim.
    func compacted(maxToolDesc: Int = 180, maxParamDesc: Int = 90) -> ToolSpec {
        ToolSpec(
            name: name,
            description: Self.trimSchemaText(description, maxChars: maxToolDesc),
            riskLevel: riskLevel,
            params: params.map { p in
                ToolParamSpec(
                    p.name,
                    p.type,
                    Self.trimSchemaText(p.description, maxChars: maxParamDesc),
                    required: p.required,
                    enumValues: p.enumValues
                )
            }
        )
    }

    private static func trimSchemaText(_ text: String, maxChars: Int) -> String {
        let collapsed = text
            .components(separatedBy: .whitespacesAndNewlines)
            .filter { !$0.isEmpty }
            .joined(separator: " ")
        guard collapsed.count > maxChars else { return collapsed }
        if let dotRange = collapsed.range(of: ". ") {
            let prefixLen = collapsed.distance(from: collapsed.startIndex, to: dotRange.lowerBound)
            if prefixLen >= 20 && prefixLen < maxChars - 1 {
                return String(collapsed[...dotRange.lowerBound])
            }
        }
        let hardIdx = collapsed.index(collapsed.startIndex, offsetBy: max(1, maxChars - 1))
        var cut = String(collapsed[..<hardIdx])
        if let lastSpace = cut.lastIndex(of: " "),
           cut.distance(from: cut.startIndex, to: lastSpace) > maxChars / 2 {
            cut = String(cut[..<lastSpace])
        }
        return cut.trimmingCharacters(in: CharacterSet(charactersIn: " ,;:-")) + "…"
    }

    func toGeminiDeclaration() -> [String: Any] {
        var props: [String: Any] = [:]
        var req: [String] = []
        for p in params {
            var schema: [String: Any] = [
                "type": p.type.uppercased(),
                "description": p.description
            ]
            if let enums = p.enumValues {
                schema["enum"] = enums
            }
            props[p.name] = schema
            if p.required { req.append(p.name) }
        }
        return [
            "name": name,
            "description": description,
            "parameters": [
                "type": "OBJECT",
                "properties": props,
                "required": req
            ]
        ]
    }

    func toOpenAiTool() -> [String: Any] {
        var props: [String: Any] = [:]
        var req: [String] = []
        for p in params {
            var schema: [String: Any] = [
                "type": p.type.lowercased(),
                "description": p.description
            ]
            if let enums = p.enumValues {
                schema["enum"] = enums
            }
            props[p.name] = schema
            if p.required { req.append(p.name) }
        }
        return [
            "type": "function",
            "function": [
                "name": name,
                "description": description,
                "parameters": [
                    "type": "object",
                    "properties": props,
                    "required": req
                ]
            ]
        ]
    }
}

struct ToolCallItem: Sendable {
    let id: String
    let name: String
    let argumentsJson: String

    func decodedArguments() -> [String: Any] {
        guard let data = argumentsJson.data(using: .utf8),
              let dict = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return [:]
        }
        return dict
    }
}

struct LlmTurnMessage: @unchecked Sendable {
    enum Role: String { case user, assistant, tool }
    var role: Role
    var content: String
    var audioWav: Data? = nil
    var imageJpeg: Data? = nil
    var toolName: String? = nil
    var toolCallId: String? = nil
    var toolCalls: [ToolCallItem] = []
    var rawGeminiParts: [[String: Any]]? = nil
}

struct LlmTurnResponse: @unchecked Sendable {
    var text: String
    var toolCalls: [ToolCallItem]
    var rawGeminiParts: [[String: Any]]?
}

/// Unified Gemini 4 (SSE streaming, direct audio, Vision, Google Search Grounding, Function Calling)
/// and OpenAI / Local Ollama compatible client.
final class GeminiClient: @unchecked Sendable {
    /// Shared HTTP/2 connection-pooled session reused across turns to avoid repeated TLS handshakes.
    static let sharedSession: URLSession = {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 90
        cfg.timeoutIntervalForResource = 150
        cfg.httpMaximumConnectionsPerHost = 6
        return URLSession(configuration: cfg)
    }()

    /// Priority cascade for Gemini native multimodal image editing (`op: "ai_paint"`).
    static let imageEditModels: [String] = [
        "gemini-3.1-flash-image-preview",
        "gemini-2.5-flash-image",
        "gemini-2.0-flash-preview-image-generation"
    ]

    private static let imageModelLock = NSLock()
    private static var cachedImageEditModel: String? = nil

    static func orderedImageEditModels() -> [String] {
        imageModelLock.lock()
        let cached = cachedImageEditModel
        imageModelLock.unlock()
        if let cached, imageEditModels.contains(cached) {
            return [cached] + imageEditModels.filter { $0 != cached }
        }
        return imageEditModels
    }

    private static func cacheWorkingImageEditModel(_ modelName: String) {
        imageModelLock.lock()
        cachedImageEditModel = modelName
        imageModelLock.unlock()
    }

    private let provider: AiProvider
    private let apiKey: String
    private let model: String
    private let thinkingLevel: ThinkingLevel
    private let openAiBaseUrl: String
    private let session: URLSession

    init(
        provider: AiProvider = .gemini,
        apiKey: String,
        model: String = GeminiModel.hydrogen.rawValue,
        thinkingLevel: ThinkingLevel = .minimal,
        openAiBaseUrl: String = "https://api.openai.com/v1",
        session: URLSession = GeminiClient.sharedSession
    ) {
        self.provider = provider
        self.apiKey = apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedModel = model.trimmingCharacters(in: .whitespacesAndNewlines)
        self.model = trimmedModel.hasPrefix("models/") ? String(trimmedModel.dropFirst(7)) : trimmedModel
        self.thinkingLevel = thinkingLevel
        self.openAiBaseUrl = openAiBaseUrl.trimmingCharacters(in: .whitespacesAndNewlines).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        self.session = session
    }

    func completeStreaming(
        systemPrompt: String,
        messages: [LlmTurnMessage],
        tools: [ToolSpec],
        onTextDelta: @escaping @Sendable (String) -> Void
    ) async throws -> LlmTurnResponse {
        if provider == .openAiCompatible {
            return try await completeOpenAi(systemPrompt: systemPrompt, messages: messages, tools: tools, onTextDelta: onTextDelta)
        }
        return try await completeGeminiStreaming(systemPrompt: systemPrompt, messages: messages, tools: tools, onTextDelta: onTextDelta)
    }

    /// Builds the Gemini REST/SSE request JSON dictionary (exposed internally for unit tests).
    func buildGeminiRequestPayload(
        systemPrompt: String,
        messages: [LlmTurnMessage],
        tools: [ToolSpec]
    ) -> [String: Any] {
        let contents = buildGeminiContents(messages)
        var payload: [String: Any] = [
            "systemInstruction": ["parts": [["text": systemPrompt]]],
            "contents": contents,
            "generationConfig": buildGenerationConfig(temperature: 0.35, maxOutputTokens: 2048)
        ]
        if !tools.isEmpty {
            payload["tools"] = [["functionDeclarations": tools.map { $0.toGeminiDeclaration() }]]
        }
        return payload
    }

    /// Only Flash-Lite models accept `thinkingLevel = "MINIMAL"`; Gemini 4 models (Hydrogen, Argon, Neon, Carbon)
    /// require `LOW`, `MEDIUM`, or `HIGH` and return HTTP 400 on `MINIMAL`.
    static func supportsMinimalThinking(model: String) -> Bool {
        model.trimmingCharacters(in: .whitespacesAndNewlines).lowercased().contains("flash-lite")
    }

    static func effectiveThinkingLevel(model: String, requested: ThinkingLevel) -> ThinkingLevel {
        if requested == .minimal && !supportsMinimalThinking(model: model) {
            return .low
        }
        return requested
    }

    /// Ensures thinking models (`gemini-4-hydrogen`/`neon`/`carbon`) always receive enough `maxOutputTokens`
    /// headroom for both internal reasoning tokens and the visible answer/tool-call payload.
    static func effectiveMaxOutputTokens(model: String, thinkingLevel: ThinkingLevel, requested: Int) -> Int {
        let effLevel = effectiveThinkingLevel(model: model, requested: thinkingLevel)
        let lower = model.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if effLevel == .medium || lower.contains("neon") || lower.contains("carbon") {
            return max(requested, (lower.contains("carbon") && requested >= 8192) ? 12288 : 8192)
        }
        if effLevel == .low || lower.contains("hydrogen") {
            return max(requested, 4096)
        }
        return max(requested, 2048)
    }

    private func buildGenerationConfig(
        temperature: Double,
        maxOutputTokens: Int,
        thinkingLevelOverride: ThinkingLevel? = nil,
        responseMimeType: String? = nil,
        enforceThinkingFloor: Bool = true,
        modelOverride: String? = nil
    ) -> [String: Any] {
        let lower = (modelOverride ?? model).lowercased()
        let resolvedLevel = Self.effectiveThinkingLevel(model: lower, requested: thinkingLevelOverride ?? thinkingLevel)
        let effectiveTokens: Int
        if enforceThinkingFloor {
            effectiveTokens = Self.effectiveMaxOutputTokens(
                model: lower,
                thinkingLevel: resolvedLevel,
                requested: maxOutputTokens
            )
        } else if resolvedLevel != .minimal {
            effectiveTokens = max(maxOutputTokens, 512)
        } else {
            effectiveTokens = max(maxOutputTokens, 256)
        }
        var genConfig: [String: Any] = [
            "temperature": temperature,
            "maxOutputTokens": effectiveTokens
        ]
        if let mime = responseMimeType, !mime.isEmpty {
            genConfig["responseMimeType"] = mime
        }
        if lower.hasPrefix("gemini-4") || lower.hasPrefix("gemini-3") {
            genConfig["thinkingConfig"] = ["thinkingLevel": resolvedLevel.rawValue]
        }
        return genConfig
    }

    private func completeGeminiStreaming(
        systemPrompt: String,
        messages: [LlmTurnMessage],
        tools: [ToolSpec],
        onTextDelta: @escaping @Sendable (String) -> Void
    ) async throws -> LlmTurnResponse {
        guard !apiKey.isEmpty else {
            throw NSError(domain: "JarvisLLM", code: 401, userInfo: [NSLocalizedDescriptionKey: "Gemini API key is not configured."])
        }
        guard let url = URL(
            string: "https://generativelanguage.googleapis.com/v1beta/models/\(model):streamGenerateContent?alt=sse&key=\(apiKey)"
        ) else {
            throw NSError(domain: "JarvisLLM", code: 400, userInfo: [NSLocalizedDescriptionKey: "Invalid Gemini endpoint URL."])
        }

        var payload = buildGeminiRequestPayload(systemPrompt: systemPrompt, messages: messages, tools: tools)

        for attempt in 0..<2 {
            var req = URLRequest(url: url)
            req.httpMethod = "POST"
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.setValue("text/event-stream", forHTTPHeaderField: "Accept")
            req.httpBody = try JSONSerialization.data(withJSONObject: payload)

            let (bytes, response) = try await session.bytes(for: req)
            if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
                var errBody = ""
                for try await line in bytes.lines { errBody += line }
                let lowerErr = errBody.lowercased()
                if attempt == 0,
                   http.statusCode == 400,
                   lowerErr.contains("thinking"),
                   lowerErr.contains("not supported"),
                   var genCfg = payload["generationConfig"] as? [String: Any],
                   let tCfg = genCfg["thinkingConfig"] as? [String: Any] {
                    let curLevel = (tCfg["thinkingLevel"] as? String)?.uppercased() ?? ""
                    if curLevel != ThinkingLevel.low.rawValue {
                        genCfg["thinkingConfig"] = ["thinkingLevel": ThinkingLevel.low.rawValue]
                    } else {
                        genCfg.removeValue(forKey: "thinkingConfig")
                    }
                    payload["generationConfig"] = genCfg
                    continue
                }
                throw NSError(domain: "JarvisLLM", code: http.statusCode, userInfo: [
                    NSLocalizedDescriptionKey: "Gemini HTTP \(http.statusCode): \(String(errBody.prefix(240)))"
                ])
            }

            var fullText = ""
            var calls: [ToolCallItem] = []
            var rawParts: [[String: Any]] = []
            var blockReason = ""
            var finishReason = ""
            var lastUsage: ExtractedTokenUsage? = nil

            for try await line in bytes.lines {
                guard line.hasPrefix("data:") else { continue }
                let jsonStr = String(line.dropFirst(5)).trimmingCharacters(in: .whitespaces)
                if jsonStr.isEmpty || jsonStr == "[DONE]" { continue }
                guard let data = jsonStr.data(using: .utf8),
                      let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                    continue
                }
                if let usage = TokenUsageTracker.extractGeminiUsage(from: root) {
                    lastUsage = usage
                }
                guard let candidates = root["candidates"] as? [[String: Any]],
                      let first = candidates.first else {
                    if let pf = root["promptFeedback"] as? [String: Any],
                       let br = pf["blockReason"] as? String, !br.isEmpty {
                        blockReason = br
                    }
                    continue
                }
                if let fr = first["finishReason"] as? String, !fr.isEmpty {
                    finishReason = fr
                }
                guard let content = first["content"] as? [String: Any],
                      let parts = content["parts"] as? [[String: Any]] else {
                    continue
                }

                var chunkDelta = ""
                for part in parts {
                    rawParts.append(part)
                    if let isThought = part["thought"] as? Bool, isThought { continue }
                    if let t = part["text"] as? String, !t.isEmpty {
                        fullText += t
                        chunkDelta += t
                    }
                    if let fc = part["functionCall"] as? [String: Any],
                       let name = fc["name"] as? String {
                        let argsObj = (fc["args"] as? [String: Any]) ?? [:]
                        let argsData = (try? JSONSerialization.data(withJSONObject: argsObj)) ?? Data("{}".utf8)
                        let argsJson = String(data: argsData, encoding: .utf8) ?? "{}"
                        let callId = "call_\(UUID().uuidString.prefix(8))"
                        calls.append(ToolCallItem(id: callId, name: name, argumentsJson: argsJson))
                    }
                }

                if !chunkDelta.isEmpty && calls.isEmpty {
                    onTextDelta(chunkDelta)
                }
            }

            if let usage = lastUsage {
                TokenUsageTracker.emit(model: model, usage: usage)
            }

            let trimmedText = fullText.trimmingCharacters(in: .whitespacesAndNewlines)
            if attempt == 0,
               trimmedText.isEmpty,
               calls.isEmpty,
               finishReason == "MAX_TOKENS" {
                var genCfg = (payload["generationConfig"] as? [String: Any]) ?? [:]
                genCfg["maxOutputTokens"] = 12288
                let lower = model.lowercased()
                if lower.hasPrefix("gemini-4") || lower.hasPrefix("gemini-3") {
                    genCfg["thinkingConfig"] = ["thinkingLevel": ThinkingLevel.low.rawValue]
                }
                payload["generationConfig"] = genCfg
                continue
            }
            if trimmedText.isEmpty && calls.isEmpty && !blockReason.isEmpty {
                return LlmTurnResponse(
                    text: "Request blocked by Gemini safety filter (\(blockReason)).",
                    toolCalls: [],
                    rawGeminiParts: rawParts.isEmpty ? nil : rawParts
                )
            }
            return LlmTurnResponse(text: trimmedText, toolCalls: calls, rawGeminiParts: rawParts.isEmpty ? nil : rawParts)
        }

        return LlmTurnResponse(text: "", toolCalls: [], rawGeminiParts: nil)
    }

    private func buildGeminiContents(_ messages: [LlmTurnMessage]) -> [[String: Any]] {
        var out: [[String: Any]] = []
        for m in messages {
            switch m.role {
            case .user:
                var parts: [[String: Any]] = []
                if let wav = m.audioWav {
                    parts.append(["inlineData": ["mimeType": "audio/wav", "data": wav.base64EncodedString()]])
                }
                if let jpg = m.imageJpeg {
                    parts.append(["inlineData": ["mimeType": "image/jpeg", "data": jpg.base64EncodedString()]])
                }
                if !m.content.isEmpty {
                    parts.append(["text": m.content])
                }
                if !parts.isEmpty {
                    out.append(["role": "user", "parts": parts])
                }

            case .assistant:
                if let raw = m.rawGeminiParts, !raw.isEmpty {
                    out.append(["role": "model", "parts": raw])
                } else {
                    var parts: [[String: Any]] = []
                    if !m.content.isEmpty { parts.append(["text": m.content]) }
                    for tc in m.toolCalls {
                        parts.append(["functionCall": ["name": tc.name, "args": tc.decodedArguments()]])
                    }
                    if !parts.isEmpty {
                        out.append(["role": "model", "parts": parts])
                    }
                }

            case .tool:
                let name = m.toolName ?? "tool"
                let part: [String: Any] = [
                    "functionResponse": [
                        "name": name,
                        "response": ["result": m.content]
                    ]
                ]
                if !out.isEmpty,
                   (out[out.count - 1]["role"] as? String) == "user",
                   var prevParts = out[out.count - 1]["parts"] as? [[String: Any]],
                   prevParts.first?["functionResponse"] != nil {
                    prevParts.append(part)
                    out[out.count - 1]["parts"] = prevParts
                } else {
                    out.append([
                        "role": "user",
                        "parts": [part]
                    ])
                }
            }
        }
        return Self.sanitizeGeminiContents(out)
    }

    /// Enforces Gemini's strict multi-turn ordering invariants so truncated histories or aborted tool steps
    /// never trigger HTTP 400 ("Please ensure that function call turn comes immediately after a user turn...").
    static func sanitizeGeminiContents(_ rawContents: [[String: Any]]) -> [[String: Any]] {
        func roleOf(_ entry: [String: Any]) -> String {
            (entry["role"] as? String) ?? ""
        }
        func partsOf(_ entry: [String: Any]) -> [[String: Any]] {
            (entry["parts"] as? [[String: Any]]) ?? []
        }
        func hasFunctionCall(_ entry: [String: Any]) -> Bool {
            partsOf(entry).contains { (part: [String: Any]) -> Bool in
                part["functionCall"] != nil
            }
        }
        func hasFunctionResponse(_ entry: [String: Any]) -> Bool {
            partsOf(entry).contains { (part: [String: Any]) -> Bool in
                part["functionResponse"] != nil
            }
        }
        func isPlainUser(_ entry: [String: Any]) -> Bool {
            roleOf(entry) == "user" && !hasFunctionResponse(entry)
        }

        // 1. Drop leading entries until index 0 is a plain user turn (never model or functionResponse).
        var startIdx = 0
        while startIdx < rawContents.count && !isPlainUser(rawContents[startIdx]) {
            startIdx += 1
        }
        guard startIdx < rawContents.count else { return [] }

        // 2. Enforce strict functionCall / functionResponse adjacency across remaining entries.
        var cleaned: [[String: Any]] = []
        cleaned.reserveCapacity(rawContents.count - startIdx)

        for idx in startIdx..<rawContents.count {
            let entry = rawContents[idx]
            let role = roleOf(entry)

            if role == "user" && hasFunctionResponse(entry) {
                if let prev = cleaned.last, roleOf(prev) == "model", hasFunctionCall(prev) {
                    cleaned.append(entry)
                }
                continue
            }

            if role == "user" {
                if let prev = cleaned.last, roleOf(prev) == "model", hasFunctionCall(prev) {
                    cleaned.removeLast()
                }
                cleaned.append(entry)
                continue
            }

            if role == "model" {
                if let prev = cleaned.last, roleOf(prev) == "model", hasFunctionCall(prev) {
                    cleaned.removeLast()
                }
                if hasFunctionCall(entry) {
                    guard let prev = cleaned.last, roleOf(prev) == "user" else {
                        continue
                    }
                }
                cleaned.append(entry)
                continue
            }

            cleaned.append(entry)
        }

        while let first = cleaned.first, !isPlainUser(first) {
            cleaned.removeFirst()
        }
        return cleaned
    }

    private func completeOpenAi(
        systemPrompt: String,
        messages: [LlmTurnMessage],
        tools: [ToolSpec],
        onTextDelta: @escaping @Sendable (String) -> Void
    ) async throws -> LlmTurnResponse {
        guard let url = URL(string: "\(openAiBaseUrl)/chat/completions") else {
            throw NSError(domain: "JarvisLLM", code: 400, userInfo: [NSLocalizedDescriptionKey: "Invalid OpenAI/Ollama base URL."])
        }
        var apiMsgs: [[String: Any]] = [["role": "system", "content": systemPrompt]]
        for m in messages {
            switch m.role {
            case .user:
                apiMsgs.append(["role": "user", "content": m.content])
            case .assistant:
                var item: [String: Any] = ["role": "assistant", "content": m.content]
                if !m.toolCalls.isEmpty {
                    item["tool_calls"] = m.toolCalls.map { tc in
                        [
                            "id": tc.id,
                            "type": "function",
                            "function": ["name": tc.name, "arguments": tc.argumentsJson]
                        ]
                    }
                }
                apiMsgs.append(item)
            case .tool:
                apiMsgs.append([
                    "role": "tool",
                    "tool_call_id": m.toolCallId ?? "call",
                    "content": m.content
                ])
            }
        }

        var payload: [String: Any] = [
            "model": model,
            "messages": apiMsgs,
            "temperature": 0.35
        ]
        if !tools.isEmpty {
            payload["tools"] = tools.map { $0.toOpenAiTool() }
        }

        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if !apiKey.isEmpty {
            req.setValue("Bearer \(apiKey)", forHTTPHeaderField: "Authorization")
        }
        req.httpBody = try JSONSerialization.data(withJSONObject: payload)

        let (data, response) = try await session.data(for: req)
        if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
            let txt = String(data: data, encoding: .utf8) ?? ""
            throw NSError(domain: "JarvisLLM", code: http.statusCode, userInfo: [
                NSLocalizedDescriptionKey: "OpenAI/Ollama HTTP \(http.statusCode): \(String(txt.prefix(200)))"
            ])
        }
        guard let root = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return LlmTurnResponse(text: "", toolCalls: [], rawGeminiParts: nil)
        }
        if let usage = TokenUsageTracker.extractOpenAiUsage(from: root) {
            TokenUsageTracker.emit(model: model, usage: usage, baseUrl: openAiBaseUrl)
        }
        guard let choices = root["choices"] as? [[String: Any]],
              let msg = choices.first?["message"] as? [String: Any] else {
            return LlmTurnResponse(text: "", toolCalls: [], rawGeminiParts: nil)
        }
        let text = (msg["content"] as? String) ?? ""
        if !text.isEmpty { onTextDelta(text) }

        var calls: [ToolCallItem] = []
        if let tcs = msg["tool_calls"] as? [[String: Any]] {
            for tc in tcs {
                let cid = (tc["id"] as? String) ?? "call_\(UUID().uuidString.prefix(8))"
                if let fn = tc["function"] as? [String: Any], let name = fn["name"] as? String {
                    let argsStr = (fn["arguments"] as? String) ?? "{}"
                    calls.append(ToolCallItem(id: cid, name: name, argumentsJson: argsStr))
                }
            }
        }
        return LlmTurnResponse(text: text, toolCalls: calls, rawGeminiParts: nil)
    }

    // MARK: - Multimodal Vision, Google Search Grounding & Voice Confirmation

    /// Invokes Gemini `:generateContent` with optional JPEG attachment for deep reasoning / specialist tasks
    /// (typically called on `gemini-4-neon` with `thinkingLevel: .medium`).
    func generateDeepResponse(
        prompt: String,
        imageJpeg: Data? = nil,
        systemInstruction: String? = nil,
        maxOutputTokens: Int = 8192,
        responseMimeType: String? = nil
    ) async throws -> String {
        guard !apiKey.isEmpty else {
            throw NSError(domain: "JarvisLLM", code: 401, userInfo: [NSLocalizedDescriptionKey: "Gemini API key is required for Deep Think Specialist."])
        }
        guard let url = URL(
            string: "https://generativelanguage.googleapis.com/v1beta/models/\(model):generateContent?key=\(apiKey)"
        ) else {
            throw NSError(domain: "JarvisLLM", code: 400, userInfo: [NSLocalizedDescriptionKey: "Invalid Gemini endpoint URL."])
        }

        var parts: [[String: Any]] = []
        if let jpg = imageJpeg {
            parts.append(["inlineData": ["mimeType": "image/jpeg", "data": jpg.base64EncodedString()]])
        }
        parts.append(["text": prompt])

        for attempt in 0..<2 {
            let attemptThinking: ThinkingLevel? = (attempt == 0) ? nil : .low
            let attemptMaxTokens: Int = (attempt == 0) ? maxOutputTokens : max(maxOutputTokens, 16384)
            var payload: [String: Any] = [
                "contents": [["role": "user", "parts": parts]],
                "generationConfig": buildGenerationConfig(
                    temperature: 0.3,
                    maxOutputTokens: attemptMaxTokens,
                    thinkingLevelOverride: attemptThinking,
                    responseMimeType: responseMimeType
                )
            ]
            if let sys = systemInstruction, !sys.isEmpty {
                payload["systemInstruction"] = ["parts": [["text": sys]]]
            }

            var req = URLRequest(url: url)
            req.httpMethod = "POST"
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = try JSONSerialization.data(withJSONObject: payload)

            let (data, response) = try await session.data(for: req)
            if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
                let errBody = String(data: data, encoding: .utf8) ?? ""
                throw NSError(domain: "JarvisLLM", code: http.statusCode, userInfo: [
                    NSLocalizedDescriptionKey: "Gemini Specialist HTTP \(http.statusCode): \(String(errBody.prefix(240)))"
                ])
            }
            emitGeminiUsageIfPresent(from: data)
            if let text = Self.extractFirstText(from: data) {
                return text
            }
            if attempt == 0 {
                continue
            }
        }

        throw NSError(domain: "JarvisLLM", code: 500, userInfo: [
            NSLocalizedDescriptionKey: "Gemini Deep Think returned an empty response (token budget exhausted)."
        ])
    }

    func analyzeImage(jpegData: Data, prompt: String, systemInstruction: String? = nil) async throws -> String {
        try await analyzeImages(images: [("", jpegData)], prompt: prompt, systemInstruction: systemInstruction)
    }

    /// Multi-image Gemini Vision analysis (v6.8.3 Dual-Source Vision: e.g. Shared Screen/Photo + Camera in 1 pass).
    func analyzeImages(
        images: [(label: String, jpegData: Data)],
        prompt: String,
        systemInstruction: String? = nil,
        responseMimeType: String? = nil
    ) async throws -> String {
        guard !apiKey.isEmpty else {
            return "Gemini API key is required for Vision analysis."
        }
        guard let url = URL(
            string: "https://generativelanguage.googleapis.com/v1beta/models/\(model):generateContent?key=\(apiKey)"
        ) else { return "Invalid Vision URL." }

        var parts: [[String: Any]] = []
        for (label, jpeg) in images where !jpeg.isEmpty {
            let trimmedLabel = label.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmedLabel.isEmpty {
                parts.append(["text": "Image source: \(trimmedLabel)"])
            }
            parts.append(["inlineData": ["mimeType": "image/jpeg", "data": jpeg.base64EncodedString()]])
        }
        parts.append(["text": prompt])

        var genCfg = buildGenerationConfig(temperature: 0.25, maxOutputTokens: 2048)
        if let mime = responseMimeType, !mime.isEmpty {
            genCfg["responseMimeType"] = mime
        }

        var payload: [String: Any] = [
            "contents": [[
                "role": "user",
                "parts": parts
            ]],
            "generationConfig": genCfg
        ]
        if let sys = systemInstruction {
            payload["systemInstruction"] = ["parts": [["text": sys]]]
        }

        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try JSONSerialization.data(withJSONObject: payload)

        let (data, _) = try await session.data(for: req)
        emitGeminiUsageIfPresent(from: data)
        return Self.extractFirstText(from: data) ?? "I could not interpret the image."
    }

    /// Parses a single Gemini SSE `data:` line into non-thought visible text delta and optional `usageMetadata`.
    static func parseVisionSseLine(_ line: String) -> (delta: String, usage: ExtractedTokenUsage?)? {
        guard line.hasPrefix("data:") else { return nil }
        let jsonStr = String(line.dropFirst(5)).trimmingCharacters(in: .whitespaces)
        if jsonStr.isEmpty || jsonStr == "[DONE]" { return nil }
        guard let data = jsonStr.data(using: .utf8),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return nil
        }
        let usage = TokenUsageTracker.extractGeminiUsage(from: root)
        var chunkDelta = ""
        if let candidates = root["candidates"] as? [[String: Any]],
           let first = candidates.first,
           let content = first["content"] as? [String: Any],
           let parts = content["parts"] as? [[String: Any]] {
            for part in parts {
                if (part["thought"] as? Bool) == true { continue }
                if let t = part["text"] as? String, !t.isEmpty {
                    chunkDelta += t
                }
            }
        }
        return (chunkDelta, usage)
    }

    /// Streams Gemini Vision output via `:streamGenerateContent?alt=sse`, delivering non-thought text chunks
    /// incrementally to `onTextDelta` and emitting `usageMetadata` exactly ONCE at stream completion.
    /// Pass empty `Data()` when no reference image is attached (text-only streaming artist fallback).
    func analyzeImageStream(
        jpegData: Data,
        prompt: String,
        systemInstruction: String = "",
        modelOverride: String? = nil,
        thinkingLevelOverride: ThinkingLevel? = nil,
        maxOutputTokens: Int = 8192,
        responseMimeType: String? = nil,
        onTextDelta: @escaping @Sendable (String) async -> Void
    ) async -> String {
        guard !apiKey.isEmpty else {
            return ""
        }
        let trimmedOverride = (modelOverride ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanedOverride = trimmedOverride.hasPrefix("models/") ? String(trimmedOverride.dropFirst(7)) : trimmedOverride
        let effectiveModel = cleanedOverride.isEmpty ? model : cleanedOverride

        guard let url = URL(
            string: "https://generativelanguage.googleapis.com/v1beta/models/\(effectiveModel):streamGenerateContent?alt=sse&key=\(apiKey)"
        ) else {
            return ""
        }

        var parts: [[String: Any]] = []
        if !jpegData.isEmpty {
            let inlineObj: [String: Any] = [
                "mimeType": "image/jpeg",
                "data": jpegData.base64EncodedString()
            ]
            parts.append(["inlineData": inlineObj])
        }
        parts.append(["text": prompt])

        let userContent: [String: Any] = [
            "role": "user",
            "parts": parts
        ]
        var payload: [String: Any] = [
            "contents": [userContent],
            "generationConfig": buildGenerationConfig(
                temperature: 0.25,
                maxOutputTokens: maxOutputTokens,
                thinkingLevelOverride: thinkingLevelOverride,
                responseMimeType: responseMimeType,
                enforceThinkingFloor: true,
                modelOverride: effectiveModel
            )
        ]
        let cleanSys = systemInstruction.trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanSys.isEmpty {
            let sysPart: [String: Any] = ["text": cleanSys]
            let sysObj: [String: Any] = ["parts": [sysPart]]
            payload["systemInstruction"] = sysObj
        }

        for attempt in 0..<2 {
            guard let bodyData = try? JSONSerialization.data(withJSONObject: payload) else {
                return ""
            }
            var req = URLRequest(url: url)
            req.httpMethod = "POST"
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.setValue("text/event-stream", forHTTPHeaderField: "Accept")
            req.httpBody = bodyData

            do {
                let (bytes, response) = try await session.bytes(for: req)
                if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
                    var errBody = ""
                    for try await line in bytes.lines { errBody += line }
                    let lowerErr = errBody.lowercased()
                    if attempt == 0,
                       http.statusCode == 400,
                       lowerErr.contains("thinking"),
                       lowerErr.contains("not supported"),
                       var genCfg = payload["generationConfig"] as? [String: Any],
                       let tCfg = genCfg["thinkingConfig"] as? [String: Any] {
                        let curLevel = (tCfg["thinkingLevel"] as? String)?.uppercased() ?? ""
                        if curLevel != ThinkingLevel.low.rawValue {
                            genCfg["thinkingConfig"] = ["thinkingLevel": ThinkingLevel.low.rawValue]
                        } else {
                            genCfg.removeValue(forKey: "thinkingConfig")
                        }
                        payload["generationConfig"] = genCfg
                        continue
                    }
                    return ""
                }

                var fullText = ""
                var lastUsage: ExtractedTokenUsage? = nil

                for try await line in bytes.lines {
                    if Task.isCancelled { break }
                    guard let parsed = Self.parseVisionSseLine(line) else { continue }
                    if let usage = parsed.usage {
                        lastUsage = usage
                    }
                    if !parsed.delta.isEmpty {
                        fullText += parsed.delta
                        await onTextDelta(parsed.delta)
                    }
                }

                if let usage = lastUsage {
                    TokenUsageTracker.emit(model: effectiveModel, usage: usage)
                }
                return fullText.trimmingCharacters(in: .whitespacesAndNewlines)
            } catch {
                return ""
            }
        }

        return ""
    }

    func groundedWebSearch(query: String) async throws -> String {
        guard !apiKey.isEmpty else {
            return "Gemini API key is required for live web search."
        }
        guard let url = URL(
            string: "https://generativelanguage.googleapis.com/v1beta/models/\(model):generateContent?key=\(apiKey)"
        ) else { return "Invalid search URL." }

        let payload: [String: Any] = [
            "contents": [["role": "user", "parts": [["text": query]]]],
            "tools": [["google_search": [:]]],
            "generationConfig": buildGenerationConfig(temperature: 0.2, maxOutputTokens: 600)
        ]
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try JSONSerialization.data(withJSONObject: payload)

        let (data, _) = try await session.data(for: req)
        emitGeminiUsageIfPresent(from: data)
        return Self.extractFirstText(from: data) ?? "No live web results found."
    }

    func transcribeAudio(wavData: Data, languageMode: LanguageMode) async -> String {
        guard !apiKey.isEmpty,
              let url = URL(string: "https://generativelanguage.googleapis.com/v1beta/models/\(model):generateContent?key=\(apiKey)") else {
            return ""
        }
        let prompt: String
        switch languageMode {
        case .germanOnly:
            prompt = "Transkribiere exakt, was der Nutzer in diesem Audio sagt. Gib ausschließlich den gesprochenen Text zurück, ohne Zusätze oder Anführungszeichen."
        case .englishOnly:
            prompt = "Transcribe accurately what the user says in this audio. Output ONLY the spoken transcript with no extra commentary or quotes."
        case .bilingualEnDe:
            prompt = "Transcribe accurately what the user says in this audio (English or German). Preserve the exact spoken language. Output ONLY the spoken transcript with no extra commentary or quotes."
        }
        let payload: [String: Any] = [
            "contents": [[
                "role": "user",
                "parts": [
                    ["inlineData": ["mimeType": "audio/wav", "data": wavData.base64EncodedString()]],
                    ["text": prompt]
                ]
            ]],
            "generationConfig": buildGenerationConfig(
                temperature: 0.0,
                maxOutputTokens: 256,
                thinkingLevelOverride: .minimal,
                enforceThinkingFloor: false
            )
        ]
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONSerialization.data(withJSONObject: payload)

        guard let (data, _) = try? await session.data(for: req) else {
            return ""
        }
        emitGeminiUsageIfPresent(from: data)
        guard let raw = Self.extractFirstText(from: data) else {
            return ""
        }
        return raw.trimmingCharacters(in: CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "\"'")))
    }

    func classifyVoiceConfirmation(wavData: Data) async -> String {
        guard !apiKey.isEmpty,
              let url = URL(string: "https://generativelanguage.googleapis.com/v1beta/models/\(model):generateContent?key=\(apiKey)") else {
            return "UNCLEAR"
        }
        let payload: [String: Any] = [
            "contents": [[
                "role": "user",
                "parts": [
                    ["inlineData": ["mimeType": "audio/wav", "data": wavData.base64EncodedString()]],
                    ["text": "The user is answering a yes/no security confirmation in English or German. Reply with ONLY one word: APPROVE, REJECT, or UNCLEAR."]
                ]
            ]],
            "generationConfig": buildGenerationConfig(
                temperature: 0.0,
                maxOutputTokens: 16,
                thinkingLevelOverride: .minimal,
                enforceThinkingFloor: false
            )
        ]
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONSerialization.data(withJSONObject: payload)

        guard let (data, _) = try? await session.data(for: req) else {
            return "UNCLEAR"
        }
        emitGeminiUsageIfPresent(from: data)
        guard let raw = Self.extractFirstText(from: data)?.uppercased() else {
            return "UNCLEAR"
        }
        if raw.contains("APPROVE") { return "APPROVE" }
        if raw.contains("REJECT") { return "REJECT" }
        return "UNCLEAR"
    }

    /// Builds the Gemini native multimodal image-editing request payload (`responseModalities: ["TEXT", "IMAGE"]`).
    static func buildImageEditRequestPayload(
        imageData: Data,
        prompt: String,
        mimeType: String = "image/jpeg"
    ) -> [String: Any] {
        let cleanMime = mimeType.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "image/jpeg" : mimeType
        let inlineObj: [String: Any] = [
            "mimeType": cleanMime,
            "data": imageData.base64EncodedString()
        ]
        let parts: [[String: Any]] = [
            ["inlineData": inlineObj],
            ["text": prompt]
        ]
        let userContent: [String: Any] = [
            "role": "user",
            "parts": parts
        ]
        let genConfig: [String: Any] = [
            "responseModalities": ["TEXT", "IMAGE"]
        ]
        let payload: [String: Any] = [
            "contents": [userContent],
            "generationConfig": genConfig
        ]
        return payload
    }

    /// Parses a Gemini native image-editing response payload into decoded image bytes, optional text, and token usage.
    static func parseImageEditResponse(
        from data: Data
    ) -> (imageData: Data?, text: String, usage: ExtractedTokenUsage?) {
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return (nil, "", nil)
        }
        let usage = TokenUsageTracker.extractGeminiUsage(from: root)
        guard let candidates = root["candidates"] as? [[String: Any]],
              let first = candidates.first,
              let content = first["content"] as? [String: Any],
              let parts = content["parts"] as? [[String: Any]] else {
            return (nil, "", usage)
        }

        var decodedImage: Data? = nil
        var texts: [String] = []
        for part in parts {
            if (part["thought"] as? Bool) == true { continue }
            if let t = part["text"] as? String {
                let clean = t.trimmingCharacters(in: .whitespacesAndNewlines)
                if !clean.isEmpty { texts.append(clean) }
            }
            if decodedImage == nil {
                let inlineDict: [String: Any]?
                if let d1 = part["inlineData"] as? [String: Any] {
                    inlineDict = d1
                } else if let d2 = part["inline_data"] as? [String: Any] {
                    inlineDict = d2
                } else {
                    inlineDict = nil
                }
                if let inline = inlineDict,
                   let b64 = inline["data"] as? String,
                   !b64.isEmpty {
                    let cleanB64 = b64
                        .replacingOccurrences(of: "\n", with: "")
                        .replacingOccurrences(of: "\r", with: "")
                        .trimmingCharacters(in: .whitespacesAndNewlines)
                    if let rawBytes = Data(base64Encoded: cleanB64, options: .ignoreUnknownCharacters),
                       !rawBytes.isEmpty {
                        decodedImage = rawBytes
                    }
                }
            }
        }
        return (decodedImage, texts.joined(separator: "\n"), usage)
    }

    /// Performs Gemini native multimodal image editing (`op: "ai_paint"`) with model fallback cascade,
    /// synchronous lock-safe model caching, and automatic `TokenUsageTracker` spend emission.
    func editImageWithAI(
        imageData: Data,
        prompt: String,
        mimeType: String = "image/jpeg"
    ) async -> (imageData: Data?, text: String, modelUsed: String) {
        guard !apiKey.isEmpty else {
            return (nil, "Gemini API key is required for AI generative paint mode.", "")
        }
        let cleanPrompt = prompt.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanPrompt.isEmpty else {
            return (nil, "Prompt is required for AI generative paint mode.", "")
        }

        let payload = Self.buildImageEditRequestPayload(
            imageData: imageData,
            prompt: cleanPrompt,
            mimeType: mimeType
        )
        guard let bodyData = try? JSONSerialization.data(withJSONObject: payload) else {
            return (nil, "Could not encode AI image edit request payload.", "")
        }

        let candidates = Self.orderedImageEditModels()
        var lastError = "AI image generation model returned no image."

        for candidate in candidates {
            guard let url = URL(
                string: "https://generativelanguage.googleapis.com/v1beta/models/\(candidate):generateContent?key=\(apiKey)"
            ) else { continue }

            var req = URLRequest(url: url)
            req.httpMethod = "POST"
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = bodyData

            do {
                let (data, response) = try await session.data(for: req)
                if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
                    let bodyText = String(data: data, encoding: .utf8) ?? ""
                    lastError = "Gemini image edit HTTP \(http.statusCode) (\(candidate)): \(String(bodyText.prefix(180)))"
                    continue
                }
                let parsed = Self.parseImageEditResponse(from: data)
                if let usage = parsed.usage {
                    TokenUsageTracker.emit(model: candidate, usage: usage)
                }
                if let outImg = parsed.imageData, !outImg.isEmpty {
                    Self.cacheWorkingImageEditModel(candidate)
                    return (outImg, parsed.text, candidate)
                }
                if !parsed.text.isEmpty {
                    lastError = parsed.text
                } else {
                    lastError = "Model \(candidate) did not return an edited image."
                }
            } catch {
                lastError = "Gemini image edit failed (\(candidate)): \(error.localizedDescription)"
            }
        }

        return (nil, lastError, "")
    }

    private func emitGeminiUsageIfPresent(from data: Data) {
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let usage = TokenUsageTracker.extractGeminiUsage(from: root) else {
            return
        }
        TokenUsageTracker.emit(model: model, usage: usage)
    }

    private static func extractFirstText(from data: Data) -> String? {
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let candidates = root["candidates"] as? [[String: Any]],
              let content = candidates.first?["content"] as? [String: Any],
              let parts = content["parts"] as? [[String: Any]] else {
            return nil
        }
        let texts = parts.compactMap { part -> String? in
            if (part["thought"] as? Bool) == true { return nil }
            return part["text"] as? String
        }
        let joined = texts.joined().trimmingCharacters(in: .whitespacesAndNewlines)
        return joined.isEmpty ? nil : joined
    }
}
