import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  Check,
  Copy,
  FileText,
  PictureInPicture2,
  Pencil,
  Pin,
  PinOff,
  Redo2,
  Sparkles,
  Undo2,
  X,
} from "lucide-react";
import { resolveFinish, StarkFinish } from "../theme/starkTheme";
import {
  ArrowHeadStyle,
  DrawBrush,
  DrawShape,
  FillGradientSpec,
  ImageCanvasMeta,
  TextBoxAlign,
  TextBoxStyle,
  VisualAccentColor,
  VisualOverlayEntry,
  VisualPosition,
} from "../types";

const BASE = window.jarvisDesktop?.backendBaseUrl || "http://127.0.0.1:8765";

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
  pencil: 3.5,
  airbrush: 24,
  calligraphy: 9,
  eraser: 18,
};

const WHITEBOARD_SWATCHES = ["#F0B44C", "#38BDF8", "#F87171", "#34D399", "#FDE047", "#F472B6", "#FFFFFF", "#0F172A"];
const WHITEBOARD_BRUSHES: { key: DrawBrush; label: string }[] = [
  { key: "marker", label: "Marker" },
  { key: "pen", label: "Pen" },
  { key: "highlighter", label: "Hi-Lite" },
  { key: "neon", label: "Neon" },
  { key: "pencil", label: "Pencil" },
  { key: "airbrush", label: "Air" },
  { key: "calligraphy", label: "Callig." },
  { key: "eraser", label: "Erase" },
];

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
      return { primary: "#F0B44C", rgb: "240, 180, 76", soft: "rgba(240, 180, 76, 0.14)", bright: "#FFF3D6" };
    case "cyan":
      return { primary: "#38BDF8", rgb: "56, 189, 248", soft: "rgba(56, 189, 248, 0.15)", bright: "#E0F2FE" };
    case "emerald":
      return { primary: "#34D399", rgb: "52, 211, 153", soft: "rgba(52, 211, 153, 0.15)", bright: "#D1FAE5" };
    case "red":
      return { primary: "#F87171", rgb: "248, 113, 113", soft: "rgba(248, 113, 113, 0.16)", bright: "#FEE2E2" };
    case "yellow":
      return { primary: "#FDE047", rgb: "253, 224, 71", soft: "rgba(253, 224, 71, 0.18)", bright: "#FEF9C3" };
    case "pink":
      return { primary: "#F472B6", rgb: "244, 114, 182", soft: "rgba(244, 114, 182, 0.16)", bright: "#FCE7F3" };
    case "white":
      return { primary: "#F4F4F5", rgb: "244, 244, 245", soft: "rgba(244, 244, 245, 0.14)", bright: "#FFFFFF" };
    case "black":
      return { primary: "#0F172A", rgb: "15, 23, 42", soft: "rgba(15, 23, 42, 0.14)", bright: "#0F172A" };
    case "navy":
      return { primary: "#1E3A8A", rgb: "30, 58, 138", soft: "rgba(30, 58, 138, 0.14)", bright: "#1E3A8A" };
    case "blue":
      return { primary: "#2563EB", rgb: "37, 99, 235", soft: "rgba(37, 99, 235, 0.15)", bright: "#93C5FD" };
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
    case "pencil":
      return "pencil";
    case "airbrush":
      return "airbrush";
    case "calligraphy":
      return "calligraphy";
    case "eraser":
      return "eraser";
    default:
      return "marker";
  }
}

