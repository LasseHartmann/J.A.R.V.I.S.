import AVFoundation
import Contacts
import EventKit
import Foundation
import UIKit

/// Live Apple device telemetry (universal for all iPads & iPhones).
enum AppleDeviceTelemetry {
    @MainActor
    static func snapshot() -> (summary: String, batteryPct: Int, charging: Bool, deviceName: String) {
        let dev = UIDevice.current
        dev.isBatteryMonitoringEnabled = true
        let level = dev.batteryLevel >= 0 ? Int(round(dev.batteryLevel * 100)) : 100
        let charging = dev.batteryState == .charging || dev.batteryState == .full
        let thermal: String
        switch ProcessInfo.processInfo.thermalState {
        case .nominal: thermal = "Nominal"
        case .fair: thermal = "Warm"
        case .serious: thermal = "Hot"
        case .critical: thermal = "Critical"
        @unknown default: thermal = "Nominal"
        }
        let attrs = try? FileManager.default.attributesOfFileSystem(forPath: NSHomeDirectory())
        let freeBytes = (attrs?[.systemFreeSize] as? NSNumber)?.doubleValue ?? 0
        let freeGb = freeBytes / (1024.0 * 1024.0 * 1024.0)
        let model = dev.model
        let os = "\(dev.systemName) \(dev.systemVersion)"
        let name = dev.name.isEmpty ? model : dev.name
        let summary = String(
            format: "Device: %@ (%@) | Battery: %d%% (%@) | Thermal: %@ | Free storage: %.1f GB",
            model, os, level, charging ? "charging" : "on battery", thermal, freeGb
        )
        return (summary, level, charging, name)
    }
}

/// Headless rear/front single-frame JPEG capture using AVFoundation.
final class CameraCaptureHelper: NSObject, AVCapturePhotoCaptureDelegate, @unchecked Sendable {
    private var session: AVCaptureSession?
    private var continuation: CheckedContinuation<Data?, Never>?
    private var retainedSelf: CameraCaptureHelper?
    private let lock = NSLock()

    static func captureJPEG(lens: String = "back") async -> Data? {
        let status = AVCaptureDevice.authorizationStatus(for: .video)
        if status == .notDetermined {
            let granted = await AVCaptureDevice.requestAccess(for: .video)
            if !granted { return nil }
        } else if status != .authorized {
            return nil
        }

        let position: AVCaptureDevice.Position = (lens.lowercased() == "front" || lens.lowercased() == "selfie") ? .front : .back
        guard let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: position)
                ?? AVCaptureDevice.default(for: .video) else {
            return nil
        }

        let helper = CameraCaptureHelper()
        return await helper.capture(device: device)
    }

    private func capture(device: AVCaptureDevice) async -> Data? {
        await withCheckedContinuation { (cont: CheckedContinuation<Data?, Never>) in
            DispatchQueue.global(qos: .userInitiated).async {
                let captureSession = AVCaptureSession()
                captureSession.sessionPreset = .photo
                let output = AVCapturePhotoOutput()
                guard let input = try? AVCaptureDeviceInput(device: device),
                      captureSession.canAddInput(input),
                      captureSession.canAddOutput(output) else {
                    cont.resume(returning: nil)
                    return
                }
                captureSession.addInput(input)
                captureSession.addOutput(output)

                self.lock.lock()
                self.session = captureSession
                self.continuation = cont
                self.retainedSelf = self
                self.lock.unlock()

                captureSession.startRunning()
                // Brief auto-exposure settle
                DispatchQueue.global(qos: .userInitiated).asyncAfter(deadline: .now() + 0.35) {
                    let settings = AVCapturePhotoSettings()
                    output.capturePhoto(with: settings, delegate: self)
                }
                // Safety timeout
                DispatchQueue.global(qos: .userInitiated).asyncAfter(deadline: .now() + 5.0) {
                    self.finish(with: nil)
                }
            }
        }
    }

    func photoOutput(_ output: AVCapturePhotoOutput, didFinishProcessingPhoto photo: AVCapturePhoto, error: Error?) {
        guard error == nil, let raw = photo.fileDataRepresentation() else {
            finish(with: nil)
            return
        }
        // Downscale cleanly to <= 1280px JPEG for fast Vision analysis
        if let img = UIImage(data: raw), let resized = Self.resizeIfNeeded(img, maxDim: 1280),
           let jpeg = resized.jpegData(compressionQuality: 0.80) {
            finish(with: jpeg)
        } else {
            finish(with: raw)
        }
    }

    private func finish(with data: Data?) {
        lock.lock()
        let cont = continuation
        continuation = nil
        let sess = session
        session = nil
        retainedSelf = nil
        lock.unlock()
        sess?.stopRunning()
        cont?.resume(returning: data)
    }

    static func resizeIfNeeded(_ image: UIImage, maxDim: CGFloat) -> UIImage? {
        let longest = max(image.size.width, image.size.height)
        guard longest > maxDim else { return image }
        let scale = maxDim / longest
        let newSize = CGSize(width: max(1, image.size.width * scale), height: max(1, image.size.height * scale))
        let renderer = UIGraphicsImageRenderer(size: newSize)
        return renderer.image { _ in
            image.draw(in: CGRect(origin: .zero, size: newSize))
        }
    }
}

