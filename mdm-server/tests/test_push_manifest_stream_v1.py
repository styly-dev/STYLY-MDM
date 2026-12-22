"""Focused contract tests for the manifest-stream server path."""

import asyncio
import errno
import hashlib
import json
import time
import uuid
from contextlib import asynccontextmanager
from pathlib import Path

import aiohttp
import pytest
from aiohttp import web
from aiohttp.test_utils import TestServer

from styly_mdm import push_artifacts
from styly_mdm.push_artifacts import ArtifactStore
from styly_mdm.push_job_manager import PushJobManager
from styly_mdm.push_job_store import PushJobStore, now_ms
from styly_mdm.push_runtime import PushRuntime, _ManifestUploadPaths
from styly_mdm.push_jobs import PushJobError
from styly_mdm.push_jobs import DeviceState, ProgressEvent
from styly_mdm.push_scheduler import PushScheduler
from styly_mdm.push_transfer_leases import PushTransferLeases
from styly_mdm.transfer_registry import TransferKey
from push_test_helpers import downloading_job, manager, ready_job, session_runtime_for


@asynccontextmanager
async def _server_for(runtime):
    app = web.Application()
    app.router.add_get("/artifacts/{artifact_id}/manifest", runtime.manifest_handler)
    app.router.add_get("/artifacts/{artifact_id}", runtime.artifact_handler)
    server = TestServer(app)
    await server.start_server()
    try:
        yield server
    finally:
        await server.close()


@pytest.fixture
def manifest_artifact(tmp_path):
    store = PushJobStore(tmp_path / "push_jobs.sqlite3")
    artifacts = ArtifactStore(tmp_path)
    artifact_id = str(uuid.uuid4())
    blob = b"large-file-bytes-and-small-file-bytes"
    files = [
        {"path": "video.bin", "size": 20, "sha256": hashlib.sha256(blob[:20]).hexdigest()},
        {"path": "assets/a.bin", "size": len(blob) - 20,
         "sha256": hashlib.sha256(blob[20:]).hexdigest()},
    ]
    manifest = json.dumps(
        {"version": 1, "files": files}, ensure_ascii=False, separators=(",", ":")
    ).encode("utf-8")
    directory = artifacts.artifact_root / artifact_id
    directory.mkdir()
    (directory / "data").write_bytes(blob)
    (directory / "manifest.json").write_bytes(manifest)
    digest = hashlib.sha256(manifest).hexdigest()
    store._call_sync(
        lambda conn: conn.execute(
            "INSERT INTO push_artifacts(artifact_id, storage_name, display_filename, "
            "byte_size, sha256, entry_count, artifact_format, created_at) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            (artifact_id, artifact_id, "source.bin", len(blob), digest, len(files),
             "push_manifest_v1", now_ms()),
        )
    )
    runtime = object.__new__(PushRuntime)
    runtime.store = store
    runtime.artifacts = artifacts
    runtime.leases = PushTransferLeases()
    try:
        yield runtime, artifact_id, digest, manifest, blob
    finally:
        store.close()


@pytest.mark.asyncio
async def test_manifest_and_blob_share_authenticated_manifest_etag(manifest_artifact):
    runtime, artifact_id, digest, manifest, blob = manifest_artifact
    key = TransferKey("push", "D1", "job", 1)
    lease = runtime.leases.issue(key, artifact_id, wait_for_manifest=True)
    assert lease.preparing

    async with _server_for(runtime) as server, aiohttp.ClientSession() as client:
        manifest_url = server.make_url(
            f"/artifacts/{artifact_id}/manifest?lease={lease.token}"
        )
        response = await client.get(manifest_url)
        assert response.status == 200
        assert response.headers["Content-Type"].startswith("application/json")
        assert response.headers["ETag"] == f'"{digest}"'
        assert await response.read() == manifest

        blob_url = server.make_url(f"/artifacts/{artifact_id}?lease={lease.token}")
        response = await client.get(
            blob_url, headers={"Range": "bytes=11-", "If-Match": f'"{digest}"'}
        )
        assert response.status == 206
        assert response.headers["Content-Type"] == "application/octet-stream"
        assert response.headers["ETag"] == f'"{digest}"'
        assert await response.read() == blob[11:]

        response = await client.get(
            f"{server.make_url(f'/artifacts/{artifact_id}/manifest')}"
        )
        assert response.status == 409
        await response.read()


