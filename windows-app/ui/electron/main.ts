import {
  app,
  BrowserWindow,
  clipboard,
  globalShortcut,
  ipcMain,
  Menu,
  nativeImage,
  screen,
  shell,
  Tray,
} from "electron";
import { ChildProcess, spawn, spawnSync } from "child_process";
import fs from "fs";
import http from "http";
import path from "path";

const PORT = Number(process.env.JARVIS_PORT || 8765);
const BASE_URL = `http://127.0.0.1:${PORT}`;
const DEV_VITE_URL = process.env.JARVIS_DEV_URL || "";
const START_MINIMIZED = process.argv.includes("--minimized");

let hudWindow: BrowserWindow | null = null;
let overlayWindow: BrowserWindow | null = null;
let overlayWantedVisible = false;
let overlayWantedClickThrough = false;
let overlayDestroyTimer: ReturnType<typeof setTimeout> | null = null;
let visualOverlayWindow: BrowserWindow | null = null;
let visualOverlayReady = false;
let lastVisualVisible = false;
let lastVisualMonitorIndex = 0;
let lastVisualInteractive = false;
const imageCanvasWindows = new Map<string, BrowserWindow>();
const imageCanvasBoundsSeq = new Map<string, number>();
const imageCanvasTempHidden = new Set<string>();
let isImageCanvasTempHidden = false;
const webAppWindows = new Map<string, BrowserWindow>();
const webAppBoundsSeq = new Map<string, number>();
let notesWindow: BrowserWindow | null = null;
let notesBoundsSeq = 0;
let isNotesWindowTempHidden = false;
let wasNotesWindowVisibleBeforeTempHide = false;
let tray: Tray | null = null;
let backendProc: ChildProcess | null = null;
let jarvisPowerEnabled = true;
let currentHotkey = "Alt+Space";
let hotkeyEnabled = false;
let refreshTrayMenu: (() => void) | null = null;
let isQuitting = false;

// Prevent multiple instances
const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on("second-instance", () => {
    showHudWindow();
  });
}

function getAssetPath(name: string): string {
  if (app.isPackaged) {
    return path.join(process.resourcesPath, "app.asar", "assets", name);
  }
  return path.join(__dirname, "..", "assets", name);
}

function createTrayIcon(): Electron.NativeImage {
  const pngPath = getAssetPath("tray.png");
  if (fs.existsSync(pngPath)) {
    const img = nativeImage.createFromPath(pngPath);
    if (!img.isEmpty()) return img.resize({ width: 16, height: 16 });
  }
  // Minimal inline amber SVG fallback so tray never breaks
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" width="32" height="32" viewBox="0 0 32 32">
    <circle cx="16" cy="16" r="14" fill="#000000" stroke="#F0B44C" stroke-width="2.5"/>
    <circle cx="16" cy="16" r="6" fill="#F0B44C"/>
    <circle cx="16" cy="16" r="2.5" fill="#FFF3D6"/>
  </svg>`;
  return nativeImage.createFromDataURL(
    "data:image/svg+xml;base64," + Buffer.from(svg).toString("base64")
  );
}

function httpGetJson(url: string): Promise<any> {
  return new Promise((resolve, reject) => {
    const req = http.get(url, { timeout: 1500 }, (res) => {
      let data = "";
      res.on("data", (chunk) => (data += chunk));
      res.on("end", () => {
        try {
          resolve(JSON.parse(data));
        } catch (err) {
          reject(err);
        }
      });
    });
    req.on("error", reject);
    req.on("timeout", () => {
      req.destroy();
      reject(new Error("timeout"));
    });
  });
}

function httpPostEmpty(url: string): Promise<void> {
  return new Promise((resolve) => {
    const req = http.request(url, { method: "POST", timeout: 2500 }, () => resolve());
    req.on("error", () => resolve());
    req.end();
  });
}

function httpPostJson(url: string, body: unknown): Promise<void> {
  return new Promise((resolve) => {
    const raw = JSON.stringify(body);
    const req = http.request(
      url,
      {
        method: "POST",
        timeout: 2500,
        headers: {
          "Content-Type": "application/json",
          "Content-Length": Buffer.byteLength(raw),
        },
      },
      (res) => {
        res.resume();
        resolve();
      }
    );
    req.on("error", () => resolve());
    req.write(raw);
    req.end();
  });
}

function httpGetBuffer(url: string): Promise<Buffer> {
  return new Promise((resolve, reject) => {
    const req = http.get(url, { timeout: 4000 }, (res) => {
      if ((res.statusCode || 500) >= 400) {
        res.resume();
        reject(new Error(`HTTP ${res.statusCode}`));
        return;
      }
      const chunks: Buffer[] = [];
      res.on("data", (chunk: Buffer | string) => {
        chunks.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk));
      });
      res.on("end", () => resolve(Buffer.concat(chunks)));
    });
    req.on("error", reject);
    req.on("timeout", () => {
      req.destroy();
      reject(new Error("timeout"));
    });
  });
}

async function waitForBackend(timeoutMs = 18000): Promise<boolean> {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      const h = await httpGetJson(`${BASE_URL}/health`);
      if (h && h.status === "online") return true;
    } catch {
      // retry
    }
    await new Promise((r) => setTimeout(r, 300));
  }
  return false;
}

async function ensureBackendRunning(): Promise<void> {
  if (process.env.JARVIS_EXTERNAL_BACKEND === "1") {
    await waitForBackend(12000);
    return;
  }
  try {
    const h = await httpGetJson(`${BASE_URL}/health`);
    if (h && h.status === "online") {
      return; // Already running externally
    }
  } catch {
    // Spawn local sidecar
  }

  if (app.isPackaged) {
    const exePath = path.join(process.resourcesPath, "backend", "jarvis-backend.exe");
    if (fs.existsSync(exePath)) {
      backendProc = spawn(exePath, [], {
        env: { ...process.env, JARVIS_PORT: String(PORT) },
        windowsHide: true,
        stdio: "ignore",
      });
    }
  } else {
    const backendDir = path.resolve(__dirname, "..", "..", "backend");
    const venvPy = path.join(backendDir, ".venv", "Scripts", "python.exe");
    const pythonCmd = fs.existsSync(venvPy) ? venvPy : "python";
    backendProc = spawn(pythonCmd, ["-m", "jarvis_win.main"], {
      cwd: backendDir,
      env: { ...process.env, JARVIS_PORT: String(PORT), PYTHONUNBUFFERED: "1" },
      windowsHide: true,
      stdio: "inherit",
    });
  }

  await waitForBackend(18000);
}

function viewUrl(
  view: "hud" | "overlay" | "visual" | "image-canvas" | "web-app" | "notes-window",
  id?: string
): string {
  const qs = id ? `view=${view}&id=${encodeURIComponent(id)}` : `view=${view}`;
  if (DEV_VITE_URL) {
    return `${DEV_VITE_URL}/?${qs}`;
  }
  const indexHtml = path.join(__dirname, "..", "dist", "index.html");
  return `file://${indexHtml.replace(/\\/g, "/")}?${qs}`;
}

