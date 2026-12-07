"""
Async Gemini 4 multimodal SSE client (direct audio/wav + image/jpeg + Google Search Grounding
+ thinkingConfig + thoughtSignature raw parts preservation) with OpenAI-compatible fallback.
"""

from __future__ import annotations

import base64
import inspect
import json
import logging
import uuid
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

import httpx

from ..tools.base import ToolSpec
from .token_usage import (
    emit_token_usage,
    extract_gemini_usage,
    extract_openai_usage,
    is_local_openai_endpoint,
)

log = logging.getLogger("jarvis.llm")

GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
VALID_THINKING_LEVELS = ("MINIMAL", "LOW", "MEDIUM")
AI_IMAGE_EDIT_MODELS: tuple[str, ...] = (
    "gemini-3.1-flash-image-preview",
    "gemini-2.5-flash-image",
    "gemini-2.0-flash-preview-image-generation",
)
_CACHED_AI_IMAGE_MODEL: str | None = None


def supports_minimal_thinking(model: str) -> bool:
    """Only Flash-Lite models accept thinkingLevel='MINIMAL'; Gemini 4 models require LOW/MEDIUM/HIGH."""
    return "flash-lite" in (model or "").strip().lower()


def resolve_thinking_level(model: str, thinking_level: str | None = None) -> str:
    """
    Resolves Gemini thinkingConfig.thinkingLevel ('MINIMAL' | 'LOW' | 'MEDIUM').
    Clamps 'MINIMAL' -> 'LOW' for models that do not support MINIMAL (e.g. gemini-4-hydrogen/argon/neon/carbon).
    Defaults to 'MINIMAL' for Flash-Lite, 'MEDIUM' for Neon & Carbon, and 'LOW' for Hydrogen & others.
    """
    raw = (thinking_level or "").strip().upper()
    if raw in VALID_THINKING_LEVELS:
        if raw == "MINIMAL" and not supports_minimal_thinking(model):
            return "LOW"
        return raw
    low = (model or "").strip().lower()
    if "neon" in low or "carbon" in low:
        return "MEDIUM"
    if "flash-lite" in low:
        return "MINIMAL"
    return "LOW"


def _effective_max_output_tokens(model: str, thinking_level: str, requested: int) -> int:
    """
    Computes a safe maxOutputTokens ceiling that accounts for Gemini 4 internal thinking tokens,
    which count against maxOutputTokens.
    """
    req = max(256, int(requested))
    low_model = (model or "").strip().lower()
    lvl = (thinking_level or "").strip().upper()
    if lvl == "MEDIUM" or "neon" in low_model or "carbon" in low_model:
        if req >= 8192 and "carbon" in low_model:
            return max(12288, req)
        return max(8192, req)
    if lvl == "LOW" or "hydrogen" in low_model:
        return max(4096, req)
    return max(2048, req)


def _has_function_response(entry: dict[str, Any]) -> bool:
    if entry.get("role") != "user":
        return False
    parts = entry.get("parts") or []
    return any(isinstance(p, dict) and "functionResponse" in p for p in parts)


def _has_function_call(entry: dict[str, Any]) -> bool:
    if entry.get("role") != "model":
        return False
    parts = entry.get("parts") or []
    return any(isinstance(p, dict) and "functionCall" in p for p in parts)


def _strip_dangling_function_calls(entry: dict[str, Any]) -> dict[str, Any] | None:
    """Strips unanswered functionCall parts from a model turn; drops the turn if no non-thought parts remain."""
    parts = [dict(p) for p in (entry.get("parts") or []) if isinstance(p, dict) and "functionCall" not in p]
    has_non_thought = any(
        (bool(p.get("text")) and not bool(p.get("thought", False)))
        or "inlineData" in p
        or "fileData" in p
        for p in parts
    )
    if not has_non_thought:
        return None
    return {"role": "model", "parts": parts}


