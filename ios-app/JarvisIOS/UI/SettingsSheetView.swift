import SwiftUI
import UIKit

/// Native pure-dark Settings console for standalone iOS/iPadOS setup and Unified N-Device Mesh management.
struct SettingsSheetView: View {
    @ObservedObject var orchestrator: JarvisOrchestrator
    @Environment(\.dismiss) private var dismiss

    @State private var geminiKeyDraft: String = ""
    @State private var openAiKeyDraft: String = ""
    @State private var haTokenDraft: String = ""
    @State private var alexaTokenDraft: String = ""
    @State private var googleClientSecretDraft: String = ""
    @State private var showGoogleSetupGuide = false
    @State private var showSpotifySetupGuide = false
    @State private var showQrScanner = false
    @State private var showAddDeviceQr = false
    @State private var showNotesBrowser = false
    @State private var showAbout = false
    @State private var editingDevice: MeshDeviceRecord? = nil
    @State private var syncKeysOnScan = true

    private var accent: Color { orchestrator.settings.hudTheme.primaryColor }

    private var peerDevices: [MeshDeviceRecord] {
        let selfId = orchestrator.settings.deviceId
        return orchestrator.meshDevices.filter { $0.deviceId != selfId && !$0.revoked }
    }

    private func isPriorityDevice(_ deviceId: String, type: DeviceType) -> Bool {
        guard !deviceId.isEmpty else { return false }
        let map = JarvisSettings.normalizePriorityDevices(orchestrator.settings.priorityDevices)
        return map[type.rawValue] == deviceId
    }

    private var isSelfPriority: Bool {
        isPriorityDevice(orchestrator.settings.deviceId, type: orchestrator.settings.deviceType)
    }

    var body: some View {
        NavigationStack {
            List {
                // 0. Device-Local Master Power Switch (v6.2.1)
                Section {
                    Toggle(isOn: masterPowerBinding) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("J.A.R.V.I.S. Master Power")
                                .font(.body.weight(.semibold))
                            Text(
                                orchestrator.settings.jarvisEnabled
                                    ? "Active on this device"
                                    : "Off — mic, wake phrase & floating windows stopped"
                            )
                            .font(.caption2)
                            .foregroundStyle(
                                orchestrator.settings.jarvisEnabled
                                    ? Color(red: 0.20, green: 0.83, blue: 0.60)
                                    : Color(red: 0.94, green: 0.36, blue: 0.36)
                            )
                        }
                    }
                    .tint(Color(red: 0.20, green: 0.83, blue: 0.60))
                } footer: {
                    Text("Device-local only — turning J.A.R.V.I.S. off here never turns off other devices in your mesh.")
                }

                // 1. Unified N-Device Mesh Manager
                Section {
                    // Pinned "This Device" card
                    VStack(alignment: .leading, spacing: 10) {
                        HStack(spacing: 10) {
                            Image(systemName: orchestrator.settings.deviceType.symbolName)
                                .font(.title3)
                                .foregroundStyle(accent)
                                .frame(width: 28)

                            VStack(alignment: .leading, spacing: 2) {
                                HStack(spacing: 6) {
                                    Text("This Device")
                                        .font(.caption.weight(.semibold))
                                        .foregroundStyle(.black)
                                        .padding(.horizontal, 7)
                                        .padding(.vertical, 2)
                                        .background(accent, in: Capsule())
                                    Text(orchestrator.pcLink.currentSelfPlatform().uppercased())
                                        .font(.caption2.weight(.medium))
                                        .foregroundStyle(.secondary)
                                    if isPriorityDevice(orchestrator.settings.deviceId, type: orchestrator.settings.deviceType) {
                                        HStack(spacing: 3) {
                                            Image(systemName: "star.fill")
                                                .font(.system(size: 8, weight: .bold))
                                            Text("PRIORITY")
                                                .font(.system(size: 9, weight: .bold))
                                        }
                                        .foregroundStyle(.black)
                                        .padding(.horizontal, 6)
                                        .padding(.vertical, 2)
                                        .background(Color.orange, in: Capsule())
                                    }
                                }
                                if !orchestrator.settings.deviceId.isEmpty {
                                    Text(orchestrator.settings.deviceId)
                                        .font(.caption2.monospaced())
                                        .foregroundStyle(.secondary)
                                }
                            }
                            Spacer()
                            Circle()
                                .fill(Color.green)
                                .frame(width: 8, height: 8)
                        }

                        TextField("Device Name", text: binding(\.deviceName))
                            .textInputAutocapitalization(.words)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 7)
                            .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 8))

                        Picker("Device Type", selection: binding(\.deviceType)) {
                            ForEach(DeviceType.allCases) { dt in
                                Label(dt.displayName, systemImage: dt.symbolName).tag(dt)
                            }
                        }