function reportHudVisibility(visible: boolean): void {
  void httpPostJson(`${BASE_URL}/ui/hud-visible`, { visible: Boolean(visible) });
}

function createHudWindow(): BrowserWindow {
  const win = new BrowserWindow({
    width: 1020,
    height: 740,
    minWidth: 820,
    minHeight: 600,
    show: false,
    backgroundColor: "#000000",
    frame: false,
    titleBarStyle: "hidden",
    title: "J.A.R.V.I.S.",
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });

  win.loadURL(viewUrl("hud"));

  win.on("show", () => {
    reportHudVisibility(true);
  });

  win.on("restore", () => {
    reportHudVisibility(true);
  });

  win.on("hide", () => {
    reportHudVisibility(false);
  });

  win.on("minimize", () => {
    reportHudVisibility(false);
  });

  win.on("close", (e) => {
    reportHudVisibility(false);
    if (!isQuitting) {
      e.preventDefault();
      win.hide();
    }
  });

  win.once("ready-to-show", () => {
    if (!START_MINIMIZED) {
      win.show();
    }
  });

  return win;
}

function positionOverlayBottomCenter(win: BrowserWindow): void {
  const cursorPt = screen.getCursorScreenPoint();
  const display = screen.getDisplayNearestPoint(cursorPt) || screen.getPrimaryDisplay();
  const area = display.workArea;
  const w = 400;
  const h = 390;
  const x = Math.round(area.x + (area.width - w) / 2);
  const y = Math.round(area.y + area.height - h - 18);
  win.setBounds({ x, y, width: w, height: h });
}

function destroyOverlayWindow(): void {
  overlayWantedVisible = false;
  if (overlayDestroyTimer) {
    clearTimeout(overlayDestroyTimer);
    overlayDestroyTimer = null;
  }
  const win = overlayWindow;
  overlayWindow = null;
  if (win && !win.isDestroyed()) {
    win.destroy();
  }
}

function createOverlayWindow(): BrowserWindow {
  const win = new BrowserWindow({
    width: 400,
    height: 390,
    transparent: true,
    backgroundColor: "#00000000",
    frame: false,
    resizable: false,
    movable: false,
    minimizable: false,
    maximizable: false,
    fullscreenable: false,
    skipTaskbar: true,
    alwaysOnTop: true,
    hasShadow: false,
    focusable: false,
    show: false,
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });

  win.setAlwaysOnTop(true, "pop-up-menu");
  positionOverlayBottomCenter(win);
  win.once("ready-to-show", () => {
    if (win.isDestroyed() || !jarvisPowerEnabled || !overlayWantedVisible) return;
    positionOverlayBottomCenter(win);
    win.setIgnoreMouseEvents(overlayWantedClickThrough, { forward: true });
    win.showInactive();
  });
  win.on("closed", () => {
    if (overlayWindow === win) {
      overlayWindow = null;
    }
  });
  win.loadURL(viewUrl("overlay"));
  return win;
}

function showOverlayWindow(clickThrough: boolean): void {
  if (!jarvisPowerEnabled) return;
  if (overlayDestroyTimer) {
    clearTimeout(overlayDestroyTimer);
    overlayDestroyTimer = null;
  }
  overlayWantedVisible = true;
  overlayWantedClickThrough = Boolean(clickThrough);
  if (!overlayWindow || overlayWindow.isDestroyed()) {
    overlayWindow = createOverlayWindow();
    return;
  }
  positionOverlayBottomCenter(overlayWindow);
  overlayWindow.setIgnoreMouseEvents(overlayWantedClickThrough, { forward: true });
  if (!overlayWindow.isVisible()) {
    overlayWindow.showInactive();
  }
}

function resolveTargetDisplay(monitorIndex?: number): Electron.Display {
  const all = screen.getAllDisplays();
  if (typeof monitorIndex === "number" && monitorIndex >= 1 && all.length > 0) {
    // Match backend _describe_monitors(): sort left-to-right, then top-to-bottom (1-based)
    const sorted = [...all].sort(
      (a, b) => a.bounds.x - b.bounds.x || a.bounds.y - b.bounds.y
    );
    if (monitorIndex <= sorted.length) {
      return sorted[monitorIndex - 1];
    }
    return screen.getPrimaryDisplay();
  }
  const cursorPt = screen.getCursorScreenPoint();
  return screen.getDisplayNearestPoint(cursorPt) || screen.getPrimaryDisplay();
}

function positionVisualOverlayWindow(win: BrowserWindow, monitorIndex?: number): void {
  const display = resolveTargetDisplay(monitorIndex);
  const b = display.bounds;
  const target = {
    x: Math.round(b.x),
    y: Math.round(b.y),
    width: Math.round(b.width),
    height: Math.round(b.height),
  };
  const cur = win.getBounds();
  if (
    cur.x !== target.x ||
    cur.y !== target.y ||
    cur.width !== target.width ||
    cur.height !== target.height
  ) {
    win.setBounds(target);
  }
}

function destroyVisualOverlayWindow(): void {
  visualOverlayReady = false;
  lastVisualVisible = false;
  lastVisualInteractive = false;
  const win = visualOverlayWindow;
  visualOverlayWindow = null;
  if (win && !win.isDestroyed()) {
    win.destroy();
  }
}

