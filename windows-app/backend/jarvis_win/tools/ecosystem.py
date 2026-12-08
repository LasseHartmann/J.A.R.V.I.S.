"""
Ecosystem parity tools (works standalone on Windows or synced with Android):
  - Live Web Search Grounding (Gemini Google Search) & Webpage Fetch
  - Open-Meteo Weather with automatic IP-based city detection
  - Global Public Transit lookup (structured live European rail/metro APIs + worldwide grounded fallback)
  - Amazon Alexa (Voice Monkey / Custom Webhooks)
  - Home Assistant
  - Memory, Voice Protocol, and Spoken Reminder CRUD (auto-synced when a phone is linked)
"""

from __future__ import annotations

import asyncio
import datetime
import html
import logging
import re
import time
import urllib.parse
from typing import Any

import httpx

from ..agent.gemini_client import GeminiClient
from ..agent.model_router import route_model_for_task
from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec
from .telemetry import get_foreground_window_title
from .windows_camera import capture_camera_jpegs_sync
from .windows_vision import capture_monitors_jpeg_sync, is_window_privacy_protected

log = logging.getLogger("jarvis.ecosystem")


def _parse_clock_or_iso_ms(raw: str) -> int | None:
    s = raw.strip()
    if not s:
        return None
    try:
        dt = datetime.datetime.fromisoformat(s.replace("Z", "+00:00"))
        return int(dt.timestamp() * 1000)
    except Exception:
        pass
    m = re.match(r"^(\d{1,2}):(\d{2})$", s)
    if m:
        h, minute = int(m.group(1)), int(m.group(2))
        if 0 <= h <= 23 and 0 <= minute <= 59:
            now = datetime.datetime.now()
            target = now.replace(hour=h, minute=minute, second=0, microsecond=0)
            if target <= now + datetime.timedelta(seconds=30):
                target += datetime.timedelta(days=1)
            return int(target.timestamp() * 1000)
    return None


def _wmo_code(code: int) -> str:
    return {
        0: "clear sky",
        1: "mainly clear",
        2: "partly cloudy",
        3: "overcast",
        45: "foggy",
        48: "rime fog",
        51: "light drizzle",
        53: "drizzle",
        55: "heavy drizzle",
        61: "light rain",
        63: "rain",
        65: "heavy rain",
        71: "light snow",
        73: "snow",
        75: "heavy snow",
        80: "rain showers",
        81: "moderate showers",
        82: "heavy showers",
        95: "thunderstorm",
    }.get(code, f"weather code {code}")


class LiveWebAnswerTool(JarvisTool):
    spec = ToolSpec(
        name="live_web_answer",
        description="Answers real-time web questions (news, sports, prices, opening hours, facts) using Gemini Google Search Grounding.",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("query", "string", "Search question to answer with live web sources.", required=True)],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        q = str(args.get("query") or "").strip()
        if not q:
            return ToolResult.fail("Missing search query.")
        if not ctx.settings_store.current.gemini_api_key.strip():
            return ToolResult.fail("Gemini API key is required for live web search.")
        ans = await ctx.gemini_factory().grounded_web_search(q)
        return ToolResult.ok(ans)


class FetchWebpageTool(JarvisTool):
    spec = ToolSpec(
        name="fetch_webpage",
        description="Fetches and extracts readable plain text from a specific web URL.",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("url", "string", "URL to fetch.", required=True)],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        url = str(args.get("url") or "").strip()
        if not url:
            return ToolResult.fail("Missing URL.")
        if not url.startswith(("http://", "https://")):
            url = "https://" + url
        async with httpx.AsyncClient(timeout=12.0, follow_redirects=True) as client:
            resp = await client.get(url, headers={"User-Agent": "JarvisWindows/3.0"})
            if resp.status_code >= 400:
                return ToolResult.fail(f"Failed to fetch {url} (HTTP {resp.status_code}).")
            body = re.sub(r"(?is)<(script|style).*?>.*?</\1>", " ", resp.text)
            text = html.unescape(re.sub(r"<[^>]+>", " ", body))
            text = re.sub(r"\s+", " ", text).strip()
            return ToolResult.ok(text[:2800] or "Empty webpage content.")


_ip_city_cache: tuple[float, str] = (0.0, "")


