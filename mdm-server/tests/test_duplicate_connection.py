"""Tests for superseded device connections (issues #70 and #120).

A reboot does not always close the old socket cleanly, so the pre-reboot
WebSocket can still be open server-side when the rebooted client reconnects and
re-registers. If those sockets claim the same device_id, the server orders
ownership by when the WebSocket handlers started:

  * the stale socket's teardown must not delete the live registration (the
    original bug: the console showed a connected device as "offline"),
  * nor free the live connection's transfer slots or settle its pending state,
  * telemetry arriving late on the stale socket must be ignored rather than
    raise KeyError and take the surviving connection's handler down with it,
  * a newer connection takes ownership only after the admitted registration has
    committed its Push state and been acknowledged, on every REGISTER path,
  * Push state committed during registration is published even if ownership
    moves or the acknowledgement fails afterwards,
  * and a normal single-connection disconnect must still go offline as before.

Structured like test_retire.py: deterministic unit tests with FakeWS, plus
aiohttp integration tests over loopback that prove the real handler wiring.
"""

from __future__ import annotations

import asyncio
import json

import aiohttp
import pytest
from aiohttp.test_utils import TestServer

from styly_mdm import server
from styly_mdm.push_jobs import ProtocolMode, canonicalize_create_request
from push_test_helpers import push_request
from ws_test_helpers import (
    device_row_matches,
    receive_device_list as _recv_device_list,
    receive_type as _recv_type,
)


@pytest.fixture(autouse=True)
def reset_state(monkeypatch):
    monkeypatch.setattr(server, "_configuration", server._ConfigurationRegistry())
    collections = (
        server.devices, server.admin_connections, server.pending_transfers,
        server._transfer_tasks, server.pending_self_updates, server.pending_retires,
        server._apk_hash_cache, server.device_registry,
    )
    for coll in collections:
        coll.clear()
    server.reset_transfer_slots()
    yield
    for coll in collections:
        coll.clear()
    server.reset_transfer_slots()


async def _register(session, base: str, device_id: str, version_code: int = 7):
    ws = await session.ws_connect(base + "/ws/device")
    await ws.send_json({
        "type": "REGISTER", "identity_scheme": server.IDENTITY_SCHEME, "device_id": device_id, "model": "M",
        "ip": "1.1.1.2", "version_code": version_code, "version_name": "t",
    })
    await _recv_type(ws, "REGISTERED")
    return ws


def _row(device_list: dict, device_id: str) -> dict:
    return next(d for d in device_list["devices"] if d["device_id"] == device_id)


def test_device_list_wait_skips_the_registering_snapshot(tmp_path):
    async def body():
        server._apply_data_dir(str(tmp_path))
        ts = TestServer(server.create_app())
        await ts.start_server()
        base = f"http://{ts.host}:{ts.port}"
        device_id = "64b19041-0b8c-4ef4-82fd-000000000000"
        cancellations_started = asyncio.Event()
        finish_cancellations = asyncio.Event()
        registering_snapshot_seen = asyncio.Event()
        device = None
        admin = None
        release_task = None
        runtime = ts.app["push_runtime"]
        original_pending_cancellations = runtime.manager.pending_cancellations_for_device

        async def delayed_pending_cancellations(requested_device_id):
            if requested_device_id == device_id:
                cancellations_started.set()
                await finish_cancellations.wait()
            return await original_pending_cancellations(requested_device_id)

        runtime.manager.pending_cancellations_for_device = delayed_pending_cancellations

        class ObserveRegisteringSnapshot:
            def __init__(self, websocket):
                self.websocket = websocket

            async def receive(self):
                message = await self.websocket.receive()
                if message.type == aiohttp.WSMsgType.TEXT:
                    data = json.loads(message.data)
                    if device_row_matches(data, device_id, status="registering"):
                        registering_snapshot_seen.set()
                return message

        try:
            async with aiohttp.ClientSession() as session:
                device = await session.ws_connect(base + "/ws/device")
                await device.send_json({
                    "type": "REGISTER",
                    "identity_scheme": server.IDENTITY_SCHEME,
                    "device_id": device_id,
                    "model": "M",
                    "ip": "1.1.1.2",
                    "version_code": 7,
                    "version_name": "t",
                    "push_state": {"status": "available"},
                })
                assert await _recv_type(device, "REGISTERED") is not None
                await asyncio.wait_for(cancellations_started.wait(), timeout=2)
                assert server.devices[device_id]["registration_ready"] is True
                assert server.devices[device_id]["status"] == "registering"

                admin = await session.ws_connect(base + "/ws/admin")

                async def release_after_stale_snapshot():
                    await asyncio.wait_for(registering_snapshot_seen.wait(), timeout=2)
                    finish_cancellations.set()

                release_task = asyncio.create_task(release_after_stale_snapshot())
                final_list = await _recv_type(
                    ObserveRegisteringSnapshot(admin),
                    "DEVICE_LIST",
                    predicate=lambda message: device_row_matches(
                        message, device_id, status="online"
                    ),
                )
                assert registering_snapshot_seen.is_set()
                assert final_list is not None
                assert device_row_matches(final_list, device_id, status="online")
                await release_task
                await device.close()
                await admin.close()
        finally:
            finish_cancellations.set()
            if release_task is not None and not release_task.done():
                release_task.cancel()
                await asyncio.gather(release_task, return_exceptions=True)
            await ts.close()

    asyncio.run(body())