@pytest.mark.asyncio
async def test_manifest_get_sends_the_verified_bytes_if_the_path_changes(manifest_artifact, monkeypatch):
    runtime, artifact_id, _digest, manifest, _blob = manifest_artifact
    path = runtime.artifacts.artifact_root / artifact_id / "manifest.json"
    lease = runtime.leases.issue(TransferKey("push", "D1", "job", 1), artifact_id, wait_for_manifest=True)
    prepare = web.StreamResponse.prepare

    async def change_after_validation(response, request):
        if response.status == 200:
            path.write_bytes(b"x" * len(manifest))
        return await prepare(response, request)

    monkeypatch.setattr(web.StreamResponse, "prepare", change_after_validation)
    async with _server_for(runtime) as server, aiohttp.ClientSession() as client:
        url = server.make_url(f"/artifacts/{artifact_id}/manifest?lease={lease.token}")
        response = await client.get(url)
        assert response.status == 200
        assert await response.read() == manifest
        # Each new request must independently reject the same-length replacement.
        response = await client.get(url)
        assert response.status == 404
        await response.read()


@pytest.mark.asyncio
async def test_manifest_read_limit_preconditions_and_ranges_preserve_lease_state(manifest_artifact, monkeypatch):
    runtime, artifact_id, digest, manifest, _blob = manifest_artifact
    lease = runtime.leases.issue(TransferKey("push", "D1", "job", 1), artifact_id, wait_for_manifest=True)
    record = await runtime.store.artifact_record(artifact_id)
    root = runtime.artifacts.artifact_root
    limit = "styly_mdm.push_artifacts.MANIFEST_PROTOCOL_MAX_METADATA_BYTES"
    async with _server_for(runtime) as server, aiohttp.ClientSession() as client:
        url = server.make_url(f"/artifacts/{artifact_id}/manifest?lease={lease.token}")
        monkeypatch.setattr(limit, len(manifest) - 1)
        assert not PushJobManager._artifact_file_available(record, root)
        response = await client.get(url)
        assert response.status == 404
        await response.read()
        monkeypatch.setattr(limit, len(manifest))
        assert PushJobManager._artifact_file_available(record, root)
        response = await client.head(url)
        assert response.status == 200
        assert response.content_length == len(manifest)
        assert await response.read() == b""
        response = await client.get(url, headers={"If-Match": '"wrong"'})
        assert response.status == 412
        assert await response.read() == b""
        response = await client.get(url, headers={"Range": f"bytes={len(manifest)}-"})
        assert response.status == 416
        assert await response.read() == b""
        response = await client.get(url, headers={"Range": "bytes=1-", "If-Match": f'"{digest}"'})
        assert response.status == 206
        assert response.headers["Content-Range"] == f"bytes 1-{len(manifest) - 1}/{len(manifest)}"
        assert response.headers["Cache-Control"] == "no-store"
        assert await response.read() == manifest[1:]
    assert lease.preparing


@pytest.mark.asyncio
@pytest.mark.parametrize("route,file_name,method", [
    ("/manifest", "manifest.json", "open"),
    ("", "data", "stat"),
])
async def test_temporary_read_error_asks_the_headset_to_retry(
    manifest_artifact, monkeypatch, route, file_name, method,
):
    runtime, artifact_id, _digest, manifest, blob = manifest_artifact
    lease = runtime.leases.issue(TransferKey("push", "D1", "job", 1), artifact_id, wait_for_manifest=True)
    original = getattr(Path, method)
    failing = True

    def fail_while_busy(self, *args, **kwargs):
        if failing and self.name == file_name:
            raise OSError(errno.EIO, "Input/output error")
        return original(self, *args, **kwargs)

    monkeypatch.setattr(Path, method, fail_while_busy)
    async with _server_for(runtime) as server, aiohttp.ClientSession() as client:
        url = server.make_url(f"/artifacts/{artifact_id}{route}?lease={lease.token}")
        response = await client.get(url)
        assert response.status == 503
        await response.read()
        assert lease.preparing

        failing = False
        response = await client.get(url)
        assert response.status == 200
        assert await response.read() == (manifest if route else blob)

        (runtime.artifacts.artifact_root / artifact_id / file_name).unlink()
        response = await client.get(url)
        assert response.status == 404
        await response.read()


@pytest.mark.asyncio
async def test_startup_keeps_a_job_whose_manifest_cannot_be_read_yet(tmp_path, monkeypatch):
    store = PushJobStore(tmp_path / "jobs.sqlite3")
    try:
        jobs = PushJobManager(store)
        root = tmp_path
        job = await ready_job(store, jobs)
        manifest_path = root / job["artifact"]["artifact_id"] / "manifest.json"
        original = Path.open

        def too_many_open_files(self, *args, **kwargs):
            if self.name == "manifest.json":
                raise OSError(errno.EMFILE, "Too many open files")
            return original(self, *args, **kwargs)

        with monkeypatch.context() as patch:
            patch.setattr(Path, "open", too_many_open_files)
            assert jobs.reconcile_missing_artifacts_sync(root) == []
        assert (await store.get_snapshot(job["job_id"]))["state"] == "ready"

        manifest_path.unlink()
        manifest_path.mkdir()  # A wrong file type is not a temporary failure.
        (failed,) = jobs.reconcile_missing_artifacts_sync(root)
        assert failed["state"] == "failed"
    finally:
        store.close()


