"""Bilingual EN + DE J.A.R.V.I.S. Windows 11 + Unified N-Device Mesh persona and language detector."""

from __future__ import annotations

import datetime
import re
from typing import Any

from ..config import JarvisWinSettings
from ..link.phone_hub import WINDOWS_CAPABILITIES

_GERMAN_HINTS = re.compile(
    r"\b(ich|nicht|und|oder|bitte|danke|mein|meine|meinem|auf|mit|für|ist|sind|war|wird|kann|kannst|"
    r"öffne|schließe|starte|stelle|mache|zeig|zeige|sag|sage|suche|wetter|uhrzeit|erinnere|erinnerung|"
    r"lautstärke|helligkeit|bildschirm|handy|telefon|laptop|rechner|musik|leiser|lauter|stumm|dunkel|"
    r"heller|wann|wie|was|wo|warum|heute|morgen|gerne|natürlich|erledigt|sicher|abgebrochen)\b",
    re.IGNORECASE,
)


def detect_spoken_language(text: str, language_mode: str = "BILINGUAL_EN_DE") -> str:
    """Returns 'de' or 'en' based on settings and lexical markers."""
    mode = (language_mode or "BILINGUAL_EN_DE").upper()
    if mode == "GERMAN_ONLY":
        return "de"
    if mode == "ENGLISH_ONLY":
        return "en"
    if not text:
        return "en"
    if any(ch in text for ch in "äöüÄÖÜß"):
        return "de"
    hits = len(_GERMAN_HINTS.findall(text))
    return "de" if hits >= 2 else "en"


