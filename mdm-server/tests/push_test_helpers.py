"""Shared Push job scenarios and deterministic runtime test doubles."""

import asyncio
import hashlib
import json
import uuid
from contextlib import asynccontextmanager
from types import SimpleNamespace

import pytest
import pytest_asyncio
from aiohttp import web
from aiohttp.test_utils import TestServer

from styly_mdm.push_artifacts import ArtifactStore
from styly_mdm.push_job_manager import PushJobManager
from styly_mdm.push_job_store import PushJobStore, now_ms
from styly_mdm.push_jobs import DeviceState, ProtocolMode, canonicalize_create_request
from styly_mdm.push_runtime import PushRuntime
from styly_mdm.push_scheduler import LiveSession, PushScheduler
from styly_mdm.push_transfer_leases import PushTransferLeases
from styly_mdm.transfer_registry import TransferRegistry


CAPS = frozenset({'push_job_id_v1', 'push_resume_v1', 'push_manifest_v1'})


@pytest.fixture
def manager(tmp_path):
    store = PushJobStore(tmp_path / 'push_jobs.sqlite3')
    instance = PushJobManager(store)
    try:
        yield instance
    finally:
        instance.store.close()


def request():
    return canonicalize_create_request({
        "client_request_id": str(uuid.uuid4()),
        "target_devices": ["D1"],
        "mode": "push",
        "dest_path": "/sdcard/STYLY/content",
        "source": {
            "display_name": "content",
            "declared_file_count": 1,
            "declared_total_bytes": 1,
        },
    })


def push_request(device_id: str) -> dict:
    return {
        "client_request_id": str(uuid.uuid4()),
        "target_devices": [device_id],
        "mode": "push",
        "dest_path": "/sdcard/STYLY/recovery",
        "source": {
            "display_name": "recovery-test",
            "declared_file_count": 1,
            "declared_total_bytes": 7,
        },
    }


async def publish_manifest(store, job_id, data=b"x", *, root=None, filename="content.bin"):
    """Publish real data and manifest files through the production upload path."""
    await store.start_upload(job_id)
    artifacts = ArtifactStore(store.path.parent)
    artifacts.artifact_root = root or store.path.parent
    artifacts.artifact_root.mkdir(parents=True, exist_ok=True)
    part = artifacts.work_dir(job_id) / "data.part"
    part.write_bytes(data)
    manifest = json.dumps({
        "version": 1,
        "files": [{"path": filename, "size": len(data), "sha256": hashlib.sha256(data).hexdigest()}],
    }, separators=(",", ":")).encode()
    artifact = artifacts.publish_manifest_stream(job_id, part, manifest, filename, 1, len(data))
    return await store.publish_artifact(job_id, artifact)


async def seed_legacy_zip(store, job_id, data=b"x", *, root=None):
    """Seed the on-disk bytes and database rows of a pre-schema-4 ZIP job."""
    artifact_id = str(uuid.uuid4())
    storage_name = f"{artifact_id}.zip"
    (root or store.path.parent).joinpath(storage_name).write_bytes(data)
    timestamp = now_ms()

    def seed(conn):
        conn.execute(
            "INSERT INTO push_artifacts(artifact_id, storage_name, display_filename, "
            "byte_size, sha256, entry_count, created_at) VALUES (?, ?, 'content.zip', ?, ?, 1, ?)",
            (artifact_id, storage_name, len(data), hashlib.sha256(data).hexdigest(), timestamp),
        )
        conn.execute(
            "UPDATE push_jobs SET state='ready', artifact_id=?, actual_file_count=1, "
            "actual_total_bytes=?, upload_started_at=?, packaging_started_at=?, ready_at=?, "
            "revision=revision+3, updated_at=? WHERE job_id=?",
            (artifact_id, len(data), timestamp, timestamp, timestamp, timestamp, job_id),
        )
    await store._call(seed)
    return await store.get_snapshot(job_id)


