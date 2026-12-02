"""
<65ms Deterministic Smart Dual-Device Wake Arbitration.

Both Windows PC and linked Android phone run the exact same winner rule when both hear "Hey Jarvis":
  Rule 1: Unlocked / actively used device beats locked device.
  Rule 2: Higher normalized voice RMS (closer microphone) wins if delta > 0.015.
  Rule 3: Laptop wins exact ties when keyboard/mouse was active in last 30s; otherwise laptop > phone deterministically.
"""

from __future__ import annotations

import asyncio
import time
from dataclasses import dataclass
from typing import Awaitable, Callable


@dataclass
class WakeClaim:
    device: str  # "laptop" | "phone"
    peak_rms: float
    screen_unlocked: bool
    user_active_last_30s: bool
    ts_ms: int


def resolve_winner(local: WakeClaim, peer: WakeClaim) -> str:
    """Pure deterministic winner selection shared identically between Windows and Android."""
    if local.screen_unlocked != peer.screen_unlocked:
        return local.device if local.screen_unlocked else peer.device
    if abs(local.peak_rms - peer.peak_rms) > 0.015:
        return local.device if local.peak_rms > peer.peak_rms else peer.device
    if local.user_active_last_30s != peer.user_active_last_30s:
        return local.device if local.user_active_last_30s else peer.device
    return "laptop" if "laptop" in (local.device, peer.device) else min(local.device, peer.device)


class WakeArbitrator:
    def __init__(self, window_ms: int = 65) -> None:
        self._window_sec = max(0.02, window_ms / 1000.0)
        self._recent_peer_claim: WakeClaim | None = None
        self._recent_peer_ts = 0.0
        self._waiter: asyncio.Event | None = None

    def on_peer_claim(self, claim: WakeClaim) -> None:
        self._recent_peer_claim = claim
        self._recent_peer_ts = time.monotonic()
        if self._waiter is not None:
            self._waiter.set()

    async def arbitrate_local_wake(
        self,
        local_claim: WakeClaim,
        is_peer_connected: bool,
        send_claim_to_peer: Callable[[WakeClaim], Awaitable[None]],
    ) -> tuple[bool, str]:
        """
        Broadcasts local wake claim and waits up to 65ms for peer claim.
        Returns (should_wake, reason).
        """
        if not is_peer_connected:
            return True, "peer_offline"

        # Immediately broadcast our claim so phone can decide too
        try:
            await send_claim_to_peer(local_claim)
        except Exception:
            return True, "send_failed"

        # Check if peer claim already arrived within the last 350ms
        now = time.monotonic()
        if self._recent_peer_claim is not None and (now - self._recent_peer_ts) <= 0.35:
            peer = self._recent_peer_claim
            self._recent_peer_claim = None
            winner = resolve_winner(local_claim, peer)
            return (winner == local_claim.device), f"peer_early_winner={winner}"

        # Wait up to 65ms for a simultaneous peer claim
        evt = asyncio.Event()
        self._waiter = evt
        try:
            await asyncio.wait_for(evt.wait(), timeout=self._window_sec)
            peer = self._recent_peer_claim
            self._recent_peer_claim = None
            if peer is None:
                return True, "no_peer_claim"
            winner = resolve_winner(local_claim, peer)
            return (winner == local_claim.device), f"dual_winner={winner}"
        except asyncio.TimeoutError:
            return True, "single_device_timeout"
        finally:
            self._waiter = None
