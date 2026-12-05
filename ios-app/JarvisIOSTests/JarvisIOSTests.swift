import XCTest
@testable import Jarvis

final class JarvisIOSTests: XCTestCase {

    func testQrPairingUriParsingAndAes256GcmBootstrapRoundtrip() throws {
        let keyBytes = Data((0..<32).map { UInt8($0) })
        let ekB64 = CryptoBootstrap.encodeBase64Url(keyBytes)
        let uri = "jarvis-pair://v1?host=192.168.1.42&port=8765&mdns=MyPC&tok=secret_tok_123&ek=\(ekB64)&id=pc_abc123"

        let parsed = try XCTUnwrap(CryptoBootstrap.parsePairingUri(uri))
        XCTAssertEqual(parsed.host, "192.168.1.42")
        XCTAssertEqual(parsed.port, 8765)
        XCTAssertEqual(parsed.mdnsHost, "MyPC")
        XCTAssertEqual(parsed.token, "secret_tok_123")
        XCTAssertEqual(parsed.baseUrl, "http://192.168.1.42:8765")

        let payload: [String: Any] = [
            "gemini_api_key": "fake-key-xyz",
            "hud_color_theme": "ARC_FROST",
            "device_name": "Apple Tablet"
        ]
        let encrypted = try CryptoBootstrap.encryptBundle(ephemeralKeyUrlSafeB64: ekB64, payload: payload)
        let decrypted = try CryptoBootstrap.decryptBundle(
            ephemeralKeyUrlSafeB64: ekB64,
            ivB64: encrypted.iv,
            ciphertextB64: encrypted.ciphertext
        )
        XCTAssertEqual(decrypted["gemini_api_key"] as? String, "fake-key-xyz")
        XCTAssertEqual(decrypted["hud_color_theme"] as? String, "ARC_FROST")
        XCTAssertEqual(decrypted["device_name"] as? String, "Apple Tablet")
        XCTAssertNil(CryptoBootstrap.parsePairingUri("https://example.com"))
    }

    func testWakeArbitrationMatchesWindowsAndAndroidRules() {
        let lockedTablet = WakeClaim(device: "ipad", peakRms: 0.45, screenUnlocked: false, userActiveLast30s: false, tsMs: 100)
        let unlockedPc = WakeClaim(device: "laptop", peakRms: 0.12, screenUnlocked: true, userActiveLast30s: false, tsMs: 100)
        XCTAssertEqual(WakeArbitrator.resolveWinner(local: lockedTablet, peer: unlockedPc), "laptop")

        let closerTablet = WakeClaim(device: "ipad", peakRms: 0.35, screenUnlocked: true, userActiveLast30s: true, tsMs: 100)
        let fartherPc = WakeClaim(device: "laptop", peakRms: 0.15, screenUnlocked: true, userActiveLast30s: true, tsMs: 100)
        XCTAssertEqual(WakeArbitrator.resolveWinner(local: closerTablet, peer: fartherPc), "ipad")
    }

    func testCrdtStoreLastWriteWinsMergeAndTombstones() {
        let tmpA = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_a_\(UUID().uuidString).json")
        let tmpB = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_b_\(UUID().uuidString).json")
        defer {
            try? FileManager.default.removeItem(at: tmpA)
            try? FileManager.default.removeItem(at: tmpB)
        }

        let storeA = JarvisStore(fileURL: tmpA)
        let storeB = JarvisStore(fileURL: tmpB)
        storeA.upsertMemory(key: "coffee", content: "Espresso", category: "preference", updatedAtMs: 1_000)
        storeB.upsertMemory(key: "coffee", content: "Double Espresso", category: "preference", updatedAtMs: 2_000)
        storeB.upsertProtocol(name: "Deep Work Mode", triggerPhrase: "deep work mode", description: "Quiet focus", commandPrompt: "Focus")

        let merged = storeA.mergeSyncSnapshot(storeB.exportSyncSnapshot())
        XCTAssertGreaterThanOrEqual(merged, 2)
        XCTAssertEqual(storeA.listMemories().first(where: { $0.key == "coffee" })?.content, "Double Espresso")

        // Stale update must NOT overwrite newer record
        _ = storeA.mergeSyncSnapshot(["memories": [["mem_key": "coffee", "content": "Stale", "updated_at_ms": 500, "deleted": 0]]])
        XCTAssertEqual(storeA.listMemories().first(where: { $0.key == "coffee" })?.content, "Double Espresso")
    }

    func testStarkVoiceDspSentenceChunkerLanguageAndCancelMatcher() {
        let dsp = StarkVoiceDSP(sampleRate: 24_000)
        let tone: [Int16] = (0..<1200).map { i in
            Int16(sin(2.0 * Double.pi * 440.0 * Double(i) / 24_000.0) * 16_000.0)
        }
        let processed = dsp.processChunk(tone)
        XCTAssertEqual(processed.count, tone.count)
        XCTAssertGreaterThan(processed.map { abs(Int($0)) }.max() ?? 0, 1000)

        let chunker = SentenceChunker()
        let p1 = chunker.push("Good evening, Sir. All systems are ")
        let p2 = chunker.push("nominal and standing by.")
        let tail = chunker.flush()
        let all = p1 + p2 + (tail.map { [$0] } ?? [])
        XCTAssertEqual(all.count, 2)

        XCTAssertEqual(LanguageDetector.detect(text: "Stelle bitte die Lautstärke leiser."), .german)
        XCTAssertEqual(LanguageDetector.detect(text: "What is the weather tomorrow?"), .english)

        XCTAssertTrue(CancelPhraseMatcher.isQuickCancelPhrase("cancel"))
        XCTAssertTrue(CancelPhraseMatcher.isQuickCancelPhrase("Hey Jarvis, stop!"))
        XCTAssertTrue(CancelPhraseMatcher.isQuickCancelPhrase("Jarvis abbrechen"))
        XCTAssertFalse(CancelPhraseMatcher.isQuickCancelPhrase("cancel my 7am alarm"))
        XCTAssertEqual(CancelPhraseMatcher.parseVoiceConfirmation("yes please"), true)
        XCTAssertEqual(CancelPhraseMatcher.parseVoiceConfirmation("nein abbrechen"), false)
    }

    func testStandaloneVsLinkedPersonaAndFilenameSanitizer() {
        let settings = JarvisSettings()
        let standalone = JarvisPersona.buildSystemPrompt(
            settings: settings,
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: [],
            pcLinked: false
        )
        XCTAssertTrue(standalone.contains("Standalone Apple Device"))
        XCTAssertFalse(standalone.contains("pc_bridge_action"))

        let linked = JarvisPersona.buildSystemPrompt(
            settings: settings,
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: [],
            pcLinked: true
        )
        XCTAssertTrue(linked.contains("pc_bridge_action"))

        XCTAssertEqual(CryptoBootstrap.sanitizeFilename("../../notes 2026.pdf"), "notes_2026.pdf")
        XCTAssertEqual(CryptoBootstrap.sanitizeFilename("   "), "jarvis_beam.bin")
    }

    func testWakePhrasePhoneticMatchingAndTrailingCommand() {
        // Hey Jarvis exact, dotted acronym, and EN/DE Apple ASR phonetic mishearings
        XCTAssertTrue(WakePhrase.heyJarvis.matchesTranscript("Hey Jarvis"))
        XCTAssertTrue(WakePhrase.heyJarvis.matchesTranscript("hey javis"))
        XCTAssertTrue(WakePhrase.heyJarvis.matchesTranscript("hey garvis"))
        XCTAssertTrue(WakePhrase.heyJarvis.matchesTranscript("Jarvis"))
        XCTAssertTrue(WakePhrase.heyJarvis.matchesTranscript("Hey J.A.R.V.I.S."))
        XCTAssertTrue(WakePhrase.heyJarvis.matchesTranscript("hallo jarvis"))
        XCTAssertTrue(WakePhrase.heyJarvis.matchesTranscript("ok jarvis"))
        XCTAssertFalse(WakePhrase.heyJarvis.matchesTranscript("customer service please"))
        XCTAssertFalse(WakePhrase.heyJarvis.matchesTranscript("open youtube and play music"))
        XCTAssertFalse(WakePhrase.heyJarvis.matchesTranscript(""))

        // Standalone Jarvis wake phrase
        XCTAssertTrue(WakePhrase.jarvis.matchesTranscript("Jarvis"))
        XCTAssertTrue(WakePhrase.jarvis.matchesTranscript("javis"))
        XCTAssertTrue(WakePhrase.jarvis.matchesTranscript("garvis"))
        XCTAssertFalse(WakePhrase.jarvis.matchesTranscript("hello world"))

        // Hey Friday & Computer wake phrases
        XCTAssertTrue(WakePhrase.heyFriday.matchesTranscript("Hey Friday"))
        XCTAssertTrue(WakePhrase.heyFriday.matchesTranscript("Hey Freitag"))
        XCTAssertFalse(WakePhrase.heyFriday.matchesTranscript("am Freitag um drei"))
        XCTAssertFalse(WakePhrase.heyFriday.matchesTranscript("good morning"))

        XCTAssertTrue(WakePhrase.computer.matchesTranscript("Computer"))
        XCTAssertTrue(WakePhrase.computer.matchesTranscript("Komputer"))
        XCTAssertFalse(WakePhrase.computer.matchesTranscript("supercomputer"))
        XCTAssertFalse(WakePhrase.computer.matchesTranscript("open safari"))

        // Trailing command extraction & bilingual cancel matcher
        XCTAssertEqual(WakePhrase.heyJarvis.extractTrailingCommand(from: "Hey Jarvis open YouTube"), "open YouTube")
        XCTAssertNil(WakePhrase.heyJarvis.extractTrailingCommand(from: "Hey Jarvis"))
        XCTAssertTrue(VoiceCaptureEngine.matchesCancelTranscript("Hey Jarvis, stop!"))
        XCTAssertTrue(VoiceCaptureEngine.matchesCancelTranscript("bitte abbrechen"))
        XCTAssertFalse(VoiceCaptureEngine.matchesCancelTranscript("cancel my 7am alarm"))
        XCTAssertEqual(
            VoiceCaptureEngine.preferredLocaleIdentifiers(for: .germanOnly, enUsSupportsOnDevice: true, currentLocaleId: "de_DE").first,
            "de-DE"
        )
    }

    func testGeminiClientThinkingConfigLowToolGroupingAndMusicDeepLinks() throws {
        // Flash-Lite supports MINIMAL; Gemini 4 (Hydrogen/Argon/Neon/Carbon) clamps MINIMAL -> LOW to prevent HTTP 400
        let flashLite = GeminiClient(provider: .gemini, apiKey: "test-key", model: GeminiModel.flashLite35.rawValue, thinkingLevel: .minimal)
        let flashLiteCfg = try XCTUnwrap(flashLite.buildGeminiRequestPayload(systemPrompt: "Sys", messages: [], tools: [])["generationConfig"] as? [String: Any])
        XCTAssertEqual((flashLiteCfg["thinkingConfig"] as? [String: Any])?["thinkingLevel"] as? String, "MINIMAL")

        let hydrogenDefault = GeminiClient(provider: .gemini, apiKey: "test-key", model: GeminiModel.hydrogen.rawValue)
        let defaultCfg = try XCTUnwrap(hydrogenDefault.buildGeminiRequestPayload(systemPrompt: "Sys", messages: [], tools: [])["generationConfig"] as? [String: Any])
        XCTAssertEqual((defaultCfg["thinkingConfig"] as? [String: Any])?["thinkingLevel"] as? String, "LOW")

        let hydrogenMinimalClamped = GeminiClient(provider: .gemini, apiKey: "test-key", model: GeminiModel.hydrogen.rawValue, thinkingLevel: .minimal)
        let clampedCfg = try XCTUnwrap(hydrogenMinimalClamped.buildGeminiRequestPayload(systemPrompt: "Sys", messages: [], tools: [])["generationConfig"] as? [String: Any])
        XCTAssertEqual((clampedCfg["thinkingConfig"] as? [String: Any])?["thinkingLevel"] as? String, "LOW")

        let neonMedium = GeminiClient(provider: .gemini, apiKey: "test-key", model: GeminiModel.neon.rawValue, thinkingLevel: .medium)
        let neonCfg = try XCTUnwrap(neonMedium.buildGeminiRequestPayload(systemPrompt: "Sys", messages: [], tools: [])["generationConfig"] as? [String: Any])
        XCTAssertEqual((neonCfg["thinkingConfig"] as? [String: Any])?["thinkingLevel"] as? String, "MEDIUM")

        let hydrogen = GeminiClient(provider: .gemini, apiKey: "test-key", model: GeminiModel.hydrogen.rawValue, thinkingLevel: .low)
        let messages: [LlmTurnMessage] = [
            LlmTurnMessage(role: .user, content: "Check weather and open ren on YouTube"),
            LlmTurnMessage(role: .assistant, content: "", toolCalls: [
                ToolCallItem(id: "c1", name: "get_weather", argumentsJson: "{}"),
                ToolCallItem(id: "c2", name: "play_music", argumentsJson: "{\"query\":\"ren\",\"app\":\"youtube\"}")
            ]),
            LlmTurnMessage(role: .tool, content: "18C sunny", toolName: "get_weather", toolCallId: "c1"),
            LlmTurnMessage(role: .tool, content: "Opened youtube for 'ren'.", toolName: "play_music", toolCallId: "c2")
        ]
        let payload = hydrogen.buildGeminiRequestPayload(systemPrompt: "You are J.A.R.V.I.S.", messages: messages, tools: [])
        let genConfig = try XCTUnwrap(payload["generationConfig"] as? [String: Any])
        let thinking = try XCTUnwrap(genConfig["thinkingConfig"] as? [String: Any])
        XCTAssertEqual(thinking["thinkingLevel"] as? String, "LOW")

        // Consecutive .tool messages must be grouped into a single user turn with multiple functionResponse parts
        let contents = try XCTUnwrap(payload["contents"] as? [[String: Any]])
        XCTAssertEqual(contents.count, 3)
        XCTAssertEqual(contents[2]["role"] as? String, "user")
        let toolParts = try XCTUnwrap(contents[2]["parts"] as? [[String: Any]])
        XCTAssertEqual(toolParts.count, 2)
        XCTAssertEqual((toolParts[0]["functionResponse"] as? [String: Any])?["name"] as? String, "get_weather")
        XCTAssertEqual((toolParts[1]["functionResponse"] as? [String: Any])?["name"] as? String, "play_music")

        // Gemini 3 also uses configurable thinkingLevel; Gemini 2 omits thinkingConfig
        let gen3 = GeminiClient(provider: .gemini, apiKey: "test-key", model: "gemini-3-flash", thinkingLevel: .low)
        let gen3Cfg = try XCTUnwrap(gen3.buildGeminiRequestPayload(systemPrompt: "Sys", messages: [], tools: [])["generationConfig"] as? [String: Any])
        XCTAssertEqual((gen3Cfg["thinkingConfig"] as? [String: Any])?["thinkingLevel"] as? String, "LOW")

        let gen2 = GeminiClient(provider: .gemini, apiKey: "test-key", model: "gemini-2.0-flash")
        let gen2Cfg = try XCTUnwrap(gen2.buildGeminiRequestPayload(systemPrompt: "Sys", messages: [], tools: [])["generationConfig"] as? [String: Any])
        XCTAssertNil(gen2Cfg["thinkingConfig"])

        // Static shared URLSession reuse
        XCTAssertTrue(GeminiClient.sharedSession === GeminiClient.sharedSession)

        // Native YouTube, Apple Music, and Spotify deep links with clean web fallbacks
        let yt = PlayMusicTool.resolveUrls(app: "youtube", query: "ren")
        XCTAssertEqual(yt.native?.absoluteString, "youtube://www.youtube.com/results?search_query=ren")
        XCTAssertEqual(yt.web?.absoluteString, "https://www.youtube.com/results?search_query=ren")

        let am = PlayMusicTool.resolveUrls(app: "apple_music", query: "hi ren")
        XCTAssertEqual(am.native?.absoluteString, "music://music.apple.com/search?term=hi%20ren")
        XCTAssertEqual(am.web?.absoluteString, "https://music.apple.com/search?term=hi%20ren")

        let sp = PlayMusicTool.resolveUrls(app: "spotify", query: "ren & chalk")
        XCTAssertEqual(sp.native?.absoluteString, "spotify:search:ren%20%26%20chalk")
        XCTAssertEqual(sp.web?.absoluteString, "https://open.spotify.com/search/ren%20%26%20chalk")
    }

