import CoreGraphics
import Foundation
import UIKit

// MARK: - Markdown Line Model & Pure Helper

enum NoteMarkdownLineKind: Equatable, Sendable {
    case heading(level: Int)
    case checkbox(checked: Bool)
    case bullet
    case quote
    case code
    case divider
    case blank
    case paragraph
}

struct NoteMarkdownLine: Identifiable, Equatable, Sendable {
    let id: Int
    let lineIndex: Int
    let kind: NoteMarkdownLineKind
    let text: String
    let rawLine: String
}

/// Pure Markdown parsing, smart appending, interactive checkbox toggling, and AI JSON adaptation helper for J.A.R.V.I.S. Smart Notes (v6.2.0).
enum NotesMarkdownHelper {
    /// Splits markdown into lines preserving empty lines so indices align 1:1 with `toggleCheckbox(in:lineIndex:)`.
    static func rawLines(of markdown: String) -> [String] {
        let normalized = markdown
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")
        if normalized.isEmpty { return [] }
        return normalized.split(separator: "\n", omittingEmptySubsequences: false).map(String.init)
    }

    /// Parses Markdown text into structured renderable lines (headings, interactive checkboxes, bullets, quotes, code, dividers, paragraphs).
    static func parseLines(_ markdown: String) -> [NoteMarkdownLine] {
        let lines = rawLines(of: markdown)
        var out: [NoteMarkdownLine] = []
        out.reserveCapacity(lines.count)
        var inCodeFence = false

        for (idx, raw) in lines.enumerated() {
            let trimmed = raw.trimmingCharacters(in: .whitespaces)

            if trimmed.hasPrefix("```") {
                inCodeFence.toggle()
                let label = String(trimmed.dropFirst(3)).trimmingCharacters(in: .whitespaces)
                out.append(NoteMarkdownLine(
                    id: idx,
                    lineIndex: idx,
                    kind: .code,
                    text: label.isEmpty ? "───" : label,
                    rawLine: raw
                ))
                continue
            }

            if inCodeFence {
                out.append(NoteMarkdownLine(
                    id: idx,
                    lineIndex: idx,
                    kind: .code,
                    text: raw,
                    rawLine: raw
                ))
                continue
            }

            if trimmed.isEmpty {
                out.append(NoteMarkdownLine(
                    id: idx,
                    lineIndex: idx,
                    kind: .blank,
                    text: "",
                    rawLine: raw
                ))
                continue
            }

            if trimmed == "---" || trimmed == "***" || trimmed == "___" {
                out.append(NoteMarkdownLine(
                    id: idx,
                    lineIndex: idx,
                    kind: .divider,
                    text: "",
                    rawLine: raw
                ))
                continue
            }

            // Headings (#, ##, ###)
            if trimmed.hasPrefix("### ") {
                out.append(NoteMarkdownLine(
                    id: idx,
                    lineIndex: idx,
                    kind: .heading(level: 3),
                    text: String(trimmed.dropFirst(4)).trimmingCharacters(in: .whitespaces),
                    rawLine: raw
                ))
                continue
            }
            if trimmed.hasPrefix("## ") {
                out.append(NoteMarkdownLine(
                    id: idx,
                    lineIndex: idx,
                    kind: .heading(level: 2),
                    text: String(trimmed.dropFirst(3)).trimmingCharacters(in: .whitespaces),
                    rawLine: raw
                ))
                continue
            }
            if trimmed.hasPrefix("# ") {
                out.append(NoteMarkdownLine(
                    id: idx,
                    lineIndex: idx,
                    kind: .heading(level: 1),
                    text: String(trimmed.dropFirst(2)).trimmingCharacters(in: .whitespaces),
                    rawLine: raw
                ))
                continue
            }

            // Interactive checkboxes (- [ ] / - [x] / * [ ] / + [X])
            if let cb = parseCheckboxLine(trimmed) {
                out.append(NoteMarkdownLine(
                    id: idx,
                    lineIndex: idx,
                    kind: .checkbox(checked: cb.checked),
                    text: cb.text,
                    rawLine: raw
                ))
                continue
            }

            // Bullets (- / * / + / numbered)
            if trimmed.hasPrefix("- ") || trimmed.hasPrefix("* ") || trimmed.hasPrefix("+ ") {
                out.append(NoteMarkdownLine(
                    id: idx,
                    lineIndex: idx,
                    kind: .bullet,
                    text: String(trimmed.dropFirst(2)).trimmingCharacters(in: .whitespaces),
                    rawLine: raw
                ))
                continue
            }

            if let numbered = parseNumberedListItem(trimmed) {
                out.append(NoteMarkdownLine(
                    id: idx,
                    lineIndex: idx,
                    kind: .bullet,
                    text: numbered,
                    rawLine: raw
                ))
                continue
            }

            // Blockquote
            if trimmed.hasPrefix("> ") || trimmed == ">" {
                let body = trimmed.count > 2 ? String(trimmed.dropFirst(2)).trimmingCharacters(in: .whitespaces) : ""
                out.append(NoteMarkdownLine(
                    id: idx,
                    lineIndex: idx,
                    kind: .quote,
                    text: body,
                    rawLine: raw
                ))
                continue
            }

            // Indented code line (4 spaces or tab)
            if raw.hasPrefix("    ") || raw.hasPrefix("\t") {
                out.append(NoteMarkdownLine(
                    id: idx,
                    lineIndex: idx,
                    kind: .code,
                    text: trimmed,
                    rawLine: raw
                ))
                continue
            }

            out.append(NoteMarkdownLine(
                id: idx,
                lineIndex: idx,
                kind: .paragraph,
                text: trimmed,
                rawLine: raw
            ))
        }

        return out
    }

    private static func parseCheckboxLine(_ trimmed: String) -> (checked: Bool, text: String)? {
        let prefixes: [(String, Bool)] = [
            ("- [ ] ", false), ("* [ ] ", false), ("+ [ ] ", false),
            ("- [x] ", true), ("* [x] ", true), ("+ [x] ", true),
            ("- [X] ", true), ("* [X] ", true), ("+ [X] ", true),
            ("- [ ]", false), ("- [x]", true), ("- [X]", true),
            ("* [ ]", false), ("* [x]", true), ("* [X]", true)
        ]
        for (prefix, checked) in prefixes {
            if trimmed.hasPrefix(prefix) {
                let rest = String(trimmed.dropFirst(prefix.count)).trimmingCharacters(in: .whitespaces)
                return (checked, rest)
            }
        }
        return nil
    }

    private static func parseNumberedListItem(_ trimmed: String) -> String? {
        guard let dotIdx = trimmed.firstIndex(of: ".") else { return nil }
        let numPart = trimmed[..<dotIdx]
        guard !numPart.isEmpty, numPart.count <= 3, numPart.allSatisfy({ $0.isNumber }) else {
            return nil
        }
        let afterDot = trimmed.index(after: dotIdx)
        guard afterDot < trimmed.endIndex, trimmed[afterDot] == " " else { return nil }
        let body = String(trimmed[trimmed.index(after: afterDot)...]).trimmingCharacters(in: .whitespaces)
        return "\(numPart). \(body)"
    }

    /// Toggles a Markdown checkbox (`- [ ]` <-> `- [x]`) at the exact 0-based `lineIndex`, preserving indentation & marker.
    static func toggleCheckbox(in markdown: String, lineIndex: Int) -> String {
        var lines = rawLines(of: markdown)
        guard lineIndex >= 0, lineIndex < lines.count else { return markdown }
        let line = lines[lineIndex]
        let leadingSpaces = String(line.prefix(while: { $0 == " " || $0 == "\t" }))
        let trimmed = String(line.dropFirst(leadingSpaces.count))

        let markers = ["-", "*", "+"]
        for marker in markers {
            if trimmed.hasPrefix("\(marker) [ ]") {
                let tail = String(trimmed.dropFirst(5))
                lines[lineIndex] = "\(leadingSpaces)\(marker) [x]\(tail)"
                return lines.joined(separator: "\n")
            }
            if trimmed.hasPrefix("\(marker) [x]") || trimmed.hasPrefix("\(marker) [X]") {
                let tail = String(trimmed.dropFirst(5))
                lines[lineIndex] = "\(leadingSpaces)\(marker) [ ]\(tail)"
                return lines.joined(separator: "\n")
            }
        }
        return markdown
    }

