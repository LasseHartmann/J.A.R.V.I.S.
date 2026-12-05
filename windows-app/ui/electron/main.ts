import {
  app,
  BrowserWindow,
  globalShortcut,
  ipcMain,
  Menu,
  nativeImage,
  screen,
  shell,
  Tray,
} from "electron";
import { ChildProcess, spawn } from "child_process";
import fs from "fs";
import http from "http";
import path from "path";

const PORT = Number(process.env.JARVIS_PORT || 8765);
const BASE_URL = `http://127.0.0.1:${PORT}`;
const DEV_VITE_URL = process.env.JARVIS_DEV_URL || "";
const START_MINIMIZED = process.argv.includes("--minimized");

let hudWindow: BrowserWindow | null = null;
let overlayWindow: BrowserWindow | null = null;
let visualOverlayWindow: BrowserWindow | null = null;
let lastVisualVisible = false;
let lastVisualMonitorIndex = 0;
let tray: Tray | null = null;
let backendProc: ChildProcess | null = null;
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

function viewUrl(view: "hud" | "overlay" | "visual"): string {
  if (DEV_VITE_URL) {
    return `${DEV_VITE_URL}/?view=${view}`;
  }
  const indexHtml = path.join(__dirname, "..", "dist", "index.html");
  return `file://${indexHtml.replace(/\\/g, "/")}?view=${view}`;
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

  win.on("close", (e) => {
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

  win.setAlwaysOnTop(true, "screen-saver");
  win.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true });
  positionOverlayBottomCenter(win);
  win.loadURL(viewUrl("overlay"));
  return win;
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

function createVisualOverlayWindow(): BrowserWindow {
  const display = resolveTargetDisplay(0);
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

  win.setAlwaysOnTop(true, "screen-saver");
  win.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true });
  win.setIgnoreMouseEvents(true, { forward: true });
  win.loadURL(viewUrl("visual"));
  return win;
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
    if (!hotkeyEnabled) {
      refreshTrayMenu?.();
      return true;
    }
    const ok = globalShortcut.register(cleaned, () => {
      if (overlayWindow && !overlayWindow.isDestroyed()) {
        positionOverlayBottomCenter(overlayWindow);
        overlayWindow.setIgnoreMouseEvents(false);
        overlayWindow.showInactive();
      }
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

function setupTray(): void {
  tray = new Tray(createTrayIcon());
  tray.setToolTip("J.A.R.V.I.S. for Windows — Standing By");

  const rebuildMenu = () => {
    const login = app.getLoginItemSettings();
    const summonLabel = hotkeyEnabled
      ? `Summon J.A.R.V.I.S. (${currentHotkey})`
      : "Summon J.A.R.V.I.S.";
    const menu = Menu.buildFromTemplate([
      {
        label: summonLabel,
        click: () => {
          if (overlayWindow && !overlayWindow.isDestroyed()) {
            positionOverlayBottomCenter(overlayWindow);
            overlayWindow.setIgnoreMouseEvents(false);
            overlayWindow.showInactive();
          }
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
        label: "Quit J.A.R.V.I.S.",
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
  if (!hudWindow || hudWindow.isDestroyed()) return;
  if (action === "minimize") hudWindow.minimize();
  else if (action === "maximize") {
    if (hudWindow.isMaximized()) hudWindow.unmaximize();
    else hudWindow.maximize();
  } else if (action === "hide") hudWindow.hide();
  else if (action === "quit") {
    isQuitting = true;
    app.quit();
  }
});

ipcMain.handle("overlay:visibility", (_e, opts: { visible: boolean; clickThrough: boolean }) => {
  if (!overlayWindow || overlayWindow.isDestroyed()) return;
  if (opts.visible) {
    positionOverlayBottomCenter(overlayWindow);
    overlayWindow.setIgnoreMouseEvents(Boolean(opts.clickThrough), { forward: true });
    if (!overlayWindow.isVisible()) {
      overlayWindow.showInactive();
    }
  } else {
    overlayWindow.hide();
  }
});

ipcMain.handle(
  "visualOverlay:state",
  (
    _e,
    opts: { visible: boolean; monitorIndex?: number; interactive?: boolean }
  ) => {
    if (!visualOverlayWindow || visualOverlayWindow.isDestroyed()) return;
    const visible = Boolean(opts?.visible);
    const monitorIndex = typeof opts?.monitorIndex === "number" ? opts.monitorIndex : 0;
    const interactive = Boolean(opts?.interactive);
    const monitorChanged = monitorIndex !== lastVisualMonitorIndex;
    lastVisualVisible = visible;
    lastVisualMonitorIndex = monitorIndex;

    if (visible) {
      if (!visualOverlayWindow.isVisible() || monitorChanged) {
        positionVisualOverlayWindow(visualOverlayWindow, monitorIndex);
      }
      visualOverlayWindow.setIgnoreMouseEvents(!interactive, { forward: true });
      if (!visualOverlayWindow.isVisible()) {
        visualOverlayWindow.showInactive();
      }
    } else {
      visualOverlayWindow.setIgnoreMouseEvents(true, { forward: true });
      if (visualOverlayWindow.isVisible()) {
        visualOverlayWindow.hide();
      }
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

app.whenReady().then(async () => {
  await ensureBackendRunning();
  overlayWindow = createOverlayWindow();
  visualOverlayWindow = createVisualOverlayWindow();
  hudWindow = createHudWindow();
  setupTray();

  // Pull saved hotkey preference from backend (off by default)
  try {
    const boot = await httpGetJson(`${BASE_URL}/ui/bootstrap`);
    const savedHotkey = boot?.settings?.hotkey || "Alt+Space";
    const savedEnabled = Boolean(boot?.settings?.hotkey_enabled);
    registerHotkey(savedHotkey, savedEnabled);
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
  if (backendProc && !backendProc.killed) {
    try {
      backendProc.kill();
    } catch {
      // ignore
    }
  }
});

app.on("window-all-closed", () => {
  // Keep running in Windows System Tray
});