                        if !orchestrator.settings.deviceId.isEmpty {
                            Button {
                                let (_, msg) = orchestrator.pcLink.setPriorityDevice(
                                    deviceId: orchestrator.settings.deviceId,
                                    category: orchestrator.settings.deviceType,
                                    enabled: !isSelfPriority
                                )
                                orchestrator.refreshMeshDevices()
                                orchestrator.showToast(msg)
                            } label: {
                                Label(
                                    isSelfPriority
                                        ? "Remove Priority \(orchestrator.settings.deviceType.displayName)"
                                        : "Set as Priority \(orchestrator.settings.deviceType.displayName)",
                                    systemImage: isSelfPriority ? "star.slash.fill" : "star.fill"
                                )
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(isSelfPriority ? Color.orange : accent)
                            }
                            .buttonStyle(.borderless)
                        }
                    }
                    .padding(.vertical, 4)

                    Toggle("Live Clipboard Auto-Sync (Off by default)", isOn: binding(\.liveClipboardAutoSync)).tint(accent)
                    Text("Opt-in foreground clipboard sync with SHA-256 loop guard. Off by default for privacy.")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                    Toggle("Conversation Continuity (Follow Me)", isOn: binding(\.conversationContinuityEnabled)).tint(accent)

                    Button {
                        Task { @MainActor in
                            let (_, msg) = await orchestrator.pcLink.pushClipboardToMeshManual()
                            orchestrator.showToast(msg)
                        }
                    } label: {
                        Label("Push Clipboard to Mesh", systemImage: "doc.on.clipboard")
                            .foregroundStyle(accent)
                    }

                    Button {
                        Task { @MainActor in
                            let (_, msg) = await orchestrator.pcLink.pullClipboardFromPeerManual()
                            orchestrator.showToast(msg)
                        }
                    } label: {
                        Label("Pull Clipboard from PC", systemImage: "arrow.down.doc")
                            .foregroundStyle(accent)
                    }

                    // Registered Peer Devices (tap ANY online or offline device to edit remotely)
                    if peerDevices.isEmpty {
                        HStack(spacing: 10) {
                            Image(systemName: "network")
                                .foregroundStyle(.secondary)
                            Text("Standalone mode — add or scan a Mesh QR to link Windows, Android, or Apple devices.")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    } else {
                        ForEach(peerDevices) { dev in
                            Button {
                                editingDevice = dev
                            } label: {
                                HStack(spacing: 12) {
                                    Circle()
                                        .fill(dev.online ? Color.green : Color.gray.opacity(0.55))
                                        .frame(width: 8, height: 8)

                                    Image(systemName: dev.deviceType.symbolName)
                                        .font(.body)
                                        .foregroundStyle(dev.online ? accent : .secondary)
                                        .frame(width: 24)

                                    VStack(alignment: .leading, spacing: 2) {
                                        HStack(spacing: 6) {
                                            Text(dev.displayName)
                                                .font(.subheadline.weight(.medium))
                                                .foregroundStyle(.primary)
                                            if isPriorityDevice(dev.deviceId, type: dev.deviceType) {
                                                HStack(spacing: 3) {
                                                    Image(systemName: "star.fill")
                                                        .font(.system(size: 8, weight: .bold))
                                                    Text("PRIORITY")
                                                        .font(.system(size: 9, weight: .bold))
                                                }
                                                .foregroundStyle(.black)
                                                .padding(.horizontal, 6)
                                                .padding(.vertical, 1.5)
                                                .background(Color.orange, in: Capsule())
                                            }
                                        }
                                        HStack(spacing: 6) {
                                            Text(dev.deviceType.displayName)
                                                .font(.caption2.weight(.semibold))
                                                .foregroundStyle(accent.opacity(0.9))
                                                .padding(.horizontal, 6)
                                                .padding(.vertical, 1)
                                                .background(accent.opacity(0.14), in: Capsule())
                                            Text(dev.platformDisplayName)
                                                .font(.caption2)
                                                .foregroundStyle(.secondary)
                                            if dev.batteryPct >= 0 {
                                                Text("· \(dev.batteryPct)%\(dev.charging ? "⚡" : "")")
                                                    .font(.caption2)
                                                    .foregroundStyle(.secondary)
                                            }
                                        }
                                    }

                                    Spacer()

                                    Text(dev.online ? "Online" : "Offline")
                                        .font(.caption2.weight(.medium))
                                        .foregroundStyle(dev.online ? Color.green : Color.secondary)

                                    Image(systemName: "chevron.right")
                                        .font(.caption2)
                                        .foregroundStyle(.tertiary)
                                }
                                .padding(.vertical, 2)
                            }
                            .buttonStyle(.plain)
                        }
                    }

                    // Add Device (Show QR) + Scan Mesh QR
                    Button {
                        showAddDeviceQr = true
                    } label: {
                        Label("Add Device (Show QR)", systemImage: "qrcode")
                            .foregroundStyle(accent)
                            .fontWeight(.medium)
                    }

                    Button {
                        showQrScanner = true
                    } label: {
                        Label("Scan Mesh QR", systemImage: "qrcode.viewfinder")
                            .foregroundStyle(accent)
                    }

                    Toggle("Sync keys & memories on QR scan", isOn: $syncKeysOnScan).tint(accent)

                    if orchestrator.registry.isPcLinked || !peerDevices.isEmpty {
                        Button("Reconnect Mesh Hosts") {
                            orchestrator.pcLink.reconnectNow()
                            orchestrator.showToast("Reconnecting mesh hosts...")
                        }
                        Button("Leave Mesh (Return to Standalone)", role: .destructive) {
                            orchestrator.pcLink.leaveMesh()
                            orchestrator.refreshMeshDevices()
                            orchestrator.showToast("Left mesh — running standalone.")
                        }
                    }

                    TextField("Fallback Host / Tailscale URL", text: binding(\.pcBridgeUrl))
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                } header: {
                    HStack {
                        Text("Mesh Devices")
                        Spacer()
                        if !orchestrator.settings.meshId.isEmpty {
                            Text(orchestrator.settings.meshId)
                                .font(.caption2.monospaced())
                                .foregroundStyle(.secondary)
                        }
                    }
                }

                // 2. AI Engine & Keychain API Keys
                Section("AI Engine (Encrypted Keychain · Synced)") {
                    Picker("Provider", selection: binding(\.provider)) {
                        ForEach(AiProvider.allCases) { p in
                            Text(p.displayName).tag(p)
                        }
                    }

                    if orchestrator.settings.provider == .gemini {
                        Picker("Gemini Model", selection: binding(\.geminiModel)) {
                            ForEach(GeminiModel.allCases.filter { (m: GeminiModel) -> Bool in m != .argon }) { (m: GeminiModel) in
                                Text(m.displayName).tag(m.rawValue)
                            }
                        }

                        Picker("Thinking Speed", selection: binding(\.thinkingLevel)) {
                            ForEach(ThinkingLevel.allCases) { level in
                                Text(level.displayName).tag(level)
                            }
                        }

                        Toggle("Auto Model Switching → Neon / Carbon", isOn: binding(\.autoEscalateStrongModel))
                            .tint(accent)
                        Text("Automatically routes coding, science, scene projections, and frontier proofs to Gemini 4 Neon or Gemini 4 Carbon.")
                            .font(.caption2)
                            .foregroundStyle(.secondary)

                        Toggle("Gemini 4 Live Voice (~0.39s WebSocket · auto-fallback)", isOn: binding(\.liveVoiceModeEnabled))
                            .tint(accent)
                        if orchestrator.settings.liveVoiceModeEnabled {
                            Picker("Live Voice Model", selection: binding(\.liveVoiceModel)) {
                                ForEach(LiveVoiceModel.allCases) { lm in
                                    Text(lm.displayName).tag(lm.rawValue)
                                }
                            }
                        }
                        Text("Streams 16 kHz mic & 24 kHz neural audio directly over WebSocket with Stark DSP, instant barge-in, and zero-repeat fallback to Tier 1B.")
                            .font(.caption2)
                            .foregroundStyle(.secondary)

                        HStack {
                            SecureField(
                                orchestrator.keychain.getSecret(.geminiApiKey).isEmpty ? "Paste Gemini API key" : "Key stored in Keychain (replace)",
                                text: $geminiKeyDraft
                            )
                            Button("Save") {
                                orchestrator.keychain.setSecret(.geminiApiKey, value: geminiKeyDraft)
                                geminiKeyDraft = ""
                                orchestrator.tts.resetCachedModel()
                                orchestrator.liveClient.resetCachedModel()
                                orchestrator.voiceEngineStatus = ""
                                orchestrator.voiceEngineError = ""
                                orchestrator.notifyGlobalSecretUpdated()
                                orchestrator.showToast("Gemini key saved to Keychain.")
                            }
                            .foregroundStyle(accent)
                            .disabled(geminiKeyDraft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        }
                    } else {
                        TextField("OpenAI / Ollama Base URL", text: binding(\.openAiBaseUrl))
                            .autocorrectionDisabled()
                            .textInputAutocapitalization(.never)
                        TextField("Model ID", text: binding(\.openAiModel))
                            .autocorrectionDisabled()
                            .textInputAutocapitalization(.never)

                        HStack(spacing: 10) {
                            Button {
                                orchestrator.updateSettings { cfg in
                                    cfg.openAiBaseUrl = "https://api.groq.com/openai/v1"
                                    cfg.openAiModel = "llama-3.3-70b-versatile"
                                }
                                orchestrator.showToast("Applied Groq LPU preset.")
                            } label: {
                                Label("Groq LPU", systemImage: "bolt.fill")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(accent)
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 6)
                                    .background(accent.opacity(0.14), in: Capsule())
                            }
                            .buttonStyle(.borderless)

                            Button {
                                orchestrator.updateSettings { cfg in
                                    cfg.openAiBaseUrl = "https://api.cerebras.ai/v1"
                                    cfg.openAiModel = "llama-3.3-70b"
                                }
                                orchestrator.showToast("Applied Cerebras preset.")
                            } label: {
                                Label("Cerebras", systemImage: "cpu.fill")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(accent)
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 6)
                                    .background(accent.opacity(0.14), in: Capsule())
                            }
                            .buttonStyle(.borderless)

                            Spacer()
                        }
                        .padding(.vertical, 2)

                        HStack {
                            SecureField("API Key (optional for local Ollama)", text: $openAiKeyDraft)
                            Button("Save") {
                                orchestrator.keychain.setSecret(.openAiApiKey, value: openAiKeyDraft)
                                openAiKeyDraft = ""
                                orchestrator.notifyGlobalSecretUpdated()
                                orchestrator.showToast("API key saved.")
                            }
                            .foregroundStyle(accent)
                        }
                    }

                    VStack(alignment: .leading, spacing: 6) {
                        Stepper(value: maxAgentStepsBinding, in: JarvisSettings.minAgentSteps...JarvisSettings.maxAgentStepsLimit, step: 1) {
                            HStack {
                                Text("Max Autonomous Actions")
                                Spacer()
                                Text("\(orchestrator.settings.maxAgentSteps)")
                                    .font(.subheadline.monospacedDigit().weight(.semibold))
                                    .foregroundStyle(accent)
                            }
                        }
                        Slider(
                            value: maxAgentStepsSliderBinding,
                            in: Double(JarvisSettings.minAgentSteps)...Double(JarvisSettings.maxAgentStepsLimit),
                            step: 1.0
                        )
                        .tint(accent)
                        Text("Maximum tool-calling steps per autonomous turn (default 14, up to 50). Synced across your mesh.")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 2)
                }

                // 3. Voice, Language & HUD Finish
                Section("Voice, Language & HUD") {
                    Picker("HUD Finish", selection: binding(\.hudTheme)) {
                        ForEach(HudTheme.allCases) { t in
                            Text(t.displayName).tag(t)
                        }
                    }
                    Picker("Language", selection: binding(\.languageMode)) {
                        ForEach(LanguageMode.allCases) { l in
                            Text(l.displayName).tag(l)
                        }
                    }
                    Picker("Persona Style", selection: binding(\.personaStyle)) {
                        ForEach(PersonaStyle.allCases) { p in
                            Text(p.displayName).tag(p)
                        }
                    }
                    if orchestrator.settings.languageMode == .bilingualEnDe {
                        Picker("English Voice", selection: englishVoiceBinding) {
                            ForEach(VoiceProfile.allCases) { (v: VoiceProfile) in
                                Text(v.displayName).tag(v)
                            }
                        }
                        Picker("German Voice (Deutsch)", selection: germanVoiceBinding) {
                            ForEach(VoiceProfile.allCases) { (v: VoiceProfile) in
                                Text(v.displayName).tag(v)
                            }
                        }
                        if orchestrator.settings.hasDistinctBilingualVoices {
                            Text("Distinct EN/DE voices automatically use Neural Streaming TTS per turn so each language speaks in its chosen voice (matching voices use Gemini 4 Live).")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    } else if orchestrator.settings.languageMode == .englishOnly {
                        Picker("English Voice", selection: englishVoiceBinding) {
                            ForEach(VoiceProfile.allCases) { (v: VoiceProfile) in
                                Text(v.displayName).tag(v)
                            }
                        }
                    } else {
                        Picker("German Voice (Deutsch)", selection: germanVoiceBinding) {
                            ForEach(VoiceProfile.allCases) { (v: VoiceProfile) in
                                Text(v.displayName).tag(v)
                            }
                        }
                    }
                    TextField("Address Me As", text: binding(\.userTitle))
                    Toggle("Spoken Replies (TTS)", isOn: binding(\.ttsEnabled)).tint(accent)
                    Toggle("Neural Gemini 3.8 Voice", isOn: binding(\.neuralJarvisVoice)).tint(accent)
                    Toggle("Stark Helmet Intercom DSP", isOn: binding(\.intercomDspEnabled)).tint(accent)
                    HStack {
                        Text("Active Voice Engine")
                        Spacer()
                        Text(activeVoiceEngineLabel)
                            .font(.caption.weight(.medium))
                            .foregroundStyle(activeVoiceEngineColor)
                            .multilineTextAlignment(.trailing)
                    }
                    if !orchestrator.voiceEngineError.isEmpty {
                        Text(orchestrator.voiceEngineError)
                            .font(.caption2)
                            .foregroundStyle(.orange)
                    }
                    Toggle("Acoustic Sound Cues", isOn: binding(\.soundEffectsEnabled)).tint(accent)
                    Toggle("Continuous Follow-Up", isOn: binding(\.continuousConversation)).tint(accent)
                    Toggle("Show Live Captions", isOn: binding(\.showOverlayCaptions)).tint(accent)
                }

                // 4. Foreground Wake Phrase & Safety Rails
                Section("Wake Phrase & Security") {
                    Toggle("Foreground Wake Phrase", isOn: binding(\.foregroundWakeEnabled)).tint(accent)
                    if orchestrator.settings.foregroundWakeEnabled {
                        Picker("Wake Phrase", selection: binding(\.wakePhrase)) {
                            ForEach(WakePhrase.allCases) { w in
                                Text(w.displayName).tag(w)
                            }
                        }
                        HStack {
                            Text("Wake Mic Status")
                            Spacer()
                            Text(wakeMicStatusLabel)
                                .font(.caption.weight(.medium))
                                .foregroundStyle(
                                    orchestrator.isWakeMonitorActive
                                        ? Color.green
                                        : (orchestrator.settings.jarvisEnabled ? Color.orange : Color.secondary)
                                )
                                .multilineTextAlignment(.trailing)
                        }
                        if !orchestrator.isWakeMonitorActive {
                            Button {
                                Task { @MainActor in
                                    let micOk = await VoiceCaptureEngine.requestMicrophonePermission()
                                    let speechOk = await VoiceCaptureEngine.requestSpeechPermission()
                                    orchestrator.refreshForegroundWakeMonitor()
                                    if (!micOk || !speechOk), let settingsUrl = URL(string: UIApplication.openSettingsURLString) {
                                        await UIApplication.shared.open(settingsUrl)
                                    }
                                }
                            } label: {
                                Label("Check Mic & Speech Permissions", systemImage: "mic.badge.plus")
                                    .foregroundStyle(accent)
                            }
                        }
                    }
                    Picker("Safety Mode", selection: binding(\.safetyMode)) {
                        ForEach(SafetyMode.allCases) { m in
                            Text(m.displayName).tag(m)
                        }
                    }
                    Text("Say \"Cancel\", \"Stop\", or \"Abbrechen\" at any time to immediately halt active speech or actions.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                // 5. Google Workspace (Free), Spotify (PKCE · Mesh Synced) & Live Diagnostics
                googleWorkspaceSection
                spotifySection
                integrationsHealthSection

                // 6. Smart Home & Alexa (100% Standalone + Mesh Synced)
                Section("Home Assistant & Amazon Alexa") {
                    TextField("Home Assistant URL", text: binding(\.homeAssistantUrl))
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                    HStack {
                        SecureField(
                            orchestrator.keychain.getSecret(.homeAssistantToken).isEmpty ? "Home Assistant Token" : "HA Token stored",
                            text: $haTokenDraft
                        )
                        Button("Save") {
                            orchestrator.keychain.setSecret(.homeAssistantToken, value: haTokenDraft)
                            haTokenDraft = ""
                            orchestrator.notifyGlobalSecretUpdated()
                            orchestrator.showToast("Home Assistant token saved.")
                        }
                        .foregroundStyle(accent)
                        .disabled(haTokenDraft.isEmpty)
                    }

                    HStack {
                        SecureField(
                            orchestrator.keychain.getSecret(.alexaVoiceMonkeyToken).isEmpty ? "Voice Monkey Token" : "Alexa Token stored",
                            text: $alexaTokenDraft
                        )
                        Button("Save") {
                            orchestrator.keychain.setSecret(.alexaVoiceMonkeyToken, value: alexaTokenDraft)
                            alexaTokenDraft = ""
                            orchestrator.notifyGlobalSecretUpdated()
                            orchestrator.showToast("Alexa token saved.")
                        }
                        .foregroundStyle(accent)
                        .disabled(alexaTokenDraft.isEmpty)
                    }
                    TextField("Default Alexa Device ID", text: binding(\.alexaDefaultDevice))
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                    TextField("Custom Alexa Webhook URL", text: binding(\.alexaWebhookUrl))
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                }

                // 6. Apple Shortcuts Bridge Guide
                Section("Apple Shortcuts & Screen Vision Tip") {
                    Text("J.A.R.V.I.S. registers native Siri & Shortcuts actions automatically: \"Summon J.A.R.V.I.S.\", \"Ask J.A.R.V.I.S.\", and \"Analyze Image with J.A.R.V.I.S.\". To analyze any app screen in 1 tap, create a 2-step Shortcut in Apple Shortcuts: Take Screenshot → Analyze Image with J.A.R.V.I.S., and pin it to Control Center or your Home Screen.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                // 7. Data Overview & Smart Notes
                Section("Smart Notes, Memory & Logs") {
                    let notes = orchestrator.store.listNotes(includeArchived: false)
                    let mems = orchestrator.store.listMemories()
                    let rems = orchestrator.store.listReminders(activeOnly: true)
                    let protos = orchestrator.store.listProtocols()

                    Button {
                        showNotesBrowser = true
                    } label: {
                        HStack {
                            Label("Smart Notes", systemImage: "note.text")
                                .foregroundStyle(.primary)
                            Spacer()
                            Text("\(notes.count)")
                                .foregroundStyle(.secondary)
                            Image(systemName: "chevron.right")
                                .font(.caption2)
                                .foregroundStyle(.tertiary)
                        }
                    }
                    .buttonStyle(.plain)

                    Toggle("Auto-show Floating Note Window", isOn: binding(\.notesAutoShowWindow))
                        .tint(accent)

                    HStack {
                        Text("Memories")
                        Spacer()
                        Text("\(mems.count)").foregroundStyle(.secondary)
                    }
                    HStack {
                        Text("Active Reminders")
                        Spacer()
                        Text("\(rems.count)").foregroundStyle(.secondary)
                    }
                    HStack {
                        Text("Voice Protocols")
                        Spacer()
                        Text("\(protos.count)").foregroundStyle(.secondary)
                    }
                    Button("Clear Audit Log", role: .destructive) {
                        orchestrator.store.clearAuditLogs()
                        orchestrator.showToast("Audit log cleared.")
                    }
                }

                // 8. About J.A.R.V.I.S. & Updates
                Section("About") {
                    Button {
                        showAbout = true
                    } label: {
                        HStack(spacing: 12) {
                            Image(systemName: "info.circle.fill")
                                .foregroundStyle(accent)
                            VStack(alignment: .leading, spacing: 2) {
                                Text("About J.A.R.V.I.S.")
                                    .foregroundStyle(.primary)
                                Text(JarvisUpdateChecker.officialAcronym)
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            Text("v\(appVersionString)")
                                .font(.caption.monospaced())
                                .foregroundStyle(.secondary)
                            Image(systemName: "chevron.right")
                                .font(.caption2)
                                .foregroundStyle(.tertiary)
                        }
                    }
                    .buttonStyle(.plain)
                }
            }
            .navigationTitle("J.A.R.V.I.S. Settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }
                        .foregroundStyle(accent)
                        .fontWeight(.semibold)
                }
            }
            .onAppear {
                orchestrator.refreshMeshDevices()
            }
            .sheet(isPresented: $showQrScanner) {
                QrScannerSheetView(accent: accent) { uri in
                    Task {
                        let res = await orchestrator.pcLink.pairFromQrUri(uri, syncKeysAndMemories: syncKeysOnScan)
                        orchestrator.refreshMeshDevices()
                        switch res {
                        case .success(let msg): orchestrator.showToast(msg)
                        case .failure(let err): orchestrator.showToast(err.localizedDescription)
                        }
                    }
                }
            }
            .sheet(isPresented: $showAddDeviceQr) {
                MeshAddDeviceQrSheet(orchestrator: orchestrator)
            }
            .sheet(isPresented: $showNotesBrowser) {
                NotesBrowserSheetView(
                    orchestrator: orchestrator,
                    notesStore: orchestrator.notesWindowStore
                )
            }
            .sheet(isPresented: $showAbout) {
                AboutJarvisSheetView(orchestrator: orchestrator)
            }
            .sheet(item: $editingDevice) { device in
                MeshDeviceEditorSheet(orchestrator: orchestrator, device: device)
            }
        }
        .preferredColorScheme(.dark)
    }

    private var appVersionString: String {
        (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "6.10.0"
    }

    private var googleWorkspaceSection: some View {
        let isConnected = orchestrator.registry.isGoogleWorkspaceConnected
        let email = orchestrator.settings.googleAccountEmail.trimmingCharacters(in: .whitespacesAndNewlines)
        let hasClientId = !orchestrator.settings.googleClientId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let hasSecret = !orchestrator.keychain.getSecret(.googleClientSecret).isEmpty

        return Section {
            HStack(spacing: 10) {
                Circle()
                    .fill(isConnected ? Color.green : Color.gray.opacity(0.55))
                    .frame(width: 8, height: 8)
                VStack(alignment: .leading, spacing: 2) {
                    Text(isConnected ? (email.isEmpty ? "Connected to Google" : email) : "Not Connected")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(.primary)
                        .lineLimit(1)
                    Text("Gmail · Calendar · Drive · Docs · Sheets · Slides · Tasks · Contacts")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                Spacer()
                Text(isConnected ? "Connected" : "Free")
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(isConnected ? Color.green : accent)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background((isConnected ? Color.green : accent).opacity(0.15), in: Capsule())
            }

            TextField("Google OAuth Client ID", text: binding(\.googleClientId))
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)

            HStack {
                SecureField(
                    hasSecret ? "Google Client Secret stored (replace)" : "Google Client Secret (optional for iOS client)",
                    text: $googleClientSecretDraft
                )
                Button("Save") {
                    orchestrator.keychain.setSecret(.googleClientSecret, value: googleClientSecretDraft)
                    googleClientSecretDraft = ""
                    orchestrator.notifyGlobalSecretUpdated()
                    orchestrator.showToast("Google Client Secret saved to Keychain.")
                }
                .foregroundStyle(accent)
                .disabled(googleClientSecretDraft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }

            Button {
                Task { @MainActor in
                    await orchestrator.connectGoogleWorkspace()
                }
            } label: {
                HStack {
                    Label(
                        isConnected ? "Reconnect Google Workspace" : "Connect Google Workspace",
                        systemImage: isConnected ? "arrow.triangle.2.circlepath" : "person.crop.circle.badge.checkmark"
                    )
                    .foregroundStyle(accent)
                    .fontWeight(.medium)
                    Spacer()
                    if orchestrator.isConnectingGoogle {
                        ProgressView()
                            .tint(accent)
                    }
                }
            }
            .disabled(!hasClientId || orchestrator.isConnectingGoogle)

            if isConnected {
                Button("Disconnect Google Workspace", role: .destructive) {
                    orchestrator.disconnectGoogleWorkspace()
                }
            }

            Toggle("Google Drive Notes Sync", isOn: binding(\.googleNotesDriveSyncEnabled))
                .tint(accent)

            if isConnected {
                Button {
                    Task { @MainActor in
                        await orchestrator.syncGoogleDriveNotesNow()
                    }
                } label: {
                    HStack {
                        Label("Sync Notes Now", systemImage: "arrow.triangle.2.circlepath.icloud")
                            .foregroundStyle(accent)
                        Spacer()
                        if orchestrator.isSyncingDriveNotes {
                            ProgressView()
                                .tint(accent)
                        }
                    }
                }
                .disabled(orchestrator.isSyncingDriveNotes)

                if !orchestrator.googleDriveLastSyncSummary.isEmpty {
                    Text(orchestrator.googleDriveLastSyncSummary)
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            }

            Toggle("Workspace Enterprise Keep API", isOn: binding(\.googleWorkspaceEnterpriseKeep))
                .tint(accent)
            Text("Off by default — Google restricts the direct Keep API to Workspace Enterprise domains. Personal accounts automatically use Bidirectional Google Drive Notes Sync ('J.A.R.V.I.S. Notes') and the 1-tap Keep export button.")
                .font(.caption2)
                .foregroundStyle(.secondary)

            DisclosureGroup("Free Setup Guide", isExpanded: $showGoogleSetupGuide) {
                VStack(alignment: .leading, spacing: 6) {
                    Text("Mesh Auto-Sync: If you already connected Google Workspace on J.A.R.V.I.S. for Windows or Android in your mesh, your encrypted tokens sync here automatically — zero re-login needed.")
                    Text("1. Open console.cloud.google.com (free) and create a project.")
                    Text("2. Enable Gmail, Calendar, Drive, Docs, Sheets, Slides, Tasks, and People APIs.")
                    Text("3. Create an OAuth Client ID (iOS client needs no secret; Desktop/Web clients use redirect URI jarvis://oauth/google), paste it above, and tap Connect.")
                }
                .font(.caption2)
                .foregroundStyle(.secondary)
                .padding(.vertical, 4)
            }
        } header: {
            Text("Google Workspace (Free)")
        }
    }

    private var spotifySection: some View {
        let isConnected = orchestrator.registry.isSpotifyConnected
        let account = orchestrator.settings.spotifyAccountName.trimmingCharacters(in: .whitespacesAndNewlines)
        let tier = orchestrator.settings.spotifyProductTier.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let isPremium = tier == "premium"
        let hasClientId = !orchestrator.settings.spotifyClientId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let spotifyGreen = Color(red: 0.11, green: 0.73, blue: 0.33)
        let spotifyBadgeColor = (isPremium || tier.isEmpty) ? spotifyGreen : accent

        return Section {
            HStack(spacing: 10) {
                Circle()
                    .fill(isConnected ? spotifyGreen : Color.gray.opacity(0.55))
                    .frame(width: 8, height: 8)
                VStack(alignment: .leading, spacing: 2) {
                    Text(isConnected ? (account.isEmpty ? "Connected to Spotify" : account) : "Not Connected")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(.primary)
                        .lineLimit(1)
                    Text("Playback · Spotify Connect · Playlists · Liked Songs · PKCE")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                Spacer()
                if isConnected {
                    Text(tier.isEmpty ? "Connected" : (isPremium ? "Premium" : "Free"))
                        .font(.caption2.weight(.semibold))
                        .foregroundStyle(spotifyBadgeColor)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 3)
                        .background(spotifyBadgeColor.opacity(0.16), in: Capsule())
                } else {
                    Text("PKCE")
                        .font(.caption2.weight(.semibold))
                        .foregroundStyle(.secondary)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 3)
                        .background(Color.white.opacity(0.08), in: Capsule())
                }
            }

            TextField("Spotify Client ID (No Secret Needed)", text: binding(\.spotifyClientId))
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)

            Button {
                Task { @MainActor in
                    await orchestrator.connectSpotify()
                }
            } label: {
                HStack {
                    Label(
                        isConnected ? "Reconnect Spotify" : "Connect Spotify",
                        systemImage: isConnected ? "arrow.triangle.2.circlepath" : "music.note.list"
                    )
                    .foregroundStyle(accent)
                    .fontWeight(.medium)
                    Spacer()
                    if orchestrator.isConnectingSpotify {
                        ProgressView()
                            .tint(accent)
                    }
                }
            }
            .disabled(!hasClientId || orchestrator.isConnectingSpotify)

            if isConnected {
                Button("Disconnect Spotify", role: .destructive) {
                    orchestrator.disconnectSpotify()
                }
            }

            DisclosureGroup("Free Setup Guide", isExpanded: $showSpotifySetupGuide) {
                VStack(alignment: .leading, spacing: 6) {
                    Text("Mesh Auto-Sync: Connecting Spotify on PC or Android syncs automatically to your iPad/iPhone via encrypted mesh config.")
                    Text("1. Open developer.spotify.com/dashboard (free) and click Create App.")
                    Text("2. Add Redirect URI: jarvis://oauth/spotify (and Web API enabled).")
                    Text("3. Copy the Client ID above (no Client Secret needed — uses RFC 7636 PKCE) and tap Connect.")
                    Text("Note: Search, playlists, and Liked Songs work on both Free & Premium; remote playback control uses Spotify Premium (Free accounts open tracks directly in the Spotify app).")
                }
                .font(.caption2)
                .foregroundStyle(.secondary)
                .padding(.vertical, 4)
            }
        } header: {
            Text("Spotify")
        }
    }

    private var integrationsHealthSection: some View {
        let anyConnected = orchestrator.registry.isGoogleWorkspaceConnected || orchestrator.registry.isSpotifyConnected
        return Section("Connection Diagnostics") {
            Button {
                Task { @MainActor in
                    await orchestrator.testAllIntegrations()
                }
            } label: {
                HStack {
                    Label("Test All Connections", systemImage: "checkmark.shield")
                        .foregroundStyle(anyConnected ? accent : Color.secondary)
                        .fontWeight(.medium)
                    Spacer()
                    if orchestrator.isTestingIntegrations {
                        ProgressView()
                            .tint(accent)
                    } else if !orchestrator.integrationHealthSummary.isEmpty {
                        Text(orchestrator.integrationHealthSummary)
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(.secondary)
                    }
                }
            }
            .disabled(!anyConnected || orchestrator.isTestingIntegrations)

            ForEach(orchestrator.integrationHealthChecks) { check in
                HStack(spacing: 10) {
                    Image(systemName: check.ok ? "checkmark.circle.fill" : "xmark.circle.fill")
                        .foregroundStyle(check.ok ? Color.green : Color.orange)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(check.service)
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.primary)
                        Text(check.detail)
                            .font(.caption2)
                            .foregroundStyle(check.ok ? Color.secondary : Color.orange)
                            .lineLimit(2)
                    }
                    Spacer()
                }
                .padding(.vertical, 1)
            }
        }
    }

    private var activeVoiceEngineLabel: String {
        if !orchestrator.voiceEngineStatus.isEmpty {
            return orchestrator.voiceEngineStatus
        }
        if !orchestrator.settings.ttsEnabled {
            return "Muted"
        }
        if orchestrator.settings.hasDistinctBilingualVoices {
            if orchestrator.settings.neuralJarvisVoice && !orchestrator.keychain.getSecret(.geminiApiKey).isEmpty {
                return "Ready · Gemini 3.8 Neural (EN: \(orchestrator.settings.voiceProfileEn.geminiVoiceName) · DE: \(orchestrator.settings.voiceProfileDe.geminiVoiceName))"
            }
            return "Offline System Voice"
        }
        let primaryVoice = orchestrator.settings.resolveVoice(
            for: orchestrator.settings.languageMode == .germanOnly ? .german : .english
        )
        if orchestrator.settings.provider == .gemini
            && orchestrator.settings.liveVoiceModeEnabled
            && !orchestrator.keychain.getSecret(.geminiApiKey).isEmpty {
            return "Ready · Gemini 4 Live (\(primaryVoice.geminiVoiceName))"
        }
        if orchestrator.settings.neuralJarvisVoice && !orchestrator.keychain.getSecret(.geminiApiKey).isEmpty {
            return "Ready · Gemini 3.8 Neural (\(primaryVoice.geminiVoiceName))"
        }
        return "Offline System Voice"
    }

    private var activeVoiceEngineColor: Color {
        let lower = orchestrator.voiceEngineStatus.lowercased()
        if lower.contains("gemini live") || lower.contains("gemini neural") {
            return orchestrator.voiceEngineError.isEmpty ? .green : .orange
        }
        if !orchestrator.voiceEngineError.isEmpty || lower.contains("offline") {
            return .orange
        }
        return .secondary
    }

    private var wakeMicStatusLabel: String {
        if !orchestrator.settings.jarvisEnabled {
            return "Off (Master Power Off)"
        }
        if !orchestrator.wakeStatusText.isEmpty {
            return orchestrator.wakeStatusText
        }
        return orchestrator.isWakeMonitorActive
            ? "Listening for \"\(orchestrator.settings.wakePhrase.displayName)\""
            : "Standby"
    }

    private var masterPowerBinding: Binding<Bool> {
        Binding(
            get: { orchestrator.settings.jarvisEnabled },
            set: { (newVal: Bool) in
                orchestrator.setJarvisEnabled(newVal)
            }
        )
    }

    private var englishVoiceBinding: Binding<VoiceProfile> {
        Binding(
            get: { orchestrator.settings.voiceProfileEn },
            set: { (newVal: VoiceProfile) in
                orchestrator.updateSettings { cfg in
                    cfg.voiceProfileEn = newVal
                    if cfg.languageMode != .germanOnly {
                        cfg.voiceProfile = newVal
                    }
                }
            }
        )
    }

    private var germanVoiceBinding: Binding<VoiceProfile> {
        Binding(
            get: { orchestrator.settings.voiceProfileDe },
            set: { (newVal: VoiceProfile) in
                orchestrator.updateSettings { cfg in
                    cfg.voiceProfileDe = newVal
                    if cfg.languageMode == .germanOnly {
                        cfg.voiceProfile = newVal
                    }
                }
            }
        )
    }

    private var maxAgentStepsBinding: Binding<Int> {
        Binding(
            get: { orchestrator.settings.maxAgentSteps },
            set: { (newVal: Int) in
                orchestrator.updateSettings { cfg in
                    cfg.maxAgentSteps = JarvisSettings.clampAgentSteps(newVal)
                }
            }
        )
    }

    private var maxAgentStepsSliderBinding: Binding<Double> {
        Binding(
            get: { Double(orchestrator.settings.maxAgentSteps) },
            set: { (newVal: Double) in
                let rounded = Int(newVal.rounded())
                orchestrator.updateSettings { cfg in
                    cfg.maxAgentSteps = JarvisSettings.clampAgentSteps(rounded)
                }
            }
        )
    }

    private func binding<Value>(_ keyPath: WritableKeyPath<JarvisSettings, Value>) -> Binding<Value> {
        Binding(
            get: { orchestrator.settings[keyPath: keyPath] },
            set: { newVal in
                orchestrator.updateSettings { $0[keyPath: keyPath] = newVal }
            }
        )
    }
}

