export type JarvisState =
  | "IDLE"
  | "LISTENING"
  | "THINKING"
  | "EXECUTING"
  | "AWAITING_AUTH"
  | "SPEAKING"
  | "ERROR";

export interface PendingConfirmation {
  id: string;
  tool: string;
  summary: string;
  arguments: Record<string, unknown>;
}

export interface GpuInfo {
  name: string;
  temp_c: number | null;
  load_pct: number | null;
  vram_used_mb: number | null;
  vram_total_mb: number | null;
}

export interface TelemetryData {
  os?: string;
  form_factor?: string;
  cpu_pct: number;
  cpu_cores: number;
  ram_used_gb: number;
  ram_total_gb: number;
  ram_pct: number;
  disk_free_gb: number;
  disk_pct: number;
  battery_pct: number | null;
  battery_charging: boolean | null;
  gpu: GpuInfo | null;
  active_window: string;
  desktop_interactive?: boolean;
}

export interface RemoteSessionState {
  active: boolean;
  target_device_id: string;
  target_device_name: string;
  expires_in_sec?: number;
}

export interface RelayProgressEvent {
  request_id: string;
  from_device_id: string;
  from_device_name: string;
  step: number;
  max_steps: number;
  tool: string;
  detail: string;
}

export type DeviceType = "desktop" | "laptop" | "phone" | "tablet" | "tv_hub" | "other";

export type CostCurrency = "EUR" | "USD" | "GBP";

export interface MeshTokenDeviceEntry {
  device_id: string;
  device_name: string;
  platform: string;
  prompt_tokens: number;
  cached_tokens: number;
  output_tokens: number;
  thought_tokens: number;
  total_tokens: number;
  request_count: number;
  total_cost_usd: number;
  total_cost_converted: number;
  formatted_cost: string;
  updated_at_ms: number;
}

export interface MeshTokenModelEntry {
  model: string;
  prompt_tokens: number;
  cached_tokens: number;
  output_tokens: number;
  thought_tokens: number;
  total_tokens: number;
  request_count: number;
  cost_usd: number;
  cost_converted: number;
  formatted_cost: string;
}

export interface MeshTokenUsageSummary {
  mesh_id: string;
  currency: CostCurrency;
  currency_symbol: string;
  currency_name?: string;
  exchange_rate?: number;
  total_cost_usd: number;
  total_cost_converted: number;
  formatted_total: string;
  prompt_tokens: number;
  cached_tokens: number;
  output_tokens: number;
  thought_tokens: number;
  total_tokens: number;
  request_count: number;
  reset_epoch_ms: number;
  devices: MeshTokenDeviceEntry[];
  models: MeshTokenModelEntry[];
}

export interface PerDeviceSettings {
  wake_word_enabled?: boolean;
  wake_word_model?: string;
  tts_enabled?: boolean;
  show_overlay_captions?: boolean;
  hotkey_enabled?: boolean;
  safety_mode?: string;
  live_clipboard_auto_sync?: boolean;
  conversation_continuity_enabled?: boolean;
}

export interface MeshDevice {
  device_id: string;
  display_name: string;
  device_type: DeviceType | string;
  platform: string;
  capabilities: string[];
  lan_urls: string[];
  vpn_urls: string[];
  per_device_settings: PerDeviceSettings;
  battery_pct: number | null;
  charging: boolean | null;
  app_version: string;
  last_seen_ms: number;
  updated_at_ms: number;
  revoked: number;
  is_self?: boolean;
  online?: boolean;
  is_priority?: boolean;
  priority_category?: string | null;
}

export interface PhoneStatus {
  connected: boolean;
  device_name: string;
  battery_pct: number | null;
  charging: boolean | null;
  network: string | null;
  upcoming_reminders: number;
  app_version: string;
  last_seen_ms: number;
}

