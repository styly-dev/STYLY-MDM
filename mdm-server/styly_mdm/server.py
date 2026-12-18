"""STYLY-MDM WebSocket Control Server.

Serves as the bridge between PICO VR HMDs and the web admin console.
HMDs connect via /ws/device, admin consoles via /ws/admin.
Static files for the web console are served from ./static/.
"""

import argparse
import asyncio
import contextlib
import copy
import hashlib
import hmac
import json
import logging
import os
import re
import secrets
import shutil
import socket
import struct
import sys
import tempfile
import time
import uuid
import zipfile
from collections import defaultdict
from collections.abc import AsyncIterator, Awaitable, Callable
from dataclasses import dataclass, field, replace
from ipaddress import ip_address
from itertools import count
from pathlib import Path
from typing import Any
from urllib.parse import urlencode
from aiohttp import WSCloseCode, web
from yarl import URL

# Bundling and integrity references must agree on what counts as content, or a reference
# built from a folder could never match the device that folder was pushed to.
# The hash helpers compute the reference a client checks a downloaded APK against
# before installing it (#39) — same algorithms as the #37 verify feature.
from .device_policy import (
    CommandNotAllowedError,
    command_allowed,
)
from . import configuration_packages
from .configuration_packages import PackageError
from .integrity import apk_cd_digest, file_sha256, is_os_metadata
from .file_transfer import stream_file
from .lbe_maps import LBE_MAP_STAGING_MAX_AGE_SECONDS, LbeMapError, LbeMapStore
from .push_jobs import parse_capabilities
from .browser_control import BrowserControl, CAPABILITY as BROWSER_CAPABILITY
from .browser_tabs import BrowserTabs
from .push_transfer_leases import TRANSFER_IDLE_SECONDS
from .recording_control import RecordingRequests
from .wifi_settings import normalize_revision, public_wifi_state

recording_controls = RecordingRequests()

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
)
log = logging.getLogger("stylymdm")
SERVER_INSTANCE_ID = str(uuid.uuid4())


class _RedactPushLeaseFilter(logging.Filter):
    """Keep Push artifact lease tokens out of the HTTP access log request line."""

    _LEASE = re.compile(r"(lease=)[^&\s\"]+")

    def filter(self, record: logging.LogRecord) -> bool:
        message = record.getMessage()
        redacted = self._LEASE.sub(r"\1REDACTED", message)
        if redacted != message:
            record.msg, record.args = redacted, None
        return True


logging.getLogger("aiohttp.access").addFilter(_RedactPushLeaseFilter())

# Writable runtime data (uploaded APKs, device registry) lives under a
# configurable data directory rather than next to this module. When installed as
# a package (pip/uvx) the module directory is read-only site-packages, so writes
# must go elsewhere. Defaults to the current working directory, which keeps the
# from-source workflow (run.sh does `cd mdm-server`) writing to mdm-server/ as
# before. Override with MDM_DATA_DIR or the --data-dir flag.
DATA_DIR = Path(os.environ.get("MDM_DATA_DIR", ".")).resolve()

APK_DIR = DATA_DIR / "apks"
MAX_APK_SIZE_GIB = 4
MAX_APK_SIZE = MAX_APK_SIZE_GIB * 1024**3

# The signed styly-mdm-client APK matching this server is bundled inside the wheel
# (read-only package data) and seeded into APK_DIR on startup, so the console can
# offer it to out-of-date devices without an operator upload. Release APKs follow
# the styly-mdm-client_<version>.apk convention (.github/workflows/release.yml).
# The regex tolerates an optional "v" prefix and any collision suffix that
# unique_apk_path() appends on re-upload (e.g. "-20260712-200000", optionally plus
# "-<counter>"), so a re-uploaded build is still detected — the mtime tie-break in
# latest_client_apk() then prefers it over the seeded original.
BUNDLED_CLIENT_DIR = Path(__file__).resolve().parent / "client"
CLIENT_APK_RE = re.compile(r"^styly-mdm-client_v?(\d+(?:\.\d+)+)(?:-.*)?\.apk$")

# Maximum number of downloads allowed in flight across the whole server. Fanning a
# file out to a large group otherwise makes every device pull it at once, spiking
# LAN/server bandwidth. Install and Push hold a slot through device completion;
# LBE map GETs hold one through the HTTP stream. Read when first created so tests and
# the --max-concurrent-transfers flag can override it.
MAX_CONCURRENT_TRANSFERS = max(1, int(os.environ.get("MDM_MAX_CONCURRENT_TRANSFERS", "5")))

# Seconds a single device may hold a transfer slot before it is force-released, so
# a silent/offline/stuck device cannot block the queue indefinitely. Generous by
# default: a large APK over a slow LAN can legitimately take minutes. Lowering it
# recovers stuck slots sooner at the risk of releasing a slow-but-healthy transfer
# early, which only relaxes throttling and never drops the job itself.
TRANSFER_TIMEOUT = float(os.environ.get("MDM_TRANSFER_TIMEOUT", "600"))

# A stalled browser must not serialize all server-side publications behind its
# WebSocket. Each admin send is bounded independently in _broadcast_admin_message.
ADMIN_SEND_TIMEOUT = max(0.1, float(os.environ.get("MDM_ADMIN_SEND_TIMEOUT", "5")))

# The two kinds of byte-moving job. A device can be in one of each at the same time
# (an admin can push files to a group already installing an APK), so both the slot
# registry and the release path are keyed by task, never by device alone.
TASK_INSTALL = "install"

# Seconds a self-updating client may stay away before the update is declared lost.
# The client schedules a device power cycle (shutdown at +2 min, startup at +3 min)
# before killing itself with the install, then boots and re-registers; the window
# must cover that whole cycle plus boot and reconnect backoff with margin.
SELF_UPDATE_TIMEOUT = float(os.environ.get("MDM_SELF_UPDATE_TIMEOUT", "480"))

# A device that has re-registered is online and responsive, so the post-update
# auto-verify should answer within seconds. Bound it anyway: a client that never
# returns VERIFY_APK_RESULT while staying connected would otherwise pin its entry
# (and the "verifying" phase) in memory until the next disconnect or update.
SELF_UPDATE_VERIFY_TIMEOUT = float(os.environ.get("MDM_SELF_UPDATE_VERIFY_TIMEOUT", "120"))

# Seconds a retiring client may stay silent before the retire is declared
# successful — for a retire (#49), silence IS the success signal: a removed
# client can send nothing. Both failure modes resurface well inside this window:
# a client whose uninstall never ran still holds its WebSocket (checked directly
# at the deadline), and one that was merely killed is restarted by the ToBService
# keep-alive and re-registers within the ≤30 s reconnect backoff. No reboot is
# involved, so this is much shorter than SELF_UPDATE_TIMEOUT.
RETIRE_TIMEOUT = float(os.environ.get("MDM_RETIRE_TIMEOUT", "120"))

# device_id -> in-flight client self-update, created when the device announces
# SELF_UPDATE_STARTING right before killing itself with the install:
#   {phase: "updating"|"verifying", correlation_id, target_version_code,
#    apk_filename, package_name, expected_full_sha256, expected_cd_sha256,
#    started_at, timeout_task}
# Deliberately in-memory: if the server restarts mid-update the device still
# recovers on its own (the power cycle is device-side) and simply re-registers
# through the no-pending path; only the "updating" label and the result report
# are lost.
pending_self_updates: dict[str, dict] = {}

# device_id -> in-flight retire (#49), created when the device announces
# SELF_UNINSTALL_STARTING right before uninstalling itself:
#   {correlation_id, started_at, timeout_task}
# The self-update semantics inverted: staying away past RETIRE_TIMEOUT is the
# success (the registry record is then flagged retired), re-registering is the
# failure. Deliberately in-memory: a server restart mid-retire loses the entry,
# so a device can never be marked retired spuriously — it simply shows offline
# and the operator re-checks it and uses Forget.
pending_retires: dict[str, dict] = {}

# device_id -> {apk_filename, full_sha256, cd_sha256} captured when EXECUTE_INSTALL
# is dispatched to that device. A self-update announced later (SELF_UPDATE_STARTING)
# verifies against these dispatched bytes rather than re-hashing whatever the
# client-echoed filename now points at: a same-name re-upload between dispatch and
# announcement — or an empty/wrong echo — would otherwise shift the verify
# reference off the file we actually told the device to install. Overwritten on the
# next dispatch to the device and evicted on disconnect, so it holds at most one
# entry per device. Hashes are None when the dispatched APK was not a local upload.
last_install_dispatch: dict[str, dict] = {}

# (path, size, mtime_ns) -> {"full_sha256", "cd_sha256"} for uploaded APKs, so a
# fan-out to N devices hashes the file once, not N times. Keyed on stat identity:
# replacing the file invalidates naturally.
_apk_hash_cache: dict[tuple[str, int, int], dict] = {}

# Kept as a data-path name for installations that still have files from the retired
# pre-job Push endpoint. Those files are left untouched and are no longer served.
BUNDLE_DIR = DATA_DIR / "bundles"
# The job-v1 upload endpoint still uses the original limits.
MAX_BUNDLE_SIZE = 2 * 1024 * 1024 * 1024  # 2 GiB (total uploaded bytes before zipping)
MAX_BUNDLE_ENTRIES = 5000  # cap files per bundle to bound tree reconstruction

# Packages DELETE_APP refuses to touch (#63). Removing either of these behind the
# console's back would leave the device unmanaged: the client must only ever go
# through the ordered retire ceremony (RETIRE_DEVICE), which uninstalls the guard
# first, drops the keep-alive and announces itself before disappearing. Nothing
# enforces that these strings track the client's applicationId / GuardLink.
# GUARD_PACKAGE — the client re-checks against its own package names on arrival,
# so a drift here degrades to a device-side refusal rather than a lost device.
PROTECTED_PACKAGES = {"com.styly.mdmclient", "com.styly.mdmguard"}

# Persistent per-device registry: serial -> {label, model, ip, last_seen, startup_app, battery}
REGISTRY_PATH = DATA_DIR / "device_registry.json"
MAX_LABEL_LEN = 64
MAX_GROUP_NAME_LEN = 64
IDENTITY_SCHEME = "styly_device_id_v1"
CANONICAL_DEVICE_ID_RE = re.compile(
    r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"
)
PROVISIONAL_STATUSES = {"resolving", "access_denied", "io_error", "unsupported_api"}
PROVISIONAL_RESULT_TYPES = {"REBOOT_RESULT", "POWER_OFF_RESULT"}
PROVISIONAL_RESULT_COMMANDS = {
    "REBOOT_RESULT": "EXECUTE_REBOOT",
    "POWER_OFF_RESULT": "EXECUTE_POWER_OFF",
}
MAX_DEVICE_MODEL_LEN = 128
MAX_DEVICE_IP_LEN = 64
MAX_VERSION_NAME_LEN = 64
MAX_IDENTITY_DIAGNOSTIC_LEN = 256

@dataclass(slots=True)
class _DeviceRegistrationGate:
    """The single entry point for every REGISTER that claims or refreshes a device.

    First registrations, provisional promotions and refreshes of one device_id are
    admitted one at a time. The admitted registration installs ownership and runs
    its Push state update and REGISTERED acknowledgement while holding the gate, so
    the next connection takes ownership only after that work has finished (#120).
    ``latest`` keeps the newest admitted connection order, even after disconnect,
    so an older socket can never claim the device afterwards.
    """

    latest: int = -1
    lock: asyncio.Lock = field(default_factory=asyncio.Lock)

    @contextlib.asynccontextmanager
    async def admit(
        self,
        ws: web.WebSocketResponse,
        device_id: str,
        connection_order: int,
        *,
        refresh: bool,
    ) -> AsyncIterator[bool]:
        """Hold the gate and yield whether this registration may proceed.

        A refresh is admitted only on the owning socket. A first registration is
        admitted unless a newer connection has already been admitted.
        """
        async with self.lock:
            if refresh:
                admitted = _owns_device(device_id, ws)
            else:
                admitted = connection_order >= self.latest
                if admitted:
                    self.latest = connection_order
            yield admitted


# Connected devices: device_id -> live connection and device state.
devices: dict[str, dict] = {}
browser_control = BrowserControl(devices, command_allowed, browser_tabs=BrowserTabs())
_device_connection_order = count()
_DEVICE_REGISTRATION_GATES = web.AppKey("device_registration_gates", dict)

# One entry per live, not-yet-identified socket. This collection is intentionally
# absent from every persistence path; its connection_id is live-connection scoped
# and is invalidated when the socket disconnects or promotes to a device identity.
provisional_connections: dict[web.WebSocketResponse, dict] = {}

# device_id -> last-known record {label, model, ip, last_seen, startup_app, battery}.
# Remembers every device that has connected at least once so it stays listed
# while offline. Survives restarts (persisted to REGISTRY_PATH).
device_registry: dict[str, dict] = {}

@dataclass(frozen=True)
class _DeviceGroup:
    members: tuple[str, ...] = ()
    package_id: str | None = None
    deployment_revision: str | None = None
    deployment_at_ms: int | None = None

    def effective_revision(self, profile: dict) -> str:
        return self.deployment_revision or profile["published_revision"]


@dataclass(frozen=True)
class _ConfigurationRegistry:
    # Writers replace these maps in a detached candidate.
    groups: dict[str, _DeviceGroup] = field(default_factory=dict)
    packages: dict[str, dict] | None = field(default_factory=dict)
    revision: int = 0


_configuration = _ConfigurationRegistry()
_registry_extras: dict = {}
_registry_readable = True
_CONFIGURATION_FIELDS = ("groups", "packages")

# Connected admin WebSocket sessions
admin_connections: set[web.WebSocketResponse] = set()
_admin_send_locks: dict[web.WebSocketResponse, asyncio.Lock] = {}

# PushRuntime replaces only this server-local construction seam. Mutating
# aiohttp.web.WebSocketResponse process-wide changes unrelated applications and
# makes import order observable.
_websocket_response_factory = web.WebSocketResponse

# (device_id, task) -> Future for the transfer slot a device holds during a job.
# Resolving the future releases the slot so the next queued device is dispatched
# (see release_transfer_slot / _run_install_job). Module-global so device-originated
# install messages and disconnect can route a release to the dispatcher coroutine waiting
# on it. Push-v1 uses its own exact transfer registry. The task
# is part of the key so a push's terminal message cannot free the install slot the
# same device is holding, and vice versa.
pending_transfers: dict[tuple[str, str], "asyncio.Future[str]"] = {}

# Strong references to in-flight transfer-job tasks. asyncio only keeps weak
# references to tasks, so without this a backgrounded job could be garbage
# collected mid-run. Entries are discarded when the task finishes.
_transfer_tasks: set["asyncio.Task"] = set()

# Server-wide pool of transfer slots, shared by every byte-moving fan-out. The
# throttle belongs to the transfer *resource* (the LAN, the server's uplink), not to
# any one action: a per-job semaphore would let two overlapping install jobs run 2N
# transfers, and would leave a concurrent install and push blind to each other.
#
# Built lazily rather than at import because an asyncio.Semaphore binds to the first
# event loop that awaits it, and the test suite runs each case in a fresh loop.
_transfer_sem: "asyncio.Semaphore | None" = None
_transfer_sem_loop: "asyncio.AbstractEventLoop | None" = None


# ---------------------------------------------------------------------------
# Device registry (persistent, additive — never the identity key)
# ---------------------------------------------------------------------------

def parse_push_state_status(push_state) -> str | None:
    """Return a device's reported durable Push state status, or None if malformed."""
    status = push_state.get("status") if isinstance(push_state, dict) else None
    return status if status in {"available", "unavailable"} else None


def parse_push_state_reset(push_state) -> dict | None:
    """Return a one-shot notice that the client discarded unreadable Push state."""
    reset = push_state.get("reset") if isinstance(push_state, dict) else None
    if not isinstance(reset, dict) or not isinstance(reset.get("reason"), str):
        return None
    detail = reset.get("detail") if isinstance(reset.get("detail"), str) else ""
    return {
        "reason": reset["reason"][:64],
        "detail": " ".join(detail.split())[:256],
    }


def _coerce_record(value) -> dict | None:
    """Normalize a registry value into a record.

    Accepts the legacy flat shape (a label string) and the current record shape
    (a dict). Returns None for anything else.
    """
    if isinstance(value, str):
        return {
            "label": value.strip(),
            "model": "",
            "ip": "",
            "last_seen": None,
            "startup_app": None,
            "battery": None,
            "version_code": None,
            "version_name": "",
            "retired": False,
            "identity_kind": "legacy",
        }
    if isinstance(value, dict):
        label = value.get("label", "")
        model = value.get("model", "")
        ip = value.get("ip", "")
        last_seen = value.get("last_seen")
        startup_app = value.get("startup_app")
        battery = _coerce_battery(value.get("battery"))
        version_code = value.get("version_code")
        if isinstance(version_code, bool) or not isinstance(version_code, int):
            version_code = None
        version_name = value.get("version_name")
        return {
            **value,
            "label": label.strip() if isinstance(label, str) else "",
            "model": model if isinstance(model, str) else "",
            "ip": ip if isinstance(ip, str) else "",
            "last_seen": last_seen if isinstance(last_seen, (int, float)) else None,
            "startup_app": startup_app if isinstance(startup_app, dict) else None,
            "battery": battery,
            "version_code": version_code,
            "version_name": version_name if isinstance(version_name, str) else "",
            "retired": value.get("retired") is True,
            "identity_kind": "canonical" if value.get("identity_kind") == "canonical" else "legacy",
            "configuration_state": configuration_packages.public_configuration_state(value.get("configuration_state")),
            "wifi_state": public_wifi_state(value.get("wifi_state")),
        }
    return None


def _coerce_battery(value) -> dict | None:
    """Normalize battery telemetry into {level, charging, last_seen}.

    Battery telemetry is optional for backward compatibility with older clients.
    """
    if not isinstance(value, dict):
        return None

    level = value.get("level")
    if isinstance(level, bool) or not isinstance(level, (int, float)):
        return None
    level = int(level)
    if level < 0 or level > 100:
        return None

    charging = value.get("charging")
    if not isinstance(charging, bool):
        return None

    last_seen = value.get("last_seen", value.get("timestamp"))
    if not isinstance(last_seen, (int, float)) or isinstance(last_seen, bool):
        last_seen = time.time()

    return {
        "level": level,
        "charging": charging,
        "last_seen": last_seen,
    }


def public_current_wifi(value) -> dict | None:
    """Normalize the optional currently connected Wi-Fi identity."""
    if not isinstance(value, dict):
        return None
    ssid = value.get("ssid")
    if not isinstance(ssid, str):
        return None
    if not ssid:
        return None
    try:
        if len(ssid.encode("utf-8")) > 32:
            return None
    except UnicodeEncodeError:
        return None
    raw_bssid = value.get("bssid")
    bssid = raw_bssid.strip().lower() if isinstance(raw_bssid, str) else ""
    if (not re.fullmatch(r"(?:[0-9a-f]{2}:){5}[0-9a-f]{2}", bssid)
            or int(bssid[:2], 16) & 1 or bssid in {"00:00:00:00:00:00", "02:00:00:00:00:00"}):
        bssid = None
    return {"ssid": ssid, "bssid": bssid}


def _group_name(value) -> str:
    return value.strip()[:MAX_GROUP_NAME_LEN].rstrip() if isinstance(value, str) else ""


def _coerce_group_members(value) -> tuple[str, ...]:
    if not isinstance(value, list):
        return ()
    return tuple(dict.fromkeys(member for member in value if isinstance(member, str) and member))


def _remove_duplicate_memberships(groups: dict[str, _DeviceGroup]) -> None:
    owner: dict[str, str] = {}
    for name, group in sorted(groups.items()):
        unique = []
        for device_id in group.members:
            if device_id in owner:
                log.warning("Duplicate group membership for %s: kept %r, removed from %r",
                            device_id, owner[device_id], name)
                continue
            owner[device_id] = name
            unique.append(device_id)
        groups[name] = replace(group, members=tuple(unique))


def _serialized_groups(configuration: _ConfigurationRegistry) -> dict:
    groups = {}
    for name, group in configuration.groups.items():
        entry = {"members": list(group.members), "package_id": group.package_id}
        if group.deployment_revision is not None:
            entry["deployment_revision"] = group.deployment_revision
        if group.deployment_at_ms is not None:
            entry["deployment_at_ms"] = group.deployment_at_ms
        groups[name] = entry
    return groups


def _read_configuration(raw: dict) -> _ConfigurationRegistry:
    raw_groups = raw.get("groups", {})
    if not isinstance(raw_groups, dict):
        raise PackageError("Invalid saved groups")

    groups: dict[str, _DeviceGroup] = {}
    if "packages" in raw:
        packages = configuration_packages.load_packages(raw["packages"])
        for raw_name, entry in raw_groups.items():
            name = _group_name(raw_name)
            if (not name or name in groups or len(raw_name) > MAX_GROUP_NAME_LEN
                    or not isinstance(entry, dict)
                    or set(entry) - {"deployment_revision", "deployment_at_ms"} != {"members", "package_id"}
                    or not isinstance(entry["members"], list)
                    or any(not isinstance(member, str) or not member for member in entry["members"])):
                raise PackageError("Invalid saved group")
            package_id = entry["package_id"]
            if package_id is not None and (normalize_revision(package_id) is None or package_id not in packages):
                raise PackageError("Invalid saved package assignment")
            revision = entry.get("deployment_revision")
            if revision is not None and (normalize_revision(revision) is None or package_id is None
                                        or packages[package_id]["published_revision"] is None):
                raise PackageError("Invalid saved group deployment revision")
            deployed_at = entry.get("deployment_at_ms")
            if deployed_at is not None and (type(deployed_at) is not int or not 1 <= deployed_at <= 253402300799999
                                            or revision is None):
                raise PackageError("Invalid saved group deployment time")
            groups[name] = _DeviceGroup(_coerce_group_members(entry["members"]), package_id, revision, deployed_at)
    else:
        # Released servers saved {name: [device_id]} and allowed several groups per device.
        packages = {}
        for raw_name, members in raw_groups.items():
            name = _group_name(raw_name)
            if name in groups or not isinstance(members, list):
                raise PackageError("Invalid saved groups")
            if name:
                groups[name] = _DeviceGroup(_coerce_group_members(members))

    _remove_duplicate_memberships(groups)
    return _ConfigurationRegistry(groups, packages)