async def _detect_local_city(client: httpx.AsyncClient) -> str:
    """Detects approximate city from public IP (no API key needed) for universal local weather & transit."""
    global _ip_city_cache
    now = time.monotonic()
    if _ip_city_cache[1] and (now - _ip_city_cache[0]) < 1800.0:
        return _ip_city_cache[1]
    for url in ("https://get.geojs.io/v1/ip/geo.json", "https://ipwho.is/"):
        try:
            r = await client.get(url, timeout=3.0)
            if r.status_code == 200:
                data = r.json() or {}
                city = str(data.get("city") or "").strip()
                if city:
                    _ip_city_cache = (now, city)
                    return city
        except Exception:
            continue
    return ""


class GetWeatherTool(JarvisTool):
    spec = ToolSpec(
        name="get_weather",
        description="Gets live weather and 3-day forecast for any city worldwide via Open-Meteo (auto-detects local city if omitted).",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("location", "string", "Optional city name (e.g. 'London', 'New York', 'Tokyo'). Auto-detects if omitted.")],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        loc = str(args.get("location") or "").strip()
        async with httpx.AsyncClient(timeout=10.0) as client:
            if not loc:
                loc = await _detect_local_city(client)
            if not loc:
                return ToolResult.fail("Please specify a city name for the weather forecast.")
            geo = await client.get(
                "https://geocoding-api.open-meteo.com/v1/search",
                params={"name": loc, "count": 1, "language": "en", "format": "json"},
            )
            results = (geo.json() or {}).get("results") or []
            if not results:
                return ToolResult.fail(f"Could not locate '{loc}'.")
            place = results[0]
            lat, lon = place["latitude"], place["longitude"]
            label = f"{place.get('name', loc)}, {place.get('country', '')}".strip(", ")

            wx = await client.get(
                "https://api.open-meteo.com/v1/forecast",
                params={
                    "latitude": lat,
                    "longitude": lon,
                    "current": "temperature_2m,apparent_temperature,weather_code,wind_speed_10m",
                    "daily": "temperature_2m_max,temperature_2m_min,precipitation_probability_max,weather_code",
                    "forecast_days": 3,
                    "timezone": "auto",
                },
            )
            data = wx.json()
            cur = data.get("current") or {}
            daily = data.get("daily") or {}
            lines = [
                f"Weather in {label}: {cur.get('temperature_2m')}°C (feels like {cur.get('apparent_temperature')}°C), "
                f"{_wmo_code(int(cur.get('weather_code') or 0))}, wind {cur.get('wind_speed_10m')} km/h."
            ]
            dates = daily.get("time") or []
            tmax = daily.get("temperature_2m_max") or []
            tmin = daily.get("temperature_2m_min") or []
            pop = daily.get("precipitation_probability_max") or []
            for i in range(min(3, len(dates))):
                lines.append(f"- {dates[i]}: {tmin[i]}°C to {tmax[i]}°C, rain chance {pop[i]}%")
            return ToolResult.ok("\n".join(lines))


