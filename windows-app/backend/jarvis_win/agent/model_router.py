"""
J.A.R.V.I.S. v5.7.0 — Automatic Multi-Tier Model Router.

Live-verified Gemini 4 model tiers (NEVER auto-routes to deprecated gemini-4-argon):
  - FAST     -> user primary model (default gemini-4-hydrogen, LOW; upgrades flash-lite -> gemini-4-hydrogen LOW for Vision draw/project)
  - DEEP     -> settings.strong_model (default gemini-4-neon, MEDIUM)
  - FRONTIER -> gemini-4-carbon (MEDIUM)
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from enum import Enum

from ..config import JarvisWinSettings
from .gemini_client import resolve_thinking_level

FAST_VISION_MODEL = "gemini-4-hydrogen"
DEFAULT_DEEP_MODEL = "gemini-4-neon"
FRONTIER_MODEL = "gemini-4-carbon"

VALID_TASK_KINDS: tuple[str, ...] = ("chat", "draw", "project", "deep_think")
VALID_COMPLEXITIES: tuple[str, ...] = ("auto", "simple", "complex", "deep", "frontier")


class ModelTier(str, Enum):
    FAST = "fast"
    DEEP = "deep"
    FRONTIER = "frontier"

    def __str__(self) -> str:
        return self.value


@dataclass
class ModelRouteDecision:
    tier: str
    model: str
    thinking_level: str
    reason: str


# Tier 3 — FRONTIER triggers (EN + DE): formal proofs, frontier math/physics, deep systems/security, explicit Carbon requests
_FRONTIER_TRIGGERS_RE = re.compile(
    r"(?:"
    # Formal proofs / theorems / derivations
    r"\b(?:prove|formal\s+proof|proof\s+of|theorem|lemma|corollary|derive|derivation|"
    r"mathematical\s+induction|proof\s+by\s+contradiction|"
    r"beweise|mathematischer\s+beweis|herleiten|herleitung|satz\s+von)\b|"
    # Frontier math & physics
    r"\b(?:differential\s+equation|partial\s+differential|eigenvalue|eigenvector|"
    r"quantum|relativity|schr[oö]dinger|navier[\s-]stokes|maxwell(?:'s)?\s+equations?|"
    r"lagrangian|hamiltonian|tensor\s+calculus|riemann|galois|stochastic\s+calculus|"
    r"fourier\s+transform|differentialgleichung|eigenwert|quantenmechanik|quanten|"
    r"relativit[aä]tstheorie)\b|"
    # Deep algorithms / distributed systems / security audits
    r"\b(?:distributed\s+systems?|consensus\s+algorithm|raft\s+consensus|paxos|byzantine|"
    r"np[\s-](?:hard|complete)|complexity\s+proof|formal\s+verification|security\s+audit|"
    r"vulnerability\s+audit|cryptographic\s+proof|zero[\s-]knowledge|side[\s-]channel|"
    r"exploit\s+analysis|verteilte\s+systeme|sicherheitsaudit|kryptographi\w*)\b|"
    # Explicit user requests for Carbon / Frontier
    r"\b(?:use\s+carbon|gemini[\s-]?4[\s-]?carbon|frontier\s+model|think\s+very\s+deeply|"
    r"maximum\s+reasoning|deepest\s+reasoning|nutze\s+carbon|verwende\s+carbon|"
    r"benutze\s+carbon|denke\s+sehr\s+tief|tiefstes\s+denken|frontier[\s-]modell)\b"
    r")",
    re.IGNORECASE,
)

# Tier 2 — DEEP triggers (EN + DE): coding/debugging/architecture, difficult science/academic questions, multi-step planning
_DEEP_REASONING_RE = re.compile(
    r"\b(?:"
    # Coding / debugging / refactor / architecture / SQL / regex
    r"debug|debugging|refactor|refactoring|stack\s*trace|traceback|exception|architecture|"
    r"algorithm|optimize|benchmark|implement|code\s+review|unit\s+test|bug\s*fix|root\s+cause|"
    r"memory\s+leak|deadlock|concurrency|sql\s+query|sql|regex|regular\s+expression|"
    r"write\s+(?:a\s+)?(?:python\s+|typescript\s+|javascript\s+|rust\s+|kotlin\s+|swift\s+|powershell\s+)?(?:script|code|function|class|program)|"
    r"debuggen|refaktor\w*|architektur|fehlermeldung|code\s+schreiben|skript\s+schreiben|programmieren|"
    # Scientific / explanatory / academic depth
    r"explain\s+how|explain\s+why|why\s+does|how\s+does|compare\s+and\s+contrast|"
    r"pros\s+and\s+cons|trade[\s-]?offs|analyze\s+in\s+detail|deep\s+dive|explain\s+in\s+detail|"
    r"calculate|thermodynamics|photosynthesis|biochemistry|electromagnetism|"
    r"erkl[aä]re|warum|wieso|berechne|analysiere|vergleiche|vor-\s*und\s+nachteile|detailliert|"
    # Multi-step planning
    r"step[\s-]by[\s-]step|detailed\s+plan|multi[\s-]step|roadmap|"
    r"schritt[\s-]f[uü]r[\s-]schritt|plan\s+erstellen|mehrstufig"
    r")\b",
    re.IGNORECASE,
)

# Tier 2 — Visualisation / sketch / scene projection complexity triggers (EN + DE)
_DEEP_VISUAL_CHAT_RE = re.compile(
    r"\b(?:"
    r"water\s+cycle|wasserkreislauf|project\s+onto|projiziere|sketch|skizziere|skizze|"
    r"diagram|diagramm|flowchart|flussdiagramm|anatomy|anatomie|circuit|schaltkreis|schaltplan|"
    r"schematic|explain\s+visually|erkl[aä]re\s+visuell|zeichne|visualisiere|visualize|"
    r"infographic|blueprint|mind\s*map|solar\s+system|sonnensystem|ecosystem|evaporation|verdunstung|"
    r"text\s*box(?:es)?|textfeld(?:er)?|sticky\s*note|notiz(?:en)?"
    r")\b",
    re.IGNORECASE,
)

# Complex draw triggers (v6.3.0: quick marks & simple sketches like hat/circle/arrow/underline/person/object
# stay FAST on gemini-4-hydrogen LOW; genuinely multi-part scientific diagrams, processes, flowcharts, anatomy,
# circuits, blueprints, water cycle, mind map, infographic, text boxes, and worksheet filling upgrade to DEEP)
_COMPLEX_DRAW_RE = re.compile(
    r"\b(?:"
    r"water\s+cycle|wasserkreislauf|project(?:\s+onto)?|projiziere|"
    r"diagram|diagramm|flowchart|flussdiagramm|anatomy|anatomie|circuit|schaltkreis|schaltplan|"
    r"schematic|explain(?:\s+visually)?|erkl[aä]re(?:\s+visuell)?|cycle|kreislauf|process|prozess|"
    r"architecture|architektur|infographic|blueprint|mind\s*map|solar\s+system|sonnensystem|"
    r"ecosystem|evaporation|condensation|precipitation|runoff|verdunstung|niederschlag|"
    r"swirls|multi[\s-]part|step[\s-]by[\s-]step|schritt[\s-]f[uü]r[\s-]schritt|detailed|detailliert|"
    r"graph|chart|plot|timeline|layers|map|karte|"
    r"worksheet|worksheets|arbeitsblatt|arbeitsbl[aä]tter|"
    r"fill(?:\s+(?:in|out))?|ausf[uü]llen|ausf[uü]lle|answer|answers|antwort|antworten|"
    r"text\s*box(?:es)?|textfeld(?:er)?|notiz(?:en)?|sticky\s*note"
    r")\b",
    re.IGNORECASE,
)

# Quick simple screen mark triggers (under 95 chars with no complex keywords -> FAST gemini-4-hydrogen LOW)
_SIMPLE_DRAW_RE = re.compile(
    r"\b(?:"
    r"circle|underline|box|highlight|highlighter|point\s+to|arrow\s+to|mark|markiere|"
    r"umkreise|unterstreiche|zeige\s+auf|einrahmen|rahmen|pfeil"
    r")\b",
    re.IGNORECASE,
)


def _sanitize_live_model(raw_model: str | None, fallback: str) -> str:
    """Strips models/ prefix and NEVER permits deprecated gemini-4-argon (HTTP 404)."""
    clean = (raw_model or "").strip().removeprefix("models/").strip()
    if not clean or "argon" in clean.lower():
        return fallback
    return clean


def _resolve_fast_decision(settings: JarvisWinSettings, task_kind: str, reason: str) -> ModelRouteDecision:
    primary = _sanitize_live_model(getattr(settings, "gemini_model", None), FAST_VISION_MODEL)
    if task_kind == "draw" or (task_kind == "project" and "flash-lite" in primary.lower()):
        return ModelRouteDecision(
            tier=ModelTier.FAST.value,
            model=FAST_VISION_MODEL,
            thinking_level="LOW",
            reason=(
                f"{reason} (vision accuracy upgrade off flash-lite)"
                if "flash-lite" in primary.lower()
                else f"{reason} (fast hydrogen draw pass1)"
            ),
        )
    lvl = resolve_thinking_level(primary, getattr(settings, "thinking_level", None))
    return ModelRouteDecision(
        tier=ModelTier.FAST.value,
        model=primary,
        thinking_level=lvl,
        reason=reason,
    )


def _resolve_deep_decision(settings: JarvisWinSettings, reason: str) -> ModelRouteDecision:
    deep_model = _sanitize_live_model(getattr(settings, "strong_model", None), DEFAULT_DEEP_MODEL)
    return ModelRouteDecision(
        tier=ModelTier.DEEP.value,
        model=deep_model,
        thinking_level="MEDIUM",
        reason=reason,
    )


def _resolve_frontier_decision(reason: str) -> ModelRouteDecision:
    return ModelRouteDecision(
        tier=ModelTier.FRONTIER.value,
        model=FRONTIER_MODEL,
        thinking_level="MEDIUM",
        reason=reason,
    )


def route_model_for_task(
    text: str,
    settings: JarvisWinSettings,
    task_kind: str = "chat",
    requested_complexity: str = "auto",
) -> ModelRouteDecision:
    """
    Automatically selects FAST (primary / gemini-4-hydrogen LOW), DEEP (gemini-4-neon MEDIUM),
    or FRONTIER (gemini-4-carbon MEDIUM) based on task_kind, requested_complexity, and bilingual
    EN/DE complexity signals. Never routes to deprecated gemini-4-argon.
    """
    kind = (task_kind or "chat").strip().lower()
    if kind not in VALID_TASK_KINDS:
        kind = "chat"

    comp = (requested_complexity or "auto").strip().lower()
    if comp not in VALID_COMPLEXITIES:
        comp = "auto"

    clean = (text or "").strip()

    # Non-Gemini provider only applies to standard chat turns
    if kind == "chat" and (getattr(settings, "provider", "GEMINI") or "GEMINI").upper() != "GEMINI":
        return _resolve_fast_decision(settings, kind, "non-Gemini provider")

    # Explicit complexity overrides
    if comp == "frontier":
        return _resolve_frontier_decision(f"explicit frontier complexity ({kind})")
    if comp in ("complex", "deep"):
        return _resolve_deep_decision(settings, f"explicit {comp} complexity ({kind})")
    if comp == "simple":
        return _resolve_fast_decision(settings, kind, f"explicit simple complexity ({kind})")

    # --- Automatic routing (comp == "auto") ---

    if kind == "deep_think":
        if clean and _FRONTIER_TRIGGERS_RE.search(clean):
            return _resolve_frontier_decision("frontier math/proof/systems/explicit trigger in deep_think")
        return _resolve_deep_decision(settings, "default deep_think specialist tier")

    if kind == "project":
        if clean and _FRONTIER_TRIGGERS_RE.search(clean):
            return _resolve_frontier_decision("frontier reasoning/visual complexity in project_on_screen")
        return _resolve_deep_decision(settings, "default scene-aware holographic projection tier")

    if kind == "draw":
        if not clean:
            return _resolve_fast_decision(settings, kind, "direct vector shapes")
        if _FRONTIER_TRIGGERS_RE.search(clean):
            return _resolve_frontier_decision("frontier complexity trigger in draw_on_screen")
        if _COMPLEX_DRAW_RE.search(clean) or _DEEP_REASONING_RE.search(clean):
            return _resolve_deep_decision(settings, "complex sketch / diagram / scene drawing")
        if len(clean) >= 95:
            return _resolve_deep_decision(settings, "multi-part detailed screen drawing (>= 95 chars)")
        if _SIMPLE_DRAW_RE.search(clean):
            return _resolve_fast_decision(settings, kind, "quick simple screen mark")
        return _resolve_fast_decision(settings, kind, "concise screen drawing")

    # kind == "chat" (auto)
    if not getattr(settings, "auto_escalate_strong_model", True):
        return _resolve_fast_decision(settings, kind, "auto_escalate_strong_model disabled")

    if not clean:
        return _resolve_fast_decision(settings, kind, "empty prompt")

    cur_primary = _sanitize_live_model(getattr(settings, "gemini_model", None), FAST_VISION_MODEL).lower()

    if _FRONTIER_TRIGGERS_RE.search(clean):
        if "carbon" in cur_primary:
            return _resolve_fast_decision(settings, kind, "primary already on gemini-4-carbon")
        return _resolve_frontier_decision("frontier proof/math/physics/systems/explicit trigger")

    if len(clean) > 200 or _DEEP_REASONING_RE.search(clean) or _DEEP_VISUAL_CHAT_RE.search(clean):
        if "neon" in cur_primary or "carbon" in cur_primary:
            return _resolve_fast_decision(settings, kind, "primary already on strong model")
        reason = "long complex prompt (> 200 chars)" if len(clean) > 200 else "coding/science/planning/visual complexity trigger"
        return _resolve_deep_decision(settings, reason)

    return _resolve_fast_decision(settings, kind, "everyday fast turn")
