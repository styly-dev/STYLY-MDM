"""Immutable artifact publication and job-owned upload workspace helpers."""

from __future__ import annotations

import hashlib
import logging
import os
import shutil
import stat
import uuid
from collections.abc import Mapping
from pathlib import Path

log = logging.getLogger("stylymdm.push.artifacts")
MANIFEST_PROTOCOL_MAX_METADATA_BYTES = 16 * 1024 * 1024


def read_verified_manifest(path: Path, expected_sha256: str) -> bytes | None:
    """Read only a bounded manifest whose exact bytes match the stored identity.

    Return None when the manifest is missing or wrong. Other read errors propagate
    because they say nothing about the stored bytes.
    """
    try:
        with path.open("rb") as handle:
            data = handle.read(MANIFEST_PROTOCOL_MAX_METADATA_BYTES + 1)
    except (FileNotFoundError, NotADirectoryError):
        return None
    except OSError:
        # Opening a directory fails with a different error on Windows and POSIX.
        if path.is_dir():
            return None
        raise
    if len(data) > MANIFEST_PROTOCOL_MAX_METADATA_BYTES:
        return None
    return data if hashlib.sha256(data).hexdigest() == expected_sha256 else None


def is_file_of_size(path: Path, size: int) -> bool:
    """Return False only for a missing or wrong file. Other read errors propagate."""
    try:
        info = path.stat()
    except (FileNotFoundError, NotADirectoryError):
        return False
    return stat.S_ISREG(info.st_mode) and info.st_size == size


def strong_etag(sha256: str) -> str:
    """Return the wire representation of the artifact's strong validator."""

    # The digest is calculated from the published bytes and therefore is a strong
    # validator.  Keep the quotes here (rather than at each HTTP call site) so
    # snapshots and commands cannot accidentally expose a weak/bare validator.
    return f'"{sha256}"'


def _artifact_child(resolved_parent: Path, name: object) -> Path:
    if not isinstance(name, str) or name in {"", ".", ".."} or Path(name).name != name:
        raise ValueError("invalid artifact storage name")
    return resolved_parent / name


def _resolve_within_parent(path: Path) -> Path:
    resolved = path.resolve()
    if resolved.parent != path.parent:
        raise ValueError("artifact path escapes its parent directory")
    return resolved


def resolve_artifact_child(resolved_parent: Path, name: object) -> Path:
    path = _artifact_child(resolved_parent, name)
    if path.is_symlink():
        raise ValueError("artifact path is a symbolic link")
    return _resolve_within_parent(path)


def artifact_child_for_removal(resolved_parent: Path, name: object) -> Path:
    """Keep the original name so cleanup unlinks a symlink without following it."""
    path = _artifact_child(resolved_parent, name)
    if not path.is_symlink():
        _resolve_within_parent(path)
    return path


def artifact_data_path(root: Path, record: Mapping[str, object]) -> Path:
    artifact_format = record.get("artifact_format", "zip")
    if artifact_format not in {"zip", "push_manifest_v1"}:
        raise ValueError("unsupported artifact format")
    path = resolve_artifact_child(root.resolve(), record.get("storage_name"))
    if artifact_format == "push_manifest_v1":
        return resolve_artifact_child(path, "data")
    return path


def artifact_manifest_path(root: Path, record: Mapping[str, object]) -> Path:
    if record.get("artifact_format") != "push_manifest_v1":
        raise ValueError("artifact does not use the manifest stream")
    directory = resolve_artifact_child(root.resolve(), record.get("storage_name"))
    return resolve_artifact_child(directory, "manifest.json")


class ArtifactStore:
    def __init__(self, data_dir: Path) -> None:
        self.data_dir = Path(data_dir)
        self.work_root = self.data_dir / "push-work"
        self.artifact_root = self.data_dir / "push-artifacts"
        self.work_root.mkdir(parents=True, exist_ok=True)
        self.artifact_root.mkdir(parents=True, exist_ok=True)

    @staticmethod
    def _uuid_key(value: str) -> str:
        parsed = uuid.UUID(value)
        if parsed.version != 4:
            raise ValueError("path identity must be UUIDv4")
        return str(parsed)

    def work_dir(self, job_id: str) -> Path:
        path = self.work_root / self._uuid_key(job_id)
        path.mkdir(parents=True, exist_ok=True)
        return path

    def cleanup_work(self, job_id: str) -> None:
        path = self.work_root / self._uuid_key(job_id)
        shutil.rmtree(path, ignore_errors=False)

    def cleanup_work_best_effort(self, job_id: str) -> None:
        try:
            self.cleanup_work(job_id)
        except FileNotFoundError:
            return
        except (OSError, ValueError):
            # The lifecycle result is already committed. Cleanup is observable but
            # never allowed to rewrite that canonical outcome.
            log.exception("Could not clean owned Push/Sync work directory for %s", job_id)

    def publish_manifest_stream(
        self,
        job_id: str,
        part_path: Path,
        manifest: bytes,
        display_filename: str,
        entry_count: int,
        expected_bytes: int,
    ) -> dict[str, object]:
        """Publish a blob and its manifest as one immutable directory."""
        self._uuid_key(job_id)
        if not part_path.is_file():
            raise FileNotFoundError(part_path)
        artifact_id = str(uuid.uuid4())
        storage_name = artifact_id
        destination = self.artifact_root / storage_name
        pending = self.artifact_root / f".{artifact_id}.pending"
        pending.mkdir()
        try:
            blob_path = pending / "data"
            os.replace(part_path, blob_path)
            with blob_path.open("r+b") as handle:
                os.fsync(handle.fileno())
            manifest_path = pending / "manifest.json"
            with manifest_path.open("xb") as handle:
                handle.write(manifest)
                handle.flush()
                os.fsync(handle.fileno())
            byte_size = blob_path.stat().st_size
            if byte_size != expected_bytes:
                raise ValueError("data length differs from the uploaded total")
            manifest_sha256 = hashlib.sha256(manifest).hexdigest()
            if destination.exists():
                raise FileExistsError(destination)
            self._fsync_dir(pending)
            os.replace(pending, destination)
            self._fsync_dir(self.artifact_root)
            return {
                "artifact_id": artifact_id,
                "storage_name": storage_name,
                "display_filename": display_filename,
                "byte_size": byte_size,
                "sha256": manifest_sha256,
                "entry_count": entry_count,
                "path": destination,
                "artifact_format": "push_manifest_v1",
            }
        except BaseException:
            shutil.rmtree(pending, ignore_errors=True)
            raise

    def path_for_record(self, record: dict[str, object]) -> Path:
        return artifact_data_path(self.artifact_root, record)

    def manifest_path_for_record(self, record: dict[str, object]) -> Path:
        return artifact_manifest_path(self.artifact_root, record)

    @staticmethod
    def remove_artifact(root: Path, storage_name: str) -> bool:
        """Remove an orphan or expired artifact. Report only actual removals."""
        path = artifact_child_for_removal(root.resolve(), storage_name)
        try:
            if not path.is_symlink() and path.is_dir():
                shutil.rmtree(path)
            else:
                path.unlink()
        except FileNotFoundError:
            return False
        return True

    @staticmethod
    def _fsync_dir(path: Path) -> None:
        # CPython does not expose a portable directory handle on Windows. The file
        # itself is fsynced above; POSIX additionally persists the directory rename.
        if os.name == "nt":
            return
        flags = os.O_RDONLY
        if hasattr(os, "O_DIRECTORY"):
            flags |= os.O_DIRECTORY
        fd = os.open(path, flags)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)
