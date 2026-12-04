#!/usr/bin/env python3
"""Measure the current HTTP distribution paths with loopback receivers."""

import argparse
import asyncio
import hashlib
import json
import os
import platform
import random
import resource
import shutil
import sys
import tempfile
import time
import uuid
import zipfile
from contextlib import asynccontextmanager, suppress
from pathlib import Path

import aiohttp
from aiohttp import web

CHUNK = 1024 * 1024
SAMPLE_INTERVAL = 0.1
IDENTITY_SCHEME = "styly_device_id_v1"


def resources():
    usage = resource.getrusage(resource.RUSAGE_SELF)
    return {
        "cpu_s": usage.ru_utime + usage.ru_stime,
        "peak_rss_bytes": usage.ru_maxrss * (1 if sys.platform == "darwin" else 1024),
    }


async def serve():
    # The parent supplies an isolated data dir and an explicit slot budget before import.
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from styly_mdm import create_app, server

    if server.IDENTITY_SCHEME != IDENTITY_SCHEME:
        raise RuntimeError("The simulator registration schema must be updated")
    runner = web.AppRunner(create_app(), access_log=None)
    await runner.setup()
    try:
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        print(json.dumps(runner.addresses[0][1]), flush=True)
        while await asyncio.to_thread(sys.stdin.readline) == "sample\n":
            print(json.dumps(resources()), flush=True)
    finally:
        await runner.cleanup()


async def read_server_line(process):
    line = await asyncio.wait_for(process.stdout.readline(), 30)
    if not line:
        raise RuntimeError("The benchmark server stopped unexpectedly")
    return json.loads(line)


@asynccontextmanager
async def isolated_server(root, slots):
    env = {key: value for key, value in os.environ.items() if not key.startswith("MDM_")}
    env.update(MDM_DATA_DIR=str(root), MDM_MAX_CONCURRENT_TRANSFERS=str(slots))
    process = await asyncio.create_subprocess_exec(
        sys.executable, str(Path(__file__).resolve()), "--serve",
        env=env, cwd=root, stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
    )
    try:
        port = await read_server_line(process)
        yield f"http://127.0.0.1:{port}", process
    finally:
        process.stdin.close()
        try:
            await asyncio.wait_for(process.wait(), 15)
        except asyncio.TimeoutError:
            process.kill()
            await process.wait()
            raise RuntimeError("The benchmark server did not shut down")


async def server_resources(process):
    process.stdin.write(b"sample\n")
    await process.stdin.drain()
    return await read_server_line(process)


def file_sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as file:
        while block := file.read(CHUNK):
            digest.update(block)
    return digest.hexdigest()


def make_fixture(root, size, mode):
    payload = root / "payload.bin"
    rng = random.Random(122)
    with payload.open("wb") as file:
        while size:
            length = min(size, CHUNK)
            file.write(rng.randbytes(length))
            size -= length
    if mode != "apk":
        return payload
    apk = root / "distribution-benchmark.apk"
    with zipfile.ZipFile(apk, "w") as archive:
        archive.write(payload, "assets/payload.bin")
    payload.unlink()
    return apk


async def receive(ws, kind, matches=lambda _: True):
    async for frame in ws:
        if frame.type == aiohttp.WSMsgType.TEXT:
            message = frame.json()
            if message.get("type") == "ERROR":
                raise RuntimeError(message.get("message", "Server reported an error"))
            if message.get("type") == kind and matches(message):
                return message
    raise RuntimeError(f"WebSocket closed while waiting for {kind}")


async def register(ws, device):
    await ws.send_json({
        "type": "REGISTER", "identity_scheme": IDENTITY_SCHEME,
        "device_id": device, "model": "HTTP benchmark simulator",
        "capabilities": ["push_job_id_v1", "push_resume_v1"],
        "process_instance_id": str(uuid.uuid4()), "push_state": {"status": "available"},
        "push_runtime": {"active": None},
    })
    await receive(ws, "REGISTERED")


