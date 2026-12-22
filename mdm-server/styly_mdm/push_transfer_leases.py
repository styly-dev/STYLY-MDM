"""Short-lived HTTP permissions for one Push assignment and transfer slot."""

from __future__ import annotations

import asyncio
import secrets
import time
from dataclasses import dataclass, field
from typing import Any, Literal

from .transfer_registry import TransferKey

TRANSFER_IDLE_SECONDS = 60.0


@dataclass(slots=True)
class PushTransferLease:
    key: TransferKey
    artifact_id: str
    token: str
    last_progress: float
    accepted: bool = False
    started: bool = False
    # A manifest job prepares until its manifest was served or data flows.
    preparing: bool = False
    preparation_started: float | None = None
    task: asyncio.Task[Any] | None = None
    transport: Any = None
    claim_lock: asyncio.Lock = field(default_factory=asyncio.Lock)


class PushTransferLeases:
    """An in-memory lease dies with the server process or its transfer slot."""

    def __init__(self) -> None:
        self._by_key: dict[TransferKey, PushTransferLease] = {}
        self._by_token: dict[str, PushTransferLease] = {}

    def issue(
        self, key: TransferKey, artifact_id: str, *, wait_for_manifest: bool = False,
    ) -> PushTransferLease:
        self.revoke_now(key)
        token = secrets.token_urlsafe(32)
        lease = PushTransferLease(
            key, artifact_id, token, time.monotonic(), preparing=wait_for_manifest,
        )
        self._by_key[key] = lease
        self._by_token[token] = lease
        return lease

    def is_current(self, lease: PushTransferLease) -> bool:
        """Return whether this exact lease has not been revoked or replaced."""
        return self._by_key.get(lease.key) is lease

    def accept(self, key: TransferKey, token: str | None) -> None:
        """Start one bounded preparation window, without extending an active stream."""
        lease = self._by_key.get(key)
        if lease is not None and lease.token == token and not lease.accepted:
            lease.accepted = True
            lease.preparation_started = time.monotonic()
            if not lease.started:
                lease.last_progress = time.monotonic()

    def last_progress(self, key: TransferKey) -> float | None:
        lease = self._by_key.get(key)
        return lease.last_progress if lease is not None else None

    def token(self, key: TransferKey) -> str | None:
        lease = self._by_key.get(key)
        return lease.token if lease is not None else None

    def valid(self, artifact_id: str, token: str) -> bool:
        lease = self._by_token.get(token)
        return lease is not None and lease.artifact_id == artifact_id

    async def claim(
        self,
        artifact_id: str,
        token: str,
        task: asyncio.Task[Any],
        transport: Any,
    ) -> Literal["claimed", "revoked"]:
        lease = self._by_token.get(token)
        if lease is None or lease.artifact_id != artifact_id or transport is None:
            return "revoked"
        # Serialize reconnects so a later request cannot race an older handler's exit.
        async with lease.claim_lock:
            if self._by_token.get(token) is not lease:
                return "revoked"
            previous_task = lease.task
            if previous_task is not None and previous_task is not task:
                if lease.transport is not None:
                    lease.transport.abort()
                previous_task.cancel()
                await asyncio.gather(previous_task, return_exceptions=True)
                if self._by_token.get(token) is not lease:
                    return "revoked"
            if not lease.started:
                lease.started = True
                # A GET must not extend the idle window of an accepted job that prepares offline.
                if not (lease.preparing and lease.accepted):
                    lease.last_progress = time.monotonic()
                    lease.preparation_started = lease.last_progress
            lease.task = task
            lease.transport = transport
            return "claimed"

    def progress(self, token: str, byte_count: int) -> None:
        if byte_count > 0:
            lease = self._by_token.get(token)
            if lease is not None:
                # A data response can win the race with the manifest handler's final
                # callback. Once blob bytes flow, preparation is complete.
                lease.preparing = False
                lease.last_progress = time.monotonic()

    def manifest_ready(self, token: str) -> None:
        lease = self._by_token.get(token)
        if lease is not None and lease.preparing:
            lease.preparing = False
            lease.last_progress = time.monotonic()

    def idle_seconds_remaining(
        self, lease: PushTransferLease, preparation_timeout: float, *, connected: bool,
    ) -> float:
        """Apply the idle window, plus a fixed cap while a manifest job prepares.

        Preparation sends no bytes, so an open management connection counts as
        progress until the cap. An offline device gets only the usual idle window.
        The cap starts at acceptance or, until then, at the first GET.
        """
        now = time.monotonic()
        capped = float("inf")
        if lease.preparing and lease.preparation_started is not None:
            if connected:
                lease.last_progress = now
            capped = preparation_timeout - (now - lease.preparation_started)
        return min(capped, TRANSFER_IDLE_SECONDS - (now - lease.last_progress))

    def unclaim(self, token: str, task: asyncio.Task[Any]) -> None:
        lease = self._by_token.get(token)
        if lease is not None and lease.task is task:
            lease.task = None
            lease.transport = None

    def revoke_now(self, key: TransferKey) -> asyncio.Task[Any] | None:
        lease = self._by_key.pop(key, None)
        if lease is None:
            return None
        self._by_token.pop(lease.token, None)
        if lease.transport is not None:
            lease.transport.abort()
        if lease.task is not None:
            lease.task.cancel()
        return lease.task

    async def expire(self, key: TransferKey, token: str) -> bool:
        lease = self._by_key.get(key)
        if lease is None or lease.token != token:
            return False
        task = self.revoke_now(key)
        if task is not None and task is not asyncio.current_task():
            await asyncio.gather(task, return_exceptions=True)
        return True
