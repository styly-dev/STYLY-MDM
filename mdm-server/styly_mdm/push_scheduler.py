"""Durable per-device Push/Sync scheduler for Issue #91."""

from __future__ import annotations

import asyncio
import json
import logging
import sqlite3
import time
from collections.abc import Awaitable, Callable, Mapping
from dataclasses import dataclass
from typing import Any
from urllib.parse import parse_qsl, urlencode, urljoin, urlsplit, urlunsplit

from .push_job_manager import PushJobManager
from .push_job_store import StoreConflict, StoreNotFound, now_ms
from .push_transfer_leases import (
    PushTransferLease,
    PushTransferLeases,
    TRANSFER_IDLE_SECONDS,
)
from .push_jobs import (
    ACTIVE_DEVICE_STATES,
    CAP_PUSH_MANIFEST_V1,
    PUSH_JOB_CAPABILITIES,
    DeviceState,
    ProtocolMode,
    ProgressEvent,
)
from .transfer_registry import TransferKey, TransferRegistry

log = logging.getLogger("stylymdm.push")

_RUN_RETRY_DELAY = 1.0
_TRANSFER_IDLE_POLL_INTERVAL = 1.0


class ConnectionOwnerChanged(ConnectionError):
    pass


@dataclass(slots=True)
class LiveSession:
    device_id: str
    session_id: str
    ws: Any
    capabilities: frozenset[str]
    process_instance_id: str | None
    owner_lock: asyncio.Lock
    http_base: str
    # False while the client reports unavailable durable Push state. Its answers
    # would not be authoritative evidence, so no reconciliation is requested.
    push_state_available: bool = True


@dataclass(slots=True)
class ReconciliationProbe:
    session: LiveSession
    job_id: str
    attempt: int
    artifact_id: str | None
    status: str = "checking"
    task: asyncio.Task[None] | None = None


