"""Schema upgrade backup, retry-job linkage, artifact GC, and action flags."""

import json
import sqlite3
import threading
import uuid
from pathlib import Path

import pytest

from styly_mdm import server
from styly_mdm.push_artifacts import ArtifactStore
from styly_mdm.push_job_manager import PushJobManager
from styly_mdm.push_job_store import PushJobStore, StoreConflict
from styly_mdm.push_jobs import ProtocolMode, assignment_actions, canonicalize_create_request
from styly_mdm.push_runtime import PushRuntime
from push_test_helpers import CAPS, publish_manifest, seed_legacy_zip


async def _ready_job(manager: PushJobManager, root: Path, states: dict[str, str], *, legacy_zip=False) -> dict:
    request = canonicalize_create_request({
        'client_request_id': str(uuid.uuid4()), 'target_devices': list(states),
        'mode': 'push', 'dest_path': '/sdcard/STYLY/content',
        'source': {'display_name': 'content', 'declared_file_count': 1, 'declared_total_bytes': 4},
    })
    capabilities = ['push_job_id_v1', 'push_resume_v1'] if legacy_zip else sorted(CAPS)
    _, job = await manager.store.create_job(
        request, {device: (ProtocolMode.JOB_V1, capabilities) for device in states}, 600_000,
    )
    job_id = job['job_id']
    publish = seed_legacy_zip if legacy_zip else publish_manifest
    await publish(manager.store, job_id, b'data', root=root)

    def settle(conn):
        conn.execute(
            "UPDATE push_jobs SET state='completed_with_errors', terminal_at=1 WHERE job_id=?",
            (job_id,),
        )
        for device, state in states.items():
            conn.execute(
                "UPDATE push_job_devices SET state=?, failure_code=?, dispatch_revision=1, "
                "dispatch_capability_snapshot_json=? WHERE job_id=? AND device_id=?",
                (state, None if state == 'succeeded' else 'download_failed',
                 json.dumps(capabilities), job_id, device),
            )
    await manager.store._call(settle)
    return await manager.get_snapshot(job_id)


def _downgrade_to_schema_one(path: Path) -> None:
    with sqlite3.connect(path) as conn:
        conn.execute('DROP INDEX ix_push_jobs_retry_of')
        conn.execute('ALTER TABLE push_jobs DROP COLUMN retry_of_job_id')
        conn.execute('ALTER TABLE push_job_devices DROP COLUMN dispatch_revision')
        conn.execute('ALTER TABLE push_job_devices DROP COLUMN cancel_requested_at')
        conn.execute('ALTER TABLE push_artifacts DROP COLUMN artifact_format')
        conn.execute("UPDATE server_metadata SET value='1' WHERE key='schema_version'")


def _downgrade_to_schema_three(path: Path) -> None:
    with sqlite3.connect(path) as conn:
        conn.execute("ALTER TABLE push_artifacts DROP COLUMN artifact_format")
        conn.execute("UPDATE server_metadata SET value='3' WHERE key='schema_version'")


@pytest.mark.parametrize('setting,value', [
    ('MDM_PUSH_MANIFEST_MAX_BYTES', '0'),
    ('MDM_PUSH_MANIFEST_MAX_ENTRIES', '100001'),
])
def test_invalid_manifest_limit_leaves_schema_three_untouched(tmp_path, monkeypatch, setting, value):
    path = tmp_path / 'push_jobs.sqlite3'
    PushJobStore(path).close()
    _downgrade_to_schema_three(path)
    monkeypatch.setenv(setting, value)

    with pytest.raises(ValueError, match=setting):
        PushRuntime(server, tmp_path)

    with sqlite3.connect(path) as conn:
        assert conn.execute(
            "SELECT value FROM server_metadata WHERE key='schema_version'"
        ).fetchone()[0] == '3'
        assert 'artifact_format' not in {row[1] for row in conn.execute('PRAGMA table_info(push_artifacts)')}
    assert not (tmp_path / 'push_jobs.sqlite3.v3.bak').exists()


