# HTTP distribution baseline for issue #122

## Current paths and limits

| Path | Control and transfer | Integrity and recovery |
|---|---|---|
| APK Install | The console uploads through `POST /api/apks` and sends `INSTALL_APK`. The in-memory dispatcher queues `EXECUTE_INSTALL` and each assigned headset fetches the complete APK over HTTP. | Local uploads carry a server-computed full SHA-256. The client reports download completion before hashing and installing, and returns `INSTALL_RESULT` after the install. The ordinary APK client downloads from the start after a failure. |
| Push Files | The console creates a durable job and uploads the source. The server packages it as ZIP_DEFLATED, hashes and publishes an immutable ZIP, then assigns each headset an HTTP lease for the artifact. | The client streams to disk, can resume a validated prefix with open-ended Range and If-Match, verifies size and SHA-256, and extracts before applying with a durable checkpoint. The terminal result is committed and acknowledged. |
| Sync Folder | The same durable path uses Sync mode. | The client applies the staged content and removes extras. Benchmark destination contents must be held constant between runs. |

These paths share the server-wide download budget, which defaults to five. APK slots can expire after the configured 600 seconds. Push/Sync slots are released at validation start or after lease revocation, including the 60-second HTTP no-progress watchdog. A slot release is earlier than a successful operation. The existing Push/Sync endpoint supports an open-ended Range from a prefix offset. Selective repair of arbitrary missing blocks would have to be evaluated and implemented separately. [Developer Guide](../DEVELOPMENT.md) · [Push/Sync protocol](../PUSH_JOBS.md)

The baseline revision admits up to 2 GiB per APK and 2 GiB of source content and 5,000 entries per Push/Sync upload. The client also limits ZIP extraction to 2 GiB and 5,000 entries. The 10 GB and 50 GB scenarios are blocked at current product entry points. A later transport-only experiment can measure those sizes independently of product admission. [Server limits](../../mdm-server/styly_mdm/server.py) · [Client worker](../../mdm-client/app/src/main/java/com/styly/mdmclient/PushFilesWorker.kt)

