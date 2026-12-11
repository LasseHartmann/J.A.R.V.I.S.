import Foundation
import UIKit

// MARK: - Snap & File Data Models (v6.10.0)

struct SnapCapturePlan: Sendable, Equatable {
    let captureSharedScreen: Bool
    let captureCamera: Bool
    let useClipboard: Bool
}

struct SnapCalendarEvent: Sendable, Equatable {
    let summary: String
    let startIso: String
    let endIso: String
    let location: String
    let description: String
}

struct SnapSheetRow: Sendable, Equatable {
    let date: String
    let merchant: String
    let category: String
    let amount: String
    let currency: String
    let notes: String
    let customRow: [String]
}

struct SnapTaskItem: Sendable, Equatable {
    let title: String
    let notes: String
    let dueIso: String
}

struct SnapExtractionResult: Sendable, Equatable {
    let detectedType: String
    let destination: String
    let summaryTitle: String
    let events: [SnapCalendarEvent]
    let sheetRows: [SnapSheetRow]
    let sheetHeaders: [String]
    let tasks: [SnapTaskItem]
    let documentTitle: String
    let documentMarkdown: String
}

/// One-Shot "Snap & File" (v6.10.0):
/// Captures visual context (shared screenshot/photo, camera, both, or clipboard), runs a single
/// structured Gemini Vision JSON extraction pass with exact local date/timezone resolution, and
/// directly files extracted items into Google Calendar, Google Sheets (auto-creating or aligning
/// to existing headers), Google Tasks, Google Docs, or CRDT J.A.R.V.I.S. Notes.
struct SnapAndFileTool: JarvisTool {
    private static let sheetsBase = "https://sheets.googleapis.com/v4/spreadsheets"
    private static let sheetMimeType = "application/vnd.google-apps.spreadsheet"
    static let defaultExpenseHeaders: [String] = ["Date", "Merchant", "Category", "Amount", "Currency", "Notes"]
    private static let maxEventsPerShot = 8
    private static let maxSheetRowsPerShot = 25
    private static let maxTasksPerShot = 12

    private static let extractionSystemPrompt =
        "You are J.A.R.V.I.S. One-Shot Snap & File extraction engine. " +
        "Inspect the provided visual/text input (if both Shared Screen/Photo and Camera are provided, pick whichever shows the actual document/receipt/flyer/list and ignore blank surfaces). " +
        "Return ONLY valid raw JSON matching the requested schema with exact ISO dates/times and zero markdown commentary."

