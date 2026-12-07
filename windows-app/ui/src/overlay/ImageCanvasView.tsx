import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import {
  ArrowUpRight,
  Camera,
  Check,
  Circle,
  Copy,
  Download,
  Eraser,
  Eye,
  Minus,
  Monitor,
  MousePointer2,
  Pencil,
  Pin,
  PinOff,
  Redo2,
  RefreshCw,
  RotateCcw,
  Square,
  Trash2,
  Type,
  Undo2,
  Wand2,
  X,
} from "lucide-react";
import { resolveFinish } from "../theme/starkTheme";
import { DrawBrush, DrawShape, ImageCanvasMeta } from "../types";

const BASE = window.jarvisDesktop?.backendBaseUrl || "http://127.0.0.1:8765";
const WS_URL = window.jarvisDesktop?.backendWsUrl || "ws://127.0.0.1:8765/ws/ui";

type StudioTool =
  | "freehand"
  | "line"
  | "arrow"
  | "rect"
  | "circle"
  | "textbox"
  | "eraser"
  | "select";

const STUDIO_TOOLS: { key: StudioTool; label: string; icon: React.ReactNode }[] = [
  { key: "freehand", label: "Freehand", icon: <Pencil size={12} /> },
  { key: "line", label: "Line", icon: <Minus size={12} /> },
  { key: "arrow", label: "Arrow", icon: <ArrowUpRight size={12} /> },
  { key: "rect", label: "Rect", icon: <Square size={12} /> },
  { key: "circle", label: "Circle", icon: <Circle size={12} /> },
  { key: "textbox", label: "Text Box", icon: <Type size={12} /> },
  { key: "eraser", label: "Eraser", icon: <Eraser size={12} /> },
  { key: "select", label: "Select / Move", icon: <MousePointer2 size={12} /> },
];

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
  { key: "pen", label: "Pen" },
  { key: "highlighter", label: "Hi-Lite" },
  { key: "neon", label: "Neon" },
  { key: "pencil", label: "Pencil" },
  { key: "airbrush", label: "Airbrush" },
  { key: "calligraphy", label: "Callig." },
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

interface PendingTextDraft {
  xNorm: number;
  yNorm: number;
  text: string;
}

function clamp(v: number, lo: number, hi: number): number {
  return Math.max(lo, Math.min(hi, v));
}

function resolveShapeBboxNorm(sh: DrawShape): [number, number, number, number] | null {
  if (Array.isArray(sh.bbox) && sh.bbox.length === 4) {
    return sh.bbox;
  }
  if (Array.isArray(sh.points) && sh.points.length > 0) {
    let minX = 1000;
    let minY = 1000;
    let maxX = 0;
    let maxY = 0;
    for (const [px, py] of sh.points) {
      if (px < minX) minX = px;
      if (py < minY) minY = py;
      if (px > maxX) maxX = px;
      if (py > maxY) maxY = py;
    }
    return [minX, minY, maxX, maxY];
  }
  if (sh.from && sh.to) {
    return [
      Math.min(sh.from[0], sh.to[0]),
      Math.min(sh.from[1], sh.to[1]),
      Math.max(sh.from[0], sh.to[0]),
      Math.max(sh.from[1], sh.to[1]),
    ];
  }
  if (sh.x != null && sh.y != null) {
    if (sh.width != null || sh.height != null) {
      const w = sh.width ?? 180;
      const h = sh.height ?? 80;
      return [sh.x, sh.y, Math.min(1000, sh.x + w), Math.min(1000, sh.y + h)];
    }
    const rx = sh.rx ?? sh.radius ?? 36;
    const ry = sh.ry ?? sh.radius ?? 36;
    return [
      Math.max(0, sh.x - rx),
      Math.max(0, sh.y - ry),
      Math.min(1000, sh.x + rx),
      Math.min(1000, sh.y + ry),
    ];
  }
  return null;
}