def _unavailable_configuration(raw_groups, *, legacy: bool = False) -> _ConfigurationRegistry:
    groups = {}
    if isinstance(raw_groups, dict):
        for raw_name, entry in raw_groups.items():
            if name := _group_name(raw_name):
                members = entry.get("members") if isinstance(entry, dict) else entry
                groups[name] = _DeviceGroup(_coerce_group_members(members))
        if not legacy:
            _remove_duplicate_memberships(groups)
    return _ConfigurationRegistry(groups, None)


def _backup_registry() -> None:
    """Copy the registry aside before a format migration that cannot be undone."""
    stamp = time.strftime("%Y%m%d-%H%M%S")
    backup = REGISTRY_PATH.with_name(f"{REGISTRY_PATH.name}.{stamp}-{uuid.uuid4().hex}.bak")
    tmp = None
    try:
        # NamedTemporaryFile creates the copy with the registry's private mode.
        with tempfile.NamedTemporaryFile(dir=REGISTRY_PATH.parent, delete=False) as output:
            tmp = Path(output.name)
            output.write(REGISTRY_PATH.read_bytes())
            output.flush()
            os.fsync(output.fileno())
        tmp.replace(backup)
    except OSError as exc:
        if tmp is not None:
            tmp.unlink(missing_ok=True)
        raise PackageError(f"Registry backup could not be saved: {exc}") from None
    log.warning("Registry format migration: saved the previous registry to %s", backup)


def _has_configuration_data(raw: dict) -> bool:
    # A flat device registry may have a device named "groups" or "packages".
    packages = raw.get("packages")
    if isinstance(packages, dict) and ("version" in packages or "packages" in packages):
        return True
    groups = raw.get("groups")
    return isinstance(groups, dict) and any(
        isinstance(entry, list) or isinstance(entry, dict) and isinstance(entry.get("members"), list)
        for entry in groups.values()
    )


def load_registry() -> None:
    """Load the registry and atomically migrate supported older configurations."""
    global _configuration, _registry_readable, SERVER_INSTANCE_ID
    SERVER_INSTANCE_ID = str(uuid.uuid4())
    device_registry.clear()
    _registry_extras.clear()
    _registry_readable = True
    raw = None
    try:
        raw = json.loads(REGISTRY_PATH.read_text(encoding="utf-8"))
        if not isinstance(raw, dict):
            raise ValueError("expected a JSON object")
        wrapped = isinstance(raw.get("devices"), dict)
        if not wrapped and _has_configuration_data(raw):
            raise ValueError("configuration registry is missing its device map")
    except FileNotFoundError:
        _configuration = _ConfigurationRegistry()
        return
    except (ValueError, OSError, RecursionError) as exc:
        _registry_readable = False
        if isinstance(raw, dict):
            _configuration = _unavailable_configuration(raw.get("groups"), legacy="packages" not in raw)
        else:
            _configuration = _ConfigurationRegistry(packages=None)
        log.warning("Device registry unavailable at %s: %s; saved data retained", REGISTRY_PATH, exc)
        return

    devices_raw = raw["devices"] if wrapped else raw
    for device_id, value in devices_raw.items():
        if (record := _coerce_record(value)) is not None:
            device_registry[device_id] = record

    if wrapped:
        raw_groups = raw.get("groups", {})
        _registry_extras.update({
            key: value for key, value in raw.items()
            if key != "devices" and key not in _CONFIGURATION_FIELDS
        })
        try:
            candidate = _read_configuration(raw)
            if "packages" not in raw or raw_groups != _serialized_groups(candidate):
                _backup_registry()
                if not _write_registry(candidate, device_registry):
                    raise PackageError("Configuration migration could not be saved")
            _configuration = candidate
        except PackageError as exc:
            _configuration = _unavailable_configuration(raw_groups, legacy="packages" not in raw)
            _registry_extras.update({key: raw[key] for key in _CONFIGURATION_FIELDS if key in raw})
            log.warning("Configuration packages unavailable: %s; saved data retained", exc)
    else:
        _configuration = _ConfigurationRegistry()
    log.info("Loaded %d device(s) and %d group(s) from registry",
             len(device_registry), len(_configuration.groups))


def _write_registry(configuration: _ConfigurationRegistry, records: dict[str, dict]) -> bool:
    """Persist device and group state with one private, atomic registry replace."""
    if not _registry_readable:
        return False
    payload = {**_registry_extras, "devices": records}
    if configuration.packages is not None:
        payload["groups"] = _serialized_groups(configuration)
        payload["packages"] = {"version": configuration_packages.VERSION, "packages": configuration.packages}

    tmp = None
    try:
        with tempfile.NamedTemporaryFile(dir=REGISTRY_PATH.parent, delete=False) as output:
            tmp = Path(output.name)
            data = json.dumps(payload, ensure_ascii=False, indent=2)
            output.write(data.encode("utf-8", errors="backslashreplace"))
            output.flush()
            os.fsync(output.fileno())
        tmp.replace(REGISTRY_PATH)
        return True
    except (OSError, RecursionError) as exc:
        log.error("Failed to persist device registry: %s", exc)
        if tmp is not None:
            try:
                tmp.unlink(missing_ok=True)
            except OSError as cleanup_error:
                log.warning("Could not remove temporary device registry: %s", cleanup_error)
        return False


def save_registry() -> bool:
    return _write_registry(_configuration, device_registry)


TELEMETRY_SAVE_DELAY = 1.0
DEVICE_LIST_BROADCAST_DELAY = 0.15

# Telemetry writes are synchronous, so a timer can save the latest registry state
# without a background task or in-flight coordination.
_telemetry_save_handle: asyncio.TimerHandle | None = None

# Only admin broadcasts can overlap an await. A request during a send marks one
# follow-up send; requests during the delay before the next send share that run.
_device_list_broadcast_task: asyncio.Task | None = None
_device_list_broadcast_pending = False


def _record_telemetry() -> None:
    _schedule_telemetry_save()
    _schedule_device_list_broadcast()


def _schedule_telemetry_save() -> None:
    global _telemetry_save_handle
    if _telemetry_save_handle is None:
        _telemetry_save_handle = asyncio.get_running_loop().call_later(
            TELEMETRY_SAVE_DELAY, _run_telemetry_save,
        )


def _run_telemetry_save() -> None:
    global _telemetry_save_handle
    _telemetry_save_handle = None
    try:
        save_registry()
    except Exception:
        log.exception("telemetry-registry-save failed")


def _flush_telemetry_save() -> None:
    if _telemetry_save_handle is not None:
        _telemetry_save_handle.cancel()
        _run_telemetry_save()


def _schedule_device_list_broadcast() -> None:
    global _device_list_broadcast_task, _device_list_broadcast_pending
    if admin_connections:
        loop = asyncio.get_running_loop()
        task = _device_list_broadcast_task
        if task is not None and not task.done() and task.get_loop() is loop:
            _device_list_broadcast_pending = True
            return
        _device_list_broadcast_task = loop.create_task(
            _run_device_list_broadcast(), name="device-list-broadcast",
        )


async def _run_device_list_broadcast() -> None:
    global _device_list_broadcast_task, _device_list_broadcast_pending
    current = asyncio.current_task()
    loop = asyncio.get_running_loop()
    try:
        await asyncio.sleep(DEVICE_LIST_BROADCAST_DELAY)
        while True:
            _device_list_broadcast_pending = False
            started_at = loop.time()
            try:
                await broadcast_device_list()
            except Exception:
                log.exception("device-list-broadcast failed")
            if not _device_list_broadcast_pending:
                break
            remaining = DEVICE_LIST_BROADCAST_DELAY - (loop.time() - started_at)
            if remaining > 0:
                await asyncio.sleep(remaining)
    finally:
        if _device_list_broadcast_task is current:
            _device_list_broadcast_task = None
            _device_list_broadcast_pending = False


async def _flush_device_list_broadcast() -> None:
    task = _device_list_broadcast_task
    if task is not None and not task.done():
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)


async def _flush_telemetry(app: web.Application) -> None:
    await _flush_device_list_broadcast()
    _flush_telemetry_save()


def _commit_configuration(
    candidate: _ConfigurationRegistry, *, records: dict[str, dict] | None = None,
) -> bool:
    """Expose a proposed change only after its registry replacement succeeds."""
    global _configuration
    changed = candidate.groups != _configuration.groups or candidate.packages != _configuration.packages
    committed = replace(candidate, revision=_configuration.revision + int(changed))
    if not _write_registry(committed, device_registry if records is None else records):
        return False
    if records is not None:
        device_registry.clear()
        device_registry.update(records)
    _configuration = committed
    return True


def _save_groups(groups: dict[str, _DeviceGroup]) -> bool:
    return _configuration.packages is not None and _commit_configuration(replace(_configuration, groups=groups))


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------

def build_device_list_msg() -> str:
    """Build a DEVICE_LIST payload merging online and known-but-offline devices.

    Online devices report live data with status "online". Devices that exist in
    the persistent registry but are not currently connected are included with
    status "offline" and their last-known data, so the full fleet stays visible.
    Each entry carries its display `label` (empty if unassigned). Labeled devices
    sort first by label; unlabeled devices fall to the bottom by serial. The sort
    is independent of online status, so a row keeps its place across transitions.
    """
    device_list = [
        {
            "device_id": d["device_id"],
            "label": device_registry.get(d["device_id"], {}).get("label", ""),
            "model": d["model"],
            "ip": d["ip"],
            "status": d.get("status", "online"),
            "identity_kind": d.get("identity_kind", "legacy"),
            "startup_app": d.get("startup_app"),
            "battery": d.get("battery"),
            "last_seen": device_registry.get(d["device_id"], {}).get("last_seen"),
            "version_code": d.get("version_code"),
            "version_name": d.get("version_name", ""),
            # Live-only: whether the connected client can currently accept Push.
            "push_state_status": d.get("push_state_status"),
            "open_url_supported": BROWSER_CAPABILITY in d.get("capabilities", []) and command_allowed(d),
            "close_browser_tabs_supported": browser_control.tabs_supported(d),
            "recording_control_supported": recording_controls.supported(d),
            "configuration_supported": d.get("status") == "online" and _supports_configuration(d),
            "configuration_state": d.get("configuration_state"),
            "wifi_state": d.get("wifi_state"),
            "current_wifi": d.get("current_wifi"),
        }
        for d in devices.values()
    ]
    for serial, rec in device_registry.items():
        if serial in devices:
            continue
        # A device that killed itself for a self-update is expected back within
        # minutes; label it "updating" rather than "offline" until it re-registers
        # or the update times out. A device that announced a self-uninstall is
        # "retiring" until its timeout settles it, and "retired" is the terminal
        # state a successful retire parks the record in.
        pend = pending_self_updates.get(serial)
        if serial in pending_retires:
            status = "retiring"
        elif rec.get("retired"):
            status = "retired"
        elif pend is not None and pend.get("phase") == "updating":
            status = "updating"
        else:
            status = "offline"
        device_list.append({
            "device_id": serial,
            "label": rec.get("label", ""),
            "model": rec.get("model", ""),
            "ip": rec.get("ip", ""),
            "status": status,
            "startup_app": rec.get("startup_app"),
            "battery": rec.get("battery"),
            "last_seen": rec.get("last_seen"),
            "version_code": rec.get("version_code"),
            "version_name": rec.get("version_name", ""),
            "identity_kind": rec.get("identity_kind", "legacy"),
            "push_state_status": None,
            "recording_control_supported": False,
            "configuration_supported": False,
            "configuration_state": rec.get("configuration_state"),
            "wifi_state": rec.get("wifi_state"),
            "current_wifi": None,
        })
    device_list.sort(
        key=lambda e: (e["label"] == "", (e["label"] or e["device_id"]).lower())
    )
    return json.dumps({"type": "DEVICE_LIST", "devices": device_list}, separators=(",", ":"))


def build_provisional_connection_list_msg() -> str:
    connections = []
    for entry in provisional_connections.values():
        connections.append({
            "connection_id": entry["connection_id"],
            "model": entry["model"],
            "ip": entry["ip"],
            "version_code": entry["version_code"],
            "version_name": entry["version_name"],
            "identity_status": entry["identity_status"],
            "diagnostic": entry["diagnostic"],
            "mint_attempted": entry["mint_attempted"],
            "capabilities": list(entry.get("capabilities", [])),
            "power_control_supported": command_allowed(entry, "EXECUTE_REBOOT"),
            "connected_at": entry["connected_at"],
            "last_status_at": entry["last_status_at"],
        })
    connections.sort(key=lambda entry: (entry["connected_at"], entry["model"], entry["ip"]))
    return json.dumps({"type": "PROVISIONAL_CONNECTION_LIST", "connections": connections})


async def broadcast_device_list():
    """Send the current device list to every connected admin."""
    if not admin_connections:
        return
    await _broadcast_admin_message(build_device_list_msg())


async def broadcast_provisional_connection_list() -> None:
    if not admin_connections:
        return
    await _broadcast_admin_message(build_provisional_connection_list_msg())


def _public_packages() -> list[dict]:
    packages = _configuration.packages or {}
    return [
        configuration_packages.public_summary(package_id, packages[package_id])
        for package_id in sorted(packages, key=lambda key: (packages[key]["name"], key))
    ]


def _published_group_profile(group: _DeviceGroup) -> dict | None:
    profile = (_configuration.packages or {}).get(group.package_id)
    if profile is not None and profile["published_revision"] is not None:
        return profile
    return None


def build_group_list_msg() -> str:
    """Build group membership, package references and public deployment metadata."""
    group_entries = sorted(_configuration.groups.items())
    groups = {name: list(group.members) for name, group in group_entries}
    assignments = {name: group.package_id for name, group in group_entries if group.package_id is not None}
    deployments = {}
    for name, group in group_entries:
        profile = _published_group_profile(group)
        if profile is None:
            continue
        settings = configuration_packages.published_settings(profile)
        deployment = {
            "package_id": group.package_id,
            "revision": group.effective_revision(profile),
            "keys": list(settings),
        }
        deployment["wifi_mode"] = _wifi_mode(settings)
        deployments[name] = deployment
    return json.dumps({"type": "GROUP_LIST", "groups": groups, "assignments": assignments,
                       "packages": _public_packages(), "deployments": deployments,
                       "registry_writable": _registry_readable,
                       "configuration_available": _configuration.packages is not None,
                       "revision": _configuration.revision,
                       "server_instance_id": SERVER_INSTANCE_ID})


async def broadcast_group_list():
    """Send the current group list to every connected admin."""
    await _broadcast_admin_message(build_group_list_msg())


async def _broadcast_admin_message(message: str) -> None:
    await _queue_admin_message(message)


async def _send_admin_frames(ws: web.WebSocketResponse, frames: list[str]) -> None:
    # Check membership before creating a lock. A fan-out already queued when this
    # console disconnects must not recreate a stale lock after its handler removes it.
    if ws not in admin_connections:
        return
    lock = _admin_send_locks.get(ws)
    if lock is None:
        lock = asyncio.Lock()
        _admin_send_locks[ws] = lock

    try:
        async def send_locked() -> None:
            async with lock:
                if ws not in admin_connections:
                    return
                for frame in frames:
                    await ws.send_str(frame)

        # Bound the whole operation, including time spent queued behind another
        # send to this console.
        await asyncio.wait_for(send_locked(), ADMIN_SEND_TIMEOUT)
    except asyncio.CancelledError:
        raise
    except Exception:
        # Several queued sends can hit their deadline at once. Only the first
        # failure that still owns a connected socket should close it.
        if ws not in admin_connections:
            return
        log.warning("Could not send message to admin WebSocket", exc_info=True)
        admin_connections.discard(ws)
        _admin_send_locks.pop(ws, None)
        try:
            await asyncio.wait_for(
                ws.close(
                    code=WSCloseCode.GOING_AWAY,
                    message=b"admin send failed",
                    drain=False,
                ),
                ADMIN_SEND_TIMEOUT,
            )
        except asyncio.CancelledError:
            raise
        except (Exception, asyncio.TimeoutError):
            log.warning("Could not close failed admin WebSocket", exc_info=True)


async def _send_admin_error(
    ws: web.WebSocketResponse, message: str, *, operation: str | None = None, name: str | None = None,
) -> None:
    payload = {"type": "ERROR"}
    if operation is not None:
        payload.update(operation=operation, name=name)
    payload["message"] = message
    await _send_admin_frames(ws, [json.dumps(payload)])


def _queue_admin_message(
    message: str,
    *,
    acknowledgement: tuple[web.WebSocketResponse, str] | None = None,
    acknowledgement_after: bool = False,
) -> Awaitable[None]:
    """Schedule best-effort sends with an optional frame before or after the message."""
    async def send_one(ws: web.WebSocketResponse) -> None:
        frames = []
        is_requester = acknowledgement is not None and ws is acknowledgement[0]
        if is_requester and not acknowledgement_after:
            frames.append(acknowledgement[1])
        frames.append(message)
        if is_requester and acknowledgement_after:
            frames.append(acknowledgement[1])
        await _send_admin_frames(ws, frames)

    fanout = asyncio.gather(*(send_one(ws) for ws in tuple(admin_connections)))

    async def finish() -> None:
        try:
            await asyncio.shield(fanout)
        except asyncio.CancelledError:
            # Keep already-bounded sends alive when aiohttp cancels a request
            # handler while it is publishing its final state.
            await asyncio.shield(fanout)
            raise

    return finish()


async def forward_to_admins(payload: dict):
    """Forward a message (e.g. LAUNCH_RESULT) to all admin connections."""
    await _broadcast_admin_message(json.dumps(payload))


def _client_apk_version(name: str) -> tuple[str, tuple[int, ...]] | None:
    """Parse a styly-mdm-client APK filename into (version_str, version_tuple).

    Returns None when the name is not a client APK. The tuple is for ordering
    (so "0.10.0" > "0.2.0"); the string is what the console displays/compares.
    """
    m = CLIENT_APK_RE.match(name)
    if not m:
        return None
    ver_str = m.group(1)
    return ver_str, tuple(int(part) for part in ver_str.split("."))


def latest_client_apk() -> dict | None:
    """The newest styly-mdm-client APK in APK_DIR, or None if there is none.

    Newest wins by version tuple, ties broken by mtime (a re-upload of the same
    tag lands as ``..._v0.3.0-1.apk``). The returned url is relative to the server
    root; the console makes it absolute against its own origin, exactly like an
    operator-uploaded APK's url.
    """
    best: tuple[tuple[tuple[int, ...], float], Path, str] | None = None
    try:
        entries = list(APK_DIR.glob("*.apk"))
    except OSError:
        return None
    for path in entries:
        parsed = _client_apk_version(path.name)
        if parsed is None:
            continue
        ver_str, ver_tuple = parsed
        try:
            mtime = path.stat().st_mtime
        except OSError:
            continue
        key = (ver_tuple, mtime)
        if best is None or key > best[0]:
            best = (key, path, ver_str)
    if best is None:
        return None
    _, path, ver_str = best
    return {"filename": path.name, "url": f"/apks/{path.name}", "version": ver_str}


def client_apk_info_payload() -> dict:
    """The CLIENT_APK_INFO message body (apk is None when none is available)."""
    return {"type": "CLIENT_APK_INFO", "apk": latest_client_apk()}


def build_client_apk_msg() -> str:
    return json.dumps(client_apk_info_payload())


def seed_bundled_client_apk() -> None:
    """Copy the wheel-bundled signed client APK into the writable APK_DIR.

    The wheel ships the client APK under ``styly_mdm/client/`` (read-only
    site-packages); copying it into APK_DIR makes it served and detected exactly
    like an operator upload. Idempotent: names already present are left untouched,
    so an operator's own upload of the same file is never clobbered.
    """
    if not BUNDLED_CLIENT_DIR.is_dir():
        return
    APK_DIR.mkdir(parents=True, exist_ok=True)
    for src in sorted(BUNDLED_CLIENT_DIR.glob("*.apk")):
        if CLIENT_APK_RE.match(src.name) is None:
            continue
        dest = APK_DIR / src.name
        if dest.exists():
            continue
        try:
            shutil.copy2(src, dest)
            log.info("Seeded bundled client APK: %s", src.name)
        except OSError:
            log.exception("Failed to seed bundled client APK %s", src.name)


def transfer_slots() -> asyncio.Semaphore:
    """The server-wide transfer-slot pool, created on first use in this event loop.

    Sized from MAX_CONCURRENT_TRANSFERS at creation. It is deliberately never resized
    afterwards: swapping in a larger semaphore would strand the coroutines already
    parked on the old one and briefly allow twice the cap. The CLI flag and the env
    var are both read before the loop starts, so the size is settled by then.
    """
    global _transfer_sem, _transfer_sem_loop
    loop = asyncio.get_running_loop()
    if _transfer_sem is None or _transfer_sem_loop is not loop:
        _transfer_sem = asyncio.Semaphore(max(1, MAX_CONCURRENT_TRANSFERS))
        _transfer_sem_loop = loop
    return _transfer_sem


def reset_transfer_slots() -> None:
    """Drop the pool so the next transfer_slots() call rebuilds it. Tests only."""
    global _transfer_sem, _transfer_sem_loop
    _transfer_sem = None
    _transfer_sem_loop = None


def release_transfer_slot(device_id: str, reason: str, task: str | None = None) -> bool:
    """Free a device's pending install transfer, if any.

    Resolving the pending future wakes the dispatcher coroutine parked on it so the
    next queued device is dispatched. Safe to call for a device that holds no slot
    (an older client's INSTALL_RESULT, an idle device disconnecting) and safe to call
    more than once for the same device and task (e.g. DOWNLOAD_COMPLETE followed by
    INSTALL_RESULT) — the second call is a no-op.

    The pending-transfers view contains Install only. Push owns exact typed keys
    and HTTP leases separately; a WebSocket disconnect must not release them.
    Pass None on disconnect to release any pending Install for this device.

    Returns True only when this call actually released a live slot, so callers can
    tell a real transfer→apply transition from a late message for a device whose
    transfer already timed out or finished.
    """
    if task not in (None, TASK_INSTALL):
        return False
    fut = pending_transfers.get((device_id, TASK_INSTALL))
    if fut is None or fut.done():
        return False
    fut.set_result(reason)
    return True