def test_e2e_stale_connection_teardown_keeps_the_live_device_online(tmp_path):
    """The reported bug: the pre-reboot socket's teardown evicted the live one."""
    async def body():
        server._apply_data_dir(str(tmp_path))
        ts = TestServer(server.create_app())
        await ts.start_server()
        base = f"http://{ts.host}:{ts.port}"
        try:
            async with aiohttp.ClientSession() as session:
                # The pre-reboot connection, still open server-side.
                stale = await _register(session, base, "64b19041-0b8c-4ef4-82fd-000000000000")
                admin = await session.ws_connect(base + "/ws/admin")
                device_id = "64b19041-0b8c-4ef4-82fd-000000000000"
                dl = await _recv_device_list(admin, device_id, status="online")
                assert dl is not None

                # The rebooted client reconnects and re-registers.
                live = await _register(
                    session, base, device_id, version_code=8
                )
                dl = await _recv_device_list(
                    admin, device_id, status="online", version_code=8
                )
                assert dl is not None

                # The stale socket finally dies. The device is still connected,
                # so it must stay online.
                await stale.close()
                await asyncio.sleep(0.1)
                assert "64b19041-0b8c-4ef4-82fd-000000000000" in server.devices
                assert server.devices["64b19041-0b8c-4ef4-82fd-000000000000"]["ws"] is not None

                # And the live connection still works end to end.
                await live.send_json({
                    "type": "BATTERY_UPDATE", "level": 55, "charging": False,
                })
                dl = await _recv_device_list(
                    admin, device_id, status="online", battery={"level": 55}
                )
                assert dl is not None
                assert _row(dl, "64b19041-0b8c-4ef4-82fd-000000000000")["battery"]["level"] == 55
                assert not live.closed

                await live.close()
                await admin.close()
        finally:
            await ts.close()

    asyncio.run(body())


