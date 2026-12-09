"""
Tier 0 Local EN + DE Instant Reflex Router (<50 ms, 100% offline, zero cloud calls).

Handles unambiguous everyday Windows controls (volume, media playback, screen lock,
current time, and battery status) in both English and German, replying strictly in
the exact spoken language.
"""

from __future__ import annotations

import datetime
import re
from dataclasses import dataclass
from typing import Any

import psutil

from ..tools.base import ToolContext
from ..tools.registry import ToolRegistry

_WAKE_PREFIX_RE = re.compile(
    r"^\s*(?:(?:hey|hallo|hi|ok|okay)\s+)?(?:jarvis|friday|computer)\s*[,:!\-]?\s*",
    re.IGNORECASE,
)
_POLITE_LEAD_RE = re.compile(
    r"^(?:(?:bitte|please|kannst\s+du(?:\s+bitte)?|könntest\s+du(?:\s+bitte)?|koenntest\s+du(?:\s+bitte)?|"
    r"can\s+you(?:\s+please)?|could\s+you(?:\s+please)?|würdest\s+du(?:\s+bitte)?)\s+)+",
    re.IGNORECASE,
)
_POLITE_TRAIL_RE = re.compile(r"(?:\s+(?:bitte|mal|kurz|please))+$", re.IGNORECASE)

# Do NOT intercept compound commands or cross-device / smart-home requests
_COMPOUND_OR_REMOTE_RE = re.compile(
    r"\b(?:and|then|und|dann|danach|sowie|phone|handy|tablet|ipad|iphone|smartphone|"
    r"other|others|everywhere|überall|ueberall|alexa|echo|all\s+devices|alle\s+geräte|alle\s+geraete)\b",
    re.IGNORECASE,
)

# --- German Patterns ---
_DE_VOL_SET_RE = re.compile(
    r"^(?:(?:stell(?:e)?|setz(?:e)?|mach(?:e)?)\s+(?:die\s+)?)?"
    r"(?:lautstärke|lautstaerke|ton)\s+(?:auf\s+)?(\d{1,3})\s*(?:%|prozent)?$",
    re.IGNORECASE,
)
_DE_VOL_UP_RE = re.compile(
    r"^(?:lauter|mach\s+(?:es\s+)?lauter|dreh\s+(?:es\s+)?lauter|ton\s+lauter|"
    r"(?:die\s+)?(?:lautstärke|lautstaerke)\s+(?:hoch|lauter|rauf|erhöhen|erhoehen))$",
    re.IGNORECASE,
)
_DE_VOL_DOWN_RE = re.compile(
    r"^(?:leiser|mach\s+(?:es\s+)?leiser|dreh\s+(?:es\s+)?leiser|ton\s+leiser|"
    r"(?:die\s+)?(?:lautstärke|lautstaerke)\s+(?:runter|leiser|senken|verringern))$",
    re.IGNORECASE,
)
_DE_VOL_MUTE_RE = re.compile(
    r"^(?:stumm|stummschalten|stumm\s+schalten|lautlos|ton\s+aus|audio\s+aus|mach\s+stumm|pc\s+stumm)$",
    re.IGNORECASE,
)
_DE_VOL_UNMUTE_RE = re.compile(
    r"^(?:entstummen|ton\s+an|ton\s+wieder\s+an|audio\s+an|stumm\s+aus|lautstärke\s+an|lautstaerke\s+an)$",
    re.IGNORECASE,
)
_DE_MEDIA_PAUSE_RE = re.compile(
    r"^(?:musik\s+pausieren|pausiere(?:\s+die)?\s+musik|pausieren|wiedergabe\s+pausieren|"
    r"musik\s+anhalten|musik\s+stoppen)$",
    re.IGNORECASE,
)
_DE_MEDIA_PLAY_RE = re.compile(
    r"^(?:musik\s+(?:abspielen|spielen|fortsetzen|starten)|wiedergabe\s+(?:fortsetzen|starten)|"
    r"fortsetzen|weiter\s+spielen|weiterspielen)$",
    re.IGNORECASE,
)
_DE_MEDIA_NEXT_RE = re.compile(
    r"^(?:weiter|musik\s+weiter|nächster\s+(?:song|titel)|naechster\s+(?:song|titel)|"
    r"nächstes\s+lied|naechstes\s+lied|überspringen|ueberspringen|"
    r"(?:titel|lied|song)\s+(?:überspringen|ueberspringen))$",
    re.IGNORECASE,
)
_DE_MEDIA_PREV_RE = re.compile(
    r"^(?:vorheriges|vorheriger\s+(?:titel|song)|vorheriges\s+(?:lied|stück|stueck)|"
    r"musik\s+(?:zurück|zurueck)|zurück|zurueck|letztes\s+lied|letzter\s+(?:titel|song))$",
    re.IGNORECASE,
)
_DE_LOCK_RE = re.compile(
    r"^(?:bildschirm\s+sperren|pc\s+sperren|computer\s+sperren|rechner\s+sperren|laptop\s+sperren|"
    r"sperr(?:e)?\s+(?:den\s+)?(?:bildschirm|pc|computer|rechner|laptop)|sperren)$",
    re.IGNORECASE,
)
_DE_TIME_RE = re.compile(
    r"^(?:wie\s+(?:spät|spaet)\s+ist\s+es|wie\s+viel\s+uhr\s+ist\s+es|wieviel\s+uhr\s+ist\s+es|"
    r"welche\s+uhrzeit(?:\s+ist\s+es)?|uhrzeit|sag\s+mir\s+die\s+uhrzeit)$",
    re.IGNORECASE,
)
_DE_BATTERY_RE = re.compile(
    r"^(?:akku|akkustand|batterie|batteriestand|akku\s+status|"
    r"wie\s+voll\s+ist\s+(?:der\s+)?akku|wie\s+viel\s+akku(?:\s+habe\s+ich(?:\s+noch)?)?)$",
    re.IGNORECASE,
)