async def broadcast_install_state(
    device_ids: list[str],
    state: str,
    apk_filename: str = "",
    detail: str = "",
) -> None:
    """Tell admins where the named devices are in an install job.

    INSTALL_PROGRESS carries only aggregate counts, which the console cannot map
    back to rows; this per-device companion drives the INSTALL column so a device
    waiting for a transfer slot is not shown as if it were already installing.

    States: queued -> transferring -> installing -> (INSTALL_RESULT: success/fail),
    with fail also emitted here for devices that never reach a client at all
    (offline before their turn, failed dispatch, transfer timeout). A client
    *self*-update adds updating (announced by SELF_UPDATE_STARTING, spanning the
    device's kill-and-power-cycle window) with success/fail emitted here when the
    device re-registers or the update times out.
    """
    if not device_ids:
        return
    await forward_to_admins({
        "type": "INSTALL_DEVICE_STATE",
        "device_ids": device_ids,
        "state": state,
        "apk_filename": apk_filename,
        "detail": detail,
    })


async def _self_update_timeout(device_id: str, correlation_id: str) -> None:
    """Give up on a self-update whose device never re-registered.

    The client schedules a device power cycle before killing itself, so in every
    survivable outcome the device comes back with *some* version within a few
    minutes. A device still away after SELF_UPDATE_TIMEOUT is genuinely lost
    (powered off, boot loop, network gone): report a terminal result and let the
    row fall back to offline rather than showing "updating" forever.
    """
    # Cancellation (the device re-registered or the install failed) propagates:
    # swallowing it would make the task look "finished" instead of cancelled.
    await asyncio.sleep(SELF_UPDATE_TIMEOUT)
    entry = pending_self_updates.get(device_id)
    if (
        entry is None
        or entry.get("correlation_id") != correlation_id
        or entry.get("phase") != "updating"
    ):
        return
    del pending_self_updates[device_id]
    identity_handoff_untracked = entry.get("identity_kind") == "legacy"
    status = "untracked" if identity_handoff_untracked else "timeout"
    detail = (
        "legacy identity did not return; a successful replacement registers as a new device"
        if identity_handoff_untracked
        else f"device did not re-register within {int(SELF_UPDATE_TIMEOUT)}s"
    )
    log.warning("Self-update %s for %s (%s)", status, device_id, correlation_id)
    await forward_to_admins({
        "type": "SELF_UPDATE_RESULT",
        "device_id": device_id,
        "correlation_id": correlation_id,
        "status": status,
        "version_code": None,
        "target_version_code": entry["target_version_code"],
        "detail": detail,
    })
    await broadcast_install_state(
        [device_id],
        "untracked" if identity_handoff_untracked else "fail",
        entry["apk_filename"],
        detail,
    )
    await broadcast_device_list()


async def _self_update_verify_timeout(device_id: str, correlation_id: str) -> None:
    """Close out a self-update stuck awaiting its auto-verify answer.

    The device already re-registered (the update itself reported success), but never
    returned the VERIFY_APK_RESULT for the server-initiated check. Report the
    verification as errored and drop the entry rather than leaving it "verifying"
    forever. Cancelled the moment the answer or a disconnect arrives.
    """
    await asyncio.sleep(SELF_UPDATE_VERIFY_TIMEOUT)
    entry = pending_self_updates.get(device_id)
    if (
        entry is None
        or entry.get("correlation_id") != correlation_id
        or entry.get("phase") != "verifying"
    ):
        return
    del pending_self_updates[device_id]
    log.warning("Self-update verify timed out for %s (%s)", device_id, correlation_id)
    await forward_to_admins({
        "type": "SELF_UPDATE_VERIFIED",
        "device_id": device_id,
        "correlation_id": correlation_id,
        "status": "error",
        "detail": f"device did not answer the verify command within {int(SELF_UPDATE_VERIFY_TIMEOUT)}s",
    })


async def _resolve_pending_self_update(
    device_id: str, ws: web.WebSocketResponse, version_code: int | None,
) -> None:
    """Settle an in-flight self-update when its device re-registers.

    Success means the device came back running at least the target versionCode.
    On success, when reference hashes exist, the update is additionally closed
    out with an automatic EXECUTE_VERIFY_APK against the client's own package;
    the answering VERIFY_APK_RESULT is consumed by _consume_self_update_verify.
    """
    entry = pending_self_updates.get(device_id)
    if entry is None or entry.get("phase") != "updating":
        return
    timeout_task = entry.get("timeout_task")
    if timeout_task is not None:
        timeout_task.cancel()
    target = entry["target_version_code"]
    success = version_code is not None and version_code >= target
    if success:
        detail = f"re-registered with version_code {version_code}"
    elif version_code is None:
        detail = "client reported no version_code"
    else:
        detail = f"re-registered with version_code {version_code}, expected >= {target}"
    log.info("Self-update %s for %s: %s",
             "succeeded" if success else "failed", device_id, detail)
    await forward_to_admins({
        "type": "SELF_UPDATE_RESULT",
        "device_id": device_id,
        "correlation_id": entry["correlation_id"],
        "status": "success" if success else "fail",
        "version_code": version_code,
        "target_version_code": target,
        "detail": detail,
    })
    await broadcast_install_state(
        [device_id], "success" if success else "fail", entry["apk_filename"], detail,
    )
    if not success:
        del pending_self_updates[device_id]
        return
    if (entry.get("expected_full_sha256") and entry.get("package_name")
            and command_allowed(devices.get(device_id))):
        entry["phase"] = "verifying"
        entry["timeout_task"] = None
        try:
            await ws.send_str(json.dumps({
                "type": "EXECUTE_VERIFY_APK",
                "package_name": entry["package_name"],
            }))
        except Exception as e:
            del pending_self_updates[device_id]
            await forward_to_admins({
                "type": "SELF_UPDATE_VERIFIED",
                "device_id": device_id,
                "correlation_id": entry["correlation_id"],
                "status": "error",
                "detail": f"could not send the verify command: {e}",
            })
        else:
            # Only once the command is on the wire: bound the wait for its answer so
            # a silent client cannot pin the entry in the "verifying" phase forever.
            entry["timeout_task"] = asyncio.create_task(
                _self_update_verify_timeout(device_id, entry["correlation_id"])
            )
    else:
        del pending_self_updates[device_id]
        await forward_to_admins({
            "type": "SELF_UPDATE_VERIFIED",
            "device_id": device_id,
            "correlation_id": entry["correlation_id"],
            "status": "skipped",
            "detail": ("legacy identity only supports APK installation/update"
                       if entry.get("identity_kind") == "legacy"
                       else "no reference hashes for the installed APK"),
        })


async def _consume_self_update_verify(device_id: str, data: dict) -> bool:
    """Absorb the VERIFY_APK_RESULT that answers a self-update auto-verify.

    Returns True when the message was consumed. It must NOT be forwarded raw:
    the console classifies a VERIFY_APK_RESULT against the reference the admin
    picked in the browser, and for this server-initiated check there is none —
    the row would flip to "✗ error (no local reference)". The comparison happens
    here instead, and only the outcome goes to admins.
    """
    entry = pending_self_updates.get(device_id)
    if entry is None or entry.get("phase") != "verifying":
        return False
    if data.get("package_name") != entry.get("package_name"):
        return False
    timeout_task = entry.get("timeout_task")
    if timeout_task is not None:
        timeout_task.cancel()
    del pending_self_updates[device_id]
    expected = entry.get("expected_full_sha256") or ""
    got = data.get("full_sha256")
    if not data.get("found"):
        status, detail = "error", "package not found after the update"
    elif not isinstance(got, str) or not got:
        status, detail = "error", "device reported no full_sha256"
    elif got.lower() == expected.lower():
        status = "verified"
        detail = f"installed APK matches the dispatched file (full_sha256 {expected[:12]}…)"
    else:
        status = "mismatch"
        detail = (
            f"installed full_sha256 {got[:12]}… does not match "
            f"dispatched {expected[:12]}…"
        )
    log.info("Self-update verification for %s: %s (%s)", device_id, status, detail)
    await forward_to_admins({
        "type": "SELF_UPDATE_VERIFIED",
        "device_id": device_id,
        "correlation_id": entry["correlation_id"],
        "status": status,
        "detail": detail,
    })
    return True


def _clear_pending_self_update_on_install_result(device_id: str) -> None:
    """Drop a pending self-update when its device reports INSTALL_RESULT.

    A *successful* self-update never produces one — the process is killed before
    the callback can fire — so an INSTALL_RESULT while phase is "updating" means
    the install failed on-device after SELF_UPDATE_STARTING was sent (e.g. the
    installer returned an error and the client cancelled its power cycle). The
    forwarded INSTALL_RESULT is the console's terminal state; the pending entry
    must not linger and fire a spurious timeout.
    """
    entry = pending_self_updates.get(device_id)
    if entry is None or entry.get("phase") != "updating":
        return
    timeout_task = entry.get("timeout_task")
    if timeout_task is not None:
        timeout_task.cancel()
    del pending_self_updates[device_id]
    log.info("Self-update cancelled by INSTALL_RESULT from %s", device_id)


async def _retire_timeout(device_id: str, correlation_id: str) -> None:
    """Settle a retire whose device stayed away — for a retire, silence is success.

    A removed client can send nothing, so the terminal signal is the absence of a
    re-registration for RETIRE_TIMEOUT after the announcement. The one failure
    mode a silent wait would misread — an uninstall that never ran at all, leaving
    the client alive and connected — is caught by checking the live connection at
    the deadline.
    """
    # Cancellation (the device re-registered, reported failure, or was forgotten)
    # propagates: swallowing it would make the task look "finished".
    await asyncio.sleep(RETIRE_TIMEOUT)
    entry = pending_retires.get(device_id)
    if entry is None or entry.get("correlation_id") != correlation_id:
        return
    del pending_retires[device_id]
    if device_id in devices:
        log.warning("Retire failed for %s: still connected (%s)", device_id, correlation_id)
        await forward_to_admins({
            "type": "RETIRE_RESULT",
            "device_id": device_id,
            "correlation_id": correlation_id,
            "status": "fail",
            "detail": (
                f"still connected {int(RETIRE_TIMEOUT)}s after announcing; "
                "the uninstall apparently never ran"
            ),
        })
        await broadcast_device_list()
        return
    # Tolerate a record forgotten mid-retire: the retire still happened, there is
    # just nothing left to flag.
    rec = device_registry.get(device_id)
    if rec is not None:
        rec["retired"] = True
        save_registry()
    log.info("Device retired: %s (%s)", device_id, correlation_id)
    await forward_to_admins({
        "type": "RETIRE_RESULT",
        "device_id": device_id,
        "correlation_id": correlation_id,
        "status": "success",
        "detail": f"no re-registration within {int(RETIRE_TIMEOUT)}s of the announcement",
    })
    await broadcast_device_list()


async def _resolve_pending_retire(device_id: str) -> None:
    """Fail an in-flight retire when its device re-registers.

    The inverse of _resolve_pending_self_update: a retiring device reporting for
    duty means the uninstall did not stick (ToBService refused it, or the process
    was merely killed and the keep-alive restarted it).
    """
    entry = pending_retires.pop(device_id, None)
    if entry is None:
        return
    timeout_task = entry.get("timeout_task")
    if timeout_task is not None:
        timeout_task.cancel()
    log.warning("Retire failed for %s: device re-registered", device_id)
    await forward_to_admins({
        "type": "RETIRE_RESULT",
        "device_id": device_id,
        "correlation_id": entry["correlation_id"],
        "status": "fail",
        "detail": "device re-registered; the uninstall did not complete",
    })


def resolve_target_ids(target_devices: list[str], *, allow_legacy: bool = False) -> list[str]:
    """Return ready, permitted owners matching a target list or wildcard."""
    targets = list(devices) if not target_devices or target_devices == ["*"] else target_devices
    return [d for d in targets if command_allowed(devices.get(d), "EXECUTE_INSTALL" if allow_legacy else None)]


def _provisional_entry_for_id(connection_id: str, command: str) -> tuple[web.WebSocketResponse, dict] | None:
    for ws, entry in provisional_connections.items():
        if entry.get("connection_id") == connection_id and command_allowed(entry, command):
            return ws, entry
    return None


def _parse_target_connections(data: dict) -> tuple[list[str] | None, str | None]:
    """Validate the dedicated provisional-connection target field without fallback."""
    if "target_connections" not in data:
        return None, None
    if "target_devices" in data:
        return None, "target_connections cannot be combined with target_devices"
    raw = data.get("target_connections")
    if not isinstance(raw, list) or not raw:
        return None, "target_connections must be a non-empty array"
    if any(not isinstance(value, str) or not value for value in raw):
        return None, "target_connections must contain non-empty connection IDs"
    if "*" in raw:
        return None, "target_connections does not support wildcards"
    if len(set(raw)) != len(raw):
        return None, "target_connections must not contain duplicates"
    return raw, None


def sanitize_apk_filename(filename: str | None) -> str | None:
    """Return a filesystem-safe APK filename, or None if invalid."""
    if not filename:
        return None
    name = Path(filename).name.strip()
    if not name.lower().endswith(".apk"):
        return None
    safe_name = re.sub(r"[^A-Za-z0-9._-]", "_", name)
    if safe_name in {"", ".apk"}:
        return None
    return safe_name


def _compute_apk_hashes(path: Path) -> dict:
    """Blocking hash pass over an APK file; run in an executor."""
    return {
        "full_sha256": file_sha256(str(path)),
        "cd_sha256": apk_cd_digest(str(path))[1],
    }


async def apk_hashes_for(apk_filename: str) -> dict | None:
    """Reference hashes for an uploaded APK, or None when it cannot be hashed.

    None covers: an invalid/traversal filename, a file that is not in APK_DIR
    (e.g. the admin pointed apk_url somewhere else), or a file that fails to
    parse as a ZIP. EXECUTE_INSTALL then simply omits the hash fields — a normal
    install proceeds unverified as before, while a client refuses a *self*-update
    without them (a bad self-update bricks the client, so it never installs
    unverified bytes over itself).
    """
    safe = sanitize_apk_filename(apk_filename)
    if safe is None:
        return None
    path = APK_DIR / safe
    try:
        st = path.stat()
    except OSError:
        return None
    key = (str(path), st.st_size, st.st_mtime_ns)
    cached = _apk_hash_cache.get(key)
    if cached is not None:
        return cached
    loop = asyncio.get_running_loop()
    try:
        hashes = await loop.run_in_executor(None, _compute_apk_hashes, path)
    except (OSError, ValueError) as e:
        log.warning("Could not hash %s for install verification: %s", safe, e)
        return None
    if len(_apk_hash_cache) >= 16:
        _apk_hash_cache.clear()
    _apk_hash_cache[key] = hashes
    return hashes


def unique_apk_path(filename: str) -> Path:
    """Build a unique destination path in APK_DIR for an uploaded APK."""
    destination = APK_DIR / filename
    if not destination.exists():
        return destination

    stem = destination.stem
    suffix = destination.suffix
    timestamp = time.strftime("%Y%m%d-%H%M%S")
    candidate = APK_DIR / f"{stem}-{timestamp}{suffix}"
    counter = 2
    while candidate.exists():
        candidate = APK_DIR / f"{stem}-{timestamp}-{counter}{suffix}"
        counter += 1
    return candidate


# ---------------------------------------------------------------------------
# Push job upload helpers
# ---------------------------------------------------------------------------
def sanitize_relpath(raw: str | None) -> str | None:
    """Return a safe forward-slash relative path for a bundle entry, or None if invalid.

    Rejects absolute paths, parent traversal (``..``) and NUL; drops empty/``.`` segments and
    normalizes backslashes. Used to reconstruct an uploaded folder tree under a temp root
    without any entry escaping it.
    """
    if not raw:
        return None
    text = raw.replace("\\", "/")
    if "\x00" in text:
        return None
    parts: list[str] = []
    for seg in text.split("/"):
        seg = seg.strip()
        if seg in ("", "."):
            continue
        if seg == "..":
            return None
        parts.append(seg)
    if not parts:
        return None
    return "/".join(parts)


def strip_common_root(relpaths: list[str]) -> tuple[str | None, list[str]]:
    """If every entry is nested under one shared top-level directory, return
    ``(root_name, paths_without_root)``; otherwise ``(None, relpaths)``.

    A folder pick (``webkitdirectory``) yields paths all prefixed with the picked
    folder's name (``myfolder/a.txt``, ``myfolder/sub/b.txt``). The destination should
    mirror that folder's *contents* (``a.txt``, ``sub/b.txt``) — "identical to the pushed
    folder" — so the shared root is stripped from the archived paths and reused as the
    bundle name. Single-file or multi-file picks (a bare filename among the entries) have
    no shared directory root and are returned unchanged.
    """
    if not relpaths or any("/" not in p for p in relpaths):
        return None, relpaths
    roots = {p.split("/", 1)[0] for p in relpaths}
    if len(roots) != 1:
        return None, relpaths
    root = next(iter(roots))
    return root, [p.split("/", 1)[1] for p in relpaths]


def zip_tree(root: Path, dest_zip: Path) -> None:
    """Zip every file under ``root`` into ``dest_zip`` using forward-slash relative names."""
    with zipfile.ZipFile(dest_zip, "w", zipfile.ZIP_DEFLATED) as zf:
        for path in sorted(root.rglob("*")):
            if path.is_file():
                zf.write(path, path.relative_to(root).as_posix())
    _mark_zip64_directory_offset(dest_zip)


def _mark_zip64_directory_offset(path: Path) -> None:
    """Signal ZIP64 to Android before the generated work file is hashed and published.

    Python can write ZIP64 end records while leaving the classic directory offset
    below 4 GiB. Android's ZipFile detects ZIP64 only when a classic field is a
    sentinel and otherwise mistakes the ZIP64 records for the directory.
    zip_tree creates single-disk archives without comments.
    """
    with path.open("r+b") as archive:
        size = archive.seek(0, os.SEEK_END)
        if size < 22:
            raise ValueError("Generated ZIP is missing its end record")
        eocd_pos = size - 22
        archive.seek(eocd_pos)
        signature, disk, directory_disk, disk_entries, entries, directory_size, directory_offset, comment_size = (
            struct.unpack("<4s4H2IH", archive.read(22))
        )
        if signature != b"PK\x05\x06" or disk or directory_disk or comment_size:
            raise ValueError("Generated ZIP has an invalid end record")
        if (directory_offset != 0xffffffff and directory_size != 0xffffffff
                and directory_offset + directory_size == eocd_pos):
            return  # Ordinary ZIP; no ZIP64 records precede the end record.
        if (directory_offset == 0xffffffff or directory_size == 0xffffffff
                or disk_entries == 0xffff or entries == 0xffff):
            return  # An existing sentinel already directs Android to ZIP64.

        zip64_pos = directory_offset + directory_size
        locator_pos = eocd_pos - 20
        if zip64_pos + 56 > locator_pos:
            raise ValueError("Generated ZIP has an invalid ZIP64 directory")
        archive.seek(zip64_pos)
        record = struct.unpack("<4sQ2H2I4Q", archive.read(56))
        archive.seek(locator_pos)
        locator = struct.unpack("<4sIQI", archive.read(20))
        if (record[0] != b"PK\x06\x06" or record[1] < 44
                or zip64_pos + 12 + record[1] != locator_pos
                or record[4:8] != (0, 0, disk_entries, entries)
                or record[8:10] != (directory_size, directory_offset)
                or locator != (b"PK\x06\x07", 0, zip64_pos, 1)):
            raise ValueError("Generated ZIP has invalid ZIP64 end records")
        archive.seek(eocd_pos + 16)
        archive.write(b"\xff\xff\xff\xff")


# ---------------------------------------------------------------------------
# Group settings API and policy publication
# ---------------------------------------------------------------------------

PACKAGE_REQUEST_MAX_BYTES = 256 * 1024
CONFIGURATION_SEND_TIMEOUT = 5.0
_CONFIGURATION_PUBLICATIONS = web.AppKey("configuration_publications", set)
_LBE_MAP_TOKEN_KEY = secrets.token_bytes(32)
LBE_MAP_TOKEN_TTL_SECONDS = 24 * 60 * 60
LBE_MAP_TOKEN_REFRESH_WINDOW_SECONDS = 10 * 60
LBE_MAP_TRANSFER_QUEUE_TIMEOUT_SECONDS = 15.0


@dataclass
class _ConfigurationDelivery:
    pending: bool = True
    task: asyncio.Task[None] = field(init=False)


_configuration_deliveries: dict[web.WebSocketResponse, _ConfigurationDelivery] = {}


_ADMIN_HOSTS = web.AppKey("admin_hosts", frozenset)
_LOGGED_REJECTED_HOSTS = web.AppKey("logged_rejected_hosts", set)
# Bound the hosts remembered for logging, since clients choose the Host header.
_MAX_LOGGED_REJECTED_HOSTS = 32
_HOST_AUTHORITY = re.compile(r"(\[[0-9a-fA-F:.]+\]|[a-zA-Z0-9.-]+)(?::([0-9]{1,5}))?")
_DNS_LABEL = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")


def _configured_admin_hosts() -> frozenset[str]:
    hosts = {"localhost", *get_local_ip_addresses()}
    for value in os.environ.get("MDM_ADMIN_HOSTS", "").split(","):
        value = value.strip()
        if not value:
            continue
        name = value.lower().removesuffix(".")
        if len(name) > 253 or not all(_DNS_LABEL.fullmatch(label) for label in name.split(".")):
            raise ValueError("MDM_ADMIN_HOSTS must contain comma-separated DNS names without ports")
        hosts.add(name)
    return frozenset(hosts)