async def ready_job(store, manager, *, legacy_zip=False):
    _, created = await manager.store.create_job(
        request(), {"D1": (ProtocolMode.JOB_V1, CAPS)}, 60_000,
    )
    job_id = created["job_id"]
    if legacy_zip:
        return await seed_legacy_zip(store, job_id)
    return await publish_manifest(store, job_id)


async def downloading_job(store, manager, *, legacy_zip=False):
    ready = await ready_job(store, manager, legacy_zip=legacy_zip)
    job_id = ready["job_id"]
    await manager.store.enable_dispatch(job_id)
    claimed = await manager.claim_next(["D1"])
    assert claimed is not None
    await manager.prepare_dispatch(
        job_id,
        "D1",
        accept_deadline=now_ms() + 60_000,
    )
    return await manager.transition_device(
        job_id,
        "D1",
        expected={DeviceState.DISPATCHING},
        target=DeviceState.DOWNLOADING,
        fields={"accepted_at": now_ms(), "accept_deadline": None},
    )


@asynccontextmanager
async def claimed_job_context(tmp_path, *, legacy_zip=False):
    """Own a manager and an enabled resume-capable job claimed for dispatch."""
    store = PushJobStore(tmp_path / "jobs.sqlite3")
    manager = PushJobManager(store)
    capabilities = CAPS
    try:
        snapshot = await ready_job(store, manager, legacy_zip=legacy_zip)
        job_id = snapshot["job_id"]
        await manager.store.enable_dispatch(job_id)
        claimed = await manager.claim_next(["D1"])
        assert claimed is not None
        yield manager, capabilities, snapshot, claimed
    finally:
        store.close()


async def timed_out_job(manager):
    active = await downloading_job(manager.store, manager)
    await manager.resume_interrupted(
        active['job_id'], 'D1', attempt=1, reason='download_interrupted',
        artifact_id=active['artifact']['artifact_id'],
        dispatch_revision=active['devices']['D1']['dispatch_revision'], validated_offset=1)
    return await manager.get_snapshot(active['job_id'])


async def completed(manager, root, *, legacy_zip=False):
    states = {'success': ('succeeded', None), 'failed': ('failed', 'download_failed'),
              'interrupted': ('interrupted', 'restart'), 'unknown': ('unconfirmed', 'timeout'),
              'cancelled': ('failed', 'cancelled'), 'active': ('downloading', None)}
    request = canonicalize_create_request({
        'client_request_id': str(uuid.uuid4()), 'target_devices': list(states),
        'mode': 'sync', 'dest_path': '/sdcard/STYLY/content',
        'source': {'display_name': 'content', 'declared_file_count': 1, 'declared_total_bytes': 4},
    })
    capabilities = ['push_job_id_v1', 'push_resume_v1'] if legacy_zip else CAPS
    _, job = await manager.store.create_job(request, {
        device: (ProtocolMode.JOB_V1, capabilities) for device in states}, 600_000)
    job_id = job['job_id']
    publish = seed_legacy_zip if legacy_zip else publish_manifest
    await publish(manager.store, job_id, b'data', root=root)

    def settle(conn):
        conn.execute("UPDATE push_jobs SET state='completed_with_errors', terminal_at=1 WHERE job_id=?", (job_id,))
        for device, (state, code) in states.items():
            conn.execute('UPDATE push_job_devices SET state=?, failure_code=? WHERE job_id=? AND device_id=?', (state, code, job_id, device))
        conn.execute("INSERT INTO push_device_fences(device_id,blocking_job_id,blocking_attempt,protocol_mode,reason,created_at,updated_at) VALUES ('unknown',?,1,'job_v1','timeout',1,1)", (job_id,))
    await manager.store._call(settle)
    return await manager.get_snapshot(job_id)


@asynccontextmanager
async def artifact_server(runtime):
    """Serve the data and manifest routes of a runtime on a loopback port."""
    app = web.Application()
    app.router.add_get("/artifacts/{artifact_id}/manifest", runtime.manifest_handler)
    app.router.add_get("/artifacts/{artifact_id}", runtime.artifact_handler)
    server = TestServer(app)
    await server.start_server()
    try:
        yield server
    finally:
        await server.close()