// MARK: - Remote / Offline Mesh Device Editor Sheet

private struct MeshDeviceEditorSheet: View {
    @ObservedObject var orchestrator: JarvisOrchestrator
    let device: MeshDeviceRecord
    @Environment(\.dismiss) private var dismiss

    @State private var displayName: String
    @State private var deviceType: DeviceType
    @State private var wakeWordEnabled: Bool
    @State private var wakeWordModel: String
    @State private var ttsEnabled: Bool
    @State private var showOverlayCaptions: Bool
    @State private var hotkeyEnabled: Bool
    @State private var liveClipboardAutoSync: Bool
    @State private var conversationContinuityEnabled: Bool
    @State private var safetyMode: String
    @State private var pingFeedback: String = ""

    private var accent: Color { orchestrator.settings.hudTheme.primaryColor }

    private var isPriorityForSelectedType: Bool {
        let map = JarvisSettings.normalizePriorityDevices(orchestrator.settings.priorityDevices)
        return map[deviceType.rawValue] == device.deviceId
    }

    init(orchestrator: JarvisOrchestrator, device: MeshDeviceRecord) {
        self.orchestrator = orchestrator
        self.device = device
        _displayName = State(initialValue: device.displayName)
        _deviceType = State(initialValue: device.deviceType)
        _wakeWordEnabled = State(initialValue: device.perDeviceSettings.wakeWordEnabled)
        _wakeWordModel = State(initialValue: device.perDeviceSettings.wakeWordModel)
        _ttsEnabled = State(initialValue: device.perDeviceSettings.ttsEnabled)
        _showOverlayCaptions = State(initialValue: device.perDeviceSettings.showOverlayCaptions)
        _hotkeyEnabled = State(initialValue: device.perDeviceSettings.hotkeyEnabled)
        _liveClipboardAutoSync = State(initialValue: device.perDeviceSettings.liveClipboardAutoSync)
        _conversationContinuityEnabled = State(initialValue: device.perDeviceSettings.conversationContinuityEnabled)
        _safetyMode = State(initialValue: device.perDeviceSettings.safetyMode)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("Device Status") {
                    HStack(spacing: 10) {
                        Circle()
                            .fill(device.online ? Color.green : Color.gray.opacity(0.6))
                            .frame(width: 9, height: 9)
                        Text(device.online ? "Online" : "Offline (changes sync automatically on reconnect)")
                            .font(.caption)
                            .foregroundStyle(device.online ? Color.green : Color.secondary)
                    }
                    HStack {
                        Text("Platform")
                        Spacer()
                        Text(device.platformDisplayName).foregroundStyle(.secondary)
                    }
                    HStack {
                        Text("Device ID")
                        Spacer()
                        Text(device.deviceId).font(.caption.monospaced()).foregroundStyle(.secondary)
                    }
                    if device.batteryPct >= 0 {
                        HStack {
                            Text("Battery")
                            Spacer()
                            Text("\(device.batteryPct)%\(device.charging ? " (Charging)" : "")")
                                .foregroundStyle(.secondary)
                        }
                    }
                }

                Section("Identity") {
                    TextField("Display Name", text: $displayName)
                        .textInputAutocapitalization(.words)
                    Picker("Device Type", selection: $deviceType) {
                        ForEach(DeviceType.allCases) { dt in
                            Label(dt.displayName, systemImage: dt.symbolName).tag(dt)
                        }
                    }
                }

                Section("Per-Device Settings") {
                    Toggle("Wake Word Enabled", isOn: $wakeWordEnabled).tint(accent)
                    Picker("Wake Phrase", selection: $wakeWordModel) {
                        ForEach(WakePhrase.allCases) { wp in
                            Text(wp.displayName).tag(wp.rawValue)
                        }
                    }
                    Toggle("Spoken Replies (TTS)", isOn: $ttsEnabled).tint(accent)
                    Toggle("Show Live Captions", isOn: $showOverlayCaptions).tint(accent)
                    if device.platform.lowercased() == "windows" {
                        Toggle("Global Hotkey (Windows)", isOn: $hotkeyEnabled).tint(accent)
                    }
                    Toggle("Live Clipboard Auto-Sync", isOn: $liveClipboardAutoSync).tint(accent)
                    Toggle("Conversation Continuity", isOn: $conversationContinuityEnabled).tint(accent)
                    Picker("Safety Mode", selection: $safetyMode) {
                        ForEach(SafetyMode.allCases) { sm in
                            Text(sm.displayName).tag(sm.rawValue)
                        }
                    }
                }

                Section("Device Controls") {
                    Button {
                        let nextEnabled = !isPriorityForSelectedType
                        let (_, msg) = orchestrator.pcLink.setPriorityDevice(
                            deviceId: device.deviceId,
                            category: deviceType,
                            enabled: nextEnabled
                        )
                        orchestrator.refreshMeshDevices()
                        orchestrator.showToast(msg)
                    } label: {
                        Label(
                            isPriorityForSelectedType
                                ? "Remove Priority \(deviceType.displayName)"
                                : "Set as Priority \(deviceType.displayName)",
                            systemImage: isPriorityForSelectedType ? "star.slash.fill" : "star.fill"
                        )
                        .foregroundStyle(isPriorityForSelectedType ? Color.orange : accent)
                    }

                    Button {
                        Task {
                            let (_, msg) = await orchestrator.pcLink.pingDevice(deviceId: device.deviceId)
                            pingFeedback = msg
                            orchestrator.showToast(msg)
                        }
                    } label: {
                        Label("Ping / Ring Device", systemImage: "bell.and.waves.left.and.right")
                            .foregroundStyle(accent)
                    }
                    if !pingFeedback.isEmpty {
                        Text(pingFeedback)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }

                    Button(role: .destructive) {
                        orchestrator.pcLink.removeDeviceFromMesh(deviceId: device.deviceId)
                        orchestrator.refreshMeshDevices()
                        orchestrator.showToast("Removed '\(device.displayName)' from mesh.")
                        dismiss()
                    } label: {
                        Label("Remove from Mesh", systemImage: "trash")
                    }
                }
            }
            .navigationTitle(device.displayName)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("Cancel") { dismiss() }
                        .foregroundStyle(.secondary)
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Save") {
                        let pds = MeshDeviceSettings(
                            wakeWordEnabled: wakeWordEnabled,
                            wakeWordModel: wakeWordModel,
                            ttsEnabled: ttsEnabled,
                            showOverlayCaptions: showOverlayCaptions,
                            hotkeyEnabled: hotkeyEnabled,
                            safetyMode: safetyMode,
                            liveClipboardAutoSync: liveClipboardAutoSync,
                            conversationContinuityEnabled: conversationContinuityEnabled
                        )
                        _ = orchestrator.pcLink.editDeviceProfile(
                            deviceId: device.deviceId,
                            displayName: displayName,
                            deviceType: deviceType,
                            perDeviceSettings: pds
                        )
                        orchestrator.refreshMeshDevices()
                        orchestrator.showToast("Saved settings for '\(displayName)'.")
                        dismiss()
                    }
                    .foregroundStyle(accent)
                    .fontWeight(.semibold)
                }
            }
        }
        .preferredColorScheme(.dark)
    }
}