def _admin_host_allowed(request: web.Request) -> bool:
    values = request.headers.getall("Host", ())
    # An absolute request target can supply aiohttp's effective host.
    if len(values) != 1 or request.host != values[0]:
        return False
    authority = _HOST_AUTHORITY.fullmatch(values[0])
    if authority is None:
        return False
    host, port = authority.groups()
    if port is not None and not 1 <= int(port) <= 65535:
        return False
    bracketed = host.startswith("[")
    host = host[1:-1] if bracketed else host.lower().removesuffix(".")
    if not bracketed and host in request.app[_ADMIN_HOSTS]:
        return True
    try:
        address = ip_address(host)
    except ValueError:
        return False
    if bracketed != (address.version == 6):
        return False
    if address.is_loopback or str(address) in request.app[_ADMIN_HOSTS]:
        return True
    # A newly assigned address or a secondary interface may be absent from the startup list.
    local = request.transport.get_extra_info("sockname") if request.transport is not None else None
    return isinstance(local, tuple) and bool(local) and local[0] == str(address)


def _log_rejected_admin_host(request: web.Request) -> None:
    host = request.headers.get("Host", "")[:255]
    logged = request.app[_LOGGED_REJECTED_HOSTS]
    if host in logged or len(logged) >= _MAX_LOGGED_REJECTED_HOSTS:
        return
    logged.add(host)
    log.warning("Rejected a management request for Host %r. To open the admin console at this address, "
                "add its host name to MDM_ADMIN_HOSTS and restart the server.", host)


@web.middleware
async def _guard_management_request(request: web.Request, handler) -> web.StreamResponse:
    admin_api = request.path.startswith("/api/") and request.match_info.route.name != "device_lbe_download"
    browser_device_socket = request.path == "/ws/device" and "Origin" in request.headers
    if admin_api or request.path == "/ws/admin" or browser_device_socket:
        if not _admin_host_allowed(request):
            _log_rejected_admin_host(request)
            return web.json_response({"error": "Invalid request Host"}, status=403)
        origins = request.headers.getall("Origin", ())
        if origins and origins != [f"{request.scheme}://{request.host}"]:
            return web.json_response({"error": "Invalid request origin"}, status=403)
    return await handler(request)


def _lbe_map_store() -> LbeMapStore:
    return LbeMapStore(DATA_DIR / "lbe-maps")


async def lbe_maps_handler(request: web.Request) -> web.Response:
    try:
        if request.method in ("GET", "HEAD"):
            payload = {"maps": await asyncio.to_thread(lambda: _lbe_map_store().list_maps())}
        else:
            payload = {"map": await _lbe_map_store().save_upload(request)}
        return web.json_response(payload, headers={"Cache-Control": "no-store"})
    except (PackageError, LbeMapError) as exc:
        return web.json_response({"error": str(exc)}, status=exc.status)
    except OSError as exc:
        log.error("Could not access LBE map storage", exc_info=exc)
        return web.json_response({"error": "Could not access the map library"}, status=500)


async def _expire_startup_map_staging(store: LbeMapStore, candidates: tuple[Path, ...]) -> None:
    await asyncio.sleep(LBE_MAP_STAGING_MAX_AGE_SECONDS)
    try:
        removed = await asyncio.to_thread(store.remove_stale_staging, candidates)
        if removed:
            log.info("Removed %d abandoned LBE map upload(s)", removed)
    except (LbeMapError, OSError):
        log.warning("Could not clean up abandoned LBE map uploads", exc_info=True)


async def _map_staging_cleanup(_app: web.Application):
    cleanup_task = None
    try:
        store = _lbe_map_store()
        # mkdir(mode=...) does not restrict a pre-existing library root.
        if os.name == "posix" and store.root.stat().st_mode & 0o777 != 0o700:
            store.root.chmod(0o700)
        candidates = await asyncio.to_thread(store.staging_directories)
        removed = await asyncio.to_thread(store.remove_stale_staging, candidates)
        if removed:
            log.info("Removed %d abandoned LBE map upload(s)", removed)
        pending = tuple(candidate for candidate in candidates if candidate.is_dir())
        if pending:
            cleanup_task = asyncio.create_task(_expire_startup_map_staging(store, pending))
    except (LbeMapError, OSError):
        log.warning("Could not prepare LBE map upload cleanup", exc_info=True)

    try:
        yield
    finally:
        if cleanup_task is not None:
            cleanup_task.cancel()
            await asyncio.gather(cleanup_task, return_exceptions=True)


def _lbe_map_token(device_id: str, revision: str, digest: str, expires_at: int) -> str:
    scope = json.dumps(
        [device_id, revision, digest, expires_at], separators=(",", ":"),
    ).encode("utf-8")
    signature = hmac.new(_LBE_MAP_TOKEN_KEY, scope, hashlib.sha256).hexdigest()
    return f"{expires_at}.{signature}"


def _valid_lbe_map_token(token: str, device_id: str, revision: str, digest: str) -> bool:
    try:
        expiry_text, _signature = token.split(".", 1)
        expires_at = int(expiry_text)
    except (AttributeError, ValueError):
        return False
    if str(expires_at) != expiry_text or expires_at <= int(time.time()):
        return False
    expected = _lbe_map_token(device_id, revision, digest, expires_at)
    try:
        token_bytes = token.encode("ascii")
    except UnicodeEncodeError:
        return False
    return hmac.compare_digest(token_bytes, expected.encode("ascii"))


def _authorized_lbe_map_reference(request: web.Request) -> dict[str, Any]:
    device_id = request.query.get("device_id", "")
    revision = request.query.get("revision", "")
    digest = request.match_info["sha256"]
    token = request.headers.get("Authorization", "")
    if not token.startswith("Bearer ") or not _valid_lbe_map_token(
            token[len("Bearer "):], device_id, revision, digest):
        raise web.HTTPForbidden()
    policy = _desired_configuration(device_id)
    reference = policy["settings"].get("lbeMap")
    if revision != policy["revision"] or reference is None or digest != reference["sha256"]:
        raise web.HTTPForbidden()

    return reference


def _lbe_map_download_path(reference: dict[str, Any]) -> Path:
    path = _lbe_map_store().path_for(reference)
    if path is None:
        raise web.HTTPNotFound()
    return path


async def lbe_map_download_handler(request: web.Request) -> web.StreamResponse:
    reference = _authorized_lbe_map_reference(request)
    slots = transfer_slots()
    try:
        await asyncio.wait_for(
            slots.acquire(), timeout=LBE_MAP_TRANSFER_QUEUE_TIMEOUT_SECONDS,
        )
    except asyncio.TimeoutError:
        return web.Response(
            status=503,
            headers={
                "Cache-Control": "private, no-store",
                "X-MDM-Transfer-Status": "queued",
                "Retry-After": "1",
            },
        )
    try:
        # A device can be unassigned or receive new credentials while queued.
        reference = _authorized_lbe_map_reference(request)
        path = _lbe_map_download_path(reference)
        return await stream_file(
            request,
            path,
            reference["size"],
            reference["sha256"],
            cache_control="private, no-store",
            write_timeout_seconds=TRANSFER_IDLE_SECONDS,
        )
    finally:
        slots.release()


async def _small_json_body(request: web.Request) -> dict:
    if (request.content_length is not None
            and request.content_length > PACKAGE_REQUEST_MAX_BYTES):
        raise PackageError("Request body is too large", 413)
    body = bytearray()
    async for chunk in request.content.iter_chunked(8192):
        body.extend(chunk)
        if len(body) > PACKAGE_REQUEST_MAX_BYTES:
            raise PackageError("Request body is too large", 413)
    try:
        parsed = json.loads(body.decode("utf-8"))
    except (ValueError, RecursionError):
        raise PackageError("Request body must be a JSON object") from None
    if not isinstance(parsed, dict):
        raise PackageError("Request body must be a JSON object")
    return parsed


def _group_assignment_name(request: web.Request) -> str:
    names = request.query.getall("name", [])
    if len(names) != 1:
        raise PackageError("Exactly one group name is required")
    name = names[0]
    if not name or name != _group_name(name):
        raise PackageError("Invalid group name")
    return name


def _require_packages() -> dict[str, dict]:
    packages = _configuration.packages
    if packages is None:
        raise PackageError("Saved configuration packages are unavailable", 503)
    return packages


def _find_package(package_id: str) -> dict:
    packages = _require_packages()
    if package_id not in packages:
        raise PackageError("Configuration package does not exist", 404)
    return packages[package_id]


def _save_package(package_id: str, profile: dict | None) -> None:
    packages = _require_packages().copy()
    if profile is None:
        del packages[package_id]
    else:
        packages[package_id] = profile
    if not _commit_configuration(replace(_configuration, packages=packages)):
        raise PackageError("Configuration package could not be saved", 500)


def _package_impact(package_id: str, profile: dict) -> tuple[dict, list[str]]:
    membership = {
        name: sorted(group.members)
        for name, group in sorted(_configuration.groups.items()) if group.package_id == package_id
    }
    revision = profile["published_revision"]
    token = hashlib.sha256(json.dumps([package_id, revision, membership]).encode("utf-8")).hexdigest()
    devices = sorted({device_id for members in membership.values() for device_id in members})
    return {"groups": len(membership), "devices": len(devices), "token": token}, devices


def _updated_package(profile: dict, body: dict) -> dict:
    configuration_packages.check_expected_revision(body, profile["edit_revision"])
    name = configuration_packages.validate_name(body.get("name", profile["name"]))
    settings = configuration_packages.validate_settings(
        body.get("settings"), require_lbe_safety_zone=True,
    )
    reference = configuration_packages.managed_settings(settings).get("lbeMap")
    if reference is not None and _lbe_map_store().path_for(reference) is None:
        raise PackageError("The selected LBE map is unavailable. Upload or select it again.", 409, "map_unavailable")
    return {**profile, "name": name, "settings": settings, "edit_revision": str(uuid.uuid4())}


def _published_configuration(package_id: str, profile: dict) -> _ConfigurationRegistry:
    published = {
        **profile,
        "published_revision": str(uuid.uuid4()),
        "deployed_at_ms": time.time_ns() // 1_000_000,
    }
    groups = {
        name: replace(group, deployment_revision=None, deployment_at_ms=None) if group.package_id == package_id else group
        for name, group in _configuration.groups.items()
    }
    return replace(_configuration, groups=groups, packages={**_require_packages(), package_id: published})


def _check_deployment_impact(body: dict, token: str) -> None:
    expected = body.get("expected_impact")
    if not isinstance(expected, str) or not expected:
        raise PackageError("expected_impact is required")
    if expected != token:
        raise PackageError("Deployment targets changed. Review the updated targets before deploying.", 409, "deployment_targets_changed")


def _lbe_deployment_details(settings: dict) -> dict:
    details = {}
    if "lbeMode" in settings:
        reference = settings.get("lbeMap")
        details.update({"lbe_mode": settings["lbeMode"],
                        "lbe_map_name": reference["name"] if reference else None})
    if "temporaryPlayBoundary" in settings:
        details["temporary_play_boundary"] = True
    return details


def _editor_package(package_id: str, profile: dict) -> dict:
    impact, _ = _package_impact(package_id, profile)
    return configuration_packages.editor_profile(package_id, profile, impact)


async def package_catalog_handler(request: web.Request) -> web.Response:
    try:
        _require_packages()
        return web.json_response({"packages": _public_packages(), "sections": configuration_packages.SECTIONS})
    except PackageError as exc:
        return web.json_response(exc.payload(), status=exc.status)


async def package_create_handler(request: web.Request) -> web.Response:
    try:
        body = await _small_json_body(request)
        profile = {
            "name": configuration_packages.validate_name(body.get("name")),
            "settings": {},
            "edit_revision": None,
            "published_revision": None,
            "deployed_at_ms": None,
        }
        if "source_id" in request.match_info:
            source = _find_package(request.match_info["source_id"])
            configuration_packages.check_expected_revision(body, source["edit_revision"])
            profile["settings"] = copy.deepcopy(source["settings"])
            profile["edit_revision"] = str(uuid.uuid4())
        package_id = str(uuid.uuid4())
        _save_package(package_id, profile)
        response = _editor_package(package_id, profile)
        await broadcast_group_list()
        return web.json_response(response, headers={"Cache-Control": "no-store"})
    except PackageError as exc:
        return web.json_response(exc.payload(), status=exc.status)


async def package_handler(request: web.Request) -> web.Response:
    try:
        package_id = request.match_info["package_id"]
        if request.method in ("GET", "HEAD"):
            return web.json_response(_editor_package(package_id, _find_package(package_id)),
                                     headers={"Cache-Control": "no-store"})

        body = await _small_json_body(request)
        profile = _find_package(package_id)
        configuration_packages.check_expected_revision(body, profile["edit_revision"])
        if request.method == "PATCH":
            if body.keys() - {"name", "expected_revision"}:
                raise PackageError("Package rename accepts only name and expected_revision")
            name = configuration_packages.validate_name(body.get("name"))
            if name != profile["name"]:
                profile = {**profile, "name": name, "edit_revision": str(uuid.uuid4())}
                _save_package(package_id, profile)
                await broadcast_group_list()
            return web.json_response(_editor_package(package_id, profile), headers={"Cache-Control": "no-store"})

        if any(group.package_id == package_id for group in _configuration.groups.values()):
            raise PackageError("Configuration package is assigned to a group", 409, "package_assigned")
        _save_package(package_id, None)
        await broadcast_group_list()
        return web.json_response({"deleted": True})
    except PackageError as exc:
        return web.json_response(exc.payload(), status=exc.status)


async def package_save_and_deploy_handler(request: web.Request) -> web.Response:
    try:
        body = await _small_json_body(request)
        package_id = request.match_info["package_id"]
        profile = _find_package(package_id)
        impact, devices = _package_impact(package_id, profile)
        _check_deployment_impact(body, impact["token"])
        updated = _published_configuration(package_id, _updated_package(profile, body))
        if not _commit_configuration(updated):
            raise PackageError("Configuration package could not be saved", 500)
        _schedule_configuration_publication(request.app, devices)
        return web.json_response(_editor_package(package_id, _find_package(package_id)),
                                 headers={"Cache-Control": "no-store"})
    except PackageError as exc:
        return web.json_response(exc.payload(), status=exc.status)


async def group_package_deploy_handler(request: web.Request) -> web.Response:
    try:
        body = None
        if request.method == "POST":
            body = await _small_json_body(request)
        name = _group_assignment_name(request)
        group = _configuration.groups.get(name)
        if group is None:
            raise PackageError("Group does not exist", 404)
        ids = request.query.getall("package_id", [])
        if len(ids) != 1 or (ids[0] and normalize_revision(ids[0]) is None):
            raise PackageError("Exactly one package_id is required, a canonical UUID or empty for No managed settings")
        package_id = ids[0] or None
        _require_packages()
        profile = _find_package(package_id) if package_id is not None else None
        package_name = profile["name"] if profile is not None else "No managed settings"
        lbe_safety_zone_conflict = bool(
            profile is not None
            and configuration_packages.lbe_safety_zone_conflict(profile["settings"])
        )
        published_revision = profile["published_revision"] if profile is not None else None
        if profile is not None and published_revision is None:
            raise PackageError("Edit this package and select Save & deploy to deploy it first.", 409)
        if lbe_safety_zone_conflict:
            raise PackageError(
                configuration_packages.LBE_SAFETY_ZONE_REQUIRED_MESSAGE,
                409,
                "lbe_safety_zone_required",
            )
        use_current = published_revision is not None and group.package_id != package_id
        if profile is None or use_current:
            devices = sorted(group.members)
            impact = {"groups": 1, "devices": len(devices)}
            target = [published_revision, devices]
        else:
            # Redeploying the group's current package republishes its saved settings
            # as a new revision to every group that uses it.
            impact, devices = _package_impact(package_id, profile)
            target = [profile["edit_revision"], impact["token"]]
        # Bind the preview to the current assignment, settings revision, and device set.
        current_profile = _published_group_profile(group)
        current_revision = group.effective_revision(current_profile) if current_profile is not None else None
        scope = [name, group.package_id, group.deployment_revision, current_revision,
                 package_id, package_name, use_current, target]
        token = hashlib.sha256(json.dumps(scope).encode()).hexdigest()
        if body is None:
            return web.json_response({
                "name": package_name, "use_current": use_current, "clear": profile is None,
                "wifi_mode": (_wifi_mode(configuration_packages.published_settings(current_profile))
                              if current_profile is not None else None),
                "impact": {**impact, "token": token},
                **_lbe_deployment_details(configuration_packages.published_settings(profile) if profile else {}),
            })
        _check_deployment_impact(body, token)
        if profile is not None:
            reference = configuration_packages.published_settings(profile).get("lbeMap")
            if reference is not None and _lbe_map_store().path_for(reference) is None:
                raise PackageError("The selected LBE map is unavailable. Upload or select it again.", 409, "map_unavailable")
        if profile is not None and not use_current:
            updated = _published_configuration(package_id, profile)
        else:
            # A scoped deployment uses the published settings with a fresh revision for this group.
            revision = str(uuid.uuid4()) if use_current else None
            deployed_at = time.time_ns() // 1_000_000 if use_current else None
            assignment = replace(group, package_id=package_id, deployment_revision=revision, deployment_at_ms=deployed_at)
            updated = replace(_configuration, groups={**_configuration.groups, name: assignment})
        if not _commit_configuration(updated):
            raise PackageError("Group deployment could not be saved", 500)
        _schedule_configuration_publication(request.app, devices)
        return web.Response(text=build_group_list_msg(), content_type="application/json")
    except PackageError as exc:
        return web.json_response(exc.payload(), status=exc.status)


async def package_retry_handler(request: web.Request) -> web.Response:
    try:
        body = await _small_json_body(request)
        device_id = body.get("device_id")
        package_id = body.get("package_id")
        revision = body.get("revision")
        if not isinstance(device_id, str) or not CANONICAL_DEVICE_ID_RE.fullmatch(device_id):
            raise PackageError("device_id must be a canonical device ID")
        if normalize_revision(package_id) is None or normalize_revision(revision) is None:
            raise PackageError("package_id and revision must be canonical UUIDs")
        entry = devices.get(device_id)
        if entry is None or not await _send_configuration(device_id, entry, retry=(package_id, revision)):
            raise PackageError("The device or published package is no longer available for retry", 409)
        return web.json_response({"sent": True})
    except PackageError as exc:
        return web.json_response(exc.payload(), status=exc.status)


def _supports_configuration(entry: dict) -> bool:
    return (entry.get("identity_kind") == "canonical"
            and configuration_packages.CAPABILITY in entry.get("capabilities", ()))


def _reported_device_state(data: dict, entry: dict) -> dict:
    if entry.get("identity_kind") != "canonical":
        return {}
    validators = {"wifi_state": public_wifi_state, "current_wifi": public_current_wifi}
    if _supports_configuration(entry):
        validators["configuration_state"] = configuration_packages.public_configuration_state
    reports = {}
    for field, validate in validators.items():
        if field in data:
            raw = data[field]
            clean = validate(raw)
            # An explicit null clears telemetry. Older clients can omit the field.
            if raw is None or clean is not None:
                reports[field] = clean
    return reports


def _update_device_reports(device_id: str, reports: dict) -> None:
    entry = devices[device_id]
    record = device_registry[device_id]
    if "current_wifi" in reports:
        current_wifi = reports.pop("current_wifi")
        if current_wifi != entry.get("current_wifi"):
            entry["current_wifi"] = current_wifi
            _schedule_device_list_broadcast()
    if any(value != entry.get(key) or value != record.get(key) for key, value in reports.items()):
        entry.update(reports)
        record.update(reports)
        _record_telemetry()


def _wifi_mode(settings: dict) -> str | None:
    wifi = settings.get("wifi")
    if not isinstance(wifi, dict):
        return None
    return "android_selection" if wifi.get("prioritize_networks") is False else "priority"


def _desired_configuration(device_id: str, *, include_summary: bool = False, include_settings: bool = True) -> dict:
    group_name = None
    package_id = None
    revision = None
    published = None
    deployed_at = None
    for name, group in _configuration.groups.items():
        if device_id in group.members:
            group_name = name
            published = _published_group_profile(group)
            if published is not None:
                package_id = group.package_id
                revision = group.effective_revision(published)
                deployed_at = (group.deployment_at_ms if group.deployment_revision is not None
                               else published.get("deployed_at_ms"))
            break
    policy = {
        "package_id": package_id,
        "revision": revision,
        "settings": (configuration_packages.published_settings(published)
                     if published is not None and include_settings else {}),
    }
    if include_summary:
        policy["group_name"] = group_name
        policy["deployed_at_ms"] = deployed_at
    return policy


def _configuration_connection_ready(device_id: str, entry: dict) -> bool:
    return (_configuration.packages is not None and devices.get(device_id) is entry
            and entry.get("status") == "online" and entry.get("registration_ready") is True
            and not entry["ws"].closed)


def _lbe_map_credential_needs_refresh(device_id: str, entry: dict, now: int | None = None) -> bool:
    expires_at = entry.get("lbe_map_token_expires_at")
    if (not isinstance(expires_at, int)
            or entry.get("identity_kind") != "canonical"
            or configuration_packages.LBE_MAP_CAPABILITY not in entry.get("capabilities", ())
            or not _configuration_connection_ready(device_id, entry)):
        return False
    current_time = int(time.time()) if now is None else now
    return expires_at <= current_time + LBE_MAP_TOKEN_REFRESH_WINDOW_SECONDS


