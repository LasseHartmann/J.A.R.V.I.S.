import PhotosUI
import SwiftUI
import UIKit

/// Adaptive pure-black J.A.R.V.I.S. workspace tailored for iPad (Split View, Stage Manager, landscape/portrait) & iPhone.
struct JarvisMainView: View {
    @ObservedObject var orchestrator: JarvisOrchestrator
    @Environment(\.horizontalSizeClass) private var sizeClass

    @State private var directiveInput: String = ""
    @State private var showSettings = false
    @State private var showNotesBrowser = false
    @State private var showQrScanner = false
    @State private var selectedPhotoItem: PhotosPickerItem? = nil

    private var theme: HudTheme { orchestrator.settings.hudTheme }
    private var accent: Color { theme.primaryColor }
    private var isJarvisEnabled: Bool { orchestrator.settings.jarvisEnabled }
    private var powerOnColor: Color { Color(red: 0.20, green: 0.83, blue: 0.60) }
    private var powerOffColor: Color { Color(red: 0.94, green: 0.36, blue: 0.36) }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            VStack(spacing: 0) {
                topBar

                if sizeClass == .regular {
                    // iPad wide / landscape two-pane layout
                    HStack(spacing: 0) {
                        orbWorkspace(orbSize: 250)
                            .frame(maxWidth: .infinity, maxHeight: .infinity)

                        if !orchestrator.messages.isEmpty || orchestrator.settings.showOverlayCaptions {
                            Divider().background(Color.white.opacity(0.08))
                            transcriptPanel
                                .frame(width: 340)
                        }
                    }
                } else {
                    // iPhone / iPad Slide Over compact layout
                    orbWorkspace(orbSize: 215)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                }

                bottomDirectiveBar
            }

            VisualOverlayStageView(
                store: orchestrator.visualOverlayStore,
                theme: theme,
                sharedImageData: orchestrator.pendingSharedImage,
                onPromoteToWindow: {
                    orchestrator.promoteScreenDrawingToWindow()
                }
            )

            ImageCanvasWindowView(
                store: orchestrator.imageCanvasStore,
                theme: theme,
                onRetake: { source, lens in
                    orchestrator.retakeImageCanvas(source: source, cameraLens: lens)
                }
            )

            WebAppWindowView(
                store: orchestrator.webAppStore,
                theme: theme
            )

            NotesWindowView(
                store: orchestrator.notesWindowStore,
                theme: theme,
                onQuickCapture: { source, lens in
                    orchestrator.captureToActiveNote(source: source, cameraLens: lens)
                },
                onOpenBrowser: {
                    showNotesBrowser = true
                },
                onExportToKeep: { noteId in
                    orchestrator.exportNoteToGoogleKeep(noteId: noteId)
                }
            )

