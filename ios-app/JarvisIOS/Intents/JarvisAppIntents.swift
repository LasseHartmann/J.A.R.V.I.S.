import AppIntents
import Foundation
import UIKit

/// Opens J.A.R.V.I.S. straight into voice listening (Siri, Control Center, Lock Screen, Action Button).
struct SummonJarvisIntent: AppIntent {
    static var title: LocalizedStringResource = "Summon J.A.R.V.I.S."
    static var description = IntentDescription("Opens J.A.R.V.I.S. and starts listening immediately.")
    static var openAppWhenRun: Bool = true

    @MainActor
    func perform() async throws -> some IntentResult {
        JarvisOrchestrator.shared.triggerVoiceSession()
        return .result()
    }
}

/// Runs a text directive through J.A.R.V.I.S. from Siri or Apple Shortcuts and returns the spoken answer.
struct AskJarvisIntent: AppIntent {
    static var title: LocalizedStringResource = "Ask J.A.R.V.I.S."
    static var description = IntentDescription("Send a question or command to J.A.R.V.I.S. (standalone or linked Windows PC).")
    static var openAppWhenRun: Bool = false

    @Parameter(title: "Question or Command")
    var question: String

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let reply = await JarvisOrchestrator.shared.runTextDirective(question, speak: false)
        return .result(dialog: IntentDialog(stringLiteral: reply.isEmpty ? "Completed." : reply))
    }
}

/// Accepts an image (e.g. from Apple's "Take Screenshot" Shortcut action) and analyzes it via Gemini 4 Vision.
struct AnalyzeImageWithJarvisIntent: AppIntent {
    static var title: LocalizedStringResource = "Analyze Image with J.A.R.V.I.S."
    static var description = IntentDescription("Analyze a screenshot or photo using J.A.R.V.I.S. Vision.")
    static var openAppWhenRun: Bool = false

    @Parameter(title: "Image")
    var image: IntentFile

    @Parameter(title: "Question", default: "Describe and explain what is shown in this image.")
    var question: String

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let raw = image.data
        if let uiImg = UIImage(data: raw),
           let resized = CameraCaptureHelper.resizeIfNeeded(uiImg, maxDim: 1440),
           let jpeg = resized.jpegData(compressionQuality: 0.82) {
            JarvisOrchestrator.shared.pendingSharedImage = jpeg
        } else {
            JarvisOrchestrator.shared.pendingSharedImage = raw
        }
        let reply = await JarvisOrchestrator.shared.runTextDirective(question, speak: false)
        return .result(dialog: IntentDialog(stringLiteral: reply.isEmpty ? "Image analyzed." : reply))
    }
}

struct JarvisShortcutsProvider: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: SummonJarvisIntent(),
            phrases: [
                "Summon \(.applicationName)",
                "Talk to \(.applicationName)",
                "Wake \(.applicationName)"
            ],
            shortTitle: "Summon J.A.R.V.I.S.",
            systemImageName: "waveform.circle.fill"
        )
        AppShortcut(
            intent: AskJarvisIntent(),
            phrases: [
                "Ask \(.applicationName) a question"
            ],
            shortTitle: "Ask J.A.R.V.I.S.",
            systemImageName: "sparkles"
        )
    }
}