// MARK: - Pure-Dark On-Demand Add Device QR Sheet

private struct MeshAddDeviceQrSheet: View {
    @ObservedObject var orchestrator: JarvisOrchestrator
    @Environment(\.dismiss) private var dismiss

    @State private var host: OnDemandBootstrapHost? = nil
    @State private var sessionInfo: MeshQrSessionInfo? = nil
    @State private var qrImage: UIImage? = nil
    @State private var pairedDeviceName: String = ""
    @State private var errorMessage: String = ""
    @State private var copiedUri: Bool = false

    private var accent: Color { orchestrator.settings.hudTheme.primaryColor }

    var body: some View {
        NavigationStack {
            ZStack {
                Color.black.ignoresSafeArea()

                ScrollView {
                    VStack(spacing: 20) {
                        Text("Scan this QR code from J.A.R.V.I.S. on Windows, Android, iPhone, or iPad to join this encrypted mesh.")
                            .font(.footnote)
                            .foregroundStyle(.white.opacity(0.75))
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, 20)

                        if let img = qrImage {
                            Image(uiImage: img)
                                .interpolation(.none)
                                .resizable()
                                .scaledToFit()
                                .frame(width: 240, height: 240)
                                .padding(16)
                                .background(Color.white, in: RoundedRectangle(cornerRadius: 20))
                                .shadow(color: accent.opacity(0.28), radius: 18)
                        } else if !errorMessage.isEmpty {
                            VStack(spacing: 10) {
                                Image(systemName: "exclamationmark.triangle.fill")
                                    .font(.largeTitle)
                                    .foregroundStyle(.orange)
                                Text(errorMessage)
                                    .font(.callout)
                                    .foregroundStyle(.white.opacity(0.85))
                                    .multilineTextAlignment(.center)
                            }
                            .padding(24)
                        } else {
                            ProgressView("Starting encrypted pairing host...")
                                .tint(accent)
                                .foregroundStyle(.white.opacity(0.8))
                                .frame(width: 240, height: 240)
                        }

                        if !pairedDeviceName.isEmpty {
                            Label("Paired with \(pairedDeviceName)!", systemImage: "checkmark.circle.fill")
                                .font(.subheadline.weight(.semibold))
                                .foregroundStyle(.green)
                                .padding(.horizontal, 14)
                                .padding(.vertical, 8)
                                .background(Color.green.opacity(0.14), in: Capsule())
                        } else if sessionInfo != nil {
                            HStack(spacing: 8) {
                                Circle()
                                    .fill(accent)
                                    .frame(width: 7, height: 7)
                                Text("Listening on local network (closes automatically on dismiss)")
                                    .font(.caption)
                                    .foregroundStyle(.white.opacity(0.72))
                            }
                        }

                        if let info = sessionInfo {
                            VStack(alignment: .leading, spacing: 8) {
                                HStack {
                                    Text("Mesh ID")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                    Spacer()
                                    Text(info.meshId)
                                        .font(.caption.monospaced())
                                        .foregroundStyle(.white.opacity(0.9))
                                }
                                if !info.lanIp.isEmpty {
                                    HStack {
                                        Text("LAN Endpoint")
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                        Spacer()
                                        Text("\(info.lanIp):\(info.port)")
                                            .font(.caption.monospaced())
                                            .foregroundStyle(.white.opacity(0.9))
                                    }
                                }
                                if !info.vpnIp.isEmpty {
                                    HStack {
                                        Text("Tailscale / VPN")
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                        Spacer()
                                        Text("\(info.vpnIp):\(info.port)")
                                            .font(.caption.monospaced())
                                            .foregroundStyle(.white.opacity(0.9))
                                    }
                                }
                            }
                            .padding(14)
                            .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 14))
                            .padding(.horizontal, 20)

                            Button {
                                UIPasteboard.general.string = info.uri
                                copiedUri = true
                                orchestrator.showToast("Copied jarvis-mesh://v2 pairing URI.")
                            } label: {
                                Label(
                                    copiedUri ? "Pairing URI Copied" : "Copy Pairing URI",
                                    systemImage: copiedUri ? "checkmark" : "doc.on.doc"
                                )
                                .font(.subheadline.weight(.semibold))
                                .foregroundStyle(.black)
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 12)
                                .background(accent, in: RoundedRectangle(cornerRadius: 14))
                            }
                            .padding(.horizontal, 20)
                        }
                    }
                    .padding(.vertical, 20)
                }
            }
            .navigationTitle("Add Mesh Device")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }
                        .foregroundStyle(accent)
                        .fontWeight(.semibold)
                }
            }
            .onAppear {
                let bootstrapHost = OnDemandBootstrapHost(keychain: orchestrator.keychain, store: orchestrator.store)
                bootstrapHost.onReady = { info, image in
                    Task { @MainActor in
                        sessionInfo = info
                        qrImage = image
                        errorMessage = ""
                        orchestrator.pcLink.setActiveLocalHostPort(info.port)
                        orchestrator.settings = orchestrator.keychain.loadSettings()
                        orchestrator.refreshMeshDevices()
                    }
                }
                bootstrapHost.onError = { err in
                    Task { @MainActor in
                        errorMessage = err
                    }
                }
                bootstrapHost.onPeerPaired = { peerName, peerUrls in
                    Task { @MainActor in
                        pairedDeviceName = peerName
                        orchestrator.pcLink.addDiscoveredEndpoints(peerUrls)
                        orchestrator.pcLink.recomputeAndEmitStatus()
                        orchestrator.refreshMeshDevices()
                        orchestrator.showToast("\(peerName) joined the J.A.R.V.I.S. mesh!")
                    }
                }
                host = bootstrapHost
                bootstrapHost.start(selfPlatform: orchestrator.pcLink.currentSelfPlatform())
            }
            .onDisappear {
                host?.stop()
                host = nil
                orchestrator.pcLink.setActiveLocalHostPort(nil)
            }
        }
        .preferredColorScheme(.dark)
    }
}