# --- English Patterns ---
_EN_VOL_SET_RE = re.compile(
    r"^(?:(?:set|turn)\s+)?(?:the\s+)?(?:pc\s+|system\s+)?volume\s+(?:to\s+)?(\d{1,3})\s*(?:%|percent)?$",
    re.IGNORECASE,
)
_EN_VOL_UP_RE = re.compile(
    r"^(?:volume\s+up|turn\s+up(?:\s+the)?\s+volume|turn\s+(?:the\s+)?volume\s+up|"
    r"louder|increase\s+(?:the\s+)?volume|raise\s+(?:the\s+)?volume)$",
    re.IGNORECASE,
)
_EN_VOL_DOWN_RE = re.compile(
    r"^(?:volume\s+down|turn\s+down(?:\s+the)?\s+volume|turn\s+(?:the\s+)?volume\s+down|"
    r"quieter|softer|decrease\s+(?:the\s+)?volume|lower\s+(?:the\s+)?volume)$",
    re.IGNORECASE,
)
_EN_VOL_MUTE_RE = re.compile(
    r"^(?:mute|mute\s+(?:the\s+)?(?:audio|volume|sound|pc|computer|it)|silence\s+(?:audio|pc))$",
    re.IGNORECASE,
)
_EN_VOL_UNMUTE_RE = re.compile(
    r"^(?:unmute|unmute\s+(?:the\s+)?(?:audio|volume|sound|pc|computer|it))$",
    re.IGNORECASE,
)
_EN_MEDIA_PAUSE_RE = re.compile(
    r"^(?:pause|pause\s+(?:the\s+)?(?:music|media|playback|audio|song|track|video))$",
    re.IGNORECASE,
)
_EN_MEDIA_PLAY_RE = re.compile(
    r"^(?:play|resume|play\s+pause|"
    r"(?:play|resume)\s+(?:the\s+)?(?:music|media|playback|audio|song|track))$",
    re.IGNORECASE,
)
_EN_MEDIA_NEXT_RE = re.compile(
    r"^(?:next|next\s+(?:track|song|music)|skip|skip\s+(?:the\s+|this\s+)?(?:track|song|music))$",
    re.IGNORECASE,
)
_EN_MEDIA_PREV_RE = re.compile(
    r"^(?:previous|previous\s+(?:track|song|music)|last\s+(?:track|song)|"
    r"go\s+back\s+a\s+(?:track|song))$",
    re.IGNORECASE,
)
_EN_LOCK_RE = re.compile(
    r"^(?:lock\s+(?:the\s+|my\s+)?(?:pc|computer|screen|workstation|laptop|desktop|windows))$",
    re.IGNORECASE,
)
_EN_TIME_RE = re.compile(
    r"^(?:what\s+time\s+is\s+it|what'?s\s+the\s+time|tell\s+me\s+the\s+time|current\s+time|time)$",
    re.IGNORECASE,
)
_EN_BATTERY_RE = re.compile(
    r"^(?:battery|battery\s+level|battery\s+status|check\s+(?:my\s+|the\s+)?battery|"
    r"what'?s\s+(?:my\s+|the\s+)?battery(?:\s+level)?|how\s+much\s+battery(?:\s+is\s+left)?)$",
    re.IGNORECASE,
)


@dataclass
class LocalReflexMatch:
    intent: str
    language: str  # "de" | "en"
    tool_name: str | None
    tool_args: dict[str, Any]
    reply: str


def _normalize_reflex_input(raw: str) -> str:
    txt = re.sub(r"\s+", " ", (raw or "").strip())
    txt = _WAKE_PREFIX_RE.sub("", txt).strip()
    txt = re.sub(r"[.!?]+$", "", txt).strip()
    txt = _POLITE_LEAD_RE.sub("", txt).strip()
    txt = _POLITE_TRAIL_RE.sub("", txt).strip()
    return txt


def _resolve_reply_lang(matched_lang: str, language_mode: str) -> str:
    mode = (language_mode or "BILINGUAL_EN_DE").upper()
    if mode == "GERMAN_ONLY":
        return "de"
    if mode == "ENGLISH_ONLY":
        return "en"
    return matched_lang


def _format_time_reply(lang: str, title: str, now: datetime.datetime | None = None) -> str:
    cur = now or datetime.datetime.now()
    if lang == "de":
        if cur.minute == 0:
            return f"Es ist {cur.hour} Uhr, {title}."
        return f"Es ist {cur.hour} Uhr {cur.minute:02d}, {title}."
    return f"It is {cur.strftime('%H:%M')}, {title}."


def _format_battery_reply(lang: str, title: str) -> str:
    try:
        batt = psutil.sensors_battery()
    except Exception:
        batt = None
    if batt is None:
        if lang == "de":
            return f"Dieser Rechner läuft im Netzbetrieb ohne Akku, {title}."
        return f"This PC is running on AC desktop power, {title}."
    pct = int(round(batt.percent))
    plugged = bool(batt.power_plugged)
    if lang == "de":
        chg = " und wird geladen" if plugged else ""
        return f"Der Akkustand beträgt {pct} Prozent{chg}, {title}."
    chg = ", currently charging" if plugged else ""
    return f"Battery is at {pct} percent{chg}, {title}."