@pytest.mark.asyncio
async def test_schema_three_zip_artifact_survives_manifest_upgrade(tmp_path):
    path = tmp_path / 'push_jobs.sqlite3'
    store = PushJobStore(path)
    job = await _ready_job(PushJobManager(store), tmp_path, {'D1': 'failed'}, legacy_zip=True)
    store.close()
    _downgrade_to_schema_three(path)

    upgraded = PushJobStore(path)
    try:
        snapshot = await upgraded.get_snapshot(job['job_id'])
        assert snapshot['artifact']['artifact_format'] == 'zip'
        assert snapshot['artifact']['artifact_id'] == job['artifact']['artifact_id']
        assert upgraded.backup_path(3).is_file()
        created, retry = await PushJobManager(upgraded).retry_failed(
            job['job_id'], str(uuid.uuid4()), artifact_root=tmp_path,
            target_devices={'D1'}, online_devices={'D1'},
        )
        assert created and retry['artifact'] == snapshot['artifact']
    finally:
        upgraded.close()


@pytest.mark.asyncio
async def test_schema_one_upgrade_writes_restorable_backup_first(tmp_path):
    path = tmp_path / 'push_jobs.sqlite3'
    store = PushJobStore(path)
    manager = PushJobManager(store)
    job = await _ready_job(manager, tmp_path, {'D1': 'failed'}, legacy_zip=True)
    store.close()
    _downgrade_to_schema_one(path)

    upgraded = PushJobStore(path)
    try:
        snapshot = await upgraded.get_snapshot(job['job_id'])
        assert snapshot['devices'].keys() == {'D1'}
        assert snapshot['artifact']['artifact_format'] == 'zip'
        assert snapshot['artifact']['artifact_id'] == job['artifact']['artifact_id']
    finally:
        upgraded.close()

    backup = tmp_path / 'push_jobs.sqlite3.v1.bak'
    assert backup.is_file()
    assert not (tmp_path / 'push_jobs.sqlite3.v1.bak.tmp').exists()
    with sqlite3.connect(backup) as conn:
        assert conn.execute(
            "SELECT value FROM server_metadata WHERE key='schema_version'"
        ).fetchone()[0] == '1'
        columns = {row[1] for row in conn.execute('PRAGMA table_info(push_job_devices)')}
        assert 'cancel_requested_at' not in columns
        assert 'artifact_format' not in {row[1] for row in conn.execute('PRAGMA table_info(push_artifacts)')}
        assert conn.execute('SELECT artifact_id FROM push_artifacts').fetchall() == [
            (job['artifact']['artifact_id'],)
        ]
        assert conn.execute(
            'SELECT job_id FROM push_jobs'
        ).fetchall() == [(job['job_id'],)]
    with sqlite3.connect(path) as conn:
        assert conn.execute(
            "SELECT value FROM server_metadata WHERE key='schema_version'"
        ).fetchone()[0] == str(PushJobStore.SCHEMA_VERSION)


def test_new_or_current_database_writes_no_backup(tmp_path):
    path = tmp_path / 'push_jobs.sqlite3'
    PushJobStore(path).close()
    PushJobStore(path).close()
    assert sorted(p.name for p in tmp_path.glob('*.bak')) == []


@pytest.mark.parametrize('upgrade', [False, True])
def test_initialization_failure_rolls_back_schema_changes(tmp_path, upgrade):
    path = tmp_path / 'jobs.sqlite3'
    if upgrade:
        PushJobStore(path).close()
        _downgrade_to_schema_one(path)

    with sqlite3.connect(path, isolation_level=None) as conn:
        conn.row_factory = sqlite3.Row
        before = [tuple(row) for row in conn.execute(
            'SELECT type, name, sql FROM sqlite_master ORDER BY type, name'
        )]

        def deny_final_index(action, name, _table, _database, _trigger):
            if action == sqlite3.SQLITE_CREATE_INDEX and name == 'ix_push_jobs_retry_of':
                return sqlite3.SQLITE_DENY
            return sqlite3.SQLITE_OK

        conn.set_authorizer(deny_final_index)
        with pytest.raises(sqlite3.DatabaseError, match='not authorized'):
            PushJobStore._initialize(conn)
        conn.set_authorizer(None)

        assert not conn.in_transaction
        assert [tuple(row) for row in conn.execute(
            'SELECT type, name, sql FROM sqlite_master ORDER BY type, name'
        )] == before
        if upgrade:
            assert conn.execute(
                "SELECT value FROM server_metadata WHERE key='schema_version'"
            ).fetchone()[0] == '1'


