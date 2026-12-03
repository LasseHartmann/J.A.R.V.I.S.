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
}