    func testGeminiTtsPayloadWavStrippingDynamicRateAndModelPriority() throws {
        // Exact model priority ordering matched to Android & Windows
        XCTAssertEqual(GeminiTTSClient.defaultTtsModels, [
            "gemini-3.8-flash-lite-tts",
            "gemini-3.8-flash-tts",
            "gemini-3.1-flash-tts-preview",
            "gemini-2.5-flash-preview-tts"
        ])
        let tts = GeminiTTSClient()
        XCTAssertEqual(tts.orderedModels(), GeminiTTSClient.defaultTtsModels)

        // Gemini 3.8 payload includes speechMetadata.style and unprefixed text
        let p38 = GeminiTTSClient.buildPayload(
            model: "gemini-3.8-flash-lite-tts",
            text: "All systems operational, Sir.",
            voiceName: "Charon",
            language: .english
        )
        let c38 = try XCTUnwrap((p38["contents"] as? [[String: Any]])?.first)
        let part38 = try XCTUnwrap((c38["parts"] as? [[String: Any]])?.first)
        XCTAssertEqual(part38["text"] as? String, "All systems operational, Sir.")
        let speechMeta = try XCTUnwrap(part38["speechMetadata"] as? [String: Any])
        XCTAssertFalse(((speechMeta["style"] as? String) ?? "").isEmpty)

        // Gemini 2.5 fallback uses steered text prefix without speechMetadata
        let p25 = GeminiTTSClient.buildPayload(
            model: "gemini-2.5-flash-preview-tts",
            text: "All systems operational, Sir.",
            voiceName: "Charon",
            language: .english
        )
        let c25 = try XCTUnwrap((p25["contents"] as? [[String: Any]])?.first)
        let part25 = try XCTUnwrap((c25["parts"] as? [[String: Any]])?.first)
        XCTAssertNil(part25["speechMetadata"])
        let txt25 = try XCTUnwrap(part25["text"] as? String)
        XCTAssertTrue(txt25.hasSuffix("All systems operational, Sir."))
        XCTAssertGreaterThan(txt25.count, "All systems operational, Sir.".count)

        // Dynamic sample rate extraction from mimeType
        XCTAssertEqual(GeminiTTSClient.parseSampleRate(from: "audio/L16;codec=pcm;rate=24000"), 24_000)
        XCTAssertEqual(GeminiTTSClient.parseSampleRate(from: "audio/pcm;rate=16000"), 16_000)
        XCTAssertEqual(GeminiTTSClient.parseSampleRate(from: "audio/pcm"), 24_000)

        // RIFF/WAV header stripping + sample rate extraction from bytes 24..27
        let samples: [Int16] = [100, -250, 1200, -3400, 8192, -16384]
        let wavData = StarkSoundEffects.encodePCM16Wav(samples: samples, sampleRate: 16_000)
        let decodedWav = try XCTUnwrap(GeminiTTSClient.decodeWavData(wavData))
        XCTAssertEqual(decodedWav.sampleRate, 16_000)
        XCTAssertEqual(decodedWav.samples, samples)

        let wavJson = "{\"candidates\":[{\"content\":{\"parts\":[{\"inlineData\":{\"mimeType\":\"audio/wav\",\"data\":\"\(wavData.base64EncodedString())\"}}]}}]}"
        let extractedWav = GeminiTTSClient.extractAudioChunks(from: wavJson)
        XCTAssertEqual(extractedWav.chunks.count, 1)
        XCTAssertEqual(extractedWav.chunks[0].sampleRate, 16_000)
        XCTAssertEqual(extractedWav.chunks[0].samples, samples)
        XCTAssertEqual(GeminiTTSClient.extractInlineAudioBytes(from: wavJson).count, samples.count * 2)

        // Dynamic rate= extraction on raw PCM16 chunks + odd carry-byte continuity
        var rawPcm = Data()
        for s in samples {
            var le = s.littleEndian
            Swift.withUnsafeBytes(of: &le) { rawPcm.append(contentsOf: $0) }
        }
        let splitA = rawPcm.prefix(5) // odd byte count (2 samples + 1 carry byte)
        let splitB = rawPcm.dropFirst(5)
        let jsonA = "{\"candidates\":[{\"content\":{\"parts\":[{\"inlineData\":{\"mimeType\":\"audio/L16;rate=22050\",\"data\":\"\(splitA.base64EncodedString())\"}}]}}]}"
        let jsonB = "{\"candidates\":[{\"content\":{\"parts\":[{\"inlineData\":{\"mimeType\":\"audio/L16;rate=22050\",\"data\":\"\(splitB.base64EncodedString())\"}}]}}]}"
        let resA = GeminiTTSClient.extractAudioChunks(from: jsonA, carryByte: nil)
        XCTAssertNotNil(resA.carryByte)
        let resB = GeminiTTSClient.extractAudioChunks(from: jsonB, carryByte: resA.carryByte)
        XCTAssertNil(resB.carryByte)
        XCTAssertEqual(resA.chunks.first?.sampleRate, 22_050)
        XCTAssertEqual((resA.chunks.first?.samples ?? []) + (resB.chunks.first?.samples ?? []), samples)
    }

    func testSentenceChunkerStreamingSplitsAndStarkVoiceDspContinuity() {
        // Incremental streaming splits emit sentences early before flush()
        let chunker = SentenceChunker()
        XCTAssertEqual(chunker.push("Opening "), [])
        XCTAssertEqual(chunker.push("**YouTube** "), [])
        let firstEmit = chunker.push("for Ren now. ")
        XCTAssertEqual(firstEmit, ["Opening YouTube for Ren now."])
        let secondEmit = chunker.push("All systems remain nominal!\nReady")
        XCTAssertEqual(secondEmit, ["All systems remain nominal!"])
        XCTAssertEqual(chunker.flush(), "Ready")
        XCTAssertNil(chunker.flush())

        // Stateful StarkVoiceDSP continuity across chunk boundaries matches whole-buffer processing bit-for-bit
        let fullWave: [Int16] = (0..<2400).map { i in
            let t = Double(i) / 24_000.0
            let sig = sin(2.0 * Double.pi * 440.0 * t) * 14_000.0 + sin(2.0 * Double.pi * 1200.0 * t) * 4_000.0
            return Int16(max(-32768.0, min(32767.0, sig)))
        }
        let wholeDsp = StarkVoiceDSP(sampleRate: 24_000)
        let expected = wholeDsp.processChunk(fullWave)

        let streamDsp = StarkVoiceDSP(sampleRate: 24_000)
        let part1 = streamDsp.processChunk(Array(fullWave[0..<700]))
        let part2 = streamDsp.processChunk(Array(fullWave[700..<1600]))
        let part3 = streamDsp.processChunk(Array(fullWave[1600..<2400]))
        XCTAssertEqual(part1 + part2 + part3, expected)
    }

    // MARK: - Unified N-Device Mesh v5.0.0 Tests

    func testMeshV2AndLegacyV1QrUriParsingAndBuilderRoundtrip() throws {
        let ek = CryptoBootstrap.generateEphemeralKeyBase64Url()
        let v2Uri = CryptoBootstrap.buildMeshPairingUri(
            host: "192.168.10.20",
            vpnHost: "100.64.12.34",
            port: 8765,
            mdnsHost: "Workstation",
            token: "mesh_tok_xyz",
            ephemeralKeyB64: ek,
            meshId: "mesh_aabbccddeeff",
            hostDeviceId: "dev_112233445566",
            hostDisplayName: "Studio Desktop",
            hostDeviceType: .desktop,
            hostPlatform: "windows"
        )
        XCTAssertTrue(v2Uri.hasPrefix("jarvis-mesh://v2?"))

        let parsedV2 = try XCTUnwrap(CryptoBootstrap.parsePairingUri(v2Uri))
        XCTAssertEqual(parsedV2.schemeVersion, "v2")
        XCTAssertEqual(parsedV2.host, "192.168.10.20")
        XCTAssertEqual(parsedV2.vpnHost, "100.64.12.34")
        XCTAssertEqual(parsedV2.port, 8765)
        XCTAssertEqual(parsedV2.mdnsHost, "Workstation")
        XCTAssertEqual(parsedV2.token, "mesh_tok_xyz")
        XCTAssertEqual(parsedV2.ephemeralKeyB64, ek)
        XCTAssertEqual(parsedV2.meshId, "mesh_aabbccddeeff")
        XCTAssertEqual(parsedV2.hostDeviceId, "dev_112233445566")
        XCTAssertEqual(parsedV2.hostDisplayName, "Studio Desktop")
        XCTAssertEqual(parsedV2.hostDeviceType, .desktop)
        XCTAssertEqual(parsedV2.hostPlatform, "windows")
        XCTAssertEqual(parsedV2.candidateBaseUrls, ["http://192.168.10.20:8765", "http://100.64.12.34:8765"])

        // Legacy v1 compatibility
        let legacyUri = "jarvis-pair://v1?host=10.0.0.5&port=8765&mdns=DeskPC&tok=legacy_tok&ek=\(ek)&id=pc_old1"
        let parsedV1 = try XCTUnwrap(CryptoBootstrap.parsePairingUri(legacyUri))
        XCTAssertEqual(parsedV1.schemeVersion, "v1")
        XCTAssertEqual(parsedV1.host, "10.0.0.5")
        XCTAssertEqual(parsedV1.pcId, "pc_old1")
        XCTAssertEqual(parsedV1.hostDeviceType, .desktop)
        XCTAssertEqual(parsedV1.hostPlatform, "windows")

        // Tailscale CGNAT 100.64.0.0/10 detection + Native CoreImage QR generation
        XCTAssertTrue(LocalNetworkAddresses.isTailscaleCgnatIPv4("100.64.0.1"))
        XCTAssertTrue(LocalNetworkAddresses.isTailscaleCgnatIPv4("100.127.255.254"))
        XCTAssertFalse(LocalNetworkAddresses.isTailscaleCgnatIPv4("100.63.0.1"))
        XCTAssertFalse(LocalNetworkAddresses.isTailscaleCgnatIPv4("192.168.1.10"))
        XCTAssertNotNil(MeshQrGenerator.generate(from: v2Uri, scale: 6.0))
    }

    func testEncryptedGlobalConfigAes256GcmRoundtripAndWrongKeyRejection() throws {
        let suite = "com.jarvis.tests.gc.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let keychain = KeychainStore(defaults: defaults, serviceName: "com.jarvis.tests.svc.\(UUID().uuidString)")
        let meshSecret = KeychainStore.randomBase64Url(byteCount: 32)
        keychain.setSecret(.geminiApiKey, value: "test-gemini-secret")
        keychain.setSecret(.homeAssistantToken, value: "test-ha-token")
        keychain.setSecret(.alexaVoiceMonkeyToken, value: "test-alexa-token")

        var settings = JarvisSettings()
        settings.provider = .gemini
        settings.geminiModel = GeminiModel.neon.rawValue
        settings.voiceProfile = .orus
        settings.personaStyle = .conciseTactical
        settings.languageMode = .germanOnly
        settings.userTitle = "Commander"
        settings.hudTheme = .arcFrost
        settings.homeAssistantUrl = "http://homeassistant.local:8123"
        settings.alexaDefaultDevice = "living_room"
        settings.customSystemNotes = "Prefer metric units."

        let encrypted = try CryptoBootstrap.encryptGlobalConfig(
            meshSecret: meshSecret,
            settings: settings,
            keychain: keychain,
            updatedAtMs: 1_764_860_000_000
        )
        XCTAssertEqual(encrypted.updatedAtMs, 1_764_860_000_000)
        XCTAssertFalse(encrypted.iv.isEmpty)
        XCTAssertFalse(encrypted.ciphertext.isEmpty)

        let decrypted = try CryptoBootstrap.decryptGlobalConfig(meshSecret: meshSecret, config: encrypted)
        XCTAssertEqual(decrypted["gemini_api_key"] as? String, "test-gemini-secret")
        XCTAssertEqual(decrypted["gemini_model"] as? String, GeminiModel.neon.rawValue)
        XCTAssertEqual(decrypted["voice_profile"] as? String, VoiceProfile.orus.rawValue)
        XCTAssertEqual(decrypted["persona_style"] as? String, PersonaStyle.conciseTactical.rawValue)
        XCTAssertEqual(decrypted["language_mode"] as? String, LanguageMode.germanOnly.rawValue)
        XCTAssertEqual(decrypted["user_title"] as? String, "Commander")
        XCTAssertEqual(decrypted["hud_color_theme"] as? String, HudTheme.arcFrost.rawValue)
        XCTAssertEqual(decrypted["home_assistant_url"] as? String, "http://homeassistant.local:8123")
        XCTAssertEqual(decrypted["home_assistant_token"] as? String, "test-ha-token")
        XCTAssertEqual(decrypted["alexa_voice_monkey_token"] as? String, "test-alexa-token")
        XCTAssertEqual(decrypted["alexa_default_device"] as? String, "living_room")
        XCTAssertEqual(decrypted["custom_system_notes"] as? String, "Prefer metric units.")

        let wrongSecret = KeychainStore.randomBase64Url(byteCount: 32)
        XCTAssertThrowsError(try CryptoBootstrap.decryptGlobalConfig(meshSecret: wrongSecret, config: encrypted))
    }

    func testCrdtMeshDevicesLwwMergeRemoteSelfEditAndRevocation() throws {
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_mesh_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let store = JarvisStore(fileURL: tmp)
        let selfId = "dev_self11223344"

        let initialSelf = MeshDeviceRecord(
            deviceId: selfId,
            displayName: "Apple Tablet",
            deviceType: .tablet,
            platform: "ipados",
            capabilities: MeshCapabilities.appleDefault,
            perDeviceSettings: MeshDeviceSettings(
                wakeWordEnabled: true,
                ttsEnabled: true,
                showOverlayCaptions: false,
                liveClipboardAutoSync: false
            ),
            online: true,
            updatedAtMs: 1_000
        )
        store.upsertMeshDevice(initialSelf, notify: false)

        // Stale remote edit must NOT overwrite local self record
        let staleSnapshot: [String: Any] = [
            "devices": [[
                "device_id": selfId,
                "display_name": "Stale Tablet",
                "device_type": "phone",
                "platform": "ipados",
                "updated_at_ms": 500,
                "revoked": 0
            ]]
        ]
        let staleOutcome = store.mergeSyncSnapshotDetailed(staleSnapshot, selfDeviceId: selfId)
        XCTAssertEqual(staleOutcome.changedCount, 0)
        XCTAssertNil(staleOutcome.updatedSelfDevice)
        XCTAssertEqual(store.getMeshDevice(selfId)?.displayName, "Apple Tablet")

        // Newer remote edit targeting self + new peer desktop + global_config must merge and report self update
        let newerSnapshot: [String: Any] = [
            "devices": [
                [
                    "device_id": selfId,
                    "display_name": "Living Room Tablet",
                    "device_type": "tablet",
                    "platform": "ipados",
                    "per_device_settings": [
                        "wake_word_enabled": false,
                        "wake_word_model": "JARVIS",
                        "tts_enabled": true,
                        "show_overlay_captions": true,
                        "hotkey_enabled": false,
                        "safety_mode": "BALANCED",
                        "live_clipboard_auto_sync": false,
                        "conversation_continuity_enabled": true
                    ],
                    "updated_at_ms": 2_500,
                    "revoked": 0
                ],
                [
                    "device_id": "dev_desk99887766",
                    "display_name": "Main Desktop",
                    "device_type": "desktop",
                    "platform": "windows",
                    "lan_urls": ["http://192.168.1.50:8765"],
                    "vpn_urls": ["http://100.64.0.50:8765"],
                    "battery_pct": 100,
                    "charging": true,
                    "updated_at_ms": 2_400,
                    "revoked": 0
                ]
            ],
            "global_config": [
                "updated_at_ms": 2_600,
                "iv": "aabbccddeeff0011",
                "ciphertext": "00112233445566778899aabbccddeeff00112233"
            ]
        ]

        let outcome = store.mergeSyncSnapshotDetailed(newerSnapshot, selfDeviceId: selfId)
        XCTAssertEqual(outcome.changedCount, 3)
        XCTAssertEqual(outcome.updatedSelfDevice?.displayName, "Living Room Tablet")
        XCTAssertEqual(outcome.updatedSelfDevice?.perDeviceSettings.wakeWordEnabled, false)
        XCTAssertEqual(outcome.updatedSelfDevice?.perDeviceSettings.wakeWordModel, "JARVIS")
        XCTAssertEqual(outcome.updatedSelfDevice?.perDeviceSettings.showOverlayCaptions, true)
        XCTAssertEqual(outcome.updatedGlobalConfig?.updatedAtMs, 2_600)
        XCTAssertEqual(store.listMeshDevices().count, 2)
        XCTAssertEqual(store.getMeshDevice("dev_desk99887766")?.vpnUrls, ["http://100.64.0.50:8765"])

        // Export includes devices and global_config
        let exported = store.exportSyncSnapshot()
        let exportedDevs = try XCTUnwrap(exported["devices"] as? [[String: Any]])
        XCTAssertEqual(exportedDevs.count, 2)
        XCTAssertNotNil(exported["global_config"] as? [String: Any])

        // Remote revocation targeting self
        let revokeSnap: [String: Any] = [
            "devices": [[
                "device_id": selfId,
                "display_name": "Living Room Tablet",
                "device_type": "tablet",
                "platform": "ipados",
                "updated_at_ms": 3_000,
                "revoked": 1
            ]]
        ]
        let revOutcome = store.mergeSyncSnapshotDetailed(revokeSnap, selfDeviceId: selfId)
        XCTAssertEqual(revOutcome.updatedSelfDevice?.revoked, true)
        XCTAssertEqual(store.listMeshDevices(includeRevoked: false).count, 1)
    }

    func testDeviceTypeEncodingDefaultsAndLegacyDecoding() throws {
        // DeviceType raw wire values
        XCTAssertEqual(DeviceType.desktop.rawValue, "desktop")
        XCTAssertEqual(DeviceType.laptop.rawValue, "laptop")
        XCTAssertEqual(DeviceType.phone.rawValue, "phone")
        XCTAssertEqual(DeviceType.tablet.rawValue, "tablet")
        XCTAssertEqual(DeviceType.tvHub.rawValue, "tv_hub")
        XCTAssertEqual(DeviceType.other.rawValue, "other")

        let encoded = try JSONEncoder().encode(DeviceType.tvHub)
        XCTAssertEqual(String(data: encoded, encoding: .utf8), "\"tv_hub\"")
        XCTAssertEqual(try JSONDecoder().decode(DeviceType.self, from: encoded), .tvHub)

        // Default safety policy
        let defaults = JarvisSettings()
        XCTAssertFalse(defaults.liveClipboardAutoSync)
        XCTAssertFalse(defaults.showOverlayCaptions)
        XCTAssertTrue(defaults.conversationContinuityEnabled)

        let devSettings = MeshDeviceSettings()
        XCTAssertFalse(devSettings.liveClipboardAutoSync)
        XCTAssertFalse(devSettings.showOverlayCaptions)
        XCTAssertFalse(devSettings.hotkeyEnabled)
        XCTAssertTrue(devSettings.conversationContinuityEnabled)

        // Backward-compatible decoding of legacy JarvisSettings JSON missing new v5.0.0 keys
        let legacyJson = Data("{\"provider\":\"GEMINI\",\"userTitle\":\"Captain\"}".utf8)
        let decodedSettings = try JSONDecoder().decode(JarvisSettings.self, from: legacyJson)
        XCTAssertEqual(decodedSettings.userTitle, "Captain")
        XCTAssertFalse(decodedSettings.liveClipboardAutoSync)
        XCTAssertFalse(decodedSettings.showOverlayCaptions)

        // Backward-compatible decoding of legacy JarvisReminder JSON missing dismissedAtMs
        let legacyRemJson = Data("{\"syncUid\":\"rem_1\",\"title\":\"Check\",\"message\":\"Test\",\"triggerAtMs\":100,\"updatedAtMs\":200}".utf8)
        let decodedRem = try JSONDecoder().decode(JarvisReminder.self, from: legacyRemJson)
        XCTAssertEqual(decodedRem.syncUid, "rem_1")
        XCTAssertEqual(decodedRem.dismissedAtMs, 0)
    }

