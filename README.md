# J.A.R.V.I.S. — Just A Really Versatile Intelligent System (`v5.1.0`)

[![Download Latest Release](https://img.shields.io/github/v/release/LasseHartmann/J.A.R.V.I.S.?label=Download%20Latest%20Release&style=for-the-badge&color=F0B44C)](https://github.com/LasseHartmann/J.A.R.V.I.S./releases/latest)
[![Build & Release](https://github.com/LasseHartmann/J.A.R.V.I.S./actions/workflows/release.yml/badge.svg)](https://github.com/LasseHartmann/J.A.R.V.I.S./actions/workflows/release.yml)

**J.A.R.V.I.S.** (*Just A Really Versatile Intelligent System*) is a minimalist, voice-controlled **Android 12+**, **iOS/iPadOS 17+**, and **Windows 10/11** AI assistant.  
**Every app runs 100% standalone on any compatible device** — and seamlessly joins a **Unified N-Device Mesh** across as many Windows desktops/laptops, Android phones/tablets, and iPhones/iPads as you own.

---

## What's New in `v5.1.0`

- **Upgraded Bilingual English + German Engine**:
  - **Zero-Latency `[DE]` / `[EN]` Routing**: Prepends a silent language tag at token 0 (invisibly stripped before TTS and captions, even during partial streaming chunks) backed by a unified weighted EN/DE detector and bilingual tool-turn lock — so even 1-word German replies route cleanly to cultured *Hochdeutsch* Gemini 3.8 Neural TTS without flipping back to English.
  - **`<50 ms` Local EN/DE Reflexes (Tier 0, Offline)**: Everyday controls (*volume up/down, mute, pause/resume/next media, current time, battery status, lock PC, flashlight*) execute instantaneously on all 3 platforms in the exact spoken language with zero cloud round-trip.
- **Faster Models & Automatic Tier 2 Escalation (`Gemini 4 Neon`)**:
  - Added **`Gemini 3.5 Flash-Lite`** (*Fastest*) and **`Gemini 3.1 Flash-Lite`** alongside `Gemini 4 Hydrogen`, `Argon`, `Neon`, and `Carbon`, with mesh-synced **`thinkingLevel`** (`MINIMAL` Turbo default, `LOW`, `MEDIUM`).
  - **Automatic Tier 2 Escalation (`deep_think_specialist`)**: Automatically routes complex coding/debugging, multi-step planning, deep reasoning, and detailed visual analysis to **`Gemini 4 Neon`** (`thinkingLevel: MEDIUM`) while keeping everyday voice turns ultra-fast.
  - **1-Tap Groq & Cerebras Presets**: Instant pre-fill for `Groq` (`llama-3.3-70b-versatile`) and `Cerebras` (`llama-3.3-70b`) inside OpenAI-Compatible settings.
- **Cross-Platform "About J.A.R.V.I.S." Menu & Live GitHub Update Checker**:
  - Built into Settings across Windows, Android, and iOS/iPadOS with live system diagnostics (version, build, device identity, mesh state, active AI model, thinking speed, auto-escalation, voice engine, registered tools) and a **Check for Updates** button querying `LasseHartmann/J.A.R.V.I.S.` releases directly.

---

## Unified N-Device Mesh (`v5.1.0` · Unlimited Devices)

- **Unlimited Connected Devices & PC-Less Mobile Mesh**: Connect any number of Windows PCs, Android devices, and iPads/iPhones over loop-free `/ws/mesh` + mDNS (`_jarvis-mesh._tcp.`) with automatic **LAN → Tailscale/VPN roaming**. Android includes an embedded LAN Mesh Host so phones and tablets stay directly connected even when all Windows PCs are off.
- **Setup From Any Device & Edit Any Device**: Generate a `jarvis-mesh://v2` QR code from **Windows, Android, OR iOS/iPadOS** to onboard new devices in 2 seconds with E2E AES-256-GCM encrypted Global Settings sync (API keys, voice, persona, theme, smart home). Edit any device's **custom name**, **device type** (`Desktop`, `Laptop`, `Phone`, `Tablet`, `TV / Hub`, `Other`), and **per-device toggles** from *any* device (syncs automatically even if offline).
- **Self-Awareness & Full Topology Awareness**: Every device knows its own identity, type, and capabilities plus every other device in the mesh — enabling natural commands like *"Rename this tablet to Study iPad"*, *"Open this YouTube video on my Desk PC"*, or *"Pause media on all other devices"*.
- **12 Built-In Interconnectivity Features**:
  1. **Smart Capability Auto-Routing** (e.g. route WhatsApp/IR/SMS from iPad to Android, or PowerShell/Screen Vision to Windows)
  2. **N-Way `<65 ms` Smart Wake Arbitration** across arbitrary devices
  3. **Global Instant Cancel ("Cancel Everywhere")**
  4. **Universal Stark Drop** (files up to 25 MB, screenshots, clipboard & browser tabs between any pair of devices)
  5. **Mesh-Wide Coordinated Protocols** (*Focus Protocol*, *Study Mode*, *Gaming Mode*, *Bedtime*, *Leaving Home*, *Morning Briefing*)
  6. **Unified Reminders With Dismiss-Everywhere**
  7. **Conversation Continuity ("Follow Me")** (encrypted rolling 8-turn context sync)
  8. **Cross-Device Media & Tab Handoff** (`mesh_handoff_media` & `media_pause` on `"others"`)
  9. **Universal Multi-Device Vision & Camera Peek** (with Privacy Shield & live target privacy indicator)
  10. **Intercom / Broadcast Across Devices** (`mesh_intercom_announce` via Gemini Neural TTS)
  11. **Opt-In Live Clipboard Auto-Sync** (**OFF by default**, loop-guarded by SHA-256 & Privacy Shielded)
  12. **Seamless LAN + Tailscale Roaming**

---

## J.A.R.V.I.S. for Windows (`v5.1.0` · Windows 10 & 11)

Lives in [`windows-app/`](windows-app/). Works completely **standalone** on any Windows desktop or laptop (NVIDIA, AMD Radeon, Intel Arc/Integrated GPUs; 1, 2, or 3+ monitors with Per-Monitor DPI Awareness v2; 0, 1, or N cameras):

- **Floating Transparent 3D Fibonacci Orb + System Tray**: Smooth neural particle orb summoned by local wake word or an optional global hotkey (**OFF by default**, toggleable in Settings; live captions also **OFF by default**), pure-black HUD & Settings window, and optional minimized login autostart.
- **0 MB GPU VRAM Overhead**: `openWakeWord` (4 selectable wake phrases), **NVIDIA NeMo SpeakerNet** Voiceprint Lock, instant bilingual **"Cancel / Stop / Abbrechen"** voice kill-switch, and multi-camera capture run strictly on CPU — leaving 100% of your GPU VRAM free.
- **53 Native Windows, Vision, Multi-Camera, Mouse/UI Pilot & Optional Relay Tools**:
  - Core controls (`pc_open_url`, `pc_media_control`, WASAPI `pc_set_volume`, `pc_set_brightness`, `pc_notify`, `pc_lock`, confirmed `pc_power_action`), Start Menu App & Win32 Window Manager, **Multi-Monitor Screen Vision** (captures all displays simultaneously with Privacy Shield), **Multi-Camera Vision** (`pc_list_cameras`, `pc_look_with_camera` across all integrated/USB/virtual cameras), **AI Vision-Guided Mouse & Keyboard Pilot** (`pc_locate_and_click`, drag, scroll, Unicode typing, deep UIA), **Universal Hardware Telemetry** (CPU, RAM, NVIDIA/AMD/Intel GPU, laptop battery or desktop AC power), File Search + confirmed **PowerShell**, Worldwide Weather & Public Transit, Amazon Alexa, and Home Assistant.
- **Optional Multi-Companion Link (Android + iPad/iPhone Simultaneously)**:
  - **1-Scan Bidirectional QR Pairing & AES-256-GCM Bootstrap**: Scan the QR code from Jarvis on Android or iOS/iPadOS over **mDNS (`_jarvis-link._tcp.local.`)** + WebSocket (`/ws/phone`) — fresh companion devices automatically receive your encrypted keys, theme, and CRDT memories! Or skip pairing completely to use Windows standalone (and unlink anytime).
  - **Smart `<65 ms` Multi-Device Wake Arbitration**, **Instant Tab & Route Handoff**, **Bidirectional Remote Confirmation Passthrough**, **On-Demand Clipboard / Screenshot / File Beam**, **Remote Camera Peek**, **Coordinated Protocols & Opt-In Gaming Mode Toast Relay**, **Cross-Device Cancel Kill-Switch**, and **Real-Time Multi-Device CRDT Sync**.

### Run or Build J.A.R.V.I.S. for Windows
```powershell
# Launch in dev mode (auto-creates Python 3.11 venv + launches Electron HUD & Tray)
.\windows-app\scripts\dev.ps1

# Optional: open Windows Defender Firewall if using the optional Companion Link (TCP 8765 + mDNS UDP 5353)
.\windows-app\scripts\add_firewall_rule.ps1

# Build standalone Portable .exe + NSIS Installer (.exe)
.\windows-app\scripts\build_windows.ps1
```

---

## J.A.R.V.I.S. for iOS & iPadOS (`v5.1.0` · iOS/iPadOS 17+ · Native SwiftUI)

Lives in [`ios-app/`](ios-app/). Compiled natively on GitHub Actions (`macos-latest`) into a zero-dependency **universal iPad & iPhone `.ipa`** with a single App ID for effortless free sideloading — works **100% standalone** OR linked to **J.A.R.V.I.S. for Windows** (even simultaneously alongside Android!):

- **Adaptive iPad & iPhone 3D Fibonacci Orb UI**: Full-screen, **Split View**, and **Stage Manager** adaptive layout (60–120 Hz ProMotion `TimelineView`), pure-black Stark HUD with **5 themes**, **off-by-default live captions**, one-tap **Cancel** pill, and **PhotosPicker** / **Open-In** image vision.
- **Ultra-Low-Latency Bilingual Voice, Stark DSP & Instant Cancel**:
  - Streams **Gemini 3.5 Flash-Lite** / **Gemini 4** (`thinkingLevel: MINIMAL`) with zero-latency `[DE]`/`[EN]` routing, `<50 ms` local EN/DE reflexes, and automatic **`Gemini 4 Neon`** (`deep_think_specialist`) escalation directly into **Gemini 3.8 Flash Lite TTS** (`Charon`, `Orus`, `Enceladus`) with stateful **Stark Helmet Intercom Audio DSP** (plus offline `AVSpeechSynthesizer` fallback), foreground on-device `SFSpeechRecognizer` wake phrases & instant bilingual **"Cancel / Stop / Abbrechen"** kill-switch.
- **Native Apple Ecosystem, AppIntents & ~33 Tools**:
  - **Apple AppIntents & Shortcuts**: Summon from **Siri** (*"Hey Siri, Summon Jarvis"* / *"Ask Jarvis"*), **Control Center**, **Lock Screen**, **Action Button**, or a 2-action **Take Screenshot → Analyze Image with Jarvis** Apple Shortcut! Also invokes any custom Apple Shortcut (`run_apple_shortcut`).
  - **Native Apple & Cloud Tools**: Apple Calendar (`EventKit`), Apple Reminders, Apple Contacts, Apple/Google Maps navigation, Apple Music / Spotify / YouTube deep links, Camera Vision (`look_with_camera` front/rear), Clipboard, Device Telemetry, Live Web Grounding, Open-Meteo Weather, Global Public Transit, Home Assistant, Amazon Alexa, and Local CRDT Memories/Protocols/Reminders.
  - **Optional Windows PC Link**: 1-Scan QR pairing (**auto-imports encrypted Gemini/smart-home keys & memories from Windows!**), Bonjour mDNS auto-discovery, full remote PC control (`pc_bridge_action`), inbound file/photo/clipboard/URL/camera-peek beam, and cross-device Cancel kill-switch.

### Install on iPad / iPhone for Free (No Mac Required)
1. Download **`Jarvis-iOS.ipa`** from **[Releases → Latest](https://github.com/LasseHartmann/J.A.R.V.I.S./releases/latest)** on your iPad or iPhone.
2. Install using **[SideStore](https://sidestore.io)** *(recommended — auto-refreshes the 7-day free Apple ID signature directly on your iPad over Wi-Fi without needing a PC)* or **[AltStore](https://altstore.io)** *(refreshes automatically when your Windows PC is on the same Wi-Fi)*.
3. Open **J.A.R.V.I.S.**:
   - **Linked setup (2 seconds)**: Open **Settings → Scan Windows QR** to pair with J.A.R.V.I.S. for Windows and automatically import your encrypted Gemini API key & synced memories!
   - **Standalone setup**: Open **Settings** and paste your Gemini API key (stored securely in the **iOS Keychain**).
4. *(Optional)* Create a 2-step **Apple Shortcut** (`Take Screenshot` → `Analyze Image with J.A.R.V.I.S.`) and pin it to **Control Center** or **Back Tap** for 1-tap Screen Vision anywhere on iPadOS/iOS!

---

## J.A.R.V.I.S. for Android (`v5.1.0` · Android 12+ · Universal Multi-ABI)

Works completely **standalone** on any Android 12+ phone or tablet (`arm64-v8a`, `armeabi-v7a`, `x86_64`) — including Google Pixel, Samsung Galaxy, OnePlus, Motorola, Nothing, Sony, Xiaomi, and tablets:

- **Minimalist 3D Neural Wake Overlay, Custom Wake Words & Voiceprint Lock**:
  - Switch between **4 local on-device openWakeWord ONNX wake phrases**: **"Hey Jarvis"**, **"Jarvis"**, **"Hey Friday"**, or **"Computer"** (zero cloud audio), or hold the **Power Button** as your Default Digital Assistant.
  - **Voiceprint Lock (Speaker Verification)**: On-device **NVIDIA NeMo SpeakerNet ONNX** biometric verification (Keystore-encrypted 3-sample enrollment).
  - **Instant Voice Cancel Kill-Switch**, **Minimalist Pure-Black Home Screen Widget**, and off-by-default **Show live text** toggle.
- **Ultra-Low-Latency Streaming Bilingual Voice (English + Deutsch)**:
  - Real-time SSE streaming from **Gemini 3.5 Flash-Lite** / **Gemini 4** (`thinkingLevel: MINIMAL` + automatic **`Gemini 4 Neon`** `deep_think_specialist` escalation, or OpenAI / Groq / Cerebras / local Ollama) with zero-latency `[DE]`/`[EN]` routing and `<50 ms` offline EN/DE reflexes, pipelined directly into **Gemini 3.8 Flash Lite TTS** (`Charon`, `Orus`, `Enceladus`) with stateful click-free **Stark Helmet Intercom Audio DSP**.
- **Adaptive Native, Vision, Transit, Media & Ecosystem Tools**:
  - **Multimodal Vision**: Screen Vision (`analyze_screen_vision` with banking/password shield) & headless rear/front camera peek (`look_with_camera`).
  - **Live Web, Public Transit, GPS & Weather**: Google Search Grounding (`live_web_answer`), global live public transit (`get_public_transit` + automatic departure reminders), Open-Meteo weather (`get_weather`).
  - **Direct Navigation, Messaging & Spotify Connect**: Google Maps (`navigate_to`), WhatsApp (`send_whatsapp`), Spotify/YouTube Music/YouTube playback (`play_music`), and automatic **Spotify Connect device switching** (`switch_spotify_device`).
  - **Dynamic Hardware & Optional Integrations**: Automatically enables IR remote control (`control_ir_device`) on devices with a hardware IR emitter, adapts background permission shortcuts to your device manufacturer, and supports **Amazon Alexa**, **Home Assistant**, and the optional **J.A.R.V.I.S. for Windows** link.

### Install on Android (No Android Studio Needed)

#### Option 1: Direct 1-Tap Install on Your Device
1. Open **[Releases → Latest](https://github.com/LasseHartmann/J.A.R.V.I.S./releases/latest)** on your Android device and tap **`Jarvis.apk`**.
2. Install the APK. *(On Android 13–15, if Accessibility/Notifications are restricted for sideloaded apps, open **Settings → Apps → J.A.R.V.I.S. → `⋮` top-right → Allow restricted settings**.)*
3. **Optional auto-updates**: Paste `https://github.com/LasseHartmann/J.A.R.V.I.S.` into **[Obtainium](https://github.com/ImranR98/Obtainium)** for one-tap updates.

#### Option 2: 1-Line PowerShell ADB Install *(Any Android Device)*
Installs directly from GitHub Releases over USB/Wireless ADB without cloning the repo or installing Android Studio:
```powershell
irm https://raw.githubusercontent.com/LasseHartmann/J.A.R.V.I.S./main/scripts/install_from_github.ps1 | iex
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
- **Hardware / OS-backed encryption**: Android stores secrets in **Android Keystore (`AES/GCM/NoPadding`)** excluded from cloud backups; iOS/iPadOS stores secrets in the **iOS Keychain (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`)**; Windows encrypts all secrets via **Windows DPAPI (`CryptProtectData`)**.
- **Privacy Shields**: Both Android Accessibility and Windows Screen Vision / UIA automatically redact password fields and block password managers & banking windows before visual/UI context ever leaves the device.

---

*Unofficial personal open-source project inspired by J.A.R.V.I.S. Not affiliated with or endorsed by Marvel or Disney.*