@pytest.mark.parametrize("registration_kind", ["canonical", "provisional", "legacy"])
def test_e2e_delayed_registration_cannot_replace_a_newer_connection(
    tmp_path, registration_kind
):
    """An older accepted socket cannot claim a device after its newer socket."""
    async def body():
        server._apply_data_dir(str(tmp_path))
        ts = TestServer(server.create_app())
        await ts.start_server()
        base = f"http://{ts.host}:{ts.port}"
        device_id = "64b19041-0b8c-4ef4-82fd-000000000000"
        stale = None
        newer = None
        newest = None
        admin = None
        try:
            async with aiohttp.ClientSession() as session:
                # Accept the older socket before it claims a canonical identity.
                stale = await session.ws_connect(base + "/ws/device")
                if registration_kind == "provisional":
                    await stale.send_json({
                        "type": "REGISTER",
                        "identity_scheme": server.IDENTITY_SCHEME,
                        "device_id": None,
                        "identity": {
                            "state": "provisional",
                            "status": "resolving",
                            "diagnostic": "",
                            "mint_attempted": False,
                        },
                    })
                    assert await _recv_type(stale, "REGISTERED_PROVISIONAL") is not None

                newer = await _register(session, base, device_id, version_code=8)
                runtime = ts.app["push_runtime"]
                newer_session = runtime.sessions[device_id]
                newer_owner = server.devices[device_id]["ws"]
                assert newer_session.ws is newer_owner

                # The delayed first canonical REGISTER, including promotion from
                # provisional identity, and a legacy REGISTER, must be rejected.
                received = []
                delayed_registration = {
                    "type": "REGISTER",
                    "identity_scheme": server.IDENTITY_SCHEME,
                    "device_id": device_id,
                    "model": "M",
                    "ip": "1.1.1.2",
                    "version_code": 7,
                    "version_name": "t",
                }
                if registration_kind == "legacy":
                    delayed_registration.pop("identity_scheme")
                await stale.send_json(delayed_registration)
                assert await _recv_type(
                    stale, "REGISTERED", timeout=2, seen=received,
                ) is None
                assert received == []
                assert stale.close_code == server.WSCloseCode.GOING_AWAY

                assert server.devices[device_id]["ws"] is newer_owner
                assert runtime.sessions[device_id] is newer_session

                admin = await session.ws_connect(base + "/ws/admin")
                await admin.send_json({
                    "type": "REBOOT_DEVICE", "target_devices": [device_id],
                })
                assert await _recv_type(newer, "EXECUTE_REBOOT") is not None

                # A later legitimate connection can still become the owner.
                newest = await _register(session, base, device_id, version_code=9)
                newest_owner = server.devices[device_id]["ws"]
                assert newest_owner is not newer_owner
                assert runtime.sessions[device_id].ws is newest_owner
                assert not newer.closed

                await newer.close()
                await newest.close()
                await admin.close()
        finally:
            if stale is not None and not stale.closed:
                await stale.close()
            if newer is not None and not newer.closed:
                await newer.close()
            if newest is not None and not newest.closed:
                await newest.close()
            if admin is not None and not admin.closed:
                await admin.close()
            await ts.close()

    asyncio.run(body())


@pytest.mark.asyncio
@pytest.mark.parametrize("during_teardown", [True, False], ids=["during-teardown", "after-teardown"])
async def test_delayed_registration_cannot_claim_a_disconnecting_device(
    tmp_path, monkeypatch, during_teardown,
):
    server._apply_data_dir(str(tmp_path))
    disconnect_started = asyncio.Event()
    finish_disconnect = asyncio.Event()
    handler_tasks = []
    handle_device = server.device_ws_handler

    async def track_device_handler(request):
        handler_tasks.append(asyncio.current_task())
        return await handle_device(request)

    monkeypatch.setattr(server, "device_ws_handler", track_device_handler)
    device_id = "64b19041-0b8c-4ef4-82fd-000000000000"

    async with TestServer(server.create_app()) as ts, aiohttp.ClientSession() as session:
        base = str(ts.make_url("/")).rstrip("/")
        runtime = ts.app["push_runtime"]
        disconnect_device = runtime.disconnect_device
        async with session.ws_connect(base + "/ws/device") as older:
            newer = await _register(session, base, device_id)
            newer_owner = server.devices[device_id]["ws"]
            newer_handler = handler_tasks[-1]

            async def pause_disconnect(requested_device_id, ws):
                if ws is newer_owner:
                    disconnect_started.set()
                    await finish_disconnect.wait()
                await disconnect_device(requested_device_id, ws)

            monkeypatch.setattr(runtime, "disconnect_device", pause_disconnect)
            async with session.ws_connect(base + "/ws/admin") as admin:
                assert await _recv_device_list(admin, device_id, status="online")
                # Enter the handler's finally block with Push cleanup paused.
                newer_handler.cancel()
                try:
                    await asyncio.wait_for(disconnect_started.wait(), timeout=2)
                    assert server.devices[device_id]["ws"] is newer_owner
                    assert runtime.sessions[device_id].ws is newer_owner
                    if not during_teardown:
                        finish_disconnect.set()
                        assert await _recv_device_list(admin, device_id, status="offline")

                    await older.send_json({
                        "type": "REGISTER",
                        "identity_scheme": server.IDENTITY_SCHEME,
                        "device_id": device_id,
                    })
                    assert await _recv_type(older, "REGISTERED") is None
                    assert older.close_code == server.WSCloseCode.GOING_AWAY
                    if during_teardown:
                        finish_disconnect.set()
                        assert await _recv_device_list(admin, device_id, status="offline")
                    assert device_id not in server.devices
                    assert device_id not in runtime.sessions

                    replacement = await _register(session, base, device_id)
                    assert await _recv_device_list(admin, device_id, status="online")
                    assert runtime.sessions[device_id].ws is server.devices[device_id]["ws"]
                    await replacement.close()
                finally:
                    finish_disconnect.set()
                    await newer.close()