export const ImageCanvasView: React.FC = () => {
  const params = new URLSearchParams(window.location.search);
  const windowId = (params.get("id") || "").trim();

  const [meta, setMeta] = useState<ImageCanvasMeta | null>(null);
  const [pinned, setPinned] = useState<boolean>(true);
  const [drawMode, setDrawMode] = useState<boolean>(false);
  const [activeTool, setActiveTool] = useState<StudioTool>("freehand");
  const [drawColor, setDrawColor] = useState<string>("#F0B44C");
  const [drawBrush, setDrawBrush] = useState<DrawBrush>("marker");
  const [drawWidth, setDrawWidth] = useState<number>(8);
  const [drawOpacity, setDrawOpacity] = useState<number>(1.0);
  const [selectedShapeId, setSelectedShapeId] = useState<string | null>(null);
  const [dragOffsetNorm, setDragOffsetNorm] = useState<[number, number]>([0, 0]);
  const [pendingText, setPendingText] = useState<PendingTextDraft | null>(null);
  const [compareOriginal, setCompareOriginal] = useState<boolean>(false);
  const [zoom, setZoom] = useState<number>(1.0);
  const [pan, setPan] = useState<{ x: number; y: number }>({ x: 0, y: 0 });
  const [spacePressed, setSpacePressed] = useState<boolean>(false);
  const [quickMenuOpen, setQuickMenuOpen] = useState<boolean>(false);
  const [retakeMenuOpen, setRetakeMenuOpen] = useState<boolean>(false);
  const [busy, setBusy] = useState<boolean>(false);
  const [copied, setCopied] = useState<boolean>(false);
  const [toast, setToast] = useState<string>("");
  const [baseImgRect, setBaseImgRect] = useState<ImgRect>({ left: 0, top: 0, width: 0, height: 0 });

  const stageRef = useRef<HTMLDivElement | null>(null);
  const imgRef = useRef<HTMLImageElement | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const quickMenuRef = useRef<HTMLDivElement | null>(null);
  const retakeMenuRef = useRef<HTMLDivElement | null>(null);
  const drawingRef = useRef<boolean>(false);
  const panningRef = useRef<{ startX: number; startY: number; origPanX: number; origPanY: number } | null>(null);
  const draggingShapeRef = useRef<{ shapeId: string; startNorm: [number, number] } | null>(null);
  const shapeStartNormRef = useRef<[number, number] | null>(null);
  const shapeCurrentNormRef = useRef<[number, number] | null>(null);
  const strokePtsRef = useRef<[number, number][]>([]);
  const pendingClearCanvasRef = useRef<boolean>(false);
  const toastTimerRef = useRef<number | null>(null);
  const wsRef = useRef<WebSocket | null>(null);

  const imgRect = useMemo<ImgRect>(() => {
    const w = Math.round(baseImgRect.width * zoom);
    const h = Math.round(baseImgRect.height * zoom);
    const cx = baseImgRect.left + baseImgRect.width / 2;
    const cy = baseImgRect.top + baseImgRect.height / 2;
    return {
      left: Math.round(cx - w / 2 + pan.x),
      top: Math.round(cy - h / 2 + pan.y),
      width: w,
      height: h,
    };
  }, [baseImgRect, zoom, pan]);

  const showToast = useCallback((message: string) => {
    setToast(message);
    if (toastTimerRef.current) window.clearTimeout(toastTimerRef.current);
    toastTimerRef.current = window.setTimeout(() => setToast(""), 2400);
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

  // Clear selection if selected shape no longer exists in vector_layers
  useEffect(() => {
    if (!selectedShapeId) return;
    const layers = meta?.vector_layers || [];
    if (!layers.some((sh) => sh.id === selectedShapeId)) {
      setSelectedShapeId(null);
    }
  }, [meta?.vector_layers, selectedShapeId]);

  const recomputeBaseRect = useCallback(() => {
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
    setBaseImgRect({ left, top, width: rw, height: rh });
  }, [meta?.width, meta?.height]);

  useLayoutEffect(() => {
    recomputeBaseRect();
    const stage = stageRef.current;
    if (!stage || typeof ResizeObserver === "undefined") return;
    const obs = new ResizeObserver(() => recomputeBaseRect());
    obs.observe(stage);
    return () => obs.disconnect();
  }, [recomputeBaseRect]);

  const clearOverlayCanvas = useCallback(() => {
    const cvs = canvasRef.current;
    if (!cvs) return;
    const ctx = cvs.getContext("2d");
    if (ctx) {
      ctx.clearRect(0, 0, cvs.width, cvs.height);
    }
  }, []);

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
    setSelectedShapeId(null);
    await postAction("reset", undefined, "Reset to original");
  }, [postAction]);

  const handleDeleteSelected = useCallback(async () => {
    if (!selectedShapeId) return;
    const sid = selectedShapeId;
    setSelectedShapeId(null);
    await postAction("modify-shape", { action: "delete", shape_id: sid }, `Deleted ${sid}`);
  }, [selectedShapeId, postAction]);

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

  const resetZoomPan = () => {
    setZoom(1.0);
    setPan({ x: 0, y: 0 });
  };

  // Keyboard shortcuts
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      const targetTag = (e.target as HTMLElement | null)?.tagName?.toLowerCase();
      if (targetTag === "input" || targetTag === "textarea") {
        if (e.key === "Escape") {
          setPendingText(null);
        }
        return;
      }
      if (e.code === "Space" && !e.repeat) {
        setSpacePressed(true);
      }
      if (e.key === "Escape") {
        if (pendingText) {
          setPendingText(null);
        } else if (selectedShapeId) {
          setSelectedShapeId(null);
        } else if (drawMode) {
          setDrawMode(false);
        }
        return;
      }
      if ((e.key === "Delete" || e.key === "Backspace") && selectedShapeId) {
        e.preventDefault();
        void handleDeleteSelected();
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
    const onKeyUp = (e: KeyboardEvent) => {
      if (e.code === "Space") {
        setSpacePressed(false);
      }
    };
    window.addEventListener("keydown", onKeyDown);
    window.addEventListener("keyup", onKeyUp);
    return () => {
      window.removeEventListener("keydown", onKeyDown);
      window.removeEventListener("keyup", onKeyUp);
    };
  }, [drawMode, pendingText, selectedShapeId, handleUndo, handleRedo, handleCopy, handleSave, handleDeleteSelected]);

  const handleStageWheel = (e: React.WheelEvent<HTMLElement>) => {
    e.preventDefault();
    const factor = e.deltaY < 0 ? 1.16 : 1 / 1.16;
    setZoom((prev) => {
      const next = clamp(Number((prev * factor).toFixed(3)), 1.0, 5.0);
      if (next <= 1.01) {
        setPan({ x: 0, y: 0 });
        return 1.0;
      }
      return next;
    });
  };

  const clientToNormPoint = (clientX: number, clientY: number): [number, number] | null => {
    const cvs = canvasRef.current;
    if (!cvs) return null;
    const rect = cvs.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return null;
    const nx = clamp(((clientX - rect.left) / rect.width) * 1000, 0, 1000);
    const ny = clamp(((clientY - rect.top) / rect.height) * 1000, 0, 1000);
    return [Number(nx.toFixed(2)), Number(ny.toFixed(2))];
  };

  const renderLiveFreehand = useCallback(
    (normPts: [number, number][], isEraser: boolean) => {
      const cvs = canvasRef.current;
      if (!cvs || imgRect.width <= 0 || imgRect.height <= 0) return;
      const ctx = cvs.getContext("2d");
      if (!ctx) return;

      const dpr = cvs.width / Math.max(1, imgRect.width);
      ctx.clearRect(0, 0, cvs.width, cvs.height);
      if (normPts.length === 0) return;

      const previewScale = Math.max(0.55, Math.min(imgRect.width, imgRect.height) / 600);
      const effWidth = isEraser
        ? Math.max(18, drawWidth * 1.8)
        : drawBrush === "highlighter"
        ? Math.max(18, drawWidth * 1.9)
        : drawWidth;
      const pxWidth = Math.max(1.5, effWidth * previewScale) * dpr;

      ctx.save();
      ctx.lineCap = "round";
      ctx.lineJoin = "round";
      ctx.strokeStyle = isEraser ? "rgba(248, 113, 113, 0.72)" : drawColor;
      ctx.fillStyle = isEraser ? "rgba(248, 113, 113, 0.72)" : drawColor;
      ctx.lineWidth = pxWidth;
      if (isEraser) {
        ctx.setLineDash([6 * dpr, 5 * dpr]);
      }
      const brushAlpha = isEraser
        ? 0.65
        : drawBrush === "highlighter"
        ? 0.42
        : drawBrush === "airbrush"
        ? 0.55
        : drawBrush === "marker"
        ? 0.94
        : 1.0;
      ctx.globalAlpha = clamp(brushAlpha * drawOpacity, 0.05, 1.0);
      if (!isEraser && (drawBrush === "neon" || drawBrush === "airbrush")) {
        ctx.shadowColor = drawColor;
        ctx.shadowBlur = Math.max(8, pxWidth * (drawBrush === "airbrush" ? 2.6 : 2.1));
      }

      if (normPts.length === 1) {
        const px = (normPts[0][0] / 1000) * cvs.width;
        const py = (normPts[0][1] / 1000) * cvs.height;
        ctx.beginPath();
        ctx.arc(px, py, pxWidth / 2, 0, Math.PI * 2);
        ctx.fill();
      } else {
        ctx.beginPath();
        ctx.moveTo((normPts[0][0] / 1000) * cvs.width, (normPts[0][1] / 1000) * cvs.height);
        for (let i = 1; i < normPts.length; i++) {
          ctx.lineTo((normPts[i][0] / 1000) * cvs.width, (normPts[i][1] / 1000) * cvs.height);
        }
        ctx.stroke();
      }
      ctx.restore();
    },
    [drawBrush, drawColor, drawWidth, drawOpacity, imgRect.width, imgRect.height]
  );

  const renderLiveShapePreview = useCallback(
    (tool: StudioTool, p1: [number, number], p2: [number, number]) => {
      const cvs = canvasRef.current;
      if (!cvs || imgRect.width <= 0 || imgRect.height <= 0) return;
      const ctx = cvs.getContext("2d");
      if (!ctx) return;
      const dpr = cvs.width / Math.max(1, imgRect.width);
      ctx.clearRect(0, 0, cvs.width, cvs.height);

      const x1 = (p1[0] / 1000) * cvs.width;
      const y1 = (p1[1] / 1000) * cvs.height;
      const x2 = (p2[0] / 1000) * cvs.width;
      const y2 = (p2[1] / 1000) * cvs.height;
      const previewScale = Math.max(0.55, Math.min(imgRect.width, imgRect.height) / 600);
      const pxWidth = Math.max(1.5, drawWidth * previewScale) * dpr;

      ctx.save();
      ctx.strokeStyle = drawColor;
      ctx.fillStyle = drawColor;
      ctx.lineWidth = pxWidth;
      ctx.lineCap = "round";
      ctx.lineJoin = "round";
      ctx.globalAlpha = clamp(drawOpacity, 0.1, 1.0);

      if (tool === "line" || tool === "arrow") {
        ctx.beginPath();
        ctx.moveTo(x1, y1);
        ctx.lineTo(x2, y2);
        ctx.stroke();
        if (tool === "arrow") {
          const ang = Math.atan2(y2 - y1, x2 - x1);
          const head = Math.max(12 * dpr, pxWidth * 2.8);
          ctx.beginPath();
          ctx.moveTo(x2, y2);
          ctx.lineTo(x2 - head * Math.cos(ang - 0.45), y2 - head * Math.sin(ang - 0.45));
          ctx.lineTo(x2 - head * Math.cos(ang + 0.45), y2 - head * Math.sin(ang + 0.45));
          ctx.closePath();
          ctx.fill();
        }
      } else if (tool === "rect") {
        ctx.strokeRect(Math.min(x1, x2), Math.min(y1, y2), Math.abs(x2 - x1), Math.abs(y2 - y1));
      } else if (tool === "circle") {
        const cx = (x1 + x2) / 2;
        const cy = (y1 + y2) / 2;
        const rx = Math.max(2, Math.abs(x2 - x1) / 2);
        const ry = Math.max(2, Math.abs(y2 - y1) / 2);
        ctx.beginPath();
        ctx.ellipse(cx, cy, rx, ry, 0, 0, Math.PI * 2);
        ctx.stroke();
      }
      ctx.restore();
    },
    [drawColor, drawWidth, drawOpacity, imgRect.width, imgRect.height]
  );

  const handleStagePointerDown = (e: React.PointerEvent<HTMLElement>) => {
    if (e.button === 1 || (spacePressed && e.button === 0)) {
      e.preventDefault();
      panningRef.current = {
        startX: e.clientX,
        startY: e.clientY,
        origPanX: pan.x,
        origPanY: pan.y,
      };
      (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId);
    }
  };

  const handleStagePointerMove = (e: React.PointerEvent<HTMLElement>) => {
    if (!panningRef.current) return;
    const dx = e.clientX - panningRef.current.startX;
    const dy = e.clientY - panningRef.current.startY;
    setPan({ x: panningRef.current.origPanX + dx, y: panningRef.current.origPanY + dy });
  };

  const handleStagePointerUp = () => {
    panningRef.current = null;
  };

  const handleCanvasPointerDown = (e: React.PointerEvent<HTMLCanvasElement>) => {
    if (!drawMode || e.button !== 0 || busy || spacePressed || activeTool === "select") return;
    const pt = clientToNormPoint(e.clientX, e.clientY);
    if (!pt) return;

    if (activeTool === "textbox") {
      setPendingText({ xNorm: pt[0], yNorm: pt[1], text: "" });
      return;
    }

    e.currentTarget.setPointerCapture(e.pointerId);
    drawingRef.current = true;
    pendingClearCanvasRef.current = false;

    if (activeTool === "freehand" || activeTool === "eraser") {
      strokePtsRef.current = [pt];
      renderLiveFreehand(strokePtsRef.current, activeTool === "eraser");
    } else {
      shapeStartNormRef.current = pt;
      shapeCurrentNormRef.current = pt;
      renderLiveShapePreview(activeTool, pt, pt);
    }
  };

  const handleCanvasPointerMove = (e: React.PointerEvent<HTMLCanvasElement>) => {
    if (!drawingRef.current) return;
    const pt = clientToNormPoint(e.clientX, e.clientY);
    if (!pt) return;

    if (activeTool === "freehand" || activeTool === "eraser") {
      const pts = strokePtsRef.current;
      if (pts.length > 0) {
        const last = pts[pts.length - 1];
        if (Math.hypot(pt[0] - last[0], pt[1] - last[1]) < 3.0) return;
      }
      if (pts.length < 480) {
        pts.push(pt);
        renderLiveFreehand(pts, activeTool === "eraser");
      }
    } else if (shapeStartNormRef.current) {
      shapeCurrentNormRef.current = pt;
      renderLiveShapePreview(activeTool, shapeStartNormRef.current, pt);
    }
  };

  const finishCanvasDraw = async () => {
    if (!drawingRef.current) return;
    drawingRef.current = false;

    if (activeTool === "freehand" || activeTool === "eraser") {
      const pts = strokePtsRef.current;
      strokePtsRef.current = [];
      if (pts.length === 0 || !windowId) {
        clearOverlayCanvas();
        return;
      }
      pendingClearCanvasRef.current = true;
      const isEraser = activeTool === "eraser";
      if (isEraser && pts.length === 1) {
        const res = await postAction("modify-shape", {
          action: "erase",
          x: pts[0][0],
          y: pts[0][1],
          radius: Math.max(20, drawWidth * 2),
        });
        if (!res?.ok) {
          pendingClearCanvasRef.current = false;
          clearOverlayCanvas();
        }
        return;
      }
      const effWidth = isEraser
        ? Math.max(18, drawWidth * 1.8)
        : drawBrush === "highlighter"
        ? Math.max(18, drawWidth * 1.9)
        : drawWidth;
      const res = await postAction("stroke", {
        points: pts,
        color: drawColor,
        stroke_width: effWidth,
        brush: isEraser ? "eraser" : drawBrush,
        opacity: drawOpacity,
      });
      if (!res?.ok) {
        pendingClearCanvasRef.current = false;
        clearOverlayCanvas();
      }
      return;
    }

    const p1 = shapeStartNormRef.current;
    const p2 = shapeCurrentNormRef.current;
    shapeStartNormRef.current = null;
    shapeCurrentNormRef.current = null;
    if (!p1 || !p2 || !windowId || Math.hypot(p2[0] - p1[0], p2[1] - p1[1]) < 4) {
      clearOverlayCanvas();
      return;
    }

    let shapePayload: Record<string, unknown> | null = null;
    if (activeTool === "line" || activeTool === "arrow") {
      shapePayload = {
        type: activeTool,
        from: p1,
        to: p2,
        color: drawColor,
        brush: drawBrush,
        stroke_width: drawWidth,
        opacity: drawOpacity,
      };
    } else if (activeTool === "rect") {
      shapePayload = {
        type: "rounded_rect",
        x: Math.min(p1[0], p2[0]),
        y: Math.min(p1[1], p2[1]),
        width: Math.max(8, Math.abs(p2[0] - p1[0])),
        height: Math.max(8, Math.abs(p2[1] - p1[1])),
        color: drawColor,
        brush: drawBrush,
        stroke_width: drawWidth,
        opacity: drawOpacity,
      };
    } else if (activeTool === "circle") {
      shapePayload = {
        type: "ellipse",
        x: (p1[0] + p2[0]) / 2,
        y: (p1[1] + p2[1]) / 2,
        rx: Math.max(6, Math.abs(p2[0] - p1[0]) / 2),
        ry: Math.max(6, Math.abs(p2[1] - p1[1]) / 2),
        color: drawColor,
        brush: drawBrush,
        stroke_width: drawWidth,
        opacity: drawOpacity,
      };
    }

    if (!shapePayload) {
      clearOverlayCanvas();
      return;
    }
    pendingClearCanvasRef.current = true;
    const res = await postAction("shape", { shape: shapePayload });
    if (!res?.ok) {
      pendingClearCanvasRef.current = false;
      clearOverlayCanvas();
    }
  };

  const commitPendingText = async () => {
    if (!pendingText || !windowId) return;
    const clean = pendingText.text.trim();
    const { xNorm, yNorm } = pendingText;
    setPendingText(null);
    if (!clean) return;
    await postAction("shape", {
      shape: {
        type: "textbox",
        x: xNorm,
        y: yNorm,
        width: 280,
        text: clean,
        box_style: "glass",
        color: drawColor,
        opacity: drawOpacity,
      },
    });
  };

  // Vector Select / Move drag handlers
  const handleSelectBoxPointerDown = (
    e: React.PointerEvent<HTMLDivElement>,
    shapeId: string
  ) => {
    if (e.button !== 0 || spacePressed) return;
    e.stopPropagation();
    const pt = clientToNormPoint(e.clientX, e.clientY);
    setSelectedShapeId(shapeId);
    if (!pt) return;
    e.currentTarget.setPointerCapture(e.pointerId);
    draggingShapeRef.current = { shapeId, startNorm: pt };
    setDragOffsetNorm([0, 0]);
  };

  const handleSelectBoxPointerMove = (e: React.PointerEvent<HTMLDivElement>) => {
    if (!draggingShapeRef.current) return;
    const pt = clientToNormPoint(e.clientX, e.clientY);
    if (!pt) return;
    setDragOffsetNorm([
      pt[0] - draggingShapeRef.current.startNorm[0],
      pt[1] - draggingShapeRef.current.startNorm[1],
    ]);
  };

  const handleSelectBoxPointerUp = async () => {
    if (!draggingShapeRef.current) return;
    const { shapeId } = draggingShapeRef.current;
    const [dx, dy] = dragOffsetNorm;
    draggingShapeRef.current = null;
    setDragOffsetNorm([0, 0]);
    if (Math.hypot(dx, dy) < 2.0) return;
    await postAction(
      "modify-shape",
      { action: "move", shape_id: shapeId, dx: Number(dx.toFixed(2)), dy: Number(dy.toFixed(2)) },
      `Moved ${shapeId}`
    );
  };

  const imgSrc =
    windowId && meta
      ? `${BASE}/image-canvas/${encodeURIComponent(windowId)}/${
          compareOriginal ? "original.png" : "image.png"
        }?v=${meta.revision}`
      : "";

  const isCamera = (meta?.source || "").toLowerCase() === "camera";
  const canReset = Boolean(meta && (meta.can_undo || meta.can_redo || meta.revision > 1));
  const vectorLayers = meta?.vector_layers || [];
  const showBrushStrip = drawMode && activeTool !== "select" && activeTool !== "eraser";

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
              {vectorLayers.length > 0 ? ` · ${vectorLayers.length}L` : ""}
            </span>
          )}
          {meta?.streaming_status && (
            <span
              className={`ic-stream-pill ic-stream-${meta.streaming_status}`}
              role="status"
              aria-live="polite"
            >
              <span className="ic-stream-dot" />
              <span>
                {meta.streaming_status === "scanning"
                  ? "Scanning…"
                  : meta.streaming_status === "drawing"
                  ? "Drawing…"
                  : "Refining…"}
              </span>
            </span>
          )}
        </div>
        <div className="ic-header-right">
          {zoom > 1.01 && (
            <button
              type="button"
              className="ic-zoom-pill"
              title="Click to reset zoom & pan to 100%"
              onClick={resetZoomPan}
            >
              {Math.round(zoom * 100)}%
            </button>
          )}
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
          title="Toggle Drawing Studio toolbar"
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

        <button
          type="button"
          className={`ic-tool-btn ic-tool-icon ${compareOriginal ? "active" : ""}`}
          title="Before / After Compare (toggle Original capture)"
          disabled={!meta}
          onClick={() => setCompareOriginal((v) => !v)}
        >
          <Eye size={13} />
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

      {/* Studio Draw Toolbar */}
      {drawMode && (
        <div className="ic-draw-bar">
          {/* Row 1: Tool Picker */}
          <div className="ic-tool-picker">
            {STUDIO_TOOLS.map((t) => (
              <button
                key={t.key}
                type="button"
                className={`ic-studio-tool-btn ${activeTool === t.key ? "selected" : ""}`}
                title={t.label}
                onClick={() => {
                  setActiveTool(t.key);
                  setPendingText(null);
                  if (t.key !== "select") setSelectedShapeId(null);
                }}
              >
                {t.icon}
              </button>
            ))}
          </div>

          {showBrushStrip && (
            <>
              <span className="ic-sep" />
              <div className="ic-swatches">
                {DRAW_SWATCHES.map((sw) => (
                  <button
                    key={sw.color}
                    type="button"
                    className={`ic-swatch ${drawColor.toLowerCase() === sw.color.toLowerCase() ? "selected" : ""}`}
                    style={{ backgroundColor: sw.color }}
                    title={sw.label}
                    onClick={() => setDrawColor(sw.color)}
                  />
                ))}
                <label className="ic-color-custom" title="Custom color">
                  <input
                    type="color"
                    value={drawColor}
                    onChange={(e) => setDrawColor(e.target.value)}
                  />
                </label>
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
                    title={`Stroke size: ${sz.label}`}
                    onClick={() => setDrawWidth(sz.value)}
                  >
                    <span className="ic-size-dot" style={{ width: sz.dot, height: sz.dot }} />
                  </button>
                ))}
              </div>
              <span className="ic-sep" />
              <label className="ic-opacity-wrap" title={`Opacity: ${Math.round(drawOpacity * 100)}%`}>
                <span>{Math.round(drawOpacity * 100)}%</span>
                <input
                  type="range"
                  min={10}
                  max={100}
                  step={5}
                  value={Math.round(drawOpacity * 100)}
                  onChange={(e) => setDrawOpacity(Number(e.target.value) / 100)}
                />
              </label>
            </>
          )}

          {activeTool === "select" && (
            <span className="ic-select-hint">
              {selectedShapeId
                ? `Selected: ${selectedShapeId} (drag to move, Del to remove)`
                : vectorLayers.length > 0
                ? `Click any of ${vectorLayers.length} vector layer(s) to move or delete`
                : "No editable vector layers yet"}
            </span>
          )}
        </div>
      )}

      {/* Main Image Stage + Aligned Interactive Canvas + Direct Vector Selection Handles */}
      <main
        className={`ic-stage ${spacePressed ? "panning" : ""}`}
        ref={stageRef}
        onWheel={handleStageWheel}
        onPointerDown={handleStagePointerDown}
        onPointerMove={handleStagePointerMove}
        onPointerUp={handleStagePointerUp}
        onPointerCancel={handleStagePointerUp}
      >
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
                recomputeBaseRect();
                if (pendingClearCanvasRef.current) {
                  pendingClearCanvasRef.current = false;
                  clearOverlayCanvas();
                }
              }}
            />
            <canvas
              ref={canvasRef}
              className={`ic-draw-canvas ${
                drawMode && activeTool !== "select" && !spacePressed ? "drawing" : ""
              }`}
              style={{
                left: imgRect.left,
                top: imgRect.top,
                width: imgRect.width,
                height: imgRect.height,
              }}
              onPointerDown={handleCanvasPointerDown}
              onPointerMove={handleCanvasPointerMove}
              onPointerUp={() => void finishCanvasDraw()}
              onPointerCancel={() => void finishCanvasDraw()}
            />

            {/* Direct Vector Selection & Drag Overlay (Select/Move Mode) */}
            {drawMode && activeTool === "select" && !compareOriginal && imgRect.width > 0 && (
              <div
                className="ic-vector-select-layer"
                style={{
                  left: imgRect.left,
                  top: imgRect.top,
                  width: imgRect.width,
                  height: imgRect.height,
                }}
                onPointerDown={() => setSelectedShapeId(null)}
              >
                {vectorLayers.map((sh) => {
                  const sid = sh.id || "";
                  if (!sid) return null;
                  const bbox = resolveShapeBboxNorm(sh);
                  if (!bbox) return null;
                  const isSel = selectedShapeId === sid;
                  const offX = isSel ? dragOffsetNorm[0] : 0;
                  const offY = isSel ? dragOffsetNorm[1] : 0;
                  const bx1 = ((bbox[0] + offX) / 1000) * imgRect.width;
                  const by1 = ((bbox[1] + offY) / 1000) * imgRect.height;
                  const bw = Math.max(18, ((bbox[2] - bbox[0]) / 1000) * imgRect.width);
                  const bh = Math.max(18, ((bbox[3] - bbox[1]) / 1000) * imgRect.height);
                  return (
                    <div
                      key={sid}
                      className={`ic-vector-box ${isSel ? "selected" : ""}`}
                      style={{ left: bx1, top: by1, width: bw, height: bh }}
                      title={`${sid} (${sh.type}) — drag to move`}
                      onPointerDown={(e) => handleSelectBoxPointerDown(e, sid)}
                      onPointerMove={handleSelectBoxPointerMove}
                      onPointerUp={() => void handleSelectBoxPointerUp()}
                      onPointerCancel={() => void handleSelectBoxPointerUp()}
                    >
                      {isSel && (
                        <div className="ic-vector-handle-bar">
                          <span>{sid}</span>
                          <button
                            type="button"
                            title="Delete shape"
                            onPointerDown={(e) => e.stopPropagation()}
                            onClick={(e) => {
                              e.stopPropagation();
                              void handleDeleteSelected();
                            }}
                          >
                            <Trash2 size={10} />
                          </button>
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>
            )}

            {/* Inline Text Box Composer Popover */}
            {pendingText && imgRect.width > 0 && (
              <div
                className="ic-inline-textbox-form"
                style={{
                  left: clamp(
                    imgRect.left + (pendingText.xNorm / 1000) * imgRect.width,
                    12,
                    Math.max(12, (stageRef.current?.clientWidth || 400) - 210)
                  ),
                  top: clamp(
                    imgRect.top + (pendingText.yNorm / 1000) * imgRect.height,
                    12,
                    Math.max(12, (stageRef.current?.clientHeight || 300) - 70)
                  ),
                }}
              >
                <input
                  type="text"
                  autoFocus
                  placeholder="Type text box note..."
                  value={pendingText.text}
                  onChange={(e) =>
                    setPendingText((prev) => (prev ? { ...prev, text: e.target.value } : null))
                  }
                  onKeyDown={(e) => {
                    if (e.key === "Enter") {
                      e.preventDefault();
                      void commitPendingText();
                    } else if (e.key === "Escape") {
                      setPendingText(null);
                    }
                  }}
                />
                <button type="button" onClick={() => void commitPendingText()}>
                  Add
                </button>
              </div>
            )}

            {compareOriginal && (
              <div className="ic-compare-badge">ORIGINAL CAPTURE</div>
            )}
          </>
        ) : (
          <div className="ic-empty">Loading canvas...</div>
        )}

        {toast && <div className="ic-toast">{toast}</div>}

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
