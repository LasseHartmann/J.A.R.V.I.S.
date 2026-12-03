import SwiftUI
import UIKit

/// Native pure-dark Settings console for standalone iOS/iPadOS setup and optional Windows PC Link.
struct SettingsSheetView: View {
    @ObservedObject var orchestrator: JarvisOrchestrator
    @Environment(\.dismiss) private var dismiss

    @State private var geminiKeyDraft: String = ""
    @State private var openAiKeyDraft: String = ""
    @State private var haTokenDraft: String = ""
    @State private var alexaTokenDraft: String = ""
    @State private var showQrScanner = false
    @State private var syncKeysOnScan = true

    private var accent: Color { orchestrator.settings.hudTheme.primaryColor }

    var body: some View {
        NavigationStack {
            List {
                // 1. AI Engine & Keychain API Keys
                Section("AI Engine (Encrypted Keychain)") {
                    Picker("Provider", selection: binding(\.provider)) {
                        ForEach(AiProvider.allCases) { p in
                            Text(p.displayName).tag(p)
                        }
                    }

                    if orchestrator.settings.provider == .gemini {
                        Picker("Gemini 4 Model", selection: binding(\.geminiModel)) {
                            ForEach(GeminiModel.allCases) { m in
                                Text(m.displayName).tag(m.rawValue)
                            }
                        }

                        HStack {
                            SecureField(
                                orchestrator.keychain.getSecret(.geminiApiKey).isEmpty ? "Paste Gemini API key" : "Key stored in Keychain (replace)",
                                text: $geminiKeyDraft
                            )
                            Button("Save") {
                                orchestrator.keychain.setSecret(.geminiApiKey, value: geminiKeyDraft)
                                geminiKeyDraft = ""
                                orchestrator.tts.resetCachedModel()
                                orchestrator.voiceEngineStatus = ""
                                orchestrator.voiceEngineError = ""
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
                        HStack {
                            SecureField("API Key (optional for local Ollama)", text: $openAiKeyDraft)
                            Button("Save") {
                                orchestrator.keychain.setSecret(.openAiApiKey, value: openAiKeyDraft)
                                openAiKeyDraft = ""
                                orchestrator.showToast("API key saved.")
                            }
                            .foregroundStyle(accent)
                        }
                    }
                }

                // 2. Voice, Language & HUD Finish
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
                    Picker("Neural Voice", selection: binding(\.voiceProfile)) {
                        ForEach(VoiceProfile.allCases) { v in
                            Text(v.displayName).tag(v)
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

                // 3. Foreground Wake Phrase & Safety Rails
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
                                .foregroundStyle(orchestrator.isWakeMonitorActive ? .green : .orange)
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

                // 4. Optional Windows PC Link (Standalone-friendly!)
                Section("J.A.R.V.I.S. for Windows (Optional)") {
                    HStack {
                        Text("Status")
                        Spacer()
                        Text(
                            orchestrator.pcLinkStatus.connected
                                ? "Linked · \(orchestrator.pcLinkStatus.pcName)"
                                : (orchestrator.registry.isPcLinked ? "Offline" : "Standalone")
                        )
                        .foregroundStyle(orchestrator.pcLinkStatus.connected ? .green : .secondary)
                    }

                    Toggle("Sync keys & memories on QR scan", isOn: $syncKeysOnScan).tint(accent)

                    Button {
                        showQrScanner = true
                    } label: {
                        Label("Scan QR to Link Windows PC", systemImage: "qrcode.viewfinder")
                            .foregroundStyle(accent)
                    }

                    if orchestrator.registry.isPcLinked {
                        Button("Reconnect PC") {
                            orchestrator.pcLink.reconnectNow()
                        }
                        Button("Unlink PC (Return to Standalone)", role: .destructive) {
                            orchestrator.pcLink.unlinkPc()
                            orchestrator.showToast("PC unlinked — running standalone.")
                        }
                    }

                    TextField("PC Fallback / Tailscale URL", text: binding(\.pcBridgeUrl))
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                }

                // 5. Smart Home & Alexa (100% Standalone)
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

                // 7. Data Overview
                Section("Synced Memory, Reminders & Logs") {
                    let mems = orchestrator.store.listMemories()
                    let rems = orchestrator.store.listReminders(activeOnly: true)
                    let protos = orchestrator.store.listProtocols()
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
            .sheet(isPresented: $showQrScanner) {
                QrScannerSheetView(accent: accent) { uri in
                    Task {
                        let res = await orchestrator.pcLink.pairFromQrUri(uri, syncKeysAndMemories: syncKeysOnScan)
                        switch res {
                        case .success(let msg): orchestrator.showToast(msg)
                        case .failure(let err): orchestrator.showToast(err.localizedDescription)
                        }
                    }
                }
            }
        }
        .preferredColorScheme(.dark)
    }

    private var activeVoiceEngineLabel: String {
        if !orchestrator.voiceEngineStatus.isEmpty {
            return orchestrator.voiceEngineStatus
        }
        if !orchestrator.settings.ttsEnabled {
            return "Muted"
        }
        if orchestrator.settings.neuralJarvisVoice && !orchestrator.keychain.getSecret(.geminiApiKey).isEmpty {
            return "Ready · Gemini 3.8 Neural"
        }
        return "Offline System Voice"
    }

    private var activeVoiceEngineColor: Color {
        if orchestrator.voiceEngineStatus.lowercased().contains("gemini neural") {
            return orchestrator.voiceEngineError.isEmpty ? .green : .orange
        }
        if !orchestrator.voiceEngineError.isEmpty || orchestrator.voiceEngineStatus.lowercased().contains("offline") {
            return .orange
        }
        return .secondary
    }

    private var wakeMicStatusLabel: String {
        if !orchestrator.wakeStatusText.isEmpty {
            return orchestrator.wakeStatusText
        }
        return orchestrator.isWakeMonitorActive
            ? "Listening for \"\(orchestrator.settings.wakePhrase.displayName)\""
            : "Standby"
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