The historical issues describe the origin of the shared budget and durable Range delivery. Reuse of identical installed content is a separate transfer-avoidance question. A subset Push artifact would require preserving the full intended destination manifest for Sync pruning. [#35](https://github.com/styly-dev/STYLY-MDM/issues/35) · [#44](https://github.com/styly-dev/STYLY-MDM/issues/44) · [#61](https://github.com/styly-dev/STYLY-MDM/issues/61) · [#83](https://github.com/styly-dev/STYLY-MDM/issues/83) · [#94](https://github.com/styly-dev/STYLY-MDM/issues/94)

## Loopback simulator

Run from the repository root with Python 3.10+ and the server dependencies available, using a macOS or Linux Python environment. The runner creates a temporary data directory and starts the checked-out server on an ephemeral loopback port. It uses the real HTTP and WebSocket application with LAN discovery absent. Every receiver downloads the artifact to a temporary file and rereads it for SHA-256. The APK fixture is a ZIP with one stored entry. Install and destination apply are simulated as protocol results following the integrity check. The runner accepts a scratch volume via `--work-dir`.

```bash
for mode in apk push sync; do
  for run in 1 2 3; do
    python mdm-server/scripts/benchmark_http_distribution.py "$mode" \
      --devices 5 --slots 5 --payload-bytes 1000000000 \
      > "$mode-5-$run.json" 2> "$mode-5-$run.log"
  done
  python mdm-server/scripts/benchmark_http_distribution.py "$mode" \
    --devices 1 --slots 5 --payload-bytes 1000000000 \
    > "$mode-1-1.json" 2> "$mode-1-1.log"
done
```

A smoke run can use three receivers, two slots, and `--payload-bytes 1048576`. Run performance trials serially on a quiet host. Keep the same fixture, cache and destination conditions, server and client revisions, slot budget, and scratch volume within an A/B comparison. The seed is 122 and payload sizes are decimal bytes. Save JSON and server stderr for each trial. Keep timed-out or failed runs with their context.

Each trial starts with an empty server data directory and APK hash cache. The artifact was just uploaded or packaged when distribution starts, so the host may serve it from the filesystem cache. Seeded content is identical across runs. Fresh ZIP entry timestamps can change the archive SHA-256, so each trial records and verifies its own published digest. Use byte-identical artifacts for later transport comparisons and record cold-read results separately if cache behavior is under investigation.

| Field | Meaning |
|---|---|
| `total_distribution_s` | Admin dispatch to the last observed successful APK result or durable Push/Sync success. Missing if any target fails. Per-device dispatch, body completion, SHA-256 verification, and server-observed success use the same monotonic origin. |
| `prepare_s` | Upload and publication before dispatch. The simulator also computes its independent APK reference hash here. The production APK dispatch computes its own hash after the timed command starts. |
| `artifact_body_bytes_received` | Sum of bytes read across all receivers. For successful no-fault runs this is server artifact payload egress. Socket, protocol, and retransmission overhead require an interface measurement. |
| `aggregate_useful_mbps` | Verified artifact bytes across all targets divided by fleet completion time, in decimal Mbit/s. |
| `admin_ws_ping_ms` | Raw admin WebSocket ping/pong round-trip samples during distribution, taken about every 100 ms. The loopback client and server share the host. |
| CPU, memory, disk | CPU seconds per process over the distribution interval, lifetime peak process RSS up to the end of distribution, and 100 ms samples of logical server and aggregate receiver file bytes. The receiver process hosts all simulated clients. Samples can miss short-lived file peaks. |
| Loss, repair, and FEC | Loopback packet loss and interface egress are unavailable in this runner. HTTP application repair and FEC contribute zero bytes in these no-fault trials. |

## Measured loopback results

The server code was the `develop` revision `aa00550`. Measurements were made on 2026-12-04 with an ARM64 macOS host, Python 3.14.5 and aiohttp 3.14.3. Each trial used a 1,000,000,000-byte source payload and five configured transfer slots. The times are seconds. The five-receiver rows report medians and the observed range for all-target completion. The admin latency is a pooled nearest-rank p95 in milliseconds.

| Workflow | Simulated devices | Trials | Fleet completion | Preparation | Artifact body bytes per run | Useful Mbit/s | Admin WS p95 | SHA-256 and success per run |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| APK Install | 1 | 1 | 7.13 | 3.76 | 1,000,000,134 | 1122 | 5.7 | 1/1 |
| APK Install | 5 | 3 | 33.73 (30.15–37.12) | 2.76 | 5,000,000,670 | 1186 | 105.0 | 5/5 |
| Push Files | 1 | 1 | 4.31 | 32.14 | 1,000,305,160 | 1858 | 2.1 | 1/1 |
| Push Files | 5 | 3 | 23.96 (23.44–24.41) | 28.12 | 5,001,525,800 | 1670 | 44.1 | 5/5 |
| Sync Folder | 1 | 1 | 5.52 | 28.86 | 1,000,305,160 | 1449 | 8.9 | 1/1 |
| Sync Folder | 5 | 3 | 24.38 (24.31–25.47) | 31.04 | 5,001,525,800 | 1641 | 38.8 | 5/5 |

The completed receivers consumed one full artifact each. ZIP preparation was a substantial part of elapsed time for Push/Sync on this host. Benchmark data includes every receiver's digest and timestamps, admin probe samples, process CPU and peak RSS, and sampled storage peaks. The wire and packet-loss counters remain unavailable in the loopback trials. [Raw reports](issue-122-http-loopback.json)

### Loopback capacity smoke test

On 2026-12-04, the same harness exercised 110 loopback receivers with five
transfer slots and a 1 MiB source, once per workflow. Each run used
`--devices 110 --slots 5 --payload-bytes 1048576` and measured all terminal
results. All 330 receiver downloads had the expected size and SHA-256.

| Workflow | Verified successful receivers | Artifact body bytes |
|---|---:|---:|
| APK Install | 110 / 110 | 115,358,100 |
| Push Files | 110 / 110 | 115,391,760 |
| Sync Folder | 110 / 110 | 115,391,760 |

This checks the harness and existing server paths at the target connection
count with a small input. The PICO and 50 GB qualification rows are tracked
below. [Raw capacity reports](issue-122-loopback-scale-smoke.json)

## Physical PICO procedure in the existing dev environment

Copy the [run worksheet](HTTP_DISTRIBUTION_RUN.md) for each trial. It records
the initiating console's dispatch timestamp, target-specific terminal and
integrity evidence, and the available network and resource counters.

1. Start with **one dedicated PICO 4 Ultra Enterprise**, then add **four** for the five-headset cohort. Use the existing development MDM server and matching dev client. Verify the server source revision, client build and firmware, free device and server storage, and Business Mode and storage access. Use the dev console at `http://<dev-server-ip>:7080` under the default dev configuration. Connect headsets to the test SSID on the AP used by the dev environment and confirm the expected device IDs are online. Connect the server over Ethernet when available and record its link speed. Use USB ADB per headset for metrics so collection traffic stays off the test Wi-Fi. Confirm dedicated dev devices before installing any client build, since dev and prod share an Android package ID. [Dev environment setup](../DEVELOPMENT.md#running-a-dev-environment-alongside-production) · [PICO Enterprise API guide](https://business.picoxr.com/us/doc/EnterpriseAPI-Intro)
2. Use a representative signed, single-package test APK around 1 GB and a separate 1 GB folder containing representative assets. Record exact source and served sizes and SHA-256 values. Use fresh dedicated destinations for the clean runs and the same preseeded destination for paired Sync prune tests. Hold headset placement, sleep policy, AP channel/width, client isolation, multicast rate and IGMP or multicast-to-unicast settings fixed and record them. Keep the existing shared slot budget fixed across paired runs.
3. For each operation, capture upload and packaging separately. Start the dispatch clock when the admin WebSocket sends the request. Save per-device command, download/validation, and terminal timestamps from the console WebSocket and correlated server/client logs. Stop at the last successful terminal result. Use the independent full SHA-256 in `VERIFY_APK_RESULT` for the installed single APK. For Push/Sync, compare each applied destination's manifest against the source with Verify Directory. A failed or missing result or mismatched digest invalidates an all-target completion time. [Integrity verification](../DEVELOPMENT.md#integrity-verification)
4. Capture before/after TX bytes and interface retransmission counters or an authorized capture scoped to the dev server, its headset IPs and dev traffic. Record quiet-period background traffic and distinguish physical server egress from HTTP response body bytes. Collect AP airtime, PHY rates and retry/drop counters independently. TCP retransmits are a recovery signal with different semantics from Wi-Fi frame loss and future multicast sequence loss. Sum the body bytes of successful Range responses for HTTP repair, including any repeated body bytes when reported by the capture. Record FEC separately when evaluated.
5. Collect server process CPU/RSS and disk I/O, and sample both the dev server data tree and each headset's temporary and destination paths during transfer. Examples of device reads over USB are `adb -s <serial> shell dumpsys meminfo com.styly.mdmclient` and `adb -s <serial> shell du -sk /sdcard/Download/styly-mdm /sdcard/STYLY/http-benchmark`. Keep the sampling cadence fixed across runs. Record admin WebSocket ping RTT and a real console request/response timing during load. Mark absent hardware counters explicitly.
6. Run at least three clean repetitions per available cohort. Use a separate one-device disconnect scenario after the clean runs. During a Push/Sync download, interrupt only the dedicated headset's Wi-Fi, restore it, and use the existing Resume flow when required. Verify the resumed offset, repair bytes, terminal state, and SHA-256. Run cancellation separately and confirm its terminal state and destination. An APK interruption gets a fresh download attempt and a separate result. Reuse the same fault timing and classify each fault run separately from steady-state throughput.

| PICO devices | Payload | Phase 0 physical status |
|---:|---:|---|
| 1 | 1 GB | Pending dev hardware |
| 5 | 1 GB | Pending dev hardware |
| 5 | 10 GB | Unverified. Current admission limits block the workflow. |
| 25 | 10 GB | Unverified. Current admission limits block the workflow. |
| 50 | 50 GB | Unverified. Current admission limits block the workflow. |
| 100–110 | 50 GB | Unverified. Current admission limits block the workflow. |

## Diagnosing the limiting stage

Compare queue delay and number of transfer waves with the configured budget. Compare server NIC utilization and AP airtime/retries with body throughput. Compare CPU, disk throughput, and admin latency during upload, packaging, download, validation, and apply. Compare server-local and headset-local throughput with their corresponding disk timings. Use the difference between last downloaded, last verified, and last reported success to locate the tail. Loopback removes the Wi-Fi path and exercises the desktop filesystem, so observations from it do not locate the physical PICO or AP bottleneck.

Phase 1 first needs the physical HTTP baseline. For each later comparison, change one factor, repeat with the same conditions, and use the last successful, verified target as the primary outcome. Record the direction and spread of repeat measurements, egress, recovery and integrity. Investigate or revert changes whose benefit is absent or within run-to-run variation. Evaluate FEC only after measuring missing-block repair.

### Multicast feasibility experiment after the physical baseline

1. On the same dev network, use a standalone sender and receiver with
   synthetic data and numbered UDP datagrams. Start with one awake headset.
   Compare receive with and without the Android multicast lock at the same
   send rate, then repeat with the receiver in the background. Android
   documents `MulticastLock` and `CHANGE_WIFI_MULTICAST_STATE`. The PICO
   Business Context7 query found no PICO 4 Ultra Enterprise guarantee for
   multicast reception or background behavior, so qualify both on hardware.
   [Android multicast lock](https://developer.android.com/reference/android/net/wifi/WifiManager.MulticastLock) · [Android multicast permission](https://developer.android.com/reference/android/Manifest.permission#CHANGE_WIFI_MULTICAST_STATE)
2. Once reception is confirmed, hold receiver state, datagram size, and AP
   settings fixed while sweeping the offered send rate on one, then five,
   headsets. Record unique datagrams received, missing sequences, duplicates,
   out-of-order delivery and useful bytes per headset. Compute packet loss from
   missing sequences divided by transmitted datagrams. Use the slowest or
   highest-loss target to assess the cohort.
3. With a fixed offered rate and the same placement, test separate runs for
   relevant AP multicast-rate or multicast-to-unicast settings where the dev
   AP supports them. Capture both server interface egress and AP airtime.
   Keep HTTP comparison runs on the matching AP setting.
4. Record a verified completion time only when every device receives and
   verifies the payload. Preserve the loss and sender time for incomplete
   trials. Phase 1 tests raw delivery. HTTP repair and FEC are separate
   experiments, and any production decision uses complete-delivery time.
