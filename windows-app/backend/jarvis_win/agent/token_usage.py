"""Token pricing, currency conversion (EUR default / USD / GBP), usage extraction, and global sink hook."""

from __future__ import annotations

import logging
import threading
import urllib.parse
from typing import Any, Callable

log = logging.getLogger("jarvis.tokens")

CURRENCY_META: dict[str, dict[str, Any]] = {
    "EUR": {"code": "EUR", "symbol": "€", "rate": 0.92, "name": "Euro"},
    "USD": {"code": "USD", "symbol": "$", "rate": 1.00, "name": "US Dollar"},
    "GBP": {"code": "GBP", "symbol": "£", "rate": 0.79, "name": "British Pound"},
}

TokenUsageCallback = Callable[[dict[str, Any]], None]

_SINK_LOCK = threading.RLock()
_TOKEN_USAGE_SINK: TokenUsageCallback | None = None


def normalize_currency(raw: str | None) -> str:
    """Normalizes a currency code to 'EUR' | 'USD' | 'GBP', defaulting to 'EUR'."""
    norm = str(raw or "").strip().upper()
    return norm if norm in CURRENCY_META else "EUR"


def convert_usd(cost_usd: float, currency: str = "EUR") -> float:
    """Converts a USD spend amount into the target currency ('EUR' | 'USD' | 'GBP')."""
    code = normalize_currency(currency)
    rate = float(CURRENCY_META[code]["rate"])
    usd = max(0.0, float(cost_usd or 0.0))
    return usd * rate


def format_currency_amount(cost_usd: float, currency: str = "EUR") -> str:
    """
    Converts USD spend to the target currency and formats with currency symbol:
      - 4 decimals if < 0.01 (e.g. €0.0000, €0.0042)
      - 3 decimals if < 1.00 (e.g. €0.185)
      - 2 decimals if >= 1.00 (e.g. €2.45)
    """
    code = normalize_currency(currency)
    symbol = str(CURRENCY_META[code]["symbol"])
    amount = convert_usd(cost_usd, code)
    if amount < 0.01:
        return f"{symbol}{amount:.4f}"
    if amount < 1.00:
        return f"{symbol}{amount:.3f}"
    return f"{symbol}{amount:.2f}"


def is_local_openai_endpoint(base_url: str | None) -> bool:
    """Returns True if an OpenAI-compatible base_url points to a local host (e.g. Ollama / LM Studio)."""
    raw = (base_url or "").strip()
    if not raw:
        return False
    try:
        parsed = urllib.parse.urlparse(raw if "://" in raw else f"http://{raw}")
        host = (parsed.hostname or "").strip().lower()
        return host in ("localhost", "127.0.0.1", "::1", "0.0.0.0")
    except Exception:
        low = raw.lower()
        return "localhost" in low or "127.0.0.1" in low


def resolve_model_pricing_usd(model: str, is_local_endpoint: bool = False) -> tuple[float, float, float]:
    """
    Returns (input_per_1m_usd, output_per_1m_usd, cached_input_per_1m_usd) for the given model.
    Local endpoints (Ollama / LM Studio / localhost) always resolve to (0.0, 0.0, 0.0).
    """
    if is_local_endpoint:
        return (0.0, 0.0, 0.0)
    low = str(model or "").strip().lower().removeprefix("models/")
    if "carbon" in low:
        return (4.00, 20.00, 0.40)
    if "neon" in low:
        return (3.00, 15.00, 0.30)
    if "hydrogen" in low:
        return (1.50, 7.50, 0.15)
    if "gemini-4-live" in low:
        return (1.50, 7.50, 0.15)
    if "3.8-live" in low or "native-audio" in low:
        return (0.75, 3.75, 0.075)
    if "tts" in low:
        return (0.50, 10.00, 0.05)
    if any(k in low for k in ("image-preview", "flash-image", "image-generation")):
        return (0.50, 30.00, 0.05)
    if "flash-lite" in low:
        return (0.30, 2.50, 0.03)
    if "flash" in low:
        return (0.75, 3.75, 0.075)
    if "-pro" in low:
        return (2.00, 12.00, 0.20)
    if "gpt-4o-mini" in low:
        return (0.15, 0.60, 0.075)
    if "gpt-4o" in low:
        return (2.50, 10.00, 1.25)
    return (1.00, 5.00, 0.10)


