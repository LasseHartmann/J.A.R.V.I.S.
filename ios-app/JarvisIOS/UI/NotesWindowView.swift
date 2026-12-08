import SwiftUI
import UIKit

// MARK: - Shared Rendered Markdown Preview with Interactive Clickable Checkboxes

struct MarkdownNotePreviewView: View {
    let contentMd: String
    let accent: Color
    let onToggleCheckbox: (Int) -> Void

    private var lines: [NoteMarkdownLine] {
        NotesMarkdownHelper.parseLines(contentMd)
    }

    var body: some View {
        if lines.isEmpty {
            VStack(alignment: .leading, spacing: 6) {
                Text("Empty note")
                    .font(.system(size: 13, weight: .medium, design: .rounded))
                    .foregroundStyle(.white.opacity(0.45))
                Text("Tap the edit icon to write Markdown, or ask J.A.R.V.I.S. to capture your screen, camera, clipboard, or last reply.")
                    .font(.caption)
                    .foregroundStyle(.white.opacity(0.35))
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.vertical, 8)
        } else {
            LazyVStack(alignment: .leading, spacing: 6) {
                ForEach(lines) { line in
                    lineView(for: line)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder
    private func lineView(for line: NoteMarkdownLine) -> some View {
        switch line.kind {
        case .blank:
            Spacer()
                .frame(height: 4)

        case .divider:
            Rectangle()
                .fill(accent.opacity(0.28))
                .frame(height: 1)
                .padding(.vertical, 4)

        case .heading(let level):
            Text(inlineMarkdown(line.text))
                .font(.system(
                    size: level == 1 ? 16 : (level == 2 ? 14 : 13),
                    weight: .bold,
                    design: .rounded
                ))
                .foregroundStyle(level == 1 ? .white : accent.opacity(level == 2 ? 0.96 : 0.86))
                .padding(.top, level == 1 ? 4 : 3)
                .frame(maxWidth: .infinity, alignment: .leading)

        case .checkbox(let checked):
            Button {
                onToggleCheckbox(line.lineIndex)
            } label: {
                HStack(alignment: .top, spacing: 8) {
                    Image(systemName: checked ? "checkmark.square.fill" : "square")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(checked ? accent : .white.opacity(0.58))
                        .padding(.top, 1)

                    Text(inlineMarkdown(line.text))
                        .font(.system(size: 12.5, weight: .regular))
                        .foregroundStyle(checked ? .white.opacity(0.48) : .white.opacity(0.92))
                        .strikethrough(checked, color: accent.opacity(0.70))
                        .multilineTextAlignment(.leading)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .padding(.vertical, 2)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

        case .bullet:
            HStack(alignment: .top, spacing: 7) {
                Circle()
                    .fill(accent.opacity(0.85))
                    .frame(width: 4.5, height: 4.5)
                    .padding(.top, 6)

                Text(inlineMarkdown(line.text))
                    .font(.system(size: 12.5, weight: .regular))
                    .foregroundStyle(.white.opacity(0.90))
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }

        case .quote:
            HStack(alignment: .top, spacing: 8) {
                RoundedRectangle(cornerRadius: 1.5)
                    .fill(accent.opacity(0.75))
                    .frame(width: 2.5)
                Text(inlineMarkdown(line.text))
                    .font(.system(size: 12, weight: .regular))
                    .italic()
                    .foregroundStyle(.white.opacity(0.75))
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.vertical, 2)
            .padding(.horizontal, 6)
            .background(Color.white.opacity(0.04), in: RoundedRectangle(cornerRadius: 6))

        case .code:
            Text(line.text)
                .font(.system(size: 11, weight: .medium, design: .monospaced))
                .foregroundStyle(accent.opacity(0.92))
                .padding(.horizontal, 8)
                .padding(.vertical, 3)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 5))

        case .paragraph:
            Text(inlineMarkdown(line.text))
                .font(.system(size: 12.5, weight: .regular))
                .foregroundStyle(.white.opacity(0.88))
                .multilineTextAlignment(.leading)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func inlineMarkdown(_ raw: String) -> AttributedString {
        let opts = AttributedString.MarkdownParsingOptions(interpretedSyntax: .inlineOnlyPreservingWhitespace)
        if let parsed = try? AttributedString(markdown: raw, options: opts) {
            return parsed
        }
        return AttributedString(raw)
    }
}

// MARK: - Live Floating Movable & Resizable Note Studio PiP Window

struct NotesWindowView: View {
    @ObservedObject var store: NotesWindowStore
    let theme: HudTheme
    let onQuickCapture: (String, String) -> Void
    let onOpenBrowser: () -> Void
    var onExportToKeep: ((String) -> Void)? = nil

    @State private var isEditingRaw: Bool = false
    @State private var draftTitle: String = ""
    @State private var draftContent: String = ""
    @State private var dragStartBounds: ImageCanvasBounds? = nil
    @State private var resizeStartBounds: ImageCanvasBounds? = nil

    private static let workspaceCoordSpace = "NotesWindowWorkspaceSpace"

    private var accent: Color { theme.primaryColor }

    var body: some View {
        GeometryReader { geo in
            ZStack(alignment: .topLeading) {
                if store.isWindowOpen, !store.isTemporarilyHiddenForCapture, let note = store.activeNote {
                    if store.isMinimized {
                        minimizedPill(note: note, workspaceSize: geo.size)
                            .transition(.scale(scale: 0.88).combined(with: .opacity))
                    } else {
                        expandedWindow(note: note, workspaceSize: geo.size)
                            .transition(.scale(scale: 0.94).combined(with: .opacity))
                    }
                }
            }
            .frame(width: geo.size.width, height: geo.size.height, alignment: .topLeading)
            .coordinateSpace(name: Self.workspaceCoordSpace)
            .onAppear {
                store.updateWorkspaceSize(geo.size)
            }
            .onChange(of: geo.size) { _, newSize in
                store.updateWorkspaceSize(newSize)
            }
            .onChange(of: store.activeNoteId) { _, _ in
                syncDraftFromActiveNote()
            }
            .onChange(of: store.activeNote?.updatedAtMs) { _, _ in
                if !isEditingRaw {
                    syncDraftFromActiveNote()
                }
            }
            .animation(.spring(response: 0.28, dampingFraction: 0.84), value: store.isMinimized)
            .animation(.easeOut(duration: 0.20), value: store.isWindowOpen)
            .animation(.easeInOut(duration: 0.30), value: store.highlightPulse)
        }
    }

    // MARK: - Expanded Floating Note Studio Window

    private func expandedWindow(note: JarvisNote, workspaceSize: CGSize) -> some View {
        let clamped = NotesWindowStore.clampBounds(
            store.windowBounds,
            workspaceWidth: Double(workspaceSize.width),
            workspaceHeight: Double(workspaceSize.height)
        )
        let winWidth = CGFloat(clamped.width)
        let winHeight = CGFloat(clamped.height)
        let offsetX = CGFloat(clamped.x)
        let offsetY = CGFloat(clamped.y)
        let pulse = store.highlightPulse

        return ZStack(alignment: .bottomTrailing) {
            VStack(spacing: 0) {
                headerToolbar(note: note)

                Divider()
                    .background(Color.white.opacity(0.08))

                // Compact metadata bar (notebook + tags + pin + quick edit save)
                metadataBar(note: note)

                Divider()
                    .background(Color.white.opacity(0.06))

                ZStack(alignment: .bottom) {
                    if isEditingRaw {
                        rawMarkdownEditor(note: note)
                    } else {
                        ScrollView(.vertical, showsIndicators: true) {
                            MarkdownNotePreviewView(
                                contentMd: note.contentMd,
                                accent: accent,
                                onToggleCheckbox: { lineIdx in
                                    _ = store.toggleCheckbox(noteId: note.noteId, lineIndex: lineIdx)
                                }
                            )
                            .padding(.horizontal, 12)
                            .padding(.top, 10)
                            .padding(.bottom, 34)
                        }
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                    }

                    if !store.statusBanner.isEmpty {
                        Text(store.statusBanner)
                            .font(.system(size: 10, weight: .semibold, design: .rounded))
                            .foregroundStyle(.white.opacity(0.94))
                            .lineLimit(1)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 4)
                            .background(Color.black.opacity(0.84), in: Capsule())
                            .overlay(Capsule().stroke(accent.opacity(0.55), lineWidth: 0.8))
                            .padding(.bottom, 10)
                            .allowsHitTesting(false)
                            .transition(.opacity)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(Color(red: 0.032, green: 0.040, blue: 0.064).opacity(0.94))
            }
            .frame(width: winWidth, height: winHeight)
            .background(
                Color(red: 0.045, green: 0.055, blue: 0.085).opacity(0.96),
                in: RoundedRectangle(cornerRadius: 16)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 16)
                    .stroke(
                        pulse ? accent.opacity(0.96) : accent.opacity(0.46),
                        lineWidth: pulse ? 2.0 : 1.0
                    )
            )
            .clipShape(RoundedRectangle(cornerRadius: 16))
            .shadow(color: Color.black.opacity(0.62), radius: 18, x: 0, y: 8)
            .shadow(
                color: accent.opacity(pulse ? 0.42 : 0.14),
                radius: pulse ? 18 : 10,
                x: 0,
                y: 2
            )

            cornerResizeGrip()
        }
        .offset(x: offsetX, y: offsetY)
    }

    // MARK: - Compact Stark Header Toolbar (Draggable Move Handle)

    private func headerToolbar(note: JarvisNote) -> some View {
        let _ = store.historyRevision
        let canUndo = store.canUndo(noteId: note.noteId)
        let canRedo = store.canRedo(noteId: note.noteId)

        return HStack(spacing: 5) {
            // Note Switcher Menu (+ New Note + All Notes + Recent Notes)
            Menu {
                Button {
                    commitRawEditIfNeeded(noteId: note.noteId)
                    let created = store.createNote(title: "New Note", contentMd: "", showWindow: true)
                    draftTitle = created.title
                    draftContent = created.contentMd
                    isEditingRaw = true
                } label: {
                    Label("+ New Note", systemImage: "square.and.pencil")
                }

                Button {
                    commitRawEditIfNeeded(noteId: note.noteId)
                    onOpenBrowser()
                } label: {
                    Label("Browse All Notes", systemImage: "books.vertical")
                }

                if !store.notes.isEmpty {
                    Divider()
                    ForEach(store.notes.prefix(12)) { item in
                        Button {
                            commitRawEditIfNeeded(noteId: note.noteId)
                            isEditingRaw = false
                            _ = store.openNote(noteId: item.noteId)
                        } label: {
                            let prefix = item.pinned ? "★ " : ""
                            if item.noteId == note.noteId {
                                Label("\(prefix)\(item.title) (Active)", systemImage: "checkmark")
                            } else {
                                Label("\(prefix)\(item.title)", systemImage: "note.text")
                            }
                        }
                    }
                }
            } label: {
                HStack(spacing: 4) {
                    Image(systemName: note.pinned ? "pin.fill" : "note.text")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(accent)

                    Text(note.title)
                        .font(.system(size: 11.5, weight: .semibold, design: .rounded))
                        .foregroundStyle(.white.opacity(0.95))
                        .lineLimit(1)

                    Image(systemName: "chevron.down")
                        .font(.system(size: 8, weight: .bold))
                        .foregroundStyle(accent.opacity(0.80))
                }
                .padding(.horizontal, 7)
                .padding(.vertical, 4)
                .background(Color.white.opacity(0.06), in: Capsule())
            }
            .accessibilityLabel("Switch active note")

            Spacer(minLength: 2)

            // Quick Capture Menu (+ Screen / + Rear Cam / + Front Cam / + Clipboard)
            Menu {
                Button {
                    commitRawEditIfNeeded(noteId: note.noteId)
                    onQuickCapture("screen", "back")
                } label: {
                    Label("+ Screen", systemImage: "rectangle.dashed.badge.record")
                }
                Button {
                    commitRawEditIfNeeded(noteId: note.noteId)
                    onQuickCapture("camera", "back")
                } label: {
                    Label("+ Rear Cam", systemImage: "camera")
                }
                Button {
                    commitRawEditIfNeeded(noteId: note.noteId)
                    onQuickCapture("camera", "front")
                } label: {
                    Label("+ Front Cam", systemImage: "camera.rotate")
                }
                Button {
                    commitRawEditIfNeeded(noteId: note.noteId)
                    onQuickCapture("clipboard", "back")
                } label: {
                    Label("+ Clipboard", systemImage: "doc.on.clipboard")
                }
            } label: {
                headerIconChip(systemName: "plus.viewfinder", highlighted: false)
            }
            .accessibilityLabel("Quick capture into note")

            // 1-Tap Preview / Edit Raw Markdown Toggle
            Button {
                if isEditingRaw {
                    commitRawEditIfNeeded(noteId: note.noteId)
                    isEditingRaw = false
                } else {
                    draftTitle = note.title
                    draftContent = note.contentMd
                    isEditingRaw = true
                }
            } label: {
                headerIconChip(
                    systemName: isEditingRaw ? "eye" : "pencil",
                    highlighted: isEditingRaw
                )
            }
            .buttonStyle(.plain)
            .accessibilityLabel(isEditingRaw ? "Preview Markdown" : "Edit Raw Markdown")

            // Undo
            Button {
                commitRawEditIfNeeded(noteId: note.noteId)
                if let restored = store.undo(noteId: note.noteId) {
                    draftTitle = restored.title
                    draftContent = restored.contentMd
                }
            } label: {
                headerIconChip(systemName: "arrow.uturn.backward", dimmed: !canUndo)
            }
            .buttonStyle(.plain)
            .disabled(!canUndo)
            .accessibilityLabel("Undo note edit")

            // Redo
            Button {
                commitRawEditIfNeeded(noteId: note.noteId)
                if let restored = store.redo(noteId: note.noteId) {
                    draftTitle = restored.title
                    draftContent = restored.contentMd
                }
            } label: {
                headerIconChip(systemName: "arrow.uturn.forward", dimmed: !canRedo)
            }
            .buttonStyle(.plain)
            .disabled(!canRedo)
            .accessibilityLabel("Redo note edit")

            // Copy Markdown
            Button {
                commitRawEditIfNeeded(noteId: note.noteId)
                if let md = store.exportMarkdownText(noteId: note.noteId) {
                    UIPasteboard.general.string = md
                    store.showStatusBanner("Copied Markdown")
                }
            } label: {
                headerIconChip(systemName: "doc.on.doc")
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Copy note Markdown")

            // Minimize
            Button {
                commitRawEditIfNeeded(noteId: note.noteId)
                store.toggleMinimized()
            } label: {
                headerIconChip(systemName: "minus")
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Minimize note window")

            // Close
            Button {
                commitRawEditIfNeeded(noteId: note.noteId)
                isEditingRaw = false
                store.closeWindow()
            } label: {
                headerIconChip(systemName: "xmark", bright: true)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Close note window")
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 7)
        .background(Color.white.opacity(0.04))
        .contentShape(Rectangle())
        .gesture(moveWindowGesture())
    }

    private func metadataBar(note: JarvisNote) -> some View {
        HStack(spacing: 6) {
            Text(note.notebook)
                .font(.system(size: 9.5, weight: .semibold, design: .rounded))
                .foregroundStyle(accent)
                .padding(.horizontal, 7)
                .padding(.vertical, 2)
                .background(accent.opacity(0.14), in: Capsule())

            if !note.tags.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 4) {
                        ForEach(note.tags.prefix(5), id: \.self) { tag in
                            Text("#\(tag)")
                                .font(.system(size: 9, weight: .medium))
                                .foregroundStyle(.white.opacity(0.65))
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(Color.white.opacity(0.06), in: Capsule())
                        }
                    }
                }
            } else {
                Spacer(minLength: 4)
            }

            if isEditingRaw {
                Button {
                    commitRawEditIfNeeded(noteId: note.noteId)
                    isEditingRaw = false
                } label: {
                    Text("Save")
                        .font(.system(size: 10, weight: .bold, design: .rounded))
                        .foregroundStyle(.black)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 2.5)
                        .background(accent, in: Capsule())
                }
                .buttonStyle(.plain)
            } else {
                Button {
                    if let handler = onExportToKeep {
                        handler(note.noteId)
                    } else {
                        Task { @MainActor in
                            _ = await GoogleToolsHelper.exportToGoogleKeepApp(title: note.title, body: note.contentMd)
                            store.showStatusBanner("Copied for Google Keep")
                        }
                    }
                } label: {
                    HStack(spacing: 3) {
                        Image(systemName: "lightbulb.fill")
                            .font(.system(size: 9, weight: .semibold))
                        Text("Keep")
                            .font(.system(size: 9.5, weight: .semibold, design: .rounded))
                    }
                    .foregroundStyle(Color(red: 0.98, green: 0.78, blue: 0.22))
                    .padding(.horizontal, 6)
                    .padding(.vertical, 2)
                    .background(Color(red: 0.98, green: 0.78, blue: 0.22).opacity(0.14), in: Capsule())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Copy and open in Google Keep")

                Button {
                    _ = store.setPinned(noteId: note.noteId, pinned: !note.pinned)
                } label: {
                    Image(systemName: note.pinned ? "pin.fill" : "pin")
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(note.pinned ? accent : .white.opacity(0.45))
                }
                .buttonStyle(.plain)
                .accessibilityLabel(note.pinned ? "Unpin note" : "Pin note")
            }
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 5)
        .background(Color.white.opacity(0.02))
    }

    private func rawMarkdownEditor(note: JarvisNote) -> some View {
        VStack(spacing: 6) {
            TextField("Note Title", text: $draftTitle)
                .font(.system(size: 13, weight: .semibold, design: .rounded))
                .foregroundStyle(.white)
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 8))
                .padding(.horizontal, 10)
                .padding(.top, 8)

            TextEditor(text: $draftContent)
                .font(.system(size: 12, weight: .regular, design: .monospaced))
                .foregroundStyle(.white.opacity(0.92))
                .scrollContentBackground(.hidden)
                .padding(.horizontal, 8)
                .padding(.bottom, 26)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private func headerIconChip(
        systemName: String,
        bright: Bool = false,
        highlighted: Bool = false,
        dimmed: Bool = false
    ) -> some View {
        Image(systemName: systemName)
            .font(.system(size: 9.5, weight: .bold))
            .foregroundStyle(
                highlighted
                    ? Color.black
                    : Color.white.opacity(dimmed ? 0.28 : (bright ? 0.90 : 0.78))
            )
            .frame(width: 22, height: 22)
            .background(
                highlighted
                    ? accent
                    : Color.white.opacity(dimmed ? 0.04 : (bright ? 0.12 : 0.08)),
                in: Circle()
            )
    }

    // MARK: - Tactile Bottom-Right Corner Resize Grip

    private func cornerResizeGrip() -> some View {
        ZStack(alignment: .bottomTrailing) {
            Color.clear
            Path { path in
                path.move(to: CGPoint(x: 16, y: 24))
                path.addLine(to: CGPoint(x: 24, y: 16))
                path.move(to: CGPoint(x: 20, y: 24))
                path.addLine(to: CGPoint(x: 24, y: 20))
            }
            .stroke(accent.opacity(0.88), style: StrokeStyle(lineWidth: 1.8, lineCap: .round))
            .padding(2)
        }
        .frame(width: 30, height: 30)
        .contentShape(Rectangle())
        .gesture(
            DragGesture(minimumDistance: 1, coordinateSpace: .named(Self.workspaceCoordSpace))
                .onChanged { value in
                    let base = resizeStartBounds ?? store.windowBounds
                    if resizeStartBounds == nil {
                        resizeStartBounds = base
                    }
                    let proposed = ImageCanvasBounds(
                        x: base.x,
                        y: base.y,
                        width: base.width + Double(value.translation.width),
                        height: base.height + Double(value.translation.height)
                    )
                    store.setWindowBounds(proposed)
                }
                .onEnded { _ in
                    resizeStartBounds = nil
                }
        )
        .accessibilityLabel("Resize floating note window")
    }

    // MARK: - Minimized Draggable Pill

    private func minimizedPill(note: JarvisNote, workspaceSize: CGSize) -> some View {
        let pillW: Double = 186.0
        let pillH: Double = 44.0
        let safeX = ImageCanvasEngine.clampDouble(
            store.windowBounds.x,
            min: 10.0,
            max: max(10.0, Double(workspaceSize.width) - pillW - 10.0)
        )
        let safeY = ImageCanvasEngine.clampDouble(
            store.windowBounds.y,
            min: 10.0,
            max: max(10.0, Double(workspaceSize.height) - pillH - 10.0)
        )

        return HStack(spacing: 8) {
            Image(systemName: "note.text")
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(.black)
                .frame(width: 28, height: 28)
                .background(accent, in: Circle())

            VStack(alignment: .leading, spacing: 1) {
                Text(note.title)
                    .font(.system(size: 11, weight: .semibold, design: .rounded))
                    .foregroundStyle(.white.opacity(0.95))
                    .lineLimit(1)
                Text("Note · Tap to expand")
                    .font(.system(size: 9, weight: .medium))
                    .foregroundStyle(accent.opacity(0.85))
                    .lineLimit(1)
            }

            Spacer(minLength: 2)

            Button {
                store.closeWindow()
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 9, weight: .bold))
                    .foregroundStyle(.white.opacity(0.75))
                    .frame(width: 22, height: 22)
                    .background(Color.white.opacity(0.10), in: Circle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Close minimized note window")
        }
        .padding(.horizontal, 8)
        .frame(width: CGFloat(pillW), height: CGFloat(pillH))
        .background(Color(red: 0.05, green: 0.06, blue: 0.09).opacity(0.95), in: Capsule())
        .overlay(Capsule().stroke(accent.opacity(0.60), lineWidth: 1.0))
        .shadow(color: Color.black.opacity(0.55), radius: 12, x: 0, y: 5)
        .onTapGesture {
            store.setMinimized(false)
        }
        .gesture(moveWindowGesture())
        .offset(x: CGFloat(safeX), y: CGFloat(safeY))
    }

    // MARK: - Gestures & Draft Helpers

    private func moveWindowGesture() -> some Gesture {
        DragGesture(minimumDistance: 2, coordinateSpace: .named(Self.workspaceCoordSpace))
            .onChanged { value in
                let base = dragStartBounds ?? store.windowBounds
                if dragStartBounds == nil {
                    dragStartBounds = base
                }
                store.moveWindow(
                    x: base.x + Double(value.translation.width),
                    y: base.y + Double(value.translation.height)
                )
            }
            .onEnded { _ in
                dragStartBounds = nil
            }
    }

    private func syncDraftFromActiveNote() {
        if let active = store.activeNote {
            draftTitle = active.title
            draftContent = active.contentMd
        } else {
            draftTitle = ""
            draftContent = ""
        }
    }

    private func commitRawEditIfNeeded(noteId: String) {
        guard isEditingRaw else { return }
        _ = store.saveManualEdit(
            noteId: noteId,
            title: draftTitle,
            contentMd: draftContent,
            pushUndo: true,
            statusMessage: "Saved edits"
        )
    }
}

// MARK: - Searchable Notes Browser Sheet

struct NotesBrowserSheetView: View {
    @ObservedObject var orchestrator: JarvisOrchestrator
    @ObservedObject var notesStore: NotesWindowStore
    @Environment(\.dismiss) private var dismiss

    @State private var searchQuery: String = ""
    @State private var selectedFilter: String = "__ALL__"
    @State private var navPath: [String] = []

    private var accent: Color { orchestrator.settings.hudTheme.primaryColor }

    private var autoShowBinding: Binding<Bool> {
        Binding(
            get: { orchestrator.settings.notesAutoShowWindow },
            set: { newValue in
                orchestrator.updateSettings { $0.notesAutoShowWindow = newValue }
            }
        )
    }

    private var allNotebooks: [String] {
        var set: Set<String> = ["Inbox"]
        for note in notesStore.notes {
            let nb = note.notebook.trimmingCharacters(in: .whitespacesAndNewlines)
            if !nb.isEmpty { set.insert(nb) }
        }
        return set.sorted { a, b in
            if a == "Inbox" { return true }
            if b == "Inbox" { return false }
            return a.localizedCaseInsensitiveCompare(b) == .orderedAscending
        }
    }

    private var filteredNotes: [JarvisNote] {
        let base = orchestrator.store.listNotes(
            notebook: (selectedFilter == "__ALL__" || selectedFilter == "__PINNED__") ? nil : selectedFilter,
            query: searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? nil : searchQuery,
            includeArchived: false
        )
        if selectedFilter == "__PINNED__" {
            return base.filter(\.pinned)
        }
        return base
    }

    var body: some View {
        NavigationStack(path: $navPath) {
            VStack(spacing: 0) {
                // Search Bar
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass")
                        .foregroundStyle(.secondary)
                    TextField("Search notes, tags, notebooks...", text: $searchQuery)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    if !searchQuery.isEmpty {
                        Button {
                            searchQuery = ""
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .foregroundStyle(.secondary)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 9)
                .background(Color.white.opacity(0.08), in: RoundedRectangle(cornerRadius: 10))
                .padding(.horizontal, 16)
                .padding(.top, 10)

                // Pinned & Notebook Filter Chips
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        filterChip(label: "All", value: "__ALL__", icon: "note.text")
                        filterChip(label: "Pinned", value: "__PINNED__", icon: "pin.fill")
                        ForEach(allNotebooks, id: \.self) { nb in
                            filterChip(label: nb, value: nb, icon: "folder")
                        }
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                }

                // Auto-Show Floating Window Toggle
                HStack {
                    Toggle("Auto-show Floating Note Window", isOn: autoShowBinding)
                        .font(.subheadline)
                        .tint(accent)
                }
                .padding(.horizontal, 16)
                .padding(.bottom, 8)

                Divider().background(Color.white.opacity(0.08))

                // Notes List
                if filteredNotes.isEmpty {
                    VStack(spacing: 12) {
                        Spacer()
                        Image(systemName: "note.text.badge.plus")
                            .font(.system(size: 38))
                            .foregroundStyle(accent.opacity(0.75))
                        Text(searchQuery.isEmpty ? "No Smart Notes Yet" : "No Matching Notes")
                            .font(.headline)
                            .foregroundStyle(.white)
                        Text("Create a Markdown note here or ask J.A.R.V.I.S. to take notes from speech, screen, camera, clipboard, or replies.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, 32)
                        Button {
                            createNewAndOpenDetail()
                        } label: {
                            Label("New Note", systemImage: "plus")
                                .font(.subheadline.weight(.semibold))
                                .foregroundStyle(.black)
                                .padding(.horizontal, 18)
                                .padding(.vertical, 9)
                                .background(accent, in: Capsule())
                        }
                        .padding(.top, 4)
                        Spacer()
                    }
                } else {
                    List {
                        ForEach(filteredNotes) { note in
                            NavigationLink(value: note.noteId) {
                                noteRow(note)
                            }
                            .swipeActions(edge: .leading, allowsFullSwipe: true) {
                                Button {
                                    _ = notesStore.setPinned(noteId: note.noteId, pinned: !note.pinned)
                                } label: {
                                    Label(note.pinned ? "Unpin" : "Pin", systemImage: note.pinned ? "pin.slash" : "pin")
                                }
                                .tint(accent)

                                Button {
                                    orchestrator.exportNoteToGoogleKeep(noteId: note.noteId)
                                } label: {
                                    Label("Keep", systemImage: "lightbulb.fill")
                                }
                                .tint(Color(red: 0.96, green: 0.74, blue: 0.16))
                            }
                            .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                                Button(role: .destructive) {
                                    _ = notesStore.deleteNote(noteId: note.noteId)
                                } label: {
                                    Label("Delete", systemImage: "trash")
                                }
                            }
                        }
                    }
                    .listStyle(.plain)
                }
            }
            .background(Color.black.ignoresSafeArea())
            .navigationTitle("Smart Notes")
            .navigationBarTitleDisplayMode(.inline)
            .navigationDestination(for: String.self) { noteId in
                NoteDetailEditorView(
                    noteId: noteId,
                    notesStore: notesStore,
                    accent: accent,
                    onPopOutAndDismiss: {
                        _ = notesStore.openNote(noteId: noteId)
                        dismiss()
                    },
                    onExportToKeep: { targetId in
                        orchestrator.exportNoteToGoogleKeep(noteId: targetId)
                    }
                )
            }
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button {
                        createNewAndOpenDetail()
                    } label: {
                        Label("New", systemImage: "square.and.pencil")
                            .foregroundStyle(accent)
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    HStack(spacing: 12) {
                        if orchestrator.registry.isGoogleWorkspaceConnected {
                            Button {
                                Task { @MainActor in
                                    await orchestrator.syncGoogleDriveNotesNow()
                                }
                            } label: {
                                Image(systemName: "arrow.triangle.2.circlepath.icloud")
                                    .foregroundStyle(accent)
                            }
                            .disabled(orchestrator.isSyncingDriveNotes)
                            .accessibilityLabel("Sync Notes with Google Drive")
                        }
                        Button("Done") { dismiss() }
                            .foregroundStyle(accent)
                            .fontWeight(.semibold)
                    }
                }
            }
            .onAppear {
                notesStore.reloadFromStore()
            }
        }
        .preferredColorScheme(.dark)
    }

    private func filterChip(label: String, value: String, icon: String) -> some View {
        let selected = (selectedFilter == value)
        return Button {
            selectedFilter = value
        } label: {
            HStack(spacing: 5) {
                Image(systemName: icon)
                    .font(.system(size: 10, weight: .semibold))
                Text(label)
                    .font(.caption.weight(selected ? .semibold : .medium))
            }
            .foregroundStyle(selected ? .black : .white.opacity(0.82))
            .padding(.horizontal, 11)
            .padding(.vertical, 6)
            .background(selected ? accent : Color.white.opacity(0.08), in: Capsule())
        }
        .buttonStyle(.plain)
    }

    private func noteRow(_ note: JarvisNote) -> some View {
        let preview = note.contentMd
            .replacingOccurrences(of: "\n", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)

        return VStack(alignment: .leading, spacing: 5) {
            HStack(spacing: 6) {
                if note.pinned {
                    Image(systemName: "pin.fill")
                        .font(.caption2)
                        .foregroundStyle(accent)
                }
                Text(note.title)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.white)
                    .lineLimit(1)
                Spacer()
                Text(shortDateString(ms: note.updatedAtMs))
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }

            if !preview.isEmpty {
                Text(preview)
                    .font(.caption)
                    .foregroundStyle(.white.opacity(0.65))
                    .lineLimit(2)
            }

            HStack(spacing: 6) {
                Text(note.notebook)
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(accent)
                    .padding(.horizontal, 7)
                    .padding(.vertical, 2)
                    .background(accent.opacity(0.14), in: Capsule())

                ForEach(note.tags.prefix(3), id: \.self) { tag in
                    Text("#\(tag)")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            }
        }
        .padding(.vertical, 4)
    }

    private func createNewAndOpenDetail() {
        let nb = (selectedFilter != "__ALL__" && selectedFilter != "__PINNED__") ? selectedFilter : "Inbox"
        let created = notesStore.createNote(
            title: "New Note",
            contentMd: "",
            notebook: nb,
            showWindow: false
        )
        navPath.append(created.noteId)
    }

    private func shortDateString(ms: Int64) -> String {
        guard ms > 0 else { return "" }
        let date = Date(timeIntervalSince1970: Double(ms) / 1000.0)
        let fmt = RelativeDateTimeFormatter()
        fmt.unitsStyle = .abbreviated
        return fmt.localizedString(for: date, relativeTo: Date())
    }
}

// MARK: - Note Detail Preview / Editor + Pop Out + .md ShareLink Export

private struct NoteDetailEditorView: View {
    let noteId: String
    @ObservedObject var notesStore: NotesWindowStore
    let accent: Color
    let onPopOutAndDismiss: () -> Void
    let onExportToKeep: (String) -> Void

    @Environment(\.dismiss) private var dismiss

    @State private var isEditingRaw: Bool = false
    @State private var titleDraft: String = ""
    @State private var notebookDraft: String = "Inbox"
    @State private var tagsDraft: String = ""
    @State private var contentDraft: String = ""

    private var note: JarvisNote? {
        if let cached = notesStore.notes.first(where: { $0.noteId == noteId }) {
            return cached
        }
        return notesStore.backingStore.getNote(noteId: noteId)
    }

    var body: some View {
        Group {
            if let note {
                detailContent(for: note)
            } else {
                Text("Note deleted.")
                    .foregroundStyle(.secondary)
            }
        }
    }

    private func detailContent(for note: JarvisNote) -> some View {
        let _ = notesStore.historyRevision
        let exportedMd = notesStore.exportMarkdownText(noteId: note.noteId) ?? note.contentMd
        return VStack(spacing: 0) {
                    // Action Strip: Pop Out Floating Window + Edit/Preview + ShareLink .md + Delete
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            Button {
                                saveChangesIfEditing()
                                onPopOutAndDismiss()
                            } label: {
                                Label("Pop Out Floating Window", systemImage: "macwindow.badge.plus")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(.black)
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 7)
                                    .background(accent, in: Capsule())
                            }
                            .buttonStyle(.plain)

                            Button {
                                if isEditingRaw {
                                    saveChangesIfEditing()
                                    isEditingRaw = false
                                } else {
                                    loadDraft(from: note)
                                    isEditingRaw = true
                                }
                            } label: {
                                Label(isEditingRaw ? "Preview" : "Edit Raw", systemImage: isEditingRaw ? "eye" : "pencil")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 7)
                                    .background(Color.white.opacity(0.10), in: Capsule())
                            }
                            .buttonStyle(.plain)

                            ShareLink(
                                item: exportedMd,
                                subject: Text(note.title),
                                preview: SharePreview("\(note.title).md")
                            ) {
                                Label("Export .md", systemImage: "square.and.arrow.up")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(accent)
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 7)
                                    .background(accent.opacity(0.15), in: Capsule())
                            }

                            Button {
                                saveChangesIfEditing()
                                onExportToKeep(note.noteId)
                            } label: {
                                Label("Keep", systemImage: "lightbulb.fill")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(Color(red: 0.98, green: 0.78, blue: 0.22))
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 7)
                                    .background(Color(red: 0.98, green: 0.78, blue: 0.22).opacity(0.16), in: Capsule())
                            }
                            .buttonStyle(.plain)

                            Button {
                                _ = notesStore.setPinned(noteId: note.noteId, pinned: !note.pinned)
                            } label: {
                                Label(note.pinned ? "Unpin" : "Pin", systemImage: note.pinned ? "pin.slash" : "pin")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(.white.opacity(0.85))
                                    .padding(.horizontal, 11)
                                    .padding(.vertical, 7)
                                    .background(Color.white.opacity(0.08), in: Capsule())
                            }
                            .buttonStyle(.plain)

                            Button(role: .destructive) {
                                _ = notesStore.deleteNote(noteId: note.noteId)
                                dismiss()
                            } label: {
                                Label("Delete", systemImage: "trash")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(.red)
                                    .padding(.horizontal, 11)
                                    .padding(.vertical, 7)
                                    .background(Color.red.opacity(0.14), in: Capsule())
                            }
                            .buttonStyle(.plain)
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, 10)
                    }

                    Divider().background(Color.white.opacity(0.08))

                    if isEditingRaw {
                        VStack(spacing: 10) {
                            TextField("Title", text: $titleDraft)
                                .font(.headline)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 8)
                                .background(Color.white.opacity(0.08), in: RoundedRectangle(cornerRadius: 8))

                            HStack(spacing: 8) {
                                TextField("Notebook", text: $notebookDraft)
                                    .font(.caption)
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 7)
                                    .background(Color.white.opacity(0.08), in: RoundedRectangle(cornerRadius: 8))
                                TextField("Tags (comma-separated)", text: $tagsDraft)
                                    .font(.caption)
                                    .autocorrectionDisabled()
                                    .textInputAutocapitalization(.never)
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 7)
                                    .background(Color.white.opacity(0.08), in: RoundedRectangle(cornerRadius: 8))
                            }