@pytest.mark.asyncio
async def test_manifest_availability_requires_matching_identity_and_metadata(manifest_artifact):
    runtime, artifact_id, _digest, manifest, _blob = manifest_artifact
    root = runtime.artifacts.artifact_root
    record = await runtime.store.artifact_record(artifact_id)
    assert record is not None
    assert not PushJobManager._artifact_file_available({**record, "sha256": "0" * 64}, root)
    assert not PushJobManager._artifact_file_available({**record, "entry_count": 1}, root)

    # A matching hash alone cannot establish the version or total data length.
    files = json.loads(manifest)["files"]
    wrong_sizes = [{**files[0], "size": files[0]["size"] + 1}, files[1]]
    for value in ([], {"version": 2, "files": files}, {"version": 1, "files": wrong_sizes}):
        data = json.dumps(value).encode()
        (root / artifact_id / "manifest.json").write_bytes(data)
        record["sha256"] = hashlib.sha256(data).hexdigest()
        assert not PushJobManager._artifact_file_available(record, root)


@pytest.mark.asyncio
async def test_manifest_lease_has_bounded_preparation_and_nonrenewable_ready_signal(
    manifest_artifact
):
    runtime, artifact_id, _digest, manifest, _blob = manifest_artifact
    key = TransferKey("push", "D1", "job", 1)
    lease = runtime.leases.issue(key, artifact_id, wait_for_manifest=True)
    runtime.leases.accept(key, lease.token)
    scheduler = object.__new__(PushScheduler)
    scheduler.leases = runtime.leases
    scheduler.reconciliation_timeout = 1800.0
    scheduler.sessions = lambda: {"D1": object()}

    lease.preparation_started -= 61.0
    assert not scheduler._transfer_is_stalled(lease)
    lease.preparation_started -= 1801.0
    assert scheduler._transfer_is_stalled(lease)
    lease.preparation_started = time.monotonic()
    manifest_request_ready_at = lease.preparation_started

    async with _server_for(runtime) as server, aiohttp.ClientSession() as client:
        url = server.make_url(f"/artifacts/{artifact_id}/manifest?lease={lease.token}")
        response = await client.get(url)
        assert response.status == 200
        assert await response.read() == manifest
    # Closing the test server waits for the handler to finish publishing readiness.
    assert not lease.preparing
    ready_at = lease.last_progress
    assert ready_at >= manifest_request_ready_at

    lease.last_progress -= 61.0
    stalled_at = lease.last_progress
    assert scheduler._transfer_is_stalled(lease)

    # Re-fetching a manifest cannot renew a stalled blob lease.
    async with _server_for(runtime) as server, aiohttp.ClientSession() as client:
        url = server.make_url(f"/artifacts/{artifact_id}/manifest?lease={lease.token}")
        response = await client.get(url)
        assert response.status == 200
        await response.read()
    assert lease.last_progress == stalled_at

    # Actual blob bytes do renew the transfer watchdog after manifest readiness.
    runtime.leases.progress(lease.token, 1024)
    assert lease.last_progress >= ready_at
    assert not scheduler._transfer_is_stalled(lease)
    for _ in range(3):
        lease.last_progress -= 59.0
        runtime.leases.progress(lease.token, 1024)
        assert not scheduler._transfer_is_stalled(lease)


@pytest.mark.asyncio
async def test_data_file_that_ends_early_closes_the_connection(manifest_artifact, monkeypatch):
    runtime, artifact_id, _digest, _manifest, blob = manifest_artifact
    lease = runtime.leases.issue(TransferKey("push", "D1", "job", 1), artifact_id)
    original = push_artifacts.is_file_of_size

    def truncate_after_check(path, size):
        available = original(path, size)
        path.write_bytes(blob[:-1])
        return available

    monkeypatch.setattr(push_artifacts, "is_file_of_size", truncate_after_check)
    async with _server_for(runtime) as server, aiohttp.ClientSession() as client:
        response = await client.get(server.make_url(f"/artifacts/{artifact_id}?lease={lease.token}"))
        assert response.status == 200
        with pytest.raises(aiohttp.ClientPayloadError):
            await asyncio.wait_for(response.read(), 5)