// MARK: - Native Apple Tools

struct GetDeviceDiagnosticsTool: JarvisTool {
    let spec = ToolSpec(
        name: "get_device_diagnostics",
        description: "Returns live Apple device diagnostics: battery %, charging state, thermal status, OS version, and free storage.",
        riskLevel: .safe,
        params: []
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let snap = await AppleDeviceTelemetry.snapshot()
        return .ok(snap.summary)
    }
}

struct GetCalendarEventsTool: JarvisTool {
    let spec = ToolSpec(
        name: "get_calendar_events",
        description: "Reads upcoming Apple Calendar events for the next N days (default 2).",
        riskLevel: .safe,
        params: [ToolParamSpec("days_ahead", "integer", "Number of days ahead to query (1-14, default 2).")]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let store = EKEventStore()
        do {
            let granted = try await store.requestFullAccessToEvents()
            guard granted else { return .fail("Calendar access is not granted. Allow Calendar permission in iOS Settings.") }
        } catch {
            return .fail("Calendar permission error: \(error.localizedDescription)")
        }
        let days = max(1, min(14, (args["days_ahead"] as? Int) ?? 2))
        let start = Date()
        let end = Calendar.current.date(byAdding: .day, value: days, to: start) ?? start.addingTimeInterval(Double(days) * 86400)
        let pred = store.predicateForEvents(withStart: start, end: end, calendars: nil)
        let events = store.events(matching: pred).sorted { $0.startDate < $1.startDate }
        if events.isEmpty {
            return .ok("No calendar events scheduled in the next \(days) day(s).")
        }
        let fmt = DateFormatter()
        fmt.dateFormat = "EEE MMM d, HH:mm"
        let lines = events.prefix(15).map { ev -> String in
            let loc = (ev.location?.isEmpty == false) ? " @ \(ev.location!)" : ""
            return "- \(fmt.string(from: ev.startDate)): \(ev.title ?? "Untitled")\(loc)"
        }
        return .ok("Upcoming calendar events:\n" + lines.joined(separator: "\n"))
    }
}

struct CreateCalendarEventTool: JarvisTool {
    let spec = ToolSpec(
        name: "create_calendar_event",
        description: "Creates a new event in Apple Calendar.",
        riskLevel: .sensitive,
        params: [
            ToolParamSpec("title", "string", "Event title.", required: true),
            ToolParamSpec("start_iso", "string", "Start date/time in ISO-8601 (e.g. 2026-12-05T14:00:00).", required: true),
            ToolParamSpec("duration_minutes", "integer", "Duration in minutes (default 60)."),
            ToolParamSpec("location", "string", "Optional location or address.")
        ]
    )