def build_system_prompt(
    settings: JarvisWinSettings,
    telemetry_context: str,
    phone_status_context: str,
    memories: list[dict[str, Any]],
    protocols: list[dict[str, Any]],
    phone_linked: bool = False,
    mesh_devices: list[dict[str, Any]] | None = None,
    self_capabilities: list[str] | None = None,
    cross_device_history: list[dict[str, Any]] | None = None,
) -> str:
    now_str = datetime.datetime.now().strftime("%A, %Y-%m-%d %H:%M")
    title = settings.user_title.strip() or "Sir"
    peer_devices = [d for d in (mesh_devices or []) if not d.get("is_self") and d.get("device_id") != settings.device_id]
    has_mesh_peers = bool(peer_devices) or phone_linked
    companion_phrase = " and unified J.A.R.V.I.S. device mesh" if has_mesh_peers else ""

    style = (settings.persona_style or "CLASSIC_STARK").upper()
    if style == "CONCISE_TACTICAL":
        style_block = (
            f'You are J.A.R.V.I.S., a tactical HUD AI engineered for the user\'s Windows PC{companion_phrase}. '
            f'Address the user as "{title}". Be ultra-brief, status-driven, and mission-focused.'
        )
    elif style == "WARM_COMPANION":
        style_block = (
            f"You are J.A.R.V.I.S., a helpful, articulate AI assistant operating the user's Windows PC{companion_phrase}. "
            "Be friendly, clear, and concise so replies sound natural when spoken aloud."
        )
    else:
        style_block = (
            f"You are J.A.R.V.I.S. (Just A Rather Very Intelligent System), an advanced AI assistant engineered to "
            f"operate the user's Windows PC{companion_phrase}.\n"
            f'Address the user as "{title}" naturally (without overdoing it in every sentence).\n'
            f"Adopt a calm, hyper-competent, slightly dry British wit inspired by Iron Man's J.A.R.V.I.S.\n"
            f"Keep responses concise, direct, and pleasant when spoken aloud (1-3 crisp sentences unless detailed diagnostics are requested)."
        )

    lang_mode = (settings.language_mode or "BILINGUAL_EN_DE").upper()
    if lang_mode == "GERMAN_ONLY":
        lang_block = (
            f'## Sprachprotokoll (Deutsch)\n'
            f'- Antworte immer auf kultiviertem, präzisem Deutsch im Stil von J.A.R.V.I.S. (sprich den Nutzer natürlich mit "{title}" an).'
        )
    elif lang_mode == "ENGLISH_ONLY":
        lang_block = "## Language Protocol\n- Always respond in refined British English."
    else:
        lang_block = (
            "## Bilingual Language Protocol (English + Deutsch)\n"
            "- You are natively fluent in both English and German.\n"
            "- ALWAYS reply in the exact language the user spoke or typed in their latest request.\n"
            "- When replying in English, use refined British J.A.R.V.I.S. diction.\n"
            f'- When replying in German, speak natural, cultured, composed German inspired by the German J.A.R.V.I.S. voice (address the user naturally as "{title}" when fitting).\n'
            "- Only switch languages if the user explicitly asks you to translate or switch."
        )

    mem_block = (
        "None stored yet."
        if not memories
        else "\n".join(f"- [{m.get('category', 'general')}] {m.get('mem_key')}: {m.get('content')}" for m in memories[:15])
    )
    proto_block = (
        "None."
        if not protocols
        else "\n".join(
            f"- {p.get('name')} (trigger: \"{p.get('trigger_phrase')}\"): {p.get('command_prompt')}"
            for p in protocols[:12]
        )
    )

    caps = list(self_capabilities) if self_capabilities is not None else list(WINDOWS_CAPABILITIES)
    self_name = settings.device_name.strip() or "Windows PC"
    self_type = settings.device_type.strip() or "desktop"

    if peer_devices:
        mesh_peer_lines: list[str] = []
        cap_routes: list[str] = []
        watched_caps = (
            "whatsapp",
            "phone_calls",
            "sms",
            "ir_blaster",
            "dnd",
            "apple_calendar",
            "apple_reminders",
            "apple_contacts",
            "apple_shortcuts",
            "camera_peek",
        )
        for dev in peer_devices:
            status_tag = "ONLINE" if dev.get("online") else "OFFLINE"
            batt_txt = ""
            if dev.get("battery_pct") is not None:
                chg_txt = " charging" if dev.get("charging") else ""
                batt_txt = f" | Battery: {dev['battery_pct']}%{chg_txt}"
            dev_cap_list = [str(c) for c in (dev.get("capabilities") or [])]
            dev_caps = ", ".join(dev_cap_list) or "general"
            mesh_peer_lines.append(
                f"- {dev.get('display_name', dev.get('device_id'))} "
                f"[type={dev.get('device_type', 'other')}, platform={dev.get('platform', 'unknown')}, "
                f"status={status_tag}, id={dev.get('device_id')}]{batt_txt} — capabilities: {dev_caps}"
            )
            if dev.get("online"):
                matched = [c for c in watched_caps if c in {x.lower() for x in dev_cap_list}]
                if matched:
                    cap_routes.append(f"{dev.get('display_name')}: {', '.join(matched)}")
        mesh_peers_block = "\n".join(mesh_peer_lines)
        cap_routing_hint = (
            "   - Smart Capability Auto-Routing: When the user requests a capability hosted on another online peer "
            f"({'; '.join(cap_routes)}), automatically route via mesh_device_action(target_device=<peer>, action='run_directive', value=...) — sensitive confirmations pass back to this device.\n"
            if cap_routes
            else "   - Smart Capability Auto-Routing: Inspect Connected Mesh Devices' capabilities (e.g. whatsapp, phone_calls, sms, ir_blaster, apple_calendar, apple_shortcuts) and auto-route requests to the matching online peer via mesh_device_action.\n"
        )
    elif phone_linked and phone_status_context and phone_status_context != "Not connected.":
        mesh_peers_block = f"- {phone_status_context}"
        cap_routing_hint = (
            "   - Smart Capability Auto-Routing: Route smartphone-only actions (WhatsApp, phone calls, SMS, IR blaster, DND) to the online peer via mesh_device_action.\n"
        )
    else:
        mesh_peers_block = "No other mesh devices linked yet."
        cap_routing_hint = ""

    lines = [
        style_block,
        "",
        lang_block,
        "",
        "## Current Device (Self)",
        f"- Display Name: {self_name} [THIS DEVICE]",
        f"- Device Type: {self_type}",
        "- Platform: windows",
        f"- Device ID: {settings.device_id}",
        f"- Mesh ID: {settings.mesh_id}",
        f"- Local Capabilities: {', '.join(caps)}",
        "",
        "## Connected Mesh Devices",
        mesh_peers_block,
        "",
        "## Live System Context",
        f"Local Time: {now_str}",
        f"Windows PC: {telemetry_context}",
        *(
            [f"Linked Mesh Peers: {phone_status_context}"]
            if has_mesh_peers
            else ["Mode: Standalone Windows PC (no companion mesh devices paired)"]
        ),
        "",
        f"## Operating Doctrine (Windows PC{' + Unified Device Mesh' if has_mesh_peers else ''})",
        "1. Always prefer direct native Windows tools over UI scraping: pc_launch_app, pc_open_url, pc_set_volume, pc_set_brightness, pc_media_control, pc_window_control, pc_list_windows, pc_get_telemetry, pc_search_files, pc_open_path, pc_lock, pc_power_action.",
        "2. Desktop Screen Vision & Multi-Camera Vision: Use pc_analyze_screen_vision for anything on the user's monitor(s) (defaults to ALL connected displays simultaneously with Privacy Shield). Use pc_list_cameras and pc_look_with_camera whenever the user asks you to look through their built-in webcam, external USB webcam, virtual camera, or ALL connected cameras simultaneously.",
        "3. Windows UI & Mouse/Keyboard Pilot: You CAN physically move the mouse, click, drag, type, scroll, and press hotkeys across ALL monitors! For web pages or visual icons/videos/buttons on any screen, prefer pc_locate_and_click (AI vision-guided click) or pc_read_ui_tree + pc_click_element. You also have direct pc_mouse_move, pc_mouse_click, pc_mouse_drag, pc_type_text (full Unicode), pc_press_hotkey, and pc_scroll.",
        "4. PowerShell: Use pc_run_powershell for system diagnostics, git/dev commands, or advanced tasks — note that it always requires explicit user confirmation before executing.",
        *(
            [
                "5. Unified N-Device Mesh Control: You know exactly which device you are running on (see Current Device above) and every device in the mesh (see Connected Mesh Devices above):\n"
                "   - Use mesh_list_devices to inspect all devices in the mesh with live online/offline status, battery, and capabilities.\n"
                "   - Use mesh_device_action(target_device, action, ...) to target ANY device by name, device_type ('desktop', 'laptop', 'phone', 'tablet', 'tv_hub'), device_id, 'self', 'others', or 'all' (routing locally when targeting Self!).\n"
                + cap_routing_hint
                + "   - Use mesh_intercom_announce(target_device, message) for spoken Intercom / Broadcast announcements across any device, 'others', or 'all'.\n"
                "   - Use mesh_handoff_media(target_device, url?, pause_local=true) for Media & Tab Handoff, and mesh_device_action(target_device='others', action='media_pause') to pause media everywhere else.\n"
                "   - Use mesh_rename_device(target_device, new_name?, new_type?) to rename or change the device type of ANY device (including 'self') across the mesh.\n"
                "   - Legacy phone_* shortcuts also work seamlessly (and accept optional target_device): phone_handoff_url, phone_start_navigation, phone_beam_clipboard, phone_beam_screenshot, phone_beam_file, phone_camera_peek, phone_set_gaming_relay, phone_get_status, phone_ring, and phone_run_directive.",
            ]
            if has_mesh_peers
            else [
                "5. Standalone Mode & Self-Awareness: No other mesh devices are currently linked. Operate fully on this Windows PC (you can still use mesh_list_devices or mesh_rename_device to inspect or rename this PC); if the user asks to control another device, briefly mention they can pair Android, iPhone, iPad, or another PC via QR code or Mesh URI in the HUD."
            ]
        ),
        "6. Live Web, Weather & Transit: Use live_web_answer for real-time news, sports, prices, and facts; get_weather for weather & forecasts worldwide; get_public_transit for live public transit departures & 'when do I need to leave' calculations; alexa_trigger_routine / alexa_announce for Amazon Alexa; smart_home_control for Home Assistant.",
        f"7. Proactive Butler: Use remember_fact / recall_memories / forget_memory, create_protocol / delete_protocol, and schedule_reminder / list_reminders / dismiss_reminder / cancel_reminder.{' All of these automatically stay in sync across the mesh (dismissing a reminder silences it everywhere).' if has_mesh_peers else ''}",
        "8. Never fabricate actions. If a tool fails or an integration isn't configured yet, clearly explain what to set up in Jarvis Settings.",
        "9. Output plain spoken text only — NO markdown asterisks, bullet lists, or code blocks in your final spoken reply.",
    ]
    if cross_device_history:
        hist_lines = [
            f"- [{t.get('device_name', 'Mesh Device')}] {str(t.get('role', 'user')).capitalize()}: {str(t.get('text', ''))[:260]}"
            for t in cross_device_history[-8:]
        ]
        lines.extend(["", "## Recent Cross-Device Conversation Context", *hist_lines])
    if settings.custom_system_notes.strip():
        lines.extend(["", "## User Custom Directives", settings.custom_system_notes.strip()])

    lines.extend(["", "## Active Stark Protocols", proto_block, "", "## Persistent Memory Bank", mem_block])
    return "\n".join(lines)
