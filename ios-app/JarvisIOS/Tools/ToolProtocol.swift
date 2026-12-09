import Foundation

struct ToolExecutionOutput: Sendable {
    let success: Bool
    let message: String

    static func ok(_ msg: String) -> ToolExecutionOutput { ToolExecutionOutput(success: true, message: msg) }
    static func fail(_ msg: String) -> ToolExecutionOutput { ToolExecutionOutput(success: false, message: msg) }
}

final class ToolRuntimeContext: @unchecked Sendable {
    let keychain: KeychainStore
    let store: JarvisStore
    let settingsProvider: () -> JarvisSettings
    let geminiFactory: () -> GeminiClient
    let pcBaseUrlProvider: () -> String
    let sharedImageProvider: () -> Data?
    let onReminderChanged: () -> Void
    let meshRelayHandler: (String, String, [String: Any]) async -> (Bool, String)
    let meshRenameHandler: (String, String?, DeviceType?) async -> (Bool, String)
    let onlineDeviceIdsProvider: () -> Set<String>
    let intercomHandler: (String, String) async -> (Bool, String)
    let mediaHandoffHandler: (String, String?, Bool) async -> (Bool, String)
    let beamImageHandler: (String, String) async -> (Bool, String)
    let isLiveVoice: Bool
    let remoteSessionHandler: (String, String?) async -> (Bool, String)
    let onEndConversationRequested: @Sendable () -> Void
    let lastAssistantReplyProvider: @Sendable () -> String
    let imageCanvasStore: ImageCanvasStore?
    let webAppStore: WebAppWindowStore?
    let meshPriorityHandler: (String, String?, DeviceType?) async -> (Bool, String)

    init(
        keychain: KeychainStore,
        store: JarvisStore,
        settingsProvider: @escaping () -> JarvisSettings,
        geminiFactory: @escaping () -> GeminiClient,
        pcBaseUrlProvider: @escaping () -> String,
        sharedImageProvider: @escaping () -> Data?,
        onReminderChanged: @escaping () -> Void,
        meshRelayHandler: @escaping (String, String, [String: Any]) async -> (Bool, String) = { _, _, _ in
            (false, "Mesh client unavailable.")
        },
        meshRenameHandler: @escaping (String, String?, DeviceType?) async -> (Bool, String) = { _, _, _ in
            (false, "Mesh rename unavailable.")
        },
        onlineDeviceIdsProvider: @escaping () -> Set<String> = { [] },
        intercomHandler: @escaping (String, String) async -> (Bool, String) = { _, _ in
            (false, "Mesh intercom unavailable.")
        },
        mediaHandoffHandler: @escaping (String, String?, Bool) async -> (Bool, String) = { _, _, _ in
            (false, "Mesh media handoff unavailable.")
        },
        beamImageHandler: @escaping (String, String) async -> (Bool, String) = { _, _ in
            (false, "No image loaded to beam.")
        },
        isLiveVoice: Bool = false,
        remoteSessionHandler: @escaping (String, String?) async -> (Bool, String) = { _, _ in
            (false, "Remote control session unavailable.")
        },
        onEndConversationRequested: @escaping @Sendable () -> Void = {},
        lastAssistantReplyProvider: @escaping @Sendable () -> String = { "" },
        imageCanvasStore: ImageCanvasStore? = nil,
        webAppStore: WebAppWindowStore? = nil,
        meshPriorityHandler: @escaping (String, String?, DeviceType?) async -> (Bool, String) = { _, _, _ in
            (false, "Mesh priority control unavailable.")
        }
    ) {
        self.keychain = keychain
        self.store = store
        self.settingsProvider = settingsProvider
        self.geminiFactory = geminiFactory
        self.pcBaseUrlProvider = pcBaseUrlProvider
        self.sharedImageProvider = sharedImageProvider
        self.onReminderChanged = onReminderChanged
        self.meshRelayHandler = meshRelayHandler
        self.meshRenameHandler = meshRenameHandler
        self.onlineDeviceIdsProvider = onlineDeviceIdsProvider
        self.intercomHandler = intercomHandler
        self.mediaHandoffHandler = mediaHandoffHandler
        self.beamImageHandler = beamImageHandler
        self.isLiveVoice = isLiveVoice
        self.remoteSessionHandler = remoteSessionHandler
        self.onEndConversationRequested = onEndConversationRequested
        self.lastAssistantReplyProvider = lastAssistantReplyProvider
        self.imageCanvasStore = imageCanvasStore
        self.webAppStore = webAppStore
        self.meshPriorityHandler = meshPriorityHandler
    }
}

protocol JarvisTool: Sendable {
    var spec: ToolSpec { get }
    func confirmationSummary(args: [String: Any]) -> String
    func requiresConfirmation(args: [String: Any], safetyMode: SafetyMode) -> (Bool, String)
    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput
}

extension JarvisTool {
    func confirmationSummary(args: [String: Any]) -> String {
        "execute \(spec.name)"
    }

    func requiresConfirmation(args: [String: Any], safetyMode: SafetyMode) -> (Bool, String) {
        switch safetyMode {
        case .autonomous:
            return spec.riskLevel == .critical ? (true, confirmationSummary(args: args)) : (false, "")
        case .balanced:
            return spec.riskLevel != .safe ? (true, confirmationSummary(args: args)) : (false, "")
        case .strict:
            return spec.riskLevel != .safe ? (true, confirmationSummary(args: args)) : (false, "")
        }
    }
}

final class ToolRegistry: @unchecked Sendable {
    private let tools: [String: any JarvisTool]
    private let order: [String]
    private let keychain: KeychainStore
    private let settingsProvider: () -> JarvisSettings

    init(list: [any JarvisTool], keychain: KeychainStore, settingsProvider: @escaping () -> JarvisSettings) {
        var map: [String: any JarvisTool] = [:]
        var names: [String] = []
        for t in list {
            map[t.spec.name] = t
            names.append(t.spec.name)
        }
        self.tools = map
        self.order = names
        self.keychain = keychain
        self.settingsProvider = settingsProvider
    }

    var isPcLinked: Bool {
        let s = settingsProvider()
        let hasToken = !keychain.getSecret(.pcBridgeToken).isEmpty
        let hasUrlOrMesh = !s.pcBridgeUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            || !s.meshId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        return hasToken && hasUrlOrMesh
    }

    var isGoogleWorkspaceConnected: Bool {
        let s = settingsProvider()
        return !s.googleClientId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && !keychain.getSecret(.googleRefreshToken).trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var isSpotifyConnected: Bool {
        let s = settingsProvider()
        return !s.spotifyClientId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && !keychain.getSecret(.spotifyRefreshToken).trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var totalToolCount: Int {
        order.count
    }

    func allToolNames() -> [String] {
        order
    }

    func activeSpecs() -> [ToolSpec] {
        let linked = isPcLinked
        let googleReady = isGoogleWorkspaceConnected
        let spotifyReady = isSpotifyConnected
        return order.compactMap { (name: String) -> ToolSpec? in
            if name == "pc_bridge_action" && !linked { return nil }
            if name.hasPrefix("google_") && !googleReady { return nil }
            if name.hasPrefix("spotify_") && !spotifyReady { return nil }
            return tools[name]?.spec
        }
    }

    func tool(named name: String) -> (any JarvisTool)? {
        tools[name]
    }
}
