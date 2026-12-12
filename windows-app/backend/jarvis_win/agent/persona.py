"""Bilingual EN + DE J.A.R.V.I.S. Windows 11 + Unified N-Device Mesh persona and language detector."""

from __future__ import annotations

import datetime
import re
from typing import Any

from ..config import JarvisWinSettings
from ..link.phone_hub import WINDOWS_CAPABILITIES

_LANG_TAG_RE = re.compile(r"^\s*\[(DE|EN)\][ \t\r\n]*", re.IGNORECASE)
_TOKEN_RE = re.compile(r"[a-zA-ZäöüÄÖÜß]+")

# Balanced differential EN-vs-DE lexicons (shared loanwords like sir/jarvis/spotify/youtube/whatsapp/ipad/ok excluded)
_GERMAN_WORDS: frozenset[str] = frozenset(
    {
        # Pronouns, articles, conjunctions, particles
        "ich", "du", "er", "sie", "es", "wir", "ihr", "mir", "mich", "dir", "dich", "uns", "euch", "ihnen",
        "mein", "meine", "meinen", "meinem", "meiner", "dein", "deine", "deinen", "deinem",
        "sein", "seine", "unser", "unsere", "euer", "eure",
        "der", "die", "das", "den", "dem", "des", "ein", "eine", "einen", "einem", "einer", "eines",
        "und", "oder", "aber", "doch", "denn", "weil", "dass", "wenn", "falls", "obwohl",
        "nicht", "kein", "keine", "keinen", "keinem", "noch", "schon", "auch", "nur", "sehr",
        "viel", "mehr", "wenig", "ganz", "wieder", "immer", "nie", "hier", "dort", "da",
        "jetzt", "gleich", "bald", "danach", "vorher", "bitte", "danke", "gerne", "gern",
        "natürlich", "natuerlich", "selbstverständlich", "selbstverstaendlich",
        # Auxiliaries, modals, common action & Stark confirmation verbs
        "ist", "sind", "waren", "bist", "seid", "sei", "habe", "hast", "haben", "habt", "hatte",
        "kann", "kannst", "können", "koennen", "konnte", "willst", "wollen",
        "möchte", "moechte", "möchten", "soll", "sollte", "muss", "musst", "müssen", "muessen", "darf",
        "wird", "wirst", "werden", "wurde", "würde", "wuerde",
        "geht", "gehen", "gehe", "geh", "kommt", "kommen",
        "mache", "mach", "machen", "gemacht", "stelle", "stell", "stellen", "gestellt",
        "öffne", "oeffne", "öffnen", "geöffnet", "geoeffnet",
        "schließe", "schliesse", "schließen", "geschlossen",
        "starte", "starten", "gestartet", "beende", "beenden", "beendet",
        "stoppe", "stoppen", "gestoppt", "pausiere", "pausieren", "pausiert",
        "spiele", "spiel", "spielen", "abspielen", "fortsetzen", "fortgesetzt",
        "suche", "such", "suchen", "gesucht", "zeige", "zeig", "zeigen",
        "sage", "sag", "sagen", "sende", "senden", "gesendet",
        "schreibe", "schreib", "schreiben", "rufe", "ruf", "anrufen",
        "erinnere", "erinnern", "vergiss", "vergessen",
        "sperre", "sperren", "gesperrt", "entsperren", "schalte", "schalt", "schalten",
        "eingeschaltet", "ausgeschaltet", "aktiviert", "deaktiviert",
        "abgebrochen", "abbrechen", "bestätigen", "bestaetigen", "bestätigt", "bestaetigt",
        "erledigt", "verstanden", "ausgeführt", "ausgefuehrt", "geladen", "läuft", "laeuft",
        "beträgt", "betraegt", "erhöht", "erhoeht", "verringert", "stummgeschaltet",
        # Question words & prepositions
        "wie", "wann", "wo", "wer", "warum", "wieso", "weshalb", "welche", "welcher", "welches",
        "auf", "aus", "mit", "für", "fuer", "von", "vom", "zu", "zum", "zur", "nach",
        "über", "ueber", "unter", "bei", "beim", "im", "am", "ins", "ans", "durch", "gegen",
        "ohne", "um", "vor", "seit", "bis", "zwischen",
        # Short Stark confirmations, greetings, system & everyday nouns
        "ja", "jawohl", "nein", "klar", "alles", "nichts", "etwas", "sofort", "sicher", "bereit", "fertig",
        "gut", "guten", "gute", "guter", "morgen", "abend", "nacht", "hallo", "servus", "moin", "tschüss",
        "heute", "gestern", "übermorgen", "uhr", "uhrzeit", "zeit", "spät", "spaet", "datum",
        "minuten", "minute", "sekunden", "sekunde", "stunden", "stunde", "prozent",
        "lautstärke", "lautstaerke", "lauter", "leiser", "stumm", "lautlos",
        "helligkeit", "heller", "dunkler", "dunkel",
        "musik", "lied", "titel", "nächster", "naechster", "nächstes", "naechstes",
        "weiter", "vorheriger", "vorheriges", "letzter", "zurück", "zurueck",
        "bildschirm", "fenster", "rechner", "handy", "telefon",
        "akku", "akkustand", "batterie", "strom", "netzbetrieb",
        "wetter", "regen", "sonne", "grad",
        "nachricht", "nachrichten", "erinnerung", "erinnerungen", "wecker", "kalender", "termin", "termine",
        "taschenlampe", "licht", "modus", "protokoll", "einstellungen", "zwischenablage",
        "verbindung", "gerät", "geräte", "geraet", "geraete", "meldung", "fehler", "hilfe", "problem",
    }
)