function createVisualOverlayWindow(monitorIndex = 0): BrowserWindow {
  visualOverlayReady = false;
  const display = resolveTargetDisplay(monitorIndex);
  const b = display.bounds;
  const win = new BrowserWindow({
    x: Math.round(b.x),
    y: Math.round(b.y),
    width: Math.round(b.width),
    height: Math.round(b.height),
    transparent: true,
    backgroundColor: "#00000000",
    frame: false,
    resizable: false,
    movable: false,
    minimizable: false,
    maximizable: false,
    fullscreenable: false,
    skipTaskbar: true,
    alwaysOnTop: true,
    hasShadow: false,
    focusable: false,
    show: false,
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });

  win.setAlwaysOnTop(true, "pop-up-menu");
  win.setIgnoreMouseEvents(true, { forward: true });
  win.once("ready-to-show", () => {
    if (win.isDestroyed() || !jarvisPowerEnabled || !lastVisualVisible) return;
    visualOverlayReady = true;
    positionVisualOverlayWindow(win, lastVisualMonitorIndex);
    win.setFocusable(lastVisualInteractive);
    win.setIgnoreMouseEvents(!lastVisualInteractive, { forward: true });
    win.showInactive();
  });
  win.on("closed", () => {
    if (visualOverlayWindow === win) {
      visualOverlayWindow = null;
      visualOverlayReady = false;
    }
  });
  win.loadURL(viewUrl("visual"));
  return win;
}

interface ImageCanvasBoundsInput {
  x?: number | null;
  y?: number | null;
  width?: number | null;
  height?: number | null;
  position?: string | null;
  pinned?: boolean;
  bounds_seq?: number;
}

interface ImageCanvasMetaInput {
  window_id: string;
  title?: string;
  bounds?: ImageCanvasBoundsInput;
}

function clampNum(v: number, lo: number, hi: number): number {
  return Math.max(lo, Math.min(hi, v));
}

function computeImageCanvasBounds(
  bounds?: ImageCanvasBoundsInput,
  existingWin?: BrowserWindow | null,
  cascadeIndex = 0
): Electron.Rectangle {
  const display =
    existingWin && !existingWin.isDestroyed()
      ? screen.getDisplayMatching(existingWin.getBounds())
      : screen.getDisplayNearestPoint(screen.getCursorScreenPoint()) || screen.getPrimaryDisplay();
  const area = display.workArea;
  const maxW = Math.max(280, Math.min(1400, area.width - 24));
  const maxH = Math.max(230, Math.min(1000, area.height - 24));
  const curBounds = existingWin && !existingWin.isDestroyed() ? existingWin.getBounds() : null;

  const width = Math.round(
    clampNum(
      typeof bounds?.width === "number" && Number.isFinite(bounds.width)
        ? bounds.width
        : curBounds?.width || 460,
      280,
      maxW
    )
  );
  const height = Math.round(
    clampNum(
      typeof bounds?.height === "number" && Number.isFinite(bounds.height)
        ? bounds.height
        : curBounds?.height || 360,
      230,
      maxH
    )
  );

  let x: number;
  let y: number;
  if (
    typeof bounds?.x === "number" &&
    Number.isFinite(bounds.x) &&
    typeof bounds?.y === "number" &&
    Number.isFinite(bounds.y)
  ) {
    x = Math.round(bounds.x);
    y = Math.round(bounds.y);
  } else {
    const pos = String(bounds?.position || "top_right").toLowerCase();
    const margin = 24;
    const cascade = (cascadeIndex % 4) * 28;
    if (pos === "top_left") {
      x = area.x + margin + cascade;
      y = area.y + margin + cascade;
    } else if (pos === "bottom_right") {
      x = area.x + area.width - width - margin - cascade;
      y = area.y + area.height - height - margin - cascade;
    } else if (pos === "bottom_left") {
      x = area.x + margin + cascade;
      y = area.y + area.height - height - margin - cascade;
    } else if (pos === "center") {
      x = area.x + Math.round((area.width - width) / 2) + cascade;
      y = area.y + Math.round((area.height - height) / 2) + cascade;
    } else {
      // top_right default
      x = area.x + area.width - width - margin - cascade;
      y = area.y + margin + cascade;
    }
  }

  x = Math.round(clampNum(x, area.x, area.x + Math.max(0, area.width - width)));
  y = Math.round(clampNum(y, area.y, area.y + Math.max(0, area.height - height)));
  return { x, y, width, height };
}

function openOrUpdateImageCanvasWindow(meta: ImageCanvasMetaInput): void {
  const windowId = String(meta?.window_id || "").trim();
  if (!windowId) return;

  const pinned = meta?.bounds?.pinned !== false;
  const incomingSeq = Number(meta?.bounds?.bounds_seq || 1);
  const existing = imageCanvasWindows.get(windowId);

  if (existing && !existing.isDestroyed()) {
    if (meta.title) {
      existing.setTitle(meta.title);
    }
    existing.setAlwaysOnTop(pinned, pinned ? "floating" : "normal");
    const lastSeq = imageCanvasBoundsSeq.get(windowId) || 0;
    if (incomingSeq > lastSeq) {
      imageCanvasBoundsSeq.set(windowId, incomingSeq);
      const nextBounds = computeImageCanvasBounds(meta.bounds, existing, 0);
      existing.setBounds(nextBounds);
    }
    if (!isImageCanvasTempHidden && !existing.isVisible()) {
      existing.showInactive();
    }
    return;
  }

  const cascadeIdx = imageCanvasWindows.size;
  const initialBounds = computeImageCanvasBounds(meta.bounds, null, cascadeIdx);
  const win = new BrowserWindow({
    x: initialBounds.x,
    y: initialBounds.y,
    width: initialBounds.width,
    height: initialBounds.height,
    minWidth: 280,
    minHeight: 230,
    frame: false,
    resizable: true,
    movable: true,
    minimizable: false,
    maximizable: false,
    fullscreenable: false,
    alwaysOnTop: pinned,
    skipTaskbar: false,
    backgroundColor: "#07090d",
    hasShadow: true,
    show: false,
    title: meta.title || "J.A.R.V.I.S. Image Canvas",
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });

  win.setAlwaysOnTop(pinned, pinned ? "floating" : "normal");
  imageCanvasWindows.set(windowId, win);
  imageCanvasBoundsSeq.set(windowId, incomingSeq);

  let boundsSyncTimer: ReturnType<typeof setTimeout> | null = null;
  const scheduleBoundsSync = () => {
    if (boundsSyncTimer) clearTimeout(boundsSyncTimer);
    boundsSyncTimer = setTimeout(() => {
      if (win.isDestroyed()) return;
      const b = win.getBounds();
      void httpPostJson(`${BASE_URL}/image-canvas/${encodeURIComponent(windowId)}/bounds`, {
        x: b.x,
        y: b.y,
        width: b.width,
        height: b.height,
        broadcast: false,
      });
    }, 320);
  };
  win.on("moved", scheduleBoundsSync);
  win.on("resized", scheduleBoundsSync);

  win.once("ready-to-show", () => {
    if (!win.isDestroyed() && !isImageCanvasTempHidden) {
      win.showInactive();
    }
  });

  win.on("closed", () => {
    if (boundsSyncTimer) clearTimeout(boundsSyncTimer);
    imageCanvasWindows.delete(windowId);
    imageCanvasBoundsSeq.delete(windowId);
    imageCanvasTempHidden.delete(windowId);
  });

  win.loadURL(viewUrl("image-canvas", windowId));
}

