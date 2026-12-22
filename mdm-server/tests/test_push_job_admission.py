"""Push job admission and client durable-state reporting."""

from __future__ import annotations

import asyncio
import json
import uuid
from contextlib import asynccontextmanager

import aiohttp
import pytest
from aiohttp.test_utils import TestServer

from server_test_helpers import reset_server_state
from styly_mdm import server


async def _registered(
    session: aiohttp.ClientSession,
    base: str,
    capabilities: list[str],
    push_state: dict | None = None,
):
    device_id = str(uuid.uuid4())
    device = await session.ws_connect(base + "/ws/device")
    await device.send_json({
        "type": "REGISTER",
        "identity_scheme": server.IDENTITY_SCHEME,
        "device_id": device_id,
        "model": "M",
        "ip": "1.1.1.2",
        "version_code": 10,
        "version_name": "guid",
        "capabilities": capabilities,
        "process_instance_id": str(uuid.uuid4()),
        "push_state": push_state or {"status": "available"},
        "push_runtime": {"active": None},
    })

    async def registered() -> None:
        while True:
            message = await device.receive()
            if message.type is aiohttp.WSMsgType.TEXT and json.loads(message.data).get(
                "type"
            ) == "REGISTERED":
                return

    await asyncio.wait_for(registered(), timeout=2)
    return device_id, device


def _request(device_id: str) -> dict:
    return {
        "client_request_id": str(uuid.uuid4()),
        "target_devices": [device_id],
        "mode": "push",
        "dest_path": "/sdcard/STYLY/admission",
        # Small content: there is no size threshold below which resume is optional.
        "source": {"display_name": "small", "declared_file_count": 1, "declared_total_bytes": 1},
    }


@asynccontextmanager
async def _server_session():
    test_server = TestServer(server.create_app())
    await test_server.start_server()
    try:
        async with aiohttp.ClientSession() as session:
            yield test_server, session
    finally:
        await test_server.close()


@pytest.mark.asyncio
@pytest.mark.parametrize("capabilities,accepted,label", [
    (["push_job_id_v1", "push_resume_v1", "push_manifest_v1"], True, None),
    (["push_job_id_v1", "push_resume_v1"], False, "Show A"),
    (["push_job_id_v1"], False, None),
    (["push_job_id_v1", "push_manifest_v1"], False, None),
])
async def test_all_selected_devices_must_support_manifest_before_upload(capabilities, accepted, label):
    async with _server_session() as (test_server, session):
        base = f"http://{test_server.host}:{test_server.port}"
        ready_id, ready = await _registered(
            session, base, ["push_job_id_v1", "push_resume_v1", "push_manifest_v1"],
        )
        device_id, device = await _registered(session, base, capabilities)
        if label:
            server.device_registry[device_id]["label"] = label
        request = _request(ready_id)
        request["target_devices"].append(device_id)
        async with session.post(base + "/api/push-jobs", json=request) as response:
            body = await response.json()
            if accepted:
                assert response.status == 201
                assert {target["device_id"] for target in body["targets"]} == {ready_id, device_id}
            else:
                assert response.status == 422
                assert body["error"] == (
                    f"target does not support push_resume_v1: {device_id}"
                    if "push_manifest_v1" in capabilities else
                    f"Update the MDM client on {label or device_id}, then try Push/Sync again."
                )
                assert "upload_url" not in body
        await ready.close()
        await device.close()


@pytest.mark.asyncio
async def test_unavailable_push_state_is_live_only_and_explained_on_create():
    async with _server_session() as (test_server, session):
        base = f"http://{test_server.host}:{test_server.port}"
        device_id, device = await _registered(
            session, base, [], push_state={"status": "unavailable"},
        )
        assert server.devices[device_id]["push_state_status"] == "unavailable"
        # Connection-scoped state is never persisted in the device registry.
        assert "push_state_status" not in server.device_registry[device_id]
        async with session.post(base + "/api/push-jobs", json=_request(device_id)) as response:
            assert response.status == 422
            error = (await response.json())["error"]
            assert "cannot store Push state" in error
            assert "Update the MDM client" not in error
        await device.close()


@pytest.mark.asyncio
async def test_push_state_reset_notice_reaches_admins():
    async with _server_session() as (test_server, session):
        base = f"http://{test_server.host}:{test_server.port}"
        admin = await session.ws_connect(base + "/ws/admin")
        device_id, device = await _registered(
            session, base, ["push_job_id_v1", "push_resume_v1", "push_manifest_v1"],
            push_state={
                "status": "available",
                "reset": {"reason": "corrupt_state_discarded", "detail": "bad\njson"},
            },
        )

        async def reset_notice() -> dict:
            while True:
                message = await admin.receive()
                if message.type is aiohttp.WSMsgType.TEXT:
                    payload = json.loads(message.data)
                    if payload.get("type") == "PUSH_STATE_RESET":
                        return payload

        notice = await asyncio.wait_for(reset_notice(), timeout=2)
        assert notice == {
            "type": "PUSH_STATE_RESET",
            "device_id": device_id,
            "reason": "corrupt_state_discarded",
            "detail": "bad json",
        }
        await device.close()
        await admin.close()


@pytest.mark.asyncio
async def test_register_on_same_socket_refreshes_push_state_without_disconnect():
    async with _server_session() as (test_server, session):
        base = f"http://{test_server.host}:{test_server.port}"
        device_id, device = await _registered(
            session, base, [], push_state={"status": "unavailable"},
        )
        runtime = test_server.app["push_runtime"]
        live = runtime.sessions[device_id]
        assert live.push_state_available is False
        await device.send_json({
            "type": "REGISTER",
            "identity_scheme": server.IDENTITY_SCHEME,
            "device_id": device_id,
            "model": "M",
            "ip": "1.1.1.2",
            "version_code": 10,
            "version_name": "guid",
            "capabilities": ["push_job_id_v1", "push_resume_v1", "push_manifest_v1"],
            "process_instance_id": live.process_instance_id,
            "push_state": {"status": "available"},
            "push_runtime": {"active": None},
        })

        async def registered() -> dict:
            while True:
                message = await device.receive()
                if message.type is aiohttp.WSMsgType.TEXT:
                    payload = json.loads(message.data)
                    if payload.get("type") == "REGISTERED":
                        return payload

        reply = await asyncio.wait_for(registered(), timeout=2)
        # The same live session is refreshed in place; no disconnect settlement.
        assert reply["session_id"] == live.session_id
        assert runtime.sessions[device_id] is live
        assert live.push_state_available is True
        assert server.devices[device_id]["push_state_status"] == "available"
        async with session.post(base + "/api/push-jobs", json=_request(device_id)) as response:
            assert response.status == 201
        await device.close()