async def _send_configuration(
    device_id: str, entry: dict, *, retry: tuple[str, str] | None = None,
    delivery: _ConfigurationDelivery | None = None,
) -> bool:
    """Send one current policy. A timeout bounds explicit HTTP Retry requests."""
    if not _configuration_connection_ready(device_id, entry):
        return False
    ws = entry["ws"]
    include_settings = _supports_configuration(entry)
    include_summary = (entry.get("identity_kind") == "canonical"
                       and configuration_packages.SUMMARY_CAPABILITY in entry.get("capabilities", ()))
    if not include_settings and (not include_summary or retry is not None):
        return False

    map_token_expires_at: int | None = None

    def resolve() -> str | None:
        nonlocal map_token_expires_at
        if not _configuration_connection_ready(device_id, entry):
            return None
        policy = _desired_configuration(device_id, include_summary=include_summary, include_settings=include_settings)
        if retry is not None:
            if retry != (policy["package_id"], policy["revision"]):
                return None
            policy["retry_id"] = str(uuid.uuid4())
        reference = policy["settings"].get("lbeMap")
        if reference is not None and configuration_packages.LBE_MAP_CAPABILITY in entry.get("capabilities", ()):
            digest = reference["sha256"]
            query = urlencode({"device_id": device_id, "revision": policy["revision"]})
            policy["lbe_map_download"] = f"/api/lbe-maps/{digest}/download?{query}"
            map_token_expires_at = int(time.time()) + LBE_MAP_TOKEN_TTL_SECONDS
            policy["lbe_map_token"] = _lbe_map_token(
                device_id, policy["revision"], digest, map_token_expires_at,
            )
        else:
            map_token_expires_at = None
        if delivery is not None:
            # All requests received before the write are covered by this policy.
            delivery.pending = False
        return json.dumps({"type": "CONFIGURATION_POLICY", **policy})

    try:
        send = ws.send_current_text(resolve)
        if retry is not None:
            sent = await asyncio.wait_for(send, timeout=CONFIGURATION_SEND_TIMEOUT)
        else:
            sent = await send
        if sent and devices.get(device_id) is entry:
            if map_token_expires_at is None:
                entry.pop("lbe_map_token_expires_at", None)
            else:
                entry["lbe_map_token_expires_at"] = map_token_expires_at
        return sent
    except (asyncio.TimeoutError, ConnectionError, RuntimeError):
        log.info("Configuration delivery could not be confirmed for %s", device_id)
        return False


async def _deliver_configuration(device_id: str, entry: dict, delivery: _ConfigurationDelivery) -> None:
    while delivery.pending:
        if not await _send_configuration(device_id, entry, delivery=delivery):
            return


def _queue_configuration(device_id: str, entry: dict) -> None:
    if not _configuration_connection_ready(device_id, entry):
        return
    ws = entry["ws"]
    current = _configuration_deliveries.get(ws)
    if current is not None and not current.task.done():
        current.pending = True
        return

    delivery = _ConfigurationDelivery()
    delivery.task = asyncio.create_task(_deliver_configuration(device_id, entry, delivery),
                                        name="configuration-delivery")
    _configuration_deliveries[ws] = delivery

    def finish(task: asyncio.Task[None]) -> None:
        if _configuration_deliveries.get(ws) is delivery:
            del _configuration_deliveries[ws]
        if not task.cancelled() and (error := task.exception()) is not None:
            log.error("Could not deliver configuration for %s", device_id, exc_info=error)

    delivery.task.add_done_callback(finish)


def _cancel_configuration_delivery(ws: web.WebSocketResponse) -> None:
    delivery = _configuration_deliveries.get(ws)
    if delivery is not None:
        delivery.task.cancel()


async def _publish_group_change(device_ids, admin_update=None) -> None:
    """Deliver a committed group change to headsets and admins independently.

    A slow admin console must not delay delivery to headsets. ``admin_update`` replaces
    the default group-list fan-out when the caller also answers the requesting console.
    """
    try:
        _publish_configuration(device_ids)
    except Exception:
        log.exception("Could not publish the committed configuration")

    try:
        await (admin_update if admin_update is not None else broadcast_group_list())
    except Exception:
        log.exception("Could not notify admins of the committed group change")


def _notify_committed_group_change(admin_ws: web.WebSocketResponse, message: dict) -> Awaitable[None]:
    # Queue each socket's send before yielding after the commit. A concurrent
    # snapshot that reflects this change must queue behind the requester's ACK.
    return _queue_admin_message(
        build_group_list_msg(),
        acknowledgement=(admin_ws, json.dumps(message)),
    )


def _schedule_configuration_publication(app: web.Application, device_ids: list[str]) -> None:
    tasks = app[_CONFIGURATION_PUBLICATIONS]
    task = asyncio.create_task(_publish_group_change(device_ids), name="configuration-publication")
    tasks.add(task)
    task.add_done_callback(tasks.discard)


async def _stop_configuration_publications(app: web.Application) -> None:
    tasks = (*app[_CONFIGURATION_PUBLICATIONS], *(delivery.task for delivery in _configuration_deliveries.values()))
    for task in tasks:
        task.cancel()
    await asyncio.gather(*tasks, return_exceptions=True)


def _publish_configuration(device_ids) -> None:
    for device_id in device_ids:
        entry = devices.get(device_id)
        if entry is not None:
            _queue_configuration(device_id, entry)


# ---------------------------------------------------------------------------
# Device WebSocket handler  (/ws/device)
# ---------------------------------------------------------------------------

def _owns_device(device_id: str | None, ws: web.WebSocketResponse) -> bool:
    """True when ``ws`` is the connection that currently owns ``device_id``.

    A reboot does not always close the client's socket cleanly, so the server can
    still hold the pre-reboot connection open (it only notices at the next
    heartbeat) when the rebooted client has already reconnected and re-registered.
    The newer socket takes ownership when it registers.
    ``devices[device_id]["ws"]`` is where commands are sent, so it is also
    the only connection allowed to mutate that device's state or tear it down
    (#70).
    """
    entry = devices.get(device_id) if device_id else None
    return entry is not None and entry.get("ws") is ws


def _bounded_registration_text(value, fallback: str, limit: int) -> str:
    return value[:limit] if isinstance(value, str) else fallback[:limit]


def _parse_registration(data: dict, remote: str | None) -> tuple[str, dict] | tuple[None, str]:
    scheme = data.get("identity_scheme")
    device_id = data.get("device_id")
    capabilities = sorted(parse_capabilities(data.get("capabilities")))
    common = {
        "model": _bounded_registration_text(data.get("model"), "unknown", MAX_DEVICE_MODEL_LEN),
        "ip": _bounded_registration_text(data.get("ip"), remote or "unknown", MAX_DEVICE_IP_LEN),
        "version_name": _bounded_registration_text(data.get("version_name"), "", MAX_VERSION_NAME_LEN),
        "capabilities": capabilities,
    }
    version_code = data.get("version_code")
    common["version_code"] = (
        version_code if isinstance(version_code, int) and not isinstance(version_code, bool) else None
    )

    if scheme is None:
        if not isinstance(device_id, str) or not device_id or len(device_id) > 128:
            return None, "Legacy REGISTER requires a bounded non-empty device_id"
        return "legacy", {**common, "device_id": device_id, "startup_app": data.get("startup_app")}

    if scheme != IDENTITY_SCHEME:
        return None, "Unsupported identity_scheme"
    if isinstance(device_id, str):
        if not CANONICAL_DEVICE_ID_RE.fullmatch(device_id):
            return None, "device_id must be a canonical lowercase GUID"
        return "canonical", {**common, "device_id": device_id, "startup_app": data.get("startup_app")}
    if device_id is not None:
        return None, "device_id must be a canonical lowercase GUID or null"

    identity = data.get("identity")
    if not isinstance(identity, dict) or identity.get("state") != "provisional":
        return None, "A null device_id requires a provisional identity object"
    status = identity.get("status")
    if status not in PROVISIONAL_STATUSES:
        return None, "Unsupported provisional identity status"
    diagnostic = identity.get("diagnostic", "")
    if not isinstance(diagnostic, str):
        return None, "Provisional diagnostic must be a string"
    mint_attempted = identity.get("mint_attempted")
    if not isinstance(mint_attempted, bool):
        return None, "Provisional mint_attempted must be a boolean"
    diagnostic = re.sub(r"[\r\n]+", " ", diagnostic).strip()[:MAX_IDENTITY_DIAGNOSTIC_LEN]
    return "provisional", {
        **common,
        "identity_status": status,
        "diagnostic": diagnostic,
        "mint_attempted": mint_attempted,
    }


async def _close_protocol_error(ws: web.WebSocketResponse, message: str) -> None:
    log.warning("Device registration protocol error: %s", message)
    try:
        await ws.send_str(json.dumps({"type": "ERROR", "message": message}))
    except ConnectionResetError:
        pass
    finally:
        await ws.close(code=WSCloseCode.PROTOCOL_ERROR, message=message.encode("utf-8")[:120])


RegistrationFollowup = Callable[[], Awaitable[None]]


async def _complete_device_registration(
    ws: web.WebSocketResponse,
    device_id: str,
    payload: dict,
    *,
    idempotent: bool,
) -> RegistrationFollowup | None:
    """Acknowledge under the gate and return the work to run after handoff is allowed."""
    register = getattr(ws, "register_canonical_owner", None)
    if callable(register):
        return await register(
            device_id,
            payload,
            idempotent=idempotent,
        )
    await ws.send_str(json.dumps({"type": "REGISTERED"}))
    if _owns_device(device_id, ws):
        devices[device_id]["registration_ready"] = True


async def device_ws_handler(request: web.Request) -> web.StreamResponse:
    ws = _websocket_response_factory(heartbeat=30)
    # Order sockets before the handshake can yield. REGISTER can arrive much later.
    connection_order = next(_device_connection_order)
    registration_gates = request.app[_DEVICE_REGISTRATION_GATES]
    await ws.prepare(request)
    log.info("Device WebSocket connected from %s", request.remote)

    device_id: str | None = None
    socket_identity_kind: str | None = None
    try:
        async for raw_msg in ws:
            if raw_msg.type == web.WSMsgType.TEXT:
                try:
                    data = json.loads(raw_msg.data)
                except json.JSONDecodeError:
                    log.warning("Device sent invalid JSON")
                    continue
                if not isinstance(data, dict):
                    await _close_protocol_error(ws, "Device messages must be JSON objects")
                    break

                msg_type = data.get("type")

                # A newer connection has taken ownership of this device_id, so this
                # socket is a leftover from a reboot the server has not noticed yet.
                # It must not advance or settle any per-device state — releasing a
                # transfer slot or forwarding a terminal result from here would
                # finish the *live* connection's job behind its back (#70). REGISTER
                # is handled separately to check connection order at first claim.
                if msg_type != "REGISTER" and device_id and not _owns_device(device_id, ws):
                    log.info("Ignoring %s from superseded connection: %s",
                             msg_type, device_id)
                    continue
                if msg_type != "REGISTER" and device_id is None:
                    provisional = provisional_connections.get(ws)
                    if (
                        socket_identity_kind != "provisional"
                        or provisional is None
                        or provisional.get("registration_ready") is not True
                        or msg_type not in PROVISIONAL_RESULT_TYPES
                        or not command_allowed(
                            provisional, PROVISIONAL_RESULT_COMMANDS[msg_type]
                        )
                    ):
                        log.warning("Ignoring %s before an eligible registration", msg_type)
                        continue
                    if data.get("connection_id") != provisional.get("connection_id"):
                        log.warning("Ignoring %s with an invalid provisional connection_id", msg_type)
                        continue

                if msg_type == "REGISTER":
                    kind, registration = _parse_registration(data, request.remote)
                    if kind is None:
                        await _close_protocol_error(ws, registration)
                        break

                    if device_id is not None:
                        requested_id = registration.get("device_id")
                        if kind != socket_identity_kind or requested_id != device_id:
                            await _close_protocol_error(
                                ws,
                                "A registered socket cannot change its identity kind or device_id",
                            )
                            break
                        async with registration_gates[device_id].admit(
                            ws, device_id, connection_order, refresh=True,
                        ) as admitted:
                            if admitted:
                                follow_up = await _complete_device_registration(
                                    ws, device_id, data, idempotent=True,
                                )
                        if not admitted:
                            log.info("Ignoring REGISTER refresh from superseded connection: %s",
                                     device_id)
                            continue
                        if follow_up is not None:
                            await follow_up()
                        if _owns_device(device_id, ws):
                            entry = devices[device_id]
                            entry["capabilities"] = registration["capabilities"]
                            if entry.get("registration_ready") is True:
                                _update_device_reports(device_id, _reported_device_state(data, entry))
                            _queue_configuration(device_id, entry)
                            await broadcast_device_list()
                        continue
                    if kind == "provisional":
                        now = time.time()
                        previous = provisional_connections.get(ws)
                        socket_identity_kind = "provisional"
                        provisional_connections[ws] = {
                            **registration,
                            "identity_kind": "provisional",
                            "registration_ready": previous is not None and previous.get("registration_ready") is True,
                            "connection_id": (
                                previous.get("connection_id")
                                if previous is not None
                                else uuid.uuid4().hex
                            ),
                            "connected_at": previous.get("connected_at", now) if previous else now,
                            "last_status_at": now,
                        }
                        connection_id = provisional_connections[ws]["connection_id"]
                        await ws.send_str(json.dumps({
                            "type": "REGISTERED_PROVISIONAL",
                            "connection_id": connection_id,
                        }))
                        current = provisional_connections.get(ws)
                        if current is not None and current.get("connection_id") == connection_id:
                            current["registration_ready"] = True
                        await broadcast_provisional_connection_list()
                        continue

                    if ws in provisional_connections and kind != "canonical":
                        await _close_protocol_error(
                            ws,
                            "A provisional socket can only promote to canonical identity",
                        )
                        break

                    new_device_id = registration["device_id"]
                    async with registration_gates[new_device_id].admit(
                        ws, new_device_id, connection_order, refresh=False,
                    ) as admitted:
                        if admitted:
                            model = registration["model"]
                            ip = registration["ip"]
                            startup_app = registration["startup_app"]
                            version_code = registration["version_code"]
                            version_name = registration["version_name"]
                            prev = device_registry.get(new_device_id, {})
                            # The live entry is installed without yielding, including
                            # provisional promotion: this is the only ownership handoff.
                            promoted_from_provisional = provisional_connections.pop(ws, None) is not None
                            device_id = new_device_id
                            socket_identity_kind = kind
                            push_state_status = parse_push_state_status(data.get("push_state"))
                            if device_id in devices:
                                _cancel_configuration_delivery(devices[device_id]["ws"])
                            entry = {
                                "ws": ws,
                                "device_id": device_id,
                                "identity_kind": kind,
                                "registration_ready": False,
                                "model": model,
                                "ip": ip,
                                "status": "registering",
                                "startup_app": startup_app,
                                "battery": prev.get("battery"),
                                "version_code": version_code,
                                "version_name": version_name,
                                "push_state_status": push_state_status,
                                "capabilities": registration["capabilities"],
                                "wifi_state": None,
                            }
                            if _supports_configuration(entry):
                                entry["configuration_state"] = prev.get("configuration_state")
                            reports = _reported_device_state(data, entry)
                            entry.update(reports)
                            persisted_reports = {key: value for key, value in reports.items() if key != "current_wifi"}
                            devices[device_id] = entry
                            device_registry[device_id] = {
                                **prev,
                                "label": prev.get("label", ""),
                                "retired": False,
                                "model": model,
                                "ip": ip,
                                "last_seen": time.time(),
                                "startup_app": startup_app,
                                "battery": prev.get("battery"),
                                "version_code": version_code,
                                "version_name": version_name,
                                "identity_kind": kind,
                                "configuration_state": prev.get("configuration_state"),
                                "wifi_state": prev.get("wifi_state"),
                                **persisted_reports,
                            }
                            if not prev or prev.get("retired") or prev.get("identity_kind") != kind:
                                save_registry()
                            else:
                                _schedule_telemetry_save()

                            log.info(
                                "%s device registered: %s (%s, client v%s)",
                                kind.capitalize(), device_id, model,
                                version_code if version_code is not None else "?",
                            )
                            follow_up = await _complete_device_registration(
                                ws, device_id, data, idempotent=False,
                            )
                    if not admitted:
                        log.info("Rejecting registration from superseded connection: %s", new_device_id)
                        await ws.close(
                            code=WSCloseCode.GOING_AWAY,
                            message=b"Superseded by a newer connection",
                        )
                        break
                    if follow_up is not None:
                        await follow_up()
                    if _owns_device(device_id, ws):
                        devices[device_id]["status"] = "online"
                        _queue_configuration(device_id, devices[device_id])
                        if prev.get("retired"):
                            log.info("Retired device re-registered, re-adopting: %s", device_id)
                        await _resolve_pending_retire(device_id)
                        await _resolve_pending_self_update(device_id, ws, version_code)
                        _schedule_device_list_broadcast()
                    if promoted_from_provisional:
                        await broadcast_provisional_connection_list()

                elif msg_type in {"CONFIGURATION_STATE", "WIFI_STATE", "WIFI_CONNECTION"}:
                    entry = devices[device_id]
                    field = {
                        "CONFIGURATION_STATE": "configuration_state",
                        "WIFI_STATE": "wifi_state",
                        "WIFI_CONNECTION": "current_wifi",
                    }[msg_type]
                    if entry.get("registration_ready") is True and field in data:
                        reports = _reported_device_state({field: data[field]}, entry)
                        _update_device_reports(device_id, reports)

                elif msg_type == "BATTERY_UPDATE":
                    if not device_id:
                        log.warning("BATTERY_UPDATE before REGISTER")
                        continue
                    battery = _coerce_battery({
                        "level": data.get("level"),
                        "charging": data.get("charging"),
                        "last_seen": data.get("timestamp"),
                    })
                    if battery is None:
                        log.warning("Invalid BATTERY_UPDATE from %s: %s", device_id, data)
                        continue
                    # Use server receipt time for stale-display semantics; client clocks
                    # can drift, and the console only needs last-known freshness.
                    battery["last_seen"] = time.time()
                    # The ownership guard above the dispatch chain has already dropped
                    # frames from a superseded socket, so the entry is present here.
                    devices[device_id]["battery"] = battery
                    rec = device_registry.get(device_id)
                    if rec is not None:
                        rec["battery"] = battery
                        rec["last_seen"] = time.time()
                    log.info(
                        "Battery update from %s: %d%% charging=%s",
                        device_id, battery["level"], battery["charging"],
                    )
                    _record_telemetry()
                    entry = devices.get(device_id)
                    if entry is not None and _lbe_map_credential_needs_refresh(device_id, entry):
                        _queue_configuration(device_id, entry)

                elif msg_type == "DOWNLOAD_COMPLETE":
                    # Primary transfer-slot release: the network-heavy download has
                    # finished, so free this device's slot right away and let the
                    # local install proceed without holding up the queue.
                    # PushRuntime consumes job-v1 Push completion messages first.
                    if device_id:
                        task = data.get("task") or TASK_INSTALL
                        released = release_transfer_slot(
                            device_id, "download_complete", task=task,
                        )
                        log.info(
                            "DOWNLOAD_COMPLETE (%s) from %s: %s",
                            task, device_id,
                            data.get("apk_filename") or data.get("dest_path", ""),
                        )
                        # Announce the transferring -> installing transition
                        # here, in the receive loop, so it is ordered before the
                        # terminal result that follows on this same connection.
                        # Emitting it from the dispatcher instead would race that
                        # result and could leave the console stuck on "Installing…".
                        # Skipped when the slot was already gone (timed out), so a
                        # late message cannot resurrect a device the job has written
                        # off as failed.
                        if released and task == TASK_INSTALL:
                            await broadcast_install_state(
                                [device_id], "installing", data.get("apk_filename", ""),
                            )
                    else:
                        log.warning("DOWNLOAD_COMPLETE before REGISTER")

                elif msg_type == "SELF_UPDATE_STARTING":
                    # The client's last words before killing itself with the
                    # install: remember the update so the coming disconnect reads
                    # as "updating" rather than "offline", and so the re-register
                    # can be matched back by correlation id.
                    if not device_id:
                        log.warning("SELF_UPDATE_STARTING before REGISTER")
                        continue
                    correlation_id = data.get("correlation_id")
                    target_vc = data.get("target_version_code")
                    if (
                        not isinstance(correlation_id, str) or not correlation_id
                        or isinstance(target_vc, bool) or not isinstance(target_vc, int)
                    ):
                        log.warning(
                            "Malformed SELF_UPDATE_STARTING from %s: %s",
                            device_id, raw_msg.data[:200],
                        )
                        continue
                    apk_filename = data.get("apk_filename", "")
                    prev_pend = pending_self_updates.get(device_id)
                    if prev_pend is not None and prev_pend.get("timeout_task"):
                        prev_pend["timeout_task"].cancel()
                    # Prefer the hashes captured when EXECUTE_INSTALL was dispatched
                    # to this device: they pin the verify reference to the bytes we
                    # actually sent, immune to a same-name re-upload or a wrong/empty
                    # echo. Fall back to hashing the echoed filename only when there
                    # is no dispatch record (e.g. the server restarted mid-update).
                    dispatched = last_install_dispatch.get(device_id)
                    if dispatched is not None:
                        if apk_filename and apk_filename != dispatched.get("apk_filename"):
                            log.warning(
                                "SELF_UPDATE_STARTING from %s echoed apk_filename %r but "
                                "last dispatch was %r; verifying against the dispatched file",
                                device_id, apk_filename, dispatched.get("apk_filename"),
                            )
                        expected = {
                            "full_sha256": dispatched.get("full_sha256"),
                            "cd_sha256": dispatched.get("cd_sha256"),
                        }
                    else:
                        expected = await apk_hashes_for(apk_filename) or {}
                    entry = {
                        "phase": "updating",
                        "correlation_id": correlation_id,
                        "target_version_code": target_vc,
                        "apk_filename": apk_filename,
                        "package_name": data.get("package_name", ""),
                        "expected_full_sha256": expected.get("full_sha256"),
                        "expected_cd_sha256": expected.get("cd_sha256"),
                        "started_at": time.time(),
                        "identity_kind": socket_identity_kind,
                        # The entry holds the only strong reference to its task.
                        "timeout_task": None,
                    }
                    pending_self_updates[device_id] = entry
                    entry["timeout_task"] = asyncio.create_task(
                        _self_update_timeout(device_id, correlation_id)
                    )
                    log.info(
                        "Self-update starting on %s: -> version_code %s (%s)",
                        device_id, target_vc, correlation_id,
                    )
                    await broadcast_install_state([device_id], "updating", apk_filename)

                elif msg_type == "SELF_UNINSTALL_STARTING":
                    # The client's last words before uninstalling itself (#49):
                    # remember the retire so the coming disconnect reads as
                    # "retiring" rather than "offline", and start the clock —
                    # silence past RETIRE_TIMEOUT is the success signal.
                    if not device_id:
                        log.warning("SELF_UNINSTALL_STARTING before REGISTER")
                        continue
                    correlation_id = data.get("correlation_id")
                    if not isinstance(correlation_id, str) or not correlation_id:
                        log.warning(
                            "Malformed SELF_UNINSTALL_STARTING from %s: %s",
                            device_id, raw_msg.data[:200],
                        )
                        continue
                    prev_pend = pending_retires.get(device_id)
                    if prev_pend is not None and prev_pend.get("timeout_task"):
                        prev_pend["timeout_task"].cancel()
                    # A retire supersedes any in-flight self-update: drop its
                    # pending entry (whatever phase) so its timeout cannot later
                    # fire a spurious result for a deliberately removed device.
                    stale = pending_self_updates.pop(device_id, None)
                    if stale is not None and stale.get("timeout_task"):
                        stale["timeout_task"].cancel()
                    entry = {
                        "correlation_id": correlation_id,
                        "started_at": time.time(),
                        # The entry holds the only strong reference to its task.
                        "timeout_task": None,
                    }
                    pending_retires[device_id] = entry
                    entry["timeout_task"] = asyncio.create_task(
                        _retire_timeout(device_id, correlation_id)
                    )
                    log.info(
                        "Self-uninstall starting on %s (%s)", device_id, correlation_id,
                    )

                elif msg_type == "SELF_UNINSTALL_RESULT":
                    # Only failures arrive on this type: a successful self-uninstall
                    # kills the client before any callback can run. Settle the
                    # pending retire (when the failure came after the announcement)
                    # and surface the failure to admins.
                    if not device_id:
                        log.warning("SELF_UNINSTALL_RESULT before REGISTER")
                        continue
                    entry = pending_retires.pop(device_id, None)
                    if entry is not None and entry.get("timeout_task"):
                        entry["timeout_task"].cancel()
                    detail = data.get("detail")
                    if not isinstance(detail, str) or not detail:
                        detail = "client reported the uninstall failed"
                    log.warning("Self-uninstall failed on %s: %s", device_id, detail)
                    await forward_to_admins({
                        "type": "RETIRE_RESULT",
                        "device_id": device_id,
                        "correlation_id": data.get("correlation_id"),
                        "status": "fail",
                        "detail": detail,
                    })

                elif msg_type == "OPEN_URL_RESULT":
                    await browser_control.receive(ws, device_id, data)
                elif msg_type == "RECORDING_RESULT":
                    await recording_controls.consume(ws, device_id, data, devices)

                elif msg_type in {
                    "LAUNCH_RESULT",
                    "REBOOT_RESULT",
                    "POWER_OFF_RESULT",
                    "INSTALL_RESULT",
                    "INSTALL_PERMISSION_RESULT",
                    "PUSH_FILES_RESULT",
                    "VERIFY_APK_RESULT",
                    "VERIFY_DIR_RESULT",
                    "DELETE_APP_RESULT",
                }:
                    if socket_identity_kind == "provisional":
                        provisional = provisional_connections.get(ws)
                        if (
                            msg_type not in PROVISIONAL_RESULT_TYPES
                            or provisional is None
                            or provisional.get("registration_ready") is not True
                            or not command_allowed(
                                provisional, PROVISIONAL_RESULT_COMMANDS[msg_type]
                            )
                            or data.get("connection_id") != provisional.get("connection_id")
                        ):
                            log.warning("Ignoring ineligible provisional result from socket")
                            continue
                        data.pop("device_id", None)
                        data["connection_id"] = provisional["connection_id"]
                    elif device_id:
                        if msg_type in PROVISIONAL_RESULT_TYPES and "connection_id" in data:
                            log.warning("Ignoring provisional power result after canonical promotion")
                            continue
                        data.pop("connection_id", None)
                        data["device_id"] = device_id
                    # Only legacy results and failures need fallback release.
                    # Updated clients send DOWNLOAD_COMPLETE before installation.
                    # A permission report must never settle a later transfer or self-update.
                    if device_id and msg_type == "INSTALL_RESULT":
                        if data.get("permission_status") not in ("pending", "skipped"):
                            release_transfer_slot(device_id, "install_result", task=TASK_INSTALL)
                            _clear_pending_self_update_on_install_result(device_id)
                    elif device_id and msg_type == "VERIFY_APK_RESULT":
                        if await _consume_self_update_verify(device_id, data):
                            continue
                    log.info("%s from %s: %s", msg_type, device_id, data.get("status"))
                    await forward_to_admins(data)
                    # An uninstalled package cannot stay the device's startup app,
                    # so the client clears the setting before removing it (#63).
                    # Only a successful uninstall is acted on: on a failure the
                    # client restores what it cleared, and the app is still
                    # installed either way.
                    #
                    # What is cleared is the *record naming the removed package* —
                    # never merely "whatever is recorded now", and not on the
                    # client's startup_app_cleared flag alone. A SET_STARTUP_APP
                    # issued while the uninstall was in flight is already recorded
                    # here (handle_set_startup_app records at dispatch), and a
                    # late result must not wipe that newer, still-valid setting.
                    if (
                        device_id
                        and msg_type == "DELETE_APP_RESULT"
                        and data.get("status") == "success"
                        and _startup_app_is(device_id, data.get("package_name"))
                    ):
                        _clear_startup_app_record(device_id)
                        await broadcast_device_list()

                elif msg_type == "STARTUP_APP_RESULT":
                    log.info("Startup app result from %s: %s", device_id, data.get("status"))
                    await forward_to_admins(data)

                else:
                    log.warning("Unknown message type from device: %s", msg_type)

            elif raw_msg.type == web.WSMsgType.ERROR:
                log.error("Device WS error: %s", ws.exception())
    finally:
        _cancel_configuration_delivery(ws)
        # Abrupt TCP loss can end iteration without calling WebSocket.close().
        # Notify the Push adapter while this socket's registration is still present.
        notify_disconnect = getattr(ws, "notify_canonical_disconnect", None)
        if notify_disconnect is not None:
            try:
                await notify_disconnect()
            except Exception:
                log.exception("Could not settle Push WebSocket disconnect")
        was_provisional = provisional_connections.pop(ws, None) is not None
        # Every teardown step below belongs to the connection that currently owns
        # the device_id: a superseded socket must not free the live connection's
        # transfer slots, settle its pending state, or delete its registration —
        # that last one left a connected device stuck on "offline" until the next
        # BATTERY_UPDATE crashed the survivor (#70). See _owns_device.
        await recording_controls.disconnected(ws)
        is_current = _owns_device(device_id, ws)
        if device_id and not is_current:
            log.info("Superseded device connection closed, ignoring: %s", device_id)
        if device_id and is_current:
            # Install keeps the legacy disconnect release. Push is deliberately
            # retained by the runtime adapter because its Android HTTP worker outlives
            # this WebSocket and remains bounded by exact completion or timeout.
            release_transfer_slot(device_id, "disconnect")
            # The dispatch record only bridges dispatch -> SELF_UPDATE_STARTING; by a
            # disconnect that announcement has already copied what it needed, so drop
            # it rather than let it linger until the next install overwrites it.
            last_install_dispatch.pop(device_id, None)
            # A disconnect during a pending retire is likewise the *expected*
            # teardown: the entry survives (no code needed — it lives in
            # pending_retires) and the broadcast below renders the row as
            # "retiring" until _retire_timeout settles it.
            # A disconnect during a pending self-update is the *expected* kill-and-
            # power-cycle, so the entry survives and the list broadcast below renders
            # the row as "updating". A disconnect during the post-update verification
            # phase, however, means the answer will never arrive: close it out.
            pend = pending_self_updates.get(device_id)
            transition_pending = (
                (pend is not None and pend.get("phase") == "updating")
                or device_id in pending_retires
            )
            # Release this registration before any admin send yields to a reconnect.
            del devices[device_id]
            rec = device_registry.get(device_id)
            if rec is not None:
                rec["last_seen"] = time.time()
                _schedule_telemetry_save()
            log.info("Device disconnected: %s", device_id)
            if pend is not None and pend.get("phase") == "verifying":
                verify_timeout = pend.get("timeout_task")
                if verify_timeout is not None:
                    verify_timeout.cancel()
                del pending_self_updates[device_id]
                await forward_to_admins({
                    "type": "SELF_UPDATE_VERIFIED",
                    "device_id": device_id,
                    "correlation_id": pend["correlation_id"],
                    "status": "error",
                    "detail": "device disconnected before verification completed",
                })
            if transition_pending:
                await broadcast_device_list()
            else:
                _schedule_device_list_broadcast()
        if was_provisional:
            await broadcast_provisional_connection_list()

    return ws


