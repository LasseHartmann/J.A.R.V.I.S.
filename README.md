# J.A.R.V.I.S. — Android & Windows 11 Unified AI Ecosystem

[![Download Latest Release](https://img.shields.io/github/v/release/LasseHartmann/Jarvis-on-Android?label=Download%20Latest%20Release&style=for-the-badge&color=F0B44C)](https://github.com/LasseHartmann/Jarvis-on-Android/releases/latest)
[![Build & Release](https://github.com/LasseHartmann/Jarvis-on-Android/actions/workflows/release.yml/badge.svg)](https://github.com/LasseHartmann/Jarvis-on-Android/actions/workflows/release.yml)

A minimalist, voice-controlled **Android + Windows 11** AI assistant inspired by J.A.R.V.I.S., engineered for the **Xiaomi 15T Pro** (Android 15 / HyperOS 2, 144Hz AMOLED) and **Windows 11 laptops** — operating together as one synchronized assistant over local Wi-Fi or Tailscale.

---

## J.A.R.V.I.S. for Windows (`v3.0.0`)

Lives in [`windows-app/`](windows-app/) and pairs seamlessly with Jarvis on Android (`v2.4.0+`):

- **Floating Transparent 3D Fibonacci Orb + System Tray**: Phone-identical 60–144Hz neural particle orb summoned by local wake word or **`Alt+Space`** global hotkey (live captions **OFF by default**, toggleable), pure-black HUD & Settings window, and optional minimized Windows login autostart.
- **0 MB GPU VRAM Overhead**: `openWakeWord` (4 selectable wake phrases) and **NVIDIA NeMo SpeakerNet** Voiceprint Lock run strictly on CPU via `onnxruntime` (sharing the exact `.onnx` models from `app/src/main/assets/`), while voice speech goes directly to **Gemini 4 Multimodal Audio** — leaving 100% of your NVIDIA GPU VRAM free for games.
- **1-Scan QR Pairing & AES-256-GCM Encrypted Bootstrap**: Scan the QR code inside Jarvis Android (**Settings → Ecosystem & integrations → Scan QR to link PC**) to link over **mDNS (`_jarvis-link._tcp.local.`)** + persistent WebSocket (`/ws/phone`) and optionally copy your Gemini key, Alexa/Home Assistant config, HUD finish, memories/routines, and enrolled SpeakerNet voiceprint directly into Windows DPAPI.
- **Bidirectional Phone ↔ Laptop Link**:
  - **Smart `<65 ms` Dual-Device Wake Arbitration**: When both phone and laptop hear *"Hey Jarvis"* in the same room, they negotiate in <65 ms so only the closest / unlocked device responds.
  - **Cross-Device Relay & Find Phone**: Ask your laptop to send a WhatsApp, switch Spotify Connect, or ring a loud Stark locator alarm on your phone — or ask your phone to launch Windows apps, inspect your desktop screen with Vision, check RTX GPU/CPU telemetry, or run desktop directives.
  - **Real-Time CRDT Sync**: Memories, custom Stark Protocols, and spoken reminders stay automatically synchronized between laptop and phone.
  - **Live Phone Status Card**: Displays phone battery %, charging status, Wi-Fi/5G, and upcoming reminders in the Windows HUD.
- **40 Native Windows 11, Ecosystem & Relay Tools**:
  - Core controls (`pc_open_url`, `pc_media_control`, WASAPI `pc_set_volume`, `pc_set_brightness`, `pc_notify`, `pc_lock`, confirmed `pc_power_action`), Start Menu App & Win32 Window Manager (`focus`/`minimize`/`maximize`/`snap_left`/`snap_right`/`close`), **Desktop Screen Vision** (`mss` + password-manager/banking Privacy Shield → Gemini 4 Vision), **Live Hardware Telemetry** (CPU, RAM, NVIDIA GPU temp/load/VRAM), **Windows UI Automation Pilot**, File Search + voice/click-confirmed **PowerShell**, plus Weather, MVG/DB Public Transit, Amazon Alexa, and Home Assistant parity.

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

## Android Highlights (`v2.4.0` · 57 Native Tools)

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
