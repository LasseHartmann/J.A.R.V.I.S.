import CryptoKit
import Foundation

struct ParsedPairingQR: Equatable, Sendable {
    let schemeVersion: String
    let host: String
    let vpnHost: String
    let port: Int
    let mdnsHost: String
    let token: String
    let ephemeralKeyB64: String
    let meshId: String
    let hostDeviceId: String
    let hostDisplayName: String
    let hostDeviceType: DeviceType
    let hostPlatform: String

    /// Backward-compatible alias for legacy v1 callers/tests.
    var pcId: String { hostDeviceId }
    var baseUrl: String { "http://\(host):\(port)" }
    var vpnBaseUrl: String? { vpnHost.isEmpty ? nil : "http://\(vpnHost):\(port)" }

    var candidateBaseUrls: [String] {
        var list: [String] = []
        if !host.isEmpty { list.append("http://\(host):\(port)") }
        if !vpnHost.isEmpty && vpnHost != host { list.append("http://\(vpnHost):\(port)") }
        return list
    }
}

/// Wire-compatible 1-Scan QR URI parser/builder & AES-256-GCM bootstrap/global-config cipher
/// matching J.A.R.V.I.S. Unified Mesh v5.0.0 across Windows, Android, and iOS/iPadOS.
enum CryptoBootstrap {
    static func parsePairingUri(_ raw: String) -> ParsedPairingQR? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let isMeshV2 = trimmed.hasPrefix("jarvis-mesh://")
        let isLegacyV1 = trimmed.hasPrefix("jarvis-pair://")
        guard (isMeshV2 || isLegacyV1),
              let comps = URLComponents(string: trimmed) else {
            return nil
        }
        let items = comps.queryItems ?? []
        func param(_ name: String) -> String {
            items.first(where: { $0.name == name })?.value?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        }
        let rawHost = param("host")
        let vpn = param("vpn")
        let host = rawHost.isEmpty ? vpn : rawHost
        let tok = param("tok")
        guard !host.isEmpty, !tok.isEmpty else { return nil }
        let port = Int(param("port")) ?? 8765
        let mdns = param("mdns")
        let devId = param("id")
        let rawName = param("name")
        let displayName = !rawName.isEmpty ? rawName : (!mdns.isEmpty ? mdns : host)
        let rawType = param("type")
        let deviceType: DeviceType = rawType.isEmpty
            ? (isLegacyV1 ? .desktop : .other)
            : DeviceType.fromWire(rawType)
        let rawPlat = param("plat").lowercased()
        let platform = rawPlat.isEmpty ? (isLegacyV1 ? "windows" : "") : rawPlat