    func confirmationSummary(args: [String: Any]) -> String {
        "add '\((args["title"] as? String) ?? "event")' to Apple Calendar"
    }

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        guard let title = (args["title"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !title.isEmpty,
              let startRaw = args["start_iso"] as? String,
              let startDate = Self.parseDate(startRaw) else {
            return .fail("Provide a valid 'title' and ISO-8601 'start_iso'.")
        }
        let store = EKEventStore()
        do {
            guard try await store.requestFullAccessToEvents() else {
                return .fail("Calendar access denied.")
            }
            let ev = EKEvent(eventStore: store)
            ev.title = title
            ev.startDate = startDate
            let mins = max(5, min(720, (args["duration_minutes"] as? Int) ?? 60))
            ev.endDate = startDate.addingTimeInterval(Double(mins) * 60.0)
            ev.location = args["location"] as? String
            ev.calendar = store.defaultCalendarForNewEvents
            try store.save(ev, span: .thisEvent)
            return .ok("Added '\(title)' to Apple Calendar.")
        } catch {
            return .fail("Failed to save calendar event: \(error.localizedDescription)")
        }
    }

    static func parseDate(_ raw: String) -> Date? {
        let iso = ISO8601DateFormatter()
        iso.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let d = iso.date(from: raw) { return d }
        iso.formatOptions = [.withInternetDateTime]
        if let d = iso.date(from: raw) { return d }
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        for fmt in ["yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd'T'HH:mm"] {
            df.dateFormat = fmt
            if let d = df.date(from: raw) { return d }
        }
        return nil
    }
}

struct ListAppleRemindersTool: JarvisTool {
    let spec = ToolSpec(
        name: "list_apple_reminders",
        description: "Lists incomplete tasks from the native Apple Reminders app.",
        riskLevel: .safe,
        params: []
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let store = EKEventStore()
        do {
            guard try await store.requestFullAccessToReminders() else {
                return .fail("Reminders access is not granted.")
            }
        } catch {
            return .fail("Reminders permission error: \(error.localizedDescription)")
        }
        let pred = store.predicateForIncompleteReminders(withDueDateStarting: nil, ending: nil, calendars: nil)
        let items: [EKReminder] = await withCheckedContinuation { cont in
            store.fetchReminders(matching: pred) { list in
                cont.resume(returning: list ?? [])
            }
        }
        if items.isEmpty { return .ok("No incomplete Apple Reminders.") }
        let lines = items.prefix(20).map { "- \($0.title ?? "Untitled")" }
        return .ok("Apple Reminders (\(items.count)):\n" + lines.joined(separator: "\n"))
    }
}

struct CreateAppleReminderTool: JarvisTool {
    let spec = ToolSpec(
        name: "create_apple_reminder",
        description: "Adds a new task into the native Apple Reminders app.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("title", "string", "Reminder title.", required: true),
            ToolParamSpec("notes", "string", "Optional extra notes.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        guard let title = (args["title"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !title.isEmpty else {
            return .fail("Missing reminder title.")
        }
        let store = EKEventStore()
        do {
            guard try await store.requestFullAccessToReminders() else {
                return .fail("Reminders permission denied.")
            }
            let rem = EKReminder(eventStore: store)
            rem.title = title
            rem.notes = args["notes"] as? String
            rem.calendar = store.defaultCalendarForNewReminders()
            try store.save(rem, commit: true)
            return .ok("Added '\(title)' to Apple Reminders.")
        } catch {
            return .fail("Could not create reminder: \(error.localizedDescription)")
        }
    }
}

struct FindContactTool: JarvisTool {
    let spec = ToolSpec(
        name: "find_contact",
        description: "Searches the device's Apple Contacts by name and returns phone numbers and email addresses.",
        riskLevel: .safe,
        params: [ToolParamSpec("query", "string", "Contact name to search.", required: true)]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        guard let query = (args["query"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !query.isEmpty else {
            return .fail("Missing contact search query.")
        }
        let store = CNContactStore()
        do {
            let granted = try await store.requestAccess(for: .contacts)
            guard granted else { return .fail("Contacts permission denied.") }
            let keys: [CNKeyDescriptor] = [
                CNContactGivenNameKey as CNKeyDescriptor,
                CNContactFamilyNameKey as CNKeyDescriptor,
                CNContactPhoneNumbersKey as CNKeyDescriptor,
                CNContactEmailAddressesKey as CNKeyDescriptor
            ]
            let pred = CNContact.predicateForContacts(matchingName: query)
            let matches = try store.unifiedContacts(matching: pred, keysToFetch: keys)
            if matches.isEmpty { return .ok("No contacts matched '\(query)'.") }
            let lines = matches.prefix(8).map { c -> String in
                let full = "\(c.givenName) \(c.familyName)".trimmingCharacters(in: .whitespaces)
                let phones = c.phoneNumbers.map { $0.value.stringValue }.joined(separator: ", ")
                let emails = c.emailAddresses.map { $0.value as String }.joined(separator: ", ")
                return "- \(full): phones=[\(phones)] emails=[\(emails)]"
            }
            return .ok("Matched contacts:\n" + lines.joined(separator: "\n"))
        } catch {
            return .fail("Contact lookup failed: \(error.localizedDescription)")
        }
    }
}

struct OpenUrlTool: JarvisTool {
    let spec = ToolSpec(
        name: "open_url",
        description: "Opens a web URL or app deep link in Safari or the handling app.",
        riskLevel: .safe,
        params: [ToolParamSpec("url", "string", "URL or domain to open.", required: true)]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        var raw = ((args["url"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty else { return .fail("Missing URL.") }
        if !raw.contains("://") { raw = "https://\(raw)" }
        guard let url = URL(string: raw) else { return .fail("Invalid URL '\(raw)'.") }
        let opened = await MainActor.run { () -> Bool in
            guard UIApplication.shared.canOpenURL(url) || raw.hasPrefix("http") else { return false }
            UIApplication.shared.open(url)
            return true
        }
        return opened ? .ok("Opened \(raw).") : .fail("Could not open \(raw).")
    }
}

struct NavigateToTool: JarvisTool {
    let spec = ToolSpec(
        name: "navigate_to",
        description: "Launches turn-by-turn directions in Apple Maps or Google Maps to a destination.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("destination", "string", "Destination name or address.", required: true),
            ToolParamSpec("mode", "string", "Travel mode.", enumValues: ["driving", "walking", "transit", "bicycling"])
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let dest = ((args["destination"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !dest.isEmpty else { return .fail("Missing destination.") }
        let mode = ((args["mode"] as? String) ?? "driving").lowercased()
        let enc = dest.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? dest
        let dirFlag: String
        switch mode {
        case "walking": dirFlag = "w"
        case "transit": dirFlag = "r"
        default: dirFlag = "d"
        }
        guard let appleUrl = URL(string: "http://maps.apple.com/?daddr=\(enc)&dirflg=\(dirFlag)") else {
            return .fail("Invalid destination.")
        }
        await MainActor.run { UIApplication.shared.open(appleUrl) }
        return .ok("Started Maps \(mode) directions to \(dest).")
    }
}

struct PlayMusicTool: JarvisTool {
    let spec = ToolSpec(
        name: "play_music",
        description: "Opens Spotify, Apple Music, or YouTube directly to search/play a song, artist, or video.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("query", "string", "Song, artist, playlist, or video query.", required: true),
            ToolParamSpec("app", "string", "Preferred music/video service.", enumValues: ["spotify", "apple_music", "youtube"])
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let query = ((args["query"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !query.isEmpty else { return .fail("Missing music query.") }
        let app = ((args["app"] as? String) ?? "spotify").lowercased()
        let settings = ctx.settingsProvider()
        let spotifyConnected = !settings.spotifyClientId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && !ctx.keychain.getSecret(.spotifyRefreshToken).trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        if app == "spotify" && spotifyConnected {
            let res = await SpotifyControlTool().execute(args: ["action": "play", "query": query], ctx: ctx)
            if res.success {
                return res
            }
        }
        let (nativeUrl, webUrl) = Self.resolveUrls(app: app, query: query)
        let opened = await MainActor.run { () -> Bool in
            if let native = nativeUrl, UIApplication.shared.canOpenURL(native) {
                UIApplication.shared.open(native)
                return true
            }
            if let web = webUrl {
                UIApplication.shared.open(web)
                return true
            }
            return false
        }
        return opened ? .ok("Opened \(app) for '\(query)'.") : .fail("Could not open \(app) for '\(query)'.")
    }

    static func resolveUrls(app: String, query: String) -> (native: URL?, web: URL?) {
        let allowed = CharacterSet.urlQueryAllowed.subtracting(CharacterSet(charactersIn: "&=+?#"))
        let enc = query.addingPercentEncoding(withAllowedCharacters: allowed) ?? query
        switch app.lowercased() {
        case "apple_music":
            return (
                URL(string: "music://music.apple.com/search?term=\(enc)"),
                URL(string: "https://music.apple.com/search?term=\(enc)")
            )
        case "youtube":
            return (
                URL(string: "youtube://www.youtube.com/results?search_query=\(enc)"),
                URL(string: "https://www.youtube.com/results?search_query=\(enc)")
            )
        default:
            return (
                URL(string: "spotify:search:\(enc)"),
                URL(string: "https://open.spotify.com/search/\(enc)")
            )
        }
    }
}

struct ComposeMessageTool: JarvisTool {
    let spec = ToolSpec(
        name: "compose_message",
        description: "Opens Messages (iMessage/SMS), WhatsApp, FaceTime, or Mail pre-filled for a recipient.",
        riskLevel: .sensitive,
        params: [
            ToolParamSpec("channel", "string", "Messaging/call channel.", required: true, enumValues: ["imessage", "whatsapp", "facetime", "facetime_audio", "mail"]),
            ToolParamSpec("recipient", "string", "Phone number or email address.", required: true),
            ToolParamSpec("text", "string", "Optional pre-filled message text or email subject.")
        ]
    )

    func confirmationSummary(args: [String: Any]) -> String {
        let ch = (args["channel"] as? String) ?? "message"
        let rec = (args["recipient"] as? String) ?? "recipient"
        return "open \(ch) to \(rec)"
    }

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let ch = ((args["channel"] as? String) ?? "imessage").lowercased()
        let recipient = ((args["recipient"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let text = ((args["text"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !recipient.isEmpty else { return .fail("Missing recipient phone/email.") }
        let cleanNum = recipient.filter { $0.isNumber || $0 == "+" }
        let encText = text.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? ""
        let urlStr: String
        switch ch {
        case "whatsapp":
            urlStr = "https://wa.me/\(cleanNum.replacingOccurrences(of: "+", with: ""))?text=\(encText)"
        case "facetime":
            urlStr = "facetime://\(recipient)"
        case "facetime_audio":
            urlStr = "facetime-audio://\(recipient)"
        case "mail":
            urlStr = "mailto:\(recipient)?subject=\(encText)"
        default:
            urlStr = "sms:\(cleanNum)&body=\(encText)"
        }
        guard let url = URL(string: urlStr) else { return .fail("Invalid recipient URI.") }
        await MainActor.run { UIApplication.shared.open(url) }
        return .ok("Opened \(ch) for \(recipient).")
    }
}

struct ClipboardReadTool: JarvisTool {
    let spec = ToolSpec(
        name: "clipboard_read",
        description: "Reads current text from the iPad/iPhone clipboard.",
        riskLevel: .safe,
        params: []
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let txt = await MainActor.run { UIPasteboard.general.string ?? "" }
        return txt.isEmpty ? .ok("Clipboard is empty.") : .ok(String(txt.prefix(4000)))
    }
}

struct ClipboardWriteTool: JarvisTool {
    let spec = ToolSpec(
        name: "clipboard_write",
        description: "Copies text onto the iPad/iPhone clipboard.",
        riskLevel: .safe,
        params: [ToolParamSpec("text", "string", "Text to copy.", required: true)]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let txt = (args["text"] as? String) ?? ""
        guard !txt.isEmpty else { return .fail("Missing text.") }
        await MainActor.run { UIPasteboard.general.string = txt }
        return .ok("Copied \(txt.count) characters to clipboard.")
    }
}

struct LookWithCameraTool: JarvisTool {
    let spec = ToolSpec(
        name: "look_with_camera",
        description: "Captures a photo using the device's rear or front camera AND also inspects any loaded shared screenshot/photo in parallel (include_shared_image=true default) with Gemini 4 Vision — ONLY for visual identification questions ('what breed is this cat?', 'what car is this?', 'what am I holding?'). NEVER call look_with_camera to browse/search apps or open files.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("question", "string", "What to inspect, read, solve, or describe.", required: true),
            ToolParamSpec("lens", "string", "Camera lens ('back' or 'front'). Defaults to 'back'.", enumValues: ["back", "front"]),
            ToolParamSpec("include_shared_image", "boolean", "When true (default), also attaches any loaded shared screenshot/photo alongside the camera so both views are checked in one pass. Pass false for camera-only.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let q = ((args["question"] as? String) ?? "Describe what is visible.").trimmingCharacters(in: .whitespacesAndNewlines)
        let lens = ((args["lens"] as? String) ?? "back").lowercased()
        let includeShared = (args["include_shared_image"] as? Bool) ?? true
        let sharedJpeg = includeShared ? ctx.sharedImageProvider() : nil
        let camJpeg = await CameraCaptureHelper.captureJPEG(lens: lens)

        var images: [(label: String, jpegData: Data)] = []
        if let s = sharedJpeg, !s.isEmpty {
            images.append(("Shared Screen / Photo", s))
        }
        if let c = camJpeg, !c.isEmpty {
            images.append(("Device \(lens) Camera", c))
        }
        guard !images.isEmpty else {
            return .fail("Could not capture camera frame. Ensure Camera permission is allowed.")
        }

        let isDual = images.count > 1
        let sys = isDual
            ? "You are J.A.R.V.I.S. Dual-Source Visual Core. Inspect both the Shared Screen/Photo and the Camera frame, identify which view shows what the user is asking about (ignoring irrelevant blank surfaces or UI), and answer concisely in plain text."
            : "You are J.A.R.V.I.S. camera vision. Answer concisely and accurately in plain text."
        let prompt = isDual
            ? "User question: \(q)\nInspect both the Shared Screen/Photo and the Device \(lens) Camera photo and answer directly from whichever view shows the subject."
            : "Captured from \(images[0].label). Question: \(q)"
        do {
            let answer = try await ctx.geminiFactory().analyzeImages(
                images: images,
                prompt: prompt,
                systemInstruction: sys
            )
            return .ok(answer)
        } catch {
            return .fail("Vision error: \(error.localizedDescription)")
        }
    }
}

struct AnalyzeSharedImageTool: JarvisTool {
    let spec = ToolSpec(
        name: "analyze_shared_image",
        description: "Analyzes the latest screenshot, photo, or document page shared into J.A.R.V.I.S. via Share/Open-In or Apple Shortcut (and optionally scans the camera in parallel when include_camera=true).",
        riskLevel: .safe,
        params: [
            ToolParamSpec("question", "string", "What to analyze, summarize, translate, or explain.", required: true),
            ToolParamSpec("include_camera", "boolean", "Optional. Set true to also capture the rear camera in parallel alongside the shared screenshot/photo (default false).")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let includeCamera = (args["include_camera"] as? Bool) ?? false
        let sharedJpeg = ctx.sharedImageProvider()
        let camJpeg = includeCamera ? await CameraCaptureHelper.captureJPEG(lens: "back") : nil

        var images: [(label: String, jpegData: Data)] = []
        if let s = sharedJpeg, !s.isEmpty {
            images.append(("Shared Screen / Photo", s))
        }
        if let c = camJpeg, !c.isEmpty {
            images.append(("Rear Camera", c))
        }
        guard !images.isEmpty else {
            return .fail("No shared image or screenshot is loaded yet. Tap the image icon or use the Screenshot Shortcut.")
        }
        let q = ((args["question"] as? String) ?? "Describe and explain this image.").trimmingCharacters(in: .whitespacesAndNewlines)
        let isDual = images.count > 1
        let sys = isDual
            ? "You are J.A.R.V.I.S. Dual-Source Visual Core. Inspect both the Shared Screen/Photo and Rear Camera, and answer directly from whichever view shows the subject in concise plain text."
            : "You are J.A.R.V.I.S. visual analysis core. Respond clearly and concisely in plain text."
        do {
            let answer = try await ctx.geminiFactory().analyzeImages(
                images: images,
                prompt: q,
                systemInstruction: sys
            )
            return .ok(answer)
        } catch {
            return .fail("Image analysis error: \(error.localizedDescription)")
        }
    }
}

struct RunAppleShortcutTool: JarvisTool {
    let spec = ToolSpec(
        name: "run_apple_shortcut",
        description: "Runs an Apple Shortcut by name via shortcuts:// (use for system brightness, Focus/DND, native Clock timers/alarms, or user-created Shortcuts).",
        riskLevel: .safe,
        params: [
            ToolParamSpec("shortcut_name", "string", "Exact name of the Apple Shortcut to run.", required: true),
            ToolParamSpec("input_text", "string", "Optional text argument passed into the Shortcut.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let name = ((args["shortcut_name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty else { return .fail("Missing shortcut_name.") }
        let encName = name.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? name
        var urlStr = "shortcuts://run-shortcut?name=\(encName)"
        if let inp = (args["input_text"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !inp.isEmpty {
            let encInp = inp.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? inp
            urlStr += "&input=text&text=\(encInp)"
        }
        guard let url = URL(string: urlStr) else { return .fail("Invalid shortcut URL.") }
        await MainActor.run { UIApplication.shared.open(url) }
        return .ok("Triggered Apple Shortcut '\(name)'.")
    }
}