async def prepare(client, base, mode, fixture, devices):
    source_size = fixture.stat().st_size
    if mode == "apk":
        filename = fixture.name
        endpoint, field = "/api/apks", "apk"
    else:
        async with client.post(base + "/api/push-jobs", json={
            "client_request_id": str(uuid.uuid4()),
            "target_devices": devices, "mode": mode,
            "dest_path": "/sdcard/STYLY/http-benchmark",
            "source": {"display_name": "benchmark", "declared_file_count": 1,
                       "declared_total_bytes": source_size},
        }) as response:
            response.raise_for_status()
            job = await response.json()
        endpoint, field = job["upload_url"], "files"
        filename = f"benchmark/{fixture.name}" if mode == "sync" else fixture.name
    with fixture.open("rb") as file:
        form = aiohttp.FormData(quote_fields=False)
        form.add_field(field, file, filename=filename)
        async with client.post(base + endpoint, data=form) as response:
            response.raise_for_status()
            published = await response.json()
    if mode == "apk":
        return (
            {"type": "INSTALL_APK", "target_devices": devices,
             "apk_url": published["apk_url"], "apk_filename": published["apk_filename"]},
            published["size"], await asyncio.to_thread(file_sha256, fixture),
        )
    artifact = published["artifact"]
    return (
        {"type": "PUSH_FILES", "job_id": published["job_id"]},
        artifact["byte_size"], artifact["sha256"],
    )


async def transfer(client, ws, file, result, start, dispatch, artifact_size, artifact_hash):
    install = dispatch["type"] == "INSTALL_APK"
    command = await receive(ws, "EXECUTE_INSTALL" if install else "EXECUTE_PUSH_FILES")
    result["dispatch_s"] = time.monotonic() - start
    if install:
        if command.get("full_sha256") != artifact_hash:
            raise RuntimeError("APK command is missing the expected SHA-256")
        url = command["apk_url"]
        identity = {"apk_filename": command["apk_filename"]}
    else:
        if (command["job_id"] != dispatch["job_id"] or command["artifact_size"] != artifact_size
                or command["artifact_sha256"] != artifact_hash):
            raise RuntimeError("Push command does not match the published artifact")
        url = command["artifact_url"]
        identity = {"job_id": command["job_id"], "attempt": command["attempt"]}
        await ws.send_json({"type": "PUSH_JOB_ACCEPTED", **identity})
    async with client.get(url, headers={"Accept-Encoding": "identity"}, allow_redirects=False) as response:
        if response.status != 200 or response.content_length != artifact_size:
            raise RuntimeError(f"Unexpected download response: HTTP {response.status}")
        with file.open("wb") as handle:
            async for block in response.content.iter_chunked(CHUNK):
                handle.write(block)
                result["body_bytes"] += len(block)
    result["download_s"] = time.monotonic() - start
    if install:
        await ws.send_json({"type": "DOWNLOAD_COMPLETE", "task": "install", **identity})
    else:
        artifact = {"artifact_id": command["artifact_id"], **identity}
        await ws.send_json({"type": "PUSH_PHASE", "phase": "validating", **artifact})
    actual_hash = await asyncio.to_thread(file_sha256, file)
    verified = result["body_bytes"] == artifact_size and actual_hash == artifact_hash
    result.update(sha256=actual_hash, sha256_verified=verified, verification_s=time.monotonic() - start)
    if install:
        await ws.send_json({
            "type": "INSTALL_RESULT", "status": "success" if verified else "fail", **identity,
        })
    else:
        if verified:
            await ws.send_json({"type": "PUSH_TRANSFER_COMPLETE", "received_size": artifact_size, **artifact})
            await ws.send_json({"type": "DOWNLOAD_COMPLETE", "task": "push", **artifact})
            await ws.send_json({"type": "PUSH_PHASE", "phase": "applying", **identity})
        await ws.send_json({
            "type": "PUSH_FILES_RESULT", "status": "success" if verified else "fail",
            "dest_path": command["dest_path"], "added": 1, "updated": 0, "deleted": 0, **identity,
        })
        ack = await receive(ws, "PUSH_RESULT_ACK", lambda message: message["job_id"] == identity["job_id"])
        if not ack["accepted"]:
            raise RuntimeError("Server rejected the simulated result")
    if not verified:
        raise RuntimeError("Artifact integrity check failed")


