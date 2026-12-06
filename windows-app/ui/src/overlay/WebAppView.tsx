import React, { useCallback, useEffect, useRef, useState } from "react";
import {
  ChevronDown,
  LayoutGrid,
  Pin,
  PinOff,
  RefreshCw,
  Sparkles,
  Undo2,
  X,
} from "lucide-react";
import { resolveFinish } from "../theme/starkTheme";
import { WebAppMeta, WebAppPresetInfo } from "../types";

const BASE = window.jarvisDesktop?.backendBaseUrl || "http://127.0.0.1:8765";
const WS_URL = window.jarvisDesktop?.backendWsUrl || "ws://127.0.0.1:8765/ws/ui";

export const WebAppView: React.FC = () => {
  const params = new URLSearchParams(window.location.search);
  const windowId = (params.get("id") || "").trim();

  const [meta, setMeta] = useState<WebAppMeta | null>(null);
  const [presets, setPresets] = useState<WebAppPresetInfo[]>([]);
  const [html, setHtml] = useState<string>("");
  const [reloadNonce, setReloadNonce] = useState<number>(0);
  const [pinned, setPinned] = useState<boolean>(true);
  const [presetMenuOpen, setPresetMenuOpen] = useState<boolean>(false);
  const [busy, setBusy] = useState<boolean>(false);
  const [toast, setToast] = useState<string>("");

  const presetMenuRef = useRef<HTMLDivElement | null>(null);
  const toastTimerRef = useRef<number | null>(null);
  const wsRef = useRef<WebSocket | null>(null);
  const lastRevRef = useRef<number>(0);

  const showToast = useCallback((message: string) => {
    setToast(message);
    if (toastTimerRef.current) window.clearTimeout(toastTimerRef.current);
    toastTimerRef.current = window.setTimeout(() => setToast(""), 2200);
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

  const fetchHtml = useCallback(
    async (forceBump = false) => {
      if (!windowId) return;
      try {
        const res = await fetch(
          `${BASE}/web-app/${encodeURIComponent(windowId)}/html?t=${Date.now()}`,
          { cache: "no-store" }
        );
        if (!res.ok) return;
        const text = await res.text();
        setHtml(text);
        if (forceBump) {
          setReloadNonce((n) => n + 1);
        }
      } catch {
        // ignore transient fetch errors
      }
    },
    [windowId]
  );

  useEffect(() => {
    document.body.className = "web-app-body";
    applyTheme("JARVIS_AMBER");
    return () => {
      if (toastTimerRef.current) window.clearTimeout(toastTimerRef.current);
    };
  }, [applyTheme]);

  useEffect(() => {
    const onDocDown = (e: MouseEvent) => {
      const target = e.target as Node;
      if (presetMenuRef.current && !presetMenuRef.current.contains(target)) {
        setPresetMenuOpen(false);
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
        const [appRes, bootRes] = await Promise.all([
          fetch(`${BASE}/web-app`, { cache: "no-store" }),
          fetch(`${BASE}/ui/bootstrap`, { cache: "no-store" }).catch(() => null),
        ]);
        if (bootRes && bootRes.ok) {
          const bootData = await bootRes.json();
          if (!cancelled && bootData?.settings?.hud_color_theme) {
            applyTheme(bootData.settings.hud_color_theme);
          }
        }
        if (appRes.ok) {
          const data = await appRes.json();
          if (cancelled) return;
          if (Array.isArray(data.presets)) {
            setPresets(data.presets);
          }
          const found = (data.apps || []).find(
            (item: WebAppMeta) => item.window_id === windowId
          );
          if (found) {
            setMeta(found);
            setPinned(found.bounds?.pinned !== false);
            lastRevRef.current = found.revision || 1;
            await fetchHtml(true);
          }
        }
      } catch {
        // WS will hydrate on reconnect
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [windowId, applyTheme, fetchHtml]);

  useEffect(() => {
    if (!windowId) return;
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
            if (Array.isArray(msg.web_app_presets)) {
              setPresets(msg.web_app_presets);
            }
            if (Array.isArray(msg.web_apps)) {
              const found = msg.web_apps.find((w: WebAppMeta) => w.window_id === windowId);
              if (found) {
                setMeta(found);
                setPinned(found.bounds?.pinned !== false);
                if ((found.revision || 0) !== lastRevRef.current) {
                  lastRevRef.current = found.revision || 0;
                  void fetchHtml(true);
                }
              }
            }
          } else if (msg.type === "settings" && msg.settings?.hud_color_theme) {
            applyTheme(msg.settings.hud_color_theme);
          } else if (msg.type === "web_app_updated" && msg.app?.window_id === windowId) {
            const nextMeta = msg.app as WebAppMeta;
            setMeta(nextMeta);
            setPinned(nextMeta.bounds?.pinned !== false);
            if ((nextMeta.revision || 0) !== lastRevRef.current) {
              lastRevRef.current = nextMeta.revision || 0;
              void fetchHtml(true);
            }
          } else if (
            msg.type === "web_app_closed" &&
            (!msg.window_id || msg.window_id === windowId)
          ) {
            void window.jarvisDesktop?.webAppClose(windowId);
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
  }, [windowId, applyTheme, fetchHtml]);

  const handleSwitchPreset = async (presetId: string) => {
    if (!windowId || busy) return;
    setPresetMenuOpen(false);
    setBusy(true);
    try {
      const res = await fetch(`${BASE}/web-app/${encodeURIComponent(windowId)}/preset`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ preset: presetId }),
      });
      if (res.ok) {
        const data = await res.json();
        if (data.app) {
          setMeta(data.app);
          lastRevRef.current = data.app.revision || 0;
          await fetchHtml(true);
          showToast(`Switched to ${data.app.title}`);
        }
      }
    } finally {
      setBusy(false);
    }
  };

  const handleUndo = async () => {
    if (!windowId || busy || !meta?.can_undo) return;
    setBusy(true);
    try {
      const res = await fetch(`${BASE}/web-app/${encodeURIComponent(windowId)}/undo`, {
        method: "POST",
      });
      if (res.ok) {
        const data = await res.json();
        if (data.app) {
          setMeta(data.app);
          lastRevRef.current = data.app.revision || 0;
          await fetchHtml(true);
          showToast("Reverted last change");
        }
      }
    } finally {
      setBusy(false);
    }
  };

  const handleReload = async () => {
    if (!windowId || busy) return;
    setBusy(true);
    try {
      const res = await fetch(`${BASE}/web-app/${encodeURIComponent(windowId)}/reload`, {
        method: "POST",
      });
      if (res.ok) {
        const data = await res.json();
        if (data.app) {
          setMeta(data.app);
          lastRevRef.current = data.app.revision || 0;
        }
      }
      await fetchHtml(true);
      showToast("Reloaded");
    } finally {
      setBusy(false);
    }
  };

  const handleTogglePin = async () => {
    if (!windowId) return;
    const nextPinned = !pinned;
    setPinned(nextPinned);
    if (window.jarvisDesktop?.webAppSetAlwaysOnTop) {
      await window.jarvisDesktop.webAppSetAlwaysOnTop(windowId, nextPinned);
    }
    try {
      await fetch(`${BASE}/web-app/${encodeURIComponent(windowId)}/bounds`, {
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
    if (!windowId) return;
    try {
      await fetch(`${BASE}/web-app/${encodeURIComponent(windowId)}/close`, {
        method: "POST",
      });
    } catch {
      // ignore
    }
    if (window.jarvisDesktop?.webAppClose) {
      await window.jarvisDesktop.webAppClose(windowId);
    } else {
      window.close();
    }
  };

  const isPreset = meta?.kind === "preset" && Boolean(meta?.preset_id);

  return (
    <div className="wa-shell">
      <div className="wa-header">
        <div className="wa-header-left">
          <span className="wa-dot" />
          <span className="wa-title" title={meta?.title || "J.A.R.V.I.S. Mini-App"}>
            {meta?.title || "J.A.R.V.I.S. Mini-App"}
          </span>
          <span className={`wa-badge ${isPreset ? "preset" : "custom"}`}>
            {isPreset ? (
              <>
                <LayoutGrid size={9} />
                PRESET
              </>
            ) : (
              <>
                <Sparkles size={9} />
                CUSTOM
              </>
            )}
          </span>
        </div>

        <div className="wa-header-right">
          {presets.length > 0 && (
            <div className="wa-menu-wrap" ref={presetMenuRef}>
              <button
                type="button"
                className={`wa-preset-trigger ${presetMenuOpen ? "active" : ""}`}
                onClick={() => setPresetMenuOpen((o) => !o)}
                title="Switch built-in mini-app preset"
                disabled={busy}
              >
                <span>Apps</span>
                <ChevronDown size={11} />
              </button>
              {presetMenuOpen && (
                <div className="wa-popover">
                  {presets.map((p) => {
                    const active = meta?.preset_id === p.id;
                    return (
                      <button
                        key={p.id}
                        type="button"
                        className={`wa-popover-item ${active ? "active" : ""}`}
                        onClick={() => void handleSwitchPreset(p.id)}
                      >
                        <span className="wa-popover-label">{p.short_label}</span>
                        <span className="wa-popover-cat">{p.category}</span>
                      </button>
                    );
                  })}
                </div>
              )}
            </div>
          )}

          {meta?.can_undo && (
            <button
              type="button"
              className="wa-icon-btn"
              onClick={() => void handleUndo()}
              disabled={busy}
              title={`Undo last change (${meta.undo_depth} step${meta.undo_depth === 1 ? "" : "s"})`}
            >
              <Undo2 size={12} />
            </button>
          )}

          <button
            type="button"
            className="wa-icon-btn"
            onClick={() => void handleReload()}
            disabled={busy}
            title="Reload mini-app"
          >
            <RefreshCw size={12} />
          </button>

          <button
            type="button"
            className={`wa-icon-btn ${pinned ? "active" : ""}`}
            onClick={() => void handleTogglePin()}
            title={pinned ? "Pinned on top (click to unpin)" : "Pin on top"}
          >
            {pinned ? <Pin size={12} /> : <PinOff size={12} />}
          </button>

          <button
            type="button"
            className="wa-icon-btn wa-close-btn"
            onClick={() => void handleClose()}
            title="Close mini-app"
          >
            <X size={13} />
          </button>
        </div>
      </div>

      <div className="wa-stage">
        {html ? (
          <iframe
            key={`${windowId}_${meta?.revision || 0}_${reloadNonce}`}
            className="wa-iframe"
            title={meta?.title || "J.A.R.V.I.S. Mini-App"}
            sandbox="allow-scripts"
            srcDoc={html}
          />
        ) : (
          <div className="wa-loading">Initializing J.A.R.V.I.S. Mini-App…</div>
        )}
      </div>

      {toast && <div className="wa-toast">{toast}</div>}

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
