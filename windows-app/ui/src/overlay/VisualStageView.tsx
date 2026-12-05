import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Check, Pencil, X } from "lucide-react";
import { resolveFinish, StarkFinish } from "../theme/starkTheme";
import {
  DrawShape,
  VisualAccentColor,
  VisualOverlayEntry,
  VisualPosition,
} from "../types";

interface ResolvedAccent {
  primary: string;
  rgb: string;
  soft: string;
  bright: string;
}

const SCREEN_ANNOTATION_SET = new Set(["draw", "highlight", "circle", "callout"]);
const BOX_ANNOTATION_SET = new Set(["highlight", "circle", "callout"]);
const ALL_POSITIONS: VisualPosition[] = [
  "top_right",
  "top_left",
  "top_center",
  "bottom_right",
  "bottom_left",
  "center",
];

function hexToRgbString(hex: string): string {
  const clean = (hex || "").trim().replace(/^#/, "");
  if (clean.length === 3) {
    const r = parseInt(clean[0] + clean[0], 16);
    const g = parseInt(clean[1] + clean[1], 16);
    const b = parseInt(clean[2] + clean[2], 16);
    if (!Number.isNaN(r) && !Number.isNaN(g) && !Number.isNaN(b)) {
      return `${r}, ${g}, ${b}`;
    }
  } else if (clean.length === 6 || clean.length === 8) {
    const r = parseInt(clean.slice(0, 2), 16);
    const g = parseInt(clean.slice(2, 4), 16);
    const b = parseInt(clean.slice(4, 6), 16);
    if (!Number.isNaN(r) && !Number.isNaN(g) && !Number.isNaN(b)) {
      return `${r}, ${g}, ${b}`;
    }
  }
  return "240, 180, 76";
}

function resolveAccentPalette(
  accentColor: VisualAccentColor | string | undefined,
  themeFinish: StarkFinish
): ResolvedAccent {
  const raw = (accentColor || "theme").trim();
  if (/^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/.test(raw)) {
    const rgb = hexToRgbString(raw);
    return {
      primary: raw,
      rgb,
      soft: `rgba(${rgb}, 0.16)`,
      bright: "#FFFFFF",
    };
  }
  switch (raw.toLowerCase()) {
    case "amber":
      return {
        primary: "#F0B44C",
        rgb: "240, 180, 76",
        soft: "rgba(240, 180, 76, 0.14)",
        bright: "#FFF3D6",
      };
    case "cyan":
      return {
        primary: "#38BDF8",
        rgb: "56, 189, 248",
        soft: "rgba(56, 189, 248, 0.15)",
        bright: "#E0F2FE",
      };
    case "emerald":
      return {
        primary: "#34D399",
        rgb: "52, 211, 153",
        soft: "rgba(52, 211, 153, 0.15)",
        bright: "#D1FAE5",
      };
    case "red":
      return {
        primary: "#F87171",
        rgb: "248, 113, 113",
        soft: "rgba(248, 113, 113, 0.16)",
        bright: "#FEE2E2",
      };
    case "white":
      return {
        primary: "#F4F4F5",
        rgb: "244, 244, 245",
        soft: "rgba(244, 244, 245, 0.14)",
        bright: "#FFFFFF",
      };
    default: {
      const rgb = themeFinish.rgbPrimary.join(", ");
      return {
        primary: themeFinish.primary,
        rgb,
        soft: `rgba(${rgb}, 0.15)`,
        bright: themeFinish.accent,
      };
    }
  }
}

function resolveShapePalette(
  shapeColor: string | undefined,
  entryPalette: ResolvedAccent,
  themeFinish: StarkFinish
): ResolvedAccent {
  const clean = (shapeColor || "").trim();
  if (!clean || clean.toLowerCase() === "theme") {
    return entryPalette;
  }
  return resolveAccentPalette(clean, themeFinish);
}

function presetBadgeLabel(preset: string): string {
  switch (preset) {
    case "custom":
      return "CUSTOM HUD";
    case "draw":
      return "SCREEN DRAW";
    case "timeline":
      return "TIMELINE";
    case "bullet_points":
      return "BRIEFING";
    case "steps":
      return "SEQUENCE";
    case "stats":
      return "METRICS";
    case "highlight":
      return "TARGET LOCK";
    case "circle":
      return "FOCUS RING";
    case "callout":
      return "CALLOUT";
    default:
      return "HUD";
  }
}

function clamp(val: number, lo: number, hi: number): number {
  return Math.max(lo, Math.min(hi, val));
}

export function wrapCustomHtml(rawHtml: string, accentHex: string): string {
  const safeAccent = /^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/.test(
    (accentHex || "").trim()
  )
    ? accentHex.trim()
    : "#F0B44C";
  const accentRgb = hexToRgbString(safeAccent);

  // If the AI produced a full HTML document, lift any inline <style> blocks and extract <body>
  let extraHeadStyles = "";
  let bodyContent = rawHtml || "";
  if (/<html[\s>]/i.test(bodyContent) || /<body[\s>]/i.test(bodyContent)) {
    const headMatch = bodyContent.match(/<head[^>]*>([\s\S]*?)<\/head>/i);
    if (headMatch) {
      const styleBlocks = headMatch[1].match(/<style[^>]*>[\s\S]*?<\/style>/gi);
      if (styleBlocks) {
        extraHeadStyles = styleBlocks.join("\n");
      }
    }
    const bodyMatch = bodyContent.match(/<body[^>]*>([\s\S]*?)<\/body>/i);
    if (bodyMatch) {
      bodyContent = bodyMatch[1];
    }
  }

  return `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:;" />
<style>
  :root {
    --accent: ${safeAccent};
    --accent-rgb: ${accentRgb};
    --accent-soft: rgba(${accentRgb}, 0.16);
    --text: #f4f6f9;
    --muted: #98a2b3;
    --border: rgba(255, 255, 255, 0.11);
    --surface: rgba(255, 255, 255, 0.04);
  }
  *, *::before, *::after {
    box-sizing: border-box;
  }
  html, body {
    margin: 0;
    padding: 2px 4px 6px 2px;
    width: 100%;
    min-height: 100%;
    background: transparent;
    color: var(--text);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI Variable", "Segoe UI", Roboto, sans-serif;
    font-size: 13px;
    line-height: 1.45;
    -webkit-font-smoothing: antialiased;
    overflow-x: hidden;
    overflow-y: auto;
  }
  ::-webkit-scrollbar { width: 6px; height: 6px; }
  ::-webkit-scrollbar-track { background: transparent; }
  ::-webkit-scrollbar-thumb { background: rgba(255, 255, 255, 0.16); border-radius: 99px; }
  ::-webkit-scrollbar-thumb:hover { background: rgba(${accentRgb}, 0.45); }
  h1, h2, h3, h4 { margin: 0 0 8px; color: #ffffff; font-weight: 600; }
  p { margin: 0 0 8px; color: var(--text); }
  small, .muted { color: var(--muted); }
  svg, canvas, img { max-width: 100%; height: auto; display: block; }
  table {
    width: 100%;
    border-collapse: collapse;
    font-size: 12.2px;
    border-radius: 10px;
    overflow: hidden;
  }
  th, td {
    padding: 7px 9px;
    text-align: left;
    border-bottom: 1px solid var(--border);
  }
  th {
    color: var(--accent);
    font-size: 10.8px;
    text-transform: uppercase;
    letter-spacing: 0.08em;
    background: rgba(${accentRgb}, 0.08);
  }
  tr:last-child td { border-bottom: none; }
  code, pre {
    font-family: ui-monospace, "Cascadia Mono", "Consolas", monospace;
    font-size: 11.8px;
    background: rgba(255, 255, 255, 0.06);
    border: 1px solid var(--border);
    border-radius: 7px;
  }
  code { padding: 1px 5px; }
  pre { padding: 10px 12px; overflow-x: auto; margin: 6px 0; }
  button, select, input[type="text"], input[type="number"] {
    font: inherit;
    color: var(--text);
    background: rgba(255, 255, 255, 0.07);
    border: 1px solid var(--border);
    border-radius: 8px;
    padding: 5px 10px;
    outline: none;
  }
  button {
    cursor: pointer;
    transition: background 0.14s, border-color 0.14s;
  }
  button:hover {
    background: var(--accent-soft);
    border-color: var(--accent);
  }
  input[type="range"] {
    accent-color: var(--accent);
    cursor: pointer;
  }
  hr {
    border: none;
    border-top: 1px solid var(--border);
    margin: 10px 0;
  }
</style>
${extraHeadStyles}
</head>
<body>
${bodyContent}
</body>
</html>`;
}

function buildSmoothFreehandPath(
  points: [number, number][],
  smooth: boolean,
  closed: boolean
): string {
  if (!points || points.length < 2) return "";
  const pts = points.map(([x, y]) => [clamp(x, 0, 1000), clamp(y, 0, 1000)] as [number, number]);
  if (!smooth || pts.length === 2) {
    const segs = pts.map(([x, y], i) => `${i === 0 ? "M" : "L"} ${x} ${y}`);
    return closed ? `${segs.join(" ")} Z` : segs.join(" ");
  }

  // Smooth quadratic Bezier midpoint spline (Catmull-like silky stroke)
  const parts: string[] = [`M ${pts[0][0]} ${pts[0][1]}`];
  for (let i = 1; i < pts.length - 1; i++) {
    const [cx, cy] = pts[i];
    const [nx, ny] = pts[i + 1];
    const mx = ((cx + nx) / 2).toFixed(2);
    const my = ((cy + ny) / 2).toFixed(2);
    parts.push(`Q ${cx} ${cy} ${mx} ${my}`);
  }
  const last = pts[pts.length - 1];
  const prev = pts[pts.length - 2];
  parts.push(`Q ${prev[0]} ${prev[1]} ${last[0]} ${last[1]}`);
  if (closed) {
    parts.push("Z");
  }
  return parts.join(" ");
}

function computeArrowGeometry(
  from: [number, number],
  to: [number, number],
  curve: number,
  strokeWidth: number,
  vw: number,
  vh: number
): {
  pathD: string;
  headPoints: string;
  midPoint: [number, number];
} {
  const x1 = clamp(from[0], 0, 1000);
  const y1 = clamp(from[1], 0, 1000);
  const x2 = clamp(to[0], 0, 1000);
  const y2 = clamp(to[1], 0, 1000);

  const dx = x2 - x1;
  const dy = y2 - y1;
  const mx = (x1 + x2) / 2;
  const my = (y1 + y2) / 2;
  const bend = clamp(curve || 0, -1, 1);
  const ctrlX = clamp(mx - dy * bend * 0.45, -80, 1080);
  const ctrlY = clamp(my + dx * bend * 0.45, -80, 1080);

  // Compute arrowhead in native pixel space so it never stretches on ultrawide displays
  const safeVw = Math.max(320, vw);
  const safeVh = Math.max(240, vh);
  const endPxX = (x2 / 1000) * safeVw;
  const endPxY = (y2 / 1000) * safeVh;
  const ctrlPxX = (ctrlX / 1000) * safeVw;
  const ctrlPxY = (ctrlY / 1000) * safeVh;
  const startPxX = (x1 / 1000) * safeVw;
  const startPxY = (y1 / 1000) * safeVh;

  const tanX = Math.abs(bend) > 0.001 ? endPxX - ctrlPxX : endPxX - startPxX;
  const tanY = Math.abs(bend) > 0.001 ? endPxY - ctrlPxY : endPxY - startPxY;
  const ang = Math.atan2(tanY, tanX);

  const headLenPx = clamp(13 + strokeWidth * 1.5, 13, 28);
  const spread = 0.43;

  const w1PxX = endPxX - headLenPx * Math.cos(ang - spread);
  const w1PxY = endPxY - headLenPx * Math.sin(ang - spread);
  const w2PxX = endPxX - headLenPx * Math.cos(ang + spread);
  const w2PxY = endPxY - headLenPx * Math.sin(ang + spread);
  const shaftEndPxX = endPxX - headLenPx * 0.65 * Math.cos(ang);
  const shaftEndPxY = endPxY - headLenPx * 0.65 * Math.sin(ang);

  const toNormX = (px: number) => (px / safeVw) * 1000;
  const toNormY = (py: number) => (py / safeVh) * 1000;

  const sxEnd = toNormX(shaftEndPxX);
  const syEnd = toNormY(shaftEndPxY);
  const pathD =
    Math.abs(bend) > 0.001
      ? `M ${x1} ${y1} Q ${ctrlX.toFixed(2)} ${ctrlY.toFixed(2)} ${sxEnd.toFixed(2)} ${syEnd.toFixed(2)}`
      : `M ${x1} ${y1} L ${sxEnd.toFixed(2)} ${syEnd.toFixed(2)}`;

  const headPoints = `${x2.toFixed(2)},${y2.toFixed(2)} ${toNormX(w1PxX).toFixed(2)},${toNormY(
    w1PxY
  ).toFixed(2)} ${toNormX(w2PxX).toFixed(2)},${toNormY(w2PxY).toFixed(2)}`;

  // Bezier midpoint at t = 0.5
  const midX = 0.25 * x1 + 0.5 * ctrlX + 0.25 * x2;
  const midY = 0.25 * y1 + 0.5 * ctrlY + 0.25 * y2;

  return {
    pathD,
    headPoints,
    midPoint: [clamp(midX, 20, 980), clamp(midY, 20, 980)],
  };
}

function resolveCircleRadiiNorm(
  shape: DrawShape,
  vw: number,
  vh: number
): { rx: number; ry: number } {
  const hasExplicitEllipse =
    typeof shape.rx === "number" &&
    typeof shape.ry === "number" &&
    (Boolean(shape.box_2d) || Math.abs(shape.rx - shape.ry) > 0.5);

  if (hasExplicitEllipse) {
    return {
      rx: clamp(shape.rx ?? 45, 4, 500),
      ry: clamp(shape.ry ?? 45, 4, 500),
    };
  }

  // Keep true circles visually round regardless of monitor aspect ratio (16:9, 21:9, 32:9)
  const radNorm = clamp(shape.radius ?? shape.rx ?? shape.ry ?? 45, 4, 500);
  const safeVw = Math.max(320, vw);
  const safeVh = Math.max(240, vh);
  const rPx = (radNorm / 1000) * Math.min(safeVw, safeVh);
  return {
    rx: clamp((rPx / safeVw) * 1000, 4, 500),
    ry: clamp((rPx / safeVh) * 1000, 4, 500),
  };
}

function extractFirstSvgPathAnchor(d: string): [number, number] {
  const m = d.match(/[Mm]\s*(-?\d+(?:\.\d+)?)[,\s]+(-?\d+(?:\.\d+)?)/);
  if (m) {
    const x = parseFloat(m[1]);
    const y = parseFloat(m[2]);
    if (!Number.isNaN(x) && !Number.isNaN(y)) {
      return [clamp(x, 30, 970), clamp(y, 24, 976)];
    }
  }
  return [500, 120];
}

function computePixelBox(
  entry: VisualOverlayEntry,
  vw: number,
  vh: number
): { left: number; top: number; width: number; height: number; cx: number; cy: number } {
  if (entry.box_2d && entry.box_2d.length === 4) {
    const [ymin, xmin, ymax, xmax] = entry.box_2d;
    const left = (clamp(xmin, 0, 1000) / 1000) * vw;
    const top = (clamp(ymin, 0, 1000) / 1000) * vh;
    const right = (clamp(xmax, 0, 1000) / 1000) * vw;
    const bottom = (clamp(ymax, 0, 1000) / 1000) * vh;
    const width = Math.max(24, right - left);
    const height = Math.max(20, bottom - top);
    return {
      left,
      top,
      width,
      height,
      cx: left + width / 2,
      cy: top + height / 2,
    };
  }
  const cx = (clamp(entry.x ?? 500, 0, 1000) / 1000) * vw;
  const cy = (clamp(entry.y ?? 500, 0, 1000) / 1000) * vh;
  const width = Math.max(28, (clamp(entry.width ?? 160, 16, 1000) / 1000) * vw);
  const height = Math.max(24, (clamp(entry.height ?? 90, 16, 1000) / 1000) * vh);
  return {
    left: cx - width / 2,
    top: cy - height / 2,
    width,
    height,
    cx,
    cy,
  };
}

interface DrawHtmlOverlayItem {
  key: string;
  kind: "text" | "label";
  xNorm: number;
  yNorm: number;
  text: string;
  size: number;
  badge: boolean;
  palette: ResolvedAccent;
}

export const VisualStageView: React.FC = () => {
  const [items, setItems] = useState<VisualOverlayEntry[]>([]);
  const [themeKey, setThemeKey] = useState<string>("JARVIS_AMBER");
  const [hoveredInteractive, setHoveredInteractive] = useState<boolean>(false);
  const [viewport, setViewport] = useState<{ w: number; h: number }>({
    w: window.innerWidth || 1920,
    h: window.innerHeight || 1080,
  });

  const wsRef = useRef<WebSocket | null>(null);
  const themeFinish = useMemo(() => resolveFinish(themeKey), [themeKey]);

  useEffect(() => {
    document.body.className = "overlay-body";
    document.documentElement.style.setProperty("--accent", themeFinish.primary);
    document.documentElement.style.setProperty("--accent-secondary", themeFinish.secondary);
    document.documentElement.style.setProperty(
      "--accent-soft",
      `rgba(${themeFinish.rgbPrimary.join(", ")}, 0.15)`
    );
  }, [themeFinish]);

  useEffect(() => {
    const onResize = () => {
      setViewport({
        w: window.innerWidth || 1920,
        h: window.innerHeight || 1080,
      });
    };
    const onReleaseHover = () => setHoveredInteractive(false);
    window.addEventListener("resize", onResize);
    window.addEventListener("blur", onReleaseHover);
    document.addEventListener("mouseleave", onReleaseHover);
    return () => {
      window.removeEventListener("resize", onResize);
      window.removeEventListener("blur", onReleaseHover);
      document.removeEventListener("mouseleave", onReleaseHover);
    };
  }, []);

  useEffect(() => {
    const wsUrl = window.jarvisDesktop?.backendWsUrl || "ws://127.0.0.1:8765/ws/ui";
    let closed = false;
    let reconnectTimer: number | undefined;

    const connect = () => {
      if (closed) return;
      const ws = new WebSocket(wsUrl);
      wsRef.current = ws;

      ws.onmessage = (ev) => {
        try {
          const msg = JSON.parse(ev.data);
          if (msg.type === "init" || msg.type === "settings" || msg.type === "bootstrap_imported") {
            const s = msg.settings;
            if (s && s.hud_color_theme) {
              setThemeKey(String(s.hud_color_theme));
            }
          }
          if (msg.type === "init") {
            const initVisuals = Array.isArray(msg.visual_overlays)
              ? (msg.visual_overlays as VisualOverlayEntry[])
              : [];
            setItems(initVisuals);
          } else if (msg.type === "visual_overlay") {
            const nextVisuals = Array.isArray(msg.items)
              ? (msg.items as VisualOverlayEntry[])
              : [];
            setItems(nextVisuals);
          }
        } catch {
          // ignore malformed frames
        }
      };

      ws.onclose = () => {
        if (!closed) {
          reconnectTimer = window.setTimeout(connect, 1500);
        }
      };
    };

    connect();
    return () => {
      closed = true;
      if (reconnectTimer) window.clearTimeout(reconnectTimer);
      wsRef.current?.close();
    };
  }, []);

  // Reset hover lock whenever all visuals clear so mouse events never remain captured
  useEffect(() => {
    if (items.length === 0 && hoveredInteractive) {
      setHoveredInteractive(false);
    }
  }, [items.length, hoveredInteractive]);

  // Select target display index (prefer latest screen annotation/drawing's monitor_index, else latest item)
  const targetMonitorIndex = useMemo(() => {
    if (items.length === 0) return 0;
    for (let i = items.length - 1; i >= 0; i--) {
      if (SCREEN_ANNOTATION_SET.has(items[i].preset) && items[i].monitor_index >= 1) {
        return items[i].monitor_index;
      }
    }
    for (let i = items.length - 1; i >= 0; i--) {
      if (items[i].monitor_index >= 1) {
        return items[i].monitor_index;
      }
    }
    return 0;
  }, [items]);

  // Sync Electron full-screen window visibility, display bounds, and click-through state
  useEffect(() => {
    void window.jarvisDesktop?.setVisualOverlayState({
      visible: items.length > 0,
      monitorIndex: targetMonitorIndex,
      interactive: items.length > 0 && hoveredInteractive,
    });
  }, [items.length, targetMonitorIndex, hoveredInteractive]);

  const dismissOverlay = useCallback((overlayId: string) => {
    setHoveredInteractive(false);
    const ws = wsRef.current;
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify({ type: "dismiss_visual", overlay_id: overlayId }));
    } else {
      const base = window.jarvisDesktop?.backendBaseUrl || "http://127.0.0.1:8765";
      void fetch(`${base}/ui/visuals/dismiss`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ overlay_id: overlayId }),
      }).catch(() => {});
    }
    setItems((prev) => prev.filter((item) => item.id !== overlayId));
  }, []);

  const drawEntries = useMemo(
    () => items.filter((it) => it.preset === "draw"),
    [items]
  );

  const dismissAllDrawings = useCallback(() => {
    setHoveredInteractive(false);
    const ids = drawEntries.map((d) => d.id);
    for (const id of ids) {
      dismissOverlay(id);
    }
  }, [drawEntries, dismissOverlay]);

  const annotations = useMemo(
    () => items.filter((it) => BOX_ANNOTATION_SET.has(it.preset)),
    [items]
  );

  const cardsByPosition = useMemo(() => {
    const grouped: Record<VisualPosition, VisualOverlayEntry[]> = {
      top_right: [],
      top_left: [],
      top_center: [],
      bottom_right: [],
      bottom_left: [],
      center: [],
    };
    for (const it of items) {
      if (!SCREEN_ANNOTATION_SET.has(it.preset)) {
        const pos: VisualPosition = ALL_POSITIONS.includes(it.position)
          ? it.position
          : "top_right";
        grouped[pos].push(it);
      }
    }
    return grouped;
  }, [items]);

  const vw = viewport.w;
  const vh = viewport.h;

  // Collect crisp native-DPI HTML text & label chips for active draw overlays
  const drawHtmlItems = useMemo<DrawHtmlOverlayItem[]>(() => {
    const out: DrawHtmlOverlayItem[] = [];
    for (const entry of drawEntries) {
      const entryPal = resolveAccentPalette(entry.accent_color, themeFinish);
      const shapes = Array.isArray(entry.shapes) ? entry.shapes : [];
      shapes.forEach((shape, idx) => {
        const pal = resolveShapePalette(shape.color, entryPal, themeFinish);
        const key = `${entry.id}-txt-${idx}`;

        if (shape.type === "text" && shape.text && shape.x != null && shape.y != null) {
          out.push({
            key,
            kind: "text",
            xNorm: clamp(shape.x, 20, 980),
            yNorm: clamp(shape.y, 20, 980),
            text: shape.text,
            size: clamp(shape.size ?? 18, 10, 64),
            badge: shape.badge !== false,
            palette: pal,
          });
          return;
        }

        if (!shape.label) return;

        if (shape.type === "freehand" && shape.points && shape.points.length >= 2) {
          let sumX = 0;
          let minY = 1000;
          for (const [px, py] of shape.points) {
            sumX += px;
            if (py < minY) minY = py;
          }
          const cx = sumX / shape.points.length;
          out.push({
            key,
            kind: "label",
            xNorm: clamp(cx, 35, 965),
            yNorm: clamp(minY > 44 ? minY - 14 : minY + 24, 24, 976),
            text: shape.label,
            size: 12.5,
            badge: true,
            palette: pal,
          });
        } else if (shape.type === "line" && shape.from && shape.to) {
          out.push({
            key,
            kind: "label",
            xNorm: clamp((shape.from[0] + shape.to[0]) / 2, 35, 965),
            yNorm: clamp((shape.from[1] + shape.to[1]) / 2 - 14, 24, 976),
            text: shape.label,
            size: 12.5,
            badge: true,
            palette: pal,
          });
        } else if (shape.type === "arrow" && shape.from && shape.to) {
          const geom = computeArrowGeometry(
            shape.from,
            shape.to,
            shape.curve ?? 0,
            shape.stroke_width ?? 3,
            vw,
            vh
          );
          out.push({
            key,
            kind: "label",
            xNorm: clamp(geom.midPoint[0], 35, 965),
            yNorm: clamp(geom.midPoint[1] - 14, 24, 976),
            text: shape.label,
            size: 12.5,
            badge: true,
            palette: pal,
          });
        } else if (
          shape.type === "rect" &&
          shape.x != null &&
          shape.y != null &&
          shape.width != null
        ) {
          const cx = shape.x + shape.width / 2;
          const topY = shape.y > 46 ? shape.y - 14 : shape.y + (shape.height ?? 40) + 18;
          out.push({
            key,
            kind: "label",
            xNorm: clamp(cx, 35, 965),
            yNorm: clamp(topY, 24, 976),
            text: shape.label,
            size: 12.5,
            badge: true,
            palette: pal,
          });
        } else if (shape.type === "circle" && shape.x != null && shape.y != null) {
          const { ry } = resolveCircleRadiiNorm(shape, vw, vh);
          const topY = shape.y - ry > 46 ? shape.y - ry - 14 : shape.y + ry + 18;
          out.push({
            key,
            kind: "label",
            xNorm: clamp(shape.x, 35, 965),
            yNorm: clamp(topY, 24, 976),
            text: shape.label,
            size: 12.5,
            badge: true,
            palette: pal,
          });
        } else if (shape.type === "svg_path" && shape.d) {
          const [ax, ay] = extractFirstSvgPathAnchor(shape.d);
          out.push({
            key,
            kind: "label",
            xNorm: clamp(ax, 35, 965),
            yNorm: clamp(ay - 14, 24, 976),
            text: shape.label,
            size: 12.5,
            badge: true,
            palette: pal,
          });
        }
      });
    }
    return out;
  }, [drawEntries, themeFinish, vw, vh]);

  if (items.length === 0) {
    return <div className="visual-stage-root" />;
  }

  const latestDrawTitle =
    drawEntries.length > 0 ? drawEntries[drawEntries.length - 1].title || "Drawing" : "Drawing";
  const latestDrawPalette =
    drawEntries.length > 0
      ? resolveAccentPalette(drawEntries[drawEntries.length - 1].accent_color, themeFinish)
      : resolveAccentPalette("theme", themeFinish);

  return (
    <div className="visual-stage-root">
      {/* Full-viewport 100% click-through animated SVG vector drawing canvas (preset="draw") */}
      {drawEntries.length > 0 && (
        <svg
          className="visual-svg-layer visual-draw-svg-layer"
          viewBox="0 0 1000 1000"
          preserveAspectRatio="none"
          aria-hidden="true"
        >
          <defs>
            <filter id="jarvis-draw-glow" x="-25%" y="-25%" width="150%" height="150%">
              <feGaussianBlur stdDeviation="3.2" result="blur" />
              <feMerge>
                <feMergeNode in="blur" />
                <feMergeNode in="SourceGraphic" />
              </feMerge>
            </filter>
          </defs>

          {drawEntries.map((entry) => {
            const entryPal = resolveAccentPalette(entry.accent_color, themeFinish);
            const shapes = Array.isArray(entry.shapes) ? entry.shapes : [];

            return (
              <g key={entry.id} className="visual-svg-group">
                {shapes.map((shape, idx) => {
                  const pal = resolveShapePalette(shape.color, entryPal, themeFinish);
                  const sw = clamp(shape.stroke_width ?? (shape.type === "freehand" ? 4 : 3), 1, 18);
                  const dashed = Boolean(shape.dashed);
                  const fillColor = shape.fill ? `rgba(${pal.rgb}, 0.14)` : "none";
                  const animClass = dashed ? "visual-draw-fade" : "visual-draw-stroke";
                  const dashAttr = dashed ? "10 7" : undefined;
                  const delayStyle = {
                    animationDelay: `${Math.min(idx * 55, 650)}ms`,
                  } as React.CSSProperties;
                  const key = `${entry.id}-sh-${idx}`;

                  if (shape.type === "freehand" && shape.points && shape.points.length >= 2) {
                    const pathD = buildSmoothFreehandPath(
                      shape.points,
                      shape.smooth !== false,
                      Boolean(shape.closed)
                    );
                    return (
                      <path
                        key={key}
                        d={pathD}
                        fill={fillColor}
                        stroke={pal.primary}
                        strokeWidth={sw}
                        strokeLinecap="round"
                        strokeLinejoin="round"
                        strokeDasharray={dashAttr}
                        pathLength={dashed ? undefined : 1}
                        vectorEffect="non-scaling-stroke"
                        filter="url(#jarvis-draw-glow)"
                        className={animClass}
                        style={delayStyle}
                      />
                    );
                  }

                  if (shape.type === "line" && shape.from && shape.to) {
                    return (
                      <line
                        key={key}
                        x1={clamp(shape.from[0], 0, 1000)}
                        y1={clamp(shape.from[1], 0, 1000)}
                        x2={clamp(shape.to[0], 0, 1000)}
                        y2={clamp(shape.to[1], 0, 1000)}
                        stroke={pal.primary}
                        strokeWidth={sw}
                        strokeLinecap="round"
                        strokeDasharray={dashAttr}
                        pathLength={dashed ? undefined : 1}
                        vectorEffect="non-scaling-stroke"
                        filter="url(#jarvis-draw-glow)"
                        className={animClass}
                        style={delayStyle}
                      />
                    );
                  }

                  if (shape.type === "arrow" && shape.from && shape.to) {
                    const geom = computeArrowGeometry(
                      shape.from,
                      shape.to,
                      shape.curve ?? 0,
                      sw,
                      vw,
                      vh
                    );
                    return (
                      <g key={key}>
                        <path
                          d={geom.pathD}
                          fill="none"
                          stroke={pal.primary}
                          strokeWidth={sw}
                          strokeLinecap="round"
                          strokeDasharray={dashAttr}
                          pathLength={dashed ? undefined : 1}
                          vectorEffect="non-scaling-stroke"
                          filter="url(#jarvis-draw-glow)"
                          className={animClass}
                          style={delayStyle}
                        />
                        <polygon
                          points={geom.headPoints}
                          fill={pal.bright === "#FFFFFF" ? pal.primary : pal.bright}
                          stroke={pal.primary}
                          strokeWidth={1}
                          vectorEffect="non-scaling-stroke"
                          filter="url(#jarvis-draw-glow)"
                          className="visual-draw-arrowhead"
                          style={delayStyle}
                        />
                      </g>
                    );
                  }

                  if (
                    shape.type === "rect" &&
                    shape.x != null &&
                    shape.y != null &&
                    shape.width != null &&
                    shape.height != null
                  ) {
                    const crPx = clamp(shape.corner_radius ?? 12, 0, 100);
                    const rxNorm = (crPx / Math.max(320, vw)) * 1000;
                    const ryNorm = (crPx / Math.max(240, vh)) * 1000;
                    return (
                      <rect
                        key={key}
                        x={clamp(shape.x, 0, 1000)}
                        y={clamp(shape.y, 0, 1000)}
                        width={clamp(shape.width, 4, 1000)}
                        height={clamp(shape.height, 4, 1000)}
                        rx={rxNorm}
                        ry={ryNorm}
                        fill={fillColor}
                        stroke={pal.primary}
                        strokeWidth={sw}
                        strokeDasharray={dashAttr}
                        pathLength={dashed ? undefined : 1}
                        vectorEffect="non-scaling-stroke"
                        filter="url(#jarvis-draw-glow)"
                        className={animClass}
                        style={delayStyle}
                      />
                    );
                  }

                  if (shape.type === "circle" && shape.x != null && shape.y != null) {
                    const { rx, ry } = resolveCircleRadiiNorm(shape, vw, vh);
                    return (
                      <ellipse
                        key={key}
                        cx={clamp(shape.x, 0, 1000)}
                        cy={clamp(shape.y, 0, 1000)}
                        rx={rx}
                        ry={ry}
                        fill={fillColor}
                        stroke={pal.primary}
                        strokeWidth={sw}
                        strokeDasharray={dashAttr}
                        pathLength={dashed ? undefined : 1}
                        vectorEffect="non-scaling-stroke"
                        filter="url(#jarvis-draw-glow)"
                        className={animClass}
                        style={delayStyle}
                      />
                    );
                  }

                  if (shape.type === "svg_path" && shape.d) {
                    return (
                      <path
                        key={key}
                        d={shape.d}
                        fill={fillColor}
                        stroke={pal.primary}
                        strokeWidth={sw}
                        strokeLinecap="round"
                        strokeLinejoin="round"
                        strokeDasharray={dashAttr}
                        pathLength={dashed ? undefined : 1}
                        vectorEffect="non-scaling-stroke"
                        filter="url(#jarvis-draw-glow)"
                        className={animClass}
                        style={delayStyle}
                      />
                    );
                  }

                  return null;
                })}
              </g>
            );
          })}
        </svg>
      )}

      {/* Native-DPI crisp HTML floating text & shape label chips for screen drawings */}
      {drawHtmlItems.map((item) => {
        const leftPx = (item.xNorm / 1000) * vw;
        const topPx = (item.yNorm / 1000) * vh;
        const styleVars = {
          left: `${leftPx}px`,
          top: `${topPx}px`,
          fontSize: `${item.size}px`,
          "--v-accent": item.palette.primary,
          "--v-accent-rgb": item.palette.rgb,
          "--v-accent-soft": item.palette.soft,
          "--v-accent-bright": item.palette.bright,
        } as React.CSSProperties;

        if (item.kind === "text" && !item.badge) {
          return (
            <div key={item.key} className="visual-draw-text-bare" style={styleVars}>
              {item.text}
            </div>
          );
        }

        return (
          <div
            key={item.key}
            className={
              item.kind === "text" ? "visual-draw-text-badge" : "visual-draw-label-chip"
            }
            style={styleVars}
          >
            <span className="visual-badge-dot" />
            <span>{item.text}</span>
          </div>
        );
      })}

      {/* Sleek hover-interactive corner 'Drawing · Clear ×' pill when drawing is active and top-right is free */}
      {drawEntries.length > 0 && cardsByPosition.top_right.length === 0 && (
        <button
          type="button"
          className="visual-draw-clear-pill"
          aria-label="Clear screen drawings"
          style={
            {
              "--v-accent": latestDrawPalette.primary,
              "--v-accent-rgb": latestDrawPalette.rgb,
              "--v-accent-soft": latestDrawPalette.soft,
            } as React.CSSProperties
          }
          onMouseEnter={() => setHoveredInteractive(true)}
          onMouseLeave={() => setHoveredInteractive(false)}
          onClick={dismissAllDrawings}
        >
          <Pencil size={12} />
          <span className="visual-draw-clear-title">{latestDrawTitle}</span>
          <span className="visual-draw-clear-sep">·</span>
          <span>Clear</span>
          <X size={13} />
        </button>
      )}

      {/* Full-viewport 100% click-through SVG annotation layer (highlight, circle, callout) */}
      {annotations.length > 0 && (
        <svg
          className="visual-svg-layer"
          viewBox={`0 0 ${vw} ${vh}`}
          width={vw}
          height={vh}
          aria-hidden="true"
        >
          <defs>
            <filter id="jarvis-visual-glow" x="-30%" y="-30%" width="160%" height="160%">
              <feGaussianBlur stdDeviation="4" result="blur" />
              <feMerge>
                <feMergeNode in="blur" />
                <feMergeNode in="SourceGraphic" />
              </feMerge>
            </filter>
          </defs>

          {annotations.map((entry) => {
            const pal = resolveAccentPalette(entry.accent_color, themeFinish);
            const box = computePixelBox(entry, vw, vh);

            if (entry.preset === "highlight") {
              const pad = 6;
              const x = clamp(box.left - pad, 4, vw - 16);
              const y = clamp(box.top - pad, 4, vh - 16);
              const w = Math.min(vw - x - 4, box.width + pad * 2);
              const h = Math.min(vh - y - 4, box.height + pad * 2);
              const arm = clamp(Math.min(w, h) * 0.24, 12, 26);

              return (
                <g key={entry.id} className="visual-svg-group">
                  <rect
                    x={x}
                    y={y}
                    width={w}
                    height={h}
                    rx={10}
                    ry={10}
                    fill={`rgba(${pal.rgb}, 0.11)`}
                    stroke={pal.primary}
                    strokeWidth={2}
                    filter="url(#jarvis-visual-glow)"
                    className="visual-pulse-rect"
                  />
                  {/* Iron Man L-shaped corner reticles */}
                  <g
                    stroke={pal.bright}
                    strokeWidth={2.8}
                    strokeLinecap="round"
                    fill="none"
                    filter="url(#jarvis-visual-glow)"
                  >
                    <path d={`M ${x - 4} ${y + arm} L ${x - 4} ${y - 4} L ${x + arm} ${y - 4}`} />
                    <path
                      d={`M ${x + w - arm} ${y - 4} L ${x + w + 4} ${y - 4} L ${x + w + 4} ${y + arm}`}
                    />
                    <path
                      d={`M ${x - 4} ${y + h - arm} L ${x - 4} ${y + h + 4} L ${x + arm} ${y + h + 4}`}
                    />
                    <path
                      d={`M ${x + w - arm} ${y + h + 4} L ${x + w + 4} ${y + h + 4} L ${x + w + 4} ${y + h - arm}`}
                    />
                  </g>
                </g>
              );
            }

            if (entry.preset === "circle") {
              const rx = Math.max(24, box.width * 0.62);
              const ry = Math.max(22, box.height * 0.68);
              const outerRx = rx + 11;
              const outerRy = ry + 11;
              const perimeter =
                Math.PI * (3 * (rx + ry) - Math.sqrt((3 * rx + ry) * (rx + 3 * ry)));

              return (
                <g key={entry.id} className="visual-svg-group">
                  {/* Outer animated dashed targeting ring */}
                  <ellipse
                    cx={box.cx}
                    cy={box.cy}
                    rx={outerRx}
                    ry={outerRy}
                    fill="none"
                    stroke={`rgba(${pal.rgb}, 0.58)`}
                    strokeWidth={1.5}
                    strokeDasharray="8 7"
                    className="visual-dash-orbit"
                  />
                  {/* Main glowing stroke-drawn ellipse */}
                  <ellipse
                    cx={box.cx}
                    cy={box.cy}
                    rx={rx}
                    ry={ry}
                    fill={`rgba(${pal.rgb}, 0.08)`}
                    stroke={pal.primary}
                    strokeWidth={2.8}
                    filter="url(#jarvis-visual-glow)"
                    strokeDasharray={perimeter}
                    style={
                      {
                        "--ring-len": `${Math.ceil(perimeter)}`,
                      } as React.CSSProperties
                    }
                    className="visual-circle-draw"
                  />
                  {/* 4 cardinal reticle ticks */}
                  <g stroke={pal.bright} strokeWidth={2} strokeLinecap="round">
                    <line x1={box.cx} y1={box.cy - outerRy - 7} x2={box.cx} y2={box.cy - outerRy + 2} />
                    <line x1={box.cx} y1={box.cy + outerRy - 2} x2={box.cx} y2={box.cy + outerRy + 7} />
                    <line x1={box.cx - outerRx - 7} y1={box.cy} x2={box.cx - outerRx + 2} y2={box.cy} />
                    <line x1={box.cx + outerRx - 2} y1={box.cy} x2={box.cx + outerRx + 7} y2={box.cy} />
                  </g>
                </g>
              );
            }

            // Callout: glowing curved pointer line + arrowhead to (box.cx, box.cy)
            const placeLeft = box.cx > vw * 0.62;
            const placeBelow = box.cy < vh * 0.24;
            const dx = placeLeft ? -115 : 115;
            const dy = placeBelow ? 78 : -78;
            const sx = clamp(box.cx + dx, 48, vw - 48);
            const sy = clamp(box.cy + dy, 48, vh - 48);
            const ctrlX = sx;
            const ctrlY = box.cy + dy * 0.22;

            // Arrowhead oriented along end tangent (ctrl -> target)
            const ang = Math.atan2(box.cy - ctrlY, box.cx - ctrlX);
            const tipX = box.cx - Math.cos(ang) * 9;
            const tipY = box.cy - Math.sin(ang) * 9;
            const headLen = 13;
            const spread = 0.44;
            const ax1 = tipX - headLen * Math.cos(ang - spread);
            const ay1 = tipY - headLen * Math.sin(ang - spread);
            const ax2 = tipX - headLen * Math.cos(ang + spread);
            const ay2 = tipY - headLen * Math.sin(ang + spread);

            return (
              <g key={entry.id} className="visual-svg-group">
                <circle
                  cx={box.cx}
                  cy={box.cy}
                  r={14}
                  fill={`rgba(${pal.rgb}, 0.16)`}
                  stroke={pal.primary}
                  strokeWidth={1.6}
                  className="visual-pulse-rect"
                />
                <circle
                  cx={box.cx}
                  cy={box.cy}
                  r={4.5}
                  fill={pal.bright}
                  filter="url(#jarvis-visual-glow)"
                />
                <path
                  d={`M ${sx} ${sy} Q ${ctrlX} ${ctrlY} ${tipX} ${tipY}`}
                  fill="none"
                  stroke={pal.primary}
                  strokeWidth={2.4}
                  strokeLinecap="round"
                  filter="url(#jarvis-visual-glow)"
                />
                <polygon
                  points={`${tipX},${tipY} ${ax1},${ay1} ${ax2},${ay2}`}
                  fill={pal.bright}
                  filter="url(#jarvis-visual-glow)"
                />
              </g>
            );
          })}
        </svg>
      )}

      {/* Floating Stark label badges for screen annotations */}
      {annotations.map((entry) => {
        if (!entry.title && !entry.subtitle) return null;
        const pal = resolveAccentPalette(entry.accent_color, themeFinish);
        const box = computePixelBox(entry, vw, vh);

        let leftPx = box.cx;
        let topPx = box.top - 14;
        let transform = "translate(-50%, -100%)";

        if (entry.preset === "callout") {
          const placeLeft = box.cx > vw * 0.62;
          const placeBelow = box.cy < vh * 0.24;
          leftPx = clamp(box.cx + (placeLeft ? -115 : 115), 140, vw - 140);
          topPx = clamp(box.cy + (placeBelow ? 84 : -84), 56, vh - 72);
          transform = placeBelow ? "translate(-50%, 0%)" : "translate(-50%, -100%)";
        } else if (entry.preset === "circle") {
          const ry = Math.max(22, box.height * 0.68) + 18;
          const nearTop = box.cy - ry < 74;
          leftPx = clamp(box.cx, 140, vw - 140);
          topPx = nearTop
            ? clamp(box.cy + ry + 10, 24, vh - 76)
            : clamp(box.cy - ry - 8, 56, vh - 56);
          transform = nearTop ? "translate(-50%, 0%)" : "translate(-50%, -100%)";
        } else {
          // highlight
          const nearTop = box.top < 74;
          leftPx = clamp(box.cx, 140, vw - 140);
          topPx = nearTop
            ? clamp(box.top + box.height + 16, 24, vh - 76)
            : clamp(box.top - 14, 56, vh - 56);
          transform = nearTop ? "translate(-50%, 0%)" : "translate(-50%, -100%)";
        }

        return (
          <div
            key={`badge-${entry.id}`}
            className="visual-annotation-badge"
            style={
              {
                left: `${leftPx}px`,
                top: `${topPx}px`,
                transform,
                "--v-accent": pal.primary,
                "--v-accent-rgb": pal.rgb,
                "--v-accent-soft": pal.soft,
              } as React.CSSProperties
            }
          >
            <span className="visual-badge-dot" />
            <div className="visual-badge-copy">
              {entry.title && <div className="visual-badge-title">{entry.title}</div>}
              {entry.subtitle && <div className="visual-badge-sub">{entry.subtitle}</div>}
            </div>
            <button
              type="button"
              className="visual-close-btn visual-close-btn-sm"
              aria-label="Dismiss visual overlay"
              onMouseEnter={() => setHoveredInteractive(true)}
              onMouseLeave={() => setHoveredInteractive(false)}
              onClick={() => dismissOverlay(entry.id)}
            >
              <X size={12} />
            </button>
          </div>
        );
      })}

      {/* Anchored HUD Cards (custom, timeline, bullet_points, steps, stats) */}
      {ALL_POSITIONS.map((pos) => {
        const stack = cardsByPosition[pos];
        if (!stack || stack.length === 0) return null;
        return (
          <div key={pos} className={`visual-anchor-stack visual-pos-${pos}`}>
            {stack.map((entry) => (
              <VisualHudCard
                key={entry.id}
                entry={entry}
                themeFinish={themeFinish}
                onDismiss={dismissOverlay}
                onHoverClose={setHoveredInteractive}
              />
            ))}
          </div>
        );
      })}
    </div>
  );
};