            if !orchestrator.toastMessage.isEmpty {
                VStack {
                    Text(orchestrator.toastMessage)
                        .font(.footnote.weight(.medium))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 9)
                        .background(Color(white: 0.14), in: Capsule())
                        .overlay(Capsule().stroke(accent.opacity(0.45), lineWidth: 1))
                        .padding(.top, 58)
                    Spacer()
                }
                .transition(.opacity)
            }
        }
        .preferredColorScheme(.dark)
        .sheet(isPresented: $showSettings) {
            SettingsSheetView(orchestrator: orchestrator)
        }
        .sheet(isPresented: $showNotesBrowser) {
            NotesBrowserSheetView(
                orchestrator: orchestrator,
                notesStore: orchestrator.notesWindowStore
            )
        }
        .sheet(isPresented: $showQrScanner) {
            QrScannerSheetView(accent: accent) { uri in
                Task { @MainActor in
                    let res = await orchestrator.pcLink.pairFromQrUri(uri, syncKeysAndMemories: true)
                    orchestrator.refreshMeshDevices()
                    switch res {
                    case .success(let msg): orchestrator.showToast(msg)
                    case .failure(let err): orchestrator.showToast(err.localizedDescription)
                    }
                }
            }
        }
        .onChange(of: selectedPhotoItem) { _, newItem in
            guard let newItem else { return }
            Task {
                if let raw = try? await newItem.loadTransferable(type: Data.self),
                   let img = UIImage(data: raw),
                   let resized = CameraCaptureHelper.resizeIfNeeded(img, maxDim: 1440),
                   let jpeg = resized.jpegData(compressionQuality: 0.82) {
                    orchestrator.pendingSharedImage = jpeg
                    orchestrator.showToast("Photo ready — ask J.A.R.V.I.S. about it.")
                }
                selectedPhotoItem = nil
            }
        }
    }

    // MARK: - Top Status Bar

    private var topBar: some View {
        HStack(spacing: 12) {
            HStack(spacing: 8) {
                Circle()
                    .fill(isJarvisEnabled ? accent : powerOffColor)
                    .frame(width: 8, height: 8)
                Text("J.A.R.V.I.S.")
                    .font(.system(size: 15, weight: .semibold, design: .rounded))
                    .tracking(2.0)
                    .foregroundStyle(isJarvisEnabled ? Color.white : Color.white.opacity(0.45))
            }

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    // Prominent 1-tap Master Power pill (device-local ON / OFF)
                    masterPowerPill

                    // Unified Mesh / PC / Standalone status pill
                    Button {
                        showSettings = true
                    } label: {
                        HStack(spacing: 5) {
                            Circle()
                                .fill(meshPillDotColor)
                                .frame(width: 6, height: 6)
                            Text(meshPillLabel)
                                .font(.caption2.weight(.medium))
                                .foregroundStyle(.white.opacity(0.75))
                                .lineLimit(1)
                        }
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(Color.white.opacity(0.06), in: Capsule())
                    }
                    .buttonStyle(.plain)

                    // Target-device picker pill + Remote Control Mode Exit button (v5.3.0)
                    targetDevicePickerPill

                    // Live Wake Mic status pill
                    if isJarvisEnabled && (orchestrator.settings.foregroundWakeEnabled || !orchestrator.wakeStatusText.isEmpty) {
                        Button {
                            handleWakeStatusTap()
                        } label: {
                            HStack(spacing: 5) {
                                Circle()
                                    .fill(wakeDotColor)
                                    .frame(width: 6, height: 6)
                                Text(compactWakePillLabel)
                                    .font(.caption2.weight(.medium))
                                    .foregroundStyle(.white.opacity(0.78))
                                    .lineLimit(1)
                            }
                            .padding(.horizontal, 10)
                            .padding(.vertical, 5)
                            .background(Color.white.opacity(0.06), in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }
                }
            }

            Spacer(minLength: 4)

            PhotosPicker(selection: $selectedPhotoItem, matching: .images) {
                Image(systemName: orchestrator.pendingSharedImage != nil ? "photo.fill.on.rectangle.fill" : "photo")
                    .font(.system(size: 16))
                    .foregroundStyle(orchestrator.pendingSharedImage != nil ? accent : .white.opacity(0.75))
                    .frame(width: 36, height: 36)
                    .background(Color.white.opacity(0.06), in: Circle())
            }

            NotesTopBarButton(
                store: orchestrator.notesWindowStore,
                accent: accent,
                onTap: { showNotesBrowser = true }
            )

            Button {
                showQrScanner = true
            } label: {
                Image(systemName: "qrcode.viewfinder")
                    .font(.system(size: 16))
                    .foregroundStyle(.white.opacity(0.75))
                    .frame(width: 36, height: 36)
                    .background(Color.white.opacity(0.06), in: Circle())
            }

            Button {
                showSettings = true
            } label: {
                Image(systemName: "slider.horizontal.3")
                    .font(.system(size: 16))
                    .foregroundStyle(.white.opacity(0.85))
                    .frame(width: 36, height: 36)
                    .background(Color.white.opacity(0.06), in: Circle())
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 12)
    }

    private var masterPowerPill: some View {
        let pillColor = isJarvisEnabled ? powerOnColor : powerOffColor
        return Button {
            orchestrator.setJarvisEnabled(!isJarvisEnabled)
        } label: {
            HStack(spacing: 4) {
                Image(systemName: "power")
                    .font(.system(size: 10, weight: .bold))
                Text(isJarvisEnabled ? "ON" : "OFF")
                    .font(.caption2.weight(.bold))
                    .tracking(0.5)
                    .lineLimit(1)
            }
            .foregroundStyle(pillColor)
            .padding(.horizontal, 10)
            .padding(.vertical, 5)
            .background(pillColor.opacity(isJarvisEnabled ? 0.14 : 0.18), in: Capsule())
            .overlay(Capsule().stroke(pillColor.opacity(isJarvisEnabled ? 0.45 : 0.55), lineWidth: 1))
        }
        .buttonStyle(.plain)
        .accessibilityLabel(isJarvisEnabled ? "Turn J.A.R.V.I.S. off" : "Turn J.A.R.V.I.S. on")
    }

    private var onlineRemotePeers: [MeshDeviceRecord] {
        orchestrator.meshDevices.filter { (dev: MeshDeviceRecord) -> Bool in
            !dev.revoked && dev.online && dev.deviceId != orchestrator.settings.deviceId
        }
    }

    private var defaultSelfTargetLabel: String {
        orchestrator.settings.deviceType == .tablet ? "This iPad" : "This iPhone"
    }

    private var targetDevicePickerPill: some View {
        let isRemoteActive = orchestrator.activeRemoteTargetId != nil
        return HStack(spacing: 5) {
            Menu {
                Button {
                    orchestrator.clearRemoteControlTarget()
                } label: {
                    if !isRemoteActive {
                        Label("\(defaultSelfTargetLabel) (Active)", systemImage: "checkmark")
                    } else {
                        Label(defaultSelfTargetLabel, systemImage: orchestrator.settings.deviceType.symbolName)
                    }
                }

                if !onlineRemotePeers.isEmpty {
                    Divider()
                    ForEach(onlineRemotePeers) { peer in
                        Button {
                            orchestrator.setRemoteControlTarget(deviceId: peer.deviceId, displayName: peer.displayName)
                        } label: {
                            if orchestrator.activeRemoteTargetId == peer.deviceId {
                                Label("\(peer.displayName) (Active)", systemImage: "checkmark")
                            } else {
                                Label(peer.displayName, systemImage: peer.deviceType.symbolName)
                            }
                        }
                    }
                } else {
                    Divider()
                    Text("No other online mesh devices")
                }
            } label: {
                HStack(spacing: 5) {
                    Image(systemName: isRemoteActive ? "scope" : "target")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(isRemoteActive ? accent : .white.opacity(0.72))
                    Text(isRemoteActive ? "Controlling: \(orchestrator.activeRemoteTargetName)" : defaultSelfTargetLabel)
                        .font(.caption2.weight(isRemoteActive ? .semibold : .medium))
                        .foregroundStyle(isRemoteActive ? accent : .white.opacity(0.78))
                        .lineLimit(1)
                    Image(systemName: "chevron.down")
                        .font(.system(size: 8, weight: .semibold))
                        .foregroundStyle(isRemoteActive ? accent.opacity(0.85) : .white.opacity(0.45))
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 5)
                .background(
                    isRemoteActive ? accent.opacity(0.18) : Color.white.opacity(0.06),
                    in: Capsule()
                )
                .overlay(
                    Capsule().stroke(isRemoteActive ? accent.opacity(0.65) : Color.clear, lineWidth: 1)
                )
            }

            if isRemoteActive {
                Button {
                    orchestrator.clearRemoteControlTarget()
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 9, weight: .bold))
                        .foregroundStyle(accent)
                        .frame(width: 22, height: 22)
                        .background(accent.opacity(0.18), in: Circle())
                        .overlay(Circle().stroke(accent.opacity(0.55), lineWidth: 1))
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Exit remote control mode")
            }
        }
    }

    // MARK: - Central 3D Orb & Controls

    private func orbWorkspace(orbSize: CGFloat) -> some View {
        VStack(spacing: 18) {
            Spacer()

            FibonacciOrbView(
                state: isJarvisEnabled ? orchestrator.state : .idle,
                rms: isJarvisEnabled ? orchestrator.rmsLevel : 0,
                theme: theme,
                size: orbSize
            )
            .opacity(isJarvisEnabled ? 1.0 : 0.24)
            .saturation(isJarvisEnabled ? 1.0 : 0.18)
            .animation(.easeInOut(duration: 0.25), value: isJarvisEnabled)
            .onTapGesture {
                orchestrator.triggerVoiceSession()
            }

            if !isJarvisEnabled {
                VStack(spacing: 12) {
                    HStack(spacing: 6) {
                        Image(systemName: "power")
                            .font(.system(size: 11, weight: .bold))
                        Text("J.A.R.V.I.S. IS OFF")
                            .font(.caption.weight(.bold))
                            .tracking(1.6)
                    }
                    .foregroundStyle(powerOffColor)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 6)
                    .background(powerOffColor.opacity(0.14), in: Capsule())
                    .overlay(Capsule().stroke(powerOffColor.opacity(0.45), lineWidth: 1))

                    Text("Microphone, wake phrase, and floating windows are off on this device.")
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.52))
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 28)

                    Button {
                        orchestrator.setJarvisEnabled(true)
                    } label: {
                        Label("Turn J.A.R.V.I.S. ON", systemImage: "power")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(.black)
                            .padding(.horizontal, 20)
                            .padding(.vertical, 10)
                            .background(powerOnColor, in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .padding(.top, 2)
                }
            } else {
                VStack(spacing: 6) {
                    Text(statusLine)
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(.white.opacity(0.78))
                        .multilineTextAlignment(.center)

                    if orchestrator.state == .idle && isWakePermissionBlocked {
                        Button {
                            handleWakeStatusTap()
                        } label: {
                            Label(orchestrator.wakeStatusText, systemImage: "mic.badge.plus")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.orange)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 6)
                                .background(Color.orange.opacity(0.14), in: Capsule())
                        }
                        .padding(.top, 2)
                    }

                    if orchestrator.state != .idle {
                        Button {
                            orchestrator.instantVoiceCancel(propagateToPc: true)
                        } label: {
                            Label("Cancel", systemImage: "xmark.circle.fill")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(Color(red: 1.0, green: 0.42, blue: 0.42))
                                .padding(.horizontal, 14)
                                .padding(.vertical, 6)
                                .background(Color.red.opacity(0.14), in: Capsule())
                        }
                        .padding(.top, 4)
                    }

                    if !orchestrator.remoteProgressBanner.isEmpty {
                        HStack(spacing: 7) {
                            ProgressView()
                                .scaleEffect(0.7)
                                .tint(accent)
                            Text(orchestrator.remoteProgressBanner)
                                .font(.caption.weight(.medium))
                                .foregroundStyle(.white.opacity(0.92))
                                .multilineTextAlignment(.center)
                                .lineLimit(2)
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 7)
                        .background(accent.opacity(0.14), in: Capsule())
                        .overlay(Capsule().stroke(accent.opacity(0.42), lineWidth: 1))
                        .padding(.horizontal, 20)
                        .padding(.top, 4)
                    }

                    if orchestrator.settings.showOverlayCaptions && !orchestrator.caption.isEmpty && orchestrator.state != .idle {
                        Text(orchestrator.caption)
                            .font(.callout)
                            .foregroundStyle(.white.opacity(0.92))
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, 24)
                            .padding(.top, 6)
                    }
                }
            }

            if let pending = orchestrator.pendingConfirmation {
                confirmationCard(pending)
                    .padding(.horizontal, 24)
            }

            if orchestrator.pendingSharedImage != nil {
                HStack(spacing: 8) {
                    Image(systemName: "eye.fill").foregroundStyle(accent)
                    Text("Image attached for Vision")
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.85))
                    Button {
                        orchestrator.retakeImageCanvas(source: "shared")
                    } label: {
                        Text("Edit")
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(.black)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 3)
                            .background(accent, in: Capsule())
                    }
                    .buttonStyle(.plain)
                    Button {
                        orchestrator.pendingSharedImage = nil
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(.white.opacity(0.55))
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(Color.white.opacity(0.08), in: Capsule())
            }

            if sizeClass != .regular, let last = orchestrator.messages.last, !last.isUser, orchestrator.settings.showOverlayCaptions {
                Text(last.text)
                    .font(.footnote)
                    .foregroundStyle(.white.opacity(0.78))
                    .multilineTextAlignment(.center)
                    .lineLimit(4)
                    .padding(.horizontal, 26)
            }

            Spacer()
        }
    }

    private var meshPillDotColor: Color {
        if orchestrator.pcLinkStatus.connected || orchestrator.pcLinkStatus.onlinePeerCount > 0 {
            return .green
        }
        return Color.gray.opacity(0.6)
    }

    private var meshPillLabel: String {
        let st = orchestrator.pcLinkStatus
        let peerCountRegistered = orchestrator.meshDevices.filter {
            $0.deviceId != orchestrator.settings.deviceId && !$0.revoked
        }.count
        let onlinePeers = st.onlinePeerCount

        if onlinePeers >= 2 || peerCountRegistered >= 2 {
            if onlinePeers > 0 {
                return "Mesh · \(onlinePeers + 1) online"
            }
            return "Mesh · Offline"
        }
        if st.connected || onlinePeers == 1 {
            let name = st.pcName.isEmpty ? "Linked" : st.pcName
            return "PC · \(name)"
        }
        if orchestrator.registry.isPcLinked || peerCountRegistered == 1 {
            return "PC Offline"
        }
        return "Standalone"
    }

    private var isWakePermissionBlocked: Bool {
        let lower = orchestrator.wakeStatusText.lowercased()
        return !orchestrator.isWakeMonitorActive && (lower.contains("permission") || lower.contains("restricted"))
    }

    private var wakeDotColor: Color {
        if orchestrator.isWakeMonitorActive { return .green }
        if isWakePermissionBlocked || !orchestrator.wakeStatusText.isEmpty { return .orange }
        return Color.gray.opacity(0.6)
    }

    private var compactWakePillLabel: String {
        if orchestrator.isWakeMonitorActive {
            if orchestrator.state != .idle {
                return "Cancel Armed"
            }
            return sizeClass == .regular
                ? "Wake · \(orchestrator.settings.wakePhrase.displayName)"
                : "Wake On"
        }
        let lower = orchestrator.wakeStatusText.lowercased()
        if lower.contains("microphone") { return "Mic Needed" }
        if lower.contains("speech") { return "Speech Needed" }
        if !orchestrator.wakeStatusText.isEmpty { return orchestrator.wakeStatusText }
        return orchestrator.state == .idle ? "Wake Standby" : "Mic Paused"
    }

    private func handleWakeStatusTap() {
        if isWakePermissionBlocked {
            Task { @MainActor in
                let micOk = await VoiceCaptureEngine.requestMicrophonePermission()
                let speechOk = await VoiceCaptureEngine.requestSpeechPermission()
                orchestrator.refreshForegroundWakeMonitor()
                if (!micOk || !speechOk), let settingsUrl = URL(string: UIApplication.openSettingsURLString) {
                    await UIApplication.shared.open(settingsUrl)
                }
            }
        } else {
            orchestrator.refreshForegroundWakeMonitor()
        }
    }

    private var statusLine: String {
        if !isJarvisEnabled {
            return "J.A.R.V.I.S. IS OFF"
        }
        if orchestrator.state == .idle {
            if !orchestrator.keychain.hasActiveApiKey(for: orchestrator.settings) {
                return "Open Settings to add a Gemini API key (or scan Windows PC QR)"
            }
            if orchestrator.activeRemoteTargetId != nil {
                return "Remote Control · Controlling \(orchestrator.activeRemoteTargetName)"
            }
            if orchestrator.settings.foregroundWakeEnabled {
                if orchestrator.isWakeMonitorActive {
                    return "Standby · Say \"\(orchestrator.settings.wakePhrase.displayName)\" or tap the orb"
                }
                if !orchestrator.wakeStatusText.isEmpty && !isWakePermissionBlocked {
                    return "\(orchestrator.wakeStatusText) · Tap the orb to speak"
                }
                return "Standby · Say \"\(orchestrator.settings.wakePhrase.displayName)\" or tap the orb"
            }
            return "Standby · Tap the orb to speak"
        }
        return orchestrator.state.label
    }

    private func confirmationHeaderTitle(_ pending: PendingConfirmation) -> String {
        if !pending.remoteDeviceName.isEmpty {
            return "\(pending.remoteDeviceName) · Confirmation Required"
        }
        return pending.isRemotePc ? "Remote Device Confirmation Required" : "Authorization Required"
    }

    private func confirmationCard(_ pending: PendingConfirmation) -> some View {
        VStack(spacing: 12) {
            Text(confirmationHeaderTitle(pending))
                .font(.caption.weight(.semibold))
                .foregroundStyle(accent)
            Text(pending.summary)
                .font(.subheadline)
                .foregroundStyle(.white)
                .multilineTextAlignment(.center)
            HStack(spacing: 12) {
                Button {
                    orchestrator.resolveConfirmation(true)
                } label: {
                    Text("Approve")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(.black)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(accent, in: RoundedRectangle(cornerRadius: 12))
                }
                Button {
                    orchestrator.resolveConfirmation(false)
                } label: {
                    Text("Deny")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(.white)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(Color.red.opacity(0.28), in: RoundedRectangle(cornerRadius: 12))
                }
            }
        }
        .padding(16)
        .frame(maxWidth: 440)
        .background(Color(white: 0.09), in: RoundedRectangle(cornerRadius: 18))
        .overlay(RoundedRectangle(cornerRadius: 18).stroke(accent.opacity(0.45), lineWidth: 1))
    }

    // MARK: - iPad Side Transcript Panel

    private var transcriptPanel: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack {
                Text("TRANSCRIPT")
                    .font(.caption2.weight(.semibold))
                    .tracking(1.4)
                    .foregroundStyle(.white.opacity(0.5))
                Spacer()
                Button("Clear") { orchestrator.messages.removeAll() }
                    .font(.caption2)
                    .foregroundStyle(accent)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)

            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 10) {
                        ForEach(orchestrator.messages) { msg in
                            HStack {
                                if msg.isUser { Spacer(minLength: 32) }
                                Text(msg.text)
                                    .font(.callout)
                                    .foregroundStyle(msg.isUser ? .black : .white.opacity(0.9))
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 9)
                                    .background(
                                        msg.isUser ? accent : Color(white: 0.12),
                                        in: RoundedRectangle(cornerRadius: 14)
                                    )
                                if !msg.isUser { Spacer(minLength: 32) }
                            }
                            .id(msg.id)
                        }
                    }
                    .padding(.horizontal, 14)
                    .padding(.bottom, 16)
                }
                .onChange(of: orchestrator.messages.count) { _, _ in
                    if let last = orchestrator.messages.last {
                        proxy.scrollTo(last.id, anchor: .bottom)
                    }
                }
            }
        }
        .background(Color(white: 0.03))
    }

    // MARK: - Bottom Typed Directive Bar

    private var bottomDirectiveBar: some View {
        HStack(spacing: 10) {
            TextField(
                !isJarvisEnabled
                    ? "J.A.R.V.I.S. is OFF — tap Power ON to resume..."
                    : (orchestrator.activeRemoteTargetId != nil
                        ? "Send directive to \(orchestrator.activeRemoteTargetName)..."
                        : "Type a directive (EN / DE)..."),
                text: $directiveInput
            )
                .textFieldStyle(.plain)
                .foregroundStyle(isJarvisEnabled ? Color.white : Color.white.opacity(0.45))
                .padding(.horizontal, 14)
                .padding(.vertical, 11)
                .background(Color(white: 0.09), in: RoundedRectangle(cornerRadius: 14))
                .overlay(RoundedRectangle(cornerRadius: 14).stroke(Color.white.opacity(0.10), lineWidth: 1))
                .submitLabel(.send)
                .onSubmit { sendTypedDirective() }

            Button {
                orchestrator.triggerVoiceSession()
            } label: {
                Image(systemName: orchestrator.state == .listening ? "stop.fill" : (isJarvisEnabled ? "mic.fill" : "mic.slash.fill"))
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(
                        !isJarvisEnabled
                            ? Color.white.opacity(0.38)
                            : (orchestrator.state == .listening ? Color.white : Color.black)
                    )
                    .frame(width: 42, height: 42)
                    .background(
                        !isJarvisEnabled
                            ? Color.white.opacity(0.10)
                            : (orchestrator.state == .listening ? Color.red : accent),
                        in: Circle()
                    )
            }

            if !directiveInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                Button {
                    sendTypedDirective()
                } label: {
                    Image(systemName: "arrow.up")
                        .font(.system(size: 16, weight: .bold))
                        .foregroundStyle(isJarvisEnabled ? Color.black : Color.white.opacity(0.45))
                        .frame(width: 42, height: 42)
                        .background(isJarvisEnabled ? accent : Color.white.opacity(0.12), in: Circle())
                }
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .background(Color.black)
    }

    private func sendTypedDirective() {
        let txt = directiveInput.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !txt.isEmpty else { return }
        guard orchestrator.settings.jarvisEnabled else {
            orchestrator.showToast(JarvisOrchestrator.masterOffMessage)
            return
        }
        directiveInput = ""
        Task { _ = await orchestrator.runTextDirective(txt, speak: orchestrator.settings.ttsEnabled) }
    }
}

private struct NotesTopBarButton: View {
    @ObservedObject var store: NotesWindowStore
    let accent: Color
    let onTap: () -> Void

    var body: some View {
        Button(action: onTap) {
            Image(systemName: store.isWindowOpen ? "note.text.badge.plus" : "note.text")
                .font(.system(size: 16))
                .foregroundStyle(store.isWindowOpen ? accent : .white.opacity(0.80))
                .frame(width: 36, height: 36)
                .background(Color.white.opacity(0.06), in: Circle())
        }
        .accessibilityLabel("Smart Notes")
    }
}
