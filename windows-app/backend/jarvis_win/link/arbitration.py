"""
<65ms Deterministic N-Way Smart Mesh Wake Arbitration (v5.0.0).

All devices in the J.A.R.V.I.S. mesh (Windows, Android, iOS/iPadOS) run the exact same deterministic
winner rule when 2, 3, or N devices hear the wake phrase simultaneously:
  Rule 1: Unlocked / actively used device(s) beat locked device(s).
  Rule 2: Highest normalized voice RMS (closest microphone) wins if margin > 0.015.
  Rule 3: Actively used device (keyboard/mouse/touch within last 30s) wins close RMS ties.
  Rule 4: Deterministic device_id lexicographic tiebreak (or 'laptop' > min(device) for legacy claims).
"""

from __future__ import annotations

import asyncio
import time
from dataclasses import dataclass
from typing import Awaitable, Callable


@dataclass
class WakeClaim:
    device: str  # "laptop" | "phone" | device_type
    peak_rms: float
    screen_unlocked: bool
    user_active_last_30s: bool
    ts_ms: int
    device_id: str = ""

    def identity(self) -> str:
        return self.device_id.strip() or self.device


def resolve_winner(local: WakeClaim, peer: WakeClaim) -> str:
    """Backward-compatible 2-claim deterministic winner selection (returns winner's `device` or `device_id`)."""
    if local.screen_unlocked != peer.screen_unlocked:
        win = local if local.screen_unlocked else peer
        return win.identity() if (local.device_id and peer.device_id) else win.device
    if abs(local.peak_rms - peer.peak_rms) > 0.015:
        win = local if local.peak_rms > peer.peak_rms else peer
        return win.identity() if (local.device_id and peer.device_id) else win.device
    if local.user_active_last_30s != peer.user_active_last_30s:
        win = local if local.user_active_last_30s else peer
        return win.identity() if (local.device_id and peer.device_id) else win.device
    if local.device_id and peer.device_id:
        return min(local.device_id, peer.device_id)
    return "laptop" if "laptop" in (local.device, peer.device) else min(local.device, peer.device)


def resolve_winner_many(claims: list[WakeClaim]) -> str:
    """
    Deterministic N-way winner selection across arbitrary N simultaneous wake claims.
    Returns winner's `device_id` (falling back to `device` for legacy claims without `device_id`).
    """
    if not claims:
        raise ValueError("resolve_winner_many requires at least one WakeClaim.")
    if len(claims) == 1:
        return claims[0].identity()

    # Deduplicate by identity keeping the latest / highest-RMS claim for each device
    by_id: dict[str, WakeClaim] = {}
    for c in claims:
        cid = c.identity()
        prev = by_id.get(cid)
        if prev is None or c.ts_ms > prev.ts_ms or (c.ts_ms == prev.ts_ms and c.peak_rms > prev.peak_rms):
            by_id[cid] = c
    pool = list(by_id.values())

    # Rule 1: Unlocked beats locked
    unlocked = [c for c in pool if c.screen_unlocked]
    if unlocked:
        pool = unlocked

    # Rule 2: Highest RMS wins when margin > 0.015 (order-independent filter against max_rms)
    max_rms = max(c.peak_rms for c in pool)
    rms_tied = [c for c in pool if (max_rms - c.peak_rms) <= 0.015]
    if rms_tied:
        pool = rms_tied

    # Rule 3: User active in last 30s beats idle
    active = [c for c in pool if c.user_active_last_30s]
    if active:
        pool = active

    # Rule 4: Deterministic tiebreak by device_id (lexicographically smallest wins)
    if any(c.device_id.strip() for c in pool):
        winner = min(pool, key=lambda c: c.identity())
        return winner.identity()

    # Legacy fallback when no device_id is populated
    for c in pool:
        if c.device == "laptop":
            return "laptop"
    return min(c.device for c in pool)


class WakeArbitrator:
    def __init__(self, window_ms: int = 65) -> None:
        self._window_sec = max(0.02, window_ms / 1000.0)
        self._recent_claims: list[tuple[float, WakeClaim]] = []

    def on_peer_claim(self, claim: WakeClaim) -> None:
        now = time.monotonic()
        self._recent_claims = [(ts, c) for ts, c in self._recent_claims if (now - ts) <= 0.5]
        self._recent_claims.append((now, claim))

    def _collect_recent_peer_claims(self, now: float) -> list[WakeClaim]:
        fresh = [(ts, c) for ts, c in self._recent_claims if (now - ts) <= 0.35]
        self._recent_claims = fresh
        return [c for _ts, c in fresh]

    async def arbitrate_local_wake(
        self,
        local_claim: WakeClaim,
        is_peer_connected: bool,
        send_claim_to_peer: Callable[[WakeClaim], Awaitable[None]],
    ) -> tuple[bool, str]:
        """
        Broadcasts local wake claim and collects ALL peer claims arriving during the 65ms window.
        Returns (should_wake, reason).
        """
        if not is_peer_connected:
            return True, "peer_offline"

        # Immediately broadcast our claim so all peers can arbitrate identically
        try:
            await send_claim_to_peer(local_claim)
        except Exception:
            return True, "send_failed"

        # Wait the full 65ms arbitration window so all N mesh peers' claims can arrive
        await asyncio.sleep(self._window_sec)

        now = time.monotonic()
        peer_claims = self._collect_recent_peer_claims(now)
        self._recent_claims.clear()
        if not peer_claims:
            return True, "single_device_timeout"

        all_claims = [local_claim, *peer_claims]
        winner = resolve_winner_many(all_claims)
        local_id = local_claim.identity()
        return (winner == local_id), f"nway_winner={winner}_of_{len(all_claims)}"
