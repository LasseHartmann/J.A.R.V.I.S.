package com.jarvis.assistant.assist

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.agent.JarvisNote
import com.jarvis.assistant.data.JarvisStore
import com.jarvis.assistant.data.SecureSettingsStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Typed Markdown preview block for rendering Smart Notes in both the floating Note Studio Window
 * and the in-app Notes Browser Sheet. Every interactive checkbox retains its exact 0-based
 * `lineIndex` in `contentMd` for instant atomic toggling.
 */
sealed class NoteMarkdownBlock(open val lineIndex: Int) {
    data class Heading(val level: Int, val text: String, override val lineIndex: Int) : NoteMarkdownBlock(lineIndex)
    data class Checkbox(val text: String, val checked: Boolean, val indentLevel: Int, override val lineIndex: Int) : NoteMarkdownBlock(lineIndex)
    data class Bullet(val text: String, val indentLevel: Int, override val lineIndex: Int) : NoteMarkdownBlock(lineIndex)
    data class Numbered(val number: String, val text: String, val indentLevel: Int, override val lineIndex: Int) : NoteMarkdownBlock(lineIndex)
    data class Quote(val text: String, override val lineIndex: Int) : NoteMarkdownBlock(lineIndex)
    data class CodeLine(val text: String, override val lineIndex: Int) : NoteMarkdownBlock(lineIndex)
    data class TableRow(val cells: List<String>, val isHeader: Boolean, override val lineIndex: Int) : NoteMarkdownBlock(lineIndex)
    data class Divider(override val lineIndex: Int) : NoteMarkdownBlock(lineIndex)
    data class Paragraph(val text: String, override val lineIndex: Int) : NoteMarkdownBlock(lineIndex)
}

/**
 * Per-note undo/redo snapshot (max 20 steps per note).
 */
data class NoteEditState(
    val title: String,
    val contentMd: String,
    val notebook: String,
    val tags: List<String>
)

/**
 * Parsed result of a Gemini Semantic AI Note Adaptation call.
 */
data class NoteAdaptResult(
    val title: String?,
    val contentMd: String,
    val summary: String,
    val notebook: String? = null,
    val tags: List<String>? = null
)

/**
 * Immutable snapshot of the active J.A.R.V.I.S. Floating Note Studio Window (v6.2.0).
 */
data class NoteWindowSnapshot(
    val windowId: String,
    val noteId: String,
    val title: String,
    val notebook: String,
    val tags: List<String>,
    val contentMd: String,
    val pinned: Boolean,
    val archived: Boolean,
    val updatedAtMs: Long,
    val editMode: Boolean,
    val statusBanner: String,
    val statusBannerSeq: Int,
    val revision: Int,
    val undoDepth: Int,
    val redoDepth: Int,
    val xPx: Int,
    val yPx: Int,
    val widthPx: Int,
    val heightPx: Int,
    val minimized: Boolean,
    val keyboardFocusable: Boolean,
    val visible: Boolean = true
) {
    val canUndo: Boolean get() = undoDepth > 0
    val canRedo: Boolean get() = redoDepth > 0
}

data class NoteActionResult(
    val ok: Boolean,
    val message: String,
    val note: JarvisNote? = null,
    val snapshot: NoteWindowSnapshot? = null
)

/**
 * Thread-safe manager for J.A.R.V.I.S. v6.2.0 Smart Notes & Floating Movable/Resizable Note Studio Window.
 *
 * - Hosts a Stark dark-glass floating Markdown studio over ANY app via `TYPE_ACCESSIBILITY_OVERLAY`
 *   with automatic `TYPE_APPLICATION_OVERLAY` fallback when `Settings.canDrawOverlays(context)` is granted.
 * - Maintains a 20-step per-note Undo/Redo stack (`title`, `contentMd`, `notebook`, `tags`).
 * - Provides `withTemporarilyHidden` (140ms hide/settle) so screen captures never photograph the Note window.
 * - Pure-JVM companion helpers: `smartAppendMarkdown`, `toggleMarkdownCheckbox`, `parseAdaptResponse`,
 *   `normalizeTags`, and `extractMarkdownPreviewBlocks`.
 */
