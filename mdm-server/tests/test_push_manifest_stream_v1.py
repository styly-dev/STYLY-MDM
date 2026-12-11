"""Focused contract tests for the manifest-stream server path."""

import hashlib
import json
import time
import uuid
from contextlib import asynccontextmanager

import aiohttp
import pytest
from aiohttp import web
from aiohttp.test_utils import TestServer

from styly_mdm.push_artifacts import ArtifactStore
from styly_mdm.push_job_store import PushJobStore, now_ms
from styly_mdm.push_runtime import PushRuntime, _ManifestUploadPaths
from styly_mdm.push_jobs import PushJobError
from styly_mdm.push_jobs import DeviceState, ProgressEvent, ProtocolMode, canonicalize_create_request
from styly_mdm.push_scheduler import PushScheduler
from styly_mdm.push_transfer_leases import PushTransferLeases
from styly_mdm.transfer_registry import TransferKey
from push_test_helpers import CAPS, manager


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
    assert not lease.manifest_ready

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

    lease.accepted_at -= 61.0
    assert not scheduler._transfer_is_stalled(lease)
    lease.accepted_at -= 1801.0
    assert scheduler._transfer_is_stalled(lease)
    lease.accepted_at = time.monotonic()
    manifest_request_ready_at = lease.accepted_at

    async with _server_for(runtime) as server, aiohttp.ClientSession() as client:
        url = server.make_url(f"/artifacts/{artifact_id}/manifest?lease={lease.token}")
        response = await client.get(url)
        assert response.status == 200
        assert await response.read() == manifest
    # Closing the test server waits for the handler to finish publishing readiness.
    assert lease.manifest_ready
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


@pytest.mark.parametrize("limit_path", ["/".join(["a"] * 128), "é" * 2048])
def test_manifest_path_limits_apply_after_stripping_the_picked_folder(limit_path):
    index = _ManifestUploadPaths()
    index.add("picked/" + limit_path)
    index.add("picked/ok")

    # A different root makes the first path unstrippable.
    with pytest.raises(PushJobError, match="protocol limits"):
        index.add("another/file")


@pytest.mark.parametrize("over_limit", ["/".join(["a"] * 129), "é" * 2048 + "x"])
def test_manifest_rejects_overlong_destination_paths_on_arrival(over_limit):
    with pytest.raises(PushJobError, match="protocol limits"):
        _ManifestUploadPaths().add("picked/" + over_limit)
    index = _ManifestUploadPaths()
    index.add("bare-file")
    with pytest.raises(PushJobError, match="protocol limits"):
        index.add(over_limit)


@pytest.mark.asyncio
async def test_manifest_artifact_can_recover_after_late_reconciliation_timeout(
    manager, tmp_path
):
    store = manager.store
    request = canonicalize_create_request({
        "client_request_id": str(uuid.uuid4()),
        "target_devices": ["D1"],
        "mode": "push",
        "dest_path": "/sdcard/STYLY/content",
        "source": {
            "display_name": "payload",
            "declared_file_count": 1,
            "declared_total_bytes": 4,
        },
    })
    _, created = await store.create_job(
        request, {"D1": (ProtocolMode.JOB_V1, CAPS)}, 60_000
    )
    await store.start_upload(created["job_id"])
    artifact_id = str(uuid.uuid4())
    artifact_root = tmp_path / "push-artifacts"
    directory = artifact_root / artifact_id
    directory.mkdir(parents=True)
    data = b"data"
    manifest = json.dumps(
        {"version": 1, "files": [{
            "path": "data.bin", "size": len(data),
            "sha256": hashlib.sha256(data).hexdigest(),
        }]}, separators=(",", ":"),
    ).encode("utf-8")
    (directory / "data").write_bytes(data)
    (directory / "manifest.json").write_bytes(manifest)
    snapshot = await store.publish_artifact(created["job_id"], {
        "artifact_id": artifact_id,
        "storage_name": artifact_id,
        "display_filename": "payload.bin",
        "byte_size": len(data),
        "sha256": hashlib.sha256(manifest).hexdigest(),
        "entry_count": 1,
        "artifact_format": "push_manifest_v1",
    })
    assert snapshot["actual_file_count"] == 1
    assert snapshot["actual_total_bytes"] == len(data)

    await store.enable_dispatch(created["job_id"])
    await manager.claim_next(["D1"])
    await manager.prepare_dispatch(created["job_id"], "D1", accept_deadline=1)
    await manager.record_progress(created["job_id"], "D1", ProgressEvent.ACCEPTED)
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
        artifact_id=artifact_id,
        dispatch_revision=current["devices"]["D1"]["dispatch_revision"],
        validated_offset=2,
        reason="download_interrupted",
        artifact_root=artifact_root,
    )
    assert result == "requeued"
    assert snapshots[0]["devices"]["D1"]["state"] == "queued"
