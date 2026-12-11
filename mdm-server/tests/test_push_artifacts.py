import hashlib
import json

from styly_mdm.push_artifacts import ArtifactStore


def test_publication_keeps_original_data_file_and_binds_manifest(tmp_path):
    store = ArtifactStore(tmp_path)
    job = "11111111-1111-4111-8111-111111111111"
    part = store.work_dir(job) / "artifact.part"
    payload = b"payload"
    part.write_bytes(payload)
    original_inode = part.stat().st_ino
    file = {"path": "video", "size": len(payload), "sha256": hashlib.sha256(payload).hexdigest()}
    manifest = json.dumps({"version": 1, "files": [file]}).encode()
    checksum = hashlib.sha256(manifest).hexdigest()
    published = store.publish_manifest_stream(job, part, manifest, "content.bin", 1, len(payload))
    data = store.path_for_record(published)
    assert data.read_bytes() == payload
    assert data.stat().st_ino == original_inode
    assert store.manifest_path_for_record(published).read_bytes() == manifest
    assert published["sha256"] == checksum
    assert not part.exists()