class PushScheduler:
    def __init__(
        self,
        *,
        manager: PushJobManager,
        transfer_registry: TransferRegistry,
        transfer_slots: Callable[[], asyncio.Semaphore],
        sessions: Callable[[], Mapping[str, LiveSession]],
        publish: Callable[[dict[str, Any]], Awaitable[None]],
        send_timeout: float,
        accept_timeout: float,
        accept_reconciliation_timeout: float,
        reconciliation_timeout: float,
        leases: PushTransferLeases,
        reconciliation_changed: Callable[[], None] | None = None,
    ) -> None:
        self.manager = manager
        self.transfer_registry = transfer_registry
        self.transfer_slots = transfer_slots
        self.sessions = sessions
        self.publish = publish
        self.send_timeout = send_timeout
        self.accept_timeout = accept_timeout
        self.accept_reconciliation_timeout = accept_reconciliation_timeout
        self.reconciliation_timeout = reconciliation_timeout
        self.leases = leases
        self.reconciliation_changed = reconciliation_changed
        self.reconciliation_probes: dict[str, ReconciliationProbe] = {}
        self.reconciliation_revision = 0
        self._wake = asyncio.Event()
        self._runner: asyncio.Task[None] | None = None
        self._stopping = False
        self._dispatch_tasks: dict[asyncio.Task[None], str] = {}
        self._accept_waiters: dict[
            tuple[str, str, int], asyncio.Future[tuple[str, dict[str, Any]]]
        ] = {}
        self._dispatch_waiters: dict[
            asyncio.Task[Any],
            tuple[
                TransferKey,
                asyncio.Future[str],
                asyncio.Future[tuple[str, dict[str, Any]]] | None,
            ],
        ] = {}

    def start(self) -> None:
        if not self._stopping and (self._runner is None or self._runner.done()):
            self._runner = asyncio.create_task(self._run(), name="push-job-scheduler")
            self._wake.set()

    async def stop(self) -> None:
        self._stopping = True
        probe_tasks = [probe.task for probe in self.reconciliation_probes.values() if probe.task]
        for device_id in tuple(self.reconciliation_probes):
            self.forget_reconciliation(device_id)
        if self._runner is not None:
            self._runner.cancel()
        for task in tuple(self._dispatch_tasks):
            task.cancel()
        await asyncio.gather(
            *(
                task
                for task in (
                    ([self._runner] if self._runner else [])
                    + list(self._dispatch_tasks) + probe_tasks
                )
            ),
            return_exceptions=True,
        )
        self._runner = None
        self._dispatch_tasks.clear()
        for future in self._accept_waiters.values():
            if not future.done():
                future.cancel()
        self._accept_waiters.clear()
        self._dispatch_waiters.clear()
        self._stopping = False

    def wake(self) -> None:
        if self._runner is None or self._runner.done():
            self.start()
        self._wake.set()

    def has_live_acceptance_waiter(
        self, job_id: str, device_id: str, attempt: int
    ) -> bool:
        """Return whether the local dispatch task still owns the exact ACK wait."""

        waiter = self._accept_waiters.get((job_id, device_id, attempt))
        if waiter is None or waiter.done():
            return False
        expected_key = TransferKey("push", device_id, job_id, attempt)
        return any(
            not task.done()
            and key == expected_key
            and accept_future is waiter
            for task, (key, _transfer_future, accept_future) in self._dispatch_waiters.items()
        )

    def transfer_owner(self, key: TransferKey) -> tuple[str | None, asyncio.Future[str] | None]:
        """Capture HTTP ownership before awaiting a report's durable validation."""
        return self.leases.token(key), self.transfer_registry.get(key)

    async def reconcile_active_transfer(
        self, job_id: str, device_id: str, attempt: int,
        *, owner: tuple[str | None, asyncio.Future[str] | None] | None = None,
    ) -> None:
        """Confirm acceptance only for the report's original, uncancelled owner."""
        key = TransferKey("push", device_id, job_id, attempt)
        token, future = owner if owner is not None else self.transfer_owner(key)
        assignment = await self.manager.assignment(job_id, device_id)
        if (
            token is None or self.leases.token(key) != token
            or self.transfer_registry.get(key) is not future
        ):
            return
        if future is None or future.done():
            self.leases.revoke_now(key)
            return
        if (
            assignment is None or assignment.get("attempt") != attempt
            or assignment.get("cancel_requested_at") is not None
            or assignment["state"] != DeviceState.DOWNLOADING.value
        ):
            return
        self.leases.accept(key, token)
        accept_waiter = self._accept_waiters.get((job_id, device_id, attempt))
        if accept_waiter is not None and not accept_waiter.done():
            accept_waiter.set_result(("accepted", {}))

    async def _run(self) -> None:
        while True:
            await self._wake.wait()
            self._wake.clear()
            while True:
                try:
                    # A disconnect can requeue work while its task still waits
                    # for a slot. Keep one local task per device until it exits.
                    eligible_devices = self.sessions().keys() - set(self._dispatch_tasks.values())
                    assignment = await self.manager.claim_next(eligible_devices)
                    if assignment is None:
                        break
                    job_id = assignment["job"]["job_id"]
                    device_id = assignment["device_id"]
                    task = asyncio.create_task(
                        self._dispatch_assignment(assignment),
                        name=f"push-{job_id}-{device_id}",
                    )
                    self._dispatch_tasks[task] = device_id
                    task.add_done_callback(self._dispatch_done)
                except Exception:
                    log.exception("Unexpected failure in Push scheduler loop")
                    await asyncio.sleep(_RUN_RETRY_DELAY)

    def _dispatch_done(self, task: asyncio.Task[None]) -> None:
        self._dispatch_tasks.pop(task, None)
        if task.cancelled():
            return
        error = task.exception()
        if error is not None:
            log.error(
                "Unexpected Push dispatch failure",
                exc_info=(type(error), error, error.__traceback__),
            )
        self.wake()

    async def _dispatch_assignment(self, assignment: dict[str, Any]) -> None:
        try:
            await self._dispatch_assignment_inner(assignment)
        except asyncio.CancelledError:
            raise
        except Exception as error:
            log.exception(
                "Unexpected Push dispatch failure for %s/%s",
                assignment["job"]["job_id"],
                assignment["device_id"],
            )
            await self._recover_unexpected_dispatch_failure(assignment, error)

    async def _dispatch_assignment_inner(self, assignment: dict[str, Any]) -> None:
        job = assignment["job"]
        job_id = job["job_id"]
        device_id = assignment["device_id"]
        attempt = assignment["attempt"]
        key = TransferKey("push", device_id, job_id, attempt)
        loop = asyncio.get_running_loop()
        transfer_future: asyncio.Future[str] = loop.create_future()

        async with self.transfer_slots():
            session = self.sessions().get(device_id)
            if session is None:
                # Same rule as a disconnect: never-started work fails, while a
                # pending resume returns to a manual Resume wait.
                try:
                    for snapshot in await self.manager.settle_offline_before_dispatch(
                        device_id, job_id
                    ):
                        await self.publish(snapshot)
                finally:
                    self.wake()
                return

            if not session.push_state_available:
                await self._settle_rejection(
                    job_id, device_id,
                    {DeviceState.WAITING_TRANSFER},
                    {"reason": "client_persistence_unavailable"},
                )
                return
            if not PUSH_JOB_CAPABILITIES <= session.capabilities:
                await self._fail_current(
                    job_id,
                    device_id,
                    {DeviceState.WAITING_TRANSFER},
                    "capability_changed_before_dispatch",
                    "Live session no longer supports push_job_id_v1, push_resume_v1, "
                    "and push_manifest_v1",
                )
                return

            # Register before the canonical waiting_transfer -> dispatching commit. A
            # client frame can arrive immediately after send; no completion window may
            # exist without an exact waiter.
            self.transfer_registry.register(key, transfer_future)
            accept_future: asyncio.Future[tuple[str, dict[str, Any]]] = loop.create_future()
            self._accept_waiters[(job_id, device_id, attempt)] = accept_future
            current_task = asyncio.current_task()
            if current_task is not None:
                self._dispatch_waiters[current_task] = (
                    key,
                    transfer_future,
                    accept_future,
                )
            accept_deadline = now_ms() + int(self.accept_timeout * 1000)
            try:
                snapshot = await self.manager.prepare_dispatch(
                    job_id,
                    device_id,
                    accept_deadline=accept_deadline,
                )
            except BaseException:
                self._clear_dispatch_waiters(key, transfer_future, accept_future)
                raise
            try:
                await self.publish(snapshot)
            except BaseException:
                self._clear_dispatch_waiters(key, transfer_future, accept_future)
                raise

            if snapshot["devices"][device_id]["state"] != DeviceState.DISPATCHING.value:
                self._clear_dispatch_waiters(key, transfer_future, accept_future)
                return
            try:
                # REGISTER replacement, disconnect, final owner check, and send all
                # share this per-device lock. The final assignment read and
                # bounded send run while this owner is still current.
                async with session.owner_lock:
                    current = self.sessions().get(device_id)
                    if current is not session or current.session_id != session.session_id:
                        raise ConnectionOwnerChanged(
                            "device WebSocket owner changed before command send"
                        )
                    assignment_now = await self.manager.assignment(job_id, device_id)
                    if assignment_now is None or assignment_now.get("cancel_requested_at") is not None:
                        self._clear_dispatch_waiters(key, transfer_future, accept_future)
                        return
                    if not session.push_state_available:
                        await self._settle_rejection(
                            job_id, device_id, {DeviceState.DISPATCHING},
                            {"reason": "client_persistence_unavailable"},
                        )
                        self._clear_dispatch_waiters(key, transfer_future, accept_future)
                        return
                    artifact = snapshot["artifact"]
                    assert artifact is not None
                    lease = self.leases.issue(
                        key,
                        artifact["artifact_id"],
                        wait_for_manifest=(
                            artifact.get("artifact_format") == CAP_PUSH_MANIFEST_V1
                        ),
                    )
                    command = self._command(
                        snapshot,
                        device_id,
                        session.http_base,
                        lease_token=lease.token,
                    )
                    await asyncio.wait_for(
                        session.ws.send_str(json.dumps(command, separators=(",", ":"))),
                        self.send_timeout,
                    )
            except ConnectionOwnerChanged as exc:
                self.transfer_registry.release_exact(key, "connection_replaced")
                self._clear_dispatch_waiters(key, transfer_future, accept_future)
                await self._requeue_after_send_race(job_id, device_id, str(exc))
                return
            except asyncio.CancelledError:
                self._clear_dispatch_waiters(key, transfer_future, accept_future)
                raise
            except BaseException as exc:
                self.transfer_registry.release_exact(key, "command_send_failed")
                self._clear_dispatch_waiters(key, transfer_future, accept_future)
                await self._fail_current(
                    job_id,
                    device_id,
                    {DeviceState.DISPATCHING},
                    "command_send_failed",
                    f"Could not send EXECUTE_PUSH_FILES: {exc}",
                )
                return

            try:
                accepted = await self._await_acceptance(
                    session,
                    snapshot,
                    device_id,
                    accept_future,
                    key,
                    accept_deadline,
                )
            except BaseException:
                self._clear_dispatch_waiters(key, transfer_future, accept_future)
                raise
            if not accepted:
                self._clear_dispatch_waiters(key, transfer_future, accept_future)
                return

            try:
                while await self._wait_for_transfer_or_stall(
                    lease, transfer_future
                ) and not await self._expire_stalled_transfer(lease, transfer_future):
                    pass
            finally:
                self._clear_dispatch_waiters(key, transfer_future, accept_future)

    async def _wait_for_transfer_or_stall(
        self,
        lease: PushTransferLease,
        future: asyncio.Future[str],
    ) -> bool:
        """Wait without an overall cap while this lease's server writes progress.

        Return True when the lease stalled or was revoked before ``future`` settled.
        """

        while not future.done():
            if not self.leases.is_current(lease):
                return True
            if lease.wait_for_manifest and not lease.manifest_ready:
                remaining = self.reconciliation_timeout - (
                    time.monotonic() - self.leases.preparation_started_at(lease)
                )
            else:
                remaining = TRANSFER_IDLE_SECONDS - (time.monotonic() - lease.last_progress)
            if remaining <= 0:
                return True
            timeout = min(remaining, _TRANSFER_IDLE_POLL_INTERVAL)
            try:
                await asyncio.wait_for(asyncio.shield(future), timeout)
            except asyncio.TimeoutError:
                continue
        return False

    def _transfer_is_stalled(self, lease: PushTransferLease) -> bool:
        if lease.wait_for_manifest and not lease.manifest_ready:
            return time.monotonic() - self.leases.preparation_started_at(lease) >= self.reconciliation_timeout
        return time.monotonic() - lease.last_progress >= TRANSFER_IDLE_SECONDS

    async def _expire_stalled_transfer(
        self,
        lease: PushTransferLease,
        future: asyncio.Future[str],
    ) -> bool:
        """Fence an idle job-v1 transfer, then stop its HTTP stream before release.

        Return True when the waiter should stop, or False when progress resumed.
        While ``future`` is the registered waiter for its key, the only lease that
        can exist for that key is this one: ``issue`` runs only after an exclusive
        ``register``. A revoked lease therefore leaves no permit to protect.
        """

        key = lease.key
        if future.done() or self.transfer_registry.get(key) is not future:
            return True
        if not self.leases.is_current(lease):
            # Revoked elsewhere, for example by cancellation. No HTTP handler can
            # claim this permit any more, so release only this exact waiter.
            self.transfer_registry.release_exact(key, "lease_missing")
            return True
        if not self._transfer_is_stalled(lease):
            return False
        persistence_error: Exception | None = None
        snapshot = None
        try:
            active = await self.manager.active_assignment_for_device(key.device_id)
            if (
                self.leases.is_current(lease)
                and self.transfer_registry.get(key) is future
                and not future.done()
                and self._transfer_is_stalled(lease)
                and active is not None
                and active.get("job_id") == key.job_id
                and active.get("attempt") == key.attempt
            ):
                current = DeviceState(active["state"])
                if current in {
                    DeviceState.DISPATCHING,
                    DeviceState.DOWNLOADING,
                    DeviceState.VALIDATING,
                    DeviceState.APPLYING,
                    DeviceState.RECONCILING,
                }:
                    snapshot = await self.manager.mark_reconciling(
                        key.job_id,
                        key.device_id,
                        expected={current},
                        reason="transfer_stalled",
                        deadline=now_ms() + int(self.reconciliation_timeout * 1000),
                    )
                    try:
                        await self.publish(snapshot)
                    except (ConnectionError, asyncio.TimeoutError):
                        log.info(
                            "Could not publish stalled Push transfer state for %s/%s",
                            key.job_id,
                            key.device_id,
                        )
        except StoreConflict:
            pass
        except Exception as error:
            # Cleanup still owns the HTTP stream and shared permit. After joining
            # them, let the outer dispatch recovery retry the durable transition.
            persistence_error = error

        # Keep the shared permit until the handler has stopped and released its
        # response/file resources. The registry hook below is only a fallback for
        # other terminal paths; it is intentionally after this awaited join.
        if (
            not self.leases.is_current(lease)
            or self.transfer_registry.get(key) is not future
            or future.done()
            or not self._transfer_is_stalled(lease)
        ):
            # Settled, revoked, or resumed while marking; the next wait decides.
            if persistence_error is not None:
                raise persistence_error
            return future.done()
        await self.leases.expire(key, lease.token)
        if self.transfer_registry.get(key) is future and not future.done():
            self.transfer_registry.release_exact(key, "transfer_stalled")
        if persistence_error is not None:
            raise persistence_error
        session = self.sessions().get(key.device_id)
        if snapshot is not None and session is not None:
            try:
                await self.send_reconcile(session, snapshot, key.device_id)
            except (ConnectionError, asyncio.TimeoutError):
                log.info("Could not probe stalled Push transfer for %s/%s", key.job_id, key.device_id)
        return True

    def _clear_dispatch_waiters(
        self,
        key: TransferKey,
        transfer_future: asyncio.Future[str],
        accept_future: asyncio.Future[tuple[str, dict[str, Any]]] | None,
    ) -> None:
        assert key.job_id is not None
        assert key.attempt is not None
        if not transfer_future.done():
            transfer_future.cancel()
        self.transfer_registry.remove_if_same(key, transfer_future)
        accept_key = (key.job_id, key.device_id, key.attempt)
        if accept_future is not None and self._accept_waiters.get(accept_key) is accept_future:
            self._accept_waiters.pop(accept_key, None)
            if not accept_future.done():
                accept_future.cancel()
        current_task = asyncio.current_task()
        if current_task is not None:
            owned = self._dispatch_waiters.get(current_task)
            if owned is not None and owned[1] is transfer_future:
                self._dispatch_waiters.pop(current_task, None)
        self.wake()

    async def _recover_unexpected_dispatch_failure(
        self, assignment: dict[str, Any], error: Exception
    ) -> None:
        """Recover durable ownership after an unexpected dispatch-task exception."""

        job_id = assignment["job"]["job_id"]
        device_id = assignment["device_id"]
        attempt = assignment["attempt"]
        current_task = asyncio.current_task()
        owned = (
            self._dispatch_waiters.pop(current_task, None)
            if current_task is not None
            else None
        )
        if owned is not None:
            self._clear_dispatch_waiters(*owned)

        while not self._stopping:
            try:
                current_row = await self.manager.assignment(job_id, device_id)
                if current_row is None or current_row["attempt"] != attempt:
                    return
                current = DeviceState(current_row["state"])
                if current is DeviceState.WAITING_TRANSFER:
                    snapshot = await self.manager.transition_device(
                        job_id,
                        device_id,
                        expected={DeviceState.WAITING_TRANSFER},
                        target=DeviceState.QUEUED,
                        fields={
                            "queue_reason": "dispatch_recovery",
                            "failure_code": None,
                            "failure_detail": str(error)[:2000],
                        },
                    )
                    await self.publish(snapshot)
                    return
                if current in {
                    DeviceState.DISPATCHING,
                    DeviceState.DOWNLOADING,
                    DeviceState.VALIDATING,
                    DeviceState.APPLYING,
                }:
                    pre_accept = current is DeviceState.DISPATCHING and (
                        current_row.get("accepted_at") is None
                    )
                    timeout = (
                        self.accept_reconciliation_timeout
                        if pre_accept
                        else self.reconciliation_timeout
                    )
                    snapshot = await self.manager.mark_reconciling(
                        job_id,
                        device_id,
                        expected={current},
                        reason="unexpected_dispatch_failure",
                        deadline=now_ms() + int(timeout * 1000),
                    )
                elif current is DeviceState.RECONCILING:
                    snapshot = await self.manager.get_snapshot(job_id)
                else:
                    return

                await self.publish(snapshot)
                session = self.sessions().get(device_id)
                if (
                    session is not None
                    and current_row.get("protocol_mode") == ProtocolMode.JOB_V1.value
                ):
                    try:
                        await self.send_reconcile(session, snapshot, device_id)
                    except (ConnectionError, asyncio.TimeoutError):
                        log.info(
                            "Could not send recovery reconciliation for %s/%s",
                            job_id,
                            device_id,
                        )
                return
            except asyncio.CancelledError:
                raise
            except StoreConflict:
                await asyncio.sleep(_RUN_RETRY_DELAY)
            except Exception:
                log.exception(
                    "Could not recover Push dispatch ownership for %s/%s",
                    job_id,
                    device_id,
                )
                await asyncio.sleep(_RUN_RETRY_DELAY)

    async def _await_acceptance(
        self,
        session: LiveSession,
        snapshot: dict[str, Any],
        device_id: str,
        accept_future: asyncio.Future[tuple[str, dict[str, Any]]],
        key: TransferKey,
        accept_deadline: int,
    ) -> bool:
        job_id = snapshot["job_id"]
        attempt = snapshot["devices"][device_id]["attempt"]
        transfer_future = self.transfer_registry.get(key)
        lease_token = self.leases.token(key)
        try:
            outcome, payload = await asyncio.wait_for(accept_future, self.accept_timeout)
        except asyncio.TimeoutError:
            deadline = now_ms() + int(self.accept_reconciliation_timeout * 1000)
            try:
                changed, next_snapshot = await self.manager.mark_acceptance_reconciling(
                    job_id,
                    device_id,
                    expected_accept_deadline=accept_deadline,
                    reconciliation_deadline=deadline,
                )
            except StoreConflict:
                # Disconnect can win the timeout race without ending the HTTP
                # transfer. A late active report can also win after the ACK waiter
                # times out. Retain only this exact HTTP owner; terminal,
                # interrupted, cancelled, or subsequently replayed work must not
                # inherit its slot or URL.
                current = await self.manager.assignment(job_id, device_id)
                return bool(
                    current is not None
                    and current["attempt"] == attempt
                    and (
                        (
                            current["state"] == DeviceState.RECONCILING.value
                            and current.get("reconciliation_reason") in {
                                "disconnect_before_accept", "device_disconnect"
                            }
                        )
                        or (
                            current["state"] == DeviceState.DOWNLOADING.value
                            and current.get("accepted_at") is not None
                        )
                    )
                    # Disconnect clears accept_deadline; the exact waiter and
                    # lease below remain the local dispatch ownership proof.
                    and current.get("accept_deadline") in {None, accept_deadline}
                    and current.get("cancel_requested_at") is None
                    and transfer_future is not None
                    and not transfer_future.done()
                    and self.transfer_registry.get(key) is transfer_future
                    and lease_token is not None
                    and self.leases.token(key) == lease_token
                )
            if changed:
                await self.publish(next_snapshot)
            try:
                await self.send_reconcile(session, next_snapshot, device_id)
            except (ConnectionError, asyncio.TimeoutError):
                # Management connectivity is independent of HTTP progress. The
                # transfer watchdog still releases a missing or stalled lease.
                log.info("Could not probe Push acceptance for %s/%s", job_id, device_id)
            return True

        if outcome == "accepted":
            self.leases.accept(key, lease_token)
            try:
                progress = await self.manager.record_progress(
                    job_id, device_id, ProgressEvent.ACCEPTED,
                )
                await self.publish(progress.snapshot)
            except StoreConflict:
                pass
            return True

        if outcome == "busy":
            continue_transfer = await self._handle_busy(
                snapshot, device_id, payload, owner=(lease_token, transfer_future),
            )
            if continue_transfer:
                return True
            self.transfer_registry.release_exact(key, "device_busy")
            return False

        await self._settle_rejection(
            job_id, device_id,
            {DeviceState.DISPATCHING, DeviceState.RECONCILING}, payload,
        )
        return False

    async def _settle_rejection(
        self, job_id: str, device_id: str, expected: set[DeviceState],
        payload: dict[str, Any],
    ) -> None:
        """Normal, late, and pre-send rejections share one committed decision."""
        reason = payload.get("reason")
        if not isinstance(reason, str) or not reason:
            reason = "command_rejected"
        detail = payload.get("detail")
        if not isinstance(detail, str) or not detail:
            detail = reason
        while True:
            try:
                snapshot = await self.manager.settle_command_rejection(
                    job_id, device_id, reason, detail, expected=expected,
                )
                break
            except (StoreConflict, StoreNotFound):
                return
            except (OSError, sqlite3.OperationalError):
                # Retain this decision; generic dispatch recovery would replace
                # the manual wait with a finite reconciliation deadline.
                log.exception("Retrying Push rejection settlement for %s/%s", job_id, device_id)
                await asyncio.sleep(_RUN_RETRY_DELAY)
        # Release only after the durable decision commits.
        self.transfer_registry.release_exact(
            TransferKey("push", device_id, job_id, 1), "command_rejected",
        )
        await self.publish(snapshot)
        self.wake()

    async def _handle_busy(
        self,
        snapshot: dict[str, Any],
        device_id: str,
        payload: dict[str, Any],
        *,
        owner_lock_held: bool = False,
        owner: tuple[str | None, asyncio.Future[str] | None] | None = None,
    ) -> bool:
        job_id = snapshot["job_id"]
        key = TransferKey("push", device_id, job_id, 1)
        active = payload.get("active_job")
        if not isinstance(active, dict):
            active = {}
        active_job_id = active.get("job_id")
        active_attempt = active.get("attempt")

        if active_job_id == job_id and active_attempt == 1:
            owner = owner if owner is not None else self.transfer_owner(key)
            # A duplicate-safe client should normally answer ACCEPTED, but treating
            # this exact identity as accepted is safer than creating a second worker.
            try:
                progress = await self.manager.record_progress(
                    job_id, device_id, ProgressEvent.ACCEPTED,
                )
                await self.reconcile_active_transfer(job_id, device_id, 1, owner=owner)
                await self.publish(progress.snapshot)
            except StoreConflict:
                return False
            return True

        known = None
        if isinstance(active_job_id, str) and active_attempt == 1:
            known = await self.manager.assignment(active_job_id, device_id)
        if known is not None:
            known_state = DeviceState(known["state"])
            fence = await self.manager.fenced_assignment_for_device(device_id)
            matches_fence = bool(
                fence
                and fence.get("blocking_job_id") == active_job_id
                and fence.get("blocking_attempt") == 1
            )
            if known_state in ACTIVE_DEVICE_STATES or (
                known_state is DeviceState.UNCONFIRMED and matches_fence
            ):
                try:
                    queued = await self.manager.transition_device(
                        job_id,
                        device_id,
                        expected={DeviceState.DISPATCHING, DeviceState.RECONCILING},
                        target=DeviceState.QUEUED,
                        fields={
                            "queue_reason": "same_device_job",
                            "accept_deadline": None,
                        },
                    )
                    await self.publish(queued)
                except StoreConflict:
                    return False
                if matches_fence:
                    live = self.sessions().get(device_id)
                    if live is not None:
                        await self.send_exact_reconcile(
                            live,
                            active_job_id,
                            1,
                            known.get("artifact_id"),
                            owner_lock_held=owner_lock_held,
                        )
                self.wake()
                return False

        # The client asserts an execution that cannot be tied to local canonical
        # state. Preserve that ambiguity in a persistent opaque fence and fail this
        # assignment rather than queueing forever or risking parallel apply.
        opaque = self.manager.opaque_identity_for_active(active)
        protocol = (
            ProtocolMode.LEGACY if active.get("legacy") is True else ProtocolMode.JOB_V1
        )
        live = self.sessions().get(device_id)
        fence_snapshots = await self.manager.add_opaque_fence(
            device_id,
            opaque or "unknown-active-job",
            protocol,
            live.process_instance_id if live else None,
            "client reported an active Push/Sync execution unknown to this server",
        )
        for affected in fence_snapshots:
            await self.publish(affected)
        await self._fail_current(
            job_id,
            device_id,
            {DeviceState.DISPATCHING, DeviceState.RECONCILING},
            "client_state_conflict",
            "Device reported an active Push/Sync execution that is not canonical on this server",
        )
        return False

    async def _requeue_after_send_race(
        self, job_id: str, device_id: str, detail: str
    ) -> None:
        try:
            snapshot = await self.manager.transition_device(
                job_id,
                device_id,
                expected={DeviceState.DISPATCHING},
                target=DeviceState.QUEUED,
                fields={
                    "queue_reason": "awaiting_dispatch",
                    "accept_deadline": None,
                    "failure_code": None,
                    "failure_detail": detail[:2000],
                },
            )
            await self.publish(snapshot)
        except StoreConflict:
            pass
        self.wake()

    async def _fail_current(
        self,
        job_id: str,
        device_id: str,
        expected: set[DeviceState],
        code: str,
        detail: str,
    ) -> None:
        try:
            snapshot = await self.manager.transition_device(
                job_id,
                device_id,
                expected=expected,
                target=DeviceState.FAILED,
                fields={
                    "failure_code": code,
                    "failure_detail": detail[:2000],
                    "accept_deadline": None,
                    "reconciliation_reason": None,
                    "reconciliation_deadline": None,
                },
            )
            await self.publish(snapshot)
        except StoreConflict:
            pass
        finally:
            self.wake()

    @staticmethod
    def _command(
        snapshot: dict[str, Any],
        device_id: str,
        http_base: str,
        *,
        lease_token: str,
    ) -> dict[str, Any]:
        artifact = snapshot["artifact"]
        assert artifact is not None
        def leased_url(relative_url: str) -> str:
            absolute = urljoin(http_base.rstrip("/") + "/", relative_url.lstrip("/"))
            parts = urlsplit(absolute)
            query = parse_qsl(parts.query, keep_blank_values=True)
            query.append(("lease", lease_token))
            return urlunsplit(
                (parts.scheme, parts.netloc, parts.path, urlencode(query), parts.fragment)
            )

        artifact_url = leased_url(artifact["url"])
        device = snapshot["devices"][device_id]
        assignment_revision = device.get("dispatch_revision")
        assert (
            type(assignment_revision) is int and assignment_revision > 0
        ), "dispatch_revision must be a positive integer"
        command = {
            "type": "EXECUTE_PUSH_FILES",
            "bundle_filename": artifact["display_filename"],
            "dest_path": snapshot["dest_path"],
            "delete_extras": snapshot["mode"] == "sync",
            "job_id": snapshot["job_id"],
            "attempt": device["attempt"],
            # This is immutable for one (job, device, attempt) assignment;
            # aggregate job revisions may advance during restart recovery.
            "revision": assignment_revision,
            "artifact_id": artifact["artifact_id"],
            "artifact_url": artifact_url,
            "artifact_size": artifact["byte_size"],
            "artifact_etag": artifact["etag"],
        }
        if artifact.get("artifact_format") == CAP_PUSH_MANIFEST_V1:
            command["artifact_format"] = CAP_PUSH_MANIFEST_V1
            command["manifest_sha256"] = artifact["sha256"]
            command["manifest_url"] = leased_url(
                f"/artifacts/{artifact['artifact_id']}/manifest"
            )
        else:
            command["artifact_sha256"] = artifact["sha256"]
        return command

    async def send_reconcile(
        self, session: LiveSession, snapshot: dict[str, Any], device_id: str
    ) -> None:
        """Send reconciliation for one canonical assignment."""

        artifact = snapshot.get("artifact") or {}
        await self.send_exact_reconcile(
            session,
            snapshot["job_id"],
            snapshot["devices"][device_id]["attempt"],
            artifact.get("artifact_id"),
        )

    async def send_exact_reconcile(
        self,
        session: LiveSession,
        job_id: str,
        attempt: int,
        artifact_id: str | None,
        *,
        owner_lock_held: bool = False,
    ) -> None:
        if (not session.push_state_available or self._stopping
                or self.sessions().get(session.device_id) is not session):
            return
        existing = self.reconciliation_probes.get(session.device_id)
        if existing is not None:
            if (existing.session is session and existing.job_id == job_id
                    and existing.attempt == attempt and existing.artifact_id == artifact_id):
                return
            self.forget_reconciliation(session.device_id)
        probe = ReconciliationProbe(session, job_id, attempt, artifact_id)
        self.reconciliation_probes[session.device_id] = probe
        self._notify_reconciliation()
        try:
            if owner_lock_held:
                await self._send_probe(probe)
            else:
                async with session.owner_lock:
                    await self._send_probe(probe)
        finally:
            if not self._stopping and self.reconciliation_probes.get(session.device_id) is probe:
                probe.task = asyncio.create_task(
                    self._retry_reconciliation(probe), name=f"push-reconcile-{session.device_id}"
                )

    def reconciliation_snapshot(self) -> dict[str, Any]:
        return {
            "revision": self.reconciliation_revision,
            "devices": [
                {"device_id": device_id, "job_id": probe.job_id,
                 "attempt": probe.attempt, "artifact_id": probe.artifact_id,
                 "status": probe.status}
                for device_id, probe in self.reconciliation_probes.items()
            ],
        }

    def _notify_reconciliation(self) -> None:
        self.reconciliation_revision += 1
        if self.reconciliation_changed is not None and not self._stopping:
            self.reconciliation_changed()

    def forget_reconciliation(self, device_id: str) -> None:
        probe = self.reconciliation_probes.pop(device_id, None)
        if probe is None:
            return
        if probe.task is not None and probe.task is not asyncio.current_task():
            probe.task.cancel()
        self._notify_reconciliation()

    async def refresh_reconciliation(self, session: LiveSession) -> None:
        """Drop a probe only after canonical state proves it no longer needs checking.

        Called with the device owner lock held after processing device evidence.
        An interrupted cleanup report alone is insufficient: keep probing until
        exact absence confirms that the old worker has released ownership.
        """
        probe = self.reconciliation_probes.get(session.device_id)
        if probe is not None:
            try:
                needed = await self._probe_needed(probe)
            except Exception:
                log.exception("Could not refresh Push reconciliation for %s", session.device_id)
                return
            if not needed:
                self.forget_reconciliation(session.device_id)

    async def _probe_needed(self, probe: ReconciliationProbe) -> bool:
        session = probe.session
        if self.sessions().get(session.device_id) is not session or not session.push_state_available:
            return False
        target = await self.manager.reconciliation_target_for_device(
            session.device_id, job_id=probe.job_id,
        )
        return bool(target and target["attempt"] == probe.attempt
                    and target.get("artifact_id") == probe.artifact_id)

    async def _send_probe(self, probe: ReconciliationProbe) -> None:
        session = probe.session
        if self.sessions().get(session.device_id) is not session:
            raise ConnectionOwnerChanged("device owner changed before reconcile request")
        payload = {"type": "PUSH_RECONCILE_REQUEST", "jobs": [{
            "job_id": probe.job_id, "attempt": probe.attempt,
            "artifact_id": probe.artifact_id,
        }]}
        await asyncio.wait_for(
            session.ws.send_str(json.dumps(payload, separators=(",", ":"))), self.send_timeout,
        )

    async def _retry_reconciliation(self, probe: ReconciliationProbe) -> None:
        try:
            # The initial probe has already been sent. Keep one bounded cycle per
            # connection/execution, including after exhaustion; repeated triggers
            # must not restart the cycle on an otherwise unchanged connection.
            for retry_index, delay in enumerate((1, 2, 4, 8, 8)):
                await asyncio.sleep(delay)
                async with probe.session.owner_lock:
                    if self.reconciliation_probes.get(probe.session.device_id) is not probe:
                        return
                    try:
                        needed = await self._probe_needed(probe)
                    except Exception:
                        log.exception("Could not read Push reconciliation for %s", probe.session.device_id)
                        if retry_index < 4:
                            continue
                        needed = True
                    if not needed:
                        self.forget_reconciliation(probe.session.device_id)
                        return
                    if retry_index == 4:
                        probe.status = "unavailable"
                        self._notify_reconciliation()
                        return
                    try:
                        await self._send_probe(probe)
                    except (ConnectionError, asyncio.TimeoutError):
                        pass
        except asyncio.CancelledError:
            raise
        except Exception:
            log.exception("Could not check Push reconciliation for %s", probe.session.device_id)
            if self.reconciliation_probes.get(probe.session.device_id) is probe:
                probe.status = "unavailable"
                self._notify_reconciliation()

    async def handle_late_command_response(
        self,
        *,
        job_id: str,
        device_id: str,
        outcome: str,
        payload: dict[str, Any],
        owner_lock_held: bool = False,
    ) -> None:
        """Apply a command response that arrived after the acceptance waiter expired."""

        key = TransferKey("push", device_id, job_id, 1)
        owner = self.transfer_owner(key)
        assignment = await self.manager.assignment(job_id, device_id)
        if assignment is None or assignment["state"] != DeviceState.RECONCILING.value:
            return
        if outcome == "busy":
            snapshot = await self.manager.get_snapshot(job_id)
            keep_transfer = await self._handle_busy(
                snapshot,
                device_id,
                payload,
                owner_lock_held=owner_lock_held,
                owner=owner,
            )
            if not keep_transfer:
                self.transfer_registry.release_exact(key, "late_device_busy")
            return

        await self._settle_rejection(
            job_id, device_id, {DeviceState.RECONCILING}, payload,
        )

    def command_response(
        self,
        *,
        job_id: str,
        device_id: str,
        attempt: int,
        outcome: str,
        payload: dict[str, Any],
    ) -> bool:
        future = self._accept_waiters.get((job_id, device_id, attempt))
        if future is None or future.done():
            return False
        future.set_result((outcome, payload))
        return True
