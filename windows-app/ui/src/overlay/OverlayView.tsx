import React, { useEffect, useRef, useState } from "react";
import { FibonacciOrb } from "../components/FibonacciOrb";
import { resolveFinish } from "../theme/starkTheme";
import { JarvisState, PendingConfirmation } from "../types";

export const OverlayView: React.FC = () => {
  const [state, setState] = useState<JarvisState>("IDLE");
  const [caption, setCaption] = useState("");
  const [rms, setRms] = useState(0);
  const [themeKey, setThemeKey] = useState("JARVIS_AMBER");
  const [showCaptions, setShowCaptions] = useState(false); // OFF by default matching Android v2.2.1
  const [pendingConfirm, setPendingConfirm] = useState<PendingConfirmation | null>(null);
  const wsRef = useRef<WebSocket | null>(null);

  useEffect(() => {
    document.body.className = "overlay-body";
    const finish = resolveFinish(themeKey);
    document.documentElement.style.setProperty("--accent", finish.primary);
  }, [themeKey]);

  useEffect(() => {
    const wsUrl = window.jarvisDesktop?.backendWsUrl || "ws://127.0.0.1:8765/ws/ui";
    let closed = false;
    let timer: number | undefined;

    const connect = () => {
      if (closed) return;
      const ws = new WebSocket(wsUrl);
      wsRef.current = ws;

      ws.onmessage = (ev) => {
        try {
          const msg = JSON.parse(ev.data);
          if (msg.type === "init" || msg.type === "settings" || msg.type === "bootstrap_imported") {
            const s = msg.settings;
            if (s) {
              if (s.hud_color_theme) setThemeKey(s.hud_color_theme);
              if (typeof s.show_overlay_captions === "boolean") {
                setShowCaptions(s.show_overlay_captions);
              }
            }
          }
          if (msg.type === "init") {
            const st = (msg.state || "IDLE") as JarvisState;
            setState(st);
            setPendingConfirm(msg.pendingConfirmation || null);
            void window.jarvisDesktop?.setOverlayVisible(st !== "IDLE", st === "EXECUTING");
          } else if (msg.type === "state") {
            const st = (msg.state || "IDLE") as JarvisState;
            setState(st);
            setCaption(msg.caption || "");
            setPendingConfirm(msg.pendingConfirmation || null);
            if (typeof msg.overlayVisible === "boolean") {
              void window.jarvisDesktop?.setOverlayVisible(msg.overlayVisible, st === "EXECUTING");
            } else if (st === "IDLE") {
              void window.jarvisDesktop?.setOverlayVisible(false, false);
            } else {
              void window.jarvisDesktop?.setOverlayVisible(true, st === "EXECUTING");
            }
          } else if (msg.type === "power_state") {
            if (msg.enabled === false) {
              setState("IDLE");
              setCaption("");
              setPendingConfirm(null);
              void window.jarvisDesktop?.setOverlayVisible(false, false);
            }
          } else if (msg.type === "rms") {
            setRms(Number(msg.level || 0));
          }
        } catch {
          // ignore
        }
      };

      ws.onclose = () => {
        if (!closed) {
          timer = window.setTimeout(connect, 1500);
        }
      };
    };

    connect();
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        wsRef.current?.send(JSON.stringify({ type: "cancel" }));
      }
    };
    window.addEventListener("keydown", onKey);
    return () => {
      closed = true;
      window.removeEventListener("keydown", onKey);
      if (timer) window.clearTimeout(timer);
      wsRef.current?.close();
    };
  }, []);

  const handleOrbClick = () => {
    if (state === "IDLE") {
      wsRef.current?.send(JSON.stringify({ type: "wake", source: "overlay" }));
    } else {
      wsRef.current?.send(JSON.stringify({ type: "cancel" }));
    }
  };

  const sendConfirm = (approved: boolean) => {
    wsRef.current?.send(
      JSON.stringify({
        type: "confirm",
        confirm_id: pendingConfirm?.id || null,
        approved,
      })
    );
  };

  return (
    <div className="overlay-root">
      {state === "AWAITING_AUTH" && pendingConfirm ? (
        <div className="overlay-auth-card">
          <div className="overlay-auth-summary">{pendingConfirm.summary}</div>
          <div className="overlay-auth-actions">
            <button className="btn btn-primary" onClick={() => sendConfirm(true)}>
              Confirm
            </button>
            <button className="btn btn-danger" onClick={() => sendConfirm(false)}>
              Cancel
            </button>
          </div>
        </div>
      ) : showCaptions && caption ? (
        <div className="overlay-caption">{caption}</div>
      ) : null}

      <FibonacciOrb
        size={196}
        state={state}
        rms={rms}
        themeKey={themeKey}
        onClick={handleOrbClick}
      />
    </div>
  );
};