def test_e2e_battery_update_on_a_superseded_socket_is_ignored(tmp_path):
    """Late telemetry must not raise KeyError and kill the surviving handler."""
    async def body():
        server._apply_data_dir(str(tmp_path))
        ts = TestServer(server.create_app())
        await ts.start_server()
        base = f"http://{ts.host}:{ts.port}"
        try:
            async with aiohttp.ClientSession() as session:
                stale = await _register(session, base, "64b19041-0b8c-4ef4-82fd-000000000000")
                live = await _register(
                    session, base, "64b19041-0b8c-4ef4-82fd-000000000000",
                    version_code=8,
                )
                admin = await session.ws_connect(base + "/ws/admin")
                assert await _recv_device_list(
                    admin,
                    "64b19041-0b8c-4ef4-82fd-000000000000",
                    status="online",
                    version_code=8,
                ) is not None

                # Telemetry from the socket the device has already replaced.
                await stale.send_json({
                    "type": "BATTERY_UPDATE", "level": 11, "charging": False,
                })
                await asyncio.sleep(0.1)
                assert server.devices["64b19041-0b8c-4ef4-82fd-000000000000"].get("battery") is None

                # The live connection is untouched and still owns the device.
                await live.send_json({
                    "type": "BATTERY_UPDATE", "level": 66, "charging": True,
                })
                dl = await _recv_device_list(
                    admin,
                    "64b19041-0b8c-4ef4-82fd-000000000000",
                    status="online",
                    battery={"level": 66},
                )
                assert dl is not None
                assert _row(dl, "64b19041-0b8c-4ef4-82fd-000000000000")["battery"]["level"] == 66
                assert not live.closed

                await stale.close()
                await live.close()
                await admin.close()
        finally:
            await ts.close()

    asyncio.run(body())


def test_reconnect_while_disconnect_verification_notification_is_pending(tmp_path, monkeypatch):
    async def body():
        server._apply_data_dir(str(tmp_path))
        notifying = asyncio.get_running_loop().create_future()
        resume = asyncio.Event()
        forward = server.forward_to_admins

        async def delay_verification_notification(payload):
            if payload["type"] == "SELF_UPDATE_VERIFIED":
                notifying.set_result(asyncio.current_task())
                await resume.wait()
            await forward(payload)

        monkeypatch.setattr(server, "forward_to_admins", delay_verification_notification)
        device_id = "64b19041-0b8c-4ef4-82fd-000000000000"
        async with TestServer(server.create_app()) as ts, aiohttp.ClientSession() as session:
            # Match the production runner: finish disconnect notifications after TCP closes.
            ts.handler.handler_cancellation = False
            base = str(ts.make_url("/")).rstrip("/")
            old = await _register(session, base, device_id)
            server.pending_self_updates[device_id] = {"phase": "verifying", "correlation_id": "old"}
            closing = asyncio.create_task(old.close())
            try:
                old_handler = await asyncio.wait_for(notifying, 2)
                live = await _register(session, base, device_id)
                resume.set()
                await asyncio.wait_for(asyncio.shield(old_handler), 2)
                async with session.ws_connect(base + "/ws/admin") as admin:
                    await live.send_json({"type": "BATTERY_UPDATE", "level": 66, "charging": True})
                    assert await _recv_device_list(admin, device_id, status="online", battery={"level": 66})
                await live.close()
            finally:
                resume.set()
                await closing

    asyncio.run(body())


