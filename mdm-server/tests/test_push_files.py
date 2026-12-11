"""Tests for Push job packaging safety and the retired pre-job API boundary."""

import hashlib
import json
import uuid

import aiohttp
from aiohttp.test_utils import TestClient, TestServer
import pytest

import styly_mdm
from styly_mdm import server


@pytest.mark.parametrize(
    "raw, expected",
    [
        ("a.txt", "a.txt"),
        ("folder/sub/a.txt", "folder/sub/a.txt"),
        ("folder\\sub\\a.txt", "folder/sub/a.txt"),
        ("./a/./b.txt", "a/b.txt"),
        ("/abs/path.txt", "abs/path.txt"),
        ("../secret", None),
        ("a/../../b", None),
        ("", None),
        ("   ", None),
        (None, None),
    ],
)
def test_sanitize_relpath(raw, expected):
    assert server.sanitize_relpath(raw) == expected


def test_strip_common_root():
    assert server.strip_common_root(["myfolder/a.txt", "myfolder/sub/b.txt"]) == (
        "myfolder", ["a.txt", "sub/b.txt"]
    )
    assert server.strip_common_root(["a.txt", "b.txt"]) == (None, ["a.txt", "b.txt"])
    assert server.strip_common_root(["config.json"]) == (None, ["config.json"])
    assert server.strip_common_root(["x/a.txt", "y/b.txt"]) == (None, ["x/a.txt", "y/b.txt"])


@pytest.mark.asyncio
async def test_retired_bundle_api_fails_fast_and_does_not_serve_existing_files(tmp_path):
    server._apply_data_dir(str(tmp_path))
    old_bundle_dir = server.BUNDLE_DIR
    old_bundle_dir.mkdir(parents=True)
    old_bundle = old_bundle_dir / "existing.zip"
    old_bundle.write_bytes(b"preserve")
    app = styly_mdm.create_app()

    methods = {(route.method, route.resource.canonical) for route in app.router.routes()}
    assert ("POST", "/api/bundles") in methods
    assert ("POST", "/api/push-jobs/{job_id}/upload") in methods
    assert not any(resource.canonical.startswith("/bundles") for resource in app.router.resources())

    async with TestClient(TestServer(app)) as client:
        form = aiohttp.FormData()
        form.add_field("files", b"payload", filename="payload.txt")
        response = await client.post("/api/bundles", data=form)
        assert response.status == 410
        body = await response.json()
        assert "/api/push-jobs" in body["error"]

        response = await client.get("/bundles/existing.zip")
        assert response.status == 404

    assert old_bundle.read_bytes() == b"preserve"


async def _registered_push_device(session, base):
    device_id = str(uuid.uuid4())
    device = await session.ws_connect(base + "/ws/device")
    await device.send_json({
        "type": "REGISTER",
        "identity_scheme": server.IDENTITY_SCHEME,
        "device_id": device_id,
        "model": "PICO 4 Ultra Enterprise",
        "ip": "127.0.0.1",
        "version_code": 11,
        "version_name": "test",
        "capabilities": ["push_job_id_v1", "push_resume_v1", "push_manifest_v1"],
        "process_instance_id": str(uuid.uuid4()),
        "push_state": {"status": "available"},
        "push_runtime": {"active": None},
    })
    while True:
        message = await device.receive()
        if message.type == aiohttp.WSMsgType.TEXT and json.loads(message.data).get(
            "type"
        ) == "REGISTERED":
            return device_id, device


async def _create_job(session, base, device_id):
    response = await session.post(base + "/api/push-jobs", json={
        "client_request_id": str(uuid.uuid4()),
        "target_devices": [device_id],
        "mode": "push",
        "dest_path": "/sdcard/STYLY/content",
        "source": {
            "display_name": "myfolder",
            "declared_file_count": 4,
            "declared_total_bytes": 64,
        },
    })
    assert response.status == 201
    return await response.json()


async def _create_job_with_source(session, base, device_id, file_count, total_bytes):
    return await session.post(base + "/api/push-jobs", json={
        "client_request_id": str(uuid.uuid4()),
        "target_devices": [device_id],
        "mode": "push",
        "dest_path": "/sdcard/STYLY/content",
        "source": {
            "display_name": "myfolder",
            "declared_file_count": file_count,
            "declared_total_bytes": total_bytes,
        },
    })