function closeImageCanvasWindow(windowId?: string): void {
  const cleanId = String(windowId || "").trim();
  if (cleanId) {
    const win = imageCanvasWindows.get(cleanId);
    imageCanvasWindows.delete(cleanId);
    imageCanvasBoundsSeq.delete(cleanId);
    imageCanvasTempHidden.delete(cleanId);
    if (win && !win.isDestroyed()) {
      win.destroy();
    }
    return;
  }
  for (const [wid, win] of Array.from(imageCanvasWindows.entries())) {
    imageCanvasWindows.delete(wid);
    imageCanvasBoundsSeq.delete(wid);
    imageCanvasTempHidden.delete(wid);
    if (win && !win.isDestroyed()) {
      win.destroy();
    }
  }
}

interface WebAppBoundsInput {
  x?: number | null;
  y?: number | null;
  width?: number | null;
  height?: number | null;
  position?: string | null;
  pinned?: boolean;
  bounds_seq?: number;
}

interface WebAppMetaInput {
  window_id: string;
  title?: string;
  bounds?: WebAppBoundsInput;
}

function computeWebAppBounds(
  bounds?: WebAppBoundsInput,
  existingWin?: BrowserWindow | null,
  cascadeIndex = 0
): Electron.Rectangle {
  const display =
    existingWin && !existingWin.isDestroyed()
      ? screen.getDisplayMatching(existingWin.getBounds())
      : screen.getDisplayNearestPoint(screen.getCursorScreenPoint()) || screen.getPrimaryDisplay();
  const area = display.workArea;
  const maxW = Math.max(260, Math.min(1280, area.width - 24));
  const maxH = Math.max(220, Math.min(960, area.height - 24));
  const curBounds = existingWin && !existingWin.isDestroyed() ? existingWin.getBounds() : null;

  const width = Math.round(
    clampNum(
      typeof bounds?.width === "number" && Number.isFinite(bounds.width)
        ? bounds.width
        : curBounds?.width || 380,
      260,
      maxW
    )
  );
  const height = Math.round(
    clampNum(
      typeof bounds?.height === "number" && Number.isFinite(bounds.height)
        ? bounds.height
        : curBounds?.height || 440,
      220,
      maxH
    )
  );

  let x: number;
  let y: number;
  if (
    typeof bounds?.x === "number" &&
    Number.isFinite(bounds.x) &&
    typeof bounds?.y === "number" &&
    Number.isFinite(bounds.y)
  ) {
    x = Math.round(bounds.x);
    y = Math.round(bounds.y);
  } else {
    const pos = String(bounds?.position || "top_right").toLowerCase();
    const margin = 24;
    const cascade = (cascadeIndex % 4) * 28;
    if (pos === "top_left") {
      x = area.x + margin + cascade;
      y = area.y + margin + cascade;
    } else if (pos === "bottom_right") {
      x = area.x + area.width - width - margin - cascade;
      y = area.y + area.height - height - margin - cascade;
    } else if (pos === "bottom_left") {
      x = area.x + margin + cascade;
      y = area.y + area.height - height - margin - cascade;
    } else if (pos === "center") {
      x = area.x + Math.round((area.width - width) / 2) + cascade;
      y = area.y + Math.round((area.height - height) / 2) + cascade;
    } else {
      x = area.x + area.width - width - margin - cascade;
      y = area.y + margin + cascade;
    }
  }

  x = Math.round(clampNum(x, area.x, area.x + Math.max(0, area.width - width)));
  y = Math.round(clampNum(y, area.y, area.y + Math.max(0, area.height - height)));
  return { x, y, width, height };
}