def test_e2e_single_connection_disconnect_still_goes_offline(tmp_path):
    """The guard must not keep a genuinely gone device pinned online."""
    async def body():
        server._apply_data_dir(str(tmp_path))
        ts = TestServer(server.create_app())
        await ts.start_server()
        base = f"http://{ts.host}:{ts.port}"
        try:
            async with aiohttp.ClientSession() as session:
                only = await _register(session, base, "64b19041-0b8c-4ef4-82fd-000000000000")
                admin = await session.ws_connect(base + "/ws/admin")
                device_id = "64b19041-0b8c-4ef4-82fd-000000000000"
                dl = await _recv_device_list(admin, device_id, status="online")
                assert dl is not None

                await only.close()
                dl = await _recv_device_list(admin, device_id, status="offline")
                assert dl is not None
                assert "64b19041-0b8c-4ef4-82fd-000000000000" not in server.devices
                assert server.device_registry["64b19041-0b8c-4ef4-82fd-000000000000"]["last_seen"] > 0

                await admin.close()
        finally:
            await ts.close()

    asyncio.run(body())


def test_e2e_download_complete_on_a_superseded_socket_does_not_release_the_slot(tmp_path):
    """A stale socket must not advance the live connection's install (PR #71 review).

    The job was dispatched to the connection that owns the device_id; a leftover
    socket reporting progress would finish it behind the live client's back.
    """
    async def body():
        server._apply_data_dir(str(tmp_path))
        ts = TestServer(server.create_app())
        await ts.start_server()
        base = f"http://{ts.host}:{ts.port}"
        try:
            async with aiohttp.ClientSession() as session:
                stale = await _register(session, base, "64b19041-0b8c-4ef4-82fd-000000000000")
                live = await _register(session, base, "64b19041-0b8c-4ef4-82fd-000000000000")
                admin = await session.ws_connect(base + "/ws/admin")
                assert await _recv_device_list(
                    admin,
                    "64b19041-0b8c-4ef4-82fd-000000000000",
                    status="online",
                ) is not None
                await asyncio.sleep(0.1)

                slot = asyncio.get_running_loop().create_future()
                server.pending_transfers[("64b19041-0b8c-4ef4-82fd-000000000000", server.TASK_INSTALL)] = slot

                await stale.send_json({
                    "type": "DOWNLOAD_COMPLETE", "task": server.TASK_INSTALL,
                    "apk_filename": "x.apk",
                })
                await asyncio.sleep(0.1)
                assert not slot.done(), "stale socket released the live install's slot"
                assert await _recv_type(admin, "INSTALL_PROGRESS", timeout=0.3) is None

                # The owning connection still drives the job.
                await live.send_json({
                    "type": "DOWNLOAD_COMPLETE", "task": server.TASK_INSTALL,
                    "apk_filename": "x.apk",
                })
                await asyncio.sleep(0.1)
                assert slot.done()

                await stale.close()
                await live.close()
                await admin.close()
        finally:
            await ts.close()

    asyncio.run(body())


def test_e2e_terminal_result_on_a_superseded_socket_is_not_forwarded(tmp_path):
    """INSTALL_RESULT from a leftover socket must not settle the live job."""
    async def body():
        server._apply_data_dir(str(tmp_path))
        ts = TestServer(server.create_app())
        await ts.start_server()
        base = f"http://{ts.host}:{ts.port}"
        try:
            async with aiohttp.ClientSession() as session:
                stale = await _register(session, base, "64b19041-0b8c-4ef4-82fd-000000000000")
                live = await _register(session, base, "64b19041-0b8c-4ef4-82fd-000000000000")
                admin = await session.ws_connect(base + "/ws/admin")
                assert await _recv_device_list(
                    admin, "64b19041-0b8c-4ef4-82fd-000000000000", status="online"
                ) is not None
                await asyncio.sleep(0.1)

                await stale.send_json({
                    "type": "INSTALL_RESULT", "device_id": "64b19041-0b8c-4ef4-82fd-000000000000",
                    "status": "fail", "detail": "from the stale socket",
                })
                assert await _recv_type(admin, "INSTALL_RESULT", timeout=0.3) is None

                # The owning connection's result still reaches the console.
                await live.send_json({
                    "type": "INSTALL_RESULT", "device_id": "64b19041-0b8c-4ef4-82fd-000000000000",
                    "status": "success", "detail": "",
                })
                forwarded = await _recv_type(admin, "INSTALL_RESULT")
                assert forwarded is not None and forwarded["status"] == "success"

                await stale.close()
                await live.close()
                await admin.close()
        finally:
            await ts.close()

    asyncio.run(body())