    /// Appends `addition` cleanly into `existing` Markdown, formatting plain text per `formatStyle`
    /// (`bullets`, `summary`, `checklist`, `study_notes`, `qa_flashcards`, `table`) and deduplicating exact existing items.
    static func smartAppendMarkdown(
        existing: String,
        addition: String,
        formatStyle: String = "bullets"
    ) -> String {
        let cleanExisting = existing
            .replacingOccurrences(of: "\r\n", with: "\n")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanAddition = addition
            .replacingOccurrences(of: "\r\n", with: "\n")
            .trimmingCharacters(in: .whitespacesAndNewlines)

        guard !cleanAddition.isEmpty else { return cleanExisting }

        let style = formatStyle.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let formattedAddition = formatBlock(cleanAddition, style: style)

        guard !cleanExisting.isEmpty else {
            return formattedAddition
        }

        // Deduplicate exact bullet/checkbox lines already present in existing note
        let existingNormalized = Set(
            rawLines(of: cleanExisting)
                .map { normalizeForDedup($0) }
                .filter { !$0.isEmpty }
        )

        let incomingLines = rawLines(of: formattedAddition)
        var filtered: [String] = []
        for line in incomingLines {
            let norm = normalizeForDedup(line)
            if !norm.isEmpty && isListLikeLine(line) && existingNormalized.contains(norm) {
                continue
            }
            filtered.append(line)
        }

        let finalAddition = filtered.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !finalAddition.isEmpty else { return cleanExisting }

        return "\(cleanExisting)\n\n\(finalAddition)"
    }

    private static func isListLikeLine(_ line: String) -> Bool {
        let t = line.trimmingCharacters(in: .whitespaces)
        return t.hasPrefix("- ") || t.hasPrefix("* ") || t.hasPrefix("+ ")
    }

    private static func normalizeForDedup(_ line: String) -> String {
        var t = line.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        for prefix in ["- [ ] ", "- [x] ", "* [ ] ", "* [x] ", "- ", "* ", "+ "] {
            if t.hasPrefix(prefix) {
                t = String(t.dropFirst(prefix.count)).trimmingCharacters(in: .whitespaces)
                break
            }
        }
        return t
    }

    private static func lineHasMarkdownStructure(_ trimmed: String) -> Bool {
        trimmed.hasPrefix("#")
            || trimmed.hasPrefix("- ")
            || trimmed.hasPrefix("* ")
            || trimmed.hasPrefix("+ ")
            || trimmed.hasPrefix("> ")
            || trimmed.hasPrefix("|")
            || trimmed.hasPrefix("```")
            || trimmed == "---"
            || parseNumberedListItem(trimmed) != nil
    }

    private static func formatBlock(_ raw: String, style: String) -> String {
        let lines = rawLines(of: raw)
        let nonEmpty = lines.map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
        guard !nonEmpty.isEmpty else { return "" }

        switch style {
        case "checklist", "todo", "tasks":
            return lines.compactMap { line -> String? in
                let t = line.trimmingCharacters(in: .whitespaces)
                if t.isEmpty { return "" }
                if t.hasPrefix("#") || parseCheckboxLine(t) != nil {
                    return t
                }
                if t.hasPrefix("- ") || t.hasPrefix("* ") || t.hasPrefix("+ ") {
                    return "- [ ] \(String(t.dropFirst(2)).trimmingCharacters(in: .whitespaces))"
                }
                return "- [ ] \(t)"
            }.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)

        case "table":
            if nonEmpty.contains(where: { $0.contains("|") }) {
                return raw
            }
            var rows: [String] = ["| Item | Details |", "| --- | --- |"]
            for line in nonEmpty {
                let clean = line.replacingOccurrences(of: "|", with: "/")
                if let colonIdx = clean.firstIndex(of: ":") {
                    let left = String(clean[..<colonIdx]).trimmingCharacters(in: .whitespaces)
                    let right = String(clean[clean.index(after: colonIdx)...]).trimmingCharacters(in: .whitespaces)
                    rows.append("| \(left.isEmpty ? "-" : left) | \(right.isEmpty ? "-" : right) |")
                } else {
                    rows.append("| \(clean) | |")
                }
            }
            return rows.joined(separator: "\n")

        case "qa_flashcards", "flashcards", "qa":
            if nonEmpty.contains(where: { $0.hasPrefix("## ") || $0.lowercased().hasPrefix("**q:") || $0.lowercased().hasPrefix("q:") }) {
                return raw
            }
            return nonEmpty.map { line -> String in
                if let sep = line.range(of: " — ") ?? line.range(of: ": ") {
                    let q = String(line[..<sep.lowerBound]).trimmingCharacters(in: .whitespaces)
                    let a = String(line[sep.upperBound...]).trimmingCharacters(in: .whitespaces)
                    return "- **Q:** \(q)\n  - **A:** \(a)"
                }
                return "- **Q:** \(line)"
            }.joined(separator: "\n")

        case "summary":
            if nonEmpty.contains(where: { lineHasMarkdownStructure($0) }) {
                return raw
            }
            return nonEmpty.joined(separator: "\n")

        case "study_notes", "study":
            if nonEmpty.contains(where: { $0.hasPrefix("#") }) {
                return raw
            }
            let bullets = nonEmpty.map { t -> String in
                lineHasMarkdownStructure(t) ? t : "- \(t)"
            }
            return "## Key Points\n" + bullets.joined(separator: "\n")

        default: // "bullets"
            if nonEmpty.allSatisfy({ lineHasMarkdownStructure($0) }) {
                return raw
            }
            return lines.map { line -> String in
                let t = line.trimmingCharacters(in: .whitespaces)
                if t.isEmpty { return "" }
                return lineHasMarkdownStructure(t) ? line : "- \(t)"
            }.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
        }
    }

    /// Parses strict JSON returned by Gemini semantic adaptation / Vision note capture:
    /// `{"title": "...", "content_md": "...", "summary": "..."}` (tolerating fenced code blocks and alternate field names).
    static func parseAdaptJson(_ raw: String) -> (contentMd: String, title: String?, summary: String)? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        // Strip optional ```json ... ``` fences
        var candidate = trimmed
        if candidate.hasPrefix("```") {
            let splitLines = rawLines(of: candidate)
            if splitLines.count >= 2 {
                var body = splitLines
                if body.first?.trimmingCharacters(in: .whitespaces).hasPrefix("```") == true {
                    body.removeFirst()
                }
                if body.last?.trimmingCharacters(in: .whitespaces).hasPrefix("```") == true {
                    body.removeLast()
                }
                candidate = body.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
            }
        }

        // Extract outermost JSON object if wrapped in prose
        if let firstBrace = candidate.firstIndex(of: "{"),
           let lastBrace = candidate.lastIndex(of: "}"),
           firstBrace <= lastBrace {
            candidate = String(candidate[firstBrace...lastBrace])
        }

        guard let data = candidate.data(using: .utf8),
              let dict = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return nil
        }

        var md = ""
        for key in ["content_md", "contentMd", "markdown", "content", "note_md"] {
            if let s = dict[key] as? String {
                let c = s.trimmingCharacters(in: .whitespacesAndNewlines)
                if !c.isEmpty {
                    md = c
                    break
                }
            }
        }
        guard !md.isEmpty else { return nil }

        var parsedTitle: String? = nil
        if let t = dict["title"] as? String {
            let cleanT = t.trimmingCharacters(in: .whitespacesAndNewlines)
            if !cleanT.isEmpty {
                parsedTitle = cleanT
            }
        }

        var parsedSummary = "Updated note."
        for key in ["summary", "change_summary", "message"] {
            if let s = dict[key] as? String {
                let cleanS = s.trimmingCharacters(in: .whitespacesAndNewlines)
                if !cleanS.isEmpty {
                    parsedSummary = cleanS
                    break
                }
            }
        }

        return (contentMd: md, title: parsedTitle, summary: parsedSummary)
    }

    static func sanitizeTags(_ raw: Any?) -> [String] {
        guard let raw else { return [] }
        if let arr = raw as? [String] {
            return JarvisNote.normalizeTags(arr)
        }
        if let anyArr = raw as? [Any] {
            let strs = anyArr.compactMap { $0 as? String }
            return JarvisNote.normalizeTags(strs)
        }
        if let str = raw as? String {
            return JarvisNote.parseTagsJson(str)
        }
        return []
    }

    static func inferTitle(from content: String, fallback: String = "Quick Note") -> String {
        for line in rawLines(of: content) {
            var clean = line.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !clean.isEmpty else { continue }
            for prefix in ["### ", "## ", "# ", "- [ ] ", "- [x] ", "- ", "* ", "+ ", "> "] {
                if clean.hasPrefix(prefix) {
                    clean = String(clean.dropFirst(prefix.count)).trimmingCharacters(in: .whitespaces)
                }
            }
            clean = clean.replacingOccurrences(of: "**", with: "")
                .replacingOccurrences(of: "`", with: "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if !clean.isEmpty {
                return String(clean.prefix(48))
            }
        }
        return fallback
    }
}

