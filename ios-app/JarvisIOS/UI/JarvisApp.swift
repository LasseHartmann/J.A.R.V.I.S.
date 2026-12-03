import SwiftUI

@main
struct JarvisApp: App {
    @StateObject private var orchestrator = JarvisOrchestrator.shared
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            JarvisMainView(orchestrator: orchestrator)
                .onAppear {
                    guard ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] == nil else { return }
                    orchestrator.requestBasePermissions()
                    orchestrator.refreshForegroundWakeMonitor()
                }
                .onOpenURL { url in
                    if url.isFileURL {
                        orchestrator.handleIncomingFileURL(url)
                    } else {
                        orchestrator.handleDeepLink(url)
                    }
                }
                .onChange(of: scenePhase) { _, phase in
                    if phase == .active {
                        orchestrator.refreshForegroundWakeMonitor()
                    } else if phase == .background {
                        orchestrator.voiceCapture.stopMonitor()
                    }
                }
        }
    }
}