def test_e2e_stale_teardown_does_not_free_the_live_transfer_slot(tmp_path):
    """A superseded socket closing must not release the live device's slot."""
    async def body():
        server._apply_data_dir(str(tmp_path))
        ts = TestServer(server.create_app())
        await ts.start_server()
        base = f"http://{ts.host}:{ts.port}"
        try:
            async with aiohttp.ClientSession() as session:
                stale = await _register(session, base, "64b19041-0b8c-4ef4-82fd-000000000000")
                live = await _register(session, base, "64b19041-0b8c-4ef4-82fd-000000000000")
                await asyncio.sleep(0.1)

                slot = asyncio.get_running_loop().create_future()
                server.pending_transfers[("64b19041-0b8c-4ef4-82fd-000000000000", server.TASK_INSTALL)] = slot

                await stale.close()
                await asyncio.sleep(0.1)
                assert not slot.done(), "stale teardown freed the live device's slot"

                await live.close()
                await asyncio.sleep(0.1)
                assert slot.done()
        finally:
            await ts.close()

    asyncio.run(body())


_DEVICE_ID = "64b19041-0b8c-4ef4-82fd-000000000000"
_REGISTRATION = {
    "type": "REGISTER", "identity_scheme": server.IDENTITY_SCHEME,
    "device_id": _DEVICE_ID, "push_state": {"status": "unavailable"},
    "process_instance_id": "252e30d0-82bb-4982-94dd-9e46b23b6ded",
}
# Recovering Push state reports unknown active work, which commits a fence.
_RECOVERING_REGISTRATION = {
    **_REGISTRATION, "push_state": {"status": "available"},
    "push_runtime": {"active": {"job_id": "unknown", "attempt": 1, "phase": "downloading"}},
}
_PROVISIONAL_REGISTRATION = {
    "type": "REGISTER", "identity_scheme": server.IDENTITY_SCHEME, "device_id": None,
    "identity": {
        "state": "provisional", "status": "resolving", "diagnostic": "", "mint_attempted": False,
    },
}


async def _create_fenceable_job(runtime):
    _, job = await runtime.store.create_job(
        canonicalize_create_request(push_request(_DEVICE_ID)),
        {_DEVICE_ID: (ProtocolMode.JOB_V1, {"push_job_id_v1"})}, 60_000,
    )
    return job


async def _assert_fence_published(runtime, job):
    updated = await runtime.manager.get_snapshot(job["job_id"])
    assert updated["devices"][_DEVICE_ID]["device_fence"] is not None
    assert updated["revision"] > job["revision"]
    assert runtime.publication_revisions[job["job_id"]] == updated["revision"]


