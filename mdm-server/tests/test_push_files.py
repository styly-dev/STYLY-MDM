"""Tests for Push job upload safety and the retired pre-job API boundary."""

import hashlib
import json
import uuid
from contextlib import asynccontextmanager

import aiohttp
from aiohttp.test_utils import TestClient, TestServer
import pytest

import styly_mdm
from styly_mdm import push_artifacts, server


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


async def _register_push_device(device):
    device_id = str(uuid.uuid4())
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
            return device_id


@asynccontextmanager
async def _push_client(tmp_path):
    server._apply_data_dir(str(tmp_path))
    async with TestClient(TestServer(styly_mdm.create_app())) as client:
        async with client.ws_connect("/ws/device") as device:
            device_id = await _register_push_device(device)
            yield client, device_id


async def _post_job(client, device_id, file_count, total_bytes):
    return await client.post("/api/push-jobs", json={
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


async def _create_job(client, device_id, file_count=4, total_bytes=64):
    response = await _post_job(client, device_id, file_count, total_bytes)
    assert response.status == 201
    return await response.json()


async def _upload(client, job, files):
    # Browser FormData sends filename paths literally, including slashes and percent signs.
    form = aiohttp.FormData(quote_fields=False)
    for filename, data in files:
        form.add_field("files", data, filename=filename)
    return await client.post(job["upload_url"], data=form)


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
    async with _push_client(tmp_path) as (client, device_id):
        response = await _post_job(client, device_id, file_count, total_bytes)
        assert response.status == 422
        assert (await response.json())["error"] == expected_error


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
    async with _push_client(tmp_path) as (client, device_id):
        job = await _create_job(client, device_id, file_count, total_bytes)
        response = await _upload(client, job, files)
        assert response.status == 422
        assert (await response.json())["error"] == expected_error


@pytest.mark.asyncio
async def test_upload_reports_manifest_metadata_size_and_protocol_limit(
    tmp_path, monkeypatch
):
    assert push_artifacts.MANIFEST_PROTOCOL_MAX_METADATA_BYTES == 16 * 1024 * 1024
    monkeypatch.setattr(push_artifacts, "MANIFEST_PROTOCOL_MAX_METADATA_BYTES", 64)
    async with _push_client(tmp_path) as (client, device_id):
        job = await _create_job(client, device_id, file_count=1, total_bytes=0)
        response = await _upload(client, job, [("x.bin", b"")])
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
            f"manifest metadata size {len(manifest):,} bytes exceeds the protocol "
            "limit of 64 bytes"
        )


@pytest.mark.asyncio
async def test_job_publishes_identical_payload_and_pins_ordered_manifest(tmp_path):
    async with _push_client(tmp_path) as (client, device_id):
        job = await _create_job(client, device_id)
        payload = bytes(range(256)) * 4
        response = await _upload(client, job, [("payload.bin", payload)])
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


@pytest.mark.asyncio
async def test_job_upload_preserves_folder_order_without_os_metadata(tmp_path):
    async with _push_client(tmp_path) as (client, device_id):
        job = await _create_job(client, device_id)
        response = await _upload(client, job, [
            ("myfolder/sub/b.txt", b"BBBBB"),
            ("myfolder/.DS_Store", b"junk"),
            ("myfolder/percent%2Fname.txt", b"literal"),
            ("myfolder/a.txt", b"AAA"),
        ])

        assert response.status == 200
        snapshot = await response.json()
        assert snapshot["state"] == "ready"
        assert snapshot["actual_file_count"] == 3
        assert snapshot["actual_total_bytes"] == 15
        runtime = client.server.app["push_runtime"]
        artifact = await runtime.store.artifact_record(snapshot["artifact"]["artifact_id"])
        manifest = json.loads(runtime.artifacts.manifest_path_for_record(artifact).read_bytes())
        assert manifest["files"] == [
            {"path": path, "size": len(data), "sha256": hashlib.sha256(data).hexdigest()}
            for path, data in [
                ("sub/b.txt", b"BBBBB"), ("percent%2Fname.txt", b"literal"), ("a.txt", b"AAA"),
            ]
        ]
        assert runtime.artifacts.path_for_record(artifact).read_bytes() == b"BBBBBliteralAAA"


@pytest.mark.asyncio
@pytest.mark.parametrize("limit_path", ["/".join(["a"] * 128), "/".join(["é" * 127] * 16) + "/" + "a" * 16], ids=["depth", "bytes"])
async def test_manifest_path_limits_apply_after_stripping_the_picked_folder(tmp_path, limit_path):
    async with _push_client(tmp_path) as (client, device_id):
        runtime = client.server.app["push_runtime"]
        for second in ("picked/ok", "other/ok"):
            job = await _create_job(client, device_id)
            response = await _upload(client, job, [("picked/" + limit_path, b"x"), (second, b"x")])
            result = await response.json()
            if second == "picked/ok":
                assert response.status == 200, result
                record = await runtime.store.artifact_record(result["artifact"]["artifact_id"])
                manifest = json.loads(runtime.artifacts.manifest_path_for_record(record).read_bytes())
                assert manifest["files"][0]["path"] == limit_path
            else:
                assert response.status == 422
                assert "protocol limits" in result["error"]
                snapshot = await runtime.store.get_snapshot(job["job_id"])
                assert snapshot["state"] == "failed"
                assert snapshot["artifact"] is None


@pytest.mark.asyncio
@pytest.mark.parametrize("name,status", [
    ("映" * 85, 200), ("映" * 85 + "a", 422), ("映" * 85 + "/f", 200), ("映" * 85 + "a/f", 422),
])
async def test_upload_rejects_a_name_that_headset_storage_cannot_hold(tmp_path, name, status):
    async with _push_client(tmp_path) as (client, device_id):
        job = await _create_job(client, device_id)
        response = await _upload(client, job, [("picked/" + name, b"x"), ("picked/ok", b"x")])
        result = await response.json()
        assert response.status == status, result
        if status == 422:
            assert "longer than 255 UTF-8 bytes" in result["error"]


@pytest.mark.asyncio
async def test_upload_rejects_alias_before_reading_its_body(tmp_path, monkeypatch):
    read_files = set()
    read_chunk = aiohttp.BodyPartReader.read_chunk

    async def record_read(part, *args, **kwargs):
        read_files.add(part.filename)
        return await read_chunk(part, *args, **kwargs)

    monkeypatch.setattr(aiohttp.BodyPartReader, "read_chunk", record_read)
    async with _push_client(tmp_path) as (client, device_id):
        job = await _create_job(client, device_id)
        names = ["picked/Movie.mp4", "picked/movie.mp4", "picked/later.mp4"]
        response = await _upload(client, job, [(name, b"movie") for name in names])
        assert response.status == 422
        assert "alias" in (await response.json())["error"]
        assert read_files == {"picked/Movie.mp4"}
        snapshot = await client.server.app["push_runtime"].store.get_snapshot(job["job_id"])
        assert snapshot["state"] == "failed"
        assert snapshot["artifact"] is None


@pytest.mark.asyncio
async def test_job_upload_rejects_traversal_path(tmp_path):
    async with _push_client(tmp_path) as (client, device_id):
        job = await _create_job(client, device_id)
        response = await _upload(client, job, [("../outside.txt", b"bad")])
        assert response.status == 422
        assert "unsafe uploaded path" in (await response.json())["error"]
        assert not (tmp_path / "outside.txt").exists()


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