export interface JarvisSettings {
  provider: string;
  gemini_api_key: string;
  gemini_model: string;
  thinking_level: string;
  auto_escalate_strong_model: boolean;
  strong_model: string;
  live_voice_mode_enabled: boolean;
  live_voice_model: string;
  max_agent_steps: number;
  cost_currency: CostCurrency;
  open_ai_api_key: string;
  open_ai_base_url: string;
  open_ai_model: string;
  safety_mode: string;
  persona_style: string;
  hud_color_theme: string;
  user_title: string;
  custom_system_notes: string;
  tts_enabled: boolean;
  neural_jarvis_voice: boolean;
  voice_profile: string;
  voice_profile_en: string;
  voice_profile_de: string;
  intercom_dsp_enabled: boolean;
  sound_effects_enabled: boolean;
  show_overlay_captions: boolean;
  continuous_conversation: boolean;
  language_mode: string;
  jarvis_enabled?: boolean;
  wake_word_enabled: boolean;
  wake_word_model: string;
  voiceprint_lock_enabled: boolean;
  voiceprint_sensitivity: string;
  hotkey_enabled: boolean;
  hotkey: string;
  autostart_enabled: boolean;
  server_port: number;
  pc_bridge_token: string;
  paired_phone_name: string;
  device_id: string;
  device_name: string;
  device_type: DeviceType | string;
  mesh_id: string;
  live_clipboard_auto_sync: boolean;
  conversation_continuity_enabled: boolean;
  has_mesh_secret: boolean;
  home_assistant_url: string;
  home_assistant_token: string;
  alexa_voice_monkey_token: string;
  alexa_default_device: string;
  alexa_webhook_url: string;
  notes_auto_show_window?: boolean;
  notes_mirror_dir?: string;
  google_client_id?: string;
  google_client_secret?: string;
  google_refresh_token?: string;
  google_account_email?: string;
  google_notes_drive_sync_enabled?: boolean;
  google_workspace_enterprise_keep?: boolean;
  spotify_client_id?: string;
  spotify_refresh_token?: string;
  spotify_account_name?: string;
  spotify_product_tier?: string;
  has_gemini_key: boolean;
  has_open_ai_key?: boolean;
  has_home_assistant: boolean;
  has_alexa: boolean;
  has_google_client_secret?: boolean;
  has_google_refresh_token?: boolean;
  is_google_workspace_connected?: boolean;
  has_spotify_refresh_token?: boolean;
  is_spotify_connected?: boolean;
  priority_devices?: Record<string, string>;
  enrolled_voiceprint_count: number;
}

export interface GoogleIntegrationStatus {
  connected: boolean;
  email: string;
  has_client_id: boolean;
  has_client_secret: boolean;
  notes_drive_sync_enabled: boolean;
  enterprise_keep_enabled: boolean;
  in_progress: boolean;
  status: string;
  last_message: string;
  updated_at_ms?: number;
}

export interface SpotifyIntegrationStatus {
  connected: boolean;
  account_name: string;
  product_tier: string;
  has_client_id: boolean;
  redirect_uri: string;
  in_progress: boolean;
  status: string;
  last_message: string;
  updated_at_ms?: number;
}

export interface IntegrationsStatusPayload {
  google: GoogleIntegrationStatus;
  spotify: SpotifyIntegrationStatus;
}

export interface IntegrationHealthCheckItem {
  service: "google" | "spotify" | string;
  key: string;
  name: string;
  ok: boolean;
  status: "ok" | "warn" | "error" | "skipped" | string;
  detail: string;
}

export interface IntegrationTestReport {
  ok: boolean;
  summary: string;
  checks: IntegrationHealthCheckItem[];
}

export interface AboutInfo {
  name: string;
  acronym: string;
  version: string;
  build: number;
  repo_url: string;
  releases_url: string;
  device_name: string;
  device_type: string;
  platform: string;
  mesh_id: string;
  mesh_devices_count: number;
  mesh_online_count?: number;
  provider?: string;
  active_model: string;
  thinking_level: string;
  auto_escalate_strong_model: boolean;
  strong_model: string;
  live_voice_mode_enabled?: boolean;
  live_voice_model?: string;
  max_agent_steps?: number;
  cost_currency?: CostCurrency;
  voice_engine: string;
  tools_count: number;
  desktop_interactive?: boolean;
  token_usage?: MeshTokenUsageSummary;
}

export interface UpdateCheckResult {
  ok: boolean;
  current_version: string;
  latest_version?: string;
  tag_name?: string;
  update_available: boolean;
  release_url: string;
  release_name?: string;
  published_at?: string;
  notes?: string;
  error?: string;
}

export interface MemoryItem {
  id: number;
  mem_key: string;
  content: string;
  category: string;
  updated_at_ms: number;
}

export interface ProtocolItem {
  id: number;
  name: string;
  trigger_phrase: string;
  description: string;
  command_prompt: string;
  is_built_in: number;
}

export interface ReminderItem {
  id: number;
  sync_uid: string;
  title: string;
  message: string;
  trigger_at_ms: number;
  repeat_daily: number;
  is_briefing: number;
  active: number;
}

export interface AuditLogItem {
  id: number;
  timestamp_ms: number;
  tool_name: string;
  arguments_json: string;
  risk_level: string;
  approved: number;
  success: number;
  summary: string;
}