_DRAW_FORBIDDEN_CUES = (
    " then ", " dann ", " and open ", " and send ", " and play ", " and save ", " and set ",
    " and call ", " and message ", " and write ", " and email ", " and add to ",
    " und öffne ", " und oeffne ", " und schick ", " und spiel ", " und speicher ",
    "google docs", "google doc", "to docs", "into docs", "my docs", "a docs",
    "google keep", "google sheets", "google slides", "google drive", "gmail", "spotify",
    "whatsapp", "calendar", "reminder", "note ", "notes", "notiz", "image window", "canvas",
    "clear", "erase", "delete", "undo", "redo", "restore", "move ", "bigger", "smaller", "resize",
    "lösch", "loesch", "radier", "rückgängig", "wiederherstell", "verschieb", "größer", "kleiner",
    "draw a conclusion", "draw conclusions", "draw cards", "draw attention", "draw a breath",
    "draw up ", "circle back", "highlight of", "highlights",
)
_DRAW_ACCESSORY_RE_PART = (
    r"(?:top\s*hat|chop\s*hat|hat|mustache|moustache|monocle|sunglasses|glasses|crown|beard|"
    r"bowtie|bow\s*tie|cape|wings|halo|horns|googly\s*eyes|eyes|smiley|smile|eyebrows|scarf|tie|"
    r"helmet|party\s*hat|santa\s*hat|cowboy\s*hat|zylinder|hut|schnurrbart|monokel|sonnenbrille|"
    r"brille|krone|bart|fliege|flügel|fluegel|heiligenschein|hörner|hoerner|schal|helm)"
)
_DIRECT_DRAW_VERB_RE = re.compile(
    r"^(?:please\s+|can you\s+|could you\s+|the\s+)?(?:draw|sketch|doodle|zeichne|skizziere|male)\b",
    re.IGNORECASE,
)
_DIRECT_DRAW_GIVE_RE = re.compile(
    rf"^(?:please\s+|can you\s+|could you\s+)?(?:give|gib)\s+"
    rf"(?:the\s+\w+(?:\s+\w+)?|him|her|it|that\s+\w+|this\s+\w+|dem\s+\w+|der\s+\w+|ihm|ihr)\s+"
    rf"(?:a\s+|an\s+|some\s+|einen\s+|eine\s+|ein\s+)?{_DRAW_ACCESSORY_RE_PART}\b",
    re.IGNORECASE,
)
_DIRECT_DRAW_PUT_RE = re.compile(
    rf"^(?:please\s+|can you\s+|could you\s+)?(?:put|add|place|setz(?:e)?)\s+"
    rf"(?:a\s+|an\s+|some\s+|einen\s+|eine\s+|ein\s+)?{_DRAW_ACCESSORY_RE_PART}\s+(?:on|onto|over|auf)\b",
    re.IGNORECASE,
)
_DIRECT_DRAW_MARK_RE = re.compile(
    r"^(?:please\s+|can you\s+|could you\s+)?(?:circle|underline|highlight|umkreise|unterstreiche|markiere)\s+"
    r"(?:the|this|that|him|her|it|den|die|das)\b",
    re.IGNORECASE,
)
_DIRECT_DRAW_REMOTE_RE = re.compile(
    r"\b(?:on my phone|on phone|on my ipad|on ipad|on tablet|auf meinem handy|am handy|auf dem ipad|all devices|mesh)\b",
    re.IGNORECASE,
)
_DIRECT_DRAW_DE_RE = re.compile(
    r"\b(?:zeichne|skizziere|male|gib|dem|der|ihm|ihr|einen|eine|zylinder|hut|schnurrbart|monokel|sonnenbrille|krone|umkreise|unterstreiche|markiere|auf|mach|verschieb|dreh|kipp|größer|groesser|kleiner|links|rechts|oben|unten|höher|hoeher|tiefer|rot|blau|grün|gruen|gelb|weiß|weiss|schwarz|lila|türkis|tuerkis|rückgängig|rueckgaengig|anpinnen|entferne|ändere|aendere|korrigiere|noch|auch)\b",
    re.IGNORECASE,
)

# Strictly guard drawing edit reflexes against non-drawing system/app nouns
_NON_DRAWING_EDIT_NOUNS_RE = re.compile(
    r"\b(?:volume|loudness|lautst[aä]rke|sound|audio|ton|music|musik|song|track|lied|titel|"
    r"brightness|helligkeit|font|schrift(?:gr[oö]ße|groesse)?|window|fenster|tab|browser|app|"
    r"note|notes|notiz(?:en)?|pc|computer|rechner|laptop|desktop|phone|handy|tablet|ipad|iphone|"
    r"monitor|camera|kamera|speaker|mic|microphone|mikrofon|timer|alarm|wecker|reminder|erinnerung|"
    r"calendar|kalender|email|mail|gmail|whatsapp|spotify|google(?:\s+keep)?|docs|sheets|slides|drive|"
    r"file|datei|folder|ordner|light|lights|licht|lamp|lampe|tv|alexa|echo|wifi|bluetooth|"
    r"playlist|shopping|task|todo|protocol|memory)\b",
    re.IGNORECASE,
)

_DRAW_EDIT_COMPOUND_RE = re.compile(r"\b(?:and|then|und|dann|danach)\b", re.IGNORECASE)