// MARK: - GitHub Release Update Checker & Pure-Dark About J.A.R.V.I.S. Sheet

enum JarvisUpdateChecker {
    static let officialAcronym = "Just A Really Versatile Intelligent System"
    static let repoUrlString = "https://github.com/LasseHartmann/J.A.R.V.I.S."
    static let releasesUrlString = "https://github.com/LasseHartmann/J.A.R.V.I.S./releases"
    static let latestReleaseApiUrlString = "https://api.github.com/repos/LasseHartmann/J.A.R.V.I.S./releases/latest"

    struct UpdateCheckResult: Equatable, Sendable {
        let latestTag: String
        let htmlUrl: String
        let updateAvailable: Bool
    }

    static func parseSemverComponents(_ raw: String) -> [Int] {
        var cleaned = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if cleaned.hasPrefix("v") || cleaned.hasPrefix("V") {
            cleaned = String(cleaned.dropFirst())
        }
        if let dash = cleaned.firstIndex(of: "-") {
            cleaned = String(cleaned[..<dash])
        }
        let parts = cleaned.split(separator: ".").compactMap { Int($0) }
        return parts.isEmpty ? [0, 0, 0] : parts
    }

    static func isNewer(remoteTag: String, currentVersion: String) -> Bool {
        let remote = parseSemverComponents(remoteTag)
        let current = parseSemverComponents(currentVersion)
        let count = max(remote.count, current.count)
        for i in 0..<count {
            let r = i < remote.count ? remote[i] : 0
            let c = i < current.count ? current[i] : 0
            if r != c {
                return r > c
            }
        }
        return false
    }