# ---------------------------------------------------------------------------
# Admin WebSocket handler  (/ws/admin)
# ---------------------------------------------------------------------------

async def admin_ws_handler(request: web.Request) -> web.StreamResponse:
    # On aiohttp 3.14.3, the server-side reader rejected Chrome's first PUSH_FILES
    # text frame after a long upload with "Received frame with non-zero reserved
    # bits". The failure was observed only on the inbound Chrome admin frame.
    # The device channel receives compressed OkHttp frames through the same
    # reader, so device-side immunity is unverified and remains under observation.
    # Remove the extension from this browser-facing channel.
    ws = _websocket_response_factory(heartbeat=30, compress=False)
    await ws.prepare(request)
    admin_connections.add(ws)
    log.info("Admin console connected from %s", request.remote)

    # Send server info, current device list and group list immediately on connect.
    # __version__ is imported lazily to avoid a circular import (see run_server).
    from . import __version__
    try:
        await _send_admin_frames(ws, [
            json.dumps({"type": "SERVER_INFO", "version": __version__}),
            build_client_apk_msg(),
            build_device_list_msg(),
            build_provisional_connection_list_msg(),
            build_group_list_msg(),
        ])
        if ws not in admin_connections:
            return ws
        async for raw_msg in ws:
            if raw_msg.type == web.WSMsgType.TEXT:
                try:
                    data = json.loads(raw_msg.data)
                except json.JSONDecodeError:
                    log.warning("Admin sent invalid JSON")
                    continue

                msg_type = data.get("type")

                if (
                    "target_connections" in data
                    and msg_type not in {"REBOOT_DEVICE", "POWER_OFF_DEVICE"}
                ):
                    await ws.send_str(json.dumps({
                        "type": "ERROR",
                        "message": "target_connections is only supported for power control",
                    }))
                    continue

                if msg_type == "RECORDING_CONTROL":
                    await recording_controls.dispatch(ws, data, devices)

                elif msg_type == "LAUNCH_APP":
                    await handle_launch_app(ws, data)

                elif msg_type == "OPEN_URL":
                    await browser_control.start(ws, data)

                elif msg_type == "CLOSE_BROWSER_TABS":
                    await browser_control.start(ws, data, operation="CLOSE_BROWSER_TABS")

                elif msg_type == "DELETE_APP":
                    await handle_delete_app(ws, data)

                elif msg_type == "REBOOT_DEVICE":
                    await handle_reboot_device(ws, data)

                elif msg_type == "POWER_OFF_DEVICE":
                    await handle_power_off_device(ws, data)

                elif msg_type == "INSTALL_APK":
                    await handle_install_apk(ws, data)

                elif msg_type == "PUSH_FILES":
                    await handle_push_files(ws, data)

                elif msg_type == "VERIFY_APK":
                    await handle_verify_apk(ws, data)

                elif msg_type == "VERIFY_DIR":
                    await handle_verify_dir(ws, data)

                elif msg_type == "SET_STARTUP_APP":
                    await handle_set_startup_app(ws, data)

                elif msg_type == "CLEAR_STARTUP_APP":
                    await handle_clear_startup_app(ws, data)

                elif msg_type == "GET_DEVICE_LIST":
                    await _send_admin_frames(ws, [build_device_list_msg()])

                elif msg_type == "GET_GROUP_LIST":
                    await _send_admin_frames(ws, [build_group_list_msg()])

                elif msg_type == "SET_DEVICE_LABEL":
                    await handle_set_device_label(ws, data)

                elif msg_type == "FORGET_DEVICE":
                    await handle_forget_device(ws, data)

                elif msg_type == "RETIRE_DEVICE":
                    await handle_retire_device(ws, data)

                elif msg_type == "CREATE_GROUP":
                    await handle_create_group(ws, data)

                elif msg_type == "RENAME_GROUP":
                    await handle_rename_group(ws, data)

                elif msg_type == "DELETE_GROUP":
                    await handle_delete_group(ws, data)

                elif msg_type == "UPDATE_GROUP_MEMBERS":
                    await handle_update_group_members(ws, data)

                elif msg_type in {"SET_GROUP_MEMBERS", "SET_DEVICE_GROUPS"}:
                    await _send_admin_frames(ws, [json.dumps({
                        "type": "ERROR",
                        "message": "This membership command is no longer supported. Reload the console and try again.",
                    })])

                else:
                    log.warning("Unknown message type from admin: %s", msg_type)

            elif raw_msg.type == web.WSMsgType.ERROR:
                log.error("Admin WS error: %s", ws.exception())
    finally:
        admin_connections.discard(ws)
        _admin_send_locks.pop(ws, None)
        log.info("Admin console disconnected")

    return ws


async def handle_set_device_label(admin_ws: web.WebSocketResponse, data: dict):
    """Assign, rename, or clear a device's display label and persist it."""
    serial: str = data.get("device_id", "")
    label: str = (data.get("label") or "").strip()[:MAX_LABEL_LEN]

    if not serial:
        await _send_admin_frames(admin_ws, [json.dumps({
            "type": "ERROR",
            "message": "device_id is required",
        })])
        return

    if label:
        # Keep labels unique so two devices never share the same sticker name.
        owner = next(
            (s for s, r in device_registry.items()
             if r.get("label") == label and s != serial),
            None,
        )
        if owner is not None:
            await _send_admin_frames(admin_ws, [json.dumps({
                "type": "ERROR",
                "message": f"Label '{label}' is already assigned to {owner}",
            })])
            return

    # Upsert the record. An empty label clears the assignment but keeps the device
    # known, so it stays listed as offline until explicitly forgotten.
    records = device_registry.copy()
    rec = dict(records.get(serial) or
               {"label": "", "model": "", "ip": "", "last_seen": None, "startup_app": None})
    rec["label"] = label
    records[serial] = rec
    if not _commit_configuration(_configuration, records=records):
        await _send_admin_frames(admin_ws, [json.dumps({
            "type": "ERROR",
            "message": "Could not persist the device label",
        })])
        return
    log.info("Device label set: %s -> %r", serial, label)

    acknowledgement = json.dumps({
        "type": "DEVICE_LABEL_SET",
        "device_id": serial,
        "label": label,
    })
    await _queue_admin_message(build_device_list_msg(), acknowledgement=(admin_ws, acknowledgement))


async def handle_forget_device(admin_ws: web.WebSocketResponse, data: dict):
    """Remove a decommissioned device from the persistent registry.

    Only offline devices can be forgotten; an online device would immediately
    re-register and reappear, so that case is rejected with a clear message.
    """
    serial: str = data.get("device_id", "")

    if not serial:
        await _send_admin_frames(admin_ws, [json.dumps({
            "type": "ERROR",
            "message": "device_id is required",
        })])
        return

    if serial in devices:
        await _send_admin_frames(admin_ws, [json.dumps({
            "type": "ERROR",
            "message": "Cannot forget an online device; disconnect it first",
        })])
        return

    removed = serial in device_registry
    changed_groups = {
        name: replace(group, members=tuple(member for member in group.members if member != serial))
        for name, group in _configuration.groups.items() if serial in group.members
    }

    if removed or changed_groups:
        records = device_registry.copy()
        records.pop(serial, None)
        candidate = replace(_configuration, groups={**_configuration.groups, **changed_groups})
        if (changed_groups and candidate.packages is None) or not _commit_configuration(candidate, records=records):
            await _send_admin_frames(admin_ws, [json.dumps({
                "type": "ERROR",
                "message": "Could not persist the device change",
            })])
            return
    # A forget mid-"retiring" must also drop the pending retire, or its timeout
    # would later report a result for a device the operator already removed.
    pend = pending_retires.pop(serial, None)
    if pend is not None and pend.get("timeout_task"):
        pend["timeout_task"].cancel()
    if removed:
        log.info("Device forgotten: %s", serial)

    acknowledgement = json.dumps({
        "type": "DEVICE_FORGOTTEN",
        "device_id": serial,
    })
    try:
        await _queue_admin_message(build_device_list_msg(), acknowledgement=(admin_ws, acknowledgement))
    finally:
        if changed_groups:
            await broadcast_group_list()


async def handle_create_group(admin_ws: web.WebSocketResponse, data: dict):
    """Create a new, empty named group and persist it."""
    name = _group_name(data.get("name"))

    async def reject(message: str) -> None:
        await _send_admin_error(admin_ws, message, operation="CREATE_GROUP", name=name or None)

    if not name:
        await reject("Group name is required")
        return

    if name in _configuration.groups:
        await reject(f"Group '{name}' already exists")
        return

    if not _save_groups({**_configuration.groups, name: _DeviceGroup()}):
        await reject("Could not persist the group change")
        return
    log.info("Group created: %r", name)

    await _publish_group_change((), _notify_committed_group_change(admin_ws, {
        "type": "GROUP_CREATED",
        "name": name,
    }))


async def handle_rename_group(
    admin_ws: web.WebSocketResponse,
    data: dict,
):
    """Rename an existing group, preserving its membership."""
    name = _group_name(data.get("name"))
    new_name = _group_name(data.get("new_name"))

    if not name or not new_name:
        await _send_admin_error(admin_ws, "Both name and new_name are required")
        return

    if name not in _configuration.groups:
        await _send_admin_error(admin_ws, f"Group '{name}' does not exist")
        return

    if new_name != name and new_name in _configuration.groups:
        await _send_admin_error(admin_ws, f"Group '{new_name}' already exists")
        return

    groups = _configuration.groups.copy()
    groups[new_name] = groups.pop(name)
    if not _save_groups(groups):
        await _send_admin_error(admin_ws, "Could not persist the group change")
        return
    log.info("Group renamed: %r -> %r", name, new_name)

    await _publish_group_change(
        groups[new_name].members if new_name != name else (),
        _notify_committed_group_change(admin_ws, {
            "type": "GROUP_RENAMED",
            "name": name,
            "new_name": new_name,
        }),
    )


async def handle_delete_group(
    admin_ws: web.WebSocketResponse,
    data: dict,
):
    """Remove the group and its package reference in one write."""
    name = _group_name(data.get("name"))

    if not name:
        await _send_admin_error(admin_ws, "Group name is required")
        return

    if "expected_snapshot" in data and data["expected_snapshot"] != {
        "server_instance_id": SERVER_INSTANCE_ID, "revision": _configuration.revision,
    }:
        await _send_admin_error(admin_ws, "Group details changed. Review the current group before deleting it.",
                                operation="DELETE_GROUP", name=name)
        await broadcast_group_list()
        return

    if name in _configuration.groups:
        groups = _configuration.groups.copy()
        group = groups.pop(name)
        if not _save_groups(groups):
            await _send_admin_error(admin_ws, "Could not persist the group change")
            return
        log.info("Group deleted: %r", name)
        members = group.members
    else:
        members = ()

    await _publish_group_change(
        members,
        _notify_committed_group_change(admin_ws, {
            "type": "GROUP_DELETED",
            "name": name,
        }),
    )


async def handle_update_group_members(admin_ws: web.WebSocketResponse, data: dict):
    """Apply membership edits against the exact owners observed by the console."""
    name = _group_name(data.get("name"))

    async def reject(message: str, *, refresh: bool = False) -> None:
        await _send_admin_error(admin_ws, message, operation="UPDATE_GROUP_MEMBERS", name=name or None)
        if refresh:
            await broadcast_group_list()

    if not name:
        await reject("Group name is required")
        return

    target = _configuration.groups.get(name)
    if target is None:
        await reject(f"Group '{name}' does not exist", refresh=True)
        return

    additions = data.get("add", {})
    removals = data.get("remove", [])
    if not isinstance(additions, dict):
        await reject("add must be an object of device IDs and expected owner names")
        return
    if any(not isinstance(device_id, str) or not device_id
           or (owner is not None and not isinstance(owner, str))
           for device_id, owner in additions.items()):
        await reject("add must map non-empty device IDs to an expected group name or null")
        return
    if not isinstance(removals, list) or any(not isinstance(device_id, str) or not device_id
                                               for device_id in removals):
        await reject("remove must be a list of non-empty device IDs")
        return
    if len(set(removals)) != len(removals) or set(additions).intersection(removals):
        await reject("A device may appear only once in add or remove")
        return
    if any(device_id not in device_registry for device_id in additions):
        await reject("A device being added no longer exists. Review the current group and try again.", refresh=True)
        return

    owners: dict[str, str] = {}
    for group_name, group in _configuration.groups.items():
        for device_id in group.members:
            owners.setdefault(device_id, group_name)

    stale = [device_id for device_id, expected_owner in additions.items()
             if owners.get(device_id) != expected_owner]
    stale.extend(device_id for device_id in removals if owners.get(device_id) != name)
    if stale:
        await reject("Group membership changed in another console. Reload the console and retry.", refresh=True)
        return

    if "expected_deployments" in data:
        involved = {name, *(owner for owner in additions.values() if owner is not None)}
        current_deployments = {}
        for group_name in involved:
            group = _configuration.groups[group_name]
            profile = _published_group_profile(group)
            current_deployments[group_name] = group.effective_revision(profile) if profile else None
        if data["expected_deployments"] != current_deployments:
            await reject("Group deployment changed. Review the current package before saving members.", refresh=True)
            return

    adding_to_target = any(
        expected_owner != name and device_id not in target.members
        for device_id, expected_owner in additions.items()
    )
    target_profile = _published_group_profile(target)
    if (adding_to_target and target_profile is not None
            and configuration_packages.lbe_safety_zone_conflict(target_profile["settings"])):
        await reject(configuration_packages.LBE_SAFETY_ZONE_REQUIRED_MESSAGE)
        return

    groups = _configuration.groups.copy()
    changed: set[str] = set()
    for device_id, expected_owner in additions.items():
        if expected_owner == name:
            continue
        if expected_owner is not None:
            previous = groups[expected_owner]
            groups[expected_owner] = replace(
                previous,
                members=tuple(member for member in previous.members if member != device_id),
            )
        current = groups[name]
        if device_id not in current.members:
            groups[name] = replace(current, members=(*current.members, device_id))
        changed.add(device_id)

    if removals:
        removal_set = set(removals)
        current = groups[name]
        groups[name] = replace(
            current,
            members=tuple(member for member in current.members if member not in removal_set),
        )
        changed.update(removals)

    if changed and not _save_groups(groups):
        await reject("Could not persist the membership change")
        return

    result = json.dumps({
        "type": "GROUP_MEMBERS_SET",
        "operation": "UPDATE_GROUP_MEMBERS",
        "name": name,
        "members": list(groups[name].members),
    })
    async def notify_admins() -> None:
        if changed:
            await _queue_admin_message(
                build_group_list_msg(),
                acknowledgement=(admin_ws, result),
                acknowledgement_after=True,
            )
        else:
            await _send_admin_frames(admin_ws, [result])

    if changed:
        await _publish_group_change(sorted(changed), notify_admins())
    else:
        await notify_admins()


