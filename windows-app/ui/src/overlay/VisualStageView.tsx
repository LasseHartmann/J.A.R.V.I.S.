import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Check, Copy, FileText, Pencil, Sparkles, X } from "lucide-react";
import { resolveFinish, StarkFinish } from "../theme/starkTheme";
import {
  DrawBrush,
  DrawShape,
  TextBoxAlign,
  TextBoxStyle,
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

const ALL_POSITIONS: VisualPosition[] = [
  "top_right",
  "top_left",
  "top_center",
  "bottom_right",
  "bottom_left",
  "center",
];

const BRUSH_DEFAULT_WIDTHS: Record<DrawBrush, number> = {
  highlighter: 26,
  marker: 7,
  neon: 5,
  pen: 3,
};

function clamp(val: number, lo: number, hi: number): number {
  return Math.max(lo, Math.min(hi, val));
}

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

function isDarkRgb(rgbStr: string): boolean {
  const parts = (rgbStr || "").split(",").map((p) => parseFloat(p.trim()));
  if (parts.length < 3 || parts.some((n) => Number.isNaN(n))) {
    return false;
  }
  const lum = 0.299 * parts[0] + 0.587 * parts[1] + 0.114 * parts[2];
  return lum < 135;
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
      bright: isDarkRgb(rgb) ? raw : "#FFFFFF",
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
    case "yellow":
      return {
        primary: "#FDE047",
        rgb: "253, 224, 71",
        soft: "rgba(253, 224, 71, 0.18)",
        bright: "#FEF9C3",
      };
    case "pink":
      return {
        primary: "#F472B6",
        rgb: "244, 114, 182",
        soft: "rgba(244, 114, 182, 0.16)",
        bright: "#FCE7F3",
      };
    case "white":
      return {
        primary: "#F4F4F5",
        rgb: "244, 244, 245",
        soft: "rgba(244, 244, 245, 0.14)",
        bright: "#FFFFFF",
      };
    case "black":
      return {
        primary: "#0F172A",
        rgb: "15, 23, 42",
        soft: "rgba(15, 23, 42, 0.14)",
        bright: "#0F172A",
      };
    case "navy":
      return {
        primary: "#1E3A8A",
        rgb: "30, 58, 138",
        soft: "rgba(30, 58, 138, 0.14)",
        bright: "#1E3A8A",
      };
    case "blue":
      return {
        primary: "#2563EB",
        rgb: "37, 99, 235",
        soft: "rgba(37, 99, 235, 0.15)",
        bright: "#93C5FD",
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

function resolveBrush(raw: string | undefined): DrawBrush {
  switch ((raw || "").trim().toLowerCase()) {
    case "highlighter":
      return "highlighter";
    case "pen":
      return "pen";
    case "neon":
      return "neon";
    default:
      return "marker";
  }
}

function formatModelBadge(modelUsed?: string): string {
  const clean = (modelUsed || "").trim().toLowerCase();
  if (!clean) return "";
  if (clean.includes("carbon")) return "CARBON";
  if (clean.includes("neon")) return "NEON";
  if (clean.includes("hydrogen")) return "HYDROGEN";
  if (clean.includes("flash-lite")) return "FLASH-LITE";
  const parts = clean.split(/[-_/]/).filter(Boolean);
  return (parts[parts.length - 1] || clean).toUpperCase().slice(0, 12);
}

function extractDocumentParts(rawHtml: string): { extraHeadStyles: string; bodyContent: string } {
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
  return { extraHeadStyles, bodyContent };
}

export function wrapFullscreenProjectionHtml(rawHtml: string, accentHex: string): string {
  const safeAccent = /^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/.test(
    (accentHex || "").trim()
  )
    ? accentHex.trim()
    : "#F0B44C";
  const accentRgb = hexToRgbString(safeAccent);
  const { extraHeadStyles, bodyContent } = extractDocumentParts(rawHtml);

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
    --text: #f8fafc;
    --muted: #cbd5e1;
    --border: rgba(255, 255, 255, 0.14);
  }
  *, *::before, *::after {
    box-sizing: border-box;
  }
  html, body {
    margin: 0 !important;
    padding: 0 !important;
    width: 100vw !important;
    height: 100vh !important;
    overflow: hidden !important;
    background: transparent !important;
    color: var(--text);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI Variable", "Segoe UI", Roboto, sans-serif;
    -webkit-font-smoothing: antialiased;
    pointer-events: none !important;
    user-select: none;
  }
</style>
${extraHeadStyles}
</head>
<body>
${bodyContent}
</body>
</html>`;
}

export function wrapCardHtml(rawHtml: string, accentHex: string): string {
  const safeAccent = /^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/.test(
    (accentHex || "").trim()
  )
    ? accentHex.trim()
    : "#F0B44C";
  const accentRgb = hexToRgbString(safeAccent);
  const { extraHeadStyles, bodyContent } = extractDocumentParts(rawHtml);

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
    padding: 4px 6px 8px 4px;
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

  const headLenPx = clamp(14 + strokeWidth * 1.4, 14, 34);
  const spread = 0.43;

  const w1PxX = endPxX - headLenPx * Math.cos(ang - spread);
  const w1PxY = endPxY - headLenPx * Math.sin(ang - spread);
  const w2PxX = endPxX - headLenPx * Math.cos(ang + spread);
  const w2PxY = endPxY - headLenPx * Math.sin(ang + spread);
  const shaftEndPxX = endPxX - headLenPx * 0.62 * Math.cos(ang);
  const shaftEndPxY = endPxY - headLenPx * 0.62 * Math.sin(ang);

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

interface BrushRenderProps {
  linecap: "round" | "square";
  linejoin: "round" | "bevel";
  strokeOpacity: number;
  filter: string | undefined;
  groupClassName: string;
  coreSheenWidth: number | null;
  coreSheenOpacity: number;
}

function getBrushRenderProps(brush: DrawBrush, sw: number): BrushRenderProps {
  switch (brush) {
    case "highlighter":
      return {
        linecap: "square",
        linejoin: "bevel",
        strokeOpacity: 0.36,
        filter: undefined,
        groupClassName: "visual-brush-highlighter",
        coreSheenWidth: null,
        coreSheenOpacity: 0,
      };
    case "pen":
      return {
        linecap: "round",
        linejoin: "round",
        strokeOpacity: 0.96,
        filter: "url(#jarvis-pen-shadow)",
        groupClassName: "visual-brush-pen",
        coreSheenWidth: null,
        coreSheenOpacity: 0,
      };
    case "neon":
      return {
        linecap: "round",
        linejoin: "round",
        strokeOpacity: 0.96,
        filter: "url(#jarvis-neon-glow)",
        groupClassName: "visual-brush-neon",
        coreSheenWidth: Math.max(1.4, sw * 0.38),
        coreSheenOpacity: 0.82,
      };
    default:
      // Real marker: bold smooth rounded ink with subtle double-stroke sheen + organic glow
      return {
        linecap: "round",
        linejoin: "round",
        strokeOpacity: 0.9,
        filter: "url(#jarvis-marker-glow)",
        groupClassName: "visual-brush-marker",
        coreSheenWidth: Math.max(1.5, sw * 0.32),
        coreSheenOpacity: 0.28,
      };
  }
}

interface DrawHtmlOverlayItem {
  key: string;
  kind: "text" | "label";
  xNorm: number;
  yNorm: number;
  text: string;
  size: number;
  badge: boolean;
  delayMs: number;
  palette: ResolvedAccent;
}

interface VisualTextBoxDescriptor {
  key: string;
  entryId: string;
  xNorm: number;
  yNorm: number;
  widthNorm: number;
  heightNorm: number | null;
  title: string;
  text: string;
  boxStyle: TextBoxStyle;
  align: TextBoxAlign;
  size: number;
  cornerRadius: number;
  editable: boolean;
  delayMs: number;
  palette: ResolvedAccent;
  isExplicitColor: boolean;
}

function resolveTextBoxStyle(raw: string | undefined): TextBoxStyle {
  switch ((raw || "").trim().toLowerCase()) {
    case "paper":
      return "paper";
    case "sticky":
      return "sticky";
    case "transparent":
      return "transparent";
    case "outline":
      return "outline";
    default:
      return "glass";
  }
}

function resolveTextBoxAlign(raw: string | undefined): TextBoxAlign {
  switch ((raw || "").trim().toLowerCase()) {
    case "center":
      return "center";
    case "right":
      return "right";
    default:
      return "left";
  }
}

export const VisualStageView: React.FC = () => {
  const [items, setItems] = useState<VisualOverlayEntry[]>([]);
  const [dismissedBoxKeys, setDismissedBoxKeys] = useState<Set<string>>(() => new Set());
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

  useEffect(() => {
    if (items.length === 0 && hoveredInteractive) {
      setHoveredInteractive(false);
    }
  }, [items.length, hoveredInteractive]);

  useEffect(() => {
    const activeIds = new Set(items.map((it) => it.id));
    setDismissedBoxKeys((prev) => {
      if (prev.size === 0) return prev;
      let changed = false;
      const next = new Set<string>();
      for (const k of prev) {
        const entryPrefix = k.split("-tb-")[0];
        if (activeIds.has(entryPrefix)) {
          next.add(k);
        } else {
          changed = true;
        }
      }
      return changed ? next : prev;
    });
  }, [items]);

  // Select target display index (prefer latest fullscreen projection or draw monitor_index, else latest item)
  const targetMonitorIndex = useMemo(() => {
    if (items.length === 0) return 0;
    for (let i = items.length - 1; i >= 0; i--) {
      const it = items[i];
      const idx = it.monitor_index ?? 0;
      if ((it.kind === "draw" || it.mode === "fullscreen") && idx >= 1) {
        return idx;
      }
    }
    for (let i = items.length - 1; i >= 0; i--) {
      const idx = items[i].monitor_index ?? 0;
      if (idx >= 1) return idx;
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

  const dismissOverlay = useCallback((overlayId?: string) => {
    setHoveredInteractive(false);
    const ws = wsRef.current;
    const payload = overlayId
      ? { type: "dismiss_visual", overlay_id: overlayId }
      : { type: "dismiss_visual" };
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(payload));
    } else {
      const base = window.jarvisDesktop?.backendBaseUrl || "http://127.0.0.1:8765";
      void fetch(`${base}/ui/visuals/dismiss`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(overlayId ? { overlay_id: overlayId } : {}),
      }).catch(() => {});
    }
    if (overlayId) {
      setItems((prev) => prev.filter((item) => item.id !== overlayId));
    } else {
      setItems([]);
    }
  }, []);

  const fullscreenProjections = useMemo(
    () => items.filter((it) => it.kind === "project" && it.mode === "fullscreen" && Boolean(it.html)),
    [items]
  );

  const drawEntries = useMemo(
    () => items.filter((it) => it.kind === "draw"),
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
      if (it.kind === "project" && it.mode !== "fullscreen" && it.html) {
        const pos: VisualPosition =
          it.position && ALL_POSITIONS.includes(it.position) ? it.position : "top_right";
        grouped[pos].push(it);
      }
    }
    return grouped;
  }, [items]);

  const clearCanvasOverlays = useCallback(() => {
    setHoveredInteractive(false);
    const canvasIds = [
      ...drawEntries.map((d) => d.id),
      ...fullscreenProjections.map((p) => p.id),
    ];
    if (canvasIds.length === items.length) {
      dismissOverlay();
      return;
    }
    for (const id of canvasIds) {
      dismissOverlay(id);
    }
  }, [drawEntries, fullscreenProjections, items.length, dismissOverlay]);

  const vw = viewport.w;
  const vh = viewport.h;

  const handleDismissTextBox = useCallback(
    (entryId: string, boxKey: string) => {
      setHoveredInteractive(false);
      const targetEntry = items.find((it) => it.id === entryId);
      if (!targetEntry) return;
      const shapes = Array.isArray(targetEntry.shapes) ? targetEntry.shapes : [];
      let remainingVisible = 0;
      shapes.forEach((sh, idx) => {
        if (sh.type !== "textbox") {
          remainingVisible += 1;
        } else {
          const k = `${entryId}-tb-${idx}`;
          if (k !== boxKey && !dismissedBoxKeys.has(k)) {
            remainingVisible += 1;
          }
        }
      });
      if (remainingVisible === 0) {
        dismissOverlay(entryId);
      } else {
        setDismissedBoxKeys((prev) => {
          const next = new Set(prev);
          next.add(boxKey);
          return next;
        });
      }
    },
    [items, dismissedBoxKeys, dismissOverlay]
  );

  // Collect native-DPI first-class wrapped text boxes from draw overlays
  const textBoxItems = useMemo<VisualTextBoxDescriptor[]>(() => {
    const out: VisualTextBoxDescriptor[] = [];
    for (const entry of drawEntries) {
      const entryPal = resolveAccentPalette(entry.accent_color, themeFinish);
      const shapes = Array.isArray(entry.shapes) ? entry.shapes : [];
      shapes.forEach((shape, idx) => {
        if (shape.type !== "textbox" || !shape.text || shape.x == null || shape.y == null) {
          return;
        }
        const key = `${entry.id}-tb-${idx}`;
        if (dismissedBoxKeys.has(key)) {
          return;
        }
        const pal = resolveShapePalette(shape.color, entryPal, themeFinish);
        const explicitColor = Boolean(
          (shape.color && shape.color.trim().toLowerCase() !== "theme") ||
            (entry.accent_color && entry.accent_color.trim().toLowerCase() !== "theme")
        );
        out.push({
          key,
          entryId: entry.id,
          xNorm: clamp(shape.x, 0, 1000),
          yNorm: clamp(shape.y, 0, 1000),
          widthNorm: clamp(shape.width ?? 240, 60, 940),
          heightNorm: shape.height != null ? clamp(shape.height, 24, 880) : null,
          title: (shape.title || "").trim(),
          text: shape.text,
          boxStyle: resolveTextBoxStyle(shape.box_style),
          align: resolveTextBoxAlign(shape.align),
          size: clamp(shape.size ?? 16, 10, 48),
          cornerRadius: clamp(shape.corner_radius ?? 10, 0, 32),
          editable: shape.editable !== false,
          delayMs: clamp(shape.delay_ms ?? idx * 110, 0, 10000),
          palette: pal,
          isExplicitColor: explicitColor,
        });
      });
    }
    return out;
  }, [drawEntries, dismissedBoxKeys, themeFinish]);

  // Collect native-DPI crisp HTML floating text & shape label chips for draw overlays
  const drawHtmlItems = useMemo<DrawHtmlOverlayItem[]>(() => {
    const out: DrawHtmlOverlayItem[] = [];
    for (const entry of drawEntries) {
      const entryPal = resolveAccentPalette(entry.accent_color, themeFinish);
      const shapes = Array.isArray(entry.shapes) ? entry.shapes : [];
      shapes.forEach((shape, idx) => {
        if (shape.type === "textbox") return;
        const pal = resolveShapePalette(shape.color, entryPal, themeFinish);
        const key = `${entry.id}-txt-${idx}`;
        const delayMs = clamp(shape.delay_ms ?? idx * 110, 0, 10000);

        if (shape.type === "text" && shape.text && shape.x != null && shape.y != null) {
          out.push({
            key,
            kind: "text",
            xNorm: clamp(shape.x, 20, 980),
            yNorm: clamp(shape.y, 20, 980),
            text: shape.text,
            size: clamp(shape.size ?? 18, 10, 64),
            badge: shape.badge !== false,
            delayMs,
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
            delayMs,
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
            delayMs,
            palette: pal,
          });
        } else if (shape.type === "arrow" && shape.from && shape.to) {
          const brush = resolveBrush(shape.brush);
          const sw = clamp(shape.stroke_width ?? BRUSH_DEFAULT_WIDTHS[brush], 1, 48);
          const geom = computeArrowGeometry(
            shape.from,
            shape.to,
            shape.curve ?? 0,
            sw,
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
            delayMs,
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
            delayMs,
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
            delayMs,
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
            delayMs,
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

  const hasCanvasOverlay = drawEntries.length > 0 || fullscreenProjections.length > 0;
  const latestCanvasEntry =
    fullscreenProjections.length > 0 && drawEntries.length === 0
      ? fullscreenProjections[fullscreenProjections.length - 1]
      : drawEntries.length > 0 && fullscreenProjections.length === 0
      ? drawEntries[drawEntries.length - 1]
      : [...drawEntries, ...fullscreenProjections].sort(
          (a, b) => (a.created_at_ms ?? 0) - (b.created_at_ms ?? 0)
        )[drawEntries.length + fullscreenProjections.length - 1];

  const isLatestProjection = latestCanvasEntry?.kind === "project";
  const isLatestOnlyTextBoxes =
    latestCanvasEntry?.kind === "draw" &&
    Array.isArray(latestCanvasEntry.shapes) &&
    latestCanvasEntry.shapes.length > 0 &&
    latestCanvasEntry.shapes.every((s) => s.type === "textbox");
  const clearPillLabel =
    latestCanvasEntry?.title ||
    (isLatestProjection ? "Projection" : isLatestOnlyTextBoxes ? "Text Box" : "Marker");
  const clearPillModel = formatModelBadge(latestCanvasEntry?.model_used);
  const clearPillPalette = resolveAccentPalette(latestCanvasEntry?.accent_color, themeFinish);

  return (
    <div className="visual-stage-root">
      {/* Layer 1: Full-Screen 100% Transparent, Click-Through Holographic Scene Projections */}
      {fullscreenProjections.map((entry) => {
        const pal = resolveAccentPalette(entry.accent_color, themeFinish);
        const srcDoc = wrapFullscreenProjectionHtml(entry.html || "", pal.primary);
        return (
          <iframe
            key={entry.id}
            sandbox="allow-scripts"
            title={entry.title || "J.A.R.V.I.S. Holographic Projection"}
            srcDoc={srcDoc}
            className="visual-fullscreen-projection-iframe"
          />
        );
      })}

      {/* Layer 2: Real Marker / Highlighter / Pen / Neon Click-Through Screen Drawing Canvas */}
      {drawEntries.length > 0 && (
        <svg
          className="visual-svg-layer visual-draw-svg-layer"
          viewBox="0 0 1000 1000"
          preserveAspectRatio="none"
          aria-hidden="true"
        >
          <defs>
            <filter id="jarvis-marker-glow" x="-20%" y="-20%" width="140%" height="140%">
              <feDropShadow dx="0" dy="1.5" stdDeviation="2.2" floodColor="#000000" floodOpacity="0.45" />
            </filter>
            <filter id="jarvis-pen-shadow" x="-15%" y="-15%" width="130%" height="130%">
              <feDropShadow dx="0" dy="1" stdDeviation="1.1" floodColor="#000000" floodOpacity="0.55" />
            </filter>
            <filter id="jarvis-neon-glow" x="-30%" y="-30%" width="160%" height="160%">
              <feGaussianBlur stdDeviation="3.8" result="blur" />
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
                  const brush = resolveBrush(shape.brush);
                  const sw = clamp(
                    shape.stroke_width ?? BRUSH_DEFAULT_WIDTHS[brush],
                    1,
                    48
                  );
                  const bp = getBrushRenderProps(brush, sw);
                  const dashed = Boolean(shape.dashed);
                  const fillColor = shape.fill
                    ? `rgba(${pal.rgb}, ${brush === "highlighter" ? 0.24 : 0.14})`
                    : "none";
                  const animClass = dashed ? "visual-draw-fade" : "visual-draw-stroke";
                  const dashAttr = dashed ? "10 7" : undefined;
                  const delayMs = clamp(shape.delay_ms ?? idx * 110, 0, 10000);
                  const delayStyle = {
                    animationDelay: `${delayMs}ms`,
                  } as React.CSSProperties;
                  const headDelayStyle = {
                    animationDelay: `${delayMs + 280}ms`,
                  } as React.CSSProperties;
                  const key = `${entry.id}-sh-${idx}`;

                  if (shape.type === "freehand" && shape.points && shape.points.length >= 2) {
                    const pathD = buildSmoothFreehandPath(
                      shape.points,
                      shape.smooth !== false,
                      Boolean(shape.closed)
                    );
                    return (
                      <g key={key} className={bp.groupClassName}>
                        <path
                          d={pathD}
                          fill={fillColor}
                          stroke={pal.primary}
                          strokeWidth={sw}
                          strokeOpacity={bp.strokeOpacity}
                          strokeLinecap={bp.linecap}
                          strokeLinejoin={bp.linejoin}
                          strokeDasharray={dashAttr}
                          pathLength={dashed ? undefined : 1}
                          vectorEffect="non-scaling-stroke"
                          filter={bp.filter}
                          className={animClass}
                          style={delayStyle}
                        />
                        {bp.coreSheenWidth !== null && !dashed && (
                          <path
                            d={pathD}
                            fill="none"
                            stroke={pal.bright}
                            strokeWidth={bp.coreSheenWidth}
                            strokeOpacity={bp.coreSheenOpacity}
                            strokeLinecap={bp.linecap}
                            strokeLinejoin={bp.linejoin}
                            pathLength={1}
                            vectorEffect="non-scaling-stroke"
                            className={animClass}
                            style={delayStyle}
                          />
                        )}
                      </g>
                    );
                  }

                  if (shape.type === "line" && shape.from && shape.to) {
                    const x1 = clamp(shape.from[0], 0, 1000);
                    const y1 = clamp(shape.from[1], 0, 1000);
                    const x2 = clamp(shape.to[0], 0, 1000);
                    const y2 = clamp(shape.to[1], 0, 1000);
                    return (
                      <g key={key} className={bp.groupClassName}>
                        <line
                          x1={x1}
                          y1={y1}
                          x2={x2}
                          y2={y2}
                          stroke={pal.primary}
                          strokeWidth={sw}
                          strokeOpacity={bp.strokeOpacity}
                          strokeLinecap={bp.linecap}
                          strokeDasharray={dashAttr}
                          pathLength={dashed ? undefined : 1}
                          vectorEffect="non-scaling-stroke"
                          filter={bp.filter}
                          className={animClass}
                          style={delayStyle}
                        />
                        {bp.coreSheenWidth !== null && !dashed && (
                          <line
                            x1={x1}
                            y1={y1}
                            x2={x2}
                            y2={y2}
                            stroke={pal.bright}
                            strokeWidth={bp.coreSheenWidth}
                            strokeOpacity={bp.coreSheenOpacity}
                            strokeLinecap={bp.linecap}
                            pathLength={1}
                            vectorEffect="non-scaling-stroke"
                            className={animClass}
                            style={delayStyle}
                          />
                        )}
                      </g>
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
                      <g key={key} className={bp.groupClassName}>
                        <path
                          d={geom.pathD}
                          fill="none"
                          stroke={pal.primary}
                          strokeWidth={sw}
                          strokeOpacity={bp.strokeOpacity}
                          strokeLinecap={bp.linecap}
                          strokeDasharray={dashAttr}
                          pathLength={dashed ? undefined : 1}
                          vectorEffect="non-scaling-stroke"
                          filter={bp.filter}
                          className={animClass}
                          style={delayStyle}
                        />
                        {bp.coreSheenWidth !== null && !dashed && (
                          <path
                            d={geom.pathD}
                            fill="none"
                            stroke={pal.bright}
                            strokeWidth={bp.coreSheenWidth}
                            strokeOpacity={bp.coreSheenOpacity}
                            strokeLinecap={bp.linecap}
                            pathLength={1}
                            vectorEffect="non-scaling-stroke"
                            className={animClass}
                            style={delayStyle}
                          />
                        )}
                        <polygon
                          points={geom.headPoints}
                          fill={brush === "neon" ? pal.bright : pal.primary}
                          fillOpacity={bp.strokeOpacity}
                          stroke={pal.primary}
                          strokeWidth={1}
                          vectorEffect="non-scaling-stroke"
                          filter={bp.filter}
                          className="visual-draw-arrowhead"
                          style={headDelayStyle}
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
                    const rx = clamp(shape.x, 0, 1000);
                    const ry = clamp(shape.y, 0, 1000);
                    const rw = clamp(shape.width, 4, 1000);
                    const rh = clamp(shape.height, 4, 1000);
                    return (
                      <g key={key} className={bp.groupClassName}>
                        <rect
                          x={rx}
                          y={ry}
                          width={rw}
                          height={rh}
                          rx={rxNorm}
                          ry={ryNorm}
                          fill={fillColor}
                          stroke={pal.primary}
                          strokeWidth={sw}
                          strokeOpacity={bp.strokeOpacity}
                          strokeDasharray={dashAttr}
                          pathLength={dashed ? undefined : 1}
                          vectorEffect="non-scaling-stroke"
                          filter={bp.filter}
                          className={animClass}
                          style={delayStyle}
                        />
                        {bp.coreSheenWidth !== null && !dashed && (
                          <rect
                            x={rx}
                            y={ry}
                            width={rw}
                            height={rh}
                            rx={rxNorm}
                            ry={ryNorm}
                            fill="none"
                            stroke={pal.bright}
                            strokeWidth={bp.coreSheenWidth}
                            strokeOpacity={bp.coreSheenOpacity}
                            pathLength={1}
                            vectorEffect="non-scaling-stroke"
                            className={animClass}
                            style={delayStyle}
                          />
                        )}
                      </g>
                    );
                  }

                  if (shape.type === "circle" && shape.x != null && shape.y != null) {
                    const { rx, ry } = resolveCircleRadiiNorm(shape, vw, vh);
                    const cx = clamp(shape.x, 0, 1000);
                    const cy = clamp(shape.y, 0, 1000);
                    return (
                      <g key={key} className={bp.groupClassName}>
                        <ellipse
                          cx={cx}
                          cy={cy}
                          rx={rx}
                          ry={ry}
                          fill={fillColor}
                          stroke={pal.primary}
                          strokeWidth={sw}
                          strokeOpacity={bp.strokeOpacity}
                          strokeDasharray={dashAttr}
                          pathLength={dashed ? undefined : 1}
                          vectorEffect="non-scaling-stroke"
                          filter={bp.filter}
                          className={animClass}
                          style={delayStyle}
                        />
                        {bp.coreSheenWidth !== null && !dashed && (
                          <ellipse
                            cx={cx}
                            cy={cy}
                            rx={rx}
                            ry={ry}
                            fill="none"
                            stroke={pal.bright}
                            strokeWidth={bp.coreSheenWidth}
                            strokeOpacity={bp.coreSheenOpacity}
                            pathLength={1}
                            vectorEffect="non-scaling-stroke"
                            className={animClass}
                            style={delayStyle}
                          />
                        )}
                      </g>
                    );
                  }

                  if (shape.type === "svg_path" && shape.d) {
                    return (
                      <g key={key} className={bp.groupClassName}>
                        <path
                          d={shape.d}
                          fill={fillColor}
                          stroke={pal.primary}
                          strokeWidth={sw}
                          strokeOpacity={bp.strokeOpacity}
                          strokeLinecap={bp.linecap}
                          strokeLinejoin={bp.linejoin}
                          strokeDasharray={dashAttr}
                          pathLength={dashed ? undefined : 1}
                          vectorEffect="non-scaling-stroke"
                          filter={bp.filter}
                          className={animClass}
                          style={delayStyle}
                        />
                        {bp.coreSheenWidth !== null && !dashed && (
                          <path
                            d={shape.d}
                            fill="none"
                            stroke={pal.bright}
                            strokeWidth={bp.coreSheenWidth}
                            strokeOpacity={bp.coreSheenOpacity}
                            strokeLinecap={bp.linecap}
                            strokeLinejoin={bp.linejoin}
                            pathLength={1}
                            vectorEffect="non-scaling-stroke"
                            className={animClass}
                            style={delayStyle}
                          />
                        )}
                      </g>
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
          animationDelay: `${item.delayMs}ms`,
          "--v-accent": item.palette.primary,
          "--v-accent-rgb": item.palette.rgb,
          "--v-accent-soft": item.palette.soft,
          "--v-accent-bright": item.palette.bright,
        } as React.CSSProperties;

        if (item.kind === "text" && !item.badge) {
          const darkInk = isDarkRgb(item.palette.rgb);
          return (
            <div
              key={item.key}
              className={`visual-draw-text-bare${darkInk ? " visual-draw-text-bare-dark" : ""}`}
              style={styleVars}
            >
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

      {/* Layer 2.5: First-Class Multi-Line Native-DPI On-Screen Text Boxes */}
      {textBoxItems.map((box) => (
        <VisualTextBoxItem
          key={box.key}
          box={box}
          vw={vw}
          vh={vh}
          onDismissBox={handleDismissTextBox}
          onHoverInteractive={setHoveredInteractive}
        />
      ))}

      {/* Layer 3: Compact Top-Right Hover-Interactive 'Clear ×' Pill for Draw / Fullscreen Projection */}
      {hasCanvasOverlay && cardsByPosition.top_right.length === 0 && (
        <button
          type="button"
          className="visual-draw-clear-pill"
          aria-label="Clear screen drawings and projections"
          style={
            {
              "--v-accent": clearPillPalette.primary,
              "--v-accent-rgb": clearPillPalette.rgb,
              "--v-accent-soft": clearPillPalette.soft,
            } as React.CSSProperties
          }
          onMouseEnter={() => setHoveredInteractive(true)}
          onMouseLeave={() => setHoveredInteractive(false)}
          onClick={clearCanvasOverlays}
        >
          {isLatestProjection ? (
            <Sparkles size={12} />
          ) : isLatestOnlyTextBoxes ? (
            <FileText size={12} />
          ) : (
            <Pencil size={12} />
          )}
          <span className="visual-draw-clear-title">{clearPillLabel}</span>
          {clearPillModel && <span className="visual-model-badge">{clearPillModel}</span>}
          <span className="visual-draw-clear-sep">·</span>
          <span>Clear</span>
          <X size={13} />
        </button>
      )}

      {/* Layer 4: Floating Self-Made Custom Projection Cards (mode === "card") */}
      {ALL_POSITIONS.map((pos) => {
        const stack = cardsByPosition[pos];
        if (!stack || stack.length === 0) return null;
        return (
          <div key={pos} className={`visual-anchor-stack visual-pos-${pos}`}>
            {stack.map((entry) => (
              <VisualProjectCard
                key={entry.id}
                entry={entry}
                themeFinish={themeFinish}
                onDismiss={dismissOverlay}
                onHoverInteractive={setHoveredInteractive}
              />
            ))}
          </div>
        );
      })}
    </div>
  );
};

interface VisualTextBoxItemProps {
  box: VisualTextBoxDescriptor;
  vw: number;
  vh: number;
  onDismissBox: (entryId: string, boxKey: string) => void;
  onHoverInteractive: (interactive: boolean) => void;
}

const VisualTextBoxItem: React.FC<VisualTextBoxItemProps> = ({
  box,
  vw,
  vh,
  onDismissBox,
  onHoverInteractive,
}) => {
  const [draftText, setDraftText] = useState<string>(box.text);
  const [isEditing, setIsEditing] = useState<boolean>(false);
  const [copied, setCopied] = useState<boolean>(false);
  const hoverRef = useRef<boolean>(false);
  const textareaRef = useRef<HTMLTextAreaElement | null>(null);
  const copyTimerRef = useRef<number | undefined>(undefined);

  useEffect(() => {
    setDraftText(box.text);
  }, [box.text]);

  useEffect(() => {
    return () => {
      if (copyTimerRef.current) {
        window.clearTimeout(copyTimerRef.current);
      }
    };
  }, []);

  useEffect(() => {
    if (!isEditing) return;
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = "auto";
    el.style.height = `${el.scrollHeight}px`;
  }, [isEditing, draftText, box.size]);

  const rawLeft = (box.xNorm / 1000) * vw;
  const rawTop = (box.yNorm / 1000) * vh;
  const boxWidthPx = clamp((box.widthNorm / 1000) * vw, 110, Math.max(140, vw - 24));
  const leftPx = clamp(rawLeft, 12, Math.max(12, vw - boxWidthPx - 12));
  const topPx = clamp(rawTop, 12, Math.max(12, vh - 48));
  const minHeightPx =
    box.heightNorm != null
      ? clamp((box.heightNorm / 1000) * vh, 28, Math.max(60, vh - topPx - 16))
      : undefined;

  const darkAccent = isDarkRgb(box.palette.rgb);

  let inkColor = "#F4F7FB";
  let titleColor = darkAccent ? "#E2E8F0" : box.palette.primary;
  let useDarkInkHalo = false;

  if (box.boxStyle === "paper") {
    inkColor = box.isExplicitColor && darkAccent ? box.palette.primary : "#0F172A";
    titleColor = box.isExplicitColor && darkAccent ? box.palette.primary : "#1E3A8A";
    useDarkInkHalo = true;
  } else if (box.boxStyle === "sticky") {
    inkColor = box.isExplicitColor && darkAccent ? box.palette.primary : "#1F2937";
    titleColor = "#92400E";
    useDarkInkHalo = true;
  } else if (box.boxStyle === "transparent") {
    inkColor = box.isExplicitColor ? box.palette.primary : box.palette.bright;
    titleColor = box.palette.primary;
    useDarkInkHalo = isDarkRgb(hexToRgbString(inkColor));
  } else if (box.boxStyle === "outline") {
    inkColor = darkAccent ? box.palette.primary : "#F8FAFC";
    titleColor = box.palette.primary;
    useDarkInkHalo = darkAccent;
  }

  const handleCopy = (e: React.MouseEvent) => {
    e.stopPropagation();
    void navigator.clipboard?.writeText(draftText).catch(() => {});
    setCopied(true);
    if (copyTimerRef.current) window.clearTimeout(copyTimerRef.current);
    copyTimerRef.current = window.setTimeout(() => setCopied(false), 1400);
  };

  const handleDismiss = (e: React.MouseEvent) => {
    e.stopPropagation();
    hoverRef.current = false;
    setIsEditing(false);
    onDismissBox(box.entryId, box.key);
  };

  const enterEdit = () => {
    if (!box.editable || isEditing) return;
    setIsEditing(true);
    onHoverInteractive(true);
    window.requestAnimationFrame(() => {
      const el = textareaRef.current;
      if (el) {
        el.focus();
        const len = el.value.length;
        el.setSelectionRange(len, len);
      }
    });
  };

  const styleVars = {
    left: `${leftPx}px`,
    top: `${topPx}px`,
    width: `${boxWidthPx}px`,
    minHeight: minHeightPx != null ? `${minHeightPx}px` : undefined,
    borderRadius: `${box.cornerRadius}px`,
    fontSize: `${box.size}px`,
    textAlign: box.align,
    animationDelay: `${box.delayMs}ms`,
    "--v-accent": box.palette.primary,
    "--v-accent-rgb": box.palette.rgb,
    "--v-accent-soft": box.palette.soft,
    "--v-accent-bright": box.palette.bright,
    "--tb-ink": inkColor,
    "--tb-title": titleColor,
  } as React.CSSProperties;

  return (
    <div
      className={[
        "visual-textbox",
        `visual-textbox-style-${box.boxStyle}`,
        box.editable ? "visual-textbox-editable" : "",
        isEditing ? "visual-textbox-editing" : "",
        useDarkInkHalo ? "visual-textbox-ink-dark" : "",
      ]
        .filter(Boolean)
        .join(" ")}
      style={styleVars}
      onMouseEnter={
        box.editable
          ? () => {
              hoverRef.current = true;
              onHoverInteractive(true);
            }
          : undefined
      }
      onMouseLeave={
        box.editable
          ? () => {
              hoverRef.current = false;
              if (!isEditing) {
                onHoverInteractive(false);
              }
            }
          : undefined
      }
    >
      {box.editable && (
        <div className="visual-textbox-toolbar" role="toolbar" aria-label="Text box actions">
          <button
            type="button"
            className={`visual-textbox-tool-btn${copied ? " copied" : ""}`}
            title="Copy text"
            aria-label="Copy text box content"
            onClick={handleCopy}
          >
            {copied ? (
              <>
                <Check size={11} />
                <span>Copied</span>
              </>
            ) : (
              <Copy size={11} />
            )}
          </button>
          <button
            type="button"
            className="visual-textbox-tool-btn"
            title="Dismiss text box"
            aria-label="Dismiss text box"
            onClick={handleDismiss}
          >
            <X size={11} />
          </button>
        </div>
      )}

      {box.title && <div className="visual-textbox-title">{box.title}</div>}

      {isEditing ? (
        <textarea
          ref={textareaRef}
          className="visual-textbox-editor"
          value={draftText}
          rows={1}
          spellCheck={false}
          onChange={(e) => setDraftText(e.target.value)}
          onBlur={() => {
            setIsEditing(false);
            if (!hoverRef.current) {
              onHoverInteractive(false);
            }
          }}
          onKeyDown={(e) => {
            if (e.key === "Escape") {
              e.currentTarget.blur();
            }
          }}
        />
      ) : (
        <div
          className="visual-textbox-body"
          title={box.editable ? "Click to edit text" : undefined}
          onClick={enterEdit}
        >
          {draftText}
        </div>
      )}
    </div>
  );
};

interface VisualProjectCardProps {
  entry: VisualOverlayEntry;
  themeFinish: StarkFinish;
  onDismiss: (id: string) => void;
  onHoverInteractive: (interactive: boolean) => void;
}

const VisualProjectCard: React.FC<VisualProjectCardProps> = ({
  entry,
  themeFinish,
  onDismiss,
  onHoverInteractive,
}) => {
  const pal = resolveAccentPalette(entry.accent_color, themeFinish);
  const isInteractiveCard = entry.interactive !== false;
  const cardWidth = clamp(entry.card_width ?? 480, 260, 960);
  const cardHeight = clamp(entry.card_height ?? 400, 140, 760);
  const modelBadge = formatModelBadge(entry.model_used);

  const cardSrcDoc = useMemo(() => {
    if (!entry.html) return "";
    return wrapCardHtml(entry.html, pal.primary);
  }, [entry.html, pal.primary]);

  const remainingSec = useMemo(() => {
    const dur = entry.duration_sec ?? 0;
    if (!dur || dur <= 0) return 0;
    if (entry.expires_at_ms) {
      const rem = (entry.expires_at_ms - Date.now()) / 1000;
      return Math.max(0.2, Math.min(dur, rem));
    }
    return dur;
  }, [entry.duration_sec, entry.expires_at_ms]);

  return (
    <div
      className={`visual-hud-card visual-hud-card-custom${
        isInteractiveCard ? " visual-hud-card-interactive" : ""
      }`}
      style={
        {
          width: `${cardWidth}px`,
          "--v-accent": pal.primary,
          "--v-accent-rgb": pal.rgb,
          "--v-accent-soft": pal.soft,
          "--v-accent-bright": pal.bright,
        } as React.CSSProperties
      }
      onMouseEnter={isInteractiveCard ? () => onHoverInteractive(true) : undefined}
      onMouseLeave={isInteractiveCard ? () => onHoverInteractive(false) : undefined}
    >
      <div className="visual-card-header">
        <div className="visual-card-heading">
          <div className="visual-card-kicker">
            <span className="visual-badge-dot" />
            <span>J.A.R.V.I.S. · PROJECTION</span>
            {modelBadge && <span className="visual-model-badge">{modelBadge}</span>}
          </div>
          {entry.title && <div className="visual-card-title">{entry.title}</div>}
          {entry.subtitle && <div className="visual-card-subtitle">{entry.subtitle}</div>}
        </div>
        <button
          type="button"
          className="visual-close-btn"
          aria-label="Dismiss visual projection"
          onMouseEnter={!isInteractiveCard ? () => onHoverInteractive(true) : undefined}
          onMouseLeave={!isInteractiveCard ? () => onHoverInteractive(false) : undefined}
          onClick={() => onDismiss(entry.id)}
        >
          <X size={14} />
        </button>
      </div>

      {cardSrcDoc && (
        <div className="visual-custom-frame-wrap">
          <iframe
            sandbox="allow-scripts"
            title={entry.title || "J.A.R.V.I.S. Visual Projection"}
            srcDoc={cardSrcDoc}
            className="visual-custom-iframe"
            style={{
              width: "100%",
              height: `${cardHeight}px`,
              border: "none",
              background: "transparent",
            }}
          />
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