_ENGLISH_WORDS: frozenset[str] = frozenset(
    {
        # Pronouns, articles, conjunctions, prepositions
        "i", "you", "he", "she", "it", "we", "they", "me", "him", "her", "us", "them",
        "my", "your", "his", "our", "their", "the", "a", "an", "this", "that", "these", "those",
        "and", "or", "but", "not", "no", "yes", "please", "thanks", "thank",
        "with", "for", "from", "to", "into", "on", "off", "at", "by", "of", "about",
        "over", "under", "between", "through", "without", "before", "after", "during",
        "here", "there", "now", "then", "always", "never", "very", "much", "more", "less",
        "just", "only", "also", "still", "already", "again", "really", "quite",
        # Auxiliaries, modals, verbs & Stark confirmations
        "is", "are", "were", "am", "be", "been", "being", "have", "has", "had", "do", "does", "did",
        "can", "could", "would", "will", "should", "shall", "must", "may", "might",
        "open", "opened", "launch", "launched", "start", "started", "close", "closed",
        "turn", "turned", "switch", "switched", "set", "make", "made", "put",
        "send", "sent", "text", "write", "call", "dial", "show", "read", "check", "find",
        "search", "tell", "say", "play", "playing", "pause", "paused", "resume", "resumed",
        "skip", "skipped", "stop", "stopped", "go", "going", "come", "lock", "locked", "unlock",
        "scroll", "tap", "click", "type", "take", "mute", "muted", "unmute", "unmuted",
        "confirm", "confirmed", "cancel", "cancelled", "canceled", "abort", "aborted",
        "dismiss", "dismissed", "enable", "enabled", "disable", "disabled", "run", "running",
        "done", "completed", "finished", "executed", "understood", "certainly", "affirmative",
        "ready", "standing", "engaged", "calibrated", "lowered", "raised",
        # Question words, nouns, adjectives
        "what", "how", "when", "where", "who", "why", "which", "whose",
        "next", "previous", "back", "home", "screen", "desktop", "laptop", "phone", "tablet",
        "device", "devices", "window", "windows", "browser", "clipboard", "file", "files", "folder",
        "flashlight", "torch", "volume", "louder", "quieter", "softer", "silent", "vibrate",
        "brightness", "dimmer", "brighter", "disturb", "alarm", "wake", "battery", "charging",
        "power", "diagnostics", "notification", "notifications", "message", "messages",
        "reminder", "reminders", "calendar", "weather", "forecast", "rain", "sunny", "cloudy",
        "degrees", "time", "clock", "date", "today", "tomorrow", "yesterday",
        "minutes", "minute", "seconds", "second", "hours", "hour", "percent",
        "music", "track", "song", "playback", "hello", "hi", "good", "morning", "afternoon",
        "evening", "night", "goodbye", "sorry", "sure", "course", "anything", "else",
        "everything", "nothing", "something", "right", "away", "kitchen", "young",
        "system", "systems", "online", "offline", "active", "nominal", "workstation",
    }
)

_NON_GERMAN_SUFFIX_EXCLUSIONS: frozenset[str] = frozenset(
    {"young", "slung", "flung", "swung", "clung", "stung", "wrung", "strung", "sprung", "kitchen", "lichen", "ashen"}
)

_CLOSING_OUTER_PUNCT = " \t\r\n.!?,;:…—–-\"'“”„()[]"

_CLOSING_FOLLOWUP_RE = re.compile(
    r"(?:^|[\s,;:\-])(?:"
    r"(?:and|also|now|open|play|search|send|turn|und|noch|mach)\s+"
    r"|(?<!\ball\s)set\s+"
    r"|please\s+open\b"
    r"|öffne|oeffne|spiele|suche|stelle|sende|schalte"
    r")",
    re.IGNORECASE,
)

_CLOSING_PHRASES: frozenset[str] = frozenset(
    {
        # English wrap-ups, gratitude & dismissals
        "that's it",
        "thats it",
        "that is it",
        "that's all",
        "thats all",
        "that is all",
        "that will be all",
        "that'll be all",
        "thank you",
        "thanks",
        "thank you very much",
        "thanks a lot",
        "many thanks",
        "i'm good",
        "im good",
        "all good",
        "all set",
        "i'm done",
        "im done",
        "we're done",
        "nothing else",
        "no thanks",
        "no thank you",
        "never mind",
        "nevermind",
        "you can stop",
        "dismiss",
        "standby",
        "go to standby",
        "goodbye",
        "bye",
        "bye bye",
        "see you",
        "good night",
        "goodnight",
        "cheers",
        # German wrap-ups, gratitude & dismissals
        "danke",
        "danke sehr",
        "vielen dank",
        "dankeschön",
        "dankeschoen",
        "das war's",
        "das wars",
        "das ist alles",
        "das reicht",
        "das reicht schon",
        "reicht",
        "reicht schon",
        "fertig",
        "ich bin fertig",
        "alles klar",
        "alles gut",
        "passt",
        "passt schon",
        "nichts weiter",
        "sonst nichts",
        "nein danke",
        "schon gut",
        "egal",
        "vergiss es",
        "tschüss",
        "tschuess",
        "tschau",
        "ciao",
        "auf wiedersehen",
        "bis dann",
        "bis später",
        "bis spaeter",
        "gute nacht",
    }
)

_CLOSING_WRAPPERS: tuple[str, ...] = (
    "hey jarvis",
    "alles klar",
    "all right",
    "alright",
    "jarvis",
    "okay",
    "ok",
)

# Longest-first sequence of all recognizable segments (closing phrases + optional address/filler wrappers)
_CLOSING_ALL_SEGMENTS: tuple[str, ...] = tuple(
    sorted(_CLOSING_PHRASES | set(_CLOSING_WRAPPERS), key=len, reverse=True)
)


