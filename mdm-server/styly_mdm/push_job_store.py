"""SQLite-backed canonical push job store.

All SQLite access is serialized on one dedicated worker thread.  Public async
methods await concurrent futures, keeping aiohttp's event loop and WebSocket
heartbeats independent from WAL/fsync/busy waits.
"""

from __future__ import annotations

import asyncio
import concurrent.futures
import json
import logging
import os
import queue
import shutil
import sqlite3
import threading
import time
import uuid
from collections.abc import Callable, Iterable, Mapping
from pathlib import Path
from typing import Any, TypeVar

from .push_artifacts import strong_etag
from .push_jobs import (
    DeviceState,
    JobState,
    ProtocolMode,
    MANUAL_WAIT_QUEUE_REASONS_SQL,
    TERMINAL_DEVICE_STATES,
    aggregate_device_states,
    assignment_actions,
    derive_dispatched_job_state,
    destinations_overlap,
    is_terminal_job_state,
    validate_device_transition,
    validate_job_transition,
)

T = TypeVar("T")
logger = logging.getLogger(__name__)


def now_ms() -> int:
    return time.time_ns() // 1_000_000


class StoreConflict(RuntimeError):
    pass


class StoreNotFound(KeyError):
    pass


class UploadDeadlineExpired(StoreConflict):
    """The expiry transition committed; callers must publish this snapshot."""

    def __init__(self, snapshot: dict[str, Any]) -> None:
        super().__init__("job upload deadline expired")
        self.snapshot = snapshot


class _DbWorkerStopped(RuntimeError):
    pass


class _DbWorker:
    def __init__(self, path: Path) -> None:
        self._path = path
        self._queue: queue.Queue[tuple[Callable[[sqlite3.Connection], Any] | None, concurrent.futures.Future[Any] | None]] = queue.Queue()
        self._thread = threading.Thread(target=self._run, name="push-job-db", daemon=True)
        self._ready = threading.Event()
        self._startup_error: BaseException | None = None
        self._state_lock = threading.Lock()
        self._fatal_error: BaseException | None = None
        self._closed = False
        self._thread.start()
        self._ready.wait()
        if self._startup_error is not None:
            raise RuntimeError("failed to initialize push job database") from self._startup_error

    def _run(self) -> None:
        conn: sqlite3.Connection | None = None
        try:
            self._path.parent.mkdir(parents=True, exist_ok=True)
            conn = sqlite3.connect(self._path, isolation_level=None, timeout=5.0)
            conn.row_factory = sqlite3.Row
            conn.create_function("destinations_overlap", 2, destinations_overlap, deterministic=True)
            conn.execute("PRAGMA journal_mode = WAL")
            conn.execute("PRAGMA synchronous = FULL")
            conn.execute("PRAGMA foreign_keys = ON")
            conn.execute("PRAGMA busy_timeout = 5000")
        except BaseException as exc:  # pragma: no cover - initialization failure path
            self._startup_error = exc
            self._ready.set()
            return
        self._ready.set()
        fatal_error: BaseException | None = None
        active_future: concurrent.futures.Future[Any] | None = None
        try:
            while True:
                fn, future = self._queue.get()
                if fn is None:
                    break
                assert future is not None
                active_future = future
                if not future.set_running_or_notify_cancel():
                    active_future = None
                    continue
                try:
                    result = fn(conn)
                except BaseException as exc:
                    future.set_exception(exc)
                else:
                    future.set_result(result)
                active_future = None
        except BaseException as exc:  # pragma: no cover - guarded by failure-injection test
            fatal_error = exc
        finally:
            try:
                conn.close()
            except BaseException as exc:  # pragma: no cover - sqlite close failure
                if fatal_error is None:
                    fatal_error = exc
            if fatal_error is not None:
                self._fail(fatal_error, active_future)

    @staticmethod
    def _stopped_exception(cause: BaseException) -> _DbWorkerStopped:
        error = _DbWorkerStopped("push job database worker stopped unexpectedly")
        error.__cause__ = cause
        return error

    def _fail(
        self,
        cause: BaseException,
        active_future: concurrent.futures.Future[Any] | None,
    ) -> None:
        pending: list[concurrent.futures.Future[Any]] = []
        with self._state_lock:
            self._fatal_error = cause
            if active_future is not None and not active_future.done():
                pending.append(active_future)
            while True:
                try:
                    _, future = self._queue.get_nowait()
                except queue.Empty:
                    break
                if future is not None and not future.done():
                    pending.append(future)
        logger.error(
            "Push job database worker stopped unexpectedly",
            exc_info=(type(cause), cause, cause.__traceback__),
        )
        for future in pending:
            try:
                future.set_exception(self._stopped_exception(cause))
            except concurrent.futures.InvalidStateError:
                # Cancellation may win after done() is checked.
                pass

    def submit(self, fn: Callable[[sqlite3.Connection], T]) -> concurrent.futures.Future[T]:
        future: concurrent.futures.Future[T] = concurrent.futures.Future()
        with self._state_lock:
            if self._fatal_error is not None:
                future.set_exception(self._stopped_exception(self._fatal_error))
            elif self._closed:
                future.set_exception(_DbWorkerStopped("push job database worker is closed"))
            else:
                self._queue.put((fn, future))
        return future

    def close(self) -> None:
        with self._state_lock:
            if self._closed:
                return
            self._closed = True
            if self._fatal_error is None:
                self._queue.put((None, None))
        self._thread.join(timeout=5)


