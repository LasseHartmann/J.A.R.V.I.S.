import React, { useCallback, useEffect, useRef, useState } from "react";
import {
  Camera,
  Check,
  ChevronDown,
  Copy,
  Download,
  Edit3,
  Eye,
  Monitor,
  Pin,
  PinOff,
  Plus,
  Redo2,
  Star,
  StickyNote,
  Undo2,
  X,
} from "lucide-react";
import { MarkdownNoteView } from "../components/MarkdownNoteView";
import { resolveFinish } from "../theme/starkTheme";
import { NotesStatePayload, SmartNote } from "../types";

const BASE = window.jarvisDesktop?.backendBaseUrl || "http://127.0.0.1:8765";
const WS_URL = window.jarvisDesktop?.backendWsUrl || "ws://127.0.0.1:8765/ws/ui";

export const NotesWindowView: React.FC = () => {
  const [notes, setNotes] = useState<SmartNote[]>([]);
  const [activeNote, setActiveNote] = useState<SmartNote | null>(null);
  const [canUndo, setCanUndo] = useState(false);
  const [canRedo, setCanRedo] = useState(false);
  const [pinned, setPinned] = useState(true);
  const [switcherOpen, setSwitcherOpen] = useState(false);
  const [editMode, setEditMode] = useState(false);
  const [busy, setBusy] = useState(false);
  const [pulseHighlight, setPulseHighlight] = useState(false);
  const [toast, setToast] = useState("");
  const [copied, setCopied] = useState(false);

  // Edit drafts
  const [titleDraft, setTitleDraft] = useState("");
  const [notebookDraft, setNotebookDraft] = useState("Inbox");
  const [tagsDraft, setTagsDraft] = useState("");
  const [contentDraft, setContentDraft] = useState("");

  const switcherRef = useRef<HTMLDivElement | null>(null);
  const toastTimerRef = useRef<number | null>(null);
  const pulseTimerRef = useRef<number | null>(null);
  const wsRef = useRef<WebSocket | null>(null);
  const editModeRef = useRef(false);

  useEffect(() => {
    editModeRef.current = editMode;
  }, [editMode]);

  const showToast = useCallback((message: string) => {
    if (!message) return;
    setToast(message);
    if (toastTimerRef.current) window.clearTimeout(toastTimerRef.current);
    toastTimerRef.current = window.setTimeout(() => setToast(""), 2800);
  }, []);

  const triggerHighlightPulse = useCallback(() => {
    setPulseHighlight(false);
    window.requestAnimationFrame(() => {
      setPulseHighlight(true);
      if (pulseTimerRef.current) window.clearTimeout(pulseTimerRef.current);
      pulseTimerRef.current = window.setTimeout(() => setPulseHighlight(false), 1500);
    });
  }, []);

  const applyTheme = useCallback((themeKey?: string) => {
    const finish = resolveFinish(themeKey);
    const root = document.documentElement.style;
    root.setProperty("--accent", finish.primary);
    root.setProperty("--accent-secondary", finish.secondary);
    root.setProperty(
      "--accent-soft",
      `rgba(${finish.rgbPrimary[0]}, ${finish.rgbPrimary[1]}, ${finish.rgbPrimary[2]}, 0.16)`
    );
  }, []);

  const syncDraftsFromNote = useCallback((note: SmartNote | null) => {
    if (!note) {
      setTitleDraft("");
      setNotebookDraft("Inbox");
      setTagsDraft("");
      setContentDraft("");
      return;
    }
    setTitleDraft(note.title || "");
    setNotebookDraft(note.notebook || "Inbox");
    setTagsDraft((note.tags || []).join(", "));
    setContentDraft(note.content_md || "");
  }, []);

  const applyNotesState = useCallback(
    (payload: Partial<NotesStatePayload>, opts?: { preserveDraftIfEditing?: boolean }) => {
      if (Array.isArray(payload.notes)) {
        setNotes(payload.notes);
      }
      if ("active_note" in payload) {
        const nextActive = payload.active_note || null;
        setActiveNote(nextActive);
        if (!opts?.preserveDraftIfEditing || !editModeRef.current) {
          syncDraftsFromNote(nextActive);
        }
      }
      if (payload.bounds && typeof payload.bounds.pinned === "boolean") {
        setPinned(payload.bounds.pinned);
      }
      if (typeof payload.can_undo === "boolean") {
        setCanUndo(payload.can_undo);
      } else if (payload.active_note && typeof payload.active_note.can_undo === "boolean") {
        setCanUndo(payload.active_note.can_undo);
      }
      if (typeof payload.can_redo === "boolean") {
        setCanRedo(payload.can_redo);
      } else if (payload.active_note && typeof payload.active_note.can_redo === "boolean") {
        setCanRedo(payload.active_note.can_redo);
      }
      if (payload.highlight) {
        triggerHighlightPulse();
      }
      if (payload.change_summary) {
        showToast(payload.change_summary);
      }
    },
    [showToast, syncDraftsFromNote, triggerHighlightPulse]
  );

  useEffect(() => {
    document.body.className = "notes-window-body";
    applyTheme("JARVIS_AMBER");
    return () => {
      if (toastTimerRef.current) window.clearTimeout(toastTimerRef.current);
      if (pulseTimerRef.current) window.clearTimeout(pulseTimerRef.current);
    };
  }, [applyTheme]);

  useEffect(() => {
    const onDocDown = (e: MouseEvent) => {
      const target = e.target as Node;
      if (switcherRef.current && !switcherRef.current.contains(target)) {
        setSwitcherOpen(false);
      }
    };
    document.addEventListener("mousedown", onDocDown);
    return () => document.removeEventListener("mousedown", onDocDown);
  }, []);

  useEffect(() => {
    let cancelled = false;
    (async () => {
      try {
        const [notesRes, bootRes] = await Promise.all([
          fetch(`${BASE}/notes`, { cache: "no-store" }),
          fetch(`${BASE}/ui/bootstrap`, { cache: "no-store" }).catch(() => null),
        ]);
        if (bootRes && bootRes.ok) {
          const bootData = await bootRes.json();
          if (!cancelled && bootData?.settings?.hud_color_theme) {
            applyTheme(bootData.settings.hud_color_theme);
          }
        }
        if (notesRes.ok) {
          const data = await notesRes.json();
          if (!cancelled) {
            applyNotesState({ ...data, change_summary: "", highlight: false });
          }
        }
      } catch {
        // WS will hydrate on reconnect
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [applyTheme, applyNotesState]);

  useEffect(() => {
    let closed = false;
    let reconnectTimer: number | null = null;

    const connect = () => {
      if (closed) return;
      const ws = new WebSocket(WS_URL);
      wsRef.current = ws;

      ws.onmessage = (ev) => {
        try {
          const msg = JSON.parse(ev.data);
          if (msg.type === "init") {
            if (msg.settings?.hud_color_theme) {
              applyTheme(msg.settings.hud_color_theme);
            }
            if (msg.notes_state) {
              applyNotesState(
                { ...msg.notes_state, change_summary: "", highlight: false },
                { preserveDraftIfEditing: true }
              );
            }
          } else if (msg.type === "settings" && msg.settings?.hud_color_theme) {
            applyTheme(msg.settings.hud_color_theme);
          } else if (msg.type === "notes_updated") {
            applyNotesState(msg, { preserveDraftIfEditing: !msg.highlight });
            if (msg.highlight && editModeRef.current) {
              setEditMode(false);
            }
            if (msg.window_open === false) {
              void window.jarvisDesktop?.notesWindowClose();
            }
          }
        } catch {
          // ignore malformed WS frames
        }
      };

      ws.onclose = () => {
        if (!closed) {
          reconnectTimer = window.setTimeout(connect, 1800);
        }
      };
    };

    connect();
    return () => {
      closed = true;
      if (reconnectTimer) window.clearTimeout(reconnectTimer);
      try {
        wsRef.current?.close();
      } catch {
        // ignore
      }
    };
  }, [applyTheme, applyNotesState]);

  const handleSelectNote = async (noteId: string) => {
    setSwitcherOpen(false);
    setEditMode(false);
    try {
      const res = await fetch(`${BASE}/notes/${encodeURIComponent(noteId)}/open-window`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({}),
      });
      if (res.ok) {
        const data = await res.json();
        if (data.state) applyNotesState({ ...data.state, change_summary: "", highlight: false });
      }
    } catch {
      // ignore
    }
  };

  const handleCreateNew = async () => {
    if (busy) return;
    setSwitcherOpen(false);
    setBusy(true);
    try {
      const res = await fetch(`${BASE}/notes`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          title: "Untitled Note",
          content_md: "",
          notebook: "Inbox",
          open_window: true,
        }),
      });
      if (res.ok) {
        const data = await res.json();
        if (data.state) applyNotesState({ ...data.state, change_summary: "", highlight: false });
        setEditMode(true);
        showToast("Created new note");
      }
    } finally {
      setBusy(false);
    }
  };

  const handleSaveEdit = async () => {
    if (!activeNote || busy) return;
    setBusy(true);
    try {
      const tags = tagsDraft
        .split(",")
        .map((t) => t.trim())
        .filter(Boolean);
      const res = await fetch(`${BASE}/notes/${encodeURIComponent(activeNote.note_id)}`, {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          title: titleDraft.trim() || "Untitled Note",
          notebook: notebookDraft.trim() || "Inbox",
          tags,
          content_md: contentDraft,
        }),
      });
      if (res.ok) {
        const data = await res.json();
        if (data.state) applyNotesState({ ...data.state, change_summary: "Saved changes", highlight: false });
        setEditMode(false);
      }
    } finally {
      setBusy(false);
    }
  };

  const handleToggleCheckbox = async (lineIndex: number) => {
    if (!activeNote || busy) return;
    try {
      const res = await fetch(
        `${BASE}/notes/${encodeURIComponent(activeNote.note_id)}/toggle-checkbox`,
        {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ line_index: lineIndex }),
        }
      );
      if (res.ok) {
        const data = await res.json();
        if (data.state) applyNotesState({ ...data.state, change_summary: "", highlight: false });
      }
    } catch {
      // ignore
    }
  };

  const handleCaptureSource = async (source: "screen" | "camera") => {
    if (busy) return;
    setBusy(true);
    setEditMode(false);
    showToast(source === "screen" ? "Capturing screen facts…" : "Capturing camera view…");
    try {
      const targetId = activeNote ? activeNote.note_id : "new";
      const endpoint =
        source === "screen"
          ? `${BASE}/notes/${encodeURIComponent(targetId)}/capture-screen`
          : `${BASE}/notes/${encodeURIComponent(targetId)}/capture-camera`;
      const res = await fetch(endpoint, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ format_style: "bullets", mode: "auto" }),
      });
      const data = await res.json();
      if (!res.ok) {
        showToast(data?.detail || `Could not capture from ${source}`);
      } else if (data.state) {
        applyNotesState({ ...data.state, highlight: true });
      }
    } catch {
      showToast(`Capture from ${source} failed`);
    } finally {
      setBusy(false);
    }
  };

  const handleUndoRedo = async (dir: "undo" | "redo") => {
    if (!activeNote || busy) return;
    if (dir === "undo" && !canUndo) return;
    if (dir === "redo" && !canRedo) return;
    setBusy(true);
    setEditMode(false);
    try {
      const res = await fetch(`${BASE}/notes/${encodeURIComponent(activeNote.note_id)}/${dir}`, {
        method: "POST",
      });
      if (res.ok) {
        const data = await res.json();
        if (data.state) {
          applyNotesState({
            ...data.state,
            change_summary: data.message || (dir === "undo" ? "Undid change" : "Redid change"),
            highlight: true,
          });
        }
      }
    } finally {
      setBusy(false);
    }
  };

  const handleCopy = async () => {
    if (!activeNote) return;
    try {
      const text = `# ${activeNote.title}\n\n${activeNote.content_md || ""}`.trim();
      await navigator.clipboard.writeText(text);
      setCopied(true);
      showToast("Copied Markdown to clipboard");
      window.setTimeout(() => setCopied(false), 1600);
    } catch {
      showToast("Copy failed");
    }
  };

  const handleExport = async () => {
    if (!activeNote || busy) return;
    setBusy(true);
    try {
      const res = await fetch(`${BASE}/notes/${encodeURIComponent(activeNote.note_id)}/export`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({}),
      });
      const data = await res.json();
      if (res.ok && data.path) {
        const fname = String(data.path).split(/[/\\]/).pop() || "note.md";
        showToast(`Exported ${fname}`);
      } else {
        showToast(data?.detail || "Export failed");
      }
    } finally {
      setBusy(false);
    }
  };

  const handleExportKeep = async () => {
    if (!activeNote || busy) return;
    const text = `${activeNote.title}\n\n${activeNote.content_md || ""}`.trim();
    try {
      await navigator.clipboard.writeText(text);
    } catch {
      // backend endpoint also copies via Windows clip.exe
    }
    try {
      const res = await fetch(`${BASE}/notes/${encodeURIComponent(activeNote.note_id)}/export-keep`, {
        method: "POST",
      });
      const data = await res.json();
      if (!data?.opened) {
        if (window.jarvisDesktop?.openExternal) {
          void window.jarvisDesktop.openExternal("https://keep.google.com/");
        } else {
          window.open("https://keep.google.com/", "_blank", "noopener,noreferrer");
        }
      }
      showToast("Copied & opened Google Keep (Ctrl+V)");
    } catch {
      if (window.jarvisDesktop?.openExternal) {
        void window.jarvisDesktop.openExternal("https://keep.google.com/");
      } else {
        window.open("https://keep.google.com/", "_blank", "noopener,noreferrer");
      }
      showToast("Copied & opened Google Keep (Ctrl+V)");
    }
  };

  const handleTogglePin = async () => {
    const nextPinned = !pinned;
    setPinned(nextPinned);
    if (window.jarvisDesktop?.notesWindowSetAlwaysOnTop) {
      await window.jarvisDesktop.notesWindowSetAlwaysOnTop(nextPinned);
    }
    try {
      await fetch(`${BASE}/notes-window/bounds`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ pinned: nextPinned, broadcast: false }),
      });
    } catch {
      // ignore
    }
    showToast(nextPinned ? "Pinned on top" : "Unpinned");
  };

  const handleClose = async () => {
    try {
      await fetch(`${BASE}/notes-window/close`, { method: "POST" });
    } catch {
      // ignore
    }
    if (window.jarvisDesktop?.notesWindowClose) {
      await window.jarvisDesktop.notesWindowClose();
    } else {
      window.close();
    }
  };

  return (
    <div className={`ns-shell ${pulseHighlight ? "ns-highlight-pulse" : ""}`}>
      <div className="ns-header">
        <div className="ns-header-left">
          <span className="ns-dot" />
          <div className="ns-switcher-wrap" ref={switcherRef}>
            <button
              type="button"
              className={`ns-switcher-btn ${switcherOpen ? "active" : ""}`}
              onClick={() => setSwitcherOpen((o) => !o)}
              title={activeNote?.title || "Switch or create note"}
            >
              <span className="ns-title">
                {activeNote?.title || "Smart Notes Studio"}
              </span>
              <ChevronDown size={11} />
            </button>
            {switcherOpen && (
              <div className="ns-popover">
                <button
                  type="button"
                  className="ns-popover-item ns-popover-new"
                  onClick={() => void handleCreateNew()}
                >
                  <span style={{ display: "inline-flex", alignItems: "center", gap: 6 }}>
                    <Plus size={12} /> New Note
                  </span>
                </button>
                {notes.length > 0 && <div className="ns-popover-sep" />}
                {notes.slice(0, 18).map((n) => {
                  const isAct = activeNote?.note_id === n.note_id;
                  return (
                    <button
                      key={n.note_id}
                      type="button"
                      className={`ns-popover-item ${isAct ? "active" : ""}`}
                      onClick={() => void handleSelectNote(n.note_id)}
                    >
                      <span className="ns-popover-label">
                        {Boolean(n.pinned) && <Star size={10} style={{ marginRight: 4 }} />}
                        {n.title}
                      </span>
                      <span className="ns-popover-cat">{n.notebook}</span>
                    </button>
                  );
                })}
              </div>
            )}
          </div>
        </div>

        <div className="ns-header-right">
          <button
            type="button"
            className={`ns-icon-btn ${pinned ? "active" : ""}`}
            onClick={() => void handleTogglePin()}
            title={pinned ? "Pinned on top (click to unpin)" : "Pin window on top"}
          >
            {pinned ? <Pin size={12} /> : <PinOff size={12} />}
          </button>
          <button
            type="button"
            className="ns-icon-btn ns-close-btn"
            onClick={() => void handleClose()}
            title="Close floating Notes window"
          >
            <X size={13} />
          </button>
        </div>
      </div>

      <div className="ns-toolbar">
        <div className="ns-toolbar-group">
          <button
            type="button"
            className={`ns-pill-btn ${editMode ? "active" : ""}`}
            onClick={() => {
              if (!activeNote) {
                void handleCreateNew();
                return;
              }
              if (editMode) {
                setEditMode(false);
                syncDraftsFromNote(activeNote);
              } else {
                syncDraftsFromNote(activeNote);
                setEditMode(true);
              }
            }}
            disabled={busy}
            title={editMode ? "Preview Markdown" : "Edit Markdown"}
          >
            {editMode ? <Eye size={11} /> : <Edit3 size={11} />}
            <span>{editMode ? "Preview" : "Edit"}</span>
          </button>

          <button
            type="button"
            className="ns-pill-btn accent"
            onClick={() => void handleCaptureSource("screen")}
            disabled={busy}
            title="Capture key facts from screen into this note"
          >
            <Monitor size={11} />
            <span>+ Screen</span>
          </button>

          <button
            type="button"
            className="ns-pill-btn"
            onClick={() => void handleCaptureSource("camera")}
            disabled={busy}
            title="Capture notes from camera/whiteboard"
          >
            <Camera size={11} />
            <span>+ Cam</span>
          </button>
        </div>

        <div className="ns-toolbar-group">
          <button
            type="button"
            className="ns-icon-btn"
            onClick={() => void handleUndoRedo("undo")}
            disabled={busy || !canUndo}
            title="Undo last note edit"
          >
            <Undo2 size={12} />
          </button>
          <button
            type="button"
            className="ns-icon-btn"
            onClick={() => void handleUndoRedo("redo")}
            disabled={busy || !canRedo}
            title="Redo note edit"
          >
            <Redo2 size={12} />
          </button>
          <button
            type="button"
            className="ns-icon-btn"
            onClick={() => void handleCopy()}
            disabled={!activeNote}
            title="Copy Markdown"
          >
            {copied ? <Check size={12} /> : <Copy size={12} />}
          </button>
          <button
            type="button"
            className="ns-pill-btn"
            onClick={() => void handleExportKeep()}
            disabled={busy || !activeNote}
            title="Copy note & open Google Keep (paste with Ctrl+V)"
          >
            <StickyNote size={11} />
            <span>Keep</span>
          </button>
          <button
            type="button"
            className="ns-icon-btn"
            onClick={() => void handleExport()}
            disabled={busy || !activeNote}
            title="Export as .md file"
          >
            <Download size={12} />
          </button>
        </div>
      </div>

      {activeNote && !editMode && (
        <div className="ns-meta-strip">
          <span className="ns-meta-chip">{activeNote.notebook || "Inbox"}</span>
          {(activeNote.tags || []).slice(0, 5).map((tag) => (
            <span key={tag} className="ns-tag-chip">
              #{tag}
            </span>
          ))}
        </div>
      )}

      <div className="ns-content">
        {editMode && activeNote ? (
          <div className="ns-editor">
            <input
              className="ns-edit-input"
              value={titleDraft}
              onChange={(e) => setTitleDraft(e.target.value)}
              placeholder="Note title..."
            />
            <div className="ns-edit-meta-row">
              <input
                className="ns-edit-input sm"
                value={notebookDraft}
                onChange={(e) => setNotebookDraft(e.target.value)}
                placeholder="Notebook (e.g. Inbox)"
              />
              <input
                className="ns-edit-input sm"
                value={tagsDraft}
                onChange={(e) => setTagsDraft(e.target.value)}
                placeholder="Tags (comma-separated)"
              />
            </div>
            <textarea
              className="ns-edit-textarea"
              value={contentDraft}
              onChange={(e) => setContentDraft(e.target.value)}
              onKeyDown={(e) => {
                if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "s") {
                  e.preventDefault();
                  void handleSaveEdit();
                }
              }}
              placeholder="Write Markdown notes... Use - [ ] for interactive checklists."
            />
            <div className="ns-edit-actions">
              <button
                type="button"
                className="ns-pill-btn"
                onClick={() => {
                  syncDraftsFromNote(activeNote);
                  setEditMode(false);
                }}
              >
                Cancel
              </button>
              <button
                type="button"
                className="ns-pill-btn accent"
                disabled={busy}
                onClick={() => void handleSaveEdit()}
              >
                <Check size={11} /> Save (Ctrl+S)
              </button>
            </div>
          </div>
        ) : activeNote ? (
          <MarkdownNoteView
            markdown={activeNote.content_md}
            onToggleCheckbox={(idx) => void handleToggleCheckbox(idx)}
            disabled={busy}
          />
        ) : (
          <div className="ns-empty-state">
            <div className="ns-empty-title">No Smart Notes Yet</div>
            <div className="ns-empty-sub">
              Say &ldquo;Note down the most important facts from my screen&rdquo; or click{" "}
              <strong>+ Screen</strong> above.
            </div>
            <button
              type="button"
              className="ns-pill-btn accent"
              onClick={() => void handleCreateNew()}
            >
              <Plus size={12} /> Create First Note
            </button>
          </div>
        )}
      </div>

      {toast && <div className="ns-toast">{toast}</div>}

      <svg
        className="wa-resize-grip"
        width="12"
        height="12"
        viewBox="0 0 12 12"
        aria-hidden="true"
      >
        <path
          d="M10.5 3.5L3.5 10.5M10.5 7L7 10.5M10.5 10.5L10.5 10.5"
          stroke="currentColor"
          strokeWidth="1.25"
          strokeLinecap="round"
        />
      </svg>
    </div>
  );
};