function normalizeGradient(
  raw: DrawShape["fill_gradient"],
  themeFinish: StarkFinish
): { from: string; to: string; type: "linear" | "radial"; angle: number } | null {
  if (!raw) return null;
  if (Array.isArray(raw) && raw.length >= 2) {
    return {
      from: resolveAccentPalette(raw[0], themeFinish).primary,
      to: resolveAccentPalette(raw[1], themeFinish).primary,
      type: "linear",
      angle: 45,
    };
  }
  const obj = raw as FillGradientSpec;
  if (obj.from && obj.to) {
    return {
      from: resolveAccentPalette(obj.from, themeFinish).primary,
      to: resolveAccentPalette(obj.to, themeFinish).primary,
      type: obj.type === "radial" ? "radial" : "linear",
      angle: typeof obj.angle === "number" ? obj.angle : 45,
    };
  }
  return null;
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
  *, *::before, *::after { box-sizing: border-box; }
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
  *, *::before, *::after { box-sizing: border-box; }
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
  table { width: 100%; border-collapse: collapse; font-size: 12.2px; border-radius: 10px; overflow: hidden; }
  th, td { padding: 7px 9px; text-align: left; border-bottom: 1px solid var(--border); }
  th { color: var(--accent); font-size: 10.8px; text-transform: uppercase; letter-spacing: 0.08em; background: rgba(${accentRgb}, 0.08); }
  tr:last-child td { border-bottom: none; }
  code, pre { font-family: ui-monospace, "Cascadia Mono", "Consolas", monospace; font-size: 11.8px; background: rgba(255, 255, 255, 0.06); border: 1px solid var(--border); border-radius: 7px; }
  code { padding: 1px 5px; }
  pre { padding: 10px 12px; overflow-x: auto; margin: 6px 0; }
  button, select, input[type="text"], input[type="number"] { font: inherit; color: var(--text); background: rgba(255, 255, 255, 0.07); border: 1px solid var(--border); border-radius: 8px; padding: 5px 10px; outline: none; }
  button { cursor: pointer; transition: background 0.14s, border-color 0.14s; }
  button:hover { background: var(--accent-soft); border-color: var(--accent); }
  input[type="range"] { accent-color: var(--accent); cursor: pointer; }
  hr { border: none; border-top: 1px solid var(--border); margin: 10px 0; }
</style>
${extraHeadStyles}
</head>
<body>
${bodyContent}
</body>
</html>`;
}

function chaikinSmoothNorm(points: [number, number][], closed: boolean): [number, number][] {
  if (points.length < 3) return points;
  let cur = points;
  for (let pass = 0; pass < 2; pass++) {
    const nxt: [number, number][] = [];
    const n = cur.length;
    if (closed) {
      for (let i = 0; i < n; i++) {
        const p0 = cur[i];
        const p1 = cur[(i + 1) % n];
        nxt.push([0.75 * p0[0] + 0.25 * p1[0], 0.75 * p0[1] + 0.25 * p1[1]]);
        nxt.push([0.25 * p0[0] + 0.75 * p1[0], 0.25 * p0[1] + 0.75 * p1[1]]);
      }
    } else {
      nxt.push(cur[0]);
      for (let i = 0; i < n - 1; i++) {
        const p0 = cur[i];
        const p1 = cur[i + 1];
        nxt.push([0.75 * p0[0] + 0.25 * p1[0], 0.75 * p0[1] + 0.25 * p1[1]]);
        nxt.push([0.25 * p0[0] + 0.75 * p1[0], 0.25 * p0[1] + 0.75 * p1[1]]);
      }
      nxt.push(cur[n - 1]);
    }
    cur = nxt;
  }
  return cur;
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

function buildTaperedRibbonSvgPath(
  points: [number, number][],
  strokeWidthPx: number,
  smooth: boolean,
  vw: number,
  vh: number,
  calligraphyAngleDeg?: number
): string {
  if (!points || points.length < 3) return "";
  const safeVw = Math.max(320, vw);
  const safeVh = Math.max(240, vh);
  const normPts = smooth ? chaikinSmoothNorm(points, false) : points;
  const pxPts: [number, number][] = [];
  for (const [nx, ny] of normPts) {
    const px = (clamp(nx, 0, 1000) / 1000) * safeVw;
    const py = (clamp(ny, 0, 1000) / 1000) * safeVh;
    if (pxPts.length === 0 || Math.hypot(px - pxPts[pxPts.length - 1][0], py - pxPts[pxPts.length - 1][1]) >= 0.8) {
      pxPts.push([px, py]);
    }
  }
  if (pxPts.length < 3) return "";

  const cum: number[] = [0];
  for (let i = 1; i < pxPts.length; i++) {
    cum.push(cum[i - 1] + Math.hypot(pxPts[i][0] - pxPts[i - 1][0], pxPts[i][1] - pxPts[i - 1][1]));
  }
  const total = cum[cum.length - 1];
  if (total < 1) return "";

  const halfBase = Math.max(0.8, strokeWidthPx / 2);
  const nibRad = calligraphyAngleDeg != null ? (calligraphyAngleDeg * Math.PI) / 180 : null;
  const leftSide: [number, number][] = [];
  const rightSide: [number, number][] = [];

  for (let i = 0; i < pxPts.length; i++) {
    const [px, py] = pxPts[i];
    const tx =
      i === 0
        ? pxPts[1][0] - px
        : i === pxPts.length - 1
        ? px - pxPts[i - 1][0]
        : pxPts[i + 1][0] - pxPts[i - 1][0];
    const ty =
      i === 0
        ? pxPts[1][1] - py
        : i === pxPts.length - 1
        ? py - pxPts[i - 1][1]
        : pxPts[i + 1][1] - pxPts[i - 1][1];
    const mag = Math.hypot(tx, ty) || 1;
    const ux = tx / mag;
    const uy = ty / mag;
    const nx = -uy;
    const ny = ux;

    const u = cum[i] / total;
    let taper = 1.0;
    if (u < 0.12) {
      const s = u / 0.12;
      taper = 0.22 + 0.78 * (s * s * (3 - 2 * s));
    } else if (u > 0.88) {
      const s = (1 - u) / 0.12;
      taper = 0.22 + 0.78 * (s * s * (3 - 2 * s));
    }
    const nibMul = nibRad != null ? 0.28 + 1.02 * Math.abs(Math.sin(Math.atan2(uy, ux) - nibRad)) : 1.0;
    const r = Math.max(0.6, halfBase * taper * nibMul);
    leftSide.push([((px + nx * r) / safeVw) * 1000, ((py + ny * r) / safeVh) * 1000]);
    rightSide.push([((px - nx * r) / safeVw) * 1000, ((py - ny * r) / safeVh) * 1000]);
  }

  const ring = [...leftSide, ...rightSide.reverse()];
  return (
    ring
      .map(([x, y], i) => `${i === 0 ? "M" : "L"} ${x.toFixed(2)} ${y.toFixed(2)}`)
      .join(" ") + " Z"
  );
}

function computeArrowGeometry(
  from: [number, number],
  to: [number, number],
  curve: number,
  strokeWidth: number,
  vw: number,
  vh: number,
  headStyle: ArrowHeadStyle = "single"
): {
  pathD: string;
  headPoints: string;
  startHeadPoints: string;
  midPoint: [number, number];
  dotRadii: [number, number];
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

  const startTanX = Math.abs(bend) > 0.001 ? startPxX - ctrlPxX : startPxX - endPxX;
  const startTanY = Math.abs(bend) > 0.001 ? startPxY - ctrlPxY : startPxY - endPxY;
  const startAng = Math.atan2(startTanY, startTanX);

  const headLenPx = clamp(14 + strokeWidth * 1.4, 14, 34);
  const spread = 0.43;

  const toNormX = (px: number) => (px / safeVw) * 1000;
  const toNormY = (py: number) => (py / safeVh) * 1000;

  const makeTri = (tipPxX: number, tipPxY: number, a: number) => {
    const w1x = tipPxX - headLenPx * Math.cos(a - spread);
    const w1y = tipPxY - headLenPx * Math.sin(a - spread);
    const w2x = tipPxX - headLenPx * Math.cos(a + spread);
    const w2y = tipPxY - headLenPx * Math.sin(a + spread);
    return `${toNormX(tipPxX).toFixed(2)},${toNormY(tipPxY).toFixed(2)} ${toNormX(w1x).toFixed(2)},${toNormY(w1y).toFixed(2)} ${toNormX(w2x).toFixed(2)},${toNormY(w2y).toFixed(2)}`;
  };

  const trimEnd = headStyle === "dot" ? 0 : headLenPx * 0.62;
  const trimStart = headStyle === "double" ? headLenPx * 0.62 : 0;

  const sxStart = toNormX(startPxX - trimStart * Math.cos(startAng));
  const syStart = toNormY(startPxY - trimStart * Math.sin(startAng));
  const sxEnd = toNormX(endPxX - trimEnd * Math.cos(ang));
  const syEnd = toNormY(endPxY - trimEnd * Math.sin(ang));

  const pathD =
    Math.abs(bend) > 0.001
      ? `M ${sxStart.toFixed(2)} ${syStart.toFixed(2)} Q ${ctrlX.toFixed(2)} ${ctrlY.toFixed(2)} ${sxEnd.toFixed(2)} ${syEnd.toFixed(2)}`
      : `M ${sxStart.toFixed(2)} ${syStart.toFixed(2)} L ${sxEnd.toFixed(2)} ${syEnd.toFixed(2)}`;

  const dotR = clamp(5 + strokeWidth * 0.6, 5, 16);
  const midX = 0.25 * x1 + 0.5 * ctrlX + 0.25 * x2;
  const midY = 0.25 * y1 + 0.5 * ctrlY + 0.25 * y2;

  return {
    pathD,
    headPoints: makeTri(endPxX, endPxY, ang),
    startHeadPoints: makeTri(startPxX, startPxY, startAng),
    midPoint: [clamp(midX, 20, 980), clamp(midY, 20, 980)],
    dotRadii: [(dotR / safeVw) * 1000, (dotR / safeVh) * 1000],
  };
}

function buildBracketSvgPath(
  from: [number, number],
  to: [number, number],
  style: string,
  side: string,
  vw: number,
  vh: number
): { pathD: string; tipNorm: [number, number] } {
  const safeVw = Math.max(320, vw);
  const safeVh = Math.max(240, vh);
  const x1 = (clamp(from[0], 0, 1000) / 1000) * safeVw;
  const y1 = (clamp(from[1], 0, 1000) / 1000) * safeVh;
  const x2 = (clamp(to[0], 0, 1000) / 1000) * safeVw;
  const y2 = (clamp(to[1], 0, 1000) / 1000) * safeVh;
  const dx = x2 - x1;
  const dy = y2 - y1;
  const seg = Math.hypot(dx, dy) || 1;
  const ux = dx / seg;
  const uy = dy / seg;

  const nx1 = -uy;
  const ny1 = ux;
  const nx2 = uy;
  const ny2 = -ux;
  let nx = nx1;
  let ny = ny1;
  if (side === "left") {
    if (nx2 < nx1) { nx = nx2; ny = ny2; }
  } else if (side === "right") {
    if (nx2 > nx1) { nx = nx2; ny = ny2; }
  } else if (side === "top") {
    if (ny2 < ny1) { nx = nx2; ny = ny2; }
  } else {
    if (ny2 > ny1) { nx = nx2; ny = ny2; }
  }

  const d = clamp(seg * 0.14, 14, 34);
  const toN = (px: number, py: number) => `${((px / safeVw) * 1000).toFixed(2)} ${((py / safeVh) * 1000).toFixed(2)}`;
  const mx = (x1 + x2) / 2;
  const my = (y1 + y2) / 2;
  const tipX = mx + nx * d;
  const tipY = my + ny * d;
  const tipNorm: [number, number] = [
    clamp(((mx + nx * (d * 1.35)) / safeVw) * 1000, 30, 970),
    clamp(((my + ny * (d * 1.35)) / safeVh) * 1000, 24, 976),
  ];

  if (style === "square") {
    const hd = d * 0.72;
    return {
      pathD: `M ${toN(x1, y1)} L ${toN(x1 + nx * hd, y1 + ny * hd)} L ${toN(x2 + nx * hd, y2 + ny * hd)} L ${toN(x2, y2)}`,
      tipNorm,
    };
  }

  const hd = d * 0.52;
  const pA = [x1 + ux * (seg * 0.15) + nx * hd, y1 + uy * (seg * 0.15) + ny * hd];
  const pB = [x1 + ux * (seg * 0.44) + nx * hd, y1 + uy * (seg * 0.44) + ny * hd];
  const pC = [x1 + ux * (seg * 0.56) + nx * hd, y1 + uy * (seg * 0.56) + ny * hd];
  const pD = [x1 + ux * (seg * 0.85) + nx * hd, y1 + uy * (seg * 0.85) + ny * hd];
  const pathD = [
    `M ${toN(x1, y1)}`,
    `Q ${toN(x1 + nx * hd, y1 + ny * hd)} ${toN(pA[0], pA[1])}`,
    `L ${toN(pB[0], pB[1])}`,
    `Q ${toN(mx + nx * hd, my + ny * hd)} ${toN(tipX, tipY)}`,
    `Q ${toN(mx + nx * hd, my + ny * hd)} ${toN(pC[0], pC[1])}`,
    `L ${toN(pD[0], pD[1])}`,
    `Q ${toN(x2 + nx * hd, y2 + ny * hd)} ${toN(x2, y2)}`,
  ].join(" ");
  return { pathD, tipNorm };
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
    return { rx: clamp(shape.rx ?? 45, 4, 500), ry: clamp(shape.ry ?? 45, 4, 500) };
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

function getShapeRotationCenter(shape: DrawShape): [number, number] {
  if (shape.type === "rect" || shape.type === "callout") {
    return [(shape.x ?? 500) + (shape.width ?? 160) / 2, (shape.y ?? 500) + (shape.height ?? 90) / 2];
  }
  if (shape.from && shape.to) {
    return [(shape.from[0] + shape.to[0]) / 2, (shape.from[1] + shape.to[1]) / 2];
  }
  if (Array.isArray(shape.points) && shape.points.length > 0) {
    const sx = shape.points.reduce((a, p) => a + p[0], 0);
    const sy = shape.points.reduce((a, p) => a + p[1], 0);
    return [sx / shape.points.length, sy / shape.points.length];
  }
  return [shape.x ?? 500, shape.y ?? 500];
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

function getBrushRenderProps(brush: DrawBrush, sw: number, hasShadow: boolean): BrushRenderProps {
  const shadowFallback = hasShadow ? "url(#jarvis-drop-shadow)" : undefined;
  switch (brush) {
    case "highlighter":
      return {
        linecap: "square",
        linejoin: "bevel",
        strokeOpacity: 0.36,
        filter: shadowFallback,
        groupClassName: "visual-brush-highlighter",
        coreSheenWidth: null,
        coreSheenOpacity: 0,
      };
    case "pen":
      return {
        linecap: "round",
        linejoin: "round",
        strokeOpacity: 0.96,
        filter: hasShadow ? "url(#jarvis-drop-shadow)" : "url(#jarvis-pen-shadow)",
        groupClassName: "visual-brush-pen",
        coreSheenWidth: null,
        coreSheenOpacity: 0,
      };
    case "pencil":
      return {
        linecap: "round",
        linejoin: "round",
        strokeOpacity: 0.86,
        filter: "url(#jarvis-pencil-grain)",
        groupClassName: "visual-brush-pencil",
        coreSheenWidth: null,
        coreSheenOpacity: 0,
      };
    case "airbrush":
      return {
        linecap: "round",
        linejoin: "round",
        strokeOpacity: 0.62,
        filter: "url(#jarvis-airbrush-soft)",
        groupClassName: "visual-brush-airbrush",
        coreSheenWidth: null,
        coreSheenOpacity: 0,
      };
    case "calligraphy":
      return {
        linecap: "round",
        linejoin: "round",
        strokeOpacity: 0.96,
        filter: hasShadow ? "url(#jarvis-drop-shadow)" : "url(#jarvis-pen-shadow)",
        groupClassName: "visual-brush-calligraphy",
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
      return {
        linecap: "round",
        linejoin: "round",
        strokeOpacity: 0.9,
        filter: hasShadow ? "url(#jarvis-drop-shadow)" : "url(#jarvis-marker-glow)",
        groupClassName: "visual-brush-marker",
        coreSheenWidth: Math.max(1.5, sw * 0.32),
        coreSheenOpacity: 0.28,
      };
  }
}

interface DrawHtmlOverlayItem {
  key: string;
  kind: "text" | "label" | "callout_text";
  xNorm: number;
  yNorm: number;
  widthNorm?: number;
  heightNorm?: number;
  text: string;
  size: number;
  badge: boolean;
  delayMs: number;
  opacity?: number;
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
  const [wsInitialized, setWsInitialized] = useState<boolean>(false);
  const [canUndo, setCanUndo] = useState<boolean>(false);
  const [canRedo, setCanRedo] = useState<boolean>(false);
  const [dismissedBoxKeys, setDismissedBoxKeys] = useState<Set<string>>(() => new Set());
  const [themeKey, setThemeKey] = useState<string>("JARVIS_AMBER");
  const [hoveredInteractive, setHoveredInteractive] = useState<boolean>(false);
  const [whiteboardMode, setWhiteboardMode] = useState<boolean>(false);
  const [wbColor, setWbColor] = useState<string>("#F0B44C");
  const [wbBrush, setWbBrush] = useState<DrawBrush>("marker");
  const [liveStrokePts, setLiveStrokePts] = useState<[number, number][]>([]);
  const [viewport, setViewport] = useState<{ w: number; h: number }>({
    w: window.innerWidth || 1920,
    h: window.innerHeight || 1080,
  });

  const wsRef = useRef<WebSocket | null>(null);
  const wbDrawingRef = useRef<boolean>(false);
  const wbPtsRef = useRef<[number, number][]>([]);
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
      setViewport({ w: window.innerWidth || 1920, h: window.innerHeight || 1080 });
    };
    const onReleaseHover = () => setHoveredInteractive(false);
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape" && whiteboardMode) {
        setWhiteboardMode(false);
      }
    };
    window.addEventListener("resize", onResize);
    window.addEventListener("blur", onReleaseHover);
    window.addEventListener("keydown", onKeyDown);
    document.addEventListener("mouseleave", onReleaseHover);
    return () => {
      window.removeEventListener("resize", onResize);
      window.removeEventListener("blur", onReleaseHover);
      window.removeEventListener("keydown", onKeyDown);
      document.removeEventListener("mouseleave", onReleaseHover);
    };
  }, [whiteboardMode]);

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
            setWsInitialized(true);
            setCanUndo(Boolean(msg.visual_can_undo || initVisuals[0]?.can_undo));
            setCanRedo(Boolean(msg.visual_can_redo || initVisuals[0]?.can_redo));
          } else if (msg.type === "visual_overlay") {
            const nextVisuals = Array.isArray(msg.items)
              ? (msg.items as VisualOverlayEntry[])
              : [];
            setItems(nextVisuals);
            setWsInitialized(true);
            if (typeof msg.can_undo === "boolean") setCanUndo(msg.can_undo);
            else if (nextVisuals[0]?.can_undo !== undefined) setCanUndo(Boolean(nextVisuals[0].can_undo));
            if (typeof msg.can_redo === "boolean") setCanRedo(msg.can_redo);
            else if (nextVisuals[0]?.can_redo !== undefined) setCanRedo(Boolean(nextVisuals[0].can_redo));
          } else if (msg.type === "power_state" && msg.enabled === false) {
            setWhiteboardMode(false);
            setHoveredInteractive(false);
            setItems([]);
            setWsInitialized(true);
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
    if (items.length === 0 && !whiteboardMode && hoveredInteractive) {
      setHoveredInteractive(false);
    }
  }, [items.length, whiteboardMode, hoveredInteractive]);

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

  const stageVisible = items.length > 0 || whiteboardMode;

  useEffect(() => {
    if (!wsInitialized) return;
    void window.jarvisDesktop?.setVisualOverlayState({
      visible: stageVisible,
      monitorIndex: targetMonitorIndex,
      interactive: stageVisible && (hoveredInteractive || whiteboardMode),
    });
  }, [wsInitialized, stageVisible, targetMonitorIndex, hoveredInteractive, whiteboardMode]);

  const dismissOverlay = useCallback((overlayId?: string) => {
    setHoveredInteractive(false);
    setWhiteboardMode(false);
    const ws = wsRef.current;
    const payload = overlayId
      ? { type: "dismiss_visual", overlay_id: overlayId }
      : { type: "dismiss_visual" };
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(payload));
    } else {
      void fetch(`${BASE}/ui/visuals/dismiss`, {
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

  const drawEntries = useMemo(() => items.filter((it) => it.kind === "draw"), [items]);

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
    setWhiteboardMode(false);
    const canvasIds = [...drawEntries.map((d) => d.id), ...fullscreenProjections.map((p) => p.id)];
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

  const latestCanvasEntry = useMemo(() => {
    if (fullscreenProjections.length > 0 && drawEntries.length === 0) {
      return fullscreenProjections[fullscreenProjections.length - 1];
    }
    if (drawEntries.length > 0 && fullscreenProjections.length === 0) {
      return drawEntries[drawEntries.length - 1];
    }
    if (drawEntries.length === 0 && fullscreenProjections.length === 0) {
      return undefined;
    }
    const merged = [...drawEntries, ...fullscreenProjections].sort(
      (a, b) => (a.created_at_ms ?? 0) - (b.created_at_ms ?? 0)
    );
    return merged[merged.length - 1];
  }, [drawEntries, fullscreenProjections]);

  const handleTogglePin = async () => {
    if (!latestCanvasEntry) return;
    try {
      await fetch(`${BASE}/visual-overlay/${encodeURIComponent(latestCanvasEntry.id)}/pin`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({}),
      });
    } catch {
      // ignore
    }
  };

  const handleUndo = async () => {
    try {
      await fetch(`${BASE}/visual-overlay/undo`, { method: "POST" });
    } catch {
      // ignore
    }
  };

  const handleRedo = async () => {
    try {
      await fetch(`${BASE}/visual-overlay/redo`, { method: "POST" });
    } catch {
      // ignore
    }
  };

  const handlePromoteToWindow = async () => {
    setWhiteboardMode(false);
    setHoveredInteractive(false);
    try {
      const res = await fetch(`${BASE}/visual-overlay/promote-to-window`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({}),
      });
      const data = await res.json();
      if (data?.ok && data?.canvas && window.jarvisDesktop?.imageCanvasOpenOrUpdate) {
        await window.jarvisDesktop.imageCanvasOpenOrUpdate(data.canvas as ImageCanvasMeta);
      }
    } catch {
      // ignore
    }
  };

  // Interactive Whiteboard Pointer Handlers
  const handleWbPointerDown = (e: React.PointerEvent<SVGSVGElement>) => {
    if (!whiteboardMode || e.button !== 0) return;
    const nx = clamp((e.clientX / Math.max(1, vw)) * 1000, 0, 1000);
    const ny = clamp((e.clientY / Math.max(1, vh)) * 1000, 0, 1000);
    e.currentTarget.setPointerCapture(e.pointerId);
    wbDrawingRef.current = true;
    wbPtsRef.current = [[Number(nx.toFixed(2)), Number(ny.toFixed(2))]];
    setLiveStrokePts([...wbPtsRef.current]);
  };

  const handleWbPointerMove = (e: React.PointerEvent<SVGSVGElement>) => {
    if (!wbDrawingRef.current) return;
    const nx = clamp((e.clientX / Math.max(1, vw)) * 1000, 0, 1000);
    const ny = clamp((e.clientY / Math.max(1, vh)) * 1000, 0, 1000);
    const pts = wbPtsRef.current;
    if (pts.length > 0) {
      const last = pts[pts.length - 1];
      if (Math.hypot(nx - last[0], ny - last[1]) < 3.0) return;
    }
    if (pts.length < 480) {
      pts.push([Number(nx.toFixed(2)), Number(ny.toFixed(2))]);
      setLiveStrokePts([...pts]);
    }
  };

  const finishWbStroke = async () => {
    if (!wbDrawingRef.current) return;
    wbDrawingRef.current = false;
    const pts = wbPtsRef.current;
    wbPtsRef.current = [];
    setLiveStrokePts([]);
    if (pts.length < 2) return;
    try {
      await fetch(`${BASE}/visual-overlay/stroke`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          points: pts,
          color: wbColor,
          brush: wbBrush,
          stroke_width: BRUSH_DEFAULT_WIDTHS[wbBrush] || 7,
          monitor_index: targetMonitorIndex,
        }),
      });
    } catch {
      // ignore
    }
  };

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
          const k = sh.id ? `${entryId}-tb-${sh.id}` : `${entryId}-tb-${idx}`;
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

  // Collect native-DPI first-class wrapped text boxes
  const textBoxItems = useMemo<VisualTextBoxDescriptor[]>(() => {
    const out: VisualTextBoxDescriptor[] = [];
    for (const entry of drawEntries) {
      const entryPal = resolveAccentPalette(entry.accent_color, themeFinish);
      const shapes = Array.isArray(entry.shapes) ? entry.shapes : [];
      shapes.forEach((shape, idx) => {
        if (shape.type !== "textbox" || !shape.text || shape.x == null || shape.y == null) {
          return;
        }
        const key = shape.id ? `${entry.id}-tb-${shape.id}` : `${entry.id}-tb-${idx}`;
        if (dismissedBoxKeys.has(key)) return;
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
          delayMs: clamp(shape.delay_ms ?? (entry.streaming_status ? 0 : idx * 110), 0, 10000),
          palette: pal,
          isExplicitColor: explicitColor,
        });
      });
    }
    return out;
  }, [drawEntries, dismissedBoxKeys, themeFinish]);

  // Collect native-DPI floating text, callout interior text, and shape label chips
  const drawHtmlItems = useMemo<DrawHtmlOverlayItem[]>(() => {
    const out: DrawHtmlOverlayItem[] = [];
    for (const entry of drawEntries) {
      const entryPal = resolveAccentPalette(entry.accent_color, themeFinish);
      const shapes = Array.isArray(entry.shapes) ? entry.shapes : [];
      shapes.forEach((shape, idx) => {
        if (shape.type === "textbox") return;
        const pal = resolveShapePalette(shape.color, entryPal, themeFinish);
        const key = shape.id ? `${entry.id}-txt-${shape.id}` : `${entry.id}-txt-${idx}`;
        const delayMs = clamp(shape.delay_ms ?? (entry.streaming_status ? 0 : idx * 110), 0, 10000);
        const opVal = typeof shape.opacity === "number" ? clamp(shape.opacity, 0.05, 1) : undefined;

        if (shape.type === "callout" && shape.text && shape.x != null && shape.y != null) {
          out.push({
            key,
            kind: "callout_text",
            xNorm: clamp(shape.x, 0, 960),
            yNorm: clamp(shape.y, 0, 960),
            widthNorm: clamp(shape.width ?? 240, 70, 920),
            heightNorm: clamp(shape.height ?? 96, 44, 820),
            text: shape.text,
            size: clamp(shape.size ?? 15, 10, 48),
            badge: false,
            delayMs,
            opacity: opVal,
            palette: pal,
          });
          return;
        }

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
            opacity: opVal,
            palette: pal,
          });
          return;
        }

        if (!shape.label) return;

        if ((shape.type === "freehand" || shape.type === "polygon" || shape.type === "star") && shape.points && shape.points.length >= 2) {
          let sumX = 0;
          let minY = 1000;
          for (const [px, py] of shape.points) {
            sumX += px;
            if (py < minY) minY = py;
          }
          out.push({
            key,
            kind: "label",
            xNorm: clamp(sumX / shape.points.length, 35, 965),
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
          const geom = computeArrowGeometry(shape.from, shape.to, shape.curve ?? 0, sw, vw, vh, shape.arrow_head || "single");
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
        } else if (shape.type === "bracket" && shape.from && shape.to) {
          const br = buildBracketSvgPath(shape.from, shape.to, String(shape.style || "curly"), String(shape.side || "left"), vw, vh);
          out.push({
            key,
            kind: "label",
            xNorm: br.tipNorm[0],
            yNorm: br.tipNorm[1],
            text: shape.label,
            size: 12.5,
            badge: true,
            delayMs,
            palette: pal,
          });
        } else if (shape.type === "rect" && shape.x != null && shape.y != null && shape.width != null) {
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
        } else if (shape.type === "badge_icon" && shape.x != null && shape.y != null) {
          out.push({
            key,
            kind: "label",
            xNorm: clamp(shape.x, 35, 965),
            yNorm: clamp(shape.y - 26, 24, 976),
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

  // Dynamic gradient definitions for shapes with `fill_gradient`
  const gradientDefs = useMemo(() => {
    const defs: { id: string; from: string; to: string; type: "linear" | "radial"; angle: number }[] = [];
    for (const entry of drawEntries) {
      const shapes = Array.isArray(entry.shapes) ? entry.shapes : [];
      shapes.forEach((sh, idx) => {
        const g = normalizeGradient(sh.fill_gradient, themeFinish);
        if (g) {
          defs.push({ id: `jarvis-grad-${entry.id}-${sh.id || idx}`, ...g });
        }
      });
    }
    return defs;
  }, [drawEntries, themeFinish]);

  const activeStreamingStatus = useMemo<"" | "scanning" | "drawing" | "refining">(() => {
    for (let i = drawEntries.length - 1; i >= 0; i--) {
      const st = drawEntries[i].streaming_status;
      if (st === "scanning" || st === "drawing" || st === "refining") {
        return st;
      }
    }
    return "";
  }, [drawEntries]);

  const hasRenderableDrawShapes = useMemo(
    () => drawEntries.some((entry) => Array.isArray(entry.shapes) && entry.shapes.length > 0),
    [drawEntries]
  );

  if (!stageVisible) {
    return <div className="visual-stage-root" />;
  }

  const hasCanvasOverlay = drawEntries.length > 0 || fullscreenProjections.length > 0 || whiteboardMode;
  const isLatestProjection = latestCanvasEntry?.kind === "project";
  const isLatestOnlyTextBoxes =
    latestCanvasEntry?.kind === "draw" &&
    Array.isArray(latestCanvasEntry.shapes) &&
    latestCanvasEntry.shapes.length > 0 &&
    latestCanvasEntry.shapes.every((s) => s.type === "textbox");
  const isLatestPinned = Boolean(
    latestCanvasEntry && (latestCanvasEntry.pinned || latestCanvasEntry.duration_sec === 0)
  );
  const clearPillLabel =
    latestCanvasEntry?.title ||
    (whiteboardMode ? "Whiteboard" : isLatestProjection ? "Projection" : isLatestOnlyTextBoxes ? "Text Box" : "Marker");
  const clearPillModel = formatModelBadge(latestCanvasEntry?.model_used);
  const clearPillPalette = resolveAccentPalette(latestCanvasEntry?.accent_color, themeFinish);

  return (
    <div className="visual-stage-root">
      {/* Layer 1: Full-Screen Transparent Holographic Scene Projections */}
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

      {/* Layer 2: Real Drawing Studio SVG Layer (All 8 Brushes & Phase 3 Primitives + Interactive Whiteboard) */}
      {(drawEntries.length > 0 || whiteboardMode) && (
        <svg
          className={`visual-svg-layer visual-draw-svg-layer ${whiteboardMode ? "visual-wb-active" : ""}`}
          viewBox="0 0 1000 1000"
          preserveAspectRatio="none"
          aria-hidden={!whiteboardMode}
          onPointerDown={handleWbPointerDown}
          onPointerMove={handleWbPointerMove}
          onPointerUp={() => void finishWbStroke()}
          onPointerCancel={() => void finishWbStroke()}
        >
          <defs>
            <filter id="jarvis-marker-glow" x="-20%" y="-20%" width="140%" height="140%">
              <feDropShadow dx="0" dy="1.5" stdDeviation="2.2" floodColor="#000000" floodOpacity="0.45" />
            </filter>
            <filter id="jarvis-pen-shadow" x="-15%" y="-15%" width="130%" height="130%">
              <feDropShadow dx="0" dy="1" stdDeviation="1.1" floodColor="#000000" floodOpacity="0.55" />
            </filter>
            <filter id="jarvis-drop-shadow" x="-25%" y="-25%" width="150%" height="150%">
              <feDropShadow dx="2.5" dy="3.5" stdDeviation="3.6" floodColor="#000000" floodOpacity="0.62" />
            </filter>
            <filter id="jarvis-neon-glow" x="-30%" y="-30%" width="160%" height="160%">
              <feGaussianBlur stdDeviation="3.8" result="blur" />
              <feMerge>
                <feMergeNode in="blur" />
                <feMergeNode in="SourceGraphic" />
              </feMerge>
            </filter>
            <filter id="jarvis-pencil-grain" x="-15%" y="-15%" width="130%" height="130%">
              <feTurbulence type="fractalNoise" baseFrequency="0.9" numOctaves="2" result="noise" />
              <feDisplacementMap in="SourceGraphic" in2="noise" scale="1.6" xChannelSelector="R" yChannelSelector="G" />
            </filter>
            <filter id="jarvis-airbrush-soft" x="-35%" y="-35%" width="170%" height="170%">
              <feGaussianBlur stdDeviation="6.5" />
            </filter>
            {gradientDefs.map((g) => {
              if (g.type === "radial") {
                return (
                  <radialGradient key={g.id} id={g.id} cx="50%" cy="50%" r="55%">
                    <stop offset="0%" stopColor={g.from} stopOpacity={0.78} />
                    <stop offset="100%" stopColor={g.to} stopOpacity={0.78} />
                  </radialGradient>
                );
              }
              const rad = (g.angle * Math.PI) / 180;
              const x1 = 50 - Math.cos(rad) * 50;
              const y1 = 50 - Math.sin(rad) * 50;
              const x2 = 50 + Math.cos(rad) * 50;
              const y2 = 50 + Math.sin(rad) * 50;
              return (
                <linearGradient key={g.id} id={g.id} x1={`${x1}%`} y1={`${y1}%`} x2={`${x2}%`} y2={`${y2}%`}>
                  <stop offset="0%" stopColor={g.from} stopOpacity={0.78} />
                  <stop offset="100%" stopColor={g.to} stopOpacity={0.78} />
                </linearGradient>
              );
            })}
          </defs>

          {drawEntries.map((entry) => {
            const entryPal = resolveAccentPalette(entry.accent_color, themeFinish);
            const shapes = Array.isArray(entry.shapes) ? entry.shapes : [];

            return (
              <g key={entry.id} className="visual-svg-group">
                {shapes.map((shape, idx) => {
                  const pal = resolveShapePalette(shape.color, entryPal, themeFinish);
                  const brush = resolveBrush(shape.brush);
                  if (brush === "eraser") return null;
                  const sw = clamp(shape.stroke_width ?? BRUSH_DEFAULT_WIDTHS[brush], 1, 48);
                  const hasShadow = Boolean(shape.shadow);
                  const bp = getBrushRenderProps(brush, sw, hasShadow);
                  const dashed = Boolean(shape.dashed);
                  const shapeOpacity = typeof shape.opacity === "number" ? clamp(shape.opacity, 0.05, 1) : 1;
                  const grad = normalizeGradient(shape.fill_gradient, themeFinish);
                  const gradId = `jarvis-grad-${entry.id}-${shape.id || idx}`;
                  let fillColor = "none";
                  if (grad) {
                    fillColor = `url(#${gradId})`;
                  } else if (typeof shape.fill === "string" && shape.fill.trim() && shape.fill !== "false") {
                    fillColor = resolveAccentPalette(shape.fill, themeFinish).primary;
                  } else if (shape.fill) {
                    fillColor = `rgba(${pal.rgb}, ${brush === "highlighter" ? 0.24 : 0.18})`;
                  }

                  const rotDeg = typeof shape.rotation === "number" && Math.abs(shape.rotation % 360) > 0.05 ? shape.rotation : 0;
                  const [rotCx, rotCy] = rotDeg ? getShapeRotationCenter(shape) : [0, 0];
                  const rotTransform = rotDeg ? `rotate(${rotDeg} ${rotCx.toFixed(2)} ${rotCy.toFixed(2)})` : undefined;

                  const animClass = dashed ? "visual-draw-fade" : "visual-draw-stroke";
                  const dashAttr = dashed ? "10 7" : undefined;
                  const delayMs = clamp(shape.delay_ms ?? (entry.streaming_status ? 0 : idx * 110), 0, 10000);
                  const delayStyle = { animationDelay: `${delayMs}ms` } as React.CSSProperties;
                  const headDelayStyle = { animationDelay: `${delayMs + 280}ms` } as React.CSSProperties;
                  const key = shape.id ? `${entry.id}-sh-${shape.id}` : `${entry.id}-sh-${idx}`;

                  if (shape.type === "freehand" && shape.points && shape.points.length >= 2) {
                    const useTaperedRibbon =
                      !shape.closed &&
                      !dashed &&
                      shape.points.length >= 3 &&
                      (brush === "marker" || brush === "pen" || brush === "pencil" || brush === "calligraphy");
                    if (useTaperedRibbon) {
                      const ribbonD = buildTaperedRibbonSvgPath(
                        shape.points,
                        sw,
                        shape.smooth !== false,
                        vw,
                        vh,
                        brush === "calligraphy" ? 38 : undefined
                      );
                      if (ribbonD) {
                        return (
                          <g key={key} className={bp.groupClassName} opacity={shapeOpacity} transform={rotTransform}>
                            <path
                              d={ribbonD}
                              fill={pal.primary}
                              fillOpacity={bp.strokeOpacity}
                              filter={bp.filter}
                              className="visual-draw-fade"
                              style={delayStyle}
                            />
                          </g>
                        );
                      }
                    }

                    const pathD = buildSmoothFreehandPath(shape.points, shape.smooth !== false, Boolean(shape.closed));
                    return (
                      <g key={key} className={bp.groupClassName} opacity={shapeOpacity} transform={rotTransform}>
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
                      <g key={key} className={bp.groupClassName} opacity={shapeOpacity} transform={rotTransform}>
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
                    const headStyle: ArrowHeadStyle = shape.arrow_head || "single";
                    const geom = computeArrowGeometry(shape.from, shape.to, shape.curve ?? 0, sw, vw, vh, headStyle);
                    return (
                      <g key={key} className={bp.groupClassName} opacity={shapeOpacity} transform={rotTransform}>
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
                        {headStyle === "dot" ? (
                          <ellipse
                            cx={clamp(shape.to[0], 0, 1000)}
                            cy={clamp(shape.to[1], 0, 1000)}
                            rx={geom.dotRadii[0]}
                            ry={geom.dotRadii[1]}
                            fill={brush === "neon" ? pal.bright : pal.primary}
                            fillOpacity={bp.strokeOpacity}
                            filter={bp.filter}
                            className="visual-draw-arrowhead"
                            style={headDelayStyle}
                          />
                        ) : (
                          <>
                            <polygon
                              points={geom.headPoints}
                              fill={
                                headStyle === "hollow"
                                  ? "rgba(8, 12, 20, 0.88)"
                                  : brush === "neon"
                                  ? pal.bright
                                  : pal.primary
                              }
                              fillOpacity={headStyle === "hollow" ? 0.92 : bp.strokeOpacity}
                              stroke={pal.primary}
                              strokeWidth={headStyle === "hollow" ? Math.max(2, sw * 0.55) : 1}
                              vectorEffect="non-scaling-stroke"
                              filter={bp.filter}
                              className="visual-draw-arrowhead"
                              style={headDelayStyle}
                            />
                            {headStyle === "double" && (
                              <polygon
                                points={geom.startHeadPoints}
                                fill={brush === "neon" ? pal.bright : pal.primary}
                                fillOpacity={bp.strokeOpacity}
                                stroke={pal.primary}
                                strokeWidth={1}
                                vectorEffect="non-scaling-stroke"
                                filter={bp.filter}
                                className="visual-draw-arrowhead"
                                style={headDelayStyle}
                              />
                            )}
                          </>
                        )}
                      </g>
                    );
                  }

                  if (shape.type === "rect" && shape.x != null && shape.y != null && shape.width != null && shape.height != null) {
                    const crPx = clamp(shape.corner_radius ?? 12, 0, 100);
                    const rxNorm = (crPx / Math.max(320, vw)) * 1000;
                    const ryNorm = (crPx / Math.max(240, vh)) * 1000;
                    const rx = clamp(shape.x, 0, 1000);
                    const ry = clamp(shape.y, 0, 1000);
                    const rw = clamp(shape.width, 4, 1000);
                    const rh = clamp(shape.height, 4, 1000);
                    return (
                      <g key={key} className={bp.groupClassName} opacity={shapeOpacity} transform={rotTransform}>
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
                      <g key={key} className={bp.groupClassName} opacity={shapeOpacity} transform={rotTransform}>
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

                  if ((shape.type === "polygon" || shape.type === "star") && Array.isArray(shape.points) && shape.points.length >= 3) {
                    const ptStr = shape.points.map(([px, py]) => `${clamp(px, 0, 1000)},${clamp(py, 0, 1000)}`).join(" ");
                    return (
                      <g key={key} className={bp.groupClassName} opacity={shapeOpacity} transform={rotTransform}>
                        <polygon
                          points={ptStr}
                          fill={fillColor}
                          stroke={pal.primary}
                          strokeWidth={sw}
                          strokeOpacity={bp.strokeOpacity}
                          strokeLinejoin="round"
                          strokeDasharray={dashAttr}
                          pathLength={dashed ? undefined : 1}
                          vectorEffect="non-scaling-stroke"
                          filter={bp.filter}
                          className={animClass}
                          style={delayStyle}
                        />
                      </g>
                    );
                  }

                  if (shape.type === "callout" && shape.x != null && shape.y != null) {
                    const bx = clamp(shape.x, 0, 960);
                    const by = clamp(shape.y, 0, 960);
                    const bw = clamp(shape.width ?? 240, 70, 920);
                    const bh = clamp(shape.height ?? 96, 44, 820);
                    const isThought = shape.bubble_style === "thought";
                    const rxN = ((isThought ? 24 : 14) / Math.max(320, vw)) * 1000;
                    const ryN = ((isThought ? 24 : 14) / Math.max(240, vh)) * 1000;
                    const tail = shape.tail || [bx + bw * 0.25, Math.min(990, by + bh + 38)];
                    const bubbleFill =
                      fillColor !== "none" ? fillColor : "rgba(10, 15, 26, 0.90)";
                    const baseX = clamp(tail[0], bx + 20, bx + bw - 20);
                    const baseY = tail[1] >= by + bh / 2 ? by + bh : by;
                    const triPts = `${baseX - 14},${baseY} ${baseX + 14},${baseY} ${clamp(tail[0], 0, 1000)},${clamp(tail[1], 0, 1000)}`;

                    return (
                      <g key={key} className={bp.groupClassName} opacity={shapeOpacity} transform={rotTransform}>
                        {!isThought && (
                          <polygon
                            points={triPts}
                            fill={bubbleFill}
                            stroke={pal.primary}
                            strokeWidth={Math.max(2, sw * 0.5)}
                            vectorEffect="non-scaling-stroke"
                            filter={bp.filter}
                            className="visual-draw-fade"
                            style={delayStyle}
                          />
                        )}
                        <rect
                          x={bx}
                          y={by}
                          width={bw}
                          height={bh}
                          rx={rxN}
                          ry={ryN}
                          fill={bubbleFill}
                          stroke={pal.primary}
                          strokeWidth={Math.max(2, sw * 0.5)}
                          vectorEffect="non-scaling-stroke"
                          filter={bp.filter}
                          className="visual-draw-fade"
                          style={delayStyle}
                        />
                        {isThought &&
                          [
                            [0.28, 9],
                            [0.6, 6],
                            [0.88, 3.8],
                          ].map(([frac, radPx], di) => {
                            const dxT = baseX + (tail[0] - baseX) * frac;
                            const dyT = baseY + (tail[1] - baseY) * frac;
                            return (
                              <ellipse
                                key={di}
                                cx={dxT}
                                cy={dyT}
                                rx={(radPx / Math.max(320, vw)) * 1000}
                                ry={(radPx / Math.max(240, vh)) * 1000}
                                fill={bubbleFill}
                                stroke={pal.primary}
                                strokeWidth={2}
                                vectorEffect="non-scaling-stroke"
                                className="visual-draw-fade"
                                style={delayStyle}
                              />
                            );
                          })}
                      </g>
                    );
                  }

                  if (shape.type === "bracket" && shape.from && shape.to) {
                    const br = buildBracketSvgPath(
                      shape.from,
                      shape.to,
                      String(shape.style || "curly"),
                      String(shape.side || "left"),
                      vw,
                      vh
                    );
                    return (
                      <g key={key} className={bp.groupClassName} opacity={shapeOpacity} transform={rotTransform}>
                        <path
                          d={br.pathD}
                          fill="none"
                          stroke={pal.primary}
                          strokeWidth={sw}
                          strokeOpacity={bp.strokeOpacity}
                          strokeLinecap="round"
                          strokeLinejoin="round"
                          strokeDasharray={dashAttr}
                          pathLength={dashed ? undefined : 1}
                          vectorEffect="non-scaling-stroke"
                          filter={bp.filter}
                          className={animClass}
                          style={delayStyle}
                        />
                      </g>
                    );
                  }

                  if (shape.type === "badge_icon" && shape.x != null && shape.y != null) {
                    const cx = clamp(shape.x, 0, 1000);
                    const cy = clamp(shape.y, 0, 1000);
                    const rPx = clamp(shape.size ?? 28, 12, 96) * 0.65;
                    const rxN = (rPx / Math.max(320, vw)) * 1000;
                    const ryN = (rPx / Math.max(240, vh)) * 1000;
                    const iconKey = String(shape.icon || "check").toLowerCase();
                    const fg = isDarkRgb(pal.rgb) ? "#FFFFFF" : "#0B101A";
                    return (
                      <g key={key} opacity={shapeOpacity} transform={rotTransform} className="visual-draw-fade" style={delayStyle}>
                        <ellipse
                          cx={cx}
                          cy={cy}
                          rx={rxN}
                          ry={ryN}
                          fill={grad ? `url(#${gradId})` : pal.primary}
                          fillOpacity={0.94}
                          stroke="#FFFFFF"
                          strokeWidth={2}
                          vectorEffect="non-scaling-stroke"
                          filter={hasShadow ? "url(#jarvis-drop-shadow)" : "url(#jarvis-marker-glow)"}
                        />
                        {iconKey === "check" && (
                          <path
                            d={`M ${cx - rxN * 0.42} ${cy + ryN * 0.04} L ${cx - rxN * 0.1} ${cy + ryN * 0.36} L ${cx + rxN * 0.46} ${cy - ryN * 0.32}`}
                            fill="none"
                            stroke={fg}
                            strokeWidth={Math.max(2.5, rPx * 0.19)}
                            strokeLinecap="round"
                            strokeLinejoin="round"
                            vectorEffect="non-scaling-stroke"
                          />
                        )}
                        {iconKey === "cross" && (
                          <path
                            d={`M ${cx - rxN * 0.36} ${cy - ryN * 0.36} L ${cx + rxN * 0.36} ${cy + ryN * 0.36} M ${cx + rxN * 0.36} ${cy - ryN * 0.36} L ${cx - rxN * 0.36} ${cy + ryN * 0.36}`}
                            fill="none"
                            stroke={fg}
                            strokeWidth={Math.max(2.5, rPx * 0.19)}
                            strokeLinecap="round"
                            vectorEffect="non-scaling-stroke"
                          />
                        )}
                        {iconKey === "warning" && (
                          <>
                            <polygon
                              points={`${cx},${cy - ryN * 0.48} ${cx + rxN * 0.46},${cy + ryN * 0.36} ${cx - rxN * 0.46},${cy + ryN * 0.36}`}
                              fill="none"
                              stroke={fg}
                              strokeWidth={2}
                              vectorEffect="non-scaling-stroke"
                            />
                            <line
                              x1={cx}
                              y1={cy - ryN * 0.18}
                              x2={cx}
                              y2={cy + ryN * 0.1}
                              stroke={fg}
                              strokeWidth={2.2}
                              strokeLinecap="round"
                              vectorEffect="non-scaling-stroke"
                            />
                            <ellipse cx={cx} cy={cy + ryN * 0.23} rx={rxN * 0.08} ry={ryN * 0.08} fill={fg} />
                          </>
                        )}
                        {iconKey === "star" && (
                          <polygon
                            points={Array.from({ length: 10 }, (_, si) => {
                              const rF = si % 2 === 0 ? 0.56 : 0.25;
                              const a = -Math.PI / 2 + (Math.PI * si) / 5;
                              return `${(cx + rxN * rF * Math.cos(a)).toFixed(2)},${(cy + ryN * rF * Math.sin(a)).toFixed(2)}`;
                            }).join(" ")}
                            fill={fg}
                          />
                        )}
                        {iconKey === "pin" && (
                          <>
                            <ellipse cx={cx} cy={cy - ryN * 0.16} rx={rxN * 0.28} ry={ryN * 0.28} fill={fg} />
                            <line
                              x1={cx}
                              y1={cy + ryN * 0.08}
                              x2={cx}
                              y2={cy + ryN * 0.48}
                              stroke={fg}
                              strokeWidth={2.4}
                              strokeLinecap="round"
                              vectorEffect="non-scaling-stroke"
                            />
                          </>
                        )}
                        {/^[1-9]$/.test(iconKey) && (
                          <text
                            x={cx}
                            y={cy}
                            fill={fg}
                            fontSize={ryN * 1.15}
                            fontWeight="800"
                            textAnchor="middle"
                            dominantBaseline="central"
                            fontFamily="Segoe UI, sans-serif"
                          >
                            {iconKey}
                          </text>
                        )}
                      </g>
                    );
                  }

                  if (shape.type === "svg_path" && shape.d) {
                    return (
                      <g key={key} className={bp.groupClassName} opacity={shapeOpacity} transform={rotTransform}>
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

          {/* Live User Whiteboard Preview Stroke */}
          {liveStrokePts.length >= 2 && (
            <path
              d={buildSmoothFreehandPath(liveStrokePts, true, false)}
              fill="none"
              stroke={wbBrush === "eraser" ? "#F87171" : wbColor}
              strokeWidth={BRUSH_DEFAULT_WIDTHS[wbBrush] || 7}
              strokeOpacity={wbBrush === "highlighter" ? 0.42 : wbBrush === "eraser" ? 0.72 : 0.94}
              strokeLinecap="round"
              strokeLinejoin="round"
              strokeDasharray={wbBrush === "eraser" ? "8 6" : undefined}
              vectorEffect="non-scaling-stroke"
            />
          )}
        </svg>
      )}

      {/* Native-DPI crisp HTML floating text, callout interior text & shape label chips */}
      {drawHtmlItems.map((item) => {
        const leftPx = (item.xNorm / 1000) * vw;
        const topPx = (item.yNorm / 1000) * vh;

        if (item.kind === "callout_text") {
          const wPx = ((item.widthNorm ?? 240) / 1000) * vw;
          const hPx = ((item.heightNorm ?? 96) / 1000) * vh;
          return (
            <div
              key={item.key}
              className="visual-callout-text"
              style={{
                left: `${leftPx}px`,
                top: `${topPx}px`,
                width: `${wPx}px`,
                height: `${hPx}px`,
                fontSize: `${item.size}px`,
                opacity: item.opacity ?? 1,
                animationDelay: `${item.delayMs}ms`,
              }}
            >
              {item.text}
            </div>
          );
        }

        const styleVars = {
          left: `${leftPx}px`,
          top: `${topPx}px`,
          fontSize: `${item.size}px`,
          opacity: item.opacity ?? 1,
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
            className={item.kind === "text" ? "visual-draw-text-badge" : "visual-draw-label-chip"}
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

      {/* Layer 3: Upgraded Floating Live Screen Marker Bar (Pin, Undo, Redo, Draw Whiteboard, To Window, Clear) */}
      {hasCanvasOverlay && cardsByPosition.top_right.length === 0 && (
        <div
          className="visual-marker-bar-wrap"
          style={
            {
              "--v-accent": clearPillPalette.primary,
              "--v-accent-rgb": clearPillPalette.rgb,
              "--v-accent-soft": clearPillPalette.soft,
            } as React.CSSProperties
          }
          onMouseEnter={() => setHoveredInteractive(true)}
          onMouseLeave={() => setHoveredInteractive(false)}
        >
          <div className="visual-marker-bar" role="toolbar" aria-label="Screen drawing controls">
            <span className="visual-marker-brand">
              {isLatestProjection ? (
                <Sparkles size={12} />
              ) : isLatestOnlyTextBoxes ? (
                <FileText size={12} />
              ) : (
                <Pencil size={12} />
              )}
              <span className="visual-draw-clear-title">{clearPillLabel}</span>
              {clearPillModel && <span className="visual-model-badge">{clearPillModel}</span>}
              {activeStreamingStatus && (
                <span
                  className={`visual-stream-pill visual-stream-${activeStreamingStatus}`}
                  role="status"
                  aria-live="polite"
                >
                  <span className="visual-stream-dot" />
                  <span>
                    {activeStreamingStatus === "scanning"
                      ? "Scanning…"
                      : activeStreamingStatus === "drawing"
                      ? "Drawing…"
                      : "Refining…"}
                  </span>
                </span>
              )}
            </span>

            <span className="visual-marker-sep" />

            {latestCanvasEntry && (
              <button
                type="button"
                className={`visual-marker-btn ${isLatestPinned ? "active" : ""}`}
                title={isLatestPinned ? "Pinned indefinitely (click to unpin)" : "Pin drawing on screen"}
                onClick={() => void handleTogglePin()}
              >
                {isLatestPinned ? <Pin size={12} /> : <PinOff size={12} />}
              </button>
            )}

            <button
              type="button"
              className="visual-marker-btn"
              title="Undo last screen drawing step"
              disabled={!canUndo}
              onClick={() => void handleUndo()}
            >
              <Undo2 size={12} />
            </button>

            <button
              type="button"
              className="visual-marker-btn"
              title="Redo screen drawing step"
              disabled={!canRedo}
              onClick={() => void handleRedo()}
            >
              <Redo2 size={12} />
            </button>

            <button
              type="button"
              className={`visual-marker-btn ${whiteboardMode ? "active" : ""}`}
              title={whiteboardMode ? "Exit Interactive Whiteboard (Esc)" : "Draw directly over live screen"}
              onClick={() => setWhiteboardMode((v) => !v)}
            >
              <Pencil size={12} />
              <span>{whiteboardMode ? "Done" : "Draw"}</span>
            </button>

            {hasRenderableDrawShapes && (
              <button
                type="button"
                className="visual-marker-btn"
                title="Promote screen drawing into movable/resizable floating Image Canvas window"
                onClick={() => void handlePromoteToWindow()}
              >
                <PictureInPicture2 size={12} />
                <span>Window</span>
              </button>
            )}

            <button
              type="button"
              className="visual-marker-btn visual-marker-clear"
              title="Clear all screen drawings and projections"
              onClick={clearCanvasOverlays}
            >
              <X size={13} />
            </button>
          </div>

          {whiteboardMode && (
            <div className="visual-wb-palette">
              <div className="visual-wb-swatches">
                {WHITEBOARD_SWATCHES.map((col) => (
                  <button
                    key={col}
                    type="button"
                    className={`ic-swatch ${wbColor === col ? "selected" : ""}`}
                    style={{ backgroundColor: col }}
                    onClick={() => setWbColor(col)}
                  />
                ))}
              </div>
              <span className="visual-marker-sep" />
              <div className="visual-wb-brushes">
                {WHITEBOARD_BRUSHES.map((b) => (
                  <button
                    key={b.key}
                    type="button"
                    className={`ic-brush-pill ${wbBrush === b.key ? "selected" : ""}`}
                    onClick={() => setWbBrush(b.key)}
                  >
                    {b.label}
                  </button>
                ))}
              </div>
            </div>
          )}
        </div>
      )}

      {/* Layer 4: Floating Self-Made Custom Projection Cards */}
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
      if (copyTimerRef.current) window.clearTimeout(copyTimerRef.current);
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
              if (!isEditing) onHoverInteractive(false);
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
            if (!hoverRef.current) onHoverInteractive(false);
          }}
          onKeyDown={(e) => {
            if (e.key === "Escape") e.currentTarget.blur();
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
            style={{ width: "100%", height: `${cardHeight}px`, border: "none", background: "transparent" }}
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