@pytest.mark.asyncio
@pytest.mark.parametrize("registration_kind", ["first", "provisional-promotion", "refresh"])
async def test_replacement_waits_for_the_admitted_registration(
    tmp_path, monkeypatch, registration_kind,
):
    """Promise 1: an admitted registration commits Push state and is acknowledged
    before a newer connection takes ownership, whichever REGISTER path it took."""
    server._apply_data_dir(str(tmp_path))
    app = server.create_app()
    runtime = app["push_runtime"]
    async with TestServer(app) as ts, aiohttp.ClientSession() as client:
        url = ts.make_url("/ws/device")
        async with client.ws_connect(url) as old, client.ws_connect(url) as new:
            first_ack = None
            if registration_kind == "refresh":
                await old.send_json(_REGISTRATION)
                first_ack = await _recv_type(old, "REGISTERED")
            elif registration_kind == "provisional-promotion":
                await old.send_json(_PROVISIONAL_REGISTRATION)
                assert await _recv_type(old, "REGISTERED_PROVISIONAL") is not None
            job = await _create_fenceable_job(runtime)

            commit_started = asyncio.Event()
            replacement_received = asyncio.Event()
            finish_commit = asyncio.Event()
            ack_owners = []
            add_fence = runtime.manager.add_opaque_fence
            parse = server._parse_registration

            async def pause_fence(*args, **kwargs):
                commit_started.set()
                await finish_commit.wait()
                return await add_fence(*args, **kwargs)

            def observe_registration(data, remote):
                if data.get("model") == "replacement":
                    replacement_received.set()
                return parse(data, remote)

            monkeypatch.setattr(runtime.manager, "add_opaque_fence", pause_fence)
            monkeypatch.setattr(server, "_parse_registration", observe_registration)
            await old.send_json(_RECOVERING_REGISTRATION)
            try:
                await asyncio.wait_for(commit_started.wait(), 2)
                old_owner = server.devices[_DEVICE_ID]["ws"]
                send_text = old_owner.send_current_text

                async def observe_write(resolve, **kwargs):
                    def capture_owner():
                        text = resolve()
                        if text and json.loads(text)["type"] == "REGISTERED":
                            ack_owners.append(server.devices[_DEVICE_ID]["ws"])
                        return text
                    return await send_text(capture_owner, **kwargs)

                monkeypatch.setattr(old_owner, "send_current_text", observe_write)
                await new.send_json({**_REGISTRATION, "model": "replacement"})
                await asyncio.wait_for(replacement_received.wait(), 2)
                assert server.devices[_DEVICE_ID]["ws"] is old_owner
            finally:
                finish_commit.set()

            old_ack = await _recv_type(old, "REGISTERED")
            assert old_ack is not None
            if first_ack is not None:
                assert old_ack == first_ack
            new_ack = await _recv_type(new, "REGISTERED")
            assert new_ack["session_id"] != old_ack["session_id"]
            assert server.devices[_DEVICE_ID]["ws"] is runtime.sessions[_DEVICE_ID].ws
            assert server.devices[_DEVICE_ID]["ws"] is not old_owner
            assert server.devices[_DEVICE_ID]["push_state_status"] == "unavailable"
            assert ack_owners == [old_owner]
            await _assert_fence_published(runtime, job)


@pytest.mark.asyncio
@pytest.mark.parametrize("kind", ["first", "provisional-promotion", "refresh"])
async def test_replacement_registers_during_post_ack_followup(tmp_path, monkeypatch, kind):
    server._apply_data_dir(str(tmp_path))
    app = server.create_app()
    runtime = app["push_runtime"]
    started = asyncio.Event()
    resume = asyncio.Event()
    refreshed = []

    async def pause_cancellations(device_id):
        assert device_id == _DEVICE_ID
        started.set()
        await resume.wait()
        return []

    async with TestServer(app) as ts, aiohttp.ClientSession() as client:
        url = ts.make_url("/ws/device")
        async with (
            client.ws_connect(url) as old,
            client.ws_connect(url) as new,
            client.ws_connect(ts.make_url("/ws/admin")) as admin,
        ):
            if kind == "refresh":
                await old.send_json(_REGISTRATION)
                assert await _recv_type(old, "REGISTERED")
            elif kind == "provisional-promotion":
                await old.send_json(_PROVISIONAL_REGISTRATION)
                provisional_ack = await _recv_type(old, "REGISTERED_PROVISIONAL")
                connection_id = provisional_ack["connection_id"]
                assert await _recv_type(
                    admin, "PROVISIONAL_CONNECTION_LIST",
                    predicate=lambda msg: any(row["connection_id"] == connection_id
                                              for row in msg["connections"]),
                )

            monkeypatch.setattr(runtime.manager, "pending_cancellations_for_device", pause_cancellations)
            await old.send_json({**_REGISTRATION, "push_state": {"status": "available"}})
            try:
                old_ack = await _recv_type(old, "REGISTERED")
                assert old_ack
                await asyncio.wait_for(started.wait(), 2)
                refresh_probe = runtime.scheduler.refresh_reconciliation

                async def observe_refresh(session):
                    refreshed.append(session.session_id)
                    await refresh_probe(session)

                monkeypatch.setattr(runtime.scheduler, "refresh_reconciliation", observe_refresh)
                await new.send_json(_REGISTRATION)
                new_ack = await _recv_type(new, "REGISTERED")
                assert new_ack
                assert new_ack["session_id"] != old_ack["session_id"]
            finally:
                resume.set()

            # A protocol error is answered on this socket even after handoff.
            # Its response proves that the old REGISTER handler has returned.
            await old.send_json({**_REGISTRATION, "device_id": "64b19041-0b8c-4ef4-82fd-000000000001"})
            assert await _recv_type(old, "ERROR")
            if kind == "provisional-promotion":
                assert await _recv_type(
                    admin, "PROVISIONAL_CONNECTION_LIST", predicate=lambda msg: not msg["connections"],
                )
            assert old_ack["session_id"] not in refreshed
            assert runtime.sessions[_DEVICE_ID].session_id == new_ack["session_id"]