_DRAW_EDIT_PIN_RE = re.compile(
    r"^(?:pin(?:\s+(?:it|that|this|the\s+drawing))?|keep\s+(?:it|that|this|the\s+drawing)\s+(?:on\s+screen|up|visible)|"
    r"keep\s+on\s+screen|anpinnen|pinnen|fixieren|pin\s+es\s+an|lass\s+(?:es|das)\s+auf\s+dem\s+bildschirm|"
    r"auf\s+dem\s+bildschirm\s+lassen)$",
    re.IGNORECASE,
)
_DRAW_EDIT_UNPIN_RE = re.compile(
    r"^(?:unpin(?:\s+(?:it|that|this|the\s+drawing))?|entpinnen|losl[oö]sen|nicht\s+mehr\s+anpinnen)$",
    re.IGNORECASE,
)
_DRAW_EDIT_UNDO_RE = re.compile(
    r"^(?:undo(?:\s+(?:that|it|last|drawing|stroke))?|r[uü]ckg[aä]ngig(?:\s+machen)?|"
    r"mach(?:e)?\s+(?:das|es)\s+r[uü]ckg[aä]ngig|letzten\s+schritt\s+r[uü]ckg[aä]ngig)$",
    re.IGNORECASE,
)
_DRAW_EDIT_REDO_RE = re.compile(
    r"^(?:redo(?:\s+(?:that|it|last|drawing|stroke))?|wiederholen|schritt\s+wiederholen)$",
    re.IGNORECASE,
)
_DRAW_EDIT_BIGGER_RE = re.compile(
    r"^(?:(?:make\s+(?:it|that|this|the\s+drawing)\s+)?(?P<mod>a\s+(?:tiny\s+)?(?:bit|little)|slightly|much|way|a\s+lot|ein\s+bisschen|etwas|leicht|viel|deutlich|stark)?\s*(?:bigger|larger)|"
    r"(?:enlarge|scale\s+up)(?:\s+(?:it|that|this|the\s+drawing))?|"
    r"(?:mach(?:e)?\s+(?:es|das|die\s+zeichnung)\s+)?(?P<mod_de>ein\s+bisschen|etwas|leicht|viel|deutlich|stark)?\s*(?:gr[oö]ßer|groesser)|"
    r"vergr[oö]ßer(?:e|n)?(?:\s+(?:es|das|die\s+zeichnung))?)$",
    re.IGNORECASE,
)
_DRAW_EDIT_SMALLER_RE = re.compile(
    r"^(?:(?:make\s+(?:it|that|this|the\s+drawing)\s+)?(?P<mod>a\s+(?:tiny\s+)?(?:bit|little)|slightly|much|way|a\s+lot|ein\s+bisschen|etwas|leicht|viel|deutlich|stark)?\s*(?:smaller|tinier)|"
    r"(?:shrink|scale\s+down)(?:\s+(?:it|that|this|the\s+drawing))?|"
    r"(?:mach(?:e)?\s+(?:es|das|die\s+zeichnung)\s+)?(?P<mod_de>ein\s+bisschen|etwas|leicht|viel|deutlich|stark)?\s*kleiner|"
    r"verkleiner(?:e|n)?(?:\s+(?:es|das|die\s+zeichnung))?)$",
    re.IGNORECASE,
)
_DRAW_EDIT_MOVE_RE = re.compile(
    r"^(?:(?P<verb>move|shift|nudge|slide|push|verschieb(?:e)?|schieb(?:e)?|r[uü]ck(?:e)?)\s+(?:(?:it|that|this|the\s+drawing|es|das|die\s+zeichnung)\s+)?)?"
    r"(?:(?P<mod>a\s+(?:tiny\s+)?(?:bit|little)|slightly|much|way|far|a\s+lot|ein\s+(?:bisschen|st[uü]ck)|etwas|leicht|viel|weit|deutlich|stark|weiter)\s+)?"
    r"(?:(?P<prep>to\s+the|nach)\s+)?"
    r"(?P<dir>upwards|up|higher|downwards|down|lower|left|right|oben|hoch|h[oö]her|unten|runter|tiefer|links|rechts)$",
    re.IGNORECASE,
)
_DRAW_EDIT_ROTATE_RE = re.compile(
    r"^(?:rotate|tilt|turn|angle|dreh(?:e)?|kipp(?:e)?|neig(?:e)?)\s+"
    r"(?:(?:it|that|this|the\s+drawing|es|das|die\s+zeichnung)\s+)?"
    r"(?:(?:(?:(?:by|um)\s+)?(?P<deg1>\d{1,3})\s*(?:deg|degrees|grad)\s+)|(?:(?P<mod>a\s+(?:tiny\s+)?(?:bit|little)|slightly|much|more|ein\s+bisschen|etwas|leicht|viel|deutlich|stark|weiter)\s+))?"
    r"(?:(?:to\s+the|nach)\s+)?"
    r"(?P<dir>left|right|counter-?clockwise|anti-?clockwise|ccw|clockwise|cw|links|rechts|gegen\s+den\s+uhrzeigersinn|im\s+uhrzeigersinn)"
    r"(?:\s+(?:by\s+|um\s+)?(?P<deg2>\d{1,3})\s*(?:deg|degrees|grad)?)?$",
    re.IGNORECASE,
)
_DRAW_EDIT_COLOR_MAP: dict[str, str] = {
    "red": "red",
    "rot": "red",
    "blue": "blue",
    "blau": "blue",
    "cyan": "cyan",
    "türkis": "cyan",
    "tuerkis": "cyan",
    "green": "emerald",
    "emerald": "emerald",
    "grün": "emerald",
    "gruen": "emerald",
    "yellow": "yellow",
    "gelb": "yellow",
    "gold": "amber",
    "golden": "amber",
    "amber": "amber",
    "bernstein": "amber",
    "white": "white",
    "weiß": "white",
    "weiss": "white",
    "black": "black",
    "schwarz": "black",
    "purple": "#a855f7",
    "violet": "#a855f7",
    "lila": "#a855f7",
    "violett": "#a855f7",
    "pink": "pink",
    "magenta": "pink",
    "rosa": "pink",
    "orange": "#f97316",
}
_DRAW_EDIT_COLOR_NAMES = "|".join(sorted(_DRAW_EDIT_COLOR_MAP.keys(), key=len, reverse=True))
_DRAW_EDIT_RECOLOR_RE = re.compile(
    rf"^(?:(?:make|color|colour|recolor|paint|turn|change)\s+(?:it|that|this|the\s+drawing)(?:\s+(?:color|to))?\s+|"
    rf"(?:mach(?:e)?|f[aä]rb(?:e)?|[aä]nder(?:e)?)\s+(?:es|das|die\s+zeichnung)(?:\s+(?:in|zu|auf))?\s+)"
    rf"(?P<color>{_DRAW_EDIT_COLOR_NAMES})$",
    re.IGNORECASE,
)