    static func checkLatestRelease(currentVersion: String) async throws -> UpdateCheckResult {
        guard let url = URL(string: latestReleaseApiUrlString) else {
            throw NSError(domain: "JarvisUpdate", code: 1, userInfo: [NSLocalizedDescriptionKey: "Invalid update endpoint URL."])
        }
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        req.timeoutInterval = 10
        req.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        req.setValue("JARVIS-iOS/\(currentVersion)", forHTTPHeaderField: "User-Agent")

        let (data, response) = try await URLSession.shared.data(for: req)
        if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
            throw NSError(domain: "JarvisUpdate", code: http.statusCode, userInfo: [
                NSLocalizedDescriptionKey: "GitHub Releases returned HTTP \(http.statusCode)."
            ])
        }
        guard let json = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let tag = (json["tag_name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
              !tag.isEmpty else {
            throw NSError(domain: "JarvisUpdate", code: 2, userInfo: [NSLocalizedDescriptionKey: "No published release tag found."])
        }
        let htmlUrl = (json["html_url"] as? String) ?? releasesUrlString
        return UpdateCheckResult(
            latestTag: tag,
            htmlUrl: htmlUrl,
            updateAvailable: isNewer(remoteTag: tag, currentVersion: currentVersion)
        )
    }
}

struct AboutJarvisSheetView: View {
    @ObservedObject var orchestrator: JarvisOrchestrator
    @Environment(\.dismiss) private var dismiss