@pytest.mark.parametrize(
    ("file_count", "total_bytes", "expected_error"),
    [
        (3, 0, "selected 3 files exceed configured server limit of 2 files"),
        (1, 9, "selected content size 9 bytes exceeds configured server limit of 8 bytes"),
    ],
)
@pytest.mark.asyncio
async def test_job_creation_reports_selected_size_or_count_and_configured_limit(
    tmp_path, monkeypatch, file_count, total_bytes, expected_error
):
    monkeypatch.setenv("MDM_PUSH_MANIFEST_MAX_ENTRIES", "2")
    monkeypatch.setenv("MDM_PUSH_MANIFEST_MAX_BYTES", "8")
    server._apply_data_dir(str(tmp_path))
    async with TestClient(TestServer(styly_mdm.create_app())) as client:
        base = str(client.make_url("/"))[:-1]
        device_id, device = await _registered_push_device(client.session, base)
        try:
            response = await _create_job_with_source(
                client.session, base, device_id, file_count, total_bytes,
            )
            assert response.status == 422
            assert (await response.json())["error"] == expected_error
        finally:
            await device.close()


@pytest.mark.parametrize(
    ("file_count", "total_bytes", "files", "expected_error"),
    [
        (
            2, 0, [("a.bin", b""), ("b.bin", b""), ("c.bin", b"")],
            "received 3 files, exceeding configured server limit of 2 files",
        ),
        (
            1, 8, [("a.bin", b"123456789")],
            "received 9 bytes, exceeding configured server limit of 8 bytes",
        ),
    ],
)
@pytest.mark.asyncio
async def test_upload_reports_received_size_or_count_and_configured_limit(
    tmp_path, monkeypatch, file_count, total_bytes, files, expected_error
):
    monkeypatch.setenv("MDM_PUSH_MANIFEST_MAX_ENTRIES", "2")
    monkeypatch.setenv("MDM_PUSH_MANIFEST_MAX_BYTES", "8")
    server._apply_data_dir(str(tmp_path))
    async with TestClient(TestServer(styly_mdm.create_app())) as client:
        base = str(client.make_url("/"))[:-1]
        device_id, device = await _registered_push_device(client.session, base)
        try:
            response = await _create_job_with_source(
                client.session, base, device_id, file_count, total_bytes,
            )
            assert response.status == 201
            job = await response.json()
            form = aiohttp.FormData(quote_fields=False)
            for filename, data in files:
                form.add_field("files", data, filename=filename)
            response = await client.session.post(base + job["upload_url"], data=form)
            assert response.status == 422
            assert (await response.json())["error"] == expected_error
        finally:
            await device.close()


@pytest.mark.asyncio
async def test_upload_reports_manifest_metadata_size_and_configured_limit(
    tmp_path, monkeypatch
):
    monkeypatch.setenv("MDM_PUSH_MANIFEST_MAX_ENTRIES", "2")
    monkeypatch.setenv("MDM_PUSH_MANIFEST_MAX_BYTES", "8")
    monkeypatch.setenv("MDM_PUSH_MANIFEST_MAX_METADATA_BYTES", "64")
    server._apply_data_dir(str(tmp_path))
    async with TestClient(TestServer(styly_mdm.create_app())) as client:
        base = str(client.make_url("/"))[:-1]
        device_id, device = await _registered_push_device(client.session, base)
        try:
            response = await _create_job_with_source(
                client.session, base, device_id, file_count=1, total_bytes=0,
            )
            assert response.status == 201
            job = await response.json()
            form = aiohttp.FormData(quote_fields=False)
            form.add_field("files", b"", filename="x.bin")
            response = await client.session.post(base + job["upload_url"], data=form)
            assert response.status == 422

            manifest = json.dumps(
                {"version": 1, "files": [{
                    "path": "x.bin",
                    "size": 0,
                    "sha256": hashlib.sha256(b"").hexdigest(),
                }]},
                ensure_ascii=False,
                separators=(",", ":"),
            ).encode("utf-8")
            assert (await response.json())["error"] == (
                f"manifest metadata size {len(manifest):,} bytes exceeds configured manifest metadata "
                "limit of 64 bytes"
            )
        finally:
            await device.close()


@pytest.mark.asyncio
async def test_job_publishes_identical_payload_and_pins_ordered_manifest(tmp_path):
    server._apply_data_dir(str(tmp_path))
    async with TestClient(TestServer(styly_mdm.create_app())) as client:
        base = str(client.make_url("/"))[:-1]
        device_id, device = await _registered_push_device(client.session, base)
        try:
            job = await _create_job(client.session, base, device_id)
            payload = bytes(range(256)) * 4
            form = aiohttp.FormData(quote_fields=False)
            form.add_field("files", payload, filename="payload.bin")
            response = await client.session.post(base + job["upload_url"], data=form)
            assert response.status == 200
            snapshot = await response.json()
            runtime = client.server.app["push_runtime"]
            record = await runtime.store.artifact_record(snapshot["artifact"]["artifact_id"])
            path = runtime.artifacts.path_for_record(record)
            data = path.read_bytes()
            assert data == payload
            manifest = runtime.artifacts.manifest_path_for_record(record).read_bytes()
            assert record["sha256"] == hashlib.sha256(manifest).hexdigest()
            assert json.loads(manifest)["files"] == [{
                "path": "payload.bin", "size": len(payload),
                "sha256": hashlib.sha256(payload).hexdigest(),
            }]
        finally:
            await device.close()