class Ws:
    def __init__(self):
        self.messages = []

    async def send_str(self, value):
        self.messages.append(json.loads(value))


class Scheduler:
    def __init__(self):
        self.wake_count = 0
        self.reconcile_calls = []
        self.active_transfer_slots = []

    def wake(self):
        self.wake_count += 1

    async def refresh_reconciliation(self, session):
        pass

    def forget_reconciliation(self, device_id):
        pass

    async def send_exact_reconcile(self, session, job_id, attempt, artifact_id):
        self.reconcile_calls.append((session, job_id, attempt, artifact_id))

    async def reconcile_active_transfer(self, job_id, device_id, attempt, **_kwargs):
        self.active_transfer_slots.append((job_id, device_id, attempt))


class LegacyEvents:
    def __init__(self):
        self.events = []
        self.devices = {}

    async def forward_to_admins(self, event):
        self.events.append(event)


async def ignore_publication(_snapshot):
    pass


def dispatch_scheduler(manager, registry, leases, sessions, slots):
    """Build a real scheduler with test-owned sessions and transfer slots."""
    return PushScheduler(
        manager=manager, transfer_registry=registry, leases=leases,
        transfer_slots=lambda: slots, sessions=lambda: sessions, publish=ignore_publication,
        send_timeout=1, accept_timeout=0.1, accept_reconciliation_timeout=60,
        reconciliation_timeout=60,
    )


def session_runtime_for(manager):
    """Build a runtime with a live D1 session and recorded scheduler calls."""
    runtime = object.__new__(PushRuntime)
    runtime.store = manager.store
    runtime.manager = manager
    runtime.artifacts = ArtifactStore(manager.store.path.parent)
    runtime.scheduler = Scheduler()
    runtime.leases = PushTransferLeases()
    runtime.transfers = TransferRegistry(runtime.leases.revoke_now)
    runtime.send_timeout = 1
    runtime.legacy = LegacyEvents()
    runtime.pending_publications = {}
    runtime.publication_revisions = {}
    runtime.publication_wake = asyncio.Event()
    runtime.publish = lambda snapshot: asyncio.sleep(0)
    session = LiveSession('D1', 'session', Ws(), CAPS, str(uuid.uuid4()), asyncio.Lock(), 'http://server')
    runtime.sessions = {'D1': session}
    return runtime, session


@pytest_asyncio.fixture
async def operator_runtime():
    """Exercise real reconciliation; count dispatch wakes and join owned tasks."""
    schedulers = []

    def create(manager, artifact_root):
        runtime, session = session_runtime_for(manager)
        runtime.device_locks = {"D1": session.owner_lock}
        runtime.admin_send_timeout = 0.5
        runtime.artifacts = SimpleNamespace(artifact_root=artifact_root)
        runtime.legacy.MAX_CONCURRENT_TRANSFERS = 5
        scheduler = dispatch_scheduler(
            manager, runtime.transfers, runtime.leases, runtime.sessions, asyncio.Semaphore(1),
        )
        scheduler.sessions = lambda: runtime.sessions
        scheduler.wake_count = 0

        def wake():
            scheduler.wake_count += 1

        scheduler.wake = wake
        runtime.scheduler = scheduler
        schedulers.append(scheduler)
        return runtime, session, Ws()

    yield create
    for scheduler in schedulers:
        await scheduler.stop()


async def admin_action(runtime, admin, message_type, job_id, **fields):
    assert await asyncio.wait_for(runtime.handle_admin_message(admin, {
        "type": message_type, "job_id": job_id, **fields,
    }), timeout=2)
    assert not [message for message in admin.messages if message["type"] == "ERROR"]


async def active_report_snapshots(runtime, device_id, session, report, deferred_rejections=None):
    """Apply a REGISTER active report and return the snapshots it committed."""
    snapshots = []
    await runtime._adopt_active_report(device_id, session, report, snapshots, deferred_rejections)
    return snapshots