def test_push_command_keeps_legacy_zip_and_manifest_wire_contract():
    snapshot = {
        "job_id": "job-id",
        "mode": "push",
        "dest_path": "/sdcard/Download",
        "devices": {"D1": {"dispatch_revision": 3, "attempt": 1}},
    }
    zip_command = PushScheduler._command(
        {
            **snapshot,
            "artifact": {
                "artifact_id": "old-zip",
                "url": "/artifacts/old-zip",
                "display_filename": "old.zip",
                "byte_size": 23,
                "etag": '"zip-sha"',
                "sha256": "zip-sha",
            },
        },
        "D1",
        "https://mdm.example",
        lease_token="lease-token",
    )
    assert "artifact_format" not in zip_command
    assert zip_command["artifact_sha256"] == "zip-sha"
    assert zip_command["artifact_etag"] == '"zip-sha"'

    stream_command = PushScheduler._command(
        {
            **snapshot,
            "artifact": {
                "artifact_id": "stream-id",
                "url": "/artifacts/stream-id",
                "artifact_format": "push_manifest_v1",
                "display_filename": "source.bin",
                "byte_size": 45,
                "etag": '"manifest-sha"',
                "sha256": "manifest-sha",
            },
        },
        "D1",
        "https://mdm.example",
        lease_token="lease-token",
    )
    assert stream_command["artifact_format"] == "push_manifest_v1"
    assert stream_command["artifact_size"] == 45
    assert stream_command["artifact_etag"] == '"manifest-sha"'
    assert stream_command["manifest_sha256"] == "manifest-sha"
    assert stream_command["manifest_url"].startswith(
        "https://mdm.example/artifacts/stream-id/manifest?lease="
    )
    assert stream_command["artifact_url"].startswith(
        "https://mdm.example/artifacts/stream-id?lease="
    )
    assert "artifact_sha256" not in stream_command


@pytest.mark.parametrize(
    "paths",
    [
        ["Folder/a.bin", "folder/b.bin"],
        ["Café/a.bin", "Cafe\u0301/b.bin"],
        ["picked/one/Café/dir/a.bin", "picked/one/Cafe\u0301/dir/b.bin"],
        ["README.txt", "readme.TXT"],
        ["Folder", "folder/child.bin"],
        ["folder/child.bin", "Folder"],
    ],
)
def test_manifest_rejects_case_and_unicode_path_aliases(paths):
    index = _ManifestUploadPaths()
    index.add(paths[0])
    with pytest.raises(PushJobError):
        index.add(paths[1])


@pytest.mark.parametrize("over_limit", ["/".join(["a"] * 129), "é" * 2048 + "x"])
def test_manifest_rejects_overlong_destination_paths_on_arrival(over_limit):
    with pytest.raises(PushJobError, match="protocol limits"):
        _ManifestUploadPaths().add("picked/" + over_limit)


def test_manifest_rejects_overlong_bare_file_on_arrival():
    with pytest.raises(PushJobError, match="protocol limits"):
        _ManifestUploadPaths().add("é" * 2048 + "x")


def test_artifact_cleanup_is_idempotent_and_rejects_unsafe_names(tmp_path):
    for name in ("old.zip", "manifest"):
        path = tmp_path / name
        if name == "old.zip":
            path.write_bytes(b"zip")
        else:
            path.mkdir()
            (path / "data").write_bytes(b"data")
        assert ArtifactStore.remove_artifact(tmp_path, name)
        assert not path.exists()
        assert not ArtifactStore.remove_artifact(tmp_path, name)

    for name in ("", ".", "..", "../live", "dir/../live", str(tmp_path / "live")):
        with pytest.raises(ValueError):
            ArtifactStore.remove_artifact(tmp_path, name)


def test_only_cleanup_accepts_a_link_to_another_artifact(tmp_path):
    store = ArtifactStore(tmp_path)
    target = store.artifact_root / "live"
    target.mkdir()
    (target / "data").write_text("keep")
    link = store.artifact_root / "link"
    try:
        link.symlink_to(target, target_is_directory=True)
    except OSError as error:
        if getattr(error, "winerror", None) == 1314:
            pytest.skip("Windows symlink privilege unavailable")
        raise
    record = {"storage_name": link.name, "artifact_format": "push_manifest_v1"}
    with pytest.raises(ValueError):
        store.path_for_record(record)
    with pytest.raises(ValueError):
        store.manifest_path_for_record(record)
    assert store.remove_artifact(store.artifact_root, link.name)
    assert not link.is_symlink()
    assert (target / "data").read_text() == "keep"