def _sanitize_gemini_contents(contents: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """
    Sanitizes Gemini `contents` turns to prevent HTTP 400 turn-order violations
    (leading model/functionCall turns, orphaned functionResponse turns, unanswered functionCalls
    followed by plain user turns, and consecutive plain user turns).
    """
    if not contents:
        return []

    # 1. Drop leading entries until contents[0] is a plain user turn without functionResponse
    start_idx = 0
    while start_idx < len(contents):
        ent = contents[start_idx]
        if ent.get("role") == "user" and not _has_function_response(ent) and (ent.get("parts") or []):
            break
        start_idx += 1
    if start_idx >= len(contents):
        return []

    # 2. Walk remaining entries enforcing valid functionCall / functionResponse / role pairing
    kept: list[dict[str, Any]] = []
    for raw_ent in contents[start_idx:]:
        role = raw_ent.get("role")
        parts = [dict(p) for p in (raw_ent.get("parts") or []) if isinstance(p, dict)]
        if not parts:
            continue
        ent = {"role": role, "parts": parts}

        if _has_function_response(ent):
            if kept and _has_function_call(kept[-1]):
                kept.append(ent)
            elif kept and _has_function_response(kept[-1]):
                kept[-1]["parts"].extend(parts)
            continue

        # Next entry is NOT a functionResponse user turn -> clean any dangling functionCall on previous model turn
        if kept and _has_function_call(kept[-1]):
            cleaned_prev = _strip_dangling_function_calls(kept[-1])
            if cleaned_prev is None:
                kept.pop()
            else:
                kept[-1] = cleaned_prev

        if role == "user":
            if kept and kept[-1].get("role") == "user" and not _has_function_response(kept[-1]):
                kept[-1]["parts"].extend(parts)
            else:
                kept.append(ent)
        elif role == "model":
            if kept and kept[-1].get("role") == "model":
                if _has_function_call(ent):
                    cleaned_cur = _strip_dangling_function_calls(ent)
                    if cleaned_cur is not None:
                        kept[-1]["parts"].extend(cleaned_cur["parts"])
                else:
                    kept[-1]["parts"].extend(parts)
            elif kept and kept[-1].get("role") == "user":
                kept.append(ent)

    return kept


@dataclass
class ToolCall:
    id: str
    name: str
    arguments: dict[str, Any]
    thought_signature: str | None = None


@dataclass
class LlmMessage:
    role: str  # "user" | "assistant" | "tool"
    content: str = ""
    audio_wav: bytes | None = None
    tool_calls: list[ToolCall] = field(default_factory=list)
    raw_gemini_parts: list[dict[str, Any]] | None = None
    tool_name: str = ""
    tool_call_id: str = ""


@dataclass
class LlmResponse:
    text: str = ""
    tool_calls: list[ToolCall] = field(default_factory=list)
    raw_gemini_parts: list[dict[str, Any]] | None = None


def _to_gemini_schema(schema: dict[str, Any]) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for k, v in schema.items():
        if k == "type" and isinstance(v, str):
            out[k] = v.upper()
        elif k == "properties" and isinstance(v, dict):
            out[k] = {pk: _to_gemini_schema(pv) for pk, pv in v.items()}
        else:
            out[k] = v
    return out


class GeminiClient:
    """Async Gemini 3.x / 4 REST + SSE client matching Android GeminiLlmClient.kt."""

    def __init__(
        self,
        api_key: str,
        model: str = "gemini-4-hydrogen",
        base_url: str = GEMINI_BASE_URL,
        thinking_level: str | None = None,
    ) -> None:
        self.api_key = api_key.strip()
        self.model = model.strip().removeprefix("models/") or "gemini-4-hydrogen"
        self.base_url = base_url.rstrip("/")
        self.thinking_level = resolve_thinking_level(self.model, thinking_level)

    def build_request_body(
        self, system_prompt: str, messages: list[LlmMessage], tools: list[ToolSpec]
    ) -> dict[str, Any]:
        contents: list[dict[str, Any]] = []
        for msg in messages:
            if msg.role == "user":
                parts: list[dict[str, Any]] = []
                if msg.audio_wav:
                    parts.append(
                        {
                            "inlineData": {
                                "mimeType": "audio/wav",
                                "data": base64.b64encode(msg.audio_wav).decode("ascii"),
                            }
                        }
                    )
                if msg.content:
                    parts.append({"text": msg.content})
                if parts:
                    contents.append({"role": "user", "parts": parts})
            elif msg.role == "assistant":
                if msg.raw_gemini_parts:
                    parts = [dict(p) for p in msg.raw_gemini_parts]
                else:
                    parts = []
                    if msg.content.strip():
                        parts.append({"text": msg.content})
                    for tc in msg.tool_calls:
                        p: dict[str, Any] = {"functionCall": {"name": tc.name, "args": tc.arguments}}
                        if tc.thought_signature:
                            p["thoughtSignature"] = tc.thought_signature
                        parts.append(p)
                if parts:
                    contents.append({"role": "model", "parts": parts})
            elif msg.role == "tool":
                part = {
                    "functionResponse": {
                        "name": msg.tool_name,
                        "response": {"result": msg.content},
                    }
                }
                if (
                    contents
                    and contents[-1].get("role") == "user"
                    and contents[-1].get("parts")
                    and "functionResponse" in contents[-1]["parts"][0]
                ):
                    contents[-1]["parts"].append(part)
                else:
                    contents.append({"role": "user", "parts": [part]})

        contents = _sanitize_gemini_contents(contents)

        gen_config: dict[str, Any] = {
            "temperature": 0.35,
            "maxOutputTokens": _effective_max_output_tokens(self.model, self.thinking_level, 2048),
        }
        lower = self.model.lower()
        if lower.startswith(("gemini-4", "gemini-3")):
            gen_config["thinkingConfig"] = {"thinkingLevel": self.thinking_level}

        body: dict[str, Any] = {
            "systemInstruction": {"parts": [{"text": system_prompt}]},
            "contents": contents,
            "generationConfig": gen_config,
        }
        if tools:
            body["tools"] = [
                {
                    "functionDeclarations": [
                        {
                            "name": t.name,
                            "description": t.description,
                            "parameters": _to_gemini_schema(t.to_json_schema()),
                        }
                        for t in tools
                    ]
                }
            ]
        return body

    async def complete_streaming(
        self,
        system_prompt: str,
        messages: list[LlmMessage],
        tools: list[ToolSpec],
        on_text_delta: Callable[[str], None] | None = None,
    ) -> LlmResponse:
        url = f"{self.base_url}/models/{self.model}:streamGenerateContent?alt=sse&key={self.api_key}"
        payload = self.build_request_body(system_prompt, messages, tools)

        spoken_parts: list[str] = []
        tool_calls: list[ToolCall] = []
        raw_parts: list[dict[str, Any]] = []
        block_reason = ""
        finish_reason = ""

        async with httpx.AsyncClient(timeout=httpx.Timeout(60.0, connect=15.0)) as client:
            for attempt in range(2):
                spoken_parts = []
                tool_calls = []
                raw_parts = []
                block_reason = ""
                finish_reason = ""
                last_usage_chunk: dict[str, Any] | None = None
                async with client.stream(
                    "POST", url, json=payload, headers={"Accept": "text/event-stream"}
                ) as resp:
                    if resp.status_code >= 400:
                        err_body = (await resp.aread()).decode("utf-8", errors="ignore")
                        low_err = err_body.lower()
                        if (
                            attempt == 0
                            and resp.status_code == 400
                            and "thinking" in low_err
                            and "not supported" in low_err
                            and isinstance(payload.get("generationConfig"), dict)
                            and "thinkingConfig" in payload["generationConfig"]
                        ):
                            cur_lvl = str(payload["generationConfig"]["thinkingConfig"].get("thinkingLevel", "")).upper()
                            if cur_lvl != "LOW":
                                payload["generationConfig"]["thinkingConfig"] = {"thinkingLevel": "LOW"}
                            else:
                                payload["generationConfig"].pop("thinkingConfig", None)
                            log.warning("Retrying %s with fallback thinkingConfig after HTTP 400", self.model)
                            continue
                        raise RuntimeError(f"Gemini API error ({resp.status_code}): {_extract_error(err_body)}")

                    async for line in resp.aiter_lines():
                        if not line.startswith("data:"):
                            continue
                        data_str = line[5:].strip()
                        if not data_str or data_str == "[DONE]":
                            continue
                        try:
                            chunk = json.loads(data_str)
                        except Exception:
                            continue
                        if isinstance(chunk.get("usageMetadata"), dict):
                            last_usage_chunk = chunk
                        cands = chunk.get("candidates") or []
                        if not cands:
                            br = (chunk.get("promptFeedback") or {}).get("blockReason") or ""
                            if br:
                                block_reason = br
                            continue
                        fr = cands[0].get("finishReason")
                        if fr:
                            finish_reason = str(fr).upper()
                        parts = (cands[0].get("content") or {}).get("parts") or []
                        delta_text: list[str] = []
                        for part in parts:
                            raw_parts.append(part)
                            is_thought = bool(part.get("thought", False))
                            txt = part.get("text") or ""
                            if txt and not is_thought:
                                spoken_parts.append(txt)
                                delta_text.append(txt)
                            fn = part.get("functionCall")
                            if isinstance(fn, dict) and fn.get("name"):
                                sig = part.get("thoughtSignature") or part.get("thought_signature")
                                tool_calls.append(
                                    ToolCall(
                                        id=f"gem_{uuid.uuid4().hex[:8]}",
                                        name=str(fn["name"]),
                                        arguments=dict(fn.get("args") or {}),
                                        thought_signature=str(sig) if sig else None,
                                    )
                                )
                        if delta_text and not tool_calls and on_text_delta is not None:
                            on_text_delta("".join(delta_text))

                    if last_usage_chunk is not None:
                        u = extract_gemini_usage(last_usage_chunk)
                        if u is not None:
                            emit_token_usage(
                                self.model,
                                prompt_tokens=u[0],
                                output_tokens=u[2],
                                thought_tokens=u[3],
                                cached_tokens=u[1],
                            )

                    full_text_attempt = "".join(spoken_parts).strip()
                    if (
                        attempt == 0
                        and not full_text_attempt
                        and not tool_calls
                        and finish_reason == "MAX_TOKENS"
                        and isinstance(payload.get("generationConfig"), dict)
                    ):
                        payload["generationConfig"]["thinkingConfig"] = {"thinkingLevel": "LOW"}
                        payload["generationConfig"]["maxOutputTokens"] = max(
                            12288, int(payload["generationConfig"].get("maxOutputTokens") or 0)
                        )
                        log.warning(
                            "Retrying %s complete_streaming with thinkingLevel=LOW & maxOutputTokens=%d after empty MAX_TOKENS",
                            self.model,
                            payload["generationConfig"]["maxOutputTokens"],
                        )
                        continue
                    break

        full_text = "".join(spoken_parts).strip()
        if not full_text and not tool_calls and block_reason:
            return LlmResponse(text=f"Request blocked by Gemini safety filter ({block_reason}).")
        return LlmResponse(
            text=full_text,
            tool_calls=tool_calls,
            raw_gemini_parts=raw_parts if raw_parts else None,
        )

    async def analyze_image(
        self,
        jpeg_bytes: bytes,
        prompt: str,
        system_instruction: str = (
            "You are J.A.R.V.I.S. visual analysis module. Answer accurately and concisely based strictly on the screenshot."
        ),
    ) -> str:
        return await self.analyze_images([("Screen", jpeg_bytes)], prompt, system_instruction)

    async def analyze_images(
        self,
        images: list[tuple[str, bytes]],
        prompt: str,
        system_instruction: str = (
            "You are J.A.R.V.I.S. visual analysis module. Answer accurately and concisely based strictly on the provided desktop screenshots."
        ),
        max_output_tokens: int = 2048,
        response_mime_type: str | None = None,
    ) -> str:
        url = f"{self.base_url}/models/{self.model}:generateContent?key={self.api_key}"
        eff_max = _effective_max_output_tokens(self.model, self.thinking_level, max_output_tokens)
        gen_config: dict[str, Any] = {"temperature": 0.25, "maxOutputTokens": eff_max}
        if self.model.lower().startswith(("gemini-4", "gemini-3")):
            gen_config["thinkingConfig"] = {"thinkingLevel": self.thinking_level}
        if response_mime_type:
            gen_config["responseMimeType"] = response_mime_type

        parts: list[dict[str, Any]] = []
        for label, jpeg_bytes in images:
            if label:
                parts.append({"text": f"[{label}]"})
            parts.append(
                {
                    "inlineData": {
                        "mimeType": "image/jpeg",
                        "data": base64.b64encode(jpeg_bytes).decode("ascii"),
                    }
                }
            )
        parts.append({"text": prompt})

        body = {
            "systemInstruction": {"parts": [{"text": system_instruction}]},
            "contents": [{"role": "user", "parts": parts}],
            "generationConfig": gen_config,
        }
        is_heavy = eff_max > 1500 or "neon" in self.model.lower() or "carbon" in self.model.lower()
        timeout_sec = 90.0 if is_heavy else 45.0
        async with httpx.AsyncClient(timeout=httpx.Timeout(timeout_sec, connect=15.0)) as client:
            for attempt in range(2):
                resp = await client.post(url, json=body)
                if resp.status_code >= 400:
                    raise RuntimeError(f"Gemini Vision error ({resp.status_code}): {_extract_error(resp.text)}")
                data = resp.json()
                u = extract_gemini_usage(data)
                if u is not None:
                    emit_token_usage(
                        self.model,
                        prompt_tokens=u[0],
                        output_tokens=u[2],
                        thought_tokens=u[3],
                        cached_tokens=u[1],
                    )
                text = _parse_text_response(data)
                if text:
                    return text
                cands = data.get("candidates") or []
                finish_reason = str((cands[0].get("finishReason") if cands else "") or "").upper()
                if attempt == 0 and (finish_reason == "MAX_TOKENS" or "thinkingConfig" in gen_config):
                    if "thinkingConfig" in gen_config:
                        gen_config["thinkingConfig"] = {"thinkingLevel": "LOW"}
                    gen_config["maxOutputTokens"] = max(12288, int(gen_config.get("maxOutputTokens") or 0))
                    log.warning(
                        "Retrying %s analyze_images with thinkingLevel=LOW & maxOutputTokens=%d (finishReason=%s)",
                        self.model,
                        gen_config["maxOutputTokens"],
                        finish_reason or "EMPTY",
                    )
                    continue
                break
            return "No visual details returned."

    async def analyze_images_stream(
        self,
        images: list[tuple[str, bytes]],
        prompt: str,
        *,
        system_instruction: str = (
            "You are J.A.R.V.I.S. visual analysis module. Answer accurately and concisely based strictly on the provided desktop screenshots."
        ),
        max_output_tokens: int = 8192,
        response_mime_type: str | None = None,
        on_text_delta: Callable[[str], Awaitable[None] | None] | None = None,
    ) -> str:
        """
        v6.3.0 Streaming Vision SSE client (`:streamGenerateContent?alt=sse`).
        Streams non-thought text chunks incrementally to `on_text_delta(delta)` while accumulating
        the complete response, and records `usageMetadata` ONCE at stream completion (zero double-counting).
        """
        url = f"{self.base_url}/models/{self.model}:streamGenerateContent?alt=sse&key={self.api_key}"
        eff_max = _effective_max_output_tokens(self.model, self.thinking_level, max_output_tokens)
        gen_config: dict[str, Any] = {"temperature": 0.25, "maxOutputTokens": eff_max}
        if self.model.lower().startswith(("gemini-4", "gemini-3")):
            gen_config["thinkingConfig"] = {"thinkingLevel": self.thinking_level}
        if response_mime_type:
            gen_config["responseMimeType"] = response_mime_type

        parts: list[dict[str, Any]] = []
        for label, jpeg_bytes in images:
            if label:
                parts.append({"text": f"[{label}]"})
            parts.append(
                {
                    "inlineData": {
                        "mimeType": "image/jpeg",
                        "data": base64.b64encode(jpeg_bytes).decode("ascii"),
                    }
                }
            )
        parts.append({"text": prompt})

        body: dict[str, Any] = {
            "systemInstruction": {"parts": [{"text": system_instruction}]},
            "contents": [{"role": "user", "parts": parts}],
            "generationConfig": gen_config,
        }
        is_heavy = eff_max > 1500 or "neon" in self.model.lower() or "carbon" in self.model.lower()
        timeout_sec = 90.0 if is_heavy else 45.0

        spoken_parts: list[str] = []
        last_usage_chunk: dict[str, Any] | None = None
        async with httpx.AsyncClient(timeout=httpx.Timeout(timeout_sec, connect=15.0)) as client:
            for attempt in range(2):
                spoken_parts = []
                finish_reason = ""
                last_usage_chunk = None
                async with client.stream(
                    "POST", url, json=body, headers={"Accept": "text/event-stream"}
                ) as resp:
                    if resp.status_code >= 400:
                        err_body = (await resp.aread()).decode("utf-8", errors="ignore")
                        low_err = err_body.lower()
                        if (
                            attempt == 0
                            and resp.status_code == 400
                            and "thinking" in low_err
                            and "not supported" in low_err
                            and "thinkingConfig" in gen_config
                        ):
                            cur_lvl = str(gen_config["thinkingConfig"].get("thinkingLevel", "")).upper()
                            if cur_lvl != "LOW":
                                gen_config["thinkingConfig"] = {"thinkingLevel": "LOW"}
                            else:
                                gen_config.pop("thinkingConfig", None)
                            log.warning(
                                "Retrying %s analyze_images_stream with fallback thinkingConfig after HTTP 400",
                                self.model,
                            )
                            continue
                        raise RuntimeError(
                            f"Gemini Vision Stream error ({resp.status_code}): {_extract_error(err_body)}"
                        )

                    async for line in resp.aiter_lines():
                        if not line.startswith("data:"):
                            continue
                        data_str = line[5:].strip()
                        if not data_str or data_str == "[DONE]":
                            continue
                        try:
                            chunk = json.loads(data_str)
                        except Exception:
                            continue
                        if isinstance(chunk.get("usageMetadata"), dict):
                            last_usage_chunk = chunk
                        cands = chunk.get("candidates") or []
                        if not cands:
                            continue
                        fr = cands[0].get("finishReason")
                        if fr:
                            finish_reason = str(fr).upper()
                        chunk_parts = (cands[0].get("content") or {}).get("parts") or []
                        delta_parts: list[str] = []
                        for part in chunk_parts:
                            if not isinstance(part, dict):
                                continue
                            if bool(part.get("thought", False)):
                                continue
                            txt = part.get("text") or ""
                            if txt:
                                spoken_parts.append(txt)
                                delta_parts.append(txt)
                        if delta_parts and on_text_delta is not None:
                            res = on_text_delta("".join(delta_parts))
                            if inspect.isawaitable(res):
                                await res

                full_text_attempt = "".join(spoken_parts).strip()
                if (
                    attempt == 0
                    and not full_text_attempt
                    and (finish_reason == "MAX_TOKENS" or "thinkingConfig" in gen_config)
                ):
                    if "thinkingConfig" in gen_config:
                        gen_config["thinkingConfig"] = {"thinkingLevel": "LOW"}
                    gen_config["maxOutputTokens"] = max(12288, int(gen_config.get("maxOutputTokens") or 0))
                    log.warning(
                        "Retrying %s analyze_images_stream with thinkingLevel=LOW & maxOutputTokens=%d (finishReason=%s)",
                        self.model,
                        gen_config["maxOutputTokens"],
                        finish_reason or "EMPTY",
                    )
                    continue
                break

        if last_usage_chunk is not None:
            u = extract_gemini_usage(last_usage_chunk)
            if u is not None:
                emit_token_usage(
                    self.model,
                    prompt_tokens=u[0],
                    output_tokens=u[2],
                    thought_tokens=u[3],
                    cached_tokens=u[1],
                )
        return "".join(spoken_parts).strip()

    async def grounded_web_search(self, query: str) -> str:
        """Uses Gemini's built-in {'google_search': {}} grounding (kept separate from functionDeclarations)."""
        url = f"{self.base_url}/models/{self.model}:generateContent?key={self.api_key}"
        gen_config: dict[str, Any] = {"temperature": 0.2, "maxOutputTokens": 768}
        if self.model.lower().startswith(("gemini-4", "gemini-3")):
            gen_config["thinkingConfig"] = {"thinkingLevel": self.thinking_level}

        body = {
            "systemInstruction": {
                "parts": [
                    {
                        "text": (
                            "Use Google Search grounding to answer with accurate, up-to-date facts. "
                            "Reply concisely in plain text (no markdown) in the same language as the query."
                        )
                    }
                ]
            },
            "contents": [{"role": "user", "parts": [{"text": query}]}],
            "tools": [{"google_search": {}}],
            "generationConfig": gen_config,
        }
        async with httpx.AsyncClient(timeout=httpx.Timeout(35.0, connect=12.0)) as client:
            resp = await client.post(url, json=body)
            if resp.status_code >= 400:
                raise RuntimeError(f"Gemini Search Grounding error ({resp.status_code}): {_extract_error(resp.text)}")
            data = resp.json()
            u = extract_gemini_usage(data)
            if u is not None:
                emit_token_usage(
                    self.model,
                    prompt_tokens=u[0],
                    output_tokens=u[2],
                    thought_tokens=u[3],
                    cached_tokens=u[1],
                )
            text = _parse_text_response(data)
            sources = _extract_grounding_sources(data)
            if sources:
                return f"{text}\nSources: {', '.join(sources)}"
            return text or "No live web answer found."

    async def deep_think(
        self,
        task: str,
        images: list[tuple[str, bytes]] | None = None,
        system_instruction: str = (
            "You are J.A.R.V.I.S. Tier 2 Deep Think Specialist. Provide a thorough, accurate, well-structured "
            "engineering or analytical answer in the exact same language as the task."
        ),
        max_output_tokens: int = 8192,
    ) -> str:
        """Invokes the configured strong model (default gemini-4-neon, thinkingLevel=MEDIUM) for complex tasks."""
        url = f"{self.base_url}/models/{self.model}:generateContent?key={self.api_key}"
        eff_max = _effective_max_output_tokens(self.model, self.thinking_level, max_output_tokens)
        gen_config: dict[str, Any] = {"temperature": 0.25, "maxOutputTokens": eff_max}
        if self.model.lower().startswith(("gemini-4", "gemini-3")):
            gen_config["thinkingConfig"] = {"thinkingLevel": self.thinking_level}

        parts: list[dict[str, Any]] = []
        for label, jpeg_bytes in images or []:
            if label:
                parts.append({"text": f"[{label}]"})
            parts.append(
                {
                    "inlineData": {
                        "mimeType": "image/jpeg",
                        "data": base64.b64encode(jpeg_bytes).decode("ascii"),
                    }
                }
            )
        parts.append({"text": task})

        body = {
            "systemInstruction": {"parts": [{"text": system_instruction}]},
            "contents": [{"role": "user", "parts": parts}],
            "generationConfig": gen_config,
        }
        async with httpx.AsyncClient(timeout=httpx.Timeout(90.0, connect=15.0)) as client:
            for attempt in range(2):
                resp = await client.post(url, json=body)
                if resp.status_code >= 400:
                    raise RuntimeError(f"Gemini Deep Think error ({resp.status_code}): {_extract_error(resp.text)}")
                data = resp.json()
                u = extract_gemini_usage(data)
                if u is not None:
                    emit_token_usage(
                        self.model,
                        prompt_tokens=u[0],
                        output_tokens=u[2],
                        thought_tokens=u[3],
                        cached_tokens=u[1],
                    )
                text = _parse_text_response(data)
                if text:
                    return text
                if attempt == 0:
                    if "thinkingConfig" in gen_config:
                        gen_config["thinkingConfig"] = {"thinkingLevel": "LOW"}
                    gen_config["maxOutputTokens"] = max(16384, int(gen_config.get("maxOutputTokens") or 0))
                    log.warning(
                        "Retrying %s deep_think with thinkingLevel=LOW & maxOutputTokens=%d after empty response",
                        self.model,
                        gen_config["maxOutputTokens"],
                    )
                    continue
            raise RuntimeError("Gemini Deep Think returned an empty response (token budget exhausted).")

    async def classify_voice_confirmation(self, wav_bytes: bytes) -> str:
        """Quickly classifies a short spoken confirmation reply into APPROVE / REJECT / UNKNOWN."""
        url = f"{self.base_url}/models/{self.model}:generateContent?key={self.api_key}"
        gen_config: dict[str, Any] = {"temperature": 0.0, "maxOutputTokens": 16}
        if self.model.lower().startswith(("gemini-4", "gemini-3")):
            gen_config["thinkingConfig"] = {"thinkingLevel": resolve_thinking_level(self.model, "MINIMAL")}

        body = {
            "contents": [
                {
                    "role": "user",
                    "parts": [
                        {
                            "inlineData": {
                                "mimeType": "audio/wav",
                                "data": base64.b64encode(wav_bytes).decode("ascii"),
                            }
                        },
                        {
                            "text": (
                                "Did the speaker confirm/approve (yes, confirm, proceed, go ahead, do it, ja, bestätigen, mach es) "
                                "or cancel/reject (no, cancel, stop, abort, nein, abbrechen, stopp)? "
                                "Reply with exactly one word: APPROVE, REJECT, or UNKNOWN."
                            )
                        },
                    ],
                }
            ],
            "generationConfig": gen_config,
        }
        try:
            async with httpx.AsyncClient(timeout=httpx.Timeout(12.0, connect=6.0)) as client:
                resp = await client.post(url, json=body)
                if resp.status_code >= 400:
                    return "UNKNOWN"
                data = resp.json()
                u = extract_gemini_usage(data)
                if u is not None:
                    emit_token_usage(
                        self.model,
                        prompt_tokens=u[0],
                        output_tokens=u[2],
                        thought_tokens=u[3],
                        cached_tokens=u[1],
                    )
                txt = _parse_text_response(data).strip().upper()
                if "APPROVE" in txt:
                    return "APPROVE"
                if "REJECT" in txt:
                    return "REJECT"
        except Exception:
            pass
        return "UNKNOWN"

    async def edit_image_with_ai(
        self,
        image_bytes: bytes,
        prompt: str,
        *,
        mime_type: str = "image/jpeg",
        aspect_ratio: str | None = None,
    ) -> tuple[bytes | None, str, str]:
        """
        Phase 4 Native Multimodal AI Image Editing (Gemini `responseModalities: ["TEXT", "IMAGE"]`).
        Tries the model cascade, caches the first working model per process, emits token usage,
        and returns `(edited_image_bytes_or_none, text_note_or_error, model_used)`.
        """
        global _CACHED_AI_IMAGE_MODEL
        if not self.api_key:
            return None, "Gemini API key is required for AI generative paint mode.", ""
        clean_prompt = str(prompt or "").strip()
        if not clean_prompt:
            return None, "AI paint requires a non-empty editing prompt.", ""

        candidates: list[str] = []
        if _CACHED_AI_IMAGE_MODEL:
            candidates.append(_CACHED_AI_IMAGE_MODEL)
        for m in AI_IMAGE_EDIT_MODELS:
            if m not in candidates:
                candidates.append(m)

        gen_config: dict[str, Any] = {
            "responseModalities": ["TEXT", "IMAGE"],
        }
        if aspect_ratio and str(aspect_ratio).strip():
            gen_config["imageConfig"] = {"aspectRatio": str(aspect_ratio).strip()}

        img_b64 = base64.b64encode(image_bytes).decode("ascii")
        body = {
            "contents": [
                {
                    "role": "user",
                    "parts": [
                        {
                            "inlineData": {
                                "mimeType": mime_type or "image/jpeg",
                                "data": img_b64,
                            }
                        },
                        {"text": clean_prompt},
                    ],
                }
            ],
            "generationConfig": gen_config,
        }

        last_err = "No Gemini image editing model returned an image."
        last_model = ""
        async with httpx.AsyncClient(timeout=httpx.Timeout(90.0, connect=15.0)) as client:
            for model in candidates:
                last_model = model
                url = f"{self.base_url}/models/{model}:generateContent?key={self.api_key}"
                try:
                    resp = await client.post(url, json=body)
                except Exception as exc:
                    last_err = f"{model}: {exc}"
                    if _CACHED_AI_IMAGE_MODEL == model:
                        _CACHED_AI_IMAGE_MODEL = None
                    continue

                if resp.status_code >= 400:
                    last_err = f"{model} ({resp.status_code}): {_extract_error(resp.text)}"
                    if _CACHED_AI_IMAGE_MODEL == model:
                        _CACHED_AI_IMAGE_MODEL = None
                    log.warning("AI image edit model %s failed (%d); trying fallback", model, resp.status_code)
                    continue

                try:
                    data = resp.json()
                except Exception as exc:
                    last_err = f"{model}: invalid JSON ({exc})"
                    continue

                u = extract_gemini_usage(data)
                if u is not None:
                    emit_token_usage(
                        model,
                        prompt_tokens=u[0],
                        output_tokens=u[2],
                        thought_tokens=u[3],
                        cached_tokens=u[1],
                    )

                img_out: bytes | None = None
                text_notes: list[str] = []
                for cand in data.get("candidates") or []:
                    parts = (cand.get("content") or {}).get("parts") or []
                    for part in parts:
                        if not isinstance(part, dict):
                            continue
                        if part.get("text") and not part.get("thought"):
                            text_notes.append(str(part["text"]).strip())
                        inline = part.get("inlineData") or part.get("inline_data")
                        if isinstance(inline, dict) and inline.get("data") and img_out is None:
                            try:
                                img_out = base64.b64decode(str(inline["data"]))
                            except Exception:
                                img_out = None

                if img_out:
                    _CACHED_AI_IMAGE_MODEL = model
                    return img_out, "\n".join(t for t in text_notes if t).strip(), model

                last_err = (
                    f"{model} returned no image payload"
                    + (f" ({text_notes[0][:120]})" if text_notes else ".")
                )

        return None, last_err, last_model


def _extract_error(body: str) -> str:
    try:
        err = (json.loads(body).get("error") or {}).get("message")
        if err:
            return str(err)
    except Exception:
        pass
    return body[:220]


def _parse_text_response(data: dict[str, Any]) -> str:
    cands = data.get("candidates") or []
    if not cands:
        return ""
    parts = (cands[0].get("content") or {}).get("parts") or []
    texts = [str(p.get("text")) for p in parts if p.get("text") and not p.get("thought")]
    return "\n".join(texts).strip()


def _extract_grounding_sources(data: dict[str, Any]) -> list[str]:
    try:
        chunks = ((data.get("candidates") or [{}])[0].get("groundingMetadata") or {}).get("groundingChunks") or []
        seen: list[str] = []
        for ch in chunks:
            title = str((ch.get("web") or {}).get("title") or "").strip()
            if title and title not in seen:
                seen.append(title)
            if len(seen) >= 3:
                break
        return seen
    except Exception:
        return []


class OpenAICompatibleClient:
    """Async OpenAI-compatible SSE client supporting Groq LPU, Cerebras, OpenAI, and local Ollama."""

    def __init__(
        self,
        api_key: str,
        model: str = "gpt-4o-mini",
        base_url: str = "https://api.openai.com/v1",
    ) -> None:
        self.api_key = api_key.strip()
        self.model = model.strip() or "gpt-4o-mini"
        self.base_url = (base_url or "https://api.openai.com/v1").strip().rstrip("/")

    def build_request_body(
        self, system_prompt: str, messages: list[LlmMessage], tools: list[ToolSpec]
    ) -> dict[str, Any]:
        oai_msgs: list[dict[str, Any]] = [{"role": "system", "content": system_prompt}]
        for msg in messages:
            if msg.role == "user":
                if msg.content:
                    oai_msgs.append({"role": "user", "content": msg.content})
            elif msg.role == "assistant":
                entry: dict[str, Any] = {"role": "assistant", "content": msg.content or None}
                if msg.tool_calls:
                    entry["tool_calls"] = [
                        {
                            "id": tc.id,
                            "type": "function",
                            "function": {
                                "name": tc.name,
                                "arguments": json.dumps(tc.arguments, ensure_ascii=False),
                            },
                        }
                        for tc in msg.tool_calls
                    ]
                oai_msgs.append(entry)
            elif msg.role == "tool":
                oai_msgs.append(
                    {
                        "role": "tool",
                        "tool_call_id": msg.tool_call_id or f"call_{uuid.uuid4().hex[:8]}",
                        "name": msg.tool_name,
                        "content": msg.content,
                    }
                )

        body: dict[str, Any] = {
            "model": self.model,
            "messages": oai_msgs,
            "temperature": 0.35,
            "max_tokens": 1024,
            "stream": True,
        }
        if tools:
            body["tools"] = [
                {
                    "type": "function",
                    "function": {
                        "name": t.name,
                        "description": t.description,
                        "parameters": t.to_json_schema(),
                    },
                }
                for t in tools
            ]
        return body

    async def complete_streaming(
        self,
        system_prompt: str,
        messages: list[LlmMessage],
        tools: list[ToolSpec],
        on_text_delta: Callable[[str], None] | None = None,
    ) -> LlmResponse:
        url = f"{self.base_url}/chat/completions"
        payload = self.build_request_body(system_prompt, messages, tools)
        headers: dict[str, str] = {"Accept": "text/event-stream", "Content-Type": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"

        spoken_parts: list[str] = []
        tc_acc: dict[int, dict[str, str]] = {}
        last_usage_chunk: dict[str, Any] | None = None

        async with httpx.AsyncClient(timeout=httpx.Timeout(60.0, connect=15.0)) as client:
            async with client.stream("POST", url, json=payload, headers=headers) as resp:
                if resp.status_code >= 400:
                    err_body = (await resp.aread()).decode("utf-8", errors="ignore")
                    raise RuntimeError(f"OpenAI-compatible API error ({resp.status_code}): {_extract_error(err_body)}")

                async for line in resp.aiter_lines():
                    if not line.startswith("data:"):
                        continue
                    data_str = line[5:].strip()
                    if not data_str or data_str == "[DONE]":
                        continue
                    try:
                        chunk = json.loads(data_str)
                    except Exception:
                        continue
                    if isinstance(chunk.get("usage"), dict):
                        last_usage_chunk = chunk
                    choices = chunk.get("choices") or []
                    if not choices:
                        continue
                    delta = choices[0].get("delta") or {}
                    txt = delta.get("content") or ""
                    if txt:
                        spoken_parts.append(txt)
                        if not tc_acc and on_text_delta is not None:
                            on_text_delta(txt)
                    for tc_delta in delta.get("tool_calls") or []:
                        idx = int(tc_delta.get("index") or 0)
                        slot = tc_acc.setdefault(idx, {"id": "", "name": "", "arguments": ""})
                        if tc_delta.get("id"):
                            slot["id"] = str(tc_delta["id"])
                        fn = tc_delta.get("function") or {}
                        if fn.get("name"):
                            slot["name"] += str(fn["name"])
                        if fn.get("arguments"):
                            slot["arguments"] += str(fn["arguments"])

        if last_usage_chunk is not None:
            u = extract_openai_usage(last_usage_chunk)
            if u is not None:
                emit_token_usage(
                    self.model,
                    prompt_tokens=u[0],
                    output_tokens=u[2],
                    thought_tokens=u[3],
                    cached_tokens=u[1],
                    is_local_endpoint=is_local_openai_endpoint(self.base_url),
                )

        tool_calls: list[ToolCall] = []
        for idx in sorted(tc_acc):
            slot = tc_acc[idx]
            if not slot["name"]:
                continue
            try:
                parsed_args = json.loads(slot["arguments"]) if slot["arguments"].strip() else {}
            except Exception:
                parsed_args = {}
            tool_calls.append(
                ToolCall(
                    id=slot["id"] or f"oai_{uuid.uuid4().hex[:8]}",
                    name=slot["name"],
                    arguments=parsed_args if isinstance(parsed_args, dict) else {},
                )
            )
        return LlmResponse(text="".join(spoken_parts).strip(), tool_calls=tool_calls)