def _normalize_closing_text(raw: str) -> str:
    txt = (raw or "").replace("\u2019", "'").replace("\u2018", "'").replace("`", "'")
    txt = txt.strip(_CLOSING_OUTER_PUNCT).lower()
    txt = re.sub(r"\bthats\b", "that's", txt)
    txt = re.sub(r"\bim\b", "i'm", txt)
    txt = re.sub(r"\bwars\b", "war's", txt)
    txt = re.sub(r"\bwere\s+done\b", "we're done", txt)
    txt = re.sub(r"\s+", " ", txt).strip()
    return txt


def is_conversation_ending_phrase(text: str) -> bool:
    """
    Bilingual EN + DE closing-phrase classifier.
    Returns True only for short, standalone wrap-up / gratitude / dismissal utterances
    (<= 7 words, no question mark, no follow-up request markers).
    """
    if not text or not text.strip():
        return False
    if "?" in text:
        return False

    norm = _normalize_closing_text(text)
    if not norm:
        return False

    # Enforce strict <= 7 word cap
    word_tokens = [w for w in re.split(r"[\s,;:!.\-–—]+", norm) if w]
    if not word_tokens or len(word_tokens) > 7:
        return False

    # Reject any follow-up request marker
    if _CLOSING_FOLLOWUP_RE.search(norm):
        return False

    # Flatten internal pause punctuation (commas, semicolons, periods, exclamation marks) to spaces
    flat = re.sub(r"[,;:!.\-–—]+", " ", norm)
    flat = re.sub(r"\s+", " ", flat).strip()
    if not flat:
        return False

    if flat in _CLOSING_PHRASES:
        return True

    # Strip optional leading/trailing address & acknowledgement wrappers
    trimmed = flat
    changed = True
    while changed and trimmed:
        if trimmed in _CLOSING_PHRASES:
            return True
        changed = False
        for w in _CLOSING_WRAPPERS:
            if trimmed == w:
                trimmed = ""
                changed = True
                break
            if trimmed.startswith(w + " "):
                trimmed = trimmed[len(w) + 1 :].strip()
                changed = True
                break
            if trimmed.endswith(" " + w):
                trimmed = trimmed[: -(len(w) + 1)].strip()
                changed = True
                break

    if trimmed in _CLOSING_PHRASES:
        return True

    # Allow natural combinations of 2+ closing phrases + wrappers (e.g. "thanks, i'm good", "alles klar, danke jarvis")
    rem = flat
    matched_closing = False
    while rem:
        progressed = False
        for seg in _CLOSING_ALL_SEGMENTS:
            if rem == seg or rem.startswith(seg + " "):
                if seg in _CLOSING_PHRASES:
                    matched_closing = True
                rem = rem[len(seg) :].strip()
                progressed = True
                break
        if not progressed:
            # Allow a leading 'no' / 'nein' before a closing phrase (e.g. "no, that's all")
            if not matched_closing and (rem.startswith("no ") or rem.startswith("nein ")):
                rem = rem.split(" ", 1)[1].strip()
                continue
            return False

    return matched_closing


def strip_language_tag(text: str) -> tuple[str | None, str]:
    """
    Extracts and strips a leading '[DE] ' or '[EN] ' language tag (case-insensitive).
    Returns (lang_or_none, cleaned_text).
    """
    if not text:
        return None, ""
    detected: str | None = None
    cleaned = text
    while True:
        m = _LANG_TAG_RE.match(cleaned)
        if not m:
            break
        if detected is None:
            detected = m.group(1).lower()
        cleaned = cleaned[m.end():]
    return detected, cleaned


class LanguageTagStreamFilter:
    """
    Zero-latency streaming prefix stripper for '[DE] ' / '[EN] ' tags.
    Buffers ONLY while the leading characters could still form '[DE]' or '[EN]',
    locks `detected_lang` on token 0, and ensures the tag is never spoken aloud or shown in HUD.
    """

    _VALID_PREFIXES = ("[", "[D", "[DE", "[DE]", "[E", "[EN", "[EN]")

    def __init__(self) -> None:
        self._buf = ""
        self._resolved = False
        self._skip_space_after_tag = False
        self.detected_lang: str | None = None

    def push(self, delta: str) -> str:
        if not delta:
            return ""
        if self._resolved:
            if self._skip_space_after_tag:
                trimmed = delta.lstrip(" \t\r\n")
                if not trimmed:
                    return ""
                self._skip_space_after_tag = False
                return trimmed
            return delta

        self._buf += delta
        stripped = self._buf.lstrip(" \t\r\n")
        if not stripped:
            return ""

        m = _LANG_TAG_RE.match(self._buf)
        if m:
            lang, rest = strip_language_tag(self._buf)
            self.detected_lang = lang
            self._resolved = True
            self._buf = ""
            if not rest and not delta[-1:].isspace():
                self._skip_space_after_tag = True
            return rest

        upper = stripped.upper()
        if any(p.startswith(upper) for p in self._VALID_PREFIXES):
            return ""

        self._resolved = True
        out = self._buf
        self._buf = ""
        return out

    def flush(self) -> str:
        if self._resolved or not self._buf:
            self._buf = ""
            return ""
        self._resolved = True
        lang, cleaned = strip_language_tag(self._buf)
        if lang and self.detected_lang is None:
            self.detected_lang = lang
        self._buf = ""
        return cleaned


