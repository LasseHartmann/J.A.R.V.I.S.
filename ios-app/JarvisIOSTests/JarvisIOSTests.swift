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
        storeB.upsertProtocol(name: "Study Mode", triggerPhrase: "study mode", description: "Quiet focus", commandPrompt: "Focus")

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
        // Gemini 4 Hydrogen must send thinkingConfig.thinkingLevel = LOW
        let hydrogen = GeminiClient(provider: .gemini, apiKey: "test-key", model: GeminiModel.hydrogen.rawValue)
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

        // Gemini 3 also uses thinkingLevel LOW; Gemini 2 omits thinkingConfig
        let gen3 = GeminiClient(provider: .gemini, apiKey: "test-key", model: "gemini-3-flash")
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
}
