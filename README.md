# J.A.R.V.I.S. — Android & Windows 11 Unified AI Ecosystem

[![Download Latest Release](https://img.shields.io/github/v/release/LasseHartmann/Jarvis-on-Android?label=Download%20Latest%20Release&style=for-the-badge&color=F0B44C)](https://github.com/LasseHartmann/Jarvis-on-Android/releases/latest)
[![Build & Release](https://github.com/LasseHartmann/Jarvis-on-Android/actions/workflows/release.yml/badge.svg)](https://github.com/LasseHartmann/Jarvis-on-Android/actions/workflows/release.yml)

A minimalist, voice-controlled **Android + Windows 11** AI assistant inspired by J.A.R.V.I.S., engineered for the **Xiaomi 15T Pro** (Android 15 / HyperOS 2, 144Hz AMOLED) and **Windows 11 laptops** — operating together as one synchronized assistant over local Wi-Fi or Tailscale.

---

## J.A.R.V.I.S. for Windows (`v3.3.0`)

Lives in [`windows-app/`](windows-app/) and pairs seamlessly with Jarvis on Android (`v2.5.0+`):

- **Floating Transparent 3D Fibonacci Orb + System Tray**: Phone-identical 60–144Hz neural particle orb summoned by local wake word or **`Alt+Space`** global hotkey (live captions **OFF by default**, toggleable), pure-black HUD & Settings window, and optional minimized Windows login autostart.
- **0 MB GPU VRAM Overhead**: `openWakeWord` (4 selectable wake phrases), **NVIDIA NeMo SpeakerNet** Voiceprint Lock, instant bilingual **"Cancel / Stop / Abbrechen"** voice kill-switch, and multi-camera capture run strictly on CPU — leaving 100% of your NVIDIA GPU VRAM free for games.
- **1-Scan QR Pairing & AES-256-GCM Encrypted Bootstrap**: Scan the QR code inside Jarvis Android (**Settings → Ecosystem & integrations → Scan QR to link PC**) to link over **mDNS (`_jarvis-link._tcp.local.`)** + persistent WebSocket (`/ws/phone`) and optionally copy your Gemini key, Alexa/Home Assistant config, HUD finish, memories/routines, and enrolled SpeakerNet voiceprint directly into Windows DPAPI.
- **Bidirectional Phone ↔ Laptop Power Link**:
  - **Smart `<65 ms` Dual-Device Wake Arbitration**: When both phone and laptop hear *"Hey Jarvis"* in the same room, they negotiate in <65 ms so only the closest / unlocked device responds.
  - **Instant Handoff**: *"Send this page to my phone"* (auto-reads active Windows browser tab URL) or *"Send this route to my phone"* (launches Google Maps turn-by-turn navigation directly on Android).
  - **Bidirectional Remote Confirmation Passthrough**: Sensitive phone actions triggered from your laptop (e.g. WhatsApp/calls) confirm right on your laptop; sensitive PC actions triggered from your phone (PowerShell/shutdown) confirm right on your phone.
  - **On-Demand Clipboard, Screenshot & File Beam**: Voice-triggered one-shot PC ↔ Phone clipboard sync, desktop screenshot beam straight to `Pictures/Jarvis/`, and file transfer (up to 15 MB) straight to `Downloads/Jarvis/`.
  - **Remote Camera Peek (Both Directions)**: Look through your phone's rear/front camera from Windows (`phone_camera_peek`), or inspect ALL connected Windows cameras from either device.
  - **Coordinated Cross-Device Protocols & Gaming Mode Toast Relay**: Built-in `Gaming Mode` (enables quiet Windows toasts for urgent phone calls/messages + phone DND), `Focus Protocol`, `Leaving Home`, and `Morning Briefing` — plus live **Cross-Device Cancel Kill-Switch** and **Real-Time CRDT Sync** of memories, routines, and reminders.
- **53 Native Windows 11, Vision, Multi-Camera, Mouse/UI Pilot & Relay Tools**:
  - Core controls (`pc_open_url`, `pc_media_control`, WASAPI `pc_set_volume`, `pc_set_brightness`, `pc_notify`, `pc_lock`, confirmed `pc_power_action`), Start Menu App & Win32 Window Manager, **Multi-Monitor Screen Vision** (captures ALL screens labeled Left/Right & Primary/Secondary with Privacy Shield), **Multi-Camera Vision** (`pc_list_cameras`, `pc_look_with_camera` across ALL built-in/USB/virtual cameras), **AI Vision-Guided Mouse & Keyboard Pilot** (`pc_locate_and_click`, drag, scroll, Unicode typing, deep UIA), **Live Hardware Telemetry**, File Search + confirmed **PowerShell**, Weather, MVG/DB Public Transit, Amazon Alexa, and Home Assistant.

### Run or Build J.A.R.V.I.S. for Windows
```powershell
# Launch in dev mode (auto-creates Python 3.11 venv + launches Electron HUD & Tray)
.\windows-app\scripts\dev.ps1

# Optional: open Windows Defender Firewall for LAN Phone Link (TCP 8765 + mDNS UDP 5353)
.\windows-app\scripts\add_firewall_rule.ps1

# Build standalone Portable .exe + NSIS Installer (.exe)
.\windows-app\scripts\build_windows.ps1
```

---

## Install on Android (No Android Studio Needed)

### Option 1: Direct 1-Tap Install on Your Phone
1. Open **[Releases → Latest](https://github.com/LasseHartmann/Jarvis-on-Android/releases/latest)** on your phone and tap **`Jarvis.apk`**.
2. Install the APK. *(On Android 15 / Xiaomi HyperOS, before enabling Accessibility/Notifications for a sideloaded APK, open **Settings → Apps → Manage apps → J.A.R.V.I.S. → `⋮` top-right → Allow restricted settings**.)*
3. **Optional auto-updates**: Paste `https://github.com/LasseHartmann/Jarvis-on-Android` into **[Obtainium](https://github.com/ImranR98/Obtainium)** to get one-tap updates whenever a new release drops.

### Option 2: 1-Line PowerShell ADB Install *(Best for Xiaomi 15T Pro)*
Installs directly from GitHub Releases over USB/Wireless ADB **without cloning the repo or installing Android Studio**, and automatically avoids Android 15's Restricted Settings block:
```powershell
irm https://raw.githubusercontent.com/LasseHartmann/Jarvis-on-Android/main/scripts/install_from_github.ps1 | iex
```
*(Requires `adb` — install once via `winget install Google.PlatformTools`. On Xiaomi HyperOS, enable **USB debugging** and **Install via USB** in Developer Options.)*

### Option 3: Build Android from Source
```powershell
.\gradlew.bat testDebugUnitTest assembleDebug
.\scripts\install_xiaomi.ps1 -SkipBuild
```

---

## Android Highlights (`v2.5.0` · 57 Native Tools)

- **144Hz Minimalist 3D Neural Wake Overlay, Custom Wake Words & Voiceprint Lock**:
  - Switch between **4 local on-device openWakeWord ONNX wake phrases**: **"Hey Jarvis"**, **"Jarvis"**, **"Hey Friday"**, or **"Computer"** (zero cloud audio), or hold the **Power Button** as your Default Digital Assistant.
  - **Voiceprint Lock (Speaker Verification)**: On-device **NVIDIA NeMo SpeakerNet ONNX** biometric verification (Keystore-encrypted 3-sample enrollment, bit-for-bit compatible with J.A.R.V.I.S. for Windows).
  - **Minimalist Pure-Black AMOLED Home Screen Widget** & off-by-default **Show live text** toggle.
- **Ultra-Low-Latency Streaming Bilingual Voice (English + Deutsch)**:
  - Real-time SSE streaming from **Gemini 4** directly into pipelined **Gemini 3.8 Flash Lite TTS** (`Charon`, `Orus`, `Enceladus`) with stateful click-free **Stark Helmet Intercom Audio DSP** (~550ms time-to-first-audio).
- **57 Native, Vision, Live-Transit, Spotify Connect, Alexa & Hardware Tools**:
  - **Multimodal Vision**: Screen Vision (`analyze_screen_vision` with banking/password shield) & headless rear-camera peek (`look_with_camera`).
  - **Live Web, Public Transit, GPS & Weather**: Google Search Grounding (`live_web_answer`), **Real-Time MVG Munich & Deutsche Bahn Public Transit** (`get_public_transit` + automatic departure reminders), Open-Meteo weather (`get_weather`).
  - **Direct Navigation, Messaging & Spotify Connect**: Google Maps (`navigate_to`), WhatsApp (`send_whatsapp`), Spotify/YouTube Music/YouTube playback (`play_music`), and automatic **Spotify Connect device switching** (`switch_spotify_device`).
  - **Hardware & Ecosystem**: **J.A.R.V.I.S. for Windows QR/mDNS/WebSocket Link**, built-in **Xiaomi 15T Pro IR Blaster** (`control_ir_device`), **Amazon Alexa** (`alexa_trigger_routine`, `alexa_announce`, `alexa_app_command`), and **Home Assistant**.

## Security & Privacy

- **Zero bundled keys**: No API keys, tokens, LAN IPs, or personal hostnames are shipped in this repository.
- **Hardware / OS-backed encryption**: Android stores secrets in **Android Keystore (`AES/GCM/NoPadding`)** excluded from cloud backups; Windows encrypts all secrets via **Windows DPAPI (`CryptProtectData`)**.
- **Privacy Shields**: Both Android Accessibility and Windows Screen Vision / UIA automatically redact password fields and block password managers & banking windows before visual/UI context ever leaves the device.

---

*Unofficial personal open-source project inspired by J.A.R.V.I.S. Not affiliated with or endorsed by Marvel or Disney.*
