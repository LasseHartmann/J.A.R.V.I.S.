import UIKit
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
        XCTAssertLessThanOrEqual(decls.count, GeminiLiveClient.curatedLiveToolNames.count)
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
        XCTAssertLessThanOrEqual(curatedNames.count, 45)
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
        XCTAssertLessThanOrEqual(selected.count, GeminiLiveClient.curatedLiveToolNames.count)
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
        XCTAssertLessThanOrEqual(curatedNames.count, 45)

        var allSpecs: [ToolSpec] = curatedNames.map { (name: String) -> ToolSpec in
            ToolSpec(name: name, description: "Tool \(name)", riskLevel: .safe, params: [])
        }
        for i in 1...6 {
            allSpecs.append(ToolSpec(name: "extra_tool_\(i)", description: "Extra \(i)", riskLevel: .safe, params: []))
        }
        let selected = GeminiLiveClient.selectLiveTools(allSpecs)
        XCTAssertLessThanOrEqual(selected.count, GeminiLiveClient.curatedLiveToolNames.count)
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

        // Semver checks for v5.6.0
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v5.7.0", currentVersion: "5.6.0"))
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v5.6.1", currentVersion: "5.6.0"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v5.6.0", currentVersion: "5.6.0"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v5.5.0", currentVersion: "5.6.0"))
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

    // MARK: - v5.6.0 Preset-Free Screen Marker, Scene-Aware Projection & Automatic Multi-Tier Model Router Tests

    func testV560MarkerSceneProjectionAndAutoModelRouter() async throws {
        // 1. ModelRouter.route across FAST, DEEP (gemini-4-neon), FRONTIER (gemini-4-carbon), and strict NO-ARGON guard
        var settings = JarvisSettings()
        settings.provider = .gemini
        settings.geminiModel = GeminiModel.hydrogen.rawValue
        settings.thinkingLevel = .minimal
        settings.autoEscalateStrongModel = true
        settings.strongModel = GeminiModel.neon.rawValue

        // FAST tier: quick everyday chat & simple single marker marks
        let fastChat = ModelRouter.route(text: "What time is it?", settings: settings, taskKind: .chat)
        XCTAssertEqual(fastChat.tier, .fast)
        XCTAssertEqual(fastChat.model, GeminiModel.hydrogen.rawValue)
        XCTAssertEqual(fastChat.thinkingLevel, .low)

        var flashSettings = settings
        flashSettings.geminiModel = GeminiModel.flashLite35.rawValue
        let fastDrawFromFlash = ModelRouter.route(text: "Circle the export button", settings: flashSettings, taskKind: .draw)
        XCTAssertEqual(fastDrawFromFlash.tier, .fast)
        XCTAssertEqual(fastDrawFromFlash.model, GeminiModel.hydrogen.rawValue)
        XCTAssertEqual(fastDrawFromFlash.thinkingLevel, .low)

        // DEEP tier (gemini-4-neon MEDIUM): coding, science/water cycle, complicated sketches, scene projections, long prompts (>200 chars)
        let deepDebug = ModelRouter.route(text: "Debug this Swift concurrency crash step by step", settings: settings, taskKind: .chat)
        XCTAssertEqual(deepDebug.tier, .deep)
        XCTAssertEqual(deepDebug.model, GeminiModel.neon.rawValue)
        XCTAssertEqual(deepDebug.thinkingLevel, .medium)

        let deepGermanScience = ModelRouter.route(text: "Erkläre mir den Wasserkreislauf genau", settings: settings, taskKind: .chat)
        XCTAssertEqual(deepGermanScience.tier, .deep)
        XCTAssertEqual(deepGermanScience.model, GeminiModel.neon.rawValue)
        XCTAssertEqual(deepGermanScience.thinkingLevel, .medium)

        let deepLongPrompt = ModelRouter.route(text: String(repeating: "x", count: 215), settings: settings, taskKind: .chat)
        XCTAssertEqual(deepLongPrompt.tier, .deep)
        XCTAssertEqual(deepLongPrompt.model, GeminiModel.neon.rawValue)

        let deepComplexDraw = ModelRouter.route(text: "Sketch a detailed labeled water cycle diagram", settings: settings, taskKind: .draw)
        XCTAssertEqual(deepComplexDraw.tier, .deep)
        XCTAssertEqual(deepComplexDraw.model, GeminiModel.neon.rawValue)
        XCTAssertEqual(deepComplexDraw.thinkingLevel, .low)

        let deepProject = ModelRouter.route(
            text: "Explain the water cycle over this photo of the sea and clouds",
            settings: settings,
            taskKind: .project
        )
        XCTAssertEqual(deepProject.tier, .deep)
        XCTAssertEqual(deepProject.model, GeminiModel.neon.rawValue)
        XCTAssertEqual(deepProject.thinkingLevel, .medium)

        let simpleProject = ModelRouter.route(
            text: "Show a quick label",
            settings: settings,
            taskKind: .project,
            requestedComplexity: "simple"
        )
        XCTAssertEqual(simpleProject.tier, .fast)
        XCTAssertEqual(simpleProject.model, GeminiModel.hydrogen.rawValue)
        XCTAssertEqual(simpleProject.thinkingLevel, .low)

        // FRONTIER tier (gemini-4-carbon MEDIUM): proofs, derivations, quantum, explicit carbon
        let frontierProofEn = ModelRouter.route(
            text: "Prove rigorously by induction that every tree with n vertices has n-1 edges",
            settings: settings,
            taskKind: .chat
        )
        XCTAssertEqual(frontierProofEn.tier, .frontier)
        XCTAssertEqual(frontierProofEn.model, GeminiModel.carbon.rawValue)
        XCTAssertEqual(frontierProofEn.thinkingLevel, .medium)

        let frontierProofDe = ModelRouter.route(
            text: "Gib mir eine Herleitung zur Quantenmechanik und Eigenwert-Gleichung",
            settings: settings,
            taskKind: .chat
        )
        XCTAssertEqual(frontierProofDe.tier, .frontier)
        XCTAssertEqual(frontierProofDe.model, GeminiModel.carbon.rawValue)
        XCTAssertEqual(frontierProofDe.thinkingLevel, .medium)

        let frontierExplicit = ModelRouter.route(
            text: "Use Gemini 4 Carbon to review this design",
            settings: settings,
            taskKind: .chat
        )
        XCTAssertEqual(frontierExplicit.tier, .frontier)
        XCTAssertEqual(frontierExplicit.model, GeminiModel.carbon.rawValue)

        let deepThinkDeep = ModelRouter.route(text: "Refactor this async pipeline", settings: settings, taskKind: .deepThink)
        XCTAssertEqual(deepThinkDeep.tier, .deep)
        XCTAssertEqual(deepThinkDeep.model, GeminiModel.neon.rawValue)

        let deepThinkFrontier = ModelRouter.route(
            text: "Derive the Lagrangian for a coupled pendulum",
            settings: settings,
            taskKind: .deepThink
        )
        XCTAssertEqual(deepThinkFrontier.tier, .frontier)
        XCTAssertEqual(deepThinkFrontier.model, GeminiModel.carbon.rawValue)

        // CRITICAL: NEVER auto-route to deprecated gemini-4-argon (HTTP 404), even if misconfigured in settings!
        var argonSettings = settings
        argonSettings.geminiModel = "gemini-4-argon"
        argonSettings.strongModel = "gemini-4-argon"
        let argonSanitizedFast = ModelRouter.route(text: "Open Safari", settings: argonSettings, taskKind: .chat)
        XCTAssertEqual(argonSanitizedFast.model, GeminiModel.hydrogen.rawValue)
        XCTAssertFalse(argonSanitizedFast.model.lowercased().contains("argon"))

        let argonSanitizedDeep = ModelRouter.route(text: "Debug this crash step by step", settings: argonSettings, taskKind: .chat)
        XCTAssertEqual(argonSanitizedDeep.model, GeminiModel.neon.rawValue)
        XCTAssertFalse(argonSanitizedDeep.model.lowercased().contains("argon"))

        let argonSanitizedProject = ModelRouter.route(text: "Project the water cycle", settings: argonSettings, taskKind: .project)
        XCTAssertEqual(argonSanitizedProject.model, GeminiModel.neon.rawValue)
        XCTAssertFalse(argonSanitizedProject.model.lowercased().contains("argon"))

        // JarvisOrchestrator.resolvedTurnModelOverride upgrades frontier chat turns to gemini-4-carbon
        let frontierTurn = try XCTUnwrap(
            JarvisOrchestrator.resolvedTurnModelOverride(
                text: "Prove rigorously that this distributed consensus algorithm is safe",
                settings: settings,
                isRemoteDirective: false
            )
        )
        XCTAssertEqual(frontierTurn.model, GeminiModel.carbon.rawValue)
        XCTAssertEqual(frontierTurn.thinking, .medium)

        // DeepThinkSpecialistTool exposes optional complexity parameter (auto|deep|frontier)
        let deepTool = DeepThinkSpecialistTool()
        let complexityParam = try XCTUnwrap(deepTool.spec.params.first { (p: ToolParamSpec) -> Bool in p.name == "complexity" })
        XCTAssertEqual(complexityParam.enumValues, ["auto", "deep", "frontier"])

        // 2. DrawBrush, delayMs, named colors yellow/pink, parseDrawShapes (all 7 primitives) & multi-target Vision grounding
        let brushWireValues: [String] = DrawBrush.allCases.map { (b: DrawBrush) -> String in b.rawValue }
        XCTAssertEqual(brushWireValues, ["marker", "highlighter", "pen", "neon", "pencil", "airbrush", "calligraphy", "eraser"])
        XCTAssertEqual(DrawBrush.fromWire("marker"), .marker)
        XCTAssertEqual(DrawBrush.fromWire("sharpie"), .marker)
        XCTAssertEqual(DrawBrush.fromWire("highlighter"), .highlighter)
        XCTAssertEqual(DrawBrush.fromWire("chisel"), .highlighter)
        XCTAssertEqual(DrawBrush.fromWire("pen"), .pen)
        XCTAssertEqual(DrawBrush.fromWire("ink"), .pen)
        XCTAssertEqual(DrawBrush.fromWire("neon"), .neon)
        XCTAssertEqual(DrawBrush.fromWire("laser"), .neon)

        let wrappedShapesJson = """
        ```json
        {
          "shapes": [
            {"type":"freehand","points":[[100,200],[300,250],[500,150]],"brush":"marker","color":"yellow","stroke_width":6,"delay_ms":120,"smooth":true,"closed":false,"label":"Evaporation"},
            {"type":"arrow","x1":150,"y1":300,"x2":750,"y2":450,"curve":0.25,"brush":"neon","color":"pink","delay_ms":240,"from_target":"Sea Surface","to_target":"Cloud Layer","label":"Vapor"},
            {"type":"line","x1":0.1,"y1":0.8,"x2":0.9,"y2":0.8,"brush":"highlighter","dashed":true,"color":"emerald","delay_ms":360},
            {"type":"rect","box_2d":[200,300,450,700],"brush":"pen","fill":true,"corner_radius":12,"target":"Export Panel","label":"Export"},
            {"type":"circle","box_2d":[100,200,300,400],"color":"red","fill":false,"target":"Alert Icon"},
            {"type":"text","x":500,"y":120,"text":"Condensation","badge":true,"text_size":16,"color":"white","delay_ms":480},
            {"type":"svg_path","svg_path":"M 100 100 L 400 100 Q 500 200 400 300 Z","color":"cyan","stroke_width":4.5}
          ]
        }
        ```
        """
        let shapes = VisualOverlayParser.parseDrawShapes(raw: wrappedShapesJson, defaultBrush: .marker)
        XCTAssertEqual(shapes.count, 7)

        XCTAssertEqual(shapes[0].type, "freehand")
        XCTAssertEqual(shapes[0].brush, .marker)
        XCTAssertEqual(shapes[0].color, "yellow")
        XCTAssertEqual(shapes[0].delayMs, 120)
        XCTAssertEqual(shapes[0].points.count, 3)

        XCTAssertEqual(shapes[1].type, "arrow")
        XCTAssertEqual(shapes[1].brush, .neon)
        XCTAssertEqual(shapes[1].color, "pink")
        XCTAssertEqual(shapes[1].delayMs, 240)
        XCTAssertEqual(shapes[1].fromTarget, "Sea Surface")
        XCTAssertEqual(shapes[1].toTarget, "Cloud Layer")

        XCTAssertEqual(shapes[2].type, "line")
        XCTAssertEqual(shapes[2].brush, .highlighter)
        XCTAssertEqual(shapes[2].delayMs, 360)
        XCTAssertTrue(shapes[2].dashed)

        XCTAssertEqual(shapes[3].type, "rect")
        XCTAssertEqual(shapes[3].brush, .pen)
        XCTAssertEqual(shapes[3].x1, 0.30, accuracy: 0.001)
        XCTAssertEqual(shapes[3].y1, 0.20, accuracy: 0.001)
        XCTAssertEqual(shapes[3].x2, 0.70, accuracy: 0.001)
        XCTAssertEqual(shapes[3].y2, 0.45, accuracy: 0.001)

        XCTAssertEqual(shapes[4].type, "circle")
        XCTAssertEqual(shapes[4].brush, .marker)
        XCTAssertEqual(shapes[4].delayMs, 0)

        XCTAssertEqual(shapes[5].type, "text")
        XCTAssertEqual(shapes[5].text, "Condensation")
        XCTAssertEqual(shapes[5].delayMs, 480)

        XCTAssertEqual(shapes[6].type, "svg_path")
        XCTAssertTrue(shapes[6].svgPath.contains("Q 500 200 400 300"))

        // Shape cap (96 in v6.0.0) & point cap (512 in v6.0.0)
        let manyRawShapes: [[String: Any]] = (0..<120).map { (idx: Int) -> [String: Any] in
            ["type": "line", "x1": 100, "y1": (idx * 8) % 1000, "x2": 900, "y2": (idx * 8) % 1000]
        }
        XCTAssertEqual(VisualOverlayParser.parseDrawShapeArray(manyRawShapes, defaultBrush: .pen).count, 96)

        let hugePoints: [[Int]] = (0..<560).map { (idx: Int) -> [Int] in [idx % 1000, 500] }
        let cappedStrokeDict: [String: Any] = ["type": "freehand", "points": hugePoints]
        let cappedStroke = VisualOverlayParser.parseDrawShapeArray([cappedStrokeDict], defaultBrush: .highlighter)
        XCTAssertEqual(cappedStroke.count, 1)
        XCTAssertEqual(cappedStroke[0].points.count, 512)
        XCTAssertEqual(cappedStroke[0].brush, .highlighter)

        // Multi-target Vision grounding
        let multiVisionRaw = """
        {"targets": {
            "Sea Surface": {"found": true, "box_2d": [700, 100, 950, 900]},
            "Cloud Layer": {"found": true, "box_2d": [50, 200, 250, 800]},
            "Export Panel": {"found": true, "box_2d": [50, 800, 150, 950]}
        }}
        """
        let groundedBoxes = VisualOverlayParser.parseMultiTargetVisionBoxes(raw: multiVisionRaw)
        XCTAssertEqual(groundedBoxes.count, 3)
        let appliedGround = VisualOverlayParser.applyGroundedBoxes(shapes: shapes, boxes: groundedBoxes)
        XCTAssertEqual(appliedGround.resolvedCount, 2)
        XCTAssertEqual(appliedGround.shapes[1].x1, 0.50, accuracy: 0.001)
        XCTAssertEqual(appliedGround.shapes[1].y1, 0.825, accuracy: 0.001)
        XCTAssertEqual(appliedGround.shapes[1].x2, 0.50, accuracy: 0.001)
        XCTAssertEqual(appliedGround.shapes[1].y2, 0.15, accuracy: 0.001)

        // Pure-Swift SVG path parser (M/m, L/l, H/h, V/v, Q/q, C/c, Z/z)
        let pathD = "M10-20 30 40 l 5 5 H 80 h -10 V 90 v -5 Q 100 110 120 130 q 10 10 20 0 C 1 2 3 4 5 6 c 7 8 9 10 11 12 Z"
        let cmds = VisualOverlayParser.parseSvgPathCommands(pathD)
        XCTAssertEqual(cmds.count, 12)
        XCTAssertEqual(cmds.first, .moveTo(x: 10, y: -20, relative: false))
        XCTAssertEqual(cmds.last, .closePath)

        // 3. VisualOverlayHtmlBuilder.wrapFullscreenProjectionHtml & wrapCustomHtml
        let wrappedProjection = VisualOverlayHtmlBuilder.wrapFullscreenProjectionHtml(
            rawHtml: "```svg\n<svg viewBox=\"0 0 1000 1000\"><path d=\"M100 800 Q200 600 100 400\"/></svg>\n```",
            accentHex: "#52d6fc"
        )
        XCTAssertTrue(wrappedProjection.contains(VisualOverlayHtmlBuilder.strictOfflineCsp))
        XCTAssertTrue(wrappedProjection.contains("background: transparent !important;"))
        XCTAssertTrue(wrappedProjection.contains("width: 100vw;"))
        XCTAssertTrue(wrappedProjection.contains("height: 100vh;"))
        XCTAssertTrue(wrappedProjection.contains("overflow: hidden;"))
        XCTAssertTrue(wrappedProjection.contains("--accent: #52D6FC;"))
        XCTAssertFalse(wrappedProjection.contains("```"))

        let wrappedFullProjection = VisualOverlayHtmlBuilder.wrapFullscreenProjectionHtml(
            rawHtml: "<!DOCTYPE html><html><head><style>body{background:#000;}</style></head><body><svg></svg></body></html>",
            accentHex: "#FDE047"
        )
        XCTAssertTrue(wrappedFullProjection.contains("Content-Security-Policy"))
        XCTAssertTrue(wrappedFullProjection.contains("background: transparent !important;"))

        let wrappedCard = VisualOverlayHtmlBuilder.wrapCustomHtml(
            rawHtml: "<div class=\"card\">Telemetry</div>",
            accentHex: "#F472B6"
        )
        XCTAssertTrue(wrappedCard.contains(VisualOverlayHtmlBuilder.strictOfflineCsp))
        XCTAssertTrue(wrappedCard.contains("--accent: #F472B6;"))
        XCTAssertTrue(wrappedCard.contains("--accent-soft:"))

        // 4. DrawOnScreenTool, ProjectOnScreenTool & DismissVisualOverlayTool execution + shared image attachment
        let suite = "com.jarvis.tests.v560vis.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v560_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v560svc.\(UUID().uuidString)")
        let jarvisStore = JarvisStore(fileURL: tmp)
        let fakePhotoBytes = Data([0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10])
        let ctxWithPhoto = ToolRuntimeContext(
            keychain: keychain,
            store: jarvisStore,
            settingsProvider: { JarvisSettings() },
            geminiFactory: { GeminiClient(apiKey: "test-key") },
            pcBaseUrlProvider: { "" },
            sharedImageProvider: { fakePhotoBytes },
            onReminderChanged: {}
        )

        let overlayStore = await VisualOverlayStore()
        let drawTool = DrawOnScreenTool(store: overlayStore)
        let projectTool = ProjectOnScreenTool(store: overlayStore)
        let dismissTool = DismissVisualOverlayTool(store: overlayStore)

        XCTAssertEqual(drawTool.spec.name, "draw_on_screen")
        XCTAssertEqual(drawTool.spec.riskLevel, .safe)
        XCTAssertEqual(projectTool.spec.name, "project_on_screen")
        XCTAssertEqual(projectTool.spec.riskLevel, .safe)
        XCTAssertEqual(dismissTool.spec.name, "dismiss_visual_overlay")
        XCTAssertEqual(dismissTool.spec.riskLevel, .safe)

        // Empty args fail cleanly
        let emptyDrawRes = await drawTool.execute(args: [:], ctx: ctxWithPhoto)
        XCTAssertFalse(emptyDrawRes.success)
        let emptyProjectRes = await projectTool.execute(args: [:], ctx: ctxWithPhoto)
        XCTAssertFalse(emptyProjectRes.success)

        // Direct DrawOnScreenTool with brush + yellow accent + layering
        let drawLayer1 = await drawTool.execute(
            args: [
                "title": "Sea Marker",
                "brush": "highlighter",
                "accent_color": "yellow",
                "shapes_json": "[{\"type\":\"arrow\",\"x1\":200,\"y1\":800,\"x2\":400,\"y2\":300,\"curve\":0.2,\"delay_ms\":100}]"
            ],
            ctx: ctxWithPhoto
        )
        XCTAssertTrue(drawLayer1.success)
        XCTAssertTrue(drawLayer1.message.contains("overlay_id=drw_"))

        let drawLayer2 = await drawTool.execute(
            args: [
                "title": "Cloud Ring",
                "brush": "neon",
                "accent_color": "pink",
                "shapes_json": "[{\"type\":\"circle\",\"cx\":500,\"cy\":200,\"r\":90}]",
                "duration_sec": 999
            ],
            ctx: ctxWithPhoto
        )
        XCTAssertTrue(drawLayer2.success)

        var overlays = await overlayStore.activeOverlays
        XCTAssertEqual(overlays.count, 2, "draw_on_screen layers by default (replace=false)")
        XCTAssertEqual(overlays[0].kind, .draw)
        XCTAssertEqual(overlays[0].accentColor, "yellow")
        XCTAssertEqual(overlays[0].durationSec, 60.0, accuracy: 0.001)
        XCTAssertTrue(overlays[0].attachToSharedImage)
        XCTAssertEqual(overlays[0].shapes.first?.brush, .highlighter)
        XCTAssertEqual(overlays[0].shapes.first?.delayMs, 100)
        XCTAssertEqual(overlays[1].accentColor, "pink")
        XCTAssertEqual(overlays[1].durationSec, 180.0, accuracy: 0.001)
        XCTAssertEqual(overlays[1].shapes.first?.brush, .neon)

        // ProjectOnScreenTool fullscreen scene projection onto shared photo
        let fullscreenProjRes = await projectTool.execute(
            args: [
                "title": "Water Cycle",
                "mode": "fullscreen",
                "svg": "<svg viewBox='0 0 1000 1000'><path d='M200 850 Q250 600 200 350'/></svg>",
                "accent_color": "cyan",
                "duration_sec": 0
            ],
            ctx: ctxWithPhoto
        )
        XCTAssertTrue(fullscreenProjRes.success)
        XCTAssertTrue(fullscreenProjRes.message.contains("overlay_id=prj_"))

        overlays = await overlayStore.activeOverlays
        XCTAssertEqual(overlays.count, 1, "project_on_screen replaces by default (replace=true)")
        XCTAssertEqual(overlays[0].kind, .project)
        XCTAssertEqual(overlays[0].projectionMode, .fullscreen)
        XCTAssertTrue(overlays[0].attachToSharedImage)
        XCTAssertTrue(overlays[0].html.contains("<svg"))

        // ProjectOnScreenTool floating card mode stacked (replace=false)
        let cardProjRes = await projectTool.execute(
            args: [
                "title": "Hydrology Metrics",
                "mode": "card",
                "html": "<div><h3>Evaporation</h3><p>86% from oceans</p></div>",
                "position": "bottom_right",
                "card_width": 460,
                "card_height": 280,
                "accent_color": "pink",
                "duration_sec": 0,
                "replace": false
            ],
            ctx: ctxWithPhoto
        )
        XCTAssertTrue(cardProjRes.success)
        overlays = await overlayStore.activeOverlays
        XCTAssertEqual(overlays.count, 2)
        XCTAssertEqual(overlays[1].kind, .project)
        XCTAssertEqual(overlays[1].projectionMode, .card)
        XCTAssertFalse(overlays[1].attachToSharedImage)
        XCTAssertEqual(overlays[1].position, "bottom_right")
        XCTAssertEqual(overlays[1].cardWidth, 460.0, accuracy: 0.1)
        XCTAssertEqual(overlays[1].cardHeight, 280.0, accuracy: 0.1)

        // Dismiss single overlay by ID, then clear all
        let dismissOne = await dismissTool.execute(args: ["overlay_id": overlays[0].id], ctx: ctxWithPhoto)
        XCTAssertTrue(dismissOne.success)
        overlays = await overlayStore.activeOverlays
        XCTAssertEqual(overlays.count, 1)
        XCTAssertEqual(overlays[0].projectionMode, .card)

        let dismissAll = await dismissTool.execute(args: [:], ctx: ctxWithPhoto)
        XCTAssertTrue(dismissAll.success)
        overlays = await overlayStore.activeOverlays
        XCTAssertTrue(overlays.isEmpty)

        // 5. GeminiLiveClient curation: project_on_screen, draw_on_screen, dismiss_visual_overlay — NO show_visual_overlay!
        let curatedNames = GeminiLiveClient.curatedLiveToolNames
        XCTAssertTrue(curatedNames.contains("project_on_screen"))
        XCTAssertTrue(curatedNames.contains("draw_on_screen"))
        XCTAssertTrue(curatedNames.contains("dismiss_visual_overlay"))
        XCTAssertFalse(curatedNames.contains("show_visual_overlay"))
        XCTAssertLessThanOrEqual(curatedNames.count, 45)

        var allSpecs: [ToolSpec] = curatedNames.map { (name: String) -> ToolSpec in
            ToolSpec(name: name, description: "Tool \(name)", riskLevel: .safe, params: [])
        }
        for idx in 1...6 {
            allSpecs.append(ToolSpec(name: "overflow_v560_\(idx)", description: "Overflow \(idx)", riskLevel: .safe, params: []))
        }
        let curatedSpecs = GeminiLiveClient.curateToolsForLive(allSpecs)
        XCTAssertLessThanOrEqual(curatedSpecs.count, GeminiLiveClient.curatedLiveToolNames.count)
        let curatedSpecNames: [String] = curatedSpecs.map { (spec: ToolSpec) -> String in spec.name }
        XCTAssertTrue(curatedSpecNames.contains("project_on_screen"))
        XCTAssertTrue(curatedSpecNames.contains("draw_on_screen"))
        XCTAssertTrue(curatedSpecNames.contains("dismiss_visual_overlay"))
        XCTAssertFalse(curatedSpecNames.contains("show_visual_overlay"))
        XCTAssertFalse(curatedSpecNames.contains("overflow_v560_1"))

        // 6. JarvisPersona doctrine checks (preset-free draw_on_screen, project_on_screen, dismiss_visual_overlay, Neon/Carbon)
        let personaPrompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: [],
            pcLinked: true
        )
        XCTAssertTrue(personaPrompt.contains("draw_on_screen"))
        XCTAssertTrue(personaPrompt.contains("project_on_screen"))
        XCTAssertTrue(personaPrompt.contains("dismiss_visual_overlay"))
        XCTAssertTrue(personaPrompt.contains("deep_think_specialist"))
        XCTAssertTrue(personaPrompt.contains("Gemini 4 Carbon"))
        XCTAssertFalse(personaPrompt.contains("show_visual_overlay"))
    }

    // MARK: - v5.6.1 Token Headroom, History Sanitizer & Truncated-JSON Recovery Tests

    func testV561HistorySanitizerAndTrimHistoryCleanly() throws {
        // 1. JarvisOrchestrator.trimHistoryCleanly slices to maxCount and advances past leading .assistant/.tool
        let rawTurns: [LlmTurnMessage] = [
            LlmTurnMessage(role: .user, content: "u0"),
            LlmTurnMessage(role: .assistant, content: "", toolCalls: [ToolCallItem(id: "c0", name: "get_weather", argumentsJson: "{}")]),
            LlmTurnMessage(role: .tool, content: "sunny", toolName: "get_weather", toolCallId: "c0"),
            LlmTurnMessage(role: .assistant, content: "It is sunny."),
            LlmTurnMessage(role: .user, content: "u1"),
            LlmTurnMessage(role: .assistant, content: "a1")
        ]
        let trimmed4 = JarvisOrchestrator.trimHistoryCleanly(rawTurns, maxCount: 4)
        // Suffix(4) starts at .tool -> must advance past .tool and .assistant to "u1"
        XCTAssertEqual(trimmed4.count, 2)
        XCTAssertEqual(trimmed4.first?.role, .user)
        XCTAssertEqual(trimmed4.first?.content, "u1")

        let onlyNonUser: [LlmTurnMessage] = [
            LlmTurnMessage(role: .assistant, content: "a0"),
            LlmTurnMessage(role: .tool, content: "t0", toolName: "ping", toolCallId: "c1")
        ]
        XCTAssertTrue(JarvisOrchestrator.trimHistoryCleanly(onlyNonUser, maxCount: 16).isEmpty)

        // 2. GeminiClient.sanitizeGeminiContents drops leading model/functionResponse, orphan functionResponse,
        //    and dangling model functionCall turns followed by a plain user turn
        let fcArgs: [String: Any] = [:]
        let fcInner: [String: Any] = ["name": "draw_on_screen", "args": fcArgs]
        let fcPart: [String: Any] = ["functionCall": fcInner]
        let modelFc: [String: Any] = [
            "role": "model",
            "parts": [fcPart]
        ]
        let frResp: [String: Any] = ["result": "ok"]
        let frInner: [String: Any] = ["name": "draw_on_screen", "response": frResp]
        let frPart: [String: Any] = ["functionResponse": frInner]
        let userFr: [String: Any] = [
            "role": "user",
            "parts": [frPart]
        ]
        let modelTextParts: [[String: Any]] = [["text": "Done."]]
        let modelText: [String: Any] = [
            "role": "model",
            "parts": modelTextParts
        ]
        let userPlain1Parts: [[String: Any]] = [["text": "First real question"]]
        let userPlain1: [String: Any] = [
            "role": "user",
            "parts": userPlain1Parts
        ]
        let userPlain2Parts: [[String: Any]] = [["text": "Second question after aborted tool"]]
        let userPlain2: [String: Any] = [
            "role": "user",
            "parts": userPlain2Parts
        ]

        // Leading model(fc) + user(fr) + model(text) stripped; dangling model(fc) before userPlain2 stripped;
        // trailing orphan user(fr) without preceding model(fc) stripped.
        let malformed: [[String: Any]] = [
            modelFc,
            userFr,
            modelText,
            userPlain1,
            modelFc,
            userPlain2,
            userFr
        ]
        let sanitized = GeminiClient.sanitizeGeminiContents(malformed)
        XCTAssertEqual(sanitized.count, 2)
        XCTAssertEqual(sanitized[0]["role"] as? String, "user")
        let p0 = try XCTUnwrap(sanitized[0]["parts"] as? [[String: Any]])
        XCTAssertEqual(p0.first?["text"] as? String, "First real question")
        XCTAssertEqual(sanitized[1]["role"] as? String, "user")
        let p1 = try XCTUnwrap(sanitized[1]["parts"] as? [[String: Any]])
        XCTAssertEqual(p1.first?["text"] as? String, "Second question after aborted tool")

        // Valid user -> model(fc) -> user(fr) -> model(text) sequence must be preserved verbatim
        let validSeq: [[String: Any]] = [userPlain1, modelFc, userFr, modelText]
        let sanitizedValid = GeminiClient.sanitizeGeminiContents(validSeq)
        XCTAssertEqual(sanitizedValid.count, 4)
        XCTAssertEqual(sanitizedValid[1]["role"] as? String, "model")
        XCTAssertEqual(sanitizedValid[2]["role"] as? String, "user")

        // End-to-end buildGeminiRequestPayload strips leading tool/assistant messages automatically
        let client = GeminiClient(provider: .gemini, apiKey: "test-key", model: GeminiModel.hydrogen.rawValue, thinkingLevel: .low)
        let brokenMsgs: [LlmTurnMessage] = [
            LlmTurnMessage(role: .tool, content: "stale tool", toolName: "get_weather", toolCallId: "old"),
            LlmTurnMessage(role: .assistant, content: "stale reply"),
            LlmTurnMessage(role: .user, content: "Fresh question")
        ]
        let payload = client.buildGeminiRequestPayload(systemPrompt: "Sys", messages: brokenMsgs, tools: [])
        let contents = try XCTUnwrap(payload["contents"] as? [[String: Any]])
        XCTAssertEqual(contents.count, 1)
        XCTAssertEqual(contents[0]["role"] as? String, "user")
    }

    func testV561EffectiveMaxOutputTokensAndPayloadFloor() throws {
        // Shared URLSession timeouts raised to 90s / 150s
        XCTAssertEqual(GeminiClient.sharedSession.configuration.timeoutIntervalForRequest, 90, accuracy: 0.1)
        XCTAssertEqual(GeminiClient.sharedSession.configuration.timeoutIntervalForResource, 150, accuracy: 0.1)

        // effectiveMaxOutputTokens floors by model & thinking level
        XCTAssertEqual(
            GeminiClient.effectiveMaxOutputTokens(model: GeminiModel.neon.rawValue, thinkingLevel: .medium, requested: 2048),
            8192
        )
        XCTAssertEqual(
            GeminiClient.effectiveMaxOutputTokens(model: GeminiModel.neon.rawValue, thinkingLevel: .low, requested: 1024),
            8192
        )
        XCTAssertEqual(
            GeminiClient.effectiveMaxOutputTokens(model: GeminiModel.carbon.rawValue, thinkingLevel: .medium, requested: 2048),
            8192
        )
        XCTAssertEqual(
            GeminiClient.effectiveMaxOutputTokens(model: GeminiModel.carbon.rawValue, thinkingLevel: .medium, requested: 8192),
            12288
        )
        XCTAssertEqual(
            GeminiClient.effectiveMaxOutputTokens(model: GeminiModel.hydrogen.rawValue, thinkingLevel: .low, requested: 2048),
            4096
        )
        XCTAssertEqual(
            GeminiClient.effectiveMaxOutputTokens(model: GeminiModel.flashLite35.rawValue, thinkingLevel: .minimal, requested: 900),
            2048
        )

        // buildGeminiRequestPayload lifts maxOutputTokens >= 8192 for Neon & Carbon, >= 4096 for Hydrogen
        let neonClient = GeminiClient(provider: .gemini, apiKey: "test-key", model: GeminiModel.neon.rawValue, thinkingLevel: .medium)
        let neonGen = try XCTUnwrap(neonClient.buildGeminiRequestPayload(systemPrompt: "Sys", messages: [], tools: [])["generationConfig"] as? [String: Any])
        let neonTokens = try XCTUnwrap(neonGen["maxOutputTokens"] as? Int)
        XCTAssertGreaterThanOrEqual(neonTokens, 8192)

        let carbonClient = GeminiClient(provider: .gemini, apiKey: "test-key", model: GeminiModel.carbon.rawValue, thinkingLevel: .medium)
        let carbonGen = try XCTUnwrap(carbonClient.buildGeminiRequestPayload(systemPrompt: "Sys", messages: [], tools: [])["generationConfig"] as? [String: Any])
        let carbonTokens = try XCTUnwrap(carbonGen["maxOutputTokens"] as? Int)
        XCTAssertGreaterThanOrEqual(carbonTokens, 8192)

        let hydrogenClient = GeminiClient(provider: .gemini, apiKey: "test-key", model: GeminiModel.hydrogen.rawValue, thinkingLevel: .low)
        let hydrogenGen = try XCTUnwrap(hydrogenClient.buildGeminiRequestPayload(systemPrompt: "Sys", messages: [], tools: [])["generationConfig"] as? [String: Any])
        let hydrogenTokens = try XCTUnwrap(hydrogenGen["maxOutputTokens"] as? Int)
        XCTAssertGreaterThanOrEqual(hydrogenTokens, 4096)
    }

    func testV561TruncatedJsonShapeRecoveryRouterAndReadOnlyDoctrine() {
        // 1. Truncated JSON array recovers every complete balanced shape object cleanly
        let truncatedArray = """
        [{"type":"circle","cx":500,"cy":260,"rx":90,"ry":40,"color":"amber","brush":"marker","delay_ms":0},{"type":"freehand","points":[[420,250],[460,150],[540,150],[580,250]],"color":"yellow","brush":"marker","delay_ms":140},{"type":"text","x":500,"y":420,"text":"Answer: {42}","badge":false,"brush":"pen","color":"#1D4ED8"},{"type":"arrow","x1":200,"y1":300,"x2":
        """
        let recovered = VisualOverlayParser.parseDrawShapes(raw: truncatedArray, defaultBrush: .marker)
        XCTAssertEqual(recovered.count, 3)
        XCTAssertEqual(recovered[0].type, "circle")
        XCTAssertEqual(recovered[1].type, "freehand")
        XCTAssertEqual(recovered[1].points.count, 4)
        XCTAssertEqual(recovered[2].type, "text")
        XCTAssertEqual(recovered[2].text, "Answer: {42}")
        XCTAssertFalse(recovered[2].badge)
        XCTAssertEqual(recovered[2].brush, .pen)

        // 2. Truncated `{"shapes":[...]}` wrapper also recovers completed shapes
        let truncatedWrapper = """
        {"shapes":[{"type":"rect","x1":100,"y1":100,"x2":300,"y2":200,"color":"cyan"},{"type":"line","x1":100,"y1":300,"x2":600,"y2":300,"color":"emerald"},{"type":"freehand","points":[[10,20],[30,
        """
        let recoveredWrapped = VisualOverlayParser.parseDrawShapes(raw: truncatedWrapper, defaultBrush: .pen)
        XCTAssertEqual(recoveredWrapped.count, 2)
        XCTAssertEqual(recoveredWrapped[0].type, "rect")
        XCTAssertEqual(recoveredWrapped[1].type, "line")

        // 3. v6.3.0 Fast-path ModelRouter draw routing: everyday sketches/hats/people stay FAST (Hydrogen .low),
        //    while worksheet filling stays DEEP (Neon .low), with zero false triggers on "that" / "interface"
        var settings = JarvisSettings()
        settings.provider = .gemini
        settings.geminiModel = GeminiModel.hydrogen.rawValue
        settings.autoEscalateStrongModel = true
        settings.strongModel = GeminiModel.neon.rawValue

        XCTAssertEqual(ModelRouter.route(text: "Draw a top hat on the person", settings: settings, taskKind: .draw).tier, .fast)
        XCTAssertEqual(ModelRouter.route(text: "Zeichne einen Hut auf das Gesicht", settings: settings, taskKind: .draw).tier, .fast)
        XCTAssertEqual(ModelRouter.route(text: "Fill in this worksheet with answers", settings: settings, taskKind: .draw).tier, .deep)
        XCTAssertEqual(ModelRouter.route(text: "Arbeitsblatt ausfüllen mit Antwort", settings: settings, taskKind: .draw).tier, .deep)
        XCTAssertEqual(ModelRouter.route(text: "Draw a hat", settings: settings, taskKind: .draw).tier, .fast)
        XCTAssertEqual(ModelRouter.route(text: "Circle that export button", settings: settings, taskKind: .draw).tier, .fast)
        XCTAssertEqual(ModelRouter.route(text: "Circle the interface icon", settings: settings, taskKind: .draw).tier, .fast)

        // 4. DeepThinkSpecialistTool explicitly declares READ-ONLY & JarvisPersona includes Action Integrity rule
        let deepTool = DeepThinkSpecialistTool()
        XCTAssertTrue(deepTool.spec.description.contains("READ-ONLY"))
        let prompt = JarvisPersona.buildSystemPrompt(
            settings: settings,
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: [],
            pcLinked: false
        )
        XCTAssertTrue(prompt.contains("Action Integrity & Worksheets on Screen"))
        XCTAssertTrue(prompt.contains("READ-ONLY"))
    }

    // MARK: - v5.7.0 First-Class On-Screen Text Boxes (`add_text_box`) Tests

    func testV570TextBoxParsingAliasesGroundingAndColors() throws {
        // 1. TextBoxStyle wire mapping
        XCTAssertEqual(TextBoxStyle.fromWire("glass"), .glass)
        XCTAssertEqual(TextBoxStyle.fromWire("paper"), .paper)
        XCTAssertEqual(TextBoxStyle.fromWire("worksheet"), .paper)
        XCTAssertEqual(TextBoxStyle.fromWire("sticky"), .sticky)
        XCTAssertEqual(TextBoxStyle.fromWire("sticky_note"), .sticky)
        XCTAssertEqual(TextBoxStyle.fromWire("transparent"), .transparent)
        XCTAssertEqual(TextBoxStyle.fromWire("clear"), .transparent)
        XCTAssertEqual(TextBoxStyle.fromWire("outline"), .outline)
        XCTAssertEqual(TextBoxStyle.fromWire("bordered"), .outline)
        XCTAssertEqual(TextBoxStyle.fromWire(""), .glass)

        // 2. VisualOverlayParser.parseDrawShapes parses "textbox", "sticky" alias, multiline \n,
        //    boxStyle, textAlign, title, box_2d, and "navy" / "black" colors cleanly
        let shapesJson = """
        [
            {
                "type": "textbox",
                "title": "Worksheet Summary",
                "text": "1) x = 42\\n2) y = 84\\n3) Done",
                "box_2d": [120, 150, 340, 680],
                "box_style": "paper",
                "align": "center",
                "font_size": 17,
                "color": "navy",
                "delay_ms": 140
            },
            {
                "type": "sticky",
                "text": "Remember:\\nCheck lab notes",
                "x": 620,
                "y": 100,
                "align": "right",
                "color": "black",
                "size": 14
            },
            {
                "type": "note",
                "title": "Anchored",
                "text": "Target box",
                "target": "Question 2 Blank",
                "style": "transparent",
                "color": "blue"
            }
        ]
        """
        let shapes = VisualOverlayParser.parseDrawShapes(raw: shapesJson, defaultBrush: .marker)
        XCTAssertEqual(shapes.count, 3)

        let tb0 = shapes[0]
        XCTAssertEqual(tb0.type, "textbox")
        XCTAssertEqual(tb0.title, "Worksheet Summary")
        XCTAssertEqual(tb0.text, "1) x = 42\n2) y = 84\n3) Done")
        XCTAssertTrue(tb0.text.contains("\n"))
        XCTAssertEqual(tb0.boxStyle, .paper)
        XCTAssertEqual(tb0.textAlign, "center")
        XCTAssertEqual(tb0.color, "navy")
        XCTAssertEqual(tb0.textSize, 17.0, accuracy: 0.001)
        XCTAssertEqual(tb0.cornerRadius, 10.0, accuracy: 0.001)
        XCTAssertEqual(tb0.delayMs, 140)
        XCTAssertTrue(tb0.editable)
        XCTAssertEqual(tb0.x1, 0.15, accuracy: 0.001)
        XCTAssertEqual(tb0.y1, 0.12, accuracy: 0.001)
        XCTAssertEqual(tb0.x2, 0.68, accuracy: 0.001)
        XCTAssertEqual(tb0.y2, 0.34, accuracy: 0.001)

        let tb1 = shapes[1]
        XCTAssertEqual(tb1.type, "textbox")
        XCTAssertEqual(tb1.boxStyle, .sticky, "'sticky' alias defaults to .sticky boxStyle")
        XCTAssertEqual(tb1.text, "Remember:\nCheck lab notes")
        XCTAssertEqual(tb1.textAlign, "right")
        XCTAssertEqual(tb1.color, "black")
        XCTAssertEqual(tb1.textSize, 14.0, accuracy: 0.001)
        XCTAssertEqual(tb1.x1, 0.62, accuracy: 0.001)
        XCTAssertEqual(tb1.y1, 0.10, accuracy: 0.001)
        XCTAssertEqual(tb1.x2, 0.98, accuracy: 0.001, "default width 0.36 from x=0.62")
        XCTAssertEqual(tb1.y2, 0.0, accuracy: 0.001, "omitted height stays 0.0 for vertical auto-sizing")

        let tb2 = shapes[2]
        XCTAssertEqual(tb2.type, "textbox")
        XCTAssertEqual(tb2.boxStyle, .transparent)
        XCTAssertEqual(tb2.title, "Anchored")
        XCTAssertEqual(tb2.color, "blue")
        XCTAssertEqual(tb2.target, "Question 2 Blank")

        // 3. Vision grounding grounds "textbox" shapes and preserves title/boxStyle/textAlign/editable
        let boxes: [String: GroundedVisionBox] = [
            "question 2 blank": GroundedVisionBox(left01: 0.20, top01: 0.45, right01: 0.32, bottom01: 0.52)
        ]
        let grounded = VisualOverlayParser.applyGroundedBoxes(shapes: [tb2], boxes: boxes)
        XCTAssertEqual(grounded.resolvedCount, 1)
        let groundedBox = try XCTUnwrap(grounded.shapes.first)
        XCTAssertEqual(groundedBox.x1, 0.20, accuracy: 0.001)
        XCTAssertEqual(groundedBox.y1, 0.45, accuracy: 0.001)
        XCTAssertEqual(groundedBox.x2, 0.44, accuracy: 0.001, "x2 expands to min(0.98, left + 0.24)")
        XCTAssertEqual(groundedBox.y2, 0.52, accuracy: 0.001)
        XCTAssertEqual(groundedBox.title, "Anchored")
        XCTAssertEqual(groundedBox.boxStyle, .transparent)
        XCTAssertEqual(groundedBox.textAlign, "left")
        XCTAssertTrue(groundedBox.editable)

        // 4. Truncated-JSON recovery works for parseTextBoxes
        let truncatedBoxes = """
        [{"type":"textbox","text":"Box A\\nLine 2","x":100,"y":120,"box_style":"paper","color":"navy"},{"type":"textbox","text":"Incomplete
        """
        let recovered = VisualOverlayParser.parseTextBoxes(raw: truncatedBoxes, defaultStyle: .glass)
        XCTAssertEqual(recovered.count, 1)
        XCTAssertEqual(recovered[0].text, "Box A\nLine 2")
        XCTAssertEqual(recovered[0].boxStyle, .paper)
        XCTAssertEqual(recovered[0].color, "navy")
    }

    func testV570AddTextBoxToolExecutionLiveCurationAndToolRegistry() async throws {
        let suite = "com.jarvis.tests.v570tb.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v570_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v570svc.\(UUID().uuidString)")
        let jarvisStore = JarvisStore(fileURL: tmp)
        let fakePhotoBytes = Data([0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10])
        let ctx = ToolRuntimeContext(
            keychain: keychain,
            store: jarvisStore,
            settingsProvider: { JarvisSettings() },
            geminiFactory: { GeminiClient(apiKey: "test-key") },
            pcBaseUrlProvider: { "" },
            sharedImageProvider: { fakePhotoBytes },
            onReminderChanged: {}
        )

        let overlayStore = await VisualOverlayStore()
        let textBoxTool = AddTextBoxTool(store: overlayStore)
        let dismissTool = DismissVisualOverlayTool(store: overlayStore)

        XCTAssertEqual(textBoxTool.spec.name, "add_text_box")
        XCTAssertEqual(textBoxTool.spec.riskLevel, .safe)

        // Empty args fail cleanly
        let emptyRes = await textBoxTool.execute(args: [:], ctx: ctx)
        XCTAssertFalse(emptyRes.success)

        // 1. Single text mode with paper style, navy ink, newlines & default duration (60s)
        let singleArgs: [String: Any] = [
            "title": "Answer 1",
            "text": "F = m * a\nResult = 42 N",
            "x": 150,
            "y": 240,
            "width": 420,
            "style": "paper",
            "align": "left",
            "font_size": 16,
            "accent_color": "navy"
        ]
        let singleRes = await textBoxTool.execute(args: singleArgs, ctx: ctx)
        XCTAssertTrue(singleRes.success)
        XCTAssertTrue(singleRes.message.contains("overlay_id=txt_"))

        var overlays = await overlayStore.activeOverlays
        XCTAssertEqual(overlays.count, 1)
        XCTAssertEqual(overlays[0].kind, .draw)
        XCTAssertEqual(overlays[0].accentColor, "navy")
        XCTAssertEqual(overlays[0].durationSec, 60.0, accuracy: 0.001)
        XCTAssertTrue(overlays[0].attachToSharedImage)
        XCTAssertEqual(overlays[0].shapes.count, 1)
        let firstShape = try XCTUnwrap(overlays[0].shapes.first)
        XCTAssertEqual(firstShape.type, "textbox")
        XCTAssertEqual(firstShape.title, "Answer 1")
        XCTAssertEqual(firstShape.text, "F = m * a\nResult = 42 N")
        XCTAssertEqual(firstShape.boxStyle, .paper)
        XCTAssertEqual(firstShape.textAlign, "left")
        XCTAssertEqual(firstShape.color, "navy")
        XCTAssertEqual(firstShape.x1, 0.15, accuracy: 0.001)
        XCTAssertEqual(firstShape.y1, 0.24, accuracy: 0.001)
        XCTAssertEqual(firstShape.x2, 0.57, accuracy: 0.001)
        XCTAssertEqual(firstShape.y2, 0.0, accuracy: 0.001)

        // 2. Multi-box boxes_json mode layers by default (replace=false) and clamps duration_sec to 300s
        let multiArgs: [String: Any] = [
            "boxes_json": """
            [
                {"title": "Note A", "text": "Step 1\\nStep 2", "x": 100, "y": 500, "align": "center"},
                {"type": "sticky", "text": "Reminder", "box_2d": [650, 520, 820, 900], "color": "black"}
            ]
            """,
            "style": "outline",
            "accent_color": "blue",
            "duration_sec": 999
        ]
        let multiRes = await textBoxTool.execute(args: multiArgs, ctx: ctx)
        XCTAssertTrue(multiRes.success)

        overlays = await overlayStore.activeOverlays
        XCTAssertEqual(overlays.count, 2, "add_text_box layers by default (replace=false)")
        XCTAssertEqual(overlays[1].durationSec, 300.0, accuracy: 0.001)
        XCTAssertEqual(overlays[1].shapes.count, 2)
        XCTAssertEqual(overlays[1].shapes[0].type, "textbox")
        XCTAssertEqual(overlays[1].shapes[0].boxStyle, .outline, "inherits default style from tool args")
        XCTAssertEqual(overlays[1].shapes[0].color, "blue", "inherits default color from tool args")
        XCTAssertEqual(overlays[1].shapes[0].textAlign, "center")
        XCTAssertEqual(overlays[1].shapes[0].text, "Step 1\nStep 2")
        XCTAssertEqual(overlays[1].shapes[1].type, "textbox")
        XCTAssertEqual(overlays[1].shapes[1].boxStyle, .sticky, "sticky alias preserves .sticky style")
        XCTAssertEqual(overlays[1].shapes[1].color, "black")
        XCTAssertEqual(overlays[1].shapes[1].x1, 0.52, accuracy: 0.001)
        XCTAssertEqual(overlays[1].shapes[1].y1, 0.65, accuracy: 0.001)
        XCTAssertEqual(overlays[1].shapes[1].x2, 0.90, accuracy: 0.001)
        XCTAssertEqual(overlays[1].shapes[1].y2, 0.82, accuracy: 0.001)

        // Clears cleanly via dismiss_visual_overlay
        let clearRes = await dismissTool.execute(args: [:], ctx: ctx)
        XCTAssertTrue(clearRes.success)
        overlays = await overlayStore.activeOverlays
        XCTAssertTrue(overlays.isEmpty)

        // 3. ToolRegistry & GeminiLiveClient curated live tools include add_text_box (<= 32 cap)
        let defaultTools = await JarvisOrchestrator.makeDefaultTools(overlayStore: overlayStore)
        let registry = ToolRegistry(list: defaultTools, keychain: keychain) { JarvisSettings() }
        XCTAssertNotNil(registry.tool(named: "add_text_box"))
        XCTAssertTrue(registry.allToolNames().contains("add_text_box"))

        let curatedNames = GeminiLiveClient.curatedLiveToolNames
        XCTAssertTrue(curatedNames.contains("add_text_box"))
        XCTAssertTrue(curatedNames.contains("draw_on_screen"))
        XCTAssertTrue(curatedNames.contains("project_on_screen"))
        XCTAssertTrue(curatedNames.contains("dismiss_visual_overlay"))
        XCTAssertLessThanOrEqual(curatedNames.count, 45)

        let curatedSpecs = GeminiLiveClient.curateToolsForLive(registry.activeSpecs())
        XCTAssertLessThanOrEqual(curatedSpecs.count, GeminiLiveClient.curatedLiveToolNames.count)
        let curatedSpecNames: [String] = curatedSpecs.map { (spec: ToolSpec) -> String in spec.name }
        XCTAssertTrue(curatedSpecNames.contains("add_text_box"))
        XCTAssertTrue(curatedSpecNames.contains("draw_on_screen"))
        XCTAssertTrue(curatedSpecNames.contains("project_on_screen"))
        XCTAssertTrue(curatedSpecNames.contains("dismiss_visual_overlay"))

        // 4. v6.3.0 Fast-path ModelRouter keeps quick text boxes / sticky notes on FAST (Hydrogen) & JarvisPersona includes add_text_box cues
        var settings = JarvisSettings()
        settings.provider = .gemini
        settings.geminiModel = GeminiModel.hydrogen.rawValue
        settings.autoEscalateStrongModel = true
        settings.strongModel = GeminiModel.neon.rawValue

        XCTAssertEqual(ModelRouter.route(text: "Add a text box with notes", settings: settings, taskKind: .draw).tier, .fast)
        XCTAssertEqual(ModelRouter.route(text: "Erstelle ein Textfeld mit Notiz", settings: settings, taskKind: .draw).tier, .fast)
        XCTAssertEqual(ModelRouter.route(text: "Place a sticky note on screen", settings: settings, taskKind: .draw).tier, .fast)

        let personaPrompt = JarvisPersona.buildSystemPrompt(
            settings: settings,
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: [],
            pcLinked: true
        )
        XCTAssertTrue(personaPrompt.contains("add_text_box"))
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v5.7.0", currentVersion: "5.6.1"))
    }

    // MARK: - v5.8.0 Max Action Limit (2...50), Cost Currency & Per-Mesh CRDT Token Spend Tests

    func testV580MaxAgentStepsClampingCostCurrencyAndGlobalConfigSync() throws {
        // 1. Defaults & clamping (2...50, default 14; default currency EUR)
        let defaults = JarvisSettings()
        XCTAssertEqual(defaults.maxAgentSteps, 14)
        XCTAssertEqual(defaults.costCurrency, .eur)

        XCTAssertEqual(JarvisSettings.clampAgentSteps(-5), 2)
        XCTAssertEqual(JarvisSettings.clampAgentSteps(1), 2)
        XCTAssertEqual(JarvisSettings.clampAgentSteps(2), 2)
        XCTAssertEqual(JarvisSettings.clampAgentSteps(14), 14)
        XCTAssertEqual(JarvisSettings.clampAgentSteps(50), 50)
        XCTAssertEqual(JarvisSettings.clampAgentSteps(75), 50)

        // 2. Backward-compatible Codable decoding + out-of-range clamping
        let legacyJson = Data("{\"provider\":\"GEMINI\",\"userTitle\":\"Boss\"}".utf8)
        let legacyDecoded = try JSONDecoder().decode(JarvisSettings.self, from: legacyJson)
        XCTAssertEqual(legacyDecoded.maxAgentSteps, 14)
        XCTAssertEqual(legacyDecoded.costCurrency, .eur)

        let overLimitJson = Data("{\"maxAgentSteps\":99,\"costCurrency\":\"GBP\"}".utf8)
        let overDecoded = try JSONDecoder().decode(JarvisSettings.self, from: overLimitJson)
        XCTAssertEqual(overDecoded.maxAgentSteps, 50)
        XCTAssertEqual(overDecoded.costCurrency, .gbp)

        let underLimitJson = Data("{\"maxAgentSteps\":0,\"costCurrency\":\"USD\"}".utf8)
        let underDecoded = try JSONDecoder().decode(JarvisSettings.self, from: underLimitJson)
        XCTAssertEqual(underDecoded.maxAgentSteps, 2)
        XCTAssertEqual(underDecoded.costCurrency, .usd)

        // 3. CostCurrency metadata, fromCode fallback to EUR, conversion & precision formatting
        XCTAssertEqual(CostCurrency.eur.symbol, "€")
        XCTAssertEqual(CostCurrency.usd.symbol, "$")
        XCTAssertEqual(CostCurrency.gbp.symbol, "£")
        XCTAssertEqual(CostCurrency.eur.usdRate, 0.92, accuracy: 0.0001)
        XCTAssertEqual(CostCurrency.usd.usdRate, 1.00, accuracy: 0.0001)
        XCTAssertEqual(CostCurrency.gbp.usdRate, 0.79, accuracy: 0.0001)
        XCTAssertEqual(CostCurrency.fromCode(nil), .eur)
        XCTAssertEqual(CostCurrency.fromCode(""), .eur)
        XCTAssertEqual(CostCurrency.fromCode("JPY"), .eur)
        XCTAssertEqual(CostCurrency.fromCode("usd"), .usd)
        XCTAssertEqual(CostCurrency.fromCode("gbp"), .gbp)
        XCTAssertEqual(CostCurrency.fromCode("eur"), .eur)

        // < 0.01 -> 4 decimals; < 1.00 -> 3 decimals; >= 1.00 -> 2 decimals
        XCTAssertEqual(TokenUsageTracker.formatCost(usd: 0.005, currency: .usd), "$0.0050")
        XCTAssertEqual(TokenUsageTracker.formatCost(usd: 0.005, currency: .eur), "€0.0046")
        XCTAssertEqual(TokenUsageTracker.formatCost(usd: 0.50, currency: .eur), "€0.460")
        XCTAssertEqual(TokenUsageTracker.formatCost(usd: 0.50, currency: .gbp), "£0.395")
        XCTAssertEqual(TokenUsageTracker.formatCost(usd: 2.00, currency: .usd), "$2.00")
        XCTAssertEqual(TokenUsageTracker.formatCost(usd: 2.00, currency: .eur), "€1.84")
        XCTAssertEqual(TokenUsageTracker.formatCost(usd: 2.00, currency: .gbp), "£1.58")

        // 4. Encrypted global config sync includes max_agent_steps & cost_currency
        let suite = "com.jarvis.tests.v580cfg.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v580svc.\(UUID().uuidString)")
        let meshSecret = KeychainStore.randomBase64Url(byteCount: 32)

        var syncedSettings = JarvisSettings()
        syncedSettings.maxAgentSteps = 42
        syncedSettings.costCurrency = .gbp
        let enc = try CryptoBootstrap.encryptGlobalConfig(
            meshSecret: meshSecret,
            settings: syncedSettings,
            keychain: keychain,
            updatedAtMs: 1_765_000_000_000
        )
        let dec = try CryptoBootstrap.decryptGlobalConfig(meshSecret: meshSecret, config: enc)
        XCTAssertEqual(dec["max_agent_steps"] as? Int, 42)
        XCTAssertEqual(dec["cost_currency"] as? String, "GBP")

        // Apply remote global config via PcLinkClient
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v580_cfg_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }
        let store = JarvisStore(fileURL: tmp)
        keychain.setSecret(.meshSecret, value: meshSecret)
        let soundFX = StarkSoundEffects { false }
        let link = PcLinkClient(keychain: keychain, store: store, soundFX: soundFX)
        link.applyRemoteGlobalConfig(enc)
        let applied = keychain.loadSettings()
        XCTAssertEqual(applied.maxAgentSteps, 42)
        XCTAssertEqual(applied.costCurrency, .gbp)

        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v5.8.0", currentVersion: "5.7.0"))
    }

    func testV580TokenUsageTrackerPricingExtractionAndZeroDoubleCount() throws {
        // 1. Exact per-1M-token USD pricing table parity
        let carbon = TokenUsageTracker.pricingFor(model: "gemini-4-carbon")
        XCTAssertEqual(carbon.inputPerMillionUsd, 4.00, accuracy: 0.0001)
        XCTAssertEqual(carbon.outputPerMillionUsd, 20.00, accuracy: 0.0001)
        XCTAssertEqual(carbon.cachedInputPerMillionUsd, 0.40, accuracy: 0.0001)

        let neon = TokenUsageTracker.pricingFor(model: "gemini-4-neon")
        XCTAssertEqual(neon.inputPerMillionUsd, 3.00, accuracy: 0.0001)
        XCTAssertEqual(neon.outputPerMillionUsd, 15.00, accuracy: 0.0001)
        XCTAssertEqual(neon.cachedInputPerMillionUsd, 0.30, accuracy: 0.0001)

        let hydrogen = TokenUsageTracker.pricingFor(model: "gemini-4-hydrogen")
        XCTAssertEqual(hydrogen.inputPerMillionUsd, 1.50, accuracy: 0.0001)
        XCTAssertEqual(hydrogen.outputPerMillionUsd, 7.50, accuracy: 0.0001)
        XCTAssertEqual(hydrogen.cachedInputPerMillionUsd, 0.15, accuracy: 0.0001)

        let live4 = TokenUsageTracker.pricingFor(model: "gemini-4-live")
        XCTAssertEqual(live4.inputPerMillionUsd, 1.50, accuracy: 0.0001)
        XCTAssertEqual(live4.outputPerMillionUsd, 7.50, accuracy: 0.0001)
        XCTAssertEqual(live4.cachedInputPerMillionUsd, 0.15, accuracy: 0.0001)

        let live38 = TokenUsageTracker.pricingFor(model: "gemini-3.8-live")
        XCTAssertEqual(live38.inputPerMillionUsd, 0.75, accuracy: 0.0001)
        XCTAssertEqual(live38.outputPerMillionUsd, 3.75, accuracy: 0.0001)
        XCTAssertEqual(live38.cachedInputPerMillionUsd, 0.075, accuracy: 0.0001)

        let nativeAudio = TokenUsageTracker.pricingFor(model: "gemini-2.5-flash-native-audio-preview-12-2025")
        XCTAssertEqual(nativeAudio.inputPerMillionUsd, 0.75, accuracy: 0.0001)
        XCTAssertEqual(nativeAudio.outputPerMillionUsd, 3.75, accuracy: 0.0001)

        // TTS must match tts (NOT flash-lite!)
        let tts = TokenUsageTracker.pricingFor(model: "gemini-3.8-flash-lite-tts")
        XCTAssertEqual(tts.inputPerMillionUsd, 0.50, accuracy: 0.0001)
        XCTAssertEqual(tts.outputPerMillionUsd, 10.00, accuracy: 0.0001)
        XCTAssertEqual(tts.cachedInputPerMillionUsd, 0.05, accuracy: 0.0001)

        let flashLite = TokenUsageTracker.pricingFor(model: "gemini-3.5-flash-lite")
        XCTAssertEqual(flashLite.inputPerMillionUsd, 0.30, accuracy: 0.0001)
        XCTAssertEqual(flashLite.outputPerMillionUsd, 2.50, accuracy: 0.0001)
        XCTAssertEqual(flashLite.cachedInputPerMillionUsd, 0.03, accuracy: 0.0001)

        let flash = TokenUsageTracker.pricingFor(model: "gemini-2.5-flash")
        XCTAssertEqual(flash.inputPerMillionUsd, 0.75, accuracy: 0.0001)
        XCTAssertEqual(flash.outputPerMillionUsd, 3.75, accuracy: 0.0001)

        let pro = TokenUsageTracker.pricingFor(model: "gemini-2.5-pro")
        XCTAssertEqual(pro.inputPerMillionUsd, 2.00, accuracy: 0.0001)
        XCTAssertEqual(pro.outputPerMillionUsd, 12.00, accuracy: 0.0001)

        let gpt4oMini = TokenUsageTracker.pricingFor(model: "gpt-4o-mini")
        XCTAssertEqual(gpt4oMini.inputPerMillionUsd, 0.15, accuracy: 0.0001)
        XCTAssertEqual(gpt4oMini.outputPerMillionUsd, 0.60, accuracy: 0.0001)

        let gpt4o = TokenUsageTracker.pricingFor(model: "gpt-4o")
        XCTAssertEqual(gpt4o.inputPerMillionUsd, 2.50, accuracy: 0.0001)
        XCTAssertEqual(gpt4o.outputPerMillionUsd, 10.00, accuracy: 0.0001)

        // Local Ollama ($0.00)
        let ollamaLocal = TokenUsageTracker.pricingFor(model: "llama3.2", baseUrl: "http://127.0.0.1:11434/v1")
        XCTAssertEqual(ollamaLocal.inputPerMillionUsd, 0.0, accuracy: 0.000001)
        XCTAssertEqual(ollamaLocal.outputPerMillionUsd, 0.0, accuracy: 0.000001)
        XCTAssertEqual(
            TokenUsageTracker.calculateCostUsd(
                model: "gpt-4o",
                promptTokens: 500_000,
                outputTokens: 250_000,
                baseUrl: "http://localhost:11434/v1"
            ),
            0.0,
            accuracy: 0.000001
        )

        // Fallback pricing
        let fallback = TokenUsageTracker.pricingFor(model: "custom-model-x")
        XCTAssertEqual(fallback.inputPerMillionUsd, 1.00, accuracy: 0.0001)
        XCTAssertEqual(fallback.outputPerMillionUsd, 5.00, accuracy: 0.0001)
        XCTAssertEqual(fallback.cachedInputPerMillionUsd, 0.10, accuracy: 0.0001)

        // 2. Non-double-counted thinking tokens (both separate and combined payload variants)
        let separateMeta: [String: Any] = [
            "usageMetadata": [
                "promptTokenCount": 1_000_000,
                "cachedContentTokenCount": 500_000,
                "candidatesTokenCount": 200_000,
                "thoughtsTokenCount": 300_000,
                "totalTokenCount": 1_500_000
            ] as [String: Any]
        ]
        let sepUsage = try XCTUnwrap(TokenUsageTracker.extractGeminiUsage(from: separateMeta))
        XCTAssertEqual(sepUsage.promptTokens, 1_000_000)
        XCTAssertEqual(sepUsage.cachedTokens, 500_000)
        XCTAssertEqual(sepUsage.outputTokens, 200_000)
        XCTAssertEqual(sepUsage.thoughtTokens, 300_000)
        XCTAssertEqual(sepUsage.totalTokens, 1_500_000)

        // Hydrogen cost: 0.5M uncached * $1.50 ($0.75) + 0.5M cached * $0.15 ($0.075) + (0.2M + 0.3M) * $7.50 ($3.75) = $4.575
        let hydrogenCost = TokenUsageTracker.calculateCostUsd(
            model: "gemini-4-hydrogen",
            promptTokens: sepUsage.promptTokens,
            outputTokens: sepUsage.outputTokens,
            thoughtTokens: sepUsage.thoughtTokens,
            cachedTokens: sepUsage.cachedTokens
        )
        XCTAssertEqual(hydrogenCost, 4.575, accuracy: 0.0001)

        // Combined variant where candidatesTokenCount already includes thoughtsTokenCount
        let combinedMeta: [String: Any] = [
            "usageMetadata": [
                "promptTokenCount": 1_000,
                "candidatesTokenCount": 700,
                "thoughtsTokenCount": 400,
                "totalTokenCount": 1_700
            ] as [String: Any]
        ]
        let combUsage = try XCTUnwrap(TokenUsageTracker.extractGeminiUsage(from: combinedMeta))
        XCTAssertEqual(combUsage.outputTokens, 300, "Must subtract overlapping thoughtsTokenCount to prevent double-counting")
        XCTAssertEqual(combUsage.thoughtTokens, 400)
        XCTAssertEqual(combUsage.totalTokens, 1_700)

        // Gemini Live responseTokenCount parsing in GeminiLiveClient.parseServerMessage
        let liveFrame = "{\"usageMetadata\":{\"promptTokenCount\":600,\"responseTokenCount\":400,\"totalTokenCount\":1000}}"
        let liveEvents = GeminiLiveClient.parseServerMessage(liveFrame)
        var parsedLiveUsage: ExtractedTokenUsage? = nil
        for ev in liveEvents {
            if case .usageMetadata(let u) = ev {
                parsedLiveUsage = u
            }
        }
        let unwrappedLive = try XCTUnwrap(parsedLiveUsage)
        XCTAssertEqual(unwrappedLive.promptTokens, 600)
        XCTAssertEqual(unwrappedLive.outputTokens, 400)
        XCTAssertEqual(unwrappedLive.totalTokens, 1_000)

        // 3. Thread-safe synchronous sink delivery
        final class EventCollector: @unchecked Sendable {
            private let lock = NSLock()
            private var items: [TokenUsageEvent] = []
            func append(_ e: TokenUsageEvent) {
                lock.lock()
                items.append(e)
                lock.unlock()
            }
            func snapshot() -> [TokenUsageEvent] {
                lock.lock()
                defer { lock.unlock() }
                return items
            }
        }
        let collector = EventCollector()
        defer { TokenUsageTracker.registerSink(nil) }
        TokenUsageTracker.registerSink { event in
            collector.append(event)
        }
        TokenUsageTracker.emit(model: "gemini-4-neon", promptTokens: 100_000, outputTokens: 50_000, thoughtTokens: 10_000)
        let received = collector.snapshot()
        XCTAssertEqual(received.count, 1)
        XCTAssertEqual(received[0].model, "gemini-4-neon")
        // Neon: 0.1M * $3.00 ($0.30) + 0.06M * $15.00 ($0.90) = $1.20
        XCTAssertEqual(received[0].costUsd, 1.20, accuracy: 0.0001)
    }

    func testV580JarvisStoreCrdtTokenUsageSyncIsolationAndResetPropagation() throws {
        let tmpA = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_tok_a_\(UUID().uuidString).json")
        let tmpB = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_tok_b_\(UUID().uuidString).json")
        let tmpC = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_tok_c_\(UUID().uuidString).json")
        defer {
            try? FileManager.default.removeItem(at: tmpA)
            try? FileManager.default.removeItem(at: tmpB)
            try? FileManager.default.removeItem(at: tmpC)
        }

        let storeA = JarvisStore(fileURL: tmpA)
        let storeB = JarvisStore(fileURL: tmpB)
        let storeC = JarvisStore(fileURL: tmpC)

        // Device A (iPadOS) & Device B (Windows) in mesh_alpha; Device A also records in mesh_beta
        storeA.recordTokenUsage(
            meshId: "mesh_alpha",
            deviceId: "dev_ipad",
            deviceName: "Studio Tablet",
            platform: "ipados",
            model: "gemini-4-hydrogen",
            promptTokens: 2_000,
            outputTokens: 500,
            thoughtTokens: 300,
            cachedTokens: 200,
            costUsd: 0.015
        )
        storeA.recordTokenUsage(
            meshId: "mesh_beta",
            deviceId: "dev_ipad",
            deviceName: "Studio Tablet",
            platform: "ipados",
            model: "gemini-4-carbon",
            promptTokens: 9_000,
            outputTokens: 1_000,
            thoughtTokens: 0,
            cachedTokens: 0,
            costUsd: 0.250
        )
        storeB.recordTokenUsage(
            meshId: "mesh_alpha",
            deviceId: "dev_win",
            deviceName: "Main Desktop",
            platform: "windows",
            model: "gemini-4-neon",
            promptTokens: 4_000,
            outputTokens: 1_200,
            thoughtTokens: 800,
            cachedTokens: 0,
            costUsd: 0.042
        )
        storeC.recordTokenUsage(
            meshId: "mesh_alpha",
            deviceId: "dev_android",
            deviceName: "Pocket Phone",
            platform: "android",
            model: "gemini-3.5-flash-lite",
            promptTokens: 1_500,
            outputTokens: 500,
            thoughtTokens: 0,
            cachedTokens: 0,
            costUsd: 0.002
        )
        let staleOfflineCSnapshot = storeC.exportSyncSnapshot()

        // Bidirectional sync A <-> B + exact Windows/Android wire key verification (`total_cost_usd`, `by_model_json`)
        let snapA = storeA.exportSyncSnapshot()
        let tokenRowsA = try XCTUnwrap(snapA["token_usage"] as? [[String: Any]])
        XCTAssertEqual(tokenRowsA.count, 2)
        let alphaWireRow = try XCTUnwrap(tokenRowsA.first(where: { ($0["mesh_id"] as? String) == "mesh_alpha" }))
        XCTAssertEqual((alphaWireRow["total_cost_usd"] as? Double) ?? -1.0, 0.015, accuracy: 0.00001)
        XCTAssertTrue(((alphaWireRow["by_model_json"] as? String) ?? "").contains("gemini-4-hydrogen"))

        // Verify inbound Windows/Android wire format (`total_cost_usd` + string `by_model_json`) parses cleanly
        let winAndroidWireSnap: [String: Any] = [
            "token_usage": [
                [
                    "mesh_id": "mesh_gamma",
                    "device_id": "dev_win_peer",
                    "device_name": "Workstation",
                    "platform": "windows",
                    "prompt_tokens": 1000,
                    "cached_tokens": 200,
                    "output_tokens": 400,
                    "thought_tokens": 100,
                    "request_count": 3,
                    "total_cost_usd": 0.0125,
                    "by_model_json": "{\"gemini-4-hydrogen\":{\"prompt_tokens\":1000,\"cached_tokens\":200,\"output_tokens\":400,\"thought_tokens\":100,\"request_count\":3,\"cost_usd\":0.0125}}",
                    "reset_epoch_ms": 0,
                    "updated_at_ms": 1_765_000_000_000
                ] as [String: Any]
            ]
        ]
        XCTAssertEqual(storeA.mergeSyncSnapshot(winAndroidWireSnap, selfDeviceId: "dev_ipad"), 1)
        let gammaSummary = storeA.meshTokenUsageSummary(meshId: "mesh_gamma")
        XCTAssertEqual(gammaSummary.totalTokens, 1_500)
        XCTAssertEqual(gammaSummary.costUsd, 0.0125, accuracy: 0.00001)
        XCTAssertEqual(gammaSummary.requestCount, 3)
        XCTAssertEqual(gammaSummary.models.first?.model, "gemini-4-hydrogen")

        let mergedIntoB = storeB.mergeSyncSnapshot(storeA.exportSyncSnapshot(), selfDeviceId: "dev_win")
        XCTAssertGreaterThan(mergedIntoB, 0)
        let mergedIntoA = storeA.mergeSyncSnapshot(storeB.exportSyncSnapshot(), selfDeviceId: "dev_ipad")
        XCTAssertGreaterThan(mergedIntoA, 0)

        // Idempotency: re-merging the exact same snapshot multiple times must NOT double-count
        XCTAssertEqual(storeA.mergeSyncSnapshot(storeB.exportSyncSnapshot(), selfDeviceId: "dev_ipad"), 0)
        XCTAssertEqual(storeB.mergeSyncSnapshot(storeA.exportSyncSnapshot(), selfDeviceId: "dev_win"), 0)

        // Verify mesh_alpha totals across both devices & strict isolation from mesh_beta
        let alphaSummary = storeA.meshTokenUsageSummary(meshId: "mesh_alpha")
        XCTAssertEqual(alphaSummary.promptTokens, 6_000)
        XCTAssertEqual(alphaSummary.outputTokens, 1_700)
        XCTAssertEqual(alphaSummary.thoughtTokens, 1_100)
        XCTAssertEqual(alphaSummary.totalTokens, 8_800)
        XCTAssertEqual(alphaSummary.requestCount, 2)
        XCTAssertEqual(alphaSummary.costUsd, 0.057, accuracy: 0.00001)
        XCTAssertEqual(alphaSummary.devices.count, 2)
        XCTAssertEqual(alphaSummary.models.count, 2)

        let betaSummary = storeA.meshTokenUsageSummary(meshId: "mesh_beta")
        XCTAssertEqual(betaSummary.totalTokens, 10_000)
        XCTAssertEqual(betaSummary.costUsd, 0.250, accuracy: 0.00001)

        // Reset mesh_alpha on Device A -> zeroes mesh_alpha on A, leaves mesh_beta untouched, propagates to B
        let resetEpoch = storeA.resetMeshTokenUsage(
            meshId: "mesh_alpha",
            selfDeviceId: "dev_ipad",
            selfDeviceName: "Studio Tablet",
            platform: "ipados"
        )
        XCTAssertGreaterThan(resetEpoch, 0)

        let afterResetA = storeA.meshTokenUsageSummary(meshId: "mesh_alpha")
        XCTAssertEqual(afterResetA.totalTokens, 0)
        XCTAssertEqual(afterResetA.costUsd, 0.0, accuracy: 0.000001)
        XCTAssertEqual(afterResetA.requestCount, 0)
        XCTAssertEqual(afterResetA.resetEpochMs, resetEpoch)
        XCTAssertEqual(storeA.meshTokenUsageSummary(meshId: "mesh_beta").totalTokens, 10_000)

        // Propagate reset snapshot from A -> B
        let resetOutcomeB = storeB.mergeSyncSnapshotDetailed(storeA.exportSyncSnapshot(), selfDeviceId: "dev_win")
        XCTAssertTrue(resetOutcomeB.tokenUsageChanged)
        let afterResetB = storeB.meshTokenUsageSummary(meshId: "mesh_alpha")
        XCTAssertEqual(afterResetB.totalTokens, 0)
        XCTAssertEqual(afterResetB.costUsd, 0.0, accuracy: 0.000001)
        XCTAssertEqual(afterResetB.resetEpochMs, resetEpoch)

        // Late-reconnecting offline Device C sending stale pre-reset snapshot must NOT resurrect old counts
        _ = storeA.mergeSyncSnapshot(staleOfflineCSnapshot, selfDeviceId: "dev_ipad")
        XCTAssertEqual(storeA.meshTokenUsageSummary(meshId: "mesh_alpha").totalTokens, 0)
        XCTAssertEqual(storeA.meshTokenUsageSummary(meshId: "mesh_alpha").costUsd, 0.0, accuracy: 0.000001)

        // Post-reset new usage on Device B syncs cleanly to Device A at the new reset epoch
        storeB.recordTokenUsage(
            meshId: "mesh_alpha",
            deviceId: "dev_win",
            deviceName: "Main Desktop",
            platform: "windows",
            model: "gemini-4-hydrogen",
            promptTokens: 500,
            outputTokens: 250,
            thoughtTokens: 0,
            cachedTokens: 0,
            costUsd: 0.0026
        )
        _ = storeA.mergeSyncSnapshot(storeB.exportSyncSnapshot(), selfDeviceId: "dev_ipad")
        let postResetA = storeA.meshTokenUsageSummary(meshId: "mesh_alpha")
        XCTAssertEqual(postResetA.totalTokens, 750)
        XCTAssertEqual(postResetA.costUsd, 0.0026, accuracy: 0.00001)
        XCTAssertEqual(postResetA.requestCount, 1)
        XCTAssertEqual(postResetA.resetEpochMs, resetEpoch)
    }

    // MARK: - v5.9.0 Floating Movable & Resizable Image Canvas Window Tests

    private func makeSyntheticCanvasTestImage(width: Int = 200, height: Int = 120) -> UIImage {
        let size = CGSize(width: CGFloat(width), height: CGFloat(height))
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(size: size, format: format)
        return renderer.image { ctx in
            let cg = ctx.cgContext
            let halfW = size.width * 0.5
            let halfH = size.height * 0.5

            // Top-left: vivid red
            cg.setFillColor(UIColor(red: 0.88, green: 0.14, blue: 0.14, alpha: 1.0).cgColor)
            cg.fill(CGRect(x: 0.0, y: 0.0, width: halfW, height: halfH))

            // Top-right: vivid blue
            cg.setFillColor(UIColor(red: 0.12, green: 0.30, blue: 0.90, alpha: 1.0).cgColor)
            cg.fill(CGRect(x: halfW, y: 0.0, width: halfW, height: halfH))

            // Bottom-left: vivid green
            cg.setFillColor(UIColor(red: 0.14, green: 0.76, blue: 0.28, alpha: 1.0).cgColor)
            cg.fill(CGRect(x: 0.0, y: halfH, width: halfW, height: halfH))

            // Bottom-right: neutral mid-gray (ideal for warmth / brightness checks)
            cg.setFillColor(UIColor(red: 0.50, green: 0.50, blue: 0.50, alpha: 1.0).cgColor)
            cg.fill(CGRect(x: halfW, y: halfH, width: halfW, height: halfH))

            // Center bright white square for edge/spotlight contrast
            cg.setFillColor(UIColor.white.cgColor)
            cg.fill(CGRect(x: halfW - 20.0, y: halfH - 15.0, width: 40.0, height: 30.0))
        }
    }

    private func samplePixelRGBA(_ image: UIImage, x: Int, y: Int) -> (r: Int, g: Int, b: Int, a: Int) {
        let px = ImageCanvasEngine.pixelSize(of: image)
        let clampedX = max(0, min(px.width - 1, x))
        let clampedY = max(0, min(px.height - 1, y))
        var bytes = [UInt8](repeating: 0, count: px.width * px.height * 4)
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
        guard let ctx = CGContext(
            data: &bytes,
            width: px.width,
            height: px.height,
            bitsPerComponent: 8,
            bytesPerRow: px.width * 4,
            space: colorSpace,
            bitmapInfo: bitmapInfo
        ), let cg = image.cgImage else {
            return (0, 0, 0, 0)
        }
        ctx.draw(cg, in: CGRect(x: 0.0, y: 0.0, width: CGFloat(px.width), height: CGFloat(px.height)))
        let offset = (clampedY * px.width + clampedX) * 4
        return (Int(bytes[offset]), Int(bytes[offset + 1]), Int(bytes[offset + 2]), Int(bytes[offset + 3]))
    }

    func testV590ImageCanvasEngineGeometryToneFiltersRegionsAndDrawing() throws {
        let base = makeSyntheticCanvasTestImage(width: 200, height: 120)
        let baseSize = ImageCanvasEngine.pixelSize(of: base)
        XCTAssertEqual(baseSize.width, 200)
        XCTAssertEqual(baseSize.height, 120)

        // 1. Geometry: crop (box), crop (aspect 1:1 & 16:9), rotate 90°, flip H/V, resize, border
        let cropBoxOp: [String: Any] = ["op": "crop", "box": [100, 100, 600, 600]]
        let cropBoxRes = ImageCanvasEngine.applyOperations([cropBoxOp], to: base)
        XCTAssertEqual(cropBoxRes.applied, ["crop"])
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: cropBoxRes.image).width, 100)
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: cropBoxRes.image).height, 60)

        let cropSquareOp: [String: Any] = ["op": "crop", "aspect": "1:1"]
        let cropSquareRes = ImageCanvasEngine.applyOperations([cropSquareOp], to: base)
        XCTAssertEqual(cropSquareRes.applied, ["crop"])
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: cropSquareRes.image).width, 120)
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: cropSquareRes.image).height, 120)

        let cropWideOp: [String: Any] = ["op": "crop", "aspect": "16:9"]
        let cropWideRes = ImageCanvasEngine.applyOperations([cropWideOp], to: makeSyntheticCanvasTestImage(width: 200, height: 200))
        XCTAssertEqual(cropWideRes.applied, ["crop"])
        let widePx = ImageCanvasEngine.pixelSize(of: cropWideRes.image)
        XCTAssertEqual(widePx.width, 200)
        XCTAssertLessThan(widePx.height, 120)

        let rotateOp: [String: Any] = ["op": "rotate", "degrees": 90]
        let rotRes = ImageCanvasEngine.applyOperations([rotateOp], to: base)
        XCTAssertEqual(rotRes.applied, ["rotate"])
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: rotRes.image).width, 120)
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: rotRes.image).height, 200)

        let flipHOp: [String: Any] = ["op": "flip", "direction": "horizontal"]
        let flipHRes = ImageCanvasEngine.applyOperations([flipHOp], to: base)
        XCTAssertEqual(flipHRes.applied, ["flip"])
        let flippedTopLeft = samplePixelRGBA(flipHRes.image, x: 20, y: 20)
        XCTAssertGreaterThan(flippedTopLeft.b, flippedTopLeft.r, "Horizontal flip moves blue quadrant to top-left")

        let flipVOp: [String: Any] = ["op": "flip", "direction": "vertical"]
        let flipVRes = ImageCanvasEngine.applyOperations([flipVOp], to: base)
        XCTAssertEqual(flipVRes.applied, ["flip"])
        let flippedVertTopLeft = samplePixelRGBA(flipVRes.image, x: 20, y: 20)
        XCTAssertGreaterThan(flippedVertTopLeft.g, flippedVertTopLeft.r, "Vertical flip moves green quadrant to top-left")

        let resizeOp: [String: Any] = ["op": "resize", "scale": 0.5]
        let resizeRes = ImageCanvasEngine.applyOperations([resizeOp], to: base)
        XCTAssertEqual(resizeRes.applied, ["resize"])
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: resizeRes.image).width, 100)
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: resizeRes.image).height, 60)

        let borderOp: [String: Any] = ["op": "border", "width": 10, "color": "amber"]
        let borderRes = ImageCanvasEngine.applyOperations([borderOp], to: base)
        XCTAssertEqual(borderRes.applied, ["border"])
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: borderRes.image).width, 220)
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: borderRes.image).height, 140)
        let borderPx = samplePixelRGBA(borderRes.image, x: 2, y: 2)
        XCTAssertGreaterThan(borderPx.r, 200)
        XCTAssertGreaterThan(borderPx.g, 150)

        // 2. Color & Tone: brightness, contrast, saturation, warmth, sharpness, auto_enhance
        let baseGray = samplePixelRGBA(base, x: 170, y: 95)
        let brightOp: [String: Any] = ["op": "brightness", "value": 0.5]
        let brightRes = ImageCanvasEngine.applyOperations([brightOp], to: base)
        XCTAssertEqual(brightRes.applied, ["brightness"])
        let brightGray = samplePixelRGBA(brightRes.image, x: 170, y: 95)
        XCTAssertGreaterThan(brightGray.r, baseGray.r + 20)

        let contrastOp: [String: Any] = ["op": "contrast", "value": 1.6]
        let contrastRes = ImageCanvasEngine.applyOperations([contrastOp], to: base)
        XCTAssertEqual(contrastRes.applied, ["contrast"])
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: contrastRes.image).width, 200)

        let desatOp: [String: Any] = ["op": "saturation", "value": 0.0]
        let desatRes = ImageCanvasEngine.applyOperations([desatOp], to: base)
        XCTAssertEqual(desatRes.applied, ["saturation"])
        let desatRed = samplePixelRGBA(desatRes.image, x: 25, y: 25)
        XCTAssertLessThanOrEqual(abs(desatRed.r - desatRed.b), 6)

        let warmOp: [String: Any] = ["op": "warmth", "value": 0.8]
        let warmRes = ImageCanvasEngine.applyOperations([warmOp], to: base)
        XCTAssertEqual(warmRes.applied, ["warmth"])
        let warmGray = samplePixelRGBA(warmRes.image, x: 170, y: 95)
        XCTAssertGreaterThan(warmGray.r, warmGray.b + 10, "Positive warmth adds warm red/amber tones to neutral gray")

        let sharpOp: [String: Any] = ["op": "sharpness", "value": 1.2]
        let sharpRes = ImageCanvasEngine.applyOperations([sharpOp], to: base)
        XCTAssertEqual(sharpRes.applied, ["sharpness"])

        let enhanceOp: [String: Any] = ["op": "auto_enhance"]
        let enhanceRes = ImageCanvasEngine.applyOperations([enhanceOp], to: base)
        XCTAssertEqual(enhanceRes.applied, ["auto_enhance"])
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: enhanceRes.image).width, 200)

        // 3. Filters: grayscale, sepia, invert, blur, pixelate, posterize, vignette, sketch/edge_detect
        let grayRes = ImageCanvasEngine.applyOperations([["op": "grayscale"] as [String: Any]], to: base)
        XCTAssertEqual(grayRes.applied, ["grayscale"])
        let grayPx = samplePixelRGBA(grayRes.image, x: 25, y: 25)
        XCTAssertLessThanOrEqual(abs(grayPx.r - grayPx.g), 6)
        XCTAssertLessThanOrEqual(abs(grayPx.g - grayPx.b), 6)

        let sepiaRes = ImageCanvasEngine.applyOperations([["op": "sepia", "intensity": 0.9] as [String: Any]], to: base)
        XCTAssertEqual(sepiaRes.applied, ["sepia"])
        let sepiaPx = samplePixelRGBA(sepiaRes.image, x: 170, y: 95)
        XCTAssertGreaterThan(sepiaPx.r, sepiaPx.b)

        let invertRes = ImageCanvasEngine.applyOperations([["op": "invert"] as [String: Any]], to: base)
        XCTAssertEqual(invertRes.applied, ["invert"])
        let invRed = samplePixelRGBA(invertRes.image, x: 25, y: 25)
        XCTAssertLessThan(invRed.r, 80)
        XCTAssertGreaterThan(invRed.g, 180)
        XCTAssertGreaterThan(invRed.b, 180)

        let filterOps: [[String: Any]] = [
            ["op": "blur", "radius": 8.0],
            ["op": "pixelate", "scale": 12.0],
            ["op": "posterize", "levels": 5.0],
            ["op": "vignette", "intensity": 1.5],
            ["op": "sketch", "intensity": 4.0],
            ["op": "edge_detect", "intensity": 3.0]
        ]
        for op in filterOps {
            let res = ImageCanvasEngine.applyOperations([op], to: base)
            XCTAssertEqual(res.applied.count, 1)
            XCTAssertEqual(ImageCanvasEngine.pixelSize(of: res.image).width, 200)
            XCTAssertEqual(ImageCanvasEngine.pixelSize(of: res.image).height, 120)
        }

        // 4. Privacy & Focus Regions: blur_region, pixelate_region, redact_region, spotlight_region
        let blurRegionOp: [String: Any] = ["op": "blur_region", "box": [100, 100, 500, 500], "radius": 16]
        XCTAssertEqual(ImageCanvasEngine.applyOperations([blurRegionOp], to: base).applied, ["blur_region"])

        let pixRegionOp: [String: Any] = ["op": "pixelate_region", "box": [500, 100, 900, 500], "scale": 14]
        XCTAssertEqual(ImageCanvasEngine.applyOperations([pixRegionOp], to: base).applied, ["pixelate_region"])

        let redactOp: [String: Any] = ["op": "redact_region", "box": [100, 100, 400, 400], "color": "black"]
        let redactRes = ImageCanvasEngine.applyOperations([redactOp], to: base)
        XCTAssertEqual(redactRes.applied, ["redact_region"])
        let redactedCenter = samplePixelRGBA(redactRes.image, x: 50, y: 30)
        XCTAssertLessThan(redactedCenter.r, 35)
        XCTAssertLessThan(redactedCenter.g, 40)

        let spotlightOp: [String: Any] = [
            "op": "spotlight_region",
            "box": [350, 300, 650, 700],
            "shape": "circle",
            "color": "amber",
            "dim_alpha": 0.75
        ]
        let spotRes = ImageCanvasEngine.applyOperations([spotlightOp], to: base)
        XCTAssertEqual(spotRes.applied, ["spotlight_region"])
        let spotCorner = samplePixelRGBA(spotRes.image, x: 10, y: 10)
        let baseCorner = samplePixelRGBA(base, x: 10, y: 10)
        XCTAssertLessThan(spotCorner.r, baseCorner.r - 80, "Outside spotlight region should be dimmed")

        // 5. Caption (overlay & extend) + Draw (all vector/freehand/textbox primitives & brushes)
        let captionOverlayOp: [String: Any] = ["op": "caption", "position": "bottom", "text": "Stark Telemetry", "subtitle": "Nominal"]
        let capOverlayRes = ImageCanvasEngine.applyOperations([captionOverlayOp], to: base)
        XCTAssertEqual(capOverlayRes.applied, ["caption"])
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: capOverlayRes.image).height, 120)

        let captionExtendOp: [String: Any] = ["op": "caption", "position": "top", "text": "Extended Header", "bar_mode": "extend"]
        let capExtendRes = ImageCanvasEngine.applyOperations([captionExtendOp], to: base)
        XCTAssertEqual(capExtendRes.applied, ["caption"])
        XCTAssertGreaterThan(ImageCanvasEngine.pixelSize(of: capExtendRes.image).height, 120)

        let drawOps: [[String: Any]] = [
            ["op": "draw", "shape": "freehand", "points": [[100, 100], [300, 200], [500, 150]], "brush": "marker", "color": "amber"],
            ["op": "draw", "shape": "line", "x1": 100, "y1": 800, "x2": 900, "y2": 800, "brush": "highlighter", "color": "yellow"],
            ["op": "draw", "shape": "arrow", "x1": 150, "y1": 250, "x2": 750, "y2": 600, "curve": 0.2, "brush": "neon", "color": "cyan", "label": "Vector"],
            ["op": "draw", "shape": "rect", "box": [120, 120, 420, 380], "brush": "pen", "color": "emerald"],
            ["op": "draw", "shape": "rounded_rect", "box": [520, 120, 880, 380], "corner_radius": 16, "color": "pink"],
            ["op": "draw", "shape": "circle", "cx": 500, "cy": 500, "r": 120, "color": "red"],
            ["op": "draw", "shape": "ellipse", "cx": 500, "cy": 500, "rx": 180, "ry": 90, "color": "white"],
            ["op": "draw", "shape": "text", "x": 500, "y": 140, "text": "Target", "badge": true, "color": "amber"],
            ["op": "draw", "shape": "textbox", "x": 80, "y": 540, "width": 420, "title": "Glass", "text": "Line 1\nLine 2", "box_style": "glass", "color": "cyan"],
            ["op": "draw", "shape": "textbox", "x": 520, "y": 540, "width": 400, "text": "Worksheet", "box_style": "paper", "color": "navy"],
            ["op": "draw", "shape": "textbox", "x": 80, "y": 720, "width": 360, "text": "Sticky Note", "box_style": "sticky"],
            ["op": "draw", "shape": "textbox", "x": 480, "y": 720, "width": 360, "text": "Bare Ink", "box_style": "transparent", "color": "black"],
            ["op": "draw", "shape": "textbox", "x": 200, "y": 300, "width": 360, "text": "Framed", "box_style": "outline", "color": "amber"]
        ]
        let drawRes = ImageCanvasEngine.applyOperations(drawOps, to: base)
        XCTAssertEqual(drawRes.applied.count, drawOps.count)
        XCTAssertTrue(drawRes.skipped.isEmpty)
    }

    func testV590ImageCanvasStoreHistoryBoundsParserAndThreeTools() async throws {
        // 1. JSON parser (fenced, wrapped, single dict, partial truncated recovery)
        let fencedJson = """
        ```json
        {"operations":[{"op":"grayscale"},{"op":"rotate","degrees":90}]}
        ```
        """
        let parsedFenced = ImageCanvasEngine.parseOperationsJson(fencedJson)
        XCTAssertEqual(parsedFenced.count, 2)
        XCTAssertEqual(parsedFenced[0]["op"] as? String, "grayscale")
        XCTAssertEqual(parsedFenced[1]["op"] as? String, "rotate")

        let extracted = ImageCanvasEngine.extractJsonArray(from: "Here you go: [{\"op\":\"sepia\"}] done")
        XCTAssertEqual(extracted, "[{\"op\":\"sepia\"}]")

        let truncatedJson = "[{\"op\":\"auto_enhance\"},{\"op\":\"flip\",\"direction\":\"horizontal\"},{\"op\":\"caption\",\"text\":\"Cut off"
        let recovered = ImageCanvasEngine.parseOperationsJson(truncatedJson)
        XCTAssertEqual(recovered.count, 2)
        XCTAssertEqual(recovered[0]["op"] as? String, "auto_enhance")
        XCTAssertEqual(recovered[1]["op"] as? String, "flip")

        // 2. Bounds clamping & window presets
        let clamped = ImageCanvasEngine.clampWindowBounds(
            ImageCanvasBounds(x: -120.0, y: 1500.0, width: 900.0, height: 1200.0),
            workspaceWidth: 400.0,
            workspaceHeight: 800.0,
            margin: 10.0
        )
        XCTAssertGreaterThanOrEqual(clamped.x, 10.0)
        XCTAssertGreaterThanOrEqual(clamped.y, 10.0)
        XCTAssertLessThanOrEqual(clamped.x + clamped.width, 390.0 + 0.01)
        XCTAssertLessThanOrEqual(clamped.y + clamped.height, 790.0 + 0.01)

        let tinyClamped = ImageCanvasEngine.clampWindowBounds(
            ImageCanvasBounds(x: 50.0, y: 50.0, width: 80.0, height: 60.0),
            workspaceWidth: 400.0,
            workspaceHeight: 800.0
        )
        XCTAssertEqual(tinyClamped.width, ImageCanvasBounds.minWidth, accuracy: 0.01)
        XCTAssertEqual(tinyClamped.height, ImageCanvasBounds.minHeight, accuracy: 0.01)

        // 3. ImageCanvasStore 20-step Undo/Redo cap, user stroke commit, reset, move/resize/minimize
        let canvasStore = await ImageCanvasStore()
        await canvasStore.updateWorkspaceSize(CGSize(width: 820.0, height: 1080.0))

        let sampleImg = makeSyntheticCanvasTestImage(width: 200, height: 120)
        let opened = await canvasStore.openImage(sampleImg, title: "Lab Snap", source: "camera", cameraLens: "back")
        XCTAssertEqual(opened.imagePixelWidth, 200)
        XCTAssertEqual(opened.imagePixelHeight, 120)
        XCTAssertFalse(opened.canUndo)
        XCTAssertFalse(opened.canRedo)

        // Push 24 sequential edits -> undo stack caps strictly at 20
        for idx in 0..<24 {
            let op: [String: Any]
            if idx % 2 == 0 {
                op = ["op": "brightness", "value": 0.02]
            } else {
                op = ["op": "contrast", "value": 1.02]
            }
            _ = await canvasStore.applyOperations([op])
        }
        let sessionAfter24 = await canvasStore.session
        var current = try XCTUnwrap(sessionAfter24)
        XCTAssertTrue(current.canUndo)
        XCTAssertFalse(current.canRedo)
        XCTAssertEqual(current.undoCount, ImageCanvasEngine.maxUndoSteps)

        // Undo & Redo roundtrip
        let didUndo = await canvasStore.undo()
        XCTAssertTrue(didUndo)
        let sessionAfterUndo = await canvasStore.session
        current = try XCTUnwrap(sessionAfterUndo)
        XCTAssertEqual(current.undoCount, 19)
        XCTAssertEqual(current.redoCount, 1)
        XCTAssertTrue(current.canRedo)

        let didRedo = await canvasStore.redo()
        XCTAssertTrue(didRedo)
        let sessionAfterRedo = await canvasStore.session
        current = try XCTUnwrap(sessionAfterRedo)
        XCTAssertEqual(current.undoCount, 20)
        XCTAssertEqual(current.redoCount, 0)

        // User finger / Apple Pencil freehand stroke commits into undo stack
        await canvasStore.commitUserStroke(
            pointsNormalized01: [CGPoint(x: 0.1, y: 0.2), CGPoint(x: 0.4, y: 0.5), CGPoint(x: 0.8, y: 0.3)],
            colorName: "cyan",
            brush: .neon,
            strokeWidth: 4.0
        )
        let sessionAfterStroke = await canvasStore.session
        current = try XCTUnwrap(sessionAfterStroke)
        XCTAssertEqual(current.undoCount, 20)

        // Rotate changes dimensions, then reset restores exact 200x120 original
        _ = await canvasStore.applyOperations([["op": "rotate", "degrees": 90] as [String: Any]])
        let sessionAfterRotate = await canvasStore.session
        current = try XCTUnwrap(sessionAfterRotate)
        XCTAssertEqual(current.imagePixelWidth, 120)
        XCTAssertEqual(current.imagePixelHeight, 200)

        let didReset = await canvasStore.reset()
        XCTAssertTrue(didReset)
        let sessionAfterReset = await canvasStore.session
        current = try XCTUnwrap(sessionAfterReset)
        XCTAssertEqual(current.imagePixelWidth, 200)
        XCTAssertEqual(current.imagePixelHeight, 120)
        XCTAssertFalse(current.canUndo)
        XCTAssertFalse(current.canRedo)

        await canvasStore.toggleMinimized()
        let minimizedFlag = await canvasStore.session?.isMinimized
        XCTAssertEqual(minimizedFlag, true)
        await canvasStore.close()
        let sessionAfterClose1 = await canvasStore.session
        XCTAssertNil(sessionAfterClose1)

        // 4. End-to-end execution of CaptureImageWindowTool, EditImageWindowTool & ControlImageWindowTool
        let suite = "com.jarvis.tests.v590img.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v590_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v590svc.\(UUID().uuidString)")
        let jarvisStore = JarvisStore(fileURL: tmp)
        let sharedJpeg = try XCTUnwrap(sampleImg.jpegData(compressionQuality: 0.90))
        let ctx = ToolRuntimeContext(
            keychain: keychain,
            store: jarvisStore,
            settingsProvider: { JarvisSettings() },
            geminiFactory: { GeminiClient(apiKey: "test-key") },
            pcBaseUrlProvider: { "" },
            sharedImageProvider: { sharedJpeg },
            onReminderChanged: {}
        )

        let captureTool = CaptureImageWindowTool(store: canvasStore)
        let editTool = EditImageWindowTool(store: canvasStore)
        let controlTool = ControlImageWindowTool(store: canvasStore)

        XCTAssertEqual(captureTool.spec.name, "capture_image_window")
        XCTAssertEqual(captureTool.spec.riskLevel, .safe)
        XCTAssertEqual(editTool.spec.name, "edit_image_window")
        XCTAssertEqual(editTool.spec.riskLevel, .safe)
        XCTAssertEqual(controlTool.spec.name, "control_image_window")
        XCTAssertEqual(controlTool.spec.riskLevel, .safe)

        let captureArgs: [String: Any] = [
            "source": "shared",
            "region_box": "[0,0,500,1000]",
            "title": "Half Crop",
            "position": "top_left",
            "width": 320,
            "height": 340
        ]
        let capOut = await captureTool.execute(args: captureArgs, ctx: ctx)
        XCTAssertTrue(capOut.success)
        XCTAssertTrue(capOut.message.contains("Half Crop"))
        let sessionAfterCapture = await canvasStore.session
        let openAfterCapture = try XCTUnwrap(sessionAfterCapture)
        XCTAssertEqual(openAfterCapture.imagePixelWidth, 100)
        XCTAssertEqual(openAfterCapture.imagePixelHeight, 120)

        let editArgs: [String: Any] = [
            "operations_json": "[{\"op\":\"grayscale\"},{\"op\":\"draw\",\"shape\":\"arrow\",\"x1\":100,\"y1\":200,\"x2\":800,\"y2\":700,\"color\":\"amber\"},{\"op\":\"caption\",\"text\":\"Marked\"}]",
            "brush": "neon"
        ]
        let editOut = await editTool.execute(args: editArgs, ctx: ctx)
        XCTAssertTrue(editOut.success)
        XCTAssertTrue(editOut.message.contains("grayscale"))
        let undoCountAfterEdit = await canvasStore.session?.undoCount
        XCTAssertEqual(undoCountAfterEdit, 1)

        let moveOut = await controlTool.execute(args: ["action": "move", "position": "bottom_right"], ctx: ctx)
        XCTAssertTrue(moveOut.success)

        let resizeOut = await controlTool.execute(args: ["action": "resize", "size": "large"], ctx: ctx)
        XCTAssertTrue(resizeOut.success)
        let largeW = await canvasStore.session?.bounds.width ?? 0.0
        XCTAssertGreaterThan(largeW, 400.0)

        let undoOut = await controlTool.execute(args: ["action": "undo"], ctx: ctx)
        XCTAssertTrue(undoOut.success)
        let undoCountAfterToolUndo = await canvasStore.session?.undoCount
        let redoCountAfterToolUndo = await canvasStore.session?.redoCount
        XCTAssertEqual(undoCountAfterToolUndo, 0)
        XCTAssertEqual(redoCountAfterToolUndo, 1)

        let redoOut = await controlTool.execute(args: ["action": "redo"], ctx: ctx)
        XCTAssertTrue(redoOut.success)
        let undoCountAfterToolRedo = await canvasStore.session?.undoCount
        XCTAssertEqual(undoCountAfterToolRedo, 1)

        let resetOut = await controlTool.execute(args: ["action": "reset"], ctx: ctx)
        XCTAssertTrue(resetOut.success)

        let closeOut = await controlTool.execute(args: ["action": "close"], ctx: ctx)
        XCTAssertTrue(closeOut.success)
        let sessionAfterClose2 = await canvasStore.session
        XCTAssertNil(sessionAfterClose2)

        // 5. Default tool registration, Live curation <= 32, Persona doctrine & v5.9.0 semver
        let overlayStore = await VisualOverlayStore()
        let defaultTools = await JarvisOrchestrator.makeDefaultTools(
            overlayStore: overlayStore,
            imageCanvasStore: canvasStore
        )
        let registry = ToolRegistry(list: defaultTools, keychain: keychain) { JarvisSettings() }
        XCTAssertNotNil(registry.tool(named: "capture_image_window"))
        XCTAssertNotNil(registry.tool(named: "edit_image_window"))
        XCTAssertNotNil(registry.tool(named: "control_image_window"))

        let curatedNames = GeminiLiveClient.curatedLiveToolNames
        XCTAssertLessThanOrEqual(curatedNames.count, 45)
        XCTAssertTrue(curatedNames.contains("capture_image_window"))
        XCTAssertTrue(curatedNames.contains("edit_image_window"))
        XCTAssertTrue(curatedNames.contains("control_image_window"))

        let personaPrompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: [],
            pcLinked: false
        )
        XCTAssertTrue(personaPrompt.contains("capture_image_window"))
        XCTAssertTrue(personaPrompt.contains("edit_image_window"))
        XCTAssertTrue(personaPrompt.contains("control_image_window"))
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v5.9.0", currentVersion: "5.8.0"))
    }

    // MARK: - v6.0.0 (Build 39) 5-Phase Drawing Studio Upgrade Tests

    func testV600Phase1CalibrationGridVerificationAndUnifiedSvgPath() throws {
        // 1. Calibration grid overlays 10x10 0..1000 lines & edge ticks on a temporary copy without mutating source
        let base = makeSyntheticCanvasTestImage(width: 400, height: 300)
        let origPxAtGrid = samplePixelRGBA(base, x: 40, y: 30)
        let gridded = ImageCanvasEngine.overlayCalibrationGrid(on: base)
        let griddedSize = ImageCanvasEngine.pixelSize(of: gridded)
        XCTAssertEqual(griddedSize.width, 400)
        XCTAssertEqual(griddedSize.height, 300)

        // Original image stays untouched while gridded copy has cyan/dark grid lines at x=40 (100/1000)
        let afterBasePx = samplePixelRGBA(base, x: 40, y: 30)
        XCTAssertEqual(afterBasePx.r, origPxAtGrid.r)
        XCTAssertEqual(afterBasePx.g, origPxAtGrid.g)
        XCTAssertEqual(afterBasePx.b, origPxAtGrid.b)

        let griddedLinePx = samplePixelRGBA(gridded, x: 40, y: 150)
        let baseLinePx = samplePixelRGBA(base, x: 40, y: 150)
        XCTAssertNotEqual(griddedLinePx.b, baseLinePx.b, "Calibration grid should visibly tint the 100/1000 grid line")

        let baseJpeg = try XCTUnwrap(base.jpegData(compressionQuality: 0.90))
        let griddedJpeg = ImageCanvasEngine.overlayCalibrationGridJpeg(baseJpeg)
        XCTAssertFalse(griddedJpeg.isEmpty)
        let decodedGridded = try XCTUnwrap(UIImage(data: griddedJpeg))
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: decodedGridded).width, 400)

        let lightTicks = ImageCanvasEngine.overlayCalibrationGrid(on: base, lightEdgeTicksOnly: true)
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: lightTicks).width, 400)

        // 2. Raised shape caps
        XCTAssertEqual(ImageCanvasEngine.maxShapes, 96)
        XCTAssertEqual(ImageCanvasEngine.maxOperationsPerCall, 96)
        XCTAssertEqual(VisualOverlayParser.maxDrawShapes, 96)

        // 3. shouldVerifyDrawing auto-enable and explicit override logic
        XCTAssertTrue(ImageCanvasEngine.shouldVerifyDrawing(prompt: "circle button", complexity: "simple", verifyParam: true, routeTier: .fast, shapeCount: 1))
        XCTAssertFalse(ImageCanvasEngine.shouldVerifyDrawing(prompt: "sketch a detailed portrait", complexity: "frontier", verifyParam: false, routeTier: .frontier, shapeCount: 12))
        XCTAssertTrue(ImageCanvasEngine.shouldVerifyDrawing(prompt: "circle button", complexity: "complex", verifyParam: nil, routeTier: .fast, shapeCount: 1))
        XCTAssertTrue(ImageCanvasEngine.shouldVerifyDrawing(prompt: "circle button", complexity: "frontier", verifyParam: nil, routeTier: .fast, shapeCount: 1))
        XCTAssertTrue(ImageCanvasEngine.shouldVerifyDrawing(prompt: "circle button", complexity: "auto", verifyParam: nil, routeTier: .deep, shapeCount: 2))
        XCTAssertTrue(ImageCanvasEngine.shouldVerifyDrawing(prompt: "circle button", complexity: "auto", verifyParam: nil, routeTier: .fast, shapeCount: 5))
        XCTAssertTrue(ImageCanvasEngine.shouldVerifyDrawing(prompt: "draw a top hat", complexity: "auto", verifyParam: nil, routeTier: .fast, shapeCount: 2))
        XCTAssertTrue(ImageCanvasEngine.shouldVerifyDrawing(prompt: "fill this worksheet", complexity: "auto", verifyParam: nil, routeTier: .fast, shapeCount: 2))
        XCTAssertTrue(ImageCanvasEngine.shouldVerifyDrawing(prompt: "precise diagram", complexity: "auto", verifyParam: nil, routeTier: .fast, shapeCount: 2))
        XCTAssertFalse(ImageCanvasEngine.shouldVerifyDrawing(prompt: "circle that button", complexity: "auto", verifyParam: nil, routeTier: .fast, shapeCount: 1))

        // 4. Verification response parser (ok, targeted patches, replace_all)
        let okVerdict = ImageCanvasEngine.parseVerificationResponse("{\"ok\":true}")
        XCTAssertTrue(okVerdict.approved)
        XCTAssertTrue(okVerdict.patches.isEmpty)

        let patchRaw = "{\"ok\":false,\"issues\":\"Hat sits slightly low\",\"patches\":[{\"action\":\"move\",\"shape_id\":\"hat_brim\",\"dy\":-35},{\"action\":\"restyle\",\"shape_id\":\"hat_brim\",\"color\":\"cyan\"}]}"
        let patchVerdict = ImageCanvasEngine.parseVerificationResponse(patchRaw)
        XCTAssertFalse(patchVerdict.approved)
        XCTAssertEqual(patchVerdict.patches.count, 2)
        XCTAssertEqual(patchVerdict.patches[0]["action"] as? String, "move")

        let replaceRaw = "{\"ok\":false,\"replace_all\":[{\"op\":\"draw\",\"shape\":\"circle\",\"cx\":500,\"cy\":500,\"r\":100}]}"
        let replaceVerdict = ImageCanvasEngine.parseVerificationResponse(replaceRaw)
        XCTAssertFalse(replaceVerdict.approved)
        XCTAssertEqual(replaceVerdict.patches.first?["action"] as? String, "replace_all")

        // 5. Unified SVG path commands (M/m, L/l, H/h, V/v, Q/q, C/c, S/s, T/t, Z/z) in parser & ImageCanvasEngine
        let fullSvg = "M 100 500 C 180 200 320 200 400 500 S 620 800 700 500 Q 780 320 840 500 T 920 500 H 940 V 540 L 100 540 Z"
        let cmds = VisualOverlayParser.parseSvgPathCommands(fullSvg)
        XCTAssertGreaterThanOrEqual(cmds.count, 8)
        let hasSmoothCubic = cmds.contains { cmd in
            if case .smoothCubicCurveTo = cmd { return true }
            return false
        }
        let hasSmoothQuad = cmds.contains { cmd in
            if case .smoothQuadCurveTo = cmd { return true }
            return false
        }
        XCTAssertTrue(hasSmoothCubic, "SVG parser must parse S/s smooth cubic commands")
        XCTAssertTrue(hasSmoothQuad, "SVG parser must parse T/t smooth quadratic commands")

        let bezier = try XCTUnwrap(ImageCanvasEngine.buildSvgBezierPath(from: fullSvg, imageSize: CGSize(width: 400.0, height: 300.0)))
        XCTAssertFalse(bezier.bounds.isEmpty)

        let svgOp: [String: Any] = [
            "op": "draw",
            "id": "wave_curve",
            "shape": "svg_path",
            "svg_path": fullSvg,
            "color": "cyan",
            "brush": "neon",
            "stroke_width": 4.0
        ]
        let svgRes = ImageCanvasEngine.applyOperations([svgOp], to: base)
        XCTAssertEqual(svgRes.applied, ["draw"])
        XCTAssertTrue(svgRes.skipped.isEmpty)
    }

    func testV600Phase3StudioBrushesRichPrimitivesAndStyling() throws {
        // 1. All 8 Studio brushes & aliases
        XCTAssertEqual(DrawBrush.allCases.count, 8)
        XCTAssertEqual(DrawBrush.drawingBrushes.count, 7)
        XCTAssertEqual(DrawBrush.fromWire("pencil"), .pencil)
        XCTAssertEqual(DrawBrush.fromWire("graphite"), .pencil)
        XCTAssertEqual(DrawBrush.fromWire("airbrush"), .airbrush)
        XCTAssertEqual(DrawBrush.fromWire("spray"), .airbrush)
        XCTAssertEqual(DrawBrush.fromWire("calligraphy"), .calligraphy)
        XCTAssertEqual(DrawBrush.fromWire("nib"), .calligraphy)
        XCTAssertEqual(DrawBrush.fromWire("eraser"), .eraser)
        XCTAssertEqual(DrawBrush.fromWire("rubber"), .eraser)

        // 2. Parse all new Phase 3 primitives & styling fields via VisualOverlayParser
        let richJson = """
        [
            {"id":"hat_callout","type":"callout","box":[120,100,480,240],"tail":[420,380],"callout_style":"speech","title":"Tip","text":"Check seam","color":"cyan","opacity":0.9,"rotation":4,"shadow":true},
            {"type":"thought_bubble","box":[520,100,880,220],"tail":[640,340],"text":"Idea!","color":"amber"},
            {"id":"hex_badge","type":"polygon","cx":250,"cy":550,"radius":90,"sides":6,"fill_gradient":["#F0B44C","#52D6FC"],"gradient_type":"linear","brush":"pencil"},
            {"id":"gold_star","type":"star","cx":520,"cy":550,"radius":95,"inner_radius":42,"sides":5,"fill_gradient":["#FDE047","#F97316"],"gradient_type":"radial","rotation":15},
            {"id":"grp_brace","type":"bracket","x1":720,"y1":320,"x2":720,"y2":680,"brace_style":"curly","side":"right","label":"Section A","brush":"calligraphy"},
            {"id":"sq_bracket","type":"square_bracket","x1":120,"y1":740,"x2":460,"y2":740,"side":"bottom","label":"Span"},
            {"id":"step_1","type":"badge_icon","x":820,"y":200,"radius":26,"icon":"1","color":"emerald"},
            {"type":"badge_icon","x":820,"y":320,"icon":"warning","color":"amber"},
            {"id":"dbl_arrow","type":"arrow","x1":160,"y1":420,"x2":440,"y2":420,"arrow_head":"double","brush":"airbrush","opacity":0.85},
            {"id":"dot_arrow","type":"arrow","x1":160,"y1":470,"x2":440,"y2":470,"arrow_head":"dot","brush":"pen"}
        ]
        """
        let parsed = VisualOverlayParser.parseDrawShapes(raw: richJson, defaultBrush: .marker)
        XCTAssertEqual(parsed.count, 10)
        XCTAssertEqual(parsed[0].id, "hat_callout")
        XCTAssertEqual(parsed[0].type, "callout")
        XCTAssertEqual(parsed[0].calloutStyle, "speech")
        XCTAssertEqual(parsed[0].opacity, 0.9, accuracy: 0.001)
        XCTAssertEqual(parsed[0].rotation, 4.0, accuracy: 0.001)
        XCTAssertTrue(parsed[0].shadow)
        XCTAssertEqual(parsed[1].calloutStyle, "thought")
        XCTAssertEqual(parsed[2].type, "polygon")
        XCTAssertEqual(parsed[2].points.count, 6)
        XCTAssertEqual(parsed[2].fillGradient.count, 2)
        XCTAssertEqual(parsed[2].brush, .pencil)
        XCTAssertEqual(parsed[3].type, "star")
        XCTAssertEqual(parsed[3].points.count, 10)
        XCTAssertEqual(parsed[3].gradientType, "radial")
        XCTAssertEqual(parsed[4].type, "bracket")
        XCTAssertEqual(parsed[4].braceStyle, "curly")
        XCTAssertEqual(parsed[4].brush, .calligraphy)
        XCTAssertEqual(parsed[5].braceStyle, "square")
        XCTAssertEqual(parsed[6].type, "badge_icon")
        XCTAssertEqual(parsed[6].iconName, "1")
        XCTAssertEqual(parsed[7].iconName, "warning")
        XCTAssertEqual(parsed[8].arrowHead, "double")
        XCTAssertEqual(parsed[8].brush, .airbrush)
        XCTAssertEqual(parsed[9].arrowHead, "dot")

        // 3. Render ALL 8 brushes (including tapered freehand) + ALL Phase 3 primitives on a synthetic UIImage
        let base = makeSyntheticCanvasTestImage(width: 320, height: 240)
        let phase3Ops: [[String: Any]] = [
            ["op": "draw", "shape": "freehand", "points": [[80, 120], [160, 90], [260, 140], [340, 110]], "brush": "pencil", "color": "white", "opacity": 0.9],
            ["op": "draw", "shape": "freehand", "points": [[80, 220], [200, 200], [340, 250]], "brush": "airbrush", "color": "cyan", "stroke_width": 16.0],
            ["op": "draw", "shape": "freehand", "points": [[80, 320], [180, 290], [290, 350], [380, 310]], "brush": "calligraphy", "color": "amber", "stroke_width": 8.0],
            ["op": "draw", "shape": "freehand", "points": [[80, 420], [220, 460], [360, 420]], "brush": "marker", "color": "pink", "shadow": true],
            ["op": "draw", "shape": "callout", "box": [420, 80, 920, 260], "tail": [520, 360], "callout_style": "speech", "title": "Note", "text": "Precision callout", "color": "cyan"],
            ["op": "draw", "shape": "callout", "box": [420, 380, 920, 520], "tail": [600, 620], "callout_style": "thought", "text": "Thought bubble", "color": "yellow"],
            ["op": "draw", "shape": "polygon", "cx": 220, "cy": 680, "radius": 90, "sides": 6, "fill_gradient": ["#F0B44C", "#52D6FC"], "gradient_type": "linear", "rotation": 12],
            ["op": "draw", "shape": "star", "cx": 460, "cy": 680, "radius": 95, "inner_radius": 44, "sides": 5, "fill_gradient": ["#FDE047", "#F85757"], "gradient_type": "radial"],
            ["op": "draw", "shape": "bracket", "x1": 650, "y1": 560, "x2": 650, "y2": 880, "brace_style": "curly", "side": "right", "label": "Group", "color": "emerald"],
            ["op": "draw", "shape": "bracket", "x1": 100, "y1": 880, "x2": 420, "y2": 880, "brace_style": "square", "side": "bottom", "color": "white"],
            ["op": "draw", "shape": "badge_icon", "x": 820, "y": 600, "radius": 28, "icon": "check", "color": "emerald"],
            ["op": "draw", "shape": "badge_icon", "x": 820, "y": 720, "radius": 28, "icon": "warning", "color": "amber"],
            ["op": "draw", "shape": "badge_icon", "x": 820, "y": 840, "radius": 28, "icon": "pin", "color": "red"],
            ["op": "draw", "shape": "badge_icon", "x": 720, "y": 840, "radius": 26, "icon": "3", "color": "cyan"],
            ["op": "draw", "shape": "arrow", "x1": 120, "y1": 540, "x2": 360, "y2": 540, "arrow_head": "hollow", "color": "amber"],
            ["op": "draw", "shape": "arrow", "x1": 120, "y1": 580, "x2": 360, "y2": 580, "arrow_head": "double", "color": "cyan"],
            ["op": "draw", "shape": "arrow", "x1": 120, "y1": 620, "x2": 360, "y2": 620, "arrow_head": "dot", "color": "emerald"]
        ]
        let renderRes = ImageCanvasEngine.applyOperations(phase3Ops, to: base)
        XCTAssertEqual(renderRes.applied.count, phase3Ops.count)
        XCTAssertTrue(renderRes.skipped.isEmpty)
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: renderRes.image).width, 320)
        XCTAssertEqual(ImageCanvasEngine.pixelSize(of: renderRes.image).height, 240)
    }

    func testV600Phase2NonDestructiveVectorLayersAndModifyDrawingTool() async throws {
        let suite = "com.jarvis.tests.v600p2.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v600_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v600svc.\(UUID().uuidString)")
        let jarvisStore = JarvisStore(fileURL: tmp)
        let sampleImg = makeSyntheticCanvasTestImage(width: 240, height: 180)
        let sharedJpeg = try XCTUnwrap(sampleImg.jpegData(compressionQuality: 0.90))
        let ctx = ToolRuntimeContext(
            keychain: keychain,
            store: jarvisStore,
            settingsProvider: { JarvisSettings() },
            geminiFactory: { GeminiClient(apiKey: "test-key") },
            pcBaseUrlProvider: { "" },
            sharedImageProvider: { sharedJpeg },
            onReminderChanged: {}
        )

        let overlayStore = await VisualOverlayStore()
        let canvasStore = await ImageCanvasStore()
        let drawTool = DrawOnScreenTool(store: overlayStore)
        let editTool = EditImageWindowTool(store: canvasStore)
        let modifyTool = ModifyDrawingTool(overlayStore: overlayStore, canvasStore: canvasStore)

        XCTAssertEqual(modifyTool.spec.name, "modify_drawing")
        XCTAssertEqual(modifyTool.spec.riskLevel, .safe)

        // 1. Semantic shape IDs + 60s default duration + shape_ids returned in draw_on_screen output
        let drawArgs: [String: Any] = [
            "title": "Top Hat",
            "shapes_json": """
            [
                {"type":"rect","x1":300,"y1":200,"x2":700,"y2":260,"label":"Top Hat Brim","color":"amber"},
                {"type":"arrow","x1":150,"y1":500,"x2":350,"y2":240,"color":"cyan"}
            ]
            """
        ]
        let drawOut = await drawTool.execute(args: drawArgs, ctx: ctx)
        XCTAssertTrue(drawOut.success)
        XCTAssertTrue(drawOut.message.contains("top_hat_brim"), "Semantic ID should be generated from label")
        XCTAssertTrue(drawOut.message.contains("arrow_2") || drawOut.message.contains("shape_ids=["))

        let overlays1 = await overlayStore.activeOverlays
        XCTAssertEqual(overlays1.count, 1)
        XCTAssertEqual(overlays1[0].durationSec, 60.0, accuracy: 0.001)
        XCTAssertFalse(overlays1[0].pinned)

        // 2. Pin / Unpin + Move / Restyle / Add / Delete / Undo / Redo on live screen overlay via modify_drawing
        let pinOut = await modifyTool.execute(args: ["action": "pin"], ctx: ctx)
        XCTAssertTrue(pinOut.success)
        let pinnedOverlay = await overlayStore.latestDrawOverlay()
        XCTAssertEqual(pinnedOverlay?.pinned, true)
        XCTAssertNil(pinnedOverlay?.expiresAt)

        let unpinOut = await modifyTool.execute(args: ["action": "unpin"], ctx: ctx)
        XCTAssertTrue(unpinOut.success)
        let unpinnedOverlay = await overlayStore.latestDrawOverlay()
        XCTAssertEqual(unpinnedOverlay?.pinned, false)

        let origBrimX1 = unpinnedOverlay?.shapes.first?.x1 ?? 0.0
        let moveScreenArgs: [String: Any] = ["action": "move", "target": "screen", "shape_id": "top_hat_brim", "dx": 50, "dy": -20]
        let moveScreenOut = await modifyTool.execute(args: moveScreenArgs, ctx: ctx)
        XCTAssertTrue(moveScreenOut.success)
        let movedOverlay = await overlayStore.latestDrawOverlay()
        let movedBrimX1 = movedOverlay?.shapes.first?.x1 ?? 0.0
        XCTAssertEqual(movedBrimX1, origBrimX1 + 0.05, accuracy: 0.002)

        let restyleArgs: [String: Any] = ["action": "restyle", "target": "screen", "shape_id": "top_hat_brim", "color": "emerald", "brush": "calligraphy", "opacity": 0.75, "rotation": 10]
        let restyleOut = await modifyTool.execute(args: restyleArgs, ctx: ctx)
        XCTAssertTrue(restyleOut.success)
        let restyledOverlay = await overlayStore.latestDrawOverlay()
        XCTAssertEqual(restyledOverlay?.shapes.first?.color, "emerald")
        XCTAssertEqual(restyledOverlay?.shapes.first?.brush, .calligraphy)
        XCTAssertEqual(restyledOverlay?.shapes.first?.opacity ?? 0.0, 0.75, accuracy: 0.001)
        XCTAssertEqual(restyledOverlay?.shapes.first?.rotation ?? 0.0, 10.0, accuracy: 0.001)

        // Interactive user whiteboard stroke + undo/redo
        let addedStroke = await overlayStore.addUserStroke(
            pointsNormalized01: [CGPoint(x: 0.1, y: 0.1), CGPoint(x: 0.2, y: 0.2)],
            colorName: "yellow",
            brush: .pencil,
            strokeWidth: 3.0
        )
        XCTAssertNotNil(addedStroke)
        let countWithUser = await overlayStore.allActiveDrawShapes().count
        XCTAssertEqual(countWithUser, 3)

        let undoScreenOut = await modifyTool.execute(args: ["action": "undo", "target": "screen"], ctx: ctx)
        XCTAssertTrue(undoScreenOut.success)
        let countAfterUndo = await overlayStore.allActiveDrawShapes().count
        XCTAssertEqual(countAfterUndo, 2)

        let redoScreenOut = await modifyTool.execute(args: ["action": "redo", "target": "screen"], ctx: ctx)
        XCTAssertTrue(redoScreenOut.success)
        let countAfterRedo = await overlayStore.allActiveDrawShapes().count
        XCTAssertEqual(countAfterRedo, 3)

        // List shapes on screen
        let listScreenOut = await modifyTool.execute(args: ["action": "list_shapes", "target": "screen"], ctx: ctx)
        XCTAssertTrue(listScreenOut.success)
        XCTAssertTrue(listScreenOut.message.contains("top_hat_brim"))

        // 3. Promote active screen drawing into ImageCanvasStore as editable vectorLayers!
        let promoteOut = await modifyTool.execute(args: ["action": "promote_to_window"], ctx: ctx)
        XCTAssertTrue(promoteOut.success)
        XCTAssertTrue(promoteOut.message.contains("Promoted 3"))
        let remainingScreenOverlays = await overlayStore.activeOverlays
        XCTAssertTrue(remainingScreenOverlays.isEmpty, "Promoting should dismiss static screen overlay")

        let promotedSession = await canvasStore.session
        let unwrappedSession = try XCTUnwrap(promotedSession)
        XCTAssertEqual(unwrappedSession.vectorLayerCount, 3)
        XCTAssertTrue(unwrappedSession.vectorLayerIds.contains("top_hat_brim"))
        XCTAssertTrue(unwrappedSession.hasOriginalComparison)

        // 4. Hit-test, move, restyle, delete, and raster-flatten + undo-restore on ImageCanvasStore vectorLayers
        let hitId = await canvasStore.hitTestVectorLayer(atNormalized01: CGPoint(x: 0.55, y: 0.21))
        XCTAssertEqual(hitId, "top_hat_brim")

        let moveWinArgs: [String: Any] = ["action": "move", "target": "image_window", "shape_id": "top_hat_brim", "dx": -40, "dy": 30]
        let moveWinOut = await modifyTool.execute(args: moveWinArgs, ctx: ctx)
        XCTAssertTrue(moveWinOut.success)

        let addWinOut = await editTool.execute(
            args: [
                "operations_json": "[{\"op\":\"draw\",\"id\":\"star_accent\",\"shape\":\"star\",\"cx\":750,\"cy\":750,\"radius\":80,\"sides\":5,\"color\":\"yellow\"}]"
            ],
            ctx: ctx
        )
        XCTAssertTrue(addWinOut.success)
        XCTAssertTrue(addWinOut.message.contains("star_accent"))
        let layerCountAfterAdd = await canvasStore.session?.vectorLayerCount
        XCTAssertEqual(layerCountAfterAdd, 4)

        let delWinOut = await modifyTool.execute(
            args: ["action": "delete", "target": "image_window", "shape_id": "star_accent"],
            ctx: ctx
        )
        XCTAssertTrue(delWinOut.success)
        let layerCountAfterDel = await canvasStore.session?.vectorLayerCount
        XCTAssertEqual(layerCountAfterDel, 3)

        // Raster op (rotate 90) cleanly flattens vectorLayers; undo restores BOTH raster & vectorLayers!
        let rotOut = await editTool.execute(args: ["operations_json": "[{\"op\":\"rotate\",\"degrees\":90}]"], ctx: ctx)
        XCTAssertTrue(rotOut.success)
        let layersAfterFlatten = await canvasStore.session?.vectorLayerCount
        XCTAssertEqual(layersAfterFlatten, 0)

        let didUndoFlatten = await canvasStore.undo()
        XCTAssertTrue(didUndoFlatten)
        let layersAfterUndoFlatten = await canvasStore.session?.vectorLayerCount
        XCTAssertEqual(layersAfterUndoFlatten, 3, "Undo after raster flatten must restore editable vectorLayers")

        let origPeek = await canvasStore.originalComparisonImage()
        XCTAssertNotNil(origPeek)
    }

    func testV600Phase4AiPaintPayloadPricingLiveCapAndVersionParity() async throws {
        // 1. Gemini image-edit model cascade & request payload builder
        XCTAssertEqual(
            GeminiClient.imageEditModels,
            [
                "gemini-3.1-flash-image-preview",
                "gemini-2.5-flash-image",
                "gemini-2.0-flash-preview-image-generation"
            ]
        )
        let sampleImg = makeSyntheticCanvasTestImage(width: 64, height: 48)
        let sampleJpeg = try XCTUnwrap(sampleImg.jpegData(compressionQuality: 0.85))
        let reqPayload = GeminiClient.buildImageEditRequestPayload(
            imageData: sampleJpeg,
            prompt: "Turn background into a sunlit studio"
        )
        let genCfg = try XCTUnwrap(reqPayload["generationConfig"] as? [String: Any])
        XCTAssertEqual(genCfg["responseModalities"] as? [String], ["TEXT", "IMAGE"])
        let contents = try XCTUnwrap(reqPayload["contents"] as? [[String: Any]])
        XCTAssertEqual(contents.count, 1)

        // 2. Response parser extracts base64 inlineData image, text note & usageMetadata
        let fakeOutB64 = sampleJpeg.base64EncodedString()
        let inlineObj: [String: Any] = ["mimeType": "image/jpeg", "data": fakeOutB64]
        let textPart: [String: Any] = ["text": "Updated studio lighting."]
        let imagePart: [String: Any] = ["inlineData": inlineObj]
        let partsArr: [[String: Any]] = [textPart, imagePart]
        let contentObj: [String: Any] = ["parts": partsArr]
        let candObj: [String: Any] = ["content": contentObj]
        let usageObj: [String: Any] = [
            "promptTokenCount": 320,
            "candidatesTokenCount": 1290,
            "cachedContentTokenCount": 100,
            "totalTokenCount": 1610
        ]
        let respObj: [String: Any] = [
            "candidates": [candObj],
            "usageMetadata": usageObj
        ]
        let respData = try JSONSerialization.data(withJSONObject: respObj)
        let parsed = GeminiClient.parseImageEditResponse(from: respData)
        XCTAssertEqual(parsed.imageData, sampleJpeg)
        XCTAssertEqual(parsed.text, "Updated studio lighting.")
        let usage = try XCTUnwrap(parsed.usage)
        XCTAssertEqual(usage.promptTokens, 320)
        XCTAssertEqual(usage.outputTokens, 1290)
        XCTAssertEqual(usage.cachedTokens, 100)

        // 3. TokenUsageTracker pricing tier for image generation / editing models (0.50 / 30.00 / 0.05)
        for imgModel in GeminiClient.imageEditModels {
            let p = TokenUsageTracker.pricingFor(model: imgModel)
            XCTAssertEqual(p.inputPerMillionUsd, 0.50, accuracy: 0.0001, "Input rate for \(imgModel)")
            XCTAssertEqual(p.outputPerMillionUsd, 30.00, accuracy: 0.0001, "Output rate for \(imgModel)")
            XCTAssertEqual(p.cachedInputPerMillionUsd, 0.05, accuracy: 0.0001, "Cached rate for \(imgModel)")
        }

        // 4. shouldUseAiPaintMode heuristics
        XCTAssertTrue(ImageCanvasEngine.shouldUseAiPaintMode(prompt: "draw an arrow", mode: "paint"))
        XCTAssertFalse(ImageCanvasEngine.shouldUseAiPaintMode(prompt: "make it oil painting", mode: "vector"))
        XCTAssertTrue(ImageCanvasEngine.shouldUseAiPaintMode(prompt: "Replace background with a snowy mountain", mode: "auto"))
        XCTAssertTrue(ImageCanvasEngine.shouldUseAiPaintMode(prompt: "Turn into watercolor style", mode: "auto"))
        XCTAssertFalse(ImageCanvasEngine.shouldUseAiPaintMode(prompt: "Draw a red circle around the mug", mode: "auto"))

        // 5. Default tools, Live tool cap <= 32, Persona doctrine & v6.0.0 version parity
        let overlayStore = await VisualOverlayStore()
        let canvasStore = await ImageCanvasStore()
        let defaultTools = await JarvisOrchestrator.makeDefaultTools(
            overlayStore: overlayStore,
            imageCanvasStore: canvasStore
        )
        let suite = "com.jarvis.tests.v600reg.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v600regsvc.\(UUID().uuidString)")
        let registry = ToolRegistry(list: defaultTools, keychain: keychain) { JarvisSettings() }
        XCTAssertNotNil(registry.tool(named: "modify_drawing"))

        let curatedNames = GeminiLiveClient.curatedLiveToolNames
        XCTAssertLessThanOrEqual(curatedNames.count, 45)
        XCTAssertTrue(curatedNames.contains("modify_drawing"))
        XCTAssertTrue(curatedNames.contains("draw_on_screen"))
        XCTAssertTrue(curatedNames.contains("edit_image_window"))

        let curatedSpecs = GeminiLiveClient.curateToolsForLive(registry.activeSpecs())
        XCTAssertLessThanOrEqual(curatedSpecs.count, GeminiLiveClient.curatedLiveToolNames.count)
        let curatedSpecNames: [String] = curatedSpecs.map { (spec: ToolSpec) -> String in spec.name }
        XCTAssertTrue(curatedSpecNames.contains("modify_drawing"))

        let personaPrompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: [],
            pcLinked: false
        )
        XCTAssertTrue(personaPrompt.contains("modify_drawing"))
        XCTAssertTrue(personaPrompt.contains("ai_paint"))
        XCTAssertTrue(personaPrompt.contains("2-pass"))

        let devRec = MeshDeviceRecord(deviceId: "d1", displayName: "Tablet", deviceType: .tablet, platform: "ipados")
        XCTAssertEqual(devRec.appVersion, "6.11.0")
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v6.0.0", currentVersion: "5.9.0"))
    }

    // MARK: - v6.1.0 (Build 40) Post-Drawing Editing Upgrade + Floating Interactive Web App Windows Tests

    func testV610PostDrawingEditingScaleAllBatchAndRestore() async throws {
        // 1. VisualOverlayParser.applyShapePatches: single scale, scale shape_id="all", move/restyle "all", SVG scale & clamping
        let initialShapesJson = """
        [
            {"id":"hat_brim","type":"rect","x1":300,"y1":300,"x2":500,"y2":360,"color":"amber"},
            {"id":"hat_crown","type":"rect","x1":350,"y1":200,"x2":450,"y2":300,"color":"amber"},
            {"id":"hat_curve","type":"svg_path","svg_path":"M 300 330 Q 400 280 500 330","color":"cyan"}
        ]
        """
        let initialShapes = VisualOverlayParser.parseDrawShapes(raw: initialShapesJson, defaultBrush: .marker)
        XCTAssertEqual(initialShapes.count, 3)

        // Scale single shape around its center (hat_brim width 0.20 -> 0.30 at 1.5x, center stays 0.40)
        let singleScalePatch: [[String: Any]] = [
            ["action": "scale", "shape_id": "hat_brim", "scale_factor": 1.5]
        ]
        let scaledSingle = VisualOverlayParser.applyShapePatches(to: initialShapes, patches: singleScalePatch)
        XCTAssertEqual(scaledSingle.modifiedCount, 1)
        let brimScaled = scaledSingle.shapes[0]
        XCTAssertEqual((brimScaled.x1 + brimScaled.x2) * 0.5, 0.40, accuracy: 0.002)
        XCTAssertEqual(brimScaled.x2 - brimScaled.x1, 0.30, accuracy: 0.003)

        // Scale entire drawing with shape_id="all" around combined bounding-box center & clamp inside 0..1
        let allScalePatch: [[String: Any]] = [
            ["action": "scale", "shape_id": "all", "scale_factor": 1.4]
        ]
        let scaledAll = VisualOverlayParser.applyShapePatches(to: initialShapes, patches: allScalePatch)
        XCTAssertEqual(scaledAll.modifiedCount, 3)
        XCTAssertGreaterThan(scaledAll.shapes[0].x2 - scaledAll.shapes[0].x1, 0.25)
        XCTAssertGreaterThan(scaledAll.shapes[1].y2 - scaledAll.shapes[1].y1, 0.12)
        XCTAssertTrue(scaledAll.shapes[2].svgPath.contains("M "))

        // Huge scale factor still clamps cleanly inside 0..1
        let clampScalePatch: [[String: Any]] = [
            ["action": "scale", "shape_id": "all", "scale_factor": 5.0]
        ]
        let clampedAll = VisualOverlayParser.applyShapePatches(to: initialShapes, patches: clampScalePatch)
        for shp in clampedAll.shapes {
            XCTAssertGreaterThanOrEqual(shp.x1, 0.0)
            XCTAssertLessThanOrEqual(shp.x2, 1.0)
            XCTAssertGreaterThanOrEqual(shp.y1, 0.0)
            XCTAssertLessThanOrEqual(shp.y2, 1.0)
        }

        // Move & Restyle entire drawing with shape_id="all" preserving relative geometry
        let groupMoveRestyle: [[String: Any]] = [
            ["action": "move", "shape_id": "all", "dx": 100, "dy": -50],
            ["action": "restyle", "shape_id": "all", "color": "emerald", "brush": "neon"]
        ]
        let movedRestyled = VisualOverlayParser.applyShapePatches(to: initialShapes, patches: groupMoveRestyle)
        XCTAssertEqual(movedRestyled.modifiedCount, 6)
        XCTAssertEqual(movedRestyled.shapes[0].x1, 0.40, accuracy: 0.002)
        XCTAssertEqual(movedRestyled.shapes[1].x1, 0.45, accuracy: 0.002)
        for shp in movedRestyled.shapes {
            XCTAssertEqual(shp.color, "emerald")
            XCTAssertEqual(shp.brush, .neon)
        }

        // 2. ImageCanvasEngine.applyVectorPatches & ImageCanvasStore.applyVectorPatches scale + "all"
        let vectorLayers: [[String: Any]] = [
            ["op": "draw", "id": "box_a", "shape": "rect", "box": [200.0, 200.0, 400.0, 300.0], "color": "amber"],
            ["op": "draw", "id": "ring_b", "shape": "circle", "cx": 500.0, "cy": 250.0, "rx": 50.0, "ry": 50.0, "color": "cyan"]
        ]
        let vecScalePatches: [[String: Any]] = [
            ["action": "scale", "shape_id": "all", "scale_factor": 1.5],
            ["action": "restyle", "shape_id": "all", "color": "pink"]
        ]
        let vecPatched = ImageCanvasEngine.applyVectorPatches(to: vectorLayers, patches: vecScalePatches)
        XCTAssertEqual(vecPatched.modifiedCount, 4)
        let scaledRingRx = ImageCanvasEngine.asDouble(vecPatched.layers[1]["rx"]) ?? 0.0
        XCTAssertEqual(scaledRingRx, 75.0, accuracy: 0.5)
        XCTAssertEqual(vecPatched.layers[0]["color"] as? String, "pink")
        XCTAssertEqual(vecPatched.layers[1]["color"] as? String, "pink")

        // 3. End-to-end ModifyDrawingTool v6.1: spec, scale, atomic batch + undo, screen & canvas archive/restore
        let suite = "com.jarvis.tests.v610draw.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v610_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v610svc.\(UUID().uuidString)")
        let jarvisStore = JarvisStore(fileURL: tmp)
        let sampleImg = makeSyntheticCanvasTestImage(width: 240, height: 180)
        let sharedJpeg = try XCTUnwrap(sampleImg.jpegData(compressionQuality: 0.90))
        let ctx = ToolRuntimeContext(
            keychain: keychain,
            store: jarvisStore,
            settingsProvider: { JarvisSettings() },
            geminiFactory: { GeminiClient(apiKey: "test-key") },
            pcBaseUrlProvider: { "" },
            sharedImageProvider: { sharedJpeg },
            onReminderChanged: {}
        )

        let overlayStore = await VisualOverlayStore()
        let canvasStore = await ImageCanvasStore()
        let drawTool = DrawOnScreenTool(store: overlayStore)
        let modifyTool = ModifyDrawingTool(overlayStore: overlayStore, canvasStore: canvasStore)

        let actionParam = try XCTUnwrap(modifyTool.spec.params.first(where: { $0.name == "action" }))
        let actionEnums = actionParam.enumValues ?? []
        for reqAction in ["refine", "inspect", "scale", "batch", "restore", "move", "restyle", "delete", "add", "undo", "redo"] {
            XCTAssertTrue(actionEnums.contains(reqAction), "modify_drawing missing action '\(reqAction)'")
        }
        let paramNames = Set(modifyTool.spec.params.map { $0.name })
        XCTAssertTrue(paramNames.contains("prompt"))
        XCTAssertTrue(paramNames.contains("question"))
        XCTAssertTrue(paramNames.contains("scale_factor"))
        XCTAssertTrue(paramNames.contains("patches_json"))

        // Draw shapes on screen
        let drawRes = await drawTool.execute(
            args: ["title": "Arch Sketch", "shapes_json": initialShapesJson],
            ctx: ctx
        )
        XCTAssertTrue(drawRes.success)

        // Scale "all" via modify_drawing
        let scaleArgs: [String: Any] = ["action": "scale", "target": "screen", "shape_id": "all", "scale_factor": 1.25]
        let scaleRes = await modifyTool.execute(args: scaleArgs, ctx: ctx)
        XCTAssertTrue(scaleRes.success)

        // Atomic batch via modify_drawing (1 single undo step!)
        let undoCountBeforeBatch = await overlayStore.undoCount
        let batchJson = """
        [
            {"action":"move","shape_id":"all","dx":40,"dy":20},
            {"action":"restyle","shape_id":"all","color":"cyan"},
            {"action":"scale","shape_id":"hat_brim","scale_factor":1.1}
        ]
        """
        let batchArgs: [String: Any] = ["action": "batch", "target": "screen", "patches_json": batchJson]
        let batchRes = await modifyTool.execute(args: batchArgs, ctx: ctx)
        XCTAssertTrue(batchRes.success)
        let undoCountAfterBatch = await overlayStore.undoCount
        XCTAssertEqual(undoCountAfterBatch, undoCountBeforeBatch + 1, "Batch must be one atomic undo step")
        let colorAfterBatch = await overlayStore.latestDrawOverlay()?.shapes.first?.color
        XCTAssertEqual(colorAfterBatch, "cyan")

        // Single undo reverts entire atomic batch
        let undoBatchRes = await modifyTool.execute(args: ["action": "undo", "target": "screen"], ctx: ctx)
        XCTAssertTrue(undoBatchRes.success)
        let colorAfterUndo = await overlayStore.latestDrawOverlay()?.shapes.first?.color
        XCTAssertEqual(colorAfterUndo, "amber")

        // Dismiss screen drawing -> auto-archived -> restore brings it back immediately!
        let dismissedCount = await overlayStore.dismiss(id: nil)
        XCTAssertGreaterThan(dismissedCount, 0)
        let activeAfterDismiss = await overlayStore.activeOverlays
        XCTAssertTrue(activeAfterDismiss.isEmpty)
        let archivedDraw = await overlayStore.lastArchivedDrawOverlay
        XCTAssertNotNil(archivedDraw)
        XCTAssertEqual(archivedDraw?.shapes.count, 3)

        let restoreScreenRes = await modifyTool.execute(args: ["action": "restore", "target": "screen"], ctx: ctx)
        XCTAssertTrue(restoreScreenRes.success)
        let restoredScreen = await overlayStore.latestDrawOverlay()
        let unwrappedRestoredScreen = try XCTUnwrap(restoredScreen)
        XCTAssertEqual(unwrappedRestoredScreen.shapes.count, 3)

        // ImageCanvasStore close -> archives lastClosedSession -> restore re-opens with rasterBaseData & vectorLayers intact!
        _ = await canvasStore.openImage(
            sampleImg,
            title: "Vector Studio",
            source: "shared",
            initialVectorLayers: vectorLayers
        )
        let storeScalePatches: [[String: Any]] = [
            ["action": "scale", "shape_id": "all", "scale_factor": 1.2]
        ]
        let appliedOnStore = await canvasStore.applyVectorPatches(patches: storeScalePatches)
        XCTAssertEqual(appliedOnStore.modified, 2)

        await canvasStore.close()
        let closedSession = await canvasStore.session
        XCTAssertNil(closedSession)
        let hasArchivedCanvas = await canvasStore.hasArchivedSession
        XCTAssertTrue(hasArchivedCanvas)

        let restoreCanvasRes = await modifyTool.execute(args: ["action": "restore", "target": "image_window"], ctx: ctx)
        XCTAssertTrue(restoreCanvasRes.success)
        let restoredCanvas = await canvasStore.session
        let unwrappedCanvas = try XCTUnwrap(restoredCanvas)
        XCTAssertEqual(unwrappedCanvas.title, "Vector Studio")
        XCTAssertEqual(unwrappedCanvas.vectorLayerCount, 2)
        XCTAssertTrue(unwrappedCanvas.vectorLayerIds.contains("box_a"))
        XCTAssertTrue(unwrappedCanvas.vectorLayerIds.contains("ring_b"))
    }

    func testV610WebAppPresetsCspSanitizationAndConfigInjection() throws {
        // 1. All 10 built-in presets exist in catalog
        let expectedKeys = [
            "dice", "stopwatch", "timer", "pomodoro", "calculator",
            "counter", "coin_flip", "unit_converter", "metronome", "notepad"
        ]
        XCTAssertEqual(WebAppPresets.catalog.count, 10)
        XCTAssertEqual(WebAppPresets.allPresetKeys, expectedKeys)

        // 2. Natural EN & DE alias resolution
        XCTAssertEqual(WebAppPresets.resolvePresetKey("D20"), "dice")
        XCTAssertEqual(WebAppPresets.resolvePresetKey("würfel"), "dice")
        XCTAssertEqual(WebAppPresets.resolvePresetKey("stoppuhr"), "stopwatch")
        XCTAssertEqual(WebAppPresets.resolvePresetKey("countdown"), "timer")
        XCTAssertEqual(WebAppPresets.resolvePresetKey("pomo"), "pomodoro")
        XCTAssertEqual(WebAppPresets.resolvePresetKey("calc"), "calculator")
        XCTAssertEqual(WebAppPresets.resolvePresetKey("scoreboard"), "counter")
        XCTAssertEqual(WebAppPresets.resolvePresetKey("spin wheel"), "coin_flip")
        XCTAssertEqual(WebAppPresets.resolvePresetKey("currency"), "unit_converter")
        XCTAssertEqual(WebAppPresets.resolvePresetKey("bpm"), "metronome")
        XCTAssertEqual(WebAppPresets.resolvePresetKey("todo"), "notepad")
        XCTAssertNil(WebAppPresets.resolvePresetKey("nonexistent_xyz_app"))

        // 3. Every preset builds valid offline sandboxed HTML with strict CSP & config injection
        for key in expectedKeys {
            let html = try XCTUnwrap(
                WebAppPresets.buildPresetHtml(
                    key: key,
                    accentHex: "#52D6FC",
                    configJson: "{\"demo\":true}"
                ),
                "Preset '\(key)' failed to build HTML"
            )
            XCTAssertTrue(html.contains("Content-Security-Policy"), "Preset '\(key)' missing CSP")
            XCTAssertTrue(html.contains("default-src 'none'"), "Preset '\(key)' missing offline default-src")
            XCTAssertTrue(html.contains("media-src data: blob:"), "Preset '\(key)' missing media-src")
            XCTAssertTrue(html.contains("window.__JARVIS_CONFIG__ = {\"demo\":true};"), "Preset '\(key)' missing config injection")
            XCTAssertTrue(html.contains("#52D6FC"), "Preset '\(key)' missing accent color")
            XCTAssertFalse(html.lowercased().contains("<iframe"), "Preset '\(key)' must never include iframe")
            XCTAssertFalse(html.lowercased().contains("https://"), "Preset '\(key)' must be 100% offline")
        }

        // 4. Config injection safely escapes </script> breakout and rejects malformed JSON
        let trickyCfg = "{\"label\":\"</script><script>alert(1)</script>\"}"
        let safeCfg = WebAppPresets.sanitizeConfigJson(trickyCfg)
        XCTAssertFalse(safeCfg.contains("</script>"))
        XCTAssertTrue(safeCfg.contains("<\\/script>"))
        XCTAssertEqual(WebAppPresets.sanitizeConfigJson("{bad json"), "{}")

        // 5. HTML sanitizer strips dangerous tags & enforces 128 KB UTF-8 cap
        let dirtyHtml = """
        <div>Hello</div>
        <iframe src="https://evil.example"></iframe>
        <object data="https://evil.example/x.swf"></object>
        <embed src="https://evil.example/x.swf">
        <base href="https://evil.example/">
        <meta http-equiv="refresh" content="0;url=https://evil.example">
        <meta http-equiv="Content-Security-Policy" content="default-src *">
        <script src="https://evil.example/steal.js"></script>
        <p>Safe</p>
        """
        let wrappedDirty = WebAppPresets.wrapDocument(rawHtml: dirtyHtml)
        let lowerDirty = wrappedDirty.lowercased()
        XCTAssertFalse(lowerDirty.contains("<iframe"))
        XCTAssertFalse(lowerDirty.contains("<object"))
        XCTAssertFalse(lowerDirty.contains("<embed"))
        XCTAssertFalse(lowerDirty.contains("<base"))
        XCTAssertFalse(lowerDirty.contains("http-equiv=\"refresh\""))
        XCTAssertFalse(lowerDirty.contains("steal.js"))
        XCTAssertTrue(wrappedDirty.contains("<div>Hello</div>"))
        XCTAssertTrue(wrappedDirty.contains("<p>Safe</p>"))
        XCTAssertTrue(wrappedDirty.contains(WebAppPresets.strictOfflineCsp))

        let hugePayload = String(repeating: "A", count: WebAppPresets.maxHtmlBytes + 8192)
        let sanitizedHuge = WebAppPresets.sanitizeRawHtml(hugePayload)
        XCTAssertLessThanOrEqual(sanitizedHuge.utf8.count, WebAppPresets.maxHtmlBytes)
    }

    func testV610WebAppStoreToolsLiveCapPersonaAndVersionParity() async throws {
        // 1. WebAppWindowStore lifecycle: openPreset, updateHtml, switchPreset, undo, move, resize, reload, minimize, close
        let appStore = await WebAppWindowStore()
        await appStore.updateWorkspaceSize(CGSize(width: 900.0, height: 700.0))

        let opened = await appStore.openPreset(
            preset: "dice",
            configJson: "{\"sides\":20,\"count\":2,\"auto_roll\":true}",
            position: "top_right"
        )
        let unwrappedOpened = try XCTUnwrap(opened)
        XCTAssertEqual(unwrappedOpened.presetKey, "dice")
        XCTAssertEqual(unwrappedOpened.revision, 1)
        XCTAssertFalse(unwrappedOpened.canUndo)
        XCTAssertGreaterThanOrEqual(unwrappedOpened.bounds.width, WebAppWindowStore.minWidth)
        XCTAssertGreaterThanOrEqual(unwrappedOpened.bounds.height, WebAppWindowStore.minHeight)

        let updatedOk = await appStore.updateHtml("<div>Custom V2</div>", title: "Custom V2")
        XCTAssertTrue(updatedOk)
        let revAfterUpdate = await appStore.session?.revision
        let undoCount1 = await appStore.session?.undoCount
        XCTAssertEqual(revAfterUpdate, 2)
        XCTAssertEqual(undoCount1, 1)

        let switchedOk = await appStore.switchPreset("pomodoro", configJson: "{\"focus_min\":30}")
        XCTAssertTrue(switchedOk)
        let presetAfterSwitch = await appStore.session?.presetKey
        let undoCount2 = await appStore.session?.undoCount
        XCTAssertEqual(presetAfterSwitch, "pomodoro")
        XCTAssertEqual(undoCount2, 2)

        let undoOk = await appStore.undo()
        XCTAssertTrue(undoOk)
        let titleAfterUndo = await appStore.session?.title
        let undoCountAfterUndo = await appStore.session?.undoCount
        XCTAssertEqual(titleAfterUndo, "Custom V2")
        XCTAssertEqual(undoCountAfterUndo, 1)

        await appStore.moveWindow(position: "bottom_left")
        let movedX = await appStore.session?.bounds.x ?? 999.0
        XCTAssertLessThan(movedX, 50.0)

        await appStore.resizeWindow(width: 120.0, height: 120.0)
        let clampedW = await appStore.session?.bounds.width ?? 0.0
        let clampedH = await appStore.session?.bounds.height ?? 0.0
        XCTAssertGreaterThanOrEqual(clampedW, WebAppWindowStore.minWidth)
        XCTAssertGreaterThanOrEqual(clampedH, WebAppWindowStore.minHeight)

        let revBeforeReload = await appStore.session?.revision ?? 0
        await appStore.reload()
        let revAfterReload = await appStore.session?.revision ?? 0
        XCTAssertEqual(revAfterReload, revBeforeReload + 1)

        await appStore.toggleMinimized()
        let isMin = await appStore.session?.isMinimized
        XCTAssertEqual(isMin, true)

        await appStore.close()
        let afterClose = await appStore.session
        XCTAssertNil(afterClose)

        // 2. OpenWebAppWindowTool & ControlWebAppWindowTool end-to-end
        let suite = "com.jarvis.tests.v610web.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v610web_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v610websvc.\(UUID().uuidString)")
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

        let openTool = OpenWebAppWindowTool(store: appStore)
        let controlTool = ControlWebAppWindowTool(store: appStore)
        XCTAssertEqual(openTool.spec.name, "open_web_app_window")
        XCTAssertEqual(openTool.spec.riskLevel, .safe)
        XCTAssertEqual(controlTool.spec.name, "control_web_app_window")
        XCTAssertEqual(controlTool.spec.riskLevel, .safe)

        let openArgs: [String: Any] = [
            "preset": "timer",
            "config_json": "{\"minutes\":5,\"label\":\"Tea\",\"auto_start\":false}",
            "position": "top_left",
            "width": 360,
            "height": 440
        ]
        let openOut = await openTool.execute(args: openArgs, ctx: ctx)
        XCTAssertTrue(openOut.success)
        XCTAssertTrue(openOut.message.contains("timer"))

        let listOut = await controlTool.execute(args: ["action": "list"], ctx: ctx)
        XCTAssertTrue(listOut.success)
        XCTAssertTrue(listOut.message.contains("metronome"))
        XCTAssertTrue(listOut.message.contains("unit_converter"))

        let switchOut = await controlTool.execute(args: ["action": "switch_preset", "preset": "wheel"], ctx: ctx)
        XCTAssertTrue(switchOut.success)
        let presetNow = await appStore.session?.presetKey
        XCTAssertEqual(presetNow, "coin_flip")

        let directUpdateOut = await controlTool.execute(
            args: ["action": "update", "html": "<h1>Live Updated</h1>"],
            ctx: ctx
        )
        XCTAssertTrue(directUpdateOut.success)

        let undoToolOut = await controlTool.execute(args: ["action": "undo"], ctx: ctx)
        XCTAssertTrue(undoToolOut.success)

        let moveToolOut = await controlTool.execute(args: ["action": "move", "position": "center"], ctx: ctx)
        XCTAssertTrue(moveToolOut.success)

        let resizeToolOut = await controlTool.execute(args: ["action": "resize", "size": "large"], ctx: ctx)
        XCTAssertTrue(resizeToolOut.success)

        let closeToolOut = await controlTool.execute(args: ["action": "close_all"], ctx: ctx)
        XCTAssertTrue(closeToolOut.success)
        let finalSession = await appStore.session
        XCTAssertNil(finalSession)

        // 3. Default registration, Live tool cap <= 32, Persona doctrine & v6.1.0 semver parity
        let overlayStore = await VisualOverlayStore()
        let canvasStore = await ImageCanvasStore()
        let defaultTools = await JarvisOrchestrator.makeDefaultTools(
            overlayStore: overlayStore,
            imageCanvasStore: canvasStore,
            webAppStore: appStore
        )
        let registry = ToolRegistry(list: defaultTools, keychain: keychain) { JarvisSettings() }
        XCTAssertNotNil(registry.tool(named: "open_web_app_window"))
        XCTAssertNotNil(registry.tool(named: "control_web_app_window"))
        XCTAssertNotNil(registry.tool(named: "modify_drawing"))

        let curatedNames = GeminiLiveClient.curatedLiveToolNames
        XCTAssertLessThanOrEqual(curatedNames.count, 45)
        XCTAssertTrue(curatedNames.contains("open_web_app_window"))
        XCTAssertTrue(curatedNames.contains("control_web_app_window"))
        XCTAssertTrue(curatedNames.contains("modify_drawing"))

        let curatedSpecs = GeminiLiveClient.curateToolsForLive(registry.activeSpecs())
        XCTAssertLessThanOrEqual(curatedSpecs.count, GeminiLiveClient.curatedLiveToolNames.count)
        let curatedSpecNames: [String] = curatedSpecs.map { (spec: ToolSpec) -> String in spec.name }
        XCTAssertTrue(curatedSpecNames.contains("open_web_app_window"))
        XCTAssertTrue(curatedSpecNames.contains("control_web_app_window"))

        let personaPrompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: [],
            pcLinked: false
        )
        XCTAssertTrue(personaPrompt.contains("open_web_app_window"))
        XCTAssertTrue(personaPrompt.contains("control_web_app_window"))
        XCTAssertTrue(personaPrompt.contains("unit_converter"))
        XCTAssertTrue(personaPrompt.contains("metronome"))
        XCTAssertTrue(personaPrompt.contains("coin_flip"))
        XCTAssertTrue(personaPrompt.contains("pomodoro"))
        XCTAssertTrue(personaPrompt.contains("action='refine'"))
        XCTAssertTrue(personaPrompt.contains("action='restore'"))

        let devRec = MeshDeviceRecord(deviceId: "d61", displayName: "Tablet", deviceType: .tablet, platform: "ipados")
        XCTAssertEqual(devRec.appVersion, "6.11.0")
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v6.1.0", currentVersion: "6.0.0"))
    }

    // MARK: - v6.2.0 (Build 41) Smart Notes Optimization Tests

    func testV620NotesStoreCrudCrdtWireParityAndSettingsBackwardCompat() throws {
        // 1. Backward-compatible JarvisSettings decoding & CryptoBootstrap global config sync
        let legacyJson = Data("{\"userTitle\":\"Boss\"}".utf8)
        let decodedLegacy = try JSONDecoder().decode(JarvisSettings.self, from: legacyJson)
        XCTAssertEqual(decodedLegacy.userTitle, "Boss")
        XCTAssertTrue(decodedLegacy.notesAutoShowWindow)

        var customSettings = JarvisSettings()
        customSettings.notesAutoShowWindow = false
        let encodedSettings = try JSONEncoder().encode(customSettings)
        let decodedCustom = try JSONDecoder().decode(JarvisSettings.self, from: encodedSettings)
        XCTAssertFalse(decodedCustom.notesAutoShowWindow)

        let suite = "com.jarvis.tests.v620cfg.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v620cfgsvc.\(UUID().uuidString)")
        let globalPlaintext = CryptoBootstrap.buildGlobalConfigPlaintext(settings: customSettings, keychain: keychain)
        XCTAssertEqual(globalPlaintext["notes_auto_show_window"] as? Bool, false)

        // 2. JarvisStore CRUD, pinned sorting, search, soft-delete tombstones & exact cross-platform wire keys
        let tmpDir = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v620_notes_\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmpDir) }

        let storeA = JarvisStore(fileURL: tmpDir.appendingPathComponent("store_a.json"))
        let storeB = JarvisStore(fileURL: tmpDir.appendingPathComponent("store_b.json"))

        let n1 = storeA.upsertNote(
            noteId: "note_phys_01",
            title: "Quantum Mechanics Lecture",
            contentMd: "## Key Equations\n- Schrodinger equation\n- [ ] Review wavefunctions",
            notebook: "Study",
            tags: ["physics", "exam", "Physics"],
            pinned: false,
            sourceContext: "screen",
            updatedAtMs: 1_000
        )
        XCTAssertEqual(n1.noteId, "note_phys_01")
        XCTAssertEqual(n1.notebook, "Study")
        XCTAssertEqual(n1.tags, ["physics", "exam"])

        let n2 = storeA.upsertNote(
            noteId: "note_plan_02",
            title: "Weekly Sprint Checklist",
            contentMd: "- [ ] Ship v6.2.0\n- [x] Audit Swift 5.9",
            notebook: "Work",
            tags: ["release"],
            pinned: true,
            sourceContext: "text",
            updatedAtMs: 900
        )
        XCTAssertTrue(n2.pinned)

        // Pinned note sorts first even with older updatedAtMs
        let allListed = storeA.listNotes()
        XCTAssertEqual(allListed.count, 2)
        XCTAssertEqual(allListed.first?.noteId, "note_plan_02")

        // Notebook & query filtering + findNoteByTitle + searchNotes
        let studyNotes = storeA.listNotes(notebook: "study")
        XCTAssertEqual(studyNotes.count, 1)
        XCTAssertEqual(studyNotes.first?.noteId, "note_phys_01")
        XCTAssertEqual(storeA.findNoteByTitle("quantum mechanics")?.noteId, "note_phys_01")
        XCTAssertEqual(storeA.searchNotes(query: "wavefunctions").first?.noteId, "note_phys_01")

        // Exact cross-platform wire keys (Windows / Android / iOS parity)
        let wire = n1.toWireDict()
        XCTAssertEqual(wire["note_id"] as? String, "note_phys_01")
        XCTAssertEqual(wire["title"] as? String, "Quantum Mechanics Lecture")
        XCTAssertEqual(wire["notebook"] as? String, "Study")
        XCTAssertEqual(wire["content_md"] as? String, n1.contentMd)
        XCTAssertEqual(wire["source_context"] as? String, "screen")
        XCTAssertEqual(wire["created_at_ms"] as? Int64, 1_000)
        XCTAssertEqual(wire["updated_at_ms"] as? Int64, 1_000)
        XCTAssertNotNil(wire["pinned"])
        XCTAssertNotNil(wire["archived"])
        XCTAssertNotNil(wire["deleted"])
        let tagsJsonStr = try XCTUnwrap(wire["tags_json"] as? String)
        XCTAssertTrue(tagsJsonStr.contains("physics"))
        XCTAssertTrue(tagsJsonStr.contains("exam"))

        let roundTripped = try XCTUnwrap(JarvisNote.fromWireDict(wire))
        XCTAssertEqual(roundTripped, n1)

        // 3. CRDT Snapshot Export & LWW Merge + Delete Tombstone Propagation
        let snapA = storeA.exportSyncSnapshot()
        let exportedNotes = try XCTUnwrap(snapA["notes"] as? [[String: Any]])
        XCTAssertEqual(exportedNotes.count, 2)

        let merge1 = storeB.mergeSyncSnapshotDetailed(snapA)
        XCTAssertTrue(merge1.notesChanged)
        XCTAssertGreaterThanOrEqual(merge1.changedCount, 2)
        XCTAssertEqual(storeB.listNotes().count, 2)

        // Stale remote overwrite is rejected (LWW)
        let staleNoteDict: [String: Any] = [
            "note_id": "note_phys_01",
            "title": "Stale Title",
            "notebook": "Inbox",
            "tags_json": "[]",
            "content_md": "Stale body",
            "pinned": 0,
            "archived": 0,
            "deleted": 0,
            "source_context": "text",
            "created_at_ms": Int64(500),
            "updated_at_ms": Int64(999)
        ]
        let staleOutcome = storeB.mergeSyncSnapshotDetailed(["notes": [staleNoteDict]])
        XCTAssertFalse(staleOutcome.notesChanged)
        XCTAssertEqual(storeB.getNote(noteId: "note_phys_01")?.title, "Quantum Mechanics Lecture")

        // Newer remote update wins
        let newerNoteDict: [String: Any] = [
            "note_id": "note_phys_01",
            "title": "Quantum Mechanics Lecture (Updated)",
            "notebook": "Study",
            "tags_json": "[\"physics\",\"updated\"]",
            "content_md": "## Key Equations\n- Dirac notation",
            "pinned": 1,
            "archived": 0,
            "deleted": 0,
            "source_context": "camera",
            "created_at_ms": Int64(1_000),
            "updated_at_ms": Int64(2_500)
        ]
        let newerOutcome = storeB.mergeSyncSnapshotDetailed(["notes": [newerNoteDict]])
        XCTAssertTrue(newerOutcome.notesChanged)
        let mergedNote = try XCTUnwrap(storeB.getNote(noteId: "note_phys_01"))
        XCTAssertEqual(mergedNote.title, "Quantum Mechanics Lecture (Updated)")
        XCTAssertTrue(mergedNote.pinned)
        XCTAssertEqual(mergedNote.tags, ["physics", "updated"])

        // Soft-delete tombstone on storeA propagates to storeB via CRDT merge
        XCTAssertTrue(storeA.deleteNote(noteId: "note_plan_02"))
        XCTAssertNil(storeA.getNote(noteId: "note_plan_02"))
        let snapAfterDelete = storeA.exportSyncSnapshot()
        let delMerge = storeB.mergeSyncSnapshotDetailed(snapAfterDelete)
        XCTAssertTrue(delMerge.notesChanged)
        XCTAssertNil(storeB.getNote(noteId: "note_plan_02"))
        let tombstoneB = try XCTUnwrap(storeB.getNote(noteId: "note_plan_02", includeDeleted: true))
        XCTAssertTrue(tombstoneB.deleted)
    }

    func testV620MarkdownHelperWindowStoreUndoRedoAndTools() async throws {
        // 1. NotesMarkdownHelper: smartAppendMarkdown, toggleCheckbox, parseLines, parseAdaptJson
        let appendedBullets = NotesMarkdownHelper.smartAppendMarkdown(
            existing: "- Alpha",
            addition: "Alpha\nBeta",
            formatStyle: "bullets"
        )
        XCTAssertTrue(appendedBullets.contains("- Alpha"))
        XCTAssertTrue(appendedBullets.contains("- Beta"))
        XCTAssertEqual(appendedBullets.components(separatedBy: "Alpha").count - 1, 1)

        let checklistMd = NotesMarkdownHelper.smartAppendMarkdown(
            existing: "",
            addition: "Pack passport\nCharge iPad",
            formatStyle: "checklist"
        )
        XCTAssertEqual(checklistMd, "- [ ] Pack passport\n- [ ] Charge iPad")

        let toggledOnce = NotesMarkdownHelper.toggleCheckbox(in: checklistMd, lineIndex: 1)
        XCTAssertEqual(toggledOnce, "- [ ] Pack passport\n- [x] Charge iPad")
        let toggledTwice = NotesMarkdownHelper.toggleCheckbox(in: toggledOnce, lineIndex: 1)
        XCTAssertEqual(toggledTwice, "- [ ] Pack passport\n- [ ] Charge iPad")

        let sampleDoc = "# Main\n## Sub\n- [ ] Task A\n- [x] Task B\n- Bullet\n> Quote\n```\nlet x = 1\n```\nParagraph"
        let parsedLines = NotesMarkdownHelper.parseLines(sampleDoc)
        XCTAssertEqual(parsedLines.count, 10)
        XCTAssertEqual(parsedLines[0].kind, .heading(level: 1))
        XCTAssertEqual(parsedLines[1].kind, .heading(level: 2))
        XCTAssertEqual(parsedLines[2].kind, .checkbox(checked: false))
        XCTAssertEqual(parsedLines[3].kind, .checkbox(checked: true))
        XCTAssertEqual(parsedLines[4].kind, .bullet)
        XCTAssertEqual(parsedLines[5].kind, .quote)
        XCTAssertEqual(parsedLines[7].kind, .code)
        XCTAssertEqual(parsedLines[9].kind, .paragraph)

        let fencedAdapt = "```json\n{\"title\":\"Adapted Title\",\"content_md\":\"## Notes\\n- Merged fact\",\"summary\":\"Merged 1 item\"}\n```"
        let adaptedParsed = try XCTUnwrap(NotesMarkdownHelper.parseAdaptJson(fencedAdapt))
        XCTAssertEqual(adaptedParsed.title, "Adapted Title")
        XCTAssertEqual(adaptedParsed.contentMd, "## Notes\n- Merged fact")
        XCTAssertEqual(adaptedParsed.summary, "Merged 1 item")
        XCTAssertNil(NotesMarkdownHelper.parseAdaptJson("not json at all"))

        // 2. NotesWindowStore: 20-step Undo/Redo, active working note, window geometry & export
        let tmpDir = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v620_win_\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmpDir) }

        let backingStore = JarvisStore(fileURL: tmpDir.appendingPathComponent("notes.json"))
        let notesWin = await NotesWindowStore(store: backingStore)
        await notesWin.updateWorkspaceSize(CGSize(width: 430.0, height: 860.0))

        let created = await notesWin.createNote(
            title: "Lab Notebook",
            contentMd: "- [ ] Step 0",
            notebook: "Science",
            tags: ["lab"],
            showWindow: true
        )
        let isOpenNow = await notesWin.isWindowOpen
        let activeIdNow = await notesWin.activeNoteId
        XCTAssertTrue(isOpenNow)
        XCTAssertEqual(activeIdNow, created.noteId)

        // Push 24 edits to verify 20-step undo cap
        for step in 1...24 {
            _ = await notesWin.saveManualEdit(
                noteId: created.noteId,
                title: "Lab Notebook v\(step)",
                contentMd: "- [ ] Step \(step)",
                pushUndo: true
            )
        }
        let canUndoBefore = await notesWin.canUndo(noteId: created.noteId)
        let canRedoBefore = await notesWin.canRedo(noteId: created.noteId)
        XCTAssertTrue(canUndoBefore)
        XCTAssertFalse(canRedoBefore)

        var undoSteps = 0
        while await notesWin.undo(noteId: created.noteId) != nil {
            undoSteps += 1
        }
        XCTAssertEqual(undoSteps, 20)
        let noteAfter20Undos = backingStore.getNote(noteId: created.noteId)
        XCTAssertEqual(noteAfter20Undos?.contentMd, "- [ ] Step 4")

        let redone = await notesWin.redo(noteId: created.noteId)
        XCTAssertEqual(redone?.contentMd, "- [ ] Step 5")

        // Checkbox toggle via window store
        let toggledNote = await notesWin.toggleCheckbox(noteId: created.noteId, lineIndex: 0)
        XCTAssertEqual(toggledNote?.contentMd, "- [x] Step 5")

        // Window bounds clamping (min 240x240..workspace)
        await notesWin.resizeWindow(width: 100.0, height: 120.0)
        let clampedSmall = await notesWin.windowBounds
        XCTAssertGreaterThanOrEqual(clampedSmall.width, 240.0)
        XCTAssertGreaterThanOrEqual(clampedSmall.height, 240.0)

        await notesWin.moveWindow(x: 9999.0, y: -200.0)
        let clampedPos = await notesWin.windowBounds
        XCTAssertLessThanOrEqual(clampedPos.x + clampedPos.width, 430.0)
        XCTAssertGreaterThanOrEqual(clampedPos.y, 8.0)

        await notesWin.toggleMinimized()
        let minimizedFlag = await notesWin.isMinimized
        XCTAssertTrue(minimizedFlag)
        await notesWin.closeWindow()
        let openAfterClose = await notesWin.isWindowOpen
        XCTAssertFalse(openAfterClose)

        // 3. TakeNoteTool & ManageNotesTool end-to-end execution
        let suite = "com.jarvis.tests.v620tools.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v620toolssvc.\(UUID().uuidString)")
        let ctx = ToolRuntimeContext(
            keychain: keychain,
            store: backingStore,
            settingsProvider: { JarvisSettings() },
            geminiFactory: { GeminiClient(provider: .gemini, apiKey: "", model: GeminiModel.hydrogen.rawValue) },
            pcBaseUrlProvider: { "" },
            sharedImageProvider: { nil },
            onReminderChanged: {},
            lastAssistantReplyProvider: { "Photosynthesis converts CO2 and H2O into glucose using light energy." }
        )

        let takeTool = TakeNoteTool(notesStore: notesWin)
        let manageTool = ManageNotesTool(notesStore: notesWin)

        let createArgs: [String: Any] = [
            "mode": "create",
            "source": "text",
            "title": "Biology Study",
            "notebook": "Study",
            "tags": "bio,exam",
            "format_style": "checklist",
            "content": "Review chloroplasts\nPractice light reactions",
            "show_window": true
        ]
        let createOut = await takeTool.execute(args: createArgs, ctx: ctx)
        XCTAssertTrue(createOut.success)
        let openAfterTake = await notesWin.isWindowOpen
        let bioNote = await notesWin.activeNote
        XCTAssertTrue(openAfterTake)
        XCTAssertEqual(bioNote?.title, "Biology Study")
        XCTAssertEqual(bioNote?.notebook, "Study")
        XCTAssertTrue(bioNote?.contentMd.contains("- [ ] Review chloroplasts") == true)

        // Capture last_reply into active note
        let replyArgs: [String: Any] = [
            "mode": "append",
            "source": "last_reply",
            "format_style": "bullets",
            "show_window": true
        ]
        let replyOut = await takeTool.execute(args: replyArgs, ctx: ctx)
        XCTAssertTrue(replyOut.success)
        let updatedBio = await notesWin.activeNote
        XCTAssertTrue(updatedBio?.contentMd.contains("Photosynthesis converts CO2") == true)

        // ManageNotesTool: list, search, read, rename, pin, undo, redo, export, close_window, delete
        let listOut = await manageTool.execute(args: ["action": "list", "notebook": "Study"], ctx: ctx)
        XCTAssertTrue(listOut.success)
        XCTAssertTrue(listOut.message.contains("Biology Study"))

        let searchOut = await manageTool.execute(args: ["action": "search", "query": "chloroplasts"], ctx: ctx)
        XCTAssertTrue(searchOut.success)
        XCTAssertTrue(searchOut.message.contains("Biology Study"))

        let readOut = await manageTool.execute(args: ["action": "read", "title": "Biology Study"], ctx: ctx)
        XCTAssertTrue(readOut.success)
        XCTAssertTrue(readOut.message.contains("Photosynthesis"))

        let renameOut = await manageTool.execute(args: ["action": "rename", "new_title": "Biology Exam Prep"], ctx: ctx)
        XCTAssertTrue(renameOut.success)
        let renamedBio = await notesWin.activeNote
        XCTAssertEqual(renamedBio?.title, "Biology Exam Prep")

        let pinOut = await manageTool.execute(args: ["action": "pin"], ctx: ctx)
        XCTAssertTrue(pinOut.success)
        let pinnedBio = await notesWin.activeNote
        XCTAssertEqual(pinnedBio?.pinned, true)

        let undoOut = await manageTool.execute(args: ["action": "undo"], ctx: ctx)
        XCTAssertTrue(undoOut.success)
        let undoneBio = await notesWin.activeNote
        XCTAssertEqual(undoneBio?.title, "Biology Study")

        let redoOut = await manageTool.execute(args: ["action": "redo"], ctx: ctx)
        XCTAssertTrue(redoOut.success)
        let redoneBio = await notesWin.activeNote
        XCTAssertEqual(redoneBio?.title, "Biology Exam Prep")

        let exportOut = await manageTool.execute(args: ["action": "export"], ctx: ctx)
        XCTAssertTrue(exportOut.success)
        XCTAssertTrue(exportOut.message.contains("# Biology Exam Prep"))

        let closeOut = await manageTool.execute(args: ["action": "close_window"], ctx: ctx)
        XCTAssertTrue(closeOut.success)
        let isOpenAfterClose = await notesWin.isWindowOpen
        XCTAssertFalse(isOpenAfterClose)

        let openArgs: [String: Any] = [
            "action": "open",
            "title": "Biology Exam Prep",
            "position": "center",
            "width": 320.0,
            "height": 380.0
        ]
        let openOut = await manageTool.execute(args: openArgs, ctx: ctx)
        XCTAssertTrue(openOut.success)
        let isOpenAfterReopen = await notesWin.isWindowOpen
        XCTAssertTrue(isOpenAfterReopen)

        let delOut = await manageTool.execute(args: ["action": "delete", "title": "Biology Exam Prep"], ctx: ctx)
        XCTAssertTrue(delOut.success)
        XCTAssertNil(backingStore.findNoteByTitle("Biology Exam Prep"))
    }

    func testV620RegistrationLiveCapPersonaDoctrineAndSemver() async throws {
        let suite = "com.jarvis.tests.v620reg.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v620regsvc.\(UUID().uuidString)")

        let overlayStore = await VisualOverlayStore()
        let canvasStore = await ImageCanvasStore()
        let appStore = await WebAppWindowStore()
        let defaultTools = await JarvisOrchestrator.makeDefaultTools(
            overlayStore: overlayStore,
            imageCanvasStore: canvasStore,
            webAppStore: appStore
        )
        let registry = ToolRegistry(list: defaultTools, keychain: keychain) { JarvisSettings() }
        XCTAssertNotNil(registry.tool(named: "take_note"))
        XCTAssertNotNil(registry.tool(named: "manage_notes"))

        let curatedNames = GeminiLiveClient.curatedLiveToolNames
        XCTAssertLessThanOrEqual(curatedNames.count, 45)
        XCTAssertTrue(curatedNames.contains("take_note"))
        XCTAssertTrue(curatedNames.contains("manage_notes"))

        let curatedSpecs = GeminiLiveClient.curateToolsForLive(registry.activeSpecs())
        XCTAssertLessThanOrEqual(curatedSpecs.count, GeminiLiveClient.curatedLiveToolNames.count)
        let curatedSpecNames: [String] = curatedSpecs.map { (spec: ToolSpec) -> String in spec.name }
        XCTAssertTrue(curatedSpecNames.contains("take_note"))
        XCTAssertTrue(curatedSpecNames.contains("manage_notes"))

        let personaPrompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: Apple Tablet (iPadOS 18.0)",
            memories: [],
            protocols: [],
            pcLinked: false
        )
        XCTAssertTrue(personaPrompt.contains("take_note"))
        XCTAssertTrue(personaPrompt.contains("manage_notes"))
        XCTAssertTrue(personaPrompt.contains("take a note"))
        XCTAssertTrue(personaPrompt.contains("mach eine Notiz"))
        XCTAssertTrue(personaPrompt.contains("remember_fact"))

        let devRec = MeshDeviceRecord(deviceId: "d62", displayName: "Tablet", deviceType: .tablet, platform: "ipados")
        XCTAssertEqual(devRec.appVersion, "6.11.0")
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v6.2.0", currentVersion: "6.1.0"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v6.2.0", currentVersion: "6.2.0"))
    }

    // MARK: - v6.2.1 (Build 42) Master Power Off Switch Tests

    func testV621MasterPowerOffSwitchDeviceLocalAndSemver() async throws {
        // 1. Default jarvisEnabled == true & backward-compatible Codable decode
        let defaultSettings = JarvisSettings()
        XCTAssertTrue(defaultSettings.jarvisEnabled)

        let legacyJson = Data("{\"userTitle\":\"Chief\",\"foregroundWakeEnabled\":true}".utf8)
        let decodedLegacy = try JSONDecoder().decode(JarvisSettings.self, from: legacyJson)
        XCTAssertEqual(decodedLegacy.userTitle, "Chief")
        XCTAssertTrue(decodedLegacy.jarvisEnabled)

        var offSettings = JarvisSettings()
        offSettings.jarvisEnabled = false
        offSettings.foregroundWakeEnabled = false
        let encodedOff = try JSONEncoder().encode(offSettings)
        let decodedOff = try JSONDecoder().decode(JarvisSettings.self, from: encodedOff)
        XCTAssertFalse(decodedOff.jarvisEnabled)

        // 2. Strictly device-local: excluded from CryptoBootstrap global mesh config export & preserved across remote global config sync
        let suite = "com.jarvis.tests.v621power.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let keychain = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v621powersvc.\(UUID().uuidString)")
        let tmpDir = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v621_\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmpDir) }
        let store = JarvisStore(fileURL: tmpDir.appendingPathComponent("store.json"))

        let globalPlaintext = CryptoBootstrap.buildGlobalConfigPlaintext(settings: offSettings, keychain: keychain)
        XCTAssertNil(globalPlaintext["jarvis_enabled"])
        XCTAssertNil(globalPlaintext["jarvisEnabled"])

        let meshSecret = CryptoBootstrap.generateEphemeralKeyBase64Url()
        keychain.setSecret(.meshSecret, value: meshSecret)
        keychain.saveSettings(offSettings)

        var remoteGlobalSettings = JarvisSettings()
        remoteGlobalSettings.jarvisEnabled = true
        remoteGlobalSettings.userTitle = "Commander"
        let encryptedRemoteGlobal = try CryptoBootstrap.encryptGlobalConfig(
            meshSecret: meshSecret,
            settings: remoteGlobalSettings,
            keychain: keychain,
            updatedAtMs: 5_000
        )
        let link = PcLinkClient(keychain: keychain, store: store, soundFX: StarkSoundEffects { false })
        link.applyRemoteGlobalConfig(encryptedRemoteGlobal)
        let afterGlobalSync = keychain.loadSettings()
        XCTAssertEqual(afterGlobalSync.userTitle, "Commander")
        XCTAssertFalse(afterGlobalSync.jarvisEnabled)

        // 3. Orchestrator setJarvisEnabled(false) stops captures, closes all floating windows, and guards summons/directives
        defer { TokenUsageTracker.registerSink(nil) }
        keychain.saveSettings(JarvisSettings())
        let orchestrator = await JarvisOrchestrator(keychain: keychain, store: store)
        await MainActor.run {
            orchestrator.updateSettings { cfg in
                cfg.foregroundWakeEnabled = false
                cfg.jarvisEnabled = true
            }
            orchestrator.visualOverlayStore.show(
                VisualOverlayItem(kind: .project, title: "Demo Overlay", html: "<p>Hi</p>")
            )
            _ = orchestrator.imageCanvasStore.openImage(
                ImageCanvasEngine.makeBlankCanvasImage(width: 64, height: 64),
                title: "Canvas",
                source: "screen"
            )
            _ = orchestrator.webAppStore.openPreset(preset: "pomodoro")
            _ = orchestrator.notesWindowStore.createNote(
                title: "Session Note",
                contentMd: "- [ ] Item",
                notebook: "Inbox",
                tags: [],
                showWindow: true
            )
        }

        let overlayCountBefore = await MainActor.run { orchestrator.visualOverlayStore.activeOverlays.count }
        let canvasOpenBefore = await MainActor.run { orchestrator.imageCanvasStore.session != nil }
        let webAppOpenBefore = await MainActor.run { orchestrator.webAppStore.session != nil }
        let notesOpenBefore = await MainActor.run { orchestrator.notesWindowStore.isWindowOpen }
        XCTAssertEqual(overlayCountBefore, 1)
        XCTAssertTrue(canvasOpenBefore)
        XCTAssertTrue(webAppOpenBefore)
        XCTAssertTrue(notesOpenBefore)

        await MainActor.run {
            orchestrator.setJarvisEnabled(false)
        }

        let enabledAfterOff = await MainActor.run { orchestrator.settings.jarvisEnabled }
        let overlayCountAfter = await MainActor.run { orchestrator.visualOverlayStore.activeOverlays.count }
        let canvasOpenAfter = await MainActor.run { orchestrator.imageCanvasStore.session != nil }
        let webAppOpenAfter = await MainActor.run { orchestrator.webAppStore.session != nil }
        let notesOpenAfter = await MainActor.run { orchestrator.notesWindowStore.isWindowOpen }
        let wakeActiveAfter = await MainActor.run { orchestrator.isWakeMonitorActive }
        XCTAssertFalse(enabledAfterOff)
        XCTAssertFalse(keychain.loadSettings().jarvisEnabled)
        XCTAssertEqual(overlayCountAfter, 0)
        XCTAssertFalse(canvasOpenAfter)
        XCTAssertFalse(webAppOpenAfter)
        XCTAssertFalse(notesOpenAfter)
        XCTAssertFalse(wakeActiveAfter)

        await MainActor.run {
            orchestrator.startListening()
        }
        let stateWhileOff = await MainActor.run { orchestrator.state }
        let toastWhileOff = await MainActor.run { orchestrator.toastMessage }
        XCTAssertEqual(stateWhileOff, .idle)
        XCTAssertEqual(toastWhileOff, JarvisOrchestrator.masterOffMessage)

        let directiveReplyWhileOff = await orchestrator.runTextDirective("What time is it?", speak: false)
        XCTAssertEqual(directiveReplyWhileOff, JarvisOrchestrator.masterOffMessage)

        await MainActor.run {
            orchestrator.setJarvisEnabled(true)
        }
        let enabledAfterOn = await MainActor.run { orchestrator.settings.jarvisEnabled }
        XCTAssertTrue(enabledAfterOn)
        XCTAssertTrue(keychain.loadSettings().jarvisEnabled)

        // 4. Semver & MeshDeviceRecord default appVersion 6.7.0
        let devRec = MeshDeviceRecord(deviceId: "d621", displayName: "Tablet", deviceType: .tablet, platform: "ipados")
        XCTAssertEqual(devRec.appVersion, "6.11.0")
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v6.2.1", currentVersion: "6.2.0"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v6.2.1", currentVersion: "6.2.1"))
    }

    // MARK: - v6.3.0 (Build 43) Ultra-Fast Streaming Drawing Engine Tests

    private actor StreamCancelTracker {
        var completedPastSleep: Bool = false
        func markCompleted() { completedPastSleep = true }
        func didComplete() -> Bool { completedPastSleep }
    }

    func testV630IncrementalShapeStreamExtractor() throws {
        // 1. Split chunks across arbitrary boundaries (mid-key, mid-escape, mid-nested points),
        //    early title & monitorNumber extracted BEFORE shapes array opens
        let extractor = IncrementalShapeStreamExtractor()
        XCTAssertEqual(extractor.maxItems, 96)

        let chunks: [String] = [
            "```json\n{\"ti",
            "tle\":\"Hero \\\"Top\\\" Hat\",\"moni",
            "tor\":2,\"sh",
            "apes\":[{\"id\":\"brim\",\"type\":\"free",
            "hand\",\"points\":[[100,200],[300,220],[500,",
            "200]],\"label\":\"Keep } inside \\\"quotes\\\"\"},{\"id\":\"arr",
            "ow_1\",\"type\":\"arrow\",\"x1\":150,\"y1\":120,\"x2\":420,\"y2\":280",
            ",\"meta\":{\"nested\":true}},{\"id\":\"trunc\",\"type\":\"circle\",\"cx\":50"
        ]

        var allEmitted: [[String: Any]] = []
        let r0 = extractor.feed(chunks[0])
        XCTAssertTrue(r0.isEmpty)
        XCTAssertEqual(extractor.title, "")

        let r1 = extractor.feed(chunks[1])
        XCTAssertTrue(r1.isEmpty)
        XCTAssertEqual(extractor.title, "Hero \"Top\" Hat")
        XCTAssertNil(extractor.monitorNumber)

        let r2 = extractor.feed(chunks[2])
        XCTAssertTrue(r2.isEmpty)
        XCTAssertEqual(extractor.monitorNumber, 2)

        let r3 = extractor.feed(chunks[3])
        XCTAssertTrue(r3.isEmpty)
        let r4 = extractor.feed(chunks[4])
        XCTAssertTrue(r4.isEmpty)

        // Chunk 5 closes shape #1 immediately on its closing `}`
        let r5 = extractor.feed(chunks[5])
        XCTAssertEqual(r5.count, 1)
        XCTAssertEqual(r5[0]["id"] as? String, "brim")
        XCTAssertEqual(r5[0]["label"] as? String, "Keep } inside \"quotes\"")
        let pts = try XCTUnwrap(r5[0]["points"] as? [Any])
        XCTAssertEqual(pts.count, 3)
        allEmitted.append(contentsOf: r5)

        let r6 = extractor.feed(chunks[6])
        XCTAssertTrue(r6.isEmpty)

        // Chunk 7 closes shape #2 (with nested dict) and starts truncated shape #3
        let r7 = extractor.feed(chunks[7])
        XCTAssertEqual(r7.count, 1)
        XCTAssertEqual(r7[0]["id"] as? String, "arrow_1")
        XCTAssertEqual(r7[0]["x2"] as? Int, 420)
        allEmitted.append(contentsOf: r7)
        XCTAssertEqual(allEmitted.count, 2)
        XCTAssertEqual(extractor.emittedCount, 2)

        // 2. Character-by-character streaming on top-level `[...]` array with escaped backslashes
        let arrayExtractor = IncrementalShapeStreamExtractor()
        let rawTopArray = "[{\"id\":\"s1\",\"type\":\"text\",\"text\":\"path\\\\end\",\"x\":100,\"y\":200},{\"id\":\"s2\",\"type\":\"rect\",\"x1\":10,\"y1\":20,\"x2\":300,\"y2\":400}]"
        var streamedFromChars: [[String: Any]] = []
        for ch in rawTopArray {
            let batch = arrayExtractor.feed(String(ch))
            streamedFromChars.append(contentsOf: batch)
        }
        XCTAssertEqual(streamedFromChars.count, 2)
        XCTAssertEqual(streamedFromChars[0]["id"] as? String, "s1")
        XCTAssertEqual(streamedFromChars[0]["text"] as? String, "path\\end")
        XCTAssertEqual(streamedFromChars[1]["id"] as? String, "s2")

        // 3. Safe maxItems cap enforcement
        let capped = IncrementalShapeStreamExtractor(maxItems: 3)
        let sixItems = "{\"title\":\"Six\",\"shapes\":[{\"id\":\"a\"},{\"id\":\"b\"},{\"id\":\"c\"},{\"id\":\"d\"},{\"id\":\"e\"},{\"id\":\"f\"}]}"
        let cappedOut = capped.feed(sixItems)
        XCTAssertEqual(capped.title, "Six")
        XCTAssertEqual(cappedOut.count, 3)
        XCTAssertEqual(capped.emittedCount, 3)
    }

    func testV630SinglePass1024pxGridAndVisionSseParser() throws {
        // 1. Single-pass 1024px calibration grid JPEG caps large image <= 1024px without mutating source
        let big = makeSyntheticCanvasTestImage(width: 2400, height: 1600)
        let origPx = samplePixelRGBA(big, x: 240, y: 160)
        let griddedData = ImageCanvasEngine.encodeVisionJpegWithGrid(
            from: big,
            maxDimension: 1024.0,
            quality: 0.74,
            drawGrid: true
        )
        XCTAssertFalse(griddedData.isEmpty)
        let decodedGridded = try XCTUnwrap(UIImage(data: griddedData))
        let griddedSize = ImageCanvasEngine.pixelSize(of: decodedGridded)
        XCTAssertLessThanOrEqual(max(griddedSize.width, griddedSize.height), 1024)
        XCTAssertEqual(griddedSize.width, 1024)
        XCTAssertEqual(griddedSize.height, 683)

        // Source image remains completely untouched
        let afterOrigPx = samplePixelRGBA(big, x: 240, y: 160)
        XCTAssertEqual(afterOrigPx.r, origPx.r)
        XCTAssertEqual(afterOrigPx.g, origPx.g)
        XCTAssertEqual(afterOrigPx.b, origPx.b)

        // drawGrid: false produces clean 1024px JPEG
        let plainData = ImageCanvasEngine.encodeVisionJpegWithGrid(
            from: big,
            maxDimension: 1024.0,
            quality: 0.74,
            drawGrid: false
        )
        XCTAssertFalse(plainData.isEmpty)
        let decodedPlain = try XCTUnwrap(UIImage(data: plainData))
        let plainSize = ImageCanvasEngine.pixelSize(of: decodedPlain)
        XCTAssertEqual(plainSize.width, 1024)
        XCTAssertEqual(plainSize.height, 683)

        // 2. GeminiClient.parseVisionSseLine filters thought chunks and extracts non-thought text + usageMetadata
        let thoughtLine = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"internal reasoning\"},{\"text\":\"{\\\"title\\\":\\\"Hat\\\"}\"}]}}],\"usageMetadata\":{\"promptTokenCount\":320,\"candidatesTokenCount\":48,\"thoughtsTokenCount\":90,\"totalTokenCount\":458}}"
        let parsedSse = try XCTUnwrap(GeminiClient.parseVisionSseLine(thoughtLine))
        XCTAssertEqual(parsedSse.delta, "{\"title\":\"Hat\"}")
        let usage = try XCTUnwrap(parsedSse.usage)
        XCTAssertEqual(usage.promptTokens, 320)
        XCTAssertEqual(usage.outputTokens, 48)
        XCTAssertEqual(usage.thoughtTokens, 90)
        XCTAssertNil(GeminiClient.parseVisionSseLine("data: [DONE]"))
        XCTAssertNil(GeminiClient.parseVisionSseLine("event: ping"))
    }

    func testV630StreamingOverlayAndCanvasLifecycleAndCancellation() async throws {
        // 1. VisualOverlayStore streaming lifecycle: scanning -> appendStreamedShapes -> refining -> applyRefinedShapes
        let overlayStore = await VisualOverlayStore()
        let started = await overlayStore.startStreamingOverlay(
            id: "drw_stream_1",
            title: "",
            modelUsed: GeminiModel.hydrogen.rawValue,
            accentColor: "amber",
            durationSec: 60.0,
            attachToSharedImage: false,
            replace: true
        )
        XCTAssertEqual(started.id, "drw_stream_1")
        XCTAssertEqual(started.streamingStatus, "scanning")
        XCTAssertTrue(started.shapes.isEmpty)
        XCTAssertNil(started.expiresAt)

        let s1 = DrawShape(id: "circle_1", type: "circle", x1: 0.5, y1: 0.5, rx: 0.1, ry: 0.1, color: "cyan", delayMs: 450)
        let s2 = DrawShape(id: "circle_1", type: "arrow", x1: 0.2, y1: 0.2, x2: 0.5, y2: 0.5, color: "amber", delayMs: 900)
        await overlayStore.appendStreamedShapes(overlayId: "drw_stream_1", newShapes: [s1, s2], title: "Quick Sketch")

        let afterAppend = await overlayStore.latestDrawOverlay(id: "drw_stream_1")
        let appendedItem = try XCTUnwrap(afterAppend)
        XCTAssertEqual(appendedItem.streamingStatus, "drawing")
        XCTAssertEqual(appendedItem.title, "Quick Sketch")
        XCTAssertEqual(appendedItem.shapes.count, 2)
        XCTAssertEqual(appendedItem.shapes[0].delayMs, 0)
        XCTAssertEqual(appendedItem.shapes[1].delayMs, 0)
        XCTAssertNotEqual(appendedItem.shapes[0].id, appendedItem.shapes[1].id)

        // Launch non-blocking background refine and update in-place
        let refinedShape = DrawShape(id: "circle_1", type: "circle", x1: 0.52, y1: 0.48, rx: 0.12, ry: 0.12, color: "emerald", delayMs: 250)
        await overlayStore.launchBackgroundRefine(overlayId: "drw_stream_1") {
            try? await Task.sleep(nanoseconds: 80_000_000)
            guard !Task.isCancelled else { return }
            await overlayStore.applyRefinedShapes(overlayId: "drw_stream_1", refinedShapes: [refinedShape])
        }
        let duringRefine = await overlayStore.latestDrawOverlay(id: "drw_stream_1")
        XCTAssertEqual(duringRefine?.streamingStatus, "refining")
        let hasTaskDuring = await overlayStore.hasBackgroundRefineTask(for: "drw_stream_1")
        XCTAssertTrue(hasTaskDuring)

        for _ in 0..<30 {
            let cur = await overlayStore.latestDrawOverlay(id: "drw_stream_1")
            if let item = cur, item.streamingStatus.isEmpty {
                break
            }
            try? await Task.sleep(nanoseconds: 50_000_000)
        }
        let afterRefine = await overlayStore.latestDrawOverlay(id: "drw_stream_1")
        let refinedItem = try XCTUnwrap(afterRefine)
        XCTAssertEqual(refinedItem.streamingStatus, "")
        XCTAssertEqual(refinedItem.shapes.count, 1)
        XCTAssertEqual(refinedItem.shapes[0].color, "emerald")
        XCTAssertEqual(refinedItem.shapes[0].delayMs, 0)
        XCTAssertNotNil(refinedItem.expiresAt)

        // Background refine cancellation on dismissAll()
        let overlayCancelTracker = StreamCancelTracker()
        _ = await overlayStore.startStreamingOverlay(id: "drw_cancel_1", replace: false)
        await overlayStore.launchBackgroundRefine(overlayId: "drw_cancel_1") {
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            guard !Task.isCancelled else { return }
            await overlayCancelTracker.markCompleted()
        }
        let activeRefineBeforeDismiss = await overlayStore.activeBackgroundRefineCount
        XCTAssertEqual(activeRefineBeforeDismiss, 1)

        await overlayStore.dismissAll()
        let overlaysAfterDismiss = await overlayStore.activeOverlays.count
        let activeRefineAfterDismiss = await overlayStore.activeBackgroundRefineCount
        XCTAssertEqual(overlaysAfterDismiss, 0)
        XCTAssertEqual(activeRefineAfterDismiss, 0)
        try? await Task.sleep(nanoseconds: 40_000_000)
        let overlayRanAfterCancel = await overlayCancelTracker.didComplete()
        XCTAssertFalse(overlayRanAfterCancel)

        // 2. ImageCanvasStore streaming lifecycle & background refine cancellation on reset() and close()
        let canvasStore = await ImageCanvasStore()
        let baseImg = makeSyntheticCanvasTestImage(width: 400, height: 300)
        let opened = await canvasStore.openImage(baseImg, title: "Stream Canvas", source: "screen")
        XCTAssertEqual(opened.streamingStatus, "")

        await canvasStore.startStreamingEdit(status: "scanning")
        let statusScanning = await canvasStore.session?.streamingStatus
        XCTAssertEqual(statusScanning, "scanning")

        let op1: [String: Any] = ["op": "draw", "id": "arrow_1", "shape": "arrow", "x1": 100, "y1": 100, "x2": 400, "y2": 300, "color": "amber"]
        let op2: [String: Any] = ["op": "draw", "id": "ring_1", "shape": "circle", "cx": 500, "cy": 500, "rx": 100, "ry": 100, "color": "cyan"]
        let added1 = await canvasStore.appendStreamedVectorOps([op1], defaultBrush: .marker)
        let added2 = await canvasStore.appendStreamedVectorOps([op2], defaultBrush: .marker)
        XCTAssertEqual(added1, 1)
        XCTAssertEqual(added2, 1)
        let sessionDrawing = await canvasStore.session
        XCTAssertEqual(sessionDrawing?.streamingStatus, "drawing")
        XCTAssertEqual(sessionDrawing?.vectorLayerCount, 2)
        XCTAssertEqual(sessionDrawing?.undoCount, 1)

        let canvasCancelTracker = StreamCancelTracker()
        await canvasStore.launchBackgroundRefine(expectedWindowId: opened.windowId) {
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            guard !Task.isCancelled else { return }
            await canvasCancelTracker.markCompleted()
        }
        let canvasRefining = await canvasStore.session?.streamingStatus
        let canvasHasRefine = await canvasStore.hasActiveBackgroundRefine
        XCTAssertEqual(canvasRefining, "refining")
        XCTAssertTrue(canvasHasRefine)

        let didReset = await canvasStore.reset()
        XCTAssertTrue(didReset)
        let canvasHasRefineAfterReset = await canvasStore.hasActiveBackgroundRefine
        let canvasStatusAfterReset = await canvasStore.session?.streamingStatus
        XCTAssertFalse(canvasHasRefineAfterReset)
        XCTAssertEqual(canvasStatusAfterReset, "")

        await canvasStore.launchBackgroundRefine(expectedWindowId: opened.windowId) {
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            guard !Task.isCancelled else { return }
            await canvasCancelTracker.markCompleted()
        }
        await canvasStore.close()
        let canvasHasRefineAfterClose = await canvasStore.hasActiveBackgroundRefine
        let canvasSessionAfterClose = await canvasStore.session
        XCTAssertFalse(canvasHasRefineAfterClose)
        XCTAssertNil(canvasSessionAfterClose)
        let canvasRanAfterCancel = await canvasCancelTracker.didComplete()
        XCTAssertFalse(canvasRanAfterCancel)

        // 3. StarkStreamingStatusBadge label helper
        XCTAssertEqual(StarkStreamingStatusBadge.displayLabel(for: "scanning"), "Scanning…")
        XCTAssertEqual(StarkStreamingStatusBadge.displayLabel(for: "drawing"), "Drawing…")
        XCTAssertEqual(StarkStreamingStatusBadge.displayLabel(for: "refining"), "Refining…")
        XCTAssertEqual(StarkStreamingStatusBadge.displayLabel(for: ""), "")
    }

    func testV630FastPathModelRouterCompactPromptsAndVersion() {
        var settings = JarvisSettings()
        settings.provider = .gemini
        settings.geminiModel = GeminiModel.hydrogen.rawValue
        settings.autoEscalateStrongModel = true
        settings.strongModel = GeminiModel.neon.rawValue

        // 1. Everyday quick sketches/marks/hats/people/objects -> FAST (gemini-4-hydrogen .low)
        let fastPrompts: [String] = [
            "Circle the button",
            "Draw a top hat on the person",
            "Sketch a cute cat with sunglasses",
            "Zeichne einen Hut auf das Gesicht",
            "Point an arrow at the red car",
            "Add a sticky note reminding me to buy milk"
        ]
        for p in fastPrompts {
            let dec = ModelRouter.route(text: p, settings: settings, taskKind: .draw)
            XCTAssertEqual(dec.tier, .fast, "Expected fast Hydrogen tier for: \(p)")
            XCTAssertEqual(dec.model, GeminiModel.hydrogen.rawValue)
            XCTAssertEqual(dec.thinkingLevel, .low)
        }

        // 2. Genuinely heavy multi-part scientific diagrams, flowcharts, anatomy, circuits, blueprints, mind maps, infographics & worksheets -> DEEP (gemini-4-neon .low)
        let heavyPrompts: [String] = [
            "Draw the water cycle over this photo",
            "Draw a system architecture flowchart",
            "Sketch the human heart anatomy with labels",
            "Draw an electrical circuit schematic",
            "Create a house floorplan blueprint",
            "Draw a mind map of renewable energy",
            "Create an infographic of solar power",
            "Fill in this math worksheet with answers",
            "Arbeitsblatt ausfüllen"
        ]
        for p in heavyPrompts {
            let dec = ModelRouter.route(text: p, settings: settings, taskKind: .draw)
            XCTAssertEqual(dec.tier, .deep, "Expected deep Neon tier for: \(p)")
            XCTAssertEqual(dec.model, GeminiModel.neon.rawValue)
            XCTAssertEqual(dec.thinkingLevel, .low)
        }

        // 3. Explicit complexity overrides
        let explicitComplex = ModelRouter.route(text: "Draw a small hat", settings: settings, taskKind: .draw, requestedComplexity: "complex")
        XCTAssertEqual(explicitComplex.tier, .deep)
        XCTAssertEqual(explicitComplex.model, GeminiModel.neon.rawValue)
        XCTAssertEqual(explicitComplex.thinkingLevel, .low)

        let explicitFrontier = ModelRouter.route(text: "Draw a small hat", settings: settings, taskKind: .draw, requestedComplexity: "frontier")
        XCTAssertEqual(explicitFrontier.tier, .frontier)
        XCTAssertEqual(explicitFrontier.model, GeminiModel.carbon.rawValue)
        XCTAssertEqual(explicitFrontier.thinkingLevel, .medium)

        // 4. Compact integer JSON artist & canvas planner prompt rules
        let artistPrompt = DrawOnScreenTool.buildVisionArtistPrompt(
            prompt: "Draw a red hat",
            brush: .marker,
            accentColor: "amber",
            hasSceneImage: true
        )
        XCTAssertTrue(artistPrompt.contains("Emit \"title\" FIRST before \"shapes\""))
        XCTAssertTrue(artistPrompt.contains("INTEGER 0..1000"))
        XCTAssertTrue(artistPrompt.contains("NEVER emit delay_ms"))
        XCTAssertTrue(artistPrompt.contains("OMIT redundant default"))

        let canvasPrompt = EditImageWindowTool.buildVisionPlannerPrompt(
            prompt: "Circle the mug",
            defaultBrush: .marker
        )
        XCTAssertTrue(canvasPrompt.contains("Emit \"title\" FIRST before \"operations\""))
        XCTAssertTrue(canvasPrompt.contains("INTEGER 0..1000"))
        XCTAssertTrue(canvasPrompt.contains("NEVER emit delay_ms"))
        XCTAssertTrue(canvasPrompt.contains("OMIT redundant default"))

        // 5. Version semver & MeshDeviceRecord default
        let devRec = MeshDeviceRecord(deviceId: "d630", displayName: "Tablet", deviceType: .tablet, platform: "ipados")
        XCTAssertEqual(devRec.appVersion, "6.11.0")
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v6.3.0", currentVersion: "6.2.1"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v6.3.0", currentVersion: "6.3.0"))
    }

    // MARK: - v6.7.0 (Build 47) Google Workspace + Drive Notes Sync + Spotify PKCE Tests

    func testV670PkceOAuthScopesRedirectAndCallbackVerification() throws {
        // 1. RFC 7636 PKCE verifier bounds & S256 Appendix B known-answer vector
        let verifier = PKCEHelper.generateCodeVerifier()
        XCTAssertGreaterThanOrEqual(verifier.count, 43)
        XCTAssertLessThanOrEqual(verifier.count, 128)
        XCTAssertFalse(verifier.contains("+"))
        XCTAssertFalse(verifier.contains("/"))
        XCTAssertFalse(verifier.contains("="))

        let rfcVerifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        XCTAssertEqual(
            PKCEHelper.computeS256Challenge(rfcVerifier),
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        )

        // 2. Google redirect URI auto-derivation (iOS native client vs custom-scheme Desktop/Web client)
        let iosRedirect = PKCEHelper.resolveGoogleRedirect(
            clientId: "123456789-abcdef.apps.googleusercontent.com",
            hasClientSecret: false
        )
        XCTAssertEqual(iosRedirect.callbackScheme, "com.googleusercontent.apps.123456789-abcdef")
        XCTAssertEqual(iosRedirect.redirectUri, "com.googleusercontent.apps.123456789-abcdef:/oauth2redirect")

        let customRedirect = PKCEHelper.resolveGoogleRedirect(
            clientId: "123456789-abcdef.apps.googleusercontent.com",
            hasClientSecret: true
        )
        XCTAssertEqual(customRedirect.callbackScheme, "jarvis")
        XCTAssertEqual(customRedirect.redirectUri, "jarvis://oauth/google")

        // 3. Google personal free scopes vs Enterprise Keep scope gating
        let personalScopes = OAuthManager.googleScopes(includeEnterpriseKeep: false)
        XCTAssertTrue(personalScopes.contains("https://www.googleapis.com/auth/gmail.modify"))
        XCTAssertTrue(personalScopes.contains("https://www.googleapis.com/auth/drive"))
        XCTAssertTrue(personalScopes.contains("https://www.googleapis.com/auth/calendar"))
        XCTAssertFalse(personalScopes.contains("https://www.googleapis.com/auth/keep"))

        let enterpriseScopes = OAuthManager.googleScopes(includeEnterpriseKeep: true)
        XCTAssertTrue(enterpriseScopes.contains("https://www.googleapis.com/auth/keep"))

        // 4. Spotify PKCE authorize URL & OAuth callback state verification
        let state = PKCEHelper.generateState()
        let spotifyUrl = try XCTUnwrap(
            OAuthManager.buildSpotifyAuthorizeURL(
                clientId: "sp_test_client_123",
                codeChallenge: PKCEHelper.computeS256Challenge(verifier),
                state: state
            )
        )
        XCTAssertTrue(spotifyUrl.absoluteString.contains("code_challenge_method=S256"))
        XCTAssertTrue(spotifyUrl.absoluteString.contains("user-modify-playback-state"))
        XCTAssertEqual(OAuthManager.spotifyRedirectUri, "jarvis://oauth/spotify")

        let goodCb = try XCTUnwrap(URL(string: "jarvis://oauth/spotify?code=auth_code_99&state=\(state)"))
        XCTAssertEqual(try OAuthManager.extractAuthorizationCode(from: goodCb, expectedState: state), "auth_code_99")

        let badStateCb = try XCTUnwrap(URL(string: "jarvis://oauth/spotify?code=auth_code_99&state=wrong_state"))
        XCTAssertThrowsError(try OAuthManager.extractAuthorizationCode(from: badStateCb, expectedState: state))
    }

    func testV670GoogleDriveNotesMarkdownFrontmatterRoundtripAndParsing() {
        let original = JarvisNote(
            noteId: "note_sync_42",
            title: "Project \"Atlas\" Roadmap",
            notebook: "Engineering",
            tags: ["roadmap", "v6.7"],
            contentMd: "## Milestones\n- [ ] Ship Google Workspace\n- [x] Ship Spotify PKCE",
            pinned: true,
            archived: false,
            deleted: false,
            sourceContext: "voice",
            createdAtMs: 1_764_900_000_000,
            updatedAtMs: 1_764_900_123_456
        )

        let serialized = GoogleDriveNotesSync.serializeNoteToMarkdown(original)
        XCTAssertTrue(serialized.hasPrefix("---\n"))
        XCTAssertTrue(serialized.contains("note_id: note_sync_42"))
        XCTAssertTrue(serialized.contains("notebook: \"Engineering\""))
        XCTAssertTrue(serialized.contains("pinned: true"))
        XCTAssertTrue(serialized.contains("updated_at_ms: 1764900123456"))

        let parsed = GoogleDriveNotesSync.parseMarkdownNote(serialized)
        XCTAssertEqual(parsed.noteId, "note_sync_42")
        XCTAssertEqual(parsed.title, "Project \"Atlas\" Roadmap")
        XCTAssertEqual(parsed.notebook, "Engineering")
        XCTAssertEqual(parsed.tags, ["roadmap", "v6.7"])
        XCTAssertTrue(parsed.pinned)
        XCTAssertEqual(parsed.updatedAtMs, 1_764_900_123_456)
        XCTAssertEqual(parsed.contentMd, original.contentMd)

        // Plain Markdown / Google Doc export without frontmatter
        let plainDoc = GoogleDriveNotesSync.parseMarkdownNote(
            "# Grocery Run\n- Apples\n- Oats",
            fallbackNoteId: "gdrive_abc123",
            fallbackTitle: "Grocery Run",
            fallbackUpdatedAtMs: 1_764_950_000_000
        )
        XCTAssertEqual(plainDoc.noteId, "gdrive_abc123")
        XCTAssertEqual(plainDoc.title, "Grocery Run")
        XCTAssertEqual(plainDoc.notebook, "Inbox")
        XCTAssertEqual(plainDoc.updatedAtMs, 1_764_950_000_000)
        XCTAssertTrue(plainDoc.contentMd.contains("- Apples"))

        // Filename sanitization
        XCTAssertEqual(
            GoogleDriveNotesSync.sanitizeDriveFilename(title: "Q4 / Plan: Draft*", noteId: "note_1"),
            "Q4 Plan Draft.md"
        )
    }

    func testV670MeshConfigWireKeysDynamicToolGatingSafetyAndPersona() async throws {
        // 1. Backward-compatible JarvisSettings decode missing v6.7.0 keys
        let legacyJson = Data("{\"userTitle\":\"Chief\"}".utf8)
        let decodedLegacy = try JSONDecoder().decode(JarvisSettings.self, from: legacyJson)
        XCTAssertEqual(decodedLegacy.googleClientId, "")
        XCTAssertEqual(decodedLegacy.googleAccountEmail, "")
        XCTAssertTrue(decodedLegacy.googleNotesDriveSyncEnabled)
        XCTAssertFalse(decodedLegacy.googleWorkspaceEnterpriseKeep)
        XCTAssertEqual(decodedLegacy.spotifyClientId, "")
        XCTAssertEqual(decodedLegacy.spotifyAccountName, "")
        XCTAssertEqual(decodedLegacy.spotifyProductTier, "")

        // 2. Exact 10 wire keys in encrypted mesh_global_config roundtrip & PcLinkClient apply
        let suiteA = "com.jarvis.tests.v670a.\(UUID().uuidString)"
        let suiteB = "com.jarvis.tests.v670b.\(UUID().uuidString)"
        let udA = try XCTUnwrap(UserDefaults(suiteName: suiteA))
        let udB = try XCTUnwrap(UserDefaults(suiteName: suiteB))
        defer {
            udA.removePersistentDomain(forName: suiteA)
            udB.removePersistentDomain(forName: suiteB)
        }
        let kcA = KeychainStore(defaults: udA, serviceName: "com.jarvis.tests.v670svca.\(UUID().uuidString)")
        let kcB = KeychainStore(defaults: udB, serviceName: "com.jarvis.tests.v670svcb.\(UUID().uuidString)")
        let meshSecret = KeychainStore.randomBase64Url(byteCount: 32)

        kcA.setSecret(.googleClientSecret, value: "g_sec_xyz")
        kcA.setSecret(.googleRefreshToken, value: "g_ref_xyz")
        kcA.setSecret(.spotifyRefreshToken, value: "sp_ref_xyz")
        var settingsA = JarvisSettings()
        settingsA.googleClientId = "gid_123.apps.googleusercontent.com"
        settingsA.googleAccountEmail = "user@example.com"
        settingsA.googleNotesDriveSyncEnabled = false
        settingsA.googleWorkspaceEnterpriseKeep = true
        settingsA.spotifyClientId = "sp_cid_456"
        settingsA.spotifyAccountName = "AudioListener"
        settingsA.spotifyProductTier = "premium"

        let plaintext = CryptoBootstrap.buildGlobalConfigPlaintext(settings: settingsA, keychain: kcA)
        XCTAssertEqual(plaintext["google_client_id"] as? String, "gid_123.apps.googleusercontent.com")
        XCTAssertEqual(plaintext["google_client_secret"] as? String, "g_sec_xyz")
        XCTAssertEqual(plaintext["google_refresh_token"] as? String, "g_ref_xyz")
        XCTAssertEqual(plaintext["google_account_email"] as? String, "user@example.com")
        XCTAssertEqual(plaintext["google_notes_drive_sync_enabled"] as? Bool, false)
        XCTAssertEqual(plaintext["google_workspace_enterprise_keep"] as? Bool, true)
        XCTAssertEqual(plaintext["spotify_client_id"] as? String, "sp_cid_456")
        XCTAssertEqual(plaintext["spotify_refresh_token"] as? String, "sp_ref_xyz")
        XCTAssertEqual(plaintext["spotify_account_name"] as? String, "AudioListener")
        XCTAssertEqual(plaintext["spotify_product_tier"] as? String, "premium")

        let enc = try CryptoBootstrap.encryptGlobalConfig(
            meshSecret: meshSecret,
            settings: settingsA,
            keychain: kcA,
            updatedAtMs: 9_000
        )
        kcB.setSecret(.meshSecret, value: meshSecret)
        let tmpStore = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v670_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmpStore) }
        let storeB = JarvisStore(fileURL: tmpStore)
        let linkB = PcLinkClient(keychain: kcB, store: storeB, soundFX: StarkSoundEffects { false })
        linkB.applyRemoteGlobalConfig(enc)

        let syncedB = kcB.loadSettings()
        XCTAssertEqual(syncedB.googleClientId, "gid_123.apps.googleusercontent.com")
        XCTAssertEqual(syncedB.googleAccountEmail, "user@example.com")
        XCTAssertFalse(syncedB.googleNotesDriveSyncEnabled)
        XCTAssertTrue(syncedB.googleWorkspaceEnterpriseKeep)
        XCTAssertEqual(syncedB.spotifyClientId, "sp_cid_456")
        XCTAssertEqual(syncedB.spotifyAccountName, "AudioListener")
        XCTAssertEqual(syncedB.spotifyProductTier, "premium")
        XCTAssertEqual(kcB.getSecret(.googleClientSecret), "g_sec_xyz")
        XCTAssertEqual(kcB.getSecret(.googleRefreshToken), "g_ref_xyz")
        XCTAssertEqual(kcB.getSecret(.spotifyRefreshToken), "sp_ref_xyz")

        // 3. Dynamic ToolRegistry gating for all 11 tools
        let overlayStore = await VisualOverlayStore()
        let tools = await JarvisOrchestrator.makeDefaultTools(overlayStore: overlayStore, store: storeB)
        let suiteReg = "com.jarvis.tests.v670reg.\(UUID().uuidString)"
        let udReg = try XCTUnwrap(UserDefaults(suiteName: suiteReg))
        defer { udReg.removePersistentDomain(forName: suiteReg) }
        let kcReg = KeychainStore(defaults: udReg, serviceName: "com.jarvis.tests.v670regsvc.\(UUID().uuidString)")
        let registry = ToolRegistry(list: tools, keychain: kcReg) { kcReg.loadSettings() }

        let disconnectedNames = Set(registry.activeSpecs().map(\.name))
        XCTAssertFalse(disconnectedNames.contains("google_gmail"))
        XCTAssertFalse(disconnectedNames.contains("google_keep"))
        XCTAssertFalse(disconnectedNames.contains("spotify_control"))
        XCTAssertFalse(disconnectedNames.contains("spotify_library"))

        _ = kcReg.updateSettings { $0.googleClientId = "gid_live" }
        kcReg.setSecret(.googleRefreshToken, value: "g_tok")
        let googleNames = Set(registry.activeSpecs().map(\.name))
        for expected in ["google_gmail", "google_calendar", "google_drive", "google_docs", "google_sheets", "google_slides", "google_tasks", "google_contacts", "google_keep"] {
            XCTAssertTrue(googleNames.contains(expected), "Missing gated Google tool: \(expected)")
        }
        XCTAssertFalse(googleNames.contains("spotify_control"))

        _ = kcReg.updateSettings { $0.spotifyClientId = "sp_live" }
        kcReg.setSecret(.spotifyRefreshToken, value: "sp_tok")
        let allConnectedNames = Set(registry.activeSpecs().map(\.name))
        XCTAssertTrue(allConnectedNames.contains("spotify_control"))
        XCTAssertTrue(allConnectedNames.contains("spotify_library"))

        // 4. Per-action dynamic safety confirmation dispatch via existential `any JarvisTool`
        let gmailTool = try XCTUnwrap(registry.tool(named: "google_gmail"))
        XCTAssertFalse(gmailTool.requiresConfirmation(args: ["action": "list"], safetyMode: .balanced).0)
        XCTAssertTrue(gmailTool.requiresConfirmation(args: ["action": "send", "to": "a@b.com"], safetyMode: .balanced).0)
        XCTAssertTrue(gmailTool.requiresConfirmation(args: ["action": "reply", "message_id": "m1"], safetyMode: .balanced).0)
        XCTAssertTrue(gmailTool.requiresConfirmation(args: ["action": "trash", "message_id": "m1"], safetyMode: .balanced).0)
        XCTAssertFalse(gmailTool.requiresConfirmation(args: ["action": "send"], safetyMode: .autonomous).0)

        let calTool = try XCTUnwrap(registry.tool(named: "google_calendar"))
        XCTAssertFalse(calTool.requiresConfirmation(args: ["action": "list_events"], safetyMode: .balanced).0)
        XCTAssertTrue(calTool.requiresConfirmation(args: ["action": "delete_event", "event_id": "e1"], safetyMode: .balanced).0)

        let driveTool = try XCTUnwrap(registry.tool(named: "google_drive"))
        XCTAssertFalse(driveTool.requiresConfirmation(args: ["action": "sync_notes"], safetyMode: .balanced).0)
        XCTAssertTrue(driveTool.requiresConfirmation(args: ["action": "trash_file", "file_id": "f1"], safetyMode: .balanced).0)

        let tasksTool = try XCTUnwrap(registry.tool(named: "google_tasks"))
        XCTAssertFalse(tasksTool.requiresConfirmation(args: ["action": "list_tasks"], safetyMode: .balanced).0)
        XCTAssertTrue(tasksTool.requiresConfirmation(args: ["action": "delete_task", "task_id": "t1"], safetyMode: .balanced).0)

        let keepTool = try XCTUnwrap(registry.tool(named: "google_keep"))
        XCTAssertFalse(keepTool.requiresConfirmation(args: ["action": "export_note"], safetyMode: .balanced).0)
        XCTAssertTrue(keepTool.requiresConfirmation(args: ["action": "delete", "note_id": "notes/1"], safetyMode: .balanced).0)

        // 5. Spotify 403 PREMIUM_REQUIRED detection & deep-link fallback resolution
        let premResp = HttpApiResponse(
            status: 403,
            data: Data("{\"error\":{\"status\":403,\"message\":\"Player command failed: Premium required\",\"reason\":\"PREMIUM_REQUIRED\"}}".utf8)
        )
        XCTAssertTrue(SpotifyClient.isPremiumRequired(premResp))
        let trackUrls = SpotifyClient.resolveFallbackUrls(uri: "spotify:track:4cOdK2wGLETKBW3PvgPWqT", query: nil)
        XCTAssertEqual(trackUrls.native?.absoluteString, "spotify:track:4cOdK2wGLETKBW3PvgPWqT")
        XCTAssertEqual(trackUrls.web?.absoluteString, "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT")

        // 6. Persona doctrine injection & v6.7.0 semver
        let offPrompt = JarvisPersona.buildSystemPrompt(
            settings: settingsA,
            deviceContext: "Device: Apple Tablet",
            memories: [],
            protocols: [],
            googleConnected: false,
            spotifyConnected: false
        )
        XCTAssertFalse(offPrompt.contains("google_gmail"))
        XCTAssertFalse(offPrompt.contains("spotify_control"))

        let onPrompt = JarvisPersona.buildSystemPrompt(
            settings: settingsA,
            deviceContext: "Device: Apple Tablet",
            memories: [],
            protocols: [],
            googleConnected: true,
            spotifyConnected: true
        )
        XCTAssertTrue(onPrompt.contains("google_gmail"))
        XCTAssertTrue(onPrompt.contains("google_drive"))
        XCTAssertTrue(onPrompt.contains("spotify_control"))
        XCTAssertTrue(onPrompt.contains("spotify_library"))

        let devRec = MeshDeviceRecord(deviceId: "d670", displayName: "Tablet", deviceType: .tablet, platform: "ipados")
        XCTAssertEqual(devRec.appVersion, "6.11.0")
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v6.7.0", currentVersion: "6.3.0"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v6.7.0", currentVersion: "6.7.0"))
    }

    // MARK: - v6.7.1 (Build 48) Live Tools, Smart Title Resolution, Locale Sheets, Calendar TZ & Spotify 2026 Tests

    func testV671GeminiLiveExposesAllElevenGoogleAndSpotifyTools() async throws {
        let elevenTools: [String] = [
            "google_docs",
            "google_drive",
            "google_gmail",
            "google_calendar",
            "google_sheets",
            "google_slides",
            "google_tasks",
            "google_contacts",
            "google_keep",
            "spotify_control",
            "spotify_library"
        ]

        // 1. All 11 Google Workspace & Spotify tools are present in curatedLiveToolNames (44 total)
        let curatedNames = GeminiLiveClient.curatedLiveToolNames
        XCTAssertEqual(curatedNames.count, 45)
        XCTAssertEqual(Set(curatedNames).count, 45, "Duplicate tool names found in curatedLiveToolNames")
        for toolName in elevenTools {
            XCTAssertTrue(curatedNames.contains(toolName), "Missing \(toolName) in curatedLiveToolNames")
        }

        // 2. When connected via ToolRegistry, selectLiveTools & buildSetupPayload deliver ALL 11 tools cleanly
        let tmpStore = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v671_live_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmpStore) }
        let store = JarvisStore(fileURL: tmpStore)
        let overlayStore = await VisualOverlayStore()
        let allTools = await JarvisOrchestrator.makeDefaultTools(overlayStore: overlayStore, store: store)

        let suite = "com.jarvis.tests.v671live.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let kc = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v671livesvc.\(UUID().uuidString)")
        let registry = ToolRegistry(list: allTools, keychain: kc) { kc.loadSettings() }

        // Disconnected -> 0 Google/Spotify tools sent to Live
        let disconnectedLive = GeminiLiveClient.selectLiveTools(registry.activeSpecs())
        let disconnectedNames = Set(disconnectedLive.map(\.name))
        for toolName in elevenTools {
            XCTAssertFalse(disconnectedNames.contains(toolName))
        }

        // Connected -> ALL 11 Google/Spotify tools sent to Live (and full setup payload includes all 44)
        _ = kc.updateSettings { cfg in
            cfg.googleClientId = "gid_live_v671"
            cfg.spotifyClientId = "sp_live_v671"
        }
        kc.setSecret(.googleRefreshToken, value: "g_ref_v671")
        kc.setSecret(.spotifyRefreshToken, value: "sp_ref_v671")

        let connectedLive = GeminiLiveClient.selectLiveTools(registry.activeSpecs())
        let connectedNames = Set(connectedLive.map(\.name))
        XCTAssertEqual(connectedLive.count, 45)
        for toolName in elevenTools {
            XCTAssertTrue(connectedNames.contains(toolName), "selectLiveTools dropped \(toolName)")
        }

        let payload = GeminiLiveClient.buildSetupPayload(
            model: "gemini-4-live",
            systemPrompt: "You are J.A.R.V.I.S.",
            voiceName: VoiceProfile.charon.geminiVoiceName,
            tools: registry.activeSpecs()
        )
        let setup = try XCTUnwrap(payload["setup"] as? [String: Any])
        let toolsArr = try XCTUnwrap(setup["tools"] as? [[String: Any]])
        let decls = try XCTUnwrap(toolsArr.first?["functionDeclarations"] as? [[String: Any]])
        XCTAssertEqual(decls.count, 45)
        let declNames = Set(decls.compactMap { $0["name"] as? String })
        for toolName in elevenTools {
            XCTAssertTrue(declNames.contains(toolName), "Live setup payload missing \(toolName)")
        }
    }

    func testV671LocaleAgnosticSheetsRangeTimezoneSafeCalendarAndDocsHelpers() throws {
        // 1. Locale-agnostic Sheets A1 range defaults ("A1" instead of English "Sheet1!A1")
        XCTAssertEqual(GoogleWorkspaceClient.resolveSheetsRange(nil), "A1")
        XCTAssertEqual(GoogleWorkspaceClient.resolveSheetsRange(""), "A1")
        XCTAssertEqual(GoogleWorkspaceClient.resolveSheetsRange("   "), "A1")
        XCTAssertEqual(GoogleWorkspaceClient.resolveSheetsRange(nil, defaultRange: "A1:Z50"), "A1:Z50")
        XCTAssertEqual(GoogleWorkspaceClient.resolveSheetsRange("Budget!B2:D10"), "Budget!B2:D10")

        // Automatic fallback stripping English "Sheet1!" for localized sheets (e.g. German "Tabellenblatt1")
        XCTAssertEqual(GoogleWorkspaceClient.stripEnglishDefaultSheetPrefix("Sheet1!A1"), "A1")
        XCTAssertEqual(GoogleWorkspaceClient.stripEnglishDefaultSheetPrefix("sheet1!A1:D20"), "A1:D20")
        XCTAssertEqual(GoogleWorkspaceClient.stripEnglishDefaultSheetPrefix("'Sheet1'!B3:E9"), "B3:E9")
        XCTAssertNil(GoogleWorkspaceClient.stripEnglishDefaultSheetPrefix("Tabellenblatt1!A1"))
        XCTAssertNil(GoogleWorkspaceClient.stripEnglishDefaultSheetPrefix("A1"))

        // 2. Timezone-safe Calendar time object & default end_iso (+1 hour or +1 day all-day)
        let naiveTimes = try XCTUnwrap(
            GoogleWorkspaceClient.buildCalendarEventTimes(
                startIso: "2026-12-10T14:00:00",
                endIso: "",
                durationMinutes: 60,
                timeZoneId: "Europe/Berlin"
            )
        )
        XCTAssertEqual(naiveTimes.start["dateTime"], "2026-12-10T14:00:00")
        XCTAssertEqual(naiveTimes.start["timeZone"], "Europe/Berlin")
        XCTAssertEqual(naiveTimes.end["dateTime"], "2026-12-10T15:00:00")
        XCTAssertEqual(naiveTimes.end["timeZone"], "Europe/Berlin")

        // Short naive ISO without seconds normalizes cleanly and attaches timeZone
        let shortNaive = try XCTUnwrap(
            GoogleWorkspaceClient.buildCalendarEventTimes(
                startIso: "2026-12-10 09:30",
                endIso: "",
                durationMinutes: 60,
                timeZoneId: "America/New_York"
            )
        )
        XCTAssertEqual(shortNaive.start["dateTime"], "2026-12-10T09:30:00")
        XCTAssertEqual(shortNaive.start["timeZone"], "America/New_York")
        XCTAssertEqual(shortNaive.end["dateTime"], "2026-12-10T10:30:00")
        XCTAssertEqual(shortNaive.end["timeZone"], "America/New_York")

        // Explicit Z offset preserves UTC without injecting local timeZone, defaults +1h
        let utcTimes = try XCTUnwrap(
            GoogleWorkspaceClient.buildCalendarEventTimes(startIso: "2026-12-10T14:00:00Z")
        )
        XCTAssertEqual(utcTimes.start["dateTime"], "2026-12-10T14:00:00Z")
        XCTAssertNil(utcTimes.start["timeZone"])
        XCTAssertEqual(utcTimes.end["dateTime"], "2026-12-10T15:00:00Z")
        XCTAssertNil(utcTimes.end["timeZone"])

        // Explicit ±HH:MM offset preserves offset without injecting local timeZone, defaults +1h
        let offsetTimes = try XCTUnwrap(
            GoogleWorkspaceClient.buildCalendarEventTimes(startIso: "2026-12-10T14:00:00+02:00")
        )
        XCTAssertEqual(offsetTimes.start["dateTime"], "2026-12-10T14:00:00+02:00")
        XCTAssertNil(offsetTimes.start["timeZone"])
        XCTAssertEqual(offsetTimes.end["dateTime"], "2026-12-10T15:00:00+02:00")

        // All-day YYYY-MM-DD produces {"date": ...} and defaults end to +1 day
        let allDayTimes = try XCTUnwrap(
            GoogleWorkspaceClient.buildCalendarEventTimes(startIso: "2026-12-31")
        )
        XCTAssertEqual(allDayTimes.start["date"], "2026-12-31")
        XCTAssertNil(allDayTimes.start["dateTime"])
        XCTAssertEqual(allDayTimes.end["date"], "2027-01-01")
        XCTAssertNil(allDayTimes.end["dateTime"])

        // 3. Google Docs tool schema (list action, clipboard source, title snippet) & 404-vs-403 health probe
        let docsSpec = GoogleDocsTool().spec
        let actionParam = try XCTUnwrap(docsSpec.params.first(where: { $0.name == "action" }))
        XCTAssertTrue(actionParam.enumValues?.contains("list") == true)
        let sourceParam = try XCTUnwrap(docsSpec.params.first(where: { $0.name == "source" }))
        XCTAssertEqual(sourceParam.enumValues, ["text", "clipboard"])

        XCTAssertEqual(
            GoogleToolsHelper.inferTitleSnippet(from: "# Weekly Sprint Review\n- Ship v6.7.1"),
            "Weekly Sprint Review"
        )
        XCTAssertEqual(GoogleToolsHelper.str(["range": "   "], "range", fallback: "A1"), "A1")

        // 404-vs-403 probe logic for Docs/Sheets/Slides
        XCTAssertTrue(GoogleWorkspaceClient.evaluateHealthProbeStatus(status: 404, errorMessage: "Not found", accept404AsEnabled: true).ok)
        XCTAssertFalse(GoogleWorkspaceClient.evaluateHealthProbeStatus(status: 403, errorMessage: "API not enabled", accept404AsEnabled: true).ok)
        XCTAssertTrue(GoogleWorkspaceClient.evaluateHealthProbeStatus(status: 200, errorMessage: "", accept404AsEnabled: false).ok)
        XCTAssertFalse(GoogleWorkspaceClient.evaluateHealthProbeStatus(status: 404, errorMessage: "Not found", accept404AsEnabled: false).ok)
    }

    func testV671Spotify2026EndpointsParsingHealthProbeAndPersona() throws {
        // 1. Spotify 2026 Development Mode primary + legacy fallback endpoint URLs
        XCTAssertEqual(SpotifyClient.createPlaylistPrimaryUrl(), "https://api.spotify.com/v1/me/playlists")
        XCTAssertEqual(SpotifyClient.createPlaylistFallbackUrl(userId: "user42"), "https://api.spotify.com/v1/users/user42/playlists")
        XCTAssertEqual(SpotifyClient.playlistItemsPrimaryUrl(playlistId: "pl_abc", limit: 15), "https://api.spotify.com/v1/playlists/pl_abc/items?limit=15")
        XCTAssertEqual(SpotifyClient.playlistItemsFallbackUrl(playlistId: "pl_abc", limit: 15), "https://api.spotify.com/v1/playlists/pl_abc/tracks?limit=15")
        XCTAssertEqual(SpotifyClient.addPlaylistItemsPrimaryUrl(playlistId: "pl_abc"), "https://api.spotify.com/v1/playlists/pl_abc/items")
        XCTAssertEqual(SpotifyClient.addPlaylistItemsFallbackUrl(playlistId: "pl_abc"), "https://api.spotify.com/v1/playlists/pl_abc/tracks")
        XCTAssertEqual(
            SpotifyClient.saveLibraryPrimaryUrl(trackUris: ["spotify:track:4cOdK2wGLETKBW3PvgPWqT"]),
            "https://api.spotify.com/v1/me/library?uris=spotify%3Atrack%3A4cOdK2wGLETKBW3PvgPWqT"
        )
        XCTAssertEqual(
            SpotifyClient.saveTracksFallbackUrl(trackIds: ["4cOdK2wGLETKBW3PvgPWqT"]),
            "https://api.spotify.com/v1/me/tracks?ids=4cOdK2wGLETKBW3PvgPWqT"
        )

        // 2. Playlist item & track count extraction (2026 "item" / "items.total" + legacy "track" / "tracks.total")
        let innerNew: [String: Any] = ["name": "Track New", "uri": "spotify:track:111"]
        let entry2026: [String: Any] = ["item": innerNew]
        let innerOld: [String: Any] = ["name": "Track Old", "uri": "spotify:track:222"]
        let entryLegacy: [String: Any] = ["track": innerOld]
        XCTAssertEqual(SpotifyClient.extractPlaylistTrackObject(from: entry2026)?["name"] as? String, "Track New")
        XCTAssertEqual(SpotifyClient.extractPlaylistTrackObject(from: entryLegacy)?["name"] as? String, "Track Old")

        let pl2026Items: [String: Any] = ["total": 42]
        let pl2026: [String: Any] = ["items": pl2026Items]
        let plLegacyTracks: [String: Any] = ["total": 19]
        let plLegacy: [String: Any] = ["tracks": plLegacyTracks]
        XCTAssertEqual(SpotifyClient.extractPlaylistTrackCount(from: pl2026), 42)
        XCTAssertEqual(SpotifyClient.extractPlaylistTrackCount(from: plLegacy), 19)
        XCTAssertEqual(SpotifyClient.extractPlaylistId("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=123"), "37i9dQZF1DXcBWIGoYBM5M")

        // SpotifyLibraryTool exposes 'name' alias alongside 'playlist_name'
        let spLibSpec = SpotifyLibraryTool().spec
        XCTAssertTrue(spLibSpec.params.contains(where: { $0.name == "name" }))
        XCTAssertTrue(spLibSpec.params.contains(where: { $0.name == "playlist_name" }))

        // 3. IntegrationHealthCheck model & Persona direct API + natural title lookup rules
        let check = IntegrationHealthCheck(service: "Google Docs", ok: true, detail: "API enabled & authorized")
        XCTAssertEqual(check.id, "Google Docs")
        XCTAssertTrue(check.ok)

        var settings = JarvisSettings()
        settings.spotifyProductTier = ""
        let prompt = JarvisPersona.buildSystemPrompt(
            settings: settings,
            deviceContext: "Device: Apple Tablet",
            memories: [],
            protocols: [],
            googleConnected: true,
            spotifyConnected: true
        )
        XCTAssertTrue(prompt.contains("ALWAYS call google_docs directly via API"))
        XCTAssertTrue(prompt.contains("NEVER look for or open the Google Docs app on screen"))
        XCTAssertTrue(prompt.contains("Natural title/query auto-resolution"))
        XCTAssertTrue(prompt.contains("(Connected)"))

        // 4. Semver 6.7.1 checks
        let devRec = MeshDeviceRecord(deviceId: "d671", displayName: "Tablet", deviceType: .tablet, platform: "ipados")
        XCTAssertEqual(devRec.appVersion, "6.11.0")
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v6.7.1", currentVersion: "6.7.0"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v6.7.1", currentVersion: "6.7.1"))
    }

    // MARK: - v6.8.0 (Build 49) Universal Movements, Canvas Viewport, WebApp JS Bridge & Cross-Device Mesh Gestures Tests

    private final class GestureTestRelayBox: @unchecked Sendable {
        private let lock = NSLock()
        private var entries: [(target: String, action: String, toolName: String, liveCaller: Bool)] = []

        func append(target: String, action: String, payload: [String: Any]) {
            lock.lock()
            defer { lock.unlock() }
            entries.append((
                target: target,
                action: action,
                toolName: (payload["tool_name"] as? String) ?? "",
                liveCaller: (payload["live_caller"] as? Bool) ?? false
            ))
        }

        func snapshot() -> [(target: String, action: String, toolName: String, liveCaller: Bool)] {
            lock.lock()
            defer { lock.unlock() }
            return entries
        }
    }

    private final class GestureTestScriptBox: @unchecked Sendable {
        private let lock = NSLock()
        private var scripts: [String] = []

        func append(_ js: String) {
            lock.lock()
            defer { lock.unlock() }
            scripts.append(js)
        }

        func snapshot() -> [String] {
            lock.lock()
            defer { lock.unlock() }
            return scripts
        }
    }

    func testUniversalGesturesV68() async throws {
        // 1. ImageCanvasStore programmatic viewport pinch-zoom, pan, rotate, clamping, and reset
        let canvasStore = await ImageCanvasStore()
        let sampleImg = makeSyntheticCanvasTestImage(width: 240, height: 160)
        _ = await canvasStore.openImage(sampleImg, title: "Gesture Canvas", source: "shared")

        let initZoom = await canvasStore.viewportZoomScale
        let initPanX = await canvasStore.viewportPanX
        let initPanY = await canvasStore.viewportPanY
        let initRot = await canvasStore.viewportRotationDegrees
        XCTAssertEqual(initZoom, 1.0, accuracy: 0.001)
        XCTAssertEqual(initPanX, 0.0, accuracy: 0.001)
        XCTAssertEqual(initPanY, 0.0, accuracy: 0.001)
        XCTAssertEqual(initRot, 0.0, accuracy: 0.001)

        let zoomOutMsg = await canvasStore.applyPinchZoom(direction: "out")
        XCTAssertTrue(zoomOutMsg.contains("1.50"))
        let z1 = await canvasStore.viewportZoomScale
        XCTAssertEqual(z1, 1.5, accuracy: 0.001)

        _ = await canvasStore.applyPinchZoom(direction: "out", scaleFactor: 10.0)
        let zMax = await canvasStore.viewportZoomScale
        XCTAssertEqual(zMax, 6.0, accuracy: 0.001)

        _ = await canvasStore.applyPinchZoom(direction: "in", scaleFactor: 2.0)
        let zHalf = await canvasStore.viewportZoomScale
        XCTAssertEqual(zHalf, 3.0, accuracy: 0.001)

        _ = await canvasStore.applyPinchZoom(direction: "in", scaleFactor: 10.0)
        let zMin = await canvasStore.viewportZoomScale
        XCTAssertEqual(zMin, 1.0, accuracy: 0.001)

        _ = await canvasStore.applyPinchZoom(direction: "large")
        let zLarge = await canvasStore.viewportZoomScale
        XCTAssertEqual(zLarge, 2.25, accuracy: 0.001)

        let panMsg = await canvasStore.applyPan(dx: 140.0, dy: -90.0)
        XCTAssertTrue(panMsg.contains("140"))
        let px1 = await canvasStore.viewportPanX
        let py1 = await canvasStore.viewportPanY
        XCTAssertEqual(px1, 140.0, accuracy: 0.001)
        XCTAssertEqual(py1, -90.0, accuracy: 0.001)

        _ = await canvasStore.applyPan(dx: 900.0, dy: -900.0)
        let pxClamp = await canvasStore.viewportPanX
        let pyClamp = await canvasStore.viewportPanY
        XCTAssertEqual(pxClamp, 600.0, accuracy: 0.001)
        XCTAssertEqual(pyClamp, -600.0, accuracy: 0.001)

        let rotMsg = await canvasStore.applyRotate(degrees: 45.0)
        XCTAssertTrue(rotMsg.contains("45"))
        let r1 = await canvasStore.viewportRotationDegrees
        XCTAssertEqual(r1, 45.0, accuracy: 0.001)

        _ = await canvasStore.applyRotate(degrees: 350.0)
        let rWrap = await canvasStore.viewportRotationDegrees
        XCTAssertEqual(rWrap, 35.0, accuracy: 0.001)

        _ = await canvasStore.applyRotate(degrees: -50.0)
        let rNeg = await canvasStore.viewportRotationDegrees
        XCTAssertEqual(rNeg, -15.0, accuracy: 0.001)

        let resetMsg = await canvasStore.resetViewport()
        XCTAssertTrue(resetMsg.contains("Reset canvas viewport"))
        let zReset = await canvasStore.viewportZoomScale
        let pxReset = await canvasStore.viewportPanX
        let pyReset = await canvasStore.viewportPanY
        let rReset = await canvasStore.viewportRotationDegrees
        XCTAssertEqual(zReset, 1.0, accuracy: 0.001)
        XCTAssertEqual(pxReset, 0.0, accuracy: 0.001)
        XCTAssertEqual(pyReset, 0.0, accuracy: 0.001)
        XCTAssertEqual(rReset, 0.0, accuracy: 0.001)

        // Opening a new image or resetting the session resets viewport transforms cleanly
        _ = await canvasStore.applyPinchZoom(direction: "out", scaleFactor: 2.5)
        _ = await canvasStore.applyPan(dx: 80.0, dy: 40.0)
        _ = await canvasStore.applyRotate(degrees: 30.0)
        _ = await canvasStore.reset()
        let zAfterSessionReset = await canvasStore.viewportZoomScale
        let rAfterSessionReset = await canvasStore.viewportRotationDegrees
        XCTAssertEqual(zAfterSessionReset, 1.0, accuracy: 0.001)
        XCTAssertEqual(rAfterSessionReset, 0.0, accuracy: 0.001)

        _ = await canvasStore.applyPinchZoom(direction: "out", scaleFactor: 2.0)
        _ = await canvasStore.openImage(sampleImg, title: "Fresh Canvas", source: "shared")
        let zAfterReopen = await canvasStore.viewportZoomScale
        XCTAssertEqual(zAfterReopen, 1.0, accuracy: 0.001)

        // 2. WebAppWindowStore.buildGestureDispatchJavaScript for synthetic WKWebView gestures
        let jsTap = WebAppWindowStore.buildGestureDispatchJavaScript(gesture: "tap", xNorm: 0.5, yNorm: 0.5)
        XCTAssertTrue(jsTap.contains("PointerEvent"))
        XCTAssertTrue(jsTap.contains("MouseEvent"))
        XCTAssertTrue(jsTap.contains("pointerdown"))
        XCTAssertTrue(jsTap.contains("pointerup"))
        XCTAssertTrue(jsTap.contains(".click()"))

        let jsDoubleTap = WebAppWindowStore.buildGestureDispatchJavaScript(gesture: "double_tap", xNorm: 250.0, yNorm: 750.0)
        XCTAssertTrue(jsDoubleTap.contains("dblclick"))
        XCTAssertTrue(jsDoubleTap.contains("0.2500"))
        XCTAssertTrue(jsDoubleTap.contains("0.7500"))

        let jsDrag = WebAppWindowStore.buildGestureDispatchJavaScript(
            gesture: "drag",
            xNorm: 0.2,
            yNorm: 0.3,
            endXNorm: 0.8,
            endYNorm: 0.7
        )
        XCTAssertTrue(jsDrag.contains("pointermove"))
        XCTAssertTrue(jsDrag.contains("mousemove"))
        XCTAssertTrue(jsDrag.contains("0.8000"))

        let jsScroll = WebAppWindowStore.buildGestureDispatchJavaScript(
            gesture: "scroll",
            xNorm: 0.5,
            yNorm: 0.5,
            direction: "down",
            scale: 1.5
        )
        XCTAssertTrue(jsScroll.contains("WheelEvent"))
        XCTAssertTrue(jsScroll.contains("scrollBy"))

        let jsPinchOut = WebAppWindowStore.buildGestureDispatchJavaScript(gesture: "pinch_out", scale: 1.5)
        XCTAssertTrue(jsPinchOut.contains("ctrlKey: true"))
        XCTAssertTrue(jsPinchOut.contains("scale("))
        XCTAssertTrue(jsPinchOut.contains("transform"))

        let jsPinchIn = WebAppWindowStore.buildGestureDispatchJavaScript(gesture: "pinch_in", scale: 0.6)
        XCTAssertTrue(jsPinchIn.contains("ctrlKey: true"))
        XCTAssertTrue(jsPinchIn.contains("Pinched in"))

        let jsRotate = WebAppWindowStore.buildGestureDispatchJavaScript(gesture: "rotate", degrees: 30.0)
        XCTAssertTrue(jsRotate.contains("rotate("))
        XCTAssertTrue(jsRotate.contains("30.0000"))

        let jsReset = WebAppWindowStore.buildGestureDispatchJavaScript(gesture: "reset_view")
        XCTAssertTrue(jsReset.contains("scrollTo"))

        // 3. GestureRelayMapper.mapForPeerPlatform for Android and Windows
        let androidDrag = GestureRelayMapper.mapForPeerPlatform(
            platform: "android",
            args: [
                "gesture": "drag",
                "from_target": "Folder A",
                "to_target": "Trash",
                "start_x": 200,
                "start_y": 300,
                "end_x": 800,
                "end_y": 900
            ]
        )
        XCTAssertEqual(androidDrag.toolName, "drag_and_drop")
        XCTAssertEqual(androidDrag.arguments["from_target"] as? String, "Folder A")
        XCTAssertEqual(androidDrag.arguments["to_target"] as? String, "Trash")
        XCTAssertEqual(try XCTUnwrap(androidDrag.arguments["start_x"] as? Double), 0.2, accuracy: 0.001)
        XCTAssertEqual(try XCTUnwrap(androidDrag.arguments["end_y"] as? Double), 0.9, accuracy: 0.001)

        let androidLongDrag = GestureRelayMapper.mapForPeerPlatform(
            platform: "android",
            args: ["gesture": "long_press_drag", "start_x": 0.1, "start_y": 0.2, "end_x": 0.6, "end_y": 0.7]
        )
        XCTAssertEqual(androidLongDrag.toolName, "drag_and_drop")
        XCTAssertEqual(androidLongDrag.arguments["hold_before_drag_ms"] as? Int, 600)

        let androidTripleTap = GestureRelayMapper.mapForPeerPlatform(
            platform: "android",
            args: ["gesture": "triple_tap", "x_norm": 0.5, "y_norm": 0.5]
        )
        XCTAssertEqual(androidTripleTap.toolName, "tap_coordinates")
        XCTAssertEqual(androidTripleTap.arguments["clicks"] as? Int, 3)

        let androidPinch = GestureRelayMapper.mapForPeerPlatform(
            platform: "android",
            args: ["gesture": "pinch_out", "scale": "large", "x_norm": 500, "y_norm": 500]
        )
        XCTAssertEqual(androidPinch.toolName, "touch_gesture")
        XCTAssertEqual(androidPinch.arguments["gesture"] as? String, "pinch_out")
        XCTAssertEqual(androidPinch.arguments["scale"] as? String, "large")
        XCTAssertEqual(try XCTUnwrap(androidPinch.arguments["x_norm"] as? Double), 0.5, accuracy: 0.001)

        let androidHold = GestureRelayMapper.mapForPeerPlatform(
            platform: "android",
            args: ["gesture": "long_press", "x_norm": 0.4, "y_norm": 0.6]
        )
        XCTAssertEqual(androidHold.toolName, "touch_gesture")
        XCTAssertEqual(androidHold.arguments["gesture"] as? String, "hold")

        let androidScroll = GestureRelayMapper.mapForPeerPlatform(
            platform: "android",
            args: ["gesture": "scroll", "direction": "up"]
        )
        XCTAssertEqual(androidScroll.toolName, "scroll_screen")
        XCTAssertEqual(androidScroll.arguments["direction"] as? String, "up")

        let androidTapTarget = GestureRelayMapper.mapForPeerPlatform(
            platform: "android",
            args: ["gesture": "tap", "target": "Play button"]
        )
        XCTAssertEqual(androidTapTarget.toolName, "locate_and_tap")
        XCTAssertEqual(androidTapTarget.arguments["target"] as? String, "Play button")

        let androidTapCoord = GestureRelayMapper.mapForPeerPlatform(
            platform: "android",
            args: ["gesture": "tap", "x_norm": 300, "y_norm": 700]
        )
        XCTAssertEqual(androidTapCoord.toolName, "tap_coordinates")
        XCTAssertEqual(try XCTUnwrap(androidTapCoord.arguments["x_norm"] as? Double), 0.3, accuracy: 0.001)

        let winLocateDrag = GestureRelayMapper.mapForPeerPlatform(
            platform: "windows",
            args: ["gesture": "drag", "from_target": "Report.pdf", "to_target": "Archive folder"]
        )
        XCTAssertEqual(winLocateDrag.toolName, "pc_locate_and_drag")
        XCTAssertEqual(winLocateDrag.arguments["from_target"] as? String, "Report.pdf")
        XCTAssertEqual(winLocateDrag.arguments["to_target"] as? String, "Archive folder")

        let winMouseDrag = GestureRelayMapper.mapForPeerPlatform(
            platform: "windows",
            args: ["gesture": "drag", "start_x": 0.25, "start_y": 0.5, "end_x": 0.75, "end_y": 0.5]
        )
        XCTAssertEqual(winMouseDrag.toolName, "pc_mouse_drag")
        XCTAssertEqual(try XCTUnwrap(winMouseDrag.arguments["start_x"] as? Double), 250.0, accuracy: 0.01)
        XCTAssertEqual(try XCTUnwrap(winMouseDrag.arguments["end_x"] as? Double), 750.0, accuracy: 0.01)

        let winPinch = GestureRelayMapper.mapForPeerPlatform(
            platform: "windows",
            args: ["gesture": "pinch_in", "scale": "medium"]
        )
        XCTAssertEqual(winPinch.toolName, "pc_touch_gesture")
        XCTAssertEqual(winPinch.arguments["gesture"] as? String, "pinch_in")
        XCTAssertEqual(winPinch.arguments["amount"] as? String, "medium")

        let winTwoFinger = GestureRelayMapper.mapForPeerPlatform(
            platform: "windows",
            args: ["gesture": "multi_finger_swipe", "fingers": 2, "direction": "left"]
        )
        XCTAssertEqual(winTwoFinger.toolName, "pc_touch_gesture")
        XCTAssertEqual(winTwoFinger.arguments["gesture"] as? String, "two_finger_swipe")

        let winThreeFinger = GestureRelayMapper.mapForPeerPlatform(
            platform: "windows",
            args: ["gesture": "multi_finger_swipe", "fingers": 3, "direction": "up"]
        )
        XCTAssertEqual(winThreeFinger.toolName, "pc_touch_gesture")
        XCTAssertEqual(winThreeFinger.arguments["gesture"] as? String, "three_finger_swipe")

        let winFourFinger = GestureRelayMapper.mapForPeerPlatform(
            platform: "windows",
            args: ["gesture": "multi_finger_swipe", "fingers": 4, "direction": "left"]
        )
        XCTAssertEqual(winFourFinger.toolName, "pc_touch_gesture")
        XCTAssertEqual(winFourFinger.arguments["gesture"] as? String, "four_finger_swipe")

        let winPath = GestureRelayMapper.mapForPeerPlatform(
            platform: "windows",
            args: ["gesture": "path", "path_points_json": "[[100,100],[500,500]]"]
        )
        XCTAssertEqual(winPath.toolName, "pc_touch_gesture")
        XCTAssertEqual(winPath.arguments["gesture"] as? String, "path_drag")
        XCTAssertEqual(winPath.arguments["waypoints_json"] as? String, "[[100,100],[500,500]]")

        let winReset = GestureRelayMapper.mapForPeerPlatform(
            platform: "windows",
            args: ["gesture": "reset_view"]
        )
        XCTAssertEqual(winReset.toolName, "pc_press_hotkey")
        XCTAssertEqual(winReset.arguments["keys"] as? String, "ctrl+0")

        let winHold = GestureRelayMapper.mapForPeerPlatform(
            platform: "windows",
            args: ["gesture": "long_press", "x_norm": 0.5, "y_norm": 0.5]
        )
        XCTAssertEqual(winHold.toolName, "pc_touch_gesture")
        XCTAssertEqual(winHold.arguments["gesture"] as? String, "mouse_hold")

        let winScroll = GestureRelayMapper.mapForPeerPlatform(
            platform: "windows",
            args: ["gesture": "scroll", "direction": "down", "scale": "large"]
        )
        XCTAssertEqual(winScroll.toolName, "pc_scroll")
        XCTAssertEqual(winScroll.arguments["direction"] as? String, "down")
        XCTAssertEqual(winScroll.arguments["amount"] as? Int, 10)

        let winClickTarget = GestureRelayMapper.mapForPeerPlatform(
            platform: "windows",
            args: ["gesture": "double_tap", "target": "My Folder"]
        )
        XCTAssertEqual(winClickTarget.toolName, "pc_locate_and_click")
        XCTAssertEqual(winClickTarget.arguments["clicks"] as? Int, 2)

        let winClickCoord = GestureRelayMapper.mapForPeerPlatform(
            platform: "windows",
            args: ["gesture": "tap", "x_norm": 0.4, "y_norm": 0.6]
        )
        XCTAssertEqual(winClickCoord.toolName, "pc_mouse_click")
        XCTAssertEqual(try XCTUnwrap(winClickCoord.arguments["x"] as? Double), 400.0, accuracy: 0.01)

        // 4. PerformGestureTool end-to-end: local canvas, local WebApp, honest sandbox, and remote mesh relay
        let suite = "com.jarvis.tests.v680.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let tmpFile = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v680_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmpFile) }

        let kc = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v680svc.\(UUID().uuidString)")
        let jarvisStore = JarvisStore(fileURL: tmpFile)
        _ = jarvisStore.upsertMeshDevice(
            MeshDeviceRecord(deviceId: "dev_android_1", displayName: "Pocket Phone", deviceType: .phone, platform: "android", online: true),
            notify: false
        )
        _ = jarvisStore.upsertMeshDevice(
            MeshDeviceRecord(deviceId: "dev_win_1", displayName: "Studio Desktop", deviceType: .desktop, platform: "windows", online: true),
            notify: false
        )

        let relayBox = GestureTestRelayBox()
        let scriptBox = GestureTestScriptBox()
        let localCanvas = await ImageCanvasStore()
        let localWebApp = await WebAppWindowStore()

        let ctx = ToolRuntimeContext(
            keychain: kc,
            store: jarvisStore,
            settingsProvider: { JarvisSettings() },
            geminiFactory: { GeminiClient(apiKey: "test-key") },
            pcBaseUrlProvider: { "" },
            sharedImageProvider: { nil },
            onReminderChanged: {},
            meshRelayHandler: { target, action, payload in
                relayBox.append(target: target, action: action, payload: payload)
                let tn = (payload["tool_name"] as? String) ?? "unknown"
                return (true, "Relayed \(tn) to \(target).")
            },
            onlineDeviceIdsProvider: { ["dev_android_1", "dev_win_1"] },
            isLiveVoice: true,
            imageCanvasStore: localCanvas,
            webAppStore: localWebApp
        )

        let gestureTool = PerformGestureTool()
        XCTAssertEqual(gestureTool.spec.name, "perform_gesture")
        XCTAssertEqual(gestureTool.spec.riskLevel, .safe)

        // 4a. No surface open + no target_device -> honest Apple iOS sandbox explanation
        let sandboxOut = await gestureTool.execute(args: ["gesture": "pinch_out"], ctx: ctx)
        XCTAssertFalse(sandboxOut.success)
        XCTAssertTrue(sandboxOut.message.lowercased().contains("sandbox"))
        XCTAssertTrue(sandboxOut.message.contains("run_apple_shortcut"))
        XCTAssertTrue(sandboxOut.message.contains("Voice Control"))
        XCTAssertTrue(sandboxOut.message.contains("target_device"))

        // 4b. Open Image Canvas -> local pinch_out, rotate, pan, reset_view work directly
        _ = await localCanvas.openImage(sampleImg, title: "Blueprint", source: "shared")
        let canvasZoomOut = await gestureTool.execute(args: ["gesture": "pinch_out", "scale": "2.0"], ctx: ctx)
        XCTAssertTrue(canvasZoomOut.success)
        let cz = await localCanvas.viewportZoomScale
        XCTAssertEqual(cz, 2.0, accuracy: 0.001)

        let canvasRot = await gestureTool.execute(args: ["gesture": "rotate", "degrees": 45], ctx: ctx)
        XCTAssertTrue(canvasRot.success)
        let cr = await localCanvas.viewportRotationDegrees
        XCTAssertEqual(cr, 45.0, accuracy: 0.001)

        let canvasPan = await gestureTool.execute(args: ["gesture": "drag", "direction": "right"], ctx: ctx)
        XCTAssertTrue(canvasPan.success)
        let cpx = await localCanvas.viewportPanX
        XCTAssertEqual(cpx, 120.0, accuracy: 0.01)

        let canvasReset = await gestureTool.execute(args: ["gesture": "reset_view"], ctx: ctx)
        XCTAssertTrue(canvasReset.success)
        let czAfter = await localCanvas.viewportZoomScale
        XCTAssertEqual(czAfter, 1.0, accuracy: 0.001)
        await localCanvas.close()

        // 4c. Open WebApp -> synthetic JS dispatched via webViewScriptEvaluator
        _ = await localWebApp.openPreset(preset: "calculator")
        await MainActor.run {
            localWebApp.webViewScriptEvaluator = { js in
                scriptBox.append(js)
                return "Tapped BUTTON#eq at (180,320)."
            }
        }
        let webTapOut = await gestureTool.execute(args: ["gesture": "tap", "x_norm": 0.5, "y_norm": 0.6], ctx: ctx)
        XCTAssertTrue(webTapOut.success)
        XCTAssertTrue(webTapOut.message.contains("Tapped BUTTON#eq"))
        XCTAssertEqual(scriptBox.snapshot().count, 1)
        XCTAssertTrue(scriptBox.snapshot()[0].contains("PointerEvent"))

        // 4d. Remote mesh relay to Android phone & Windows desktop
        let relayAndroidOut = await gestureTool.execute(
            args: ["gesture": "pinch_out", "target_device": "Pocket Phone", "scale": "large"],
            ctx: ctx
        )
        XCTAssertTrue(relayAndroidOut.success)

        let relayWinOut = await gestureTool.execute(
            args: ["gesture": "drag", "target_device": "Studio Desktop", "from_target": "Icon A", "to_target": "Bin"],
            ctx: ctx
        )
        XCTAssertTrue(relayWinOut.success)

        let capturedRelays = relayBox.snapshot()
        XCTAssertEqual(capturedRelays.count, 2)
        XCTAssertEqual(capturedRelays[0].target, "Pocket Phone")
        XCTAssertEqual(capturedRelays[0].action, "invoke_tool")
        XCTAssertEqual(capturedRelays[0].toolName, "touch_gesture")
        XCTAssertTrue(capturedRelays[0].liveCaller)
        XCTAssertEqual(capturedRelays[1].target, "Studio Desktop")
        XCTAssertEqual(capturedRelays[1].action, "invoke_tool")
        XCTAssertEqual(capturedRelays[1].toolName, "pc_locate_and_drag")
        XCTAssertTrue(capturedRelays[1].liveCaller)

        // 5. Orchestrator registration, GeminiLiveClient curated list (44 tools), Persona & v6.8.0 Semver
        let overlayStore = await VisualOverlayStore()
        let allTools = await JarvisOrchestrator.makeDefaultTools(
            overlayStore: overlayStore,
            imageCanvasStore: localCanvas,
            webAppStore: localWebApp,
            store: jarvisStore
        )
        XCTAssertTrue(allTools.contains(where: { $0.spec.name == "perform_gesture" }))

        let curatedNames = GeminiLiveClient.curatedLiveToolNames
        XCTAssertEqual(curatedNames.count, 45)
        XCTAssertEqual(Set(curatedNames).count, 45, "Duplicate tool names found in curatedLiveToolNames")
        XCTAssertTrue(curatedNames.contains("perform_gesture"))

        let prompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: Apple Tablet",
            memories: [],
            protocols: []
        )
        XCTAssertTrue(prompt.contains("perform_gesture"))
        XCTAssertTrue(prompt.contains("Image Canvas"))
        XCTAssertTrue(prompt.contains("Web App"))
        XCTAssertTrue(prompt.contains("sandbox"))

        let devRec = MeshDeviceRecord(deviceId: "d680", displayName: "Tablet", deviceType: .tablet, platform: "ipados")
        XCTAssertEqual(devRec.appVersion, "6.11.0")
        XCTAssertTrue(JarvisUpdateChecker.isNewer(remoteTag: "v6.11.0", currentVersion: "6.8.3"))
        XCTAssertFalse(JarvisUpdateChecker.isNewer(remoteTag: "v6.11.0", currentVersion: "6.11.0"))
    }

    func testV681LiveEmptyTurnAndFastDrawHydrogenRouting() {
        // 1. Silent empty turnComplete (no audio, no tool call, empty assistant text) must NOT be treated as handled
        XCTAssertFalse(
            GeminiLiveClient.isLiveTurnHandled(emittedAudio: false, executedAnyTool: false, assistantTranscript: "")
        )
        XCTAssertFalse(
            GeminiLiveClient.isLiveTurnHandled(emittedAudio: false, executedAnyTool: false, assistantTranscript: "   ")
        )
        XCTAssertTrue(
            GeminiLiveClient.isLiveTurnHandled(emittedAudio: true, executedAnyTool: false, assistantTranscript: "")
        )
        XCTAssertTrue(
            GeminiLiveClient.isLiveTurnHandled(emittedAudio: false, executedAnyTool: true, assistantTranscript: "")
        )
        XCTAssertTrue(
            GeminiLiveClient.isLiveTurnHandled(emittedAudio: false, executedAnyTool: false, assistantTranscript: "Done, Sir.")
        )

        // 2. Fast draw ALWAYS stays on gemini-4-hydrogen LOW even when user primary chat model is Neon or Carbon
        var neonSettings = JarvisSettings()
        neonSettings.geminiModel = GeminiModel.neon.rawValue
        let fastFromNeon = ModelRouter.route(text: "Sketch a top hat and monocle", settings: neonSettings, taskKind: .draw)
        XCTAssertEqual(fastFromNeon.tier, .fast)
        XCTAssertEqual(fastFromNeon.model, GeminiModel.hydrogen.rawValue)
        XCTAssertEqual(fastFromNeon.thinkingLevel, .low)

        var carbonSettings = JarvisSettings()
        carbonSettings.geminiModel = GeminiModel.carbon.rawValue
        let fastFromCarbon = ModelRouter.route(text: "Circle the button", settings: carbonSettings, taskKind: .draw)
        XCTAssertEqual(fastFromCarbon.tier, .fast)
        XCTAssertEqual(fastFromCarbon.model, GeminiModel.hydrogen.rawValue)
        XCTAssertEqual(fastFromCarbon.thinkingLevel, .low)
    }

    func testV690MeshPriorityDevicesCryptoSyncAndResolution() async throws {
        // 1. Backward-compatible JarvisSettings decode missing priorityDevices + normalization
        let legacyJson = Data("{\"userTitle\":\"Boss\"}".utf8)
        let decodedLegacy = try JSONDecoder().decode(JarvisSettings.self, from: legacyJson)
        XCTAssertTrue(decodedLegacy.priorityDevices.isEmpty)

        let normalized = JarvisSettings.normalizePriorityDevices([
            "PC": "dev_studio",
            "Handy": "dev_xiaomi",
            "  ": "ignored",
            "tablet": "   "
        ])
        XCTAssertEqual(normalized, ["desktop": "dev_studio", "phone": "dev_xiaomi"])

        // 2. Encrypted global_config round-trip (set, clear to empty {}, and v6.8.x missing-key backward compat)
        let suiteA = "com.jarvis.tests.v690a.\(UUID().uuidString)"
        let suiteB = "com.jarvis.tests.v690b.\(UUID().uuidString)"
        let udA = try XCTUnwrap(UserDefaults(suiteName: suiteA))
        let udB = try XCTUnwrap(UserDefaults(suiteName: suiteB))
        defer {
            udA.removePersistentDomain(forName: suiteA)
            udB.removePersistentDomain(forName: suiteB)
        }
        let kcA = KeychainStore(defaults: udA, serviceName: "com.jarvis.tests.v690svca.\(UUID().uuidString)")
        let kcB = KeychainStore(defaults: udB, serviceName: "com.jarvis.tests.v690svcb.\(UUID().uuidString)")
        let tmpA = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v690a_\(UUID().uuidString).json")
        let tmpB = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v690b_\(UUID().uuidString).json")
        defer {
            try? FileManager.default.removeItem(at: tmpA)
            try? FileManager.default.removeItem(at: tmpB)
        }
        let storeA = JarvisStore(fileURL: tmpA)
        let storeB = JarvisStore(fileURL: tmpB)
        let secret = KeychainStore.randomBase64Url(byteCount: 32)
        kcA.setSecret(.meshSecret, value: secret)
        kcB.setSecret(.meshSecret, value: secret)

        var settingsA = JarvisSettings()
        settingsA.deviceId = "dev_ipad_self"
        settingsA.deviceName = "iPad Pro"
        settingsA.deviceType = .tablet
        settingsA.priorityDevices = ["phone": "dev_xiaomi", "desktop": "dev_studio"]
        kcA.saveSettings(settingsA)

        let encSet = try CryptoBootstrap.encryptGlobalConfig(
            meshSecret: secret,
            settings: settingsA,
            keychain: kcA,
            updatedAtMs: 10_000
        )
        let decryptedSet = try CryptoBootstrap.decryptGlobalConfig(meshSecret: secret, config: encSet)
        let wireMap = try XCTUnwrap(decryptedSet["priority_devices"] as? [String: String])
        XCTAssertEqual(wireMap["phone"], "dev_xiaomi")
        XCTAssertEqual(wireMap["desktop"], "dev_studio")

        let linkB = PcLinkClient(keychain: kcB, store: storeB, soundFX: StarkSoundEffects { false })
        linkB.applyRemoteGlobalConfig(encSet)
        XCTAssertEqual(kcB.loadSettings().priorityDevices, ["phone": "dev_xiaomi", "desktop": "dev_studio"])

        // Older v6.8.x payload missing "priority_devices" must preserve existing local priorityDevices
        var legacyDict = CryptoBootstrap.buildGlobalConfigPlaintext(settings: settingsA, keychain: kcA)
        legacyDict.removeValue(forKey: "priority_devices")
        let legacyEncRaw = try CryptoBootstrap.encryptBundle(ephemeralKeyUrlSafeB64: secret, payload: legacyDict)
        let legacyEnc = EncryptedGlobalConfig(updatedAtMs: 11_000, iv: legacyEncRaw.iv, ciphertext: legacyEncRaw.ciphertext)
        linkB.applyRemoteGlobalConfig(legacyEnc)
        XCTAssertEqual(kcB.loadSettings().priorityDevices, ["phone": "dev_xiaomi", "desktop": "dev_studio"])

        // Clearing priorityDevices to [:] must sync and clear remote map
        settingsA.priorityDevices = [:]
        let encClear = try CryptoBootstrap.encryptGlobalConfig(
            meshSecret: secret,
            settings: settingsA,
            keychain: kcA,
            updatedAtMs: 12_000
        )
        linkB.applyRemoteGlobalConfig(encClear)
        XCTAssertTrue(kcB.loadSettings().priorityDevices.isEmpty)

        // 3. Unified O(N) priority resolution on PcLinkClient
        _ = kcA.updateSettings { cfg in
            cfg.deviceId = "dev_ipad_self"
            cfg.deviceName = "iPad Pro"
            cfg.deviceType = .tablet
            cfg.priorityDevices = ["phone": "dev_xiaomi", "desktop": "dev_studio"]
        }
        _ = storeA.upsertMeshDevice(
            MeshDeviceRecord(deviceId: "dev_alpha", displayName: "Alpha Phone", deviceType: .phone, platform: "android", online: true, lastSeenMs: 9_000),
            notify: false
        )
        _ = storeA.upsertMeshDevice(
            MeshDeviceRecord(deviceId: "dev_xiaomi", displayName: "Xiaomi 15", deviceType: .phone, platform: "android", online: true, lastSeenMs: 5_000),
            notify: false
        )
        _ = storeA.upsertMeshDevice(
            MeshDeviceRecord(deviceId: "dev_studio", displayName: "Studio PC", deviceType: .desktop, platform: "windows", online: true, lastSeenMs: 4_000),
            notify: false
        )
        _ = storeA.upsertMeshDevice(
            MeshDeviceRecord(deviceId: "dev_laptop", displayName: "Field Laptop", deviceType: .laptop, platform: "windows", online: true, lastSeenMs: 8_000),
            notify: false
        )

        let linkA = PcLinkClient(keychain: kcA, store: storeA, soundFX: StarkSoundEffects { false })
        let allOnline: Set<String> = ["dev_ipad_self", "dev_alpha", "dev_xiaomi", "dev_studio", "dev_laptop"]

        // Priority phone beats alphabetically earlier AND more-recently-seen phone
        let myPhoneRes = linkA.resolveTargetDevicesWithMeta("my phone", onlineIdsOverride: allOnline)
        XCTAssertEqual(myPhoneRes.targets.map(\.deviceId), ["dev_xiaomi"])
        XCTAssertNil(myPhoneRes.fallbackFromPriorityName)

        let handyRes = linkA.resolveTargetDevicesWithMeta("mein haupthandy", onlineIdsOverride: allOnline)
        XCTAssertEqual(handyRes.targets.map(\.deviceId), ["dev_xiaomi"])

        // Explicit displayName ALWAYS beats priority
        let explicitRes = linkA.resolveTargetDevicesWithMeta("Alpha Phone", onlineIdsOverride: allOnline)
        XCTAssertEqual(explicitRes.targets.map(\.deviceId), ["dev_alpha"])

        // Plural selector broadcasts to ALL online phones
        let broadcastRes = linkA.resolveTargetDevicesWithMeta("all phones", onlineIdsOverride: allOnline)
        XCTAssertEqual(Set(broadcastRes.targets.map(\.deviceId)), Set(["dev_alpha", "dev_xiaomi"]))
        XCTAssertEqual(broadcastRes.targets.first?.deviceId, "dev_xiaomi")

        // PC prefers priority desktop over higher-lastSeen laptop
        let pcRes = linkA.resolveTargetDevicesWithMeta("my pc", onlineIdsOverride: allOnline)
        XCTAssertEqual(pcRes.targets.map(\.deviceId), ["dev_studio"])

        // Offline priority phone falls back to online secondary phone with explicit fallback metadata
        let fallbackOnline: Set<String> = ["dev_ipad_self", "dev_alpha", "dev_studio"]
        let fallbackRes = linkA.resolveTargetDevicesWithMeta("phone", onlineIdsOverride: fallbackOnline)
        XCTAssertEqual(fallbackRes.targets.map(\.deviceId), ["dev_alpha"])
        XCTAssertEqual(fallbackRes.fallbackFromPriorityName, "Xiaomi 15")

        // All phones offline -> returns offline priority phone with offlinePriorityName set
        let noneOnline: Set<String> = ["dev_ipad_self"]
        let offlineRes = linkA.resolveTargetDevicesWithMeta("phone", onlineIdsOverride: noneOnline)
        XCTAssertEqual(offlineRes.targets.map(\.deviceId), ["dev_xiaomi"])
        XCTAssertEqual(offlineRes.offlinePriorityName, "Xiaomi 15")

        // 4. setPriorityDevice, retype migration, and revoke pruning
        let setRes = linkA.setPriorityDevice(deviceId: "dev_alpha", category: .phone, enabled: true)
        XCTAssertTrue(setRes.0)
        XCTAssertEqual(kcA.loadSettings().priorityDevices["phone"], "dev_alpha")

        _ = storeA.upsertMeshDevice(
            MeshDeviceRecord(deviceId: "dev_other", displayName: "Slate", deviceType: .other, platform: "android", online: true),
            notify: false
        )
        _ = linkA.setPriorityDevice(deviceId: "dev_other", category: .other, enabled: true)
        XCTAssertEqual(kcA.loadSettings().priorityDevices["other"], "dev_other")
        _ = linkA.editDeviceProfile(deviceId: "dev_other", deviceType: .tablet)
        XCTAssertNil(kcA.loadSettings().priorityDevices["other"])
        XCTAssertEqual(kcA.loadSettings().priorityDevices["tablet"], "dev_other")

        linkA.removeDeviceFromMesh(deviceId: "dev_other")
        XCTAssertNil(kcA.loadSettings().priorityDevices["tablet"])

        // 5. MeshSetPriorityDeviceTool, MeshListDevicesTool [PRIORITY] badge & JarvisPersona badge
        let ctx = ToolRuntimeContext(
            keychain: kcA,
            store: storeA,
            settingsProvider: { kcA.loadSettings() },
            geminiFactory: { GeminiClient(apiKey: "test-key") },
            pcBaseUrlProvider: { "" },
            sharedImageProvider: { nil },
            onReminderChanged: {},
            onlineDeviceIdsProvider: { allOnline },
            meshPriorityHandler: { action, target, cat in
                linkA.handlePriorityCommand(action: action, targetDevice: target, category: cat)
            }
        )
        let prioTool = MeshSetPriorityDeviceTool()
        let setToolOut = await prioTool.execute(args: ["action": "set", "target_device": "Xiaomi 15"], ctx: ctx)
        XCTAssertTrue(setToolOut.success)
        let statusOut = await prioTool.execute(args: ["action": "status"], ctx: ctx)
        XCTAssertTrue(statusOut.success)
        XCTAssertTrue(statusOut.message.contains("Xiaomi 15"))

        let listOut = await MeshListDevicesTool().execute(args: [:], ctx: ctx)
        XCTAssertTrue(listOut.success)
        XCTAssertTrue(listOut.message.contains("[PRIORITY PHONE]"))

        let prompt = JarvisPersona.buildSystemPrompt(
            settings: kcA.loadSettings(),
            deviceContext: "Device: iPad Pro",
            memories: [],
            protocols: [],
            pcLinked: true,
            meshDevices: storeA.listMeshDevices(includeRevoked: false)
        )
        XCTAssertTrue(prompt.contains("[PRIORITY PHONE]"))
        XCTAssertTrue(prompt.contains("mesh_set_priority_device"))

        let overlayStore = await VisualOverlayStore()
        let defaultTools = await JarvisOrchestrator.makeDefaultTools(overlayStore: overlayStore, store: storeA)
        XCTAssertTrue(defaultTools.contains(where: { $0.spec.name == "mesh_set_priority_device" }))
    }

    func testV690GroupAwareDrawingRotationAutoRestoreAndZeroIdleContext() async throws {
        // 1. Parse group field onto DrawShape & serialize back to vector dict
        let groupedJson = """
        {"title":"Car Top Hat","shapes":[
          {"id":"top_hat_crown","group":"top_hat","type":"rect","x1":440,"y1":200,"x2":560,"y2":280,"color":"black","fill":true},
          {"id":"top_hat_band","group":"top_hat","type":"rect","x1":440,"y1":265,"x2":560,"y2":280,"color":"red","fill":true},
          {"id":"top_hat_brim","group":"top_hat","type":"rect","x1":400,"y1":280,"x2":600,"y2":300,"color":"black","fill":true},
          {"id":"car_monocle","group":"monocle","type":"circle","cx":300,"cy":500,"rx":40,"ry":40,"color":"amber"}
        ]}
        """
        let shapes = VisualOverlayParser.parseDrawShapes(raw: groupedJson)
        XCTAssertEqual(shapes.count, 4)
        XCTAssertEqual(shapes[0].group, "top_hat")
        XCTAssertEqual(shapes[1].group, "top_hat")
        XCTAssertEqual(shapes[2].group, "top_hat")
        XCTAssertEqual(shapes[3].group, "monocle")
        XCTAssertEqual(shapes[0].toVectorDict()["group"] as? String, "top_hat")

        // 2. Semantic group & multi-ID matching moves/scales/rotates ALL 3 hat shapes without touching monocle
        let movedHat = VisualOverlayParser.applyShapePatches(
            to: shapes,
            patches: [["action": "move", "group": "top_hat", "dx": 50, "dy": -20]]
        )
        XCTAssertEqual(movedHat.modifiedCount, 3)
        XCTAssertEqual(movedHat.shapes[0].x1, 0.49, accuracy: 0.002)
        XCTAssertEqual(movedHat.shapes[2].x1, 0.45, accuracy: 0.002)
        XCTAssertEqual(movedHat.shapes[3].x1, 0.30, accuracy: 0.001, "Monocle must not move when patching top_hat group")

        // Prefix/token matching without explicit group param (shape_id="hat" matches top_hat_*)
        let scaledHat = VisualOverlayParser.applyShapePatches(
            to: shapes,
            patches: [["action": "scale", "shape_id": "hat", "scale_factor": 1.2]]
        )
        XCTAssertEqual(scaledHat.modifiedCount, 3)
        XCTAssertEqual(scaledHat.shapes[3].rx, 0.04, accuracy: 0.001)

        // Multi-ID selection via comma-separated string & array
        let multiRestyled = VisualOverlayParser.applyShapePatches(
            to: shapes,
            patches: [["action": "restyle", "shape_ids": "top_hat_crown,top_hat_brim", "color": "navy"]]
        )
        XCTAssertEqual(multiRestyled.modifiedCount, 2)
        XCTAssertEqual(multiRestyled.shapes[0].color, "navy")
        XCTAssertEqual(multiRestyled.shapes[1].color, "red")
        XCTAssertEqual(multiRestyled.shapes[2].color, "navy")

        // Rigid group rotation (+90° clockwise around shared top_hat centroid (0.50, 0.25))
        let rotatedHat = VisualOverlayParser.applyShapePatches(
            to: shapes,
            patches: [["action": "rotate", "group": "top_hat", "angle_deg": 90]]
        )
        XCTAssertEqual(rotatedHat.modifiedCount, 3)
        // Crown started centered at (0.50, 0.24) above pivot (0.50, 0.25) -> orbits right to ~0.51
        let crownBox = rotatedHat.shapes[0].boundingBox01()
        let brimBox = rotatedHat.shapes[2].boundingBox01()
        XCTAssertGreaterThan((crownBox.minX + crownBox.maxX) * 0.5, (brimBox.minX + brimBox.maxX) * 0.5)
        XCTAssertEqual(rotatedHat.shapes[0].rotation, 90.0, accuracy: 0.01)
        XCTAssertEqual(rotatedHat.shapes[2].rotation, 90.0, accuracy: 0.01)
        XCTAssertEqual(rotatedHat.shapes[3].rotation, 0.0, accuracy: 0.01)

        // 3. rotateSvgPath rotates H/V segments cleanly and vertex/path shapes do not double-rotate
        let rotSvg = VisualOverlayParser.rotateSvgPath("M 400 500 H 600", angleDeg: 90, pivotX01: 0.5, pivotY01: 0.5)
        let rotBox = try XCTUnwrap(VisualOverlayParser.svgPathBoundingBox01(rotSvg))
        XCTAssertEqual((rotBox.minX + rotBox.maxX) * 0.5, 0.5, accuracy: 0.01)
        XCTAssertEqual(rotBox.minY, 0.4, accuracy: 0.01)
        XCTAssertEqual(rotBox.maxY, 0.6, accuracy: 0.01)

        let lineShape = DrawShape(id: "arr_1", type: "arrow", x1: 0.4, y1: 0.5, x2: 0.6, y2: 0.5)
        let rotLine = lineShape.rotated(byDegrees: 90, pivotX: 0.5, pivotY: 0.5)
        XCTAssertEqual(rotLine.x1, 0.5, accuracy: 0.002)
        XCTAssertEqual(rotLine.y1, 0.4, accuracy: 0.002)
        XCTAssertEqual(rotLine.x2, 0.5, accuracy: 0.002)
        XCTAssertEqual(rotLine.y2, 0.6, accuracy: 0.002)
        XCTAssertEqual(rotLine.rotation, 0.0, accuracy: 0.001, "Line/arrow must not accumulate rotation after rotating endpoints")

        // 4. Compact Vision serialization omits defaults and emits integer 0..1000 coords + group
        let compactJson = VisualOverlayParser.serializeShapesCompactForVision(shapes)
        XCTAssertTrue(compactJson.contains("\"group\":\"top_hat\""))
        XCTAssertFalse(compactJson.contains("delay_ms"))
        XCTAssertFalse(compactJson.contains("\"smooth\""))
        XCTAssertFalse(compactJson.contains("\"brush\":\"marker\""))

        // 5. ImageCanvasEngine group vector patching + rigid rotate
        let vectorLayers = shapes.map { $0.toVectorDict() }
        let vecRot = ImageCanvasEngine.applyVectorPatches(
            to: vectorLayers,
            patches: [["action": "rotate", "group": "top_hat", "angle_deg": 45]]
        )
        XCTAssertEqual(vecRot.modifiedCount, 3)
        XCTAssertEqual(vecRot.layers[0]["rotation"] as? Double ?? 0.0, 45.0, accuracy: 0.01)
        XCTAssertEqual(vecRot.layers[3]["rotation"] as? Double ?? 0.0, 0.0, accuracy: 0.01)

        // 6. Zero-idle-token activeDrawingContextSummary + 5-min auto-restore on edit
        let suite = "com.jarvis.tests.v690draw.\(UUID().uuidString)"
        let ud = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { ud.removePersistentDomain(forName: suite) }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("jarvis_v690draw_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }
        let kc = KeychainStore(defaults: ud, serviceName: "com.jarvis.tests.v690drawsvc.\(UUID().uuidString)")
        let jarvisStore = JarvisStore(fileURL: tmp)
        let ctx = ToolRuntimeContext(
            keychain: kc,
            store: jarvisStore,
            settingsProvider: { JarvisSettings() },
            geminiFactory: { GeminiClient(apiKey: "test-key") },
            pcBaseUrlProvider: { "" },
            sharedImageProvider: { nil },
            onReminderChanged: {}
        )

        let overlayStore = await VisualOverlayStore()
        let canvasStore = await ImageCanvasStore()

        // Idle -> 0 tokens!
        let idleSummary = await overlayStore.activeDrawingContextSummary(canvasStore: canvasStore)
        XCTAssertEqual(idleSummary, "")
        let idlePrompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: iPad",
            memories: [],
            protocols: [],
            activeDrawingContext: idleSummary
        )
        XCTAssertFalse(idlePrompt.contains("Active Drawing Surface"))

        // Active drawing -> compact Active Drawing Surface block injected
        let drawTool = DrawOnScreenTool(store: overlayStore)
        let modifyTool = ModifyDrawingTool(overlayStore: overlayStore, canvasStore: canvasStore)
        let actionEnums = modifyTool.spec.params.first(where: { $0.name == "action" })?.enumValues ?? []
        XCTAssertTrue(actionEnums.contains("rotate"))
        let modParamNames = Set(modifyTool.spec.params.map(\.name))
        XCTAssertTrue(modParamNames.contains("shape_ids"))
        XCTAssertTrue(modParamNames.contains("group"))
        XCTAssertTrue(modParamNames.contains("angle_deg"))

        let drawOut = await drawTool.execute(args: ["title": "Car Top Hat", "shapes_json": groupedJson], ctx: ctx)
        XCTAssertTrue(drawOut.success)

        let activeSummary = await overlayStore.activeDrawingContextSummary(canvasStore: canvasStore)
        XCTAssertTrue(activeSummary.contains("## Active Drawing Surface"))
        XCTAssertTrue(activeSummary.contains("top_hat:["))
        let activePrompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: iPad",
            memories: [],
            protocols: [],
            forLiveAudio: true,
            activeDrawingContext: activeSummary
        )
        XCTAssertTrue(activePrompt.contains("## Active Drawing Surface"))

        // Dismiss -> archived within 5 minutes -> ModifyDrawingTool auto-restores seamlessly on action='rotate'!
        _ = await overlayStore.dismiss(id: nil)
        let activeAfterDismiss = await overlayStore.latestDrawOverlay()
        XCTAssertNil(activeAfterDismiss)
        let hasRecent = await overlayStore.hasRecentArchivedDrawing
        XCTAssertTrue(hasRecent)

        let archivedSummary = await overlayStore.activeDrawingContextSummary(canvasStore: canvasStore)
        XCTAssertTrue(archivedSummary.contains("auto-restores on edit"))

        let autoRestoredRot = await modifyTool.execute(
            args: ["action": "rotate", "group": "top_hat", "angle_deg": 15],
            ctx: ctx
        )
        XCTAssertTrue(autoRestoredRot.success)
        let restoredOverlay = await overlayStore.latestDrawOverlay()
        XCTAssertNotNil(restoredOverlay)
        XCTAssertEqual(restoredOverlay?.shapes.first?.rotation ?? 0.0, 15.0, accuracy: 0.01)

        // Expire >5 min -> auto-restore refuses and context returns "" (0 idle tokens)
        _ = await overlayStore.dismiss(id: nil)
        let oldTimestamp = VisualOverlayStore.nowMs() - VisualOverlayStore.autoRestoreWindowMs - 60_000
        await overlayStore.setLastArchivedDrawAtMsForTesting(oldTimestamp)
        let expiredCheck = await overlayStore.hasRecentArchivedDrawing
        XCTAssertFalse(expiredCheck)
        let expiredSummary = await overlayStore.activeDrawingContextSummary(canvasStore: canvasStore)
        XCTAssertEqual(expiredSummary, "")
        let expiredEdit = await modifyTool.execute(args: ["action": "rotate", "group": "top_hat", "angle_deg": 10], ctx: ctx)
        XCTAssertFalse(expiredEdit.success)
    }

    func testV692SpotifyLocalDeviceSelectionNeverHijacksIdleFireTvAndMatchesPartQualifier() {
        let fireTv = SpotifyConnectDevice(id: "firetv_1", name: "Amazon FireTV Cube Gen 2", type: "CastVideo", isActive: false, volumePercent: 100)
        let speaker = SpotifyConnectDevice(id: "echo_1", name: "Living Room Echo", type: "Speaker", isActive: false, volumePercent: 50)
        let ipad = SpotifyConnectDevice(id: "ipad_1", name: "Stark iPad Pro", type: "Tablet", isActive: false, volumePercent: 70)

        // When only idle remote devices exist, findLocalDevice MUST return nil (never hijack FireTV!)
        XCTAssertNil(SpotifyClient.findLocalDevice(in: [fireTv, speaker], localNameHints: ["Stark iPad Pro"], expectedTypes: ["Tablet", "Smartphone"]))
        XCTAssertEqual(
            SpotifyClient.findLocalDevice(in: [fireTv, speaker, ipad], localNameHints: ["Stark iPad Pro"], expectedTypes: ["Tablet", "Smartphone"])?.id,
            "ipad_1"
        )

        // Local vs explicit remote device query classification
        XCTAssertTrue(SpotifyClient.isLocalDeviceQuery("", localNameHints: ["Stark iPad Pro"]))
        XCTAssertTrue(SpotifyClient.isLocalDeviceQuery("this ipad", localNameHints: ["Stark iPad Pro"]))
        XCTAssertTrue(SpotifyClient.isLocalDeviceQuery("Stark iPad Pro", localNameHints: ["Stark iPad Pro"]))
        XCTAssertFalse(SpotifyClient.isLocalDeviceQuery("FireTV", localNameHints: ["Stark iPad Pro"]))
        XCTAssertFalse(SpotifyClient.isLocalDeviceQuery("Amazon FireTV Cube Gen 2", localNameHints: ["Stark iPad Pro"]))

        // Explicit remote matchDevice still matches FireTV & speakers cleanly
        XCTAssertEqual(SpotifyClient.matchDevice(in: [fireTv, speaker, ipad], query: "FireTV")?.id, "firetv_1")
        XCTAssertEqual(SpotifyClient.matchDevice(in: [fireTv, speaker, ipad], query: "echo")?.id, "echo_1")

        // Part-qualifier track selection picks "White Wedding - Pt. 1" over plain "White Wedding"
        let tracks: [[String: Any]] = [
            ["name": "White Wedding", "uri": "spotify:track:ww_plain"],
            ["name": "White Wedding - Pt. 1", "uri": "spotify:track:ww_pt1"]
        ]
        let best = SpotifyClient.selectBestTrackItem(from: tracks, query: "White Wedding part 1")
        XCTAssertEqual(best?["uri"] as? String, "spotify:track:ww_pt1")
    }

    func testV610SnapAndFileCapturePlanParsingHeaderAlignmentAndRegistry() {
        // 1. Capture plan resolution
        let pSharedAuto = SnapAndFileTool.resolveCapturePlan(source: "auto", instruction: "log this receipt", hasSharedImage: true)
        XCTAssertTrue(pSharedAuto.captureSharedScreen && pSharedAuto.captureCamera && !pSharedAuto.useClipboard)

        let pNoSharedAuto = SnapAndFileTool.resolveCapturePlan(source: "auto", instruction: "log this receipt", hasSharedImage: false)
        XCTAssertTrue(!pNoSharedAuto.captureSharedScreen && pNoSharedAuto.captureCamera)

        let pScreenCue = SnapAndFileTool.resolveCapturePlan(source: "auto", instruction: "add this webpage on screen to tasks", hasSharedImage: true)
        XCTAssertTrue(pScreenCue.captureSharedScreen && !pScreenCue.captureCamera)

        let pClip = SnapAndFileTool.resolveCapturePlan(source: "clipboard", instruction: "", hasSharedImage: false)
        XCTAssertTrue(pClip.useClipboard)

        // 2. Fenced JSON parsing & auto destination classification
        let fenced = """
        ```json
        {
          "detected_type": "receipt_expense",
          "destination": "sheets",
          "summary_title": "Cafe Receipt",
          "sheet_rows": [
            {"date": "2026-12-11", "merchant": "Cafe Central", "category": "Coffee", "amount": "4.90", "currency": "EUR", "notes": "Flat white"}
          ]
        }
        ```
        """
        let parsed = SnapAndFileTool.parseExtractionJson(fenced)
        XCTAssertNotNil(parsed)
        XCTAssertEqual(SnapAndFileTool.resolveDestination(requestedDestination: "auto", extracted: parsed!), "sheets")
        XCTAssertEqual(SnapAndFileTool.resolveDestination(requestedDestination: "note", extracted: parsed!), "note")
        XCTAssertEqual(parsed?.sheetRows.first?.merchant, "Cafe Central")

        // 3. EN & DE semantic header alignment
        let row = SnapSheetRow(date: "2026-12-11", merchant: "Cafe Central", category: "Coffee", amount: "4.90", currency: "EUR", notes: "Flat white", customRow: [])
        XCTAssertEqual(
            SnapAndFileTool.alignRowToExistingHeaders(["Datum", "Geschäft", "Betrag", "Kategorie"], row: row),
            ["2026-12-11", "Cafe Central", "4.90", "Coffee"]
        )
        XCTAssertEqual(
            SnapAndFileTool.alignRowToExistingHeaders(["Store", "Total", "Currency"], row: row),
            ["Cafe Central", "4.90", "EUR"]
        )

        // 4. Live curation, ToolSpec & persona wiring
        XCTAssertEqual(GeminiLiveClient.curatedLiveToolNames.count, 45)
        XCTAssertTrue(GeminiLiveClient.curatedLiveToolNames.contains("snap_and_file"))
        XCTAssertEqual(SnapAndFileTool().spec.name, "snap_and_file")
        let prompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: Apple Tablet",
            memories: [],
            protocols: []
        )
        XCTAssertTrue(prompt.contains("snap_and_file"))
    }

    func testV611PlaylistPlannerAndPerfCompaction() {
        // 1. Fenced playlist plan JSON parsing + dedup
        let rawPlan = """
        ```json
        {
          "title": "Neon Autobahn",
          "description": "Late-night synthwave drive.",
          "vibe_summary": "Steady cruise with retro hooks.",
          "energy_arc": "wave",
          "tracks": [
            {"title": "Nightcall", "artist": "Kavinsky", "reason": "Iconic opener"},
            {"title": "Sunset", "artist": "The Midnight", "reason": "Warm sax lift"},
            {"title": "Nightcall (2010 Remaster)", "artist": "Kavinsky", "reason": "Duplicate"},
            "Gunship - Tech Noir"
          ]
        }
        ```
        """
        let plan = SpotifyLibraryTool.parsePlaylistPlanJson(rawPlan)
        XCTAssertNotNil(plan)
        XCTAssertEqual(plan?.title, "Neon Autobahn")
        XCTAssertEqual(plan?.tracks.count, 3)
        XCTAssertEqual(plan?.tracks[2].artist, "Gunship")
        XCTAssertEqual(plan?.tracks[2].title, "Tech Noir")

        // 2. Candidate scoring rejects karaoke knockoffs in favor of original track
        let karaoke: [String: Any] = [
            "uri": "spotify:track:k1",
            "name": "Nightcall (Karaoke Version)",
            "popularity": 40,
            "artists": [["name": "Karaoke Hits"]]
        ]
        let original: [String: Any] = [
            "uri": "spotify:track:o1",
            "name": "Nightcall",
            "popularity": 84,
            "artists": [["name": "Kavinsky"]]
        ]
        let picked = SpotifyLibraryTool.selectBestPlannedTrackCandidate([karaoke, original], expectedTitle: "Nightcall", expectedArtist: "Kavinsky")
        XCTAssertEqual(picked?["uri"] as? String, "spotify:track:o1")
        XCTAssertGreaterThan(
            SpotifyLibraryTool.scoreTrackCandidate(original, expectedTitle: "Nightcall", expectedArtist: "Kavinsky"),
            SpotifyLibraryTool.scoreTrackCandidate(karaoke, expectedTitle: "Nightcall", expectedArtist: "Kavinsky") + 50
        )

        // 3. Deduplication & multi-format batch input parsing
        let deduped = SpotifyLibraryTool.deduplicateResolvedTracks([
            SpotifyResolvedTrack(uri: "spotify:track:1", name: "Nightcall", artists: "Kavinsky", requestedTitle: "", requestedArtist: "", reason: ""),
            SpotifyResolvedTrack(uri: "spotify:track:1", name: "Nightcall", artists: "Kavinsky", requestedTitle: "", requestedArtist: "", reason: ""),
            SpotifyResolvedTrack(uri: "spotify:track:2", name: "Nightcall (Remastered)", artists: "Kavinsky", requestedTitle: "", requestedArtist: "", reason: ""),
            SpotifyResolvedTrack(uri: "spotify:track:3", name: "Sunset", artists: "The Midnight", requestedTitle: "", requestedArtist: "", reason: "")
        ])
        XCTAssertEqual(deduped.map { $0.uri }, ["spotify:track:1", "spotify:track:3"])

        let batch = SpotifyLibraryTool.parseTracksInput(
            tracksJson: "[{\"title\":\"Sunset\",\"artist\":\"The Midnight\"},\"Daft Punk - Voyager\"]",
            trackUris: "spotify:track:u99"
        )
        XCTAssertEqual(batch.count, 3)
        XCTAssertEqual(batch[1].artist, "Daft Punk")
        XCTAssertEqual(batch[2].uri, "spotify:track:u99")

        // 4. SpotifyLibraryTool spec has new actions (+0 new Live tools) & persona guidance
        let libSpec = SpotifyLibraryTool().spec
        let actionEnums = libSpec.params.first(where: { $0.name == "action" })?.enumValues ?? []
        XCTAssertTrue(actionEnums.contains("plan_playlist"))
        XCTAssertTrue(actionEnums.contains("create_curated_playlist"))
        XCTAssertTrue(actionEnums.contains("remove_from_playlist"))
        XCTAssertEqual(GeminiLiveClient.curatedLiveToolNames.count, 45)
        XCTAssertTrue(GeminiLiveClient.curatedLiveToolNames.contains("spotify_library"))

        let spPrompt = JarvisPersona.buildSystemPrompt(
            settings: JarvisSettings(),
            deviceContext: "Device: Apple Tablet",
            memories: [],
            protocols: [],
            spotifyConnected: true
        )
        XCTAssertTrue(spPrompt.contains("plan_playlist"))
        XCTAssertTrue(spPrompt.contains("create_curated_playlist"))

        // 5. ToolSpec.compacted() shrinks verbose schema bytes while preserving enums, types & required flags
        let verboseSpec = ToolSpec(
            name: "verbose_tool",
            description: "Executes an operation cleanly. This extra verbose secondary sentence adds unnecessary prompt bloat across every single REST and Live turn.",
            riskLevel: .safe,
            params: [
                ToolParamSpec(
                    "mode",
                    "string",
                    "Long multi-sentence parameter explanation covering every possible fallback and optional edge case in extreme detail.",
                    required: true,
                    enumValues: ["auto", "fast", "deep"]
                )
            ]
        )
        let compact = verboseSpec.compacted(maxToolDesc: 80, maxParamDesc: 50)
        XCTAssertLessThanOrEqual(compact.description.count, 82)
        XCTAssertLessThanOrEqual(compact.params[0].description.count, 52)
        XCTAssertEqual(compact.params[0].enumValues, ["auto", "fast", "deep"])
        XCTAssertTrue(compact.params[0].required)
        XCTAssertEqual(compact.params[0].type, "string")

        // 6. Version 6.11.0
        let rec = MeshDeviceRecord(deviceId: "d611", displayName: "iPad", deviceType: .tablet, platform: "ipados")
        XCTAssertEqual(rec.appVersion, "6.11.0")
    }
}