function openOrUpdateWebAppWindow(meta: WebAppMetaInput): void {
  const windowId = String(meta?.window_id || "").trim();
  if (!windowId) return;

  const pinned = meta?.bounds?.pinned !== false;
  const incomingSeq = Number(meta?.bounds?.bounds_seq || 1);
  const existing = webAppWindows.get(windowId);

  if (existing && !existing.isDestroyed()) {
    if (meta.title) {
      existing.setTitle(meta.title);
    }
    existing.setAlwaysOnTop(pinned, pinned ? "floating" : "normal");
    const lastSeq = webAppBoundsSeq.get(windowId) || 0;
    if (incomingSeq > lastSeq) {
      webAppBoundsSeq.set(windowId, incomingSeq);
      const nextBounds = computeWebAppBounds(meta.bounds, existing, 0);
      existing.setBounds(nextBounds);
    }
    if (!existing.isVisible()) {
      existing.showInactive();
    }
    return;
  }

  const cascadeIdx = webAppWindows.size;
  const initialBounds = computeWebAppBounds(meta.bounds, null, cascadeIdx);
  const win = new BrowserWindow({
    x: initialBounds.x,
    y: initialBounds.y,
    width: initialBounds.width,
    height: initialBounds.height,
    minWidth: 260,
    minHeight: 220,
    frame: false,
    resizable: true,
    movable: true,
    minimizable: false,
    maximizable: false,
    fullscreenable: false,
    alwaysOnTop: pinned,
    skipTaskbar: false,
    backgroundColor: "#070a10",
    hasShadow: true,
    show: false,
    title: meta.title || "J.A.R.V.I.S. Mini-App",
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });

  win.setAlwaysOnTop(pinned, pinned ? "floating" : "normal");
  webAppWindows.set(windowId, win);
  webAppBoundsSeq.set(windowId, incomingSeq);

  let boundsSyncTimer: ReturnType<typeof setTimeout> | null = null;
  const scheduleBoundsSync = () => {
    if (boundsSyncTimer) clearTimeout(boundsSyncTimer);
    boundsSyncTimer = setTimeout(() => {
      if (win.isDestroyed()) return;
      const b = win.getBounds();
      void httpPostJson(`${BASE_URL}/web-app/${encodeURIComponent(windowId)}/bounds`, {
        x: b.x,
        y: b.y,
        width: b.width,
        height: b.height,
        broadcast: false,
      });
    }, 320);
  };
  win.on("moved", scheduleBoundsSync);
  win.on("resized", scheduleBoundsSync);

  win.once("ready-to-show", () => {
    if (!win.isDestroyed()) {
      win.showInactive();
    }
  });

  win.on("closed", () => {
    if (boundsSyncTimer) clearTimeout(boundsSyncTimer);
    webAppWindows.delete(windowId);
    webAppBoundsSeq.delete(windowId);
  });

  win.loadURL(viewUrl("web-app", windowId));
}

function closeWebAppWindow(windowId?: string): void {
  const cleanId = String(windowId || "").trim();
  if (cleanId) {
    const win = webAppWindows.get(cleanId);
    webAppWindows.delete(cleanId);
    webAppBoundsSeq.delete(cleanId);
    if (win && !win.isDestroyed()) {
      win.destroy();
    }
    return;
  }
  for (const [wid, win] of Array.from(webAppWindows.entries())) {
    webAppWindows.delete(wid);
    webAppBoundsSeq.delete(wid);
    if (win && !win.isDestroyed()) {
      win.destroy();
    }
  }
}

interface NotesWindowBoundsInput {
  x?: number | null;
  y?: number | null;
  width?: number | null;
  height?: number | null;
  position?: string | null;
  pinned?: boolean;
  bounds_seq?: number;
}

interface NotesWindowPayloadInput {
  title?: string;
  active_note?: { title?: string } | null;
  bounds?: NotesWindowBoundsInput;
}

function computeNotesWindowBounds(
  bounds?: NotesWindowBoundsInput,
  existingWin?: BrowserWindow | null
): Electron.Rectangle {
  const display =
    existingWin && !existingWin.isDestroyed()
      ? screen.getDisplayMatching(existingWin.getBounds())
      : screen.getDisplayNearestPoint(screen.getCursorScreenPoint()) || screen.getPrimaryDisplay();
  const area = display.workArea;
  const maxW = Math.max(280, Math.min(1280, area.width - 24));
  const maxH = Math.max(240, Math.min(960, area.height - 24));
  const curBounds = existingWin && !existingWin.isDestroyed() ? existingWin.getBounds() : null;

  const width = Math.round(
    clampNum(
      typeof bounds?.width === "number" && Number.isFinite(bounds.width)
        ? bounds.width
        : curBounds?.width || 420,
      280,
      maxW
    )
  );
  const height = Math.round(
    clampNum(
      typeof bounds?.height === "number" && Number.isFinite(bounds.height)
        ? bounds.height
        : curBounds?.height || 500,
      240,
      maxH
    )
  );

  let x: number;
  let y: number;
  if (
    typeof bounds?.x === "number" &&
    Number.isFinite(bounds.x) &&
    typeof bounds?.y === "number" &&
    Number.isFinite(bounds.y)
  ) {
    x = Math.round(bounds.x);
    y = Math.round(bounds.y);
  } else {
    const pos = String(bounds?.position || "top_right").toLowerCase();
    const margin = 24;
    if (pos === "top_left") {
      x = area.x + margin;
      y = area.y + margin;
    } else if (pos === "bottom_right") {
      x = area.x + area.width - width - margin;
      y = area.y + area.height - height - margin;
    } else if (pos === "bottom_left") {
      x = area.x + margin;
      y = area.y + area.height - height - margin;
    } else if (pos === "center") {
      x = area.x + Math.round((area.width - width) / 2);
      y = area.y + Math.round((area.height - height) / 2);
    } else {
      x = area.x + area.width - width - margin;
      y = area.y + margin;
    }
  }

  x = Math.round(clampNum(x, area.x, area.x + Math.max(0, area.width - width)));
  y = Math.round(clampNum(y, area.y, area.y + Math.max(0, area.height - height)));
  return { x, y, width, height };
}