        return ParsedPairingQR(
            schemeVersion: isMeshV2 ? "v2" : "v1",
            host: host,
            vpnHost: vpn,
            port: port,
            mdnsHost: mdns,
            token: tok,
            ephemeralKeyB64: param("ek"),
            meshId: param("mid"),
            hostDeviceId: devId,
            hostDisplayName: displayName,
            hostDeviceType: deviceType,
            hostPlatform: platform
        )
    }

    static func buildMeshPairingUri(
        host: String,
        vpnHost: String = "",
        port: Int,
        mdnsHost: String = "",
        token: String,
        ephemeralKeyB64: String,
        meshId: String,
        hostDeviceId: String,
        hostDisplayName: String,
        hostDeviceType: DeviceType,
        hostPlatform: String
    ) -> String {
        var comps = URLComponents()
        comps.scheme = "jarvis-mesh"
        comps.host = "v2"
        var query: [URLQueryItem] = [
            URLQueryItem(name: "host", value: host)
        ]
        if !vpnHost.isEmpty {
            query.append(URLQueryItem(name: "vpn", value: vpnHost))
        }
        query.append(contentsOf: [
            URLQueryItem(name: "port", value: String(port)),
            URLQueryItem(name: "mdns", value: mdnsHost),
            URLQueryItem(name: "tok", value: token),
            URLQueryItem(name: "ek", value: ephemeralKeyB64),
            URLQueryItem(name: "mid", value: meshId),
            URLQueryItem(name: "id", value: hostDeviceId),
            URLQueryItem(name: "name", value: hostDisplayName),
            URLQueryItem(name: "type", value: hostDeviceType.rawValue),
            URLQueryItem(name: "plat", value: hostPlatform)
        ])
        comps.queryItems = query
        return comps.string ?? "jarvis-mesh://v2?host=\(host)&port=\(port)&tok=\(token)"
    }

    static func generateEphemeralKeyBase64Url() -> String {
        KeychainStore.randomBase64Url(byteCount: 32)
    }

    /// Builds the wire-standard global configuration plaintext dictionary matching mesh_protocol_v5.md.
    static func buildGlobalConfigPlaintext(settings: JarvisSettings, keychain: KeychainStore) -> [String: Any] {
        [
            "provider": settings.provider.rawValue,
            "gemini_api_key": keychain.getSecret(.geminiApiKey),
            "gemini_model": settings.geminiModel,
            "thinking_level": settings.thinkingLevel.rawValue,
            "auto_escalate_strong_model": settings.autoEscalateStrongModel,
            "strong_model": settings.strongModel,
            "live_voice_mode_enabled": settings.liveVoiceModeEnabled,
            "live_voice_model": settings.liveVoiceModel,
            "open_ai_api_key": keychain.getSecret(.openAiApiKey),
            "open_ai_base_url": settings.openAiBaseUrl,
            "open_ai_model": settings.openAiModel,
            "voice_profile": settings.voiceProfile.rawValue,
            "voice_profile_en": settings.voiceProfileEn.rawValue,
            "voice_profile_de": settings.voiceProfileDe.rawValue,
            "persona_style": settings.personaStyle.rawValue,
            "language_mode": settings.languageMode.rawValue,
            "user_title": settings.userTitle,
            "hud_color_theme": settings.hudTheme.rawValue,
            "home_assistant_url": settings.homeAssistantUrl,
            "home_assistant_token": keychain.getSecret(.homeAssistantToken),
            "alexa_voice_monkey_token": keychain.getSecret(.alexaVoiceMonkeyToken),
            "alexa_default_device": settings.alexaDefaultDevice,
            "alexa_webhook_url": settings.alexaWebhookUrl,
            "custom_system_notes": settings.customSystemNotes,
            "max_agent_steps": JarvisSettings.clampAgentSteps(settings.maxAgentSteps),
            "cost_currency": settings.costCurrency.rawValue,
            "notes_auto_show_window": settings.notesAutoShowWindow,
            "google_client_id": settings.googleClientId,
            "google_client_secret": keychain.getSecret(.googleClientSecret),
            "google_refresh_token": keychain.getSecret(.googleRefreshToken),
            "google_account_email": settings.googleAccountEmail,
            "google_notes_drive_sync_enabled": settings.googleNotesDriveSyncEnabled,
            "google_workspace_enterprise_keep": settings.googleWorkspaceEnterpriseKeep,
            "spotify_client_id": settings.spotifyClientId,
            "spotify_refresh_token": keychain.getSecret(.spotifyRefreshToken),
            "spotify_account_name": settings.spotifyAccountName,
            "spotify_product_tier": settings.spotifyProductTier,
            "priority_devices": JarvisSettings.normalizePriorityDevices(settings.priorityDevices)
        ]
    }

    static func encryptGlobalConfig(
        meshSecret: String,
        settings: JarvisSettings,
        keychain: KeychainStore,
        updatedAtMs: Int64
    ) throws -> EncryptedGlobalConfig {
        let plaintext = buildGlobalConfigPlaintext(settings: settings, keychain: keychain)
        let enc = try encryptBundle(ephemeralKeyUrlSafeB64: meshSecret, payload: plaintext)
        return EncryptedGlobalConfig(updatedAtMs: updatedAtMs, iv: enc.iv, ciphertext: enc.ciphertext)
    }

    static func decryptGlobalConfig(
        meshSecret: String,
        config: EncryptedGlobalConfig
    ) throws -> [String: Any] {
        try decryptBundle(
            ephemeralKeyUrlSafeB64: meshSecret,
            ivB64: config.iv,
            ciphertextB64: config.ciphertext
        )
    }

    /// Lowercase SHA-256 hex digest using native CryptoKit (used for clipboard auto-sync loop prevention).
    static func sha256Hex(_ text: String) -> String {
        let digest = SHA256.hash(data: Data(text.utf8))
        return digest.map { String(format: "%02x", $0) }.joined()
    }

    /// Encrypts the rolling 8-turn cross-device conversation continuity tail with AES-256-GCM under `meshSecret`.
    static func encryptConversationTail(
        meshSecret: String,
        turns: [MeshConversationTurn],
        updatedAtMs: Int64
    ) throws -> EncryptedConversationTail {
        let trimmed = Array(turns.suffix(8)).map { $0.toWireDict() }
        let enc = try encryptBundle(ephemeralKeyUrlSafeB64: meshSecret, payload: ["turns": trimmed])
        return EncryptedConversationTail(updatedAtMs: updatedAtMs, iv: enc.iv, ciphertext: enc.ciphertext)
    }

    /// Decrypts `EncryptedConversationTail` (tolerating either `{"turns": [...]}` or a top-level JSON array `[...]`).
    static func decryptConversationTail(
        meshSecret: String,
        tail: EncryptedConversationTail
    ) throws -> [MeshConversationTurn] {
        guard let keyData = decodeBase64Url(meshSecret), keyData.count == 32,
              let ivData = decodeBase64Url(tail.iv),
              let ctAndTag = decodeBase64Url(tail.ciphertext), ctAndTag.count > 16 else {
            throw NSError(domain: "JarvisCrypto", code: 3, userInfo: [NSLocalizedDescriptionKey: "Malformed encrypted conversation tail."])
        }
        let ct = ctAndTag.prefix(ctAndTag.count - 16)
        let tag = ctAndTag.suffix(16)
        let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: ivData), ciphertext: ct, tag: tag)
        let plain = try AES.GCM.open(box, using: SymmetricKey(data: keyData))
        let obj = try JSONSerialization.jsonObject(with: plain)
        let rawTurns: [[String: Any]]
        if let dict = obj as? [String: Any], let arr = dict["turns"] as? [[String: Any]] {
            rawTurns = arr
        } else if let arr = obj as? [[String: Any]] {
            rawTurns = arr
        } else {
            rawTurns = []
        }
        return rawTurns.compactMap { MeshConversationTurn.fromWireDict($0) }
    }

    static func encryptBundle(ephemeralKeyUrlSafeB64: String, payload: [String: Any]) throws -> (iv: String, ciphertext: String) {
        guard let keyData = decodeBase64Url(ephemeralKeyUrlSafeB64), keyData.count == 32 else {
            throw NSError(domain: "JarvisCrypto", code: 1, userInfo: [NSLocalizedDescriptionKey: "Invalid AES-256 key."])
        }
        let plain = try JSONSerialization.data(withJSONObject: payload, options: [])
        let symKey = SymmetricKey(data: keyData)
        let nonce = AES.GCM.Nonce()
        let sealed = try AES.GCM.seal(plain, using: symKey, nonce: nonce)
        var combinedCipherAndTag = Data(sealed.ciphertext)
        combinedCipherAndTag.append(sealed.tag)
        let ivStr = encodeBase64Url(Data(nonce))
        let ctStr = encodeBase64Url(combinedCipherAndTag)
        return (ivStr, ctStr)
    }

    static func decryptBundle(ephemeralKeyUrlSafeB64: String, ivB64: String, ciphertextB64: String) throws -> [String: Any] {
        guard let keyData = decodeBase64Url(ephemeralKeyUrlSafeB64), keyData.count == 32,
              let ivData = decodeBase64Url(ivB64),
              let ctAndTag = decodeBase64Url(ciphertextB64), ctAndTag.count > 16 else {
            throw NSError(domain: "JarvisCrypto", code: 2, userInfo: [NSLocalizedDescriptionKey: "Malformed encrypted bundle."])
        }
        let ct = ctAndTag.prefix(ctAndTag.count - 16)
        let tag = ctAndTag.suffix(16)
        let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: ivData), ciphertext: ct, tag: tag)
        let plain = try AES.GCM.open(box, using: SymmetricKey(data: keyData))
        return (try JSONSerialization.jsonObject(with: plain) as? [String: Any]) ?? [:]
    }

    static func encodeBase64Url(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    static func decodeBase64Url(_ str: String) -> Data? {
        var s = str.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        let rem = s.count % 4
        if rem > 0 { s += String(repeating: "=", count: 4 - rem) }
        return Data(base64Encoded: s)
    }

    static func sanitizeFilename(_ raw: String) -> String {
        let lastSlash = raw.split(whereSeparator: { $0 == "/" || $0 == "\\" }).last.map(String.init) ?? ""
        let trimmed = lastSlash.trimmingCharacters(in: .whitespacesAndNewlines)
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "._-"))
        let cleaned = String(trimmed.unicodeScalars.map { allowed.contains($0) ? Character($0) : "_" })
        let nonEmpty = cleaned.isEmpty ? "jarvis_beam.bin" : cleaned
        return String(nonEmpty.prefix(120))
    }
}
