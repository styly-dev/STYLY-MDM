"""Immutable artifact publication and job-owned upload workspace helpers."""

from __future__ import annotations

import hashlib
import logging
import os
import shutil
import uuid
from pathlib import Path

log = logging.getLogger("stylymdm.push.artifacts")


def strong_etag(sha256: str) -> str:
    """Return the wire representation of the artifact's strong validator."""

    # The digest is calculated from the published bytes and therefore is a strong
    # validator.  Keep the quotes here (rather than at each HTTP call site) so
    # snapshots and commands cannot accidentally expose a weak/bare validator.
    return f'"{sha256}"'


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
        storage_name = record.get("storage_name")
        if not isinstance(storage_name, str) or Path(storage_name).name != storage_name:
            raise ValueError("invalid artifact storage name")
        artifact_format = record.get("artifact_format", "zip")
        root = self.artifact_root.resolve()
        path = self.artifact_root / storage_name
        if artifact_format not in {"zip", "push_manifest_v1"}:
            raise ValueError("unsupported artifact format")
        if artifact_format == "push_manifest_v1":
            directory = path.resolve()
            if path.is_symlink() or directory.parent != root:
                raise ValueError("artifact path escapes the artifact root")
            data = directory / "data"
            resolved_data = data.resolve()
            if data.is_symlink() or resolved_data.parent != directory:
                raise ValueError("artifact data path escapes its artifact directory")
            return resolved_data
        resolved = path.resolve()
        if path.is_symlink() or resolved.parent != root:
            raise ValueError("artifact path escapes the artifact root")
        return resolved

    def manifest_path_for_record(self, record: dict[str, object]) -> Path:
        if record.get("artifact_format") != "push_manifest_v1":
            raise ValueError("artifact does not use the manifest stream")
        storage_name = record.get("storage_name")
        if not isinstance(storage_name, str) or Path(storage_name).name != storage_name:
            raise ValueError("invalid artifact storage name")
        directory = self.artifact_root / storage_name
        resolved_directory = directory.resolve()
        if directory.is_symlink() or resolved_directory.parent != self.artifact_root.resolve():
            raise ValueError("artifact path escapes the artifact root")
        manifest = directory / "manifest.json"
        resolved_manifest = manifest.resolve()
        if manifest.is_symlink() or resolved_manifest.parent != resolved_directory:
            raise ValueError("manifest path escapes its artifact directory")
        return resolved_manifest

    def remove_orphan(self, storage_name: str) -> None:
        if Path(storage_name).name != storage_name:
            raise ValueError("invalid artifact storage name")
        path = self.artifact_root / storage_name
        if path.parent.resolve() != self.artifact_root.resolve():
            raise ValueError("artifact path escapes the artifact root")
        if path.is_dir():
            shutil.rmtree(path)
        else:
            path.unlink(missing_ok=True)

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