def extract_gemini_usage(payload: dict[str, Any]) -> tuple[int, int, int, int] | None:
    """
    Extracts (prompt_tokens, cached_tokens, output_non_thought_tokens, thought_tokens)
    from a Gemini REST/SSE/Live response payload without double-counting thinking tokens.
    Returns None if no usage counts > 0 are present.
    """
    if not isinstance(payload, dict):
        return None
    meta = payload.get("usageMetadata")
    if not isinstance(meta, dict):
        if any(
            k in payload
            for k in (
                "promptTokenCount",
                "candidatesTokenCount",
                "responseTokenCount",
                "thoughtsTokenCount",
                "totalTokenCount",
                "cachedContentTokenCount",
            )
        ):
            meta = payload
        else:
            return None

    prompt = max(0, int(meta.get("promptTokenCount") or 0))
    cached = max(0, int(meta.get("cachedContentTokenCount") or 0))
    cand = max(0, int(meta.get("candidatesTokenCount") or meta.get("responseTokenCount") or 0))
    thoughts = max(0, int(meta.get("thoughtsTokenCount") or 0))
    total = max(0, int(meta.get("totalTokenCount") or 0))

    if total > 0 and (prompt + cand) >= total and thoughts > 0:
        output_non_thought = max(0, cand - thoughts)
        thought_tokens = thoughts
    else:
        output_non_thought = cand
        thought_tokens = thoughts

    if (prompt + cached + output_non_thought + thought_tokens) <= 0:
        return None
    return (prompt, cached, output_non_thought, thought_tokens)


def extract_openai_usage(payload: dict[str, Any]) -> tuple[int, int, int, int] | None:
    """
    Extracts (prompt_tokens, cached_tokens, output_non_thought_tokens, thought_tokens)
    from an OpenAI-compatible response/SSE chunk's `usage` object.
    """
    if not isinstance(payload, dict):
        return None
    usage = payload.get("usage")
    if not isinstance(usage, dict):
        return None

    prompt = max(0, int(usage.get("prompt_tokens") or 0))
    completion = max(0, int(usage.get("completion_tokens") or 0))
    prompt_details = usage.get("prompt_tokens_details")
    cached = max(0, int((prompt_details or {}).get("cached_tokens") or 0)) if isinstance(prompt_details, dict) else 0
    comp_details = usage.get("completion_tokens_details")
    reasoning = (
        max(0, int((comp_details or {}).get("reasoning_tokens") or 0)) if isinstance(comp_details, dict) else 0
    )
    output_non_thought = max(0, completion - reasoning) if reasoning > 0 and completion >= reasoning else completion
    if (prompt + cached + output_non_thought + reasoning) <= 0:
        return None
    return (prompt, cached, output_non_thought, reasoning)


def calculate_cost_usd(
    model: str,
    prompt_tokens: int,
    output_tokens: int,
    thought_tokens: int = 0,
    cached_tokens: int = 0,
    is_local_endpoint: bool = False,
) -> float:
    """Calculates USD cost for a single API request/turn given separated prompt, cached, output, and thought tokens."""
    if is_local_endpoint:
        return 0.0
    in_rate, out_rate, cached_rate = resolve_model_pricing_usd(model, is_local_endpoint=False)
    p = max(0, int(prompt_tokens or 0))
    c = max(0, int(cached_tokens or 0))
    o = max(0, int(output_tokens or 0))
    th = max(0, int(thought_tokens or 0))

    uncached_in = max(0, p - c) if p >= c else 0
    cached_in = c
    billable_out = o + th

    cost = (
        (uncached_in * in_rate)
        + (cached_in * cached_rate)
        + (billable_out * out_rate)
    ) / 1_000_000.0
    return max(0.0, cost)


def register_token_usage_sink(callback: TokenUsageCallback | None) -> TokenUsageCallback | None:
    """Thread-safely registers (or clears with None) the global token-usage reporting sink."""
    global _TOKEN_USAGE_SINK
    with _SINK_LOCK:
        prev = _TOKEN_USAGE_SINK
        _TOKEN_USAGE_SINK = callback
        return prev


def unregister_token_usage_sink(callback: TokenUsageCallback) -> None:
    """Thread-safely unregisters `callback` only if it is still the active sink."""
    global _TOKEN_USAGE_SINK
    with _SINK_LOCK:
        if _TOKEN_USAGE_SINK is callback:
            _TOKEN_USAGE_SINK = None


def emit_token_usage(
    model: str,
    prompt_tokens: int,
    output_tokens: int,
    thought_tokens: int = 0,
    cached_tokens: int = 0,
    is_local_endpoint: bool = False,
) -> float:
    """Calculates USD cost and delivers a normalized usage event to the registered sink (if any)."""
    p = max(0, int(prompt_tokens or 0))
    o = max(0, int(output_tokens or 0))
    th = max(0, int(thought_tokens or 0))
    c = max(0, int(cached_tokens or 0))
    if (p + o + th + c) <= 0:
        return 0.0
    clean_model = str(model or "unknown").strip().removeprefix("models/") or "unknown"
    cost_usd = calculate_cost_usd(
        model=clean_model,
        prompt_tokens=p,
        output_tokens=o,
        thought_tokens=th,
        cached_tokens=c,
        is_local_endpoint=is_local_endpoint,
    )
    with _SINK_LOCK:
        sink = _TOKEN_USAGE_SINK
    if sink is not None:
        try:
            sink(
                {
                    "model": clean_model,
                    "prompt_tokens": p,
                    "output_tokens": o,
                    "thought_tokens": th,
                    "cached_tokens": c,
                    "cost_usd": cost_usd,
                    "is_local_endpoint": bool(is_local_endpoint),
                }
            )
        except Exception:
            log.debug("Token usage sink error ignored", exc_info=True)
    return cost_usd
