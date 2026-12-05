"""
Async Gemini 4 multimodal SSE client (direct audio/wav + image/jpeg + Google Search Grounding
+ thinkingConfig + thoughtSignature raw parts preservation) with OpenAI-compatible fallback.
"""

from __future__ import annotations

import base64
import json
import logging
import uuid
from dataclasses import dataclass, field
from typing import Any, Callable

import httpx

from ..tools.base import ToolSpec

log = logging.getLogger("jarvis.llm")

GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
VALID_THINKING_LEVELS = ("MINIMAL", "LOW", "MEDIUM")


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

        gen_config: dict[str, Any] = {"temperature": 0.35, "maxOutputTokens": 1024}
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

        async with httpx.AsyncClient(timeout=httpx.Timeout(60.0, connect=15.0)) as client:
            for attempt in range(2):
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
                        cands = chunk.get("candidates") or []
                        if not cands:
                            br = (chunk.get("promptFeedback") or {}).get("blockReason") or ""
                            if br:
                                block_reason = br
                            continue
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
        max_output_tokens: int = 900,
    ) -> str:
        url = f"{self.base_url}/models/{self.model}:generateContent?key={self.api_key}"
        gen_config: dict[str, Any] = {"temperature": 0.25, "maxOutputTokens": max(256, int(max_output_tokens))}
        if self.model.lower().startswith(("gemini-4", "gemini-3")):
            gen_config["thinkingConfig"] = {"thinkingLevel": self.thinking_level}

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
        is_heavy = max_output_tokens > 1500 or "neon" in self.model.lower() or "carbon" in self.model.lower()
        timeout_sec = 90.0 if is_heavy else 45.0
        async with httpx.AsyncClient(timeout=httpx.Timeout(timeout_sec, connect=15.0)) as client:
            resp = await client.post(url, json=body)
            if resp.status_code >= 400:
                raise RuntimeError(f"Gemini Vision error ({resp.status_code}): {_extract_error(resp.text)}")
            return _parse_text_response(resp.json()) or "No visual details returned."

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
    ) -> str:
        """Invokes the configured strong model (default gemini-4-neon, thinkingLevel=MEDIUM) for complex tasks."""
        url = f"{self.base_url}/models/{self.model}:generateContent?key={self.api_key}"
        gen_config: dict[str, Any] = {"temperature": 0.25, "maxOutputTokens": 2048}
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
            resp = await client.post(url, json=body)
            if resp.status_code >= 400:
                raise RuntimeError(f"Gemini Deep Think error ({resp.status_code}): {_extract_error(resp.text)}")
            return _parse_text_response(resp.json()) or "No specialist analysis returned."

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
                txt = _parse_text_response(resp.json()).strip().upper()
                if "APPROVE" in txt:
                    return "APPROVE"
                if "REJECT" in txt:
                    return "REJECT"
        except Exception:
            pass
        return "UNKNOWN"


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