    @State private var isCheckingUpdates = false
    @State private var updateStatusText = ""
    @State private var updateIsAvailable = false
    @State private var updateIsError = false
    @State private var updateDownloadUrl: String = JarvisUpdateChecker.releasesUrlString

    private var accent: Color { orchestrator.settings.hudTheme.primaryColor }

    private var appVersion: String {
        (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "6.10.0"
    }

    private var appBuild: String {
        (Bundle.main.infoDictionary?["CFBundleVersion"] as? String) ?? "53"
    }

    private var costCurrencyBinding: Binding<CostCurrency> {
        Binding(
            get: { orchestrator.settings.costCurrency },
            set: { (newCurrency: CostCurrency) in
                orchestrator.updateSettings { cfg in
                    cfg.costCurrency = newCurrency
                }
            }
        )
    }

    private var platformLabel: String {
        orchestrator.pcLink.currentSelfPlatform().lowercased() == "ipados" ? "iPadOS" : "iOS"
    }

    private var meshStatusSummary: String {
        let onlinePeers = orchestrator.pcLinkStatus.onlinePeerCount
        let totalPeers = orchestrator.meshDevices.filter {
            $0.deviceId != orchestrator.settings.deviceId && !$0.revoked
        }.count
        if onlinePeers > 0 {
            return "Mesh · \(onlinePeers + 1) online"
        }
        if totalPeers > 0 || orchestrator.registry.isPcLinked {
            return "Mesh · Offline (\(totalPeers) peer\(totalPeers == 1 ? "" : "s"))"
        }
        return "Standalone"
    }

    private var activeModelLabel: String {
        switch orchestrator.settings.provider {
        case .gemini:
            if let known = GeminiModel(rawValue: orchestrator.settings.geminiModel) {
                return known.displayName
            }
            return orchestrator.settings.geminiModel
        case .openAiCompatible:
            return orchestrator.settings.openAiModel
        }
    }

    private var liveVoiceStatusLabel: String {
        guard orchestrator.settings.provider == .gemini else {
            return "Unavailable (OpenAI/Ollama)"
        }
        guard orchestrator.settings.liveVoiceModeEnabled else {
            return "Disabled (Tier 1B REST)"
        }
        if orchestrator.settings.hasDistinctBilingualVoices {
            return "Auto-Routed to Neural TTS (Dual EN/DE Voices)"
        }
        let modelName = LiveVoiceModel(rawValue: orchestrator.settings.liveVoiceModel)?.displayName
            ?? orchestrator.settings.liveVoiceModel
        return "Enabled · \(modelName)"
    }

    private var activeVoiceLabel: String {
        if !orchestrator.voiceEngineStatus.isEmpty {
            return orchestrator.voiceEngineStatus
        }
        if !orchestrator.settings.ttsEnabled {
            return "Muted"
        }
        if orchestrator.settings.hasDistinctBilingualVoices {
            if orchestrator.settings.neuralJarvisVoice && !orchestrator.keychain.getSecret(.geminiApiKey).isEmpty {
                return "Gemini 3.8 Neural (EN: \(orchestrator.settings.voiceProfileEn.geminiVoiceName) · DE: \(orchestrator.settings.voiceProfileDe.geminiVoiceName))"
            }
            return "Offline System Voice"
        }
        let primaryVoice = orchestrator.settings.resolveVoice(
            for: orchestrator.settings.languageMode == .germanOnly ? .german : .english
        )
        if orchestrator.settings.provider == .gemini
            && orchestrator.settings.liveVoiceModeEnabled
            && !orchestrator.keychain.getSecret(.geminiApiKey).isEmpty {
            return "Gemini 4 Live (\(primaryVoice.geminiVoiceName))"
        }
        if orchestrator.settings.neuralJarvisVoice && !orchestrator.keychain.getSecret(.geminiApiKey).isEmpty {
            return "Gemini 3.8 Neural (\(primaryVoice.geminiVoiceName))"
        }
        return "Offline System Voice"
    }

    var body: some View {
        NavigationStack {
            List {
                headerSection
                tokenSpendSection
                diagnosticsSection
                architectureSection
                updatesSection
            }
            .onAppear {
                orchestrator.refreshMeshTokenUsage()
            }
            .navigationTitle("About J.A.R.V.I.S.")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }
                        .foregroundStyle(accent)
                        .fontWeight(.semibold)
                }
            }
        }
        .preferredColorScheme(.dark)
    }

    private var headerSection: some View {
        Section {
            VStack(spacing: 10) {
                FibonacciOrbView(
                    state: .idle,
                    rms: 0.10,
                    theme: orchestrator.settings.hudTheme,
                    size: 72
                )
                .padding(.top, 4)

                Text("J.A.R.V.I.S.")
                    .font(.system(size: 22, weight: .bold, design: .rounded))
                    .tracking(3.0)
                    .foregroundStyle(.white)

                Text(JarvisUpdateChecker.officialAcronym)
                    .font(.caption.weight(.medium))
                    .foregroundStyle(accent)
                    .multilineTextAlignment(.center)

                Text("Version \(appVersion) · Build \(appBuild) · \(platformLabel)")
                    .font(.caption2.monospaced())
                    .foregroundStyle(.secondary)
                    .padding(.bottom, 4)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 6)
        }
    }

    private var tokenSpendSection: some View {
        let summary = orchestrator.meshTokenUsage
        let currency = orchestrator.settings.costCurrency
        let meshLabel = summary.meshId == "standalone" ? "Standalone" : summary.meshId
        let topModels = Array(summary.models.prefix(5))

        return Section {
            VStack(alignment: .leading, spacing: 12) {
                HStack(alignment: .firstTextBaseline) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Estimated Mesh Spend")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Text(TokenUsageTracker.formatCost(usd: summary.costUsd, currency: currency))
                            .font(.system(size: 30, weight: .bold, design: .rounded).monospacedDigit())
                            .foregroundStyle(accent)
                    }
                    Spacer()
                    Text(meshLabel)
                        .font(.caption2.monospaced())
                        .foregroundStyle(.secondary)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(Color.white.opacity(0.06), in: Capsule())
                }

                Picker("Display Currency", selection: costCurrencyBinding) {
                    ForEach(CostCurrency.allCases) { (c: CostCurrency) in
                        Text(c.shortLabel).tag(c)
                    }
                }
                .pickerStyle(.segmented)

                HStack(spacing: 12) {
                    tokenMetricPill(
                        title: "Total Tokens",
                        value: TokenUsageTracker.formatTokenCount(summary.totalTokens)
                    )
                    tokenMetricPill(
                        title: "API Requests",
                        value: "\(summary.requestCount)"
                    )
                }

                Text(tokenBreakdownLine(summary: summary))
                    .font(.caption2.monospacedDigit())
                    .foregroundStyle(.secondary)
            }
            .padding(.vertical, 4)

            if !summary.devices.isEmpty {
                VStack(alignment: .leading, spacing: 8) {
                    Text("Per-Device Breakdown")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.secondary)
                    ForEach(summary.devices) { (dev: DeviceTokenUsageRow) in
                        deviceUsageRow(dev, currency: currency)
                    }
                }
                .padding(.vertical, 2)
            }

            if !topModels.isEmpty {
                VStack(alignment: .leading, spacing: 8) {
                    Text("Top Models")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.secondary)
                    ForEach(topModels) { (model: ModelTokenUsageRow) in
                        modelUsageRow(model, currency: currency)
                    }
                }
                .padding(.vertical, 2)
            }

            Button(role: .destructive) {
                orchestrator.resetMeshTokenUsage()
                orchestrator.showToast("Mesh token counter reset.")
            } label: {
                Label("Reset Counter", systemImage: "arrow.counterclockwise")
            }
        } header: {
            Text("Mesh Token Spend")
        } footer: {
            Text("Synced per mesh across Windows, Android, iOS & iPadOS. Local Ollama requests count as \(TokenUsageTracker.formatCost(usd: 0.0, currency: currency)).")
        }
    }

    private func tokenMetricPill(title: String, value: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title)
                .font(.caption2)
                .foregroundStyle(.secondary)
            Text(value)
                .font(.subheadline.weight(.semibold).monospacedDigit())
                .foregroundStyle(.primary)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .background(Color.white.opacity(0.05), in: RoundedRectangle(cornerRadius: 10))
    }

    private func tokenBreakdownLine(summary: MeshTokenUsageSummary) -> String {
        let inStr = TokenUsageTracker.formatTokenCount(summary.promptTokens)
        let outStr = TokenUsageTracker.formatTokenCount(summary.outputTokens)
        let thinkStr = TokenUsageTracker.formatTokenCount(summary.thoughtTokens)
        if summary.cachedTokens > 0 {
            let cachedStr = TokenUsageTracker.formatTokenCount(summary.cachedTokens)
            return "In: \(inStr) · Out: \(outStr) · Think: \(thinkStr) · Cached: \(cachedStr)"
        }
        return "In: \(inStr) · Out: \(outStr) · Think: \(thinkStr)"
    }

    private func deviceUsageRow(_ dev: DeviceTokenUsageRow, currency: CostCurrency) -> some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Text(dev.deviceName)
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(.primary)
                    Text(dev.platformDisplayName)
                        .font(.caption2.weight(.medium))
                        .foregroundStyle(accent.opacity(0.9))
                        .padding(.horizontal, 6)
                        .padding(.vertical, 1)
                        .background(accent.opacity(0.14), in: Capsule())
                }
                Text("\(TokenUsageTracker.formatTokenCount(dev.totalTokens)) tok · \(dev.requestCount) req")
                    .font(.caption2.monospacedDigit())
                    .foregroundStyle(.secondary)
            }
            Spacer()
            Text(TokenUsageTracker.formatCost(usd: dev.costUsd, currency: currency))
                .font(.subheadline.monospacedDigit().weight(.semibold))
                .foregroundStyle(.primary)
        }
    }

    private func modelUsageRow(_ model: ModelTokenUsageRow, currency: CostCurrency) -> some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                Text(model.model)
                    .font(.caption.monospaced().weight(.medium))
                    .foregroundStyle(.primary)
                    .lineLimit(1)
                Text("\(TokenUsageTracker.formatTokenCount(model.totalTokens)) tok · \(model.requestCount) req")
                    .font(.caption2.monospacedDigit())
                    .foregroundStyle(.secondary)
            }
            Spacer()
            Text(TokenUsageTracker.formatCost(usd: model.costUsd, currency: currency))
                .font(.caption.monospacedDigit().weight(.semibold))
                .foregroundStyle(.secondary)
        }
    }

    private var diagnosticsSection: some View {
        Section("Live System Diagnostics") {
            diagRow("Version", value: "\(appVersion) (\(appBuild))")
            diagRow("Platform", value: platformLabel)
            diagRow(
                "This Device",
                value: "\(orchestrator.settings.deviceName.isEmpty ? platformLabel : orchestrator.settings.deviceName) · \(orchestrator.settings.deviceType.displayName)"
            )
            diagRow("Mesh Status", value: meshStatusSummary)
            diagRow("Active AI Model", value: activeModelLabel)
            diagRow("Max Autonomous Actions", value: "\(orchestrator.settings.maxAgentSteps)")
            if orchestrator.settings.provider == .gemini {
                diagRow("Thinking Speed", value: orchestrator.settings.thinkingLevel.displayName)
                diagRow(
                    "Auto Model Switching",
                    value: orchestrator.settings.autoEscalateStrongModel ? "Enabled (Neon · Carbon)" : "Disabled"
                )
            }
            diagRow("Live Voice Mode", value: liveVoiceStatusLabel)
            diagRow("Active Voice Engine", value: activeVoiceLabel)
            diagRow("Registered Tools", value: "\(orchestrator.registry.totalToolCount)")
        }
    }

    private var architectureSection: some View {
        Section("Security & Architecture") {
            badgeRow(
                icon: "applelogo",
                title: "100% Native Apple Frameworks",
                detail: "Zero external SPM or CocoaPods dependencies · SwiftUI, CryptoKit, AVFoundation, Network."
            )
            badgeRow(
                icon: "lock.shield.fill",
                title: "E2E Encrypted N-Device Mesh",
                detail: "AES-256-GCM global config & continuity sync with Bonjour LAN and Tailscale VPN roaming."
            )
            badgeRow(
                icon: "key.fill",
                title: "Hardware-Backed Keychain Secrets",
                detail: "API keys and mesh credentials stored exclusively in iOS/iPadOS Keychain."
            )
            badgeRow(
                icon: "hand.raised.fill",
                title: "Privacy-First Defaults",
                detail: "Opt-in Live Clipboard Auto-Sync and Live Overlay Captions are off by default."
            )
        }
    }

    private var updatesSection: some View {
        Section("Updates & Repository") {
            Button {
                runUpdateCheck()
            } label: {
                HStack {
                    Label("Check for Updates", systemImage: "arrow.triangle.2.circlepath")
                        .foregroundStyle(accent)
                    Spacer()
                    if isCheckingUpdates {
                        ProgressView()
                            .tint(accent)
                    }
                }
            }
            .disabled(isCheckingUpdates)

            if !updateStatusText.isEmpty {
                HStack(spacing: 8) {
                    Image(systemName: updateIsError ? "exclamationmark.triangle.fill" : (updateIsAvailable ? "arrow.down.circle.fill" : "checkmark.circle.fill"))
                        .foregroundStyle(updateIsError ? .orange : (updateIsAvailable ? accent : .green))
                    Text(updateStatusText)
                        .font(.caption)
                        .foregroundStyle(updateIsError ? .orange : (updateIsAvailable ? accent : .green))
                    Spacer()
                    if updateIsAvailable, let url = URL(string: updateDownloadUrl) {
                        Button("Open") {
                            Task { @MainActor in
                                await UIApplication.shared.open(url)
                            }
                        }
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(accent)
                        .buttonStyle(.borderless)
                    }
                }
            }

            if let repoUrl = URL(string: JarvisUpdateChecker.repoUrlString) {
                Link(destination: repoUrl) {
                    Label("GitHub Repository", systemImage: "chevron.left.forwardslash.chevron.right")
                        .foregroundStyle(.primary)
                }
            }

            if let releasesUrl = URL(string: JarvisUpdateChecker.releasesUrlString) {
                Link(destination: releasesUrl) {
                    Label("Releases & Changelog", systemImage: "tag.fill")
                        .foregroundStyle(.primary)
                }
            }

            Text("Open-source unified J.A.R.V.I.S. ecosystem across Windows, Android, iOS & iPadOS.")
                .font(.caption2)
                .foregroundStyle(.secondary)
        }
    }

    private func diagRow(_ title: String, value: String) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Text(title)
            Spacer()
            Text(value)
                .font(.caption)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.trailing)
        }
    }

    private func badgeRow(icon: String, title: String, detail: String) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: icon)
                .foregroundStyle(accent)
                .frame(width: 22)
                .padding(.top, 2)
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(.subheadline.weight(.medium))
                Text(detail)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
        }
        .padding(.vertical, 2)
    }

    private func runUpdateCheck() {
        isCheckingUpdates = true
        updateStatusText = ""
        updateIsAvailable = false
        updateIsError = false
        let current = appVersion
        Task { @MainActor in
            do {
                let result = try await JarvisUpdateChecker.checkLatestRelease(currentVersion: current)
                updateDownloadUrl = result.htmlUrl
                if result.updateAvailable {
                    updateIsAvailable = true
                    updateStatusText = "Update available: \(result.latestTag)"
                } else {
                    updateIsAvailable = false
                    updateStatusText = "Up to date (\(result.latestTag))"
                }
            } catch {
                updateIsError = true
                updateStatusText = "Update check failed: \(error.localizedDescription)"
            }
            isCheckingUpdates = false
        }
    }
}