class NotesManager(
    private val store: JarvisStore,
    private val appContext: Context? = null,
    private val settingsStore: SecureSettingsStore? = null,
    private val uiDispatcher: CoroutineDispatcher? = null,
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val screenMetricsProvider: (() -> ImageCanvasManager.ScreenMetricsSnapshot)? = null
) {

    private class MutableNoteWindowSession(
        val windowId: String,
        var noteId: String,
        var title: String,
        var notebook: String,
        var tags: List<String>,
        var contentMd: String,
        var pinned: Boolean,
        var archived: Boolean,
        var updatedAtMs: Long,
        var editMode: Boolean = false,
        var statusBanner: String = "",
        var statusBannerSeq: Int = 0,
        var revision: Int = 1,
        var xPx: Int = 24,
        var yPx: Int = 140,
        var widthPx: Int = 930,
        var heightPx: Int = 1230,
        var minimized: Boolean = false,
        var keyboardFocusable: Boolean = false,
        var visible: Boolean = true
    ) {
        fun applyNote(note: JarvisNote, bumpRevision: Boolean = true) {
            noteId = note.noteId
            title = note.title
            notebook = note.notebook
            tags = note.tags
            contentMd = note.contentMd
            pinned = note.pinned
            archived = note.archived
            updatedAtMs = note.updatedAtMs
            if (bumpRevision) revision++
        }

        fun toSnapshot(undoDepth: Int, redoDepth: Int): NoteWindowSnapshot = NoteWindowSnapshot(
            windowId = windowId,
            noteId = noteId,
            title = title,
            notebook = notebook,
            tags = tags,
            contentMd = contentMd,
            pinned = pinned,
            archived = archived,
            updatedAtMs = updatedAtMs,
            editMode = editMode,
            statusBanner = statusBanner,
            statusBannerSeq = statusBannerSeq,
            revision = revision,
            undoDepth = undoDepth,
            redoDepth = redoDepth,
            xPx = xPx,
            yPx = yPx,
            widthPx = widthPx,
            heightPx = heightPx,
            minimized = minimized,
            keyboardFocusable = keyboardFocusable,
            visible = visible
        )
    }

    private val lock = Any()
    private var uiScope: CoroutineScope? = null
    private val workerScope = CoroutineScope(SupervisorJob() + workerDispatcher)

    private val _activeWindow = MutableStateFlow<NoteWindowSnapshot?>(null)
    val activeWindow: StateFlow<NoteWindowSnapshot?> = _activeWindow.asStateFlow()

    private val undoStacks = mutableMapOf<String, ArrayDeque<NoteEditState>>()
    private val redoStacks = mutableMapOf<String, ArrayDeque<NoteEditState>>()
    private var session: MutableNoteWindowSession? = null

    @Volatile
    private var lastActiveNoteId: String? = null

    val activeNoteId: String?
        get() = synchronized(lock) { session?.noteId ?: lastActiveNoteId }

    @Volatile
    var onQuickScreenCaptureRequested: (suspend (noteId: String) -> Pair<Boolean, String>)? = null

    @Volatile
    var onQuickCameraCaptureRequested: (suspend (noteId: String) -> Pair<Boolean, String>)? = null

    @Volatile
    private var hostContext: Context? = null
    @Volatile
    private var hostWindowManager: WindowManager? = null
    @Volatile
    private var hostIsAccessibility: Boolean = false
    private var renderJob: Job? = null
    private var storeSyncJob: Job? = null
    private var windowView: JarvisNoteWindowView? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var windowAttached: Boolean = false
    @Volatile
    private var temporarilyHidden: Boolean = false

    fun currentSnapshot(): NoteWindowSnapshot? = _activeWindow.value

    fun isHostAttached(): Boolean {
        if (hostWindowManager != null && hostContext != null) return true
        return canUseAppOverlayFallback()
    }

    fun isAccessibilityHostAttached(): Boolean = hostWindowManager != null && hostIsAccessibility

    private fun canUseAppOverlayFallback(): Boolean {
        val ctx = appContext ?: return false
        return runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)
    }

    fun attachWindowHost(
        windowManager: WindowManager,
        context: Context,
        isAccessibilityHost: Boolean = true
    ) {
        val scope = ensureUiScope()
        scope.launch {
            detachHostInternal()
            hostContext = context
            hostWindowManager = windowManager
            hostIsAccessibility = isAccessibilityHost
            startObserving(scope)
            Log.i(TAG, "Attached floating note studio host (accessibility=$isAccessibilityHost)")
        }
    }

    fun detachWindowHost(context: Context? = null) {
        val scope = uiScope ?: return
        scope.launch {
            if (context == null || hostContext === context) {
                detachHostInternal()
                Log.i(TAG, "Detached floating note studio host")
            }
        }
    }

    private fun ensureFallbackHostIfAvailable() {
        if (hostWindowManager != null && hostContext != null) return
        val ctx = appContext ?: return
        if (!canUseAppOverlayFallback()) return
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        attachWindowHost(wm, ctx, isAccessibilityHost = false)
    }

    /**
     * Temporarily hides the floating Note Studio window for 140ms so Accessibility screen captures
     * never photograph the Note window itself, then restores visibility cleanly in `finally`.
     */
    suspend fun <T> withTemporarilyHidden(block: suspend () -> T): T {
        val hadAttached = windowAttached && windowView != null
        if (!hadAttached) return block()
        val mainDisp = uiDispatcher ?: Dispatchers.Main.immediate
        temporarilyHidden = true
        runCatching {
            withContext(mainDisp) {
                windowView?.visibility = View.INVISIBLE
                windowView?.alpha = 0f
            }
        }
        delay(HIDE_SETTLE_DELAY_MS)
        return try {
            block()
        } finally {
            temporarilyHidden = false
            runCatching {
                withContext(mainDisp) {
                    if (windowAttached && session != null && session?.visible == true) {
                        windowView?.alpha = 1f
                        windowView?.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Undo / Redo History (20-step per-note stack)
    // -------------------------------------------------------------------------

    fun recordUndoSnapshot(note: JarvisNote) {
        val id = note.noteId.trim()
        if (id.isBlank()) return
        synchronized(lock) {
            pushHistoryLocked(
                undoStacks,
                id,
                NoteEditState(
                    title = note.title,
                    contentMd = note.contentMd,
                    notebook = note.notebook,
                    tags = note.tags
                )
            )
            redoStacks.remove(id)
            emitCurrentSnapshotLocked()
        }
    }

    fun undoDepth(noteId: String): Int = synchronized(lock) {
        undoStacks[noteId.trim()]?.size ?: 0
    }

    fun redoDepth(noteId: String): Int = synchronized(lock) {
        redoStacks[noteId.trim()]?.size ?: 0
    }

    fun undo(noteId: String? = null): NoteActionResult {
        val targetId = resolveTargetNoteId(noteId)
            ?: return NoteActionResult(false, "No note selected to undo.")
        val current = store.getNote(targetId)
            ?: return NoteActionResult(false, "Note '$targetId' was not found.")

        val previous = synchronized(lock) {
            val stack = undoStacks[targetId]
            if (stack == null || stack.isEmpty()) {
                return NoteActionResult(false, "Nothing to undo on '${current.title}'.", note = current, snapshot = _activeWindow.value)
            }
            val prev = stack.removeLast()
            pushHistoryLocked(
                redoStacks,
                targetId,
                NoteEditState(current.title, current.contentMd, current.notebook, current.tags)
            )
            prev
        }

        val restored = store.upsertNote(
            current.copy(
                title = previous.title,
                contentMd = previous.contentMd,
                notebook = previous.notebook,
                tags = previous.tags
            ),
            triggerSync = true
        )
        val snap = synchronized(lock) {
            lastActiveNoteId = restored.noteId
            session?.takeIf { it.noteId == restored.noteId }?.let { s ->
                s.applyNote(restored)
                s.statusBanner = "Undid last edit"
                s.statusBannerSeq++
            }
            emitCurrentSnapshotLocked()
        }
        return NoteActionResult(
            ok = true,
            message = "Undid last edit on '${restored.title}'.",
            note = restored,
            snapshot = snap
        )
    }

    fun redo(noteId: String? = null): NoteActionResult {
        val targetId = resolveTargetNoteId(noteId)
            ?: return NoteActionResult(false, "No note selected to redo.")
        val current = store.getNote(targetId)
            ?: return NoteActionResult(false, "Note '$targetId' was not found.")

        val nextState = synchronized(lock) {
            val stack = redoStacks[targetId]
            if (stack == null || stack.isEmpty()) {
                return NoteActionResult(false, "Nothing to redo on '${current.title}'.", note = current, snapshot = _activeWindow.value)
            }
            val next = stack.removeLast()
            pushHistoryLocked(
                undoStacks,
                targetId,
                NoteEditState(current.title, current.contentMd, current.notebook, current.tags)
            )
            next
        }

        val restored = store.upsertNote(
            current.copy(
                title = nextState.title,
                contentMd = nextState.contentMd,
                notebook = nextState.notebook,
                tags = nextState.tags
            ),
            triggerSync = true
        )
        val snap = synchronized(lock) {
            lastActiveNoteId = restored.noteId
            session?.takeIf { it.noteId == restored.noteId }?.let { s ->
                s.applyNote(restored)
                s.statusBanner = "Redid edit"
                s.statusBannerSeq++
            }
            emitCurrentSnapshotLocked()
        }
        return NoteActionResult(
            ok = true,
            message = "Redid edit on '${restored.title}'.",
            note = restored,
            snapshot = snap
        )
    }

    // -------------------------------------------------------------------------
    // Note Window Operations
    // -------------------------------------------------------------------------

    fun openWindow(
        noteId: String? = null,
        position: String? = null,
        widthDp: Int? = null,
        heightDp: Int? = null,
        statusBanner: String? = null,
        editMode: Boolean? = null
    ): NoteActionResult {
        val resolvedNote = resolveNoteForOpen(noteId)
            ?: return NoteActionResult(false, "No note found to open. Create a note first with take_note.")

        val snap = openOrUpdateSessionInternal(
            note = resolvedNote,
            position = position,
            widthDp = widthDp,
            heightDp = heightDp,
            statusBanner = statusBanner,
            editMode = editMode
        )
        return NoteActionResult(
            ok = true,
            message = "Opened note '${resolvedNote.title}' in floating Note Studio.",
            note = resolvedNote,
            snapshot = snap
        )
    }

    fun refreshWindowForNote(
        note: JarvisNote,
        statusBanner: String? = null,
        openIfClosed: Boolean = false,
        position: String? = null,
        widthDp: Int? = null,
        heightDp: Int? = null
    ): NoteActionResult {
        val shouldOpen = synchronized(lock) {
            lastActiveNoteId = note.noteId
            openIfClosed || session != null
        }
        if (!shouldOpen) {
            return NoteActionResult(true, "Saved note '${note.title}'.", note = note, snapshot = null)
        }
        val snap = openOrUpdateSessionInternal(
            note = note,
            position = position,
            widthDp = widthDp,
            heightDp = heightDp,
            statusBanner = statusBanner,
            editMode = null
        )
        return NoteActionResult(
            ok = true,
            message = "Updated note '${note.title}' in floating Note Studio.",
            note = note,
            snapshot = snap
        )
    }

    fun closeWindow(): Boolean = synchronized(lock) {
        if (session == null) return false
        session = null
        _activeWindow.value = null
        true
    }

    fun toggleCheckbox(noteId: String? = null, lineIndex: Int): NoteActionResult {
        val targetId = resolveTargetNoteId(noteId)
            ?: return NoteActionResult(false, "No note selected for checkbox toggle.")
        val existing = store.getNote(targetId)
            ?: return NoteActionResult(false, "Note '$targetId' was not found.")

        val updatedMd = toggleMarkdownCheckbox(existing.contentMd, lineIndex)
        if (updatedMd == existing.contentMd) {
            return NoteActionResult(false, "Line $lineIndex is not a Markdown checkbox.", note = existing, snapshot = _activeWindow.value)
        }
        recordUndoSnapshot(existing)
        val saved = store.upsertNote(existing.copy(contentMd = updatedMd), triggerSync = true)
        val snap = synchronized(lock) {
            lastActiveNoteId = saved.noteId
            session?.takeIf { it.noteId == saved.noteId }?.let { s ->
                s.applyNote(saved)
            }
            emitCurrentSnapshotLocked()
        }
        return NoteActionResult(
            ok = true,
            message = "Toggled checklist item on '${saved.title}'.",
            note = saved,
            snapshot = snap
        )
    }

    fun saveManualEdit(
        noteId: String? = null,
        title: String? = null,
        contentMd: String? = null,
        notebook: String? = null,
        tags: List<String>? = null,
        pushUndo: Boolean = true,
        statusBanner: String? = null
    ): NoteActionResult {
        val targetId = resolveTargetNoteId(noteId)
            ?: return NoteActionResult(false, "No active note to save.")
        val existing = store.getNote(targetId)
            ?: return NoteActionResult(false, "Note '$targetId' was not found.")

        val nextTitle = title?.trim()?.takeIf { it.isNotBlank() } ?: existing.title
        val nextContent = contentMd ?: existing.contentMd
        val nextNotebook = notebook?.trim()?.takeIf { it.isNotBlank() } ?: existing.notebook
        val nextTags = tags?.let { normalizeTags(it) } ?: existing.tags

        if (nextTitle == existing.title &&
            nextContent == existing.contentMd &&
            nextNotebook == existing.notebook &&
            nextTags == existing.tags
        ) {
            return NoteActionResult(true, "No changes to save on '${existing.title}'.", note = existing, snapshot = _activeWindow.value)
        }

        if (pushUndo) {
            recordUndoSnapshot(existing)
        }
        val saved = store.upsertNote(
            existing.copy(
                title = nextTitle,
                contentMd = nextContent,
                notebook = nextNotebook,
                tags = nextTags
            ),
            triggerSync = true
        )
        val snap = synchronized(lock) {
            lastActiveNoteId = saved.noteId
            session?.takeIf { it.noteId == saved.noteId }?.let { s ->
                s.applyNote(saved)
                if (!statusBanner.isNullOrBlank()) {
                    s.statusBanner = statusBanner.trim()
                    s.statusBannerSeq++
                }
            }
            emitCurrentSnapshotLocked()
        }
        return NoteActionResult(
            ok = true,
            message = "Saved '${saved.title}'.",
            note = saved,
            snapshot = snap
        )
    }

    fun createQuickNote(
        title: String = "Quick Note",
        notebook: String = "Inbox"
    ): NoteActionResult {
        val saved = store.upsertNote(
            JarvisNote(
                noteId = "",
                title = title.trim().ifBlank { "Quick Note" },
                notebook = notebook.trim().ifBlank { "Inbox" },
                contentMd = ""
            ),
            triggerSync = true
        )
        val snap = openOrUpdateSessionInternal(
            note = saved,
            position = null,
            widthDp = null,
            heightDp = null,
            statusBanner = "Created note",
            editMode = true
        )
        return NoteActionResult(true, "Created '${saved.title}'.", note = saved, snapshot = snap)
    }

    fun listAvailableNotes(): List<JarvisNote> = store.listNotes(includeArchived = false)

    fun setEditMode(editMode: Boolean): NoteActionResult {
        val snap = synchronized(lock) {
            val s = session ?: return NoteActionResult(false, "No floating Note window is open.")
            s.editMode = editMode
            s.keyboardFocusable = editMode && !s.minimized
            emitCurrentSnapshotLocked()
        }
        return NoteActionResult(
            ok = true,
            message = if (editMode) "Switched to Markdown editor." else "Switched to rendered preview.",
            snapshot = snap
        )
    }

    fun setStatusBanner(banner: String) {
        synchronized(lock) {
            val s = session ?: return
            s.statusBanner = banner.trim()
            s.statusBannerSeq++
            emitCurrentSnapshotLocked()
        }
    }

    fun moveWindow(
        xPx: Int? = null,
        yPx: Int? = null,
        position: String? = null
    ): NoteActionResult {
        val metrics = resolveScreenMetrics()
        val density = metrics.density
        val minW = (MIN_WINDOW_WIDTH_DP * density).roundToInt()
        val minH = (MIN_WINDOW_HEIGHT_DP * density).roundToInt()
        val maxW = (metrics.widthPx - (16f * density).roundToInt()).coerceAtLeast(minW)
        val maxH = (metrics.heightPx * MAX_HEIGHT_FRACTION).roundToInt().coerceAtLeast(minH)

        val snap = synchronized(lock) {
            val s = session ?: return NoteActionResult(false, "No floating Note window is open.")
            val bounds = if (!position.isNullOrBlank()) {
                ImageCanvasEngine.resolvePositionBounds(
                    position = position,
                    widthPx = s.widthPx,
                    heightPx = s.heightPx,
                    screenWidthPx = metrics.widthPx,
                    screenHeightPx = metrics.heightPx,
                    minWidthPx = minW,
                    minHeightPx = minH,
                    maxWidthPx = maxW,
                    maxHeightPx = maxH,
                    topInsetPx = metrics.topInsetPx,
                    bottomInsetPx = metrics.bottomInsetPx,
                    edgeMarginPx = (10f * density).roundToInt()
                )
            } else {
                ImageCanvasEngine.clampWindowBounds(
                    xPx = xPx ?: s.xPx,
                    yPx = yPx ?: s.yPx,
                    widthPx = s.widthPx,
                    heightPx = s.heightPx,
                    screenWidthPx = metrics.widthPx,
                    screenHeightPx = metrics.heightPx,
                    minWidthPx = minW,
                    minHeightPx = minH,
                    maxWidthPx = maxW,
                    maxHeightPx = maxH,
                    topInsetPx = metrics.topInsetPx,
                    bottomInsetPx = metrics.bottomInsetPx,
                    edgeMarginPx = (8f * density).roundToInt()
                )
            }
            s.xPx = bounds.xPx
            s.yPx = bounds.yPx
            s.widthPx = bounds.widthPx
            s.heightPx = bounds.heightPx
            emitCurrentSnapshotLocked()
        }
        return NoteActionResult(
            ok = true,
            message = "Moved note window to (${snap?.xPx}, ${snap?.yPx}).",
            snapshot = snap
        )
    }

    fun resizeWindow(
        widthPx: Int? = null,
        heightPx: Int? = null,
        widthDp: Int? = null,
        heightDp: Int? = null,
        sizePreset: String? = null
    ): NoteActionResult {
        val metrics = resolveScreenMetrics()
        val density = metrics.density
        val minW = (MIN_WINDOW_WIDTH_DP * density).roundToInt()
        val minH = (MIN_WINDOW_HEIGHT_DP * density).roundToInt()
        val maxW = (metrics.widthPx - (16f * density).roundToInt()).coerceAtLeast(minW)
        val maxH = (metrics.heightPx * MAX_HEIGHT_FRACTION).roundToInt().coerceAtLeast(minH)

        val preset = WebAppWindowManager.resolveWebAppSizePresetDp(sizePreset)
        val snap = synchronized(lock) {
            val s = session ?: return NoteActionResult(false, "No floating Note window is open.")
            val desiredW = when {
                widthPx != null && widthPx > 0 -> widthPx
                widthDp != null && widthDp > 0 -> (widthDp * density).roundToInt()
                preset != null -> (preset.first * density).roundToInt()
                else -> s.widthPx
            }
            val desiredH = when {
                heightPx != null && heightPx > 0 -> heightPx
                heightDp != null && heightDp > 0 -> (heightDp * density).roundToInt()
                preset != null -> (preset.second * density).roundToInt()
                else -> s.heightPx
            }
            val clamped = ImageCanvasEngine.clampWindowBounds(
                xPx = s.xPx,
                yPx = s.yPx,
                widthPx = desiredW,
                heightPx = desiredH,
                screenWidthPx = metrics.widthPx,
                screenHeightPx = metrics.heightPx,
                minWidthPx = minW,
                minHeightPx = minH,
                maxWidthPx = maxW,
                maxHeightPx = maxH,
                topInsetPx = metrics.topInsetPx,
                bottomInsetPx = metrics.bottomInsetPx,
                edgeMarginPx = (8f * density).roundToInt()
            )
            s.xPx = clamped.xPx
            s.yPx = clamped.yPx
            s.widthPx = clamped.widthPx
            s.heightPx = clamped.heightPx
            s.minimized = false
            emitCurrentSnapshotLocked()
        }
        return NoteActionResult(
            ok = true,
            message = "Resized note window to ${snap?.widthPx}x${snap?.heightPx}px.",
            snapshot = snap
        )
    }

    fun setMinimized(minimized: Boolean): NoteActionResult {
        val snap = synchronized(lock) {
            val s = session ?: return NoteActionResult(false, "No floating Note window is open.")
            s.minimized = minimized
            if (minimized) s.keyboardFocusable = false
            emitCurrentSnapshotLocked()
        }
        return NoteActionResult(
            ok = true,
            message = if (minimized) "Minimized note window." else "Restored note window.",
            snapshot = snap
        )
    }

    fun setKeyboardFocusable(focusable: Boolean): NoteActionResult {
        val snap = synchronized(lock) {
            val s = session ?: return NoteActionResult(false, "No floating Note window is open.")
            s.keyboardFocusable = focusable && !s.minimized
            emitCurrentSnapshotLocked()
        }
        return NoteActionResult(
            ok = true,
            message = if (snap?.keyboardFocusable == true) "Keyboard focus enabled for note window." else "Keyboard focus released.",
            snapshot = snap
        )
    }

    fun toggleKeyboardFocusable(): NoteActionResult {
        val current = synchronized(lock) { session?.keyboardFocusable ?: false }
        return setKeyboardFocusable(!current)
    }

    fun triggerQuickScreenCapture() {
        val noteId = activeNoteId ?: return
        val handler = onQuickScreenCaptureRequested ?: return
        setStatusBanner("Capturing screen...")
        workerScope.launch {
            val (ok, msg) = runCatching { handler(noteId) }.getOrElse { false to (it.message ?: "Screen capture failed") }
            if (!ok) {
                setStatusBanner(msg.take(44))
            }
        }
    }

    fun triggerQuickCameraCapture() {
        val noteId = activeNoteId ?: return
        val handler = onQuickCameraCaptureRequested ?: return
        setStatusBanner("Capturing camera...")
        workerScope.launch {
            val (ok, msg) = runCatching { handler(noteId) }.getOrElse { false to (it.message ?: "Camera capture failed") }
            if (!ok) {
                setStatusBanner(msg.take(44))
            }
        }
    }

    fun onRemoteNotesSynced(updatedNotes: List<JarvisNote>) {
        if (updatedNotes.isEmpty()) return
        synchronized(lock) {
            val s = session ?: return
            val match = updatedNotes.firstOrNull { it.noteId == s.noteId } ?: return
            if (match.deleted) {
                session = null
                _activeWindow.value = null
            } else if (match.updatedAtMs > s.updatedAtMs || match.contentMd != s.contentMd || match.title != s.title) {
                s.applyNote(match)
                s.statusBanner = "Synced from mesh"
                s.statusBannerSeq++
                emitCurrentSnapshotLocked()
            }
        }
    }

    internal fun commitTouchBounds(xPx: Int, yPx: Int, widthPx: Int, heightPx: Int) {
        synchronized(lock) {
            val s = session ?: return
            s.xPx = xPx
            s.yPx = yPx
            if (!s.minimized) {
                s.widthPx = widthPx
                s.heightPx = heightPx
            }
            emitCurrentSnapshotLocked()
        }
    }

    private fun openOrUpdateSessionInternal(
        note: JarvisNote,
        position: String?,
        widthDp: Int?,
        heightDp: Int?,
        statusBanner: String?,
        editMode: Boolean?
    ): NoteWindowSnapshot {
        val metrics = resolveScreenMetrics()
        val density = metrics.density
        val minW = (MIN_WINDOW_WIDTH_DP * density).roundToInt()
        val minH = (MIN_WINDOW_HEIGHT_DP * density).roundToInt()
        val maxW = (metrics.widthPx - (16f * density).roundToInt()).coerceAtLeast(minW)
        val maxH = (metrics.heightPx * MAX_HEIGHT_FRACTION).roundToInt().coerceAtLeast(minH)

        val snap = synchronized(lock) {
            lastActiveNoteId = note.noteId
            val existing = session
            if (existing != null) {
                val switchingNote = existing.noteId != note.noteId
                existing.applyNote(note)
                existing.minimized = false
                if (editMode != null) {
                    existing.editMode = editMode
                    existing.keyboardFocusable = editMode
                } else if (switchingNote) {
                    existing.editMode = false
                    existing.keyboardFocusable = false
                }
                if (!statusBanner.isNullOrBlank()) {
                    existing.statusBanner = statusBanner.trim()
                    existing.statusBannerSeq++
                }
                if (widthDp != null || heightDp != null || !position.isNullOrBlank()) {
                    val desiredW = widthDp?.let { (it.coerceIn(MIN_WINDOW_WIDTH_DP, 640) * density).roundToInt() } ?: existing.widthPx
                    val desiredH = heightDp?.let { (it.coerceIn(MIN_WINDOW_HEIGHT_DP, 860) * density).roundToInt() } ?: existing.heightPx
                    val bounds = if (!position.isNullOrBlank()) {
                        ImageCanvasEngine.resolvePositionBounds(
                            position = position,
                            widthPx = desiredW,
                            heightPx = desiredH,
                            screenWidthPx = metrics.widthPx,
                            screenHeightPx = metrics.heightPx,
                            minWidthPx = minW,
                            minHeightPx = minH,
                            maxWidthPx = maxW,
                            maxHeightPx = maxH,
                            topInsetPx = metrics.topInsetPx,
                            bottomInsetPx = metrics.bottomInsetPx,
                            edgeMarginPx = (10f * density).roundToInt()
                        )
                    } else {
                        ImageCanvasEngine.clampWindowBounds(
                            xPx = existing.xPx,
                            yPx = existing.yPx,
                            widthPx = desiredW,
                            heightPx = desiredH,
                            screenWidthPx = metrics.widthPx,
                            screenHeightPx = metrics.heightPx,
                            minWidthPx = minW,
                            minHeightPx = minH,
                            maxWidthPx = maxW,
                            maxHeightPx = maxH,
                            topInsetPx = metrics.topInsetPx,
                            bottomInsetPx = metrics.bottomInsetPx,
                            edgeMarginPx = (8f * density).roundToInt()
                        )
                    }
                    existing.xPx = bounds.xPx
                    existing.yPx = bounds.yPx
                    existing.widthPx = bounds.widthPx
                    existing.heightPx = bounds.heightPx
                }
                emitCurrentSnapshotLocked()!!
            } else {
                val desiredW = ((widthDp ?: DEFAULT_WINDOW_WIDTH_DP).coerceIn(MIN_WINDOW_WIDTH_DP, 640) * density).roundToInt()
                val desiredH = ((heightDp ?: DEFAULT_WINDOW_HEIGHT_DP).coerceIn(MIN_WINDOW_HEIGHT_DP, 860) * density).roundToInt()
                val bounds = ImageCanvasEngine.resolvePositionBounds(
                    position = position ?: "top_right",
                    widthPx = desiredW,
                    heightPx = desiredH,
                    screenWidthPx = metrics.widthPx,
                    screenHeightPx = metrics.heightPx,
                    minWidthPx = minW,
                    minHeightPx = minH,
                    maxWidthPx = maxW,
                    maxHeightPx = maxH,
                    topInsetPx = metrics.topInsetPx,
                    bottomInsetPx = metrics.bottomInsetPx,
                    edgeMarginPx = (10f * density).roundToInt()
                )
                val created = MutableNoteWindowSession(
                    windowId = "note_win_${UUID.randomUUID().toString().take(8)}",
                    noteId = note.noteId,
                    title = note.title,
                    notebook = note.notebook,
                    tags = note.tags,
                    contentMd = note.contentMd,
                    pinned = note.pinned,
                    archived = note.archived,
                    updatedAtMs = note.updatedAtMs,
                    editMode = editMode ?: false,
                    statusBanner = statusBanner?.trim().orEmpty(),
                    statusBannerSeq = if (!statusBanner.isNullOrBlank()) 1 else 0,
                    revision = 1,
                    xPx = bounds.xPx,
                    yPx = bounds.yPx,
                    widthPx = bounds.widthPx,
                    heightPx = bounds.heightPx,
                    minimized = false,
                    keyboardFocusable = editMode ?: false,
                    visible = true
                )
                session = created
                emitCurrentSnapshotLocked()!!
            }
        }
        ensureFallbackHostIfAvailable()
        return snap
    }

    private fun resolveTargetNoteId(explicitNoteId: String?): String? {
        val clean = explicitNoteId?.trim().orEmpty()
        if (clean.isNotEmpty()) return clean
        return synchronized(lock) { session?.noteId ?: lastActiveNoteId }
    }

    private fun resolveNoteForOpen(explicitNoteId: String?): JarvisNote? {
        val clean = explicitNoteId?.trim().orEmpty()
        if (clean.isNotEmpty()) {
            store.getNote(clean)?.let { return it }
            store.findNoteByTitle(clean)?.let { return it }
            return null
        }
        val active = synchronized(lock) { session?.noteId ?: lastActiveNoteId }
        if (!active.isNullOrBlank()) {
            store.getNote(active)?.let { return it }
        }
        return store.listNotes(includeArchived = false).firstOrNull()
    }

    private fun pushHistoryLocked(
        map: MutableMap<String, ArrayDeque<NoteEditState>>,
        noteId: String,
        entry: NoteEditState
    ) {
        val stack = map.getOrPut(noteId) { ArrayDeque() }
        while (stack.size >= MAX_HISTORY_DEPTH) {
            stack.removeFirst()
        }
        stack.addLast(entry)
    }

    private fun emitCurrentSnapshotLocked(): NoteWindowSnapshot? {
        val s = session
        val snap = if (s == null) {
            null
        } else {
            s.toSnapshot(
                undoDepth = undoStacks[s.noteId]?.size ?: 0,
                redoDepth = redoStacks[s.noteId]?.size ?: 0
            )
        }
        _activeWindow.value = snap
        return snap
    }

    internal fun resolveScreenMetrics(): ImageCanvasManager.ScreenMetricsSnapshot {
        screenMetricsProvider?.invoke()?.let { return it }
        val ctx = hostContext ?: appContext
        val wm = hostWindowManager ?: (ctx?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
        if (ctx != null) {
            val dm = ctx.resources.displayMetrics
            val density = dm.density.coerceAtLeast(1f)
            var w = dm.widthPixels
            var h = dm.heightPixels
            var topInset = (36f * density).roundToInt()
            var bottomInset = (24f * density).roundToInt()
            if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    val m = wm.currentWindowMetrics
                    w = m.bounds.width().coerceAtLeast(320)
                    h = m.bounds.height().coerceAtLeast(480)
                    val ins = m.windowInsets
                    val cutTop = ins.displayCutout?.safeInsetTop ?: 0
                    val statusTop = ins.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
                    topInset = maxOf(cutTop, statusTop, (24f * density).roundToInt())
                    val cutBot = ins.displayCutout?.safeInsetBottom ?: 0
                    val navBot = ins.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
                    bottomInset = maxOf(cutBot, navBot, (12f * density).roundToInt())
                }
            }
            return ImageCanvasManager.ScreenMetricsSnapshot(w, h, density, topInset, bottomInset)
        }
        return ImageCanvasManager.ScreenMetricsSnapshot(1080, 2400, 3f, 96, 72)
    }

    // -------------------------------------------------------------------------
    // WindowManager Overlay Lifecycle
    // -------------------------------------------------------------------------

    private fun ensureUiScope(): CoroutineScope {
        val existing = uiScope
        if (existing != null) return existing
        val created = CoroutineScope(SupervisorJob() + (uiDispatcher ?: Dispatchers.Main.immediate))
        uiScope = created
        return created
    }

    private var hyperIslandPrimaryFlow: StateFlow<Boolean> = MutableStateFlow(false)

    fun bindHyperIslandPrimary(flow: StateFlow<Boolean>) {
        hyperIslandPrimaryFlow = flow
    }

    private fun startObserving(scope: CoroutineScope) {
        renderJob?.cancel()
        storeSyncJob?.cancel()
        val themeFlow = settingsStore?.settings
        renderJob = scope.launch {
            if (themeFlow != null) {
                combine(activeWindow, themeFlow, hyperIslandPrimaryFlow) { snap, settings, islandPrimary ->
                    Triple(snap, settings.hudColorTheme, islandPrimary)
                }.collectLatest { (snap, theme, islandPrimary) ->
                    renderWindow(snap, theme, hyperIslandPrimary = islandPrimary)
                }
            } else {
                combine(activeWindow, hyperIslandPrimaryFlow) { snap, islandPrimary ->
                    snap to islandPrimary
                }.collectLatest { (snap, islandPrimary) ->
                    renderWindow(snap, HudColorTheme.JARVIS_AMBER, hyperIslandPrimary = islandPrimary)
                }
            }
        }
        storeSyncJob = scope.launch {
            store.notesFlow.collectLatest { allNotes ->
                synchronized(lock) {
                    val s = session ?: return@collectLatest
                    val live = allNotes.firstOrNull { it.noteId == s.noteId }
                    if (live == null) {
                        session = null
                        _activeWindow.value = null
                    } else if (!s.editMode &&
                        (live.title != s.title || live.contentMd != s.contentMd || live.pinned != s.pinned || live.notebook != s.notebook || live.tags != s.tags)
                    ) {
                        s.applyNote(live)
                        emitCurrentSnapshotLocked()
                    }
                }
            }
        }
    }

    private fun renderWindow(
        snap: NoteWindowSnapshot?,
        theme: HudColorTheme,
        hyperIslandPrimary: Boolean = false
    ) {
        val ctx = hostContext ?: return
        val wm = hostWindowManager ?: return
        if (snap == null || !snap.visible || (snap.minimized && hyperIslandPrimary)) {
            detachWindowView()
            return
        }

        val view = ensureWindowAttached(ctx, wm, snap) ?: return
        val params = windowParams
        if (params != null && windowAttached) {
            val targetW = if (snap.minimized) WindowManager.LayoutParams.WRAP_CONTENT else snap.widthPx
            val targetH = if (snap.minimized) WindowManager.LayoutParams.WRAP_CONTENT else snap.heightPx
            val targetFlags = computeLayoutFlags(snap.keyboardFocusable && !snap.minimized)
            val targetSoftInput = if (snap.keyboardFocusable && !snap.minimized) {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
            }
            if (params.x != snap.xPx ||
                params.y != snap.yPx ||
                params.width != targetW ||
                params.height != targetH ||
                params.flags != targetFlags ||
                params.softInputMode != targetSoftInput
            ) {
                params.x = snap.xPx
                params.y = snap.yPx
                params.width = targetW
                params.height = targetH
                params.flags = targetFlags
                params.softInputMode = targetSoftInput
                runCatching { wm.updateViewLayout(view, params) }
            }
        }
        if (!temporarilyHidden) {
            view.alpha = 1f
            view.visibility = View.VISIBLE
        }
        view.renderSnapshot(snap, theme)
    }

    private fun ensureWindowAttached(
        ctx: Context,
        wm: WindowManager,
        snap: NoteWindowSnapshot
    ): JarvisNoteWindowView? {
        val existing = windowView
        if (existing != null && windowAttached) return existing

        val params = buildWindowLayoutParams(snap)
        val view = existing ?: JarvisNoteWindowView(
            context = ctx,
            manager = this,
            windowManager = wm,
            layoutParamsProvider = { windowParams }
        ).also { windowView = it }

        return runCatching {
            wm.addView(view, params)
            windowParams = params
            windowAttached = true
            Log.i(TAG, "Attached JarvisNoteWindowView (type=${params.type}, ${params.width}x${params.height})")
            view
        }.onFailure { err ->
            Log.w(TAG, "Unable to attach floating note window: ${err.message}")
        }.getOrNull()
    }

    private fun detachWindowView() {
        val view = windowView ?: return
        if (windowAttached) {
            runCatching { hostWindowManager?.removeViewImmediate(view) }
            windowAttached = false
        }
        windowParams = null
    }

    private fun detachHostInternal() {
        renderJob?.cancel()
        renderJob = null
        storeSyncJob?.cancel()
        storeSyncJob = null
        detachWindowView()
        windowView?.releaseResources()
        windowView = null
        hostWindowManager = null
        hostContext = null
        hostIsAccessibility = false
    }

    private fun computeLayoutFlags(focusable: Boolean): Int {
        return if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
    }

    private fun buildWindowLayoutParams(snap: NoteWindowSnapshot): WindowManager.LayoutParams {
        val overlayType = if (hostIsAccessibility) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val focusable = snap.keyboardFocusable && !snap.minimized
        return WindowManager.LayoutParams(
            if (snap.minimized) WindowManager.LayoutParams.WRAP_CONTENT else snap.widthPx,
            if (snap.minimized) WindowManager.LayoutParams.WRAP_CONTENT else snap.heightPx,
            overlayType,
            computeLayoutFlags(focusable),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = snap.xPx
            y = snap.yPx
            if (focusable) {
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            title = "JarvisNoteStudioWindow"
        }
    }

    companion object {
        private const val TAG = "JarvisNotes"
        const val MAX_HISTORY_DEPTH = 20
        const val HIDE_SETTLE_DELAY_MS = 140L
        const val MIN_WINDOW_WIDTH_DP = 220
        const val MIN_WINDOW_HEIGHT_DP = 220
        const val DEFAULT_WINDOW_WIDTH_DP = 320
        const val DEFAULT_WINDOW_HEIGHT_DP = 420
        const val MAX_HEIGHT_FRACTION = 0.82f

        private val CHECKBOX_REGEX = Regex("""^(\s*[-*+]\s*\[)([ xX])(\])(.*)$""")
        private val HEADING_REGEX = Regex("""^(#{1,6})\s+(.+?)\s*#*$""")
        private val BULLET_REGEX = Regex("""^(\s*)(?:[-*+•])\s+(.+)$""")
        private val NUMBERED_REGEX = Regex("""^(\s*)(\d+[.)])\s+(.+)$""")
        private val DIVIDER_REGEX = Regex("""^\s*(?:---+|\*\*\*+|___+)\s*$""")
        private val TABLE_SEP_REGEX = Regex("""^\s*\|?(?:\s*:?-{2,}:?\s*\|)+\s*:?-{2,}:?\s*\|?\s*$""")

        fun normalizeTags(raw: Any?): List<String> = JarvisNote.normalizeTagsList(raw)

        /**
         * Pure-JVM smart Markdown appender supporting `bullets`, `checklist`, `summary`,
         * `study_notes`, `qa_flashcards`, and `table` styles while avoiding duplicate lines
         * and keeping blank-line spacing clean.
         */
        fun smartAppendMarkdown(
            existing: String,
            addition: String,
            formatStyle: String = "bullets"
        ): String {
            val cleanExisting = existing.replace("\r\n", "\n").trimEnd()
            val cleanAddRaw = addition.replace("\r\n", "\n").trim()
            if (cleanAddRaw.isBlank()) return cleanExisting

            val style = formatStyle.trim().lowercase().replace('-', '_')
            val formattedAdd = formatAdditionForStyle(cleanAddRaw, style)
            if (cleanExisting.isBlank()) return formattedAdd

            // Deduplicate identical single/multi lines that are already present in existing note
            val existingNormLines = cleanExisting.lines()
                .map { normalizeDedupeLine(it) }
                .filter { it.isNotEmpty() }
                .toSet()

            val addLines = formattedAdd.lines()
            val filteredLines = addLines.filter { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("|") || trimmed.startsWith("```")) {
                    true
                } else {
                    normalizeDedupeLine(trimmed) !in existingNormLines
                }
            }
            val dedupedAdd = filteredLines.joinToString("\n").trim()
            if (dedupedAdd.isBlank()) return cleanExisting

            val lastExistingLine = cleanExisting.lines().lastOrNull { it.isNotBlank() }?.trim().orEmpty()
            val firstNewLine = dedupedAdd.lines().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val bothListItems = isListLine(lastExistingLine) && isListLine(firstNewLine)
            val separator = if (bothListItems) "\n" else "\n\n"
            return "$cleanExisting$separator$dedupedAdd"
        }

        private fun formatAdditionForStyle(raw: String, style: String): String {
            val lines = raw.lines()
            return when (style) {
                "checklist", "todo", "tasks" -> {
                    lines.mapNotNull { line ->
                        val t = line.trim()
                        when {
                            t.isEmpty() -> ""
                            t.startsWith("#") || CHECKBOX_REGEX.matches(line) -> line.trimEnd()
                            else -> {
                                val stripped = t
                                    .removePrefix("- ")
                                    .removePrefix("* ")
                                    .removePrefix("• ")
                                    .replaceFirst(Regex("""^\d+[.)]\s+"""), "")
                                    .trim()
                                if (stripped.isEmpty()) null else "- [ ] $stripped"
                            }
                        }
                    }.joinToString("\n").trim()
                }

                "bullets", "bullet", "list" -> {
                    val alreadyStructured = lines.any { l ->
                        val t = l.trim()
                        t.startsWith("#") || t.startsWith("|") || t.startsWith("```") || CHECKBOX_REGEX.matches(l)
                    }
                    if (alreadyStructured) {
                        raw
                    } else {
                        lines.map { line ->
                            val t = line.trim()
                            when {
                                t.isEmpty() -> ""
                                t.startsWith("- ") || t.startsWith("* ") || t.startsWith(">") -> line.trimEnd()
                                t.startsWith("• ") -> "- " + t.removePrefix("• ").trim()
                                NUMBERED_REGEX.matches(line) -> line.trimEnd()
                                else -> "- $t"
                            }
                        }.joinToString("\n").trim()
                    }
                }

                else -> raw
            }
        }

        private fun isListLine(trimmed: String): Boolean =
            trimmed.startsWith("- ") ||
                trimmed.startsWith("* ") ||
                trimmed.startsWith("+ ") ||
                trimmed.startsWith("• ") ||
                NUMBERED_REGEX.matches(trimmed)

        private fun normalizeDedupeLine(line: String): String =
            line.trim()
                .lowercase()
                .replace(Regex("""^[-*+•]\s*(?:\[[ xX]\]\s*)?"""), "")
                .replace(Regex("""\s+"""), " ")
                .trim()

        /**
         * Pure-JVM atomic Markdown checkbox toggler on exact 0-based `lineIndex`.
         * Flips `- [ ]` <-> `- [x]` (and `* [ ]` / `+ [ ]` / `- [X]`) while preserving
         * indentation and every other line untouched.
         */
        fun toggleMarkdownCheckbox(contentMd: String, lineIndex: Int): String {
            if (lineIndex < 0) return contentMd
            val normalized = contentMd.replace("\r\n", "\n")
            val lines = normalized.split("\n").toMutableList()
            if (lineIndex >= lines.size) return contentMd
            val match = CHECKBOX_REGEX.matchEntire(lines[lineIndex]) ?: return contentMd
            val prefix = match.groupValues[1]
            val stateChar = match.groupValues[2]
            val closeBracket = match.groupValues[3]
            val rest = match.groupValues[4]
            val toggledChar = if (stateChar.equals("x", ignoreCase = true)) " " else "x"
            lines[lineIndex] = "$prefix$toggledChar$closeBracket$rest"
            return lines.joinToString("\n")
        }

        /**
         * Pure-JVM parser for Gemini Semantic AI Adaptation output.
         * Accepts strict JSON, ```json fenced blocks, prose-wrapped JSON, or falls back gracefully
         * to clean Markdown when the model outputs raw Markdown.
         */
        fun parseAdaptResponse(raw: String): NoteAdaptResult? {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return null

            val jsonCandidate = extractJsonObjectCandidate(trimmed)
            if (jsonCandidate != null) {
                val parsed = runCatching { JSONObject(jsonCandidate) }.getOrNull()
                if (parsed != null) {
                    val md = parsed.optString("content_md", "")
                        .ifBlank { parsed.optString("content", "") }
                        .ifBlank { parsed.optString("markdown", "") }
                        .replace("\r\n", "\n")
                        .trim()
                    if (md.isNotBlank()) {
                        val title = parsed.optString("title", "").trim().takeIf { it.isNotEmpty() }
                        val summary = parsed.optString("summary", "")
                            .ifBlank { parsed.optString("change_summary", "") }
                            .trim()
                            .ifBlank { "Adapted note" }
                        val notebook = parsed.optString("notebook", "").trim().takeIf { it.isNotEmpty() }
                        val tags: List<String>? = when {
                            parsed.has("tags") && !parsed.isNull("tags") -> normalizeTags(parsed.opt("tags"))
                            parsed.has("tags_json") && !parsed.isNull("tags_json") -> normalizeTags(parsed.opt("tags_json"))
                            else -> null
                        }
                        return NoteAdaptResult(
                            title = title,
                            contentMd = md,
                            summary = summary,
                            notebook = notebook,
                            tags = tags
                        )
                    }
                }
            }

            // Graceful fallback for plain Markdown response (strip optional markdown code fence)
            var fallbackMd = trimmed
            val fenceRegex = Regex("""^```(?:markdown|md)?\s*\n([\s\S]*?)\n```\s*$""", RegexOption.IGNORE_CASE)
            fenceRegex.matchEntire(fallbackMd)?.let { fallbackMd = it.groupValues[1].trim() }
            if (fallbackMd.isBlank() || (fallbackMd.startsWith("{") && fallbackMd.endsWith("}"))) {
                return null
            }
            val firstLine = fallbackMd.lines().firstOrNull()?.trim().orEmpty()
            val h1Title = HEADING_REGEX.matchEntire(firstLine)?.takeIf { it.groupValues[1].length == 1 }?.groupValues?.get(2)?.trim()
            return NoteAdaptResult(
                title = h1Title,
                contentMd = fallbackMd.replace("\r\n", "\n"),
                summary = "Updated note"
            )
        }

        private fun extractJsonObjectCandidate(raw: String): String? {
            var body = raw.trim()
            val fenced = Regex("""```(?:json)?\s*\n?([\s\S]*?)\n?```""", RegexOption.IGNORE_CASE)
                .find(body)
                ?.groupValues
                ?.getOrNull(1)
                ?.trim()
            if (!fenced.isNullOrBlank() && fenced.contains("{")) {
                body = fenced
            }
            val start = body.indexOf('{')
            val end = body.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            return body.substring(start, end + 1)
        }

        /**
         * Pure-JVM Markdown block extractor preserving exact 0-based `lineIndex` on every block
         * so interactive checkboxes in both floating overlay and Compose sheet toggle reliably.
         */
        fun extractMarkdownPreviewBlocks(md: String): List<NoteMarkdownBlock> {
            val normalized = md.replace("\r\n", "\n")
            if (normalized.isBlank()) return emptyList()
            val lines = normalized.split("\n")
            val blocks = mutableListOf<NoteMarkdownBlock>()
            var inCodeFence = false

            var i = 0
            while (i < lines.size) {
                val line = lines[i]
                val trimmed = line.trim()

                if (trimmed.startsWith("```")) {
                    inCodeFence = !inCodeFence
                    i++
                    continue
                }
                if (inCodeFence) {
                    blocks.add(NoteMarkdownBlock.CodeLine(line, i))
                    i++
                    continue
                }
                if (trimmed.isEmpty()) {
                    i++
                    continue
                }
                if (DIVIDER_REGEX.matches(line)) {
                    blocks.add(NoteMarkdownBlock.Divider(i))
                    i++
                    continue
                }
                HEADING_REGEX.matchEntire(trimmed)?.let { m ->
                    blocks.add(NoteMarkdownBlock.Heading(m.groupValues[1].length.coerceIn(1, 6), m.groupValues[2].trim(), i))
                    i++
                    continue
                }
                CHECKBOX_REGEX.matchEntire(line)?.let { m ->
                    val leadingSpaces = line.takeWhile { it == ' ' || it == '\t' }.length
                    val indent = (leadingSpaces / 2).coerceIn(0, 3)
                    val checked = m.groupValues[2].equals("x", ignoreCase = true)
                    blocks.add(NoteMarkdownBlock.Checkbox(m.groupValues[4].trim(), checked, indent, i))
                    i++
                    continue
                }
                BULLET_REGEX.matchEntire(line)?.let { m ->
                    val indent = (m.groupValues[1].length / 2).coerceIn(0, 3)
                    blocks.add(NoteMarkdownBlock.Bullet(m.groupValues[2].trim(), indent, i))
                    i++
                    continue
                }
                NUMBERED_REGEX.matchEntire(line)?.let { m ->
                    val indent = (m.groupValues[1].length / 2).coerceIn(0, 3)
                    blocks.add(NoteMarkdownBlock.Numbered(m.groupValues[2], m.groupValues[3].trim(), indent, i))
                    i++
                    continue
                }
                if (trimmed.startsWith(">")) {
                    blocks.add(NoteMarkdownBlock.Quote(trimmed.removePrefix(">").trim(), i))
                    i++
                    continue
                }
                if (trimmed.contains("|") && (trimmed.startsWith("|") || trimmed.count { it == '|' } >= 2)) {
                    if (TABLE_SEP_REGEX.matches(trimmed)) {
                        i++
                        continue
                    }
                    val nextLine = lines.getOrNull(i + 1)?.trim().orEmpty()
                    val isHeader = TABLE_SEP_REGEX.matches(nextLine)
                    val cells = trimmed.trim('|').split("|").map { it.trim() }
                    blocks.add(NoteMarkdownBlock.TableRow(cells, isHeader = isHeader, lineIndex = i))
                    i++
                    continue
                }
                blocks.add(NoteMarkdownBlock.Paragraph(trimmed, i))
                i++
            }
            return blocks
        }
    }
}

/**
 * Stark dark-glass Movable & Resizable System-Wide Floating Note Studio Window (v6.2.0).
 *
 * - Draggable top header bar + tactile `32dp×32dp` bottom-right resize grip
 *   (`220dp×220dp` .. `(screenW-16dp) × (screenH*0.82)`)
 * - Rendered Markdown with clickable checkboxes (`- [ ]` <-> `- [x]`) persisting immediately to DB + CRDT
 * - 1-tap toggle to Edit Markdown (`EditText` + auto-enable keyboard focus!)
 * - Subtle accent border pulse + brief inline status banner on AI updates (e.g. `"Adapted: +3 facts"`)
 * - Compact controls: Note switcher (`☰`), `+ Screen`, `+ Cam`, `Undo ↩`, `Edit/Preview`, `⌨`, `Copy`/`Share`, `Minimize`, `×`
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class JarvisNoteWindowView(
    context: Context,
    private val manager: NotesManager,
    private val windowManager: WindowManager,
    private val layoutParamsProvider: () -> WindowManager.LayoutParams?
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var currentSnapshot: NoteWindowSnapshot? = null
    private var currentTheme: HudColorTheme = HudColorTheme.JARVIS_AMBER
    private var lastRenderedKey: String = ""
    private var lastBannerSeq: Int = 0
    private var switcherOpen: Boolean = false
    private var borderPulseAnim: ValueAnimator? = null
    private var hideBannerRunnable: Runnable? = null

    // Expanded dark-glass card
    private val expandedCard: FrameLayout
    private val expandedBg: GradientDrawable
    private val headerBar: LinearLayout
    private val headerDot: View
    private val titleView: TextView
    private val switcherBtn: TextView
    private val switcherBtnBg: GradientDrawable
    private val editToggleBtn: TextView
    private val editToggleBtnBg: GradientDrawable
    private val keyboardBtn: TextView
    private val keyboardBtnBg: GradientDrawable

    // Collapsible Note Switcher Drawer
    private val switcherDrawer: HorizontalScrollView
    private val switcherChipsRow: LinearLayout

    // Compact Studio Action Bar (+ Screen, + Cam, Undo, Copy, Share)
    private val studioToolbar: HorizontalScrollView
    private val undoChip: TextView
    private val undoChipBg: GradientDrawable

    // Inline AI Status Banner
    private val statusBannerView: TextView
    private val statusBannerBg: GradientDrawable

    // Rendered Markdown Preview Container
    private val previewScroll: ScrollView
    private val previewColumn: LinearLayout

    // 1-tap Markdown Editor Container
    private val editorContainer: LinearLayout
    private val titleEditInput: EditText
    private val bodyEditInput: EditText
    private val saveEditBtn: TextView
    private val saveEditBtnBg: GradientDrawable

    // Bottom-right tactile resize grip
    private val resizeGripView: NoteResizeGripView

    // Minimized draggable pill
    private val minimizedPill: LinearLayout
    private val minimizedBg: GradientDrawable
    private val miniDot: View
    private val miniTitleView: TextView

    init {
        val pad = (2f * density).roundToInt()
        setPadding(pad, pad, pad, pad)

        expandedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 15f * density
            setColor(0xEE080B12.toInt())
            setStroke((1.35f * density).roundToInt().coerceAtLeast(1), 0xB8F0B44C.toInt())
        }
        expandedCard = FrameLayout(context).apply {
            background = expandedBg
            elevation = 10f * density
            clipToOutline = true
        }

        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // 1. Draggable Top Header Bar
        headerBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x28FFFFFF)
            setPadding((9f * density).roundToInt(), (6f * density).roundToInt(), (6f * density).roundToInt(), (6f * density).roundToInt())
            setOnTouchListener(createWindowDragTouchListener(allowTapRestore = false))
        }

        headerDot = View(context).apply {
            val sz = (7f * density).roundToInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginEnd = (6f * density).roundToInt() }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFFFF3D6.toInt())
            }
        }

        titleView = TextView(context).apply {
            text = "J.A.R.V.I.S. Notes"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFF4F7FB.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        switcherBtnBg = createHeaderBtnBg(false)
        switcherBtn = createHeaderButton("☰", "Switch note", switcherBtnBg) {
            switcherOpen = !switcherOpen
            if (switcherOpen) populateNoteSwitcherChips()
            switcherDrawer.visibility = if (switcherOpen) View.VISIBLE else View.GONE
            refreshHeaderToggleStates()
        }

        editToggleBtnBg = createHeaderBtnBg(false)
        editToggleBtn = createHeaderButton("✎", "Toggle edit or preview", editToggleBtnBg) {
            val snap = currentSnapshot ?: return@createHeaderButton
            if (snap.editMode) {
                commitEditorFieldsIfChanged()
                manager.setEditMode(false)
            } else {
                manager.setEditMode(true)
            }
        }

        keyboardBtnBg = createHeaderBtnBg(false)
        keyboardBtn = createHeaderButton("⌨", "Toggle keyboard input", keyboardBtnBg) {
            manager.toggleKeyboardFocusable()
        }

        val minBtn = createHeaderButton("—", "Minimize note window") {
            if (currentSnapshot?.editMode == true) commitEditorFieldsIfChanged()
            manager.setMinimized(true)
        }
        val closeBtn = createHeaderButton("×", "Close note window") {
            if (currentSnapshot?.editMode == true) commitEditorFieldsIfChanged()
            manager.closeWindow()
        }

        headerBar.addView(headerDot)
        headerBar.addView(titleView)
        headerBar.addView(switcherBtn)
        headerBar.addView(editToggleBtn)
        headerBar.addView(keyboardBtn)
        headerBar.addView(minBtn)
        headerBar.addView(closeBtn)
        contentCol.addView(headerBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 2. Collapsible In-Window Note Switcher Drawer
        switcherChipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((7f * density).roundToInt(), (5f * density).roundToInt(), (7f * density).roundToInt(), (5f * density).roundToInt())
        }
        switcherDrawer = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(0x3D000000)
            visibility = View.GONE
            addView(switcherChipsRow)
        }
        contentCol.addView(switcherDrawer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 3. Compact Studio Action Toolbar (+ Screen, + Cam, Undo, Copy, Share)
        val toolbarRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((7f * density).roundToInt(), (4f * density).roundToInt(), (7f * density).roundToInt(), (4f * density).roundToInt())
        }

        val addScreenChip = createActionChip("+ Screen", "Extract facts from current screen") {
            manager.triggerQuickScreenCapture()
        }
        val addCamChip = createActionChip("+ Cam", "Extract facts from rear camera") {
            manager.triggerQuickCameraCapture()
        }
        undoChipBg = createChipBg(0x24FFFFFF, 0x42FFFFFF)
        undoChip = createActionChip("Undo ↩", "Undo last note change (long-press to Redo)", undoChipBg) {
            manager.undo()
        }.apply {
            setOnLongClickListener {
                manager.redo()
                true
            }
        }
        val copyChip = createActionChip("Copy", "Copy Markdown to clipboard") {
            copyActiveMarkdown()
        }
        val shareChip = createActionChip("Share", "Share Markdown note") {
            shareActiveMarkdown()
        }

        toolbarRow.addView(addScreenChip)
        toolbarRow.addView(addCamChip)
        toolbarRow.addView(undoChip)
        toolbarRow.addView(copyChip)
        toolbarRow.addView(shareChip)

        studioToolbar = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(0x1CFFFFFF)
            addView(toolbarRow)
        }
        contentCol.addView(studioToolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 4. Brief Inline AI Status Banner (e.g., "Adapted: +3 facts")
        statusBannerBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 8f * density
            setColor(0x33F0B44C)
            setStroke((0.8f * density).roundToInt().coerceAtLeast(1), 0x88F0B44C.toInt())
        }
        statusBannerView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFFFF3D6.toInt())
            background = statusBannerBg
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding((8f * density).roundToInt(), (4f * density).roundToInt(), (8f * density).roundToInt(), (4f * density).roundToInt())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins((8f * density).roundToInt(), (5f * density).roundToInt(), (8f * density).roundToInt(), (2f * density).roundToInt())
            }
        }
        contentCol.addView(statusBannerView)

        // 5. Rendered Markdown Preview ScrollView
        previewColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (11f * density).roundToInt(),
                (8f * density).roundToInt(),
                (11f * density).roundToInt(),
                (28f * density).roundToInt()
            )
        }
        previewScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(previewColumn, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        contentCol.addView(previewScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 6. 1-Tap Markdown Edit Container
        editorContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((9f * density).roundToInt(), (6f * density).roundToInt(), (9f * density).roundToInt(), (26f * density).roundToInt())
            visibility = View.GONE
        }

        titleEditInput = EditText(context).apply {
            hint = "Note title"
            setHintTextColor(0x8894A3B8.toInt())
            setTextColor(0xFFF8FAFC.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_NEXT
            background = createChipBg(0x22FFFFFF, 0x40FFFFFF)
            setPadding((9f * density).roundToInt(), (6f * density).roundToInt(), (9f * density).roundToInt(), (6f * density).roundToInt())
        }
        editorContainer.addView(
            titleEditInput,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = (6f * density).roundToInt()
            }
        )

        bodyEditInput = EditText(context).apply {
            hint = "# Markdown notes...\n- [ ] Checklist item\n- Bullet point"
            setHintTextColor(0x8894A3B8.toInt())
            setTextColor(0xFFE2E8F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            isSingleLine = false
            background = createChipBg(0x1CFFFFFF, 0x3AFFFFFF)
            setPadding((9f * density).roundToInt(), (7f * density).roundToInt(), (9f * density).roundToInt(), (7f * density).roundToInt())
        }
        editorContainer.addView(
            bodyEditInput,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                bottomMargin = (6f * density).roundToInt()
            }
        )

        val editFooterRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        val cancelEditBtn = createActionChip("Preview", "Return to rendered preview") {
            commitEditorFieldsIfChanged()
            manager.setEditMode(false)
        }
        saveEditBtnBg = createChipBg(0xCCF0B44C.toInt(), 0xFFF0B44C.toInt())
        saveEditBtn = TextView(context).apply {
            text = "Save"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFF080B12.toInt())
            background = saveEditBtnBg
            setPadding((12f * density).roundToInt(), (5f * density).roundToInt(), (12f * density).roundToInt(), (5f * density).roundToInt())
            setOnClickListener {
                commitEditorFieldsIfChanged(banner = "Saved edit")
                manager.setEditMode(false)
            }
        }
        editFooterRow.addView(cancelEditBtn)
        editFooterRow.addView(saveEditBtn)
        editorContainer.addView(editFooterRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        contentCol.addView(editorContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        expandedCard.addView(contentCol)

        // 7. Tactile 32dp x 32dp Bottom-Right Corner Resize Grip
        val gripSize = (32f * density).roundToInt()
        resizeGripView = NoteResizeGripView(context).apply {
            contentDescription = "Drag to resize note window"
            layoutParams = LayoutParams(gripSize, gripSize).apply {
                gravity = Gravity.BOTTOM or Gravity.END
            }
            setOnTouchListener(createResizeTouchListener())
        }
        expandedCard.addView(resizeGripView)
        addView(expandedCard, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // ----- MINIMIZED DRAGGABLE PILL -----
        minimizedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 22f * density
            setColor(0xEE080B12.toInt())
            setStroke((1.35f * density).roundToInt().coerceAtLeast(1), 0xCCF0B44C.toInt())
        }
        minimizedPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = minimizedBg
            elevation = 8f * density
            setPadding((10f * density).roundToInt(), (6f * density).roundToInt(), (8f * density).roundToInt(), (6f * density).roundToInt())
            visibility = View.GONE
            setOnTouchListener(createWindowDragTouchListener(allowTapRestore = true))
        }
        miniDot = View(context).apply {
            val sz = (8f * density).roundToInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginEnd = (7f * density).roundToInt() }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFF0B44C.toInt())
            }
        }
        miniTitleView = TextView(context).apply {
            text = "Note"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFF4F7FB.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = (140f * density).roundToInt()
        }
        val expandHint = TextView(context).apply {
            text = "⤢"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(0xFFF0B44C.toInt())
            setPadding((7f * density).roundToInt(), 0, (4f * density).roundToInt(), 0)
        }
        val miniClose = createHeaderButton("×", "Close note window") { manager.closeWindow() }
        minimizedPill.addView(miniDot)
        minimizedPill.addView(miniTitleView)
        minimizedPill.addView(expandHint)
        minimizedPill.addView(miniClose)
        addView(minimizedPill, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev?.actionMasked == MotionEvent.ACTION_OUTSIDE && currentSnapshot?.keyboardFocusable == true) {
            if (currentSnapshot?.editMode == true) {
                commitEditorFieldsIfChanged()
            }
            hideSoftKeyboard()
            manager.setKeyboardFocusable(false)
        }
        return super.dispatchTouchEvent(ev)
    }

    fun renderSnapshot(snap: NoteWindowSnapshot, theme: HudColorTheme) {
        val prev = currentSnapshot
        val prevFocusable = prev?.keyboardFocusable == true
        val prevEditMode = prev?.editMode == true
        currentSnapshot = snap
        currentTheme = theme

        val accent = theme.primaryArgb
        val highlight = theme.accentArgb
        expandedBg.setStroke((1.35f * density).roundToInt().coerceAtLeast(1), ImageCanvasEngine.withAlpha(accent, 190))
        minimizedBg.setStroke((1.35f * density).roundToInt().coerceAtLeast(1), ImageCanvasEngine.withAlpha(accent, 210))
        (headerDot.background as? GradientDrawable)?.setColor(highlight)
        (miniDot.background as? GradientDrawable)?.setColor(accent)
        saveEditBtnBg.setColor(ImageCanvasEngine.withAlpha(accent, 230))
        saveEditBtnBg.setStroke((1f * density).roundToInt().coerceAtLeast(1), accent)
        resizeGripView.setAccentColor(accent)
        refreshHeaderToggleStates()

        val pinPrefix = if (snap.pinned) "★ " else ""
        titleView.text = "$pinPrefix${snap.title}"
        miniTitleView.text = "$pinPrefix${snap.title}"

        // Update Undo chip visual readiness
        undoChip.alpha = if (snap.canUndo) 1f else 0.45f
        undoChip.isEnabled = snap.canUndo || snap.canRedo

        // Trigger subtle border pulse + status banner on new AI/sync status updates
        if (snap.statusBanner.isNotBlank() && snap.statusBannerSeq != lastBannerSeq) {
            lastBannerSeq = snap.statusBannerSeq
            showStatusBannerAndPulse(snap.statusBanner, accent, highlight)
        }

        if (snap.minimized) {
            expandedCard.visibility = View.GONE
            minimizedPill.visibility = View.VISIBLE
            if (prevFocusable) hideSoftKeyboard()
            return
        }

        minimizedPill.visibility = View.GONE
        expandedCard.visibility = View.VISIBLE

        if (snap.editMode) {
            previewScroll.visibility = View.GONE
            editorContainer.visibility = View.VISIBLE
            if (!prevEditMode || prev?.noteId != snap.noteId) {
                titleEditInput.setText(snap.title)
                bodyEditInput.setText(snap.contentMd)
                bodyEditInput.setSelection(bodyEditInput.text?.length ?: 0)
            }
            if (snap.keyboardFocusable && !prevFocusable) {
                bodyEditInput.requestFocus()
                showSoftKeyboard(bodyEditInput)
            }
        } else {
            editorContainer.visibility = View.GONE
            previewScroll.visibility = View.VISIBLE
            if (!snap.keyboardFocusable && prevFocusable) {
                hideSoftKeyboard()
            }
            val renderKey = "${snap.noteId}:${snap.revision}:${theme.name}"
            if (renderKey != lastRenderedKey) {
                lastRenderedKey = renderKey
                rebuildMarkdownPreview(snap, theme)
            }
        }

        if (switcherOpen) {
            populateNoteSwitcherChips()
        }
    }

    private fun showStatusBannerAndPulse(text: String, accent: Int, highlight: Int) {
        statusBannerBg.setColor(ImageCanvasEngine.withAlpha(accent, 52))
        statusBannerBg.setStroke((0.9f * density).roundToInt().coerceAtLeast(1), ImageCanvasEngine.withAlpha(accent, 175))
        statusBannerView.setTextColor(highlight)
        statusBannerView.text = text
        statusBannerView.alpha = 1f
        statusBannerView.visibility = View.VISIBLE

        hideBannerRunnable?.let { removeCallbacks(it) }
        val hideRun = Runnable {
            statusBannerView.animate()
                .alpha(0f)
                .setDuration(260L)
                .withEndAction { statusBannerView.visibility = View.GONE }
                .start()
        }
        hideBannerRunnable = hideRun
        postDelayed(hideRun, 3_600L)

        // Subtle accent border pulse on AI update
        borderPulseAnim?.cancel()
        borderPulseAnim = ValueAnimator.ofFloat(0f, 1f, 0f).apply {
            duration = 680L
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                val strokeW = ((1.35f + 1.25f * t) * density).roundToInt().coerceAtLeast(1)
                val alpha = (190 + (65 * t).roundToInt()).coerceIn(190, 255)
                expandedBg.setStroke(strokeW, ImageCanvasEngine.withAlpha(accent, alpha))
            }
            start()
        }
    }

    private fun rebuildMarkdownPreview(snap: NoteWindowSnapshot, theme: HudColorTheme) {
        previewColumn.removeAllViews()
        val accent = theme.primaryArgb
        val highlight = theme.accentArgb

        // Metadata line: notebook + tag pills
        val metaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = (7f * density).roundToInt()
            }
        }
        val nbPill = TextView(context).apply {
            text = snap.notebook
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(accent)
            background = createChipBg(ImageCanvasEngine.withAlpha(accent, 38), ImageCanvasEngine.withAlpha(accent, 110))
            setPadding((6f * density).roundToInt(), (2f * density).roundToInt(), (6f * density).roundToInt(), (2f * density).roundToInt())
        }
        metaRow.addView(nbPill)
        for (tag in snap.tags.take(4)) {
            val tagPill = TextView(context).apply {
                text = "#$tag"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                setTextColor(0xFFB8C4D4.toInt())
                background = createChipBg(0x1CFFFFFF, 0x34FFFFFF)
                setPadding((5f * density).roundToInt(), (2f * density).roundToInt(), (5f * density).roundToInt(), (2f * density).roundToInt())
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = (4f * density).roundToInt()
                }
            }
            metaRow.addView(tagPill)
        }
        previewColumn.addView(metaRow)

        val blocks = NotesManager.extractMarkdownPreviewBlocks(snap.contentMd)
        if (blocks.isEmpty()) {
            val emptyHint = TextView(context).apply {
                text = "Empty note. Tap ✎ to type, or tap + Screen / + Cam to capture structured facts."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(0x9994A3B8.toInt())
                setPadding(0, (8f * density).roundToInt(), 0, (8f * density).roundToInt())
            }
            previewColumn.addView(emptyHint)
            return
        }

        for (block in blocks) {
            when (block) {
                is NoteMarkdownBlock.Heading -> {
                    val tv = TextView(context).apply {
                        text = formatInlineMarkdown(block.text, accent)
                        setTextSize(
                            TypedValue.COMPLEX_UNIT_SP,
                            when (block.level) {
                                1 -> 14.5f
                                2 -> 13.2f
                                else -> 12.2f
                            }
                        )
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(if (block.level <= 2) highlight else accent)
                        setPadding(0, (7f * density).roundToInt(), 0, (3f * density).roundToInt())
                    }
                    previewColumn.addView(tv)
                }

                is NoteMarkdownBlock.Checkbox -> {
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.TOP
                        setPadding(
                            (block.indentLevel * 12f * density).roundToInt(),
                            (4f * density).roundToInt(),
                            (4f * density).roundToInt(),
                            (4f * density).roundToInt()
                        )
                        isClickable = true
                        setOnClickListener {
                            manager.toggleCheckbox(snap.noteId, block.lineIndex)
                        }
                    }
                    val boxView = TextView(context).apply {
                        text = if (block.checked) "☑" else "☐"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        setTextColor(if (block.checked) accent else 0xFFCBD5E1.toInt())
                        setPadding(0, 0, (7f * density).roundToInt(), 0)
                    }
                    val labelView = TextView(context).apply {
                        text = formatInlineMarkdown(block.text, accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
                        setTextColor(if (block.checked) 0x8894A3B8.toInt() else 0xFFE8EEF6.toInt())
                        if (block.checked) {
                            paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                        }
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    row.addView(boxView)
                    row.addView(labelView)
                    previewColumn.addView(row)
                }

                is NoteMarkdownBlock.Bullet -> {
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.TOP
                        setPadding(
                            (block.indentLevel * 12f * density).roundToInt(),
                            (2.5f * density).roundToInt(),
                            0,
                            (2.5f * density).roundToInt()
                        )
                    }
                    val dot = TextView(context).apply {
                        text = "•"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setTextColor(accent)
                        setPadding((2f * density).roundToInt(), 0, (7f * density).roundToInt(), 0)
                    }
                    val label = TextView(context).apply {
                        text = formatInlineMarkdown(block.text, accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
                        setTextColor(0xFFE2E8F0.toInt())
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    row.addView(dot)
                    row.addView(label)
                    previewColumn.addView(row)
                }

                is NoteMarkdownBlock.Numbered -> {
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.TOP
                        setPadding(
                            (block.indentLevel * 12f * density).roundToInt(),
                            (2.5f * density).roundToInt(),
                            0,
                            (2.5f * density).roundToInt()
                        )
                    }
                    val num = TextView(context).apply {
                        text = block.number
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(accent)
                        setPadding(0, 0, (6f * density).roundToInt(), 0)
                    }
                    val label = TextView(context).apply {
                        text = formatInlineMarkdown(block.text, accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
                        setTextColor(0xFFE2E8F0.toInt())
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    row.addView(num)
                    row.addView(label)
                    previewColumn.addView(row)
                }

                is NoteMarkdownBlock.Quote -> {
                    val quoteRow = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, (3f * density).roundToInt(), 0, (3f * density).roundToInt())
                    }
                    val bar = View(context).apply {
                        setBackgroundColor(ImageCanvasEngine.withAlpha(accent, 180))
                        layoutParams = LinearLayout.LayoutParams((2.5f * density).roundToInt().coerceAtLeast(2), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                            marginEnd = (7f * density).roundToInt()
                        }
                    }
                    val txt = TextView(context).apply {
                        text = formatInlineMarkdown(block.text, accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
                        setTypeface(null, Typeface.ITALIC)
                        setTextColor(0xFFCBD5E1.toInt())
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    quoteRow.addView(bar)
                    quoteRow.addView(txt)
                    previewColumn.addView(quoteRow)
                }

                is NoteMarkdownBlock.CodeLine -> {
                    val codeView = TextView(context).apply {
                        text = block.text
                        typeface = Typeface.MONOSPACE
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        setTextColor(0xFFCBD5E1.toInt())
                        setBackgroundColor(0x38000000)
                        setPadding((7f * density).roundToInt(), (2f * density).roundToInt(), (7f * density).roundToInt(), (2f * density).roundToInt())
                    }
                    previewColumn.addView(codeView)
                }

                is NoteMarkdownBlock.TableRow -> {
                    val rowView = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setBackgroundColor(if (block.isHeader) ImageCanvasEngine.withAlpha(accent, 34) else 0x16FFFFFF)
                        setPadding((5f * density).roundToInt(), (3f * density).roundToInt(), (5f * density).roundToInt(), (3f * density).roundToInt())
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = (1.5f * density).roundToInt()
                        }
                    }
                    for (cell in block.cells) {
                        val tv = TextView(context).apply {
                            text = formatInlineMarkdown(cell, accent)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
                            if (block.isHeader) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            setTextColor(if (block.isHeader) highlight else 0xFFE2E8F0.toInt())
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginEnd = (4f * density).roundToInt()
                            }
                        }
                        rowView.addView(tv)
                    }
                    previewColumn.addView(rowView)
                }

                is NoteMarkdownBlock.Divider -> {
                    val line = View(context).apply {
                        setBackgroundColor(0x38FFFFFF)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (1f * density).roundToInt().coerceAtLeast(1)).apply {
                            topMargin = (6f * density).roundToInt()
                            bottomMargin = (6f * density).roundToInt()
                        }
                    }
                    previewColumn.addView(line)
                }

                is NoteMarkdownBlock.Paragraph -> {
                    val tv = TextView(context).apply {
                        text = formatInlineMarkdown(block.text, accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
                        setTextColor(0xFFE2E8F0.toInt())
                        setPadding(0, (3f * density).roundToInt(), 0, (3f * density).roundToInt())
                    }
                    previewColumn.addView(tv)
                }
            }
        }
    }

    private fun formatInlineMarkdown(raw: String, accent: Int): CharSequence {
        val sb = SpannableStringBuilder()
        var i = 0
        while (i < raw.length) {
            when {
                raw.startsWith("**", i) -> {
                    val end = raw.indexOf("**", i + 2)
                    if (end > i + 2) {
                        val startOut = sb.length
                        sb.append(raw.substring(i + 2, end))
                        sb.setSpan(StyleSpan(Typeface.BOLD), startOut, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 2
                    } else {
                        sb.append(raw[i++])
                    }
                }
                raw[i] == '`' -> {
                    val end = raw.indexOf('`', i + 1)
                    if (end > i + 1) {
                        val startOut = sb.length
                        sb.append(raw.substring(i + 1, end))
                        sb.setSpan(TypefaceSpan("monospace"), startOut, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(BackgroundColorSpan(0x38000000), startOut, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(ForegroundColorSpan(accent), startOut, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 1
                    } else {
                        sb.append(raw[i++])
                    }
                }
                raw[i] == '*' && (i + 1 < raw.length && raw[i + 1] != ' ') -> {
                    val end = raw.indexOf('*', i + 1)
                    if (end > i + 1) {
                        val startOut = sb.length
                        sb.append(raw.substring(i + 1, end))
                        sb.setSpan(StyleSpan(Typeface.ITALIC), startOut, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 1
                    } else {
                        sb.append(raw[i++])
                    }
                }
                else -> sb.append(raw[i++])
            }
        }
        return sb
    }

    private fun populateNoteSwitcherChips() {
        switcherChipsRow.removeAllViews()
        val accent = currentTheme.primaryArgb
        val activeId = currentSnapshot?.noteId

        val newChip = createActionChip("+ New", "Create new note", createChipBg(ImageCanvasEngine.withAlpha(accent, 70), accent)) {
            switcherOpen = false
            switcherDrawer.visibility = View.GONE
            refreshHeaderToggleStates()
            manager.createQuickNote()
        }
        switcherChipsRow.addView(newChip)

        val notes = manager.listAvailableNotes().take(15)
        for (note in notes) {
            val selected = note.noteId == activeId
            val bg = if (selected) {
                createChipBg(ImageCanvasEngine.withAlpha(accent, 190), accent)
            } else {
                createChipBg(0x28FFFFFF, 0x48FFFFFF)
            }
            val label = (if (note.pinned) "★ " else "") + note.title.take(20)
            val chip = createActionChip(label, "Open ${note.title}", bg) {
                switcherOpen = false
                switcherDrawer.visibility = View.GONE
                refreshHeaderToggleStates()
                manager.openWindow(noteId = note.noteId)
            }.apply {
                setTextColor(if (selected) 0xFF080B12.toInt() else 0xFFF4F7FB.toInt())
            }
            switcherChipsRow.addView(chip)
        }
    }

    private fun commitEditorFieldsIfChanged(banner: String? = null) {
        val snap = currentSnapshot ?: return
        val newTitle = titleEditInput.text?.toString().orEmpty()
        val newBody = bodyEditInput.text?.toString().orEmpty()
        manager.saveManualEdit(
            noteId = snap.noteId,
            title = newTitle,
            contentMd = newBody,
            pushUndo = true,
            statusBanner = banner
        )
    }

    private fun copyActiveMarkdown() {
        val snap = currentSnapshot ?: return
        val md = buildExportMarkdown(snap)
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText(snap.title, md))
            manager.setStatusBanner("Copied Markdown")
        }
    }

    private fun shareActiveMarkdown() {
        val snap = currentSnapshot ?: return
        val md = buildExportMarkdown(snap)
        runCatching {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/markdown"
                putExtra(Intent.EXTRA_SUBJECT, snap.title)
                putExtra(Intent.EXTRA_TEXT, md)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(intent, "Share ${snap.title}").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        }.onFailure {
            copyActiveMarkdown()
        }
    }

    private fun buildExportMarkdown(snap: NoteWindowSnapshot): String = buildString {
        appendLine("# ${snap.title}")
        if (snap.notebook.isNotBlank() || snap.tags.isNotEmpty()) {
            val tagPart = if (snap.tags.isNotEmpty()) " | ${snap.tags.joinToString(" ") { "#$it" }}" else ""
            appendLine("> Notebook: ${snap.notebook}$tagPart")
            appendLine()
        }
        append(snap.contentMd)
    }.trim()

    fun releaseResources() {
        borderPulseAnim?.cancel()
        borderPulseAnim = null
        hideBannerRunnable?.let { removeCallbacks(it) }
        hideBannerRunnable = null
        hideSoftKeyboard()
        lastRenderedKey = ""
    }

    private fun showSoftKeyboard(target: View) {
        post {
            runCatching {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun hideSoftKeyboard() {
        runCatching {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(windowToken, 0)
        }
    }

    private fun refreshHeaderToggleStates() {
        val accent = currentTheme.primaryArgb
        val kbdOn = currentSnapshot?.keyboardFocusable == true
        val editOn = currentSnapshot?.editMode == true
        editToggleBtn.text = if (editOn) "👁" else "✎"
        styleHeaderToggle(keyboardBtn, keyboardBtnBg, kbdOn, accent)
        styleHeaderToggle(editToggleBtn, editToggleBtnBg, editOn, accent)
        styleHeaderToggle(switcherBtn, switcherBtnBg, switcherOpen, accent)
    }

    private fun styleHeaderToggle(btn: TextView, bg: GradientDrawable, active: Boolean, accent: Int) {
        if (active) {
            bg.setColor(ImageCanvasEngine.withAlpha(accent, 210))
            btn.setTextColor(0xFF080B12.toInt())
        } else {
            bg.setColor(0x28FFFFFF)
            btn.setTextColor(0xFFE2E8F0.toInt())
        }
    }

    private fun createHeaderBtnBg(active: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(if (active) 0xCCF0B44C.toInt() else 0x28FFFFFF)
    }

    private fun createChipBg(fillColor: Int, strokeColor: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 9f * density
        setColor(fillColor)
        setStroke((0.8f * density).roundToInt().coerceAtLeast(1), strokeColor)
    }

    private fun createHeaderButton(
        label: String,
        desc: String,
        bg: GradientDrawable = createHeaderBtnBg(false),
        onClick: () -> Unit
    ): TextView {
        val sz = (24f * density).roundToInt()
        return TextView(context).apply {
            text = label
            contentDescription = desc
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFE2E8F0.toInt())
            background = bg
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                marginStart = (4f * density).roundToInt()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createActionChip(
        label: String,
        desc: String,
        bg: GradientDrawable = createChipBg(0x24FFFFFF, 0x42FFFFFF),
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            contentDescription = desc
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(0xFFF4F7FB.toInt())
            background = bg
            setPadding((8f * density).roundToInt(), (4f * density).roundToInt(), (8f * density).roundToInt(), (4f * density).roundToInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = (5f * density).roundToInt()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createWindowDragTouchListener(allowTapRestore: Boolean): OnTouchListener {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        return OnTouchListener { _, ev ->
            val params = layoutParamsProvider() ?: return@OnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downRawX).roundToInt()
                    val dy = (ev.rawY - downRawY).roundToInt()
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                    }
                    if (moved) {
                        val metrics = manager.resolveScreenMetrics()
                        val w = if (params.width > 0) params.width else width.coerceAtLeast(160)
                        val h = if (params.height > 0) params.height else height.coerceAtLeast(60)
                        val edge = (6f * density).roundToInt()
                        val minX = edge
                        val maxX = (metrics.widthPx - w - edge).coerceAtLeast(minX)
                        val minY = metrics.topInsetPx + edge
                        val maxY = (metrics.heightPx - metrics.bottomInsetPx - h - edge).coerceAtLeast(minY)
                        params.x = (startX + dx).coerceIn(minX, maxX)
                        params.y = (startY + dy).coerceIn(minY, maxY)
                        runCatching { windowManager.updateViewLayout(this@JarvisNoteWindowView, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        manager.commitTouchBounds(params.x, params.y, params.width, params.height)
                    } else if (allowTapRestore && ev.actionMasked == MotionEvent.ACTION_UP) {
                        manager.setMinimized(false)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun createResizeTouchListener(): OnTouchListener {
        var downRawX = 0f
        var downRawY = 0f
        var startW = 0
        var startH = 0
        return OnTouchListener { _, ev ->
            val params = layoutParamsProvider() ?: return@OnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startW = if (params.width > 0) params.width else width
                    startH = if (params.height > 0) params.height else height
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val metrics = manager.resolveScreenMetrics()
                    val minW = (NotesManager.MIN_WINDOW_WIDTH_DP * density).roundToInt()
                    val minH = (NotesManager.MIN_WINDOW_HEIGHT_DP * density).roundToInt()
                    val maxW = (metrics.widthPx - (16f * density).roundToInt()).coerceAtLeast(minW)
                    val maxH = (metrics.heightPx * NotesManager.MAX_HEIGHT_FRACTION).roundToInt().coerceAtLeast(minH)

                    val desiredW = (startW + (ev.rawX - downRawX).roundToInt()).coerceIn(minW, maxW)
                    val desiredH = (startH + (ev.rawY - downRawY).roundToInt()).coerceIn(minH, maxH)
                    val clamped = ImageCanvasEngine.clampWindowBounds(
                        xPx = params.x,
                        yPx = params.y,
                        widthPx = desiredW,
                        heightPx = desiredH,
                        screenWidthPx = metrics.widthPx,
                        screenHeightPx = metrics.heightPx,
                        minWidthPx = minW,
                        minHeightPx = minH,
                        maxWidthPx = maxW,
                        maxHeightPx = maxH,
                        topInsetPx = metrics.topInsetPx,
                        bottomInsetPx = metrics.bottomInsetPx,
                        edgeMarginPx = (8f * density).roundToInt()
                    )
                    params.x = clamped.xPx
                    params.y = clamped.yPx
                    params.width = clamped.widthPx
                    params.height = clamped.heightPx
                    runCatching { windowManager.updateViewLayout(this@JarvisNoteWindowView, params) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    manager.commitTouchBounds(params.x, params.y, params.width, params.height)
                    true
                }
                else -> false
            }
        }
    }

    private class NoteResizeGripView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * density
            strokeCap = Paint.Cap.ROUND
            color = 0xCCF0B44C.toInt()
        }

        fun setAccentColor(argb: Int) {
            paint.color = ImageCanvasEngine.withAlpha(argb, 210)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val pad = 6f * density
            val step = 5f * density
            for (i in 0..2) {
                val offset = pad + i * step
                canvas.drawLine(w - offset, h - pad, w - pad, h - offset, paint)
            }
        }
    }
}