interface VisualHudCardProps {
  entry: VisualOverlayEntry;
  themeFinish: StarkFinish;
  onDismiss: (id: string) => void;
  onHoverClose: (interactive: boolean) => void;
}

const VisualHudCard: React.FC<VisualHudCardProps> = ({
  entry,
  themeFinish,
  onDismiss,
  onHoverClose,
}) => {
  const pal = resolveAccentPalette(entry.accent_color, themeFinish);
  const isCustom = entry.preset === "custom";
  const isInteractiveCard = isCustom && entry.interactive !== false;
  const customWidth = isCustom ? clamp(entry.card_width ?? 440, 260, 920) : undefined;
  const customHeight = isCustom ? clamp(entry.card_height ?? 380, 140, 720) : 380;

  const customSrcDoc = useMemo(() => {
    if (!isCustom || !entry.html) return "";
    return wrapCustomHtml(entry.html, pal.primary);
  }, [isCustom, entry.html, pal.primary]);

  // Remaining auto-dismiss duration for countdown bar
  const remainingSec = useMemo(() => {
    if (!entry.duration_sec || entry.duration_sec <= 0) return 0;
    if (entry.expires_at_ms) {
      const rem = (entry.expires_at_ms - Date.now()) / 1000;
      return Math.max(0.2, Math.min(entry.duration_sec, rem));
    }
    return entry.duration_sec;
  }, [entry.duration_sec, entry.expires_at_ms]);

  const completedSteps = useMemo(() => {
    if (entry.preset !== "steps") return 0;
    return entry.items.filter((it) => Boolean(it.done)).length;
  }, [entry.preset, entry.items]);

  const activeStepIdx = useMemo(() => {
    if (entry.preset !== "steps") return -1;
    return entry.items.findIndex((it) => Boolean(it.active) && !it.done);
  }, [entry.preset, entry.items]);

  return (
    <div
      className={`visual-hud-card${isCustom ? " visual-hud-card-custom" : ""}${
        isInteractiveCard ? " visual-hud-card-interactive" : ""
      }`}
      style={
        {
          ...(customWidth ? { width: `${customWidth}px` } : {}),
          "--v-accent": pal.primary,
          "--v-accent-rgb": pal.rgb,
          "--v-accent-soft": pal.soft,
          "--v-accent-bright": pal.bright,
        } as React.CSSProperties
      }
      onMouseEnter={isInteractiveCard ? () => onHoverClose(true) : undefined}
      onMouseLeave={isInteractiveCard ? () => onHoverClose(false) : undefined}
    >
      <div className="visual-card-header">
        <div className="visual-card-heading">
          <div className="visual-card-kicker">
            <span className="visual-badge-dot" />
            <span>J.A.R.V.I.S. · {presetBadgeLabel(entry.preset)}</span>
            {entry.preset === "steps" && entry.items.length > 0 && (
              <span className="visual-steps-progress">
                {activeStepIdx >= 0
                  ? `STEP ${activeStepIdx + 1}/${entry.items.length}`
                  : `${completedSteps}/${entry.items.length} DONE`}
              </span>
            )}
          </div>
          {entry.title && <div className="visual-card-title">{entry.title}</div>}
          {entry.subtitle && <div className="visual-card-subtitle">{entry.subtitle}</div>}
        </div>
        <button
          type="button"
          className="visual-close-btn"
          aria-label="Dismiss visual card"
          onMouseEnter={!isInteractiveCard ? () => onHoverClose(true) : undefined}
          onMouseLeave={!isInteractiveCard ? () => onHoverClose(false) : undefined}
          onClick={() => onDismiss(entry.id)}
        >
          <X size={14} />
        </button>
      </div>

      {isCustom && customSrcDoc && (
        <div className="visual-custom-frame-wrap">
          <iframe
            sandbox="allow-scripts"
            title={entry.title || "J.A.R.V.I.S. Custom Visualisation"}
            srcDoc={customSrcDoc}
            className="visual-custom-iframe"
            style={{
              width: "100%",
              height: `${customHeight}px`,
              border: "none",
              background: "transparent",
            }}
          />
        </div>
      )}

      {entry.preset === "timeline" && entry.items.length > 0 && (
        <div className="visual-timeline">
          {entry.items.map((item, idx) => {
            const st = (item.status || "pending").toLowerCase();
            const isDone = st === "done" || Boolean(item.done);
            const isActive = !isDone && (st === "active" || Boolean(item.active));
            return (
              <div
                key={idx}
                className={`visual-tl-row ${isDone ? "done" : isActive ? "active" : "pending"}`}
              >
                <div className="visual-tl-rail">
                  <span className="visual-tl-dot" />
                  {idx < entry.items.length - 1 && <span className="visual-tl-line" />}
                </div>
                <div className="visual-tl-content">
                  <div className="visual-tl-top">
                    {item.time && <span className="visual-tl-time">{item.time}</span>}
                    <span className="visual-tl-title">{item.title || item.label || ""}</span>
                  </div>
                  {item.detail && <div className="visual-tl-detail">{item.detail}</div>}
                </div>
              </div>
            );
          })}
        </div>
      )}

      {entry.preset === "bullet_points" && entry.items.length > 0 && (
        <div className="visual-bullets">
          {entry.items.map((item, idx) => (
            <div key={idx} className="visual-bullet-row">
              <span className="visual-bullet-marker" />
              <div className="visual-bullet-body">
                <div className="visual-bullet-title">{item.title || item.label || ""}</div>
                {item.detail && <div className="visual-bullet-detail">{item.detail}</div>}
              </div>
            </div>
          ))}
        </div>
      )}

      {entry.preset === "steps" && entry.items.length > 0 && (
        <div className="visual-steps">
          {entry.items.map((item, idx) => {
            const isDone = Boolean(item.done);
            const isActive = !isDone && Boolean(item.active);
            const num = String(idx + 1).padStart(2, "0");
            return (
              <div
                key={idx}
                className={`visual-step-row ${isDone ? "done" : isActive ? "active" : ""}`}
              >
                <span className="visual-step-num">
                  {isDone ? <Check size={12} strokeWidth={3} /> : num}
                </span>
                <div className="visual-step-body">
                  <div className="visual-step-title">{item.title || item.label || ""}</div>
                  {item.detail && <div className="visual-step-detail">{item.detail}</div>}
                </div>
              </div>
            );
          })}
        </div>
      )}

      {entry.preset === "stats" && entry.items.length > 0 && (
        <div className="visual-stats-grid">
          {entry.items.map((item, idx) => (
            <div key={idx} className="visual-stat-tile">
              <div className="visual-stat-label">{item.label || item.title || "Metric"}</div>
              <div className="visual-stat-value">{item.value || "—"}</div>
              {(item.note || item.detail) && (
                <div className="visual-stat-note">{item.note || item.detail}</div>
              )}
            </div>
          ))}
        </div>
      )}

      {remainingSec > 0 && (
        <div className="visual-ttl-track" aria-hidden="true">
          <div
            key={`${entry.id}-${entry.created_at_ms}`}
            className="visual-ttl-bar"
            style={{ animationDuration: `${remainingSec}s` }}
          />
        </div>
      )}
    </div>
  );
};