function openOrUpdateNotesWindow(payload?: NotesWindowPayloadInput): void {
  const pinned = payload?.bounds?.pinned !== false;
  const incomingSeq = Number(payload?.bounds?.bounds_seq || 1);
  const resolvedTitle =
    payload?.active_note?.title || payload?.title || "J.A.R.V.I.S. Smart Notes";

  if (notesWindow && !notesWindow.isDestroyed()) {
    notesWindow.setTitle(resolvedTitle);
    notesWindow.setAlwaysOnTop(pinned, pinned ? "floating" : "normal");
    if (incomingSeq > notesBoundsSeq) {
      notesBoundsSeq = incomingSeq;
      const nextBounds = computeNotesWindowBounds(payload?.bounds, notesWindow);
      notesWindow.setBounds(nextBounds);
    }
    if (!isNotesWindowTempHidden && !notesWindow.isVisible()) {
      notesWindow.showInactive();
    }
    return;
  }

  const initialBounds = computeNotesWindowBounds(payload?.bounds, null);
  const win = new BrowserWindow({
    x: initialBounds.x,
    y: initialBounds.y,
    width: initialBounds.width,
    height: initialBounds.height,
    minWidth: 280,
    minHeight: 240,
    frame: false,
    resizable: true,
    movable: true,
    minimizable: false,
    maximizable: false,
    fullscreenable: false,
    alwaysOnTop: pinned,
    skipTaskbar: false,
    backgroundColor: "#070a10",
    hasShadow: true,
    show: false,
    title: resolvedTitle,
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });

  win.setAlwaysOnTop(pinned, pinned ? "floating" : "normal");
  notesWindow = win;
  notesBoundsSeq = incomingSeq;

  let boundsSyncTimer: ReturnType<typeof setTimeout> | null = null;
  const scheduleBoundsSync = () => {
    if (boundsSyncTimer) clearTimeout(boundsSyncTimer);
    boundsSyncTimer = setTimeout(() => {
      if (win.isDestroyed()) return;
      const b = win.getBounds();
      void httpPostJson(`${BASE_URL}/notes-window/bounds`, {
        x: b.x,
        y: b.y,
        width: b.width,
        height: b.height,
        broadcast: false,
      });
    }, 320);
  };
  win.on("moved", scheduleBoundsSync);
  win.on("resized", scheduleBoundsSync);

  win.once("ready-to-show", () => {
    if (!win.isDestroyed() && !isNotesWindowTempHidden) {
      win.showInactive();
    }
  });

  win.on("closed", () => {
    if (boundsSyncTimer) clearTimeout(boundsSyncTimer);
    if (notesWindow === win) {
      notesWindow = null;
      notesBoundsSeq = 0;
      wasNotesWindowVisibleBeforeTempHide = false;
    }
  });

  win.loadURL(viewUrl("notes-window"));
}

function closeNotesWindow(): void {
  const win = notesWindow;
  notesWindow = null;
  notesBoundsSeq = 0;
  wasNotesWindowVisibleBeforeTempHide = false;
  if (win && !win.isDestroyed()) {
    win.destroy();
  }
}

function showHudWindow(): void {
  if (!hudWindow || hudWindow.isDestroyed()) {
    hudWindow = createHudWindow();
  }
  if (hudWindow.isMinimized()) hudWindow.restore();
  hudWindow.show();
  hudWindow.focus();
}

function registerHotkey(accel: string, enabled: boolean): boolean {
  try {
    globalShortcut.unregisterAll();
    const cleaned = (accel || "Alt+Space").trim() || "Alt+Space";
    currentHotkey = cleaned;
    hotkeyEnabled = Boolean(enabled);
    if (!hotkeyEnabled || !jarvisPowerEnabled) {
      refreshTrayMenu?.();
      return true;
    }
    const ok = globalShortcut.register(cleaned, () => {
      if (!jarvisPowerEnabled) return;
      showOverlayWindow(false);
      void httpPostEmpty(`${BASE_URL}/ui/wake`);
    });
    if (!ok) {
      hotkeyEnabled = false;
    }
    refreshTrayMenu?.();
    return ok;
  } catch {
    hotkeyEnabled = false;
    refreshTrayMenu?.();
    return false;
  }
}

function applyPowerStateInElectron(enabled: boolean): boolean {
  jarvisPowerEnabled = Boolean(enabled);
  if (!jarvisPowerEnabled) {
    destroyOverlayWindow();
    destroyVisualOverlayWindow();
    closeImageCanvasWindow();
    closeWebAppWindow();
    closeNotesWindow();
    globalShortcut.unregisterAll();
    tray?.setToolTip("J.A.R.V.I.S. for Windows — OFF (Gaming / Anti-Cheat Safe)");
    refreshTrayMenu?.();
    return false;
  }
  if (hotkeyEnabled) {
    registerHotkey(currentHotkey, true);
  } else {
    globalShortcut.unregisterAll();
  }
  tray?.setToolTip("J.A.R.V.I.S. for Windows — Standing By");
  refreshTrayMenu?.();
  return true;
}

function terminateBackendProcessTree(): void {
  const proc = backendProc;
  backendProc = null;
  if (!proc) return;
  const pid = proc.pid;
  if (process.platform === "win32" && typeof pid === "number" && pid > 0) {
    try {
      spawnSync("taskkill", ["/PID", String(pid), "/T", "/F"], { windowsHide: true });
    } catch {
      // fall through to proc.kill()
    }
  }
  if (!proc.killed) {
    try {
      proc.kill();
    } catch {
      // ignore
    }
  }
}

function setupTray(): void {
  tray = new Tray(createTrayIcon());
  tray.setToolTip(
    jarvisPowerEnabled
      ? "J.A.R.V.I.S. for Windows — Standing By"
      : "J.A.R.V.I.S. for Windows — OFF (Gaming / Anti-Cheat Safe)"
  );

  const rebuildMenu = () => {
    const login = app.getLoginItemSettings();
    const summonLabel = hotkeyEnabled
      ? `Summon J.A.R.V.I.S. (${currentHotkey})`
      : "Summon J.A.R.V.I.S.";
    const menu = Menu.buildFromTemplate([
      {
        label: jarvisPowerEnabled
          ? "Turn J.A.R.V.I.S. OFF (Anti-Cheat Safe)"
          : "Turn J.A.R.V.I.S. ON",
        click: () => {
          const nextEnabled = !jarvisPowerEnabled;
          applyPowerStateInElectron(nextEnabled);
          void httpPostJson(`${BASE_URL}/ui/power`, { enabled: nextEnabled });
        },
      },
      { type: "separator" },
      {
        label: summonLabel,
        enabled: jarvisPowerEnabled,
        click: () => {
          if (!jarvisPowerEnabled) return;
          showOverlayWindow(false);
          void httpPostEmpty(`${BASE_URL}/ui/wake`);
        },
      },
      {
        label: "Open HUD & Settings",
        click: () => showHudWindow(),
      },
      {
        label: "Link Phone via QR Code",
        click: () => {
          showHudWindow();
          setTimeout(() => hudWindow?.webContents.send("hud:openQr"), 150);
        },
      },
      { type: "separator" },
      {
        label: "Launch Minimized at Windows Login",
        type: "checkbox",
        checked: Boolean(login.openAtLogin),
        click: (item) => {
          app.setLoginItemSettings({
            openAtLogin: item.checked,
            args: ["--minimized"],
          });
          rebuildMenu();
        },
      },
      { type: "separator" },
      {
        label: "Quit J.A.R.V.I.S. Completely",
        click: () => {
          isQuitting = true;
          app.quit();
        },
      },
    ]);
    tray?.setContextMenu(menu);
  };

  refreshTrayMenu = rebuildMenu;
  rebuildMenu();
  tray.on("click", () => showHudWindow());
}

