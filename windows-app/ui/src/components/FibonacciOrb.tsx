import React, { useEffect, useRef } from "react";
import { resolveFinish } from "../theme/starkTheme";
import { JarvisState } from "../types";

interface FibonacciOrbProps {
  size?: number;
  state: JarvisState;
  rms: number;
  themeKey: string;
  interactive?: boolean;
  onClick?: () => void;
}

// Precompute 64-node Fibonacci sphere & nearest-neighbor synaptic edges (identical to Android StarkAssistOverlayView)
const NODE_COUNT = 64;
const BASE_X = new Float32Array(NODE_COUNT);
const BASE_Y = new Float32Array(NODE_COUNT);
const BASE_Z = new Float32Array(NODE_COUNT);
const NODE_PHASE = new Float32Array(NODE_COUNT);
const EDGES: Array<[number, number]> = [];

(function initLattice() {
  const goldenAngle = Math.PI * (3 - Math.sqrt(5));
  for (let i = 0; i < NODE_COUNT; i++) {
    const y = 1 - (i / (NODE_COUNT - 1)) * 2;
    const r = Math.sqrt(Math.max(0, 1 - y * y));
    const theta = goldenAngle * i;
    BASE_X[i] = Math.cos(theta) * r;
    BASE_Y[i] = y;
    BASE_Z[i] = Math.sin(theta) * r;
    NODE_PHASE[i] = (i * 0.67) % (Math.PI * 2);
  }
  const maxDistSq = 0.56 * 0.56;
  for (let i = 0; i < NODE_COUNT; i++) {
    for (let j = i + 1; j < NODE_COUNT; j++) {
      const dx = BASE_X[i] - BASE_X[j];
      const dy = BASE_Y[i] - BASE_Y[j];
      const dz = BASE_Z[i] - BASE_Z[j];
      if (dx * dx + dy * dy + dz * dz <= maxDistSq) {
        EDGES.push([i, j]);
      }
    }
  }
})();