_DRAW_OBJECT_NOUN_PART = (
    r"(?:top\s*hat|chop\s*hat|hat|brim|band|ribbon|crown|mustache|moustache|monocle|sunglasses|glasses|"
    r"beard|bowtie|bow\s*tie|cape|wings|halo|horns|googly\s*eyes|eyes|smiley|smile|eyebrows|scarf|tie|"
    r"helmet|party\s*hat|santa\s*hat|cowboy\s*hat|feather|arrow|circle|box|line|label|text|stroke|"
    r"drawing|sketch|position|alignment|zylinder|hut|schnurrbart|monokel|sonnenbrille|brille|krone|"
    r"bart|fliege|fl[uü]gel|heiligenschein|h[oö]rner|schal|helm|feder|pfeil|kreis|linie|zeichnung|skizze)"
)
_DRAW_ADDITIVE_REFINE_RE = re.compile(
    rf"^(?:(?:now|also|and\s+now|jetzt|auch|noch)\s+)?"
    rf"(?:add|put|place|f[uü]ge(?:\s+noch)?|mach(?:e)?\s+noch|"
    rf"give\s+(?:it|him|her|the\s+\w+(?:\s+\w+)?|that\s+\w+|this\s+\w+)(?:\s+(?:also|now))?|"
    rf"gib\s+(?:ihm|ihr|dem\s+\w+|der\s+\w+)(?:\s+(?:noch|auch))?)\s+"
    rf"(?:(?:a|an|some|the|another|einen|eine|ein|noch\s+einen|noch\s+eine|noch\s+ein)\s+)?"
    rf"{_DRAW_OBJECT_NOUN_PART}\b",
    re.IGNORECASE,
)
_DRAW_TARGETED_REFINE_RE = re.compile(
    rf"^(?:fix|adjust|align|reposition|tweak|refine|improve|change|replace|turn|swap|remove|delete|erase|"
    rf"korrigier(?:e)?|verbesser(?:e)?|richte|[aä]nder(?:e)?|ersetz(?:e)?|entfern(?:e)?|l[oö]sch(?:e)?)\s+"
    rf"(?:(?:the|its|his|her|that|this|den|die|das|seinen|seine|ihren|ihre)\s+)?"
    rf"(?:{_DRAW_OBJECT_NOUN_PART}|position|alignment)\b",
    re.IGNORECASE,
)
_DRAW_FRESH_START_RE = re.compile(
    r"\b(?:start\s+over|brand\s+new|from\s+scratch|new\s+drawing|neu\s+anfangen|von\s+vorne)\b",
    re.IGNORECASE,
)


def _step_magnitude(mod: str | None, small: float, normal: float, big: float) -> float:
    m = (mod or "").strip().lower()
    if not m:
        return normal
    if any(k in m for k in ("bit", "little", "slightly", "tiny", "bisschen", "etwas", "leicht", "stück", "stueck")):
        return small
    if any(k in m for k in ("much", "way", "far", "lot", "viel", "weit", "deutlich", "stark")):
        return big
    return normal


