import Foundation
import Security

enum SecretKey: String, CaseIterable, Sendable {
    case geminiApiKey = "gemini_api_key"
    case openAiApiKey = "openai_api_key"
    case pcBridgeToken = "pc_bridge_token"
    case homeAssistantToken = "home_assistant_token"
    case alexaVoiceMonkeyToken = "alexa_voice_monkey_token"
    case meshSecret = "mesh_secret"
    case deviceId = "mesh_device_id"
    case googleClientSecret = "google_client_secret"
    case googleRefreshToken = "google_refresh_token"
    case spotifyRefreshToken = "spotify_refresh_token"
}

/// Hardware-backed iOS/iPadOS Keychain secret storage + non-secret JSON settings persistence.
final class KeychainStore: @unchecked Sendable {
    static let serviceName = "com.jarvis.assistant.ios.secrets"

    private let settingsKey = "jarvis_ios_settings_v1"
    private let defaults: UserDefaults
    private let keychainService: String
    private let lock = NSLock()
    private var cachedSettings: JarvisSettings?

    init(defaults: UserDefaults = .standard, serviceName: String = KeychainStore.serviceName) {
        self.defaults = defaults
        self.keychainService = serviceName
    }

    static func randomBytes(count: Int) -> Data {
        var bytes = [UInt8](repeating: 0, count: max(1, count))
        let status = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        if status != errSecSuccess {
            var rng = SystemRandomNumberGenerator()
            for i in 0..<bytes.count {
                bytes[i] = UInt8.random(in: 0...255, using: &rng)
            }
        }
        return Data(bytes)
    }

    static func randomHex(byteCount: Int) -> String {
        randomBytes(count: byteCount).map { String(format: "%02x", $0) }.joined()
    }

    static func randomBase64Url(byteCount: Int) -> String {
        randomBytes(count: byteCount).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    func loadSettings() -> JarvisSettings {
        lock.lock()
        defer { lock.unlock() }
        if let cached = cachedSettings {
            return cached
        }
        guard let data = defaults.data(forKey: settingsKey),
              let decoded = try? JSONDecoder().decode(JarvisSettings.self, from: data) else {
            let fresh = JarvisSettings()
            cachedSettings = fresh
            return fresh
        }
        cachedSettings = decoded
        return decoded
    }

    func saveSettings(_ settings: JarvisSettings) {
        lock.lock()
        defer { lock.unlock() }
        cachedSettings = settings
        if let data = try? JSONEncoder().encode(settings) {
            defaults.set(data, forKey: settingsKey)
        }
    }

    @discardableResult
    func updateSettings(_ mutate: (inout JarvisSettings) -> Void) -> JarvisSettings {
        lock.lock()
        var current: JarvisSettings
        if let cached = cachedSettings {
            current = cached
        } else if let data = defaults.data(forKey: settingsKey),
                  let decoded = try? JSONDecoder().decode(JarvisSettings.self, from: data) {
            current = decoded
        } else {
            current = JarvisSettings()
        }
        mutate(&current)
        cachedSettings = current
        if let data = try? JSONEncoder().encode(current) {
            defaults.set(data, forKey: settingsKey)
        }
        lock.unlock()
        return current
    }

    /// Ensures this install always has a stable persistent `deviceId` (`dev_<12 hex>`),
    /// sanitized default `deviceName`, and auto-detected `deviceType` (`tablet` on iPad, `phone` on iPhone).
    @discardableResult
    func ensureSelfIdentity(
        detectedType: DeviceType? = nil,
        detectedName: String? = nil
    ) -> JarvisSettings {
        let keychainDevId = getSecret(.deviceId).trimmingCharacters(in: .whitespacesAndNewlines)
        let current = loadSettings()

        let resolvedDeviceId: String
        let isFreshIdentity: Bool
        if !keychainDevId.isEmpty {
            resolvedDeviceId = keychainDevId
            isFreshIdentity = current.deviceId.isEmpty
        } else if !current.deviceId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            resolvedDeviceId = current.deviceId.trimmingCharacters(in: .whitespacesAndNewlines)
            setSecret(.deviceId, value: resolvedDeviceId)
            isFreshIdentity = false
        } else {
            resolvedDeviceId = "dev_\(Self.randomHex(byteCount: 6))"
            setSecret(.deviceId, value: resolvedDeviceId)
            isFreshIdentity = true
        }

        let fallbackType = detectedType ?? DeviceType.detectAppleDeviceTypeNonIsolated()
        let cleanedName = (detectedName ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "\n", with: " ")

        return updateSettings { cfg in
            cfg.deviceId = resolvedDeviceId
            if isFreshIdentity, let dt = detectedType {
                cfg.deviceType = dt
            }
            if cfg.deviceName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                if !cleanedName.isEmpty {
                    cfg.deviceName = String(cleanedName.prefix(48))
                } else {
                    cfg.deviceName = (isFreshIdentity ? fallbackType : cfg.deviceType) == .tablet ? "Apple Tablet" : "Apple Phone"
                }
            }
        }
    }

    /// Ensures a `meshId` (`mesh_<12 hex>`), 32-byte URL-safe base64 `meshSecret`, and `meshToken`
    /// exist before hosting an on-demand QR bootstrap or publishing encrypted global config.
    @discardableResult
    func ensureMeshCredentials() -> (meshId: String, meshSecret: String, meshToken: String) {
        _ = ensureSelfIdentity()
        var s = loadSettings()
        if s.meshId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            let newMeshId = "mesh_\(Self.randomHex(byteCount: 6))"
            s = updateSettings { $0.meshId = newMeshId }
        }
        var secret = getSecret(.meshSecret).trimmingCharacters(in: .whitespacesAndNewlines)
        if secret.isEmpty {
            secret = Self.randomBase64Url(byteCount: 32)
            setSecret(.meshSecret, value: secret)
        }
        var token = getSecret(.pcBridgeToken).trimmingCharacters(in: .whitespacesAndNewlines)
        if token.isEmpty {
            token = Self.randomBase64Url(byteCount: 24)
            setSecret(.pcBridgeToken, value: token)
        }
        return (s.meshId, secret, token)
    }

    func getSecret(_ key: SecretKey) -> String {
        lock.lock()
        defer { lock.unlock() }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: key.rawValue,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status == errSecSuccess, let data = result as? Data,
              let value = String(data: data, encoding: .utf8) else {
            return ""
        }
        return value
    }

    func setSecret(_ key: SecretKey, value: String) {
        lock.lock()
        defer { lock.unlock() }
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let baseQuery: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: key.rawValue
        ]
        SecItemDelete(baseQuery as CFDictionary)
        guard !trimmed.isEmpty, let data = trimmed.data(using: .utf8) else { return }
        var insertQuery = baseQuery
        insertQuery[kSecValueData as String] = data
        insertQuery[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemAdd(insertQuery as CFDictionary, nil)
    }

    func hasActiveApiKey(for settings: JarvisSettings) -> Bool {
        switch settings.provider {
        case .gemini:
            return !getSecret(.geminiApiKey).isEmpty
        case .openAiCompatible:
            let base = settings.openAiBaseUrl.lowercased()
            let isLocal = base.contains("localhost") || base.contains("127.0.0.1") || base.contains("192.168.") || base.contains("10.")
            return !base.isEmpty && (!getSecret(.openAiApiKey).isEmpty || isLocal)
        }
    }
}