@pytest.mark.asyncio
async def test_manifest_artifact_can_recover_after_late_reconciliation_timeout(
    manager, tmp_path
):
    created = await downloading_job(manager.store, manager)
    await manager.mark_reconciling(
        created["job_id"], "D1", expected={DeviceState.DOWNLOADING},
        reason="device_disconnect", deadline=1,
    )
    await manager.mark_unconfirmed(
        created["job_id"], "D1", "old-process", "deadline",
        expected_deadline=1, observed_now=2,
    )
    current = await manager.get_snapshot(created["job_id"])
    result, snapshots = await manager.resume_interrupted(
        created["job_id"],
        "D1",
        attempt=1,
        artifact_id=created["artifact"]["artifact_id"],
        dispatch_revision=current["devices"]["D1"]["dispatch_revision"],
        validated_offset=1,
        reason="download_interrupted",
        artifact_root=tmp_path,
    )
    assert result == "requeued"
    assert snapshots[0]["devices"]["D1"]["state"] == "queued"


async def _advance_to_phase(runtime, job, phase):
    identity = {
        "job_id": job["job_id"], "attempt": 1,
        "artifact_id": job["artifact"]["artifact_id"],
    }
    size = job["artifact"]["byte_size"]
    await runtime._handle_phase("D1", {**identity, "phase": "validating"})
    await runtime._handle_transfer_complete("D1", {**identity, "received_size": size})
    if phase == "applying":
        await runtime._handle_validation_complete("D1", identity)
        await runtime._handle_phase("D1", {**identity, "phase": "applying"})
    assert (await runtime.manager.assignment(job["job_id"], "D1"))["state"] == phase
    return {
        **identity, "status": "interrupted", "phase": phase,
        "revision": job["devices"]["D1"]["dispatch_revision"],
        "validated_offset": size, "reason": "storage_write_failed",
    }


@pytest.mark.asyncio
@pytest.mark.parametrize("phase", ["validating", "applying"])
async def test_manifest_storage_failure_after_download_waits_for_manual_resume(manager, phase):
    job = await downloading_job(manager.store, manager)
    runtime, session = session_runtime_for(manager)
    report = await _advance_to_phase(runtime, job, phase)
    await runtime._handle_reconcile_report(session, "D1", report)

    assert session.ws.messages == []
    paused = await manager.get_snapshot(job["job_id"])
    device = paused["devices"]["D1"]
    assert device["state"] == "queued" and device["queue_reason"] == "download_interrupted"
    assert device["resume_required"] and device["cancellable"]
    assert device["validated_offset"] == report["validated_offset"]
    following = await ready_job(manager.store, manager)
    await manager.store.enable_dispatch(following["job_id"])
    assert await manager.claim_next(["D1"]) is None

    await runtime._handle_reconcile_report(session, "D1", report)
    assert await manager.get_snapshot(job["job_id"]) == paused
    await manager.store.enable_dispatch(job["job_id"], ["D1"])
    await runtime._handle_reconcile_report(session, "D1", report)
    assert session.ws.messages == []
    claim = await manager.claim_next(["D1"])
    assert claim["job"]["job_id"] == job["job_id"]
    assert claim["dispatch_revision"] == report["revision"]
    await manager.prepare_dispatch(job["job_id"], "D1", accept_deadline=now_ms() + 60_000)
    await manager.record_progress(job["job_id"], "D1", ProgressEvent.ACCEPTED)
    await _advance_to_phase(runtime, job, "applying")
    result = await manager.settle_result(job["job_id"], "D1", 1, "success", added=1)
    assert result.accepted
    assert (await manager.claim_next(["D1"]))["job"]["job_id"] == following["job_id"]


@pytest.mark.asyncio
@pytest.mark.parametrize("phase", ["validating", "applying"])
@pytest.mark.parametrize("legacy_zip, overrides", [
    (True, {}),
    (False, {"reason": "download_interrupted"}),
    (False, {"reason": "server_lease_revoked"}),
    (False, {"revision": 999}),
    (False, {"artifact_id": "unrelated"}),
    (False, {"validated_offset": 5}),
])
async def test_post_download_resume_rejects_other_reports(manager, phase, legacy_zip, overrides):
    job = await downloading_job(manager.store, manager, legacy_zip=legacy_zip)
    runtime, session = session_runtime_for(manager)
    report = await _advance_to_phase(runtime, job, phase)
    before = await manager.get_snapshot(job["job_id"])
    await runtime._handle_reconcile_report(session, "D1", {**report, **overrides})
    assert session.ws.messages[-1]["type"] == "PUSH_RESUME_REJECTED"
    assert await manager.get_snapshot(job["job_id"]) == before