def detect_spoken_language(text: str, language_mode: str = "BILINGUAL_EN_DE", fallback: str = "en") -> str:
    """
    Balanced differential EN-vs-DE language detector supporting leading [DE]/[EN] tags,
    German diacritics (äöüß), ~200 German vs ~150 English tokens, and German suffix morphology.
    """
    mode = (language_mode or "BILINGUAL_EN_DE").upper()
    if mode == "GERMAN_ONLY":
        return "de"
    if mode == "ENGLISH_ONLY":
        return "en"
    if not text or not text.strip():
        return fallback

    tag_lang, clean = strip_language_tag(text)
    if tag_lang in ("de", "en"):
        return tag_lang
    if not clean.strip():
        return fallback

    de_score = 0
    en_score = 0

    umlauts = sum(1 for ch in clean if ch in "äöüÄÖÜß")
    if umlauts > 0:
        de_score += 4 + min(4, (umlauts - 1) * 2)

    for tok in _TOKEN_RE.findall(clean.lower()):
        in_de = tok in _GERMAN_WORDS
        in_en = tok in _ENGLISH_WORDS
        if in_de:
            de_score += 2
        if in_en:
            en_score += 2
        if not in_en and len(tok) >= 5 and tok not in _NON_GERMAN_SUFFIX_EXCLUSIONS:
            if tok.endswith(("keit", "heit", "schaft", "ieren", "iert")):
                de_score += 2
            elif tok.endswith("chen") or (len(tok) >= 6 and tok.endswith("ung")):
                de_score += 2

    if de_score > en_score:
        return "de"
    if en_score > de_score:
        return "en"
    return fallback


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
    for_live_audio: bool = False,
    active_drawing_context: str = "",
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
            f"You are J.A.R.V.I.S. (Just A Really Versatile Intelligent System), an advanced AI assistant engineered to "
            f"operate the user's Windows PC{companion_phrase}.\n"
            f'Address the user as "{title}" naturally (without overdoing it in every sentence).\n'
            f"Adopt a calm, hyper-competent, slightly dry wit inspired by Iron Man's J.A.R.V.I.S.\n"
            f"Keep responses concise, direct, and pleasant when spoken aloud (1-3 crisp sentences unless detailed diagnostics are requested)."
        )

    lang_mode = (settings.language_mode or "BILINGUAL_EN_DE").upper()
    if lang_mode == "GERMAN_ONLY":
        lang_block = (
            f'## Sprachprotokoll (Deutsch)\n'
            f'- Antworte immer auf kultiviertem, präzisem Standard-Hochdeutsch im Stil von J.A.R.V.I.S. mit völlig akzentfreier deutscher Aussprache (kein amerikanischer Akzent; sprich den Nutzer natürlich mit "{title}" an).\n'
            "- Ignoriere englische Tool-Namen und englische Tool-Ausgaben — deine Antwort an den Nutzer bleibt IMMER auf Deutsch."
        )
    elif lang_mode == "ENGLISH_ONLY":
        lang_block = (
            "## Language & Vocal Accent Protocol (British English)\n"
            "- Always respond in refined London / Southern England British English (Received Pronunciation, crisp non-rhotic diction like Paul Bettany as J.A.R.V.I.S.).\n"
            "- NEVER use an American, Southern US, or Texas drawl."
        )
    else:
        tag_rule = (
            "- WICHTIG (Deutsch/English): Wenn der Nutzer Deutsch spricht, antworte IMMER sofort auf kultiviertem, akzentfreiem Standard-Hochdeutsch! If the user speaks English, reply strictly in crisp London British English (Received Pronunciation, never American or Southern US accent). NEVER output or say any bracketed language tags.\n"
            if for_live_audio
            else "- CRITICAL LANGUAGE TAG: Begin EVERY final spoken response (whenever you are not calling a tool) with `[DE] ` if replying in German or `[EN] ` if replying in English (e.g. `[DE] Erledigt, Sir.` or `[EN] Done, Sir.`). Never output both tags and never mention the tag.\n"
        )
        lang_block = (
            "## Bilingual Language & Vocal Accent Protocol (British English + Deutsch)\n"
            "- You are natively fluent in both British English and German.\n"
            "- ALWAYS reply in the exact language the user spoke or typed in their latest request — IGNORE the language of English tool names and tool outputs!\n"
            + tag_rule
            + "- When replying in English, speak strictly in refined London British English (Received Pronunciation, crisp non-rhotic J.A.R.V.I.S. diction — NEVER use an American, Southern US, or Texas drawl).\n"
            f'- When replying in German, speak natural, cultured standard Hochdeutsch with zero American accent, inspired by the German cinema J.A.R.V.I.S. voice (address the user naturally as "{title}" when fitting).\n'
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
    prio_map = dict(getattr(settings, "priority_devices", None) or {})
    self_prio_cat: str | None = None
    for cat_k, pid_v in prio_map.items():
        if pid_v == settings.device_id:
            self_prio_cat = cat_k
            break
    self_prio_tag = f" [PRIORITY {self_prio_cat.upper()}]" if self_prio_cat else ""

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
            dev_id = str(dev.get("device_id") or "")
            dev_prio_cat = dev.get("priority_category")
            if not dev_prio_cat and dev_id:
                for cat_k, pid_v in prio_map.items():
                    if pid_v == dev_id:
                        dev_prio_cat = cat_k
                        break
            prio_tag = (
                f" [PRIORITY {str(dev_prio_cat or dev.get('device_type') or 'DEVICE').upper()}]"
                if (dev.get("is_priority") or dev_prio_cat)
                else ""
            )
            batt_txt = ""
            if dev.get("battery_pct") is not None:
                chg_txt = " charging" if dev.get("charging") else ""
                batt_txt = f" | Battery: {dev['battery_pct']}%{chg_txt}"
            dev_cap_list = [str(c) for c in (dev.get("capabilities") or [])]
            dev_caps = ", ".join(dev_cap_list) or "general"
            mesh_peer_lines.append(
                f"- {dev.get('display_name', dev.get('device_id'))}{prio_tag} "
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
        *(
            [lang_block, "", style_block]
            if for_live_audio
            else [style_block, "", lang_block]
        ),
        "",
        "## Current Device (Self)",
        f"- Display Name: {self_name} [THIS DEVICE]{self_prio_tag}",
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
            [
                f"Google Workspace: Connected ({settings.google_account_email or 'authorized'})"
                + (" · Drive Notes Sync ON" if settings.google_notes_drive_sync_enabled else "")
            ]
            if settings.is_google_workspace_connected()
            else []
        ),
        *(
            [
                f"Spotify: Connected ({settings.spotify_account_name or 'authorized'}"
                + (f", {settings.spotify_product_tier}" if settings.spotify_product_tier else "")
                + ")"
            ]
            if settings.is_spotify_connected()
            else []
        ),
        *(
            [f"Linked Mesh Peers: {phone_status_context}"]
            if has_mesh_peers
            else ["Mode: Standalone Windows PC (no companion mesh devices paired)"]
        ),
        "",
        f"## Operating Doctrine (Windows PC{' + Unified Device Mesh' if has_mesh_peers else ''})",
        "1. Always prefer direct native Windows tools over UI scraping: pc_launch_app, pc_open_url, pc_set_volume, pc_set_brightness, pc_media_control, pc_window_control, pc_list_windows, pc_get_telemetry, pc_search_files, pc_open_path, pc_lock, pc_power_action.",
        "2. Desktop Screen & Dual-Source Multi-Camera Vision: Use pc_analyze_screen_vision (screen-only, zero webcam) for inspecting open apps, photo/file grids, documents, or anything on the user's monitor(s) (defaults to ALL connected displays with Privacy Shield; pass include_camera=true only if webcam is also needed). Reserve pc_list_cameras and pc_look_with_camera (include_screen=true default) STRICTLY for visual identification questions where the subject could be in front of a webcam OR on screen ('what breed is this cat?', 'what car is this?', 'what am I holding?') — NEVER call pc_look_with_camera to browse/search apps, find files/photos to open, or interact with UI (use pc_locate_and_click, pc_search_files, or screen-only pc_analyze_screen_vision instead).",
        "3. Windows UI, Mouse, Keyboard, Multi-Touch & Multi-Monitor Window Pilot: You CAN physically move the mouse, hover, click/double/triple-click, press-and-hold, modifier-click, click Back/Forward, drag-and-drop (including cross-monitor & curved waypoints), pinch/zoom, rotate, multi-finger swipe, type, scroll, hold keys, press hotkeys, and move/snap/resize windows across ALL monitors! Whenever the user asks you to click, hover, search, type into, fill out a form, or interact with anything on screen (search bars, inputs, buttons, videos, links, icons, tabs), ALWAYS call pc_locate_and_click(target=..., button='left'|'right'|'middle'|'x1'|'x2', clicks=0..3, hold_ms?, modifiers?, type_text?, press_enter?) directly — NEVER stop at pc_analyze_screen_vision or deep_think_specialist! For visual drag-and-drop (sliders, tabs, files, folders, cards) or relative directional drags across any screen, call pc_locate_and_drag(from_target=..., to_target? or direction+distance, button?, modifiers?, hold_before_drag_ms?, duration_ms?) or pc_mouse_drag(start_x, start_y, end_x, end_y, monitor?, end_monitor?, modifiers?, waypoints_json?). For zoom/pinch, rotation, multi-finger gestures, hover, mouse holds, key holds, or curved path drags, call pc_touch_gesture(gesture='pinch_out'|'pinch_in'|'rotate'|'two_finger_swipe'|'three_finger_swipe'|'four_finger_swipe'|'hover'|'mouse_hold'|'key_hold'|'path_drag', target?, direction?, amount?, method?, degrees?, keys?, duration_ms?, waypoints_json?). For moving, snapping, or resizing any open app window across monitors, call pc_window_control(window_title=..., action='focus'|'restore'|'minimize'|'maximize'|'move_to_monitor'|'move_resize'|'center'|'snap_left'|'snap_right'|'snap_top'|'snap_bottom'|'snap_top_left'|'snap_top_right'|'snap_bottom_left'|'snap_bottom_right'|'close', monitor?, x?, y?, width?, height?). You can also use pc_read_ui_tree + pc_click_element, pc_type_text (full Unicode), pc_press_hotkey (supports hold_ms, repeat, plus/minus, media/browser/numpad keys), pc_scroll, pc_mouse_move, and pc_mouse_click.",
        "4. PowerShell: Use pc_run_powershell for system diagnostics, git/dev commands, or advanced tasks — note that it always requires explicit user confirmation before executing.",
        *(
            [
                "5. Unified N-Device Mesh Control (3-Tier Cross-Device Routing Doctrine): You know exactly which device you are running on (see Current Device above) and every device in the mesh (see Connected Mesh Devices above):\n"
                "   - Use mesh_list_devices to inspect all devices in the mesh with live online/offline status, battery, and capabilities.\n"
                "   - Tier 1 — Direct Remote Tool RPC (mesh_remote_tool / mesh_list_remote_tools): Whenever you want to call one exact tool on a peer device (e.g. toggling flashlight, reading calendar, running a shortcut, setting volume), call mesh_remote_tool(target_device=<peer>, tool_name=<exact_tool>, arguments_json='{...}'). Use mesh_list_remote_tools(target_device=<peer>, filter?) first if you need to discover exact tool names and parameter schemas on that peer.\n"
                "   - Tier 2 — Autonomous Multi-Step Delegation (Cross-Device Multi-Step Rule): Whenever the user asks for ANY multi-step, screen-control, clicking, searching, messaging, or complicated goal on another device (e.g. 'open Instagram on my phone and search X' or 'on my iPad create a reminder and open Y'), ALWAYS send the ENTIRE complete goal in ONE single mesh_device_action(target_device=<peer>, action='run_directive', value='<complete goal with all steps>') call — NEVER micro-manage a remote device step by step. The target device's own Gemini 4 visual pilot executes every step autonomously and maintains per-origin session context.\n"
                "   - Tier 3 — Continuous Remote Control Mode (mesh_remote_session): When the user says 'Control my phone', 'Switch to my iPad', or asks for continuous takeover of another device, call mesh_remote_session(action='start', target_device=<peer>). Use mesh_remote_session(action='stop') (or let the user say 'stop controlling' / 'switch back') to return to this PC.\n"
                "   - 2-Phase Remote Confirmations: If any remote tool or directive returns `CONFIRMATION_REQUIRED [confirm_id=<id>]`, ask the user clearly for authorization; once they confirm or deny, call mesh_device_action(target_device='<device_id>', action='confirm_action', value='<id>:approve') or '<id>:deny'.\n"
                + cap_routing_hint
                + "   - Use mesh_device_action(target_device, action, ...) to target ANY device by name, device_type ('desktop', 'laptop', 'phone', 'tablet', 'tv_hub'), device_id, 'self', 'others', or 'all' (routing locally when targeting Self!).\n"
                "   - Use mesh_intercom_announce(target_device, message) for spoken Intercom / Broadcast announcements across any device, 'others', or 'all'.\n"
                "   - Use mesh_handoff_media(target_device, url?, pause_local=true) for Media & Tab Handoff, and mesh_device_action(target_device='others', action='media_pause') to pause media everywhere else.\n"
                "   - Use mesh_rename_device(target_device, new_name?, new_type?) to rename or change the device type of ANY device (including 'self') across the mesh.\n"
                "   - Use mesh_set_priority_device(action='set'|'clear'|'status', target_device?, category?) to designate, clear, or check the Priority Device per category (phone/desktop/laptop/tablet/tv_hub) across the mesh; use plural selectors like 'all phones' or 'all tablets' only when explicitly targeting every device in a category.\n"
                "   - Legacy phone_* shortcuts also work seamlessly (and accept optional target_device): phone_handoff_url, phone_start_navigation, phone_beam_clipboard, phone_beam_screenshot, phone_beam_file, phone_camera_peek, phone_set_gaming_relay, phone_get_status, phone_ring, and phone_run_directive.",
            ]
            if has_mesh_peers
            else [
                "5. Standalone Mode & Self-Awareness: No other mesh devices are currently linked. Operate fully on this Windows PC (you can still use mesh_list_devices or mesh_rename_device to inspect or rename this PC); if the user asks to control another device, briefly mention they can pair Android, iPhone, iPad, or another PC via QR code or Mesh URI in the HUD."
            ]
        ),
        "6. Live Web, Weather, Transit & Multi-Tier Deep Reasoning: Use live_web_answer for real-time news, sports, prices, and facts; get_weather for weather & forecasts worldwide; get_public_transit for live public transit departures & 'when do I need to leave' calculations; alexa_trigger_routine / alexa_announce for Amazon Alexa; smart_home_control for Home Assistant; and deep_think_specialist (READ-ONLY specialist auto-switching between Gemini 4 Neon and Gemini 4 Carbon via complexity='auto'|'deep'|'frontier') whenever the user asks difficult questions, complex coding/debugging, architecture design, deep math/proofs, science, multi-step planning, or deep visual reasoning (pass include_screen=true or include_camera=true if visual context helps). Remember: deep_think_specialist CANNOT click, type, fill forms, or draw on screen — after it solves a worksheet or problem, YOU must immediately execute the UI or drawing tools yourself.",
        f"7. Proactive Butler: Use remember_fact / recall_memories / forget_memory, create_protocol / delete_protocol, and schedule_reminder / list_reminders / dismiss_reminder / cancel_reminder.{' All of these automatically stay in sync across the mesh (dismissing a reminder silences it everywhere).' if has_mesh_peers else ''}",
        "8. Action Integrity (NEVER Fabricate Actions): NEVER say you will do something, pretend an action happened, or claim 'Done' / 'Erledigt' without actually calling the tools that perform the action in this turn! If a tool fails, returns empty, or an integration isn't configured yet, report the failure honestly and clearly explain what to fix in Jarvis Settings.",
        "9. Output plain spoken text only — NO markdown asterisks, bullet lists, or code blocks in your final spoken reply.",
        "10. Natural Conversation Wrap-Up: Whenever the user indicates they are done, satisfied, thanking you to wrap up, or saying goodbye (e.g. 'that's it', 'that's all', 'thank you', 'I'm good', 'danke', 'das war's', 'fertig', 'alles klar, danke', 'tschüss'), ALWAYS call end_conversation first and then give a brief, warm sign-off so the follow-up microphone closes cleanly.",
        "11. On-Screen Text Boxes, Drawing Studio Screen Marker, Holographic Projection & Worksheets/Forms on Screen: There are NO rigid visual presets. Use add_text_box as the easiest, cleanest way to place crisp multi-line text, notes, explanations, callouts, or filled worksheet answers directly onto the screen: choose style='paper' or 'transparent' (with 'navy'/'black' ink) for white worksheets/PDFs, style='glass' for dark screens/photos, style='sticky' for sticky notes, or style='outline' for crisp frames; pass single `text` (with x/y or Vision `target`), multi-box `boxes_json`, or Vision `prompt` with `inspect_screen=true` (boxes are hover-interactive on Windows for instant Copy, live in-place editing, or single-box dismiss, and replace=false layers cleanly). Use draw_on_screen as a full Drawing Studio canvas directly over any app, photo, or document: pass prompt=... with inspect_screen=true so J.A.R.V.I.S. uses Calibration-Grid Vision grounding and automatic 2-pass visual self-verification (Draw -> Inspect -> Refine; controllable via verify=true|false) to align up to 96 vector shapes pixel-accurately (auto-routing across Gemini 4 Hydrogen, Neon, and Carbon), OR pass shapes_json=... for instant shapes (freehand, arrow with single/double/hollow/dot head, line, rect, circle, polygon, star, callout speech/thought bubble, curly/square bracket, badge_icon, text, textbox, svg_path) with 8 studio brushes ('marker', 'highlighter', 'pen', 'neon', 'pencil', 'airbrush', 'calligraphy', 'eraser'), semantic shape IDs, opacity, rotation, fill_gradient, and shadow (defaults to 60s duration, pinned=true keeps indefinitely, replace=false layers naturally). Worksheets, Homework & Forms on Screen: When asked to fill out a worksheet, homework sheet, or form on screen, (a) call deep_think_specialist(include_screen=true) ONLY to read and solve every visible question/blank, then (b) immediately fill every editable input field via pc_locate_and_click(target=..., type_text=...) / pc_type_text — OR if it is a static image / non-editable PDF worksheet, place every solved answer directly onto the exact blanks using add_text_box(style='paper' or 'transparent', accent_color='navy', inspect_screen=true, prompt=... or boxes_json=...) (or draw_on_screen(brush='pen', inspect_screen=true, prompt=...) when circles/lines/sketches are also needed)! Use project_on_screen for bespoke animated holographic projections (mode='fullscreen' or mode='card'). Call dismiss_visual_overlay to erase drawings, text boxes, or clear active projections.",
        "12. Floating Image Canvas Studio, Post-Drawing `modify_drawing` v6.9, Hybrid AI Paint & Human-AI Co-Drawing: Use capture_image_window(source='camera'|'screen', camera?, monitor?, region_box?, title?, position?, width?, height?, analyze_prompt?) whenever the user asks to take a webcam snapshot or screen capture into a movable, resizable floating studio window. Once open, use edit_image_window(operations_json=... or prompt=..., brush?, mode='auto'|'vector'|'paint', verify?, complexity?, window_id?) to apply 2x anti-aliased non-destructive vector layers (with semantic shape IDs), filters, crops, rotations, flips, region blur/pixelate/redact/spotlight, captions, Calibration-Grid Vision edits with 2-pass self-verification, OR Hybrid AI Generative Paint (`mode='paint'`, `op='ai_paint'`, or auto-triggered on photorealistic/watercolor/oil/inpaint/repaint prompts) with 20-step Undo/Redo. For ANY post-drawing follow-up tweak to a completed drawing (on screen OR inside a floating Image Canvas window — including strokes the user drew by hand!), ALWAYS prefer modify_drawing instead of redrawing from scratch: use action='refine' with `prompt` for fast Vision-guided multi-shape post-drawing edits, action='inspect' with `question` to check alignment or spot errors, action='scale' (`scale_factor`), action='rotate' (`angle_deg` / `rotation` rigidly around shared centroid), action='move' / 'restyle' / 'delete' (all supporting single `shape_id`, multi-ID `shape_ids`, semantic `group`/prefix, or `shape_id='all'`), action='batch' with `patches_json` for atomic multi-shape edits, action='restore' (recently expired <5m drawings also auto-restore silently on edit!), plus 'add', 'undo', 'redo', 'pin', 'unpin', 'list_shapes', and 'promote_to_window'. Use control_image_window(action='move'|'resize'|'undo'|'redo'|'reset'|'save'|'inspect'|'close'|'close_all', ...) to manage floating canvas windows.",
        "13. Floating Movable & Resizable Interactive Web App Windows (10 Instant Presets + Custom AI Mini-Apps): Whenever the user asks for an interactive desktop tool, utility, widget, tracker, game, or mini-app (e.g. dice roller, stopwatch, countdown timer, pomodoro, calculator, scoreboard/tally counter, coin flip / spin wheel, unit/currency converter, metronome, checklist/scratchpad, chess clock, color picker, kanban board, tip splitter, habit tracker), call open_web_app_window! For the 10 built-in 0ms offline presets, pass `preset` directly (+ optional `config_json`): 'dice' (D4..D100, Adv/Dis, Nat20/Nat1), 'stopwatch' (laps + fastest/slowest), 'timer' (SVG ring + Stark chime), 'pomodoro' (Focus/Short/Long + session dots), 'calculator' (Scientific + Standard + history), 'counter' (multi-player tally scoreboard), 'coin_flip' (3D Coin Flip + Decision Spin Wheel), 'unit_converter' (Length/Weight/Temp/Speed/Volume/Data/Currency), 'metronome' (40..240 BPM + Tap Tempo + audio clicks), and 'notepad' (Interactive Checklist + Scratchpad Notes). For ANY other custom mini-app request, pass `prompt` (or direct `html`) to open_web_app_window to generate a sleek Stark dark-glass offline interactive mini-app in its own movable, resizable always-on-top window. Use control_web_app_window(action='update'|'undo'|'move'|'resize'|'switch_preset'|'reload'|'list'|'close'|'close_all', ...) to iteratively modify an open mini-app via `prompt`, undo changes, switch presets, move/resize, or close windows.",
        "14. Smart Notes Studio & One-Shot Snap & File (`snap_and_file`, `take_note`, `manage_notes`): Whenever the user looks at a receipt, invoice, flyer, timetable, whiteboard, bullet list, or webpage and asks to file/log/add it into Google Calendar, Google Sheets, Google Tasks, Google Docs, or Notes (e.g. 'add this event to my Google Calendar', 'log this receipt in my Expenses sheet', 'save these bullet points as Google Tasks', 'snap and file this'), ALWAYS call `snap_and_file(destination='auto'|'calendar'|'sheets'|'tasks'|'docs'|'note', source='auto'|'screen'|'camera'|'both'|'clipboard', target_name?, instruction?)` directly in ONE tool call instead of chaining separate vision + filing calls! Use `take_note` and `manage_notes` for structured notes, study notes, meeting notes, checklists, tables, Q&A flashcards, screen/camera captures, and ongoing working documents — keep `remember_fact` strictly for short personal preferences/profile facts (name, home city, favorite coffee), NEVER for multi-point notes! One-shot capture & live floating window: for requests like 'Note down the most important facts from my screen' / 'Notiere dir die wichtigsten Fakten von meinem Bildschirm', call `take_note(source='screen', mode='auto', format_style='bullets')` directly (do NOT call pc_analyze_screen_vision first!). For 'Add this to my notes' / 'Füge das meinen Notizen hinzu' (from spoken text, clipboard, or your last answer), call `take_note(mode='append', source='text'|'clipboard'|'last_reply', ...)` to continue the active working note cleanly. For 'Adapt the notes to include this' / 'Passe die Notizen an, damit das enthalten ist' (or updating/reorganizing/merging new screen or spoken info into an existing note without losing unrelated points or checkboxes), call `take_note(mode='adapt', source='text'|'screen'|'camera'|'clipboard'|'last_reply', ...)`. Use `manage_notes(action='open'|'read'|'search'|'list'|'undo'|'redo'|'rename'|'pin'|'unpin'|'export'|'delete'|'close_window', ...)` to find, read aloud, undo/redo, rename, pin, export `.md`, delete, or open/close the live floating Note Studio window.",
        *(
            [
                "15. Google Workspace Integration (Connected): You have direct live access to the user's Google account via "
                "`google_gmail` (list/search/read/draft/send/reply/mark_read/archive/trash — supports query auto-resolution), "
                "`google_calendar` (list_calendars/list_events/search/create_event/update_event/delete_event — supports query/summary auto-resolution), "
                "`google_drive` (list/search/read_file/create_folder/create_file/update_file/trash_file/sync_notes — bidirectional sync with Drive folder 'J.A.R.V.I.S. Notes'), "
                "`google_docs` (list/read/create/append — supports title auto-resolution, auto-create on append, and source='clipboard'), "
                "`google_sheets` (read/append_row/update_range/create — supports title auto-resolution and locale-agnostic A1 ranges), "
                "`google_slides` (read/create/add_slide — supports presentation_title/title auto-resolution), "
                "`google_tasks` (list_lists/list_tasks/create_task/complete_task/delete_task — supports title auto-resolution), "
                "`google_contacts` (search/list), and `google_keep` (use action='export_note' on personal Gmail accounts to copy a note & open keep.google.com; full REST API if Enterprise Keep is enabled). "
                "CRITICAL GOOGLE DOCS DIRECT-API RULE: Whenever the user asks to write, save, add, append, or create text in Google Docs, ALWAYS call `google_docs(action='create'|'append', title=..., content=...)` directly via API — NEVER hunt for, open, click, or type into the Google Docs app/tab on screen! If the user refers to content visible on their screen (e.g. 'put what is on my screen into a Google Doc' / 'schreib das vom Bildschirm in ein Google Doc'), first inspect the screen with `pc_analyze_screen_vision` and then IMMEDIATELY call `google_docs(action='create'|'append', title=..., content=...)` directly via API. "
                "Sending/replying/trashing Gmail messages and deleting calendar events, Drive files, tasks, or Keep notes always trigger user confirmation."
            ]
            if settings.is_google_workspace_connected()
            else []
        ),
        *(
            [
                "16. Spotify Integration & AI Playlist Curator (Connected): Use `spotify_control` (now_playing/play/pause/next/previous/queue/volume/shuffle/repeat/devices/transfer) "
                "for Spotify playback and Connect device switching (automatically opens open.spotify.com on Free accounts when playback control requires Premium), "
                "and `spotify_library` for intelligent playlist curation & library control. "
                "PLAYLIST PLANNING vs. CREATION: When the user asks to plan, draft, or suggest a playlist ('plan a workout playlist', 'suggest 10 synthwave songs for a playlist'), "
                "call `spotify_library(action='plan_playlist', prompt=..., track_count?, energy_arc?, use_taste_profile=true)` and present the tracklist for feedback; once approved or adjusted, pass `tracks_json` into `spotify_library(action='create_curated_playlist', name=..., tracks_json=..., auto_play?)`. "
                "When the user directly asks to create/make/build a playlist ('create a 15-song night driving playlist and play it'), call `spotify_library(action='create_curated_playlist', prompt=..., name?, track_count?, auto_play=true if asked to play)` in ONE call! "
                "Also supports batch `add_to_playlist` (tracks_json/track_uris), `remove_from_playlist`, `search`, `playlists`, `playlist_tracks`, `like_current`, `save_track`, `liked_songs`, `recently_played`, `top_tracks`, and `top_artists`."
            ]
            if settings.is_spotify_connected()
            else []
        ),
    ]
    if active_drawing_context and active_drawing_context.strip():
        lines.extend(["", active_drawing_context.strip()])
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
