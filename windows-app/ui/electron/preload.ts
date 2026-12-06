import { contextBridge, ipcRenderer } from "electron";

contextBridge.exposeInMainWorld("jarvisDesktop", {
  backendBaseUrl: "http://127.0.0.1:8765",
  backendWsUrl: "ws://127.0.0.1:8765/ws/ui",
  windowControl: (action: "minimize" | "maximize" | "hide" | "quit") =>
    ipcRenderer.invoke("window:control", action),
  setOverlayVisible: (visible: boolean, clickThrough?: boolean) =>
    ipcRenderer.invoke("overlay:visibility", { visible, clickThrough: Boolean(clickThrough) }),
  setVisualOverlayState: (opts: {
    visible: boolean;
    monitorIndex?: number;
    interactive?: boolean;
  }) => ipcRenderer.invoke("visualOverlay:state", opts),
  setHotkey: (accelerator: string, enabled: boolean = true) =>
    ipcRenderer.invoke("desktop:setHotkey", { accelerator, enabled }),
  setPowerEnabled: (enabled: boolean) =>
    ipcRenderer.invoke("desktop:setPowerEnabled", Boolean(enabled)),
  setAutostart: (enabled: boolean) => ipcRenderer.invoke("desktop:setAutostart", enabled),
  getAutostart: () => ipcRenderer.invoke("desktop:getAutostart"),
  openExternal: (url: string) => ipcRenderer.invoke("desktop:openExternal", url),
  imageCanvasOpenOrUpdate: (canvas: Record<string, unknown>) =>
    ipcRenderer.invoke("imageCanvas:openOrUpdate", canvas),
  imageCanvasClose: (windowId?: string) => ipcRenderer.invoke("imageCanvas:close", windowId),
  imageCanvasSetBounds: (windowId: string, bounds: Record<string, unknown>) =>
    ipcRenderer.invoke("imageCanvas:setBounds", { windowId, bounds }),
  imageCanvasSetAlwaysOnTop: (windowId: string, pinned: boolean) =>
    ipcRenderer.invoke("imageCanvas:setAlwaysOnTop", { windowId, pinned }),
  imageCanvasSetTemporaryHidden: (hidden: boolean) =>
    ipcRenderer.invoke("imageCanvas:setTemporaryHidden", Boolean(hidden)),
  imageCanvasCopyPng: (payload: { windowId?: string; dataUrl?: string } | string) =>
    ipcRenderer.invoke("imageCanvas:copyPng", payload),
  webAppOpenOrUpdate: (app: Record<string, unknown>) =>
    ipcRenderer.invoke("webApp:openOrUpdate", app),
  webAppClose: (windowId?: string) => ipcRenderer.invoke("webApp:close", windowId),
  webAppSetBounds: (windowId: string, bounds: Record<string, unknown>) =>
    ipcRenderer.invoke("webApp:setBounds", { windowId, bounds }),
  webAppSetAlwaysOnTop: (windowId: string, pinned: boolean) =>
    ipcRenderer.invoke("webApp:setAlwaysOnTop", { windowId, pinned }),
  notesWindowOpenOrUpdate: (payload?: Record<string, unknown>) =>
    ipcRenderer.invoke("notesWindow:openOrUpdate", payload),
  notesWindowClose: () => ipcRenderer.invoke("notesWindow:close"),
  notesWindowSetBounds: (bounds: Record<string, unknown>) =>
    ipcRenderer.invoke("notesWindow:setBounds", bounds),
  notesWindowSetAlwaysOnTop: (pinned: boolean) =>
    ipcRenderer.invoke("notesWindow:setAlwaysOnTop", Boolean(pinned)),
  notesWindowSetTemporaryHidden: (hidden: boolean) =>
    ipcRenderer.invoke("notesWindow:setTemporaryHidden", Boolean(hidden)),
  onOpenQr: (cb: () => void) => {
    const handler = () => cb();
    ipcRenderer.on("hud:openQr", handler);
    return () => ipcRenderer.removeListener("hud:openQr", handler);
  },
});