class GetPublicTransitTool(JarvisTool):
    spec = ToolSpec(
        name="get_public_transit",
        description=(
            "Global live public transit departures and route planning ('When do I need to leave for Central Station by 18:00?'). "
            "Uses structured live rail/metro APIs where available and falls back to live web search worldwide. "
            "Optionally auto-schedules a spoken departure reminder."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("destination", "string", "Destination station/stop (or station name for departure board).", required=True),
            ToolParam("origin", "string", "Origin station/stop or city (optional; omit for live departure board or local auto-detect)."),
            ToolParam("arrive_by", "string", "Desired arrival time in HH:mm (24h) or ISO-8601."),
            ToolParam("depart_at", "string", "Desired departure time in HH:mm (24h) or ISO-8601."),
            ToolParam("remind_minutes_before", "integer", "Optional minutes before departure to schedule an automatic spoken reminder."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        dest_q = str(args.get("destination") or "").strip()
        origin_q = str(args.get("origin") or "").strip()
        arrive_raw = str(args.get("arrive_by") or "").strip()
        depart_raw = str(args.get("depart_at") or "").strip()
        remind_before = int(args.get("remind_minutes_before") or 0)
        if not dest_q:
            return ToolResult.fail("Please provide a station or destination.")

        async with httpx.AsyncClient(timeout=10.0) as client:
            # 1. Opportunistic structured regional rail/metro lookup (only when station matches)
            async def _regional_loc(q: str) -> tuple[str, str] | None:
                if not q:
                    return None
                r = await client.get(
                    "https://www.mvg.de/api/bgw-pt/v3/locations",
                    params={"query": q, "locationTypes": "STATION"},
                    headers={"Accept": "application/json"},
                )
                if r.status_code != 200:
                    return None
                arr = r.json()
                if not isinstance(arr, list) or not arr:
                    return None
                gid = str(arr[0].get("globalId") or "").strip()
                name = str(arr[0].get("name") or q).strip()
                return (gid, name) if gid else None

            dest_loc = await _regional_loc(dest_q)

            # Departure board mode (no origin and no target time)
            if not origin_q and not arrive_raw and not depart_raw:
                if dest_loc:
                    dep = await client.get(
                        "https://www.mvg.de/api/bgw-pt/v3/departures",
                        params={"globalId": dest_loc[0], "limit": 8},
                    )
                    if dep.status_code == 200 and isinstance(dep.json(), list):
                        now_ms = int(time.time() * 1000)
                        lines = []
                        for d in dep.json()[:6]:
                            rt = int(d.get("realtimeDepartureTime") or d.get("plannedDepartureTime") or 0)
                            hm = datetime.datetime.fromtimestamp(rt / 1000).strftime("%H:%M") if rt else "--:--"
                            mins = max(0, (rt - now_ms) // 60_000)
                            delay = int(d.get("delayInMinutes") or 0)
                            tag = " [CANCELLED]" if d.get("cancelled") else (f" (+{delay}m)" if delay > 0 else " (on time)")
                            lines.append(f"- {d.get('label', '?')} -> {d.get('destination', '')} at {hm} (in {mins}m){tag}")
                        if lines:
                            return ToolResult.ok(f"Live transit departures from {dest_loc[1]}:\n" + "\n".join(lines))

                # National rail station board fallback
                enc = urllib.parse.quote(dest_q)
                db_r = await client.get(f"https://dbf.finalrewind.org/{enc}.json", params={"version": 3, "limit": 8})
                if db_r.status_code == 200:
                    deps = (db_r.json() or {}).get("departures") or []
                    if deps:
                        lines = [
                            f"- {d.get('train', '?')} -> {d.get('destination', '')} at {d.get('scheduledDeparture', '--:--')} "
                            f"(+{d.get('delayDeparture', 0)}m, Pl. {d.get('platform', '?')})"
                            for d in deps[:6]
                        ]
                        return ToolResult.ok(f"Live rail departures from {dest_q}:\n" + "\n".join(lines))

            # Route planning mode (only use structured router when BOTH origin & destination explicitly resolve)
            orig_loc = await _regional_loc(origin_q) if origin_q else None
            if orig_loc and dest_loc:
                is_arr = bool(arrive_raw)
                target_ms = _parse_clock_or_iso_ms(arrive_raw if is_arr else depart_raw)
                params: dict[str, Any] = {
                    "originStationGlobalId": orig_loc[0],
                    "destinationStationGlobalId": dest_loc[0],
                }
                if target_ms:
                    iso = datetime.datetime.fromtimestamp(target_ms / 1000, tz=datetime.timezone.utc).strftime(
                        "%Y-%m-%dT%H:%M:%SZ"
                    )
                    params["routingDateTime"] = iso
                    params["routingDateTimeIsArrival"] = str(is_arr).lower()
                rt_resp = await client.get("https://www.mvg.de/api/bgw-pt/v3/routes", params=params)
                if rt_resp.status_code == 200 and isinstance(rt_resp.json(), list) and rt_resp.json():
                    routes = rt_resp.json()[:3]
                    out_lines = [f"Live transit routes ({orig_loc[1]} -> {dest_loc[1]}):"]
                    best_leave_ms: int | None = None
                    best_line = ""
                    for idx, route in enumerate(routes):
                        parts = route.get("parts") or []
                        if not parts:
                            continue
                        first_from = parts[0].get("from") or {}
                        last_to = parts[-1].get("to") or {}
                        s_iso = str(first_from.get("plannedDeparture") or "")
                        e_iso = str(last_to.get("plannedDeparture") or "")
                        s_ms = _parse_clock_or_iso_ms(s_iso)
                        e_ms = _parse_clock_or_iso_ms(e_iso)
                        if s_ms:
                            s_ms += int(first_from.get("departureDelayInMinutes") or 0) * 60_000
                        if e_ms:
                            e_ms += int(last_to.get("arrivalDelayInMinutes") or 0) * 60_000
                        legs = []
                        first_lbl = ""
                        for p in parts:
                            ln = p.get("line") or {}
                            lbl = str(ln.get("label") or "")
                            if str(ln.get("transportType") or "").upper() == "PEDESTRIAN":
                                dist = int(p.get("distance") or 0)
                                if dist >= 40:
                                    legs.append(f"Walk {dist}m")
                            else:
                                if not first_lbl:
                                    first_lbl = lbl
                                legs.append(f"{lbl} ({(p.get('from') or {}).get('name', '')} -> {(p.get('to') or {}).get('name', '')})")
                        if idx == 0:
                            best_leave_ms = s_ms
                            best_line = first_lbl or "Transit"
                        s_hm = datetime.datetime.fromtimestamp(s_ms / 1000).strftime("%H:%M") if s_ms else "--:--"
                        e_hm = datetime.datetime.fromtimestamp(e_ms / 1000).strftime("%H:%M") if e_ms else "--:--"
                        out_lines.append(f"{idx + 1}. Leave {s_hm}, arrive {e_hm}: {' -> '.join(legs)}")

                    if remind_before > 0 and best_leave_ms:
                        alert_ms = best_leave_ms - remind_before * 60_000
                        if alert_ms > int(time.time() * 1000) + 15_000:
                            leave_hm = datetime.datetime.fromtimestamp(best_leave_ms / 1000).strftime("%H:%M")
                            alert_hm = datetime.datetime.fromtimestamp(alert_ms / 1000).strftime("%H:%M")
                            ctx.db.add_reminder(
                                title=f"Leave for {dest_loc[1]}",
                                message=f"Time to leave in {remind_before} minutes for {dest_loc[1]} ({best_line} departs at {leave_hm}).",
                                trigger_at_ms=alert_ms,
                            )
                            if ctx.phone_hub:
                                await ctx.phone_hub.push_sync_snapshot()
                            out_lines.append(f"Scheduled spoken departure reminder for {alert_hm} ({remind_before}m before {leave_hm}).")
                    return ToolResult.ok("\n".join(out_lines))

            # Global grounded fallback for ANY city worldwide
            if ctx.settings_store.current.gemini_api_key.strip():
                effective_origin = origin_q or await _detect_local_city(client)
                origin_clause = f" from {effective_origin}" if effective_origin else ""
                q = f"Live public transit{origin_clause} to {dest_q} {arrive_raw or depart_raw}".strip()
                return ToolResult.ok(await ctx.gemini_factory().grounded_web_search(q))
        return ToolResult.fail(f"Could not find live transit data for '{dest_q}'.")


class AlexaTriggerRoutineTool(JarvisTool):
    spec = ToolSpec(
        name="alexa_trigger_routine",
        description="Triggers an Amazon Alexa routine silently via Voice Monkey or custom webhook.",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("routine_or_device", "string", "Voice Monkey device/trigger ID or routine name.", required=True)
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        s = ctx.settings_store.current
        target = str(args.get("routine_or_device") or s.alexa_default_device or "").strip()
        if not target:
            return ToolResult.fail("Missing Alexa device or routine ID.")
        async with httpx.AsyncClient(timeout=10.0) as client:
            if s.alexa_voice_monkey_token.strip():
                r = await client.get(
                    "https://api-v2.voicemonkey.io/trigger",
                    params={"token": s.alexa_voice_monkey_token.strip(), "device": target},
                )
                if r.status_code < 300:
                    return ToolResult.ok(f"Triggered Alexa routine '{target}' via Voice Monkey.")
                return ToolResult.fail(f"Voice Monkey returned HTTP {r.status_code}: {r.text[:160]}")
            if s.alexa_webhook_url.strip():
                url = s.alexa_webhook_url.strip().replace("{routine}", urllib.parse.quote(target))
                r = await client.post(url, json={"routine": target})
                if r.status_code < 300:
                    return ToolResult.ok(f"Triggered Alexa webhook for '{target}'.")
                return ToolResult.fail(f"Alexa webhook returned HTTP {r.status_code}.")
        return ToolResult.fail("Amazon Alexa is not configured yet. Set your Voice Monkey token or webhook URL in Jarvis Settings.")


class AlexaAnnounceTool(JarvisTool):
    spec = ToolSpec(
        name="alexa_announce",
        description="Speaks an announcement on an Amazon Echo / Alexa speaker via Voice Monkey.",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("message", "string", "Message to announce on Echo.", required=True),
            ToolParam("device", "string", "Optional Voice Monkey device ID (uses default if omitted)."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        s = ctx.settings_store.current
        msg = str(args.get("message") or "").strip()
        dev = str(args.get("device") or s.alexa_default_device or "").strip()
        if not s.alexa_voice_monkey_token.strip():
            return ToolResult.fail("Voice Monkey token is not configured in Jarvis Settings.")
        if not msg or not dev:
            return ToolResult.fail("Both 'message' and a Voice Monkey 'device' (or default device) are required.")
        async with httpx.AsyncClient(timeout=10.0) as client:
            r = await client.get(
                "https://api-v2.voicemonkey.io/announcement",
                params={"token": s.alexa_voice_monkey_token.strip(), "device": dev, "text": msg},
            )
            if r.status_code < 300:
                return ToolResult.ok(f"Announced on Alexa device '{dev}': {msg}")
            return ToolResult.fail(f"Voice Monkey announcement failed (HTTP {r.status_code}).")


class ListSmartHomeEntitiesTool(JarvisTool):
    spec = ToolSpec(
        name="list_smart_home_entities",
        description="Lists smart-home devices and scenes from Home Assistant.",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("filter", "string", "Optional keyword to filter entity IDs or friendly names.")],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        s = ctx.settings_store.current
        if not s.home_assistant_url.strip() or not s.home_assistant_token.strip():
            return ToolResult.fail("Home Assistant is not configured in Jarvis Settings.")
        flt = str(args.get("filter") or "").strip().lower()
        url = s.home_assistant_url.rstrip("/") + "/api/states"
        async with httpx.AsyncClient(timeout=10.0) as client:
            r = await client.get(url, headers={"Authorization": f"Bearer {s.home_assistant_token.strip()}"})
            if r.status_code >= 400:
                return ToolResult.fail(f"Home Assistant returned HTTP {r.status_code}.")
            items = []
            for st in r.json():
                eid = str(st.get("entity_id") or "")
                fname = str((st.get("attributes") or {}).get("friendly_name") or eid)
                if flt and flt not in eid.lower() and flt not in fname.lower():
                    continue
                items.append(f"- {eid} ({fname}): {st.get('state')}")
                if len(items) >= 35:
                    break
            return ToolResult.ok("\n".join(items) or "No matching Home Assistant entities.")


class SmartHomeControlTool(JarvisTool):
    spec = ToolSpec(
        name="smart_home_control",
        description="Controls a Home Assistant entity (turn_on, turn_off, toggle, or domain/service call).",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("entity_id", "string", "Home Assistant entity_id (e.g. 'light.desk_lamp', 'scene.focus').", required=True),
            ToolParam("service", "string", "Service action (e.g. 'turn_on', 'turn_off', 'toggle').", required=True),
            ToolParam("brightness_pct", "integer", "Optional light brightness percentage 1-100."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        s = ctx.settings_store.current
        if not s.home_assistant_url.strip() or not s.home_assistant_token.strip():
            return ToolResult.fail("Home Assistant is not configured in Jarvis Settings.")
        eid = str(args.get("entity_id") or "").strip()
        svc = str(args.get("service") or "toggle").strip()
        if "." not in eid:
            return ToolResult.fail("entity_id must be in domain.name format (e.g. light.office).")
        domain = eid.split(".", 1)[0]
        payload: dict[str, Any] = {"entity_id": eid}
        if args.get("brightness_pct") is not None:
            payload["brightness_pct"] = max(1, min(100, int(args["brightness_pct"])))
        url = f"{s.home_assistant_url.rstrip('/')}/api/services/{domain}/{svc}"
        async with httpx.AsyncClient(timeout=10.0) as client:
            r = await client.post(
                url,
                headers={"Authorization": f"Bearer {s.home_assistant_token.strip()}"},
                json=payload,
            )
            if r.status_code < 300:
                return ToolResult.ok(f"Executed {domain}.{svc} on {eid}.")
            return ToolResult.fail(f"Home Assistant error HTTP {r.status_code}: {r.text[:160]}")


# --- Memory, Protocol, and Reminder CRUD (auto-synced with phone) ---


class RememberFactTool(JarvisTool):
    spec = ToolSpec(
        name="remember_fact",
        description="Stores a lasting personal preference or fact into Jarvis's memory bank (synced with your phone).",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("key", "string", "Short identifier key (e.g. 'home_station', 'coffee_order').", required=True),
            ToolParam("content", "string", "The fact or preference to remember.", required=True),
            ToolParam("category", "string", "Optional category (e.g. 'preference', 'work', 'personal')."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        key = str(args.get("key") or "").strip()
        content = str(args.get("content") or "").strip()
        cat = str(args.get("category") or "general").strip()
        if not key or not content:
            return ToolResult.fail("Both 'key' and 'content' are required.")
        ctx.db.upsert_memory(key, content, cat)
        if ctx.phone_hub:
            await ctx.phone_hub.push_sync_snapshot()
        return ToolResult.ok(f"Remembered '{key}': {content}")


class RecallMemoriesTool(JarvisTool):
    spec = ToolSpec(
        name="recall_memories",
        description="Searches or lists saved Jarvis memories.",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("query", "string", "Optional keyword to filter memories.")],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        q = str(args.get("query") or "").strip().lower()
        mems = ctx.db.list_memories()
        if q:
            mems = [m for m in mems if q in m["mem_key"].lower() or q in m["content"].lower()]
        if not mems:
            return ToolResult.ok("No matching memories stored.")
        return ToolResult.ok("\n".join(f"- {m['mem_key']}: {m['content']}" for m in mems[:20]))


class ForgetMemoryTool(JarvisTool):
    spec = ToolSpec(
        name="forget_memory",
        description="Removes a stored fact from Jarvis's memory bank (synced with your phone).",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("key", "string", "Memory key to forget.", required=True)],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        ok = ctx.db.delete_memory(str(args.get("key") or ""))
        if ok and ctx.phone_hub:
            await ctx.phone_hub.push_sync_snapshot()
        return ToolResult.ok("Memory deleted." if ok else "No memory found with that key.")


class CreateProtocolTool(JarvisTool):
    spec = ToolSpec(
        name="create_protocol",
        description="Creates or updates a custom voice-triggered Stark Protocol routine (synced with your phone).",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("name", "string", "Protocol display name.", required=True),
            ToolParam("trigger_phrase", "string", "Voice phrase that triggers the protocol.", required=True),
            ToolParam("command_prompt", "string", "Actions Jarvis should run when triggered.", required=True),
            ToolParam("description", "string", "Short description."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        name = str(args.get("name") or "").strip()
        trig = str(args.get("trigger_phrase") or "").strip()
        prompt = str(args.get("command_prompt") or "").strip()
        desc = str(args.get("description") or prompt[:80]).strip()
        if not name or not trig or not prompt:
            return ToolResult.fail("name, trigger_phrase, and command_prompt are required.")
        ctx.db.upsert_protocol(name, trig, desc, prompt)
        if ctx.phone_hub:
            await ctx.phone_hub.push_sync_snapshot()
        return ToolResult.ok(f"Saved Stark Protocol '{name}' (trigger: \"{trig}\").")


class DeleteProtocolTool(JarvisTool):
    spec = ToolSpec(
        name="delete_protocol",
        description="Deletes a custom Stark Protocol routine.",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("name_or_trigger", "string", "Protocol name or trigger phrase to delete.", required=True)],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        ok = ctx.db.delete_protocol(str(args.get("name_or_trigger") or ""))
        if ok and ctx.phone_hub:
            await ctx.phone_hub.push_sync_snapshot()
        return ToolResult.ok("Protocol removed." if ok else "No matching custom protocol found.")


class ScheduleReminderTool(JarvisTool):
    spec = ToolSpec(
        name="schedule_reminder",
        description="Schedules a proactive spoken reminder or daily Morning Briefing (synced with your phone).",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("title", "string", "Short reminder title.", required=True),
            ToolParam("message", "string", "Spoken reminder message or briefing instructions.", required=True),
            ToolParam("delay_minutes", "integer", "Trigger in N minutes from now."),
            ToolParam("time_hhmm", "string", "Specific 24h clock time like '07:30' or '18:15'."),
            ToolParam("repeat_daily", "boolean", "Repeat every day at the same time."),
            ToolParam("is_briefing", "boolean", "Set true for a live Morning Briefing (weather + status)."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        title = str(args.get("title") or "Jarvis Reminder").strip()
        msg = str(args.get("message") or title).strip()
        delay_min = args.get("delay_minutes")
        time_hhmm = str(args.get("time_hhmm") or "").strip()

        trig_ms: int | None = None
        if delay_min is not None and int(delay_min) > 0:
            trig_ms = int(time.time() * 1000) + int(delay_min) * 60_000
        elif time_hhmm:
            trig_ms = _parse_clock_or_iso_ms(time_hhmm)
        if not trig_ms:
            return ToolResult.fail("Provide either 'delay_minutes' or 'time_hhmm' (e.g. '18:30').")

        rec = ctx.db.add_reminder(
            title=title,
            message=msg,
            trigger_at_ms=trig_ms,
            repeat_daily=bool(args.get("repeat_daily", False)),
            is_briefing=bool(args.get("is_briefing", False)),
        )
        if ctx.phone_hub:
            await ctx.phone_hub.push_sync_snapshot()
        when = datetime.datetime.fromtimestamp(trig_ms / 1000).strftime("%H:%M")
        return ToolResult.ok(f"Scheduled reminder '{title}' for {when}.", data=rec)


class ListRemindersTool(JarvisTool):
    spec = ToolSpec(
        name="list_reminders",
        description="Lists active scheduled spoken reminders and briefings.",
        risk_level=RiskLevel.SAFE,
        params=[],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        rems = ctx.db.list_reminders(active_only=True)
        if not rems:
            return ToolResult.ok("No active reminders scheduled.")
        lines = []
        for r in rems:
            hm = datetime.datetime.fromtimestamp(int(r["trigger_at_ms"]) / 1000).strftime("%Y-%m-%d %H:%M")
            daily = " [daily]" if r.get("repeat_daily") else ""
            lines.append(f"- #{r['id']} {r['title']} at {hm}{daily}: {r['message']}")
        return ToolResult.ok("\n".join(lines))


class CancelReminderTool(JarvisTool):
    spec = ToolSpec(
        name="cancel_reminder",
        description="Cancels an active reminder by ID, sync_uid, or title and syncs cancellation across all mesh devices.",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("id", "integer", "Numeric reminder ID."),
            ToolParam("sync_uid", "string", "Reminder sync_uid."),
            ToolParam("title", "string", "Reminder title substring."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        rid = int(args["id"]) if args.get("id") is not None else None
        sync_uid = str(args.get("sync_uid") or "").strip() or None
        title = str(args.get("title") or "").strip() or None
        ok = ctx.db.delete_reminder(reminder_id=rid, sync_uid=sync_uid, title=title)
        if ok:
            if ctx.phone_hub:
                await ctx.phone_hub.push_sync_snapshot()
            if ctx.notify_ui:
                await ctx.notify_ui({"type": "reminders_updated"})
        return ToolResult.ok("Reminder cancelled across mesh." if ok else "No matching reminder found.")


class DismissReminderTool(JarvisTool):
    spec = ToolSpec(
        name="dismiss_reminder",
        description=(
            "Dismisses a reminder everywhere across the J.A.R.V.I.S. mesh by sync_uid, title, or ID "
            "(sets dismissed_at_ms & active=false so it never fires on any other device)."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("sync_uid", "string", "Reminder sync_uid."),
            ToolParam("title", "string", "Reminder title substring."),
            ToolParam("id", "integer", "Numeric reminder ID."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        sync_uid = str(args.get("sync_uid") or "").strip() or None
        title = str(args.get("title") or "").strip() or None
        rid = int(args["id"]) if args.get("id") is not None else None
        rec = ctx.db.dismiss_reminder(sync_uid=sync_uid, title=title, reminder_id=rid)
        if rec is None:
            return ToolResult.fail("No matching reminder found to dismiss.")
        if ctx.phone_hub:
            await ctx.phone_hub.push_sync_snapshot()
        if ctx.notify_ui:
            await ctx.notify_ui({"type": "reminders_updated", "dismissed_sync_uid": rec.get("sync_uid")})
        return ToolResult.ok(f"Dismissed reminder '{rec.get('title')}' across all mesh devices.", data=rec)


class DeepThinkSpecialistTool(JarvisTool):
    spec = ToolSpec(
        name="deep_think_specialist",
        description=(
            "READ-ONLY deep reasoning, coding, debugging, math/science, and formal proof specialist "
            "(NEVER use for drawing, sketching, putting hats/mustaches/accessories on screen, or editing images — "
            "always call draw_on_screen directly instead). "
            "Auto-switches between Gemini 4 Neon (MEDIUM) and Gemini 4 Carbon (MEDIUM). Use to solve difficult questions, "
            "coding, math/science, or to READ & SOLVE all questions on a visible worksheet/form (include_screen=true) — "
            "then YOU must immediately fill editable fields using pc_locate_and_click/pc_type_text OR place crisp answers onto "
            "static PDF/image worksheets via add_text_box or draw_on_screen."
        ),
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam(
                "task",
                "string",
                "Detailed description of the complex reasoning, coding, debugging, scientific, or planning task.",
                required=True,
            ),
            ToolParam(
                "complexity",
                "string",
                "Optional reasoning tier override: 'auto' (default — routes between Gemini 4 Neon and Gemini 4 Carbon), 'deep' (Gemini 4 Neon), or 'frontier' (Gemini 4 Carbon).",
                enum=["auto", "deep", "frontier"],
            ),
            ToolParam(
                "include_screen",
                "boolean",
                "Set true to attach Privacy-Shielded screenshot(s) of connected Windows monitor(s) for visual analysis.",
            ),
            ToolParam(
                "include_camera",
                "boolean",
                "Set true to attach a live frame from the Windows camera for visual inspection.",
            ),
        ],
    )

    @staticmethod
    def build_strong_client(
        ctx: ToolContext,
        task: str = "",
        complexity: str = "auto",
    ) -> GeminiClient:
        s = ctx.settings_store.current
        route = route_model_for_task(
            task,
            s,
            task_kind="deep_think",
            requested_complexity=complexity,
        )
        return GeminiClient(
            api_key=s.gemini_api_key,
            model=route.model,
            thinking_level=route.thinking_level,
        )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        task = str(args.get("task") or "").strip()
        if not task:
            return ToolResult.fail("Missing 'task' description for deep_think_specialist.")
        s = ctx.settings_store.current
        if not s.gemini_api_key.strip():
            return ToolResult.fail("Gemini API key is required for deep_think_specialist.")

        complexity = str(args.get("complexity") or "auto").strip().lower()
        if complexity not in ("auto", "deep", "frontier"):
            complexity = "auto"

        include_screen = bool(args.get("include_screen", False))
        include_camera = bool(args.get("include_camera", False))
        images: list[tuple[str, bytes]] = []

        if include_screen:
            active_title = await asyncio.to_thread(get_foreground_window_title)
            if is_window_privacy_protected(active_title):
                return ToolResult.fail(
                    f"Deep Think screen attachment blocked by Jarvis Privacy Shield because the active window "
                    f"('{active_title}') appears to be a password manager, private browser, or banking session."
                )
            captures = await asyncio.to_thread(capture_monitors_jpeg_sync, "all")
            images.extend(captures)

        if include_camera:
            cam_caps = await asyncio.to_thread(capture_camera_jpegs_sync, "0")
            images.extend(cam_caps)

        route = route_model_for_task(
            task,
            s,
            task_kind="deep_think",
            requested_complexity=complexity,
        )
        log.info(
            "deep_think_specialist [Model: %s] tier=%s thinking=%s: %s",
            route.model,
            route.tier,
            route.thinking_level,
            route.reason,
        )
        strong_client = self.build_strong_client(ctx, task=task, complexity=complexity)
        try:
            ans = await strong_client.deep_think(task=task, images=images or None)
        except RuntimeError as exc:
            return ToolResult.fail(str(exc))
        clean_ans = str(ans or "").strip()
        if not clean_ans or clean_ans == "No specialist analysis returned.":
            return ToolResult.fail(
                f"Gemini Deep Think ({strong_client.model}) returned an empty response (token budget exhausted)."
            )
        return ToolResult.ok(
            clean_ans,
            data={
                "model": strong_client.model,
                "model_tag": f"[Model: {strong_client.model}]",
                "tier": route.tier,
                "thinking_level": strong_client.thinking_level,
                "reason": route.reason,
                "attached_images": len(images),
            },
        )


def ecosystem_tools() -> list[JarvisTool]:
    return [
        DeepThinkSpecialistTool(),
        LiveWebAnswerTool(),
        FetchWebpageTool(),
        GetWeatherTool(),
        GetPublicTransitTool(),
        AlexaTriggerRoutineTool(),
        AlexaAnnounceTool(),
        ListSmartHomeEntitiesTool(),
        SmartHomeControlTool(),
        RememberFactTool(),
        RecallMemoriesTool(),
        ForgetMemoryTool(),
        CreateProtocolTool(),
        DeleteProtocolTool(),
        ScheduleReminderTool(),
        ListRemindersTool(),
        CancelReminderTool(),
        DismissReminderTool(),
    ]
