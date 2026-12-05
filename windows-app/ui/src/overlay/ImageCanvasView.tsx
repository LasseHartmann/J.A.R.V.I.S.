import React, { useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import {
  Camera,
  Check,
  Copy,
  Download,
  Monitor,
  Pencil,
  Pin,
  PinOff,
  Redo2,
  RefreshCw,
  RotateCcw,
  Undo2,
  Wand2,
  X,
} from "lucide-react";
import { resolveFinish } from "../theme/starkTheme";
import { DrawBrush, ImageCanvasMeta } from "../types";

const BASE = window.jarvisDesktop?.backendBaseUrl || "http://127.0.0.1:8765";
const WS_URL = window.jarvisDesktop?.backendWsUrl || "ws://127.0.0.1:8765/ws/ui";

const DRAW_SWATCHES: { color: string; label: string }[] = [
  { color: "#F0B44C", label: "Amber" },
  { color: "#38BDF8", label: "Cyan" },
  { color: "#F87171", label: "Red" },
  { color: "#34D399", label: "Emerald" },
  { color: "#FDE047", label: "Yellow" },
  { color: "#F472B6", label: "Pink" },
  { color: "#FFFFFF", label: "White" },
  { color: "#0F172A", label: "Black" },
];

const BRUSH_OPTIONS: { key: DrawBrush; label: string }[] = [
  { key: "marker", label: "Marker" },
  { key: "highlighter", label: "Hi-Lite" },
  { key: "pen", label: "Pen" },
  { key: "neon", label: "Neon" },
];

const SIZE_PRESETS: { value: number; dot: number; label: string }[] = [
  { value: 4, dot: 5, label: "Fine" },
  { value: 8, dot: 8, label: "Medium" },
  { value: 16, dot: 11, label: "Bold" },
  { value: 26, dot: 14, label: "Wide" },
];

const QUICK_EDITS: { label: string; op: Record<string, unknown> }[] = [
  { label: "Auto-Enhance", op: { op: "auto_enhance" } },
  { label: "Grayscale", op: { op: "grayscale" } },
  { label: "Sepia", op: { op: "sepia", strength: 0.92 } },
  { label: "Blur", op: { op: "blur", radius: 4 } },
  { label: "Invert", op: { op: "invert" } },
  { label: "Rotate 90°", op: { op: "rotate", degrees: 90 } },
  { label: "Flip Horizontal", op: { op: "flip", direction: "horizontal" } },
];

interface ImgRect {
  left: number;
  top: number;
  width: number;
  height: number;
}

export const ImageCanvasView: React.FC = () => {
  const params = new URLSearchParams(window.location.search);
  const windowId = (params.get("id") || "").trim();

  const [meta, setMeta] = useState<ImageCanvasMeta | null>(null);
  const [pinned, setPinned] = useState<boolean>(true);
  const [drawMode, setDrawMode] = useState<boolean>(false);
  const [drawColor, setDrawColor] = useState<string>("#F0B44C");
  const [drawBrush, setDrawBrush] = useState<DrawBrush>("marker");
  const [drawWidth, setDrawWidth] = useState<number>(8);
  const [quickMenuOpen, setQuickMenuOpen] = useState<boolean>(false);
  const [retakeMenuOpen, setRetakeMenuOpen] = useState<boolean>(false);
  const [busy, setBusy] = useState<boolean>(false);
  const [copied, setCopied] = useState<boolean>(false);
  const [toast, setToast] = useState<string>("");
  const [imgRect, setImgRect] = useState<ImgRect>({ left: 0, top: 0, width: 0, height: 0 });

  const stageRef = useRef<HTMLDivElement | null>(null);
  const imgRef = useRef<HTMLImageElement | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const quickMenuRef = useRef<HTMLDivElement | null>(null);
  const retakeMenuRef = useRef<HTMLDivElement | null>(null);
  const drawingRef = useRef<boolean>(false);
  const strokePtsRef = useRef<[number, number][]>([]);
  const pendingClearCanvasRef = useRef<boolean>(false);
  const toastTimerRef = useRef<number | null>(null);
  const wsRef = useRef<WebSocket | null>(null);

  const showToast = useCallback((message: string) => {
    setToast(message);
    if (toastTimerRef.current) window.clearTimeout(toastTimerRef.current);
    toastTimerRef.current = window.setTimeout(() => setToast(""), 2600);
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

  useEffect(() => {
    document.body.className = "image-canvas-body";
    applyTheme("JARVIS_AMBER");
    return () => {
      if (toastTimerRef.current) window.clearTimeout(toastTimerRef.current);
    };
  }, [applyTheme]);

  // Close popovers when clicking outside
  useEffect(() => {
    const onDocDown = (e: MouseEvent) => {
      const target = e.target as Node;
      if (quickMenuRef.current && !quickMenuRef.current.contains(target)) {
        setQuickMenuOpen(false);
      }
      if (retakeMenuRef.current && !retakeMenuRef.current.contains(target)) {
        setRetakeMenuOpen(false);
      }
    };
    document.addEventListener("mousedown", onDocDown);
    return () => document.removeEventListener("mousedown", onDocDown);
  }, []);

  // Hydrate initial session metadata via REST
  useEffect(() => {
    if (!windowId) return;
    let cancelled = false;
    (async () => {
      try {
        const res = await fetch(`${BASE}/image-canvas`);
        const data = await res.json();
        if (!cancelled && Array.isArray(data?.canvases)) {
          const found = (data.canvases as ImageCanvasMeta[]).find((c) => c.window_id === windowId);
          if (found) {
            setMeta(found);
            setPinned(found.bounds?.pinned !== false);
          }
        }
      } catch {
        // WS will hydrate once backend responds
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [windowId]);

  // Live /ws/ui subscription for instant revision refresh & theme sync
  useEffect(() => {
    let closed = false;
    let retryTimer: number | undefined;
    const connect = () => {
      if (closed) return;
      const ws = new WebSocket(WS_URL);
      wsRef.current = ws;
      ws.onmessage = (ev) => {
        try {
          const msg = JSON.parse(ev.data);
          if (msg.settings?.hud_color_theme) {
            applyTheme(String(msg.settings.hud_color_theme));
          }
          if (msg.type === "init" && Array.isArray(msg.image_canvases)) {
            const found = (msg.image_canvases as ImageCanvasMeta[]).find(
              (c) => c.window_id === windowId
            );
            if (found) {
              setMeta(found);
              setPinned(found.bounds?.pinned !== false);
            }
          } else if (msg.type === "image_canvas_updated" && msg.canvas) {
            const c = msg.canvas as ImageCanvasMeta;
            if (c.window_id === windowId) {
              setMeta(c);
              if (c.bounds && typeof c.bounds.pinned === "boolean") {
                setPinned(c.bounds.pinned);
              }
            }
          } else if (msg.type === "image_canvas_closed") {
            if (!msg.window_id || msg.window_id === windowId) {
              void window.jarvisDesktop?.imageCanvasClose(windowId);
            }
          }
        } catch {
          // ignore malformed frames
        }
      };
      ws.onclose = () => {
        if (!closed) retryTimer = window.setTimeout(connect, 1600);
      };
    };
    connect();
    return () => {
      closed = true;
      if (retryTimer) window.clearTimeout(retryTimer);
      wsRef.current?.close();
    };
  }, [windowId, applyTheme]);

  // Compute pixel-aligned image rect inside the stage so drawing canvas aligns 1:1 with the image
  const recomputeImgRect = useCallback(() => {
    const stage = stageRef.current;
    const img = imgRef.current;
    if (!stage || !img) return;
    const sw = stage.clientWidth;
    const sh = stage.clientHeight;
    const nw = img.naturalWidth || meta?.width || 1;
    const nh = img.naturalHeight || meta?.height || 1;
    if (sw <= 0 || sh <= 0 || nw <= 0 || nh <= 0) return;

    const pad = 8;
    const availW = Math.max(10, sw - pad * 2);
    const availH = Math.max(10, sh - pad * 2);
    const scale = Math.min(availW / nw, availH / nh);
    const rw = Math.max(1, Math.round(nw * scale));
    const rh = Math.max(1, Math.round(nh * scale));
    const left = Math.round((sw - rw) / 2);
    const top = Math.round((sh - rh) / 2);
    setImgRect({ left, top, width: rw, height: rh });
  }, [meta?.width, meta?.height]);

  useLayoutEffect(() => {
    recomputeImgRect();
    const stage = stageRef.current;
    if (!stage || typeof ResizeObserver === "undefined") return;
    const obs = new ResizeObserver(() => recomputeImgRect());
    obs.observe(stage);
    return () => obs.disconnect();
  }, [recomputeImgRect]);

  const clearOverlayCanvas = useCallback(() => {
    const cvs = canvasRef.current;
    if (!cvs) return;
    const ctx = cvs.getContext("2d");
    if (ctx) {
      ctx.clearRect(0, 0, cvs.width, cvs.height);
    }
  }, []);

  // Keep canvas internal pixel buffer HiDPI-matched
  useLayoutEffect(() => {
    const cvs = canvasRef.current;
    if (!cvs || imgRect.width <= 0 || imgRect.height <= 0) return;
    const dpr = Math.min(2, window.devicePixelRatio || 1);
    const targetW = Math.max(1, Math.round(imgRect.width * dpr));
    const targetH = Math.max(1, Math.round(imgRect.height * dpr));
    if (cvs.width !== targetW || cvs.height !== targetH) {
      cvs.width = targetW;
      cvs.height = targetH;
    }
  }, [imgRect.width, imgRect.height]);

  const postAction = useCallback(
    async (endpoint: string, body?: Record<string, unknown>, successMsg?: string) => {
      if (!windowId || busy) return null;
      setBusy(true);
      try {
        const res = await fetch(`${BASE}/image-canvas/${encodeURIComponent(windowId)}/${endpoint}`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: body ? JSON.stringify(body) : undefined,
        });
        const data = await res.json();
        if (data?.canvas) {
          setMeta(data.canvas as ImageCanvasMeta);
        }
        if (successMsg) {
          showToast(successMsg);
        }
        return data;
      } catch {
        showToast("Action failed");
        return null;
      } finally {
        setBusy(false);
      }
    },
    [windowId, busy, showToast]
  );

  const handleQuickEdit = async (label: string, op: Record<string, unknown>) => {
    setQuickMenuOpen(false);
    await postAction("edit", { operations: [op] }, `Applied ${label}`);
  };

  const handleUndo = useCallback(async () => {
    if (!meta?.can_undo) return;
    await postAction("undo", undefined, "Undid last edit");
  }, [meta?.can_undo, postAction]);

  const handleRedo = useCallback(async () => {
    if (!meta?.can_redo) return;
    await postAction("redo", undefined, "Redid edit");
  }, [meta?.can_redo, postAction]);

  const handleReset = useCallback(async () => {
    await postAction("reset", undefined, "Reset to original");
  }, [postAction]);

  const handleRetake = async (source: "camera" | "screen") => {
    setRetakeMenuOpen(false);
    await postAction("retake", { source }, source === "camera" ? "Retook camera snapshot" : "Retook screen capture");
  };

  const handleSave = useCallback(async () => {
    const data = await postAction("save", {});
    if (data?.ok && data?.path) {
      const name = String(data.path).split(/[\\/]/).pop() || "image.png";
      showToast(`Saved ${name}`);
    }
  }, [postAction, showToast]);

  const handleCopy = useCallback(async () => {
    if (!windowId) return;
    let ok = false;
    if (window.jarvisDesktop?.imageCanvasCopyPng) {
      ok = await window.jarvisDesktop.imageCanvasCopyPng({ windowId });
    }
    if (ok) {
      setCopied(true);
      showToast("Copied PNG to clipboard");
      window.setTimeout(() => setCopied(false), 1600);
    } else {
      showToast("Copy to clipboard failed");
    }
  }, [windowId, showToast]);

  const handleTogglePin = async () => {
    const nextPinned = !pinned;
    setPinned(nextPinned);
    if (window.jarvisDesktop?.imageCanvasSetAlwaysOnTop) {
      await window.jarvisDesktop.imageCanvasSetAlwaysOnTop(windowId, nextPinned);
    }
    await fetch(`${BASE}/image-canvas/${encodeURIComponent(windowId)}/bounds`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ pinned: nextPinned, broadcast: false }),
    }).catch(() => {});
    showToast(nextPinned ? "Pinned on top" : "Unpinned");
  };

  const handleClose = async () => {
    if (windowId) {
      await fetch(`${BASE}/image-canvas/${encodeURIComponent(windowId)}/close`, {
        method: "POST",
      }).catch(() => {});
      await window.jarvisDesktop?.imageCanvasClose(windowId);
    }
  };

  // Keyboard shortcuts (Ctrl+Z, Ctrl+Y, Ctrl+C, Ctrl+S, Escape)
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape" && drawMode) {
        setDrawMode(false);
        return;
      }
      if ((e.ctrlKey || e.metaKey) && !e.altKey) {
        const k = e.key.toLowerCase();
        if (k === "z" && e.shiftKey) {
          e.preventDefault();
          void handleRedo();
        } else if (k === "z") {
          e.preventDefault();
          void handleUndo();
        } else if (k === "y") {
          e.preventDefault();
          void handleRedo();
        } else if (k === "c") {
          e.preventDefault();
          void handleCopy();
        } else if (k === "s") {
          e.preventDefault();
          void handleSave();
        }
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [drawMode, handleUndo, handleRedo, handleCopy, handleSave]);

  // Render live stroke preview onto the aligned HTML5 Canvas
  const renderLiveStroke = useCallback(
    (normPts: [number, number][]) => {
      const cvs = canvasRef.current;
      if (!cvs || imgRect.width <= 0 || imgRect.height <= 0) return;
      const ctx = cvs.getContext("2d");
      if (!ctx) return;

      const dpr = cvs.width / Math.max(1, imgRect.width);
      ctx.clearRect(0, 0, cvs.width, cvs.height);
      if (normPts.length === 0) return;

      const previewScale = Math.max(0.55, Math.min(imgRect.width, imgRect.height) / 600);
      const effWidth = drawBrush === "highlighter" ? Math.max(18, drawWidth * 1.9) : drawWidth;
      const pxWidth = Math.max(1.5, effWidth * previewScale) * dpr;

      ctx.save();
      ctx.lineCap = "round";
      ctx.lineJoin = "round";
      ctx.strokeStyle = drawColor;
      ctx.fillStyle = drawColor;
      ctx.lineWidth = pxWidth;
      ctx.globalAlpha = drawBrush === "highlighter" ? 0.42 : drawBrush === "marker" ? 0.95 : 1.0;
      if (drawBrush === "neon") {
        ctx.shadowColor = drawColor;
        ctx.shadowBlur = Math.max(8, pxWidth * 2.1);
      }

      if (normPts.length === 1) {
        const px = (normPts[0][0] / 1000) * cvs.width;
        const py = (normPts[0][1] / 1000) * cvs.height;
        ctx.beginPath();
        ctx.arc(px, py, pxWidth / 2, 0, Math.PI * 2);
        ctx.fill();
      } else {
        ctx.beginPath();
        const x0 = (normPts[0][0] / 1000) * cvs.width;
        const y0 = (normPts[0][1] / 1000) * cvs.height;
        ctx.moveTo(x0, y0);
        for (let i = 1; i < normPts.length; i++) {
          const xi = (normPts[i][0] / 1000) * cvs.width;
          const yi = (normPts[i][1] / 1000) * cvs.height;
          ctx.lineTo(xi, yi);
        }
        ctx.stroke();
      }
      ctx.restore();
    },
    [drawBrush, drawColor, drawWidth, imgRect.width, imgRect.height]
  );

  const clientToNormPoint = (e: React.PointerEvent<HTMLCanvasElement>): [number, number] | null => {
    const cvs = canvasRef.current;
    if (!cvs) return null;
    const rect = cvs.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return null;
    const nx = Math.max(0, Math.min(1000, ((e.clientX - rect.left) / rect.width) * 1000));
    const ny = Math.max(0, Math.min(1000, ((e.clientY - rect.top) / rect.height) * 1000));
    return [Number(nx.toFixed(2)), Number(ny.toFixed(2))];
  };

  const handleCanvasPointerDown = (e: React.PointerEvent<HTMLCanvasElement>) => {
    if (!drawMode || e.button !== 0 || busy) return;
    const pt = clientToNormPoint(e);
    if (!pt) return;
    e.currentTarget.setPointerCapture(e.pointerId);
    drawingRef.current = true;
    pendingClearCanvasRef.current = false;
    strokePtsRef.current = [pt];
    renderLiveStroke(strokePtsRef.current);
  };

  const handleCanvasPointerMove = (e: React.PointerEvent<HTMLCanvasElement>) => {
    if (!drawingRef.current) return;
    const pt = clientToNormPoint(e);
    if (!pt) return;
    const pts = strokePtsRef.current;
    if (pts.length > 0) {
      const last = pts[pts.length - 1];
      const dist = Math.hypot(pt[0] - last[0], pt[1] - last[1]);
      if (dist < 3.5) return;
    }
    if (pts.length < 480) {
      pts.push(pt);
      renderLiveStroke(pts);
    }
  };

  const finishStroke = async () => {
    if (!drawingRef.current) return;
    drawingRef.current = false;
    const pts = strokePtsRef.current;
    strokePtsRef.current = [];
    if (pts.length === 0 || !windowId) {
      clearOverlayCanvas();
      return;
    }
    pendingClearCanvasRef.current = true;
    const effWidth = drawBrush === "highlighter" ? Math.max(18, drawWidth * 1.9) : drawWidth;
    const res = await postAction("stroke", {
      points: pts,
      color: drawColor,
      stroke_width: effWidth,
      brush: drawBrush,
    });
    if (!res?.ok) {
      pendingClearCanvasRef.current = false;
      clearOverlayCanvas();
    }
  };

  const imgSrc =
    windowId && meta
      ? `${BASE}/image-canvas/${encodeURIComponent(windowId)}/image.png?v=${meta.revision}`
      : "";

  const isCamera = (meta?.source || "").toLowerCase() === "camera";
  const canReset = Boolean(meta && (meta.can_undo || meta.can_redo || meta.revision > 1));

  return (
    <div className="ic-shell">
      {/* Draggable Stark Header */}
      <header className="ic-header">
        <div className="ic-header-left">
          <span className="ic-dot" />
          <span className="ic-title" title={meta?.title || "Image Canvas"}>
            {meta?.title || "Image Canvas"}
          </span>
          {meta && (
            <span className="ic-pill" title={meta.source_detail}>
              {isCamera ? <Camera size={11} /> : <Monitor size={11} />}
              <span>{isCamera ? "Camera" : "Screen"}</span>
            </span>
          )}
          {meta && (
            <span className="ic-res">
              {meta.width}×{meta.height}
            </span>
          )}
        </div>
        <div className="ic-header-right">
          <button
            type="button"
            className={`ic-icon-btn ${pinned ? "active" : ""}`}
            title={pinned ? "Pinned on top (click to unpin)" : "Pin window on top"}
            onClick={() => void handleTogglePin()}
          >
            {pinned ? <Pin size={13} /> : <PinOff size={13} />}
          </button>
          <button
            type="button"
            className="ic-icon-btn ic-close-btn"
            title="Close Image Canvas"
            onClick={() => void handleClose()}
          >
            <X size={14} />
          </button>
        </div>
      </header>

      {/* Compact Crisp Toolbar */}
      <div className="ic-toolbar">
        <button
          type="button"
          className={`ic-tool-btn ${drawMode ? "active" : ""}`}
          title="Toggle interactive Draw Mode"
          onClick={() => setDrawMode((v) => !v)}
        >
          <Pencil size={13} />
          <span>Draw</span>
        </button>

        {/* Quick Edits Dropdown */}
        <div className="ic-menu-wrap" ref={quickMenuRef}>
          <button
            type="button"
            className={`ic-tool-btn ${quickMenuOpen ? "active" : ""}`}
            title="Quick Edits & Filters"
            disabled={busy || !meta}
            onClick={() => {
              setQuickMenuOpen((v) => !v);
              setRetakeMenuOpen(false);
            }}
          >
            <Wand2 size={13} />
            <span>Edits</span>
          </button>
          {quickMenuOpen && (
            <div className="ic-popover">
              {QUICK_EDITS.map((item) => (
                <button
                  key={item.label}
                  type="button"
                  className="ic-popover-item"
                  onClick={() => void handleQuickEdit(item.label, item.op)}
                >
                  {item.label}
                </button>
              ))}
            </div>
          )}
        </div>

        <span className="ic-sep" />

        <button
          type="button"
          className="ic-tool-btn ic-tool-icon"
          title="Undo (Ctrl+Z)"
          disabled={busy || !meta?.can_undo}
          onClick={() => void handleUndo()}
        >
          <Undo2 size={13} />
        </button>
        <button
          type="button"
          className="ic-tool-btn ic-tool-icon"
          title="Redo (Ctrl+Y)"
          disabled={busy || !meta?.can_redo}
          onClick={() => void handleRedo()}
        >
          <Redo2 size={13} />
        </button>
        <button
          type="button"
          className="ic-tool-btn ic-tool-icon"
          title="Reset to Original"
          disabled={busy || !canReset}
          onClick={() => void handleReset()}
        >
          <RotateCcw size={13} />
        </button>

        <span className="ic-sep" />

        {/* Retake Menu */}
        <div className="ic-menu-wrap" ref={retakeMenuRef}>
          <button
            type="button"
            className={`ic-tool-btn ic-tool-icon ${retakeMenuOpen ? "active" : ""}`}
            title="Retake Camera or Screen"
            disabled={busy || !meta}
            onClick={() => {
              setRetakeMenuOpen((v) => !v);
              setQuickMenuOpen(false);
            }}
          >
            <RefreshCw size={13} />
          </button>
          {retakeMenuOpen && (
            <div className="ic-popover">
              <button
                type="button"
                className="ic-popover-item"
                onClick={() => void handleRetake("camera")}
              >
                <Camera size={12} />
                <span>Retake Camera</span>
              </button>
              <button
                type="button"
                className="ic-popover-item"
                onClick={() => void handleRetake("screen")}
              >
                <Monitor size={12} />
                <span>Retake Screen</span>
              </button>
            </div>
          )}
        </div>

        <button
          type="button"
          className={`ic-tool-btn ic-tool-icon ${copied ? "copied" : ""}`}
          title="Copy PNG to Clipboard (Ctrl+C)"
          disabled={!meta}
          onClick={() => void handleCopy()}
        >
          {copied ? <Check size={13} /> : <Copy size={13} />}
        </button>

        <button
          type="button"
          className="ic-tool-btn ic-tool-icon"
          title="Save PNG to Pictures/J.A.R.V.I.S (Ctrl+S)"
          disabled={busy || !meta}
          onClick={() => void handleSave()}
        >
          <Download size={13} />
        </button>
      </div>

      {/* Draw Mode Palette Strip */}
      {drawMode && (
        <div className="ic-draw-bar">
          <div className="ic-swatches">
            {DRAW_SWATCHES.map((sw) => (
              <button
                key={sw.color}
                type="button"
                className={`ic-swatch ${drawColor === sw.color ? "selected" : ""}`}
                style={{ backgroundColor: sw.color }}
                title={sw.label}
                onClick={() => setDrawColor(sw.color)}
              />
            ))}
          </div>
          <span className="ic-sep" />
          <div className="ic-brush-group">
            {BRUSH_OPTIONS.map((b) => (
              <button
                key={b.key}
                type="button"
                className={`ic-brush-pill ${drawBrush === b.key ? "selected" : ""}`}
                onClick={() => setDrawBrush(b.key)}
              >
                {b.label}
              </button>
            ))}
          </div>
          <span className="ic-sep" />
          <div className="ic-size-group">
            {SIZE_PRESETS.map((sz) => (
              <button
                key={sz.value}
                type="button"
                className={`ic-size-btn ${drawWidth === sz.value ? "selected" : ""}`}
                title={`Brush size: ${sz.label}`}
                onClick={() => setDrawWidth(sz.value)}
              >
                <span
                  className="ic-size-dot"
                  style={{ width: sz.dot, height: sz.dot }}
                />
              </button>
            ))}
          </div>
        </div>
      )}

      {/* Main Image Stage + Aligned Interactive HTML5 Canvas */}
      <main className="ic-stage" ref={stageRef}>
        {imgSrc ? (
          <>
            <img
              ref={imgRef}
              src={imgSrc}
              alt={meta?.title || "Captured image"}
              className="ic-image"
              draggable={false}
              style={{
                left: imgRect.left,
                top: imgRect.top,
                width: imgRect.width || undefined,
                height: imgRect.height || undefined,
              }}
              onLoad={() => {
                recomputeImgRect();
                if (pendingClearCanvasRef.current) {
                  pendingClearCanvasRef.current = false;
                  clearOverlayCanvas();
                }
              }}
            />
            <canvas
              ref={canvasRef}
              className={`ic-draw-canvas ${drawMode ? "drawing" : ""}`}
              style={{
                left: imgRect.left,
                top: imgRect.top,
                width: imgRect.width,
                height: imgRect.height,
              }}
              onPointerDown={handleCanvasPointerDown}
              onPointerMove={handleCanvasPointerMove}
              onPointerUp={() => void finishStroke()}
              onPointerCancel={() => void finishStroke()}
            />
          </>
        ) : (
          <div className="ic-empty">Loading canvas...</div>
        )}

        {toast && <div className="ic-toast">{toast}</div>}

        {/* Tactile Bottom-Right Resize Grip Indicator (native Electron edges handle drag) */}
        <svg
          className="ic-resize-grip"
          width="14"
          height="14"
          viewBox="0 0 14 14"
          aria-hidden="true"
        >
          <line x1="12" y1="4" x2="4" y2="12" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round" />
          <line x1="12" y1="8" x2="8" y2="12" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round" />
          <line x1="12" y1="11.2" x2="11.2" y2="12" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round" />
        </svg>
      </main>
    </div>
  );
};
