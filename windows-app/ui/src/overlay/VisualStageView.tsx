import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Check, X } from "lucide-react";
import { resolveFinish, StarkFinish } from "../theme/starkTheme";
import {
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

const SCREEN_ANNOTATION_SET = new Set(["highlight", "circle", "callout"]);
const ALL_POSITIONS: VisualPosition[] = [
  "top_right",
  "top_left",
  "top_center",
  "bottom_right",
  "bottom_left",
  "center",
];

function resolveAccentPalette(
  accentColor: VisualAccentColor | string | undefined,
  themeFinish: StarkFinish
): ResolvedAccent {
  switch ((accentColor || "theme").toLowerCase()) {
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

function presetBadgeLabel(preset: string): string {
  switch (preset) {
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
    window.addEventListener("resize", onResize);
    return () => window.removeEventListener("resize", onResize);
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

  // Select target display index (prefer latest screen annotation's monitor_index, else latest item)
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

  const annotations = useMemo(
    () => items.filter((it) => SCREEN_ANNOTATION_SET.has(it.preset)),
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

  if (items.length === 0) {
    return <div className="visual-stage-root" />;
  }

  const vw = viewport.w;
  const vh = viewport.h;

  return (
    <div className="visual-stage-root">
      {/* Full-viewport 100% click-through SVG annotation layer */}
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

      {/* Anchored HUD Cards (timeline, bullet_points, steps, stats) */}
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
      className="visual-hud-card"
      style={
        {
          "--v-accent": pal.primary,
          "--v-accent-rgb": pal.rgb,
          "--v-accent-soft": pal.soft,
          "--v-accent-bright": pal.bright,
        } as React.CSSProperties
      }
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
          onMouseEnter={() => onHoverClose(true)}
          onMouseLeave={() => onHoverClose(false)}
          onClick={() => onDismiss(entry.id)}
        >
          <X size={14} />
        </button>
      </div>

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