class PushJobStore:
    # Version 4 records whether an immutable artifact is a legacy ZIP or the
    # manifest and single-blob format. Older artifact rows remain ZIPs.
    SCHEMA_VERSION = 4

    def __init__(self, path: Path) -> None:
        self.path = path
        # Owned by the database worker; only committed dependency snapshots escape.
        self._pending_retry_jobs: set[str] = set()
        self._retry_publications: dict[str, dict[str, Any]] = {}
        self.retry_publication_notify: Callable[[], None] | None = None
        self._worker = _DbWorker(path)
        self._call_sync(self._backup_before_upgrade)
        self._call_sync(self._initialize)

    @staticmethod
    def _schema_version(conn: sqlite3.Connection) -> int | None:
        """Return the stored schema version, or None for a new database."""

        if conn.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='server_metadata'"
        ).fetchone() is None:
            return None
        row = conn.execute(
            "SELECT value FROM server_metadata WHERE key='schema_version'"
        ).fetchone()
        return int(row["value"]) if row is not None else 1

    def backup_path(self, version: int) -> Path:
        return self.path.with_name(f"{self.path.name}.v{version}.bak")

    def _backup_before_upgrade(self, conn: sqlite3.Connection) -> None:
        """Copy an older database aside so rollback does not need a manual backup.

        The upgrade is irreversible and an older server rejects the new schema.
        Until the upgrade commits, the database is still the old version, so a
        rerun after a failed upgrade refreshes the backup with the same data.
        """

        version = self._schema_version(conn)
        if version is None or version >= self.SCHEMA_VERSION:
            return
        target = self.backup_path(version)
        temporary = target.with_name(target.name + ".tmp")
        temporary.unlink(missing_ok=True)
        destination = sqlite3.connect(temporary)
        try:
            # The backup API copies a consistent snapshot including WAL content.
            conn.backup(destination)
        finally:
            destination.close()
        os.replace(temporary, target)
        logger.warning(
            "Upgrading Push job database from schema %s to %s; backup written to %s",
            version,
            self.SCHEMA_VERSION,
            target,
        )

    def close(self) -> None:
        self._worker.close()

    def _call_sync(self, fn: Callable[[sqlite3.Connection], T]) -> T:
        return self._worker.submit(fn).result()

    async def _call(self, fn: Callable[[sqlite3.Connection], T]) -> T:
        return await asyncio.wrap_future(self._worker.submit(fn))

    async def drain_retry_publications(self) -> list[dict[str, Any]]:
        def op(_conn: sqlite3.Connection) -> list[dict[str, Any]]:
            snapshots = list(self._retry_publications.values())
            self._retry_publications.clear()
            return snapshots

        return await self._call(op)

    @classmethod
    def _initialize(cls, conn: sqlite3.Connection) -> None:
        version = cls._schema_version(conn)
        if version is not None and version > cls.SCHEMA_VERSION:
            raise RuntimeError(
                f"unsupported push job schema version {version}; expected <= {cls.SCHEMA_VERSION}"
            )
        # executescript would commit implicitly, so run the upgrade as separate
        # statements inside one transaction.
        schema = (
            """
            CREATE TABLE IF NOT EXISTS server_metadata (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS push_artifacts (
                artifact_id TEXT PRIMARY KEY,
                storage_name TEXT NOT NULL UNIQUE,
                display_filename TEXT NOT NULL,
                byte_size INTEGER NOT NULL,
                sha256 TEXT NOT NULL,
                entry_count INTEGER NOT NULL,
                artifact_format TEXT NOT NULL DEFAULT 'zip',
                created_at INTEGER NOT NULL,
                retention_state TEXT NOT NULL DEFAULT 'retained'
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS push_jobs (
                job_id TEXT PRIMARY KEY,
                client_request_id TEXT NOT NULL UNIQUE,
                request_fingerprint TEXT NOT NULL,
                revision INTEGER NOT NULL,
                state TEXT NOT NULL,
                mode TEXT NOT NULL CHECK (mode IN ('push', 'sync')),
                dest_path TEXT NOT NULL,
                source_label TEXT NOT NULL,
                declared_file_count INTEGER NOT NULL,
                declared_total_bytes INTEGER NOT NULL,
                actual_file_count INTEGER,
                actual_total_bytes INTEGER,
                artifact_id TEXT,
                retry_of_job_id TEXT,
                dispatch_enabled INTEGER NOT NULL DEFAULT 0 CHECK (dispatch_enabled IN (0, 1)),
                dispatch_paused_reason TEXT,
                created_at INTEGER NOT NULL,
                create_expires_at INTEGER NOT NULL,
                upload_started_at INTEGER,
                packaging_started_at INTEGER,
                ready_at INTEGER,
                dispatch_started_at INTEGER,
                updated_at INTEGER NOT NULL,
                terminal_at INTEGER,
                failure_code TEXT,
                failure_detail TEXT,
                FOREIGN KEY (artifact_id) REFERENCES push_artifacts(artifact_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS push_job_devices (
                job_id TEXT NOT NULL,
                device_id TEXT NOT NULL,
                enqueue_seq INTEGER NOT NULL UNIQUE,
                target_ordinal INTEGER NOT NULL,
                protocol_mode TEXT NOT NULL CHECK (protocol_mode IN ('job_v1', 'legacy')),
                create_capability_snapshot_json TEXT NOT NULL,
                dispatch_capability_snapshot_json TEXT,
                dispatch_revision INTEGER,
                state TEXT NOT NULL,
                queue_reason TEXT,
                attempt INTEGER NOT NULL DEFAULT 1 CHECK (attempt = 1),
                accept_replay_count INTEGER NOT NULL DEFAULT 0,
                validated_offset INTEGER NOT NULL DEFAULT 0,
                accept_deadline INTEGER,
                accepted_at INTEGER,
                transfer_completed_at INTEGER,
                validation_started_at INTEGER,
                validation_completed_at INTEGER,
                apply_started_at INTEGER,
                updated_at INTEGER NOT NULL,
                terminal_at INTEGER,
                failure_code TEXT,
                failure_detail TEXT,
                added INTEGER,
                updated INTEGER,
                deleted INTEGER,
                reconciliation_reason TEXT,
                reconciliation_deadline INTEGER,
                cancel_requested_at INTEGER,
                PRIMARY KEY (job_id, device_id),
                FOREIGN KEY (job_id) REFERENCES push_jobs(job_id) ON DELETE CASCADE
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS push_device_fences (
                device_id TEXT PRIMARY KEY,
                blocking_job_id TEXT,
                blocking_opaque_identity TEXT,
                blocking_attempt INTEGER,
                protocol_mode TEXT NOT NULL CHECK (protocol_mode IN ('job_v1', 'legacy')),
                blocking_process_instance_id TEXT,
                reason TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                CHECK (
                    (blocking_job_id IS NOT NULL AND blocking_opaque_identity IS NULL)
                    OR (blocking_job_id IS NULL AND blocking_opaque_identity IS NOT NULL)
                ),
                FOREIGN KEY (blocking_job_id) REFERENCES push_jobs(job_id)
            )
            """,
            """
            CREATE UNIQUE INDEX IF NOT EXISTS ux_push_job_device_active
            ON push_job_devices(device_id)
            WHERE state IN (
                'waiting_transfer', 'dispatching', 'downloading',
                'validating', 'applying', 'reconciling'
            )
            """,
            """
            CREATE INDEX IF NOT EXISTS ix_push_job_device_order
            ON push_job_devices(device_id, enqueue_seq)
            """,
        )
        conn.execute("BEGIN IMMEDIATE")
        try:
            for statement in schema:
                conn.execute(statement)
            # Upgrade older databases in place. Column checks keep this idempotent.
            for table, (column, column_type) in (
                ("push_jobs", ("retry_of_job_id", "TEXT")),
                ("push_job_devices", ("dispatch_revision", "INTEGER")),
                ("push_job_devices", ("cancel_requested_at", "INTEGER")),
                ("push_artifacts", ("artifact_format", "TEXT NOT NULL DEFAULT 'zip'")),
            ):
                existing = {
                    row["name"]
                    for row in conn.execute(f"PRAGMA table_info({table})").fetchall()
                }
                if column not in existing:
                    conn.execute(f"ALTER TABLE {table} ADD COLUMN {column} {column_type}")
            conn.execute(
                "CREATE INDEX IF NOT EXISTS ix_push_jobs_retry_of "
                "ON push_jobs(retry_of_job_id) WHERE retry_of_job_id IS NOT NULL"
            )
            conn.execute(
                "INSERT INTO server_metadata(key, value) VALUES ('schema_version', ?) "
                "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                (str(cls.SCHEMA_VERSION),),
            )
            conn.execute(
                "INSERT OR IGNORE INTO server_metadata(key, value) VALUES ('next_enqueue_seq', '1')"
            )
            conn.execute("COMMIT")
        except BaseException:
            if conn.in_transaction:
                conn.execute("ROLLBACK")
            raise

    def _begin(self, conn: sqlite3.Connection) -> None:
        conn.execute("BEGIN IMMEDIATE")
        self._pending_retry_jobs.clear()

    def _commit(self, conn: sqlite3.Connection) -> None:
        snapshots = [self._snapshot(conn, job_id) for job_id in sorted(self._pending_retry_jobs)]
        conn.execute("COMMIT")
        self._pending_retry_jobs.clear()
        for snapshot in snapshots:
            self._retry_publications[snapshot["job_id"]] = snapshot
        if snapshots and self.retry_publication_notify is not None:
            try:
                self.retry_publication_notify()
            except RuntimeError:
                # A closing event loop must not turn a committed mutation into failure.
                logger.warning("Could not wake Retry dependency publication", exc_info=True)

    def _rollback(self, conn: sqlite3.Connection) -> None:
        if conn.in_transaction:
            conn.execute("ROLLBACK")
        self._pending_retry_jobs.clear()

    def _invalidate_retry_dependents(
        self, conn: sqlite3.Connection, job_id: str, timestamp: int,
    ) -> None:
        """Revise older unsuccessful jobs when later work gains or loses ownership.

        Call inside the source transaction after inserting targets or settling
        never-dispatched targets. Progress on already dispatched work cannot
        change supersession and does not need this invalidation.
        """
        rows = conn.execute(
            """
            SELECT DISTINCT older.job_id
            FROM push_job_devices newer
            JOIN push_jobs source ON source.job_id=newer.job_id
            JOIN push_job_devices older ON older.device_id=newer.device_id
                AND older.enqueue_seq<newer.enqueue_seq
            JOIN push_jobs previous ON previous.job_id=older.job_id
            JOIN push_artifacts artifact ON artifact.artifact_id=previous.artifact_id
            WHERE newer.job_id=? AND destinations_overlap(previous.dest_path, source.dest_path)
                AND newer.dispatch_revision IS NULL
                AND artifact.retention_state='retained'
                AND COALESCE(previous.failure_code, '') <> 'artifact_missing'
                AND older.state IN ('failed','interrupted','unconfirmed')
                AND older.cancel_requested_at IS NULL
                AND COALESCE(older.failure_code, '') NOT IN ('cancelled','artifact_missing')
                AND NOT EXISTS (
                    SELECT 1 FROM push_jobs retry
                    JOIN push_job_devices target ON target.job_id=retry.job_id
                    WHERE retry.retry_of_job_id=older.job_id
                        AND target.device_id=older.device_id AND retry.job_id<>source.job_id
                )
                AND NOT EXISTS (
                    SELECT 1 FROM push_job_devices other
                    JOIN push_jobs other_job ON other_job.job_id=other.job_id
                    WHERE other.device_id=older.device_id AND other.enqueue_seq>older.enqueue_seq
                        AND destinations_overlap(other_job.dest_path, previous.dest_path)
                        AND other.job_id<>source.job_id
                        AND (other.dispatch_revision IS NOT NULL
                            OR other.state NOT IN ('succeeded','failed','interrupted','unconfirmed'))
                )
            """,
            (job_id,),
        ).fetchall()
        for row in rows:
            affected = row["job_id"]
            if affected not in self._pending_retry_jobs:
                self._increment_revision(conn, affected, timestamp)
                self._pending_retry_jobs.add(affected)

    @staticmethod
    def _next_enqueue_seq(conn: sqlite3.Connection, count: int) -> int:
        row = conn.execute("SELECT value FROM server_metadata WHERE key='next_enqueue_seq'").fetchone()
        start = int(row["value"] if row else 1)
        conn.execute(
            "INSERT INTO server_metadata(key, value) VALUES ('next_enqueue_seq', ?) "
            "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            (str(start + count),),
        )
        return start

    @staticmethod
    def _increment_revision(conn: sqlite3.Connection, job_id: str, timestamp: int) -> None:
        conn.execute(
            "UPDATE push_jobs SET revision=revision+1, updated_at=? WHERE job_id=?",
            (timestamp, job_id),
        )

    def _settle_pre_dispatch_targets(
        self,
        conn: sqlite3.Connection,
        job_id: str,
        state: JobState,
        code: str | None,
        detail: str | None,
        *,
        terminal_at: int,
        updated_at: int,
    ) -> int:
        """Settle queued targets inside the caller's job-failure transaction.

        A terminal job alone is not proof of absence. Refuse the entire change
        if any target has execution evidence or an exact fence. Startup repair
        uses the original job timestamps and leaves existing terminal rows alone.
        """
        if state not in {JobState.FAILED, JobState.INTERRUPTED}:
            raise ValueError("pre-dispatch failure must be failed or interrupted")
        job = conn.execute(
            "SELECT dispatch_started_at, dispatch_enabled FROM push_jobs WHERE job_id=?",
            (job_id,),
        ).fetchone()
        if job is None:
            raise StoreNotFound(job_id)
        protected = conn.execute(
            """
            SELECT 1 FROM push_job_devices d
            WHERE d.job_id=? AND (
                d.state NOT IN ('queued','failed','interrupted')
                OR d.dispatch_revision IS NOT NULL
                OR d.dispatch_capability_snapshot_json IS NOT NULL
                OR d.accepted_at IS NOT NULL OR d.accept_deadline IS NOT NULL
                OR d.validated_offset <> 0 OR d.transfer_completed_at IS NOT NULL
                OR d.validation_started_at IS NOT NULL OR d.validation_completed_at IS NOT NULL
                OR d.apply_started_at IS NOT NULL
                OR EXISTS (
                    SELECT 1 FROM push_device_fences f
                    WHERE f.device_id=d.device_id AND f.blocking_job_id=d.job_id
                      AND f.blocking_attempt=d.attempt
                )
            ) LIMIT 1
            """,
            (job_id,),
        ).fetchone()
        if job["dispatch_started_at"] is not None or job["dispatch_enabled"] or protected:
            raise StoreConflict("job has dispatch evidence; cannot settle it as pre-dispatch")
        changed = conn.execute(
            """
            UPDATE push_job_devices SET state=?, queue_reason=NULL, failure_code=?,
                failure_detail=?, terminal_at=?, updated_at=?
            WHERE job_id=? AND state='queued'
            """,
            (state.value, code, detail, terminal_at, updated_at, job_id),
        ).rowcount
        if changed:
            self._invalidate_retry_dependents(conn, job_id, updated_at)
        return changed

    @staticmethod
    def _fence_visible_job_ids(conn: sqlite3.Connection, device_id: str) -> list[str]:
        rows = conn.execute(
            """
            SELECT DISTINCT j.job_id
            FROM push_jobs j
            JOIN push_job_devices d ON d.job_id=j.job_id
            WHERE d.device_id=?
              AND j.state IN ('created','uploading','packaging','ready','running','reconciling')
            ORDER BY j.job_id
            """,
            (device_id,),
        ).fetchall()
        return [row["job_id"] for row in rows]

    @staticmethod
    def _rederive_job(conn: sqlite3.Connection, job_id: str, timestamp: int) -> None:
        job = conn.execute("SELECT state FROM push_jobs WHERE job_id=?", (job_id,)).fetchone()
        if job is None:
            raise StoreNotFound(job_id)
        current = JobState(job["state"])
        if current in {JobState.CREATED, JobState.UPLOADING, JobState.PACKAGING, JobState.READY, JobState.INTERRUPTED, JobState.FAILED}:
            return
        rows = conn.execute("SELECT state FROM push_job_devices WHERE job_id=?", (job_id,)).fetchall()
        derived = derive_dispatched_job_state(row["state"] for row in rows)
        if derived is current:
            return
        terminal_at = timestamp if is_terminal_job_state(derived) else None
        conn.execute(
            "UPDATE push_jobs SET state=?, terminal_at=?, updated_at=? WHERE job_id=?",
            (derived.value, terminal_at, timestamp, job_id),
        )

    @staticmethod
    def _retry_job_ids(conn: sqlite3.Connection, job_id: str) -> dict[str, str]:
        """Map each target of ``job_id`` to the first retry job that includes it."""

        retries: dict[str, str] = {}
        for row in conn.execute(
            "SELECT d.device_id, j.job_id FROM push_jobs j "
            "JOIN push_job_devices d ON d.job_id=j.job_id "
            "WHERE j.retry_of_job_id=? ORDER BY j.created_at",
            (job_id,),
        ):
            retries.setdefault(row["device_id"], row["job_id"])
        return retries

    @staticmethod
    def _superseded_devices(conn: sqlite3.Connection, job: Mapping[str, Any]) -> set[str]:
        """Targets with later dispatched or pending work in an overlapping destination."""

        return {
            row["device_id"]
            for row in conn.execute(
                "SELECT older.device_id FROM push_job_devices older "
                "WHERE older.job_id=? AND EXISTS ("
                "SELECT 1 FROM push_job_devices newer "
                "JOIN push_jobs j ON j.job_id=newer.job_id "
                "WHERE newer.device_id=older.device_id "
                "AND newer.enqueue_seq>older.enqueue_seq AND destinations_overlap(j.dest_path, ?) "
                "AND (newer.dispatch_revision IS NOT NULL "
                "OR newer.state NOT IN ('succeeded','failed','interrupted','unconfirmed'))) ",
                (job["job_id"], job["dest_path"]),
            )
        }

    @staticmethod
    def _resume_supported(row: Mapping[str, Any]) -> bool:
        """Only a dispatched job-v1 assignment can retain resumable ownership."""

        return (
            row["protocol_mode"] == ProtocolMode.JOB_V1.value
            and row["dispatch_revision"] is not None
        )

    @staticmethod
    def _snapshot(
        conn: sqlite3.Connection, job_id: str, *,
        latest_work: Mapping[str, Mapping[str, int]] | None = None,
    ) -> dict[str, Any]:
        job = conn.execute(
            """
            SELECT j.*, a.storage_name, a.display_filename, a.byte_size, a.sha256,
                   a.artifact_format,
                   a.entry_count, a.created_at AS artifact_created_at,
                   a.retention_state AS artifact_retention_state
            FROM push_jobs j
            LEFT JOIN push_artifacts a ON a.artifact_id=j.artifact_id
            WHERE j.job_id=?
            """,
            (job_id,),
        ).fetchone()
        if job is None:
            raise StoreNotFound(job_id)
        device_rows = conn.execute(
            "SELECT * FROM push_job_devices WHERE job_id=? ORDER BY target_ordinal",
            (job_id,),
        ).fetchall()
        aggregate = aggregate_device_states(row["state"] for row in device_rows)
        devices: dict[str, Any] = {}
        retries = PushJobStore._retry_job_ids(conn, job_id)
        superseded = (
            PushJobStore._superseded_devices(conn, job)
            if latest_work is None else {
                row["device_id"] for row in device_rows
                if any(
                    sequence > row["enqueue_seq"] and destinations_overlap(job["dest_path"], destination)
                    for destination, sequence in latest_work.get(row["device_id"], {}).items()
                )
            }
        )
        fences = {
            fence["device_id"]: fence
            for fence in conn.execute(
                """
                SELECT f.* FROM push_device_fences f
                JOIN push_job_devices owner ON owner.device_id=f.device_id
                WHERE owner.job_id=?
                  AND (
                    f.blocking_job_id=?
                    OR (
                      f.blocking_job_id IS NULL
                      AND ?=(
                        SELECT j.job_id
                        FROM push_job_devices d
                        JOIN push_jobs j ON j.job_id=d.job_id
                        WHERE d.device_id=f.device_id
                        ORDER BY d.enqueue_seq DESC
                        LIMIT 1
                      )
                    )
                  )
                """,
                (job_id, job_id, job_id),
            )
        }
        for row in device_rows:
            fence = fences.get(row["device_id"])
            fence_payload = None
            if fence is not None:
                fence_payload = {
                    "blocking_job_id": fence["blocking_job_id"],
                    "blocking_opaque_identity": fence["blocking_opaque_identity"],
                    "blocking_attempt": fence["blocking_attempt"],
                    "protocol_mode": fence["protocol_mode"],
                    "reason": fence["reason"],
                    "created_at": fence["created_at"],
                    "updated_at": fence["updated_at"],
                }
            failure = None
            if row["failure_code"] or row["failure_detail"]:
                failure = {"code": row["failure_code"], "detail": row["failure_detail"]}
            resume_supported = PushJobStore._resume_supported(row)
            actions = assignment_actions(
                job_state=job["state"],
                dispatch_enabled=bool(job["dispatch_enabled"]),
                state=row["state"],
                queue_reason=row["queue_reason"],
                cancel_requested=row["cancel_requested_at"] is not None,
                retried=row["device_id"] in retries,
                resume_supported=resume_supported,
                never_dispatched=(
                    row["protocol_mode"] == ProtocolMode.JOB_V1.value
                    and row["dispatch_revision"] is None
                ),
                blocking_fence=fence is not None
                and fence["blocking_job_id"] == job_id
                and fence["blocking_attempt"] == row["attempt"],
                failure_code=row["failure_code"],
                superseded=row["device_id"] in superseded,
                artifact_available=(
                    job["artifact_id"] is not None
                    and job["artifact_retention_state"] == "retained"
                    and job["failure_code"] != "artifact_missing"
                ),
            )
            devices[row["device_id"]] = {
                "state": row["state"],
                "cancel_requested": row["cancel_requested_at"] is not None,
                "retry_job_id": retries.get(row["device_id"]),
                "queue_reason": row["queue_reason"],
                # Operator actions; the console only combines them with liveness.
                "manual_wait": actions.manual_wait,
                "resume_required": actions.resume_required,
                "cancellable": actions.cancellable,
                "retryable": actions.retryable,
                "protocol_mode": row["protocol_mode"],
                "attempt": row["attempt"],
                "enqueue_seq": row["enqueue_seq"],
                "dispatch_revision": row["dispatch_revision"],
                "resume_supported": resume_supported,
                "validated_offset": row["validated_offset"],
                "accepted_at": row["accepted_at"],
                "failure": failure,
                "result": {
                    "added": row["added"],
                    "updated": row["updated"],
                    "deleted": row["deleted"],
                }
                if row["terminal_at"] is not None
                else None,
                "reconciliation_reason": row["reconciliation_reason"],
                "reconciliation_deadline": row["reconciliation_deadline"],
                "device_fence": fence_payload,
            }
        artifact = None
        if job["artifact_id"]:
            artifact = {
                "artifact_id": job["artifact_id"],
                "url": f"/artifacts/{job['artifact_id']}",
                "display_filename": job["display_filename"],
                "byte_size": job["byte_size"],
                "sha256": job["sha256"],
                "etag": strong_etag(job["sha256"]),
                "artifact_format": job["artifact_format"] or "zip",
                "entry_count": job["entry_count"],
                "created_at": job["artifact_created_at"],
            }
        failure = None
        if job["failure_code"] or job["failure_detail"]:
            failure = {"code": job["failure_code"], "detail": job["failure_detail"]}
        return {
            "job_id": job["job_id"],
            "client_request_id": job["client_request_id"],
            "revision": job["revision"],
            "state": job["state"],
            "dispatch_enabled": bool(job["dispatch_enabled"]),
            "dispatch_paused_reason": job["dispatch_paused_reason"],
            "mode": job["mode"],
            "dest_path": job["dest_path"],
            "source_label": job["source_label"],
            "declared_file_count": job["declared_file_count"],
            "declared_total_bytes": job["declared_total_bytes"],
            "actual_file_count": job["actual_file_count"],
            "actual_total_bytes": job["actual_total_bytes"],
            "created_at": job["created_at"],
            "create_expires_at": job["create_expires_at"],
            "updated_at": job["updated_at"],
            "terminal_at": job["terminal_at"],
            "failure": failure,
            "artifact": artifact,
            "aggregate": aggregate,
            "devices": devices,
        }

    async def create_job(
        self,
        request: Any,
        target_protocols: Mapping[str, tuple[ProtocolMode, Iterable[str]]],
        create_timeout_ms: int,
    ) -> tuple[bool, dict[str, Any]]:
        def op(conn: sqlite3.Connection) -> tuple[bool, dict[str, Any]]:
            self._begin(conn)
            try:
                existing = conn.execute(
                    "SELECT job_id, request_fingerprint FROM push_jobs WHERE client_request_id=?",
                    (request.client_request_id,),
                ).fetchone()
                if existing is not None:
                    if existing["request_fingerprint"] != request.fingerprint:
                        raise StoreConflict("client_request_id was already used for a different request")
                    snapshot = self._snapshot(conn, existing["job_id"])
                    self._commit(conn)
                    return False, snapshot
                timestamp = now_ms()
                job_id = str(uuid.uuid4())
                expires = timestamp + create_timeout_ms
                conn.execute(
                    """
                    INSERT INTO push_jobs(
                        job_id, client_request_id, request_fingerprint, revision, state,
                        mode, dest_path, source_label, declared_file_count,
                        declared_total_bytes, dispatch_enabled, created_at,
                        create_expires_at, updated_at
                    ) VALUES (?, ?, ?, 1, 'created', ?, ?, ?, ?, ?, 0, ?, ?, ?)
                    """,
                    (
                        job_id,
                        request.client_request_id,
                        request.fingerprint,
                        request.mode.value,
                        request.dest_path,
                        request.source.display_name,
                        request.source.declared_file_count,
                        request.source.declared_total_bytes,
                        timestamp,
                        expires,
                        timestamp,
                    ),
                )
                start_seq = self._next_enqueue_seq(conn, len(request.target_devices))
                for ordinal, device_id in enumerate(request.target_devices):
                    protocol, capabilities = target_protocols[device_id]
                    conn.execute(
                        """
                        INSERT INTO push_job_devices(
                            job_id, device_id, enqueue_seq, target_ordinal,
                            protocol_mode, create_capability_snapshot_json,
                            state, queue_reason, attempt, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, 'queued', 'awaiting_dispatch', 1, ?)
                        """,
                        (
                            job_id,
                            device_id,
                            start_seq + ordinal,
                            ordinal,
                            protocol.value,
                            json.dumps(sorted(set(capabilities))),
                            timestamp,
                        ),
                    )
                self._invalidate_retry_dependents(conn, job_id, timestamp)
                snapshot = self._snapshot(conn, job_id)
                self._commit(conn)
                return True, snapshot
            except BaseException:
                self._rollback(conn)
                raise

        return await self._call(op)

    async def get_snapshot(self, job_id: str) -> dict[str, Any]:
        return await self._call(lambda conn: self._snapshot(conn, job_id))

    def _expire_created_in_transaction(
        self, conn: sqlite3.Connection, job_id: str, timestamp: int
    ) -> None:
        """The caller checks state/deadline and owns the transaction."""
        self._settle_pre_dispatch_targets(
            conn, job_id, JobState.INTERRUPTED,
            "upload_not_started_timeout", "upload did not start before create_expires_at",
            terminal_at=timestamp, updated_at=timestamp,
        )
        conn.execute(
            """
            UPDATE push_jobs SET state='interrupted', revision=revision+1,
                updated_at=?, terminal_at=?, failure_code='upload_not_started_timeout',
                failure_detail='upload did not start before create_expires_at'
            WHERE job_id=?
            """,
            (timestamp, timestamp, job_id),
        )

    async def start_upload(self, job_id: str) -> dict[str, Any]:
        def op(conn: sqlite3.Connection) -> dict[str, Any]:
            self._begin(conn)
            try:
                row = conn.execute(
                    "SELECT state, create_expires_at FROM push_jobs WHERE job_id=?", (job_id,)
                ).fetchone()
                if row is None:
                    raise StoreNotFound(job_id)
                timestamp = now_ms()
                if row["state"] != JobState.CREATED.value:
                    raise StoreConflict(f"job is {row['state']}, not created")
                if timestamp >= row["create_expires_at"]:
                    self._expire_created_in_transaction(conn, job_id, timestamp)
                    snapshot = self._snapshot(conn, job_id)
                    self._commit(conn)
                    raise UploadDeadlineExpired(snapshot)
                conn.execute(
                    """
                    UPDATE push_jobs SET state='uploading', revision=revision+1,
                        upload_started_at=?, updated_at=? WHERE job_id=?
                    """,
                    (timestamp, timestamp, job_id),
                )
                snapshot = self._snapshot(conn, job_id)
                self._commit(conn)
                return snapshot
            except BaseException:
                self._rollback(conn)
                raise

        return await self._call(op)

    async def mark_packaging(
        self, job_id: str, actual_file_count: int, actual_total_bytes: int
    ) -> dict[str, Any]:
        return await self._simple_job_transition(
            job_id,
            JobState.UPLOADING,
            JobState.PACKAGING,
            extra={
                "actual_file_count": actual_file_count,
                "actual_total_bytes": actual_total_bytes,
                "packaging_started_at": now_ms(),
            },
        )

    async def publish_artifact(self, job_id: str, artifact: Mapping[str, Any]) -> dict[str, Any]:
        artifact_format = artifact.get("artifact_format", "zip")
        if artifact_format not in {"zip", "push_manifest_v1"}:
            raise ValueError("unsupported Push artifact format")

        def op(conn: sqlite3.Connection) -> dict[str, Any]:
            self._begin(conn)
            try:
                row = conn.execute("SELECT state FROM push_jobs WHERE job_id=?", (job_id,)).fetchone()
                if row is None:
                    raise StoreNotFound(job_id)
                expected_state = (
                    JobState.PACKAGING.value
                    if artifact_format == "zip"
                    else JobState.UPLOADING.value
                )
                if row["state"] != expected_state:
                    raise StoreConflict(f"job is {row['state']}, not {expected_state}")
                timestamp = now_ms()
                conn.execute(
                    """
                    INSERT INTO push_artifacts(
                        artifact_id, storage_name, display_filename, byte_size,
                        sha256, entry_count, artifact_format, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        artifact["artifact_id"],
                        artifact["storage_name"],
                        artifact["display_filename"],
                        artifact["byte_size"],
                        artifact["sha256"],
                        artifact["entry_count"],
                        artifact_format,
                        timestamp,
                    ),
                )
                conn.execute(
                    """
                    UPDATE push_jobs SET state='ready', artifact_id=?, ready_at=?,
                        actual_file_count=CASE WHEN ?='push_manifest_v1'
                            THEN ? ELSE actual_file_count END,
                        actual_total_bytes=CASE WHEN ?='push_manifest_v1'
                            THEN ? ELSE actual_total_bytes END,
                        packaging_started_at=CASE WHEN ?='zip' THEN packaging_started_at ELSE NULL END,
                        revision=revision+1, updated_at=? WHERE job_id=?
                    """,
                    (artifact["artifact_id"], timestamp,
                     artifact_format, artifact["entry_count"],
                     artifact_format, artifact["byte_size"],
                     artifact_format, timestamp, job_id),
                )
                snapshot = self._snapshot(conn, job_id)
                self._commit(conn)
                return snapshot
            except BaseException:
                self._rollback(conn)
                raise

        return await self._call(op)

    async def fail_pre_dispatch(
        self, job_id: str, state: JobState, code: str, detail: str
    ) -> dict[str, Any]:
        if state not in {JobState.FAILED, JobState.INTERRUPTED}:
            raise ValueError("pre-dispatch failure must be failed or interrupted")

        def op(conn: sqlite3.Connection) -> dict[str, Any]:
            self._begin(conn)
            try:
                row = conn.execute("SELECT state FROM push_jobs WHERE job_id=?", (job_id,)).fetchone()
                if row is None:
                    raise StoreNotFound(job_id)
                current = JobState(row["state"])
                if current not in {JobState.CREATED, JobState.UPLOADING, JobState.PACKAGING, JobState.READY}:
                    raise StoreConflict(f"job is {current.value}, not pre-dispatch")
                validate_job_transition(current, state)
                timestamp = now_ms()
                self._settle_pre_dispatch_targets(
                    conn, job_id, state, code, detail,
                    terminal_at=timestamp, updated_at=timestamp,
                )
                conn.execute(
                    """
                    UPDATE push_jobs SET state=?, revision=revision+1, updated_at=?,
                        terminal_at=?, failure_code=?, failure_detail=? WHERE job_id=?
                    """,
                    (state.value, timestamp, timestamp, code, detail, job_id),
                )
                snapshot = self._snapshot(conn, job_id)
                self._commit(conn)
                return snapshot
            except BaseException:
                self._rollback(conn)
                raise

        return await self._call(op)

    async def enable_dispatch(self, job_id: str, target_devices: list[str] | None = None) -> tuple[bool, dict[str, Any]]:
        def op(conn: sqlite3.Connection) -> tuple[bool, dict[str, Any]]:
            self._begin(conn)
            try:
                row = conn.execute(
                    "SELECT state, dispatch_enabled FROM push_jobs WHERE job_id=?", (job_id,)
                ).fetchone()
                if row is None:
                    raise StoreNotFound(job_id)
                if target_devices is not None:
                    known = {d["device_id"] for d in conn.execute(
                        "SELECT device_id FROM push_job_devices WHERE job_id=?", (job_id,),
                    )}
                    if not target_devices or not set(target_devices) <= known:
                        raise StoreConflict("Resume targets must belong to this job")
                state = JobState(row["state"])
                if state in {JobState.READY, JobState.RUNNING, JobState.RECONCILING}:
                    timestamp = now_ms()
                    target_clause = ""
                    target_args: tuple[str, ...] = ()
                    if target_devices is not None:
                        target_args = tuple(sorted(set(target_devices)))
                        marks = ",".join("?" for _ in target_args)
                        target_clause = f" AND device_id IN ({marks})"
                        if not row["dispatch_enabled"]:
                            # A single-device Resume must not also authorize other
                            # interrupted or queued devices after server restart.
                            conn.execute(
                                "UPDATE push_job_devices SET queue_reason='dispatch_paused', updated_at=? "
                                "WHERE job_id=? AND state IN ('queued','waiting_transfer','reconciling') "
                                f"AND COALESCE(queue_reason,'') NOT IN {MANUAL_WAIT_QUEUE_REASONS_SQL} "
                                f"AND device_id NOT IN ({marks})", (timestamp, job_id, *target_args),
                            )
                    # Resume authorizes only currently interrupted assignments.
                    # Reconnect reports cannot clear this per-device wait.
                    resumed = conn.execute(
                        "UPDATE push_job_devices SET queue_reason='resumable_replay', updated_at=? "
                        "WHERE job_id=? AND cancel_requested_at IS NULL "
                        f"AND (queue_reason IN {MANUAL_WAIT_QUEUE_REASONS_SQL} OR state='reconciling')"
                        + target_clause,
                        (timestamp, job_id, *target_args),
                    ).rowcount
                    if bool(row["dispatch_enabled"]) and not resumed:
                        snapshot = self._snapshot(conn, job_id)
                        self._commit(conn)
                        return False, snapshot
                    next_state = JobState.RUNNING if state is JobState.READY else state
                    conn.execute(
                        """
                        UPDATE push_jobs SET state=?, dispatch_enabled=1,
                            dispatch_paused_reason=NULL, dispatch_started_at=COALESCE(dispatch_started_at, ?),
                            revision=revision+1, updated_at=? WHERE job_id=?
                        """,
                        (next_state.value, timestamp, timestamp, job_id),
                    )
                    snapshot = self._snapshot(conn, job_id)
                    self._commit(conn)
                    return True, snapshot
                if is_terminal_job_state(state):
                    snapshot = self._snapshot(conn, job_id)
                    self._commit(conn)
                    return False, snapshot
                raise StoreConflict(f"job cannot be dispatched from state {state.value}")
            except BaseException:
                self._rollback(conn)
                raise

        return await self._call(op)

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
        fields = dict(fields or {})
        allowed_columns = {
            "queue_reason",
            "accept_replay_count",
            "validated_offset",
            "accept_deadline",
            "accepted_at",
            "transfer_completed_at",
            "validation_started_at",
            "validation_completed_at",
            "apply_started_at",
            "terminal_at",
            "failure_code",
            "failure_detail",
            "added",
            "updated",
            "deleted",
            "reconciliation_reason",
            "reconciliation_deadline",
        }
        unknown = set(fields) - allowed_columns
        if unknown:
            raise ValueError(f"unsupported device fields: {sorted(unknown)}")

        def op(conn: sqlite3.Connection) -> dict[str, Any]:
            self._begin(conn)
            try:
                row = conn.execute(
                    "SELECT * FROM push_job_devices WHERE job_id=? AND device_id=?",
                    (job_id, device_id),
                ).fetchone()
                if row is None:
                    raise StoreNotFound(f"{job_id}/{device_id}")
                current = DeviceState(row["state"])
                if current is target and allow_terminal_idempotent:
                    snapshot = self._snapshot(conn, job_id)
                    self._commit(conn)
                    return snapshot
                if expected is not None and current not in expected:
                    raise StoreConflict(
                        f"device assignment is {current.value}, expected one of {[s.value for s in expected]}"
                    )
                validate_device_transition(current, target)
                timestamp = now_ms()
                if target in TERMINAL_DEVICE_STATES and "terminal_at" not in fields:
                    fields["terminal_at"] = timestamp
                assignments = ["state=?", "updated_at=?"]
                values: list[Any] = [target.value, timestamp]
                for key, value in fields.items():
                    assignments.append(f"{key}=?")
                    values.append(value)
                values.extend([job_id, device_id])
                conn.execute(
                    f"UPDATE push_job_devices SET {', '.join(assignments)} WHERE job_id=? AND device_id=?",
                    values,
                )
                self._increment_revision(conn, job_id, timestamp)
                self._rederive_job(conn, job_id, timestamp)
                if row["dispatch_revision"] is None and target in TERMINAL_DEVICE_STATES:
                    self._invalidate_retry_dependents(conn, job_id, timestamp)
                snapshot = self._snapshot(conn, job_id)
                self._commit(conn)
                return snapshot
            except BaseException:
                self._rollback(conn)
                raise

        return await self._call(op)

    async def mark_reconciling(
        self,
        job_id: str,
        device_id: str,
        *,
        expected: set[DeviceState],
        reason: str,
        deadline: int,
    ) -> dict[str, Any]:
        return await self.transition_device(
            job_id,
            device_id,
            expected=expected,
            target=DeviceState.RECONCILING,
            fields={
                "reconciliation_reason": reason,
                "reconciliation_deadline": deadline,
                "accept_deadline": None,
            },
        )

    async def active_assignment_for_device(self, device_id: str) -> dict[str, Any] | None:
        def op(conn: sqlite3.Connection) -> dict[str, Any] | None:
            row = conn.execute(
                """
                SELECT d.*, j.artifact_id, j.mode, j.dest_path
                FROM push_job_devices d JOIN push_jobs j ON j.job_id=d.job_id
                WHERE d.device_id=? AND d.state IN (
                    'waiting_transfer','dispatching','downloading','validating','applying','reconciling'
                )
                LIMIT 1
                """,
                (device_id,),
            ).fetchone()
            return dict(row) if row else None

        return await self._call(op)

    async def expired_created(self, timestamp: int) -> list[str]:
        def op(conn: sqlite3.Connection) -> list[str]:
            rows = conn.execute(
                "SELECT job_id FROM push_jobs WHERE state='created' AND create_expires_at <= ?",
                (timestamp,),
            ).fetchall()
            return [row["job_id"] for row in rows]

        return await self._call(op)

    async def expire_created(self, job_id: str, expected_deadline: int | None = None) -> dict[str, Any] | None:
        def op(conn: sqlite3.Connection) -> dict[str, Any] | None:
            self._begin(conn)
            try:
                row = conn.execute(
                    "SELECT state, create_expires_at FROM push_jobs WHERE job_id=?", (job_id,)
                ).fetchone()
                if row is None:
                    self._commit(conn)
                    return None
                if row["state"] != JobState.CREATED.value:
                    self._commit(conn)
                    return None
                if expected_deadline is not None and row["create_expires_at"] != expected_deadline:
                    self._commit(conn)
                    return None
                timestamp = now_ms()
                if timestamp < row["create_expires_at"]:
                    self._commit(conn)
                    return None
                self._expire_created_in_transaction(conn, job_id, timestamp)
                snapshot = self._snapshot(conn, job_id)
                self._commit(conn)
                return snapshot
            except BaseException:
                self._rollback(conn)
                raise

        return await self._call(op)

    def recover_startup_sync(
        self,
        *,
        accept_reconciliation_timeout_ms: int,
        reconciliation_timeout_ms: int,
    ) -> tuple[list[dict[str, Any]], list[str]]:
        def op(conn: sqlite3.Connection) -> tuple[list[dict[str, Any]], list[str]]:
            self._begin(conn)
            try:
                timestamp = now_ms()
                cleanup_jobs: list[str] = []
                touched: set[str] = set()
                rows = conn.execute("SELECT * FROM push_jobs").fetchall()
                for row in rows:
                    state = JobState(row["state"])
                    job_id = row["job_id"]
                    if state is JobState.CREATED and timestamp >= row["create_expires_at"]:
                        try:
                            self._expire_created_in_transaction(conn, job_id, timestamp)
                        except StoreConflict:
                            continue
                        cleanup_jobs.append(job_id)
                        touched.add(job_id)
                    elif state in {JobState.UPLOADING, JobState.PACKAGING}:
                        try:
                            self._settle_pre_dispatch_targets(
                                conn, job_id, JobState.INTERRUPTED, "server_restart",
                                "server restarted during non-resumable upload or packaging",
                                terminal_at=timestamp, updated_at=timestamp,
                            )
                        except StoreConflict:
                            continue
                        conn.execute(
                            """
                            UPDATE push_jobs SET state='interrupted', revision=revision+1,
                                updated_at=?, terminal_at=?, failure_code='server_restart',
                                failure_detail='server restarted during non-resumable upload or packaging'
                            WHERE job_id=?
                            """,
                            (timestamp, timestamp, job_id),
                        )
                        cleanup_jobs.append(job_id)
                        touched.add(job_id)
                    elif state in {JobState.FAILED, JobState.INTERRUPTED}:
                        # Older versions could terminalize only the job. Repair
                        # proven pre-dispatch rows once, preserving terminal history.
                        try:
                            changed = self._settle_pre_dispatch_targets(
                                conn, job_id, state, row["failure_code"], row["failure_detail"],
                                terminal_at=row["terminal_at"] if row["terminal_at"] is not None else row["updated_at"],
                                updated_at=row["updated_at"],
                            )
                        except StoreConflict:
                            continue
                        if changed:
                            conn.execute(
                                "UPDATE push_jobs SET revision=revision+1 WHERE job_id=?", (job_id,)
                            )
                            touched.add(job_id)
                    elif state in {JobState.RUNNING, JobState.RECONCILING}:
                        conn.execute(
                            """
                            UPDATE push_jobs SET dispatch_enabled=0,
                                dispatch_paused_reason='server_restart', revision=revision+1,
                                updated_at=? WHERE job_id=?
                            """,
                            (timestamp, job_id),
                        )
                        touched.add(job_id)
                device_rows = conn.execute(
                    "SELECT job_id, device_id, state, accepted_at FROM push_job_devices"
                ).fetchall()
                for row in device_rows:
                    state = DeviceState(row["state"])
                    job_id, device_id = row["job_id"], row["device_id"]
                    if state is DeviceState.WAITING_TRANSFER:
                        conn.execute(
                            """
                            UPDATE push_job_devices SET state='queued', queue_reason='dispatch_paused',
                                updated_at=? WHERE job_id=? AND device_id=?
                            """,
                            (timestamp, job_id, device_id),
                        )
                        touched.add(job_id)
                    elif state is DeviceState.DISPATCHING:
                        conn.execute(
                            """
                            UPDATE push_job_devices SET state='reconciling',
                                reconciliation_reason='server_restart_before_accept',
                                reconciliation_deadline=?, accept_deadline=NULL, updated_at=?
                            WHERE job_id=? AND device_id=?
                            """,
                            (timestamp + accept_reconciliation_timeout_ms, timestamp, job_id, device_id),
                        )
                        touched.add(job_id)
                    elif state in {DeviceState.DOWNLOADING, DeviceState.VALIDATING, DeviceState.APPLYING}:
                        conn.execute(
                            """
                            UPDATE push_job_devices SET state='reconciling',
                                reconciliation_reason='server_restart_after_accept',
                                reconciliation_deadline=?, accept_deadline=NULL, updated_at=?
                            WHERE job_id=? AND device_id=?
                            """,
                            (timestamp + reconciliation_timeout_ms, timestamp, job_id, device_id),
                        )
                        touched.add(job_id)
                    elif state is DeviceState.RECONCILING:
                        pre_accept = row["accepted_at"] is None
                        conn.execute(
                            """
                            UPDATE push_job_devices SET
                                reconciliation_reason=?, reconciliation_deadline=?,
                                accept_deadline=NULL, updated_at=?
                            WHERE job_id=? AND device_id=?
                            """,
                            (
                                "server_restart_before_accept"
                                if pre_accept else "server_restart_after_accept",
                                timestamp + (
                                    accept_reconciliation_timeout_ms
                                    if pre_accept else reconciliation_timeout_ms
                                ),
                                timestamp,
                                job_id,
                                device_id,
                            ),
                        )
                        touched.add(job_id)
                for job_id in touched:
                    # Device changes and dispatch gate changes are represented by one
                    # startup revision per job, unless the job transition above already
                    # incremented it; exact count is less important than monotonicity and
                    # exact snapshots, so coalesce in this serialized recovery command.
                    self._rederive_job(conn, job_id, timestamp)
                snapshots = [self._snapshot(conn, job_id) for job_id in sorted(touched)]
                self._commit(conn)
                return snapshots, cleanup_jobs
            except BaseException:
                self._rollback(conn)
                raise

        return self._call_sync(op)

    async def artifact_record(self, artifact_id: str) -> dict[str, Any] | None:
        def op(conn: sqlite3.Connection) -> dict[str, Any] | None:
            row = conn.execute("SELECT * FROM push_artifacts WHERE artifact_id=?", (artifact_id,)).fetchone()
            if row is None:
                return None
            return dict(row)

        return await self._call(op)

    def gc_artifacts_sync(
        self,
        artifact_root: Path,
        *,
        retry_window_ms: int,
        timestamp: int | None = None,
    ) -> list[str]:
        """Delete expired immutable bytes while retaining tombstone identities.

        The artifact row is never deleted, so an old URL can only become a stable
        404 and its UUID can never be reused. The eligibility decision and the
        tombstone commit in one serialized DB transaction; the files are removed
        afterwards, outside the single DB worker, so a slow multi-gigabyte unlink
        never blocks other Push state transitions. Tombstoned files are selected
        again on later runs so a failed unlink or process exit cannot strand bytes.
        """

        observed = now_ms() if timestamp is None else timestamp
        root = artifact_root.resolve()

        def op(conn: sqlite3.Connection) -> list[tuple[str, Path]]:
            self._begin(conn)
            try:
                # A prior run may have committed the tombstone and then failed or
                # exited before removing the bytes. Keep these rows permanently
                # unavailable, but retry their physical cleanup on every GC pass.
                tombstoned = [
                    (row["artifact_id"], root / row["storage_name"])
                    for row in conn.execute(
                        "SELECT artifact_id, storage_name FROM push_artifacts "
                        "WHERE retention_state='deleted'"
                    )
                ]
                rows = conn.execute(
                    """
                    SELECT a.artifact_id, a.storage_name
                    FROM push_artifacts a
                    WHERE a.retention_state <> 'deleted'
                      AND (
                          SELECT MAX(COALESCE(j.terminal_at,j.updated_at))
                          FROM push_jobs j
                          WHERE j.artifact_id=a.artifact_id
                      ) + ? <= ?
                      AND NOT EXISTS (
                          SELECT 1 FROM push_jobs j
                          WHERE j.artifact_id=a.artifact_id
                            AND j.state NOT IN ('succeeded','completed_with_errors','failed','interrupted')
                      )
                      AND NOT EXISTS (
                          SELECT 1 FROM push_job_devices d
                          JOIN push_jobs j ON j.job_id=d.job_id
                          WHERE j.artifact_id=a.artifact_id
                            AND ((d.cancel_requested_at IS NOT NULL AND d.state='unconfirmed'
                                AND EXISTS (SELECT 1 FROM push_device_fences f
                                    WHERE f.device_id=d.device_id AND f.blocking_job_id=d.job_id
                                      AND f.blocking_attempt=d.attempt)) OR d.state IN (
                                'queued','waiting_transfer','dispatching','downloading',
                                'validating','applying','reconciling'
                            ))
                      )
                    """,
                    (retry_window_ms, observed),
                ).fetchall()
                for row in rows:
                    path = root / row["storage_name"]
                    if path.resolve().parent != root:
                        continue
                    retryable_jobs = []
                    for job in conn.execute(
                        "SELECT job_id FROM push_jobs WHERE artifact_id=?", (row["artifact_id"],),
                    ).fetchall():
                        snapshot = self._snapshot(conn, job["job_id"])
                        if any(device["retryable"] for device in snapshot["devices"].values()):
                            retryable_jobs.append(job["job_id"])
                    conn.execute(
                        "UPDATE push_artifacts SET retention_state='deleted' WHERE artifact_id=?",
                        (row["artifact_id"],),
                    )
                    for job_id in retryable_jobs:
                        self._increment_revision(conn, job_id, observed)
                        self._pending_retry_jobs.add(job_id)
                    tombstoned.append((row["artifact_id"], path))
                self._commit(conn)
                return tombstoned
            except BaseException:
                self._rollback(conn)
                raise

        removed: list[str] = []
        for artifact_id, path in self._call_sync(op):
            if path.parent != root:
                continue
            try:
                if path.is_dir():
                    shutil.rmtree(path)
                else:
                    path.unlink()
            except FileNotFoundError:
                continue
            except OSError:
                logger.warning(
                    "Could not remove expired Push artifact bytes %s", path, exc_info=True
                )
                continue
            removed.append(artifact_id)
        return removed

    async def _simple_job_transition(
        self,
        job_id: str,
        expected: JobState,
        target: JobState,
        *,
        extra: Mapping[str, Any] | None = None,
    ) -> dict[str, Any]:
        extra = dict(extra or {})

        def op(conn: sqlite3.Connection) -> dict[str, Any]:
            self._begin(conn)
            try:
                row = conn.execute("SELECT state FROM push_jobs WHERE job_id=?", (job_id,)).fetchone()
                if row is None:
                    raise StoreNotFound(job_id)
                current = JobState(row["state"])
                if current is not expected:
                    raise StoreConflict(f"job is {current.value}, expected {expected.value}")
                validate_job_transition(current, target)
                timestamp = now_ms()
                assignments = ["state=?", "revision=revision+1", "updated_at=?"]
                values: list[Any] = [target.value, timestamp]
                for key, value in extra.items():
                    assignments.append(f"{key}=?")
                    values.append(value)
                values.append(job_id)
                conn.execute(
                    f"UPDATE push_jobs SET {', '.join(assignments)} WHERE job_id=?", values
                )
                snapshot = self._snapshot(conn, job_id)
                self._commit(conn)
                return snapshot
            except BaseException:
                self._rollback(conn)
                raise

        return await self._call(op)
