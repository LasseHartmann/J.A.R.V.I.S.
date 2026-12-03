# J.A.R.V.I.S. — Universal Android & Windows AI Assistant

[![Download Latest Release](https://img.shields.io/github/v/release/LasseHartmann/Jarvis-on-Android?label=Download%20Latest%20Release&style=for-the-badge&color=F0B44C)](https://github.com/LasseHartmann/Jarvis-on-Android/releases/latest)
[![Build & Release](https://github.com/LasseHartmann/Jarvis-on-Android/actions/workflows/release.yml/badge.svg)](https://github.com/LasseHartmann/Jarvis-on-Android/actions/workflows/release.yml)

A minimalist, voice-controlled **Android 12+** and **Windows 10/11** AI assistant inspired by J.A.R.V.I.S.  
**Both apps run 100% standalone on any Android device or any Windows PC** — and optionally link together over local Wi-Fi or Tailscale for instant two-way handoff, real-time sync, and cross-device control.

---

## J.A.R.V.I.S. for Windows (`v4.0.0` · Windows 10 & 11)

Lives in [`windows-app/`](windows-app/). Works completely **standalone** on any Windows desktop or laptop (NVIDIA, AMD Radeon, Intel Arc/Integrated GPUs; 1, 2, or 3+ monitors with Per-Monitor DPI Awareness v2; 0, 1, or N cameras):

- **Floating Transparent 3D Fibonacci Orb + System Tray**: Smooth neural particle orb summoned by local wake word or an optional global hotkey (**OFF by default**, toggleable in Settings; live captions also **OFF by default**), pure-black HUD & Settings window, and optional minimized login autostart.
- **0 MB GPU VRAM Overhead**: `openWakeWord` (4 selectable wake phrases), **NVIDIA NeMo SpeakerNet** Voiceprint Lock, instant bilingual **"Cancel / Stop / Abbrechen"** voice kill-switch, and multi-camera capture run strictly on CPU — leaving 100% of your GPU VRAM free.
- **53 Native Windows, Vision, Multi-Camera, Mouse/UI Pilot & Optional Relay Tools**:
  - Core controls (`pc_open_url`, `pc_media_control`, WASAPI `pc_set_volume`, `pc_set_brightness`, `pc_notify`, `pc_lock`, confirmed `pc_power_action`), Start Menu App & Win32 Window Manager, **Multi-Monitor Screen Vision** (captures all displays simultaneously with Privacy Shield), **Multi-Camera Vision** (`pc_list_cameras`, `pc_look_with_camera` across all integrated/USB/virtual cameras), **AI Vision-Guided Mouse & Keyboard Pilot** (`pc_locate_and_click`, drag, scroll, Unicode typing, deep UIA), **Universal Hardware Telemetry** (CPU, RAM, NVIDIA/AMD/Intel GPU, laptop battery or desktop AC power), File Search + confirmed **PowerShell**, Worldwide Weather & Public Transit, Amazon Alexa, and Home Assistant.
- **Optional Bidirectional Android Companion Link**:
  - **1-Scan QR Pairing & AES-256-GCM Bootstrap**: Scan the QR code from Jarvis on Android over **mDNS (`_jarvis-link._tcp.local.`)** + WebSocket (`/ws/phone`) — or skip pairing entirely to use Windows standalone (and unlink anytime).
  - **Smart `<65 ms` Dual-Device Wake Arbitration**, **Instant Tab & Route Handoff**, **Bidirectional Remote Confirmation Passthrough**, **On-Demand Clipboard / Screenshot / File Beam**, **Remote Camera Peek**, **Coordinated Protocols & Opt-In Gaming Mode Toast Relay**, **Cross-Device Cancel Kill-Switch**, and **Real-Time CRDT Sync**.

### Run or Build J.A.R.V.I.S. for Windows
```powershell
# Launch in dev mode (auto-creates Python 3.11 venv + launches Electron HUD & Tray)
.\windows-app\scripts\dev.ps1

# Optional: open Windows Defender Firewall if using the optional Android Link (TCP 8765 + mDNS UDP 5353)
.\windows-app\scripts\add_firewall_rule.ps1

# Build standalone Portable .exe + NSIS Installer (.exe)
.\windows-app\scripts\build_windows.ps1
```

---

## J.A.R.V.I.S. for Android (`v4.0.0` · Android 12+ · Universal Multi-ABI)

Works completely **standalone** on any Android 12+ phone or tablet (`arm64-v8a`, `armeabi-v7a`, `x86_64`) — including Google Pixel, Samsung Galaxy, OnePlus, Motorola, Nothing, Sony, Xiaomi, and tablets:

- **Minimalist 3D Neural Wake Overlay, Custom Wake Words & Voiceprint Lock**:
  - Switch between **4 local on-device openWakeWord ONNX wake phrases**: **"Hey Jarvis"**, **"Jarvis"**, **"Hey Friday"**, or **"Computer"** (zero cloud audio), or hold the **Power Button** as your Default Digital Assistant.
  - **Voiceprint Lock (Speaker Verification)**: On-device **NVIDIA NeMo SpeakerNet ONNX** biometric verification (Keystore-encrypted 3-sample enrollment).
  - **Instant Voice Cancel Kill-Switch**, **Minimalist Pure-Black Home Screen Widget**, and off-by-default **Show live text** toggle.
- **Ultra-Low-Latency Streaming Bilingual Voice (English + Deutsch)**:
  - Real-time SSE streaming from **Gemini 4** (or OpenAI / local Ollama / Offline Reflex Core) directly into pipelined **Gemini 3.8 Flash Lite TTS** (`Charon`, `Orus`, `Enceladus`) with stateful click-free **Stark Helmet Intercom Audio DSP**.
- **Adaptive Native, Vision, Transit, Media & Ecosystem Tools**:
  - **Multimodal Vision**: Screen Vision (`analyze_screen_vision` with banking/password shield) & headless rear/front camera peek (`look_with_camera`).
  - **Live Web, Public Transit, GPS & Weather**: Google Search Grounding (`live_web_answer`), global live public transit (`get_public_transit` + automatic departure reminders), Open-Meteo weather (`get_weather`).
  - **Direct Navigation, Messaging & Spotify Connect**: Google Maps (`navigate_to`), WhatsApp (`send_whatsapp`), Spotify/YouTube Music/YouTube playback (`play_music`), and automatic **Spotify Connect device switching** (`switch_spotify_device`).
  - **Dynamic Hardware & Optional Integrations**: Automatically enables IR remote control (`control_ir_device`) on devices with a hardware IR emitter, adapts background permission shortcuts to your device manufacturer, and supports **Amazon Alexa**, **Home Assistant**, and the optional **J.A.R.V.I.S. for Windows** link.

### Install on Android (No Android Studio Needed)

#### Option 1: Direct 1-Tap Install on Your Device
1. Open **[Releases → Latest](https://github.com/LasseHartmann/Jarvis-on-Android/releases/latest)** on your Android device and tap **`Jarvis.apk`**.
2. Install the APK. *(On Android 13–15, if Accessibility/Notifications are restricted for sideloaded apps, open **Settings → Apps → J.A.R.V.I.S. → `⋮` top-right → Allow restricted settings**.)*
3. **Optional auto-updates**: Paste `https://github.com/LasseHartmann/Jarvis-on-Android` into **[Obtainium](https://github.com/ImranR98/Obtainium)** for one-tap updates.

#### Option 2: 1-Line PowerShell ADB Install *(Any Android Device)*
Installs directly from GitHub Releases over USB/Wireless ADB without cloning the repo or installing Android Studio:
```powershell
irm https://raw.githubusercontent.com/LasseHartmann/Jarvis-on-Android/main/scripts/install_from_github.ps1 | iex
```
*(Requires `adb` — install once via `winget install Google.PlatformTools`. Enable **USB debugging** in Developer Options.)*

#### Option 3: Build Android from Source
```powershell
.\gradlew.bat testDebugUnitTest assembleDebug
.\scripts\install_android.ps1 -SkipBuild
```

---

## Security & Privacy

- **Zero bundled keys or device specifics**: No API keys, tokens, LAN IPs, personal hostnames, or device-specific hardcoding are shipped in this repository.
- **Hardware / OS-backed encryption**: Android stores secrets in **Android Keystore (`AES/GCM/NoPadding`)** excluded from cloud backups; Windows encrypts all secrets via **Windows DPAPI (`CryptProtectData`)**.
- **Privacy Shields**: Both Android Accessibility and Windows Screen Vision / UIA automatically redact password fields and block password managers & banking windows before visual/UI context ever leaves the device.

---

*Unofficial personal open-source project inspired by J.A.R.V.I.S. Not affiliated with or endorsed by Marvel or Disney.*