    func testSelfAwarenessAndMeshTopologyInPersonaPrompt() {
        var settings = JarvisSettings()
        settings.deviceId = "dev_ipad00112233"
        settings.deviceName = "Studio Tablet"
        settings.deviceType = .tablet

        let selfRec = MeshDeviceRecord(
            deviceId: settings.deviceId,
            displayName: settings.deviceName,
            deviceType: .tablet,
            platform: "ipados",
            capabilities: MeshCapabilities.appleDefault,
            batteryPct: 88,
            charging: false,
            online: true
        )
        let deskRec = MeshDeviceRecord(
            deviceId: "dev_win44556677",
            displayName: "Main Workstation",
            deviceType: .desktop,
            platform: "windows",
            capabilities: ["screen_vision", "mouse_keyboard_pilot", "clipboard"],
            batteryPct: 100,
            charging: true,
            online: true
        )
        let phoneRec = MeshDeviceRecord(
            deviceId: "dev_and88990011",
            displayName: "Pocket Phone",
            deviceType: .phone,
            platform: "android",
            capabilities: ["whatsapp", "sms", "camera_peek"],
            batteryPct: 62,
            charging: false,
            online: false
        )

        let prompt = JarvisPersona.buildSystemPrompt(
            settings: settings,
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: [],
            pcLinked: true,
            selfDevice: selfRec,
            meshDevices: [selfRec, deskRec, phoneRec]
        )

        XCTAssertTrue(prompt.contains("## Current Device (Self)"))
        XCTAssertTrue(prompt.contains("Display Name: Studio Tablet"))
        XCTAssertTrue(prompt.contains("Device Type: tablet"))
        XCTAssertTrue(prompt.contains("Platform: ipados"))
        XCTAssertTrue(prompt.contains("Device ID: dev_ipad00112233"))
        XCTAssertTrue(prompt.contains("## Connected Mesh Devices"))
        XCTAssertTrue(prompt.contains("[THIS DEVICE] Studio Tablet"))
        XCTAssertTrue(prompt.contains("Main Workstation (desktop · windows · dev_win44556677) — ONLINE"))
        XCTAssertTrue(prompt.contains("Pocket Phone (phone · android · dev_and88990011) — OFFLINE"))
        XCTAssertTrue(prompt.contains("mesh_list_devices"))
        XCTAssertTrue(prompt.contains("mesh_device_action"))
        XCTAssertTrue(prompt.contains("mesh_rename_device"))
    }

    // MARK: - Stage C Interconnectivity Features Tests

    func testNWayFourDeviceWakeArbitrationDeterministicOrderIndependent() async {
        // 1. Unlocked device beats 3 louder locked devices
        let claims1 = [
            WakeClaim(device: "desktop", peakRms: 0.65, screenUnlocked: false, userActiveLast30s: true, tsMs: 100, deviceId: "dev_a"),
            WakeClaim(device: "phone", peakRms: 0.55, screenUnlocked: false, userActiveLast30s: true, tsMs: 101, deviceId: "dev_b"),
            WakeClaim(device: "tablet", peakRms: 0.14, screenUnlocked: true, userActiveLast30s: false, tsMs: 102, deviceId: "dev_c"),
            WakeClaim(device: "laptop", peakRms: 0.40, screenUnlocked: false, userActiveLast30s: false, tsMs: 103, deviceId: "dev_d")
        ]
        XCTAssertEqual(WakeArbitrator.resolveWinner(claims: claims1), "dev_c")
        XCTAssertEqual(WakeArbitrator.resolveWinner(claims: claims1.reversed()), "dev_c")

        // 2. Among 4 unlocked devices, peak RMS exceeding others by >0.015 wins
        let claims2 = [
            WakeClaim(device: "desktop", peakRms: 0.21, screenUnlocked: true, userActiveLast30s: true, tsMs: 200, deviceId: "dev_1"),
            WakeClaim(device: "laptop", peakRms: 0.44, screenUnlocked: true, userActiveLast30s: false, tsMs: 201, deviceId: "dev_2"),
            WakeClaim(device: "phone", peakRms: 0.30, screenUnlocked: true, userActiveLast30s: true, tsMs: 202, deviceId: "dev_3"),
            WakeClaim(device: "tablet", peakRms: 0.41, screenUnlocked: true, userActiveLast30s: true, tsMs: 203, deviceId: "dev_4")
        ]
        XCTAssertEqual(WakeArbitrator.resolveWinner(claims: claims2), "dev_2")

        // 3. Within 0.015 RMS margin, userActiveLast30s breaks tie; if still tied, deterministic deviceId wins
        let claims3 = [
            WakeClaim(device: "tablet", peakRms: 0.35, screenUnlocked: true, userActiveLast30s: true, tsMs: 300, deviceId: "dev_z"),
            WakeClaim(device: "phone", peakRms: 0.36, screenUnlocked: true, userActiveLast30s: true, tsMs: 301, deviceId: "dev_a"),
            WakeClaim(device: "laptop", peakRms: 0.355, screenUnlocked: true, userActiveLast30s: false, tsMs: 302, deviceId: "dev_0"),
            WakeClaim(device: "desktop", peakRms: 0.12, screenUnlocked: true, userActiveLast30s: true, tsMs: 303, deviceId: "dev_00")
        ]
        XCTAssertEqual(WakeArbitrator.resolveWinner(claims: claims3), "dev_a")
        XCTAssertEqual(WakeArbitrator.resolveWinner(claims: claims3.reversed()), "dev_a")

        // 4. Async collectAndResolve across remote claims
        let local = WakeClaim(device: "tablet", peakRms: 0.50, screenUnlocked: true, userActiveLast30s: true, tsMs: 400, deviceId: "dev_local")
        let winner = await WakeArbitrator.collectAndResolve(
            localClaim: local,
            windowMs: 5,
            broadcast: { _ in },
            collectRemoteClaims: {
                [
                    WakeClaim(device: "phone", peakRms: 0.25, screenUnlocked: true, userActiveLast30s: true, tsMs: 401, deviceId: "dev_peer1"),
                    WakeClaim(device: "desktop", peakRms: 0.30, screenUnlocked: true, userActiveLast30s: false, tsMs: 402, deviceId: "dev_peer2")
                ]
            }
        )
        XCTAssertEqual(winner, "dev_local")
    }

    func testDismissEverywhereReminderCrdtSyncAndBuiltInMeshProtocols() throws {
        let tmpA = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_rem_a_\(UUID().uuidString).json")
        let tmpB = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_rem_b_\(UUID().uuidString).json")
        defer {
            try? FileManager.default.removeItem(at: tmpA)
            try? FileManager.default.removeItem(at: tmpB)
        }

        let storeA = JarvisStore(fileURL: tmpA)
        let storeB = JarvisStore(fileURL: tmpB)

        // Built-in multi-device coordinated protocols must be seeded
        let protoTriggers = Set(storeA.listProtocols().map(\.triggerPhrase))
        XCTAssertTrue(protoTriggers.contains("focus protocol"))
        XCTAssertTrue(protoTriggers.contains("study mode"))
        XCTAssertTrue(protoTriggers.contains("gaming mode"))
        XCTAssertTrue(protoTriggers.contains("bedtime"))
        XCTAssertTrue(protoTriggers.contains("morning briefing"))
        XCTAssertTrue(protoTriggers.contains("leaving home"))

        // Add reminder on A and sync to B
        let rem = storeA.addReminder(
            title: "Take Medication",
            message: "Evening dose",
            triggerAtMs: Int64(Date().timeIntervalSince1970 * 1000.0) + 60_000,
            syncUid: "rem_sync_42"
        )
        _ = storeB.mergeSyncSnapshot(storeA.exportSyncSnapshot())
        XCTAssertEqual(storeB.listReminders(activeOnly: true).count, 1)

        // Dismiss on A -> propagates dismissed_at_ms to B and reports dismissedReminderUids
        let dismissed = try XCTUnwrap(storeA.dismissReminder(syncUidOrTitle: rem.syncUid))
        XCTAssertFalse(dismissed.active)
        XCTAssertGreaterThan(dismissed.dismissedAtMs, 0)

        let outcome = storeB.mergeSyncSnapshotDetailed(storeA.exportSyncSnapshot())
        XCTAssertTrue(outcome.dismissedReminderUids.contains("rem_sync_42"))
        XCTAssertEqual(storeB.listReminders(activeOnly: true).count, 0)
    }

    func testEncryptedConversationTailRoundtripCrdtAndPersonaInjection() throws {
        let meshSecret = KeychainStore.randomBase64Url(byteCount: 32)
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000.0)

        // 10 turns -> trimmed to rolling 8 turns
        let turns: [MeshConversationTurn] = (1...10).map { (idx: Int) -> MeshConversationTurn in
            let role: String = (idx % 2 == 1) ? "user" : "assistant"
            let offsetMs = Int64(10 - idx) * Int64(1000)
            let ts: Int64 = nowMs - offsetMs
            return MeshConversationTurn(
                role: role,
                text: "Turn \(idx) message",
                tsMs: ts,
                deviceName: "Main Desktop"
            )
        }

        let encrypted = try CryptoBootstrap.encryptConversationTail(
            meshSecret: meshSecret,
            turns: turns,
            updatedAtMs: nowMs
        )
        let decrypted = try CryptoBootstrap.decryptConversationTail(meshSecret: meshSecret, tail: encrypted)
        XCTAssertEqual(decrypted.count, 8)
        XCTAssertEqual(decrypted.first?.text, "Turn 3 message")
        XCTAssertEqual(decrypted.last?.text, "Turn 10 message")

        // Wrong key rejected
        let wrongKey = KeychainStore.randomBase64Url(byteCount: 32)
        XCTAssertThrowsError(try CryptoBootstrap.decryptConversationTail(meshSecret: wrongKey, tail: encrypted))

        // CRDT LWW merge across stores
        let tmpA = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_tail_a_\(UUID().uuidString).json")
        let tmpB = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_tail_b_\(UUID().uuidString).json")
        defer {
            try? FileManager.default.removeItem(at: tmpA)
            try? FileManager.default.removeItem(at: tmpB)
        }
        let storeA = JarvisStore(fileURL: tmpA)
        let storeB = JarvisStore(fileURL: tmpB)
        storeA.setConversationTail(encrypted, notify: false)
        let mergeOutcome = storeB.mergeSyncSnapshotDetailed(storeA.exportSyncSnapshot())
        XCTAssertEqual(mergeOutcome.updatedConversationTail?.updatedAtMs, nowMs)
        XCTAssertEqual(storeB.getConversationTail()?.iv, encrypted.iv)

