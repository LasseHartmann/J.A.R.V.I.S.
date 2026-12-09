import React, { useCallback, useEffect, useRef, useState } from "react";
import {
  Activity,
  Bell,
  Check,
  ChevronDown,
  Cloud,
  Coins,
  Copy,
  Cpu,
  Download,
  Edit3,
  ExternalLink,
  Eye,
  FileText,
  FolderOpen,
  HelpCircle,
  Home,
  Info,
  Laptop,
  Link2,
  Mail,
  Mic,
  Minus,
  Monitor,
  Music,
  Network,
  Pencil,
  Pin,
  PinOff,
  Plus,
  Power,
  PowerOff,
  QrCode,
  RefreshCw,
  RotateCcw,
  Search,
  Send,
  Settings,
  Shield,
  Smartphone,
  Sparkles,
  Square,
  Star,
  StickyNote,
  Tablet,
  Trash2,
  Tv,
  Unlink,
  Volume2,
  X,
  Zap,
} from "lucide-react";
import { FibonacciOrb } from "../components/FibonacciOrb";
import { MarkdownNoteView } from "../components/MarkdownNoteView";
import { HudThemeKey, resolveFinish, STARK_FINISHES } from "../theme/starkTheme";
import {
  AboutInfo,
  AuditLogItem,
  CostCurrency,
  DeviceType,
  IntegrationsStatusPayload,
  IntegrationTestReport,
  JarvisSettings,
  JarvisState,
  MemoryItem,
  MeshDevice,
  MeshTokenUsageSummary,
  NotesStatePayload,
  PairingQrPayload,
  PendingConfirmation,
  PerDeviceSettings,
  PhoneStatus,
  ProtocolItem,
  RelayProgressEvent,
  ReminderItem,
  RemoteSessionState,
  SmartNote,
  TelemetryData,
  UpdateCheckResult,
  VisualOverlayEntry,
} from "../types";

function pickVisualOverlayMonitorIndex(items: VisualOverlayEntry[]): number {
  for (let i = items.length - 1; i >= 0; i--) {
    const it = items[i];
    const idx = it?.monitor_index ?? 0;
    if ((it?.kind === "draw" || it?.mode === "fullscreen") && idx >= 1) {
      return idx;
    }
  }
  for (let i = items.length - 1; i >= 0; i--) {
    const idx = items[i]?.monitor_index ?? 0;
    if (idx >= 1) return idx;
  }
  return 0;
}

const CURRENCY_OPTIONS: { code: CostCurrency; symbol: string; rate: number; label: string }[] = [
  { code: "EUR", symbol: "€", rate: 0.92, label: "EUR €" },
  { code: "USD", symbol: "$", rate: 1.0, label: "USD $" },
  { code: "GBP", symbol: "£", rate: 0.79, label: "GBP £" },
];

function normalizeCurrencyCode(raw?: string | null): CostCurrency {
  const norm = String(raw || "").trim().toUpperCase();
  if (norm === "USD" || norm === "GBP" || norm === "EUR") return norm;
  return "EUR";
}

function formatSpendFromUsd(costUsd: number, currency: CostCurrency): string {
  const meta = CURRENCY_OPTIONS.find((c) => c.code === currency) || CURRENCY_OPTIONS[0];
  const amt = Math.max(0, Number(costUsd || 0)) * meta.rate;
  if (amt < 0.01) return `${meta.symbol}${amt.toFixed(4)}`;
  if (amt < 1.0) return `${meta.symbol}${amt.toFixed(3)}`;
  return `${meta.symbol}${amt.toFixed(2)}`;
}

function formatTokenCount(n: number): string {
  const v = Math.max(0, Math.round(Number(n || 0)));
  if (v >= 1_000_000) return `${(v / 1_000_000).toFixed(2)}M`;
  if (v >= 10_000) return `${(v / 1_000).toFixed(1)}k`;
  return v.toLocaleString();
}

const DEVICE_TYPE_OPTIONS: { value: DeviceType; label: string }[] = [
  { value: "desktop", label: "Desktop" },
  { value: "laptop", label: "Laptop" },
  { value: "phone", label: "Phone" },
  { value: "tablet", label: "Tablet" },
  { value: "tv_hub", label: "TV / Hub" },
  { value: "other", label: "Other" },
];

const VOICE_PROFILE_OPTIONS: { value: string; label: string }[] = [
  { value: "CHARON", label: "Charon (Classic J.A.R.V.I.S.)" },
  { value: "FENRIR", label: "Fenrir (Deep Tactical)" },
  { value: "ORUS", label: "Orus (Measured British)" },
  { value: "PUCK", label: "Puck (Crisp Energetic)" },
  { value: "ALNILAM", label: "Alnilam (Warm Resonant)" },
  { value: "ENCELADUS", label: "Enceladus (Smooth Cinematic)" },
];

function formatDeviceTypeLabel(dt: string): string {
  const found = DEVICE_TYPE_OPTIONS.find((o) => o.value === dt);
  return found ? found.label : dt || "Other";
}

function renderDeviceIcon(dt: string) {
  switch (dt) {
    case "desktop":
      return <Monitor size={15} color="var(--accent)" />;
    case "laptop":
      return <Laptop size={15} color="var(--accent)" />;
    case "tablet":
      return <Tablet size={15} color="var(--accent)" />;
    case "tv_hub":
      return <Tv size={15} color="var(--accent)" />;
    case "phone":
      return <Smartphone size={15} color="var(--accent)" />;
    default:
      return <Cpu size={15} color="var(--accent)" />;
  }
}

type NavTab = "overview" | "notes" | "core" | "security" | "ecosystem" | "routines" | "about";

const BASE = window.jarvisDesktop?.backendBaseUrl || "http://127.0.0.1:8765";
const WS_URL = window.jarvisDesktop?.backendWsUrl || "ws://127.0.0.1:8765/ws/ui";

async function api<T = any>(path: string, init?: RequestInit): Promise<T> {
  const res = await fetch(`${BASE}${path}`, {
    headers: { "Content-Type": "application/json" },
    ...init,
  });
  return res.json();
}

