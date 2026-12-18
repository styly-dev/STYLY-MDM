"""High-level transactional invariants for durable Push/Sync jobs.

The SQLite schema and primitive lifecycle operations remain in ``push_job_store``.
This manager owns operations that span queue ordering, visible fences, idempotent
HTTP handshakes, and reconciliation policy.  Every operation still executes on
the store's dedicated DB worker and returns exact-revision snapshots built before
commit, matching the Issue #91 design.
"""

from __future__ import annotations

import json
import sqlite3
import uuid
from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Literal

from .push_artifacts import read_verified_manifest, resolve_artifact_child
from .push_job_store import PushJobStore, StoreConflict, StoreNotFound, now_ms
from .push_jobs import (
    CAP_PUSH_MANIFEST_V1,
    DeviceState,
    JobState,
    MANUAL_WAIT_QUEUE_REASONS,
    MANUAL_WAIT_QUEUE_REASONS_SQL,
    ProtocolMode,
    ProgressEvent,
    TERMINAL_DEVICE_STATES,
    DispatchPermission,
    can_replay_unaccepted,
    canonicalize_create_request,
    dispatch_permission,
    interrupted_queue_reason,
    require_uuid,
    validate_device_transition,
)


NON_TERMINAL_JOB_VALUES = (
    JobState.CREATED.value,
    JobState.UPLOADING.value,
    JobState.PACKAGING.value,
    JobState.READY.value,
    JobState.RUNNING.value,
    JobState.RECONCILING.value,
)


@dataclass(frozen=True)
class ResultSettlement:
    """Committed terminal decision and the effects authorized by that decision."""

    accepted: bool
    reason: str | None
    revision: int | None
    snapshots: list[dict[str, Any]]
    release_transfer: bool = False


@dataclass(frozen=True)
class ProgressSettlement:
    snapshot: dict[str, Any]
    release_transfer: bool