// MARK: - Notes Window Store (20-Step Per-Note Undo/Redo + Floating PiP Window)

private struct NoteHistorySnapshot: Equatable {
    let title: String
    let contentMd: String
    let notebook: String
    let tags: [String]
}

@MainActor
final class NotesWindowStore: ObservableObject {
    static let minWidth: Double = 240.0
    static let minHeight: Double = 240.0
    static let maxUndoSteps: Int = 20

    @Published var notes: [JarvisNote] = []
    @Published var activeNoteId: String? = nil
    @Published var isWindowOpen: Bool = false
    @Published var isMinimized: Bool = false
    @Published var windowBounds: ImageCanvasBounds
    @Published var highlightPulse: Bool = false
    @Published var statusBanner: String = ""
    @Published var isTemporarilyHiddenForCapture: Bool = false
    @Published private(set) var historyRevision: Int = 0

    let backingStore: JarvisStore
    private(set) var workspaceSize: CGSize = CGSize(width: 430.0, height: 860.0)

    private var undoStacks: [String: [NoteHistorySnapshot]] = [:]
    private var redoStacks: [String: [NoteHistorySnapshot]] = [:]
    private var pulseTask: Task<Void, Never>? = nil
    private var bannerTask: Task<Void, Never>? = nil

    init(store: JarvisStore) {
        self.backingStore = store
        self.windowBounds = ImageCanvasBounds(x: 42.0, y: 84.0, width: 340.0, height: 420.0)
        reloadFromStore()
    }

    var activeNote: JarvisNote? {
        guard let activeId = activeNoteId else { return nil }
        if let hit = notes.first(where: { $0.noteId == activeId }) {
            return hit
        }
        return backingStore.getNote(noteId: activeId)
    }

    // MARK: - Bounds & Workspace Geometry

    static func clampBounds(
        _ bounds: ImageCanvasBounds,
        workspaceWidth: Double,
        workspaceHeight: Double,
        margin: Double = 8.0
    ) -> ImageCanvasBounds {
        let safeWsW = max(256.0, workspaceWidth)
        let safeWsH = max(256.0, workspaceHeight)
        let safeMargin = max(0.0, min(margin, min(safeWsW, safeWsH) * 0.12))

        let maxW = max(200.0, safeWsW - safeMargin * 2.0)
        let maxH = max(200.0, safeWsH - safeMargin * 2.0)
        let effMinW = min(Self.minWidth, maxW)
        let effMinH = min(Self.minHeight, maxH)

        let clampedW = max(effMinW, min(maxW, bounds.width))
        let clampedH = max(effMinH, min(maxH, bounds.height))

        let maxX = max(safeMargin, safeWsW - safeMargin - clampedW)
        let maxY = max(safeMargin, safeWsH - safeMargin - clampedH)
        let clampedX = max(safeMargin, min(maxX, bounds.x))
        let clampedY = max(safeMargin, min(maxY, bounds.y))
        return ImageCanvasBounds(x: clampedX, y: clampedY, width: clampedW, height: clampedH)
    }

    func updateWorkspaceSize(_ size: CGSize) {
        guard size.width >= 120.0, size.height >= 120.0 else { return }
        let changed = abs(workspaceSize.width - size.width) > 1.0 || abs(workspaceSize.height - size.height) > 1.0
        guard changed else { return }
        workspaceSize = size
        windowBounds = Self.clampBounds(
            windowBounds,
            workspaceWidth: Double(size.width),
            workspaceHeight: Double(size.height)
        )
    }

    func moveWindow(x: Double, y: Double) {
        let proposed = ImageCanvasBounds(x: x, y: y, width: windowBounds.width, height: windowBounds.height)
        windowBounds = Self.clampBounds(
            proposed,
            workspaceWidth: Double(workspaceSize.width),
            workspaceHeight: Double(workspaceSize.height)
        )
    }

    func moveWindow(position: String) {
        let positioned = ImageCanvasEngine.boundsForPreset(
            position: position,
            width: windowBounds.width,
            height: windowBounds.height,
            workspaceWidth: Double(workspaceSize.width),
            workspaceHeight: Double(workspaceSize.height)
        )
        windowBounds = Self.clampBounds(
            positioned,
            workspaceWidth: Double(workspaceSize.width),
            workspaceHeight: Double(workspaceSize.height)
        )
    }

    func resizeWindow(width: Double, height: Double) {
        let proposed = ImageCanvasBounds(x: windowBounds.x, y: windowBounds.y, width: width, height: height)
        windowBounds = Self.clampBounds(
            proposed,
            workspaceWidth: Double(workspaceSize.width),
            workspaceHeight: Double(workspaceSize.height)
        )
    }

    func setWindowBounds(_ proposed: ImageCanvasBounds) {
        windowBounds = Self.clampBounds(
            proposed,
            workspaceWidth: Double(workspaceSize.width),
            workspaceHeight: Double(workspaceSize.height)
        )
    }

    func toggleMinimized() {
        isMinimized.toggle()
    }

    func setMinimized(_ minimized: Bool) {
        isMinimized = minimized
    }

    func closeWindow() {
        isWindowOpen = false
        isMinimized = false
        statusBanner = ""
    }

    // MARK: - Store Sync & Lifecycle

    func reloadFromStore() {
        notes = backingStore.listNotes(includeArchived: false)
        if let activeId = activeNoteId {
            if backingStore.getNote(noteId: activeId) == nil {
                activeNoteId = notes.first?.noteId
                if activeNoteId == nil {
                    isWindowOpen = false
                }
            }
        }
    }