async def observe_results(ws, dispatch, devices, completions, start):
    if dispatch["type"] == "INSTALL_APK":
        while len(completions) < len(devices):
            result = await receive(ws, "INSTALL_RESULT", lambda message: message["device_id"] in devices)
            if result["status"] == "success":
                completions[result["device_id"]] = time.monotonic() - start
        return
    while len(completions) < len(devices):
        event = await receive(ws, "PUSH_JOB_UPDATED", lambda message: message["job"]["job_id"] == dispatch["job_id"])
        now = time.monotonic() - start
        for device, state in event["job"]["devices"].items():
            if state["state"] == "succeeded":
                completions.setdefault(device, now)


async def probe(ws, samples):
    payload = b"http-benchmark"
    while True:
        start = time.monotonic()
        await ws.ping(payload)
        async for message in ws:
            if message.type == aiohttp.WSMsgType.PONG and message.data == payload:
                end = time.monotonic()
                samples.append((start, (end - start) * 1000))
                break
            if message.type == aiohttp.WSMsgType.PING:
                await ws.pong(message.data)
        else:
            raise RuntimeError("The admin probe WebSocket closed")
        await asyncio.sleep(SAMPLE_INTERVAL)


def tree_bytes(path):
    total = 0
    for file in path.rglob("*"):
        with suppress(FileNotFoundError):
            if file.is_file():
                total += file.stat().st_size
    return total


async def sample_storage(server_root, receivers, peaks):
    while True:
        for name, path in (("server", server_root), ("receivers_total", receivers)):
            peaks[name] = max(peaks.get(name, 0), tree_bytes(path))
        await asyncio.sleep(SAMPLE_INTERVAL)


async def stop(task):
    task.cancel()
    with suppress(asyncio.CancelledError):
        await task


async def run_distribution(client, base, admin, connections, dispatch, size, digest, receiver_root, timeout):
    results = {device: {"body_bytes": 0, "sha256_verified": False} for device in connections}
    completions = {}
    samples = []
    async with client.ws_connect(base + "/ws/admin", autoping=False) as probe_ws:
        probe_task = asyncio.create_task(probe(probe_ws, samples))
        start = time.monotonic()
        observer = asyncio.create_task(observe_results(admin, dispatch, connections, completions, start))

        async def receive_artifact(device, ws):
            file = receiver_root / device
            try:
                await asyncio.wait_for(
                    transfer(client, ws, file, results[device], start, dispatch, size, digest), timeout,
                )
            except (asyncio.TimeoutError, OSError, aiohttp.ClientError, RuntimeError) as error:
                # Exception strings from HTTP clients can contain the lease URL.
                results[device]["error"] = str(error) if type(error) is RuntimeError else type(error).__name__
            finally:
                file.unlink(missing_ok=True)

        try:
            await admin.send_json(dispatch)
            await asyncio.gather(*(receive_artifact(device, ws) for device, ws in connections.items()))
            if not any("error" in row for row in results.values()):
                try:
                    await asyncio.wait_for(asyncio.shield(observer), min(timeout, 10))
                except asyncio.TimeoutError:
                    pass
        finally:
            end = time.monotonic()
            await stop(observer)
            await stop(probe_task)
    for device, elapsed in completions.items():
        if "error" not in results[device]:
            results[device]["server_completion_s"] = elapsed
    complete = [row for row in results.values() if "server_completion_s" in row]
    total = max(completions.values()) if len(complete) == len(results) else None
    sample_until = start + total if total is not None else end
    rtts = [rtt for sent, rtt in samples if start <= sent <= sample_until]
    body_bytes = sum(row["body_bytes"] for row in results.values())
    return {
        "total_distribution_s": total,
        "verified_devices": sum(row["sha256_verified"] for row in results.values()),
        "successful_devices": len(complete),
        "artifact_body_bytes_received": body_bytes,
        "aggregate_useful_mbps": (8 * size * len(results) / total / 1e6) if total else None,
        "admin_ws_ping_ms": rtts,
        "devices": results,
    }


