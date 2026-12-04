"""Smoke-test the loopback benchmark against the real server routes."""

import json
import subprocess
import sys
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parents[1] / "scripts" / "benchmark_http_distribution.py"


@pytest.mark.skipif(sys.platform == "win32", reason="The benchmark uses POSIX resource counters")
@pytest.mark.parametrize("mode", ["apk", "push", "sync"])
def test_http_distribution_benchmark(mode, tmp_path):
    completed = subprocess.run(
        [sys.executable, str(SCRIPT), mode, "--devices", "3", "--slots", "2",
         "--payload-bytes", "65536", "--timeout", "10", "--work-dir", str(tmp_path)],
        capture_output=True, text=True, timeout=30,
    )
    assert completed.returncode == 0, completed.stderr
    report = json.loads(completed.stdout)
    assert report["targeted_devices"] == report["verified_devices"] == report["successful_devices"] == 3
    assert report["artifact_body_bytes_received"] == 3 * report["artifact_size_bytes"]
    assert report["total_distribution_s"] == max(
        device["server_completion_s"] for device in report["devices"].values()
    )
    for device in report["devices"].values():
        assert device["sha256_verified"]
        assert device["sha256"] == report["artifact_sha256"]
        assert device["dispatch_s"] <= device["download_s"] <= device["verification_s"]
        assert device["verification_s"] <= device["server_completion_s"]
    assert list(tmp_path.iterdir()) == []
