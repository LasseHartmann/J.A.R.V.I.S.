import Foundation
import Security

enum SecretKey: String, CaseIterable {
    case geminiApiKey = "gemini_api_key"
    case openAiApiKey = "openai_api_key"
    case pcBridgeToken = "pc_bridge_token"
    case homeAssistantToken = "home_assistant_token"
    case alexaVoiceMonkeyToken = "alexa_voice_monkey_token"
}

/// Hardware-backed iOS/iPadOS Keychain secret storage + non-secret JSON settings persistence.
final class KeychainStore: @unchecked Sendable {
    static let serviceName = "com.jarvis.assistant.ios.secrets"

    private let settingsKey = "jarvis_ios_settings_v1"
    private let defaults: UserDefaults
    private let lock = NSLock()
    private var cachedSettings: JarvisSettings?

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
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

    func getSecret(_ key: SecretKey) -> String {
        lock.lock()
        defer { lock.unlock() }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: Self.serviceName,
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
            kSecAttrService as String: Self.serviceName,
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
