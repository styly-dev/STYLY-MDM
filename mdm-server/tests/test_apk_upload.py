"""Regression coverage for APK upload limits and device download URLs."""

import asyncio
import os
import subprocess
import sys
from pathlib import Path
from unittest.mock import Mock

import aiohttp
from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer
import pytest

from server_test_helpers import reset_server_state
from styly_mdm import server


def test_default_file_response_uses_buffered_downloads_only_on_windows():
    # Start clean: this test module already imported aiohttp before styly_mdm.
    env = os.environ.copy()
    env.pop("AIOHTTP_NOSENDFILE", None)
    probe = (
        "import styly_mdm\n"
        "from aiohttp.web_fileresponse import NOSENDFILE\n"
        "print(NOSENDFILE)"
    )
    result = subprocess.check_output(
        [sys.executable, "-c", probe],
        cwd=Path(__file__).resolve().parents[1],
        env=env,
        text=True,
    )
    assert result.strip() == str(sys.platform == "win32")


@pytest.fixture
def app(tmp_path, monkeypatch):
    """Keep upload storage and client-APK broadcasts isolated from other tests."""
    monkeypatch.setattr(
        server,
        "get_local_ip_addresses",
        lambda: ["192.0.2.20", "2001:db8::20"],
    )
    monkeypatch.setenv("MDM_ADMIN_HOSTS", "mdm.example")
    monkeypatch.setattr(server, "BUNDLED_CLIENT_DIR", tmp_path / "no-bundle")
    return server.create_app()


@pytest.mark.parametrize(
    "scheme, authority, addresses, expected_authority",
    [
        ("http", "localhost:7070", ["192.0.2.10"], "192.0.2.10:7070"),
        ("http", "LOCALHOST:7080", ["192.0.2.10"], "192.0.2.10:7080"),
        ("http", "localhost.:7070", ["192.0.2.10"], "192.0.2.10:7070"),
        ("http", "127.0.0.1:7070", ["192.0.2.10"], "192.0.2.10:7070"),
        ("http", "127.0.0.2:7070", ["192.0.2.10"], "192.0.2.10:7070"),
        ("http", "[::1]:7070", ["192.0.2.10"], "192.0.2.10:7070"),
        ("https", "localhost:7443", ["192.0.2.10"], "192.0.2.10:7443"),
        ("http", "localhost", ["192.0.2.10"], "192.0.2.10"),
        ("https", "localhost", ["192.0.2.10"], "192.0.2.10"),
        ("http", "192.0.2.20:7070", ["192.0.2.10"], "192.0.2.20:7070"),
        ("https", "mdm.example:7443", ["192.0.2.10"], "mdm.example:7443"),
        ("http", "[2001:db8::20]:7070", ["192.0.2.10"], "[2001:db8::20]:7070"),
        ("http", "localhost:7070", [], "localhost:7070"),
        ("http", "[::1]:7070", [], "[::1]:7070"),
        ("http", "localhost:7070", ["192.0.2.10", "198.51.100.10"], "localhost:7070"),
    ],
)
def test_upload_apk_download_url(app, monkeypatch, scheme, authority, addresses, expected_authority):
    """Only an unambiguous LAN address replaces a loopback upload authority."""
    lookup = Mock(return_value=addresses)
    monkeypatch.setattr(server, "get_local_ip_addresses", lookup)

    # Exercise HTTPS URL construction without requiring a TLS test certificate.
    @web.middleware
    async def effective_scheme(request, handler):
        return await handler(request.clone(scheme=scheme))

    app.middlewares.append(effective_scheme)

    async def body():
        form = aiohttp.FormData()
        form.add_field("apk", b"protocol-fixture", filename="test.apk")
        async with TestServer(app) as ts, aiohttp.ClientSession() as session:
            async with session.post(
                ts.make_url("/api/apks"), data=form, headers={"Host": authority}
            ) as response:
                assert response.status == 200
                result = await response.json()
            assert result == {
                "apk_filename": "test.apk",
                "apk_url": f"{scheme}://{expected_authority}/apks/test.apk",
                "size": len(b"protocol-fixture"),
            }
        if authority in {"192.0.2.20:7070", "mdm.example:7443", "[2001:db8::20]:7070"}:
            lookup.assert_not_called()

    asyncio.run(body())


def test_uploaded_apk_remains_downloadable(app, monkeypatch):
    """Changing the advertised host preserves the actual static download path."""
    monkeypatch.setattr(server, "get_local_ip_addresses", lambda: ["192.0.2.10"])

    async def body():
        # Protocol fixture only; this payload is not an installable APK.
        payload = b"uploaded-apk-fixture"
        form = aiohttp.FormData()
        form.add_field("apk", payload, filename="test.apk")
        async with TestServer(app) as ts, aiohttp.ClientSession() as session:
            async with session.post(ts.make_url("/api/apks"), data=form) as response:
                assert response.status == 200
                result = await response.json()
            download = ts.make_url("/apks/" + result["apk_filename"])
            assert result["apk_url"] == str(download.with_host("192.0.2.10"))
            # The advertised address is intentionally a documentation-only IP.
            async with session.get(
                download,
                headers={"Host": f"pico-device.test:{ts.port}"},
            ) as response:
                assert response.status == 200
                assert await response.read() == payload

            async with session.get(download, headers={"Range": "bytes=3-"}) as response:
                assert response.status == 206
                assert response.headers["Content-Range"] == f"bytes 3-{len(payload) - 1}/{len(payload)}"
                assert await response.read() == payload[3:]

    asyncio.run(body())


@pytest.mark.asyncio
@pytest.mark.parametrize("size", (1024, 1025))
async def test_streamed_apk_upload_enforces_its_own_limit(monkeypatch, size):
    destination = server.APK_DIR / "app.apk"
    monkeypatch.setattr(server, "MAX_APK_SIZE", 1024)

    # Simulate Windows refusing to unlink this upload while its handle is open.
    real_open = Path.open
    real_unlink = Path.unlink
    output = None

    def track_open(path, *args, **kwargs):
        nonlocal output
        handle = real_open(path, *args, **kwargs)
        if path == destination:
            output = handle
        return handle

    def check_unlink(path, *args, **kwargs):
        if path == destination and output is not None and not output.closed:
            raise PermissionError("Cannot delete an open APK upload")
        return real_unlink(path, *args, **kwargs)

    monkeypatch.setattr(Path, "open", track_open)
    monkeypatch.setattr(Path, "unlink", check_unlink)
    app = web.Application(client_max_size=512)
    app.router.add_post("/api/apks", server.upload_apk_handler)
    form = aiohttp.FormData()
    form.add_field("apk", b"a" * size, filename="app.apk")
    async with TestClient(TestServer(app)) as client:
        async with client.post("/api/apks", data=form) as response:
            body = await response.json()
            if size == 1024:
                assert response.status == 200
                assert body["size"] == size
                assert destination.read_bytes() == b"a" * size
            else:
                assert response.status == 413
                assert body["error"] == "APK exceeds 4 GiB limit"
                assert not destination.exists()