@pytest.mark.asyncio
async def test_job_upload_preserves_folder_order_without_os_metadata(tmp_path):
    server._apply_data_dir(str(tmp_path))
    async with TestClient(TestServer(styly_mdm.create_app())) as client:
        base = str(client.make_url("/"))[:-1]
        device_id, device = await _registered_push_device(client.session, base)
        try:
            job = await _create_job(client.session, base, device_id)
            # Browser FormData sends the filename path literally. Disabling aiohttp's
            # default quote_fields behavior keeps this test transport-equivalent.
            form = aiohttp.FormData(quote_fields=False)
            form.add_field("files", b"AAA", filename="myfolder/a.txt")
            form.add_field("files", b"junk", filename="myfolder/.DS_Store")
            form.add_field("files", b"literal", filename="myfolder/percent%2Fname.txt")
            form.add_field("files", b"BBBBB", filename="myfolder/sub/b.txt")
            response = await client.session.post(base + job["upload_url"], data=form)

            assert response.status == 200
            snapshot = await response.json()
            assert snapshot["state"] == "ready"
            assert snapshot["actual_file_count"] == 3
            assert snapshot["actual_total_bytes"] == 15
            runtime = client.server.app["push_runtime"]
            artifact = await runtime.store.artifact_record(snapshot["artifact"]["artifact_id"])
            manifest = json.loads(runtime.artifacts.manifest_path_for_record(artifact).read_bytes())
            assert [entry["path"] for entry in manifest["files"]] == [
                "a.txt", "percent%2Fname.txt", "sub/b.txt",
            ]
            assert runtime.artifacts.path_for_record(artifact).read_bytes() == b"AAAliteralBBBBB"
        finally:
            await device.close()


@pytest.mark.asyncio
async def test_upload_rejects_alias_before_reading_its_body(tmp_path, monkeypatch):
    server._apply_data_dir(str(tmp_path))
    read_files = set()
    read_chunk = aiohttp.BodyPartReader.read_chunk

    async def record_read(part, *args, **kwargs):
        read_files.add(part.filename)
        return await read_chunk(part, *args, **kwargs)

    monkeypatch.setattr(aiohttp.BodyPartReader, "read_chunk", record_read)
    async with TestClient(TestServer(styly_mdm.create_app())) as client:
        base = str(client.make_url("/"))[:-1]
        device_id, device = await _registered_push_device(client.session, base)
        try:
            job = await _create_job(client.session, base, device_id)
            form = aiohttp.FormData(quote_fields=False)
            for name in ["picked/Movie.mp4", "picked/movie.mp4", "picked/later.mp4"]:
                form.add_field("files", b"movie", filename=name)
            response = await client.session.post(base + job["upload_url"], data=form)
            assert response.status == 422
            assert "alias" in (await response.json())["error"]
            assert read_files == {"picked/Movie.mp4"}
            snapshot = await client.server.app["push_runtime"].store.get_snapshot(job["job_id"])
            assert snapshot["state"] == "failed"
            assert snapshot["artifact"] is None
        finally:
            await device.close()


@pytest.mark.asyncio
async def test_job_upload_rejects_traversal_path(tmp_path):
    server._apply_data_dir(str(tmp_path))
    async with TestClient(TestServer(styly_mdm.create_app())) as client:
        base = str(client.make_url("/"))[:-1]
        device_id, device = await _registered_push_device(client.session, base)
        try:
            job = await _create_job(client.session, base, device_id)
            form = aiohttp.FormData(quote_fields=False)
            form.add_field("files", b"bad", filename="../outside.txt")
            response = await client.session.post(base + job["upload_url"], data=form)
            assert response.status == 422
            assert "unsafe uploaded path" in (await response.json())["error"]
            assert not (tmp_path / "outside.txt").exists()
        finally:
            await device.close()


@pytest.mark.asyncio
async def test_identityless_push_command_returns_job_migration_error():
    class Admin:
        def __init__(self):
            self.sent = []

        async def send_str(self, message):
            self.sent.append(json.loads(message))

    admin = Admin()
    await server.handle_push_files(admin, {
        "target_devices": ["D1"],
        "bundle_url": "http://old-server/bundles/content.zip",
        "dest_path": "/sdcard/STYLY/content",
    })

    assert admin.sent == [{
        "type": "ERROR",
        "message": (
            "Push/Sync requires a job_id. Create a job through /api/push-jobs, "
            "upload to its upload_url, then send PUSH_FILES with that job_id."
        ),
    }]