export const HudView: React.FC = () => {
  const [tab, setTab] = useState<NavTab>("overview");
  const [state, setState] = useState<JarvisState>("IDLE");
  const [rms, setRms] = useState(0);
  const [pendingConfirm, setPendingConfirm] = useState<PendingConfirmation | null>(null);
  const [settings, setSettings] = useState<JarvisSettings | null>(null);
  const [telemetry, setTelemetry] = useState<TelemetryData | null>(null);
  const [phone, setPhone] = useState<PhoneStatus | null>(null);
  const [meshDevices, setMeshDevices] = useState<MeshDevice[]>([]);
  const [wakeRunning, setWakeRunning] = useState(false);
  const [wakeError, setWakeError] = useState("");
  const [powerEnabled, setPowerEnabled] = useState(true);
  const [powerBusy, setPowerBusy] = useState(false);
  const [memories, setMemories] = useState<MemoryItem[]>([]);
  const [protocols, setProtocols] = useState<ProtocolItem[]>([]);
  const [reminders, setReminders] = useState<ReminderItem[]>([]);
  const [auditLogs, setAuditLogs] = useState<AuditLogItem[]>([]);
  const [directiveText, setDirectiveText] = useState("");
  const [lastReply, setLastReply] = useState("");
  const [sendingDirective, setSendingDirective] = useState(false);
  const [caption, setCaption] = useState("");
  const [relayProgress, setRelayProgress] = useState<RelayProgressEvent | null>(null);
  const [remoteSession, setRemoteSession] = useState<RemoteSessionState>({
    active: false,
    target_device_id: "",
    target_device_name: "",
  });
  const [targetPickerOpen, setTargetPickerOpen] = useState(false);
  const targetPickerRef = useRef<HTMLDivElement | null>(null);

  // QR Modal & Mesh Devices Manager
  const [qrModal, setQrModal] = useState<PairingQrPayload | null>(null);
  const [toastMsg, setToastMsg] = useState("");
  const [selfNameDraft, setSelfNameDraft] = useState("");
  const [selfTypeDraft, setSelfTypeDraft] = useState<string>("desktop");
  const [editingDeviceId, setEditingDeviceId] = useState<string | null>(null);
  const [editNameDraft, setEditNameDraft] = useState("");
  const [editTypeDraft, setEditTypeDraft] = useState<string>("phone");
  const [editPerDeviceDraft, setEditPerDeviceDraft] = useState<PerDeviceSettings>({});
  const [showJoinMesh, setShowJoinMesh] = useState(false);
  const [joinUriDraft, setJoinUriDraft] = useState("");
  const [joiningMesh, setJoiningMesh] = useState(false);

  // Voiceprint wizard state
  const [vpBusy, setVpBusy] = useState(false);
  const [vpResult, setVpResult] = useState("");

  // Draft secrets / fields
  const [appVersion, setAppVersion] = useState("6.7.1");
  const [maxStepsDraft, setMaxStepsDraft] = useState<number>(14);
  const [tokenUsage, setTokenUsage] = useState<MeshTokenUsageSummary | null>(null);
  const [resettingTokens, setResettingTokens] = useState(false);
  const maxStepsTimerRef = useRef<number | null>(null);
  const [apiKeyDraft, setApiKeyDraft] = useState("");
  const [oaiKeyDraft, setOaiKeyDraft] = useState("");
  const [oaiBaseUrlDraft, setOaiBaseUrlDraft] = useState("https://api.openai.com/v1");
  const [oaiModelDraft, setOaiModelDraft] = useState("gpt-4o-mini");
  const [haUrlDraft, setHaUrlDraft] = useState("");
  const [haTokenDraft, setHaTokenDraft] = useState("");
  const [alexaTokenDraft, setAlexaTokenDraft] = useState("");
  const [alexaDeviceDraft, setAlexaDeviceDraft] = useState("");
  const [alexaWebhookDraft, setAlexaWebhookDraft] = useState("");
  const [googleClientIdDraft, setGoogleClientIdDraft] = useState("");
  const [googleClientSecretDraft, setGoogleClientSecretDraft] = useState("");
  const [spotifyClientIdDraft, setSpotifyClientIdDraft] = useState("");
  const [integrationsStatus, setIntegrationsStatus] = useState<IntegrationsStatusPayload | null>(null);
  const [googleBusy, setGoogleBusy] = useState(false);
  const [googleSyncing, setGoogleSyncing] = useState(false);
  const [spotifyBusy, setSpotifyBusy] = useState(false);
  const [testingIntegrations, setTestingIntegrations] = useState(false);
  const [integrationTestReport, setIntegrationTestReport] = useState<IntegrationTestReport | null>(null);
  const [showGoogleGuide, setShowGoogleGuide] = useState(false);
  const [showSpotifyGuide, setShowSpotifyGuide] = useState(false);
  const [hotkeyDraft, setHotkeyDraft] = useState("Alt+Space");
  const [autostartOn, setAutostartOn] = useState(false);

  // About & Update Checker
  const [aboutInfo, setAboutInfo] = useState<AboutInfo | null>(null);
  const [checkingUpdate, setCheckingUpdate] = useState(false);
  const [updateResult, setUpdateResult] = useState<UpdateCheckResult | null>(null);

  // New Protocol form
  const [protoName, setProtoName] = useState("");
  const [protoTrigger, setProtoTrigger] = useState("");
  const [protoPrompt, setProtoPrompt] = useState("");

  // Smart Notes tab state (v6.2.0)
  const [notes, setNotes] = useState<SmartNote[]>([]);
  const [selectedNoteId, setSelectedNoteId] = useState<string | null>(null);
  const [noteSearch, setNoteSearch] = useState("");
  const [noteNotebookFilter, setNoteNotebookFilter] = useState("All");
  const [noteEditMode, setNoteEditMode] = useState(false);
  const [noteTitleDraft, setNoteTitleDraft] = useState("");
  const [noteNotebookDraft, setNoteNotebookDraft] = useState("Inbox");
  const [noteTagsDraft, setNoteTagsDraft] = useState("");
  const [noteContentDraft, setNoteContentDraft] = useState("");
  const [noteBusy, setNoteBusy] = useState(false);
  const [notesMirrorDirDraft, setNotesMirrorDirDraft] = useState("");

  const wsRef = useRef<WebSocket | null>(null);

  const showToast = useCallback((msg: string) => {
    setToastMsg(msg);
    window.setTimeout(() => setToastMsg((cur) => (cur === msg ? "" : cur)), 3600);
  }, []);

  const refreshBootstrap = useCallback(async () => {
    try {
      const data = await api("/ui/bootstrap");
      if (data.version) setAppVersion(String(data.version));
      setSettings(data.settings);
      const bootPower =
        typeof data.jarvis_enabled === "boolean"
          ? data.jarvis_enabled
          : typeof data.settings?.jarvis_enabled === "boolean"
            ? data.settings.jarvis_enabled
            : true;
      setPowerEnabled(bootPower);
      void window.jarvisDesktop?.setPowerEnabled(bootPower);
      setTelemetry(data.telemetry);
      setPhone(data.phone);
      if (Array.isArray(data.mesh_devices)) {
        setMeshDevices(data.mesh_devices);
      }
      if (data.remote_session) {
        setRemoteSession({
          active: Boolean(data.remote_session.active),
          target_device_id: String(data.remote_session.target_device_id || ""),
          target_device_name: String(data.remote_session.target_device_name || ""),
          expires_in_sec: Number(data.remote_session.expires_in_sec || 0),
        });
      }
      setSelfNameDraft(data.settings?.device_name || "");
      setSelfTypeDraft(data.settings?.device_type || "desktop");
      if (data.settings?.max_agent_steps != null) {
        setMaxStepsDraft(Math.max(2, Math.min(50, Number(data.settings.max_agent_steps) || 14)));
      }
      if (data.token_usage) {
        setTokenUsage(data.token_usage);
      }
      if (Array.isArray(data.image_canvases) && window.jarvisDesktop?.imageCanvasOpenOrUpdate) {
        for (const c of data.image_canvases) {
          void window.jarvisDesktop.imageCanvasOpenOrUpdate(c);
        }
      }
      if (Array.isArray(data.web_apps) && window.jarvisDesktop?.webAppOpenOrUpdate) {
        for (const wa of data.web_apps) {
          void window.jarvisDesktop.webAppOpenOrUpdate(wa);
        }
      }
      if (Array.isArray(data.notes)) {
        setNotes(data.notes);
        const preferredId: string | null =
          data.notes_state?.active_note_id || (data.notes[0]?.note_id ?? null);
        setSelectedNoteId((cur) => {
          if (cur && data.notes.some((n: SmartNote) => n.note_id === cur)) return cur;
          return preferredId;
        });
      }
      if (data.notes_state?.window_open && window.jarvisDesktop?.notesWindowOpenOrUpdate) {
        void window.jarvisDesktop.notesWindowOpenOrUpdate(data.notes_state as NotesStatePayload);
      }
      setNotesMirrorDirDraft(data.settings?.notes_mirror_dir || "");
      setWakeRunning(Boolean(data.wake_word_running));
      setWakeError(data.wake_word_error || "");
      setMemories(data.memories || []);
      setProtocols(data.protocols || []);
      setReminders(data.reminders || []);
      setAuditLogs(data.audit_logs || []);
      setOaiBaseUrlDraft(data.settings?.open_ai_base_url || "https://api.openai.com/v1");
      setOaiModelDraft(data.settings?.open_ai_model || "gpt-4o-mini");
      setHaUrlDraft(data.settings?.home_assistant_url || "");
      setAlexaDeviceDraft(data.settings?.alexa_default_device || "");
      setAlexaWebhookDraft(data.settings?.alexa_webhook_url || "");
      setGoogleClientIdDraft(data.settings?.google_client_id || "");
      setSpotifyClientIdDraft(data.settings?.spotify_client_id || "");
      if (data.integrations_status?.google && data.integrations_status?.spotify) {
        setIntegrationsStatus(data.integrations_status as IntegrationsStatusPayload);
      }
      setHotkeyDraft(data.settings?.hotkey || "Alt+Space");
      if (window.jarvisDesktop?.getAutostart) {
        setAutostartOn(await window.jarvisDesktop.getAutostart());
      }
    } catch {
      // backend still starting
    }
  }, []);

  const refreshAbout = useCallback(async () => {
    try {
      const info = await api<AboutInfo>("/ui/about");
      setAboutInfo(info);
      if (info.version) setAppVersion(info.version);
      if (info.token_usage) setTokenUsage(info.token_usage);
    } catch {
      // ignore if backend not ready
    }
  }, []);

  const handleCheckUpdate = async () => {
    if (checkingUpdate) return;
    setCheckingUpdate(true);
    try {
      const res = await api<UpdateCheckResult>("/ui/check-update");
      setUpdateResult(res);
      if (!res.ok) {
        showToast(res.error || "Update check failed.");
      } else if (res.update_available) {
        showToast(`Update available: v${res.latest_version}`);
      } else {
        showToast(`You are up to date (v${res.current_version}).`);
      }
    } catch {
      setUpdateResult({
        ok: false,
        current_version: appVersion,
        update_available: false,
        release_url: "https://github.com/LasseHartmann/J.A.R.V.I.S./releases",
        error: "Could not contact local backend.",
      });
    } finally {
      setCheckingUpdate(false);
    }
  };

  const openExternalUrl = (url: string) => {
    if (window.jarvisDesktop?.openExternal) {
      void window.jarvisDesktop.openExternal(url);
    } else {
      window.open(url, "_blank", "noopener,noreferrer");
    }
  };

  const openQrModal = useCallback(async () => {
    try {
      const qr = await api<PairingQrPayload>("/ui/pairing-qr");
      setQrModal(qr);
    } catch {
      showToast("Backend not ready yet.");
    }
  }, [showToast]);

  useEffect(() => {
    document.body.className = "hud-body";
    void refreshBootstrap();
    const unsubQr = window.jarvisDesktop?.onOpenQr(() => {
      void openQrModal();
    });
    return () => {
      unsubQr?.();
    };
  }, [refreshBootstrap, openQrModal]);

  useEffect(() => {
    if (tab === "about") {
      void refreshAbout();
    }
  }, [tab, refreshAbout]);

  useEffect(() => {
    const onDocClick = (ev: MouseEvent) => {
      if (targetPickerRef.current && !targetPickerRef.current.contains(ev.target as Node)) {
        setTargetPickerOpen(false);
      }
    };
    document.addEventListener("mousedown", onDocClick);
    return () => document.removeEventListener("mousedown", onDocClick);
  }, []);

  useEffect(() => {
    const finish = resolveFinish(settings?.hud_color_theme);
    const root = document.documentElement.style;
    root.setProperty("--accent", finish.primary);
    root.setProperty("--accent-secondary", finish.secondary);
    root.setProperty(
      "--accent-soft",
      `rgba(${finish.rgbPrimary[0]}, ${finish.rgbPrimary[1]}, ${finish.rgbPrimary[2]}, 0.14)`
    );
  }, [settings?.hud_color_theme]);

  useEffect(() => {
    let closed = false;
    let retryTimer: number | undefined;
    const connect = () => {
      if (closed) return;
      const ws = new WebSocket(WS_URL);
      wsRef.current = ws;
      ws.onmessage = (ev) => {
        try {
          const msg = JSON.parse(ev.data);
          if (msg.type === "init") {
            setState(msg.state || "IDLE");
            setPendingConfirm(msg.pendingConfirmation || null);
            const initPower =
              typeof msg.jarvis_enabled === "boolean"
                ? msg.jarvis_enabled
                : typeof msg.settings?.jarvis_enabled === "boolean"
                  ? msg.settings.jarvis_enabled
                  : true;
            setPowerEnabled(initPower);
            void window.jarvisDesktop?.setPowerEnabled(initPower);
            if (msg.settings) {
              setSettings(msg.settings);
              setSelfNameDraft(msg.settings.device_name || "");
              setSelfTypeDraft(msg.settings.device_type || "desktop");
              if (msg.settings.max_agent_steps != null) {
                setMaxStepsDraft(Math.max(2, Math.min(50, Number(msg.settings.max_agent_steps) || 14)));
              }
            }
            if (msg.token_usage) setTokenUsage(msg.token_usage);
            if (msg.phone) setPhone(msg.phone);
            if (Array.isArray(msg.mesh_devices)) setMeshDevices(msg.mesh_devices);
            if (msg.remote_session) {
              setRemoteSession({
                active: Boolean(msg.remote_session.active),
                target_device_id: String(msg.remote_session.target_device_id || ""),
                target_device_name: String(msg.remote_session.target_device_name || ""),
              });
            }
            if (msg.telemetry) setTelemetry(msg.telemetry);
            setWakeRunning(Boolean(msg.wake_word_running));
            if (initPower && Array.isArray(msg.visual_overlays) && msg.visual_overlays.length > 0) {
              void window.jarvisDesktop?.setVisualOverlayState({
                visible: true,
                monitorIndex: pickVisualOverlayMonitorIndex(msg.visual_overlays as VisualOverlayEntry[]),
              });
            }
            if (Array.isArray(msg.image_canvases) && window.jarvisDesktop?.imageCanvasOpenOrUpdate) {
              for (const c of msg.image_canvases) {
                void window.jarvisDesktop.imageCanvasOpenOrUpdate(c);
              }
            }
            if (Array.isArray(msg.web_apps) && window.jarvisDesktop?.webAppOpenOrUpdate) {
              for (const wa of msg.web_apps) {
                void window.jarvisDesktop.webAppOpenOrUpdate(wa);
              }
            }
            if (Array.isArray(msg.notes)) {
              setNotes(msg.notes);
              setSelectedNoteId((cur) => {
                if (cur && msg.notes.some((n: SmartNote) => n.note_id === cur)) return cur;
                return msg.notes_state?.active_note_id || msg.notes[0]?.note_id || null;
              });
            }
            if (msg.settings?.notes_mirror_dir !== undefined) {
              setNotesMirrorDirDraft(msg.settings.notes_mirror_dir || "");
            }
            if (msg.notes_state?.window_open && window.jarvisDesktop?.notesWindowOpenOrUpdate) {
              void window.jarvisDesktop.notesWindowOpenOrUpdate(msg.notes_state as NotesStatePayload);
            }
            if (msg.integrations_status?.google && msg.integrations_status?.spotify) {
              setIntegrationsStatus(msg.integrations_status as IntegrationsStatusPayload);
            }
          } else if (msg.type === "integrations_status") {
            if (msg.google && msg.spotify) {
              setIntegrationsStatus({ google: msg.google, spotify: msg.spotify });
            }
          } else if (msg.type === "notes_updated") {
            if (Array.isArray(msg.notes)) {
              setNotes(msg.notes);
              setSelectedNoteId((cur) => {
                if (msg.highlight && msg.active_note?.note_id) return msg.active_note.note_id;
                if (cur && msg.notes.some((n: SmartNote) => n.note_id === cur)) return cur;
                return msg.active_note?.note_id || msg.notes[0]?.note_id || null;
              });
            }
            if (msg.window_open && window.jarvisDesktop?.notesWindowOpenOrUpdate) {
              void window.jarvisDesktop.notesWindowOpenOrUpdate(msg as NotesStatePayload);
            } else if (msg.window_open === false && window.jarvisDesktop?.notesWindowClose) {
              void window.jarvisDesktop.notesWindowClose();
            }
          } else if (msg.type === "notes_window_visibility") {
            if (window.jarvisDesktop?.notesWindowSetTemporaryHidden) {
              void window.jarvisDesktop.notesWindowSetTemporaryHidden(Boolean(msg.hidden));
            }
          } else if (msg.type === "image_canvas_updated") {
            if (msg.canvas && window.jarvisDesktop?.imageCanvasOpenOrUpdate) {
              void window.jarvisDesktop.imageCanvasOpenOrUpdate(msg.canvas);
            }
          } else if (msg.type === "image_canvas_closed") {
            if (window.jarvisDesktop?.imageCanvasClose) {
              void window.jarvisDesktop.imageCanvasClose(
                msg.window_id ? String(msg.window_id) : undefined
              );
            }
          } else if (msg.type === "image_canvas_visibility") {
            if (window.jarvisDesktop?.imageCanvasSetTemporaryHidden) {
              void window.jarvisDesktop.imageCanvasSetTemporaryHidden(Boolean(msg.hidden));
            }
          } else if (msg.type === "web_app_updated") {
            if (msg.app && window.jarvisDesktop?.webAppOpenOrUpdate) {
              void window.jarvisDesktop.webAppOpenOrUpdate(msg.app);
            }
          } else if (msg.type === "web_app_closed") {
            if (window.jarvisDesktop?.webAppClose) {
              void window.jarvisDesktop.webAppClose(
                msg.window_id ? String(msg.window_id) : undefined
              );
            }
          } else if (msg.type === "power_state") {
            const nextPower = Boolean(msg.enabled);
            setPowerEnabled(nextPower);
            setWakeRunning(Boolean(msg.wake_word_running));
            setSettings((prev) => (prev ? { ...prev, jarvis_enabled: nextPower } : prev));
            if (!nextPower) {
              setState("IDLE");
              setCaption("");
              setRelayProgress(null);
              setPendingConfirm(null);
            }
            void window.jarvisDesktop?.setPowerEnabled(nextPower);
          } else if (msg.type === "visual_overlay") {
            const nextVisuals = Array.isArray(msg.items)
              ? (msg.items as VisualOverlayEntry[])
              : [];
            if (nextVisuals.length > 0) {
              void window.jarvisDesktop?.setVisualOverlayState({
                visible: true,
                monitorIndex: pickVisualOverlayMonitorIndex(nextVisuals),
              });
            } else {
              void window.jarvisDesktop?.setVisualOverlayState({ visible: false });
            }
          } else if (msg.type === "state") {
            const nextState = (msg.state || "IDLE") as JarvisState;
            setState(nextState);
            setCaption(String(msg.caption || ""));
            if (nextState === "IDLE") setRelayProgress(null);
            setPendingConfirm(msg.pendingConfirmation || null);
            if (msg.overlayVisible === true) {
              void window.jarvisDesktop?.setOverlayVisible(true, nextState === "EXECUTING");
            } else if (msg.overlayVisible === false || nextState === "IDLE") {
              void window.jarvisDesktop?.setOverlayVisible(false, false);
            }
          } else if (msg.type === "remote_session") {
            setRemoteSession({
              active: Boolean(msg.active),
              target_device_id: String(msg.target_device_id || ""),
              target_device_name: String(msg.target_device_name || ""),
            });
          } else if (msg.type === "relay_progress") {
            const prog: RelayProgressEvent = {
              request_id: String(msg.request_id || ""),
              from_device_id: String(msg.from_device_id || ""),
              from_device_name: String(msg.from_device_name || "Mesh Device"),
              step: Number(msg.step || 0),
              max_steps: Number(msg.max_steps || 0),
              tool: String(msg.tool || ""),
              detail: String(msg.detail || ""),
            };
            setRelayProgress(prog);
            setCaption(
              `${prog.from_device_name} · Step ${prog.step}/${prog.max_steps}: ${prog.detail || prog.tool}`
            );
          } else if (msg.type === "rms") {
            setRms(Number(msg.level || 0));
          } else if (msg.type === "telemetry") {
            setTelemetry(msg.telemetry);
            setWakeRunning(Boolean(msg.wake_word_running));
          } else if (msg.type === "phone_status") {
            setPhone(msg.status);
          } else if (msg.type === "mesh_devices_updated") {
            if (Array.isArray(msg.devices)) setMeshDevices(msg.devices);
          } else if (msg.type === "device_pinged") {
            showToast("Locator ping received from mesh device!");
          } else if (msg.type === "intercom") {
            showToast(msg.toast || `Intercom from ${msg.sender_name || "Mesh"}: ${msg.message || ""}`);
          } else if (msg.type === "mesh_toast") {
            if (msg.message) showToast(String(msg.message));
          } else if (msg.type === "reminders_updated") {
            void refreshBootstrap();
          } else if (msg.type === "settings" || msg.type === "settings_updated") {
            setSettings(msg.settings);
            if (typeof msg.settings?.jarvis_enabled === "boolean") {
              setPowerEnabled(msg.settings.jarvis_enabled);
              void window.jarvisDesktop?.setPowerEnabled(msg.settings.jarvis_enabled);
            }
            if (msg.settings?.notes_mirror_dir !== undefined) {
              setNotesMirrorDirDraft(msg.settings.notes_mirror_dir || "");
            }
            if (msg.settings?.google_client_id !== undefined) {
              setGoogleClientIdDraft(msg.settings.google_client_id || "");
            }
            if (msg.settings?.spotify_client_id !== undefined) {
              setSpotifyClientIdDraft(msg.settings.spotify_client_id || "");
            }
            if (msg.settings?.device_name) setSelfNameDraft(msg.settings.device_name);
            if (msg.settings?.device_type) setSelfTypeDraft(msg.settings.device_type);
            if (msg.settings?.max_agent_steps != null) {
              setMaxStepsDraft(Math.max(2, Math.min(50, Number(msg.settings.max_agent_steps) || 14)));
            }
          } else if (msg.type === "token_usage_updated") {
            if (msg.token_usage) setTokenUsage(msg.token_usage);
          } else if (msg.type === "transcript") {
            if (msg.assistant) setLastReply(msg.assistant);
            void refreshBootstrap();
          } else if (msg.type === "bootstrap_imported") {
            setQrModal(null);
            if (msg.settings) setSettings(msg.settings);
            if (Array.isArray(msg.mesh_devices)) setMeshDevices(msg.mesh_devices);
            showToast("Mesh device paired & configuration synced!");
            void refreshBootstrap();
          } else if (msg.type === "sync_updated") {
            void refreshBootstrap();
          }
        } catch {
          // ignore
        }
      };
      ws.onclose = () => {
        if (!closed) {
          retryTimer = window.setTimeout(connect, 1800);
        }
      };
    };
    connect();
    return () => {
      closed = true;
      if (retryTimer) window.clearTimeout(retryTimer);
      wsRef.current?.close();
    };
  }, [refreshBootstrap, showToast]);

  useEffect(() => {
    return () => {
      if (maxStepsTimerRef.current) window.clearTimeout(maxStepsTimerRef.current);
    };
  }, []);

  const patchSettings = async (patch: Partial<JarvisSettings>) => {
    const res = await api("/ui/settings", { method: "PATCH", body: JSON.stringify(patch) });
    if (res.settings) setSettings(res.settings);
    if (res.token_usage) setTokenUsage(res.token_usage);
  };

  const refreshIntegrationsStatus = useCallback(async () => {
    try {
      const res = await api<{ ok?: boolean } & Partial<IntegrationsStatusPayload>>("/api/integrations/status");
      if (res.google && res.spotify) {
        setIntegrationsStatus({ google: res.google, spotify: res.spotify });
      }
    } catch {
      // ignore if backend starting
    }
  }, []);

  useEffect(() => {
    if (tab === "ecosystem") {
      void refreshIntegrationsStatus();
    }
  }, [tab, refreshIntegrationsStatus]);

  useEffect(() => {
    const waiting = Boolean(integrationsStatus?.google?.in_progress || integrationsStatus?.spotify?.in_progress);
    if (!waiting) return;
    const timer = window.setInterval(() => {
      void refreshIntegrationsStatus();
    }, 2000);
    return () => window.clearInterval(timer);
  }, [integrationsStatus?.google?.in_progress, integrationsStatus?.spotify?.in_progress, refreshIntegrationsStatus]);

  const handleConnectGoogle = async () => {
    if (googleBusy) return;
    const cid = googleClientIdDraft.trim() || settings?.google_client_id || "";
    if (!cid) {
      showToast("Enter your Google OAuth Desktop Client ID first.");
      return;
    }
    setGoogleBusy(true);
    try {
      const res = await api("/api/integrations/google/connect", {
        method: "POST",
        body: JSON.stringify({
          client_id: cid,
          client_secret: googleClientSecretDraft.trim() || undefined,
          include_enterprise_keep: Boolean(settings?.google_workspace_enterprise_keep),
        }),
      });
      if (res.settings) setSettings(res.settings);
      if (res.google && res.spotify) {
        setIntegrationsStatus({ google: res.google, spotify: res.spotify });
      }
      if (googleClientSecretDraft.trim()) setGoogleClientSecretDraft("");
      showToast(res.message || (res.ok ? "Opened browser for Google sign-in..." : "Google connect failed."));
    } catch {
      showToast("Could not start Google Workspace OAuth flow.");
    } finally {
      setGoogleBusy(false);
    }
  };

  const handleDisconnectGoogle = async () => {
    if (googleBusy) return;
    setGoogleBusy(true);
    try {
      const res = await api("/api/integrations/google/disconnect", { method: "POST" });
      if (res.settings) setSettings(res.settings);
      if (res.google && res.spotify) {
        setIntegrationsStatus({ google: res.google, spotify: res.spotify });
      }
      showToast(res.message || "Disconnected Google Workspace.");
    } catch {
      showToast("Could not disconnect Google Workspace.");
    } finally {
      setGoogleBusy(false);
    }
  };

  const handleSyncGoogleDriveNotes = async () => {
    if (googleSyncing) return;
    setGoogleSyncing(true);
    try {
      const res = await api<{ ok?: boolean; message?: string }>("/api/integrations/google/sync-notes", {
        method: "POST",
      });
      showToast(res.message || (res.ok ? "Synced notes with Google Drive." : "Drive notes sync failed."));
      if (res.ok) void refreshBootstrap();
    } catch {
      showToast("Google Drive notes sync failed.");
    } finally {
      setGoogleSyncing(false);
    }
  };

  const handleConnectSpotify = async () => {
    if (spotifyBusy) return;
    const cid = spotifyClientIdDraft.trim() || settings?.spotify_client_id || "";
    if (!cid) {
      showToast("Enter your Spotify App Client ID first.");
      return;
    }
    setSpotifyBusy(true);
    try {
      const res = await api("/api/integrations/spotify/connect", {
        method: "POST",
        body: JSON.stringify({ client_id: cid }),
      });
      if (res.settings) setSettings(res.settings);
      if (res.google && res.spotify) {
        setIntegrationsStatus({ google: res.google, spotify: res.spotify });
      }
      showToast(res.message || (res.ok ? "Opened browser for Spotify sign-in..." : "Spotify connect failed."));
    } catch {
      showToast("Could not start Spotify PKCE OAuth flow.");
    } finally {
      setSpotifyBusy(false);
    }
  };

  const handleDisconnectSpotify = async () => {
    if (spotifyBusy) return;
    setSpotifyBusy(true);
    try {
      const res = await api("/api/integrations/spotify/disconnect", { method: "POST" });
      if (res.settings) setSettings(res.settings);
      if (res.google && res.spotify) {
        setIntegrationsStatus({ google: res.google, spotify: res.spotify });
      }
      showToast(res.message || "Disconnected Spotify.");
    } catch {
      showToast("Could not disconnect Spotify.");
    } finally {
      setSpotifyBusy(false);
    }
  };

  const handleTestAllIntegrations = async () => {
    if (testingIntegrations) return;
    setTestingIntegrations(true);
    try {
      const res = await api<IntegrationTestReport>("/api/integrations/test", {
        method: "POST",
      });
      setIntegrationTestReport(res);
      showToast(res.summary || (res.ok ? "All integration checks passed." : "Some integration checks need attention."));
    } catch {
      showToast("Could not run live integration health checks.");
    } finally {
      setTestingIntegrations(false);
    }
  };

  const handleMaxStepsChange = (nextVal: number) => {
    const clamped = Math.max(2, Math.min(50, Math.round(nextVal)));
    setMaxStepsDraft(clamped);
    if (maxStepsTimerRef.current) window.clearTimeout(maxStepsTimerRef.current);
    maxStepsTimerRef.current = window.setTimeout(() => {
      void patchSettings({ max_agent_steps: clamped });
    }, 150);
  };

  const handleCurrencyChange = (currency: CostCurrency) => {
    setSettings((prev) => (prev ? { ...prev, cost_currency: currency } : prev));
    void patchSettings({ cost_currency: currency });
  };

  const handleResetTokenUsage = async () => {
    if (resettingTokens) return;
    setResettingTokens(true);
    try {
      const res = await api<{ ok?: boolean; token_usage?: MeshTokenUsageSummary }>("/token-usage/reset", {
        method: "POST",
      });
      if (res.token_usage) {
        setTokenUsage(res.token_usage);
        setAboutInfo((prev) => (prev ? { ...prev, token_usage: res.token_usage } : prev));
      }
      showToast("Mesh token spend counter reset across mesh.");
    } catch {
      showToast("Could not reset token spend counter.");
    } finally {
      setResettingTokens(false);
    }
  };

  const handleDirectiveSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!powerEnabled) {
      showToast("J.A.R.V.I.S. is OFF — switch ON to send directives.");
      return;
    }
    const txt = directiveText.trim();
    if (!txt || sendingDirective) return;
    setSendingDirective(true);
    setDirectiveText("");
    try {
      const res = await api<{ ok: boolean; reply: string }>("/ui/directive", {
        method: "POST",
        body: JSON.stringify({ text: txt, speak: true, show_overlay: false }),
      });
      setLastReply(res.reply || "");
    } finally {
      setSendingDirective(false);
      void refreshBootstrap();
    }
  };

  const selectRemoteTarget = async (targetDevice: string) => {
    setTargetPickerOpen(false);
    try {
      const res = await api<{
        ok?: boolean;
        active?: boolean;
        target_device_id?: string;
        target_device_name?: string;
        detail?: string;
      }>("/ui/remote-session", {
        method: "POST",
        body: JSON.stringify({ target_device: targetDevice }),
      });
      if (res.ok) {
        setRemoteSession({
          active: Boolean(res.active),
          target_device_id: String(res.target_device_id || ""),
          target_device_name: String(res.target_device_name || ""),
        });
        showToast(
          res.active
            ? `Remote Control: ${res.target_device_name}`
            : "Switched back to This PC"
        );
      } else {
        showToast(res.detail || "Could not switch target device.");
      }
    } catch {
      showToast("Could not update remote target.");
    }
  };

  const handleTogglePower = useCallback(
    async (nextEnabled: boolean) => {
      if (powerBusy) return;
      setPowerBusy(true);
      setPowerEnabled(nextEnabled);
      try {
        await window.jarvisDesktop?.setPowerEnabled(nextEnabled);
        const res = await api<{ ok?: boolean; enabled?: boolean; wake_word_running?: boolean }>(
          "/ui/power",
          {
            method: "POST",
            body: JSON.stringify({ enabled: nextEnabled }),
          }
        );
        const resolved = typeof res.enabled === "boolean" ? res.enabled : nextEnabled;
        setPowerEnabled(resolved);
        if (typeof res.wake_word_running === "boolean") {
          setWakeRunning(res.wake_word_running);
        }
        setSettings((prev) => (prev ? { ...prev, jarvis_enabled: resolved } : prev));
        if (!resolved) {
          setState("IDLE");
          setCaption("");
          setRelayProgress(null);
          setPendingConfirm(null);
        }
        showToast(
          resolved
            ? "J.A.R.V.I.S. switched ON — Standing by."
            : "J.A.R.V.I.S. OFF — Anti-Cheat / Gaming Safe Standby."
        );
      } catch {
        showToast("Could not update J.A.R.V.I.S. power state.");
      } finally {
        setPowerBusy(false);
      }
    },
    [powerBusy, showToast]
  );

  const handleQuitCompletely = () => {
    void window.jarvisDesktop?.windowControl("quit");
  };

  const triggerWake = async () => {
    if (!powerEnabled) {
      showToast("J.A.R.V.I.S. is OFF — switch ON to listen.");
      return;
    }
    if (state === "IDLE") {
      await api("/ui/wake", { method: "POST" });
    } else {
      await api("/ui/cancel", { method: "POST" });
    }
  };

  const resolveConfirm = async (approved: boolean) => {
    await api("/ui/confirm", {
      method: "POST",
      body: JSON.stringify({ confirm_id: pendingConfirm?.id || null, approved }),
    });
  };

  const handleRingPhone = async () => {
    const res = await api<{ ok: boolean; message: string }>("/ui/phone/ring", { method: "POST" });
    showToast(res.message || (res.ok ? "Ringing phone..." : "Phone not connected."));
  };

  const openDeviceEditDrawer = (dev: MeshDevice) => {
    if (editingDeviceId === dev.device_id) {
      setEditingDeviceId(null);
      return;
    }
    setEditingDeviceId(dev.device_id);
    setEditNameDraft(dev.display_name || "");
    setEditTypeDraft(dev.device_type || "other");
    setEditPerDeviceDraft({
      wake_word_enabled: dev.per_device_settings?.wake_word_enabled ?? true,
      tts_enabled: dev.per_device_settings?.tts_enabled ?? true,
      show_overlay_captions: dev.per_device_settings?.show_overlay_captions ?? false,
      hotkey_enabled: dev.per_device_settings?.hotkey_enabled ?? false,
      live_clipboard_auto_sync: dev.per_device_settings?.live_clipboard_auto_sync ?? false,
      conversation_continuity_enabled: dev.per_device_settings?.conversation_continuity_enabled ?? true,
    });
  };

  const handleSaveDeviceUpdate = async (
    deviceId: string,
    payload: {
      display_name?: string;
      device_type?: string;
      per_device_settings?: PerDeviceSettings;
      revoked?: boolean;
    }
  ) => {
    const res = await api<{ ok?: boolean; detail?: string; devices?: MeshDevice[]; settings?: JarvisSettings }>(
      "/ui/mesh/device/update",
      {
        method: "POST",
        body: JSON.stringify({ device_id: deviceId, ...payload }),
      }
    );
    if (res.ok) {
      if (Array.isArray(res.devices)) setMeshDevices(res.devices);
      if (res.settings) setSettings(res.settings);
      showToast(payload.revoked ? "Device removed from mesh." : "Device updated & synced across mesh.");
      if (payload.revoked && editingDeviceId === deviceId) setEditingDeviceId(null);
    } else {
      showToast(res.detail || "Could not update mesh device.");
    }
  };

  const handlePingMeshDevice = async (deviceId: string, name: string) => {
    const res = await api<{ ok: boolean; message: string }>("/ui/mesh/device/ping", {
      method: "POST",
      body: JSON.stringify({ device_id: deviceId }),
    });
    showToast(res.message || (res.ok ? `Pinged ${name}.` : `Could not ping ${name}.`));
  };

  const handleTogglePriorityDevice = async (dev: MeshDevice) => {
    const currentlyPriority = Boolean(dev.is_priority);
    const cat = (dev.priority_category || dev.device_type || "other").toString();
    const res = await api<{
      ok?: boolean;
      detail?: string;
      devices?: MeshDevice[];
      priority_devices?: Record<string, string>;
      settings?: JarvisSettings;
    }>("/ui/mesh/priority", {
      method: "POST",
      body: JSON.stringify({
        device_id: dev.device_id,
        category: cat,
        enabled: !currentlyPriority,
      }),
    });
    if (res.ok) {
      if (Array.isArray(res.devices)) setMeshDevices(res.devices);
      if (res.settings) setSettings(res.settings);
      showToast(
        !currentlyPriority
          ? `${dev.display_name} set as Priority ${formatDeviceTypeLabel(cat)} & synced.`
          : `Cleared Priority status for ${dev.display_name}.`
      );
    } else {
      showToast(res.detail || "Could not update priority device.");
    }
  };

  const handleJoinMeshSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const uri = joinUriDraft.trim();
    if (!uri || joiningMesh) return;
    setJoiningMesh(true);
    try {
      const res = await api<{ ok?: boolean; detail?: string; devices?: MeshDevice[]; settings?: JarvisSettings }>(
        "/ui/mesh/join",
        {
          method: "POST",
          body: JSON.stringify({ uri }),
        }
      );
      if (res.ok) {
        if (Array.isArray(res.devices)) setMeshDevices(res.devices);
        if (res.settings) setSettings(res.settings);
        setJoinUriDraft("");
        setShowJoinMesh(false);
        showToast("Joined existing J.A.R.V.I.S. mesh!");
        void refreshBootstrap();
      } else {
        showToast(res.detail || "Could not join mesh from URI.");
      }
    } catch {
      showToast("Failed to reach mesh host.");
    } finally {
      setJoiningMesh(false);
    }
  };

  const handleEnrollVoiceprint = async () => {
    setVpBusy(true);
    setVpResult("Listening (2.4s) — say 'Hey Jarvis, check systems' clearly...");
    try {
      const res = await api<{ ok: boolean; count?: number; message?: string; settings?: JarvisSettings }>(
        "/ui/voiceprint/enroll",
        { method: "POST" }
      );
      if (res.ok) {
        setVpResult(`Sample captured (${res.count}/5 enrolled).`);
        if (res.settings) setSettings(res.settings);
      } else {
        setVpResult(res.message || "Enrollment failed.");
      }
    } finally {
      setVpBusy(false);
    }
  };

  const handleTestVoiceprint = async () => {
    setVpBusy(true);
    setVpResult("Listening (2.2s) — speak to verify your voiceprint...");
    try {
      const res = await api<{ ok: boolean; score?: number; threshold?: number; matched?: boolean; message?: string }>(
        "/ui/voiceprint/test",
        { method: "POST" }
      );
      if (res.ok) {
        setVpResult(
          `${res.matched ? "VERIFIED" : "REJECTED"} — cosine similarity ${res.score} (threshold ${res.threshold})`
        );
      } else {
        setVpResult(res.message || "Test failed.");
      }
    } finally {
      setVpBusy(false);
    }
  };

  const handleClearVoiceprint = async () => {
    const res = await api("/ui/voiceprint", { method: "DELETE" });
    if (res.settings) setSettings(res.settings);
    setVpResult("Enrolled voiceprints cleared.");
  };

  const handleCreateProtocol = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!protoName.trim() || !protoTrigger.trim() || !protoPrompt.trim()) return;
    await api("/ui/protocols", {
      method: "POST",
      body: JSON.stringify({
        name: protoName.trim(),
        trigger_phrase: protoTrigger.trim(),
        command_prompt: protoPrompt.trim(),
      }),
    });
    setProtoName("");
    setProtoTrigger("");
    setProtoPrompt("");
    showToast("Stark Protocol saved & synced.");
    void refreshBootstrap();
  };

  const themeKey = settings?.hud_color_theme || "JARVIS_AMBER";
  const onlineMeshPeers = meshDevices.filter(
    (d) => !d.is_self && d.device_id !== settings?.device_id && Boolean(d.online)
  );
  const meshOnlineTotal = 1 + onlineMeshPeers.length;

  return (
    <>
      <div className="titlebar">
        <div className="titlebar-left">
          <span className={`titlebar-dot ${powerEnabled ? "" : "off"}`} />
          <span>J.A.R.V.I.S.</span>
          <span style={{ fontSize: 11, letterSpacing: "0.04em", color: "var(--text-secondary)", fontWeight: 400 }}>
            Windows Edition v{appVersion}
          </span>
        </div>
        <div className="titlebar-controls">
          {toastMsg && (
            <span style={{ fontSize: 12, color: "var(--accent)", marginRight: 6 }}>{toastMsg}</span>
          )}
          <button
            type="button"
            className={`power-pill ${powerEnabled ? "on" : "off"}`}
            disabled={powerBusy}
            onClick={() => void handleTogglePower(!powerEnabled)}
            title={
              powerEnabled
                ? "Turn J.A.R.V.I.S. OFF (Anti-Cheat / Gaming Safe Standby)"
                : "Turn J.A.R.V.I.S. ON"
            }
          >
            <Power size={12} />
            <span>{powerEnabled ? "ON" : "OFF"}</span>
          </button>
          <span
            className={`badge ${onlineMeshPeers.length > 0 ? "badge-ok" : "badge-off"}`}
            style={{ fontSize: 10.5, padding: "2px 8px" }}
            title="Unified N-Device Mesh status"
          >
            {onlineMeshPeers.length > 0 ? `Mesh · ${meshOnlineTotal} online` : "Standalone"}
          </span>
          <div className="target-picker-wrap" ref={targetPickerRef}>
            <button
              type="button"
              className={`target-picker-pill ${remoteSession.active ? "controlling" : ""}`}
              onClick={() => setTargetPickerOpen((v) => !v)}
              title="Select target device for directives"
            >
              {remoteSession.active ? (
                <>
                  <Network size={12} />
                  <span>Controlling: {remoteSession.target_device_name}</span>
                  <span
                    role="button"
                    aria-label="Exit Remote Control"
                    title="Exit Remote Control (This PC)"
                    className="target-picker-exit"
                    onClick={(e) => {
                      e.stopPropagation();
                      void selectRemoteTarget("");
                    }}
                  >
                    <X size={10} />
                  </span>
                </>
              ) : (
                <>
                  <Monitor size={12} />
                  <span>This PC</span>
                  <ChevronDown size={11} />
                </>
              )}
            </button>
            {targetPickerOpen && (
              <div className="target-picker-menu">
                <button
                  type="button"
                  className={`target-picker-item ${!remoteSession.active ? "active" : ""}`}
                  onClick={() => void selectRemoteTarget("")}
                >
                  <span style={{ display: "inline-flex", alignItems: "center", gap: 7 }}>
                    <Monitor size={13} color="var(--accent)" />
                    This PC ({settings?.device_name || "Local"})
                  </span>
                  {!remoteSession.active && <span className="mesh-dot online" />}
                </button>
                {onlineMeshPeers.map((peer) => {
                  const selected =
                    remoteSession.active && remoteSession.target_device_id === peer.device_id;
                  return (
                    <button
                      key={peer.device_id}
                      type="button"
                      className={`target-picker-item ${selected ? "active" : ""}`}
                      onClick={() => void selectRemoteTarget(peer.device_id)}
                    >
                      <span style={{ display: "inline-flex", alignItems: "center", gap: 7, minWidth: 0 }}>
                        {renderDeviceIcon(peer.device_type)}
                        <span style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
                          {peer.display_name}
                        </span>
                      </span>
                      <span className="mesh-chip" style={{ fontSize: 10 }}>
                        {selected ? "Active" : peer.platform}
                      </span>
                    </button>
                  );
                })}
                {onlineMeshPeers.length === 0 && (
                  <div style={{ fontSize: 11, color: "var(--text-tertiary)", padding: "5px 8px" }}>
                    No other online mesh devices
                  </div>
                )}
              </div>
            )}
          </div>
          <button
            className="win-btn"
            title="Link Phone via QR"
            onClick={() => void openQrModal()}
          >
            <QrCode size={15} />
          </button>
          <button
            className="win-btn"
            title="Minimize"
            onClick={() => void window.jarvisDesktop?.windowControl("minimize")}
          >
            <Minus size={15} />
          </button>
          <button
            className="win-btn"
            title="Maximize"
            onClick={() => void window.jarvisDesktop?.windowControl("maximize")}
          >
            <Square size={12} />
          </button>
          <button
            className="win-btn"
            title="Hide to System Tray"
            onClick={() => void window.jarvisDesktop?.windowControl("hide")}
          >
            <X size={15} />
          </button>
          <button
            className="win-btn win-btn-quit"
            title="Shut down J.A.R.V.I.S. completely (stops all background processes)"
            onClick={handleQuitCompletely}
          >
            <PowerOff size={14} />
          </button>
        </div>
      </div>

      <div className="hud-layout">
        <aside className="sidebar">
          <button
            className={`nav-item ${tab === "overview" ? "active" : ""}`}
            onClick={() => setTab("overview")}
          >
            <Laptop size={16} /> Overview & Link
          </button>
          <button
            className={`nav-item ${tab === "notes" ? "active" : ""}`}
            onClick={() => setTab("notes")}
          >
            <FileText size={16} /> Notes
            {notes.length > 0 && (
              <span className="nav-count-badge">{notes.length}</span>
            )}
          </button>
          <button
            className={`nav-item ${tab === "core" ? "active" : ""}`}
            onClick={() => setTab("core")}
          >
            <Settings size={16} /> AI & Voice
          </button>
          <button
            className={`nav-item ${tab === "security" ? "active" : ""}`}
            onClick={() => setTab("security")}
          >
            <Shield size={16} /> Wake & Voiceprint
          </button>
          <button
            className={`nav-item ${tab === "ecosystem" ? "active" : ""}`}
            onClick={() => setTab("ecosystem")}
          >
            <Home size={16} /> Ecosystem
          </button>
          <button
            className={`nav-item ${tab === "routines" ? "active" : ""}`}
            onClick={() => setTab("routines")}
          >
            <Sparkles size={16} /> Memory & Routines
          </button>
          <button
            className={`nav-item ${tab === "about" ? "active" : ""}`}
            onClick={() => setTab("about")}
          >
            <Info size={16} /> About J.A.R.V.I.S.
          </button>

          <div className="sidebar-footer">
            <div style={{ fontSize: 11, color: "var(--text-secondary)" }}>HUD FINISH</div>
            <div className="swatch-row">
              {(Object.keys(STARK_FINISHES) as HudThemeKey[]).map((k) => {
                const f = STARK_FINISHES[k];
                const active = resolveFinish(themeKey).key === k;
                return (
                  <button
                    key={k}
                    className={`swatch-btn ${active ? "active" : ""}`}
                    onClick={() => void patchSettings({ hud_color_theme: k })}
                  >
                    <span className="swatch-dot" style={{ background: f.primary }} />
                    {f.label}
                  </button>
                );
              })}
            </div>
            <button className="btn" style={{ width: "100%" }} onClick={() => void openQrModal()}>
              <QrCode size={14} /> Add Device (QR)
            </button>
          </div>
        </aside>

        <main className="main-scroll">
          {tab === "overview" && (
            <>
              {!powerEnabled && (
                <section className="power-off-banner" role="status">
                  <div className="power-off-banner-copy">
                    <div className="power-off-banner-title">
                      <PowerOff size={16} /> J.A.R.V.I.S. is OFF — Anti-Cheat / Gaming Safe Standby
                    </div>
                    <div className="power-off-banner-desc">
                      J.A.R.V.I.S. is OFF — All overlays destroyed, microphone released, and background hooks stopped
                      (Anti-Cheat / Gaming Safe).
                    </div>
                  </div>
                  <div className="power-off-banner-actions">
                    <button
                      type="button"
                      className="btn btn-primary"
                      disabled={powerBusy}
                      onClick={() => void handleTogglePower(true)}
                    >
                      <Power size={14} /> Turn J.A.R.V.I.S. ON
                    </button>
                    <button
                      type="button"
                      className="btn btn-danger"
                      onClick={handleQuitCompletely}
                    >
                      <PowerOff size={14} /> Quit Completely
                    </button>
                  </div>
                </section>
              )}

              <section className="hero-card">
                <FibonacciOrb
                  size={156}
                  state={state}
                  rms={rms}
                  themeKey={themeKey}
                  onClick={() => void triggerWake()}
                />
                <div className={`hero-status ${powerEnabled ? "" : "power-off"}`}>
                  {!powerEnabled
                    ? "POWERED OFF • Anti-Cheat / Gaming Safe Standby"
                    : state === "IDLE"
                      ? remoteSession.active
                        ? `Controlling ${remoteSession.target_device_name} • Say "switch back" to return to This PC`
                        : settings?.hotkey_enabled
                          ? `Standby • Say "${settings?.wake_word_model?.replace("_", " ") || "Hey Jarvis"}" or press ${settings?.hotkey || "Alt+Space"}`
                          : `Standby • Say "${settings?.wake_word_model?.replace("_", " ") || "Hey Jarvis"}" or click the orb`
                      : state}
                </div>

                {(relayProgress || (state !== "IDLE" && caption)) && (
                  <div className="hero-progress-caption">
                    {relayProgress
                      ? `${relayProgress.from_device_name} · Step ${relayProgress.step}/${relayProgress.max_steps} — ${relayProgress.detail || relayProgress.tool}`
                      : caption}
                  </div>
                )}

                {pendingConfirm && (
                  <div className="overlay-auth-card" style={{ width: "100%", maxWidth: 520 }}>
                    <div className="overlay-auth-summary">
                      Confirmation required: {pendingConfirm.summary}
                    </div>
                    <div className="overlay-auth-actions">
                      <button className="btn btn-primary" onClick={() => void resolveConfirm(true)}>
                        Confirm Action
                      </button>
                      <button className="btn btn-danger" onClick={() => void resolveConfirm(false)}>
                        Cancel
                      </button>
                    </div>
                  </div>
                )}

                <form className="directive-bar" onSubmit={(e) => void handleDirectiveSubmit(e)}>
                  <input
                    className="input"
                    disabled={!powerEnabled}
                    placeholder={
                      !powerEnabled
                        ? "J.A.R.V.I.S. is switched OFF — turn ON above to send directives..."
                        : remoteSession.active
                          ? `Controlling ${remoteSession.target_device_name} — type a directive (or "switch back")...`
                          : "Type a directive for PC or Phone (EN / DE)..."
                    }
                    value={directiveText}
                    onChange={(e) => setDirectiveText(e.target.value)}
                  />
                  <button
                    type="button"
                    className="btn"
                    disabled={!powerEnabled}
                    onClick={() => void triggerWake()}
                    title="Voice input"
                  >
                    <Mic size={15} />
                  </button>
                  <button type="submit" className="btn btn-primary" disabled={!powerEnabled || sendingDirective}>
                    <Send size={14} /> Send
                  </button>
                </form>

                {lastReply && <div className="reply-bubble">{lastReply}</div>}
              </section>

              {/* Master Power & Anti-Cheat Safe Standby Control */}
              <section className={`card master-power-card ${powerEnabled ? "is-on" : "is-off"}`}>
                <div className="card-header" style={{ flexWrap: "wrap" }}>
                  <div className="card-title">
                    <Power size={17} color={powerEnabled ? "var(--success)" : "var(--danger)"} />
                    Master Power &amp; Gaming / Anti-Cheat Safe Standby
                    <span className={`badge ${powerEnabled ? "badge-ok" : "badge-danger"}`}>
                      {powerEnabled ? "ON · ACTIVE" : "OFF · ANTI-CHEAT SAFE"}
                    </span>
                  </div>
                  <div style={{ display: "flex", alignItems: "center", gap: 10 }}>
                    <button
                      type="button"
                      className={`toggle ${powerEnabled ? "on" : ""}`}
                      disabled={powerBusy}
                      aria-label="Toggle J.A.R.V.I.S. Master Power"
                      onClick={() => void handleTogglePower(!powerEnabled)}
                    />
                    <button
                      type="button"
                      className="btn btn-danger"
                      style={{ padding: "6px 11px", fontSize: 12 }}
                      title="Shut down J.A.R.V.I.S. completely (stops all background processes)"
                      onClick={handleQuitCompletely}
                    >
                      <PowerOff size={13} /> Quit Completely
                    </button>
                  </div>
                </div>
                <div style={{ fontSize: 12.5, color: "var(--text-secondary)", lineHeight: 1.5 }}>
                  Device-local switch for this Windows PC only (never turns off other mesh devices). Turning OFF
                  immediately destroys all overlay windows, releases the microphone, unregisters global hotkeys, and
                  halts background Win32 polling.
                </div>
              </section>

              {/* Unified N-Device Mesh Manager */}
              {(() => {
                const selfDevice =
                  meshDevices.find((d) => d.is_self || d.device_id === settings?.device_id) ||
                  (settings
                    ? {
                        device_id: settings.device_id,
                        display_name: settings.device_name || "Windows PC",
                        device_type: settings.device_type || "desktop",
                        platform: "windows",
                        capabilities: [],
                        lan_urls: [],
                        vpn_urls: [],
                        per_device_settings: {
                          wake_word_enabled: settings.wake_word_enabled,
                          tts_enabled: settings.tts_enabled,
                          show_overlay_captions: settings.show_overlay_captions,
                          hotkey_enabled: settings.hotkey_enabled,
                          live_clipboard_auto_sync: settings.live_clipboard_auto_sync,
                          conversation_continuity_enabled: settings.conversation_continuity_enabled,
                        },
                        battery_pct: telemetry?.battery_pct ?? null,
                        charging: telemetry?.battery_charging ?? null,
                        app_version: appVersion,
                        last_seen_ms: Date.now(),
                        updated_at_ms: Date.now(),
                        revoked: 0,
                        is_self: true,
                        online: true,
                        is_priority: Boolean(
                          settings.priority_devices &&
                            Object.values(settings.priority_devices).includes(settings.device_id)
                        ),
                        priority_category:
                          (settings.priority_devices &&
                            Object.entries(settings.priority_devices).find(
                              ([, pid]) => pid === settings.device_id
                            )?.[0]) ||
                          null,
                      }
                    : null);
                const peerDevices = meshDevices.filter(
                  (d) => !d.is_self && d.device_id !== settings?.device_id
                );
                const onlineCount = (selfDevice ? 1 : 0) + peerDevices.filter((d) => d.online).length;

                return (
                  <section className="card">
                    <div className="card-header" style={{ flexWrap: "wrap" }}>
                      <div className="card-title">
                        <Network size={17} color="var(--accent)" />
                        Mesh Devices
                        <span className="badge badge-ok">{onlineCount} ONLINE</span>
                      </div>
                      <div style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
                        <button
                          className="btn"
                          onClick={() => setShowJoinMesh((v) => !v)}
                        >
                          <Link2 size={14} /> Join Existing Mesh
                        </button>
                        <button className="btn btn-primary" onClick={() => void openQrModal()}>
                          <QrCode size={14} /> Add Device (QR)
                        </button>
                      </div>
                    </div>

                    {showJoinMesh && (
                      <form className="mesh-join-bar" onSubmit={(e) => void handleJoinMeshSubmit(e)}>
                        <input
                          className="input"
                          placeholder="Paste jarvis-mesh://v2?... or jarvis-pair://v1?... URI from Android, iPad, or PC"
                          value={joinUriDraft}
                          onChange={(e) => setJoinUriDraft(e.target.value)}
                        />
                        <button type="submit" className="btn btn-primary" disabled={joiningMesh || !joinUriDraft.trim()}>
                          {joiningMesh ? "Joining..." : "Join Mesh"}
                        </button>
                      </form>
                    )}

                    {/* Pinned This Device Card */}
                    {selfDevice && (
                      <div className="mesh-device-card is-self">
                        <div className="mesh-device-row">
                          <div className="mesh-device-meta">
                            <span className="mesh-dot online" />
                            {renderDeviceIcon(selfTypeDraft || selfDevice.device_type)}
                            <span className="mesh-chip accent">THIS DEVICE</span>
                            {selfDevice.is_priority && (
                              <span className="mesh-chip accent" style={{ display: "inline-flex", alignItems: "center", gap: 3 }}>
                                <Star size={10} fill="currentColor" /> PRIORITY
                              </span>
                            )}
                            <span className="mesh-chip">Windows</span>
                            {selfDevice.battery_pct != null && (
                              <span className="mesh-chip">
                                {selfDevice.battery_pct}%{selfDevice.charging ? " ⚡" : ""}
                              </span>
                            )}
                            <span style={{ fontSize: 11, color: "var(--text-tertiary)", fontFamily: "monospace" }}>
                              {selfDevice.device_id}
                            </span>
                          </div>
                          <div style={{ display: "flex", gap: 6, flexWrap: "wrap" }}>
                            <button
                              className={`btn ${selfDevice.is_priority ? "btn-primary" : ""}`}
                              onClick={() => void handleTogglePriorityDevice(selfDevice)}
                              title={
                                selfDevice.is_priority
                                  ? `Remove Priority ${formatDeviceTypeLabel(selfDevice.priority_category || selfDevice.device_type)}`
                                  : `Set as Priority ${formatDeviceTypeLabel(selfTypeDraft || selfDevice.device_type)}`
                              }
                              style={{ padding: "6px 11px", fontSize: 12 }}
                            >
                              <Star size={13} fill={selfDevice.is_priority ? "currentColor" : "none"} />{" "}
                              {selfDevice.is_priority ? "Priority" : "Set Priority"}
                            </button>
                            <button
                              className="btn"
                              onClick={() => openDeviceEditDrawer(selfDevice)}
                              style={{ padding: "6px 11px", fontSize: 12 }}
                            >
                              <Pencil size={13} /> {editingDeviceId === selfDevice.device_id ? "Close" : "Settings"}
                            </button>
                          </div>
                        </div>

                        <div style={{ display: "flex", gap: 8, flexWrap: "wrap", alignItems: "center" }}>
                          <input
                            className="input"
                            style={{ flex: "2 1 180px" }}
                            value={selfNameDraft}
                            placeholder="Device Name"
                            onChange={(e) => setSelfNameDraft(e.target.value)}
                          />
                          <select
                            className="select"
                            style={{ flex: "1 1 130px" }}
                            value={selfTypeDraft}
                            onChange={(e) => setSelfTypeDraft(e.target.value)}
                          >
                            {DEVICE_TYPE_OPTIONS.map((opt) => (
                              <option key={opt.value} value={opt.value}>
                                {opt.label}
                              </option>
                            ))}
                          </select>
                          <button
                            className="btn btn-primary"
                            onClick={() =>
                              void handleSaveDeviceUpdate(selfDevice.device_id, {
                                display_name: selfNameDraft.trim() || selfDevice.display_name,
                                device_type: selfTypeDraft,
                              })
                            }
                          >
                            Save
                          </button>
                        </div>

                        {editingDeviceId === selfDevice.device_id && (
                          <div className="mesh-drawer">
                            <div className="setting-row">
                              <div>
                                <div className="setting-label">Wake Word</div>
                                <div className="setting-desc">Hands-free local ONNX wake word on this PC.</div>
                              </div>
                              <button
                                className={`toggle ${editPerDeviceDraft.wake_word_enabled ? "on" : ""}`}
                                onClick={() =>
                                  setEditPerDeviceDraft((d) => ({ ...d, wake_word_enabled: !d.wake_word_enabled }))
                                }
                              />
                            </div>
                            <div className="setting-row">
                              <div>
                                <div className="setting-label">TTS Speech</div>
                                <div className="setting-desc">Spoken J.A.R.V.I.S. replies on this device.</div>
                              </div>
                              <button
                                className={`toggle ${editPerDeviceDraft.tts_enabled ? "on" : ""}`}
                                onClick={() =>
                                  setEditPerDeviceDraft((d) => ({ ...d, tts_enabled: !d.tts_enabled }))
                                }
                              />
                            </div>
                            <div className="setting-row">
                              <div>
                                <div className="setting-label">Overlay Captions</div>
                                <div className="setting-desc">Show live spoken text above the 3D orb (off by default).</div>
                              </div>
                              <button
                                className={`toggle ${editPerDeviceDraft.show_overlay_captions ? "on" : ""}`}
                                onClick={() =>
                                  setEditPerDeviceDraft((d) => ({
                                    ...d,
                                    show_overlay_captions: !d.show_overlay_captions,
                                  }))
                                }
                              />
                            </div>
                            <div className="setting-row">
                              <div>
                                <div className="setting-label">Global Hotkey</div>
                                <div className="setting-desc">Off by default — summon shortcut on Windows.</div>
                              </div>
                              <button
                                className={`toggle ${editPerDeviceDraft.hotkey_enabled ? "on" : ""}`}
                                onClick={() =>
                                  setEditPerDeviceDraft((d) => ({ ...d, hotkey_enabled: !d.hotkey_enabled }))
                                }
                              />
                            </div>
                            <div className="setting-row">
                              <div>
                                <div className="setting-label">Live Clipboard Auto-Sync (Off by default · Privacy Shielded)</div>
                                <div className="setting-desc">Off by default — opt-in automatic clipboard sync across mesh. Skips password managers &amp; banking apps.</div>
                              </div>
                              <button
                                className={`toggle ${editPerDeviceDraft.live_clipboard_auto_sync ? "on" : ""}`}
                                onClick={() =>
                                  setEditPerDeviceDraft((d) => ({
                                    ...d,
                                    live_clipboard_auto_sync: !d.live_clipboard_auto_sync,
                                  }))
                                }
                              />
                            </div>
                            <div style={{ display: "flex", justifyContent: "flex-end", gap: 8 }}>
                              <button
                                className="btn btn-primary"
                                onClick={async () => {
                                  await handleSaveDeviceUpdate(selfDevice.device_id, {
                                    display_name: selfNameDraft.trim() || selfDevice.display_name,
                                    device_type: selfTypeDraft,
                                    per_device_settings: editPerDeviceDraft,
                                  });
                                  setEditingDeviceId(null);
                                }}
                              >
                                Save &amp; Sync
                              </button>
                            </div>
                          </div>
                        )}
                      </div>
                    )}

                    {/* All Other Mesh Devices */}
                    {peerDevices.length === 0 ? (
                      <div style={{ fontSize: 12.5, color: "var(--text-secondary)", lineHeight: 1.5 }}>
                        No other devices in this mesh yet. Click <strong>Add Device (QR)</strong> to pair an Android
                        phone, iPhone, iPad, or another PC — or click <strong>Join Existing Mesh</strong> to paste a
                        Mesh URI from another device.
                      </div>
                    ) : (
                      peerDevices.map((dev) => {
                        const isEditing = editingDeviceId === dev.device_id;
                        return (
                          <div key={dev.device_id} className="mesh-device-card">
                            <div className="mesh-device-row">
                              <div className="mesh-device-meta">
                                <span className={`mesh-dot ${dev.online ? "online" : "offline"}`} />
                                {renderDeviceIcon(dev.device_type)}
                                <div style={{ minWidth: 0 }}>
                                  <div style={{ fontSize: 13.5, fontWeight: 600, display: "flex", alignItems: "center", gap: 6, flexWrap: "wrap" }}>
                                    <span>{dev.display_name}</span>
                                    {dev.is_priority && (
                                      <span className="mesh-chip accent" style={{ display: "inline-flex", alignItems: "center", gap: 3 }}>
                                        <Star size={10} fill="currentColor" /> PRIORITY
                                      </span>
                                    )}
                                    <span className="mesh-chip">{formatDeviceTypeLabel(dev.device_type)}</span>
                                    <span className="mesh-chip">{dev.platform}</span>
                                    {dev.battery_pct != null && (
                                      <span className="mesh-chip">
                                        {dev.battery_pct}%{dev.charging ? " ⚡" : ""}
                                      </span>
                                    )}
                                  </div>
                                  <div style={{ fontSize: 11, color: "var(--text-secondary)" }}>
                                    {dev.online ? "Online" : "Offline"} • {dev.device_id}
                                  </div>
                                </div>
                              </div>
                              <div style={{ display: "flex", gap: 6, flexWrap: "wrap" }}>
                                <button
                                  className={`btn ${dev.is_priority ? "btn-primary" : ""}`}
                                  style={{ padding: "6px 10px", fontSize: 12 }}
                                  title={
                                    dev.is_priority
                                      ? `Remove Priority ${formatDeviceTypeLabel(dev.priority_category || dev.device_type)}`
                                      : `Set as Priority ${formatDeviceTypeLabel(dev.device_type)}`
                                  }
                                  onClick={() => void handleTogglePriorityDevice(dev)}
                                >
                                  <Star size={13} fill={dev.is_priority ? "currentColor" : "none"} />{" "}
                                  {dev.is_priority ? "Priority" : "Set Priority"}
                                </button>
                                <button
                                  className="btn"
                                  style={{ padding: "6px 10px", fontSize: 12 }}
                                  disabled={!dev.online}
                                  onClick={() => void handlePingMeshDevice(dev.device_id, dev.display_name)}
                                >
                                  <Bell size={13} /> Ping
                                </button>
                                <button
                                  className="btn"
                                  style={{ padding: "6px 10px", fontSize: 12 }}
                                  onClick={() => openDeviceEditDrawer(dev)}
                                >
                                  <Pencil size={13} /> {isEditing ? "Close" : "Edit"}
                                </button>
                                <button
                                  className="btn btn-danger"
                                  style={{ padding: "6px 10px", fontSize: 12 }}
                                  onClick={() => void handleSaveDeviceUpdate(dev.device_id, { revoked: true })}
                                >
                                  <Trash2 size={13} /> Remove
                                </button>
                              </div>
                            </div>

                            {isEditing && (
                              <div className="mesh-drawer">
                                <div className="grid-2">
                                  <div className="field-col">
                                    <label className="field-label">Device Name</label>
                                    <input
                                      className="input"
                                      value={editNameDraft}
                                      onChange={(e) => setEditNameDraft(e.target.value)}
                                    />
                                  </div>
                                  <div className="field-col">
                                    <label className="field-label">Device Type</label>
                                    <select
                                      className="select"
                                      value={editTypeDraft}
                                      onChange={(e) => setEditTypeDraft(e.target.value)}
                                    >
                                      {DEVICE_TYPE_OPTIONS.map((opt) => (
                                        <option key={opt.value} value={opt.value}>
                                          {opt.label}
                                        </option>
                                      ))}
                                    </select>
                                  </div>
                                </div>

                                <div className="setting-row">
                                  <div>
                                    <div className="setting-label">Wake Word</div>
                                    <div className="setting-desc">Enable hands-free wake word on {dev.display_name}.</div>
                                  </div>
                                  <button
                                    className={`toggle ${editPerDeviceDraft.wake_word_enabled ? "on" : ""}`}
                                    onClick={() =>
                                      setEditPerDeviceDraft((d) => ({ ...d, wake_word_enabled: !d.wake_word_enabled }))
                                    }
                                  />
                                </div>

                                <div className="setting-row">
                                  <div>
                                    <div className="setting-label">TTS Speech</div>
                                    <div className="setting-desc">Spoken replies on {dev.display_name}.</div>
                                  </div>
                                  <button
                                    className={`toggle ${editPerDeviceDraft.tts_enabled ? "on" : ""}`}
                                    onClick={() =>
                                      setEditPerDeviceDraft((d) => ({ ...d, tts_enabled: !d.tts_enabled }))
                                    }
                                  />
                                </div>

                                <div className="setting-row">
                                  <div>
                                    <div className="setting-label">Captions</div>
                                    <div className="setting-desc">Display overlay captions on {dev.display_name}.</div>
                                  </div>
                                  <button
                                    className={`toggle ${editPerDeviceDraft.show_overlay_captions ? "on" : ""}`}
                                    onClick={() =>
                                      setEditPerDeviceDraft((d) => ({
                                        ...d,
                                        show_overlay_captions: !d.show_overlay_captions,
                                      }))
                                    }
                                  />
                                </div>

                                {dev.platform === "windows" && (
                                  <div className="setting-row">
                                    <div>
                                      <div className="setting-label">Global Hotkey</div>
                                      <div className="setting-desc">Windows global summon shortcut on {dev.display_name}.</div>
                                    </div>
                                    <button
                                      className={`toggle ${editPerDeviceDraft.hotkey_enabled ? "on" : ""}`}
                                      onClick={() =>
                                        setEditPerDeviceDraft((d) => ({ ...d, hotkey_enabled: !d.hotkey_enabled }))
                                      }
                                    />
                                  </div>
                                )}

                                <div className="setting-row">
                                  <div>
                                    <div className="setting-label">Live Clipboard Auto-Sync (Off by default · Privacy Shielded)</div>
                                    <div className="setting-desc">Off by default — opt-in automatic clipboard sync. Skips password managers &amp; banking apps.</div>
                                  </div>
                                  <button
                                    className={`toggle ${editPerDeviceDraft.live_clipboard_auto_sync ? "on" : ""}`}
                                    onClick={() =>
                                      setEditPerDeviceDraft((d) => ({
                                        ...d,
                                        live_clipboard_auto_sync: !d.live_clipboard_auto_sync,
                                      }))
                                    }
                                  />
                                </div>

                                <div style={{ display: "flex", justifyContent: "flex-end", gap: 8 }}>
                                  <button className="btn" onClick={() => setEditingDeviceId(null)}>
                                    Cancel
                                  </button>
                                  <button
                                    className="btn btn-primary"
                                    onClick={async () => {
                                      await handleSaveDeviceUpdate(dev.device_id, {
                                        display_name: editNameDraft.trim() || dev.display_name,
                                        device_type: editTypeDraft,
                                        per_device_settings: editPerDeviceDraft,
                                      });
                                      setEditingDeviceId(null);
                                    }}
                                  >
                                    Save &amp; Sync
                                  </button>
                                </div>
                              </div>
                            )}
                          </div>
                        );
                      })
                    )}
                  </section>
                );
              })()}

              <div className="grid-2">
                {/* Companion Quick Status Card */}
                <section className="card">
                  <div className="card-header">
                    <div className="card-title">
                      <Smartphone size={17} color="var(--accent)" />
                      {phone?.connected || settings?.paired_phone_name
                        ? phone?.device_name || settings?.paired_phone_name || "Linked Phone"
                        : "Android Companion (Optional)"}
                    </div>
                    <span className={`badge ${phone?.connected ? "badge-ok" : "badge-off"}`}>
                      {phone?.connected
                        ? "ONLINE"
                        : settings?.paired_phone_name
                          ? "OFFLINE"
                          : "STANDALONE"}
                    </span>
                  </div>

                  {phone?.connected || settings?.paired_phone_name ? (
                    <>
                      <div className="stat-grid">
                        <div className="stat-tile">
                          <div className="stat-label">Battery</div>
                          <div className="stat-value">
                            {phone?.battery_pct != null
                              ? `${phone.battery_pct}%${phone.charging ? " ⚡" : ""}`
                              : "—"}
                          </div>
                        </div>
                        <div className="stat-tile">
                          <div className="stat-label">Network</div>
                          <div className="stat-value">{phone?.network || "—"}</div>
                        </div>
                        <div className="stat-tile">
                          <div className="stat-label">Reminders</div>
                          <div className="stat-value">{phone?.upcoming_reminders ?? 0} active</div>
                        </div>
                        <div className="stat-tile">
                          <div className="stat-label">Wake Arbitration</div>
                          <div className="stat-value">{phone?.connected ? "Armed (<65ms)" : "Standalone"}</div>
                        </div>
                      </div>

                      <div style={{ display: "flex", gap: 8 }}>
                        <button
                          className="btn"
                          style={{ flex: 1 }}
                          disabled={!phone?.connected}
                          onClick={() => void handleRingPhone()}
                        >
                          <Bell size={14} /> Find Phone
                        </button>
                        <button className="btn btn-primary" onClick={() => void openQrModal()}>
                          <QrCode size={14} /> Pair QR
                        </button>
                        <button
                          className="btn btn-danger"
                          onClick={async () => {
                            await api("/ui/phone/unlink", { method: "POST" });
                            showToast("Phone unlinked — running in standalone mode.");
                            void refreshBootstrap();
                          }}
                        >
                          Unlink
                        </button>
                      </div>
                    </>
                  ) : (
                    <>
                      <div style={{ fontSize: 12.5, color: "var(--text-secondary)", lineHeight: 1.5 }}>
                        J.A.R.V.I.S. for Windows runs completely standalone on this PC. Optionally pair any Android
                        phone via QR code for instant tab/route handoff, clipboard &amp; file beam, and memory sync.
                      </div>
                      <div style={{ display: "flex", gap: 8 }}>
                        <button className="btn btn-primary" style={{ flex: 1 }} onClick={() => void openQrModal()}>
                          <QrCode size={14} /> Link Android Phone (Optional)
                        </button>
                      </div>
                    </>
                  )}
                </section>

                {/* Universal Windows PC Telemetry Card */}
                <section className="card">
                  <div className="card-header">
                    <div className="card-title">
                      <Cpu size={17} color="var(--accent)" />
                      System Telemetry
                    </div>
                    <span className={`badge ${!powerEnabled ? "badge-off" : wakeRunning ? "badge-ok" : "badge-warn"}`}>
                      {!powerEnabled ? "POWERED OFF" : wakeRunning ? "WAKE LISTENING" : wakeError ? "MIC ERROR" : "WAKE PAUSED"}
                    </span>
                  </div>

                  <div className="stat-grid">
                    <div className="stat-tile">
                      <div className="stat-label">CPU Load</div>
                      <div className="stat-value">
                        {telemetry ? `${telemetry.cpu_pct}% (${telemetry.cpu_cores}T)` : "—"}
                      </div>
                    </div>
                    <div className="stat-tile">
                      <div className="stat-label">Memory (RAM)</div>
                      <div className="stat-value">
                        {telemetry ? `${telemetry.ram_used_gb} / ${telemetry.ram_total_gb} GB` : "—"}
                      </div>
                    </div>
                    <div className="stat-tile">
                      <div className="stat-label">
                        {telemetry?.gpu?.name?.replace("NVIDIA GeForce ", "") || "Graphics (GPU)"}
                      </div>
                      <div className="stat-value">
                        {telemetry?.gpu
                          ? telemetry.gpu.temp_c != null && telemetry.gpu.load_pct != null
                            ? `${telemetry.gpu.temp_c}°C • ${telemetry.gpu.load_pct}%`
                            : telemetry.gpu.vram_total_mb != null
                              ? `${Math.round(telemetry.gpu.vram_total_mb / 1024 * 10) / 10} GB VRAM`
                              : "Detected"
                          : "Integrated"}
                      </div>
                    </div>
                    <div className="stat-tile">
                      <div className="stat-label">
                        {telemetry?.battery_pct != null ? "Battery" : "VRAM / Power"}
                      </div>
                      <div className="stat-value">
                        {telemetry?.battery_pct != null
                          ? `${telemetry.battery_pct}%${telemetry.battery_charging ? " ⚡" : ""}`
                          : telemetry?.gpu?.vram_used_mb != null
                            ? `${telemetry.gpu.vram_used_mb} MB`
                            : "AC Power"}
                      </div>
                    </div>
                  </div>
                  <div style={{ fontSize: 12, color: "var(--text-secondary)" }}>
                    ONNX Wake Word &amp; SpeakerNet run strictly on CPU (0 MB GPU VRAM overhead).
                  </div>
                </section>
              </div>
            </>
          )}

          {tab === "notes" && (() => {
            const notebooks = [
              "All",
              ...Array.from(new Set(notes.map((n) => n.notebook || "Inbox"))).sort(),
            ];
            const q = noteSearch.trim().toLowerCase();
            const filteredNotes = notes.filter((n) => {
              if (noteNotebookFilter !== "All" && (n.notebook || "Inbox") !== noteNotebookFilter) {
                return false;
              }
              if (!q) return true;
              const hay = `${n.title} ${n.notebook} ${(n.tags || []).join(" ")} ${n.content_md}`.toLowerCase();
              return hay.includes(q);
            });
            const selectedNote =
              notes.find((n) => n.note_id === selectedNoteId) || filteredNotes[0] || null;

            const startEditingNote = (n: SmartNote) => {
              setSelectedNoteId(n.note_id);
              setNoteTitleDraft(n.title || "");
              setNoteNotebookDraft(n.notebook || "Inbox");
              setNoteTagsDraft((n.tags || []).join(", "));
              setNoteContentDraft(n.content_md || "");
              setNoteEditMode(true);
            };

            const handleCreateHudNote = async () => {
              if (noteBusy) return;
              setNoteBusy(true);
              try {
                const res = await api("/notes", {
                  method: "POST",
                  body: JSON.stringify({
                    title: "Untitled Note",
                    content_md: "",
                    notebook: noteNotebookFilter !== "All" ? noteNotebookFilter : "Inbox",
                    open_window: false,
                  }),
                });
                if (res.note) {
                  if (Array.isArray(res.state?.notes)) setNotes(res.state.notes);
                  startEditingNote(res.note);
                  showToast("Created new note");
                }
              } finally {
                setNoteBusy(false);
              }
            };

            const handleSaveHudNote = async () => {
              if (!selectedNote || noteBusy) return;
              setNoteBusy(true);
              try {
                const tags = noteTagsDraft
                  .split(",")
                  .map((t) => t.trim())
                  .filter(Boolean);
                const res = await api(`/notes/${encodeURIComponent(selectedNote.note_id)}`, {
                  method: "PUT",
                  body: JSON.stringify({
                    title: noteTitleDraft.trim() || "Untitled Note",
                    notebook: noteNotebookDraft.trim() || "Inbox",
                    tags,
                    content_md: noteContentDraft,
                  }),
                });
                if (res.ok) {
                  if (Array.isArray(res.state?.notes)) setNotes(res.state.notes);
                  setNoteEditMode(false);
                  showToast("Note saved & synced");
                }
              } finally {
                setNoteBusy(false);
              }
            };

            const handlePopOutNote = async (noteId?: string) => {
              const target = noteId || selectedNote?.note_id || "active";
              const res = await api(`/notes/${encodeURIComponent(target)}/open-window`, {
                method: "POST",
                body: JSON.stringify({}),
              });
              if (res.state && window.jarvisDesktop?.notesWindowOpenOrUpdate) {
                void window.jarvisDesktop.notesWindowOpenOrUpdate(res.state);
              }
              showToast("Opened Floating Note Studio");
            };

            const handleToggleHudCheckbox = async (lineIdx: number) => {
              if (!selectedNote || noteBusy) return;
              const res = await api(
                `/notes/${encodeURIComponent(selectedNote.note_id)}/toggle-checkbox`,
                {
                  method: "POST",
                  body: JSON.stringify({ line_index: lineIdx }),
                }
              );
              if (res.ok && Array.isArray(res.state?.notes)) {
                setNotes(res.state.notes);
              }
            };

            const handleExportHudNote = async () => {
              if (!selectedNote || noteBusy) return;
              const res = await api(`/notes/${encodeURIComponent(selectedNote.note_id)}/export`, {
                method: "POST",
                body: JSON.stringify({}),
              });
              if (res.ok && res.path) {
                showToast(`Exported to ${res.path}`);
              } else {
                showToast(res.detail || "Export failed");
              }
            };

            const handleExportHudNoteToKeep = async () => {
              if (!selectedNote || noteBusy) return;
              const text = `${selectedNote.title}\n\n${selectedNote.content_md || ""}`.trim();
              try {
                await navigator.clipboard.writeText(text);
              } catch {
                // backend copies via clip.exe as well
              }
              try {
                const res = await api<{ ok?: boolean; opened?: boolean; message?: string }>(
                  `/notes/${encodeURIComponent(selectedNote.note_id)}/export-keep`,
                  { method: "POST" }
                );
                if (!res?.opened) {
                  openExternalUrl("https://keep.google.com/");
                }
                showToast(res?.message || "Copied & opened Google Keep (press Ctrl+V).");
              } catch {
                openExternalUrl("https://keep.google.com/");
                showToast("Copied & opened Google Keep (press Ctrl+V).");
              }
            };

            const handleTogglePinHudNote = async () => {
              if (!selectedNote || noteBusy) return;
              const nextPinned = !Boolean(selectedNote.pinned);
              const res = await api(`/notes/${encodeURIComponent(selectedNote.note_id)}`, {
                method: "PUT",
                body: JSON.stringify({ pinned: nextPinned }),
              });
              if (res.ok && Array.isArray(res.state?.notes)) {
                setNotes(res.state.notes);
                showToast(nextPinned ? "Pinned note" : "Unpinned note");
              }
            };

            const handleDeleteHudNote = async () => {
              if (!selectedNote || noteBusy) return;
              const res = await api(`/notes/${encodeURIComponent(selectedNote.note_id)}`, {
                method: "DELETE",
              });
              if (res.ok) {
                setNoteEditMode(false);
                if (Array.isArray(res.state?.notes)) {
                  setNotes(res.state.notes);
                  setSelectedNoteId(res.state.notes[0]?.note_id || null);
                }
                showToast("Note deleted across mesh");
              }
            };

            return (
              <>
                <section className="card">
                  <div className="card-header" style={{ flexWrap: "wrap", gap: 8 }}>
                    <div className="card-title">
                      <FileText size={16} color="var(--accent)" /> Smart Notes Studio
                      <span className="mesh-chip">{notes.length} synced</span>
                    </div>
                    <div style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
                      {Boolean(settings?.is_google_workspace_connected) && (
                        <button
                          className="btn"
                          disabled={googleSyncing}
                          onClick={() => void handleSyncGoogleDriveNotes()}
                          title="Sync Smart Notes bidirectionally with Google Drive folder 'J.A.R.V.I.S. Notes'"
                        >
                          <Cloud size={14} /> {googleSyncing ? "Syncing..." : "Sync Drive"}
                        </button>
                      )}
                      <button
                        className="btn"
                        disabled={noteBusy}
                        onClick={() => void handleCreateHudNote()}
                      >
                        <Plus size={14} /> New Note
                      </button>
                      <button
                        className="btn primary"
                        onClick={() => void handlePopOutNote(selectedNote?.note_id)}
                      >
                        <ExternalLink size={14} /> Pop Out Floating Window
                      </button>
                    </div>
                  </div>

                  <div className="notes-hud-split">
                    <div className="notes-hud-list-pane">
                      <div className="notes-hud-search-wrap">
                        <Search size={13} color="var(--text-secondary)" />
                        <input
                          className="notes-hud-search"
                          placeholder="Search notes, tags, notebooks..."
                          value={noteSearch}
                          onChange={(e) => setNoteSearch(e.target.value)}
                        />
                      </div>

                      <div className="notes-hud-filter-row">
                        {notebooks.map((nb) => (
                          <button
                            key={nb}
                            type="button"
                            className={`notes-hud-filter-chip ${noteNotebookFilter === nb ? "active" : ""}`}
                            onClick={() => setNoteNotebookFilter(nb)}
                          >
                            {nb}
                          </button>
                        ))}
                      </div>

                      <div className="notes-hud-list">
                        {filteredNotes.length === 0 ? (
                          <div className="notes-hud-empty-list">
                            No notes match yet. Say &ldquo;Note down the most important facts from my screen&rdquo; or click <strong>+ New Note</strong>.
                          </div>
                        ) : (
                          filteredNotes.map((n) => {
                            const isSelected = selectedNote?.note_id === n.note_id;
                            return (
                              <button
                                key={n.note_id}
                                type="button"
                                className={`notes-hud-item ${isSelected ? "active" : ""}`}
                                onClick={() => {
                                  setSelectedNoteId(n.note_id);
                                  setNoteEditMode(false);
                                }}
                              >
                                <div className="notes-hud-item-top">
                                  <span className="notes-hud-item-title">
                                    {Boolean(n.pinned) && (
                                      <Star size={11} color="var(--accent)" style={{ marginRight: 5 }} />
                                    )}
                                    {n.title}
                                  </span>
                                  <span className="notes-hud-item-nb">{n.notebook}</span>
                                </div>
                                <div className="notes-hud-item-snippet">
                                  {(n.content_md || "").replace(/\s+/g, " ").trim().slice(0, 90) || "(Empty note)"}
                                </div>
                                {(n.tags || []).length > 0 && (
                                  <div className="notes-hud-item-tags">
                                    {(n.tags || []).slice(0, 4).map((t) => (
                                      <span key={t} className="ns-tag-chip">#{t}</span>
                                    ))}
                                  </div>
                                )}
                              </button>
                            );
                          })
                        )}
                      </div>
                    </div>

                    <div className="notes-hud-detail-pane">
                      {selectedNote ? (
                        <>
                          <div className="notes-hud-detail-header">
                            <div style={{ minWidth: 0 }}>
                              <div className="notes-hud-detail-title">{selectedNote.title}</div>
                              <div style={{ display: "flex", gap: 6, flexWrap: "wrap", marginTop: 4 }}>
                                <span className="ns-meta-chip">{selectedNote.notebook || "Inbox"}</span>
                                {(selectedNote.tags || []).map((t) => (
                                  <span key={t} className="ns-tag-chip">#{t}</span>
                                ))}
                              </div>
                            </div>
                            <div style={{ display: "flex", gap: 5, flexWrap: "wrap" }}>
                              <button
                                className="btn"
                                style={{ padding: "5px 9px", fontSize: 11.5 }}
                                onClick={() =>
                                  noteEditMode
                                    ? setNoteEditMode(false)
                                    : startEditingNote(selectedNote)
                                }
                              >
                                {noteEditMode ? <Eye size={13} /> : <Edit3 size={13} />}
                                {noteEditMode ? "Preview" : "Edit"}
                              </button>
                              <button
                                className="btn"
                                style={{ padding: "5px 9px", fontSize: 11.5 }}
                                onClick={() => void handleTogglePinHudNote()}
                                title={selectedNote.pinned ? "Unpin note" : "Pin note"}
                              >
                                {selectedNote.pinned ? <PinOff size={13} /> : <Pin size={13} />}
                              </button>
                              <button
                                className="btn"
                                style={{ padding: "5px 9px", fontSize: 11.5 }}
                                onClick={() => void handleExportHudNoteToKeep()}
                                title="Copy formatted note & open Google Keep (paste with Ctrl+V)"
                              >
                                <StickyNote size={13} /> Keep
                              </button>
                              <button
                                className="btn"
                                style={{ padding: "5px 9px", fontSize: 11.5 }}
                                onClick={() => void handleExportHudNote()}
                                title="Export as .md"
                              >
                                <Download size={13} /> Export .md
                              </button>
                              <button
                                className="btn"
                                style={{ padding: "5px 9px", fontSize: 11.5, color: "#fca5a5" }}
                                onClick={() => void handleDeleteHudNote()}
                                title="Delete note"
                              >
                                <Trash2 size={13} />
                              </button>
                            </div>
                          </div>

                          {noteEditMode ? (
                            <div className="notes-hud-editor">
                              <input
                                className="input"
                                value={noteTitleDraft}
                                onChange={(e) => setNoteTitleDraft(e.target.value)}
                                placeholder="Note title"
                              />
                              <div style={{ display: "grid", gridTemplateColumns: "1fr 1fr", gap: 8 }}>
                                <input
                                  className="input"
                                  value={noteNotebookDraft}
                                  onChange={(e) => setNoteNotebookDraft(e.target.value)}
                                  placeholder="Notebook"
                                />
                                <input
                                  className="input"
                                  value={noteTagsDraft}
                                  onChange={(e) => setNoteTagsDraft(e.target.value)}
                                  placeholder="Tags (comma-separated)"
                                />
                              </div>
                              <textarea
                                className="notes-hud-textarea"
                                value={noteContentDraft}
                                onChange={(e) => setNoteContentDraft(e.target.value)}
                                placeholder="Write Markdown notes..."
                              />
                              <div style={{ display: "flex", justifyContent: "flex-end", gap: 8 }}>
                                <button
                                  className="btn"
                                  onClick={() => setNoteEditMode(false)}
                                >
                                  Cancel
                                </button>
                                <button
                                  className="btn primary"
                                  disabled={noteBusy}
                                  onClick={() => void handleSaveHudNote()}
                                >
                                  <Check size={13} /> Save Note
                                </button>
                              </div>
                            </div>
                          ) : (
                            <div className="notes-hud-preview-scroll">
                              <MarkdownNoteView
                                markdown={selectedNote.content_md}
                                onToggleCheckbox={(idx) => void handleToggleHudCheckbox(idx)}
                                disabled={noteBusy}
                              />
                            </div>
                          )}
                        </>
                      ) : (
                        <div className="notes-hud-empty-detail">
                          Select a note or click <strong>+ New Note</strong> to start taking structured, mesh-synced Markdown notes.
                        </div>
                      )}
                    </div>
                  </div>
                </section>

                <section className="card">
                  <div className="card-header">
                    <div className="card-title">
                      <FolderOpen size={16} color="var(--accent)" /> Smart Notes &amp; Local Vault Mirror
                    </div>
                  </div>
                  <div className="setting-row">
                    <div>
                      <div className="setting-label">Auto-show Floating Note Window</div>
                      <div className="setting-desc">
                        Automatically open and highlight the floating Note Studio window whenever J.A.R.V.I.S. takes or adapts a note.
                      </div>
                    </div>
                    <label className="switch">
                      <input
                        type="checkbox"
                        checked={settings?.notes_auto_show_window ?? true}
                        onChange={(e) => void patchSettings({ notes_auto_show_window: e.target.checked })}
                      />
                      <span className="slider" />
                    </label>
                  </div>
                  <div className="setting-row" style={{ flexDirection: "column", alignItems: "stretch", gap: 8 }}>
                    <div>
                      <div className="setting-label">Local .md / Obsidian Vault Mirror Folder (Device-Local, Optional)</div>
                      <div className="setting-desc">
                        When set to an existing folder, every note is automatically mirrored as a YAML-frontmatter <code>.md</code> file. Leave blank to keep zero files on disk.
                      </div>
                    </div>
                    <div style={{ display: "flex", gap: 8 }}>
                      <input
                        className="input"
                        style={{ flex: 1 }}
                        value={notesMirrorDirDraft}
                        onChange={(e) => setNotesMirrorDirDraft(e.target.value)}
                        placeholder="Optional folder path (e.g. C:\Obsidian\JarvisNotes) — empty disables mirroring"
                      />
                      <button
                        className="btn primary"
                        onClick={async () => {
                          await patchSettings({ notes_mirror_dir: notesMirrorDirDraft.trim() });
                          showToast(
                            notesMirrorDirDraft.trim()
                              ? "Mirror folder saved & synced."
                              : "Local .md folder mirroring disabled."
                          );
                        }}
                      >
                        Save
                      </button>
                      {notesMirrorDirDraft.trim() && (
                        <button
                          className="btn"
                          onClick={async () => {
                            setNotesMirrorDirDraft("");
                            await patchSettings({ notes_mirror_dir: "" });
                            showToast("Local .md folder mirroring disabled.");
                          }}
                        >
                          Clear
                        </button>
                      )}
                    </div>
                  </div>
                </section>
              </>
            );
          })()}

          {tab === "core" && settings && (
            <>
              <section className="card">
                <div className="card-header">
                  <div className="card-title">
                    <Sparkles size={16} color="var(--accent)" /> AI Brain &amp; Tiered Routing
                  </div>
                  <span className={`badge ${settings.has_gemini_key ? "badge-ok" : "badge-warn"}`}>
                    {settings.has_gemini_key ? "GEMINI KEY STORED (DPAPI)" : "API KEY REQUIRED"}
                  </span>
                </div>

                <div className="grid-2">
                  <div className="field-col">
                    <label className="field-label">Active AI Provider</label>
                    <select
                      className="select"
                      value={settings.provider || "GEMINI"}
                      onChange={(e) => void patchSettings({ provider: e.target.value })}
                    >
                      <option value="GEMINI">Google Gemini (Native Audio, Vision &amp; Tools)</option>
                      <option value="OPENAI_COMPATIBLE">OpenAI-Compatible (Groq LPU / Cerebras / Local)</option>
                    </select>
                  </div>

                  <div className="field-col">
                    <label className="field-label">Gemini Model (Tier 1 Everyday Brain)</label>
                    <select
                      className="select"
                      value={settings.gemini_model}
                      onChange={(e) => void patchSettings({ gemini_model: e.target.value })}
                    >
                      <option value="gemini-3.5-flash-lite">Gemini 3.5 Flash-Lite (Fastest ~350 tok/s)</option>
                      <option value="gemini-3.1-flash-lite">Gemini 3.1 Flash-Lite (Ultra-Light)</option>
                      <option value="gemini-4-hydrogen">Gemini 4 Hydrogen (Fastest Gen 4)</option>
                      <option value="gemini-4-neon">Gemini 4 Neon (Balanced Frontier)</option>
                      <option value="gemini-4-carbon">Gemini 4 Carbon (Deep Reasoning)</option>
                    </select>
                  </div>

                  <div className="field-col">
                    <label className="field-label">Thinking Speed (Gemini Thinking Level)</label>
                    <select
                      className="select"
                      value={settings.thinking_level || "MINIMAL"}
                      onChange={(e) => void patchSettings({ thinking_level: e.target.value })}
                    >
                      <option value="MINIMAL">MINIMAL — Turbo (Fastest TTFA)</option>
                      <option value="LOW">LOW — Balanced</option>
                      <option value="MEDIUM">MEDIUM — Deep Reasoning</option>
                    </select>
                  </div>

                  <div className="field-col">
                    <label className="field-label">Language Mode</label>
                    <select
                      className="select"
                      value={settings.language_mode}
                      onChange={(e) => void patchSettings({ language_mode: e.target.value })}
                    >
                      <option value="BILINGUAL_EN_DE">Bilingual (English + Deutsch)</option>
                      <option value="ENGLISH_ONLY">English Only</option>
                      <option value="GERMAN_ONLY">Deutsch Only</option>
                    </select>
                  </div>
                </div>

                <div className="setting-row">
                  <div>
                    <div className="setting-label">Gemini 4 Live Voice (~0.39s WebSocket · auto-fallback)</div>
                    <div className="setting-desc">
                      On-demand bidirectional Speech-to-Speech via BidiGenerateContent (0 idle quota) with Stark Intercom DSP,
                      native EN/DE audio, tool calling, and zero-repeat fallback to Tier 1B.
                    </div>
                  </div>
                  <button
                    className={`toggle ${settings.live_voice_mode_enabled ? "on" : ""}`}
                    onClick={() =>
                      void patchSettings({
                        live_voice_mode_enabled: !settings.live_voice_mode_enabled,
                      })
                    }
                  />
                </div>

                {settings.live_voice_mode_enabled && (
                  <div className="field-col">
                    <label className="field-label">Live Voice Model (Tier 1A Speech-to-Speech)</label>
                    <select
                      className="select"
                      value={settings.live_voice_model || "gemini-4-live"}
                      onChange={(e) => void patchSettings({ live_voice_model: e.target.value })}
                    >
                      <option value="gemini-4-live">Gemini 4 Live (Fastest ~0.39s S2S)</option>
                      <option value="gemini-3.8-live">Gemini 3.8 Live (Fallback S2S)</option>
                    </select>
                  </div>
                )}

                <div className="setting-row">
                  <div>
                    <div className="setting-label">Auto-Escalate Complex Tasks → Gemini 4 Neon</div>
                    <div className="setting-desc">
                      Automatically routes complex coding, debugging, and multi-step planning to{" "}
                      <strong>{settings.strong_model || "gemini-4-neon"}</strong> (MEDIUM thinking) via Tier 2 escalation.
                    </div>
                  </div>
                  <button
                    className={`toggle ${settings.auto_escalate_strong_model ? "on" : ""}`}
                    onClick={() =>
                      void patchSettings({
                        auto_escalate_strong_model: !settings.auto_escalate_strong_model,
                      })
                    }
                  />
                </div>

                <div className="slider-setting">
                  <div className="slider-header">
                    <div>
                      <div className="setting-label">Max autonomous actions per turn</div>
                      <div className="setting-desc">
                        Maximum tool actions J.A.R.V.I.S. can chain in one turn (2–50, default 14). Syncs across your mesh.
                      </div>
                    </div>
                    <span className="slider-value-pill">{maxStepsDraft} steps</span>
                  </div>
                  <input
                    type="range"
                    className="range-slider"
                    min={2}
                    max={50}
                    step={1}
                    value={maxStepsDraft}
                    aria-label="Max autonomous actions per turn"
                    onChange={(e) => handleMaxStepsChange(Number(e.target.value))}
                  />
                  <div className="slider-ticks">
                    <span>2</span>
                    <span>14 (default)</span>
                    <span>30</span>
                    <span>50 max</span>
                  </div>
                </div>

                <div className="field-col">
                  <label className="field-label">
                    Gemini API Key {settings.has_gemini_key ? "(leave blank to keep existing encrypted key)" : ""}
                  </label>
                  <div style={{ display: "flex", gap: 8 }}>
                    <input
                      className="input"
                      type="password"
                      placeholder="AIza..."
                      value={apiKeyDraft}
                      onChange={(e) => setApiKeyDraft(e.target.value)}
                    />
                    <button
                      className="btn btn-primary"
                      onClick={() => {
                        if (!apiKeyDraft.trim()) return;
                        void patchSettings({ gemini_api_key: apiKeyDraft.trim() });
                        setApiKeyDraft("");
                        showToast("Gemini API key encrypted via Windows DPAPI.");
                      }}
                    >
                      Save Key
                    </button>
                  </div>
                </div>

                {(() => {
                  const langMode = (settings.language_mode || "BILINGUAL_EN_DE").toUpperCase();
                  const voiceEn = (settings.voice_profile_en || settings.voice_profile || "CHARON").toUpperCase();
                  const voiceDe = (settings.voice_profile_de || settings.voice_profile || "CHARON").toUpperCase();
                  const distinctBilingual = langMode === "BILINGUAL_EN_DE" && voiceEn !== voiceDe;
                  const hotkeyField = (
                    <div className="field-col">
                      <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                        <label className="field-label" style={{ margin: 0 }}>
                          Global Summon Hotkey ({settings.hotkey_enabled ? "On" : "Off"})
                        </label>
                        <button
                          className={`toggle ${settings.hotkey_enabled ? "on" : ""}`}
                          title="Toggle global summon hotkey"
                          onClick={async () => {
                            const nextEnabled = !settings.hotkey_enabled;
                            const targetHotkey = hotkeyDraft.trim() || settings.hotkey || "Alt+Space";
                            const ok = await window.jarvisDesktop?.setHotkey(targetHotkey, nextEnabled);
                            if (nextEnabled && ok === false) {
                              showToast("Could not register hotkey (occupied or invalid).");
                              return;
                            }
                            await patchSettings({ hotkey_enabled: nextEnabled, hotkey: targetHotkey });
                            showToast(nextEnabled ? `Hotkey enabled (${targetHotkey})` : "Global hotkey turned off");
                          }}
                        />
                      </div>
                      <div style={{ display: "flex", gap: 8, opacity: settings.hotkey_enabled ? 1 : 0.5 }}>
                        <input
                          className="input"
                          disabled={!settings.hotkey_enabled}
                          value={hotkeyDraft}
                          onChange={(e) => setHotkeyDraft(e.target.value)}
                        />
                        <button
                          className="btn"
                          disabled={!settings.hotkey_enabled}
                          onClick={async () => {
                            const targetHotkey = hotkeyDraft.trim() || "Alt+Space";
                            const ok = await window.jarvisDesktop?.setHotkey(targetHotkey, true);
                            if (ok) {
                              await patchSettings({ hotkey_enabled: true, hotkey: targetHotkey });
                              showToast(`Hotkey set to ${targetHotkey}`);
                            } else {
                              showToast("Invalid or occupied hotkey.");
                            }
                          }}
                        >
                          Apply
                        </button>
                      </div>
                    </div>
                  );

                  if (langMode === "BILINGUAL_EN_DE") {
                    return (
                      <>
                        <div className="grid-2">
                          <div className="field-col">
                            <label className="field-label">English Voice</label>
                            <select
                              className="select"
                              value={voiceEn}
                              onChange={(e) =>
                                void patchSettings({
                                  voice_profile_en: e.target.value,
                                  voice_profile: e.target.value,
                                })
                              }
                            >
                              {VOICE_PROFILE_OPTIONS.map((opt) => (
                                <option key={opt.value} value={opt.value}>
                                  {opt.label}
                                </option>
                              ))}
                            </select>
                          </div>

                          <div className="field-col">
                            <label className="field-label">German Voice (Deutsch)</label>
                            <select
                              className="select"
                              value={voiceDe}
                              onChange={(e) => void patchSettings({ voice_profile_de: e.target.value })}
                            >
                              {VOICE_PROFILE_OPTIONS.map((opt) => (
                                <option key={opt.value} value={opt.value}>
                                  {opt.label}
                                </option>
                              ))}
                            </select>
                          </div>
                        </div>

                        {distinctBilingual && (
                          <div style={{ fontSize: 11.5, color: "var(--text-secondary)", lineHeight: 1.45 }}>
                            Distinct EN/DE voices automatically use Neural Streaming TTS per turn so each language speaks
                            in its chosen voice (matching voices use Gemini 4 Live).
                          </div>
                        )}

                        {hotkeyField}
                      </>
                    );
                  }

                  const isGermanOnly = langMode === "GERMAN_ONLY";
                  return (
                    <div className="grid-2">
                      <div className="field-col">
                        <label className="field-label">
                          {isGermanOnly ? "German Voice (Deutsch)" : "English Voice"}
                        </label>
                        <select
                          className="select"
                          value={isGermanOnly ? voiceDe : voiceEn}
                          onChange={(e) =>
                            void patchSettings(
                              isGermanOnly
                                ? { voice_profile_de: e.target.value, voice_profile: e.target.value }
                                : { voice_profile_en: e.target.value, voice_profile: e.target.value }
                            )
                          }
                        >
                          {VOICE_PROFILE_OPTIONS.map((opt) => (
                            <option key={opt.value} value={opt.value}>
                              {opt.label}
                            </option>
                          ))}
                        </select>
                      </div>

                      {hotkeyField}
                    </div>
                  );
                })()}
              </section>

              <section className="card">
                <div className="card-header">
                  <div className="card-title">
                    <Zap size={16} color="var(--accent)" /> OpenAI-Compatible Fast Inference Presets
                  </div>
                  <span className={`badge ${settings.provider === "OPENAI_COMPATIBLE" ? "badge-ok" : "badge-off"}`}>
                    {settings.provider === "OPENAI_COMPATIBLE" ? "ACTIVE" : "OPTIONAL"}
                  </span>
                </div>

                <div style={{ fontSize: 12.5, color: "var(--text-secondary)" }}>
                  1-tap presets for ultra-fast inference via Groq LPU or Cerebras (synced across your mesh):
                </div>

                <div className="preset-row">
                  <button
                    className="preset-chip"
                    onClick={() => {
                      const base = "https://api.groq.com/openai/v1";
                      const model = "llama-3.3-70b-versatile";
                      setOaiBaseUrlDraft(base);
                      setOaiModelDraft(model);
                      void patchSettings({
                        provider: "OPENAI_COMPATIBLE",
                        open_ai_base_url: base,
                        open_ai_model: model,
                      });
                      showToast("Groq LPU preset applied (llama-3.3-70b-versatile).");
                    }}
                  >
                    <Zap size={13} color="var(--accent)" /> Groq LPU (llama-3.3-70b-versatile)
                  </button>
                  <button
                    className="preset-chip"
                    onClick={() => {
                      const base = "https://api.cerebras.ai/v1";
                      const model = "llama-3.3-70b";
                      setOaiBaseUrlDraft(base);
                      setOaiModelDraft(model);
                      void patchSettings({
                        provider: "OPENAI_COMPATIBLE",
                        open_ai_base_url: base,
                        open_ai_model: model,
                      });
                      showToast("Cerebras preset applied (llama-3.3-70b).");
                    }}
                  >
                    <Zap size={13} color="var(--accent)" /> Cerebras (llama-3.3-70b)
                  </button>
                </div>

                <div className="grid-2">
                  <div className="field-col">
                    <label className="field-label">Base URL</label>
                    <input
                      className="input"
                      placeholder="https://api.groq.com/openai/v1"
                      value={oaiBaseUrlDraft}
                      onChange={(e) => setOaiBaseUrlDraft(e.target.value)}
                    />
                  </div>
                  <div className="field-col">
                    <label className="field-label">Model ID</label>
                    <input
                      className="input"
                      placeholder="llama-3.3-70b-versatile"
                      value={oaiModelDraft}
                      onChange={(e) => setOaiModelDraft(e.target.value)}
                    />
                  </div>
                </div>

                <div className="field-col">
                  <label className="field-label">
                    OpenAI-Compatible API Key {settings.has_open_ai_key ? "(leave blank to keep stored key)" : ""}
                  </label>
                  <div style={{ display: "flex", gap: 8 }}>
                    <input
                      className="input"
                      type="password"
                      placeholder="gsk_... / csk-... / sk-..."
                      value={oaiKeyDraft}
                      onChange={(e) => setOaiKeyDraft(e.target.value)}
                    />
                    <button
                      className="btn btn-primary"
                      onClick={async () => {
                        const patch: Partial<JarvisSettings> = {
                          open_ai_base_url: oaiBaseUrlDraft.trim() || "https://api.openai.com/v1",
                          open_ai_model: oaiModelDraft.trim() || "gpt-4o-mini",
                        };
                        if (oaiKeyDraft.trim()) patch.open_ai_api_key = oaiKeyDraft.trim();
                        await patchSettings(patch);
                        setOaiKeyDraft("");
                        showToast("OpenAI-compatible settings saved.");
                      }}
                    >
                      Save Endpoint
                    </button>
                  </div>
                </div>
              </section>

              <section className="card">
                <div className="card-title">
                  <Volume2 size={16} color="var(--accent)" /> Overlay, Audio & Autostart
                </div>

                <div className="setting-row">
                  <div>
                    <div className="setting-label">Show live text on overlay</div>
                    <div className="setting-desc">Off by default — display floating spoken text above the 3D orb.</div>
                  </div>
                  <button
                    className={`toggle ${settings.show_overlay_captions ? "on" : ""}`}
                    onClick={() => void patchSettings({ show_overlay_captions: !settings.show_overlay_captions })}
                  />
                </div>

                <div className="setting-row">
                  <div>
                    <div className="setting-label">Neural J.A.R.V.I.S. Voice (Gemini 3.8 TTS)</div>
                    <div className="setting-desc">Streams British RP & cultured German voice with Stark Intercom DSP.</div>
                  </div>
                  <button
                    className={`toggle ${settings.neural_jarvis_voice ? "on" : ""}`}
                    onClick={() => void patchSettings({ neural_jarvis_voice: !settings.neural_jarvis_voice })}
                  />
                </div>

                <div className="setting-row">
                  <div>
                    <div className="setting-label">Stark Helmet Intercom DSP</div>
                    <div className="setting-desc">High-pass clarity, 2.7 kHz presence EQ, and subtle helmet sheen.</div>
                  </div>
                  <button
                    className={`toggle ${settings.intercom_dsp_enabled ? "on" : ""}`}
                    onClick={() => void patchSettings({ intercom_dsp_enabled: !settings.intercom_dsp_enabled })}
                  />
                </div>

                <div className="setting-row">
                  <div>
                    <div className="setting-label">Acoustic Stark Sound Cues</div>
                    <div className="setting-desc">Subtle synthesized chimes on wake, execution, confirmation, and completion.</div>
                  </div>
                  <button
                    className={`toggle ${settings.sound_effects_enabled ? "on" : ""}`}
                    onClick={() => void patchSettings({ sound_effects_enabled: !settings.sound_effects_enabled })}
                  />
                </div>

                <div className="setting-row">
                  <div>
                    <div className="setting-label">Continuous Follow-Up Listening</div>
                    <div className="setting-desc">Briefly keep the microphone open after replying for natural follow-ups.</div>
                  </div>
                  <button
                    className={`toggle ${settings.continuous_conversation ? "on" : ""}`}
                    onClick={() => void patchSettings({ continuous_conversation: !settings.continuous_conversation })}
                  />
                </div>

                <div className="setting-row">
                  <div>
                    <div className="setting-label">Live Clipboard Auto-Sync (Off by default · Privacy Shielded)</div>
                    <div className="setting-desc">Off by default — opt-in automatic clipboard syncing across linked mesh devices. Automatically skips password managers &amp; banking windows.</div>
                  </div>
                  <button
                    className={`toggle ${settings.live_clipboard_auto_sync ? "on" : ""}`}
                    onClick={() =>
                      void patchSettings({ live_clipboard_auto_sync: !settings.live_clipboard_auto_sync })
                    }
                  />
                </div>

                <div className="setting-row">
                  <div>
                    <div className="setting-label">Launch Minimized in Tray at Windows Login</div>
                    <div className="setting-desc">Starts silently in the background ready for your wake word & phone link.</div>
                  </div>
                  <button
                    className={`toggle ${autostartOn ? "on" : ""}`}
                    onClick={async () => {
                      const next = !autostartOn;
                      if (window.jarvisDesktop?.setAutostart) {
                        const res = await window.jarvisDesktop.setAutostart(next);
                        setAutostartOn(Boolean(res));
                      }
                      await patchSettings({ autostart_enabled: next });
                    }}
                  />
                </div>
              </section>
            </>
          )}

          {tab === "security" && settings && (
            <>
              <section className="card">
                <div className="card-header">
                  <div className="card-title">
                    <Mic size={16} color="var(--accent)" /> Always-On Local Wake Word (CPU ONNX)
                  </div>
                  <span className={`badge ${wakeRunning ? "badge-ok" : "badge-off"}`}>
                    {wakeRunning ? "ACTIVE" : "PAUSED"}
                  </span>
                </div>

                <div className="setting-row">
                  <div>
                    <div className="setting-label">Enable Hands-Free Wake Word</div>
                    <div className="setting-desc">100% offline openWakeWord on CPU — 0 MB GPU VRAM.</div>
                  </div>
                  <button
                    className={`toggle ${settings.wake_word_enabled ? "on" : ""}`}
                    onClick={() => void patchSettings({ wake_word_enabled: !settings.wake_word_enabled })}
                  />
                </div>

                <div className="field-col">
                  <label className="field-label">Wake Phrase Model</label>
                  <select
                    className="select"
                    value={settings.wake_word_model}
                    onChange={(e) => void patchSettings({ wake_word_model: e.target.value })}
                  >
                    <option value="HEY_JARVIS">Hey Jarvis</option>
                    <option value="JARVIS">Jarvis</option>
                    <option value="HEY_FRIDAY">Hey Friday</option>
                    <option value="COMPUTER">Computer</option>
                  </select>
                </div>
              </section>

              <section className="card">
                <div className="card-header">
                  <div className="card-title">
                    <Shield size={16} color="var(--accent)" /> Voiceprint Lock (NVIDIA SpeakerNet ONNX)
                  </div>
                  <span className={`badge ${settings.enrolled_voiceprint_count > 0 ? "badge-ok" : "badge-off"}`}>
                    {settings.enrolled_voiceprint_count} SAMPLES ENROLLED
                  </span>
                </div>

                <div className="setting-row">
                  <div>
                    <div className="setting-label">Only Obey My Enrolled Voice</div>
                    <div className="setting-desc">
                      Verifies your biometric speaker embedding locally (~20 ms). Fully compatible with voiceprints synced from your phone.
                    </div>
                  </div>
                  <button
                    className={`toggle ${settings.voiceprint_lock_enabled ? "on" : ""}`}
                    disabled={settings.enrolled_voiceprint_count === 0}
                    onClick={() => void patchSettings({ voiceprint_lock_enabled: !settings.voiceprint_lock_enabled })}
                  />
                </div>

                <div className="field-col">
                  <label className="field-label">Verification Sensitivity</label>
                  <select
                    className="select"
                    value={settings.voiceprint_sensitivity}
                    onChange={(e) => void patchSettings({ voiceprint_sensitivity: e.target.value })}
                  >
                    <option value="RELAXED">Relaxed (0.42)</option>
                    <option value="BALANCED">Balanced (0.50 — Recommended)</option>
                    <option value="STRICT">Strict (0.58)</option>
                  </select>
                </div>

                <div style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
                  <button className="btn btn-primary" disabled={vpBusy} onClick={() => void handleEnrollVoiceprint()}>
                    <Mic size={14} /> Enroll Voice Sample (2.4s)
                  </button>
                  <button
                    className="btn"
                    disabled={vpBusy || settings.enrolled_voiceprint_count === 0}
                    onClick={() => void handleTestVoiceprint()}
                  >
                    Test My Voice
                  </button>
                  <button
                    className="btn btn-danger"
                    disabled={vpBusy || settings.enrolled_voiceprint_count === 0}
                    onClick={() => void handleClearVoiceprint()}
                  >
                    Reset Samples
                  </button>
                </div>

                {vpResult && <div className="reply-bubble">{vpResult}</div>}
              </section>
            </>
          )}

          {tab === "ecosystem" && settings && (() => {
            const gConnected = Boolean(
              integrationsStatus?.google?.connected ?? settings.is_google_workspace_connected
            );
            const gWaiting = Boolean(integrationsStatus?.google?.in_progress);
            const gEmail = integrationsStatus?.google?.email || settings.google_account_email || "";
            const gMsg = integrationsStatus?.google?.last_message || "";

            const spConnected = Boolean(
              integrationsStatus?.spotify?.connected ?? settings.is_spotify_connected
            );
            const spWaiting = Boolean(integrationsStatus?.spotify?.in_progress);
            const spName = integrationsStatus?.spotify?.account_name || settings.spotify_account_name || "";
            const spTier = (
              integrationsStatus?.spotify?.product_tier ||
              settings.spotify_product_tier ||
              ""
            ).toLowerCase();
            const spRedirectUri =
              integrationsStatus?.spotify?.redirect_uri ||
              "http://127.0.0.1:48765/oauth/spotify/callback";
            const spMsg = integrationsStatus?.spotify?.last_message || "";

            return (
              <>
                {/* 1-Tap Live Integration Diagnostics Card */}
                <section className="card">
                  <div className="card-header" style={{ flexWrap: "wrap", gap: 8 }}>
                    <div className="card-title">
                      <Activity size={16} color="var(--accent)" /> Live Integrations Diagnostics
                    </div>
                    <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
                      {integrationTestReport && (
                        <span className={`badge ${integrationTestReport.ok ? "badge-ok" : "badge-warn"}`}>
                          {integrationTestReport.ok ? "ALL HEALTHY" : "CHECK REPORT"}
                        </span>
                      )}
                      <button
                        type="button"
                        className="btn btn-primary"
                        disabled={testingIntegrations}
                        onClick={() => void handleTestAllIntegrations()}
                      >
                        <RefreshCw size={13} />{" "}
                        {testingIntegrations ? "Testing Connections..." : "Test All Connections"}
                      </button>
                    </div>
                  </div>
                  <div style={{ fontSize: 12.5, color: "var(--text-secondary)", lineHeight: 1.5 }}>
                    Run non-destructive live API probes across your connected Google Workspace services (OAuth, Gmail,
                    Calendar, Drive, Docs, Sheets, Slides, Tasks, Contacts) and Spotify (OAuth, Profile, Playback,
                    Connect Devices, Playlists, Search).
                  </div>
                  {integrationTestReport && (
                    <div className="integration-guide" style={{ marginTop: 6 }}>
                      <div className="integration-guide-title">{integrationTestReport.summary}</div>
                      <div style={{ display: "flex", flexDirection: "column", gap: 5, marginTop: 4 }}>
                        {integrationTestReport.checks.map((chk) => {
                          const badgeCls =
                            chk.status === "skipped"
                              ? "badge-off"
                              : chk.ok
                                ? "badge-ok"
                                : "badge-danger";
                          const badgeTxt =
                            chk.status === "skipped" ? "SKIP" : chk.ok ? "OK" : "FAIL";
                          return (
                            <div
                              key={chk.key}
                              style={{
                                display: "flex",
                                alignItems: "center",
                                justifyContent: "space-between",
                                gap: 10,
                                fontSize: 12,
                                padding: "4px 6px",
                                borderRadius: 6,
                                background: "rgba(255, 255, 255, 0.025)",
                              }}
                            >
                              <div style={{ display: "flex", alignItems: "center", gap: 8, minWidth: 0 }}>
                                <span className={`badge ${badgeCls}`} style={{ fontSize: 10, padding: "2px 6px" }}>
                                  {badgeTxt}
                                </span>
                                <strong style={{ color: "var(--text-primary)", whiteSpace: "nowrap" }}>
                                  {chk.name}
                                </strong>
                              </div>
                              <span
                                style={{
                                  color: chk.ok || chk.status === "skipped" ? "var(--text-secondary)" : "#fca5a5",
                                  textAlign: "right",
                                  overflow: "hidden",
                                  textOverflow: "ellipsis",
                                }}
                              >
                                {chk.detail}
                              </span>
                            </div>
                          );
                        })}
                      </div>
                    </div>
                  )}
                </section>

                {/* Google Workspace (Free) Card */}
                <section className="card">
                  <div className="card-header" style={{ flexWrap: "wrap", gap: 8 }}>
                    <div className="card-title">
                      <Mail size={16} color="var(--accent)" /> Google Workspace (Free)
                    </div>
                    <div style={{ display: "flex", alignItems: "center", gap: 6, flexWrap: "wrap" }}>
                      <span
                        className={`badge ${
                          gConnected ? "badge-ok" : gWaiting ? "badge-warn" : "badge-off"
                        }`}
                      >
                        {gConnected
                          ? gEmail || "CONNECTED"
                          : gWaiting
                            ? "WAITING FOR BROWSER..."
                            : "NOT CONNECTED"}
                      </span>
                      <button
                        type="button"
                        className="btn"
                        style={{ padding: "4px 9px", fontSize: 11.5 }}
                        onClick={() => setShowGoogleGuide((v) => !v)}
                      >
                        <HelpCircle size={12} /> {showGoogleGuide ? "Hide Setup Guide" : "Free Setup Guide"}
                      </button>
                    </div>
                  </div>

                  <div style={{ fontSize: 12.5, color: "var(--text-secondary)", lineHeight: 1.5 }}>
                    100% free personal Google integration: Gmail, Calendar, Drive, Docs, Sheets, Slides, Tasks,
                    Contacts, automatic bidirectional <strong>Google Drive Notes Sync</strong> (folder{" "}
                    <code>J.A.R.V.I.S. Notes</code>), and 1-tap Google Keep export. Syncs encrypted across your mesh.
                  </div>

                  {showGoogleGuide && (
                    <div className="integration-guide">
                      <div className="integration-guide-title">Free Google Workspace Setup (2 minutes · $0 forever)</div>
                      <ol className="integration-guide-steps">
                        <li>
                          Open{" "}
                          <button
                            type="button"
                            className="integration-link-btn"
                            onClick={() => openExternalUrl("https://console.cloud.google.com/apis/library")}
                          >
                            Google Cloud Console
                          </button>{" "}
                          (free tier) and enable: <strong>Gmail, Calendar, Drive, Docs, Sheets, Slides, Tasks, People</strong> APIs.
                        </li>
                        <li>
                          Under <strong>OAuth consent screen</strong> (Google Auth Platform → Audience), publish your app
                          to <strong>In production</strong> (personal use, no verification needed) so refresh tokens{" "}
                          <strong>never expire after 7 days</strong>.
                        </li>
                        <li>
                          Create an OAuth Client ID of type <strong>Desktop app</strong> (zero redirect URI registration
                          needed — J.A.R.V.I.S. binds <code>127.0.0.1</code> dynamically).
                        </li>
                        <li>
                          Paste the Client ID (and Client Secret if shown) below and click{" "}
                          <strong>Connect Google</strong>. Tokens encrypt via Windows DPAPI and sync automatically across
                          your Android, iOS &amp; Windows mesh!
                        </li>
                      </ol>
                    </div>
                  )}

                  <div className="grid-2">
                    <div className="field-col">
                      <label className="field-label">Google OAuth Desktop Client ID</label>
                      <input
                        className="input"
                        placeholder="123456789-xxxx.apps.googleusercontent.com"
                        value={googleClientIdDraft}
                        onChange={(e) => setGoogleClientIdDraft(e.target.value)}
                      />
                    </div>
                    <div className="field-col">
                      <label className="field-label">
                        Google Client Secret{" "}
                        {settings.has_google_client_secret ? "(stored via DPAPI — leave blank to keep)" : "(if issued by Google)"}
                      </label>
                      <input
                        className="input"
                        type="password"
                        placeholder={settings.has_google_client_secret ? "Leave blank to keep stored secret" : "GOCSPX-..."}
                        value={googleClientSecretDraft}
                        onChange={(e) => setGoogleClientSecretDraft(e.target.value)}
                      />
                    </div>
                  </div>

                  <div style={{ display: "flex", gap: 8, flexWrap: "wrap", alignItems: "center" }}>
                    <button
                      type="button"
                      className="btn btn-primary"
                      disabled={googleBusy}
                      onClick={() => void handleConnectGoogle()}
                    >
                      <ExternalLink size={13} />{" "}
                      {googleBusy
                        ? "Launching..."
                        : gConnected
                          ? "Reconnect Google"
                          : "Connect Google"}
                    </button>
                    <button
                      type="button"
                      className="btn"
                      disabled={googleBusy}
                      onClick={async () => {
                        const patch: Partial<JarvisSettings> = {
                          google_client_id: googleClientIdDraft.trim(),
                        };
                        if (googleClientSecretDraft.trim()) {
                          patch.google_client_secret = googleClientSecretDraft.trim();
                        }
                        await patchSettings(patch);
                        setGoogleClientSecretDraft("");
                        showToast("Google OAuth credentials saved & synced.");
                      }}
                    >
                      Save Credentials
                    </button>
                    {gConnected && (
                      <>
                        <button
                          type="button"
                          className="btn"
                          disabled={googleSyncing}
                          onClick={() => void handleSyncGoogleDriveNotes()}
                        >
                          <Cloud size={13} /> {googleSyncing ? "Syncing Notes..." : "Sync Notes Now"}
                        </button>
                        <button
                          type="button"
                          className="btn btn-danger"
                          disabled={googleBusy}
                          onClick={() => void handleDisconnectGoogle()}
                        >
                          <Unlink size={13} /> Disconnect
                        </button>
                      </>
                    )}
                  </div>

                  {gMsg && (
                    <div style={{ fontSize: 12, color: gConnected ? "var(--success)" : "var(--text-secondary)" }}>
                      {gMsg}
                    </div>
                  )}

                  <div className="setting-row">
                    <div>
                      <div className="setting-label">Google Drive Notes Sync (Bidirectional · Free)</div>
                      <div className="setting-desc">
                        Automatically syncs J.A.R.V.I.S. Smart Notes with your Google Drive folder{" "}
                        <code>J.A.R.V.I.S. Notes</code> (supports Markdown <code>.md</code>/<code>.txt</code> and native Google Docs via CRDT LWW merge).
                      </div>
                    </div>
                    <button
                      type="button"
                      className={`toggle ${(settings.google_notes_drive_sync_enabled ?? true) ? "on" : ""}`}
                      onClick={() =>
                        void patchSettings({
                          google_notes_drive_sync_enabled: !(settings.google_notes_drive_sync_enabled ?? true),
                        })
                      }
                    />
                  </div>

                  <div className="setting-row">
                    <div>
                      <div className="setting-label">Enterprise Google Keep API (Off by default)</div>
                      <div className="setting-desc">
                        Google restricts the official Keep REST API to paid Workspace Enterprise domains. Leave OFF for
                        personal Gmail accounts (use automatic Drive Notes Sync + 1-tap Keep export instead).
                      </div>
                    </div>
                    <button
                      type="button"
                      className={`toggle ${settings.google_workspace_enterprise_keep ? "on" : ""}`}
                      onClick={() =>
                        void patchSettings({
                          google_workspace_enterprise_keep: !settings.google_workspace_enterprise_keep,
                        })
                      }
                    />
                  </div>
                </section>

                {/* Spotify Card */}
                <section className="card">
                  <div className="card-header" style={{ flexWrap: "wrap", gap: 8 }}>
                    <div className="card-title">
                      <Music size={16} color="var(--accent)" /> Spotify (PKCE · Zero Secret)
                    </div>
                    <div style={{ display: "flex", alignItems: "center", gap: 6, flexWrap: "wrap" }}>
                      {spConnected && (
                        <span
                          className={`badge ${
                            spTier
                              ? spTier === "premium"
                                ? "badge-ok"
                                : "badge-warn"
                              : "badge-ok"
                          }`}
                        >
                          {spTier ? spTier.toUpperCase() : "Connected"}
                        </span>
                      )}
                      {(!spConnected || spName) && (
                        <span
                          className={`badge ${
                            spConnected ? "badge-ok" : spWaiting ? "badge-warn" : "badge-off"
                          }`}
                        >
                          {spConnected
                            ? spName
                            : spWaiting
                              ? "WAITING FOR BROWSER..."
                              : "NOT CONNECTED"}
                        </span>
                      )}
                      <button
                        type="button"
                        className="btn"
                        style={{ padding: "4px 9px", fontSize: 11.5 }}
                        onClick={() => setShowSpotifyGuide((v) => !v)}
                      >
                        <HelpCircle size={12} /> {showSpotifyGuide ? "Hide Setup Guide" : "Free Setup Guide"}
                      </button>
                    </div>
                  </div>

                  <div style={{ fontSize: 12.5, color: "var(--text-secondary)", lineHeight: 1.5 }}>
                    Search tracks, manage playlists &amp; Liked Songs, and control Spotify Connect playback across
                    devices (automatically falls back to opening <code>open.spotify.com</code> on Free tier). Syncs
                    encrypted across your mesh.
                  </div>

                  {showSpotifyGuide && (
                    <div className="integration-guide">
                      <div className="integration-guide-title">Free Spotify Setup (1 minute · No Client Secret needed)</div>
                      <ol className="integration-guide-steps">
                        <li>
                          Open the{" "}
                          <button
                            type="button"
                            className="integration-link-btn"
                            onClick={() => openExternalUrl("https://developer.spotify.com/dashboard")}
                          >
                            Spotify Developer Dashboard
                          </button>{" "}
                          and click <strong>Create app</strong> (select <strong>Web API</strong>).
                        </li>
                        <li>
                          Add this exact Redirect URI (Spotify requires <code>127.0.0.1</code> — never{" "}
                          <code>localhost</code>): <code>{spRedirectUri}</code>
                        </li>
                        <li>
                          Copy your <strong>Client ID</strong> (PKCE requires zero Client Secret), paste it below, and
                          click <strong>Connect Spotify</strong>. Your token syncs automatically across your mesh!
                        </li>
                      </ol>
                    </div>
                  )}

                  <div className="field-col">
                    <label className="field-label">Spotify Redirect URI (copy into Spotify Dashboard)</label>
                    <div className="integration-copy-row">
                      <code className="integration-copy-code">{spRedirectUri}</code>
                      <button
                        type="button"
                        className="btn"
                        style={{ padding: "5px 10px", fontSize: 11.5 }}
                        onClick={() => {
                          void navigator.clipboard.writeText(spRedirectUri);
                          showToast("Copied Spotify Redirect URI!");
                        }}
                      >
                        <Copy size={12} /> Copy URI
                      </button>
                    </div>
                  </div>

                  <div className="field-col">
                    <label className="field-label">Spotify App Client ID</label>
                    <input
                      className="input"
                      placeholder="32-character Spotify Client ID"
                      value={spotifyClientIdDraft}
                      onChange={(e) => setSpotifyClientIdDraft(e.target.value)}
                    />
                  </div>

                  <div style={{ display: "flex", gap: 8, flexWrap: "wrap", alignItems: "center" }}>
                    <button
                      type="button"
                      className="btn btn-primary"
                      disabled={spotifyBusy}
                      onClick={() => void handleConnectSpotify()}
                    >
                      <ExternalLink size={13} />{" "}
                      {spotifyBusy
                        ? "Launching..."
                        : spConnected
                          ? "Reconnect Spotify"
                          : "Connect Spotify"}
                    </button>
                    <button
                      type="button"
                      className="btn"
                      disabled={spotifyBusy}
                      onClick={async () => {
                        await patchSettings({ spotify_client_id: spotifyClientIdDraft.trim() });
                        showToast("Spotify Client ID saved & synced.");
                      }}
                    >
                      Save Client ID
                    </button>
                    {spConnected && (
                      <button
                        type="button"
                        className="btn btn-danger"
                        disabled={spotifyBusy}
                        onClick={() => void handleDisconnectSpotify()}
                      >
                        <Unlink size={13} /> Disconnect
                      </button>
                    )}
                  </div>

                  {spMsg && (
                    <div style={{ fontSize: 12, color: spConnected ? "var(--success)" : "var(--text-secondary)" }}>
                      {spMsg}
                    </div>
                  )}
                </section>

                <section className="card">
                  <div className="card-header">
                    <div className="card-title">Amazon Alexa (Voice Monkey / Webhook)</div>
                    <span className={`badge ${settings.has_alexa ? "badge-ok" : "badge-off"}`}>
                      {settings.has_alexa ? "CONFIGURED" : "NOT SET"}
                    </span>
                  </div>
                  <div className="grid-2">
                    <div className="field-col">
                      <label className="field-label">Voice Monkey API Token</label>
                      <input
                        className="input"
                        type="password"
                        placeholder="Leave blank to keep stored token"
                        value={alexaTokenDraft}
                        onChange={(e) => setAlexaTokenDraft(e.target.value)}
                      />
                    </div>
                    <div className="field-col">
                      <label className="field-label">Default Echo / Monkey Device ID</label>
                      <input
                        className="input"
                        placeholder="e.g. living-room-echo"
                        value={alexaDeviceDraft}
                        onChange={(e) => setAlexaDeviceDraft(e.target.value)}
                      />
                    </div>
                  </div>
                  <div className="field-col">
                    <label className="field-label">Custom Alexa Routine Webhook URL (optional)</label>
                    <input
                      className="input"
                      placeholder="https://..."
                      value={alexaWebhookDraft}
                      onChange={(e) => setAlexaWebhookDraft(e.target.value)}
                    />
                  </div>
                  <div>
                    <button
                      className="btn btn-primary"
                      onClick={async () => {
                        const patch: Partial<JarvisSettings> = {
                          alexa_default_device: alexaDeviceDraft.trim(),
                          alexa_webhook_url: alexaWebhookDraft.trim(),
                        };
                        if (alexaTokenDraft.trim()) patch.alexa_voice_monkey_token = alexaTokenDraft.trim();
                        await patchSettings(patch);
                        setAlexaTokenDraft("");
                        showToast("Alexa settings saved.");
                      }}
                    >
                      Save Alexa Config
                    </button>
                  </div>
                </section>

                <section className="card">
                  <div className="card-header">
                    <div className="card-title">Home Assistant</div>
                    <span className={`badge ${settings.has_home_assistant ? "badge-ok" : "badge-off"}`}>
                      {settings.has_home_assistant ? "CONFIGURED" : "NOT SET"}
                    </span>
                  </div>
                  <div className="grid-2">
                    <div className="field-col">
                      <label className="field-label">Home Assistant Base URL</label>
                      <input
                        className="input"
                        placeholder="http://homeassistant.local:8123"
                        value={haUrlDraft}
                        onChange={(e) => setHaUrlDraft(e.target.value)}
                      />
                    </div>
                    <div className="field-col">
                      <label className="field-label">Long-Lived Access Token</label>
                      <input
                        className="input"
                        type="password"
                        placeholder="Leave blank to keep stored token"
                        value={haTokenDraft}
                        onChange={(e) => setHaTokenDraft(e.target.value)}
                      />
                    </div>
                  </div>
                  <div>
                    <button
                      className="btn btn-primary"
                      onClick={async () => {
                        const patch: Partial<JarvisSettings> = { home_assistant_url: haUrlDraft.trim() };
                        if (haTokenDraft.trim()) patch.home_assistant_token = haTokenDraft.trim();
                        await patchSettings(patch);
                        setHaTokenDraft("");
                        showToast("Home Assistant settings saved.");
                      }}
                    >
                      Save Home Assistant
                    </button>
                  </div>
                </section>
              </>
            );
          })()}

          {tab === "routines" && (
            <>
              <div className="grid-2">
                <section className="card">
                  <div className="card-title">Synced Memories ({memories.length})</div>
                  {memories.length === 0 ? (
                    <div style={{ fontSize: 13, color: "var(--text-secondary)" }}>
                      Ask Jarvis to remember facts — they automatically sync with your phone.
                    </div>
                  ) : (
                    memories.map((m) => (
                      <div key={m.mem_key} className="list-item">
                        <div>
                          <div style={{ fontSize: 13, fontWeight: 600 }}>{m.mem_key}</div>
                          <div style={{ fontSize: 12, color: "var(--text-secondary)" }}>{m.content}</div>
                        </div>
                        <button
                          className="win-btn"
                          onClick={async () => {
                            await api(`/ui/memories/${encodeURIComponent(m.mem_key)}`, { method: "DELETE" });
                            void refreshBootstrap();
                          }}
                        >
                          <Trash2 size={14} />
                        </button>
                      </div>
                    ))
                  )}
                </section>

                <section className="card">
                  <div className="card-title">Spoken Reminders ({reminders.length})</div>
                  {reminders.length === 0 ? (
                    <div style={{ fontSize: 13, color: "var(--text-secondary)" }}>
                      No scheduled reminders yet.
                    </div>
                  ) : (
                    reminders.map((r) => (
                      <div key={r.id} className="list-item">
                        <div>
                          <div style={{ fontSize: 13, fontWeight: 600 }}>
                            {r.title} {!r.active ? "(done)" : ""}
                          </div>
                          <div style={{ fontSize: 12, color: "var(--text-secondary)" }}>
                            {new Date(r.trigger_at_ms).toLocaleString()} — {r.message}
                          </div>
                        </div>
                        <button
                          className="win-btn"
                          onClick={async () => {
                            await api(`/ui/reminders/${r.id}`, { method: "DELETE" });
                            void refreshBootstrap();
                          }}
                        >
                          <Trash2 size={14} />
                        </button>
                      </div>
                    ))
                  )}
                </section>
              </div>

              <section className="card">
                <div className="card-title">Stark Voice Protocols ({protocols.length})</div>
                <form className="grid-2" onSubmit={(e) => void handleCreateProtocol(e)}>
                  <input
                    className="input"
                    placeholder="Protocol Name (e.g. Coding Mode)"
                    value={protoName}
                    onChange={(e) => setProtoName(e.target.value)}
                  />
                  <input
                    className="input"
                    placeholder="Trigger Phrase (e.g. coding mode)"
                    value={protoTrigger}
                    onChange={(e) => setProtoTrigger(e.target.value)}
                  />
                  <input
                    className="input"
                    style={{ gridColumn: "1 / -1" }}
                    placeholder="Actions to execute (e.g. Open VS Code, snap left, set volume to 35%)"
                    value={protoPrompt}
                    onChange={(e) => setProtoPrompt(e.target.value)}
                  />
                  <div>
                    <button type="submit" className="btn btn-primary">
                      Add Protocol
                    </button>
                  </div>
                </form>

                {protocols.map((p) => (
                  <div key={p.trigger_phrase} className="list-item">
                    <div>
                      <div style={{ fontSize: 13, fontWeight: 600 }}>
                        {p.name}{" "}
                        <span style={{ color: "var(--accent)", fontWeight: 400 }}>
                          ("{p.trigger_phrase}")
                        </span>
                      </div>
                      <div style={{ fontSize: 12, color: "var(--text-secondary)" }}>{p.command_prompt}</div>
                    </div>
                    {!p.is_built_in && (
                      <button
                        className="win-btn"
                        onClick={async () => {
                          await api(`/ui/protocols/${encodeURIComponent(p.trigger_phrase)}`, {
                            method: "DELETE",
                          });
                          void refreshBootstrap();
                        }}
                      >
                        <Trash2 size={14} />
                      </button>
                    )}
                  </div>
                ))}
              </section>

              <section className="card">
                <div className="card-header">
                  <div className="card-title">
                    <Activity size={16} color="var(--accent)" /> Action Audit Log
                  </div>
                  <button
                    className="btn"
                    onClick={async () => {
                      await api("/ui/audit", { method: "DELETE" });
                      void refreshBootstrap();
                    }}
                  >
                    Clear Log
                  </button>
                </div>
                {auditLogs.slice(0, 15).map((log) => (
                  <div key={log.id} className="list-item">
                    <div>
                      <div style={{ fontSize: 12.5, fontWeight: 600 }}>
                        {log.tool_name}{" "}
                        <span style={{ color: log.success ? "var(--success)" : "var(--danger)", fontWeight: 400 }}>
                          • {log.success ? "OK" : "FAILED"}
                        </span>
                      </div>
                      <div style={{ fontSize: 11.5, color: "var(--text-secondary)" }}>
                        {new Date(log.timestamp_ms).toLocaleTimeString()} — {log.summary}
                      </div>
                    </div>
                  </div>
                ))}
              </section>
            </>
          )}

          {tab === "about" && (
            <>
              <section className="about-hero">
                <div className="about-title">{aboutInfo?.name || "J.A.R.V.I.S."}</div>
                <div className="about-acronym">
                  {aboutInfo?.acronym || "Just A Really Versatile Intelligent System"}
                </div>
                <div style={{ display: "flex", gap: 8, flexWrap: "wrap", justifyContent: "center", marginTop: 6 }}>
                  <span className="mesh-chip accent">
                    v{aboutInfo?.version || appVersion} · Build {aboutInfo?.build ?? 47}
                  </span>
                  <span className="mesh-chip">Windows Desktop Core</span>
                  <span className="mesh-chip">
                    {(aboutInfo?.mesh_devices_count ?? meshDevices.length) > 1
                      ? `Mesh · ${aboutInfo?.mesh_online_count ?? 1}/${aboutInfo?.mesh_devices_count ?? meshDevices.length} online`
                      : "Standalone"}
                  </span>
                </div>
              </section>

              {(() => {
                const activeUsage = tokenUsage || aboutInfo?.token_usage || null;
                const activeCurrency = normalizeCurrencyCode(
                  settings?.cost_currency || aboutInfo?.cost_currency || activeUsage?.currency || "EUR"
                );
                const totalUsd = activeUsage?.total_cost_usd ?? 0;
                const activeMeshId = activeUsage?.mesh_id || aboutInfo?.mesh_id || settings?.mesh_id || "—";
                const devicesList = activeUsage?.devices || [];
                const modelsList = activeUsage?.models || [];

                return (
                  <section className="card">
                    <div className="card-header" style={{ flexWrap: "wrap" }}>
                      <div className="card-title">
                        <Coins size={16} color="var(--accent)" /> Mesh Token Spend
                        <span className="mesh-chip" style={{ fontFamily: "monospace", fontSize: 10.5 }}>
                          {activeMeshId}
                        </span>
                      </div>
                      <button
                        className="btn"
                        style={{ padding: "5px 10px", fontSize: 11.5 }}
                        disabled={resettingTokens}
                        onClick={() => void handleResetTokenUsage()}
                        title="Reset spend counter across this mesh"
                      >
                        <RotateCcw size={12} /> {resettingTokens ? "Resetting..." : "Reset"}
                      </button>
                    </div>

                    <div className="token-spend-hero">
                      <div>
                        <div className="token-spend-amount">
                          {formatSpendFromUsd(totalUsd, activeCurrency)}
                        </div>
                        <div className="token-spend-sub">
                          {(activeUsage?.request_count ?? 0).toLocaleString()} API{" "}
                          {(activeUsage?.request_count ?? 0) === 1 ? "request" : "requests"} ·{" "}
                          {formatTokenCount(activeUsage?.total_tokens ?? 0)} total tokens · per-mesh ledger
                        </div>
                      </div>
                      <div className="currency-segmented" role="group" aria-label="Spend display currency">
                        {CURRENCY_OPTIONS.map((opt) => (
                          <button
                            key={opt.code}
                            type="button"
                            className={`currency-seg-btn ${activeCurrency === opt.code ? "active" : ""}`}
                            onClick={() => handleCurrencyChange(opt.code)}
                          >
                            {opt.label}
                          </button>
                        ))}
                      </div>
                    </div>

                    <div className="token-stats-row">
                      <div className="stat-tile">
                        <div className="stat-label">Total Tokens</div>
                        <div className="stat-value">{formatTokenCount(activeUsage?.total_tokens ?? 0)}</div>
                      </div>
                      <div className="stat-tile">
                        <div className="stat-label">Input</div>
                        <div className="stat-value">
                          {formatTokenCount(activeUsage?.prompt_tokens ?? 0)}
                          {(activeUsage?.cached_tokens ?? 0) > 0 && (
                            <span style={{ fontSize: 10.5, color: "var(--text-secondary)", fontWeight: 400 }}>
                              {" "}({formatTokenCount(activeUsage?.cached_tokens ?? 0)} cached)
                            </span>
                          )}
                        </div>
                      </div>
                      <div className="stat-tile">
                        <div className="stat-label">Output</div>
                        <div className="stat-value">{formatTokenCount(activeUsage?.output_tokens ?? 0)}</div>
                      </div>
                      <div className="stat-tile">
                        <div className="stat-label">Thinking</div>
                        <div className="stat-value">{formatTokenCount(activeUsage?.thought_tokens ?? 0)}</div>
                      </div>
                    </div>

                    {devicesList.length > 0 && (
                      <div style={{ display: "flex", flexDirection: "column", gap: 6 }}>
                        <div className="field-label">Spend by Mesh Device</div>
                        <div className="token-device-pills">
                          {devicesList.map((dev) => (
                            <span key={dev.device_id} className="token-device-pill">
                              <span>{dev.device_name}</span>
                              <span className="mesh-chip" style={{ fontSize: 9.5, padding: "1px 6px" }}>
                                {dev.platform}
                              </span>
                              <span className="token-device-pill-cost">
                                {formatSpendFromUsd(dev.total_cost_usd, activeCurrency)}
                              </span>
                            </span>
                          ))}
                        </div>
                      </div>
                    )}

                    {modelsList.length > 0 ? (
                      <div style={{ display: "flex", flexDirection: "column", gap: 6 }}>
                        <div className="field-label">Top Models</div>
                        <div className="token-model-list">
                          {modelsList.slice(0, 6).map((m) => (
                            <div key={m.model} className="token-model-row">
                              <span className="token-model-name" title={m.model}>
                                {m.model}
                              </span>
                              <span className="token-model-meta">
                                <span>{formatTokenCount(m.total_tokens)} tok</span>
                                <span>·</span>
                                <span>{m.request_count} req</span>
                                <span className="token-model-cost">
                                  {formatSpendFromUsd(m.cost_usd, activeCurrency)}
                                </span>
                              </span>
                            </div>
                          ))}
                        </div>
                      </div>
                    ) : (
                      <div style={{ fontSize: 12, color: "var(--text-secondary)" }}>
                        No billed API usage recorded for this mesh yet. Every Gemini, Live Voice, TTS, and cloud LLM call
                        across your linked devices updates here live.
                      </div>
                    )}
                  </section>
                );
              })()}

              <section className="card">
                <div className="card-header">
                  <div className="card-title">
                    <Cpu size={16} color="var(--accent)" /> Live System Diagnostics
                  </div>
                  <button className="btn" style={{ padding: "6px 11px", fontSize: 12 }} onClick={() => void refreshAbout()}>
                    <RefreshCw size={13} /> Refresh
                  </button>
                </div>

                <div className="stat-grid">
                  <div className="stat-tile">
                    <div className="stat-label">Version &amp; Build</div>
                    <div className="stat-value">
                      v{aboutInfo?.version || appVersion} (Build {aboutInfo?.build ?? 47})
                    </div>
                  </div>
                  <div className="stat-tile">
                    <div className="stat-label">This Device</div>
                    <div className="stat-value">
                      {aboutInfo?.device_name || settings?.device_name || "Windows PC"} ·{" "}
                      {formatDeviceTypeLabel(aboutInfo?.device_type || settings?.device_type || "desktop")}
                    </div>
                  </div>
                  <div className="stat-tile">
                    <div className="stat-label">Active AI Model &amp; Thinking</div>
                    <div className="stat-value">
                      {aboutInfo?.active_model || settings?.gemini_model || "gemini-4-hydrogen"} ·{" "}
                      {aboutInfo?.thinking_level || settings?.thinking_level || "MINIMAL"}
                    </div>
                  </div>
                  <div className="stat-tile">
                    <div className="stat-label">Tier 2 Auto-Escalation</div>
                    <div className="stat-value">
                      {(aboutInfo?.auto_escalate_strong_model ?? settings?.auto_escalate_strong_model ?? true)
                        ? `Auto → ${aboutInfo?.strong_model || settings?.strong_model || "gemini-4-neon"}`
                        : "Manual only"}
                    </div>
                  </div>
                  <div className="stat-tile">
                    <div className="stat-label">Gemini Live Voice Mode</div>
                    <div className="stat-value">
                      {(settings?.language_mode || "BILINGUAL_EN_DE").toUpperCase() === "BILINGUAL_EN_DE" &&
                      (settings?.voice_profile_en || settings?.voice_profile || "CHARON").toUpperCase() !==
                        (settings?.voice_profile_de || settings?.voice_profile || "CHARON").toUpperCase()
                        ? "Auto Neural TTS (Distinct EN/DE)"
                        : (aboutInfo?.live_voice_mode_enabled ?? settings?.live_voice_mode_enabled ?? true)
                          ? `ON · ${aboutInfo?.live_voice_model || settings?.live_voice_model || "gemini-4-live"} (~0.39s)`
                          : "OFF · Tier 1B REST"}
                    </div>
                  </div>
                  <div className="stat-tile">
                    <div className="stat-label">Voice Engine</div>
                    <div className="stat-value">{aboutInfo?.voice_engine || "Gemini 4 Live + Gemini 3.8 TTS"}</div>
                  </div>
                  <div className="stat-tile">
                    <div className="stat-label">Registered Tools</div>
                    <div className="stat-value">{aboutInfo?.tools_count ?? "—"} native &amp; mesh tools</div>
                  </div>
                  <div className="stat-tile">
                    <div className="stat-label">Max Actions / Turn</div>
                    <div className="stat-value">
                      {aboutInfo?.max_agent_steps ?? settings?.max_agent_steps ?? 14} autonomous steps
                    </div>
                  </div>
                  <div className="stat-tile">
                    <div className="stat-label">Mesh Status</div>
                    <div className="stat-value">
                      {(aboutInfo?.mesh_devices_count ?? meshDevices.length) > 1
                        ? `Mesh · ${aboutInfo?.mesh_online_count ?? 1} of ${aboutInfo?.mesh_devices_count ?? meshDevices.length} online`
                        : "Standalone (1 node)"}
                    </div>
                  </div>
                  <div className="stat-tile">
                    <div className="stat-label">Mesh ID</div>
                    <div className="stat-value" style={{ fontFamily: "monospace", fontSize: 13 }}>
                      {aboutInfo?.mesh_id || settings?.mesh_id || "—"}
                    </div>
                  </div>
                  <div className="stat-tile">
                    <div className="stat-label">Desktop Session</div>
                    <div className="stat-value">
                      {(aboutInfo?.desktop_interactive ?? telemetry?.desktop_interactive ?? true)
                        ? "Interactive (Capture Ready)"
                        : "Locked / Non-Interactive"}
                    </div>
                  </div>
                </div>
              </section>

              <section className="card">
                <div className="card-title">
                  <Shield size={16} color="var(--accent)" /> Architecture &amp; Security
                </div>
                <div className="security-badge-grid">
                  <span className="security-pill">
                    <Shield size={12} color="var(--accent)" /> Windows DPAPI Secret Encryption
                  </span>
                  <span className="security-pill">
                    <Network size={12} color="var(--accent)" /> AES-256-GCM E2E N-Device Mesh
                  </span>
                  <span className="security-pill">
                    <Cpu size={12} color="var(--accent)" /> Zero-VRAM CPU Wake &amp; Voiceprint (ONNX)
                  </span>
                  <span className="security-pill">
                    <Shield size={12} color="var(--accent)" /> Privacy Shield (Password &amp; Banking Redaction)
                  </span>
                  <span className="security-pill">
                    <Zap size={12} color="var(--accent)" /> Gemini 4 Live (~0.39s Bidirectional S2S · 0 Idle Quota)
                  </span>
                  <span className="security-pill">
                    <Zap size={12} color="var(--accent)" /> Tier 0 Offline EN + DE Reflexes (&lt;50 ms)
                  </span>
                  <span className="security-pill">
                    <Sparkles size={12} color="var(--accent)" /> Tier 2 Deep Think Escalation (Gemini 4 Neon)
                  </span>
                </div>
              </section>

              <section className="card">
                <div className="card-header">
                  <div className="card-title">
                    <ExternalLink size={16} color="var(--accent)" /> Updates &amp; Open Source
                  </div>
                  <button
                    className="btn btn-primary"
                    disabled={checkingUpdate}
                    onClick={() => void handleCheckUpdate()}
                  >
                    <RefreshCw size={14} /> {checkingUpdate ? "Checking..." : "Check for Updates"}
                  </button>
                </div>

                {updateResult && (
                  <div className="reply-bubble" style={{ maxWidth: "100%" }}>
                    {!updateResult.ok ? (
                      <span style={{ color: "var(--warning)" }}>{updateResult.error || "Update check failed."}</span>
                    ) : updateResult.update_available ? (
                      <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 12, flexWrap: "wrap" }}>
                        <div>
                          <strong style={{ color: "var(--accent)" }}>
                            Update Available: v{updateResult.latest_version}
                          </strong>{" "}
                          (installed: v{updateResult.current_version})
                        </div>
                        <button
                          className="btn btn-primary"
                          style={{ padding: "6px 12px", fontSize: 12 }}
                          onClick={() => openExternalUrl(updateResult.release_url)}
                        >
                          <ExternalLink size={13} /> View Release
                        </button>
                      </div>
                    ) : (
                      <span style={{ color: "var(--success)" }}>
                        Up to date — running J.A.R.V.I.S. v{updateResult.current_version}
                        {updateResult.latest_version ? ` (latest: v${updateResult.latest_version})` : ""}.
                      </span>
                    )}
                  </div>
                )}

                <div style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
                  <button
                    className="btn"
                    onClick={() => openExternalUrl(aboutInfo?.repo_url || "https://github.com/LasseHartmann/J.A.R.V.I.S.")}
                  >
                    <ExternalLink size={14} /> GitHub Repository
                  </button>
                  <button
                    className="btn"
                    onClick={() =>
                      openExternalUrl(aboutInfo?.releases_url || "https://github.com/LasseHartmann/J.A.R.V.I.S./releases")
                    }
                  >
                    <ExternalLink size={14} /> Releases &amp; Downloads
                  </button>
                </div>

                <div style={{ fontSize: 12, color: "var(--text-secondary)", lineHeight: 1.5 }}>
                  Open-source cross-platform AI assistant for Windows, Android, and iOS/iPadOS.
                  Repository: <code>{aboutInfo?.repo_url || "https://github.com/LasseHartmann/J.A.R.V.I.S."}</code>
                </div>
              </section>
            </>
          )}
        </main>
      </div>

      {/* Universal N-Device Mesh QR Pairing Modal */}
      {qrModal && (
        <div className="modal-backdrop" onClick={() => setQrModal(null)}>
          <div className="modal-card" onClick={(e) => e.stopPropagation()}>
            <div style={{ fontSize: 18, fontWeight: 600 }}>Add Device to J.A.R.V.I.S. Mesh</div>
            <div style={{ fontSize: 13, color: "var(--text-secondary)" }}>
              Scan with J.A.R.V.I.S. on Android, iPhone, or iPad — or copy the Mesh URI below to join from another
              Windows PC. Credentials, memories, and settings sync over AES-256-GCM.
            </div>
            <div className="qr-frame">
              <img src={qrModal.qr_svg_data_url} alt="Jarvis Mesh Pairing QR" />
            </div>
            <div style={{ fontSize: 12, color: "var(--text-secondary)", userSelect: "text" }}>
              LAN Endpoint: <strong>http://{qrModal.host}:{qrModal.port}</strong>
              {qrModal.vpn_ip ? (
                <>
                  {" "}• VPN/Tailscale: <strong>{qrModal.vpn_ip}</strong>
                </>
              ) : null}
            </div>
            <div style={{ display: "flex", gap: 8, flexWrap: "wrap", justifyContent: "center" }}>
              <button
                className="btn"
                onClick={() => {
                  void navigator.clipboard.writeText(qrModal.uri);
                  showToast("Mesh URI copied.");
                }}
              >
                <Copy size={13} /> Copy Mesh URI
              </button>
              <button
                className="btn"
                onClick={() => {
                  void navigator.clipboard.writeText(qrModal.token);
                  showToast("Mesh token copied.");
                }}
              >
                Copy Token
              </button>
              <button className="btn btn-primary" onClick={() => void openQrModal()}>
                Refresh QR
              </button>
              <button className="btn" onClick={() => setQrModal(null)}>
                Close
              </button>
            </div>
          </div>
        </div>
      )}
    </>
  );
};