async def handle_launch_app(admin_ws: web.WebSocketResponse, data: dict):
    """Process a LAUNCH_APP command from an admin and forward to target HMDs."""
    target_devices: list[str] = data.get("target_devices", [])
    package_name: str = data.get("package_name", "")
    extra_data: str = data.get("extra_data", "{}")

    if not package_name:
        await admin_ws.send_str(json.dumps({
            "type": "ERROR",
            "message": "package_name is required",
        }))
        return

    target_ids = resolve_target_ids(target_devices)

    if not target_ids:
        await admin_ws.send_str(json.dumps({
            "type": "ERROR",
            "message": "No matching online devices found",
        }))
        return

    execute_msg = json.dumps({
        "type": "EXECUTE_LAUNCH",
        "package_name": package_name,
        "extra": extra_data,
    })

    sent_count = 0
    for did in target_ids:
        entry = devices.get(did)
        if entry:
            try:
                await entry["ws"].send_str(execute_msg)
                sent_count += 1
            except CommandNotAllowedError as error:
                log.warning("Failed to send EXECUTE_LAUNCH to %s (command denied: %s)", did, error)
            except ConnectionResetError:
                log.warning("Failed to send EXECUTE_LAUNCH to %s (disconnected)", did)

    log.info("LAUNCH_APP: sent %s to %d/%d devices", package_name, sent_count, len(target_ids))

    await admin_ws.send_str(json.dumps({
        "type": "LAUNCH_SENT",
        "package_name": package_name,
        "sent_count": sent_count,
        "target_count": len(target_ids),
    }))


def _startup_app_is(device_id: str, package_name: str | None) -> bool:
    """True when the device's recorded startup app is this package."""
    if not package_name:
        return False
    entry = devices.get(device_id) or device_registry.get(device_id) or {}
    startup = entry.get("startup_app")
    return isinstance(startup, dict) and startup.get("package_name") == package_name


def _clear_startup_app_record(device_id: str) -> None:
    """Forget a device's startup app after the client cleared it on the device."""
    entry = devices.get(device_id)
    if entry is not None:
        entry["startup_app"] = None
    rec = device_registry.get(device_id)
    if rec is not None:
        rec["startup_app"] = None
    save_registry()
    log.info("Startup app cleared on %s (its package was uninstalled)", device_id)


async def handle_delete_app(admin_ws: web.WebSocketResponse, data: dict):
    """Process a DELETE_APP command from an admin and uninstall on target HMDs (#63).

    The launch-style un-throttled fan-out: nothing is transferred, so there is no
    slot to take. The devices answer individually with DELETE_APP_RESULT, which
    the device loop relays to every admin.
    """
    target_devices: list[str] = data.get("target_devices", [])
    package_name: str = data.get("package_name", "").strip()

    if not package_name:
        await admin_ws.send_str(json.dumps({
            "type": "ERROR",
            "message": "package_name is required",
        }))
        return

    if package_name in PROTECTED_PACKAGES:
        await admin_ws.send_str(json.dumps({
            "type": "ERROR",
            "message": (
                f"{package_name} belongs to STYLY-MDM itself; "
                "use Retire Device to remove the MDM client"
            ),
        }))
        return

    target_ids = resolve_target_ids(target_devices)

    if not target_ids:
        await admin_ws.send_str(json.dumps({
            "type": "ERROR",
            "message": "No matching online devices found",
        }))
        return

    execute_msg = json.dumps({
        "type": "EXECUTE_UNINSTALL",
        "package_name": package_name,
    })

    sent_count = 0
    for did in target_ids:
        entry = devices.get(did)
        if entry:
            try:
                await entry["ws"].send_str(execute_msg)
                sent_count += 1
            except CommandNotAllowedError as error:
                log.warning("Failed to send EXECUTE_UNINSTALL to %s (command denied: %s)", did, error)
            except ConnectionResetError:
                log.warning("Failed to send EXECUTE_UNINSTALL to %s (disconnected)", did)

    log.info("DELETE_APP: sent %s to %d/%d devices", package_name, sent_count, len(target_ids))

    await admin_ws.send_str(json.dumps({
        "type": "DELETE_APP_SENT",
        "package_name": package_name,
        "sent_count": sent_count,
        "target_count": len(target_ids),
    }))


async def handle_reboot_device(admin_ws: web.WebSocketResponse, data: dict):
    """Process a REBOOT_DEVICE command from an admin and reboot target HMDs."""
    await _dispatch_power_command(
        admin_ws, data,
        execute_type="EXECUTE_REBOOT",
        sent_type="REBOOT_SENT",
        label="REBOOT_DEVICE",
    )


async def handle_power_off_device(admin_ws: web.WebSocketResponse, data: dict):
    """Process a POWER_OFF_DEVICE command from an admin and shut down target HMDs."""
    await _dispatch_power_command(
        admin_ws, data,
        execute_type="EXECUTE_POWER_OFF",
        sent_type="POWER_OFF_SENT",
        label="POWER_OFF_DEVICE",
    )


async def _dispatch_power_command(
    admin_ws: web.WebSocketResponse,
    data: dict,
    *,
    execute_type: str,
    sent_type: str,
    label: str,
):
    """Fan a payload-less power command out to the resolved target device sockets.

    Reboot and power-off carry no transfer and no per-device state, so this is
    the un-throttled launch-style fan-out, not the queued install path. The
    device acknowledges receipt with a ``*_RESULT: accepted`` before it invokes
    the SDK call — a successful reboot/shutdown tears the socket down before any
    success frame could flush, so the real success signal is the device going
    offline (and, for reboot, reconnecting), tracked by the connection status.
    """
    target_connections, target_error = _parse_target_connections(data)
    if target_error is not None:
        await admin_ws.send_str(json.dumps({"type": "ERROR", "message": target_error}))
        return

    provisional_mode = target_connections is not None
    if provisional_mode:
        target_count = len(target_connections)
        no_target_message = "No matching eligible provisional connections found"
    else:
        target_devices: list[str] = data.get("target_devices", [])
        target_ids = resolve_target_ids(target_devices)
        target_count = len(target_ids)
        no_target_message = "No matching online devices found"

    if not provisional_mode and not target_ids:
        await admin_ws.send_str(json.dumps({
            "type": "ERROR",
            "message": no_target_message,
        }))
        return

    sent_count = 0
    if provisional_mode:
        for connection_id in target_connections:
            current = _provisional_entry_for_id(connection_id, execute_type)
            if current is None:
                log.warning("Skipped stale provisional connection %s for %s", connection_id, execute_type)
                continue
            ws, _entry = current
            try:
                await ws.send_str(json.dumps({
                    "type": execute_type,
                    "connection_id": connection_id,
                }))
                sent_count += 1
            except CommandNotAllowedError as error:
                log.warning("Failed to send %s to provisional %s (command denied: %s)", execute_type, connection_id, error)
            except ConnectionResetError:
                log.warning("Failed to send %s to provisional %s (disconnected)", execute_type, connection_id)
    else:
        execute_msg = json.dumps({"type": execute_type})
        for did in target_ids:
            entry = devices.get(did)
            if entry:
                try:
                    await entry["ws"].send_str(execute_msg)
                    sent_count += 1
                except CommandNotAllowedError as error:
                    log.warning("Failed to send %s to %s (command denied: %s)", execute_type, did, error)
                except ConnectionResetError:
                    log.warning("Failed to send %s to %s (disconnected)", execute_type, did)

    if provisional_mode and sent_count == 0:
        await admin_ws.send_str(json.dumps({
            "type": "ERROR",
            "message": no_target_message,
        }))
        return

    log.info("%s: sent to %d/%d %s", label, sent_count, target_count,
             "provisional connections" if provisional_mode else "devices")

    response = {
        "type": sent_type,
        "sent_count": sent_count,
        "target_count": target_count,
    }
    if provisional_mode:
        response["target_connections"] = target_connections
    await admin_ws.send_str(json.dumps(response))


async def handle_retire_device(admin_ws: web.WebSocketResponse, data: dict):
    """Process a RETIRE_DEVICE command: tell target clients to uninstall themselves.

    Retiring is remotely irreversible — recovery means physical adb access per
    unit — so the console gates this behind its heaviest confirmation. Only
    online devices can be retired (the uninstall has to run on the device); an
    offline unit must be booted first. Each dispatch carries a fresh
    server-generated correlation id that the client echoes back in
    SELF_UNINSTALL_STARTING, tying announcement and result to this fan-out.
    """
    target_devices: list[str] = data.get("target_devices", [])
    target_ids = resolve_target_ids(target_devices)

    if not target_ids:
        await admin_ws.send_str(json.dumps({
            "type": "ERROR",
            "message": "No matching online devices found",
        }))
        return

    sent_count = 0
    for did in target_ids:
        entry = devices.get(did)
        if entry:
            try:
                await entry["ws"].send_str(json.dumps({
                    "type": "EXECUTE_SELF_UNINSTALL",
                    "correlation_id": uuid.uuid4().hex,
                }))
                sent_count += 1
            except CommandNotAllowedError as error:
                log.warning("Failed to send EXECUTE_SELF_UNINSTALL to %s (command denied: %s)", did, error)
            except ConnectionResetError:
                log.warning("Failed to send EXECUTE_SELF_UNINSTALL to %s (disconnected)", did)

    log.info("RETIRE_DEVICE: sent to %d/%d devices", sent_count, len(target_ids))

    await admin_ws.send_str(json.dumps({
        "type": "RETIRE_SENT",
        "sent_count": sent_count,
        "target_count": len(target_ids),
    }))


async def handle_install_apk(admin_ws: web.WebSocketResponse, data: dict):
    """Process an INSTALL_APK command from an admin and forward to target HMDs.

    The EXECUTE_INSTALL fan-out is throttled: the actual dispatch runs as a
    background job (see _run_install_job) that acquires from the server-wide pool of
    MAX_CONCURRENT_TRANSFERS transfer slots, so a large group does not make every
    device pull the APK from the server at the same instant. This handler validates
    the request, acknowledges it, and returns immediately so the admin can keep
    issuing commands while the (potentially minutes-long) job proceeds.
    """
    target_devices: list[str] = data.get("target_devices", [])
    apk_url: str = data.get("apk_url", "")
    apk_filename: str = data.get("apk_filename", "")
    # Permission grants are an explicit per-distribution choice. Only the JSON
    # boolean true opts in, so missing or malformed values stay side-effect free.
    grant_permissions = data.get("grant_permissions") is True

    if not apk_url:
        await admin_ws.send_str(json.dumps({
            "type": "ERROR",
            "message": "apk_url is required",
        }))
        return

    target_ids = resolve_target_ids(target_devices, allow_legacy=True)

    if not target_ids:
        await admin_ws.send_str(json.dumps({
            "type": "ERROR",
            "message": "No matching online devices found",
        }))
        return

    await admin_ws.send_str(json.dumps({
        "type": "INSTALL_SENT",
        "apk_filename": apk_filename,
        "apk_url": apk_url,
        "target_count": len(target_ids),
        "max_concurrent": MAX_CONCURRENT_TRANSFERS,
    }))

    task = asyncio.create_task(
        _run_install_job(apk_url, apk_filename, target_ids, grant_permissions)
    )
    _transfer_tasks.add(task)
    task.add_done_callback(_transfer_tasks.discard)


async def _run_install_job(
    apk_url: str,
    apk_filename: str,
    target_ids: list[str],
    grant_permissions: bool = False,
):
    """Fan out EXECUTE_INSTALL to target devices with bounded concurrency.

    Dispatch is gated on the server-wide transfer pool, so at most
    MAX_CONCURRENT_TRANSFERS devices are downloading at once across every install
    and push job combined. A device's slot is freed as soon as it reports
    DOWNLOAD_COMPLETE (primary), sends a terminal INSTALL_RESULT (fallback for older
    clients / download-then-fail), disconnects, or hits the per-device timeout.
    Aggregate progress is broadcast to all admins as INSTALL_PROGRESS so the console
    can show queued / in-progress / done counts, and each device's own transition is
    broadcast as INSTALL_DEVICE_STATE so the console can label its row waiting /
    transferring / installing rather than showing the whole target set as if it were
    installing at once.
    """
    timeout = TRANSFER_TIMEOUT
    total = len(target_ids)
    loop = asyncio.get_running_loop()
    sem = transfer_slots()

    execute_payload = {
        "type": "EXECUTE_INSTALL",
        "apk_url": apk_url,
        "apk_filename": apk_filename,
        "grant_permissions": grant_permissions,
    }
    # Reference hashes of the file being dispatched, so the client can verify the
    # download before invoking the installer (#39). Hashed once per job, not per
    # device. Absent when the APK is not a local upload — see apk_hashes_for.
    hashes = await apk_hashes_for(apk_filename)
    if hashes:
        execute_payload.update(hashes)
    execute_msg = json.dumps(execute_payload)

    # Job-local progress counters. The invariant
    #   total == queued + transferring + transferred + failed
    # holds after every transition below (single-threaded event loop, so no lock).
    counts = {"queued": total, "transferring": 0, "transferred": 0, "failed": 0}

    async def broadcast_progress(done: bool = False):
        await forward_to_admins({
            "type": "INSTALL_PROGRESS",
            "apk_filename": apk_filename,
            "apk_url": apk_url,
            "total": total,
            "queued": counts["queued"],
            "transferring": counts["transferring"],
            "transferred": counts["transferred"],
            "failed": counts["failed"],
            "done": done,
        })

    async def fail_one(device_id: str, detail: str):
        counts["failed"] += 1
        await broadcast_install_state([device_id], "fail", apk_filename, detail)
        await broadcast_progress()

    async def dispatch_one(device_id: str):
        # The semaphore IS the concurrency cap: at most MAX_CONCURRENT_TRANSFERS
        # coroutines hold it at once — server-wide, across every transfer job — so at
        # most that many downloads are live.
        async with sem:
            counts["queued"] -= 1
            entry = devices.get(device_id)
            if not command_allowed(entry, "EXECUTE_INSTALL"):
                # Went offline (or never online) before its turn — do not hold a
                # slot waiting for a device that cannot download.
                await fail_one(device_id, "Device is offline or still registering")
                return
            try:
                await entry["ws"].send_str(execute_msg)
            except Exception as e:
                # Any send failure (disconnect mid-fan-out, closing transport) is a
                # failed dispatch; the semaphore is freed by the async-with on exit.
                log.warning("Failed to send EXECUTE_INSTALL to %s: %s", device_id, e)
                await fail_one(device_id, "Failed to send the install command")
                return

            # Remember exactly what we dispatched, so a self-update this device may
            # announce next verifies against these bytes (see last_install_dispatch).
            last_install_dispatch[device_id] = {
                "apk_filename": apk_filename,
                "full_sha256": (hashes or {}).get("full_sha256"),
                "cd_sha256": (hashes or {}).get("cd_sha256"),
            }

            counts["transferring"] += 1
            key = (device_id, TASK_INSTALL)
            fut: "asyncio.Future[str]" = loop.create_future()
            pending_transfers[key] = fut
            try:
                await broadcast_install_state([device_id], "transferring", apk_filename)
                await broadcast_progress()
                reason = await asyncio.wait_for(fut, timeout)
                counts["transferred"] += 1
                log.info("Transfer slot released for %s (%s)", device_id, reason)
                # The installing state is announced by the DOWNLOAD_COMPLETE handler,
                # and success/fail by the forwarded INSTALL_RESULT, so nothing to emit
                # here: doing so would race those messages.
            except asyncio.TimeoutError:
                counts["failed"] += 1
                log.warning(
                    "Transfer slot timeout for %s after %.0fs; releasing to keep the queue moving",
                    device_id, timeout,
                )
                await broadcast_install_state(
                    [device_id], "fail", apk_filename, "Transfer timed out",
                )
            except Exception:
                # Never let one device's failure abort the whole job; keep the
                # invariant (this device counts as failed, not lost).
                counts["failed"] += 1
                log.exception("Unexpected error awaiting transfer completion for %s", device_id)
                await broadcast_install_state(
                    [device_id], "fail", apk_filename, "Transfer failed",
                )
            finally:
                # Remove only our own future — a later job targeting the same
                # device may already have replaced the entry.
                if pending_transfers.get(key) is fut:
                    del pending_transfers[key]
                counts["transferring"] -= 1
            await broadcast_progress()

    log.info(
        "INSTALL_APK: dispatching %s to %d device(s), max %d concurrent transfer(s) server-wide",
        apk_filename or apk_url, total, MAX_CONCURRENT_TRANSFERS,
    )
    try:
        # Every target starts out waiting for a slot. One batched message keeps a
        # large group from costing one broadcast per device before work begins.
        await broadcast_install_state(target_ids, "queued", apk_filename)
        await broadcast_progress()
        # return_exceptions=True so an unexpected failure in one dispatch never
        # prevents the siblings from finishing or the terminal progress below.
        await asyncio.gather(*(dispatch_one(did) for did in target_ids), return_exceptions=True)
    finally:
        await broadcast_progress(done=True)
    log.info(
        "INSTALL_APK: %s finished — %d transferred, %d failed/timed out of %d",
        apk_filename or apk_url, counts["transferred"], counts["failed"], total,
    )


async def handle_push_files(admin_ws: web.WebSocketResponse, _data: dict):
    """Reject the retired identity-less PUSH_FILES command.

    Push/Sync now requires a durable job ID so upload, transfer, retry, and cancellation
    share one persisted lifecycle. Push-v1 frames with a job_id are consumed by PushRuntime
    before they reach this legacy server handler.
    """
    await admin_ws.send_str(json.dumps({
        "type": "ERROR",
        "message": (
            "Push/Sync requires a job_id. Create a job through /api/push-jobs, "
            "upload to its upload_url, then send PUSH_FILES with that job_id."
        ),
    }))


# ---------------------------------------------------------------------------
# Integrity verification (issue #37) — relay only; no hashing on the server.
# The reference is computed client-side in the browser (or via `styly-mdm hash`)
# and the match/mismatch comparison happens in the browser. The server just fans
# EXECUTE_VERIFY_* out to devices, exactly like INSTALL_APK, and forwards each
# device's VERIFY_*_RESULT back to the admins (see the device forward set above).
# ---------------------------------------------------------------------------

async def _fanout_execute(
    admin_ws: web.WebSocketResponse,
    target_devices: list[str],
    execute_msg: str,
    verb: str,
) -> tuple[int, int] | None:
    """Send an already-serialized EXECUTE_* message to the resolved online targets.

    Returns (sent_count, target_count), or None (after sending an ERROR to the admin)
    when no online target matched.
    """
    target_ids = resolve_target_ids(target_devices)
    if not target_ids:
        await admin_ws.send_str(json.dumps({
            "type": "ERROR",
            "message": "No matching online devices found",
        }))
        return None

    sent_count = 0
    for did in target_ids:
        entry = devices.get(did)
        if entry:
            try:
                await entry["ws"].send_str(execute_msg)
                sent_count += 1
            except CommandNotAllowedError as error:
                log.warning("Failed to send %s to %s (command denied: %s)", verb, did, error)
            except ConnectionResetError:
                log.warning("Failed to send %s to %s (disconnected)", verb, did)

    return sent_count, len(target_ids)


async def handle_verify_apk(admin_ws: web.WebSocketResponse, data: dict):
    """Forward a VERIFY_APK command to target HMDs (mirrors handle_install_apk).

    VERIFY_APK carries only {target_devices, package_name}; the local reference
    (size + Central-Directory digest) never leaves the browser.
    """
    package_name: str = data.get("package_name", "")
    if not package_name:
        await admin_ws.send_str(json.dumps({
            "type": "ERROR",
            "message": "package_name is required",
        }))
        return

    execute_msg = json.dumps({
        "type": "EXECUTE_VERIFY_APK",
        "package_name": package_name,
    })
    result = await _fanout_execute(
        admin_ws, data.get("target_devices", []), execute_msg, "EXECUTE_VERIFY_APK"
    )
    if result is None:
        return
    sent_count, target_count = result
    log.info("VERIFY_APK: sent %s to %d/%d devices", package_name, sent_count, target_count)

    await admin_ws.send_str(json.dumps({
        "type": "VERIFY_SENT",
        "package_name": package_name,
        "sent_count": sent_count,
        "target_count": target_count,
    }))


def is_syntactically_safe_verify_path(path: str) -> bool:
    """Light syntactic guard for a device directory path (VERIFY_DIR).

    Verification only reads, so this is advisory; the device performs the
    authoritative canonical check that the path stays within shared external
    storage. Here we just reject the obviously-wrong: empty, relative, or
    containing a `..` traversal component.
    """
    if not path or not path.startswith("/"):
        return False
    parts = [p for p in path.split("/") if p]
    return ".." not in parts


