"""aiohttp integration for the durable Push/Sync job model (Issue #91).

The repository's established server remains the adapter for unrelated commands.
This module confines Push/Sync interception to explicit protocol messages while
leaving unrelated device commands on the established server path.
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import os
import re
import unicodedata
import uuid
from collections.abc import Callable, Iterator, MutableMapping
from functools import partial
from pathlib import Path
from typing import Any, BinaryIO

from aiohttp import WSCloseCode, WSMsgType, web as aiohttp_web

from . import push_artifacts
from .device_policy import (
    CommandNotAllowedError,
    PROVISIONAL_POWER_COMMANDS,
    command_allowed,
)
from .file_transfer import stream_file
from .push_job_manager import PushJobManager
from .push_job_store import (
    PushJobStore,
    StoreConflict,
    StoreNotFound,
    UploadDeadlineExpired,
    now_ms,
)
from .push_jobs import (
    PUSH_JOB_CAPABILITIES,
    CAP_PUSH_JOB_ID_V1,
    CAP_PUSH_MANIFEST_V1,
    DeviceState,
    JobState,
    ProtocolMode,
    ProgressEvent,
    PushJobError,
    canonicalize_create_request,
    parse_capabilities,
)
from .push_scheduler import LiveSession, PushScheduler
from .server import RegistrationFollowup, parse_push_state_reset, parse_push_state_status
from .transfer_registry import TransferKey, TransferRegistry
from .push_transfer_leases import PushTransferLeases

log = logging.getLogger("stylymdm.push")

_INSTALLED = False
_ORIGINAL_CREATE_APP: Any = None
_RUNTIME_BY_DATA_DIR: dict[Path, "PushRuntime"] = {}
_BACKGROUND_LOOP_RETRY_DELAY = 1.0
_RECONCILIATION_POLL_INTERVAL = 1.0
MANIFEST_PROTOCOL_MAX_ENTRIES = 100_000
MANIFEST_PROTOCOL_MAX_PATH_BYTES = 4096
MANIFEST_PROTOCOL_MAX_PATH_SEGMENTS = 128
# Android shared storage cannot store a longer file or folder name.
MANIFEST_PROTOCOL_MAX_NAME_BYTES = 255


class _ManifestPathError(PushJobError):
    """A definitive manifest rejection, even if detected before upload completes."""


class _ManifestUploadPaths:
    """Validate file and directory names as multipart headers arrive."""

    def __init__(self) -> None:
        self.files: dict[tuple[str, ...], str] = {}
        self.directories: dict[tuple[str, ...], str] = {}

    def add(self, path: str) -> None:
        # Reject paths that cannot fit even if the selected folder is stripped.
        self.check_length(path.split("/", 1)[-1])
        parts = path.split("/")
        key = tuple(unicodedata.normalize("NFC", part).casefold() for part in parts)
        previous = self.files.get(key)
        if previous == path:
            raise PushJobError(f"duplicate uploaded path: {path}")
        if previous is not None:
            raise _ManifestPathError(
                f"manifest paths alias on a case-insensitive destination: {previous}, {path}"
            )
        if key in self.directories:
            raise _ManifestPathError(f"manifest file path conflicts with a directory: {path}")
        for depth in range(1, len(key)):
            parent = key[:depth]
            if parent in self.files:
                raise _ManifestPathError(f"manifest file path conflicts with a directory: {path}")
            # Earlier iterations already checked the spelling of each ancestor.
            spelling = parts[depth - 1]
            if self.directories.setdefault(parent, spelling) != spelling:
                raise _ManifestPathError(f"manifest contains case or Unicode aliases for directory: {path}")
        self.files[key] = path

    @staticmethod
    def check_length(path: str) -> None:
        if (
            len(path.encode("utf-8")) > MANIFEST_PROTOCOL_MAX_PATH_BYTES
            or path.count("/") >= MANIFEST_PROTOCOL_MAX_PATH_SEGMENTS
        ):
            raise _ManifestPathError(f"manifest path exceeds protocol limits: {path}")
        for name in path.split("/"):
            if len(name.encode("utf-8")) > MANIFEST_PROTOCOL_MAX_NAME_BYTES:
                raise _ManifestPathError(
                    f"file or folder name is longer than {MANIFEST_PROTOCOL_MAX_NAME_BYTES} "
                    f"UTF-8 bytes: {name}"
                )


def _store_chunk(blob: BinaryIO, digest: Any, chunk: bytes) -> None:
    blob.write(chunk)
    digest.update(chunk)


def _env_seconds(name: str, default: float) -> float:
    value = float(os.environ.get(name, str(default)))
    return max(0.05, value)


def _env_positive_int(name: str, default: int, *, max_value: int | None = None) -> int:
    value = int(os.environ.get(name, str(default)))
    if value <= 0:
        raise ValueError(f"{name} must be a positive integer")
    if max_value is not None and value > max_value:
        raise ValueError(f"{name} must be <= {max_value}")
    return value


def _uuid_v4_or_none(value: Any) -> str | None:
    if not isinstance(value, str):
        return None
    try:
        parsed = uuid.UUID(value)
    except ValueError:
        return None
    return str(parsed) if parsed.version == 4 else None


def _operator_action_context(payload: dict[str, Any]) -> dict[str, Any]:
    """Correlate expected and unexpected operator-action responses."""
    message_type = payload.get("type")
    if message_type not in ("CANCEL_PUSH_JOB", "PUSH_FILES", "RETRY_PUSH_DEVICES"):
        return {}
    context = {"action": message_type, "job_id": payload.get("job_id")}
    if isinstance(payload.get("request_id"), str):
        context["request_id"] = payload["request_id"]
    if isinstance(payload.get("client_request_id"), str):
        context["client_request_id"] = payload["client_request_id"]
    if "target_devices" in payload:
        context["target_devices"] = payload["target_devices"]
    return context


class _InstallTransferAdapter(MutableMapping[tuple[str, str], asyncio.Future[str]]):
    """Install-only tuple view of the shared transfer registry.

    The registry owns every waiter; this view keeps no second key inventory and
    cannot expose or release a Push transfer when an install disconnects.
    """

    def __init__(self, registry: TransferRegistry) -> None:
        self.registry = registry

    def _key(self, key: tuple[str, str]) -> TransferKey:
        device_id, task = key
        if task != "install":
            raise KeyError(key)
        return TransferKey("install", device_id)

    def __getitem__(self, key: tuple[str, str]) -> asyncio.Future[str]:
        future = self.registry.get(self._key(key))
        if future is None:
            raise KeyError(key)
        return future

    def __setitem__(self, key: tuple[str, str], value: asyncio.Future[str]) -> None:
        typed = self._key(key)
        current = self.registry.get(typed)
        if current is not None:
            self.registry.remove_if_same(typed, current)
        self.registry.register(typed, value)

    def __delitem__(self, key: tuple[str, str]) -> None:
        typed = self._key(key)
        future = self.registry.get(typed)
        if future is None:
            raise KeyError(key)
        self.registry.remove_if_same(typed, future)

    def __iter__(self) -> Iterator[tuple[str, str]]:
        for key in self.registry:
            if key.kind == "install":
                yield key.device_id, "install"

    def __len__(self) -> int:
        return sum(1 for _ in self)


class RuntimeWebSocketResponse(aiohttp_web.WebSocketResponse):
    """Consumes only Push-v1 frames before the legacy handler sees them."""

    def __init__(self, *args: Any, **kwargs: Any) -> None:
        super().__init__(*args, **kwargs)
        self._push_send_lock = asyncio.Lock()
        self._push_runtime: PushRuntime | None = None
        self._push_path = ""
        self._push_http_base = ""
        self._push_device_id: str | None = None
        self._push_pending_registration: dict[str, Any] | None = None
        self._push_disconnect_notified = False
        self._push_admin_snapshot_sent = False

    async def send_str(self, data: str, compress: int | None = None) -> None:
        await self.send_current_text(lambda: data, compress=compress)

    async def send_current_text(self, resolve: Callable[[], str | None], *, compress: int | None = None) -> bool:
        """Resolve and authorize the message at the serialized socket write."""
        async with self._push_send_lock:
            data = resolve()
            if data is None:
                return False
            if self._push_path == "/ws/device" and self._push_runtime is not None:
                payload = json.loads(data)
                message_type = payload.get("type", "")
                server = self._push_runtime.legacy
                provisional = server.provisional_connections.get(self)
                if provisional is not None:
                    if message_type in {"REGISTERED", "REGISTERED_PROVISIONAL", "ERROR"}:
                        pass
                    elif (
                        message_type not in PROVISIONAL_POWER_COMMANDS
                        or payload.get("connection_id") != provisional.get("connection_id")
                        or not command_allowed(provisional, message_type)
                    ):
                        raise CommandNotAllowedError(
                            "Provisional connection is not ready for this command"
                        )
                elif message_type not in {
                    "REGISTERED", "REGISTERED_PROVISIONAL", "ERROR",
                }:
                    entry = server.devices.get(self._push_device_id)
                    session = self._push_runtime.sessions.get(self._push_device_id)
                    if (
                        entry is None
                        or entry.get("ws") is not self
                        or session is None
                        or session.ws is not self
                        or payload.get("connection_id") is not None
                        or not command_allowed(entry, message_type)
                    ):
                        raise CommandNotAllowedError(
                            "Device is not ready or command is not allowed"
                        )
            await super().send_str(data, compress=compress)
            return True

    async def prepare(self, request: aiohttp_web.Request) -> Any:
        result = await super().prepare(request)
        self._push_path = request.path
        scheme = "https" if request.secure else "http"
        self._push_http_base = f"{scheme}://{request.host}"
        if request.path in {"/ws/device", "/ws/admin"}:
            self._push_runtime = runtime_for_current_server()
        return result

    async def __anext__(self) -> Any:
        if (
            self._push_path == "/ws/admin"
            and not self._push_admin_snapshot_sent
            and self._push_runtime is not None
        ):
            # The established admin handler sends server/APK/device/group state after
            # prepare() and before entering its receive loop. The first __anext__ call
            # is therefore the deterministic boundary immediately after those frames.
            self._push_admin_snapshot_sent = True
            await self._push_runtime.send_initial_snapshot(self)
        while True:
            message = await super().__anext__()
            if message.type is not WSMsgType.TEXT or self._push_runtime is None:
                return message
            try:
                payload = json.loads(message.data)
            except (TypeError, json.JSONDecodeError):
                return message
            if not isinstance(payload, dict):
                return message
            if self._push_path == "/ws/device":
                if payload.get("type") == "REGISTER":
                    return message
                if await self._push_runtime.handle_device_message(
                    self, self._push_device_id, payload
                ):
                    continue
            elif self._push_path == "/ws/admin":
                try:
                    handled = await self._push_runtime.handle_admin_message(self, payload)
                except (ConnectionError, asyncio.TimeoutError):
                    raise
                except Exception:
                    # A failed operator action (for example a SQLite error) must not
                    # close the whole admin connection.
                    log.exception("Push admin action %s failed", payload.get("type"))
                    context = _operator_action_context(payload)
                    await self._push_runtime.admin_send(self, {
                        "type": "ERROR",
                        "message": (
                            f"{payload.get('type')} could not be confirmed; changes may "
                            "already be recorded. Refresh job state before retrying."
                            if context else f"{payload.get('type')} failed on the server"
                        ),
                        **context,
                    })
                    continue
                if handled:
                    continue
            return message

    async def register_canonical_owner(
        self,
        device_id: str,
        payload: dict[str, Any],
        *,
        idempotent: bool,
    ) -> RegistrationFollowup | None:
        if self._push_runtime is None:
            await self.send_str(json.dumps({"type": "REGISTERED"}))
            return
        if idempotent:
            return await self._push_runtime.refresh_registration(self, device_id, payload)
        self._push_device_id = device_id
        self._push_runtime.note_registration_candidate(self, device_id)
        return await self._push_runtime.register_device(
            self,
            payload,
            self._push_http_base,
            established_device_id=device_id,
        )

    async def notify_canonical_disconnect(self) -> None:
        """Settle ownership even when peer EOF bypasses WebSocket close()."""
        if (
            not self._push_disconnect_notified
            and self._push_runtime is not None
            and self._push_path == "/ws/device"
        ):
            self._push_disconnect_notified = True
            await self._push_runtime.disconnect_device(self._push_device_id, self)

    async def close(self, *args: Any, **kwargs: Any) -> bool:
        try:
            await self.notify_canonical_disconnect()
        finally:
            # Transport cleanup must not depend on durable business-state cleanup.
            result = await super().close(*args, **kwargs)
        return result


class PushRuntime:
    def __init__(self, legacy_server: Any, data_dir: Path) -> None:
        self.legacy = legacy_server
        self.data_dir = data_dir
        # Opening the store can upgrade an existing database irreversibly.
        self.manifest_max_bytes = _env_positive_int(
            "MDM_PUSH_MANIFEST_MAX_BYTES",
            legacy_server.MAX_BUNDLE_SIZE,
            max_value=(1 << 63) - 1,
        )
        self.manifest_max_entries = _env_positive_int(
            "MDM_PUSH_MANIFEST_MAX_ENTRIES",
            legacy_server.MAX_BUNDLE_ENTRIES,
            max_value=MANIFEST_PROTOCOL_MAX_ENTRIES,
        )
        self.store = PushJobStore(data_dir / "push_jobs.sqlite3")
        self.manager = PushJobManager(self.store)
        self.artifacts = push_artifacts.ArtifactStore(data_dir)
        self.leases = PushTransferLeases()
        self.transfers = TransferRegistry(self.leases.revoke_now)
        self.install_transfers = _InstallTransferAdapter(self.transfers)
        self.sessions: dict[str, LiveSession] = {}
        self.device_locks: dict[str, asyncio.Lock] = {}
        self.registration_candidates: dict[str, RuntimeWebSocketResponse] = {}
        self.pending_disconnects: set[str] = set()
        self.disconnect_recovery_tasks: dict[str, asyncio.Task[None]] = {}
        self.scheduler: PushScheduler | None = None
        self.housekeeping_task: asyncio.Task[None] | None = None
        self.artifact_gc_task: asyncio.Task[None] | None = None
        self.created_deadline_task: asyncio.Task[None] | None = None
        self.created_deadline_wake = asyncio.Event()
        self.publication_task: asyncio.Task[None] | None = None
        self.publication_wake = asyncio.Event()
        self.pending_publications: dict[str, dict[str, Any]] = {}
        self.pending_reconciliation_state: dict[str, Any] | None = None
        self.publication_revisions: dict[str, int] = {}
        self.publication_stopping = False
        self.background_tasks: set[asyncio.Task[Any]] = set()
        self.artifact_retry_window = _env_seconds(
            "MDM_PUSH_ARTIFACT_RETRY_WINDOW", 7 * 24 * 60 * 60
        )
        self.artifact_gc_interval = _env_seconds(
            "MDM_PUSH_ARTIFACT_GC_INTERVAL", 60
        )
        self.startup_snapshots, self.startup_cleanup = self.store.recover_startup_sync(
            accept_reconciliation_timeout_ms=int(
                _env_seconds("MDM_PUSH_ACCEPT_RECONCILIATION_TIMEOUT", 60) * 1000
            ),
            reconciliation_timeout_ms=int(
                _env_seconds("MDM_PUSH_RECONCILIATION_TIMEOUT", 1800) * 1000
            ),
        )
        self.startup_snapshots.extend(
            self.manager.reconcile_missing_artifacts_sync(self.artifacts.artifact_root)
        )
        self.startup_orphan_artifacts = self.manager.orphan_artifacts_sync(
            self.artifacts.artifact_root
        )

        self.create_timeout = _env_seconds("MDM_PUSH_CREATE_TIMEOUT", 600)
        self.send_timeout = _env_seconds("MDM_PUSH_COMMAND_SEND_TIMEOUT", 5)
        self.admin_send_timeout = legacy_server.ADMIN_SEND_TIMEOUT
        self.accept_timeout = _env_seconds("MDM_PUSH_COMMAND_ACCEPT_TIMEOUT", 15)
        self.accept_reconciliation_timeout = _env_seconds(
            "MDM_PUSH_ACCEPT_RECONCILIATION_TIMEOUT", 60
        )
        self.reconciliation_timeout = _env_seconds(
            "MDM_PUSH_RECONCILIATION_TIMEOUT", 1800
        )
        self.recent_limit = max(0, int(os.environ.get("MDM_PUSH_RECENT_JOB_LIMIT", "100")))
        self.recent_days = max(0, int(os.environ.get("MDM_PUSH_RECENT_JOB_DAYS", "30")))

    def _device_lock(self, device_id: str) -> asyncio.Lock:
        return self.device_locks.setdefault(device_id, asyncio.Lock())

    def _legacy_owns_device(
        self, device_id: str, ws: RuntimeWebSocketResponse
    ) -> bool:
        entry = self.legacy.devices.get(device_id)
        return isinstance(entry, dict) and entry.get("ws") is ws

    def note_registration_candidate(
        self, ws: RuntimeWebSocketResponse, device_id: str
    ) -> None:
        """Record the newest REGISTER without delaying the established handler."""

        self.registration_candidates[device_id] = ws

    def _dispatch_sessions(self) -> dict[str, LiveSession]:
        """Expose only sessions that still own the established device connection."""

        return {
            device_id: session
            for device_id, session in self.sessions.items()
            if (
                self.registration_candidates.get(device_id) in {None, session.ws}
                and self._legacy_owns_device(device_id, session.ws)
                and command_allowed(self.legacy.devices[device_id])
            )
        }

    async def on_startup(self, _app: aiohttp_web.Application) -> None:
        self.publication_stopping = False
        loop = asyncio.get_running_loop()
        self.store.retry_publication_notify = lambda: loop.call_soon_threadsafe(self.publication_wake.set)
        self.publication_task = asyncio.create_task(
            self._publication_loop(), name="push-job-publication"
        )
        # Recovery may already have committed dependent Retry revisions.
        self.publication_wake.set()
        for job_id in self.startup_cleanup:
            await asyncio.to_thread(self.artifacts.cleanup_work_best_effort, job_id)
        self.startup_cleanup.clear()
        for storage_name in self.startup_orphan_artifacts:
            try:
                await asyncio.to_thread(self.artifacts.remove_artifact, self.artifacts.artifact_root, storage_name)
            except (OSError, ValueError):
                log.exception("Could not remove orphan Push artifact %s", storage_name)
        self.startup_orphan_artifacts.clear()
        await asyncio.to_thread(
            self.manager.gc_artifacts_sync,
            self.artifacts.artifact_root,
            retry_window_ms=int(self.artifact_retry_window * 1000),
        )
        self.scheduler = PushScheduler(
            manager=self.manager,
            transfer_registry=self.transfers,
            transfer_slots=self.legacy.transfer_slots,
            sessions=self._dispatch_sessions,
            publish=self.publish,
            send_timeout=self.send_timeout,
            accept_timeout=self.accept_timeout,
            accept_reconciliation_timeout=self.accept_reconciliation_timeout,
            reconciliation_timeout=self.reconciliation_timeout,
            leases=self.leases,
            reconciliation_changed=self._reconciliation_changed,
        )
        self.scheduler.start()
        self.housekeeping_task = asyncio.create_task(
            self._reconciliation_housekeeping(), name="push-reconciliation-housekeeping"
        )
        self.artifact_gc_task = asyncio.create_task(
            self._artifact_gc_loop(), name="push-artifact-gc",
        )
        self.arm_created_deadline()

    async def on_cleanup(self, _app: aiohttp_web.Application) -> None:
        if self.created_deadline_task is not None:
            self.created_deadline_task.cancel()
        if self.housekeeping_task is not None:
            self.housekeeping_task.cancel()
        if self.artifact_gc_task is not None:
            self.artifact_gc_task.cancel()
        recovery_tasks = tuple(self.disconnect_recovery_tasks.values())
        for task in recovery_tasks:
            task.cancel()
        await asyncio.gather(
            *(
                task
                for task in (self.created_deadline_task, self.housekeeping_task, self.artifact_gc_task, *recovery_tasks)
                if task is not None
            ),
            return_exceptions=True,
        )
        if self.scheduler is not None:
            await self.scheduler.stop()
        # The publication loop drains the DB worker before it stops, including
        # commits whose original request was cancelled after submission.
        self.publication_stopping = True
        self.publication_wake.set()
        if self.publication_task is not None:
            await asyncio.gather(self.publication_task, return_exceptions=True)
            self.publication_task = None
        self.store.retry_publication_notify = None
        for device_id in tuple(self.sessions):
            self.transfers.release_all_for_device(device_id, "shutdown")
        self.sessions.clear()
        self.registration_candidates.clear()
        self.store.close()
        _RUNTIME_BY_DATA_DIR.pop(self.data_dir.resolve(), None)

    async def send_initial_snapshot(self, ws: RuntimeWebSocketResponse) -> None:
        try:
            cutoff = now_ms() - self.recent_days * 86_400_000
            snapshots = await self.manager.list_snapshots(self.recent_limit, cutoff)
            await self.admin_send(ws, {
                "type": "PUSH_JOBS_SNAPSHOT", "jobs": snapshots,
                "reconciliation": self.scheduler.reconciliation_snapshot() if self.scheduler else None,
            })
        except Exception as snapshot_error:
            log.exception("Could not send initial Push job snapshot")
            try:
                await asyncio.wait_for(
                    ws.close(
                        code=WSCloseCode.GOING_AWAY,
                        message=b"initial Push snapshot failed",
                        drain=False,
                    ),
                    self.admin_send_timeout,
                )
            except Exception:
                log.exception("Could not close admin after initial Push snapshot failure")
                raise snapshot_error

    async def admin_send(
        self, ws: RuntimeWebSocketResponse, payload: dict[str, Any]
    ) -> None:
        """Send one admin message, raising when it cannot be sent in time."""
        await asyncio.wait_for(
            ws.send_str(json.dumps(payload, separators=(",", ":"))),
            self.admin_send_timeout,
        )

    async def _close_failed_admin_socket(
        self, ws: RuntimeWebSocketResponse, message: bytes
    ) -> None:
        connections = getattr(self.legacy, "admin_connections", None)
        if connections is not None:
            connections.discard(ws)
        locks = getattr(self.legacy, "_admin_send_locks", None)
        if locks is not None:
            locks.pop(ws, None)
        try:
            await asyncio.wait_for(
                ws.close(
                    code=WSCloseCode.GOING_AWAY,
                    message=message,
                    drain=False,
                ),
                self.admin_send_timeout,
            )
        except Exception:
            log.warning("Could not close failed admin WebSocket", exc_info=True)

    async def create_job_handler(self, request: aiohttp_web.Request) -> aiohttp_web.Response:
        try:
            body = await request.json()
            if not isinstance(body, dict):
                raise PushJobError("request body must be a JSON object")
            canonical = canonicalize_create_request(body)
            existing = await self.manager.find_idempotent_job(
                canonical.client_request_id, canonical.fingerprint
            )
            if existing is not None:
                return aiohttp_web.json_response(
                    self._create_response(existing), status=200
                )

            if canonical.source.declared_file_count > self.manifest_max_entries:
                raise PushJobError(
                    f"selected {canonical.source.declared_file_count:,} files exceed "
                    f"configured server limit of {self.manifest_max_entries:,} files"
                )
            if canonical.source.declared_total_bytes > self.manifest_max_bytes:
                raise PushJobError(
                    f"selected content size {canonical.source.declared_total_bytes:,} bytes exceeds "
                    f"configured server limit of {self.manifest_max_bytes:,} bytes"
                )

            protocols: dict[str, tuple[ProtocolMode, set[str]]] = {}
            dispatch_sessions = self._dispatch_sessions()
            for device_id in canonical.target_devices:
                record = self.legacy.device_registry.get(device_id)
                if record and record.get("retired") is True:
                    raise PushJobError(f"target device is retired: {device_id}")
                entry = self.legacy.devices.get(device_id)
                if (entry or record or {}).get("identity_kind") == "legacy":
                    raise PushJobError(f"legacy device only supports APK installation/update: {device_id}")
                session = dispatch_sessions.get(device_id)
                if session is None:
                    raise PushJobError(f"target device is not online: {device_id}")
                # Every Push job is resumable; an older APK must self-update first.
                missing = sorted(PUSH_JOB_CAPABILITIES - session.capabilities)
                if missing and (entry or {}).get("push_state_status") == "unavailable":
                    # The client withholds its Push capabilities while its durable
                    # state cannot be read or saved; say so instead of blaming its APK.
                    raise PushJobError(
                        "target device cannot store Push state right now "
                        f"(free device storage and reboot it if this persists): {device_id}"
                    )
                if missing:
                    if CAP_PUSH_MANIFEST_V1 in missing:
                        device_label = (
                            (entry or {}).get("label")
                            or (record or {}).get("label")
                            or device_id
                        )
                        raise PushJobError(
                            f"Update the MDM client on {device_label}, then try Push/Sync again."
                        )
                    raise PushJobError(
                        f"target does not support {', '.join(missing)}: {device_id}"
                    )
                protocols[device_id] = (
                    ProtocolMode.JOB_V1,
                    set(session.capabilities),
                )
            created, snapshot = await self.store.create_job(
                canonical, protocols, int(self.create_timeout * 1000)
            )
            if created:
                await self.publish(snapshot)
                self.arm_created_deadline()
            return aiohttp_web.json_response(
                self._create_response(snapshot), status=201 if created else 200
            )
        except StoreConflict as exc:
            return aiohttp_web.json_response({"error": str(exc)}, status=409)
        except (PushJobError, ValueError) as exc:
            return aiohttp_web.json_response({"error": str(exc)}, status=422)
        except Exception as exc:
            log.exception("Push job creation failed")
            return aiohttp_web.json_response({"error": str(exc)}, status=500)

    @staticmethod
    def _create_response(snapshot: dict[str, Any]) -> dict[str, Any]:
        return {
            "job_id": snapshot["job_id"],
            "revision": snapshot["revision"],
            "state": snapshot["state"],
            "create_expires_at": snapshot["create_expires_at"],
            "upload_url": f"/api/push-jobs/{snapshot['job_id']}/upload",
            "targets": [
                {
                    "device_id": device_id,
                    "protocol_mode": device["protocol_mode"],
                }
                for device_id, device in snapshot["devices"].items()
            ],
        }

    async def upload_handler(self, request: aiohttp_web.Request) -> aiohttp_web.Response:
        job_id = request.match_info["job_id"]
        upload_received = False
        try:
            snapshot = await self.store.start_upload(job_id)
            await self.publish(snapshot)
            self.arm_created_deadline()
            reader = await request.multipart()
            work_dir = await asyncio.to_thread(self.artifacts.work_dir, job_id)
            blob_path = work_dir / "artifact.part"
            paths = _ManifestUploadPaths()
            uploaded_files: list[dict[str, Any]] = []
            actual_bytes = 0
            with blob_path.open("xb") as blob:
                while True:
                    part = await reader.next()
                    if part is None:
                        break
                    if part.name != "files":
                        while await part.read_chunk():
                            pass
                        continue
                    relative = self.legacy.sanitize_relpath(part.filename)
                    if relative is None:
                        raise PushJobError(f"unsafe uploaded path: {part.filename!r}")
                    if self.legacy.is_os_metadata(relative):
                        while await part.read_chunk():
                            pass
                        continue
                    paths.add(relative)
                    file_count = len(uploaded_files) + 1
                    if file_count > self.manifest_max_entries:
                        raise PushJobError(
                            f"received {file_count:,} files, exceeding configured server limit "
                            f"of {self.manifest_max_entries:,} files"
                        )
                    digest = hashlib.sha256()
                    file_size = 0
                    while True:
                        chunk = await part.read_chunk(size=1024 * 1024)
                        if not chunk:
                            break
                        actual_bytes += len(chunk)
                        file_size += len(chunk)
                        if actual_bytes > self.manifest_max_bytes:
                            raise PushJobError(
                                f"received {actual_bytes:,} bytes, exceeding configured server limit "
                                f"of {self.manifest_max_bytes:,} bytes"
                            )
                        await asyncio.to_thread(_store_chunk, blob, digest, chunk)
                    uploaded_files.append({
                        "path": relative,
                        "size": file_size,
                        "sha256": digest.hexdigest(),
                    })
                await asyncio.to_thread(blob.flush)
            upload_received = True
            if not uploaded_files:
                raise PushJobError("upload contains no content files")

            artifact = await asyncio.to_thread(
                self._publish_manifest_upload,
                job_id,
                blob_path,
                snapshot["source_label"],
                uploaded_files,
                actual_bytes,
            )
            ready = await self.store.publish_artifact(job_id, artifact)
            await self.publish(ready)
            await asyncio.to_thread(self.artifacts.cleanup_work_best_effort, job_id)
            return aiohttp_web.json_response(ready)
        except asyncio.CancelledError:
            await self._record_upload_failure(
                job_id,
                JobState.INTERRUPTED,
                "upload_interrupted",
                "Upload request was cancelled before immutable publication",
            )
            await asyncio.to_thread(self.artifacts.cleanup_work_best_effort, job_id)
            raise
        except StoreNotFound:
            raise aiohttp_web.HTTPNotFound()
        except UploadDeadlineExpired as exc:
            # The Store already committed created -> interrupted. Publish that exact
            # revision instead of returning 409 while admins remain on `created`.
            await self.publish(exc.snapshot)
            await asyncio.to_thread(
                self.artifacts.cleanup_work_best_effort, job_id
            )
            self.arm_created_deadline()
            if self.scheduler is not None:
                self.scheduler.wake()
            return aiohttp_web.json_response({"error": str(exc)}, status=409)
        except StoreConflict as exc:
            return aiohttp_web.json_response({"error": str(exc)}, status=409)
        except BaseException as exc:
            failed = upload_received or isinstance(exc, _ManifestPathError)
            state = JobState.FAILED if failed else JobState.INTERRUPTED
            code = "publication_failed" if failed else "upload_interrupted"
            await self._record_upload_failure(job_id, state, code, str(exc))
            await asyncio.to_thread(self.artifacts.cleanup_work_best_effort, job_id)
            status = 422 if isinstance(exc, (PushJobError, ValueError)) else 500
            return aiohttp_web.json_response({"error": str(exc)}, status=status)

    def _publish_manifest_upload(
        self,
        job_id: str,
        blob_path: Path,
        source_label: str,
        files: list[dict[str, Any]],
        total_bytes: int,
    ) -> dict[str, object]:
        _, stripped = self.legacy.strip_common_root(
            [item["path"] for item in files]
        )
        for item, path in zip(files, stripped, strict=True):
            _ManifestUploadPaths.check_length(path)
            item["path"] = path
        manifest = json.dumps(
            {"version": 1, "files": files},
            ensure_ascii=False,
            separators=(",", ":"),
        ).encode("utf-8")
        if len(manifest) > push_artifacts.MANIFEST_PROTOCOL_MAX_METADATA_BYTES:
            raise PushJobError(
                f"manifest metadata size {len(manifest):,} bytes exceeds the protocol "
                f"limit of {push_artifacts.MANIFEST_PROTOCOL_MAX_METADATA_BYTES:,} bytes"
            )
        safe = re.sub(r"[^A-Za-z0-9._-]", "_", source_label).strip("._-") or "bundle"
        display_filename = safe if safe.lower().endswith(".bin") else f"{safe}.bin"
        return self.artifacts.publish_manifest_stream(
            job_id, blob_path, manifest, display_filename, len(files), total_bytes
        )

    async def _record_upload_failure(
        self, job_id: str, state: JobState, code: str, detail: str
    ) -> None:
        try:
            snapshot = await self.store.fail_pre_dispatch(
                job_id, state, code, detail[:2000]
            )
            await self.publish(snapshot)
        except (StoreConflict, StoreNotFound):
            pass
        finally:
            self.arm_created_deadline()
            if self.scheduler is not None:
                self.scheduler.wake()

    async def artifact_handler(self, request: aiohttp_web.Request) -> aiohttp_web.StreamResponse:
        return await self._artifact_request(request, manifest=False)

    async def manifest_handler(self, request: aiohttp_web.Request) -> aiohttp_web.StreamResponse:
        return await self._artifact_request(request, manifest=True)

    async def _artifact_request(
        self, request: aiohttp_web.Request, *, manifest: bool
    ) -> aiohttp_web.StreamResponse:
        token = request.query.get("lease")
        artifact_id = request.match_info["artifact_id"]
        if request.method == "HEAD":
            if not isinstance(token, str) or not self.leases.valid(
                artifact_id, token
            ):
                raise aiohttp_web.HTTPConflict(headers={
                    "X-Push-Lease-Status": "revoked", "Cache-Control": "no-store",
                })
            return await self._serve_artifact(request, token, manifest=manifest)
        task = asyncio.current_task()
        claim = (
            await self.leases.claim(
                request.match_info["artifact_id"], token, task, request.transport
            )
            if isinstance(token, str) and task is not None
            else "revoked"
        )
        if claim != "claimed":
            raise aiohttp_web.HTTPConflict(
                headers={
                    "X-Push-Lease-Status": "revoked",
                    "Cache-Control": "no-store",
                }
            )
        try:
            return await self._serve_artifact(request, token, manifest=manifest)
        finally:
            self.leases.unclaim(token, task)

    async def _serve_artifact(
        self, request: aiohttp_web.Request, token: str, *, manifest: bool = False
    ) -> aiohttp_web.StreamResponse:
        record = await self.store.artifact_record(request.match_info["artifact_id"])
        if record is None or record.get("retention_state") == "deleted":
            raise aiohttp_web.HTTPNotFound()
        if manifest:
            return await self._serve_manifest(request, token, record)
        total = int(record["byte_size"])
        try:
            path = self.artifacts.path_for_record(record)
            # Truncated or replaced bytes would yield a body shorter than its declared
            # Content-Length, leaving the client waiting until its idle timeout.
            available = await asyncio.to_thread(push_artifacts.is_file_of_size, path, total)
        except ValueError:
            raise aiohttp_web.HTTPNotFound()
        except OSError as error:
            raise self._artifact_read_failed(record, error)
        if not available:
            log.error("Push artifact bytes are missing or have the wrong size: %s", path)
            raise aiohttp_web.HTTPNotFound()
        return await stream_file(
            request,
            path,
            total,
            record["sha256"],
            cache_control="no-store",
            content_type=(
                "application/octet-stream"
                if record.get("artifact_format") == CAP_PUSH_MANIFEST_V1
                else "application/zip"
            ),
            on_progress=lambda byte_count: self.leases.progress(token, byte_count),
        )

    @staticmethod
    def _artifact_read_failed(record: dict[str, Any], error: OSError) -> aiohttp_web.HTTPException:
        """Ask the device to retry: 404 would end its job and discard staged files."""
        log.error("Could not read Push artifact %s: %s", record["artifact_id"], error)
        return aiohttp_web.HTTPServiceUnavailable(headers={"Cache-Control": "no-store"})

    async def _serve_manifest(
        self, request: aiohttp_web.Request, token: str, record: dict[str, Any]
    ) -> aiohttp_web.StreamResponse:
        try:
            path = self.artifacts.manifest_path_for_record(record)
            manifest = await asyncio.to_thread(
                push_artifacts.read_verified_manifest, path, record["sha256"]
            )
        except ValueError:
            raise aiohttp_web.HTTPNotFound()
        except OSError as error:
            raise self._artifact_read_failed(record, error)
        if manifest is None:
            raise aiohttp_web.HTTPNotFound()
        response = await stream_file(
            request,
            manifest,
            len(manifest),
            record["sha256"],
            cache_control="no-store",
            content_type="application/json; charset=utf-8",
        )
        if request.method == "GET" and response.status == 200:
            self.leases.manifest_ready(token)
        return response

    @staticmethod
    def _registered_capabilities(payload: dict[str, Any]) -> frozenset[str]:
        capabilities = parse_capabilities(payload.get("capabilities"))
        if (
            CAP_PUSH_JOB_ID_V1 in capabilities
            and _uuid_v4_or_none(payload.get("process_instance_id")) is None
        ):
            # Do not advertise safety guarantees the peer cannot fulfill.
            capabilities = frozenset(
                cap for cap in capabilities if cap != CAP_PUSH_JOB_ID_V1
            )
        return capabilities

    async def register_device(
        self,
        ws: RuntimeWebSocketResponse,
        payload: dict[str, Any],
        http_base: str,
        established_device_id: str | None = None,
    ) -> RegistrationFollowup | None:
        device_id = established_device_id or payload.get("device_id")
        if not isinstance(device_id, str) or not device_id:
            return
        capabilities = self._registered_capabilities(payload)
        process_instance_id = _uuid_v4_or_none(payload.get("process_instance_id"))
        push_state_status = parse_push_state_status(payload.get("push_state"))

        lock = self._device_lock(device_id)
        snapshots: list[dict[str, Any]] = []
        deferred_rejections: list[dict[str, Any]] = []
        session = LiveSession(
            device_id=device_id,
            session_id=str(uuid.uuid4()),
            ws=ws,
            capabilities=capabilities,
            process_instance_id=process_instance_id,
            owner_lock=lock,
            http_base=http_base,
            push_state_available=push_state_status != "unavailable",
        )
        try:
            async with lock:
                if (
                    self.registration_candidates.get(device_id) is not ws
                    or not self._legacy_owns_device(device_id, ws)
                ):
                    return

                previous = self.sessions.get(device_id)
                if previous is not None and previous.ws is not ws:
                    self.sessions.pop(device_id, None)
                    if self.scheduler is not None:
                        self.scheduler.forget_reconciliation(device_id)
                    self.pending_disconnects.add(device_id)
                # An old offline event must commit before a new session can own work.
                # The same lock protects the background retry, so it cannot later
                # withdraw authority granted by this new registration.
                if device_id in self.pending_disconnects:
                    try:
                        snapshots.extend(await self._settle_pending_disconnect(device_id))
                    except Exception:
                        self._start_disconnect_recovery(device_id)
                        raise

                # An unavailable durable store cannot authoritatively report absence:
                # the in-memory coordinator starts empty until it recovers the state on
                # its own. Keep canonical reconciliation and fences untouched until the
                # client registers (or refreshes) with available state.
                if session.push_state_available:
                    await self._adopt_registration_runtime(
                        session, payload, snapshots, deferred_rejections
                    )

                if (
                    self.registration_candidates.get(device_id) is not ws
                    or not self._legacy_owns_device(device_id, ws)
                ):
                    return
                self.sessions[device_id] = session
                try:
                    await asyncio.wait_for(
                        ws.send_str(
                            json.dumps(
                                {"type": "REGISTERED", "session_id": session.session_id},
                                separators=(",", ":"),
                            )
                        ),
                        self.send_timeout,
                    )
                except BaseException:
                    if self.sessions.get(device_id) is session:
                        self.sessions.pop(device_id, None)
                    raise
                if not self._legacy_owns_device(device_id, ws):
                    return
                self.legacy.devices[device_id]["registration_ready"] = True
                if self.registration_candidates.get(device_id) is ws:
                    self.registration_candidates.pop(device_id, None)

        finally:
            # SQLite changes committed above are published even when this socket
            # stopped owning the device or the acknowledgement failed afterwards.
            await self._publish_snapshots(snapshots)
        return partial(self._after_registration, session, payload, deferred_rejections)

    async def _adopt_registration_runtime(
        self,
        session: LiveSession,
        payload: dict[str, Any],
        snapshots: list[dict[str, Any]],
        deferred_rejections: list[dict[str, Any]] | None = None,
    ) -> None:
        """Apply an available client's runtime report before requesting reconciliation.

        The caller holds the device lock and has checked that durable Push state
        is available.
        """
        device_id = session.device_id
        runtime = payload.get("push_runtime")
        active_report = runtime.get("active") if isinstance(runtime, dict) else None
        if isinstance(active_report, dict):
            await self._adopt_active_report(
                device_id, session, active_report, snapshots, deferred_rejections
            )
            return
        # A missing process UUID on an offline-timeout fence is safe to
        # replace only when the new job-v1 process explicitly reports no
        # active execution. An active or malformed report must keep the
        # fence until exact reconciliation evidence settles it.
        if isinstance(runtime, dict) and "active" in runtime and active_report is None:
            snapshots.extend(
                await self.manager.clear_fence_on_process_replacement(
                    device_id,
                    session.process_instance_id,
                    CAP_PUSH_JOB_ID_V1 in session.capabilities,
                )
            )
            snapshots.extend(await self.manager.reconcile_missing_runtime(
                device_id,
                accept_timeout_ms=int(self.accept_reconciliation_timeout * 1000),
                reconciliation_timeout_ms=int(self.reconciliation_timeout * 1000),
            ))

    async def _after_registration(
        self,
        session: LiveSession,
        payload: dict[str, Any],
        deferred_rejections: list[dict[str, Any]] | None = None,
    ) -> None:
        device_id = session.device_id
        reset = parse_push_state_reset(payload.get("push_state"))
        if reset is not None:
            # The client deleted an unreadable state file and started empty. Its
            # unfinished work settles through normal reconciliation as absent.
            log.warning(
                "Device %s reset unreadable durable Push state (%s): %s",
                device_id, reset["reason"], reset["detail"],
            )
            # Admin browser backpressure must not delay device registration.
            message = json.dumps(
                {"type": "PUSH_STATE_RESET", "device_id": device_id, **reset},
                separators=(",", ":"),
            )
            self._spawn_background(
                self.legacy._broadcast_admin_message(message),
                name=f"push-state-reset-{device_id}",
            )
        if self._registered_session(session.ws, device_id) is not session:
            return
        if session.push_state_available:
            await self._flush_deferred_resume_rejections(
                session, deferred_rejections or []
            )
            await self._send_pending_cancellations(session)
        if self.scheduler is not None:
            async with self._device_lock(device_id):
                if self._registered_session(session.ws, device_id) is not session:
                    return
                await self.scheduler.refresh_reconciliation(session)
        if (session.push_state_available
                and self._registered_session(session.ws, device_id) is session
                and command_allowed(self.legacy.devices.get(device_id))):
            try:
                await self.request_reconcile(device_id)
            except ConnectionError:
                if self._registered_session(session.ws, device_id) is session:
                    raise
        if self.scheduler is not None:
            self.scheduler.wake()

    async def refresh_registration(
        self,
        ws: RuntimeWebSocketResponse,
        device_id: str,
        payload: dict[str, Any],
    ) -> RegistrationFollowup | None:
        """Refresh Push availability from a REGISTER repeated on the owning socket.

        The client repeats REGISTER when its durable Push state becomes available
        or unavailable. Closing the socket instead would settle the device's queued
        work as offline, so the live session is updated in place and keeps its
        session_id.
        """
        lock = self._device_lock(device_id)
        snapshots: list[dict[str, Any]] = []
        deferred_rejections: list[dict[str, Any]] = []
        try:
            async with lock:
                session = self._registered_session(ws, device_id)
                if session is None:
                    return
                entry = self.legacy.devices[device_id]
                if _uuid_v4_or_none(payload.get("process_instance_id")) != (
                    session.process_instance_id
                ):
                    # A different process cannot share this socket; keep the session.
                    log.warning("Ignoring Push refresh with a different process: %s", device_id)
                else:
                    push_state_status = parse_push_state_status(payload.get("push_state"))
                    became_available = (
                        push_state_status != "unavailable" and not session.push_state_available
                    )
                    session.capabilities = self._registered_capabilities(payload)
                    session.push_state_available = push_state_status != "unavailable"
                    entry["push_state_status"] = push_state_status
                    if became_available:
                        await self._adopt_registration_runtime(
                            session, payload, snapshots, deferred_rejections
                        )
                await asyncio.wait_for(
                    ws.send_str(json.dumps({
                        "type": "REGISTERED",
                        "session_id": session.session_id,
                    }, separators=(",", ":"))),
                    self.send_timeout,
                )
        finally:
            # Committed changes are published even if the acknowledgement fails.
            await self._publish_snapshots(snapshots)
        self._spawn_background(
            self.legacy.broadcast_device_list(), name=f"push-state-refresh-{device_id}"
        )
        return partial(self._after_registration, session, payload, deferred_rejections)

    def _spawn_background(self, coro: Any, *, name: str) -> None:
        """Run admin fan-out without holding up the device message path."""
        task = asyncio.create_task(coro, name=name)
        self.background_tasks.add(task)
        task.add_done_callback(self.background_tasks.discard)

    async def _send_pending_cancellations(self, session: LiveSession) -> None:
        """Ask the live owner to confirm every durable cancellation it still holds.

        Callers skip this while the client's durable Push state is unavailable,
        because its absence reports would not be authoritative.
        """
        if self.scheduler is None:
            return
        device_id = session.device_id
        for pending in await self.manager.pending_cancellations_for_device(device_id):
            if self._registered_session(session.ws, device_id) is not session:
                return
            try:
                await self.scheduler.send_exact_reconcile(
                    session,
                    pending["job_id"],
                    pending["attempt"],
                    pending["artifact_id"],
                )
            except (ConnectionError, asyncio.TimeoutError):
                log.info(
                    "Could not send pending Push cancellation reconciliation to %s",
                    device_id,
                    exc_info=True,
                )

    def _registered_session(
        self, ws: RuntimeWebSocketResponse, device_id: str
    ) -> LiveSession | None:
        """Return the live session only while [ws] is its ready registered owner."""
        session = self.sessions.get(device_id)
        entry = self.legacy.devices.get(device_id)
        if (
            session is None
            or session.ws is not ws
            or entry is None
            or entry.get("ws") is not ws
            or entry.get("registration_ready") is not True
        ):
            return None
        return session

    async def _adopt_active_report(
        self,
        device_id: str,
        session: LiveSession,
        active_report: dict[str, Any],
        snapshots: list[dict[str, Any]],
        deferred_rejections: list[dict[str, Any]] | None = None,
    ) -> None:
        """Apply the active Push state reported in a REGISTER message.

        Append each snapshot when the store returns it, so the caller can publish
        it even if a later step of this report fails.
        """
        job_id = active_report.get("job_id")
        attempt = active_report.get("attempt")
        phase = active_report.get("phase")
        if (
            not isinstance(job_id, str)
            or not isinstance(attempt, int)
            or isinstance(attempt, bool)
            or attempt != 1
            or not isinstance(phase, str)
        ):
            snapshots.extend(await self.manager.add_opaque_fence(
                device_id,
                self.manager.opaque_identity_for_active(active_report),
                ProtocolMode.JOB_V1,
                session.process_instance_id,
                "REGISTER reported malformed active Push/Sync state",
            ))
            return

        transfer_key = TransferKey("push", device_id, job_id, 1)
        transfer_owner = (self.leases.token(transfer_key), self.transfers.get(transfer_key))
        assignment = await self.manager.assignment(job_id, device_id)
        if assignment is None:
            snapshots.extend(await self.manager.add_opaque_fence(
                device_id,
                self.manager.opaque_identity_for_active(active_report),
                ProtocolMode.JOB_V1,
                session.process_instance_id,
                "REGISTER reported an active Push/Sync job unknown to this server",
            ))
            if active_report.get("status") == "interrupted":
                await self._send_resume_rejected(
                    session,
                    job_id=job_id,
                    artifact_id=active_report.get("artifact_id"),
                    revision=active_report.get("revision"),
                    deferred_rejections=deferred_rejections,
                )
            return

        reported_artifact = active_report.get("artifact_id")
        if (
            not isinstance(reported_artifact, str)
            or reported_artifact != assignment.get("artifact_id")
        ):
            snapshots.extend(await self.manager.add_opaque_fence(
                device_id,
                self.manager.opaque_identity_for_active(active_report),
                ProtocolMode.JOB_V1,
                session.process_instance_id,
                "REGISTER active state conflicted with the canonical artifact",
            ))
            current = DeviceState(assignment["state"])
            if current not in {
                DeviceState.SUCCEEDED,
                DeviceState.FAILED,
                DeviceState.INTERRUPTED,
                DeviceState.UNCONFIRMED,
            }:
                try:
                    snapshots.append(
                        await self.manager.transition_device(
                            job_id,
                            device_id,
                            expected={current},
                            target=DeviceState.FAILED,
                            fields={
                                "failure_code": "artifact_identity_mismatch",
                                "failure_detail": (
                                    "REGISTER active artifact did not match the "
                                    "canonical assignment"
                                ),
                                "accept_deadline": None,
                                "reconciliation_reason": None,
                                "reconciliation_deadline": None,
                            },
                        )
                    )
                except StoreConflict:
                    pass
            if active_report.get("status") == "interrupted":
                await self._send_resume_rejected(
                    session,
                    job_id=job_id,
                    artifact_id=reported_artifact,
                    revision=active_report.get("revision"),
                    deferred_rejections=deferred_rejections,
                )
            return

        if active_report.get("status") == "interrupted":
            snapshots.extend(await self._resume_interrupted_report(
                session, device_id, active_report, assignment,
                deferred_rejections=deferred_rejections,
            ))
            return
        if assignment["state"] != DeviceState.RECONCILING.value:
            return
        if phase == "downloading" and self.leases.token(
            TransferKey("push", device_id, job_id, 1)
        ) is None:
            # A server restart revokes every in-memory HTTP lease. The old URL
            # will be rejected; wait for interrupted evidence and manual Resume.
            return
        try:
            outcome, reconciled = await self.manager.reconcile_report(
                job_id,
                device_id,
                1,
                "active",
                phase,
                None,
            )
            snapshots.extend(reconciled)
            if outcome != "active":
                return
            if phase == "downloading":
                if self.scheduler is not None:
                    await self.scheduler.reconcile_active_transfer(
                        job_id, device_id, 1, owner=transfer_owner
                    )
            else:
                # The download finished while offline, so the transfer slot and its
                # HTTP lease are no longer needed. Holding them would let the idle
                # watchdog move validation or apply back to reconciliation.
                self.transfers.release_exact(
                    TransferKey("push", device_id, job_id, 1), "transfer_complete"
                )
        except StoreConflict:
            return

    async def disconnect_device(
        self, device_id: str | None, ws: RuntimeWebSocketResponse
    ) -> None:
        if not device_id:
            return
        lock = self._device_lock(device_id)
        snapshots: list[dict[str, Any]] = []
        async with lock:
            if self.registration_candidates.get(device_id) is ws:
                self.registration_candidates.pop(device_id, None)
            session = self.sessions.get(device_id)
            if session is None or session.ws is not ws:
                return
            self.sessions.pop(device_id, None)
            if self.scheduler is not None:
                self.scheduler.forget_reconciliation(device_id)
            if self._legacy_owns_device(device_id, ws):
                self.legacy.devices[device_id]["registration_ready"] = False
            self.pending_disconnects.add(device_id)
            try:
                snapshots = await self._settle_pending_disconnect(device_id)
            except Exception:
                log.exception("Could not persist Push disconnect for %s; retaining recovery", device_id)
                self._start_disconnect_recovery(device_id)
        for snapshot in snapshots:
            await self.publish(snapshot)

    async def _settle_pending_disconnect(self, device_id: str) -> list[dict[str, Any]]:
        """Called under the device lock, before any replacement session is exposed."""
        snapshots = await self.manager.settle_disconnect(
            device_id,
            accept_timeout_ms=int(self.accept_reconciliation_timeout * 1000),
            reconciliation_timeout_ms=int(self.reconciliation_timeout * 1000),
        )
        self.pending_disconnects.discard(device_id)
        return snapshots

    def _start_disconnect_recovery(self, device_id: str) -> None:
        current = self.disconnect_recovery_tasks.get(device_id)
        if current is not None and not current.done():
            return
        task = asyncio.create_task(
            self._recover_disconnect(device_id), name=f"push-disconnect-recovery-{device_id}",
        )
        self.disconnect_recovery_tasks[device_id] = task

    async def _recover_disconnect(self, device_id: str) -> None:
        try:
            while True:
                try:
                    async with self._device_lock(device_id):
                        if device_id not in self.pending_disconnects:
                            return
                        snapshots = await self._settle_pending_disconnect(device_id)
                    for snapshot in snapshots:
                        await self.publish(snapshot)
                    if self.scheduler is not None:
                        self.scheduler.wake()
                    return
                except asyncio.CancelledError:
                    raise
                except Exception:
                    log.exception("Retrying Push disconnect settlement for %s", device_id)
                    await asyncio.sleep(_BACKGROUND_LOOP_RETRY_DELAY)
        finally:
            self.disconnect_recovery_tasks.pop(device_id, None)

    async def handle_device_message(
        self,
        ws: RuntimeWebSocketResponse,
        device_id: str | None,
        payload: dict[str, Any],
    ) -> bool:
        message_type = payload.get("type")
        if not device_id:
            return False
        job_id = payload.get("job_id")
        job_v1 = message_type in {
            "PUSH_JOB_ACCEPTED",
            "PUSH_JOB_REJECTED",
            "PUSH_TRANSFER_COMPLETE",
            "PUSH_PHASE",
            "PUSH_RECONCILE_REPORT",
        } or (message_type in {"DOWNLOAD_COMPLETE", "PUSH_FILES_RESULT"} and isinstance(job_id, str))

        if job_v1:
            lock = self._device_lock(device_id)
            async with lock:
                candidate = self.registration_candidates.get(device_id)
                session = self.sessions.get(device_id)
                if (
                    candidate is not None and candidate is not ws
                ) or session is None or session.ws is not ws:
                    # Consume stale job-v1 frames so they cannot reach legacy handlers.
                    return True
                handled = await self._handle_owned_job_v1_message(session, device_id, payload)
                if self.scheduler is not None:
                    await self.scheduler.refresh_reconciliation(session)
                return handled
        return False

    async def _handle_owned_job_v1_message(
        self,
        session: LiveSession,
        device_id: str,
        payload: dict[str, Any],
    ) -> bool:
        message_type = payload.get("type")
        job_id = payload.get("job_id")
        if message_type == "PUSH_JOB_ACCEPTED" and isinstance(job_id, str):
            if payload.get("attempt") != 1:
                return True
            transfer_key = TransferKey("push", device_id, job_id, 1)
            transfer_owner = (self.leases.token(transfer_key), self.transfers.get(transfer_key))
            delivered = False
            if self.scheduler is not None:
                delivered = self.scheduler.command_response(
                    job_id=job_id,
                    device_id=device_id,
                    attempt=1,
                    outcome="accepted",
                    payload=payload,
                )
            # wait_for() has already timed out during pre-accept reconciliation, so
            # a late but matching ACK is applied as an exact active report instead of
            # being silently discarded. This preserves the existing transfer slot.
            if not delivered:
                assignment = await self.manager.assignment(job_id, device_id)
                if assignment and assignment["state"] == DeviceState.RECONCILING.value:
                    reported_phase = payload.get("phase")
                    if not isinstance(reported_phase, str):
                        reported_phase = "downloading"
                    try:
                        outcome, snapshots = await self.manager.reconcile_report(
                            job_id,
                            device_id,
                            1,
                            "active",
                            reported_phase,
                            None,
                        )
                        if outcome == "active":
                            if reported_phase == "downloading" and self.scheduler is not None:
                                await self.scheduler.reconcile_active_transfer(
                                    job_id, device_id, 1, owner=transfer_owner,
                                )
                            for snapshot in snapshots:
                                await self.publish(snapshot)
                            if reported_phase in {"validating", "applying"}:
                                self.transfers.release_exact(
                                    TransferKey("push", device_id, job_id, 1),
                                    "late_accept_after_transfer",
                                )
                    except (StoreConflict, StoreNotFound):
                        pass
            return True
        if message_type == "PUSH_JOB_REJECTED" and isinstance(job_id, str):
            if payload.get("attempt") != 1:
                return True
            outcome = "busy" if payload.get("reason") == "device_busy" else "rejected"
            delivered = False
            if self.scheduler is not None:
                delivered = self.scheduler.command_response(
                    job_id=job_id,
                    device_id=device_id,
                    attempt=1,
                    outcome=outcome,
                    payload=payload,
                )
            if not delivered and self.scheduler is not None:
                await self.scheduler.handle_late_command_response(
                    job_id=job_id,
                    device_id=device_id,
                    outcome=outcome,
                    payload=payload,
                    owner_lock_held=True,
                )
            return True
        if message_type == "PUSH_TRANSFER_COMPLETE" and isinstance(job_id, str):
            await self._handle_transfer_complete(device_id, payload)
            return True
        if message_type == "DOWNLOAD_COMPLETE" and isinstance(job_id, str):
            await self._handle_validation_complete(device_id, payload)
            return True
        if message_type == "PUSH_PHASE" and isinstance(job_id, str):
            await self._handle_phase(device_id, payload)
            return True
        if message_type == "PUSH_FILES_RESULT" and isinstance(job_id, str):
            await self._handle_result(device_id, payload, session)
            return True
        if message_type == "PUSH_RECONCILE_REPORT" and isinstance(job_id, str):
            await self._handle_reconcile_report(session, device_id, payload)
            return True
        return False

    async def _handle_transfer_complete(self, device_id: str, payload: dict[str, Any]) -> None:
        await self._record_progress_payload(device_id, payload, ProgressEvent.TRANSFER_COMPLETE)

    async def _handle_validation_complete(self, device_id: str, payload: dict[str, Any]) -> None:
        await self._record_progress_payload(device_id, payload, ProgressEvent.VALIDATION_COMPLETE)

    async def _handle_phase(self, device_id: str, payload: dict[str, Any]) -> None:
        event = {
            "validating": ProgressEvent.VALIDATION_STARTED,
            "applying": ProgressEvent.APPLYING,
        }.get(payload.get("phase"))
        if event is not None:
            await self._record_progress_payload(device_id, payload, event)

    async def _record_progress_payload(
        self, device_id: str, payload: dict[str, Any], event: ProgressEvent,
    ) -> None:
        job_id = payload.get("job_id")
        if payload.get("attempt") != 1 or not isinstance(job_id, str):
            return
        try:
            result = await self.manager.record_progress(
                job_id, device_id, event,
                artifact_id=payload.get("artifact_id"), received_size=payload.get("received_size"),
            )
        except (StoreConflict, StoreNotFound):
            return
        if result.release_transfer:
            self.transfers.release_exact(
                TransferKey("push", device_id, job_id, 1), event.value,
            )
        await self.publish(result.snapshot)

    async def _handle_result(
        self,
        device_id: str,
        payload: dict[str, Any],
        owned_session: LiveSession,
    ) -> None:
        job_id = payload.get("job_id")
        attempt = payload.get("attempt")
        status = payload.get("status")
        if not isinstance(job_id, str):
            return
        if attempt != 1:
            await self._send_result_ack(
                device_id,
                job_id,
                False,
                None,
                "stale_result",
                owned_session=owned_session,
            )
            return
        if status not in {"success", "fail"}:
            await self._send_result_ack(
                device_id,
                job_id,
                False,
                None,
                "malformed_terminal_result",
                owned_session=owned_session,
            )
            return
        if status == "success" and any(
            isinstance(payload.get(name), bool)
            or not isinstance(payload.get(name), int)
            or payload.get(name) < 0
            for name in ("added", "updated", "deleted")
        ):
            await self._send_result_ack(
                device_id,
                job_id,
                False,
                None,
                "malformed_terminal_result",
                owned_session=owned_session,
            )
            return
        failure_code = payload.get("failure_code")
        if not isinstance(failure_code, str) or not failure_code:
            failure_code = "apply_failed" if status == "fail" else None
        elif len(failure_code) > 128:
            failure_code = failure_code[:128]
        detail = payload.get("detail")
        if not isinstance(detail, str):
            detail = ""
        detail = detail[:2000]
        result = await self.manager.settle_result(
            job_id, device_id, 1, status,
            added=self._nonnegative_int(payload.get("added")),
            updated=self._nonnegative_int(payload.get("updated")),
            deleted=self._nonnegative_int(payload.get("deleted")),
            failure_code=failure_code,
            failure_detail=detail,
        )
        if result.release_transfer:
            self.transfers.release_exact(
                TransferKey("push", device_id, job_id, 1), "terminal_result"
            )
        for snapshot in result.snapshots:
            await self.publish(snapshot)
        await self._send_result_ack(
            device_id, job_id, result.accepted, result.revision, result.reason,
            owned_session=owned_session,
        )
        if result.accepted and self.scheduler is not None:
            self.scheduler.wake()

    async def _send_result_ack(
        self,
        device_id: str,
        job_id: str,
        accepted: bool,
        revision: int | None,
        reason: str | None,
        *,
        owned_session: LiveSession,
    ) -> None:
        session = owned_session
        payload: dict[str, Any] = {
            "type": "PUSH_RESULT_ACK",
            "job_id": job_id,
            "attempt": 1,
            "accepted": accepted,
        }
        if revision is not None:
            payload["revision"] = revision
        if reason:
            payload["reason"] = reason
        if not accepted:
            payload["retryable"] = False
        if self.sessions.get(device_id) is not session:
            return
        try:
            await asyncio.wait_for(
                session.ws.send_str(json.dumps(payload, separators=(",", ":"))),
                self.send_timeout,
            )
        except (ConnectionError, asyncio.TimeoutError):
            pass

    async def _send_resume_rejected(
        self,
        session: LiveSession,
        *,
        job_id: str,
        artifact_id: Any,
        revision: Any,
        deferred_rejections: list[dict[str, Any]] | None = None,
    ) -> None:
        # Only an exact identity can authorize the client to discard durable work.
        # Malformed reports remain fenced and are resolved by reconciliation timeout.
        if (
            not isinstance(artifact_id, str)
            or not isinstance(revision, int)
            or isinstance(revision, bool)
        ):
            return
        payload = {
            "type": "PUSH_RESUME_REJECTED",
            "job_id": job_id,
            "attempt": 1,
            "artifact_id": artifact_id,
            "revision": revision,
            "reason": "resume_not_authorized",
            "retryable": False,
            "detail": "Server could not authorize the interrupted assignment",
        }
        if deferred_rejections is not None:
            deferred_rejections.append(payload)
            return
        try:
            await asyncio.wait_for(
                session.ws.send_str(json.dumps(payload, separators=(",", ":"))),
                self.send_timeout,
            )
        except (ConnectionError, asyncio.TimeoutError):
            pass

    async def _flush_deferred_resume_rejections(
        self, session: LiveSession, rejections: list[dict[str, Any]]
    ) -> None:
        """Send registration-time rejections only after this socket is ready."""
        for rejection in rejections:
            entry = self.legacy.devices.get(session.device_id)
            if (
                self.sessions.get(session.device_id) is not session
                or entry is None
                or entry.get("ws") is not session.ws
                or not command_allowed(entry)
            ):
                return
            await self._send_resume_rejected(
                session,
                job_id=rejection["job_id"],
                artifact_id=rejection["artifact_id"],
                revision=rejection["revision"],
            )

    async def _resume_interrupted_report(
        self,
        session: LiveSession,
        device_id: str,
        payload: dict[str, Any],
        assignment: dict[str, Any],
        *,
        deferred_rejections: list[dict[str, Any]] | None = None,
    ) -> list[dict[str, Any]]:
        """Resolve exact interruption evidence identically on REGISTER and reconciliation."""
        job_id = payload["job_id"]
        artifact_id = payload.get("artifact_id")
        revision = payload.get("revision")
        offset = payload.get("validated_offset")
        if assignment.get("cancel_requested_at") is not None:
            if artifact_id == assignment.get("artifact_id") and revision == assignment.get("dispatch_revision"):
                await self._send_resume_rejected(session, job_id=job_id,
                    artifact_id=artifact_id, revision=revision,
                    deferred_rejections=deferred_rejections)
            return []
        if isinstance(artifact_id, str):
            key = TransferKey("push", device_id, job_id, 1)
            previous_transfer = self.transfers.get(key)
            try:
                outcome, snapshots = await self.manager.resume_interrupted(
                    job_id,
                    device_id,
                    attempt=1,
                    artifact_id=artifact_id,
                    dispatch_revision=(
                        revision if isinstance(revision, int) and not isinstance(revision, bool)
                        else None
                    ),
                    validated_offset=(
                        offset if isinstance(offset, int) and not isinstance(offset, bool) else -1
                    ),
                    reason=payload.get("reason"),
                    artifact_root=self.artifacts.artifact_root,
                )
            except (StoreConflict, StoreNotFound):
                return []
            if outcome == "retained":
                return []
            if outcome == "requeued":
                if previous_transfer is not None and self.transfers.get(key) is previous_transfer:
                    self.transfers.release_exact(key, "resumable_replay")
                return snapshots
        await self._send_resume_rejected(
            session,
            job_id=job_id,
            artifact_id=artifact_id if isinstance(artifact_id, str) else assignment.get("artifact_id"),
            revision=revision,
            deferred_rejections=deferred_rejections,
        )
        return []

    async def _handle_reconcile_report(
        self, session: LiveSession, device_id: str, payload: dict[str, Any]
    ) -> None:
        job_id = payload.get("job_id")
        attempt = payload.get("attempt")
        status = payload.get("status")
        if (
            not isinstance(job_id, str)
            or not isinstance(attempt, int)
            or isinstance(attempt, bool)
            or attempt != 1
            or status not in {"active", "absent", "interrupted"}
        ):
            return
        transfer_key = TransferKey("push", device_id, job_id, 1)
        transfer_owner = (self.leases.token(transfer_key), self.transfers.get(transfer_key))
        if status == "absent":
            matched, opaque_snapshots = await self.manager.clear_matching_opaque_fence(
                device_id,
                job_id,
                1,
                artifact_id=(
                    payload.get("artifact_id")
                    if isinstance(payload.get("artifact_id"), str)
                    else None
                ),
                require_artifact_match=True,
            )
            for opaque_snapshot in opaque_snapshots:
                await self.publish(opaque_snapshot)
            if matched and self.scheduler is not None:
                self.scheduler.wake()
        assignment = await self.manager.assignment(job_id, device_id)
        if assignment is None:
            if status == "interrupted":
                # Interrupted evidence proves the old bytes still exist. Keep the
                # opaque fence until the client confirms rejection as absent.
                await self._send_resume_rejected(
                    session,
                    job_id=job_id,
                    artifact_id=payload.get("artifact_id"),
                    revision=payload.get("revision"),
                )
            return
        if assignment.get("cancel_requested_at") is not None:
            # Only dispatched job-v1 assignments are cancellable, and those clients
            # echo the requested artifact_id in every absent report.
            # A missing, null, or mismatched artifact cannot clear the fence.
            reported_artifact = payload.get("artifact_id")
            if (
                status == "absent"
                and isinstance(reported_artifact, str)
                and reported_artifact == assignment.get("artifact_id")
            ):
                snapshots = await self.manager.confirm_cancel(job_id, device_id)
                for snapshot in snapshots:
                    await self.publish(snapshot)
                if snapshots:
                    self.transfers.release_exact(TransferKey("push", device_id, job_id, 1), "cancelled")
                    if self.scheduler is not None:
                        self.scheduler.wake()
            elif status == "interrupted" and payload.get("artifact_id") == assignment.get("artifact_id") and payload.get("revision") == assignment.get("dispatch_revision"):
                await self._send_resume_rejected(session, job_id=job_id,
                    artifact_id=assignment["artifact_id"], revision=assignment["dispatch_revision"])
            return
        if assignment["state"] == DeviceState.UNCONFIRMED.value and status == "absent":
            snapshots = await self.manager.clear_matching_fence(job_id, device_id, 1)
            for snapshot in snapshots:
                await self.publish(snapshot)
            if snapshots and self.scheduler is not None:
                self.scheduler.wake()
            return
        if status == "interrupted":
            snapshots = await self._resume_interrupted_report(
                session, device_id, payload, assignment
            )
            for snapshot in snapshots:
                await self.publish(snapshot)
                if snapshot["dispatch_enabled"] and self.scheduler is not None:
                    self.scheduler.wake()
            return
        if assignment["state"] != DeviceState.RECONCILING.value:
            return
        if status == "active" and payload.get("phase") == "downloading" and self.leases.token(
            TransferKey("push", device_id, job_id, 1)
        ) is None:
            # A report cannot restore a revoked HTTP permission or its slot.
            return
        try:
            outcome, snapshots = await self.manager.reconcile_report(
                job_id,
                device_id,
                1,
                status,
                payload.get("phase") if isinstance(payload.get("phase"), str) else None,
                payload.get("detail") if isinstance(payload.get("detail"), str) else None,
            )
        except (StoreConflict, StoreNotFound):
            return
        if (
            outcome == "active"
            and payload.get("phase") == "downloading"
            and self.scheduler is not None
        ):
            await self.scheduler.reconcile_active_transfer(
                job_id, device_id, 1, owner=transfer_owner
            )
        for snapshot in snapshots:
            await self.publish(snapshot)
        if outcome in {"requeued", "interrupted"} or (
            outcome == "active" and payload.get("phase") in {"validating", "applying"}
        ):
            self.transfers.release_exact(
                TransferKey("push", device_id, job_id, 1), outcome
            )
        if self.scheduler is not None:
            self.scheduler.wake()

    @staticmethod
    def _job_action_targets(payload: dict[str, Any]) -> list[str] | None:
        if "target_devices" not in payload:
            return None
        targets = payload["target_devices"]
        if not isinstance(targets, list) or not targets or any(
            not isinstance(value, str) or not value for value in targets
        ):
            raise StoreConflict("target_devices must be a nonempty list of device IDs")
        return list(dict.fromkeys(targets))

    async def handle_admin_message(
        self, ws: RuntimeWebSocketResponse, payload: dict[str, Any]
    ) -> bool:
        message_type = payload.get("type")
        action_context = _operator_action_context(payload)

        if message_type == "RETRY_FAILED_PUSH_JOB":
            # Do not reinterpret a job-wide request as a selected-device action.
            await self.admin_send(ws, {
                "type": "ERROR", "action": message_type,
                "job_id": payload.get("job_id"),
                "message": "Job-wide Retry is retired; reload the console to select devices",
            })
            return True

        if (
            "target_connections" in payload
            and message_type not in {"REBOOT_DEVICE", "POWER_OFF_DEVICE"}
        ):
            await ws.send_str(json.dumps({
                "type": "ERROR",
                "message": "target_connections is only supported for power control",
                **action_context,
            }))
            return True
        if message_type in {"CANCEL_PUSH_JOB", "RETRY_PUSH_DEVICES"}:
            job_id = payload.get("job_id")
            try:
                if not isinstance(job_id, str):
                    raise StoreConflict("job_id is required")
                if message_type == "RETRY_PUSH_DEVICES":
                    targets = self._job_action_targets(payload)
                    if targets is None:
                        raise StoreConflict("Retry requires explicit target_devices; reload the console")
                    # Same live eligibility as job creation, so a target that cannot
                    # receive Push now stays eligible for a later Retry.
                    eligible = [
                        device_id
                        for device_id, session in self.sessions.items()
                        if session.push_state_available
                        and PUSH_JOB_CAPABILITIES <= session.capabilities
                    ]
                    created, snapshot = await self.manager.retry_failed(
                        job_id, payload.get("client_request_id"),
                        target_devices=targets,
                        artifact_root=self.artifacts.artifact_root,
                        online_devices=eligible,
                    )
                    retry_id = snapshot["job_id"]
                    if created:
                        _, snapshot = await self.store.enable_dispatch(retry_id)
                        # A target that disconnected before dispatch was enabled must not
                        # start merely by reconnecting.
                        for device_id in list(snapshot["devices"]):
                            if device_id not in self.sessions:
                                for offline_snapshot in (
                                    await self.manager.settle_offline_before_dispatch(
                                        device_id, retry_id
                                    )
                                ):
                                    snapshot = offline_snapshot
                    await self.publish(await self.store.get_snapshot(job_id))
                    await self.publish(snapshot)
                else:
                    result = await self._cancel_push_job(job_id, payload)
                    accepted = result["accepted_devices"]
                    rejected = result["rejected_devices"]
                    response = {
                        "type": "PUSH_JOB_ACTION_SENT" if accepted else "ERROR",
                        **action_context,
                        "status": (
                            "partial" if accepted and rejected else
                            "accepted" if accepted else "rejected"
                        ),
                        **result,
                    }
                    if not accepted:
                        response["message"] = "Cancel rejected: " + "; ".join(
                            f"{device_id}: {reason}" for device_id, reason in rejected.items()
                        )
                    if accepted and self.scheduler is not None:
                        self.scheduler.wake()
                    try:
                        await self.admin_send(ws, response)
                    except Exception:
                        log.warning("Could not acknowledge Push cancellation to admin", exc_info=True)
                        await self._close_failed_admin_socket(ws, b"admin send failed")
                    return True
                if self.scheduler is not None:
                    self.scheduler.wake()
                await self.admin_send(ws, {
                    "type": "PUSH_JOB_ACTION_SENT", "job_id": snapshot["job_id"],
                    "action": message_type, "source_job_id": job_id,
                    "client_request_id": snapshot["client_request_id"],
                    "target_devices": list(snapshot["devices"]),
                })
            except (StoreConflict, StoreNotFound, ValueError) as exc:
                error = {"type": "ERROR", "message": str(exc), **action_context}
                if message_type == "CANCEL_PUSH_JOB":
                    error["status"] = "rejected"
                await self.admin_send(ws, error)
            return True
        if message_type == "PUSH_FILES" and isinstance(payload.get("job_id"), str):
            job_id = payload["job_id"]
            try:
                targets = self._job_action_targets(payload)
                current = await self.store.get_snapshot(job_id)
                requested = targets if targets is not None else list(current["devices"])
                if targets is not None or current["state"] in {JobState.RUNNING.value, JobState.RECONCILING.value}:
                    if not set(requested) <= current["devices"].keys():
                        raise StoreConflict("Resume targets must belong to this job")
                    targets = [
                        device_id for device_id in requested
                        if device_id in self.sessions
                        and self.sessions[device_id].push_state_available
                    ]
                    if not targets:
                        raise StoreConflict("Resume requires an online device with available Push state")
                changed, snapshot = await self.store.enable_dispatch(job_id, targets)
                # Like job creation, dispatch skips offline devices: their queued
                # work must not start later merely because they reconnect.
                for device_id in targets if targets is not None else list(snapshot["devices"]):
                    if device_id in self.sessions:
                        continue
                    for offline_snapshot in await self.manager.settle_offline_before_dispatch(
                        device_id, job_id
                    ):
                        snapshot, changed = offline_snapshot, True
            except (StoreConflict, StoreNotFound) as exc:
                try:
                    await self.admin_send(ws, {
                        "type": "ERROR", "message": str(exc), **action_context,
                    })
                except Exception:
                    log.warning("Could not send Push dispatch error to admin", exc_info=True)
                    await self._close_failed_admin_socket(ws, b"admin send failed")
                return True
            scheduler_woken = False
            if self.scheduler is not None:
                self.scheduler.wake()
                scheduler_woken = True
            # Resume reconciles recovered assignments before returning them to
            # the dispatch queue.
            live_device_entries = self.legacy.devices
            reconciling_devices = [
                device_id
                for device_id, device in snapshot["devices"].items()
                if device["state"] == DeviceState.RECONCILING.value
                and (targets is None or device_id in targets)
                and live_device_entries.get(device_id, {}).get("push_state_status")
                != "unavailable"
            ]
            try:
                if changed:
                    await self.publish(snapshot)
                await self.admin_send(ws, {
                    "type": "PUSH_FILES_SENT",
                    **action_context,
                    "target_devices": requested,
                    **({"accepted_devices": targets} if targets is not None else {}),
                    "revision": snapshot["revision"],
                    "state": snapshot["state"],
                    "dispatch_enabled": snapshot["dispatch_enabled"],
                    # A targeted Resume acts on the listed devices only.
                    "target_count": (
                        len(targets) if targets is not None
                        else snapshot["aggregate"]["total"]
                    ),
                    "resume": targets is not None,
                    "max_concurrent": self.legacy.MAX_CONCURRENT_TRANSFERS,
                    "delete_extras": snapshot["mode"] == "sync",
                    "dest_path": snapshot["dest_path"],
                })
            except Exception:
                log.warning("Could not acknowledge Push dispatch to admin", exc_info=True)
                await self._close_failed_admin_socket(ws, b"admin send failed")
            finally:
                if self.scheduler is not None and not scheduler_woken:
                    self.scheduler.wake()
            # Send the canonical admin acknowledgement before bounded device I/O.
            # A repeated Resume still retries reconciliation when enable_dispatch
            # was already committed by an earlier interrupted admin request.
            if reconciling_devices:
                results = await asyncio.gather(
                    *(self.request_reconcile(device_id) for device_id in reconciling_devices),
                    return_exceptions=True,
                )
                for device_id, result in zip(reconciling_devices, results, strict=True):
                    if isinstance(result, BaseException):
                        log.warning(
                            "Could not request Push reconciliation for %s after Resume",
                            device_id,
                            exc_info=(type(result), result, result.__traceback__),
                        )
            return True
        if message_type == "RECONCILE_PUSH_DEVICE":
            device_id = payload.get("device_id")
            if isinstance(device_id, str):
                if self.scheduler is not None:
                    self.scheduler.forget_reconciliation(device_id)
                await self.request_reconcile(device_id)
            return True
        return False

    async def _cancel_push_job(
        self, job_id: str, payload: dict[str, Any]
    ) -> dict[str, Any]:
        """Return the accepted targets and per-target cancellation rejections.

        A per-target conflict does not stop the remaining targets; conflicts are
        returned with the accepted targets for a single correlated acknowledgement.
        """
        snapshot = await self.store.get_snapshot(job_id)
        targets = self._job_action_targets(payload)
        if targets is None:
            targets = list(snapshot["devices"])
        elif not set(targets) <= snapshot["devices"].keys():
            raise StoreConflict("Cancel targets must belong to this job")
        accepted = []
        rejected = {}
        for device_id in targets:
            async with self._device_lock(device_id):
                try:
                    snapshot = await self._cancel_push_target(job_id, device_id)
                except StoreConflict as exc:
                    # Nothing changed for this target, so there is nothing to publish.
                    rejected[device_id] = str(exc)
                    continue
            accepted.append(device_id)
            await self.publish(snapshot)
        return {
            "target_devices": targets,
            "accepted_devices": accepted,
            "rejected_devices": rejected,
        }

    async def _cancel_push_target(self, job_id: str, device_id: str) -> dict[str, Any]:
        """Persist one cancellation, stop its transfer, and ask the owner to confirm.

        The caller holds the device lock. Raises StoreConflict when the target is
        not cancellable.
        """
        session = self.sessions.get(device_id)
        before = await self.manager.assignment(job_id, device_id)
        if (
            session is not None
            and before is not None
            and before["state"] == DeviceState.RECONCILING.value
            and before.get("cancel_requested_at") is None
        ):
            raise StoreConflict(
                "Wait for the connected device to report interruption before cancelling"
            )
        snapshot = await self.manager.cancel_interrupted(job_id, device_id)
        target = snapshot["devices"][device_id]
        fence = target.get("device_fence") or {}
        if target["state"] in {DeviceState.FAILED.value, DeviceState.INTERRUPTED.value} or (
            target["state"] == DeviceState.UNCONFIRMED.value
            and (fence.get("blocking_job_id"), fence.get("blocking_attempt")) != (job_id, 1)
        ):
            return snapshot
        key = TransferKey("push", device_id, job_id, 1)
        token = self.leases.token(key)
        if token is not None:
            await self.leases.expire(key, token)
        self.transfers.release_exact(key, "cancelled")
        assignment = await self.manager.assignment(job_id, device_id)
        if session is None or assignment is None or self.scheduler is None:
            # Registration (or a Push-state refresh) sends pending cancellations.
            return snapshot
        try:
            # Ask for exact evidence even for queued work: a client without the
            # interrupted identity answers absent, which confirms the cancellation;
            # one that still holds it answers interrupted and is rejected exactly.
            await self.scheduler.send_exact_reconcile(
                session,
                job_id,
                assignment["attempt"],
                assignment["artifact_id"],
                owner_lock_held=True,
            )
        except (ConnectionError, asyncio.TimeoutError):
            # Cancellation intent is durable even if the live socket disappears
            # while its reconciliation request is sent; registration retries it.
            log.info(
                "Could not send Push cancellation reconciliation to %s",
                device_id,
                exc_info=True,
            )
        return snapshot

    async def request_reconcile(self, device_id: str) -> None:
        session = self.sessions.get(device_id)
        if session is None or self.scheduler is None:
            return
        target = await self.manager.reconciliation_target_for_device(device_id)
        if target is not None:
            await self.scheduler.send_exact_reconcile(
                session, target["job_id"], target["attempt"], target.get("artifact_id"),
            )

    def _reconciliation_changed(self) -> None:
        if self.scheduler is None:
            return
        self.pending_reconciliation_state = {
            "type": "PUSH_RECONCILIATION_STATE", **self.scheduler.reconciliation_snapshot()
        }
        self.publication_wake.set()

    async def _publish_snapshots(self, snapshots: list[dict[str, Any]]) -> None:
        for snapshot in snapshots:
            await self.publish(snapshot)

    async def publish(self, snapshot: dict[str, Any]) -> None:
        job_id = snapshot["job_id"]
        revision = snapshot["revision"]
        if revision <= self.publication_revisions.get(job_id, -1):
            return
        self.publication_revisions[job_id] = revision
        self.pending_publications[job_id] = snapshot
        self.publication_wake.set()

    async def _publication_loop(self) -> None:
        while True:
            await self.publication_wake.wait()
            self.publication_wake.clear()
            for snapshot in await self.store.drain_retry_publications():
                await self.publish(snapshot)
            while self.pending_publications:
                job_id, snapshot = self.pending_publications.popitem()
                event = {
                    "type": "PUSH_JOB_UPDATED",
                    "job_id": job_id,
                    "revision": snapshot["revision"],
                    "job": snapshot,
                }
                try:
                    await self.legacy.forward_to_admins(event)
                except asyncio.CancelledError:
                    raise
                except Exception:
                    log.exception("Could not publish Push job update for %s", job_id)
            if self.pending_reconciliation_state is not None:
                event = self.pending_reconciliation_state
                self.pending_reconciliation_state = None
                try:
                    await self.legacy.forward_to_admins(event)
                except asyncio.CancelledError:
                    raise
                except Exception:
                    log.exception("Could not publish Push reconciliation state")
            if self.publication_stopping and not self.pending_publications and self.pending_reconciliation_state is None:
                return

    def arm_created_deadline(self) -> None:
        if self.created_deadline_task is None or self.created_deadline_task.done():
            self.created_deadline_task = asyncio.create_task(
                self._created_deadline_loop(), name="push-created-deadline"
            )
            return
        # Wake the single owner task to recalculate the nearest deadline. Cancelling a
        # task while its Store mutation is committing can otherwise lose publication.
        self.created_deadline_wake.set()

    async def _created_deadline_loop(self) -> None:
        while True:
            try:
                self.created_deadline_wake.clear()
                nearest = await self.manager.next_created_deadline()
                if nearest is None:
                    await self.created_deadline_wake.wait()
                    continue
                job_id, deadline = nearest
                delay = max(0, deadline - now_ms()) / 1000
                try:
                    await asyncio.wait_for(
                        self.created_deadline_wake.wait(), timeout=delay
                    )
                    continue
                except asyncio.TimeoutError:
                    pass
                try:
                    snapshot = await self.store.expire_created(job_id, deadline)
                except (StoreConflict, StoreNotFound):
                    snapshot = None
                if snapshot is not None:
                    try:
                        await self.publish(snapshot)
                    finally:
                        try:
                            await asyncio.to_thread(
                                self.artifacts.cleanup_work_best_effort, job_id
                            )
                        finally:
                            if self.scheduler is not None:
                                self.scheduler.wake()
            except asyncio.CancelledError:
                raise
            except Exception:
                log.exception("Unexpected failure in Push created-deadline loop")
                await asyncio.sleep(_BACKGROUND_LOOP_RETRY_DELAY)

    async def _artifact_gc_loop(self) -> None:
        """One GC at a time; slow filesystem cleanup cannot delay deadline work."""
        while True:
            await asyncio.sleep(self.artifact_gc_interval)
            work = asyncio.create_task(asyncio.to_thread(
                self.manager.gc_artifacts_sync, self.artifacts.artifact_root,
                retry_window_ms=int(self.artifact_retry_window * 1000),
            ))
            try:
                await asyncio.shield(work)
            except asyncio.CancelledError:
                # The thread cannot be cancelled. Join it before closing its DB worker.
                await work
                raise
            except Exception:
                log.exception("Could not GC expired Push artifacts")

    async def _reconciliation_housekeeping(self) -> None:
        while True:
            await asyncio.sleep(_RECONCILIATION_POLL_INTERVAL)
            try:
                timestamp = now_ms()
                acceptance_rows = await self.manager.expired_acceptances(timestamp)
                rows = await self.manager.expired_reconciliations(timestamp)
            except asyncio.CancelledError:
                raise
            except Exception:
                log.exception("Could not query expired Push deadlines")
                continue
            for row in acceptance_rows:
                if self.scheduler is not None and self.scheduler.has_live_acceptance_waiter(
                    row["job_id"], row["device_id"], row["attempt"]
                ):
                    continue
                try:
                    job_id = row["job_id"]
                    device_id = row["device_id"]
                    changed, snapshot = await self.manager.mark_acceptance_reconciling(
                        job_id,
                        device_id,
                        expected_accept_deadline=row["accept_deadline"],
                        reconciliation_deadline=(
                            now_ms()
                            + int(self.accept_reconciliation_timeout * 1000)
                        ),
                    )
                    if changed:
                        await self.publish(snapshot)
                    await self.request_reconcile(device_id)
                except StoreConflict:
                    continue
                except asyncio.CancelledError:
                    raise
                except Exception:
                    log.exception(
                        "Could not recover expired Push acceptance %s/%s",
                        row.get("job_id"),
                        row.get("device_id"),
                    )
                finally:
                    if self.scheduler is not None:
                        self.scheduler.wake()
            for row in rows:
                try:
                    job_id = row["job_id"]
                    device_id = row["device_id"]
                    attempt = row["attempt"]
                    key = TransferKey("push", device_id, job_id, attempt)
                    previous_transfer = self.transfers.get(key)
                    active_lease_progress = self.leases.last_progress(key)
                    if active_lease_progress is not None:
                        # The transfer watchdog owns revocation and the slot
                        # while its HTTP lease is active. It refreshes this
                        # reconciliation deadline if the stream stalls.
                        continue
                    deadline = row["reconciliation_deadline"]
                    session = self.sessions.get(device_id)
                    timestamp = now_ms()
                    snapshots = await self.manager.mark_unconfirmed(
                        job_id,
                        device_id,
                        session.process_instance_id if session else None,
                        "reconciliation deadline elapsed without matching evidence",
                        expected_deadline=deadline,
                        observed_now=timestamp,
                    )
                except StoreConflict:
                    continue
                except asyncio.CancelledError:
                    raise
                except Exception:
                    log.exception(
                        "Could not expire Push reconciliation row %r",
                        row,
                    )
                    continue
                try:
                    try:
                        if previous_transfer is not None and self.transfers.get(key) is previous_transfer:
                            self.transfers.release_exact(key, "reconciliation_timeout")
                        for snapshot in snapshots:
                            await self.publish(snapshot)
                    finally:
                        if self.scheduler is not None:
                            self.scheduler.wake()
                except asyncio.CancelledError:
                    raise
                except Exception:
                    log.exception(
                        "Could not publish expired Push reconciliation %s/%s",
                        job_id,
                        device_id,
                    )

    @staticmethod
    def _nonnegative_int(value: Any) -> int:
        return (
            value
            if isinstance(value, int) and not isinstance(value, bool) and value >= 0
            else 0
        )


def runtime_for_current_server() -> PushRuntime:
    from . import server

    data_dir = Path(server.DATA_DIR).resolve()
    runtime = _RUNTIME_BY_DATA_DIR.get(data_dir)
    if runtime is None:
        runtime = PushRuntime(server, data_dir)
        _RUNTIME_BY_DATA_DIR[data_dir] = runtime
        server.pending_transfers = runtime.install_transfers
    return runtime


def install(server: Any) -> None:
    global _INSTALLED, _ORIGINAL_CREATE_APP
    if _INSTALLED:
        return
    _INSTALLED = True
    _ORIGINAL_CREATE_APP = server.create_app
    server._websocket_response_factory = RuntimeWebSocketResponse

    def create_app() -> aiohttp_web.Application:
        runtime = runtime_for_current_server()
        app = _ORIGINAL_CREATE_APP()
        app["push_runtime"] = runtime
        app.router.add_post("/api/push-jobs", runtime.create_job_handler)
        app.router.add_post(
            "/api/push-jobs/{job_id}/upload", runtime.upload_handler
        )
        app.router.add_get(
            "/artifacts/{artifact_id}/manifest", runtime.manifest_handler
        )
        app.router.add_get("/artifacts/{artifact_id}", runtime.artifact_handler)
        app.on_startup.append(runtime.on_startup)
        app.on_cleanup.append(runtime.on_cleanup)
        return app

    server.create_app = create_app