@pytest.mark.asyncio
async def test_retry_job_is_linked_by_indexed_column(tmp_path):
    store = PushJobStore(tmp_path / 'jobs.sqlite3')
    manager = PushJobManager(store)
    try:
        original = await _ready_job(manager, tmp_path, {'D1': 'failed', 'D2': 'succeeded'})
        _, retry = await manager.retry_failed(
            original['job_id'], str(uuid.uuid4()), artifact_root=tmp_path,
            target_devices={'D1', 'D2'}, online_devices={'D1', 'D2'},
        )
        linked = await store._call(lambda conn: conn.execute(
            'SELECT retry_of_job_id FROM push_jobs WHERE job_id=?', (retry['job_id'],),
        ).fetchone()[0])
        assert linked == original['job_id']
        snapshot = await manager.get_snapshot(original['job_id'])
        assert snapshot['devices']['D1']['retry_job_id'] == retry['job_id']
        assert snapshot['devices']['D2']['retry_job_id'] is None
        plan = await store._call(lambda conn: ' '.join(
            str(row[3]) for row in conn.execute(
                'EXPLAIN QUERY PLAN SELECT job_id FROM push_jobs WHERE retry_of_job_id=?',
                (original['job_id'],),
            )
        ))
        assert 'ix_push_jobs_retry_of' in plan
    finally:
        store.close()


@pytest.mark.asyncio
async def test_gc_tombstones_in_db_then_unlinks_outside_the_db_worker(tmp_path, monkeypatch):
    store = PushJobStore(tmp_path / 'jobs.sqlite3')
    manager = PushJobManager(store)
    try:
        job = await _ready_job(manager, tmp_path, {'D1': 'succeeded'}, legacy_zip=True)
        artifact_id = job['artifact']['artifact_id']
        unlink_threads = []
        original_unlink = Path.unlink

        def recording_unlink(self, missing_ok=False):
            unlink_threads.append(threading.current_thread().name)
            return original_unlink(self, missing_ok=missing_ok)

        monkeypatch.setattr(Path, 'unlink', recording_unlink)
        assert store.gc_artifacts_sync(tmp_path, retry_window_ms=0, timestamp=10) == [artifact_id]
        assert unlink_threads and 'push-job-db' not in unlink_threads
        assert not (tmp_path / (artifact_id + '.zip')).exists()
        record = await store.artifact_record(artifact_id)
        assert record['retention_state'] == 'deleted'
    finally:
        store.close()


@pytest.mark.asyncio
async def test_startup_and_gc_unlink_only_owned_artifact_links(tmp_path):
    store = PushJobStore(tmp_path / 'jobs.sqlite3')
    manager = PushJobManager(store)
    root = tmp_path / 'artifacts'
    outside = tmp_path / 'outside'
    try:
        job = await _ready_job(manager, root, {'D1': 'succeeded'})
        artifact_id = job['artifact']['artifact_id']
        expired = root / artifact_id
        expired.rename(outside)
        try:
            expired.symlink_to(outside, target_is_directory=True)
        except OSError as error:
            if getattr(error, 'winerror', None) == 1314:
                pytest.skip('Windows symlink privilege unavailable')
            raise

        orphan = root / str(uuid.uuid4())
        orphan.symlink_to(outside, target_is_directory=True)
        old_zip = root / f'{uuid.uuid4()}.zip'
        old_zip.symlink_to(outside / 'data')
        dangling = root / f'.{uuid.uuid4()}.pending'
        dangling.symlink_to(tmp_path / 'missing', target_is_directory=True)
        (root / 'unknown-link').symlink_to(outside, target_is_directory=True)
        (root / f'{uuid.uuid4()}.zip').mkdir()

        names = manager.orphan_artifacts_sync(root)
        assert names == sorted([orphan.name, old_zip.name, dangling.name])
        for name in names:
            assert ArtifactStore.remove_artifact(root, name)
            assert not (root / name).is_symlink()
        assert (root / 'unknown-link').is_symlink()
        assert store.gc_artifacts_sync(root, retry_window_ms=0, timestamp=10) == [artifact_id]
        assert not expired.is_symlink()
        assert (outside / 'data').read_bytes() == b'data'
        assert (await store.artifact_record(artifact_id))['retention_state'] == 'deleted'
    finally:
        store.close()