async def handle_verify_dir(admin_ws: web.WebSocketResponse, data: dict):
    """Forward a VERIFY_DIR command to target HMDs.

    VERIFY_DIR carries only {target_devices, path}; the local reference
    (manifest + tree hash) never leaves the browser.
    """
    path: str = data.get("path", "")
    if not is_syntactically_safe_verify_path(path):
        await admin_ws.send_str(json.dumps({
            "type": "ERROR",
            "message": "A valid absolute path without '..' is required",
        }))
        return

    execute_msg = json.dumps({
        "type": "EXECUTE_VERIFY_DIR",
        "path": path,
    })
    result = await _fanout_execute(
        admin_ws, data.get("target_devices", []), execute_msg, "EXECUTE_VERIFY_DIR"
    )
    if result is None:
        return
    sent_count, target_count = result
    log.info("VERIFY_DIR: sent %s to %d/%d devices", path, sent_count, target_count)

    await admin_ws.send_str(json.dumps({
        "type": "VERIFY_DIR_SENT",
        "path": path,
        "sent_count": sent_count,
        "target_count": target_count,
    }))


# ---------------------------------------------------------------------------
# APK upload handler
# ---------------------------------------------------------------------------

async def upload_apk_handler(request: web.Request) -> web.Response:
    """Accept an APK upload and return the LAN-accessible download URL."""
    try:
        reader = await request.multipart()
    except Exception as e:
        return web.json_response({"error": f"Invalid multipart request: {e}"}, status=400)

    field = await reader.next()
    if field is None or field.name != "apk":
        return web.json_response({"error": "multipart field 'apk' is required"}, status=400)

    safe_name = sanitize_apk_filename(field.filename)
    if safe_name is None:
        return web.json_response({"error": "Uploaded file must have a .apk extension"}, status=400)

    APK_DIR.mkdir(parents=True, exist_ok=True)
    destination = unique_apk_path(safe_name)
    size = 0

    try:
        with destination.open("wb") as f:
            while True:
                chunk = await field.read_chunk(size=1024 * 1024)
                if not chunk:
                    break
                size += len(chunk)
                if size > MAX_APK_SIZE:
                    break
                f.write(chunk)
    except Exception as e:
        destination.unlink(missing_ok=True)
        log.exception("Failed to store uploaded APK")
        return web.json_response({"error": f"Failed to store APK: {e}"}, status=500)

    # Windows can delete the partial upload only after its handle closes.
    if size > MAX_APK_SIZE:
        destination.unlink(missing_ok=True)
        return web.json_response({"error": f"APK exceeds {MAX_APK_SIZE_GIB} GiB limit"}, status=413)

    if size == 0:
        destination.unlink(missing_ok=True)
        return web.json_response({"error": "Uploaded APK is empty"}, status=400)

    download_url = URL.build(
        scheme=request.scheme, authority=request.host, path=f"/apks/{destination.name}")
    try:
        loopback = ip_address(download_url.host).is_loopback
    except ValueError:
        loopback = download_url.host in {"localhost", "localhost."}
    if loopback:
        # Headsets cannot reach the server through their own loopback address.
        # Hostname resolution can block; keep it off the WebSocket event loop.
        addresses = await asyncio.to_thread(get_local_ip_addresses)
        if len(addresses) == 1:
            download_url = download_url.with_host(addresses[0])
    apk_url = str(download_url)
    log.info("Uploaded APK: %s (%d bytes)", destination.name, size)

    # A freshly uploaded client APK may be the newest one — refresh the console's
    # per-device Update buttons for every admin, not just the uploader.
    await forward_to_admins(client_apk_info_payload())

    return web.json_response({
        "apk_filename": destination.name,
        "apk_url": apk_url,
        "size": size,
    })


# ---------------------------------------------------------------------------
# Retired standalone bundle upload endpoint
# ---------------------------------------------------------------------------

async def upload_bundle_handler(_request: web.Request) -> web.Response:
    """Reject the retired standalone bundle upload endpoint without reading its body."""
    return web.json_response({
        "error": (
            "The standalone bundle upload endpoint is retired. Create a Push job through "
            "/api/push-jobs and upload its files to the returned upload_url."
        ),
    }, status=410)


async def handle_set_startup_app(admin_ws: web.WebSocketResponse, data: dict):
    """Process a SET_STARTUP_APP command from an admin and forward to target HMDs."""
    target_devices: list[str] = data.get("target_devices", [])
    package_name: str = data.get("package_name", "")
    extra_data: str = data.get("extra_data", "")

    if not package_name:
        await _send_admin_frames(admin_ws, [json.dumps({
            "type": "ERROR",
            "message": "package_name is required for SET_STARTUP_APP",
        })])
        return

    target_ids = resolve_target_ids(target_devices)

    if not target_ids:
        await _send_admin_frames(admin_ws, [json.dumps({
            "type": "ERROR",
            "message": "No matching online devices found",
        })])
        return

    set_msg = json.dumps({
        "type": "SET_STARTUP_APP",
        "package_name": package_name,
        "extra": extra_data,
    })

    sent_count = 0
    for did in target_ids:
        entry = devices.get(did)
        if entry:
            try:
                await entry["ws"].send_str(set_msg)
                sent_count += 1
                # Update server-side record
                entry["startup_app"] = {
                    "package_name": package_name,
                    "extra": extra_data,
                }
                rec = device_registry.get(did)
                if rec is not None:
                    rec["startup_app"] = entry["startup_app"]
            except CommandNotAllowedError as error:
                log.warning("Failed to send SET_STARTUP_APP to %s (command denied: %s)", did, error)
            except ConnectionResetError:
                log.warning("Failed to send SET_STARTUP_APP to %s (disconnected)", did)

    admin_frames = []
    if not save_registry():
        admin_frames.append(json.dumps({
            "type": "ERROR",
            "message": "The startup app was sent but could not be saved on the server",
        }))
    log.info("SET_STARTUP_APP: %s to %d/%d devices", package_name, sent_count, len(target_ids))

    admin_frames.append(json.dumps({
        "type": "SET_STARTUP_APP_SENT",
        "package_name": package_name,
        "sent_count": sent_count,
        "target_count": len(target_ids),
    }))
    await _send_admin_frames(admin_ws, admin_frames)

    await broadcast_device_list()


async def handle_clear_startup_app(admin_ws: web.WebSocketResponse, data: dict):
    """Process a CLEAR_STARTUP_APP command from an admin and forward to target HMDs."""
    target_devices: list[str] = data.get("target_devices", [])

    target_ids = resolve_target_ids(target_devices)

    if not target_ids:
        await _send_admin_frames(admin_ws, [json.dumps({
            "type": "ERROR",
            "message": "No matching online devices found",
        })])
        return

    clear_msg = json.dumps({"type": "CLEAR_STARTUP_APP"})

    sent_count = 0
    for did in target_ids:
        entry = devices.get(did)
        if entry:
            try:
                await entry["ws"].send_str(clear_msg)
                sent_count += 1
                entry["startup_app"] = None
                rec = device_registry.get(did)
                if rec is not None:
                    rec["startup_app"] = None
            except CommandNotAllowedError as error:
                log.warning("Failed to send CLEAR_STARTUP_APP to %s (command denied: %s)", did, error)
            except ConnectionResetError:
                log.warning("Failed to send CLEAR_STARTUP_APP to %s (disconnected)", did)

    admin_frames = []
    if not save_registry():
        admin_frames.append(json.dumps({
            "type": "ERROR",
            "message": "The startup app was cleared but the change could not be saved on the server",
        }))
    log.info("CLEAR_STARTUP_APP: sent to %d/%d devices", sent_count, len(target_ids))

    admin_frames.append(json.dumps({
        "type": "CLEAR_STARTUP_APP_SENT",
        "sent_count": sent_count,
        "target_count": len(target_ids),
    }))
    await _send_admin_frames(admin_ws, admin_frames)

    await broadcast_device_list()


# ---------------------------------------------------------------------------
# UDP Discovery Responder
# ---------------------------------------------------------------------------

# Discovery port can be overridden so a development server can run on the same
# LAN as production without the two stealing each other's clients. Defaults to
# the production port when MDM_DISCOVERY_PORT is unset.
DISCOVERY_PORT = int(os.environ.get("MDM_DISCOVERY_PORT", "7071"))
DISCOVERY_REQUEST = b"STYLYMDM_DISCOVER"


def source_ip_for(peer: str) -> str | None:
    """Return the local IPv4 the kernel would use to reach ``peer``, or None.

    A connected UDP socket sends nothing — ``connect()`` only consults the routing
    table — so this is a cheap, side-effect-free way to ask "which of my interfaces
    faces this device?". That question is the whole point: a machine with several
    interfaces (Wi-Fi plus an unplugged Ethernet holding a self-assigned
    169.254.x.x, or Windows ICS alongside an uplink NIC) has no single "own" IP,
    and the right answer differs per requester.
    """
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect((peer, 9))
            ip = s.getsockname()[0]
    except OSError:
        return None
    return ip if ip and not ip.startswith("127.") else None


class _UdpDiscoveryProtocol(asyncio.DatagramProtocol):
    """Responds to UDP broadcast discovery requests with the server's WebSocket URL."""

    def __init__(self, ws_port: int, ip_addresses: list[str]):
        self._ws_port = ws_port
        self._ip_addresses = ip_addresses

    def connection_made(self, transport: asyncio.DatagramTransport):
        self._transport = transport

    def datagram_received(self, data: bytes, addr: tuple[str, int]):
        if data.strip() == DISCOVERY_REQUEST:
            # Answer with the address on the interface facing *this* requester. The
            # startup-time list is only a fallback: it is fixed at boot and cannot
            # know which network a device broadcast from.
            server_ip = source_ip_for(addr[0])
            if server_ip is None:
                server_ip = self._ip_addresses[0] if self._ip_addresses else "0.0.0.0"
            response = json.dumps({
                "service": "stylymdm",
                "ws_url": f"ws://{server_ip}:{self._ws_port}/ws/device",
                "version": "1.0",
            }).encode("utf-8")
            self._transport.sendto(response, addr)
            log.info("Discovery request from %s:%d -> responded with ws://%s:%d",
                     addr[0], addr[1], server_ip, self._ws_port)


async def start_discovery_responder(ws_port: int, ip_addresses: list[str]):
    """Start the UDP discovery responder as an asyncio task."""
    loop = asyncio.get_running_loop()
    transport, _ = await loop.create_datagram_endpoint(
        lambda: _UdpDiscoveryProtocol(ws_port, ip_addresses),
        local_addr=("0.0.0.0", DISCOVERY_PORT),
        family=socket.AF_INET,
        allow_broadcast=True,
    )
    log.info("UDP discovery responder listening on port %d", DISCOVERY_PORT)
    return transport


def probe_existing_server(timeout: float = 1.0) -> str | None:
    """Return the IP of another STYLY-MDM server already answering discovery
    requests on ``DISCOVERY_PORT``, or ``None`` if none responds.

    Broadcasts a single discovery request and waits up to ``timeout`` seconds for
    a valid ``stylymdm`` reply. Called before this process binds its own discovery
    responder, so any reply can only come from a *different* server (elsewhere on
    the LAN or a second instance on this host). The returned value is the
    responder's packet source IP (``addr[0]``) -- its real network identity,
    which is more reliable than the advertised ``ws_url``.

    A bind-and-catch check would only catch a same-host second instance; the
    cross-machine duplicate this guards against is only observable by putting a
    packet on the wire.

    Best-effort: two servers starting at the same instant may both probe before
    either responder is listening and miss each other. Never raises -- any socket
    failure returns ``None`` so a probe problem cannot block startup.
    """
    deadline = time.monotonic() + timeout
    sock: socket.socket | None = None
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.sendto(DISCOVERY_REQUEST, ("<broadcast>", DISCOVERY_PORT))
        # Keep reading until the deadline so a stray unrelated packet on the port
        # does not mask a real server's reply. The per-recv timeout shrinks toward
        # the deadline, bounding total probe time to ``timeout``.
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return None
            sock.settimeout(remaining)
            data, addr = sock.recvfrom(1024)
            try:
                payload = json.loads(data.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError):
                continue  # not a STYLY-MDM reply; keep listening until the deadline
            if isinstance(payload, dict) and payload.get("service") == "stylymdm":
                return addr[0]
    except socket.timeout:
        return None
    except OSError as exc:
        log.debug("Discovery probe skipped: %s", exc)
        return None
    finally:
        if sock is not None:
            sock.close()


# ---------------------------------------------------------------------------
# Application setup
# ---------------------------------------------------------------------------

def create_app() -> web.Application:
    # Ensure the writable data directory exists before loading/saving the registry.
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    load_registry()
    # The streamed APK route enforces its larger limit independently.
    app = web.Application(
        middlewares=[_guard_management_request],
        client_max_size=MAX_BUNDLE_SIZE + 10 * 1024 * 1024)
    app.cleanup_ctx.append(recording_controls.lifecycle)
    app.on_cleanup.append(browser_control.close)

    app[_ADMIN_HOSTS] = _configured_admin_hosts()
    app[_LOGGED_REJECTED_HOSTS] = set()
    app[_CONFIGURATION_PUBLICATIONS] = set()
    app[_DEVICE_REGISTRATION_GATES] = defaultdict(_DeviceRegistrationGate)
    app.cleanup_ctx.append(_map_staging_cleanup)
    app.on_cleanup.append(_stop_configuration_publications)
    app.on_cleanup.append(_flush_telemetry)
    app.router.add_get("/ws/device", device_ws_handler)
    app.router.add_get("/ws/admin", admin_ws_handler)
    app.router.add_get("/api/packages", package_catalog_handler)
    app.router.add_post("/api/packages", package_create_handler)
    app.router.add_get("/api/packages/{package_id}", package_handler)
    app.router.add_patch("/api/packages/{package_id}", package_handler)
    app.router.add_delete("/api/packages/{package_id}", package_handler)
    app.router.add_post("/api/packages/{source_id}/duplicate", package_create_handler)
    app.router.add_post("/api/packages/{package_id}/save-and-deploy", package_save_and_deploy_handler)
    app.router.add_get("/api/group-package/deploy", group_package_deploy_handler)
    app.router.add_post("/api/group-package/deploy", group_package_deploy_handler)
    app.router.add_post("/api/package-retry", package_retry_handler)
    app.router.add_get("/api/lbe-maps", lbe_maps_handler)
    app.router.add_post("/api/lbe-maps", lbe_maps_handler)
    app.router.add_get(r"/api/lbe-maps/{sha256:[0-9a-f]{64}}/download", lbe_map_download_handler,
                       name="device_lbe_download")
    app.router.add_post("/api/apks", upload_apk_handler)
    app.router.add_post("/api/bundles", upload_bundle_handler)

    # Static files are shipped inside the package (styly_mdm/static/), so this
    # resolves both from source and when installed. It is read-only package data
    # and is never created at runtime.
    static_dir = Path(__file__).parent / "static"

    # Serve index.html at the root path so "/" loads the MDM console
    async def root_handler(_request: web.Request) -> web.FileResponse:
        return web.FileResponse(static_dir / "index.html")

    app.router.add_get("/", root_handler)
    app.router.add_static("/static", static_dir)

    APK_DIR.mkdir(parents=True, exist_ok=True)
    seed_bundled_client_apk()
    app.router.add_static("/apks", APK_DIR)

    return app


def get_local_ip_addresses() -> list[str]:
    """Return this machine's usable non-loopback IPv4 addresses.

    Feeds the startup banner, discovery fallback, and loopback APK upload URLs.
    Link-local (169.254.0.0/16) addresses are dropped: they are self-assigned to interfaces
    that failed DHCP — an unplugged Ethernet port or a Thunderbolt bridge — so they
    are never reachable from a device on the real LAN. Advertising one to a client
    is strictly worse than advertising nothing.
    """
    addresses: list[str] = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and not ip.startswith("169.254."):
                addresses.append(ip)
    except OSError:
        pass
    # Deduplicate while preserving order
    return list(dict.fromkeys(addresses))


def _apply_data_dir(path: str) -> None:
    """Point the writable data directory (and its derived paths) at ``path``.

    Called from main() when --data-dir is passed. Reassigns the module globals so
    create_app() and the upload/registry handlers pick up the new location.
    """
    global DATA_DIR, APK_DIR, BUNDLE_DIR, REGISTRY_PATH
    DATA_DIR = Path(path).resolve()
    APK_DIR = DATA_DIR / "apks"
    BUNDLE_DIR = DATA_DIR / "bundles"
    REGISTRY_PATH = DATA_DIR / "device_registry.json"


async def run_server(port: int | None = None):
    # WebSocket port is overridable (MDM_WS_PORT / --port) so a development server
    # can run alongside production on the same machine; the discovery response
    # advertises this port, so clients follow it automatically.
    if port is None:
        port = int(os.environ.get("MDM_WS_PORT", "7070"))
    app = create_app()
    ip_addresses = get_local_ip_addresses()

    # Imported lazily to avoid a circular import: __init__ defines __version__ but
    # also imports this module. setuptools_scm reports "0.0.0" from a checkout with
    # no tags (or an install outside a git tree); label that so the log never reads
    # like a real release.
    from . import __version__
    version_label = f"{__version__} (untagged)" if __version__ == "0.0.0" else __version__
    log.info("Starting STYLY-MDM server v%s on port %d", version_label, port)
    if ip_addresses:
        for ip in ip_addresses:
            log.info("  Server running at http://%s:%d", ip, port)
    else:
        log.info("  Server running at http://localhost:%d", port)

    # Data-dir paths are CWD-relative by default (see DATA_DIR), so log the resolved
    # locations to make "where does this write" unambiguous at a glance.
    log.info("Configuration:")
    log.info("  Data directory:   %s", DATA_DIR)
    log.info("  APK directory:    %s", APK_DIR)
    log.info("  Device registry:  %s", REGISTRY_PATH)
    log.info("  WebSocket port:   %d", port)
    log.info("  Discovery port:   %d", DISCOVERY_PORT)

    # Start UDP discovery responder alongside the HTTP server
    discovery_transport = await start_discovery_responder(port, ip_addresses)

    runner = web.AppRunner(app)
    await runner.setup()
    site = web.TCPSite(runner, "0.0.0.0", port)
    await site.start()

    try:
        await asyncio.Event().wait()
    finally:
        discovery_transport.close()
        await runner.cleanup()


def run_hash_cli(path: str, manifest_cap: int | None) -> int:
    """`styly-mdm hash <path>`: print a local integrity reference as JSON.

    A file is treated as an APK/ZIP (size + Central-Directory digest); a directory
    is walked into a manifest + tree hash. This is the deterministic, large-tree
    reference the console compares device results against (issue #37), and it runs
    on the machine that holds the tree — which may differ from the server host.
    The tree is never uploaded.
    """
    from . import integrity

    if os.path.isdir(path):
        result = integrity.dir_manifest(path, manifest_entry_cap=manifest_cap)
    elif os.path.isfile(path):
        try:
            size, cd_sha256 = integrity.apk_cd_digest(path)
        except integrity.Zip64UnsupportedError:
            print("error: zip64 archives are not supported", file=sys.stderr)
            return 1
        except ValueError as e:
            print(f"error: {e}", file=sys.stderr)
            return 1
        result = {"size": size, "cd_sha256": cd_sha256}
    else:
        print(f"error: no such file or directory: {path}", file=sys.stderr)
        return 1

    print(json.dumps(result, ensure_ascii=False))
    return 0


def main():
    parser = argparse.ArgumentParser(
        prog="styly-mdm",
        description="STYLY-MDM control server (WebSocket + web console + LAN discovery).",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=None,
        help="HTTP/WebSocket port (default: $MDM_WS_PORT or 7070).",
    )
    parser.add_argument(
        "--data-dir",
        default=None,
        help="Directory for uploaded APKs and the device registry "
        "(default: $MDM_DATA_DIR or the current directory).",
    )
    parser.add_argument(
        "--max-concurrent-transfers",
        type=int,
        default=None,
        help="Max simultaneous device downloads server-wide, across all install "
        "and push jobs plus LBE map downloads (default: $MDM_MAX_CONCURRENT_TRANSFERS or 5).",
    )
    subparsers = parser.add_subparsers(dest="command")
    hash_parser = subparsers.add_parser(
        "hash",
        help="Compute a local integrity reference (APK CD-digest or directory "
        "tree hash) and print it as JSON. Nothing is uploaded.",
    )
    hash_parser.add_argument("path", help="Path to an .apk file or a directory.")
    hash_parser.add_argument(
        "--manifest-cap",
        type=int,
        default=None,
        help="For a directory, omit the per-file manifest when it has more than "
        "this many entries (tree_hash is always printed).",
    )
    args = parser.parse_args()

    if args.command == "hash":
        raise SystemExit(run_hash_cli(args.path, args.manifest_cap))

    if args.data_dir is not None:
        _apply_data_dir(args.data_dir)
    if args.max_concurrent_transfers is not None:
        global MAX_CONCURRENT_TRANSFERS
        MAX_CONCURRENT_TRANSFERS = max(1, args.max_concurrent_transfers)

    # Refuse to start if another STYLY-MDM server is already answering discovery
    # requests on this LAN's discovery port. Clients take the first responder, so
    # two servers on the same port would split devices between them
    # nondeterministically. Run a dev server alongside production by giving it a
    # different MDM_DISCOVERY_PORT instead.
    existing_ip = probe_existing_server()
    if existing_ip is not None:
        log.error(
            "Another STYLY-MDM server is already running on this network and "
            "responding on discovery port %d (from %s). Refusing to start so "
            "devices cannot connect to the wrong server. Stop the other server, "
            "or set MDM_DISCOVERY_PORT to a different value to run alongside it.",
            DISCOVERY_PORT,
            existing_ip,
        )
        raise SystemExit(1)

    asyncio.run(run_server(port=args.port))


if __name__ == "__main__":
    main()