async def benchmark(args, root):
    server_root, receivers = root / "server", root / "receivers"
    server_root.mkdir()
    receivers.mkdir()
    fixture = make_fixture(root, args.payload_bytes, args.mode)
    peaks = {}
    async with isolated_server(server_root, args.slots) as (base, process):
        storage = asyncio.create_task(sample_storage(server_root, receivers, peaks))
        try:
            result = await scenario(args, base, process, fixture, receivers)
        finally:
            await stop(storage)
    result["sampled_peak_storage_bytes"] = peaks
    return result


async def scenario(args, base, process, fixture, receivers):
    devices = [str(uuid.uuid4()) for _ in range(args.devices)]
    async with aiohttp.ClientSession(
        connector=aiohttp.TCPConnector(limit=2 * args.devices + 8),
        timeout=aiohttp.ClientTimeout(total=args.timeout),
        auto_decompress=False,
    ) as client:
        connections = {}
        for device in devices:
            ws = await client.ws_connect(base + "/ws/device")
            connections[device] = ws
            await asyncio.wait_for(register(ws, device), 15)
        async with client.ws_connect(base + "/ws/admin") as admin:
            expected = set(devices)

            def all_online(message):
                online = {row["device_id"] for row in message["devices"] if row["status"] == "online"}
                return expected <= online

            await asyncio.wait_for(receive(admin, "DEVICE_LIST", all_online), 15)
            prepare_start = time.monotonic()
            dispatch, size, digest = await prepare(client, base, args.mode, fixture, devices)
            prepare_s = time.monotonic() - prepare_start
            server_before = await server_resources(process)
            client_before = resources()
            result = await run_distribution(
                client, base, admin, connections, dispatch, size, digest, receivers, args.timeout,
            )
            client_after = resources()
            server_after = await server_resources(process)
        await asyncio.gather(*(ws.close() for ws in connections.values()))
    result.update(
        environment={"platform": platform.platform(), "python": platform.python_version(),
                     "aiohttp": aiohttp.__version__, "kind": "loopback_simulator"},
        mode=args.mode, configured_slots=args.slots, targeted_devices=args.devices,
        fixture_payload_bytes=args.payload_bytes, upload_file_bytes=fixture.stat().st_size,
        prepare_s=prepare_s, artifact_size_bytes=size, artifact_sha256=digest,
        server_cpu_s=server_after["cpu_s"] - server_before["cpu_s"],
        receivers_cpu_s=client_after["cpu_s"] - client_before["cpu_s"],
        peak_server_rss_bytes=server_after["peak_rss_bytes"],
        peak_receivers_rss_bytes=client_after["peak_rss_bytes"],
        wire_egress_bytes=None, packet_loss_rate=None, http_range_repair_bytes=0, fec_bytes=0,
    )
    return result


def main():
    if sys.argv[1:] == ["--serve"]:
        asyncio.run(serve())
        return 0
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("apk", "push", "sync"))
    parser.add_argument("--devices", type=int, default=5)
    parser.add_argument("--slots", type=int, default=5)
    parser.add_argument("--payload-bytes", type=int, default=16_777_216)
    parser.add_argument("--timeout", type=int, default=600)
    parser.add_argument("--work-dir", type=Path, default=Path(tempfile.gettempdir()))
    args = parser.parse_args()
    if min(args.devices, args.slots, args.payload_bytes, args.timeout) < 1:
        parser.error("Device count, slots, payload bytes, and timeout must be positive")
    if args.payload_bytes > 2**31 - (1024 if args.mode == "apk" else 0):
        parser.error("The fixture would exceed the server's current 2 GiB admission limit")
    reserve = (args.devices + 4) * (args.payload_bytes + CHUNK)
    if shutil.disk_usage(args.work_dir).free < reserve:
        parser.error(f"Benchmark scratch space must have at least {reserve} bytes free")
    with tempfile.TemporaryDirectory(prefix="mdm-http-benchmark-", dir=args.work_dir.resolve()) as tmp:
        result = asyncio.run(benchmark(args, Path(tmp)))
    print(json.dumps(result, indent=2))
    return 0 if result["successful_devices"] == args.devices else 1


if __name__ == "__main__":
    raise SystemExit(main())