    let spec = ToolSpec(
        name: "snap_and_file",
        description: "One-shot capture from shared screen/photo, camera, or clipboard -> structured Vision extraction -> directly file into Google Calendar, Sheets, Tasks, Docs, or J.A.R.V.I.S. Notes.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("destination", "string", "Target destination: 'auto' (classify receipt->sheets, flyer/event->calendar, checklist->tasks, notes->note), 'calendar', 'sheets', 'tasks', 'docs', or 'note'.", enumValues: ["auto", "calendar", "sheets", "tasks", "docs", "note"]),
            ToolParamSpec("source", "string", "Capture source: 'auto' (uses loaded shared screen/photo and/or rear camera), 'screen', 'camera', 'both', or 'clipboard'.", enumValues: ["auto", "screen", "camera", "both", "clipboard"]),
            ToolParamSpec("target_name", "string", "Optional target Google Sheet title (e.g. 'Expenses'), Google Doc title, Calendar ID, or Note title. Auto-creates Sheet/Doc if missing."),
            ToolParamSpec("instruction", "string", "Optional user focus instruction (e.g. 'log only the total in EUR', 'add Friday event only')."),
            ToolParamSpec("camera", "string", "Camera lens when capturing from camera: 'back' (default) or 'front'.", enumValues: ["back", "front"])
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let requestedDest = GoogleToolsHelper.str(args, "destination", fallback: "auto").lowercased()
        let requestedSource = GoogleToolsHelper.str(args, "source", fallback: "auto").lowercased()
        let targetName = GoogleToolsHelper.str(args, "target_name")
        let instruction = GoogleToolsHelper.str(args, "instruction")
        let lens = GoogleToolsHelper.str(args, "camera", fallback: "back").lowercased() == "front" ? "front" : "back"

        let sharedBytes = ctx.sharedImageProvider()
        let hasShared = (sharedBytes?.isEmpty == false)
        let plan = Self.resolveCapturePlan(source: requestedSource, instruction: instruction, hasSharedImage: hasShared)

        var images: [(label: String, jpegData: Data)] = []
        var capturedSources: [String] = []
        var clipboardText = ""

        if plan.useClipboard {
            clipboardText = await MainActor.run {
                (UIPasteboard.general.string ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            }
            guard !clipboardText.isEmpty else {
                return .fail("Clipboard is empty. Copy text first or use source='camera'/'screen'.")
            }
            capturedSources.append("clipboard")
        } else {
            if plan.captureSharedScreen, let s = sharedBytes, !s.isEmpty {
                images.append(("Shared Screen / Photo", s))
                capturedSources.append("screen")
            }
            if plan.captureCamera {
                if let c = await CameraCaptureHelper.captureJPEG(lens: lens), !c.isEmpty {
                    images.append((lens == "front" ? "Front Camera" : "Rear Camera", c))
                    capturedSources.append("camera")
                }
            }
            guard !images.isEmpty else {
                return .fail("Snap & File could not capture an image. Share a screenshot/photo or grant Camera permission.")
            }
        }

        let prompt = Self.buildExtractionPrompt(
            now: Date(),
            requestedDestination: requestedDest,
            targetName: targetName,
            instruction: instruction,
            capturedSources: capturedSources,
            clipboardText: clipboardText
        )

        let rawJson: String
        do {
            rawJson = try await ctx.geminiFactory().analyzeImages(
                images: images,
                prompt: prompt,
                systemInstruction: Self.extractionSystemPrompt
            )
        } catch {
            return .fail("Snap & File extraction failed: \(error.localizedDescription)")
        }

        guard let extracted = Self.parseExtractionJson(rawJson) else {
            return .fail("Snap & File could not extract structured items from what was captured.")
        }

        let finalDest = Self.resolveDestination(requestedDestination: requestedDest, extracted: extracted)
        let settings = ctx.settingsProvider()
        let googleConnected = !settings.googleClientId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && !ctx.keychain.getSecret(.googleRefreshToken).trimmingCharacters(in: .whitespacesAndNewlines).isEmpty

        switch finalDest {
        case "calendar":
            return await fileToCalendar(extracted: extracted, targetName: targetName, googleConnected: googleConnected, sources: capturedSources, ctx: ctx)
        case "sheets":
            return await fileToSheets(extracted: extracted, targetName: targetName, googleConnected: googleConnected, sources: capturedSources, ctx: ctx, settings: settings)
        case "tasks":
            return await fileToTasks(extracted: extracted, googleConnected: googleConnected, sources: capturedSources, ctx: ctx)
        case "docs":
            return await fileToDocs(extracted: extracted, targetName: targetName, googleConnected: googleConnected, sources: capturedSources, ctx: ctx)
        default:
            return fileToNote(extracted: extracted, targetName: targetName, sources: capturedSources, ctx: ctx)
        }
    }

    // MARK: - Filing Executors

    private func fileToCalendar(
        extracted: SnapExtractionResult,
        targetName: String,
        googleConnected: Bool,
        sources: [String],
        ctx: ToolRuntimeContext
    ) async -> ToolExecutionOutput {
        let events = Array(extracted.events.prefix(Self.maxEventsPerShot))
        guard !events.isEmpty else {
            return .fail("No calendar event with a recognizable date/time was found in the capture.")
        }

        if googleConnected {
            let calTool = GoogleCalendarTool()
            let calId = (targetName.contains("@") || targetName.lowercased() == "primary") ? targetName : "primary"
            var labels: [String] = []
            var lastErr = ""
            for ev in events {
                var a: [String: Any] = [
                    "action": "create_event",
                    "calendar_id": calId,
                    "summary": ev.summary,
                    "start_iso": ev.startIso
                ]
                if !ev.endIso.isEmpty { a["end_iso"] = ev.endIso }
                if !ev.location.isEmpty { a["location"] = ev.location }
                if !ev.description.isEmpty { a["description"] = ev.description }
                let out = await calTool.execute(args: a, ctx: ctx)
                if out.success {
                    let loc = ev.location.isEmpty ? "" : " at \(ev.location)"
                    labels.append("'\(ev.summary)' (\(ev.startIso)\(loc))")
                } else {
                    lastErr = out.message
                }
            }
            if !labels.isEmpty {
                return .ok(labels.count == 1
                    ? "Added \(labels[0]) to Google Calendar."
                    : "Added \(labels.count) events to Google Calendar: \(labels.joined(separator: "; ")).")
            }
            return .fail("Failed to add event(s) to Google Calendar: \(lastErr)")
        }

        // Fallback to native Apple Calendar (EventKit) if available, else CRDT Note
        let appleCal = CreateCalendarEventTool()
        var appleLabels: [String] = []
        for ev in events {
            var a: [String: Any] = ["title": ev.summary, "start_iso": ev.startIso]
            if !ev.endIso.isEmpty { a["end_iso"] = ev.endIso }
            if !ev.location.isEmpty { a["location"] = ev.location }
            if !ev.description.isEmpty { a["notes"] = ev.description }
            let out = await appleCal.execute(args: a, ctx: ctx)
            if out.success { appleLabels.append(ev.summary) }
        }
        if !appleLabels.isEmpty {
            return .ok("Added \(appleLabels.count) event(s) to Apple Calendar: \(appleLabels.joined(separator: ", ")).")
        }

        let md = events.map { ev -> String in
            let loc = ev.location.isEmpty ? "" : " (\(ev.location))"
            return "- **\(ev.summary)** — \(ev.startIso)\(loc)"
        }.joined(separator: "\n")
        let title = targetName.isEmpty ? (extracted.summaryTitle.isEmpty ? events[0].summary : extracted.summaryTitle) : targetName
        _ = saveLocalNote(title: title, contentMd: md, notebook: "Schedule", tags: ["snap-and-file", "calendar"], sources: sources, ctx: ctx)
        return .ok("Saved \(events.count) extracted event(s) into J.A.R.V.I.S. Note '\(title)'. Connect Google Workspace in Settings to file directly into Google Calendar.")
    }

    private func fileToSheets(
        extracted: SnapExtractionResult,
        targetName: String,
        googleConnected: Bool,
        sources: [String],
        ctx: ToolRuntimeContext,
        settings: JarvisSettings
    ) async -> ToolExecutionOutput {
        let rows = Array(extracted.sheetRows.prefix(Self.maxSheetRowsPerShot))
        guard !rows.isEmpty else {
            return .fail("No receipt, expense, or tabular rows could be extracted from the capture.")
        }
        let sheetTitle = !targetName.isEmpty
            ? targetName
            : (extracted.detectedType == "receipt_expense" ? "Expenses" : (extracted.summaryTitle.isEmpty ? "Expenses" : extracted.summaryTitle))
        let defaultHeaders = extracted.sheetHeaders.isEmpty ? Self.defaultExpenseHeaders : extracted.sheetHeaders

        if googleConnected {
            let client = GoogleWorkspaceClient.shared
            do {
                var sheetId = ""
                var resolvedTitle = sheetTitle
                var autoCreated = false
                var existingHeaders: [String] = []

                if let hit = try await client.driveFindFirstByNameAndMime(
                    nameQuery: sheetTitle,
                    mimeType: Self.sheetMimeType,
                    keychain: ctx.keychain,
                    settings: settings
                ) {
                    sheetId = hit.id
                    resolvedTitle = hit.name
                    let encId = GoogleToolsHelper.urlPathSegment(sheetId)
                    let hdrUrl = "\(Self.sheetsBase)/\(encId)/values/A1:Z1"
                    let hdrResp = try await client.send(method: "GET", urlString: hdrUrl, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                    if (200...299).contains(hdrResp.status),
                       let vals = hdrResp.jsonDict()?["values"] as? [[Any]],
                       let firstRow = vals.first {
                        existingHeaders = firstRow.map { String(describing: $0).trimmingCharacters(in: .whitespacesAndNewlines) }
                    }
                } else {
                    let payload: [String: Any] = ["properties": ["title": sheetTitle]]
                    let body = try JSONSerialization.data(withJSONObject: payload)
                    let createResp = try await client.send(method: "POST", urlString: Self.sheetsBase, body: body, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                    guard (200...299).contains(createResp.status),
                          let createdId = createResp.jsonDict()?["spreadsheetId"] as? String,
                          !createdId.isEmpty else {
                        return .fail("Could not create Google Sheet '\(sheetTitle)': \(createResp.googleErrorMessage())")
                    }
                    sheetId = createdId
                    autoCreated = true
                }

                let hasHeaders = existingHeaders.contains(where: { !$0.isEmpty })
                let activeHeaders = hasHeaders ? existingHeaders : defaultHeaders
                var rowsPayload: [[String]] = hasHeaders ? [] : [defaultHeaders]
                var previews: [String] = []
                for row in rows {
                    rowsPayload.append(Self.alignRowToExistingHeaders(activeHeaders, row: row))
                    let p = [row.merchant, row.amount, row.currency].filter { !$0.isEmpty }.joined(separator: " ")
                    if !p.isEmpty { previews.append(p) }
                }

                let encId = GoogleToolsHelper.urlPathSegment(sheetId)
                let appendUrl = "\(Self.sheetsBase)/\(encId)/values/A1:append?valueInputOption=USER_ENTERED&insertDataOption=INSERT_ROWS"
                let appendBody = try JSONSerialization.data(withJSONObject: ["values": rowsPayload])
                let appendResp = try await client.send(method: "POST", urlString: appendUrl, body: appendBody, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(appendResp.status) else {
                    return .fail("Failed to log row(s) to Google Sheet '\(resolvedTitle)': \(appendResp.googleErrorMessage())")
                }

                let createdNote = autoCreated ? " (created new sheet)" : ""
                let detail = previews.prefix(3).joined(separator: ", ")
                if rows.count == 1 && !detail.isEmpty {
                    return .ok("Logged \(detail) into Google Sheet '\(resolvedTitle)'\(createdNote).")
                }
                return .ok("Logged \(rows.count) row(s) into Google Sheet '\(resolvedTitle)'\(createdNote)\(detail.isEmpty ? "" : ": \(detail)").")
            } catch {
                return .fail("Google Sheets filing error: \(error.localizedDescription)")
            }
        }

        var mdLines = [
            "| " + defaultHeaders.joined(separator: " | ") + " |",
            "| " + defaultHeaders.map { _ in "---" }.joined(separator: " | ") + " |"
        ]
        for row in rows {
            let aligned = Self.alignRowToExistingHeaders(defaultHeaders, row: row)
            mdLines.append("| " + aligned.map { $0.replacingOccurrences(of: "|", with: "/") }.joined(separator: " | ") + " |")
        }
        _ = saveLocalNote(title: sheetTitle, contentMd: mdLines.joined(separator: "\n"), notebook: "Finance", tags: ["snap-and-file", "expenses"], sources: sources, ctx: ctx)
        return .ok("Google Sheets isn't connected yet, so I logged \(rows.count) row(s) as a table in J.A.R.V.I.S. Note '\(sheetTitle)'.")
    }

    private func fileToTasks(
        extracted: SnapExtractionResult,
        googleConnected: Bool,
        sources: [String],
        ctx: ToolRuntimeContext
    ) async -> ToolExecutionOutput {
        let tasks = Array(extracted.tasks.prefix(Self.maxTasksPerShot))
        guard !tasks.isEmpty else {
            return .fail("No actionable tasks or checklist items were found in the capture.")
        }

        if googleConnected {
            let tasksTool = GoogleTasksTool()
            var titles: [String] = []
            var lastErr = ""
            for t in tasks {
                var a: [String: Any] = ["action": "create_task", "title": t.title]
                if !t.notes.isEmpty { a["notes"] = t.notes }
                if !t.dueIso.isEmpty { a["due_iso"] = t.dueIso }
                let out = await tasksTool.execute(args: a, ctx: ctx)
                if out.success { titles.append(t.title) } else { lastErr = out.message }
            }
            if !titles.isEmpty {
                return .ok(titles.count == 1
                    ? "Added '\(titles[0])' to Google Tasks."
                    : "Added \(titles.count) tasks to Google Tasks: \(titles.prefix(4).joined(separator: ", "))\(titles.count > 4 ? ", ..." : "").")
            }
            return .fail("Failed to add Google Tasks: \(lastErr)")
        }

        let md = tasks.map { t -> String in
            let due = t.dueIso.isEmpty ? "" : " (due \(t.dueIso))"
            let notes = t.notes.isEmpty ? "" : " — \(t.notes)"
            return "- [ ] \(t.title)\(due)\(notes)"
        }.joined(separator: "\n")
        let title = extracted.summaryTitle.isEmpty ? "Snapped Tasks" : extracted.summaryTitle
        _ = saveLocalNote(title: title, contentMd: md, notebook: "Tasks", tags: ["snap-and-file", "tasks"], sources: sources, ctx: ctx)
        return .ok("Google Tasks isn't connected yet, so I saved \(tasks.count) task(s) as a checklist in J.A.R.V.I.S. Note '\(title)'.")
    }

    private func fileToDocs(
        extracted: SnapExtractionResult,
        targetName: String,
        googleConnected: Bool,
        sources: [String],
        ctx: ToolRuntimeContext
    ) async -> ToolExecutionOutput {
        let body = extracted.documentMarkdown.isEmpty ? Self.synthesizeFallbackMarkdown(extracted) : extracted.documentMarkdown
        guard !body.isEmpty else {
            return .fail("No readable text could be extracted for Google Docs.")
        }
        let docTitle = !targetName.isEmpty
            ? targetName
            : (!extracted.documentTitle.isEmpty ? extracted.documentTitle : (!extracted.summaryTitle.isEmpty ? extracted.summaryTitle : "J.A.R.V.I.S. Capture"))

        if googleConnected {
            let docsTool = GoogleDocsTool()
            return await docsTool.execute(args: ["action": "append", "title": docTitle, "content": body], ctx: ctx)
        }

        _ = saveLocalNote(title: docTitle, contentMd: body, notebook: "Inbox", tags: ["snap-and-file", "document"], sources: sources, ctx: ctx)
        return .ok("Google Docs isn't connected yet, so I saved the captured content into J.A.R.V.I.S. Note '\(docTitle)'.")
    }

    private func fileToNote(
        extracted: SnapExtractionResult,
        targetName: String,
        sources: [String],
        ctx: ToolRuntimeContext
    ) -> ToolExecutionOutput {
        let body = extracted.documentMarkdown.isEmpty ? Self.synthesizeFallbackMarkdown(extracted) : extracted.documentMarkdown
        guard !body.isEmpty else {
            return .fail("No readable content could be extracted to save as a note.")
        }
        let title = !targetName.isEmpty
            ? targetName
            : (!extracted.documentTitle.isEmpty ? extracted.documentTitle : (!extracted.summaryTitle.isEmpty ? extracted.summaryTitle : "Snapped Note"))
        _ = saveLocalNote(title: title, contentMd: body, notebook: "Inbox", tags: ["snap-and-file", extracted.detectedType.isEmpty ? "capture" : extracted.detectedType], sources: sources, ctx: ctx)
        return .ok("Saved '\(title)' to J.A.R.V.I.S. Notes.")
    }

    private func saveLocalNote(
        title: String,
        contentMd: String,
        notebook: String,
        tags: [String],
        sources: [String],
        ctx: ToolRuntimeContext
    ) -> JarvisNote {
        ctx.store.upsertNote(
            title: title,
            contentMd: contentMd,
            notebook: notebook,
            tags: tags,
            sourceContext: "snap_and_file:\(sources.joined(separator: "+"))"
        )
    }

    // MARK: - Pure Testable Helpers

    static func resolveCapturePlan(
        source: String,
        instruction: String = "",
        hasSharedImage: Bool = false
    ) -> SnapCapturePlan {
        let s = source.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        switch s {
        case "clipboard":
            return SnapCapturePlan(captureSharedScreen: false, captureCamera: false, useClipboard: true)
        case "screen":
            return SnapCapturePlan(captureSharedScreen: true, captureCamera: false, useClipboard: false)
        case "camera":
            return SnapCapturePlan(captureSharedScreen: false, captureCamera: true, useClipboard: false)
        case "both":
            return SnapCapturePlan(captureSharedScreen: true, captureCamera: true, useClipboard: false)
        default:
            let lower = instruction.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let cameraCues = ["camera", "kamera", "holding", "in my hand", "on my desk", "whiteboard", "tafel", "printed", "paper", "physical", "in front of me", "vor mir"]
            let screenCues = ["on screen", "screenshot", "shared image", "this webpage", "this page", "this email", "auf dem bildschirm", "diese seite"]
            let wantsCam = cameraCues.contains(where: { lower.contains($0) })
            let wantsScr = screenCues.contains(where: { lower.contains($0) })
            if wantsCam && !wantsScr {
                return SnapCapturePlan(captureSharedScreen: false, captureCamera: true, useClipboard: false)
            }
            if wantsScr && !wantsCam && hasSharedImage {
                return SnapCapturePlan(captureSharedScreen: true, captureCamera: false, useClipboard: false)
            }
            if hasSharedImage {
                return SnapCapturePlan(captureSharedScreen: true, captureCamera: true, useClipboard: false)
            }
            return SnapCapturePlan(captureSharedScreen: false, captureCamera: true, useClipboard: false)
        }
    }

    static func buildExtractionPrompt(
        now: Date,
        requestedDestination: String,
        targetName: String,
        instruction: String,
        capturedSources: [String],
        clipboardText: String = ""
    ) -> String {
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.dateFormat = "yyyy-MM-dd"
        let dateStr = df.string(from: now)
        let dayDf = DateFormatter()
        dayDf.locale = Locale(identifier: "en_US_POSIX")
        dayDf.dateFormat = "EEEE"
        let dayName = dayDf.string(from: now)
        let tz = TimeZone.current.identifier

        var lines: [String] = [
            "Current local date: \(dayName), \(dateStr) (timezone: \(tz)).",
            "Captured sources: \(capturedSources.joined(separator: ", ")).",
            "Requested destination: \(requestedDestination) (if 'auto', choose best of: calendar, sheets, tasks, docs, note)."
        ]
        if !targetName.isEmpty { lines.append("Target name/sheet/doc: \(targetName)") }
        if !instruction.isEmpty { lines.append("User focus instruction: \(instruction)") }
        if !clipboardText.isEmpty {
            lines.append("")
            lines.append("CLIPBOARD TEXT:")
            lines.append(String(clipboardText.prefix(6000)))
        }
        lines.append("")
        lines.append("Return ONLY a single raw JSON object with this exact shape:")
        lines.append("""
        {
          "detected_type": "calendar_event|receipt_expense|tasks_list|document|note",
          "destination": "calendar|sheets|tasks|docs|note",
          "summary_title": "Concise title",
          "events": [{"summary": "...", "start_iso": "YYYY-MM-DD or YYYY-MM-DDTHH:MM:SS", "end_iso": "", "location": "", "description": ""}],
          "sheet_headers": ["Date", "Merchant", "Category", "Amount", "Currency", "Notes"],
          "sheet_rows": [{"date": "YYYY-MM-DD", "merchant": "...", "category": "...", "amount": "12.50", "currency": "EUR", "notes": "...", "custom_row": []}],
          "tasks": [{"title": "...", "notes": "", "due_iso": ""}],
          "document": {"title": "Concise title", "markdown": "Clean Markdown content"}
        }
        """)
        lines.append("Resolve relative dates against \(dayName), \(dateStr). For receipts, extract exact total with decimal dot and default date to \(dateStr) if unreadable.")
        return lines.joined(separator: "\n")
    }

    static func parseExtractionJson(_ raw: String) -> SnapExtractionResult? {
        let cleaned = stripJsonFences(raw)
        guard !cleaned.isEmpty,
              let data = cleaned.data(using: .utf8),
              let root = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return nil
        }

        let detectedType = ((root["detected_type"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let destination = ((root["destination"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let summaryTitle = ((root["summary_title"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)

        var events: [SnapCalendarEvent] = []
        if let arr = root["events"] as? [[String: Any]] {
            for o in arr {
                let summary = ((o["summary"] as? String) ?? (o["title"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let startIso = ((o["start_iso"] as? String) ?? (o["start"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                guard !summary.isEmpty, !startIso.isEmpty else { continue }
                events.append(SnapCalendarEvent(
                    summary: summary,
                    startIso: startIso,
                    endIso: ((o["end_iso"] as? String) ?? (o["end"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
                    location: ((o["location"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
                    description: ((o["description"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                ))
            }
        }

        let headers = ((root["sheet_headers"] as? [Any]) ?? [])
            .map { String(describing: $0).trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }

        var sheetRows: [SnapSheetRow] = []
        if let arr = root["sheet_rows"] as? [Any] {
            for item in arr {
                if let o = item as? [String: Any] {
                    let custom = ((o["custom_row"] as? [Any]) ?? []).map { String(describing: $0).trimmingCharacters(in: .whitespacesAndNewlines) }
                    let row = SnapSheetRow(
                        date: ((o["date"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
                        merchant: ((o["merchant"] as? String) ?? (o["store"] as? String) ?? (o["item"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
                        category: ((o["category"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
                        amount: (o["amount"].map { String(describing: $0) } ?? o["total"].map { String(describing: $0) } ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
                        currency: ((o["currency"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
                        notes: ((o["notes"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
                        customRow: custom
                    )
                    if !row.merchant.isEmpty || !row.amount.isEmpty || row.customRow.contains(where: { !$0.isEmpty }) {
                        sheetRows.append(row)
                    }
                } else if let list = item as? [Any] {
                    let vals = list.map { String(describing: $0).trimmingCharacters(in: .whitespacesAndNewlines) }
                    if vals.contains(where: { !$0.isEmpty }) {
                        sheetRows.append(SnapSheetRow(date: "", merchant: "", category: "", amount: "", currency: "", notes: "", customRow: vals))
                    }
                }
            }
        }

        var tasks: [SnapTaskItem] = []
        if let arr = root["tasks"] as? [Any] {
            for item in arr {
                if let o = item as? [String: Any] {
                    let title = ((o["title"] as? String) ?? (o["task"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !title.isEmpty else { continue }
                    tasks.append(SnapTaskItem(
                        title: title,
                        notes: ((o["notes"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines),
                        dueIso: ((o["due_iso"] as? String) ?? (o["due"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                    ))
                } else if let s = item as? String {
                    let trimmed = s.trimmingCharacters(in: .whitespacesAndNewlines)
                    if !trimmed.isEmpty {
                        tasks.append(SnapTaskItem(title: trimmed, notes: "", dueIso: ""))
                    }
                }
            }
        }

        let docObj = root["document"] as? [String: Any]
        let docTitle = ((docObj?["title"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let docMd = ((docObj?["markdown"] as? String) ?? (docObj?["content"] as? String) ?? (root["markdown"] as? String) ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)

        guard !events.isEmpty || !sheetRows.isEmpty || !tasks.isEmpty || !docMd.isEmpty else {
            return nil
        }

        return SnapExtractionResult(
            detectedType: detectedType,
            destination: destination,
            summaryTitle: summaryTitle,
            events: events,
            sheetRows: sheetRows,
            sheetHeaders: headers,
            tasks: tasks,
            documentTitle: docTitle,
            documentMarkdown: docMd
        )
    }

    static func resolveDestination(requestedDestination: String, extracted: SnapExtractionResult) -> String {
        let req = requestedDestination.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let valid: Set<String> = ["calendar", "sheets", "tasks", "docs", "note"]
        if valid.contains(req) { return req }
        if valid.contains(extracted.destination) { return extracted.destination }
        switch extracted.detectedType {
        case "calendar_event", "event", "timetable", "schedule": return "calendar"
        case "receipt_expense", "receipt", "expense", "invoice", "table": return "sheets"
        case "tasks_list", "tasks", "checklist", "todo": return "tasks"
        case "document", "doc": return "docs"
        default:
            if !extracted.events.isEmpty { return "calendar" }
            if !extracted.sheetRows.isEmpty { return "sheets" }
            if !extracted.tasks.isEmpty { return "tasks" }
            return "note"
        }
    }

    static func alignRowToExistingHeaders(_ existingHeaders: [String], row: SnapSheetRow) -> [String] {
        let hasNamed = !row.date.isEmpty || !row.merchant.isEmpty || !row.category.isEmpty || !row.amount.isEmpty || !row.currency.isEmpty || !row.notes.isEmpty
        if !hasNamed { return row.customRow }
        if existingHeaders.isEmpty {
            return row.customRow.isEmpty ? [row.date, row.merchant, row.category, row.amount, row.currency, row.notes] : row.customRow
        }

        var matchedAny = false
        let mapped: [String] = existingHeaders.map { rawH in
            let h = rawH.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if h.contains("date") || h.contains("datum") || h.contains("tag") {
                matchedAny = true; return row.date
            }
            if h.contains("merchant") || h.contains("store") || h.contains("vendor") || h.contains("shop") || h.contains("laden") || h.contains("geschäft") || h.contains("geschaeft") || h.contains("item") || h.contains("artikel") || h.contains("description") || h.contains("beschreibung") || h.contains("name") {
                matchedAny = true; return row.merchant
            }
            if h.contains("category") || h.contains("kategorie") || h.contains("type") || h.contains("typ") {
                matchedAny = true; return row.category
            }
            if h.contains("amount") || h.contains("total") || h.contains("price") || h.contains("cost") || h.contains("betrag") || h.contains("summe") || h.contains("preis") || h.contains("kosten") {
                matchedAny = true; return row.amount
            }
            if h.contains("currency") || h.contains("währung") || h.contains("waehrung") {
                matchedAny = true; return row.currency
            }
            if h.contains("note") || h.contains("notiz") || h.contains("detail") || h.contains("comment") || h.contains("kommentar") {
                matchedAny = true; return row.notes
            }
            return ""
        }
        if matchedAny { return mapped }
        return row.customRow.isEmpty ? [row.date, row.merchant, row.category, row.amount, row.currency, row.notes] : row.customRow
    }

    private static func synthesizeFallbackMarkdown(_ extracted: SnapExtractionResult) -> String {
        var lines: [String] = []
        for ev in extracted.events {
            let loc = ev.location.isEmpty ? "" : " · \(ev.location)"
            lines.append("- **\(ev.summary)** (\(ev.startIso)\(loc))")
        }
        for row in extracted.sheetRows {
            let parts = [row.date, row.merchant, row.category, row.amount, row.currency, row.notes].filter { !$0.isEmpty }
            let finalParts = parts.isEmpty ? row.customRow.filter { !$0.isEmpty } : parts
            if !finalParts.isEmpty { lines.append("- " + finalParts.joined(separator: " | ")) }
        }
        for t in extracted.tasks {
            lines.append("- [ ] \(t.title)")
        }
        return lines.joined(separator: "\n")
    }

    static func stripJsonFences(_ raw: String) -> String {
        var s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if s.hasPrefix("```") {
            if s.hasPrefix("```json") { s = String(s.dropFirst(7)) }
            else if s.hasPrefix("```JSON") { s = String(s.dropFirst(7)) }
            else { s = String(s.dropFirst(3)) }
            s = s.trimmingCharacters(in: .whitespacesAndNewlines)
            if s.hasSuffix("```") {
                s = String(s.dropLast(3)).trimmingCharacters(in: .whitespacesAndNewlines)
            }
        }
        if let start = s.firstIndex(of: "{"), let end = s.lastIndex(of: "}"), end > start {
            return String(s[start...end])
        }
        return s
    }
}