@pytest.mark.asyncio
@pytest.mark.parametrize("interruption", ["ack-fails", "ownership-moves"])
async def test_committed_registration_state_is_published(
    tmp_path, monkeypatch, interruption,
):
    """Promise 2: Push state committed during registration reaches the admins even
    when the acknowledgement fails or the socket stops owning the device."""
    server._apply_data_dir(str(tmp_path))
    app = server.create_app()
    runtime = app["push_runtime"]
    async with TestServer(app) as ts, aiohttp.ClientSession() as client:
        async with client.ws_connect(ts.make_url("/ws/device")) as device:
            job = await _create_fenceable_job(runtime)
            add_fence = runtime.manager.add_opaque_fence
            committed = asyncio.Event()

            async def interrupt_after_commit(*args, **kwargs):
                result = await add_fence(*args, **kwargs)
                owner = server.devices[_DEVICE_ID]["ws"]
                if interruption == "ack-fails":
                    async def fail_ack(resolve, **_kwargs):
                        raise ConnectionResetError("ACK lost")
                    monkeypatch.setattr(owner, "send_current_text", fail_ack)
                else:
                    # Simulate a handoff that lands right after the SQLite commit.
                    server.devices[_DEVICE_ID] = {**server.devices[_DEVICE_ID], "ws": object()}
                committed.set()
                return result

            monkeypatch.setattr(runtime.manager, "add_opaque_fence", interrupt_after_commit)
            await device.send_json(_RECOVERING_REGISTRATION)
            await asyncio.wait_for(committed.wait(), 2)
            for _ in range(100):
                if job["job_id"] in runtime.publication_revisions:
                    break
                await asyncio.sleep(0.01)
            await _assert_fence_published(runtime, job)
            assert _DEVICE_ID not in runtime.sessions


@pytest.mark.asyncio
async def test_partially_applied_active_report_is_published(tmp_path, monkeypatch):
    """Promise 2: when an active report commits its fence and the following
    failure transition raises, the committed fence still reaches the admins."""
    server._apply_data_dir(str(tmp_path))
    app = server.create_app()
    runtime = app["push_runtime"]
    async with TestServer(app) as ts, aiohttp.ClientSession() as client:
        job = await _create_fenceable_job(runtime)

        async def fail_transition(*args, **kwargs):
            raise RuntimeError("simulated SQLite failure")

        monkeypatch.setattr(runtime.manager, "transition_device", fail_transition)
        async with client.ws_connect(ts.make_url("/ws/admin")) as admin, \
                client.ws_connect(ts.make_url("/ws/device")) as device:
            # The reported artifact does not match the assignment: the server stores
            # a fence first, then tries to fail the job's device state.
            await device.send_json({
                **_REGISTRATION, "push_state": {"status": "available"},
                "push_runtime": {"active": {
                    "job_id": job["job_id"], "attempt": 1, "phase": "downloading",
                    "artifact_id": "a-different-artifact",
                }},
            })
            stored = None
            for _ in range(200):
                stored = await runtime.manager.get_snapshot(job["job_id"])
                if stored["devices"][_DEVICE_ID]["device_fence"] is not None:
                    break
                await asyncio.sleep(0.01)
            assert stored["revision"] > job["revision"]

            async def published_revision():
                while True:
                    message = await _recv_type(admin, "PUSH_JOB_UPDATED", timeout=2)
                    assert message is not None
                    if message["job_id"] == job["job_id"]:
                        return message["revision"]

            assert await asyncio.wait_for(published_revision(), 5) == stored["revision"]
            assert runtime.publication_revisions[job["job_id"]] == stored["revision"]