export interface PairingQrPayload {
  uri: string;
  legacy_uri?: string;
  qr_svg_data_url: string;
  host: string;
  vpn_ip?: string;
  port: number;
  hostname: string;
  token: string;
  mesh_id?: string;
  device_id?: string;
  expires_in_sec: number;
}

export type VisualOverlayKind = "draw" | "project";

export type VisualProjectMode = "fullscreen" | "card";

export type StreamingDrawStatus = "" | "scanning" | "drawing" | "refining";

export type DrawBrush =
  | "marker"
  | "highlighter"
  | "pen"
  | "neon"
  | "pencil"
  | "airbrush"
  | "calligraphy"
  | "eraser";

export type ArrowHeadStyle = "single" | "double" | "hollow" | "dot";

export type CalloutBubbleStyle = "speech" | "thought";

export type BracketStyle = "curly" | "square";

export type BracketSide = "left" | "right" | "top" | "bottom";

export type BadgeIconKind =
  | "check"
  | "cross"
  | "warning"
  | "star"
  | "pin"
  | "1"
  | "2"
  | "3"
  | "4"
  | "5"
  | "6"
  | "7"
  | "8"
  | "9";

export interface FillGradientSpec {
  from: string;
  to: string;
  type?: "linear" | "radial";
  angle?: number;
}

export type VisualPosition =
  | "top_right"
  | "top_left"
  | "top_center"
  | "bottom_right"
  | "bottom_left"
  | "center";

export type VisualAccentColor =
  | "theme"
  | "amber"
  | "cyan"
  | "emerald"
  | "red"
  | "yellow"
  | "pink"
  | "white"
  | "black"
  | "navy"
  | "blue";

export type TextBoxStyle = "glass" | "paper" | "sticky" | "transparent" | "outline";

export type TextBoxAlign = "left" | "center" | "right";

export type DrawShapeType =
  | "freehand"
  | "line"
  | "arrow"
  | "rect"
  | "rounded_rect"
  | "circle"
  | "ellipse"
  | "polygon"
  | "star"
  | "callout"
  | "bracket"
  | "badge_icon"
  | "text"
  | "textbox"
  | "svg_path";

export interface DrawShape {
  id?: string;
  group?: string;
  type: DrawShapeType;
  brush?: DrawBrush;
  delay_ms?: number;
  color?: string;
  stroke_width?: number;
  opacity?: number;
  rotation?: number;
  fill?: boolean | string;
  fill_gradient?: FillGradientSpec | [string, string];
  shadow?: boolean;
  dashed?: boolean;
  label?: string;
  title?: string;
  box_style?: TextBoxStyle;
  align?: TextBoxAlign;
  editable?: boolean;
  points?: [number, number][];
  smooth?: boolean;
  closed?: boolean;
  from?: [number, number];
  to?: [number, number];
  curve?: number;
  arrow_head?: ArrowHeadStyle;
  x?: number;
  y?: number;
  width?: number;
  height?: number;
  corner_radius?: number;
  radius?: number;
  inner_radius?: number;
  sides?: number;
  rx?: number;
  ry?: number;
  tail?: [number, number];
  bubble_style?: CalloutBubbleStyle;
  style?: BracketStyle | TextBoxStyle;
  side?: BracketSide;
  icon?: BadgeIconKind | string;
  box_2d?: [number, number, number, number];
  bbox?: [number, number, number, number];
  text?: string;
  size?: number;
  badge?: boolean;
  d?: string;
  target?: string;
  from_target?: string;
  to_target?: string;
}

export interface VisualOverlayEntry {
  id: string;
  kind: VisualOverlayKind;
  mode?: VisualProjectMode | null;
  title?: string;
  subtitle?: string;
  html?: string;
  shapes?: DrawShape[];
  model_used?: string;
  card_width?: number | null;
  card_height?: number | null;
  interactive?: boolean;
  monitor_index?: number;
  position?: VisualPosition;
  accent_color?: VisualAccentColor | string;
  pinned?: boolean;
  streaming_status?: StreamingDrawStatus;
  can_undo?: boolean;
  can_redo?: boolean;
  created_at_ms?: number;
  expires_at_ms?: number | null;
  duration_sec?: number;
}

export type ImageCanvasSource = "camera" | "screen";

export interface ImageCanvasBounds {
  x?: number | null;
  y?: number | null;
  width: number;
  height: number;
  position?: VisualPosition | string;
  pinned?: boolean;
  bounds_seq?: number;
}