def _match_active_drawing_edit_reflex(
    raw_text: str,
    norm: str,
    title: str,
    language_mode: str,
) -> LocalReflexMatch | None:
    """
    Context-gated <5 ms EN + DE drawing edit reflexes and additive-safe refine routing.
    ONLY called when a drawing is currently active or archived within the 5-min auto-restore window.
    """
    low = norm.lower()
    if not low or len(low) > 160 or "?" in raw_text:
        return None
    if _DIRECT_DRAW_REMOTE_RE.search(low) or _NON_DRAWING_EDIT_NOUNS_RE.search(low):
        return None
    if _DRAW_FRESH_START_RE.search(low):
        return None

    detected = "de" if _DIRECT_DRAW_DE_RE.search(low) else "en"
    lang = _resolve_reply_lang(detected, language_mode)
    done_reply = f"Erledigt, {title}." if lang == "de" else f"Done, {title}."

    # 1) Instant undo / redo / pin / unpin (<5 ms)
    if _DRAW_EDIT_UNDO_RE.match(norm):
        return LocalReflexMatch("draw_undo", lang, "modify_drawing", {"action": "undo"}, done_reply)
    if _DRAW_EDIT_REDO_RE.match(norm):
        return LocalReflexMatch("draw_redo", lang, "modify_drawing", {"action": "redo"}, done_reply)
    if _DRAW_EDIT_PIN_RE.match(norm):
        reply = f"Zeichnung angepinnt, {title}." if lang == "de" else f"Drawing pinned, {title}."
        return LocalReflexMatch("draw_pin", lang, "modify_drawing", {"action": "pin"}, reply)
    if _DRAW_EDIT_UNPIN_RE.match(norm):
        reply = f"Fixierung aufgehoben, {title}." if lang == "de" else f"Drawing unpinned, {title}."
        return LocalReflexMatch("draw_unpin", lang, "modify_drawing", {"action": "unpin"}, reply)

    # Reject compound instructions ("make it bigger and red") from simple single-op reflexes
    if not _DRAW_EDIT_COMPOUND_RE.search(low) and "screen" not in low and "bildschirm" not in low:
        # 2) Scale bigger / smaller (<5 ms)
        m_big = _DRAW_EDIT_BIGGER_RE.match(norm)
        if m_big:
            sf = _step_magnitude(m_big.group("mod") or m_big.group("mod_de"), 1.15, 1.25, 1.5)
            return LocalReflexMatch(
                "draw_scale_up",
                lang,
                "modify_drawing",
                {"action": "scale", "shape_id": "all", "scale_factor": sf},
                done_reply,
            )
        m_small = _DRAW_EDIT_SMALLER_RE.match(norm)
        if m_small:
            sf = _step_magnitude(m_small.group("mod") or m_small.group("mod_de"), 0.87, 0.8, 0.65)
            return LocalReflexMatch(
                "draw_scale_down",
                lang,
                "modify_drawing",
                {"action": "scale", "shape_id": "all", "scale_factor": sf},
                done_reply,
            )

        # 3) Move up / down / left / right (<5 ms)
        m_move = _DRAW_EDIT_MOVE_RE.match(norm)
        if m_move:
            verb = m_move.group("verb")
            mod = m_move.group("mod")
            prep = m_move.group("prep")
            direction = m_move.group("dir").lower()
            is_comparative = direction in ("higher", "lower", "höher", "hoeher", "tiefer")
            # Guard bare single words like "right" / "up" / "left" / "down" unless verb/modifier/prep/comparative is present
            if verb or mod or prep or is_comparative:
                step = _step_magnitude(mod, 35.0, 70.0, 120.0)
                dx, dy = 0.0, 0.0
                if direction in ("up", "upwards", "higher", "oben", "hoch", "höher", "hoeher"):
                    dy = -step
                elif direction in ("down", "downwards", "lower", "unten", "runter", "tiefer"):
                    dy = step
                elif direction in ("left", "links"):
                    dx = -step
                elif direction in ("right", "rechts"):
                    dx = step
                return LocalReflexMatch(
                    "draw_move",
                    lang,
                    "modify_drawing",
                    {"action": "move", "shape_id": "all", "dx": dx, "dy": dy},
                    done_reply,
                )

        # 4) Rotate / tilt left / right (<5 ms)
        m_rot = _DRAW_EDIT_ROTATE_RE.match(norm)
        if m_rot:
            deg_str = m_rot.group("deg1") or m_rot.group("deg2")
            if deg_str:
                deg = max(1.0, min(180.0, float(int(deg_str))))
            else:
                deg = _step_magnitude(m_rot.group("mod"), 8.0, 15.0, 30.0)
            direction = m_rot.group("dir").lower()
            is_left = any(k in direction for k in ("left", "counter", "anti", "ccw", "links", "gegen"))
            signed_deg = -deg if is_left else deg
            return LocalReflexMatch(
                "draw_rotate",
                lang,
                "modify_drawing",
                {"action": "rotate", "shape_id": "all", "angle_deg": signed_deg},
                done_reply,
            )

        # 5) Recolor (<5 ms)
        m_col = _DRAW_EDIT_RECOLOR_RE.match(norm)
        if m_col:
            color_key = m_col.group("color").lower()
            color_val = _DRAW_EDIT_COLOR_MAP.get(color_key)
            if color_val:
                return LocalReflexMatch(
                    "draw_recolor",
                    lang,
                    "modify_drawing",
                    {"action": "restyle", "shape_id": "all", "color": color_val},
                    done_reply,
                )

    # 6) Additive & targeted visual edit phrases -> route to modify_drawing(action='refine') preserving existing shapes!
    if _DRAW_ADDITIVE_REFINE_RE.search(low) or _DRAW_TARGETED_REFINE_RE.search(low):
        clean_prompt = re.sub(
            r"^(?:hey jarvis|ok jarvis|okay jarvis|hallo jarvis|jarvis)[,!.?\s]+",
            "",
            raw_text.strip(),
            flags=re.IGNORECASE,
        )
        clean_prompt = re.sub(r"\bchop\s+hat\b", "top hat", clean_prompt, flags=re.IGNORECASE).strip() or raw_text.strip()
        return LocalReflexMatch(
            intent="modify_drawing_refine",
            language=lang,
            tool_name="modify_drawing",
            tool_args={"action": "refine", "prompt": clean_prompt},
            reply=done_reply,
        )

    return None


def _match_direct_draw_reflex(
    raw_text: str,
    norm: str,
    title: str,
    language_mode: str,
) -> LocalReflexMatch | None:
    low = norm.lower()
    if len(low) < 6 or len(low) > 160 or "?" in raw_text:
        return None
    if _DIRECT_DRAW_REMOTE_RE.search(low):
        return None
    if any(cue in low for cue in _DRAW_FORBIDDEN_CUES):
        return None
    if not (
        _DIRECT_DRAW_VERB_RE.search(low)
        or _DIRECT_DRAW_GIVE_RE.search(low)
        or _DIRECT_DRAW_PUT_RE.search(low)
        or _DIRECT_DRAW_MARK_RE.search(low)
    ):
        return None
    clean_prompt = re.sub(
        r"^(?:hey jarvis|ok jarvis|okay jarvis|hallo jarvis|jarvis)[,!.?\s]+",
        "",
        raw_text.strip(),
        flags=re.IGNORECASE,
    )
    clean_prompt = re.sub(r"\bchop\s+hat\b", "top hat", clean_prompt, flags=re.IGNORECASE).strip() or raw_text.strip()
    detected = "de" if _DIRECT_DRAW_DE_RE.search(low) else "en"
    lang = _resolve_reply_lang(detected, language_mode)
    reply = f"Erledigt, {title}." if lang == "de" else f"Done, {title}."
    return LocalReflexMatch(
        intent="draw_on_screen",
        language=lang,
        tool_name="draw_on_screen",
        tool_args={"prompt": clean_prompt, "inspect_screen": True},
        reply=reply,
    )


