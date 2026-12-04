# PICO HTTP baseline run worksheet

Use one copy per workflow, cohort, and repetition. Keep the server's existing
download budget for the one- and five-headset runs. Complete the dedicated
dev-device and artifact checks before starting. [Baseline procedure](HTTP_DISTRIBUTION.md#physical-pico-procedure-in-the-existing-dev-environment)

## Before dispatch

| Record | Value |
|---|---|
| Run ID, date/time and timezone, workflow, repetition | |
| Scenario (clean, disconnect/Resume, cancellation), expected outcome | |
| Server revision/version, client build, PICO models and firmware versions | |
| Target device IDs and tested USB ADB mapping | |
| Server download slots, transfer timeout, server NIC and negotiated link speed | |
| AP model/firmware, SSID or alias, channel/width, multicast/IGMP settings and placement | |
| Source description, exact bytes and SHA-256 or directory tree hash | |
| Published artifact exact bytes and SHA-256, when available | |
| Destination state, headset power policy, cache conditions and free storage | |
| Counter sources, sampling cadence, quiet-interval traffic and log references | |

Use the dev console tab that will issue the command. Open Chrome DevTools
Network before reloading the page, leave throttling off, and select the
`/ws/admin` connection's Messages tab. Save the dispatch timestamp as soon as
it appears. Chrome retains the last 100 WebSocket messages in this view, so
also record relevant result frames as they arrive. Save only the selected
identifiers, status, timestamps, and digest values. Exclude full artifact
URLs and lease tokens from shared records. [Chrome DevTools WebSocket messages](https://developer.chrome.com/docs/devtools/network/reference#websocket)

## Capture distribution

1. Record the upload request start and response in the Network panel, and
   packaging time when server logs identify its boundaries. A Push/Sync upload
   response follows packaging, so label a single HTTP duration as combined.
2. Record the **outgoing** `INSTALL_APK` or `PUSH_FILES` frame timestamp as
   dispatch time. For APK, record the unique benchmark APK filename and exact
   target IDs. For Push/Sync, record the returned job ID and the intended target
   list from job creation. Use the initiating tab's clock for all console
   offsets. Keep server and device log timings in their own clock domains.
3. Use the matching frames below. Record the first observed stage and terminal
   timestamps for each target. Fill missing intermediate stages from correlated
   logs when available, with the source and clock noted. If the tab reconnects
   or misses the dispatch or terminal timing, mark the fleet timing unavailable
   unless the timestamps were retained in the original capture.
4. After the timed window, independently check the installed single APK's full
   SHA-256 or the applied directory's tree hash on every target. Record the
   verified count alongside the observed successful count.

| Workflow | Intermediate evidence | Successful terminal evidence |
|---|---|---|
| APK Install | `INSTALL_DEVICE_STATE` with the matching filename and `device_ids`. `transferring` marks dispatch and `installing` marks download-slot release after download. | `INSTALL_RESULT` with `status: success` for each expected device ID and the benchmark filename. Record `INSTALL_DEVICE_STATE` with `state: fail` for server-side failures. |
| Push Files / Sync Folder | The matching `PUSH_JOB_UPDATED` snapshot and its per-target state, `accepted_at`, and `validated_offset` when available. Publication may skip intermediate states. | First matching revision where each target's durable state is `succeeded`. Keep a final snapshot with the full target set. |

For APK, use `VERIFY_APK_RESULT.full_sha256`. The console's match badge uses
size and the Central Directory digest. For Push/Sync, compare the
`VERIFY_DIR_RESULT` tree hash against the source and record the applied-file
manifest result. [Integrity verification](../DEVELOPMENT.md#integrity-verification)

### Push/Sync server timestamps

After the run, operators with dev server file access can read the recorded
stage times from its SQLite database. Set `MDM_DEV_DATA_DIR` to the confirmed
dev data directory and `MDM_BENCHMARK_JOB_ID` to the captured job ID. This
query opens the database read-only and takes a consistent snapshot of one job.

```bash
python - "$MDM_DEV_DATA_DIR/push_jobs.sqlite3" "$MDM_BENCHMARK_JOB_ID" <<'PY'
import json
import sqlite3
import sys
from contextlib import closing
from pathlib import Path

database, job_id = sys.argv[1:]
uri = Path(database).resolve().as_uri() + "?mode=ro"
with closing(sqlite3.connect(uri, uri=True)) as conn:
    conn.row_factory = sqlite3.Row
    conn.execute("BEGIN")
    job = conn.execute(
        """SELECT job_id, mode, state, upload_started_at, packaging_started_at,
                  ready_at, dispatch_started_at, terminal_at, failure_code
           FROM push_jobs WHERE job_id = ?""", (job_id,),
    ).fetchone()
    if job is None:
        sys.exit("Job ID was not found in the selected dev database")
    devices = conn.execute(
        """SELECT device_id, state, accepted_at, validation_started_at,
                  transfer_completed_at, validation_completed_at, apply_started_at,
                  terminal_at, validated_offset, failure_code
           FROM push_job_devices WHERE job_id = ? ORDER BY target_ordinal""", (job_id,),
    )
    print(json.dumps({"job": dict(job), "devices": [dict(row) for row in devices]}, indent=2))
PY
```

Server timestamps are Unix milliseconds. The first dispatch-enable timestamp
stays fixed on Resume. `validation_started_at` marks the byte-complete
boundary before final integrity checking. `transfer_completed_at` follows
artifact verification. `validation_completed_at` follows extraction, and
`apply_started_at` precedes destination changes. Hashing can overlap the HTTP
download, so elapsed time between the first two timestamps measures the
finalization tail. Use the outgoing console frame to time each Resume segment.

## Run results

| Target ID | Dispatch/accept offset | Download complete offset | Validation/install/apply evidence | Terminal offset and result | Independent size and SHA-256/tree-hash result |
|---|---|---|---|---|---|
| | | | | | |

| Record | Value |
|---|---|
| Upload and packaging duration and source clock | |
| Last successful terminal offset, successful and independently verified counts | |
| HTTP artifact body bytes and useful aggregate Mbit/s | |
| Server interface TX before/after, scoped egress and background traffic | |
| AP drop/retry or packet-loss counters and scope | |
| HTTP Range offset/status/body bytes for repair, full restarts, and FEC bytes | |
| Server CPU, peak RSS and peak data storage | |
| Per-device CPU, peak memory and peak temporary/destination storage | |
| Admin WebSocket RTT, console response time and collection method | |
| Interruption or cancellation timing, fence, Resume and cleanup outcome | |
| Evidence files and unavailable measurements with reasons | |

For a clean run, report the fleet completion time only when every target has a
timed success and passes the independent integrity check. Compute it from the
outgoing dispatch to the last observed terminal success. Divide verified
artifact bits across the fleet by that interval for useful throughput. Keep
failed or partially observed runs together with their counts, and use
`unavailable` for missing measurements. Keep recovery and cancellation runs
with their own scenario label.