        // Persona injection of Recent Cross-Device Conversation Context
        let prompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: Apple Tablet",
            memories: [],
            protocols: [],
            pcLinked: true,
            recentCrossDeviceTurns: Array(decrypted.suffix(2))
        )
        XCTAssertTrue(prompt.contains("## Recent Cross-Device Conversation Context"))
        XCTAssertTrue(prompt.contains("[Main Desktop]"))
        XCTAssertTrue(prompt.contains("Turn 10 message"))
    }

    func testSha256ClipboardLoopGuardAndOptInDefaultOff() throws {
        // Known NIST SHA-256 vector for "abc"
        XCTAssertEqual(
            CryptoBootstrap.sha256Hex("abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        )

        let suite = "com.jarvis.tests.clip.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_clip_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let keychain = KeychainStore(defaults: defaults, serviceName: "com.jarvis.tests.clipsvc.\(UUID().uuidString)")
        let store = JarvisStore(fileURL: tmp)
        let fx = StarkSoundEffects { false }
        let client = PcLinkClient(keychain: keychain, store: store, soundFX: fx)

        // STRICTLY OFF by default -> inbound clipboard push must be rejected
        XCTAssertFalse(keychain.loadSettings().liveClipboardAutoSync)
        XCTAssertFalse(client.shouldAcceptInboundClipboardPush(text: "hello mesh", sha256: nil))

        // When user explicitly opts in -> accepted once, then loop-guarded on repeat
        _ = keychain.updateSettings { $0.liveClipboardAutoSync = true }
        let hash = CryptoBootstrap.sha256Hex("hello mesh")
        XCTAssertTrue(client.shouldAcceptInboundClipboardPush(text: "hello mesh", sha256: hash))
        XCTAssertFalse(client.shouldAcceptInboundClipboardPush(text: "hello mesh", sha256: hash))
        // Different content accepted cleanly
        XCTAssertTrue(client.shouldAcceptInboundClipboardPush(text: "second snippet", sha256: nil))
    }

    func testCapabilityAutoRoutingAndLanBeforeVpnRoamingOrder() throws {
        let suite = "com.jarvis.tests.cap.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_cap_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let keychain = KeychainStore(defaults: defaults, serviceName: "com.jarvis.tests.capsvc.\(UUID().uuidString)")
        _ = keychain.updateSettings {
            $0.deviceId = "dev_ipad_self"
            $0.deviceName = "Studio Tablet"
            $0.deviceType = .tablet
        }
        let store = JarvisStore(fileURL: tmp)
        let fx = StarkSoundEffects { false }
        let client = PcLinkClient(keychain: keychain, store: store, soundFX: fx)

        let offlinePhone = MeshDeviceRecord(
            deviceId: "dev_and_old",
            displayName: "Backup Phone",
            deviceType: .phone,
            platform: "android",
            capabilities: ["whatsapp", "sms"],
            online: false,
            lastSeenMs: 100
        )
        let onlinePhone = MeshDeviceRecord(
            deviceId: "dev_and_live",
            displayName: "Pocket Phone",
            deviceType: .phone,
            platform: "android",
            capabilities: ["whatsapp", "ir_blaster", "dnd"],
            online: true,
            lastSeenMs: 500
        )
        let onlineDesktop = MeshDeviceRecord(
            deviceId: "dev_win_live",
            displayName: "Workstation",
            deviceType: .desktop,
            platform: "windows",
            capabilities: ["screen_vision", "powershell", "mouse_keyboard_pilot"],
            online: true,
            lastSeenMs: 600
        )
        store.upsertMeshDevice(offlinePhone, notify: false)
        store.upsertMeshDevice(onlinePhone, notify: false)
        store.upsertMeshDevice(onlineDesktop, notify: false)

        XCTAssertEqual(client.findDevice(withCapability: "whatsapp")?.deviceId, "dev_and_live")
        XCTAssertEqual(client.findDevice(withCapability: "ir_blaster")?.deviceId, "dev_and_live")
        XCTAssertEqual(client.findDevice(withCapability: "powershell")?.deviceId, "dev_win_live")
        XCTAssertNil(client.findDevice(withCapability: "nonexistent_cap"))

        // Persona injects Smart Capability Auto-Routing hints for online Android & Windows peers
        let prompt = JarvisPersona.buildSystemPrompt(
            settings: keychain.loadSettings(),
            deviceContext: "Device: Apple Tablet",
            memories: [],
            protocols: [],
            pcLinked: true,
            meshDevices: [offlinePhone, onlinePhone, onlineDesktop]
        )
        XCTAssertTrue(prompt.contains("Smart Capability Auto-Routing"))
        XCTAssertTrue(prompt.contains("Pocket Phone"))
        XCTAssertTrue(prompt.contains("Workstation"))
        XCTAssertTrue(prompt.contains("mesh_intercom_announce"))
        XCTAssertTrue(prompt.contains("mesh_handoff_media"))
        XCTAssertTrue(prompt.contains("dismiss_reminder"))

        // LAN-before-VPN deterministic endpoint ordering (mDNS LAN -> stored LAN -> Tailscale 100.64/10 VPN)
        let ordered = PcLinkClient.prioritizeEndpoints(
            mdnsUrls: ["http://100.64.5.10:8765", "http://192.168.1.20:8765", "http://192.168.1.99:8765"],
            savedBridgeUrl: "http://100.64.5.11:8765",
            peerLanUrls: ["http://192.168.1.30:8765", "http://192.168.1.20:8765"],
            peerVpnUrls: ["http://100.64.5.12:8765", "http://100.64.5.10:8765"],
            selfIps: ["192.168.1.99"]
        )
        XCTAssertEqual(ordered, [
            "http://192.168.1.20:8765",
            "http://192.168.1.30:8765",
            "http://100.64.5.10:8765",
            "http://100.64.5.11:8765",
            "http://100.64.5.12:8765"
        ])
    }

    // MARK: - Release 1 (v5.1.0) Bilingual German, Local Reflexes, Tiered Brain & About Tests

    func testBilingualLanguageTagParsingStreamingStripAndShortGermanDetection() throws {
        // Explicit [DE] / [EN] tag parsing & stripping
        let pDe = LanguageDetector.parseAndStripTag("[DE] Erledigt, Sir.")
        XCTAssertEqual(pDe.language, .german)
        XCTAssertEqual(pDe.cleanedText, "Erledigt, Sir.")

        let pEn = LanguageDetector.parseAndStripTag("[EN] All systems nominal.")
        XCTAssertEqual(pEn.language, .english)
        XCTAssertEqual(pEn.cleanedText, "All systems nominal.")

        let pColon = LanguageDetector.parseAndStripTag("  [de]: Verstanden.")
        XCTAssertEqual(pColon.language, .german)
        XCTAssertEqual(pColon.cleanedText, "Verstanden.")

        let pNone = LanguageDetector.parseAndStripTag("No tag present.")
        XCTAssertNil(pNone.language)
        XCTAssertEqual(pNone.cleanedText, "No tag present.")

        // StreamingLanguageTagFilter across 1-char / fragmented SSE deltas
        let filter = StreamingLanguageTagFilter()
        let fragmented = ["[", "D", "E", "]", " ", "Erledigt, ", "Sir."]
        let streamedOut = fragmented.map { (chunk: String) -> String in filter.push(chunk) }.joined() + filter.flush()
        XCTAssertEqual(filter.detectedLanguage, .german)
        XCTAssertEqual(streamedOut, "Erledigt, Sir.")
        XCTAssertFalse(streamedOut.contains("[DE]"))

        filter.reset()
        let singleEn = filter.push("[EN] Done, Sir.") + filter.flush()
        XCTAssertEqual(filter.detectedLanguage, .english)
        XCTAssertEqual(singleEn, "Done, Sir.")

        filter.reset()
        let plainOut = filter.push("Good ") + filter.push("evening, Sir.") + filter.flush()
        XCTAssertNil(filter.detectedLanguage)
        XCTAssertEqual(plainOut, "Good evening, Sir.")

        // Short German Stark confirmations (without tags) MUST always detect .german
        let shortGermanPhrases = [
            "Erledigt, Sir.",
            "Verstanden.",
            "Alles klar.",
            "Musik pausiert.",
            "Guten Abend, Sir.",
            "Jawohl, Sir.",
            "Sofort gemacht.",
            "Helligkeit aktiviert."
        ]
        for phrase in shortGermanPhrases {
            XCTAssertEqual(LanguageDetector.detect(text: phrase, mode: .bilingualEnDe), .german, "Expected .german for '\(phrase)'")
        }

        // Short English replies MUST detect .english
        let shortEnglishPhrases = [
            "Done, Sir.",
            "Understood.",
            "All right.",
            "Music paused.",
            "Good evening, Sir.",
            "All systems operational, Sir."
        ]
        for phrase in shortEnglishPhrases {
            XCTAssertEqual(LanguageDetector.detect(text: phrase, mode: .bilingualEnDe), .english, "Expected .english for '\(phrase)'")
        }

        // German Gemini 3.8 TTS styling includes Hochdeutsch + modern loanwords
        let deTts = GeminiTTSClient.buildPayload(
            model: "gemini-3.8-flash-lite-tts",
            text: "YouTube wird geöffnet, Sir.",
            voiceName: "Charon",
            language: .german
        )
        let deContent = try XCTUnwrap((deTts["contents"] as? [[String: Any]])?.first)
        let dePart = try XCTUnwrap((deContent["parts"] as? [[String: Any]])?.first)
        let deMeta = try XCTUnwrap(dePart["speechMetadata"] as? [String: Any])
        let deStyle = try XCTUnwrap(deMeta["style"] as? String)
        XCTAssertTrue(deStyle.contains("Hochdeutsch"))
        XCTAssertTrue(deStyle.contains("YouTube"))
        XCTAssertTrue(deStyle.contains("Spotify"))
        XCTAssertTrue(deStyle.contains("WhatsApp"))
        XCTAssertTrue(deStyle.contains("iPad"))

        // Bilingual wake/cancel contextual hints & German iPad locale ordering
        let wakeHints = VoiceCaptureEngine.buildContextualStrings(for: .wakePhrase(.heyJarvis))
        XCTAssertTrue(wakeHints.contains("Hey Jarvis"))
        XCTAssertTrue(wakeHints.contains("Abbrechen"))
        XCTAssertTrue(wakeHints.contains("Stopp"))
        XCTAssertTrue(wakeHints.contains("Aufhören"))
        XCTAssertEqual(
            VoiceCaptureEngine.preferredLocaleIdentifiers(for: .bilingualEnDe, enUsSupportsOnDevice: true, currentLocaleId: "de_DE").first,
            "de-DE"
        )
    }

    func testLocalReflexRouterEnglishAndGermanZeroCloudReflexes() throws {
        var comps = DateComponents()
        comps.year = 2026
        comps.month = 12
        comps.day = 4
        comps.hour = 14
        comps.minute = 35
        comps.second = 0
        var cal = Calendar(identifier: .gregorian)
        let utc = try XCTUnwrap(TimeZone(secondsFromGMT: 0))
        cal.timeZone = utc
        let fixedDate = try XCTUnwrap(cal.date(from: comps))

        let ctx = LocalReflexContext(
            now: fixedDate,
            timeZone: utc,
            batteryPct: 84,
            charging: true,
            thermalLabelEn: "nominal",
            thermalLabelDe: "normal",
            freeStorageGb: 42.5,
            clipboardText: "Project Stark notes",
            userTitle: "Sir",
            languageMode: .bilingualEnDe
        )

        // Time reflexes (EN + DE)
        let timeEn = try XCTUnwrap(LocalReflexRouter.tryHandle(text: "What time is it?", context: ctx))
        XCTAssertEqual(timeEn.kind, .time)
        XCTAssertEqual(timeEn.language, .english)
        XCTAssertTrue(timeEn.reply.contains("2:35 PM"))

        let timeDe = try XCTUnwrap(LocalReflexRouter.tryHandle(text: "Wie spät ist es?", context: ctx))
        XCTAssertEqual(timeDe.kind, .time)
        XCTAssertEqual(timeDe.language, .german)
        XCTAssertTrue(timeDe.reply.contains("14:35 Uhr"))

        // Date reflexes (EN + DE)
        let dateEn = try XCTUnwrap(LocalReflexRouter.tryHandle(text: "What's the date?", context: ctx))
        XCTAssertEqual(dateEn.kind, .date)
        XCTAssertEqual(dateEn.language, .english)
        XCTAssertTrue(dateEn.reply.contains("2026"))

        let dateDe = try XCTUnwrap(LocalReflexRouter.tryHandle(text: "Welches Datum ist heute?", context: ctx))
        XCTAssertEqual(dateDe.kind, .date)
        XCTAssertEqual(dateDe.language, .german)
        XCTAssertTrue(dateDe.reply.contains("2026"))

        // Battery & status reflexes (EN + DE)
        let battEn = try XCTUnwrap(LocalReflexRouter.tryHandle(text: "battery", context: ctx))
        XCTAssertEqual(battEn.kind, .battery)
        XCTAssertEqual(battEn.language, .english)
        XCTAssertTrue(battEn.reply.contains("84 percent"))

        let battDe = try XCTUnwrap(LocalReflexRouter.tryHandle(text: "Akkustand", context: ctx))
        XCTAssertEqual(battDe.kind, .battery)
        XCTAssertEqual(battDe.language, .german)
        XCTAssertTrue(battDe.reply.contains("84 Prozent"))

        let statusDe = try XCTUnwrap(LocalReflexRouter.tryHandle(text: "Systemstatus", context: ctx))
        XCTAssertEqual(statusDe.kind, .battery)
        XCTAssertEqual(statusDe.language, .german)
        XCTAssertTrue(statusDe.reply.contains("42.5 GB"))

        // Clipboard readback reflexes (EN + DE, non-empty and empty)
        let clipEn = try XCTUnwrap(LocalReflexRouter.tryHandle(text: "read clipboard", context: ctx))
        XCTAssertEqual(clipEn.kind, .clipboardRead)
        XCTAssertEqual(clipEn.language, .english)
        XCTAssertTrue(clipEn.reply.contains("Project Stark notes"))

        let clipDe = try XCTUnwrap(LocalReflexRouter.tryHandle(text: "Zwischenablage vorlesen", context: ctx))
        XCTAssertEqual(clipDe.kind, .clipboardRead)
        XCTAssertEqual(clipDe.language, .german)
        XCTAssertTrue(clipDe.reply.contains("Project Stark notes"))

        let emptyCtx = LocalReflexContext(now: fixedDate, timeZone: utc, clipboardText: "", userTitle: "Sir")
        let emptyClipDe = try XCTUnwrap(LocalReflexRouter.tryHandle(text: "Zwischenablage vorlesen", context: emptyCtx))
        XCTAssertTrue(emptyClipDe.reply.lowercased().contains("leer"))

        // Guardrails: complex, foreign-city, other-device, and write requests must NOT hit Tier 0 reflexes
        XCTAssertNil(LocalReflexRouter.tryHandle(text: "What time is it in Tokyo?", context: ctx))
        XCTAssertNil(LocalReflexRouter.tryHandle(text: "What is my PC battery?", context: ctx))
        XCTAssertNil(LocalReflexRouter.tryHandle(text: "Wie ist der Akkustand vom Handy?", context: ctx))
        XCTAssertNil(LocalReflexRouter.tryHandle(text: "Copy hello to clipboard", context: ctx))
        XCTAssertNil(LocalReflexRouter.tryHandle(text: "What time is it and set a timer", context: ctx))
    }

    func testFastModelsThinkingLevelsDeepThinkSpecialistAndComplexityEscalation() throws {
        // New fast Flash-Lite models in GeminiModel enum
        XCTAssertEqual(GeminiModel.flashLite35.rawValue, "gemini-3.5-flash-lite")
        XCTAssertTrue(GeminiModel.flashLite35.displayName.contains("3.5 Flash-Lite"))
        XCTAssertEqual(GeminiModel.flashLite31.rawValue, "gemini-3.1-flash-lite")
        XCTAssertTrue(GeminiModel.allCases.contains(.flashLite35))
        XCTAssertTrue(GeminiModel.allCases.contains(.flashLite31))
        XCTAssertTrue(GeminiModel.allCases.contains(.hydrogen))
        XCTAssertTrue(GeminiModel.allCases.contains(.neon))

        // Flash-Lite 3.5 + ThinkingLevel.minimal payload + thoughtSignature preservation
        let flashLite = GeminiClient(
            provider: .gemini,
            apiKey: "test-key",
            model: GeminiModel.flashLite35.rawValue,
            thinkingLevel: .minimal
        )
        let signedParts: [[String: Any]] = [
            ["thought": true, "text": "internal", "thoughtSignature": "sig_abc123"],
            ["functionCall": ["name": "get_weather", "args": ["location": "Berlin"]]]
        ]
        let turnMsgs: [LlmTurnMessage] = [
            LlmTurnMessage(role: .user, content: "Wetter in Berlin?"),
            LlmTurnMessage(role: .assistant, content: "", rawGeminiParts: signedParts),
            LlmTurnMessage(role: .tool, content: "15C sunny", toolName: "get_weather", toolCallId: "c1")
        ]
        let payload = flashLite.buildGeminiRequestPayload(systemPrompt: "Sys", messages: turnMsgs, tools: [])
        let genCfg = try XCTUnwrap(payload["generationConfig"] as? [String: Any])
        XCTAssertEqual((genCfg["thinkingConfig"] as? [String: Any])?["thinkingLevel"] as? String, "MINIMAL")
        let contents = try XCTUnwrap(payload["contents"] as? [[String: Any]])
        let modelParts = try XCTUnwrap(contents[1]["parts"] as? [[String: Any]])
        XCTAssertEqual(modelParts.first?["thoughtSignature"] as? String, "sig_abc123")

        // Gemini 4 Neon + ThinkingLevel.medium payload
        let neon = GeminiClient(
            provider: .gemini,
            apiKey: "test-key",
            model: GeminiModel.neon.rawValue,
            thinkingLevel: .medium
        )
        let neonCfg = try XCTUnwrap(neon.buildGeminiRequestPayload(systemPrompt: "Sys", messages: [], tools: [])["generationConfig"] as? [String: Any])
        XCTAssertEqual((neonCfg["thinkingConfig"] as? [String: Any])?["thinkingLevel"] as? String, "MEDIUM")

        // DeepThinkSpecialistTool spec check
        let deepTool = DeepThinkSpecialistTool()
        XCTAssertEqual(deepTool.spec.name, "deep_think_specialist")
        XCTAssertEqual(deepTool.spec.riskLevel, .safe)
        let paramNames = deepTool.spec.params.map { (p: ToolParamSpec) -> String in p.name }
        XCTAssertTrue(paramNames.contains("task"))
        XCTAssertTrue(paramNames.contains("include_camera"))
        XCTAssertTrue(paramNames.contains("include_shared_image"))
        XCTAssertTrue(deepTool.spec.params.first(where: { $0.name == "task" })?.required == true)

        // Pre-flight complexity auto-escalation routing
        var settings = JarvisSettings()
        settings.provider = .gemini
        settings.geminiModel = GeminiModel.flashLite35.rawValue
        settings.autoEscalateStrongModel = true
        settings.strongModel = GeminiModel.neon.rawValue

        XCTAssertTrue(JarvisOrchestrator.shouldEscalateToStrongModel(text: "Debug this Swift concurrency crash step by step", settings: settings))
        XCTAssertTrue(JarvisOrchestrator.shouldEscalateToStrongModel(text: "Schreibe ein Skript für eine detaillierte Ursachenanalyse", settings: settings))
        XCTAssertTrue(JarvisOrchestrator.shouldEscalateToStrongModel(text: String(repeating: "a", count: 240), settings: settings))
        XCTAssertFalse(JarvisOrchestrator.shouldEscalateToStrongModel(text: "Open Spotify", settings: settings))
        XCTAssertFalse(JarvisOrchestrator.shouldEscalateToStrongModel(text: "Wie wird das Wetter heute?", settings: settings))

        settings.autoEscalateStrongModel = false
        XCTAssertFalse(JarvisOrchestrator.shouldEscalateToStrongModel(text: "Debug this Swift concurrency crash step by step", settings: settings))

        settings.autoEscalateStrongModel = true
        settings.geminiModel = GeminiModel.neon.rawValue
        XCTAssertFalse(JarvisOrchestrator.shouldEscalateToStrongModel(text: "Debug this Swift concurrency crash step by step", settings: settings))
    }

    func testV51SettingsBackwardCompatibilityMeshSyncPersonaAndUpdateChecker() throws {
        // Default safety & v5.1.0 tiered brain settings
        let fresh = JarvisSettings()
        XCTAssertEqual(fresh.thinkingLevel, .minimal)
        XCTAssertTrue(fresh.autoEscalateStrongModel)
        XCTAssertEqual(fresh.strongModel, GeminiModel.neon.rawValue)
        XCTAssertFalse(fresh.liveClipboardAutoSync)
        XCTAssertFalse(fresh.showOverlayCaptions)

        // Legacy v5.0.0 JSON missing v5.1.0 fields decodes cleanly with backward-compatible defaults
        let legacyJson = Data("{\"provider\":\"GEMINI\",\"geminiModel\":\"gemini-4-hydrogen\",\"userTitle\":\"Sir\"}".utf8)
        let decoded = try JSONDecoder().decode(JarvisSettings.self, from: legacyJson)
        XCTAssertEqual(decoded.thinkingLevel, .minimal)
        XCTAssertTrue(decoded.autoEscalateStrongModel)
        XCTAssertEqual(decoded.strongModel, GeminiModel.neon.rawValue)
        XCTAssertFalse(decoded.liveClipboardAutoSync)
        XCTAssertFalse(decoded.showOverlayCaptions)

        // Encrypted mesh_global_config syncs thinking_level, auto_escalate_strong_model & strong_model
        let suite = "com.jarvis.tests.v51gc.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let keychain = KeychainStore(defaults: defaults, serviceName: "com.jarvis.tests.v51svc.\(UUID().uuidString)")
        let meshSecret = KeychainStore.randomBase64Url(byteCount: 32)

        var cfg = JarvisSettings()
        cfg.geminiModel = GeminiModel.flashLite35.rawValue
        cfg.thinkingLevel = .medium
        cfg.autoEscalateStrongModel = false
        cfg.strongModel = GeminiModel.neon.rawValue

        let encrypted = try CryptoBootstrap.encryptGlobalConfig(
            meshSecret: meshSecret,
            settings: cfg,
            keychain: keychain,
            updatedAtMs: 1_764_900_000_000
        )
        let decrypted = try CryptoBootstrap.decryptGlobalConfig(meshSecret: meshSecret, config: encrypted)
        XCTAssertEqual(decrypted["gemini_model"] as? String, "gemini-3.5-flash-lite")
        XCTAssertEqual(decrypted["thinking_level"] as? String, "MEDIUM")
        XCTAssertEqual(decrypted["auto_escalate_strong_model"] as? Bool, false)
        XCTAssertEqual(decrypted["strong_model"] as? String, "gemini-4-neon")

        // Persona expansion, bilingual [DE]/[EN] protocol, and deep_think_specialist
        let prompt = JarvisPersona.buildSystemPrompt(
            settings: cfg,
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: []
        )
        XCTAssertTrue(prompt.contains("Just A Really Versatile Intelligent System"))
        XCTAssertTrue(prompt.contains("[DE]"))
        XCTAssertTrue(prompt.contains("[EN]"))
        XCTAssertTrue(prompt.contains("deep_think_specialist"))

        // About & GitHub Update Checker constants + semver comparison
        XCTAssertEqual(JarvisUpdateChecker.officialAcronym, "Just A Really Versatile Intelligent System")
        XCTAssertEqual(JarvisUpdateChecker.repoUrlString, "https://github.com/LasseHartmann/J.A.R.V.I.S.")
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v5.2.0", currentVersion: "5.1.0"))
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "5.1.1", currentVersion: "5.1.0"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v5.1.0", currentVersion: "5.1.0"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v5.0.9", currentVersion: "5.1.0"))
    }

    // MARK: - Release 2 (v5.2.0) Gemini 4 Live Bidirectional WebSocket Tests

    func testGeminiLiveSetupPayloadToolCurationAndNoTagLeakage() throws {
        // Endpoint URL uses exact BidiGenerateContent WebSocket path
        let wsUrl = try XCTUnwrap(GeminiLiveClient.makeWebSocketURL(apiKey: "test-key-123"))
        XCTAssertTrue(wsUrl.absoluteString.hasPrefix("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"))
        XCTAssertTrue(wsUrl.absoluteString.contains("key=test-key-123"))

        // Persona with forLiveAudio: true must omit [DE]/[EN] text-tag instructions
        let settings = JarvisSettings()
        let livePrompt = JarvisPersona.buildSystemPrompt(
            settings: settings,
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: [],
            pcLinked: true,
            forLiveAudio: true
        )
        XCTAssertFalse(livePrompt.contains("[DE]"))
        XCTAssertFalse(livePrompt.contains("[EN]"))

        // Build tool specs including all curated tools + extras to verify <= 32 curation
        var manyTools: [ToolSpec] = GeminiLiveClient.curatedLiveToolNames.map { (name: String) -> ToolSpec in
            ToolSpec(name: name, description: "Curated \(name)", riskLevel: .safe, params: [
                ToolParamSpec("task", "string", "Input", required: true)
            ])
        }
        for idx in 1...12 {
            manyTools.append(ToolSpec(name: "extra_tool_\(idx)", description: "Extra \(idx)", riskLevel: .safe, params: []))
        }

        let payload = GeminiLiveClient.buildSetupPayload(
            model: "gemini-4-live",
            systemPrompt: livePrompt,
            voiceName: VoiceProfile.charon.geminiVoiceName,
            tools: manyTools
        )

        let setup = try XCTUnwrap(payload["setup"] as? [String: Any])
        XCTAssertEqual(setup["model"] as? String, "models/gemini-4-live")

        let genCfg = try XCTUnwrap(setup["generationConfig"] as? [String: Any])
        XCTAssertEqual(genCfg["responseModalities"] as? [String], ["AUDIO"])
        let speechCfg = try XCTUnwrap(genCfg["speechConfig"] as? [String: Any])
        let voiceCfg = try XCTUnwrap(speechCfg["voiceConfig"] as? [String: Any])
        let prebuilt = try XCTUnwrap(voiceCfg["prebuiltVoiceConfig"] as? [String: Any])
        XCTAssertEqual(prebuilt["voiceName"] as? String, "Charon")

        let sysInst = try XCTUnwrap(setup["systemInstruction"] as? [String: Any])
        let sysParts = try XCTUnwrap(sysInst["parts"] as? [[String: Any]])
        let sysText = try XCTUnwrap(sysParts.first?["text"] as? String)
        XCTAssertFalse(sysText.contains("[DE]"))
        XCTAssertFalse(sysText.contains("[EN]"))

        let toolsArr = try XCTUnwrap(setup["tools"] as? [[String: Any]])
        let decls = try XCTUnwrap(toolsArr.first?["functionDeclarations"] as? [[String: Any]])
        XCTAssertLessThanOrEqual(decls.count, 32)
        let declNames: [String] = decls.compactMap { (d: [String: Any]) -> String? in d["name"] as? String }
        XCTAssertTrue(declNames.contains("deep_think_specialist"))
        XCTAssertTrue(declNames.contains("mesh_device_action"))
        XCTAssertTrue(declNames.contains("mesh_remote_tool"))
        XCTAssertTrue(declNames.contains("mesh_list_remote_tools"))
        XCTAssertTrue(declNames.contains("mesh_remote_session"))
        XCTAssertFalse(declNames.contains("extra_tool_1"))

        // Defense-in-depth sanitizer strips [DE]/[EN] lines even if a non-live prompt is passed
        let nonLivePrompt = JarvisPersona.buildSystemPrompt(
            settings: settings,
            deviceContext: "Device: Apple Tablet",
            memories: [],
            protocols: [],
            forLiveAudio: false
        )
        XCTAssertTrue(nonLivePrompt.contains("[DE]"))
        let sanitizedSetup = try XCTUnwrap(
            GeminiLiveClient.buildSetupPayload(model: "models/gemini-3.8-live", systemPrompt: nonLivePrompt, voiceName: "Charon", tools: [])["setup"] as? [String: Any]
        )
        XCTAssertEqual(sanitizedSetup["model"] as? String, "models/gemini-3.8-live")
        let sanitizedSysText = try XCTUnwrap(
            ((sanitizedSetup["systemInstruction"] as? [String: Any])?["parts"] as? [[String: Any]])?.first?["text"] as? String
        )
        XCTAssertFalse(sanitizedSysText.contains("[DE]"))
        XCTAssertFalse(sanitizedSysText.contains("[EN]"))
    }

    func testGeminiLiveAudioChunkToolResponseServerParsingAndModelCascade() throws {
        // Realtime 16 kHz PCM16 audio chunk frame (`realtimeInput.audio`)
        let samplePcm = GeminiLiveClient.int16SamplesToLittleEndianData([100, -200, 300, -400])
        let chunkFrame = GeminiLiveClient.buildRealtimeAudioChunk(pcm16Data: samplePcm, sampleRate: 16_000)
        let rtInput = try XCTUnwrap(chunkFrame["realtimeInput"] as? [String: Any])
        let audioBlob = try XCTUnwrap(rtInput["audio"] as? [String: Any])
        XCTAssertEqual(audioBlob["mimeType"] as? String, "audio/pcm;rate=16000")
        XCTAssertEqual(audioBlob["data"] as? String, samplePcm.base64EncodedString())

        // Tool response frame matches exact id & name
        let respFrame = GeminiLiveClient.buildToolResponse(responses: [
            (id: "fc_42", name: "deep_think_specialist", result: "Analysis complete.")
        ])
        let toolResp = try XCTUnwrap(respFrame["toolResponse"] as? [String: Any])
        let fnResps = try XCTUnwrap(toolResp["functionResponses"] as? [[String: Any]])
        XCTAssertEqual(fnResps.count, 1)
        XCTAssertEqual(fnResps[0]["id"] as? String, "fc_42")
        XCTAssertEqual(fnResps[0]["name"] as? String, "deep_think_specialist")
        XCTAssertEqual((fnResps[0]["response"] as? [String: Any])?["result"] as? String, "Analysis complete.")

        // Parse setupComplete
        let setupEvents = GeminiLiveClient.parseServerMessage("{\"setupComplete\":{}}")
        XCTAssertTrue(setupEvents.contains(where: { if case .setupComplete = $0 { return true }; return false }))

        // Parse 24 kHz PCM16 inlineData (including binary Data frame) + verify StarkVoiceDSP processing
        let outSamples: [Int16] = (0..<480).map { (i: Int) -> Int16 in
            Int16(sin(2.0 * Double.pi * 440.0 * Double(i) / 24_000.0) * 14_000.0)
        }
        let outPcm = GeminiLiveClient.int16SamplesToLittleEndianData(outSamples)
        let audioJson = "{\"serverContent\":{\"modelTurn\":{\"parts\":[{\"inlineData\":{\"mimeType\":\"audio/pcm;rate=24000\",\"data\":\"\(outPcm.base64EncodedString())\"}}]},\"outputTranscription\":{\"text\":\"All systems nominal, Sir.\"}}}"
        let audioEvents = GeminiLiveClient.parseServerMessage(Data(audioJson.utf8))
        var decodedChunk: DecodedAudioChunk? = nil
        var outTranscript = ""
        for ev in audioEvents {
            if case .audioChunk(let c) = ev { decodedChunk = c }
            if case .outputTranscript(let t) = ev { outTranscript += t }
        }
        let unwrappedChunk = try XCTUnwrap(decodedChunk)
        XCTAssertEqual(unwrappedChunk.sampleRate, 24_000)
        XCTAssertEqual(unwrappedChunk.samples, outSamples)
        XCTAssertEqual(outTranscript, "All systems nominal, Sir.")
        let dspProcessed = StarkVoiceDSP(sampleRate: 24_000).processChunk(unwrappedChunk.samples)
        XCTAssertEqual(dspProcessed.count, outSamples.count)

        // Parse toolCall.functionCalls
        let toolJson = "{\"toolCall\":{\"functionCalls\":[{\"id\":\"call_neon_1\",\"name\":\"deep_think_specialist\",\"args\":{\"task\":\"Explain Swift actors\"}}]}}"
        let toolEvents = GeminiLiveClient.parseServerMessage(toolJson)
        var parsedCalls: [ToolCallItem] = []
        for ev in toolEvents {
            if case .toolCalls(let list) = ev { parsedCalls.append(contentsOf: list) }
        }
        XCTAssertEqual(parsedCalls.count, 1)
        XCTAssertEqual(parsedCalls[0].id, "call_neon_1")
        XCTAssertEqual(parsedCalls[0].name, "deep_think_specialist")
        XCTAssertEqual(parsedCalls[0].decodedArguments()["task"] as? String, "Explain Swift actors")

        // Parse interrupted & turnComplete
        let interruptedEvents = GeminiLiveClient.parseServerMessage("{\"serverContent\":{\"interrupted\":true}}")
        XCTAssertTrue(interruptedEvents.contains(where: { if case .interrupted = $0 { return true }; return false }))

        let completeEvents = GeminiLiveClient.parseServerMessage("{\"serverContent\":{\"turnComplete\":true}}")
        XCTAssertTrue(completeEvents.contains(where: { if case .turnComplete = $0 { return true }; return false }))

        // Model cascade priority order
        let liveClient = GeminiLiveClient()
        XCTAssertEqual(liveClient.orderedModels(), [
            "gemini-4-live",
            "gemini-3.8-live",
            "gemini-2.5-flash-native-audio-preview-12-2025",
            "gemini-2.5-flash-native-audio-preview-09-2025"
        ])
        XCTAssertEqual(liveClient.orderedModels(preferred: "gemini-3.8-live").first, "gemini-3.8-live")
    }

    func testV52LiveSettingsBackwardCompatibilityAndMeshGlobalConfigSync() throws {
        // Defaults keep live voice ON and privacy toggles strictly OFF
        let defaults = JarvisSettings()
        XCTAssertTrue(defaults.liveVoiceModeEnabled)
        XCTAssertEqual(defaults.liveVoiceModel, "gemini-4-live")
        XCTAssertFalse(defaults.liveClipboardAutoSync)
        XCTAssertFalse(defaults.showOverlayCaptions)

        // Legacy v5.1.0 JSON missing v5.2.0 fields decodes backward-compatibly
        let legacyJson = Data("{\"provider\":\"GEMINI\",\"geminiModel\":\"gemini-3.5-flash-lite\",\"thinkingLevel\":\"MINIMAL\"}".utf8)
        let decoded = try JSONDecoder().decode(JarvisSettings.self, from: legacyJson)
        XCTAssertTrue(decoded.liveVoiceModeEnabled)
        XCTAssertEqual(decoded.liveVoiceModel, "gemini-4-live")
        XCTAssertFalse(decoded.liveClipboardAutoSync)
        XCTAssertFalse(decoded.showOverlayCaptions)

        // Encrypted mesh_global_config syncs live_voice_mode_enabled & live_voice_model
        let suite = "com.jarvis.tests.v52gc.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v52svc.\(UUID().uuidString)")
        let meshSecret = KeychainStore.randomBase64Url(byteCount: 32)

        var cfg = JarvisSettings()
        cfg.liveVoiceModeEnabled = false
        cfg.liveVoiceModel = LiveVoiceModel.gemini38Live.rawValue

        let encrypted = try CryptoBootstrap.encryptGlobalConfig(
            meshSecret: meshSecret,
            settings: cfg,
            keychain: keychain,
            updatedAtMs: 1_765_000_000_000
        )
        let decrypted = try CryptoBootstrap.decryptGlobalConfig(meshSecret: meshSecret, config: encrypted)
        XCTAssertEqual(decrypted["live_voice_mode_enabled"] as? Bool, false)
        XCTAssertEqual(decrypted["live_voice_model"] as? String, "gemini-3.8-live")

        // Semver update check for v5.2.4
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v5.3.0", currentVersion: "5.2.4"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v5.2.4", currentVersion: "5.2.4"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v5.2.3", currentVersion: "5.2.4"))
    }

    func testV524RemoteDirectiveModelUpgradeAndDelegationRule() throws {
        var settings = JarvisSettings()
        settings.provider = .gemini
        settings.geminiModel = GeminiModel.flashLite35.rawValue
        settings.thinkingLevel = .minimal
        settings.autoEscalateStrongModel = true
        settings.strongModel = GeminiModel.neon.rawValue

        // Local simple prompt keeps Flash-Lite (no override)
        XCTAssertNil(
            JarvisOrchestrator.resolvedTurnModelOverride(
                text: "Open Safari",
                settings: settings,
                isRemoteDirective: false
            )
        )

        // Inbound remote directive upgrades Flash-Lite -> Gemini 4 Hydrogen (LOW)
        let remoteOverride = try XCTUnwrap(
            JarvisOrchestrator.resolvedTurnModelOverride(
                text: "Open Chrome, search for space news, and read the headline",
                settings: settings,
                isRemoteDirective: true
            )
        )
        XCTAssertEqual(remoteOverride.model, GeminiModel.hydrogen.rawValue)
        XCTAssertEqual(remoteOverride.thinking, .low)

        // Deep coding/debugging prompt escalates to Gemini 4 Neon (MEDIUM)
        let strongOverride = try XCTUnwrap(
            JarvisOrchestrator.resolvedTurnModelOverride(
                text: "Debug this Swift concurrency deadlock step-by-step and refactor the actor",
                settings: settings,
                isRemoteDirective: true
            )
        )
        XCTAssertEqual(strongOverride.model, GeminiModel.neon.rawValue)
        XCTAssertEqual(strongOverride.thinking, .medium)

        // Persona injects Cross-Device Multi-Step Delegation rule when mesh peers exist
        let prompt = JarvisPersona.buildSystemPrompt(
            settings: settings,
            deviceContext: "Device: Apple Tablet",
            memories: [],
            protocols: [],
            pcLinked: true
        )
        XCTAssertTrue(prompt.contains("Cross-Device Multi-Step Rule"))
        XCTAssertTrue(prompt.contains("action='run_directive'"))
    }

    // MARK: - Release 3 (v5.3.0) Universal 1:1 Cross-Device Parity Tests

    func testV530SemverCuratedLiveToolsAndPersonaThreeTierRouting() throws {
        // Semver checks for v5.3.0
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v5.4.0", currentVersion: "5.3.0"))
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v5.3.1", currentVersion: "5.3.0"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v5.3.0", currentVersion: "5.3.0"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v5.2.4", currentVersion: "5.3.0"))

        // Curated Gemini Live tool list includes v5.3.0 parity tools and respects <= 32 cap
        let curatedNames = GeminiLiveClient.curatedLiveToolNames
        XCTAssertLessThanOrEqual(curatedNames.count, 32)
        XCTAssertTrue(curatedNames.contains("mesh_handoff_media"))
        XCTAssertTrue(curatedNames.contains("mesh_remote_tool"))
        XCTAssertTrue(curatedNames.contains("mesh_list_remote_tools"))
        XCTAssertTrue(curatedNames.contains("mesh_remote_session"))

        var allSpecs: [ToolSpec] = curatedNames.map { (name: String) -> ToolSpec in
            ToolSpec(name: name, description: "Tool \(name)", riskLevel: .safe, params: [])
        }
        for i in 1...8 {
            allSpecs.append(ToolSpec(name: "overflow_tool_\(i)", description: "Overflow \(i)", riskLevel: .safe, params: []))
        }
        let selected = GeminiLiveClient.selectLiveTools(allSpecs)
        XCTAssertLessThanOrEqual(selected.count, 32)
        let selectedNames: [String] = selected.map { (s: ToolSpec) -> String in s.name }
        XCTAssertTrue(selectedNames.contains("mesh_remote_tool"))
        XCTAssertTrue(selectedNames.contains("mesh_list_remote_tools"))
        XCTAssertTrue(selectedNames.contains("mesh_remote_session"))
        XCTAssertTrue(selectedNames.contains("mesh_handoff_media"))
        XCTAssertFalse(selectedNames.contains("overflow_tool_1"))

        // Persona includes 3-tier cross-device routing + 2-phase confirmation handling
        let settings = JarvisSettings()
        XCTAssertFalse(settings.liveClipboardAutoSync)
        XCTAssertFalse(settings.showOverlayCaptions)

        let prompt = JarvisPersona.buildSystemPrompt(
            settings: settings,
            deviceContext: "Device: Apple Tablet",
            memories: [],
            protocols: [],
            pcLinked: true
        )
        XCTAssertTrue(prompt.contains("3-Tier Cross-Device Routing Rule"))
        XCTAssertTrue(prompt.contains("mesh_remote_tool"))
        XCTAssertTrue(prompt.contains("mesh_list_remote_tools"))
        XCTAssertTrue(prompt.contains("mesh_remote_session"))
        XCTAssertTrue(prompt.contains("action='run_directive'"))
        XCTAssertTrue(prompt.contains("CONFIRMATION_REQUIRED"))
        XCTAssertTrue(prompt.contains("confirm_action"))
    }

    func testV530UniversalCallerToolsSpecsAndStubExecution() async throws {
        let suite = "com.jarvis.tests.v530tools.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v530_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v530svc.\(UUID().uuidString)")
        let store = JarvisStore(fileURL: tmp)

        final class CaptureBox: @unchecked Sendable {
            var lastTarget: String = ""
            var lastAction: String = ""
            var lastPayload: [String: Any] = [:]
            var lastSessionAction: String = ""
            var lastSessionTarget: String? = nil
        }
        let box = CaptureBox()

        let ctx = ToolRuntimeContext(
            keychain: keychain,
            store: store,
            settingsProvider: { JarvisSettings() },
            geminiFactory: { GeminiClient(apiKey: "test-key") },
            pcBaseUrlProvider: { "" },
            sharedImageProvider: { nil },
            onReminderChanged: {},
            meshRelayHandler: { target, action, payload in
                box.lastTarget = target
                box.lastAction = action
                box.lastPayload = payload
                return (true, "Relayed \(action) to \(target)")
            },
            isLiveVoice: true,
            remoteSessionHandler: { action, target in
                box.lastSessionAction = action
                box.lastSessionTarget = target
                return (true, "Session \(action) -> \(target ?? "local")")
            }
        )

        // 1. MeshRemoteTool spec & execution
        let remoteTool = MeshRemoteTool()
        XCTAssertEqual(remoteTool.spec.name, "mesh_remote_tool")
        let remoteParams: [String] = remoteTool.spec.params.map { (p: ToolParamSpec) -> String in p.name }
        XCTAssertEqual(remoteParams, ["target_device", "tool_name", "arguments_json", "return_preview"])
        XCTAssertEqual(remoteTool.spec.params.first(where: { $0.name == "target_device" })?.required, true)
        XCTAssertEqual(remoteTool.spec.params.first(where: { $0.name == "tool_name" })?.required, true)

        let remoteRes = await remoteTool.execute(
            args: [
                "target_device": "Workstation",
                "tool_name": "run_powershell",
                "arguments_json": "{\"command\":\"Get-Date\"}",
                "return_preview": true
            ],
            ctx: ctx
        )
        XCTAssertTrue(remoteRes.success)
        XCTAssertEqual(box.lastTarget, "Workstation")
        XCTAssertEqual(box.lastAction, "invoke_tool")
        XCTAssertEqual(box.lastPayload["tool_name"] as? String, "run_powershell")
        XCTAssertEqual((box.lastPayload["arguments"] as? [String: Any])?["command"] as? String, "Get-Date")
        XCTAssertEqual(box.lastPayload["live_caller"] as? Bool, true)
        XCTAssertEqual(box.lastPayload["return_preview"] as? Bool, true)

        let badJsonRes = await remoteTool.execute(
            args: [
                "target_device": "Workstation",
                "tool_name": "run_powershell",
                "arguments_json": "not-json"
            ],
            ctx: ctx
        )
        XCTAssertFalse(badJsonRes.success)

        // 2. MeshListRemoteToolsTool spec & execution
        let listTool = MeshListRemoteToolsTool()
        XCTAssertEqual(listTool.spec.name, "mesh_list_remote_tools")
        let listParams: [String] = listTool.spec.params.map { (p: ToolParamSpec) -> String in p.name }
        XCTAssertEqual(listParams, ["target_device", "filter"])

        let listRes = await listTool.execute(
            args: ["target_device": "Pocket Phone", "filter": "whatsapp"],
            ctx: ctx
        )
        XCTAssertTrue(listRes.success)
        XCTAssertEqual(box.lastTarget, "Pocket Phone")
        XCTAssertEqual(box.lastAction, "list_tools")
        XCTAssertEqual(box.lastPayload["filter"] as? String, "whatsapp")

        // 3. MeshRemoteSessionTool spec & execution
        let sessionTool = MeshRemoteSessionTool()
        XCTAssertEqual(sessionTool.spec.name, "mesh_remote_session")
        let actionEnum = sessionTool.spec.params.first(where: { $0.name == "action" })?.enumValues
        XCTAssertEqual(actionEnum, ["start", "stop", "status"])

        let startMissingTarget = await sessionTool.execute(args: ["action": "start"], ctx: ctx)
        XCTAssertFalse(startMissingTarget.success)

        let startRes = await sessionTool.execute(
            args: ["action": "start", "target_device": "Workstation"],
            ctx: ctx
        )
        XCTAssertTrue(startRes.success)
        XCTAssertEqual(box.lastSessionAction, "start")
        XCTAssertEqual(box.lastSessionTarget, "Workstation")

        let stopRes = await sessionTool.execute(args: ["action": "stop"], ctx: ctx)
        XCTAssertTrue(stopRes.success)
        XCTAssertEqual(box.lastSessionAction, "stop")
        XCTAssertNil(box.lastSessionTarget)
    }

    func testV530RemoteSessionExitPhrasesToolFormattingAndModelOverride() throws {
        // Bilingual quick-exit phrases for Remote Control Mode
        XCTAssertTrue(JarvisOrchestrator.isRemoteSessionExitPhrase("stop controlling"))
        XCTAssertTrue(JarvisOrchestrator.isRemoteSessionExitPhrase("Hey Jarvis, switch back to this iPad!"))
        XCTAssertTrue(JarvisOrchestrator.isRemoteSessionExitPhrase("exit remote"))
        XCTAssertTrue(JarvisOrchestrator.isRemoteSessionExitPhrase("zurück zu diesem Gerät"))
        XCTAssertTrue(JarvisOrchestrator.isRemoteSessionExitPhrase("Bitte Fernsteuerung beenden."))
        XCTAssertFalse(JarvisOrchestrator.isRemoteSessionExitPhrase("Open Chrome on my PC"))
        XCTAssertFalse(JarvisOrchestrator.isRemoteSessionExitPhrase("Wie ist das Wetter heute?"))

        // Local tool list formatting & keyword filtering
        let sampleSpecs: [ToolSpec] = [
            ToolSpec(name: "get_calendar_events", description: "Reads Apple Calendar events.", riskLevel: .safe, params: [
                ToolParamSpec("days", "integer", "Number of days", required: false)
            ]),
            ToolSpec(name: "mesh_remote_tool", description: "Invokes a remote mesh tool.", riskLevel: .safe, params: [
                ToolParamSpec("target_device", "string", "Target peer", required: true),
                ToolParamSpec("tool_name", "string", "Tool name", required: true)
            ])
        ]
        let (allFormatted, allArr) = JarvisOrchestrator.formatLocalTools(
            specs: sampleSpecs,
            deviceName: "Studio Tablet",
            platform: "ipados",
            filter: nil
        )
        XCTAssertEqual(allArr.count, 2)
        XCTAssertTrue(allFormatted.contains("get_calendar_events"))
        XCTAssertTrue(allFormatted.contains("mesh_remote_tool(target_device*, tool_name*)"))

        let (calFormatted, calArr) = JarvisOrchestrator.formatLocalTools(
            specs: sampleSpecs,
            deviceName: "Studio Tablet",
            platform: "ipados",
            filter: "calendar"
        )
        XCTAssertEqual(calArr.count, 1)
        XCTAssertTrue(calFormatted.contains("get_calendar_events"))
        XCTAssertFalse(calFormatted.contains("mesh_remote_tool"))

        // Remote directive model override preserves Flash-Lite -> Hydrogen LOW upgrade
        var settings = JarvisSettings()
        settings.provider = .gemini
        settings.geminiModel = GeminiModel.flashLite35.rawValue
        let overrideInfo = try XCTUnwrap(
            JarvisOrchestrator.resolvedTurnModelOverride(
                text: "Check my reminders for tomorrow",
                settings: settings,
                isRemoteDirective: true
            )
        )
        XCTAssertEqual(overrideInfo.model, GeminiModel.hydrogen.rawValue)
        XCTAssertEqual(overrideInfo.thinking, .low)
    }

    // MARK: - v5.3.1 Natural Self-Ending Conversations & Independent EN/DE Voices Tests

    func testV531BilingualConversationEndingPhraseClassifier() {
        // Positive EN standalone wrap-ups, gratitude & farewells (with optional wrappers & punctuation)
        let positiveEn: [String] = [
            "that's it",
            "thats it",
            "That is it.",
            "That's all, Jarvis!",
            "thats all",
            "that is all",
            "Thank you",
            "Thanks!",
            "Hey Jarvis, thank you very much",
            "Thanks a lot",
            "Many thanks",
            "I'm good",
            "im good",
            "Thanks, I'm good",
            "All good",
            "All set",
            "All set, Jarvis!",
            "I'm done",
            "We're done",
            "Nothing else",
            "No thanks",
            "No thank you",
            "Never mind",
            "nevermind",
            "You can stop",
            "Dismiss",
            "Standby",
            "Go to standby",
            "Goodbye",
            "Bye",
            "Bye bye",
            "See you",
            "Good night",
            "Goodnight",
            "Cheers",
            "Ok, thanks, that's all, Jarvis"
        ]
        for phrase in positiveEn {
            XCTAssertTrue(
                LanguageDetector.isConversationEndingPhrase(phrase),
                "Expected EN closing phrase to match: \(phrase)"
            )
        }

        // Positive DE standalone wrap-ups, gratitude & farewells
        let positiveDe: [String] = [
            "Danke",
            "Danke sehr!",
            "Vielen Dank, Jarvis",
            "Dankeschön",
            "Dankeschoen",
            "Das war's",
            "Das wars.",
            "Das ist alles",
            "Das reicht",
            "Reicht",
            "Reicht schon",
            "Fertig",
            "Ich bin fertig",
            "Alles klar",
            "Alles klar, Jarvis",
            "Alles klar, danke",
            "Alles gut",
            "Passt",
            "Passt schon",
            "Nichts weiter",
            "Sonst nichts",
            "Nein danke",
            "Schon gut",
            "Egal",
            "Vergiss es",
            "Tschüss",
            "Tschuess",
            "Tschau",
            "Ciao",
            "Auf Wiedersehen",
            "Bis dann",
            "Bis später",
            "Bis spaeter",
            "Gute Nacht",
            "Okay, danke, das war's"
        ]
        for phrase in positiveDe {
            XCTAssertTrue(
                LanguageDetector.isConversationEndingPhrase(phrase),
                "Expected DE closing phrase to match: \(phrase)"
            )
        }

        // Negative guards: empty, questions, bare wake/wrapper, > 7 words, follow-up requests
        let negativeCases: [String] = [
            "",
            "   ",
            "Hey Jarvis",
            "Jarvis",
            "Okay",
            "Ok Jarvis",
            "Thanks, what time is it?",
            "Danke?",
            "Thanks and open Spotify",
            "Thanks, also check the weather",
            "Thanks, now play jazz",
            "Thanks, open Safari",
            "Thanks, play music",
            "Thanks, search for coffee shops",
            "Thanks, set a timer for five minutes",
            "Thanks, send a message to Alex",
            "Thanks, turn off the lights",
            "Danke und mach das Licht aus",
            "Danke, noch eine Frage",
            "Alles klar, öffne Safari",
            "Alles klar, oeffne Safari",
            "Danke, spiele Musik",
            "Danke, suche nach dem Wetter",
            "Danke, stelle einen Wecker",
            "Danke, sende eine Nachricht",
            "Danke, mach das Licht an",
            "Danke, schalte die Heizung aus",
            "Thank you very much for helping me review all my calendar events today"
        ]
        for phrase in negativeCases {
            XCTAssertFalse(
                LanguageDetector.isConversationEndingPhrase(phrase),
                "Expected non-closing / follow-up phrase to be rejected: \(phrase)"
            )
        }
    }

    func testV531EndConversationToolLiveCurationAndPersona() async throws {
        let suite = "com.jarvis.tests.v531end.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v531_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v531svc.\(UUID().uuidString)")
        let store = JarvisStore(fileURL: tmp)

        final class CallbackBox: @unchecked Sendable {
            private let lock = NSLock()
            private var fired = false
            func mark() {
                lock.lock()
                defer { lock.unlock() }
                fired = true
            }
            func wasFired() -> Bool {
                lock.lock()
                defer { lock.unlock() }
                return fired
            }
        }
        let box = CallbackBox()

        let ctx = ToolRuntimeContext(
            keychain: keychain,
            store: store,
            settingsProvider: { JarvisSettings() },
            geminiFactory: { GeminiClient(apiKey: "test-key") },
            pcBaseUrlProvider: { "" },
            sharedImageProvider: { nil },
            onReminderChanged: {},
            onEndConversationRequested: {
                box.mark()
            }
        )

        let endTool = EndConversationTool()
        XCTAssertEqual(endTool.spec.name, "end_conversation")
        XCTAssertEqual(endTool.spec.riskLevel, .safe)
        XCTAssertEqual(endTool.spec.params.first?.name, "farewell_reason")
        XCTAssertEqual(endTool.spec.params.first?.required, false)

        let res = await endTool.execute(args: ["farewell_reason": "user_thanked"], ctx: ctx)
        XCTAssertTrue(res.success)
        XCTAssertTrue(box.wasFired())
        XCTAssertTrue(res.message.lowercased().contains("sign-off"))

        // Curated Gemini Live tool list includes end_conversation and respects <= 32 cap
        let curatedNames = GeminiLiveClient.curatedLiveToolNames
        XCTAssertTrue(curatedNames.contains("end_conversation"))
        XCTAssertLessThanOrEqual(curatedNames.count, 32)

        var allSpecs: [ToolSpec] = curatedNames.map { (name: String) -> ToolSpec in
            ToolSpec(name: name, description: "Tool \(name)", riskLevel: .safe, params: [])
        }
        for i in 1...6 {
            allSpecs.append(ToolSpec(name: "extra_tool_\(i)", description: "Extra \(i)", riskLevel: .safe, params: []))
        }
        let selected = GeminiLiveClient.selectLiveTools(allSpecs)
        XCTAssertLessThanOrEqual(selected.count, 32)
        let selectedNames: [String] = selected.map { (spec: ToolSpec) -> String in spec.name }
        XCTAssertTrue(selectedNames.contains("end_conversation"))
        XCTAssertFalse(selectedNames.contains("extra_tool_1"))

        // Persona Operating Doctrine instructs calling end_conversation
        let prompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: Apple Tablet",
            memories: [],
            protocols: []
        )
        XCTAssertTrue(prompt.contains("end_conversation"))
    }

    func testV531UnifiedVoicesDualBilingualRoutingSyncAndSemver() throws {
        // All 6 unified Gemini Neural Voices
        XCTAssertEqual(VoiceProfile.allCases.count, 6)
        let rawValues: [String] = VoiceProfile.allCases.map { (v: VoiceProfile) -> String in v.rawValue }
        XCTAssertEqual(rawValues, ["CHARON", "FENRIR", "ORUS", "PUCK", "ALNILAM", "ENCELADUS"])
        XCTAssertEqual(VoiceProfile.alnilam.geminiVoiceName, "Alnilam")
        XCTAssertEqual(VoiceProfile.enceladus.geminiVoiceName, "Enceladus")
        XCTAssertEqual(VoiceProfile.fromWire("enceladus"), .enceladus)
        XCTAssertEqual(VoiceProfile.fromWire("ALNILAM"), .alnilam)

        // Independent EN & DE voice resolution and distinct-voice Live bypass detection
        var settings = JarvisSettings()
        XCTAssertFalse(settings.liveClipboardAutoSync)
        XCTAssertFalse(settings.showOverlayCaptions)
        XCTAssertEqual(settings.languageMode, .bilingualEnDe)
        XCTAssertEqual(settings.resolveVoice(for: .english), .charon)
        XCTAssertEqual(settings.resolveVoice(for: .german), .charon)
        XCTAssertFalse(settings.hasDistinctBilingualVoices)

        settings.voiceProfileEn = .charon
        settings.voiceProfileDe = .fenrir
        XCTAssertEqual(settings.resolveVoice(for: .english), .charon)
        XCTAssertEqual(settings.resolveVoice(for: .german), .fenrir)
        XCTAssertTrue(settings.hasDistinctBilingualVoices)

        settings.languageMode = .englishOnly
        XCTAssertFalse(settings.hasDistinctBilingualVoices)
        settings.languageMode = .germanOnly
        XCTAssertFalse(settings.hasDistinctBilingualVoices)
        settings.languageMode = .bilingualEnDe
        settings.voiceProfileEn = .enceladus
        settings.voiceProfileDe = .enceladus
        XCTAssertFalse(settings.hasDistinctBilingualVoices)

        // Backward-compatible JSON decode defaults missing voiceProfileEn/De to legacy voiceProfile
        let legacyJson = Data("{\"voiceProfile\":\"ORUS\",\"languageMode\":\"BILINGUAL_EN_DE\"}".utf8)
        let decodedLegacy = try JSONDecoder().decode(JarvisSettings.self, from: legacyJson)
        XCTAssertEqual(decodedLegacy.voiceProfile, .orus)
        XCTAssertEqual(decodedLegacy.voiceProfileEn, .orus)
        XCTAssertEqual(decodedLegacy.voiceProfileDe, .orus)
        XCTAssertFalse(decodedLegacy.hasDistinctBilingualVoices)
        XCTAssertFalse(decodedLegacy.liveClipboardAutoSync)
        XCTAssertFalse(decodedLegacy.showOverlayCaptions)

        // Modern JSON decode preserves independent EN & DE voices
        let modernJson = Data("{\"voiceProfile\":\"CHARON\",\"voiceProfileEn\":\"ALNILAM\",\"voiceProfileDe\":\"ENCELADUS\",\"languageMode\":\"BILINGUAL_EN_DE\"}".utf8)
        let decodedModern = try JSONDecoder().decode(JarvisSettings.self, from: modernJson)
        XCTAssertEqual(decodedModern.voiceProfileEn, .alnilam)
        XCTAssertEqual(decodedModern.voiceProfileDe, .enceladus)
        XCTAssertEqual(decodedModern.resolveVoice(for: .english), .alnilam)
        XCTAssertEqual(decodedModern.resolveVoice(for: .german), .enceladus)
        XCTAssertTrue(decodedModern.hasDistinctBilingualVoices)

        // Encrypted mesh_global_config syncs voice_profile_en & voice_profile_de
        let suite = "com.jarvis.tests.v531gc.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v531gcsvc.\(UUID().uuidString)")
        let meshSecret = KeychainStore.randomBase64Url(byteCount: 32)

        var syncCfg = JarvisSettings()
        syncCfg.languageMode = .bilingualEnDe
        syncCfg.voiceProfile = .alnilam
        syncCfg.voiceProfileEn = .alnilam
        syncCfg.voiceProfileDe = .enceladus

        let encrypted = try CryptoBootstrap.encryptGlobalConfig(
            meshSecret: meshSecret,
            settings: syncCfg,
            keychain: keychain,
            updatedAtMs: 1_765_500_000_000
        )
        let decrypted = try CryptoBootstrap.decryptGlobalConfig(meshSecret: meshSecret, config: encrypted)
        XCTAssertEqual(decrypted["voice_profile"] as? String, VoiceProfile.alnilam.rawValue)
        XCTAssertEqual(decrypted["voice_profile_en"] as? String, VoiceProfile.alnilam.rawValue)
        XCTAssertEqual(decrypted["voice_profile_de"] as? String, VoiceProfile.enceladus.rawValue)

        // Apply encrypted global config via PcLinkClient on a clean receiver
        let rxSuite = "com.jarvis.tests.v531rx.\(UUID().uuidString)"
        let rxUd = try XCTUnwrap(UserDefaults(suiteName: rxSuite))
        defer { rxUd.removePersistentDomain(forName: rxSuite) }
        let rxTmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v531rx_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: rxTmp) }
        let rxKeychain = KeychainStore(defaults: rxUd, serviceName: "com.jarvis.tests.v531rxsvc.\(UUID().uuidString)")
        rxKeychain.setSecret(.meshSecret, value: meshSecret)
        let rxStore = JarvisStore(fileURL: rxTmp)
        let rxClient = PcLinkClient(keychain: rxKeychain, store: rxStore, soundFX: StarkSoundEffects(isEnabled: { false }))
        rxClient.applyRemoteGlobalConfig(encrypted)
        let applied = rxKeychain.loadSettings()
        XCTAssertEqual(applied.voiceProfileEn, .alnilam)
        XCTAssertEqual(applied.voiceProfileDe, .enceladus)
        XCTAssertTrue(applied.hasDistinctBilingualVoices)

        // Semver checks for v5.5.0
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v5.6.0", currentVersion: "5.5.0"))
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v5.5.1", currentVersion: "5.5.0"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v5.5.0", currentVersion: "5.5.0"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v5.4.0", currentVersion: "5.5.0"))
    }

    // MARK: - v5.3.2 British RP & Hochdeutsch Accent LanguageCode Locks

    func testV532BritishRpAndHochdeutschLanguageCodeLocks() throws {
        // 1. Gemini Live: gemini-4-live / gemini-3.8-live include languageCode; gemini-2.5-* omits it (avoids WS 1007)
        let liveEnPayload = GeminiLiveClient.buildSetupPayload(
            model: "gemini-4-live",
            systemPrompt: "Hi",
            voiceName: "Alnilam",
            tools: [],
            languageCode: "en-GB"
        )
        let liveEnSetup = try XCTUnwrap(liveEnPayload["setup"] as? [String: Any])
        let liveEnGen = try XCTUnwrap(liveEnSetup["generationConfig"] as? [String: Any])
        let liveEnSpeech = try XCTUnwrap(liveEnGen["speechConfig"] as? [String: Any])
        XCTAssertEqual(liveEnSpeech["languageCode"] as? String, "en-GB")

        let liveDePayload = GeminiLiveClient.buildSetupPayload(
            model: "gemini-3.8-live",
            systemPrompt: "Hallo",
            voiceName: "Puck",
            tools: [],
            languageCode: "de-DE"
        )
        let liveDeSetup = try XCTUnwrap(liveDePayload["setup"] as? [String: Any])
        let liveDeGen = try XCTUnwrap(liveDeSetup["generationConfig"] as? [String: Any])
        let liveDeSpeech = try XCTUnwrap(liveDeGen["speechConfig"] as? [String: Any])
        XCTAssertEqual(liveDeSpeech["languageCode"] as? String, "de-DE")

        let live25Payload = GeminiLiveClient.buildSetupPayload(
            model: "gemini-2.5-flash-native-audio-preview-12-2025",
            systemPrompt: "Hi",
            voiceName: "Charon",
            tools: [],
            languageCode: "en-GB"
        )
        let live25Setup = try XCTUnwrap(live25Payload["setup"] as? [String: Any])
        let live25Gen = try XCTUnwrap(live25Setup["generationConfig"] as? [String: Any])
        let live25Speech = try XCTUnwrap(live25Gen["speechConfig"] as? [String: Any])
        XCTAssertNil(live25Speech["languageCode"])

        // 2. Gemini TTS: gemini-3.8 / 3.1 / 4 include languageCode + RP/Hochdeutsch style; 2.5 omits languageCode
        let ttsEn = GeminiTTSClient.buildPayload(
            model: "gemini-3.8-flash-lite-tts",
            text: "All systems nominal, Sir.",
            voiceName: "Charon",
            language: .english
        )
        let ttsEnGen = try XCTUnwrap(ttsEn["generationConfig"] as? [String: Any])
        let ttsEnSpeech = try XCTUnwrap(ttsEnGen["speechConfig"] as? [String: Any])
        XCTAssertEqual(ttsEnSpeech["languageCode"] as? String, "en-GB")
        let ttsEnContents = try XCTUnwrap(ttsEn["contents"] as? [[String: Any]])
        let ttsEnParts = try XCTUnwrap(ttsEnContents.first?["parts"] as? [[String: Any]])
        let ttsEnMeta = try XCTUnwrap(ttsEnParts.first?["speechMetadata"] as? [String: Any])
        let ttsEnStyle = try XCTUnwrap(ttsEnMeta["style"] as? String)
        XCTAssertTrue(ttsEnStyle.contains("British") && ttsEnStyle.contains("Received Pronunciation"))

        let ttsDe = GeminiTTSClient.buildPayload(
            model: "gemini-3.8-flash-tts",
            text: "Alle Systeme online, Sir.",
            voiceName: "Puck",
            language: .german
        )
        let ttsDeGen = try XCTUnwrap(ttsDe["generationConfig"] as? [String: Any])
        let ttsDeSpeech = try XCTUnwrap(ttsDeGen["speechConfig"] as? [String: Any])
        XCTAssertEqual(ttsDeSpeech["languageCode"] as? String, "de-DE")

        let tts31 = GeminiTTSClient.buildPayload(
            model: "gemini-3.1-flash-tts-preview",
            text: "Right away, Sir.",
            voiceName: "Alnilam",
            language: .english
        )
        let tts31Gen = try XCTUnwrap(tts31["generationConfig"] as? [String: Any])
        let tts31Speech = try XCTUnwrap(tts31Gen["speechConfig"] as? [String: Any])
        XCTAssertEqual(tts31Speech["languageCode"] as? String, "en-GB")

        let tts25 = GeminiTTSClient.buildPayload(
            model: "gemini-2.5-flash-preview-tts",
            text: "Right away, Sir.",
            voiceName: "Charon",
            language: .english
        )
        let tts25Gen = try XCTUnwrap(tts25["generationConfig"] as? [String: Any])
        let tts25Speech = try XCTUnwrap(tts25Gen["speechConfig"] as? [String: Any])
        XCTAssertNil(tts25Speech["languageCode"])

        // 3. Persona prompt includes explicit London British RP & Hochdeutsch vocal accent rules
        var enCfg = JarvisSettings()
        enCfg.languageMode = .englishOnly
        let enPrompt = JarvisPersona.buildSystemPrompt(
            settings: enCfg,
            deviceContext: "iPad · 90%",
            memories: [],
            protocols: [],
            forLiveAudio: true
        )
        XCTAssertTrue(enPrompt.contains("Received Pronunciation") && enPrompt.contains("British"))
    }

    // MARK: - v5.4.0 Over-System / Over-App AI Visualisations Tests

    func testV540VisualOverlayPresetsStoreToolsAndLiveCuration() async throws {
        // 1. All 9 VisualOverlayPreset wire values, aliases & isScreenAnnotation flags
        let wireValues: [String] = VisualOverlayPreset.allCases.map { (preset: VisualOverlayPreset) -> String in
            preset.rawValue
        }
        XCTAssertEqual(
            wireValues,
            ["timeline", "bullet_points", "highlight", "circle", "callout", "steps", "stats", "custom", "draw"]
        )
        XCTAssertFalse(VisualOverlayPreset.timeline.isScreenAnnotation)
        XCTAssertFalse(VisualOverlayPreset.bulletPoints.isScreenAnnotation)
        XCTAssertFalse(VisualOverlayPreset.steps.isScreenAnnotation)
        XCTAssertFalse(VisualOverlayPreset.stats.isScreenAnnotation)
        XCTAssertTrue(VisualOverlayPreset.highlight.isScreenAnnotation)
        XCTAssertTrue(VisualOverlayPreset.circle.isScreenAnnotation)
        XCTAssertTrue(VisualOverlayPreset.callout.isScreenAnnotation)

        XCTAssertEqual(VisualOverlayPreset.fromWire("timeline"), .timeline)
        XCTAssertEqual(VisualOverlayPreset.fromWire("bullet_points"), .bulletPoints)
        XCTAssertEqual(VisualOverlayPreset.fromWire("bullets"), .bulletPoints)
        XCTAssertEqual(VisualOverlayPreset.fromWire("highlight"), .highlight)
        XCTAssertEqual(VisualOverlayPreset.fromWire("circle"), .circle)
        XCTAssertEqual(VisualOverlayPreset.fromWire("callout"), .callout)
        XCTAssertEqual(VisualOverlayPreset.fromWire("steps"), .steps)
        XCTAssertEqual(VisualOverlayPreset.fromWire("stats"), .stats)

        // 2. VisualOverlayParser.parseItems (JSON timeline, JSON stats & plain-text bullet points)
        let timelineJson = """
        [
            {"time":"09:00","title":"Standup","detail":"Engineering sync","status":"done"},
            {"time":"11:30","title":"Launch Review","detail":"Final checks","status":"active"},
            {"time":"15:00","title":"Release","status":"pending"}
        ]
        """
        let timelineItems = VisualOverlayParser.parseItems(preset: .timeline, raw: timelineJson)
        XCTAssertEqual(timelineItems.count, 3)
        XCTAssertEqual(timelineItems[0].time, "09:00")
        XCTAssertEqual(timelineItems[0].title, "Standup")
        XCTAssertEqual(timelineItems[0].detail, "Engineering sync")
        XCTAssertEqual(timelineItems[0].status, "done")
        XCTAssertTrue(timelineItems[0].done)
        XCTAssertEqual(timelineItems[1].status, "active")
        XCTAssertFalse(timelineItems[1].done)

        let statsJson = """
        [
            {"label":"Live Latency","value":"0.39s","note":"Gemini 4 Live"},
            {"label":"Mesh Peers","value":"3 online","note":"LAN + Tailscale"}
        ]
        """
        let statItems = VisualOverlayParser.parseItems(preset: .stats, raw: statsJson)
        XCTAssertEqual(statItems.count, 2)
        XCTAssertEqual(statItems[0].title, "Live Latency")
        XCTAssertEqual(statItems[0].value, "0.39s")
        XCTAssertEqual(statItems[0].detail, "Gemini 4 Live")
        XCTAssertEqual(statItems[1].title, "Mesh Peers")
        XCTAssertEqual(statItems[1].value, "3 online")

        let plainBullets = "- Verify macOS Xcode 16 CI\n- Confirm Android overlay\n• Ship v5.4.0"
        let bulletItems = VisualOverlayParser.parseItems(preset: .bulletPoints, raw: plainBullets)
        XCTAssertEqual(bulletItems.count, 3)
        XCTAssertEqual(bulletItems[0].title, "Verify macOS Xcode 16 CI")
        XCTAssertEqual(bulletItems[1].title, "Confirm Android overlay")
        XCTAssertEqual(bulletItems[2].title, "Ship v5.4.0")

        // 3. VisualOverlayParser.parseVisionBox (Gemini Vision box_2d [ymin, xmin, ymax, xmax] -> 0..1)
        let visionRaw = """
        ```json
        {"found": true, "box_2d": [200, 300, 450, 700], "label": "Export button", "reason": "Top-right toolbar"}
        ```
        """
        let parsedBox = try XCTUnwrap(VisualOverlayParser.parseVisionBox(raw: visionRaw))
        XCTAssertTrue(parsedBox.found)
        XCTAssertEqual(parsedBox.top01, 0.20, accuracy: 0.001)
        XCTAssertEqual(parsedBox.left01, 0.30, accuracy: 0.001)
        XCTAssertEqual(parsedBox.bottom01, 0.45, accuracy: 0.001)
        XCTAssertEqual(parsedBox.right01, 0.70, accuracy: 0.001)
        XCTAssertEqual(parsedBox.label, "Export button")
        XCTAssertEqual(parsedBox.reason, "Top-right toolbar")

        let notFoundBox = try XCTUnwrap(
            VisualOverlayParser.parseVisionBox(raw: "{\"found\": false, \"label\": \"\", \"reason\": \"Off screen\"}")
        )
        XCTAssertFalse(notFoundBox.found)
        XCTAssertEqual(notFoundBox.reason, "Off screen")

        // 4. VisualOverlayStore show(replace: true), stacking (replace: false), dismiss(id:) & clearAll()
        let overlayStore = await VisualOverlayStore()
        let itemA = VisualOverlayItem(id: "vis_a", preset: .timeline, title: "Morning Plan", durationSec: 0)
        let itemB = VisualOverlayItem(id: "vis_b", preset: .circle, title: "Export", durationSec: 0)
        let itemC = VisualOverlayItem(id: "vis_c", preset: .stats, title: "Telemetry", durationSec: 0)

        await overlayStore.show(itemA, replace: true)
        var snapshot = await overlayStore.activeOverlays
        XCTAssertEqual(snapshot.map { (o: VisualOverlayItem) -> String in o.id }, ["vis_a"])

        await overlayStore.show(itemB, replace: false)
        snapshot = await overlayStore.activeOverlays
        XCTAssertEqual(snapshot.map { (o: VisualOverlayItem) -> String in o.id }, ["vis_a", "vis_b"])

        await overlayStore.dismiss(id: "vis_a")
        snapshot = await overlayStore.activeOverlays
        XCTAssertEqual(snapshot.map { (o: VisualOverlayItem) -> String in o.id }, ["vis_b"])

        await overlayStore.show(itemC, replace: true)
        snapshot = await overlayStore.activeOverlays
        XCTAssertEqual(snapshot.map { (o: VisualOverlayItem) -> String in o.id }, ["vis_c"])

        await overlayStore.clearAll()
        snapshot = await overlayStore.activeOverlays
        XCTAssertTrue(snapshot.isEmpty)

        // 5. ShowVisualOverlayTool & DismissVisualOverlayTool end-to-end execution
        let suite = "com.jarvis.tests.v540vis.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v540_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v540svc.\(UUID().uuidString)")
        let jarvisStore = JarvisStore(fileURL: tmp)
        let ctx = ToolRuntimeContext(
            keychain: keychain,
            store: jarvisStore,
            settingsProvider: { JarvisSettings() },
            geminiFactory: { GeminiClient(apiKey: "test-key") },
            pcBaseUrlProvider: { "" },
            sharedImageProvider: { nil },
            onReminderChanged: {}
        )

        let showTool = ShowVisualOverlayTool(store: overlayStore)
        let dismissTool = DismissVisualOverlayTool(store: overlayStore)
        XCTAssertEqual(showTool.spec.name, "show_visual_overlay")
        XCTAssertEqual(showTool.spec.riskLevel, .safe)
        XCTAssertEqual(showTool.spec.params.first(where: { $0.name == "preset" })?.required, true)
        XCTAssertEqual(dismissTool.spec.name, "dismiss_visual_overlay")
        XCTAssertEqual(dismissTool.spec.riskLevel, .safe)

        let showCardRes = await showTool.execute(
            args: [
                "preset": "timeline",
                "title": "Mission Timeline",
                "items_json": timelineJson,
                "position": "top_right",
                "accent_color": "cyan",
                "duration_sec": 0
            ],
            ctx: ctx
        )
        XCTAssertTrue(showCardRes.success)
        XCTAssertTrue(showCardRes.message.contains("overlay_id="))

        let stackedCircleRes = await showTool.execute(
            args: [
                "preset": "circle",
                "title": "Primary CTA",
                "x": 500,
                "y": 400,
                "width": 200,
                "height": 120,
                "duration_sec": 0,
                "replace": false
            ],
            ctx: ctx
        )
        XCTAssertTrue(stackedCircleRes.success)

        let activeAfterShow = await overlayStore.activeOverlays
        XCTAssertEqual(activeAfterShow.count, 2)
        XCTAssertEqual(activeAfterShow[0].preset, .timeline)
        XCTAssertEqual(activeAfterShow[0].items.count, 3)
        XCTAssertEqual(activeAfterShow[0].accentColor, "cyan")
        XCTAssertEqual(activeAfterShow[1].preset, .circle)
        XCTAssertEqual(activeAfterShow[1].left01, 0.40, accuracy: 0.001)
        XCTAssertEqual(activeAfterShow[1].right01, 0.60, accuracy: 0.001)
        XCTAssertEqual(activeAfterShow[1].top01, 0.34, accuracy: 0.001)
        XCTAssertEqual(activeAfterShow[1].bottom01, 0.46, accuracy: 0.001)

        let dismissOneRes = await dismissTool.execute(
            args: ["overlay_id": activeAfterShow[0].id],
            ctx: ctx
        )
        XCTAssertTrue(dismissOneRes.success)
        let afterDismissOne = await overlayStore.activeOverlays
        XCTAssertEqual(afterDismissOne.count, 1)
        XCTAssertEqual(afterDismissOne[0].preset, .circle)

        let dismissAllRes = await dismissTool.execute(args: [:], ctx: ctx)
        XCTAssertTrue(dismissAllRes.success)
        let afterDismissAll = await overlayStore.activeOverlays
        XCTAssertTrue(afterDismissAll.isEmpty)

        // 6. GeminiLiveClient.curateToolsForLive prioritizes show_visual_overlay & dismiss_visual_overlay within <= 32 cap
        let curatedNames = GeminiLiveClient.curatedLiveToolNames
        XCTAssertTrue(curatedNames.contains("show_visual_overlay"))
        XCTAssertTrue(curatedNames.contains("dismiss_visual_overlay"))
        XCTAssertLessThanOrEqual(curatedNames.count, 32)

        var allSpecs: [ToolSpec] = curatedNames.map { (name: String) -> ToolSpec in
            ToolSpec(name: name, description: "Tool \(name)", riskLevel: .safe, params: [])
        }
        for idx in 1...6 {
            allSpecs.append(ToolSpec(name: "overflow_visual_\(idx)", description: "Overflow \(idx)", riskLevel: .safe, params: []))
        }
        let liveSelected = GeminiLiveClient.curateToolsForLive(allSpecs)
        XCTAssertLessThanOrEqual(liveSelected.count, 32)
        let liveSelectedNames: [String] = liveSelected.map { (spec: ToolSpec) -> String in spec.name }
        XCTAssertTrue(liveSelectedNames.contains("show_visual_overlay"))
        XCTAssertTrue(liveSelectedNames.contains("dismiss_visual_overlay"))
        XCTAssertFalse(liveSelectedNames.contains("overflow_visual_1"))

        // 7. JarvisPersona includes show_visual_overlay & dismiss_visual_overlay doctrine
        let personaPrompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: [],
            pcLinked: true
        )
        XCTAssertTrue(personaPrompt.contains("show_visual_overlay"))
        XCTAssertTrue(personaPrompt.contains("dismiss_visual_overlay"))
    }

    // MARK: - v5.5.0 Self-Made Custom Visualisations & Direct Over-Screen Drawing Tests

    func testV550CustomSelfMadeVisualsAndDrawOnScreen() async throws {
        // 1. VisualOverlayPreset.custom & .draw wire mapping, flags & badges
        XCTAssertEqual(VisualOverlayPreset.custom.rawValue, "custom")
        XCTAssertEqual(VisualOverlayPreset.draw.rawValue, "draw")
        XCTAssertFalse(VisualOverlayPreset.custom.isScreenAnnotation)
        XCTAssertTrue(VisualOverlayPreset.draw.isScreenAnnotation)
        XCTAssertEqual(VisualOverlayPreset.custom.badgeLabel, "CUSTOM HUD")
        XCTAssertEqual(VisualOverlayPreset.draw.badgeLabel, "DRAWING")

        for alias in ["custom", "html", "svg", "diagram", "chart", "widget"] {
            XCTAssertEqual(VisualOverlayPreset.fromWire(alias), .custom, "Expected \(alias) -> .custom")
        }
        for alias in ["draw", "sketch", "annotate", "doodle", "freehand"] {
            XCTAssertEqual(VisualOverlayPreset.fromWire(alias), .draw, "Expected \(alias) -> .draw")
        }

        // 2. VisualOverlayParser.parseDrawShapes across all 7 primitives + wrapper + code fences + target preservation
        let wrappedShapesJson = """
        ```json
        {
          "shapes": [
            {"type":"freehand","points":[[100,200],[300,250],[500,150]],"color":"#52D6FC","stroke_width":4,"smooth":true,"closed":false,"label":"Trajectory"},
            {"type":"arrow","x1":150,"y1":300,"x2":750,"y2":450,"curve":0.25,"color":"amber","from_target":"Input Box","to_target":"Submit Button","label":"Flow"},
            {"type":"line","x1":0.1,"y1":0.8,"x2":0.9,"y2":0.8,"dashed":true,"color":"emerald"},
            {"type":"rect","box_2d":[200,300,450,700],"fill":true,"corner_radius":12,"target":"Export Panel","label":"Export"},
            {"type":"circle","box_2d":[100,200,300,400],"color":"red","fill":false,"target":"Alert Icon"},
            {"type":"text","x":500,"y":120,"text":"Primary Target","badge":true,"text_size":16,"color":"white"},
            {"type":"svg_path","svg_path":"M 100 100 L 400 100 Q 500 200 400 300 Z","color":"cyan","stroke_width":3.5}
          ]
        }
        ```
        """
        let shapes = VisualOverlayParser.parseDrawShapes(raw: wrappedShapesJson)
        XCTAssertEqual(shapes.count, 7)

        // freehand
        XCTAssertEqual(shapes[0].type, "freehand")
        XCTAssertEqual(shapes[0].points.count, 3)
        XCTAssertEqual(shapes[0].points[0].x, 0.10, accuracy: 0.001)
        XCTAssertEqual(shapes[0].points[0].y, 0.20, accuracy: 0.001)
        XCTAssertEqual(shapes[0].points[2].x, 0.50, accuracy: 0.001)
        XCTAssertEqual(shapes[0].color, "#52D6FC")
        XCTAssertEqual(shapes[0].strokeWidth, 4.0, accuracy: 0.001)
        XCTAssertTrue(shapes[0].smooth)
        XCTAssertFalse(shapes[0].closed)
        XCTAssertEqual(shapes[0].label, "Trajectory")

        // arrow
        XCTAssertEqual(shapes[1].type, "arrow")
        XCTAssertEqual(shapes[1].x1, 0.15, accuracy: 0.001)
        XCTAssertEqual(shapes[1].y1, 0.30, accuracy: 0.001)
        XCTAssertEqual(shapes[1].x2, 0.75, accuracy: 0.001)
        XCTAssertEqual(shapes[1].y2, 0.45, accuracy: 0.001)
        XCTAssertEqual(shapes[1].curve, 0.25, accuracy: 0.001)
        XCTAssertEqual(shapes[1].fromTarget, "Input Box")
        XCTAssertEqual(shapes[1].toTarget, "Submit Button")

        // line (0..1 normalized coordinates preserved)
        XCTAssertEqual(shapes[2].type, "line")
        XCTAssertEqual(shapes[2].x1, 0.10, accuracy: 0.001)
        XCTAssertEqual(shapes[2].y1, 0.80, accuracy: 0.001)
        XCTAssertEqual(shapes[2].x2, 0.90, accuracy: 0.001)
        XCTAssertTrue(shapes[2].dashed)

        // rect with box_2d [ymin, xmin, ymax, xmax] + target
        XCTAssertEqual(shapes[3].type, "rect")
        XCTAssertEqual(shapes[3].x1, 0.30, accuracy: 0.001)
        XCTAssertEqual(shapes[3].y1, 0.20, accuracy: 0.001)
        XCTAssertEqual(shapes[3].x2, 0.70, accuracy: 0.001)
        XCTAssertEqual(shapes[3].y2, 0.45, accuracy: 0.001)
        XCTAssertTrue(shapes[3].fill)
        XCTAssertEqual(shapes[3].cornerRadius, 12.0, accuracy: 0.001)
        XCTAssertEqual(shapes[3].target, "Export Panel")

        // circle with box_2d
        XCTAssertEqual(shapes[4].type, "circle")
        XCTAssertEqual(shapes[4].x1, 0.30, accuracy: 0.001)
        XCTAssertEqual(shapes[4].y1, 0.20, accuracy: 0.001)
        XCTAssertEqual(shapes[4].rx, 0.10, accuracy: 0.001)
        XCTAssertEqual(shapes[4].ry, 0.10, accuracy: 0.001)
        XCTAssertEqual(shapes[4].target, "Alert Icon")

        // text
        XCTAssertEqual(shapes[5].type, "text")
        XCTAssertEqual(shapes[5].x1, 0.50, accuracy: 0.001)
        XCTAssertEqual(shapes[5].y1, 0.12, accuracy: 0.001)
        XCTAssertEqual(shapes[5].text, "Primary Target")
        XCTAssertTrue(shapes[5].badge)
        XCTAssertEqual(shapes[5].textSize, 16.0, accuracy: 0.001)

        // svg_path
        XCTAssertEqual(shapes[6].type, "svg_path")
        XCTAssertTrue(shapes[6].svgPath.contains("Q 500 200 400 300"))

        // Shape count cap (48) & stroke point cap (256)
        let manyRawShapes: [[String: Any]] = (0..<60).map { (idx: Int) -> [String: Any] in
            ["type": "line", "x1": 100, "y1": idx * 10, "x2": 900, "y2": idx * 10]
        }
        XCTAssertEqual(VisualOverlayParser.parseDrawShapeArray(manyRawShapes).count, 48)

        let hugePoints: [[Int]] = (0..<310).map { (idx: Int) -> [Int] in [idx * 3, 500] }
        let cappedStrokeDict: [String: Any] = ["type": "freehand", "points": hugePoints]
        let cappedStroke = VisualOverlayParser.parseDrawShapeArray([cappedStrokeDict])
        XCTAssertEqual(cappedStroke.count, 1)
        XCTAssertEqual(cappedStroke[0].points.count, 256)

        // Multi-target Vision grounding parser + applier
        let multiVisionRaw = """
        {"targets": {
            "Input Box": {"found": true, "box_2d": [100, 100, 200, 300]},
            "Submit Button": {"found": true, "box_2d": [600, 700, 700, 900]},
            "Export Panel": {"found": true, "box_2d": [50, 800, 150, 950]}
        }}
        """
        let groundedBoxes = VisualOverlayParser.parseMultiTargetVisionBoxes(raw: multiVisionRaw)
        XCTAssertEqual(groundedBoxes.count, 3)
        let appliedGround = VisualOverlayParser.applyGroundedBoxes(shapes: shapes, boxes: groundedBoxes)
        XCTAssertEqual(appliedGround.resolvedCount, 2)
        // Arrow updated from Input Box center (0.20, 0.15) to Submit Button center (0.80, 0.65)
        XCTAssertEqual(appliedGround.shapes[1].x1, 0.20, accuracy: 0.001)
        XCTAssertEqual(appliedGround.shapes[1].y1, 0.15, accuracy: 0.001)
        XCTAssertEqual(appliedGround.shapes[1].x2, 0.80, accuracy: 0.001)
        XCTAssertEqual(appliedGround.shapes[1].y2, 0.65, accuracy: 0.001)
        // Rect updated to Export Panel box_2d
        XCTAssertEqual(appliedGround.shapes[3].x1, 0.80, accuracy: 0.001)
        XCTAssertEqual(appliedGround.shapes[3].y1, 0.05, accuracy: 0.001)
        XCTAssertEqual(appliedGround.shapes[3].x2, 0.95, accuracy: 0.001)
        XCTAssertEqual(appliedGround.shapes[3].y2, 0.15, accuracy: 0.001)

        // 3. VisualOverlayParser.parseSvgPathCommands (M/m, L/l, H/h, V/v, Q/q, C/c, Z/z)
        let pathD = "M10-20 30 40 l 5 5 H 80 h -10 V 90 v -5 Q 100 110 120 130 q 10 10 20 0 C 1 2 3 4 5 6 c 7 8 9 10 11 12 Z"
        let cmds = VisualOverlayParser.parseSvgPathCommands(pathD)
        XCTAssertEqual(cmds, [
            .moveTo(x: 10, y: -20, relative: false),
            .lineTo(x: 30, y: 40, relative: false),
            .lineTo(x: 5, y: 5, relative: true),
            .horizontalLineTo(x: 80, relative: false),
            .horizontalLineTo(x: -10, relative: true),
            .verticalLineTo(y: 90, relative: false),
            .verticalLineTo(y: -5, relative: true),
            .quadCurveTo(cx: 100, cy: 110, x: 120, y: 130, relative: false),
            .quadCurveTo(cx: 10, cy: 10, x: 20, y: 0, relative: true),
            .cubicCurveTo(c1x: 1, c1y: 2, c2x: 3, c2y: 4, x: 5, y: 6, relative: false),
            .cubicCurveTo(c1x: 7, c1y: 8, c2x: 9, c2y: 10, x: 11, y: 12, relative: true),
            .closePath
        ])

        // 4. VisualOverlayHtmlBuilder.wrapCustomHtml CSP & Stark CSS variables
        let wrappedFrag = VisualOverlayHtmlBuilder.wrapCustomHtml(
            rawHtml: "```html\n<div class=\"card\">Telemetry Chart</div>\n```",
            accentHex: "#52d6fc"
        )
        XCTAssertTrue(wrappedFrag.contains("default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:"))
        XCTAssertTrue(wrappedFrag.contains("--accent: #52D6FC;"))
        XCTAssertTrue(wrappedFrag.contains("--accent-soft:"))
        XCTAssertTrue(wrappedFrag.contains("--text:"))
        XCTAssertTrue(wrappedFrag.contains("--muted:"))
        XCTAssertTrue(wrappedFrag.contains("--border:"))
        XCTAssertTrue(wrappedFrag.contains("Telemetry Chart"))
        XCTAssertFalse(wrappedFrag.contains("```"))

        let wrappedFullDoc = VisualOverlayHtmlBuilder.wrapCustomHtml(
            rawHtml: "<!DOCTYPE html><html><head><title>Chart</title></head><body><svg></svg></body></html>",
            accentHex: "invalid-hex"
        )
        XCTAssertTrue(wrappedFullDoc.contains("Content-Security-Policy"))
        XCTAssertTrue(wrappedFullDoc.contains("--accent: #F0B44C;"))

        // 5. ShowVisualOverlayTool with preset="custom" (html & svg shorthand)
        let suite = "com.jarvis.tests.v550vis.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v550_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v550svc.\(UUID().uuidString)")
        let jarvisStore = JarvisStore(fileURL: tmp)
        let ctx = ToolRuntimeContext(
            keychain: keychain,
            store: jarvisStore,
            settingsProvider: { JarvisSettings() },
            geminiFactory: { GeminiClient(apiKey: "test-key") },
            pcBaseUrlProvider: { "" },
            sharedImageProvider: { nil },
            onReminderChanged: {}
        )

        let overlayStore = await VisualOverlayStore()
        let showTool = ShowVisualOverlayTool(store: overlayStore)
        let drawTool = DrawOnScreenTool(store: overlayStore)

        let missingHtmlRes = await showTool.execute(args: ["preset": "custom", "title": "Empty"], ctx: ctx)
        XCTAssertFalse(missingHtmlRes.success)

        let customHtmlRes = await showTool.execute(
            args: [
                "preset": "custom",
                "title": "Latency Sparkline",
                "html": "<div><h3>0.39s</h3><canvas id='c'></canvas></div>",
                "card_width": 480,
                "card_height": 300,
                "duration_sec": 0
            ],
            ctx: ctx
        )
        XCTAssertTrue(customHtmlRes.success)
        var currentOverlays = await overlayStore.activeOverlays
        XCTAssertEqual(currentOverlays.count, 1)
        XCTAssertEqual(currentOverlays[0].preset, .custom)
        XCTAssertTrue(currentOverlays[0].html.contains("0.39s"))
        XCTAssertEqual(currentOverlays[0].cardWidth, 480, accuracy: 0.1)
        XCTAssertEqual(currentOverlays[0].cardHeight, 300, accuracy: 0.1)

        let customSvgRes = await showTool.execute(
            args: [
                "preset": "svg",
                "title": "Architecture Diagram",
                "svg": "<svg viewBox='0 0 200 100'><circle cx='50' cy='50' r='30'/></svg>",
                "duration_sec": 0
            ],
            ctx: ctx
        )
        XCTAssertTrue(customSvgRes.success)
        currentOverlays = await overlayStore.activeOverlays
        XCTAssertEqual(currentOverlays.count, 1)
        XCTAssertEqual(currentOverlays[0].preset, .custom)
        XCTAssertTrue(currentOverlays[0].html.contains("<svg"))

        // 6. DrawOnScreenTool layering (replace=false default) vs replace=true
        await overlayStore.clearAll()
        XCTAssertEqual(drawTool.spec.name, "draw_on_screen")
        XCTAssertEqual(drawTool.spec.riskLevel, .safe)

        let invalidDrawRes = await drawTool.execute(args: ["shapes_json": "[]"], ctx: ctx)
        XCTAssertFalse(invalidDrawRes.success)

        let layer1Res = await drawTool.execute(
            args: [
                "title": "Sketch Layer 1",
                "shapes_json": "[{\"type\":\"arrow\",\"x1\":100,\"y1\":200,\"x2\":600,\"y2\":500,\"curve\":0.2}]",
                "duration_sec": 0
            ],
            ctx: ctx
        )
        XCTAssertTrue(layer1Res.success)

        let layer2Res = await drawTool.execute(
            args: [
                "title": "Sketch Layer 2",
                "shapes_json": "[{\"type\":\"circle\",\"x\":600,\"y\":500,\"r\":80,\"color\":\"cyan\"}]",
                "duration_sec": 999
            ],
            ctx: ctx
        )
        XCTAssertTrue(layer2Res.success)

        currentOverlays = await overlayStore.activeOverlays
        XCTAssertEqual(currentOverlays.count, 2, "draw_on_screen should layer by default (replace=false)")
        XCTAssertEqual(currentOverlays[0].preset, .draw)
        XCTAssertEqual(currentOverlays[1].preset, .draw)
        XCTAssertEqual(currentOverlays[1].durationSec, 180.0, accuracy: 0.001, "duration_sec must clamp to 0..180")

        let replaceRes = await drawTool.execute(
            args: [
                "title": "Fresh Canvas",
                "shapes_json": "[{\"type\":\"text\",\"x\":500,\"y\":300,\"text\":\"Clean Slate\"}]",
                "duration_sec": 0,
                "replace": true
            ],
            ctx: ctx
        )
        XCTAssertTrue(replaceRes.success)
        currentOverlays = await overlayStore.activeOverlays
        XCTAssertEqual(currentOverlays.count, 1)
        XCTAssertEqual(currentOverlays[0].title, "Fresh Canvas")
        XCTAssertEqual(currentOverlays[0].shapes.first?.text, "Clean Slate")

        // 7. GeminiLiveClient.curateToolsForLive includes draw_on_screen within <= 32 cap + Persona doctrine
        let curatedNames = GeminiLiveClient.curatedLiveToolNames
        XCTAssertTrue(curatedNames.contains("draw_on_screen"))
        XCTAssertTrue(curatedNames.contains("show_visual_overlay"))
        XCTAssertTrue(curatedNames.contains("dismiss_visual_overlay"))
        XCTAssertLessThanOrEqual(curatedNames.count, 32)

        var allSpecs: [ToolSpec] = curatedNames.map { (name: String) -> ToolSpec in
            ToolSpec(name: name, description: "Tool \(name)", riskLevel: .safe, params: [])
        }
        for idx in 1...6 {
            allSpecs.append(ToolSpec(name: "overflow_v550_\(idx)", description: "Overflow \(idx)", riskLevel: .safe, params: []))
        }
        let curatedSpecs = GeminiLiveClient.curateToolsForLive(allSpecs)
        XCTAssertLessThanOrEqual(curatedSpecs.count, 32)
        let curatedSpecNames: [String] = curatedSpecs.map { (spec: ToolSpec) -> String in spec.name }
        XCTAssertTrue(curatedSpecNames.contains("draw_on_screen"))
        XCTAssertFalse(curatedSpecNames.contains("overflow_v550_1"))

        let personaPrompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: [],
            pcLinked: true
        )
        XCTAssertTrue(personaPrompt.contains("preset='custom'"))
        XCTAssertTrue(personaPrompt.contains("draw_on_screen"))
    }
}