def match_local_reflex(
    text: str,
    user_title: str = "Sir",
    language_mode: str = "BILINGUAL_EN_DE",
    has_active_drawing: bool = False,
    has_recent_archived_drawing: bool = False,
) -> LocalReflexMatch | None:
    """
    Matches unambiguous Tier 0 EN/DE commands without invoking any cloud LLM.
    Returns None if the prompt is compound, cross-device, or requires LLM reasoning.
    When `has_active_drawing` or `has_recent_archived_drawing` is True, unlocks context-gated
    <5 ms drawing edit reflexes and additive-safe `modify_drawing(action='refine')` routing.
    """
    if not text or len(text) > 160:
        return None
    norm = _normalize_reflex_input(text)
    if not norm:
        return None
    title = (user_title or "Sir").strip() or "Sir"

    if has_active_drawing or has_recent_archived_drawing:
        edit_hit = _match_active_drawing_edit_reflex(text, norm, title, language_mode)
        if edit_hit is not None:
            return edit_hit

    draw_hit = _match_direct_draw_reflex(text, norm, title, language_mode)
    if draw_hit is not None:
        if (has_active_drawing or has_recent_archived_drawing) and re.search(
            r"\b(?:also|now|too|add|another|more|auch|noch|dazu|hinzu)\b",
            norm,
            re.IGNORECASE,
        ):
            return LocalReflexMatch(
                intent="modify_drawing_refine",
                language=draw_hit.language,
                tool_name="modify_drawing",
                tool_args={"action": "refine", "prompt": draw_hit.tool_args["prompt"]},
                reply=draw_hit.reply,
            )
        return draw_hit

    if len(norm) > 90:
        return None
    if _COMPOUND_OR_REMOTE_RE.search(norm):
        return None

    # 1. Volume set X%
    m_de_vol = _DE_VOL_SET_RE.match(norm)
    if m_de_vol:
        lvl = max(0, min(100, int(m_de_vol.group(1))))
        lang = _resolve_reply_lang("de", language_mode)
        reply = (
            f"Lautstärke auf {lvl} Prozent gestellt, {title}."
            if lang == "de"
            else f"Volume set to {lvl} percent, {title}."
        )
        return LocalReflexMatch("volume_set", lang, "pc_set_volume", {"level": lvl}, reply)

    m_en_vol = _EN_VOL_SET_RE.match(norm)
    if m_en_vol:
        lvl = max(0, min(100, int(m_en_vol.group(1))))
        lang = _resolve_reply_lang("en", language_mode)
        reply = (
            f"Lautstärke auf {lvl} Prozent gestellt, {title}."
            if lang == "de"
            else f"Volume set to {lvl} percent, {title}."
        )
        return LocalReflexMatch("volume_set", lang, "pc_set_volume", {"level": lvl}, reply)

    # 2. Volume up / down / mute / unmute
    if _DE_VOL_UP_RE.match(norm):
        lang = _resolve_reply_lang("de", language_mode)
        return LocalReflexMatch(
            "volume_up",
            lang,
            "pc_media_control",
            {"command": "volume_up"},
            f"Lautstärke erhöht, {title}." if lang == "de" else f"Volume turned up, {title}.",
        )
    if _EN_VOL_UP_RE.match(norm):
        lang = _resolve_reply_lang("en", language_mode)
        return LocalReflexMatch(
            "volume_up",
            lang,
            "pc_media_control",
            {"command": "volume_up"},
            f"Lautstärke erhöht, {title}." if lang == "de" else f"Volume turned up, {title}.",
        )

    if _DE_VOL_DOWN_RE.match(norm):
        lang = _resolve_reply_lang("de", language_mode)
        return LocalReflexMatch(
            "volume_down",
            lang,
            "pc_media_control",
            {"command": "volume_down"},
            f"Lautstärke verringert, {title}." if lang == "de" else f"Volume lowered, {title}.",
        )
    if _EN_VOL_DOWN_RE.match(norm):
        lang = _resolve_reply_lang("en", language_mode)
        return LocalReflexMatch(
            "volume_down",
            lang,
            "pc_media_control",
            {"command": "volume_down"},
            f"Lautstärke verringert, {title}." if lang == "de" else f"Volume lowered, {title}.",
        )

    if _DE_VOL_MUTE_RE.match(norm):
        lang = _resolve_reply_lang("de", language_mode)
        return LocalReflexMatch(
            "volume_mute",
            lang,
            "pc_set_volume",
            {"mute": True},
            f"Ton stummgeschaltet, {title}." if lang == "de" else f"Audio muted, {title}.",
        )
    if _EN_VOL_MUTE_RE.match(norm):
        lang = _resolve_reply_lang("en", language_mode)
        return LocalReflexMatch(
            "volume_mute",
            lang,
            "pc_set_volume",
            {"mute": True},
            f"Ton stummgeschaltet, {title}." if lang == "de" else f"Audio muted, {title}.",
        )

    if _DE_VOL_UNMUTE_RE.match(norm):
        lang = _resolve_reply_lang("de", language_mode)
        return LocalReflexMatch(
            "volume_unmute",
            lang,
            "pc_set_volume",
            {"mute": False},
            f"Ton wieder aktiviert, {title}." if lang == "de" else f"Audio unmuted, {title}.",
        )
    if _EN_VOL_UNMUTE_RE.match(norm):
        lang = _resolve_reply_lang("en", language_mode)
        return LocalReflexMatch(
            "volume_unmute",
            lang,
            "pc_set_volume",
            {"mute": False},
            f"Ton wieder aktiviert, {title}." if lang == "de" else f"Audio unmuted, {title}.",
        )

    # 3. Media controls (pause / play / next / previous)
    if _DE_MEDIA_PAUSE_RE.match(norm):
        lang = _resolve_reply_lang("de", language_mode)
        return LocalReflexMatch(
            "media_pause",
            lang,
            "pc_media_control",
            {"command": "pause"},
            f"Musik pausiert, {title}." if lang == "de" else f"Playback paused, {title}.",
        )
    if _EN_MEDIA_PAUSE_RE.match(norm):
        lang = _resolve_reply_lang("en", language_mode)
        return LocalReflexMatch(
            "media_pause",
            lang,
            "pc_media_control",
            {"command": "pause"},
            f"Musik pausiert, {title}." if lang == "de" else f"Playback paused, {title}.",
        )

    if _DE_MEDIA_PLAY_RE.match(norm):
        lang = _resolve_reply_lang("de", language_mode)
        return LocalReflexMatch(
            "media_play",
            lang,
            "pc_media_control",
            {"command": "play"},
            f"Wiedergabe fortgesetzt, {title}." if lang == "de" else f"Playback resumed, {title}.",
        )
    if _EN_MEDIA_PLAY_RE.match(norm):
        lang = _resolve_reply_lang("en", language_mode)
        return LocalReflexMatch(
            "media_play",
            lang,
            "pc_media_control",
            {"command": "play"},
            f"Wiedergabe fortgesetzt, {title}." if lang == "de" else f"Playback resumed, {title}.",
        )

    if _DE_MEDIA_NEXT_RE.match(norm):
        lang = _resolve_reply_lang("de", language_mode)
        return LocalReflexMatch(
            "media_next",
            lang,
            "pc_media_control",
            {"command": "next"},
            f"Nächster Titel, {title}." if lang == "de" else f"Skipped to the next track, {title}.",
        )
    if _EN_MEDIA_NEXT_RE.match(norm):
        lang = _resolve_reply_lang("en", language_mode)
        return LocalReflexMatch(
            "media_next",
            lang,
            "pc_media_control",
            {"command": "next"},
            f"Nächster Titel, {title}." if lang == "de" else f"Skipped to the next track, {title}.",
        )

    if _DE_MEDIA_PREV_RE.match(norm):
        lang = _resolve_reply_lang("de", language_mode)
        return LocalReflexMatch(
            "media_previous",
            lang,
            "pc_media_control",
            {"command": "previous"},
            f"Vorheriger Titel, {title}." if lang == "de" else f"Returned to the previous track, {title}.",
        )
    if _EN_MEDIA_PREV_RE.match(norm):
        lang = _resolve_reply_lang("en", language_mode)
        return LocalReflexMatch(
            "media_previous",
            lang,
            "pc_media_control",
            {"command": "previous"},
            f"Vorheriger Titel, {title}." if lang == "de" else f"Returned to the previous track, {title}.",
        )

    # 4. Lock PC
    if _DE_LOCK_RE.match(norm):
        lang = _resolve_reply_lang("de", language_mode)
        return LocalReflexMatch(
            "lock_pc",
            lang,
            "pc_lock",
            {},
            f"Bildschirm gesperrt, {title}." if lang == "de" else f"Workstation locked, {title}.",
        )
    if _EN_LOCK_RE.match(norm):
        lang = _resolve_reply_lang("en", language_mode)
        return LocalReflexMatch(
            "lock_pc",
            lang,
            "pc_lock",
            {},
            f"Bildschirm gesperrt, {title}." if lang == "de" else f"Workstation locked, {title}.",
        )

    # 5. Current time
    if _DE_TIME_RE.match(norm):
        lang = _resolve_reply_lang("de", language_mode)
        return LocalReflexMatch("time", lang, None, {}, _format_time_reply(lang, title))
    if _EN_TIME_RE.match(norm):
        lang = _resolve_reply_lang("en", language_mode)
        return LocalReflexMatch("time", lang, None, {}, _format_time_reply(lang, title))

    # 6. Battery status
    if _DE_BATTERY_RE.match(norm):
        lang = _resolve_reply_lang("de", language_mode)
        return LocalReflexMatch("battery", lang, None, {}, _format_battery_reply(lang, title))
    if _EN_BATTERY_RE.match(norm):
        lang = _resolve_reply_lang("en", language_mode)
        return LocalReflexMatch("battery", lang, None, {}, _format_battery_reply(lang, title))

    return None


async def execute_local_reflex(
    match: LocalReflexMatch,
    registry: ToolRegistry,
    tool_ctx: ToolContext,
    user_title: str = "Sir",
) -> str:
    """Executes a matched Tier 0 local reflex immediately (<50 ms) and returns the localized spoken reply."""
    title = (user_title or "Sir").strip() or "Sir"
    if match.intent == "time":
        return _format_time_reply(match.language, title)
    if match.intent == "battery":
        return _format_battery_reply(match.language, title)
    if match.tool_name:
        tool = registry.get(match.tool_name)
        if tool is not None:
            res = await tool.execute(match.tool_args, tool_ctx)
            if not res.success:
                return res.output
    return match.reply