export interface ImageCanvasMeta {
  window_id: string;
  title: string;
  source: ImageCanvasSource | string;
  source_detail: string;
  width: number;
  height: number;
  original_width: number;
  original_height: number;
  revision: number;
  can_undo: boolean;
  can_redo: boolean;
  undo_depth: number;
  redo_depth: number;
  vector_layers?: DrawShape[];
  vector_count?: number;
  bounds: ImageCanvasBounds;
  streaming_status?: StreamingDrawStatus;
  last_action?: string;
  last_saved_path?: string | null;
  created_at_ms?: number;
  updated_at_ms?: number;
}

export interface WebAppBounds {
  x?: number | null;
  y?: number | null;
  width: number;
  height: number;
  position?: VisualPosition | string;
  pinned?: boolean;
  bounds_seq?: number;
}

export interface WebAppPresetInfo {
  id: string;
  title: string;
  short_label: string;
  category: string;
  default_width: number;
  default_height: number;
  aliases?: string[];
}

export interface WebAppMeta {
  window_id: string;
  title: string;
  kind: "preset" | "custom" | string;
  preset_id?: string | null;
  revision: number;
  can_undo: boolean;
  undo_depth: number;
  bounds: WebAppBounds;
  model_used?: string;
  last_action?: string;
  created_at_ms?: number;
  updated_at_ms?: number;
}

export interface SmartNote {
  note_id: string;
  title: string;
  notebook: string;
  tags_json: string;
  tags: string[];
  content_md: string;
  pinned: number;
  archived: number;
  deleted: number;
  source_context: string;
  created_at_ms: number;
  updated_at_ms: number;
  can_undo?: boolean;
  can_redo?: boolean;
  undo_depth?: number;
  redo_depth?: number;
}

export interface NotesWindowBounds {
  x?: number | null;
  y?: number | null;
  width: number;
  height: number;
  position?: VisualPosition | string;
  pinned?: boolean;
  bounds_seq?: number;
}

export interface NotesStatePayload {
  notes: SmartNote[];
  active_note: SmartNote | null;
  active_note_id: string | null;
  window_open: boolean;
  bounds: NotesWindowBounds;
  change_summary?: string;
  highlight?: boolean;
  last_highlight_note_id?: string | null;
  can_undo?: boolean;
  can_redo?: boolean;
  undo_depth?: number;
  redo_depth?: number;
}

declare global {
  interface Window {
    jarvisDesktop?: {
      backendBaseUrl: string;
      backendWsUrl: string;
      windowControl: (action: "minimize" | "maximize" | "hide" | "quit") => Promise<void>;
      setOverlayVisible: (visible: boolean, clickThrough?: boolean) => Promise<void>;
      setVisualOverlayState: (opts: {
        visible: boolean;
        monitorIndex?: number;
        interactive?: boolean;
      }) => Promise<void>;
      setHotkey: (accelerator: string, enabled?: boolean) => Promise<boolean>;
      setPowerEnabled: (enabled: boolean) => Promise<boolean>;
      setAutostart: (enabled: boolean) => Promise<boolean>;
      getAutostart: () => Promise<boolean>;
      openExternal: (url: string) => Promise<void>;
      imageCanvasOpenOrUpdate: (canvas: ImageCanvasMeta) => Promise<void>;
      imageCanvasClose: (windowId?: string) => Promise<void>;
      imageCanvasSetBounds: (
        windowId: string,
        bounds: Partial<ImageCanvasBounds>
      ) => Promise<void>;
      imageCanvasSetAlwaysOnTop: (windowId: string, pinned: boolean) => Promise<boolean>;
      imageCanvasSetTemporaryHidden: (hidden: boolean) => Promise<void>;
      imageCanvasCopyPng: (payload: { windowId?: string; dataUrl?: string } | string) => Promise<boolean>;
      webAppOpenOrUpdate: (app: WebAppMeta) => Promise<void>;
      webAppClose: (windowId?: string) => Promise<void>;
      webAppSetBounds: (
        windowId: string,
        bounds: Partial<WebAppBounds>
      ) => Promise<void>;
      webAppSetAlwaysOnTop: (windowId: string, pinned: boolean) => Promise<boolean>;
      notesWindowOpenOrUpdate: (payload?: Partial<NotesStatePayload> & { title?: string }) => Promise<void>;
      notesWindowClose: () => Promise<void>;
      notesWindowSetBounds: (bounds: Partial<NotesWindowBounds>) => Promise<void>;
      notesWindowSetAlwaysOnTop: (pinned: boolean) => Promise<boolean>;
      notesWindowSetTemporaryHidden: (hidden: boolean) => Promise<void>;
      onOpenQr: (cb: () => void) => () => void;
    };
  }
}