    func triggerHighlightPulse() {
        pulseTask?.cancel()
        highlightPulse = true
        pulseTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 1_300_000_000)
            guard !Task.isCancelled else { return }
            self?.highlightPulse = false
        }
    }

    func showStatusBanner(_ message: String) {
        bannerTask?.cancel()
        statusBanner = message
        guard !message.isEmpty else { return }
        bannerTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 2_600_000_000)
            guard !Task.isCancelled else { return }
            self?.statusBanner = ""
        }
    }

    @discardableResult
    func openNote(
        noteId: String,
        position: String? = nil,
        width: Double? = nil,
        height: Double? = nil
    ) -> JarvisNote? {
        guard let note = backingStore.getNote(noteId: noteId) else { return nil }
        reloadFromStore()
        activeNoteId = note.noteId
        applyOptionalGeometry(position: position, width: width, height: height)
        isWindowOpen = true
        isMinimized = false
        showStatusBanner("Opened \(note.title)")
        return note
    }

    @discardableResult
    func createNote(
        title: String = "Quick Note",
        contentMd: String = "",
        notebook: String = "Inbox",
        tags: [String] = [],
        sourceContext: String = "",
        showWindow: Bool = true,
        position: String? = nil,
        width: Double? = nil,
        height: Double? = nil
    ) -> JarvisNote {
        let saved = backingStore.upsertNote(
            noteId: nil,
            title: title,
            contentMd: contentMd,
            notebook: notebook,
            tags: tags,
            pinned: false,
            archived: false,
            sourceContext: sourceContext
        )
        reloadFromStore()
        activeNoteId = saved.noteId
        if showWindow {
            applyOptionalGeometry(position: position, width: width, height: height)
            isWindowOpen = true
            isMinimized = false
        }
        triggerHighlightPulse()
        showStatusBanner("Created \(saved.title)")
        return saved
    }

    @discardableResult
    func saveManualEdit(
        noteId: String,
        title: String? = nil,
        contentMd: String,
        notebook: String? = nil,
        tags: [String]? = nil,
        pushUndo: Bool = true,
        triggerPulse: Bool = false,
        statusMessage: String? = nil
    ) -> JarvisNote? {
        guard let current = backingStore.getNote(noteId: noteId) else { return nil }
        let nextTitle = (title ?? current.title).trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedTitle = nextTitle.isEmpty ? current.title : nextTitle
        let nextNotebook: String
        if let nb = notebook?.trimmingCharacters(in: .whitespacesAndNewlines), !nb.isEmpty {
            nextNotebook = nb
        } else {
            nextNotebook = current.notebook
        }
        let nextTags = tags.map { JarvisNote.normalizeTags($0) } ?? current.tags

        let didChange = resolvedTitle != current.title
            || contentMd != current.contentMd
            || nextNotebook != current.notebook
            || nextTags != current.tags

        if pushUndo && didChange {
            pushUndoSnapshot(for: noteId, from: current)
        }

        let saved = backingStore.upsertNote(
            noteId: noteId,
            title: resolvedTitle,
            contentMd: contentMd,
            notebook: nextNotebook,
            tags: nextTags
        )
        reloadFromStore()
        historyRevision += 1
        if triggerPulse {
            triggerHighlightPulse()
        }
        if let msg = statusMessage, !msg.isEmpty {
            showStatusBanner(msg)
        }
        return saved
    }

    @discardableResult
    func applyAiUpdate(
        noteId: String?,
        title: String?,
        contentMd: String,
        notebook: String?,
        tags: [String]?,
        sourceContext: String?,
        showWindow: Bool,
        position: String? = nil,
        width: Double? = nil,
        height: Double? = nil,
        statusMessage: String? = nil
    ) -> JarvisNote {
        let saved: JarvisNote
        if let id = noteId, let current = backingStore.getNote(noteId: id) {
            pushUndoSnapshot(for: id, from: current)
            let cleanTitle = (title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let resolvedTitle = cleanTitle.isEmpty ? current.title : cleanTitle
            let mergedTags: [String]?
            if let incoming = tags, !incoming.isEmpty {
                mergedTags = JarvisNote.normalizeTags(current.tags + incoming)
            } else {
                mergedTags = nil
            }
            saved = backingStore.upsertNote(
                noteId: id,
                title: resolvedTitle,
                contentMd: contentMd,
                notebook: notebook,
                tags: mergedTags,
                sourceContext: sourceContext
            )
        } else {
            let cleanTitle = (title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let resolvedTitle = cleanTitle.isEmpty ? NotesMarkdownHelper.inferTitle(from: contentMd) : cleanTitle
            saved = backingStore.upsertNote(
                noteId: nil,
                title: resolvedTitle,
                contentMd: contentMd,
                notebook: notebook ?? "Inbox",
                tags: tags ?? [],
                pinned: false,
                archived: false,
                sourceContext: sourceContext ?? ""
            )
        }

        reloadFromStore()
        activeNoteId = saved.noteId
        historyRevision += 1

        if showWindow {
            applyOptionalGeometry(position: position, width: width, height: height)
            isWindowOpen = true
            isMinimized = false
        }
        triggerHighlightPulse()
        if let msg = statusMessage, !msg.isEmpty {
            showStatusBanner(msg)
        }
        return saved
    }

    @discardableResult
    func toggleCheckbox(noteId: String, lineIndex: Int) -> JarvisNote? {
        guard let current = backingStore.getNote(noteId: noteId) else { return nil }
        let updated = NotesMarkdownHelper.toggleCheckbox(in: current.contentMd, lineIndex: lineIndex)
        guard updated != current.contentMd else { return current }
        return saveManualEdit(
            noteId: noteId,
            contentMd: updated,
            pushUndo: true,
            statusMessage: "Updated checklist"
        )
    }

    @discardableResult
    func setPinned(noteId: String, pinned: Bool) -> JarvisNote? {
        guard let current = backingStore.getNote(noteId: noteId) else { return nil }
        let saved = backingStore.upsertNote(
            noteId: noteId,
            title: current.title,
            contentMd: current.contentMd,
            notebook: current.notebook,
            tags: current.tags,
            pinned: pinned
        )
        reloadFromStore()
        showStatusBanner(pinned ? "Pinned note" : "Unpinned note")
        return saved
    }

    @discardableResult
    func undo(noteId: String) -> JarvisNote? {
        guard let current = backingStore.getNote(noteId: noteId),
              var stack = undoStacks[noteId],
              let previous = stack.popLast() else {
            return nil
        }
        undoStacks[noteId] = stack

        let currentSnap = NoteHistorySnapshot(
            title: current.title,
            contentMd: current.contentMd,
            notebook: current.notebook,
            tags: current.tags
        )
        var rStack = redoStacks[noteId] ?? []
        rStack.append(currentSnap)
        while rStack.count > Self.maxUndoSteps {
            rStack.removeFirst()
        }
        redoStacks[noteId] = rStack

        let restored = backingStore.upsertNote(
            noteId: noteId,
            title: previous.title,
            contentMd: previous.contentMd,
            notebook: previous.notebook,
            tags: previous.tags
        )
        reloadFromStore()
        historyRevision += 1
        triggerHighlightPulse()
        showStatusBanner("Undid edit")
        return restored
    }

    @discardableResult
    func redo(noteId: String) -> JarvisNote? {
        guard let current = backingStore.getNote(noteId: noteId),
              var rStack = redoStacks[noteId],
              let next = rStack.popLast() else {
            return nil
        }
        redoStacks[noteId] = rStack

        let currentSnap = NoteHistorySnapshot(
            title: current.title,
            contentMd: current.contentMd,
            notebook: current.notebook,
            tags: current.tags
        )
        var uStack = undoStacks[noteId] ?? []
        uStack.append(currentSnap)
        while uStack.count > Self.maxUndoSteps {
            uStack.removeFirst()
        }
        undoStacks[noteId] = uStack

        let restored = backingStore.upsertNote(
            noteId: noteId,
            title: next.title,
            contentMd: next.contentMd,
            notebook: next.notebook,
            tags: next.tags
        )
        reloadFromStore()
        historyRevision += 1
        triggerHighlightPulse()
        showStatusBanner("Redid edit")
        return restored
    }

    func canUndo(noteId: String) -> Bool {
        !(undoStacks[noteId]?.isEmpty ?? true)
    }

    func canRedo(noteId: String) -> Bool {
        !(redoStacks[noteId]?.isEmpty ?? true)
    }

    @discardableResult
    func deleteNote(noteId: String) -> Bool {
        let ok = backingStore.deleteNote(noteId: noteId)
        guard ok else { return false }
        undoStacks.removeValue(forKey: noteId)
        redoStacks.removeValue(forKey: noteId)
        reloadFromStore()
        historyRevision += 1
        if activeNoteId == noteId {
            activeNoteId = notes.first?.noteId
            if activeNoteId == nil {
                isWindowOpen = false
            }
        }
        showStatusBanner("Deleted note")
        return true
    }

    func exportMarkdownText(noteId: String) -> String? {
        guard let note = backingStore.getNote(noteId: noteId) else { return nil }
        let body = note.contentMd.trimmingCharacters(in: .whitespacesAndNewlines)
        var headerLines: [String] = []
        if !body.hasPrefix("# ") {
            headerLines.append("# \(note.title)")
        }
        var metaParts: [String] = ["Notebook: \(note.notebook)"]
        if !note.tags.isEmpty {
            metaParts.append("Tags: \(note.tags.map { "#\($0)" }.joined(separator: " "))")
        }
        headerLines.append("<!-- \(metaParts.joined(separator: " | ")) -->")
        if body.isEmpty {
            return headerLines.joined(separator: "\n")
        }
        return headerLines.joined(separator: "\n") + "\n\n" + body
    }

    /// Captures the active foreground `UIWindow` snapshot while briefly hiding the floating Note Studio window
    /// so screen note capture never captures itself recursively.
    func captureActiveWindowSnapshot() async -> UIImage? {
        let wasVisible = isWindowOpen && !isTemporarilyHiddenForCapture
        if wasVisible {
            isTemporarilyHiddenForCapture = true
            try? await Task.sleep(nanoseconds: 90_000_000)
        }
        defer {
            if wasVisible {
                isTemporarilyHiddenForCapture = false
            }
        }

        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let activeScene = scenes.first(where: { $0.activationState == .foregroundActive }) ?? scenes.first
        let targetWindow = activeScene?.windows.first(where: { $0.isKeyWindow && !$0.isHidden })
            ?? activeScene?.windows.first(where: { !$0.isHidden })

        guard let window = targetWindow,
              window.bounds.width >= 20.0,
              window.bounds.height >= 20.0 else {
            return nil
        }

        let format = UIGraphicsImageRendererFormat()
        format.scale = min(2.0, window.screen.scale)
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(bounds: window.bounds, format: format)
        let snapshot = renderer.image { _ in
            window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
        }
        return ImageCanvasEngine.normalizeWorkingImage(snapshot, maxDim: 1280.0)
    }

    // MARK: - Private Helpers

    private func pushUndoSnapshot(for noteId: String, from note: JarvisNote) {
        let snap = NoteHistorySnapshot(
            title: note.title,
            contentMd: note.contentMd,
            notebook: note.notebook,
            tags: note.tags
        )
        var stack = undoStacks[noteId] ?? []
        stack.append(snap)
        while stack.count > Self.maxUndoSteps {
            stack.removeFirst()
        }
        undoStacks[noteId] = stack
        redoStacks[noteId] = []
    }

    private func applyOptionalGeometry(position: String?, width: Double?, height: Double?) {
        let wsW = Double(workspaceSize.width)
        let wsH = Double(workspaceSize.height)
        let defaultW = wsW >= 700.0 ? 360.0 : min(340.0, max(Self.minWidth, wsW * 0.86))
        let defaultH = wsH >= 700.0 ? 440.0 : min(430.0, max(Self.minHeight, wsH * 0.62))

        if let pos = position?.trimmingCharacters(in: .whitespacesAndNewlines), !pos.isEmpty {
            let targetW = width ?? (isWindowOpen ? windowBounds.width : defaultW)
            let targetH = height ?? (isWindowOpen ? windowBounds.height : defaultH)
            let bounds = ImageCanvasEngine.boundsForPreset(
                position: pos,
                width: targetW,
                height: targetH,
                workspaceWidth: wsW,
                workspaceHeight: wsH
            )
            windowBounds = Self.clampBounds(bounds, workspaceWidth: wsW, workspaceHeight: wsH)
        } else if width != nil || height != nil {
            let targetW = width ?? windowBounds.width
            let targetH = height ?? windowBounds.height
            resizeWindow(width: targetW, height: targetH)
        } else if !isWindowOpen {
            let bounds = ImageCanvasEngine.boundsForPreset(
                position: "top_right",
                width: defaultW,
                height: defaultH,
                workspaceWidth: wsW,
                workspaceHeight: wsH
            )
            windowBounds = Self.clampBounds(bounds, workspaceWidth: wsW, workspaceHeight: wsH)
        }
    }
}

// MARK: - AI Tool 1: take_note

struct TakeNoteTool: JarvisTool {
    private let notesStore: NotesWindowStore

    init(notesStore: NotesWindowStore) {
        self.notesStore = notesStore
    }

    let spec = ToolSpec(
        name: "take_note",
        description: "Creates, appends to, semantically adapts, or replaces persistent CRDT mesh-synced Markdown notes from text, current screen snapshot, rear/front camera, clipboard, or J.A.R.V.I.S.'s last reply, and opens/updates the live floating Note Studio window.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "mode",
                "string",
                "Write mode: 'auto' (default — smart create/append/adapt), 'append' (clean formatted append), 'adapt' (AI semantic merge into existing sections preserving checkboxes), 'create' (force new note), or 'replace' (overwrite body).",
                enumValues: ["auto", "append", "adapt", "create", "replace"]
            ),
            ToolParamSpec(
                "source",
                "string",
                "Input source: 'text' (default), 'screen' (active window or shared screenshot via Vision), 'camera' (rear/front camera via Vision), 'clipboard' (current pasteboard text), or 'last_reply' (J.A.R.V.I.S.'s last spoken/text response).",
                enumValues: ["text", "screen", "camera", "clipboard", "last_reply"]
            ),
            ToolParamSpec("content", "string", "Markdown or plain-text note content, or optional extraction/adaptation focus instruction for screen/camera/clipboard/last_reply."),
            ToolParamSpec("title", "string", "Optional note title (creates a new note with this title or targets an existing note by title)."),
            ToolParamSpec("note_id", "string", "Optional explicit target note ID (defaults to active working note when updating)."),
            ToolParamSpec("notebook", "string", "Optional notebook category (default 'Inbox', e.g. 'Study', 'Work', 'Projects', 'Personal')."),
            ToolParamSpec("tags", "string", "Optional comma-separated tags or JSON array string (e.g. 'physics,exam')."),
            ToolParamSpec(
                "format_style",
                "string",
                "Preferred Markdown formatting style: 'bullets' (default), 'summary', 'checklist', 'study_notes', 'qa_flashcards', or 'table'.",
                enumValues: ["bullets", "summary", "checklist", "study_notes", "qa_flashcards", "table"]
            ),
            ToolParamSpec("show_window", "boolean", "Whether to show/open the floating Note Studio window after saving (defaults to user's Notes auto-show setting)."),
            ToolParamSpec(
                "camera",
                "string",
                "Camera lens when source='camera': 'back' (default) or 'front'.",
                enumValues: ["back", "front"]
            )
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let rawMode = ImageCanvasEngine.firstString(in: args, keys: ["mode"]).lowercased()
        let requestedMode = rawMode.isEmpty ? "auto" : rawMode
        let rawSource = ImageCanvasEngine.firstString(in: args, keys: ["source"]).lowercased()
        let source = rawSource.isEmpty ? "text" : rawSource
        let contentArg = ImageCanvasEngine.firstString(in: args, keys: ["content", "text", "note"])
        let titleArg = ImageCanvasEngine.firstString(in: args, keys: ["title"])
        let noteIdArg = ImageCanvasEngine.firstString(in: args, keys: ["note_id", "id"])
        let notebookArg = ImageCanvasEngine.firstString(in: args, keys: ["notebook"])
        let tagsArg = NotesMarkdownHelper.sanitizeTags(args["tags"])
        let rawStyle = ImageCanvasEngine.firstString(in: args, keys: ["format_style", "style"]).lowercased()
        let formatStyle = rawStyle.isEmpty ? "bullets" : rawStyle
        let cameraArg = ImageCanvasEngine.firstString(in: args, keys: ["camera", "lens"]).lowercased()
        let cameraLens = (cameraArg == "front" || cameraArg == "selfie") ? "front" : "back"

        let settings = ctx.settingsProvider()
        let showWindow = ImageCanvasEngine.firstBool(in: args, keys: ["show_window"]) ?? settings.notesAutoShowWindow

        // 1. Resolve target note (if not forced "create")
        var targetNote: JarvisNote? = nil
        if requestedMode != "create" {
            if !noteIdArg.isEmpty {
                targetNote = ctx.store.getNote(noteId: noteIdArg)
            } else if !titleArg.isEmpty {
                targetNote = ctx.store.findNoteByTitle(titleArg)
            } else {
                targetNote = await notesStore.activeNote
            }
        }

        let apiKey = ctx.keychain.getSecret(.geminiApiKey).trimmingCharacters(in: .whitespacesAndNewlines)

        // 2. Acquire input material per source (Vision 1-shot for screen/camera, direct read for clipboard/last_reply/text)
        switch source {
        case "screen", "camera":
            var capturedJpeg: Data? = nil
            if source == "screen" {
                if let snap = await notesStore.captureActiveWindowSnapshot() {
                    capturedJpeg = ImageCanvasEngine.encodeForVision(snap, maxDim: 1280.0)
                }
                if capturedJpeg == nil, let shared = ctx.sharedImageProvider() {
                    capturedJpeg = shared
                }
                guard capturedJpeg != nil else {
                    return .fail("Could not capture current screen snapshot or shared image for notes.")
                }
            } else {
                capturedJpeg = await CameraCaptureHelper.captureJPEG(lens: cameraLens)
                guard capturedJpeg != nil else {
                    return .fail("Could not capture frame from \(cameraLens) camera. Ensure Camera permission is granted in iOS Settings.")
                }
            }

            guard !apiKey.isEmpty else {
                return .fail("Gemini API key is required for \(source) Vision note capture. Add it in Settings -> AI Engine.")
            }

            guard let jpegData = capturedJpeg else {
                return .fail("Image capture produced no JPEG data.")
            }

            let effectiveMode = resolveEffectiveMode(
                requested: requestedMode,
                hasTarget: targetNote != nil,
                source: source,
                existingMd: targetNote?.contentMd ?? "",
                hasApiKey: true
            )

            do {
                let visionResult = try await runVisionNoteExtraction(
                    jpegData: jpegData,
                    source: source,
                    focusInstruction: contentArg,
                    existingNote: effectiveMode == "create" ? nil : targetNote,
                    mode: effectiveMode,
                    formatStyle: formatStyle,
                    settings: settings,
                    apiKey: apiKey
                )

                let finalMd: String
                if effectiveMode == "append", let existing = targetNote {
                    finalMd = NotesMarkdownHelper.smartAppendMarkdown(
                        existing: existing.contentMd,
                        addition: visionResult.contentMd,
                        formatStyle: formatStyle
                    )
                } else {
                    finalMd = visionResult.contentMd
                }

                let resolvedTitle = !titleArg.isEmpty
                    ? titleArg
                    : (visionResult.title ?? targetNote?.title ?? NotesMarkdownHelper.inferTitle(from: finalMd, fallback: source == "camera" ? "Camera Note" : "Screen Note"))

                let saved = await notesStore.applyAiUpdate(
                    noteId: effectiveMode == "create" ? nil : targetNote?.noteId,
                    title: resolvedTitle,
                    contentMd: finalMd,
                    notebook: notebookArg.isEmpty ? nil : notebookArg,
                    tags: tagsArg.isEmpty ? nil : tagsArg,
                    sourceContext: source,
                    showWindow: showWindow,
                    statusMessage: visionResult.summary
                )

                return .ok("Saved \(source) capture into note '\(saved.title)' (note_id=\(saved.noteId), notebook=\(saved.notebook), mode=\(effectiveMode)). \(visionResult.summary)")
            } catch {
                return .fail("Vision note capture failed: \(error.localizedDescription)")
            }

        case "clipboard", "pasteboard":
            let clipText = await MainActor.run {
                (UIPasteboard.general.string ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            }
            guard !clipText.isEmpty else {
                return .fail("Clipboard has no text to save into notes.")
            }
            let combinedInput = contentArg.isEmpty ? clipText : "\(contentArg)\n\n\(clipText)"
            return await applyTextNoteUpdate(
                inputText: combinedInput,
                instruction: contentArg,
                source: "clipboard",
                requestedMode: requestedMode,
                targetNote: targetNote,
                titleArg: titleArg,
                notebookArg: notebookArg,
                tagsArg: tagsArg,
                formatStyle: formatStyle,
                showWindow: showWindow,
                settings: settings,
                apiKey: apiKey
            )

        case "last_reply", "conversation":
            let lastReply = ctx.lastAssistantReplyProvider().trimmingCharacters(in: .whitespacesAndNewlines)
            guard !lastReply.isEmpty else {
                return .fail("No recent J.A.R.V.I.S. reply is available to save as a note.")
            }
            let combinedInput = contentArg.isEmpty ? lastReply : "\(contentArg)\n\n\(lastReply)"
            return await applyTextNoteUpdate(
                inputText: combinedInput,
                instruction: contentArg,
                source: "last_reply",
                requestedMode: requestedMode,
                targetNote: targetNote,
                titleArg: titleArg,
                notebookArg: notebookArg,
                tagsArg: tagsArg,
                formatStyle: formatStyle,
                showWindow: showWindow,
                settings: settings,
                apiKey: apiKey
            )

        case "text":
            if contentArg.isEmpty && !(requestedMode == "create" && !titleArg.isEmpty) {
                return .fail("Missing 'content' to save into the note.")
            }
            return await applyTextNoteUpdate(
                inputText: contentArg,
                instruction: contentArg,
                source: "text",
                requestedMode: requestedMode,
                targetNote: targetNote,
                titleArg: titleArg,
                notebookArg: notebookArg,
                tagsArg: tagsArg,
                formatStyle: formatStyle,
                showWindow: showWindow,
                settings: settings,
                apiKey: apiKey
            )

        default:
            return .fail("Unsupported source '\(source)'. Use 'text', 'screen', 'camera', 'clipboard', or 'last_reply'.")
        }
    }

    private func resolveEffectiveMode(
        requested: String,
        hasTarget: Bool,
        source: String,
        existingMd: String,
        hasApiKey: Bool
    ) -> String {
        if requested == "create" { return "create" }
        if !hasTarget { return "create" }
        if requested == "append" || requested == "adapt" || requested == "replace" {
            return requested
        }
        // mode == "auto" with existing target note
        if hasApiKey && (source == "screen" || source == "camera" || existingMd.contains("## ")) {
            return "adapt"
        }
        return "append"
    }

    private func applyTextNoteUpdate(
        inputText: String,
        instruction: String,
        source: String,
        requestedMode: String,
        targetNote: JarvisNote?,
        titleArg: String,
        notebookArg: String,
        tagsArg: [String],
        formatStyle: String,
        showWindow: Bool,
        settings: JarvisSettings,
        apiKey: String
    ) async -> ToolExecutionOutput {
        let effectiveMode = resolveEffectiveMode(
            requested: requestedMode,
            hasTarget: targetNote != nil,
            source: source,
            existingMd: targetNote?.contentMd ?? "",
            hasApiKey: !apiKey.isEmpty
        )

        var finalMd = ""
        var resolvedTitle: String? = titleArg.isEmpty ? nil : titleArg
        var summaryText = ""

        switch effectiveMode {
        case "create":
            finalMd = inputText.isEmpty
                ? ""
                : NotesMarkdownHelper.smartAppendMarkdown(existing: "", addition: inputText, formatStyle: formatStyle)
            if resolvedTitle == nil {
                resolvedTitle = NotesMarkdownHelper.inferTitle(from: finalMd, fallback: "Quick Note")
            }
            summaryText = "Created note"

        case "replace":
            finalMd = NotesMarkdownHelper.smartAppendMarkdown(existing: "", addition: inputText, formatStyle: formatStyle)
            summaryText = "Replaced note content"

        case "adapt":
            if let existing = targetNote, !apiKey.isEmpty {
                do {
                    let adapted = try await runSemanticAdaptation(
                        existingNote: existing,
                        newInput: inputText,
                        focusInstruction: instruction,
                        formatStyle: formatStyle,
                        settings: settings,
                        apiKey: apiKey
                    )
                    finalMd = adapted.contentMd
                    if resolvedTitle == nil {
                        resolvedTitle = adapted.title
                    }
                    summaryText = adapted.summary
                } catch {
                    finalMd = NotesMarkdownHelper.smartAppendMarkdown(
                        existing: existing.contentMd,
                        addition: inputText,
                        formatStyle: formatStyle
                    )
                    summaryText = "Appended to note (offline fallback)"
                }
            } else if let existing = targetNote {
                finalMd = NotesMarkdownHelper.smartAppendMarkdown(
                    existing: existing.contentMd,
                    addition: inputText,
                    formatStyle: formatStyle
                )
                summaryText = "Updated note"
            } else {
                finalMd = NotesMarkdownHelper.smartAppendMarkdown(existing: "", addition: inputText, formatStyle: formatStyle)
                summaryText = "Created note"
            }

        default: // "append"
            if let existing = targetNote {
                finalMd = NotesMarkdownHelper.smartAppendMarkdown(
                    existing: existing.contentMd,
                    addition: inputText,
                    formatStyle: formatStyle
                )
                summaryText = "Appended to note"
            } else {
                finalMd = NotesMarkdownHelper.smartAppendMarkdown(existing: "", addition: inputText, formatStyle: formatStyle)
                summaryText = "Created note"
            }
        }

        let saved = await notesStore.applyAiUpdate(
            noteId: effectiveMode == "create" ? nil : targetNote?.noteId,
            title: resolvedTitle,
            contentMd: finalMd,
            notebook: notebookArg.isEmpty ? nil : notebookArg,
            tags: tagsArg.isEmpty ? nil : tagsArg,
            sourceContext: source,
            showWindow: showWindow,
            statusMessage: summaryText
        )

        let windowState = showWindow ? "floating window open" : "saved silently"
        return .ok("\(summaryText): '\(saved.title)' (note_id=\(saved.noteId), notebook=\(saved.notebook), mode=\(effectiveMode), \(windowState)).")
    }

    private func runVisionNoteExtraction(
        jpegData: Data,
        source: String,
        focusInstruction: String,
        existingNote: JarvisNote?,
        mode: String,
        formatStyle: String,
        settings: JarvisSettings,
        apiKey: String
    ) async throws -> (contentMd: String, title: String?, summary: String) {
        let route = ModelRouter.route(
            text: focusInstruction.isEmpty ? "extract structured notes from \(source)" : focusInstruction,
            settings: settings,
            taskKind: .chat
        )
        let client = GeminiClient(
            provider: .gemini,
            apiKey: apiKey,
            model: route.model,
            thinkingLevel: .low
        )

        let focusLine = focusInstruction.isEmpty
            ? "Extract all key facts, formulas, dates, tasks, headings, or takeaways concisely."
            : "User focus: \(focusInstruction)"

        let prompt: String
        if let existing = existingNote, mode == "adapt" {
            prompt = """
            Inspect the attached \(source) image and semantically ADAPT the existing Markdown note in ONE step.
            \(focusLine)
            Format style preference: \(formatStyle)

            Existing Note Title: \(existing.title)
            Existing Markdown:
            \(existing.contentMd)

            Rules:
            - Merge newly visible details into the appropriate existing `##` sections (or add a clean new `##` section if distinct).
            - Deduplicate overlapping bullets while strictly preserving ALL unrelated existing facts and EVERY existing `- [x]` / `- [ ]` checkbox state.
            - Keep bullets concise, factual, and scannable in the language of the note/content.
            - Return ONLY valid JSON: {"title": "<concise title>", "content_md": "<complete updated Markdown>", "summary": "<1-line summary of what changed>"}
            """
        } else {
            prompt = """
            Inspect the attached \(source) image and distill its important information into clean, concise, categorized Markdown notes.
            \(focusLine)
            Format style preference: \(formatStyle)

            Rules:
            - Organize with crisp `##` section headings and concise bullets (or `- [ ]` checkboxes if style='checklist', Q/A pairs if 'qa_flashcards', or Markdown table if 'table').
            - Omit UI chrome, clutter, and filler. Preserve exact numbers, formulas, names, and dates.
            - Return ONLY valid JSON: {"title": "<short descriptive title>", "content_md": "<clean Markdown>", "summary": "<1-line capture summary>"}
            """
        }

        let sys = "You are J.A.R.V.I.S. Smart Notes Vision Engine. Output strictly valid JSON with keys title, content_md, and summary. Zero markdown fences around the JSON."
        let raw = try await client.generateDeepResponse(
            prompt: prompt,
            imageJpeg: jpegData,
            systemInstruction: sys,
            maxOutputTokens: 4096,
            responseMimeType: "application/json"
        )
        if let parsed = NotesMarkdownHelper.parseAdaptJson(raw) {
            return parsed
        }
        let fallbackMd = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !fallbackMd.isEmpty else {
            throw NSError(domain: "JarvisNotes", code: 1, userInfo: [NSLocalizedDescriptionKey: "Vision note extractor returned empty text."])
        }
        return (contentMd: fallbackMd, title: nil, summary: "Captured from \(source)")
    }

    private func runSemanticAdaptation(
        existingNote: JarvisNote,
        newInput: String,
        focusInstruction: String,
        formatStyle: String,
        settings: JarvisSettings,
        apiKey: String
    ) async throws -> (contentMd: String, title: String?, summary: String) {
        let route = ModelRouter.route(
            text: focusInstruction.isEmpty ? newInput : focusInstruction,
            settings: settings,
            taskKind: .chat
        )
        let client = GeminiClient(
            provider: .gemini,
            apiKey: apiKey,
            model: route.model,
            thinkingLevel: .low
        )

        let prompt = """
        Semantically adapt the existing Markdown note with the new information below.
        Format style preference: \(formatStyle)

        Existing Title: \(existingNote.title)
        Existing Markdown:
        \(existingNote.contentMd)

        New Information / Request:
        \(newInput)

        Rules:
        - Place new details into the most relevant existing `##` sections (or create a clean new `##` section if appropriate).
        - Deduplicate repeated points and refine phrasing without losing ANY unrelated existing facts.
        - Strictly preserve EVERY existing `- [x]` and `- [ ]` checkbox unless the new instruction explicitly asks to check/uncheck or remove it.
        - Return ONLY valid JSON: {"title": "<title>", "content_md": "<complete updated Markdown>", "summary": "<1-line summary of changes>"}
        """

        let sys = "You are J.A.R.V.I.S. Semantic Note Adapter. Output strictly valid JSON with keys title, content_md, and summary. Never drop unrelated user facts or checkboxes."
        let raw = try await client.generateDeepResponse(
            prompt: prompt,
            imageJpeg: nil,
            systemInstruction: sys,
            maxOutputTokens: 4096,
            responseMimeType: "application/json"
        )
        if let parsed = NotesMarkdownHelper.parseAdaptJson(raw) {
            return parsed
        }
        throw NSError(domain: "JarvisNotes", code: 2, userInfo: [NSLocalizedDescriptionKey: "Could not parse semantic adaptation JSON."])
    }
}

// MARK: - AI Tool 2: manage_notes

struct ManageNotesTool: JarvisTool {
    private let notesStore: NotesWindowStore

    init(notesStore: NotesWindowStore) {
        self.notesStore = notesStore
    }

    let spec = ToolSpec(
        name: "manage_notes",
        description: "Opens, reads, searches, lists, undoes, redoes, renames, pins/unpins, exports Markdown, deletes, or closes the floating Note Studio window for persistent mesh-synced J.A.R.V.I.S. Smart Notes.",
        riskLevel: .safe,
        params: [
            ToolParamSpec(
                "action",
                "string",
                "Management action to perform on Smart Notes.",
                required: true,
                enumValues: ["open", "read", "search", "list", "undo", "redo", "rename", "pin", "unpin", "export", "delete", "close_window"]
            ),
            ToolParamSpec("note_id", "string", "Optional target note ID (defaults to active working note for undo/redo/rename/pin/export/delete)."),
            ToolParamSpec("title", "string", "Optional note title to locate a note."),
            ToolParamSpec("query", "string", "Search query for action='search' or filter for action='list'."),
            ToolParamSpec("notebook", "string", "Optional notebook filter for action='list' or 'search'."),
            ToolParamSpec("new_title", "string", "New title for action='rename'."),
            ToolParamSpec("position", "string", "Optional floating window placement preset for action='open' ('top_right', 'top_left', 'center', 'bottom_right', etc.)."),
            ToolParamSpec("width", "number", "Optional floating window width in points (240..workspace width)."),
            ToolParamSpec("height", "number", "Optional floating window height in points (240..workspace height).")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = ImageCanvasEngine.firstString(in: args, keys: ["action"]).lowercased()
        guard !action.isEmpty else {
            return .fail("Missing required 'action'.")
        }

        let noteIdArg = ImageCanvasEngine.firstString(in: args, keys: ["note_id", "id"])
        let titleArg = ImageCanvasEngine.firstString(in: args, keys: ["title"])
        let queryArg = ImageCanvasEngine.firstString(in: args, keys: ["query", "search"])
        let notebookArg = ImageCanvasEngine.firstString(in: args, keys: ["notebook"])
        let newTitleArg = ImageCanvasEngine.firstString(in: args, keys: ["new_title"])
        let posArg = ImageCanvasEngine.firstString(in: args, keys: ["position"])
        let widthArg = ImageCanvasEngine.firstDouble(in: args, keys: ["width"])
        let heightArg = ImageCanvasEngine.firstDouble(in: args, keys: ["height"])

        func resolveTarget(fallbackToMostRecent: Bool) async -> JarvisNote? {
            if !noteIdArg.isEmpty {
                return ctx.store.getNote(noteId: noteIdArg)
            }
            if !titleArg.isEmpty {
                return ctx.store.findNoteByTitle(titleArg)
            }
            if !queryArg.isEmpty {
                return ctx.store.searchNotes(query: queryArg).first
            }
            if let active = await notesStore.activeNote {
                return active
            }
            if fallbackToMostRecent {
                return ctx.store.listNotes(notebook: notebookArg.isEmpty ? nil : notebookArg).first
            }
            return nil
        }

        switch action {
        case "close_window", "close":
            await notesStore.closeWindow()
            return .ok("Closed floating Note Studio window.")

        case "list":
            let list = ctx.store.listNotes(
                notebook: notebookArg.isEmpty ? nil : notebookArg,
                query: queryArg.isEmpty ? nil : queryArg,
                includeArchived: false
            )
            await notesStore.reloadFromStore()
            if list.isEmpty {
                return .ok("No notes found\(notebookArg.isEmpty ? "" : " in notebook '\(notebookArg)'").")
            }
            let activeId = await notesStore.activeNoteId
            let rows: [String] = list.prefix(25).map { (n: JarvisNote) -> String in
                let pinMark = n.pinned ? "[PIN] " : ""
                let activeMark = (n.noteId == activeId) ? " (Active)" : ""
                let tagStr = n.tags.isEmpty ? "" : " [\(n.tags.map { "#\($0)" }.joined(separator: " "))]"
                return "- \(pinMark)\(n.title)\(activeMark) | id=\(n.noteId) | notebook=\(n.notebook)\(tagStr)"
            }
            return .ok("Found \(list.count) note(s):\n" + rows.joined(separator: "\n"))

        case "search":
            let effectiveQuery = !queryArg.isEmpty ? queryArg : titleArg
            guard !effectiveQuery.isEmpty else {
                return .fail("Provide 'query' to search notes.")
            }
            var hits = ctx.store.searchNotes(query: effectiveQuery)
            if !notebookArg.isEmpty {
                let nbLow = notebookArg.lowercased()
                hits = hits.filter { $0.notebook.lowercased() == nbLow }
            }
            if hits.isEmpty {
                return .ok("No notes matched '\(effectiveQuery)'.")
            }
            let rows: [String] = hits.prefix(15).map { (n: JarvisNote) -> String in
                let snippet = n.contentMd
                    .replacingOccurrences(of: "\n", with: " ")
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                return "- \(n.title) (id=\(n.noteId), notebook=\(n.notebook)): \(String(snippet.prefix(100)))"
            }
            return .ok("Matched \(hits.count) note(s) for '\(effectiveQuery)':\n" + rows.joined(separator: "\n"))

        case "open":
            guard let target = await resolveTarget(fallbackToMostRecent: true) else {
                return .fail("No matching note found to open.")
            }
            _ = await notesStore.openNote(
                noteId: target.noteId,
                position: posArg.isEmpty ? nil : posArg,
                width: widthArg,
                height: heightArg
            )
            return .ok("Opened note '\(target.title)' (note_id=\(target.noteId), notebook=\(target.notebook)) in floating Note Studio window.")

        case "read":
            guard let target = await resolveTarget(fallbackToMostRecent: true) else {
                return .fail("No matching note found to read.")
            }
            let tagsLine = target.tags.isEmpty ? "" : " | tags=\(target.tags.joined(separator: ","))"
            return .ok("Note '\(target.title)' (note_id=\(target.noteId), notebook=\(target.notebook)\(tagsLine)):\n\n\(target.contentMd)")

        case "undo":
            guard let target = await resolveTarget(fallbackToMostRecent: false) else {
                return .fail("No active or target note specified for undo.")
            }
            guard let restored = await notesStore.undo(noteId: target.noteId) else {
                return .fail("Nothing left to undo for '\(target.title)'.")
            }
            return .ok("Undid last edit on '\(restored.title)' (note_id=\(restored.noteId)).")

        case "redo":
            guard let target = await resolveTarget(fallbackToMostRecent: false) else {
                return .fail("No active or target note specified for redo.")
            }
            guard let restored = await notesStore.redo(noteId: target.noteId) else {
                return .fail("Nothing to redo for '\(target.title)'.")
            }
            return .ok("Redid edit on '\(restored.title)' (note_id=\(restored.noteId)).")

        case "rename":
            guard !newTitleArg.isEmpty else {
                return .fail("Missing 'new_title' for rename action.")
            }
            guard let target = await resolveTarget(fallbackToMostRecent: false) else {
                return .fail("No matching note found to rename.")
            }
            let oldTitle = target.title
            guard let saved = await notesStore.saveManualEdit(
                noteId: target.noteId,
                title: newTitleArg,
                contentMd: target.contentMd,
                pushUndo: true,
                triggerPulse: true,
                statusMessage: "Renamed to \(newTitleArg)"
            ) else {
                return .fail("Failed to rename note '\(oldTitle)'.")
            }
            return .ok("Renamed note '\(oldTitle)' to '\(saved.title)' (note_id=\(saved.noteId)).")

        case "pin":
            guard let target = await resolveTarget(fallbackToMostRecent: false) else {
                return .fail("No matching note found to pin.")
            }
            _ = await notesStore.setPinned(noteId: target.noteId, pinned: true)
            return .ok("Pinned note '\(target.title)' (note_id=\(target.noteId)).")

        case "unpin":
            guard let target = await resolveTarget(fallbackToMostRecent: false) else {
                return .fail("No matching note found to unpin.")
            }
            _ = await notesStore.setPinned(noteId: target.noteId, pinned: false)
            return .ok("Unpinned note '\(target.title)' (note_id=\(target.noteId)).")

        case "export":
            guard let target = await resolveTarget(fallbackToMostRecent: true) else {
                return .fail("No matching note found to export.")
            }
            guard let md = await notesStore.exportMarkdownText(noteId: target.noteId) else {
                return .fail("Could not export note '\(target.title)'.")
            }
            await MainActor.run {
                UIPasteboard.general.string = md
            }
            await notesStore.showStatusBanner("Copied Markdown to clipboard")
            return .ok("Exported '\(target.title)' to clipboard:\n\n\(md)")

        case "delete":
            guard let target = await resolveTarget(fallbackToMostRecent: false) else {
                return .fail("No matching note found to delete.")
            }
            let deleted = await notesStore.deleteNote(noteId: target.noteId)
            guard deleted else {
                return .fail("Could not delete note '\(target.title)'.")
            }
            return .ok("Deleted note '\(target.title)' (note_id=\(target.noteId)) across the mesh.")

        default:
            return .fail("Unsupported manage_notes action '\(action)'.")
        }
    }
}