class PushJobManager:
    """Policy layer over :class:`PushJobStore`.

    ``PushJobStore`` remains the only SQLite owner.  The manager deliberately uses
    the store's serialized worker for compound operations instead of performing a
    read and a later mutation in separate awaits.
    """

    def __init__(self, store: PushJobStore) -> None:
        self.store = store
        self.verify_schema_sync()

    # Primitive operations exposed by the manager's public API. Store lifecycle
    # and private worker access remain on the explicitly owned store.
    async def get_snapshot(self, job_id: str) -> dict[str, Any]:
        return await self.store.get_snapshot(job_id)

    async def transition_device(
        self,
        job_id: str,
        device_id: str,
        *,
        expected: set[DeviceState] | None,
        target: DeviceState,
        fields: Mapping[str, Any] | None = None,
        allow_terminal_idempotent: bool = False,
    ) -> dict[str, Any]:
        return await self.store.transition_device(
            job_id, device_id, expected=expected, target=target, fields=fields,
            allow_terminal_idempotent=allow_terminal_idempotent,
        )

    async def mark_reconciling(
        self,
        job_id: str,
        device_id: str,
        *,
        expected: set[DeviceState],
        reason: str,
        deadline: int,
    ) -> dict[str, Any]:
        return await self.store.mark_reconciling(
            job_id, device_id, expected=expected, reason=reason, deadline=deadline,
        )

    async def active_assignment_for_device(self, device_id: str) -> dict[str, Any] | None:
        return await self.store.active_assignment_for_device(device_id)

    async def reconciliation_target_for_device(
        self, device_id: str, *, job_id: str | None = None,
    ) -> dict[str, Any] | None:
        """Select unresolved ownership, or check the specified execution only."""
        if job_id is None:
            assignment = await self.active_assignment_for_device(device_id)
            if assignment is None or assignment["state"] != DeviceState.RECONCILING.value:
                pending = await self.pending_cancellations_for_device(device_id)
                assignment = pending[0] if pending else None
        else:
            assignment = await self.assignment(job_id, device_id)
        if assignment is not None and (
            assignment["state"] == DeviceState.RECONCILING.value
            or (assignment.get("cancel_requested_at") is not None
                and assignment["state"] not in TERMINAL_DEVICE_STATES)
        ):
            return assignment
        fence = await self.fenced_assignment_for_device(device_id)
        if (fence and fence.get("blocking_job_id") and fence.get("blocking_attempt") == 1
                and (job_id is None or fence["blocking_job_id"] == job_id)):
            return {
                "job_id": fence["blocking_job_id"], "attempt": 1,
                "artifact_id": fence.get("artifact_id"),
            }
        opaque = await self.opaque_reconcile_target(device_id)
        return opaque if opaque and (job_id is None or opaque["job_id"] == job_id) else None

    def gc_artifacts_sync(
        self, artifact_root: Path, *, retry_window_ms: int, timestamp: int | None = None,
    ) -> list[str]:
        return self.store.gc_artifacts_sync(
            artifact_root, retry_window_ms=retry_window_ms, timestamp=timestamp,
        )

    def _reconcile_active_assignment(
        self,
        conn: sqlite3.Connection,
        device_id: str,
        *,
        timestamp: int,
        accept_timeout_ms: int,
        reconciliation_timeout_ms: int,
        reason: str,
        unaccepted_reason: str | None = None,
    ) -> str | None:
        """Move current execution evidence to reconciliation in the caller's transaction."""
        active = conn.execute(
            "SELECT job_id, state, accepted_at FROM push_job_devices "
            "WHERE device_id=? AND state IN "
            "('dispatching','downloading','validating','applying')",
            (device_id,),
        ).fetchone()
        if active is None:
            return None

        unaccepted = (
            active["state"] == DeviceState.DISPATCHING.value
            and active["accepted_at"] is None
        )
        timeout = accept_timeout_ms if unaccepted else reconciliation_timeout_ms
        conn.execute(
            "UPDATE push_job_devices SET state='reconciling', "
            "reconciliation_reason=?, reconciliation_deadline=?, "
            "accept_deadline=NULL, updated_at=? WHERE job_id=? AND device_id=?",
            (
                unaccepted_reason if unaccepted and unaccepted_reason is not None else reason,
                timestamp + timeout,
                timestamp,
                active["job_id"],
                device_id,
            ),
        )
        self.store._increment_revision(conn, active["job_id"], timestamp)
        self.store._rederive_job(conn, active["job_id"], timestamp)
        return active["job_id"]

    @staticmethod
    def canonical_opaque_job_identity(active: Mapping[str, Any]) -> str | None:
        """Return a bounded exact job-v1 identity suitable for a persistent fence."""

        job_id = active.get("job_id")
        attempt = active.get("attempt")
        if (
            not isinstance(job_id, str)
            or isinstance(attempt, bool)
            or attempt != 1
        ):
            return None
        try:
            parsed_job = uuid.UUID(job_id)
        except (ValueError, AttributeError):
            return None
        if parsed_job.version != 4:
            return None

        artifact_id = active.get("artifact_id")
        canonical_artifact: str | None = None
        if artifact_id is not None:
            if not isinstance(artifact_id, str):
                return None
            try:
                parsed_artifact = uuid.UUID(artifact_id)
            except (ValueError, AttributeError):
                return None
            if parsed_artifact.version != 4:
                return None
            canonical_artifact = str(parsed_artifact)

        payload: dict[str, Any] = {
            "job_id": str(parsed_job),
            "attempt": 1,
        }
        if canonical_artifact is not None:
            payload["artifact_id"] = canonical_artifact
        return json.dumps(payload, sort_keys=True, separators=(",", ":"))

    @classmethod
    def opaque_identity_for_active(cls, active: Mapping[str, Any]) -> str:
        canonical = cls.canonical_opaque_job_identity(active)
        if canonical is not None:
            return canonical
        # Malformed/legacy ambiguity remains fenced and can only be cleared by safe
        # process-replacement evidence. Determinism prevents duplicate revision churn.
        return '{"token":"unknown-active-job"}'

    @classmethod
    def parse_opaque_job_identity(cls, value: str | None) -> dict[str, Any] | None:
        if not isinstance(value, str) or not value or len(value) > 2048:
            return None
        try:
            decoded = json.loads(value)
        except (TypeError, json.JSONDecodeError):
            return None
        if not isinstance(decoded, Mapping):
            return None
        canonical = cls.canonical_opaque_job_identity(decoded)
        if canonical is None:
            return None
        return json.loads(canonical)

    def verify_schema_sync(self) -> None:
        def op(conn: sqlite3.Connection) -> None:
            row = conn.execute(
                "SELECT value FROM server_metadata WHERE key='schema_version'"
            ).fetchone()
            if row is None or int(row["value"]) != self.store.SCHEMA_VERSION:
                actual = None if row is None else row["value"]
                raise RuntimeError(
                    f"unsupported push job schema version {actual!r}; "
                    f"expected {self.store.SCHEMA_VERSION}"
                )

        self.store._call_sync(op)

    @staticmethod
    def _artifact_file_available(artifact: Mapping[str, Any], root: Path | None) -> bool:
        """Check immutable bytes while the caller holds the artifact transaction."""
        if root is None:
            return False
        try:
            artifact_format = artifact["artifact_format"] if "artifact_format" in artifact.keys() else "zip"
            path = resolve_artifact_child(root.resolve(), artifact["storage_name"])
            if artifact_format == "push_manifest_v1":
                blob_path = resolve_artifact_child(path, "data")
                manifest_path = resolve_artifact_child(path, "manifest.json")
                if not path.is_dir() or not blob_path.is_file():
                    return False
                if blob_path.stat().st_size != artifact["byte_size"]:
                    return False
                manifest = read_verified_manifest(manifest_path, artifact["sha256"])
                if manifest is None:
                    return False
                value = json.loads(manifest)
                if not isinstance(value, dict):
                    return False
                files = value.get("files")
                return (
                    value.get("version") == 1
                    and isinstance(files, list)
                    and len(files) == artifact["entry_count"]
                    and sum(item["size"] for item in files) == artifact["byte_size"]
                )
            return (
                artifact_format == "zip"
                and path.is_file()
                and path.stat().st_size == artifact["byte_size"]
            )
        except (OSError, ValueError, RuntimeError, TypeError, KeyError, json.JSONDecodeError):
            return False

    async def retry_failed(
        self,
        job_id: str,
        client_request_id: str,
        *,
        target_devices: Iterable[str],
        artifact_root: Path,
        online_devices: Iterable[str],
    ) -> tuple[bool, dict[str, Any]]:
        """Retry selected unsuccessful online targets, retaining history and fences.

        Like a new job, Retry targets only online devices. Offline targets stay
        unsuccessful in the original job and remain eligible for a later Retry,
        so a device never starts this work merely because it reconnects.
        """
        online = set(online_devices)
        if isinstance(target_devices, (str, bytes)):
            raise StoreConflict("target_devices must be a nonempty list of device IDs")
        targets = list(target_devices)
        if not targets or any(not isinstance(value, str) or not value for value in targets):
            raise StoreConflict("target_devices must be a nonempty list of device IDs")
        requested = set(targets)
        job_id = require_uuid(job_id, "job_id")
        client_request_id = require_uuid(client_request_id, "client_request_id")
        fingerprint = "retry_failed:" + json.dumps([job_id, sorted(requested)])
        root = artifact_root.resolve()

        def op(conn: sqlite3.Connection) -> tuple[bool, dict[str, Any]]:
            self.store._begin(conn)
            try:
                existing = conn.execute(
                    "SELECT job_id, request_fingerprint FROM push_jobs WHERE client_request_id=?",
                    (client_request_id,),
                ).fetchone()
                if existing is not None:
                    if existing["request_fingerprint"] != fingerprint:
                        raise StoreConflict("client_request_id was already used for a different request")
                    snapshot = self.store._snapshot(conn, existing["job_id"])
                    self.store._commit(conn)
                    return False, snapshot
                original = conn.execute(
                    "SELECT * FROM push_jobs WHERE job_id=?", (job_id,)
                ).fetchone()
                if original is None:
                    raise StoreNotFound(job_id)
                artifact = conn.execute(
                    "SELECT * FROM push_artifacts WHERE artifact_id=?",
                    (original["artifact_id"],),
                ).fetchone()
                if artifact is None or artifact["retention_state"] != "retained":
                    raise StoreConflict("retry artifact is no longer available; upload a new job")
                if not self._artifact_file_available(artifact, root):
                    raise StoreConflict("retry artifact is missing or incomplete; upload a new job")
                # The snapshot's retryable flag is the single eligibility rule.
                assignments = self.store._snapshot(conn, job_id)["devices"]
                if not requested <= assignments.keys():
                    raise StoreConflict("Retry targets must belong to this job")
                eligible = {
                    device_id
                    for device_id, assignment in assignments.items()
                    if device_id in requested and assignment["retryable"]
                }
                targets = [
                    row
                    for row in conn.execute(
                        "SELECT * FROM push_job_devices WHERE job_id=? ORDER BY target_ordinal",
                        (job_id,),
                    )
                    if row["device_id"] in eligible
                ]
                if not targets:
                    raise StoreConflict("job has no unsuccessful targets to retry")
                targets = [target for target in targets if target["device_id"] in online]
                if not targets:
                    raise StoreConflict("no unsuccessful target of this job is online")
                timestamp = now_ms()
                retry_id = str(uuid.uuid4())
                conn.execute(
                    """
                    INSERT INTO push_jobs(
                        job_id, client_request_id, request_fingerprint, revision, state,
                        mode, dest_path, source_label, declared_file_count,
                        declared_total_bytes, actual_file_count, actual_total_bytes,
                        artifact_id, retry_of_job_id, dispatch_enabled, created_at,
                        create_expires_at, ready_at, updated_at
                    ) VALUES (?, ?, ?, 1, 'ready', ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?)
                    """,
                    (retry_id, client_request_id, fingerprint, original["mode"],
                     original["dest_path"], original["source_label"],
                     original["declared_file_count"], original["declared_total_bytes"],
                     original["actual_file_count"], original["actual_total_bytes"],
                     artifact["artifact_id"], job_id, timestamp, timestamp, timestamp,
                     timestamp),
                )
                start_seq = self.store._next_enqueue_seq(conn, len(targets))
                for ordinal, target in enumerate(targets):
                    conn.execute(
                        """
                        INSERT INTO push_job_devices(
                            job_id, device_id, enqueue_seq, target_ordinal,
                            protocol_mode, create_capability_snapshot_json,
                            state, queue_reason, attempt, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, 'queued', 'awaiting_dispatch', 1, ?)
                        """,
                        (retry_id, target["device_id"], start_seq + ordinal, ordinal,
                         target["protocol_mode"], target["create_capability_snapshot_json"],
                         timestamp),
                    )
                # GC reads the new job in this same serialized transaction.
                self.store._invalidate_retry_dependents(conn, retry_id, timestamp)
                snapshot = self.store._snapshot(conn, retry_id)
                self.store._commit(conn)
                return True, snapshot
            except BaseException:
                self.store._rollback(conn)
                raise

        return await self.store._call(op)

    async def settle_offline_before_dispatch(
        self, device_id: str, job_id: str | None = None, *,
        accept_timeout_ms: int | None = None,
        reconciliation_timeout_ms: int | None = None,
    ) -> list[dict[str, Any]]:
        """Stop queued work of an offline device from starting when it reconnects.

        Applies to assignments of dispatch-enabled jobs that are queued or
        waiting for a transfer slot. A never-dispatched assignment fails with
        ``device_offline_before_dispatch`` (the operator can Retry it). An
        assignment that was already dispatched and is waiting to resume keeps its
        identity and returns to a manual Resume wait, so the device's validated
        partial download is retained. Existing manual waits and pending
        cancellations are unchanged. For reconciling assignments, a pending
        operator Resume returns to the manual wait and a lost acceptance is no
        longer replayable, because either would start work on reconnect.
        """
        if (accept_timeout_ms is None) != (reconciliation_timeout_ms is None):
            raise ValueError("Disconnect timeouts must be provided together")

        def op(conn: sqlite3.Connection) -> list[dict[str, Any]]:
            self.store._begin(conn)
            try:
                job_clause = " AND d.job_id=?" if job_id is not None else ""
                rows = conn.execute(
                    "SELECT d.job_id, d.state, d.queue_reason, d.dispatch_revision "
                    "FROM push_job_devices d JOIN push_jobs j ON j.job_id=d.job_id "
                    "WHERE d.device_id=? AND d.state IN (?, ?) "
                    "AND d.cancel_requested_at IS NULL AND j.dispatch_enabled=1 "
                    f"AND j.state IN (?, ?) "
                    f"AND COALESCE(d.queue_reason, '') NOT IN {MANUAL_WAIT_QUEUE_REASONS_SQL}"
                    + job_clause,
                    (
                        device_id,
                        DeviceState.QUEUED.value,
                        DeviceState.WAITING_TRANSFER.value,
                        JobState.RUNNING.value,
                        JobState.RECONCILING.value,
                        *((job_id,) if job_id is not None else ()),
                    ),
                ).fetchall()
                timestamp = now_ms()
                changed: list[str] = []
                for row in rows:
                    current = DeviceState(row["state"])
                    if row["dispatch_revision"] is None:
                        validate_device_transition(current, DeviceState.FAILED)
                        conn.execute(
                            "UPDATE push_job_devices SET state=?, queue_reason=NULL, "
                            "failure_code='device_offline_before_dispatch', "
                            "failure_detail='Device went offline before its queue turn', "
                            "terminal_at=?, updated_at=? WHERE job_id=? AND device_id=?",
                            (DeviceState.FAILED.value, timestamp, timestamp,
                             row["job_id"], device_id),
                        )
                        self.store._invalidate_retry_dependents(conn, row["job_id"], timestamp)
                    else:
                        if current is not DeviceState.QUEUED:
                            validate_device_transition(current, DeviceState.QUEUED)
                        conn.execute(
                            "UPDATE push_job_devices SET state=?, queue_reason='device_offline', "
                            "updated_at=? WHERE job_id=? AND device_id=?",
                            (DeviceState.QUEUED.value, timestamp, row["job_id"], device_id),
                        )
                    self.store._increment_revision(conn, row["job_id"], timestamp)
                    self.store._rederive_job(conn, row["job_id"], timestamp)
                    changed.append(row["job_id"])
                # A disconnect also withdraws authority that only applied while the
                # device stayed connected: a pending operator Resume and a lost
                # acceptance that could otherwise be replayed on reconnect.
                for row in conn.execute(
                    "SELECT job_id, queue_reason, reconciliation_reason "
                    "FROM push_job_devices WHERE device_id=? AND state=? "
                    "AND (queue_reason='resumable_replay' "
                    "OR reconciliation_reason='command_accept_timeout')"
                    + (" AND job_id=?" if job_id is not None else ""),
                    (device_id, DeviceState.RECONCILING.value,
                     *((job_id,) if job_id is not None else ())),
                ).fetchall():
                    conn.execute(
                        "UPDATE push_job_devices SET queue_reason=?, reconciliation_reason=?, "
                        "updated_at=? WHERE job_id=? AND device_id=?",
                        (
                            "device_offline" if row["queue_reason"] == "resumable_replay"
                            else row["queue_reason"],
                            "disconnect_before_accept"
                            if row["reconciliation_reason"] == "command_accept_timeout"
                            else row["reconciliation_reason"],
                            timestamp,
                            row["job_id"],
                            device_id,
                        ),
                    )
                    self.store._increment_revision(conn, row["job_id"], timestamp)
                    if row["job_id"] not in changed:
                        changed.append(row["job_id"])
                if accept_timeout_ms is not None and reconciliation_timeout_ms is not None:
                    # This must commit with authority withdrawal above. A separate
                    # read/update would let acceptance timeout grant replay between them.
                    active_job_id = self._reconcile_active_assignment(
                        conn,
                        device_id,
                        timestamp=timestamp,
                        accept_timeout_ms=accept_timeout_ms,
                        reconciliation_timeout_ms=reconciliation_timeout_ms,
                        reason="device_disconnect",
                        unaccepted_reason="disconnect_before_accept",
                    )
                    if active_job_id is not None and active_job_id not in changed:
                        changed.append(active_job_id)
                snapshots = [self.store._snapshot(conn, changed_job) for changed_job in changed]
                self.store._commit(conn)
                return snapshots
            except BaseException:
                self.store._rollback(conn)
                raise

        return await self.store._call(op)

    async def settle_disconnect(
        self, device_id: str, *, accept_timeout_ms: int, reconciliation_timeout_ms: int,
    ) -> list[dict[str, Any]]:
        """Commit an offline event, including execution recovery, as one decision."""
        return await self.settle_offline_before_dispatch(
            device_id,
            accept_timeout_ms=accept_timeout_ms,
            reconciliation_timeout_ms=reconciliation_timeout_ms,
        )

    async def reconcile_missing_runtime(
        self, device_id: str, *, accept_timeout_ms: int, reconciliation_timeout_ms: int,
    ) -> list[dict[str, Any]]:
        """Recover an authoritative empty registration against orphaned execution."""
        def op(conn: sqlite3.Connection) -> list[dict[str, Any]]:
            self.store._begin(conn)
            try:
                timestamp = now_ms()
                job_id = self._reconcile_active_assignment(
                    conn,
                    device_id,
                    timestamp=timestamp,
                    accept_timeout_ms=accept_timeout_ms,
                    reconciliation_timeout_ms=reconciliation_timeout_ms,
                    reason="client_runtime_absent",
                )
                if job_id is None:
                    self.store._commit(conn)
                    return []
                snapshot = self.store._snapshot(conn, job_id)
                self.store._commit(conn)
                return [snapshot]
            except BaseException:
                self.store._rollback(conn)
                raise
        return await self.store._call(op)

    async def find_idempotent_job(
        self, client_request_id: str, request_fingerprint: str
    ) -> dict[str, Any] | None:
        """Return an existing create result before live-target preflight.

        Idempotent replay must not turn into a 422 merely because a previously
        accepted target disconnected after the original response was lost.
        """

        def op(conn: sqlite3.Connection) -> dict[str, Any] | None:
            row = conn.execute(
                "SELECT job_id, request_fingerprint FROM push_jobs "
                "WHERE client_request_id=?",
                (client_request_id,),
            ).fetchone()
            if row is None:
                return None
            if row["request_fingerprint"] != request_fingerprint:
                raise StoreConflict(
                    "client_request_id is already associated with a different request"
                )
            return self.store._snapshot(conn, row["job_id"])

        return await self.store._call(op)

    async def list_snapshots(
        self, recent_limit: int, terminal_cutoff_ms: int
    ) -> list[dict[str, Any]]:
        """Return all non-terminal, bounded recent terminal, and fence owners."""

        def op(conn: sqlite3.Connection) -> list[dict[str, Any]]:
            ids: list[str] = []
            seen: set[str] = set()

            def add(rows: Iterable[sqlite3.Row]) -> None:
                for row in rows:
                    value = row["job_id"]
                    if value not in seen:
                        seen.add(value)
                        ids.append(value)

            placeholders = ",".join("?" for _ in NON_TERMINAL_JOB_VALUES)
            add(
                conn.execute(
                    f"SELECT job_id FROM push_jobs WHERE state IN ({placeholders}) "
                    "ORDER BY updated_at DESC",
                    NON_TERMINAL_JOB_VALUES,
                ).fetchall()
            )
            add(
                conn.execute(
                    f"SELECT job_id FROM push_jobs WHERE state NOT IN ({placeholders}) "
                    "AND updated_at>=? ORDER BY updated_at DESC LIMIT ?",
                    (*NON_TERMINAL_JOB_VALUES, terminal_cutoff_ms, max(0, recent_limit)),
                ).fetchall()
            )
            # A persistent fence can outlive the normal 100-job/30-day display bound.
            add(
                conn.execute(
                    "SELECT DISTINCT blocking_job_id AS job_id FROM push_device_fences "
                    "WHERE blocking_job_id IS NOT NULL"
                ).fetchall()
            )
            # Opaque fences have no local blocking-job FK. Keep the latest job that
            # targets the fenced device visible beyond the usual terminal bound so the
            # console still exposes the fence and its safe reconcile action.
            add(
                conn.execute(
                    """
                    SELECT j.job_id
                    FROM push_device_fences f
                    JOIN push_job_devices d ON d.device_id=f.device_id
                    JOIN push_jobs j ON j.job_id=d.job_id
                    WHERE f.blocking_job_id IS NULL
                      AND j.job_id=(
                          SELECT j2.job_id
                          FROM push_job_devices d2
                          JOIN push_jobs j2 ON j2.job_id=d2.job_id
                          WHERE d2.device_id=f.device_id
                          ORDER BY d2.enqueue_seq DESC
                          LIMIT 1
                      )
                    """
                ).fetchall()
            )
            # Resolve supersession once for the whole list instead of repeating a
            # cross-job search for every job. Enqueue order is independent of clocks.
            latest_work: dict[str, dict[str, int]] = {}
            for row in conn.execute(
                "SELECT j.dest_path, d.device_id, MAX(d.enqueue_seq) AS enqueue_seq "
                "FROM push_job_devices d JOIN push_jobs j ON j.job_id=d.job_id "
                "WHERE d.dispatch_revision IS NOT NULL "
                "OR d.state NOT IN ('succeeded','failed','interrupted','unconfirmed') "
                "GROUP BY j.dest_path, d.device_id"
            ):
                latest_work.setdefault(row["device_id"], {})[row["dest_path"]] = row["enqueue_seq"]
            snapshots = [
                self.store._snapshot(conn, job_id, latest_work=latest_work)
                for job_id in ids
            ]
            snapshots.sort(key=lambda item: item["updated_at"], reverse=True)
            return snapshots

        return await self.store._call(op)


    async def expired_reconciliations(self, timestamp: int) -> list[dict[str, Any]]:
        """Return identity plus the exact deadline a timeout callback must recheck."""

        def op(conn: sqlite3.Connection) -> list[dict[str, Any]]:
            rows = conn.execute(
                """
                SELECT job_id, device_id, attempt, protocol_mode,
                       reconciliation_deadline
                FROM push_job_devices
                WHERE state=? AND reconciliation_deadline IS NOT NULL
                  AND reconciliation_deadline<=?
                ORDER BY reconciliation_deadline, enqueue_seq
                """,
                (DeviceState.RECONCILING.value, timestamp),
            ).fetchall()
            return [dict(row) for row in rows]

        return await self.store._call(op)

    async def expired_acceptances(self, timestamp: int) -> list[dict[str, Any]]:
        """Return dispatches whose in-memory acceptance waiter may have been lost."""

        def op(conn: sqlite3.Connection) -> list[dict[str, Any]]:
            rows = conn.execute(
                """
                SELECT job_id, device_id, attempt, accept_deadline
                FROM push_job_devices
                WHERE state=? AND accept_deadline IS NOT NULL
                  AND accept_deadline<=?
                ORDER BY accept_deadline, enqueue_seq
                """,
                (DeviceState.DISPATCHING.value, timestamp),
            ).fetchall()
            return [dict(row) for row in rows]

        return await self.store._call(op)

    async def mark_acceptance_reconciling(
        self,
        job_id: str,
        device_id: str,
        *,
        expected_accept_deadline: int,
        reconciliation_deadline: int,
    ) -> tuple[bool, dict[str, Any]]:
        """Move one exact expired dispatch to reconciliation.

        The accept deadline is the durable dispatch token. Keeping and comparing it
        prevents a stale housekeeping row from changing a later replay of the same
        job/attempt. Resume retains accepted_at from the original worker, so that
        history does not prove acceptance of the current dispatch.
        """

        def op(conn: sqlite3.Connection) -> tuple[bool, dict[str, Any]]:
            self.store._begin(conn)
            try:
                row = conn.execute(
                    "SELECT state, accept_deadline, reconciliation_reason "
                    "FROM push_job_devices WHERE job_id=? AND device_id=?",
                    (job_id, device_id),
                ).fetchone()
                if row is None:
                    raise StoreNotFound(f"{job_id}/{device_id}")
                current = DeviceState(row["state"])
                exact_deadline = row["accept_deadline"] == expected_accept_deadline
                if (
                    current is DeviceState.RECONCILING
                    and exact_deadline
                    and row["reconciliation_reason"] == "command_accept_timeout"
                ):
                    snapshot = self.store._snapshot(conn, job_id)
                    self.store._commit(conn)
                    return False, snapshot
                if (
                    current is not DeviceState.DISPATCHING
                    or not exact_deadline
                ):
                    raise StoreConflict("accept deadline no longer owns dispatch")
                validate_device_transition(current, DeviceState.RECONCILING)
                timestamp = now_ms()
                conn.execute(
                    "UPDATE push_job_devices SET state=?, reconciliation_reason=?, "
                    "reconciliation_deadline=?, updated_at=? "
                    "WHERE job_id=? AND device_id=?",
                    (
                        DeviceState.RECONCILING.value,
                        "command_accept_timeout",
                        reconciliation_deadline,
                        timestamp,
                        job_id,
                        device_id,
                    ),
                )
                self.store._increment_revision(conn, job_id, timestamp)
                self.store._rederive_job(conn, job_id, timestamp)
                snapshot = self.store._snapshot(conn, job_id)
                self.store._commit(conn)
                return True, snapshot
            except BaseException:
                self.store._rollback(conn)
                raise

        return await self.store._call(op)

    async def next_created_deadline(self) -> tuple[str, int] | None:
        def op(conn: sqlite3.Connection) -> tuple[str, int] | None:
            row = conn.execute(
                "SELECT job_id, create_expires_at FROM push_jobs WHERE state=? "
                "ORDER BY create_expires_at, job_id LIMIT 1",
                (JobState.CREATED.value,),
            ).fetchone()
            return None if row is None else (row["job_id"], row["create_expires_at"])

        return await self.store._call(op)

    async def claim_next(self, online_device_ids: Iterable[str]) -> dict[str, Any] | None:
        """Atomically claim the globally oldest eligible row for a device.

        An enabled later job must never jump over an older non-terminal queued row
        whose dispatch gate is paused or whose upload has not yet completed.
        """

        online = tuple(sorted(set(online_device_ids)))
        if not online:
            return None

        def op(conn: sqlite3.Connection) -> dict[str, Any] | None:
            self.store._begin(conn)
            try:
                online_marks = ",".join("?" for _ in online)
                non_terminal_marks = ",".join("?" for _ in NON_TERMINAL_JOB_VALUES)
                row = conn.execute(
                    f"""
                    SELECT d.job_id, d.device_id, d.enqueue_seq, d.attempt,
                           d.protocol_mode
                    FROM push_job_devices d
                    JOIN push_jobs j ON j.job_id=d.job_id
                    WHERE d.state=?
                      AND COALESCE(d.queue_reason, '') NOT IN {MANUAL_WAIT_QUEUE_REASONS_SQL}
                      AND d.cancel_requested_at IS NULL
                      AND d.device_id IN ({online_marks})
                      AND j.dispatch_enabled=1
                      AND j.state IN (?, ?)
                      AND NOT EXISTS (
                          SELECT 1 FROM push_device_fences f
                          WHERE f.device_id=d.device_id
                      )
                      AND NOT EXISTS (
                          SELECT 1 FROM push_job_devices active
                          WHERE active.device_id=d.device_id
                            AND active.state IN (
                                'waiting_transfer','dispatching','downloading',
                                'validating','applying','reconciling'
                            )
                      )
                      AND d.enqueue_seq=(
                          SELECT MIN(d2.enqueue_seq)
                          FROM push_job_devices d2
                          JOIN push_jobs j2 ON j2.job_id=d2.job_id
                          WHERE d2.device_id=d.device_id
                            AND d2.state=?
                            AND j2.state IN ({non_terminal_marks})
                      )
                    ORDER BY d.enqueue_seq
                    LIMIT 1
                    """,
                    (
                        DeviceState.QUEUED.value,
                        *online,
                        JobState.RUNNING.value,
                        JobState.RECONCILING.value,
                        DeviceState.QUEUED.value,
                        *NON_TERMINAL_JOB_VALUES,
                    ),
                ).fetchone()
                if row is None:
                    self.store._commit(conn)
                    return None
                timestamp = now_ms()
                updated = conn.execute(
                    "UPDATE push_job_devices SET state=?, queue_reason=NULL, updated_at=? "
                    "WHERE job_id=? AND device_id=? AND state=?",
                    (
                        DeviceState.WAITING_TRANSFER.value,
                        timestamp,
                        row["job_id"],
                        row["device_id"],
                        DeviceState.QUEUED.value,
                    ),
                )
                if updated.rowcount != 1:
                    self.store._rollback(conn)
                    return None
                self.store._increment_revision(conn, row["job_id"], timestamp)
                self.store._rederive_job(conn, row["job_id"], timestamp)
                snapshot = self.store._snapshot(conn, row["job_id"])
                assignment = conn.execute(
                    "SELECT * FROM push_job_devices WHERE job_id=? AND device_id=?",
                    (row["job_id"], row["device_id"]),
                ).fetchone()
                self.store._commit(conn)
                assert assignment is not None
                return {
                    **dict(assignment),
                    "job": snapshot,
                }
            except sqlite3.IntegrityError:
                self.store._rollback(conn)
                return None
            except BaseException:
                self.store._rollback(conn)
                raise

        return await self.store._call(op)

    async def prepare_dispatch(
        self,
        job_id: str,
        device_id: str,
        *,
        accept_deadline: int | None,
    ) -> dict[str, Any]:
        """Commit waiter-ready dispatch metadata after the exact waiter exists."""

        def op(conn: sqlite3.Connection) -> dict[str, Any]:
            self.store._begin(conn)
            try:
                row = conn.execute(
                    "SELECT d.state, d.attempt, d.dispatch_revision, d.queue_reason, d.cancel_requested_at, j.dispatch_enabled "
                    "FROM push_job_devices d JOIN push_jobs j ON j.job_id=d.job_id "
                    "WHERE d.job_id=? AND d.device_id=?",
                    (job_id, device_id),
                ).fetchone()
                if row is None:
                    raise StoreNotFound(f"{job_id}/{device_id}")
                if row["attempt"] != 1:
                    raise StoreConflict("stale_attempt")
                current = DeviceState(row["state"])
                if current is DeviceState.DISPATCHING:
                    # A second call must stay an error: the scheduler treats a
                    # DISPATCHING snapshot as permission to send the command.
                    raise StoreConflict("assignment is already dispatching")
                if current is not DeviceState.WAITING_TRANSFER:
                    snapshot = self.store._snapshot(conn, job_id)
                    self.store._commit(conn)
                    return snapshot
                validate_device_transition(current, DeviceState.DISPATCHING)
                timestamp = now_ms()
                if (
                    row["cancel_requested_at"] is not None
                    or not row["dispatch_enabled"]
                    or dispatch_permission(row["queue_reason"]) is DispatchPermission.MANUAL_RESUME_REQUIRED
                ):
                    # Recheck authorization after waiting for a shared slot;
                    # this assignment has not been dispatched yet.
                    conn.execute(
                        "UPDATE push_job_devices SET state=?, queue_reason=?, updated_at=? "
                        "WHERE job_id=? AND device_id=?",
                        (DeviceState.QUEUED.value, row["queue_reason"] or "dispatch_paused", timestamp, job_id, device_id),
                    )
                    self.store._increment_revision(conn, job_id, timestamp)
                    self.store._rederive_job(conn, job_id, timestamp)
                    snapshot = self.store._snapshot(conn, job_id)
                    self.store._commit(conn)
                    return snapshot
                result = conn.execute(
                    "UPDATE push_job_devices SET state=?, protocol_mode=?, queue_reason=NULL, "
                    "accept_deadline=?, "
                    "updated_at=? WHERE job_id=? AND device_id=? AND state=?",
                    (
                        DeviceState.DISPATCHING.value,
                        ProtocolMode.JOB_V1.value,
                        accept_deadline,
                        timestamp,
                        job_id,
                        device_id,
                        DeviceState.WAITING_TRANSFER.value,
                    ),
                )
                if result.rowcount != 1:
                    raise StoreConflict("assignment changed before dispatch")
                self.store._increment_revision(conn, job_id, timestamp)
                job_revision = conn.execute(
                    "SELECT revision FROM push_jobs WHERE job_id=?", (job_id,)
                ).fetchone()["revision"]
                conn.execute(
                    "UPDATE push_job_devices SET dispatch_revision=COALESCE(dispatch_revision, ?) "
                    "WHERE job_id=? AND device_id=?",
                    (job_revision, job_id, device_id),
                )
                self.store._rederive_job(conn, job_id, timestamp)
                snapshot = self.store._snapshot(conn, job_id)
                self.store._commit(conn)
                return snapshot
            except BaseException:
                self.store._rollback(conn)
                raise

        return await self.store._call(op)

    async def assignment(self, job_id: str, device_id: str) -> dict[str, Any] | None:
        def op(conn: sqlite3.Connection) -> dict[str, Any] | None:
            row = conn.execute(
                """
                SELECT d.*, j.state AS job_state, j.dispatch_enabled, j.artifact_id,
                       j.mode, j.dest_path
                FROM push_job_devices d
                JOIN push_jobs j ON j.job_id=d.job_id
                WHERE d.job_id=? AND d.device_id=?
                """,
                (job_id, device_id),
            ).fetchone()
            return None if row is None else dict(row)

        return await self.store._call(op)

    async def settle_command_rejection(
        self, job_id: str, device_id: str, reason: str, detail: str,
        *, expected: set[DeviceState],
    ) -> dict[str, Any]:
        """Settle a rejection without discarding temporarily unavailable work.

        The Store checks the current state and commits the decision atomically.
        A manual queued wait preserves execution identity, cancellation intent,
        and FIFO exclusion while requiring fresh operator authorization.
        """
        unavailable = reason == "client_persistence_unavailable"
        return await self.store.transition_device(
            job_id, device_id, expected=expected,
            target=DeviceState.QUEUED if unavailable else DeviceState.FAILED,
            fields={
                "queue_reason": "dispatch_paused" if unavailable else None,
                "failure_code": None if unavailable else reason,
                "failure_detail": None if unavailable else detail[:2000],
                "accept_deadline": None,
                "reconciliation_reason": None,
                "reconciliation_deadline": None,
            },
        )

    async def record_progress(
        self, job_id: str, device_id: str, event: ProgressEvent, *,
        artifact_id: Any = None, received_size: Any = None,
    ) -> ProgressSettlement:
        """Validate evidence and update all phase fields in the same transaction."""
        rules = {
            ProgressEvent.ACCEPTED: ({DeviceState.DISPATCHING, DeviceState.RECONCILING}, DeviceState.DOWNLOADING, None),
            ProgressEvent.VALIDATION_STARTED: ({DeviceState.DOWNLOADING, DeviceState.RECONCILING}, DeviceState.VALIDATING, "validation_started_at"),
            ProgressEvent.TRANSFER_COMPLETE: ({DeviceState.DOWNLOADING, DeviceState.VALIDATING, DeviceState.RECONCILING}, DeviceState.VALIDATING, "transfer_completed_at"),
            ProgressEvent.VALIDATION_COMPLETE: ({DeviceState.VALIDATING}, DeviceState.VALIDATING, "validation_completed_at"),
            ProgressEvent.APPLYING: ({DeviceState.VALIDATING, DeviceState.RECONCILING}, DeviceState.APPLYING, "apply_started_at"),
        }
        expected, target, timestamp_column = rules[event]
        requires_artifact = event in {
            ProgressEvent.VALIDATION_STARTED, ProgressEvent.TRANSFER_COMPLETE,
            ProgressEvent.VALIDATION_COMPLETE,
        }

        def op(conn: sqlite3.Connection) -> ProgressSettlement:
            self.store._begin(conn)
            try:
                row = conn.execute(
                    "SELECT d.*, j.artifact_id, a.byte_size FROM push_job_devices d "
                    "JOIN push_jobs j ON j.job_id=d.job_id "
                    "LEFT JOIN push_artifacts a ON a.artifact_id=j.artifact_id "
                    "WHERE d.job_id=? AND d.device_id=?", (job_id, device_id),
                ).fetchone()
                if row is None:
                    raise StoreNotFound(f"{job_id}/{device_id}")
                current = DeviceState(row["state"])
                if current not in expected or row["cancel_requested_at"] is not None:
                    raise StoreConflict("progress no longer owns assignment")
                if requires_artifact and (artifact_id is None or artifact_id != row["artifact_id"]):
                    raise StoreConflict("progress artifact does not match assignment")
                if event is ProgressEvent.TRANSFER_COMPLETE and (
                    isinstance(received_size, bool) or not isinstance(received_size, int)
                    or received_size != row["byte_size"]
                ):
                    raise StoreConflict("transfer size does not match artifact")
                if event is ProgressEvent.VALIDATION_COMPLETE and row["validation_completed_at"] is not None:
                    raise StoreConflict("validation already recorded")
                validate_device_transition(current, target)
                timestamp = now_ms()
                accepted_at = row["accepted_at"]
                if event is ProgressEvent.ACCEPTED or accepted_at is None:
                    accepted_at = timestamp
                fields: dict[str, Any] = {
                    "state": target.value, "updated_at": timestamp,
                    "accepted_at": accepted_at,
                    "accept_deadline": None, "queue_reason": None,
                    "reconciliation_reason": None, "reconciliation_deadline": None,
                }
                if timestamp_column is not None:
                    fields[timestamp_column] = timestamp
                conn.execute(
                    "UPDATE push_job_devices SET " + ", ".join(f"{name}=?" for name in fields)
                    + " WHERE job_id=? AND device_id=?",
                    (*fields.values(), job_id, device_id),
                )
                self.store._increment_revision(conn, job_id, timestamp)
                self.store._rederive_job(conn, job_id, timestamp)
                snapshot = self.store._snapshot(conn, job_id)
                self.store._commit(conn)
                return ProgressSettlement(snapshot, event in {
                    ProgressEvent.VALIDATION_STARTED, ProgressEvent.TRANSFER_COMPLETE,
                })
            except BaseException:
                self.store._rollback(conn)
                raise
        return await self.store._call(op)

    async def resume_interrupted(
        self,
        job_id: str,
        device_id: str,
        *,
        attempt: int,
        artifact_id: str | None,
        dispatch_revision: int | None,
        validated_offset: int,
        reason: str | None = None,
        artifact_root: Path | None = None,
    ) -> tuple[Literal["requeued", "retained", "rejected"], list[dict[str, Any]]]:
        """Settle exact interruption evidence and return every affected snapshot.

        The immutable dispatch revision survives replay and aggregate revisions.
        Only a still-owned reconciliation timeout can reopen terminal history;
        that exception also requires retained physical bytes and fresh Resume.
        """

        def op(conn: sqlite3.Connection) -> tuple[Literal["requeued", "retained", "rejected"], list[dict[str, Any]]]:
            self.store._begin(conn)
            try:
                row = conn.execute(
                    """
                    SELECT d.*, j.state AS job_state, j.dest_path,
                           j.dispatch_enabled, j.dispatch_paused_reason,
                           j.artifact_id AS job_artifact_id,
                           a.byte_size, a.storage_name, a.retention_state,
                           a.artifact_format, a.sha256, a.entry_count
                    FROM push_job_devices d
                    JOIN push_jobs j ON j.job_id=d.job_id
                    LEFT JOIN push_artifacts a ON a.artifact_id=j.artifact_id
                    WHERE d.job_id=? AND d.device_id=?
                    """,
                    (job_id, device_id),
                ).fetchone()
                if row is None:
                    raise StoreNotFound(f"{job_id}/{device_id}")
                exact_artifact = isinstance(artifact_id, str) and artifact_id == row["job_artifact_id"]
                exact_revision = (
                    isinstance(dispatch_revision, int)
                    and not isinstance(dispatch_revision, bool)
                    and dispatch_revision == row["dispatch_revision"]
                )
                valid_offset = (
                    isinstance(validated_offset, int)
                    and not isinstance(validated_offset, bool)
                    and row["byte_size"] is not None
                    and 0 <= validated_offset <= row["byte_size"]
                )
                current = DeviceState(row["state"])
                transfer_interrupted = reason in {
                    "download_interrupted", "server_lease_revoked", "storage_write_failed"
                }
                resumable = (
                    isinstance(attempt, int) and not isinstance(attempt, bool)
                    and row["attempt"] == attempt == 1
                    and row["cancel_requested_at"] is None
                    and row["protocol_mode"] == ProtocolMode.JOB_V1.value
                    and (
                        bool(row["dispatch_enabled"])
                        or row["dispatch_paused_reason"] == "server_restart"
                    )
                    and exact_artifact
                    and exact_revision
                    and valid_offset
                )
                late_timeout = current is DeviceState.UNCONFIRMED
                if resumable and late_timeout:
                    fence = conn.execute(
                        "SELECT * FROM push_device_fences WHERE device_id=?", (device_id,),
                    ).fetchone()
                    other_owner = conn.execute(
                        "SELECT 1 FROM push_job_devices WHERE device_id=? AND job_id<>? "
                        "AND state IN ('waiting_transfer','dispatching','downloading',"
                        "'validating','applying','reconciling')",
                        (device_id, job_id),
                    ).fetchone()
                    resumable = (
                        row["failure_code"] == "reconciliation_timeout"
                        and row["job_state"] in {
                            JobState.RUNNING.value, JobState.RECONCILING.value,
                            JobState.COMPLETED_WITH_ERRORS.value,
                        }
                        and fence is not None
                        and fence["blocking_job_id"] == job_id
                        and fence["blocking_attempt"] == attempt
                        and fence["protocol_mode"] == ProtocolMode.JOB_V1.value
                        and other_owner is None
                        and device_id not in self.store._retry_job_ids(conn, job_id)
                        and device_id not in self.store._superseded_devices(conn, row)
                        and row["retention_state"] == "retained"
                        and self._artifact_file_available(row, artifact_root)
                    )
                if not resumable:
                    snapshot = self.store._snapshot(conn, job_id)
                    self.store._commit(conn)
                    return "rejected", [snapshot]
                # Repeated evidence cannot revoke local work, reset a pause, or
                # release a replacement transfer waiter for this same attempt.
                if current in {
                    DeviceState.QUEUED, DeviceState.WAITING_TRANSFER, DeviceState.DISPATCHING
                }:
                    snapshot = self.store._snapshot(conn, job_id)
                    self.store._commit(conn)
                    return "retained", [snapshot]
                # Manifest jobs still write empty files and apply checkpoints after
                # releasing the HTTP lease. These failures need no disconnect first.
                direct_interruption = (
                    transfer_interrupted and current is DeviceState.DOWNLOADING
                ) or (
                    reason == "storage_write_failed"
                    and row["artifact_format"] == CAP_PUSH_MANIFEST_V1
                    and current in {DeviceState.VALIDATING, DeviceState.APPLYING}
                )
                if not late_timeout and current is not DeviceState.RECONCILING and not direct_interruption:
                    snapshot = self.store._snapshot(conn, job_id)
                    self.store._commit(conn)
                    return "rejected", [snapshot]
                timestamp = now_ms()
                affected = [job_id]
                if late_timeout:
                    # The fence decision, recovery, and all visible revisions must
                    # commit together. Never broadly allow UNCONFIRMED -> QUEUED.
                    affected.extend(
                        other for other in self._visible_job_ids(self.store, conn, device_id, job_id)
                        if other != job_id
                    )
                    conn.execute(
                        "DELETE FROM push_device_fences WHERE device_id=? "
                        "AND blocking_job_id=? AND blocking_attempt=? AND protocol_mode=?",
                        (device_id, job_id, attempt, ProtocolMode.JOB_V1.value),
                    )
                else:
                    if direct_interruption:
                        validate_device_transition(current, DeviceState.RECONCILING)
                    validate_device_transition(DeviceState.RECONCILING, DeviceState.QUEUED)
                conn.execute(
                    """
                    UPDATE push_job_devices SET state=?, queue_reason=?,
                        validated_offset=?, accept_deadline=NULL,
                        reconciliation_reason=NULL, reconciliation_deadline=NULL,
                        failure_code=NULL, failure_detail=NULL, terminal_at=NULL, updated_at=?
                    WHERE job_id=? AND device_id=? AND state=?
                    """,
                    (
                        DeviceState.QUEUED.value,
                        interrupted_queue_reason(
                            None if late_timeout else row["queue_reason"], reason, transfer_interrupted
                        ),
                        validated_offset,
                        timestamp,
                        job_id,
                        device_id,
                        current.value,
                    ),
                )
                for affected_id in affected:
                    self.store._increment_revision(conn, affected_id, timestamp)
                    self.store._rederive_job(conn, affected_id, timestamp)
                snapshots = [self.store._snapshot(conn, affected_id) for affected_id in affected]
                self.store._commit(conn)
                return "requeued", snapshots
            except BaseException:
                self.store._rollback(conn)
                raise

        return await self.store._call(op)

    async def cancel_interrupted(self, job_id: str, device_id: str) -> dict[str, Any]:
        """Withdraw terminal candidates or cancel paused work, retaining ownership."""
        def op(conn: sqlite3.Connection) -> dict[str, Any]:
            self.store._begin(conn)
            try:
                row = conn.execute(
                    "SELECT * FROM push_job_devices WHERE job_id=? AND device_id=?",
                    (job_id, device_id),
                ).fetchone()
                if row is None:
                    raise StoreNotFound(f"{job_id}/{device_id}")
                if row["cancel_requested_at"] is None and row["failure_code"] != "cancelled":
                    # Enforce exactly the canonical permissions shown in the console.
                    if not self.store._snapshot(conn, job_id)["devices"][device_id]["cancellable"]:
                        raise StoreConflict("Only paused transfers or Retry candidates can be cancelled")
                    timestamp = now_ms()
                    if row["dispatch_revision"] is None and row["state"] not in TERMINAL_DEVICE_STATES:
                        # No command was sent, so no client cleanup evidence is needed.
                        conn.execute(
                            "UPDATE push_job_devices SET state='failed', queue_reason=NULL, "
                            "failure_code='cancelled', failure_detail='Cancelled before dispatch', "
                            "terminal_at=?, updated_at=? WHERE job_id=? AND device_id=?",
                            (timestamp, timestamp, job_id, device_id),
                        )
                        self.store._invalidate_retry_dependents(conn, job_id, timestamp)
                        self.store._rederive_job(conn, job_id, timestamp)
                    else:
                        # Preserve recorded outcomes and any dispatched ownership.
                        conn.execute(
                            "UPDATE push_job_devices SET cancel_requested_at=?, updated_at=? "
                            "WHERE job_id=? AND device_id=?",
                            (timestamp, timestamp, job_id, device_id),
                        )
                    self.store._increment_revision(conn, job_id, timestamp)
                snapshot = self.store._snapshot(conn, job_id)
                self.store._commit(conn)
                return snapshot
            except BaseException:
                self.store._rollback(conn)
                raise
        return await self.store._call(op)

    async def pending_cancellations_for_device(self, device_id: str) -> list[dict[str, Any]]:
        return await self.store._call(lambda conn: [dict(row) for row in conn.execute(
            "SELECT d.*, j.artifact_id FROM push_job_devices d JOIN push_jobs j ON j.job_id=d.job_id "
            "WHERE d.device_id=? AND d.cancel_requested_at IS NOT NULL "
            "AND (d.state NOT IN ('failed','succeeded','interrupted','unconfirmed') "
            "OR (d.state='unconfirmed' AND EXISTS (SELECT 1 FROM push_device_fences f "
            "WHERE f.device_id=d.device_id AND f.blocking_job_id=d.job_id "
            "AND f.blocking_attempt=d.attempt)))", (device_id,)).fetchall()])

    async def confirm_cancel(self, job_id: str, device_id: str) -> list[dict[str, Any]]:
        """Caller must verify exact absent or terminal evidence from the live owner."""
        def op(conn: sqlite3.Connection) -> list[dict[str, Any]]:
            self.store._begin(conn)
            try:
                row = conn.execute("SELECT * FROM push_job_devices WHERE job_id=? AND device_id=?",
                                   (job_id, device_id)).fetchone()
                if row is None or row["cancel_requested_at"] is None or row["state"] in {"failed", "succeeded", "interrupted"}:
                    self.store._commit(conn)
                    return []
                if row["state"] == DeviceState.UNCONFIRMED.value and conn.execute(
                    "SELECT 1 FROM push_device_fences WHERE device_id=? "
                    "AND blocking_job_id=? AND blocking_attempt=?",
                    (device_id, job_id, row["attempt"]),
                ).fetchone() is None:
                    self.store._commit(conn)
                    return []
                timestamp = now_ms()
                conn.execute("UPDATE push_job_devices SET state='failed', queue_reason=NULL, terminal_at=?, updated_at=?, "
                             "failure_code='cancelled', failure_detail='Client confirmed cancelled work is absent', "
                             "accept_deadline=NULL, reconciliation_reason=NULL, reconciliation_deadline=NULL "
                             "WHERE job_id=? AND device_id=?", (timestamp, timestamp, job_id, device_id))
                conn.execute("DELETE FROM push_device_fences WHERE device_id=? AND blocking_job_id=? AND blocking_attempt=?",
                             (device_id, job_id, row["attempt"]))
                ids = self._visible_job_ids(self.store, conn, device_id, job_id)
                for affected in ids:
                    self.store._increment_revision(conn, affected, timestamp)
                self.store._rederive_job(conn, job_id, timestamp)
                snapshots = [self.store._snapshot(conn, affected) for affected in ids]
                self.store._commit(conn)
                return snapshots
            except BaseException:
                self.store._rollback(conn)
                raise
        return await self.store._call(op)

    async def settle_result(
        self,
        job_id: str,
        device_id: str,
        attempt: int,
        status: str,
        *,
        added: int = 0,
        updated: int = 0,
        deleted: int = 0,
        failure_code: str | None = None,
        failure_detail: str | None = None,
    ) -> ResultSettlement:
        """Choose and settle a terminal result against current assignment and fence.

        The caller holds the live session's owner lock. All durable evidence is
        read and changed in one transaction; transport effects happen after commit.
        """
        if attempt != 1:
            raise StoreConflict("stale_attempt")
        if status not in {"success", "fail"}:
            raise ValueError("status must be success or fail")

        def settle(conn: sqlite3.Connection) -> ResultSettlement:
            matched, snapshots = self._clear_matching_opaque_fence(
                conn, device_id, job_id, attempt,
            )
            if matched:
                revision = next(
                    (item["revision"] for item in snapshots if item["job_id"] == job_id),
                    None,
                )
                return ResultSettlement(True, None, revision, snapshots)

            row = conn.execute(
                "SELECT d.*, j.revision AS job_revision FROM push_job_devices d "
                "JOIN push_jobs j ON j.job_id=d.job_id WHERE d.job_id=? AND d.device_id=?",
                (job_id, device_id),
            ).fetchone()
            if row is None:
                return ResultSettlement(False, "unknown_job", None, [])
            if row["attempt"] != attempt:
                return ResultSettlement(False, "stale_result", None, [])
            current = DeviceState(row["state"])
            target = DeviceState.SUCCEEDED if status == "success" else DeviceState.FAILED
            result_code = failure_code if status == "fail" else None
            result_detail = failure_detail if status == "fail" else None
            counts = (added, updated, deleted)
            cancel_pending = row["cancel_requested_at"] is not None
            fence = conn.execute(
                "SELECT * FROM push_device_fences WHERE device_id=?", (device_id,),
            ).fetchone()
            exact_fence = (
                fence is not None and fence["blocking_job_id"] == job_id
                and fence["blocking_attempt"] == attempt
            )
            if current is DeviceState.UNCONFIRMED:
                if (fence is not None or cancel_pending) and not exact_fence:
                    return ResultSettlement(False, "stale_result", None, [])
                if not cancel_pending and fence is None:
                    return ResultSettlement(
                        True, None, row["job_revision"], [], release_transfer=True,
                    )
                # A late result clears the fence without rewriting timeout history,
                # except cancellation must retain the actual success/failure outcome.
            if status == "fail" and cancel_pending and result_code in {
                "cancelled", "resume_not_authorized",
            }:
                result_code = "cancelled"
                result_detail = "Client confirmed cancelled work is absent"
                counts = (0, 0, 0)
            if current in TERMINAL_DEVICE_STATES and current is not DeviceState.UNCONFIRMED:
                # Success has no failure metadata. Older rows can contain an empty
                # detail while cancelled late success used NULL; both replay alike.
                same = (
                    current is target
                    and (row["added"], row["updated"], row["deleted"]) == counts
                    and (
                        status == "success"
                        or (row["failure_code"], row["failure_detail"])
                        == (result_code, result_detail)
                    )
                )
                return ResultSettlement(
                    same, None if same else "conflicting_terminal_result",
                    row["job_revision"], [], release_transfer=same,
                )
            allowed = {
                DeviceState.DISPATCHING, DeviceState.DOWNLOADING, DeviceState.VALIDATING,
                DeviceState.APPLYING, DeviceState.RECONCILING, DeviceState.UNCONFIRMED,
            }
            expired_resume = (
                status == "fail" and (result_code == "resume_expired" or cancel_pending)
                and row["dispatch_revision"] is not None
                and current in {DeviceState.QUEUED, DeviceState.WAITING_TRANSFER}
            )
            if current not in allowed and not expired_resume:
                return ResultSettlement(False, "unexpected_result_state", row["job_revision"], [])

            timestamp = now_ms()
            if current is not DeviceState.UNCONFIRMED or cancel_pending:
                conn.execute(
                    "UPDATE push_job_devices SET state=?, queue_reason=NULL, updated_at=?, "
                    "terminal_at=?, failure_code=?, failure_detail=?, added=?, updated=?, deleted=?, "
                    "accept_deadline=NULL, reconciliation_reason=NULL, reconciliation_deadline=NULL "
                    "WHERE job_id=? AND device_id=?",
                    (target.value, timestamp, timestamp, result_code, result_detail,
                     *counts, job_id, device_id),
                )
            ids = (
                self._visible_job_ids(self.store, conn, device_id, job_id)
                if exact_fence else [job_id]
            )
            if exact_fence:
                conn.execute("DELETE FROM push_device_fences WHERE device_id=?", (device_id,))
            for affected in ids:
                self.store._increment_revision(conn, affected, timestamp)
            self.store._rederive_job(conn, job_id, timestamp)
            snapshots = [self.store._snapshot(conn, affected) for affected in ids]
            revision = next(item["revision"] for item in snapshots if item["job_id"] == job_id)
            return ResultSettlement(True, None, revision, snapshots, release_transfer=True)

        def op(conn: sqlite3.Connection) -> ResultSettlement:
            self.store._begin(conn)
            try:
                result = settle(conn)
                self.store._commit(conn)
                return result
            except BaseException:
                self.store._rollback(conn)
                raise

        return await self.store._call(op)

    async def fenced_assignment_for_device(self, device_id: str) -> dict[str, Any] | None:
        def op(conn: sqlite3.Connection) -> dict[str, Any] | None:
            row = conn.execute(
                """
                SELECT f.*, d.state, j.artifact_id
                FROM push_device_fences f
                LEFT JOIN push_job_devices d
                  ON d.job_id=f.blocking_job_id AND d.device_id=f.device_id
                LEFT JOIN push_jobs j ON j.job_id=f.blocking_job_id
                WHERE f.device_id=?
                """,
                (device_id,),
            ).fetchone()
            return None if row is None else dict(row)

        return await self.store._call(op)

    async def opaque_reconcile_target(self, device_id: str) -> dict[str, Any] | None:
        def op(conn: sqlite3.Connection) -> dict[str, Any] | None:
            row = conn.execute(
                "SELECT blocking_opaque_identity, protocol_mode "
                "FROM push_device_fences WHERE device_id=? AND blocking_job_id IS NULL",
                (device_id,),
            ).fetchone()
            if row is None or row["protocol_mode"] != ProtocolMode.JOB_V1.value:
                return None
            return self.parse_opaque_job_identity(row["blocking_opaque_identity"])

        return await self.store._call(op)

    @staticmethod
    def _visible_job_ids(
        store: PushJobStore,
        conn: sqlite3.Connection,
        device_id: str,
        blocking_job_id: str | None = None,
    ) -> list[str]:
        ids = store._fence_visible_job_ids(conn, device_id)
        if blocking_job_id and blocking_job_id not in ids:
            if conn.execute(
                "SELECT 1 FROM push_jobs WHERE job_id=?", (blocking_job_id,)
            ).fetchone():
                ids.append(blocking_job_id)
        fence = conn.execute(
            "SELECT blocking_job_id FROM push_device_fences WHERE device_id=?",
            (device_id,),
        ).fetchone()
        if fence is not None and fence["blocking_job_id"] is None:
            latest = conn.execute(
                """
                SELECT j.job_id
                FROM push_job_devices d
                JOIN push_jobs j ON j.job_id=d.job_id
                WHERE d.device_id=?
                ORDER BY d.enqueue_seq DESC
                LIMIT 1
                """,
                (device_id,),
            ).fetchone()
            if latest is not None and latest["job_id"] not in ids:
                ids.append(latest["job_id"])
        return ids

    async def mark_unconfirmed(
        self,
        job_id: str,
        device_id: str,
        process_instance_id: str | None,
        detail: str,
        *,
        expected_deadline: int | None = None,
        observed_now: int | None = None,
    ) -> list[dict[str, Any]]:
        def op(conn: sqlite3.Connection) -> list[dict[str, Any]]:
            self.store._begin(conn)
            try:
                row = conn.execute(
                    "SELECT state, attempt, protocol_mode, reconciliation_deadline "
                    "FROM push_job_devices WHERE job_id=? AND device_id=?",
                    (job_id, device_id),
                ).fetchone()
                if row is None:
                    raise StoreNotFound(f"{job_id}/{device_id}")
                if row["attempt"] != 1:
                    raise StoreConflict("stale_attempt")
                if DeviceState(row["state"]) is not DeviceState.RECONCILING:
                    raise StoreConflict("assignment is not reconciling")
                timestamp = now_ms() if observed_now is None else observed_now
                if expected_deadline is not None and (
                    row["reconciliation_deadline"] != expected_deadline
                    or timestamp < expected_deadline
                ):
                    raise StoreConflict("stale reconciliation deadline")
                conn.execute(
                    "UPDATE push_job_devices SET state=?, terminal_at=?, updated_at=?, "
                    "failure_code=?, failure_detail=?, reconciliation_reason=NULL, "
                    "reconciliation_deadline=NULL, accept_deadline=NULL "
                    "WHERE job_id=? AND device_id=?",
                    (
                        DeviceState.UNCONFIRMED.value,
                        timestamp,
                        timestamp,
                        "reconciliation_timeout",
                        detail[:2000],
                        job_id,
                        device_id,
                    ),
                )
                conn.execute(
                    """
                    INSERT INTO push_device_fences(
                        device_id, blocking_job_id, blocking_opaque_identity,
                        blocking_attempt, protocol_mode,
                        blocking_process_instance_id, reason, created_at, updated_at
                    ) VALUES(?, ?, NULL, 1, ?, ?, ?, ?, ?)
                    ON CONFLICT(device_id) DO UPDATE SET
                        blocking_job_id=excluded.blocking_job_id,
                        blocking_opaque_identity=NULL,
                        blocking_attempt=1,
                        protocol_mode=excluded.protocol_mode,
                        blocking_process_instance_id=excluded.blocking_process_instance_id,
                        reason=excluded.reason,
                        updated_at=excluded.updated_at
                    """,
                    (
                        device_id,
                        job_id,
                        row["protocol_mode"],
                        process_instance_id,
                        detail[:2000],
                        timestamp,
                        timestamp,
                    ),
                )
                ids = self._visible_job_ids(self.store, conn, device_id, job_id)
                for affected in ids:
                    self.store._increment_revision(conn, affected, timestamp)
                    self.store._rederive_job(conn, affected, timestamp)
                snapshots = [self.store._snapshot(conn, affected) for affected in ids]
                self.store._commit(conn)
                return snapshots
            except BaseException:
                self.store._rollback(conn)
                raise

        return await self.store._call(op)

    async def add_opaque_fence(
        self,
        device_id: str,
        opaque_identity: str,
        protocol_mode: ProtocolMode,
        process_instance_id: str | None,
        reason: str,
    ) -> list[dict[str, Any]]:
        if not opaque_identity or len(opaque_identity) > 2048:
            raise StoreConflict("opaque fence identity is invalid")

        def op(conn: sqlite3.Connection) -> list[dict[str, Any]]:
            self.store._begin(conn)
            try:
                existing = conn.execute(
                    "SELECT * FROM push_device_fences WHERE device_id=?", (device_id,)
                ).fetchone()
                canonical = (
                    None,
                    opaque_identity,
                    None,
                    protocol_mode.value,
                    process_instance_id,
                    reason[:2000],
                )
                if existing is not None:
                    current = (
                        existing["blocking_job_id"],
                        existing["blocking_opaque_identity"],
                        existing["blocking_attempt"],
                        existing["protocol_mode"],
                        existing["blocking_process_instance_id"],
                        existing["reason"],
                    )
                    if current == canonical:
                        self.store._commit(conn)
                        return []
                timestamp = now_ms()
                conn.execute(
                    """
                    INSERT INTO push_device_fences(
                        device_id, blocking_job_id, blocking_opaque_identity,
                        blocking_attempt, protocol_mode,
                        blocking_process_instance_id, reason, created_at, updated_at
                    ) VALUES(?, NULL, ?, NULL, ?, ?, ?, ?, ?)
                    ON CONFLICT(device_id) DO UPDATE SET
                        blocking_job_id=NULL,
                        blocking_opaque_identity=excluded.blocking_opaque_identity,
                        blocking_attempt=NULL,
                        protocol_mode=excluded.protocol_mode,
                        blocking_process_instance_id=excluded.blocking_process_instance_id,
                        reason=excluded.reason,
                        updated_at=excluded.updated_at
                    """,
                    (
                        device_id,
                        opaque_identity,
                        protocol_mode.value,
                        process_instance_id,
                        reason[:2000],
                        timestamp,
                        timestamp,
                    ),
                )
                ids = self._visible_job_ids(self.store, conn, device_id)
                for affected in ids:
                    self.store._increment_revision(conn, affected, timestamp)
                snapshots = [self.store._snapshot(conn, affected) for affected in ids]
                self.store._commit(conn)
                return snapshots
            except BaseException:
                self.store._rollback(conn)
                raise

        return await self.store._call(op)

    async def clear_fence_on_process_replacement(
        self,
        device_id: str,
        process_instance_id: str | None,
        has_job_v1: bool,
    ) -> list[dict[str, Any]]:
        def op(conn: sqlite3.Connection) -> list[dict[str, Any]]:
            self.store._begin(conn)
            try:
                fence = conn.execute(
                    "SELECT * FROM push_device_fences WHERE device_id=?", (device_id,)
                ).fetchone()
                if fence is None or not has_job_v1 or not process_instance_id:
                    self.store._commit(conn)
                    return []
                old_process = fence["blocking_process_instance_id"]
                # A different recorded process proves replacement.  For a legacy fence
                # or an offline timeout no process UUID existed; a new job-v1 process
                # is itself the safe replacement evidence required by §19.3.
                replaced = (
                    old_process is not None and old_process != process_instance_id
                ) or old_process is None
                if not replaced:
                    self.store._commit(conn)
                    return []
                blocking_job_id = fence["blocking_job_id"]
                if conn.execute("SELECT 1 FROM push_job_devices WHERE job_id=? AND device_id=? AND cancel_requested_at IS NOT NULL",
                                (blocking_job_id, device_id)).fetchone():
                    self.store._commit(conn)
                    return []
                ids = self._visible_job_ids(
                    self.store, conn, device_id, blocking_job_id
                )
                conn.execute("DELETE FROM push_device_fences WHERE device_id=?", (device_id,))
                timestamp = now_ms()
                for affected in ids:
                    self.store._increment_revision(conn, affected, timestamp)
                snapshots = [self.store._snapshot(conn, affected) for affected in ids]
                self.store._commit(conn)
                return snapshots
            except BaseException:
                self.store._rollback(conn)
                raise

        return await self.store._call(op)


    async def clear_matching_fence(
        self, job_id: str, device_id: str, attempt: int
    ) -> list[dict[str, Any]]:
        """Clear a fence only for exact absent/interrupted evidence.

        The terminal assignment remains unchanged; every job whose snapshot exposes
        this device fence receives a revision in the same transaction.
        """

        if attempt != 1:
            return []

        def op(conn: sqlite3.Connection) -> list[dict[str, Any]]:
            self.store._begin(conn)
            try:
                fence = conn.execute(
                    "SELECT * FROM push_device_fences WHERE device_id=?",
                    (device_id,),
                ).fetchone()
                if (
                    fence is None
                    or fence["blocking_job_id"] != job_id
                    or fence["blocking_attempt"] != attempt
                ):
                    self.store._commit(conn)
                    return []
                conn.execute("DELETE FROM push_device_fences WHERE device_id=?", (device_id,))
                timestamp = now_ms()
                ids = self._visible_job_ids(self.store, conn, device_id, job_id)
                for affected in ids:
                    self.store._increment_revision(conn, affected, timestamp)
                snapshots = [self.store._snapshot(conn, affected) for affected in ids]
                self.store._commit(conn)
                return snapshots
            except BaseException:
                self.store._rollback(conn)
                raise

        return await self.store._call(op)

    def _clear_matching_opaque_fence(
        self, conn: sqlite3.Connection, device_id: str, job_id: str, attempt: int,
        *, artifact_id: str | None = None, require_artifact_match: bool = False,
    ) -> tuple[bool, list[dict[str, Any]]]:
        """Clear exact opaque evidence inside the caller's transaction."""
        expected = self.canonical_opaque_job_identity(
            {"job_id": job_id, "attempt": attempt}
        )
        if expected is None:
            return False, []
        expected_identity = json.loads(expected)
        fence = conn.execute(
            "SELECT * FROM push_device_fences WHERE device_id=?", (device_id,),
        ).fetchone()
        if (
            fence is None or fence["blocking_job_id"] is not None
            or fence["protocol_mode"] != ProtocolMode.JOB_V1.value
        ):
            return False, []
        stored = self.parse_opaque_job_identity(fence["blocking_opaque_identity"])
        if (
            stored is None
            or stored["job_id"] != expected_identity["job_id"]
            or stored["attempt"] != expected_identity["attempt"]
            or (
                require_artifact_match
                and stored.get("artifact_id") is not None
                and artifact_id != stored["artifact_id"]
            )
        ):
            return False, []
        # Capture the terminal display row before removing its opaque fence.
        ids = self._visible_job_ids(self.store, conn, device_id)
        conn.execute("DELETE FROM push_device_fences WHERE device_id=?", (device_id,))
        timestamp = now_ms()
        for affected in ids:
            self.store._increment_revision(conn, affected, timestamp)
        return True, [self.store._snapshot(conn, affected) for affected in ids]

    async def clear_matching_opaque_fence(
        self, device_id: str, job_id: str, attempt: int,
        *, artifact_id: str | None = None, require_artifact_match: bool = False,
    ) -> tuple[bool, list[dict[str, Any]]]:
        """Clear only a canonical opaque job-v1 fence matching exact evidence."""
        def op(conn: sqlite3.Connection) -> tuple[bool, list[dict[str, Any]]]:
            self.store._begin(conn)
            try:
                result = self._clear_matching_opaque_fence(
                    conn, device_id, job_id, attempt,
                    artifact_id=artifact_id,
                    require_artifact_match=require_artifact_match,
                )
                self.store._commit(conn)
                return result
            except BaseException:
                self.store._rollback(conn)
                raise
        return await self.store._call(op)

    async def reconcile_report(
        self,
        job_id: str,
        device_id: str,
        attempt: int,
        status: str,
        phase: str | None,
        detail: str | None,
    ) -> tuple[str, list[dict[str, Any]]]:
        """Apply exact report, including the one allowed pre-accept replay."""

        if attempt != 1:
            raise StoreConflict("stale_attempt")

        def op(conn: sqlite3.Connection) -> tuple[str, list[dict[str, Any]]]:
            self.store._begin(conn)
            try:
                row = conn.execute(
                    "SELECT d.*, j.dispatch_enabled FROM push_job_devices d "
                    "JOIN push_jobs j ON j.job_id=d.job_id "
                    "WHERE d.job_id=? AND d.device_id=?",
                    (job_id, device_id),
                ).fetchone()
                if row is None:
                    raise StoreNotFound(f"{job_id}/{device_id}")
                if row["attempt"] != 1:
                    raise StoreConflict("stale_attempt")
                current = DeviceState(row["state"])
                if current is DeviceState.UNCONFIRMED and status in {
                    "absent",
                    "interrupted",
                }:
                    fence = conn.execute(
                        "SELECT * FROM push_device_fences WHERE device_id=?",
                        (device_id,),
                    ).fetchone()
                    if (
                        fence is None
                        or fence["blocking_job_id"] != job_id
                        or fence["blocking_attempt"] != attempt
                    ):
                        raise StoreConflict("exact reconciliation fence is absent")
                    conn.execute(
                        "DELETE FROM push_device_fences WHERE device_id=?",
                        (device_id,),
                    )
                    timestamp = now_ms()
                    ids = self._visible_job_ids(self.store, conn, device_id, job_id)
                    for affected in ids:
                        self.store._increment_revision(conn, affected, timestamp)
                    snapshots = [
                        self.store._snapshot(conn, affected) for affected in ids
                    ]
                    self.store._commit(conn)
                    return "fence_cleared", snapshots
                if current is not DeviceState.RECONCILING:
                    raise StoreConflict("assignment is not reconciling")
                timestamp = now_ms()
                outcome: str
                if status == "active":
                    phase_map = {
                        "downloading": DeviceState.DOWNLOADING,
                        "validating": DeviceState.VALIDATING,
                        "applying": DeviceState.APPLYING,
                    }
                    target = phase_map.get(phase or "")
                    if target is None:
                        raise StoreConflict("invalid active phase")
                    validate_device_transition(current, target)
                    # Running work consumes any pending Resume authorization; a later
                    # interruption must wait for a new one.
                    conn.execute(
                        "UPDATE push_job_devices SET state=?, accepted_at=COALESCE(accepted_at, ?), "
                        "accept_deadline=NULL, reconciliation_reason=NULL, "
                        "reconciliation_deadline=NULL, queue_reason=NULL, updated_at=? "
                        "WHERE job_id=? AND device_id=?",
                        (target.value, timestamp, timestamp, job_id, device_id),
                    )
                    outcome = "active"
                elif status in {"absent", "interrupted"}:
                    replayable = can_replay_unaccepted(
                        status=status, accepted_at=row["accepted_at"],
                        reconciliation_reason=row["reconciliation_reason"],
                        replay_count=row["accept_replay_count"],
                        dispatch_enabled=bool(row["dispatch_enabled"]),
                    )
                    if replayable:
                        validate_device_transition(current, DeviceState.QUEUED)
                        conn.execute(
                            "UPDATE push_job_devices SET state=?, queue_reason=?, "
                            "accept_replay_count=accept_replay_count+1, accept_deadline=NULL, "
                            "reconciliation_reason=NULL, reconciliation_deadline=NULL, "
                            "failure_code=NULL, failure_detail=NULL, updated_at=? "
                            "WHERE job_id=? AND device_id=?",
                            (
                                DeviceState.QUEUED.value,
                                "command_accept_replay",
                                timestamp,
                                job_id,
                                device_id,
                            ),
                        )
                        outcome = "requeued"
                    else:
                        validate_device_transition(current, DeviceState.INTERRUPTED)
                        conn.execute(
                            "UPDATE push_job_devices SET state=?, terminal_at=?, "
                            "failure_code=?, failure_detail=?, accept_deadline=NULL, "
                            "reconciliation_reason=NULL, reconciliation_deadline=NULL, "
                            "updated_at=? WHERE job_id=? AND device_id=?",
                            (
                                DeviceState.INTERRUPTED.value,
                                timestamp,
                                "client_restarted"
                                if status == "interrupted"
                                else "client_state_absent",
                                (detail or f"client reported {status}")[:2000],
                                timestamp,
                                job_id,
                                device_id,
                            ),
                        )
                        outcome = "interrupted"
                else:
                    raise StoreConflict("invalid reconciliation status")
                self.store._increment_revision(conn, job_id, timestamp)
                self.store._rederive_job(conn, job_id, timestamp)
                snapshot = self.store._snapshot(conn, job_id)
                self.store._commit(conn)
                return outcome, [snapshot]
            except BaseException:
                self.store._rollback(conn)
                raise

        return await self.store._call(op)


    def orphan_artifacts_sync(self, artifact_root: Path) -> list[str]:
        """Return canonical publication files that no artifact row owns.

        Only UUIDv4 ZIP files and manifest artifact directories produced by this
        lifecycle are considered. Unknown paths remain for the general stale-file
        policy rather than being guessed at.
        """

        referenced = self.store._call_sync(
            lambda conn: {
                row["storage_name"]
                for row in conn.execute("SELECT storage_name FROM push_artifacts")
            }
        )
        result: list[str] = []
        for path in artifact_root.iterdir() if artifact_root.exists() else ():
            pending = path.name.startswith(".") and path.name.endswith(".pending")
            is_zip = path.suffix.lower() == ".zip"
            if not path.is_symlink():
                expected_type = path.is_file() if is_zip else path.is_dir()
                if not expected_type:
                    continue
            try:
                if pending:
                    identity = path.name[1:-len(".pending")]
                elif is_zip:
                    identity = path.stem
                else:
                    identity = path.name
                parsed = uuid.UUID(identity)
            except ValueError:
                continue
            if parsed.version == 4 and path.name not in referenced:
                result.append(path.name)
        result.sort()
        return result

    def reconcile_missing_artifacts_sync(
        self, artifact_root: Path
    ) -> list[dict[str, Any]]:
        """Fail work that cannot be served without silently substituting bytes."""

        root = artifact_root.resolve()

        def op(conn: sqlite3.Connection) -> list[dict[str, Any]]:
            rows = conn.execute(
                """
                SELECT j.job_id, j.state, a.*
                FROM push_jobs j
                JOIN push_artifacts a ON a.artifact_id=j.artifact_id
                WHERE j.state IN ('ready','running','reconciling')
                """
            ).fetchall()
            missing = [
                row
                for row in rows
                if not self._artifact_file_available(dict(row), root)
            ]
            if not missing:
                return []
            self.store._begin(conn)
            try:
                timestamp = now_ms()
                touched: list[str] = []
                for row in missing:
                    job_id = row["job_id"]
                    state = JobState(row["state"])
                    if state is JobState.READY:
                        try:
                            self.store._settle_pre_dispatch_targets(
                                conn, job_id, JobState.FAILED, "artifact_missing",
                                f"referenced immutable artifact {row['storage_name']} is missing",
                                terminal_at=timestamp, updated_at=timestamp,
                            )
                        except StoreConflict:
                            # A READY label cannot override persisted execution evidence.
                            continue
                        conn.execute(
                            "UPDATE push_jobs SET state=?, dispatch_enabled=0, "
                            "failure_code='artifact_missing', failure_detail=?, "
                            "terminal_at=?, revision=revision+1, updated_at=? "
                            "WHERE job_id=?",
                            (
                                JobState.FAILED.value,
                                f"referenced immutable artifact {row['storage_name']} is missing",
                                timestamp,
                                timestamp,
                                job_id,
                            ),
                        )
                    else:
                        # Rows that never reached local validation cannot proceed. A
                        # reconciling validating/applying worker may already own the
                        # bytes, so leave it reconciling rather than inventing absence.
                        conn.execute(
                            """
                            UPDATE push_job_devices
                            SET state=?, terminal_at=?, failure_code='artifact_missing',
                                failure_detail=?, updated_at=?
                            WHERE job_id=? AND state IN (
                                'queued','waiting_transfer','dispatching','downloading'
                            )
                            """,
                            (
                                DeviceState.FAILED.value,
                                timestamp,
                                f"referenced immutable artifact {row['storage_name']} is missing",
                                timestamp,
                                job_id,
                            ),
                        )
                        self.store._increment_revision(conn, job_id, timestamp)
                        self.store._rederive_job(conn, job_id, timestamp)
                        self.store._invalidate_retry_dependents(conn, job_id, timestamp)
                    touched.append(job_id)
                snapshots = [self.store._snapshot(conn, job_id) for job_id in touched]
                self.store._commit(conn)
                return snapshots
            except BaseException:
                self.store._rollback(conn)
                raise

        return self.store._call_sync(op)