ipcMain.handle("window:control", (_e, action: string) => {
  if (action === "quit") {
    isQuitting = true;
    app.quit();
    return;
  }
  if (!hudWindow || hudWindow.isDestroyed()) return;
  if (action === "minimize") hudWindow.minimize();
  else if (action === "maximize") {
    if (hudWindow.isMaximized()) hudWindow.unmaximize();
    else hudWindow.maximize();
  } else if (action === "hide") hudWindow.hide();
});

ipcMain.handle("desktop:setPowerEnabled", (_e, enabled: boolean) => {
  return applyPowerStateInElectron(Boolean(enabled));
});

ipcMain.handle("overlay:visibility", (_e, opts: { visible: boolean; clickThrough: boolean }) => {
  if (opts?.visible) {
    if (!jarvisPowerEnabled) return;
    showOverlayWindow(Boolean(opts.clickThrough));
  } else {
    overlayWantedVisible = false;
    if (overlayWindow && !overlayWindow.isDestroyed()) {
      overlayWindow.hide();
      if (overlayDestroyTimer) clearTimeout(overlayDestroyTimer);
      overlayDestroyTimer = setTimeout(() => {
        overlayDestroyTimer = null;
        if (!overlayWantedVisible) {
          destroyOverlayWindow();
        }
      }, 1200);
    }
  }
});

ipcMain.handle(
  "visualOverlay:state",
  (
    _e,
    opts: { visible: boolean; monitorIndex?: number; interactive?: boolean }
  ) => {
    const visible = Boolean(opts?.visible);
    if (!visible) {
      destroyVisualOverlayWindow();
      return;
    }
    if (!jarvisPowerEnabled) return;

    const monitorIndex = typeof opts?.monitorIndex === "number" ? opts.monitorIndex : 0;
    const prevInteractive = lastVisualInteractive;
    const interactive =
      typeof opts?.interactive === "boolean" ? opts.interactive : lastVisualInteractive;
    const monitorChanged = monitorIndex !== lastVisualMonitorIndex;
    lastVisualVisible = true;
    lastVisualMonitorIndex = monitorIndex;
    lastVisualInteractive = interactive;

    if (!visualOverlayWindow || visualOverlayWindow.isDestroyed()) {
      visualOverlayWindow = createVisualOverlayWindow(monitorIndex);
      return;
    }

    // Reuse already-open visualOverlayWindow cleanly across live streaming updates without flickering
    if (monitorChanged) {
      positionVisualOverlayWindow(visualOverlayWindow, monitorIndex);
    }
    if (interactive !== prevInteractive) {
      visualOverlayWindow.setFocusable(interactive);
      visualOverlayWindow.setIgnoreMouseEvents(!interactive, { forward: true });
    }
    if (visualOverlayReady && !visualOverlayWindow.isVisible()) {
      positionVisualOverlayWindow(visualOverlayWindow, monitorIndex);
      visualOverlayWindow.showInactive();
    }
  }
);

ipcMain.handle(
  "desktop:setHotkey",
  (_e, payload: string | { accelerator?: string; enabled?: boolean }) => {
    if (typeof payload === "string") {
      return registerHotkey(payload || currentHotkey, true);
    }
    const accel = payload?.accelerator || currentHotkey || "Alt+Space";
    const enabled = payload?.enabled ?? true;
    return registerHotkey(accel, Boolean(enabled));
  }
);

ipcMain.handle("desktop:setAutostart", (_e, enabled: boolean) => {
  app.setLoginItemSettings({
    openAtLogin: Boolean(enabled),
    args: ["--minimized"],
  });
  return app.getLoginItemSettings().openAtLogin;
});

ipcMain.handle("desktop:getAutostart", () => {
  return Boolean(app.getLoginItemSettings().openAtLogin);
});

ipcMain.handle("desktop:openExternal", (_e, url: string) => {
  if (url.startsWith("http://") || url.startsWith("https://")) {
    void shell.openExternal(url);
  }
});

ipcMain.handle("imageCanvas:openOrUpdate", (_e, meta: ImageCanvasMetaInput) => {
  openOrUpdateImageCanvasWindow(meta);
});

ipcMain.handle("imageCanvas:close", (_e, windowId?: string) => {
  closeImageCanvasWindow(windowId);
});

ipcMain.handle(
  "imageCanvas:setBounds",
  (_e, payload: { windowId: string; bounds: ImageCanvasBoundsInput }) => {
    const wid = String(payload?.windowId || "").trim();
    const win = imageCanvasWindows.get(wid);
    if (!win || win.isDestroyed()) return;
    const next = computeImageCanvasBounds(payload?.bounds, win, 0);
    win.setBounds(next);
  }
);

ipcMain.handle(
  "imageCanvas:setAlwaysOnTop",
  (_e, payload: { windowId: string; pinned: boolean }) => {
    const wid = String(payload?.windowId || "").trim();
    const win = imageCanvasWindows.get(wid);
    const pinned = Boolean(payload?.pinned);
    if (!win || win.isDestroyed()) return pinned;
    win.setAlwaysOnTop(pinned, pinned ? "floating" : "normal");
    return win.isAlwaysOnTop();
  }
);