@pytest.mark.asyncio
async def test_gc_retries_tombstoned_file_after_reopen_and_reports_removal_once(
    tmp_path, monkeypatch
):
    store = PushJobStore(tmp_path / 'jobs.sqlite3')
    manager = PushJobManager(store)
    reopened = None
    try:
        job = await _ready_job(manager, tmp_path, {'D1': 'succeeded'}, legacy_zip=True)
        artifact_id = job['artifact']['artifact_id']
        artifact_path = tmp_path / f'{artifact_id}.zip'
        original_unlink = Path.unlink
        attempts = 0

        def failing_unlink(self, missing_ok=False):
            nonlocal attempts
            if self == artifact_path and attempts == 0:
                attempts += 1
                raise PermissionError('temporary filesystem failure')
            return original_unlink(self, missing_ok=missing_ok)

        monkeypatch.setattr(Path, 'unlink', failing_unlink)
        assert store.gc_artifacts_sync(tmp_path, retry_window_ms=0, timestamp=10) == []
        assert (await store.artifact_record(artifact_id))['retention_state'] == 'deleted'
        assert artifact_path.is_file()

        # Reopening after the tombstone commit models a process exit before unlink.
        store.close()
        reopened = PushJobStore(tmp_path / 'jobs.sqlite3')
        reopened_manager = PushJobManager(reopened)
        assert (await reopened.artifact_record(artifact_id))['retention_state'] == 'deleted'
        assert reopened_manager.gc_artifacts_sync(
            tmp_path, retry_window_ms=0, timestamp=11
        ) == [artifact_id]
        assert not artifact_path.exists()
        assert (await reopened.artifact_record(artifact_id))['retention_state'] == 'deleted'
        assert reopened_manager.gc_artifacts_sync(
            tmp_path, retry_window_ms=0, timestamp=12
        ) == []
    finally:
        store.close()
        if reopened is not None:
            reopened.close()


def _actions(**overrides):
    values = dict(
        job_state='running', dispatch_enabled=True, state='queued',
        queue_reason='download_interrupted', cancel_requested=False, retried=False,
        resume_supported=True, blocking_fence=False,
        artifact_available=True,
    )
    values.update(overrides)
    return assignment_actions(**values)


def test_assignment_actions_rules():
    waiting = _actions()
    assert (waiting.manual_wait, waiting.resume_required, waiting.cancellable) == (True, True, True)
    queued = _actions(queue_reason='awaiting_dispatch')
    assert (queued.manual_wait, queued.resume_required, queued.cancellable) == (False, False, False)
    paused_job = _actions(queue_reason=None, dispatch_enabled=False)
    assert paused_job.resume_required and not paused_job.cancellable
    assert not _actions(resume_supported=False).cancellable
    assert _actions(state='reconciling', queue_reason=None).cancellable
    assert _actions(state='unconfirmed', queue_reason=None).cancellable
    assert _actions(state='unconfirmed', queue_reason=None, blocking_fence=True).cancellable
    for state in ('failed', 'interrupted', 'unconfirmed'):
        assert _actions(state=state, resume_supported=False).cancellable
        assert not _actions(state=state, resume_supported=False, artifact_available=False).cancellable
        assert not _actions(state=state, resume_supported=False, superseded=True).cancellable
    assert _actions(state='unconfirmed', blocking_fence=True, artifact_available=False).cancellable
    assert not _actions(state='succeeded').cancellable
    assert not _actions(state='failed', failure_code='cancelled').cancellable
    for closed in ({'cancel_requested': True}, {'retried': True}):
        flags = _actions(**closed)
        assert not flags.resume_required and not flags.cancellable