                            TextEditor(text: $contentDraft)
                                .font(.system(size: 13, weight: .regular, design: .monospaced))
                                .foregroundStyle(.white.opacity(0.94))
                                .scrollContentBackground(.hidden)
                                .padding(8)
                                .background(Color.white.opacity(0.05), in: RoundedRectangle(cornerRadius: 10))
                                .frame(maxWidth: .infinity, maxHeight: .infinity)
                        }
                        .padding(16)
                    } else {
                        ScrollView(.vertical, showsIndicators: true) {
                            VStack(alignment: .leading, spacing: 10) {
                                HStack(spacing: 8) {
                                    Text(note.notebook)
                                        .font(.caption.weight(.semibold))
                                        .foregroundStyle(accent)
                                        .padding(.horizontal, 9)
                                        .padding(.vertical, 3)
                                        .background(accent.opacity(0.15), in: Capsule())

                                    ForEach(note.tags, id: \.self) { tag in
                                        Text("#\(tag)")
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                }

                                MarkdownNotePreviewView(
                                    contentMd: note.contentMd,
                                    accent: accent,
                                    onToggleCheckbox: { lineIdx in
                                        _ = notesStore.toggleCheckbox(noteId: note.noteId, lineIndex: lineIdx)
                                    }
                                )
                            }
                            .padding(16)
                        }
                    }
                }
                .background(Color.black.ignoresSafeArea())
                .navigationTitle(note.title)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItemGroup(placement: .topBarTrailing) {
                        if notesStore.canUndo(noteId: note.noteId) {
                            Button {
                                saveChangesIfEditing()
                                if let restored = notesStore.undo(noteId: note.noteId) {
                                    loadDraft(from: restored)
                                }
                            } label: {
                                Image(systemName: "arrow.uturn.backward")
                                    .foregroundStyle(accent)
                            }
                        }
                        if notesStore.canRedo(noteId: note.noteId) {
                            Button {
                                saveChangesIfEditing()
                                if let restored = notesStore.redo(noteId: note.noteId) {
                                    loadDraft(from: restored)
                                }
                            } label: {
                                Image(systemName: "arrow.uturn.forward")
                                    .foregroundStyle(accent)
                            }
                        }
                    }
                }
                .onAppear {
                    loadDraft(from: note)
                }
        .onDisappear {
            saveChangesIfEditing()
        }
    }

    private func loadDraft(from note: JarvisNote) {
        titleDraft = note.title
        notebookDraft = note.notebook
        tagsDraft = note.tags.joined(separator: ", ")
        contentDraft = note.contentMd
    }

    private func saveChangesIfEditing() {
        guard isEditingRaw else { return }
        let parsedTags = JarvisNote.parseTagsJson(tagsDraft)
        _ = notesStore.saveManualEdit(
            noteId: noteId,
            title: titleDraft,
            contentMd: contentDraft,
            notebook: notebookDraft,
            tags: parsedTags,
            pushUndo: true,
            statusMessage: "Saved edits"
        )
    }
}