ipcMain.handle("imageCanvas:setTemporaryHidden", (_e, hidden: boolean) => {
  const hide = Boolean(hidden);
  isImageCanvasTempHidden = hide;
  if (hide) {
    for (const [wid, win] of imageCanvasWindows.entries()) {
      if (win && !win.isDestroyed() && win.isVisible()) {
        imageCanvasTempHidden.add(wid);
        win.hide();
      }
    }
  } else {
    for (const wid of Array.from(imageCanvasTempHidden)) {
      const win = imageCanvasWindows.get(wid);
      if (win && !win.isDestroyed()) {
        win.showInactive();
      }
    }
    imageCanvasTempHidden.clear();
  }
});

ipcMain.handle(
  "imageCanvas:copyPng",
  async (_e, payload: { windowId?: string; dataUrl?: string } | string) => {
    try {
      let buf: Buffer | null = null;
      if (typeof payload === "string") {
        if (payload.startsWith("data:")) {
          const comma = payload.indexOf(",");
          if (comma !== -1) {
            buf = Buffer.from(payload.slice(comma + 1), "base64");
          }
        } else {
          buf = Buffer.from(payload, "base64");
        }
      } else if (payload?.dataUrl) {
        const comma = payload.dataUrl.indexOf(",");
        buf = Buffer.from(comma !== -1 ? payload.dataUrl.slice(comma + 1) : payload.dataUrl, "base64");
      } else if (payload?.windowId) {
        buf = await httpGetBuffer(
          `${BASE_URL}/image-canvas/${encodeURIComponent(payload.windowId)}/image.png?t=${Date.now()}`
        );
      }
      if (!buf || buf.length === 0) return false;
      const img = nativeImage.createFromBuffer(buf);
      if (img.isEmpty()) return false;
      clipboard.writeImage(img);
      return true;
    } catch {
      return false;
    }
  }
);

ipcMain.handle("webApp:openOrUpdate", (_e, meta: WebAppMetaInput) => {
  openOrUpdateWebAppWindow(meta);
});

ipcMain.handle("webApp:close", (_e, windowId?: string) => {
  closeWebAppWindow(windowId);
});

ipcMain.handle(
  "webApp:setBounds",
  (_e, payload: { windowId: string; bounds: WebAppBoundsInput }) => {
    const wid = String(payload?.windowId || "").trim();
    const win = webAppWindows.get(wid);
    if (!win || win.isDestroyed()) return;
    const next = computeWebAppBounds(payload?.bounds, win, 0);
    win.setBounds(next);
  }
);

ipcMain.handle(
  "webApp:setAlwaysOnTop",
  (_e, payload: { windowId: string; pinned: boolean }) => {
    const wid = String(payload?.windowId || "").trim();
    const win = webAppWindows.get(wid);
    const pinned = Boolean(payload?.pinned);
    if (!win || win.isDestroyed()) return pinned;
    win.setAlwaysOnTop(pinned, pinned ? "floating" : "normal");
    return win.isAlwaysOnTop();
  }
);

ipcMain.handle("notesWindow:openOrUpdate", (_e, payload?: NotesWindowPayloadInput) => {
  openOrUpdateNotesWindow(payload);
});

ipcMain.handle("notesWindow:close", () => {
  closeNotesWindow();
});

ipcMain.handle("notesWindow:setBounds", (_e, bounds: NotesWindowBoundsInput) => {
  if (!notesWindow || notesWindow.isDestroyed()) return;
  const next = computeNotesWindowBounds(bounds, notesWindow);
  notesWindow.setBounds(next);
});

ipcMain.handle("notesWindow:setAlwaysOnTop", (_e, pinned: boolean) => {
  const pin = Boolean(pinned);
  if (!notesWindow || notesWindow.isDestroyed()) return pin;
  notesWindow.setAlwaysOnTop(pin, pin ? "floating" : "normal");
  return notesWindow.isAlwaysOnTop();
});

ipcMain.handle("notesWindow:setTemporaryHidden", (_e, hidden: boolean) => {
  const hide = Boolean(hidden);
  isNotesWindowTempHidden = hide;
  if (!notesWindow || notesWindow.isDestroyed()) {
    wasNotesWindowVisibleBeforeTempHide = false;
    return;
  }
  if (hide) {
    if (notesWindow.isVisible()) {
      wasNotesWindowVisibleBeforeTempHide = true;
      notesWindow.hide();
    }
  } else {
    if (wasNotesWindowVisibleBeforeTempHide) {
      notesWindow.showInactive();
    }
    wasNotesWindowVisibleBeforeTempHide = false;
  }
});

app.whenReady().then(async () => {
  await ensureBackendRunning();
  // Anti-cheat safe lazy overlays: NEVER pre-create transparent topmost overlay windows at startup.
  hudWindow = createHudWindow();
  setupTray();

  // Hydrate saved master power state & hotkey preference from backend
  try {
    const boot = await httpGetJson(`${BASE_URL}/ui/bootstrap`);
    const savedPower = boot?.jarvis_enabled ?? boot?.settings?.jarvis_enabled;
    const savedHotkey = boot?.settings?.hotkey || "Alt+Space";
    const savedHotkeyEnabled = Boolean(boot?.settings?.hotkey_enabled);
    currentHotkey = (savedHotkey || "Alt+Space").trim() || "Alt+Space";
    hotkeyEnabled = savedHotkeyEnabled;
    applyPowerStateInElectron(savedPower !== false);
  } catch {
    registerHotkey("Alt+Space", false);
  }

  const reposition = () => {
    if (overlayWindow && !overlayWindow.isDestroyed()) {
      positionOverlayBottomCenter(overlayWindow);
    }
    if (visualOverlayWindow && !visualOverlayWindow.isDestroyed() && lastVisualVisible) {
      positionVisualOverlayWindow(visualOverlayWindow, lastVisualMonitorIndex);
    }
  };
  screen.on("display-metrics-changed", reposition);
  screen.on("display-added", reposition);
  screen.on("display-removed", reposition);
});

app.on("before-quit", () => {
  isQuitting = true;
  globalShortcut.unregisterAll();
  destroyOverlayWindow();
  destroyVisualOverlayWindow();
  closeImageCanvasWindow();
  closeWebAppWindow();
  closeNotesWindow();
  terminateBackendProcessTree();
});

app.on("will-quit", () => {
  terminateBackendProcessTree();
});

app.on("window-all-closed", () => {
  // Keep running in Windows System Tray
});