@pytest.mark.asyncio
async def test_retried_target_is_not_cancellable_in_snapshot_or_store(tmp_path):
    store = PushJobStore(tmp_path / 'jobs.sqlite3')
    manager = PushJobManager(store)
    try:
        original = await _ready_job(manager, tmp_path, {'D1': 'unconfirmed'})
        job_id = original['job_id']
        await store._call(lambda conn: conn.execute(
            "INSERT INTO push_device_fences(device_id,blocking_job_id,blocking_attempt,"
            "protocol_mode,reason,created_at,updated_at) VALUES ('D1',?,1,'job_v1','timeout',1,1)",
            (job_id,),
        ))
        assert (await manager.get_snapshot(job_id))['devices']['D1']['cancellable'] is True
        await manager.retry_failed(
            job_id, str(uuid.uuid4()), artifact_root=tmp_path, target_devices={'D1'}, online_devices={'D1'},
        )
        assert (await manager.get_snapshot(job_id))['devices']['D1']['cancellable'] is False
        with pytest.raises(StoreConflict):
            await manager.cancel_interrupted(job_id, 'D1')
    finally:
        store.close()


@pytest.mark.asyncio
@pytest.mark.parametrize('fence_owner', ['none', 'self', 'other'])
async def test_withdrawn_unconfirmed_history_retains_artifact_only_for_its_cleanup(tmp_path, fence_owner):
    store = PushJobStore(tmp_path / 'jobs.sqlite3')
    manager = PushJobManager(store)
    try:
        original = await _ready_job(manager, tmp_path, {'D1': 'unconfirmed'})
        job_id = original['job_id']
        other_job = await _ready_job(manager, tmp_path, {'D1': 'unconfirmed'}) if fence_owner == 'other' else None
        if other_job:
            await store._call(lambda conn: conn.execute(
                "UPDATE push_jobs SET dest_path='/sdcard/STYLY/other' WHERE job_id=?", (other_job['job_id'],),
            ))
        if fence_owner != 'none':
            await store._call(lambda conn: conn.execute(
                "INSERT INTO push_device_fences(device_id,blocking_job_id,blocking_attempt,"
                "protocol_mode,reason,created_at,updated_at) VALUES ('D1',?,1,'job_v1','timeout',1,1)",
                (job_id if fence_owner == 'self' else other_job['job_id'],),
            ))
        cancelled = await manager.cancel_interrupted(job_id, 'D1')
        assert cancelled['devices']['D1']['state'] == 'unconfirmed'
        assert not cancelled['devices']['D1']['retryable']
        removed = manager.gc_artifacts_sync(tmp_path, retry_window_ms=0, timestamp=10)
        assert (original['artifact']['artifact_id'] in removed) == (fence_owner != 'self')
    finally:
        store.close()


@pytest.mark.asyncio
@pytest.mark.parametrize('reason', ['expired', 'superseded'])
async def test_non_retryable_terminal_history_cannot_be_withdrawn(tmp_path, reason):
    store = PushJobStore(tmp_path / 'jobs.sqlite3')
    manager = PushJobManager(store)
    try:
        original = await _ready_job(manager, tmp_path, {'D1': 'failed'})
        if reason == 'expired':
            await store._call(lambda conn: conn.execute(
                "UPDATE push_artifacts SET retention_state='deleted' WHERE artifact_id=?",
                (original['artifact']['artifact_id'],),
            ))
        else:
            await _ready_job(manager, tmp_path, {'D1': 'succeeded'})
        before = await manager.get_snapshot(original['job_id'])
        assert not before['devices']['D1']['retryable']
        assert not before['devices']['D1']['cancellable']
        with pytest.raises(StoreConflict):
            await manager.cancel_interrupted(original['job_id'], 'D1')
        assert await manager.get_snapshot(original['job_id']) == before
    finally:
        store.close()
