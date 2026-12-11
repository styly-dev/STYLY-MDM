"""Management requests validate the destination Host independently of Origin."""

import logging
from unittest.mock import Mock

import aiohttp
import pytest
import pytest_asyncio
from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer, make_mocked_request

from server_test_helpers import reset_server_state
from styly_mdm import server


@pytest_asyncio.fixture
async def admin_client(monkeypatch):
    monkeypatch.setenv("MDM_ADMIN_HOSTS", "mdm.local, Console.Example.Test.")
    monkeypatch.setattr(server, "get_local_ip_addresses", lambda: ["192.0.2.10"])
    async with TestClient(TestServer(server.create_app())) as client:
        async with client.post("/api/packages", json={"name": "Original"}) as response:
            assert response.status == 200
            package = await response.json()
        yield client, f"/api/packages/{package['package_id']}"


@pytest.mark.asyncio
@pytest.mark.parametrize("host", ["localhost", "127.0.0.1", "[::1]", "192.0.2.10", "mdm.local", "console.example.test"])
async def test_admin_routes_accept_trusted_hosts(admin_client, host):
    client, package_path = admin_client
    authority = f"{host}:{client.server.port}"
    headers = {"Host": authority, "Origin": f"http://{authority}"}
    async with client.get(package_path, headers=headers) as response:
        assert response.status == 200
        assert (await response.json())["name"] == "Original"
    async with client.post("/api/packages", json={"name": "New"}, headers={"Host": authority}) as response:
        assert response.status == 200
    async with client.ws_connect("/ws/admin", headers=headers) as ws:
        assert not ws.closed


@pytest.mark.asyncio
@pytest.mark.parametrize("host", ["other.example.test", "192.0.2.11"])
@pytest.mark.parametrize("include_origin", [False, True])
async def test_admin_routes_reject_unlisted_hosts(admin_client, host, include_origin):
    client, package_path = admin_client
    headers = {"Host": host}
    if include_origin:
        headers["Origin"] = f"http://{host}"
    for method in ("GET", "HEAD"):
        async with client.request(method, package_path, headers=headers) as response:
            assert response.status == 403
    async with client.post("/api/packages", json={"name": "New"}, headers=headers) as response:
        assert response.status == 403
    assert len(server._configuration.packages) == 1
    with pytest.raises(aiohttp.WSServerHandshakeError) as rejected:
        await client.ws_connect("/ws/admin", headers=headers)
    assert rejected.value.status == 403


def _host_rejections(caplog):
    return [record.getMessage() for record in caplog.records if "MDM_ADMIN_HOSTS" in record.getMessage()]


@pytest.mark.asyncio
async def test_rejected_host_is_logged_once_with_the_setting_name(admin_client, caplog):
    client, package_path = admin_client
    caplog.set_level(logging.WARNING, logger="stylymdm")
    headers = {"Host": "mdm-pc.local:7070"}
    for _ in range(2):
        async with client.get(package_path, headers=headers) as response:
            assert response.status == 403
            assert await response.json() == {"error": "Invalid request Host"}
    with pytest.raises(aiohttp.WSServerHandshakeError):
        await client.ws_connect("/ws/admin", headers=headers)

    messages = _host_rejections(caplog)
    assert len(messages) == 1
    assert "'mdm-pc.local:7070'" in messages[0]


@pytest.mark.asyncio
async def test_rejected_host_logging_is_bounded(admin_client, caplog, monkeypatch):
    client, package_path = admin_client
    caplog.set_level(logging.WARNING, logger="stylymdm")
    monkeypatch.setattr(server, "_MAX_LOGGED_REJECTED_HOSTS", 2)
    for index in range(4):
        async with client.get(package_path, headers={"Host": f"unlisted-{index}.example.test"}) as response:
            assert response.status == 403

    assert len(_host_rejections(caplog)) == 2


@pytest.mark.asyncio
async def test_allowed_host_still_checks_browser_origin(admin_client):
    client, _ = admin_client
    headers = {"Host": "mdm.local", "Origin": "http://other.example.test"}
    async with client.post("/api/apks", headers=headers) as response:
        assert response.status == 403
        assert await response.json() == {"error": "Invalid request origin"}
    with pytest.raises(aiohttp.WSServerHandshakeError) as rejected:
        await client.ws_connect("/ws/admin", headers=headers)
    assert rejected.value.status == 403


@pytest.mark.parametrize("hosts, allowed", [
    (["192.0.2.20:7070"], True),  # Receiving interface, absent from the startup list.
    (["192.0.2.21:7070"], False),
    (["LOCALHOST.:7070"], True),
    ([], False),
    (["localhost", "localhost"], False),
    (["localhost:"], False),
    (["localhost:65536"], False),
    (["localhost/path"], False),
    (["[127.0.0.1]"], False),
])
def test_host_authority_and_receiving_interface(hosts, allowed):
    app = web.Application()
    app[server._ADMIN_HOSTS] = frozenset({"localhost"})
    transport = Mock()
    transport.get_extra_info.return_value = ("192.0.2.20", 7070)
    request = make_mocked_request("GET", "/api/packages", headers=[("Host", host) for host in hosts],
                                  app=app, transport=transport)
    assert server._admin_host_allowed(request) is allowed