export const FibonacciOrb: React.FC<FibonacciOrbProps> = ({
  size = 180,
  state,
  rms,
  themeKey,
  interactive = true,
  onClick,
}) => {
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const propsRef = useRef({ state, rms, themeKey });
  propsRef.current = { state, rms, themeKey };

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;

    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    canvas.width = size * dpr;
    canvas.height = size * dpr;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

    let rafId = 0;
    let lastTs = performance.now();
    let elapsed = 0;
    let smoothRms = 0;

    const projX = new Float32Array(NODE_COUNT);
    const projY = new Float32Array(NODE_COUNT);
    const projZ = new Float32Array(NODE_COUNT);
    const order = Array.from({ length: NODE_COUNT }, (_, i) => i);

    const frame = (now: number) => {
      const dt = Math.min(0.05, (now - lastTs) / 1000);
      lastTs = now;
      const { state: st, rms: targetRms, themeKey: tk } = propsRef.current;
      const finish = resolveFinish(tk);

      const speed =
        st === "THINKING"
          ? 1.55
          : st === "EXECUTING"
            ? 1.85
            : st === "LISTENING"
              ? 1.05
              : st === "SPEAKING"
                ? 1.25
                : st === "AWAITING_AUTH"
                  ? 0.9
                  : 0.48;
      elapsed += dt * speed;
      smoothRms += (Math.max(0, Math.min(1, targetRms)) - smoothRms) * Math.min(1, dt * 14);

      ctx.clearRect(0, 0, size, size);

      const cx = size / 2;
      const cy = size / 2;
      const baseRadius = size * 0.285;
      const breathe = 1 + Math.sin(elapsed * 2.1) * 0.032 + smoothRms * 0.14;
      const radius = baseRadius * breathe;

      // Primary glow colors shift gently on AWAITING_AUTH / ERROR
      const [pr, pg, pb] =
        st === "ERROR"
          ? [239, 68, 68]
          : st === "AWAITING_AUTH"
            ? [245, 158, 11]
            : finish.rgbPrimary;
      const [sr, sg, sb] = st === "ERROR" ? [185, 28, 28] : finish.rgbSecondary;
      const [ar, ag, ab] = finish.rgbAccent;

      // Soft radial core aura
      const auraR = radius * (1.65 + smoothRms * 0.35);
      const grad = ctx.createRadialGradient(cx, cy, radius * 0.08, cx, cy, auraR);
      grad.addColorStop(0, `rgba(${ar},${ag},${ab},${0.26 + smoothRms * 0.18})`);
      grad.addColorStop(0.42, `rgba(${pr},${pg},${pb},${0.16 + smoothRms * 0.1})`);
      grad.addColorStop(1, `rgba(${sr},${sg},${sb},0)`);
      ctx.fillStyle = grad;
      ctx.beginPath();
      ctx.arc(cx, cy, auraR, 0, Math.PI * 2);
      ctx.fill();

      // Rotate 3D sphere
      const rotY = elapsed * 0.85;
      const rotX = Math.sin(elapsed * 0.42) * 0.36;
      const cosY = Math.cos(rotY);
      const sinY = Math.sin(rotY);
      const cosX = Math.cos(rotX);
      const sinX = Math.sin(rotX);

      for (let i = 0; i < NODE_COUNT; i++) {
        const wave = 1 + Math.sin(elapsed * 3.1 + NODE_PHASE[i]) * (0.045 + smoothRms * 0.12);
        const x0 = BASE_X[i] * wave;
        const y0 = BASE_Y[i] * wave;
        const z0 = BASE_Z[i] * wave;

        const x1 = x0 * cosY - z0 * sinY;
        const z1 = x0 * sinY + z0 * cosY;
        const y2 = y0 * cosX - z1 * sinX;
        const z2 = y0 * sinX + z1 * cosX;

        const persp = 2.9 / (2.9 - z2);
        projX[i] = cx + x1 * radius * persp;
        projY[i] = cy + y2 * radius * persp;
        projZ[i] = z2;
      }

      // Draw synaptic lattice edges
      ctx.lineCap = "round";
      for (let e = 0; e < EDGES.length; e++) {
        const [a, b] = EDGES[e];
        const depth = ((projZ[a] + projZ[b]) * 0.5 + 1) * 0.5; // 0..1
        const alpha = (0.08 + depth * 0.38) * (0.85 + smoothRms * 0.35);
        ctx.strokeStyle = `rgba(${pr},${pg},${pb},${alpha.toFixed(3)})`;
        ctx.lineWidth = 0.55 + depth * 0.75;
        ctx.beginPath();
        ctx.moveTo(projX[a], projY[a]);
        ctx.lineTo(projX[b], projY[b]);
        ctx.stroke();
      }

      // Depth-sort and draw bright particles
      order.sort((a, b) => projZ[a] - projZ[b]);
      for (let idx = 0; idx < NODE_COUNT; idx++) {
        const i = order[idx];
        const depth = (projZ[i] + 1) * 0.5;
        const rDot = (1.1 + depth * 2.15) * (1 + smoothRms * 0.25);
        const alpha = 0.28 + depth * 0.72;
        const mixAccent = depth > 0.72;
        ctx.fillStyle = mixAccent
          ? `rgba(${ar},${ag},${ab},${alpha.toFixed(3)})`
          : `rgba(${pr},${pg},${pb},${alpha.toFixed(3)})`;
        ctx.beginPath();
        ctx.arc(projX[i], projY[i], rDot, 0, Math.PI * 2);
        ctx.fill();
      }

      rafId = requestAnimationFrame(frame);
    };

    rafId = requestAnimationFrame(frame);
    return () => cancelAnimationFrame(rafId);
  }, [size]);

  return (
    <canvas
      ref={canvasRef}
      onClick={interactive ? onClick : undefined}
      style={{
        width: size,
        height: size,
        cursor: interactive && onClick ? "pointer" : "default",
        display: "block",
      }}
      title={interactive ? "Click to talk to J.A.R.V.I.S." : undefined}
    />
  );
};
